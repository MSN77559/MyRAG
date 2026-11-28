# personal-rag

基于 Java 的检索增强生成（RAG）助手，将 JavaGuide 面试题库转化为可检索、可追问、带出处的知识库。

## 功能清单

- **题库解析与切块**。按 Markdown 标题提取问答，检索时匹配答案子块，命中后回查所属题目的完整答案。
- **语义检索与重排**。使用内存向量索引，支持按需接入重排服务。BM25 和 RRF 混合检索可通过 CLI 进行对照评测。
- **答案生成与校验**。返回答案、要点、引用和建议追问，检查引用编号、引用覆盖和数字依据，并在资料不足时返回拒答。
- **多轮问答**。提供 Web 页面、HTTP API 和 CLI。利用上一轮问答改写含指代的追问，Web 会话还会过滤已用资料。
- **检索评测**。按题型查看召回效果，使用 Recall@K 和 MRR 比较不同检索配置。

## 技术栈

`Java 21` · `Maven` · `JDK HttpServer` · `Jackson` · `OpenAI 兼容 API` · `HTML / CSS / JavaScript` · `JUnit 5`

## 系统架构

```mermaid
flowchart TD
    subgraph Indexing["语料与索引"]
        Docs["JavaGuide Markdown"] --> Parse["问答解析与父子切块"]
        Parse --> Embed["子块向量化"]
        Embed --> Index["内存向量索引"]
        Embed <--> Cache["本地 JSONL 向量缓存"]
    end

    subgraph Answering["问答链路"]
        Input["Web / HTTP API / CLI"] --> Query["用户问题与可选的追问改写"]
        Query --> Retrieve["向量召回与可选重排"]
        Retrieve --> Context["回查父块、去重与上下文组装"]
        Context --> Generate["LLM 生成结构化答案"]
        Generate --> Output["校验引用与数字，返回答案与出处"]
    end

    Index --> Retrieve
    Parse -->|题目原文| Context
```

项目在 Java 进程内构建索引，向量缓存写入 `data/cache/embeddings.jsonl`，因此可在多次运行之间复用已计算的向量。

## 环境要求

| 项目 | 要求 |
| --- | --- |
| JDK | 21 或更高 |
| Maven | 建议 3.9 或更高，确保 `mvn -v` 可执行 |
| Git | 用于获取 JavaGuide 语料 |
| 模型服务 | 可访问的 OpenAI 兼容 Embedding 和 Chat API，以及对应的模型名与 API Key |

本地部署使用文件和内存索引即可。示例命令使用 PowerShell。

## 快速部署

在本项目根目录执行以下步骤。

### 1. 获取语料

```powershell
git clone --depth 1 https://github.com/Snailclimb/JavaGuide.git data/docs/JavaGuide
```

程序读取 `data/docs/JavaGuide/docs/` 下的 Markdown 文件。

### 2. 配置模型服务

将以下占位值替换为服务商提供的 API 基础地址、密钥和模型名。程序会在基础地址后拼接 `/embeddings` 或 `/chat/completions`。

```powershell
$env:RAG_EMBED_BASE_URL = 'https://api.example.com/v1'
$env:RAG_EMBED_API_KEY  = 'your-embedding-api-key'
$env:RAG_EMBED_MODEL    = 'your-embedding-model'

$env:RAG_CHAT_BASE_URL  = 'https://api.example.com/v1'
$env:RAG_CHAT_API_KEY   = 'your-chat-api-key'
$env:RAG_CHAT_MODEL     = 'your-chat-model'
```

如需启用重排，设置 `RAG_RERANK_API_KEY`、`RAG_RERANK_BASE_URL` 和 `RAG_RERANK_MODEL`。程序调用该基础地址下的 `/rerank`。

### 3. 预热索引并启动

```powershell
mvn compile exec:java '-Dexec.args=ingest'
mvn exec:java '-Dexec.args=serve'
```

首次预热会调用 Embedding API 批量计算向量。看到启动提示后，打开 [本地 Web 页面](http://127.0.0.1:8080/) 开始提问。也可以通过 `mvn exec:java '-Dexec.args=chat'` 启动命令行对话。

## 接口演示

保持服务运行，在另一个 PowerShell 终端执行以下示例。演示时可先询问 ArrayList 与 LinkedList 的区别，再追问扩容机制，观察回答引用和查询改写结果。

| 接口 | 用途 |
| --- | --- |
| `GET /api/health` | 查看服务状态、索引子块数和向量维度 |
| `POST /api/ask` | 提交 `question`，通过可选的 `sessionId` 延续会话 |
| `GET /api/eval` | 运行向量检索评测，返回 Recall@K、MRR 和分组结果 |

```powershell
$base = 'http://127.0.0.1:8080'
Invoke-RestMethod -Uri "$base/api/health"

$sessionId = [guid]::NewGuid().ToString()
foreach ($question in @('ArrayList 和 LinkedList 有什么区别？', '它的扩容机制呢？')) {
    $json = @{ question = $question; sessionId = $sessionId } | ConvertTo-Json -Compress
    $body = [System.Text.Encoding]::UTF8.GetBytes($json)
    Invoke-RestMethod -Method Post -Uri "$base/api/ask" `
        -ContentType 'application/json; charset=utf-8' -Body $body |
        ConvertTo-Json -Depth 6
}

Invoke-RestMethod -Uri "$base/api/eval"
```

查看 `answer` 和 `citations` 可以对照答案与出处。`rewritten` 展示改写后的问句，原问句直接用于检索时该字段为 `null`。`refused` 标记是否拒答，`check` 和 `stats` 提供校验结果和上下文组装统计。

## 检索评测

在实验记录的一次 **38 道可答题**对照中，重排将向量检索的 Recall@1 从 **73.68%** 提升到 **78.95%**，两种配置的 Recall@5 均为 **86.84%**。实验配置和失败样例见 [实验记录](./EXPERIMENTS.md)。

可用以下命令在当前语料和模型配置下对照运行。配置重排服务后，可为向量检索评测加上 `--rerank`。

```powershell
mvn exec:java '-Dexec.args=eval --mode dense'
mvn exec:java '-Dexec.args=eval --mode hybrid'
```

## 项目结构

```text
src/main/java/dev/rag/
├── prepare/       语料加载、解析与切块
├── index/         向量缓存、检索、融合与重排
├── generate/      查询改写、上下文组装、生成与校验
├── core/          数据模型与配置
├── eval/          检索评测与 RRF 参数扫描
├── http/          本地 HTTP 服务
└── cli/           命令行入口
src/main/resources/web/   单页问答界面
src/test/                 Java 与前端测试
data/eval/                检索评测题集
```

设计过程和实现取舍见 [架构设计草稿](./ARCHITECTURE.md)、[数据模型](./DATA_MODEL.md)与[开发笔记](./NOTES.md)。

## 后续迭代计划

- **提高出处相关性**。验证实体一致性过滤，减少名称相近的 Java 类或方法混入上下文的情况。
- **扩充评测覆盖**。增加易混淆、跨文档和无答案问题，补充引用准确率与拒答表现的端到端评测。
- **降低更新成本**。为语料记录版本和内容指纹，验证增量更新向量索引的收益。

## 致谢与许可

题库来源为 [Snailclimb/JavaGuide](https://github.com/Snailclimb/JavaGuide)，采用 Apache-2.0 许可，用户按部署步骤自行获取语料。评测集的 `goldQuestion` 字段引用少量题目标题，用于定位对应资料。

本项目代码采用 [MIT 许可](./LICENSE)。
