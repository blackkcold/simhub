package com.blackkcold.simhub;

import android.app.PendingIntent;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.provider.Telephony;
import android.telephony.SmsManager;
import org.json.JSONObject;
import java.util.ArrayList;
import java.util.regex.Pattern;

public final class SmsSender {
    private static final Pattern DEST=Pattern.compile("^\\+?[0-9 ()-]{3,40}$");
    public static void send(Context c,String commandId,int subId,String to,String body)throws Exception{
        SmsSendPolicy.requireCanSend(c);
        if(to==null||!DEST.matcher(to).matches())throw new IllegalArgumentException("Invalid destination");
        if(body==null||body.isBlank()||body.length()>4000)throw new IllegalArgumentException("Invalid SMS body");
        SmsManager sms=managerForSubscription(c,subId);
        ArrayList<String> parts=sms.divideMessage(body);if(parts.isEmpty())parts.add(body);
        long ts=System.currentTimeMillis()/1000;
        // Only the default handler can modify SMS Provider. In companion mode,
        // SmsManager itself sends the message and Android persists the sent row.
        android.app.role.RoleManager role=c.getSystemService(android.app.role.RoleManager.class);
        boolean defaultHandler=role!=null && role.isRoleHeld(android.app.role.RoleManager.ROLE_SMS);
        synchronized(NodeSideEffectLock.LOCK){
            LocalStore store=LocalStore.get(c);
            ChannelIdentity.Channel channel=ChannelIdentity.forSubscription(c,subId);
            JSONObject eventPayload=new JSONObject().put("direction","out").put("recipient",to).put("body",body).put("occurredAt",ts).put("subscriptionId",subId).put("commandId",commandId);
            if(channel!=null)eventPayload.put("channelId",channel.channelId).put("channelRevision",channel.revision);
            Uri provider=null;
            long providerId=-1;
            try{
                JSONObject localCipher=PendingSmsCrypto.encrypt(c,eventPayload);
                // Durable pre-dispatch staging record precedes any Provider OUTBOX insert.
                store.beginPendingSms(commandId,"",parts.size(),localCipher,subId);
                if(defaultHandler){
                    ContentValues v=new ContentValues();v.put(Telephony.Sms.ADDRESS,to);v.put(Telephony.Sms.BODY,body);v.put(Telephony.Sms.DATE,System.currentTimeMillis());v.put(Telephony.Sms.TYPE,Telephony.Sms.MESSAGE_TYPE_OUTBOX);v.put(Telephony.Sms.READ,1);v.put(Telephony.Sms.SUBSCRIPTION_ID,subId);
                    provider=c.getContentResolver().insert(Telephony.Sms.Outbox.CONTENT_URI,v);
                    if(provider==null)throw new IllegalStateException("Unable to write SMS provider");
                    providerId=ContentUris.parseId(provider);
                    eventPayload.put("providerId",providerId);
                    localCipher=PendingSmsCrypto.encrypt(c,eventPayload);
                    store.markPendingProviderInserted(commandId,provider.toString(),localCipher);
                }
                ArrayList<PendingIntent> sent=new ArrayList<>(),delivered=new ArrayList<>();
                for(int i=0;i<parts.size();i++){sent.add(pi(c,SmsStatusReceiver.ACTION_SENT,commandId,i));delivered.add(pi(c,SmsStatusReceiver.ACTION_DELIVERED,commandId,i));}
                // Durable marker before the radio side effect: a crash afterwards
                // means the modem outcome is uncertain, never silently retried.
                store.markPendingDispatchStarted(commandId);
                if(parts.size()==1)sms.sendTextMessage(to,null,body,sent.get(0),delivered.get(0));
                else sms.sendMultipartTextMessage(to,null,parts,sent,delivered);
                AppLogger.i(c,"SmsSender","SMS submitted subscription="+subId+" parts="+parts.size());
            }catch(Exception e){
                if(provider!=null){
                    ContentValues fail=new ContentValues();fail.put(Telephony.Sms.TYPE,Telephony.Sms.MESSAGE_TYPE_FAILED);
                    try{c.getContentResolver().update(provider,fail,null,null);}
                    catch(SecurityException denied){AppLogger.w(c,"SmsSender","SMS provider update denied after role change");}
                    catch(Exception ignored){}
                }
                EventQueue.queue(c,providerId>=0?"sms-provider-"+providerId+"-failed":"sms-command-"+commandId+"-failed","sms.failed",System.currentTimeMillis()/1000,subId,false,eventPayload,new JSONObject().put("stage","submit"));
                store.removePendingSms(commandId);
                AppLogger.e(c,"SmsSender","SMS submission failed subscription="+subId+" parts="+parts.size(),e);
                throw e;
            }
        }
    }
    @SuppressWarnings("deprecation")
    static SmsManager managerForSubscription(Context c,int subId){
        if(Build.VERSION.SDK_INT>=31){
            SmsManager base=c.getSystemService(SmsManager.class);
            if(base==null)throw new IllegalStateException("SMS service unavailable");
            return base.createForSubscriptionId(subId);
        }
        return SmsManager.getSmsManagerForSubscriptionId(subId);
    }
    private static PendingIntent pi(Context c,String action,String commandId,int partIndex){
        // Extras are NOT part of PendingIntent identity. Give each command,
        // callback kind and multipart segment a unique explicit URI, avoiding
        // hash collisions between unrelated sends.
        Intent i=new Intent(c,SmsStatusReceiver.class).setAction(action)
            .setData(new Uri.Builder().scheme("simhub-sms").authority("status")
                .appendPath(action).appendPath(commandId)
                .appendPath(Integer.toString(partIndex)).build())
            .putExtra("command_id",commandId).putExtra("part_index",partIndex);
        // The telephony stack must add the delivery status-report PDU. The
        // SENT callback never needs fill-in data and stays immutable.
        boolean delivery=SmsStatusReceiver.ACTION_DELIVERED.equals(action);
        // Before Android 12, omitting FLAG_IMMUTABLE keeps the delivery
        // PendingIntent mutable so Telephony can add the status-report PDU.
        // On API 31+ mutability must be declared explicitly.
        int flags=PendingIntent.FLAG_UPDATE_CURRENT;
        if(delivery){
            if(Build.VERSION.SDK_INT>=31)flags|=PendingIntent.FLAG_MUTABLE;
        }else{
            flags|=PendingIntent.FLAG_IMMUTABLE;
        }
        return PendingIntent.getBroadcast(c,0,i,flags);
    }
    private SmsSender(){}
}
