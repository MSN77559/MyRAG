package dev.rag.prepare;

import java.util.Map;

public record ChunkConfig(int target, int maxParagraph, int maxChunkLength) {
    public ChunkConfig {
        if (target < 2 || maxParagraph < 1 || maxChunkLength < 1)
            throw new IllegalArgumentException("切块参数必须为正整数，target 至少为 2");
    }
    public static ChunkConfig fromEnvironment() { return fromEnvironment(System.getenv()); }
    public static ChunkConfig fromEnvironment(Map<String, String> env) {
        return new ChunkConfig(value(env, "RAG_CHUNK_TARGET", 600),
                value(env, "RAG_CHUNK_MAX_PARAGRAPH", 800), value(env, "RAG_CHUNK_MAX", 800));
    }
    private static int value(Map<String, String> env, String key, int fallback) {
        String raw = env.get(key);
        if (raw == null || raw.isBlank()) return fallback;
        try { return Integer.parseInt(raw.strip()); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(key + " 必须是整数", e); }
    }
}
