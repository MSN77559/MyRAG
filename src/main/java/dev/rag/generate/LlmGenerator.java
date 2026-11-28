package dev.rag.generate;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.rag.core.AnswerRecord;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

public final class LlmGenerator {
    private static final Pattern MARKER = Pattern.compile("\\[\\d+\\]");
    private final CompletionClient client;
    private final PromptBuilder prompts = new PromptBuilder();
    private final ObjectMapper mapper = new ObjectMapper();

    public LlmGenerator(CompletionClient client) {
        this.client = Objects.requireNonNull(client, "client");
    }

    public AnswerRecord generate(String question, ContextAssembler.AssemblyResult context) {
        Objects.requireNonNull(context, "context");
        PromptBuilder.Messages messages = prompts.build(question, context.text());
        Exception last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            String response = client.complete(messages.system(), messages.user());
            try {
                JsonNode json = mapper.readTree(stripFence(response));
                if (json == null || json.isMissingNode()) {
                    throw new RetryableOutputException("聊天结果中的 JSON 为空");
                }
                return parseAnswer(json, context);
            } catch (JsonProcessingException | RetryableOutputException e) {
                last = e;
            }
        }
        throw new IllegalStateException("聊天结果 JSON 或必要字段无效，重试 1 次后仍未成功", last);
    }

    private AnswerRecord parseAnswer(JsonNode json, ContextAssembler.AssemblyResult context) {
        if (json == null || !json.isObject()) {
            throw new IllegalStateException("聊天结果必须是 JSON 对象");
        }
        JsonNode answerNode = json.get("answer");
        if (answerNode == null || answerNode.isNull()
                || (answerNode.isTextual() && answerNode.textValue().isBlank())) {
            throw new RetryableOutputException("聊天结果中的 answer 为空");
        }
        if (!answerNode.isTextual() || !json.path("refused").isBoolean() || !json.path("citations").isArray()) {
            throw new IllegalStateException("聊天结果字段类型无效");
        }
        if (!json.path("refused").booleanValue() && json.path("citations").isEmpty()) {
            throw new RetryableOutputException("未拒答但 citations 为空");
        }
        List<String> keyPoints = strings(json.path("keyPoints"), "keyPoints");
        List<String> followups = strings(json.path("followups"), "followups");
        Map<String, AnswerRecord.Citation> available = new LinkedHashMap<>();
        for (int i = 0; i < context.contributions().size(); i++) {
            ContextAssembler.Contribution item = context.contributions().get(i);
            String marker = "[" + (i + 1) + "]";
            available.put(marker, new AnswerRecord.Citation(marker, item.qid(), item.title()));
        }
        List<AnswerRecord.Citation> citations = new ArrayList<>();
        for (JsonNode citation : json.path("citations")) {
            if (!citation.isObject() || !citation.path("marker").isTextual()) {
                throw new RetryableOutputException("聊天结果中的引用编号格式无效");
            }
            String marker = citation.path("marker").textValue();
            if (!MARKER.matcher(marker).matches()) {
                throw new RetryableOutputException("聊天结果中的引用编号格式无效");
            }
            AnswerRecord.Citation source = available.get(marker);
            if (source == null) {
                // 保留格式合法但不存在的编号，交由只读检查器报告。
                source = new AnswerRecord.Citation(marker, citation.path("qid").asText(""),
                        citation.path("question").asText(""));
            }
            citations.add(source);
        }
        if (json.path("refused").booleanValue()) {
            // 模型明确拒答时统一结果，避免附带无引用的猜测或额外结论。
            return AnswerRecord.insufficient();
        }
        return new AnswerRecord(json.path("answer").textValue(), keyPoints,
                citations, followups, json.path("refused").booleanValue());
    }

    private List<String> strings(JsonNode node, String field) {
        if (!node.isArray()) {
            throw new IllegalStateException("聊天结果中的 " + field + " 必须是数组");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalStateException("聊天结果中的 " + field + " 必须只包含字符串");
            }
            values.add(item.textValue());
        }
        return values;
    }

    private String stripFence(String response) {
        String text = Objects.requireNonNull(response, "response").strip();
        if (!text.startsWith("```")) {
            return text;
        }
        int firstNewline = text.indexOf('\n');
        int closing = text.lastIndexOf("```");
        if (firstNewline < 0 || closing <= firstNewline || !text.substring(closing + 3).isBlank()) {
            return text;
        }
        String language = text.substring(3, firstNewline).strip();
        if (!language.isEmpty() && !language.equalsIgnoreCase("json")) {
            return text;
        }
        return text.substring(firstNewline + 1, closing).strip();
    }

    @FunctionalInterface
    public interface CompletionClient {
        String complete(String system, String user);
    }

    private static final class RetryableOutputException extends RuntimeException {
        private RetryableOutputException(String message) {
            super(message);
        }
    }
}
