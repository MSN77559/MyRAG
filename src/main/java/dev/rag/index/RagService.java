package dev.rag.index;

import dev.rag.core.Chunk;
import dev.rag.core.ChunkType;
import dev.rag.core.Question;
import dev.rag.core.RawDoc;
import dev.rag.prepare.Loader;
import dev.rag.prepare.MdParser;
import dev.rag.prepare.QaChunker;
import dev.rag.prepare.QaParser;
import dev.rag.prepare.ChunkConfig;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;

public final class RagService {
    private final Path root;
    private final Path cachePath;
    private final Embedder embedder;
    private final ChunkConfig chunkConfig;

    public RagService(Path root, Path cachePath, Embedder embedder) {
        this.root = Objects.requireNonNull(root, "root");
        this.cachePath = Objects.requireNonNull(cachePath, "cachePath");
        this.embedder = Objects.requireNonNull(embedder, "embedder");
        this.chunkConfig = ChunkConfig.fromEnvironment();
    }

    public IngestResult ingest() throws IOException {
        long started = System.nanoTime();
        try (EmbeddingCache cache = new EmbeddingCache(cachePath, embedder)) {
            BuiltIndex built = build(cache);
            long childApiCount = cache.apiCount();
            long childHits = cache.hitCount();
            List<Question> samples = new ArrayList<>(built.questions().values());
            // 固定随机种子，方便比较同一语料在不同模型下的检索效果。
            Collections.shuffle(samples, new Random(42));
            samples = samples.subList(0, Math.min(50, samples.size()));
            List<float[]> queries = cache.embedBatch(samples.stream().map(Question::question).toList());
            int hits = 0;
            for (int i = 0; i < samples.size(); i++) {
                String qid = samples.get(i).qid();
                if (built.index().search(queries.get(i), 5).stream()
                        .anyMatch(hit -> hit.chunk().qid().equals(qid))) {
                    hits++;
                }
            }
            long queryApiCount = cache.apiCount() - childApiCount;
            // 把未满 200 条的余量也写入缓存后，再结束计时。
            cache.close();
            return new IngestResult(built.childCount(), childApiCount, childHits,
                    (System.nanoTime() - started) / 1_000_000_000.0,
                    built.index().dimension(), built.index().vectorBytes(),
                    samples.size(), hits, queryApiCount, chunkConfig, built.stats());
        }
    }

    public List<MemoryVectorIndex.SearchHit> search(String question) throws IOException {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("搜索问题不能为空");
        }
        try (EmbeddingCache cache = new EmbeddingCache(cachePath, embedder)) {
            BuiltIndex built = build(cache);
            return built.index().search(cache.embed(question), 10);
        }
    }

    public IndexInfo indexInfo() throws IOException {
        try (EmbeddingCache cache = new EmbeddingCache(cachePath, embedder)) {
            BuiltIndex built = build(cache);
            return new IndexInfo(built.childCount(), built.index().dimension());
        }
    }

    public List<List<MemoryVectorIndex.SearchHit>> searchBatch(List<String> questions, int k) throws IOException {
        Objects.requireNonNull(questions, "questions");
        if (k < 0) {
            throw new IllegalArgumentException("k 不能为负数");
        }
        for (String question : questions) {
            if (question == null || question.isBlank()) {
                throw new IllegalArgumentException("搜索问题不能为空");
            }
        }
        if (questions.isEmpty()) {
            return List.of();
        }
        // 一次构建索引并批量编码查询，评测多题时仍使用原有的点积排序。
        try (EmbeddingCache cache = new EmbeddingCache(cachePath, embedder)) {
            BuiltIndex built = build(cache);
            List<float[]> vectors = cache.embedBatch(questions);
            List<List<MemoryVectorIndex.SearchHit>> results = new ArrayList<>(vectors.size());
            for (float[] vector : vectors) {
                results.add(built.index().search(vector, k));
            }
            return List.copyOf(results);
        }
    }

    public ContextSearchResult searchWithParents(String question, int k) throws IOException {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("搜索问题不能为空");
        }
        if (k < 0) {
            throw new IllegalArgumentException("k 不能为负数");
        }
        try (EmbeddingCache cache = new EmbeddingCache(cachePath, embedder)) {
            BuiltIndex built = build(cache);
            List<MemoryVectorIndex.SearchHit> hits = built.index().search(cache.embed(question), k);
            Map<ParentKey, Question> parents = new LinkedHashMap<>();
            for (MemoryVectorIndex.SearchHit hit : hits) {
                ParentKey key = new ParentKey(hit.chunk().qid(), hit.chunk().sourcePath());
                Question parent = built.parents().get(key);
                if (parent == null) {
                    throw new IllegalStateException("找不到命中块对应的父题: " + hit.chunk().chunkId());
                }
                parents.putIfAbsent(key, parent);
            }
            return new ContextSearchResult(hits, parents);
        }
    }

    private BuiltIndex build(EmbeddingCache cache) throws IOException {
        Loader loader = new Loader();
        MdParser mdParser = new MdParser();
        QaParser qaParser = new QaParser();
        QaChunker chunker = new QaChunker(chunkConfig);
        List<Chunk> children = new ArrayList<>();
        Map<String, Question> questions = new LinkedHashMap<>();
        Map<ParentKey, Question> parents = new LinkedHashMap<>();
        for (RawDoc raw : loader.load(root)) {
            for (Question question : qaParser.parse(raw, mdParser.parseFrontMatter(raw))) {
                List<Chunk> chunks = chunker.chunk(question);
                for (Chunk chunk : chunks) {
                    if (chunk.type() == ChunkType.CHILD) {
                        children.add(chunk);
                        questions.putIfAbsent(question.qid(), question);
                        parents.putIfAbsent(new ParentKey(chunk.qid(), chunk.sourcePath()), question);
                    }
                }
            }
        }
        if (children.isEmpty()) {
            throw new IllegalStateException("语料中没有可索引的 CHILD 块");
        }
        List<float[]> vectors = cache.embedBatch(children.stream().map(Chunk::text).toList());
        var lengths = children.stream().mapToInt(chunk -> chunk.text().length()).summaryStatistics();
        long shortCount = children.stream().filter(chunk -> chunk.text().length() < 200).count();
        long longCount = children.stream().filter(chunk -> chunk.text().length() > 800).count();
        long codeCount = children.stream().filter(chunk -> chunk.text().length() > 800 && hasLongCode(chunk.text())).count();
        var stats = new ChunkStats(lengths.getAverage(), lengths.getMin(), lengths.getMax(), shortCount, longCount, codeCount);
        return new BuiltIndex(new MemoryVectorIndex(children, vectors), questions, parents, children.size(), stats);
    }

    private static boolean hasLongCode(String text) {
        int start = -1;
        int offset = 0;
        for (String line : text.split("(?<=\\n)", -1)) {
            if (line.startsWith("```")) {
                if (start < 0) start = offset;
                else {
                    if (offset + line.length() - start > 800) return true;
                    start = -1;
                }
            }
            offset += line.length();
        }
        return start >= 0 && text.length() - start > 800;
    }

    private record BuiltIndex(MemoryVectorIndex index, Map<String, Question> questions,
                              Map<ParentKey, Question> parents, int childCount, ChunkStats stats) {}

    public record ChunkStats(double average, int min, int max, long below200, long above800, long longCode) {}

    public record ParentKey(String qid, String sourcePath) {}

    public record IndexInfo(int chunks, int dimension) {}

    public record ContextSearchResult(List<MemoryVectorIndex.SearchHit> hits, Map<ParentKey, Question> parents) {
        public ContextSearchResult {
            hits = List.copyOf(hits);
            parents = Map.copyOf(parents);
        }
    }

    public record IngestResult(int childCount, long childApiCount, long childCacheHits,
                               double elapsedSeconds, int dimension, long vectorBytes,
                               int sampledQuestions, int retrievalHits, long queryApiCount,
                               ChunkConfig chunkConfig, ChunkStats stats) {
        public double hitRate() {
            return sampledQuestions == 0 ? 0 : (double) retrievalHits / sampledQuestions;
        }
    }
}
