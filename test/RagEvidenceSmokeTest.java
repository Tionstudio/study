import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import ru.tionstudio.ai.advent.challenge.rag.RagEvidence;

/** Pure checks for source labels and verbatim, verifiable citations. */
public final class RagEvidenceSmokeTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static void main(String[] args) {
        ObjectNode result = RagEvidence.fromSources(sources());
        check(result.path("sources").size() == 1, "duplicate chunks are removed");
        check(result.path("citations").size() == 1, "one verified citation per source");
        ObjectNode source = (ObjectNode) result.path("sources").get(0);
        check(source.path("source").asText().equals("guide.pdf"), "source name");
        check(source.path("section").asText().equals("Оплата"), "section heading");
        check(source.path("chunkId").asLong() == 42, "chunk id");
        check(source.path("pageStart").asInt() == 3 && source.path("pageEnd").asInt() == 4, "page range");
        check(source.path("kbName").asText().equals("POS") && source.path("paragraphStart").asInt() == 7, "knowledge base and paragraph");
        check(source.path("text").asText().contains("точную формулировку"), "full chunk text available");
        ArrayNode rankedSources = sources();
        ObjectNode better = rankedSources.addObject().put("kbId", "pos").put("kbName", "POS").put("documentId", "other")
                .put("documentName", "other.md").put("version", 1).put("chunkId", 7).put("score", 0.95)
                .put("text", "Другой документ.");
        better.putObject("metadata").put("heading", "Возврат").put("paragraphStart", 2).put("paragraphEnd", 2);
        ObjectNode lessRelevant = rankedSources.addObject().put("kbId", "pos").put("kbName", "POS").put("documentId", "doc")
                .put("documentName", "guide.pdf").put("version", 2).put("chunkId", 43).put("score", 0.2)
                .put("text", "Менее релевантный фрагмент.");
        lessRelevant.putObject("metadata").put("heading", "Дополнение").put("paragraphStart", 99).put("paragraphEnd", 100);
        String answer = RagEvidence.appendDocumentList("Ответ.", RagEvidence.fromSources(rankedSources).path("sources"));
        check(answer.indexOf("other.md") < answer.indexOf("guide.pdf"), "documents sorted by relevance");
        check(answer.contains("абз. 2") && answer.contains("абз. 7") && answer.contains("### Документы"), "paragraphs in answer document list");
        check(!answer.contains("абз. 99") && !answer.contains("100"), "only the most relevant chunk provides paragraphs");
        ObjectNode citation = (ObjectNode) result.path("citations").get(0);
        String chunkText = "Первая часть. Вторая часть содержит точную формулировку.";
        check(citation.path("quote").asText().equals(chunkText), "verbatim quote");
        check(RagEvidence.validCitation(citation, chunkText), "offset verification");
        citation.put("quote", "Выдуманная цитата");
        check(!RagEvidence.validCitation(citation, chunkText), "forged quote rejected");
        check(RagEvidence.fromSources(MAPPER.createArrayNode()).path("citationStatus").asText().equals("not_applicable"), "no RAG evidence");
        check(RagEvidence.empty().path("sources").isEmpty() && RagEvidence.empty().path("citations").isEmpty(), "empty evidence");
        System.out.println("RagEvidenceSmokeTest: OK");
    }

    private static ArrayNode sources() {
        ArrayNode sources = MAPPER.createArrayNode();
        for (int i = 0; i < 2; i++) {
            ObjectNode source = sources.addObject().put("kbId", "pos").put("kbName", "POS")
                    .put("documentId", "doc").put("documentName", "guide.pdf")
                    .put("version", 2).put("chunkId", 42).put("score", 0.8)
                    .put("text", "Первая часть. Вторая часть содержит точную формулировку.");
            source.putObject("metadata").put("heading", "Оплата").put("versionId", "v2")
                    .put("pageStart", 3).put("pageEnd", 4).put("paragraphStart", 7).put("paragraphEnd", 8);
        }
        return sources;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
