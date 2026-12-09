# 长时任务与故障监控处置（Ops）

> 适用版本：AgentChat v2（2026-12-06 起）
> 相关配置前缀：`ops.*`
> 前端入口：侧栏 🛰️ 或 `#/ops`

## 1. 解决什么问题

普通对话是「一问一答、秒级结束」。但当用户说：

- 「帮我盯着订单服务，挂了就看看怎么回事并处理」
- 「每 10 分钟检查一次 10.0.0.8:3306，不通就通知我」
- 「监控这台机器的磁盘，超过 90% 告警并给处置建议」

这类需求本质是**长时运行任务**（Long-running Task），有四个特征：持续数小时到数周、按周期触发、状态必须可恢复、故障处置往往需要人工审批。把这种任务塞进一次 SSE 请求里会同时踩三个坑：

1. **成本**：让大模型每分钟"看一眼"，一天 1440 次；100 个设备就是每天 14.4 万次模型调用。
2. **可靠性**：浏览器关闭、进程重启、Nginx 超时都会把任务打断，且没有断点续跑。
3. **安全性**：模型一旦直接拿到「重启服务」的能力而没有审批与审计，事故范围不可控。

Ops 子系统的做法是**触发面与推理面分离**：

```
调度器（纯 Java，每 15s 扫一次） → 探测器（HTTP/TCP/ICMP/命令/MCP，零 token）
   → 判定（连续失败 N 次） → 故障才调用 ops Agent 诊断（一次 LLM）
   → 处置分级 R0–R4 → 审批（R2+ 挂起）→ 执行 → 复验 → 报告
```

## 2. 在对话里使用

### 2.1 创建监控

直接对 chat 或 orchestrator 说：

> 帮我盯着 https://erp.example.com/health，挂了告诉我，能自动重启就自动重启。

模型会调用 `create_ops_task`，返回任务卡：

```json
{
  "ok": true,
  "taskId": "opst_9f2c...",
  "title": "监控 https://erp.example.com/health",
  "status": "ACTIVE",
  "intervalSeconds": 60,
  "autoLevel": "R1",
  "link": "#/ops/tasks/opst_9f2c..."
}
```

- 目标识别：URL → `http`；`host:port` → `tcp`；IP → `icmp`；提到 MCP → `mcp`；提到命令/脚本 → `command`；提到"模拟/演示" → `mock`。
- 周期识别："每 30 秒 / 每 10 分钟 / 每小时"，缺省 60 秒，下限 10 秒、上限 24 小时。
- 创建后对话里会出现可点击的任务卡；工具返回后 SSE 还会补发一次 `ops_card`，不必刷新。

### 2.2 查询与管理

| 说法 | 工具 |
| --- | --- |
| 「我有哪些监控任务」 | `list_ops_tasks` |
| 「订单服务那个任务现在什么状态」 | `get_ops_task` |
| 「现在立刻检查一次」 | `run_ops_task_now` |

暂停/恢复/删除在任务中心页面操作（`#/ops/tasks/{id}` 右上角）。

### 2.3 故障之后

1. 连续失败达到阈值（默认 3 次）→ 打开事件（Incident），级别默认 P2（连接失败）或 P3（4xx 等），写入 `OPS_INCIDENT`。
2. `ops` Agent 结合探测采样、最近日志（可接 MCP 日志工具）产出诊断 JSON：结论、可能原因、置信度、证据、动作建议。
3. R0/R1 动作直接执行（取证、低风险自愈）；R2+ 生成审批单，任务中心「审批」Tab 或对话里的审批卡可一键批准/拒绝。
4. 执行后自动复验探测；恢复则事件置 RESOLVED 并发"已恢复"通知，未恢复则保留事件并升级提醒。
5. 全过程写入 `OPS_RUN_STEP`、`OPS_EVENT`、`OPS_ACTION_LOG`，可回放。

## 3. 任务中心页面

| 路由 | 内容 |
| --- | --- |
| `#/ops` | 概览：监控中/暂停任务数、待处理事件、待审批、最近任务与事件 |
| `#/ops/tasks` | 任务列表：状态筛选、标题搜索、最近运行、活动事件、下次检查 |
| `#/ops/tasks/{taskId}` | 详情：144 格探测采样带、活动事件、运行记录、任务配置 JSON、暂停/恢复/立即检查/删除 |
| `#/ops/runs/{runId}` | 运行详情：步骤时间线、诊断、待审批动作、事件流（打开时订阅运行级 SSE） |
| `#/ops/incidents` | 事件列表 |
| `#/ops/incidents/{incId}` | 事件详情：现象、诊断、处置方案、证据 |
| `#/ops/approvals` | 审批中心：动作级别、命令、申请/过期时间，批准/拒绝 |

- 通知铃铛打开右侧抽屉；用户级 SSE `/api/ops/stream` 推送新通知并更新角标。
- 页面每 5 秒轮询列表；详情页不自动刷新，避免打断阅读。
- 移动端单列布局；暗色主题随全局 `data-theme` 切换。

## 4. 架构与代码地图

```
com.cetc28.ops
├── config/OpsProperties.java         # ops.* 全部可调参数
├── domain/                           # OpsTask/OpsRun/OpsRunStep/OpsIncident/OpsApproval/
│                                     # OpsActionLog/OpsNotification/OpsEventRecord/OpsResource/OpsEnums
├── dto/                              # TaskSpec/Diagnosis/ActionSpec/ProbeReport/ProbeSample/Verdict
├── probe/                            # ProbeAdapter + http/tcp/icmp/command/mcp/mock + ProbingService
├── action/                           # OpsAction + logCollect/restartService/http/mcp/notify/manual
├── service/                          # OpsStore / OpsTaskService / OpsRunEngine / VerdictEngine /
│                                     # SafetyPolicy / ActionService / OpsDiagnosisService /
│                                     # OpsEventService / NotificationService / OpsChatContext /
│                                     # ConversationPoster / TaskSpecFactory / OpsJson / OpsLiveHub
├── scheduler/OpsScheduler.java       # 扫描、租约、对账、审批过期
├── agent/OpsAgent.java               # 诊断 Agent（无状态 worker，sessionId=ops-run-{runId}）
├── tool/                             # OpsTaskTool / OpsQueryTool（对话侧工具）
├── util/                             # OpsCron（5 段 cron）/ JsonExtractor / OpsId
└── controller/OpsController.java     # /api/ops/**，含用户级与运行级 SSE
```

### 4.1 运行状态机

```
QUEUED → RUNNING(PROBING) → VERDICT ─┬─ 正常 → DONE
                                     └─ 故障 → DIAGNOSING → PLANNING
                                                ├─ 无需审批 → ACTING → VERIFYING → REPORTING → DONE
                                                └─ 需审批 → WAITING_APPROVAL ──批准──→ ACTING → …
                                                                           └─拒绝/过期→ FAILED
```

- 每个阶段结束都 `updateRun(stage, checkpoint)` 并写 `OPS_RUN_STEP`；checkpoint 里保存 reports/verdict/diagnosis/plan/approvedActions，进程重启后可继续。
- 审批通过后 `OpsRunEngine.resumeFromApproval` 从 ACTING 续跑；审批过期由调度器每小时清理并置 FAILED。

### 4.2 调度与对账

`OpsScheduler.tick()`（默认 15s）做三件事：

1. `expireApprovals`：过期审批置 EXPIRED，关联运行置 FAILED。
2. `recoverStaleRuns`：心跳超过 `lease-seconds`（180s）的 RUNNING 判为进程死亡 → FAILED → 按 `retry-backoff-seconds` 重排（最多 `max-attempts` 次）。
3. `dispatchDueTasks`：`dueTasks(now)` 取到期任务，`claimTask(taskId, expectedNextRunAt, next)` 用**条件更新**抢占（多实例只有一个成功），再提交给 `OpsRunEngine`。

没有引入 Redis 分布式锁：`UPDATE ... WHERE NEXT_RUN_AT = ?` 本身就是乐观锁，达梦单行更新足够。

### 4.3 探测与判定

| type | 实现 | 关键参数 |
| --- | --- | --- |
| `http` | `HttpProbeAdapter` | `url/method/timeoutMs/headers/expectedStatus/bodyContains` |
| `tcp` | `TcpProbeAdapter` | `host:port/timeoutMs` |
| `icmp` | `IcmpProbeAdapter` | `host/timeoutMs` |
| `command` | `CommandProbeAdapter` | `command`，首 token 必须在 `ops.probe.command-allowlist`，不走 shell |
| `mcp` | `McpProbeAdapter` | `serverId:tool` + `arguments`，调用 MCP 工具并解析文本 |
| `mock` | `MockProbeAdapter` | `up/failAfterN/latencyMs/message`，用于演示与自测 |

判定（`VerdictEngine`）：同一任务同一资源连续失败 ≥ `consecutive-failures`（3）才判故障；连续成功 ≥ `recovery-successes`（2）才判恢复。指纹 `taskId|resourceId|up/down|code` 用于事件去重（`dedup.window-seconds`）。每资源保留最近 144 个采样点供页面画带。

### 4.4 动作分级与审批

| 级别 | 含义 | 默认策略 |
| --- | --- | --- |
| R0 | 只读取证（日志、指标） | 自动 |
| R1 | 低风险自愈（健康检查、重启无状态副本以外的轻量动作） | 自动 |
| R2 | 重启服务/容器、调用写类 MCP 工具 | 需审批 |
| R3 | 配置变更、扩缩容 | 需审批 |
| R4 | 破坏性操作（删数据、下线节点） | 只生成方案，不自动提议执行 |

`SafetyPolicy.levelOf` 取「模型声明级别」与「命令下限」的较高者：模型不能把 `restartService` 标成 R1 绕过审批；未知命令默认 R2。`ActionService` 执行前做白名单校验、幂等键（`sha256(runId|stepId|command|params)` 前 48 位）与超时控制，全过程写 `OPS_ACTION_LOG`。

### 4.5 通知

`NotificationService.notify` 支持免打扰时段（跨零点安全）、P1 绕过免打扰、每日上限；落库后经 `OpsLiveHub` 推给该用户的 SSE 订阅者。事件类型：TASK_STARTED / PROBE_FAIL / INCIDENT_OPEN / APPROVAL_PENDING / ACTION_DONE / RECOVERED / REPORT / RUN_FAILED。

### 4.6 对话联动

- `ChatService` 每轮注入 `OpsChatContext`：当前用户的 ACTIVE 任务摘要 + 最近失败摘要（≤1200 字），让普通对话知道"后台在监控什么"；模块关闭时为空串。
- `closeTool` 之后若工具名是 `create_ops_task/run_ops_task_now/get_ops_task` 且结果 ok，解析 `preview` JSON 并补发 `ops_card` 事件。
- `ConversationPoster` 把任务/事件/审批/报告以 `ChatMessage.kind`+`refs` 落库；前端 `renderHistory` 依据 `kind` 渲染卡片，刷新后仍可点击进任务中心。

## 5. 数据模型

`src/main/resources/db/ops-schema.sql`，启动时由 `DmSchemaInitializer` 幂等执行（`ops.enabled=false` 时跳过）：

| 表 | 用途 | 关键列 |
| --- | --- | --- |
| `OPS_RESOURCE` | 被监控资源 | RES_TYPE/TARGET/PARAMS(CLOB)/SECRET_REF |
| `OPS_TASK` | 监控任务 | TASK_STATUS/SPEC(CLOB)/NEXT_RUN_AT/INTERVAL_SECONDS/CRON_EXPR |
| `OPS_RUN` | 一次运行 | RUN_STATUS/STAGE/ATTEMPT/HEARTBEAT_AT/CHECKPOINT(CLOB)/SUMMARY |
| `OPS_RUN_STEP` | 步骤 | STEP_NAME/STEP_STATUS/OUTPUT_TEXT/ERROR_TEXT/DURATION_MS |
| `OPS_INCIDENT` | 故障事件 | INC_STATUS/SEVERITY/FINGERPRINT/DIAGNOSIS(CLOB)/EVIDENCE(CLOB) |
| `OPS_APPROVAL` | 审批单 | APR_STATUS/ACTION_LEVEL/ACTIONS(CLOB)/EXPIRES_AT |
| `OPS_ACTION_LOG` | 动作审计 | ACTION_TYPE/RESULT/IDEMPOTENCY_KEY/APPROVED_BY |
| `OPS_NOTIFICATION` | 站内通知 | NTF_TYPE/IS_READ/SEVERITY |
| `OPS_EVENT` | 运行事件流 | SEQ_NO/EVENT_TYPE/PAYLOAD(CLOB) |

约定：主键应用侧生成（`IdentityIds.of("ops*")`），时间统一 BIGINT epoch 毫秒，中文列按 UTF-8 三倍预留字节，保留字用后缀规避（`RUN_STATUS`/`ERROR_TEXT`/`CRON_EXPR` 等）。

## 6. 配置

```yaml
ops:
  enabled: true                    # 总开关：false 时不建表、不注册工具、不调度、不推送
  scheduler:
    tick-ms: 15000
    initial-delay-ms: 20000
    max-concurrent-tasks: 8
    lease-seconds: 180             # 心跳超时视为进程死亡
    claim-batch: 32
    retry-backoff-seconds: 30
    max-attempts: 3
  probe:
    default-timeout-ms: 3000
    consecutive-failures: 3
    recovery-successes: 2
    latency-warn-ms: 1500
    band-size: 144
    command-allowlist: systemctl,docker,ping,curl,kubectl,journalctl
  dedup:
    window-seconds: 300
  agent:
    timeout-seconds: 180
    evidence-max-chars: 8000
  actions:
    require-approval-level: R2
    approval-ttl-minutes: 30
    timeout-seconds: 30
    command-allowlist: systemctl,docker,curl
  notify:
    max-per-day: 100
    quiet-hours: ""
    p1-bypass-quiet: true
  retention:
    run-days: 90
    incident-days: 365
    events-per-run: 2000
    write-back-to-chat: true
```

另需 `agent.system.agents.ops`（已在 `application.yml` 提供）：

```yaml
agent:
  system:
    agents:
      ops:
        name: 运维诊断Agent
        description: 长时任务的故障诊断与处置规划（后台运行）
        enabled: true
        temperature: 0.2
        skill-names: ""
```

## 7. API

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/api/ops/summary` | 概览计数（含 enabled） |
| GET/POST | `/api/ops/tasks` | 列表（status/q/offset/limit）、手动创建 |
| GET | `/api/ops/tasks/{id}` | 任务 + 最近 20 次运行 + 活动事件 + 待审批 |
| POST | `/api/ops/tasks/{id}/pause`、`/resume`、`/run` | 暂停/恢复/立即检查 |
| DELETE | `/api/ops/tasks/{id}` | 软删除 |
| GET | `/api/ops/tasks/{id}/band` | 采样带（每资源 144 点）与阈值 |
| GET | `/api/ops/runs`、`/api/ops/runs/{runId}` | 运行列表 / 运行详情（步骤、事件、事件单、待审批） |
| GET | `/api/ops/runs/{runId}/events?afterSeq=` | 增量事件 |
| GET | `/api/ops/runs/{runId}/stream` | 运行级 SSE（`event`/`run_done`） |
| GET | `/api/ops/incidents`、`/api/ops/incidents/{id}` | 事件列表 / 详情 |
| GET | `/api/ops/approvals` | 审批列表 |
| POST | `/api/ops/approvals/{id}/approve`、`/reject` | 批准/拒绝（触发续跑或终止） |
| GET | `/api/ops/notifications` | 通知列表（unread 可选） |
| POST | `/api/ops/notifications/{id}/read`、`/notifications/read-all` | 已读 |
| GET | `/api/ops/stream` | 用户级 SSE（`notification`） |

所有接口按 `UserContext` 隔离，跨用户访问返回 404。

## 8. 验收与测试

自动化：

```bash
mvn test        # 362 个测试通过（2 skipped，其中 ops 49 个）
```

本次新增单测：

| 测试 | 覆盖 |
| --- | --- |
| `OpsCronTest` | 5 段 cron 的下一次触发、非法表达式退避 |
| `JsonExtractorTest` | 代码围栏、嵌套花括号、转义引号、无 JSON |
| `TaskSpecFactoryTest` | 类型推断、目标提取、周期解析与钳制、默认值 |
| `SafetyPolicyTest` | 命令下限、模型降级拦截、审批判定 |
| `VerdictEngineTest` | 连续失败阈值、严重级别、恢复、去重指纹 |
| `OpsEnumsTest` | 枚举解析兜底与分级比较 |
| `OpsJsonTest` | Map/List/标量 payload 转 Map |
| `ActionServiceTest` | 参数不全的动作跳过而非失败 |
| `ProbingServiceTest` | 采样带按资源+目标隔离、未知类型兜底 |

实机联调记录（2026-12-06，本机 18092 端口、达梦 + Redis + Milvus 全栈）：

- 健康路径：第 1 次运行 `probe` 单步完成，`tokensIn/tokensOut=0`，事件流 `run_start → step → probe → step → run_done`。
- 故障路径：连续 3 次探测失败后自动开事件（P2）、调 LLM 诊断（`confidence 0.55`、3 条证据）、生成处置计划、执行 `logCollect`（OK）、`http`（目标不可达 → FAILED）、R2 动作挂审批。
- 审批路径：`/api/ops/approvals/{id}/approve` 后运行从 ACTING 继续，`manual` 动作标记"需人工执行"，复验失败 → 运行 FAILED、事件保持 MITIGATING。
- 降级路径：模型输出不含 JSON 时会自动重试一次（带上原始证据 + "只输出 JSON"），仍失败才 `degraded=true` 并转人工，不会让调度器反复空转。
- 采样带：按 `(resourceId, target)` 隔离，同名 `r1` 的不同任务不会互相污染。
- 前端修复（2026-12-06 第二轮，Edge headless + CDP 实测）：通知抽屉此前无法关闭——`.ops-drawer` 的 `display:flex` 覆盖了 UA 的 `[hidden]{display:none}`，抽屉常驻右侧并盖住「关闭/刷新/铃铛」；修复为 `.ops [hidden]{display:none!important}`，并补 `.ops-mask` 遮罩（X / Esc / 点遮罩三条关闭路径，均已实测）。同时修正：任务详情与运行详情此前取错了响应层级（后端把 `taskView`/`runView` 平铺在顶层，前端却读 `data.task`/`data.run`），导致标题退化、状态与耗时为空；详情页新增「← 返回任务 / ← 返回事件」按钮；`#btnOps` 入口的 hidden 也补了显示兜底；任务中心内 toast 缺 `.show` 类导致提示不可见，已修；`OPS_RUN.STARTED_AT` 此前只在内存里赋值、未写入数据库，导致运行列表排序与「开始时间」为空，已在 `OpsStore.updateRun` 补写、`OpsRunEngine.submit` 建档时即写入。

手工验收建议：

1. 对话说「用 mock 模拟一个数据库故障做演示，每 10 秒检查一次，连续失败 3 次」。
2. 任务中心看到任务与采样带；第三次探测失败后 1 分钟内出现事件与诊断。
3. 若动作是 `restartService`，审批 Tab 出现待办；批准后运行继续，复验通过则事件 RESOLVED。
4. 关闭浏览器五分钟再打开：任务仍在跑，通知与事件可查（验证耐久性）。
5. `ops.enabled=false` 重启：侧栏入口消失，普通对话与既有功能不受影响。

## 9. 运维与排障

- **任务不跑**：确认 `ops.enabled=true`、`OPS_TASK.TASK_STATUS='ACTIVE'`、`NEXT_RUN_AT` 已到期、应用日志有 `OpsScheduler` 的 tick 记录。
- **一直 RUNNING 不动**：看 `OPS_RUN.HEARTBEAT_AT`；超过 `lease-seconds` 调度器会回收并重试，重点看步骤表最后一步的错误。
- **诊断一直 degraded**：检查模型是否可用、`prompts/ops.txt` 是否被 Nacos 覆盖成非 JSON 契约；`degraded=true` 时不会自动执行动作，只会生成人工处置建议。
- **审批后没执行**：确认审批单未过期（`approval-ttl-minutes`）、动作在 `ops.actions.command-allowlist` 内、`OPS_ACTION_LOG` 有幂等命中或失败原因。
- **通知太多**：调低 `ops.notify.max-per-day`，或把任务 `autoLevel` 降到 R0 减少事件；维护窗可在任务指标上配 `forSeconds`/暂停任务。
- **界面窗口关不掉**：先强制刷新（Ctrl+F5）确认加载的是最新 `ops.js`/`ops.css`；抽屉关闭依赖 `.ops [hidden]{display:none!important}` 这条规则，若被自定义主题覆盖会被打回「常驻显示」。

## 10. 限制与后续

- 探测目前是单进程内并发（`max-concurrent-tasks`）；上千设备建议按资源分片部署多实例（调度已支持多实例抢占）。
- 命令动作不经过 shell，只支持白名单首 token + 参数数组；复杂脚本建议封装成独立命令或 MCP 工具。
- 自动处置默认"只分析建议"（R1 上限），需要放开到 R2/R3 时请逐任务设置 `autoLevel` 并保留审批。
- 事件与运行的保留期由 `ops.retention.*` 控制，默认不在运行期自动清理（避免误删审计数据），建议用达梦作业定期归档。
