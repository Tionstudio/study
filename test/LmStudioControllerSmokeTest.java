import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.config.AppConfig;
import ru.tionstudio.ai.advent.challenge.server.LmStudioController;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Read-only integration smoke test against the configured LM Studio instance. */
public final class LmStudioControllerSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        new LmStudioController(AppConfig.load().modelConfigs()).register(server);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            JsonNode status = request(base + "/api/lm-studio/status", "GET", null, 200);
            check(status.path("models").isArray(), "Status returns a model array");
            check(status.path("models").size() > 0, "Configured local models are present");
            check(status.path("memory").path("totalBytes").asLong() > 0, "System memory is measured");
            for (JsonNode model : status.path("models")) {
                check(model.path("local").asBoolean(), "Only local models are returned");
                check(model.path("loadedInstances").isArray(), "Loaded instances are normalized");
            }
            JsonNode memory = request(base + "/api/lm-studio/memory", "GET", null, 200);
            check(memory.path("memory").path("sampledAt").isTextual(), "Memory samples have timestamps");
            JsonNode invalid = request(base + "/api/lm-studio/load", "POST",
                    "{\"modelId\":\"not-configured\",\"operationId\":\"12345678-test\"}", 400);
            check(invalid.path("error").isTextual(), "Unknown models are rejected without a load request");
            JsonNode missing = request(base + "/api/lm-studio/operations?id=missing-operation", "GET", null, 400);
            check(missing.path("error").isTextual(), "Missing operations return a readable error");
            System.out.println("LM Studio controller smoke test: OK; local models=" + status.path("models").size());
        } finally {
            server.stop(0);
        }
        testConfigPersistence();
        testUnavailableStatus();
    }

    private static void testUnavailableStatus() throws Exception {
        HttpServer brokenStudio = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        brokenStudio.createContext("/", exchange -> {
            byte[] html = "<html><body>Internal Server Error</body></html>".getBytes();
            exchange.sendResponseHeaders(500, html.length);
            exchange.getResponseBody().write(html);
            exchange.close();
        });
        brokenStudio.start();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String studioUrl = "http://127.0.0.1:" + brokenStudio.getAddress().getPort() + "/v1";
        List<AppConfig.ModelConfig> models = List.of(new AppConfig.ModelConfig(
                "broken", "test/broken", "", studioUrl, null, null, null));
        new LmStudioController(models, Path.of("target", "lm-studio-unavailable-test.json")).register(server);
        server.start();
        try {
            JsonNode status = request("http://127.0.0.1:" + server.getAddress().getPort()
                    + "/api/lm-studio/status", "GET", null, 200);
            JsonNode model = status.path("models").get(0);
            check("unavailable".equals(model.path("state").asText()), "Unavailable model remains in status");
            check(model.path("loadedInstances").isArray(), "Unavailable model has an empty instance list");
            check(model.path("error").asText().contains("HTTP 500"), "HTTP error is returned in model details");
            check(!model.path("error").asText().contains("<html>"), "HTML markup is removed from errors");
            check(status.path("memory").isObject(), "Memory remains available during an LM Studio outage");
        } finally {
            server.stop(0);
            brokenStudio.stop(0);
        }
        System.out.println("LM Studio unavailable status: OK");
    }

    private static void testConfigPersistence() throws Exception {
        Path file = Path.of("target", "lm-studio-settings-test.json");
        Files.deleteIfExists(file);
        List<AppConfig.ModelConfig> models = List.of(
                new AppConfig.ModelConfig("local-a", "test/a", "", "http://127.0.0.1:1234/v1", null, null, null),
                new AppConfig.ModelConfig("local-b", "test/b", "", "http://127.0.0.1:1234/v1", null, null, null));
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        new LmStudioController(models, file).register(server);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        try {
            String generation = ",\"maxTokens\":2048,\"temperature\":0.2,\"topP\":0.9,\"repeatPenalty\":1.1,\"loopRepeatThreshold\":5";
            JsonNode a = request(base + "/api/lm-studio/config", "PUT",
                    "{\"modelId\":\"local-a\",\"contextLength\":16384,\"evalBatchSize\":256,\"flashAttention\":false,\"offloadKvCacheToGpu\":false,\"reloadOnMismatch\":true" + generation + "}", 200);
            check(a.path("loadConfig").path("contextLength").asInt() == 16384, "Model A context is saved");
            JsonNode b = request(base + "/api/lm-studio/config", "PUT",
                    "{\"modelId\":\"local-b\",\"contextLength\":4096,\"evalBatchSize\":512,\"flashAttention\":true,\"offloadKvCacheToGpu\":true,\"reloadOnMismatch\":false" + generation + "}", 200);
            check(b.path("loadConfig").path("contextLength").asInt() == 4096, "Model B has independent settings");
            JsonNode all = request(base + "/api/lm-studio/config", "GET", null, 200);
            check(all.path("configs").path("local-a").path("contextLength").asInt() == 16384
                    && all.path("configs").path("local-b").path("contextLength").asInt() == 4096,
                    "Saved settings remain independent");
            request(base + "/api/lm-studio/config", "PUT",
                    "{\"modelId\":\"local-a\",\"contextLength\":100,\"evalBatchSize\":256}", 400);
        } finally {
            server.stop(0);
        }
        HttpServer restarted = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        new LmStudioController(models, file).register(restarted);
        restarted.start();
        try {
            JsonNode restored = request("http://127.0.0.1:" + restarted.getAddress().getPort()
                    + "/api/lm-studio/config", "GET", null, 200);
            check(restored.path("configs").path("local-a").path("contextLength").asInt() == 16384
                    && restored.path("configs").path("local-b").path("contextLength").asInt() == 4096,
                    "Both configurations are restored after controller recreation");
        } finally {
            restarted.stop(0);
            Files.deleteIfExists(file);
        }
        System.out.println("LM Studio per-model settings persistence: OK");
    }

    private static JsonNode request(String url, String method, String body, int expected) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url));
        if (body == null) builder.GET();
        else builder.header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofString(body));
        HttpResponse<String> response = CLIENT.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        check(response.statusCode() == expected, url + " returned " + response.statusCode() + ": " + response.body());
        return MAPPER.readTree(response.body());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
