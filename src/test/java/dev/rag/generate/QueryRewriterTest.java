package dev.rag.generate;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QueryRewriterTest {
    @Test
    void expandsTermsAndFallsBackWithoutWarningForUnchangedQuery() {
        List<String> warnings = new ArrayList<>();
        QueryRewriter rewriter = new QueryRewriter((system, user) -> {
            assertTrue(system.contains("覆盖索引 不回表 covering index"));
            assertEquals("输入：光看索引", user);
            return "覆盖索引 covering index";
        }, warnings::add);
        assertEquals("覆盖索引 covering index", rewriter.expandTerms("光看索引"));
        assertEquals("原问题", new QueryRewriter((s, u) -> "原问题", warnings::add).expandTerms("原问题"));
        assertTrue(warnings.isEmpty());
        for (String value : List.of("", "甲".repeat(101), "改写为：内容", "输入：内容", "输出：内容")) {
            assertEquals("原问题", new QueryRewriter((s, u) -> value, warnings::add).expandTerms("原问题"));
        }
        assertEquals(5, warnings.size());
    }
    @Test
    void callsModelOnlyWhenAllThreeConditionsAreMet() {
        AtomicInteger calls = new AtomicInteger();
        List<String> warnings = new ArrayList<>();
        QueryRewriter rewriter = new QueryRewriter((system, user) -> {
            calls.incrementAndGet();
            assertTrue(system.contains("先根据领域语义判断"));
            assertTrue(system.contains("多个对象都成立或无法判断时，把候选对象都写上"));
            assertTrue(system.contains("LinkedList 没有数组容量扩容机制"));
            assertTrue(system.contains("尚未说明的其他细节"));
            assertTrue(user.contains("【上一轮问题】ArrayList 和 LinkedList 有什么区别"));
            assertTrue(user.contains("【上一轮答案摘要】数组与链表"));
            assertTrue(user.contains("【本轮问题】"));
            return "ArrayList 的扩容机制是什么";
        }, warnings::add);
        ChatSession session = new ChatSession();
        assertEquals("那它呢", rewriter.rewrite("那它呢", session));
        session.record("ArrayList 和 LinkedList 有什么区别", "数组与链表", List.of("q1"));
        assertEquals("JVM 内存结构", rewriter.rewrite("JVM 内存结构", session));
        String tooLong = "这" + "甲".repeat(25);
        assertEquals(tooLong, rewriter.rewrite(tooLong, session));
        assertEquals("ArrayList 的扩容机制是什么", rewriter.rewrite("那它的扩容机制呢", session));
        assertEquals("ArrayList 的扩容机制是什么", rewriter.rewrite("这" + "甲".repeat(24), session));
        assertEquals(2, calls.get());
        assertTrue(warnings.isEmpty());
    }

    @Test
    void warnsAndReturnsOriginalForInvalidResultsOrCallFailure() {
        ChatSession session = new ChatSession();
        session.record("之前的问题", "之前的答案", List.of());
        List<String> warnings = new ArrayList<>();
        for (String response : List.of("", " ", "甲".repeat(61), "改写为：问题", "问题：内容",
                "问题:内容", "它是什么", "\"引号\"", "第一行\n第二行")) {
            QueryRewriter rewriter = new QueryRewriter((system, user) -> response, warnings::add);
            assertEquals("它是什么", rewriter.rewrite("它是什么", session));
        }
        QueryRewriter missing = new QueryRewriter((system, user) -> null, warnings::add);
        assertEquals("它是什么", missing.rewrite("它是什么", session));
        QueryRewriter failing = new QueryRewriter((system, user) -> {
            throw new IllegalStateException("不可用");
        }, warnings::add);
        assertEquals("它是什么", failing.rewrite("它是什么", session));
        assertEquals(11, warnings.size());
        assertTrue(warnings.stream().allMatch(message -> message.contains("警告")));
    }
}
