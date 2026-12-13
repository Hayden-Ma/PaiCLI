package com.paicli.memory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

/**
 * 长期记忆的语义索引后端。
 *
 * <p>索引只用来给条目排序，正文和核实状态仍然从本地 JSON 读取；命中的条目按
 * {@code entryId} 映射回 {@link MemoryEntry}。ES 不可用时返回空结果，由
 * {@link MemoryRetriever} 回退到本地关键词召回。</p>
 */
public interface MemorySemanticIndex extends AutoCloseable {

    /** 一条召回结果；similarity 的具体量纲由实现决定，调用方会按本次查询归一化。 */
    record Hit(String entryId, String project, String scope, double similarity) {
    }

    /** 索引里一条已存文档的摘要，用于和本地记忆做差量对齐。 */
    record Doc(String entryId, String project, String scope,
               String contentHash, String embeddingModel) {

        public String key() {
            return docKey(project, scope, entryId);
        }
    }

    /** 待写入的文档：摘要 + 向量。 */
    record Upsert(Doc doc, float[] embedding) {
    }

    List<Hit> search(float[] queryEmbedding, String projectKey, int topK) throws IOException;

    /** 当前索引里全部文档摘要（按来源过滤，只含本机写入的条目）。 */
    List<Doc> snapshot() throws IOException;

    void upsert(List<Upsert> upserts) throws IOException;

    void delete(List<String> docKeys) throws IOException;

    @Override
    void close();

    /**
     * 文档主键：记忆条目 id 只是 8 位随机十六进制，不同项目可能撞车，
     * 必须把作用域和项目拼进来；同一份本地记忆文件内部 id 仍然唯一。
     */
    static String docKey(String project, String scope, String entryId) {
        String raw = (project == null ? "" : project) + "|"
                + (scope == null ? "" : scope) + "|" + (entryId == null ? "" : entryId);
        return UUID.nameUUIDFromBytes(raw.getBytes(StandardCharsets.UTF_8)).toString();
    }
}
