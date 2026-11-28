package dev.rag.generate;

import dev.rag.core.Config;
import dev.rag.core.Question;
import dev.rag.index.MemoryVectorIndex;
import dev.rag.index.RagService;
import dev.rag.index.RerankService;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class ContextAssembler {
    private static final String TRUNCATED = "……（已截断）";
    private static final String CLOSING_FENCE = "\n```\n";
    private static final Pattern PARAGRAPH_BOUNDARY = Pattern.compile("\\r?\\n[\\t ]*\\r?\\n");
    private final Config config;
    private final Retriever retriever;
    private final RerankService reranker;

    public ContextAssembler(Config config, Retriever retriever) {
        this(config, retriever, null);
    }

    public ContextAssembler(Config config, Retriever retriever, RerankService reranker) {
        this.config = Objects.requireNonNull(config, "config");
        this.retriever = Objects.requireNonNull(retriever, "retriever");
        this.reranker = reranker;
    }

    public AssemblyResult assemble(String question) throws IOException {
        if (question == null || question.isBlank()) {
            throw new IllegalArgumentException("问题不能为空");
        }
        RagService.ContextSearchResult search = retriever.search(question, config.contextCandidateK());
        List<MemoryVectorIndex.SearchHit> ranked = new ArrayList<>(search.hits());
        ranked.sort(Comparator.comparingDouble(MemoryVectorIndex.SearchHit::score).reversed());
        long started = System.nanoTime();
        if (reranker != null) ranked = reranker.rerank(question, ranked);
        long rerankMillis = reranker == null ? 0 : (System.nanoTime() - started) / 1_000_000;
        Map<String, MemoryVectorIndex.SearchHit> unique = new LinkedHashMap<>();
        Map<String, Set<String>> questionIds = new HashMap<>();
        for (MemoryVectorIndex.SearchHit hit : ranked) {
            RagService.ParentKey parentKey = new RagService.ParentKey(hit.chunk().qid(), hit.chunk().sourcePath());
            Question parent = search.parents().get(parentKey);
            if (parent == null) {
                throw new IllegalArgumentException("找不到命中块对应的父题: " + hit.chunk().chunkId());
            }
            String key = normalizeTitle(parent.question());
            unique.putIfAbsent(key, hit);
            questionIds.computeIfAbsent(key, ignored -> new HashSet<>()).add(hit.chunk().qid());
        }
        int mergedDuplicates = questionIds.values().stream().mapToInt(ids -> Math.max(0, ids.size() - 1)).sum();

        StringBuilder text = new StringBuilder();
        List<Contribution> contributions = new ArrayList<>();
        List<ContextEntry> entries = new ArrayList<>();
        int skippedTooShort = 0;
        StopReason reason = StopReason.NOT_ENOUGH_CANDIDATES;
        for (MemoryVectorIndex.SearchHit hit : unique.values()) {
            RagService.ParentKey key = new RagService.ParentKey(hit.chunk().qid(), hit.chunk().sourcePath());
            Question parent = search.parents().get(key);
            if (parent == null) {
                throw new IllegalArgumentException("找不到命中块对应的父题: " + hit.chunk().chunkId());
            }
            String header = "[" + (contributions.size() + 1) + "] 来源：《" + parent.question()
                    + "》 分类：" + parent.category() + "\n";
            int remaining = config.contextBudget() - text.length() - header.length() - 2;
            if (remaining < 100) {
                reason = StopReason.BUDGET_EXHAUSTED;
                break;
            }
            TruncatedBody truncated = truncate(Objects.requireNonNull(parent.answerMd(), "answerMd"),
                    Math.min(config.contextBodyChars(), remaining));
            if (truncated.contentLength() < 50) {
                skippedTooShort++;
                continue;
            }
            String body = truncated.text();
            String marker = "[" + (contributions.size() + 1) + "]";
            // 两个分隔字符也计入预算，使实际输出长度与记账一致。
            text.append(header).append(body).append("\n\n");
            contributions.add(new Contribution(parent.qid(), parent.question(), header.length() + body.length() + 2));
            entries.add(new ContextEntry(marker, parent.qid(), parent.question(), body));
            if (contributions.size() == config.contextMaxQuestions()) {
                reason = StopReason.FULL;
                break;
            }
        }
        return new AssemblyResult(search.hits().size(), unique.size(), text.toString(),
                config.contextBudget(), contributions, reason, skippedTooShort, mergedDuplicates, entries, rerankMillis);
    }

    private String normalizeTitle(String title) {
        StringBuilder result = new StringBuilder();
        Objects.requireNonNull(title, "question").toLowerCase(Locale.ROOT).codePoints().forEach(codePoint -> {
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) return;
            switch (codePoint) {
                case '？', '?', '！', '!', '，', ',', '。', '.', '：', ':', '；', ';', '、',
                     '(', ')', '（', '）', '[', ']', '【', '】', '{', '}', '｛', '｝' -> { }
                default -> result.appendCodePoint(codePoint);
            }
        });
        return result.toString();
    }

    private TruncatedBody truncate(String body, int maxChars) {
        if (body.length() <= maxChars) {
            if (fenceCount(body, body.length()) % 2 == 0) {
                return new TruncatedBody(body, body.strip().length());
            }
            if (body.length() + CLOSING_FENCE.length() <= maxChars) {
                return new TruncatedBody(body + CLOSING_FENCE, body.strip().length());
            }
        }
        int limit = Math.max(0, maxChars - TRUNCATED.length());
        int cut = safeCharacterBoundary(body, findBoundary(body, limit));
        if (fenceCount(body, cut) % 2 == 1 && cut + CLOSING_FENCE.length() > limit) {
            // 硬切落在代码块中时先为闭合围栏预留空间。
            cut = safeCharacterBoundary(body, Math.max(0, limit - CLOSING_FENCE.length()));
        }
        String prefix = body.substring(0, cut);
        String closing = fenceCount(prefix, prefix.length()) % 2 == 1 ? CLOSING_FENCE : "";
        return new TruncatedBody(prefix + closing + TRUNCATED, prefix.strip().length());
    }

    private int findBoundary(String text, int limit) {
        int latest = -1;
        Matcher matcher = PARAGRAPH_BOUNDARY.matcher(text);
        while (matcher.find() && matcher.start() <= limit) {
            if (fenceCount(text, matcher.start()) % 2 == 0) {
                latest = matcher.start();
            }
        }
        if (latest >= 0) return latest <= 50 ? limit : latest;
        for (int newline = text.lastIndexOf('\n', Math.min(limit, text.length() - 1));
             newline >= 0; newline = text.lastIndexOf('\n', newline - 1)) {
            int cut = beforeNewline(text, newline);
            if (nextNonblankLineIsUnindented(text, newline + 1) && fenceCount(text, cut) % 2 == 0) {
                return cut <= 50 ? limit : cut;
            }
        }
        for (int newline = text.lastIndexOf('\n', Math.min(limit, text.length() - 1));
             newline >= 0; newline = text.lastIndexOf('\n', newline - 1)) {
            int cut = beforeNewline(text, newline);
            if (fenceCount(text, cut) % 2 == 0) {
                return cut <= 50 ? limit : cut;
            }
        }
        for (int i = Math.min(limit - 1, text.length() - 1); i >= 0; i--) {
            char c = text.charAt(i);
            int cut = i + 1;
            if ((c == '。' || c == '！' || c == '？' || c == '；') && fenceCount(text, cut) % 2 == 0) {
                return cut <= 50 ? limit : cut;
            }
        }
        return limit;
    }

    private int beforeNewline(String text, int newline) {
        return newline > 0 && text.charAt(newline - 1) == '\r' ? newline - 1 : newline;
    }

    private boolean nextNonblankLineIsUnindented(String text, int start) {
        while (start < text.length()) {
            int end = text.indexOf('\n', start);
            if (end < 0) end = text.length();
            String line = text.substring(start, end);
            if (!line.isBlank()) {
                return line.charAt(0) != ' ' && line.charAt(0) != '\t';
            }
            start = end + 1;
        }
        return false;
    }

    private int safeCharacterBoundary(String text, int cut) {
        if (cut > 0 && cut < text.length()
                && Character.isHighSurrogate(text.charAt(cut - 1)) && Character.isLowSurrogate(text.charAt(cut))) {
            cut--;
        }
        if (cut > 0 && cut < text.length() && text.charAt(cut - 1) == '\r' && text.charAt(cut) == '\n') {
            cut--;
        }
        // 硬切也不能把行首围栏的三个反引号拆开。
        int start = text.lastIndexOf('\n', Math.max(0, cut - 1)) + 1;
        int marker = start;
        while (marker < text.length() && (text.charAt(marker) == ' ' || text.charAt(marker) == '\t')) marker++;
        if (text.startsWith("```", marker) && cut > marker && cut < marker + 3) cut = marker;
        return cut;
    }

    private int fenceCount(String text, int end) {
        int count = 0;
        int start = 0;
        while (start < end) {
            int newline = text.indexOf('\n', start);
            int lineEnd = Math.min(newline < 0 ? text.length() : newline, end);
            if (text.substring(start, lineEnd).stripLeading().startsWith("```")) count++;
            if (newline < 0 || newline >= end) break;
            start = newline + 1;
        }
        return count;
    }

    private record TruncatedBody(String text, int contentLength) {}

    @FunctionalInterface
    public interface Retriever {
        RagService.ContextSearchResult search(String question, int k) throws IOException;
    }

    public enum StopReason { FULL, BUDGET_EXHAUSTED, NOT_ENOUGH_CANDIDATES }

    public record Contribution(String qid, String title, int charCount) {}

    public record ContextEntry(String marker, String qid, String title, String text) {}

    public record AssemblyResult(int retrievedCount, int uniqueCount, String text, int totalBudget,
                                 List<Contribution> contributions, StopReason reason, int skippedTooShort,
                                 int mergedDuplicates, List<ContextEntry> entries, long rerankMillis) {
        public AssemblyResult {
            contributions = List.copyOf(contributions);
            entries = List.copyOf(entries);
        }

        public AssemblyResult(int retrievedCount, int uniqueCount, String text, int totalBudget,
                              List<Contribution> contributions, StopReason reason, int skippedTooShort,
                              int mergedDuplicates, List<ContextEntry> entries) {
            this(retrievedCount, uniqueCount, text, totalBudget, contributions, reason, skippedTooShort,
                    mergedDuplicates, entries, 0);
        }

        public AssemblyResult(int retrievedCount, int uniqueCount, String text, int totalBudget,
                              List<Contribution> contributions, StopReason reason, int skippedTooShort,
                              int mergedDuplicates) {
            this(retrievedCount, uniqueCount, text, totalBudget, contributions, reason, skippedTooShort,
                    mergedDuplicates, List.of());
        }

        public AssemblyResult(int retrievedCount, int uniqueCount, String text, int totalBudget,
                              List<Contribution> contributions, StopReason reason) {
            this(retrievedCount, uniqueCount, text, totalBudget, contributions, reason, 0, 0, List.of());
        }

        public AssemblyResult(int retrievedCount, int uniqueCount, String text, int totalBudget,
                              List<Contribution> contributions, StopReason reason, int skippedTooShort) {
            this(retrievedCount, uniqueCount, text, totalBudget, contributions, reason, skippedTooShort, 0, List.of());
        }

        public int totalChars() {
            return text.length();
        }
    }
}
