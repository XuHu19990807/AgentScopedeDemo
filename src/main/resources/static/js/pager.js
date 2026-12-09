// 通用分页条：列表页统一的分页计算与渲染，避免各页面重复实现。
// 用法：容器 innerHTML = pagerHtml({ total, pageSize, offset }); bindPager(容器, {...})

export function pageCount(total, pageSize) {
  return Math.max(1, Math.ceil(Math.max(0, Number(total) || 0) / Math.max(1, Number(pageSize) || 1)));
}

export function currentPage(offset, pageSize) {
  return Math.floor(Math.max(0, Number(offset) || 0) / Math.max(1, Number(pageSize) || 1)) + 1;
}

export function clampOffset(offset, total, pageSize) {
  const size = Math.max(1, Number(pageSize) || 1);
  const last = (pageCount(total, size) - 1) * size;
  return Math.min(Math.max(0, Number(offset) || 0), last);
}

export function pageSlice(items, offset, pageSize) {
  const list = Array.isArray(items) ? items : [];
  const size = Math.max(1, Number(pageSize) || 1);
  const start = Math.max(0, Number(offset) || 0);
  return list.slice(start, start + size);
}

export function pagerHtml({ total = 0, pageSize = 20, offset = 0, unit = '条' } = {}) {
  const size = Math.max(1, Number(pageSize) || 1);
  const pages = pageCount(total, size);
  const page = currentPage(offset, size);
  const prevDisabled = page <= 1 ? 'disabled' : '';
  const nextDisabled = page >= pages ? 'disabled' : '';
  return `<span class="cs-hint">共 ${total} ${unit} · 第 ${page} / ${pages} 页</span>
    <button class="btn-sm" type="button" data-page="prev" ${prevDisabled}>上一页</button>
    <button class="btn-sm" type="button" data-page="next" ${nextDisabled}>下一页</button>`;
}

export function bindPager(container, { total = 0, pageSize = 20, offset = 0, onChange } = {}) {
  if (!container || typeof onChange !== 'function') return;
  const size = Math.max(1, Number(pageSize) || 1);
  const pages = pageCount(total, size);
  const page = currentPage(offset, size);
  container.querySelector('[data-page="prev"]')?.addEventListener('click', () => {
    if (page > 1) onChange(clampOffset(offset - size, total, size));
  });
  container.querySelector('[data-page="next"]')?.addEventListener('click', () => {
    if (page < pages) onChange(clampOffset(offset + size, total, size));
  });
}
