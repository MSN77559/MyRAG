package dev.rag.core;

import java.util.List;

public record Question(
        String qid,
        String question,
        String section,
        List<String> aliases,
        String category,
        List<String> tags,
        String difficulty,
        String answerMd,
        List<String> keyPoints,
        String sourcePath,
        String updatedAt
) {}
