package dev.rag.prepare;

import dev.rag.core.RawDoc;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public final class Loader {
    private static final Set<String> SKIPPED_DIRECTORIES =
            Set.of(".git", ".vuepress", "snippets", "node_modules");

    private final MdParser parser = new MdParser();

    public List<RawDoc> load(Path root) throws IOException {
        Path base = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
        if (!Files.isDirectory(base)) {
            throw new IOException("语料根目录不存在或不是目录: " + base);
        }

        List<Path> paths = new ArrayList<>();
        Files.walkFileTree(base, new SimpleFileVisitor<>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                // 在进入目录前剪枝，避免读取配置和依赖目录中的无关语料。
                return dir.getFileName() != null
                        && SKIPPED_DIRECTORIES.contains(dir.getFileName().toString())
                        ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
            }

            @Override
            public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                if (attrs.isRegularFile()
                        && file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md")) {
                    paths.add(file);
                }
                return FileVisitResult.CONTINUE;
            }
        });

        // 固定读取顺序，避免不同文件系统的遍历顺序影响后续验收和处理。
        paths.sort(Comparator.comparing(path -> relativePath(base, path)));
        MessageDigest sha1 = sha1();
        List<RawDoc> docs = new ArrayList<>(paths.size());
        for (Path path : paths) {
            String sourcePath = relativePath(base, path);
            String docId = HexFormat.of().formatHex(
                    sha1.digest(sourcePath.getBytes(StandardCharsets.UTF_8))).substring(0, 8);
            String rawText = Files.readString(path, StandardCharsets.UTF_8);
            String fileName = path.getFileName().toString();
            String fallbackTitle = fileName.substring(0, fileName.lastIndexOf('.'));
            String loadedAt = Instant.now().toString();
            RawDoc raw = new RawDoc(docId, sourcePath, rawText, fallbackTitle, loadedAt, "md");
            String title = parser.parseFrontMatter(raw).title();
            docs.add(new RawDoc(docId, sourcePath, rawText,
                    title == null || title.isBlank() ? fallbackTitle : title, loadedAt, "md"));
        }
        return docs;
    }

    private String relativePath(Path base, Path path) {
        return base.relativize(path).toString().replace('\\', '/');
    }

    private MessageDigest sha1() {
        try {
            return MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 未提供 SHA-1", e);
        }
    }
}
