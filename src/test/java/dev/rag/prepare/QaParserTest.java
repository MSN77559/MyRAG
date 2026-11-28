package dev.rag.prepare;

import dev.rag.core.Question;
import dev.rag.core.RawDoc;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QaParserTest {
    private final QaParser parser = new QaParser();

    @Test
    void printsRealCorpusQuestionStatistics() throws IOException {
        MdParser mdParser = new MdParser();
        List<Question> questions = new ArrayList<>();
        int skippedEmptyCount = 0;
        for (RawDoc raw : new Loader().load(Path.of("data", "docs", "JavaGuide", "docs"))) {
            QaParser.ParseResult result = parser.parseWithStats(raw, mdParser.parseFrontMatter(raw));
            questions.addAll(result.questions());
            skippedEmptyCount += result.skippedEmptyCount();
        }

        assertFalse(questions.isEmpty(), "白名单内的真实语料应产出题目");
        Map<String, Long> categories = new TreeMap<>();
        for (Question question : questions) {
            categories.merge(question.category(), 1L, Long::sum);
        }
        for (String category : List.of("代码质量", "高可用", "Java面试指北")) {
            categories.putIfAbsent(category, 0L);
        }
        var lengths = questions.stream().mapToInt(question -> question.answerMd().length())
                .summaryStatistics();
        System.out.println("题目总数: " + questions.size());
        System.out.println("各 category 题数:");
        categories.forEach((category, count) -> System.out.println(category + ": " + count));
        System.out.printf(Locale.ROOT, "answerMd 平均长度: %.2f%n", lengths.getAverage());
        System.out.println("最长 answerMd: " + lengths.getMax());
        System.out.println("最短 answerMd: " + lengths.getMin());
        System.out.println("被跳过的空题数: " + skippedEmptyCount);

        assertTrue(categories.keySet().containsAll(List.of("Java", "计算机基础", "数据库", "AI")));
        assertTrue(categories.get("代码质量") > 0);
        assertTrue(categories.get("高可用") > 0);
        for (Question question : questions) {
            assertFalse(question.answerMd().isBlank());
            assertTrue(question.qid().startsWith(question.category() + "_"));
        }
    }

    @Test
    void splitsQuestionsAtThirdAndSecondLevelHeadings() {
        List<Question> questions = parser.parse(raw("""
                ## 基础概念
                题目前的介绍不属于答案。
                ### ⭐️ 什么是 JVM？
                第一段答案。
                #### 更细的说明
                保留四级标题。
                ### 第二题
                第二段答案。
                ## 并发
                不属于第二题。
                ### 第三题
                第三段答案。
                """), fm("Java"));

        assertEquals(3, questions.size());
        Question first = questions.getFirst();
        assertEquals("什么是 JVM？", first.question());
        assertEquals("Java_5eb42f34", first.qid());
        assertEquals("基础概念", first.section());
        assertEquals("第一段答案。\n#### 更细的说明\n保留四级标题。\n", first.answerMd());
        assertEquals("第二段答案。\n", questions.get(1).answerMd());
        assertEquals("并发", questions.get(2).section());
        assertEquals(List.of("标签"), first.tags());
        assertEquals("测试/题目.md", first.sourcePath());
        assertTrue(first.aliases().isEmpty());
        assertTrue(first.keyPoints().isEmpty());
        assertNull(first.difficulty());
        assertNull(first.updatedAt());
    }

    @Test
    void ignoresHeadingsInsideFencedCodeAndPreservesCodeVerbatim() {
        String answer = """
                下面是代码。
                ```markdown
                ### 代码中的伪题目
                ## 代码中的伪小节
                # 代码中的一级标题
                ```
                代码后的答案。
                """;
        List<Question> questions = parser.parse(raw(
                "## 真正的小节\n### 第一题\n" + answer + "### 第二题\n正常答案"), fm("Java"));
        assertEquals(2, questions.size());
        assertEquals(answer, questions.getFirst().answerMd());
        assertEquals("真正的小节", questions.get(1).section());
    }

    @Test
    void leavesUnclosedCodeInsideTheCurrentAnswer() {
        String answer = "```java\n### 仍然在代码中\n## 不能结束答案\n";
        List<Question> questions = parser.parse(raw("### 真题\n" + answer), fm("Java"));
        assertEquals(1, questions.size());
        assertEquals(answer, questions.getFirst().answerMd());
    }

    @Test
    void mapsAiCategoriesBeforeApplyingTheWhitelist() {
        for (String category : List.of("AI 应用开发", "AI 编程实战", "AI", " - AI 编程实战 ")) {
            Question question = parser.parse(raw("### 什么是 JVM？\n答案"), fm(category)).getFirst();
            assertEquals("AI", question.category());
            assertEquals("AI_5eb42f34", question.qid());
        }
        for (String category : List.of("走近作者", "知识星球", "技术文章精选集", "面试准备")) {
            QaParser.ParseResult result = parser.parseWithStats(raw("### 空题\n"), fm(category));
            assertTrue(result.questions().isEmpty());
            assertEquals(0, result.skippedEmptyCount());
        }
        assertTrue(parser.parse(raw("### 题目\n答案"), fm(null)).isEmpty());
    }

    @Test
    void acceptsNewCategoriesWithSurroundingWhitespaceAndListPrefix() {
        for (String category : List.of("代码质量", "高可用", "Java面试指北")) {
            Question question = parser.parse(raw("### 题目\n答案"), fm(" \t- " + category + " \t")).getFirst();
            assertEquals(category, question.category());
            assertTrue(question.qid().startsWith(category + "_"));
        }
    }

    @Test
    void countsEmptyQuestionsAtEachBoundaryAndAtEndOfFile() {
        QaParser.ParseResult result = parser.parseWithStats(raw("""
                ### 连续空题
                ### 空白答案
                 
                ## 新小节
                ### 有答案
                答案
                ### 文件末尾空题
                """), fm("数据库"));
        assertEquals(3, result.skippedEmptyCount());
        assertEquals(1, result.questions().size());
        assertEquals("有答案", result.questions().getFirst().question());
        assertEquals("新小节", result.questions().getFirst().section());
    }

    @Test
    void preservesCrLfAndUsesAnEmptySectionBeforeAnySecondLevelHeading() {
        List<Question> questions = parser.parse(raw(
                "### ⭐什么是 JVM？  \r\n\r\n    缩进原文\r\n### 末题\r\n末尾答案"), fm("Java"));
        assertEquals(2, questions.size());
        assertEquals("", questions.getFirst().section());
        assertEquals("什么是 JVM？", questions.getFirst().question());
        assertEquals("\r\n    缩进原文\r\n", questions.getFirst().answerMd());
        assertEquals("末尾答案", questions.get(1).answerMd());
    }

    @Test
    void skipsFrontMatterAndDoesNotRecognizeHeadingPrefixesWithoutWhitespace() {
        List<Question> questions = parser.parse(raw("""
                ---
                title: 文档
                ### 元数据不产出题目
                ## 元数据不产出小节
                ---
                ###题目前缀不合法
                ### 真题
                正常答案
                ##不是分隔线
                ###不是题目
                """), fm("计算机基础"));
        assertEquals(1, questions.size());
        assertEquals("真题", questions.getFirst().question());
        assertEquals("", questions.getFirst().section());
        assertEquals("正常答案\n##不是分隔线\n###不是题目\n", questions.getFirst().answerMd());
    }

    private RawDoc raw(String text) {
        return new RawDoc("test-doc", "测试/题目.md", text, "文档标题", "", "md");
    }

    private FrontMatter fm(String category) {
        return new FrontMatter("文档标题", category, List.of("标签"));
    }
}
