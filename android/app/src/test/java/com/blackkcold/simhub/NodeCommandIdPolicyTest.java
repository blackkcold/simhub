package com.blackkcold.simhub;

import org.junit.Test;
import static org.junit.Assert.*;

public class NodeCommandIdPolicyTest {
    @Test public void localAndPeerCommandsNeverQueueRelayAcks(){
        assertTrue(NodeCommandIdPolicy.mayQueueRelayAck("relay-command-123"));
        assertFalse(NodeCommandIdPolicy.mayQueueRelayAck("p2p-abc"));
        assertFalse(NodeCommandIdPolicy.mayQueueRelayAck("local-abc"));
        assertFalse(NodeCommandIdPolicy.mayQueueRelayAck("respond-abc"));
        assertFalse(NodeCommandIdPolicy.mayQueueRelayAck(""));
        assertFalse(NodeCommandIdPolicy.mayQueueRelayAck(null));
        assertTrue(NodeCommandIdPolicy.isP2p("p2p-1"));
        assertTrue(NodeCommandIdPolicy.isLocalApp("local-1"));
        assertTrue(NodeCommandIdPolicy.isLocalApp("respond-1"));
        assertTrue(NodeCommandIdPolicy.isLocalOnly("p2p-1"));
        assertFalse(NodeCommandIdPolicy.isRelay("local-1"));
        assertTrue(NodeCommandIdPolicy.isRelay("cmd-1"));
    }

}
