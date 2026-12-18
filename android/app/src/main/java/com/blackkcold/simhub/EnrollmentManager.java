package com.blackkcold.simhub;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import org.json.JSONObject;
import java.net.URI;
import java.util.Arrays;

public final class EnrollmentManager {
    public static final String ACTION_ENROLLMENT_CHANGED="com.blackkcold.simhub.ENROLLMENT_CHANGED";
    private interface ResetStep {
        String name();
        void run(Context c,String resetId)throws Exception;
    }
    private static final ResetStep[] RESET_STEPS={
        new ResetStep(){
            public String name(){return "stop_relay";}
            public void run(Context c,String id){RelayForegroundService.stop(c);}
        },
        new ResetStep(){
            public String name(){return "clear_pool";}
            public void run(Context c,String id){SharedPoolClient.clearLocalForReset(c);}
        },
        new ResetStep(){
            public String name(){return "clear_location";}
            public void run(Context c,String id){NodeLocationManager.clearForEnrollment(c);}
        },
        new ResetStep(){
            public String name(){return "clear_sim_tags";}
            public void run(Context c,String id){SimTagStore.clearAll(c);}
        },
        new ResetStep(){
            public String name(){return "record_tombstones";}
            public void run(Context c,String id)throws Exception{
                JSONObject summary=LocalStore.get(c).recordResetTombstones(id,200);
                EnrollmentResetJournal.recordTombstones(c,id,summary);
            }
        },
        new ResetStep(){
            public String name(){return "clear_local_store";}
            public void run(Context c,String id){LocalStore.get(c).resetForReenrollment();}
        },
        new ResetStep(){
            public String name(){return "clear_credentials";}
            public void run(Context c,String id){new AgentConfig(c).clearEnrollment();}
        }
    };
    static int resetStepCount(){return RESET_STEPS.length;}
    static String resetStepName(int index){return index>=0&&index<RESET_STEPS.length?RESET_STEPS[index].name():"";}
    static void notifyStateChanged(Context c){
        c.sendBroadcast(new Intent(ACTION_ENROLLMENT_CHANGED).setPackage(c.getPackageName()));
    }
    public static void enroll(Context c,String link)throws Exception{
        if(EnrollmentResetJournal.isActive(c)&&!resumePendingReset(c))
            throw new IllegalStateException("Enrollment reset is still pending");
        AgentConfig existing=new AgentConfig(c);if(existing.isEnrolled()||existing.resetPending())throw new IllegalStateException("This node is already enrolled. Reset enrollment before pairing it to another vault or relay.");
        AppLogger.i(c,"Enrollment","Validating enrollment package");
        Uri u=Uri.parse(link);if(!"simhub".equalsIgnoreCase(u.getScheme())||!"enroll".equalsIgnoreCase(u.getHost()))throw new IllegalArgumentException("Invalid enrollment link");
        String server=u.getQueryParameter("server"),token=u.getQueryParameter("token"),name=u.getQueryParameter("name"),versionText=u.getQueryParameter("v");if(server==null||token==null)throw new IllegalArgumentException("Enrollment link missing fields");
        URI su=URI.create(server);if(!"https".equalsIgnoreCase(su.getScheme())||su.getHost()==null)throw new SecurityException("Relay must use HTTPS");if(name==null||name.isBlank())name="Android SIM Node";
        int version=0;try{version=Integer.parseInt(versionText==null?"0":versionText);}catch(Exception ignored){}
        byte[] key=null,bootstrap=null;if(version>=4){String bootstrapText=u.getQueryParameter("bootstrap");if(bootstrapText==null)throw new SecurityException("Enrollment bootstrap secret missing");bootstrap=CryptoBox.ub64(bootstrapText);if(bootstrap.length!=32){Arrays.fill(bootstrap,(byte)0);throw new SecurityException("Enrollment bootstrap secret length invalid");}}
        String bootstrapProof=version>=4?CryptoBox.bootstrapProof(bootstrap):null;JSONObject r=ApiClient.enroll(c,server.replaceAll("/+$",""),token,name,bootstrapProof);
        try{
            if(version>=4){String kid=r.optString("keyId","");JSONObject envelope=r.optJSONObject("bootstrapEnvelope");if(kid.isBlank()||envelope==null)throw new SecurityException("Relay bootstrap envelope missing");key=CryptoBox.decryptBootstrapNodeKey(envelope,bootstrap,kid);existing.setNodeEnrollment(server.replaceAll("/+$",""),r.getString("deviceId"),name,r.getString("deviceToken"),kid,key);}
            else{String keyText=u.getQueryParameter("key"),keyId=u.getQueryParameter("keyId");if(keyText==null)throw new SecurityException("Legacy enrollment key missing");key=CryptoBox.ub64(keyText);if(key.length!=32)throw new SecurityException("Enrollment key length invalid");if(version>=3&&keyId!=null&&!keyId.isBlank()){String computed=CryptoBox.keyId(key);if(!computed.equals(keyId))throw new SecurityException("Node key id mismatch");existing.setNodeEnrollment(server.replaceAll("/+$",""),r.getString("deviceId"),name,r.getString("deviceToken"),keyId,key);}else existing.setLegacyEnrollment(server.replaceAll("/+$",""),r.getString("deviceId"),name,r.getString("deviceToken"),key);}
        }finally{if(key!=null)Arrays.fill(key,(byte)0);if(bootstrap!=null)Arrays.fill(bootstrap,(byte)0);}
        enrollmentActivated(c);
        AppLogger.i(c,"Enrollment","Node enrollment stored successfully version="+version);
    }
    /** Reset session cadence, not the user's power preference or system SMS data. */
    static void enrollmentActivated(Context c){
        NodeLocationManager.clearForEnrollment(c);
        EnergyPolicy.resetSchedule(c);
        DeviceMetadataSync.requestFull(c);
        SyncJobService.schedule(c);
        SyncJobService.scheduleNow(c);
    }
    public static void requestReset(Context c){
        AgentConfig cfg=new AgentConfig(c);
        if(!cfg.isEnrolled()&&!cfg.resetPending()){reset(c);return;}
        cfg.markResetPending();
        RelayForegroundService.stop(c);
        SyncJobService.scheduleNow(c);
        AppLogger.i(c,"Enrollment","Reset requested; awaiting relay confirmation");
    }
    /** Explicit user-confirmed escape hatch when Relay cannot be reached or credentials are lost. */
    public static void forceLocalReset(Context c){
        AgentConfig cfg=new AgentConfig(c);
        if(!cfg.resetPending() && !cfg.resetRecoveryRequired() && !EnrollmentResetJournal.isActive(c))
            throw new IllegalStateException("Force local reset is only available for a pending reset");
        reset(c);
        AppLogger.w(c,"Enrollment","User confirmed local-only reset; server may retain old node");
    }
    public static void retryReset(Context c){
        AgentConfig cfg=new AgentConfig(c);
        if(EnrollmentResetJournal.isActive(c)){
            SyncJobService.scheduleNow(c);
            return;
        }
        if(!cfg.resetPending())return;
        cfg.retryPendingReset();
        SyncJobService.scheduleNow(c);
    }
    public static void reset(Context c){
        String id=EnrollmentResetJournal.beginIfNeeded(c,"local_reset");
        boolean done=runResetStepsUpTo(c,id,RESET_STEPS.length,true);
        if(done){
            AppLogger.i(c,"Enrollment","Node enrollment and pool secrets cleared");
            notifyStateChanged(c);
        }
    }
    /** Resume an interrupted reset from the first incomplete idempotent step. */
    public static boolean resumePendingReset(Context c){
        if(!EnrollmentResetJournal.isActive(c))return true;
        String id=EnrollmentResetJournal.operationId(c);
        try{
            if(id==null||id.isBlank())id=EnrollmentResetJournal.beginIfNeeded(c,"resume");
            boolean done=runResetStepsUpTo(c,id,RESET_STEPS.length,false);
            if(done){
                AppLogger.i(c,"Enrollment","Resumed enrollment reset completed");
                notifyStateChanged(c);
                return true;
            }
        }catch(Exception error){
            AppLogger.e(c,"Enrollment","Enrollment reset resume deferred",error);
        }
        SyncJobService.scheduleAfter(c,15000L);
        return false;
    }
    /**
     * Each completed step is durably recorded before the next begins. A failed
     * or crashed step remains unmarked and is retried on resume.
     */
    static boolean runResetStepsUpTo(Context c,String id,int maxSteps,boolean throwOnFailure){
        return runResetStepsUpTo(c,id,maxSteps,throwOnFailure,true);
    }
    static boolean runResetStepsUpTo(Context c,String id,int maxSteps,boolean throwOnFailure,boolean completeWhenDone){
        int mask=EnrollmentResetJournal.completedSteps(c);
        int limit=Math.max(0,Math.min(RESET_STEPS.length,maxSteps));
        for(int i=0;i<limit;i++){
            if((mask&(1<<i))!=0)continue;
            try{
                RESET_STEPS[i].run(c,id);
                EnrollmentResetJournal.markStepCompleted(c,id,i);
                mask|=1<<i;
            }catch(Exception error){
                try{EnrollmentResetJournal.markStepFailed(c,id,i,error.getClass().getSimpleName());}catch(Exception ignored){}
                AppLogger.e(c,"Enrollment","Enrollment reset step failed step="+RESET_STEPS[i].name(),error);
                if(throwOnFailure)throw new IllegalStateException("Enrollment reset failed at "+RESET_STEPS[i].name(),error);
                return false;
            }
        }
        if(limit>=RESET_STEPS.length&&completeWhenDone){
            try{
                EnrollmentResetJournal.complete(c,id);
                return true;
            }catch(Exception error){
                AppLogger.e(c,"Enrollment","Unable to persist reset completion",error);
                if(throwOnFailure)throw new IllegalStateException("Unable to persist reset completion",error);
                return false;
            }
        }
        return false;
    }
    private EnrollmentManager(){}
}
