import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.AgentTools;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpManager;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpServerStore;
import ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session;
import ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/** Verifies that abort completes a turn while a stdio MCP never responds. */
public final class McpAbortSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        String suffix = UUID.randomUUID().toString();
        Path root = Path.of("target", "mcp-abort-" + suffix);
        Files.createDirectories(root);
        McpManager manager = new McpManager(new McpServerStore(root.resolve("mcp.db")));
        try {
            ObjectNode definition = MAPPER.createObjectNode();
            definition.put("id", "silent").put("name", "Silent MCP")
                    .put("transport", "process-stdio").put("enabled", true);
            ObjectNode config = definition.putObject("config");
            config.put("command", "python");
            config.putArray("args").add("-u").add("-c")
                    .add("import sys,time\nsys.stdout.write('{\"jsonrpc\":\"2.0\"')\nsys.stdout.flush()\ntime.sleep(3600)\n");
            config.putObject("env");
            manager.save(definition);

            LlmClient llm = new LlmClient("", "http://unused", "test") {
                @Override
                public ChatResult chatStream(List<Message> messages, ChatOptions options,
                                             Consumer<String> tokens, Consumer<String> reasoning,
                                             Consumer<AutoCloseable> tracker) {
                    String call = "{\"tool\":\"mcp_call\",\"args\":{\"server\":\"silent\","
                            + "\"method\":\"tools/list\",\"params\":{}}}";
                    return new ChatResult(call, 1, 1, 2, "stop", 0, "");
                }
            };
            MemoryStore store = new MemoryStore(root.resolve("memory.db"));
            store.createDialog("abort-test", "Abort test", "");
            AgentV2Session session = new AgentV2Session("abort-test", llm,
                    new AgentTools(root), store, new ConcurrentHashMap<>(), manager);
            session.updateSettings(new AgentV2Session.Settings("none", 20, 5, false,
                    5, 10, 30, 20, 50, 0, true, false, List.of("silent")));

            CountDownLatch toolStarted = new CountDownLatch(1);
            CountDownLatch finished = new CountDownLatch(1);
            ObjectNode done = MAPPER.createObjectNode();
            AgentV2Session.Listener listener = (event, data) -> {
                if ("tool_call".equals(event)) toolStarted.countDown();
                if ("done".equals(event)) {
                    done.put("aborted", data.path("aborted").asBoolean());
                    finished.countDown();
                }
            };
            Thread turn = Thread.ofVirtual().start(() -> {
                try {
                    session.runTurn("Проверь MCP", listener);
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            check(toolStarted.await(10, TimeUnit.SECONDS), "Tool call did not start");
            Thread.sleep(300);
            ObjectNode status = CompletableFuture.supplyAsync(() -> manager.status("silent"))
                    .get(1, TimeUnit.SECONDS);
            check(status.has("state"), "MCP status is blocked by the active partial-line request");
            long started = System.nanoTime();
            session.abort();
            check(finished.await(5, TimeUnit.SECONDS), "Abort did not finish the blocked turn");
            turn.join(TimeUnit.SECONDS.toMillis(5));
            check(!turn.isAlive(), "Turn thread remains alive");
            check(done.path("aborted").asBoolean(), "Done event is not marked aborted");
            long elapsedMs = (System.nanoTime() - started) / 1_000_000;
            check(elapsedMs < 5_000, "Abort took too long: " + elapsedMs + " ms");
            System.out.println("McpAbortSmokeTest: all checks passed in " + elapsedMs + " ms");
        } finally {
            manager.close();
            try (var paths = Files.walk(root)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            }
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
