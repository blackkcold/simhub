package com.blackkcold.simhub;

import java.util.*;

/** Shared operation state/outcome/evidence contract (issue #120 R4, v1). */
public final class OperationContract {
    private OperationContract(){}

    public static final String[] CANONICAL_STATES = {
        "queued", "dispatched", "submitted", "sent", "delivered",
        "succeeded", "failed", "rejected", "expired", "outcome_unknown"
    };
    public static final String[] LOCAL_PHASES = {"prepared", "submitting", "uncertain", "observed"};
    public static final String[] LOCAL_STATES = {"prepared", "acceptance_unknown", "awaiting_receipt", "expired_unconfirmed"};
    public static final String[] LOCAL_ERRORS = {"receipt_unavailable", "command_not_found", "original_request_expired", "submission_response_unknown"};
    private static final Set<String> CANONICAL = new LinkedHashSet<>(Arrays.asList(CANONICAL_STATES));
    private static final Set<String> LOCAL_ONLY = new LinkedHashSet<>(Arrays.asList(
        "prepared","submitting","uncertain","observed","acceptance_unknown","awaiting_receipt",
        "expired_unconfirmed","claimed","indeterminate","unknown"));
    private static final Map<String,Set<String>> SUCCESSORS = new HashMap<>();
    static {
        SUCCESSORS.put("queued", set("dispatched","submitted","sent","delivered","succeeded","failed","rejected","expired","outcome_unknown"));
        SUCCESSORS.put("dispatched", set("submitted","sent","delivered","succeeded","failed","rejected","expired","outcome_unknown"));
        SUCCESSORS.put("submitted", set("sent","delivered","succeeded","failed","outcome_unknown"));
        SUCCESSORS.put("outcome_unknown", set("submitted","sent","delivered","succeeded","failed","rejected","expired"));
        SUCCESSORS.put("expired", set("submitted","sent","delivered","succeeded","failed","rejected"));
        SUCCESSORS.put("sent", set("delivered","failed"));
        SUCCESSORS.put("delivered", set()); SUCCESSORS.put("succeeded", set());
        SUCCESSORS.put("failed", set()); SUCCESSORS.put("rejected", set());
    }
    private static final Set<String> ALLOWED_EVIDENCE_KEYS = new LinkedHashSet<>(Arrays.asList(
        "commandId","ackAt","reason","purged","purgedAt","smsEpochBefore","smsEpochAfter",
        "smsPurgedBefore","smsPurgedBeforeOccurredAt","deletedCount","tombstones","commandTombstones",
        "lifecycleStatus","resetRequestedAt","revokedAt","keyId","pendingKeyId","tokenIssuedAt",
        "pendingTokenExpiresAt","targetVersion","targetVersionCode","installedVersionCode",
        "deviceStage","otaStage","updaterPhase","relayAccepted","route","sessionId","receiptState",
        "serverSequence","resetCompletedAt","deviceMayBeOffline","requestedVersion","rotationRequired",
        "expectedEpoch","epochBefore","epochAfter","activeEpoch","eventCutoff","appliedVersion",
        "controllerIdSafe","revokedControllerId","vaultGeneration","settingsRevision",
        "passwordChangedAt","revokedAllAt","error","stage","peerIdSafe","pairGeneration","operationCount",
        "sharedDeleted","cancelledCommands","renamed","revoked","pendingTokenRotation","requested"));
    private static final Set<String> FORBIDDEN_EVIDENCE_KEYS = new LinkedHashSet<>(Arrays.asList(
        "body","message","text","content","phone","phonenumber","recipient","to","sender","address",
        "otp","password","secret","token","sessiontoken","ciphertext","privatekey","nodekey",
        "vaultkey","wrappedkey","wrappedkeyjson","pendingwrappedkey","providertoken","admintoken",
        "totpsecret","pairkey","smsbody"));
    private static final int MAX_EVIDENCE_STRING = 256;
    private static final Map<String,String> ALIASES = Collections.singletonMap("purgeAt","purgedAt");

    private static Set<String> set(String... values){ return new LinkedHashSet<>(Arrays.asList(values)); }
    public static boolean isCanonical(String state){ return state!=null && CANONICAL.contains(state); }
    public static boolean isLocalOnlyState(String value){ return value!=null && LOCAL_ONLY.contains(value); }

    public static String outcomeFor(String state){
        if(!isCanonical(state))throw new IllegalArgumentException("invalid canonical operation state: "+state);
        return switch(state){
            case "queued","dispatched","submitted","sent" -> "pending";
            case "delivered","succeeded" -> "success";
            case "failed","rejected","expired" -> "failure";
            default -> "unknown";
        };
    }

    public static String transitionDisposition(String current,String desired){
        if(!isCanonical(current)||!isCanonical(desired))throw new IllegalArgumentException("invalid canonical operation state");
        if(Objects.equals(current,desired))return "duplicate";
        return SUCCESSORS.get(current).contains(desired)?"accepted":"ignored";
    }

    public static String commandOperationId(String commandId,String operationId){
        String command=commandId==null?"":commandId.trim();
        if(command.isEmpty())throw new IllegalArgumentException("commandId is required");
        String requested=operationId==null?"":operationId.trim();
        if(!requested.isEmpty()&&!requested.equals(command))
            throw new IllegalArgumentException("operationId must equal commandId for command-backed operations");
        return command;
    }

    private static boolean forbidden(String raw){
        if(ALLOWED_EVIDENCE_KEYS.contains(raw))return false;
        String key=raw.toLowerCase(Locale.ROOT);
        if(FORBIDDEN_EVIDENCE_KEYS.contains(key))return true;
        return key.contains("password")||key.contains("secret")||key.contains("ciphertext")||key.contains("privatekey");
    }

    public static Map<String,Object> sanitizeEvidence(String type, Map<String,Object> evidence){
        if(type==null||type.trim().isEmpty())throw new IllegalArgumentException("operation type is required");
        Map<String,Object> cleaned=new LinkedHashMap<>();
        if(evidence==null)return cleaned;
        for(Map.Entry<String,Object> entry:evidence.entrySet()){
            String raw=String.valueOf(entry.getKey());
            if(forbidden(raw))throw new IllegalArgumentException("forbidden evidence field: "+raw);
            String key=ALIASES.getOrDefault(raw,raw);
            if(!ALLOWED_EVIDENCE_KEYS.contains(key))continue;
            Object value=entry.getValue();
            if(value instanceof String s){
                if(s.length()>MAX_EVIDENCE_STRING)throw new IllegalArgumentException("evidence field too long: "+key);
                cleaned.put(key,s);
            }else if(value instanceof Boolean||value instanceof Integer||value instanceof Long||value instanceof Double){
                cleaned.put(key,value);
            }else if(value==null){
                cleaned.put(key,null);
            }else if(value instanceof Map||value instanceof List){
                throw new IllegalArgumentException("structured evidence not supported on node");
            }else{
                throw new IllegalArgumentException("unsupported evidence value: "+key);
            }
        }
        return cleaned;
    }

    /** Local-only state for a node command must not be fabricated as submitted. */
    public static String canonicalForNodeClaim(String commandState){
        if("claimed".equals(commandState))return "outcome_unknown";
        return isCanonical(commandState)?commandState:"outcome_unknown";
    }
}
