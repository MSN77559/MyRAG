package dev.rag.generate;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChatSessionTest {
    @Test
    void recordsCodePointBoundedSummaryAndCopiesQids() {
        ChatSession session = new ChatSession();
        assertFalse(session.hasHistory());
        List<String> qids = new ArrayList<>(List.of("q1", "q2"));
        session.record("问题", "😀".repeat(301), qids);
        qids.clear();
        assertTrue(session.hasHistory());
        assertEquals("问题", session.lastQuestion());
        assertEquals("😀".repeat(300), session.lastAnswerSummary());
        assertEquals(List.of("q1", "q2"), session.lastQids());
        assertThrows(UnsupportedOperationException.class, () -> session.lastQids().add("q3"));
        session.reset();
        assertFalse(session.hasHistory());
        assertNull(session.lastQuestion());
        assertNull(session.lastAnswerSummary());
        assertTrue(session.lastQids().isEmpty());
    }
}
