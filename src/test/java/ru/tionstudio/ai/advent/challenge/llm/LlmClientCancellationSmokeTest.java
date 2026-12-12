package ru.tionstudio.ai.advent.challenge.llm;

import com.sun.net.httpserver.HttpServer;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Ensures cancellation wakes a request waiting for headers and causes no retry. */
public class LlmClientCancellationSmokeTest {
    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicInteger requests = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            requests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            try {
                Thread.sleep(15_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        AtomicBoolean cancelled = new AtomicBoolean();
        AtomicReference<AutoCloseable> connection = new AtomicReference<>();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        LlmClient client = new LlmClient("test", "http://127.0.0.1:"
                + server.getAddress().getPort() + "/v1", "blocking-model");
        Thread caller = Thread.startVirtualThread(() -> {
            try {
                client.chatStream(List.of(new LlmClient.Message("user", "test")),
                        LlmClient.ChatOptions.defaults(), token -> { }, reasoning -> { },
                        connection::set, cancelled::get);
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        try {
            long waitStarted = System.nanoTime();
            while ((requests.get() == 0 || connection.get() == null)
                    && (System.nanoTime() - waitStarted) < 3_000_000_000L) {
                Thread.sleep(10);
            }
            assertValue(requests.get() == 1 && connection.get() != null, "request is waiting for headers");
            cancelled.set(true);
            connection.get().close();
            caller.join(5000);
            assertValue(!caller.isAlive(), "cancellation interrupted the blocked request");
            assertValue(failure.get() instanceof java.io.IOException
                    || failure.get() instanceof InterruptedException, "cancellation ended with interruption");
            Thread.sleep(1500);
            assertValue(requests.get() == 1, "cancellation did not trigger retry");
            System.out.println("LlmClientCancellationSmokeTest: OK");
        } finally {
            server.stop(0);
        }
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
