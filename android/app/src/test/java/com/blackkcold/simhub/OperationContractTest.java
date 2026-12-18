package com.blackkcold.simhub;

import org.junit.Test;
import java.util.*;
import static org.junit.Assert.*;

public class OperationContractTest {
    @Test public void canonicalStatesAndOutcomeMatchSharedContract() {
        assertArrayEquals(new String[]{"queued","dispatched","submitted","sent","delivered",
            "succeeded","failed","rejected","expired","outcome_unknown"}, OperationContract.CANONICAL_STATES);
        assertEquals("pending", OperationContract.outcomeFor("sent"));
        assertEquals("success", OperationContract.outcomeFor("delivered"));
        assertEquals("failure", OperationContract.outcomeFor("expired"));
        assertEquals("unknown", OperationContract.outcomeFor("outcome_unknown"));
        assertTrue(OperationContract.isLocalOnlyState("claimed"));
        assertTrue(OperationContract.isLocalOnlyState("acceptance_unknown"));
        assertFalse(OperationContract.isCanonical("prepared"));
    }

    @Test public void transitionsAndCommandIdRuleMatchRelay() {
        assertEquals("accepted", OperationContract.transitionDisposition("queued","dispatched"));
        assertEquals("accepted", OperationContract.transitionDisposition("submitted","outcome_unknown"));
        assertEquals("duplicate", OperationContract.transitionDisposition("sent","sent"));
        assertEquals("ignored", OperationContract.transitionDisposition("delivered","failed"));
        assertEquals("cmd-1", OperationContract.commandOperationId("cmd-1", ""));
        assertEquals("cmd-1", OperationContract.commandOperationId("cmd-1", "cmd-1"));
        try { OperationContract.commandOperationId("cmd-1", "other"); fail(); }
        catch (IllegalArgumentException expected) {}
    }

    @Test public void evidenceDropsUnknownAndRejectsSecrets() {
        Map<String,Object> input = new LinkedHashMap<>();
        input.put("smsEpochBefore", 2);
        input.put("smsEpochAfter", 3);
        input.put("purgeAt", 1700000000L);
        input.put("unknown_field", 1);
        Map<String,Object> cleaned = OperationContract.sanitizeEvidence("privacy.sms_purge", input);
        assertEquals(2, ((Number)cleaned.get("smsEpochBefore")).intValue());
        assertEquals(1700000000L, ((Number)cleaned.get("purgedAt")).longValue());
        assertFalse(cleaned.containsKey("unknown_field"));
        for (String key : new String[]{"body","message","phone","token","ciphertext","password","secret"}) {
            Map<String,Object> bad = new LinkedHashMap<>();
            bad.put(key, "value");
            try { OperationContract.sanitizeEvidence("privacy.sms_purge", bad); fail(key); }
            catch (IllegalArgumentException expected) {}
        }
    }
}
