package dev.rag.generate;

import dev.rag.core.AnswerRecord;
import dev.rag.core.Chunk;
import dev.rag.core.Config;
import dev.rag.core.Question;
import dev.rag.index.MemoryVectorIndex;
import dev.rag.index.RagService;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AskServiceTest {
    @Test
    void lowScoreRefusesWithoutCallingModel() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        AskService service = new AskService(new Config(), (question, k) -> {
            assertEquals(30, k);
            return search(0.249f);
        }, (question, context) -> {
            calls.incrementAndGet();
            return AnswerRecord.insufficient();
        });
        AskService.AskResult result = service.ask("问题");
        assertTrue(result.answer().refused());
        assertEquals("资料中没有相关内容", result.answer().answer());
        assertEquals(0, calls.get());
    }

    @Test
    void thresholdBoundaryAndHighScoreAreLeftToModel() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        AskService service = new AskService(new Config(), (question, k) ->
                search(question.equals("边界") ? 0.25f : 0.6186f), (question, context) -> {
            calls.incrementAndGet();
            assertTrue(context.text().contains("[1] 来源：《测试题》"));
            if (question.equals("年假")) return AnswerRecord.insufficient();
            return new AnswerRecord("答案[1]", List.of(), List.of(), List.of(), false);
        });
        assertFalse(service.ask("边界").answer().refused());
        assertTrue(service.ask("年假").answer().refused());
        assertEquals(2, calls.get());
    }

    @Test
    void noHitsRefusesWithoutModel() throws IOException {
        AtomicInteger calls = new AtomicInteger();
        AskService service = new AskService(new Config(), (question, k) ->
                new RagService.ContextSearchResult(List.of(), Map.of()), (question, context) -> {
            calls.incrementAndGet();
            return AnswerRecord.insufficient();
        });
        assertTrue(service.ask("未知").answer().refused());
        assertEquals(0, calls.get());
    }

    private RagService.ContextSearchResult search(float score) {
        Question parent = new Question("qid", "测试题", "章", List.of(), "Java", List.of(), null,
                "测试答案".repeat(15), List.of(), "test.md", null);
        Chunk child = Chunk.child("qid", null, "子块", "章", 0, 2, 0, List.of(), "test.md");
        return new RagService.ContextSearchResult(List.of(new MemoryVectorIndex.SearchHit(child, score)),
                Map.of(new RagService.ParentKey("qid", "test.md"), parent));
    }
}
