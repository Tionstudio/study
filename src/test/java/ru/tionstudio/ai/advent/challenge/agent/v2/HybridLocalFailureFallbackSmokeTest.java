package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.sun.net.httpserver.HttpServer;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;

import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** A failed local request must reach the guarded cloud fallback. */
public final class HybridLocalFailureFallbackSmokeTest {
    public static void main(String[] args) throws Exception {
        AtomicInteger localCalls = new AtomicInteger();
        AtomicInteger cloudCalls = new AtomicInteger();
        HttpServer local = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        local.createContext("/chat/completions", exchange -> {
            localCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(400, -1);
            exchange.close();
        });
        HttpServer cloud = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cloud.createContext("/chat/completions", exchange -> {
            cloudCalls.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            String json = "{\"choices\":[{\"delta\":{\"content\":\"Облачный ответ\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3,\"total_tokens\":8}}";
            byte[] body = ("data: " + json + "\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        local.start();
        cloud.start();
        java.nio.file.Path db = Files.createTempFile("hybrid-local-failure", ".db");
        try {
            LlmClient localClient = new LlmClient("", "http://127.0.0.1:" + local.getAddress().getPort(), "gemma8");
            LlmClient cloudClient = new LlmClient("", "http://127.0.0.1:" + cloud.getAddress().getPort(), "kimi");
            MemoryStore store = new MemoryStore(db);
            store.createDialog("hybrid-local-failure", "test", "");
            AgentV2Session session = new AgentV2Session("hybrid-local-failure", localClient, null, store,
                    new HashMap<>(), null, null);
            session.configureHybrid(true, localClient, cloudClient, true);
            Method call = AgentV2Session.class.getDeclaredMethod("callLlm", List.class,
                    AgentV2Session.Listener.class, boolean.class, String.class);
            call.setAccessible(true);
            Object result = call.invoke(session, List.of(new LlmClient.Message("user", "Столица Франции?")),
                    (AgentV2Session.Listener) (event, data) -> { }, false, "planning");
            require(result instanceof LlmClient.ChatResult chat && chat.reply().equals("Облачный ответ"),
                    "Cloud answer expected after local failure");
            require(localCalls.get() == 1 && cloudCalls.get() == 1, "Both providers must be called once");
            System.out.println("HybridLocalFailureFallbackSmokeTest OK");
        } finally {
            local.stop(0);
            cloud.stop(0);
            Files.deleteIfExists(db);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
