package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.config.AppConfig;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Model lifecycle and memory endpoints for configured local LM Studio servers. */
public final class LmStudioController {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(LmStudioController.class.getName());
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();
    private static final ExecutorService OPERATIONS = Executors.newVirtualThreadPerTaskExecutor();

    private final Map<String, AppConfig.ModelConfig> configs = new LinkedHashMap<>();
    private final Map<String, ObjectNode> operations = new ConcurrentHashMap<>();
    private final Map<String, String> activeByModel = new ConcurrentHashMap<>();
    private final Path settingsPath;
    private final ObjectNode savedLoadConfigs = MAPPER.createObjectNode();
    private volatile long lastMemoryLogAt;

    public LmStudioController(List<AppConfig.ModelConfig> modelConfigs) {
        this(modelConfigs, Path.of("lm-studio-settings.json"));
    }

    public LmStudioController(List<AppConfig.ModelConfig> modelConfigs, Path settingsPath) {
        this.settingsPath = settingsPath;
        for (AppConfig.ModelConfig config : modelConfigs) {
            if (isLocal(config)) configs.put(config.id(), config);
        }
        loadSavedConfigs();
    }

    public static boolean isLocal(AppConfig.ModelConfig config) {
        try {
            String host = URI.create(config.baseUrl()).getHost();
            return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                    || "::1".equals(host) || (host != null && host.startsWith("192.168."));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Resolves the actual loaded context for the selected local model. Before
     * loading, the static limit and persisted per-model setting form a safe
     * fallback. A LM Studio outage never prevents a request.
     */
    public int effectiveContextWindow(String modelId, Integer configuredWindow) {
        AppConfig.ModelConfig config = configs.get(modelId);
        if (config == null) return configuredWindow == null ? 0 : Math.max(0, configuredWindow);
        int fallback = configuredWindow == null ? 0 : Math.max(0, configuredWindow);
        int saved = loadConfig(modelId).path("contextLength").asInt(0);
        if (saved > 0) fallback = fallback > 0 ? Math.min(fallback, saved) : saved;
        try {
            ObjectNode status = normalizeModel(config, fetchModels(root(config)));
            int loaded = status.path("loadedContextLength").asInt(0);
            if (loaded > 0) {
                // The actual LM Studio instance is authoritative. In particular,
                // a script may temporarily load a context different from both
                // the static model limit and the persisted interactive default.
                LOG.info("LM Studio context budget: model=" + modelId + ", loaded=" + loaded
                        + ", configured=" + configuredWindow + ", saved=" + saved + ", effective=" + loaded);
                return loaded;
            }
        } catch (Exception e) {
            LOG.fine("Cannot resolve loaded context for " + modelId + ": " + safeMessage(e));
        }
        return fallback;
    }

    public void register(HttpServer server) {
        server.createContext("/api/lm-studio/status", exchange -> handle(exchange, "GET", this::status));
        server.createContext("/api/lm-studio/memory", exchange -> handle(exchange, "GET", this::memory));
        server.createContext("/api/lm-studio/load", exchange -> handle(exchange, "POST", this::load));
        server.createContext("/api/lm-studio/unload", exchange -> handle(exchange, "POST", this::unload));
        server.createContext("/api/lm-studio/cancel", exchange -> handle(exchange, "POST", this::cancel));
        server.createContext("/api/lm-studio/operations", exchange -> handle(exchange, "GET", this::operation));
        server.createContext("/api/lm-studio/config", exchange -> {
            String method = exchange.getRequestMethod().toUpperCase(Locale.ROOT);
            handle(exchange, method, this::config);
        });
    }

    private void handle(HttpExchange exchange, String method, Handler handler) throws IOException {
        try {
            if (!List.of("GET", "POST", "PUT").contains(method)) {
                send(exchange, 405, error("Method not allowed."));
                return;
            }
            JsonNode body = List.of("POST", "PUT").contains(method)
                    ? MAPPER.readTree(exchange.getRequestBody()) : MAPPER.createObjectNode();
            ObjectNode result = handler.handle(exchange, body);
            send(exchange, result.path("httpStatus").asInt(200), result);
        } catch (IllegalArgumentException e) {
            send(exchange, 400, error(e.getMessage()));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "LM Studio request failed", e);
            send(exchange, 500, error("LM Studio: " + safeMessage(e)));
        }
    }

    private ObjectNode status(HttpExchange exchange, JsonNode body) throws IOException, InterruptedException {
        ObjectNode result = MAPPER.createObjectNode();
        ArrayNode models = result.putArray("models");
        Map<String, JsonNode> cache = new LinkedHashMap<>();
        Map<String, String> failures = new LinkedHashMap<>();
        for (AppConfig.ModelConfig config : configs.values()) {
            String root = root(config);
            JsonNode response = cache.get(root);
            if (response == null && !failures.containsKey(root)) {
                try {
                    response = fetchModels(root);
                    cache.put(root, response);
                } catch (IOException | InterruptedException e) {
                    if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                    failures.put(root, conciseError(e));
                    response = MAPPER.createObjectNode();
                }
            }
            ObjectNode model = normalizeModel(config, response);
            if (failures.containsKey(root)) {
                model.put("state", "unavailable");
                model.putArray("loadedInstances");
                model.put("error", "LM Studio недоступна: " + failures.get(root));
            }
            model.set("loadConfig", loadConfig(config.id()));
            models.add(model);
        }
        result.set("memory", memorySnapshot());
        return result;
    }

    private ObjectNode memory(HttpExchange exchange, JsonNode body) {
        ObjectNode result = MAPPER.createObjectNode();
        result.set("memory", memorySnapshot());
        return result;
    }

    private ObjectNode config(HttpExchange exchange, JsonNode body) throws IOException {
        if ("GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            ObjectNode result = MAPPER.createObjectNode();
            ObjectNode items = result.putObject("configs");
            synchronized (savedLoadConfigs) {
                for (String id : configs.keySet()) items.set(id, loadConfig(id));
            }
            return result;
        }
        String modelId = requireModelId(body);
        ObjectNode config = MAPPER.createObjectNode();
        config.put("contextLength", validatedInt(body, "contextLength", 512, 1048576));
        config.put("evalBatchSize", validatedInt(body, "evalBatchSize", 1, 8192));
        config.put("flashAttention", body.path("flashAttention").asBoolean(true));
        config.put("offloadKvCacheToGpu", body.path("offloadKvCacheToGpu").asBoolean(true));
        config.put("reloadOnMismatch", body.path("reloadOnMismatch").asBoolean(false));
        String reasoning = body.path("reasoningEffort").asText("low");
        if (!List.of("default", "none", "low").contains(reasoning)) {
            throw new IllegalArgumentException("reasoningEffort должен быть default, none или low.");
        }
        config.put("reasoningEffort", reasoning);
        config.put("maxTokens", validatedInt(body, "maxTokens", 64, 32768));
        config.put("temperature", validatedDouble(body, "temperature", 0, 2));
        config.put("topP", validatedDouble(body, "topP", 0.01, 1));
        config.put("repeatPenalty", validatedDouble(body, "repeatPenalty", 1, 2));
        config.put("loopDetection", body.path("loopDetection").asBoolean(true));
        config.put("loopRepeatThreshold", validatedInt(body, "loopRepeatThreshold", 3, 20));
        synchronized (savedLoadConfigs) {
            savedLoadConfigs.set(modelId, config);
            persistSavedConfigs();
        }
        LOG.info("LM Studio load settings saved: " + modelId + ", config=" + config);
        ObjectNode result = MAPPER.createObjectNode();
        result.put("modelId", modelId);
        result.set("loadConfig", config);
        return result;
    }

    private ObjectNode load(HttpExchange exchange, JsonNode body) {
        String modelId = requireModelId(body);
        AppConfig.ModelConfig config = configs.get(modelId);
        String operationId = operationId(body);
        ObjectNode requested = MAPPER.createObjectNode();
        ObjectNode saved = loadConfig(modelId);
        requested.put("context_length", saved.path("contextLength").asInt());
        requested.put("eval_batch_size", saved.path("evalBatchSize").asInt());
        requested.put("flash_attention", saved.path("flashAttention").asBoolean());
        requested.put("offload_kv_cache_to_gpu", saved.path("offloadKvCacheToGpu").asBoolean());
        copyPositiveInt(body, requested, "contextLength", "context_length");
        copyPositiveInt(body, requested, "evalBatchSize", "eval_batch_size");
        copyBoolean(body, requested, "flashAttention", "flash_attention");
        copyBoolean(body, requested, "offloadKvCacheToGpu", "offload_kv_cache_to_gpu");
        requested.put("echo_load_config", true);
        ObjectNode operation = newOperation(operationId, "load", config, body.path("source").asText("user"));
        operation.set("requestedConfig", requested.deepCopy());
        if (activeByModel.putIfAbsent(modelId, operationId) != null) {
            operation.put("status", "error");
            operation.put("error", "Для модели уже выполняется другая операция.");
            operation.put("httpStatus", 409);
            return operation;
        }
        OPERATIONS.submit(() -> executeLoad(operation, config, requested));
        return operation;
    }

    private ObjectNode unload(HttpExchange exchange, JsonNode body) {
        String modelId = requireModelId(body);
        AppConfig.ModelConfig config = configs.get(modelId);
        String operationId = operationId(body);
        ObjectNode operation = newOperation(operationId, "unload", config, body.path("source").asText("user"));
        String instanceId = body.path("instanceId").asText("");
        if (!instanceId.isBlank()) operation.put("instanceId", instanceId);
        if (activeByModel.putIfAbsent(modelId, operationId) != null) {
            operation.put("status", "error");
            operation.put("error", "Для модели уже выполняется другая операция.");
            operation.put("httpStatus", 409);
            return operation;
        }
        OPERATIONS.submit(() -> executeUnload(operation, config, instanceId));
        return operation;
    }

    private ObjectNode cancel(HttpExchange exchange, JsonNode body) {
        String id = body.path("operationId").asText("");
        ObjectNode operation = operations.get(id);
        if (operation == null) throw new IllegalArgumentException("Операция не найдена.");
        synchronized (operation) {
            String status = operation.path("status").asText();
            if (!List.of("queued", "loading", "unloading").contains(status)) return operation;
            operation.put("cancelRequested", true);
            operation.put("status", "cancelling");
            operation.put("message", "Отмена ожидания; проверяем состояние экземпляра…");
        }
        LOG.info("LM Studio cancellation requested: " + id);
        return operation;
    }

    private ObjectNode operation(HttpExchange exchange, JsonNode body) {
        String query = exchange.getRequestURI().getRawQuery();
        String id = "";
        if (query != null) {
            for (String part : query.split("&")) {
                if (part.startsWith("id=")) id = java.net.URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
            }
        }
        ObjectNode operation = operations.get(id);
        if (operation == null) throw new IllegalArgumentException("Операция не найдена.");
        return operation;
    }

    private void executeLoad(ObjectNode operation, AppConfig.ModelConfig config, ObjectNode requested) {
        long started = System.nanoTime();
        String operationId = operation.path("operationId").asText();
        try {
            JsonNode existing = loadedInstance(config, null);
            if (existing != null) {
                synchronized (operation) {
                    operation.put("instanceId", existing.path("id").asText(config.model()));
                    operation.put("alreadyLoaded", true);
                    complete(operation, "loaded", started, "Модель уже была загружена.");
                }
                return;
            }
            synchronized (operation) {
                if (operation.path("cancelRequested").asBoolean()) {
                    complete(operation, "cancelled", started, "Загрузка отменена до запуска.");
                    return;
                }
                operation.put("status", "loading");
                operation.put("message", "LM Studio загружает модель…");
            }
            LOG.info("LM Studio load started: " + config.id() + " (" + config.model() + "), config=" + requested);
            ObjectNode payload = requested.deepCopy();
            payload.put("model", config.model());
            JsonNode response = request(config, "/api/v1/models/load", payload, Duration.ofMinutes(20));
            String instanceId = response.path("instance_id").asText("");
            if (operation.path("cancelRequested").asBoolean()) {
                if (!instanceId.isBlank()) {
                    ObjectNode unloadPayload = MAPPER.createObjectNode().put("instance_id", instanceId);
                    request(config, "/api/v1/models/unload", unloadPayload, Duration.ofSeconds(30));
                }
                complete(operation, "cancelled", started, "Загрузка отменена; созданный экземпляр выгружен.");
            } else {
                synchronized (operation) {
                    operation.put("instanceId", instanceId);
                    operation.put("lmStudioLoadTimeSeconds", response.path("load_time_seconds").asDouble());
                    if (response.has("load_config")) operation.set("loadConfig", response.get("load_config"));
                    operation.put("status", "loaded");
                    operation.put("message", "Модель загружена.");
                    finishTimes(operation, started);
                }
            }
            LOG.info("LM Studio load completed: " + config.id() + ", durationMs=" + operation.path("durationMs").asLong());
        } catch (Exception e) {
            fail(operation, started, "Не удалось загрузить модель: " + safeMessage(e));
        } finally {
            activeByModel.remove(config.id(), operationId);
        }
    }

    private void executeUnload(ObjectNode operation, AppConfig.ModelConfig config, String requestedInstance) {
        long started = System.nanoTime();
        String operationId = operation.path("operationId").asText();
        try {
            synchronized (operation) {
                operation.put("status", "unloading");
                operation.put("message", "LM Studio выгружает модель…");
            }
            JsonNode existing = loadedInstance(config, requestedInstance);
            if (existing == null) {
                complete(operation, "unloaded", started, "Модель уже была выгружена.");
                return;
            }
            String instanceId = existing.path("id").asText();
            ObjectNode payload = MAPPER.createObjectNode().put("instance_id", instanceId);
            request(config, "/api/v1/models/unload", payload, Duration.ofSeconds(60));
            synchronized (operation) {
                operation.put("instanceId", instanceId);
                complete(operation, "unloaded", started, "Модель выгружена.");
            }
            LOG.info("LM Studio unload completed: " + config.id() + ", instance=" + instanceId);
        } catch (Exception e) {
            fail(operation, started, "Не удалось выгрузить модель: " + safeMessage(e));
        } finally {
            activeByModel.remove(config.id(), operationId);
        }
    }

    private JsonNode loadedInstance(AppConfig.ModelConfig config, String requestedInstance)
            throws IOException, InterruptedException {
        JsonNode model = findV1Model(config, fetchModels(root(config)));
        if (model == null) return null;
        for (JsonNode instance : model.path("loaded_instances")) {
            if (requestedInstance == null || requestedInstance.isBlank()
                    || requestedInstance.equals(instance.path("id").asText())) return instance;
        }
        return null;
    }

    private JsonNode fetchModels(String root) throws IOException, InterruptedException {
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(root + "/api/v1/models"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                return MAPPER.readTree(response.body());
            }
        } catch (IOException e) {
            LOG.fine("LM Studio v1 models unavailable, trying v0: " + e.getMessage());
        }
        HttpRequest fallback = HttpRequest.newBuilder(URI.create(root + "/api/v0/models"))
                .timeout(Duration.ofSeconds(5)).GET().build();
        HttpResponse<String> response = CLIENT.send(fallback, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("HTTP " + response.statusCode() + ": " + response.body());
        }
        return MAPPER.readTree(response.body());
    }

    private ObjectNode normalizeModel(AppConfig.ModelConfig config, JsonNode response) {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", config.id());
        item.put("model", config.model());
        item.put("local", true);
        item.put("provider", "LM Studio");
        JsonNode model = findV1Model(config, response);
        if (model != null) {
            ArrayNode instances = item.putArray("loadedInstances");
            for (JsonNode instance : model.path("loaded_instances")) {
                ObjectNode normalized = instances.addObject();
                normalized.put("id", instance.path("id").asText());
                if (instance.has("config")) normalized.set("config", instance.get("config"));
            }
            item.put("state", instances.isEmpty() ? "not-loaded" : "loaded");
            item.put("quantization", model.path("quantization").path("name").asText(""));
            item.put("type", model.path("type").asText(""));
            item.put("maxContextLength", model.path("max_context_length").asLong(0));
            item.put("sizeBytes", model.path("size_bytes").asLong(0));
            if (!instances.isEmpty()) {
                item.put("loadedContextLength", instances.get(0).path("config").path("context_length").asLong(0));
            }
            return item;
        }
        for (JsonNode candidate : response.path("data")) {
            if (!config.model().equals(candidate.path("id").asText())) continue;
            item.put("state", candidate.path("state").asText("not-loaded"));
            item.put("quantization", candidate.path("quantization").asText(""));
            item.put("type", candidate.path("type").asText(""));
            item.put("maxContextLength", candidate.path("max_context_length").asLong(0));
            item.put("loadedContextLength", candidate.path("loaded_context_length").asLong(0));
            ArrayNode instances = item.putArray("loadedInstances");
            if ("loaded".equals(candidate.path("state").asText())) {
                instances.addObject().put("id", config.model());
            }
            break;
        }
        return item;
    }

    private JsonNode findV1Model(AppConfig.ModelConfig config, JsonNode response) {
        for (JsonNode model : response.path("models")) {
            if (config.model().equals(model.path("key").asText())
                    || config.model().equals(model.path("selected_variant").asText())) return model;
        }
        return null;
    }

    private JsonNode request(AppConfig.ModelConfig config, String path, ObjectNode payload, Duration timeout)
            throws IOException, InterruptedException {
        HttpRequest request = HttpRequest.newBuilder(URI.create(root(config) + path))
                .timeout(timeout).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload.toString(), StandardCharsets.UTF_8)).build();
        HttpResponse<String> response = CLIENT.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("HTTP " + response.statusCode() + ": " + response.body());
        }
        return MAPPER.readTree(response.body());
    }

    private ObjectNode memorySnapshot() {
        ObjectNode memory = MAPPER.createObjectNode();
        try {
            com.sun.management.OperatingSystemMXBean os = ManagementFactory.getPlatformMXBean(
                    com.sun.management.OperatingSystemMXBean.class);
            long total = os.getTotalMemorySize();
            long free = os.getFreeMemorySize();
            memory.put("totalBytes", total);
            memory.put("freeBytes", free);
            memory.put("usedBytes", total - free);
        } catch (Exception e) {
            memory.put("systemAvailable", false);
        }
        List<ProcessHandle> matching = ProcessHandle.allProcesses().filter(process -> {
            String command = process.info().command().orElse("").toLowerCase(Locale.ROOT);
            return command.contains("lm studio") || command.contains("lm-studio")
                    || command.endsWith("lms.exe") || command.contains("llama-server");
        }).toList();
        Map<Long, Long> workingSets = processMemory(matching);
        long rss = 0;
        ArrayNode processes = memory.putArray("processes");
        for (ProcessHandle process : matching) {
            long processRss = workingSets.getOrDefault(process.pid(), 0L);
            if (processRss <= 0) continue;
            rss += processRss;
            ObjectNode item = processes.addObject();
            item.put("pid", process.pid());
            item.put("name", process.info().command().orElse("LM Studio"));
            item.put("rssBytes", processRss);
        }
        memory.put("lmStudioRssBytes", rss);
        memory.put("sampledAt", Instant.now().toString());
        long now = System.currentTimeMillis();
        if (now - lastMemoryLogAt >= 30_000) {
            lastMemoryLogAt = now;
            LOG.info("LM Studio memory sample: rssBytes=" + rss
                    + ", systemUsedBytes=" + memory.path("usedBytes").asLong());
        }
        return memory;
    }

    /** One batch query avoids spawning a separate PowerShell process for every model runtime process. */
    private Map<Long, Long> processMemory(List<ProcessHandle> processes) {
        Map<Long, Long> result = new ConcurrentHashMap<>();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win") || processes.isEmpty()) return result;
        String ids = processes.stream().map(process -> Long.toString(process.pid()))
                .reduce((a, b) -> a + "," + b).orElse("");
        try {
            ProcessBuilder builder = new ProcessBuilder("powershell", "-NoProfile", "-NonInteractive", "-Command",
                    "Get-Process -Id " + ids + " -ErrorAction SilentlyContinue | ForEach-Object { Write-Output ($_.Id.ToString() + ':' + $_.WorkingSet64) }");
            builder.redirectErrorStream(true);
            Process child = builder.start();
            String output = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!child.waitFor(1500, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                child.destroyForcibly();
                return result;
            }
            for (String line : output.lines().toList()) {
                String[] parts = line.trim().split(":");
                if (parts.length == 2) result.put(Long.parseLong(parts[0]), Long.parseLong(parts[1]));
            }
        } catch (Exception e) {
            LOG.fine("LM Studio process memory unavailable: " + e.getMessage());
        }
        return result;
    }

    private ObjectNode loadConfig(String modelId) {
        ObjectNode config = MAPPER.createObjectNode();
        config.put("contextLength", 8192);
        config.put("evalBatchSize", 512);
        config.put("flashAttention", true);
        config.put("offloadKvCacheToGpu", true);
        config.put("reloadOnMismatch", false);
        config.put("reasoningEffort", "low");
        config.put("maxTokens", 2048);
        config.put("temperature", 0.2);
        config.put("topP", 0.9);
        config.put("repeatPenalty", 1.1);
        config.put("loopDetection", true);
        config.put("loopRepeatThreshold", 5);
        JsonNode saved = savedLoadConfigs.get(modelId);
        if (saved != null) config.setAll((ObjectNode) saved);
        return config;
    }

    /** Persisted per-model generation policy; returns null for non-local/unknown ids. */
    public ObjectNode generationConfig(String modelId) {
        if (!configs.containsKey(modelId)) return null;
        synchronized (savedLoadConfigs) {
            return loadConfig(modelId).deepCopy();
        }
    }

    private void loadSavedConfigs() {
        if (!Files.isRegularFile(settingsPath)) return;
        try {
            JsonNode root = MAPPER.readTree(Files.readString(settingsPath, StandardCharsets.UTF_8));
            for (String id : configs.keySet()) {
                JsonNode saved = root.path(id);
                if (saved.isObject()) savedLoadConfigs.set(id, saved);
            }
        } catch (Exception e) {
            LOG.warning("Cannot read LM Studio settings: " + safeMessage(e));
        }
    }

    private void persistSavedConfigs() throws IOException {
        Path temporary = settingsPath.resolveSibling(settingsPath.getFileName() + ".tmp");
        Files.writeString(temporary, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(savedLoadConfigs), StandardCharsets.UTF_8);
        try {
            Files.move(temporary, settingsPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (java.nio.file.AtomicMoveNotSupportedException e) {
            Files.move(temporary, settingsPath, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static int validatedInt(JsonNode body, String field, int min, int max) {
        if (!body.has(field) || !body.path(field).isIntegralNumber()) {
            throw new IllegalArgumentException("Параметр " + field + " должен быть целым числом.");
        }
        int value = body.path(field).asInt();
        if (value < min || value > max) {
            throw new IllegalArgumentException("Параметр " + field + " должен быть в диапазоне " + min + "…" + max + ".");
        }
        return value;
    }

    private static double validatedDouble(JsonNode body, String field, double min, double max) {
        if (!body.has(field) || !body.path(field).isNumber()) {
            throw new IllegalArgumentException("Параметр " + field + " должен быть числом.");
        }
        double value = body.path(field).asDouble();
        if (!Double.isFinite(value) || value < min || value > max) {
            throw new IllegalArgumentException("Параметр " + field + " должен быть в диапазоне " + min + "…" + max + ".");
        }
        return value;
    }

    private ObjectNode newOperation(String id, String type, AppConfig.ModelConfig config, String source) {
        ObjectNode operation = MAPPER.createObjectNode();
        operations.put(id, operation);
        operation.put("operationId", id);
        operation.put("type", type);
        operation.put("modelId", config.id());
        operation.put("model", config.model());
        operation.put("source", source);
        operation.put("status", "queued");
        operation.put("startedAt", Instant.now().toString());
        operation.put("startedEpochMs", System.currentTimeMillis());
        return operation;
    }

    private static void complete(ObjectNode operation, String status, long started, String message) {
        synchronized (operation) {
            operation.put("status", status);
            operation.put("message", message);
            finishTimes(operation, started);
        }
    }

    private static void fail(ObjectNode operation, long started, String message) {
        synchronized (operation) {
            operation.put("status", "error");
            operation.put("error", message);
            finishTimes(operation, started);
        }
        LOG.warning("LM Studio operation failed: " + operation.path("modelId").asText() + ": " + message);
    }

    private static void finishTimes(ObjectNode operation, long started) {
        operation.put("durationMs", (System.nanoTime() - started) / 1_000_000);
        operation.put("finishedAt", Instant.now().toString());
    }

    private String requireModelId(JsonNode body) {
        String modelId = body.path("modelId").asText("");
        if (!configs.containsKey(modelId)) throw new IllegalArgumentException("Неизвестная локальная модель: " + modelId);
        return modelId;
    }

    private static String operationId(JsonNode body) {
        String id = body.path("operationId").asText("");
        return id.matches("[a-zA-Z0-9-]{8,100}") ? id : UUID.randomUUID().toString();
    }

    private static void copyPositiveInt(JsonNode source, ObjectNode target, String from, String to) {
        int value = source.path(from).asInt(0);
        if (value > 0) target.put(to, value);
    }

    private static void copyBoolean(JsonNode source, ObjectNode target, String from, String to) {
        if (source.has(from)) target.put(to, source.path(from).asBoolean());
    }

    private static String root(AppConfig.ModelConfig config) {
        return config.baseUrl().replaceFirst("/v1/?$", "");
    }

    private static String safeMessage(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static String conciseError(Exception e) {
        String text = safeMessage(e).replaceAll("<[^>]*>", " ").replaceAll("\\s+", " ").trim();
        return text.length() <= 300 ? text : text.substring(0, 300) + "…";
    }

    private static ObjectNode error(String message) {
        return MAPPER.createObjectNode().put("error", message);
    }

    private static void send(HttpExchange exchange, int status, ObjectNode json) throws IOException {
        byte[] bytes = responseBytes(json);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** Jackson nodes are mutable: never serialize an operation while its worker updates it. */
    static byte[] responseBytes(ObjectNode json) {
        synchronized (json) {
            ObjectNode snapshot = json.deepCopy();
            snapshot.remove("httpStatus");
            return snapshot.toString().getBytes(StandardCharsets.UTF_8);
        }
    }

    @FunctionalInterface
    private interface Handler {
        ObjectNode handle(HttpExchange exchange, JsonNode body) throws Exception;
    }
}
