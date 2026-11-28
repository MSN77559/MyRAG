package dev.rag.core;

// 区分图注来源，避免将邻近文本推测出的描述与原生图注混为一谈。
public enum CaptionSource {
    ALT,
    FIGCAPTION,
    NEARBY_TEXT,
    NONE
}
