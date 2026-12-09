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

---

# 追加变更（2026-12-06）：长时任务与故障监控处置（Ops）

**背景**：用户会在对话里提出"帮我盯着某个设备/服务，故障时分析处理"这类需要**长时间运行**的需求。原有架构一次请求一次响应、SSE 最长 360s，既无法持续巡检，也无法在进程重启后恢复，更无法安全地执行重启类动作。本次新增独立的 Ops 子系统，把"触发面"与"推理面"分离。

## 1. 新增领域与持久化

- 9 张表：`OPS_RESOURCE`、`OPS_TASK`、`OPS_RUN`、`OPS_RUN_STEP`、`OPS_INCIDENT`、`OPS_APPROVAL`、`OPS_ACTION_LOG`、`OPS_NOTIFICATION`、`OPS_EVENT`（`src/main/resources/db/ops-schema.sql`，由 `DmSchemaInitializer` 在 `ops.enabled=true` 时幂等执行）。
- 领域对象与 DTO：`com.cetc28.ops.domain.*`、`com.cetc28.ops.dto.*`；主键 `IdentityIds.of("ops*")`，时间统一 epoch 毫秒。

## 2. 新增执行引擎

- `OpsScheduler`（`@Scheduled` 15s）：审批过期、心跳超时对账（`lease-seconds=180`，退避重试最多 3 次）、到期任务条件更新抢占（`claimTask(taskId, expectedNextRunAt, next)`，多实例安全，无需分布式锁）。
- `OpsRunEngine`：固定流水线 `PROBING → VERDICT → DIAGNOSING → PLANNING → [WAITING_APPROVAL] → ACTING → VERIFYING → REPORTING`；每步写 `OPS_RUN_STEP` 与 `OPS_EVENT`，checkpoint 落 `OPS_RUN.CHECKPOINT`；审批通过从 ACTING 续跑。
- `ProbingService` + 6 种探测适配器（http/tcp/icmp/command/mcp/mock），巡检零 token；`VerdictEngine` 连续失败 3 次判故障、连续成功 2 次判恢复、指纹去重。
- `SafetyPolicy` + `ActionService`：动作分级 R0–R4，模型声明与命令下限取高，R2+ 默认审批，命令白名单、幂等键（sha256 前 48 位）、超时与审计。

## 3. 新增智能体与工具

- `OpsAgent`（`agentId=ops`）：无状态 worker，`sessionId=ops-run-{runId}`，与普通对话记忆隔离；提示词 `prompts/ops.txt` 强制 JSON 契约与分级纪律；解析失败降级为 `degraded=true, needHuman=true`，绝不自动执行动作。
- 对话工具：`create_ops_task`、`list_ops_tasks`、`get_ops_task`、`run_ops_task_now`；返回 JSON 含 `taskId`/`link`，`closeTool` 后补发 `ops_card` SSE 事件。
- `OpsChatContext`：每轮对话注入当前用户活动任务摘要（≤1200 字）。

## 4. 新增接口与前端

- `/api/ops/**`：概览、任务 CRUD 与 pause/resume/run、采样带、运行列表/详情/事件增量/运行级 SSE、事件单、审批 approve/reject、通知列表/已读/用户级 SSE。全部按 `UserContext` 隔离。
- 任务中心页面 `#/ops`（`static/js/ops.js` + `static/css/ops.css`，与 `#/console` 平级的全屏视图）：概览/任务/事件/审批四个 Tab、144 格采样带、运行详情（步骤时间线/诊断/证据/审批/事件流）、通知抽屉、深链、移动端与暗色主题。
- 对话卡片：`ChatMessage.kind`（`task_card`/`incident_card`/`approval_card`/`report_card`）+ `refs`，刷新后仍可点击跳转。

## 5. 对既有代码的改动

- `AgentBase.ToolGroup` 增加 `OPS`；`AgentSystemConfig` 注册 `opsTaskTool`/`opsQueryTool` 到 BASE/WITH_MCP/ORCHESTRATOR，并新增 OPS 工具组。
- `ChatMessage` 增加 `kind`/`refs`；`ChatService` 注入 `OpsChatContext` 并在 `closeTool` 后发 `ops_card`。
- `DmSchemaInitializer` 支持多 schema 文件；`application.yml` 新增 `agent.system.agents.ops` 与 `ops.*`；`prompts/chat.txt`、`prompts/orchestrator.txt` 新增长时任务规则。
- `index.html`、`app.js`、`chat.js` 接入任务中心与卡片。

## 6. 兼容与验证

- 回退开关 `ops.enabled=false`：不建表、不注册工具、不调度、不推送、前端隐藏入口；无破坏性接口或数据变更。
- 未新增 Maven 依赖（cron/JSON 提取/调度均自研）。
- 新增 9 个测试类 49 例；全量 `mvn test` **362 passed / 2 skipped**；`mvn -DskipTests compile` 通过。
- 实机联调（18092 端口，达梦 + Redis + Milvus）：健康巡检零 token、连续三次失败自动开事件并诊断、R2 动作审批后恢复执行、模型非 JSON 输出自动重试一次后降级转人工、采样带按 (resourceId,target) 隔离。
- 使用与排障见 `docs/ops-long-tasks.md`，全部文件清单见 `README` 第 10 节。

## 7. 修复（2026-12-06 第二轮：任务中心与通知抽屉）

- **通知抽屉关不掉**（用户反馈）：`static/css/ops.css` 的 `.ops-drawer{display:flex}` 覆盖了浏览器默认的 `[hidden]{display:none}`，抽屉始终显示并盖住标题栏右侧的「铃铛/刷新/关闭」。新增 `.ops [hidden]{display:none!important}`、`#btnOps[hidden]{display:none!important}`；新增 `.ops-mask` 半透明遮罩，支持 **X 按钮 / Esc / 点击遮罩** 三条关闭路径（`static/js/ops.js` 的 `openDrawer`/`closeDrawer` 同步切 `#opsMask`）。
- **详情页字段为空**：`GET /api/ops/tasks/{id}`、`GET /api/ops/runs/{id}` 把 `taskView`/`runView` 平铺在顶层，前端却读 `data.task`/`data.run`。改为 `detail.task || detail`、`data.run || data`，任务标题、状态、周期、下次检查、运行阶段与 token 恢复显示。
- **详情页没有返回入口**：任务、事件、运行详情页各加「← 返回任务 / ← 返回事件」按钮（`data-back`），只绑定正文区，避免通知抽屉的 `data-task` 被误绑成跳转。
- **运行「开始时间」为空**：`OPS_RUN.STARTED_AT` 只在内存赋值，`OpsStore.updateRun` 未写库。现在 `insertRun`（`OpsRunEngine.submit` 建档时）与 `updateRun` 都写 `STARTED_AT`，运行列表排序与详情时间恢复正常。
- **任务中心 toast 不可见**：`ops.js` 的 `toast()` 只加 `kind` 未加 `.show`，而 `.toast` 靠 `.toast.show` 才把 `opacity` 置 1。已改为 `toast ${kind} show`，隐藏时移除 `.show`。
- 前端回归方式：Edge headless（`--remote-debugging-port`）+ CDP 脚本实测抽屉的三条关闭路径、任务/运行详情渲染、返回按钮与 `#opsClose`，无 JS 异常（脚本见交付说明，未纳入仓库）。

## 8. 修复（2026-12-09：知识库上传时右侧详情反复刷新）

- **现象**：上传文档后，右侧详情每 2 秒被整体重建一次（滚动跳回顶部、「检索测试」输入丢失、处理中的文档反复显示「没有匹配的分段」），无法查看分段。
- **根因**：`static/js/kb.js` 的入库轮询 `scheduleIngestPolling()` 每次成功都调 `loadFiles()`，而 `loadFiles()` 无条件 `renderDocMain()`，后者整块重写 `#kbMain` 的 innerHTML。
- **修复（kb.js）**：
  - `loadFiles({ keepSelection = true, refreshDetail = true })`：轮询路径传 `refreshDetail: false`，只同步列表数据，不碰详情区。
  - 新增 `syncStatuses()` + `patchDocRow()` + `sameFilenameOrder()`：轮询只对「状态/进度/重试」做行级补丁；只有文件名集合或顺序变化时才重建列表。
  - 轮询改为 3 秒（`POLL_MS`），页面隐藏（`document.hidden`）或工作台已卸载时跳过本轮；连续 10 分钟（`POLL_MAX_MS`）后自动停并提示，避免无尽的空轮询。
  - 只有**当前选中文件**发生 `PROCESSING ↔ READY/FAILED` 迁移时才刷新详情；处理中渲染「解析与向量化中」占位，不再请求分段。
  - 新增 `captureDetailState()` / `restoreDetailState()`：刷新前后恢复详情区与分段列表的滚动位置、「检索测试」的查询词/域/方式/topK、抽屉当前 chunkId 与 dirty 标记。
  - 抽屉编辑中（`dataset.dirty === '1'`）不自动覆盖，改为在详情区顶部显示「文档状态已更新…保存或关闭编辑后会自动刷新」的提示条（`[data-stale-hint]`）。
  - 上传完成后保留当前选中文档，仅在原本没有选中、或本次上传覆盖了同名文件时才刷新其详情；列表的重试按钮改为 `#kbDocList` 事件委托，行补丁后依然可用。
- **样式（console.css）**：新增 `.kb-processing-hint`（处理中）/`.kb-processing-hint.failed`（失败）/`.kb-processing-hint.stale`（待刷新提示）。
- **同时修复 console.css 编码**：该文件此前混入 1 行 GBK 字节（第 613 行注释），另有 15 行注释被双重编码（UTF-8 → Latin-1 → UTF-8）。现已逐行还原为合法 UTF-8 中文（`:root`、`.kb`、`.mdl-*` 等规则与取值未变）。
# 追加变更（2026-12-09）：多 Agent 能力对齐、用户/知识域管理与列表分页

**背景**：ORCHESTRATE（多 Agent）模式此前只是“能派发”，在附件、基础工具、MCP、技能、模型、进度、用量、引用和错误反馈上均弱于纯对话；用户管理上线后又暴露了删除不彻底、知识域无管理入口、审计日志无分页、多角色管理员偶发“加载中”等问题。本次一并收敛。

## 1. 多 Agent（ORCHESTRATE）与纯对话对齐

- **工具与技能**：`AgentSystemConfig` 的 ORCHESTRATOR 组从“仅地图 + dispatch_agents”改为 `registerCommonTools + registerMcpClients + dispatchAgentsTool`；`application.yml` 中 orchestrator `skill-names` 改为 `"*"`。FILE / KNOWLEDGE 仍由各自 Agent 独占。
- **提示词**：`OrchestratorAgent` 与 `prompts/orchestrator.txt` 改为“简单问题直接回答、基础工具/MCP 可直接用、复杂任务才派 worker”，并追加 `CAPABILITY_GUIDANCE`（Nacos 模板也追加，避免旧模板把 orchestrator 限制成“只会派发”）。
- **附件**：`ChatService` 删除“带附件强制降级 CHAT”的逻辑；`merged` 使用原始用户内容，`fileContext` 进入编排共享上下文。
- **worker 执行**：新增 `AgentBase.processStreaming(...)`（按 `variant(modelProfileId)` 选择模型、流式转发事件、超时/错误抛出）；`DispatchAgentsTool` 从 `RuntimeContext` 取会话模型、并行开关与引用收集器。
- **事件契约**：新增 `agent_tool`（worker 工具调用/结果）、`agent_error`（worker 失败原因）、`agent_progress`（10s 心跳，防主 Flux 空闲超时）；`agent_start/agent_result` 增加 `index`、`agentName`；`model_usage` 可带 `agentId/agentName`。
- **引用**：新增 `rag/CitationCollector`，以顶层 RAG 为种子、worker 检索按 `chunkId` 去重并续编号；`ChatService.finish` 合并后在有新增时补发 `sources(late=true)` 并持久化到助手消息。
- **并行**：`OrchestrationService.stream(...)` 增加 `modelProfileId/parallel/citationCollector` 参数并通过 attributes 下发；调度器默认读会话开关，工具入参优先；`parallel=false` 串行执行并把前序结果拼入下一条指令；超过 `maxAgents` 返回明确错误而非静默截断。
- **安全**：`FileAnalysisTool` 四个工具增加 RuntimeContext 与知识域校验；`KnowledgeSearchTool.knowledgeOverview` 按可见域统计。
- **前端**：`chat.js` 支持 `sources/agent_tool/agent_error/agent_progress`，新增 Agent 执行轨迹与引用来源；历史消息渲染 `message.sources`；删除“附件不支持多 Agent”提示。
- **配置**：`agent.orchestration.worker-output-max-chars`（默认 12000）、`dispatch-heartbeat-seconds`（默认 10）。

## 2. 用户与权限管理完善

- **物理删除用户**：`IdentityAdminService.deleteUser` 由“停用”改为真正删除，级联清理 `AUTH_USER_ROLE`、`AUTH_KB_GRANT`、`USR_PROFILE`、Redis 记忆、会话与用户文件；禁止删除当前账号，保留唯一管理员保护；审计记录 `user_delete(hard=true)`。
- **知识域 CRUD**：新增 `KB_DOMAIN` 表与 `DomainRepository`、`KnowledgeDomain`；`IdentityAdminService` 提供 `listDomains/createDomain/updateDomain/deleteDomain`；`IdentityAdminController` 新增 `POST/PATCH/DELETE /api/admin/identity/domains`；`KnowledgeController.uploadFile` 上传新域时自动 `ensure` 登记。内置 `default` 与“域下仍有文档”时拒绝删除，删除会级联清理该域授权。
- **审计分页与清理**：`AuditRepository.list(limit,offset)` + `count()` + `deleteOlderThan()`；接口返回 `total/limit/offset/items`；新增 `app.audit.retention-days` 与 `app.audit.cleanup-cron` 定时清理。
- **异常状态码**：`GlobalExceptionHandler` 新增 `IdentityException` 处理，401/403/404/409/429/503 原样返回，不再统一 500。
- **切换账号**：`app.js` 的“登录 / 切换账号”改为先 `logout({redirect:false})` 再跳登录页，修复已登录时登录页立即回跳首页的问题。
- **自我降级保护**：`setRoles` 拒绝管理员移除自己的 `admin` 角色（409），避免把自己锁在管理台外。
- **健壮性**：`api.js` 支持 `timeoutMs`（AbortController）；`identity.js` 用户/角色 15s、知识域 5s 超时，知识域失败不阻塞主列表，失败时渲染重试/登录入口。

## 3. 列表分页

- 新增通用 `static/js/pager.js`（`pageCount/currentPage/clampOffset/pageSlice/pagerHtml/bindPager`）与 `.cs-pager` 样式。
- 用户列表改为服务端分页（20/页，`query/limit/offset`）；角色（10/页）、知识域（6/页）、知识库文档（20/页）、记忆（10/页）前端分页；审计 20/页服务端分页。
- 新增 `GET /api/admin/identity/users/{id}`；前端编辑/角色/授权弹窗不再全量拉取用户列表。
- **修复达梦 ROWNUM 分页**：`UserRepository.list` 外层上限由 `limit` 改为 `offset + limit`，解决 `offset > 0` 返回空列表、翻页失败。

## 4. 验证

- 新增/更新测试：`IdentityAdminServiceTest`（11 例：物理删用户、级联清理、知识域 CRUD、自我降级、审计分页与清理、知识库异常回退）、`CitationCollectorTest`、`FileAnalysisToolScopeTest`、`DispatchAgentsToolTest`、`AdminGuardTest`。
- 全量 `mvn -o test`：**373 passed / 2 skipped**，BUILD SUCCESS。
- 浏览器（Edge headless + CDP）实测：用户 25 条 / 角色 13 个 / 知识域 8 个 / 文档 21 篇 / 记忆 12 条均可翻页；多 Agent 直答、附件、派发 worker、`agent_tool`、`sources(late=true)`、并行/串行、知识域越权拦截均通过。

