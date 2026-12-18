package com.blackkcold.simhub;

/** Process-wide side-effect mutex shared by command claiming, SMS dispatch and Node Key rotation. */
public final class NodeSideEffectLock {
    public static final Object LOCK=new Object();
    private NodeSideEffectLock(){}
}
