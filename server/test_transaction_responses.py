#!/usr/bin/env python3
"""HTTP responses queued inside a DB transaction must flush only after commit."""
import tempfile
import unittest
from pathlib import Path

import simhub_server as srv


class CaptureHandler:
    """Minimal object using SimHubHandler.send_json/_send_json_now only."""
    def __init__(self):
        self.sent = []

    send_json = srv.SimHubHandler.send_json

    def _send_json_now(self, status, obj, extra_headers=None):
        self.sent.append((status, obj, extra_headers))


class TransactionResponseTests(unittest.TestCase):
    def test_response_is_buffered_until_outer_transaction_commits(self):
        with tempfile.TemporaryDirectory() as td:
            old = srv.DB_PATH
            try:
                srv.DB_PATH = Path(td) / "responses.db"
                handler = CaptureHandler()
                with srv.open_db() as con:
                    con.execute("BEGIN IMMEDIATE")
                    con.execute("CREATE TABLE marker(value TEXT)")
                    handler.send_json(200, {"ok": True})
                    self.assertEqual(handler.sent, [], "response must not write before transaction exits")
                self.assertEqual(len(handler.sent), 1)
                self.assertEqual(handler.sent[0][0], 200)
                with srv.open_db() as con:
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM marker").fetchone()[0], 0)
            finally:
                srv.DB_PATH = old

    def test_transaction_rollback_discards_buffered_response(self):
        with tempfile.TemporaryDirectory() as td:
            old = srv.DB_PATH
            try:
                srv.DB_PATH = Path(td) / "rollback.db"
                handler = CaptureHandler()
                with self.assertRaises(RuntimeError):
                    with srv.open_db() as con:
                        con.execute("BEGIN IMMEDIATE")
                        handler.send_json(409, {"error": "conflict"})
                        raise RuntimeError("simulated failure before commit")
                self.assertEqual(handler.sent, [], "failed transaction must not emit a success/error response")
            finally:
                srv.DB_PATH = old

    def test_outside_db_response_is_immediate(self):
        handler = CaptureHandler()
        handler.send_json(200, {"ok": True})
        self.assertEqual(len(handler.sent), 1)


if __name__ == "__main__":
    unittest.main(verbosity=2)
