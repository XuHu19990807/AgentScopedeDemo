package com.cetc28.controller;

import com.cetc28.identity.DomainRepository;
import com.cetc28.identity.KnowledgeScopeService;
import com.cetc28.rag.KnowledgeBaseService;
import com.cetc28.rag.KnowledgeEditService;
import com.cetc28.rag.KnowledgeIngestService;
import com.cetc28.rag.KnowledgeRetriever;
import com.cetc28.rag.KnowledgeStorage;
import com.cetc28.rag.RagProperties;
import com.cetc28.rag.RagVerifyService;
import com.cetc28.rag.RetrievalResult;
import com.cetc28.rag.milvus.MilvusRagStore;
import com.cetc28.service.DocumentTextExtractor;
import com.cetc28.service.EmbeddingService;
import com.cetc28.chat.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;
import java.util.Set;

@RestController
@RequestMapping("/api/knowledge")
public class KnowledgeController {

    @Autowired
    private KnowledgeBaseService knowledgeBaseService;

    @Autowired
    private KnowledgeRetriever retriever;

    @Autowired
    private RagVerifyService verifyService;

    @Autowired
    private KnowledgeEditService editService;

    @Autowired
    private KnowledgeStorage storage;

    @Autowired
    private RagProperties props;

    @Autowired
    private MilvusRagStore store;

    @Autowired
    private EmbeddingService embeddingService;

    @Autowired
    private KnowledgeScopeService knowledgeScopeService;

    @Autowired
    private KnowledgeIngestService ingestService;

    @Autowired
    private DomainRepository domainRegistry;

    @PostMapping("/upload")
    public Map<String, Object> uploadFile(@RequestParam("file") MultipartFile file,
                                          @RequestParam(required = false) String domain,
                                          HttpServletRequest http) {
        String target = KnowledgeBaseService.normalizeDomain(domain);
        KnowledgeScopeService.Scope scope = knowledgeScopeService.scopeFor(UserContext.from(http));
        if (!scope.admin() && !scope.domains().contains(target)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "无权向知识域「" + target + "」上传文档");
        }
        // 上传到新域时自动登记，管理端"知识域"列表即可立即看到。
        domainRegistry.ensure(target, target, null, false, System.currentTimeMillis());
        Map<String, Object> resp = new LinkedHashMap<>();
        if (ingestService.enabled()) {
            // 异步入库：上传立即返回，解析/切块/向量化在后台队列里按序执行（对低算力 embedding 友好）
            KnowledgeIngestService.SubmitResult submitted = ingestService.submit(file, null, target);
            resp.put("success", submitted.accepted());
            resp.put("message", submitted.message());
            resp.put("chunkCount", 0);
            resp.put("domain", target);
            resp.put("async", true);
            resp.put("status", submitted.accepted() ? KnowledgeBaseService.STATUS_PROCESSING : KnowledgeBaseService.STATUS_FAILED);
            resp.put("filename", submitted.filename());
            return resp;
        }
        KnowledgeBaseService.UploadResult result = knowledgeBaseService.uploadFile(file, null, null, domain);
        resp.put("success", result.success());
        resp.put("message", result.message());
        resp.put("chunkCount", result.chunkCount());
        resp.put("domain", target);
        resp.put("async", false);
        resp.put("status", result.success() ? KnowledgeBaseService.STATUS_READY : KnowledgeBaseService.STATUS_FAILED);
        return resp;
    }

    /** 入库队列状态（前端用来展示"有文件正在处理"）。 */
    @GetMapping("/ingest")
    public KnowledgeIngestService.Snapshot ingestStatus() {
        return ingestService.snapshot();
    }

    /** 用已保存的原文重新入库（失败重试 / 调整切片参数后重跑）。 */
    @PostMapping("/files/{filename:.+}/retry")
    public Map<String, Object> retryFile(@PathVariable String filename, HttpServletRequest http) {
        KnowledgeBaseService.FileMeta meta = knowledgeBaseService.fileMetaOrNull(filename);
        if (meta == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "文件不存在");
        }
        KnowledgeScopeService.Scope scope = knowledgeScopeService.scopeFor(UserContext.from(http));
        if (!scope.admin() && !scope.domains().contains(meta.effectiveDomain())) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权操作该文件");
        }
        KnowledgeIngestService.SubmitResult submitted = ingestService.retry(filename);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", submitted.accepted());
        resp.put("message", submitted.message());
        resp.put("filename", submitted.filename());
        resp.put("status", submitted.accepted() ? KnowledgeBaseService.STATUS_PROCESSING : KnowledgeBaseService.STATUS_FAILED);
        return resp;
    }

    @GetMapping("/files")
    public List<KnowledgeBaseService.FileMeta> listFiles(@RequestParam(required = false) String domain,
                                                         HttpServletRequest http) {
        List<KnowledgeBaseService.FileMeta> files = knowledgeBaseService.listUploadedFiles();
        KnowledgeScopeService.Scope scope = knowledgeScopeService.scopeFor(UserContext.from(http));
        String key = domain == null || domain.isBlank() ? null : KnowledgeBaseService.normalizeDomain(domain);
        List<KnowledgeBaseService.FileMeta> filtered = new ArrayList<>(files.size());
        for (KnowledgeBaseService.FileMeta meta : files) {
            if (key != null && !key.equals(meta.effectiveDomain())) continue;
            if (!scope.admin() && !scope.domains().contains(meta.effectiveDomain())) continue;
            filtered.add(meta);
        }
        return filtered;
    }

    @GetMapping("/content")
    public List<KnowledgeBaseService.ChunkEntry> getFileContent(@RequestParam String filename) {
        return knowledgeBaseService.getFileChunks(filename);
    }

    @GetMapping("/ftsearch")
    public List<KnowledgeBaseService.SearchResultEntry> fullTextSearch(
            @RequestParam String q, @RequestParam(defaultValue = "20") int limit) {
        return knowledgeBaseService.searchContent(q, limit);
    }

    /**
     * 统一检索入口：hybrid（默认，BM25 + 向量 RRF）/ bm25 / vector。
     *
     * <p>返回结构里带 score、来源文件、标题路径与行号 —— 这是"可验证"的基础：
     * 前端/评测脚本能据此核对模型引用的片段是否真的存在。
     *
     * @param minScore 可选分数下限（0~1，融合后的归一化分数）
     */
    @GetMapping("/search")
    public Map<String, Object> search(@RequestParam String q,
                                      @RequestParam(defaultValue = "6") int topK,
                                      @RequestParam(defaultValue = "hybrid") String mode,
                                      @RequestParam(required = false) Double minScore,
                                      @RequestParam(required = false) String domain,
                                      HttpServletRequest http) {
        KnowledgeRetriever.Mode parsed = parseMode(mode);
        KnowledgeScopeService.Scope scope = knowledgeScopeService.scopeFor(UserContext.from(http));
        Set<String> domains = resolveDomains(scope, domain);
        RetrievalResult result = retriever.retrieveInDomains(q, parsed, topK, minScore, domains);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("query", q);
        resp.put("mode", parsed.name().toLowerCase());
        if (domain != null && !domain.isBlank()) resp.put("domain", KnowledgeBaseService.normalizeDomain(domain));
        resp.put("tookMs", result.tookMs());
        resp.put("degraded", result.degraded());
        if (result.degradedReason() != null) resp.put("degradedReason", result.degradedReason());
        resp.put("bm25Count", result.bm25Count());
        resp.put("vectorCount", result.vectorCount());
        List<Map<String, Object>> hits = new ArrayList<>();
        for (RetrievalResult.Hit hit : result.hits()) {
            Map<String, Object> h = new LinkedHashMap<>();
            h.put("chunkId", hit.chunkId());
            h.put("filename", hit.filename());
            h.put("headingPath", hit.headingPath());
            h.put("location", hit.location());
            h.put("lineStart", hit.lineStart());
            h.put("lineEnd", hit.lineEnd());
            h.put("score", hit.score());
            h.put("matchedBy", hit.mode());
            h.put("content", hit.content());
            hits.add(h);
        }
        resp.put("hits", hits);
        return resp;
    }

    /**
     * 检索诊断：返回稠密/BM25/融合/精排/最终选择各阶段候选与耗时。
     *
     * <p>大库调参时用它判断精度损失发生在哪一层（召回不足 vs 融合排序 vs 精排 vs 截断）。
     */
    @GetMapping("/diagnostics")
    public Map<String, Object> diagnostics(@RequestParam String q,
                                           @RequestParam(defaultValue = "hybrid") String mode,
                                           @RequestParam(required = false) Integer topK,
                                           @RequestParam(required = false) String domain,
                                           HttpServletRequest http) {
        KnowledgeRetriever.Mode parsed = parseMode(mode);
        KnowledgeScopeService.Scope scope = knowledgeScopeService.scopeFor(UserContext.from(http));
        Set<String> domains = resolveDomains(scope, domain);
        KnowledgeRetriever.Diagnosis diagnosis = retriever.diagnoseInDomains(q, parsed, topK, domains);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("query", q);
        resp.put("mode", parsed.name().toLowerCase());
        if (domain != null && !domain.isBlank()) resp.put("domain", KnowledgeBaseService.normalizeDomain(domain));
        resp.put("tookMs", diagnosis.tookMs());
        resp.put("degraded", diagnosis.degraded());
        resp.put("denseCount", diagnosis.dense().size());
        resp.put("bm25Count", diagnosis.bm25().size());
        resp.put("fusedCount", diagnosis.fused().size());
        resp.put("rerankedCount", diagnosis.reranked().size());
        resp.put("selectedCount", diagnosis.selected().size());
        resp.put("dense", brief(diagnosis.dense()));
        resp.put("bm25", brief(diagnosis.bm25()));
        resp.put("fused", brief(diagnosis.fused()));
        resp.put("reranked", brief(diagnosis.reranked()));
        resp.put("selected", brief(diagnosis.selected()));
        return resp;
    }

    private static KnowledgeRetriever.Mode parseMode(String mode) {
        return switch (mode == null ? "" : mode.toLowerCase()) {
            case "bm25", "text", "fulltext" -> KnowledgeRetriever.Mode.BM25;
            case "vector", "semantic" -> KnowledgeRetriever.Mode.VECTOR;
            default -> KnowledgeRetriever.Mode.HYBRID;
        };
    }

    /**
     * 解析检索域集合：null 表示不限（管理员），空集表示无授权，非空表示过滤。
     * 非管理员显式指定了授权范围外的域时直接 403，避免"猜域"探测。
     */
    private static Set<String> resolveDomains(KnowledgeScopeService.Scope scope, String domain) {
        String requested = domain == null || domain.isBlank() ? null : KnowledgeBaseService.normalizeDomain(domain);
        if (scope.admin()) {
            return requested == null ? null : Set.of(requested);
        }
        if (requested == null) {
            return scope.domains();
        }
        if (!scope.domains().contains(requested)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN,
                    "无权访问知识域「" + requested + "」");
        }
        return Set.of(requested);
    }

    private static List<Map<String, Object>> brief(List<com.cetc28.rag.ChunkView> views) {
        List<Map<String, Object>> brief = new ArrayList<>();
        if (views == null) return brief;
        for (com.cetc28.rag.ChunkView view : views.subList(0, Math.min(10, views.size()))) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunkId", view.chunkId());
            item.put("filename", view.filename());
            item.put("headingPath", view.headingPath());
            item.put("score", view.score());
            brief.add(item);
        }
        return brief;
    }

    /** 索引与向量状态：判断"知识库到底有没有东西可检索"不用再猜 */
    @GetMapping("/stats")
    public KnowledgeBaseService.KnowledgeStats stats() {
        return knowledgeBaseService.stats();
    }

    /** 语义检索（保留旧路径，内部走混合检索的向量路，返回结构与 /search 一致） */
    @GetMapping("/semantic")
    public Map<String, Object> semanticSearch(@RequestParam String q,
                                              @RequestParam(defaultValue = "5") int topK,
                                              HttpServletRequest http) {
        return search(q, topK, "vector", null, null, http);
    }

    /**
     * 回答可验证：把答案拆句，逐句检查是否有知识库证据支撑。
     *
     * <p>chunkIds 传本轮引用过的块（前端从 sources 事件里拿）；不传则按 query 现场检索取证。
     */
    @PostMapping("/verify")
    public RagVerifyService.VerifyResult verify(@RequestBody VerifyRequest request) {
        return verifyService.verify(request.query(), request.answer(), request.chunkIds());
    }

    @DeleteMapping("/files/{filename:.+}")
    public Map<String, Object> deleteFile(@PathVariable String filename) {
        boolean ok = knowledgeBaseService.deleteFile(filename);
        return Map.of("success", ok, "message", ok ? "已删除" : "删除失败");
    }

    // ========== 知识库工作台：分段编辑 / 文档管理 ==========

    /** 分段分页列表（含已停用分段，按 index 排序）。 */
    @GetMapping("/files/{filename:.+}/chunks")
    public KnowledgeEditService.ChunkPage pageChunks(@PathVariable String filename,
                                                     @RequestParam(defaultValue = "1") int page,
                                                     @RequestParam(defaultValue = "20") int pageSize,
                                                     @RequestParam(required = false) String q) {
        return editService.page(filename, page, pageSize, q);
    }

    @GetMapping("/chunk")
    public KnowledgeEditService.ChunkDetail chunk(@RequestParam String chunkId) {
        return editService.detail(chunkId);
    }

    /** 下载/预览原文（历史文档可能没有原文，返回 404 + 提示）。 */
    @GetMapping("/files/{filename:.+}/original")
    public ResponseEntity<?> original(@PathVariable String filename) {
        KnowledgeBaseService.FileMeta meta = knowledgeBaseService.fileMetaOrNull(filename);
        if (meta == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("message", "文档不存在"));
        }
        String ext = DocumentTextExtractor.extensionOf(filename);
        Optional<byte[]> bytes = storage.load(meta.docId(), ext);
        if (bytes.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body(Map.of("message", "该文档没有留存原文（历史数据），请重新上传"));
        }
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"" + filename + "\"")
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .body(bytes.get());
    }

    /** 检索与编辑相关的只读配置，供"设置"页展示。 */
    @GetMapping("/settings")
    public KnowledgeSettings settings() {
        return new KnowledgeSettings(
                "milvus",
                store.collectionName(),
                props.getMilvus().getBm25Collection() + "_" + props.getMilvus().getCollectionVersion(),
                store.dimension(),
                embeddingService.describeTarget(),
                embeddingService.isEnabled(),
                props.getRerank().isEnabled(),
                props.getQueryExpansion().isEnabled(),
                props.getChunk().getTargetChars(),
                props.getChunk().getMaxChars(),
                props.getChunk().getParentMaxChars(),
                props.getEdit().getMaxReembedChunks(),
                props.getEdit().getMaxPageSize(),
                props.getEdit().getMaxChunkChars(),
                storage.dir(),
                props.getRetrieve().getDenseWeight(),
                props.getRetrieve().getBm25Weight(),
                props.getRetrieve().getRrfK(),
                props.getRetrieve().getTopK(),
                props.getRetrieve().getCandidateLimit(),
                props.getRetrieve().getMinVectorSimilarity(),
                props.getRetrieve().getDenseCandidateLimit(),
                props.getRetrieve().getBm25CandidateLimit(),
                props.getRetrieve().getMaxPerDoc(),
                props.getRetrieve().getMaxPerHeading(),
                props.getRetrieve().isDedupe(),
                props.getRetrieve().getSimilarityFilter(),
                props.getMilvus().getDenseMode(),
                props.getMilvus().getIndex().getType(),
                props.getMilvus().getIndex().getEfSearch(),
                props.getRerank().getTopN(),
                props.getRerank().getMaxCandidates(),
                props.getIngest().isAsync(),
                props.getIngest().getQueueCapacity(),
                props.getEmbed().getBatchSize(),
                props.getEmbed().getMaxTokensPerRequest(),
                props.getEmbed().getMaxConcurrent(),
                props.getEmbed().getReadTimeoutMs(),
                props.getRerank().getModel(),
                props.getRerank().getBodyStyle(),
                !props.getRerank().getBaseUrl().isBlank());
    }

    @PostMapping("/chunk/update")
    public KnowledgeEditService.ChunkDetail updateChunk(@RequestBody ChunkUpdateRequest request) {
        return editService.updateChunk(request.chunkId(), request.content());
    }

    @PostMapping("/chunk/enabled")
    public Map<String, Object> setChunkEnabled(@RequestBody ChunkEnabledRequest request) {
        boolean enabled = request.enabled() == null || request.enabled();
        editService.setChunkEnabled(request.chunkId(), enabled);
        return Map.of("success", true, "enabled", enabled);
    }

    @PostMapping("/files/{filename:.+}/rename")
    public KnowledgeEditService.RenameResult rename(@PathVariable String filename,
                                                    @RequestBody RenameRequest request) {
        return editService.rename(filename, request.filename());
    }

    @PostMapping("/files/{filename:.+}/reparse")
    public KnowledgeEditService.ChunkPage reparse(@PathVariable String filename) {
        return editService.reparse(filename);
    }

    @PostMapping("/files/{filename:.+}/chunks/reorder")
    public KnowledgeEditService.ChunkPage reorderChunks(@PathVariable String filename,
                                                        @RequestBody ChunkOrderRequest request) {
        return editService.reorderChunks(filename, request.chunkIds());
    }

    @PostMapping("/files/order")
    public List<KnowledgeBaseService.FileMeta> reorderFiles(@RequestBody FileOrderRequest request) {
        return editService.reorderFiles(request.filenames());
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    public ResponseEntity<Map<String, Object>> handleEditError(RuntimeException error) {
        String message = error.getMessage() == null ? "操作失败" : error.getMessage();
        HttpStatus status = error instanceof IllegalArgumentException ? HttpStatus.BAD_REQUEST
                : message.contains("不可用") ? HttpStatus.SERVICE_UNAVAILABLE : HttpStatus.CONFLICT;
        return ResponseEntity.status(status).body(Map.of("message", message));
    }

    public record VerifyRequest(String query, String answer, List<String> chunkIds) {}

    public record ChunkUpdateRequest(String chunkId, String content) {}

    public record ChunkEnabledRequest(String chunkId, Boolean enabled) {}

    public record RenameRequest(String filename) {}

    public record ChunkOrderRequest(List<String> chunkIds) {}

    public record FileOrderRequest(List<String> filenames) {}

    public record KnowledgeSettings(String provider, String denseCollection, String bm25Collection,
                                    int dimension, String embeddingTarget, boolean embeddingEnabled,
                                    boolean rerankEnabled, boolean queryExpansionEnabled,
                                    int chunkTargetChars, int chunkMaxChars, int chunkParentChars,
                                    int maxReembedChunks, int maxPageSize, int maxChunkChars,
                                    String storageDir, double denseWeight, double bm25Weight,
                                    int rrfK, int topK, int candidateLimit, double minVectorSimilarity,
                                    int denseCandidateLimit, int bm25CandidateLimit,
                                    int maxPerDoc, int maxPerHeading, boolean dedupe,
                                    String similarityFilter, String denseMode, String indexType,
                                    int efSearch, int rerankTopN, int rerankMaxCandidates,
                                    boolean ingestAsync, int ingestQueueCapacity,
                                    int embedBatchSize, int embedMaxTokensPerRequest,
                                    int embedConcurrency, int embedReadTimeoutMs,
                                    String rerankModel, String rerankBodyStyle,
                                    boolean rerankConfigured) {
    }
}
