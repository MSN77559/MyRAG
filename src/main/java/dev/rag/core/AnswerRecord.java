package dev.rag.core;

import java.util.List;
import java.util.Objects;

public record AnswerRecord(String answer, List<String> keyPoints, List<Citation> citations,
                           List<String> followups, boolean refused) {
    public AnswerRecord {
        Objects.requireNonNull(answer, "answer");
        keyPoints = List.copyOf(keyPoints);
        citations = List.copyOf(citations);
        followups = List.copyOf(followups);
    }

    public static AnswerRecord insufficient() {
        return new AnswerRecord("资料中没有相关内容", List.of(), List.of(), List.of(), true);
    }

    public record Citation(String marker, String qid, String question) {}
}
