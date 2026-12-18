package com.blackkcold.simhub

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class ControllerSendDraft(
    val deviceId:String="",val channelId:String="",val channelRevision:Long=0,
    val recipient:String="",val message:String=""
){
    fun json()=JSONObject().put("deviceId",deviceId).put("channelId",channelId)
        .put("channelRevision",channelRevision).put("recipient",recipient).put("message",message)
    companion object {
        fun from(row:JSONObject?)=if(row==null)ControllerSendDraft() else ControllerSendDraft(
            row.optString("deviceId"),row.optString("channelId"),row.optLong("channelRevision"),
            row.optString("recipient").take(40),row.optString("message").take(4000))
    }
}

/** A changing display order must never change an already selected sending route. */
internal object ControllerSendTarget {
    fun channelId(row:JSONObject)=row.optString("id").ifBlank{row.optString("channelId")}
    fun revision(row:JSONObject)=row.optLong("revision",row.optLong("channelRevision",0))
    fun resolve(devices:List<JSONObject>,draft:ControllerSendDraft):Pair<JSONObject,JSONObject>? {
        val device=devices.firstOrNull{it.optString("id")==draft.deviceId&&ControllerNodePolicy.canSend(it)}?:return null
        val channels=ControllerNodePolicy.channels(device)
        for(i in 0 until channels.length()){
            val channel=channels.optJSONObject(i)?:continue
            if(channelId(channel)==draft.channelId&&revision(channel)==draft.channelRevision&&draft.channelRevision>0)
                return device to channel
        }
        return null
    }
}

internal interface ControllerSendStorage {
    val lock:Any
    fun read():JSONObject
    fun write(value:JSONObject)
}
internal interface ControllerSendTransport {
    fun encrypt(device:JSONObject,id:String,created:Long,expires:Long,payload:JSONObject):JSONObject
    fun status(deviceId:String,id:String):JSONObject?
    fun elevate(credential:String,totp:Boolean)
    fun post(deviceId:String,request:JSONObject):JSONObject
    fun freeze(device:JSONObject,id:String,created:Long,expires:Long,payload:JSONObject):JSONObject =
        JSONObject().put("commandId",id).put("idempotencyKey",id).put("type","sms.send")
            .put("createdAt",created).put("expiresAt",expires)
            .put("ciphertext",encrypt(device,id,created,expires,payload))
    fun statusIntent(intent:JSONObject):JSONObject?=status(intent.getString("deviceId"),intent.getString("id"))
    fun postIntent(intent:JSONObject):JSONObject=post(intent.getString("deviceId"),JSONObject(intent.getJSONObject("request").toString()))
    fun requiresElevation(intent:JSONObject):Boolean=true
}

/**
 * Local send journal contract. The existing "send-workspace" v:1 document and
 * its legacy `phase`/`state`/`error` fields stay readable and writable. New
 * local-only fields are kept separate from the canonical server state/evidence
 * defined by [OperationContract]; a local-only value is never promoted to a
 * canonical Relay state.
 */
internal object ControllerSendJournalFields {
    val ARCHIVABLE_CANONICAL=setOf("sent","delivered","succeeded","failed","rejected","expired")
    fun canonicalState(row:JSONObject):String? {
        val explicit=row.optString("canonicalState")
        if(OperationContract.isCanonical(explicit))return explicit
        // Read the legacy/old field name as well, but only when that record
        // was actually observed from an authoritative command receipt.
        val legacy=row.optString("state")
        val phase=row.optString("localPhase").ifBlank{row.optString("phase")}
        return if((row.optBoolean("observed")||phase=="observed")&&OperationContract.isCanonical(legacy))legacy else null
    }
    fun localPhase(row:JSONObject):String=
        row.optString("localPhase").ifBlank{row.optString("phase").ifBlank{"prepared"}}
    fun localState(row:JSONObject):String {
        val explicit=row.optString("localState")
        if(explicit.isNotBlank())return explicit
        if(canonicalState(row)!=null)return ""
        val legacy=row.optString("state")
        val phase=localPhase(row)
        if(legacy=="awaiting_receipt"&&(phase=="submitting"||phase=="uncertain"))return "acceptance_unknown"
        if(OperationContract.isLocalOnlyState(legacy)&&
            (OperationContract.LOCAL_STATES.contains(legacy)||phase!="observed"))return legacy
        return if(phase=="submitting"||phase=="uncertain")"acceptance_unknown" else "prepared"
    }
    fun localError(row:JSONObject):String=
        row.optString("localError").ifBlank{row.optString("error")}
    /** Read both old and new field layouts without rewriting the AAD or journal name. */
    fun normalize(source:JSONObject):JSONObject {
        val row=JSONObject(source.toString())
        val phase=localPhase(row)
        val canonical=canonicalState(row)
        val local=localState(row)
        val err=localError(row)
        row.put("localPhase",phase)
        if(canonical!=null)row.put("canonicalState",canonical) else row.remove("canonicalState")
        if(local.isNotBlank())row.put("localState",local) else row.remove("localState")
        if(err.isNotBlank())row.put("localError",err) else row.remove("localError")
        // Preserve legacy v1 mirrors for older builds and existing readers.
        row.put("phase",phase)
        row.put("state",canonical?:local)
        row.put("observed",canonical!=null)
        if(err.isNotBlank())row.put("error",err) else row.remove("error")
        return row
    }
}
internal fun JSONObject.syncSendState(localPhase:String,localState:String?,localError:String?,canonical:String?,updated:Long){
    put("localPhase",localPhase)
    if(localState.isNullOrBlank())remove("localState") else put("localState",localState)
    if(localError.isNullOrBlank())remove("localError") else put("localError",localError)
    if(canonical.isNullOrBlank()||!OperationContract.isCanonical(canonical)){
        remove("canonicalState")
    }else put("canonicalState",canonical)
    put("phase",localPhase)
    put("state",canonical?:localState?:localPhase)
    put("observed",!canonical.isNullOrBlank())
    if(localError.isNullOrBlank())remove("error") else put("error",localError)
    put("updatedAt",updated)
}

/** Immutable, encrypted send intents; only explicit user submission can replay a missing intent. */
internal class ControllerSendCoordinator(
    private val storage:ControllerSendStorage,
    private val transport:ControllerSendTransport,
    private val now:()->Long={System.currentTimeMillis()/1000}
){
    private fun entries(document:JSONObject):List<JSONObject>{
        val items=document.optJSONArray("intents")?:JSONArray()
        require(items.length()<=100){"Send journal exceeds its bound"}
        return (0 until items.length()).map{ControllerSendJournalFields.normalize(items.getJSONObject(it))}
    }
    fun draft():ControllerSendDraft=synchronized(storage.lock){ControllerSendDraft.from(storage.read().optJSONObject("draft"))}
    fun saveDraft(draft:ControllerSendDraft)=synchronized(storage.lock){
        val document=storage.read()
        if(document.optString("activeIntent").isEmpty()){
            document.put("v",1).put("draft",draft.json());storage.write(document)
        }
    }
    fun activeId():String=synchronized(storage.lock){storage.read().optString("activeIntent")}
    fun startDraft(draft:ControllerSendDraft=ControllerSendDraft())=synchronized(storage.lock){
        val document=storage.read();document.put("v",1).put("draft",draft.json()).remove("activeIntent");storage.write(document)
    }
    fun open(id:String)=synchronized(storage.lock){
        val document=storage.read();val intent=entries(document).firstOrNull{it.optString("id")==id}
            ?:throw IllegalArgumentException("Send intent unavailable")
        document.put("activeIntent",id).put("draft",intent.getJSONObject("draft"));storage.write(document)
    }
    fun list():List<JSONObject> = synchronized(storage.lock){entries(storage.read()).asReversed()}
    fun find(id:String):JSONObject?=synchronized(storage.lock){entries(storage.read()).firstOrNull{it.optString("id")==id}}
    fun canArchive(id:String,acknowledgeUnresolved:Boolean=false):Boolean=find(id)?.let{canArchive(it,acknowledgeUnresolved)}?:false
    fun canArchive(intent:JSONObject,acknowledgeUnresolved:Boolean=false):Boolean {
        val row=ControllerSendJournalFields.normalize(intent)
        val canonical=ControllerSendJournalFields.canonicalState(row)
        if(canonical!=null&&canonical in ControllerSendJournalFields.ARCHIVABLE_CANONICAL)return true
        if(acknowledgeUnresolved&&canonical=="outcome_unknown")return true
        return ControllerSendJournalFields.localState(row)=="expired_unconfirmed"
    }
    /**
     * Explicit local-only close/archive. Never calls the transport and never
     * resends. Pending/unknown observed intents must be resolved (or reach their
     * explicit expired_unconfirmed state) before their record can be removed.
     */
    fun archive(id:String,acknowledgeUnresolved:Boolean=false):Boolean=synchronized(storage.lock){
        val document=storage.read();val all=entries(document).toMutableList()
        val index=all.indexOfFirst{it.optString("id")==id}
        if(index<0)return@synchronized false
        val row=all[index]
        require(canArchive(row,acknowledgeUnresolved)){"Resolve this send before removing its local record"}
        all.removeAt(index)
        document.put("v",1).put("intents",JSONArray(all))
        if(document.optString("activeIntent")==id){
            document.remove("activeIntent")
            // Do not keep an archived frozen message as an easy accidental resend.
            document.remove("draft")
        }
        storage.write(document)
        true
    }
    fun close(id:String):Boolean=archive(id)
    private fun save(intent:JSONObject,activate:Boolean=false){
        val normalized=ControllerSendJournalFields.normalize(intent)
        val document=storage.read();val all=entries(document).toMutableList()
        val index=all.indexOfFirst{it.optString("id")==normalized.getString("id")}
        if(index>=0)all[index]=normalized else{
            while(all.size>=100){
                val removable=all.indexOfFirst{canArchive(it)}
                require(removable>=0){"发送中心已达到 100 条未完成任务上限，请先核实任务状态"}
                all.removeAt(removable)
            }
            all.add(normalized)
        }
        document.put("v",1).put("intents",JSONArray(all))
        if(activate)document.put("activeIntent",normalized.getString("id")).put("draft",normalized.getJSONObject("draft"))
        storage.write(document)
    }
    fun prepare(devices:List<JSONObject>,draft:ControllerSendDraft):JSONObject=synchronized(storage.lock){
        require(draft.recipient.trim().matches(Regex("^\\+?[0-9 ()-]{3,40}$"))){"Invalid recipient"}
        require(draft.message.isNotBlank()&&draft.message.length<=4000){"Invalid SMS body"}
        val (device,_)=ControllerSendTarget.resolve(devices,draft)?:throw IllegalStateException("所选节点或 SIM 已不可用，请重新核对；未改用其他 SIM")
        val id=UUID.randomUUID().toString();val created=now();val expiryLimit=created+1200
        val payload=JSONObject().put("v",2).put("action","sms.send").put("commandId",id)
            .put("issuedAt",created).put("expiresAt",expiryLimit).put("channelId",draft.channelId)
            .put("channelRevision",draft.channelRevision).put("to",draft.recipient.trim()).put("body",draft.message)
        val request=transport.freeze(device,id,created,expiryLimit,payload)
        val expires=request.getLong("expiresAt")
        require(expires>created&&expires<=expiryLimit){"Invalid frozen transport expiry"}
        require(request.getString("commandId")==id){"Frozen command identity mismatch"}
        val intent=JSONObject().put("id",id).put("deviceId",draft.deviceId).put("deviceName",device.optString("name"))
            .put("draft",draft.json()).put("request",request).put("createdAt",created).put("expiresAt",expires)
            .put("localPhase","prepared").put("localState","prepared").put("observed",false)
            .put("phase","prepared").put("state","prepared").put("updatedAt",created)
        require(storage.read().optString("activeIntent").isEmpty()){"请先查看已有发送任务；新任务需单独创建"}
        save(intent,true) // Must finish durably before any authentication / POST side effect.
        return ControllerSendJournalFields.normalize(intent)
    }
    fun submit(id:String,credential:String="",totp:Boolean=true):JSONObject=synchronized(storage.lock){
        reconcile(id,true,credential,totp)
    }
    fun refresh(id:String):JSONObject=synchronized(storage.lock){reconcile(id,false,"",true)}
    fun observe(commands:List<JSONObject>)=synchronized(storage.lock){
        val document=storage.read();val all=entries(document);var changed=false
        for(intent in all){
            if(intent.optJSONObject("request")?.optString("transport")=="peer")continue
            val command=commands.firstOrNull{it.optString("commandId")==intent.optString("id")&&
                it.optString("deviceId")==intent.optString("deviceId")&&it.optString("type")=="sms.send"}?:continue
            applyObserved(intent,command)
            changed=true
        }
        if(changed){document.put("v",1).put("intents",JSONArray(all));storage.write(document)}
    }
    private fun observedState(intent:JSONObject,incomingRaw:String):String {
        val incoming=OperationContract.canonicalForNodeClaim(incomingRaw)
        val existing=ControllerSendJournalFields.canonicalState(intent)
        if(existing!=null&&OperationContract.isCanonical(existing)){
            val disposition=OperationContract.transitionDisposition(existing,incoming)
            if(disposition=="ignored")return existing
        }
        return incoming
    }
    private fun applyObserved(intent:JSONObject,command:JSONObject){
        val canonical=observedState(intent,command.optString("state","outcome_unknown"))
        val localState=if(OperationContract.outcomeFor(canonical)=="pending")"awaiting_receipt" else ""
        intent.put("result",command.optJSONObject("result")?:JSONObject())
        intent.syncSendState("observed",localState,null,canonical,now())
    }
    private fun reconcile(id:String,allowPost:Boolean,credential:String,totp:Boolean):JSONObject{
        val intent=find(id)?:throw IllegalArgumentException("Send intent unavailable")
        val deviceId=intent.getString("deviceId")
        val phase=ControllerSendJournalFields.localPhase(intent)
        val existing=ControllerSendJournalFields.canonicalState(intent)
        if(phase!="prepared"||!allowPost){
            // Generic 404/network errors must throw; only exact command_not_found
            // is a missing record. A previously observed acceptance stays final.
            val command=transport.statusIntent(intent)
            if(command!=null){
                if(command.optString("commandId")!=id||command.optString("deviceId")!=deviceId||command.optString("type")!="sms.send")
                    throw SecurityException("Command receipt identity mismatch")
                applyObserved(intent,command)
                save(intent);return ControllerSendJournalFields.normalize(intent)
            }
            if(existing!=null&&OperationContract.outcomeFor(existing) in setOf("success","failure") ){
                intent.syncSendState("observed",null,"receipt_unavailable",existing,now())
                save(intent);return ControllerSendJournalFields.normalize(intent)
            }
            if(existing!=null||!allowPost){
                val expired=now()>=intent.getLong("expiresAt")
                intent.syncSendState(if(existing!=null)"observed" else phase,
                    if(expired)"expired_unconfirmed" else ControllerSendJournalFields.localState(intent),
                    if(existing!=null)"receipt_unavailable" else if(expired)"original_request_expired" else "command_not_found",
                    existing,now())
                save(intent);return ControllerSendJournalFields.normalize(intent)
            }
        }
        if(now()>=intent.getLong("expiresAt")){
            val expiredPhase=if(existing!=null)"observed" else "uncertain"
            intent.syncSendState(expiredPhase,"expired_unconfirmed","original_request_expired",existing,now())
            save(intent);return ControllerSendJournalFields.normalize(intent)
        }
        // A retry of a previously submitted intent requires explicit credentials
        // from the caller; never reuse a stored credential (none is persisted).
        if(credential.isNotBlank()&&transport.requiresElevation(intent))transport.elevate(credential,totp)
        intent.syncSendState("submitting","acceptance_unknown",null,existing,now())
        save(intent) // Process death after this point is an uncertain result, never a new intent.
        try{
            val response=transport.postIntent(intent)
            if(response.optString("commandId")!=id)throw SecurityException("Command acknowledgement identity mismatch")
            applyObserved(intent,response)
            save(intent)
        }catch(error:Exception){
            val code=(error as? ControllerSecureClient.ApiFailure)?.code
            val localError=if(code!=null&&code in OperationContract.LOCAL_ERRORS)code else "submission_response_unknown"
            val expired=now()>=intent.getLong("expiresAt")
            intent.syncSendState("uncertain",if(expired)"expired_unconfirmed" else "acceptance_unknown",
                if(expired)"original_request_expired" else localError,existing,now())
            save(intent)
        }
        return ControllerSendJournalFields.normalize(intent)
    }
    companion object {
        const val JOURNAL_NAME="send-workspace"
        fun forClient(api:ControllerSecureClient)=ControllerSendCoordinator(
            object:ControllerSendStorage{
                override val lock=ControllerSecureClient.localJournalLock
                override fun read()=api.readLocalJournal(JOURNAL_NAME)
                override fun write(value:JSONObject)=api.writeLocalJournal(JOURNAL_NAME,value)
            },ControllerPeerSendTransport(api))
    }
}
