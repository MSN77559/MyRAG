package dev.rag.index;

import dev.rag.core.Chunk;
import dev.rag.core.ChunkType;
import dev.rag.core.Question;
import dev.rag.core.RawDoc;
import dev.rag.prepare.Loader;
import dev.rag.prepare.MdParser;
import dev.rag.prepare.QaChunker;
import dev.rag.prepare.QaParser;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class SparseService {
    private final Path root;

    public SparseService(Path root) {
        this.root = Objects.requireNonNull(root, "root");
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
        Loader loader = new Loader();
        MdParser mdParser = new MdParser();
        QaParser qaParser = new QaParser();
        QaChunker chunker = new QaChunker();
        List<Chunk> children = new ArrayList<>();
        for (RawDoc raw : loader.load(root)) {
            for (Question question : qaParser.parse(raw, mdParser.parseFrontMatter(raw))) {
                for (Chunk chunk : chunker.chunk(question)) {
                    if (chunk.type() == ChunkType.CHILD) {
                        children.add(chunk);
                    }
                }
            }
        }
        if (children.isEmpty()) {
            throw new IllegalStateException("语料中没有可索引的 CHILD 块");
        }
        Bm25Index index = new Bm25Index(children);
        List<List<MemoryVectorIndex.SearchHit>> results = new ArrayList<>(questions.size());
        for (String question : questions) {
            results.add(index.search(question, k));
        }
        return List.copyOf(results);
    }
}
