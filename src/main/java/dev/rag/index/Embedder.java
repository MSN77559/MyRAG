package dev.rag.index;

import java.util.List;

public interface Embedder {
    float[] embed(String text);

    List<float[]> embedBatch(List<String> texts);
}
