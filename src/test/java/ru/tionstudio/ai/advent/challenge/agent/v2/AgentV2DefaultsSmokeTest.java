package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

public class AgentV2DefaultsSmokeTest {
    public static void main(String[] args) throws Exception {
        Path db = Files.createTempDirectory("agent-v2-defaults").resolve("settings.db");
        try {
            MemoryStore store = new MemoryStore(db);
            String id = UUID.randomUUID().toString();
            store.createDialog(id, "Проверка defaults", "brief-plain");
            ObjectNode saved = store.dialogSettings(id);
            assertValue(saved.path("model").asText().equals("kimi"), "model");
            assertValue(saved.path("contextMessages").asInt() == 5, "contextMessages");
            assertValue(saved.path("slidingMessages").asInt() == 5, "slidingMessages");
            assertValue(saved.path("ragKbId").asText().equals("2d8d434c-229b-4424-9694-b2cf009389c8"), "ragKbId");
            assertValue(saved.path("ragMode").asText().equals("automatic"), "ragMode");
            assertValue(saved.path("ragSearchType").asText().equals("hybrid"), "ragSearchType");
            assertValue(saved.path("ragTopK").asInt() == 10, "ragTopK");
            assertValue(saved.path("ragPreFilterTopK").asInt() == 20, "ragPreFilterTopK");
            assertValue(saved.path("ragMaxTokens").asInt() == 5000, "ragMaxTokens");
            assertValue(saved.path("ragParentContext").asBoolean(), "ragParentContext");
            assertValue(saved.path("ragSufficiencyEnabled").asBoolean(), "ragSufficiencyEnabled");
            assertValue(saved.path("relevance").path("rewriteEnabled").asBoolean(), "rewriteEnabled");
            assertValue(saved.path("relevance").path("relevanceModel").asText().equals("kimi"), "relevanceModel");
            System.out.println("AgentV2DefaultsSmokeTest: OK — новый диалог сохранил полный набор defaults");
        } finally {
            try (var stream = Files.walk(db.getParent()).sorted(java.util.Comparator.reverseOrder())) {
                stream.forEach(path -> { try { Files.deleteIfExists(path); } catch (Exception ignored) { } });
            }
        }
    }

    private static void assertValue(boolean condition, String field) {
        if (!condition) throw new AssertionError("Некорректный default: " + field);
    }
}
