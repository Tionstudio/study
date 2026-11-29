import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpManager;
import ru.tionstudio.ai.advent.challenge.agent.mcp.McpServerStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

/** Standalone MCP cache test with a deterministic local stdio server. */
public final class McpCacheSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Path db = Path.of("target", "mcp-cache-" + UUID.randomUUID() + ".db");
        Files.createDirectories(db.getParent());
        McpManager manager = new McpManager(new McpServerStore(db));
        try {
            ObjectNode definition = MAPPER.createObjectNode();
            definition.put("id", "cache-test").put("name", "Cache test")
                    .put("transport", "process-stdio").put("enabled", true);
            ObjectNode config = definition.putObject("config");
            config.put("command", "python");
            config.putArray("args").add("-u").add("-c").add(serverSource());
            config.putObject("env");
            manager.save(definition);

            ObjectNode first = manager.call("cache-test", "tools/list", MAPPER.createObjectNode());
            check(first.path("ok").asBoolean() && !first.path("cached").asBoolean(), "Initial tools/list reaches server");
            check(toolName(first).equals("call_1"), "Initial list has first revision");

            ObjectNode cached = manager.call("cache-test", "tools/list", MAPPER.createObjectNode());
            check(cached.path("ok").asBoolean() && cached.path("cached").asBoolean(), "Second tools/list uses cache");
            check(toolName(cached).equals("call_1"), "Cached list preserves content");

            ObjectNode params = MAPPER.createObjectNode();
            params.put("name", "fail").putObject("arguments");
            ObjectNode failed = manager.call("cache-test", "tools/call", params);
            check(!failed.path("ok").asBoolean(), "Failed tool call is reported");

            ObjectNode refreshed = manager.call("cache-test", "tools/list", MAPPER.createObjectNode());
            check(refreshed.path("ok").asBoolean() && !refreshed.path("cached").asBoolean(),
                    "Tool error invalidates cache");
            check(toolName(refreshed).equals("call_2"), "Next tools/list fetches a fresh revision");
            System.out.println("McpCacheSmokeTest: all checks passed");
        } finally {
            manager.close();
            Files.deleteIfExists(db);
            Files.deleteIfExists(Path.of(db + "-wal"));
            Files.deleteIfExists(Path.of(db + "-shm"));
        }
    }

    private static String toolName(ObjectNode response) {
        return response.path("result").path("tools").path(0).path("name").asText();
    }

    private static String serverSource() {
        return """
                import json,sys
                revisions=0
                def send(value):
                    print(json.dumps(value),flush=True)
                for line in sys.stdin:
                    request=json.loads(line)
                    method=request.get('method','')
                    if method == 'notifications/initialized':
                        continue
                    response={'jsonrpc':'2.0','id':request.get('id')}
                    if method == 'initialize':
                        response['result']={'protocolVersion':'2024-11-05','capabilities':{},'serverInfo':{'name':'cache-test','version':'1'}}
                    elif method == 'tools/list':
                        revisions += 1
                        response['result']={'tools':[{'name':'call_'+str(revisions),'inputSchema':{'type':'object'}}]}
                    elif method == 'tools/call':
                        response['result']={'isError':True,'content':[{'type':'text','text':'expected failure'}]}
                    else:
                        response['error']={'code':-32601,'message':'unknown method'}
                    send(response)
                """;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
