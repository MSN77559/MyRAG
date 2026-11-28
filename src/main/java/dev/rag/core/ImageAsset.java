package dev.rag.core;

import java.util.Objects;

public record ImageAsset(
        String iid,
        String docId,
        String qid,
        String localPath,
        String rawRef,
        String contentType,
        long byteSize,
        String alt,
        String caption,
        CaptionSource captionSource,
        String anchorSection,
        int order
) {
    public ImageAsset {
        Objects.requireNonNull(iid, "iid");
        Objects.requireNonNull(docId, "docId");
        captionSource = captionSource == null ? CaptionSource.NONE : captionSource;
    }

    public boolean downloaded() {
        return localPath != null && byteSize > 0;
    }

    // 跳过缺失或空白的描述，避免检索文本混入无意义的占位内容。
    public String searchableText() {
        StringBuilder sb = new StringBuilder("【图片】");
        if (caption != null && !caption.isBlank()) {
            sb.append(caption);
        }
        if (alt != null && !alt.isBlank()) {
            sb.append(" ").append(alt);
        }
        return sb.toString().trim();
    }
}
