package com.blackkcold.simhub;

/**
 * Command domains that share the local processed_commands table must never be
 * mistaken for Relay-addressed command acknowledgements.
 */
public final class NodeCommandIdPolicy {
    private NodeCommandIdPolicy(){}
    public static boolean isP2p(String commandId){
        return commandId!=null&&commandId.startsWith("p2p-");
    }
    public static boolean isLocalApp(String commandId){
        return commandId!=null&&(commandId.startsWith("local-")||commandId.startsWith("respond-"));
    }
    public static boolean isLocalOnly(String commandId){
        return isP2p(commandId)||isLocalApp(commandId);
    }
    public static boolean isRelay(String commandId){
        return commandId!=null&&!commandId.isBlank()&&!isLocalOnly(commandId);
    }
    public static boolean mayQueueRelayAck(String commandId){
        return isRelay(commandId);
    }
}
