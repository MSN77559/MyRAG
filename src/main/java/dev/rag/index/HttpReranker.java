package dev.rag.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.rag.core.Config;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

public final class HttpReranker implements Reranker {
    private final Config.RerankSettings settings;
    private final HttpClient client = HttpClient.newHttpClient();
    private final ObjectMapper mapper = new ObjectMapper();

    public HttpReranker(Config.RerankSettings settings) { this.settings = settings; }

    @Override public List<RerankHit> rerank(String query, List<String> documents, int topN) throws IOException {
        var body = mapper.createObjectNode().put("model", settings.model()).put("query", query).put("top_n", topN);
        var items = body.putArray("documents");
        documents.forEach(items::add);
        String base = settings.baseUrl().replaceAll("/+$", "");
        HttpRequest request = HttpRequest.newBuilder(URI.create(base + "/rerank"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + settings.apiKey())
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body))).build();
        IOException failure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
                if (response.statusCode() < 200 || response.statusCode() >= 300)
                    throw new IOException("rerank HTTP 状态码: " + response.statusCode());
                JsonNode root = mapper.readTree(response.body());
                if (root == null) throw new IOException("rerank 响应为空");
                JsonNode results = root.path("results");
                if (!results.isArray()) throw new IOException("rerank 响应缺少 results 数组");
                List<RerankHit> hits = new ArrayList<>();
                for (JsonNode item : results) {
                    if (!item.path("index").isIntegralNumber() || !item.path("relevance_score").isNumber())
                        throw new IOException("rerank 响应字段无效");
                    hits.add(new RerankHit(item.path("index").intValue(), item.path("relevance_score").doubleValue()));
                }
                return List.copyOf(hits);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("rerank 请求被中断", e);
            } catch (IOException e) { failure = e; }
        }
        throw new IOException("rerank 请求重试后仍失败", failure);
    }
}
