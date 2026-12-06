package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore;

import java.nio.file.Files;

/** Visible-turn alignment and retrieval evidence supplied to dialog analysis. */
public final class RagDialogContinuitySmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        MemoryStore store = new MemoryStore(Files.createTempDirectory("rag-dialog-analysis").resolve("settings.db"));
        store.createDialog("dialog", "test");
        store.logLlm("dialog", "chat", "{}", "Промежуточный ответ не должен попасть в анализ", "", "{}", "{}", 1);
        store.appendEntry("dialog", "user", MAPPER.createObjectNode()
                .put("turnId", "turn-1").put("text", "Что означает Secret Id?").toString());
        ObjectNode retrieval = MAPPER.createObjectNode()
                .put("turnId", "turn-1").put("originalQuery", "Что означает Secret Id?")
                .put("searchQuery", "Secret Id номер ячейки");
        retrieval.putArray("sources").addObject().put("chunkId", 8).put("source", "POS.pdf")
                .put("documentName", "POS.pdf").put("section", "Введение")
                .put("text", "Secret Id — номер ячейки секретной области.");
        store.appendEntry("dialog", "rag_retrieval", retrieval.toString());
        ObjectNode answer = MAPPER.createObjectNode().put("turnId", "turn-1")
                .put("text", "Secret Id — номер ячейки.");
        answer.putArray("sources").addObject().put("chunkId", 8).put("source", "POS.pdf");
        answer.putArray("citations").addObject().put("chunkId", 8).put("quote", "Secret Id — номер ячейки");
        store.appendEntry("dialog", "assistant", answer.toString());
        store.appendEntry("dialog", "user", MAPPER.createObjectNode()
                .put("turnId", "turn-2").put("text", "Кто задаёт его значение?").toString());

        ArrayNode turns = AgentV2Controller.analysisTurns(store, "dialog");
        check(turns.size() == 2, "one analysis item per visible user turn");
        ObjectNode first = (ObjectNode) turns.get(0);
        check(first.path("user").asText().equals("Что означает Secret Id?"), "question alignment");
        check(first.path("assistant").asText().equals("Secret Id — номер ячейки."), "visible answer only");
        check(first.path("answerPresent").asBoolean(), "answer marker");
        check(first.path("hasSources").asBoolean() && first.path("hasCitations").asBoolean(), "answer evidence flags");
        check(first.path("retrievalStatus").asText().equals("ok"), "retrieval status");
        check(first.path("retrievedChunks").get(0).path("chunkId").asLong() == 8, "retrieval chunk id");
        check(first.path("retrievedChunks").get(0).path("text").asText().contains("номер ячейки"), "retrieval text available");
        ObjectNode second = (ObjectNode) turns.get(1);
        check(second.path("number").asInt() == 2 && second.path("user").asText().contains("Кто задаёт"), "context question retained");
        check(!second.path("answerPresent").asBoolean(), "missing answer is explicit");
        check(second.path("retrievalStatus").asText().equals("missing_record"), "missing retrieval is explicit");
        System.out.println("RagDialogContinuitySmokeTest: OK");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
