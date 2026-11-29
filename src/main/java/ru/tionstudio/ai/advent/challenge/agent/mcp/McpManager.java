package ru.tionstudio.ai.advent.challenge.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Independent, serialized-per-server MCP connections backed by the persistent server registry. */
public final class McpManager {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long REQUEST_TIMEOUT_MS = 30_000;
    private static final long TOOLS_CACHE_TTL_MS = TimeUnit.MINUTES.toMillis(5);
    private final McpServerStore store;
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    public McpManager() {
        this(new McpServerStore(Path.of("settings.db")));
    }

    public McpManager(McpServerStore store) {
        this.store = store;
    }

    public McpServerStore registry() {
        return store;
    }

    public void close() {
        for (Connection connection : connections.values()) {
            synchronized (connection) {
                connection.closeTransport();
            }
        }
        connections.clear();
    }

    public ObjectNode save(JsonNode definition) {
        ObjectNode saved = store.save(definition);
        disconnect(saved.path("id").asText());
        return saved;
    }

    public void delete(String id) {
        disconnect(id);
        store.delete(id);
    }

    public ObjectNode connect(String id) {
        Connection connection = connection(id);
        synchronized (connection) {
            try {
                connection.ensureConnected();
            } catch (Exception e) {
                connection.fail(e);
            }
            return connection.status();
        }
    }

    public ObjectNode status(String id) {
        ObjectNode definition = store.get(id);
        Connection connection = connections.get(id);
        // Status is a lock-free snapshot: a slow MCP request must not freeze
        // the registry UI or the cancel control while holding the connection monitor.
        return connection == null ? baseStatus(definition) : connection.status();
    }

    public ObjectNode call(String id, String method, JsonNode params) {
        Connection connection = connection(id);
        synchronized (connection) {
            long started = System.nanoTime();
            try {
                JsonNode cached = connection.cachedTools(method);
                JsonNode result;
                if (cached != null) {
                    result = cached;
                } else {
                    connection.ensureConnected();
                    result = connection.request(method, params == null ? MAPPER.createObjectNode() : params);
                    connection.cacheTools(method, result);
                }
                ObjectNode response = connection.status();
                boolean isError = result.path("isError").asBoolean(false);
                response.put("ok", !isError);
                response.set("result", result);
                if (isError) {
                    String error = contentText(result);
                    response.put("error", error.isBlank()
                            ? "MCP-инструмент завершился с ошибкой без описания." : error);
                }
                response.put("cached", cached != null);
                if ("tools/call".equals(method) && isError) connection.invalidateToolsCache();
                response.put("durationMs", (System.nanoTime() - started) / 1_000_000);
                return response;
            } catch (Exception e) {
                if ("tools/call".equals(method)) connection.invalidateToolsCache();
                connection.fail(e);
                ObjectNode response = connection.status();
                response.put("ok", false);
                response.put("error", safe(e.getMessage()));
                response.put("durationMs", (System.nanoTime() - started) / 1_000_000);
                return response;
            }
        }
    }

    /** Compatibility for the original GitHub-only diagnostic client and smoke tests. */
    public ObjectNode connect(String server, String path) {
        requireLegacyGithub(server, path);
        return connect("github");
    }

    public ObjectNode status(String server, String path) {
        requireLegacyGithub(server, path);
        return status("github");
    }

    public ObjectNode call(String server, String path, String method, JsonNode params) {
        requireLegacyGithub(server, path);
        return call("github", method, params);
    }

    private static void requireLegacyGithub(String server, String path) {
        if (!"github".equals(server) || !"docker://github-mcp-server".equals(path)) {
            throw new IllegalArgumentException("Для зарегистрированных MCP используйте serverId из реестра.");
        }
    }

    private Connection connection(String id) {
        ObjectNode definition = store.get(id);
        if (!definition.path("enabled").asBoolean(false)) {
            throw new IllegalArgumentException("MCP-сервер отключён: " + id);
        }
        return connections.computeIfAbsent(id, ignored -> new Connection(definition));
    }

    private void disconnect(String id) {
        Connection connection = connections.remove(id);
        if (connection == null) return;
        synchronized (connection) {
            connection.closeTransport();
        }
    }

    private static ObjectNode baseStatus(ObjectNode definition) {
        ObjectNode status = MAPPER.createObjectNode();
        status.put("server", definition.path("id").asText());
        status.put("name", definition.path("name").asText());
        status.put("transport", definition.path("transport").asText());
        status.put("path", target(definition));
        status.put("connected", false);
        status.put("state", "disconnected");
        status.put("label", "Не подключено");
        status.put("lastError", "");
        return status;
    }

    private static String target(ObjectNode definition) {
        return switch (definition.path("transport").asText()) {
            case "docker-stdio" -> "docker://" + definition.path("config").path("container").asText();
            case "process-stdio" -> definition.path("config").path("command").asText();
            case "streamable-http" -> definition.path("config").path("url").asText();
            default -> "";
        };
    }

    private static String safe(String message) {
        String text = message == null || message.isBlank() ? "Неизвестная ошибка MCP" : message;
        text = text.replaceAll("github_pat_[A-Za-z0-9_]+|ghp_[A-Za-z0-9]+", "[токен скрыт]");
        return text.length() <= 1600 ? text : text.substring(0, 1600) + "…";
    }

    private static String contentText(JsonNode result) {
        StringBuilder text = new StringBuilder();
        for (JsonNode item : result.path("content")) {
            if ("text".equals(item.path("type").asText()) && item.path("text").isTextual()) {
                if (!text.isEmpty()) text.append('\n');
                text.append(item.path("text").asText());
            }
        }
        return text.isEmpty() ? "" : safe(text.toString());
    }

    private static final class Connection {
        private static final String STDOUT_CLOSED = "__MCP_STDOUT_CLOSED__";
        private final ObjectNode definition;
        private Process process;
        private BufferedReader stdout;
        private BufferedWriter stdin;
        private Thread stdoutReader;
        private Thread stderrReader;
        private final java.util.concurrent.BlockingQueue<String> stdoutLines =
                new java.util.concurrent.LinkedBlockingQueue<>();
        private final StringBuilder stderr = new StringBuilder();
        private HttpClient httpClient;
        private String httpSessionId = "";
        private boolean initialized;
        private long nextId;
        private String lastError = "";
        private String serverName = "";
        private String serverVersion = "";
        private JsonNode cachedTools;
        private long cachedToolsAtMs;

        private Connection(ObjectNode definition) {
            this.definition = definition.deepCopy();
        }

        private JsonNode cachedTools(String method) {
            if (!"tools/list".equals(method) || cachedTools == null) return null;
            if (System.currentTimeMillis() - cachedToolsAtMs >= TOOLS_CACHE_TTL_MS) {
                invalidateToolsCache();
                return null;
            }
            return cachedTools.deepCopy();
        }

        private void cacheTools(String method, JsonNode result) {
            if (!"tools/list".equals(method) || result == null || result.isMissingNode()) return;
            cachedTools = result.deepCopy();
            cachedToolsAtMs = System.currentTimeMillis();
        }

        private void invalidateToolsCache() {
            cachedTools = null;
            cachedToolsAtMs = 0;
        }

        private void ensureConnected() throws IOException, InterruptedException {
            if (initialized && isAlive()) return;
            closeTransport();
            initialized = false;
            lastError = "";
            String transport = definition.path("transport").asText();
            if ("streamable-http".equals(transport)) {
                httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            } else {
                startProcess(transport);
            }

            ObjectNode params = MAPPER.createObjectNode();
            params.put("protocolVersion", "2024-11-05");
            params.set("capabilities", MAPPER.createObjectNode());
            params.putObject("clientInfo").put("name", "study-agent-v2").put("version", "1.0");
            try {
                JsonNode result = request("initialize", params);
                notify("notifications/initialized", MAPPER.createObjectNode());
                serverName = result.path("serverInfo").path("name").asText("");
                serverVersion = result.path("serverInfo").path("version").asText("");
            } catch (IOException e) {
                if (!String.valueOf(e.getMessage()).contains("duplicate \"initialize\" received")) throw e;
            }
            initialized = true;
        }

        private void startProcess(String transport) throws IOException {
            ProcessBuilder builder;
            if ("docker-stdio".equals(transport)) {
                builder = new ProcessBuilder(resolveDocker(), "attach",
                        definition.path("config").path("container").asText());
            } else if ("process-stdio".equals(transport)) {
                ObjectNode config = (ObjectNode) definition.path("config");
                List<String> command = new ArrayList<>();
                command.add(config.path("command").asText());
                for (JsonNode arg : config.path("args")) command.add(arg.asText());
                builder = new ProcessBuilder(command);
                String directory = config.path("workingDirectory").asText("").trim();
                if (!directory.isEmpty()) builder.directory(new File(directory));
                for (var entry : config.path("env").properties()) {
                    builder.environment().put(entry.getKey(), resolveEnvironment(entry.getValue().asText()));
                }
            } else {
                throw new IOException("Неизвестный транспорт MCP: " + transport);
            }
            process = builder.start();
            stdoutLines.clear();
            stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            startStdoutReader();
            startStderrReader();
        }

        private static String resolveEnvironment(String value) {
            if (value.startsWith("env:")) {
                return System.getenv().getOrDefault(value.substring(4), "");
            }
            if (value.matches("\\$\\{[a-zA-Z_][a-zA-Z0-9_]*}")) {
                return System.getenv().getOrDefault(value.substring(2, value.length() - 1), "");
            }
            return value;
        }

        private boolean isAlive() {
            return "streamable-http".equals(definition.path("transport").asText())
                    ? httpClient != null : process != null && process.isAlive();
        }

        private JsonNode request(String method, JsonNode params) throws IOException, InterruptedException {
            long id = ++nextId;
            ObjectNode request = MAPPER.createObjectNode();
            request.put("jsonrpc", "2.0");
            request.put("id", id);
            request.put("method", method);
            request.set("params", params);
            return "streamable-http".equals(definition.path("transport").asText())
                    ? httpRequest(request, id) : processRequest(request, id);
        }

        private JsonNode processRequest(ObjectNode request, long id) throws IOException, InterruptedException {
            write(request);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
            while (true) {
                ensureAlive(deadline);
                long remaining = deadline - System.nanoTime();
                // A reader virtual thread owns all blocking readLine() calls.
                // poll() observes the deadline and thread interruption even for
                // a partial line, unlike BufferedReader.ready() + readLine().
                String line = stdoutLines.poll(remaining, TimeUnit.NANOSECONDS);
                if (line == null) throw new IOException("MCP-сервер не ответил за "
                        + (REQUEST_TIMEOUT_MS / 1000) + " с." + diagnostics());
                if (STDOUT_CLOSED.equals(line)) {
                    throw new IOException("MCP-сервер закрыл stdout." + diagnostics());
                }
                if (line.isBlank()) continue;
                JsonNode response;
                try {
                    response = MAPPER.readTree(line);
                } catch (Exception ignored) {
                    continue;
                }
                if (!response.path("id").isIntegralNumber() || response.path("id").asLong() != id) continue;
                if (response.has("error")) {
                    throw new IOException("Ошибка " + request.path("method").asText() + ": " + response.path("error"));
                }
                return response.path("result");
            }
        }

        private JsonNode httpRequest(ObjectNode request, long id) throws IOException, InterruptedException {
            ObjectNode config = (ObjectNode) definition.path("config");
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.path("url").asText()))
                    .timeout(Duration.ofMillis(REQUEST_TIMEOUT_MS))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", "2024-11-05")
                    .POST(HttpRequest.BodyPublishers.ofString(request.toString(), StandardCharsets.UTF_8));
            if (!httpSessionId.isEmpty()) builder.header("Mcp-Session-Id", httpSessionId);
            String tokenEnv = config.path("tokenEnv").asText("").trim();
            if (!tokenEnv.isEmpty()) {
                String token = System.getenv(tokenEnv);
                if (token == null || token.isBlank()) throw new IOException("Переменная окружения " + tokenEnv + " не задана.");
                builder.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            String session = response.headers().firstValue("Mcp-Session-Id").orElse("");
            if (!session.isEmpty()) httpSessionId = session;
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("MCP HTTP " + response.statusCode() + ": " + safe(response.body()));
            }
            JsonNode payload = parseHttpPayload(response.body());
            if (payload == null || !payload.path("id").isIntegralNumber() || payload.path("id").asLong() != id) {
                throw new IOException("MCP HTTP вернул ответ с неожиданным id.");
            }
            if (payload.has("error")) throw new IOException("Ошибка " + request.path("method").asText() + ": " + payload.path("error"));
            return payload.path("result");
        }

        private static JsonNode parseHttpPayload(String body) throws IOException {
            if (body == null || body.isBlank()) return null;
            try {
                return MAPPER.readTree(body);
            } catch (Exception ignored) {
                JsonNode last = null;
                for (String line : body.split("\\R")) {
                    if (!line.startsWith("data:")) continue;
                    String data = line.substring(5).trim();
                    if (data.isEmpty() || "[DONE]".equals(data)) continue;
                    try { last = MAPPER.readTree(data); } catch (Exception ignoredData) { }
                }
                if (last != null) return last;
                throw new IOException("Не удалось разобрать MCP HTTP/SSE-ответ.");
            }
        }

        private void notify(String method, JsonNode params) throws IOException, InterruptedException {
            ObjectNode notification = MAPPER.createObjectNode();
            notification.put("jsonrpc", "2.0");
            notification.put("method", method);
            notification.set("params", params);
            if ("streamable-http".equals(definition.path("transport").asText())) {
                httpRequestNotification(notification);
            } else {
                write(notification);
            }
        }

        private void httpRequestNotification(ObjectNode notification) throws IOException, InterruptedException {
            ObjectNode config = (ObjectNode) definition.path("config");
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(config.path("url").asText()))
                    .timeout(Duration.ofMillis(REQUEST_TIMEOUT_MS))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", "2024-11-05")
                    .POST(HttpRequest.BodyPublishers.ofString(notification.toString(), StandardCharsets.UTF_8));
            if (!httpSessionId.isEmpty()) builder.header("Mcp-Session-Id", httpSessionId);
            String tokenEnv = config.path("tokenEnv").asText("").trim();
            if (!tokenEnv.isEmpty()) {
                String token = System.getenv(tokenEnv);
                if (token == null || token.isBlank()) throw new IOException("Переменная окружения " + tokenEnv + " не задана.");
                builder.header("Authorization", "Bearer " + token);
            }
            HttpResponse<String> response = httpClient.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("MCP HTTP notification " + response.statusCode() + ": " + safe(response.body()));
            }
        }

        private void write(JsonNode message) throws IOException {
            try {
                stdin.write(MAPPER.writeValueAsString(message));
                stdin.newLine();
                stdin.flush();
            } catch (IOException e) {
                throw new IOException("Не удалось отправить MCP-запрос." + diagnostics(), e);
            }
        }

        private void ensureAlive(long deadline) throws IOException {
            if (process == null || !process.isAlive()) {
                String exit = process == null ? "нет процесса" : "код " + process.exitValue();
                throw new IOException("MCP-подключение завершено (" + exit + ")." + diagnostics());
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("MCP-сервер не ответил за " + (REQUEST_TIMEOUT_MS / 1000) + " с." + diagnostics());
            }
        }

        private ObjectNode status() {
            ObjectNode status = baseStatus(definition);
            boolean connected = initialized && isAlive();
            status.put("connected", connected);
            status.put("state", connected ? "connected" : lastError.isEmpty() ? "disconnected" : "error");
            status.put("label", connected ? "Подключено" : lastError.isEmpty() ? "Не подключено" : "Ошибка подключения");
            status.put("lastError", lastError);
            status.put("serverName", serverName);
            status.put("serverVersion", serverVersion);
            return status;
        }

        private void fail(Exception error) {
            lastError = safe(error.getMessage());
            closeTransport();
        }

        private void startStdoutReader() {
            BufferedReader reader = stdout;
            stdoutReader = Thread.ofVirtual().start(() -> {
                try {
                    String line;
                    while ((line = reader.readLine()) != null) stdoutLines.add(line);
                } catch (IOException ignored) {
                    // The queue's closed marker lets the request finish with diagnostics.
                } finally {
                    stdoutLines.add(STDOUT_CLOSED);
                }
            });
        }

        private void startStderrReader() {
            Process current = process;
            stderr.setLength(0);
            stderrReader = Thread.ofVirtual().start(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(current.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        synchronized (stderr) {
                            if (stderr.length() < 12000) stderr.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                    // Closing the transport closes stderr.
                }
            });
        }

        private String diagnostics() {
            synchronized (stderr) {
                return stderr.isEmpty() ? "" : "\nProcess/MCP: " + stderr.toString().trim();
            }
        }

        private void closeTransport() {
            initialized = false;
            invalidateToolsCache();
            Process current = process;
            if (current != null) {
                boolean docker = "docker-stdio".equals(definition.path("transport").asText());
                if (docker) current.descendants().forEach(ProcessHandle::destroy);
                current.destroy();
                try {
                    if (!current.waitFor(500, TimeUnit.MILLISECONDS)) {
                        current.descendants().forEach(ProcessHandle::destroyForcibly);
                        current.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    current.destroyForcibly();
                }
            }
            if (stdoutReader != null) stdoutReader.interrupt();
            if (stderrReader != null) stderrReader.interrupt();
            process = null;
            stdout = null;
            stdin = null;
            stdoutReader = null;
            stderrReader = null;
            stdoutLines.clear();
            httpClient = null;
            httpSessionId = "";
        }
    }

    private static String resolveDocker() {
        List<Path> candidates = new ArrayList<>();
        String configured = System.getenv("DOCKER_PATH");
        if (configured != null && !configured.isBlank()) candidates.add(Path.of(configured));
        String path = System.getenv("PATH");
        if (path != null) {
            for (String directory : path.split(File.pathSeparator)) {
                if (directory.isBlank()) continue;
                String clean = directory.replace("\"", "");
                candidates.add(Path.of(clean, "docker.exe"));
                candidates.add(Path.of(clean, "docker"));
            }
        }
        addDockerDesktopCandidate(candidates, System.getenv("LOCALAPPDATA"));
        addDockerDesktopCandidate(candidates, System.getenv("ProgramFiles"));
        String userHome = System.getProperty("user.home");
        if (userHome != null && !userHome.isBlank()) {
            candidates.add(Path.of(userHome, "AppData", "Local", "Programs",
                    "DockerDesktop", "resources", "bin", "docker.exe"));
        }
        for (Path candidate : candidates) {
            if (Files.isRegularFile(candidate)) return candidate.toString();
        }
        return "docker";
    }

    private static void addDockerDesktopCandidate(List<Path> candidates, String root) {
        if (root == null || root.isBlank()) return;
        candidates.add(Path.of(root, "DockerDesktop", "resources", "bin", "docker.exe"));
        candidates.add(Path.of(root, "Docker", "Docker", "resources", "bin", "docker.exe"));
    }
}
