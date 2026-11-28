# 数据模型补充说明

> **配套文档**：`ARCHITECTURE.md` §3.2 / §3.3（架构文档，与本文放同一目录）
> **作用**：把数据准备阶段用到的 Java 类型定死，避免中途改字段导致已入库的 JSONL 全部重跑。
> **版本**：v0.1

---

## 0. 为什么单独一份

`ARCHITECTURE.md` 只写了 `Question` 一个类型，但数据准备阶段实际产出 4 个 record + 2 个 enum。它们的字段、可空性、读写方必须一次定清楚，否则：

- 加载阶段和切块阶段对字段理解不一致 → 数据对不上
- 中途改类型 → 已生成的 `chunks.jsonl` / `images.jsonl` 全部作废、重跑

**规则：字段只加不删，类型不改。** 真要改，连数据一起重跑，并在 `EXPERIMENTS.md` 记一行。

---

## 1. 类型全景

| 类型 | 种类 | 产出者 | 消费方 |
|---|---|---|---|
| `RawDoc` | record | Loader | MdParser、QaParser |
| `ImageAsset` | record | ImageExtractor（`qid` 由 QaParser 回填） | QaChunker、PromptBuilder |
| `Chunk` | record | QaChunker | IndexBuilder、Retriever、PromptBuilder |
| `Question` | record | QaParser | QaChunker、生成阶段 |
| `ChunkType` | enum | — | 索引、检索、组装 |
| `CaptionSource` | enum | — | 质量统计（判断要不要上 OCR） |

包路径统一为 `dev.rag.core`。

---

## 2. `RawDoc`

加载阶段的产物。只装"从文件里读到了什么"，不做任何加工。

```java
package dev.rag.core;

import java.util.Objects;

public record RawDoc(
        String docId,       // sha1(sourcePath) 前 8 位
        String sourcePath,  // 仓库内相对路径，如 java/collection/hashmap.md
        String rawText,     // 原始文本（Markdown 为主，HTML 作为补充时用 format 区分）
        String title,       // 文件名或首个 # 标题
        String loadedAt,    // ISO-8601 字符串，如 2026-11-17T15:20:00+08:00
        String format       // "md" / "html"
) {
    public RawDoc {
        Objects.requireNonNull(docId, "docId");
        Objects.requireNonNull(sourcePath, "sourcePath");
        rawText = rawText == null ? "" : rawText;
        title = title == null ? "" : title;
        loadedAt = loadedAt == null ? "" : loadedAt;
        format = format == null ? "md" : format;
    }

    /** 读到内容才算加载成功。 */
    public boolean ok() {
        return !rawText.isBlank();
    }
}
```

**设计约定**

| 约定 | 理由 |
|---|---|
| `rawText` 而不是 `html` | 主语料是 Markdown，HTML 只是少量补充；用 `format` 区分，一个字段两种来源 |
| 去掉 `httpStatus` | 读本地文件没有 HTTP 状态；读不到就跳过这个文件并记一条日志 |
| `sourcePath` 而不是 URL | 语料来自 clone 的仓库，路径即出处，引用回溯比 URL 更稳定 |
| 时间用 `String` 而非 `Instant` | ISO-8601 可直接字典序排序；省掉 `jackson-datatype-jsr310` 依赖 |

---

## 3. `ImageAsset` + `CaptionSource`

一张图。从 Markdown 里提取时还不知道属于哪道题，先挂 `docId`，解析出题后再回填 `qid`。

```java
package dev.rag.core;

import java.util.Objects;

public record ImageAsset(
        String iid,                  // "img:" + sha1(字节)[:8]，天然去重
        String docId,                // 来自哪个文档
        String qid,                  // 属于哪道题；解析前为 null
        String localPath,            // 仓库内相对路径，如 images/jvm.png；文件不存在为 null
        String rawRef,               // Markdown 里的原始写法，如 images/jvm.png
        String contentType,          // image/png / image/jpeg / image/svg+xml
        long byteSize,               // 字节数，0 表示未下载成功
        String alt,                  // <img alt>，可 null
        String caption,              // 图注，可 null
        CaptionSource captionSource, // 图注来源
        String anchorSection,        // 图片之前最近的 h2/h3 文本，可 null
        int order                    // 同页面内出现顺序，从 0 开始
) {
    public ImageAsset {
        Objects.requireNonNull(iid, "iid");
        Objects.requireNonNull(docId, "docId");
        captionSource = captionSource == null ? CaptionSource.NONE : captionSource;
    }

    public boolean downloaded() {
        return localPath != null && byteSize > 0;
    }

    /** 供检索用的文本表示；缺什么少拼什么，不要填空串占位。 */
    public String searchableText() {
        StringBuilder sb = new StringBuilder("【图片】");
        if (caption != null && !caption.isBlank()) sb.append(caption);
        if (alt != null && !alt.isBlank()) sb.append(" ").append(alt);
        return sb.toString().trim();
    }
}
```

```java
package dev.rag.core;

/** 图注来源。用来统计"有 alt 或图注的比例"这个判定阈值。 */
public enum CaptionSource {
    ALT,          // <img alt>
    FIGCAPTION,   // <figcaption>
    NEARBY_TEXT,  // 图片后紧邻 <p> 里以"图"开头的句子
    NONE          // 都没有
}
```

**为什么必须有 `captionSource`**

后面的判定线是“有 alt 或图注的图占比 > 60%，才值得靠文本检索图片”。没有这个枚举你只能统计“有 caption 的”，分不清是 `alt` 还是兜底猜出来的 `NEARBY_TEXT`，阈值会失真。

**为什么 `qid` 可空**

图片提取和题目解析是两遍。提取时题目还没解析出来，不可能知道 `qid`。分成两遍，每遍都能单独验收。

---

## 4. `Chunk` + `ChunkType`

检索的最小单位。父块、子块、图片块共用一个类型，用 `type` 区分。

```java
package dev.rag.core;

import java.util.List;
import java.util.Objects;

public record Chunk(
        String chunkId,        // 父块 qid+"#parent"；子块 qid+"#c"+ordinal；图片 img:xxx+"#i"
        String parentId,       // 子块指向父块 chunkId；父块为 null
        String qid,            // 所属题目
        String docId,          // 来源文档
        ChunkType type,        // PARENT / CHILD / IMAGE
        String text,           // 子块已含"【题目】…【小节】…"前缀
        String section,        // 小节标题；父块为 null
        int start,             // 在父块 answerMd 中的字符起点；父块为 0
        int end,               // 字符终点（不含）
        int ordinal,           // 同题内顺序，从 0 开始
        List<String> imageIds, // 该块挂载的图片 iid
        String sourcePath,     // 来源文件路径，引用回溯用
        int charCount          // text.length()，算上下文预算用
) {
    public Chunk {
        Objects.requireNonNull(chunkId, "chunkId");
        Objects.requireNonNull(qid, "qid");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(text, "text");
        imageIds = imageIds == null ? List.of() : List.copyOf(imageIds); // 防御性拷贝
        if (start < 0 || end < start) {
            throw new IllegalArgumentException("非法偏移: start=" + start + " end=" + end);
        }
    }

    public boolean isParent() {
        return type == ChunkType.PARENT;
    }

    /** 父块工厂：ID 规则集中在这里，外面不要手拼字符串。 */
    public static Chunk parent(String qid, String docId, String text,
                               List<String> imageIds, String sourcePath) {
        return new Chunk(qid + "#parent", null, qid, docId, ChunkType.PARENT,
                text, null, 0, text.length(), 0, imageIds, sourcePath, text.length());
    }

    /** 子块工厂。 */
    public static Chunk child(String qid, String docId, String text, String section,
                              int start, int end, int ordinal,
                              List<String> imageIds, String sourcePath) {
        return new Chunk(qid + "#c" + ordinal, qid + "#parent", qid, docId, ChunkType.CHILD,
                text, section, start, end, ordinal, imageIds, sourcePath, text.length());
    }
}
```

```java
package dev.rag.core;

public enum ChunkType {
    PARENT,  // 整道题，生成阶段返回完整答案用
    CHILD,   // 答案为 ## 小节切出的碎片，检索用
    IMAGE    // 图片的描述文本（L1/L2 之后才有）
}
```

**三个要点**

| 要点 | 说明 |
|---|---|
| `start/end` 基于什么 | 基于**父块的 `answerMd`**，不是原始 HTML。清洗后的正文偏移，才能和 `answerMd.substring()` 对上 |
| 为什么用工厂方法 | `chunkId` 的拼法一旦在某处写错，索引就会产生孤儿块。集中到工厂里只有一处 |
| 为什么 `charCount` 要存 | 组装 prompt 时要控预算，避免每次遍历都 `text.length()` |

---

## 5. `Question`（沿用，只改一处）

字段定义见 `ARCHITECTURE.md` §3.2，此处不重复。唯一调整：

```java
// 原：String updatedAt  →  保持 String，理由同 RawDoc.fetchedAt
```

---

## 6. 字段读写方

| 类型 | 字段 | 谁写 | 谁读 |
|---|---|---|---|
| `RawDoc` | 全部 | Loader | MdParser、QaParser |
| `ImageAsset` | `iid` … `order` | ImageExtractor | — |
| | `qid` | **QaParser（回填）** | QaChunker |
| `Chunk` | 全部 | QaChunker | IndexBuilder、Retriever、PromptBuilder |
| | `imageIds` | QaChunker | PromptBuilder（插图） |

**只有一个字段会被二次写入：`ImageAsset.qid`。** 看到这一点就该明白：图片提取和题目解析必须是两个独立步骤，不要想在一次遍历里都做完。

---

## 7. JSONL 示例

**`data/corpus/raw.jsonl`**

```jsonl
{"docId":"a1b2c3d4","sourcePath":"java/jvm/memory.md","rawText":"# JVM 内存结构\n\n## 运行时数据区\n…","title":"JVM 内存结构","loadedAt":"2026-11-17T15:20:00+08:00","format":"md"}
```

**`data/corpus/images.jsonl`**

```jsonl
{"iid":"img:9f3a1c2e","docId":"a1b2c3d4","qid":"jvm_7f2a91bc","localPath":"java/jvm/images/memory-layout.png","rawRef":"images/memory-layout.png","contentType":"image/png","byteSize":48312,"alt":"JVM 内存结构图","caption":null,"captionSource":"ALT","anchorSection":"运行时数据区","order":0}
```

**`data/corpus/chunks.jsonl`**

```jsonl
{"chunkId":"jvm_7f2a91bc#parent","parentId":null,"qid":"jvm_7f2a91bc","docId":"a1b2c3d4","type":"PARENT","text":"<整道题的 answerMd>","section":null,"start":0,"end":2310,"ordinal":0,"imageIds":["img:9f3a1c2e"],"sourcePath":"java/jvm/memory.md","charCount":2310}
{"chunkId":"jvm_7f2a91bc#c1","parentId":"jvm_7f2a91bc#parent","qid":"jvm_7f2a91bc","docId":"a1b2c3d4","type":"CHILD","text":"【题目】JVM 内存结构是怎样的？\n【小节】运行时数据区\n堆分为新生代和老年代……","section":"运行时数据区","start":120,"end":540,"ordinal":1,"imageIds":["img:9f3a1c2e"],"sourcePath":"java/jvm/memory.md","charCount":420}
```

**`data/corpus/questions.jsonl`**

```jsonl
{"qid":"jvm_7f2a91bc","question":"JVM 内存结构是怎样的？","aliases":["JVM 内存怎么划分","JVM 运行时数据区有哪些"],"category":"JVM","tags":["内存模型","运行时数据区"],"difficulty":"中级","answerMd":"…","keyPoints":[],"sourcePath":"java/jvm/memory.md","updatedAt":"2026-11-17"}
```

---

## 8. 五条一致性约束

类型系统管不了这些，必须由 `CorpusCheck` 校验：

| # | 约束 | 违反后果 |
|---|---|---|
| 1 | `chunkId` 全局唯一 | 索引覆盖、召回丢块 |
| 2 | 子块 `parentId` 必须指向存在的父块 | 命中后取不到完整答案 |
| 3 | 子块 `qid` == 父块 `qid` | 引用错题，答非所问 |
| 4 | `imageIds` 里每个 `iid` 存在于 `images.jsonl` | 答案里图片路径为空 |
| 5 | 父块 `imageIds` == 所有子块 `imageIds` 的并集 | 答案里找不到图 |

第 5 条最容易被违反——切子块时漏挂图片，父块却有记录。生成阶段按父块插图，就会指向不存在的图。

---

## 9. P1 提示词修正

原 P1 写“4 个 record”，现在明确改为：

```
【任务】core 包下建 6 个类型：
  RawDoc、ImageAsset、Chunk、Question（record）
  ChunkType、CaptionSource（enum）
字段严格按 DATA_MODEL.md 第 2–5 节的定义，包含：
  - 紧凑构造器里的 Objects.requireNonNull 校验
  - List 字段的 List.copyOf 防御性拷贝
  - Chunk 的 parent() / child() 静态工厂
  - RawDoc.ok()、ImageAsset.downloaded()/searchableText()、Chunk.isParent()
【边界】不要加任何业务逻辑，不要提前写解析、切块、提取代码。
【验收】mvn -q compile 通过；javap 能看到 6 个类型。
```

---

## 10. 三条贯穿约定

| 约定 | 说明 |
|---|---|
| **可空就用 `null`，不用空字符串** | `""` 和“没有”是两回事。统计“有图注的比例”时，空串会污染结果 |
| **集合字段一律 `List.copyOf`** | record 本身不可变，但传进来的 `ArrayList` 可变。不拷贝等于留了个后门 |
| **时间一律用 ISO-8601 `String`** | 可读、可字典序排序、无额外依赖。真要算时间差再转 `Instant` |
