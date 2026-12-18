import assert from 'node:assert/strict';
import {
  operationStateLabel, operationTypeLabel, operationTone, evidenceSummary,
  filterOperations, operationCounts, renderOperationsPanel,
} from './operations-center.js';

const ops = [
  { operationId: 'op-sms-123456', type: 'sms.send', subject: { kind: 'device', id: 'device-abcdef123' },
    state: 'queued', evidence: { commandId: 'cmd-1' }, createdAt: 1, updatedAt: 2 },
  { operationId: 'op-purge-123456', type: 'privacy.sms_purge', subject: { kind: 'device', id: 'device-abcdef123' },
    state: 'succeeded', evidence: { deletedCount: 4, smsEpochAfter: 2, purged: true }, createdAt: 1, updatedAt: 5 },
  { operationId: 'op-unknown-123456', type: 'ota.install', subject: { kind: 'device', id: 'device-abcdef123' },
    state: 'outcome_unknown', evidence: { otaStage: 'verification_pending' }, createdAt: 1, updatedAt: 6 },
];

assert.equal(operationStateLabel('queued', 'zh-CN'), '排队中');
assert.equal(operationStateLabel('outcome_unknown', 'en-US'), 'Outcome unknown');
assert.equal(operationTypeLabel('privacy.sms_purge', 'zh-CN'), '清除短信');
assert.equal(operationTone('outcome_unknown'), 'warn');
assert.equal(operationTone('succeeded'), 'good');
assert.match(evidenceSummary(ops[1], 'zh-CN'), /删除 4/);
assert.match(evidenceSummary(ops[1], 'zh-CN'), /epoch 2/);
assert.equal(filterOperations(ops, { type: 'sms.send' }).length, 1);
assert.equal(filterOperations(ops, { state: 'succeeded' }).length, 1);
assert.equal(filterOperations(ops, { query: 'PURGE' }).length, 1);
assert.equal(filterOperations(ops, { type: 'sms.send', state: 'succeeded' }).length, 0);
assert.deepEqual(operationCounts(ops), { pending: 1, attention: 1, done: 1 });

let escaped = 'secret <script>';
const html = renderOperationsPanel([...ops, { ...ops[0], operationId: escaped, evidence: {} }], {
  locale: 'zh-CN', escapeHtml: v => String(v ?? '').replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c])),
  fmtTime: () => 'now', type: 'all', state: 'all', query: '',
});
assert.ok(html.includes('operation-journal'));
assert.ok(html.includes('operation-row'));
assert.ok(!html.includes('<script>'));
assert.ok(html.includes('&lt;script&gt;'));
assert.ok(html.includes('清除短信'));
const empty = renderOperationsPanel([], { locale: 'en-US' });
assert.ok(empty.includes('No operations match'));
// A filter value no longer present in the refreshed list must reset visually
// and in the filtered rows instead of showing an empty misleading table.
const staleFilter = renderOperationsPanel(ops, { locale: 'en-US', type: 'gone', state: 'gone' });
assert.ok(staleFilter.includes('op-sms-123456'));
assert.ok(staleFilter.includes('op-purge-123456'));
assert.ok(staleFilter.includes('op-unknown-123456'));
assert.ok(!staleFilter.includes('value="gone"'));
console.log('PASS: operation journal presentation, filtering and escaping');
