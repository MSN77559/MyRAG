package dev.rag.generate;

import dev.rag.core.AnswerRecord;
import dev.rag.core.Config;
import dev.rag.index.RagService;
import dev.rag.index.RerankService;

import java.io.IOException;
import java.util.Objects;

public final class AskService {
    private static final float MIN_SCORE = 0.25f;
    private final Config config;
    private final ContextAssembler.Retriever retriever;
    private final Generator generator;
    private final RerankService reranker;

    public AskService(Config config, ContextAssembler.Retriever retriever, Generator generator) {
        this(config, retriever, generator, null);
    }

    public AskService(Config config, ContextAssembler.Retriever retriever, Generator generator, RerankService reranker) {
        this.config = Objects.requireNonNull(config, "config");
        this.retriever = Objects.requireNonNull(retriever, "retriever");
        this.generator = Objects.requireNonNull(generator, "generator");
        this.reranker = reranker;
    }

    public AskResult ask(String question) throws IOException {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        RagService.ContextSearchResult search = retriever.search(question, config.contextCandidateK());
        ContextAssembler assembler = new ContextAssembler(config, (ignored, k) -> search, reranker);
        ContextAssembler.AssemblyResult context = assembler.assemble(question);
        Float top1 = search.hits().stream().map(hit -> hit.score()).max(Float::compare).orElse(null);
        // 极低分或没有可用资料时不请求模型，其余问题交给资料约束下的生成层判断。
        if (top1 == null || top1 < MIN_SCORE || context.contributions().isEmpty()) {
            return new AskResult(context, top1, AnswerRecord.insufficient());
        }
        return new AskResult(context, top1, generator.generate(question, context));
    }

    @FunctionalInterface
    public interface Generator {
        AnswerRecord generate(String question, ContextAssembler.AssemblyResult context);
    }

    public record AskResult(ContextAssembler.AssemblyResult context, Float top1Score, AnswerRecord answer) {}
}
