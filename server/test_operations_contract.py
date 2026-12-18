#!/usr/bin/env python3
"""Shared operation contract tests (issue #120 R4)."""
import json
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "server"))

import operations as op  # noqa: E402


class OperationContractTests(unittest.TestCase):
    def test_canonical_states_and_outcome_derivation(self):
        self.assertEqual(op.CANONICAL_STATES, (
            "queued", "dispatched", "submitted", "sent", "delivered",
            "succeeded", "failed", "rejected", "expired", "outcome_unknown",
        ))
        self.assertEqual(op.outcome_for("queued"), "pending")
        self.assertEqual(op.outcome_for("sent"), "pending")
        self.assertEqual(op.outcome_for("delivered"), "success")
        self.assertEqual(op.outcome_for("succeeded"), "success")
        self.assertEqual(op.outcome_for("failed"), "failure")
        self.assertEqual(op.outcome_for("rejected"), "failure")
        self.assertEqual(op.outcome_for("expired"), "failure")
        self.assertEqual(op.outcome_for("outcome_unknown"), "unknown")

    def test_local_states_are_not_canonical(self):
        for value in ("prepared", "acceptance_unknown", "awaiting_receipt", "expired_unconfirmed", "claimed"):
            self.assertNotIn(value, op.CANONICAL_STATES)
        self.assertEqual(op.LOCAL_PHASES, ("prepared", "submitting", "uncertain", "observed"))
        self.assertEqual(op.LOCAL_STATES, (
            "prepared", "acceptance_unknown", "awaiting_receipt", "expired_unconfirmed",
        ))
        self.assertTrue(op.is_local_only_state("claimed"))

    def test_command_state_transition_matrix(self):
        self.assertEqual(op.transition_disposition("queued", "dispatched"), "accepted")
        self.assertEqual(op.transition_disposition("dispatched", "submitted"), "accepted")
        self.assertEqual(op.transition_disposition("dispatched", "outcome_unknown"), "accepted")
        self.assertEqual(op.transition_disposition("submitted", "outcome_unknown"), "accepted")
        self.assertEqual(op.transition_disposition("outcome_unknown", "delivered"), "accepted")
        self.assertEqual(op.transition_disposition("expired", "sent"), "accepted")
        self.assertEqual(op.transition_disposition("sent", "delivered"), "accepted")
        self.assertEqual(op.transition_disposition("sent", "sent"), "duplicate")
        self.assertEqual(op.transition_disposition("delivered", "failed"), "ignored")
        self.assertEqual(op.transition_disposition("failed", "succeeded"), "ignored")

    def test_command_backed_operation_id_must_match_command_id(self):
        self.assertEqual(op.command_operation_id("cmd-1", None), "cmd-1")
        self.assertEqual(op.command_operation_id("cmd-1", "cmd-1"), "cmd-1")
        with self.assertRaises(ValueError):
            op.command_operation_id("cmd-1", "different")

    def test_request_hash_is_canonical_and_actor_scoped(self):
        one = op.request_hash({"b": 2, "a": 1, "nested": {"y": 2, "x": 1}})
        two = op.request_hash({"nested": {"x": 1, "y": 2}, "a": 1, "b": 2})
        self.assertEqual(one, two)
        self.assertNotEqual(one, op.request_hash({"a": 1, "b": 3, "nested": {"x": 1, "y": 2}}))
        self.assertEqual(len(one), 64)

    def test_evidence_is_allowlisted_bounded_and_secret_free(self):
        evidence = op.sanitize_evidence("privacy.sms_purge", {
            "smsEpochBefore": 2, "smsEpochAfter": 3, "deletedCount": 4,
            "purgeAt": 1700000000, "unknown_field": 1,
        })
        self.assertEqual(evidence, {
            "smsEpochBefore": 2, "smsEpochAfter": 3, "deletedCount": 4, "purgedAt": 1700000000,
        })
        for key, value in (
            ("message", "secret SMS"), ("phone", "+1555"),
            ("token", "raw-token"), ("ciphertext", "opaque"),
        ):
            with self.assertRaises(ValueError, msg=key):
                op.sanitize_evidence("privacy.sms_purge", {key: value})
        with self.assertRaises(ValueError):
            op.sanitize_evidence("sms.send", {"body": "hello"})
        with self.assertRaises(ValueError):
            op.sanitize_evidence("device.delete", {"reason": "x" * 1024})

    def test_normalize_operation_computes_outcome_and_hides_local_only_fields(self):
        record = {
            "operationId": "op-1", "type": "device.revoke",
            "subject": {"kind": "device", "id": "dev-1"},
            "state": "succeeded", "evidence": {"lifecycleStatus": "revoked", "revokedAt": 10},
            "permission": {"actorKind": "admin", "actorIdSafe": "admin", "stepUpRequired": True,
                           "stepUpVerifiedAt": 9},
            "revision": 2, "createdAt": 1, "updatedAt": 10,
            "expiresAt": 0, "retainUntil": 1000,
            "localPhase": "prepared", "localState": "acceptance_unknown", "secret": "nope",
        }
        normalized = op.normalize_operation(record)
        self.assertEqual(normalized["v"], 1)
        self.assertEqual(normalized["outcome"], "success")
        self.assertEqual(normalized["state"], "succeeded")
        self.assertEqual(normalized["evidence"], {"lifecycleStatus": "revoked", "revokedAt": 10})
        self.assertNotIn("localPhase", normalized)
        self.assertNotIn("secret", normalized)
        self.assertEqual(normalized["subject"], {"kind": "device", "id": "dev-1"})

    def test_normalize_operation_rejects_invalid_state_and_evidence(self):
        base = {
            "operationId": "op-2", "type": "device.reset",
            "subject": {"kind": "device", "id": "dev-2"},
            "state": "queued", "evidence": {}, "revision": 1, "createdAt": 1, "updatedAt": 1,
        }
        with self.assertRaises(ValueError):
            op.normalize_operation({**base, "state": "prepared"})
        with self.assertRaises(ValueError):
            op.normalize_operation({**base, "evidence": {"body": "sms"}})


if __name__ == "__main__":
    unittest.main(verbosity=2)
