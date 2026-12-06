package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/** Ensures evaluation never aligns intermediate LLM output with the next question. */
public final class RagEvaluationAlignmentSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        MemoryStore store = new MemoryStore(Files.createTempDirectory("rag-eval").resolve("settings.db"));
        store.createDialog("dialog", "test");
        store.logLlm("dialog", "chat", "{}", "Промежуточный ответ, не показанный пользователю", "", "{}", "{}", 1);
        entry(store, "user", "turn-1", "Первый вопрос");
        entry(store, "rag_retrieval", "turn-1", "Результат поиска 1");
        entry(store, "assistant", "turn-1", "Первый финальный ответ");
        entry(store, "user", "turn-2", "Второй вопрос");
        entry(store, "assistant", "turn-2", "Второй финальный ответ");
        RagScriptEvaluator evaluator = new RagScriptEvaluator(store);
        var method = RagScriptEvaluator.class.getDeclaredMethod("trace", String.class);
        method.setAccessible(true);
        Object trace = method.invoke(evaluator, "dialog");
        check((boolean) trace.getClass().getMethod("linked").invoke(trace), "turnId alignment enabled");
        check(((List<?>) trace.getClass().getMethod("questionTurnIds").invoke(trace)).equals(List.of("turn-1", "turn-2")), "question order");
        Map<?, ?> turns = (Map<?, ?>) trace.getClass().getMethod("turns").invoke(trace);
        check(turns.size() == 2, "only visible final answers");
        check(((ObjectNode) turns.get("turn-2")).path("text").asText().equals("Второй финальный ответ"), "no shifted answer");
        Map<?, ?> retrievals = (Map<?, ?>) trace.getClass().getMethod("retrievals").invoke(trace);
        check(((ObjectNode) retrievals.get("turn-1")).path("text").asText().equals("Результат поиска 1"), "retrieval linked to question");
        System.out.println("RagEvaluationAlignmentSmokeTest: OK");
    }

    private static void entry(MemoryStore store, String kind, String turnId, String text) {
        store.appendEntry("dialog", kind, MAPPER.createObjectNode().put("turnId", turnId).put("text", text).toString());
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
