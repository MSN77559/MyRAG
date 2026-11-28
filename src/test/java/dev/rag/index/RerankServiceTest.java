package dev.rag.index;

import dev.rag.core.Chunk;
import dev.rag.core.Config;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import static org.junit.jupiter.api.Assertions.*;

class RerankServiceTest {
    @Test void ranksOnlySelectedCandidatesAndTruncatesText() throws Exception {
        var a = hit("a", "甲".repeat(600));
        var b = hit("b", "乙");
        var c = hit("c", "丙");
        var service = new RerankService((query, docs, n) -> {
            assertEquals("查询", query);
            assertEquals(2, n);
            assertEquals(512, docs.getFirst().length());
            return List.of(new RerankHit(0, .1), new RerankHit(1, .9));
        }, 2);
        var result = service.rerank("查询", List.of(a, b, c));
        assertEquals(List.of("b", "a"), result.stream().map(h -> h.chunk().qid()).toList());
    }
    @Test void rejectsInvalidResults() {
        var service = new RerankService((q, d, n) -> List.of(new RerankHit(1, .5)), 2);
        assertThrows(java.io.IOException.class, () -> service.rerank("q", List.of(hit("a", "x"))));
    }
    @Test void usesEnvironmentBeforePropertiesAndDisablesWithoutKey() {
        Properties props = new Properties();
        props.setProperty("RAG_RERANK_API_KEY", "local");
        assertEquals("env", Config.rerankSettings(Map.of("RAG_RERANK_API_KEY", "env"), props).apiKey());
        assertEquals("local", Config.rerankSettings(Map.of(), props).apiKey());
        assertFalse(Config.rerankSettings(Map.of(), new Properties()).enabled());
    }
    private MemoryVectorIndex.SearchHit hit(String id, String text) {
        return new MemoryVectorIndex.SearchHit(Chunk.child(id, "doc", text, "", 0, text.length(), 0, List.of(), id), .5f);
    }
}
