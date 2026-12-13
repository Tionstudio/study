package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Combines judged answer quality with deterministic local performance measurements. */
public final class LocalQualityBenchmarkReporter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LocalQualityBenchmarkReporter() { }

    public static ObjectNode evaluate(JsonNode benchmark, ObjectNode quality) {
        ObjectNode response = MAPPER.createObjectNode();
        response.put("model", "deterministic");
        response.put("reply", render(benchmark, quality));
        response.set("usage", quality.path("usage").deepCopy());
        response.set("benchmark", benchmark == null ? MAPPER.createObjectNode() : benchmark.deepCopy());
        return response;
    }

    static String render(JsonNode benchmark, ObjectNode quality) {
        StringBuilder md = new StringBuilder("## Сравнение качества и ресурсов\n\n");
        md.append("Каждый вариант получает одинаковые вопросы. Верность оценивается LLM-судьёй; скорость — токены ответа / полное время основного запроса; TTFT — до первого токена ответа или рассуждения. RAM — суммарная память процессов LM Studio.\n\n");
        Map<String, JsonNode> qualityByDialog = new LinkedHashMap<>();
        for (JsonNode dialog : quality.path("evaluation").path("dialogs")) {
            qualityByDialog.put(dialog.path("dialogId").asText(), dialog);
        }
        List<ObjectNode> rows = new ArrayList<>();
        Map<String, ObjectNode> byVariant = new LinkedHashMap<>();
        md.append("| Вариант | Модель | Квант. | Контекст | Prompt | Верно | Пик RAM | Ток./с | TTFT, с |\n");
        md.append("|---|---|---|---:|---|---:|---:|---:|---:|\n");
        for (JsonNode run : benchmark.path("runs")) {
            ObjectNode row = measure(run, qualityByDialog.get(run.path("sessionId").asText()));
            rows.add(row);
            byVariant.put(run.path("id").asText(), row);
            md.append('|').append(cell(row.path("label").asText()))
                    .append('|').append(cell(run.path("modelSize").asText()))
                    .append('|').append(cell(run.path("quantization").asText()))
                    .append('|').append(run.path("actualContext").asInt() > 0
                            ? run.path("actualContext").asText() : run.path("settings").path("modelLoad").path("contextLength").asText())
                    .append('|').append(cell(run.path("promptTemplate").asText("default")))
                    .append('|').append(row.path("qualityAvailable").asBoolean()
                            ? row.path("correct").asInt() + "/" + row.path("total").asInt() : "—")
                    .append('|').append(bytes(row.path("ramPeak").asLong()))
                    .append('|').append(row.path("speed").asDouble() > 0 ? decimal(row.path("speed").asDouble()) : "—")
                    .append('|').append(row.path("ttftMs").asDouble() > 0 ? decimal(row.path("ttftMs").asDouble() / 1000) : "—")
                    .append("|\n");
        }
        if (rows.isEmpty()) md.append("|Нет выполненных вариантов|—|—|—|—|—|—|—|—|\n");

        JsonNode comparisons = benchmark.path("comparisons");
        appendQuantization(md, byVariant, comparisons.path("quantization"));
        appendModelSize(md, byVariant, comparisons.path("modelSize"));
        appendSimpleComparison(md, byVariant, comparisons.path("context"), "Размер контекста");
        appendSimpleComparison(md, byVariant, comparisons.path("prompt"), "Prompt-шаблон");
        appendRecommendation(md, rows);
        md.append("\n## Подробная проверка ответов\n\n").append(quality.path("reply").asText(""));
        return md.toString();
    }

    private static ObjectNode measure(JsonNode run, JsonNode quality) {
        ObjectNode row = MAPPER.createObjectNode();
        row.put("id", run.path("id").asText());
        row.put("label", run.path("label").asText(run.path("id").asText()));
        row.put("model", run.path("model").asText());
        row.put("quantization", run.path("quantization").asText());
        row.put("modelSize", run.path("modelSize").asText());
        row.put("context", run.path("actualContext").asInt() > 0 ? run.path("actualContext").asInt()
                : run.path("settings").path("modelLoad").path("contextLength").asInt());
        row.put("promptTemplate", run.path("promptTemplate").asText("default"));
        row.put("error", run.path("error").asText(""));
        row.set("settings", run.path("settings").deepCopy());
        if (quality != null) {
            row.put("qualityAvailable", true);
            row.put("correct", quality.path("correct").asInt());
            row.put("total", quality.path("total").asInt());
        }
        double speedTotal = 0, ttftTotal = 0;
        long ramPeak = 0;
        int speedCount = 0, ttftCount = 0;
        for (JsonNode turn : run.path("turns")) {
            ramPeak = Math.max(ramPeak, turn.path("ram").path("peakLmStudioBytes").asLong());
            for (JsonNode call : turn.path("calls")) {
                if (!"chat".equals(call.path("kind").asText())) continue;
                long duration = call.path("durationMs").asLong();
                int completion = call.path("usage").path("completionTokens").asInt();
                if (duration > 0 && completion > 0) {
                    speedTotal += completion * 1000.0 / duration;
                    speedCount++;
                }
                long first = call.path("usage").path("firstTokenMs").asLong(0);
                if (first > 0) { ttftTotal += first; ttftCount++; }
            }
        }
        row.put("ramPeak", ramPeak);
        row.put("speed", speedCount == 0 ? 0 : speedTotal / speedCount);
        row.put("ttftMs", ttftCount == 0 ? 0 : ttftTotal / ttftCount);
        return row;
    }

    private static void appendQuantization(StringBuilder md, Map<String, ObjectNode> rows, JsonNode pair) {
        md.append("\n## Потеря качества при более грубом квантовании\n\n");
        ObjectNode q4 = rows.get(pair.path(0).asText()), q8 = rows.get(pair.path(1).asText());
        if (!usable(q4, q8)) { md.append("Недостаточно данных для парного сравнения.\n"); return; }
        int loss = q8.path("correct").asInt() - q4.path("correct").asInt();
        double points = 100.0 * loss / Math.max(1, q8.path("total").asInt());
        md.append("Переход **Q8_0 → Q4_K_M** для Gemma 3 4B: ").append(loss > 0 ? "минус " + loss : loss < 0 ? "плюс " + (-loss) : "без изменения")
                .append(" верных ответов (").append(decimal(points)).append(" п.п.), пик RAM ")
                .append(bytes(q8.path("ramPeak").asLong())).append(" → ").append(bytes(q4.path("ramPeak").asLong())).append(".\n");
    }

    private static void appendModelSize(StringBuilder md, Map<String, ObjectNode> rows, JsonNode pair) {
        md.append("\n## Большая модель против меньшей при нехватке памяти\n\n");
        ObjectNode small = rows.get(pair.path(0).asText()), large = rows.get(pair.path(1).asText());
        if (!usable(small, large)) { md.append("Недостаточно данных для парного сравнения.\n"); return; }
        int qualityGain = large.path("correct").asInt() - small.path("correct").asInt();
        double savedGiB = (large.path("ramPeak").asLong() - small.path("ramPeak").asLong()) / 1073741824.0;
        md.append("Меньшая Qwen 3.5 9B экономит ").append(decimal(savedGiB)).append(" ГБ относительно Qwen 3.6 35B-A3B; разница качества большей модели: ")
                .append(qualityGain > 0 ? "+" + qualityGain : Integer.toString(qualityGain)).append(" верных ответов. ");
        if (qualityGain <= 1) md.append("**При нехватке памяти выгоднее меньшая модель в том же Q4_K_M**: дополнительный расход RAM большой модели не оправдан.\n");
        else md.append("**При жёстком лимите памяти выбирайте меньшую модель**, но учитывайте потерю ").append(qualityGain)
                .append(" верных ответов; если RAM достаточно, большая модель даёт лучшее качество.\n");
    }

    private static void appendSimpleComparison(StringBuilder md, Map<String, ObjectNode> rows,
                                               JsonNode pair, String title) {
        md.append("\n## ").append(title).append("\n\n");
        ObjectNode base = rows.get(pair.path(0).asText()), changed = rows.get(pair.path(1).asText());
        if (!usable(base, changed)) { md.append("Недостаточно данных для парного сравнения.\n"); return; }
        int delta = changed.path("correct").asInt() - base.path("correct").asInt();
        double speedDelta = percent(changed.path("speed").asDouble(), base.path("speed").asDouble());
        double ttftDelta = percent(changed.path("ttftMs").asDouble(), base.path("ttftMs").asDouble());
        md.append("**").append(cell(base.path("label").asText())).append(" → ")
                .append(cell(changed.path("label").asText())).append("**: качество ")
                .append(delta > 0 ? "+" + delta : Integer.toString(delta)).append(" верных; скорость ")
                .append(signed(speedDelta)).append("% ; TTFT ").append(signed(ttftDelta)).append("%; пик RAM ")
                .append(bytes(base.path("ramPeak").asLong())).append(" → ").append(bytes(changed.path("ramPeak").asLong())).append(". ");
        if ("Prompt-шаблон".equals(title)) {
            md.append(delta > 0 ? "**Новый prompt дал прирост качества.**" : delta < 0
                    ? "**Новый prompt ухудшил качество.**" : "**По числу верных ответов prompt ничего не изменил.**");
        }
        md.append('\n');
    }

    private static void appendRecommendation(StringBuilder md, List<ObjectNode> rows) {
        md.append("\n## Рекомендуемая конфигурация\n\n");
        List<ObjectNode> candidates = rows.stream().filter(row -> row.path("qualityAvailable").asBoolean()
                && row.path("error").asText("").isBlank() && row.path("ramPeak").asLong() > 0).toList();
        if (candidates.isEmpty()) { md.append("Недостаточно успешных замеров для рекомендации.\n"); return; }
        int best = candidates.stream().mapToInt(row -> row.path("correct").asInt()).max().orElse(0);
        ObjectNode chosen = candidates.stream().filter(row -> row.path("correct").asInt() == best)
                .min(Comparator.comparingLong(row -> row.path("ramPeak").asLong())).orElseThrow();
        JsonNode load = chosen.path("settings").path("modelLoad");
        md.append("**").append(cell(chosen.path("label").asText())).append("**: модель `")
                .append(chosen.path("model").asText()).append("`, квантование ")
                .append(chosen.path("quantization").asText()).append(", контекст ")
                .append(chosen.path("context").asInt()).append(", prompt `")
                .append(chosen.path("promptTemplate").asText()).append("`, temperature ")
                .append(load.path("temperature").asDouble()).append(", max_tokens ")
                .append(load.path("maxTokens").asInt()).append(", reasoning `")
                .append(load.path("reasoningEffort").asText()).append("`.\n\n");
        md.append("Обоснование: ").append(best).append("/").append(chosen.path("total").asInt())
                .append(" верных ответов — максимум среди полностью успешных вариантов; среди вариантов с таким же качеством выбран наименьший пик RAM (")
                .append(bytes(chosen.path("ramPeak").asLong())).append("), скорость ")
                .append(decimal(chosen.path("speed").asDouble())).append(" ток./с, TTFT ")
                .append(decimal(chosen.path("ttftMs").asDouble() / 1000)).append(" с.\n");
    }

    private static boolean usable(ObjectNode a, ObjectNode b) {
        return a != null && b != null && a.path("qualityAvailable").asBoolean() && b.path("qualityAvailable").asBoolean();
    }

    private static double percent(double value, double baseline) {
        return baseline > 0 ? (value - baseline) * 100.0 / baseline : 0;
    }

    private static String signed(double value) { return (value > 0 ? "+" : "") + decimal(value); }
    private static String bytes(long value) { return value > 0 ? decimal(value / 1073741824.0) + " ГБ" : "—"; }
    private static String decimal(double value) { return String.format(Locale.ROOT, "%.1f", value); }
    private static String cell(String value) { return value == null || value.isBlank() ? "—" : value.replace("|", "\\|").replace("\n", " "); }
}
