package com.blackkcold.simhub;

import android.content.Context;
import android.content.SharedPreferences;
import org.json.JSONObject;
import java.util.UUID;

/**
 * Independent persisted reset journal. It deliberately uses its own preference
 * file because AgentConfig.clearEnrollment removes reset flags as part of a reset.
 */
public final class EnrollmentResetJournal {
    static final String PREF="simhub_enrollment_reset_v1";
    private static final String ACTIVE="active";
    private static final String OPERATION="operation";
    private static final String REASON="reason";
    private static final String STARTED_AT="startedAt";
    private static final String UPDATED_AT="updatedAt";
    private static final String COMPLETED_STEPS="completedSteps";
    private static final String LAST_ERROR="lastError";
    private static final String FAILED_STEP="failedStep";
    private static final String ATTEMPTS="attempts";
    private static final String TOMBSTONES="tombstones";
    private static final String COMPLETED_AT="completedAt";
    private EnrollmentResetJournal(){}

    private static SharedPreferences prefs(Context c){
        return c.getApplicationContext().getSharedPreferences(PREF,Context.MODE_PRIVATE);
    }
    private static String safe(String value,int max){
        if(value==null)return "";
        String cleaned=value.replaceAll("[^A-Za-z0-9_.:-]","_");
        return cleaned.length()>max?cleaned.substring(0,max):cleaned;
    }
    public static synchronized boolean isActive(Context c){
        return prefs(c).getBoolean(ACTIVE,false);
    }
    public static synchronized String beginIfNeeded(Context c,String reason){
        SharedPreferences p=prefs(c);
        if(p.getBoolean(ACTIVE,false)){
            String existing=p.getString(OPERATION,"");
            if(!existing.isBlank())return existing;
        }
        long now=System.currentTimeMillis()/1000;
        String id=UUID.randomUUID().toString();
        if(!p.edit().putBoolean(ACTIVE,true).putString(OPERATION,id).putString(REASON,safe(reason,64))
                .putLong(STARTED_AT,now).putLong(UPDATED_AT,now).putInt(COMPLETED_STEPS,0)
                .putString(LAST_ERROR,"").putInt(FAILED_STEP,-1).putInt(ATTEMPTS,0)
                .putString(TOMBSTONES,"{}").remove(COMPLETED_AT).commit())
            throw new IllegalStateException("Unable to persist enrollment reset journal");
        return id;
    }
    public static synchronized String operationId(Context c){
        return prefs(c).getString(OPERATION,"");
    }
    static synchronized int completedSteps(Context c){
        return prefs(c).getInt(COMPLETED_STEPS,0);
    }
    static synchronized String lastError(Context c){
        return prefs(c).getString(LAST_ERROR,"");
    }
    static synchronized int failedStep(Context c){
        return prefs(c).getInt(FAILED_STEP,-1);
    }
    static synchronized int attempts(Context c){
        return prefs(c).getInt(ATTEMPTS,0);
    }
    static synchronized long startedAt(Context c){
        return prefs(c).getLong(STARTED_AT,0);
    }
    static synchronized void markStepCompleted(Context c,String id,int index){
        SharedPreferences p=prefs(c);
        if(!p.getBoolean(ACTIVE,false))return;
        if(!id.equals(p.getString(OPERATION,"")))return;
        int mask=p.getInt(COMPLETED_STEPS,0)|(1<<index);
        if(!p.edit().putInt(COMPLETED_STEPS,mask).putString(LAST_ERROR,"").putInt(FAILED_STEP,-1)
                .putLong(UPDATED_AT,System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("Unable to persist enrollment reset progress");
    }
    static synchronized void markStepFailed(Context c,String id,int index,String error){
        SharedPreferences p=prefs(c);
        if(!p.getBoolean(ACTIVE,false))return;
        if(!id.equals(p.getString(OPERATION,"")))return;
        if(!p.edit().putString(LAST_ERROR,safe(error,120)).putInt(FAILED_STEP,index)
                .putInt(ATTEMPTS,p.getInt(ATTEMPTS,0)+1)
                .putLong(UPDATED_AT,System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("Unable to persist enrollment reset failure");
    }
    static synchronized void recordTombstones(Context c,String id,JSONObject summary){
        SharedPreferences p=prefs(c);
        if(!p.getBoolean(ACTIVE,false))return;
        if(!id.equals(p.getString(OPERATION,"")))return;
        String text=summary==null?"{}":summary.toString();
        if(text.length()>2048)text=text.substring(0,2048);
        if(!p.edit().putString(TOMBSTONES,text).putLong(UPDATED_AT,System.currentTimeMillis()/1000).commit())
            throw new IllegalStateException("Unable to persist reset outcome tombstones");
    }
    static synchronized JSONObject tombstones(Context c){
        try{return new JSONObject(prefs(c).getString(TOMBSTONES,"{}"));}
        catch(Exception invalid){return new JSONObject();}
    }
    static synchronized void complete(Context c,String id){
        SharedPreferences p=prefs(c);
        if(!id.equals(p.getString(OPERATION,"")))return;
        long now=System.currentTimeMillis()/1000;
        if(!p.edit().putBoolean(ACTIVE,false).putLong(COMPLETED_AT,now).putLong(UPDATED_AT,now)
                .putString(LAST_ERROR,"").putInt(FAILED_STEP,-1).commit())
            throw new IllegalStateException("Unable to persist enrollment reset completion");
    }
}
