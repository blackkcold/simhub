PRAGMA journal_mode=WAL;
PRAGMA foreign_keys=ON;

CREATE TABLE IF NOT EXISTS enrollment_tokens(
  id TEXT PRIMARY KEY,
  token_hash TEXT NOT NULL UNIQUE,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  used_at INTEGER,
  node_type TEXT NOT NULL DEFAULT 'android',
  capabilities_json TEXT NOT NULL DEFAULT '[]',
  key_id TEXT NOT NULL DEFAULT '',
  wrapped_key_json TEXT NOT NULL DEFAULT '{}',
  bootstrap_envelope_json TEXT NOT NULL DEFAULT '{}',
  bootstrap_hash TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS admin_sessions(
  token_hash TEXT PRIMARY KEY,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL,
  ip TEXT NOT NULL DEFAULT '',
  admin_fingerprint TEXT NOT NULL DEFAULT '',
  elevated_until INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_admin_sessions_expiry ON admin_sessions(expires_at);

CREATE TABLE IF NOT EXISTS devices(
  id TEXT PRIMARY KEY,
  token_hash TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL,
  group_name TEXT NOT NULL DEFAULT '',
  model TEXT NOT NULL DEFAULT '',
  os_version TEXT NOT NULL DEFAULT '',
  app_version TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  last_seen_at INTEGER,
  revoked_at INTEGER,
  node_type TEXT NOT NULL DEFAULT 'android',
  capabilities_json TEXT NOT NULL DEFAULT '[]',
  key_id TEXT NOT NULL DEFAULT '',
  wrapped_key_json TEXT NOT NULL DEFAULT '{}',
  pending_key_id TEXT NOT NULL DEFAULT '',
  pending_wrapped_key_json TEXT NOT NULL DEFAULT '{}',
  token_issued_at INTEGER NOT NULL DEFAULT 0,
  pending_token_hash TEXT NOT NULL DEFAULT '',
  pending_token_expires_at INTEGER NOT NULL DEFAULT 0,
  sms_purged_before INTEGER NOT NULL DEFAULT 0,
  sms_epoch INTEGER NOT NULL DEFAULT 0,
  reset_requested_at INTEGER NOT NULL DEFAULT 0,
  reset_source TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS events(
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  kind TEXT NOT NULL,
  occurred_at INTEGER NOT NULL,
  received_at INTEGER NOT NULL,
  subscription_id TEXT NOT NULL DEFAULT '',
  has_otp INTEGER NOT NULL DEFAULT 0,
  metadata_json TEXT NOT NULL DEFAULT '{}',
  ciphertext_json TEXT NOT NULL,
  FOREIGN KEY(device_id) REFERENCES devices(id),
  UNIQUE(device_id,id)
);
-- Prevent queued/replayed location events from resurrecting coordinates after consent withdrawal.
CREATE TABLE IF NOT EXISTS location_purge(
  device_id TEXT PRIMARY KEY,
  purged_at INTEGER NOT NULL,
  active_epoch TEXT NOT NULL DEFAULT '',
  FOREIGN KEY(device_id) REFERENCES devices(id)
);
-- Retain delete compatibility with earlier Relay versions after a rollback.
CREATE TRIGGER IF NOT EXISTS delete_device_location_purge
BEFORE DELETE ON devices BEGIN
  DELETE FROM location_purge WHERE device_id=OLD.id;
END;
CREATE INDEX IF NOT EXISTS idx_events_device_seq ON events(device_id,seq);
CREATE INDEX IF NOT EXISTS idx_events_kind_seq ON events(kind,seq);
CREATE INDEX IF NOT EXISTS idx_events_occurred_seq ON events(occurred_at DESC,seq DESC);

CREATE TABLE IF NOT EXISTS commands(
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  id TEXT NOT NULL UNIQUE,
  device_id TEXT NOT NULL,
  type TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  idempotency_key TEXT NOT NULL,
  ciphertext_json TEXT NOT NULL,
  state TEXT NOT NULL DEFAULT 'queued',
  ack_at INTEGER,
  result_json TEXT NOT NULL DEFAULT '{}',
  FOREIGN KEY(device_id) REFERENCES devices(id),
  UNIQUE(device_id,idempotency_key)
);
CREATE INDEX IF NOT EXISTS idx_commands_device_state ON commands(device_id,state,seq);

-- Explicit SMS deletion removes content, but must not make a previously
-- accepted command dispatchable again after a lost Controller response.
-- No ciphertext, result JSON, phone number or message text belongs here.
CREATE TABLE IF NOT EXISTS command_tombstones(
  id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL,
  command_seq INTEGER NOT NULL,
  type TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  idempotency_key TEXT NOT NULL,
  state TEXT NOT NULL,
  ack_at INTEGER,
  purged_at INTEGER NOT NULL,
  retain_until INTEGER NOT NULL,
  FOREIGN KEY(device_id) REFERENCES devices(id),
  UNIQUE(device_id,idempotency_key),
  CHECK(retain_until>expires_at)
);
CREATE INDEX IF NOT EXISTS idx_command_tombstones_retention ON command_tombstones(retain_until);

-- Unified metadata-only operation ledger for non-command Relay mutations.
-- Command-backed operations remain in commands/command_tombstones and are
-- projected by server/operations.py. No SMS content, phone number, token,
-- ciphertext or key material belongs in evidence_json.
CREATE TABLE IF NOT EXISTS operations(
  id TEXT PRIMARY KEY,
  type TEXT NOT NULL,
  subject_kind TEXT NOT NULL,
  subject_id TEXT NOT NULL,
  actor_kind TEXT NOT NULL DEFAULT '',
  actor_id_safe TEXT NOT NULL DEFAULT '',
  state TEXT NOT NULL CHECK(state IN ('queued','dispatched','submitted','sent','delivered','succeeded','failed','rejected','expired','outcome_unknown')),
  request_hash TEXT NOT NULL DEFAULT '',
  idempotency_key TEXT NOT NULL DEFAULT '',
  command_id TEXT NOT NULL DEFAULT '',
  evidence_json TEXT NOT NULL DEFAULT '{}',
  revision INTEGER NOT NULL DEFAULT 1,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL DEFAULT 0,
  retain_until INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_operations_subject ON operations(subject_kind,subject_id,updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_operations_type_state ON operations(type,state);
CREATE INDEX IF NOT EXISTS idx_operations_retention ON operations(retain_until);
CREATE INDEX IF NOT EXISTS idx_operations_command ON operations(command_id);

-- Global retention purge cutoff: re-uploaded events at or before this time
-- are suppressed without reusing the SMS occurred_at privacy fence.
CREATE TABLE IF NOT EXISTS event_purge_fence(
  id INTEGER PRIMARY KEY CHECK(id=1),
  purged_before INTEGER NOT NULL DEFAULT 0,
  updated_at INTEGER NOT NULL DEFAULT 0
);
INSERT OR IGNORE INTO event_purge_fence(id,purged_before,updated_at) VALUES(1,0,0);
-- Also suppress purged event re-insertion by earlier Relay binaries during a code-only rollback.
CREATE TRIGGER IF NOT EXISTS reject_purged_event_insert
BEFORE INSERT ON events
WHEN EXISTS(SELECT 1 FROM event_purge_fence WHERE id=1 AND purged_before>0)
  AND NEW.occurred_at <= (SELECT purged_before FROM event_purge_fence WHERE id=1)
BEGIN
  SELECT RAISE(ABORT,'event_purged');
END;
-- Also fence inserts by earlier Relay binaries during a code-only rollback.
CREATE TRIGGER IF NOT EXISTS reject_purged_command_insert
BEFORE INSERT ON commands
WHEN EXISTS(SELECT 1 FROM command_tombstones WHERE id=NEW.id
  OR (device_id=NEW.device_id AND idempotency_key=NEW.idempotency_key))
BEGIN
  SELECT RAISE(ABORT,'command_purged');
END;
CREATE TRIGGER IF NOT EXISTS delete_device_command_tombstones
BEFORE DELETE ON devices BEGIN
  DELETE FROM command_tombstones WHERE device_id=OLD.id;
END;

CREATE TABLE IF NOT EXISTS device_state(
  device_id TEXT PRIMARY KEY,
  state_json TEXT NOT NULL,
  updated_at INTEGER NOT NULL,
  FOREIGN KEY(device_id) REFERENCES devices(id)
);

CREATE TABLE IF NOT EXISTS subscriptions(
  id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL,
  android_sub_id TEXT NOT NULL,
  slot_index INTEGER NOT NULL DEFAULT -1,
  carrier_name TEXT NOT NULL DEFAULT '',
  display_name TEXT NOT NULL DEFAULT '',
  is_embedded INTEGER NOT NULL DEFAULT 0,
  state_json TEXT NOT NULL DEFAULT '{}',
  first_seen_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL,
  FOREIGN KEY(device_id) REFERENCES devices(id),
  UNIQUE(device_id,android_sub_id)
);
CREATE INDEX IF NOT EXISTS idx_subscriptions_device ON subscriptions(device_id,last_seen_at);

CREATE TABLE IF NOT EXISTS audit(
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  occurred_at INTEGER NOT NULL,
  action TEXT NOT NULL,
  target TEXT NOT NULL DEFAULT '',
  result TEXT NOT NULL,
  ip TEXT NOT NULL DEFAULT ''
);


CREATE TABLE IF NOT EXISTS channels(
  id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL,
  local_id TEXT NOT NULL DEFAULT '',
  kind TEXT NOT NULL DEFAULT 'sim',
  revision INTEGER NOT NULL DEFAULT 1,
  slot_index INTEGER NOT NULL DEFAULT -1,
  carrier_name TEXT NOT NULL DEFAULT '',
  display_name TEXT NOT NULL DEFAULT '',
  state_json TEXT NOT NULL DEFAULT '{}',
  first_seen_at INTEGER NOT NULL,
  last_seen_at INTEGER NOT NULL,
  FOREIGN KEY(device_id) REFERENCES devices(id),
  UNIQUE(device_id,id)
);
CREATE INDEX IF NOT EXISTS idx_channels_device ON channels(device_id,last_seen_at);

-- A single bootstrap administrator has multiple discoverable FIDO2 passkeys.
-- Public verification keys are NOT Vault encryption keys.
CREATE TABLE IF NOT EXISTS admin_passkeys(
  credential_id TEXT PRIMARY KEY,
  public_key BLOB NOT NULL,
  sign_count INTEGER NOT NULL DEFAULT 0,
  label TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  last_used_at INTEGER
);
CREATE TABLE IF NOT EXISTS passkey_challenges(
  id TEXT PRIMARY KEY,
  challenge TEXT NOT NULL,
  kind TEXT NOT NULL,
  username TEXT NOT NULL,
  session_hash TEXT NOT NULL DEFAULT '',
  expires_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_passkey_challenges_expiry ON passkey_challenges(expires_at);

-- Vault-wrapped historical Node Keys (Relay cannot decrypt any key).
-- Preserve old ciphertext readability when the node completes a key rotation.
CREATE TABLE IF NOT EXISTS device_key_history(
  device_id TEXT NOT NULL,
  key_id TEXT NOT NULL,
  wrapped_key_json TEXT NOT NULL,
  archived_at INTEGER NOT NULL,
  PRIMARY KEY(device_id,key_id),
  FOREIGN KEY(device_id) REFERENCES devices(id)
);
CREATE INDEX IF NOT EXISTS idx_key_history_recent ON device_key_history(device_id,archived_at DESC);

-- Expiring minimal acknowledgements for devices deleted while offline.
CREATE TABLE IF NOT EXISTS device_reset_tombstones(
  device_id TEXT NOT NULL,
  token_hash TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY(device_id,token_hash)
);
CREATE INDEX IF NOT EXISTS idx_reset_tombstones_expiry ON device_reset_tombstones(expires_at);

-- Device-initiated pairing: only opaque, time-limited proofs are stored.
CREATE TABLE IF NOT EXISTS pairing_requests(
  id TEXT PRIMARY KEY,
  code_hash TEXT NOT NULL UNIQUE,
  poll_token_hash TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL DEFAULT '',
  model TEXT NOT NULL DEFAULT '',
  os_version TEXT NOT NULL DEFAULT '',
  app_version TEXT NOT NULL DEFAULT '',
  device_public_key TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  state TEXT NOT NULL DEFAULT 'pending',
  attempts INTEGER NOT NULL DEFAULT 0,
  device_id TEXT NOT NULL,
  device_token_hash TEXT NOT NULL DEFAULT '',
  key_id TEXT NOT NULL DEFAULT '',
  wrapped_key_json TEXT NOT NULL DEFAULT '{}',
  envelope_json TEXT NOT NULL DEFAULT '{}',
  complete_proof_hash TEXT NOT NULL DEFAULT ''
);
CREATE INDEX IF NOT EXISTS idx_pairing_requests_expiry ON pairing_requests(expires_at);

-- The first factor never grants a session; a short, single-use challenge gates OTP.
CREATE TABLE IF NOT EXISTS admin_login_challenges(
  token_hash TEXT PRIMARY KEY,
  ip TEXT NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  auth_fingerprint TEXT NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_login_challenges_expiry ON admin_login_challenges(expires_at);

CREATE TABLE IF NOT EXISTS admin_credentials(
  username TEXT PRIMARY KEY,
  password_hash TEXT NOT NULL,
  changed_at INTEGER NOT NULL
);

-- P2P replies remain encrypted under a separate pair key, expire quickly, and
-- never enter the SMS event store or shared Vault.
CREATE TABLE IF NOT EXISTS peer_rpc_responses(
  device_id TEXT NOT NULL REFERENCES devices(id) ON DELETE CASCADE,
  command_id TEXT NOT NULL,
  frame_json TEXT NOT NULL,
  expires_at INTEGER NOT NULL,
  PRIMARY KEY(device_id,command_id)
);
CREATE INDEX IF NOT EXISTS idx_peer_rpc_responses_expiry ON peer_rpc_responses(expires_at);

-- Center-auxiliary peer signaling: opaque, pair-encrypted OFFER/ANSWER/ICE
-- envelopes with independent quotas. Never enters commands or PeerRpc dispatch.
CREATE TABLE IF NOT EXISTS peer_signal_challenges(
  id TEXT PRIMARY KEY,
  role TEXT NOT NULL,
  device_id TEXT NOT NULL,
  binding_id TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_peer_signal_challenges_expiry ON peer_signal_challenges(expires_at);
CREATE TABLE IF NOT EXISTS peer_signal_bindings(
  binding_id TEXT PRIMARY KEY,
  device_id TEXT NOT NULL,
  node_id TEXT NOT NULL,
  node_public_key TEXT NOT NULL,
  controller_peer_id TEXT NOT NULL,
  controller_public_key TEXT NOT NULL,
  consent_revision INTEGER NOT NULL,
  allowed INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  UNIQUE(device_id, controller_peer_id)
);
CREATE INDEX IF NOT EXISTS idx_peer_signal_bindings_device ON peer_signal_bindings(device_id);
CREATE INDEX IF NOT EXISTS idx_peer_signal_bindings_expiry ON peer_signal_bindings(expires_at);
CREATE TABLE IF NOT EXISTS peer_signal_sessions(
  session_id TEXT PRIMARY KEY,
  binding_id TEXT NOT NULL,
  device_id TEXT NOT NULL,
  controller_peer_id TEXT NOT NULL,
  center_id TEXT NOT NULL DEFAULT '',
  revision INTEGER NOT NULL,
  controller_token_hash TEXT NOT NULL DEFAULT '',
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  controller_joined_at INTEGER NOT NULL DEFAULT 0,
  node_joined_at INTEGER NOT NULL DEFAULT 0,
  closed_at INTEGER NOT NULL DEFAULT 0,
  last_seq_node INTEGER NOT NULL DEFAULT 0,
  last_seq_controller INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_peer_signal_sessions_device ON peer_signal_sessions(device_id, expires_at);
CREATE INDEX IF NOT EXISTS idx_peer_signal_sessions_expiry ON peer_signal_sessions(expires_at);
CREATE TABLE IF NOT EXISTS peer_signal_frames(
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  session_id TEXT NOT NULL,
  direction TEXT NOT NULL,
  message_id TEXT NOT NULL,
  digest TEXT NOT NULL,
  frame_json TEXT NOT NULL,
  size INTEGER NOT NULL,
  created_at INTEGER NOT NULL,
  expires_at INTEGER NOT NULL,
  acked INTEGER NOT NULL DEFAULT 0,
  UNIQUE(session_id, direction, message_id)
);
CREATE INDEX IF NOT EXISTS idx_peer_signal_frames_session ON peer_signal_frames(session_id, direction, acked, seq);
CREATE INDEX IF NOT EXISTS idx_peer_signal_frames_expiry ON peer_signal_frames(expires_at);
