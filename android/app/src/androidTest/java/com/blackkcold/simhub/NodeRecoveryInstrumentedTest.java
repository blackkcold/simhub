package com.blackkcold.simhub;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.telephony.SubscriptionManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.UUID;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

/** Runs on min-SDK emulators with synthetic data, never sends a radio SMS. */
@RunWith(AndroidJUnit4.class)
public class NodeRecoveryInstrumentedTest {
    private Context isolatedContext(){
        Context real=InstrumentationRegistry.getInstrumentation().getTargetContext();
        String prefix="node-recovery-"+UUID.randomUUID()+"-";
        return new ContextWrapper(real){
            @Override public Context getApplicationContext(){return this;}
            @Override public SharedPreferences getSharedPreferences(String name,int mode){
                return super.getSharedPreferences(prefix+name,mode);
            }
            @Override public java.io.File getDatabasePath(String name){return super.getDatabasePath(prefix+name);}
            @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name,int mode,android.database.sqlite.SQLiteDatabase.CursorFactory factory){
                return super.openOrCreateDatabase(prefix+name,mode,factory);
            }
            @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name,int mode,android.database.sqlite.SQLiteDatabase.CursorFactory factory,android.database.DatabaseErrorHandler handler){
                return super.openOrCreateDatabase(prefix+name,mode,factory,handler);
            }
        };
    }
    @Test public void smsManagerFactorySupportsMinimumSdk(){
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        assertNotNull(SmsSender.managerForSubscription(c,SubscriptionManager.INVALID_SUBSCRIPTION_ID));
    }
    @Test public void incomingSmsNotificationHasNoMessageOrSenderData(){
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.app.Notification notification=NotificationHelper.incomingSmsNotification(c);
        assertEquals(android.app.Notification.VISIBILITY_PRIVATE,notification.visibility);
        assertEquals(android.app.Notification.CATEGORY_MESSAGE,notification.category);
        assertEquals(c.getString(R.string.sms_notification_title),notification.extras.getString(android.app.Notification.EXTRA_TITLE));
        assertEquals(c.getString(R.string.sms_notification_body),notification.extras.getString(android.app.Notification.EXTRA_TEXT));
        assertFalse(notification.extras.containsKey(android.app.Notification.EXTRA_MESSAGES));
        assertFalse(notification.extras.containsKey(android.app.Notification.EXTRA_PEOPLE_LIST));
        assertNotNull(notification.contentIntent);
        assertEquals(c.getPackageName(),notification.contentIntent.getCreatorPackage());
    }
    @Test public void localSmsEnvelopeSurvivesUnpairedAndResetState()throws Exception{
        Context c=isolatedContext();
        AgentConfig config=new AgentConfig(c);
        assertFalse(config.isEnrolled());
        JSONObject envelope=PendingSmsCrypto.encrypt(c,new JSONObject().put("body","synthetic pending SMS"));
        config.clearEnrollment();
        assertEquals("synthetic pending SMS",PendingSmsCrypto.decrypt(c,envelope).getString("body"));
    }
    private AgentConfig rotationPending(Context c)throws Exception{
        AgentConfig config=new AgentConfig(c);
        byte[] key=new byte[32];key[0]=19;
        config.setNodeEnrollment("https://relay.example.invalid","synthetic-device","synthetic","old-token",CryptoBox.keyId(key),key);
        config.stageDeviceToken("candidate-token",1); // Expired locally; server may already have committed.
        return config;
    }
    @Test public void committedCandidateIsRecoveredAfterLostResponseAndLocalExpiry()throws Exception{
        Context c=isolatedContext();AgentConfig config=rotationPending(c);
        List<String> calls=new ArrayList<>();
        ApiClient client=new ApiClient(c,(method,path,body,token)->{
            calls.add(method+" "+path+" "+token);
            assertTrue(path.endsWith("/token/commit"));
            assertEquals("candidate-token",token);
            return new JSONObject().put("tokenIssuedAt",1234);
        });
        assertFalse(client.recoverPendingDeviceToken());
        assertFalse(client.recoverPendingDeviceToken());
        assertEquals(1,calls.size());
        assertEquals("candidate-token",config.deviceToken());
        assertEquals(1234,config.tokenIssuedAt());
        assertFalse(config.tokenRotationPending());
    }
    @Test public void rejectedCandidateRequiresVerifiedPreviousCredential()throws Exception{
        Context c=isolatedContext();AgentConfig config=rotationPending(c);
        List<String> calls=new ArrayList<>();
        ApiClient client=new ApiClient(c,(method,path,body,token)->{
            calls.add(token);
            if("candidate-token".equals(token))throw new ApiClient.ApiFailure(401,"unauthorized","synthetic rejection",0);
            assertTrue(path.endsWith("/lifecycle"));
            return new JSONObject().put("resetRequired",false);
        });
        assertFalse(client.recoverPendingDeviceToken());
        assertEquals(java.util.Arrays.asList("candidate-token","candidate-token","old-token"),calls);
        assertEquals("old-token",config.deviceToken());
        assertFalse(config.tokenRotationPending());
    }
    @Test public void ambiguousTokenRecoveryRetainsCandidate()throws Exception{
        Context c=isolatedContext();AgentConfig config=rotationPending(c);
        ApiClient client=new ApiClient(c,(method,path,body,token)->{
            if(path.endsWith("/token/commit"))throw new ApiClient.ApiFailure(401,"unauthorized","synthetic rejection",0);
            throw new java.io.IOException("synthetic network failure");
        });
        try{client.recoverPendingDeviceToken();fail("Expected retryable failure");}
        catch(java.io.IOException expected){}
        assertTrue(config.tokenRotationPending());
        assertEquals("candidate-token",config.pendingDeviceToken());
        assertEquals("old-token",config.deviceToken());
    }
    @Test public void locationConsentCannotCrossEnrollmentEvenForSameDeviceId()throws Exception{
        Context c=isolatedContext();AgentConfig config=rotationPending(c);
        NodeLocationManager.setEnabled(c,true);
        NodeLocationManager.setRemoteAllowed(c,true);
        assertTrue(NodeLocationManager.enabled(c));
        assertTrue(NodeLocationManager.remoteAllowed(c));
        String firstGeneration=config.enrollmentGeneration();
        byte[] key=new byte[32];key[0]=19;
        config.setNodeEnrollment("https://relay.example.invalid","synthetic-device","synthetic","different-token",CryptoBox.keyId(key),key);
        assertNotEquals(firstGeneration,config.enrollmentGeneration());
        assertFalse(NodeLocationManager.enabled(c));
        assertFalse(NodeLocationManager.remoteAllowed(c));
        assertFalse(c.getSharedPreferences("simhub_location_privacy_v1",Context.MODE_PRIVATE).contains("registeredEpoch"));
    }
    @Test public void suppressedReceiptDeduplicatesWithoutReportingPublished(){
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        LocalStore store=LocalStore.get(c);String id="suppressed-test-"+UUID.randomUUID();
        try{
            store.markEventAccepted(id,"suppressed");
            assertTrue(store.hasSeenEvent(id));
            assertFalse(store.hasUploadedReceipt(id));
            assertEquals("suppressed",store.eventReceiptDisposition(id));
        }finally{store.getWritableDatabase().delete("uploaded_event_ids","id=?",new String[]{id});}
    }
    @Test public void existingReceiptSchemaUpgradesWithoutLosingAcknowledgements(){
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.database.sqlite.SQLiteDatabase db=android.database.sqlite.SQLiteDatabase.create(null);
        try{
            db.execSQL("CREATE TABLE uploaded_event_ids(id TEXT PRIMARY KEY,uploaded_at INTEGER NOT NULL)");
            db.execSQL("INSERT INTO uploaded_event_ids VALUES('old-receipt',123)");
            LocalStore.get(c).onUpgrade(db,5,6);
            try(android.database.Cursor row=db.rawQuery("SELECT disposition FROM uploaded_event_ids WHERE id='old-receipt'",null)){
                assertTrue(row.moveToFirst());assertEquals("stored",row.getString(0));
            }
        }finally{db.close();}
    }
    @Test public void pendingSmsV7UpgradeBackfillsLegacyDispatchAndProviderMarkers(){
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        android.database.sqlite.SQLiteDatabase db=android.database.sqlite.SQLiteDatabase.create(null);
        try{
            db.execSQL("CREATE TABLE processed_commands(id TEXT PRIMARY KEY,state TEXT NOT NULL DEFAULT 'succeeded',command_type TEXT NOT NULL DEFAULT '',processed_at INTEGER NOT NULL)");
            db.execSQL("CREATE TABLE pending_sms(command_id TEXT PRIMARY KEY,provider_uri TEXT NOT NULL,total_parts INTEGER NOT NULL,sent_parts INTEGER NOT NULL DEFAULT 0,delivered_parts INTEGER NOT NULL DEFAULT 0,failed INTEGER NOT NULL DEFAULT 0,event_cipher_json TEXT NOT NULL,sub_id INTEGER NOT NULL,created_at INTEGER NOT NULL)");
            db.execSQL("INSERT INTO pending_sms VALUES('legacy-pending','content://sms/42',2,0,0,0,'{}',1,1234)");
            LocalStore.get(c).onUpgrade(db,6,7);
            try(android.database.Cursor row=db.rawQuery("SELECT stage,provider_inserted_at,dispatch_started_at FROM pending_sms WHERE command_id='legacy-pending'",null)){
                assertTrue(row.moveToFirst());
                assertEquals("dispatched",row.getString(0));
                assertEquals(1234L,row.getLong(1));
                assertEquals(1234L,row.getLong(2));
            }
            try(android.database.Cursor row=db.rawQuery("PRAGMA table_info(processed_commands)",null)){
                boolean ack=false;
                while(row.moveToNext())if("ack_confirmed".equals(row.getString(1)))ack=true;
                assertTrue(ack);
            }
        }finally{db.close();}
    }
    @Test public void historyRestoreAtomicallyAdmitsQueueLimitAndPreservesOtherReceipts()throws Exception{
        try(LocalStore store=new LocalStore(isolatedContext())){
            String provider="sms-provider-restore-test",other="other-restore-test";
            store.markEventSent(provider);store.markEventSent(other);
            for(int i=0;i<101;i++)assertTrue(store.queueEvent("restore-queue-"+i,"sms.history",123,
                "",false,new JSONObject(),new JSONObject()));
            assertEquals(-1,store.resetProviderUploadReceiptsForRestore(100));
            assertTrue(store.hasUploadedReceipt(provider));
            assertTrue(store.hasUploadedReceipt(other));
            assertEquals(101,store.pendingEventCount());
            store.getWritableDatabase().delete("events","id=?",new String[]{"restore-queue-100"});
            assertEquals(1,store.resetProviderUploadReceiptsForRestore(100));
            assertFalse(store.hasUploadedReceipt(provider));
            assertTrue(store.hasUploadedReceipt(other));
            assertEquals(100,store.pendingEventCount());
        }
    }
    @Test public void alreadyUploadedSmsCanEnterNewlyEnabledSharedPoolOnce()throws Exception{
        Context c=isolatedContext();rotationPending(c);
        SharedPoolClient pool=new SharedPoolClient(c);
        c.getSharedPreferences("simhub_pool_v1",Context.MODE_PRIVATE).edit()
            .putBoolean("requested",true).putBoolean("approved",true).commit();
        LocalStore local=LocalStore.get(c);String id="shared-test-"+UUID.randomUUID();
        local.markEventSent(id);
        int ordinaryBefore=local.pendingEventCount();
        JSONObject payload=new JSONObject().put("direction","in").put("body","synthetic shared history");
        try{
            assertTrue(SharedPoolClient.needsStage(c,id));
            assertTrue(EventQueue.queue(c,id,"sms.history",1234,-1,false,payload,new JSONObject()));
            assertFalse(SharedPoolClient.needsStage(c,id));
            assertEquals(1,pool.pendingUploadCount());
            assertEquals(ordinaryBefore,local.pendingEventCount());
            assertTrue(EventQueue.queue(c,id,"sms.history",1234,-1,false,payload,new JSONObject()));
            assertEquals(1,pool.pendingUploadCount());
            try(android.database.sqlite.SQLiteDatabase db=c.openOrCreateDatabase("simhub-pool-cache.db",0,null);
                android.database.Cursor row=db.rawQuery("SELECT local_cipher FROM staged WHERE id=?",new String[]{id})){
                assertTrue(row.moveToFirst());assertFalse(row.getString(0).contains("synthetic shared history"));
            }
        }finally{
            local.getWritableDatabase().delete("uploaded_event_ids","id=?",new String[]{id});
            SharedPoolClient.clearLocalForReset(c);
        }
    }
    @Test public void sharedBackfillCheckpointSurvivesRecreation()throws Exception{
        Context c=isolatedContext();rotationPending(c);
        SharedPoolClient first=new SharedPoolClient(c);
        c.getSharedPreferences("simhub_pool_v1",Context.MODE_PRIVATE).edit().putBoolean("requested",true).putBoolean("approved",true).commit();
        first.historyRowStaged(first.privacyScope(),1000,7,true);
        SharedPoolClient resumed=new SharedPoolClient(c);
        assertEquals(1000,resumed.historyDate());assertEquals(7,resumed.historyId());
        assertEquals(99,resumed.initialHistoryRemaining());assertFalse(resumed.initialHistoryStaged());
        assertEquals(0,new AgentConfig(c).historyDate());
        SharedPoolClient.clearLocalForReset(c);
    }
    @Test public void oldSharedWorkCannotRepopulateAfterOptOutOrResetAndReenable()throws Exception{
        for(boolean reset:new boolean[]{false,true}){
            Context c=isolatedContext();rotationPending(c);
            SharedPoolClient pool=new SharedPoolClient(c);
            SharedPreferences prefs=c.getSharedPreferences("simhub_pool_v1",Context.MODE_PRIVATE);
            prefs.edit().putBoolean("requested",true).putBoolean("approved",true).putString("key_epochs","1").commit();
            byte[] key=new byte[32];key[0]=29;new SecretStore(c).putBytes("pool-key-1",key);
            byte[] iv=new byte[12];iv[0]=12;
            javax.crypto.Cipher cipher=javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE,new javax.crypto.spec.SecretKeySpec(key,"AES"),new javax.crypto.spec.GCMParameterSpec(128,iv));
            cipher.updateAAD("simhub-pool-sms-v1|default|other-node|event-1|100|sim-1|1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            JSONObject encrypted=new JSONObject().put("alg","A256GCM").put("iv",CryptoBox.b64(iv))
                .put("ct",CryptoBox.b64(cipher.doFinal("{\"body\":\"synthetic shared cache\"}".getBytes(java.nio.charset.StandardCharsets.UTF_8))));
            JSONObject row=new JSONObject().put("seq",1).put("deviceId","other-node").put("originEventId","event-1")
                .put("occurredAt",100).put("channelId","sim-1").put("epoch",1).put("ciphertext",encrypted);
            JSONObject response=new JSONObject().put("messages",new org.json.JSONArray().put(row));
            String previous=pool.privacyScope();
            assertEquals(1,pool.acceptDownloaded(previous,response,0,false));
            assertEquals(1,pool.cached(10).size());
            if(reset)SharedPoolClient.clearLocalForReset(c);else pool.disableLocalForPrivacy();
            assertFalse(pool.optedIn());assertTrue(pool.cached(10).isEmpty());
            assertNull(new SecretStore(c).getBytes("pool-key-1"));
            // Even reauthorizing with the same pool key cannot validate work from
            // before the consent change; the local generation must also match.
            prefs.edit().putBoolean("requested",true).putBoolean("approved",true).putString("key_epochs","1").commit();
            new SecretStore(c).putBytes("pool-key-1",key);
            assertNotEquals(previous,pool.privacyScope());
            try{pool.acceptDownloaded(previous,response,0,false);fail("Stale download accepted");}catch(java.io.IOException expected){}
            try{pool.stageInScope(previous,"old-event",100,"sim-1",new JSONObject().put("body","stale"));fail("Stale stage accepted");}catch(java.io.IOException expected){}
            try{pool.historyRowStaged(previous,1000,7,true);fail("Stale cursor accepted");}catch(java.io.IOException expected){}
            assertEquals(0,pool.pendingUploadCount());assertEquals(0,pool.historyDate());assertTrue(pool.cached(10).isEmpty());
            SharedPoolClient.clearLocalForReset(c);
        }
    }
    @Test public void interruptedOtaWorkersBecomeRetryableTerminalFailures()throws Exception{
        for(String stage:new String[]{"checking","downloading","verified"}){
            Context c=isolatedContext();String id="ota-recovery-"+UUID.randomUUID();
            LocalStore local=LocalStore.get(c);assertTrue(local.claimCommand(id,"ota.install"));
            SharedPreferences state=c.getSharedPreferences("simhub_remote_ota_v1",Context.MODE_PRIVATE);
            state.edit().putString("command",id).putString("stage",stage).putString("process","dead-process")
                .putString("operation","interrupted-operation").putInt("targetCode",stage.equals("checking")?0:Integer.MAX_VALUE)
                .putLong("updatedAt",1).commit();
            try{
                RemoteOta.reconcileInstalledVersion(c);
                assertEquals("failed",RemoteOta.currentStage(c));
                assertFalse(RemoteOta.active(c));
                assertEquals("update_interrupted_before_install",state.getString("error",""));
                assertEquals("failed",local.commandState(id));
            }finally{
                local.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
                local.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
            }
        }
    }
    @Test public void cancellingOrphanedOtaDoesNotWaitForWorkerAndLateCallbackCannotClobberNext(){
        Context c=isolatedContext();SharedPreferences state=c.getSharedPreferences("simhub_remote_ota_v1",Context.MODE_PRIVATE);
        state.edit().putString("command","synthetic-ota-cancel").putString("operation","old-operation")
            .putString("process","dead-process").putString("stage","checking").commit();
        assertTrue(RemoteOta.cancel(c));
        assertEquals("failed",RemoteOta.currentStage(c));assertFalse(RemoteOta.active(c));
        assertEquals("update_cancelled",state.getString("error",""));
        state.edit().putString("command","synthetic-new-ota").putString("operation","new-operation")
            .putString("stage","checking").putBoolean("cancelRequested",false).commit();
        RemoteOta.fail(c,"old-operation","late-failure");
        assertEquals("checking",RemoteOta.currentStage(c));
        try{RemoteOta.stage(c,"old-operation","installing");fail("Old worker changed replacement operation");}
        catch(IllegalStateException expected){}
    }
    @Test public void remoteOtaTerminalAckRecoversIdempotentlyAcrossCrashWindows()throws Exception{
        Context c=isolatedContext();
        LocalStore store=LocalStore.get(c);
        String id="ota-ack-"+UUID.randomUUID();
        assertTrue(store.claimCommand(id,"ota.install"));
        SharedPreferences state=c.getSharedPreferences("simhub_remote_ota_v1",Context.MODE_PRIVATE);
        long now=System.currentTimeMillis()/1000;
        // Crash after terminal prefs commit, before LocalStore.finishCommandAndQueueAck.
        state.edit().putString("command",id).putString("stage","failed").putString("error","update_interrupted_before_install")
            .putLong("updatedAt",now).putBoolean("ackPending",true).putString("ackCommandId",id)
            .putString("ackTerminalState","failed").putString("ackResult","{\"reason\":\"update_interrupted_before_install\"}")
            .putString("ackPhase","pending").putLong("ackUpdatedAt",now).commit();
        try{
            RemoteOta.reconcileInstalledVersion(c);
            assertEquals("failed",store.commandState(id));
            int acks=0;for(JSONObject a:store.pendingCommandAcks(100))if(id.equals(a.optString("commandId"))){acks++;assertEquals("failed",a.getString("state"));}
            assertEquals(1,acks);
            assertEquals("queued",state.getString("ackPhase",""));
            RemoteOta.reconcileInstalledVersion(c);
            int duplicate=0;for(JSONObject a:store.pendingCommandAcks(100))if(id.equals(a.optString("commandId")))duplicate++;
            assertEquals(1,duplicate);
            // Crash after durable ACK upload confirmation, before the local marker clears.
            store.markCommandAckSent(id,"failed");
            assertTrue(store.isCommandAckConfirmed(id,"failed"));
            RemoteOta.reconcileInstalledVersion(c);
            assertFalse(state.getBoolean("ackPending",true));
            int afterUpload=0;for(JSONObject a:store.pendingCommandAcks(100))if(id.equals(a.optString("commandId")))afterUpload++;
            assertEquals(0,afterUpload);
            store.finishCommandAndQueueAck(id,"failed",new JSONObject().put("reason","duplicate"));
            int afterRepeat=0;for(JSONObject a:store.pendingCommandAcks(100))if(id.equals(a.optString("commandId")))afterRepeat++;
            assertEquals(0,afterRepeat);

            // Normal finish path persists the marker and clears it after ack upload.
            String id2="ota-ack-normal-"+UUID.randomUUID();
            assertTrue(store.claimCommand(id2,"ota.install"));
            state.edit().putString("command",id2).putString("stage","downloading")
                .putString("process","dead-process").putString("operation","op-"+id2)
                .putInt("targetCode",Integer.MAX_VALUE).putLong("updatedAt",1)
                .putBoolean("cancelRequested",false).commit();
            RemoteOta.fail(c,"synthetic_failure");
            assertEquals("failed",store.commandState(id2));
            assertTrue(state.getBoolean("ackPending",false));
            boolean normalAck=false;for(JSONObject a:store.pendingCommandAcks(100))if(id2.equals(a.optString("commandId")))normalAck=true;
            assertTrue(normalAck);
            store.markCommandAckSent(id2,"failed");
            RemoteOta.onCommandAckUploaded(c,id2,"failed");
            assertFalse(state.getBoolean("ackPending",true));
            store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id2});
            store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id2});
        }finally{
            store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
            store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
        }
    }
    @Test public void nodeKeyRotationIsDurableAndStaleClaimsRecoverWithEvidence()throws Exception{
        Context c=isolatedContext();
        LocalStore store=LocalStore.get(c);
        AgentConfig cfg=new AgentConfig(c);
        byte[] oldKey=new byte[32];oldKey[0]=21;
        String oldKid=CryptoBox.keyId(oldKey);
        cfg.setNodeEnrollment("https://relay.example.invalid","dev-"+UUID.randomUUID(),"synthetic","old-token",oldKid,oldKey);
        // A stale/tampered keyId mirror must never brick CryptoBox.
        c.getSharedPreferences("simhub_config",Context.MODE_PRIVATE).edit().putString("node_key_id","tampered-kid").commit();
        CryptoBox repaired=new CryptoBox(c);
        assertEquals(oldKid,repaired.keyId());
        assertEquals(oldKid,cfg.nodeKeyId());
        byte[] newKey=new byte[32];newKey[0]=22;
        String newKid=CryptoBox.keyId(newKey);
        String cmd1="rotate-pre-"+UUID.randomUUID();
        String cmd2="rotate-post-"+UUID.randomUUID();
        String cmd3="rotate-missing-"+UUID.randomUUID();
        try{
            assertTrue(store.claimCommand(cmd1,"node.rotate_key"));
            store.getWritableDatabase().execSQL("UPDATE processed_commands SET processed_at=1 WHERE id=?",new Object[]{cmd1});
            store.recordNodeKeyRotationPrepared(cmd1,newKid,oldKid);
            store.recoverStaleClaims(c);
            assertEquals("failed",store.commandState(cmd1));
            JSONObject ev1=store.nodeKeyRotationEvidence(cmd1);
            assertNotNull(ev1);assertEquals("interrupted_before_apply",ev1.getString("error"));
            assertEquals(newKid,ev1.getString("targetKeyId"));
            boolean ack1=false;for(JSONObject a:store.pendingCommandAcks(100))if(cmd1.equals(a.optString("commandId"))){ack1=true;assertEquals("failed",a.getString("state"));}
            assertTrue(ack1);
            assertEquals(oldKid,cfg.nodeKeyId());
            assertTrue(store.claimCommand(cmd2,"node.rotate_key"));
            store.getWritableDatabase().execSQL("UPDATE processed_commands SET processed_at=1 WHERE id=?",new Object[]{cmd2});
            store.recordNodeKeyRotationPrepared(cmd2,newKid,oldKid);
            cfg.rotateNodeKey(newKid,newKey);
            store.recoverStaleClaims(c);
            assertEquals("succeeded",store.commandState(cmd2));
            JSONObject ev2=store.nodeKeyRotationEvidence(cmd2);
            assertNotNull(ev2);assertEquals("recovered_after_restart",ev2.getString("error"));
            boolean ack2=false;for(JSONObject a:store.pendingCommandAcks(100))if(cmd2.equals(a.optString("commandId"))){ack2=true;assertEquals("succeeded",a.getString("state"));assertEquals(newKid,a.getJSONObject("result").optString("keyId"));}
            assertTrue(ack2);
            assertTrue(store.claimCommand(cmd3,"node.rotate_key"));
            store.getWritableDatabase().execSQL("UPDATE processed_commands SET processed_at=1 WHERE id=?",new Object[]{cmd3});
            store.recoverStaleClaims(c);
            assertEquals("failed",store.commandState(cmd3));
            JSONObject ev3=store.nodeKeyRotationEvidence(cmd3);
            assertNull(ev3);
            boolean ack3=false;for(JSONObject a:store.pendingCommandAcks(100))if(cmd3.equals(a.optString("commandId"))){ack3=true;assertEquals("failed",a.getString("state"));}
            assertTrue(ack3);
        }finally{
            for(String id:new String[]{cmd1,cmd2,cmd3}){
                store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
                store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
            }
            store.getWritableDatabase().delete("node_key_rotations","command_id=?",new String[]{cmd1});
            store.getWritableDatabase().delete("node_key_rotations","command_id=?",new String[]{cmd2});
        }
    }
    @Test public void pendingSmsStagingConditionalSentAndReconcilerAdvancesRows()throws Exception{
        Context c=isolatedContext();
        LocalStore store=LocalStore.get(c);
        byte[] key=new byte[32];key[0]=31;
        AgentConfig cfg=new AgentConfig(c);
        cfg.setNodeEnrollment("https://relay.example.invalid","dev-"+UUID.randomUUID(),"synthetic",
            "synthetic-token-1234567890123456789012345678901234567890",CryptoBox.keyId(key),key);
        JSONObject payload=new JSONObject().put("direction","out").put("recipient","+10000000000")
            .put("body","synthetic body").put("occurredAt",100).put("subscriptionId",-1);
        String id0="sms-cond-"+UUID.randomUUID();
        String id1="sms-sent-"+UUID.randomUUID();
        String id2="sms-fail-"+UUID.randomUUID();
        String id3="sms-unknown-"+UUID.randomUUID();
        String id4="sms-predispatch-"+UUID.randomUUID();
        String id5="sms-expire-"+UUID.randomUUID();
        String[] ids={id0,id1,id2,id3,id4,id5};
        long now=System.currentTimeMillis()/1000;
        try{
            store.beginPendingSms(id0,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.markPendingProviderInserted(id0,"",null);
            store.markPendingDispatchStarted(id0);
            LocalStore.PendingStatus st0=store.recordSentPart(id0,0,true,0);
            assertEquals(1,st0.sentOk);assertEquals(0,st0.sentFail);
            st0=store.recordSentPart(id0,0,false,-1);
            assertEquals(1,st0.sentOk);assertEquals(0,st0.sentFail);
            store.removePendingSms(id0);

            assertTrue(store.claimCommand(id1,"sms.send"));
            store.beginPendingSms(id1,"",2,PendingSmsCrypto.encrypt(c,payload),-1);
            store.markPendingDispatchStarted(id1);
            store.recordSentPart(id1,0,true,0);store.recordSentPart(id1,1,true,0);
            PendingSmsReconciler.reconcile(c,store,now+5,3600);
            assertEquals("sent",store.commandState(id1));
            assertTrue(store.hasSeenEvent("sms-command-"+id1+"-sent"));
            assertTrue(store.hasPendingSms(id1));
            store.recordDeliveredPart(id1,0,true,0);store.recordDeliveredPart(id1,1,true,0);
            PendingSmsReconciler.reconcile(c,store,now+5,3600);
            assertEquals("delivered",store.commandState(id1));
            assertTrue(store.hasSeenEvent("sms-command-"+id1+"-delivered"));
            assertFalse(store.hasPendingSms(id1));

            assertTrue(store.claimCommand(id2,"sms.send"));
            store.beginPendingSms(id2,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.markPendingDispatchStarted(id2);
            store.recordSentPart(id2,0,false,2);
            PendingSmsReconciler.reconcile(c,store,now+5,3600);
            assertEquals("failed",store.commandState(id2));
            assertTrue(store.hasSeenEvent("sms-command-"+id2+"-failed"));
            assertFalse(store.hasPendingSms(id2));

            assertTrue(store.claimCommand(id3,"sms.send"));
            store.beginPendingSms(id3,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.markPendingDispatchStarted(id3);
            store.getWritableDatabase().execSQL("UPDATE pending_sms SET created_at=created_at-10000, dispatch_started_at=dispatch_started_at-10000 WHERE command_id=?",new Object[]{id3});
            PendingSmsReconciler.reconcile(c,store,now+5,3600);
            assertEquals("outcome_unknown",store.commandState(id3));
            assertFalse(store.hasPendingSms(id3));

            assertTrue(store.claimCommand(id4,"sms.send"));
            store.beginPendingSms(id4,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.getWritableDatabase().execSQL("UPDATE pending_sms SET created_at=created_at-1000 WHERE command_id=?",new Object[]{id4});
            PendingSmsReconciler.reconcile(c,store,now+5,3600);
            assertEquals("failed",store.commandState(id4));
            JSONObject ack4=null;for(JSONObject a:store.pendingCommandAcks(100))if(id4.equals(a.optString("commandId")))ack4=a;
            assertNotNull(ack4);assertEquals("dispatch_not_started",ack4.getJSONObject("result").optString("reason"));
            assertFalse(store.hasPendingSms(id4));

            store.beginPendingSms(id5,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.markPendingDispatchStarted(id5);
            store.recordSentPart(id5,0,true,0);
            store.getWritableDatabase().execSQL("UPDATE pending_sms SET created_at=created_at-10000 WHERE command_id=?",new Object[]{id5});
            assertTrue(store.expireStalePendingSms(0).contains(id5));
            assertTrue(store.hasPendingSms(id5));
        }finally{
            for(String id:ids)store.removePendingSms(id);
            for(String id:new String[]{id1,id2,id3,id4}){
                store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
                store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
            }
            for(String suffix:new String[]{"-sent","-failed","-delivered"}){
                store.getWritableDatabase().delete("events","id=?",new String[]{"sms-command-"+id1+suffix});
            }
            store.getWritableDatabase().delete("events","id=?",new String[]{"sms-command-"+id2+"-failed"});
        }
    }
    @Test public void enrollmentResetJournalResumesFromEveryCrashPointAndKeepsLocalEvidence()throws Exception{
        int steps=EnrollmentManager.resetStepCount();
        assertTrue(steps>=7);
        for(int k=0;k<=steps;k++){
            Context c=isolatedContext();
            AgentConfig cfg=new AgentConfig(c);
            byte[] key=new byte[32];key[0]=7;
            cfg.setNodeEnrollment("https://relay.example.invalid","dev-"+UUID.randomUUID(),"synthetic",
                "synthetic-token-1234567890123456789012345678901234567890",CryptoBox.keyId(key),key);
            LocalStore store=LocalStore.get(c);
            JSONObject payload=new JSONObject().put("direction","out").put("recipient","+10000000000")
                .put("body","preserved local body").put("occurredAt",100).put("subscriptionId",-1);
            String relayId="relay-sms-"+UUID.randomUUID();
            String localId="local-"+UUID.randomUUID();
            String p2pId="p2p-"+UUID.randomUUID();
            store.beginPendingSms(relayId,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.beginPendingSms(localId,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            store.beginPendingSms(p2pId,"",1,PendingSmsCrypto.encrypt(c,payload),-1);
            assertTrue(store.claimCommand(relayId,"sms.send"));
            String resetId=EnrollmentResetJournal.beginIfNeeded(c,"crash-test");
            EnrollmentManager.runResetStepsUpTo(c,resetId,k,true,false);
            assertTrue("journal must stay active after crash point "+k,EnrollmentResetJournal.isActive(c));
            assertTrue(EnrollmentManager.resumePendingReset(c));
            assertFalse(EnrollmentResetJournal.isActive(c));
            assertFalse(new AgentConfig(c).isEnrolled());
            assertNull(new AgentConfig(c).nodeKey());
            assertNull(new AgentConfig(c).deviceToken());
            assertFalse(store.hasPendingSms(relayId));
            assertTrue(store.hasPendingSms(localId));
            assertTrue(store.hasPendingSms(p2pId));
            JSONObject tombstones=EnrollmentResetJournal.tombstones(c);
            assertTrue(tombstones.optInt("pendingSms",0)>0);
            assertTrue(tombstones.optInt("relayCommands",0)>0);
            List<JSONObject> rows=store.outcomeTombstones(50);
            assertFalse(rows.isEmpty());
            String evidence=c.getSharedPreferences(EnrollmentResetJournal.PREF,Context.MODE_PRIVATE).getAll().toString()+" "+rows.toString();
            assertFalse(evidence.contains("preserved local body"));
            assertFalse(evidence.contains("+10000000000"));
            assertFalse(evidence.contains("synthetic-token"));
            store.removePendingSms(localId);
            store.removePendingSms(p2pId);
        }
    }
    @Test public void localUpdateJournalPersistsAndReconcilesIndependently()throws Exception{
        Context c=isolatedContext();
        String sha="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        int installed=RemoteOta.installedVersionCode(c);
        assertTrue(installed>0);
        JSONObject metadata=new JSONObject().put("versionCode",installed+1).put("versionName","9.9.9").put("sha256",sha);
        String op=LocalUpdateJournal.begin(c,metadata);
        assertTrue(LocalUpdateJournal.isActive(c));
        assertEquals(op,LocalUpdateJournal.operationId(c));
        assertEquals("9.9.9",LocalUpdateJournal.targetVersion(c));
        assertEquals(sha,LocalUpdateJournal.targetSha256(c));
        LocalUpdateJournal.stage(c,op,"downloading");
        LocalUpdateJournal.setSession(c,op,42);
        assertEquals(42,LocalUpdateJournal.sessionId(c));
        c.getSharedPreferences(LocalUpdateJournal.PREF,Context.MODE_PRIVATE).edit().putString("process","dead-process").commit();
        LocalUpdateJournal.reconcile(c);
        assertFalse(LocalUpdateJournal.isActive(c));
        assertEquals("failed",LocalUpdateJournal.currentStage(c));
        assertEquals("update_interrupted_before_install",LocalUpdateJournal.error(c));

        JSONObject matching=new JSONObject().put("versionCode",installed).put("versionName","9.9.8").put("sha256",sha);
        String op2=LocalUpdateJournal.begin(c,matching);
        LocalUpdateJournal.stage(c,op2,"installing");
        c.getSharedPreferences(LocalUpdateJournal.PREF,Context.MODE_PRIVATE).edit().putString("process","dead-process").putInt("sessionId",77).commit();
        LocalUpdateJournal.reconcile(c);
        assertFalse(LocalUpdateJournal.isActive(c));
        assertEquals("succeeded",LocalUpdateJournal.currentStage(c));

        JSONObject failing=new JSONObject().put("versionCode",installed+2).put("versionName","9.9.7").put("sha256",sha);
        String op3=LocalUpdateJournal.begin(c,failing);
        LocalUpdateJournal.stage(c,op3,"installing");
        LocalUpdateJournal.setSession(c,op3,88);
        android.content.Intent failIntent=new android.content.Intent("com.blackkcold.simhub.UPDATE_STATUS")
            .putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,android.content.pm.PackageInstaller.STATUS_FAILURE)
            .putExtra("sessionId",88).putExtra("remoteOta",false).putExtra("localOperation",op3);
        new UpdateInstallReceiver().onReceive(c,failIntent);
        assertFalse(LocalUpdateJournal.isActive(c));
        assertEquals("failed",LocalUpdateJournal.currentStage(c));
        assertEquals("installer_status_"+android.content.pm.PackageInstaller.STATUS_FAILURE,LocalUpdateJournal.error(c));
        SharedPreferences remote=c.getSharedPreferences("simhub_remote_ota_v1",Context.MODE_PRIVATE);
        assertFalse(remote.contains("command"));
        assertFalse(remote.contains("ackPending"));

        JSONObject newer=new JSONObject().put("versionCode",installed+3).put("versionName","9.9.6").put("sha256",sha);
        String op4=LocalUpdateJournal.begin(c,newer);
        LocalUpdateJournal.stage(c,op4,"installing");
        LocalUpdateJournal.setSession(c,op4,99);
        android.content.Intent oldIntent=new android.content.Intent("com.blackkcold.simhub.UPDATE_STATUS")
            .putExtra(android.content.pm.PackageInstaller.EXTRA_STATUS,android.content.pm.PackageInstaller.STATUS_FAILURE)
            .putExtra("sessionId",88).putExtra("remoteOta",false).putExtra("localOperation",op3);
        new UpdateInstallReceiver().onReceive(c,oldIntent);
        assertTrue(LocalUpdateJournal.isActive(c));
        assertEquals("installing",LocalUpdateJournal.currentStage(c));
        LocalUpdateJournal.fail(c,op4,"test_cleanup");
    }
    @Test public void tokenRotationEvidenceIsMetadataOnlyAndRecordsOutcomes()throws Exception{
        Context c=isolatedContext();
        AgentConfig config=rotationPending(c);
        assertEquals("staged",config.tokenRotationLastResult());
        assertEquals(1,config.pendingTokenExpiresAt());
        assertTrue(config.tokenRotationStagedAt()>0);
        SharedPreferences raw=c.getSharedPreferences("simhub_config",Context.MODE_PRIVATE);
        for(java.util.Map.Entry<String,?> entry:raw.getAll().entrySet())
            assertFalse(String.valueOf(entry.getValue()).contains("candidate-token"));
        ApiClient client=new ApiClient(c,(method,path,body,token)->{
            if("candidate-token".equals(token))throw new ApiClient.ApiFailure(401,"unauthorized","synthetic rejection",0);
            return new JSONObject().put("resetRequired",false);
        });
        assertFalse(client.recoverPendingDeviceToken());
        assertFalse(config.tokenRotationPending());
        assertEquals("discarded_after_verification",config.tokenRotationLastResult());
        assertNull(config.pendingDeviceToken());
        assertTrue(config.tokenRotationLastResultAt()>0);
        AgentConfig again=new AgentConfig(c);
        again.stageDeviceToken("candidate-two",2);
        ApiClient commitClient=new ApiClient(c,(method,path,body,token)->new JSONObject().put("tokenIssuedAt",4321));
        assertFalse(commitClient.recoverPendingDeviceToken());
        assertEquals(4321,again.tokenIssuedAt());
        assertEquals("committed",again.tokenRotationLastResult());
    }
}
