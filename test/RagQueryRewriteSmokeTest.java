package ru.tionstudio.ai.advent.challenge.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Query rewriting receives enough dialogue context to resolve follow-up references. */
public final class RagQueryRewriteSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        ObjectNode request = MAPPER.createObjectNode().put("dialogueSummary", "Обсуждается покомпонентный ввод ключей.");
        request.putArray("dialogueHistory")
                .addObject().put("role", "user").put("content", "Кто должен вводить компоненты открытого ключа?");
        request.withArray("dialogueHistory")
                .addObject().put("role", "assistant").put("content", "Два Администратора Supervisor.");
        String prompt = RagSearchService.rewritePrompt(
                "Какие требования предъявляются к ним и что произойдёт при нарушении?", request);
        check(prompt.contains("Кто должен вводить компоненты открытого ключа?"), "previous user turn included");
        check(prompt.contains("Два Администратора Supervisor."), "previous answer included");
        check(prompt.contains("Обсуждается покомпонентный ввод ключей."), "summary included");
        check(prompt.contains("заменить") && prompt.contains("местоимения"), "anaphora resolution required");
        check(prompt.contains("САМОСТОЯТЕЛЬНЫЙ"), "standalone query required");
        check(prompt.contains("Какие требования предъявляются к ним"), "current question retained");
        check(prompt.contains("Не отвечай на вопрос"), "rewrite must not answer");
        System.out.println("RagQueryRewriteSmokeTest: OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
