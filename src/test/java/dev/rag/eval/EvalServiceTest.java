package dev.rag.eval;

import dev.rag.core.Chunk;
import dev.rag.index.MemoryVectorIndex;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EvalServiceTest {
    @TempDir
    Path tempRoot;

    @Test
    void computesRanksRecallsAndMrrExcludingUnanswerableQuestions() throws IOException {
        Path path = tempRoot.resolve("questions.jsonl");
        Files.writeString(path, """
                {"id":"a","q":"第一题","goldQuestion":"⭐️ My（SQL）？","tags":["term"],"answerable":true}
                {"id":"b","q":"第二题","goldQuestion":"答案二","tags":["term"],"answerable":true}
                {"id":"c","q":"第三题","goldQuestion":"答案三","tags":["oral"],"answerable":true}
                {"id":"d","q":"第四题","goldQuestion":"目标四","tags":["compare"],"answerable":true}
                {"id":"e","q":"没有答案","goldQuestion":null,"tags":["unanswerable"],"answerable":false}
                """, StandardCharsets.UTF_8);
        EvalService service = new EvalService(path, (questions, k) -> {
            assertEquals(List.of("第一题", "第二题", "第三题", "第四题", "没有答案"), questions);
            assertEquals(10, k);
            return List.of(
                    List.of(hit("【题目】m y (sQl)！", 0.9f)),
                    List.of(hit("其他", 0.8f), hit("其他", 0.7f), hit("答案二", 0.6f)),
                    List.of(hit("其他", 0.9f), hit("其他", 0.8f), hit("其他", 0.7f),
                            hit("其他", 0.6f), hit("其他", 0.5f), hit("答案三", 0.4f)),
                    List.of(hit("未命中", 0.2f)),
                    List.of(hit("其他", 0.42f)));
        });
        EvalService.Report report = service.evaluate();
        assertEquals(4, report.answerableCount());
        assertEquals(0.25, report.recall1(), 1e-9);
        assertEquals(0.5, report.recall3(), 1e-9);
        assertEquals(0.5, report.recall5(), 1e-9);
        assertEquals(0.75, report.recall10(), 1e-9);
        assertEquals(0.375, report.mrr(), 1e-9);
        assertEquals(1.0, report.groups().get("term").recall());
        assertEquals(2, report.groups().get("term").total());
        assertEquals(0.0, report.groups().get("oral").recall());
        assertEquals(0.0, report.groups().get("compare").recall());
        assertEquals(List.of(1, 3, 6, 0, 0), report.questions().stream()
                .map(EvalService.QuestionResult::rank).toList());
        assertEquals(0.42f, report.questions().getLast().top1Score());
        assertTrue(!report.questions().getLast().answerable());
    }

    @Test
    void measuresCoverageAcrossMarkdownAndExtraWords() {
        assertEquals(Set.of("ab", "bc"), EvalService.bigrams("abc"));
        assertEquals(Set.of(), EvalService.bigrams("甲"));
        assertEquals("threadlocalmap扩容机制", EvalService.normalize("`ThreadLocalMap` 扩容机制"));
        assertTrue(EvalService.coverage("ThreadLocalMap 扩容机制", "…题目`ThreadLocalMap` 的扩容机制章…") >= 0.9);
        double indexCoverage = EvalService.coverage("什么是覆盖索引查询？", "【题目】覆盖索引…");
        System.out.printf(Locale.ROOT, "覆盖索引示例覆盖率 %.2f%%%n", indexCoverage * 100);
        assertEquals(3.0 / 8, indexCoverage, 1e-9);
    }

    @Test
    void usesFirstMatchAndReportsBestCoverageAcrossTheAlternatives() throws IOException {
        Path path = tempRoot.resolve("alternatives.jsonl");
        Files.writeString(path, """
                {"id":"a","q":"第一题","goldQuestion":"原始目标","goldQuestions":["ThreadLocalMap 扩容机制","甲"],"tags":[],"answerable":true}
                {"id":"b","q":"第二题","goldQuestions":["乙"],"tags":[],"answerable":true}
                """, StandardCharsets.UTF_8);
        EvalService service = new EvalService(path, (questions, k) -> List.of(
                List.of(hit("覆盖率不足", 0.9f), hit("`ThreadLocalMap` 的扩容机制", 0.8f), hit("甲", 0.7f)),
                List.of(hit("没有目标", 0.9f), hit("乙", 0.8f))));

        EvalService.Report report = service.evaluate();
        assertEquals(List.of(2, 2), report.questions().stream().map(EvalService.QuestionResult::rank).toList());
        assertEquals(1.0, report.questions().getFirst().bestCoverage(), 1e-9);
        assertEquals(1.0, report.questions().getLast().bestCoverage(), 1e-9);
    }

    @Test
    void stripsOnlySpecifiedCharactersAndRejectsEmptyGold() throws IOException {
        assertEquals("abc", EvalService.normalize(" A\tB⭐️（C）~？！。，：； "));
        assertEquals("a/b", EvalService.normalize("A/B"));
        Path path = tempRoot.resolve("invalid.jsonl");
        Files.writeString(path,
                "{\"id\":\"x\",\"q\":\"问题\",\"goldQuestion\":\"⭐️？\",\"tags\":[],\"answerable\":true}\n",
                StandardCharsets.UTF_8);
        EvalService service = new EvalService(path, (questions, k) -> List.of());
        assertThrows(IOException.class, service::evaluate);
    }

    private MemoryVectorIndex.SearchHit hit(String text, float score) {
        Chunk chunk = Chunk.child("qid", null, text, "", 0, text.length(), 0, List.of(), "x.md");
        return new MemoryVectorIndex.SearchHit(chunk, score);
    }
}
