package ru.tionstudio.ai.advent.challenge.agent.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Set;

/** Persistent registry of independently configurable MCP servers. */
public final class McpServerStore {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> TRANSPORTS = Set.of("docker-stdio", "process-stdio", "streamable-http");
    private final String jdbcUrl;

    public McpServerStore(Path dbPath) {
        jdbcUrl = "jdbc:sqlite:" + dbPath.toAbsolutePath();
        init();
    }

    private Connection connect() throws Exception {
        return DriverManager.getConnection(jdbcUrl);
    }

    private void init() {
        try (Connection c = connect(); Statement st = c.createStatement()) {
            st.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS v2_mcp_servers (
                        id TEXT PRIMARY KEY,
                        name TEXT NOT NULL,
                        transport TEXT NOT NULL,
                        config_json TEXT NOT NULL DEFAULT '{}',
                        enabled INTEGER NOT NULL DEFAULT 1,
                        created_at TEXT NOT NULL DEFAULT (datetime('now')),
                        updated_at TEXT NOT NULL DEFAULT (datetime('now'))
                    )
                    """);
            st.executeUpdate("""
                    INSERT OR IGNORE INTO v2_mcp_servers(id, name, transport, config_json)
                    VALUES('github', 'GitHub', 'docker-stdio', '{"container":"github-mcp-server"}')
                    """);
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось инициализировать реестр MCP", e);
        }
    }

    public ArrayNode list() {
        ArrayNode result = MAPPER.createArrayNode();
        try (Connection c = connect(); Statement st = c.createStatement();
             ResultSet rs = st.executeQuery("SELECT * FROM v2_mcp_servers ORDER BY name COLLATE NOCASE, id")) {
            while (rs.next()) result.add(read(rs));
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось прочитать реестр MCP", e);
        }
        return result;
    }

    public ObjectNode get(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "SELECT * FROM v2_mcp_servers WHERE id=?")) {
            ps.setString(1, id);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("MCP-сервер не найден: " + id);
                return read(rs);
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось прочитать MCP-сервер " + id, e);
        }
    }

    public ObjectNode save(JsonNode input) {
        String id = input.path("id").asText("").trim();
        String name = input.path("name").asText("").trim();
        String transport = input.path("transport").asText("").trim();
        if (!id.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,63}")) {
            throw new IllegalArgumentException("ID MCP: латинские буквы, цифры, точка, _ или -, до 64 символов.");
        }
        if (name.isBlank() || name.length() > 100) throw new IllegalArgumentException("Укажите название MCP до 100 символов.");
        if (!TRANSPORTS.contains(transport)) throw new IllegalArgumentException("Неизвестный транспорт MCP: " + transport);
        JsonNode configNode = input.path("config");
        if (!configNode.isObject()) throw new IllegalArgumentException("config MCP должен быть JSON-объектом.");
        ObjectNode config = (ObjectNode) configNode;
        validateConfig(transport, config);
        boolean enabled = input.path("enabled").asBoolean(true);
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement("""
                INSERT INTO v2_mcp_servers(id, name, transport, config_json, enabled)
                VALUES(?,?,?,?,?)
                ON CONFLICT(id) DO UPDATE SET name=excluded.name, transport=excluded.transport,
                    config_json=excluded.config_json, enabled=excluded.enabled, updated_at=datetime('now')
                """)) {
            ps.setString(1, id); ps.setString(2, name); ps.setString(3, transport);
            ps.setString(4, config.toString()); ps.setInt(5, enabled ? 1 : 0);
            ps.executeUpdate();
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось сохранить MCP-сервер " + id, e);
        }
        return get(id);
    }

    public void delete(String id) {
        try (Connection c = connect(); PreparedStatement ps = c.prepareStatement(
                "DELETE FROM v2_mcp_servers WHERE id=?")) {
            ps.setString(1, id);
            if (ps.executeUpdate() == 0) throw new IllegalArgumentException("MCP-сервер не найден: " + id);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось удалить MCP-сервер " + id, e);
        }
    }

    private static ObjectNode read(ResultSet rs) throws Exception {
        ObjectNode item = MAPPER.createObjectNode();
        item.put("id", rs.getString("id"));
        item.put("name", rs.getString("name"));
        item.put("transport", rs.getString("transport"));
        item.set("config", MAPPER.readTree(rs.getString("config_json")));
        item.put("enabled", rs.getInt("enabled") != 0);
        item.put("createdAt", rs.getString("created_at"));
        item.put("updatedAt", rs.getString("updated_at"));
        return item;
    }

    private static void validateConfig(String transport, ObjectNode config) {
        switch (transport) {
            case "docker-stdio" -> {
                String container = config.path("container").asText("").trim();
                if (!container.matches("[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")) {
                    throw new IllegalArgumentException("Укажите корректное имя Docker-контейнера.");
                }
            }
            case "process-stdio" -> {
                String command = config.path("command").asText("").trim();
                if (command.isBlank()) throw new IllegalArgumentException("Укажите команду запуска MCP.");
                if (!config.path("args").isArray()) throw new IllegalArgumentException("args MCP должен быть массивом строк.");
                for (JsonNode arg : config.path("args")) {
                    if (!arg.isTextual()) throw new IllegalArgumentException("args MCP должен быть массивом строк.");
                }
            }
            case "streamable-http" -> {
                String url = config.path("url").asText("").trim();
                if (!url.matches("https?://.+")) throw new IllegalArgumentException("URL MCP должен начинаться с http:// или https://.");
            }
            default -> throw new IllegalArgumentException("Неизвестный транспорт MCP.");
        }
    }
}
