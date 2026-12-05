# 变更说明（2026-12）

本次变更聚焦「低算力内网模型」的实际可用性：把 Embedding 从「整篇一次请求 + 逐条重试」改为可配置的分批引擎，把知识库入库从「同步阻塞上传」改为异步入队 + 状态回写，并让 Rerank 能直连无鉴权的内网服务。

## 1. Embedding 分批引擎（`service/EmbeddingService.java`）

**背景**：上传时 `embedWithRetry` 把整篇文档的所有块塞进一次 `POST /embeddings`（5000 块约 200 万 token），低算力服务算不完；30s 读超时后网关返回非 JSON 响应，代码抛「类型转换失败」，随后逐条重试把服务打满。

**改动**
- `embedTexts(List<String>, BiConsumer<Integer,Integer>)` 成为核心接口：按「条数 + 估算 token」双约束切批（默认 8 条 / 4096 token），逐批执行并回报进度；`embedBatch` / `embedAll` 保留为兼容委托。
- 全局闸门：`Semaphore(max-concurrent)` 限制在途请求数（默认 1），查询侧优先、批量让行（≤5s）。
- 重试：仅 5xx / 408 / 429 / 网络异常按指数退避重试，4xx 与非 JSON 响应不重试；整批最终失败且 `split-on-failure` 时二分拆批（深度 ≤3）。
- 超时分离：入库批量使用 `read-timeout-ms`（默认 120s），查询单条使用 `query-timeout-ms`（默认 30s）。
- 错误可读化：响应按字节读取后自行解析，非 2xx 或非 JSON 给出 `HTTP xxx（Content-Type=…，请求 N 条）；前 300 字：…`。
- 流量：每次 `embedTexts` 只记一条 `TrafficCall`，失败原因写进 `lastError` 并保持「首次 ERROR、后续降噪」。

## 2. 异步入库队列（`rag/KnowledgeIngestService.java`）

**改动**
- `POST /api/knowledge/upload` 只做轻校验（空文件、格式支持、embedding 可用、同名在途），调用 `markProcessing` 后入队，立即返回 `async:true`。
- 单线程 daemon worker（`knowledge-ingest`）串行执行 `prepare → indexPrepared`，进度回调映射为 1–99 写回 `FileMeta.progress`。
- `KnowledgeBaseService` 新增 `prepare(...)` / `indexPrepared(...)` / `markProcessing` / `markProgress` / `markFinished` / `markFailed`；`FileMeta` 扩展为 14 个组件（新增 `status/progress/error`，保留 6/10/11 参兼容构造器）。
- 队列满（默认 50）时立即失败并写入 `入库队列已满（N），请稍后重试`；`POST /api/knowledge/files/{filename}/retry` 使用已保存原文重新入库。
- `rag.ingest.async=false` 可恢复同步上传（测试与脚本沿用同步路径）。

## 3. Rerank 内网适配（`rag/RagRerankService.java`）

**改动**
- `base-url` 成为唯一必填项；`api-key` 为空时不发送 `Authorization`。
- 新增 `body-style`：`flat` 发送 `{"model","query","documents","top_n"}`（适配内网 `/v1/rerank`），`dashscope` 保留旧嵌套结构。
- 响应解析：根级 `results[]` 优先、`output.results[]` 兜底；分数优先 `relevance_score`，缺失时回退 `score`。
- 重试：5xx / 429 / 超时按 `retries` 重试；失败批次保留原分，全部失败按未精排降级并在 `degraded` 给出原因。

## 4. 前端与管理面

- 知识库工作台（`static/js/kb.js`）：文档行显示 `PROCESSING` 进度徽章 / `FAILED` 原因与「重试」按钮；有处理中的文件时 2s 轮询刷新；上传响应 `async` 时提示「已入队 · 后台处理中」。
- 设置页（`console.js`）新增：异步入库、队列容量、Embedding 批大小 / 单批 token / 并发 / 读超时、Rerank 模型 / 请求格式 / 地址是否配置。
- 新增 `GET /api/knowledge/ingest` 队列快照；`KnowledgeSettings` 同步扩展。

## 5. 验证

- 新增 `RagRerankServiceTest`（8 例：flat 体、无 key 无 Authorization、Bearer、根级 results + `score`、DashScope 体、500 降级、429 重试、批内下标映射、缺 base-url 跳过）。
- 新增 `EmbeddingServiceBatchTest`（6 例：按条数切批、按 token 切批、瞬时失败重试、整批失败二分拆批、非 JSON 可读错误、闸门串行化）。
- 新增 `KnowledgeIngestServiceTest`（9 例：格式/embedding 校验、worker 成功与失败状态、同名在途拒绝、队列满拒绝、无原文重试失败、有原文重试成功、快照）。
- 全量 `mvn test` 通过；`README` 新增 4.11 节记录配置与排障路径。

## 6. 运维提示

- 内网 embedding 建议先设小：`batch-size: 8`、`max-tokens-per-request: 4096`、`max-concurrent: 1`、`read-timeout-ms: 120000`。
- 若仍出现 `application/octet-stream`，优先看模型服务与网关日志（OOM / `upstream timed out` / 502），再确认 `base-url` 是否为完整 `.../v1`。
- Rerank 地址必须写到 `/v1/rerank`；无鉴权服务把 `api-key` 留空即可。
