package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

public class HybridRoutingSmokeTest {
    public static void main(String[] args) throws Exception {
        AtomicInteger localCalls = new AtomicInteger();
        AtomicInteger cloudCalls = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<String> cloudRequest = new java.util.concurrent.atomic.AtomicReference<>("");
        HttpServer local = server(localCalls, "Локальный ответ", null);
        HttpServer cloud = server(cloudCalls, "Облачный ответ", cloudRequest);
        java.nio.file.Path db = Files.createTempFile("hybrid-routing", ".db");
        try {
            LlmClient localClient = new LlmClient("", "http://127.0.0.1:" + local.getAddress().getPort(), "local");
            LlmClient cloudClient = new LlmClient("", "http://127.0.0.1:" + cloud.getAddress().getPort(), "kimi");
            MemoryStore store = new MemoryStore(db);
            store.createDialog("hybrid-test", "test", "");
            AgentV2Session session = new AgentV2Session("hybrid-test", localClient, null, store,
                    new java.util.HashMap<>(), null, null);
            var localGeneration = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
            localGeneration.put("maxTokens", 777).put("temperature", 0.2).put("topP", 0.9)
                    .put("repeatPenalty", 1.1).put("reasoningEffort", "low").put("loopDetection", true);
            session.setGenerationConfig(localGeneration);
            session.configureHybrid(true, localClient, cloudClient, true);
            Method call = AgentV2Session.class.getDeclaredMethod("callLlm", List.class,
                    AgentV2Session.Listener.class, boolean.class, String.class);
            call.setAccessible(true);
            AgentV2Session.Listener listener = (event, data) -> { };

            Object accepted = call.invoke(session, List.of(new LlmClient.Message("user", "Столица Франции?")),
                    listener, true, "chat");
            require(accepted instanceof LlmClient.ChatResult, "Local response expected");
            require(localCalls.get() == 1 && cloudCalls.get() == 0, "Simple public query must stay local");

            Object complex = call.invoke(session, List.of(new LlmClient.Message("user",
                    "Сравни публичные варианты. " + "условие ".repeat(300))), listener, true, "chat");
            require(complex instanceof LlmClient.ChatResult cloudResult && cloudResult.reply().equals("Облачный ответ"),
                    "Complex public query must use cloud fallback");
            require(cloudCalls.get() == 1, "Cloud fallback must be called once");
            require(cloudRequest.get().contains("\"temperature\":0.6"),
                    "Kimi request must use temperature 0.6: " + cloudRequest.get());
            require(cloudRequest.get().contains("\"max_tokens\":8192")
                            && !cloudRequest.get().contains("top_p")
                            && !cloudRequest.get().contains("repeat_penalty")
                            && !cloudRequest.get().contains("reasoning_effort")
                            && !cloudRequest.get().contains("loop_detection"),
                    "Kimi must not inherit local generation settings: " + cloudRequest.get());

            int localBeforeContinuation = localCalls.get();
            Object continuation = call.invoke(session, List.of(new LlmClient.Message("user", "Проверь результат")),
                    listener, false, "validation");
            require(continuation instanceof LlmClient.ChatResult continued && continued.reply().equals("Облачный ответ"),
                    "The same turn must remain on cloud after fallback");
            require(localCalls.get() == localBeforeContinuation && cloudCalls.get() == 2,
                    "Turn continuation must not restart locally");

            Object privateResult = call.invoke(session, List.of(new LlmClient.Message("user",
                    "Проанализируй конфиденциальные данные: alexander@example.com " + "детали ".repeat(300))), listener, true, "chat");
            require(privateResult instanceof LlmClient.ChatResult, "Valid local private response must remain available");
            require(cloudCalls.get() == 2, "Private data must never reach the cloud HTTP endpoint");
            require(session.memorySnapshot().path("hybrid").path("privacyBlocks").size() == 1,
                    "Blocked private data must appear in the inspector snapshot: " + session.memorySnapshot().path("hybrid"));

            Method usable = AgentV2Session.class.getDeclaredMethod("usableLocalResult", LlmClient.ChatResult.class, String.class);
            usable.setAccessible(true);
            LlmClient.ChatResult statusOnly = new LlmClient.ChatResult("Отлично! Задача выполнена успешно.",
                    10, 5, 15, "stop", 0, "", 1L);
            LlmClient.ChatResult substantive = new LlmClient.ChatResult("Двоичное число 1101 равно 13.",
                    10, 5, 15, "stop", 0, "", 1L);
            require(!(boolean) usable.invoke(null, statusOnly, "chat"), "Status-only local answer must be rejected");
            require((boolean) usable.invoke(null, substantive, "chat"), "Substantive answer must remain valid");

            Method providerOptions = AgentV2Session.class.getDeclaredMethod("providerOptions", LlmClient.class, LlmClient.ChatOptions.class);
            providerOptions.setAccessible(true);
            LlmClient.ChatOptions localOptions = new LlmClient.ChatOptions("none", "", 777, List.of(),
                    "low", 0.2, 0.9, 1.1, true, 5);
            LlmClient k31 = new LlmClient("", "http://127.0.0.1", "kimi-k3.1-pro");
            LlmClient.ChatOptions k31Options = (LlmClient.ChatOptions) providerOptions.invoke(session, k31, localOptions);
            require(k31Options.temperature() == 1.0 && k31Options.maxTokens() == 8192
                            && k31Options.topP() == null && k31Options.repeatPenalty() == null,
                    "kimi-k3.1-pro requires independent settings and temperature 1.0");
            System.out.println("HybridRoutingSmokeTest OK");
        } finally {
            local.stop(0);
            cloud.stop(0);
            Files.deleteIfExists(db);
        }
    }

    private static HttpServer server(AtomicInteger calls, String answer,
                                     java.util.concurrent.atomic.AtomicReference<String> capturedRequest) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            String requestBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            if (capturedRequest != null) capturedRequest.set(requestBody);
            String json = "{\"choices\":[{\"delta\":{\"content\":\"" + answer + "\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}";
            byte[] body = ("data: " + json + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
