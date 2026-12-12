package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.agent.AgentTools;
import ru.tionstudio.ai.advent.challenge.config.AppConfig;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;
import ru.tionstudio.ai.advent.challenge.rag.RagPipeline;
import ru.tionstudio.ai.advent.challenge.rag.RagSearchService;
import ru.tionstudio.ai.advent.challenge.rag.RagStore;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.logging.Logger;

/** HTTP server for agent v2 and its knowledge-base management page. */
public class ChatServer {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(ChatServer.class.getName());
    private static final Path WEB_ROOT = Path.of("web");
    private static final HttpClient MODEL_INFO_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(700)).build();
    private static final Map<String, String> CONTENT_TYPES = Map.of(
            ".html", "text/html; charset=utf-8", ".css", "text/css; charset=utf-8",
            ".js", "application/javascript; charset=utf-8", ".json", "application/json; charset=utf-8",
            ".png", "image/png", ".svg", "image/svg+xml", ".ico", "image/x-icon");

    private final int port;
    private final Map<String, LlmClient> clientsById;
    private final List<AppConfig.ModelConfig> modelConfigs;
    private final LlmClient defaultClient;
    private final LlmClient analysisClient;
    private final AgentTools agentTools;
    private final Map<String, CompletableFuture<Boolean>> permissionRegistry = new ConcurrentHashMap<>();

    public ChatServer(int port, Map<String, LlmClient> clientsById,
                      List<AppConfig.ModelConfig> modelConfigs,
                      LlmClient defaultClient, LlmClient analysisClient, AgentTools agentTools) {
        this.port = port;
        this.clientsById = clientsById;
        this.modelConfigs = modelConfigs;
        this.defaultClient = defaultClient;
        this.analysisClient = analysisClient;
        this.agentTools = agentTools;
    }

    public void start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/api/models", this::handleModels);
        LmStudioController lmStudio = new LmStudioController(modelConfigs);
        lmStudio.register(server);
        // Shared with v2 file/MCP permissions; the historical path is retained for the UI.
        server.createContext("/api/agent/permission", this::handlePermission);
        RagStore ragStore = new RagStore(Path.of("rag.db"));
        RagSearchService ragSearch = new RagSearchService(ragStore);
        ragSearch.configureModels(clientsById, modelConfigs);
        new RagController(ragStore, new RagPipeline(ragStore), ragSearch).register(server);
        new AgentV2Controller(clientsById, modelConfigs, defaultClient,
                agentTools, permissionRegistry, ragSearch, lmStudio).register(server);
        new CouncilController(clientsById, modelConfigs).register(server);
        server.createContext("/", this::handleStatic);
        server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        server.start();
        LOG.info("Server started: http://localhost:" + port + "/v2/agent.html");
    }

    private void handlePermission(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed. Use POST."));
            return;
        }
        JsonNode body = MAPPER.readTree(exchange.getRequestBody());
        String requestId = body.path("requestId").asText("").trim();
        CompletableFuture<Boolean> decision = permissionRegistry.remove(requestId);
        if (requestId.isEmpty() || decision == null) {
            sendJson(exchange, 404, errorJson("Permission request not found or already resolved."));
            return;
        }
        decision.complete(body.path("allow").asBoolean(false));
        sendJson(exchange, 200, MAPPER.createObjectNode().put("ok", true).toString());
    }

    /** Configured models plus live metadata from local LM Studio instances. */
    private void handleModels(HttpExchange exchange) throws IOException {
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, errorJson("Method not allowed. Use GET."));
            return;
        }
        ObjectNode root = MAPPER.createObjectNode();
        String defaultId = modelConfigs.stream()
                .filter(c -> clientsById.get(c.id()) == defaultClient)
                .map(AppConfig.ModelConfig::id).findFirst().orElse(modelConfigs.get(0).id());
        root.put("default", defaultId);
        root.put("defaultModel", defaultClient.model());
        root.put("analysisModel", analysisClient.model());
        ArrayNode models = root.putArray("models");
        for (AppConfig.ModelConfig config : modelConfigs) {
            ObjectNode item = models.addObject();
            item.put("id", config.id());
            item.put("model", config.model());
            addLmStudioInfo(item, config);
            if (config.pricePrompt() != null) item.put("pricePrompt", config.pricePrompt());
            if (config.priceCompletion() != null) item.put("priceCompletion", config.priceCompletion());
        }
        sendJson(exchange, 200, root.toString());
    }

    private static void addLmStudioInfo(ObjectNode target, AppConfig.ModelConfig config) {
        try {
            URI base = URI.create(config.baseUrl());
            String host = base.getHost();
            boolean local = "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                    || "::1".equals(host) || (host != null && host.startsWith("192.168."));
            if (!local) return;
            String root = config.baseUrl().replaceFirst("/v1/?$", "");
            HttpRequest request = HttpRequest.newBuilder(URI.create(root + "/api/v0/models"))
                    .timeout(Duration.ofMillis(1200)).GET().build();
            HttpResponse<String> response = MODEL_INFO_CLIENT.send(request,
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) return;
            for (JsonNode model : MAPPER.readTree(response.body()).path("data")) {
                if (!config.model().equals(model.path("id").asText())) continue;
                target.put("local", true);
                target.put("provider", "LM Studio");
                for (String field : List.of("state", "quantization", "type")) {
                    if (model.has(field)) target.set(field, model.get(field));
                }
                if (model.has("loaded_context_length")) {
                    target.set("loadedContextLength", model.get("loaded_context_length"));
                }
                if (model.has("max_context_length")) {
                    target.set("maxContextLength", model.get("max_context_length"));
                }
                return;
            }
        } catch (Exception e) {
            LOG.fine("LM Studio metadata unavailable for " + config.id() + ": " + e.getMessage());
        }
    }

    private void handleStatic(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.equals("/") || path.equals("/index.html")) {
            exchange.getResponseHeaders().set("Location", "/v2/agent.html");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
            return;
        }
        Path file = WEB_ROOT.resolve(path.substring(1)).normalize();
        if (!file.startsWith(WEB_ROOT.normalize()) || !Files.isRegularFile(file)) {
            sendText(exchange, 404, "Not found: " + path);
            return;
        }
        String name = file.getFileName().toString();
        int dot = name.lastIndexOf('.');
        String contentType = dot >= 0
                ? CONTENT_TYPES.getOrDefault(name.substring(dot), "application/octet-stream")
                : "application/octet-stream";
        byte[] bytes;
        try (InputStream in = Files.newInputStream(file)) {
            bytes = in.readAllBytes();
        }
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String errorJson(String message) {
        return MAPPER.createObjectNode().put("error", message).toString();
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendText(HttpExchange exchange, int status, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
