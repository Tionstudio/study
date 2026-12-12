package ru.tionstudio.ai.advent.challenge;

import ru.tionstudio.ai.advent.challenge.agent.AgentTools;
import ru.tionstudio.ai.advent.challenge.config.AppConfig;
import ru.tionstudio.ai.advent.challenge.llm.LlmClient;
import ru.tionstudio.ai.advent.challenge.server.ChatServer;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

public class Main {
    static {
        System.setProperty("java.util.logging.SimpleFormatter.format",
                "%1$tF %1$tT %3$s %4$s: %5$s%6$s%n");
    }

    private static final Logger LOG = Logger.getLogger(Main.class.getName());

    public static void main(String[] args) {
        try {
            AppConfig config = AppConfig.load();
            Path logFile = Path.of(config.get("log.file", "app.log"));
            int logMaxRecords = config.getInt("log.max-records", 100);
            Logger.getLogger("").addHandler(new RingFileLogHandler(logFile, logMaxRecords));
            LOG.info("File log enabled: " + logFile.toAbsolutePath()
                    + " (last " + logMaxRecords + " records)");

            List<AppConfig.ModelConfig> modelConfigs = config.modelConfigs();
            AppConfig.ModelConfig defaultGroup = config.defaultModelConfig();
            AppConfig.ModelConfig analysisGroup = config.analysisModelConfig();
            Map<String, LlmClient> clients = new LinkedHashMap<>();
            for (AppConfig.ModelConfig model : modelConfigs) {
                clients.put(model.id(), new LlmClient(model.apiKey(), model.baseUrl(), model.model()));
                LOG.info("Model group '" + model.id() + "': model=" + model.model()
                        + ", baseUrl=" + model.baseUrl()
                        + (model.id().equals(defaultGroup.id()) ? " [default]" : "")
                        + (model.id().equals(analysisGroup.id()) ? " [analysis]" : ""));
            }
            AgentTools agentTools = new AgentTools(Path.of("test"));
            LOG.info("Agent tools sandbox: " + agentTools.workDir());
            ChatServer server = new ChatServer(config.serverPort(), clients, modelConfigs,
                    clients.get(defaultGroup.id()), clients.get(analysisGroup.id()), agentTools);
            server.start();
        } catch (Exception e) {
            LOG.severe("Failed to start: " + e.getMessage());
            System.exit(1);
        }
    }
}
