package com.blackkcold.simhub;

import org.junit.Test;
import static org.junit.Assert.*;

public class PendingSmsPolicyTest {
    @Test public void completeSentAndDeliveredAdvance(){
        long now=10_000;
        assertEquals(PendingSmsPolicy.Decision.SENT,
            PendingSmsPolicy.classify(2,2,0,0,0,now-10,now,now, "dispatched",now,3600,120));
        assertEquals(PendingSmsPolicy.Decision.DELIVERED,
            PendingSmsPolicy.classify(2,2,0,2,0,now-10,now,now, "dispatched",now,3600,120));
    }

    @Test public void failedPartsWinOverIncompleteOrDeliveryState(){
        long now=10_000;
        assertEquals(PendingSmsPolicy.Decision.FAILED_SEND,
            PendingSmsPolicy.classify(2,1,1,0,0,now-10,now,now, "dispatched",now,3600,120));
        assertEquals(PendingSmsPolicy.Decision.FAILED_DELIVERY,
            PendingSmsPolicy.classify(2,2,0,1,1,now-10,now,now, "dispatched",now,3600,120));
    }

    @Test public void preDispatchCrashNeverClaimsSentAfterGrace(){
        long now=10_000;
        assertEquals(PendingSmsPolicy.Decision.WAIT,
            PendingSmsPolicy.classify(1,0,0,0,0,now-10,now,0,"pre_dispatch",now,3600,120));
        assertEquals(PendingSmsPolicy.Decision.FAILED_NOT_DISPATCHED,
            PendingSmsPolicy.classify(1,0,0,0,0,now-121,now,0,"provider_inserted",now,3600,120));
    }

    @Test public void dispatchedIncompleteRowBecomesOutcomeUnknownOnlyWhenStale(){
        long now=100_000;
        assertEquals(PendingSmsPolicy.Decision.WAIT,
            PendingSmsPolicy.classify(2,1,0,0,0,now-10,now,now-5,"dispatched",now,3600,120));
        assertEquals(PendingSmsPolicy.Decision.OUTCOME_UNKNOWN,
            PendingSmsPolicy.classify(2,1,0,0,0,now-4000,now,now-3000,"dispatched",now,3600,120));
    }

    @Test public void completeDeliveryWinsEvenWhenSentCallbackWasLost(){
        long now=10_000;
        assertEquals(PendingSmsPolicy.Decision.DELIVERED,
            PendingSmsPolicy.classify(2,1,0,2,0,now-10,now,now,"dispatched",now,3600,120));
        assertEquals(PendingSmsPolicy.Decision.DELIVERED,
            PendingSmsPolicy.classify(2,0,0,2,0,now-4000,now,now-3900,"dispatched",now,3600,120));
    }

    @Test public void legacyDispatchedRowWithMarkerNeverClaimsNotDispatched(){
        long now=100_000;
        assertEquals(PendingSmsPolicy.Decision.OUTCOME_UNKNOWN,
            PendingSmsPolicy.classify(2,1,0,0,0,now-4000,now-4000,now-4000,"dispatched",now,3600,120));
        assertEquals(PendingSmsPolicy.Decision.WAIT,
            PendingSmsPolicy.classify(2,1,0,0,0,now-10,now-10,now-5,"dispatched",now,3600,120));
    }

    @Test public void completeSentRowExpiresWithoutSilentDrop(){
        long now=100_000;
        assertEquals(PendingSmsPolicy.Decision.SENT_EXPIRED,
            PendingSmsPolicy.classify(2,2,0,0,0,now-4000,now,now-3900,"dispatched",now,3600,120));
    }
}
