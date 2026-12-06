package ru.tionstudio.ai.advent.challenge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.*;

/** Vector, BM25 and Reciprocal Rank Fusion search over active current versions. */
public final class RagSearchService {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final RagStore store;
    private final EmbeddingClient embeddings;

    public RagSearchService(RagStore store) { this(store, new EmbeddingClient()); }
    public RagSearchService(RagStore store, EmbeddingClient embeddings) { this.store = store; this.embeddings = embeddings; }

    public ObjectNode search(JsonNode request) throws Exception {
        String kbId = request.path("kbId").asText("default");
        String query = request.path("query").asText("").trim();
        if (query.isBlank()) throw new IllegalArgumentException("Поисковый запрос пуст");
        String type = request.path("searchType").asText("hybrid");
        int topK = Math.max(1, Math.min(50, request.path("topK").asInt(5)));
        double minScore = request.path("minScore").asDouble(0);
        int maxTokens = Math.max(100, Math.min(50_000, request.path("maxTokens").asInt(3000)));
        int maxPerDocument = Math.max(1, Math.min(20, request.path("maxPerDocument").asInt(3)));
        int candidates = Math.min(100, Math.max(topK * 5, 20));
        ObjectNode kb = store.knowledgeBase(kbId);
        Map<Long, Double> vector = new LinkedHashMap<>(), lexical = new LinkedHashMap<>();
        int requests = 0;
        long tokens = 0;
        boolean exactTokens = true;
        if (!"bm25".equals(type)) {
            EmbeddingClient.Result result = embeddings.embed(kb.path("embeddingBaseUrl").asText(), "",
                    kb.path("embeddingModel").asText(), List.of(query), 1,
                    request.path("timeoutSeconds").asInt(120));
            requests = result.requests(); tokens = result.tokens(); exactTokens = result.exactTokens();
            for (RagStore.VectorResult item : store.vectorSearch(kbId, EmbeddingClient.bytes(result.vectors()[0]), candidates)) {
                vector.put(item.chunkId(), item.score());
            }
        }
        if (!"vector".equals(type)) {
            for (JsonNode item : store.bm25(kbId, query, candidates)) lexical.put(item.path("chunkId").asLong(), item.path("score").asDouble());
        }
        Map<Long, Double> scores = new HashMap<>();
        if ("hybrid".equals(type)) {
            addRrf(scores, vector, request.path("vectorWeight").asDouble(0.65), 60);
            addRrf(scores, lexical, request.path("bm25Weight").asDouble(0.35), 60);
        } else scores.putAll("vector".equals(type) ? vector : lexical);
        List<Map.Entry<Long, Double>> ranked = new ArrayList<>(scores.entrySet());
        ranked.sort((a,b) -> Double.compare(b.getValue(), a.getValue()));
        ObjectNode response = MAPPER.createObjectNode();
        response.put("kbId", kbId).put("query", query).put("searchType", type)
                .put("requests", requests).put("tokens", tokens).put("tokensExact", exactTokens);
        ArrayNode results = response.putArray("results");
        Map<String, Integer> perDocument = new HashMap<>();
        int estimatedTokens = 0;
        for (Map.Entry<Long, Double> entry : ranked) {
            if (results.size() >= topK || estimatedTokens >= maxTokens) break;
            if (entry.getValue() < minScore) continue;
            ObjectNode chunk = store.chunkResult(entry.getKey());
            if (chunk == null) continue;
            String documentId = chunk.path("documentId").asText();
            if (perDocument.getOrDefault(documentId, 0) >= maxPerDocument) continue;
            int chunkTokens = Math.max(1, chunk.path("text").asText().length() / 4);
            if (estimatedTokens + chunkTokens > maxTokens && results.size() > 0) continue;
            chunk.put("score", entry.getValue());
            chunk.put("vectorScore", vector.getOrDefault(entry.getKey(), 0.0));
            chunk.put("bm25Score", lexical.getOrDefault(entry.getKey(), 0.0));
            chunk.put("estimatedTokens", chunkTokens);
            results.add(chunk);
            perDocument.merge(documentId, 1, Integer::sum);
            estimatedTokens += chunkTokens;
        }
        response.put("estimatedTokens", estimatedTokens);
        response.put("candidateCount", scores.size());
        store.log(null, "search", MAPPER.createObjectNode().put("kbId", kbId).put("searchType", type)
                .put("results", results.size()).put("requests", requests).put("tokens", tokens));
        return response;
    }

    public ObjectNode context(JsonNode request) throws Exception {
        ObjectNode result = search(request);
        StringBuilder text = new StringBuilder();
        ArrayNode sources = MAPPER.createArrayNode();
        for (JsonNode item : result.path("results")) {
            String source = item.path("documentName").asText() + " · версия " + item.path("version").asInt()
                    + " · чанк " + item.path("chunkId").asLong();
            text.append("### Источник: ").append(source).append('\n')
                    .append(item.path("text").asText()).append("\n\n");
            ObjectNode savedSource = sources.addObject().put("documentId", item.path("documentId").asText())
                    .put("documentName", item.path("documentName").asText())
                    .put("version", item.path("version").asInt()).put("chunkId", item.path("chunkId").asLong())
                    .put("score", item.path("score").asDouble())
                    .put("vectorScore", item.path("vectorScore").asDouble())
                    .put("bm25Score", item.path("bm25Score").asDouble())
                    .put("text", item.path("text").asText());
            savedSource.set("metadata", item.path("metadata"));
        }
        ObjectNode context = MAPPER.createObjectNode();
        context.put("text", text.toString().trim());
        context.set("sources", sources);
        context.set("stats", result);
        return context;
    }

    private static void addRrf(Map<Long, Double> target, Map<Long, Double> source, double weight, int k) {
        int rank = 0;
        for (Map.Entry<Long, Double> item : source.entrySet()) {
            target.merge(item.getKey(), weight / (k + ++rank), Double::sum);
        }
    }
}
