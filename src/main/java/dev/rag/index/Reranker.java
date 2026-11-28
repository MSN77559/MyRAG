package dev.rag.index;

import java.io.IOException;
import java.util.List;

@FunctionalInterface
public interface Reranker {
    List<RerankHit> rerank(String query, List<String> documents, int topN) throws IOException;
}
