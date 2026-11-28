package dev.rag.generate;

import java.util.List;
import java.util.Objects;

public final class ChatSession {
    private String lastQuestion;
    private String lastAnswerSummary;
    private List<String> lastQids = List.of();

    public boolean hasHistory() {
        return lastQuestion != null;
    }

    public void record(String question, String answer, List<String> qids) {
        Objects.requireNonNull(question, "question");
        Objects.requireNonNull(answer, "answer");
        Objects.requireNonNull(qids, "qids");
        int length = Math.min(300, answer.codePointCount(0, answer.length()));
        // 按 Unicode 字符截取，避免把一个补充字符拆成不完整的代理对。
        lastQuestion = question;
        lastAnswerSummary = answer.substring(0, answer.offsetByCodePoints(0, length));
        lastQids = List.copyOf(qids);
    }

    public void reset() {
        lastQuestion = null;
        lastAnswerSummary = null;
        lastQids = List.of();
    }

    public String lastQuestion() { return lastQuestion; }

    public String lastAnswerSummary() { return lastAnswerSummary; }

    public List<String> lastQids() { return lastQids; }
}
