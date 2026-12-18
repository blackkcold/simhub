package com.blackkcold.simhub;

import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.ConnectivityManager;
import android.net.NetworkCapabilities;
import android.os.BatteryManager;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.PackageInfo;
import android.os.Build;
import org.json.JSONObject;

/** Durable, opt-in device-side remote OTA. This controls only updates of our own signed package. */
public final class RemoteOta {
    private static final String PREF="simhub_remote_ota_v1";
    private static final String COMMAND="command";
    private static final String ACK_PENDING="ackPending";
    private static final String ACK_COMMAND="ackCommandId";
    private static final String ACK_STATE="ackTerminalState";
    private static final String ACK_RESULT="ackResult";
    private static final String ACK_PHASE="ackPhase";
    private static final String ACK_UPDATED="ackUpdatedAt";
    private static final String PROCESS=java.util.UUID.randomUUID().toString();
    private RemoteOta(){}
    private static SharedPreferences prefs(Context c){return c.getApplicationContext().getSharedPreferences(PREF,Context.MODE_PRIVATE);}
    public static boolean supported(Context c){
        return RemoteOtaPolicy.supported(Build.VERSION.SDK_INT,DeveloperSettings.isForceRemoteOtaEnabled(c));
    }
    public static boolean wifiOnly(Context c){return prefs(c).getBoolean("wifiOnly",true);}
    private static synchronized void dirty(Context c){
        SharedPreferences p=prefs(c);
        p.edit().putLong("revision",p.getLong("revision",0)+1).putBoolean("stateDirty",true).commit();
        SyncJobService.scheduleNow(c);
        try{EnrollmentManager.notifyStateChanged(c);}
        catch(RuntimeException e){AppLogger.e(c,"RemoteOTA","Local UI notification deferred",e);}
    }
    public static void setWifiOnly(Context c,boolean value){prefs(c).edit().putBoolean("wifiOnly",value).commit();dirty(c);}
    public static void capabilityChanged(Context c){dirty(c);}
    public static boolean needsStateUpload(Context c){return prefs(c).getBoolean("stateDirty",false);}
    public static long currentRevision(Context c){return prefs(c).getLong("revision",0);}
    public static String currentStage(Context c){return prefs(c).getString("stage","idle");}
    public static synchronized void markStateUploaded(Context c,long sentRevision){
        SharedPreferences p=prefs(c);
        if(sentRevision==p.getLong("revision",0))
            p.edit().putBoolean("stateDirty",false).commit();
    }
    public static int installedVersionCode(Context c){
        try{
            PackageInfo info=c.getPackageManager().getPackageInfo(c.getPackageName(),0);
            return (int)info.getLongVersionCode();
        }catch(PackageManager.NameNotFoundException e){
            AppLogger.e(c,"RemoteOTA","Cannot resolve installed package version",e);
            return 0;
        }
    }
    private static String prerequisites(Context c){
        if(wifiOnly(c)){
            ConnectivityManager cm=c.getSystemService(ConnectivityManager.class);
            NetworkCapabilities caps=cm==null?null:cm.getNetworkCapabilities(cm.getActiveNetwork());
            if(caps==null||!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
                return "wifi_required";
        }
        Intent bat=c.registerReceiver(null,new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        if(bat!=null){
            int level=bat.getIntExtra(BatteryManager.EXTRA_LEVEL,-1);
            int scale=bat.getIntExtra(BatteryManager.EXTRA_SCALE,100);
            int state=bat.getIntExtra(BatteryManager.EXTRA_STATUS,-1);
            if(level>=0 && level*100/Math.max(1,scale)<25 &&
                state!=BatteryManager.BATTERY_STATUS_CHARGING &&
                state!=BatteryManager.BATTERY_STATUS_FULL)return "battery_below_25_percent";
        }
        return "";
    }
    public static boolean active(Context c){
        SharedPreferences p=prefs(c);
        String state=p.getString("stage","idle");
        return !p.getString(COMMAND,"").isBlank() &&
            !("succeeded".equals(state)||"failed".equals(state));
    }
    public static boolean allowed(Context c){return !BuildConfig.P2P_PREVIEW&&!BuildConfig.STORE_CHANNEL&&supported(c)&&prefs(c).getBoolean("consent",false);}
    public static void setAllowed(Context c,boolean enabled){
        if(enabled&&!supported(c))throw new SecurityException("Remote OTA requires Android 16+ or developer override");
        prefs(c).edit().putBoolean("consent",enabled).commit();dirty(c);
        if(!enabled)cancel(c);
    }
    public static JSONObject state(Context c){
        SharedPreferences p=prefs(c);
        JSONObject j=new JSONObject();
        try{
            j.put("remoteOtaSupported",supported(c))
             .put("remoteOtaNativeSupported",Build.VERSION.SDK_INT>=36)
             .put("remoteOtaDeveloperOverride",DeveloperSettings.isForceRemoteOtaEnabled(c))
             .put("remoteOtaAuthorized",allowed(c))
             .put("remoteOtaInstallPermission",AppUpdater.pmCanInstall(c))
             .put("remoteOtaWifiOnly",wifiOnly(c))
             .put("remoteOtaStage",p.getString("stage","idle"))
             .put("remoteOtaTarget",p.getString("target",""))
             .put("remoteOtaError",p.getString("error",""))
             .put("remoteOtaUpdatedAt",p.getLong("updatedAt",0))
             .put("remoteOtaTargetCode",p.getInt("targetCode",0));
        }catch(Exception ignored){}
        return j;
    }
    public static synchronized JSONObject request(Context c,String commandId,String target)throws Exception{
        reconcileInstalledVersion(c);
        if(!allowed(c))throw new SecurityException("remote_ota_not_authorized");
        if(!AppUpdater.pmCanInstall(c))throw new SecurityException("install_sources_permission_required");
        String blocked=prerequisites(c);
        if(!blocked.isBlank())throw new SecurityException(blocked);
        if(!RemoteOtaPolicy.validTarget(BuildConfig.RELEASE_CHANNEL,target))
            throw new SecurityException("invalid_target_version");
        SharedPreferences p=prefs(c);
        String active=p.getString(COMMAND,""),status=p.getString("stage","idle");
        if(active.equals(commandId))return new JSONObject().put("submitted",!RemoteOtaPolicy.terminal(status)).put("stage",status);
        if(!active.isEmpty()&&!active.equals(commandId)&&
           !("failed".equals(status)||"succeeded".equals(status)))
            throw new IllegalStateException("ota_already_in_progress");
        String operation=java.util.UUID.randomUUID().toString();
        if(!p.edit().putString(COMMAND,commandId).putString("target",target)
         .putString("process",PROCESS).putString("operation",operation)
         .putInt("targetCode",0).putInt("sessionId",-1).putBoolean("cancelRequested",false).putString("stage","checking")
         .putString("error","").putLong("updatedAt",System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("ota_journal_unavailable");
        dirty(c);
        AppUpdater.check(c,true,(metadata,error)->{
            // Ignore a late release lookup from an earlier/replaced OTA command.
            synchronized(RemoteOta.class){
                if(!ownsOperation(c,operation)||!"checking".equals(currentStage(c)))return;
                if(error!=null||metadata==null||!metadata.optBoolean("available")){
                    fail(c,operation,error!=null?"release_unavailable":"no_new_version");return;
                }
                if(!"latest".equals(target)&&!target.equals(metadata.optString("versionName"))){
                    fail(c,operation,"target_not_latest_channel");return;
                }
                if(!prefs(c).edit().putInt("targetCode",metadata.optInt("versionCode"))
                    .putString("target",metadata.optString("versionName")).commit()){
                    fail(c,operation,"ota_journal_unavailable");return;
                }
                dirty(c);
            }
            AppUpdater.downloadRemote(c,metadata,operation);
        });
        return new JSONObject().put("submitted",true);
    }
    public static boolean cancelRequested(Context c){return prefs(c).getBoolean("cancelRequested",false);}
    static synchronized boolean ownsOperation(Context c,String operation){
        SharedPreferences p=prefs(c);
        return operation!=null&&operation.equals(p.getString("operation",""))
            &&PROCESS.equals(p.getString("process",""))&&active(c)&&!cancelRequested(c);
    }
    public static boolean cancelRequested(Context c,String operation){return !ownsOperation(c,operation);}
    public static synchronized boolean cancel(Context c){
        String status=prefs(c).getString("stage","idle");
        if(!active(c)||!RemoteOtaPolicy.requiresWorker(status))return false;
        prefs(c).edit().putBoolean("cancelRequested",true).commit();
        // Cancellation is durable and terminal even if the process/worker died.
        // An old worker's operation id cannot mutate a replacement request.
        finish(c,"failed","update_cancelled");
        return true;
    }
    public static synchronized void stage(Context c,String stage){
        prefs(c).edit().putString("stage",stage).putLong("updatedAt",System.currentTimeMillis()/1000).commit();
        dirty(c);
    }
    static synchronized void stage(Context c,String operation,String stage){
        if(!ownsOperation(c,operation))throw new IllegalStateException("ota_operation_inactive");
        stage(c,stage);
    }
    private static synchronized void finish(Context c,String status,String reason){
        SharedPreferences p=prefs(c);
        String id=p.getString(COMMAND,"");
        JSONObject result=new JSONObject();
        try{if(reason!=null&&!reason.isEmpty())result.put("reason",reason);}catch(Exception ignored){}
        long now=System.currentTimeMillis()/1000;
        // Persist the terminal stage AND its pending ACK evidence in the same
        // commit. Startup/sync recovery can then finish LocalStore idempotently
        // if the process dies before finishCommandAndQueueAck runs.
        SharedPreferences.Editor edit=p.edit().putString("stage",status).putString("error",reason==null?"":reason)
            .putLong("updatedAt",now);
        if(!id.isBlank()){
            edit.putBoolean(ACK_PENDING,true).putString(ACK_COMMAND,id).putString(ACK_STATE,status)
                .putString(ACK_RESULT,result.toString()).putString(ACK_PHASE,"pending").putLong(ACK_UPDATED,now);
        }
        if(!edit.commit())throw new IllegalStateException("ota_journal_unavailable");
        dirty(c);
        if(!id.isBlank()){
            try{recoverTerminalAck(c);}
            catch(Exception e){AppLogger.e(c,"RemoteOTA","Unable to persist OTA acknowledgement",e);}
        }
    }
    /** Idempotently finishes a terminal OTA command ACK after process death. */
    static synchronized boolean recoverTerminalAck(Context c){
        SharedPreferences p=prefs(c);
        if(!p.getBoolean(ACK_PENDING,false))return false;
        String id=p.getString(ACK_COMMAND,""),state=p.getString(ACK_STATE,"");
        long now=System.currentTimeMillis()/1000;
        if(id.isBlank()||state.isBlank()){
            p.edit().putBoolean(ACK_PENDING,false).putString(ACK_PHASE,"invalid").putLong(ACK_UPDATED,now).commit();
            return false;
        }
        try{
            LocalStore store=LocalStore.get(c);
            // Hold the store monitor across the check/read/write sequence so a
            // concurrent state or ACK transition cannot invalidate the decision.
            synchronized(store){
                if(store.isCommandAckConfirmed(id,state)){
                    if(id.equals(p.getString(ACK_COMMAND,""))&&state.equals(p.getString(ACK_STATE,"")))
                        p.edit().putBoolean(ACK_PENDING,false).putString(ACK_PHASE,"confirmed").putLong(ACK_UPDATED,now).commit();
                    return false;
                }
                String current=store.commandState(id);
                if(current==null){
                    // Orphaned local journal (for example synthetic cancellation) has
                    // no Relay command row to acknowledge.
                    if(id.equals(p.getString(ACK_COMMAND,""))&&state.equals(p.getString(ACK_STATE,"")))
                        p.edit().putBoolean(ACK_PENDING,false).putString(ACK_PHASE,"no_command").putLong(ACK_UPDATED,now).commit();
                    return false;
                }
                JSONObject result;
                try{result=new JSONObject(p.getString(ACK_RESULT,"{}"));}catch(Exception invalid){result=new JSONObject();}
                store.finishCommandAndQueueAck(id,state,result);
                if(store.isCommandAckConfirmed(id,state)){
                    if(id.equals(p.getString(ACK_COMMAND,""))&&state.equals(p.getString(ACK_STATE,"")))
                        p.edit().putBoolean(ACK_PENDING,false).putString(ACK_PHASE,"confirmed").putLong(ACK_UPDATED,now).commit();
                }else if(id.equals(p.getString(ACK_COMMAND,""))&&state.equals(p.getString(ACK_STATE,"")))
                    p.edit().putString(ACK_PHASE,"queued").putLong(ACK_UPDATED,now).commit();
            }
            // Never enqueue an immediate reschedule from inside a running sync
            // job: an offline pending ACK would otherwise trigger an endless
            // DIRTY -> scheduleNow -> syncCycle feedback loop ignoring backoff.
            if(!SyncJobService.isRunning())SyncJobService.scheduleNow(c);
            return true;
        }catch(Exception e){
            AppLogger.e(c,"RemoteOTA","Terminal acknowledgement recovery deferred",e);
            if(!SyncJobService.isRunning())SyncJobService.scheduleNow(c);
            return false;
        }
    }
    /** Called after ApiClient durably confirms an ACK upload to clear local evidence. */
    static void onCommandAckUploaded(Context c,String id,String state){
        synchronized(RemoteOta.class){
            SharedPreferences p=prefs(c);
            if(!p.getBoolean(ACK_PENDING,false))return;
            if(!id.equals(p.getString(ACK_COMMAND,""))||!state.equals(p.getString(ACK_STATE,"")))return;
            p.edit().putBoolean(ACK_PENDING,false).putString(ACK_PHASE,"confirmed")
                .putLong(ACK_UPDATED,System.currentTimeMillis()/1000).commit();
        }
    }
    public static void fail(Context c,String reason){finish(c,"failed",reason);}
    static synchronized void fail(Context c,String operation,String reason){
        if(ownsOperation(c,operation))finish(c,"failed",reason);
    }
    /** Check the real package version at every startup, sync and installer callback.
     * Never interpret a submitted PackageInstaller session as installation success. */
    public static synchronized void reconcileInstalledVersion(Context c){
        recoverTerminalAck(c);
        SharedPreferences p=prefs(c);
        int expected=p.getInt("targetCode",0);
        String status=p.getString("stage","idle");
        // Upgrade recovery for a terminal journal written before the durable
        // ACK marker existed: if LocalStore still has the claim, rebuild evidence.
        if(RemoteOtaPolicy.terminal(status)&&!p.getBoolean(ACK_PENDING,false)){
            String commandId=p.getString(COMMAND,"");
            if(!commandId.isBlank()){
                try{
                    LocalStore store=LocalStore.get(c);
                    if("claimed".equals(store.commandState(commandId))){
                        JSONObject legacyResult=new JSONObject();
                        String legacyError=p.getString("error","");
                        if(!legacyError.isEmpty())legacyResult.put("reason",legacyError);
                        long stamp=System.currentTimeMillis()/1000;
                        p.edit().putBoolean(ACK_PENDING,true).putString(ACK_COMMAND,commandId)
                            .putString(ACK_STATE,status).putString(ACK_RESULT,legacyResult.toString())
                            .putString(ACK_PHASE,"pending").putLong(ACK_UPDATED,stamp).commit();
                        recoverTerminalAck(c);
                    }
                }catch(Exception e){AppLogger.e(c,"RemoteOTA","Legacy terminal acknowledgement recovery deferred",e);}
            }
        }
        if("idle".equals(status)||RemoteOtaPolicy.terminal(status))return;
        int installed=installedVersionCode(c);
        if(RemoteOtaPolicy.installedMatchesTarget(installed,expected,status)){
            finish(c,"succeeded","");
        }else if(RemoteOtaPolicy.requiresWorker(status)){
            if(p.getBoolean("cancelRequested",false))finish(c,"failed","update_cancelled");
            else if(!PROCESS.equals(p.getString("process","")))
                finish(c,"failed","update_interrupted_before_install");
        }else if("installing".equals(status)||"awaiting_confirmation".equals(status)||"verification_pending".equals(status)){
            // PackageInstaller owns committed work across process death. Never
            // treat its existence (or submission) as installation success.
            int session=p.getInt("sessionId",-1);
            if(!PROCESS.equals(p.getString("process",""))){
                android.content.pm.PackageInstaller.SessionInfo info=session>0?
                    c.getPackageManager().getPackageInstaller().getSessionInfo(session):null;
                if(info==null){finish(c,"failed","install_session_unavailable");return;}
            }
            long updated=p.getLong("updatedAt",0);
            if(RemoteOtaPolicy.installationNeedsVerification(status,updated,System.currentTimeMillis()/1000)){
                stage(c,"verification_pending");
            }
        }
    }
    public static void onPackageReplaced(Context c){reconcileInstalledVersion(c);}
    public static synchronized void installSession(Context c,int id){
        prefs(c).edit().putInt("sessionId",id).commit();
    }
    static synchronized void installSession(Context c,String operation,int id){
        if(!ownsOperation(c,operation))throw new IllegalStateException("ota_operation_inactive");
        if(!prefs(c).edit().putInt("sessionId",id).commit())throw new IllegalStateException("ota_journal_unavailable");
    }
    public static boolean matchesInstallSession(Context c,int id){
        return id>0 && prefs(c).getInt("sessionId",-1)==id;
    }
    public static void installApprovalRequired(Context c){stage(c,"awaiting_confirmation");}
}
