package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** A looping planner must degrade to one deterministic step, not abort the turn. */
public final class PlanningLoopFallbackSmokeTest {
    public static void main(String[] args) throws Exception {
        AtomicInteger planningCalls = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean();
        AtomicBoolean fallbackNoted = new AtomicBoolean();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ObjectMapper mapper = new ObjectMapper();
        java.nio.file.Path db = Files.createTempFile("planning-loop-fallback", ".db");
        server.createContext("/chat/completions", exchange -> {
            String request = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            boolean planning = request.contains("Составь краткий план");
            if (planning) planningCalls.incrementAndGet();
            String answer = planning ? "\"requiresUserInput\": false,\n".repeat(5) : "Готовый ответ";
            var json = mapper.createObjectNode();
            var choice = json.putArray("choices").addObject();
            choice.putObject("delta").put("content", answer);
            choice.put("finish_reason", "stop");
            json.putObject("usage").put("prompt_tokens", 10).put("completion_tokens", 5).put("total_tokens", 15);
            byte[] body = ("data: " + json + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            LlmClient client = new LlmClient("", "http://127.0.0.1:" + server.getAddress().getPort(), "gemma8");
            MemoryStore store = new MemoryStore(db);
            store.createDialog("planning-loop", "test", "");
            AgentV2Session session = new AgentV2Session("planning-loop", client, null, store,
                    new HashMap<>(), null, null);
            var generation = mapper.createObjectNode();
            generation.put("maxTokens", 256).put("temperature", 0.2).put("topP", 0.9)
                    .put("repeatPenalty", 1.1).put("loopDetection", true).put("loopRepeatThreshold", 5);
            session.setGenerationConfig(generation);
            session.runTurn("Столица Франции?", (event, data) -> {
                if ("done".equals(event)) done.set(true);
                if ("note".equals(event) && data.path("text").asText().contains("Использую один шаг")) {
                    fallbackNoted.set(true);
                }
            });
            require(planningCalls.get() == 2, "planner and one recovery attempt expected: " + planningCalls.get());
            require(fallbackNoted.get(), "deterministic planning fallback must be reported");
            require(done.get(), "turn must finish after planner loop");
            require("done".equals(store.taskState("planning-loop").path("stage").asText()), "task must complete");
            System.out.println("PlanningLoopFallbackSmokeTest OK");
        } finally {
            server.stop(0);
            Files.deleteIfExists(db);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
