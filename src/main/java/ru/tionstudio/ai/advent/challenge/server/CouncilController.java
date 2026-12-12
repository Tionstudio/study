package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.config.AppConfig;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

/** Streaming, local-only backend for the three-person council application. */
public final class CouncilController {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Logger LOG = Logger.getLogger(CouncilController.class.getName());
    private static final ScheduledExecutorService HEARTBEATS = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "council-heartbeat");
        thread.setDaemon(true);
        return thread;
    });
    private static final String MODEL_ID = "qwen36";
    private static final Map<String, String> ROLES = Map.of(
            "analyst", "Аналитик",
            "skeptic", "Скептик",
            "practitioner", "Практик",
            "synthesis", "Общий вывод");

    private final LlmClient client;
    private final Map<String, Run> runs = new ConcurrentHashMap<>();

    public CouncilController(Map<String, LlmClient> clients, List<AppConfig.ModelConfig> configs) {
        AppConfig.ModelConfig config = configs.stream()
                .filter(c -> MODEL_ID.equals(c.id())).findFirst()
                .orElseThrow(() -> new IllegalStateException("Для совета нужна конфигурация qwen36."));
        if (!LmStudioController.isLocal(config)) {
            throw new IllegalStateException("Совет разрешает только локальную модель qwen36.");
        }
        this.client = clients.get(MODEL_ID);
    }

    public void register(HttpServer server) {
        server.createContext("/api/v2/council/chat", this::chat);
        server.createContext("/api/v2/council/cancel", this::cancel);
    }

    private void chat(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "Method not allowed");
            return;
        }
        JsonNode body;
        try {
            body = MAPPER.readTree(exchange.getRequestBody());
        } catch (Exception e) {
            sendJson(exchange, 400, "Некорректный JSON запроса.");
            return;
        }
        String problem = body.path("problem").asText("").trim();
        String role = body.path("role").asText("");
        if (problem.length() < 10 || problem.length() > 8000 || !ROLES.containsKey(role)) {
            sendJson(exchange, 400, "Опишите ситуацию (10–8000 символов) и выберите корректную роль.");
            return;
        }
        String runId = body.path("runId").asText("").trim();
        if (runId.isBlank() || runId.length() > 80) runId = UUID.randomUUID().toString();
        Run run = new Run();
        if (runs.putIfAbsent(runId, run) != null) {
            sendJson(exchange, 409, "Этот запрос уже выполняется.");
            return;
        }
        exchange.getResponseHeaders().set("Content-Type", "text/event-stream; charset=utf-8");
        exchange.getResponseHeaders().set("Cache-Control", "no-cache, no-transform");
        exchange.getResponseHeaders().set("X-Accel-Buffering", "no");
        exchange.sendResponseHeaders(200, 0);
        long started = System.nanoTime();
        ScheduledFuture<?> heartbeat = HEARTBEATS.scheduleAtFixedRate(() -> {
            if (run.cancelled) return;
            try {
                synchronized (exchange) {
                    exchange.getResponseBody().write(": keep-alive\n\n".getBytes(StandardCharsets.UTF_8));
                    exchange.getResponseBody().flush();
                }
            } catch (IOException e) {
                run.cancel();
            }
        }, 15, 15, TimeUnit.SECONDS);
        try {
            event(exchange, "start", MAPPER.createObjectNode().put("runId", runId).put("role", role));
            List<LlmClient.Message> messages = messages(problem, role, body.path("answers"));
            LlmClient.ChatOptions options = new LlmClient.ChatOptions(
                    "none", "", 700, List.of(), "none", 0.45, 0.9, 1.12, true, 4);
            LlmClient.ChatResult result = client.chatStream(messages, options,
                    token -> {
                        if (!run.cancelled) {
                            try {
                                ObjectNode data = MAPPER.createObjectNode().put("text", token);
                                event(exchange, "token", data);
                            } catch (IOException e) {
                                run.cancel();
                                throw new StreamDisconnected(e);
                            }
                        }
                    }, reasoning -> { }, run::track, () -> run.cancelled);
            if (run.cancelled) {
                event(exchange, "cancelled", MAPPER.createObjectNode());
                return;
            }
            if (result.reply().isBlank()) throw new IOException("Модель вернула пустой ответ.");
            ObjectNode done = MAPPER.createObjectNode();
            done.put("answer", result.reply());
            done.put("durationMs", Duration.ofNanos(System.nanoTime() - started).toMillis());
            if (result.completionTokens() != null) done.put("completionTokens", result.completionTokens());
            if (result.promptTokens() != null) done.put("promptTokens", result.promptTokens());
            event(exchange, "done", done);
        } catch (Exception e) {
            if (run.cancelled || e instanceof InterruptedException || causedByDisconnect(e)) {
                try { event(exchange, "cancelled", MAPPER.createObjectNode()); } catch (IOException ignored) { }
            } else {
                LOG.warning("Council request failed: " + safeMessage(e));
                try {
                    event(exchange, "error", MAPPER.createObjectNode()
                            .put("message", friendlyError(e)));
                } catch (IOException ignored) { }
            }
        } finally {
            heartbeat.cancel(true);
            if (run.cancelled) LOG.info("Council request cancelled: " + runId + ", role=" + role);
            runs.remove(runId, run);
            exchange.close();
        }
    }

    private List<LlmClient.Message> messages(String problem, String role, JsonNode answers) {
        List<LlmClient.Message> messages = new ArrayList<>();
        messages.add(new LlmClient.Message("system", """
                Ты участвуешь в небольшом совете по ситуации пользователя. Отвечай по-русски.
                Не рассуждай вслух, не показывай внутренние размышления, не используй инструменты.
                Дай содержательный, конкретный ответ объёмом до 220 слов. Не повторяй вопрос.
                Не выдумывай факты; отделяй предположения от известных данных.
                """));
        String instruction = switch (role) {
            case "analyst" -> "Ты — Аналитик. Выдели факты, неизвестные, причинно-следственные связи и 2–3 важных наблюдения. Не предлагай пока подробный план.";
            case "skeptic" -> "Ты — Скептик. Проверь слабые допущения, риски, цену ошибки и возможные негативные сценарии. Будь критичным, но конструктивным.";
            case "practitioner" -> "Ты — Практик. Предложи конкретный следующий шаг и короткий реалистичный план. Учитывай ограничения и критерии успеха.";
            case "synthesis" -> "Ты — модератор совета. Сопоставь мнения ниже, убери повторы и дай общий вывод: суть, важный риск, первый шаг. Не создавай четвёртое независимое мнение.";
            default -> throw new IllegalArgumentException("Unknown role");
        };
        StringBuilder user = new StringBuilder(instruction).append("\n\nСитуация пользователя:\n").append(problem);
        for (String previous : List.of("analyst", "skeptic", "practitioner")) {
            String answer = answers.path(previous).asText("").trim();
            if (!answer.isBlank()) {
                user.append("\n\n").append(ROLES.get(previous)).append(":\n")
                        .append(answer.substring(0, Math.min(answer.length(), 3000)));
            }
        }
        messages.add(new LlmClient.Message("user", user.toString()));
        return messages;
    }

    private void cancel(HttpExchange exchange) throws IOException {
        if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
            sendJson(exchange, 405, "Method not allowed");
            return;
        }
        String runId = "";
        try {
            JsonNode body = MAPPER.readTree(exchange.getRequestBody());
            runId = body.path("runId").asText("");
        } catch (Exception ignored) { }
        Run run = runs.get(runId);
        if (run != null) run.cancel();
        sendJson(exchange, 200, "OK");
    }

    private static void event(HttpExchange exchange, String type, ObjectNode data) throws IOException {
        String payload = "event: " + type + "\ndata: " + MAPPER.writeValueAsString(data) + "\n\n";
        synchronized (exchange) {
            exchange.getResponseBody().write(payload.getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
        }
    }

    private static void sendJson(HttpExchange exchange, int status, String message) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(MAPPER.createObjectNode().put("message", message));
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static String friendlyError(Exception e) {
        String message = safeMessage(e);
        if (message.contains("LLM request timed out")) return "Модель не ответила вовремя. Повторите эту карточку или сократите описание.";
        if (message.contains("Connection")) return "Связь с LM Studio прервана. Проверьте сервер и повторите эту карточку.";
        if (message.contains("repetition")) return "Модель начала повторяться, поэтому генерация остановлена. Повторите эту карточку.";
        return "Локальная модель не смогла завершить ответ: " + message;
    }

    private static boolean causedByDisconnect(Exception e) {
        // An upstream LM Studio reset is a model failure, not proof that the
        // browser disconnected. Only our failed SSE write confirms the latter.
        return e instanceof StreamDisconnected || safeMessage(e).contains("cancelled by user");
    }

    private static String safeMessage(Throwable e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : e.getMessage();
    }

    private static final class Run {
        private volatile boolean cancelled;
        private final AtomicReference<AutoCloseable> connection = new AtomicReference<>();

        private void track(AutoCloseable next) {
            connection.set(next);
            if (cancelled && next != null) close(next);
        }

        private void cancel() {
            cancelled = true;
            AutoCloseable active = connection.get();
            if (active != null) close(active);
        }

        private static void close(AutoCloseable active) {
            try { active.close(); } catch (Exception ignored) { }
        }
    }

    private static final class StreamDisconnected extends RuntimeException {
        private StreamDisconnected(IOException cause) { super(cause); }
    }
}
