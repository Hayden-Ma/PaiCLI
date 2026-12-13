package com.paicli.memory;

import com.paicli.rag.EmbeddingClient;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/**
 * 语义记忆索引的工厂与开关。
 *
 * <p>{@code PAICLI_MEMORY_STORE} 取值：</p>
 * <ul>
 *   <li>{@code auto}（默认）：跟随 {@code RAG_STORE=es}，配了 ES 就启用语义召回；</li>
 *   <li>{@code es}：强制启用；</li>
 *   <li>{@code local} / {@code off}：强制关闭，只走本地关键词召回。</li>
 * </ul>
 *
 * <p>关闭或未配置 ES 时 {@link #create()} 返回 null，调用方按纯本地模式运行。</p>
 */
public final class MemoryIndexes {

    /** 语义记忆索引开关的系统属性名（评测/无头任务会强制设为 local）。 */
    public static final String STORE_PROPERTY = "PAICLI_MEMORY_STORE";
    static final String RAG_STORE_PROPERTY = "RAG_STORE";
    static final String EMBEDDING_DIMS_PROPERTY = "ES_EMBEDDING_DIMS";
    private static final int DEFAULT_DIMS = 1024;

    private MemoryIndexes() {
    }

    /**
     * 按环境变量 / 系统属性创建语义索引；不需要语义召回时返回 null（不产生任何网络依赖）。
     */
    public static MemorySemanticIndex create() {
        if (!semanticEnabled(env(STORE_PROPERTY, "auto"), env(RAG_STORE_PROPERTY, "sqlite"))) {
            return null;
        }
        int dims;
        try {
            dims = Integer.parseInt(env(EMBEDDING_DIMS_PROPERTY, Integer.toString(DEFAULT_DIMS)).trim());
        } catch (NumberFormatException e) {
            dims = DEFAULT_DIMS;
        }
        return new EsMemoryIndex(
                env("ES_URL", "http://localhost:9200"),
                env("ES_USERNAME", null),
                env("ES_PASSWORD", null),
                env("ES_API_KEY", null),
                dims,
                origin());
    }

    /** 默认 Embedding 客户端（和代码索引共用同一套 EMBEDDING_* 配置）。 */
    public static MemoryEmbedder defaultEmbedder() {
        return MemoryEmbedder.from(new EmbeddingClient());
    }

    static boolean semanticEnabled(String memoryStore, String ragStore) {
        String mode = memoryStore == null ? "auto" : memoryStore.trim().toLowerCase();
        if ("es".equals(mode) || "elasticsearch".equals(mode)) {
            return true;
        }
        if ("local".equals(mode) || "off".equals(mode) || "none".equals(mode) || "false".equals(mode)) {
            return false;
        }
        String rag = ragStore == null ? "sqlite" : ragStore.trim().toLowerCase();
        return "es".equals(rag) || "elasticsearch".equals(rag);
    }

    /**
     * 本机标识：多台机器共用一个 ES 时，同步只动自己写进去的文档。
     * 用 {用户目录 + 主机名} 拼一个稳定哈希。
     */
    static String origin() {
        String host = env("COMPUTERNAME", null);
        if (host == null || host.isBlank()) {
            host = env("HOSTNAME", null);
        }
        if (host == null || host.isBlank()) {
            host = System.getProperty("user.name", "");
        }
        String raw = System.getProperty("user.home", "") + "|" + host;
        return md5Hex(raw);
    }

    private static String md5Hex(String input) {
        try {
            MessageDigest digest = MessageDigest.getInstance("MD5");
            byte[] hashed = digest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hashed.length * 2);
            for (byte b : hashed) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("JVM 缺少 MD5 实现", e);
        }
    }

    private static String env(String key, String defaultValue) {
        String value = System.getenv(key);
        if (value == null || value.isEmpty()) {
            value = System.getProperty(key);
        }
        if (value == null || value.isEmpty()) {
            return defaultValue;
        }
        return value;
    }
}
