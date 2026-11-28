package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One-shot diagnostic client attached to a manually started GitHub MCP container.
 * The container owns the access token; backend only exchanges JSON-RPC over stdio.
 */
public final class GitHubMcpStdioClient {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AtomicBoolean RUNNING = new AtomicBoolean();
    private static final Duration TIMEOUT = Duration.ofSeconds(20);
    private static final String CONTAINER = "github-mcp-server";
    private static final String DISPLAY_COMMAND = "docker attach " + CONTAINER;

    public ObjectNode check() {
        ObjectNode result = MAPPER.createObjectNode();
        result.put("mode", "stdio");
        result.put("container", CONTAINER);
        result.put("command", DISPLAY_COMMAND);
        if (!RUNNING.compareAndSet(false, true)) {
            result.put("ok", false);
            result.put("stage", "start");
            result.put("error", "Проверка GitHub MCP уже выполняется. Дождитесь её завершения.");
            return result;
        }

        long started = System.nanoTime();
        long deadline = started + TIMEOUT.toNanos();
        String stage = "start";
        try {
            Process process = new ProcessBuilder(resolveDocker(), "attach", CONTAINER).start();
            try (StdioSession session = new StdioSession(process, deadline)) {
                stage = "initialize";
                ObjectNode initializeParams = MAPPER.createObjectNode();
                initializeParams.put("protocolVersion", "2024-11-05");
                initializeParams.set("capabilities", MAPPER.createObjectNode());
                ObjectNode clientInfo = initializeParams.putObject("clientInfo");
                clientInfo.put("name", "study-agent-v2");
                clientInfo.put("version", "1.0");
                JsonNode initialized = session.request(1, "initialize", initializeParams);
                session.notify("notifications/initialized", MAPPER.createObjectNode());

                stage = "tools/list";
                JsonNode toolsResult = session.request(2, "tools/list", MAPPER.createObjectNode());
                ArrayNode toolNames = result.putArray("tools");
                for (JsonNode tool : toolsResult.path("tools")) {
                    String name = tool.path("name").asText("");
                    if (!name.isBlank()) toolNames.add(name);
                }
                result.put("toolCount", toolNames.size());

                stage = "get_me";
                boolean hasGetMe = false;
                for (JsonNode name : toolNames) {
                    if ("get_me".equals(name.asText())) {
                        hasGetMe = true;
                        break;
                    }
                }
                result.put("authorizationChecked", hasGetMe);
                if (hasGetMe) {
                    JsonNode identity = session.request(3, "tools/call",
                            MAPPER.createObjectNode().put("name", "get_me").set("arguments", MAPPER.createObjectNode()));
                    String login = findField(identity, "login", 0);
                    if (login != null) result.put("githubLogin", login);
                    if (identity.path("isError").asBoolean(false)) {
                        throw new IOException("GitHub get_me вернул ошибку: " + abbreviate(identity.toString(), 700));
                    }
                }

                JsonNode serverInfo = initialized.path("serverInfo");
                result.put("serverName", serverInfo.path("name").asText("GitHub MCP Server"));
                result.put("serverVersion", serverInfo.path("version").asText(""));
                result.put("protocolVersion", initialized.path("protocolVersion").asText("2024-11-05"));
                result.put("ok", true);
                result.put("stage", "done");
            }
        } catch (Exception e) {
            result.put("ok", false);
            result.put("stage", stage);
            result.put("error", safeMessage(e.getMessage()));
        } finally {
            RUNNING.set(false);
            result.put("durationMs", (System.nanoTime() - started) / 1_000_000);
        }
        return result;
    }

    /** Docker Desktop may be installed per-user and absent from the backend's PATH. */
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

    private static String findField(JsonNode node, String field, int depth) {
        if (node == null || depth > 6) return null;
        if (node.isTextual()) {
            try {
                return findField(MAPPER.readTree(node.asText()), field, depth + 1);
            } catch (Exception ignored) {
                return null;
            }
        }
        JsonNode direct = node.get(field);
        if (direct != null && direct.isValueNode()) return direct.asText();
        if (node.isObject() || node.isArray()) {
            for (JsonNode child : node) {
                String found = findField(child, field, depth + 1);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static String safeMessage(String message) {
        String safe = message == null || message.isBlank() ? "Неизвестная ошибка MCP." : message;
        safe = safe.replaceAll("github_pat_[A-Za-z0-9_]+|ghp_[A-Za-z0-9]+", "[токен скрыт]");
        return abbreviate(safe, 1600);
    }

    private static String abbreviate(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max) + "…";
    }

    private static final class StdioSession implements AutoCloseable {
        private final Process process;
        private final long deadline;
        private final BufferedReader stdout;
        private final BufferedWriter stdin;
        private final StringBuilder stderr = new StringBuilder();
        private final Thread stderrReader;

        private StdioSession(Process process, long deadline) {
            this.process = process;
            this.deadline = deadline;
            this.stdout = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
            this.stdin = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
            this.stderrReader = Thread.ofVirtual().start(() -> {
                try (BufferedReader reader = new BufferedReader(
                        new InputStreamReader(process.getErrorStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = reader.readLine()) != null && stderr.length() < 12000) {
                        synchronized (stderr) {
                            stderr.append(line).append('\n');
                        }
                    }
                } catch (IOException ignored) {
                    // Detaching also closes stderr.
                }
            });
        }

        private JsonNode request(int id, String method, JsonNode params) throws IOException, InterruptedException {
            ObjectNode request = MAPPER.createObjectNode();
            request.put("jsonrpc", "2.0");
            request.put("id", id);
            request.put("method", method);
            request.set("params", params);
            write(request);

            while (true) {
                ensureAlive();
                if (stdout.ready()) {
                    String line = stdout.readLine();
                    if (line == null) throw new IOException("MCP-сервер закрыл stdout." + diagnostics());
                    if (line.isBlank()) continue;
                    JsonNode response;
                    try {
                        response = MAPPER.readTree(line);
                    } catch (Exception ignored) {
                        continue; // stdio is JSON-lines; tolerate an unrelated diagnostic line.
                    }
                    if (!response.path("id").isIntegralNumber() || response.path("id").asInt() != id) continue;
                    if (response.has("error")) {
                        throw new IOException("Ошибка " + method + ": " + response.path("error").toString());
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
                throw new IOException("Не удалось отправить команду MCP-серверу." + diagnostics(), e);
            }
        }

        private void ensureAlive() throws IOException {
            if (!process.isAlive()) {
                throw new IOException("Не удалось подключиться к контейнеру " + CONTAINER
                        + " (код " + process.exitValue() + "). Проверь, что он запущен: docker ps." + diagnostics());
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("Контейнер не отвечает на MCP-запросы в течение "
                        + TIMEOUT.toSeconds() + " с. Если его терминал уже подключён через attach, перезапусти контейнер "
                        + "и оставь его запущенным без второго attach." + diagnostics());
            }
        }

        private String diagnostics() {
            synchronized (stderr) {
                return stderr.isEmpty() ? "" : "\nDocker/MCP: " + abbreviate(stderr.toString().trim(), 1200);
            }
        }

        @Override
        public void close() {
            // Kill only the docker attach client, not the manually managed container.
            process.descendants().forEach(ProcessHandle::destroy);
            process.destroy();
            try {
                if (!process.waitFor(700, TimeUnit.MILLISECONDS)) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.destroyForcibly();
            } finally {
                stderrReader.interrupt();
            }
        }
    }
}
