package dev.rag.index;

import dev.rag.core.Chunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MemoryVectorIndexTest {
    @Test
    void ranksByDotProductAndCapsK() {
        Chunk first = child("first");
        Chunk second = child("second");
        Chunk third = child("third");
        float[] firstVector = {1, 0};
        MemoryVectorIndex index = new MemoryVectorIndex(List.of(first, second, third),
                List.of(firstVector, new float[]{0, 1}, new float[]{0.6f, 0.8f}));
        firstVector[0] = -1;
        List<MemoryVectorIndex.SearchHit> hits = index.search(new float[]{1, 0}, 5);
        assertEquals(List.of(first, third, second), hits.stream().map(MemoryVectorIndex.SearchHit::chunk).toList());
        assertEquals(1.0f, hits.getFirst().score());
        assertEquals(2, index.dimension());
        assertEquals(24, index.vectorBytes());
        assertEquals(0, index.search(new float[]{1, 0}, 0).size());
    }

    @Test
    void rejectsParentAndDimensionMismatches() {
        Chunk parent = Chunk.parent("qid", null, "text", List.of(), "x.md");
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryVectorIndex(List.of(parent), List.of(new float[]{1, 0})));
        assertThrows(IllegalArgumentException.class,
                () -> new MemoryVectorIndex(List.of(child("a"), child("b")),
                        List.of(new float[]{1, 0}, new float[]{1})));
        MemoryVectorIndex index = new MemoryVectorIndex(List.of(child("a")), List.of(new float[]{1, 0}));
        assertThrows(IllegalArgumentException.class, () -> index.search(new float[]{1}, 5));
        assertThrows(IllegalArgumentException.class, () -> index.search(new float[]{1, 0}, -1));
    }

    private Chunk child(String qid) {
        return Chunk.child(qid, null, "text", "section", 0, 4, 0, List.of(), "x.md");
    }
}
