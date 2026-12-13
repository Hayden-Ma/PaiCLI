package com.paicli.memory;

import com.paicli.rag.EmbeddingClient;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 记忆文本向量化入口。
 *
 * <p>包一层接口是为了让单测注入桩：语义召回涉及的 Embedding 服务是外部依赖，
 * 单测不能真的去调 Ollama / 远程 API。</p>
 */
public interface MemoryEmbedder {

    float[] embed(String text) throws IOException;

    /** 批量向量化，默认逐条；真实实现用 {@link EmbeddingClient#embedAll} 走批量接口。 */
    default List<float[]> embedAll(List<String> texts) throws IOException {
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (String text : texts) {
            vectors.add(embed(text));
        }
        return vectors;
    }

    /** Embedding 模型标识，写进索引文档，换模型后据此全量重嵌。 */
    String model();

    static MemoryEmbedder from(EmbeddingClient client) {
        return new MemoryEmbedder() {
            @Override
            public float[] embed(String text) throws IOException {
                return client.embed(text);
            }

            @Override
            public List<float[]> embedAll(List<String> texts) throws IOException {
                return client.embedAll(texts);
            }

            @Override
            public String model() {
                return client.getProvider() + ":" + client.getModel();
            }
        };
    }
}
