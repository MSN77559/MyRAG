package dev.rag.generate;

import dev.rag.core.AnswerRecord;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnswerCheckerTest {
    private final AnswerChecker checker = new AnswerChecker();

    @Test
    void checksOnlyCitedEntriesAndExcludesReferenceMarkersFromNumbers() {
        AnswerRecord answer = answer("容量为16且比例为0.75以及88%，次数3和42并且还有9[1]。",
                List.of(citation("[1]")), false);
        AnswerChecker.CheckReport report = checker.check(answer, assembly());
        assertTrue(report.markersValid());
        assertTrue(report.badMarkers().isEmpty());
        assertTrue(report.uncitedSentences().isEmpty());
        assertEquals(List.of("88%", "42"), report.missingNumbersHard());
        assertEquals(List.of("9"), report.missingNumbersSoft());
    }

    @Test
    void reportsUnknownAnswerMarkersAndUncitedLongSentences() {
        String text = "这是一个明显超过十个字符的未引用句子。另一句话也足够长需要有效来源。[1]"
                + "第三个句子有无效编号需要检查[3]！";
        AnswerChecker.CheckReport report = checker.check(answer(text, List.of(citation("[1]")), false), assembly());
        assertFalse(report.markersValid());
        assertEquals(List.of("[3]"), report.badMarkers());
        assertEquals(List.of("这是一个明显超过十个字符的未引用句子。"), report.uncitedSentences());
        assertTrue(report.missingNumbersHard().isEmpty());
        assertTrue(report.missingNumbersSoft().isEmpty());
    }

    @Test
    void classifiesLargeIntegersDecimalsPercentagesAndSmallNumbers() {
        String text = "这些数字分别为123456789012345678901234567890、1.5、2%、7和0[1]。";
        AnswerChecker.CheckReport report = checker.check(answer(text, List.of(citation("[1]")), false), assembly());
        assertEquals(List.of("123456789012345678901234567890", "1.5", "2%"), report.missingNumbersHard());
        assertEquals(List.of("7", "0"), report.missingNumbersSoft());
    }

    @Test
    void numbersInUncitedEntriesAndHeadersDoNotCount() {
        AnswerChecker.CheckReport report = checker.check(answer("这里明确包含数字42和比例88%[1]。",
                List.of(citation("[1]")), false), assembly());
        assertEquals(List.of("42", "88%"), report.missingNumbersHard());
        AnswerChecker.CheckReport cited = checker.check(answer("这里明确包含数字42和比例88%[2]。",
                List.of(citation("[2]")), false), assembly());
        assertTrue(cited.missingNumbersHard().isEmpty());
    }

    @Test
    void refusedAnswerSkipsAllChecksWithoutChangingIt() {
        AnswerRecord answer = answer("这是一个没有引用的很长句子包含99[9]。", List.of(), true);
        AnswerChecker.CheckReport report = checker.check(answer, assembly());
        assertTrue(report.markersValid());
        assertTrue(report.badMarkers().isEmpty());
        assertTrue(report.uncitedSentences().isEmpty());
        assertTrue(report.missingNumbersHard().isEmpty());
        assertTrue(report.missingNumbersSoft().isEmpty());
        assertEquals("这是一个没有引用的很长句子包含99[9]。", answer.answer());
    }

    private AnswerRecord answer(String text, List<AnswerRecord.Citation> citations, boolean refused) {
        return new AnswerRecord(text, List.of(), citations, List.of(), refused);
    }

    private AnswerRecord.Citation citation(String marker) {
        return new AnswerRecord.Citation(marker, "qid", "题目");
    }

    private ContextAssembler.AssemblyResult assembly() {
        return new ContextAssembler.AssemblyResult(2, 2, "[1] 正文 42 [2] 正文", 1800,
                List.of(), ContextAssembler.StopReason.NOT_ENOUGH_CANDIDATES, 0, 0,
                List.of(new ContextAssembler.ContextEntry("[1]", "q1", "标题42", "扩容因子是0.75，容量为16，重试3次。"),
                        new ContextAssembler.ContextEntry("[2]", "q2", "标题", "比例为88%，数值42和9。")));
    }
}
