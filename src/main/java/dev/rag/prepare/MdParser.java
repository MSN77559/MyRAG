package dev.rag.prepare;

import dev.rag.core.RawDoc;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

public final class MdParser {
    public FrontMatter parseFrontMatter(RawDoc raw) {
        Objects.requireNonNull(raw, "raw");
        if (raw.rawText() == null) {
            return new FrontMatter(null, null, List.of());
        }

        var lines = raw.rawText().lines().iterator();
        if (!lines.hasNext() || !lines.next().strip().equals("---")) {
            return new FrontMatter(null, null, List.of());
        }

        // 先确认头部闭合，避免将损坏头部之后的正文误当成元数据。
        List<String> header = new ArrayList<>();
        boolean closed = false;
        while (lines.hasNext()) {
            String line = lines.next();
            if (line.strip().equals("---")) {
                closed = true;
                break;
            }
            header.add(line);
        }
        if (!closed) {
            return new FrontMatter(null, null, List.of());
        }

        String title = null;
        String category = null;
        List<String> tags = new ArrayList<>();
        boolean inTags = false;
        int tagIndent = -1;
        for (String line : header) {
            String trimmed = line.strip();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int indent = line.length() - line.stripLeading().length();
            if (indent > 0 || trimmed.startsWith("- ") || trimmed.equals("-")) {
                // 仅放行 tag 的同层列表项，head 等嵌套结构中的同名字段不能泄漏进来。
                if (inTags && trimmed.startsWith("- ")) {
                    if (tagIndent < 0) {
                        tagIndent = indent;
                    }
                    if (indent == tagIndent) {
                        String tag = scalar(trimmed.substring(2));
                        if (tag != null && !tag.isBlank()) {
                            tags.add(tag);
                        }
                    }
                }
                continue;
            }

            inTags = false;
            tagIndent = -1;
            int colon = line.indexOf(':');
            if (colon < 1) {
                continue;
            }
            String key = line.substring(0, colon).strip();
            String value = line.substring(colon + 1).strip();
            switch (key) {
                case "title" -> title = scalar(value);
                case "category" -> category = scalar(value);
                case "tag" -> {
                    tags.clear();
                    inTags = value.isEmpty() || value.startsWith("#");
                }
                default -> {
                }
            }
        }
        return new FrontMatter(title, category, tags);
    }

    private String scalar(String value) {
        if (value.isEmpty() || value.startsWith("#")) {
            return null;
        }
        char first = value.charAt(0);
        if (first == '\'' || first == '"') {
            int end = value.lastIndexOf(first);
            if (end == 0) {
                return null;
            }
            String suffix = value.substring(end + 1).strip();
            if (!suffix.isEmpty() && !suffix.startsWith("#")) {
                return null;
            }
            String unquoted = value.substring(1, end);
            return first == '\'' ? unquoted.replace("''", "'") : unquoted;
        }
        // 复杂 YAML 值交给后续需求处理，不能把容器或多行标记当作分类名。
        if (first == '[' || first == '{' || first == '|' || first == '>') {
            return null;
        }
        for (int i = 1; i < value.length(); i++) {
            if (value.charAt(i) == '#' && Character.isWhitespace(value.charAt(i - 1))) {
                value = value.substring(0, i).stripTrailing();
                break;
            }
        }
        return value.equals("~") || value.equalsIgnoreCase("null") ? null : value;
    }
}
