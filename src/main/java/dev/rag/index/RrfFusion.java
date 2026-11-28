package dev.rag.index;

import dev.rag.core.Chunk;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class RrfFusion {
    private final int rrfK;

    public RrfFusion() {
        this(60);
    }

    public RrfFusion(int rrfK) {
        if (rrfK < 0) {
            throw new IllegalArgumentException("RRF k 不能为负数");
        }
        this.rrfK = rrfK;
    }

    public List<MemoryVectorIndex.SearchHit> fuse(List<List<MemoryVectorIndex.SearchHit>> rankings, int k) {
        Objects.requireNonNull(rankings, "rankings");
        if (k < 0) {
            throw new IllegalArgumentException("k 不能为负数");
        }
        if (k == 0) {
            return List.of();
        }
        Map<String, Accumulator> scores = new LinkedHashMap<>();
        for (List<MemoryVectorIndex.SearchHit> ranking : rankings) {
            Objects.requireNonNull(ranking, "ranking");
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < ranking.size(); i++) {
                MemoryVectorIndex.SearchHit hit = Objects.requireNonNull(ranking.get(i), "hit");
                Chunk chunk = Objects.requireNonNull(hit.chunk(), "chunk");
                if (!seen.add(chunk.chunkId())) {
                    continue;
                }
                Accumulator accumulator = scores.computeIfAbsent(chunk.chunkId(), ignored -> new Accumulator(chunk));
                accumulator.score += 1.0 / ((double) rrfK + i + 1);
            }
        }
        List<Accumulator> sorted = new ArrayList<>(scores.values());
        // 同分时沿用首次出现的顺序，使结果可复现。
        sorted.sort(Comparator.comparingDouble((Accumulator value) -> value.score).reversed());
        List<MemoryVectorIndex.SearchHit> result = new ArrayList<>();
        for (int i = 0; i < Math.min(k, sorted.size()); i++) {
            Accumulator value = sorted.get(i);
            result.add(new MemoryVectorIndex.SearchHit(value.chunk, (float) value.score));
        }
        return List.copyOf(result);
    }

    private static final class Accumulator {
        private final Chunk chunk;
        private double score;

        private Accumulator(Chunk chunk) {
            this.chunk = chunk;
        }
    }
}
