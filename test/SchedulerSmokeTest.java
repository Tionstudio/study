import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.agent.v2.AgentScheduler;
import ru.tionstudio.ai.advent.challenge.agent.v2.ScheduleStore;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Standalone smoke test; run with the application runtime classpath. */
public final class SchedulerSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Path db = Path.of("target", "scheduler-smoke-" + UUID.randomUUID() + ".db");
        Files.createDirectories(db.getParent());
        try {
            ScheduleStore store = new ScheduleStore(db);
            String next = ScheduleStore.validateCron("0 9 * * *", "Europe/Moscow");
            check(next != null && !next.isBlank(), "Five-field cron produces next run");
            expectFailure(() -> ScheduleStore.validateCron("not a cron", "Europe/Moscow"));
            expectFailure(() -> ScheduleStore.validateCron("0 9 * * *", "Invalid/Zone"));

            ObjectNode task = store.save(task("dialog-a", "0 9 * * *", true));
            String id = task.path("id").asText();
            check("default".equals(task.path("reasoningEffort").asText()), "Provider reasoning effort is the default");
            task.put("reasoningEffort", "low");
            task = store.save(task);
            check("low".equals(task.path("reasoningEffort").asText()), "Low reasoning effort persists");
            ObjectNode invalidEffort = task.deepCopy();
            invalidEffort.put("reasoningEffort", "none");
            expectFailure(() -> store.save(invalidEffort));
            check(!task.path("useHistory").asBoolean() && !task.path("useFacts").asBoolean()
                    && !task.path("useMemory").asBoolean() && !task.path("useCompression").asBoolean()
                    && !task.path("useChatSettings").asBoolean(), "Context switches are off by default");
            task.put("useHistory", true).put("useFacts", true).put("useMemory", true)
                    .put("useCompression", true).put("useChatSettings", true);
            task = store.save(task);
            check(task.path("useHistory").asBoolean() && task.path("useFacts").asBoolean()
                    && task.path("useMemory").asBoolean() && task.path("useCompression").asBoolean()
                    && task.path("useChatSettings").asBoolean(), "Context switches persist");
            check(store.list("dialog-a").size() == 1, "Task belongs to its dialog");
            check(store.disableForDialog("dialog-a") == 1, "New dialog disables old schedule");
            check(!store.get(id).path("enabled").asBoolean(), "Disabled task stays disabled");
            check(store.get(id).path("nextRunAt").isNull(), "Disabled task has no next run");

            task.put("enabled", true);
            store.save(task);
            ObjectNode running = store.start(id, "manual");
            String nextBeforeManual = store.get(id).path("nextRunAt").asText();
            expectFailure(() -> store.start(id, "manual"));
            store.finish(running.path("id").asText(), "success", "ok", "",
                    MAPPER.createArrayNode(), 2, 1, 15);
            check(store.get(id).path("runningRunId").isNull(), "Finish releases task lock");
            check(nextBeforeManual.equals(store.get(id).path("nextRunAt").asText()),
                    "Manual run does not move cron schedule");
            check(store.runs(id, 10).size() == 1, "Run history is persisted");
            check(store.runs(id, 10).get(0).path("toolCalls").asInt() == 2, "Tool count is persisted");
            check(store.runs(id, 10).get(0).path("mcpCalls").asInt() == 1, "MCP count is persisted");

            store.disableForDialog("dialog-a");
            ObjectNode frequent = store.save(task("dialog-b", "* * * * * ?", true));
            CountDownLatch fired = new CountDownLatch(1);
            try (AgentScheduler scheduler = new AgentScheduler(store, (scheduled, run) -> {
                fired.countDown();
                return AgentScheduler.Result.success("scheduled-ok", MAPPER.createArrayNode(), 0, 0);
            })) {
                scheduler.start();
                check(fired.await(8, TimeUnit.SECONDS), "Two-second poller fires due cron task");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (!store.runs(frequent.path("id").asText(), 10).get(0).path("status").asText().equals("success")
                        && System.nanoTime() < deadline) Thread.sleep(50);
                check("success".equals(store.runs(frequent.path("id").asText(), 10).get(0).path("status").asText()),
                        "Scheduled run result is finished");
            }
            verifyPolicies();
            verifyScheduledSettings();
            System.out.println("SchedulerSmokeTest: all checks passed");
        } finally {
            Files.deleteIfExists(db);
            Files.deleteIfExists(Path.of(db + "-wal"));
            Files.deleteIfExists(Path.of(db + "-shm"));
        }
    }

    private static void verifyPolicies() throws Exception {
        Path root = Path.of("target", "scheduler-policy-" + UUID.randomUUID());
        Files.createDirectories(root);
        Path db = root.resolve("policy.db");
        ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore memory =
                new ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore(db);
        memory.createDialog("policy", "Policy");
        long technicalEntry = memory.appendEntry("policy", "scheduled_run", "{\"status\":\"running\"}");
        memory.updateEntry(technicalEntry, "policy", "{\"status\":\"success\"}");
        check(memory.loadEntries("policy", "scheduled_run").size() == 1
                        && memory.loadEntries("policy", "scheduled_run").get(0).payload().contains("success"),
                "Scheduled technical record is created once and updated in place");
        check(memory.loadScheduledUpdates("policy", 0, java.util.List.of()).size() == 1
                        && memory.loadScheduledUpdates("policy", technicalEntry, java.util.List.of()).isEmpty(),
                "Scheduled update cursor returns only unseen entries");
        long newerEntry = memory.appendEntry("policy", "scheduled_run",
                "{\"runId\":\"run-newer-task\",\"status\":\"running\"}");
        memory.updateEntry(technicalEntry, "policy",
                "{\"runId\":\"run-older-task\",\"status\":\"success\",\"response\":\"chart\"}");
        check(memory.loadScheduledUpdates("policy", newerEntry, java.util.List.of("run-older-task")).size() == 1,
                "Older active run completion is returned after a newer concurrent run");
        ObjectNode execution = MAPPER.createObjectNode();
        execution.put("taskId", "policy-task").put("stage", "execution").put("revision", 1);
        memory.saveTaskState("policy", execution);
        ru.tionstudio.ai.advent.challenge.agent.AgentTools tools =
                new ru.tionstudio.ai.advent.challenge.agent.AgentTools(root);
        ru.tionstudio.ai.advent.challenge.llm.LlmClient client =
                new ru.tionstudio.ai.advent.challenge.llm.LlmClient("", "http://localhost", "test");
        ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session session =
                new ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session(
                        "policy", client, tools, memory, new java.util.HashMap<>(), null);
        session.updateSettings(new ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session.Settings(
                "none", 20, 5, false, 5, 10, 30, 20, 50, 0, true, false, java.util.List.of("dummy")));
        verifyContextSwitches(session, memory);
        session.beginScheduledRun(false, 1, false, 1);
        check(memory.taskState("policy") == null, "Scheduled run starts with fresh task state");
        ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult first = execute(session,
                new ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall("get_system_time", MAPPER.createObjectNode()));
        check(first.ok(), "Read-only tool runs within scheduled limit");
        ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult second = execute(session,
                new ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall("get_system_time", MAPPER.createObjectNode()));
        check(!second.ok() && second.text().contains("Лимит"), "Scheduled tool limit is enforced");
        session.beginScheduledRun(false, 1, false, 1);
        ObjectNode scheduledExecution = MAPPER.createObjectNode();
        scheduledExecution.put("taskId", "scheduled-task").put("stage", "execution").put("revision", 1);
        scheduledExecution.putArray("plan").addObject().put("title", "Completed step")
                .put("status", "done").put("result", "Actual result").put("requiredForValidation", true);
        memory.saveTaskState("policy", scheduledExecution);
        ObjectNode writeArgs = MAPPER.createObjectNode();
        writeArgs.put("name", "should-not-exist.txt").put("content", "blocked");
        ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult denied = execute(session,
                new ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall("write_file", writeArgs));
        check(!denied.ok() && denied.text().contains("подтверждения"),
                "Dangerous background tool is denied instead of waiting");
        check(Files.notExists(root.resolve("should-not-exist.txt")), "Denied tool has no side effect");
        ObjectNode mcpArgs = MAPPER.createObjectNode();
        mcpArgs.put("server", "dummy").put("method", "tools/call");
        mcpArgs.putObject("params").put("name", "delete_everything");
        ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult mcpDenied = execute(session,
                new ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall("mcp_call", mcpArgs));
        check(!mcpDenied.ok() && mcpDenied.text().contains("подтверждения"),
                "MCP write is denied instead of waiting");
        ObjectNode validationArgs = MAPPER.createObjectNode().put("stage", "validation");
        ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult manualValidation = execute(session,
                new ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall("transition_task", validationArgs));
        check(!manualValidation.ok() && manualValidation.text().contains("финальный ответ")
                        && "execution".equals(memory.taskState("policy").path("stage").asText()),
                "LLM cannot start validation manually");
        java.lang.reflect.Method beginValidation = session.getClass().getDeclaredMethod("beginValidation");
        beginValidation.setAccessible(true);
        int transitionsBefore = memory.taskTransitions("policy", 50).size();
        ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore.TransitionResult firstValidation =
                (ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore.TransitionResult) beginValidation.invoke(session);
        ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore.TransitionResult repeatedValidation =
                (ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore.TransitionResult) beginValidation.invoke(session);
        check(firstValidation.allowed() && repeatedValidation.allowed()
                        && "validation".equals(repeatedValidation.state().path("stage").asText()),
                "Already active validation is reused safely");
        check(memory.taskTransitions("policy", 50).size() == transitionsBefore + 1,
                "Repeated validation does not duplicate transition audit");
        session.endScheduledRun();
        check(memory.taskState("policy") != null
                        && "policy-task".equals(memory.taskState("policy").path("taskId").asText()),
                "Interactive task state is restored after scheduled run");

        int[] persisted = {0};
        session.setTranscriptListener(new ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session.TranscriptListener() {
            @Override public void onEntry(String kind, ObjectNode payload) { persisted[0]++; }
            @Override public void onHistory(String role, String content) { persisted[0]++; }
        });
        session.setPersistenceEnabled(false);
        java.lang.reflect.Method transcript = session.getClass().getDeclaredMethod("emitTranscript", String.class, ObjectNode.class);
        transcript.setAccessible(true);
        transcript.invoke(session, "reply", MAPPER.createObjectNode());
        java.lang.reflect.Method history = session.getClass().getDeclaredMethod("emitHistory", String.class, String.class);
        history.setAccessible(true);
        history.invoke(session, "assistant", "hidden");
        check(persisted[0] == 0, "resultDelivery=none does not append chat transcript");
        session.setPersistenceEnabled(true);
        history.invoke(session, "assistant", "visible");
        check(persisted[0] == 1, "Transcript persistence is restored after scheduled run");
        session.endScheduledRun();
        Files.deleteIfExists(db);
        Files.deleteIfExists(root);
    }

    private static void verifyContextSwitches(
            ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session session,
            ru.tionstudio.ai.advent.challenge.agent.v2.MemoryStore memory) throws Exception {
        session.restoreHistory(java.util.List.of(
                new ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session.HistoryEntry("user", "OLD_HISTORY_SECRET")));
        session.restoreFacts(java.util.List.of(
                new ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.Fact("fact", "secret", "OLD_FACT_SECRET")));
        ObjectNode working = MAPPER.createObjectNode();
        working.put("secret", "OLD_WORKING_SECRET");
        memory.saveWorking("policy", working);
        ObjectNode longTerm = MAPPER.createObjectNode();
        longTerm.putArray("rules").addObject().put("id", "secret").put("type", "custom")
                .put("text", "OLD_LONG_TERM_SECRET").put("enabled", true);
        memory.saveDialogAgentConfig("policy", longTerm.toString());
        ObjectNode invariant = MAPPER.createObjectNode();
        invariant.put("id", "required-invariant").put("category", "constraint")
                .put("text", "REQUIRED_INVARIANT").put("checkType", "semantic")
                .put("enabled", true);
        invariant.set("config", MAPPER.createObjectNode());
        memory.saveInvariant(invariant, "test", "policy");
        session.updateSettings(new ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session.Settings(
                "none", 20, 5, false, 5, 10, 30, 20, 50, 0, true, true, java.util.List.of("dummy")));
        java.lang.reflect.Method build = session.getClass().getDeclaredMethod("buildMessages");
        build.setAccessible(true);
        java.lang.reflect.Field sticky = session.getClass().getDeclaredField("stickyFacts");
        sticky.setAccessible(true);
        sticky.setBoolean(session, false);
        session.beginScheduledRun(false, 0, false, 0, false, false);
        String isolated = build.invoke(session).toString();
        check(!isolated.contains("OLD_HISTORY_SECRET"), "Disabled history is absent from LLM context");
        check(!isolated.contains("OLD_FACT_SECRET"), "Disabled facts are absent from LLM context");
        check(!isolated.contains("OLD_WORKING_SECRET") && !isolated.contains("OLD_LONG_TERM_SECRET"),
                "Disabled Working and Long-term are absent from LLM context");
        check(isolated.contains("REQUIRED_INVARIANT"), "Invariant remains in isolated LLM context");
        session.endScheduledRun();
        sticky.setBoolean(session, true);
        session.beginScheduledRun(false, 0, false, 0, true, true);
        String full = build.invoke(session).toString();
        check(full.contains("OLD_HISTORY_SECRET") && full.contains("OLD_FACT_SECRET")
                && full.contains("OLD_WORKING_SECRET") && full.contains("OLD_LONG_TERM_SECRET"),
                "Enabled context layers are included in LLM context");
        check(full.contains("REQUIRED_INVARIANT"), "Invariant remains in full LLM context");
        session.endScheduledRun();
    }

    private static void verifyScheduledSettings() throws Exception {
        ObjectNode stored = MAPPER.createObjectNode();
        stored.put("tools", true);
        stored.putArray("mcpServerIds").add("cbr");
        ObjectNode scheduled = task("dialog-a", "0 9 * * *", true);
        scheduled.put("useChatSettings", false);
        java.lang.reflect.Method method = Class.forName(
                        "ru.tionstudio.ai.advent.challenge.server.AgentV2Controller")
                .getDeclaredMethod("scheduledSettings", com.fasterxml.jackson.databind.JsonNode.class, ObjectNode.class);
        method.setAccessible(true);
        ObjectNode enabled = (ObjectNode) method.invoke(null, stored, scheduled);
        check(enabled.path("tools").asBoolean(), "Positive local limit enables tools without chat settings");
        check(enabled.path("mcpServerIds").size() == 1
                        && "cbr".equals(enabled.path("mcpServerIds").get(0).asText()),
                "Positive MCP limit retains selected servers without chat settings");
        check(enabled.path("maxToolCalls").asInt() == 5, "Consecutive call limit covers both scheduled quotas");
        scheduled.put("toolCallLimit", 0).put("mcpCallLimit", 0);
        ObjectNode disabled = (ObjectNode) method.invoke(null, stored, scheduled);
        check(!disabled.path("tools").asBoolean() && disabled.path("mcpServerIds").isEmpty(),
                "Zero limits disable both execution capabilities");
    }

    private static ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult execute(
            ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session session,
            ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall call) throws Exception {
        java.lang.reflect.Method method = session.getClass().getDeclaredMethod("executeValidated",
                ru.tionstudio.ai.advent.challenge.agent.AgentProtocol.ToolCall.class,
                ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session.Listener.class, int.class);
        method.setAccessible(true);
        return (ru.tionstudio.ai.advent.challenge.agent.AgentTools.ToolResult) method.invoke(
                session, call, (ru.tionstudio.ai.advent.challenge.agent.v2.AgentV2Session.Listener) (event, data) -> { }, 0);
    }

    private static ObjectNode task(String dialogId, String cron, boolean enabled) {
        ObjectNode task = MAPPER.createObjectNode();
        task.put("dialogId", dialogId).put("name", "Smoke task").put("cron", cron)
                .put("timezone", "Europe/Moscow").put("prompt", "ping")
                .put("resultDelivery", "none").put("enabled", enabled)
                .put("autoApproveTools", true).put("toolCallLimit", 3)
                .put("autoApproveMcp", true).put("mcpCallLimit", 2);
        return task;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void expectFailure(Runnable action) {
        try { action.run(); }
        catch (IllegalArgumentException | IllegalStateException expected) { return; }
        throw new AssertionError("Expected operation to fail");
    }
}
