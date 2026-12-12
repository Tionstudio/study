package ru.tionstudio.ai.advent.challenge.agent;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public class AgentToolsReadFileSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("agent-read-file");
        try {
            StringBuilder content = new StringBuilder();
            for (int i = 1; i <= 100; i++) content.append("Строка ").append(i).append(": ").append("x".repeat(500)).append('\n');
            Files.writeString(directory.resolve("large.txt"), content.toString(), StandardCharsets.UTF_8);
            AgentTools tools = new AgentTools(directory);

            AgentTools.ToolResult first = tools.readFile("large.txt");
            assertValue(first.ok() && first.text().contains("символы 0–20000"), "default first page");
            assertValue(first.text().contains("\"offset\":20000"), "continuation offset");

            AgentTools.ToolResult next = tools.readFile("large.txt", MAPPER.readTree(
                    "{\"offset\":20000,\"length\":20000}"));
            assertValue(next.ok() && next.text().contains("символы 20000–40000"), "second character page");
            assertValue(!next.text().contains("символы 0–20000"), "first page was not repeated");

            AgentTools.ToolResult lines = tools.readFile("large.txt", MAPPER.readTree(
                    "{\"startLine\":3,\"lineCount\":2}"));
            assertValue(lines.ok() && lines.text().contains("строки 3–4"), "line range");
            assertValue(lines.text().contains("Строка 3:") && lines.text().contains("Строка 4:")
                    && !lines.text().contains("Строка 5:"), "only requested lines");

            AgentTools.ToolResult finalPage = tools.readFile("large.txt", MAPPER.readTree(
                    "{\"offset\":40000,\"length\":20000}"));
            assertValue(finalPage.ok() && !finalPage.text().contains("[ЕСТЬ ПРОДОЛЖЕНИЕ]"), "last page");
            System.out.println("AgentToolsReadFileSmokeTest: OK");
        } finally {
            try (var paths = Files.walk(directory).sorted(java.util.Comparator.reverseOrder())) {
                paths.forEach(path -> { try { Files.deleteIfExists(path); } catch (Exception ignored) { } });
            }
        }
    }

    private static void assertValue(boolean condition, String label) {
        if (!condition) throw new AssertionError("Failed: " + label);
    }
}
