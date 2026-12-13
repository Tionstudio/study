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
        HttpServer local = server(localCalls, "Локальный ответ");
        HttpServer cloud = server(cloudCalls, "Облачный ответ");
        java.nio.file.Path db = Files.createTempFile("hybrid-routing", ".db");
        try {
            LlmClient localClient = new LlmClient("", "http://127.0.0.1:" + local.getAddress().getPort(), "local");
            LlmClient cloudClient = new LlmClient("", "http://127.0.0.1:" + cloud.getAddress().getPort(), "cloud");
            MemoryStore store = new MemoryStore(db);
            store.createDialog("hybrid-test", "test", "");
            AgentV2Session session = new AgentV2Session("hybrid-test", localClient, null, store,
                    new java.util.HashMap<>(), null, null);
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

            Object privateResult = call.invoke(session, List.of(new LlmClient.Message("user",
                    "Проанализируй конфиденциальные данные: alexander@example.com " + "детали ".repeat(300))), listener, true, "chat");
            require(privateResult instanceof LlmClient.ChatResult, "Valid local private response must remain available");
            require(cloudCalls.get() == 1, "Private data must never reach the cloud HTTP endpoint");
            require(session.memorySnapshot().path("hybrid").path("privacyBlocks").size() == 1,
                    "Blocked private data must appear in the inspector snapshot: " + session.memorySnapshot().path("hybrid"));
            System.out.println("HybridRoutingSmokeTest OK");
        } finally {
            local.stop(0);
            cloud.stop(0);
            Files.deleteIfExists(db);
        }
    }

    private static HttpServer server(AtomicInteger calls, String answer) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            calls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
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
