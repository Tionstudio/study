package ru.tionstudio.ai.advent.challenge.agent.v2;

import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.lang.reflect.Method;
import java.util.List;

/** Verifies the message shape required by strict LM Studio Jinja templates. */
public class AgentV2RoleNormalizationSmokeTest {
    @SuppressWarnings("unchecked")
    public static void main(String[] args) throws Exception {
        Method normalize = AgentV2Session.class.getDeclaredMethod("normalizeRoles", List.class);
        normalize.setAccessible(true);
        List<LlmClient.Message> input = List.of(
                new LlmClient.Message("system", "protocol"),
                new LlmClient.Message("system", "long-term"),
                new LlmClient.Message("system", "task-state"),
                new LlmClient.Message("system", "working"),
                new LlmClient.Message("user", "question"),
                new LlmClient.Message("assistant", "answer"),
                new LlmClient.Message("user", "next"),
                new LlmClient.Message("user", "details"));
        List<LlmClient.Message> result = (List<LlmClient.Message>) normalize.invoke(null, input);
        assertValue(result.size() == 4, "four alternating messages after normalization");
        assertValue(result.get(0).role().equals("system"), "single system message at index zero");
        assertValue(result.get(0).content().equals("protocol\n\nlong-term\n\ntask-state\n\nworking"),
                "all system layers preserved");
        assertValue(result.get(1).role().equals("user") && result.get(2).role().equals("assistant")
                && result.get(3).role().equals("user"), "user/assistant alternation");
        assertValue(result.get(3).content().equals("next\n\ndetails"), "consecutive user messages merged");
        System.out.println("AgentV2RoleNormalizationSmokeTest: OK");
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
