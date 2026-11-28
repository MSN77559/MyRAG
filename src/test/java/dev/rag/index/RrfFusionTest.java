package dev.rag.index;

import dev.rag.core.Chunk;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RrfFusionTest {
    @Test
    void addsReciprocalRanksAcrossListsAndDeduplicatesWithinOneList() {
        MemoryVectorIndex.SearchHit a = hit("a");
        MemoryVectorIndex.SearchHit b = hit("b");
        MemoryVectorIndex.SearchHit c = hit("c");
        List<MemoryVectorIndex.SearchHit> result = new RrfFusion().fuse(
                List.of(List.of(a, a, b), List.of(a, c)), 10);
        assertEquals(List.of("a#c0", "c#c0", "b#c0"), result.stream()
                .map(hit -> hit.chunk().chunkId()).toList());
        assertEquals(2.0 / 61, result.getFirst().score(), 1e-7);
        assertEquals(1.0 / 62, result.get(1).score(), 1e-7);
        assertEquals(1.0 / 63, result.get(2).score(), 1e-7);
        assertEquals(1, new RrfFusion().fuse(List.of(List.of(a, b)), 1).size());
        assertTrue(new RrfFusion().fuse(List.of(List.of(a)), 0).isEmpty());
        assertThrows(IllegalArgumentException.class, () -> new RrfFusion().fuse(List.of(), -1));
    }

    @Test
    void keepsFirstAppearanceForEqualScores() {
        MemoryVectorIndex.SearchHit a = hit("a");
        MemoryVectorIndex.SearchHit b = hit("b");
        assertEquals(List.of("a#c0", "b#c0"), new RrfFusion().fuse(
                        List.of(List.of(a, b), List.of(b, a)), 2).stream()
                .map(hit -> hit.chunk().chunkId()).toList());
    }

    @Test
    void supportsDefaultAndCustomRrfConstants() {
        List<List<MemoryVectorIndex.SearchHit>> rankings = List.of(List.of(hit("a"), hit("b")));
        assertEquals(new RrfFusion().fuse(rankings, 2), new RrfFusion(60).fuse(rankings, 2));
        assertEquals(1.0 / 2, new RrfFusion(1).fuse(rankings, 1).getFirst().score(), 1e-7);
        assertEquals(1.0, new RrfFusion(0).fuse(rankings, 1).getFirst().score(), 1e-7);
        assertTrue(new RrfFusion(Integer.MAX_VALUE).fuse(rankings, 1).getFirst().score() > 0);
        assertThrows(IllegalArgumentException.class, () -> new RrfFusion(-1));
    }

    private MemoryVectorIndex.SearchHit hit(String qid) {
        Chunk chunk = Chunk.child(qid, null, qid, "", 0, qid.length(), 0, List.of(), "doc.md");
        return new MemoryVectorIndex.SearchHit(chunk, 0);
    }
}
