"""The additive location table must not break device deletion after rollback."""
import sqlite3
import unittest
from pathlib import Path


class LocationSchemaRollbackTests(unittest.TestCase):
    def test_older_relay_device_delete_cleans_location_fence(self):
        con=sqlite3.connect(":memory:")
        try:
            con.executescript(Path(__file__).with_name("schema.sql").read_text())
            con.execute("INSERT INTO devices(id,token_hash,name,created_at) VALUES('node','hash','node',1)")
            con.execute("INSERT INTO location_purge(device_id,purged_at,active_epoch) VALUES('node',2,'epoch')")
            # Older code deletes the device without knowing about location_purge.
            con.execute("DELETE FROM devices WHERE id='node'")
            self.assertEqual(con.execute("SELECT COUNT(*) FROM location_purge").fetchone()[0],0)
        finally:con.close()


if __name__=="__main__":
    unittest.main()

class OperationsRollbackTests(unittest.TestCase):
    def test_older_relay_device_delete_retains_bounded_operation_metadata(self):
        con=sqlite3.connect(":memory:")
        try:
            con.executescript(Path(__file__).with_name("schema.sql").read_text())
            con.execute("INSERT INTO devices(id,token_hash,name,created_at) VALUES('node','hash','node',1)")
            con.execute("INSERT INTO operations(id,type,subject_kind,subject_id,actor_kind,actor_id_safe,state,request_hash,evidence_json,created_at,updated_at,retain_until) VALUES('op-del','device.delete','device','node','admin','direct','succeeded','h','{\"lifecycleStatus\":\"deleted\"}',1,1,9999999999)")
            # Older code deletes without knowing about operations; no FK failures.
            con.execute("DELETE FROM devices WHERE id='node'")
            self.assertEqual(con.execute("SELECT COUNT(*) FROM operations").fetchone()[0],1)
        finally:con.close()

    def test_older_relay_event_insert_is_fenced_by_schema_trigger(self):
        con=sqlite3.connect(":memory:")
        try:
            con.executescript(Path(__file__).with_name("schema.sql").read_text())
            con.execute("INSERT INTO devices(id,token_hash,name,created_at) VALUES('node','hash','node',1)")
            con.execute("UPDATE event_purge_fence SET purged_before=100,updated_at=1 WHERE id=1")
            with self.assertRaises(sqlite3.IntegrityError):
                con.execute("INSERT INTO events(id,device_id,kind,occurred_at,received_at,ciphertext_json) VALUES('old','node','sms.received',100,101,'{}')")
            con.execute("INSERT INTO events(id,device_id,kind,occurred_at,received_at,ciphertext_json) VALUES('new','node','sms.received',101,101,'{}')")
            self.assertEqual(con.execute("SELECT COUNT(*) FROM events WHERE id IN ('old','new')").fetchone()[0],1)
        finally:con.close()
