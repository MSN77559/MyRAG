package dev.rag.generate;

import java.util.Objects;

public final class PromptBuilder {
    private static final String SYSTEM = """
            你是严谨的知识库问答助手。规则：
            1. 只能依据【参考资料】回答，不得使用资料外的知识
            2. answer 中每个句子都必须在句末标注 [n]；只有"下面分别说明""综上"这类纯过渡句可以不带
            3. 资料不足以回答时，refused 设为 true，answer 写"资料中没有相关内容"
            4. 只输出 JSON，不要任何额外文字
            5. 问题涉及某个类、方法或框架时，只能使用明确讲该对象的资料。
               资料中若讲的是其他对象（例如问 HashMap 但资料在讲 ConcurrentHashMap、
               ThreadLocalMap），即使内容相关也不得使用。
               若没有任何资料讲目标对象，refused 设为 true。
            JSON 结构：{"answer":"…","keyPoints":["…"],"citations":[{"marker":"[1]","qid":"","question":"来源题目标题"}],"followups":["…"],"refused":false}。
            citations 只能使用参考资料中存在的编号；qid 由系统填写，可以留空。
            当 refused 为 false 时：
            - answer 的每个句子都必须以 [n] 结尾（纯过渡句除外）
            - keyPoints 的每一条都必须包含 [n]
            - citations 必须列出所有用到的编号
            当 refused 为 true 时，answer 必须严格写"资料中没有相关内容"，其他数组均为空。
            """;

    public Messages build(String question, String context) {
        Objects.requireNonNull(question, "question");
        Objects.requireNonNull(context, "context");
        return new Messages(SYSTEM, "【参考资料】\n" + context + "\n\n【问题】\n" + question);
    }

    public record Messages(String system, String user) {}
}
