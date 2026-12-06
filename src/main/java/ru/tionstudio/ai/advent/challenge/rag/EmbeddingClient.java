package ru.tionstudio.ai.advent.challenge.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

/** OpenAI-compatible embedding endpoint with max-absolute-value normalization. */
public final class EmbeddingClient {
    public record Result(float[][] vectors, int requests, long tokens, boolean exactTokens) { }
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();

    public Result embed(String baseUrl, String apiKey, String model, List<String> input,
                        int batchSize, int timeoutSeconds) throws IOException, InterruptedException {
        if (input.isEmpty()) return new Result(new float[0][], 0, 0, true);
        float[][] vectors = new float[input.size()][];
        long tokens = 0;
        int requests = 0;
        boolean exact = true;
        int batch = Math.max(1, Math.min(batchSize, 128));
        for (int start = 0; start < input.size(); start += batch) {
            int end = Math.min(input.size(), start + batch);
            ObjectNode body = MAPPER.createObjectNode();
            body.put("model", model);
            ArrayNode values = body.putArray("input");
            for (int i = start; i < end; i++) values.add(input.get(i));
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl.replaceAll("/+$", "") + "/embeddings"))
                    .version(HttpClient.Version.HTTP_1_1)
                    .timeout(Duration.ofSeconds(Math.max(5, timeoutSeconds)))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
            if (apiKey != null && !apiKey.isBlank()) builder.header("Authorization", "Bearer " + apiKey);
            HttpResponse<String> response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            requests++;
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IOException("Embedding API HTTP " + response.statusCode() + ": " + response.body());
            }
            JsonNode root = MAPPER.readTree(response.body());
            JsonNode data = root.path("data");
            if (!data.isArray() || data.size() != end - start) {
                throw new IOException("Embedding API вернул " + data.size() + " векторов вместо " + (end - start));
            }
            boolean[] received = new boolean[end - start];
            for (int offset = 0; offset < data.size(); offset++) {
                JsonNode item = data.get(offset);
                int index = item.path("index").asInt(offset);
                if (index < 0 || index >= end - start) throw new IOException("Некорректный локальный index embedding-ответа: " + index);
                if (received[index]) throw new IOException("Повторный index embedding-ответа: " + index);
                received[index] = true;
                int globalIndex = start + index;
                JsonNode embedding = item.path("embedding");
                if (!embedding.isArray() || embedding.isEmpty()) throw new IOException("Пустой embedding для чанка " + globalIndex);
                float[] vector = new float[embedding.size()];
                float max = 0;
                for (int i = 0; i < vector.length; i++) {
                    vector[i] = embedding.path(i).floatValue();
                    max = Math.max(max, Math.abs(vector[i]));
                }
                if (max == 0 || !Float.isFinite(max)) throw new IOException("Нулевой или некорректный embedding для чанка " + globalIndex);
                for (int i = 0; i < vector.length; i++) vector[i] /= max;
                if (vectors[globalIndex] != null && vectors[globalIndex].length != vector.length) {
                    throw new IOException("Размерность embedding меняется между батчами");
                }
                vectors[globalIndex] = vector;
            }
            for (boolean present : received) if (!present) throw new IOException("Embedding API вернул дубликат или неполный набор индексов");
            JsonNode usage = root.path("usage");
            if (usage.path("total_tokens").isNumber()) tokens += usage.path("total_tokens").asLong();
            else if (usage.path("prompt_tokens").isNumber()) tokens += usage.path("prompt_tokens").asLong();
            else {
                exact = false;
                for (int i = start; i < end; i++) tokens += Math.max(1, input.get(i).length() / 4);
            }
        }
        return new Result(vectors, requests, tokens, exact);
    }

    public static byte[] bytes(float[] vector) {
        ByteBuffer buffer = ByteBuffer.allocate(vector.length * Float.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : vector) buffer.putFloat(value);
        return buffer.array();
    }

    public static float[] floats(byte[] bytes) {
        if (bytes == null || bytes.length % Float.BYTES != 0) throw new IllegalArgumentException("Некорректный BLOB вектора");
        ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        float[] vector = new float[bytes.length / Float.BYTES];
        for (int i = 0; i < vector.length; i++) vector[i] = buffer.getFloat();
        return vector;
    }

    public static double cosine(float[] a, float[] b) {
        if (a.length != b.length) throw new IllegalArgumentException("Несовместимая размерность векторов");
        double dot = 0, aa = 0, bb = 0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            aa += (double) a[i] * a[i];
            bb += (double) b[i] * b[i];
        }
        return aa == 0 || bb == 0 ? 0 : dot / Math.sqrt(aa * bb);
    }
}
