package com.blackkcold.simhub;

/** Pure reconciliation policy for the local AppUpdater operation journal. */
public final class LocalUpdatePolicy {
    public enum Decision { NONE, SUCCEEDED, FAILED_INTERRUPTED, FAILED_SESSION_MISSING, VERIFICATION_PENDING, KEEP }
    private LocalUpdatePolicy(){}

    public static Decision reconcile(String stage,int installedVersionCode,int targetVersionCode,
                                     boolean processAlive,boolean sessionExists,long updatedAt,long nowSeconds){
        if(stage==null||stage.isBlank()||"idle".equals(stage))return Decision.NONE;
        if(RemoteOtaPolicy.terminal(stage))return Decision.NONE;
        if(RemoteOtaPolicy.installedMatchesTarget(installedVersionCode,targetVersionCode,stage))
            return Decision.SUCCEEDED;
        if(RemoteOtaPolicy.requiresWorker(stage))
            return processAlive?Decision.KEEP:Decision.FAILED_INTERRUPTED;
        if("installing".equals(stage)||"awaiting_confirmation".equals(stage)||"verification_pending".equals(stage)){
            if(!processAlive&&!sessionExists)return Decision.FAILED_SESSION_MISSING;
            if(!processAlive&&RemoteOtaPolicy.installationNeedsVerification(stage,updatedAt,nowSeconds))
                return Decision.VERIFICATION_PENDING;
            return Decision.KEEP;
        }
        return Decision.KEEP;
    }
}
