package com.blackkcold.simhub

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ControllerOperationCoordinatorTest {
    private class MemoryStorage:ControllerOperationStorage {
        override val lock=Any()
        var value="{}"
        override fun read()=JSONObject(value)
        override fun write(value:JSONObject){this.value=value.toString()}
        fun contains(needle:String)=value.contains(needle)
    }
    private class FakeTransport:ControllerOperationTransport {
        val requests=mutableListOf<Triple<String,String,JSONObject?>>()
        val operationIds=mutableListOf<String?>()
        val elevations=mutableListOf<String>()
        var postFailure:ControllerOperationFailure?=null
        var getFailure:ControllerOperationFailure?=null
        var getResponder:(String)->JSONObject={id->
            JSONObject().put("v",1).put("operationId",id).put("type","device.rename")
                .put("state","succeeded").put("evidence",JSONObject().put("renamed",true))
        }
        override fun elevate(credential:String,totp:Boolean){elevations.add(credential)}
        override fun request(path:String,method:String,body:JSONObject?,operationId:String?):JSONObject {
            requests.add(Triple(path,method,body))
            operationIds.add(operationId)
            if(method=="GET"){
                getFailure?.let{throw it}
                val id=path.substringAfterLast('/')
                return getResponder(id)
            }
            postFailure?.let{throw it}
            return JSONObject().put("ok",true).put("operationId",operationId)
        }
    }
    private fun spec(requiresElevation:Boolean=false,body:JSONObject?=JSONObject().put("action","rename").put("name","Node"),
                     id:String="op-12345678")=ControllerOperationSpec(
        type="device.rename",subjectId="device-1",method="POST",
        path="/api/v1/devices/device-1/manage",body=body,operationId=id,
        requiresElevation=requiresElevation)
    private fun coordinator(storage:MemoryStorage,transport:FakeTransport,now:()->Long={1000L})=
        ControllerOperationCoordinator(ControllerOperationJournal(storage=storage,now=now),transport,now)
    private class MemoryJournalStorage:ControllerOperationStorage {
        override val lock=Any()
        var value="{}"
        override fun read()=JSONObject(value)
        override fun write(value:JSONObject){this.value=value.toString()}
    }

    @Test fun intentIsPersistedBeforeElevationAndPostWithoutCredentials(){
        val storage=MemoryStorage();val transport=FakeTransport()
        var sawIntentBeforeNetwork=false
        val coordinator0=ControllerOperationCoordinator(ControllerOperationJournal(storage=storage){1000L},
            object:ControllerOperationTransport{
                override fun elevate(credential:String,totp:Boolean){
                    sawIntentBeforeNetwork=storage.contains("op-12345678")
                    transport.elevate(credential,totp)
                }
                override fun request(path:String,method:String,body:JSONObject?,operationId:String?):JSONObject {
                    sawIntentBeforeNetwork=sawIntentBeforeNetwork&&storage.contains("\"localPhase\":\"submitting\"")
                    return transport.request(path,method,body,operationId)
                }
            }){1000L}
        val result=coordinator0.execute(spec(requiresElevation=true),credential="totp-secret-999",totp=true)
        assertTrue(sawIntentBeforeNetwork)
        assertEquals(1,transport.elevations.size)
        assertEquals("succeeded",result.getString("canonicalState"))
        assertEquals("observed",result.getString("localPhase"))
        assertEquals("op-12345678",result.optString("operationId"))
        assertTrue(result.getJSONObject("evidence").getBoolean("renamed"))
        assertEquals("op-12345678",transport.operationIds.first())
        assertFalse(storage.contains("totp-secret-999"))
        assertFalse(storage.contains("totp"))
    }

    @Test fun unauthorizedPostReconcilesByExactIdGetWithoutSecondPost(){
        val storage=MemoryStorage();val transport=FakeTransport()
        transport.postFailure=ControllerOperationFailure(401,"unauthorized","expired")
        transport.getResponder={id->JSONObject().put("operationId",id).put("type","device.rename")
            .put("state","succeeded").put("evidence",JSONObject().put("renamed",true))}
        val result=coordinator(storage,transport).execute(spec(requiresElevation=true),"credential-1")
        assertEquals(1,transport.requests.count{it.second=="POST"})
        assertEquals(1,transport.requests.count{it.second=="GET"})
        assertEquals("/api/v1/operations/op-12345678",transport.requests.last().first)
        assertNull(transport.operationIds.last())
        assertEquals("succeeded",result.getString("canonicalState"))
        assertEquals("observed",result.getString("localPhase"))
        assertEquals(1,transport.elevations.size)
    }

    @Test fun oldRelay404FallsBackToLocalOnlyEvidenceAndExplicitCloseOnly(){
        val storage=MemoryStorage();val transport=FakeTransport()
        transport.postFailure=ControllerOperationFailure(401,"unauthorized","expired")
        transport.getFailure=ControllerOperationFailure(404,"operation_not_found","not found")
        val coordinator=coordinator(storage,transport)
        val result=coordinator.execute(spec(requiresElevation=true),"credential-1")
        assertEquals(1,transport.requests.count{it.second=="POST"})
        assertTrue(result.getBoolean("localFallback"))
        assertEquals("uncertain",result.getString("localPhase"))
        assertEquals("acceptance_unknown",result.getString("localState"))
        assertEquals("",result.optString("canonicalState"))
        assertEquals("relay_operations_unavailable",result.getJSONObject("evidence").getString("reason"))
        // Reconciliation is GET-only and keeps the local record.
        val reconciled=coordinator.reconcile("op-12345678")
        assertEquals(1,transport.requests.count{it.second=="POST"})
        assertEquals("acceptance_unknown",reconciled.getString("localState"))
        try{coordinator.archive("op-12345678");fail("Unknown local record archived without acknowledgement")}
        catch(_:IllegalArgumentException){}
        assertTrue(coordinator.archive("op-12345678",acknowledgeUnresolved=true))
        assertNull(coordinator.find("op-12345678"))
    }

    @Test fun oldRelay404AfterSuccessfulPostUsesDirectResponseFallback(){
        val storage=MemoryStorage();val transport=FakeTransport()
        transport.getFailure=ControllerOperationFailure(404,"not_found","old relay")
        val result=coordinator(storage,transport).execute(spec())
        assertEquals("succeeded",result.getString("canonicalState"))
        assertEquals("observed",result.getString("localPhase"))
        assertTrue(result.getBoolean("localFallback"))
        assertEquals("relay_operations_unavailable",result.getJSONObject("evidence").getString("reason"))
    }

    @Test fun restartAndRetryAreGetFirstAndRequireFreshElevation(){
        val storage=MemoryStorage();val transport=FakeTransport()
        transport.postFailure=ControllerOperationFailure(401,"unauthorized","expired")
        transport.getFailure=ControllerOperationFailure(404,"operation_not_found","not found")
        val first=coordinator(storage,transport)
        first.execute(spec(requiresElevation=true),"credential-1")
        assertEquals(1,transport.requests.count{it.second=="POST"})
        // Restart: only GET reconciliation, no POST/elevation.
        val restarted=coordinator(storage,transport)
        restarted.reconcileOutstanding()
        assertEquals(1,transport.requests.count{it.second=="POST"})
        assertEquals(1,transport.elevations.size)
        // Explicit retry without a fresh factor is refused before POST.
        try{restarted.retry("op-12345678",null);fail("Retry without fresh step-up")}
        catch(_:SecurityException){}
        assertEquals(1,transport.requests.count{it.second=="POST"})
        // With fresh step-up, same exact operation ID/payload is retried; the
        // old Relay still 404s the journal lookup, so the 2xx response is the
        // local-only fallback evidence.
        transport.postFailure=null
        val retried=restarted.retry("op-12345678","fresh-factor")
        assertEquals("succeeded",retried.getString("canonicalState"))
        assertEquals(2,transport.requests.count{it.second=="POST"})
        assertEquals(2,transport.elevations.size)
        assertEquals("fresh-factor",transport.elevations.last())
        assertFalse(storage.contains("fresh-factor"))
        val posts=transport.requests.filter{it.second=="POST"}
        assertEquals(posts[0].first,posts[1].first)
        assertEquals(posts[0].third.toString(),posts[1].third.toString())
        assertEquals("op-12345678",transport.operationIds.filterNotNull().last())
    }

    @Test fun requestIdReuseWithDifferentPayloadIsRejectedAndSecretsAreSanitized(){
        val storage=MemoryStorage();val transport=FakeTransport()
        val coordinator=coordinator(storage,transport)
        coordinator.execute(spec(body=JSONObject().put("action","rename").put("name","A").put("totp","987654321")))
        assertFalse(storage.contains("987654321"))
        val nested=JSONObject().put("privateKey","secret-private").put("action","rename")
            .put("nested",JSONObject().put("vaultKey","secret-vault").put("wrappedKey","secret-wrap").put("name","keep"))
            .put("list",JSONArray().put(JSONObject().put("pairKey","secret-pair").put("label","ok")))
        val clean=ControllerOperationRules.sanitizeRequestBody(nested)!!
        assertFalse(clean.has("privateKey"));assertTrue(clean.has("nested"))
        val child=clean.getJSONObject("nested")
        assertFalse(child.has("vaultKey"));assertFalse(child.has("wrappedKey"));assertEquals("keep",child.getString("name"))
        val item=clean.getJSONArray("list").getJSONObject(0)
        assertFalse(item.has("pairKey"));assertEquals("ok",item.getString("label"))
        try{
            coordinator.execute(spec(body=JSONObject().put("action","rename").put("name","B")))
            fail("Same operation ID reused with different payload")
        }catch(_:SecurityException){}
        assertEquals(1,transport.requests.count{it.second=="POST"})
    }

    @Test fun controllerSelfRevokeUsesDirectSuccessWithoutUnauthorizedJourneyGet(){
        val storage=MemoryStorage();val transport=FakeTransport()
        transport.getFailure=ControllerOperationFailure(401,"unauthorized","session revoked")
        val spec=ControllerOperationSpec(type="controller.revoke",subjectKind="controller",subjectId="controller-1",
            method="POST",path="/api/v1/controllers/revoke",body=JSONObject().put("controllerId","controller-1"),
            operationId="op-revoke-1234")
        val result=coordinator(storage,transport).execute(spec,"credential-1")
        assertEquals(1,transport.requests.count{it.second=="POST"})
        assertEquals(0,transport.requests.count{it.second=="GET"})
        assertEquals("succeeded",result.getString("canonicalState"))
        assertEquals("observed",result.getString("localPhase"))
        assertFalse(result.getBoolean("localFallback"))
    }

    @Test fun explicitAcknowledgeClosesCanonicalOutcomeUnknownButNeverEvictsSilently(){
        val storage=MemoryStorage();val transport=FakeTransport()
        transport.getResponder={id->JSONObject().put("operationId",id).put("type","device.rename")
            .put("state","outcome_unknown").put("evidence",JSONObject().put("reason","dispatch_unknown"))}
        val coordinator=coordinator(storage,transport)
        val result=coordinator.execute(spec())
        assertEquals("outcome_unknown",result.getString("canonicalState"))
        assertFalse(ControllerOperationRules.canArchive(result))
        assertTrue(ControllerOperationRules.canArchive(result,acknowledgeUnresolved=true))
        try{coordinator.archive("op-12345678");fail("Unknown operation archived without explicit confirmation")}
        catch(_:IllegalArgumentException){}
        assertTrue(coordinator.archive("op-12345678",acknowledgeUnresolved=true))
        assertNull(coordinator.find("op-12345678"))
    }

    @Test fun observedSentIsArchivableAndJournalEvictsOnlyResolvedRows(){
        val storage=MemoryStorage();val transport=FakeTransport()
        val coordinator=coordinator(storage,transport)
        transport.getResponder={id->JSONObject().put("operationId",id).put("type","device.rename")
            .put("state","sent").put("evidence",JSONObject().put("reason","synthetic"))}
        val result=coordinator.execute(spec())
        assertEquals("sent",result.getString("canonicalState"))
        assertEquals("pending",OperationContract.outcomeFor("sent"))
        assertTrue(ControllerOperationRules.canArchive(result))
        assertTrue(coordinator.archive("op-12345678"))
        // Fill the bound with resolved records, then prepare one new intent.
        transport.getResponder={id->JSONObject().put("operationId",id).put("type","device.rename")
            .put("state","succeeded").put("evidence",JSONObject().put("renamed",true))}
        val fill=MemoryStorage();val fillJournal=ControllerOperationJournal(storage=fill){1000L}
        for(i in 0 until ControllerOperationJournal.MAX_RECORDS){
            fillJournal.prepareOrReuse(spec(id="op-%08d".format(i)),1000L)
            fillJournal.update(JSONObject().put("operationId","op-%08d".format(i))
                .put("type","device.rename").put("subject",JSONObject().put("kind","device").put("id","device-1"))
                .put("localPhase","observed").put("canonicalState","succeeded")
                .put("evidence",JSONObject().put("renamed",true)).put("updatedAt",1000L))
        }
        val prepared=fillJournal.prepareOrReuse(spec(id="op-new-00000001"),1000L)
        assertNotNull(prepared)
        assertEquals(ControllerOperationJournal.MAX_RECORDS,fillJournal.list().size)
        assertNull(fillJournal.find("op-00000000"))
    }

    @Test fun factsProvideExactIdEvidenceSummaryAndNextAction(){
        val record=JSONObject().put("operationId","exact-operation-id-1234").put("type","privacy.sms_purge")
            .put("canonicalState","succeeded").put("localPhase","observed")
            .put("evidence",JSONObject().put("deletedCount",4).put("smsEpochAfter",3))
        assertEquals("privacy.sms_purge",record.getString("type"))
        assertTrue(ControllerOperationRules.evidenceSummary(record).contains("4"))
        assertTrue(ControllerOperationRules.summary(record).contains("epoch 3"))
        assertEquals("exact-operation-id-1234",ControllerOperationRules.operationId(record))
        assertEquals("archive",ControllerOperationRules.nextAction(record))
        val pending=JSONObject(record.toString()).put("canonicalState","queued")
        assertEquals("check_status",ControllerOperationRules.nextAction(pending))
    }
}
