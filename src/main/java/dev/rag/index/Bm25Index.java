package dev.rag.index;

import dev.rag.core.Chunk;
import dev.rag.core.ChunkType;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class Bm25Index {
    private static final double K1 = 1.5;
    private static final double B = 0.75;

    private final List<Document> documents;
    private final Map<String, Integer> documentFrequency;
    private final double averageLength;

    public Bm25Index(List<Chunk> chunks) {
        Objects.requireNonNull(chunks, "chunks");
        List<Document> docs = new ArrayList<>();
        Map<String, Integer> frequencies = new HashMap<>();
        long totalLength = 0;
        for (Chunk chunk : chunks) {
            Objects.requireNonNull(chunk, "chunk");
            if (chunk.type() != ChunkType.CHILD) {
                continue;
            }
            List<String> terms = tokenize(chunk.text());
            Map<String, Integer> counts = new HashMap<>();
            for (String term : terms) {
                counts.merge(term, 1, Integer::sum);
            }
            for (String term : counts.keySet()) {
                frequencies.merge(term, 1, Integer::sum);
            }
            docs.add(new Document(chunk, counts, terms.size()));
            totalLength += terms.size();
        }
        documents = List.copyOf(docs);
        documentFrequency = Map.copyOf(frequencies);
        averageLength = documents.isEmpty() ? 0 : (double) totalLength / documents.size();
    }

    public List<MemoryVectorIndex.SearchHit> search(String query, int k) {
        Objects.requireNonNull(query, "query");
        if (k < 0) {
            throw new IllegalArgumentException("k 不能为负数");
        }
        if (k == 0 || documents.isEmpty() || averageLength == 0) {
            return List.of();
        }
        Set<String> terms = new LinkedHashSet<>(tokenize(query));
        List<MemoryVectorIndex.SearchHit> hits = new ArrayList<>();
        for (Document document : documents) {
            double score = 0;
            for (String term : terms) {
                int tf = document.termFrequency().getOrDefault(term, 0);
                if (tf == 0) {
                    continue;
                }
                int df = documentFrequency.get(term);
                double idf = Math.log1p((documents.size() - df + 0.5) / (df + 0.5));
                double lengthFactor = 1 - B + B * document.length() / averageLength;
                score += idf * tf * (K1 + 1) / (tf + K1 * lengthFactor);
            }
            if (score > 0) {
                hits.add(new MemoryVectorIndex.SearchHit(document.chunk(), (float) score));
            }
        }
        // 保留同分文档的原始顺序，便于重复运行时比较结果。
        hits.sort(Comparator.comparingDouble(MemoryVectorIndex.SearchHit::score).reversed());
        return List.copyOf(hits.subList(0, Math.min(k, hits.size())));
    }

    static List<String> tokenize(String text) {
        Objects.requireNonNull(text, "text");
        String lower = text.toLowerCase(Locale.ROOT);
        List<String> terms = new ArrayList<>();
        StringBuilder word = new StringBuilder();
        int previousHan = -1;
        for (int offset = 0; offset < lower.length();) {
            int codePoint = lower.codePointAt(offset);
            offset += Character.charCount(codePoint);
            if (Character.UnicodeScript.of(codePoint) == Character.UnicodeScript.HAN) {
                if (!word.isEmpty()) {
                    terms.add(word.toString());
                    word.setLength(0);
                }
                if (previousHan >= 0) {
                    terms.add(new String(Character.toChars(previousHan)) + new String(Character.toChars(codePoint)));
                }
                previousHan = codePoint;
            } else {
                previousHan = -1;
                if ((codePoint >= 'a' && codePoint <= 'z') || (codePoint >= '0' && codePoint <= '9')) {
                    word.appendCodePoint(codePoint);
                } else if (!word.isEmpty()) {
                    terms.add(word.toString());
                    word.setLength(0);
                }
            }
        }
        if (!word.isEmpty()) {
            terms.add(word.toString());
        }
        return terms;
    }

    private record Document(Chunk chunk, Map<String, Integer> termFrequency, int length) {}
}
