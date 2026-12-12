package ru.tionstudio.ai.advent.challenge.server;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicReference;

/** Concurrent operation polling must not serialize a node during mutation. */
public class LmStudioControllerConcurrencySmokeTest {
    public static void main(String[] args) throws Exception {
        ObjectNode operation = new ObjectMapper().createObjectNode();
        operation.put("operationId", "operation-test").put("status", "queued");
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread writer = Thread.startVirtualThread(() -> {
            try {
                for (int i = 0; i < 3000; i++) {
                    synchronized (operation) {
                        operation.put("status", "loading");
                        operation.put("progress", i);
                        operation.remove("progress");
                    }
                }
            } catch (Throwable e) { failure.set(e); }
        });
        for (int i = 0; i < 3000; i++) {
            String json = new String(LmStudioController.responseBytes(operation));
            if (!json.contains("operation-test")) throw new AssertionError("Snapshot lost fields");
        }
        writer.join(5000);
        assertValue(!writer.isAlive(), "writer finished");
        assertValue(failure.get() == null, "no concurrent modification");
        System.out.println("LmStudioControllerConcurrencySmokeTest: OK");
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
