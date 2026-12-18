package com.blackkcold.simhub;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInstaller;
import org.json.JSONObject;
import java.util.UUID;

/**
 * Durable local AppUpdater journal. It is independent of RemoteOta consent and
 * platform gates, while AppUpdater still verifies package/signature/channel.
 */
public final class LocalUpdateJournal {
    static final String PREF="simhub_local_update_journal_v1";
    private static final String PROCESS=UUID.randomUUID().toString();
    private LocalUpdateJournal(){}

    private static SharedPreferences prefs(Context c){
        return c.getApplicationContext().getSharedPreferences(PREF,Context.MODE_PRIVATE);
    }
    private static String safe(String value,int max){
        if(value==null)return "";
        String cleaned=value.replaceAll("[^A-Za-z0-9_.:-]","_");
        return cleaned.length()>max?cleaned.substring(0,max):cleaned;
    }
    public static synchronized String begin(Context c,JSONObject metadata)throws Exception{
        if(metadata==null)throw new IllegalArgumentException("update metadata missing");
        int versionCode=metadata.getInt("versionCode");
        String versionName=metadata.getString("versionName");
        String sha=metadata.getString("sha256");
        if(versionCode<=0||versionName==null||versionName.isBlank()||sha==null||!sha.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("valid update metadata required");
        SharedPreferences p=prefs(c);
        if(p.getBoolean("active",false)&&!RemoteOtaPolicy.terminal(p.getString("stage","")))
            throw new IllegalStateException("local_update_in_progress");
        long now=System.currentTimeMillis()/1000;
        String id=UUID.randomUUID().toString();
        if(!p.edit().putBoolean("active",true).putString("operation",id)
                .putString("versionName",versionName).putInt("versionCode",versionCode)
                .putString("sha256",sha).putInt("sessionId",-1)
                .putString("stage","checking").putString("error","")
                .putString("process",PROCESS).putLong("startedAt",now).putLong("updatedAt",now)
                .remove("completedAt").commit())
            throw new IllegalStateException("Unable to persist local update journal");
        return id;
    }
    public static synchronized boolean isActive(Context c){
        return prefs(c).getBoolean("active",false);
    }
    public static synchronized boolean owns(Context c,String operation){
        if(operation==null||operation.isBlank())return false;
        SharedPreferences p=prefs(c);
        return p.getBoolean("active",false)&&operation.equals(p.getString("operation",""))
            &&!RemoteOtaPolicy.terminal(p.getString("stage",""));
    }
    public static synchronized void stage(Context c,String operation,String stage){
        SharedPreferences p=prefs(c);
        if(!owns(c,operation))throw new IllegalStateException("local_update_inactive");
        if(!p.edit().putString("stage",stage).putLong("updatedAt",System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("Unable to persist local update stage");
    }
    public static synchronized void setSession(Context c,String operation,int sessionId){
        SharedPreferences p=prefs(c);
        if(!owns(c,operation))throw new IllegalStateException("local_update_inactive");
        if(!p.edit().putInt("sessionId",sessionId).putLong("updatedAt",System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("Unable to persist local update install session");
    }
    public static synchronized void markAwaitingConfirmation(Context c,String operation){
        if(!owns(c,operation))return;
        try{stage(c,operation,"awaiting_confirmation");}catch(IllegalStateException ignored){}
    }
    public static synchronized boolean matchesSession(Context c,int sessionId,String operation){
        if(sessionId<=0)return false;
        SharedPreferences p=prefs(c);
        if(!p.getBoolean("active",false))return false;
        if(RemoteOtaPolicy.terminal(p.getString("stage","")))return false;
        if(operation!=null&&!operation.isBlank()&&!operation.equals(p.getString("operation","")))return false;
        return p.getInt("sessionId",-1)==sessionId;
    }
    public static synchronized void fail(Context c,String operation,String reason){
        SharedPreferences p=prefs(c);
        if(operation==null||!operation.equals(p.getString("operation","")))return;
        failInternal(c,p,reason);
    }
    private static void failInternal(Context c,SharedPreferences p,String reason){
        long now=System.currentTimeMillis()/1000;
        p.edit().putBoolean("active",false).putString("stage","failed")
            .putString("error",safe(reason,80)).putLong("updatedAt",now).putLong("completedAt",now).commit();
    }
    private static void succeedInternal(SharedPreferences p){
        long now=System.currentTimeMillis()/1000;
        p.edit().putBoolean("active",false).putString("stage","succeeded").putString("error","")
            .putLong("updatedAt",now).putLong("completedAt",now).commit();
    }
    public static synchronized void reconcile(Context c){
        SharedPreferences p=prefs(c);
        if(!p.getBoolean("active",false))return;
        String operation=p.getString("operation",""),stage=p.getString("stage","checking");
        int targetCode=p.getInt("versionCode",0),sessionId=p.getInt("sessionId",-1);
        long updatedAt=p.getLong("updatedAt",0);
        boolean processAlive=PROCESS.equals(p.getString("process",""));
        boolean sessionExists=false;
        if(!processAlive&&sessionId>0){
            try{
                PackageInstaller.SessionInfo info=c.getPackageManager().getPackageInstaller().getSessionInfo(sessionId);
                sessionExists=info!=null;
            }catch(Exception ignored){sessionExists=false;}
        }else if(processAlive&&sessionId>0){
            sessionExists=true;
        }
        int installed=RemoteOta.installedVersionCode(c);
        LocalUpdatePolicy.Decision decision=LocalUpdatePolicy.reconcile(stage,installed,targetCode,
            processAlive,sessionExists,updatedAt,System.currentTimeMillis()/1000);
        switch(decision){
            case NONE -> {
                if(RemoteOtaPolicy.terminal(stage))p.edit().putBoolean("active",false).commit();
            }
            case SUCCEEDED -> succeedInternal(p);
            case FAILED_INTERRUPTED -> failInternal(c,p,"update_interrupted_before_install");
            case FAILED_SESSION_MISSING -> failInternal(c,p,"install_session_unavailable");
            case VERIFICATION_PENDING -> p.edit().putString("stage","verification_pending")
                .putLong("updatedAt",System.currentTimeMillis()/1000).commit();
            default -> {}
        }
        if(!operation.isBlank())AppLogger.i(c,"AppUpdater","Local update journal reconciled decision="+decision);
    }
    static synchronized String currentStage(Context c){return prefs(c).getString("stage","");}
    static synchronized String operationId(Context c){return prefs(c).getString("operation","");}
    static synchronized String error(Context c){return prefs(c).getString("error","");}
    static synchronized int sessionId(Context c){return prefs(c).getInt("sessionId",-1);}
    static synchronized String targetVersion(Context c){return prefs(c).getString("versionName","");}
    static synchronized int targetVersionCode(Context c){return prefs(c).getInt("versionCode",0);}
    static synchronized String targetSha256(Context c){return prefs(c).getString("sha256","");}
}
