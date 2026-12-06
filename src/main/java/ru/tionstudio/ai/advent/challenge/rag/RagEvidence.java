package ru.tionstudio.ai.advent.challenge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Programmatically created, verbatim RAG evidence attached to a visible answer. */
public final class RagEvidence {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_QUOTE_CHARS = 600;

    private RagEvidence() { }

    public static ObjectNode empty() {
        ObjectNode result = MAPPER.createObjectNode();
        result.putArray("sources");
        result.putArray("citations");
        result.put("citationStatus", "not_applicable");
        return result;
    }

    /** Quotes are exact substrings; offsets are relative to the original chunk, not its preview. */
    public static ObjectNode fromSources(JsonNode rawSources) {
        ObjectNode result = empty();
        if (rawSources == null || !rawSources.isArray() || rawSources.isEmpty()) return result;
        ArrayNode sources = result.putArray("sources");
        ArrayNode citations = result.putArray("citations");
        Set<String> seen = new HashSet<>();
        for (JsonNode raw : rawSources) {
            String text = raw.path("text").asText("");
            if (text.isBlank()) continue;
            String key = raw.path("documentId").asText("") + ":" + raw.path("version").asInt() + ":"
                    + raw.path("chunkId").asLong();
            if (!seen.add(key)) continue;
            int end = quoteEnd(text, MAX_QUOTE_CHARS);
            ObjectNode source = sources.addObject();
            source.put("kbId", raw.path("kbId").asText(""));
            source.put("kbName", raw.path("kbName").asText(""));
            source.put("source", raw.path("documentName").asText("Без имени"));
            source.put("documentId", raw.path("documentId").asText(""));
            source.put("documentName", raw.path("documentName").asText("Без имени"));
            source.put("section", raw.path("metadata").path("heading").asText(""));
            source.put("chunkId", raw.path("chunkId").asLong());
            source.put("position", raw.path("position").asInt(-1));
            source.put("version", raw.path("version").asInt());
            source.put("text", text);
            if (raw.path("metadata").has("versionId")) source.put("versionId", raw.path("metadata").path("versionId").asText());
            if (raw.path("metadata").has("page")) source.put("page", raw.path("metadata").path("page").asInt());
            if (raw.path("metadata").has("pageStart")) source.put("pageStart", raw.path("metadata").path("pageStart").asInt());
            if (raw.path("metadata").has("pageEnd")) source.put("pageEnd", raw.path("metadata").path("pageEnd").asInt());
            if (raw.path("metadata").has("paragraphStart")) source.put("paragraphStart", raw.path("metadata").path("paragraphStart").asInt());
            if (raw.path("metadata").has("paragraphEnd")) source.put("paragraphEnd", raw.path("metadata").path("paragraphEnd").asInt());
            source.put("score", raw.path("score").asDouble());
            ObjectNode citation = citations.addObject();
            citation.put("source", source.path("source").asText());
            citation.put("section", source.path("section").asText());
            citation.put("chunkId", source.path("chunkId").asLong());
            citation.put("documentId", source.path("documentId").asText());
            citation.put("quote", text.substring(0, end));
            citation.put("startOffset", 0);
            citation.put("endOffset", end);
            citation.put("verified", true);
        }
        result.put("citationStatus", citations.isEmpty() ? "empty" : "verified");
        return result;
    }

    /** Adds a deterministic document list; no LLM call and no invented paragraph locations. */
    public static String appendDocumentList(String text, JsonNode sources) {
        if (sources == null || !sources.isArray() || sources.isEmpty()) return text;
        Map<String, List<JsonNode>> documents = new LinkedHashMap<>();
        for (JsonNode source : sources) {
            String key = source.path("kbId").asText("") + ":" + source.path("documentId").asText("");
            documents.computeIfAbsent(key, ignored -> new ArrayList<>()).add(source);
        }
        List<List<JsonNode>> ranked = new ArrayList<>(documents.values());
        ranked.sort(Comparator.comparingDouble((List<JsonNode> items) -> bestScore(items)).reversed());
        StringBuilder result = new StringBuilder(text == null ? "" : text.stripTrailing());
        result.append("\n\n### Документы\n");
        for (List<JsonNode> items : ranked) {
            items.sort(Comparator.comparingDouble((JsonNode item) -> item.path("score").asDouble()).reversed());
            JsonNode first = items.get(0);
            result.append("- **").append(first.path("documentName").asText("Без имени")).append("**");
            if (!first.path("kbName").asText("").isBlank()) result.append(" — база «").append(first.path("kbName").asText()).append("»");
            Set<Integer> paragraphs = new LinkedHashSet<>();
            int start = first.path("paragraphStart").asInt(0);
            int end = first.path("paragraphEnd").asInt(start);
            if (start > 0) for (int paragraph = start; paragraph <= end; paragraph++) paragraphs.add(paragraph);
            Set<String> sections = new LinkedHashSet<>();
            Set<Long> chunks = new LinkedHashSet<>();
            for (JsonNode item : items) {
                if (!item.path("section").asText("").isBlank()) sections.add(item.path("section").asText());
                chunks.add(item.path("chunkId").asLong());
            }
            if (!paragraphs.isEmpty()) result.append(", абз. ").append(joinIntegers(paragraphs));
            if (!sections.isEmpty()) result.append(", раздел «").append(String.join(" / ", sections)).append("»");
            if (paragraphs.isEmpty()) result.append(", чанки ").append(joinLongs(chunks));
            result.append(" · релевантность ").append(String.format(Locale.ROOT, "%.3f", bestScore(items))).append('\n');
        }
        return result.toString().stripTrailing();
    }

    private static double bestScore(List<JsonNode> items) {
        return items.stream().mapToDouble(item -> item.path("score").asDouble()).max().orElse(0);
    }

    private static String joinIntegers(Set<Integer> values) {
        return String.join(", ", values.stream().map(String::valueOf).toList());
    }

    private static String joinLongs(Set<Long> values) {
        return String.join(", ", values.stream().map(String::valueOf).toList());
    }

    public static boolean validCitation(JsonNode citation, String chunkText) {
        if (citation == null || chunkText == null) return false;
        int start = citation.path("startOffset").asInt(-1), end = citation.path("endOffset").asInt(-1);
        return start >= 0 && end >= start && end <= chunkText.length()
                && chunkText.substring(start, end).equals(citation.path("quote").asText());
    }

    private static int quoteEnd(String text, int max) {
        if (text.length() <= max) return text.length();
        int end = text.lastIndexOf("\n\n", max);
        if (end < max / 2) end = text.lastIndexOf(". ", max);
        if (end < max / 2) end = text.lastIndexOf(' ', max);
        if (end < 1) end = max;
        else if (text.charAt(end) == '.') end++;
        return end;
    }
}
