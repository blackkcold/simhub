package com.blackkcold.simhub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControllerSendCoordinatorTest {
    private class MemoryStore:ControllerSendStorage{
        override val lock=Any()
        var saved="{}"
        var rejectWrites=false
        override fun read()=JSONObject(saved)
        override fun write(value:JSONObject){if(rejectWrites)throw java.io.IOException("synthetic disk failure");saved=value.toString()}
    }
    private class Relay:ControllerSendTransport{
        val posts=mutableListOf<String>()
        var found:JSONObject?=null
        var loseResponse=false
        var lookups=0
        override fun encrypt(device:JSONObject,id:String,created:Long,expires:Long,payload:JSONObject)=
            JSONObject().put("v",2).put("iv","fixed-encrypted-envelope").put("ct",payload.toString())
        override fun status(deviceId:String,id:String):JSONObject?{lookups++;return found}
        override fun elevate(credential:String,totp:Boolean){}
        override fun post(deviceId:String,request:JSONObject):JSONObject{
            posts.add(request.toString())
            if(loseResponse)throw java.io.IOException("synthetic lost response")
            return JSONObject().put("commandId",request.getString("commandId")).put("state","queued")
        }
    }
    private fun node(id:String="a",revision:Long=1,online:Boolean=true)=JSONObject().put("id",id).put("name","Node $id")
        .put("online",online).put("nodeType","modem").put("state",JSONObject().put("smsOperational",true)
            .put("channels",JSONArray().put(JSONObject().put("id","sim-$id").put("revision",revision))))
    private fun draft()=ControllerSendDraft("a","sim-a",1,"+123456789","synthetic message")
    @Test fun lostResponseRecoversOriginalAcceptedCommandWithoutSecondPost(){
        val storage=MemoryStore();val relay=Relay();var now=1000L
        val first=ControllerSendCoordinator(storage,relay){now}
        val intent=first.prepare(listOf(node()),draft());val id=intent.getString("id")
        relay.loseResponse=true;assertEquals("uncertain",first.submit(id).getString("phase"))
        relay.found=JSONObject().put("commandId",id).put("deviceId","a").put("type","sms.send").put("state","submitted")
        val resumed=ControllerSendCoordinator(storage,relay){now}
        assertEquals(id,resumed.activeId());assertEquals(draft(),resumed.draft())
        assertEquals("submitted",resumed.submit(id).getString("state"));assertEquals(1,relay.posts.size)
    }
    @Test fun retryMissingUnexpiredIntentUsesByteIdenticalEnvelope(){
        val storage=MemoryStore();val relay=Relay();val coordinator=ControllerSendCoordinator(storage,relay){1000L}
        val id=coordinator.prepare(listOf(node()),draft()).getString("id")
        relay.loseResponse=true;coordinator.submit(id)
        relay.loseResponse=false;coordinator.submit(id)
        assertEquals(2,relay.posts.size);assertEquals(relay.posts[0],relay.posts[1]);assertEquals(1,relay.lookups)
    }
    @Test fun observedReceiptNeverReplaysEvenWhenHistoryWasDeleted(){
        val relay=Relay();val coordinator=ControllerSendCoordinator(MemoryStore(),relay){1000L}
        val id=coordinator.prepare(listOf(node()),draft()).getString("id")
        coordinator.submit(id);relay.found=null
        val result=coordinator.submit(id)
        assertEquals(1,relay.posts.size);assertTrue(result.getBoolean("observed"))
        assertEquals("receipt_unavailable",result.getString("error"))
    }
    @Test fun expiredUncertainIntentAndRefreshOnlyNeverPost(){
        val relay=Relay();var now=1000L;val coordinator=ControllerSendCoordinator(MemoryStore(),relay){now}
        val intent=coordinator.prepare(listOf(node()),draft());val id=intent.getString("id")
        coordinator.refresh(id);assertEquals(0,relay.posts.size)
        relay.loseResponse=true;coordinator.submit(id);now=intent.getLong("expiresAt")
        assertEquals("original_request_expired",coordinator.submit(id).getString("error"));assertEquals(1,relay.posts.size)
    }
    @Test fun failedJournalWriteCannotCauseNetworkSideEffect(){
        val storage=MemoryStore();val relay=Relay();val coordinator=ControllerSendCoordinator(storage,relay){1000L}
        val id=coordinator.prepare(listOf(node()),draft()).getString("id")
        storage.rejectWrites=true
        try{coordinator.submit(id);fail("Journal failure was ignored")}catch(_:java.io.IOException){}
        assertTrue(relay.posts.isEmpty())
    }
    @Test fun missingTargetAndChangedRevisionCannotSelectAnotherSim(){
        assertNotNull(ControllerSendTarget.resolve(listOf(node("b"),node("a")),draft()))
        assertNull(ControllerSendTarget.resolve(listOf(node("a",online=false),node("b")),draft()))
        assertNull(ControllerSendTarget.resolve(listOf(node("a",revision=2),node("b")),draft()))
    }
    @Test fun frozenIntentRequiresExplicitNewDraftAndLateDraftSaveCannotChangeIt(){
        val storage=MemoryStore();val relay=Relay();val coordinator=ControllerSendCoordinator(storage,relay){1000L}
        val id=coordinator.prepare(listOf(node()),draft()).getString("id")
        coordinator.saveDraft(draft().copy(message="changed"))
        assertEquals(draft(),coordinator.draft());assertEquals(id,coordinator.activeId())
        try{coordinator.prepare(listOf(node()),draft());fail("A frozen send was duplicated")}catch(_:IllegalArgumentException){}
        coordinator.startDraft();assertEquals("",coordinator.activeId());assertNotNull(coordinator.find(id))
    }

    @Test fun localPhasesAndCanonicalServerStatesStaySeparateInV1Journal(){
        val storage=MemoryStore();val relay=Relay().apply{found=null}
        val coordinator=ControllerSendCoordinator(storage,relay){1000L}
        val prepared=coordinator.prepare(listOf(node()),draft())
        val document=JSONObject(storage.saved)
        assertEquals(1,document.getInt("v"))
        val saved=document.getJSONArray("intents").getJSONObject(0)
        assertEquals("prepared",saved.getString("localPhase"))
        assertEquals("prepared",saved.getString("localState"))
        assertFalse(saved.has("canonicalState"))
        assertFalse(OperationContract.isCanonical(saved.getString("state")))
        assertTrue(OperationContract.isLocalOnlyState(saved.getString("state")))
        val observed=coordinator.submit(prepared.getString("id"))
        assertEquals("observed",observed.getString("localPhase"))
        assertEquals("awaiting_receipt",observed.getString("localState"))
        assertEquals("queued",observed.getString("canonicalState"))
        assertEquals("queued",observed.getString("state"))
        assertEquals("queued",ControllerSendFacts.state(observed))
        assertTrue(OperationContract.isCanonical(observed.getString("canonicalState")))
    }

    @Test fun legacyJournalFieldsAreReadAndNormalizedWithoutRenamingFormat(){
        val storage=MemoryStore()
        storage.saved=JSONObject().put("v",1).put("intents",JSONArray()
            .put(JSONObject().put("id","old-sent").put("deviceId","a").put("deviceName","Node a")
                .put("draft",draft().json()).put("createdAt",1).put("expiresAt",999)
                .put("phase","observed").put("state","sent").put("observed",true).put("updatedAt",2))
            .put(JSONObject().put("id","old-uncertain").put("deviceId","a").put("deviceName","Node a")
                .put("draft",draft().json()).put("createdAt",1).put("expiresAt",2)
                .put("phase","uncertain").put("state","awaiting_receipt").put("error","submission_response_unknown")
                .put("observed",false).put("updatedAt",2))).toString()
        val coordinator=ControllerSendCoordinator(storage,Relay()){10L}
        val sent=coordinator.find("old-sent")!!
        assertEquals("observed",sent.getString("localPhase"))
        assertEquals("sent",sent.getString("canonicalState"))
        assertTrue(coordinator.canArchive(sent));assertTrue(coordinator.archive("old-sent"))
        val uncertain=coordinator.find("old-uncertain")!!
        assertEquals("uncertain",uncertain.getString("localPhase"))
        assertEquals("acceptance_unknown",uncertain.getString("localState"))
        assertEquals("submission_response_unknown",uncertain.getString("localError"))
        assertFalse(uncertain.has("canonicalState"))
    }

    @Test fun observedSentIsArchivableAndEvictableAndUncertainExpiredHasExplicitClose(){
        val storage=MemoryStore();val relay=Relay();var now=1000L
        val coordinator=ControllerSendCoordinator(storage,relay){now}
        val id=coordinator.prepare(listOf(node()),draft()).getString("id")
        coordinator.submit(id)
        val queued=coordinator.find(id)!!
        assertFalse(coordinator.canArchive(queued))
        try{coordinator.archive(id);fail("Pending observed intent archived")}catch(_:IllegalArgumentException){}
        coordinator.observe(listOf(JSONObject().put("commandId",id).put("deviceId","a").put("type","sms.send").put("state","sent")))
        assertTrue(coordinator.canArchive(id));assertTrue(coordinator.archive(id))
        assertNull(coordinator.find(id));assertEquals("",coordinator.activeId());assertEquals(1,relay.posts.size)

        // Explicit expired/uncertain close path never performs another POST.
        coordinator.startDraft()
        val expired=coordinator.prepare(listOf(node()),draft());val expiredId=expired.getString("id")
        relay.loseResponse=true;coordinator.submit(expiredId)
        now=expired.getLong("expiresAt")
        val expiredResult=coordinator.refresh(expiredId)
        assertEquals("expired_unconfirmed",expiredResult.getString("localState"))
        assertNull(expiredResult.optString("canonicalState").ifBlank{null})
        assertEquals(2,relay.posts.size)
        assertTrue(coordinator.archive(expiredId))
        assertNull(coordinator.find(expiredId));assertEquals(2,relay.posts.size)

        // Journal bound can evict an observed sent record (already safe), not active work.
        val oldIntents=JSONArray()
        for(i in 0 until 100)oldIntents.put(JSONObject().put("id","sent-$i").put("deviceId","a")
            .put("deviceName","Node a").put("draft",draft().json()).put("createdAt",1).put("expiresAt",999999)
            .put("localPhase","observed").put("localState","awaiting_receipt").put("canonicalState","sent")
            .put("phase","observed").put("state","sent").put("observed",true).put("updatedAt",2))
        val bounded=MemoryStore()
        bounded.saved=JSONObject().put("v",1).put("intents",oldIntents).toString()
        val boundedCoordinator=ControllerSendCoordinator(bounded,Relay()){1000L}
        val fresh=boundedCoordinator.prepare(listOf(node()),draft())
        assertNotNull(boundedCoordinator.find(fresh.getString("id")))
        assertNull(boundedCoordinator.find("sent-0"))
        assertEquals(100,JSONObject(bounded.saved).getJSONArray("intents").length())
    }

    @Test fun observeCanonicalizesLocalOnlyNodeClaimAndNeverMarksUnrelatedCommand(){
        val storage=MemoryStore();val relay=Relay()
        val coordinator=ControllerSendCoordinator(storage,relay){1000L}
        val id=coordinator.prepare(listOf(node()),draft()).getString("id")
        coordinator.submit(id)
        coordinator.observe(listOf(JSONObject().put("commandId",id).put("deviceId","a").put("type","sms.send").put("state","claimed")))
        assertEquals("outcome_unknown",coordinator.find(id)!!.getString("canonicalState"))
        assertEquals("outcome_unknown",coordinator.find(id)!!.getString("state"))
        assertFalse(coordinator.canArchive(id))
        try{coordinator.archive(id);fail("Unknown send archived without explicit confirmation")}catch(_:IllegalArgumentException){}
        assertTrue(coordinator.canArchive(id,acknowledgeUnresolved=true))
        assertTrue(coordinator.archive(id,acknowledgeUnresolved=true))
        assertNull(coordinator.find(id))
        assertEquals(1,relay.posts.size)
    }
}
