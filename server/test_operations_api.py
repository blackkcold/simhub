#!/usr/bin/env python3
"""Relay operation ledger, exact-ID reconciliation and idempotent replay tests."""
import json, os, socket, sqlite3, subprocess, sys, tempfile, time, unittest, urllib.error, urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SERVER = ROOT / "server" / "simhub_server.py"
TOKEN = "A" * 48


def free_port():
    s = socket.socket(); s.bind(("127.0.0.1", 0)); p = s.getsockname()[1]; s.close(); return p


class OperationsApiTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(); cls.port = free_port()
        cls.base = f"http://127.0.0.1:{cls.port}"; cls.db = Path(cls.tmp.name) / "test.db"
        env = os.environ.copy()
        env.update({"SIMHUB_ADMIN_TOKEN": TOKEN, "SIMHUB_BIND": "127.0.0.1", "SIMHUB_PORT": str(cls.port),
                    "SIMHUB_DB": str(cls.db), "SIMHUB_WEB_ROOT": str(ROOT / "web"),
                    "SIMHUB_SESSION_TTL": "900", "SIMHUB_REQUIRE_TOTP": "false"})
        cls.proc = subprocess.Popen([sys.executable, str(SERVER)], env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
        for _ in range(120):
            try: urllib.request.urlopen(cls.base + "/readyz", timeout=.2).read(); break
            except Exception: time.sleep(.05)
        else: raise RuntimeError("server failed to start")

    @classmethod
    def tearDownClass(cls):
        cls.proc.terminate(); cls.proc.wait(timeout=3); cls.tmp.cleanup()

    def req(self, method, path, body=None, device_token=None, admin=True, headers=None):
        data = None if body is None else json.dumps(body).encode()
        h = {"Content-Type": "application/json"}
        if headers: h.update(headers)
        if device_token: h["Authorization"] = "Device " + device_token
        elif admin and "Authorization" not in h: h["Authorization"] = "Bearer " + TOKEN
        request = urllib.request.Request(self.base + path, data=data, headers=h, method=method)
        try:
            with urllib.request.urlopen(request, timeout=4) as r:
                raw = r.read(); return r.status, (json.loads(raw) if raw else {}), dict(r.headers)
        except urllib.error.HTTPError as e:
            raw = e.read(); return e.code, (json.loads(raw) if raw else {}), dict(e.headers)

    def enroll(self, name="R4 Node"):
        st, x, _ = self.req("POST", "/api/v1/enrollments", {}); self.assertEqual(st, 201)
        st, d, _ = self.req("POST", "/api/v1/enroll", {"token": x["token"], "name": name, "model": "Pixel"}, admin=False)
        self.assertEqual(st, 201)
        return d

    @staticmethod
    def cipher():
        return {"v": 2, "alg": "A256GCM", "kid": "abcdefgh1234", "iv": "AAAAAAAAAAAAAAAA", "ct": "A" * 32}

    def test_readyz_reports_schema_14(self):
        st, body, _ = self.req("GET", "/readyz")
        self.assertEqual(st, 200); self.assertGreaterEqual(body["schemaVersion"], 14)

    def test_reset_request_operation_exact_id_and_replay(self):
        node = self.enroll("Reset op"); did = node["deviceId"]; opid = "op-reset-" + did
        h = {"X-SimHub-Operation-Id": opid}
        st, first, _ = self.req("POST", f"/api/v1/devices/{did}/reset-request", headers=h)
        self.assertEqual(st, 202); self.assertEqual(first["operationId"], opid)
        with sqlite3.connect(self.db) as con:
            audits = con.execute("SELECT COUNT(*) FROM audit WHERE action='device.reset.request' AND target=?", (did,)).fetchone()[0]
        st, second, _ = self.req("POST", f"/api/v1/devices/{did}/reset-request", headers=h)
        self.assertEqual(st, 202); self.assertEqual(second["operationId"], opid); self.assertTrue(second.get("duplicate"))
        with sqlite3.connect(self.db) as con:
            self.assertEqual(audits, 1)
            self.assertEqual(con.execute("SELECT COUNT(*) FROM audit WHERE action='device.reset.request' AND target=?", (did,)).fetchone()[0], 1)
        st, op, _ = self.req("GET", f"/api/v1/operations/{opid}")
        self.assertEqual(st, 200)
        self.assertEqual(op["type"], "device.reset")
        self.assertEqual(op["subject"], {"kind": "device", "id": did})
        self.assertEqual(op["state"], "queued")
        self.assertEqual(op["outcome"], "pending")
        self.assertEqual(op["evidence"]["lifecycleStatus"], "reset_pending")
        self.assertNotIn("deviceToken", json.dumps(op))

    def test_sms_purge_replay_does_not_increment_epoch_or_redelete(self):
        node = self.enroll("Purge op"); did = node["deviceId"]; opid = "op-purge-" + did
        now = int(time.time())
        with sqlite3.connect(self.db) as con:
            con.execute("INSERT INTO events(id,device_id,kind,occurred_at,received_at,ciphertext_json) VALUES(?,?,?,?,?,?)",
                        ("sms-earlier-" + did, did, "sms.received", now, now, json.dumps(self.cipher())))
            before = con.execute("SELECT sms_epoch FROM devices WHERE id=?", (did,)).fetchone()[0]
        h = {"X-SimHub-Operation-Id": opid}
        st, first, _ = self.req("DELETE", f"/api/v1/devices/{did}/sms", headers=h)
        self.assertEqual(st, 200); self.assertEqual(first["operationId"], opid); self.assertEqual(first["smsEpoch"], before + 1)
        self.assertGreaterEqual(first["deleted"], 1)
        st, second, _ = self.req("DELETE", f"/api/v1/devices/{did}/sms", headers=h)
        self.assertEqual(st, 200); self.assertTrue(second.get("duplicate")); self.assertEqual(second["smsEpoch"], first["smsEpoch"])
        self.assertEqual(second["deleted"], first["deleted"])
        with sqlite3.connect(self.db) as con:
            self.assertEqual(con.execute("SELECT sms_epoch FROM devices WHERE id=?", (did,)).fetchone()[0], before + 1)
            self.assertEqual(con.execute("SELECT COUNT(*) FROM operations WHERE id=?", (opid,)).fetchone()[0], 1)
        st, op, _ = self.req("GET", f"/api/v1/operations/{opid}")
        self.assertEqual(st, 200); self.assertEqual(op["type"], "privacy.sms_purge")
        self.assertEqual(op["outcome"], "success"); self.assertEqual(op["evidence"]["smsEpochAfter"], before + 1)

    def test_force_delete_operation_survives_device_and_replays(self):
        node = self.enroll("Delete op"); did = node["deviceId"]; opid = "op-delete-" + did
        h = {"X-SimHub-Operation-Id": opid}
        st, first, _ = self.req("DELETE", f"/api/v1/devices/{did}", headers=h)
        self.assertEqual(st, 200); self.assertEqual(first["operationId"], opid)
        st, second, _ = self.req("DELETE", f"/api/v1/devices/{did}", headers=h)
        self.assertEqual(st, 200); self.assertTrue(second.get("duplicate")); self.assertEqual(second["status"], "deleted")
        st, op, _ = self.req("GET", f"/api/v1/operations/{opid}")
        self.assertEqual(st, 200); self.assertEqual(op["type"], "device.delete"); self.assertEqual(op["outcome"], "success")
        self.assertEqual(op["subject"], {"kind": "device", "id": did})
        self.assertNotIn("deviceToken", json.dumps(op))

    def test_operation_id_conflict_when_payload_changes(self):
        node = self.enroll("Conflict op"); did = node["deviceId"]; opid = "op-conflict-" + did
        st, _, _ = self.req("PATCH", f"/api/v1/devices/{did}", {"name": "New A"},
                            headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 200)
        st, body, _ = self.req("PATCH", f"/api/v1/devices/{did}", {"name": "New B"},
                               headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 409); self.assertEqual(body["error"], "operation_conflict")

    def test_operation_lookup_is_admin_only_and_404_shape(self):
        st, body, _ = self.req("GET", "/api/v1/operations/does-not-exist")
        self.assertEqual(st, 404); self.assertEqual(body["error"], "operation_not_found")
        st, _, _ = self.req("GET", "/api/v1/operations/does-not-exist", admin=False)
        self.assertEqual(st, 401)
        st, page, _ = self.req("GET", "/api/v1/operations?limit=10")
        self.assertEqual(st, 200); self.assertIn("operations", page)

    def test_command_backed_projection_uses_command_id(self):
        node = self.enroll("Cmd projection"); did = node["deviceId"]; tok = node["deviceToken"]
        cid = "cmd-op-" + did; ts = int(time.time())
        st, body, _ = self.req("POST", f"/api/v1/devices/{did}/commands",
            {"commandId": cid, "idempotencyKey": cid, "type": "sms.send",
             "createdAt": ts, "expiresAt": ts + 120, "ciphertext": self.cipher()})
        self.assertEqual(st, 201)
        st, op, _ = self.req("GET", f"/api/v1/operations/{cid}")
        self.assertEqual(st, 200); self.assertEqual(op["operationId"], cid)
        self.assertEqual(op["type"], "sms.send"); self.assertEqual(op["state"], "queued")
        self.assertEqual(op["commandId"], cid)
        # A command composer cannot alias its immutable command ID to another operation ID.
        st, body, _ = self.req("POST", f"/api/v1/devices/{did}/commands",
            {"commandId": cid + "x", "idempotencyKey": cid + "x", "operationId": "op-other",
             "type": "sms.send", "createdAt": ts, "expiresAt": ts + 120, "ciphertext": self.cipher()})
        self.assertEqual(st, 409); self.assertEqual(body["error"], "operation_conflict")

    def test_events_purge_fence_uses_same_occurred_cutoff_for_delete_and_suppression(self):
        node = self.enroll("Event fence"); did = node["deviceId"]; tok = node["deviceToken"]
        cutoff = int(time.time()) - 100
        old_id = "evt-old-" + did; new_id = "evt-new-" + did
        for event_id, occurred in ((old_id, cutoff - 10), (new_id, cutoff + 10)):
            st, _, _ = self.req("POST", f"/api/v1/devices/{did}/events",
                {"eventId": event_id, "kind": "sms.received", "occurredAt": occurred,
                 "subscriptionId": "1", "hasOtp": False, "ciphertext": self.cipher()},
                device_token=tok, admin=False)
            self.assertEqual(st, 201)
        st, body, _ = self.req("DELETE", f"/api/v1/events?before={cutoff}",
                               headers={"X-SimHub-Operation-Id": "op-events-" + did})
        self.assertEqual(st, 200); self.assertGreaterEqual(body["deleted"], 1)
        with sqlite3.connect(self.db) as con:
            remaining = {r[0] for r in con.execute(
                "SELECT id FROM events WHERE id IN (?,?)", (old_id, new_id)).fetchall()}
        self.assertEqual(remaining, {new_id})
        # The deleted event cannot reappear even though it is re-uploaded later.
        st, receipt, _ = self.req("POST", f"/api/v1/devices/{did}/events",
            {"eventId": old_id, "kind": "sms.received", "occurredAt": cutoff - 10,
             "subscriptionId": "1", "hasOtp": False, "ciphertext": self.cipher()},
            device_token=tok, admin=False)
        self.assertEqual(st, 200); self.assertTrue(receipt.get("suppressed"))
        self.assertEqual(receipt.get("receiptState"), "suppressed")
        st, op, _ = self.req("GET", "/api/v1/operations/op-events-" + did)
        self.assertEqual(st, 200); self.assertEqual(op["type"], "privacy.events_purge")
        self.assertEqual(op["evidence"]["eventCutoff"], cutoff)

    def test_token_prepare_replay_does_not_rotate_pending_token(self):
        node = self.enroll("Token replay"); did = node["deviceId"]; tok = node["deviceToken"]
        header = {"X-SimHub-Operation-Id": "op-token-" + did}
        st, first, _ = self.req("POST", f"/api/v1/devices/{did}/token/prepare", {}, device_token=tok,
                                admin=False, headers=header)
        self.assertEqual(st, 201); token = first["deviceToken"]
        with sqlite3.connect(self.db) as con:
            before = con.execute("SELECT pending_token_hash,pending_token_expires_at FROM devices WHERE id=?",
                                 (did,)).fetchone()
        st, duplicate, _ = self.req("POST", f"/api/v1/devices/{did}/token/prepare", {}, device_token=tok,
                                    admin=False, headers=header)
        self.assertEqual(st, 409); self.assertEqual(duplicate["error"], "operation_replay_secret_unavailable")
        self.assertEqual(duplicate["operationId"], header["X-SimHub-Operation-Id"])
        with sqlite3.connect(self.db) as con:
            after = con.execute("SELECT pending_token_hash,pending_token_expires_at FROM devices WHERE id=?",
                                (did,)).fetchone()
        self.assertEqual(before, after)
        st, committed, _ = self.req("POST", f"/api/v1/devices/{did}/token/commit", {}, device_token=token,
                                    admin=False)
        self.assertEqual(st, 200); self.assertTrue(committed["ok"])

    def test_node_key_rotation_operation_follows_command_ack(self):
        node = self.enroll("Key op"); did = node["deviceId"]; tok = node["deviceToken"]
        ts = int(time.time()); cid = "cmd-rotate-" + did; opid = "op-rotate-" + did
        st, body, _ = self.req("POST", f"/api/v1/devices/{did}/node-key-rotation",
            {"pendingKeyId": "newkeyid1234", "pendingWrappedKey": self.cipher(),
             "command": {"type": "node.rotate_key", "commandId": cid,
                         "createdAt": ts, "expiresAt": ts + 120, "ciphertext": self.cipher()}},
            headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 201, body); self.assertEqual(body["operationId"], opid)
        st, acked, _ = self.req("POST", f"/api/v1/devices/{did}/commands/{cid}/ack",
            {"state": "failed", "result": {"reason": "key_rejected"}}, device_token=tok, admin=False)
        self.assertEqual(st, 200)
        st, op, _ = self.req("GET", f"/api/v1/operations/{opid}")
        self.assertEqual(st, 200); self.assertEqual(op["type"], "node_key.rotate")
        self.assertEqual(op["state"], "failed"); self.assertEqual(op["outcome"], "failure")
        self.assertEqual(op["evidence"].get("commandId"), cid)
        self.assertGreater(op["retainUntil"], 0)

    def test_complete_device_reset_replays_stored_receipt_and_rejects_cross_device_id(self):
        first = self.enroll("Reset replay A"); second = self.enroll("Reset replay B")
        did, token = first["deviceId"], first["deviceToken"]
        did2, token2 = second["deviceId"], second["deviceToken"]
        opid = "op-reset-complete-" + did
        self.assertEqual(self.req("POST", f"/api/v1/devices/{did}/reset-request")[0], 202)
        st, done, _ = self.req("POST", f"/api/v1/devices/{did}/reset",
                               device_token=token, admin=False,
                               headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 200); self.assertEqual(done["status"], "deleted")
        st, replay, _ = self.req("POST", f"/api/v1/devices/{did}/reset",
                                 device_token=token, admin=False,
                                 headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 200); self.assertTrue(replay.get("duplicate"))
        self.assertEqual(replay["operationId"], opid)
        self.assertEqual(self.req("POST", f"/api/v1/devices/{did2}/reset-request")[0], 202)
        st, body, _ = self.req("POST", f"/api/v1/devices/{did2}/reset",
                               device_token=token2, admin=False,
                               headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 409); self.assertEqual(body["error"], "operation_conflict")
        with sqlite3.connect(self.db) as con:
            self.assertEqual(con.execute("SELECT COUNT(*) FROM devices WHERE id=?", (did2,)).fetchone()[0], 1)

    def test_token_commit_honors_supplied_operation_id_and_new_prepare_supersedes_old(self):
        node = self.enroll("Token ops"); did = node["deviceId"]; tok = node["deviceToken"]
        st, first, _ = self.req("POST", f"/api/v1/devices/{did}/token/prepare", {},
                                device_token=tok, admin=False,
                                headers={"X-SimHub-Operation-Id": "op-prepare-1-" + did})
        self.assertEqual(st, 201)
        st, second, _ = self.req("POST", f"/api/v1/devices/{did}/token/prepare", {},
                                 device_token=tok, admin=False,
                                 headers={"X-SimHub-Operation-Id": "op-prepare-2-" + did})
        self.assertEqual(st, 201); token = second["deviceToken"]
        st, stale, _ = self.req("GET", "/api/v1/operations/op-prepare-1-" + did)
        self.assertEqual(st, 200); self.assertEqual(stale["state"], "expired")
        st, pending, _ = self.req("GET", "/api/v1/operations/op-prepare-2-" + did)
        self.assertEqual(st, 200); self.assertEqual(pending["state"], "queued")
        commit_id = "op-commit-" + did
        st, committed, _ = self.req("POST", f"/api/v1/devices/{did}/token/commit", {},
                                    device_token=token, admin=False,
                                    headers={"X-SimHub-Operation-Id": commit_id})
        self.assertEqual(st, 200); self.assertEqual(committed["operationId"], commit_id)
        st, op, _ = self.req("GET", f"/api/v1/operations/{commit_id}")
        self.assertEqual(st, 200); self.assertEqual(op["type"], "device.token.rotate")
        self.assertEqual(op["state"], "succeeded"); self.assertIn("tokenIssuedAt", op["evidence"])
        st, closed, _ = self.req("GET", "/api/v1/operations/op-prepare-2-" + did)
        self.assertEqual(st, 200); self.assertEqual(closed["state"], "succeeded")
        st, replay, _ = self.req("POST", f"/api/v1/devices/{did}/token/commit", {},
                                 device_token=token, admin=False,
                                 headers={"X-SimHub-Operation-Id": commit_id})
        self.assertEqual(st, 200); self.assertTrue(replay.get("duplicate"))
        self.assertEqual(replay["operationId"], commit_id)

    def test_reset_supersedes_prior_operation_and_revoke_resolves_node_key_rotation(self):
        node = self.enroll("Reset ops"); did = node["deviceId"]; tok = node["deviceToken"]
        self.assertEqual(self.req("POST", f"/api/v1/devices/{did}/reset-request",
                                  headers={"X-SimHub-Operation-Id": "op-reset-1-" + did})[0], 202)
        self.assertEqual(self.req("POST", f"/api/v1/devices/{did}/reset-request",
                                  headers={"X-SimHub-Operation-Id": "op-reset-2-" + did})[0], 202)
        st, first, _ = self.req("GET", "/api/v1/operations/op-reset-1-" + did)
        self.assertEqual(st, 200); self.assertEqual(first["state"], "expired")
        st, second, _ = self.req("GET", "/api/v1/operations/op-reset-2-" + did)
        self.assertEqual(st, 200); self.assertEqual(second["state"], "queued")
        done_id = "op-reset-done-" + did
        st, done, _ = self.req("POST", f"/api/v1/devices/{did}/reset", device_token=tok, admin=False,
                               headers={"X-SimHub-Operation-Id": done_id})
        self.assertEqual(st, 200); self.assertEqual(done["status"], "deleted")
        st, resolved, _ = self.req("GET", "/api/v1/operations/op-reset-2-" + did)
        self.assertEqual(st, 200); self.assertEqual(resolved["state"], "succeeded")
        st, complete, _ = self.req("GET", f"/api/v1/operations/{done_id}")
        self.assertEqual(st, 200); self.assertEqual(complete["type"], "device.reset_complete")

        node2 = self.enroll("Rotation revoke"); did2 = node2["deviceId"]
        ts = int(time.time()); cid = "cmd-rotate-revoke-" + did2; opid = "op-rotate-revoke-" + did2
        st, body, _ = self.req("POST", f"/api/v1/devices/{did2}/node-key-rotation",
            {"pendingKeyId": "newkeyid1234", "pendingWrappedKey": self.cipher(),
             "command": {"type": "node.rotate_key", "commandId": cid,
                         "createdAt": ts, "expiresAt": ts + 120, "ciphertext": self.cipher()}},
            headers={"X-SimHub-Operation-Id": opid})
        self.assertEqual(st, 201, body)
        st, _, _ = self.req("PATCH", f"/api/v1/devices/{did2}", {"revoke": True},
                            headers={"X-SimHub-Operation-Id": "op-revoke-" + did2})
        self.assertEqual(st, 200)
        st, op, _ = self.req("GET", f"/api/v1/operations/{opid}")
        self.assertEqual(st, 200); self.assertEqual(op["type"], "node_key.rotate")
        self.assertEqual(op["state"], "rejected")
        with sqlite3.connect(self.db) as con:
            cmd_state = con.execute("SELECT state FROM commands WHERE id=?", (cid,)).fetchone()[0]
        self.assertEqual(cmd_state, "rejected")

    def test_shared_pool_replay_preserves_epoch_approved_and_rotation(self):
        node = self.enroll("Pool op"); did = node["deviceId"]; tok = node["deviceToken"]
        req_id = "op-pool-req-" + did
        st, requested, _ = self.req("POST", f"/api/v1/devices/{did}/pool/request",
            {"enabled": True}, device_token=tok, admin=False,
            headers={"X-SimHub-Operation-Id": req_id})
        self.assertEqual(st, 200, requested); self.assertFalse(requested["approved"])
        st, replay, _ = self.req("POST", f"/api/v1/devices/{did}/pool/request",
            {"enabled": True}, device_token=tok, admin=False,
            headers={"X-SimHub-Operation-Id": req_id})
        self.assertEqual(st, 200); self.assertTrue(replay.get("duplicate"))
        self.assertFalse(replay["approved"])
        auth_id = "op-pool-auth-" + did
        st, authorized, _ = self.req("POST", "/api/v1/pool/authorize",
            {"deviceId": did, "keyId": "poolkey123456", "memberEnvelope": self.cipher(),
             "vaultEnvelope": self.cipher()},
            headers={"X-SimHub-Operation-Id": auth_id})
        self.assertEqual(st, 200, authorized); self.assertEqual(authorized["epoch"], 1)
        st, replay, _ = self.req("POST", "/api/v1/pool/authorize",
            {"deviceId": did, "keyId": "poolkey123456", "memberEnvelope": self.cipher(),
             "vaultEnvelope": self.cipher()},
            headers={"X-SimHub-Operation-Id": auth_id})
        self.assertEqual(st, 200); self.assertTrue(replay.get("duplicate"))
        self.assertEqual(replay["epoch"], 1)
        approved_id = "op-pool-approved-" + did
        st, approved, _ = self.req("POST", f"/api/v1/devices/{did}/pool/request",
            {"enabled": True}, device_token=tok, admin=False,
            headers={"X-SimHub-Operation-Id": approved_id})
        self.assertEqual(st, 200, approved); self.assertTrue(approved["approved"])
        st, replay, _ = self.req("POST", f"/api/v1/devices/{did}/pool/request",
            {"enabled": True}, device_token=tok, admin=False,
            headers={"X-SimHub-Operation-Id": approved_id})
        self.assertEqual(st, 200); self.assertTrue(replay.get("duplicate")); self.assertTrue(replay["approved"])
        revoke_id = "op-pool-revoke-" + did
        st, revoked, _ = self.req("POST", "/api/v1/pool/revoke", {"deviceId": did},
                                  headers={"X-SimHub-Operation-Id": revoke_id})
        self.assertEqual(st, 200, revoked)
        st, replay, _ = self.req("POST", "/api/v1/pool/revoke", {"deviceId": did},
                                 headers={"X-SimHub-Operation-Id": revoke_id})
        self.assertEqual(st, 200); self.assertTrue(replay.get("duplicate"))
        self.assertEqual(replay.get("rotationRequired"), revoked.get("rotationRequired"))


if __name__ == "__main__":
    unittest.main(verbosity=2)
