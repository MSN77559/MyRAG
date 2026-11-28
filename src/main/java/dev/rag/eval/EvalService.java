package dev.rag.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.rag.index.MemoryVectorIndex;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

public final class EvalService {
    private final Path path;
    private final BatchRetriever retriever;
    private final ObjectMapper mapper = new ObjectMapper();

    public EvalService(Path path, BatchRetriever retriever) {
        this.path = Objects.requireNonNull(path, "path");
        this.retriever = Objects.requireNonNull(retriever, "retriever");
    }

    public Report evaluate() throws IOException {
        List<EvalQuestion> questions = readQuestions();
        if (questions.isEmpty()) {
            throw new IOException("评测文件中没有题目: " + path);
        }
        List<List<MemoryVectorIndex.SearchHit>> hits = retriever.search(
                questions.stream().map(EvalQuestion::q).toList(), 10);
        if (hits.size() != questions.size()) {
            throw new IllegalStateException("检索结果数量与评测题目数量不一致");
        }

        int answerableCount = 0;
        int hit1 = 0;
        int hit3 = 0;
        int hit5 = 0;
        int hit10 = 0;
        double reciprocalRank = 0;
        Map<String, int[]> groups = new LinkedHashMap<>();
        List<QuestionResult> results = new ArrayList<>();
        for (int i = 0; i < questions.size(); i++) {
            EvalQuestion question = questions.get(i);
            List<MemoryVectorIndex.SearchHit> top = hits.get(i);
            int rank = 0;
            Float top1Score = top.isEmpty() ? null : top.getFirst().score();
            Double bestCoverage = null;
            if (question.answerable()) {
                answerableCount++;
                bestCoverage = 0.0;
                for (int j = 0; j < Math.min(10, top.size()); j++) {
                    String chunkText = normalize(top.get(j).chunk().text());
                    Set<String> chunkBigrams = bigrams(chunkText);
                    double score = 0.0;
                    for (String gold : question.goldQuestions()) {
                        score = Math.max(score, coverageNormalized(gold, chunkText, chunkBigrams));
                    }
                    bestCoverage = Math.max(bestCoverage, score);
                    if (rank == 0 && score >= 0.9) {
                        rank = j + 1;
                    }
                }
                if (rank > 0) {
                    reciprocalRank += 1.0 / rank;
                    if (rank <= 1) hit1++;
                    if (rank <= 3) hit3++;
                    if (rank <= 5) hit5++;
                    hit10++;
                }
                for (String tag : question.tags().stream().distinct().toList()) {
                    int[] counts = groups.computeIfAbsent(tag, k -> new int[2]);
                    if (counts != null) {
                        counts[1]++;
                        if (rank > 0 && rank <= 5) counts[0]++;
                    }
                }
            }
            results.add(new QuestionResult(question.id(), question.q(), question.tags(),
                    question.answerable(), rank, top1Score, bestCoverage));
        }
        Map<String, GroupRecall> grouped = new LinkedHashMap<>();
        groups.forEach((tag, counts) -> grouped.put(tag, new GroupRecall(counts[0], counts[1])));
        return new Report(answerableCount, ratio(hit1, answerableCount), ratio(hit3, answerableCount),
                ratio(hit5, answerableCount), ratio(hit10, answerableCount),
                ratio(reciprocalRank, answerableCount), grouped, results);
    }

    private List<EvalQuestion> readQuestions() throws IOException {
        List<EvalQuestion> questions = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) continue;
                JsonNode node = mapper.readTree(line);
                if (node == null || !node.path("id").isTextual() || node.path("id").asText().isBlank()
                        || !node.path("q").isTextual() || node.path("q").asText().isBlank()
                        || !node.path("answerable").isBoolean() || !node.path("tags").isArray()) {
                    throw new IOException("评测数据字段无效，行号: " + lineNumber);
                }
                boolean answerable = node.path("answerable").booleanValue();
                List<String> goldQuestions = new ArrayList<>();
                JsonNode goldNode = node.path("goldQuestion");
                if (goldNode.isTextual()) goldQuestions.add(normalize(goldNode.textValue()));
                JsonNode goldArray = node.path("goldQuestions");
                if (goldArray.isArray()) {
                    for (JsonNode alternative : goldArray) {
                        if (!alternative.isTextual()) {
                            throw new IOException("goldQuestions 的元素必须是字符串，行号: " + lineNumber);
                        }
                        goldQuestions.add(normalize(alternative.textValue()));
                    }
                } else if (!goldArray.isMissingNode() && !goldArray.isNull()) {
                    throw new IOException("goldQuestions 必须是数组，行号: " + lineNumber);
                }
                // 空目标会匹配所有字符串，必须在计算召回前拒绝。
                goldQuestions.removeIf(String::isEmpty);
                if (answerable && goldQuestions.isEmpty()) {
                    throw new IOException("可回答题缺少有效 goldQuestion 或 goldQuestions，行号: " + lineNumber);
                }
                List<String> tags = new ArrayList<>();
                for (JsonNode tag : node.path("tags")) {
                    if (!tag.isTextual()) {
                        throw new IOException("评测标签必须是字符串，行号: " + lineNumber);
                    }
                    tags.add(tag.textValue());
                }
                questions.add(new EvalQuestion(node.path("id").textValue(), node.path("q").textValue(),
                        List.copyOf(goldQuestions), List.copyOf(tags), answerable));
            }
        }
        return questions;
    }

    static String normalize(String value) {
        StringBuilder result = new StringBuilder();
        value.codePoints().forEach(codePoint -> {
            if (Character.isWhitespace(codePoint) || Character.isSpaceChar(codePoint)) return;
            switch (codePoint) {
                case '~', '⭐', '\uFE0F', '？', '！', '，', '。', '：', '；', '、', '（', '）',
                        '(', ')', '【', '】', '[', ']', '"', '\'', '“', '”', '‘', '’',
                        '`', '*', '_', '#', '>', '|' -> { }
                default -> result.appendCodePoint(codePoint);
            }
        });
        return result.toString().toLowerCase(Locale.ROOT);
    }

    static Set<String> bigrams(String text) {
        Set<String> pairs = new HashSet<>();
        for (int start = 0; start < text.length();) {
            int middle = text.offsetByCodePoints(start, 1);
            if (middle == text.length()) break;
            int end = text.offsetByCodePoints(middle, 1);
            pairs.add(text.substring(start, end));
            start = middle;
        }
        return pairs;
    }

    static double coverage(String gold, String chunkText) {
        String normalizedChunk = normalize(chunkText);
        return coverageNormalized(normalize(gold), normalizedChunk, bigrams(normalizedChunk));
    }

    private static double coverageNormalized(String gold, String chunkText, Set<String> chunkBigrams) {
        if (gold.isEmpty()) return 0.0;
        Set<String> goldBigrams = bigrams(gold);
        if (goldBigrams.isEmpty()) return chunkText.contains(gold) ? 1.0 : 0.0;
        long common = goldBigrams.stream().filter(chunkBigrams::contains).count();
        return (double) common / goldBigrams.size();
    }

    private static double ratio(double numerator, int denominator) {
        return denominator == 0 ? 0 : numerator / denominator;
    }

    @FunctionalInterface
    public interface BatchRetriever {
        List<List<MemoryVectorIndex.SearchHit>> search(List<String> questions, int k) throws IOException;
    }

    private record EvalQuestion(String id, String q, List<String> goldQuestions, List<String> tags, boolean answerable) {}

    public record QuestionResult(String id, String q, List<String> tags, boolean answerable,
                                 int rank, Float top1Score, Double bestCoverage) {}

    public record GroupRecall(int hits, int total) {
        public double recall() {
            return ratio(hits, total);
        }
    }

    public record Report(int answerableCount, double recall1, double recall3, double recall5,
                         double recall10, double mrr, Map<String, GroupRecall> groups,
                         List<QuestionResult> questions) {
        public Report {
            groups = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(groups));
            questions = List.copyOf(questions);
        }
    }
}
