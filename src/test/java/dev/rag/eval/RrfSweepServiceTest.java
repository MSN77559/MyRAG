package dev.rag.eval;

import dev.rag.core.Chunk;
import dev.rag.index.MemoryVectorIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RrfSweepServiceTest {
    @TempDir
    Path tempRoot;

    @Test
    void evaluatesAllValuesAgainstSameCandidatesAndFindsBest() throws IOException {
        Path file = tempRoot.resolve("eval.jsonl");
        Files.writeString(file, "{\"id\":\"q1\",\"q\":\"测试\",\"goldQuestion\":\"黄金目标\","
                + "\"tags\":[\"term\"],\"answerable\":true}\n", StandardCharsets.UTF_8);
        AtomicInteger denseCalls = new AtomicInteger();
        AtomicInteger sparseCalls = new AtomicInteger();
        var a = hit("a", "黄金目标");
        var b = hit("b", "普通目标");
        RrfSweepService sweep = new RrfSweepService(file, (questions, k) -> {
            assertEquals(30, k);
            assertEquals(List.of("测试"), questions);
            denseCalls.incrementAndGet();
            return List.of(List.of(a, hit("x", "其他"), hit("y", "其他"), b));
        }, (questions, k) -> {
            assertEquals(10, k);
            assertEquals(List.of("测试"), questions);
            sparseCalls.incrementAndGet();
            return List.of(List.of(hit("p", "其他"), hit("q", "其他"), hit("r", "其他"), b));
        });
        List<RrfSweepService.SweepResult> results = sweep.sweep();
        assertEquals(List.of(1, 10, 20, 30, 60, 100), results.stream()
                .map(RrfSweepService.SweepResult::k).toList());
        assertEquals(1, denseCalls.get());
        assertEquals(1, sparseCalls.get());
        assertEquals(1.0, results.getFirst().mrr());
        assertEquals(0.5, results.get(1).mrr());
        assertEquals(List.of(1), RrfSweepService.bestK(results));
        assertEquals(1.0, results.getFirst().recall1());
        assertEquals(0.0, results.get(1).recall1());
        assertEquals(1.0, results.get(1).recall5());
    }

    @Test
    void reportsAllTiedBestValues() {
        assertEquals(List.of(10, 60), RrfSweepService.bestK(List.of(
                new RrfSweepService.SweepResult(1, 0, 0, 0.1),
                new RrfSweepService.SweepResult(10, 0, 0, 0.5),
                new RrfSweepService.SweepResult(60, 0, 0, 0.5))));
        assertEquals(List.of(), RrfSweepService.bestK(List.of()));
    }

    private MemoryVectorIndex.SearchHit hit(String qid, String text) {
        Chunk chunk = Chunk.child(qid, null, text, "", 0, text.length(), 0, List.of(), "doc.md");
        return new MemoryVectorIndex.SearchHit(chunk, 0);
    }
}
