// Shared operation state/outcome/evidence contract (issue #120 R4, v1).
// Mirrors server/operations.py; no secrets or SMS content belong here.
export const OPERATION_SCHEMA_VERSION = 1;
export const CANONICAL_STATES = Object.freeze([
  'queued', 'dispatched', 'submitted', 'sent', 'delivered',
  'succeeded', 'failed', 'rejected', 'expired', 'outcome_unknown',
]);
export const CANONICAL_STATE_SET = new Set(CANONICAL_STATES);
export const OUTCOMES = Object.freeze(['pending', 'success', 'failure', 'unknown']);
const OUTCOME_BY_STATE = Object.freeze({
  queued: 'pending', dispatched: 'pending', submitted: 'pending', sent: 'pending',
  delivered: 'success', succeeded: 'success', failed: 'failure',
  rejected: 'failure', expired: 'failure', outcome_unknown: 'unknown',
});
export const LOCAL_PHASES = Object.freeze(['prepared', 'submitting', 'uncertain', 'observed']);
export const LOCAL_STATES = Object.freeze(['prepared', 'acceptance_unknown', 'awaiting_receipt', 'expired_unconfirmed']);
export const LOCAL_ERRORS = Object.freeze(['receipt_unavailable', 'command_not_found', 'original_request_expired', 'submission_response_unknown']);
const LOCAL_ONLY = new Set([...LOCAL_PHASES, ...LOCAL_STATES, 'claimed', 'indeterminate', 'unknown']);
const SUCCESSORS = {
  queued: new Set(['dispatched', 'submitted', 'sent', 'delivered', 'succeeded', 'failed', 'rejected', 'expired', 'outcome_unknown']),
  dispatched: new Set(['submitted', 'sent', 'delivered', 'succeeded', 'failed', 'rejected', 'expired', 'outcome_unknown']),
  submitted: new Set(['sent', 'delivered', 'succeeded', 'failed', 'outcome_unknown']),
  outcome_unknown: new Set(['submitted', 'sent', 'delivered', 'succeeded', 'failed', 'rejected', 'expired']),
  expired: new Set(['submitted', 'sent', 'delivered', 'succeeded', 'failed', 'rejected']),
  sent: new Set(['delivered', 'failed']),
  delivered: new Set(), succeeded: new Set(), failed: new Set(), rejected: new Set(),
};
export const COMMAND_BACKED_TYPES = Object.freeze([
  'sms.send', 'sms.restore_history', 'device.network_policy', 'ota.check', 'ota.install', 'ota.cancel',
]);
const ALLOWED_EVIDENCE_KEYS = new Set([
  'commandId', 'ackAt', 'reason', 'purged', 'purgedAt', 'smsEpochBefore',
  'smsEpochAfter', 'smsPurgedBefore', 'smsPurgedBeforeOccurredAt', 'deletedCount',
  'tombstones', 'commandTombstones', 'lifecycleStatus', 'resetRequestedAt',
  'revokedAt', 'keyId', 'pendingKeyId', 'tokenIssuedAt', 'pendingTokenExpiresAt',
  'targetVersion', 'targetVersionCode', 'installedVersionCode', 'deviceStage',
  'otaStage', 'updaterPhase', 'relayAccepted', 'route', 'sessionId',
  'receiptState', 'serverSequence', 'resetCompletedAt', 'deviceMayBeOffline',
  'requestedVersion', 'rotationRequired', 'expectedEpoch', 'epoch', 'epochBefore',
  'epochAfter', 'activeEpoch', 'purgedAt', 'eventCutoff', 'appliedVersion',
  'controllerIdSafe', 'revokedControllerId', 'vaultGeneration',
  'settingsRevision', 'passwordChangedAt', 'revokedAllAt', 'error', 'stage',
  'peerIdSafe', 'pairGeneration', 'operationCount', 'sharedDeleted',
  'cancelledCommands', 'renamed', 'revoked', 'pendingTokenRotation', 'requested',
  'approved',
]);
const FORBIDDEN_EVIDENCE_KEYS = new Set([
  'body', 'message', 'text', 'content', 'phone', 'phonenumber', 'recipient',
  'to', 'sender', 'address', 'otp', 'password', 'secret', 'token',
  'sessiontoken', 'ciphertext', 'privatekey', 'nodekey', 'vaultkey',
  'wrappedkey', 'wrappedkeyjson', 'pendingwrappedkey', 'providertoken',
  'admintoken', 'totpsecret', 'pairkey', 'smsbody',
]);
const MAX_EVIDENCE_STRING = 256;
const MAX_EVIDENCE_BYTES = 4096;
const ALIASES = { purgeAt: 'purgedAt' };

export function outcomeFor(state) {
  if (!(state in OUTCOME_BY_STATE)) throw new Error(`invalid canonical operation state: ${state}`);
  return OUTCOME_BY_STATE[state];
}
export function isLocalOnlyState(value) { return LOCAL_ONLY.has(value); }
export function transitionDisposition(current, desired) {
  if (!CANONICAL_STATE_SET.has(current) || !CANONICAL_STATE_SET.has(desired)) throw new Error('invalid canonical operation state');
  if (current === desired) return 'duplicate';
  return SUCCESSORS[current].has(desired) ? 'accepted' : 'ignored';
}
export function commandOperationId(commandId, operationId) {
  const command = String(commandId || '').trim();
  if (!command) throw new Error('commandId is required');
  const requested = String(operationId || '').trim();
  if (requested && requested !== command) throw new Error('operationId must equal commandId for command-backed operations');
  return command;
}
function canonicalJson(value) {
  if (Array.isArray(value)) return `[${value.map(canonicalJson).join(',')}]`;
  if (value && typeof value === 'object') {
    return `{${Object.keys(value).sort().map(k => `${JSON.stringify(k)}:${canonicalJson(value[k])}`).join(',')}}`;
  }
  return JSON.stringify(value ?? null);
}
// Minimal synchronous UTF-8 SHA-256 for browser and Node parity without async
// WebCrypto. The Relay remains the authoritative recomputation endpoint.
function sha256Hex(text) {
  const bytes = new TextEncoder().encode(text);
  const K = new Uint32Array([
    0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
    0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
    0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
    0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
    0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
    0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
    0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
    0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2,
  ]);
  const H = new Uint32Array([0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19]);
  const bitLength = bytes.length * 8;
  const paddedLength = (((bytes.length + 8) >> 6) + 1) << 6;
  const data = new Uint8Array(paddedLength);
  data.set(bytes); data[bytes.length] = 0x80;
  const view = new DataView(data.buffer);
  view.setUint32(paddedLength - 8, Math.floor(bitLength / 0x100000000));
  view.setUint32(paddedLength - 4, bitLength >>> 0);
  const rotr = (x, n) => (x >>> n) | (x << (32 - n));
  const W = new Uint32Array(64);
  for (let offset = 0; offset < paddedLength; offset += 64) {
    for (let i = 0; i < 16; i++) W[i] = view.getUint32(offset + i * 4);
    for (let i = 16; i < 64; i++) {
      const s0 = rotr(W[i - 15], 7) ^ rotr(W[i - 15], 18) ^ (W[i - 15] >>> 3);
      const s1 = rotr(W[i - 2], 17) ^ rotr(W[i - 2], 19) ^ (W[i - 2] >>> 10);
      W[i] = (W[i - 16] + s0 + W[i - 7] + s1) >>> 0;
    }
    let [a,b,c,d,e,f,g,h] = H;
    for (let i = 0; i < 64; i++) {
      const S1 = rotr(e, 6) ^ rotr(e, 11) ^ rotr(e, 25);
      const ch = (e & f) ^ (~e & g);
      const temp1 = (h + S1 + ch + K[i] + W[i]) >>> 0;
      const S0 = rotr(a, 2) ^ rotr(a, 13) ^ rotr(a, 22);
      const maj = (a & b) ^ (a & c) ^ (b & c);
      const temp2 = (S0 + maj) >>> 0;
      h = g; g = f; f = e; e = (d + temp1) >>> 0; d = c; c = b; b = a; a = (temp1 + temp2) >>> 0;
    }
    H[0]=(H[0]+a)>>>0; H[1]=(H[1]+b)>>>0; H[2]=(H[2]+c)>>>0; H[3]=(H[3]+d)>>>0;
    H[4]=(H[4]+e)>>>0; H[5]=(H[5]+f)>>>0; H[6]=(H[6]+g)>>>0; H[7]=(H[7]+h)>>>0;
  }
  return Array.from(H).map(v => v.toString(16).padStart(8, '0')).join('');
}
export function requestHash(payload) {
  return sha256Hex(canonicalJson(payload));
}
function forbiddenKey(key) {
  const raw = String(key);
  if (ALLOWED_EVIDENCE_KEYS.has(raw)) return false;
  const folded = raw.toLowerCase();
  if (FORBIDDEN_EVIDENCE_KEYS.has(folded)) return true;
  return (folded.includes('password') || folded.includes('secret') || folded.includes('ciphertext') || folded.includes('privatekey'));
}
export function sanitizeEvidence(operationType, evidence) {
  if (!operationType || typeof operationType !== 'string') throw new Error('operation type is required');
  if (!evidence) return {};
  if (typeof evidence !== 'object' || Array.isArray(evidence)) throw new Error('evidence must be an object');
  const cleaned = {};
  for (const [rawKey, value] of Object.entries(evidence)) {
    const key0 = String(rawKey);
    if (forbiddenKey(key0)) throw new Error(`forbidden evidence field: ${key0}`);
    const key = ALIASES[key0] || key0;
    if (!ALLOWED_EVIDENCE_KEYS.has(key)) continue;
    if (typeof value === 'string') {
      if (value.length > MAX_EVIDENCE_STRING) throw new Error(`evidence field too long: ${key}`);
      cleaned[key] = value;
    } else if (typeof value === 'boolean') cleaned[key] = value;
    else if (typeof value === 'number') {
      if (!Number.isFinite(value)) throw new Error(`invalid evidence number: ${key}`);
      cleaned[key] = value;
    } else if (value === null) cleaned[key] = null;
    else if (Array.isArray(value) || typeof value === 'object') {
      const encoded = JSON.stringify(value);
      if ([...encoded].length > MAX_EVIDENCE_STRING) throw new Error(`evidence field too large: ${key}`);
      cleaned[key] = value;
    } else throw new Error(`unsupported evidence value: ${key}`);
  }
  if (new TextEncoder().encode(JSON.stringify(cleaned)).length > MAX_EVIDENCE_BYTES) throw new Error('evidence exceeds size limit');
  return cleaned;
}
function sanitizePermission(permission) {
  if (!permission) return {};
  if (typeof permission !== 'object' || Array.isArray(permission)) throw new Error('permission must be an object');
  const result = {};
  if (permission.actorKind !== undefined) {
    if (!['admin', 'controller', 'device', 'peer', 'server', ''].includes(permission.actorKind)) throw new Error('invalid actorKind');
    if (permission.actorKind) result.actorKind = permission.actorKind;
  }
  if (permission.actorIdSafe) result.actorIdSafe = String(permission.actorIdSafe).slice(0, 128);
  if ('stepUpRequired' in permission) result.stepUpRequired = Boolean(permission.stepUpRequired);
  if ('stepUpVerifiedAt' in permission) {
    const value = permission.stepUpVerifiedAt;
    if (typeof value !== 'number' || !Number.isFinite(value)) throw new Error('invalid stepUpVerifiedAt');
    result.stepUpVerifiedAt = Math.trunc(value);
  }
  return result;
}
export function normalizeOperation(record) {
  if (!record || typeof record !== 'object' || Array.isArray(record)) throw new Error('operation must be an object');
  const operationId = String(record.operationId || '').trim();
  if (!operationId) throw new Error('operationId is required');
  const type = String(record.type || '').trim();
  if (!type) throw new Error('type is required');
  const subject = record.subject;
  if (!subject || !String(subject.kind || '').trim() || !String(subject.id || '').trim()) throw new Error('subject kind and id are required');
  const state = String(record.state || '').trim();
  if (!CANONICAL_STATE_SET.has(state)) throw new Error(`invalid operation state: ${state}`);
  const evidence = sanitizeEvidence(type, record.evidence || {});
  const revision = record.revision === undefined ? 1 : record.revision;
  if (!Number.isInteger(revision) || revision < 1) throw new Error('invalid operation revision');
  const normalized = {
    v: OPERATION_SCHEMA_VERSION, operationId, type,
    subject: { kind: String(subject.kind).trim(), id: String(subject.id).trim() },
    state, outcome: outcomeFor(state), evidence,
    permission: sanitizePermission(record.permission), revision,
    createdAt: Number(record.createdAt || 0), updatedAt: Number(record.updatedAt || 0),
    expiresAt: Number(record.expiresAt || 0), retainUntil: Number(record.retainUntil || 0),
  };
  if (record.commandId) normalized.commandId = String(record.commandId);
  return normalized;
}
