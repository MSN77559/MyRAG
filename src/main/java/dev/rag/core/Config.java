package dev.rag.core;

import java.util.Map;
import java.util.Properties;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.io.IOException;

public record Config(int contextCandidateK, int contextMaxQuestions,
                     int contextBudget, int contextBodyChars) {
    public Config() {
        this(30, 3, 1800, 600);
    }

    public Config {
        if (contextCandidateK <= 0 || contextMaxQuestions <= 0
                || contextBudget < 0 || contextBodyChars < 8) {
            throw new IllegalArgumentException("上下文配置无效");
        }
    }

    public static ChatSettings chatFromEnvironment() {
        return chatFromEnvironment(System.getenv());
    }

    public static RerankSettings rerankSettings() throws IOException {
        Properties properties = new Properties();
        Path path = Path.of("data", "config", "config.local.properties");
        if (Files.exists(path)) {
            try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                properties.load(reader);
            }
        }
        return rerankSettings(System.getenv(), properties);
    }

    public static RerankSettings rerankSettings(Map<String, String> environment, Properties properties) {
        String key = setting(environment, properties, "RAG_RERANK_API_KEY", "");
        String chatBase = setting(environment, properties, "RAG_CHAT_BASE_URL", "https://api.deepseek.com/v1");
        String base = setting(environment, properties, "RAG_RERANK_BASE_URL", chatBase);
        String model = setting(environment, properties, "RAG_RERANK_MODEL", "BAAI/bge-reranker-v2-m3");
        int topN;
        try {
            topN = Integer.parseInt(setting(environment, properties, "RAG_RERANK_TOP_N", "20"));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("RAG_RERANK_TOP_N 必须是正整数", e);
        }
        if (topN <= 0) throw new IllegalArgumentException("RAG_RERANK_TOP_N 必须是正整数");
        return new RerankSettings(base, key, model, topN);
    }

    private static String setting(Map<String, String> env, Properties properties, String name, String fallback) {
        return valueOrDefault(env.get(name), valueOrDefault(properties.getProperty(name), fallback));
    }

    public record RerankSettings(String baseUrl, String apiKey, String model, int topN) {
        public boolean enabled() { return apiKey != null && !apiKey.isBlank(); }
        @Override public String toString() { return "RerankSettings[baseUrl=" + baseUrl + ", model=" + model + ", topN=" + topN + "]"; }
    }

    public static ChatSettings chatFromEnvironment(Map<String, String> environment) {
        String key = environment.get("RAG_CHAT_API_KEY");
        if (key == null || key.isBlank()) {
            throw new IllegalStateException("请设置环境变量 RAG_CHAT_API_KEY");
        }
        String base = valueOrDefault(environment.get("RAG_CHAT_BASE_URL"), "https://api.deepseek.com/v1");
        String model = valueOrDefault(environment.get("RAG_CHAT_MODEL"), "deepseek-chat");
        String rawTemperature = valueOrDefault(environment.get("RAG_CHAT_TEMPERATURE"), "0.0");
        double temperature;
        try {
            temperature = Double.parseDouble(rawTemperature);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("环境变量 RAG_CHAT_TEMPERATURE 必须是数字", e);
        }
        if (!Double.isFinite(temperature)) {
            throw new IllegalArgumentException("环境变量 RAG_CHAT_TEMPERATURE 必须是有限数字");
        }
        return new ChatSettings(base, key.strip(), model, temperature);
    }

    private static String valueOrDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    public static final class ChatSettings {
        private final String baseUrl;
        private final String apiKey;
        private final String model;
        private final double temperature;

        private ChatSettings(String baseUrl, String apiKey, String model, double temperature) {
            this.baseUrl = baseUrl;
            this.apiKey = apiKey;
            this.model = model;
            this.temperature = temperature;
        }

        public String baseUrl() { return baseUrl; }
        public String apiKey() { return apiKey; }
        public String model() { return model; }
        public double temperature() { return temperature; }
    }
}
