#!/usr/bin/env python3
import sqlite3, tempfile, time, unittest
from pathlib import Path
import simhub_server as srv

class MaintenanceTest(unittest.TestCase):
    def test_retention_advances_expired_and_keeps_only_unexpired_pending(self):
        with tempfile.TemporaryDirectory() as td:
            db=Path(td)/"maintenance.db"
            old_db=srv.DB_PATH
            old_event=srv.EVENT_RETENTION_DAYS
            old_audit=srv.AUDIT_RETENTION_DAYS
            old_command=srv.COMMAND_RETENTION_DAYS
            try:
                srv.DB_PATH=db
                srv.EVENT_RETENTION_DAYS=30
                srv.AUDIT_RETENTION_DAYS=180
                srv.COMMAND_RETENTION_DAYS=30
                srv.init_db()
                cutoff=int(time.time())-400*86400
                with sqlite3.connect(db) as con:
                    con.execute("INSERT INTO devices(id,token_hash,name,created_at,pending_token_hash,pending_token_expires_at) VALUES('d','h','D',?,'pending',?)",(cutoff,int(time.time())-1))
                    con.execute("INSERT INTO events(id,device_id,kind,occurred_at,received_at,ciphertext_json) VALUES('old','d','sms.received',?,?,?)",(cutoff,cutoff,'{"v":1,"alg":"A256GCM","iv":"AAAAAAAAAAAAAAAA","ct":"AAAAAAAAAAAAAAAA"}'))
                    con.execute("INSERT INTO audit(occurred_at,action,result) VALUES(?,?,?)",(cutoff,'old','ok'))
                    con.execute("INSERT INTO commands(id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json,state) VALUES('done','d','sms.send',?,?,?,?,'sent')",(cutoff,cutoff+10,'done','{"v":1,"alg":"A256GCM","iv":"AAAAAAAAAAAAAAAA","ct":"AAAAAAAAAAAAAAAA"}'))
                    con.execute("INSERT INTO commands(id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json,state) VALUES('pending','d','sms.send',?,?,?,?,'queued')",(cutoff,cutoff+10,'pending','{"v":1,"alg":"A256GCM","iv":"AAAAAAAAAAAAAAAA","ct":"AAAAAAAAAAAAAAAA"}'))
                    # A genuinely unexpired queued request remains eligible
                    # for delivery even while retention cleans older records.
                    con.execute("INSERT INTO commands(id,device_id,type,created_at,expires_at,idempotency_key,ciphertext_json,state) VALUES('live','d','sms.send',?,?,?,?,'queued')",(int(time.time()),int(time.time())+600,'live','{"v":1,"alg":"A256GCM","iv":"AAAAAAAAAAAAAAAA","ct":"AAAAAAAAAAAAAAAA"}'))
                removed=srv.run_maintenance()
                self.assertGreaterEqual(removed['events'],1)
                self.assertGreaterEqual(removed['audit'],1)
                self.assertGreaterEqual(removed['commands'],2)
                self.assertGreaterEqual(removed['expiredCommands'],1)
                with sqlite3.connect(db) as con:
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM events WHERE id='old'").fetchone()[0],0)
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM commands WHERE id='done'").fetchone()[0],0)
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM commands WHERE id='pending'").fetchone()[0],0)
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM commands WHERE id='live' AND state='queued'").fetchone()[0],1)
                    token=con.execute("SELECT token_hash,pending_token_hash,pending_token_expires_at FROM devices WHERE id='d'").fetchone()
                    self.assertEqual(token[0],'h')
                    self.assertEqual(token[1],'')
                    self.assertEqual(token[2],0)
                self.assertGreaterEqual(removed['pendingTokens'],1)
            finally:
                srv.DB_PATH=old_db
                srv.EVENT_RETENTION_DAYS=old_event
                srv.AUDIT_RETENTION_DAYS=old_audit
                srv.COMMAND_RETENTION_DAYS=old_command

if __name__=='__main__':
    unittest.main(verbosity=2)

class OperationsMaintenanceTests(unittest.TestCase):
    def test_terminal_operations_are_pruned_only_after_retain_until(self):
        with tempfile.TemporaryDirectory() as td:
            db=Path(td)/"ops.db"; old=srv.DB_PATH
            try:
                srv.DB_PATH=db; srv.init_db()
                now=int(time.time())
                with sqlite3.connect(db) as con:
                    con.execute("INSERT INTO operations(id,type,subject_kind,subject_id,actor_kind,actor_id_safe,state,request_hash,evidence_json,created_at,updated_at,retain_until) VALUES('expired-op','device.delete','device','d','admin','direct','succeeded','h','{}',1,1,?)",(now-1,))
                    con.execute("INSERT INTO operations(id,type,subject_kind,subject_id,actor_kind,actor_id_safe,state,request_hash,evidence_json,created_at,updated_at,retain_until) VALUES('live-op','device.reset','device','d','admin','direct','queued','h','{}',1,1,0)")
                    con.execute("INSERT INTO operations(id,type,subject_kind,subject_id,actor_kind,actor_id_safe,state,request_hash,evidence_json,created_at,updated_at,expires_at,retain_until) VALUES('stale-op','device.token.rotate','device','d','device','d','queued','h','{}',1,1,?,?)",(now-1,now+86400))
                    con.execute("INSERT INTO operations(id,type,subject_kind,subject_id,actor_kind,actor_id_safe,state,request_hash,evidence_json,created_at,updated_at,retain_until) VALUES('past-retain-op','device.token.rotate','device','d','device','d','queued','h','{}',1,1,?)",(now-1,))
                removed=srv.run_maintenance()
                self.assertGreaterEqual(removed['operations'],2)
                self.assertGreaterEqual(removed['expiredOperations'],2)
                with sqlite3.connect(db) as con:
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM operations WHERE id='expired-op'").fetchone()[0],0)
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM operations WHERE id='past-retain-op'").fetchone()[0],0)
                    self.assertEqual(con.execute("SELECT COUNT(*) FROM operations WHERE id='live-op'").fetchone()[0],1)
                    stale=con.execute("SELECT state FROM operations WHERE id='stale-op'").fetchone()
                    self.assertEqual(stale[0],'expired')
            finally:
                srv.DB_PATH=old
