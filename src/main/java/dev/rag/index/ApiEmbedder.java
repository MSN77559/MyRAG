package dev.rag.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

public final class ApiEmbedder implements Embedder {
    private static final int BATCH_SIZE = 32;
    private static final int MAX_LENGTH = 6000;
    private final URI endpoint;
    private final String apiKey;
    private final String model;
    private final HttpClient client;
    private final Sleeper sleeper;
    private final ObjectMapper mapper = new ObjectMapper();

    public static ApiEmbedder fromEnvironment() {
        // 先检查密钥，使缺少密钥时始终能得到明确的配置提示。
        String key = requiredEnvironment("RAG_EMBED_API_KEY");
        String base = requiredEnvironment("RAG_EMBED_BASE_URL");
        String model = requiredEnvironment("RAG_EMBED_MODEL");
        return new ApiEmbedder(base, key, model, HttpClient.newHttpClient(), Thread::sleep);
    }

    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("请设置环境变量 " + name);
        }
        return value.strip();
    }

    ApiEmbedder(String baseUrl, String apiKey, String model, HttpClient client, Sleeper sleeper) {
        String base = Objects.requireNonNull(baseUrl, "baseUrl").strip();
        if (base.isEmpty() || apiKey == null || apiKey.isBlank() || model == null || model.isBlank()) {
            throw new IllegalArgumentException("embedding 地址、密钥和模型不能为空");
        }
        this.endpoint = URI.create(base.replaceAll("/+$", "") + "/embeddings");
        this.apiKey = apiKey;
        this.model = model;
        this.client = Objects.requireNonNull(client, "client");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
    }

    @Override
    public float[] embed(String text) {
        return embedBatch(List.of(text)).getFirst();
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        Objects.requireNonNull(texts, "texts");
        List<float[]> result = new ArrayList<>(texts.size());
        for (int start = 0; start < texts.size(); start += BATCH_SIZE) {
            int end = Math.min(start + BATCH_SIZE, texts.size());
            result.addAll(requestWithRetry(texts.subList(start, end)));
        }
        return result;
    }

    private List<float[]> requestWithRetry(List<String> texts) {
        IOException last = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (attempt > 0) {
                try {
                    sleeper.sleep(attempt * 1000L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("embedding 重试被中断", e);
                }
            }
            try {
                return request(texts);
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("embedding 请求被中断", e);
            }
        }
        throw new IllegalStateException("embedding 请求失败，重试 2 次后仍未成功", last);
    }

    private List<float[]> request(List<String> texts) throws IOException, InterruptedException {
        ObjectNode body = mapper.createObjectNode().put("model", model);
        ArrayNode input = body.putArray("input");
        for (String text : texts) {
            Objects.requireNonNull(text, "text");
            int end = Math.min(text.length(), MAX_LENGTH);
            // 截断不能拆开代理对，否则发送的文本会出现损坏字符。
            if (end < text.length() && end > 0 && Character.isHighSurrogate(text.charAt(end - 1))
                    && Character.isLowSurrogate(text.charAt(end))) {
                end--;
            }
            input.add(text.substring(0, end));
        }
        HttpRequest request = HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = client.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("embedding 服务返回 HTTP " + response.statusCode());
        }
        JsonNode payload = mapper.readTree(response.body());
        if (payload == null) {
            throw new IOException("embedding 响应为空");
        }
        JsonNode data = payload.path("data");
        if (!data.isArray() || data.size() != texts.size()) {
            throw new IOException("embedding 响应数量与请求不一致");
        }
        float[][] ordered = new float[texts.size()][];
        int dimension = -1;
        for (JsonNode item : data) {
            JsonNode indexNode = item.path("index");
            if (!indexNode.isIntegralNumber() || !indexNode.canConvertToInt()) {
                throw new IOException("embedding 响应缺少有效 index");
            }
            int index = indexNode.intValue();
            JsonNode vectorNode = item.path("embedding");
            if (index < 0 || index >= ordered.length || ordered[index] != null
                    || !vectorNode.isArray() || vectorNode.isEmpty()) {
                throw new IOException("embedding 响应索引或向量无效");
            }
            if (dimension == -1) {
                dimension = vectorNode.size();
            } else if (dimension != vectorNode.size()) {
                throw new IOException("embedding 响应维度不一致");
            }
            float[] vector = new float[vectorNode.size()];
            double normSquared = 0;
            for (int i = 0; i < vector.length; i++) {
                JsonNode value = vectorNode.get(i);
                if (!value.isNumber()) {
                    throw new IOException("embedding 响应包含非数字");
                }
                vector[i] = value.floatValue();
                if (!Float.isFinite(vector[i])) {
                    throw new IOException("embedding 响应包含非有限数值");
                }
                normSquared += (double) vector[i] * vector[i];
            }
            if (normSquared == 0 || !Double.isFinite(normSquared)) {
                throw new IOException("embedding 向量无法归一化");
            }
            double norm = Math.sqrt(normSquared);
            for (int i = 0; i < vector.length; i++) {
                vector[i] = (float) (vector[i] / norm);
            }
            ordered[index] = vector;
        }
        return Arrays.asList(ordered);
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
