package dev.rag.eval;

import dev.rag.index.HybridService;
import dev.rag.index.MemoryVectorIndex;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class RrfSweepService {
    private static final List<Integer> VALUES = List.of(1, 10, 20, 30, 60, 100);
    private final Path evalPath;
    private final HybridService.BatchRetriever dense;
    private final HybridService.BatchRetriever sparse;

    public RrfSweepService(Path evalPath, HybridService.BatchRetriever dense,
                           HybridService.BatchRetriever sparse) {
        this.evalPath = Objects.requireNonNull(evalPath, "evalPath");
        this.dense = Objects.requireNonNull(dense, "dense");
        this.sparse = Objects.requireNonNull(sparse, "sparse");
    }

    public List<SweepResult> sweep() throws IOException {
        // 缓存两路同一批候选，确保扫参时只有 RRF 常数变化。
        CachedRetriever cachedDense = new CachedRetriever(dense);
        CachedRetriever cachedSparse = new CachedRetriever(sparse);
        List<SweepResult> results = new ArrayList<>();
        for (int rrfK : VALUES) {
            HybridService hybrid = new HybridService(cachedDense, cachedSparse, rrfK);
            EvalService.Report report = new EvalService(evalPath, hybrid::searchBatch).evaluate();
            results.add(new SweepResult(rrfK, report.recall1(), report.recall5(), report.mrr()));
        }
        return List.copyOf(results);
    }

    public static List<Integer> bestK(List<SweepResult> results) {
        Objects.requireNonNull(results, "results");
        if (results.isEmpty()) {
            return List.of();
        }
        double max = results.stream().mapToDouble(SweepResult::mrr).max().orElseThrow();
        return results.stream().filter(result -> Double.compare(result.mrr(), max) == 0)
                .map(SweepResult::k).toList();
    }

    public record SweepResult(int k, double recall1, double recall5, double mrr) {}

    private static final class CachedRetriever implements HybridService.BatchRetriever {
        private final HybridService.BatchRetriever delegate;
        private List<String> questions;
        private int candidateCount;
        private List<List<MemoryVectorIndex.SearchHit>> results;

        private CachedRetriever(HybridService.BatchRetriever delegate) {
            this.delegate = delegate;
        }

        @Override
        public List<List<MemoryVectorIndex.SearchHit>> search(List<String> queries, int k) throws IOException {
            if (results == null) {
                questions = List.copyOf(queries);
                candidateCount = k;
                results = delegate.search(queries, k).stream().map(List::copyOf).toList();
            } else if (candidateCount != k || !questions.equals(queries)) {
                throw new IllegalStateException("扫参期间评测问题或候选数量发生变化");
            }
            return results;
        }
    }
}
