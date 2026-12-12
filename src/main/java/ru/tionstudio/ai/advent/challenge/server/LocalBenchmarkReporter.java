package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Deterministic hardware report: no LLM judging and no inferred limits. */
public final class LocalBenchmarkReporter {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private LocalBenchmarkReporter() { }

    public static ObjectNode evaluate(JsonNode benchmark) {
        ObjectNode response = MAPPER.createObjectNode();
        response.put("model", "deterministic");
        response.put("reply", render(benchmark));
        response.set("usage", MAPPER.createObjectNode());
        response.set("benchmark", benchmark == null ? MAPPER.createObjectNode() : benchmark.deepCopy());
        return response;
    }

    static String render(JsonNode benchmark) {
        StringBuilder md = new StringBuilder("## Замеры генерации\n\n");
        md.append("Скорость — completion tokens / полное время основного LLM-запроса. RAM — суммарный working set процессов LM Studio на сервере, не память отдельной модели.\n\n");
        md.append("| Модель | Контекст запрош. / факт. | Запрос | Вход / выход, ток. | Время, с | Ток./с | RAM LM Studio до / пик / после | Статус |\n");
        md.append("|---|---:|---|---:|---:|---:|---:|---|\n");
        List<JsonNode> measurements = new ArrayList<>();
        for (JsonNode run : benchmark.path("runs")) {
            for (JsonNode turn : run.path("turns")) {
                JsonNode call = firstChatCall(turn);
                ObjectNode flat = MAPPER.createObjectNode();
                flat.set("run", run.deepCopy()); flat.set("turn", turn.deepCopy());
                if (call != null) flat.set("call", call.deepCopy());
                measurements.add(flat);
                long duration = call == null ? 0 : call.path("durationMs").asLong();
                int completion = call == null ? 0 : call.path("usage").path("completionTokens").asInt();
                double speed = duration > 0 && completion > 0 ? completion * 1000.0 / duration : 0;
                String error = turn.path("error").asText("");
                if (error.isBlank() && call == null) error = "Нет основного LLM-замера";
                if (error.isBlank() && call != null && call.path("response").asText("").isBlank()) error = "Пустой ответ";
                md.append('|').append(cell(run.path("model").asText()))
                        .append('|').append(run.path("requestedContext").asInt()).append(" / ")
                        .append(run.path("actualContext").asInt() > 0 ? run.path("actualContext").asText() : "—")
                        .append('|').append(cell(turn.path("label").asText("Запрос")))
                        .append('|').append(number(call, "promptTokens")).append(" / ").append(number(call, "completionTokens"))
                        .append('|').append(duration > 0 ? decimal(duration / 1000.0) : "—")
                        .append('|').append(speed > 0 ? decimal(speed) : "—")
                        .append('|').append(ram(turn.path("ram")))
                        .append('|').append(cell(error.isBlank() ? "OK" : error)).append("|\n");
            }
            if (run.path("turns").isEmpty()) {
                md.append('|').append(cell(run.path("model").asText())).append('|')
                        .append(run.path("requestedContext").asInt()).append(" / —|—|—|—|—|—|")
                        .append(cell(run.path("error").asText("Уровень не выполнен"))).append("|\n");
            }
        }
        if (measurements.isEmpty() && benchmark.path("runs").isEmpty()) md.append("|—|—|—|—|—|—|—|Нет данных|\n");

        md.append("\n## Загрузка моделей\n\n| Модель | Контекст | Операция | Холодная загрузка | Время, с | Статус |\n|---|---:|---|---|---:|---|\n");
        int loads = 0;
        for (JsonNode run : benchmark.path("runs")) {
            for (JsonNode load : run.path("loads")) {
                loads++;
                String operation = load.path("action").asText("load");
                md.append('|').append(cell(run.path("model").asText())).append('|')
                        .append(run.path("requestedContext").asInt()).append('|').append(cell(operation))
                        .append('|').append("load".equals(operation) ? (load.path("alreadyLoaded").asBoolean() ? "нет, уже загружена" : "да") : "—")
                        .append('|').append(load.path("durationMs").asLong() > 0 ? decimal(load.path("durationMs").asLong() / 1000.0) : "—")
                        .append('|').append(cell(load.path("error").asText(load.path("status").asText("не выполнена")))).append("|\n");
            }
        }
        if (loads == 0) md.append("|—|—|—|—|—|Нет данных|\n");

        md.append("\n## Короткий и длинный prompt\n\n");
        Map<String, Map<String, JsonNode>> byModel = new LinkedHashMap<>();
        for (JsonNode item : measurements) {
            if (item.path("call").isMissingNode()) continue;
            byModel.computeIfAbsent(item.path("run").path("model").asText(), ignored -> new LinkedHashMap<>())
                    .put(item.path("turn").path("label").asText(""), item);
        }
        if (byModel.isEmpty()) md.append("Недостаточно данных для сравнения.\n");
        for (Map.Entry<String, Map<String, JsonNode>> model : byModel.entrySet()) {
            JsonNode shortItem = model.getValue().get("Короткий");
            JsonNode longItem = model.getValue().get("Длинный prompt");
            if (shortItem == null || longItem == null) {
                md.append("- **").append(model.getKey()).append("**: недостаточно данных.\n");
                continue;
            }
            int shortPrompt = shortItem.path("call").path("usage").path("promptTokens").asInt();
            int longPrompt = longItem.path("call").path("usage").path("promptTokens").asInt();
            long shortMs = shortItem.path("call").path("durationMs").asLong();
            long longMs = longItem.path("call").path("durationMs").asLong();
            md.append("- **").append(model.getKey()).append("**: вход ").append(shortPrompt).append(" → ")
                    .append(longPrompt).append(" ток.; время ").append(decimal(shortMs / 1000.0)).append(" → ")
                    .append(decimal(longMs / 1000.0)).append(" с.");
            if (shortMs > 0 && longMs > 0) md.append(" Изменение времени: ").append(decimal((longMs - shortMs) * 100.0 / shortMs)).append("%.");
            md.append('\n');
        }

        md.append("\n## Наблюдаемые границы\n\n");
        Map<String, List<JsonNode>> runsByModel = new LinkedHashMap<>();
        for (JsonNode run : benchmark.path("runs")) runsByModel.computeIfAbsent(run.path("model").asText(), ignored -> new ArrayList<>()).add(run);
        if (runsByModel.isEmpty()) md.append("Замеры не выполнены; границы определить нельзя.\n");
        double slowdownThreshold = benchmark.path("slowdownThresholdPercent").asDouble(30);
        for (Map.Entry<String, List<JsonNode>> entry : runsByModel.entrySet()) {
            JsonNode failure = null;
            JsonNode maxSuccess = null;
            for (JsonNode run : entry.getValue()) {
                boolean failed = !run.path("error").asText("").isBlank();
                for (JsonNode turn : run.path("turns")) {
                    JsonNode call = firstChatCall(turn);
                    if (!turn.path("error").asText("").isBlank() || call == null
                            || call.path("response").asText("").isBlank()) failed = true;
                }
                if (failed && failure == null) failure = run;
                if (!failed && !run.path("turns").isEmpty()
                        && (maxSuccess == null || run.path("requestedContext").asInt() > maxSuccess.path("requestedContext").asInt())) maxSuccess = run;
            }
            Map<String, Double> baselineSpeed = new LinkedHashMap<>();
            JsonNode slowed = null;
            String slowedLabel = "";
            double worstDrop = 0;
            for (JsonNode run : entry.getValue()) {
                for (JsonNode turn : run.path("turns")) {
                    JsonNode call = firstChatCall(turn);
                    double speed = speed(call);
                    if (speed <= 0) continue;
                    String label = turn.path("label").asText("Запрос");
                    Double baseline = baselineSpeed.putIfAbsent(label, speed);
                    if (baseline == null) baseline = speed;
                    double drop = (baseline - speed) * 100.0 / baseline;
                    if (drop > worstDrop) { worstDrop = drop; slowed = run; slowedLabel = label; }
                }
            }
            md.append("- **").append(entry.getKey()).append("**: ");
            if (maxSuccess != null) md.append("максимальный успешно проверенный контекст — ").append(maxSuccess.path("requestedContext").asInt()).append("; ");
            else md.append("успешно проверенных уровней контекста нет; ");
            if (failure != null) md.append("первый неуспешный уровень — ").append(failure.path("requestedContext").asInt())
                    .append(". Это фактическая граница данного запуска, а не доказанный максимум железа");
            else md.append("ошибок на проверенных уровнях нет; предел выше последнего уровня не исследован");
            if (slowed != null && worstDrop >= slowdownThreshold) md.append("; заметная деградация — минус ").append(decimal(worstDrop))
                    .append("% на «").append(slowedLabel).append("» при контексте ").append(slowed.path("requestedContext").asInt())
                    .append(" относительно первого измеренного контекста");
            else if (!baselineSpeed.isEmpty()) md.append("; падения скорости на порог ").append(decimal(slowdownThreshold)).append("% не зафиксировано");
            md.append(".\n");
        }
        md.append("\nЗамедление считается заметным при падении скорости более чем на ").append(decimal(slowdownThreshold))
                .append("% относительно того же запроса на первом измеренном контексте той же модели. Для непроверенных контекстов и моделей вывод не делается. ")
                .append("Первый и повторный запуск различаются по `alreadyLoaded`: уже загруженная модель не считается холодным стартом.\n");
        return md.toString();
    }

    private static JsonNode firstChatCall(JsonNode turn) {
        for (JsonNode call : turn.path("calls")) if ("chat".equals(call.path("kind").asText())) return call;
        return null;
    }

    private static String number(JsonNode call, String field) {
        if (call == null || !call.path("usage").hasNonNull(field)) return "—";
        return call.path("usage").path(field).asText();
    }

    private static double speed(JsonNode call) {
        if (call == null || call.path("durationMs").asLong() <= 0) return 0;
        int completion = call.path("usage").path("completionTokens").asInt();
        return completion > 0 ? completion * 1000.0 / call.path("durationMs").asLong() : 0;
    }

    private static String ram(JsonNode ram) {
        if (!ram.path("available").asBoolean()) return "нет данных";
        return bytes(ram.path("beforeLmStudioBytes").asLong()) + " / " + bytes(ram.path("peakLmStudioBytes").asLong())
                + " / " + bytes(ram.path("afterLmStudioBytes").asLong());
    }

    private static String bytes(long value) {
        return value > 0 ? decimal(value / 1024.0 / 1024.0 / 1024.0) + " ГБ" : "—";
    }

    private static String decimal(double value) { return String.format(Locale.ROOT, "%.1f", value); }
    private static String cell(String value) { return value == null || value.isBlank() ? "—" : value.replace("|", "\\|").replace("\n", " "); }
}
