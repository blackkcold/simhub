// Unified operation journal presentation helpers (issue #120 R4).
// Pure rendering helpers keep labels, filtering and evidence summaries testable
// without a browser while app.js owns API/runtime state.
export const TYPE_LABELS = {
  'sms.send': ['短信发送', 'SMS send'], 'sms.restore_history': ['恢复历史短信', 'Restore SMS history'],
  'device.reset': ['重置节点', 'Reset node'], 'device.reset_complete': ['完成重置清理', 'Finish reset cleanup'],
  'device.revoke': ['撤销节点', 'Revoke node'], 'device.delete': ['删除节点', 'Delete node'],
  'device.rename': ['重命名节点', 'Rename node'], 'device.token.rotate': ['设备凭据轮换', 'Rotate device token'],
  'node_key.rotate': ['节点密钥轮换', 'Rotate Node Key'], 'privacy.sms_purge': ['清除短信', 'Purge SMS'],
  'privacy.location_purge': ['清除位置', 'Purge location'], 'privacy.events_purge': ['清理事件', 'Purge events'],
  'pool.authorize': ['共享池授权', 'Authorize sharing'], 'pool.revoke': ['共享池撤销', 'Revoke sharing'],
  'pool.rotate': ['轮换共享池密钥', 'Rotate Pool Key'], 'pool.request': ['共享池选项', 'Sharing preference'],
  'server.update.apply': ['更新服务器', 'Update Relay'], 'server.update.ignore': ['忽略更新', 'Ignore update'],
  'ota.install': ['远程 OTA 安装', 'Remote OTA install'], 'ota.cancel': ['取消远程 OTA', 'Cancel remote OTA'],
  'controller.approve': ['批准管理终端', 'Approve controller'], 'controller.revoke': ['撤销管理终端', 'Revoke controller'],
  'device.network_policy': ['网络策略', 'Network policy'], 'ota.check': ['检查 OTA', 'Check OTA'],
  'sms.sync_history': ['同步历史短信', 'Sync SMS history'], 'sms.sync_recent': ['同步近期短信', 'Sync recent SMS'],
  'sms.sync_older': ['同步更早短信', 'Sync older SMS'],
};

const STATE_LABELS = {
  queued: ['排队中', 'Queued'], dispatched: ['已派发', 'Dispatched'],
  submitted: ['已提交', 'Submitted'], sent: ['已发送', 'Sent'],
  delivered: ['已送达', 'Delivered'], succeeded: ['已完成', 'Succeeded'],
  failed: ['失败', 'Failed'], rejected: ['已拒绝', 'Rejected'],
  expired: ['已过期', 'Expired'], outcome_unknown: ['结果未知', 'Outcome unknown'],
  prepared: ['尚未提交', 'Not submitted'], acceptance_unknown: ['接收结果待核对', 'Acceptance unknown'],
  awaiting_receipt: ['等待回执', 'Awaiting receipt'], expired_unconfirmed: ['已过期，结果待核对', 'Expired; verify outcome'],
};

export function operationStateLabel(state, locale = 'zh-CN') {
  const pair = STATE_LABELS[state];
  return pair ? pair[locale === 'zh-CN' ? 0 : 1] : String(state || '');
}

export function operationTypeLabel(type, locale = 'zh-CN') {
  const pair = TYPE_LABELS[type];
  return pair ? pair[locale === 'zh-CN' ? 0 : 1] : String(type || '');
}

export function operationTone(state) {
  if (['succeeded', 'delivered'].includes(state)) return 'good';
  if (['failed', 'rejected', 'expired'].includes(state)) return 'danger';
  if (state === 'outcome_unknown') return 'warn';
  if (['queued', 'dispatched', 'submitted', 'sent', 'prepared'].includes(state)) return 'pending';
  return 'neutral';
}

export function evidenceSummary(operation, locale = 'zh-CN') {
  const ev = operation?.evidence || {};
  const parts = [];
  if (ev.reason) parts.push(String(ev.reason));
  if (Number.isFinite(ev.deletedCount)) parts.push((locale === 'zh-CN' ? '删除 ' : 'deleted ') + ev.deletedCount);
  if (ev.smsEpochAfter !== undefined) parts.push('epoch ' + ev.smsEpochAfter);
  if (ev.lifecycleStatus) parts.push(String(ev.lifecycleStatus));
  if (ev.pendingKeyId) parts.push((locale === 'zh-CN' ? '待激活密钥 ' : 'pending key ') + String(ev.pendingKeyId).slice(0, 16));
  if (ev.keyId) parts.push((locale === 'zh-CN' ? '密钥 ' : 'key ') + String(ev.keyId).slice(0, 16));
  if (ev.requestedVersion) parts.push((locale === 'zh-CN' ? '目标版本 ' : 'target ') + ev.requestedVersion);
  if (ev.updaterPhase) parts.push(String(ev.updaterPhase));
  if (ev.otaStage || ev.deviceStage) parts.push(String(ev.otaStage || ev.deviceStage));
  if (ev.purged) parts.push(locale === 'zh-CN' ? '记录已清理（仅保留元数据）' : 'history purged (metadata only)');
  return parts.slice(0, 4).join(' · ');
}

export function filterOperations(operations, { type = 'all', state = 'all', query = '' } = {}) {
  const needle = String(query || '').trim().toLowerCase();
  return (operations || []).filter(op => {
    if (type !== 'all' && op.type !== type) return false;
    if (state !== 'all' && op.state !== state) return false;
    if (!needle) return true;
    return [op.operationId, op.type, op.subject?.id, op.state, op.evidence?.reason]
      .filter(Boolean).some(value => String(value).toLowerCase().includes(needle));
  });
}

export function operationCounts(operations) {
  const counts = { pending: 0, attention: 0, done: 0 };
  for (const op of operations || []) {
    const tone = operationTone(op.state);
    if (tone === 'pending') counts.pending++;
    else if (tone === 'warn' || tone === 'danger') counts.attention++;
    else if (tone === 'good') counts.done++;
  }
  return counts;
}

/**
 * Render the operation journal panel. All user-controlled strings are escaped.
 * Evidence is metadata-only and never includes SMS content or secret values.
 */
export function renderOperationsPanel(operations, {
  locale = 'zh-CN', escapeHtml = v => String(v ?? ''), fmtTime = () => '',
  type = 'all', state = 'all', query = '',
} = {}) {
  const zh = locale === 'zh-CN';
  const all = operations || [];
  const typeOptions = [...new Set(all.map(op => op.type))].sort();
  const stateOptions = ['all', ...new Set(all.map(op => op.state))];
  const effectiveType = type === 'all' || typeOptions.includes(type) ? type : 'all';
  const effectiveState = stateOptions.includes(state) ? state : 'all';
  const filtered = filterOperations(all, { type: effectiveType, state: effectiveState, query });
  const counts = operationCounts(all);
  const typeSelect = `<option value="all">${zh ? '全部类型' : 'All types'}</option>` +
    typeOptions.map(t => `<option value="${escapeHtml(t)}"${t === effectiveType ? ' selected' : ''}>${escapeHtml(operationTypeLabel(t, locale))}</option>`).join('');
  const stateSelect = stateOptions.map(s => `<option value="${escapeHtml(s)}"${s === effectiveState ? ' selected' : ''}>${s === 'all' ? (zh ? '全部状态' : 'All states') : escapeHtml(operationStateLabel(s, locale))}</option>`).join('');
  const rows = filtered.length ? filtered.map(op => {
    const tone = operationTone(op.state);
    const summary = evidenceSummary(op, locale);
    const subjectName = op.subject?.kind === 'device' ? escapeHtml(op.subject.id.slice(0, 8)) : escapeHtml(op.subject?.id || '');
    return `<article class="operation-row" data-operation-id="${escapeHtml(op.operationId)}" data-tone="${tone}">
      <div class="operation-marker" aria-hidden="true"></div>
      <div class="operation-body">
        <div class="operation-headline"><strong>${escapeHtml(operationTypeLabel(op.type, locale))}</strong>
          <span class="operation-state" data-tone="${tone}"><span class="operation-dot" aria-hidden="true"></span>${escapeHtml(operationStateLabel(op.state, locale))}</span></div>
        <p class="operation-meta">${escapeHtml(op.subject?.kind || '')} · ${subjectName} · ${escapeHtml(fmtTime(op.updatedAt || op.createdAt))}</p>
        ${summary ? `<p class="operation-evidence">${escapeHtml(summary)}</p>` : ''}
        <code class="operation-id">${escapeHtml(op.operationId)}</code>
      </div>
    </article>`;
  }).join('') : `<div class="operation-empty"><strong>${zh ? '当前筛选下没有操作记录' : 'No operations match this filter'}</strong><p>${zh ? '发送短信、管理节点或更新设备后会在这里留下可恢复的操作证据。' : 'Sends, device lifecycle actions and updates leave recoverable metadata evidence here.'}</p></div>`;
  return `<div class="operation-journal">
    <div class="operation-toolbar">
      <div class="operation-stats">
        <span class="operation-stat" data-tone="pending"><b>${counts.pending}</b>${zh ? '进行中' : 'active'}</span>
        <span class="operation-stat" data-tone="warn"><b>${counts.attention}</b>${zh ? '需关注' : 'attention'}</span>
        <span class="operation-stat" data-tone="good"><b>${counts.done}</b>${zh ? '已完成' : 'done'}</span>
      </div>
      <div class="operation-filters">
        <label class="sr-only" for="operationSearch">${zh ? '搜索操作' : 'Search operations'}</label>
        <input id="operationSearch" class="operation-search" type="search" value="${escapeHtml(query)}" placeholder="${zh ? '按编号或类型筛选…' : 'Filter by ID or type…'}">
        <select id="operationTypeFilter" aria-label="${zh ? '操作类型' : 'Operation type'}">${typeSelect}</select>
        <select id="operationStateFilter" aria-label="${zh ? '操作状态' : 'Operation state'}">${stateSelect}</select>
      </div>
    </div>
    <div class="operation-list" aria-live="polite">${rows}</div>
  </div>`;
}
