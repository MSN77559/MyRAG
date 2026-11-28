package dev.rag.generate;

import dev.rag.core.AnswerRecord;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmGeneratorTest {
    @Test
    void parsesFencedJsonAndFillsCitationFromActualContext() {
        LlmGenerator generator = new LlmGenerator((system, user) -> {
            assertTrue(system.contains("只能依据【参考资料】回答"));
            assertTrue(user.contains("【参考资料】\n[1] 来源：《第一题》"));
            assertTrue(user.contains("【问题】\n问题"));
            return """
                    ```json
                    {"answer":"结论[1]","keyPoints":["要点[1]"],"citations":[{"marker":"[1]","qid":"伪造","question":"伪造"}],"followups":[],"refused":false}
                    ```
                    """;
        });
        AnswerRecord answer = generator.generate("问题", context());
        assertEquals("结论[1]", answer.answer());
        assertEquals(List.of(new AnswerRecord.Citation("[1]", "qid-1", "第一题")), answer.citations());
        assertFalse(answer.refused());
    }

    @Test
    void retriesInvalidJsonWithIdenticalPromptsAndFailsAfterTwoAttempts() {
        AtomicInteger attempts = new AtomicInteger();
        String[] original = new String[2];
        LlmGenerator generator = new LlmGenerator((system, user) -> {
            if (attempts.getAndIncrement() == 0) {
                original[0] = system;
                original[1] = user;
                return "{bad";
            }
            assertEquals(original[0], system);
            assertEquals(original[1], user);
            return "{\"answer\":\"资料中没有相关内容\",\"keyPoints\":[],\"citations\":[],\"followups\":[],\"refused\":true}";
        });
        assertTrue(generator.generate("问题", context()).refused());
        assertEquals(2, attempts.get());
        AtomicInteger failures = new AtomicInteger();
        LlmGenerator broken = new LlmGenerator((system, user) -> {
            failures.incrementAndGet();
            return "无效 JSON";
        });
        assertThrows(IllegalStateException.class, () -> broken.generate("问题", context()));
        assertEquals(2, failures.get());
    }

    @Test
    void acceptsUnknownValidMarkerButRetriesEmptyCitations() {
        AtomicInteger calls = new AtomicInteger();
        LlmGenerator invalid = new LlmGenerator((system, user) -> {
            calls.incrementAndGet();
            return "{\"answer\":\"错误[2]\",\"keyPoints\":[],\"citations\":[{\"marker\":\"[2]\"}],\"followups\":[],\"refused\":false}";
        });
        assertEquals("[2]", invalid.generate("问题", context()).citations().getFirst().marker());
        assertEquals(1, calls.get());
        AtomicInteger emptyCalls = new AtomicInteger();
        LlmGenerator missing = new LlmGenerator((system, user) ->
        {
            emptyCalls.incrementAndGet();
            return "{\"answer\":\"结论[1]\",\"keyPoints\":[],\"citations\":[],\"followups\":[],\"refused\":false}";
        });
        assertThrows(IllegalStateException.class, () -> missing.generate("问题", context()));
        assertEquals(2, emptyCalls.get());
    }

    @Test
    void normalizesModelRefusalAndDoesNotRetryUncitedPoints() {
        LlmGenerator refused = new LlmGenerator((system, user) ->
                "{\"answer\":\"可能是这样\",\"keyPoints\":[\"猜测\"],\"citations\":[],\"followups\":[],\"refused\":true}");
        AnswerRecord result = refused.generate("问题", context());
        assertEquals("资料中没有相关内容", result.answer());
        assertTrue(result.keyPoints().isEmpty());
        assertTrue(result.citations().isEmpty());
        AtomicInteger calls = new AtomicInteger();
        LlmGenerator retry = new LlmGenerator((system, user) -> calls.getAndIncrement() == 0
                ? "{\"answer\":\"结论[1]\",\"keyPoints\":[\"没引用\"],\"citations\":[{\"marker\":\"[1]\"}],\"followups\":[],\"refused\":false}"
                : "{\"answer\":\"结论[1]\",\"keyPoints\":[\"要点[1]\"],\"citations\":[{\"marker\":\"[1]\"}],\"followups\":[],\"refused\":false}");
        assertEquals(List.of("没引用"), retry.generate("问题", context()).keyPoints());
        assertEquals(1, calls.get());
    }

    @Test
    void retriesBlankAnswerAndIllegalMarkerButNotOtherSchemaErrors() {
        String valid = "{\"answer\":\"结论[1]\",\"keyPoints\":[],\"citations\":[{\"marker\":\"[1]\"}],\"followups\":[],\"refused\":false}";
        for (String invalid : List.of(
                "```json\n```",
                "{\"answer\":\"  \",\"keyPoints\":[],\"citations\":[{\"marker\":\"[1]\"}],\"followups\":[],\"refused\":false}",
                "{\"answer\":\"结论\",\"keyPoints\":[],\"citations\":[{\"marker\":\"x\"}],\"followups\":[],\"refused\":false}")) {
            AtomicInteger calls = new AtomicInteger();
            LlmGenerator generator = new LlmGenerator((system, user) -> calls.getAndIncrement() == 0 ? invalid : valid);
            assertEquals("结论[1]", generator.generate("问题", context()).answer());
            assertEquals(2, calls.get());
        }
        AtomicInteger calls = new AtomicInteger();
        LlmGenerator badType = new LlmGenerator((system, user) -> {
            calls.incrementAndGet();
            return "{\"answer\":\"答案\",\"keyPoints\":12,\"citations\":[],\"followups\":[],\"refused\":true}";
        });
        assertThrows(IllegalStateException.class, () -> badType.generate("问题", context()));
        assertEquals(1, calls.get());
    }

    private ContextAssembler.AssemblyResult context() {
        return new ContextAssembler.AssemblyResult(1, 1, "[1] 来源：《第一题》 分类：Java\n资料\n\n", 1800,
                List.of(new ContextAssembler.Contribution("qid-1", "第一题", 1)),
                ContextAssembler.StopReason.NOT_ENOUGH_CANDIDATES);
    }
}
