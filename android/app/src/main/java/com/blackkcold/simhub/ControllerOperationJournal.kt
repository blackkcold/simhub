package com.blackkcold.simhub

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.net.URLEncoder
import java.util.UUID

/**
 * Result of one controller mutation transport call. Status/code are kept so
 * reconciliation never has to guess whether a 401/404 means "session expired",
 * "old Relay without an operation journal", or "operation not found".
 */
internal class ControllerOperationFailure(val status:Int,val code:String,message:String):java.io.IOException(message)

internal interface ControllerOperationTransport {
    fun request(path:String,method:String,body:JSONObject?,operationId:String?):JSONObject
    fun elevate(credential:String,totp:Boolean)
}

internal interface ControllerOperationStorage {
    val lock:Any
    fun read():JSONObject
    fun write(value:JSONObject)
}

/** Pure, JVM-testable mapping rules shared by the journal UI and coordinator. */
internal object ControllerOperationRules {
    private val ARCHIVABLE=setOf("sent","delivered","succeeded","failed","rejected","expired")
    private val FORBIDDEN_REQUEST_KEYS=setOf(
        "totp","admintoken","admin_token","token","password","secret","otp","credential",
        "sessiontoken","pairkey","privatekey","vaultkey","wrappedkey","providertoken"
    )
    private val TYPE_LABELS=mapOf(
        "sms.send" to ("短信发送" to "SMS send"),
        "sms.restore_history" to ("恢复历史短信" to "Restore SMS history"),
        "sms.sync_recent" to ("同步近期短信" to "Sync recent SMS"),
        "sms.sync_older" to ("同步更早短信" to "Sync older SMS"),
        "device.refresh_state" to ("刷新设备状态" to "Refresh node state"),
        "device.location_once" to ("一次性定位" to "One-time location"),
        "diagnostics.request" to ("设备诊断" to "Request diagnostics"),
        "device.reset" to ("重置节点" to "Reset node"),
        "device.reset_complete" to ("完成重置清理" to "Finish reset cleanup"),
        "device.revoke" to ("撤销节点" to "Revoke node"),
        "device.delete" to ("删除节点" to "Delete node"),
        "device.rename" to ("重命名节点" to "Rename node"),
        "device.token.rotate" to ("设备凭据轮换" to "Rotate device token"),
        "node_key.rotate" to ("节点密钥轮换" to "Rotate Node Key"),
        "privacy.sms_purge" to ("清除短信" to "Purge SMS"),
        "privacy.location_purge" to ("清除位置" to "Purge location"),
        "privacy.events_purge" to ("清理事件" to "Purge events"),
        "device.network_policy" to ("网络策略" to "Network policy"),
        "ota.install" to ("远程 OTA 安装" to "Remote OTA install"),
        "ota.cancel" to ("取消远程 OTA" to "Cancel remote OTA"),
        "controller.revoke" to ("撤销管理终端" to "Revoke controller")
    )
    private val STATE_LABELS=mapOf(
        "queued" to ("排队中" to "Queued"),"dispatched" to ("已派发" to "Dispatched"),
        "submitted" to ("已提交" to "Submitted"),"sent" to ("已发送" to "Sent"),
        "delivered" to ("已送达" to "Delivered"),"succeeded" to ("已完成" to "Succeeded"),
        "failed" to ("失败" to "Failed"),"rejected" to ("已拒绝" to "Rejected"),
        "expired" to ("已过期" to "Expired"),"outcome_unknown" to ("结果未知" to "Outcome unknown"),
        "prepared" to ("尚未提交" to "Not submitted"),
        "acceptance_unknown" to ("接收结果待核对" to "Acceptance unknown"),
        "awaiting_receipt" to ("等待回执" to "Awaiting receipt"),
        "expired_unconfirmed" to ("已过期，结果待核对" to "Expired; verify outcome"),
        "submitting" to ("提交中" to "Submitting"),"uncertain" to ("结果待确认" to "Uncertain"),
        "observed" to ("已核对" to "Observed")
    )

    fun canonicalJson(value:Any?):String=when(value){
        null,JSONObject.NULL->"null"
        is JSONObject->value.keys().asSequence().toList().sorted().joinToString(",","{","}"){key->
            JSONObject.quote(key)+":"+canonicalJson(value.opt(key))
        }
        is JSONArray->(0 until value.length()).joinToString(",","[","]"){canonicalJson(value.opt(it))}
        is String->JSONObject.quote(value)
        is Boolean,is Number->value.toString()
        else->JSONObject.quote(value.toString())
    }
    fun fingerprint(method:String,path:String,body:JSONObject?):String {
        val payload=JSONObject().put("method",method.uppercase()).put("path",path)
            .put("body",body?:JSONObject())
        return MessageDigest.getInstance("SHA-256")
            .digest(canonicalJson(payload).toByteArray(StandardCharsets.UTF_8))
            .joinToString(""){"%02x".format(it.toInt() and 255)}
    }
    /** Defense in depth: credentials must never enter the encrypted intent either. */
    fun sanitizeRequestBody(body:JSONObject?):JSONObject? {
        if(body==null)return null
        val out=JSONObject()
        val keys=body.keys()
        while(keys.hasNext()){
            val key=keys.next()
            val folded=key.lowercase()
            if(folded in FORBIDDEN_REQUEST_KEYS||folded.contains("password")||
                folded.contains("secret")||folded.contains("token")&&!folded.equals("tokenissuedat")&&
                !folded.equals("pendingtokenexpiresat"))
                continue
            val value=body.opt(key)
            when(value){
                is JSONObject->sanitizeRequestBody(value)?.let{out.put(key,it)}
                is JSONArray->{
                    val array=JSONArray()
                    for(i in 0 until value.length()){
                        val item=value.opt(i)
                        when(item){
                            is JSONObject->sanitizeRequestBody(item)?.let{array.put(it)}
                            is JSONArray->array.put(sanitizeArray(item))
                            else->array.put(item)
                        }
                    }
                    out.put(key,array)
                }
                else->out.put(key,value)
            }
        }
        return out
    }
    private fun sanitizeArray(value:JSONArray):JSONArray {
        val out=JSONArray()
        for(i in 0 until value.length()){
            when(val item=value.opt(i)){
                is JSONObject->sanitizeRequestBody(item)?.let{out.put(it)}
                is JSONArray->out.put(sanitizeArray(item))
                else->out.put(item)
            }
        }
        return out
    }
    fun evidenceMap(raw:JSONObject?):Map<String,Any> {
        val result=LinkedHashMap<String,Any>()
        if(raw==null)return result
        val iterator=raw.keys()
        while(iterator.hasNext()){
            val key=iterator.next()
            val value=raw.opt(key)
            when(value){
                is String,is Boolean,is Int,is Long,is Double,is Float,is Number->result[key]=value
                // Null/structured values are not accepted by the node contract.
                else->{}
            }
        }
        return result
    }
    private val FORBIDDEN_EVIDENCE_KEYS=setOf(
        "body","message","text","content","phone","phonenumber","recipient","to","sender",
        "address","otp","password","secret","token","sessiontoken","ciphertext","privatekey",
        "nodekey","vaultkey","wrappedkey","wrappedkeyjson","pendingwrappedkey","providertoken",
        "admintoken","totpsecret","pairkey","smsbody"
    )
    fun sanitizeEvidence(type:String,raw:JSONObject?):JSONObject {
        val cleaned=JSONObject()
        try {
            val filtered=LinkedHashMap<String,Any>()
            for((rawKey,value) in evidenceMap(raw)){
                val key=rawKey.lowercase()
                if(key in FORBIDDEN_EVIDENCE_KEYS||key.contains("password")||key.contains("secret")||
                    key.contains("ciphertext")||key.contains("privatekey"))continue
                filtered[rawKey]=value
            }
            val sanitized=OperationContract.sanitizeEvidence(type,filtered)
            for((key,value) in sanitized){
                if(value==null)continue
                when(value){
                    is String,is Boolean,is Int,is Long,is Double,is Number->cleaned.put(key,value)
                    else->{}
                }
            }
        }catch(_:IllegalArgumentException){
            return JSONObject().put("reason","invalid_evidence_dropped")
        }
        return cleaned
    }
    fun inferredState(response:JSONObject):String {
        val operation=response.optJSONObject("operation")
        if(operation!=null&&OperationContract.isCanonical(operation.optString("state")))return operation.getString("state")
        val direct=response.optString("state")
        if(OperationContract.isCanonical(direct))return direct
        if(response.optString("status")=="reset_pending")return "queued"
        if(response.optBoolean("accepted",false))return "queued"
        if(response.has("ok"))return if(response.optBoolean("ok",true))"succeeded" else "failed"
        return "succeeded"
    }
    fun responseEvidence(response:JSONObject):JSONObject {
        val source=response.optJSONObject("operation")?.optJSONObject("evidence")?:JSONObject()
        val out=JSONObject(source.toString())
        if(!out.has("reason")&&!out.has("deletedCount")){
            if(response.has("deleted"))out.put("deletedCount",response.optInt("deleted",0))
            if(response.has("sharedDeleted"))out.put("sharedDeleted",response.optInt("sharedDeleted",0))
            if(response.has("cancelledCommands"))out.put("cancelledCommands",response.optInt("cancelledCommands",0))
            if(response.has("purgedBefore"))out.put("purgedAt",response.optLong("purgedBefore",0))
            if(response.has("smsEpoch"))out.put("smsEpochAfter",response.optInt("smsEpoch",0))
            if(response.optString("status").isNotBlank())out.put("reason",response.optString("status").take(160))
            if(response.optBoolean("deviceMayBeOffline",false))out.put("deviceMayBeOffline",true)
        }
        return out
    }
    fun typeLabel(type:String,zh:Boolean=true):String {
        val pair=TYPE_LABELS[type]
        return if(pair!=null)if(zh)pair.first else pair.second else type
    }
    fun stateLabel(state:String,zh:Boolean=true):String {
        val pair=STATE_LABELS[state]
        return if(pair!=null)if(zh)pair.first else pair.second else state
    }
    fun tone(state:String):String=when(state){
        "succeeded","delivered"->"good"
        "failed","rejected","expired"->"danger"
        "outcome_unknown","expired_unconfirmed","acceptance_unknown","uncertain"->"warn"
        "queued","dispatched","submitted","sent","prepared","submitting","awaiting_receipt"->"pending"
        else->"neutral"
    }
    fun effectiveState(record:JSONObject):String {
        val canonical=record.optString("canonicalState")
        if(OperationContract.isCanonical(canonical))return canonical
        val localState=record.optString("localState")
        if(localState.isNotBlank())return localState
        return record.optString("localPhase").ifBlank{"prepared"}
    }
    fun isObservedTerminal(record:JSONObject):Boolean {
        val canonical=record.optString("canonicalState")
        return OperationContract.isCanonical(canonical)&&canonical in ARCHIVABLE
    }
    fun canArchive(record:JSONObject,acknowledgeUnresolved:Boolean=false):Boolean {
        if(isObservedTerminal(record))return true
        if(record.optString("localState")=="expired_unconfirmed")return true
        if(acknowledgeUnresolved){
            if(record.optString("canonicalState")=="outcome_unknown")return true
            val phase=record.optString("localPhase")
            return record.optBoolean("localFallback",false)||phase=="submitting"||phase=="uncertain"||
                record.optString("localState")=="acceptance_unknown"
        }
        return false
    }
    fun evidenceSummary(record:JSONObject,zh:Boolean=true):String {
        val ev=record.optJSONObject("evidence")?:JSONObject()
        val parts=ArrayList<String>()
        if(ev.optString("reason").isNotBlank())parts.add(ev.optString("reason").take(100))
        if(ev.has("deletedCount"))parts.add((if(zh)"删除 " else "deleted ")+ev.optInt("deletedCount"))
        if(ev.has("smsEpochAfter"))parts.add("epoch "+ev.optInt("smsEpochAfter"))
        if(ev.optString("lifecycleStatus").isNotBlank())parts.add(ev.optString("lifecycleStatus"))
        if(ev.optString("pendingKeyId").isNotBlank())parts.add((if(zh)"待激活密钥 " else "pending key ")+ev.optString("pendingKeyId").take(16))
        if(ev.optString("keyId").isNotBlank())parts.add((if(zh)"密钥 " else "key ")+ev.optString("keyId").take(16))
        if(ev.optString("requestedVersion").isNotBlank())parts.add((if(zh)"目标版本 " else "target ")+ev.optString("requestedVersion"))
        if(ev.optString("updaterPhase").isNotBlank())parts.add(ev.optString("updaterPhase"))
        val stage=ev.optString("otaStage").ifBlank{ev.optString("deviceStage")}
        if(stage.isNotBlank())parts.add(stage)
        if(ev.optBoolean("purged"))parts.add(if(zh)"记录已清理（仅保留元数据）" else "history purged (metadata only)")
        if(record.optBoolean("localFallback")&&parts.isEmpty())
            parts.add(if(zh)"旧 Relay 无操作日志：仅本机证据" else "Old Relay has no journal: local evidence only")
        return parts.take(4).joinToString(" · ")
    }
    fun summary(record:JSONObject,zh:Boolean=true):String {
        val state=effectiveState(record)
        val evidence=evidenceSummary(record,zh)
        val localError=record.optString("localError")
        val base=stateLabel(state,zh)
        val suffix=when {
            localError.isNotBlank()&&state!=""->" · "+localError
            else->""
        }
        return if(evidence.isBlank())base+suffix else "$base$suffix · $evidence"
    }
    fun nextAction(record:JSONObject):String {
        if(canArchive(record))return "archive"
        if(record.optString("localPhase")=="prepared")return "submit"
        val state=effectiveState(record)
        if(OperationContract.isCanonical(state)&&OperationContract.outcomeFor(state)=="pending")return "check_status"
        if(record.optString("localPhase") in setOf("submitting","uncertain"))return "check_or_retry"
        return "check_status"
    }
    fun operationId(record:JSONObject):String=record.optString("operationId")
}

internal class ControllerOperationJournal(
    private val api:ControllerSecureClient?=null,
    private val storage:ControllerOperationStorage?=null,
    private val now:()->Long={System.currentTimeMillis()/1000}
){
    private val backing:ControllerOperationStorage=storage?:object:ControllerOperationStorage{
        override val lock=ControllerSecureClient.localJournalLock
        override fun read()=api!!.readLocalJournal(NAME)
        override fun write(value:JSONObject)=api!!.writeLocalJournal(NAME,value)
    }
    private fun records(document:JSONObject):List<JSONObject>{
        val array=document.optJSONArray("records")?:JSONArray()
        require(array.length()<=MAX_RECORDS){"Operation journal exceeds its bound"}
        return (0 until array.length()).map{array.getJSONObject(it)}
    }
    private fun saveAll(document:JSONObject,all:List<JSONObject>){
        document.put("v",1).put("records",JSONArray(all))
        backing.write(document)
    }
    fun list():List<JSONObject> = synchronized(backing.lock){
        records(backing.read()).sortedByDescending{it.optLong("updatedAt",it.optLong("createdAt",0))}
    }
    fun find(id:String):JSONObject?=synchronized(backing.lock){
        records(backing.read()).firstOrNull{it.optString("operationId")==id}
    }
    fun forSubject(kind:String,id:String):List<JSONObject> =list().filter{
        it.optJSONObject("subject")?.optString("kind")==kind&&it.optJSONObject("subject")?.optString("id")==id
    }
    fun prepareOrReuse(spec:ControllerOperationSpec,nowSeconds:Long=now()):JSONObject=synchronized(backing.lock){
        require(spec.method.uppercase()!="GET"){"Only non-GET controller mutations use an operation intent"}
        require(spec.operationId.matches(Regex("[A-Za-z0-9_.:-]{8,160}"))){"Invalid operation ID"}
        val method=spec.method.uppercase()
        val safeBody=ControllerOperationRules.sanitizeRequestBody(spec.body)
        val fingerprint=ControllerOperationRules.fingerprint(method,spec.path,safeBody)
        val document=backing.read();val all=records(document).toMutableList()
        val existing=all.firstOrNull{it.optString("operationId")==spec.operationId}
        if(existing!=null){
            if(existing.optString("requestFingerprint")!=fingerprint||
                existing.optString("type")!=spec.type||
                existing.optJSONObject("subject")?.optString("kind")!=spec.subjectKind||
                existing.optJSONObject("subject")?.optString("id")!=spec.subjectId)
                throw SecurityException("operation_request_id_reused")
            return@synchronized existing
        }
        while(all.size>=MAX_RECORDS){
            val removable=all.indexOfFirst{ControllerOperationRules.canArchive(it)}
            require(removable>=0){"操作日志已达到 ${MAX_RECORDS} 条未完成任务上限，请先核实并关闭旧任务"}
            all.removeAt(removable)
        }
        val record=JSONObject()
            .put("v",1).put("operationId",spec.operationId).put("type",spec.type)
            .put("subject",JSONObject().put("kind",spec.subjectKind).put("id",spec.subjectId))
            .put("target",spec.subjectKind+":"+spec.subjectId)
            .put("method",method).put("path",spec.path).put("requestFingerprint",fingerprint)
            .put("requiresElevation",spec.requiresElevation)
            .put("localPhase","prepared").put("localState","prepared")
            .put("evidence",ControllerOperationRules.sanitizeEvidence(spec.type,spec.initialEvidence))
            .put("createdAt",nowSeconds).put("updatedAt",nowSeconds)
        if(safeBody!=null)record.put("request",safeBody)
        if(spec.expiresAt>0)record.put("expiresAt",spec.expiresAt)
        all.add(record)
        saveAll(document,all)
        record
    }
    fun update(record:JSONObject):JSONObject=synchronized(backing.lock){
        val id=record.optString("operationId")
        val document=backing.read();val all=records(document).toMutableList()
        val index=all.indexOfFirst{it.optString("operationId")==id}
        require(index>=0){"Operation intent unavailable"}
        val updated=JSONObject(record.toString())
        updated.put("updatedAt",now())
        // Never retain credential-like request keys even if a caller added them.
        updated.optJSONObject("request")?.let{updated.put("request",ControllerOperationRules.sanitizeRequestBody(it))}
        all[index]=updated
        saveAll(document,all)
        updated
    }
    fun archive(id:String,acknowledgeUnresolved:Boolean=false):Boolean=synchronized(backing.lock){
        val document=backing.read();val all=records(document).toMutableList()
        val index=all.indexOfFirst{it.optString("operationId")==id}
        if(index<0)return@synchronized false
        val row=all[index]
        require(ControllerOperationRules.canArchive(row,acknowledgeUnresolved)){
            "Resolve this operation before removing its local record"
        }
        all.removeAt(index)
        saveAll(document,all)
        true
    }
    companion object {
        const val NAME="controller-operations"
        const val MAX_RECORDS=200
    }
}

internal data class ControllerOperationSpec(
    val type:String,
    val subjectId:String,
    val method:String,
    val path:String,
    val body:JSONObject?=null,
    val operationId:String=UUID.randomUUID().toString(),
    val subjectKind:String="device",
    val requiresElevation:Boolean=false,
    val expiresAt:Long=0L,
    val initialEvidence:JSONObject=JSONObject()
)

internal class ControllerOperationCoordinator(
    private val journal:ControllerOperationJournal,
    private val transport:ControllerOperationTransport,
    private val now:()->Long={System.currentTimeMillis()/1000}
){
    private fun operationPath(id:String)="/api/v1/operations/"+URLEncoder.encode(id,"UTF-8").replace("+","%20")
    private fun mark(record:JSONObject,phase:String?,state:String?,error:String?,canonical:String?,extra:(JSONObject)->Unit={}):JSONObject {
        if(phase!=null)record.put("localPhase",phase)
        if(state!=null){
            if(state.isBlank())record.remove("localState") else record.put("localState",state)
        }
        if(error!=null){
            if(error.isBlank())record.remove("localError") else record.put("localError",error)
        }
        if(canonical!=null){
            if(canonical.isBlank()||!OperationContract.isCanonical(canonical))record.remove("canonicalState")
            else{
                record.put("canonicalState",canonical)
                record.put("outcome",OperationContract.outcomeFor(canonical))
            }
        }
        extra(record)
        record.put("updatedAt",now())
        return journal.update(record)
    }
    private fun parseServerOperation(record:JSONObject,response:JSONObject):JSONObject {
        val type=record.optString("type")
        val operation=response.optJSONObject("operation")?:response
        val id=operation.optString("operationId")
        if(id.isNotBlank()&&id!=record.optString("operationId"))
            throw SecurityException("operation_identity_mismatch")
        val rawState=operation.optString("state")
        val canonical=if(OperationContract.isCanonical(rawState))rawState else "outcome_unknown"
        val evidence=ControllerOperationRules.sanitizeEvidence(type,operation.optJSONObject("evidence"))
        val outcome=OperationContract.outcomeFor(canonical)
        val localState=when {
            outcome=="pending"&&record.optLong("expiresAt",0)>0&&now()>=record.getLong("expiresAt")->"expired_unconfirmed"
            outcome=="pending"->"awaiting_receipt"
            else->""
        }
        return mark(record,"observed",localState,if(outcome=="pending")"" else "",canonical){row->
            row.put("evidence",evidence)
            row.remove("localFallback")
            row.remove("serverMissing")
        }
    }
    private fun applyDirectResponse(record:JSONObject,response:JSONObject,reason:String?):JSONObject {
        val inferred=ControllerOperationRules.inferredState(response)
        val outcome=OperationContract.outcomeFor(inferred)
        val evidence=ControllerOperationRules.sanitizeEvidence(record.optString("type"),
            ControllerOperationRules.responseEvidence(response))
        if(reason!=null&&evidence.optString("reason").isBlank())evidence.put("reason",reason)
        return mark(record,"observed",if(outcome=="pending")"awaiting_receipt" else "","",inferred){row->
            row.put("evidence",evidence)
            row.put("localFallback",reason!=null)
        }
    }
    private fun reconcileGet(record:JSONObject):JSONObject {
        val id=record.optString("operationId")
        return try{
            val response=transport.request(operationPath(id),"GET",null,null)
            parseServerOperation(record,response)
        }catch(failure:ControllerOperationFailure){
            if(failure.status==404){
                val existing=record.optString("canonicalState")
                val phase=record.optString("localPhase")
                val state=when {
                    OperationContract.isCanonical(existing)&&OperationContract.outcomeFor(existing)=="pending"->"awaiting_receipt"
                    phase=="prepared"->"prepared"
                    else->"acceptance_unknown"
                }
                val localError=when {
                    existing.isNotBlank()->"receipt_unavailable"
                    phase=="prepared"->"command_not_found"
                    else->"receipt_unavailable"
                }
                val fallbackPhase=when {
                    existing.isNotBlank()->"observed"
                    phase=="prepared"->"prepared"
                    else->"uncertain"
                }
                mark(record,fallbackPhase,state,localError,existing){row->
                    row.put("localFallback",true)
                    row.put("serverMissing",true)
                    val evidence=row.optJSONObject("evidence")?:JSONObject()
                    if(evidence.optString("reason").isBlank())evidence.put("reason","relay_operations_unavailable")
                    row.put("evidence",ControllerOperationRules.sanitizeEvidence(row.optString("type"),evidence))
                }
            }else{
                val existing=record.optString("canonicalState").takeIf{OperationContract.isCanonical(it)}
                val phase=record.optString("localPhase")
                mark(record,if(existing!=null)"observed" else phase,
                    if(existing!=null&&OperationContract.outcomeFor(existing)=="pending")"awaiting_receipt"
                    else record.optString("localState").ifBlank{"acceptance_unknown"},
                    "receipt_unavailable",existing){row->
                    row.put("lastHttpStatus",failure.status)
                }
            }
        }catch(failure:SecurityException){
            throw failure
        }catch(failure:Exception){
            val existing=record.optString("canonicalState").takeIf{OperationContract.isCanonical(it)}
            val phase=record.optString("localPhase")
            mark(record,if(existing!=null)"observed" else phase,
                if(existing!=null&&OperationContract.outcomeFor(existing)=="pending")"awaiting_receipt"
                else record.optString("localState").ifBlank{"acceptance_unknown"},
                "receipt_unavailable",existing)
        }
    }
    /** Explicit GET-only reconciliation; never issues a POST. */
    fun reconcile(id:String):JSONObject {
        val record=journal.find(id)?:throw IllegalArgumentException("Operation intent unavailable")
        return reconcileGet(record)
    }
    /** Restart recovery over the existing encrypted journal; GET-only for outstanding rows. */
    fun reconcileOutstanding():List<JSONObject> = journal.list().mapNotNull{row->
        val phase=row.optString("localPhase")
        val canonical=row.optString("canonicalState")
        val outstanding=when {
            phase=="prepared"&&canonical.isBlank()->false
            canonical.isNotBlank()&&OperationContract.isCanonical(canonical)->
                OperationContract.outcomeFor(canonical)=="pending"
            else->phase in setOf("submitting","uncertain","observed")
        }
        if(outstanding)runCatching{reconcileGet(journal.find(row.optString("operationId"))?:row)}.getOrNull() else null
    }
    private fun postRecord(record:JSONObject,credential:String?,totp:Boolean,forceElevation:Boolean=false):JSONObject {
        val id=record.optString("operationId")
        val path=record.optString("path")
        val method=record.optString("method","POST")
        val body=record.optJSONObject("request")
        if(record.optBoolean("requiresElevation",false)||forceElevation){
            if(credential.isNullOrBlank())throw SecurityException("second_factor_required")
            // Fresh step-up on every POST attempt. The credential is only kept
            // in this call's memory and is never written to the journal.
            transport.elevate(credential,totp)
        }
        mark(record,"submitting","acceptance_unknown","",record.optString("canonicalState").ifBlank{null}){row->
            row.remove("localFallback")
        }
        return try{
            val response=transport.request(path,method,body,id)
            // Self-revocation destroys this controller's session, so any follow-up
            // GET would fail as revoked even when the revoke itself succeeded.
            // Treat the authenticated 2xx response as the terminal direct receipt.
            if(path=="/api/v1/controllers/revoke"||record.optString("type")=="controller.revoke")
                return applyDirectResponse(record,response,null)
            // New Relays answer with an operationId and expose GET
            // /operations/{id}. Reconcile that exact ID; an older Relay returns
            // 404 and keeps the local-only fallback derived from this response.
            try{
                val operation=transport.request(operationPath(id),"GET",null,null)
                parseServerOperation(record,operation)
            }catch(failure:ControllerOperationFailure){
                if(failure.status==404)applyDirectResponse(record,response,"relay_operations_unavailable")
                else applyDirectResponse(record,response,null).also{row->
                    mark(row,row.optString("localPhase"),row.optString("localState"),"receipt_unavailable",row.optString("canonicalState"))
                }
            }catch(identity:SecurityException){
                throw identity
            }catch(_:Exception){
                applyDirectResponse(record,response,null).also{row->
                    mark(row,row.optString("localPhase"),row.optString("localState"),"receipt_unavailable",row.optString("canonicalState"))
                }
            }
        }catch(failure:SecurityException){
            throw failure
        }catch(failure:Exception){
            val existing=record.optString("canonicalState").takeIf{OperationContract.isCanonical(it)}
            mark(record,"uncertain","acceptance_unknown","submission_response_unknown",existing)
            // First recovery attempt after a 401/lost response is exact-ID GET only.
            reconcileGet(journal.find(id)?:record)
        }
    }
    /** First explicit submission. Persists the intent before elevation or POST. */
    fun execute(spec:ControllerOperationSpec,credential:String?=null,totp:Boolean=true):JSONObject {
        val prepared=journal.prepareOrReuse(spec,now())
        if(prepared.optString("localPhase")!="prepared"||prepared.optString("canonicalState").isNotBlank()){
            // Restart/replay: never blindly repeat a possibly applied mutation.
            return reconcileGet(prepared)
        }
        return postRecord(prepared,credential,totp)
    }
    /** Explicit user-approved retry; always performs GET reconciliation first and fresh step-up. */
    fun retry(id:String,credential:String?,totp:Boolean=true):JSONObject {
        val record=journal.find(id)?:throw IllegalArgumentException("Operation intent unavailable")
        val canonical=record.optString("canonicalState")
        if(OperationContract.isCanonical(canonical)){
            val outcome=OperationContract.outcomeFor(canonical)
            if(outcome=="success"||outcome=="failure")return record
        }
        if(record.optLong("expiresAt",0)>0&&now()>=record.getLong("expiresAt")){
            return mark(record,if(canonical.isNotBlank())"observed" else "uncertain",
                "expired_unconfirmed","original_request_expired",canonical)
        }
        val reconciled=reconcileGet(record)
        val after=reconciled.optString("canonicalState")
        if(OperationContract.isCanonical(after)&&after!="outcome_unknown")return reconciled
        // Every retry is a fresh step-up operation, even for a normally
        // low-sensitivity mutation that lost its first response.
        if(credential.isNullOrBlank())throw SecurityException("second_factor_required")
        return postRecord(reconciled,credential,totp,forceElevation=true)
    }
    fun archive(id:String,acknowledgeUnresolved:Boolean=false):Boolean=journal.archive(id,acknowledgeUnresolved)
    fun list():List<JSONObject> =journal.list()
    fun find(id:String):JSONObject?=journal.find(id)
    companion object {
        fun forClient(api:ControllerSecureClient)=ControllerOperationCoordinator(
            ControllerOperationJournal(api=api),
            object:ControllerOperationTransport{
                override fun request(path:String,method:String,body:JSONObject?,operationId:String?):JSONObject=try{
                    api.api(path,method,body,operationId)
                }catch(failure:ControllerSecureClient.ApiFailure){
                    throw ControllerOperationFailure(failure.status,failure.code,failure.message?:failure.code)
                }
                override fun elevate(credential:String,totp:Boolean){
                    try{
                        api.api("/api/v1/auth/elevate","POST",
                            JSONObject().put(if(totp)"totp" else "adminToken",credential))
                    }catch(failure:ControllerSecureClient.ApiFailure){
                        throw ControllerOperationFailure(failure.status,failure.code,failure.message?:failure.code)
                    }
                }
            })
    }
}
