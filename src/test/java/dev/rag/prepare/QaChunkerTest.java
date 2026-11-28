package dev.rag.prepare;

import dev.rag.core.Chunk;
import dev.rag.core.ChunkType;
import dev.rag.core.Question;
import dev.rag.core.RawDoc;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaChunkerTest {
    @Test
    void configurableTargetAndHeadingBoundarySplit() {
        String text = "#### 标题\n" + ("甲".repeat(250) + "\n\n").repeat(5);
        var normal = new QaChunker(new ChunkConfig(600, 800, 800)).chunk(question(text));
        var small = new QaChunker(new ChunkConfig(400, 800, 800)).chunk(question(text));
        assertTrue(normal.size() > 2);
        assertTrue(small.size() > normal.size());
        assertEquals(new ChunkConfig(400, 800, 800), ChunkConfig.fromEnvironment(Map.of("RAG_CHUNK_TARGET", "400")));
    }
    private final QaChunker chunker = new QaChunker();

    @Test
    void printsRealCorpusChunkStatistics() throws IOException {
        List<Question> questions = new ArrayList<>();
        Loader loader = new Loader();
        MdParser mdParser = new MdParser();
        QaParser qaParser = new QaParser();
        for (RawDoc raw : loader.load(Path.of("data", "docs", "JavaGuide", "docs"))) {
            questions.addAll(qaParser.parse(raw, mdParser.parseFrontMatter(raw)));
        }
        assertFalse(questions.isEmpty());
        Map<String, Integer> distribution = new LinkedHashMap<>();
        for (String label : List.of("<100", "100-300", "300-600", "600-1000", ">1000")) {
            distribution.put(label, 0);
        }
        int parents = 0;
        int children = 0;
        int discarded = 0;
        int maxChildren = 0;
        for (Question question : questions) {
            List<Chunk> chunks = chunker.chunk(question);
            if (chunks.isEmpty()) {
                discarded++;
                continue;
            }
            assertEquals(ChunkType.PARENT, chunks.getFirst().type());
            assertEquals(question.answerMd(), chunks.getFirst().text());
            parents++;
            int childCount = chunks.size() - 1;
            children += childCount;
            maxChildren = Math.max(maxChildren, childCount);
            for (int i = 1; i < chunks.size(); i++) {
                Chunk child = chunks.get(i);
                assertEquals(ChunkType.CHILD, child.type());
                assertEquals(child.text().length(), child.charCount());
                assertEquals(question.qid() + "#c" + (i - 1), child.chunkId());
                assertEquals(question.qid() + "#parent", child.parentId());
                String prefix = "【题目】" + question.question() + "\n【章】" + question.section() + "\n";
                assertEquals(prefix + question.answerMd().substring(child.start(), child.end()), child.text());
                int length = child.charCount();
                String bucket = length < 100 ? "<100" : length < 300 ? "100-300"
                        : length < 600 ? "300-600" : length <= 1000 ? "600-1000" : ">1000";
                distribution.merge(bucket, 1, Integer::sum);
            }
        }
        System.out.println("父块数: " + parents);
        System.out.println("子块数: " + children);
        System.out.println("子块长度分布:");
        distribution.forEach((label, count) -> System.out.println(label + ": " + count));
        System.out.println("被丢弃的题数: " + discarded);
        System.out.println("单个题最多子块数: " + maxChildren);
        assertEquals(questions.size(), parents + discarded);
        assertTrue(children >= parents);
    }

    @Test
    void skipsAnswersUnderFiftyAndPreservesTheParent() {
        assertTrue(chunker.chunk(question("甲".repeat(49))).isEmpty());
        String answer = "甲".repeat(50);
        List<Chunk> chunks = chunker.chunk(question(answer));
        assertEquals(2, chunks.size());
        assertEquals(answer, chunks.getFirst().text());
        assertEquals(ChunkType.PARENT, chunks.getFirst().type());
        assertEquals(50, chunks.getFirst().charCount());
        assertEquals("【题目】测试题\n【章】测试章\n" + answer, chunks.get(1).text());
    }

    @Test
    void splitsRealFourthLevelHeadingsAndKeepsThePreamble() {
        String answer = "前言".repeat(30) + "\n#### 第一节\n" + "甲".repeat(70)
                + "\n#### 第二节\n" + "乙".repeat(70);
        List<Chunk> chunks = chunker.chunk(question(answer));
        assertEquals(4, chunks.size());
        assertEquals("前言".repeat(30) + "\n", body(chunks.get(1)));
        assertTrue(body(chunks.get(2)).startsWith("#### 第一节\n"));
        assertTrue(body(chunks.get(3)).startsWith("#### 第二节\n"));
        assertContiguousAnswer(answer, chunks);
    }

    @Test
    void aggregatesParagraphsAndSplitsOversizedText() {
        String paragraphs = "甲".repeat(250) + "\n\n" + "乙".repeat(250) + "\n\n"
                + "丙".repeat(250);
        List<Chunk> aggregated = chunker.chunk(question(paragraphs));
        assertEquals(3, aggregated.size());
        assertTrue(body(aggregated.get(1)).contains("甲"));
        assertTrue(body(aggregated.get(1)).contains("乙"));
        assertEquals("丙".repeat(250), body(aggregated.get(2)));
        assertContiguousAnswer(paragraphs, aggregated);

        String longText = "甲".repeat(1201);
        List<Chunk> split = chunker.chunk(question(longText));
        assertEquals(3, split.size());
        assertEquals(600, body(split.get(1)).length());
        assertEquals(601, body(split.get(2)).length());
        assertContiguousAnswer(longText, split);
    }

    @Test
    void keepsLongFencedCodeAtomicAndIgnoresHeadingsInsideIt() {
        String code = "```markdown\n#### 伪标题\n" + "代码".repeat(600) + "\n\n结束\n```\n";
        String answer = "前".repeat(550) + "\n" + code + "后".repeat(500);
        List<Chunk> chunks = chunker.chunk(question(answer));
        long containingCode = chunks.stream().skip(1).filter(c -> body(c).contains(code)).count();
        assertEquals(1, containingCode);
        assertContiguousAnswer(answer, chunks);
    }

    @Test
    void preservesUnclosedCodeAndDoesNotSplitSurrogatePairs() {
        String code = "```java\n" + "甲".repeat(1000) + "\n#### 不是小节\n";
        String answer = "前".repeat(550) + "\n" + code;
        List<Chunk> chunks = chunker.chunk(question(answer));
        assertTrue(chunks.stream().skip(1).anyMatch(c -> body(c).contains(code)));
        assertContiguousAnswer(answer, chunks);

        String unicode = "甲".repeat(599) + "😀" + "乙".repeat(900);
        List<Chunk> unicodeChunks = chunker.chunk(question(unicode));
        assertContiguousAnswer(unicode, unicodeChunks);
        for (int i = 1; i < unicodeChunks.size(); i++) {
            String content = body(unicodeChunks.get(i));
            assertFalse(Character.isLowSurrogate(content.charAt(0)));
            assertFalse(Character.isHighSurrogate(content.charAt(content.length() - 1)));
        }
    }

    private void assertContiguousAnswer(String answer, List<Chunk> chunks) {
        int cursor = 0;
        for (int i = 1; i < chunks.size(); i++) {
            Chunk child = chunks.get(i);
            assertEquals(cursor, child.start());
            assertEquals(answer.substring(child.start(), child.end()), body(child));
            cursor = child.end();
        }
        assertEquals(answer.length(), cursor);
    }

    private String body(Chunk chunk) {
        return chunk.text().substring("【题目】测试题\n【章】测试章\n".length());
    }

    private Question question(String answer) {
        return new Question("Java_12345678", "测试题", "测试章", List.of(), "Java", List.of(),
                null, answer, List.of(), "java/test.md", null);
    }
}
