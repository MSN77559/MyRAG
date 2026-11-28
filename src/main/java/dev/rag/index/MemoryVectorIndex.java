package dev.rag.index;

import dev.rag.core.Chunk;
import dev.rag.core.ChunkType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

public final class MemoryVectorIndex {
    private final List<Chunk> chunks;
    private final float[] vectors;
    private final int dimension;

    public MemoryVectorIndex(List<Chunk> chunks, List<float[]> embeddings) {
        Objects.requireNonNull(chunks, "chunks");
        Objects.requireNonNull(embeddings, "embeddings");
        if (chunks.size() != embeddings.size() || chunks.isEmpty()) {
            throw new IllegalArgumentException("子块和向量数量必须一致且不能为空");
        }
        dimension = Objects.requireNonNull(embeddings.getFirst(), "vector").length;
        if (dimension == 0) {
            throw new IllegalArgumentException("向量维度不能为零");
        }
        this.chunks = List.copyOf(chunks);
        vectors = new float[Math.multiplyExact(chunks.size(), dimension)];
        for (int i = 0; i < chunks.size(); i++) {
            if (chunks.get(i).type() != ChunkType.CHILD) {
                throw new IllegalArgumentException("索引只能包含 CHILD 块");
            }
            float[] embedding = Objects.requireNonNull(embeddings.get(i), "vector");
            if (embedding.length != dimension) {
                throw new IllegalArgumentException("向量维度不一致，请检查 embedding 模型及缓存");
            }
            for (float value : embedding) {
                if (!Float.isFinite(value)) {
                    throw new IllegalArgumentException("向量包含非有限数值");
                }
            }
            System.arraycopy(embedding, 0, vectors, i * dimension, dimension);
        }
    }

    public List<SearchHit> search(float[] query, int k) {
        Objects.requireNonNull(query, "query");
        if (query.length != dimension) {
            throw new IllegalArgumentException("查询向量维度不一致，请检查 embedding 模型及缓存");
        }
        if (k < 0) {
            throw new IllegalArgumentException("k 不能为负数");
        }
        for (float value : query) {
            if (!Float.isFinite(value)) {
                throw new IllegalArgumentException("查询向量包含非有限数值");
            }
        }
        if (k == 0) {
            return List.of();
        }
        List<SearchHit> hits = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            float score = 0;
            int offset = i * dimension;
            for (int j = 0; j < dimension; j++) {
                score += query[j] * vectors[offset + j];
            }
            hits.add(new SearchHit(chunks.get(i), score));
        }
        // 相同分数保留原顺序，让同一语料的结果可复现。
        hits.sort(Comparator.comparingDouble(SearchHit::score).reversed());
        return List.copyOf(hits.subList(0, Math.min(k, hits.size())));
    }

    public int dimension() {
        return dimension;
    }

    public long vectorBytes() {
        return (long) vectors.length * Float.BYTES;
    }

    public record SearchHit(Chunk chunk, float score) {}
}
