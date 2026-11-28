package dev.rag.index;

import dev.rag.core.Chunk;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RetrievalModesTest {
    @TempDir
    Path tempRoot;

    @Test
    void hybridUsesDefaultCandidatesAndReturnsFusedTopTen() throws IOException {
        AtomicInteger denseCalls = new AtomicInteger();
        AtomicInteger sparseCalls = new AtomicInteger();
        List<MemoryVectorIndex.SearchHit> denseRanking = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            denseRanking.add(hit("q" + i));
        }
        HybridService hybrid = new HybridService((questions, k) -> {
            denseCalls.incrementAndGet();
            assertEquals(30, k);
            return List.of(denseRanking);
        }, (questions, k) -> {
            sparseCalls.incrementAndGet();
            assertEquals(10, k);
            return List.of(List.of(hit("q10"), hit("sparse")));
        }, 1);
        List<MemoryVectorIndex.SearchHit> result = hybrid.searchBatch(List.of("测试"), 10).getFirst();
        assertEquals(1, denseCalls.get());
        assertEquals(1, sparseCalls.get());
        assertEquals(10, result.size());
        assertEquals("q10#c0", result.getFirst().chunk().chunkId());
        assertEquals(1.0 / 12 + 1.0 / 2, result.getFirst().score(), 1e-7);
    }

    @Test
    void hybridPassesCustomCandidateCounts() throws IOException {
        HybridService.BatchRetriever dense = (questions, k) -> {
            assertEquals(7, k);
            return List.of(List.of(hit("dense")));
        };
        HybridService.BatchRetriever sparse = (questions, k) -> {
            assertEquals(3, k);
            return List.of(List.of(hit("sparse")));
        };
        HybridService hybrid = new HybridService(dense, sparse, 60, 7, 3);
        assertEquals(2, hybrid.searchBatch(List.of("测试"), 10).getFirst().size());
        assertThrows(IllegalArgumentException.class, () -> new HybridService(dense, sparse, 60, 0, 3));
        assertThrows(IllegalArgumentException.class, () -> new HybridService(dense, sparse, 60, 7, -1));
    }

    @Test
    void sparseModeRunsWithoutEmbeddingEnvironment() throws Exception {
        Path docs = tempRoot.resolve("data/docs/JavaGuide/docs");
        Path eval = tempRoot.resolve("data/eval");
        Files.createDirectories(docs);
        Files.createDirectories(eval);
        Files.writeString(docs.resolve("test.md"), "---\ncategory: Java\n---\n## 基础\n"
                + "### HashMap 扩容机制\n" + "哈希扩容机制".repeat(20) + "\n", StandardCharsets.UTF_8);
        Files.writeString(eval.resolve("questions.jsonl"),
                "{\"id\":\"1\",\"q\":\"HashMap 扩容\",\"goldQuestion\":\"HashMap 扩容机制\","
                        + "\"tags\":[\"term\"],\"answerable\":true}\n", StandardCharsets.UTF_8);
        ProcessBuilder processBuilder = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8",
                "-cp", System.getProperty("surefire.test.class.path"), "dev.rag.cli.Main",
                "eval", "--mode", "sparse").directory(tempRoot.toFile()).redirectErrorStream(true);
        processBuilder.environment().remove("RAG_EMBED_API_KEY");
        processBuilder.environment().remove("RAG_EMBED_BASE_URL");
        processBuilder.environment().remove("RAG_EMBED_MODEL");
        Process process = processBuilder.start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        assertTrue(output.contains("评测模式: sparse"), output);
        assertTrue(output.contains("Recall@1 : 100.00%"), output);
        assertFalse(Files.exists(tempRoot.resolve("data/cache/embeddings.jsonl")));
    }

    private MemoryVectorIndex.SearchHit hit(String qid) {
        Chunk chunk = Chunk.child(qid, null, qid, "", 0, qid.length(), 0, List.of(), "doc.md");
        return new MemoryVectorIndex.SearchHit(chunk, 0);
    }
}
