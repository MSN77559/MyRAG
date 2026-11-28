package dev.rag.index;

import dev.rag.core.Config;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public final class RerankService {
    private final Reranker reranker;
    private final int topN;
    public RerankService(Reranker reranker, int topN) {
        if (topN <= 0) throw new IllegalArgumentException("topN 必须为正整数");
        this.reranker = reranker;
        this.topN = topN;
    }
    public static RerankService fromSettings(Config.RerankSettings settings) {
        return settings.enabled() ? new RerankService(new HttpReranker(settings), settings.topN()) : null;
    }
    public int topN() { return topN; }
    public List<MemoryVectorIndex.SearchHit> rerank(String query, List<MemoryVectorIndex.SearchHit> hits) throws IOException {
        int count = Math.min(topN, hits.size());
        if (count == 0) return List.of();
        List<String> documents = hits.subList(0, count).stream().map(hit -> {
            String text = hit.chunk().text();
            return text.substring(0, Math.min(512, text.length()));
        }).toList();
        List<RerankHit> result = reranker.rerank(query, documents, count);
        Set<Integer> seen = new HashSet<>();
        List<MemoryVectorIndex.SearchHit> ranked = new ArrayList<>();
        for (RerankHit hit : result) {
            if (hit.index() < 0 || hit.index() >= count || !Double.isFinite(hit.score()) || !seen.add(hit.index()))
                throw new IOException("rerank 返回了无效或重复的索引或分数");
            ranked.add(new MemoryVectorIndex.SearchHit(hits.get(hit.index()).chunk(), (float) hit.score()));
        }
        if (ranked.size() != count) throw new IOException("rerank 返回的候选数量不完整");
        ranked.sort(Comparator.comparingDouble(MemoryVectorIndex.SearchHit::score).reversed());
        return List.copyOf(ranked);
    }
}
