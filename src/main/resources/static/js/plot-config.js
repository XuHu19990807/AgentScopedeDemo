// 数字地球标绘配置：样式 / 形状 / 图标 / JSON
import { get, put, post, del, upload } from './api.js';

const KINDS = ['point', 'line', 'polygon', 'circle', 'ellipse', 'sector', 'cylinder', 'cone'];
const KIND_LABELS = {
  point: '点', line: '线', polygon: '面', circle: '圆', ellipse: '椭圆',
  sector: '扇形', cylinder: '圆柱', cone: '圆锥'
};
const CHANNEL = 'agentchat-plot-config-v1';
const ICON_BASE = '/earth/plot-icons/';

const state = {
  version: '',
  updatedAt: '',
  config: null,
  tab: 'styles',
  selectedStyle: '',
  icons: [],
  status: ''
};

function esc(value) {
  return String(value == null ? '' : value)
    .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
    .replace(/"/g, '&quot;').replace(/'/g, '&#39;');
}

function iconUrl(value) {
  const raw = String(value || '').trim();
  if (!raw) return '';
  if (/^(https?:)?\/\//i.test(raw) || raw.startsWith('data:') || raw.startsWith('/')) return raw;
  return ICON_BASE + raw;
}

function clone(value) {
  return JSON.parse(JSON.stringify(value));
}

function setStatus(message, ok) {
  state.status = message;
  const el = document.getElementById('plotStatus');
  if (el) {
    el.textContent = message || '';
    el.className = 'plot-status' + (ok ? ' ok' : (message ? ' error' : ''));
  }
}

function normalizeConfig(config) {
  const next = config && typeof config === 'object' ? clone(config) : {};
  next.styles = next.styles && typeof next.styles === 'object' ? next.styles : {};
  next.shapes = next.shapes && typeof next.shapes === 'object' ? next.shapes : {};
  next.defaults = next.defaults && typeof next.defaults === 'object' ? next.defaults : {};
  next.themes = next.themes && typeof next.themes === 'object' ? next.themes : {};
  next.aliases = next.aliases && typeof next.aliases === 'object' ? next.aliases : {};
  return next;
}

async function loadConfig() {
  const data = await get('/api/plot/config');
  state.version = data.version || '';
  state.updatedAt = data.updatedAt || '';
  state.config = normalizeConfig(data.config || data);
  if (!state.selectedStyle || !state.config.styles[state.selectedStyle]) {
    state.selectedStyle = Object.keys(state.config.styles)[0] || '';
  }
}

async function loadIcons() {
  try {
    const data = await get('/api/admin/plot/icons');
    state.icons = Array.isArray(data.items) ? data.items : [];
  } catch (_) {
    state.icons = [];
  }
}

function notifyEarth() {
  try {
    const channel = new BroadcastChannel(CHANNEL);
    channel.postMessage({ type: 'plot-config-changed', version: state.version });
    channel.close();
  } catch (_) { /* ignore */ }
}

function shell(body) {
  body.innerHTML = `
    <div class="plot-admin">
      <div class="plot-toolbar">
        <div class="plot-meta">
          <strong>标绘配置</strong>
          <span id="plotVersion">版本 ${esc(state.version || '-')}</span>
          <span>${esc(state.updatedAt || '')}</span>
        </div>
        <div class="plot-actions">
          <button class="btn-sm" id="plotOpenEarth" type="button">打开数字地球</button>
          <button class="btn-sm" id="plotExport" type="button">导出</button>
          <button class="btn-sm" id="plotImportBtn" type="button">导入</button>
          <input type="file" id="plotImportFile" accept="application/json,.json" hidden>
          <button class="btn-sm" id="plotReset" type="button">恢复默认</button>
          <button class="btn-sm primary" id="plotSave" type="button">保存</button>
        </div>
      </div>
      <div class="plot-status" id="plotStatus"></div>
      <div class="plot-tabs">
        <button type="button" data-plot-tab="styles">样式</button>
        <button type="button" data-plot-tab="shapes">形状</button>
        <button type="button" data-plot-tab="icons">图标库</button>
        <button type="button" data-plot-tab="json">JSON</button>
      </div>
      <div class="plot-tab-body" id="plotTabBody"></div>
    </div>`;
  document.querySelectorAll('[data-plot-tab]').forEach((button) => {
    button.classList.toggle('active', button.dataset.plotTab === state.tab);
    button.addEventListener('click', () => {
      state.tab = button.dataset.plotTab;
      renderTab(body);
    });
  });
  document.getElementById('plotOpenEarth')?.addEventListener('click', openEarth);
  document.getElementById('plotExport')?.addEventListener('click', exportConfig);
  document.getElementById('plotImportBtn')?.addEventListener('click', () => {
    document.getElementById('plotImportFile')?.click();
  });
  document.getElementById('plotImportFile')?.addEventListener('change', importConfig);
  document.getElementById('plotReset')?.addEventListener('click', resetConfig);
  document.getElementById('plotSave')?.addEventListener('click', saveConfig);
  renderTab(body);
}

function openEarth() {
  const url = new URL('/earth/index.html', window.location.origin);
  window.open(url.toString(), 'agentchat-earth', 'popup=yes,width=1000,height=1000,left=0,top=0');
}

function renderTab(body) {
  document.querySelectorAll('[data-plot-tab]').forEach((button) => {
    button.classList.toggle('active', button.dataset.plotTab === state.tab);
  });
  const target = document.getElementById('plotTabBody');
  if (!target) return;
  if (state.tab === 'styles') renderStyles(target);
  else if (state.tab === 'shapes') renderShapes(target);
  else if (state.tab === 'icons') renderIcons(target).catch((error) => setStatus(error.message, false));
  else renderJson(target);
}

function renderStyles(target) {
  const styles = state.config.styles || {};
  const ids = Object.keys(styles);
  if (!state.selectedStyle || !styles[state.selectedStyle]) state.selectedStyle = ids[0] || '';
  const list = ids.map((id) => {
    const style = styles[id] || {};
    const url = iconUrl(style.icon);
    const swatch = url
      ? `<img src="${esc(url)}" alt="">`
      : `<i style="background:${esc(style.color || '#38bdf8')}"></i>`;
    return `<button type="button" class="plot-style-item${id === state.selectedStyle ? ' active' : ''}" data-style-id="${esc(id)}">
      <span class="plot-style-swatch">${swatch}</span>
      <span><b>${esc(style.label || id)}</b><small>${esc(id)} · ${esc(KIND_LABELS[style.kind] || style.kind || '')}</small></span>
    </button>`;
  }).join('');

  const style = styles[state.selectedStyle] || {};
  const editor = state.selectedStyle ? `
    <div class="plot-editor">
      <div class="plot-editor-head">
        <h3>${esc(style.label || state.selectedStyle)}</h3>
        <button class="btn-sm danger" id="plotDeleteStyle" type="button">删除样式</button>
      </div>
      ${field('id', '样式 ID', state.selectedStyle, 'text', true)}
      ${field('label', '显示名称', style.label, 'text')}
      ${selectField('kind', '几何类型', style.kind, KINDS.map((k) => [k, KIND_LABELS[k] || k]))}
      ${selectField('base', '继承样式', style.base, [['', '无'], ...ids.map((id) => [id, id])])}
      ${field('prompt', '模型提示（什么时候用）', style.prompt, 'text')}
      ${field('icon', '图标（文件名或 URL）', style.icon, 'text')}
      ${field('iconSize', '图标尺寸 px', style.iconSize, 'number')}
      ${field('color', '主色', style.color, 'color')}
      ${field('strokeColor', '描边色', style.strokeColor, 'color')}
      ${field('strokeWidth', '描边宽度', style.strokeWidth, 'number')}
      ${field('width', '线宽/边框', style.width, 'number')}
      ${field('radius', '点半径/圆半径', style.radius, 'number')}
      ${field('fillAlpha', '填充透明度 0-1', style.fillAlpha, 'number', false, '0.01')}
      ${field('dash', '虚线（逗号分隔）', Array.isArray(style.dash) ? style.dash.join(',') : style.dash, 'text')}
      ${field('labelColor', '标签颜色', style.labelColor, 'color')}
      ${field('labelBackground', '标签背景', style.labelBackground, 'text')}
      ${field('labelOffsetY', '标签偏移 Y', style.labelOffsetY, 'number')}
      <div class="plot-preview">
        <span>预览</span>
        <span class="plot-preview-dot" style="background:${esc(style.color || '#38bdf8')}"></span>
        ${iconUrl(style.icon) ? `<img src="${esc(iconUrl(style.icon))}" alt="">` : ''}
        <b>${esc(style.label || state.selectedStyle)}</b>
      </div>
    </div>` : '<div class="cs-empty">还没有样式，点击“新增样式”开始。</div>';

  target.innerHTML = `
    <div class="plot-styles-layout">
      <div class="plot-style-list">
        <button class="btn-sm primary" id="plotNewStyle" type="button">+ 新增样式</button>
        ${list || '<div class="cs-empty">暂无样式</div>'}
      </div>
      ${editor}
    </div>`;

  document.getElementById('plotNewStyle')?.addEventListener('click', newStyle);
  document.getElementById('plotDeleteStyle')?.addEventListener('click', deleteStyle);
  target.querySelectorAll('[data-style-id]').forEach((button) => {
    button.addEventListener('click', () => {
      state.selectedStyle = button.dataset.styleId;
      renderStyles(target);
    });
  });
  target.querySelectorAll('[data-style-field]').forEach((input) => {
    input.addEventListener('input', () => updateStyleField(input));
    input.addEventListener('change', () => updateStyleField(input));
  });
}

function field(name, label, value, type = 'text', readonly = false, step = '') {
  return `<label class="plot-field"><span>${esc(label)}</span>
    <input data-style-field="${esc(name)}" type="${esc(type)}" ${step ? `step="${esc(step)}"` : ''}
      value="${esc(value == null ? '' : value)}" ${readonly ? 'readonly' : ''}>
  </label>`;
}

function selectField(name, label, value, options) {
  const opts = options.map(([key, text]) => `<option value="${esc(key)}" ${String(key) === String(value || '') ? 'selected' : ''}>${esc(text)}</option>`).join('');
  return `<label class="plot-field"><span>${esc(label)}</span><select data-style-field="${esc(name)}">${opts}</select></label>`;
}

function updateStyleField(input) {
  const id = state.selectedStyle;
  const style = state.config.styles[id];
  if (!style) return;
  const name = input.dataset.styleField;
  let value = input.value;
  if (input.type === 'number') {
    value = value === '' ? null : Number(value);
    if (value !== null && !Number.isFinite(value)) return;
  }
  if (name === 'dash') {
    value = String(value).split(',').map((v) => Number(v.trim())).filter((v) => Number.isFinite(v) && v > 0);
  }
  if (name === 'id') return;
  style[name] = value;
  if (name === 'label' || name === 'kind' || name === 'icon' || name === 'color') {
    const target = document.getElementById('plotTabBody');
    if (target) renderStyles(target);
  }
}

function newStyle() {
  const base = state.selectedStyle || 'point';
  let index = 1;
  let id = base + '.custom';
  while (state.config.styles[id]) { index += 1; id = base + '.custom' + index; }
  state.config.styles[id] = {
    label: '新样式 ' + index,
    kind: state.config.styles[base]?.kind || 'point',
    base: base,
    color: '#38bdf8',
    width: 2,
    radius: 6,
    fillAlpha: 0.2
  };
  state.selectedStyle = id;
  renderStyles(document.getElementById('plotTabBody'));
}

function deleteStyle() {
  const id = state.selectedStyle;
  if (!id) return;
  if (!window.confirm('删除样式 ' + id + '？引用它的要素会回落到 kind 默认样式。')) return;
  delete state.config.styles[id];
  Object.values(state.config.styles).forEach((style) => {
    if (style.base === id) delete style.base;
  });
  state.selectedStyle = Object.keys(state.config.styles)[0] || '';
  renderStyles(document.getElementById('plotTabBody'));
}

function renderShapes(target) {
  const shapes = state.config.shapes || {};
  const cards = Object.keys(shapes).map((key) => {
    const shape = shapes[key] || {};
    return `<div class="plot-shape-card">
      <div class="plot-shape-head"><b>${esc(KIND_LABELS[key] || key)}</b><code>${esc(key)}</code></div>
      <label class="plot-check"><input type="checkbox" data-shape-field="enabled" data-shape-key="${esc(key)}" ${shape.enabled !== false ? 'checked' : ''}> 启用</label>
      <label class="plot-field"><span>显示维度</span>
        <select data-shape-field="dimension" data-shape-key="${esc(key)}">
          ${['both', '2d', '3d'].map((v) => `<option value="${v}" ${shape.dimension === v ? 'selected' : ''}>${v}</option>`).join('')}
        </select>
      </label>
      <label class="plot-field"><span>3D 图形在 2D</span>
        <select data-shape-field="fallback2d" data-shape-key="${esc(key)}">
          ${['footprint', 'skip'].map((v) => `<option value="${v}" ${shape.fallback2d === v ? 'selected' : ''}>${v === 'footprint' ? '画投影' : '不显示'}</option>`).join('')}
        </select>
      </label>
      <label class="plot-field"><span>分段数</span>
        <input type="number" data-shape-field="segments" data-shape-key="${esc(key)}" value="${esc(shape.segments || '')}">
      </label>
      <label class="plot-field wide"><span>默认参数 JSON</span>
        <textarea rows="4" data-shape-field="defaults" data-shape-key="${esc(key)}">${esc(JSON.stringify(shape.defaults || {}, null, 2))}</textarea>
      </label>
    </div>`;
  }).join('');
  target.innerHTML = `<div class="plot-shape-grid">${cards || '<div class="cs-empty">暂无形状配置</div>'}</div>`;
  target.querySelectorAll('[data-shape-field]').forEach((input) => {
    const handler = () => updateShapeField(input);
    input.addEventListener('change', handler);
    input.addEventListener('blur', handler);
  });
}

function updateShapeField(input) {
  const key = input.dataset.shapeKey;
  const shape = state.config.shapes[key];
  if (!shape) return;
  const name = input.dataset.shapeField;
  if (name === 'enabled') shape.enabled = input.checked;
  else if (name === 'dimension' || name === 'fallback2d') shape[name] = input.value;
  else if (name === 'segments') {
    const n = Number(input.value);
    if (Number.isFinite(n) && n >= 3) shape.segments = Math.round(n);
  } else if (name === 'defaults') {
    try {
      const parsed = JSON.parse(input.value || '{}');
      if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('必须是对象');
      shape.defaults = parsed;
      input.classList.remove('invalid');
    } catch (error) {
      input.classList.add('invalid');
      setStatus('默认参数 JSON 不合法：' + error.message, false);
    }
  }
}

async function renderIcons(target) {
  await loadIcons();
  const items = state.icons.map((item) => `
    <div class="plot-icon-card">
      <img src="${esc(item.url)}" alt="${esc(item.name)}">
      <code>${esc(item.name)}</code>
      <small>${Math.round((item.size || 0) / 1024)} KB</small>
      <div class="plot-icon-actions">
        <button class="btn-sm" type="button" data-copy-icon="${esc(item.url)}">复制 URL</button>
        <button class="btn-sm danger" type="button" data-delete-icon="${esc(item.name)}">删除</button>
      </div>
    </div>`).join('');
  target.innerHTML = `
    <div class="plot-icons-head">
      <label class="btn-sm primary">上传图标
        <input type="file" id="plotIconFile" accept="image/png,image/jpeg,image/webp,image/svg+xml" hidden>
      </label>
      <span class="muted">PNG / JPG / WebP / SVG，≤2MB；上传后把 URL 填到样式 icon。</span>
    </div>
    <div class="plot-icon-grid">${items || '<div class="cs-empty">还没有上传图标</div>'}</div>`;
  document.getElementById('plotIconFile')?.addEventListener('change', async (event) => {
    const file = event.target.files && event.target.files[0];
    if (!file) return;
    const form = new FormData();
    form.append('file', file);
    try {
      const result = await upload('/api/admin/plot/icons', form);
      setStatus('已上传：' + result.url, true);
      await renderIcons(target);
    } catch (error) {
      setStatus(error.message, false);
    }
  });
  target.querySelectorAll('[data-copy-icon]').forEach((button) => {
    button.addEventListener('click', async () => {
      try { await navigator.clipboard.writeText(button.dataset.copyIcon); setStatus('已复制', true); }
      catch (_) { setStatus('复制失败，请手动选择', false); }
    });
  });
  target.querySelectorAll('[data-delete-icon]').forEach((button) => {
    button.addEventListener('click', async () => {
      if (!window.confirm('删除图标 ' + button.dataset.deleteIcon + '？')) return;
      try {
        await del('/api/admin/plot/icons/' + encodeURIComponent(button.dataset.deleteIcon));
        setStatus('已删除', true);
        await renderIcons(target);
      } catch (error) {
        setStatus(error.message, false);
      }
    });
  });
}

function renderJson(target) {
  target.innerHTML = `
    <div class="plot-json-head">
      <button class="btn-sm" id="plotFormatJson" type="button">格式化</button>
      <button class="btn-sm" id="plotApplyJson" type="button">应用到表单</button>
    </div>
    <textarea class="plot-json" id="plotJson">${esc(JSON.stringify(state.config, null, 2))}</textarea>`;
  document.getElementById('plotFormatJson')?.addEventListener('click', () => {
    const area = document.getElementById('plotJson');
    try { area.value = JSON.stringify(JSON.parse(area.value), null, 2); setStatus('已格式化', true); }
    catch (error) { setStatus('JSON 不合法：' + error.message, false); }
  });
  document.getElementById('plotApplyJson')?.addEventListener('click', () => {
    const area = document.getElementById('plotJson');
    try {
      state.config = normalizeConfig(JSON.parse(area.value));
      state.selectedStyle = Object.keys(state.config.styles)[0] || '';
      setStatus('已应用到表单，记得保存', true);
      state.tab = 'styles';
      renderTab(document.getElementById('consoleBody'));
    } catch (error) {
      setStatus('JSON 不合法：' + error.message, false);
    }
  });
}

async function saveConfig() {
  const button = document.getElementById('plotSave');
  if (button) button.disabled = true;
  try {
    const data = await put('/api/admin/plot/config', { version: state.version, config: state.config });
    state.version = data.version || state.version;
    state.updatedAt = data.updatedAt || state.updatedAt;
    const versionEl = document.getElementById('plotVersion');
    if (versionEl) versionEl.textContent = '版本 ' + state.version;
    setStatus('已保存，地球窗口会自动刷新配置', true);
    notifyEarth();
  } catch (error) {
    if (error.status === 409) setStatus('配置已被其他人修改，请点“刷新”后重试', false);
    else setStatus(error.message, false);
  } finally {
    if (button) button.disabled = false;
  }
}

async function resetConfig() {
  if (!window.confirm('恢复默认标绘配置？当前修改会丢失。')) return;
  try {
    const data = await post('/api/admin/plot/config/reset');
    state.version = data.version || '';
    state.config = normalizeConfig(data.config || data);
    state.selectedStyle = Object.keys(state.config.styles)[0] || '';
    setStatus('已恢复默认', true);
    notifyEarth();
    renderTab(document.getElementById('consoleBody'));
  } catch (error) {
    setStatus(error.message, false);
  }
}

function exportConfig() {
  const blob = new Blob([JSON.stringify(state.config, null, 2)], { type: 'application/json' });
  const url = URL.createObjectURL(blob);
  const link = document.createElement('a');
  link.href = url;
  link.download = 'plot-styles.json';
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

async function importConfig(event) {
  const file = event.target.files && event.target.files[0];
  if (!file) return;
  try {
    const text = await file.text();
    state.config = normalizeConfig(JSON.parse(text));
    state.selectedStyle = Object.keys(state.config.styles)[0] || '';
    setStatus('已导入到表单，记得保存', true);
    renderTab(document.getElementById('consoleBody'));
  } catch (error) {
    setStatus('导入失败：' + error.message, false);
  }
  event.target.value = '';
}

export async function renderPlotConfig(body) {
  body.innerHTML = '<div class="cs-loading">加载标绘配置…</div>';
  try {
    await loadConfig();
    shell(body);
  } catch (error) {
    body.innerHTML = `<div class="cs-error">${esc(error.message || '加载失败')}</div>`;
  }
}
