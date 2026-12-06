package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Reference-answer and retrieval-page evaluation for rag_reference_v1 scripts. */
final class RagScriptEvaluator {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final MemoryStore store;

    RagScriptEvaluator(MemoryStore store) { this.store = store; }

    ObjectNode evaluate(List<String> dialogIds, JsonNode script, LlmClient client) throws Exception {
        JsonNode references = script.path("evaluation").path("questions");
        if (!references.isArray() || references.isEmpty()) {
            throw new IllegalArgumentException("Сценарий не содержит evaluation.questions.");
        }
        ObjectNode evaluation = MAPPER.createObjectNode();
        evaluation.put("type", "rag_reference_v1");
        ArrayNode dialogs = evaluation.putArray("dialogs");
        ObjectNode totalUsage = MAPPER.createObjectNode();
        for (int d = 0; d < dialogIds.size(); d++) {
            String sid = dialogIds.get(d);
            JsonNode settings = script.path("dialogs").path(d).path("settings");
            boolean rag = "automatic".equals(settings.path("ragMode").asText())
                    && !settings.path("ragKbId").asText("").isBlank();
            ObjectNode result = dialogs.addObject();
            result.put("dialogId", sid);
            result.put("name", script.path("dialogs").path(d).path("name").asText(store.dialogTitle(sid)));
            result.put("knowledgeBaseId", settings.path("ragKbId").asText(""));
            result.put("searchType", settings.path("ragSearchType").asText(""));
            result.put("mainModel", settings.path("model").asText(""));
            result.put("filterMode", settings.path("relevance").path("filterMode").asText("off"));
            result.put("rewriteEnabled", settings.path("relevance").path("rewriteEnabled").asBoolean(false));
            result.put("ragEnabled", rag);
            ArrayNode turns = turns(sid);
            List<ObjectNode> retrievals = retrievals(sid);
            ArrayNode judgeInput = MAPPER.createArrayNode();
            ArrayNode items = result.putArray("questions");
            for (int q = 0; q < references.size(); q++) {
                JsonNode reference = references.get(q);
                ObjectNode item = items.addObject();
                item.put("id", reference.path("id").asText("question-" + (q + 1)));
                item.put("question", reference.path("question").asText());
                item.put("referenceAnswer", reference.path("referenceAnswer").asText());
                item.set("expectedPages", reference.path("pages"));
                JsonNode turn = q < turns.size() ? turns.get(q) : null;
                String answer = turn == null ? "" : turn.path("assistant").asText("");
                item.put("answer", answer);
                item.put("turnPresent", turn != null);
                JsonNode retrieval = rag && q < retrievals.size() ? retrievals.get(q) : null;
                item.put("retrievalStatus", retrievalStatus(rag, retrieval));
                item.put("chunkFound", rag && containsExpectedPage(retrieval, reference.path("pages")));
                item.put("retrievalEmpty", retrieval == null || retrieval.path("sources").isEmpty());
                item.put("retrievalError", retrieval == null ? "" : retrieval.path("error").asText(""));
                item.set("sources", sources(retrieval));
                ObjectNode judge = judgeInput.addObject();
                judge.put("id", item.path("id").asText());
                judge.put("question", item.path("question").asText());
                judge.put("referenceAnswer", item.path("referenceAnswer").asText());
                judge.put("answer", answer);
            }
            judgeAnswers(sid, client, judgeInput, items, totalUsage);
            summarize(result, items, rag);
        }
        ObjectNode response = MAPPER.createObjectNode();
        response.put("reply", markdown(evaluation));
        response.put("model", client.model());
        response.set("usage", totalUsage);
        // Do not return full answers, source texts and metadata: the UI renders only the Markdown report.
        store.logAction(dialogIds.get(0), "analysis", MAPPER.createObjectNode()
                .put("model", client.model()).put("scope", "script")
                .put("type", "rag_reference_v1").set("dialogIds", MAPPER.valueToTree(dialogIds)).toString());
        return response;
    }

    private void judgeAnswers(String sid, LlmClient client, ArrayNode input, ArrayNode items,
                              ObjectNode totalUsage) {
        Set<String> judged = new HashSet<>();
        for (int attempt = 0; attempt < 2 && judged.size() < items.size(); attempt++) {
            String prompt = """
                    Ты независимый судья результатов RAG-теста. Сравни КАЖДЫЙ ответ с его эталоном.
                    correct=true только если все существенные факты эталона переданы без материальных ошибок.
                    Допустимы другие формулировки и меньшая подробность второстепенных пояснений.
                    Не используй собственные знания вместо эталона. Пустой ответ или отсутствие ответа — correct=false.
                    Верни ТОЛЬКО валидный JSON-массив без Markdown: одна запись на каждый id во входе,
                    строго вида {"id":"...","correct":true,"explanation":"краткое обоснование по-русски"}.
                    Не пропускай элементы и не добавляй новые id.

                    Входные данные:
                    %s
                    """.formatted(input.toString());
            try {
                long started = System.nanoTime();
                LlmClient.ChatResult reply = client.chatOnce(List.of(new LlmClient.Message("user", prompt)),
                        new LlmClient.ChatOptions("none", "", null, List.of(), "none", null));
                long duration = (System.nanoTime() - started) / 1_000_000;
                ObjectNode usage = MAPPER.createObjectNode();
                putUsage(usage, "promptTokens", reply.promptTokens());
                putUsage(usage, "completionTokens", reply.completionTokens());
                putUsage(usage, "totalTokens", reply.totalTokens());
                putUsage(usage, "reasoningTokens", reply.reasoningTokens());
                addUsage(totalUsage, usage);
                store.logLlm(sid, "analysis_rag_judge", MAPPER.createObjectNode()
                        .put("model", client.model()).put("prompt", prompt).toString(),
                        reply.reply(), reply.reasoning(), "{}", usage.toString(), duration);
                JsonNode parsed = parseArray(reply.reply());
                if (parsed == null) continue;
                for (JsonNode judgment : parsed) {
                    String id = judgment.path("id").asText("");
                    if (judged.contains(id) || !judgment.has("correct") || !judgment.path("correct").isBoolean()) continue;
                    for (JsonNode raw : items) {
                        ObjectNode item = (ObjectNode) raw;
                        if (!id.equals(item.path("id").asText())) continue;
                        item.put("correct", judgment.path("correct").asBoolean());
                        item.put("correctnessStatus", judgment.path("correct").asBoolean() ? "correct" : "incorrect");
                        item.put("explanation", judgment.path("explanation").asText(""));
                        judged.add(id);
                        break;
                    }
                }
            } catch (Exception e) {
                store.logAction(sid, "analysis_rag_judge_error", MAPPER.createObjectNode()
                        .put("attempt", attempt + 1).put("error", String.valueOf(e.getMessage())).toString());
            }
        }
        for (JsonNode raw : items) {
            ObjectNode item = (ObjectNode) raw;
            if (!item.has("correctnessStatus")) {
                item.putNull("correct");
                item.put("correctnessStatus", "unknown");
                item.put("explanation", "Модель-судья не вернула проверяемый результат после двух попыток.");
            }
        }
    }

    private static JsonNode parseArray(String text) {
        if (text == null) return null;
        String clean = text.trim().replaceFirst("^```(?:json)?\\s*", "").replaceFirst("\\s*```$", "");
        int start = clean.indexOf('['), end = clean.lastIndexOf(']');
        if (start < 0 || end < start) return null;
        try {
            JsonNode parsed = MAPPER.readTree(clean.substring(start, end + 1));
            return parsed.isArray() ? parsed : null;
        } catch (Exception ignored) { return null; }
    }

    private ArrayNode turns(String sid) {
        ArrayNode turns = MAPPER.createArrayNode();
        ArrayNode logs = store.llmLogs(sid);
        for (int i = logs.size() - 1; i >= 0; i--) {
            JsonNode log = logs.get(i);
            if (!"chat".equals(log.path("kind").asText())) continue;
            String answer = log.path("response").asText("");
            // Tool/protocol calls are logged as chat requests too. They are not
            // the final answer shown to the user and must not shift turn indexes.
            if (isToolProtocolReply(answer)) continue;
            ObjectNode turn = turns.addObject();
            turn.put("assistant", answer);
        }
        return turns;
    }

    private static boolean isToolProtocolReply(String answer) {
        try {
            JsonNode parsed = MAPPER.readTree(answer);
            return parsed.isObject() && parsed.hasNonNull("tool");
        } catch (Exception ignored) {
            return false;
        }
    }

    private List<ObjectNode> retrievals(String sid) {
        List<ObjectNode> result = new ArrayList<>();
        for (MemoryStore.StoredEntry entry : store.loadEntries(sid, "rag_retrieval")) {
            try { result.add((ObjectNode) MAPPER.readTree(entry.payload())); }
            catch (Exception ignored) { }
        }
        return result;
    }

    private static String retrievalStatus(boolean rag, JsonNode retrieval) {
        if (!rag) return "not_applicable";
        if (retrieval == null) return "missing_record";
        if (!retrieval.path("error").asText("").isBlank()) return "error";
        if (retrieval.path("sources").isEmpty()) return "empty";
        return "ok";
    }

    private static boolean containsExpectedPage(JsonNode retrieval, JsonNode pages) {
        if (retrieval == null) return false;
        Set<Integer> expected = new HashSet<>();
        for (JsonNode page : pages) expected.add(page.asInt());
        for (JsonNode source : retrieval.path("sources")) {
            JsonNode metadata = source.path("metadata");
            int start = metadata.path("page").asInt(metadata.path("pageStart").asInt(-1));
            int end = metadata.path("pageEnd").asInt(start);
            for (int page = start; page <= end && page >= 0; page++) if (expected.contains(page)) return true;
        }
        return false;
    }

    private static ArrayNode sources(JsonNode retrieval) {
        ArrayNode result = MAPPER.createArrayNode();
        if (retrieval == null) return result;
        for (JsonNode source : retrieval.path("sources")) {
            ObjectNode compact = result.addObject();
            compact.put("chunkId", source.path("chunkId").asLong());
            compact.put("documentName", source.path("documentName").asText());
            compact.put("score", source.path("score").asDouble());
            compact.put("vectorScore", source.path("vectorScore").asDouble());
            compact.put("bm25Score", source.path("bm25Score").asDouble());
            compact.put("text", source.path("text").asText());
            compact.set("metadata", source.path("metadata"));
        }
        return result;
    }

    private static void summarize(ObjectNode dialog, ArrayNode items, boolean rag) {
        int correct = 0, incorrect = 0, unknown = 0, found = 0, missing = 0, retrievalFailures = 0, generationErrors = 0;
        for (JsonNode item : items) {
            switch (item.path("correctnessStatus").asText()) {
                case "correct" -> correct++;
                case "incorrect" -> incorrect++;
                default -> unknown++;
            }
            if (rag) {
                if (item.path("chunkFound").asBoolean()) found++; else missing++;
                if (!"ok".equals(item.path("retrievalStatus").asText())) retrievalFailures++;
                if (item.path("chunkFound").asBoolean() && "incorrect".equals(item.path("correctnessStatus").asText())) generationErrors++;
            }
        }
        dialog.put("total", items.size()).put("correct", correct).put("incorrect", incorrect).put("unknown", unknown)
                .put("chunkFound", found).put("chunkMissing", missing)
                .put("retrievalErrors", retrievalFailures).put("generationErrors", generationErrors);
    }

    private static String markdown(ObjectNode evaluation) {
        StringBuilder md = new StringBuilder("## Анализ качества RAG\n\n");
        md.append("Правильность ответа оценена LLM-судьёй по полному эталону. Попадание контекста проверено программно по страницам PDF, без привязки к `chunkId`.\n\n");
        md.append("| Диалог | Верно | Неверно | Не проверено | Нужный чанк найден | Не найден | Ошибки/пустой retrieval | Найден, но ответ неверен |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|---:|\n");
        for (JsonNode d : evaluation.path("dialogs")) {
            md.append("| ").append(escape(d.path("name").asText())).append(" | ").append(d.path("correct").asInt())
                    .append(" | ").append(d.path("incorrect").asInt()).append(" | ").append(d.path("unknown").asInt()).append(" | ");
            if (d.path("ragEnabled").asBoolean()) {
                md.append(d.path("chunkFound").asInt()).append(" | ").append(d.path("chunkMissing").asInt()).append(" | ")
                        .append(d.path("retrievalErrors").asInt()).append(" | ").append(d.path("generationErrors").asInt());
            } else md.append("— | — | — | —");
            md.append(" |\n");
        }
        for (JsonNode d : evaluation.path("dialogs")) {
            md.append("\n### ").append(escape(d.path("name").asText())).append("\n\n");
            md.append("| № | Вопрос | Ответ | Нужный чанк | Тип ошибки / пояснение |\n|---:|---|---|---|---|\n");
            int number = 0;
            for (JsonNode q : d.path("questions")) {
                String answer = switch (q.path("correctnessStatus").asText()) {
                    case "correct" -> "✅ верен"; case "incorrect" -> "❌ неверен"; default -> "⚠️ не проверен";
                };
                String chunk = !d.path("ragEnabled").asBoolean() ? "—" : q.path("chunkFound").asBoolean() ? "✅ найден" : "❌ не найден";
                String type;
                if ("unknown".equals(q.path("correctnessStatus").asText())) type = "Оценка недоступна";
                else if (d.path("ragEnabled").asBoolean() && !q.path("chunkFound").asBoolean()) type = "Retrieval: нужный фрагмент не найден";
                else if ("incorrect".equals(q.path("correctnessStatus").asText()) && d.path("ragEnabled").asBoolean()) type = "Генерация: контекст найден, ответ неверен";
                else if ("incorrect".equals(q.path("correctnessStatus").asText())) type = "Ответ без RAG неверен";
                else type = "—";
                md.append("| ").append(++number).append(" | ").append(escape(q.path("question").asText())).append(" | ")
                        .append(answer).append(" | ").append(chunk).append(" | ").append(escape(type + "; " + q.path("explanation").asText())).append(" |\n");
            }
        }
        JsonNode dialogs = evaluation.path("dialogs");
        if (dialogs.size() > 1) {
            md.append("\n### Сравнение режимов\n\n");
            md.append("Все проценты ниже рассчитаны от общего числа контрольных вопросов; непроверенные ответы не считаются верными.\n\n");
            md.append("| Диалог | База | Поиск | Фильтр | Переформулировка | Точность ответов | Покрытие retrieval |\n");
            md.append("|---|---|---|---|---|---:|---:|\n");
            for (JsonNode d : dialogs) {
                int total = Math.max(1, d.path("total").asInt());
                md.append("| ").append(escape(d.path("name").asText())).append(" | ")
                        .append(escape(d.path("knowledgeBaseId").asText())).append(" | ")
                        .append(escape(d.path("searchType").asText())).append(" | ")
                        .append(escape(d.path("filterMode").asText())).append(" | ")
                        .append(d.path("rewriteEnabled").asBoolean() ? "да" : "нет").append(" | ")
                        .append(Math.round(1000.0 * d.path("correct").asInt() / total) / 10.0).append("% | ");
                if (d.path("ragEnabled").asBoolean())
                    md.append(Math.round(1000.0 * d.path("chunkFound").asInt() / total) / 10.0).append("%");
                else md.append("—");
                md.append(" |\n");
            }
            if (dialogs.size() == 2) {
                JsonNode first = dialogs.get(0), second = dialogs.get(1);
                md.append("\nРазница количества верных ответов («").append(escape(second.path("name").asText())).append("» минус «")
                        .append(escape(first.path("name").asText())).append("»): **")
                        .append(second.path("correct").asInt() - first.path("correct").asInt()).append("**.\n");
            }
        }
        md.append("\nЕсли нужный чанк не найден, ошибка относится к retrieval независимо от итогового ответа. Если чанк найден, но ответ неверен, ошибка относится к генерации. Для диалога без RAG отсутствие retrieval не считается ошибкой поиска.\n");
        return md.toString();
    }

    private static String escape(String value) { return value.replace("|", "\\|").replace("\n", " "); }
    private static void putUsage(ObjectNode usage, String key, Integer value) { if (value != null) usage.put(key, value); }
    private static void addUsage(ObjectNode total, ObjectNode usage) {
        for (String key : List.of("promptTokens", "completionTokens", "totalTokens", "reasoningTokens")) {
            if (usage.has(key)) total.put(key, total.path(key).asInt(0) + usage.path(key).asInt());
        }
    }
}
