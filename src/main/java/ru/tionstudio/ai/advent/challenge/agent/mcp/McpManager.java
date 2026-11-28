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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Shared MCP connections. One manually managed Docker stdio server has one serialized attach session. */
public final class McpManager {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long REQUEST_TIMEOUT_MS = 30_000;
    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    public void close() {
        for (Connection connection : connections.values()) {
            synchronized (connection) {
                connection.closeTransport();
            }
        }
        connections.clear();
    }

    public ObjectNode connect(String server, String path) {
        Connection connection = connection(server, path);
        synchronized (connection) {
            try {
                connection.ensureConnected();
            } catch (Exception e) {
                connection.fail(e);
            }
            return connection.status();
        }
    }

    public ObjectNode status(String server, String path) {
        String key = key(server, path);
        Connection connection = connections.get(key);
        if (connection == null) {
            ObjectNode status = baseStatus(server, path);
            status.put("connected", false);
            status.put("state", "disconnected");
            status.put("label", "Не подключено");
            return status;
        }
        synchronized (connection) {
            return connection.status();
        }
    }

    public ObjectNode call(String server, String path, String method, JsonNode params) {
        Connection connection = connection(server, path);
        synchronized (connection) {
            long started = System.nanoTime();
            try {
                connection.ensureConnected();
                JsonNode result = connection.request(method, params == null ? MAPPER.createObjectNode() : params);
                ObjectNode response = connection.status();
                boolean isError = result.path("isError").asBoolean(false);
                response.put("ok", !isError);
                response.set("result", result);
                if (isError) {
                    // MCP tool failures are successful JSON-RPC responses with
                    // result.isError=true. Surface their text content instead
                    // of reducing them to a generic "Ошибка MCP" downstream.
                    String error = contentText(result);
                    response.put("error", error.isBlank()
                            ? "MCP-инструмент завершился с ошибкой без описания." : error);
                }
                response.put("durationMs", (System.nanoTime() - started) / 1_000_000);
                return response;
            } catch (Exception e) {
                connection.fail(e);
                ObjectNode response = connection.status();
                response.put("ok", false);
                response.put("error", safe(e.getMessage()));
                response.put("durationMs", (System.nanoTime() - started) / 1_000_000);
                return response;
            }
        }
    }

    private Connection connection(String server, String path) {
        validate(server, path);
        return connections.computeIfAbsent(key(server, path), ignored -> new Connection(server, path));
    }

    private static String key(String server, String path) {
        return server + "|" + path;
    }

    private static void validate(String server, String path) {
        if (!"github".equals(server)) throw new IllegalArgumentException("Неизвестный MCP-сервер: " + server);
        if (path == null || !path.matches("docker://[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")) {
            throw new IllegalArgumentException("Для GitHub MCP укажите путь docker://github-mcp-server.");
        }
    }

    private static ObjectNode baseStatus(String server, String path) {
        ObjectNode status = MAPPER.createObjectNode();
        status.put("server", server);
        status.put("path", path);
        return status;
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
        private final String server;
        private final String path;
        private Process process;
        private BufferedReader stdout;
        private BufferedWriter stdin;
        private Thread stderrReader;
        private final StringBuilder stderr = new StringBuilder();
        private boolean initialized;
        private long nextId;
        private String lastError = "";
        private String serverName = "";
        private String serverVersion = "";

        private Connection(String server, String path) {
            this.server = server;
            this.path = path;
        }

        private void ensureConnected() throws IOException, InterruptedException {
            if (initialized && process != null && process.isAlive()) return;
            closeTransport();
            initialized = false;
            lastError = "";
            String container = path.substring("docker://".length());
            process = new ProcessBuilder(resolveDocker(), "attach", container).start();
            stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            startStderrReader();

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
                // docker attach connects to the server's existing stdio session.
                // After a transport reconnect the server may already be initialized.
                if (!String.valueOf(e.getMessage()).contains("duplicate \"initialize\" received")) throw e;
            }
            initialized = true;
        }

        private JsonNode request(String method, JsonNode params) throws IOException, InterruptedException {
            long id = ++nextId;
            ObjectNode request = MAPPER.createObjectNode();
            request.put("jsonrpc", "2.0");
            request.put("id", id);
            request.put("method", method);
            request.set("params", params);
            write(request);
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(REQUEST_TIMEOUT_MS);
            while (true) {
                ensureAlive(deadline);
                if (stdout.ready()) {
                    String line = stdout.readLine();
                    if (line == null) throw new IOException("MCP-сервер закрыл stdout." + diagnostics());
                    if (line.isBlank()) continue;
                    JsonNode response;
                    try {
                        response = MAPPER.readTree(line);
                    } catch (Exception ignored) {
                        continue;
                    }
                    if (!response.path("id").isIntegralNumber() || response.path("id").asLong() != id) continue;
                    if (response.has("error")) {
                        throw new IOException("Ошибка " + method + ": " + response.path("error"));
                    }
                    return response.path("result");
                }
                Thread.sleep(40);
            }
        }

        private void notify(String method, JsonNode params) throws IOException {
            ObjectNode notification = MAPPER.createObjectNode();
            notification.put("jsonrpc", "2.0");
            notification.put("method", method);
            notification.set("params", params);
            write(notification);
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
            ObjectNode status = baseStatus(server, path);
            boolean connected = initialized && process != null && process.isAlive();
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
                    // Detaching closes stderr.
                }
            });
        }

        private String diagnostics() {
            synchronized (stderr) {
                return stderr.isEmpty() ? "" : "\nDocker/MCP: " + stderr.toString().trim();
            }
        }

        private void closeTransport() {
            initialized = false;
            Process current = process;
            if (current != null) {
                // Terminate only docker attach; the manually managed container stays alive.
                current.descendants().forEach(ProcessHandle::destroy);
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
            if (stderrReader != null) stderrReader.interrupt();
            process = null;
            stdout = null;
            stdin = null;
            stderrReader = null;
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
