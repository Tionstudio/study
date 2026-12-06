package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.rag.RagPipeline;
import ru.tionstudio.ai.advent.challenge.rag.RagSearchService;
import ru.tionstudio.ai.advent.challenge.rag.RagStore;

import java.io.IOException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.logging.Level;
import java.util.logging.Logger;

/** JSON API for knowledge-base management, confirmed indexing and search. */
public final class RagController {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(RagController.class.getName());
    private static final int MAX_BODY = 40 * 1024 * 1024;
    private final RagStore store;
    private final RagPipeline pipeline;
    private final RagSearchService search;

    public RagController(RagStore store, RagPipeline pipeline, RagSearchService search) {
        this.store = store; this.pipeline = pipeline; this.search = search;
    }

    public void register(HttpServer server) { server.createContext("/api/rag/", this::handle); }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod().toUpperCase();
            String path = exchange.getRequestURI().getPath().substring("/api/rag/".length());
            JsonNode body = switch (method) { case "POST", "PUT", "PATCH" -> body(exchange); default -> MAPPER.createObjectNode(); };
            Object response;
            if (path.equals("knowledge-bases")) {
                if (method.equals("GET")) response = store.knowledgeBases();
                else if (method.equals("POST")) response = store.createKnowledgeBase(body);
                else throw new HttpError(405, "Используйте GET или POST");
            } else if (path.matches("knowledge-bases/[^/]+/relevance") && method.equals("PUT")) {
                response = store.updateKnowledgeBaseSettings(path.split("/")[1], body);
            } else if (path.equals("documents") && method.equals("GET")) {
                response = store.documents(param(exchange, "kbId"));
            } else if (path.matches("documents/[^/]+/chunks") && method.equals("GET")) {
                response = store.documentChunks(path.split("/")[1], param(exchange, "versionId"));
            } else if (path.matches("documents/[^/]+/active") && method.equals("POST")) {
                String id = path.split("/")[1]; store.setDocumentActive(id, body.path("active").asBoolean()); response = ok();
            } else if (path.matches("documents/[^/]+/current") && method.equals("POST")) {
                String id = path.split("/")[1]; store.setCurrentVersion(id, body.path("versionId").asText()); response = ok();
            } else if (path.matches("documents/[^/]+") && method.equals("DELETE")) {
                store.deleteDocument(path.split("/")[1]); response = ok();
            } else if (path.matches("versions/[^/]+/active") && method.equals("POST")) {
                store.setVersionActive(path.split("/")[1], body.path("active").asBoolean()); response = ok();
            } else if (path.equals("runs") && method.equals("GET")) {
                response = store.runs(100);
            } else if (path.equals("runs") && method.equals("POST")) {
                response = createRun(body);
            } else if (path.matches("runs/[^/]+") && method.equals("GET")) {
                ObjectNode run = store.run(path.split("/")[1]);
                run.set("chunks", store.chunks(run.path("versionId").asText(), false));
                response = run;
            } else if (path.matches("runs/[^/]+/retry") && method.equals("POST")) {
                ObjectNode run = store.run(path.split("/")[1]);
                if (!"failed".equals(run.path("status").asText())) throw new IllegalArgumentException("Повтор доступен только после ошибки");
                store.updateStage(run.path("id").asText(), run.path("stage").asText(), "awaiting_confirmation", run.path("stats"));
                response = pipeline.continueRun(path.split("/")[1], body);
            } else if (path.matches("runs/[^/]+/continue") && method.equals("POST")) {
                response = pipeline.continueRun(path.split("/")[1], body);
            } else if (path.matches("runs/[^/]+/cancel") && method.equals("POST")) {
                store.cancelRun(path.split("/")[1]); response = store.run(path.split("/")[1]);
            } else if (path.equals("search") && method.equals("POST")) {
                response = search.search(body);
            } else if (path.equals("logs") && method.equals("GET")) {
                response = store.logs(param(exchange, "runId"), Math.min(500, intParam(exchange, "limit", 100)));
            } else throw new HttpError(404, "RAG endpoint не найден: " + method + " " + path);
            send(exchange, 200, response);
        } catch (HttpError e) {
            send(exchange, e.status, error(e.getMessage()));
        } catch (IllegalArgumentException e) {
            send(exchange, 400, error(e.getMessage()));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "RAG API failed", e);
            send(exchange, 500, error(e.getMessage()));
        }
    }

    private ObjectNode createRun(JsonNode body) throws Exception {
        String kbId = body.path("kbId").asText("default");
        store.knowledgeBase(kbId);
        String name = body.path("name").asText("").trim();
        if (name.isBlank()) throw new IllegalArgumentException("Имя документа обязательно");
        String type = body.path("sourceType").asText(extension(name)).toLowerCase();
        byte[] source;
        if (body.has("contentBase64")) source = Base64.getDecoder().decode(body.path("contentBase64").asText());
        else source = body.path("text").asText("").getBytes(StandardCharsets.UTF_8);
        if (source.length == 0) throw new IllegalArgumentException("Файл или текст пуст");
        if (source.length > 30 * 1024 * 1024) throw new IllegalArgumentException("Размер источника превышает 30 МБ");
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(source));
        store.log(null, "source_uploaded", MAPPER.createObjectNode().put("name", name).put("bytes", source.length).put("sha256", sha));
        return store.createRun(kbId, body.path("documentId").asText(""), name, type, source, sha,
                body.path("settings").isObject() ? body.path("settings") : MAPPER.createObjectNode());
    }

    private static JsonNode body(HttpExchange exchange) throws IOException {
        byte[] bytes = exchange.getRequestBody().readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) throw new HttpError(413, "Запрос превышает 40 МБ");
        if (bytes.length == 0) return MAPPER.createObjectNode();
        return MAPPER.readTree(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String param(HttpExchange exchange, String name) {
        String raw = exchange.getRequestURI().getRawQuery();
        if (raw != null) for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
        }
        return "";
    }
    private static int intParam(HttpExchange exchange, String name, int fallback) { try { String value = param(exchange, name); return value.isBlank() ? fallback : Integer.parseInt(value); } catch (Exception e) { return fallback; } }
    private static String extension(String name) { int dot = name.lastIndexOf('.'); return dot < 0 ? "txt" : name.substring(dot + 1).toLowerCase(); }
    private static ObjectNode ok() { return MAPPER.createObjectNode().put("ok", true); }
    private static ObjectNode error(String message) { return MAPPER.createObjectNode().put("error", message == null ? "Неизвестная ошибка" : message); }
    private static void send(HttpExchange exchange, int status, Object response) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(response);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes); exchange.close();
    }
    private static final class HttpError extends IllegalArgumentException {
        final int status;
        HttpError(int status, String message) { super(message); this.status = status; }
    }
}
