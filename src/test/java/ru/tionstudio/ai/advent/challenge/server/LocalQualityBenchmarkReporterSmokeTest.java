package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

public class LocalQualityBenchmarkReporterSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        ObjectNode benchmark = MAPPER.createObjectNode();
        ObjectNode comparisons = benchmark.putObject("comparisons");
        comparisons.putArray("quantization").add("gemma4-q4-base").add("gemma4-q8");
        comparisons.putArray("modelSize").add("qwen9-q4-base").add("qwen36-q4-base");
        comparisons.putArray("context").add("qwen9-q4-base").add("qwen9-q4-ctx16k");
        comparisons.putArray("prompt").add("qwen9-q4-base").add("qwen9-q4-structured");
        ObjectNode quality = MAPPER.createObjectNode();
        quality.put("reply", "Подробности");
        ArrayNode evaluated = quality.putObject("evaluation").putArray("dialogs");
        add(benchmark.putArray("runs"), evaluated, "gemma4-q4-base", "gemma", "4B", "Q4_K_M", "default", 8192, 7, 4, 20, 500);
        add(benchmark.withArray("runs"), evaluated, "gemma4-q8", "gemma8", "4B", "Q8_0", "default", 8192, 8, 5, 18, 600);
        add(benchmark.withArray("runs"), evaluated, "qwen9-q4-base", "qwen35", "9B", "Q4_K_M", "default", 8192, 8, 7, 24, 300);
        add(benchmark.withArray("runs"), evaluated, "qwen9-q4-ctx16k", "qwen35", "9B", "Q4_K_M", "default", 16384, 8, 8, 22, 400);
        add(benchmark.withArray("runs"), evaluated, "qwen9-q4-structured", "qwen35", "9B", "Q4_K_M", "structured", 8192, 9, 7, 25, 250);
        add(benchmark.withArray("runs"), evaluated, "qwen36-q4-base", "qwen36", "35B-A3B", "Q4_K_M", "default", 8192, 9, 21, 12, 800);
        String report = LocalQualityBenchmarkReporter.render(benchmark, quality);
        check(report.contains("qwen9-q4-structured") && report.contains("9/10"), "quality is joined by dialog id");
        check(report.contains("минус 1 верных"), "quantization quality loss");
        check(report.contains("TTFT") && report.contains("0,3") == false, "locale uses decimal dot");
        check(report.contains("Новый prompt дал прирост качества"), "prompt gain");
        check(report.contains("Рекомендуемая конфигурация") && report.contains("qwen35"), "concrete recommendation");
        check(report.contains("контекст 8192") && report.contains("max_tokens 1024"), "concrete load settings");
        System.out.println("LocalQualityBenchmarkReporterSmokeTest: OK");
    }

    private static void add(ArrayNode runs, ArrayNode evaluated, String id, String model, String size,
                            String quantization, String prompt, int context, int correct, long ramGiB,
                            double speed, long firstTokenMs) {
        ObjectNode run = runs.addObject();
        run.put("id", id).put("label", id).put("sessionId", id).put("model", model)
                .put("modelSize", size).put("quantization", quantization).put("promptTemplate", prompt)
                .put("actualContext", context);
        ObjectNode load = run.putObject("settings").putObject("modelLoad");
        load.put("contextLength", context).put("temperature", 0.1).put("maxTokens", 1024).put("reasoningEffort", "none");
        ObjectNode call = run.putArray("turns").addObject().putArray("calls").addObject();
        call.put("kind", "chat").put("durationMs", (long) (1000 * 100 / speed));
        call.putObject("usage").put("completionTokens", 100).put("firstTokenMs", firstTokenMs);
        ((ObjectNode) run.withArray("turns").get(0)).putObject("ram").put("peakLmStudioBytes", ramGiB * 1073741824L);
        ObjectNode dialog = evaluated.addObject();
        dialog.put("dialogId", id).put("correct", correct).put("total", 10);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
