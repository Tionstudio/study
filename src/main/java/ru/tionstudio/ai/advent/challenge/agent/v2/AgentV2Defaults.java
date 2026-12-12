package ru.tionstudio.ai.advent.challenge.agent.v2;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** Shared defaults for newly created v2 dialogs and API sessions. */
public final class AgentV2Defaults {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final String MODEL = "kimi";
    public static final String COMPRESSION = "summary";
    public static final int CONTEXT_MESSAGES = 5;
    public static final int SUMMARY_KEEP = 5;
    public static final int SUMMARY_EVERY = 10;
    public static final int SLIDING_MESSAGES = 5;
    public static final int STICKY_KEEP = 20;
    public static final int FACTS_MAX = 50;
    public static final int RAG_TOP_K = 10;
    public static final int RAG_PRE_FILTER_TOP_K = 20;
    public static final double RAG_MIN_SCORE = 0.001;
    public static final int RAG_MAX_TOKENS = 5000;
    public static final boolean RAG_PARENT_CONTEXT = true;
    public static final boolean RAG_SUFFICIENCY_ENABLED = true;

    private AgentV2Defaults() { }

    public static ObjectNode settings() {
        ObjectNode settings = MAPPER.createObjectNode();
        settings.put("model", MODEL)
                .put("compression", COMPRESSION)
                .put("contextMessages", CONTEXT_MESSAGES)
                .put("maxToolCalls", 5)
                .put("planning", false)
                .put("summaryKeep", SUMMARY_KEEP)
                .put("summaryEvery", SUMMARY_EVERY)
                .put("slidingMessages", SLIDING_MESSAGES)
                .put("stickyKeep", STICKY_KEEP)
                .put("factsMax", FACTS_MAX)
                .put("factsConsolidate", 0)
                .put("tools", false)
                .put("stickyFacts", true)
                .put("ragKbId", "2d8d434c-229b-4424-9694-b2cf009389c8")
                .put("ragMode", "automatic")
                .put("ragSearchType", "hybrid")
                .put("ragTopK", RAG_TOP_K)
                .put("ragPreFilterTopK", RAG_PRE_FILTER_TOP_K)
                .put("ragMinScore", RAG_MIN_SCORE)
                .put("ragSufficiencyEnabled", RAG_SUFFICIENCY_ENABLED)
                .put("ragSufficiencyThreshold", 0.6)
                .put("ragMaxTokens", RAG_MAX_TOKENS)
                .put("ragMaxPerDocument", 0)
                .put("ragNeighborWindow", 0)
                .put("ragParentContext", RAG_PARENT_CONTEXT);
        settings.putArray("mcpServerIds");
        settings.putObject("relevance")
                .put("filterMode", "similarity_llm")
                .put("similarityThreshold", 0.4)
                .put("bm25Threshold", 0)
                .put("heuristicThreshold", 0.4)
                .put("llmThreshold", 0.6)
                .put("filterCandidates", 10)
                .put("relevanceOnError", "original")
                .put("relevanceModel", MODEL)
                .put("rewriteEnabled", true)
                .put("rewriteModel", MODEL);
        return settings;
    }
}
