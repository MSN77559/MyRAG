package dev.rag.prepare;

import dev.rag.core.Chunk;
import dev.rag.core.Question;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class QaChunker {
    private static final int MIN_ANSWER_LENGTH = 50;
    private final ChunkConfig cfg;

    public QaChunker() { this(ChunkConfig.fromEnvironment()); }
    public QaChunker(ChunkConfig cfg) { this.cfg = Objects.requireNonNull(cfg, "cfg"); }

    public List<Chunk> chunk(Question q) {
        Objects.requireNonNull(q, "q");
        String answer = Objects.requireNonNull(q.answerMd(), "answerMd");
        if (answer.length() < MIN_ANSWER_LENGTH) {
            return List.of();
        }

        Scan scan = scan(answer);
        List<Chunk> chunks = new ArrayList<>();
        chunks.add(Chunk.parent(q.qid(), null, answer, List.of(), q.sourcePath()));
        String prefix = "【题目】" + q.question() + "\n【章】"
                + (q.section() == null ? "" : q.section()) + "\n";

        List<Integer> boundaries = new ArrayList<>();
        boundaries.add(0);
        boundaries.addAll(scan.headings());
        boundaries.add(answer.length());
        int ordinal = 0;
        for (int i = 0; i + 1 < boundaries.size(); i++) {
            int start = boundaries.get(i);
            int end = boundaries.get(i + 1);
            if (start == end || answer.substring(start, end).isBlank()) {
                continue;
            }
            List<Span> paragraphs = paragraphs(answer, start, end, scan.blankLines());
            boolean hasLongParagraph = paragraphs.stream()
                    .anyMatch(span -> span.length() > cfg.maxParagraph());
            List<Span> spans;
            if (!scan.headings().isEmpty() && !hasLongParagraph && (end - start) <= cfg.maxChunkLength()) {
                spans = List.of(new Span(start, end));
            } else {
                spans = aggregate(answer, paragraphs, scan.codeBlocks());
            }
            for (Span span : spans) {
                String text = prefix + answer.substring(span.start(), span.end());
                chunks.add(Chunk.child(q.qid(), null, text, q.section(), span.start(), span.end(),
                        ordinal++, List.of(), q.sourcePath()));
            }
        }
        return List.copyOf(chunks);
    }

    private Scan scan(String text) {
        List<Integer> headings = new ArrayList<>();
        List<Span> codeBlocks = new ArrayList<>();
        List<Span> blankLines = new ArrayList<>();
        boolean inCode = false;
        int codeStart = -1;
        int offset = 0;
        var lines = text.lines().iterator();
        while (lines.hasNext()) {
            String line = lines.next();
            int start = offset;
            offset += line.length();
            if (offset < text.length() && text.charAt(offset) == '\r') {
                offset++;
            }
            if (offset < text.length() && text.charAt(offset) == '\n') {
                offset++;
            }
            if (line.startsWith("```")) {
                if (inCode) {
                    codeBlocks.add(new Span(codeStart, offset));
                } else {
                    codeStart = start;
                }
                inCode = !inCode;
            } else if (!inCode) {
                if (line.startsWith("#### ")) {
                    headings.add(start);
                }
                if (line.isBlank()) {
                    blankLines.add(new Span(start, offset));
                }
            }
        }
        // 未闭合的代码块也不能从中间切开，保留到原文末尾。
        if (inCode) {
            codeBlocks.add(new Span(codeStart, text.length()));
        }
        return new Scan(headings, codeBlocks, blankLines);
    }

    private List<Span> paragraphs(String text, int start, int end, List<Span> blankLines) {
        List<Span> paragraphs = new ArrayList<>();
        int cursor = start;
        for (Span blank : blankLines) {
            if (blank.start() < start || blank.end() > end) {
                continue;
            }
            if (!text.substring(cursor, blank.end()).isBlank()) {
                paragraphs.add(new Span(cursor, blank.end()));
                cursor = blank.end();
            }
        }
        if (cursor < end) {
            if (text.substring(cursor, end).isBlank() && !paragraphs.isEmpty()) {
                Span previous = paragraphs.removeLast();
                paragraphs.add(new Span(previous.start(), end));
            } else {
                paragraphs.add(new Span(cursor, end));
            }
        }
        return paragraphs;
    }

    private List<Span> aggregate(String text, List<Span> paragraphs, List<Span> codeBlocks) {
        List<Span> result = new ArrayList<>();
        int groupStart = -1;
        int groupEnd = -1;
        for (Span paragraph : paragraphs) {
            if (paragraph.length() > cfg.maxParagraph()) {
                if (groupStart >= 0) {
                    result.add(new Span(groupStart, groupEnd));
                    groupStart = -1;
                }
                int start = paragraph.start();
                while (paragraph.end() - start > cfg.maxParagraph()) {
                    int cut = safeCut(text, start, Math.min(start + cfg.target(), paragraph.end()), codeBlocks);
                    result.add(new Span(start, cut));
                    start = cut;
                }
                if (start < paragraph.end()) {
                    groupStart = start;
                    groupEnd = paragraph.end();
                }
            } else if (groupStart < 0) {
                groupStart = paragraph.start();
                groupEnd = paragraph.end();
            } else if (paragraph.end() - groupStart <= cfg.target()) {
                groupEnd = paragraph.end();
            } else {
                result.add(new Span(groupStart, groupEnd));
                groupStart = paragraph.start();
                groupEnd = paragraph.end();
            }
        }
        if (groupStart >= 0) {
            result.add(new Span(groupStart, groupEnd));
        }
        return result;
    }

    private int safeCut(String text, int start, int proposed, List<Span> codeBlocks) {
        for (Span code : codeBlocks) {
            if (code.start() < proposed && proposed < code.end()) {
                // 优先在代码块之前切；代码块本身过长时整体保留。
                return code.start() > start ? code.start() : code.end();
            }
        }
        // 避免将一个由两个 UTF-16 单元组成的字符拆到不同子块。
        if (proposed < text.length() && Character.isHighSurrogate(text.charAt(proposed - 1))
                && Character.isLowSurrogate(text.charAt(proposed))) {
            return proposed - 1;
        }
        return proposed;
    }

    private record Span(int start, int end) {
        int length() {
            return end - start;
        }
    }

    private record Scan(List<Integer> headings, List<Span> codeBlocks, List<Span> blankLines) {}
}
