package dev.rag.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatCliTest {
    @TempDir
    Path tempRoot;

    @Test
    void runsThreeTurnsWithRewrittenHistoryAndExits() throws Exception {
        Path docs = tempRoot.resolve("data/docs/JavaGuide/docs");
        Files.createDirectories(docs);
        String data = "---\ncategory: Java\n---\n## 集合\n"
                + "### ArrayList 和 LinkedList 有什么区别\n" + "数组与链表的差异。".repeat(10) + "\n"
                + "### 说一说 ArrayList 的扩容机制吧\n" + "扩容时复制数组内容。".repeat(10) + "\n"
                + "### ArrayList 扩容后容量变化是什么\n" + "容量变化遵循数组扩容规则。".repeat(10) + "\n";
        Files.writeString(docs.resolve("sample.md"), data, StandardCharsets.UTF_8);

        ObjectMapper mapper = new ObjectMapper();
        List<String> rewritePrompts = new CopyOnWriteArrayList<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            ObjectNode response = mapper.createObjectNode();
            ArrayNode rows = response.putArray("data");
            for (int i = 0; i < request.path("input").size(); i++) {
                String text = request.path("input").get(i).asText();
                ArrayNode vector = rows.addObject().put("index", i).putArray("embedding");
                if (text.contains("容量变化")) vector.add(0).add(0).add(1);
                else if (text.contains("扩容")) vector.add(0).add(1).add(0);
                else vector.add(1).add(0).add(0);
            }
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            String system = request.path("messages").get(0).path("content").asText();
            String user = request.path("messages").get(1).path("content").asText();
            String content;
            if (system.contains("查询改写器")) {
                rewritePrompts.add(user);
                content = user.contains("【本轮问题】还有呢")
                        ? "ArrayList 扩容后容量变化是什么" : "ArrayList 的扩容机制是什么";
            } else {
                content = "{\"answer\":\"资料内容支持这项结论[1]。\",\"keyPoints\":[],"
                        + "\"citations\":[{\"marker\":\"[1]\",\"qid\":\"\",\"question\":\"\"}],"
                        + "\"followups\":[],\"refused\":false}";
            }
            ObjectNode response = mapper.createObjectNode();
            response.putArray("choices").addObject().putObject("message").put("content", content);
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) { output.write(bytes); }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            ProcessBuilder builder = new ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                    "-cp", System.getProperty("surefire.test.class.path"), "dev.rag.cli.Main", "chat")
                    .directory(tempRoot.toFile()).redirectErrorStream(true);
            builder.environment().put("RAG_EMBED_API_KEY", "test-key");
            builder.environment().put("RAG_EMBED_BASE_URL", baseUrl);
            builder.environment().put("RAG_EMBED_MODEL", "test-model");
            builder.environment().put("RAG_CHAT_API_KEY", "test-key");
            builder.environment().put("RAG_CHAT_BASE_URL", baseUrl);
            builder.environment().put("RAG_CHAT_MODEL", "test-model");
            builder.environment().put("RAG_CHAT_TEMPERATURE", "0.0");
            Process process = builder.start();
            try (var input = process.getOutputStream()) {
                input.write(("ArrayList 和 LinkedList 有什么区别\n那它的扩容机制呢\n还有呢\nexit\n")
                        .getBytes(StandardCharsets.UTF_8));
            }
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(0, process.waitFor(), output);
            String[] turns = output.split("你> ", -1);
            assertTrue(turns.length >= 4, output);
            assertTrue(!turns[1].contains("已改写为"), output);
            assertTrue(turns[1].contains("[1] ArrayList 和 LinkedList 有什么区别"), output);
            assertTrue(turns[2].contains("已改写为：ArrayList 的扩容机制是什么"), output);
            assertTrue(turns[2].contains("[1] 说一说 ArrayList 的扩容机制吧"), output);
            assertTrue(turns[3].contains("已改写为：ArrayList 扩容后容量变化是什么"), output);
            assertTrue(turns[3].contains("[1] ArrayList 扩容后容量变化是什么"), output);
            assertEquals(2, rewritePrompts.size());
            assertTrue(rewritePrompts.get(0).contains("【上一轮问题】ArrayList 和 LinkedList 有什么区别"));
            assertTrue(rewritePrompts.get(1).contains("【上一轮问题】ArrayList 的扩容机制是什么"));
            assertTrue(rewritePrompts.get(1).contains("【上一轮答案摘要】资料内容支持这项结论[1]。"));
        } finally {
            server.stop(0);
        }
    }
}
