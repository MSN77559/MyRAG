package dev.rag.prepare;

import dev.rag.core.Question;
import dev.rag.core.RawDoc;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;

public final class QaParser {
    private static final Set<String> CATEGORIES = Set.of(
            "Java", "计算机基础", "数据库", "AI", "分布式", "系统设计", "高性能", "框架",
            "代码质量", "高可用", "Java面试指北");

    public List<Question> parse(RawDoc raw, FrontMatter fm) {
        return parseWithStats(raw, fm).questions();
    }

    // 让验收统计复用同一遍扫描，避免另写一套标题识别规则导致空题计数失真。
    ParseResult parseWithStats(RawDoc raw, FrontMatter fm) {
        Objects.requireNonNull(raw, "raw");
        Objects.requireNonNull(fm, "fm");
        String category = fm.category();
        if (category != null) {
            category = category.strip();
            if (category.startsWith("- ")) {
                category = category.substring(2).strip();
            }
        }
        if ("AI 应用开发".equals(category) || "AI 编程实战".equals(category)) {
            category = "AI";
        }
        if (category == null || !CATEGORIES.contains(category)) {
            return new ParseResult(List.of(), 0);
        }

        String text = Objects.requireNonNull(raw.rawText(), "rawText");
        List<Question> questions = new ArrayList<>();
        String section = "";
        String question = null;
        String questionSection = "";
        int answerStart = 0;
        int offset = 0;
        int skippedEmptyCount = 0;
        boolean inCode = false;
        boolean inFrontMatter = false;
        var lines = text.lines().iterator();
        while (lines.hasNext()) {
            String line = lines.next();
            int lineStart = offset;
            offset += line.length();
            if (offset < text.length() && text.charAt(offset) == '\r') {
                offset++;
            }
            if (offset < text.length() && text.charAt(offset) == '\n') {
                offset++;
            }

            if (lineStart == 0 && line.strip().equals("---")) {
                inFrontMatter = true;
                continue;
            }
            if (inFrontMatter) {
                if (line.strip().equals("---")) {
                    inFrontMatter = false;
                }
                continue;
            }
            if (line.startsWith("```")) {
                inCode = !inCode;
                continue;
            }
            if (inCode) {
                continue;
            }

            String nextQuestion = heading(line, 3);
            String nextSection = heading(line, 2);
            if (nextQuestion == null && nextSection == null) {
                continue;
            }
            if (question != null) {
                skippedEmptyCount += finishQuestion(questions, raw, fm, category,
                        question, questionSection, text.substring(answerStart, lineStart));
            }
            if (nextQuestion != null) {
                question = nextQuestion;
                if (question.startsWith("⭐")) {
                    question = question.substring(1);
                    if (question.startsWith("\uFE0F")) {
                        question = question.substring(1);
                    }
                    question = question.strip();
                }
                questionSection = section;
                answerStart = offset;
            } else {
                question = null;
                section = nextSection;
            }
        }
        if (question != null) {
            skippedEmptyCount += finishQuestion(questions, raw, fm, category,
                    question, questionSection, text.substring(answerStart));
        }
        return new ParseResult(questions, skippedEmptyCount);
    }

    private String heading(String line, int level) {
        String prefix = "#".repeat(level);
        if (!line.startsWith(prefix)) {
            return null;
        }
        if (line.length() > level && !Character.isWhitespace(line.charAt(level))) {
            return null;
        }
        return line.substring(level).strip();
    }

    private int finishQuestion(List<Question> questions, RawDoc raw, FrontMatter fm,
                               String category, String question, String section, String answerMd) {
        if (answerMd.isBlank()) {
            return 1;
        }
        // 保留原文及换行，避免拆题时破坏代码缩进或改变后续切块的字符位置。
        questions.add(new Question(category + "_" + questionHash(question), question, section,
                List.of(), category, fm.tags(), null, answerMd, List.of(), raw.sourcePath(), null));
        return 0;
    }

    private String questionHash(String question) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-1")
                    .digest(question.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 未提供 SHA-1", e);
        }
    }

    record ParseResult(List<Question> questions, int skippedEmptyCount) {
        ParseResult {
            questions = List.copyOf(questions);
        }
    }
}
