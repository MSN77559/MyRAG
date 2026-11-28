# 个人知识问答助手 · 架构设计

> **方向**：面试八股问答（Java 体系为主）
> **技术栈**：Java 21+ / Maven / 单机
> **对应知识体系**：[all-in-rag](https://github.com/datawhalechina/all-in-rag) 第 1–7 章
> **配套文档**：`DATA_MODEL.md`（数据模型与 Java 类型定义）
> **版本**：v0.2

---

## 0. 怎么读这份文档

三条约定，先看这里，否则会误读后面所有内容：

1. **每个选型都是「假设」，不是结论。** 后面都跟着"怎么证伪"。不要接受它，去验证它。
2. **标 🔶 的部分超出自选范围**，属于本场景特化或工程优化，可跳过。
3. **目标值是待达成的，不是实测值。** 你跑出来的数字才算数。

---

## 1. 场景与约束

一句话：**把面经和题库变成可检索、可追问、带出处的问答系统。**

八股场景有三个特征，它们直接决定了架构，所以必须先讲：

| 特征 | 举例 | 对架构的要求 |
|---|---|---|
| 查询极短、彼此高度相似 | "HashMap 扩容" / "HashMap 底层" / "讲下 HashMap" | 问题空间比答案空间更好匹配 → 索引里要存问题向量 |
| 术语密集、数字敏感 | 阈值 8、扩容因子 0.75、容量是 2 的幂 | 必须有字面匹配（BM25）；生成后要做数字校验 |
| 答案成段有结构 | 结论 → 原理 → 细节 → 面试追问 | 检索用小块，返回用整题，不能只给碎片 |

**约束条件**

| 项 | 值 |
|---|---|
| 机器 | 16 GB / 1 TB / Windows |
| JDK | 21 LTS（本机 26 也能跑） |
| 部署 | 单机、无集群 |
| LLM | 走 API（不自建） |
| 语料 | GitHub 上的 Markdown 题库，1000 题量级 |

---

## 2. 总体架构

```
┌────────────────────────── 离线构建链路 ──────────────────────────┐
│                                                                  │
│  clone ─▶ md 解析 ─▶ 清洗去重 ──▶ 结构化 ──▶ 切块 ──▶ 向量化     │
│  仓库    标题层级    SimHash     题目/答案    父块+子块   bge      │
│                                                                  │
└───────────────────────────────┬──────────────────────────────────┘
                                ▼
                     ┌────────────────────┐
                     │   Lucene 索引      │
                     │  ├ 子块向量(HNSW)  │
                     │  ├ 子块文本(BM25)  │
                     │  ├ 问题向量        │
                     │  └ 分类/难度字段   │
                     └─────────┬──────────┘
                               ▼
┌────────────────────────── 在线查询链路 ──────────────────────────┐
│                                                                  │
│  问题 ──▶ 查询改写 ──▶ 两路召回 ──▶ RRF 合并 ──▶ 定型 ─────────  │
│            │              │                       │               │
│       口语→标准     向量 + BM25              取整题答案           │
│                                                        │         │
│                          ┌─────────────────────────────┘         │
│                          ▼                                       │
│                   上下文组装 ──▶ 生成(JSON) ──▶ 引用校验 ──▶ 答案 │
│                                                                  │
└──────────────────────────────────────────────────────────────────┘

          ⑤ 评测：贯穿全流程，20 题，每改一次跑一次
```

**四个模块 + 一个贯穿项**，一一对应仓库章节：

| 模块 | 对应章节 |
|---|---|
| ① 数据准备 | 第 2 章 数据加载 / 文本分块 |
| ② 索引构建 | 第 3 章 向量嵌入 / 向量数据库 / 索引优化 |
| ③ 检索优化 | 第 4 章 混合检索 / 查询改写 / 进阶检索 |
| ④ 生成集成 | 第 5 章 格式化生成 |
| ⑤ 评测 | 第 6 章 系统评估 |

---

## 3. 模块一：数据准备

### 3.0 语料从哪来

**决定：git clone 现成的 Markdown 题库，不爬网页。**

| | 爬网页 | clone 仓库 |
|---|---|---|
| 语料量 | 要抓几百个 URL | 一条命令 |
| 懒加载 / 防盗链 / JS 渲染 | 全要处理 | **不存在** |
| 图片 | 要下载、处理 base64 | **仓库内相对路径，直接读** |
| 反爬 | 随时被封 | 无 |
| 结构 | 每个站一个解析器 | 统一 Markdown |

候选仓库（许可自行确认）：

- `Snailclimb/JavaGuide` — Java 面试体系最全
- `CyC2018/CS-Notes` — 计算机基础 + Java
- `xiaolincoder/CS-Xmind-Note` — 图解笔记源

**代价**：你会失去"Web 抓取"这一块经验。这部分对学 RAG 零帮助，对学爬虫才有帮助——本项目不练。

**保留一个网页样本**：`data/samples/` 放 1 个 HTML，只用来练 jsoup，不参与主流程。

### 3.1 目标

| 指标 | 目标值 |
|---|---|
| 题库规模 | 800–1500 题，覆盖 8–10 个分类 |
| 字段完整率 | `question` / `answerMd` / `category` 达 100% |
| 重复率 | < 3% |
| 单题答案长度 | 300–800 字 |

### 3.2 数据模型

```java
public record Question(
    String qid,             // 稳定 ID：category + 标题的 sha256 前 8 位
    String question,        // 标准问法
    List<String> aliases,   // 别名/口语问法  ← 后面做问题匹配要用
    String category,        // Java基础 / JVM / 并发 / MySQL / Redis / Spring / 网络
    List<String> tags,      // HashMap, 红黑树, 扩容
    String difficulty,      // 初级 / 中级 / 高级
    String answerMd,        // 完整答案（父块）
    List<String> keyPoints, // 要点
    String sourcePath,      // 仓库内路径，如 java/collection/hashmap.md
    String updatedAt
) {}
```

**为什么要有 `aliases`**：八股同一道题有五六种问法。把别名显式记下来，检索时才有东西可匹配。

> 完整类型定义（`RawDoc` / `ImageAsset` / `Chunk` / 两个枚举）见 **`DATA_MODEL.md`**。

### 3.3 环节与选型

| 环节 | 选择 | 为什么 | 备选（否掉的理由） |
|---|---|---|---|
| 加载 | **git clone + 递归遍历 `.md`** | 语料现成，一次到位 | 爬网页：懒加载/防盗链/反爬耗 3 天，对学 RAG 零帮助 |
| 解析 | **手写 Markdown 解析**（按标题层级 + 跳过代码块） | 标题即题目边界，结构规整 | Tika / PDFBox：本场景几乎用不到 |
| 去重 | SimHash 64 位 + 题目归一化 | 多仓库之间大量重复题 | 纯 sha256 只能抓完全相同 |
| 切块 | **父块 = 整题；子块 = 答案按 `##` 切** | 检索要聚焦（子块），生成要完整（父块） | 固定字数滑窗会切断要点列表 |
| 子块上下文 | 每个子块前拼 `【题目】+【小节标题】` | 子块单独看会丢失"在回答什么" | 纯子块：实测召回明显变差 |

### 3.4 关键接口

```java
public interface Loader   { List<RawDoc> load(Path repoRoot); }        // 遍历 .md
public interface Parser   { List<Question> parse(RawDoc raw); }        // 一篇文章可能多道题
public interface Chunker  { List<Chunk> chunk(Question q); }           // 父块 + 子块
public interface Deduper  { List<Question> dedup(List<List<Question>> groups); }
```

注意 `Parser` 返回的是 **List**——一篇面经长文里通常有十几道题。

### 3.5 产出文件

```
data/docs/                     clone 下来的仓库（gitignore）
data/corpus/questions.jsonl    结构化题库（父块）
data/corpus/chunks.jsonl       检索单元（子块，含 parentId）
data/corpus/images.jsonl       图片资产
data/manifest.json             版本、题数、sha256、构建时间
```

### 3.6 四个坑

1. **别用固定字数切答案。** 八股答案的标准结构是「结论 → 原理 → 细节 → 追问」，硬切会把结构剁碎。
2. **别把题目和答案混在一个块里切。** 题目和答案在向量空间里是两回事。
3. **代码块里有 `#`。** Markdown 的 ```` ``` ```` 里写着 `# 注释` 会被误判成标题，解析前先标记代码块区间并跳过。
4. **同一题多来源时**：保留最长最完整的答案，其余来源的标题合并进 `aliases`，而不是各存一份。

### 3.7 图片

JavaGuide 的图片是 CDN 外链（`https://oss.javaguide.cn/…`），少数是 `./images/…` 相对路径。

**处理方式：只记录引用，不下载。**
- 外链：`ImageAsset.rawRef` = URL，`localPath` = null
- 相对路径：`localPath` = 相对该 md 文件解析后的仓库内路径
- `alt` 从 `![alt](url)` 直接取

不下载、不 OCR、不调模型。前端要展示图片时直接加载 URL。

| 指标 | 合格线 |
|---|---|
| 图片引用能解析出 rawRef 或 localPath 的比例 | > 99% |

## 4. 模块二：索引构建

### 4.1 目标

| 指标 | 目标值 |
|---|---|
| 全量构建耗时 | < 60 s（1000 题 / 约 6000 子块） |
| 索引体积 | < 300 MB |
| Recall@10（对照暴力扫描） | > 0.95 |
| 增量更新（改 1 题） | < 1 s |

### 4.2 为什么选 Lucene 而不是 Milvus

| 维度 | Lucene | Milvus |
|---|---|---|
| 部署 | 库，进程内 | 需要 Docker 起三个容器 |
| 混合检索 | BM25 和 HNSW **同一个索引** | 需要额外接一个稀疏索引再融合 |
| 元数据过滤 | 原生 `FILTER` 子句 | 支持，但要建标量索引 |
| 内存开销 | 堆内可控 | 额外 4–6 GB |
| 参数可观察性 | `M` / `efSearch` 直接可调，中间无黑盒 | 隔了一层服务 |

**选择**：先 Lucene。Milvus 留作对照实验——跑一次感受真实向量库的 collection / partition / 多向量字段就够了，跑完停容器。

**假设**：6000 子块规模下，Lucene HNSW 的延迟和召回足够。
**怎么证伪**：与暴力扫描逐条对比 Recall@10。若低于 0.95，调 `efSearch`；仍不达标则放弃 HNSW，直接暴力扫描（6000 条暴力扫描只要几毫秒）。

### 4.3 索引 schema

四类字段并存于**同一个 Index**：

| 字段 | 类型 | 用途 |
|---|---|---|
| `child_vector` | `KnnFloatVectorField(512)` | 子块语义召回 |
| `question_vector` | `KnnFloatVectorField(512)` | 问题级召回 |
| `child_text` | `TextField`（分词后） | BM25 召回 |
| `parent_id` / `qid` | `StringField(stored)` | 回查父块 |
| `category` / `difficulty` | `StringField` | 过滤 |

**为什么分两个向量字段**：子块负责"这段内容讲什么"，问题向量负责"这道题在问什么"。八股的查询更接近后者。

**假设**：问题级召回优于子块召回。
**怎么证伪**：同一套 20 题，分别只开 `child_vector` 和只开 `question_vector`，比 Recall@5。

### 4.4 Embedding 选型

| 模型 | 维度 | 优势 | 劣势 |
|---|---|---|---|
| `bge-small-zh-v1.5` | 512 | 中文好、省内存、快 | 表达力弱于大模型 |
| `bge-base-zh-v1.5` | 768 | 效果更好 | 慢 2–3 倍 |
| `bge-m3` | 1024 | 最强 | 2.2 GB 权重，本地跑不动 |
| API（OpenAI 兼容） | 可变 | 免部署 | 有网络延迟和费用 |

**选择**：起步用 `bge-small-zh-v1.5`，API 调用。

**假设**：512 维对小规模题库够用。
**怎么证伪**：换 base 跑一次，若 Recall@5 提升 < 2 个点，说明不值得换。

### 4.5 增量策略

- 每道题存 `sha256(question + answerMd)`
- 重新加载后与 `manifest.json` 对比，分出新增 / 修改 / 删除
- 只对变化部分重新切块和编码

**注意**：Lucene 的删除是打标记，不是真删。长期运行要定期 `forceMergeDeletes` 压实，否则索引会虚胖、召回会慢慢变差。

### 4.6 关键接口

```java
public interface IndexBuilder {
    void build(List<Chunk> children, List<Question> parents, Embedder embedder);
    void upsert(List<Question> changed);
}

public interface VectorIndex {
    List<Hit> searchVector(float[] qvec, int k, Filter filter);
    List<Hit> searchText(String query, int k, Filter filter);
    Question parent(String qid);
}
```

---

## 5. 模块三：检索优化

### 5.1 目标

| 指标 | 目标值 |
|---|---|
| Recall@5 | ≥ 0.85 |
| nDCG@5 | ≥ 0.75 |
| 检索 P95（不含 LLM） | < 50 ms |
| 对比类问题（A vs B）正确率 | ≥ 0.7 |

### 5.2 为什么需要两路召回

**先把查询分成两类：**

| 类型 | 例子 | 特征 |
|---|---|---|
| 术语型 | "HashMap 扩容"、"MVCC"、"G1 回收器" | 全是专有名词，没有冗余信息 |
| 口语型 | "为啥扩容因子是 0.75"、"这玩意有啥用" | 没有术语，全是口语 |

**这两类的失败模式正好相反。**

**术语型，向量会怎么坏**

查询太短，信息量少，容易被"语义近邻"带偏。问"HashMap 扩容"，可能召回"ConcurrentHashMap 扩容""ArrayList 扩容"——语义都对，但答非所问。

**BM25 为什么在这上面行**

查询里每个词都是低频词，而 BM25 的核心就是 IDF——词越稀有，权重越高。"HashMap"在题库里本来就是稀缺词，BM25 恰好把意图放大了。

**口语型，BM25 会怎么坏**

答案写的是"扩容阈值"，用户问的是"为啥是 0.75"，字面零重合，直接零分。

**向量为什么在这上面行**

语义空间里这两句离得近。

**结论**：不是"混合检索是标配"，而是**用户会同时问这两种，而它们各自踩对方的盲区**。

**但这仍然是假设。** 验证方法见 5.4。

### 5.3 为什么用 RRF 而不是加权求和

两路结果都有了，合并方式有三个选择：

1. 只用一路 → 前面白做
2. 加权求和：`0.7 × 向量分 + 0.3 × BM25 分`
3. RRF：只看排名，`score = Σ 1/(60 + rank)`

**选 RRF 的理由：两路的分根本没法比。**

| | 分数范围 | 稳定性 |
|---|---|---|
| 余弦相似度 | 通常挤在 0.6–0.9 的窄区间 | 依赖 embedding 模型 |
| BM25 | 0 到几十 | **随语料规模浮动**：文档数翻倍，IDF 全变，分数全变 |

要加权就必须先归一化，而归一化方式（min-max？除以最大值？）本身又是一个要调的超参，换个语料就失效。等于用一个不受控的东西去合并两个不该直接相加的数。

**RRF 绕开了这个问题**：它只问"你在这路里排第几"，排名是两路都有、且与量纲无关的信息。

**代价**：丢掉了"有多确定"。第 1 名和第 2 名差距很大时，RRF 体现不出来。

**什么时候该用加权**：两路分数能校准时（同一模型、同一量纲）。本场景不满足。

### 5.4 三行对照实验（必须做）

同一套 20 题，跑三遍：

| 实验 | 配置 | Recall@5 |
|---|---|---|
| A | 只开向量 | ? |
| B | 只开 BM25 | ? |
| C | RRF 合并 | ? |

**然后做一件比看总分更重要的事：把三份错题摊开，按失败原因归类。**

| 现象 | 结论 |
|---|---|
| A、B 各赢一半 | 混合确实必要，保留 RRF |
| 某一路赢 90% | 删掉另一路，省一半复杂度 |
| 两路都差 | 问题不在检索层，回去改切块或 embedding |

### 5.5 什么时候该上重排

**判据：Recall@10 已 ≥ 0.85，但 nDCG@5 < 0.6。**

意思是"正确的题召回了，只是没排到前面"。这才是重排的用武之地。若 Recall@10 本身就低，加十倍重排也救不回来。

### 5.6 查询改写

| 手段 | 适用 | 为什么 |
|---|---|---|
| 术语词典（前缀匹配） | 口语 → 标准问法 | 八股口语高度集中（"咋回事""底层""讲一下"），词典能覆盖大半，零延迟零成本 |
| LLM 改写兜底 | 词典未命中 | 每题多 200ms，只在必要时用 |

**不用 HyDE**：八股答案风格高度统一，模型凭空虚写的"假答案"会把检索带偏。

### 5.7 关键接口

```java
public interface QueryRewriter { Query rewrite(String raw); }
public interface Retriever     { List<Hit> retrieve(Query q, int k); }  // 向量/BM25 各实现一个
public interface Fusion        { List<Hit> fuse(List<List<Hit>> lists, int k); }
public interface Expander      { List<Question> expand(List<Hit> hits); } // 子块 → 整题
```

---

## 6. 模块四：生成集成

### 6.1 目标

| 指标 | 目标值 |
|---|---|
| 引用覆盖率 | 100%（每个要点都有来源编号） |
| 数字越界率 🔶 | < 2% |
| 拒答准确率（题库外的题） | ≥ 90% |
| 结构化输出解析成功率 | ≥ 99% |

### 6.2 输出格式

```json
{
  "answer": "HashMap 的扩容机制是……",
  "key_points": ["阈值 = 容量 × 0.75", "扩容为原来 2 倍", "JDK8 引入红黑树"],
  "citations": [{"marker": "[1]", "qid": "java-hashmap-001", "question": "HashMap 扩容机制"}],
  "followups": ["为什么容量必须是 2 的幂？", "树化阈值为什么是 8？"],
  "refused": false
}
```

`followups` 是八股场景的加分项——面试官一定会追问。

### 6.3 Prompt 的四条硬约束

1. 只能依据给定片段回答，不得使用片段外的知识
2. 每个结论后用 `[n]` 标注来源
3. 片段不足以回答时，明确说"资料中没有相关内容"
4. 输出必须是上面的 JSON，不要额外文字

### 6.4 拒答要双层

| 层 | 手段 |
|---|---|
| 检索层 | Top1 相似度低于阈值 → 直接拒答，不调模型 |
| 生成层 | 提示词约束 + 输出 `refused: true` |

只靠提示词，模型会硬编。

### 6.5 数字校验 🔶

八股答案里数字是幻觉重灾区：8、0.75、16、2 的幂。

**规则**：答案中每个数字，必须在引用片段里出现过；否则告警。

```java
public record CitationCheck(boolean pass, List<String> missingNumbers, List<String> badMarkers) {}
```

这条是对抗幻觉最有效的一招，但不在仓库知识体系内，属于自选增强。

### 6.6 关键接口

```java
public interface Generator   { Answer generate(String question, List<Question> contexts); }
public interface PostChecker { CitationCheck check(Answer a, List<Question> contexts); }
```

---

## 7. 评测（贯穿）

### 7.1 20 题怎么选

| 类型 | 数量 | 目的 |
|---|---|---|
| 术语型单跳 | 6 | 测 BM25 是否有用 |
| 口语化改写 | 5 | 测查询改写是否有用 |
| 对比类（A vs B） | 3 | 测多路召回 |
| 跨分类 | 3 | 测过滤和融合 |
| 题库里没有的题 | 3 | 测拒答 |

### 7.2 指标

| 指标 | 含义 | 优先级 |
|---|---|---|
| Recall@5 | 正确题有没有进前 5 | **最高** |
| nDCG@5 | 排得够不够靠前 | 中 |
| 拒答准确率 | 该拒的有没有拒 | 中 |
| P95 延迟 | 端到端体感 | 低（先别管） |

### 7.3 用 JUnit 做

评测就是回归测试：

```java
@ParameterizedTest
@MethodSource("questions")
void retrievable(Question qn) {
    var hits = pipeline.retrieve(qn.q(), 10);
    boolean found = hits.stream().anyMatch(h -> qn.goldSpans().stream()
        .anyMatch(s -> h.chunk().text().contains(s)));
    assertTrue(found, () -> "未召回: " + qn.id() + " → " + qn.q());
}
```

好处：`mvn test` 一跑，退化立刻红。

### 7.4 记录表

每次实验在 `EXPERIMENTS.md` 记一行：

```
| 日期 | 改动 | 参数 | Recall@5 | nDCG@5 | 结论 |
```

---

## 8. 假设清单（最重要的一节）

**每个选型都在这张表里。被证伪就照右列做。**

| # | 假设 | 怎么证伪 | 被证伪怎么办 |
|---|---|---|---|
| 1 | 问题级召回优于子块召回 | 分别只开两个向量字段，比 Recall@5 | 删掉问题向量，简化索引 |
| 2 | BM25 对术语型查询必要 | 纯向量 vs 纯 BM25 对照 | 若向量全面胜出，删除 BM25 |
| 3 | RRF 优于加权求和 | 两种融合各跑一遍 | 若加权更好，说明你的分数可校准，改加权 |
| 4 | 父块（整题）优于子块返回 | 两种返回方式各跑 10 题人工评 | 若子块够用，省掉父块查询 |
| 5 | 512 维 embedding 够用 | 换 base 模型对比 | 提升 < 2 点则不换 |
| 6 | 显式 aliases 能提升召回 | 有/无 aliases 各跑一遍 | 无效则删字段 |
| 7 | 数字校验值得做 | 统计答案里数字错误的比例 | 若本来就不错，降级为仅告警 |
| 8 | 查询改写有净收益 | 开/关对比 Recall@5 与延迟 | 若延迟代价大于收益，只保留词典 |

---

## 9. 目录结构

```
personal-rag/
├── pom.xml
├── src/main/java/dev/rag/
│   ├── core/         Question / Chunk / ImageAsset / RawDoc / Config
│   ├── prepare/      Loader, MdParser, QaParser, ImageExtractor, Deduper, QaChunker
│   ├── index/        LuceneIndexBuilder, VectorIndex, ParentStore
│   ├── retrieve/     QueryRewriter, DenseRetriever, Bm25Retriever,
│   │                 RrfFusion, Expander
│   ├── generate/     LlmGenerator, PromptBuilder, CitationChecker
│   └── cli/          Main
├── src/test/java/dev/rag/eval/    JUnit 分层评测
├── data/
│   ├── docs/       clone 的仓库（gitignore）
│   ├── samples/    1 个 HTML，只练 jsoup
│   └── corpus/     产出的 jsonl
├── ARCHITECTURE.md  本文档
├── DATA_MODEL.md    数据模型与 Java 类型
├── EVAL.md          评测规范
├── EXPERIMENTS.md   实验记录
└── NOTES.md         学习笔记
```

`.gitignore`：`target/`、`data/docs/`、`logs/`

---

## 10. 落地顺序

| 步 | 做什么 | 交付 | 验收 |
|---|---|---|---|
| 1 | 数据准备 | `questions.jsonl` + `chunks.jsonl` | 800 题，字段完整率 100% |
| 2 | 索引构建 + 仅向量检索 | 第一个 Recall@5 数字 | 基线拿到手 |
| 3 | 加 BM25 + RRF | 三行对照表（5.4） | 知道混合到底有没有用 |
| 4 | 生成 + 引用校验 | 端到端问答 | 引用覆盖率 100% |

**第 2 步的基线数字是整个项目的地基。** 没有它，后面每一步都在摸黑。

---

## 附录 A：不在本文知识体系内的东西（先别看）

| 项 | 为什么先不做 |
|---|---|
| 四层缓存（embedding / 结果 / 答案 / 索引常驻） | 是工程优化，不是 RAG 知识。主链路跑通后再看 |
| 索引双缓冲切换 | 单机学习项目，重启即可 |
| Web 抓取（懒加载 / 防盗链 / 反爬） | 语料走 clone，用不上 |
| 多模态 / Text2SQL / 知识图谱 / Agentic RAG | 仓库第 3、4、7 章有，但八股问答用不上 |
| 重排模型 | 等 Recall@10 ≥ 0.85 且 nDCG@5 < 0.6 时再上 |

---

## 附录 B：术语最小集

| 词 | 一句话 |
|---|---|
| 切块 | 把长文档切成一段一段，因为模型一次吃不下整本 |
| embedding | 把一段文字变成一串数字（向量），意思越近数字越像 |
| 向量检索 | 给一个问题，找出数字最像的那几段文字 |
| BM25 | 老式搜索，按关键词重合度打分，专有名词靠它 |
| RRF | 把两路检索的排名合并成一个排名 |
| 重排 | 对前 20 条再精挑一遍，挑出前 5 条 |
