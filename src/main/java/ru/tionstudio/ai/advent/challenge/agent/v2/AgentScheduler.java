package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.concurrent.*;
import java.util.logging.Level;
import java.util.logging.Logger;

/** Two-second database polling plus independent virtual-thread task execution. */
public final class AgentScheduler implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(AgentScheduler.class.getName());
    private final ScheduleStore store;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "agent-scheduler-poller"); thread.setDaemon(true); return thread;
    });
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final Runner runner;

    public interface Runner { Result run(ObjectNode task, ObjectNode run) throws Exception; }
    public record Result(String status, String response, String error, ArrayNode events,
                         int toolCalls, int mcpCalls) {
        public static Result success(String response, ArrayNode events, int tools, int mcp) {
            return new Result("success", response, "", events, tools, mcp);
        }
    }

    public AgentScheduler(ScheduleStore store, Runner runner) {
        this.store = store; this.runner = runner;
        store.recover();
    }

    public void start() {
        poller.scheduleWithFixedDelay(this::pollSafely, 0, 2, TimeUnit.SECONDS);
        LOG.info("Agent scheduler started: database polling every 2 seconds");
    }

    private void pollSafely() {
        try {
            for (JsonNode task : store.due()) {
                try { startAsync(task.path("id").asText(), "schedule"); }
                catch (IllegalStateException e) { LOG.fine(e.getMessage()); }
            }
        } catch (Exception e) { LOG.log(Level.WARNING, "Scheduler polling failed", e); }
    }

    public ObjectNode startAsync(String taskId, String trigger) {
        ObjectNode run = store.start(taskId, trigger);
        executor.submit(() -> execute(taskId, run.path("id").asText()));
        return run;
    }

    public ObjectNode startAndWait(String taskId, String trigger) throws Exception {
        ObjectNode run = store.start(taskId, trigger);
        Future<ObjectNode> future = executor.submit(() -> execute(taskId, run.path("id").asText()));
        return future.get();
    }

    private ObjectNode execute(String taskId, String runId) {
        long started = System.nanoTime();
        String status = "error", response = "", error = "";
        ArrayNode events = null;
        int tools = 0, mcp = 0;
        try {
            Result result = runner.run(store.get(taskId), store.run(runId));
            status = result.status(); response = result.response(); error = result.error();
            events = result.events(); tools = result.toolCalls(); mcp = result.mcpCalls();
        } catch (Exception e) {
            error = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            LOG.log(Level.WARNING, "Scheduled task failed: " + taskId, e);
        }
        long duration = (System.nanoTime() - started) / 1_000_000;
        store.finish(runId, status, response, error, events, tools, mcp, duration);
        return store.run(runId);
    }

    @Override public void close() {
        poller.shutdownNow(); executor.shutdownNow();
    }
}
