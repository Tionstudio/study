package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import ru.tionstudio.ai.advent.challenge.agent.AgentProtocol;
import ru.tionstudio.ai.advent.challenge.agent.AgentTools;

/** The third identical call is blocked; a new turn resets the allowance. */
public class ToolCallLoopGuardSmokeTest {
    public static void main(String[] args) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        AgentProtocol.ToolCall call = new AgentProtocol.ToolCall("read_file",
                mapper.readTree("{\"name\":\"AgentProtocol.java\"}"));
        ToolCallLoopGuard guard = new ToolCallLoopGuard();
        ToolCallLoopGuard.Decision first = guard.before(call);
        assertValue(first.allowed() && first.repetitions() == 1, "first call");
        guard.after(first.signature(), new AgentTools.ToolResult(true, "file contents"));
        assertValue(guard.before(call).allowed(), "second call");
        ToolCallLoopGuard.Decision third = guard.before(call);
        assertValue(!third.allowed() && third.repetitions() == 3, "third call blocked");
        assertValue(third.blockedResult().text().contains("file contents"), "previous result returned");
        AgentProtocol.ToolCall other = new AgentProtocol.ToolCall("read_file",
                mapper.readTree("{\"name\":\"Other.java\"}"));
        assertValue(guard.before(other).allowed(), "different arguments allowed");
        guard.reset();
        assertValue(guard.before(call).allowed(), "new turn resets guard");
        System.out.println("ToolCallLoopGuardSmokeTest: OK");
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
