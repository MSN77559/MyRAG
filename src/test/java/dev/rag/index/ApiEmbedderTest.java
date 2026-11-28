package dev.rag.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApiEmbedderTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private final AtomicInteger failuresRemaining = new AtomicInteger();
    private final List<Long> delays = new ArrayList<>();
    private HttpServer server;
    private ApiEmbedder embedder;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            requests.add(request);
            if (failuresRemaining.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
                exchange.sendResponseHeaders(503, -1);
                exchange.close();
                return;
            }
            ObjectNode response = mapper.createObjectNode();
            ArrayNode data = response.putArray("data");
            for (int i = request.path("input").size() - 1; i >= 0; i--) {
                ObjectNode item = data.addObject().put("index", i);
                item.putArray("embedding").add(3).add(4);
            }
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        embedder = new ApiEmbedder("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/",
                "test-key", "test-model", HttpClient.newHttpClient(), delays::add);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void batchesTruncatesNormalizesAndRetries() {
        failuresRemaining.set(2);
        List<String> texts = new ArrayList<>();
        texts.add("中".repeat(5999) + "😀尾");
        for (int i = 1; i < 33; i++) {
            texts.add("文本" + i);
        }
        List<float[]> vectors = embedder.embedBatch(texts);
        assertEquals(33, vectors.size());
        assertEquals(4, requests.size());
        assertEquals(List.of(1000L, 2000L), delays);
        assertEquals("Bearer test-key", authHeaders.getFirst());
        assertEquals("test-model", requests.get(2).path("model").asText());
        assertEquals(32, requests.get(2).path("input").size());
        assertEquals(1, requests.get(3).path("input").size());
        assertEquals("中".repeat(5999), requests.get(2).path("input").get(0).asText());
        for (float[] vector : vectors) {
            assertArrayEquals(new float[]{0.6f, 0.8f}, vector, 0.00001f);
        }
    }

    @Test
    void reportsFailureAfterTwoRetriesWithoutLeakingKey() {
        failuresRemaining.set(3);
        IllegalStateException error = assertThrows(IllegalStateException.class, () -> embedder.embed("测试"));
        assertEquals(3, requests.size());
        assertEquals(List.of(1000L, 2000L), delays);
        assertTrue(error.getMessage().contains("重试 2 次"));
        assertTrue(!error.toString().contains("test-key"));
    }
}
