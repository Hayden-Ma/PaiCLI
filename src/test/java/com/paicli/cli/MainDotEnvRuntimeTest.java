package com.paicli.cli;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 启动时把 .env 里的运行时配置补进系统属性；单测直接调用不经过 main，不影响其他测试。
 */
class MainDotEnvRuntimeTest {

    private static final String[] KEYS = {
            "PAICLI_MEMORY_STORE", "RAG_STORE", "ES_URL", "ES_EMBEDDING_DIMS",
            "EMBEDDING_PROVIDER", "EMBEDDING_MODEL", "EMBEDDING_BASE_URL"
    };

    private final Map<String, String> previous = new LinkedHashMap<>();

    @AfterEach
    void restore() {
        for (String key : KEYS) {
            String old = previous.get(key);
            if (old == null) {
                System.clearProperty(key);
            } else {
                System.setProperty(key, old);
            }
        }
        previous.clear();
    }

    @Test
    void appliesRuntimeKeysFromDotEnv(@TempDir Path tempDir) throws Exception {
        remember();
        Path env = tempDir.resolve(".env");
        Files.writeString(env, "PAICLI_MEMORY_STORE=es\n"
                + "ES_EMBEDDING_DIMS=768\n"
                + "EMBEDDING_MODEL=bge-m3:test\n"
                + "DEEPSEEK_API_KEY=should-not-be-exported\n");

        Main.applyDotEnvRuntimeConfig(env.toFile());

        assertEquals("es", System.getProperty("PAICLI_MEMORY_STORE"));
        assertEquals("768", System.getProperty("ES_EMBEDDING_DIMS"));
        assertEquals("bge-m3:test", System.getProperty("EMBEDDING_MODEL"));
        assertNull(System.getProperty("DEEPSEEK_API_KEY"), "只补运行时检索/向量配置，不导出 API Key");
    }

    @Test
    void existingPropertyWinsOverDotEnv(@TempDir Path tempDir) throws Exception {
        remember();
        System.setProperty("PAICLI_MEMORY_STORE", "local");
        Path env = tempDir.resolve(".env");
        Files.writeString(env, "PAICLI_MEMORY_STORE=es\n");

        Main.applyDotEnvRuntimeConfig(env.toFile());

        assertEquals("local", System.getProperty("PAICLI_MEMORY_STORE"));
    }

    @Test
    void fallsBackToHomeEnvFile(@TempDir Path tempDir) throws Exception {
        remember();
        Path projectEnv = tempDir.resolve(".env");
        Files.writeString(projectEnv, "# 没有运行时配置\n");
        Path homeEnv = tempDir.resolve("home.env");
        Files.writeString(homeEnv, "ES_URL=http://localhost:9200\n");

        Main.applyDotEnvRuntimeConfig(projectEnv.toFile(), homeEnv.toFile());

        assertEquals("http://localhost:9200", System.getProperty("ES_URL"));
    }

    @Test
    void appliedDotEnvDrivesEmbeddingAndMemoryStore(@TempDir Path tempDir) throws Exception {
        remember();
        Path env = tempDir.resolve(".env");
        Files.writeString(env, "EMBEDDING_MODEL=bge-m3:from-env\nPAICLI_MEMORY_STORE=es\nES_EMBEDDING_DIMS=1024\n");

        Main.applyDotEnvRuntimeConfig(env.toFile());

        assertEquals("bge-m3:from-env", new com.paicli.rag.EmbeddingClient().getModel());
        try (com.paicli.memory.MemorySemanticIndex index = com.paicli.memory.MemoryIndexes.create()) {
            assertTrue(index instanceof com.paicli.memory.EsMemoryIndex,
                    ".env 里的 PAICLI_MEMORY_STORE=es 应启用语义记忆索引");
        }
    }

    private void remember() {
        for (String key : KEYS) {
            previous.put(key, System.getProperty(key));
        }
    }
}
