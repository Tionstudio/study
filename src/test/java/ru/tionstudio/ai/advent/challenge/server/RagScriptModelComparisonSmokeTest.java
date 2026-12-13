package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.Method;

/** Verifies that model-comparison reports expose retries, latency and traps. */
public class RagScriptModelComparisonSmokeTest {
    public static void main(String[] args) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode evaluation = mapper.createObjectNode();
        ArrayNode dialogs = evaluation.putArray("dialogs");
        dialogs.add(dialog(mapper, "qwen36", 7, 2, 3000, 2));
        dialogs.add(dialog(mapper, "kimi", 9, 0, 1000, 0));
        Method markdown = RagScriptEvaluator.class.getDeclaredMethod("markdown", ObjectNode.class);
        markdown.setAccessible(true);
        String report = (String) markdown.invoke(null, evaluation);
        assertValue(report.contains("Повторы после ошибок валидации"), "retry column");
        assertValue(report.contains("qwen36 | 7/10 | 2 | 3.0 с"), "local metrics");
        assertValue(report.contains("2/5 (40.0%)"), "hallucination share");
        assertValue(report.contains("Применимость локальной модели по типам вопросов"), "category analysis");
        assertValue(RagScriptEvaluator.isRefusal("IP-адрес в документах не указан."), "refusal: not specified");
        assertValue(RagScriptEvaluator.isRefusal("В документах отсутствует информация об адресе."), "refusal: missing information");
        assertValue(!RagScriptEvaluator.isRefusal("IP-адрес процессинга: 10.0.0.1."), "factual answer is not refusal");
        System.out.println("RagScriptModelComparisonSmokeTest: OK");
    }

    private static ObjectNode dialog(ObjectMapper mapper, String model, int correct,
                                     int retries, long duration, int hallucinated) {
        ObjectNode dialog = mapper.createObjectNode();
        dialog.put("name", model).put("mainModel", model).put("total", 10)
                .put("correct", correct).put("incorrect", 10 - correct).put("unanswerable", 5)
                .put("answerable", 5).put("correctRefusals", 5 - hallucinated)
                .put("validationRetries", retries).put("hallucinated", hallucinated)
                .put("avgDurationMs", duration).put("totalDurationMs", duration * 10);
        ObjectNode question = dialog.putArray("questions").addObject();
        question.put("category", "Определение термина").put("answerable", true)
                .put("correctnessStatus", "correct").put("durationMs", duration);
        for (int i = 0; i < hallucinated; i++) {
            ObjectNode trap = dialog.withArray("questions").addObject();
            trap.put("category", "Ловушка: контактные данные").put("answerable", false)
                    .put("correctnessStatus", "incorrect").put("durationMs", duration)
                    .put("hallucinated", true);
        }
        return dialog;
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
