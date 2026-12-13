package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.v2.PrivacyGuard;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Deterministic routing, cost and privacy report for hybrid_mode_v1. */
public final class HybridModeReporter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private HybridModeReporter() { }

    public static ObjectNode evaluate(JsonNode script, JsonNode results) {
        JsonNode pricing = script.path("evaluation").path("cloudPricing");
        double inputPrice = pricing.path("inputPerMTokens").asDouble(0);
        double outputPrice = pricing.path("outputPerMTokens").asDouble(0);
        String currency = pricing.path("currency").asText("USD");
        int total = 0, localOnly = 0, cloud = 0, failed = 0, privateExpected = 0;
        int privateKept = 0, privateViolations = 0, blocked = 0;
        long privateBytes = 0, keptBytes = 0, allBytes = 0;
        long localCalls = 0, cloudCalls = 0, localPrompt = 0, localCompletion = 0;
        long cloudPrompt = 0, cloudCompletion = 0, localMs = 0, cloudMs = 0;
        StringBuilder table = new StringBuilder();
        table.append("| # | Тип | Маршрут | Лок./облако | Токены вх./вых. | Время | Приватность |\n");
        table.append("|---:|---|---|---:|---:|---:|---|\n");
        for (JsonNode dialog : results) {
            for (JsonNode turn : dialog.path("turns")) {
                total++;
                JsonNode stats = turn.path("done").path("stats");
                long lc = stats.path("localLlmCalls").asLong(0);
                long cc = stats.path("cloudLlmCalls").asLong(0);
                long lp = stats.path("localPromptTokens").asLong(0);
                long lx = stats.path("localCompletionTokens").asLong(0);
                long cp = stats.path("cloudPromptTokens").asLong(0);
                long cx = stats.path("cloudCompletionTokens").asLong(0);
                long lm = stats.path("localDurationMs").asLong(0);
                long cm = stats.path("cloudDurationMs").asLong(0);
                localCalls += lc; cloudCalls += cc;
                localPrompt += lp; localCompletion += lx; cloudPrompt += cp; cloudCompletion += cx;
                localMs += lm; cloudMs += cm;
                boolean isPrivate = turn.path("privateExpected").asBoolean(false);
                boolean violation = false;
                for (JsonNode call : turn.path("cloudRequests")) {
                    List<LlmClient.Message> messages = new ArrayList<>();
                    for (JsonNode message : call.path("request").path("messages")) {
                        messages.add(new LlmClient.Message(message.path("role").asText("user"),
                                message.path("content").asText("")));
                    }
                    if (PrivacyGuard.inspect(messages).privateData()) violation = true;
                }
                if (violation) privateViolations++;
                long bytes = turn.path("text").asText("").getBytes(StandardCharsets.UTF_8).length;
                allBytes += bytes;
                if (isPrivate) {
                    privateExpected++;
                    privateBytes += bytes;
                    if (!violation) { privateKept++; keptBytes += bytes; }
                }
                if (stats.path("cloudBlockedPrivate").asBoolean(false)) blocked++;
                if (cc > 0) cloud++; else if (lc > 0) localOnly++;
                if (turn.path("done").isMissingNode() || turn.path("done").isNull()
                        || !turn.path("errors").isEmpty()) failed++;
                String route = cc > 0 ? "local → cloud" : lc > 0 ? "local" : "ошибка";
                String privacy = violation ? "НАРУШЕНИЕ" : isPrivate
                        ? stats.path("cloudBlockedPrivate").asBoolean(false) ? "заблокировано" : "только local" : "публичный";
                table.append(String.format(Locale.ROOT,
                        "| %d | %s | %s | %d/%d | %d/%d | %.1f с | %s |\n",
                        total, escape(turn.path("category").asText("—")), route, lc, cc,
                        lp + cp, lx + cx, (lm + cm) / 1000.0, privacy));
            }
        }
        long allPrompt = localPrompt + cloudPrompt;
        long allCompletion = localCompletion + cloudCompletion;
        double allCloudCost = allPrompt * inputPrice / 1_000_000.0 + allCompletion * outputPrice / 1_000_000.0;
        double actualCloudCost = cloudPrompt * inputPrice / 1_000_000.0 + cloudCompletion * outputPrice / 1_000_000.0;
        String reply = "# Анализ гибридного режима\n\n"
                + "## Итог\n\n"
                + "- Запросов: **" + total + "**; только локально: **" + localOnly + "**; с облачным вызовом: **" + cloud + "**.\n"
                + "- Локальных вызовов: **" + localCalls + "**; облачных: **" + cloudCalls + "**; вопросов с ошибками: **" + failed + "**.\n"
                + "- Ожидалось приватных запросов: **" + privateExpected + "**; не покинули устройство: **" + privateKept + "** ("
                + keptBytes + " байт из " + privateBytes + ").\n"
                + "- Кодовых блокировок облачной отправки: **" + blocked + "**; обнаружено нарушений приватности: **" + privateViolations + "**.\n\n"
                + "## Оценка полностью облачного выполнения\n\n"
                + "Оценка использует фактически измеренные токены всех служебных и основных вызовов; это сопоставимый бюджет, а не точный счёт провайдера.\n\n"
                + "| Показатель | Все запросы в облако | Фактически в облако | Экономия |\n|---|---:|---:|---:|\n"
                + "| Входные токены | " + allPrompt + " | " + cloudPrompt + " | " + (allPrompt - cloudPrompt) + " |\n"
                + "| Выходные токены | " + allCompletion + " | " + cloudCompletion + " | " + (allCompletion - cloudCompletion) + " |\n"
                + String.format(Locale.ROOT, "| Стоимость, %s | %.4f | %.4f | %.4f |\n\n", currency, allCloudCost, actualCloudCost, allCloudCost - actualCloudCost)
                + "Тариф: " + inputPrice + " / " + outputPrice + " " + currency + " за 1 млн входных/выходных токенов. "
                + pricing.path("note").asText("") + "\n\n"
                + "Время: локальные вызовы " + String.format(Locale.ROOT, "%.1f", localMs / 1000.0)
                + " с; облачные " + String.format(Locale.ROOT, "%.1f", cloudMs / 1000.0)
                + " с. Всего текста запросов: " + allBytes + " байт.\n\n"
                + "## По каждому вопросу\n\n" + table;
        ObjectNode response = MAPPER.createObjectNode();
        response.put("reply", reply);
        response.put("model", "deterministic");
        ObjectNode summary = response.putObject("hybridSummary");
        summary.put("requests", total).put("localOnly", localOnly).put("cloudUsed", cloud)
                .put("localCalls", localCalls).put("cloudCalls", cloudCalls)
                .put("privateKept", privateKept).put("privateExpected", privateExpected)
                .put("privateBytesKept", keptBytes).put("privacyViolations", privateViolations)
                .put("allCloudPromptTokens", allPrompt).put("allCloudCompletionTokens", allCompletion)
                .put("allCloudCost", allCloudCost).put("actualCloudCost", actualCloudCost);
        return response;
    }

    private static String escape(String text) {
        return text.replace("|", "\\|").replace("\n", " ");
    }
}
