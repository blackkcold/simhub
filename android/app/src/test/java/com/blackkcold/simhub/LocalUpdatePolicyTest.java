package com.blackkcold.simhub;

import org.junit.Test;
import static org.junit.Assert.*;

public class LocalUpdatePolicyTest {
    @Test public void installedTargetReconcilesToSuccess(){
        assertEquals(LocalUpdatePolicy.Decision.SUCCEEDED,
            LocalUpdatePolicy.reconcile("installing",42,42,false,false,100,1000));
        assertEquals(LocalUpdatePolicy.Decision.NONE,
            LocalUpdatePolicy.reconcile("succeeded",42,42,false,false,100,1000));
    }

    @Test public void deadWorkerFailsBeforeInstallButKeepsInstallerSession(){
        assertEquals(LocalUpdatePolicy.Decision.KEEP,
            LocalUpdatePolicy.reconcile("downloading",40,42,true,false,100,1000));
        assertEquals(LocalUpdatePolicy.Decision.FAILED_INTERRUPTED,
            LocalUpdatePolicy.reconcile("downloading",40,42,false,false,100,1000));
        assertEquals(LocalUpdatePolicy.Decision.KEEP,
            LocalUpdatePolicy.reconcile("awaiting_confirmation",40,42,false,true,100,1000));
        assertEquals(LocalUpdatePolicy.Decision.FAILED_SESSION_MISSING,
            LocalUpdatePolicy.reconcile("installing",40,42,false,false,100,1000));
        assertEquals(LocalUpdatePolicy.Decision.VERIFICATION_PENDING,
            LocalUpdatePolicy.reconcile("installing",40,42,false,true,100,1000));
    }
}
