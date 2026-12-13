package ru.tionstudio.ai.advent.challenge.llm;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Local protocol checks; no real LLM or external network is used. */
public class LlmClientReliabilitySmokeTest {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger emptyStreamRequests = new AtomicInteger();
        AtomicInteger retryRequests = new AtomicInteger();
        AtomicInteger loopRequests = new AtomicInteger();
        AtomicReference<String> optionsPayload = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (body.contains("empty-model")) handleEmptyFallback(exchange, body, emptyStreamRequests.incrementAndGet());
            else if (body.contains("loop-model")) handleLoop(exchange, loopRequests.incrementAndGet());
            else if (body.contains("options-model")) {
                optionsPayload.set(body);
                send(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},"
                        + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", "text/event-stream");
            } else handleRetry(exchange, retryRequests.incrementAndGet());
        });
        server.start();
        try {
            LlmClient fallbackClient = new LlmClient("test", "http://127.0.0.1:"
                    + server.getAddress().getPort() + "/v1", "empty-model");
            LlmClient.ChatResult fallback = fallbackClient.chatOnce(
                    List.of(new LlmClient.Message("user", "test")), LlmClient.ChatOptions.defaults());
            assertValue("fallback-ok".equals(fallback.reply()), "non-streaming fallback");
            assertValue(emptyStreamRequests.get() == 2, "stream + one non-streaming request");

            LlmClient retryClient = new LlmClient("test", "http://127.0.0.1:"
                    + server.getAddress().getPort() + "/v1", "retry-model");
            LlmClient.ChatResult retried = retryClient.chatOnce(
                    List.of(new LlmClient.Message("user", "test")), LlmClient.ChatOptions.defaults());
            assertValue("retry-ok".equals(retried.reply()), "transport retry");
            assertValue(retried.firstTokenMs() != null && retried.firstTokenMs() >= 0, "time to first token");
            assertValue(retryRequests.get() == 2, "one retry after connection failure");

            LlmClient loopClient = new LlmClient("test", "http://127.0.0.1:"
                    + server.getAddress().getPort() + "/v1", "loop-model");
            LlmClient.ChatOptions loopOptions = new LlmClient.ChatOptions(
                    "none", "", 128, List.of(), "none", 0.2, 0.9, 1.1, true, 3);
            boolean loopDetected = false;
            try {
                loopClient.chatOnce(List.of(new LlmClient.Message("user", "test")), loopOptions);
            } catch (LlmClient.LoopDetectedException expected) {
                loopDetected = true;
            }
            assertValue(loopDetected, "loop exception");
            assertValue(loopRequests.get() == 1, "loop has no transport retry or fallback");

            LlmClient optionsClient = new LlmClient("test", "http://127.0.0.1:"
                    + server.getAddress().getPort() + "/v1", "options-model");
            optionsClient.chatOnce(List.of(new LlmClient.Message("user", "test")), loopOptions);
            String payload = optionsPayload.get();
            assertValue(payload != null && payload.contains("\"top_p\":0.9"), "top_p payload");
            assertValue(payload.contains("\"repeat_penalty\":1.1"), "repeat_penalty payload");
            assertValue(payload.contains("\"max_tokens\":128"), "max_tokens payload");
            System.out.println("LlmClientReliabilitySmokeTest: OK");
        } finally {
            server.stop(0);
        }
    }

    private static void handleEmptyFallback(HttpExchange exchange, String body, int attempt) throws IOException {
        if (body.contains("\"stream\":true")) {
            send(exchange, "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                    + "data: [DONE]\n\n", "text/event-stream");
        } else {
            send(exchange, "{\"choices\":[{\"message\":{\"content\":\"fallback-ok\"},"
                    + "\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,"
                    + "\"completion_tokens\":1,\"total_tokens\":6}}", "application/json");
        }
    }

    private static void handleLoop(HttpExchange exchange, int attempt) throws IOException {
        StringBuilder events = new StringBuilder();
        for (int i = 0; i < 5; i++) {
            events.append("data: {\"choices\":[{\"delta\":{\"content\":")
                    .append("\"Wait, I'll do list_files and read_file for AgentProtocol.java.\\n\"")
                    .append("}}]}\n\n");
        }
        events.append("data: [DONE]\n\n");
        send(exchange, events.toString(), "text/event-stream");
    }

    private static void handleRetry(HttpExchange exchange, int attempt) throws IOException {
        exchange.getRequestBody().readAllBytes();
        if (attempt == 1) {
            exchange.close();
            return;
        }
        send(exchange, "data: {\"choices\":[{\"delta\":{\"content\":\"retry-ok\"},"
                + "\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n", "text/event-stream");
    }

    private static void send(HttpExchange exchange, String body, String contentType) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
