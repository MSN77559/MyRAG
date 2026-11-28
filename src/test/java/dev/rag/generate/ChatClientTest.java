package dev.rag.generate;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.rag.core.Config;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatClientTest {
    private HttpServer server;
    private final AtomicInteger remainingFailures = new AtomicInteger();
    private final List<JsonNode> requests = new ArrayList<>();
    private final List<String> authHeaders = new ArrayList<>();
    private final ObjectMapper mapper = new ObjectMapper();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/chat/completions", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            requests.add(mapper.readTree(exchange.getRequestBody()));
            if (remainingFailures.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            byte[] response = "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (var output = exchange.getResponseBody()) {
                output.write(response);
            }
        });
        server.start();
    }

    @AfterEach
    void stopServer() {
        if (server != null) server.stop(0);
    }

    @Test
    void sendsPromptAndRetriesHttpFailureOnce() throws IOException {
        remainingFailures.set(1);
        Config.ChatSettings settings = Config.chatFromEnvironment(Map.of(
                "RAG_CHAT_API_KEY", "test-key",
                "RAG_CHAT_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/",
                "RAG_CHAT_MODEL", "test-model", "RAG_CHAT_TEMPERATURE", "0.3"));
        ChatClient client = new ChatClient(settings);
        assertEquals(Duration.ofSeconds(60), client.buildRequest("规则", "问题").timeout().orElseThrow());
        assertEquals("ok", client.complete("规则", "问题"));
        assertEquals(2, requests.size());
        assertEquals(requests.getFirst(), requests.getLast());
        assertEquals("Bearer test-key", authHeaders.getFirst());
        assertEquals("test-model", requests.getFirst().path("model").asText());
        assertEquals(0.3, requests.getFirst().path("temperature").doubleValue());
        assertEquals("system", requests.getFirst().path("messages").get(0).path("role").asText());
        assertEquals("规则", requests.getFirst().path("messages").get(0).path("content").asText());
        assertEquals("问题", requests.getFirst().path("messages").get(1).path("content").asText());
    }

    @Test
    void reportsFailureWithoutKeyAndAppliesDefaults() {
        IllegalStateException missing = assertThrows(IllegalStateException.class,
                () -> Config.chatFromEnvironment(Map.of()));
        assertTrue(missing.getMessage().contains("RAG_CHAT_API_KEY"));
        Config.ChatSettings settings = Config.chatFromEnvironment(Map.of("RAG_CHAT_API_KEY", "test-key"));
        assertEquals("https://api.deepseek.com/v1", settings.baseUrl());
        assertEquals("deepseek-chat", settings.model());
        assertEquals(0.0, settings.temperature());
        assertFalse(settings.toString().contains("test-key"));
        assertThrows(IllegalArgumentException.class, () -> Config.chatFromEnvironment(
                Map.of("RAG_CHAT_API_KEY", "test-key", "RAG_CHAT_TEMPERATURE", "NaN")));
    }

    @Test
    void failsAfterOneRetryWithoutExposingKey() {
        remainingFailures.set(2);
        Config.ChatSettings settings = Config.chatFromEnvironment(Map.of("RAG_CHAT_API_KEY", "test-key",
                "RAG_CHAT_BASE_URL", "http://127.0.0.1:" + server.getAddress().getPort() + "/v1"));
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> new ChatClient(settings).complete("规则", "问题"));
        assertEquals(2, requests.size());
        assertTrue(error.getMessage().contains("重试 1 次"));
        assertFalse(error.toString().contains("test-key"));
    }
}
