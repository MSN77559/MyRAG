package dev.rag.index;

import dev.rag.core.Chunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class Bm25IndexTest {
    @Test
    void tokenizesChineseBigramsAndLowercaseEnglishWords() {
        assertEquals(List.of("中文", "文分", "分词", "java8", "java", "中文"),
                Bm25Index.tokenize("中文分词 Java8 JAVA，中文"));
        assertEquals(List.of("aqs", "资源", "获取", "取锁"),
                Bm25Index.tokenize("AQS 资源:获取锁"));
        assertTrue(Bm25Index.tokenize("中 A").contains("a"));
        assertTrue(!Bm25Index.tokenize("中").contains("中"));
    }

    @Test
    void usesTermFrequencyDocumentFrequencyAndLengthNormalization() {
        Chunk first = child("a", "Java Java 中文词");
        Chunk second = child("b", "Java 中文词");
        Chunk third = child("c", "Python 中文词");
        Chunk parent = Chunk.parent("parent", null, "Java Java Java", List.of(), "doc.md");
        Bm25Index index = new Bm25Index(List.of(first, second, third, parent));
        List<MemoryVectorIndex.SearchHit> hits = index.search("JAVA", 10);
        assertEquals(List.of(first, second), hits.stream().map(MemoryVectorIndex.SearchHit::chunk).toList());
        double idf = Math.log1p((3 - 2 + 0.5) / (2 + 0.5));
        double average = 10.0 / 3;
        double expected = idf * 2 * 2.5 / (2 + 1.5 * (0.25 + 0.75 * 4 / average));
        assertEquals(expected, hits.getFirst().score(), 1e-6);
        assertTrue(index.search("不存在的词", 10).isEmpty());
        assertEquals(1, index.search("中文词", 1).size());
        assertTrue(index.search("java", 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> index.search("java", -1));
    }

    private Chunk child(String qid, String text) {
        return Chunk.child(qid, null, text, "", 0, text.length(), 0, List.of(), "doc.md");
    }
}
