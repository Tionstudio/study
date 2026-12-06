package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Programmatic citation/refusal checks used by RAG script analysis. */
public final class RagCitationEvaluationSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        ObjectNode item = MAPPER.createObjectNode();
        ArrayNode sources = MAPPER.createArrayNode();
        sources.addObject().put("chunkId", 1).put("text", "Первая часть. Вторая часть.");
        ArrayNode citations = MAPPER.createArrayNode();
        citations.addObject().put("chunkId", 1).put("quote", "Первая часть.")
                .put("startOffset", 0).put("endOffset", 13);
        citations.addObject().put("chunkId", 1).put("quote", "Первая часть.")
                .put("startOffset", 1).put("endOffset", 14);
        citations.addObject().put("chunkId", 2).put("quote", "Несуществующая цитата");
        RagScriptEvaluator.verifyCitations(item, sources, citations);
        check(item.path("citationsVerbatim").asInt() == 1, "valid exact citation");
        check(item.path("citationsNotVerbatim").asInt() == 2, "wrong offsets and missing source counted");
        check(item.path("citationChecks").get(0).path("verbatim").asBoolean(), "verified status");
        check(item.path("citationChecks").get(2).path("status").asText().equals("source_missing"), "missing source status");
        check(RagScriptEvaluator.isRefusal("Не знаю."), "explicit refusal");
        check(RagScriptEvaluator.isRefusal("Недостаточно релевантных данных в базе знаний для ответа."), "gate refusal");
        check(RagScriptEvaluator.isRefusal("В контексте нет ответа."), "context refusal");
        check(!RagScriptEvaluator.isRefusal("Используется один Мастер-ключ."), "factual answer is not refusal");
        System.out.println("RagCitationEvaluationSmokeTest: OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
