package dev.rag.core;

import java.util.List;
import java.util.Objects;

public record Chunk(
        String chunkId,
        String parentId,
        String qid,
        String docId,
        ChunkType type,
        String text,
        String section,
        int start,
        int end,
        int ordinal,
        List<String> imageIds,
        String sourcePath,
        int charCount
) {
    public Chunk {
        Objects.requireNonNull(chunkId, "chunkId");
        Objects.requireNonNull(qid, "qid");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(text, "text");
        // 防止调用方修改原集合，导致块挂载的图片在构造后发生变化。
        imageIds = imageIds == null ? List.of() : List.copyOf(imageIds);
        if (start < 0 || end < start) {
            throw new IllegalArgumentException("非法偏移: start=" + start + " end=" + end);
        }
    }

    public boolean isParent() {
        return type == ChunkType.PARENT;
    }

    // 集中生成父块 ID，避免调用方拼写不一致导致子块无法回查。
    public static Chunk parent(String qid, String docId, String text,
                               List<String> imageIds, String sourceUrl) {
        return new Chunk(qid + "#parent", null, qid, docId, ChunkType.PARENT,
                text, null, 0, text.length(), 0, imageIds, sourceUrl, text.length());
    }

    // 集中维护子块 ID 和父块关联，避免索引中出现孤儿块。
    public static Chunk child(String qid, String docId, String text, String section,
                              int start, int end, int ordinal,
                              List<String> imageIds, String sourceUrl) {
        return new Chunk(qid + "#c" + ordinal, qid + "#parent", qid, docId, ChunkType.CHILD,
                text, section, start, end, ordinal, imageIds, sourceUrl, text.length());
    }
}
