package dev.rag.index;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class HybridService {
    private static final int DEFAULT_DENSE_K = 30;
    private static final int DEFAULT_SPARSE_K = 10;
    private final BatchRetriever dense;
    private final BatchRetriever sparse;
    private final RrfFusion fusion;
    private final int denseK;
    private final int sparseK;

    public HybridService(BatchRetriever dense, BatchRetriever sparse) {
        this(dense, sparse, 60);
    }

    public HybridService(BatchRetriever dense, BatchRetriever sparse, int rrfK) {
        this(dense, sparse, rrfK, DEFAULT_DENSE_K, DEFAULT_SPARSE_K);
    }

    public HybridService(BatchRetriever dense, BatchRetriever sparse, int rrfK, int denseK, int sparseK) {
        if (denseK <= 0 || sparseK <= 0) {
            throw new IllegalArgumentException("候选数必须为正整数");
        }
        this.dense = Objects.requireNonNull(dense, "dense");
        this.sparse = Objects.requireNonNull(sparse, "sparse");
        this.fusion = new RrfFusion(rrfK);
        this.denseK = denseK;
        this.sparseK = sparseK;
    }

    public List<List<MemoryVectorIndex.SearchHit>> searchBatch(List<String> questions, int k) throws IOException {
        Objects.requireNonNull(questions, "questions");
        if (k < 0) {
            throw new IllegalArgumentException("k 不能为负数");
        }
        List<List<MemoryVectorIndex.SearchHit>> denseResults = dense.search(questions, denseK);
        List<List<MemoryVectorIndex.SearchHit>> sparseResults = sparse.search(questions, sparseK);
        if (denseResults.size() != questions.size() || sparseResults.size() != questions.size()) {
            throw new IllegalStateException("检索结果数量与问题数量不一致");
        }
        List<List<MemoryVectorIndex.SearchHit>> fused = new ArrayList<>(questions.size());
        for (int i = 0; i < questions.size(); i++) {
            fused.add(fusion.fuse(List.of(denseResults.get(i), sparseResults.get(i)), k));
        }
        return List.copyOf(fused);
    }

    @FunctionalInterface
    public interface BatchRetriever {
        List<List<MemoryVectorIndex.SearchHit>> search(List<String> questions, int k) throws IOException;
    }
}
