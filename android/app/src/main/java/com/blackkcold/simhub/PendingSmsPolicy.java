package com.blackkcold.simhub;

/** Pure SMS reconciliation decisions over durable part status and dispatch staging metadata. */
public final class PendingSmsPolicy {
    public enum Decision {
        WAIT,
        SENT,
        SENT_EXPIRED,
        DELIVERED,
        FAILED_SEND,
        FAILED_DELIVERY,
        FAILED_NOT_DISPATCHED,
        OUTCOME_UNKNOWN
    }
    private PendingSmsPolicy(){}
    public static final long DEFAULT_STALE_SECONDS=48L*3600;
    public static final long PRE_DISPATCH_GRACE_SECONDS=120;

    public static Decision classify(int totalParts,int sentOk,int sentFail,int deliveryOk,int deliveryFail,
                                    long createdAt,long providerInsertedAt,long dispatchStartedAt,
                                    String stage,long nowSeconds,long staleAgeSeconds,long preDispatchGraceSeconds){
        int total=Math.max(1,totalParts);
        boolean staleAge=createdAt>0&&nowSeconds-createdAt>=Math.max(1,staleAgeSeconds);
        if(sentFail>0)return Decision.FAILED_SEND;
        if(deliveryFail>0)return Decision.FAILED_DELIVERY;
        // Complete delivery reports are definitive even when one SENT callback
        // was lost or consumed by process death.
        if(deliveryOk>=total)return Decision.DELIVERED;
        boolean allSentDecided=(sentOk+sentFail)>=total;
        if(allSentDecided&&sentOk>=total){
            return staleAge?Decision.SENT_EXPIRED:Decision.SENT;
        }
        // Nothing was handed to the radio. A durable dispatchStartedAt marker is
        // written before sendTextMessage, so zero means no SMS left the modem.
        if(dispatchStartedAt<=0){
            boolean preDispatchStale=createdAt>0&&nowSeconds-createdAt>=Math.max(1,Math.min(preDispatchGraceSeconds,staleAgeSeconds));
            if(preDispatchStale)return Decision.FAILED_NOT_DISPATCHED;
            return Decision.WAIT;
        }
        boolean dispatchStale=nowSeconds-dispatchStartedAt>=Math.max(1,staleAgeSeconds);
        if(staleAge||dispatchStale)return Decision.OUTCOME_UNKNOWN;
        return Decision.WAIT;
    }
}
