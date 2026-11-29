package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.cronutils.model.Cron;
import com.cronutils.model.definition.CronDefinitionBuilder;
import com.cronutils.model.time.ExecutionTime;
import com.cronutils.parser.CronParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** Persistent cron tasks and their run history. One task belongs to one v2 dialog. */
public final class ScheduleStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final CronParser CRON_PARSER = new CronParser(
            CronDefinitionBuilder.instanceDefinitionFor(com.cronutils.model.CronType.QUARTZ));
    private final String jdbcUrl;

    public ScheduleStore(Path dbPath) {
        jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        init();
    }

    private Connection connect() throws SQLException { return DriverManager.getConnection(jdbcUrl); }

    private void init() {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS v2_scheduled_tasks (
                        id TEXT PRIMARY KEY, dialog_id TEXT NOT NULL, name TEXT NOT NULL,
                        cron TEXT NOT NULL, timezone TEXT NOT NULL, prompt TEXT NOT NULL,
                        result_delivery TEXT NOT NULL DEFAULT 'chat',
                        reasoning_effort TEXT NOT NULL DEFAULT 'default',
                        use_history INTEGER NOT NULL DEFAULT 0,
                        use_facts INTEGER NOT NULL DEFAULT 0,
                        use_memory INTEGER NOT NULL DEFAULT 0,
                        use_compression INTEGER NOT NULL DEFAULT 0,
                        use_chat_settings INTEGER NOT NULL DEFAULT 0,
                        auto_approve_tools INTEGER NOT NULL DEFAULT 0,
                        tool_call_limit INTEGER NOT NULL DEFAULT 0,
                        auto_approve_mcp INTEGER NOT NULL DEFAULT 0,
                        mcp_call_limit INTEGER NOT NULL DEFAULT 0,
                        enabled INTEGER NOT NULL DEFAULT 0,
                        next_run_at TEXT, last_run_at TEXT, running_run_id TEXT,
                        created_at TEXT NOT NULL DEFAULT (datetime('now')),
                        updated_at TEXT NOT NULL DEFAULT (datetime('now'))
                    )
                    """);
            ensureReasoningEffortColumn(c);
            ensureColumn(c, "use_history");
            ensureColumn(c, "use_facts");
            ensureColumn(c, "use_memory");
            ensureColumn(c, "use_compression");
            ensureColumn(c, "use_chat_settings");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_v2_scheduled_due ON v2_scheduled_tasks(enabled, next_run_at)");
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_v2_scheduled_dialog ON v2_scheduled_tasks(dialog_id, updated_at)");
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS v2_scheduled_runs (
                        id TEXT PRIMARY KEY, task_id TEXT NOT NULL, dialog_id TEXT NOT NULL,
                        trigger_type TEXT NOT NULL, status TEXT NOT NULL,
                        scheduled_for TEXT, started_at TEXT NOT NULL, finished_at TEXT,
                        response TEXT NOT NULL DEFAULT '', error TEXT NOT NULL DEFAULT '',
                        events_json TEXT NOT NULL DEFAULT '[]', tool_calls INTEGER NOT NULL DEFAULT 0,
                        mcp_calls INTEGER NOT NULL DEFAULT 0, duration_ms INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            st.executeUpdate("CREATE INDEX IF NOT EXISTS idx_v2_scheduled_runs_task ON v2_scheduled_runs(task_id, started_at DESC)");
        } catch (SQLException e) {
            throw new IllegalStateException("Не удалось инициализировать планировщик", e);
        }
    }

    private static void ensureReasoningEffortColumn(Connection c) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(v2_scheduled_tasks)")) {
            while (rs.next()) if ("reasoning_effort".equals(rs.getString("name"))) return;
        }
        try (Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE v2_scheduled_tasks ADD COLUMN reasoning_effort TEXT NOT NULL DEFAULT 'default'");
        }
    }

    private static void ensureColumn(Connection c, String name) throws SQLException {
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery("PRAGMA table_info(v2_scheduled_tasks)")) {
            while (rs.next()) if (name.equals(rs.getString("name"))) return;
        }
        try (Statement st = c.createStatement()) {
            st.executeUpdate("ALTER TABLE v2_scheduled_tasks ADD COLUMN " + name + " INTEGER NOT NULL DEFAULT 0");
        }
    }

    public static String validateCron(String expression, String timezone) {
        try {
            String normalized = expression == null ? "" : expression.trim();
            String[] fields = normalized.split("\\s+");
            if (fields.length == 5) {
                // Unix cron allows '*' in both day fields; Quartz requires one of them to be '?'.
                if ("*".equals(fields[4])) fields[4] = "?";
                else if ("*".equals(fields[2])) fields[2] = "?";
                normalized = "0 " + String.join(" ", fields);
            }
            Cron cron = CRON_PARSER.parse(normalized);
            cron.validate();
            ZoneId zone = ZoneId.of(timezone == null || timezone.isBlank() ? "Europe/Moscow" : timezone);
            ZonedDateTime next = ExecutionTime.forCron(cron).nextExecution(ZonedDateTime.now(zone))
                    .orElseThrow(() -> new IllegalArgumentException("Cron не имеет следующего запуска."));
            return next.toInstant().toString();
        } catch (IllegalArgumentException | java.time.DateTimeException e) {
            throw new IllegalArgumentException("Некорректный cron или часовой пояс: " + e.getMessage(), e);
        }
    }

    private static String nextRun(String expression, String timezone) { return validateCron(expression, timezone); }

    public synchronized ObjectNode save(JsonNode input) {
        String id = input.path("id").asText("").trim();
        String dialogId = input.path("dialogId").asText("").trim();
        String name = input.path("name").asText("").trim();
        String cron = input.path("cron").asText("").trim();
        String timezone = input.path("timezone").asText("Europe/Moscow").trim();
        String prompt = input.path("prompt").asText("").trim();
        if (id.isEmpty()) id = "schedule-" + UUID.randomUUID();
        if (dialogId.isBlank()) throw new IllegalArgumentException("Задача должна быть привязана к текущему чату.");
        if (name.isBlank() || name.length() > 120) throw new IllegalArgumentException("Укажите название задачи до 120 символов.");
        if (prompt.isBlank() || prompt.length() > 20_000) throw new IllegalArgumentException("Введите запрос до 20000 символов.");
        String delivery = input.path("resultDelivery").asText("chat");
        if (!java.util.Set.of("chat", "none").contains(delivery)) throw new IllegalArgumentException("resultDelivery: chat или none.");
        String reasoningEffort = input.path("reasoningEffort").asText("default");
        if (!java.util.Set.of("default", "low").contains(reasoningEffort)) {
            throw new IllegalArgumentException("reasoningEffort: default или low.");
        }
        int toolLimit = limit(input.path("toolCallLimit").asInt(0));
        int mcpLimit = limit(input.path("mcpCallLimit").asInt(0));
        boolean enabled = input.path("enabled").asBoolean(false);
        String validatedNext = nextRun(cron, timezone);
        String next = enabled ? validatedNext : null;
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("""
                INSERT INTO v2_scheduled_tasks(id, dialog_id, name, cron, timezone, prompt, result_delivery,
                    reasoning_effort, use_history, use_facts, use_memory, use_compression, use_chat_settings,
                    auto_approve_tools, tool_call_limit, auto_approve_mcp, mcp_call_limit, enabled, next_run_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET name=excluded.name, cron=excluded.cron, timezone=excluded.timezone,
                    prompt=excluded.prompt, result_delivery=excluded.result_delivery,
                    reasoning_effort=excluded.reasoning_effort, use_history=excluded.use_history, use_facts=excluded.use_facts,
                    use_memory=excluded.use_memory, use_compression=excluded.use_compression,
                    use_chat_settings=excluded.use_chat_settings,
                    auto_approve_tools=excluded.auto_approve_tools, tool_call_limit=excluded.tool_call_limit,
                    auto_approve_mcp=excluded.auto_approve_mcp, mcp_call_limit=excluded.mcp_call_limit,
                    enabled=excluded.enabled,
                    next_run_at=CASE WHEN excluded.enabled=0 THEN NULL
                        WHEN v2_scheduled_tasks.cron<>excluded.cron OR v2_scheduled_tasks.timezone<>excluded.timezone
                            OR v2_scheduled_tasks.enabled=0 OR v2_scheduled_tasks.next_run_at IS NULL THEN excluded.next_run_at
                        ELSE v2_scheduled_tasks.next_run_at END,
                    updated_at=datetime('now')
                """)) {
            ps.setString(1,id); ps.setString(2,dialogId); ps.setString(3,name); ps.setString(4,cron); ps.setString(5,timezone);
            ps.setString(6,prompt); ps.setString(7,delivery); ps.setString(8,reasoningEffort);
            ps.setBoolean(9,input.path("useHistory").asBoolean(false));
            ps.setBoolean(10,input.path("useFacts").asBoolean(false));
            ps.setBoolean(11,input.path("useMemory").asBoolean(false));
            ps.setBoolean(12,input.path("useCompression").asBoolean(false));
            ps.setBoolean(13,input.path("useChatSettings").asBoolean(false));
            ps.setBoolean(14,input.path("autoApproveTools").asBoolean(false));
            ps.setInt(15,toolLimit); ps.setBoolean(16,input.path("autoApproveMcp").asBoolean(false)); ps.setInt(17,mcpLimit);
            ps.setBoolean(18,enabled); ps.setString(19,next); ps.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("Не удалось сохранить задачу планировщика", e); }
        return get(id);
    }

    private static int limit(int value) {
        if (value < 0 || value > 1000) throw new IllegalArgumentException("Лимит вызовов: от 0 до 1000.");
        return value;
    }

    public synchronized ObjectNode get(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("SELECT * FROM v2_scheduled_tasks WHERE id=?")) {
            ps.setString(1,id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Запланированная задача не найдена: " + id);
                return readTask(rs);
            }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось прочитать задачу планировщика", e); }
    }

    public synchronized ArrayNode list(String dialogId) {
        ArrayNode result = MAPPER.createArrayNode();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM v2_scheduled_tasks WHERE dialog_id=? ORDER BY updated_at DESC, id")) {
            ps.setString(1,dialogId);
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) result.add(readTask(rs)); }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось прочитать задачи планировщика", e); }
        return result;
    }

    public synchronized int disableForDialog(String dialogId) {
        if (dialogId == null || dialogId.isBlank()) return 0;
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "UPDATE v2_scheduled_tasks SET enabled=0, next_run_at=NULL, updated_at=datetime('now') WHERE dialog_id=?")) {
            ps.setString(1,dialogId); return ps.executeUpdate();
        } catch (SQLException e) { throw new IllegalStateException("Не удалось сбросить расписание чата", e); }
    }

    public synchronized void delete(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("DELETE FROM v2_scheduled_tasks WHERE id=? AND running_run_id IS NULL")) {
            ps.setString(1,id);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("Задача выполняется или не найдена.");
        } catch (SQLException e) { throw new IllegalStateException("Не удалось удалить задачу", e); }
    }

    public synchronized ObjectNode start(String taskId, String trigger) {
        ObjectNode task = get(taskId);
        String runId = "run-" + UUID.randomUUID();
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try (PreparedStatement insert = c.prepareStatement("""
                    INSERT INTO v2_scheduled_runs(id, task_id, dialog_id, trigger_type, status, scheduled_for, started_at)
                    VALUES(?,?,?,?,'running',?,?)
                    """)) {
                String now = Instant.now().toString();
                insert.setString(1,runId); insert.setString(2,taskId); insert.setString(3,task.path("dialogId").asText());
                insert.setString(4,trigger); insert.setString(5,"schedule".equals(trigger) ? task.path("nextRunAt").asText("") : now);
                insert.setString(6,now); insert.executeUpdate();
                try (PreparedStatement update = c.prepareStatement(
                        "UPDATE v2_scheduled_tasks SET running_run_id=? WHERE id=? AND running_run_id IS NULL")) {
                    update.setString(1,runId); update.setString(2,taskId);
                    if (update.executeUpdate() != 1) throw new IllegalStateException("Задача уже выполняется.");
                }
                c.commit();
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось захватить задачу планировщика", e); }
        return run(runId);
    }

    public synchronized ArrayNode due() {
        ArrayNode result = MAPPER.createArrayNode();
        String now = Instant.now().toString();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM v2_scheduled_tasks WHERE enabled=1 AND running_run_id IS NULL AND next_run_at IS NOT NULL AND next_run_at<=? ORDER BY next_run_at LIMIT 20")) {
            ps.setString(1,now);
            try (ResultSet rs = ps.executeQuery()) { while (rs.next()) result.add(readTask(rs)); }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось выбрать задачи планировщика", e); }
        return result;
    }

    public synchronized void finish(String runId, String status, String response, String error,
                                    JsonNode events, int toolCalls, int mcpCalls, long durationMs) {
        ObjectNode run = run(runId);
        try (Connection c = connect()) {
            c.setAutoCommit(false);
            try (PreparedStatement ps = c.prepareStatement("""
                    UPDATE v2_scheduled_runs SET status=?, finished_at=?, response=?, error=?, events_json=?,
                        tool_calls=?, mcp_calls=?, duration_ms=? WHERE id=?
                    """)) {
                ps.setString(1,status); ps.setString(2,Instant.now().toString()); ps.setString(3,response == null ? "" : response);
                ps.setString(4,error == null ? "" : error); ps.setString(5,events == null ? "[]" : events.toString());
                ps.setInt(6,toolCalls); ps.setInt(7,mcpCalls); ps.setLong(8,durationMs); ps.setString(9,runId); ps.executeUpdate();
                ObjectNode task = get(run.path("taskId").asText());
                String next = "schedule".equals(run.path("trigger").asText()) && task.path("enabled").asBoolean(false)
                        ? nextRun(task.path("cron").asText(), task.path("timezone").asText()) : task.path("nextRunAt").asText(null);
                try (PreparedStatement update = c.prepareStatement(
                        "UPDATE v2_scheduled_tasks SET running_run_id=NULL, last_run_at=?, next_run_at=? WHERE id=? AND running_run_id=?")) {
                    update.setString(1,Instant.now().toString()); update.setString(2,next);
                    update.setString(3,task.path("id").asText()); update.setString(4,runId); update.executeUpdate();
                }
                c.commit();
            } catch (Exception e) { c.rollback(); throw e; } finally { c.setAutoCommit(true); }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось завершить запуск планировщика", e); }
    }

    public synchronized ObjectNode run(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("SELECT * FROM v2_scheduled_runs WHERE id=?")) {
            ps.setString(1,id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("Запуск не найден: " + id);
                return readRun(rs);
            }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось прочитать запуск", e); }
    }

    public synchronized ArrayNode runs(String taskId, int limit) {
        ArrayNode result = MAPPER.createArrayNode();
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM v2_scheduled_runs WHERE task_id=? ORDER BY started_at DESC LIMIT ?")) {
            ps.setString(1,taskId); ps.setInt(2,Math.max(1,Math.min(100,limit)));
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ObjectNode run = readRun(rs);
                    // Full technical events are useful only for an explicit test run.
                    // Cron/manual history stays lightweight: status, response and counters.
                    if (!"test".equals(run.path("trigger").asText())) run.remove("events");
                    result.add(run);
                }
            }
        } catch (SQLException e) { throw new IllegalStateException("Не удалось прочитать историю запусков", e); }
        return result;
    }

    public synchronized void recover() {
        for (JsonNode task : listAll()) {
            String runId = task.path("runningRunId").asText("");
            if (runId.isBlank()) continue;
            try {
                ObjectNode run = run(runId);
                finish(runId, "error", "", "Backend перезапущен во время выполнения задачи.",
                        run.path("events"), run.path("toolCalls").asInt(), run.path("mcpCalls").asInt(), run.path("durationMs").asLong());
            } catch (Exception ignored) { }
        }
    }

    private List<ObjectNode> listAll() {
        List<ObjectNode> result = new ArrayList<>();
        try (Connection c = connect(); Statement st = c.createStatement(); ResultSet rs = st.executeQuery("SELECT * FROM v2_scheduled_tasks WHERE running_run_id IS NOT NULL")) {
            while (rs.next()) result.add(readTask(rs));
        } catch (SQLException e) { throw new IllegalStateException(e); }
        return result;
    }

    private static ObjectNode readTask(ResultSet rs) throws SQLException {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id",rs.getString("id")); item.put("dialogId",rs.getString("dialog_id")); item.put("name",rs.getString("name"));
        item.put("cron",rs.getString("cron")); item.put("timezone",rs.getString("timezone")); item.put("prompt",rs.getString("prompt"));
        item.put("resultDelivery",rs.getString("result_delivery"));
        item.put("reasoningEffort",rs.getString("reasoning_effort"));
        item.put("useHistory",rs.getInt("use_history") != 0);
        item.put("useFacts",rs.getInt("use_facts") != 0);
        item.put("useMemory",rs.getInt("use_memory") != 0);
        item.put("useCompression",rs.getInt("use_compression") != 0);
        item.put("useChatSettings",rs.getInt("use_chat_settings") != 0);
        item.put("autoApproveTools",rs.getInt("auto_approve_tools") != 0);
        item.put("toolCallLimit",rs.getInt("tool_call_limit")); item.put("autoApproveMcp",rs.getInt("auto_approve_mcp") != 0);
        item.put("mcpCallLimit",rs.getInt("mcp_call_limit")); item.put("enabled",rs.getInt("enabled") != 0);
        item.put("nextRunAt",rs.getString("next_run_at")); item.put("lastRunAt",rs.getString("last_run_at"));
        item.put("runningRunId",rs.getString("running_run_id")); item.put("createdAt",rs.getString("created_at")); item.put("updatedAt",rs.getString("updated_at"));
        return item;
    }

    private static ObjectNode readRun(ResultSet rs) throws SQLException {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id",rs.getString("id")); item.put("taskId",rs.getString("task_id")); item.put("dialogId",rs.getString("dialog_id"));
        item.put("trigger",rs.getString("trigger_type")); item.put("status",rs.getString("status")); item.put("scheduledFor",rs.getString("scheduled_for"));
        item.put("startedAt",rs.getString("started_at")); item.put("finishedAt",rs.getString("finished_at")); item.put("response",rs.getString("response"));
        item.put("error",rs.getString("error")); item.put("toolCalls",rs.getInt("tool_calls")); item.put("mcpCalls",rs.getInt("mcp_calls"));
        item.put("durationMs",rs.getLong("duration_ms"));
        try { item.set("events",MAPPER.readTree(rs.getString("events_json"))); } catch (Exception e) { item.putArray("events"); }
        return item;
    }
}
