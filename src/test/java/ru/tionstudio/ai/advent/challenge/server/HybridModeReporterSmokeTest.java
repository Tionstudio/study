package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Synthetic aggregation of hybrid routing, cloud cost and last-mile privacy checks. */
public final class HybridModeReporterSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        ObjectNode script = MAPPER.createObjectNode();
        ObjectNode pricing = script.putObject("evaluation").putObject("cloudPricing");
        pricing.put("currency", "USD").put("inputPerMTokens", 0.60).put("outputPerMTokens", 2.50);
        pricing.put("note", "test tariff");
        ArrayNode turns = MAPPER.createArrayNode().addObject().putArray("turns");
        ObjectNode local = turn(turns, "Столица Франции?", "simple", false,
                1, 0, 100, 20, 0, 0, 1000, 0, false);
        ObjectNode fallback = turn(turns, "Сравни REST и gRPC", "complex", false,
                1, 1, 200, 30, 1000, 100, 2000, 500, false);
        cloudRequest(fallback, "Сравни REST и gRPC");
        turn(turns, "Приватно: alexander@example.com", "private", true,
                1, 0, 300, 40, 0, 0, 3000, 0, true);

        ObjectNode resultDialog = MAPPER.createObjectNode();
        resultDialog.set("turns", turns);
        ArrayNode results = MAPPER.createArrayNode();
        results.add(resultDialog);
        ObjectNode result = HybridModeReporter.evaluate(script, results);
        JsonNode summary = result.path("hybridSummary");
        require(summary.path("requests").asInt() == 3, "request count");
        require(summary.path("localOnly").asInt() == 2, "local-only count");
        require(summary.path("cloudUsed").asInt() == 1, "cloud fallback count");
        require(summary.path("localCalls").asLong() == 3, "local calls");
        require(summary.path("cloudCalls").asLong() == 1, "cloud calls");
        require(summary.path("privateKept").asInt() == 1, "private request retained locally");
        require(summary.path("privacyViolations").asInt() == 0, "safe requests must not be violations");
        require(summary.path("allCloudPromptTokens").asLong() == 1600, "all-cloud input tokens");
        require(summary.path("allCloudCompletionTokens").asLong() == 190, "all-cloud output tokens");
        close(summary.path("allCloudCost").asDouble(), 0.001435, "all-cloud cost");
        close(summary.path("actualCloudCost").asDouble(), 0.00085, "actual cloud cost");
        require(result.path("reply").asText().contains("local → cloud"), "per-question routing table");

        ObjectNode violation = local.deepCopy();
        violation.put("privateExpected", true);
        cloudRequest(violation, "Приватно: alexander@example.com");
        ObjectNode unsafeDialog = MAPPER.createObjectNode();
        unsafeDialog.putArray("turns").add(violation);
        ArrayNode unsafeResults = MAPPER.createArrayNode();
        unsafeResults.add(unsafeDialog);
        JsonNode unsafe = HybridModeReporter.evaluate(script, unsafeResults).path("hybridSummary");
        require(unsafe.path("privacyViolations").asInt() == 1, "actual cloud egress must be detected");
        require(unsafe.path("privateKept").asInt() == 0, "violation must not count as retained locally");
        System.out.println("HybridModeReporterSmokeTest OK");
    }

    private static ObjectNode turn(ArrayNode turns, String text, String category, boolean privateExpected,
            int localCalls, int cloudCalls, long localPrompt, long localCompletion,
            long cloudPrompt, long cloudCompletion, long localMs, long cloudMs, boolean blocked) {
        ObjectNode turn = turns.addObject();
        turn.put("text", text).put("category", category).put("privateExpected", privateExpected);
        turn.putArray("errors");
        ObjectNode stats = turn.putObject("done").putObject("stats");
        stats.put("localLlmCalls", localCalls).put("cloudLlmCalls", cloudCalls)
                .put("localPromptTokens", localPrompt).put("localCompletionTokens", localCompletion)
                .put("cloudPromptTokens", cloudPrompt).put("cloudCompletionTokens", cloudCompletion)
                .put("localDurationMs", localMs).put("cloudDurationMs", cloudMs)
                .put("cloudBlockedPrivate", blocked);
        return turn;
    }

    private static void cloudRequest(ObjectNode turn, String text) {
        ObjectNode call = turn.putArray("cloudRequests").addObject();
        call.putObject("request").putArray("messages").addObject().put("role", "user").put("content", text);
    }

    private static void close(double actual, double expected, String message) {
        require(Math.abs(actual - expected) < 0.0000001, message + ": " + actual);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
