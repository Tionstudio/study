package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Synthetic benchmark aggregation: success, slowdown, empty answer and missing RAM. */
public final class LocalBenchmarkReporterSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        ObjectNode benchmark = MAPPER.createObjectNode();
        benchmark.put("slowdownThresholdPercent", 30);
        ArrayNode runs = benchmark.putArray("runs");
        ObjectNode first = run(runs, "qwen35", 4096);
        ObjectNode load = first.putArray("loads").addObject();
        load.put("action", "load").put("alreadyLoaded", false).put("durationMs", 5000).put("status", "loaded");
        turn(first, "Короткий", 100, 100, 5000, "100", true);
        turn(first, "Длинный prompt", 1000, 100, 10000, "ok", true);
        ObjectNode second = run(runs, "qwen36", 8192);
        turn(second, "Короткий", 100, 100, 20000, "", false);
        ObjectNode skipped = run(runs, "qwen36", 16384);
        skipped.put("error", "Пропущено после ошибки предыдущего уровня контекста");

        String report = LocalBenchmarkReporter.render(benchmark);
        require(report.contains("20,0") || report.contains("20.0"), "generation speed missing");
        require(report.contains("5000") || report.contains("5.0"), "cold load duration missing");
        require(report.contains("Пустой ответ"), "empty answer must be an error");
        require(report.contains("первый неуспешный уровень — 8192"), "first failing context missing");
        require(report.contains("нет данных"), "missing RAM must remain explicit");
        require(report.contains("максимальный успешно проверенный контекст — 4096"), "successful boundary missing");
        System.out.println("LocalBenchmarkReporterSmokeTest OK");
    }

    private static ObjectNode run(ArrayNode runs, String model, int context) {
        ObjectNode run = runs.addObject();
        run.put("model", model).put("requestedContext", context).put("actualContext", context);
        return run;
    }

    private static void turn(ObjectNode run, String label, int prompt, int completion, long duration,
                             String response, boolean ram) {
        ObjectNode turn = run.putArray("turns").addObject();
        turn.put("label", label);
        ObjectNode call = turn.putArray("calls").addObject();
        call.put("kind", "chat").put("durationMs", duration).put("response", response);
        call.putObject("usage").put("promptTokens", prompt).put("completionTokens", completion);
        ObjectNode memory = turn.putObject("ram");
        memory.put("available", ram);
        if (ram) {
            memory.put("beforeLmStudioBytes", 1024L * 1024 * 1024);
            memory.put("peakLmStudioBytes", 2L * 1024 * 1024 * 1024);
            memory.put("afterLmStudioBytes", 1024L * 1024 * 1024);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
