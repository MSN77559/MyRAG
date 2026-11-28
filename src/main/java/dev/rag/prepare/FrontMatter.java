package dev.rag.prepare;

import java.util.List;

public record FrontMatter(String title, String category, List<String> tags) {
    public FrontMatter {
        // 避免调用方后续修改原列表，使已解析的元数据发生变化。
        tags = tags == null ? List.of() : List.copyOf(tags);
    }
}
