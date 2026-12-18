package com.blackkcold.simhub;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class CommandStatusInstrumentedTest {
    @Test public void concurrentCallbacksKeepTerminalStateAndReceipt()throws Exception{
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        LocalStore store=LocalStore.get(c);
        String id="receipt-test-"+UUID.randomUUID();
        ExecutorService threads=Executors.newFixedThreadPool(3);
        try{
            assertTrue(store.claimCommand(id,"sms.send"));
            CountDownLatch start=new CountDownLatch(1);
            Future<?> a=threads.submit(()->{try{start.await();store.finishCommandAndQueueAck(id,"submitted",new JSONObject());}catch(Exception e){throw new RuntimeException(e);}});
            Future<?> b=threads.submit(()->{try{start.await();store.finishCommandAndQueueAck(id,"sent",new JSONObject());}catch(Exception e){throw new RuntimeException(e);}});
            Future<?> d=threads.submit(()->{try{start.await();store.finishCommandAndQueueAck(id,"delivered",new JSONObject());}catch(Exception e){throw new RuntimeException(e);}});
            start.countDown();a.get(10,TimeUnit.SECONDS);b.get(10,TimeUnit.SECONDS);d.get(10,TimeUnit.SECONDS);
            assertEquals("delivered",store.commandState(id));
            JSONArray found=new JSONArray();
            for(JSONObject ack:store.pendingCommandAcks(100))if(id.equals(ack.optString("commandId")))found.put(ack);
            assertEquals(1,found.length());assertEquals("delivered",found.getJSONObject(0).getString("state"));
            store.finishCommandAndQueueAck(id,"submitted",new JSONObject());
            assertEquals("delivered",store.commandState(id));
        }finally{
            threads.shutdownNow();
            store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
            store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
        }
    }
    @Test public void localAndPeerCommandsNeverQueueRelayAcks()throws Exception{
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        LocalStore store=LocalStore.get(c);
        String suffix=UUID.randomUUID().toString();
        String[] ids={"local-"+suffix,"respond-"+suffix,"p2p-"+suffix};
        try{
            for(String id:ids){
                assertTrue(store.claimCommand(id,"sms.send"));
                store.finishCommandAndQueueAck(id,"failed",new JSONObject());
                assertEquals("failed",store.commandState(id));
            }
            for(JSONObject ack:store.pendingCommandAcks(500)){
                String id=ack.optString("commandId");
                assertNotEquals(ids[0],id);assertNotEquals(ids[1],id);assertNotEquals(ids[2],id);
            }
        }finally{
            for(String id:ids){
                store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
                store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
            }
        }
    }
    @Test public void ackConfirmationPreventsRequeueButAllowsNextState()throws Exception{
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        LocalStore store=LocalStore.get(c);
        String id="ack-confirm-"+UUID.randomUUID();
        try{
            assertTrue(store.claimCommand(id,"sms.send"));
            store.finishCommandAndQueueAck(id,"sent",new JSONObject());
            store.markCommandAckSent(id,"sent");
            assertTrue(store.isCommandAckConfirmed(id,"sent"));
            store.finishCommandAndQueueAck(id,"sent",new JSONObject());
            boolean found=false;for(JSONObject ack:store.pendingCommandAcks(500))if(id.equals(ack.optString("commandId")))found=true;
            assertFalse(found);
            store.finishCommandAndQueueAck(id,"delivered",new JSONObject());
            assertEquals("delivered",store.commandState(id));
            boolean delivered=false;for(JSONObject ack:store.pendingCommandAcks(500))
                if(id.equals(ack.optString("commandId"))&&"delivered".equals(ack.optString("state")))delivered=true;
            assertTrue(delivered);
        }finally{
            store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
            store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
        }
    }
    @Test public void staleLocalPeerAndRelayClaimsAreSeparated()throws Exception{
        Context c=InstrumentationRegistry.getInstrumentation().getTargetContext();
        LocalStore store=LocalStore.get(c);
        String suffix=UUID.randomUUID().toString();
        String local="local-"+suffix,p2p="p2p-"+suffix,relay="relay-stale-"+suffix;
        try{
            for(String id:new String[]{local,p2p,relay}){
                assertTrue(store.claimCommand(id,"sms.send"));
                store.getWritableDatabase().execSQL("UPDATE processed_commands SET processed_at=1 WHERE id=?",new Object[]{id});
            }
            store.recoverStaleClaims(c);
            assertEquals("outcome_unknown",store.commandState(local));
            assertEquals("outcome_unknown",store.commandState(p2p));
            assertEquals("outcome_unknown",store.commandState(relay));
            boolean localAck=false,peerAck=false,relayAck=false;
            for(JSONObject ack:store.pendingCommandAcks(500)){
                String id=ack.optString("commandId");
                if(local.equals(id))localAck=true;
                if(p2p.equals(id))peerAck=true;
                if(relay.equals(id)){relayAck=true;assertEquals("outcome_unknown",ack.optString("state"));}
            }
            assertFalse(localAck);assertFalse(peerAck);assertTrue(relayAck);
        }finally{
            for(String id:new String[]{local,p2p,relay}){
                store.getWritableDatabase().delete("command_acks","command_id=?",new String[]{id});
                store.getWritableDatabase().delete("processed_commands","id=?",new String[]{id});
            }
        }
    }
}
