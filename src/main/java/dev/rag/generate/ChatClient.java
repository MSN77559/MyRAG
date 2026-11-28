package dev.rag.generate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.rag.core.Config;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Objects;

public final class ChatClient {
    private final Config.ChatSettings settings;
    private final HttpClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private final URI endpoint;

    public ChatClient(Config.ChatSettings settings) {
        this(settings, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(60)).build());
    }

    ChatClient(Config.ChatSettings settings, HttpClient client) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.client = Objects.requireNonNull(client, "client");
        this.endpoint = URI.create(settings.baseUrl().replaceAll("/+$", "") + "/chat/completions");
    }

    public String complete(String system, String user) {
        IOException last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return request(system, user);
            } catch (IOException e) {
                last = e;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("聊天请求被中断", e);
            }
        }
        throw new IllegalStateException("聊天请求失败，重试 1 次后仍未成功", last);
    }

    private String request(String system, String user) throws IOException, InterruptedException {
        HttpRequest request = buildRequest(system, user);
        HttpResponse<String> response = client.send(request,
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new IOException("聊天服务返回 HTTP " + response.statusCode());
        }
        JsonNode json = mapper.readTree(response.body());
        JsonNode content = json == null ? null : json.path("choices").path(0).path("message").path("content");
        if (content == null || !content.isTextual() || content.textValue().isBlank()) {
            throw new IOException("聊天服务响应缺少内容");
        }
        return content.textValue();
    }

    HttpRequest buildRequest(String system, String user) throws IOException {
        ObjectNode payload = mapper.createObjectNode().put("model", settings.model())
                .put("temperature", settings.temperature());
        ArrayNode messages = payload.putArray("messages");
        messages.addObject().put("role", "system").put("content", system);
        messages.addObject().put("role", "user").put("content", user);
        return HttpRequest.newBuilder(endpoint)
                .timeout(Duration.ofSeconds(60))
                .header("Authorization", "Bearer " + settings.apiKey())
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(payload), StandardCharsets.UTF_8))
                .build();
    }
}
