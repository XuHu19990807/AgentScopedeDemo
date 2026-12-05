package com.cetc28.rag;

import com.cetc28.service.DocumentTextExtractor;
import com.cetc28.service.EmbeddingService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 异步入库队列：轻校验、排队、状态流转、失败重试可读。
 */
class KnowledgeIngestServiceTest {

    private KnowledgeBaseService baseService;
    private KnowledgeStorage storage;
    private DocumentTextExtractor extractor;
    private EmbeddingService embeddingService;
    private RagProperties props;
    private KnowledgeIngestService service;

    @BeforeEach
    void setUp() {
        baseService = mock(KnowledgeBaseService.class);
        storage = mock(KnowledgeStorage.class);
        extractor = mock(DocumentTextExtractor.class);
        embeddingService = mock(EmbeddingService.class);
        props = new RagProperties();
        props.getIngest().setAsync(true);
        props.getIngest().setQueueCapacity(4);
        when(extractor.supports(anyString())).thenReturn(true);
        when(embeddingService.isEnabled()).thenReturn(true);
        service = new KnowledgeIngestService(baseService, storage, extractor, embeddingService, props);
    }

    private static MockMultipartFile file(String name) {
        return new MockMultipartFile("file", name, "application/octet-stream", "内容".getBytes());
    }

    private static KnowledgeBaseService.PreparedUpload prepared(String filename) {
        return new KnowledgeBaseService.PreparedUpload(filename, ".md",
                KnowledgeBaseService.docIdOf(filename), "default", "内容".getBytes(), 6,
                List.of(), List.of(), 0);
    }

    @Test
    void rejectsUnsupportedExtension() {
        when(extractor.supports(".exe")).thenReturn(false);
        when(extractor.unsupportedMessage()).thenReturn("不支持的文件格式");

        KnowledgeIngestService.SubmitResult result = service.submit(file("a.exe"), null, "default");

        assertFalse(result.accepted());
        assertTrue(result.message().contains("不支持"), result.message());
        verify(baseService, never()).markProcessing(anyString(), anyInt(), anyString());
    }

    @Test
    void rejectsWhenEmbeddingDisabled() {
        when(embeddingService.isEnabled()).thenReturn(false);

        KnowledgeIngestService.SubmitResult result = service.submit(file("a.md"), null, "default");

        assertFalse(result.accepted());
        assertTrue(result.message().contains("embedding"), result.message());
    }

    @Test
    void runsWorkerAndMarksFinished() {
        when(baseService.prepare(any(), isNull(), eq("a.md"), eq("default"))).thenReturn(prepared("a.md"));
        when(baseService.indexPrepared(any(), any()))
                .thenReturn(new KnowledgeBaseService.UploadResult(true, "完成", 3));

        KnowledgeIngestService.SubmitResult result = service.submit(file("a.md"), null, "default");

        assertTrue(result.accepted(), result.message());
        assertTrue(service.awaitIdle(5000), "worker 应处理完成");
        verify(baseService).markProcessing("a.md", 6, "default");
        verify(baseService).markProgress(eq("a.md"), anyInt());
        verify(baseService).markFinished("a.md", 3);
        verify(baseService, never()).markFailed(anyString(), anyString());
    }

    @Test
    void marksFailedWhenVectorizationThrows() {
        when(baseService.prepare(any(), isNull(), eq("a.md"), eq("default"))).thenReturn(prepared("a.md"));
        when(baseService.indexPrepared(any(), any()))
                .thenThrow(new IllegalStateException("全部文本块向量化失败：HTTP 500"));

        service.submit(file("a.md"), null, "default");

        assertTrue(service.awaitIdle(5000));
        verify(baseService).markFailed("a.md", "全部文本块向量化失败：HTTP 500");
        verify(baseService, never()).markFinished(anyString(), anyInt());
    }

    @Test
    void rejectsWhenSameFilenameIsInFlight() throws Exception {
        CountDownLatch gate = new CountDownLatch(1);
        doAnswer(invocation -> {
            gate.await(5, TimeUnit.SECONDS);
            return prepared("a.md");
        }).when(baseService).prepare(any(), isNull(), eq("a.md"), eq("default"));
        when(baseService.indexPrepared(any(), any()))
                .thenReturn(new KnowledgeBaseService.UploadResult(true, "完成", 1));

        assertTrue(service.submit(file("a.md"), null, "default").accepted());
        KnowledgeIngestService.SubmitResult second = service.submit(file("a.md"), null, "default");
        assertFalse(second.accepted());
        assertTrue(second.message().contains("正在处理中"), second.message());

        gate.countDown();
        assertTrue(service.awaitIdle(5000));
    }

    @Test
    void rejectsWhenQueueIsFull() throws Exception {
        props.getIngest().setQueueCapacity(1);
        service = new KnowledgeIngestService(baseService, storage, extractor, embeddingService, props);
        CountDownLatch gate = new CountDownLatch(1);
        doAnswer(invocation -> {
            gate.await(5, TimeUnit.SECONDS);
            return prepared("blocking.md");
        }).when(baseService).prepare(any(), isNull(), eq("blocking.md"), eq("default"));
        when(baseService.indexPrepared(any(), any()))
                .thenReturn(new KnowledgeBaseService.UploadResult(true, "完成", 1));

        assertTrue(service.submit(file("blocking.md"), null, "default").accepted());
        // 队列容量 1：第二个占满队列，第三个被拒绝
        assertTrue(service.submit(file("queued.md"), null, "default").accepted());
        KnowledgeIngestService.SubmitResult rejected = service.submit(file("overflow.md"), null, "default");

        assertFalse(rejected.accepted());
        assertTrue(rejected.message().contains("队列已满"), rejected.message());
        verify(baseService).markFailed("overflow.md", "入库队列已满（1），请稍后重试");
        gate.countDown();
    }

    @Test
    void retryWithoutOriginalMarksFailed() {
        when(storage.load(anyString(), anyString())).thenReturn(Optional.empty());

        KnowledgeIngestService.SubmitResult result = service.retry("lost.md");

        assertFalse(result.accepted());
        verify(baseService).markFailed(eq("lost.md"), contains("未保留原文"));
    }

    @Test
    void retryUsesStoredOriginal() {
        when(storage.load(anyString(), anyString())).thenReturn(Optional.of("内容".getBytes()));
        when(baseService.domainOf("saved.md")).thenReturn("ops");
        when(baseService.prepare(any(), isNull(), eq("saved.md"), eq("ops"))).thenReturn(prepared("saved.md"));
        when(baseService.indexPrepared(any(), any()))
                .thenReturn(new KnowledgeBaseService.UploadResult(true, "完成", 2));

        KnowledgeIngestService.SubmitResult result = service.retry("saved.md");

        assertTrue(result.accepted(), result.message());
        assertTrue(service.awaitIdle(5000));
        verify(baseService, timeout(2000)).markFinished("saved.md", 2);
    }

    @Test
    void snapshotReflectsQueueState() {
        KnowledgeIngestService.Snapshot snapshot = service.snapshot();
        assertEquals(4, snapshot.capacity());
        assertFalse(snapshot.active());
    }
}
