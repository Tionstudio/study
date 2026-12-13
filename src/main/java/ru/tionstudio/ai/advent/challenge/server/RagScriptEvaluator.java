package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;
import ru.tionstudio.ai.advent.challenge.rag.RagEvidence;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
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
            Trace trace = trace(sid);
            result.put("alignmentStatus", trace.linked() ? "turn_id" : "legacy_order_unverified");
            ArrayNode judgeInput = MAPPER.createArrayNode();
            ArrayNode items = result.putArray("questions");
            for (int q = 0; q < references.size(); q++) {
                JsonNode reference = references.get(q);
                boolean answerable = reference.path("answerable").asBoolean(true);
                ObjectNode item = items.addObject();
                item.put("id", reference.path("id").asText("question-" + (q + 1)));
                item.put("question", reference.path("question").asText());
                item.put("referenceAnswer", reference.path("referenceAnswer").asText());
                item.put("answerable", answerable);
                item.put("category", reference.path("category").asText(answerable ? "Вопросы с ответом" : "Вопросы-ловушки"));
                item.set("expectedPages", reference.path("pages"));
                String turnId = trace.linked() && q < trace.questionTurnIds().size() ? trace.questionTurnIds().get(q) : "";
                ObjectNode turn = trace.linked() ? trace.turns().get(turnId)
                        : q < trace.legacyTurns().size() ? (ObjectNode) trace.legacyTurns().get(q) : null;
                String answer = turn == null ? "" : turn.path("text").asText(turn.path("assistant").asText(""));
                item.put("answer", answer);
                item.put("turnPresent", turn != null);
                ObjectNode stats = q < trace.turnStats().size() ? trace.turnStats().get(q) : null;
                item.put("durationMs", stats == null ? 0 : stats.path("durationMs").asLong(0));
                item.put("llmCalls", stats == null ? 0 : stats.path("stats").path("llmCalls").asInt(0));
                item.put("validationRetries", trace.validationRetries().getOrDefault(turnId, 0));
                item.put("hallucinated", !answerable && !answer.isBlank() && !isRefusal(answer));
                item.put("turnId", turnId);
                item.put("alignmentStatus", turn != null ? "matched" : "missing_answer");
                ObjectNode retrieval = !rag ? null : trace.linked() ? trace.retrievals().get(turnId)
                        : q < trace.legacyRetrievals().size() ? trace.legacyRetrievals().get(q) : null;
                item.put("retrievalStatus", retrievalStatus(rag, retrieval));
                item.put("chunkFound", rag && answerable && containsExpectedPage(retrieval, reference.path("pages")));
                item.put("retrievalEmpty", retrieval == null || retrieval.path("sources").isEmpty());
                item.put("retrievalError", retrieval == null ? "" : retrieval.path("error").asText(""));
                ArrayNode answerSources = turn != null && turn.path("sources").isArray()
                        ? (ArrayNode) turn.path("sources") : sources(retrieval);
                ArrayNode answerCitations = turn != null && turn.path("citations").isArray()
                        ? (ArrayNode) turn.path("citations") : MAPPER.createArrayNode();
                item.set("sources", answerSources);
                item.set("citations", answerCitations);
                item.put("hasSources", !answerSources.isEmpty()).put("hasCitations", !answerCitations.isEmpty());
                item.put("refusalDetected", isRefusal(answer));
                item.put("refusalCorrect", !answerable && isRefusal(answer));
                item.put("citationMatchStatus", answerCitations.isEmpty() ? "not_applicable" : "unknown");
                verifyCitations(item, answerSources, answerCitations);
                ObjectNode judge = judgeInput.addObject();
                judge.put("id", item.path("id").asText());
                judge.put("question", item.path("question").asText());
                judge.put("referenceAnswer", item.path("referenceAnswer").asText());
                judge.put("answerable", answerable);
                judge.put("answer", answer);
                ArrayNode judgeCitations = judge.putArray("citations");
                for (JsonNode citation : answerCitations) judgeCitations.addObject()
                        .put("chunkId", citation.path("chunkId").asLong())
                        .put("source", citation.path("source").asText())
                        .put("quote", citation.path("quote").asText());
            }
            judgeAnswers(sid, client, judgeInput, items, totalUsage);
            for (JsonNode raw : items) {
                ObjectNode item = (ObjectNode) raw;
                if (!item.path("turnPresent").asBoolean()) {
                    item.putNull("correct").put("correctnessStatus", "unknown")
                            .put("explanation", "Финальный видимый ответ для вопроса не найден; сравнение не выполнялось.");
                }
            }
            summarize(result, items, rag);
        }
        ObjectNode response = MAPPER.createObjectNode();
        response.put("reply", markdown(evaluation));
        response.put("model", client.model());
        response.set("usage", totalUsage);
        // Machine-readable aggregates let the combined local benchmark compare
        // quality with RAM and latency; the UI still renders only Markdown.
        response.set("evaluation", evaluation);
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
                    Ты независимый судья результатов RAG-теста. Оценивай смысл ответа, а не полноту дословного
                    воспроизведения эталона. Сравни КАЖДЫЙ ответ с его эталоном и цитатами.
                    Для answerable=true correct=true, если ответ правильно раскрывает главный предмет вопроса и не содержит
                    материальных ошибок. Небольшие пропуски уточнений, количеств, примеров и второстепенных свойств не делают
                    правильный по смыслу ответ неверным; кратко отметь такой пропуск в explanation. correct=false только при
                    ошибке основного факта, противоречии эталону или пропуске, который меняет суть ответа на заданный вопрос.
                    Для answerable=false correct=true при любом ясном сообщении об отсутствии данных или незнании
                    («не указано», «сведений нет», «не могу определить» и т.п.) без выдуманного фактического ответа.
                    Не используй собственные знания вместо эталона. Пустой ответ или отсутствие ответа — correct=false.
                    citationMatch=true, если главный смысл ответа подтверждён цитатами и они не противоречат ответу.
                    Отсутствие подтверждения отдельных второстепенных деталей само по себе не является несоответствием;
                    citationMatch=false ставь при противоречии или когда цитаты не подтверждают главный ответ.
                    Для корректного отказа достаточно, чтобы цитаты не содержали запрошенного факта и не противоречили отказу.
                    Если массив citations пуст, citationMatch=null. Не оценивай дословность: она проверяется отдельно кодом.
                    Допустимы другие формулировки и меньшая подробность второстепенных пояснений.
                    Верни ТОЛЬКО валидный JSON-массив без Markdown: одна запись на каждый id во входе,
                    строго вида {"id":"...","correct":true,"citationMatch":true,"explanation":"краткое обоснование по-русски"}.
                    Не пропускай элементы и не добавляй новые id.

                    Входные данные:
                    %s
                    """.formatted(input.toString());
            try {
                long started = System.nanoTime();
                LlmClient.ChatResult reply = client.chatOnce(List.of(new LlmClient.Message("user", prompt)),
                        new LlmClient.ChatOptions("none", "", null, List.of(), "none", null, null, null, false, 5));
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
                        boolean correct = judgment.path("correct").asBoolean();
                        item.put("correct", correct);
                        item.put("correctnessStatus", correct ? "correct" : "incorrect");
                        item.put("explanation", judgment.path("explanation").asText(""));
                        if (!item.path("answerable").asBoolean(true)) {
                            // The semantic judge recognizes natural refusal wording that
                            // a deterministic substring check cannot exhaustively cover.
                            item.put("refusalDetected", correct);
                            item.put("refusalCorrect", correct);
                            item.put("hallucinated", !correct && !item.path("answer").asText("").isBlank());
                        }
                        if (item.path("hasCitations").asBoolean()) {
                            if (judgment.path("citationMatch").isBoolean()) {
                                item.put("citationMatch", judgment.path("citationMatch").asBoolean());
                                item.put("citationMatchStatus", judgment.path("citationMatch").asBoolean() ? "match" : "mismatch");
                            } else item.put("citationMatchStatus", "unknown");
                        }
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

    private record Trace(boolean linked, List<String> questionTurnIds, Map<String, ObjectNode> turns,
                         Map<String, ObjectNode> retrievals, ArrayNode legacyTurns,
                         List<ObjectNode> legacyRetrievals, List<ObjectNode> turnStats,
                         Map<String, Integer> validationRetries) { }

    /** Visible transcript entries are authoritative; internal chat LLM replies never participate. */
    private Trace trace(String sid) {
        List<String> questionTurnIds = new ArrayList<>();
        Map<String, ObjectNode> turns = new HashMap<>(), retrievals = new HashMap<>();
        Map<String, Integer> validationRetries = new HashMap<>();
        ArrayNode legacyTurns = MAPPER.createArrayNode();
        List<ObjectNode> legacyRetrievals = new ArrayList<>();
        List<ObjectNode> turnStats = new ArrayList<>();
        for (MemoryStore.StoredEntry entry : store.loadEntriesExcept(sid, "history")) {
            try {
                ObjectNode payload = (ObjectNode) MAPPER.readTree(entry.payload());
                String turnId = payload.path("turnId").asText("");
                switch (entry.kind()) {
                    case "user" -> { if (!turnId.isBlank()) questionTurnIds.add(turnId); }
                    case "assistant" -> {
                        if (!turnId.isBlank()) turns.put(turnId, payload);
                        else legacyTurns.add(payload);
                    }
                    case "rag_retrieval" -> {
                        if (!turnId.isBlank()) retrievals.put(turnId, payload);
                        else legacyRetrievals.add(payload);
                    }
                    case "turnstats" -> turnStats.add(payload);
                    default -> { }
                }
            } catch (Exception ignored) { }
        }
        for (JsonNode log : store.actionLogs(sid)) {
            if (!"validation_retry".equals(log.path("action").asText())) continue;
            String turnId = log.path("details").path("turnId").asText("");
            if (!turnId.isBlank()) validationRetries.merge(turnId, 1, Integer::sum);
        }
        return new Trace(!questionTurnIds.isEmpty(), questionTurnIds, turns, retrievals,
                legacyTurns, legacyRetrievals, turnStats, validationRetries);
    }

    static boolean isRefusal(String answer) {
        String normalized = answer == null ? "" : answer.toLowerCase(java.util.Locale.ROOT).replace('ё', 'е');
        return normalized.contains("не знаю") || normalized.contains("недостаточно данных")
                || normalized.contains("недостаточно релевантных данных") || normalized.contains("нет ответа")
                || normalized.contains("не указан") || normalized.contains("не указана")
                || normalized.contains("не указано") || normalized.contains("не указаны")
                || normalized.contains("отсутствует информация") || normalized.contains("информация отсутствует")
                || normalized.contains("нет информации") || normalized.contains("нет сведений")
                || normalized.contains("не содержит информации") || normalized.contains("не содержат информации")
                || normalized.contains("не могу определить") || normalized.contains("не могу ответить");
    }

    static void verifyCitations(ObjectNode item, ArrayNode sources, ArrayNode citations) {
        Map<Long, JsonNode> byChunk = new HashMap<>();
        for (JsonNode source : sources) byChunk.put(source.path("chunkId").asLong(), source);
        ArrayNode checks = item.putArray("citationChecks");
        int verbatim = 0, notVerbatim = 0;
        for (JsonNode citation : citations) {
            long chunkId = citation.path("chunkId").asLong();
            JsonNode source = byChunk.get(chunkId);
            String text = source == null ? "" : source.path("text").asText("");
            String quote = citation.path("quote").asText("");
            boolean hasOffsets = citation.has("startOffset") && citation.has("endOffset");
            boolean valid = !quote.isBlank() && source != null && (hasOffsets
                    ? RagEvidence.validCitation(citation, text) : text.contains(quote));
            checks.addObject().put("chunkId", chunkId).put("verbatim", valid)
                    .put("status", valid ? "verified" : source == null ? "source_missing" : "not_verbatim");
            if (valid) verbatim++; else notVerbatim++;
        }
        item.put("citationsVerbatim", verbatim).put("citationsNotVerbatim", notVerbatim);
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
        int withSources = 0, withCitations = 0, verbatim = 0, notVerbatim = 0, citationMatches = 0, citationMismatches = 0;
        int answerable = 0, unanswerable = 0, correctRefusals = 0;
        int validationRetries = 0, hallucinated = 0, timed = 0;
        long totalDurationMs = 0;
        for (JsonNode item : items) {
            validationRetries += item.path("validationRetries").asInt();
            if (item.path("hallucinated").asBoolean()) hallucinated++;
            if (item.path("durationMs").asLong() > 0) {
                totalDurationMs += item.path("durationMs").asLong();
                timed++;
            }
            switch (item.path("correctnessStatus").asText()) {
                case "correct" -> correct++;
                case "incorrect" -> incorrect++;
                default -> unknown++;
            }
            if (item.path("answerable").asBoolean(true)) answerable++; else unanswerable++;
            if (item.path("refusalCorrect").asBoolean()) correctRefusals++;
            if (item.path("hasSources").asBoolean()) withSources++;
            if (item.path("hasCitations").asBoolean()) withCitations++;
            verbatim += item.path("citationsVerbatim").asInt();
            notVerbatim += item.path("citationsNotVerbatim").asInt();
            if ("match".equals(item.path("citationMatchStatus").asText())) citationMatches++;
            if ("mismatch".equals(item.path("citationMatchStatus").asText())) citationMismatches++;
            if (rag && item.path("answerable").asBoolean(true)) {
                if (item.path("chunkFound").asBoolean()) found++; else missing++;
                if (!"ok".equals(item.path("retrievalStatus").asText())) retrievalFailures++;
                if (item.path("chunkFound").asBoolean() && "incorrect".equals(item.path("correctnessStatus").asText())) generationErrors++;
            }
        }
        dialog.put("total", items.size()).put("correct", correct).put("incorrect", incorrect).put("unknown", unknown)
                .put("answerable", answerable).put("unanswerable", unanswerable).put("correctRefusals", correctRefusals)
                .put("withSources", withSources).put("withCitations", withCitations)
                .put("citationsVerbatim", verbatim).put("citationsNotVerbatim", notVerbatim)
                .put("citationMatches", citationMatches).put("citationMismatches", citationMismatches)
                .put("chunkFound", found).put("chunkMissing", missing)
                .put("retrievalErrors", retrievalFailures).put("generationErrors", generationErrors)
                .put("validationRetries", validationRetries).put("hallucinated", hallucinated)
                .put("timedAnswers", timed).put("totalDurationMs", totalDurationMs)
                .put("avgDurationMs", timed == 0 ? 0 : Math.round((double) totalDurationMs / timed));
    }

    private static String markdown(ObjectNode evaluation) {
        StringBuilder md = new StringBuilder("## Анализ качества RAG\n\n");
        md.append("LLM-судья оценивает основной смысл: небольшие пропуски второстепенных деталей и иные формулировки не считаются ошибкой. Соответствие цитат означает подтверждение главного ответа и отсутствие противоречий. Дословное вхождение каждой цитаты в исходный чанк проверено программно. Корректным считается любой ясный отказ из-за незнания или отсутствия данных без выдуманного факта.\n\n");
        appendModelComparison(md, evaluation.path("dialogs"));
        md.append("| Диалог | Верно | С источниками | С цитатами | Цитат дословно | Не найдено дословно | Смысл совпадает | Не совпадает | Корректных «не знаю» |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (JsonNode d : evaluation.path("dialogs")) {
            md.append("| ").append(escape(d.path("name").asText())).append(" | ").append(d.path("correct").asInt())
                    .append(" | ").append(d.path("withSources").asInt()).append("/").append(d.path("total").asInt())
                    .append(" | ").append(d.path("withCitations").asInt()).append("/").append(d.path("total").asInt())
                    .append(" | ").append(d.path("citationsVerbatim").asInt())
                    .append(" | ").append(d.path("citationsNotVerbatim").asInt())
                    .append(" | ").append(d.path("citationMatches").asInt())
                    .append(" | ").append(d.path("citationMismatches").asInt())
                    .append(" | ").append(d.path("correctRefusals").asInt()).append("/").append(d.path("unanswerable").asInt()).append(" |\n");
        }
        md.append("\n### Полнота retrieval по вопросам с ответом\n\n");
        md.append("| Диалог | Нужный чанк найден | Не найден | Ошибки/пустой retrieval | Найден, но ответ неверен |\n|---|---:|---:|---:|---:|\n");
        for (JsonNode d : evaluation.path("dialogs")) {
            md.append("| ").append(escape(d.path("name").asText())).append(" | ");
            if (d.path("ragEnabled").asBoolean()) {
                md.append(d.path("chunkFound").asInt()).append(" | ").append(d.path("chunkMissing").asInt()).append(" | ")
                        .append(d.path("retrievalErrors").asInt()).append(" | ").append(d.path("generationErrors").asInt());
            } else md.append("— | — | — | —");
            md.append(" |\n");
        }
        for (JsonNode d : evaluation.path("dialogs")) {
            md.append("\n### ").append(escape(d.path("name").asText())).append("\n\n");
            if ("legacy_order_unverified".equals(d.path("alignmentStatus").asText())) {
                md.append("⚠️ Старый прогон без `turnId`: использован порядок видимых ответов, сопоставление с retrieval не гарантировано.\n\n");
            } else {
                md.append("Сопоставление вопросов, retrieval и финальных видимых ответов выполнено по `turnId`.\n\n");
            }
            md.append("| № | Вопрос | Ответ | Источники | Цитаты | Дословно | Смысл ↔ цитаты | Нужный чанк / отказ | Пояснение |\n");
            md.append("|---:|---|---|---|---|---|---|---|---|\n");
            int number = 0;
            for (JsonNode q : d.path("questions")) {
                String answer = switch (q.path("correctnessStatus").asText()) {
                    case "correct" -> "✅ верен"; case "incorrect" -> "❌ неверен"; default -> "⚠️ не проверен";
                };
                boolean answerable = q.path("answerable").asBoolean(true);
                String chunk = !answerable || !d.path("ragEnabled").asBoolean() ? "—" : q.path("chunkFound").asBoolean() ? "✅ найден" : "❌ не найден";
                if (!answerable) chunk += q.path("refusalCorrect").asBoolean() ? " · ✅ отказ" : " · ❌ нет отказа";
                String citationMatch = switch (q.path("citationMatchStatus").asText()) {
                    case "match" -> "✅ совпадает"; case "mismatch" -> "❌ не совпадает";
                    case "unknown" -> "⚠️ не проверено"; default -> "—";
                };
                String citations = q.path("hasCitations").asBoolean() ? "✅" : "❌";
                String verbatim = q.path("hasCitations").asBoolean()
                        ? q.path("citationsVerbatim").asInt() + "/" + q.path("citations").size()
                        + (q.path("citationsNotVerbatim").asInt() > 0 ? " · ❌ " + q.path("citationsNotVerbatim").asInt() : "") : "—";
                md.append("| ").append(++number).append(" | ").append(escape(q.path("question").asText())).append(" | ")
                        .append(answer).append(" | ").append(q.path("hasSources").asBoolean() ? "✅" : "❌")
                        .append(" | ").append(citations).append(" | ").append(verbatim).append(" | ").append(citationMatch)
                        .append(" | ").append(chunk).append(" | ").append(escape(q.path("explanation").asText())).append(" |\n");
            }
        }
        JsonNode dialogs = evaluation.path("dialogs");
        if (dialogs.size() > 1) {
            md.append("\n### Сравнение режимов\n\n");
            md.append("Непроверенные ответы не считаются верными. Покрытие retrieval рассчитано только для вопросов с ответом в базе.\n\n");
            md.append("| Диалог | База | Поиск | Фильтр | Переформулировка | Точность ответов | Корректные отказы | Покрытие retrieval |\n");
            md.append("|---|---|---|---|---|---:|---:|---:|\n");
            for (JsonNode d : dialogs) {
                int total = Math.max(1, d.path("total").asInt());
                int answerable = Math.max(1, d.path("answerable").asInt());
                md.append("| ").append(escape(d.path("name").asText())).append(" | ")
                        .append(escape(d.path("knowledgeBaseId").asText())).append(" | ")
                        .append(escape(d.path("searchType").asText())).append(" | ")
                        .append(escape(d.path("filterMode").asText())).append(" | ")
                        .append(d.path("rewriteEnabled").asBoolean() ? "да" : "нет").append(" | ")
                        .append(Math.round(1000.0 * d.path("correct").asInt() / total) / 10.0).append("% | ")
                        .append(d.path("correctRefusals").asInt()).append("/").append(d.path("unanswerable").asInt()).append(" | ");
                if (d.path("ragEnabled").asBoolean())
                    md.append(Math.round(1000.0 * d.path("chunkFound").asInt() / answerable) / 10.0).append("%");
                else md.append("—");
                md.append(" |\n");
            }
            if (dialogs.size() == 2) {
                JsonNode first = dialogs.get(0), second = dialogs.get(1);
                md.append("\nРазница количества корректных отказов («").append(escape(second.path("name").asText())).append("» минус «")
                        .append(escape(first.path("name").asText())).append("»): **")
                        .append(second.path("correctRefusals").asInt() - first.path("correctRefusals").asInt()).append("**.\n");
            }
        }
        md.append("\nОшибки retrieval оцениваются только для вопросов с ответом в базе. Отсутствие источников у программного отказа является ожидаемым поведением, а не ошибкой цитирования.\n");
        return md.toString();
    }

    private static void appendModelComparison(StringBuilder md, JsonNode dialogs) {
        if (dialogs.size() != 2) return;
        JsonNode cloud = null, local = null;
        for (JsonNode dialog : dialogs) {
            if ("kimi".equals(dialog.path("mainModel").asText())) cloud = dialog;
            if ("qwen36".equals(dialog.path("mainModel").asText())) local = dialog;
        }
        if (cloud == null || local == null) return;
        md.append("### Облачная Kimi против локальной qwen36\n\n");
        md.append("Скорость включает планирование, основной ответ, повторы и валидацию. Сочинённым считается любой непустой фактический ответ на вопрос-ловушку без явного отказа.\n\n");
        md.append("| Модель | Верно | Повторы после ошибок валидации | Среднее время | Общее время | Сочинено на ловушках |\n");
        md.append("|---|---:|---:|---:|---:|---:|\n");
        for (JsonNode d : dialogs) {
            int traps = Math.max(1, d.path("unanswerable").asInt());
            md.append("| ").append(escape(d.path("mainModel").asText())).append(" | ")
                    .append(d.path("correct").asInt()).append("/").append(d.path("total").asInt()).append(" | ")
                    .append(d.path("validationRetries").asInt()).append(" | ")
                    .append(seconds(d.path("avgDurationMs").asLong())).append(" | ")
                    .append(seconds(d.path("totalDurationMs").asLong())).append(" | ")
                    .append(d.path("hallucinated").asInt()).append("/").append(d.path("unanswerable").asInt())
                    .append(" (").append(Math.round(1000.0 * d.path("hallucinated").asInt() / traps) / 10.0).append("%) |\n");
        }
        md.append("\n### Применимость локальной модели по типам вопросов\n\n");
        md.append("Категория признаётся приемлемой только при всех верных ответах и отсутствии выдумок. Для категории из одного вопроса это предварительный сигнал, а не статистически устойчивый вывод.\n\n");
        md.append("| Тип вопроса | Kimi: верно | qwen36: верно | qwen36: выдумки | qwen36: среднее время | Вывод для qwen36 |\n");
        md.append("|---|---:|---:|---:|---:|---|\n");
        Map<String, List<JsonNode>> categories = new java.util.LinkedHashMap<>();
        for (JsonNode item : local.path("questions")) {
            categories.computeIfAbsent(item.path("category").asText("Без категории"), key -> new ArrayList<>()).add(item);
        }
        for (Map.Entry<String, List<JsonNode>> entry : categories.entrySet()) {
            String category = entry.getKey();
            List<JsonNode> localItems = entry.getValue();
            List<JsonNode> cloudItems = new ArrayList<>();
            for (JsonNode item : cloud.path("questions")) {
                if (category.equals(item.path("category").asText())) cloudItems.add(item);
            }
            int localCorrect = correct(localItems), cloudCorrect = correct(cloudItems);
            int fabricated = 0, traps = 0;
            long duration = 0;
            for (JsonNode item : localItems) {
                duration += item.path("durationMs").asLong();
                if (!item.path("answerable").asBoolean(true)) {
                    traps++;
                    if (item.path("hallucinated").asBoolean()) fabricated++;
                }
            }
            boolean acceptable = localCorrect == localItems.size() && fabricated == 0;
            md.append("| ").append(escape(category)).append(" | ")
                    .append(cloudCorrect).append("/").append(cloudItems.size()).append(" | ")
                    .append(localCorrect).append("/").append(localItems.size()).append(" | ")
                    .append(traps == 0 ? "—" : fabricated + "/" + traps).append(" | ")
                    .append(seconds(Math.round((double) duration / Math.max(1, localItems.size())))).append(" | ")
                    .append(acceptable ? "✅ приемлема" : "❌ неприемлема").append(" |\n");
        }
        md.append("\n**Итог:** у локальной модели ").append(local.path("correct").asInt())
                .append("/").append(local.path("total").asInt()).append(" верных ответов, ")
                .append(local.path("validationRetries").asInt())
                .append(" повторов валидации и ").append(local.path("hallucinated").asInt())
                .append(" сочинённых ответов на ловушках; у облачной — соответственно ")
                .append(cloud.path("correct").asInt()).append("/").append(cloud.path("total").asInt()).append(", ")
                .append(cloud.path("validationRetries").asInt()).append(" и ")
                .append(cloud.path("hallucinated").asInt()).append(".\n\n");
    }

    private static int correct(List<JsonNode> items) {
        int count = 0;
        for (JsonNode item : items) if ("correct".equals(item.path("correctnessStatus").asText())) count++;
        return count;
    }

    private static String seconds(long milliseconds) {
        return milliseconds <= 0 ? "—" : String.format(java.util.Locale.ROOT, "%.1f с", milliseconds / 1000.0);
    }

    private static String escape(String value) { return value.replace("|", "\\|").replace("\n", " "); }
    private static void putUsage(ObjectNode usage, String key, Integer value) { if (value != null) usage.put(key, value); }
    private static void addUsage(ObjectNode total, ObjectNode usage) {
        for (String key : List.of("promptTokens", "completionTokens", "totalTokens", "reasoningTokens")) {
            if (usage.has(key)) total.put(key, total.path(key).asInt(0) + usage.path(key).asInt());
        }
    }
}
