package com.paicli.memory;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * 长期记忆 ↔ 语义索引的差量同步。
 *
 * <p>不在六个写入入口各挂一次“推送”，而是任何变更都只做一次防抖调度，然后
 * 拿本地全量记忆和索引里的文档摘要做差量对齐：缺的补、内容变了重嵌、模型换了全量重嵌、
 * 本地已删除的删掉。启动时的首次重建、另一个进程改了 JSON、换 Embedding 模型，
 * 走的是同一条路径。</p>
 *
 * <p>全程 best-effort：失败只记日志，不阻塞写入、不影响召回（召回会回退本地关键词）。</p>
 */
public class MemoryIndexSync implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MemoryIndexSync.class);
    static final long DEBOUNCE_MS = 500;
    private static final ScheduledExecutorService SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "paicli-memory-index-sync");
                thread.setDaemon(true);
                return thread;
            });

    /** 一次同步的结果：重嵌并写入多少条、删除多少条、本地共多少条。 */
    public record SyncResult(int indexed, int deleted, int total) {
        public String describe() {
            return "语义记忆索引已同步: 写入 " + indexed + " 条，删除 " + deleted + " 条，本地共 " + total + " 条";
        }
    }

    private final LongTermMemory memory;
    private final MemorySemanticIndex index;
    private final MemoryEmbedder embedder;
    private final AtomicBoolean failureLogged = new AtomicBoolean(false);
    private final Object scheduleLock = new Object();
    private ScheduledFuture<?> pending;
    private volatile boolean closed;

    public MemoryIndexSync(LongTermMemory memory, MemorySemanticIndex index, MemoryEmbedder embedder) {
        this.memory = memory;
        this.index = index;
        this.embedder = embedder;
    }

    /**
     * 防抖调度一次同步；多次连续写入只跑一次。
     *
     * <p>这里用独立的 {@code scheduleLock}，不能和 {@link #syncNow()} 共用同一把锁：
     * 写入线程持有 {@link LongTermMemory} 的监视器时才会调到这里，而后台同步在
     * {@code syncNow()} 里会反过来去拿那个监视器，共用一把锁会互相等成死锁。</p>
     */
    public void schedule() {
        synchronized (scheduleLock) {
            if (closed) {
                return;
            }
            if (pending != null && !pending.isDone()) {
                return;
            }
            pending = SCHEDULER.schedule(this::runOnce, DEBOUNCE_MS, TimeUnit.MILLISECONDS);
        }
    }

    private void runOnce() {
        try {
            syncNow();
        } catch (IOException e) {
            if (failureLogged.compareAndSet(false, true)) {
                log.warn("语义记忆索引同步失败，继续使用本地关键词召回: {}", e.getMessage());
            } else {
                log.debug("语义记忆索引同步再次失败: {}", e.getMessage());
            }
        }
    }

    /** 立即对齐一次；{@code /memory reindex} 用它拿同步结果。 */
    public synchronized SyncResult syncNow() throws IOException {
        Map<String, MemorySemanticIndex.Doc> remote = index.snapshot().stream()
                .collect(Collectors.toMap(MemorySemanticIndex.Doc::key, doc -> doc, (a, b) -> b));
        List<MemoryEntry> local = memory.getAll();

        // 索引里记录的 Embedding 模型和当前配置不一致：全部重嵌，否则新旧向量不可比。
        boolean modelChanged = remote.values().stream()
                .anyMatch(doc -> !embedder.model().equals(doc.embeddingModel()));

        Map<String, MemorySemanticIndex.Doc> localDocs = new LinkedHashMap<>();
        List<MemoryEntry> toEmbed = new ArrayList<>();
        for (MemoryEntry entry : local) {
            String content = entry.getContent();
            if (content == null || content.isBlank()) {
                continue;
            }
            MemorySemanticIndex.Doc doc = new MemorySemanticIndex.Doc(
                    entry.getId(),
                    projectOf(entry),
                    LongTermMemory.scopeOf(entry),
                    sha256Hex(content),
                    embedder.model());
            localDocs.put(doc.key(), doc);
            MemorySemanticIndex.Doc existing = remote.get(doc.key());
            if (existing == null || modelChanged || !doc.contentHash().equals(existing.contentHash())) {
                toEmbed.add(entry);
            }
        }

        List<String> toDelete = remote.keySet().stream()
                .filter(key -> !localDocs.containsKey(key))
                .collect(Collectors.toList());

        List<MemorySemanticIndex.Upsert> upserts = new ArrayList<>(toEmbed.size());
        if (!toEmbed.isEmpty()) {
            List<String> texts = toEmbed.stream().map(MemoryEntry::getContent).collect(Collectors.toList());
            List<float[]> vectors = embedder.embedAll(texts);
            if (vectors.size() != toEmbed.size()) {
                throw new IOException("Embedding 返回 " + vectors.size() + " 条向量，需要 " + toEmbed.size() + " 条");
            }
            for (int i = 0; i < toEmbed.size(); i++) {
                String key = MemorySemanticIndex.docKey(
                        projectOf(toEmbed.get(i)),
                        LongTermMemory.scopeOf(toEmbed.get(i)),
                        toEmbed.get(i).getId());
                upserts.add(new MemorySemanticIndex.Upsert(localDocs.get(key), vectors.get(i)));
            }
        }

        index.upsert(upserts);
        index.delete(toDelete);
        failureLogged.set(false);
        log.debug("语义记忆索引同步完成: 写入 {} 条，删除 {} 条", upserts.size(), toDelete.size());
        return new SyncResult(upserts.size(), toDelete.size(), localDocs.size());
    }

    private static String projectOf(MemoryEntry entry) {
        String project = entry.getMetadata().get("project");
        return project == null ? "" : project;
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hashed = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hashed.length * 2);
            for (byte b : hashed) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("JVM 缺少 SHA-256 实现", e);
        }
    }

    @Override
    public void close() {
        synchronized (scheduleLock) {
            closed = true;
            if (pending != null) {
                pending.cancel(false);
                pending = null;
            }
        }
    }
}
