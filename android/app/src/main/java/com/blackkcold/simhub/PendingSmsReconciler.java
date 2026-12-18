package com.blackkcold.simhub;

import android.content.ContentValues;
import android.content.Context;
import android.net.Uri;
import android.provider.Telephony;
import org.json.JSONObject;
import java.util.List;

/**
 * Reconciles durable pending SMS staging rows using part status/result codes and
 * deterministic event IDs. Complete rows always advance the command/event instead
 * of being silently deleted at expiry.
 */
public final class PendingSmsReconciler {
    private PendingSmsReconciler(){}

    public static int reconcile(Context c){
        return reconcile(c,LocalStore.get(c),System.currentTimeMillis()/1000,PendingSmsPolicy.DEFAULT_STALE_SECONDS);
    }

    static int reconcile(Context c,LocalStore store,long nowSeconds,long staleAgeSeconds){
        int changed=0;
        List<String> ids=store.pendingSmsIds();
        for(String id:ids){
            synchronized(NodeSideEffectLock.LOCK){
                try{
                    LocalStore.PendingStatus st=store.pendingStatus(id);
                    if(!st.exists)continue;
                    PendingSmsPolicy.Decision decision=PendingSmsPolicy.classify(
                        st.totalParts,st.sentOk,st.sentFail,st.deliveryOk,st.deliveryFail,
                        st.createdAt,st.providerInsertedAt,st.dispatchStartedAt,st.stage,
                        nowSeconds,staleAgeSeconds,PendingSmsPolicy.PRE_DISPATCH_GRACE_SECONDS);
                    if(decision==PendingSmsPolicy.Decision.WAIT)continue;
                    if(decision==PendingSmsPolicy.Decision.OUTCOME_UNKNOWN){
                        JSONObject result=new JSONObject().put("reason","status_timeout").put("reconciled",true);
                        store.finishCommandAndQueueAck(id,"outcome_unknown",result);
                        store.removePendingSms(id);
                        changed++;
                        continue;
                    }
                    JSONObject payload=PendingSmsCrypto.decrypt(c,st.eventCipher);
                    long occurred=st.createdAt>0?st.createdAt:nowSeconds;
                    long pid=SmsStatusReceiver.providerId(st.providerUri);
                    String kind,state,eventId;
                    JSONObject metadata=new JSONObject();
                    JSONObject ack=new JSONObject();
                    switch(decision){
                        case SENT, SENT_EXPIRED -> {
                            kind="sms.sent";state="sent";eventId=SmsStatusReceiver.eventId(pid,id,"sent");
                            metadata.put("stage","modem_sent").put("reconciled",true);
                            if(st.sentResultCode!=null)metadata.put("resultCode",st.sentResultCode);
                            ack.put("modemAccepted",true).put("reconciled",true);
                            if(st.sentResultCode!=null)ack.put("resultCode",st.sentResultCode);
                        }
                        case DELIVERED -> {
                            kind="sms.delivered";state="delivered";eventId=SmsStatusReceiver.eventId(pid,id,"delivered");
                            metadata.put("delivery",true).put("reconciled",true);
                            ack.put("delivered",true).put("reconciled",true);
                        }
                        case FAILED_SEND -> {
                            kind="sms.failed";state="failed";eventId=SmsStatusReceiver.eventId(pid,id,"failed");
                            metadata.put("stage","modem_failed").put("reconciled",true);
                            if(st.sentResultCode!=null)metadata.put("resultCode",st.sentResultCode);
                            ack.put("modemAccepted",false).put("reconciled",true);
                            if(st.sentResultCode!=null)ack.put("resultCode",st.sentResultCode);
                        }
                        case FAILED_DELIVERY -> {
                            kind="sms.failed";state="failed";eventId=SmsStatusReceiver.eventId(pid,id,"delivery-failed");
                            metadata.put("stage","delivery_failed").put("reconciled",true);
                            if(st.deliveryResultCode!=null)metadata.put("resultCode",st.deliveryResultCode);
                            ack.put("reason","delivery_failed").put("reconciled",true);
                            if(st.deliveryResultCode!=null)ack.put("resultCode",st.deliveryResultCode);
                        }
                        case FAILED_NOT_DISPATCHED -> {
                            kind="sms.failed";state="failed";eventId=SmsStatusReceiver.eventId(pid,id,"failed");
                            metadata.put("stage","dispatch_not_started").put("reason","dispatch_not_started").put("reconciled",true);
                            ack.put("reason","dispatch_not_started").put("reconciled",true);
                        }
                        default -> {continue;}
                    }
                    boolean eventSeen=store.hasSeenEvent(eventId);
                    boolean didChange=false;
                    if(!eventSeen){
                        if(!EventQueue.queue(c,eventId,kind,occurred,st.subId,false,payload,metadata))continue;
                        didChange=true;
                    }
                    boolean terminal=decision==PendingSmsPolicy.Decision.DELIVERED
                        ||decision==PendingSmsPolicy.Decision.FAILED_SEND
                        ||decision==PendingSmsPolicy.Decision.FAILED_DELIVERY
                        ||decision==PendingSmsPolicy.Decision.FAILED_NOT_DISPATCHED
                        ||decision==PendingSmsPolicy.Decision.SENT_EXPIRED;
                    String currentState=store.commandState(id);
                    boolean stateAlready=state.equals(currentState)
                        ||( "sent".equals(state)&&"delivered".equals(currentState));
                    boolean ackAlready=store.isCommandAckConfirmed(id,state)||store.hasPendingCommandAck(id,state);
                    if(!stateAlready||(!ackAlready&&NodeCommandIdPolicy.mayQueueRelayAck(id))||terminal){
                        updateProviderStatus(c,st,state);
                        store.finishCommandAndQueueAck(id,state,ack);
                        didChange=true;
                    }
                    if(terminal){store.removePendingSms(id);didChange=true;}
                    if(didChange)changed++;
                }catch(Exception error){
                    String safe=id==null?"0":Integer.toHexString(id.hashCode());
                    AppLogger.e(c,"SmsReconcile","Pending SMS reconciliation deferred idHash="+safe,error);
                }
            }
        }
        if(changed>0)SyncJobService.scheduleNow(c);
        return changed;
    }

    private static void updateProviderStatus(Context c,LocalStore.PendingStatus st,String state){
        long pid=SmsStatusReceiver.providerId(st.providerUri);
        if(pid<0)return;
        ContentValues v=new ContentValues();
        v.put(Telephony.Sms.TYPE,"failed".equals(state)?Telephony.Sms.MESSAGE_TYPE_FAILED:Telephony.Sms.MESSAGE_TYPE_SENT);
        try{c.getContentResolver().update(Uri.parse(st.providerUri),v,null,null);}
        catch(SecurityException denied){AppLogger.w(c,"SmsReconcile","Provider write denied after SMS role changed");}
        catch(Exception ignored){}
    }
}
