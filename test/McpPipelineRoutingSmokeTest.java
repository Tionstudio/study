import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpManager;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpServerStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Runs the actual pipeline-demo twice under equal names and equal tool names. */
public final class McpPipelineRoutingSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Path root = Path.of("target", "mcp-routing-" + UUID.randomUUID());
        Files.createDirectories(root);
        McpManager manager = new McpManager(new McpServerStore(root.resolve("mcp.db")));
        try {
            register(manager, root, "pipeline-a", "calls-a.jsonl");
            register(manager, root, "pipeline-b", "calls-b.jsonl");
            JsonNode toolsA = manager.call("pipeline-a", "tools/list", MAPPER.createObjectNode());
            JsonNode toolsB = manager.call("pipeline-b", "tools/list", MAPPER.createObjectNode());
            check(toolsA.path("ok").asBoolean(), "pipeline-a tools/list failed: " + toolsA);
            check(toolsB.path("ok").asBoolean(), "pipeline-b tools/list failed: " + toolsB);
            check(toolsA.path("result").path("tools").size() == 3, "pipeline-a tools mismatch");
            check(toolsB.path("result").path("tools").size() == 3, "pipeline-b tools mismatch");

            ObjectNode paramsA = MAPPER.createObjectNode();
            paramsA.put("name", "search").putObject("arguments")
                    .put("query", "проверка A").put("scenario", "empty");
            ObjectNode paramsB = MAPPER.createObjectNode();
            paramsB.put("name", "search").putObject("arguments")
                    .put("query", "проверка B").put("scenario", "success");
            JsonNode resultA = manager.call("pipeline-a", "tools/call", paramsA);
            JsonNode resultB = manager.call("pipeline-b", "tools/call", paramsB);
            check(resultA.path("ok").asBoolean(), "pipeline-a search failed: " + resultA);
            check(resultB.path("ok").asBoolean(), "pipeline-b search failed: " + resultB);
            check(resultA.at("/result/structuredContent/items").size() == 0, "pipeline-a is not empty");
            check(resultB.at("/result/structuredContent/items").size() == 2, "pipeline-b has no records");
            check("проверка A".equals(resultA.at("/result/structuredContent/query").asText()), "Wrong A query");
            check("проверка B".equals(resultB.at("/result/structuredContent/query").asText()), "Wrong B query");
            check(Files.readString(root.resolve("calls-a.jsonl")).contains("проверка A"), "A audit mismatch");
            check(Files.readString(root.resolve("calls-b.jsonl")).contains("проверка B"), "B audit mismatch");
            System.out.println("McpPipelineRoutingSmokeTest: all checks passed");
        } finally {
            manager.close();
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    private static void register(McpManager manager, Path root, String id, String logName) {
        ObjectNode definition = MAPPER.createObjectNode();
        definition.put("id", id).put("name", "Pipeline Demo")
                .put("transport", "process-stdio").put("enabled", true);
        ObjectNode config = definition.putObject("config");
        config.put("command", "cmd");
        config.putArray("args").add("/d").add("/s").add("/c")
                .add(Path.of("mcp", "pipeline-demo", "run.cmd").toAbsolutePath().toString());
        config.putObject("env").put("PIPELINE_DEMO_LOG", root.resolve(logName).toAbsolutePath().toString());
        manager.save(definition);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
