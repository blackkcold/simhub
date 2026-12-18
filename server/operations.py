"""Shared operation state/outcome/evidence contract (issue #120 R4, v1).

The Relay is authoritative for server-visible operations. Command-backed
operations reuse the existing commands/command_tombstones storage; this module
only defines the platform-neutral vocabulary and validators shared by Web,
Android and Relay. It intentionally contains no secret or SMS content fields.
"""
from __future__ import annotations

import hashlib
import json
from typing import Any, Mapping

OPERATION_SCHEMA_VERSION = 1

CANONICAL_STATES = (
    "queued", "dispatched", "submitted", "sent", "delivered",
    "succeeded", "failed", "rejected", "expired", "outcome_unknown",
)
CANONICAL_STATE_SET = frozenset(CANONICAL_STATES)
OUTCOMES = ("pending", "success", "failure", "unknown")
OUTCOME_BY_STATE = {
    "queued": "pending",
    "dispatched": "pending",
    "submitted": "pending",
    "sent": "pending",
    "delivered": "success",
    "succeeded": "success",
    "failed": "failure",
    "rejected": "failure",
    "expired": "failure",
    "outcome_unknown": "unknown",
}

LOCAL_PHASES = ("prepared", "submitting", "uncertain", "observed")
LOCAL_STATES = (
    "prepared", "acceptance_unknown", "awaiting_receipt", "expired_unconfirmed",
)
LOCAL_ERRORS = (
    "receipt_unavailable", "command_not_found", "original_request_expired",
    "submission_response_unknown",
)
LOCAL_ONLY_STATES = frozenset(LOCAL_PHASES + LOCAL_STATES + ("claimed", "indeterminate", "unknown"))

# Additional canonical transitions for non-command server operations. The
# ACK-facing subset matches the Relay's existing command state machine.
SUCCESSORS: dict[str, frozenset[str]] = {
    "queued": frozenset({
        "dispatched", "submitted", "sent", "delivered", "succeeded",
        "failed", "rejected", "expired", "outcome_unknown",
    }),
    "dispatched": frozenset({
        "submitted", "sent", "delivered", "succeeded", "failed",
        "rejected", "expired", "outcome_unknown",
    }),
    "submitted": frozenset({"sent", "delivered", "succeeded", "failed", "outcome_unknown"}),
    "outcome_unknown": frozenset({"submitted", "sent", "delivered", "succeeded", "failed", "rejected", "expired"}),
    "expired": frozenset({"submitted", "sent", "delivered", "succeeded", "failed", "rejected"}),
    "sent": frozenset({"delivered", "failed"}),
    "delivered": frozenset(),
    "succeeded": frozenset(),
    "failed": frozenset(),
    "rejected": frozenset(),
}
TERMINAL_STATES = frozenset({"delivered", "succeeded", "failed", "rejected"})

COMMAND_BACKED_TYPES = frozenset({
    "sms.send", "sms.restore_history", "device.network_policy", "ota.check", "ota.install", "ota.cancel",
})
SUPPORTED_OPERATION_TYPES = frozenset({
    *COMMAND_BACKED_TYPES,
    "node_key.rotate", "device.reset", "device.revoke", "device.delete",
    "device.rename", "device.token.rotate", "device.reset_complete",
    "privacy.sms_purge", "privacy.location_purge", "privacy.events_purge",
    "pool.request", "pool.authorize", "pool.revoke", "pool.rotate",
    "server.update.apply", "server.update.ignore",
})

# Only safe metadata may cross the Relay boundary. Anything else is dropped.
ALLOWED_EVIDENCE_KEYS = frozenset({
    "commandId", "ackAt", "reason", "purged", "purgedAt", "smsEpochBefore",
    "smsEpochAfter", "smsPurgedBefore", "smsPurgedBeforeOccurredAt", "deletedCount",
    "tombstones", "commandTombstones", "lifecycleStatus", "resetRequestedAt",
    "revokedAt", "keyId", "pendingKeyId", "tokenIssuedAt", "pendingTokenExpiresAt",
    "targetVersion", "targetVersionCode", "installedVersionCode", "deviceStage",
    "otaStage", "updaterPhase", "relayAccepted", "route", "sessionId",
    "receiptState", "serverSequence", "resetCompletedAt", "deviceMayBeOffline",
    "requestedVersion", "rotationRequired", "expectedEpoch", "epoch", "epochBefore",
    "epochAfter", "activeEpoch", "purgeAt", "eventCutoff", "appliedVersion",
    "controllerIdSafe", "revokedControllerId", "vaultGeneration",
    "settingsRevision", "passwordChangedAt", "revokedAllAt", "error", "stage",
    "peerIdSafe", "pairGeneration", "operationCount", "sharedDeleted",
    "cancelledCommands", "renamed", "revoked", "pendingTokenRotation", "requested",
    "approved",
})

# Keys that must never be accepted as evidence even if a caller supplies them.
FORBIDDEN_EVIDENCE_KEYS = frozenset({
    "body", "message", "text", "content", "phone", "phoneNumber", "recipient",
    "to", "sender", "address", "otp", "password", "secret", "token",
    "sessionToken", "ciphertext", "privateKey", "nodeKey", "vaultKey",
    "wrappedKey", "wrappedKeyJson", "pendingWrappedKey", "providerToken",
    "adminToken", "totpSecret", "pairKey", "smsBody",
})
MAX_EVIDENCE_STRING = 256
MAX_EVIDENCE_BYTES = 4096

ALIASES = {"purgeAt": "purgedAt"}


def outcome_for(state: str) -> str:
    """Return the deterministic outcome for a canonical state."""
    if state not in OUTCOME_BY_STATE:
        raise ValueError(f"invalid canonical operation state: {state}")
    return OUTCOME_BY_STATE[state]


def is_local_only_state(value: str) -> bool:
    """True when a client/node-only value must never be sent as canonical state."""
    return value in LOCAL_ONLY_STATES


def transition_disposition(current: str, desired: str) -> str:
    """Classify a state transition as accepted, duplicate or ignored."""
    if current not in CANONICAL_STATE_SET or desired not in CANONICAL_STATE_SET:
        raise ValueError("invalid canonical operation state")
    if current == desired:
        return "duplicate"
    return "accepted" if desired in SUCCESSORS[current] else "ignored"


def command_operation_id(command_id: str, operation_id: str | None = None) -> str:
    """Command-backed operations must use the immutable command ID."""
    command_id = str(command_id or "").strip()
    if not command_id:
        raise ValueError("commandId is required")
    requested = str(operation_id or "").strip()
    if requested and requested != command_id:
        raise ValueError("operationId must equal commandId for command-backed operations")
    return command_id


def request_hash(payload: Mapping[str, Any]) -> str:
    """Canonical request fingerprint used for operation replay/mismatch checks."""
    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":"),
                           ensure_ascii=False, default=str)
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _looks_forbidden(key: str) -> bool:
    if key in ALLOWED_EVIDENCE_KEYS:
        return False
    folded = key.casefold()
    if folded in {k.casefold() for k in FORBIDDEN_EVIDENCE_KEYS}:
        return True
    return any(part in folded for part in ("password", "secret", "ciphertext", "privatekey")) and folded not in {
        "reason", "purged", "purgedat",
    }


def sanitize_evidence(operation_type: str, evidence: Mapping[str, Any] | None) -> dict[str, Any]:
    """Keep only bounded metadata allowlist fields; reject secret-bearing keys."""
    if not operation_type or not isinstance(operation_type, str):
        raise ValueError("operation type is required")
    if evidence is None:
        return {}
    if not isinstance(evidence, Mapping):
        raise ValueError("evidence must be an object")
    cleaned: dict[str, Any] = {}
    for raw_key, value in evidence.items():
        key = str(raw_key)
        if _looks_forbidden(key):
            raise ValueError(f"forbidden evidence field: {key}")
        key = ALIASES.get(key, key)
        if key not in ALLOWED_EVIDENCE_KEYS:
            continue
        if isinstance(value, str):
            if len(value) > MAX_EVIDENCE_STRING:
                raise ValueError(f"evidence field too long: {key}")
            cleaned[key] = value
        elif isinstance(value, bool):
            cleaned[key] = value
        elif isinstance(value, (int, float)) and not isinstance(value, bool):
            if value != value or value in (float("inf"), float("-inf")):
                raise ValueError(f"invalid evidence number: {key}")
            cleaned[key] = value
        elif value is None:
            cleaned[key] = None
        elif isinstance(value, (list, dict)):
            encoded = json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
            if len(encoded) > MAX_EVIDENCE_STRING:
                raise ValueError(f"evidence field too large: {key}")
            cleaned[key] = value
        else:
            raise ValueError(f"unsupported evidence value: {key}")
    if len(json.dumps(cleaned, sort_keys=True, separators=(",", ":"), ensure_ascii=False)) > MAX_EVIDENCE_BYTES:
        raise ValueError("evidence exceeds size limit")
    return cleaned


def sanitize_permission(permission: Mapping[str, Any] | None) -> dict[str, Any]:
    if permission is None:
        return {}
    if not isinstance(permission, Mapping):
        raise ValueError("permission must be an object")
    result: dict[str, Any] = {}
    actor_kind = permission.get("actorKind") or ""
    if actor_kind not in {"admin", "controller", "device", "peer", "server", ""}:
        raise ValueError("invalid actorKind")
    if actor_kind:
        result["actorKind"] = actor_kind
    actor_id = str(permission.get("actorIdSafe", ""))[:128]
    if actor_id:
        result["actorIdSafe"] = actor_id
    if "stepUpRequired" in permission:
        result["stepUpRequired"] = bool(permission.get("stepUpRequired"))
    if "stepUpVerifiedAt" in permission:
        value = permission.get("stepUpVerifiedAt")
        if not isinstance(value, (int, float)) or isinstance(value, bool):
            raise ValueError("invalid stepUpVerifiedAt")
        result["stepUpVerifiedAt"] = int(value)
    return result


def normalize_operation(record: Mapping[str, Any]) -> dict[str, Any]:
    """Validate and normalize an operation record for sharing/read models."""
    if not isinstance(record, Mapping):
        raise ValueError("operation must be an object")
    operation_id = str(record.get("operationId", "")).strip()
    if not operation_id:
        raise ValueError("operationId is required")
    operation_type = str(record.get("type", "")).strip()
    if not operation_type:
        raise ValueError("type is required")
    subject = record.get("subject")
    if not isinstance(subject, Mapping) or not str(subject.get("kind", "")).strip() or not str(subject.get("id", "")).strip():
        raise ValueError("subject kind and id are required")
    state = str(record.get("state", "")).strip()
    if state not in CANONICAL_STATE_SET:
        raise ValueError(f"invalid operation state: {state}")
    evidence = sanitize_evidence(operation_type, record.get("evidence") or {})
    permission = sanitize_permission(record.get("permission"))
    revision = record.get("revision", 1)
    if not isinstance(revision, int) or isinstance(revision, bool) or revision < 1:
        raise ValueError("invalid operation revision")
    normalized: dict[str, Any] = {
        "v": OPERATION_SCHEMA_VERSION,
        "operationId": operation_id,
        "type": operation_type,
        "subject": {"kind": str(subject.get("kind")).strip(), "id": str(subject.get("id")).strip()},
        "state": state,
        "outcome": outcome_for(state),
        "evidence": evidence,
        "permission": permission,
        "revision": revision,
        "createdAt": int(record.get("createdAt", 0) or 0),
        "updatedAt": int(record.get("updatedAt", 0) or 0),
        "expiresAt": int(record.get("expiresAt", 0) or 0),
        "retainUntil": int(record.get("retainUntil", 0) or 0),
    }
    if record.get("commandId"):
        normalized["commandId"] = str(record["commandId"])
    if "canonicalState" in record and record.get("canonicalState") is None:
        normalized["canonicalState"] = None
    if record.get("localPhase") is not None or record.get("localState") is not None:
        # Local-only values are intentionally never serialized by the Relay or
        # shared evidence layer. Clients keep them in their encrypted journals.
        pass
    return normalized


# ---- Relay operation ledger helpers (stdlib + SQLite only) ----

import uuid as _uuid


class OperationConflict(ValueError):
    """Same operation identity was reused with different scope or payload."""


def _json_evidence(value: Any) -> str:
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def operation_row(row: Any) -> dict[str, Any]:
    evidence = json.loads(row["evidence_json"] or "{}")
    record: dict[str, Any] = {
        "operationId": row["id"],
        "type": row["type"],
        "subject": {"kind": row["subject_kind"], "id": row["subject_id"]},
        "state": row["state"],
        "evidence": evidence,
        "permission": {
            "actorKind": row["actor_kind"] or "",
            "actorIdSafe": row["actor_id_safe"] or "",
        },
        "revision": row["revision"],
        "createdAt": row["created_at"],
        "updatedAt": row["updated_at"],
        "expiresAt": row["expires_at"],
        "retainUntil": row["retain_until"],
    }
    if row["command_id"]:
        record["commandId"] = row["command_id"]
    return normalize_operation(record)


def lookup_operation(con: Any, operation_id: str) -> dict[str, Any] | None:
    row = con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone()
    return operation_row(row) if row is not None else None


def command_operation(row: Any, *, purged: bool = False) -> dict[str, Any]:
    """Project an existing command/tombstone row into the unified contract."""
    evidence: dict[str, Any] = {"commandId": row["id"], "ackAt": row["ack_at"]}
    if purged:
        evidence.update({"purged": True, "purgedAt": row["purged_at"], "reason": "sms_history_purged"})
    else:
        try:
            result = json.loads(row["result_json"] or "{}")
        except (KeyError, TypeError, ValueError):
            result = {}
        if isinstance(result, dict) and isinstance(result.get("reason"), str):
            evidence["reason"] = result["reason"]
    record = {
        "operationId": row["id"],
        "type": row["type"],
        "subject": {"kind": "device", "id": row["device_id"]},
        "state": row["state"],
        "evidence": evidence,
        "permission": {},
        "revision": 1,
        "createdAt": row["created_at"],
        "updatedAt": row["ack_at"] or row["created_at"],
        "expiresAt": row["expires_at"],
        "retainUntil": 0,
        "commandId": row["id"],
    }
    return normalize_operation(record)


def validate_operation_replay(con: Any, *, operation_id: str | None, operation_type: str,
                              subject_kind: str, subject_id: str,
                              actor_kind: str, actor_id_safe: str,
                              request_digest: str) -> dict[str, Any] | None:
    """Return the stored operation when this is a valid retry, else None.

    Reusing an ID with a different scope, actor or request hash is a conflict.
    The ID namespace is shared with command/tombstone identities for new rows.
    """
    if not operation_id:
        return None
    existing = lookup_operation(con, operation_id)
    if existing is None:
        for table in ("commands", "command_tombstones"):
            found = con.execute(f"SELECT 1 FROM {table} WHERE id=?", (operation_id,)).fetchone()
            if found:
                raise OperationConflict("operationId is already a command identity")
        return None
    recorded_actor = existing["permission"].get("actorKind", "")
    recorded_actor_id = existing["permission"].get("actorIdSafe", "")
    if (existing["type"] != operation_type or existing["subject"]["kind"] != subject_kind
            or existing["subject"]["id"] != subject_id
            or (recorded_actor and actor_kind and recorded_actor != actor_kind)
            or (recorded_actor_id and actor_id_safe and recorded_actor_id != actor_id_safe)):
        raise OperationConflict("operation identity belongs to a different request")
    stored_hash = con.execute("SELECT request_hash FROM operations WHERE id=?", (operation_id,)).fetchone()
    if stored_hash and stored_hash[0] and stored_hash[0] != request_digest:
        raise OperationConflict("operationId was reused with a different request payload")
    return existing


def create_operation(con: Any, *, operation_id: str, operation_type: str,
                     subject_kind: str, subject_id: str, actor_kind: str,
                     actor_id_safe: str, request_digest: str, state: str,
                     evidence: Mapping[str, Any] | None, now_ts: int,
                     command_id: str = "", expires_at: int = 0,
                     retain_until: int = 0) -> dict[str, Any]:
    clean_evidence = sanitize_evidence(operation_type, evidence or {})
    clean_permission = sanitize_permission({"actorKind": actor_kind, "actorIdSafe": actor_id_safe})
    normalize_operation({
        "operationId": operation_id, "type": operation_type,
        "subject": {"kind": subject_kind, "id": subject_id},
        "state": state, "evidence": clean_evidence, "permission": clean_permission,
        "revision": 1, "createdAt": now_ts, "updatedAt": now_ts,
        "expiresAt": expires_at, "retainUntil": retain_until, "commandId": command_id,
    })
    con.execute(
        """INSERT INTO operations(id,type,subject_kind,subject_id,actor_kind,actor_id_safe,
                state,request_hash,idempotency_key,command_id,evidence_json,revision,
                created_at,updated_at,expires_at,retain_until)
           VALUES(?,?,?,?,?,?,?,?,?,?,?,1,?,?,?,?)""",
        (operation_id, operation_type, subject_kind, subject_id, actor_kind, actor_id_safe,
         state, request_digest, operation_id, command_id, _json_evidence(clean_evidence),
         now_ts, now_ts, expires_at, retain_until),
    )
    row = con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone()
    return operation_row(row)


def transition_operation(con: Any, operation_id: str, *, state: str,
                         evidence: Mapping[str, Any] | None = None, now_ts: int = 0,
                         retain_until: int = 0) -> dict[str, Any] | None:
    row = con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone()
    if row is None:
        return None
    current = row["state"]
    disposition = transition_disposition(current, state)
    if disposition == "ignored":
        return operation_row(row)
    previous_evidence = json.loads(row["evidence_json"] or "{}")
    merged = dict(previous_evidence)
    if evidence:
        merged.update(sanitize_evidence(row["type"], evidence))
    previous_retain = int(row["retain_until"] or 0)
    retain = max(previous_retain, int(retain_until or 0))
    updated_at = now_ts or row["updated_at"]
    if disposition == "duplicate":
        if merged != previous_evidence or retain != previous_retain:
            con.execute(
                """UPDATE operations SET evidence_json=?,revision=revision+1,updated_at=?,
                        retain_until=MAX(retain_until,?) WHERE id=?""",
                (_json_evidence(merged), updated_at, retain, operation_id),
            )
            return operation_row(con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone())
        return operation_row(row)
    revision = row["revision"] + 1
    con.execute(
        """UPDATE operations SET state=?,evidence_json=?,revision=?,updated_at=?,
                retain_until=MAX(retain_until,?) WHERE id=?""",
        (state, _json_evidence(merged), revision, updated_at, retain, operation_id),
    )
    return operation_row(con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone())


def merge_operation_evidence(con: Any, operation_id: str, evidence: Mapping[str, Any],
                             now_ts: int) -> dict[str, Any] | None:
    row = con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone()
    if row is None:
        return None
    merged = json.loads(row["evidence_json"] or "{}")
    merged.update(sanitize_evidence(row["type"], evidence))
    con.execute("UPDATE operations SET evidence_json=?,revision=revision+1,updated_at=? WHERE id=?",
                (_json_evidence(merged), now_ts, operation_id))
    return operation_row(con.execute("SELECT * FROM operations WHERE id=?", (operation_id,)).fetchone())


def new_operation_id() -> str:
    return "op-" + _uuid.uuid4().hex


def list_operations(con: Any, *, subject_kind: str = "", subject_id: str = "",
                    operation_type: str = "", state: str = "", limit: int = 20) -> list[dict[str, Any]]:
    clauses: list[str] = []
    values: list[Any] = []
    if subject_kind:
        clauses.append("subject_kind=?")
        values.append(subject_kind)
    if subject_id:
        clauses.append("subject_id=?")
        values.append(subject_id)
    if operation_type:
        clauses.append("type=?")
        values.append(operation_type)
    if state:
        clauses.append("state=?")
        values.append(state)
    where = (" WHERE " + " AND ".join(clauses)) if clauses else ""
    rows = con.execute(
        f"SELECT * FROM operations{where} ORDER BY updated_at DESC, created_at DESC LIMIT ?",
        (*values, max(1, min(int(limit), 100))),
    ).fetchall()
    return [operation_row(row) for row in rows]
