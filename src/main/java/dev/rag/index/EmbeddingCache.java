package dev.rag.index;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

public final class EmbeddingCache implements Embedder, Closeable {
    private static final int FLUSH_SIZE = 200;
    private static final int BATCH_SIZE = 32;
    private final Path path;
    private final Embedder delegate;
    private final ObjectMapper mapper = new ObjectMapper();
    private final Map<String, float[]> vectors = new HashMap<>();
    private final List<String> pending = new ArrayList<>();
    private long hits;
    private long misses;
    private long apiCount;
    private boolean closed;

    public EmbeddingCache(Path path, Embedder delegate) throws IOException {
        this.path = Objects.requireNonNull(path, "path");
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        load();
    }

    private void load() throws IOException {
        if (!Files.exists(path)) {
            return;
        }
        try (BufferedReader reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
            String line;
            int lineNumber = 0;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                if (line.isBlank()) {
                    continue;
                }
                JsonNode node = mapper.readTree(line);
                if (node == null || !node.path("key").isTextual() || !node.path("vector").isArray()
                        || node.path("vector").isEmpty()) {
                    throw new IOException("缓存格式错误，行号: " + lineNumber);
                }
                JsonNode array = node.path("vector");
                float[] vector = new float[array.size()];
                for (int i = 0; i < vector.length; i++) {
                    if (!array.get(i).isNumber() || !Float.isFinite(array.get(i).floatValue())) {
                        throw new IOException("缓存向量无效，行号: " + lineNumber);
                    }
                    vector[i] = array.get(i).floatValue();
                }
                vectors.put(node.path("key").textValue(), vector);
            }
        }
    }

    @Override
    public float[] embed(String text) {
        return embedBatch(List.of(text)).getFirst();
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (closed) {
            throw new IllegalStateException("embedding 缓存已关闭");
        }
        Objects.requireNonNull(texts, "texts");
        List<String> keys = new ArrayList<>(texts.size());
        Map<String, String> missing = new LinkedHashMap<>();
        for (String text : texts) {
            String key = key(Objects.requireNonNull(text, "text"));
            keys.add(key);
            if (vectors.containsKey(key) || missing.containsKey(key)) {
                hits++;
            } else {
                misses++;
                missing.put(key, text);
            }
        }
        List<Map.Entry<String, String>> entries = new ArrayList<>(missing.entrySet());
        for (int start = 0; start < entries.size(); start += BATCH_SIZE) {
            List<Map.Entry<String, String>> batch = entries.subList(start, Math.min(start + BATCH_SIZE, entries.size()));
            List<float[]> result = delegate.embedBatch(batch.stream().map(Map.Entry::getValue).toList());
            if (result.size() != batch.size()) {
                throw new IllegalStateException("embedding 结果数量与请求不一致");
            }
            apiCount += batch.size();
            for (int i = 0; i < batch.size(); i++) {
                float[] vector = Objects.requireNonNull(result.get(i), "vector");
                if (vector.length == 0) {
                    throw new IllegalStateException("embedding 向量为空");
                }
                for (float value : vector) {
                    if (!Float.isFinite(value)) {
                        throw new IllegalStateException("embedding 向量包含非有限数值");
                    }
                }
                String key = batch.get(i).getKey();
                vectors.put(key, vector.clone());
                pending.add(key);
                if (pending.size() >= FLUSH_SIZE) {
                    try {
                        flush();
                    } catch (IOException e) {
                        throw new UncheckedIOException("写入 embedding 缓存失败", e);
                    }
                }
            }
        }
        List<float[]> result = new ArrayList<>(keys.size());
        for (String key : keys) {
            result.add(vectors.get(key).clone());
        }
        return result;
    }

    public long hitCount() {
        return hits;
    }

    public long missCount() {
        return misses;
    }

    public long apiCount() {
        return apiCount;
    }

    private void flush() throws IOException {
        if (pending.isEmpty()) {
            return;
        }
        Path parent = path.toAbsolutePath().getParent();
        Files.createDirectories(parent);
        try (BufferedWriter writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
            for (String key : pending) {
                ObjectNode record = mapper.createObjectNode().put("key", key);
                ArrayNode array = record.putArray("vector");
                for (float value : vectors.get(key)) {
                    array.add(value);
                }
                writer.write(mapper.writeValueAsString(record));
                writer.newLine();
            }
        }
        pending.clear();
    }

    @Override
    public void close() throws IOException {
        if (!closed) {
            flush();
            closed = true;
        }
    }

    private String key(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash).substring(0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 未提供 SHA-1", e);
        }
    }
}
