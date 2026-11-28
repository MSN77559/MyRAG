package dev.rag.http;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dev.rag.core.AnswerRecord;
import dev.rag.core.Config;
import dev.rag.eval.EvalService;
import dev.rag.generate.AnswerChecker;
import dev.rag.generate.AskService;
import dev.rag.generate.ChatSession;
import dev.rag.generate.ContextAssembler;
import dev.rag.generate.LlmGenerator;
import dev.rag.generate.QueryRewriter;
import dev.rag.index.MemoryVectorIndex;
import dev.rag.index.RagService;
import dev.rag.index.RerankService;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class RagHttpServer implements AutoCloseable {
    private final HttpServer server;
    private final ExecutorService executor;
    private final RagService rag;
    private final Path evalPath;
    private final RagService.IndexInfo indexInfo;
    private final Object retrievalLock = new Object();
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final ObjectMapper mapper = new ObjectMapper();
    private final QueryRewriter rewriter;
    private final LlmGenerator generator;
    private final AnswerChecker checker = new AnswerChecker();
    private final RerankService reranker;

    public RagHttpServer(int port, RagService rag, LlmGenerator.CompletionClient chat, Path evalPath)
            throws IOException {
        this(port, rag, chat, evalPath, null);
    }

    public RagHttpServer(int port, RagService rag, LlmGenerator.CompletionClient chat, Path evalPath,
                         RerankService reranker) throws IOException {
        this.reranker = reranker;
        this.rag = Objects.requireNonNull(rag, "rag");
        this.evalPath = Objects.requireNonNull(evalPath, "evalPath");
        Objects.requireNonNull(chat, "chat");
        this.rewriter = new QueryRewriter(chat);
        this.generator = new LlmGenerator(chat);
        this.indexInfo = rag.indexInfo();
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        this.executor = Executors.newFixedThreadPool(8);
        server.setExecutor(executor);
        server.createContext("/", this::handle);
    }

    public void start() {
        server.start();
    }

    public int port() {
        return server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
        executor.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            switch (path) {
                case "/" -> {
                    if (!method.equals("GET")) { methodNotAllowed(exchange, "GET"); return; }
                    try (var resource = RagHttpServer.class.getResourceAsStream("/web/index.html")) {
                        if (resource == null) { sendError(exchange, 404, "页面不存在"); return; }
                        byte[] bytes = resource.readAllBytes();
                        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                        exchange.sendResponseHeaders(200, bytes.length);
                        exchange.getResponseBody().write(bytes);
                    }
                }
                case "/api/health" -> {
                    if (!method.equals("GET")) { methodNotAllowed(exchange, "GET"); return; }
                    ObjectNode health = mapper.createObjectNode().put("status", "ok")
                            .put("chunks", indexInfo.chunks()).put("dimension", indexInfo.dimension());
                    send(exchange, 200, health);
                }
                case "/api/ask" -> {
                    if (!method.equals("POST")) { methodNotAllowed(exchange, "POST"); return; }
                    JsonNode request;
                    try {
                        request = mapper.readTree(exchange.getRequestBody());
                    } catch (JsonProcessingException e) {
                        sendError(exchange, 400, "请求体不是有效 JSON");
                        return;
                    }
                    if (request == null || !request.isObject() || !request.path("question").isTextual()
                            || request.path("question").textValue().isBlank()) {
                        sendError(exchange, 400, "question 必须是非空字符串");
                        return;
                    }
                    JsonNode sessionNode = request.get("sessionId");
                    if (sessionNode != null && !sessionNode.isNull()
                            && (!sessionNode.isTextual() || sessionNode.textValue().isBlank())) {
                        sendError(exchange, 400, "sessionId 必须是非空字符串");
                        return;
                    }
                    String sessionId = sessionNode == null || sessionNode.isNull() ? null : sessionNode.textValue();
                    send(exchange, 200, ask(request.path("question").textValue().strip(), sessionId));
                }
                case "/api/eval" -> {
                    if (!method.equals("GET")) { methodNotAllowed(exchange, "GET"); return; }
                    send(exchange, 200, evaluate());
                }
                default -> sendError(exchange, 404, "路径不存在");
            }
        } catch (Exception e) {
            // 避免把第三方响应、路径或密钥等内部细节暴露给 HTTP 调用方。
            sendError(exchange, 500, "服务处理失败");
        } finally {
            exchange.close();
        }
    }

    private ObjectNode ask(String question, String sessionId) throws IOException {
        if (sessionId == null) {
            return answer(question, question, null);
        }
        Session session = sessions.computeIfAbsent(sessionId, ignored -> new Session());
        // 同一会话串行处理，防止并发追问覆盖历史。
        synchronized (session) {
            String rewritten = rewriter.rewrite(question, session.history);
            return answer(question, rewritten, session);
        }
    }

    private ObjectNode answer(String original, String query, Session session) throws IOException {
        AskService ask = new AskService(new Config(), (question, k) -> {
            RagService.ContextSearchResult result;
            // 现有 JSONL 缓存在多个请求间共享；串行化检索避免并发追加冲突。
            synchronized (retrievalLock) {
                result = rag.searchWithParents(question, k);
            }
            if (session == null || session.usedQids.isEmpty()) return result;
            List<MemoryVectorIndex.SearchHit> filtered = result.hits().stream()
                    .filter(hit -> !session.usedQids.contains(hit.chunk().qid())).toList();
            return new RagService.ContextSearchResult(filtered, result.parents());
        }, generator::generate, reranker);
        AskService.AskResult result = ask.ask(query);
        AnswerRecord answer = result.answer();
        ContextAssembler.AssemblyResult context = result.context();
        AnswerChecker.CheckReport report = checker.check(answer, context);
        if (session != null) {
            List<String> qids = context.entries().stream().map(ContextAssembler.ContextEntry::qid).distinct().toList();
            session.history.record(query, answer.answer(), qids);
            session.usedQids.addAll(qids);
        }

        ObjectNode json = mapper.createObjectNode().put("answer", answer.answer());
        ArrayNode keyPoints = json.putArray("keyPoints");
        answer.keyPoints().forEach(keyPoints::add);
        ArrayNode citations = json.putArray("citations");
        for (AnswerRecord.Citation citation : answer.citations()) {
            citations.addObject().put("marker", citation.marker()).put("question", citation.question());
        }
        ArrayNode followups = json.putArray("followups");
        answer.followups().forEach(followups::add);
        json.put("refused", answer.refused());
        if (query.equals(original)) json.putNull("rewritten");
        else json.put("rewritten", query);
        json.putObject("check").put("markersValid", report.markersValid())
                .put("uncitedSentences", report.uncitedSentences().size())
                .put("missingNumbersHard", report.missingNumbersHard().size())
                .put("missingNumbersSoft", report.missingNumbersSoft().size());
        json.putObject("stats").put("candidates", context.retrievedCount())
                .put("distinct", context.uniqueCount()).put("selected", context.contributions().size())
                .put("totalChars", context.totalChars()).put("rerankMillis", context.rerankMillis());
        return json;
    }

    private ObjectNode evaluate() throws IOException {
        EvalService evaluator = new EvalService(evalPath, (questions, k) -> {
            synchronized (retrievalLock) {
                return rag.searchBatch(questions, k);
            }
        });
        EvalService.Report report = evaluator.evaluate();
        ObjectNode json = mapper.createObjectNode().put("recall1", report.recall1()).put("recall3", report.recall3())
                .put("recall5", report.recall5()).put("recall10", report.recall10()).put("mrr", report.mrr());
        ObjectNode groups = json.putObject("groups");
        report.groups().forEach((tag, group) -> groups.putObject(tag).put("recall5", group.recall())
                .put("hits", group.hits()).put("total", group.total()));
        return json;
    }

    private void methodNotAllowed(HttpExchange exchange, String allowed) throws IOException {
        exchange.getResponseHeaders().set("Allow", allowed);
        sendError(exchange, 405, "请求方法不支持");
    }

    private void sendError(HttpExchange exchange, int status, String message) throws IOException {
        send(exchange, status, mapper.createObjectNode().put("error", message));
    }

    private void send(HttpExchange exchange, int status, JsonNode json) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(json);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static final class Session {
        private final ChatSession history = new ChatSession();
        private final Set<String> usedQids = new HashSet<>();
    }
}
