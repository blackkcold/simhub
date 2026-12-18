package com.blackkcold.simhub;

import android.content.Context;
import android.content.SharedPreferences;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.UUID;

public final class AgentConfig {
    private static final String PREF="simhub_config";
    private static final String SECRET_DEVICE_TOKEN="device_token";
    private static final String SECRET_PENDING_DEVICE_TOKEN="pending_device_token";
    private static final String SECRET_VAULT_KEY="vault_key";
    private static final String SECRET_NODE_KEY="node_key";
    private static final String SECRET_NODE_KEY_BUNDLE="node_key_bundle_v2";
    private static final String SECRET_LOCAL_QUEUE_KEY="local_queue_key";
    private final SharedPreferences prefs;
    private final SecretStore secrets;

    public AgentConfig(Context c){prefs=c.getSharedPreferences(PREF,Context.MODE_PRIVATE);secrets=new SecretStore(c);}
    public String pendingPairId(){return prefs.getString("pending_pair_id","");}
    public String pendingPairToken()throws Exception{return secrets.getString("pending_pair_token");}
    public String pendingPairProof()throws Exception{return secrets.getString("pending_pair_proof");}
    public void stagePairCompletion(String id,String token,String proof)throws Exception{
        secrets.putString("pending_pair_token",token);
        secrets.putString("pending_pair_proof",proof);
        if(!prefs.edit().putString("pending_pair_id",id).commit())throw new IllegalStateException("Unable to commit pairing journal");
    }
    public void clearPairCompletion(){
        // Remove secrets first so a crash never leaves orphan pair credentials;
        // completePending treats a missing pair journal secret as already completed.
        secrets.remove("pending_pair_token");
        secrets.remove("pending_pair_proof");
        if(!prefs.edit().remove("pending_pair_id").commit())
            throw new IllegalStateException("Unable to commit pairing journal completion");
    }
    /** These lifecycle states must not be inferred from isEnrolled(): a reset still owns credentials. */
    public enum EnrollmentState { UNPAIRED, ACTIVE, RESET_PENDING, RECOVERY }
    public EnrollmentState enrollmentState(){
        if(resetPending())return resetRecoveryRequired()?EnrollmentState.RECOVERY:EnrollmentState.RESET_PENDING;
        return !server().isEmpty()&&!deviceId().isEmpty()&&deviceToken()!=null
                &&(nodeKey()!=null||vaultKey()!=null)?EnrollmentState.ACTIVE:EnrollmentState.UNPAIRED;
    }
    public boolean isEnrolled(){return enrollmentState()==EnrollmentState.ACTIVE;}
    public boolean resetPending(){return prefs.getBoolean("reset_pending",false);}
    public boolean resetRecoveryRequired(){return prefs.getBoolean("reset_recovery_required",false);}
    public void markResetRecoveryRequired(){
        if(!prefs.edit().putBoolean("reset_recovery_required",true).commit())
            throw new IllegalStateException("Unable to persist reset recovery state");
    }
    public void retryPendingReset(){
        if(!prefs.edit().remove("reset_recovery_required").remove("sync_backoff_failures").remove("next_sync_allowed_at").commit())
            throw new IllegalStateException("Unable to persist reset retry state");
    }
    public boolean remoteResetNotified(){return prefs.getBoolean("remote_reset_notified",false);}
    public void markRemoteResetNotified(){
        if(!prefs.edit().putBoolean("remote_reset_notified",true).commit())
            throw new IllegalStateException("Unable to persist remote reset notification state");
    }
    public boolean remoteResetPending(){return prefs.getBoolean("remote_reset_pending",false);}
    public void markRemoteResetPending(){
        if(!prefs.edit().putBoolean("reset_pending",true).putBoolean("remote_reset_pending",true)
                .remove("reset_recovery_required").remove("sync_backoff_failures").remove("next_sync_allowed_at").commit())
            throw new IllegalStateException("Unable to persist pending reset state");
    }
    public void markResetPending(){
        if(!prefs.edit().putBoolean("reset_pending",true).remove("reset_recovery_required")
                .remove("sync_backoff_failures").remove("next_sync_allowed_at").commit())
            throw new IllegalStateException("Unable to persist pending reset state");
    }
    public String server(){return prefs.getString("server","");}
    public String deviceId(){return prefs.getString("device_id","");}
    public String enrollmentGeneration(){return prefs.getString("enrollment_generation","legacy");}
    public String deviceName(){return prefs.getString("device_name","Android SIM Node");}
    public boolean alwaysOn(){return prefs.getBoolean("always_on",false);}
    public void setAlwaysOn(boolean v){
        if(!prefs.edit().putBoolean("always_on",v).commit())
            throw new IllegalStateException("Unable to persist always-on preference");
    }
    public boolean dataFallbackEnabled(){return prefs.getBoolean("data_fallback_enabled",false);}
    public String dataFallbackChannel(){return prefs.getString("data_fallback_channel","");}
    public long dataFallbackRevision(){return prefs.getLong("data_fallback_revision",0);}
    public void setDataFallback(boolean enabled,String channel,long revision){
        prefs.edit().putBoolean("data_fallback_enabled",enabled)
                .putString("data_fallback_channel",enabled?channel:"")
                .putLong("data_fallback_revision",enabled?revision:0).apply();
    }
    public long nextSyncAllowedAt(){return prefs.getLong("next_sync_allowed_at",0L);}
    public void setNextSyncAllowedAt(long at){prefs.edit().putLong("next_sync_allowed_at",at).apply();}
    public synchronized int incrementSyncBackoff(){
        int failures=Math.min(9,prefs.getInt("sync_backoff_failures",0)+1);
        prefs.edit().putInt("sync_backoff_failures",failures).apply();
        return failures;
    }
    public int syncBackoffFailures(){return prefs.getInt("sync_backoff_failures",0);}
    public void resetSyncBackoff(){prefs.edit().remove("sync_backoff_failures").remove("next_sync_allowed_at").remove("sync_backoff_failures").apply();}
    public long historyDate(){
        if(prefs.contains("history_cursor_date")) return prefs.getLong("history_cursor_date",0L);
        long legacy=prefs.getLong("last_history_sync",0L);
        return legacy>0?Math.max(0,legacy-1):0L;
    }
    public long historyId(){return prefs.getLong("history_cursor_id",-1L);}
    public boolean historyInitialized(){return prefs.getBoolean("history_initialized_v2",false);}
    public void setHistoryInitialized(boolean value){prefs.edit().putBoolean("history_initialized_v2",value).apply();}
    public long historyBackfillDate(){return prefs.getLong("history_backfill_date",0L);}
    public long historyBackfillId(){return prefs.getLong("history_backfill_id",-1L);}
    public void setHistoryBackfillCursor(long date,long id){prefs.edit().putLong("history_backfill_date",date).putLong("history_backfill_id",id).apply();}

    public void setHistoryCursor(long date,long id){prefs.edit().putLong("history_cursor_date",date).putLong("history_cursor_id",id).apply();}
    // Independent rolling cursor. Resetting the pass is required: Android 17 can
    // reveal previously hidden OTP rows hours after newer visible SMS.
    public long reconcileDate(){return prefs.getLong("reconcile_cursor_date",0L);}
    public long reconcileId(){return prefs.getLong("reconcile_cursor_id",-1L);}
    public void setReconcileCursor(long date,long id){prefs.edit().putLong("reconcile_cursor_date",date).putLong("reconcile_cursor_id",id).apply();}
    public void resetReconcileCursor(){prefs.edit().remove("reconcile_cursor_date").remove("reconcile_cursor_id").apply();}

    public void recordQueueFailure(){prefs.edit().putLong("queue_failures",prefs.getLong("queue_failures",0)+1).putLong("last_queue_failure_at",System.currentTimeMillis()/1000).apply();}
    public long queueFailures(){return prefs.getLong("queue_failures",0);}
    public long lastQueueFailureAt(){return prefs.getLong("last_queue_failure_at",0);}
    public void recordSmsReceived(long at){prefs.edit().putLong("last_sms_received_at",at).apply();}
    public void recordSmsProviderError(String reason){prefs.edit().putString("sms_provider_error",reason==null?"unknown":reason.substring(0,Math.min(80,reason.length()))).apply();}
    public void clearSmsProviderError(){prefs.edit().remove("sms_provider_error").apply();}
    public String smsProviderError(){return prefs.getString("sms_provider_error","");}
    public void recordCommandFetch(int count){
        if(!isEnrolled())return;
        prefs.edit().putLong("last_command_fetch_at",System.currentTimeMillis()/1000)
                .putInt("last_command_fetch_count",Math.max(0,count))
                .remove("last_command_fetch_error").apply();
    }
    public void recordCommandFetchError(String reason){
        if(!isEnrolled())return;
        prefs.edit().putString("last_command_fetch_error",
                reason==null?"unknown":reason.substring(0,Math.min(80,reason.length()))).apply();
    }
    public long lastCommandFetchAt(){return prefs.getLong("last_command_fetch_at",0);}
    public int lastCommandFetchCount(){return prefs.getInt("last_command_fetch_count",0);}
    public String lastCommandFetchError(){return prefs.getString("last_command_fetch_error","");}
    public void recordSyncSuccess(){if(!isEnrolled())return;prefs.edit().putLong("last_sync_success_at",System.currentTimeMillis()/1000).remove("last_sync_error").apply();}
    public void recordSyncError(String reason){if(!isEnrolled()&&!resetPending())return;prefs.edit().putString("last_sync_error",reason==null?"unknown":reason.substring(0,Math.min(80,reason.length()))).apply();}
    public void recordSmsBroadcast(){
        prefs.edit().putLong("last_sms_broadcast_at",System.currentTimeMillis()/1000).apply();
    }
    public long lastSmsBroadcastAt(){return prefs.getLong("last_sms_broadcast_at",0L);}
    // Metadata-only pipeline checkpoints. Counts never include SMS body or number.
    // A monotonic generation avoids losing Provider notifications that share a second
    // with a completed scan. All AgentConfig instances serialize on this same lock.
    private static final Object SMS_CHANGE_LOCK=new Object();
    public void recordSmsProviderChange(){
        synchronized(SMS_CHANGE_LOCK){
            long next=prefs.getLong("sms_change_generation",0)+1;
            prefs.edit().putLong("sms_change_generation",next)
                    .putLong("last_sms_provider_change",System.currentTimeMillis()/1000).apply();
        }
    }
    public long smsChangeGeneration(){return prefs.getLong("sms_change_generation",0);}
    public long smsScannedGeneration(){return prefs.getLong("sms_scanned_generation",0);}
    /** Commit only the generation observed before the scan; later events remain dirty. */
    public void markSmsScanned(long observed){
        synchronized(SMS_CHANGE_LOCK){
            if(observed>prefs.getLong("sms_scanned_generation",0))
                prefs.edit().putLong("sms_scanned_generation",observed).apply();
        }
    }
    public long lastSmsProviderChangeAt(){return prefs.getLong("last_sms_provider_change",0L);}
    public void recordUploadAttempt(){if(!isEnrolled())return;prefs.edit().putLong("last_upload_attempt_at",System.currentTimeMillis()/1000).apply();}
    public long lastUploadAttemptAt(){return prefs.getLong("last_upload_attempt_at",0L);}
    public synchronized void recordUploadSuccess(int uploaded){
        if(uploaded<=0||!isEnrolled())return;
        prefs.edit().putLong("last_upload_at",System.currentTimeMillis()/1000)
            .putInt("last_upload_count",uploaded)
            .putLong("uploaded_total",prefs.getLong("uploaded_total",0L)+uploaded)
            .remove("last_upload_error").apply();
    }
    public long lastUploadAt(){return prefs.getLong("last_upload_at",0L);}
    public int lastUploadCount(){return prefs.getInt("last_upload_count",0);}
    public long uploadedTotal(){return prefs.getLong("uploaded_total",0L);}
    public void recordUploadError(String code){if(!isEnrolled())return;prefs.edit().putString("last_upload_error",safeError(code)).apply();}
    public String lastUploadError(){return prefs.getString("last_upload_error","");}
    public void clearUploadError(){prefs.edit().remove("last_upload_error").apply();}
    public void recordEventQueueError(String code){if(!isEnrolled())return;prefs.edit().putString("last_queue_error",safeError(code)).apply();}
    public String lastEventQueueError(){return prefs.getString("last_queue_error","");}
    private static String safeError(String code){return code==null?"unknown":code.replaceAll("[^A-Za-z0-9_.-]","_").substring(0,Math.min(64,code.length()));}

    public void recordSmsReconcile(int scanned){
        prefs.edit().putLong("last_reconcile_at",System.currentTimeMillis()/1000)
                .putInt("last_reconcile_count",Math.max(0,scanned)).apply();
    }
    public long lastReconcileAt(){return prefs.getLong("last_reconcile_at",0L);}
    public int lastReconcileCount(){return prefs.getInt("last_reconcile_count",0);}
    public long lastSmsReceivedAt(){return prefs.getLong("last_sms_received_at",0);}
    public long lastSyncSuccessAt(){return prefs.getLong("last_sync_success_at",0);}
    public String lastSyncError(){return prefs.getString("last_sync_error","");}
    public void clearQueueFailures(){prefs.edit().remove("queue_failures").remove("last_queue_failure_at").apply();}
    public String deviceToken(){try{return secrets.getString(SECRET_DEVICE_TOKEN);}catch(Exception e){return null;}}
    public long tokenIssuedAt(){return prefs.getLong("token_issued_at",0);}
    public boolean tokenRotationPending(){return prefs.getBoolean("token_rotation_pending",false);}
    public String pendingDeviceToken(){
        if(!prefs.getBoolean("token_rotation_pending",false))return null;
        try{return secrets.getString(SECRET_PENDING_DEVICE_TOKEN);}catch(Exception e){return null;}
    }
    public long pendingTokenExpiresAt(){return prefs.getLong("pending_token_expires_at",0);}
    public long tokenRotationStagedAt(){return prefs.getLong("token_rotation_staged_at",0);}
    public String tokenRotationLastResult(){return prefs.getString("token_rotation_last_result","");}
    public long tokenRotationLastResultAt(){return prefs.getLong("token_rotation_last_result_at",0);}
    /** Metadata-only local evidence; never includes the candidate or active secret. */
    public org.json.JSONObject tokenRotationEvidence(){
        org.json.JSONObject out=new org.json.JSONObject();
        try{
            out.put("tokenIssuedAt",tokenIssuedAt())
                .put("pendingTokenRotation",tokenRotationPending())
                .put("pendingTokenExpiresAt",tokenRotationPending()?pendingTokenExpiresAt():0)
                .put("stagedAt",tokenRotationStagedAt())
                .put("lastResult",tokenRotationLastResult())
                .put("lastResultAt",tokenRotationLastResultAt());
        }catch(Exception ignored){}
        return out;
    }
    public void recordTokenRotationResult(String result){
        String safe=safeError(result);
        if(!prefs.edit().putString("token_rotation_last_result",safe)
                .putLong("token_rotation_last_result_at",System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("Unable to persist device-token rotation evidence");
    }
    public void stageDeviceToken(String token,long expiresAt)throws Exception{
        secrets.putString(SECRET_PENDING_DEVICE_TOKEN,token);
        long now=System.currentTimeMillis()/1000;
        // Candidate expiry and local result evidence contain metadata only; the
        // token itself stays in the Keystore-protected SecretStore.
        if(!prefs.edit().putBoolean("token_rotation_pending",true)
                .putLong("pending_token_expires_at",expiresAt)
                .putLong("token_rotation_staged_at",now)
                .putString("token_rotation_last_result","staged")
                .putLong("token_rotation_last_result_at",now).commit()){
            try{secrets.remove(SECRET_PENDING_DEVICE_TOKEN);}catch(Exception ignored){}
            throw new IllegalStateException("Unable to persist device-token recovery journal");
        }
    }
    public void discardPendingDeviceToken(){
        // Remove the candidate secret first. If the process dies before the flag
        // clears, recovery observes the missing candidate and clears the journal
        // without promoting the unverified candidate.
        secrets.remove(SECRET_PENDING_DEVICE_TOKEN);
        long now=System.currentTimeMillis()/1000;
        if(!prefs.edit().putBoolean("token_rotation_pending",false)
                .remove("pending_token_expires_at")
                .putString("token_rotation_last_result","discarded_after_verification")
                .putLong("token_rotation_last_result_at",now).commit())
            throw new IllegalStateException("Unable to clear device-token recovery journal");
    }
    /** Recovery path when a crash left the pending flag set without its Keystore candidate. */
    public void clearPendingDeviceTokenJournal(String result){
        long now=System.currentTimeMillis()/1000;
        if(!prefs.edit().putBoolean("token_rotation_pending",false)
                .remove("pending_token_expires_at")
                .putString("token_rotation_last_result",safeError(result))
                .putLong("token_rotation_last_result_at",now).commit())
            throw new IllegalStateException("Unable to clear device-token recovery journal");
        try{secrets.remove(SECRET_PENDING_DEVICE_TOKEN);}catch(Exception ignored){}
    }
    public void commitDeviceToken(long issuedAt)throws Exception{
        String pending=pendingDeviceToken();
        if(pending==null||pending.isBlank())throw new IllegalStateException("Pending device token missing");
        secrets.putString(SECRET_DEVICE_TOKEN,pending);
        long now=System.currentTimeMillis()/1000;
        // Clear the journal only after the active credential is durable. If the
        // process dies before this commit, the retained candidate can be retried.
        if(!prefs.edit().putLong("token_issued_at",issuedAt)
                .putBoolean("token_rotation_pending",false).remove("pending_token_expires_at")
                .putString("token_rotation_last_result","committed")
                .putLong("token_rotation_last_result_at",now).commit())
            throw new IllegalStateException("Unable to commit device-token recovery journal");
        secrets.remove(SECRET_PENDING_DEVICE_TOKEN);
    }
    public byte[] vaultKey(){try{return secrets.getBytes(SECRET_VAULT_KEY);}catch(Exception e){return null;}}
    public byte[] nodeKey(){NodeKeyRecord record=readNodeKeyRecord();return record==null?null:record.key;}
    public String nodeKeyId(){
        NodeKeyRecord record=readNodeKeyRecord();
        return record==null?prefs.getString("node_key_id",""):record.keyId;
    }
    public boolean hasIndependentNodeKey(){
        NodeKeyRecord record=readNodeKeyRecord();
        return record!=null&&record.key.length==32&&!record.keyId.isBlank();
    }
    private static final class NodeKeyRecord {
        final byte[] key;final String keyId;
        NodeKeyRecord(byte[] key,String keyId){this.key=key;this.keyId=keyId;}
    }
    private synchronized void writeNodeKeyBundle(String keyId,byte[] key)throws Exception{
        // A single Keystore-wrapped record keeps the key and its fingerprint
        // consistent across crashes. The preference mirror is only a cache.
        secrets.putString(SECRET_NODE_KEY_BUNDLE,keyId+"\n"+CryptoBox.b64(key));
    }
    private synchronized NodeKeyRecord readNodeKeyRecord(){
        try{
            String bundle=secrets.getString(SECRET_NODE_KEY_BUNDLE);
            if(bundle!=null&&!bundle.isBlank()){
                int sep=bundle.indexOf('\n');
                if(sep>0){
                    String storedId=bundle.substring(0,sep);
                    byte[] key=CryptoBox.ub64(bundle.substring(sep+1));
                    if(key.length==32){
                        String actual=CryptoBox.keyId(key);
                        if(!actual.equals(storedId)){
                            // The key bytes are authoritative; repair the corrupted
                            // id instead of bricking CryptoBox with a mismatch.
                            writeNodeKeyBundle(actual,key);
                            prefs.edit().putString("node_key_id",actual).commit();
                            storedId=actual;
                        }else if(!actual.equals(prefs.getString("node_key_id",""))){
                            prefs.edit().putString("node_key_id",actual).commit();
                        }
                        return new NodeKeyRecord(key,storedId);
                    }
                }
            }
            byte[] legacy=secrets.getBytes(SECRET_NODE_KEY);
            if(legacy!=null&&legacy.length==32){
                String actual=CryptoBox.keyId(legacy);
                writeNodeKeyBundle(actual,legacy);
                prefs.edit().putString("node_key_id",actual).commit();
                try{secrets.remove(SECRET_NODE_KEY);}catch(Exception ignored){}
                return new NodeKeyRecord(legacy,actual);
            }
        }catch(Exception e){
            return null;
        }
        return null;
    }
    /** Repair a stale keyId mirror or legacy mismatch from the actual stored key. */
    public synchronized void repairNodeKeyId(String keyId)throws Exception{
        byte[] key=nodeKey();
        if(key==null||key.length!=32)return;
        String actual=CryptoBox.keyId(key);
        if(keyId!=null&&!keyId.isBlank()&&!keyId.equals(actual))
            throw new IllegalArgumentException("Node key id mismatch");
        writeNodeKeyBundle(actual,key);
        if(!prefs.edit().putString("node_key_id",actual).commit())
            throw new IllegalStateException("Unable to persist repaired node key id");
    }

    public synchronized byte[] localQueueKey(){
        try{
            byte[] existing=secrets.getBytes(SECRET_LOCAL_QUEUE_KEY);
            if(existing!=null&&existing.length==32)return existing;
            byte[] key=new byte[32];new SecureRandom().nextBytes(key);secrets.putBytes(SECRET_LOCAL_QUEUE_KEY,key);return key;
        }catch(Exception e){throw new IllegalStateException("Unable to load local queue key",e);}
    }

    private void setBaseEnrollment(String server,String deviceId,String deviceName,String token,String nodeKeyId)throws Exception{
        // The next enrollment must not inherit the previous node's relay errors or receipts.
        secrets.putString(SECRET_DEVICE_TOKEN,token);
        long now=System.currentTimeMillis()/1000;
        String generation=UUID.randomUUID().toString();
        SharedPreferences.Editor edit=clearEnrollmentTelemetry(prefs.edit())
            .remove("remote_reset_notified")
            .putString("server",server.replaceAll("/+$",""))
            .putString("device_id",deviceId)
            .putString("device_name",deviceName)
            .putLong("token_issued_at",now)
            .putBoolean("token_rotation_pending",false)
            .remove("pending_token_expires_at")
            .remove("token_rotation_staged_at")
            .remove("token_rotation_last_result")
            .remove("token_rotation_last_result_at")
            .remove("last_history_sync")
            .remove("history_cursor_date").remove("history_cursor_id")
            .remove("history_initialized_v2")
            .remove("history_backfill_date").remove("history_backfill_id")
            .remove("next_sync_allowed_at")
            .remove("reconcile_cursor_date").remove("reconcile_cursor_id")
            .putString("enrollment_generation",generation)
            .remove("node_key_id");
        if(nodeKeyId!=null)edit.putString("node_key_id",nodeKeyId);
        if(!edit.commit())
            throw new IllegalStateException("Unable to persist enrollment state");
        try{secrets.remove(SECRET_PENDING_DEVICE_TOKEN);}catch(Exception ignored){}
        localQueueKey();
    }

    public void setLegacyEnrollment(String server,String deviceId,String deviceName,String token,byte[] vaultKey)throws Exception{
        if(vaultKey==null||vaultKey.length!=32)throw new IllegalArgumentException("Vault key must be 32 bytes");
        secrets.putBytes(SECRET_VAULT_KEY,Arrays.copyOf(vaultKey,vaultKey.length));
        secrets.remove(SECRET_NODE_KEY_BUNDLE);
        secrets.remove(SECRET_NODE_KEY);
        setBaseEnrollment(server,deviceId,deviceName,token,null);
    }

    public void setNodeEnrollment(String server,String deviceId,String deviceName,String token,String keyId,byte[] nodeKey)throws Exception{
        if(nodeKey==null||nodeKey.length!=32||keyId==null||keyId.isBlank())throw new IllegalArgumentException("Node key is invalid");
        // Key bytes are authoritative; repair a stale keyId instead of storing
        // an inconsistent pair that CryptoBox would reject later.
        String actual=CryptoBox.keyId(nodeKey);
        writeNodeKeyBundle(actual,nodeKey);
        setBaseEnrollment(server,deviceId,deviceName,token,actual);
        try{secrets.remove(SECRET_VAULT_KEY);}catch(Exception ignored){}
        try{secrets.remove(SECRET_NODE_KEY);}catch(Exception ignored){}
    }

    public void rotateNodeKey(String keyId,byte[] nodeKey)throws Exception{
        if(nodeKey==null||nodeKey.length!=32||keyId==null||keyId.isBlank())throw new IllegalArgumentException("Node key is invalid");
        String actual=CryptoBox.keyId(nodeKey);
        // Durable single record first; the preference mirror can be repaired on
        // any later read from the authoritative key bytes.
        writeNodeKeyBundle(actual,nodeKey);
        prefs.edit().putString("node_key_id",actual).commit();
        try{secrets.remove(SECRET_VAULT_KEY);}catch(Exception ignored){}
        try{secrets.remove(SECRET_NODE_KEY);}catch(Exception ignored){}
    }

    /**
     * Telemetry is scoped to a device enrollment, not the SIM hardware.
     * Keep local SMS Provider observations and energy preferences intact.
     * Also clear on a new enrollment to migrate devices reset by older APKs.
     */
    private static SharedPreferences.Editor clearEnrollmentTelemetry(SharedPreferences.Editor editor){
        for(String key:EnrollmentTelemetryKeys.forReset())editor.remove(key);
        return editor;
    }

    public void clearEnrollment(){
        // Clear secrets BEFORE declaring this node unpaired in preferences. Failed
        // Keystore writes must never leave the UI showing a successful reset.
        for(String name:new String[]{SECRET_DEVICE_TOKEN,SECRET_PENDING_DEVICE_TOKEN,SECRET_VAULT_KEY,
                SECRET_NODE_KEY,SECRET_NODE_KEY_BUNDLE,SECRET_LOCAL_QUEUE_KEY,"pending_pair_token","pending_pair_proof"})
            secrets.remove(name);
        if(!clearEnrollmentTelemetry(prefs.edit()).remove("server").remove("device_id").remove("device_name")
                .remove("enrollment_generation")
                .remove("last_history_sync").remove("history_cursor_date").remove("history_cursor_id")
                .remove("history_initialized_v2").remove("history_backfill_date").remove("history_backfill_id")
                .remove("reconcile_cursor_date").remove("reconcile_cursor_id")
                .remove("queue_failures").remove("last_queue_failure_at").remove("sms_provider_error")
                .remove("pending_pair_id").remove("node_key_id").remove("token_issued_at")
                .remove("token_rotation_pending").remove("pending_token_expires_at")
                .remove("token_rotation_staged_at").remove("token_rotation_last_result").remove("token_rotation_last_result_at")
                .remove("reset_pending").remove("reset_recovery_required").remove("remote_reset_pending")
                .remove("next_sync_allowed_at").remove("sync_backoff_failures")
                .putBoolean("always_on",false).commit())
            throw new IllegalStateException("Unable to durably finish local enrollment reset");

    }
}
