package dev.rag.generate;

import dev.rag.core.Chunk;
import dev.rag.core.Config;
import dev.rag.core.Question;
import dev.rag.index.MemoryVectorIndex;
import dev.rag.index.RagService;
import dev.rag.index.RerankService;
import dev.rag.index.RerankHit;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextAssemblerTest {
    @Test
    void reranksBeforeNormalizedTitleDeduplication() throws IOException {
        Question first = question("a", "a.md", "ArrayList？", "答案一".repeat(20));
        Question duplicate = question("b", "b.md", "arraylist?", "答案二".repeat(20));
        Question other = question("c", "c.md", "其他", "答案三".repeat(20));
        var hits = List.of(hit(first, .9f), hit(duplicate, .8f), hit(other, .7f));
        var rerank = new RerankService((q, d, n) -> List.of(new RerankHit(0, .1),
                new RerankHit(1, .9), new RerankHit(2, .5)), 3);
        var assembler = new ContextAssembler(new Config(), (q, k) -> result(hits, first, duplicate, other), rerank);
        var assembled = assembler.assemble("问题");
        assertEquals(2, assembled.uniqueCount());
        assertEquals(1, assembled.mergedDuplicates());
        assertEquals("b", assembled.entries().getFirst().qid());
    }
    @Test
    void keepsHighestScoredSourceAndReportsFull() throws IOException {
        Question older = question("same", "old.md", "最佳来源", "旧答案".repeat(20));
        Question best = question("same", "best.md", "最佳来源", "最佳答案".repeat(20));
        Question second = question("b", "b.md", "第二题", "第二答案".repeat(20));
        Question third = question("c", "c.md", "第三题", "第三答案".repeat(20));
        Question fourth = question("d", "d.md", "第四题", "第四答案".repeat(20));
        List<MemoryVectorIndex.SearchHit> hits = List.of(hit(older, 0.1f), hit(third, 0.6f),
                hit(best, 0.9f), hit(fourth, 0.5f), hit(second, 0.8f));
        ContextAssembler assembler = new ContextAssembler(new Config(), (query, k) -> {
            assertEquals("提问", query);
            assertEquals(30, k);
            return result(hits, older, best, second, third, fourth);
        });
        ContextAssembler.AssemblyResult result = assembler.assemble("提问");
        assertEquals(5, result.retrievedCount());
        assertEquals(4, result.uniqueCount());
        assertEquals(3, result.contributions().size());
        assertEquals(0, result.skippedTooShort());
        assertEquals(0, result.mergedDuplicates());
        assertEquals(ContextAssembler.StopReason.FULL, result.reason());
        assertEquals(List.of("最佳来源", "第二题", "第三题"), result.contributions().stream()
                .map(ContextAssembler.Contribution::title).toList());
        assertEquals(List.of("[1]", "[2]", "[3]"), result.entries().stream()
                .map(ContextAssembler.ContextEntry::marker).toList());
        assertEquals("same", result.entries().getFirst().qid());
        assertEquals("最佳来源", result.entries().getFirst().title());
        assertEquals("最佳答案".repeat(20), result.entries().getFirst().text());
        assertTrue(result.text().contains("[1] 来源：《最佳来源》 分类：Java\n"
                + result.entries().getFirst().text()));
        assertTrue(result.text().contains("最佳答案"));
        assertFalse(result.text().contains("旧答案"));
        assertEquals(result.totalChars(), result.contributions().stream()
                .mapToInt(ContextAssembler.Contribution::charCount).sum());
    }

    @Test
    void mergesNormalizedTitlesByHighestScoreAndCountsDistinctQids() throws IOException {
        Question low = question("qid-a", "a.md", "ArrayList 与（LinkedList）区别？", "旧内容".repeat(20));
        Question high = question("qid-b", "b.md", "arraylist 与 LinkedList 区别?", "新内容".repeat(20));
        Question other = question("qid-c", "c.md", "另一个问题", "其他内容".repeat(20));
        List<MemoryVectorIndex.SearchHit> hits = List.of(hit(low, 0.7f), hit(high, 0.9f),
                hit(high, 0.8f), hit(other, 0.6f));
        ContextAssembler.AssemblyResult result = assembler(new Config(), hits, low, high, other).assemble("问题");
        assertEquals(4, result.retrievedCount());
        assertEquals(2, result.uniqueCount());
        assertEquals(1, result.mergedDuplicates());
        assertEquals("qid-b", result.contributions().getFirst().qid());
        assertTrue(result.text().contains("新内容"));
        assertFalse(result.text().contains("旧内容"));
    }

    @Test
    void ignoresRequestedPunctuationAndUnicodeWhitespace() throws IOException {
        Question a = question("a", "a.md", "甲？乙!丙，丁。.：:；;、（戊）", "答案".repeat(30));
        Question b = question("b", "b.md", "甲乙丙丁\u00a0戊", "资料".repeat(30));
        ContextAssembler.AssemblyResult result = assembler(new Config(), List.of(hit(a, 0.5f), hit(b, 0.8f)), a, b)
                .assemble("问题");
        assertEquals(1, result.uniqueCount());
        assertEquals(1, result.mergedDuplicates());
        assertEquals("b", result.contributions().getFirst().qid());
    }

    @Test
    void appliesFiveBoundaryPriorities() throws IOException {
        for (String newline : List.of("\n", "\r\n")) {
            String paragraph = "甲".repeat(60) + newline + newline + "乙".repeat(25) + newline + "丙".repeat(200);
            assertEquals("甲".repeat(60) + "……（已截断）", truncated(paragraph, 120));

            String listPrefix = "甲".repeat(55) + newline + "  续行" + "乙".repeat(12);
            String list = listPrefix + newline + "- 下一项" + "丙".repeat(200);
            assertEquals(listPrefix + "……（已截断）", truncated(list, 120));

            String indented = "甲".repeat(60) + newline + "  续行" + "乙".repeat(200);
            assertEquals("甲".repeat(60) + "……（已截断）", truncated(indented, 120));
        }
        assertEquals("甲".repeat(60) + "。……（已截断）",
                truncated("甲".repeat(60) + "。" + "乙".repeat(200), 120));
        assertEquals("甲".repeat(113) + "……（已截断）", truncated("甲".repeat(200), 120));
    }

    @Test
    void usesHardCutWhenBoundaryIsAtOrBelowFifty() throws IOException {
        String text = truncated("甲".repeat(50) + "\n\n" + "乙".repeat(200), 120);
        assertTrue(text.startsWith("甲".repeat(50) + "\n\n" + "乙"));
        assertTrue(text.length() <= 120);
    }

    @Test
    void avoidsBoundariesInsideIndentedFencesAndClosesHardCutCode() throws IOException {
        String prefix = "前".repeat(60);
        String body = prefix + "\n\n  ```java\n" + "代码".repeat(40)
                + "\n\n代码内部空行" + "甲".repeat(100) + "\n  ```";
        String output = truncated(body, 120);
        assertEquals(prefix + "……（已截断）", output);
        assertEquals(0, fenceCount(output) % 2);

        String code = "```java\n" + "甲".repeat(200) + "\n```";
        String hard = truncated(code, 120);
        assertTrue(hard.startsWith("```java\n"));
        assertTrue(hard.endsWith("\n```\n……（已截断）"));
        assertEquals(0, fenceCount(hard) % 2);
        assertTrue(hard.length() <= 120);
    }

    @Test
    void ignoresInlineBackticksAndClosesUnterminatedCode() throws IOException {
        String inline = "甲".repeat(60) + "行内```不是围栏" + "乙".repeat(200);
        String result = truncated(inline, 120);
        assertTrue(result.contains("行内```不是围栏"));
        assertEquals(0, fenceCount(result));

        String open = "```java\n" + "代码".repeat(30);
        Question q = question("b", "b.md", "题目", open);
        String output = assembler(new Config(), List.of(hit(q, 1)), q).assemble("问题").text();
        assertTrue(output.contains(open + "\n```\n"));
        assertEquals(0, fenceCount(output) % 2);
    }

    @Test
    void skipsShortBodiesAndContinuesWithoutSpendingBudget() throws IOException {
        Question shortOne = question("a", "a.md", "短题", "短".repeat(49));
        Question exact = question("b", "b.md", "有效题", "长".repeat(50));
        Question third = question("c", "c.md", "另一题", "答".repeat(80));
        List<MemoryVectorIndex.SearchHit> hits = List.of(hit(shortOne, 1), hit(exact, 0.9f), hit(third, 0.8f));
        ContextAssembler.AssemblyResult result = assembler(new Config(), hits, shortOne, exact, third).assemble("问题");
        assertEquals(1, result.skippedTooShort());
        assertEquals(2, result.contributions().size());
        assertEquals("有效题", result.contributions().getFirst().title());
        assertFalse(result.text().contains("短题"));
        assertEquals(ContextAssembler.StopReason.NOT_ENOUGH_CANDIDATES, result.reason());
        assertTrue(result.totalChars() <= result.totalBudget());
    }

    @Test
    void distinguishesBudgetExhaustionFromTooFewCandidates() throws IOException {
        Question first = question("a", "a.md", "第一题", "甲".repeat(120));
        Question second = question("b", "b.md", "第二题", "乙".repeat(120));
        List<MemoryVectorIndex.SearchHit> hits = List.of(hit(first, 1), hit(second, 0.9f));
        ContextAssembler.AssemblyResult limited = assembler(new Config(7, 3, 130, 100), hits, first, second)
                .assemble("测试");
        assertEquals(1, limited.contributions().size());
        assertEquals(ContextAssembler.StopReason.BUDGET_EXHAUSTED, limited.reason());
        assertTrue(limited.totalChars() <= 130);
        ContextAssembler.AssemblyResult enough = assembler(new Config(), hits, first, second).assemble("测试");
        assertEquals(2, enough.contributions().size());
        assertEquals(ContextAssembler.StopReason.NOT_ENOUGH_CANDIDATES, enough.reason());
    }

    @Test
    void rejectsMissingParentAndInvalidInput() {
        Question q = question("a", "a.md", "题目", "答案");
        ContextAssembler assembler = new ContextAssembler(new Config(),
                (query, k) -> new RagService.ContextSearchResult(List.of(hit(q, 1)), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> assembler.assemble("问题"));
        assertThrows(IllegalArgumentException.class, () -> assembler.assemble(" "));
        assertThrows(IllegalArgumentException.class, () -> new Config(0, 3, 1800, 600));
    }

    private String truncated(String body, int maxChars) throws IOException {
        Question q = question("id", "file.md", "题目", body);
        String text = assembler(new Config(30, 3, 1800, maxChars), List.of(hit(q, 1)), q)
                .assemble("问题").text();
        return text.substring(text.indexOf('\n') + 1, text.length() - 2);
    }

    private ContextAssembler assembler(Config config, List<MemoryVectorIndex.SearchHit> hits, Question... questions) {
        return new ContextAssembler(config, (query, k) -> result(hits, questions));
    }

    private RagService.ContextSearchResult result(List<MemoryVectorIndex.SearchHit> hits, Question... questions) {
        Map<RagService.ParentKey, Question> map = new LinkedHashMap<>();
        for (Question q : questions) map.put(new RagService.ParentKey(q.qid(), q.sourcePath()), q);
        return new RagService.ContextSearchResult(hits, map);
    }

    private long fenceCount(String text) {
        return text.lines().filter(line -> line.stripLeading().startsWith("```")).count();
    }

    private MemoryVectorIndex.SearchHit hit(Question q, float score) {
        Chunk chunk = Chunk.child(q.qid(), null, "子块", "", 0, 2, 0, List.of(), q.sourcePath());
        return new MemoryVectorIndex.SearchHit(chunk, score);
    }

    private Question question(String qid, String path, String title, String answer) {
        return new Question(qid, title, "章节", List.of(), "Java", List.of(), null,
                answer, List.of(), path, null);
    }
}
