package com.blackkcold.simhub

import android.content.Context
import com.blackkcold.simhub.p2p.*
import org.json.JSONObject

/** Shared entry for either workspace. Routing never creates an authorization. */
object PeerHubGateway {
    /** Persist one payload/expiry before either carrier; uncertain replies retain that payload. */
    fun send(c:Context,peerId:String,id:String,draft:JSONObject):JSONObject {
        val store=PeerStore.get(c)
        val prepared=synchronized(store){
            var row=store.outbound(peerId,id)
            if(row==null){store.queueOutbound(peerId,id,draft);row=store.outbound(peerId,id)}
            row?:throw IllegalStateException("peer_outbox_missing")
        }
        if(prepared.optString("state")=="expired"){
            // Reuse one query identity on every retry and after process death.
            // An asynchronous RelayLite response can then be recovered from
            // its encrypted cache, instead of accumulating new status queries.
            val queryId=java.util.UUID.nameUUIDFromBytes(
                "simhub-status-v1|$peerId|$id".toByteArray(Charsets.UTF_8)).toString()
            val status=request(c,peerId,queryId,JSONObject()
                .put("action","command.status").put("commandId",id))
            val mergedStatus=mergeLocalReceipt(store,peerId,id,status)
            val mergedResolved=mergedStatus.optString("commandId")==id &&
                mergedStatus.optString("state") in listOf("submitted","sent","succeeded","failed","rejected","expired","delivered") &&
                !status.optBoolean("relayAccepted") && !status.optBoolean("relayRejected")
            if(!mergedResolved)return JSONObject().put("state","indeterminate")
                .put("reason","expired_dispatch_unconfirmed")
                .put("statusQuery",mergedStatus.optString("state","unknown"))
            store.clearOutbound(peerId,id)
            return mergedStatus
        }
        val payload=prepared.getJSONObject("request")
        for(field in listOf("action","to","body","channelId","channelRevision"))if(payload.optString(field)!=draft.optString(field))throw SecurityException("peer_request_id_reused")
        val result=request(c,peerId,id,payload)
        val merged=mergeLocalReceipt(store,peerId,id,result)
        if(merged.optString("state") in listOf("submitted","sent","succeeded","failed","rejected","expired","delivered"))store.clearOutbound(peerId,id)
        return merged
    }
    private fun mergeLocalReceipt(store:PeerStore,peerId:String,id:String,result:JSONObject):JSONObject {
        val merged=try{store.reconcileReceipt(peerId,id)}catch(_:Exception){null}?:return result
        val current=result.optString("state")
        val next=merged.optString("state")
        if(!OperationContract.isCanonical(next))return result
        val advance=if(OperationContract.isCanonical(current)){
            OperationContract.transitionDisposition(current,next)=="accepted"
        }else true
        if(!advance)return if(current==next)JSONObject(result.toString()).put("receiptState",next) else result
        val out=JSONObject(result.toString())
        out.put("state",next).put("receiptState",next)
        if(merged.has("reason"))out.put("reason",merged.optString("reason"))
        if(merged.has("commandId"))out.put("commandId",merged.optString("commandId"))
        return out
    }
    fun request(c:Context,peerId:String,id:String,request:JSONObject,preferRelay:Boolean=true,allowOffline:Boolean=true):JSONObject {
        val store=PeerStore.get(c);val p=store.peer(peerId);val coordinator=ConnectionCoordinator(store)
        if(preferRelay){
            // A P2P request must never silently associate an existing Relay enrollment.
            // The user explicitly binds the independently authorized Relay from device settings.
            PeerRelayTransport.configured(c,store.peer(peerId))?.let{coordinator.relay(it)}
        }
        // Center-assisted signaling is its own authorization. The retired public
        // discovery flag never enables it, and a missing trusted description or an
        // untrusted origin simply creates no route.
        if(p.optBoolean("signalingConsent")){
            try{
                PeerCenterConnector.ensure(c.applicationContext,peerId)
                PeerCenterConnector.active(peerId)?.let{coordinator.internet(it)}
            }catch(_:Exception){}
        }
        if(allowOffline)RelayLiteTransport.configured(c,store,p)?.let{coordinator.relayLite(it)}
        return coordinator.request(peerId,id,request)
    }
    fun linked(c:Context,origin:String):List<JSONObject>{
        val rows=PeerStore.get(c).list()
        return (0 until rows.length()).map{rows.getJSONObject(it)}.filter{
            it.optString("localRole")=="CONTROLLER"&&it.optString("pairState")!="REVOKED"&&it.optBoolean("relayConfigured")&&it.optString("relayOrigin")==origin
        }
    }
}
