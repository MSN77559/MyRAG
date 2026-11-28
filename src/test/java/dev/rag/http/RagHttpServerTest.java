package dev.rag.http;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.rag.index.Embedder;
import dev.rag.index.RagService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagHttpServerTest {
    @TempDir
    Path tempRoot;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient client = HttpClient.newHttpClient();

    @Test
    void servesHealthAskEvalAndIsolatedDeduplicatedSessions() throws Exception {
        Path docs = tempRoot.resolve("docs");
        Files.createDirectories(docs);
        String data = "---\ncategory: Java\n---\n## 基础\n"
                + "### Alpha 基础\n" + "甲".repeat(70) + "\n"
                + "### Beta 基础\n" + "乙".repeat(70) + "\n"
                + "### Gamma 基础\n" + "丙".repeat(70) + "\n"
                + "### Delta 机制\n" + "丁".repeat(70) + "\n";
        Files.writeString(docs.resolve("sample.md"), data, StandardCharsets.UTF_8);
        Path eval = tempRoot.resolve("questions.jsonl");
        Files.writeString(eval, "{\"id\":\"q1\",\"q\":\"Alpha\",\"goldQuestion\":\"Alpha 基础\","
                + "\"tags\":[\"term\"],\"answerable\":true}\n", StandardCharsets.UTF_8);
        RagService rag = new RagService(docs, tempRoot.resolve("cache.jsonl"), new FakeEmbedder());
        AtomicInteger rewrites = new AtomicInteger();
        try (RagHttpServer server = new RagHttpServer(0, rag, (system, user) -> {
            if (system.contains("查询改写器")) {
                rewrites.incrementAndGet();
                assertTrue(user.contains("【上一轮问题】"));
                return "Delta 详细机制是什么";
            }
            return "{\"answer\":\"这个答案来自给定资料并且可引用[1]。\",\"keyPoints\":[\"资料要点[1]\"],"
                    + "\"citations\":[{\"marker\":\"[1]\",\"qid\":\"\",\"question\":\"\"}],"
                    + "\"followups\":[\"还有什么？\"],\"refused\":false}";
        }, eval)) {
            server.start();
            String base = "http://127.0.0.1:" + server.port();
            HttpResponse<String> page = get(base + "/");
            assertEquals(200, page.statusCode());
            assertEquals("text/html; charset=utf-8", page.headers().firstValue("Content-Type").orElse(""));
            try (var resource = RagHttpServer.class.getResourceAsStream("/web/index.html")) {
                assertTrue(resource != null, "Maven must package the single-page resource");
                assertEquals(new String(resource.readAllBytes(), StandardCharsets.UTF_8), page.body());
            }
            assertJson(post(base + "/", "{}"), 405);
            assertJson(get(base + "/missing"), 404);
            HttpResponse<String> healthResponse = get(base + "/api/health");
            assertJson(healthResponse, 200);
            JsonNode health = mapper.readTree(healthResponse.body());
            assertEquals("ok", health.path("status").asText());
            assertEquals(4, health.path("chunks").asInt());
            assertEquals(2, health.path("dimension").asInt());

            JsonNode single = postAsk(base, "Alpha", null);
            assertFalse(single.path("refused").asBoolean());
            assertTrue(single.path("rewritten").isNull());
            assertEquals(3, single.path("stats").path("selected").asInt());
            assertEquals("[1]", single.path("citations").get(0).path("marker").asText());
            assertEquals("Alpha 基础", single.path("citations").get(0).path("question").asText());
            assertTrue(single.path("check").path("markersValid").asBoolean());

            JsonNode first = postAsk(base, "Alpha", "session-1");
            assertTrue(first.path("rewritten").isNull());
            assertEquals(3, first.path("stats").path("selected").asInt());
            JsonNode next = postAsk(base, "它还有什么", "session-1");
            assertEquals("Delta 详细机制是什么", next.path("rewritten").asText());
            assertEquals(1, next.path("stats").path("selected").asInt());
            assertEquals("Delta 机制", next.path("citations").get(0).path("question").asText());
            assertEquals(1, rewrites.get());
            JsonNode exhausted = postAsk(base, "它呢", "session-1");
            assertTrue(exhausted.path("refused").asBoolean());
            assertEquals(0, exhausted.path("stats").path("selected").asInt());

            JsonNode other = postAsk(base, "它还有什么", "session-2");
            assertTrue(other.path("rewritten").isNull());
            assertEquals(3, other.path("stats").path("selected").asInt());
            assertEquals(2, rewrites.get());

            HttpResponse<String> evalResponse = get(base + "/api/eval");
            assertJson(evalResponse, 200);
            JsonNode metrics = mapper.readTree(evalResponse.body());
            assertEquals(1.0, metrics.path("recall1").asDouble());
            assertEquals(1.0, metrics.path("groups").path("term").path("recall5").asDouble());

            assertJson(get(base + "/api/missing"), 404);
            assertJson(get(base + "/api/ask"), 405);
            assertJson(post(base + "/api/ask", "{"), 400);
            assertJson(post(base + "/api/ask", "{\"question\":\"\"}"), 400);
        }
    }

    private JsonNode postAsk(String base, String question, String sessionId) throws Exception {
        ObjectNode body = mapper.createObjectNode().put("question", question);
        if (sessionId != null) body.put("sessionId", sessionId);
        HttpResponse<String> response = post(base + "/api/ask", mapper.writeValueAsString(body));
        assertJson(response, 200);
        return mapper.readTree(response.body());
    }

    private HttpResponse<String> get(String url) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String url, String body) throws IOException, InterruptedException {
        return client.send(HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private void assertJson(HttpResponse<String> response, int status) throws IOException {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("application/json; charset=utf-8", response.headers().firstValue("Content-Type").orElse(""));
        assertTrue(mapper.readTree(response.body()).isObject());
    }

    private static final class FakeEmbedder implements Embedder {
        @Override
        public float[] embed(String text) {
            return embedBatch(List.of(text)).getFirst();
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            return texts.stream().map(text -> text.contains("Delta")
                    ? new float[]{0, 1} : new float[]{1, 0}).toList();
        }
    }
}
