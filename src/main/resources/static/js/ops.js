// ============================================================================
// 任务中心（#ops）
//
// 与 #console 平级的全屏视图，用 hash 路由做深链：
//   #/ops                     概览
//   #/ops/tasks               任务列表
//   #/ops/tasks/{taskId}      任务详情（含 144 格探测采样带）
//   #/ops/runs/{runId}        一次运行的步骤时间线 / 证据 / 审批 / 事件
//   #/ops/incidents           事件列表
//   #/ops/incidents/{incId}   事件详情（诊断与处置）
//   #/ops/approvals           审批中心
//
// 设计取舍：
// - 只用 5s 轮询 + 用户级 SSE 推送，不做运行级 SSE 长连接，避免大量后台 run 时
//   浏览器连接数爆炸；打开单个运行时才订阅 /api/ops/runs/{id}/stream。
// - 所有数据都来自服务端视图对象，前端不做时间/状态推断，避免两处逻辑不一致。
// ============================================================================

import { get, post, del } from './api.js';
import { on } from './bus.js';

const POLL_MS = 5000;

const state = {
  opened: false,
  view: 'overview',
  tab: 'overview',
  taskId: null,
  runId: null,
  incidentId: null,
  filter: { status: '', q: '' },
  timer: null,
  drawer: false,
  unread: 0,
  userSse: null,
  runSse: null,
  lastEvents: [],
};

const $ = (id) => document.getElementById(id);

function esc(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;')
    .replace(/'/g, '&#39;');
}

function fmtTime(ms) {
  if (!ms) return '—';
  const d = new Date(Number(ms));
  if (Number.isNaN(d.getTime())) return '—';
  const pad = (n) => String(n).padStart(2, '0');
  return `${d.getMonth() + 1}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
}

function fmtAgo(ms) {
  if (!ms) return '—';
  const diff = Date.now() - Number(ms);
  if (diff < 0) return `in ${Math.round(-diff / 1000)}s`;
  if (diff < 60_000) return `${Math.max(1, Math.round(diff / 1000))}s 前`;
  if (diff < 3_600_000) return `${Math.round(diff / 60_000)}m 前`;
  if (diff < 86_400_000) return `${Math.round(diff / 3_600_000)}h 前`;
  return `${Math.round(diff / 86_400_000)}d 前`;
}

function fmtInterval(seconds) {
  const s = Number(seconds || 0);
  if (!s) return '—';
  if (s % 3600 === 0) return `每 ${s / 3600} 小时`;
  if (s % 60 === 0) return `每 ${s / 60} 分钟`;
  return `每 ${s} 秒`;
}

const STATUS_TEXT = {
  ACTIVE: '监控中', PAUSED: '已暂停', DRAFT: '草稿', EXPIRED: '已过期',
  QUEUED: '排队中', RUNNING: '运行中', WAITING_APPROVAL: '待审批',
  DONE: '完成', FAILED: '失败', CANCELLED: '已取消', SKIPPED: '已跳过',
  OPEN: '待处理', ACK: '已确认', MITIGATING: '处置中', RESOLVED: '已恢复',
  CLOSED: '已关闭', FALSE_POSITIVE: '误报',
  PENDING: '待审批', APPROVED: '已批准', REJECTED: '已拒绝',
};

function pillClass(status) {
  const s = String(status || '');
  if (['ACTIVE', 'RUNNING', 'DONE', 'RESOLVED', 'APPROVED', 'ok'].includes(s)) return 'ok';
  if (['FAILED', 'REJECTED', 'OPEN', 'P1', 'P2'].includes(s)) return 'fail';
  if (['WAITING_APPROVAL', 'PAUSED', 'ACK', 'MITIGATING', 'P3'].includes(s)) return 'warn';
  return 'muted';
}

function pill(status) {
  const s = String(status || '—');
  return `<span class="ops-pill ${pillClass(s)}">${esc(STATUS_TEXT[s] || s)}</span>`;
}

const SEV_TEXT = { P1: 'P1 紧急', P2: 'P2 严重', P3: 'P3 一般', P4: 'P4 提示' };
const sevPill = (sev) => `<span class="ops-pill ${pillClass(sev)}">${esc(SEV_TEXT[sev] || sev || '—')}</span>`;

function toast(message, kind = 'info') {
  const el = $('toast');
  if (!el) return;
  el.textContent = message;
  el.className = `toast ${kind} show`;
  el.hidden = false;
  clearTimeout(toast._t);
  toast._t = setTimeout(() => {
    el.classList.remove('show');
    el.hidden = true;
  }, 3200);
}

// ---------------------------------------------------------------- 路由

function parseHash() {
  const raw = (location.hash || '').replace(/^#\/?/, '');
  const parts = raw.split('/').filter(Boolean);
  if (parts[0] !== 'ops') return null;
  if (parts.length === 1) return { view: 'overview' };
  if (parts[1] === 'tasks' && parts[2]) return { view: 'task', taskId: parts[2] };
  if (parts[1] === 'tasks') return { view: 'tasks' };
  if (parts[1] === 'runs' && parts[2]) return { view: 'run', runId: parts[2] };
  if (parts[1] === 'incidents' && parts[2]) return { view: 'incident', incidentId: parts[2] };
  if (parts[1] === 'incidents') return { view: 'incidents' };
  if (parts[1] === 'approvals') return { view: 'approvals' };
  return { view: 'overview' };
}

function applyRoute(route) {
  state.view = route.view;
  state.taskId = route.taskId || null;
  state.runId = route.runId || null;
  state.incidentId = route.incidentId || null;
  if (route.view === 'overview') state.tab = 'overview';
  if (['tasks', 'task'].includes(route.view)) state.tab = 'tasks';
  if (['incidents', 'incident'].includes(route.view)) state.tab = 'incidents';
  if (route.view === 'approvals') state.tab = 'approvals';
  if (route.view === 'run') state.tab = 'tasks';
}

function pushHash(path) {
  history.pushState(null, '', path);
  const route = parseHash();
  if (route) {
    applyRoute(route);
    render();
  }
}

// ---------------------------------------------------------------- 打开 / 关闭

export function openOps(taskId) {
  if (!$('ops')) return;
  state.opened = true;
  $('ops').hidden = false;
  document.body.classList.add('ops-open');
  const path = taskId ? `#/ops/tasks/${taskId}` : (location.hash.startsWith('#/ops') ? location.hash : '#/ops');
  history.replaceState(null, '', path);
  const route = parseHash();
  if (route) applyRoute(route);
  render();
  startPolling();
}

export function closeOps() {
  state.opened = false;
  if ($('ops')) $('ops').hidden = true;
  document.body.classList.remove('ops-open');
  stopPolling();
  closeDrawer();
  if (location.hash.startsWith('#/ops')) history.replaceState(null, '', location.pathname + location.search);
}

function startPolling() {
  if (state.timer) return;
  state.timer = setInterval(() => {
    if (!state.opened) return;
    if (state.drawer) loadNotifications();
    refreshBadge();
    // 列表页定时刷新；详情页不刷新，避免打断阅读（用户可手动刷新）
    if (['overview', 'tasks', 'incidents', 'approvals'].includes(state.view)) render();
  }, POLL_MS);
}

function stopPolling() {
  if (state.timer) {
    clearInterval(state.timer);
    state.timer = null;
  }
  if (state.runSse) {
    state.runSse.close();
    state.runSse = null;
  }
}

// ---------------------------------------------------------------- 数据访问

async function api(path) {
  try {
    return await get(path);
  } catch (e) {
    toast(`加载失败：${e.message || e}`, 'error');
    throw e;
  }
}

async function refreshBadge() {
  try {
    const summary = await get('/api/ops/summary');
    setBadge(Number(summary.unreadNotifications || 0) + Number(summary.pendingApprovals || 0));
    return summary;
  } catch (e) {
    return null;
  }
}

function setBadge(count) {
  state.unread = count;
  const btn = $('btnOps');
  if (!btn) return;
  let badge = btn.querySelector('.badge');
  if (count > 0) {
    if (!badge) {
      badge = document.createElement('span');
      badge.className = 'badge';
      btn.appendChild(badge);
    }
    badge.textContent = count > 99 ? '99+' : String(count);
  } else if (badge) {
    badge.remove();
  }
}

// ---------------------------------------------------------------- 渲染入口

let renderSeq = 0;

async function render() {
  if (!state.opened) return;
  const seq = ++renderSeq;
  const body = $('opsBody');
  if (!body) return;
  try {
    let view;
    if (state.view === 'overview') view = await renderOverview();
    else if (state.view === 'tasks') view = await renderTasks();
    else if (state.view === 'task') view = await renderTaskDetail(state.taskId);
    else if (state.view === 'run') view = await renderRunDetail(state.runId);
    else if (state.view === 'incidents') view = await renderIncidents();
    else if (state.view === 'incident') view = await renderIncidentDetail(state.incidentId);
    else if (state.view === 'approvals') view = await renderApprovals();
    else view = '<div class="ops-empty">未知视图</div>';
    if (seq !== renderSeq) return; // 快速切换时丢弃过期渲染
    body.innerHTML = view;
    paintTabs();
    bindBodyEvents();
    if (state.view === 'run' && state.runId) subscribeRun(state.runId);
  } catch (e) {
    if (seq !== renderSeq) return;
    body.innerHTML = `<div class="ops-error">加载失败：${esc(e.message || e)}</div>`;
  }
}

function paintTabs() {
  document.querySelectorAll('#opsTabs button').forEach((btn) => {
    btn.classList.toggle('active', btn.dataset.tab === state.tab);
  });
}

// ---------------------------------------------------------------- 概览

async function renderOverview() {
  const [summary, tasks, incidents, approvals] = await Promise.all([
    api('/api/ops/summary'),
    api('/api/ops/tasks?limit=8'),
    api('/api/ops/incidents?status=OPEN&limit=5'),
    api('/api/ops/approvals?status=PENDING&limit=5'),
  ]);
  setBadge(Number(summary.unreadNotifications || 0) + Number(summary.pendingApprovals || 0));

  if (summary.enabled === false) {
    return `<div class="ops-panel"><h2>长时任务模块未启用</h2>
      <p class="meta">配置项 <code>ops.enabled=false</code>，后台调度与探测均未启动。设为 true 并重启后生效。</p></div>`;
  }

  const taskRows = (tasks.items || []).length
    ? (tasks.items || []).map((t) => `
      <tr class="clickable" data-task="${esc(t.taskId)}">
        <td class="ops-title-cell"><b>${esc(t.title || t.taskId)}</b><small>${esc(fmtInterval(t.intervalSeconds))}</small></td>
        <td>${pill(t.status)}</td>
        <td>${t.lastRunStatus ? pill(t.lastRunStatus) : '<span class="ops-pill muted">未运行</span>'}</td>
        <td>${t.activeIncidentSeverity ? sevPill(t.activeIncidentSeverity) : '—'}</td>
        <td>${esc(fmtTime(t.nextRunAt))}</td>
      </tr>`).join('')
    : `<tr><td colspan="5"><div class="ops-empty">还没有监控任务。在对话里说"帮我盯着 xx 服务，挂了告诉我"即可创建。</div></td></tr>`;

  const incRows = (incidents.items || []).length
    ? incidents.items.map((i) => `
      <tr class="clickable" data-incident="${esc(i.incidentId)}">
        <td>${sevPill(i.severity)}</td>
        <td>${esc(i.title || i.incidentId)}</td>
        <td>${pill(i.status)}</td>
        <td>${esc(fmtAgo(i.openedAt))}</td>
      </tr>`).join('')
    : `<tr><td colspan="4"><div class="ops-empty">当前没有待处理事件。</div></td></tr>`;

  const aprRows = (approvals.items || []).length
    ? approvals.items.map((a) => `
      <tr class="clickable" data-approval="${esc(a.approvalId)}">
        <td>${esc(a.actionLevel || '—')}</td>
        <td>${esc((a.task && a.task.title) || a.runId)}</td>
        <td>${esc(Array.isArray(a.actions) ? a.actions.map((x) => x.title || x.command).join('；') : '')}</td>
        <td>${esc(fmtAgo(a.requestedAt))}</td>
      </tr>`).join('')
    : `<tr><td colspan="4"><div class="ops-empty">没有待审批的处置动作。</div></td></tr>`;

  return `
    <div class="ops-cards">
      <div class="ops-card"><div class="k">监控中任务</div><div class="v">${summary.activeTasks || 0}</div></div>
      <div class="ops-card"><div class="k">暂停任务</div><div class="v">${summary.pausedTasks || 0}</div></div>
      <div class="ops-card"><div class="k">待处理事件</div><div class="v ${summary.openIncidents ? 'warn' : ''}">${summary.openIncidents || 0}</div></div>
      <div class="ops-card"><div class="k">待审批</div><div class="v ${summary.pendingApprovals ? 'warn' : ''}">${summary.pendingApprovals || 0}</div></div>
    </div>

    <div class="ops-panel">
      <h2>正在监控</h2>
      <table class="ops-table">
        <thead><tr><th>任务</th><th>状态</th><th>最近运行</th><th>事件</th><th>下次检查</th></tr></thead>
        <tbody>${taskRows}</tbody>
      </table>
    </div>

    <div class="ops-panel">
      <h2>最近事件</h2>
      <table class="ops-table">
        <thead><tr><th>级别</th><th>标题</th><th>状态</th><th>发生</th></tr></thead>
        <tbody>${incRows}</tbody>
      </table>
    </div>

    <div class="ops-panel">
      <h2>待审批</h2>
      <table class="ops-table">
        <thead><tr><th>级别</th><th>任务</th><th>动作</th><th>申请</th></tr></thead>
        <tbody>${aprRows}</tbody>
      </table>
    </div>`;
}

// ---------------------------------------------------------------- 任务列表

async function renderTasks() {
  const params = new URLSearchParams();
  params.set('limit', '100');
  if (state.filter.status) params.set('status', state.filter.status);
  if (state.filter.q) params.set('q', state.filter.q);
  const data = await api(`/api/ops/tasks?${params.toString()}`);
  const rows = (data.items || []).length
    ? data.items.map((t) => `
      <tr class="clickable" data-task="${esc(t.taskId)}">
        <td class="ops-title-cell"><b>${esc(t.title || t.taskId)}</b><small>${esc(t.taskId)}</small></td>
        <td>${pill(t.status)}</td>
        <td>${esc(fmtInterval(t.intervalSeconds))}</td>
        <td>${t.lastRunStatus ? pill(t.lastRunStatus) : '<span class="ops-pill muted">未运行</span>'}</td>
        <td>${t.activeIncidentSeverity ? sevPill(t.activeIncidentSeverity) : '—'}</td>
        <td>${esc(fmtTime(t.nextRunAt))}</td>
        <td>${esc(fmtAgo(t.updatedAt))}</td>
      </tr>`).join('')
    : `<tr><td colspan="7"><div class="ops-empty">没有匹配的任务。</div></td></tr>`;

  return `
    <div class="ops-toolbar">
      <select id="opsStatusFilter">
        ${['', 'ACTIVE', 'PAUSED', 'DRAFT', 'EXPIRED'].map((s) =>
          `<option value="${s}" ${state.filter.status === s ? 'selected' : ''}>${s ? STATUS_TEXT[s] : '全部状态'}</option>`).join('')}
      </select>
      <input type="search" id="opsTaskSearch" placeholder="搜索任务标题" value="${esc(state.filter.q)}">
      <span class="meta">共 ${data.total || 0} 个任务</span>
    </div>
    <table class="ops-table">
      <thead><tr><th>任务</th><th>状态</th><th>周期</th><th>最近运行</th><th>事件</th><th>下次检查</th><th>更新</th></tr></thead>
      <tbody>${rows}</tbody>
    </table>`;
}

// ---------------------------------------------------------------- 任务详情

async function renderTaskDetail(taskId) {
  if (!taskId) return '<div class="ops-empty">缺少任务 ID</div>';
  const [detail, band] = await Promise.all([
    api(`/api/ops/tasks/${encodeURIComponent(taskId)}`),
    api(`/api/ops/tasks/${encodeURIComponent(taskId)}/band`).catch(() => ({ bands: [] })),
  ]);
  // 后端 /tasks/{id} 把 taskView 字段平铺在顶层，只有嵌套场景才带 task 包装
  const task = detail.task || detail || {};
  const runs = detail.runs || [];
  const active = detail.activeIncident;

  const bands = (band.bands || []).map((b) => bandRow(b, band.bandSize)).join('') || '<div class="ops-empty">还没有探测采样（任务首次运行后产生）。</div>';

  const runRows = runs.length
    ? runs.map((r) => `
      <tr class="clickable" data-run="${esc(r.runId)}">
        <td>${esc(r.runId)}</td>
        <td>${pill(r.status)}</td>
        <td>${esc(r.stage || '—')}</td>
        <td>${esc(fmtTime(r.startedAt))}</td>
        <td>${esc(r.summary || r.error || '')}</td>
        <td>${r.incidentId ? `<a href="#/ops/incidents/${esc(r.incidentId)}" data-incident="${esc(r.incidentId)}">${esc(r.incidentId)}</a>` : '—'}</td>
      </tr>`).join('')
    : `<tr><td colspan="6"><div class="ops-empty">还没有运行记录。</div></td></tr>`;

  return `
    <div class="ops-detail-head">
      <div>
        <h2>${esc(task.title || taskId)}</h2>
        <div class="meta">
          ${pill(task.status)} ${esc(fmtInterval(task.intervalSeconds))} ·
          下次检查 ${esc(fmtTime(task.nextRunAt))} · 自动处置上限 ${esc(task.autoLevel || '—')} · ${esc(taskId)}
        </div>
      </div>
      <div class="ops-kpis">
        <div><b>${runs.length}</b>最近运行</div>
        <div><b>${task.expiresAt ? fmtTime(task.expiresAt) : '长期'}</b>有效期</div>
      </div>
      <div class="ops-actions">
        <button class="btn-sm" data-back="#/ops/tasks">← 返回任务</button>
        ${task.status === 'ACTIVE'
          ? `<button class="ops-btn-primary" data-act="pause">暂停</button>`
          : `<button class="ops-btn-primary" data-act="resume">恢复</button>`}
        <button class="ops-btn-primary" data-act="run">立即检查</button>
        <button class="ops-btn-danger" data-act="delete">删除</button>
      </div>
    </div>

    ${active ? `<div class="ops-panel"><h2>活动事件</h2>
      <div class="ops-evidence"><div class="item">
        <b>${sevPill(active.severity)} ${esc(active.title || '')}</b>
        ${esc(active.symptom || '')}
        <div style="margin-top:8px"><a href="#/ops/incidents/${esc(active.incidentId)}">查看诊断与处置 →</a></div>
      </div></div></div>` : ''}

    <div class="ops-panel">
      <h2>探测采样（最近 ${band.bandSize || 144} 次）</h2>
      <div class="ops-bands">${bands}</div>
      <div class="ops-band-legend">
        <span>■ 正常</span><span style="color:#e5a50a">■ 慢</span><span style="color:#e5484d">■ 失败</span>
        <span>阈值：连续失败 ${band.thresholds ? band.thresholds.consecutiveFailures : 3} 次判故障</span>
      </div>
    </div>

    <div class="ops-panel">
      <h2>运行记录</h2>
      <table class="ops-table">
        <thead><tr><th>运行</th><th>状态</th><th>阶段</th><th>开始</th><th>摘要</th><th>事件</th></tr></thead>
        <tbody>${runRows}</tbody>
      </table>
    </div>

    <div class="ops-panel">
      <h2>任务配置</h2>
      <pre style="margin:0;padding:12px;background:var(--bg,#f6f7fb);border-radius:9px;font-size:11.5px;max-height:280px;overflow:auto">${esc(JSON.stringify(detail.spec || {}, null, 2))}</pre>
    </div>`;
}

function bandRow(band, bandSize) {
  const samples = band.samples || [];
  const size = Math.max(Number(bandSize) || 144, samples.length);
  const filled = samples.map((s) => {
    const cls = !s.up ? 'down' : (Number(s.latencyMs || 0) > 1500 ? 'slow' : 'up');
    const title = `${fmtTime(s.ts)} · ${s.up ? 'up' : 'down'} · ${s.latencyMs || 0}ms ${s.message || ''}`;
    return `<i class="${cls}" title="${esc(title)}"></i>`;
  }).join('');
  // 用空槽补齐到固定长度，采样从右侧生长，避免"一格撑满整条"的误读
  const pad = '<i class="empty"></i>'.repeat(Math.max(0, size - samples.length));
  return `<div class="ops-band-row">
      <span>${esc(band.name || band.resourceId)}</span>
      <div class="ops-band">${pad}${filled}</div>
      <span>${samples.length ? (samples[samples.length - 1].up ? '正常' : '失败') : '—'}</span>
    </div>`;
}

// ---------------------------------------------------------------- 运行详情

async function renderRunDetail(runId) {
  if (!runId) return '<div class="ops-empty">缺少运行 ID</div>';
  const data = await api(`/api/ops/runs/${encodeURIComponent(runId)}`);
  const run = data.run || data || {};
  const steps = data.steps || [];
  const events = data.events || [];
  const incident = data.incident;
  const pending = data.pendingApproval;

  const timeline = steps.length
    ? steps.map((s) => `
      <div class="ops-step ${s.status === 'DONE' ? 'ok' : (s.status === 'FAILED' ? 'fail' : (s.status === 'RUNNING' ? 'running' : ''))}">
        <div class="row">${pill(s.status)} <b>${esc(s.name)}</b>
          <small>${esc(fmtTime(s.startedAt))}${s.durationMs != null ? ` · ${s.durationMs}ms` : ''}</small></div>
        ${s.output ? `<pre>${esc(s.output)}</pre>` : ''}
        ${s.error ? `<pre style="color:#c0353a">${esc(s.error)}</pre>` : ''}
      </div>`).join('')
    : '<div class="ops-empty">没有步骤记录。</div>';

  const eventRows = events.map((e) => `
    <tr><td>${e.seq}</td><td>${esc(e.type)}</td><td>${esc(fmtTime(e.createdAt))}</td>
        <td><code style="font-size:11px">${esc(JSON.stringify(e.payload || {}).slice(0, 240))}</code></td></tr>`).join('');

  const diag = incident && incident.diagnosis;
  const diagBlock = diag ? `
    <div class="ops-panel"><h2>诊断</h2>
      <div class="ops-evidence">
        <div class="item"><b>结论</b>${esc(diag.summary || '—')}</div>
        <div class="item"><b>可能原因</b>${esc(diag.probableCause || '—')}（置信度 ${esc(diag.confidence == null ? '—' : Math.round(diag.confidence * 100) + '%')}）</div>
        <div class="item"><b>影响</b>${esc(diag.impact || '—')}</div>
      </div></div>` : '';

  const approvals = pending ? `
    <div class="ops-panel"><h2>待审批动作（${esc(pending.actionLevel)}）</h2>
      <div class="ops-actions-list">
        ${(pending.actions || []).map((a) => `<div class="ops-action-item">
          <b>${esc(a.title || a.command)}</b> <span class="ops-pill warn">${esc(a.level)}</span>
          <div class="hint"><code>${esc(a.command || '')}</code>${a.expected ? ` · 预期：${esc(a.expected)}` : ''}</div>
        </div>`).join('')}
      </div>
      <div class="ops-approval-card foot" style="border:0;padding:0;margin-top:12px">
        <button class="ops-btn-primary" data-approve="${esc(pending.approvalId)}">批准并执行</button>
        <button class="ops-btn-danger" data-reject="${esc(pending.approvalId)}">拒绝</button>
      </div></div>` : '';

  return `
    <div class="ops-detail-head">
      <div>
        <h2>运行 ${esc(run.runId)}</h2>
        <div class="meta">${pill(run.status)} ${esc(run.stage || '')} ·
          触发 ${esc(run.triggerType || '—')} · 开始 ${esc(fmtTime(run.startedAt))} ·
          ${incident ? `<a href="#/ops/incidents/${esc(incident.incidentId)}">事件 ${esc(incident.incidentId)}</a>` : '未产生事件'}
        </div>
      </div>
      <div class="ops-kpis">
        <div><b>${run.tokensIn || 0}/${run.tokensOut || 0}</b>token 入/出</div>
        <div><b>${run.degraded ? '是' : '否'}</b>降级</div>
      </div>
      <div class="ops-actions">
        <button class="btn-sm" data-back="#/ops/tasks">← 返回任务</button>
      </div>
    </div>
    ${run.summary ? `<div class="ops-panel"><h2>结果</h2><div>${esc(run.summary)}</div></div>` : ''}
    ${run.error ? `<div class="ops-error">${esc(run.error)}</div>` : ''}
    ${diagBlock}
    ${approvals}
    <div class="ops-panel"><h2>步骤时间线</h2><div class="ops-timeline">${timeline}</div></div>
    <div class="ops-panel"><h2>事件流（最近 ${eventRows ? events.length : 0} 条）</h2>
      <table class="ops-table"><thead><tr><th>#</th><th>类型</th><th>时间</th><th>载荷</th></tr></thead>
      <tbody>${eventRows || '<tr><td colspan="4"><div class="ops-empty">暂无事件。</div></td></tr>'}</tbody></table>
    </div>`;
}

function subscribeRun(runId) {
  if (state.runSse) {
    state.runSse.close();
    state.runSse = null;
  }
  if (typeof EventSource === 'undefined') return;
  const es = new EventSource(`/api/ops/runs/${encodeURIComponent(runId)}/stream`);
  state.runSse = es;
  es.addEventListener('event', (ev) => {
    try {
      const record = JSON.parse(ev.data);
      if (record && record.seq) {
        // 只做轻量提示，避免整页重绘打断阅读
        const statusEl = document.querySelector('.ops-detail-head .meta');
        if (statusEl) statusEl.dataset.live = String(record.seq);
      }
    } catch (e) { /* ignore */ }
  });
  es.addEventListener('run_done', () => {
    es.close();
    state.runSse = null;
    if (state.opened && state.view === 'run') render();
  });
  es.onerror = () => { /* EventSource 会自动重连，忽略 */ };
}

// ---------------------------------------------------------------- 事件列表

async function renderIncidents() {
  const data = await api('/api/ops/incidents?limit=100');
  const rows = (data.items || []).length
    ? data.items.map((i) => `
      <tr class="clickable" data-incident="${esc(i.incidentId)}">
        <td>${sevPill(i.severity)}</td>
        <td class="ops-title-cell"><b>${esc(i.title || i.incidentId)}</b><small>${esc(i.symptom || '')}</small></td>
        <td>${pill(i.status)}</td>
        <td>${esc(fmtTime(i.openedAt))}</td>
        <td>${esc(i.resolvedAt ? fmtTime(i.resolvedAt) : '—')}</td>
      </tr>`).join('')
    : `<tr><td colspan="5"><div class="ops-empty">没有事件记录。</div></td></tr>`;
  return `
    <div class="ops-panel">
      <h2>全部事件（${data.total || 0}）</h2>
      <table class="ops-table">
        <thead><tr><th>级别</th><th>事件</th><th>状态</th><th>发生</th><th>恢复</th></tr></thead>
        <tbody>${rows}</tbody>
      </table>
    </div>`;
}

async function renderIncidentDetail(incId) {
  if (!incId) return '<div class="ops-empty">缺少事件 ID</div>';
  const data = await api(`/api/ops/incidents/${encodeURIComponent(incId)}`);
  const inc = data.incident || data;
  const diag = inc.diagnosis || {};
  const evidence = Array.isArray(inc.evidence) ? inc.evidence : [];

  const evid = evidence.length
    ? evidence.map((e) => `<div class="item"><b>${esc(e.source || '证据')}</b>${esc(e.detail || '')}
        ${e.ref ? `<div class="hint"><code>${esc(e.ref)}</code></div>` : ''}</div>`).join('')
    : '<div class="ops-empty">没有结构化证据。</div>';

  const actions = (diag.actions || []).length
    ? diag.actions.map((a) => `<div class="ops-action-item">
        <b>${esc(a.title || a.command)}</b> <span class="ops-pill ${a.level === 'R0' || a.level === 'R1' ? 'ok' : 'warn'}">${esc(a.level || 'R1')}</span>
        <div class="hint"><code>${esc(a.command || '')}</code>${a.expected ? ` · 预期：${esc(a.expected)}` : ''}</div>
      </div>`).join('')
    : '<div class="ops-empty">诊断未给出处置动作。</div>';

  return `
    <div class="ops-detail-head">
      <div>
        <h2>${esc(inc.title || incId)}</h2>
        <div class="meta">${sevPill(inc.severity)} ${pill(inc.status)} · 发生 ${esc(fmtTime(inc.openedAt))}
          ${data.task ? ` · 任务 <a href="#/ops/tasks/${esc(data.task.taskId)}">${esc(data.task.title)}</a>` : ''}
          ${inc.runId ? ` · <a href="#/ops/runs/${esc(inc.runId)}">运行 ${esc(inc.runId)}</a>` : ''}
        </div>
      </div>
      <div class="ops-actions">
        <button class="btn-sm" data-back="#/ops/incidents">← 返回事件</button>
      </div>
    </div>
    <div class="ops-panel"><h2>现象</h2><div>${esc(inc.symptom || '—')}</div></div>
    <div class="ops-panel"><h2>诊断</h2>
      <div class="ops-evidence">
        <div class="item"><b>结论</b>${esc(diag.summary || '—')}</div>
        <div class="item"><b>可能原因</b>${esc(diag.probableCause || '—')}（置信度 ${esc(diag.confidence == null ? '—' : Math.round(diag.confidence * 100) + '%')}）</div>
        <div class="item"><b>影响</b>${esc(diag.impact || '—')}</div>
      </div>
    </div>
    <div class="ops-panel"><h2>处置方案</h2><div class="ops-actions-list">${actions}</div></div>
    <div class="ops-panel"><h2>证据（${evidence.length}）</h2><div class="ops-evidence">${evid}</div></div>`;
}

// ---------------------------------------------------------------- 审批中心

async function renderApprovals() {
  const data = await api('/api/ops/approvals?status=PENDING');
  const cards = (data.items || []).length
    ? data.items.map((a) => `
      <div class="ops-approval-card">
        <div class="head">
          <span class="ops-pill warn">${esc(a.actionLevel || 'R2')}</span>
          <b>${esc((a.task && a.task.title) || a.runId)}</b>
        </div>
        <div class="ops-actions-list">
          ${(a.actions || []).map((x) => `<div class="ops-action-item">
            <b>${esc(x.title || x.command)}</b>
            <div class="hint"><code>${esc(x.command || '')}</code></div>
          </div>`).join('')}
        </div>
        <div class="hint" style="margin-top:8px;font-size:11.5px;color:var(--muted,#7a8194)">
          申请 ${esc(fmtAgo(a.requestedAt))} · 过期 ${esc(fmtTime(a.expiresAt))}
          · <a href="#/ops/runs/${esc(a.runId)}">查看运行</a>
        </div>
        <div class="foot">
          <button class="ops-btn-primary" data-approve="${esc(a.approvalId)}">批准</button>
          <button class="ops-btn-danger" data-reject="${esc(a.approvalId)}">拒绝</button>
        </div>
      </div>`).join('')
    : '<div class="ops-empty">没有待审批的动作。</div>';

  return `<div class="ops-approval-grid">${cards}</div>`;
}

// ---------------------------------------------------------------- 通知抽屉

async function loadNotifications() {
  try {
    const data = await get('/api/ops/notifications?limit=50');
    setBadge(Number(data.unread || 0));
    const list = $('opsDrawerList');
    if (!list) return;
    const items = data.items || [];
    list.innerHTML = items.length
      ? items.map((n) => `
        <div class="ops-notification ${n.read ? '' : 'unread'}" data-ntf="${esc(n.ntfId)}"
             data-task="${esc(n.taskId || '')}" data-incident="${esc(n.incidentId || '')}" data-run="${esc(n.runId || '')}">
          <div class="t">${pill(n.severity)} ${esc(n.title || '')}</div>
          <div class="b">${esc(n.body || '')}</div>
          <div class="c">${esc(fmtAgo(n.createdAt))}</div>
        </div>`).join('')
      : '<div class="ops-empty">暂无通知。</div>';
    bindDrawerEvents();
  } catch (e) {
    /* 抽屉失败保持静默 */
  }
}

function openDrawer() {
  state.drawer = true;
  const drawer = $('opsDrawer');
  if (drawer) drawer.hidden = false;
  const mask = $('opsMask');
  if (mask) mask.hidden = false;
  loadNotifications();
}

function closeDrawer() {
  state.drawer = false;
  const drawer = $('opsDrawer');
  if (drawer) drawer.hidden = true;
  const mask = $('opsMask');
  if (mask) mask.hidden = true;
}

function bindDrawerEvents() {
  document.querySelectorAll('#opsDrawerList .ops-notification').forEach((el) => {
    el.onclick = async () => {
      const ntfId = el.dataset.ntf;
      const incident = el.dataset.incident;
      const task = el.dataset.task;
      if (ntfId) {
        post(`/api/ops/notifications/${encodeURIComponent(ntfId)}/read`).catch(() => {});
      }
      closeDrawer();
      if (incident) pushHash(`#/ops/incidents/${incident}`);
      else if (task) pushHash(`#/ops/tasks/${task}`);
      else if (el.dataset.run) pushHash(`#/ops/runs/${el.dataset.run}`);
    };
  });
}

function startUserSse() {
  if (state.userSse || typeof EventSource === 'undefined') return;
  try {
    const es = new EventSource('/api/ops/stream');
    state.userSse = es;
    es.addEventListener('notification', (ev) => {
      try {
        const ntf = JSON.parse(ev.data);
        toast(`${ntf.title || '任务通知'}：${ntf.body || ''}`);
        refreshBadge();
        if (state.drawer) loadNotifications();
        if (state.opened && state.view === 'incidents') render();
      } catch (e) { /* ignore */ }
    });
    es.onerror = () => { /* 自动重连 */ };
  } catch (e) {
    /* 忽略 */
  }
}

// ---------------------------------------------------------------- 事件绑定

function bindBodyEvents() {
  const body = $('opsBody');
  if (!body) return;
  // 只绑定正文区，避免把通知抽屉里的 data-task/data-incident 抢成"跳转"（那会跳过已读与关闭）
  body.querySelectorAll('[data-task]').forEach((el) => {
    el.onclick = (e) => {
      if (e.target.closest('a')) return;
      pushHash(`#/ops/tasks/${el.dataset.task}`);
    };
  });
  body.querySelectorAll('[data-incident]').forEach((el) => {
    el.onclick = (e) => {
      if (e.target.closest('a') && e.target.closest('a').dataset.incident === el.dataset.incident) return;
      pushHash(`#/ops/incidents/${el.dataset.incident}`);
    };
  });
  body.querySelectorAll('[data-run]').forEach((el) => {
    el.onclick = () => pushHash(`#/ops/runs/${el.dataset.run}`);
  });
  body.querySelectorAll('[data-approval]').forEach((el) => {
    el.onclick = () => pushHash('#/ops/approvals');
  });
  body.querySelectorAll('[data-back]').forEach((el) => {
    el.onclick = () => pushHash(el.dataset.back || '#/ops');
  });

  const act = async (taskId, action) => {
    try {
      if (action === 'delete') {
        if (!confirm('删除该任务？历史运行与事件会保留，但不再继续监控。')) return;
        await del(`/api/ops/tasks/${encodeURIComponent(taskId)}`);
        toast('任务已删除');
        pushHash('#/ops/tasks');
        return;
      }
      const res = await post(`/api/ops/tasks/${encodeURIComponent(taskId)}/${action}`, {});
      toast(action === 'run' ? `已触发一次检查${res.runId ? `（${res.runId}）` : ''}` : '操作成功');
      render();
    } catch (e) {
      toast(`操作失败：${e.message || e}`, 'error');
    }
  };

  body.querySelectorAll('[data-act]').forEach((btn) => {
    btn.onclick = () => act(state.taskId, btn.dataset.act);
  });

  body.querySelectorAll('[data-approve]').forEach((btn) => {
    btn.onclick = async () => {
      btn.disabled = true;
      try {
        await post(`/api/ops/approvals/${encodeURIComponent(btn.dataset.approve)}/approve`, {});
        toast('已批准，处置继续执行');
        render();
        refreshBadge();
      } catch (e) {
        btn.disabled = false;
        toast(`批准失败：${e.message || e}`, 'error');
      }
    };
  });

  body.querySelectorAll('[data-reject]').forEach((btn) => {
    btn.onclick = async () => {
      if (!confirm('拒绝后本次处置将终止，事件会保留供人工处理。')) return;
      btn.disabled = true;
      try {
        await post(`/api/ops/approvals/${encodeURIComponent(btn.dataset.reject)}/reject`, {});
        toast('已拒绝');
        render();
        refreshBadge();
      } catch (e) {
        btn.disabled = false;
        toast(`拒绝失败：${e.message || e}`, 'error');
      }
    };
  });

  const statusFilter = $('opsStatusFilter');
  if (statusFilter) {
    statusFilter.onchange = () => {
      state.filter.status = statusFilter.value;
      render();
    };
  }
  const search = $('opsTaskSearch');
  if (search) {
    let timer;
    search.oninput = () => {
      clearTimeout(timer);
      timer = setTimeout(() => {
        state.filter.q = search.value.trim();
        render();
      }, 300);
    };
  }
}

function bindStaticEvents() {
  const entry = $('btnOps');
  if (entry) entry.onclick = () => openOps();

  const close = $('opsClose');
  if (close) close.onclick = () => closeOps();

  const refresh = $('opsRefresh');
  if (refresh) refresh.onclick = () => { render(); toast('已刷新'); };

  const bell = $('opsBell');
  if (bell) bell.onclick = () => (state.drawer ? closeDrawer() : openDrawer());

  const drawerClose = $('opsDrawerClose');
  if (drawerClose) drawerClose.onclick = () => closeDrawer();

  // 点抽屉外的遮罩也能关闭（X / Esc / 遮罩 三条关闭路径）
  const drawerMask = $('opsMask');
  if (drawerMask) drawerMask.onclick = () => closeDrawer();

  document.querySelectorAll('#opsTabs button').forEach((btn) => {
    btn.onclick = () => {
      state.filter = { status: '', q: '' };
      const tab = btn.dataset.tab;
      if (tab === 'overview') pushHash('#/ops');
      else pushHash(`#/ops/${tab}`);
    };
  });

  window.addEventListener('hashchange', () => {
    if (!location.hash.startsWith('#/ops')) {
      if (state.opened) closeOps();
      return;
    }
    const route = parseHash();
    if (!route) return;
    if (!state.opened) {
      state.opened = true;
      $('ops').hidden = false;
      document.body.classList.add('ops-open');
      startPolling();
    }
    applyRoute(route);
    render();
  });

  document.addEventListener('keydown', (e) => {
    if (e.key !== 'Escape') return;
    if (state.drawer) { closeDrawer(); return; }
    if (state.opened) closeOps();
  });

  // 对话里的"打开任务中心"按钮
  on('ops:open', (payload) => {
    if (payload && payload.hash) {
      openOps();
      pushHash(payload.hash);
      return;
    }
    if (payload && payload.taskId) {
      openOps(payload.taskId);
      return;
    }
    openOps();
  });
}

// ---------------------------------------------------------------- 启动

export function initOps() {
  if (!$('ops')) return;
  bindStaticEvents();
  startUserSse();
  // 模块关闭时隐藏侧栏入口（深链仍可打开，页面会给出"未启用"提示）
  get('/api/ops/summary')
    .then((summary) => {
      if (summary && summary.enabled === false) {
        const entry = $('btnOps');
        if (entry) entry.hidden = true;
        setBadge(0);
      } else if (summary) {
        setBadge(Number(summary.unreadNotifications || 0) + Number(summary.pendingApprovals || 0));
      }
    })
    .catch(() => { /* 服务不可用时静默 */ });
  if (location.hash.startsWith('#/ops')) {
    const route = parseHash();
    if (route) {
      state.opened = true;
      $('ops').hidden = false;
      document.body.classList.add('ops-open');
      applyRoute(route);
      render();
      startPolling();
    }
  }
}
