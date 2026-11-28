package dev.rag.cli;

import dev.rag.core.Chunk;
import dev.rag.core.ChunkType;
import dev.rag.core.Config;
import dev.rag.core.AnswerRecord;
import dev.rag.core.Question;
import dev.rag.core.RawDoc;
import dev.rag.eval.EvalService;
import dev.rag.eval.RrfSweepService;
import dev.rag.generate.ContextAssembler;
import dev.rag.generate.AskService;
import dev.rag.generate.AnswerChecker;
import dev.rag.generate.ChatClient;
import dev.rag.generate.ChatSession;
import dev.rag.generate.LlmGenerator;
import dev.rag.generate.QueryRewriter;
import dev.rag.http.RagHttpServer;
import dev.rag.index.ApiEmbedder;
import dev.rag.index.HybridService;
import dev.rag.index.MemoryVectorIndex;
import dev.rag.index.RagService;
import dev.rag.index.SparseService;
import dev.rag.index.RerankService;
import dev.rag.prepare.Loader;
import dev.rag.prepare.MdParser;
import dev.rag.prepare.QaChunker;
import dev.rag.prepare.QaParser;

import java.io.IOException;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

public final class Main {
    private Main() {}

    public static void main(String[] args) throws IOException {
        if (args.length == 0) {
            throw new IllegalArgumentException("用法: build [语料目录] | ingest | search <问题> | context <问题> | ask <问题> | chat | eval | sweep-rrf | serve");
        }
        switch (args[0]) {
            case "build" -> {
                if (args.length > 2) {
                    throw new IllegalArgumentException("用法: build [语料目录]");
                }
                build(args);
            }
            case "ingest" -> {
                if (args.length != 1) {
                    throw new IllegalArgumentException("用法: ingest");
                }
                printIngest(service().ingest());
            }
            case "search" -> {
                if (args.length < 2) {
                    throw new IllegalArgumentException("用法: search <问题>");
                }
                String query = queryArgument(args);
                printSearch(service().search(query));
            }
            case "context" -> {
                if (args.length < 2) {
                    throw new IllegalArgumentException("用法: context <问题>");
                }
                String query = queryArgument(args);
                ContextAssembler assembler = new ContextAssembler(new Config(), service()::searchWithParents, reranker());
                ContextAssembler.AssemblyResult context = assembler.assemble(query);
                printContext(context);
            }
            case "ask" -> {
                if (args.length < 2) {
                    throw new IllegalArgumentException("用法: ask <问题>");
                }
                String query = queryArgument(args);
                Config.ChatSettings chat = Config.chatFromEnvironment();
                LlmGenerator generator = new LlmGenerator(new ChatClient(chat)::complete);
                AskService ask = new AskService(new Config(), service()::searchWithParents, generator::generate, reranker());
                printAsk(ask.ask(query));
            }
            case "chat" -> {
                if (args.length != 1) {
                    throw new IllegalArgumentException("用法: chat");
                }
                chat();
            }
            case "serve" -> {
                if (args.length != 1) {
                    throw new IllegalArgumentException("用法: serve");
                }
                serve();
            }
            case "eval" -> {
                String mode = "dense";
                int rrfK = 60;
                int denseK = 30;
                int sparseK = 10;
                boolean modeSpecified = false;
                boolean kSpecified = false;
                boolean denseKSpecified = false;
                boolean sparseKSpecified = false;
                boolean useRerank = false;
                boolean useRewrite = false;
                for (int i = 1; i < args.length; i++) {
                    if ("--rerank".equals(args[i]) && !useRerank) {
                        useRerank = true;
                    } else if ("--rewrite".equals(args[i]) && !useRewrite) {
                        useRewrite = true;
                    } else if ("--mode".equals(args[i]) && !modeSpecified && i + 1 < args.length) {
                        mode = args[++i];
                        modeSpecified = true;
                    } else if ("--k".equals(args[i]) && !kSpecified && i + 1 < args.length) {
                        try {
                            rrfK = Integer.parseInt(args[++i]);
                        } catch (NumberFormatException e) {
                            throw new IllegalArgumentException("RRF k 必须是非负整数", e);
                        }
                        if (rrfK < 0) {
                            throw new IllegalArgumentException("RRF k 必须是非负整数");
                        }
                        kSpecified = true;
                    } else if ("--dense-k".equals(args[i]) && !denseKSpecified && i + 1 < args.length) {
                        denseK = positiveCount(args[++i], "--dense-k");
                        denseKSpecified = true;
                    } else if ("--sparse-k".equals(args[i]) && !sparseKSpecified && i + 1 < args.length) {
                        sparseK = positiveCount(args[++i], "--sparse-k");
                        sparseKSpecified = true;
                    } else {
                        throw new IllegalArgumentException("用法: eval [--mode dense|sparse|hybrid] [--k n] [--dense-k n] [--sparse-k n]");
                    }
                }
                if (kSpecified && !"hybrid".equals(mode)) {
                    throw new IllegalArgumentException("--k 仅支持 --mode hybrid");
                }
                if ((denseKSpecified || sparseKSpecified) && !"hybrid".equals(mode)) {
                    throw new IllegalArgumentException("--dense-k 和 --sparse-k 仅支持 --mode hybrid");
                }
                Path root = Path.of("data", "docs", "JavaGuide", "docs");
                EvalService.BatchRetriever retriever = switch (mode) {
                    case "dense" -> service()::searchBatch;
                    case "sparse" -> new SparseService(root)::searchBatch;
                    case "hybrid" -> new HybridService(service()::searchBatch,
                            new SparseService(root)::searchBatch, rrfK, denseK, sparseK)::searchBatch;
                    default -> throw new IllegalArgumentException("未知评测模式: " + mode
                            + "；请使用 dense、sparse 或 hybrid");
                };
                if (useRerank) {
                    if ("sparse".equals(mode)) throw new IllegalArgumentException("--rerank 仅支持 dense 或 hybrid 模式");
                    RerankService rerank = reranker();
                    if (rerank == null) {
                        System.out.println("未配置 RAG_RERANK_API_KEY，rerank 已禁用");
                    } else {
                        EvalService.BatchRetriever original = retriever;
                        retriever = (questions, k) -> {
                            var candidates = original.search(questions, Math.max(k, rerank.topN()));
                            var results = new java.util.ArrayList<List<MemoryVectorIndex.SearchHit>>();
                            for (int i = 0; i < questions.size(); i++) {
                                var ranked = rerank.rerank(questions.get(i), candidates.get(i));
                                results.add(ranked.subList(0, Math.min(k, ranked.size())));
                            }
                            return results;
                        };
                    }
                }
                if (useRewrite) {
                    QueryRewriter rewriter = termRewriter();
                    EvalService.BatchRetriever original = retriever;
                    retriever = (questions, k) -> original.search(questions.stream().map(question -> {
                        String query = rewriter.expandTerms(question);
                        System.out.println("（检索查询：" + query + "）");
                        return query;
                    }).toList(), k);
                }
                EvalService evaluator = new EvalService(Path.of("data", "eval", "questions.jsonl"),
                        retriever);
                EvalService.Report report = evaluator.evaluate();
                System.out.println("评测模式: " + mode);
                if ("hybrid".equals(mode)) {
                    System.out.println("RRF k: " + rrfK);
                    System.out.println("dense 候选数: " + denseK);
                    System.out.println("sparse 候选数: " + sparseK);
                }
                printEval(report);
                System.out.printf(Locale.ROOT, "%s | Recall@1 %.2f%% | Recall@5 %.2f%% | MRR %.4f%n",
                        mode, report.recall1() * 100, report.recall5() * 100, report.mrr());
            }
            case "sweep-rrf" -> {
                if (args.length != 1) {
                    throw new IllegalArgumentException("用法: sweep-rrf");
                }
                Path root = Path.of("data", "docs", "JavaGuide", "docs");
                RrfSweepService sweep = new RrfSweepService(Path.of("data", "eval", "questions.jsonl"),
                        service()::searchBatch, new SparseService(root)::searchBatch);
                printSweep(sweep.sweep());
            }
            default -> throw new IllegalArgumentException("用法: build [语料目录] | ingest | search <问题> | context <问题> | ask <问题> | chat | eval | sweep-rrf | serve");
        }
    }

    private static void serve() throws IOException {
        Config.ChatSettings settings = Config.chatFromEnvironment();
        ChatClient client = new ChatClient(settings);
        try (RagHttpServer http = new RagHttpServer(8080, service(), client::complete,
                Path.of("data", "eval", "questions.jsonl"), reranker())) {
            Thread shutdown = new Thread(http::close, "rag-http-shutdown");
            Runtime.getRuntime().addShutdownHook(shutdown);
            try {
                http.start();
                System.out.println("HTTP 服务已启动: http://localhost:8080");
                new CountDownLatch(1).await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    Runtime.getRuntime().removeShutdownHook(shutdown);
                } catch (IllegalStateException ignored) {
                    // JVM 正在退出时由已注册的钩子关闭服务。
                }
            }
        }
    }

    private static void chat() throws IOException {
        Config.ChatSettings settings = Config.chatFromEnvironment();
        ChatClient client = new ChatClient(settings);
        QueryRewriter rewriter = new QueryRewriter(client::complete);
        LlmGenerator generator = new LlmGenerator(client::complete);
        AskService ask = new AskService(new Config(), service()::searchWithParents, generator::generate, reranker());
        ChatSession session = new ChatSession();
        Reader input = System.console() == null
                ? new InputStreamReader(System.in, StandardCharsets.UTF_8) : System.console().reader();
        BufferedReader reader = new BufferedReader(input);
        while (true) {
            System.out.print("你> ");
            System.out.flush();
            String line = reader.readLine();
            if (line == null) break;
            String question = line.strip();
            if (question.equalsIgnoreCase("exit") || question.equalsIgnoreCase("quit")) break;
            if (question.isEmpty()) continue;
            String rewritten = rewriter.rewrite(question, session);
            if (!rewritten.equals(question)) {
                System.out.println("（已改写为：" + rewritten + "）");
            }
            AskService.AskResult result = ask.ask(rewritten);
            printAsk(result);
            // 仅记录实际组装并被回答引用的来源，避免把无效编号写入会话。
            List<String> qids = result.answer().citations().stream()
                    .flatMap(citation -> result.context().entries().stream()
                            .filter(entry -> entry.marker().equals(citation.marker())))
                    .map(ContextAssembler.ContextEntry::qid).distinct().toList();
            session.record(rewritten, result.answer().answer(), qids);
        }
    }

    private static int positiveCount(String value, String option) {
        try {
            int count = Integer.parseInt(value);
            if (count > 0) {
                return count;
            }
        } catch (NumberFormatException ignored) {
            // 统一报告参数错误，避免暴露与命令用法无关的异常细节。
        }
        throw new IllegalArgumentException(option + " 必须是正整数");
    }

    private static QueryRewriter termRewriter() {
        return new QueryRewriter(new ChatClient(Config.chatFromEnvironment())::complete);
    }

    private static String queryArgument(String[] args) {
        var words = Arrays.asList(Arrays.copyOfRange(args, 1, args.length));
        boolean rewrite = words.contains("--rewrite");
        String question = String.join(" ", words.stream().filter(word -> !word.equals("--rewrite")).toList());
        if (question.isBlank()) throw new IllegalArgumentException("问题不能为空");
        if (!rewrite) return question;
        String query = termRewriter().expandTerms(question);
        System.out.println("（检索查询：" + query + "）");
        return query;
    }

    private static void build(String[] args) throws IOException {
        Path root = args.length == 2 ? Path.of(args[1]) : Path.of("data", "docs", "JavaGuide", "docs");

        Loader loader = new Loader();
        MdParser mdParser = new MdParser();
        QaParser qaParser = new QaParser();
        QaChunker chunker = new QaChunker();
        int questionCount = 0;
        int parentCount = 0;
        int childCount = 0;
        int discardedCount = 0;

        for (RawDoc raw : loader.load(root)) {
            for (Question question : qaParser.parse(raw, mdParser.parseFrontMatter(raw))) {
                questionCount++;
                List<Chunk> chunks = chunker.chunk(question);
                if (chunks.isEmpty()) {
                    discardedCount++;
                }
                for (Chunk chunk : chunks) {
                    if (chunk.type() == ChunkType.PARENT) {
                        parentCount++;
                    } else if (chunk.type() == ChunkType.CHILD) {
                        childCount++;
                    }
                }
            }
        }

        System.out.println("题目数: " + questionCount);
        System.out.println("父块数: " + parentCount);
        System.out.println("子块数: " + childCount);
        System.out.println("丢弃数: " + discardedCount);
    }

    private static RagService service() {
        return new RagService(Path.of("data", "docs", "JavaGuide", "docs"),
                Path.of("data", "cache", "embeddings.jsonl"), ApiEmbedder.fromEnvironment());
    }

    private static RerankService reranker() throws IOException {
        return RerankService.fromSettings(Config.rerankSettings());
    }

    private static void printIngest(RagService.IngestResult result) {
        var config = result.chunkConfig();
        var stats = result.stats();
        System.out.println("参数: target=" + config.target() + " maxParagraph=" + config.maxParagraph() + " max=" + config.maxChunkLength());
        System.out.println("子块数: " + result.childCount());
        System.out.printf(Locale.ROOT, "平均长度: %.2f / 最短: %d / 最长: %d / <200: %d / >800: %d%n",
                stats.average(), stats.min(), stats.max(), stats.below200(), stats.above800());
        System.out.printf(Locale.ROOT, ">800 中长代码块: %d / %d (%.2f%%)%n", stats.longCode(), stats.above800(),
                stats.above800() == 0 ? 0 : 100.0 * stats.longCode() / stats.above800());
        System.out.println("新调 API 条数: " + result.childApiCount());
        System.out.println("缓存命中条数: " + result.childCacheHits());
        System.out.printf(Locale.ROOT, "耗时: %.2f 秒%n", result.elapsedSeconds());
        System.out.println("维度: " + result.dimension());
        System.out.printf(Locale.ROOT, "向量内存: %.2f MB%n", result.vectorBytes() / 1024.0 / 1024.0);
        System.out.printf(Locale.ROOT, "self-retrieval 命中率: %.2f%% (%d/%d)%n",
                result.hitRate() * 100, result.retrievalHits(), result.sampledQuestions());
        System.out.println("查询新调 API 条数: " + result.queryApiCount());
    }

    private static void printSearch(List<MemoryVectorIndex.SearchHit> hits) {
        for (MemoryVectorIndex.SearchHit hit : hits) {
            String text = hit.chunk().text().replace('\r', ' ').replace('\n', ' ');
            int length = Math.min(60, text.codePointCount(0, text.length()));
            String preview = text.substring(0, text.offsetByCodePoints(0, length));
            System.out.printf(Locale.ROOT, "[%.4f] %s %s%n", hit.score(), hit.chunk().chunkId(), preview);
        }
    }

    private static void printContext(ContextAssembler.AssemblyResult context) {
        printContextStats(context);
        System.out.println("\n完整组装文本:");
        System.out.println(context.text());
    }

    private static void printContextStats(ContextAssembler.AssemblyResult context) {
        System.out.println("候选 " + context.retrievedCount() + " → 去重后 " + context.uniqueCount()
                + " 道 → 装入 " + context.contributions().size() + " 道（原因：" + context.reason()
                + "） → 总长 " + context.totalChars() + " / " + context.totalBudget()
                + " → skippedTooShort=" + context.skippedTooShort()
                + " → rerank 耗时=" + context.rerankMillis() + " ms"
                + (context.mergedDuplicates() > 0 ? " → mergedDuplicates=" + context.mergedDuplicates() : ""));
        for (int i = 0; i < context.contributions().size(); i++) {
            ContextAssembler.Contribution item = context.contributions().get(i);
            System.out.println("[" + (i + 1) + "] " + item.title() + ": " + item.charCount() + " 字符");
        }
    }

    private static void printAsk(AskService.AskResult result) {
        printContextStats(result.context());
        System.out.println("top1 分数: " + (result.top1Score() == null ? "-"
                : String.format(Locale.ROOT, "%.4f", result.top1Score())));
        AnswerRecord answer = result.answer();
        System.out.println("answer: " + answer.answer());
        System.out.println("keyPoints:");
        for (String point : answer.keyPoints()) {
            System.out.println("  - " + point);
        }
        System.out.println("citations:");
        for (AnswerRecord.Citation citation : answer.citations()) {
            System.out.println("  " + citation.marker() + " " + citation.qid() + " " + citation.question());
        }
        System.out.println("refused: " + answer.refused());
        if (answer.refused()) {
            System.out.println("校验: 已跳过（refused=true）");
            return;
        }
        AnswerChecker.CheckReport report = new AnswerChecker().check(answer, result.context());
        System.out.println("校验: 引用有效=" + (report.markersValid() ? "是" : "否")
                + " | 未引用句子=" + report.uncitedSentences().size()
                + " | 数字越界 hard=" + report.missingNumbersHard().size()
                + " soft=" + report.missingNumbersSoft().size());
        for (String marker : report.badMarkers()) {
            System.out.println("  无效引用: " + marker);
        }
        for (String number : report.missingNumbersHard()) {
            System.out.println("  数字越界 hard: " + number);
        }
    }

    private static void printEval(EvalService.Report report) {
        System.out.println("可回答题数: " + report.answerableCount());
        System.out.printf(Locale.ROOT, "Recall@1 : %.2f%%%n", report.recall1() * 100);
        System.out.printf(Locale.ROOT, "Recall@3 : %.2f%%%n", report.recall3() * 100);
        System.out.printf(Locale.ROOT, "Recall@5 : %.2f%%%n", report.recall5() * 100);
        System.out.printf(Locale.ROOT, "Recall@10: %.2f%%%n", report.recall10() * 100);
        System.out.printf(Locale.ROOT, "MRR      : %.4f%n%n", report.mrr());
        System.out.println("按标签分组的 Recall@5:");
        report.groups().forEach((tag, group) -> {
            if (group.total() == 0) {
                System.out.println(tag + ": - (0/0)");
            } else {
                System.out.printf(Locale.ROOT, "%s: %.2f%% (%d/%d)%n",
                        tag, group.recall() * 100, group.hits(), group.total());
            }
        });
        System.out.println("\n逐题结果（id / tags / 排名 / top10 最高覆盖率 / 问题前30字）:");
        for (EvalService.QuestionResult result : report.questions()) {
            String question = result.q().replace('\r', ' ').replace('\n', ' ');
            int length = Math.min(30, question.codePointCount(0, question.length()));
            String preview = question.substring(0, question.offsetByCodePoints(0, length));
            String rank = result.rank() == 0 ? "-" : Integer.toString(result.rank());
            String coverage = result.bestCoverage() == null ? "-"
                    : String.format(Locale.ROOT, "%.2f%%", result.bestCoverage() * 100);
            System.out.println("  " + result.id() + " / " + String.join(",", result.tags())
                    + " / " + rank + " / " + coverage + " / " + preview);
        }
        System.out.println("无答案题的 top1 分数:");
        for (EvalService.QuestionResult result : report.questions()) {
            if (!result.answerable()) {
                String score = result.top1Score() == null ? "-"
                        : String.format(Locale.ROOT, "%.4f", result.top1Score());
                System.out.println(result.id() + ": " + score);
            }
        }
    }

    private static void printSweep(List<RrfSweepService.SweepResult> results) {
        System.out.printf(Locale.ROOT, "%-6s %-12s %-12s %s%n", "k", "Recall@1", "Recall@5", "MRR");
        for (RrfSweepService.SweepResult result : results) {
            System.out.printf(Locale.ROOT, "%-6d %-12s %-12s %.4f%n", result.k(),
                    String.format(Locale.ROOT, "%.2f%%", result.recall1() * 100),
                    String.format(Locale.ROOT, "%.2f%%", result.recall5() * 100), result.mrr());
        }
        System.out.println("MRR 最高的 k: " + String.join(", ", RrfSweepService.bestK(results).stream()
                .map(String::valueOf).toList()));
    }
}
