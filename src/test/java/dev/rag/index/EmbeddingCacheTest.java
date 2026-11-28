package dev.rag.index;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EmbeddingCacheTest {
    @TempDir
    Path tempRoot;

    @Test
    void writesInGroupsAndLoadsRemainderOnRestart() throws IOException {
        Path path = tempRoot.resolve("cache/embeddings.jsonl");
        CountingEmbedder delegate = new CountingEmbedder();
        List<String> texts = new ArrayList<>();
        texts.add("abc");
        for (int i = 1; i < 201; i++) {
            texts.add("文本" + i);
        }
        try (EmbeddingCache cache = new EmbeddingCache(path, delegate)) {
            cache.embedBatch(texts);
            assertEquals(200, Files.readAllLines(path, StandardCharsets.UTF_8).size());
            assertEquals(201, cache.missCount());
            assertEquals(201, cache.apiCount());
            assertEquals(0, cache.hitCount());
        }
        List<String> lines = Files.readAllLines(path, StandardCharsets.UTF_8);
        assertEquals(201, lines.size());
        assertEquals(true, lines.getFirst().contains("a9993e364706816a"));
        CountingEmbedder afterRestart = new CountingEmbedder();
        try (EmbeddingCache cache = new EmbeddingCache(path, afterRestart)) {
            List<float[]> restored = cache.embedBatch(List.of("abc", "abc", "文本200"));
            assertArrayEquals(new float[]{3, 1}, restored.getFirst());
            assertEquals(3, cache.hitCount());
            assertEquals(0, cache.missCount());
            assertEquals(0, afterRestart.calls);
        }
    }

    @Test
    void deduplicatesSameTextInOneBatchAndRejectsCorruptCache() throws IOException {
        Path path = tempRoot.resolve("embeddings.jsonl");
        CountingEmbedder delegate = new CountingEmbedder();
        try (EmbeddingCache cache = new EmbeddingCache(path, delegate)) {
            List<float[]> values = cache.embedBatch(List.of("same", "same"));
            assertEquals(1, delegate.calls);
            assertEquals(1, cache.missCount());
            assertEquals(1, cache.hitCount());
            values.getFirst()[0] = 999;
            assertEquals(4, cache.embed("same")[0]);
        }
        Files.writeString(path, "{坏数据}\n", StandardCharsets.UTF_8);
        assertThrows(IOException.class, () -> new EmbeddingCache(path, delegate));
    }

    private static final class CountingEmbedder implements Embedder {
        private int calls;

        @Override
        public float[] embed(String text) {
            return embedBatch(List.of(text)).getFirst();
        }

        @Override
        public List<float[]> embedBatch(List<String> texts) {
            calls += texts.size();
            return texts.stream().map(text -> new float[]{text.length(), 1}).toList();
        }
    }
}
