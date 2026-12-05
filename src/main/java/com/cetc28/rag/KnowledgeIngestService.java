package com.cetc28.rag;

import com.cetc28.service.DocumentTextExtractor;
import com.cetc28.service.EmbeddingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import jakarta.annotation.PreDestroy;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 知识库异步入库队列。
 *
 * <p>上传接口只做「校验 + 落状态 + 入队」，解析、切块、向量化在单线程 worker 里串行执行：
 * <ul>
 *   <li>上传 HTTP 立即返回，不会因为 embedding 慢而占住请求线程；</li>
 *   <li>同一时刻只有 1 个文件在向量化，配合 {@link EmbeddingService} 的并发闸门，
 *       对低算力内网 embedding 最友好；</li>
 *   <li>进度与失败原因写进文件元数据（{@code FileMeta.status/progress/error}），前端轮询展示；</li>
 *   <li>失败可用原文重试（{@link #retry(String)}），无需重新上传。</li>
 * </ul>
 */
@Service
public class KnowledgeIngestService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeIngestService.class);

    /** 队列快照：供管理接口展示。 */
    public record Snapshot(boolean active, int queued, int capacity, int inFlight) {
    }

    public record SubmitResult(boolean accepted, String filename, String message) {
    }

    private final KnowledgeBaseService baseService;
    private final KnowledgeStorage storage;
    private final DocumentTextExtractor extractor;
    private final EmbeddingService embeddingService;
    private final RagProperties props;
    private final ThreadPoolExecutor executor;
    private final Set<String> inFlight = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean active = new AtomicBoolean(false);
    private final int capacity;

    public KnowledgeIngestService(KnowledgeBaseService baseService,
                                  KnowledgeStorage storage,
                                  DocumentTextExtractor extractor,
                                  EmbeddingService embeddingService,
                                  RagProperties props) {
        this.baseService = baseService;
        this.storage = storage;
        this.extractor = extractor;
        this.embeddingService = embeddingService;
        this.props = props;
        this.capacity = Math.max(1, props.getIngest().getQueueCapacity());
        ThreadFactory factory = runnable -> {
            Thread thread = new Thread(runnable, "knowledge-ingest");
            thread.setDaemon(true);
            return thread;
        };
        this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(capacity), factory, new ThreadPoolExecutor.AbortPolicy());
    }

    /** 是否启用异步入库（关闭时控制器退回同步上传）。 */
    public boolean enabled() {
        return props.getIngest().isAsync();
    }

    public Snapshot snapshot() {
        return new Snapshot(active.get(), executor.getQueue().size(), capacity, inFlight.size());
    }

    /**
     * 提交上传文件：同步完成"轻校验"（格式/空文件/embedding 可用），再入队异步处理。
     */
    public SubmitResult submit(MultipartFile file, String filenameOverride, String domain) {
        if (file == null || file.isEmpty()) return new SubmitResult(false, null, "文件为空");
        String filename = filenameOverride != null && !filenameOverride.isBlank()
                ? filenameOverride : file.getOriginalFilename();
        if (filename == null || filename.isBlank()) return new SubmitResult(false, null, "文件名为空");
        String ext = DocumentTextExtractor.extensionOf(filename);
        if (!extractor.supports(ext)) return new SubmitResult(false, filename, extractor.unsupportedMessage());
        if (!embeddingService.isEnabled()) {
            return new SubmitResult(false, filename,
                    "embedding 未启用，无法写入 Milvus 向量库（检查 agentscope.embedding 配置）");
        }
        if (!inFlight.add(filename)) {
            return new SubmitResult(false, filename, "该文件正在处理中，请等待完成");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (Exception e) {
            inFlight.remove(filename);
            return new SubmitResult(false, filename, "读取上传文件失败：" + e.getMessage());
        }
        String domainKey = KnowledgeBaseService.normalizeDomain(domain);
        baseService.markProcessing(filename, bytes.length, domainKey);
        try {
            executor.execute(() -> run(filename, domainKey, new InMemoryMultipartFile(filename, bytes)));
        } catch (RejectedExecutionException e) {
            inFlight.remove(filename);
            baseService.markFailed(filename, "入库队列已满（" + capacity + "），请稍后重试");
            return new SubmitResult(false, filename, "入库队列已满，请稍后重试");
        }
        return new SubmitResult(true, filename, "已进入处理队列");
    }

    /**
     * 用已保存的原文重新入库（失败重试 / 换切片参数后重跑）。
     */
    public SubmitResult retry(String filename) {
        if (filename == null || filename.isBlank()) return new SubmitResult(false, null, "文件名为空");
        if (!inFlight.add(filename)) return new SubmitResult(false, filename, "该文件正在处理中，请等待完成");
        String docId = KnowledgeBaseService.docIdOf(filename);
        String ext = DocumentTextExtractor.extensionOf(filename);
        byte[] bytes = storage.load(docId, ext).orElse(null);
        if (bytes == null || bytes.length == 0) {
            bytes = storage.load(docId, ".bin").orElse(null);
        }
        if (bytes == null || bytes.length == 0) {
            inFlight.remove(filename);
            baseService.markFailed(filename, "未保留原文，无法重试；请重新上传该文件");
            return new SubmitResult(false, filename, "未保留原文，无法重试；请重新上传该文件");
        }
        String domainKey = baseService.domainOf(filename);
        baseService.markProcessing(filename, bytes.length, domainKey);
        byte[] content = bytes;
        try {
            executor.execute(() -> run(filename, domainKey, new InMemoryMultipartFile(filename, content)));
        } catch (RejectedExecutionException e) {
            inFlight.remove(filename);
            baseService.markFailed(filename, "入库队列已满（" + capacity + "），请稍后重试");
            return new SubmitResult(false, filename, "入库队列已满，请稍后重试");
        }
        return new SubmitResult(true, filename, "已进入处理队列");
    }

    /** worker：解析 → 切块 → 分批向量化（带进度）→ 写 Milvus → 标记完成。 */
    private void run(String filename, String domain, MultipartFile file) {
        active.set(true);
        long startedAt = System.currentTimeMillis();
        try {
            KnowledgeBaseService.PreparedUpload prepared =
                    baseService.prepare(file, null, filename, domain);
            baseService.markProgress(filename, 1);
            KnowledgeBaseService.UploadResult result = baseService.indexPrepared(prepared, (done, total) -> {
                if (total <= 0) return;
                baseService.markProgress(filename, Math.min(99, Math.max(1, done * 100 / total)));
            });
            if (result.success()) {
                baseService.markFinished(filename, result.chunkCount());
                log.info("异步入库完成：{} → {} 段，耗时 {}ms", filename, result.chunkCount(),
                        System.currentTimeMillis() - startedAt);
            } else {
                baseService.markFailed(filename, result.message());
            }
        } catch (IllegalArgumentException | IllegalStateException e) {
            baseService.markFailed(filename, e.getMessage());
            log.warn("异步入库失败：{}：{}", filename, e.getMessage());
        } catch (Exception e) {
            baseService.markFailed(filename, e.getClass().getSimpleName() + " - " + e.getMessage());
            log.error("异步入库异常：{}", filename, e);
        } finally {
            inFlight.remove(filename);
            active.set(false);
        }
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    /** 仅用于测试：等待队列清空（最多 timeoutMs）。 */
    boolean awaitIdle(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (executor.getQueue().isEmpty() && inFlight.isEmpty() && !active.get()) return true;
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
