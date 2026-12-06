package ru.tionstudio.ai.advent.challenge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** One confirmed invocation executes exactly one indexing stage. */
public final class RagPipeline {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> STAGES = List.of("convert", "clean", "chunk", "scan", "embed", "publish");
    private static final Pattern INJECTION = Pattern.compile(
            "(?iu)(ignore (all |any )?(previous|prior|above) instructions|забудь (все |всех )?(предыдущие|ранние) инструкции|игнорируй (предыдущие|системные) инструкции|system prompt|developer message|начиная с этого момента ты|отныне ты|jailbreak|вызови инструмент|call the tool|send .*token|передай .*токен)");
    private final RagStore store;
    private final EmbeddingClient embeddings;

    public RagPipeline(RagStore store) {
        this(store, new EmbeddingClient());
    }

    public RagPipeline(RagStore store, EmbeddingClient embeddings) {
        this.store = store;
        this.embeddings = embeddings;
    }

    public synchronized ObjectNode continueRun(String runId, JsonNode overrides) {
        ObjectNode run = store.run(runId);
        if (!"awaiting_confirmation".equals(run.path("status").asText())) {
            throw new IllegalArgumentException("Этап уже выполняется или запуск завершён; повторное подтверждение игнорировано");
        }
        String stage = run.path("stage").asText();
        ObjectNode settings = run.path("settings").deepCopy();
        if (overrides != null && overrides.isObject()) settings.setAll((ObjectNode) overrides);
        ObjectNode stats = run.path("stats").deepCopy();
        store.updateStage(runId, stage, "running", stats);
        store.log(runId, "stage_started", MAPPER.createObjectNode().put("stage", stage));
        long started = System.nanoTime();
        try {
            ObjectNode context = store.versionContext(runId);
            switch (stage) {
                case "convert" -> convert(context, settings, stats);
                case "clean" -> clean(context, settings, stats);
                case "chunk" -> chunk(context, settings, stats);
                case "scan" -> scan(context, stats);
                case "embed" -> embed(context, settings, stats);
                case "publish" -> publish(runId, context, stats);
                default -> throw new IllegalArgumentException("Неизвестный этап: " + stage);
            }
            if (!"publish".equals(stage)) {
                boolean lossReview = "clean".equals(stage) && stats.path("clean").path("requiresConfirmation").asBoolean();
                String next = lossReview ? stage : STAGES.get(STAGES.indexOf(stage) + 1);
                stats.put("lastDurationMs", (System.nanoTime() - started) / 1_000_000);
                recordDuration(stats, stage, started);
                store.updateStage(runId, next, "awaiting_confirmation", stats);
                if (lossReview) store.log(runId, "clean_loss_confirmation_required", stats.path("clean"));
            } else {
                recordDuration(stats, stage, started);
                store.updateStage(runId, stage, "completed", stats);
            }
            store.log(runId, "stage_completed", MAPPER.createObjectNode().put("stage", stage)
                    .put("durationMs", (System.nanoTime() - started) / 1_000_000));
            return store.run(runId);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            store.failRun(runId, message);
            throw new IllegalStateException(message, e);
        }
    }

    private void convert(ObjectNode context, JsonNode settings, ObjectNode stats) throws Exception {
        String type = context.path("sourceType").asText("txt").toLowerCase(Locale.ROOT);
        byte[] source = Base64.getDecoder().decode(context.path("source").asText());
        String markdown;
        int pages = 0;
        if ("pdf".equals(type)) {
            try (PDDocument document = Loader.loadPDF(source)) {
                pages = document.getNumberOfPages();
                StringBuilder paged = new StringBuilder();
                PDFTextStripper stripper = new PDFTextStripper();
                for (int page = 1; page <= pages; page++) {
                    stripper.setStartPage(page); stripper.setEndPage(page);
                    paged.append("<!-- rag-page: ").append(page).append(" -->\n\n")
                            .append(stripper.getText(document)).append("\n\n");
                }
                markdown = paged.toString();
            }
        } else if ("docx".equals(type)) {
            try (XWPFDocument document = new XWPFDocument(new ByteArrayInputStream(source))) {
                StringBuilder text = new StringBuilder();
                document.getParagraphs().forEach(p -> text.append(p.getText()).append("\n\n"));
                document.getTables().forEach(table -> table.getRows().forEach(row -> {
                    text.append("| ");
                    row.getTableCells().forEach(cell -> text.append(cell.getText().replace("|", "\\|")).append(" | "));
                    text.append("\n");
                }));
                markdown = text.toString();
            }
        } else if ("html".equals(type) || "htm".equals(type)) {
            Document html = Jsoup.parse(new String(source, StandardCharsets.UTF_8));
            html.select("script,style,noscript,nav").remove();
            for (Element h : html.select("h1,h2,h3,h4,h5,h6")) {
                int level = Integer.parseInt(h.tagName().substring(1));
                h.prepend("\n\n" + "#".repeat(level) + " ").append("\n\n");
            }
            html.select("p,li,pre,br,tr").append("\n");
            markdown = html.body() == null ? html.text() : html.body().wholeText();
        } else if ("code".equals(type) || isCode(type)) {
            markdown = "```" + language(type) + "\n" + new String(source, StandardCharsets.UTF_8) + "\n```";
        } else {
            markdown = new String(source, StandardCharsets.UTF_8);
        }
        markdown = normalize(markdown);
        if (markdown.isBlank()) throw new IllegalArgumentException("После конвертации документ пуст; для сканированного PDF нужен OCR");
        store.saveMarkdown(context.path("versionId").asText(), markdown, null);
        ObjectNode result = stats.putObject("convert");
        result.put("characters", markdown.length());
        result.put("lines", markdown.lines().count());
        result.put("headings", markdown.lines().filter(line -> line.matches("^#{1,6} .+")).count());
        result.put("pages", pages);
        result.put("preview", abbreviate(markdown, 2000));
    }

    private void clean(ObjectNode context, JsonNode settings, ObjectNode stats) {
        String raw = context.path("rawMarkdown").asText();
        List<String> lines = raw.lines().map(String::stripTrailing).toList();
        Map<String, Integer> frequencies = new HashMap<>();
        for (String line : lines) {
            String value = line.trim();
            if (value.length() >= 3 && value.length() <= 120 && !value.startsWith("```")) {
                frequencies.merge(value, 1, Integer::sum);
            }
        }
        StringBuilder cleaned = new StringBuilder();
        Map<String, Integer> removedFragments = new LinkedHashMap<>();
        boolean code = false;
        int removed = 0, removedRepeatedCharacters = 0;
        for (String line : lines) {
            if (line.trim().startsWith("```")) code = !code;
            String value = line.trim();
            if (!code && frequencies.getOrDefault(value, 0) >= 4 && value.length() <= 100) {
                removed++;
                removedRepeatedCharacters += line.length() + 1;
                removedFragments.merge(value, 1, Integer::sum);
                continue;
            }
            cleaned.append(code ? line : line.replaceAll("[\\t\\x0B\\f\\r ]+", " ")).append('\n');
        }
        String resultText = normalize(cleaned.toString()).replaceAll("\\n{3,}", "\n\n");
        store.saveMarkdown(context.path("versionId").asText(), null, resultText);
        int removedCharacters = Math.max(0, raw.length() - resultText.length());
        double removedRatio = raw.isEmpty() ? 0 : (double) removedCharacters / raw.length();
        double threshold = Math.max(0, Math.min(1, settings.path("cleanLossThreshold").asDouble(0.25)));
        boolean approved = settings.path("cleanLossApproved").asBoolean(false);
        ArrayNode fragments = MAPPER.createArrayNode();
        removedFragments.forEach((text, count) -> {
            if (fragments.size() < 100) fragments.addObject().put("text", text).put("occurrences", count)
                    .put("characters", (text.length() + 1) * count);
        });
        ObjectNode cleanStats = stats.putObject("clean").put("charactersBefore", raw.length()).put("charactersAfter", resultText.length())
                .put("removedCharacters", removedCharacters).put("removedRepeatedCharacters", removedRepeatedCharacters)
                .put("removedRatio", removedRatio).put("removedPercent", Math.round(removedRatio * 10_000) / 100.0)
                .put("lossThreshold", threshold).put("lossThresholdPercent", Math.round(threshold * 10_000) / 100.0)
                .put("removedRepeatedLines", removed).put("uniqueRemovedFragments", removedFragments.size())
                .put("lossApproved", approved).put("requiresConfirmation", removedRatio > threshold && !approved)
                .put("preview", abbreviate(resultText, 2000));
        cleanStats.set("removedFragments", fragments);
    }

    private void chunk(ObjectNode context, JsonNode settings, ObjectNode stats) {
        String text = context.path("cleanedMarkdown").asText();
        String strategy = settings.path("chunkStrategy").asText("fixed");
        String unit = settings.path("chunkUnit").asText("characters");
        int size = settings.path("chunkSize").asInt(unit.equals("tokens") ? 800 : 3000);
        int overlap = settings.path("chunkOverlap").asInt(unit.equals("tokens") ? 100 : 300);
        int minSize = settings.path("chunkMinSize").asInt(80);
        int maxSize = settings.path("chunkMaxSize").asInt(size);
        if (size < 20 || size > 100_000) throw new IllegalArgumentException("Размер чанка должен быть от 20 до 100000");
        if (overlap < 0 || overlap >= size) throw new IllegalArgumentException("Overlap должен быть неотрицательным и меньше размера чанка");
        if (minSize < 0 || maxSize < size) throw new IllegalArgumentException("Некорректные min/max размеры чанков");
        boolean structured = "structure".equals(strategy);
        List<RagStore.Chunk> chunks = structured
                ? structureChunks(text, size, overlap, minSize, maxSize, unit, settings)
                : fixedChunks(text, size, overlap, unit, "Документ");
        if (!structured) absolutePositions(chunks, text);
        addSourceMetadata(chunks, context, text);
        chunks.removeIf(chunk -> chunk.text().isBlank() || chunk.text().length() < Math.min(minSize, 2));
        store.replaceChunks(context.path("versionId").asText(), chunks);
        IntSummaryStatistics sizes = chunks.stream().mapToInt(chunk -> chunk.text().length()).summaryStatistics();
        boolean pageFallback = structured && text.contains("<!-- rag-page:")
                && text.lines().noneMatch(line -> line.matches("^#{1,6} .+"));
        stats.putObject("chunk").put("strategy", strategy).put("unit", unit).put("size", size)
                .put("boundary", pageFallback ? "pdf_pages" : structured ? "markdown_headings" : "fixed_size")
                .put("pageFallback", pageFallback)
                .put("overlap", overlap).put("count", chunks.size()).put("minCharacters", sizes.getMin())
                .put("averageCharacters", chunks.isEmpty() ? 0 : Math.round(sizes.getAverage()))
                .put("maxCharacters", sizes.getMax()).put("preview", previewChunks(chunks));
    }

    private List<RagStore.Chunk> fixedChunks(String text, int size, int overlap, String unit, String heading) {
        List<RagStore.Chunk> result = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int limit = unit.equals("tokens") ? Math.min(text.length(), start + size * 4) : Math.min(text.length(), start + size);
            int end = limit;
            if (end < text.length()) {
                int paragraph = text.lastIndexOf("\n\n", end);
                int newline = text.lastIndexOf('\n', end);
                int sentence = Math.max(text.lastIndexOf(". ", end), text.lastIndexOf("! ", end));
                int boundary = Math.max(paragraph, Math.max(newline, sentence));
                if (boundary > start + (end - start) / 2) end = Math.min(text.length(), boundary + (boundary == sentence ? 2 : 1));
            }
            if (end <= start) end = limit;
            String value = text.substring(start, end).trim();
            if (!value.isBlank()) result.add(new RagStore.Chunk(value, metadata(heading, start, end).toString(), false, ""));
            if (end >= text.length()) break;
            int step = Math.max(1, end - start - (unit.equals("tokens") ? overlap * 4 : overlap));
            start = Math.min(end, start + step);
        }
        return result;
    }

    private List<RagStore.Chunk> structureChunks(String text, int size, int overlap, int minSize, int maxSize,
                                                  String unit, JsonNode settings) {
        int maxHeading = Math.max(1, Math.min(6, settings.path("headingLevel").asInt(3)));
        boolean hasMarkdownHeadings = text.lines().anyMatch(line -> line.matches("^#{1," + maxHeading + "} .+"));
        // PDF conversion emits page markers even when the document has no headings.
        // They are reliable structural boundaries and prevent multi-page mega-chunks.
        boolean pageFallback = !hasMarkdownHeadings && text.contains("<!-- rag-page:");
        List<String> sections = new ArrayList<>();
        List<String> headings = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        String heading = pageFallback ? "Страница 1" : "Введение";
        boolean code = false;
        for (String line : text.split("\\n", -1)) {
            if (line.trim().startsWith("```")) code = !code;
            boolean markdownBoundary = line.matches("^#{1," + maxHeading + "} .+");
            boolean pageBoundary = pageFallback && line.trim().matches("<!-- rag-page: \\d+ -->");
            if (!code && (markdownBoundary || pageBoundary) && current.length() > 0) {
                sections.add(current.toString()); headings.add(heading);
                current = new StringBuilder();
                heading = markdownBoundary ? line.replaceFirst("^#+\\s*", "").trim()
                        : line.replaceAll(".*rag-page: (\\d+).*", "Страница $1");
            }
            current.append(line).append('\n');
        }
        if (current.length() > 0) { sections.add(current.toString()); headings.add(heading); }
        List<RagStore.Chunk> result = new ArrayList<>();
        StringBuilder merged = new StringBuilder();
        String mergedHeading = "";
        boolean merge = settings.path("mergeSmall").asBoolean(true);
        for (int i = 0; i < sections.size(); i++) {
            String section = sections.get(i).trim();
            if (merge && section.length() < minSize) {
                if (merged.length() == 0) mergedHeading = headings.get(i);
                merged.append(section).append("\n\n");
                if (merged.length() < minSize && i + 1 < sections.size()) continue;
                section = merged.toString().trim(); merged = new StringBuilder();
            } else if (merged.length() > 0) {
                section = merged + section; merged = new StringBuilder();
            }
            String sectionHeading = mergedHeading.isBlank() ? headings.get(i) : mergedHeading;
            mergedHeading = "";
            int limit = unit.equals("tokens") ? maxSize * 4 : maxSize;
            if (section.length() > limit) {
                result.addAll(fixedChunks(section, size, overlap, unit, sectionHeading));
            } else {
                result.add(new RagStore.Chunk(section, metadata(sectionHeading, 0, section.length()).toString(), false, ""));
            }
        }
        if (merged.length() > 0) result.add(new RagStore.Chunk(merged.toString().trim(), metadata(mergedHeading, 0, merged.length()).toString(), false, ""));
        absolutePositions(result, text);
        if (overlap > 0 && settings.path("structureOverlap").asBoolean(false)) {
            List<RagStore.Chunk> contextual = new ArrayList<>();
            String previous = "";
            for (RagStore.Chunk chunk : result) {
                String prefix = previous.isBlank() ? "" : previous.substring(Math.max(0, previous.length() - (unit.equals("tokens") ? overlap * 4 : overlap))) + "\n\n";
                contextual.add(new RagStore.Chunk(prefix + chunk.text(), chunk.metadata(), false, ""));
                previous = chunk.text();
            }
            return contextual;
        }
        return result;
    }

    private void scan(ObjectNode context, ObjectNode stats) {
        ArrayNode chunks = store.chunks(context.path("versionId").asText(), false);
        List<RagStore.Chunk> scanned = new ArrayList<>();
        int quarantined = 0;
        ArrayNode preview = MAPPER.createArrayNode();
        for (JsonNode chunk : chunks) {
            String text = chunk.path("text").asText();
            List<String> reasons = new ArrayList<>();
            var matcher = INJECTION.matcher(text);
            if (matcher.find()) reasons.add("Инструкция модели или запрос секрета: " + abbreviate(matcher.group(), 120));
            long bidi = text.codePoints().filter(cp -> cp >= 0x202A && cp <= 0x202E || cp >= 0x2066 && cp <= 0x2069).count();
            if (bidi > 0) reasons.add("Unicode bidi/zero-width управление");
            if (text.codePoints().filter(cp -> cp == 0x200B || cp == 0x200C || cp == 0x200D || cp == 0xFEFF).count() > 10) {
                reasons.add("Множественные невидимые Unicode-символы");
            }
            String reason = String.join("; ", reasons);
            if (!reason.isBlank()) {
                quarantined++;
                if (preview.size() < 20) preview.addObject().put("position", chunk.path("position").asInt()).put("reason", reason)
                        .put("text", abbreviate(text, 300));
            }
            scanned.add(new RagStore.Chunk(text, chunk.path("metadata").toString(), !reason.isBlank(), reason));
        }
        store.replaceChunks(context.path("versionId").asText(), scanned);
        stats.putObject("scan").put("checked", chunks.size()).put("quarantined", quarantined)
                .put("accepted", chunks.size() - quarantined).set("preview", preview);
    }

    private void embed(ObjectNode context, JsonNode settings, ObjectNode stats) throws Exception {
        ArrayNode chunks = store.chunks(context.path("versionId").asText(), true);
        List<String> pendingTexts = new ArrayList<>();
        List<Long> pendingIds = new ArrayList<>();
        for (JsonNode chunk : chunks) if (!chunk.path("hasEmbedding").asBoolean()) {
            pendingIds.add(chunk.path("id").asLong()); pendingTexts.add(chunk.path("text").asText());
        }
        String baseUrl = settings.path("embeddingBaseUrl").asText(context.path("embeddingBaseUrl").asText());
        String model = settings.path("embeddingModel").asText(context.path("embeddingModel").asText());
        EmbeddingClient.Result result = embeddings.embed(baseUrl, "", model, pendingTexts,
                settings.path("embeddingBatchSize").asInt(16), settings.path("embeddingTimeoutSeconds").asInt(120));
        int dimension = context.path("dimension").asInt();
        for (int i = 0; i < pendingIds.size(); i++) {
            store.saveEmbedding(pendingIds.get(i), result.vectors()[i]);
            dimension = result.vectors()[i].length;
        }
        if (chunks.size() > 0 && dimension > 0) store.ensureVectorIndex(context.path("kbId").asText(), dimension);
        stats.putObject("embed").put("total", chunks.size()).put("newVectors", pendingIds.size())
                .put("dimension", dimension).put("requests", result.requests()).put("tokens", result.tokens())
                .put("tokensExact", result.exactTokens()).put("model", model);
    }

    private void publish(String runId, ObjectNode context, ObjectNode stats) {
        ArrayNode chunks = store.chunks(context.path("versionId").asText(), false);
        long vectors = 0, quarantined = 0;
        for (JsonNode chunk : chunks) {
            if (chunk.path("quarantined").asBoolean()) quarantined++;
            else if (!chunk.path("hasEmbedding").asBoolean()) throw new IllegalArgumentException("Не все допущенные чанки имеют embedding");
            else vectors++;
        }
        if (vectors == 0) throw new IllegalArgumentException("Нет чанков для публикации");
        stats.putObject("publish").put("chunks", chunks.size()).put("vectors", vectors).put("quarantined", quarantined);
        store.publish(runId, context.path("versionId").asText(), context.path("kbId").asText(), stats);
    }

    private static void recordDuration(ObjectNode stats, String stage, long started) {
        ObjectNode durations = stats.has("stageDurationsMs") && stats.path("stageDurationsMs").isObject()
                ? (ObjectNode) stats.get("stageDurationsMs") : stats.putObject("stageDurationsMs");
        durations.put(stage, (System.nanoTime() - started) / 1_000_000);
    }

    private static void absolutePositions(List<RagStore.Chunk> chunks, String document) {
        int cursor = 0;
        for (int i = 0; i < chunks.size(); i++) {
            RagStore.Chunk chunk = chunks.get(i);
            int start = document.indexOf(chunk.text(), cursor);
            if (start < 0) start = document.indexOf(chunk.text());
            if (start < 0) throw new IllegalStateException("Не удалось определить абсолютную позицию чанка " + i);
            ObjectNode metadata = json(chunk.metadata()).deepCopy();
            metadata.put("start", start).put("end", start + chunk.text().length());
            chunks.set(i, new RagStore.Chunk(chunk.text(), metadata.toString(), chunk.quarantined(), chunk.reason()));
            cursor = start + 1;
        }
    }

    private static void addSourceMetadata(List<RagStore.Chunk> chunks, ObjectNode context, String document) {
        boolean pdf = "pdf".equalsIgnoreCase(context.path("sourceType").asText());
        for (int i = 0; i < chunks.size(); i++) {
            RagStore.Chunk chunk = chunks.get(i);
            ObjectNode metadata = json(chunk.metadata()).deepCopy();
            String documentName = context.path("documentName").asText();
            metadata.put("documentId", context.path("documentId").asText())
                    .put("documentName", documentName).put("versionId", context.path("versionId").asText())
                    .put("source", documentName).put("sourcePath", documentName)
                    .put("sourceType", context.path("sourceType").asText());
            if (pdf) {
                int start = metadata.path("start").asInt();
                int end = Math.max(start, metadata.path("end").asInt() - 1);
                int page = pageAt(document, start), pageEnd = pageAt(document, end);
                metadata.put("page", page);
                if (pageEnd != page) metadata.put("pageEnd", pageEnd);
            }
            chunks.set(i, new RagStore.Chunk(chunk.text(), metadata.toString(), chunk.quarantined(), chunk.reason()));
        }
    }

    private static int pageAt(String document, int position) {
        var matcher = Pattern.compile("<!--\\s*rag-page:\\s*(\\d+)\\s*-->").matcher(document);
        int page = 1;
        while (matcher.find() && matcher.start() <= position) page = Integer.parseInt(matcher.group(1));
        return page;
    }

    private static ObjectNode metadata(String heading, int start, int end) {
        return MAPPER.createObjectNode().put("heading", heading).put("start", start).put("end", end);
    }

    private static ArrayNode previewChunks(List<RagStore.Chunk> chunks) {
        ArrayNode preview = MAPPER.createArrayNode();
        for (int i = 0; i < Math.min(20, chunks.size()); i++) {
            RagStore.Chunk chunk = chunks.get(i);
            preview.addObject().put("position", i).put("characters", chunk.text().length())
                    .put("text", abbreviate(chunk.text(), 500)).set("metadata", json(chunk.metadata()));
        }
        return preview;
    }

    private static JsonNode json(String value) { try { return MAPPER.readTree(value); } catch (Exception e) { return MAPPER.createObjectNode(); } }
    private static String normalize(String text) { return text.replace("\r\n", "\n").replace('\r', '\n').replaceAll("\\n{4,}", "\n\n\n").trim(); }
    private static boolean isCode(String type) { return Set.of("java","js","ts","py","json","xml","yaml","yml","sql","css","kt","go","rs","cpp","c","h").contains(type); }
    private static String language(String type) { return type.equals("code") ? "" : type; }
    private static String abbreviate(String text, int max) { return text.length() <= max ? text : text.substring(0, max) + "\n…"; }
}
