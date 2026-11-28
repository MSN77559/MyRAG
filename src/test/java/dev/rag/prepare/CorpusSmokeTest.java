package dev.rag.prepare;

import dev.rag.core.RawDoc;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CorpusSmokeTest {
    @TempDir
    Path tempRoot;

    private final MdParser parser = new MdParser();

    @Test
    void printsRealCorpusCategoryDistribution() throws IOException {
        Path root = Path.of("data", "docs", "JavaGuide", "docs");
        assertTrue(Files.isDirectory(root), "请先将语料放入 data/docs/JavaGuide/docs");
        List<RawDoc> docs = new Loader().load(root);
        assertFalse(docs.isEmpty(), "语料目录中应有可加载的 Markdown 文件");

        Map<String, Long> categories = new TreeMap<>();
        int parsedCount = 0;
        for (RawDoc doc : docs) {
            String category = parser.parseFrontMatter(doc).category();
            if (category != null && !category.isBlank()) {
                parsedCount++;
                categories.merge(category, 1L, Long::sum);
            }
        }

        int failedCount = docs.size() - parsedCount;
        System.out.println("文件总数: " + docs.size());
        System.out.println("解析出 category 的数量: " + parsedCount);
        System.out.printf(Locale.ROOT, "解析失败比例: %.2f%%%n", failedCount * 100.0 / docs.size());
        System.out.println("category 分布前 15:");
        categories.entrySet().stream()
                .sorted(Map.Entry.<String, Long>comparingByValue(Comparator.reverseOrder())
                        .thenComparing(Map.Entry.comparingByKey()))
                .limit(15)
                .forEach(entry -> System.out.println(entry.getKey() + ": " + entry.getValue()));

        assertTrue(failedCount * 100L <= docs.size() * 5L,
                "category 解析失败比例超过 5%: " + failedCount + "/" + docs.size());
        for (String expected : List.of("Java", "数据库", "计算机基础")) {
            assertTrue(categories.containsKey(expected), "应解析出真实分类: " + expected);
        }
    }

    @Test
    void loadsUtf8RelativePathsAndSkipsExcludedDirectories() throws IOException {
        String text = """
                ---
                title: 中文标题
                category: Java
                tag:
                  - 并发
                ---
                ### 为什么使用线程池？
                保留原始正文。
                """;
        write("学习/题目.md", text);
        write("备用.md", "---\ncategory: 数据库\n---\n正文");
        write("说明.txt", "不是 Markdown");
        for (String directory : List.of(".git", ".vuepress", "snippets", "node_modules")) {
            write("嵌套/" + directory + "/不加载.md", text);
        }

        List<RawDoc> docs = new Loader().load(tempRoot);
        assertEquals(2, docs.size());
        RawDoc doc = docs.stream().filter(raw -> raw.sourcePath().equals("学习/题目.md"))
                .findFirst().orElseThrow();
        assertEquals("65ecf725", doc.docId());
        assertEquals("中文标题", doc.title());
        assertEquals(text, doc.rawText());
        assertEquals("md", doc.format());
        assertDoesNotThrow(() -> Instant.parse(doc.loadedAt()));
        assertEquals("备用", docs.stream().filter(raw -> raw.sourcePath().equals("备用.md"))
                .findFirst().orElseThrow().title());
    }

    @Test
    void isolatesNestedMetadataAndStopsAtClosingDelimiter() {
        FrontMatter frontMatter = parser.parseFrontMatter(raw("""
                ---
                title: 'Java: 基础' # 保留引号内的冒号
                category: Java # 不属于分类名
                tag:
                  - Java基础
                  - "并发"
                head:
                  title: 错误标题
                  category: 错误分类
                  tag:
                    - 不应收录
                  - - meta
                    - name: keywords
                      content: 元数据
                ---
                category: 正文不是分类
                tag:
                  - 正文不是标签
                ---
                category: 后续分隔线也不是头部
                """));

        assertEquals("Java: 基础", frontMatter.title());
        assertEquals("Java", frontMatter.category());
        assertEquals(List.of("Java基础", "并发"), frontMatter.tags());
        assertThrows(UnsupportedOperationException.class, () -> frontMatter.tags().add("额外标签"));
    }

    @Test
    void resumesTopLevelParsingAfterUnknownNestedStructure() {
        FrontMatter frontMatter = parser.parseFrontMatter(raw("""
                ---
                head:
                  title: 不应收录
                  category: 不应收录
                  - - meta
                    - name: description
                title: 操作系统
                category: 计算机基础
                tag:
                  - 操作系统
                ---
                """));
        assertEquals("操作系统", frontMatter.title());
        assertEquals("计算机基础", frontMatter.category());
        assertEquals(List.of("操作系统"), frontMatter.tags());
    }

    @Test
    void ignoresMissingOrUnclosedFrontMatter() {
        for (String text : List.of("", "正文\n---\ncategory: Java\n---",
                "---\ntitle: 未闭合\ncategory: Java")) {
            FrontMatter frontMatter = parser.parseFrontMatter(raw(text));
            assertNull(frontMatter.title());
            assertNull(frontMatter.category());
            assertTrue(frontMatter.tags().isEmpty());
        }
    }

    @Test
    void fallsBackForBlankAndMissingTitles() throws IOException {
        write("无头部.md", "### 正文标题不作为文档标题\n正文");
        write("空标题.md", "---\ntitle: ''\ncategory: Java\n---\n正文");
        for (RawDoc doc : new Loader().load(tempRoot)) {
            assertEquals(doc.sourcePath().replace(".md", ""), doc.title());
        }
        assertThrows(IOException.class, () -> new Loader().load(tempRoot.resolve("不存在")));
    }

    private RawDoc raw(String text) {
        return new RawDoc("test-doc", "test.md", text, "test", "", "md");
    }

    private void write(String relativePath, String text) throws IOException {
        Path path = tempRoot.resolve(relativePath);
        Files.createDirectories(path.getParent());
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }
}
