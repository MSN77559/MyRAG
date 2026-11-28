package dev.rag.core;

import java.util.Objects;

public record RawDoc(
        String docId,
        String sourcePath,
        String rawText,
        String title,
        String loadedAt,
        String format
) {
    public RawDoc {
        Objects.requireNonNull(docId, "docId");
        Objects.requireNonNull(sourcePath, "sourcePath");
        loadedAt = loadedAt == null ? "" : loadedAt;
        format = format == null ? "md" : format;
        title = title == null ? "" : title;
    }

    // 避免将只有成功状态码、却没有正文的响应交给后续解析。
    public boolean ok() {
        return !rawText.isBlank();
    }
}
