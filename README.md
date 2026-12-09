# AgentChat v2

基于 **AgentScope Java 2.0** 的多智能体对话平台。v2 是对 `AgentChat` 的重建版本：保留原有 9 个 Agent，并新增后台运维诊断 Agent（`ops`，共 10 个），RAG、附件分析、MCP、技能库、Nacos 提示词与 SSE 前端保持可用，同时把会话状态、上下文注入、多智能体编排重新收敛到 AgentScope 2.0 的官方扩展点上。

- 技术栈：Java 17、Spring Boot 3.5.0、AgentScope 2.0.5（core / harness / openai extension / rag-simple）、Milvus 3.0（知识库向量 + BM25）、Redis Stack（会话状态 / 记忆 / 文件元数据）、Nacos（可选）、MCP Java SDK
- 默认端口：`8092`
- 前端：`src/main/resources/static`（原生 ES Module，SSE 事件契约与 v1 完全一致）

## 本次更新（2026-12-09）：多 Agent 能力对齐、用户/知识域管理完善与列表分页

本次提交让 **ORCHESTRATE（多 Agent）模式与纯对话模式的“基础能力”对齐**，并补齐用户管理使用中暴露的删除、知识域、审计、分页与状态码问题。Ops 长时任务子系统见下一节。

### 1. 多 Agent（ORCHESTRATE）与纯对话对齐

- **基础能力**：orchestrator 现在拥有基础工具（天气 / 外部 API / 时间 / 文档输出 / 地图）与全部 MCP，简单问题直接回答，只有需要专业知识检索、文件分析、组网规划时才 `dispatch_agents`；orchestrator 的 `skill-names` 由空改为 `"*"`。FILE / KNOWLEDGE 工具仍保持各自 Agent 独占（不破坏既有隔离测试）。
- **附件**：ORCHESTRATE 不再因带附件强制降级为 CHAT；附件内容进入编排共享上下文，由 orchestrator 决定直答或派发。
- **worker 执行**：新增 `AgentBase.processStreaming(...)`，worker 按**会话所选模型**执行并流式回传；`dispatch_agents` 支持 `model_usage`、`agent_tool`（工具调用/结果）、`agent_error`（失败原因）、`agent_progress`（10s 心跳，避免主 Flux 空闲超时）。
- **引用**：新增 `CitationCollector` 汇总顶层 RAG 与 worker 检索结果，按 `chunkId` 去重并统一 `K` 编号；本轮结束若有新增引用会补发 `sources(late=true)`，同时写入助手消息，刷新后仍可查看。
- **并行**：会话级“并行”开关真正下发生效；`parallel=false` 时串行执行并把前序任务结果拼入下一条指令；超过 `maxAgents` 显式报错，不再静默截断。
- **安全**：`FileAnalysisTool` 的四个工具全部增加知识域校验（拒绝越权读取其它域文件）；`knowledgeOverview` 的统计按当前账号可见域计算。
- **前端**：对话内新增 Agent 执行轨迹、工具事件、错误与引用来源区块；历史消息同样渲染引用。
- **新增配置**：`agent.orchestration.worker-output-max-chars`（默认 12000）、`dispatch-heartbeat-seconds`（默认 10）。

### 2. 用户、角色与知识域管理

- **物理删除用户**：由“停用”改为真正删除，并级联清理角色关联、知识域授权、用户画像/记忆、会话与文件；禁止删除当前登录账号，保留“唯一管理员”保护。
- **知识域增删改查**：新增 `KB_DOMAIN` 注册表（标识、展示名、描述、内置标记）；管理台「用户与角色 → 知识域」可新增、改名、删除；内置 `default` 或域下仍有文档时拒绝删除；上传到新域时自动登记。
- **审计日志**：支持 `limit/offset` 分页查询（返回 `total`），并新增保留天数 + Cron 定时清理（`app.audit.retention-days` / `app.audit.cleanup-cron`）。
- **错误状态码**：`IdentityException` 统一映射为 401/403/404/409/429/503，不再被兜底异常处理器吞成 500，前端可展示具体原因。
- **切换账号**：右上角「登录 / 切换账号」先注销当前会话再进入登录页，修复已登录时被直接弹回首页、无法切换的问题。
- **管理台健壮性**：管理接口 15s / 知识域 5s 超时；知识域加载失败只提示、不阻塞用户与角色列表；失败时给出重试与登录入口。
- **并发保护**：管理员不能移除自己的管理员角色（避免把自己锁在管理台外），并给出明确提示。

### 3. 列表分页

统一分页组件 `static/js/pager.js`（`pagerHtml` / `bindPager` / `pageSlice`），各列表不再一次性渲染全部数据：

| 页面 | 分页方式 | 每页 |
| --- | --- | --- |
| 用户与角色 → 用户 | 服务端 `limit/offset/query` | 20 |
| 用户与角色 → 角色 | 前端分页 | 10 |
| 用户与角色 → 知识域 | 前端分页 | 6 |
| 用户与角色 → 审计日志 | 服务端分页 | 20 |
| 知识库 → 文档列表 | 前端分页 | 20 |
| 记忆 → 长期记忆 | 前端分页 | 10 |

- 搜索、删除当前页清空、角色/知识域增删后页码自动收敛到有效范围。
- 新增 `GET /api/admin/identity/users/{id}`，编辑/分配角色/授权时只取单个用户，不再全量拉列表。
- 修复达梦 `ROWNUM` 分页参数错误：外层上限改为 `offset + limit`，解决 `offset > 0` 时返回空列表、翻页失败的问题。

### 4. 验证

- `mvn -o test`：**373 passed / 2 skipped**（新增 `IdentityAdminServiceTest`、`CitationCollectorTest`、`FileAnalysisToolScopeTest`、`DispatchAgentsToolTest`、`AdminGuardTest` 等）。
- 浏览器实测：用户 25 条 / 角色 13 个 / 知识域 8 个 / 文档 21 篇 / 记忆 12 条均可翻页；多 Agent 直答、附件、派发 worker、`agent_tool`、`sources(late=true)`、并行与串行、知识域越权拦截均已联调通过。

## 本次更新（2026-12-06）：长时任务与故障监控处置（Ops）

本次提交新增**长时任务子系统**：用户只要在对话里说一句「帮我盯着订单服务，挂了就看看怎么回事并处理」，Agent 会落一个后台监控任务，此后由**调度器 + 探测器**持续巡检；连续失败判定为故障后，自动进入**故障诊断 → 处置规划 → 审批 → 执行 → 复验 → 报告**流水线，并把任务卡、事件卡、审批卡回写到原对话。

- **触发面与推理面分离**：巡检是纯 Java 探测（HTTP/TCP/ICMP/命令/MCP），零 token；只有判定故障时才调用一次专门的 `ops` Agent 做诊断，避免"用大模型定时轮询"的成本爆炸。
- **耐久执行**：任务、运行、步骤、检查点、事件全部落达梦；每步提交后可断点续跑，进程重启由 `OpsScheduler` 对账回收（租约 + 心跳 + 退避重试，多实例用条件更新抢占，不需要分布式锁）。
- **动作分级 R0–R4**：R0/R1 自动执行；R2 及以上默认挂起等人工审批（审批中心一键批准/拒绝），R4 只生成方案不自动执行；命令白名单 + 幂等键防重复执行。
- **任务中心页面**：侧栏 🛰️ 打开 `#/ops`，与 `#/console` 平级的全屏视图，含概览、任务、事件、审批四个 Tab、144 格探测采样带、运行详情（步骤时间线/证据/审批/事件流）、通知抽屉与深链（`#/ops/tasks/{id}`、`#/ops/incidents/{id}`）。
- **对话联动**：新增工具 `create_ops_task`、`list_ops_tasks`、`get_ops_task`、`run_ops_task_now`；工具返回后 SSE 立刻补发 `ops_card` 事件，历史消息里也有 `kind=task_card/incident_card/approval_card/report_card` 的卡片。
- **可回退**：`ops.enabled=false` 时后端不注册工具、不建表、不调度、不推送，前端入口隐藏，老功能零影响。

详细设计、使用方式、接口与运维说明见 [docs/ops-long-tasks.md](docs/ops-long-tasks.md)；本文第 10 节列出**全部工程改动清单**。

## 本次更新（2026-12-05）

本次提交加入了“动态标绘配置页 + 多形状标绘”，并补齐带孔多边形、圆/椭圆/扇形、3D 圆柱/圆锥：

- **动态配置页**：管理控制台新增 `#/admin/plot`（左侧“数字地球”），可配置样式、8 种形状、图标库和原始 JSON。
- **8 种形状**：`point`、`line`、`polygon`（支持 `holes`）、`circle`、`ellipse`、`sector`、`cylinder`、`cone`。
- **样式与后端解耦**：后端只下发语义 `style` 和几何/尺寸；颜色、图标、线宽、虚线、图例由 `earth-ui/public/plot-styles.json` 决定。
- **协议升级**：`MapCommand.protocol = agentchat.plot/v2`；旧 v1 命令继续兼容。
- **动态工具**：新增 `map_styles`，模型可在标绘前查询当前可用样式、形状和提示词。
- **配置持久化与热更新**：配置保存到外部 `plot-config/plot-styles.json`；保存后通过 BroadcastChannel 让地球窗口热重载，无需重启 Java、无需重新构建前端。
- **图标库**：支持上传 PNG/JPG/WebP/SVG，或把图片放到外部 `plot-images/` 后用 `/plot-images/xxx.png` 引用。
- **3D/2D**：3D 使用 Cesium 原生几何；2D 把圆/椭圆/扇形转 Polygon，圆柱/圆锥按 `shapes.fallback2d` 画底面投影或跳过；带孔面在 3D/2D 均真实挖空。
- **测试与构建**：`mvn test` 313 个测试通过（2 skipped）；`earth-ui npm run build` 通过。

详细协议、字段和配置说明见 [docs/plot-protocol.md](docs/plot-protocol.md)；地球窗口/部署见 [docs/digital-earth.md](docs/digital-earth.md)。

同一次提交还包含以下同期改动：

- **多 Agent 编排增强**：`DispatchAgentsTool` 改为流式执行 worker，把 `agent_tool`、token 用量、引用实时回传主 SSE；支持会话级模型变体、执行期心跳（避免空闲超时）、worker 输出上限和顺序模式前序结果传递。
- **编排引用合并**：新增 `CitationCollector`，worker 产生的引用在收尾时合并并补发一次 `sources`，保证正文 `[K#]` 与最终来源一致。
- **知识库低算力适配**：Embedding 改为按条数/token 双约束分批、并发闸门、可读错误与二分降级；上传改为异步入库队列与进度回写；Rerank 支持内网 flat 请求体/无鉴权；详见 [docs/CHANGELOG-2026-12.md](docs/CHANGELOG-2026-12.md)。
- **编排附件上下文**：附件文本进入 orchestrator 与 worker 的共享上下文，编排模式不再因附件降级直答。

## 1. 与 v1 的关键差异

| 主题 | v1 | v2 |
| --- | --- | --- |
| 身份键 | `userId = sessionId = conversationId` | 真实 `userId` + `conversationId` 分离 |
| 会话状态 | 三个 Agent 共用一个 `agent_state` | 每个 Agent 独立 `AgentStateStore`，key 含 `agentId` |
| 动态上下文 | 拼进 system prompt | `onReasoning` 以 USER 消息注入，system prompt 保持静态 |
| 多智能体编排 | Java 解析计划 JSON / 计划文件 / 关键词 | 模型通过 `dispatch_agents` 工具显式派发 |
| 停止生成 | 只释放 SSE 订阅 | 先 `interrupt(userId, sessionId)`，再释放 |
| 记忆 | 自建 Redis 偏好，框架记忆流水线空转 | 官方 `MEMORY.md` 流水线 + Redis 结构化偏好（混合） |
| MCP | 自管 Toolkit，连接后全量重建 Agent | 沿用管理面，注册收敛到统一 Toolkit 生命周期 |
| 计划模式 | 提示词要求输出 JSON 计划 | 计划模式可选，仅 orchestrator 开启 |

## 2. 快速启动

前置：JDK 17、Maven 3.9+、Milvus 3.0（默认 `http://127.0.0.1:19530`）、Redis Stack（会话状态与记忆；知识库检索已不再使用 RediSearch）、可选 Nacos。

> **必须用 UTF-8 启动 JVM**：Milvus Java SDK 依赖 JVM 默认字符集编码查询串，中文 Windows 上默认 GBK 会让 BM25 中文检索报
> `string data must be utf8 format` 并长时间重试。启动参数要带 `-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8`，
> 应用启动时 `EncodingGuard` 会在字符集不对时打印 ERROR 提示。

```bash
# 1) 配置模型（也可直接改 application.yml）
export AI_API_KEY=sk-xxx
export AI_BASE_URL=https://api.deepseek.com
export AI_CHAT_MODEL=deepseek-v4-pro

# 2) 构建
mvn -DskipTests package

# 3) 运行（UTF-8 参数不可省）
java -Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8 -jar target/agentchat-v2-2.1.0.jar
# 或
mvn spring-boot:run -Dspring-boot.run.jvmArguments="-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8"
```

生产/内网部署用 `deploy/agentchat.sh start` 或 `deploy/agentchat.ps1 start`，`JAVA_OPTS` 已在 `env.conf.example` 里带上 UTF-8 参数。

健康检查：

```bash
curl http://127.0.0.1:8092/api/health
# {"status":"up","redis":"up","redisSearch":"up","milvus":"up","vectorStore":"milvus","model":"configured","nacos":"up","agents":10}
```

其中 `redisSearch` 现在表示“知识库检索可用”（由 Milvus 状态推导，字段名保留以兼容旧前端），`milvus` 是 Milvus 连通性，`vectorStore` 标明当前检索后端。

浏览器打开 `http://127.0.0.1:8092/`。

## 3. 目录结构

```
src/main/java/com/cetc28/
├── AgentChatApplication.java        # 启动类
├── agentchat/
│   ├── base/                        # AgentBase + 9 个对话 Agent + ops 诊断 Agent + AgentRegistry
│   ├── state/                       # 每 Agent 独立的 Redis AgentStateStore
│   ├── middleware/                  # ContextInjectionMiddleware（USER 消息注入）
│   └── orchestration/               # dispatch_agents 工具与编排服务
├── chat/                            # 会话、SSE、附件、导出、Redis 会话存储
├── config/                          # 模型、Redis、Nacos、Agent 装配
├── mcp/                             # MCP 连接管理与工具适配
├── memory/                          # Redis 用户偏好（与官方 MEMORY.md 并存）
├── ops/                             # 长时任务：领域模型、探测、判定、耐久引擎、调度、审批、动作、通知
│   ├── domain/                      # Task/Run/RunStep/Incident/Approval/ActionLog/Notification/EventRecord + 枚举
│   ├── probe/                       # ProbeAdapter 与 http/tcp/icmp/command/mcp/mock 实现
│   ├── action/                      # OpsAction 与 logCollect/restartService/http/mcp/notify/manual
│   ├── service/                     # OpsStore、OpsRunEngine、VerdictEngine、SafetyPolicy、ActionService…
│   ├── scheduler/                   # OpsScheduler（@Scheduled 扫描、租约、对账）
│   ├── tool/                        # 对话侧工具 create_ops_task / list_ops_task…
│   └── controller/                  # OpsController（/api/ops/**，含两个 SSE 端点）
├── rag/                             # 多格式解析、父子分块、Milvus 双集合、混合检索、rerank、引用构建
├── skill/                           # 本地 / Nacos / 组合技能仓库
├── tool/                            # 业务工具（知识检索、组网、文件、天气等）
└── workflow/                        # 固定流水线，作为 run_workflow 工具暴露
```

除 Java 包外，长时任务还涉及：

| 路径 | 作用 |
| --- | --- |
| `src/main/resources/db/ops-schema.sql` | `OPS_*` 九张表与索引（达梦，启动时由 `DmSchemaInitializer` 幂等执行） |
| `src/main/resources/prompts/ops.txt` | 诊断 Agent 提示词（只输出 JSON 契约） |
| `src/main/resources/static/js/ops.js` | 任务中心前端（hash 路由、概览/任务/事件/审批、探测带、通知抽屉） |
| `src/main/resources/static/css/ops.css` | 任务中心与对话卡片的样式（含暗色/移动端） |

## 4. 核心设计

### 4.1 身份与会话状态

- 所有 Agent 调用显式传入 `(userId, sessionId)`，`sessionId` 使用 `conversationId`；`userId` 来自请求上下文，空值回退 `anonymous`。
- `userId` 由登录态决定：本地登录 / 大系统 SSO 令牌 / 受信网关头 / 匿名 `dsh_uid`，详见 [docs/user-management.md](docs/user-management.md)。
- 每个 Agent 在构建时通过 `AgentStateStoreFactory.create(agentId)` 获得独立 store，key 形如：
  `agentchat:v2:agentstate:{agentId}:{userId}:{sessionId}:agent_state`
- 因此同一会话切换 `chat` / `deep` / `orchestrator` 不会互相覆盖历史；同一用户的不同会话也彼此隔离。
- 工作区由官方 `WorkspaceManager` 按 `userId` 命名空间隔离：
  `.agentscope/workspace/{userId}/agents/{AgentName}/...`

### 4.2 上下文注入

`ContextInjectionMiddleware` 实现 `HarnessRuntimeMiddleware`，在 `onReasoning` 阶段：

1. 读取 `RuntimeContext` 中的 `agentContext`（RAG 片段、附件摘要、用户偏好）；
2. 生成一条带 `injectedContext=true` 元数据的 USER 消息；
3. 插入到**最后一条 USER 消息之前**，再交给下游 `ReasoningInput`。

system prompt 只保留角色、规则、工具说明等静态内容，不再随轮次变化，从而保证前缀缓存与 compaction 的稳定性。注入预算由 `app.context.*` 控制：

```yaml
app:
  context:
    knowledge-max-chars: 6000
    attachment-max-chars: 12000
    profile-max-chars: 1500
```

### 4.3 记忆

两层并存：

- **Agent 记忆（官方流水线）**：`MemoryConfig` 开启，`FlushTrigger.throttled(10m)` 节流；每次 flush 追加到 `MEMORY.md` / 当日 `memory/YYYY-MM-DD.md`，并 offload 会话日志；`memory_*` 与 `session_search` 工具可用，`WorkspaceContextMiddleware` 会在预算内加载 `MEMORY.md`。
- **用户偏好（应用层）**：`UserMemoryService` 继续使用 Redis HASH `mem:{userId}:pref`，由 `ChatService` 抽取并作为上下文注入，供 UI 的“记忆”管理页使用。

worker Agent 关闭记忆流水线与工作区上下文，避免每个子任务都触发 flush。

### 4.4 多智能体编排

`OrchestratorAgent` 的工具组包含基础工具（天气、外部 API、时间、文档输出、地图）、全部已连接的 MCP 工具，以及编排专用的 `dispatch_agents`。简单问题、基础工具与 MCP 调用由 orchestrator 直接完成；只有需要知识检索、文件分析、组网规划等专属能力时才派给子 Agent：

```json
{
  "parallel": true,
  "tasks": [
    {"agentId": "basic-info", "instruction": "查询北京今天天气，输出温度/湿度/空气质量"},
    {"agentId": "network-planning", "instruction": "为 2000 终端园区给出组网建议"}
  ]
}
```

`DispatchAgentsTool` 从 `RuntimeContext` 取出 `userId` / `sessionId` / 共享上下文 / 会话模型 / 并行开关 / 引用收集器，按 `agent.orchestration.parallel-max-agents` 并发（或按 `parallel=false` 串行，并把前序结果拼进下一条指令）调用子 Agent 的流式入口 `processStreaming(instruction, userId, sessionId, sharedContext, ...)`，把各子 Agent 的结果聚合为 JSON 作为工具结果返回，由模型完成最终综合。子 Agent 的流式事件通过 `RunEventSink` 合并进同一条 SSE：`agent_start` / `agent_result` / `agent_error`、工具进度 `agent_tool`、心跳 `agent_progress`，`model_usage` 带 `agentId/agentName`。子 Agent 检索到的引用通过 `CitationCollector` 回传，收尾时以 `sources(late=true)` 补发并持久化。

超过 `parallel-max-agents` 的调度会显式报错，不会静默截断；超时或异常时调用 `agent.interrupt(userId, sessionId)`，避免后台继续消耗 token。

### 4.5 停止与重新生成

- `POST /api/chat/stop`：先对全部启用 Agent 执行 `interrupt(run.userId, run.conversationId)`，再释放 SSE 并落库 `cancelled`。
- 重新生成：UI 截断到指定消息后重新发起；会话状态按 `(agentId, userId, conversationId)` 独立存放，不会把已删除轮次继续喂给模型（如需彻底重置，可删除该会话的 `agentstate:*` key）。

### 4.6 知识库 RAG（Milvus + AgentScope rag-simple）

检索后端由 Redis Stack（RediSearch）切换为 **Milvus 3.0**，并在其上用 AgentScope 框架自带的 RAG 能力：

- **向量写入/检索**：`SimpleKnowledge` + 框架 `MilvusStore`（`io.agentscope.core.rag.store.MilvusStore`，集合 `rag_dense_v1`）。
- **BM25 词法召回**：框架 `MilvusStore` 的 schema 不能加稀疏字段，因此另建集合 `rag_bm25_v1`，用 Milvus 3.0 的 `FunctionType.BM25` + `SPARSE_INVERTED_INDEX` 自动生成稀疏向量，查询用 `EmbeddedText`，中文分词 `analyzer_params = {"type": "chinese"}`（jieba）。
- **融合**：两路各取 `retrieve.candidate-limit`，应用层加权 RRF（`rrf-k` / `dense-weight` / `bm25-weight`），先按 `max-per-doc` 限每文件条数，再取 `top-k`。
- **父子块**：子块（约 `chunk.target-chars` 字）入向量库，检索命中后注入同章节拼成的父块（`chunk.parent-max-chars`），提升答案完整性。
- **解析**：PDF / DOC / DOCX / PPT / PPTX / XLSX / XLS / CSV / TXT / MD / HTML / JSON 等；DOCX/PPTX 转 Markdown 标题与表格，XLSX 每 Sheet 转 Markdown 表，PDF 去页眉页脚与断词连字符。
- **可选增强**（默认关闭，按需在 `application.yml` 打开）：
  - `rag.rerank.enabled=true`：DashScope `gte-rerank-v2` 对召回结果重排（需要 `rag.rerank.api-key`）。
  - `rag.query-expansion.enabled=true`：向量分低于 `trigger-score` 时用 chat 模型改写 1–2 条查询补 BM25。
- **降级**：Milvus/embedding 任一不可用时返回空上下文并标记 `degraded`，对话不中断；SSE `sources` 事件与 `[K1]` 引用格式不变。

关键配置（`application.yml`）：

```yaml
rag:
  chunk:
    target-chars: 360        # 打包目标（软上限）
    max-chars: 400           # 打包硬上限：段落/表格行在硬上限内整段保留，超了才切
    overlap-chars: 48
    parent-max-chars: 1200
  retrieve:
    top-k: 8
    dense-candidate-limit: 200
    bm25-candidate-limit: 300
    rrf-k: 60
    dense-weight: 1.0
    bm25-weight: 0.8
    max-per-doc: 3
    min-vector-similarity: 0.15
  milvus:
    uri: http://127.0.0.1:19530
    database: default
    collection-version: v3         # 集合名后缀：换 embedding 维度/索引参数时升版本即可并存
    dense-collection: rag_dense
    bm25-collection: rag_bm25
    metric: COSINE
    analyzer: chinese
```

> 换 embedding 模型（维度变化）时：改 `rag.milvus.collection-version` 后重新上传文档，旧集合可保留回滚。
> Milvus Java SDK 版本由 `pom.xml` 的 `dependencyManagement` 固定为 3.0.13（与 Milvus 3.0.x 服务端匹配）。
> Redis 时代的 `KnowledgeIndex` / `HybridRetriever` 仅作为参考与回归对照保留在代码中，已不参与组件装配；如需旧行为请整体回退应用版本，而不是切配置开关。



与 v1 保持一致，前端无需修改：

| 事件 | 说明 |
| --- | --- |
| `meta` | 会话 id、runId、助手消息序号、模型名 |
| `sources` | 知识库引用 `[K1]` 列表 |
| `delta` | 正文增量 |
| `reasoning` | 思考增量 |
| `tool_start` / `tool_exec` / `tool_wait` / `tool_end` | 工具调用生命周期与耗时 |
| `agent_start` / `agent_result` | 子 Agent 开始/结束 |
| `map` | 地图指令（`replace` / `view` / `clear`），前端转发给独立数字地球窗口并随助手消息持久化 |
| `file_created` | 生成文件（下载/预览） |
| `usage` | token 用量 |
| `error` | 错误码与消息 |
| `done` | `assistantSeq`、`status`、`elapsedMs`、`toolsWallMs`、`toolsCount` |

### 4.7 管理控制台与知识库工作台

侧栏的 📚（知识库）与 ⚙（管理控制台）现在进入同一个**全屏控制台**，不再弹 880px 的小模态框：

- 地址栏 hash 路由 `#/admin/<section>`，section ∈ `overview` / `knowledge` / `mcp` / `skills` / `memory` / `logs` / `settings`，刷新或后退可直接落到对应页面。
- 概览页并发汇总 `/api/health`、`/api/knowledge/stats`、`/api/admin/agents`、`/api/mcp/servers`、`/api/skills`，给出运行时状态、知识库规模、Agent 清单与快捷入口。
- MCP / 技能 / 记忆 / 日志保留原有能力，改为控制台内的大画布渲染（日志支持"加载更多"与"刷新尾部"）。
- 设置页只读展示 `GET /api/knowledge/settings`（集合名、维度、融合权重、编辑上限等），并提供管理令牌（`X-Admin-Token`）的本地保存/清除。
- Esc 或"返回聊天"关闭控制台，聊天状态（会话、输入框、滚动位置）不受影响。

知识库工作台（参考 Dify 的两栏布局）：

- **上传**：按钮或整页拖拽，多文件顺序上传并显示进度；上传后用强一致读立即刷新，避免"上传成功但列表为空"的错觉。
- **文档列表**：搜索、点击切换、拖拽排序（顺序写入 `FileMeta.sortOrder`）；每项显示分段数、大小、停用数。
- **分段列表**：分页（20/50/100）、分段内搜索、拖拽重排、启用/停用、编辑后即时重嵌；停用不删除数据，只是从两个集合摘除并写入 Redis 墓碑（`knowledge:chunks:disabled`），可随时恢复。
- **文档操作**：重命名（生成新 docId，原文复制、旧元数据清理）、重新解析（用留存原文重新走解析+切块+重嵌）、原文预览、删除、检索测试（hybrid/bm25/vector 三档，展示 matchedBy 与耗时）。

新增/调整的接口（`KnowledgeController`）：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/knowledge/files/{name}/chunks?page&pageSize&q` | 分段分页视图（含停用段） |
| GET | `/api/knowledge/chunk?chunkId` | 分段详情（content + parentText） |
| POST | `/api/knowledge/chunk/update` | 编辑分段正文并重嵌该段 |
| POST | `/api/knowledge/chunk/enabled` | 启用/停用分段 |
| POST | `/api/knowledge/files/{name}/chunks/reorder` | 分段拖拽重排（整篇重建） |
| POST | `/api/knowledge/files/{name}/rename` | 重命名文档（docId 变化，历史 chunkId 失效） |
| POST | `/api/knowledge/files/{name}/reparse` | 用留存原文重新解析 |
| POST | `/api/knowledge/files/order` | 文档列表排序 |
| GET | `/api/knowledge/files/{name}/original` | 下载留存原文 |
| GET | `/api/knowledge/settings` | 只读运行配置 |
| GET | `/api/admin/agents` | Agent 清单（控制台概览用） |

新增配置：

```yaml
rag:
  storage:
    dir: ${RAG_STORAGE_DIR:data/knowledge}   # 上传原文留存目录：重新解析/原文预览依赖它
  edit:
    max-reembed-chunks: 500                  # 单次整篇重建（重排/重命名/重解析）的分段上限
    max-page-size: 100                       # 分段分页 pageSize 上限
    max-chunk-chars: 8000                    # 单段正文编辑上限
```

> 原文留存是"重新解析"和"原文预览"的前提；历史（迁移前）上传的文档没有原文，只能删除后重传。
> 知识库的 BM25 查询/检索已开 `consistencyLevel=Strong`（集合属性 + 请求级双保险），保证上传或编辑后立刻可读；代价是每次读多一次同步开销，本机实测 BM25 <50ms。
> 允许"编辑分段/停用分段"这类破坏性操作，写锁按 docId 串行，避免并发互相覆盖。

### 4.8 模型动态配置与流量监控

语言模型与 Embedding 模型不再只能改 `application.yml` 后重启：控制台的「模型」页可以增删改配置、设默认、按 Agent 绑定、应用 Embedding 并重建索引，对话页顶栏还能针对**当前会话**切换语言模型。

- **配置存储**：`ModelConfigStore` 优先读写 Redis `model:config:v1`，Redis 不可用时回退文件 `data/model-config.json`；两者都没有时用 `agentscope.model.openai.*` / `agentscope.embedding.*` 播种一条默认配置。每次写入都会递增 `version`，`ModelRuntime` 据此重建模型实例。
- **运行时解析**：所有 Agent 的模型调用都经过 `TrafficModel` 代理，每次调用时按 `agentProfiles[agentId] → defaultChat` 实时解析，因此后台改配置无需重启、也无需重建 Agent；会话级切换通过 `AgentBase.variant(profileId)` 生成并缓存一个使用固定模型的 Agent 变体。
- **按会话切换**：对话页顶栏的模型下拉把 `modelId` 放进 `/api/chat/stream` 的请求体；后端把选中的配置写进会话（`Conversation.model`）与助手消息（`ChatMessage.modelId`），未知/停用配置会回退默认模型并在 `meta` 事件里带 `modelFallbackReason`。编排模式只让 orchestrator 跟随会话模型，worker 仍按各自的 Agent 映射。
- **Embedding 应用**：切换默认 Embedding 前会先用该配置探测维度；维度变化必须勾选"同时重建索引"，此时 `collectionVersion` 自增（`v1 → v2`），新集合名随之变化，后台 `RagReindexService` 用留存原文逐篇重新解析入库，进度可在页面轮询查看（无原文的历史文档会被跳过并计入 failed）。
- **流量监控**：`TrafficModel`、`EmbeddingService`、`RagRerankService` 三个调用点统一记录 `TrafficCall`；内存保留最近 500 条 + 按天聚合，Redis HASH `model:traffic:day:{yyyyMMdd}` 保存 8 天历史。页面支持 1h/24h/7d 窗口、按配置/按类型分解、趋势柱状图与最近 50 条明细。
- **用量回传**：以前 `usage` 事件实际从不触发；现在每轮 `MODEL_CALL_END` 会累加输入/输出/缓存 token 到 `RunContext`，收尾时随 `usage` 事件与助手消息一起持久化。

新增接口：

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/models` | 对话页模型下拉（只暴露 id/name/modelName/default） |
| GET | `/api/admin/models` | 管理端完整配置（密钥脱敏）+ 集合版本/重建进度 |
| POST | `/api/admin/models/chat` | 新增或更新语言模型配置 |
| DELETE | `/api/admin/models/chat/{id}` | 删除配置（至少保留一个可用配置） |
| POST | `/api/admin/models/chat/{id}/test` | 用该配置发一次真实请求 |
| POST | `/api/admin/models/default` | 设置默认语言模型 / Embedding（`kind` + `id`） |
| POST | `/api/admin/models/agent-map` | 按 Agent 绑定语言模型 |
| POST | `/api/admin/models/embedding` | 新增或更新 Embedding 配置 |
| DELETE | `/api/admin/models/embedding/{id}` | 删除配置（当前应用的配置需先切换，且至少保留一个可用配置） |
| POST | `/api/admin/models/embedding/{id}/test` | 探测 Embedding 维度 |
| POST | `/api/admin/models/embedding/apply` | 应用为默认 Embedding，`rebuild=true` 时重建索引 |
| GET | `/api/admin/models/embedding/reindex` | 索引重建进度 |
| GET | `/api/admin/models/traffic?window=1h\|24h\|7d` | 流量聚合 |
| POST | `/api/admin/models/traffic/reset` | 清空流量统计 |

新增配置：

```yaml
agentchat:
  model:
    config-file: data/model-config.json   # 模型配置的本地兜底文件
```

> 模型配置里的密钥在接口返回时一律脱敏为 `sk-****`，前端回传 `****` 或空值表示"沿用原密钥"。
> 切换 Embedding 并重建索引期间，检索仍可工作：新集合是空的，旧集合保留到新集合写完为止；重建完成后旧集合不再被引用，可手工清理。

### 4.9 大知识库检索精度优化

当分段规模到百万/千万级时，单靠"取前 40 条 + 阈值过滤"会明显掉精度。检索链路已改成 **双路大候选 → 加权 RRF → 精排 → 后置过滤 → 多样性选择** 的漏斗：

- **候选集**：稠密与 BM25 各取 `dense-candidate-limit=200` / `bm25-candidate-limit=300`（`candidate-limit=40` 只作兜底）；`min-vector-similarity` 默认后置（`similarity-filter: post`），避免在召回阶段误杀语义相近但余弦偏低的片段。
- **精排**：`rerank.enabled=true`，最多对 `max-candidates=200` 条分批评分（`batch-size=50`，DashScope `gte-rerank-v2`），`top-n=100`；`rag.rerank.api-key` 留空时自动沿用默认 Embedding 配置里的 DashScope key；无 key、超时或响应异常会原样保留融合分数并在 `degradedReason` 里说明。
- **多样性**：精排后由 `RagSelector` 做内容哈希去重、同标题 ≤ `max-per-heading=2`、同文档 ≤ `max-per-doc=3`，再截断到 `top-k=8`。
- **索引**：稠密集合首次创建时用原生 SDK 预建 HNSW 索引（`m=32 / efConstruction=200 / efSearch=128`，见 `rag.milvus.index`），`dense-mode: auto` 时优先走原生检索（自带 `payload["domain"]` 过滤），失败自动回退框架 `SimpleKnowledge` 路径。改动索引参数或 Embedding 维度时把 `collection-version` 升一档（当前 `v3`），`ModelConfigStore` 会采纳更大的版本号并触发重建。
- **域隔离**：文档可带 `domain`（上传参数 `domain`，默认 `default`），BM25 集合有 `domain` 字段、稠密集合写进 payload，检索可只查某个域；工作台提供域筛选与域徽章，上传时可指定域。
- **可观测**：`GET /api/knowledge/diagnostics?q=...&mode=hybrid&topK=8&domain=...` 返回密集路/BM25/融合/精排/选择各阶段条数、耗时与阶段内前 10 条明细，用于定位"召回不到"还是"排不上去"。

新增/变更配置：

```yaml
rag:
  retrieve:
    top-k: 8
    dense-candidate-limit: 200
    bm25-candidate-limit: 300
    max-per-doc: 3
    max-per-heading: 2
    dedupe: true
    similarity-filter: post        # pre：召回阶段下推相似度阈值；post：精排后过滤
    min-vector-similarity: 0.15
  rerank:
    enabled: true
    top-n: 100
    max-candidates: 200
    batch-size: 50
    timeout-ms: 3000
  milvus:
    dense-mode: auto               # auto | native | framework
    index:
      type: HNSW
      m: 32
      ef-construction: 200
      ef-search: 128
```

评测有两个入口：

```bash
# 单文档回归（12 题，关键词命中）
mvn test -Dtest=RagEvalTest -Drag.eval=true

# 多格式数据集（3 域 × 6 格式 = 18 文件，120 题；语料由 scripts/gen_rag_eval.py 生成）
mvn test -Dtest=RagEvalDatasetTest -Drag.eval=true
```

`RagEvalDatasetTest` 会打印每个域的 `Recall@6 / Recall@20 / MRR@6 / nDCG@10`，阈值可用 `-Drag.eval.recall6=0.85` 等系统属性覆盖；两个评测都要求 Milvus 与 Embedding 服务可用，默认不参与常规 `mvn test`。

当前基线（120 题，集合 v3）：`Recall@6=0.958`、`Recall@20=0.983`、`MRR@6=0.801`、`nDCG@10=0.847`，
检索耗时 avg=361ms / p95=517ms（含精排）；分域指标与已知短板见 [docs/rag-baseline.md](docs/rag-baseline.md)。

### 4.10 多格式解析与切片

解析与切片是两段式：先把各格式统一转成"带标题层级的 Markdown 文本"，再按语义块切分。目标是**Word 不切断段落与句子、Excel 不切断行、其他格式不切断语句**。

**解析层**（`DocumentTextExtractor`）：

- `.docx`：按 `getBodyElements()` 顺序遍历，段落按样式转 Markdown 标题（`HeadingN`/`标题 N` → `#`，最多 6 级），表格整表转 Markdown；**相邻段落用空行（`\n\n`）分隔**，保证段落能被识别为独立语义块。
- `.xlsx/.xls`：每个 Sheet 输出 `## Sheet: 名称` + 整表 Markdown（首行表头、`|` 转义、跳过全空行、超 `max-excel-rows` 行截断）；单个单元格超过 `max-excel-cell-chars` 时截断并加 `…`，避免一格撑爆整块。
- `.pptx/.ppt`、`.pdf`：按页输出 `## 第 N 页` / `=== 第 N 页 ===`，PDF 额外去页眉页脚、断词连字符与连续空行。
- `.rtf/.odt/.ods/.odp/.epub/.eml/.msg/.wps/.et/.dps`：复用 AgentScope `TikaReader` 解析（`tika-parsers-standard-package` 随 `agentscope-extensions-rag-simple` 传递引入，无需新增依赖）。现有格式解析失败时也会回退 Tika 兜底，`chat.files.tika-fallback=false` 可关闭。
- 文本类（`.txt/.md/.csv/.json/.html` 等）按 BOM → UTF-8 → GB18030 顺序解码，HTML/XML 去标签。

**切片层**（`DocumentChunker`，仍为自研实现）：

- 块模型：HEADING / PARAGRAPH / LIST / CODE / TABLE / SEPARATOR。标题行独立成块并推进 `headingPath`；连续 `|` 行合成一张表；代码围栏内按行处理。
- 打包：`hard = max(target-chars, max-chars)`。**块长不超过 hard 时绝不切分**——整段段落、整行表格都会完整保留；只有超过 hard 才切。
- 切分点：优先在前向 `[hard, hard+min(80, hard/4)]` 找换行或句末标点（`。！？；!?;`），找不到再向后找，最后才硬切并告警。分片之间不叠加 overlap，避免重复内容。
- 表格：超长表格按行分片，**每一片都重复表头与分隔行**；单行超预算时按未转义 `|` 拆单元格重建多行，单元格文本零丢失；缺少 `|---|` 分隔行时自动补。
- 父子块：同一 `headingPath` 的连续子块拼成父块（`parent-max-chars=1200`），截断时用 `truncateAtBoundary` 落在行/句边界，不再切在句子中间。
- 预算校验：启动时若 `max-chars + 120` 超过 Embedding 的 `max-tokens - 60`，`KnowledgeBaseService` 会打印告警，提示换更大上下文的 Embedding 模型或调小 `max-chars`。

切片质量由三组测试守护：`DocumentChunkerTest`（段落整段保留、长段落句末切分、表格每片带表头）、`DocumentTextExtractorTest`（docx 段落空行、单元格截断、Tika 兜底）、`ChunkingQualityTest`（18 个多格式真实语料上的四条契约）。

涉及配置：

```yaml
rag:
  chunk:
    max-chars: 400                    # 打包硬上限（RAG_CHUNK_MAX_CHARS）
chat:
  files:
    max-excel-cell-chars: 1000        # 单单元格字符上限
    tika-fallback: true               # 现有解析器失败时回退 TikaReader
```

> 注意：Milvus BM25 中文检索依赖 JVM 默认字符集，因此 `pom.xml` 的 surefire 已固定 `-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8`；本地/容器启动应用时同样要带上这两个参数（`EncodingGuard` 会在启动时告警）。

### 4.11 Embedding 压力治理、异步入库与 Rerank 内网适配

低算力内网 embedding（bge-m3 等）最常见的事故是「一次上传把整篇文档的所有块塞进一个请求」：5000 块的文档会在单请求里压入约 200 万 token，服务端算不完，30s 读超时后连接被网关改写为 `application/octet-stream`，前端只看到一句类型转换错误，随后逐条重试又把服务打满。

**Embedding 分批引擎**（`EmbeddingService`）：

- 分批：按「条数 + 估算 token」双约束切批（默认 8 条 / 4096 token），`plan()` 保证单条超预算时也至少成一批。
- 闸门：全局 `Semaphore` 限制在途请求数（默认 1）；查询侧（`embed(String)`）优先于入库批量，批量在拿许可前会让行最多 5s。
- 重试：只有 5xx / 408 / 429 / 网络异常按指数退避重试（默认 2 次，退避 500ms 起）；4xx 与「响应非 JSON」视为不可重试，立即失败。
- 拆批：整批最终失败且 `split-on-failure=true` 时二分递归（深度 ≤3），定位坏块并保住其它块。
- 超时分离：入库批量走长读超时（默认 120s），查询单条走短超时（默认 30s）。
- 可读错误：响应按字节读取后自行解析，非 2xx 或非 JSON 时给出 `HTTP xxx（Content-Type=...，请求 N 条）；前 300 字：...`，不再抛类型转换异常。

**异步入库队列**（`KnowledgeIngestService`）：

- `POST /api/knowledge/upload` 只做轻校验（格式、空文件、embedding 可用、同名在途），随后 `markProcessing` 并入队立即返回 `async:true`；解析、切块、向量化在单线程 worker（`knowledge-ingest`）里串行执行。
- 状态写入 `FileMeta.status/progress/error`：`PROCESSING`（进度 1–99）→ `READY` 或 `FAILED`；工作台按状态显示进度条、失败原因与「重试」按钮。
- 失败重试走 `POST /api/knowledge/files/{filename}/retry`，用 `data/knowledge` 里保存的原文重新入库；没有原文时提示重新上传。
- 同一文件名在途时会拒绝重复提交；队列满（默认 50）时立即失败并把原因写进元数据，不会静默丢文件。
- `rag.ingest.async=false` 可退回同步上传（旧行为，便于脚本/测试）。

**Rerank 内网适配**（`RagRerankService`）：

- `base-url` 是唯一必填项；`api-key` 为空时不发送 `Authorization`，直连无鉴权的内网 rerank。
- `body-style: flat` 发送平铺请求 `{"model","query","documents","top_n"}`（适配 `/v1/rerank` 网关）；`dashscope` 保留旧嵌套结构。
- 响应先读根级 `results[]`，再回退 `output.results[]`；分数优先 `relevance_score`，缺失时回退 `score`。
- 5xx / 429 / 超时按 `retries` 重试；失败批次保留原分数，全部失败时整次检索按「未精排」降级并在 `degraded` 里给出原因。

涉及配置：

```yaml
rag:
  embed:
    batch-size: 8                     # 单请求条数上限
    max-tokens-per-request: 4096      # 单请求估算 token 上限
    max-concurrent: 1                 # 全局在途请求数
    throttle-ms: 100                  # 批间等待
    connect-timeout-ms: 10000
    read-timeout-ms: 120000           # 入库批量读超时
    query-timeout-ms: 30000           # 查询单条读超时
    retries: 2
    retry-backoff-ms: 500
    split-on-failure: true
  ingest:
    async: true                       # 关闭则同步上传
    queue-capacity: 50
  rerank:
    base-url: http://<内网host>:<port>/v1/rerank   # 完整路径；为空则跳过精排
    api-key: ""                       # 内网无鉴权时留空
    body-style: flat                  # flat | dashscope
    model: BAAI/bge-reranker-v2-m3
    batch-size: 20
    timeout-ms: 5000
    retries: 2
```

对应管理接口：`GET /api/knowledge/ingest`（队列快照）、`POST /api/knowledge/files/{filename}/retry`（原文重试）；设置页展示 `异步入库 / 队列容量 / Embedding 批大小 / 单批 token / 并发 / 读超时 / Rerank 模型 / 请求格式 / 地址是否配置`。

## 5. 用户体系：账号、SSO、角色与知识权限

内嵌到大系统作为子页面时，`UserContextFilter` 按「会话 Cookie → Bearer → SSO 令牌 → 受信网关头 → 匿名」的顺序解析身份，
登录后无需二次登录；`userId` 一旦变化，会话、记忆、AgentState、workspace 自动切换到该用户的数据。

- **账号与角色**：达梦 `DBTXZNT` 的 `AUTH_USER/AUTH_ROLE/AUTH_USER_ROLE`，管理台「用户与角色」可视化增删改；
  本地密码 PBKDF2 加盐存储，改密/停用/删除会立即吊销旧会话。
- **大系统免登录**：HMAC-SHA256 签名令牌（`?sso=` / `X-SSO-Token` / iframe postMessage），
  或由受信网关注入 `X-Auth-User` 等请求头；令牌格式与接入示例见文档。
- **知识库按角色/用户授权**：`AUTH_KB_GRANT` 存「主体 → 知识域」，用户可见域 = 直接授权 ∪ 角色授权；
  自动 RAG（`ChatService`）与 Agent 主动检索（`KnowledgeSearchTool`）都在 Milvus 过滤条件里带 `domain in [...]`，
  越权域在上传、列表、检索、引用回读四处统一拦截。
- **知识域管理**：`KB_DOMAIN` 注册域标识、展示名与描述，管理台「用户与角色 → 知识域」可新增/改名/删除
  （域下仍有文档或内置 `default` 时拒绝删除），上传文档到新域会自动登记。
- **画像与记忆**：`USR_PROFILE` + Redis 记忆，按轮次沉淀常用模式/模型/关注主题，注入到对话上下文最前面；
  「我的画像」页可查看并删除主题/记忆。
- **界面隔离**：浏览器 localStorage 键按 `agentchat.u:<userId>:*` 分键，地球窗口名与 `chatId` 按用户生成，
  退出登录时清空对话 DOM、附件与地球会话并广播 `clear`。

存储分工：身份/角色/授权/画像/审计 → 达梦；会话令牌、登录失败计数、会话与记忆缓存 → Redis。

完整设计、建表脚本、API、SSO 接入代码与验收清单见 [docs/user-management.md](docs/user-management.md)。
本地联调可用 `scripts/gen-sso-token.ps1` 生成签名令牌。

## 6. 主要配置


```yaml
spring:
  datasource:
    url: jdbc:dm://127.0.0.1:5236?schema=DBTXZNT
    username: DBTXZNT
    password: SYSDBAsysdba23
app:
  state:
    prefix: "agentchat:v2:"        # 与 v1 数据隔离
  sse:
    timeout-seconds: 120
  memory:
    extract-enabled: true
  auth:
    anonymous:
      enabled: true               # 接入大系统后建议 false
    sso:
      shared-secret: ""           # 生产用 SSO_SHARED_SECRET
  knowledge:
    default-read-domains: default
    deny-all-when-unassigned: false
  embed:
    allowed-origins: ""           # 例：https://erp.example.com

agent:
  harness:
    workspace-enabled: true
    memory-enabled: true
    plan-mode-enabled: true
    max-iters: 12
  orchestration:
    parallel-max-agents: 6
    parallel-worker-timeout-seconds: 300
    worker-output-max-chars: 12000
    dispatch-heartbeat-seconds: 10
  permission:
    mode: BYPASS                   # BYPASS / DEFAULT / STRICT

ops:                               # 长时任务与故障监控处置，详见 docs/ops-long-tasks.md
  enabled: true                    # 总开关；false 时不建表/不注册工具/不调度/不推送
  scheduler:
    tick-ms: 15000                 # 调度扫描间隔
    lease-seconds: 180             # 运行心跳超时视为进程死亡，回收重试
    max-concurrent-tasks: 8
  probe:
    default-timeout-ms: 3000
    consecutive-failures: 3        # 连续失败 N 次才判故障
    recovery-successes: 2          # 连续成功 N 次才判恢复
    command-allowlist: systemctl,docker,ping,curl,kubectl,journalctl
  agent:
    timeout-seconds: 180           # 单次诊断 LLM 调用超时
  actions:
    require-approval-level: R2     # 该级别及以上必须人工审批
    approval-ttl-minutes: 30
    command-allowlist: systemctl,docker,curl
  notify:
    max-per-day: 100
```

模型、Redis、Nacos、MCP、RAG、上传目录等沿用 v1 的配置键，见 `application.yml` 注释。`ops.*` 全部可用环境变量覆盖（如 `OPS_ENABLED=false`）。

### Nacos 提示词兼容

`NacosPromptManager` 仍按 `Nacos → 本地 prompts/{agentId}.txt → 硬编码` 的顺序加载。v2 对 orchestrator 增加能力校验：远端模板若不含 `dispatch_agents`（v1 的“只输出 JSON 计划”版本），会记录 warning 并回退本地 `prompts/orchestrator.txt`，避免旧提示词让编排失效。建议同时在 Nacos 控制台更新 `orchestrator.json`。

## 7. 数字地球（Cesium 3D / OpenLayers 2D）

数字地球已从问答页左侧拆成**独立窗口**，适合双屏：左屏放地球，右屏放对话。智能体回答地点/区域/路线类问题时自动上图；地球窗口可由问答页顶栏地球按钮打开，也可直接访问 `/earth/index.html`。详见 [docs/digital-earth.md](docs/digital-earth.md)。

- **前端**：Vue 2 子应用在 `earth-ui/`，构建到 `src/main/resources/static/earth/`，作为独立页面打开；主页面仍是原生 ES Module，不迁移框架，聊天区恢复全宽。
- **跨窗口联动**：问答页 `js/map-bridge.js` 与地球窗口用同源 `BroadcastChannel('agentchat-earth-v1')` 通信；窗口带 `?chatId=`，通过 `hello/sync` 补齐当前标注；关闭后重开、刷新问答页都能重新对齐。要求同一浏览器同一 origin/profile。
- **3D/2D 自动切换**：地球窗口不再有 3D/2D 按钮。3D 滚轮放大到相机高度 ≤ `autoSwitch.to2dHeight`（默认 1.5M 米）自动切 2D；2D 滚轮缩小到层级 ≤ `autoSwitch.to3dZoom`（默认 3.5）自动切回 3D；中间留滞回区，程序化 `fit` 不触发。阈值在 `earth/config.js` 可改。
- **SDK 外置**：Cesium 的 `Build/Cesium/*` 放到 `map-assets/cesium/`，OpenLayers v6.15.1 的 `ol.js`/`ol.css` 放到 `map-assets/ol/`；通过 `app.map.assets-dir`（默认 `./map-assets`）提供，不打进 jar。当前工作区已放入 Cesium 1.95.0、OL 6.15.1 单文件包，便于本机直接验收。
- **后端**：`map_render` / `map_view` / `map_clear` / `map_styles` 工具；工具经 `RuntimeContext` 取 `conversationId`，用 `RunRegistry` 找到当前 SSE 并推送 `map` 事件，Multi Agent worker 同样生效。后端只下发语义 `style` 与几何，不下发颜色/图标/线宽/图例文案；线要素可直接写 `cities` 由后端解析。
- **形状**：协议 `agentchat.plot/v2` 支持点、线、面、带孔面、圆、椭圆、扇形、圆柱、圆锥；3D 用 Cesium 原生几何，2D 把圆/椭圆/扇形转 Polygon，圆柱/圆锥按 `shapes.fallback2d` 画底面投影或跳过。尺寸可省略，前端按 `shapes.defaults` 补默认；高度/航向可选。
- **动态配置页**：管理控制台 `#/admin/plot`（左侧“数字地球”）可编辑样式、8 种形状的启用/维度/默认尺寸、图标库和原始 JSON；保存走 `PUT /api/admin/plot/config`（`version` 乐观锁），写入外部 `plot-config/plot-styles.json`，并通过 BroadcastChannel 让已打开的地球窗口热重载，无需重启 Java 或重建前端。远程管理接口需 `X-Admin-Token`。
- **标绘样式可扩展**：外观集中在 `earth-ui/public/plot-styles.json` 与 `public/plot-icons/`；改颜色、线型、图标、图例文案只改前端文件，后端不需要加白名单。内网已有图片可放到 jar 外部的 `./plot-images/`（`PLOT_IMAGES_DIR` 可改），通过 `/plot-images/xxx.png` 引用；也支持完整 URL、根路径和 `data:`。新增样式、继承、别名与校验见 [docs/plot-protocol.md](docs/plot-protocol.md)。
- **历史回放**：`ChatMessage.mapCommands` 持久化本轮地图命令；打开历史会话时回放最后一条带命令的助手消息，并同步到已打开的地球窗口。
- **离线底图**：默认用 `map-assets/basemap/natural-earth-ii/` 的 z0–z5 瓦片（Natural Earth 1:50m，公共领域），不依赖 Cesium Ion；留空 `basemap.baseUrl` 时回退 Cesium 自带瓦片，也可在 `earth/config.js` 切换内网 XYZ/单张影像。
- **运行期**：Win7 使用 Chrome/Edge 109（不支持 IE11）；Linux 无特殊要求。运行期不需要 Node，只有修改 `earth-ui/` 后重新构建时需要（建议 Node 16）。独立窗口被浏览器拦截时需允许本站弹窗，或手动打开 `/earth/index.html`。

```bash
# 仅在修改 earth-ui 后需要
cd earth-ui && npm ci && npm run build
```

Nginx 必须对 `/api/chat/stream` 关闭 `proxy_buffering`，否则 `map` 事件会被缓冲；CSP 需允许 `worker-src 'self' blob:`。

## 8. 测试

```bash
mvn test          # 单元测试（含状态隔离、注入、编排、SSE 映射、RAG、MCP 适配、地图等）
mvn verify        # 打包 + 测试
```

当前基线：**362 个测试通过（2 skipped，含需要 `-Drag.eval=true` 才运行的 RAG 评测）**，其中地图/标绘相关 28 个、长时任务（ops）相关 49 个（`OpsCronTest`、`JsonExtractorTest`、`TaskSpecFactoryTest`、`SafetyPolicyTest`、`VerdictEngineTest`、`OpsEnumsTest`、`OpsJsonTest`、`ActionServiceTest`、`ProbingServiceTest`）。
surefire 已固定 `-Dfile.encoding=UTF-8 -Dsun.jnu.encoding=UTF-8`：Milvus BM25 中文检索依赖 JVM 默认字符集，测试 JVM 与生产 JVM 必须一致。

## 9. 已知限制

- 记忆 consolidation 默认 30 分钟一次，会额外调用模型；可通过 `MemoryConfig.consolidationMinGap` 调整。
- MCP 服务连接变化仍会触发 Agent 快照重建（在途请求使用旧快照，完成后关闭）。
- 计划模式仅 orchestrator 启用，计划文件位于用户工作区 `plans/PLAN.md`。
- `reasoning` 事件的粒度取决于模型供应商；部分模型会把分析文本混入正文增量。
- 长时任务的自动处置默认封顶在 R1（低风险自愈），R2 及以上必须走审批；这是刻意的安全默认，需要自动重启等能力时请逐任务提高 `autoLevel` 并保留审批记录。
- 命令类动作不经 shell，只支持白名单首 token + 参数数组；复杂脚本请封装为独立命令或 MCP 工具。
- 探测并发在单进程内（`ops.scheduler.max-concurrent-tasks`），上千设备建议分片部署多实例（调度已支持条件更新抢占）。
- `ops.retention.*` 目前只定义保留口径，运行期不自动清理运行/事件数据，避免误删审计记录；建议用达梦作业定期归档。

## 10. 长时任务（Ops）工程改动清单

本节列出 2026-12-06 这次改动涉及的**全部工程文件**，便于评审、合并与回滚。功能说明见 [docs/ops-long-tasks.md](docs/ops-long-tasks.md)。

### 10.1 新增后端（`src/main/java/com/cetc28/ops/`）

| 路径 | 作用 |
| --- | --- |
| `config/OpsProperties.java` | `ops.*` 全部配置项的类型化绑定 |
| `domain/OpsEnums.java` | TaskStatus/RunStatus/RunStage/IncidentStatus/ApprovalStatus/ActionLevel/Severity/TriggerType/NotificationType |
| `domain/OpsResource.java`、`OpsTask.java`、`OpsRun.java`、`OpsRunStep.java`、`OpsIncident.java`、`OpsApproval.java`、`OpsActionLog.java`、`OpsNotification.java`、`OpsEventRecord.java` | 领域对象（Lombok） |
| `dto/TaskSpec.java`、`Diagnosis.java`、`ActionSpec.java`、`ProbeReport.java`、`ProbeSample.java`、`Verdict.java` | 跨层数据契约 |
| `probe/ProbeAdapter.java`、`HttpProbeAdapter.java`、`TcpProbeAdapter.java`、`IcmpProbeAdapter.java`、`CommandProbeAdapter.java`、`McpProbeAdapter.java`、`MockProbeAdapter.java`、`ProbeResult.java`、`ProbingService.java` | 探测适配器与采样带 |
| `action/OpsAction.java`、`ActionContext.java`、`ActionResult.java`、`LogCollectAction.java`、`RestartServiceAction.java`、`HttpAction.java`、`McpAction.java`、`NotifyAction.java`、`ManualAction.java` | 可执行动作（白名单 + 超时） |
| `service/OpsStore.java` | 达梦 JDBC 仓储（9 张表全部读写） |
| `service/OpsTaskService.java` | 任务创建/规范化/暂停/恢复/删除/下次触发 |
| `service/OpsRunEngine.java` | 运行状态机、检查点、审批挂起与恢复、通知与回写 |
| `service/VerdictEngine.java` | 连续失败/恢复判定、严重级别、去重指纹 |
| `service/SafetyPolicy.java` | 动作分级（模型声明与命令下限取高）、审批判定 |
| `service/ActionService.java` | 动作执行、幂等键、审计日志 |
| `service/OpsDiagnosisService.java` | 证据包拼装、调用 ops Agent、JSON 解析与降级 |
| `service/TaskSpecFactory.java` | 从自然语言意图生成 TaskSpec |
| `service/OpsChatContext.java` | 每轮对话注入"后台在监控什么"摘要 |
| `service/ConversationPoster.java` | 任务/事件/审批/报告卡片写回会话 |
| `service/OpsEventService.java`、`OpsLiveHub.java` | 运行事件落库与 SSE 扇出 |
| `service/NotificationService.java` | 站内通知（免打扰、每日上限） |
| `scheduler/OpsScheduler.java` | 到期扫描、租约对账、审批过期 |
| `agent/OpsAgent.java` | 诊断 Agent（`agentId=ops`，无状态 worker） |
| `tool/OpsTaskTool.java`、`OpsQueryTool.java` | 对话工具 `create_ops_task`/`list_ops_tasks`/`get_ops_task`/`run_ops_task_now` |
| `util/OpsCron.java`、`JsonExtractor.java`、`OpsId.java` | 5 段 cron、宽松 JSON 提取、ID 生成 |
| `controller/OpsController.java` | `/api/ops/**`，含运行级与用户级 SSE |

### 10.2 新增资源

| 路径 | 作用 |
| --- | --- |
| `src/main/resources/db/ops-schema.sql` | 9 张 `OPS_*` 表 + 8 个索引 |
| `src/main/resources/prompts/ops.txt` | 诊断 Agent 提示词（JSON 契约 + R0–R4 分级纪律） |
| `src/main/resources/static/css/ops.css` | 任务中心样式（含暗色与移动端） |
| `src/main/resources/static/js/ops.js` | 任务中心页面（hash 路由、概览/任务/事件/审批、SSE、通知抽屉） |
| `docs/ops-long-tasks.md` | 功能、架构、配置、API、验收、排障 |
| `src/test/java/com/cetc28/ops/**`（9 个测试类） | 49 个新增单测 |

### 10.3 修改的既有文件

| 文件 | 改动 |
| --- | --- |
| `agentchat/base/AgentBase.java` | `ToolGroup` 枚举新增 `OPS` |
| `config/AgentSystemConfig.java` | 注入 `OpsTaskTool`/`OpsQueryTool`，注册到 BASE/WITH_MCP/ORCHESTRATOR；新增 `OPS` 工具组（common + knowledgeSearch + 只读查询工具） |
| `chat/ChatMessage.java` | 新增 `kind`（默认 `text`）与 `refs`，以及 `KIND_TEXT/KIND_TASK_CARD/KIND_INCIDENT_CARD/KIND_APPROVAL_CARD` 常量 |
| `chat/ChatService.java` | 注入 `OpsChatContext`；构造上下文时注入任务摘要；`closeTool` 后补发 `ops_card` 事件（`maybeSendOpsCard`） |
| `identity/DmSchemaInitializer.java` | 启动时按 `ops.enabled` 幂等执行 `db/ops-schema.sql` |
| `resources/application.yml` | 新增 `agent.system.agents.ops` 与顶层 `ops.*` 配置块 |
| `resources/prompts/chat.txt` | 新增「长时任务与监控」行为规则（创建/查询/立即检查，不在对话里执行 R3/R4） |
| `resources/prompts/orchestrator.txt` | 新增长时任务工具选择规则（不派 worker） |
| `static/index.html` | 引入 `ops.css`；侧栏新增 `#btnOps`；新增 `#ops` 全屏容器与通知抽屉 |
| `static/js/app.js` | 启动时 `initOps()` |
| `static/js/chat.js` | 处理 `ops_card` 事件；历史消息按 `kind` 渲染卡片；新增任务/事件/审批/报告四类卡片 |
| `test/java/com/cetc28/chat/ChatServiceOutputTest.java` | 构造器新增 `OpsChatContext` mock |

### 10.4 数据库与接口变更

- 新增表：`OPS_RESOURCE`、`OPS_TASK`、`OPS_RUN`、`OPS_RUN_STEP`、`OPS_INCIDENT`、`OPS_APPROVAL`、`OPS_ACTION_LOG`、`OPS_NOTIFICATION`、`OPS_EVENT`（启动自动建表，无需手工执行；生产可先人工审阅 `ops-schema.sql`）。
- 新增 HTTP 接口前缀 `/api/ops`，完整列表见 `docs/ops-long-tasks.md` 第 7 节；均为新增，不改动既有接口。
- 新增 SSE 事件：聊天流中的 `ops_card`；独立端点 `/api/ops/stream`（通知）、`/api/ops/runs/{runId}/stream`（运行事件）。
- 新增对话工具：`create_ops_task`、`list_ops_tasks`、`get_ops_task`、`run_ops_task_now`（仅 chat/orchestrator 可见）。

### 10.5 兼容性、回退与升级

- **回退**：`ops.enabled=false` 即可完全关闭（不建表、不注册 Agent 工具、不调度、不推送、前端入口隐藏）；即使保留 `OPS_*` 表也不影响既有功能。
- **无破坏性变更**：`ChatMessage` 新字段对旧数据默认 `kind=text`；既有 SSE 事件与接口契约不变；`agent.system.agents` 九项保持不变。
- **升级步骤**：替换 jar → 启动（自动补表）→ 侧栏出现 🛰️ → 对话里说「监控 …」验证；生产建议先 `ops.enabled=false` 启动一次确认无异常，再开启。
- **依赖**：未新增任何 Maven 依赖（cron 解析、JSON 提取、任务调度均为自研轻量实现）。

### 10.6 验证记录

- `mvn -DskipTests compile`：BUILD SUCCESS。
- `mvn test`：**362 tests, 0 failures, 0 errors, 2 skipped**（新增 49）；实机联调记录见 `docs/ops-long-tasks.md` §8。
- 实机联调（本机 18092 端口，达梦 + Redis + Milvus 全栈）：健康巡检单步完成且 `tokensIn/tokensOut=0`；连续 3 次探测失败自动开事件并调用 LLM 诊断；R2 动作进入审批，批准后运行从 ACTING 继续；模型输出非 JSON 时自动重试一次，仍失败才降级转人工；探测采样带按 `(resourceId, target)` 隔离。
- 前端实测（2026-12-06，Edge headless + CDP）：任务中心与通知抽屉可正常打开和关闭（X / Esc / 点遮罩三条路径）、详情页「返回」按钮可用、任务/运行详情字段（标题、状态、阶段、开始时间、步骤时间线）渲染正确；修复了抽屉因 `display:flex` 覆盖 `[hidden]` 而无法关闭、详情取错响应层级、`#btnOps` 隐藏失效、toast 缺 `.show` 类，以及 `OPS_RUN.STARTED_AT` 未持久化的问题。
- 手工验收路径与预期结果见 `docs/ops-long-tasks.md` 第 8 节。
