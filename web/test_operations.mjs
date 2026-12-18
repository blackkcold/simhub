import assert from 'node:assert/strict';
import {
  CANONICAL_STATES, LOCAL_PHASES, LOCAL_STATES, outcomeFor,
  transitionDisposition, commandOperationId, requestHash, sanitizeEvidence,
  normalizeOperation, isLocalOnlyState,
} from './operations.js';

assert.deepEqual(CANONICAL_STATES, [
  'queued', 'dispatched', 'submitted', 'sent', 'delivered',
  'succeeded', 'failed', 'rejected', 'expired', 'outcome_unknown',
]);
assert.deepEqual(LOCAL_PHASES, ['prepared', 'submitting', 'uncertain', 'observed']);
assert.deepEqual(LOCAL_STATES, ['prepared', 'acceptance_unknown', 'awaiting_receipt', 'expired_unconfirmed']);
for (const value of ['prepared', 'acceptance_unknown', 'awaiting_receipt', 'expired_unconfirmed', 'claimed']) {
  assert.ok(!CANONICAL_STATES.includes(value));
}
assert.equal(isLocalOnlyState('claimed'), true);
assert.equal(outcomeFor('queued'), 'pending');
assert.equal(outcomeFor('sent'), 'pending');
assert.equal(outcomeFor('delivered'), 'success');
assert.equal(outcomeFor('failed'), 'failure');
assert.equal(outcomeFor('outcome_unknown'), 'unknown');

assert.equal(transitionDisposition('queued', 'dispatched'), 'accepted');
assert.equal(transitionDisposition('submitted', 'outcome_unknown'), 'accepted');
assert.equal(transitionDisposition('sent', 'sent'), 'duplicate');
assert.equal(transitionDisposition('delivered', 'failed'), 'ignored');

assert.equal(commandOperationId('cmd-1', undefined), 'cmd-1');
assert.equal(commandOperationId('cmd-1', 'cmd-1'), 'cmd-1');
assert.throws(() => commandOperationId('cmd-1', 'other'), /operationId/);

const one = requestHash({ b: 2, a: 1, nested: { y: 2, x: 1 } });
const two = requestHash({ nested: { x: 1, y: 2 }, a: 1, b: 2 });
assert.equal(one, two);
assert.equal(one.length, 64);
assert.notEqual(one, requestHash({ a: 1, b: 3, nested: { x: 1, y: 2 } }));

const evidence = sanitizeEvidence('privacy.sms_purge', {
  smsEpochBefore: 2, smsEpochAfter: 3, deletedCount: 4, purgeAt: 1700000000, unknownField: 1,
});
assert.deepEqual(evidence, { smsEpochBefore: 2, smsEpochAfter: 3, deletedCount: 4, purgedAt: 1700000000 });
for (const [key, value] of [['message', 'secret SMS'], ['phone', '+1555'], ['token', 'raw'], ['ciphertext', 'opaque']]) {
  assert.throws(() => sanitizeEvidence('privacy.sms_purge', { [key]: value }), /evidence/, key);
}
assert.throws(() => sanitizeEvidence('sms.send', { body: 'hello' }), /evidence/);

const normalized = normalizeOperation({
  operationId: 'op-1', type: 'device.revoke',
  subject: { kind: 'device', id: 'dev-1' },
  state: 'succeeded', evidence: { lifecycleStatus: 'revoked', revokedAt: 10 },
  permission: { actorKind: 'admin', actorIdSafe: 'admin', stepUpRequired: true, stepUpVerifiedAt: 9 },
  revision: 2, createdAt: 1, updatedAt: 10, expiresAt: 0, retainUntil: 1000,
  localPhase: 'prepared', localState: 'acceptance_unknown', secret: 'nope',
});
assert.equal(normalized.v, 1);
assert.equal(normalized.outcome, 'success');
assert.deepEqual(normalized.evidence, { lifecycleStatus: 'revoked', revokedAt: 10 });
assert.ok(!('localPhase' in normalized));
assert.ok(!('secret' in normalized));

const base = { operationId: 'op-2', type: 'device.reset', subject: { kind: 'device', id: 'dev-2' },
  state: 'queued', evidence: {}, revision: 1, createdAt: 1, updatedAt: 1 };
assert.throws(() => normalizeOperation({ ...base, state: 'prepared' }), /state/);
assert.throws(() => normalizeOperation({ ...base, evidence: { body: 'sms' } }), /evidence/);
console.log('PASS: shared operation v1 contract mirrors server semantics');
