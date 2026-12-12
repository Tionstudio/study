package ru.tionstudio.ai.advent.challenge.agent;

import java.util.List;

/** Repairs the exact malformed complete_plan_step emitted by weak local models. */
public class AgentProtocolRepairSmokeTest {
    public static void main(String[] args) {
        String malformed = "{\"tool\":\"complete_plan_step\",\"args\":{\"result\":`{language=\"Rust\",paradigm=\"systems\",use_case=\"systems programming\"}`}}";
        List<AgentProtocol.ToolCall> calls = AgentProtocol.parse(malformed);
        assertValue(calls.size() == 1, "one repaired call");
        AgentProtocol.ToolCall call = calls.get(0);
        assertValue("complete_plan_step".equals(call.tool()), "tool name");
        assertValue(call.args().path("result").isTextual(), "result is JSON string");
        assertValue(call.args().path("result").asText().contains("language=\"Rust\""), "result content retained");
        assertValue(AgentProtocol.validate(call) == null, "repaired call validates");
        System.out.println("AgentProtocolRepairSmokeTest: OK");
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
