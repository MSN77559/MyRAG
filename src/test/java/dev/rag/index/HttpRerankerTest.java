package dev.rag.index;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.rag.core.Config;
import org.junit.jupiter.api.Test;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class HttpRerankerTest {
    @Test void throwsAfterBothRequestsFail() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/rerank", exchange -> {
            calls.incrementAndGet();
            exchange.sendResponseHeaders(503, -1);
            exchange.close();
        });
        server.start();
        try {
            var settings = new Config.RerankSettings("http://127.0.0.1:" + server.getAddress().getPort(), "secret", "model", 20);
            assertThrows(java.io.IOException.class, () -> new HttpReranker(settings).rerank("问题", List.of("资料"), 1));
            assertEquals(2, calls.get());
        } finally { server.stop(0); }
    }

    @Test void postsExpectedJsonAndRetriesFailure() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var calls = new AtomicInteger();
        server.createContext("/rerank", exchange -> {
            var json = new ObjectMapper().readTree(exchange.getRequestBody());
            assertEquals("model", json.path("model").asText());
            assertEquals("问题", json.path("query").asText());
            assertEquals(1, json.path("top_n").asInt());
            assertEquals("资料", json.path("documents").get(0).asText());
            assertEquals("Bearer secret", exchange.getRequestHeaders().getFirst("Authorization"));
            boolean first = calls.getAndIncrement() == 0;
            byte[] body = (first ? "error" : "{\"results\":[{\"index\":0,\"relevance_score\":0.9}]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(first ? 500 : 200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            var settings = new Config.RerankSettings("http://127.0.0.1:" + server.getAddress().getPort(), "secret", "model", 20);
            assertEquals(List.of(new RerankHit(0, .9)), new HttpReranker(settings).rerank("问题", List.of("资料"), 1));
            assertEquals(2, calls.get());
        } finally { server.stop(0); }
    }
}
