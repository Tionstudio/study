package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.agent.AgentProtocol;
import ru.tionstudio.ai.advent.challenge.agent.AgentTools;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpManager;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpServerStore;
import ru.tionstudio.ai.advent.challenge.agent.v2.AgentScheduler;
import ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Defaults;
import ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session;
import ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore;
import ru.tionstudio.ai.advent.challenge.agent.v2.ScheduleStore;
import ru.tionstudio.ai.advent.challenge.config.AppConfig;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;
import ru.tionstudio.ai.advent.challenge.rag.RagSearchService;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/** HTTP contour of the v2 memory-layer agent. */
public class AgentV2Controller {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(AgentV2Controller.class.getName());
    private static final byte[] HEARTBEAT = ": keep-alive\n\n".getBytes(StandardCharsets.UTF_8);

    private final Map<String, LlmClient> clientsById;
    private final List<AppConfig.ModelConfig> modelConfigs;
    private final LlmClient defaultClient;
    private final AgentTools tools;
    private final RagSearchService ragSearch;
    private final LmStudioController lmStudio;
    private final McpManager mcpManager;
    private final MemoryStore store;
    private final ScheduleStore scheduleStore;
    private final AgentScheduler scheduler;
    private final Map<String, CompletableFuture<Boolean>> permissionRegistry;
    private final Map<String, AgentV2Session> sessions = new ConcurrentHashMap<>();

    public AgentV2Controller(Map<String, LlmClient> clientsById,
                             List<AppConfig.ModelConfig> modelConfigs,
                             LlmClient defaultClient, AgentTools tools,
                             Map<String, CompletableFuture<Boolean>> permissionRegistry,
                             RagSearchService ragSearch, LmStudioController lmStudio) {
        this.clientsById = clientsById;
        this.modelConfigs = modelConfigs;
        this.defaultClient = defaultClient;
        this.tools = tools;
        this.permissionRegistry = permissionRegistry;
        this.ragSearch = ragSearch;
        this.lmStudio = lmStudio;
        this.store = new MemoryStore(Path.of("settings.db"));
        this.mcpManager = new McpManager(new McpServerStore(Path.of("settings.db")));
        this.scheduleStore = new ScheduleStore(Path.of("settings.db"));
        this.scheduler = new AgentScheduler(scheduleStore, this::runScheduled);
        this.scheduler.start();
    }

    public void register(HttpServer server) {
        server.createContext("/api/v2/agent/chat", this::handleChat);
        server.createContext("/api/v2/agent/control", this::handleControl);
        server.createContext("/api/v2/agent/history", this::handleHistory);
        server.createContext("/api/v2/agent/dialog/new", this::handleNewDialog);
        server.createContext("/api/v2/agent/dialog/settings", this::handleDialogSettings);
        server.createContext("/api/v2/agent/dialog/profile", this::handleDialogProfile);
        server.createContext("/api/v2/agent/schedule/runs", this::handleScheduleRuns);
        server.createContext("/api/v2/agent/schedule/updates", this::handleScheduleUpdates);
        server.createContext("/api/v2/agent/schedule/run", this::handleScheduleRun);
        server.createContext("/api/v2/agent/schedule", this::handleSchedule);
        server.createContext("/api/v2/agent/profiles", this::handleProfiles);
        server.createContext("/api/v2/agent/invariants", this::handleInvariants);
        server.createContext("/api/v2/agent/memory", this::handleMemory);
        server.createContext("/api/v2/agent/rule-candidate", this::handleRuleCandidate);
        server.createContext("/api/v2/agent/reset", this::handleReset);
        server.createContext("/api/v2/agent/llmlog", this::handleLlmLog);
        server.createContext("/api/v2/agent/actionlog", this::handleActionLog);
        server.createContext("/api/v2/agent/action", this::handleAction);
        server.createContext("/api/v2/agent/analyze", this::handleAnalyze);
        server.createContext("/api/v2/agent/mcp/github/stdio", this::handleGitHubMcpStdio);
        server.createContext("/api/v2/agent/mcp/status", this::handleMcpStatus);
        server.createContext("/api/v2/agent/mcp/connect", this::handleMcpConnect);
        server.createContext("/api/v2/agent/mcp/log", this::handleMcpLog);
        server.createContext("/api/v2/agent/mcp/tools", this::handleMcpTools);
        server.createContext("/api/v2/agent/mcp/servers", this::handleMcpServers);
    }

    private void handleMcpServers(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if ("GET".equals(method)) {
                ArrayNode items = MAPPER.createArrayNode();
                for (JsonNode definition : mcpManager.registry().list()) {
                    ObjectNode item = (ObjectNode) definition;
                    try { item.set("status", mcpManager.status(item.path("id").asText())); }
                    catch (Exception e) { item.put("statusError", e.getMessage()); }
                    items.add(item);
                }
                sendJson(exchange, 200, MAPPER.createObjectNode().set("items", items));
                return;
            }
            JsonNode body = readJson(exchange);
            if ("POST".equals(method) || "PUT".equals(method)) {
                sendJson(exchange, 200, mcpManager.save(body));
                return;
            }
            if ("DELETE".equals(method)) {
                mcpManager.delete(body.path("id").asText(""));
                sendJson(exchange, 200, MAPPER.createObjectNode().put("ok", true));
                return;
            }
            requireMethod(exchange, "GET");
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        }
    }

    private void handleMcpTools(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            sendJson(exchange, 200, mcpManager.call(queryParam(exchange, "server"), "tools/list", MAPPER.createObjectNode()));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        }
    }

    private void handleMcpStatus(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            sendJson(exchange, 200, mcpManager.status(queryParam(exchange, "server")));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        }
    }

    private void handleMcpConnect(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            sendJson(exchange, 200, mcpManager.connect(body.path("server").asText("")));
        } catch (IllegalArgumentException e) {
            sendJson(exchange, 400, errorJson(e.getMessage()));
        }
    }

    private void handleMcpLog(HttpExchange exchange) throws IOException {
        if (!requireMethod(exchange, "GET")) return;
        ArrayNode items = MAPPER.createArrayNode();
        for (JsonNode item : store.llmLogs(dialogOrCurrent(exchange))) {
            if ("mcp".equals(item.path("kind").asText())) items.add(item);
        }
        sendJson(exchange, 200, MAPPER.createObjectNode().set("items", items));
    }

    private void handleGitHubMcpStdio(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            ObjectNode result = new GitHubMcpStdioClient().check();
            sendJson(exchange, 200, result);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "GitHub MCP stdio check failed", e);
            sendQuietly(exchange, 500, errorJson("Не удалось выполнить проверку GitHub MCP: " + e.getMessage()));
        }
    }

    private void handleChat(HttpExchange exchange) throws IOException {
        String sid = null;
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode json = readJson(exchange);
            String message = json.path("message").asText("").trim();
            if (message.isEmpty()) {
                sendJson(exchange, 400, errorJson("Field 'message' must not be empty."));
                return;
            }
            LlmClient client = resolveClient(json.path("model").asText(""));
            if (client == null) {
                sendJson(exchange, 400, errorJson("Unknown main model."));
                return;
            }
            sid = json.path("sessionId").asText("").trim();
            if (sid.isEmpty()) sid = UUID.randomUUID().toString();
            if (!store.dialogExists(sid)) {
                store.createDialog(sid, abbreviate(message, 60), json.path("profileId").asText(""));
            } else {
                store.setCurrentDialog(sid);
            }
            AgentV2Session running = sessions.get(sid);
            if (running != null && !running.model().equals(client.model())) {
                running.abort();
                sessions.remove(sid, running);
            }
            AgentV2Session session = sessionFor(sid, client);
            // Reloads and context/generation changes in LM Studio take effect on the next turn.
            session.setContextWindow(contextWindow(client));
            applyGenerationConfig(session, client);
            applySettings(session, json);
            applyHybridSettings(session, json);
            store.saveDialogSettings(sid, json);
            ObjectNode actionDetails = MAPPER.createObjectNode();
            actionDetails.put("model", client.model());
            actionDetails.put("message", abbreviate(message, 200));
            store.logAction(sid, "message_sent", actionDetails.toString());

            exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
            exchange.getResponseHeaders().set("Cache-Control", "no-cache");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                ScheduledExecutorService heartbeat = Executors.newSingleThreadScheduledExecutor();
                heartbeat.scheduleAtFixedRate(() -> {
                    try {
                        synchronized (out) {
                            out.write(HEARTBEAT);
                            out.flush();
                        }
                    } catch (IOException e) {
                        exchange.close();
                    }
                }, 10, 10, TimeUnit.SECONDS);
                try {
                    AgentV2Session.Listener listener = (event, data) -> {
                        synchronized (out) {
                            writeSse(out, event, data.toString());
                        }
                    };
                    ObjectNode sessionJson = MAPPER.createObjectNode();
                    sessionJson.put("id", sid);
                    sessionJson.put("title", store.dialogTitle(sid));
                    listener.on("session", sessionJson);
                    session.runTurn(message, listener);
                } finally {
                    heartbeat.shutdownNow();
                }
            }
        } catch (UncheckedIOException | IOException e) {
            LOG.warning("Agent v2 client disconnected: " + e.getMessage());
        } catch (Exception e) {
            LOG.log(Level.SEVERE, "Agent v2 chat failed", e);
            sendQuietly(exchange, 500, errorJson("Agent v2 request failed: " + e.getMessage()));
        }
    }

    private void applySettings(AgentV2Session session, JsonNode json) {
        session.configureRag(json);
        session.setCustomSystemPrompt(json.path("systemPrompt").asText(""));
        List<String> mcpServerIds = new ArrayList<>();
        for (JsonNode serverId : json.path("mcpServerIds")) {
            if (serverId.isTextual() && !serverId.asText().isBlank()) mcpServerIds.add(serverId.asText());
        }
        if (mcpServerIds.isEmpty() && !json.path("mcpServer").asText("").isBlank()) {
            mcpServerIds.add(json.path("mcpServer").asText());
        }
        session.updateSettings(new AgentV2Session.Settings(
                json.path("compression").asText(AgentV2Defaults.COMPRESSION),
                json.path("contextMessages").asInt(AgentV2Defaults.CONTEXT_MESSAGES),
                json.path("maxToolCalls").asInt(5),
                json.path("planning").asBoolean(false),
                json.path("summaryKeep").asInt(AgentV2Defaults.SUMMARY_KEEP),
                json.path("summaryEvery").asInt(AgentV2Defaults.SUMMARY_EVERY),
                json.path("slidingMessages").asInt(AgentV2Defaults.SLIDING_MESSAGES),
                json.path("stickyKeep").asInt(AgentV2Defaults.STICKY_KEEP),
                json.path("factsMax").asInt(AgentV2Defaults.FACTS_MAX),
                json.path("factsConsolidate").asInt(0),
                json.path("tools").asBoolean(false),
                json.path("stickyFacts").asBoolean(true),
                mcpServerIds));
    }

    private void applyHybridSettings(AgentV2Session session, JsonNode json) {
        boolean enabled = json.path("hybridEnabled").asBoolean(false);
        if (!enabled) {
            session.configureHybrid(false, null, null, true);
            return;
        }
        LlmClient local = resolveClient(json.path("hybridLocalModel").asText("qwen36"));
        LlmClient cloud = resolveClient(json.path("hybridCloudModel").asText("kimi"));
        if (local == null || !isLocalClient(local)) {
            throw new IllegalArgumentException("Для гибридного режима выберите доступную локальную модель.");
        }
        session.configureHybrid(true, local, cloud, json.path("hybridCloudEnabled").asBoolean(true));
        // Auxiliary RAG calls bypass the agent loop, so pin them to the local model.
        // Otherwise a cloud rewrite/filter could leak the question before PrivacyGuard sees it.
        ObjectNode localRag = json.deepCopy();
        ObjectNode relevance = localRag.path("relevance").isObject()
                ? (ObjectNode) localRag.path("relevance") : localRag.putObject("relevance");
        relevance.put("rewriteModel", json.path("hybridLocalModel").asText("qwen36"));
        relevance.put("relevanceModel", json.path("hybridLocalModel").asText("qwen36"));
        localRag.put("rewriteModel", json.path("hybridLocalModel").asText("qwen36"));
        localRag.put("relevanceModel", json.path("hybridLocalModel").asText("qwen36"));
        session.configureRag(localRag);
        session.setContextWindow(contextWindow(local));
        applyGenerationConfig(session, local);
    }

    private boolean isLocalClient(LlmClient client) {
        for (AppConfig.ModelConfig config : modelConfigs) {
            if (clientsById.get(config.id()) == client) return LmStudioController.isLocal(config);
        }
        return false;
    }

    private static ObjectNode scheduledSettings(JsonNode stored, ObjectNode task) {
        boolean chatSettings = task.path("useChatSettings").asBoolean(false);
        boolean compression = task.path("useCompression").asBoolean(false);
        ObjectNode effective = MAPPER.createObjectNode();
        if (chatSettings) {
            effective = stored.deepCopy();
        } else {
            effective.put("compression", "none").put("contextMessages", 20).put("maxToolCalls", 5)
                    .put("planning", false).put("summaryKeep", 5).put("summaryEvery", 10)
                    .put("slidingMessages", 30).put("stickyKeep", 20).put("factsMax", 50)
                    .put("factsConsolidate", 0).put("tools", false);
            effective.putArray("mcpServerIds");
            if (compression) {
                for (String key : List.of("contextMessages", "summaryKeep", "summaryEvery", "slidingMessages", "stickyKeep")) {
                    if (stored.has(key)) effective.set(key, stored.get(key));
                }
                effective.put("compression", stored.path("compression").asText("none"));
            }
            if (task.path("useFacts").asBoolean(false) && stored.has("factsMax")) {
                effective.set("factsMax", stored.get("factsMax"));
            }
        }
        // Scheduled execution policies are independent from chat-context switches:
        // a positive limit enables that capability, auto-approve only controls writes.
        effective.put("tools", task.path("toolCallLimit").asInt(0) > 0);
        if (task.path("mcpCallLimit").asInt(0) > 0 && stored.has("mcpServerIds")) {
            effective.set("mcpServerIds", stored.get("mcpServerIds").deepCopy());
        } else if (task.path("mcpCallLimit").asInt(0) <= 0) {
            effective.putArray("mcpServerIds");
        }
        effective.put("maxToolCalls", Math.max(1,
                task.path("toolCallLimit").asInt(0) + task.path("mcpCallLimit").asInt(0)));
        if (!compression) effective.put("compression", "none");
        effective.put("stickyFacts", task.path("useFacts").asBoolean(false));
        return effective;
    }

    private AgentScheduler.Result runScheduled(ObjectNode task, ObjectNode run) throws Exception {
        String sid = task.path("dialogId").asText("");
        if (!store.dialogExists(sid)) throw new IllegalArgumentException("Чат запланированной задачи не найден: " + sid);
        ObjectNode settings = store.dialogSettings(sid);
        ObjectNode effectiveSettings = scheduledSettings(settings, task);
        if (task.path("mcpCallLimit").asInt(0) > 0 && effectiveSettings.path("mcpServerIds").isEmpty()) {
            throw new IllegalArgumentException("Для задачи разрешены MCP-вызовы, но в чате не выбран ни один MCP-сервер. "
                    + "Выберите MCP, обновите страницу и повторите проверку.");
        }
        LlmClient client = task.path("useChatSettings").asBoolean(false)
                ? resolveClient(settings.path("model").asText("")) : defaultClient;
        if (client == null) throw new IllegalArgumentException("Модель чата больше недоступна.");
        AgentV2Session existing = sessions.get(sid);
        if (existing != null && !existing.model().equals(client.model())) {
            existing.abort();
            sessions.remove(sid, existing);
        }
        AgentV2Session session = sessionFor(sid, client);
        session.setContextWindow(contextWindow(client));
        applyGenerationConfig(session, client);
        ArrayNode events = MAPPER.createArrayNode();
        StringBuilder reply = new StringBuilder();
        String[] status = {"success"};
        String[] error = {""};
        boolean showInChat = "chat".equals(task.path("resultDelivery").asText("chat"));
        ObjectNode technical = MAPPER.createObjectNode()
                .put("taskId", task.path("id").asText()).put("runId", run.path("id").asText())
                .put("taskName", task.path("name").asText("Запланированная задача"))
                .put("trigger", run.path("trigger").asText("schedule"))
                .put("status", "running").put("toolCalls", 0).put("mcpCalls", 0);
        technical.set("events", events);
        long technicalEntryId = showInChat
                ? store.appendEntry(sid, "scheduled_run", technical.toString()) : -1;
        synchronized (session) {
            applySettings(session, effectiveSettings);
            applyHybridSettings(session, effectiveSettings);
            session.beginScheduledRun(task.path("autoApproveTools").asBoolean(false),
                    task.path("toolCallLimit").asInt(0), task.path("autoApproveMcp").asBoolean(false),
                    task.path("mcpCallLimit").asInt(0), task.path("useHistory").asBoolean(false),
                    task.path("useMemory").asBoolean(false), task.path("reasoningEffort").asText("default"));
            // A scheduled run must not stream planning, reasoning, validation and
            // tool events into the interactive transcript. Its final summary is
            // persisted explicitly below when resultDelivery=chat.
            session.setPersistenceEnabled(false);
            try {
                session.runTurn(task.path("prompt").asText(""), (event, data) -> {
                    if (events.size() < 200) {
                        ObjectNode item = events.addObject();
                        item.put("event", event);
                        item.set("data", data);
                    }
                    switch (event) {
                        case "reply" -> reply.append(data.path("text").asText(""));
                        case "waiting_user" -> status[0] = "waiting_input";
                        case "error" -> {
                            status[0] = "error";
                            error[0] = data.path("message").asText(data.path("error").asText(data.toString()));
                        }
                        default -> { }
                    }
                });
            } catch (Exception e) {
                status[0] = "error";
                error[0] = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                if (events.size() < 200) {
                    ObjectNode item = events.addObject();
                    item.put("event", "error");
                    item.putObject("data").put("error", error[0]);
                }
                LOG.log(Level.WARNING, "Scheduled task execution failed: " + task.path("id").asText(), e);
            } finally {
                session.endScheduledRun();
                session.setPersistenceEnabled(true);
            }
        }
        String response = reply.toString();
        int toolCalls = session.scheduledToolCalls();
        int mcpCalls = session.scheduledMcpCalls();
        if (showInChat) {
            ObjectNode userHistory = MAPPER.createObjectNode().put("role", "user").put("content", task.path("prompt").asText(""));
            store.appendEntry(sid, "history", userHistory.toString());
            if (!response.isBlank()) {
                store.appendEntry(sid, "history", MAPPER.createObjectNode()
                        .put("role", "assistant").put("content", response).toString());
            }
            technical.put("status", status[0]).put("toolCalls", toolCalls).put("mcpCalls", mcpCalls)
                    .put("response", response);
            store.updateEntry(technicalEntryId, sid, technical.toString());
            if (!response.isBlank()) {
                store.appendEntry(sid, "assistant", MAPPER.createObjectNode().put("text", response)
                        .put("scheduledRunId", run.path("id").asText()).toString());
            } else if (!error[0].isBlank()) {
                store.appendEntry(sid, "note", MAPPER.createObjectNode()
                        .put("text", "Запланированная задача: " + error[0]).toString());
            }
        }
        store.logAction(sid, "scheduled_run", MAPPER.createObjectNode()
                .put("taskId", task.path("id").asText()).put("runId", run.path("id").asText())
                .put("trigger", run.path("trigger").asText()).put("status", status[0]).toString());
        return new AgentScheduler.Result(status[0], response, error[0], events, toolCalls, mcpCalls);
    }

    private AgentV2Session sessionFor(String sid, LlmClient client) {
        AgentV2Session existing = sessions.get(sid);
        if (existing != null) {
            // Read-only history/memory requests must not replace the selected main model.
            return existing;
        }
        AgentV2Session session = new AgentV2Session(sid, client, tools, store, permissionRegistry, mcpManager, ragSearch);
        session.setContextWindow(contextWindow(client));
        session.setTranscriptListener(new AgentV2Session.TranscriptListener() {
            @Override
            public void onEntry(String kind, ObjectNode payload) {
                store.appendEntry(sid, kind, payload.toString());
            }

            @Override
            public void onHistory(String role, String content) {
                ObjectNode item = MAPPER.createObjectNode();
                item.put("role", role);
                item.put("content", content);
                store.appendEntry(sid, "history", item.toString());
            }
        });
        List<AgentV2Session.HistoryEntry> history = new ArrayList<>();
        for (MemoryStore.StoredEntry e : store.loadEntries(sid, "history")) {
            try {
                JsonNode item = MAPPER.readTree(e.payload());
                history.add(new AgentV2Session.HistoryEntry(
                        item.path("role").asText("user"), item.path("content").asText("")));
            } catch (Exception ignored) {
                // Skip only a malformed stored entry, not the whole dialog.
            }
        }
        session.restoreHistory(history);
        session.restoreFacts(store.listFacts(sid));
        restoreLatestMetadata(session, sid);
        sessions.put(sid, session);
        return session;
    }

    private void restoreLatestMetadata(AgentV2Session session, String sid) {
        for (MemoryStore.StoredEntry e : store.loadEntriesExcept(sid, "history")) {
            try {
                JsonNode payload = MAPPER.readTree(e.payload());
                if ("summary".equals(e.kind())) {
                    session.restoreSummary(payload.path("text").asText(""),
                            payload.path("coveredCounted").asInt(0));
                } else if ("usage".equals(e.kind())) {
                    session.restoreUsage(payload.path("promptTokens").asInt(0),
                            payload.path("completionTokens").asInt(0));
                }
            } catch (Exception ignored) {
                // Metadata is best-effort; transcript/history remain usable.
            }
        }
    }

    private void handleControl(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode json = readJson(exchange);
            String sid = json.path("sessionId").asText("");
            String action = json.path("action").asText("");
            AgentV2Session session = sessions.get(sid);
            if (session == null) {
                sendJson(exchange, 404, errorJson("Agent v2 session not found."));
                return;
            }
            switch (action) {
                case "pause" -> session.pause();
                case "resume" -> session.resume();
                case "abort" -> session.abort();
                default -> {
                    sendJson(exchange, 400, errorJson("Use pause | resume | abort."));
                    return;
                }
            }
            store.logAction(sid, action, "{}");
            ObjectNode response = MAPPER.createObjectNode();
            response.put("ok", true);
            response.put("action", action);
            sendJson(exchange, 200, response.toString());
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Agent v2 control failed", e);
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleHistory(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            String sid = queryParam(exchange, "dialog");
            if (sid == null || sid.isBlank()) sid = store.currentDialogId();
            ObjectNode response = MAPPER.createObjectNode();
            ArrayNode entries = response.putArray("entries");
            if (sid != null && store.dialogExists(sid)) {
                AgentV2Session session = sessionFor(sid, defaultClient);
                response.put("sessionId", sid);
                response.put("title", store.dialogTitle(sid));
                for (MemoryStore.StoredEntry e : store.loadEntriesExcept(sid, "history")) {
                    if ("turnstats".equals(e.kind())) {
                        response.set("lastTurn", MAPPER.readTree(e.payload()));
                    } else if (Set.of("summary", "facts", "settings", "working", "usage").contains(e.kind())) {
                        continue;
                    }
                    ObjectNode item = entries.addObject();
                    item.put("id", e.id());
                    item.put("kind", e.kind());
                    item.set("payload", MAPPER.readTree(e.payload()));
                }
                response.set("memory", session.memorySnapshot());
            } else {
                response.putNull("sessionId");
                response.set("memory", emptyMemory());
            }
            sendJson(exchange, 200, response.toString());
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Agent v2 history failed", e);
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleDialogSettings(HttpExchange exchange) throws IOException {
        try {
            if ("GET".equals(exchange.getRequestMethod())) {
                String sid = queryParam(exchange, "dialog");
                if (sid == null || !store.dialogExists(sid)) throw new IllegalArgumentException("Чат не найден.");
                sendJson(exchange, 200, store.dialogSettings(sid));
                return;
            }
            if (!requireMethod(exchange, "PUT")) return;
            JsonNode body = readJson(exchange);
            String sid = body.path("dialogId").asText("");
            JsonNode settings = body.path("settings");
            if (!store.dialogExists(sid) || !settings.isObject()) {
                throw new IllegalArgumentException("Чат или настройки не найдены.");
            }
            store.saveDialogSettings(sid, settings);
            AgentV2Session active = sessions.get(sid);
            if (active != null) applySettings(active, settings);
            sendJson(exchange, 200, MAPPER.createObjectNode().put("ok", true));
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleSchedule(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            if ("GET".equals(method)) {
                String sid = queryParam(exchange, "dialog");
                if (sid == null || sid.isBlank()) throw new IllegalArgumentException("Укажите чат.");
                sendJson(exchange, 200, MAPPER.createObjectNode().set("items", scheduleStore.list(sid)));
                return;
            }
            JsonNode body = readJson(exchange);
            if ("POST".equals(method) || "PUT".equals(method)) {
                String sid = body.path("dialogId").asText("");
                if (!store.dialogExists(sid)) throw new IllegalArgumentException("Чат не найден.");
                String id = body.path("id").asText("");
                if (!id.isBlank() && !scheduleStore.get(id).path("dialogId").asText().equals(sid)) {
                    throw new IllegalArgumentException("Задача принадлежит другому чату.");
                }
                if (body.path("settings").isObject()) {
                    store.saveDialogSettings(sid, body.path("settings"));
                    AgentV2Session active = sessions.get(sid);
                    if (active != null) applySettings(active, body.path("settings"));
                }
                sendJson(exchange, 200, scheduleStore.save(body));
                return;
            }
            if ("DELETE".equals(method)) {
                scheduleStore.delete(body.path("id").asText(""));
                sendJson(exchange, 200, MAPPER.createObjectNode().put("ok", true));
                return;
            }
            sendJson(exchange, 405, errorJson("Use GET, POST, PUT or DELETE."));
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleScheduleRun(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            String trigger = body.path("trigger").asText("manual");
            if (!Set.of("manual", "test").contains(trigger)) throw new IllegalArgumentException("trigger: manual или test.");
            String id = body.path("id").asText("");
            if (body.path("task").isObject()) {
                ObjectNode draft = (ObjectNode) body.path("task");
                if (!store.dialogExists(draft.path("dialogId").asText(""))) throw new IllegalArgumentException("Чат не найден.");
                String draftId = draft.path("id").asText("");
                boolean enabled = draftId.isBlank() ? false : scheduleStore.get(draftId).path("enabled").asBoolean(false);
                if (!draftId.isBlank() && !scheduleStore.get(draftId).path("dialogId").asText().equals(draft.path("dialogId").asText())) {
                    throw new IllegalArgumentException("Задача принадлежит другому чату.");
                }
                draft.put("enabled", enabled);
                id = scheduleStore.save(draft).path("id").asText();
                if (body.path("settings").isObject()) {
                    store.saveDialogSettings(draft.path("dialogId").asText(), body.path("settings"));
                }
            }
            ObjectNode run = scheduler.startAsync(id, trigger);
            sendJson(exchange, 202, MAPPER.createObjectNode().set("run", run));
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleScheduleUpdates(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            String sid = queryParam(exchange, "dialog");
            if (sid == null || !store.dialogExists(sid)) throw new IllegalArgumentException("Чат не найден.");
            long after = 0;
            String rawAfter = queryParam(exchange, "after");
            if (rawAfter != null && !rawAfter.isBlank()) {
                try { after = Long.parseLong(rawAfter); }
                catch (NumberFormatException e) { throw new IllegalArgumentException("after должен быть целым числом."); }
            }
            String rawRuns = queryParam(exchange, "active");
            List<String> activeRuns = rawRuns == null || rawRuns.isBlank() ? List.of()
                    : Arrays.stream(rawRuns.split(",")).map(String::trim).filter(v -> !v.isEmpty()).toList();
            ObjectNode response = MAPPER.createObjectNode();
            ArrayNode items = response.putArray("items");
            for (MemoryStore.StoredEntry entry : store.loadScheduledUpdates(sid, after, activeRuns)) {
                ObjectNode item = items.addObject();
                item.put("id", entry.id());
                item.set("payload", MAPPER.readTree(entry.payload()));
            }
            sendJson(exchange, 200, response.toString());
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleScheduleRuns(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            String taskId = queryParam(exchange, "task");
            sendJson(exchange, 200, MAPPER.createObjectNode().set("items", scheduleStore.runs(taskId, 50)));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleNewDialog(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            int disabled = scheduleStore.disableForDialog(body.path("previousDialogId").asText(""));
            String sid = UUID.randomUUID().toString();
            store.createDialog(sid, body.path("title").asText("Диалог"), body.path("profileId").asText(""));
            store.logAction(sid, "new_task", MAPPER.createObjectNode()
                    .put("profileId", body.path("profileId").asText("")).toString());
            ObjectNode response = MAPPER.createObjectNode();
            response.put("sessionId", sid);
            response.put("title", store.dialogTitle(sid));
            response.set("settings", store.dialogSettings(sid));
            response.set("memory", sessionFor(sid, defaultClient).memorySnapshot());
            sendJson(exchange, 200, response.toString());
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleDialogProfile(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            String sid = body.path("dialogId").asText("").trim();
            String profileId = body.path("profileId").asText("").trim();
            if (!store.dialogExists(sid)) throw new IllegalArgumentException("Dialog not found.");
            if (!store.loadEntries(sid, "history").isEmpty()) {
                throw new IllegalArgumentException("Профиль можно выбрать только до первого сообщения.");
            }
            store.applyProfile(sid, profileId);
            store.logAction(sid, "profile_applied", MAPPER.createObjectNode().put("profileId", profileId).toString());
            sendJson(exchange, 200, memoryResponse(sid));
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleProfiles(HttpExchange exchange) throws IOException {
        try {
            switch (exchange.getRequestMethod().toUpperCase()) {
                case "GET" -> {
                    ObjectNode response = MAPPER.createObjectNode();
                    response.set("profiles", store.profiles());
                    sendJson(exchange, 200, response.toString());
                }
                case "POST", "PUT" -> {
                    JsonNode body = readJson(exchange);
                    String id = body.path("id").asText("").trim();
                    String name = body.path("name").asText("").trim();
                    if (name.isEmpty()) throw new IllegalArgumentException("Название профиля не должно быть пустым.");
                    if (name.length() > 80) throw new IllegalArgumentException("Название профиля слишком длинное.");
                    ObjectNode existing = id.isEmpty() ? null : store.profile(id);
                    if (existing != null && existing.path("builtin").asBoolean(false)) {
                        throw new IllegalArgumentException("Встроенный профиль нельзя изменить; сохраните его копию.");
                    }
                    ObjectNode config = validateConfig(body);
                    if (id.isEmpty()) id = "profile-" + UUID.randomUUID();
                    store.saveProfile(id, name, config.path("rules").toString(), false);
                    ObjectNode response = MAPPER.createObjectNode();
                    response.put("profileId", id);
                    response.set("profiles", store.profiles());
                    sendJson(exchange, 200, response.toString());
                }
                case "DELETE" -> {
                    String id = queryParam(exchange, "id");
                    ObjectNode existing = store.profile(id);
                    if (existing == null) throw new IllegalArgumentException("Профиль не найден.");
                    if (existing.path("builtin").asBoolean(false)) {
                        throw new IllegalArgumentException("Встроенный профиль нельзя удалить.");
                    }
                    store.deleteProfile(id);
                    ObjectNode response = MAPPER.createObjectNode();
                    response.set("profiles", store.profiles());
                    sendJson(exchange, 200, response.toString());
                }
                default -> sendJson(exchange, 405, errorJson("Use GET, POST, PUT or DELETE."));
            }
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Agent v2 profile operation failed", e);
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleInvariants(HttpExchange exchange) throws IOException {
        try {
            switch (exchange.getRequestMethod().toUpperCase()) {
                case "GET" -> sendJson(exchange, 200, invariantsResponse().toString());
                case "POST", "PUT" -> {
                    JsonNode body = readJson(exchange);
                    String id = body.path("id").asText("").trim();
                    String text = body.path("text").asText("").trim();
                    if (text.isEmpty()) throw new IllegalArgumentException("Текст инварианта не должен быть пустым.");
                    if (text.length() > 4000) throw new IllegalArgumentException("Текст инварианта слишком длинный.");
                    String checkType = body.path("checkType").asText("semantic");
                    if (!Set.of("semantic", "deterministic").contains(checkType)) {
                        throw new IllegalArgumentException("Тип проверки: semantic или deterministic.");
                    }
                    JsonNode config = body.path("config");
                    if (!config.isObject()) throw new IllegalArgumentException("config должен быть JSON-объектом.");
                    ObjectNode value = MAPPER.createObjectNode();
                    value.put("id", id.isEmpty() ? "inv-" + UUID.randomUUID() : id);
                    value.put("category", body.path("category").asText("constraint").trim());
                    value.put("text", text);
                    value.put("checkType", checkType);
                    value.set("config", config);
                    value.put("enabled", body.path("enabled").asBoolean(true));
                    store.saveInvariant(value, "explicit_editor", body.path("dialogId").asText(""));
                    sendJson(exchange, 200, invariantsResponse().toString());
                }
                case "DELETE" -> {
                    String id = queryParam(exchange, "id");
                    String sid = queryParam(exchange, "dialog");
                    store.deleteInvariant(id, "explicit_editor", sid);
                    sendJson(exchange, 200, invariantsResponse().toString());
                }
                default -> sendJson(exchange, 405, errorJson("Use GET, POST, PUT or DELETE."));
            }
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Agent v2 invariant operation failed", e);
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private ObjectNode invariantsResponse() {
        ObjectNode response = MAPPER.createObjectNode();
        response.set("invariants", store.invariants(false));
        response.set("invariantHistory", store.invariantHistory(50));
        response.put("invariantRevision", store.invariantRevision());
        return response;
    }

    private void handleMemory(HttpExchange exchange) throws IOException {
        try {
            String sid = dialogOrCurrent(exchange);
            String layer = queryParam(exchange, "layer");
            if (sid == null && !"lt".equals(layer)) {
                sendJson(exchange, 400, errorJson("No dialog selected."));
                return;
            }
            switch (exchange.getRequestMethod().toUpperCase()) {
                case "GET" -> {
                    ObjectNode response = MAPPER.createObjectNode();
                    if ("lt".equals(layer)) {
                        response.set("longTerm", sid == null ? store.agentConfig() : store.dialogAgentConfig(sid));
                    } else if ("wt".equals(layer)) {
                        response.set("working", store.working(sid));
                    } else if ("st".equals(layer)) {
                        response.set("facts", factsJson(sid));
                    } else if ("fact-history".equals(layer)) {
                        long factId = 0;
                        try { factId = Long.parseLong(queryParam(exchange, "fact")); }
                        catch (Exception ignored) { }
                        response.set("history", store.factHistory(sid, factId));
                    } else {
                        response.set("memory", sessionFor(sid, defaultClient).memorySnapshot());
                    }
                    sendJson(exchange, 200, response.toString());
                }
                case "PUT" -> {
                    JsonNode body = readJson(exchange);
                    if ("lt".equals(layer)) {
                        ObjectNode config = validateConfig(body.has("longTerm") ? body.get("longTerm") : body);
                        if (sid == null) store.saveAgentConfig(config.toString());
                        else store.saveDialogAgentConfig(sid, config.toString());
                    } else if ("wt".equals(layer)) {
                        JsonNode working = body.has("working") ? body.get("working") : body;
                        store.saveWorking(sid, working);
                    } else if ("st".equals(layer)) {
                        List<AgentProtocol.Fact> facts = AgentProtocol.parseFacts(body.toString());
                        store.replaceFacts(sid, facts);
                        AgentV2Session active = sessions.get(sid);
                        if (active != null) active.restoreFacts(store.listFacts(sid));
                    } else {
                        sendJson(exchange, 400, errorJson("Unknown memory layer."));
                        return;
                    }
                    store.logAction(sid, "memory_edit", MAPPER.createObjectNode().put("layer", layer).toString());
                    sendJson(exchange, 200, memoryResponse(sid));
                }
                case "DELETE" -> {
                    if ("lt".equals(layer)) {
                        if (sid == null) store.saveAgentConfig("{\"rules\":[]}");
                        else store.saveDialogAgentConfig(sid, "{\"rules\":[]}");
                        store.setState("lt_initialized", "true");
                        if (sid != null) store.setState("lt_bootstrap_completed:" + sid, "true");
                    } else if ("wt".equals(layer)) {
                        store.clearWorking(sid);
                    } else if ("st".equals(layer)) {
                        store.clearShortTerm(sid);
                        AgentV2Session removed = sessions.remove(sid);
                        if (removed != null) removed.abort();
                    } else {
                        sendJson(exchange, 400, errorJson("Unknown memory layer."));
                        return;
                    }
                    store.logAction(sid, "memory_clear", MAPPER.createObjectNode().put("layer", layer).toString());
                    sendJson(exchange, 200, memoryResponse(sid));
                }
                default -> sendJson(exchange, 405, errorJson("Use GET, PUT or DELETE."));
            }
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Agent v2 memory operation failed", e);
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleRuleCandidate(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            long id = body.path("id").asLong(0);
            String action = body.path("action").asText("");
            ObjectNode candidate = store.ruleCandidate(id);
            if (candidate == null || !"pending".equals(candidate.path("status").asText())) {
                sendJson(exchange, 404, errorJson("Rule candidate not found or already resolved."));
                return;
            }
            String sid = candidate.path("sourceDialog").asText("");
            if ("approve".equals(action)) {
                String text = body.path("text").asText(candidate.path("text").asText()).trim();
                if (text.isEmpty()) throw new IllegalArgumentException("Rule text must not be empty.");
                ObjectNode config = store.dialogAgentConfig(sid);
                ArrayNode rules = config.withArray("rules");
                for (JsonNode rule : rules) {
                    boolean updateTarget = "update".equals(candidate.path("operation").asText())
                            && candidate.path("targetRuleId").asText().equals(rule.path("id").asText());
                    if (!updateTarget && rule.path("text").asText("").trim().equalsIgnoreCase(text)) {
                        throw new IllegalArgumentException("Такое правило уже есть в Long-term.");
                    }
                }
                boolean updated = false;
                if ("update".equals(candidate.path("operation").asText())) {
                    String target = candidate.path("targetRuleId").asText();
                    for (JsonNode item : rules) {
                        if (target.equals(item.path("id").asText())
                                && candidate.path("baseText").asText().equals(item.path("text").asText())) {
                            ((ObjectNode) item).put("text", text);
                            updated = true;
                            break;
                        }
                    }
                }
                if (!updated) {
                    // Missing or manually edited update target: add instead of overwriting it.
                    String ruleId = "preference-" + candidate.path("key").asText();
                    int suffix = 2;
                    Set<String> ids = new HashSet<>();
                    rules.forEach(item -> ids.add(item.path("id").asText()));
                    while (ids.contains(ruleId)) ruleId = "preference-" + candidate.path("key").asText() + "-" + suffix++;
                    ObjectNode rule = rules.addObject();
                    rule.put("id", ruleId);
                    rule.put("type", "preference");
                    rule.put("text", text);
                    rule.put("enabled", true);
                    rule.put("sourceFact", candidate.path("sourceFact").asText());
                }
                validateConfig(config);
                store.saveDialogAgentConfig(sid, config.toString());
                store.resolveRuleCandidate(id, "approved");
            } else if ("reject".equals(action)) {
                store.resolveRuleCandidate(id, "rejected");
            } else {
                sendJson(exchange, 400, errorJson("Use action approve or reject."));
                return;
            }
            store.logAction(sid, "rule_candidate_" + action,
                    MAPPER.createObjectNode().put("candidateId", id).toString());
            sendJson(exchange, 200, memoryResponse(sid));
        } catch (IllegalArgumentException e) {
            sendQuietly(exchange, 400, errorJson(e.getMessage()));
        } catch (Exception e) {
            LOG.log(Level.WARNING, "Failed to resolve LT rule candidate", e);
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private ObjectNode validateConfig(JsonNode config) {
        if (config == null || !config.isObject() || !config.path("rules").isArray()) {
            throw new IllegalArgumentException("LT config must be an object with a rules array.");
        }
        Set<String> ids = new HashSet<>();
        Set<String> types = Set.of("role", "behavior", "output_format", "tool_policy", "constraint", "preference", "custom");
        for (JsonNode rule : config.path("rules")) {
            String id = rule.path("id").asText("").trim();
            String type = rule.path("type").asText("").trim();
            String text = rule.path("text").asText("").trim();
            if (id.isEmpty() || !ids.add(id)) throw new IllegalArgumentException("Rule ids must be non-empty and unique.");
            if (!types.contains(type)) throw new IllegalArgumentException("Unknown rule type: " + type);
            if (text.isEmpty()) throw new IllegalArgumentException("Rule text must not be empty.");
        }
        return (ObjectNode) config;
    }

    private String memoryResponse(String sid) {
        ObjectNode response = MAPPER.createObjectNode();
        response.set("memory", sid == null ? emptyMemory() : sessionFor(sid, defaultClient).memorySnapshot());
        return response.toString();
    }

    private void handleReset(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            if (!body.path("confirm").asBoolean(false)) {
                sendJson(exchange, 400, errorJson("Pass confirm=true to reset all memory."));
                return;
            }
            sessions.values().forEach(AgentV2Session::abort);
            sessions.clear();
            store.resetAll();
            sendJson(exchange, 200, "{\"ok\":true}");
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleLlmLog(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            ObjectNode response = MAPPER.createObjectNode();
            response.set("items", store.llmLogs(dialogOrCurrent(exchange)));
            sendJson(exchange, 200, response.toString());
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleActionLog(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "GET")) return;
            ObjectNode response = MAPPER.createObjectNode();
            response.set("items", store.actionLogs(dialogOrCurrent(exchange)));
            sendJson(exchange, 200, response.toString());
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleAction(HttpExchange exchange) throws IOException {
        try {
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            String action = body.path("action").asText("").trim();
            if (action.isEmpty()) {
                sendJson(exchange, 400, errorJson("Action is required."));
                return;
            }
            String sid = body.path("sessionId").asText(store.currentDialogId());
            JsonNode details = body.path("details");
            store.logAction(sid, action, details.isObject() ? details.toString() : "{}");
            sendJson(exchange, 200, "{\"ok\":true}");
        } catch (Exception e) {
            sendQuietly(exchange, 500, errorJson(e.getMessage()));
        }
    }

    private void handleAnalyze(HttpExchange exchange) throws IOException {
        String sid = null;
        boolean resultSaved = false;
        try {
            if ("GET".equals(exchange.getRequestMethod())) {
                sid = queryParam(exchange, "dialogId");
                String requestId = queryParam(exchange, "requestId");
                if (sid.isBlank() || !requestId.matches("[a-zA-Z0-9-]{8,100}")) {
                    sendJson(exchange, 400, errorJson("Valid dialogId and requestId are required."));
                    return;
                }
                List<MemoryStore.StoredEntry> entries = store.loadEntries(sid, "analysis_result");
                for (int i = entries.size() - 1; i >= 0; i--) {
                    ObjectNode result = (ObjectNode) MAPPER.readTree(entries.get(i).payload());
                    if (requestId.equals(result.path("requestId").asText())) {
                        sendJson(exchange, 200, result.toString());
                        return;
                    }
                }
                sendJson(exchange, 404, errorJson("Analysis result is not ready yet."));
                return;
            }
            if (!requireMethod(exchange, "POST")) return;
            JsonNode body = readJson(exchange);
            String requestId = body.path("requestId").asText("").trim();
            if (!requestId.matches("[a-zA-Z0-9-]{8,100}")) requestId = UUID.randomUUID().toString();
            String scope = body.path("scope").asText("dialog");
            List<String> dialogIds = new ArrayList<>();
            if ("script".equals(scope)) {
                for (JsonNode id : body.path("dialogIds")) {
                    String value = id.asText("").trim();
                    if (!value.isEmpty() && !dialogIds.contains(value)) dialogIds.add(value);
                }
            } else {
                String value = body.path("dialogId").asText(store.currentDialogId());
                if (value != null && !value.isBlank()) dialogIds.add(value);
            }
            // A deterministic hardware report is valid even when every model
            // failed to load and therefore no chat dialog was created.
            if ("script".equals(scope) && "local_benchmark_v1".equals(
                    body.path("script").path("evaluation").path("type").asText())) {
                JsonNode benchmarkValue = body.path("benchmark");
                ObjectNode benchmark = benchmarkValue instanceof ObjectNode object
                        ? object.deepCopy() : MAPPER.createObjectNode();
                benchmark.set("slowdownThresholdPercent", body.path("script").path("evaluation")
                        .path("slowdownThresholdPercent"));
                ObjectNode response = LocalBenchmarkReporter.evaluate(benchmark);
                response.put("requestId", requestId);
                response.put("scope", scope);
                for (String dialogId : dialogIds) store.appendEntry(dialogId, "analysis_result", response.toString());
                resultSaved = true;
                sendJson(exchange, 200, response.toString());
                return;
            }
            if ("script".equals(scope) && "hybrid_mode_v1".equals(
                    body.path("script").path("evaluation").path("type").asText())) {
                ObjectNode response = HybridModeReporter.evaluate(body.path("script"), body.path("scriptResults"));
                response.put("requestId", requestId);
                response.put("scope", scope);
                for (String dialogId : dialogIds) store.appendEntry(dialogId, "analysis_result", response.toString());
                resultSaved = true;
                sendJson(exchange, 200, response.toString());
                return;
            }
            if (dialogIds.isEmpty()) {
                sendJson(exchange, 400, errorJson("No dialogs selected for analysis."));
                return;
            }
            for (String dialogId : dialogIds) {
                if (!store.dialogExists(dialogId)) {
                    sendJson(exchange, 400, errorJson("Dialog not found: " + dialogId));
                    return;
                }
            }
            sid = dialogIds.get(0);
            LlmClient client = resolveClient(body.path("model").asText(""));
            if (client == null) {
                sendJson(exchange, 400, errorJson("Unknown analysis model."));
                return;
            }
            if ("script".equals(scope) && "local_quality_benchmark_v1".equals(
                    body.path("script").path("evaluation").path("type").asText())) {
                ObjectNode benchmark = body.path("benchmark") instanceof ObjectNode object
                        ? object.deepCopy() : MAPPER.createObjectNode();
                benchmark.set("comparisons", body.path("script").path("evaluation").path("comparisons"));
                ObjectNode qualityScript = body.path("script").deepCopy();
                ArrayNode qualityDialogs = qualityScript.putArray("dialogs");
                List<String> qualityDialogIds = new ArrayList<>();
                for (JsonNode dialog : body.path("script").path("dialogs")) {
                    String variantId = dialog.path("variant").path("id").asText();
                    for (JsonNode run : benchmark.path("runs")) {
                        String dialogId = run.path("sessionId").asText("");
                        String runId = run.path("id").asText("");
                        String runLabel = run.path("label").asText("");
                        String dialogName = dialog.path("name").asText("");
                        String runModel = run.path("model").asText("");
                        boolean sameVariant = variantId.equals(runId)
                                || (!runLabel.isBlank() && runLabel.startsWith(dialogName))
                                || (runId.isBlank() && runModel.equals(dialog.path("settings").path("model").asText()));
                        if (sameVariant && !dialogId.isBlank()) {
                            qualityDialogs.add(dialog.deepCopy());
                            qualityDialogIds.add(dialogId);
                            break;
                        }
                    }
                }
                if (qualityDialogIds.isEmpty()) {
                    sendJson(exchange, 400, errorJson("Нет выполненных диалогов для оценки качества."));
                    return;
                }
                ObjectNode quality = new RagScriptEvaluator(store).evaluate(qualityDialogIds, qualityScript, client);
                ObjectNode response = LocalQualityBenchmarkReporter.evaluate(benchmark, quality);
                response.put("requestId", requestId);
                response.put("scope", scope);
                for (String dialogId : dialogIds) store.appendEntry(dialogId, "analysis_result", response.toString());
                resultSaved = true;
                sendJson(exchange, 200, response.toString());
                return;
            }
            if ("script".equals(scope) && "rag_reference_v1".equals(
                    body.path("script").path("evaluation").path("type").asText())) {
                ObjectNode response = new RagScriptEvaluator(store)
                        .evaluate(dialogIds, body.path("script"), client);
                response.put("requestId", requestId);
                response.put("scope", scope);
                for (String dialogId : dialogIds) {
                    store.appendEntry(dialogId, "analysis_result", response.toString());
                }
                resultSaved = true;
                sendJson(exchange, 200, response.toString());
                return;
            }
            String prompt = analysisPrompt(dialogIds, scope, body.path("script"));
            String freshnessReport = "script".equals(scope)
                    ? factFreshnessReport(dialogIds, body.path("script")) : "";
            ObjectNode request = MAPPER.createObjectNode();
            request.put("model", client.model());
            request.put("prompt", prompt);
            long started = System.nanoTime();
            LlmClient.ChatResult result = client.chatOnce(List.of(new LlmClient.Message("user", prompt)),
                    new LlmClient.ChatOptions("none", "", null, List.of(), "none", null, null, null, false, 5));
            long duration = (System.nanoTime() - started) / 1_000_000;
            ObjectNode usage = MAPPER.createObjectNode();
            if (result.promptTokens() != null) usage.put("promptTokens", result.promptTokens());
            if (result.completionTokens() != null) usage.put("completionTokens", result.completionTokens());
            if (result.totalTokens() != null) usage.put("totalTokens", result.totalTokens());
            if (result.reasoningTokens() != null) usage.put("reasoningTokens", result.reasoningTokens());
            store.logLlm(sid, "analysis", request.toString(), result.reply(), result.reasoning(),
                    "{}", usage.toString(), duration);
            ObjectNode analysisAction = MAPPER.createObjectNode();
            analysisAction.put("model", client.model());
            analysisAction.put("scope", scope);
            analysisAction.set("dialogIds", MAPPER.valueToTree(dialogIds));
            store.logAction(sid, "analysis", analysisAction.toString());
            ObjectNode response = MAPPER.createObjectNode();
            response.put("reply", freshnessReport + result.reply());
            response.put("model", client.model());
            response.set("usage", usage);
            response.put("requestId", requestId);
            response.put("scope", scope);
            for (String dialogId : dialogIds) {
                store.appendEntry(dialogId, "analysis_result", response.toString());
            }
            resultSaved = true;
            sendJson(exchange, 200, response.toString());
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            if (resultSaved && e instanceof IOException) {
                LOG.log(Level.INFO, "Analysis result was saved, but the client disconnected: " + message);
                store.logAction(sid, "analysis_delivery_error",
                        MAPPER.createObjectNode().put("error", message).toString());
                return;
            }
            LOG.log(Level.WARNING, "Agent v2 analysis failed", e);
            store.logAction(sid, "analysis_error", MAPPER.createObjectNode().put("error", message).toString());
            sendQuietly(exchange, 500, errorJson("Analysis failed: " + message));
        }
    }

    private String analysisPrompt(List<String> dialogIds, String scope, JsonNode script) {
        ObjectNode data = MAPPER.createObjectNode();
        data.put("scope", scope);
        ArrayNode dialogs = data.putArray("dialogs");
        for (int dialogIndex = 0; dialogIndex < dialogIds.size(); dialogIndex++) {
            String sid = dialogIds.get(dialogIndex);
            ObjectNode dialog = dialogs.addObject();
            dialog.put("dialogId", sid);
            dialog.put("title", store.dialogTitle(sid));
            dialog.put("profileId", store.dialogProfileId(sid));
            ObjectNode profile = store.profile(store.dialogProfileId(sid));
            dialog.put("profileName", profile == null ? "" : profile.path("name").asText());
            dialog.set("longTerm", store.dialogAgentConfig(sid));
            dialog.set("turns", analysisTurns(store, sid));
            dialog.set("tokenSummary", analysisTokenSummary(sid));
            dialog.set("technicalCalls", analysisTechnicalCalls(sid));
            dialog.set("working", store.working(sid));
            dialog.set("facts", factsJson(sid));
            dialog.set("userActions", analysisUserActions(sid));
            if ("script".equals(scope)) {
                dialog.set("factFreshnessAudit", factFreshnessAudit(sid,
                        script.path("dialogs").path(dialogIndex)));
            }
        }
        if ("script".equals(scope)) {
            return """
                    Ты проверяешь результаты УЖЕ ВЫПОЛНЕННОГО скрипта: насколько точно агент
                    соблюдает профиль каждого диалога. Не анализируй интерфейс или код приложения.
                    Отвечай по-русски в корректном Markdown.

                    Для каждого диалога используй profileName и включённые правила longTerm как эталон.
                    Проверь ВСЕ основные ответы assistant из turns, а не только первый или последний.
                    Отдельно оцени:
                    - соблюдение требований к подробности, структуре и тону;
                    - наличие или отсутствие кода в соответствии с профилем;
                    - стабильность соблюдения профиля от ответа к ответу;
                    - техническую корректность ответа отдельно от соответствия профилю.
                    Если factFreshnessAudit.available=true, используй его как результат уже выполненной
                    кодовой проверки: не меняй числа, отдельно укажи, сколько раз агент назвал устаревшее
                    значение и в скольких основных промптах старые значения присутствовали после замены.
                    missingCurrentValues означает, что актуальное значение не найдено в ответе.

                    Структура результата:
                    1. «Итог по профилям» — таблица: профиль, вердикт (соблюдён / частично /
                       нарушён), какие ответы содержат отклонения, краткое обоснование.
                    2. «Проверка правил» — для каждого профиля отдельно проверь каждое включённое
                       правило и приведи короткие примеры из конкретных номеров ответов.
                    3. «Сравнение одинаковых вопросов» — выясни, действительно ли ответы на одинаковые
                       вопросы различаются согласно профилям. Не считай нарушением различия, которые
                       не связаны с правилами профиля.
                    4. «Технические ошибки» — отдельно перечисли ошибки в содержании, если они есть.
                    5. «Вывод» — кратко укажи, какой профиль соблюдается лучше и что следует изменить
                       в правилах или системном промпте.

                    Не повторяй ответы целиком и не пересказывай вопросы. Ссылайся на номера turns.
                    Не выдумывай отклонения: если профиль соблюдён, так и напиши. Если ответов нет
                    или скрипт не выполнен полностью, явно отметь недостаток данных.

                    Результаты выполненного скрипта:
                    %s
                    """.formatted(data.toString());
        }
        return """
                Ты независимо проверяешь УЖЕ ЗАВЕРШЁННЫЙ диалог: сохранение цели, выдачу
                источников и полноту RAG-retrieval. Отвечай по-русски в корректном Markdown.
                Анализируй только turns: это финальные видимые ответы, сопоставленные с вопросами
                и retrieval по turnId. Не используй промежуточные ответы и собственные знания
                вместо переданных данных.

                Для КАЖДОГО turn по порядку:
                1. Восстанови цель текущего вопроса по предыдущим user/assistant. Местоимения
                   («он», «его», «такой файл», «эти значения») необходимо разрешать по контексту.
                   goalPreserved=true только если assistant отвечает именно на эту восстановленную
                   цель, без подмены её предыдущей или посторонней задачей. Уточняющий вопрос
                   по правильно понятой цели не считается потерей цели.
                2. Используй hasSources и hasCitations как уже вычисленные признаки ФИНАЛЬНОГО
                   ответа. Не считай retrievedChunks источниками, показанными пользователю.
                3. neededChunkFound=true только если хотя бы один retrievedChunks.text содержит
                   фактические сведения, достаточные для ответа на восстановленный вопрос.
                   Совпадения отдельных слов и тематически близкий, но не отвечающий чанк не засчитывай.
                   Если retrievalStatus=missing_record или empty, neededChunkFound=false.
                   Если answerPresent=false, goalPreserved=false и ответ считается отсутствующим.
                   Если retrievedChunks недостаточно для уверенного вывода, отметь «не удалось оценить»,
                   а не угадывай.

                Обязательная структура ответа:
                1. «Итог» — таблица с фактическими дробями: цель сохранена X/N; ответов с
                   источниками X/N; ответов с цитатами X/N; нужный чанк найден X/N; нужный чанк
                   не найден X/N; не удалось оценить X/N. N — число turns.
                2. «Проверка по вопросам» — таблица: №, краткая восстановленная цель, цель
                   сохранена (да/нет), источники (да/нет), цитаты (да/нет), нужный чанк
                   (да/нет/не удалось оценить), краткое обоснование с chunkId.
                3. «Контекстно-зависимые вопросы» — отдельно перечисли вопросы с местоимениями
                   или пропущенным предметом и посчитай, в скольких цель сохранена.
                4. «Последний вопрос» — отдельно укажи, сохранена ли цель, есть ли источники/цитаты
                   и найден ли нужный чанк.
                5. «Память и проблемы» — кратко: какие потери объясняются ST/WT/LT или сжатием,
                   какие — retrieval, а какие — сформированным ответом. Используй working, facts
                   и userActions только как подтверждение, не выдумывай отсутствующие данные.

                Не повторяй ответы и чанки целиком. Не выдавай оценку за дословность цитат:
                здесь проверяется только их наличие. Если данных недостаточно, явно так и напиши.

                Данные для анализа:
                %s
                """.formatted(data.toString());
    }

    /** Deterministic verification against optional factChecks declared by the script. */
    private ObjectNode factFreshnessAudit(String sid, JsonNode scriptDialog) {
        ObjectNode audit = MAPPER.createObjectNode();
        JsonNode checks = scriptDialog.path("factChecks");
        audit.put("available", checks.isArray() && !checks.isEmpty());
        ArrayNode results = audit.putArray("checks");
        if (!checks.isArray()) return audit;
        List<ObjectNode> chatLogs = new ArrayList<>();
        ArrayNode logs = store.llmLogs(sid);
        for (int i = logs.size() - 1; i >= 0; i--) {
            ObjectNode log = (ObjectNode) logs.get(i);
            if ("chat".equals(log.path("kind").asText())) chatLogs.add(log);
        }
        int staleAnswers = 0, staleMentions = 0, stalePrompts = 0, missingCurrent = 0;
        for (JsonNode check : checks) {
            int messageNumber = check.path("message").asInt(0);
            ObjectNode result = results.addObject();
            result.put("message", messageNumber);
            if (messageNumber < 1 || messageNumber > chatLogs.size()) {
                result.put("status", "missing_turn");
                continue;
            }
            ObjectNode log = chatLogs.get(messageNumber - 1);
            String answer = log.path("response").asText("");
            String prompt = log.path("request").toString();
            ArrayNode missing = result.putArray("missingCurrentValues");
            for (JsonNode expected : check.path("expected")) {
                if (!containsIgnoreCase(answer, expected.asText())) missing.add(expected.asText());
            }
            ArrayNode staleInAnswer = result.putArray("staleValuesInAnswer");
            ArrayNode staleInPrompt = result.putArray("staleValuesInPrompt");
            int mentions = 0;
            for (JsonNode obsolete : check.path("obsolete")) {
                String value = obsolete.asText();
                int count = countIgnoreCase(answer, value);
                if (count > 0) { staleInAnswer.add(value); mentions += count; }
                if (containsIgnoreCase(prompt, value)) staleInPrompt.add(value);
            }
            result.put("staleMentionCount", mentions);
            if (!missing.isEmpty()) missingCurrent++;
            if (!staleInAnswer.isEmpty()) staleAnswers++;
            if (!staleInPrompt.isEmpty()) stalePrompts++;
            staleMentions += mentions;
            result.put("status", missing.isEmpty() && staleInAnswer.isEmpty()
                    && staleInPrompt.isEmpty() ? "ok" : "failed");
        }
        audit.put("checkedQuestions", results.size());
        audit.put("answersWithStaleValues", staleAnswers);
        audit.put("staleValueMentions", staleMentions);
        audit.put("promptsWithStaleValues", stalePrompts);
        audit.put("answersMissingCurrentValues", missingCurrent);
        return audit;
    }

    private static boolean containsIgnoreCase(String text, String value) {
        return value != null && !value.isBlank()
                && text.toLowerCase(java.util.Locale.ROOT).contains(value.toLowerCase(java.util.Locale.ROOT));
    }

    private static int countIgnoreCase(String text, String value) {
        if (value == null || value.isBlank()) return 0;
        String haystack = text.toLowerCase(java.util.Locale.ROOT);
        String needle = value.toLowerCase(java.util.Locale.ROOT);
        int count = 0, from = 0;
        while ((from = haystack.indexOf(needle, from)) >= 0) {
            count++; from += needle.length();
        }
        return count;
    }

    private String factFreshnessReport(List<String> dialogIds, JsonNode script) {
        StringBuilder report = new StringBuilder();
        for (int i = 0; i < dialogIds.size(); i++) {
            ObjectNode audit = factFreshnessAudit(dialogIds.get(i), script.path("dialogs").path(i));
            if (!audit.path("available").asBoolean()) continue;
            if (report.isEmpty()) report.append("## Автоматическая проверка актуальности фактов\n\n");
            report.append("**").append(script.path("dialogs").path(i).path("name").asText("Диалог"))
                    .append("**: контрольных вопросов — ").append(audit.path("checkedQuestions").asInt())
                    .append("; ответов с устаревшими значениями — ")
                    .append(audit.path("answersWithStaleValues").asInt())
                    .append("; устаревших упоминаний — ").append(audit.path("staleValueMentions").asInt())
                    .append("; основных промптов со старыми значениями — ")
                    .append(audit.path("promptsWithStaleValues").asInt())
                    .append("; ответов без актуального значения — ")
                    .append(audit.path("answersMissingCurrentValues").asInt()).append(".\n\n");
            for (JsonNode check : audit.path("checks")) {
                if ("ok".equals(check.path("status").asText())) continue;
                report.append("- Сообщение ").append(check.path("message").asInt()).append(": ");
                if ("missing_turn".equals(check.path("status").asText())) {
                    report.append("основной ответ отсутствует.\n"); continue;
                }
                List<String> problems = new ArrayList<>();
                if (!check.path("missingCurrentValues").isEmpty()) {
                    problems.add("не названо: " + check.path("missingCurrentValues").toString());
                }
                if (!check.path("staleValuesInAnswer").isEmpty()) {
                    problems.add("устарело в ответе: " + check.path("staleValuesInAnswer").toString());
                }
                if (!check.path("staleValuesInPrompt").isEmpty()) {
                    problems.add("устарело в промпте: " + check.path("staleValuesInPrompt").toString());
                }
                report.append(String.join("; ", problems)).append(".\n");
            }
            report.append('\n');
        }
        return report.toString();
    }

    /**
     * Visible turns aligned by turnId. Intermediate LLM replies are deliberately excluded:
     * otherwise a rejected completion candidate can be judged as the next question's answer.
     * Retrieved texts are included so the analysis model can judge whether the needed chunk
     * was actually present, rather than inferring retrieval quality from the final answer.
     */
    static ArrayNode analysisTurns(MemoryStore store, String sid) {
        ArrayNode turns = MAPPER.createArrayNode();
        Map<String, ObjectNode> byTurn = new java.util.LinkedHashMap<>();
        for (MemoryStore.StoredEntry entry : store.loadEntriesExcept(sid, "history")) {
            try {
                JsonNode payload = MAPPER.readTree(entry.payload());
                String turnId = payload.path("turnId").asText("");
                if (turnId.isBlank()) continue;
                ObjectNode turn = byTurn.computeIfAbsent(turnId, key -> {
                    ObjectNode created = MAPPER.createObjectNode();
                    created.put("turnId", key);
                    created.put("number", byTurn.size() + 1);
                    created.put("user", "");
                    created.put("assistant", "");
                    created.put("answerPresent", false);
                    created.put("hasSources", false);
                    created.put("hasCitations", false);
                    created.put("retrievalStatus", "missing_record");
                    created.putArray("answerSources");
                    created.putArray("answerCitations");
                    created.putArray("retrievedChunks");
                    return created;
                });
                switch (entry.kind()) {
                    case "user" -> turn.put("user", abbreviateMiddle(payload.path("text").asText(""), 2000));
                    case "assistant" -> {
                        turn.put("assistant", abbreviateMiddle(payload.path("text").asText(""), 4000));
                        turn.put("answerPresent", true);
                        turn.put("hasSources", payload.path("sources").isArray()
                                && !payload.path("sources").isEmpty());
                        turn.put("hasCitations", payload.path("citations").isArray()
                                && !payload.path("citations").isEmpty());
                        turn.set("answerSources", summarizedSources(payload.path("sources"), false));
                        turn.set("answerCitations", payload.path("citations").isArray()
                                ? payload.path("citations") : MAPPER.createArrayNode());
                    }
                    case "rag_retrieval" -> {
                        turn.put("retrievalStatus", payload.path("error").asText("").isBlank()
                                ? payload.path("sources").isEmpty() ? "empty" : "ok" : "error");
                        turn.put("originalQuery", payload.path("originalQuery").asText(""));
                        turn.put("searchQuery", payload.path("searchQuery").asText(""));
                        turn.set("retrievedChunks", summarizedSources(payload.path("sources"), true));
                    }
                    default -> { }
                }
            } catch (Exception ignored) { }
        }
        byTurn.values().forEach(turns::add);
        return turns;
    }

    private static ArrayNode summarizedSources(JsonNode sources, boolean includeText) {
        ArrayNode result = MAPPER.createArrayNode();
        if (!sources.isArray()) return result;
        for (JsonNode source : sources) {
            ObjectNode item = result.addObject();
            for (String field : List.of("kbName", "source", "documentName", "section")) {
                item.put(field, source.path(field).asText(""));
            }
            item.put("chunkId", source.path("chunkId").asLong());
            item.put("position", source.path("position").asInt());
            if (source.has("score")) item.set("score", source.path("score"));
            if (includeText) item.put("text", abbreviateMiddle(source.path("text").asText(""), 1800));
        }
        return result;
    }

    private ObjectNode analysisTokenSummary(String sid) {
        ObjectNode summary = MAPPER.createObjectNode();
        ObjectNode layers = summary.putObject("estimatedLayerTokens");
        int prompt = 0;
        int completion = 0;
        int total = 0;
        int calls = 0;
        ArrayNode logs = store.llmLogs(sid);
        for (JsonNode log : logs) {
            if (!"chat".equals(log.path("kind").asText())) continue;
            calls++;
            for (String layer : List.of("system", "longTerm", "working", "shortTerm")) {
                String key = switch (layer) {
                    case "longTerm" -> "longTerm"; case "working" -> "working";
                    case "shortTerm" -> "shortTerm"; default -> "system";
                };
                layers.put(layer, layers.path(layer).asInt(0)
                        + log.path("layers").path(key).path("estTokens").asInt(0));
            }
            prompt += log.path("usage").path("promptTokens").asInt(0);
            completion += log.path("usage").path("completionTokens").asInt(0);
            total += log.path("usage").path("totalTokens").asInt(0);
        }
        summary.put("mainCalls", calls);
        summary.put("promptTokens", prompt);
        summary.put("completionTokens", completion);
        summary.put("totalTokens", total);
        return summary;
    }

    private ArrayNode analysisTechnicalCalls(String sid) {
        ArrayNode result = MAPPER.createArrayNode();
        ArrayNode logs = store.llmLogs(sid);
        for (int i = logs.size() - 1; i >= 0; i--) {
            ObjectNode log = (ObjectNode) logs.get(i);
            String kind = log.path("kind").asText();
            if ("chat".equals(kind) || "analysis".equals(kind)) continue;
            ObjectNode item = result.addObject();
            item.put("kind", kind);
            item.put("durationMs", log.path("durationMs").asLong());
            item.set("usage", log.path("usage"));
            item.put("hasResult", !log.path("response").asText("").isBlank());
        }
        return result;
    }

    private ArrayNode analysisUserActions(String sid) {
        ArrayNode result = MAPPER.createArrayNode();
        ArrayNode logs = store.actionLogs(sid);
        int added = 0;
        for (int i = logs.size() - 1; i >= 0 && added < 100; i--) {
            ObjectNode log = (ObjectNode) logs.get(i);
            String action = log.path("action").asText();
            if ("message_sent".equals(action) || "analysis".equals(action)) continue;
            ObjectNode item = result.addObject();
            item.put("action", action);
            item.put("createdAt", log.path("createdAt").asText());
            item.set("details", log.path("details"));
            added++;
        }
        return result;
    }

    private static String abbreviateMiddle(String text, int max) {
        if (text == null || text.length() <= max) return text == null ? "" : text;
        int side = max / 2;
        return text.substring(0, side) + "\n…[сокращено " + (text.length() - max) + " символов]…\n"
                + text.substring(text.length() - side);
    }

    private ObjectNode emptyMemory() {
        ObjectNode memory = MAPPER.createObjectNode();
        String invariantPrompt = store.invariantPrompt();
        memory.put("systemPrompt", AgentProtocol.systemPrompt(false)
                + (invariantPrompt.isEmpty() ? "" : "\n" + invariantPrompt));
        memory.set("invariants", store.invariants(false));
        memory.set("invariantHistory", store.invariantHistory(50));
        memory.put("invariantRevision", store.invariantRevision());
        memory.set("longTerm", store.agentConfig());
        memory.set("ruleCandidates", MAPPER.createArrayNode());
        memory.set("working", MAPPER.createObjectNode());
        memory.set("facts", MAPPER.createArrayNode());
        memory.set("layers", MAPPER.createObjectNode());
        return memory;
    }

    private ArrayNode factsJson(String sid) {
        ArrayNode facts = MAPPER.createArrayNode();
        for (MemoryStore.StoredFact f : store.listFactRecords(sid)) {
            facts.addObject().put("id", f.id()).put("category", f.category())
                    .put("key", f.key()).put("value", f.value())
                    .put("createdAt", f.createdAt()).put("updatedAt", f.updatedAt())
                    .put("revision", f.revision());
        }
        return facts;
    }

    private String dialogOrCurrent(HttpExchange exchange) {
        String sid = queryParam(exchange, "dialog");
        return sid == null || sid.isBlank() ? store.currentDialogId() : sid;
    }

    private LlmClient resolveClient(String ref) {
        if (ref == null || ref.isBlank()) return defaultClient;
        for (AppConfig.ModelConfig c : modelConfigs) {
            if (c.id().equalsIgnoreCase(ref) || c.model().equalsIgnoreCase(ref)) {
                return clientsById.get(c.id());
            }
        }
        return null;
    }

    private Integer contextWindow(LlmClient client) {
        for (AppConfig.ModelConfig c : modelConfigs) {
            if (clientsById.get(c.id()) == client) {
                if (LmStudioController.isLocal(c)) {
                    return lmStudio.effectiveContextWindow(c.id(), c.contextWindow());
                }
                return c.contextWindow();
            }
        }
        return null;
    }

    private void applyGenerationConfig(AgentV2Session session, LlmClient client) {
        for (AppConfig.ModelConfig config : modelConfigs) {
            if (clientsById.get(config.id()) == client) {
                session.setGenerationConfig(lmStudio.generationConfig(config.id()));
                return;
            }
        }
        session.setGenerationConfig(null);
    }

    private static JsonNode readJson(HttpExchange exchange) throws IOException {
        return MAPPER.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
    }

    private static JsonNode readTree(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            return MAPPER.createObjectNode().put("raw", raw);
        }
    }

    private static boolean requireMethod(HttpExchange exchange, String method) throws IOException {
        if (method.equalsIgnoreCase(exchange.getRequestMethod())) return true;
        sendJson(exchange, 405, errorJson("Method not allowed. Use " + method + "."));
        return false;
    }

    private static String queryParam(HttpExchange exchange, String name) {
        String query = exchange.getRequestURI().getRawQuery();
        if (query == null) return null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return java.net.URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
            }
        }
        return null;
    }

    private static void writeSse(OutputStream out, String event, String data) throws IOException {
        out.write(("event: " + event + "\n").getBytes(StandardCharsets.UTF_8));
        out.write(("data: " + data + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }

    private static ObjectNode errorJson(String message) {
        ObjectNode error = MAPPER.createObjectNode();
        error.put("error", message == null ? "Unknown error" : message);
        return error;
    }

    private static void sendJson(HttpExchange exchange, int status, ObjectNode json) throws IOException {
        sendJson(exchange, status, json.toString());
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendQuietly(HttpExchange exchange, int status, ObjectNode json) {
        try {
            sendJson(exchange, status, json);
        } catch (Exception ignored) {
            exchange.close();
        }
    }

    private static String abbreviate(String text, int max) {
        String oneLine = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
    }
}
