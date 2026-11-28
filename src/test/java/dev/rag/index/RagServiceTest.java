package dev.rag.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RagServiceTest {
    @TempDir
    Path tempRoot;

    @Test
    void ingestsOnlyChildrenRunsRetrievalAndRebuildsFromCache() throws IOException {
        Path docs = tempRoot.resolve("docs");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("questions.md"), "---\ntitle: 测试\ncategory: Java\n---\n"
                + "## 基础\n### Alpha\n" + "甲".repeat(60) + "\n"
                + "### Beta\n" + "乙".repeat(60) + "\n"
                + "### 丢弃\n短答案\n", StandardCharsets.UTF_8);
        Path cachePath = tempRoot.resolve("cache/embeddings.jsonl");
        FakeEmbedder embedder = new FakeEmbedder();
        RagService service = new RagService(docs, cachePath, embedder);

        RagService.IngestResult first = service.ingest();
        assertEquals(2, first.childCount());
        assertEquals(2, first.stats().below200());
        assertEquals(0, first.stats().above800());
        assertTrue(first.stats().average() > 60);
        assertEquals(2, first.childApiCount());
        assertEquals(0, first.childCacheHits());
        assertEquals(2, first.queryApiCount());
        assertEquals(2, first.sampledQuestions());
        assertEquals(2, first.retrievalHits());
        assertEquals(2, first.dimension());
        assertEquals(16, first.vectorBytes());
        assertEquals(4, Files.readAllLines(cachePath, StandardCharsets.UTF_8).size());

        RagService.IngestResult second = service.ingest();
        assertEquals(0, second.childApiCount());
        assertEquals(2, second.childCacheHits());
        assertEquals(0, second.queryApiCount());
        List<MemoryVectorIndex.SearchHit> hits = service.search("Alpha");
        assertEquals(2, hits.size());
        assertTrue(hits.getFirst().chunk().text().contains("Alpha"));
        List<List<MemoryVectorIndex.SearchHit>> batch = service.searchBatch(List.of("Alpha", "Beta"), 1);
        assertEquals(hits.getFirst(), batch.getFirst().getFirst());
        assertTrue(batch.get(1).getFirst().chunk().text().contains("Beta"));
        assertEquals(1, batch.get(1).size());
        assertEquals(4, embedder.requested);
    }

    @Test
    void samplesFiftyDistinctQids() throws IOException {
        Path docs = tempRoot.resolve("many");
        Files.createDirectories(docs);
        StringBuilder text = new StringBuilder("---\ncategory: Java\n---\n## 基础\n");
        for (int i = 0; i < 55; i++) {
            text.append("### 题目").append(i).append('\n').append("答案".repeat(30)).append('\n');
        }
        Files.writeString(docs.resolve("many.md"), text, StandardCharsets.UTF_8);
        RagService service = new RagService(docs, tempRoot.resolve("many-cache.jsonl"), new FakeEmbedder());
        RagService.IngestResult result = service.ingest();
        assertEquals(55, result.childCount());
        assertEquals(50, result.sampledQuestions());
        assertEquals(50, result.queryApiCount());
    }

    @Test
    void retrievesTenWithTheParentFromTheHitSource() throws IOException {
        Path docs = tempRoot.resolve("sources");
        Files.createDirectories(docs);
        String header = "---\ncategory: Java\n---\n## 基础\n### Alpha\n";
        Files.writeString(docs.resolve("a.md"), header + "甲".repeat(60), StandardCharsets.UTF_8);
        Files.writeString(docs.resolve("b.md"), header + "乙".repeat(60), StandardCharsets.UTF_8);
        RagService service = new RagService(docs, tempRoot.resolve("source-cache.jsonl"), new FakeEmbedder());
        RagService.ContextSearchResult result = service.searchWithParents("Alpha", 10);
        assertEquals(2, result.hits().size());
        assertEquals(result.hits().getFirst().chunk().qid(), result.hits().getLast().chunk().qid());
        assertEquals(2, result.parents().size());
        for (MemoryVectorIndex.SearchHit hit : result.hits()) {
            RagService.ParentKey key = new RagService.ParentKey(hit.chunk().qid(), hit.chunk().sourcePath());
            assertEquals(hit.chunk().sourcePath(), result.parents().get(key).sourcePath());
            assertTrue(result.parents().get(key).answerMd().contains(
                    hit.chunk().sourcePath().equals("a.md") ? "甲" : "乙"));
        }
    }

    @Test
    void searchReturnsTopTenAndContextCandidateCountIsIndependent() throws IOException {
        Path docs = tempRoot.resolve("top-ten");
        Files.createDirectories(docs);
        StringBuilder text = new StringBuilder("---\ncategory: Java\n---\n## 基础\n");
        for (int i = 0; i < 12; i++) {
            text.append("### 题目").append(i).append('\n').append("答案".repeat(30)).append('\n');
        }
        Files.writeString(docs.resolve("sample.md"), text, StandardCharsets.UTF_8);
        RagService service = new RagService(docs, tempRoot.resolve("top-ten-cache.jsonl"), new FakeEmbedder());
        assertEquals(10, service.search("查询").size());
        assertEquals(12, service.searchWithParents("查询", 30).hits().size());
    }

    @Test
    void indexInfoReportsActualChildCountAndDimension() throws IOException {
        Path docs = tempRoot.resolve("info-docs");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("sample.md"), "---\ncategory: Java\n---\n## 基础\n"
                + "### Alpha\n" + "甲".repeat(60) + "\n"
                + "### Beta\n" + "乙".repeat(60) + "\n", StandardCharsets.UTF_8);
        RagService service = new RagService(docs, tempRoot.resolve("info-cache.jsonl"), new FakeEmbedder());
        assertEquals(new RagService.IndexInfo(2, 2), service.indexInfo());
    }

    @Test
    void cliIngestAndSearchUseCacheAcrossSeparateProcesses() throws Exception {
        Path docs = tempRoot.resolve("data/docs/JavaGuide/docs");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("sample.md"), "---\ncategory: Java\n---\n## 基础\n"
                + "### 资源获取\n" + "答案内容".repeat(20) + "\n", StandardCharsets.UTF_8);
        ObjectMapper mapper = new ObjectMapper();
        AtomicInteger requested = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", exchange -> {
            JsonNode request = mapper.readTree(exchange.getRequestBody());
            ArrayNode data = mapper.createArrayNode();
            for (int i = 0; i < request.path("input").size(); i++) {
                requested.incrementAndGet();
                ObjectNode item = data.addObject().put("index", i);
                item.putArray("embedding").add(1).add(0);
            }
            ObjectNode response = mapper.createObjectNode();
            response.set("data", data);
            byte[] bytes = mapper.writeValueAsBytes(response);
            exchange.sendResponseHeaders(200, bytes.length);
            try (var output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
            String ingest = runCli(baseUrl, "ingest");
            assertTrue(ingest.contains("子块数: 1"), ingest);
            assertTrue(ingest.contains("新调 API 条数: 1"), ingest);
            assertTrue(ingest.contains("self-retrieval 命中率: 100.00% (1/1)"), ingest);
            assertEquals(2, requested.get());
            String search = runCli(baseUrl, "search", "资源获取");
            assertTrue(search.contains("[1.0000] Java_"), search);
            assertTrue(search.contains("#c0"), search);
            assertEquals(2, requested.get());
            assertEquals(2, Files.readAllLines(tempRoot.resolve("data/cache/embeddings.jsonl"),
                    StandardCharsets.UTF_8).size());
        } finally {
            server.stop(0);
        }
    }

    private String runCli(String baseUrl, String... args) throws Exception {
        List<String> command = new java.util.ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.add("-Dfile.encoding=UTF-8");
        command.add("-Dstdout.encoding=UTF-8");
        command.add("-Dstderr.encoding=UTF-8");
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path"));
        command.add("dev.rag.cli.Main");
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(tempRoot.toFile()).redirectErrorStream(true);
        builder.environment().put("RAG_EMBED_API_KEY", "test-key");
        builder.environment().put("RAG_EMBED_BASE_URL", baseUrl);
        builder.environment().put("RAG_EMBED_MODEL", "test-model");
        Process process = builder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }

    private static final class FakeEmbedder implements Embedder {
        private int requested;

        @Override
        public float[] embed(String text) {
            return embedBatch(List.of(text)).getFirst();
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            requested += texts.size();
            return texts.stream().map(text -> text.contains("Beta")
                    ? new float[]{0, 1} : new float[]{1, 0}).toList();
        }
    }
}
