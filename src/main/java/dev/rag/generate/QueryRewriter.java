package dev.rag.generate;

import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

public final class QueryRewriter {
    private static final List<String> TRIGGERS = List.of("它", "他", "她", "这", "那", "该", "上面", "刚才", "还有", "呢");
    private static final String SYSTEM = """
            你是一个查询改写器。根据对话历史，把【本轮问题】改写成不依赖上下文、可以独立用于检索的完整问题。

            规则：
            - 先根据领域语义判断指代能否唯一确定一个对象：能唯一确定时只写那一个；多个对象都成立或无法判断时，把候选对象都写上
            - 例如上一轮比较 ArrayList 和 LinkedList，追问“它的扩容机制”时，LinkedList 没有数组容量扩容机制，应只问“ArrayList 的扩容机制是什么”
            - 对“还有呢”等追问，结合上一轮问题和答案摘要，询问该主题尚未说明的其他细节
            - 只输出改写后的问句本身，不要解释、不要引号、不要“改写为：”前缀
            - 如果【本轮问题】本身已经完整，原样输出
            """;
    private static final String TERM_SYSTEM = """
            你是搜索查询改写器。把用户的口语问题改写成更利于检索的查询。
            规则：
            1. 如果用户用了描述性说法而不是术语，补上对应的中文术语和英文术语
            2. 保留问题里的实体名（类名、方法名、字段名）原样
            3. 直接输出一行查询词，不要解释、不要引号、不要“改写为：”前缀
            4. 如果原问题已经是术语表达，原样输出

            输入：查数据的时候光看索引不查表，那叫啥
            输出：覆盖索引 不回表 covering index
            输入：class 文件里存字符串常量和方法名的那块区域叫什么
            输出：常量池 Constant Pool 字符串常量 方法名
            输入：Java 里方法名和变量名一般怎么写
            输出：Java 命名规范 驼峰命名 camelCase 下划线 snake_case
            输入：配置文件里的字段名用下划线还是驼峰
            输出：蛇形命名法 snake_case 驼峰命名法 camelCase 命名规范
            输入：ThreadLocalMap 满了会怎样
            输出：ThreadLocalMap 扩容机制 阈值 rehash
            输入：HashMap 的扩容机制是什么
            输出：HashMap 扩容机制 resize rehash
            """;
    private final LlmGenerator.CompletionClient client;
    private final Consumer<String> warning;

    public QueryRewriter(LlmGenerator.CompletionClient client) {
        this(client, System.err::println);
    }

    QueryRewriter(LlmGenerator.CompletionClient client, Consumer<String> warning) {
        this.client = Objects.requireNonNull(client, "client");
        this.warning = Objects.requireNonNull(warning, "warning");
    }

    public String expandTerms(String question) {
        Objects.requireNonNull(question, "question");
        String result;
        try {
            result = client.complete(TERM_SYSTEM, "输入：" + question);
        } catch (RuntimeException e) {
            warning.accept("警告：术语扩展调用失败，使用原问题");
            return question;
        }
        String candidate = result == null ? "" : result.strip();
        if (candidate.equals(question)) return question;
        if (candidate.isEmpty() || candidate.length() > 100 || candidate.contains("改写")
                || candidate.contains("输入：") || candidate.contains("输出：")
                || candidate.contains("输入:") || candidate.contains("输出:")
                || candidate.contains("\n") || candidate.contains("\r") || startsWithQuote(candidate)) {
            warning.accept("警告：术语扩展结果无效，使用原问题");
            return question;
        }
        return candidate;
    }

    public String rewrite(String current, ChatSession session) {
        Objects.requireNonNull(current, "current");
        Objects.requireNonNull(session, "session");
        if (!session.hasHistory() || current.length() > 25
                || TRIGGERS.stream().noneMatch(current::contains)) {
            return current;
        }
        String prompt = "【上一轮问题】" + session.lastQuestion()
                + "\n【上一轮答案摘要】" + session.lastAnswerSummary()
                + "\n【本轮问题】" + current;
        String result;
        try {
            result = client.complete(SYSTEM, prompt);
        } catch (RuntimeException e) {
            // 改写服务不可用时保留原问题，使查询链路仍可继续。
            warning.accept("警告：查询改写调用失败，使用原问题");
            return current;
        }
        String candidate = result == null ? "" : result.strip();
        if (candidate.isEmpty() || candidate.length() > 60 || candidate.contains("改写")
                || candidate.contains("问题：") || candidate.contains("问题:")
                || candidate.equals(current) || candidate.contains("\n") || candidate.contains("\r")
                || startsWithQuote(candidate)) {
            warning.accept("警告：查询改写结果无效或未变化，使用原问题");
            return current;
        }
        return candidate;
    }

    private boolean startsWithQuote(String value) {
        if (value.isEmpty()) return false;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        return first == '"' || first == '\'' || first == '“' || first == '‘' || first == '「'
                || last == '"' || last == '\'' || last == '”' || last == '’' || last == '」';
    }
}
