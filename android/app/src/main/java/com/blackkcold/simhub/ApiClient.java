package com.blackkcold.simhub;

import android.content.Context;
import android.os.Build;
import okhttp3.OkHttpClient;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ApiClient {
    private static final AtomicBoolean SYNC_BUSY=new AtomicBoolean(false);
    private static final Object TOKEN_LOCK=new Object();
    private static final long TOKEN_ROTATE_AFTER=60L*86400;
    private static volatile boolean BATCH_SUPPORTED=true;
    private static final int BATCH_SIZE=20;
    public static final class ApiFailure extends IOException {
        public final int status,retryAfter;public final String code;
        ApiFailure(int status,String code,String message,int retryAfter){super(message);this.status=status;this.code=code;this.retryAfter=retryAfter;}
    }
    private static final class EnrollmentEnded extends IOException {
        EnrollmentEnded(){super("Enrollment reset during credential recovery");}
    }
    interface TokenTransport {
        JSONObject request(String method,String path,JSONObject body,String token)throws Exception;
    }
    private final Context c;private final AgentConfig cfg;
    private final TokenTransport tokenTransport;
    public ApiClient(Context c){this(c,null);}
    ApiClient(Context c,TokenTransport transport){this.c=c.getApplicationContext();cfg=new AgentConfig(this.c);tokenTransport=transport;}
    public static JSONObject pairingRequest(String server,String method,String path,JSONObject body,String pairBearer)throws Exception{
        return pairingRequest(null,server,method,path,body,pairBearer);
    }
    /**
     * Node pairing carries the single-use pairing bearer, so it must use the same
     * tested client as every other node request when a trusted center exists.
     */
    public static JSONObject pairingRequest(Context context,String server,String method,String path,JSONObject body,String pairBearer)throws Exception{
        requireHttps(server);
        if(!path.startsWith("/api/v1/pairings/"))throw new SecurityException("Pairing path required");
        return rawFor(nodeClient(context,server),server+path,method,body,pairBearer==null?null:"Pair "+pairBearer,null,12000);
    }
    public static JSONObject enroll(String server,String token,String name)throws Exception{return enroll(null,server,token,name,null);}
    public static JSONObject enroll(String server,String token,String name,String bootstrapProof)throws Exception{return enroll(null,server,token,name,bootstrapProof);}
    public static JSONObject enroll(Context context,String server,String token,String name,String bootstrapProof)throws Exception{
        requireHttps(server);
        JSONObject b=new JSONObject().put("token",token).put("name",name).put("model",Build.MANUFACTURER+" "+Build.MODEL).put("osVersion",Build.VERSION.RELEASE).put("appVersion",BuildConfig.VERSION_NAME).put("nodeType","android").put("capabilities",new JSONArray().put("sms.receive").put("sms.send").put("sms.history").put("signal.basic").put("dual-sim"));
        if(bootstrapProof!=null&&!bootstrapProof.isBlank())b.put("bootstrapProof",bootstrapProof);
        return rawFor(nodeClient(context,server),server+"/api/v1/enroll","POST",b,null,null,12000);
    }
    /**
     * Pinned client when a trusted description covers this node origin. When a
     * description exists but names a different origin the request is refused before
     * the device token is written: an injected configuration is authoritative and
     * must match the enrolled origin exactly.
     */
    private static OkHttpClient nodeClient(Context context,String origin){
        if(context==null)return SecureHttp.base();
        CenterTrustStore store=CenterTrustStore.get(context);
        CenterTrust trust=store.effective();
        if(trust!=null&&!trust.covers(CenterTrust.ROLE_NODE,origin))
            throw new SecurityException(SecureHttp.AUTH_REQUIRED);
        return SecureHttp.endpoint(store,CenterTrust.ROLE_NODE,origin).client();
    }
    /** Coalesced, event-first sync. An idle timer never rescans SMS or regenerates SIM inventory. */
    public void syncCycle(){
        if(EnrollmentResetJournal.isActive(c)){
            if(!EnrollmentManager.resumePendingReset(c))return;
        }
        if(cfg.resetPending()){
            if(cfg.resetRecoveryRequired())return;
            if(!SYNC_BUSY.compareAndSet(false,true))return;
            try{performPendingReset();}
            finally{SYNC_BUSY.set(false);}
            return;
        }
        if(!cfg.isEnrolled())return;
        RemoteOta.reconcileInstalledVersion(c);
        // Nodes without a foreground relay require an independent, durable
        // command check. Android may defer this work in Doze.
        if(!RelayForegroundService.isRunning())SyncJobService.scheduleAfter(c,EnergyPolicy.commandFallbackIntervalMs(c));
        if(!SYNC_BUSY.compareAndSet(false,true)){
            // A concurrent command request must not cause SMS upload to be lost.
            SyncJobService.scheduleAfter(c,12000L);
            return;
        }
        long now=System.currentTimeMillis();
        long delay=cfg.nextSyncAllowedAt()-now;
        LocalStore store=LocalStore.get(c);
        int pendingBefore=store.pendingEventCount();
        boolean maintenance=EnergyPolicy.due(c,"maintenance",EnergyPolicy.maintenanceIntervalMs(),now);
        boolean reconciliation=EnergyPolicy.due(c,"reconciliation",EnergyPolicy.reconciliationIntervalMs(),now);
        // Generation is captured BEFORE reading Provider. Notifications received
        // during the query increment the counter and remain pending afterward.
        long providerGeneration=cfg.smsChangeGeneration();
        boolean providerDirty=providerGeneration>cfg.smsScannedGeneration();
        long followupAt=EnergyPolicy.providerFollowupAt(c);
        if(followupAt>now)SyncJobService.scheduleAfter(c,followupAt-now);
        boolean providerFollowup=followupAt>0&&followupAt<=now;
        boolean poolRetry=new SharedPoolClient(c).retryDue();
        boolean commandFallback=!RelayForegroundService.isRunning() &&
                EnergyPolicy.due(c,"command_fallback",EnergyPolicy.commandFallbackIntervalMs(c),now);
        boolean outstanding=NodeLocationManager.purgePending(c) || poolRetry || RemoteOta.needsStateUpload(c) || DeviceMetadataSync.fullDirty(c) || DeviceMetadataSync.needsLight(c) || pendingBefore>0 || store.pendingCommandAckCount()>0 ||
                store.pendingSmsCount()>0 || store.hasStaleClaims(120) ||
                !cfg.pendingPairId().isBlank() || cfg.tokenRotationPending();
        if(!maintenance&&!reconciliation&&!providerDirty&&!providerFollowup&&!outstanding&&!commandFallback){
            SYNC_BUSY.set(false);return;
        }
        try{
            // Local Provider staging is independent of Relay/network availability,
            // including an active HTTP retry backoff. Never block a received SMS
            // from entering the encrypted SQLite queue on remote API failure.
            int scanned=0,reconciled=0;
            try{
                // Stage the SMS locally BEFORE network I/O. A failed upload
                // must never prevent the Provider cursor from being inspected.
                if(store.pendingEventCount()<200){
                    if(providerDirty||providerFollowup||maintenance){
                        scanned=SmsHistorySync.sync(c,30);
                        if(scanned>=0 && (providerDirty||providerFollowup)){
                            // Late Provider writes may have dates at/before the
                            // incremental cursor. The latest-100 bounded rescan
                            // covers those rows without re-encrypting receipts.
                            int inspected=SmsHistorySync.syncRecent(c,100);
                            if(inspected<0)scanned=-1;
                        }
                        if(scanned>=0){
                            cfg.markSmsScanned(providerGeneration);
                            if(providerFollowup)EnergyPolicy.finishProviderFollowup(c);
                        }
                    }
                    if(reconciliation){
                        reconciled=SmsHistorySync.reconcileRecent(c,100);
                        if(reconciled>=0)EnergyPolicy.increment(c,"reconciliationRuns");
                        if(reconciled>=0&&reconciled<100)
                            EnergyPolicy.mark(c,"reconciliation",System.currentTimeMillis());
                    }
                }
            }catch(SecurityException error){
                cfg.recordSmsProviderError("SMS_PROVIDER_SECURITY_EXCEPTION");
                AppLogger.e(c,"ApiClient","Non-critical local SMS synchronization failed",error);
            }
            if(delay>0){
                SyncJobService.scheduleAfter(c,delay);
                return;
            }
            PairingManager.completePending(c);
            if(recoverPendingDeviceToken())return;
            if(maintenance&&checkServerReset())return;
            if(maintenance)rotateDeviceTokenIfNeeded();
            store.recoverStaleClaims(c);
            PendingSmsReconciler.reconcile(c);
            // Remote commands are NOT tied to SIM inventory/heartbeat cadence.
            // Foreground nodes poll via CommandTransport, others use durable
            // best-effort jobs; do not discard a queued command for 15 minutes.
            if(maintenance||commandFallback){
                flushCommandAcks();fetchCommands();flushCommandAcks();
                if(commandFallback)EnergyPolicy.mark(c,"command_fallback",System.currentTimeMillis());
            }else if(store.pendingCommandAckCount()>0)flushCommandAcks();
            if(NodeLocationManager.purgePending(c))try{
                NodeLocationManager.purgeIfNeeded(c,this);
            }catch(Exception locationError){
                // Location cleanup retries independently; it must not suppress SMS delivery.
                SyncJobService.scheduleAfter(c,60_000L);
            }
            flushEvents();
            if(maintenance||pendingBefore>0||poolRetry){
                try{new SharedPoolClient(c).sync();}
                catch(Exception poolError){
                    AppLogger.e(c,"SharedPool","Non-critical shared SMS sync failed",poolError);
                    new SharedPoolClient(c).scheduleRetry(poolError);
                }
            }
            // Full inventory only on maintenance or a real device/OTA change.
            // Capture revisions before I/O: an intervening event must remain pending.
            if(maintenance||RemoteOta.needsStateUpload(c)||DeviceMetadataSync.fullDirty(c)){
                long otaRevision=RemoteOta.currentRevision(c);
                long metadataRevision=DeviceMetadataSync.revision(c);
                putState();
                RemoteOta.markStateUploaded(c,otaRevision);
                DeviceMetadataSync.reported(c,metadataRevision,true);
            }else if(DeviceMetadataSync.needsLight(c)){
                long metadataRevision=DeviceMetadataSync.revision(c);
                heartbeat();
                DeviceMetadataSync.reported(c,metadataRevision,false);
            }
            if(maintenance){
                EnergyPolicy.mark(c,"maintenance",System.currentTimeMillis());
                EnergyPolicy.increment(c,"maintenanceRuns");
            }
            cfg.recordSyncSuccess();cfg.resetSyncBackoff();
            boolean unscannedProvider=providerDirty&&cfg.smsScannedGeneration()<providerGeneration;
            if(scanned>=30||reconciled>=100||store.pendingEventCount()>0||unscannedProvider)
                SyncJobService.scheduleAfter(c,reconciled>=100?30000:5000);
            if(pendingBefore>0)
                AppLogger.i(c,"ApiClient","Sync cycle pendingBefore="+pendingBefore+" pendingAfter="+store.pendingEventCount());
        }catch(Exception error){
            if(handleResetConflict(error))return;
            String reason=error instanceof ApiFailure f?"HTTP "+f.status+" "+f.code:error.getClass().getSimpleName();
            if(pendingBefore>0 || store.pendingEventCount()>0)cfg.recordUploadError(reason);
            cfg.recordSyncError(reason);AppLogger.e(c,"ApiClient","Sync cycle failed",error);
            int attempts=cfg.incrementSyncBackoff();
            long base=error instanceof ApiFailure f&&f.status==429?Math.max(10,f.retryAfter)*1000L:30000L;
            long exponential=Math.min(15L*60*1000,base*(1L<<Math.min(5,attempts-1)));
            long jitter=java.util.concurrent.ThreadLocalRandom.current().nextLong(1000L,Math.max(1001L,base/3));
            long wait=Math.min(15L*60*1000,exponential+jitter);
            if(error instanceof ApiFailure f && f.status>=400 && f.status<500 && f.status!=408 && f.status!=429)
                wait=Math.max(wait,5L*60*1000);
            cfg.setNextSyncAllowedAt(System.currentTimeMillis()+wait);
            SyncJobService.scheduleAfter(c,wait);
        }finally{SYNC_BUSY.set(false);}
    }
    /** Remote command transport never performs an SMS Provider scan or full-state upload. */
    public void pollCommands(boolean longPoll)throws Exception{
        if(!cfg.isEnrolled()||cfg.resetPending())return;
        if(longPoll){
            // Do not keep the global sync lease while the server is waiting.
            boolean received;
            try{received=waitForCommands();}
            catch(ApiFailure e){if(handleResetConflict(e))return;throw e;}
            if(received||LocalStore.get(c).pendingCommandAckCount()>0)
                RelayForegroundService.kick(c);
            return;
        }
        if(!SYNC_BUSY.compareAndSet(false,true)){
            // Never report a manual remote check as successful when no server
            // request actually occurred. Persist a scheduled retry and surface
            // the contention to diagnostics and the foreground transport.
            SyncJobService.scheduleAfter(c,3000);
            cfg.recordCommandFetchError("command_sync_busy");
            throw new IOException("Command check busy; retry scheduled");
        }
        boolean pending=false;
        try{
            if(LocalStore.get(c).pendingCommandAckCount()>0)flushCommandAcks();
            try{fetchCommands();}
            catch(ApiFailure e){if(handleResetConflict(e))return;throw e;}
            if(LocalStore.get(c).pendingCommandAckCount()>0)flushCommandAcks();
            pending=LocalStore.get(c).pendingEventCount()>0;
        }finally{SYNC_BUSY.set(false);}
        if(pending)RelayForegroundService.kick(c);
    }
    /** Reset notifications outrank normal HTTP backoff and polling intervals. */
    private boolean handleResetConflict(Exception error){
        if(error instanceof EnrollmentEnded)return true;
        if(!(error instanceof ApiFailure failure))return false;
        if(failure.status==409 && "device_reset_pending".equals(failure.code)){
            cfg.markRemoteResetPending();
            EnrollmentManager.notifyStateChanged(c);
            AppLogger.i(c,"Enrollment","Relay requested reset; bypassing ordinary sync backoff");
            performPendingReset();
            return true;
        }
        // Force-deletion can revoke a token while a normal request is in flight.
        // A 401 alone is NOT a reset receipt: only a token-bound lifecycle 410
        // (or a lifecycle resetRequired response) may clear local credentials.
        if(failure.status==401 && "unauthorized".equals(failure.code) && cfg.isEnrolled()){
            try{
                if(checkServerReset())return true;
            }catch(Exception verificationError){
                AppLogger.w(c,"Enrollment","401 lifecycle check inconclusive; keeping local credentials");
            }
        }
        return false;
    }
    private boolean checkServerReset()throws Exception{
        try{
            JSONObject status=request("GET","/api/v1/devices/"+cfg.deviceId()+"/lifecycle",null);
            if(status.optBoolean("resetRequired",false)){
                cfg.markRemoteResetPending();EnrollmentManager.notifyStateChanged(c);performPendingReset();return true;
            }
            return false;
        }catch(ApiFailure error){
            if(error.status==410){
                EnrollmentManager.reset(c);
                new AgentConfig(c).markRemoteResetNotified();NotificationHelper.postRemoteReset(c);
                AppLogger.i(c,"Enrollment","Previously deleted node reset locally");
                return true;
            }
            // Rolling upgrades: earlier relays do not expose lifecycle endpoint.
            if(error.status==404)return false;
            throw error;
        }
    }
    private void completeResetLocally(boolean notifyRemote){
        EnrollmentManager.reset(c);
        cfg.resetSyncBackoff();
        if(notifyRemote){new AgentConfig(c).markRemoteResetNotified();NotificationHelper.postRemoteReset(c);}
        AppLogger.i(c,"Enrollment","Device reset confirmed; local credentials cleared");
    }
    /**
     * A 401 on the reset route is NOT proof of deletion: revoked/rotated
     * credentials can produce the same response. Verify the original token
     * against the server's bounded deletion tombstone first.
     */
    private void verifyLifecycleStillExists()throws Exception{
        // A valid 200 means the node still exists, possibly reset-pending.
        // A 410 deletion receipt is handled separately by the caller.
        raw(cfg.server()+"/api/v1/devices/"+cfg.deviceId()+"/lifecycle",
            "GET",null,"Device "+cfg.deviceToken(),cfg.deviceId());
    }
    private void performPendingReset(){
        long delay=cfg.nextSyncAllowedAt()-System.currentTimeMillis();
        if(delay>0){SyncJobService.scheduleAfter(c,delay);return;}
        boolean notifyRemote=cfg.remoteResetPending();
        try{
            if(recoverPendingDeviceToken())return;
            requireHttps(cfg.server());
            raw(cfg.server()+"/api/v1/devices/"+cfg.deviceId()+"/reset","POST",new JSONObject(),
                "Device "+cfg.deviceToken(),cfg.deviceId());
            completeResetLocally(notifyRemote);
        }catch(ApiFailure failure){
            if(failure.status==410){
                completeResetLocally(notifyRemote);
                return;
            }
            if(failure.status==401||failure.status==403||failure.status==404){
                try{
                    verifyLifecycleStillExists();
                    // A 200 lifecycle with a failing reset is a real protocol
                    // conflict. Surface recovery rather than hiding it behind UI.
                    cfg.markResetRecoveryRequired();EnrollmentManager.notifyStateChanged(c);
                    cfg.recordSyncError("reset_recovery_required");
                    AppLogger.e(c,"Enrollment","Reset denied although lifecycle remains active",failure);
                }catch(ApiFailure stateFailure){
                    if(stateFailure.status==410){
                        completeResetLocally(notifyRemote);
                        return;
                    }
                    if(stateFailure.status==401||stateFailure.status==403||stateFailure.status==404){
                        cfg.markResetRecoveryRequired();EnrollmentManager.notifyStateChanged(c);
                        cfg.recordSyncError("reset_recovery_required");
                        AppLogger.e(c,"Enrollment","Cannot verify reset; user recovery required",stateFailure);
                    }else retryPendingReset(stateFailure);
                }catch(Exception networkFailure){
                    retryPendingReset(networkFailure);
                }
                return;
            }
            retryPendingReset(failure);
        }catch(Exception failure){
            retryPendingReset(failure);
        }
    }
    private void retryPendingReset(Exception reason){
        cfg.recordSyncError("reset_pending");
        int attempts=cfg.incrementSyncBackoff();
        long delay=Math.min(15L*60*1000,15000L*(1L<<Math.min(6,attempts-1)));
        cfg.setNextSyncAllowedAt(System.currentTimeMillis()+delay);
        SyncJobService.scheduleAfter(c,delay);
        AppLogger.e(c,"Enrollment","Device unpair awaiting relay confirmation",reason);
    }
    /** Resolve the durable candidate before any ordinary request uses an old token.
     * A local expiry is not proof of rejection: commit may already have succeeded. */
    boolean recoverPendingDeviceToken()throws Exception{
        synchronized(TOKEN_LOCK){
            if(!cfg.tokenRotationPending())return false;
            String pending=cfg.pendingDeviceToken();
            if(pending==null||pending.isBlank()){
                // A crash between candidate-secret erase and journal flag commit
                // leaves nothing to verify; clear the flag without touching the
                // currently active credential and retain metadata evidence.
                cfg.clearPendingDeviceTokenJournal("candidate_missing_cleared");
                AppLogger.w(c,"ApiClient","Pending device-token candidate missing; journal cleared");
                return false;
            }
            String base="/api/v1/devices/"+cfg.deviceId();
            try{
                JSONObject committed=requestWithToken("POST",base+"/token/commit",new JSONObject(),pending);
                cfg.commitDeviceToken(committed.optLong("tokenIssuedAt",System.currentTimeMillis()/1000));
                AppLogger.i(c,"ApiClient","Recovered pending device-token rotation");
                return false;
            }catch(ApiFailure rejected){
                if(rejected.status!=401&&rejected.status!=403&&rejected.status!=409)throw rejected;
                // Revocation is cleanup-only. A recognized candidate can finish
                // reset, but must never be promoted to ordinary business access.
                JSONObject candidate=null;
                try{
                    candidate=requestWithToken("GET",base+"/lifecycle",null,pending);
                }catch(ApiFailure candidateStatus){
                    if(candidateStatus.status==410){completeResetLocally(true);return true;}
                    if(candidateStatus.status!=401&&candidateStatus.status!=403)throw candidateStatus;
                }
                if(candidate!=null){
                    if(candidate.optBoolean("resetRequired")){
                        cfg.commitDeviceToken(candidate.optLong("tokenIssuedAt",System.currentTimeMillis()/1000));
                        cfg.markRemoteResetPending();EnrollmentManager.notifyStateChanged(c);
                        performPendingReset();return true;
                    }
                    cfg.recordTokenRotationResult("candidate_ambiguous_retained");
                    throw rejected; // Conflicting server response: retain the journal.
                }
                // Only a definitive candidate rejection AND recognized previous
                // credential allow discarding an uncommitted/expired candidate.
                JSONObject previous;
                try{previous=requestWithToken("GET",base+"/lifecycle",null,cfg.deviceToken());}
                catch(ApiFailure previousStatus){
                    if(previousStatus.status==410){completeResetLocally(true);return true;}
                    throw previousStatus;
                }
                cfg.discardPendingDeviceToken();
                if(previous.optBoolean("resetRequired")){
                    cfg.markRemoteResetPending();EnrollmentManager.notifyStateChanged(c);
                    performPendingReset();return true;
                }
                AppLogger.i(c,"ApiClient","Rejected token candidate cleared after lifecycle verification");
                return false;
            }
        }
    }
    private void rotateDeviceTokenIfNeeded()throws Exception{
        synchronized(TOKEN_LOCK){
            if(recoverPendingDeviceToken())throw new EnrollmentEnded();
            long ts=System.currentTimeMillis()/1000,issued=cfg.tokenIssuedAt();
            if(issued>0&&ts-issued<TOKEN_ROTATE_AFTER)return;
            JSONObject prepared=request("POST","/api/v1/devices/"+cfg.deviceId()+"/token/prepare",new JSONObject());
            cfg.stageDeviceToken(prepared.getString("deviceToken"),prepared.optLong("expiresAt",ts+3600));
            if(recoverPendingDeviceToken())throw new EnrollmentEnded();
        }
    }
    public void flushEvents()throws Exception{
        LocalStore store=LocalStore.get(c);int sent=0;
        // Read one owned snapshot instead of checking a count that another
        // writer may invalidate before the first page is read.
        List<JSONObject> pending=store.pendingEvents(BATCH_SIZE);
        if(pending.isEmpty())return;
        cfg.recordUploadAttempt();
        try{
        for(int page=0;page<5;page++){
            if(page>0)pending=store.pendingEvents(BATCH_SIZE);
            if(pending.isEmpty())break;
            if(BATCH_SUPPORTED){
                try{
                    JSONArray items=new JSONArray();for(JSONObject e:pending)items.put(e);
                    JSONObject response=request("POST","/api/v1/devices/"+cfg.deviceId()+"/events/batch",new JSONObject().put("events",items));
                    JSONArray results=response.optJSONArray("results");
                    if(results==null)throw new IOException("Batch response missing acknowledgements");
                    java.util.Set<String> expected=new java.util.HashSet<>();
                    for(JSONObject e:pending)expected.add(e.getString("eventId"));
                    java.util.Map<String,String> dispositions=new java.util.LinkedHashMap<>();
                    for(int i=0;i<results.length();i++){
                        JSONObject result=results.getJSONObject(i);String id=result.optString("eventId","");
                        if(!expected.remove(id))throw new IOException("Invalid batch acknowledgement");
                        dispositions.put(id,EventUploadReceipt.disposition(result));
                    }
                    if(!expected.isEmpty())throw new IOException("Incomplete batch acknowledgement");
                    for(java.util.Map.Entry<String,String> receipt:dispositions.entrySet()){
                        store.markEventAccepted(receipt.getKey(),receipt.getValue());
                        if(EventUploadReceipt.published(receipt.getValue()))sent++;
                    }
                    continue;
                }catch(ApiFailure e){
                    if(e.status!=404)throw e;
                    BATCH_SUPPORTED=false;AppLogger.w(c,"ApiClient","Legacy Relay detected; using single event API");
                }
            }
            for(JSONObject e:pending){
                JSONObject response=request("POST","/api/v1/devices/"+cfg.deviceId()+"/events",e);
                String id=e.getString("eventId");
                if(!id.equals(response.optString("eventId")))throw new IOException("Event acknowledgement identity mismatch");
                String disposition=EventUploadReceipt.disposition(response);
                store.markEventAccepted(id,disposition);
                if(EventUploadReceipt.published(disposition))sent++;
            }
        }
        cfg.clearUploadError();
        }catch(Exception uploadError){
            String reason=uploadError instanceof ApiFailure f?"HTTP_"+f.status+"_"+f.code:uploadError.getClass().getSimpleName();
            cfg.recordUploadError(reason);
            AppLogger.e(c,"EventUpload","Encrypted event upload failed; queued events retained",uploadError);
            throw uploadError;
        }finally{
            cfg.recordUploadSuccess(sent);
            if(sent>0){
                DeviceMetadataSync.requestLight(c);
                AppLogger.i(c,"EventUpload","Relay acknowledged encrypted events="+sent+" remaining="+store.pendingEventCount());
            }
        }
    }
    public boolean waitForCommands()throws Exception{
        if(!cfg.isEnrolled()||cfg.resetPending())return false;
        if(recoverPendingDeviceToken())return false;
        requireHttps(cfg.server());
        JSONObject r=raw(cfg.server()+"/api/v1/devices/"+cfg.deviceId()+"/commands/pending?limit=50&wait=15",
            "GET",null,"Device "+cfg.deviceToken(),cfg.deviceId(),22000);
        JSONArray commands=r.optJSONArray("commands");
        cfg.recordCommandFetch(commands==null?0:commands.length());
        if(commands!=null&&commands.length()>0)
            new CommandProcessor(c,this).process(commands);
        return commands!=null&&commands.length()>0;
    }
    public void storePeerResponse(String commandId,JSONObject frame)throws Exception{
        if(!commandId.matches("[A-Za-z0-9_-]{16,80}"))throw new SecurityException("invalid_peer_carrier_id");
        request("POST","/api/v1/devices/"+cfg.deviceId()+"/commands/"+commandId+"/peer-response",new JSONObject().put("frame",frame));
    }
    public void flushCommandAcks()throws Exception{int sent=0;for(JSONObject a:LocalStore.get(c).pendingCommandAcks(100)){String id=a.getString("commandId"),state=a.getString("state");if(!NodeCommandIdPolicy.mayQueueRelayAck(id)){LocalStore.get(c).markCommandAckSent(id,state);continue;}request("POST","/api/v1/devices/"+cfg.deviceId()+"/commands/"+id+"/ack",new JSONObject().put("state",state).put("result",a.optJSONObject("result")==null?new JSONObject():a.optJSONObject("result")));LocalStore.get(c).markCommandAckSent(id,state);RemoteOta.onCommandAckUploaded(c,id,state);sent++;}if(sent>0)AppLogger.i(c,"ApiClient","Uploaded command acknowledgements count="+sent);}
    // -- center-assisted signaling (opaque frames only) ----------------------
    /**
     * Node surface of the signaling routes. The device token never leaves the node;
     * the frames are opaque here, never parsed and never entering PeerRpc.
     */
    public JSONObject signalingChallenge()throws Exception{return request("POST","/api/v1/devices/"+cfg.deviceId()+"/peer-signaling/challenge",new JSONObject());}
    public JSONObject signalingBinding(JSONObject body)throws Exception{return request("POST","/api/v1/devices/"+cfg.deviceId()+"/peer-signaling/binding",body);}
    public JSONObject signalingBindings()throws Exception{return request("GET","/api/v1/devices/"+cfg.deviceId()+"/peer-signaling/bindings",null);}
    public JSONObject signalingSessions()throws Exception{return request("GET","/api/v1/devices/"+cfg.deviceId()+"/peer-signaling/sessions",null);}
    public JSONObject signalingJoin(String sessionId,JSONObject body)throws Exception{return request("POST",signalingPath(sessionId,"join"),body);}
    public JSONObject signalingSend(String sessionId,JSONObject frame)throws Exception{return request("POST",signalingPath(sessionId,"signal"),new JSONObject().put("frame",frame));}
    public void signalingAck(String sessionId,long seq)throws Exception{request("POST",signalingPath(sessionId,"ack"),new JSONObject().put("seq",seq));}
    public JSONObject signalingPoll(String sessionId,long after)throws Exception{return request("GET",signalingPath(sessionId,"poll")+"?after="+Math.max(0,after),null);}
    public void signalingClose(String sessionId)throws Exception{request("POST",signalingPath(sessionId,"close"),new JSONObject());}
    private String signalingPath(String sessionId,String action)throws Exception{
        if(sessionId==null||!sessionId.matches("[A-Za-z0-9_-]{16,80}"))throw new SecurityException("signal_identifier_invalid");
        return "/api/v1/devices/"+cfg.deviceId()+"/peer-signaling/sessions/"+sessionId+"/"+action;
    }
    public void fetchCommands()throws Exception{JSONObject r=request("GET","/api/v1/devices/"+cfg.deviceId()+"/commands/pending?limit=50",null);JSONArray arr=r.optJSONArray("commands");cfg.recordCommandFetch(arr==null?0:arr.length());if(arr!=null&&arr.length()>0)AppLogger.i(c,"ApiClient","Fetched remote commands count="+arr.length());new CommandProcessor(c,this).process(arr);}
    public void putState()throws Exception{putState(null);}
    /** The returned sample is acknowledged only after Relay durably accepts the state. */
    public JSONObject putState(String requestId)throws Exception{
        JSONObject sample=StateCollector.collect(c);
        if(requestId!=null&&!requestId.isBlank())sample.put("manualRequestId",requestId);
        request("POST","/api/v1/devices/"+cfg.deviceId()+"/state",sample);
        return sample;
    }
    public void heartbeat()throws Exception{request("POST","/api/v1/devices/"+cfg.deviceId()+"/heartbeat",new JSONObject().put("appVersion",BuildConfig.VERSION_NAME).put("appVersionCode",RemoteOta.installedVersionCode(c)).put("osVersion",Build.VERSION.RELEASE).put("telemetry",DeviceTelemetry.capture(c)));}
    public void activateLocation(String epoch)throws Exception {
        if(epoch==null||!epoch.matches("[0-9a-fA-F-]{36}"))throw new SecurityException("invalid_location_epoch");
        request("POST","/api/v1/devices/"+cfg.deviceId()+"/location/activate",
            new JSONObject().put("epoch",epoch));
    }
    public void purgeLocation()throws Exception{
        request("POST","/api/v1/devices/"+cfg.deviceId()+"/location/purge",new JSONObject());
    }
    public JSONObject ota()throws Exception{return request("GET","/api/v1/ota",null);}
    JSONObject request(String method,String path,JSONObject body)throws Exception{if(!cfg.isEnrolled())throw new IllegalStateException("Not enrolled");if(recoverPendingDeviceToken())throw new EnrollmentEnded();requireHttps(cfg.server());try{return raw(cfg.server()+path,method,body,"Device "+cfg.deviceToken(),cfg.deviceId());}catch(Exception e){logRequestFailure(method,e);throw e;}}
    private JSONObject requestWithToken(String method,String path,JSONObject body,String token)throws Exception{
        if(cfg.server().isBlank()||cfg.deviceId().isBlank()||token==null||token.isBlank())throw new IllegalStateException("Device credentials unavailable");
        requireHttps(cfg.server());
        if(tokenTransport!=null)return tokenTransport.request(method,path,body,token);
        return raw(cfg.server()+path,method,body,"Device "+token,cfg.deviceId());
    }
    /** Log fixed transport/status codes only; never include origins, paths or raw causes. */
    private void logRequestFailure(String method,Exception error){
        String code=error instanceof ApiFailure failure?"http_"+failure.status:"transport_failure";
        AppLogger.e(c,"ApiClient",method+" request failed code="+code,null);
    }
    private JSONObject raw(String url,String method,JSONObject body,String auth,String deviceId)throws Exception{
        return raw(url,method,body,auth,deviceId,12000);
    }
    private JSONObject raw(String url,String method,JSONObject body,String auth,String deviceId,int readTimeout)throws Exception{
        String origin=SecureHttp.splitTarget(url)[0];
        return rawFor(nodeClient(c,origin),url,method,body,auth,deviceId,readTimeout);
    }
    private static JSONObject rawFor(OkHttpClient client,String url,String method,JSONObject body,String auth,String deviceId,int readTimeout)throws Exception{
        String[] target=SecureHttp.splitTarget(url);
        String href=SecureHttp.targetUrl(target[0],target[1]);
        Map<String,String> headers=new LinkedHashMap<>();
        headers.put("Accept","application/json");
        if(auth!=null)headers.put("Authorization",auth);
        if(deviceId!=null)headers.put("X-SimHub-Device-Id",deviceId);
        String json=null;
        if(body!=null){headers.put("Content-Type","application/json");json=body.toString();}
        SecureHttp.Result result=SecureHttp.exchange(client,method,href,json,headers,8,readTimeout);
        String text=result.body;
        JSONObject out=text==null||text.isBlank()?new JSONObject():new JSONObject(text);
        if(result.status<200||result.status>=300){
            int retry=60;
            try{retry=Integer.parseInt(result.retryAfter);}catch(Exception ignored){}
            throw new ApiFailure(result.status,out.optString("error","http_error"),out.optString("message","HTTP "+result.status),Math.max(1,Math.min(600,retry)));
        }
        return out;
    }
    private static void requireHttps(String server)throws Exception{
        String canonical=CenterTrust.normalizeOrigin(server);
        if(canonical==null||!canonical.equals(server))throw new SecurityException("SIM Hub server must use HTTPS");
    }
}
