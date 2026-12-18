package com.blackkcold.simhub

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

internal object ControllerSendFacts {
    fun summary(row:JSONObject):String {
        val normalized=ControllerSendJournalFields.normalize(row)
        val error=ControllerSendJournalFields.localError(normalized)
        return when(error){
            "receipt_unavailable"->"曾确认接收；目前回执不可用，仅查询，禁止重发"
            "original_request_expired"->"原请求已过期；请核对短信结果，不会重新发送"
            "command_not_found"->"尚未找到服务端命令记录；先查询原请求，不新建发送"
            else->if(ControllerSendJournalFields.canonicalState(normalized)!=null){
                val canonical=ControllerSendJournalFields.canonicalState(normalized)!!
                ControllerCommandProgress.describe(
                    JSONObject().put("type","sms.send").put("state",canonical)
                        .put("result",normalized.optJSONObject("result")?:JSONObject()))
            }else when(ControllerSendJournalFields.localState(normalized)){
                "prepared"->"已加密保存，尚未提交"
                "expired_unconfirmed"->"本地意图已过期且结果未确认；仅可查询或显式归档，不会重发"
                "acceptance_unknown","awaiting_receipt"->"接收回执待确认；先查询，再按原请求重试"
                else->"等待状态确认"
            }
        }
    }
    fun state(row:JSONObject):String {
        val normalized=ControllerSendJournalFields.normalize(row)
        return ControllerSendJournalFields.canonicalState(normalized)
            ?:ControllerSendJournalFields.localState(normalized)
    }
}

internal data class ControllerJournalEntry(
    val id:String,val type:String,val title:String,val state:String,
    val summary:String,val evidence:String,val updatedAt:Long,
    val send:JSONObject?,val operation:JSONObject?,val nextAction:String
)

internal object ControllerJournalUi {
    fun tone(state:String):String=ControllerOperationRules.tone(state)
    fun matches(entry:ControllerJournalEntry,filter:String,query:String):Boolean {
        val tone=tone(entry.state)
        val filterOk=when(filter){
            "active"->tone=="pending"
            "attention"->tone=="warn"||tone=="danger"
            "done"->tone=="good"
            else->true
        }
        if(!filterOk)return false
        val needle=query.trim().lowercase()
        if(needle.isEmpty())return true
        return listOf(entry.id,entry.type,entry.title,entry.state,entry.summary,entry.evidence)
            .any{it.lowercase().contains(needle)}
    }
    fun counts(entries:List<ControllerJournalEntry>):Triple<Int,Int,Int>{
        var active=0;var attention=0;var done=0
        for(entry in entries){
            when(tone(entry.state)){
                "pending"->active++
                "warn","danger"->attention++
                "good"->done++
            }
        }
        return Triple(active,attention,done)
    }
    fun sendEntry(row:JSONObject):ControllerJournalEntry {
        val normalized=ControllerSendJournalFields.normalize(row)
        val id=normalized.optString("id")
        val request=normalized.optJSONObject("request")
        val route=if(request?.optString("transport")=="peer")"P2P" else "Relay"
        val device=normalized.optString("deviceName").ifBlank{normalized.optString("deviceId")}
        val state=ControllerSendFacts.state(normalized)
        val canArchive=ControllerSendJournalFields.canonicalState(normalized)
            ?.let{OperationContract.isCanonical(it)&&it in ControllerSendJournalFields.ARCHIVABLE_CANONICAL}==true||
            ControllerSendJournalFields.localState(normalized)=="expired_unconfirmed"
        return ControllerJournalEntry(
            id=id,type="sms.send",
            title="短信发送 · "+device,
            state=state,
            summary=ControllerSendFacts.summary(normalized),
            evidence="$route · "+ControllerSendJournalFields.localPhase(normalized),
            updatedAt=normalized.optLong("updatedAt",normalized.optLong("createdAt",0)),
            send=normalized,operation=null,
            nextAction=if(canArchive)"archive" else "open"
        )
    }
    fun operationEntry(record:JSONObject):ControllerJournalEntry {
        val id=record.optString("operationId")
        val type=record.optString("type")
        val subject=record.optJSONObject("subject")
        val subjectLabel=subject?.optString("id")?.take(18).orEmpty()
        return ControllerJournalEntry(
            id=id,type=type,
            title=ControllerOperationRules.typeLabel(type)+if(subjectLabel.isBlank())"" else " · "+subjectLabel,
            state=ControllerOperationRules.effectiveState(record),
            summary=ControllerOperationRules.summary(record),
            evidence=ControllerOperationRules.evidenceSummary(record),
            updatedAt=record.optLong("updatedAt",record.optLong("createdAt",0)),
            send=null,operation=record,
            nextAction=ControllerOperationRules.nextAction(record)
        )
    }
}

@Composable
internal fun ControllerSendCenter(api:ControllerSecureClient,tick:Int,onOpen:(String)->Unit,
                                 totp:Boolean=true){
    val coordinator=remember(api){ControllerSendCoordinator.forClient(api)}
    val operationCoordinator=remember(api){ControllerOperationCoordinator.forClient(api)}
    val scope=rememberCoroutineScope()
    var sendRows by remember(api){mutableStateOf<List<JSONObject>>(emptyList())}
    var operationRows by remember(api){mutableStateOf<List<JSONObject>>(emptyList())}
    var error by remember(api){mutableStateOf("")}
    var expanded by remember{ mutableStateOf(false) }
    var filter by remember{ mutableStateOf("all") }
    var query by remember{ mutableStateOf("") }
    var refreshing by remember{ mutableStateOf("") }
    var reload by remember(api){mutableIntStateOf(0)}
    var archiveTarget by remember{ mutableStateOf<ControllerJournalEntry?>(null)}
    var retryTarget by remember{ mutableStateOf<ControllerJournalEntry?>(null)}
    var retryCredential by remember{ mutableStateOf("") }
    LaunchedEffect(api,tick,reload){
        try{
            val snapshot=withContext(Dispatchers.IO){
                coordinator.list() to operationCoordinator.list()
            }
            sendRows=snapshot.first;operationRows=snapshot.second;error=""
        }catch(_:Exception){error="本机加密操作记录暂不可读，请保留授权并重试"}
    }
    val entries=remember(sendRows,operationRows){
        (sendRows.map{ControllerJournalUi.sendEntry(it)}+operationRows.map{ControllerJournalUi.operationEntry(it)})
            .sortedByDescending{it.updatedAt}
    }
    val counts=remember(entries){ControllerJournalUi.counts(entries)}
    val filtered=entries.filter{ControllerJournalUi.matches(it,filter,query)}
    val visible=if(expanded)filtered else filtered.take(5)
    fun refreshSend(id:String){
        refreshing=id;scope.launch{
            try{
                withContext(Dispatchers.IO){coordinator.refresh(id)}
                reload++
            }catch(_:Exception){error="状态查询失败；原任务已保留，未重发"}
            finally{refreshing=""}
        }
    }
    fun reconcileDirect(id:String){
        refreshing=id;scope.launch{
            try{
                withContext(Dispatchers.IO){operationCoordinator.reconcile(id)}
                reload++
            }catch(_:Exception){error="操作状态查询失败；本地意图已保留，未重发"}
            finally{refreshing=""}
        }
    }
    fun archive(entry:ControllerJournalEntry,acknowledge:Boolean){
        refreshing="archive:"+entry.id;scope.launch{
            try{
                withContext(Dispatchers.IO){
                    if(entry.send!=null)coordinator.archive(entry.id,acknowledge)
                    else operationCoordinator.archive(entry.id,acknowledge)
                }
                reload++
            }catch(_:Exception){error="该任务尚未满足归档条件，请先核对状态"}
            finally{refreshing=""}
        }
    }
    HubCard(Modifier.fillMaxWidth()){
        Text(hubLabel("操作日志","Operation journal"),
            fontWeight=FontWeight.SemiBold,style=MaterialTheme.typography.titleMedium)
        Text(hubLabel("草稿、固定发送路由、管理操作意图和回执在本机加密保存；精确编号用于仅查询核对，旧记录不会自动重发。",
            "Encrypted local intents and receipts with exact IDs for GET-only reconciliation; nothing is silently resent."),
            style=MaterialTheme.typography.bodySmall,
            color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error,
            style=MaterialTheme.typography.bodySmall)
        Spacer(Modifier.height(6.dp))
        OutlinedTextField(query,{query=it.take(160)},modifier=Modifier.fillMaxWidth(),singleLine=true,
            label={Text(hubLabel("按编号、类型或状态筛选","Filter by exact ID, type or state"))})
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement=Arrangement.spacedBy(8.dp),verticalAlignment=Alignment.CenterVertically){
            listOf(
                "all" to hubLabel("全部 ${entries.size}","All ${entries.size}"),
                "active" to hubLabel("进行中 ${counts.first}","Active ${counts.first}"),
                "attention" to hubLabel("需关注 ${counts.second}","Attention ${counts.second}"),
                "done" to hubLabel("已完成 ${counts.third}","Done ${counts.third}")
            ).forEach{(key,label)->
                FilterChip(selected=filter==key,onClick={filter=key},label={Text(label)})
            }
        }
        if(entries.isEmpty()){
            Text(hubLabel("暂无本机操作任务","No local operations yet"),
                modifier=Modifier.padding(vertical=10.dp),style=MaterialTheme.typography.bodySmall)
        }else if(filtered.isEmpty()){
            Text(hubLabel("当前筛选下没有操作记录","No operations match this filter"),
                modifier=Modifier.padding(vertical=10.dp),style=MaterialTheme.typography.bodySmall)
        }
        visible.forEachIndexed{index,entry->
            if(index>0)HorizontalDivider()
            Column(Modifier.fillMaxWidth().padding(vertical=10.dp),
                verticalArrangement=Arrangement.spacedBy(4.dp)){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,
                    horizontalArrangement=Arrangement.spacedBy(8.dp)){
                    Text(entry.title,modifier=Modifier.weight(1f),
                        style=MaterialTheme.typography.titleSmall,fontWeight=FontWeight.SemiBold,
                        maxLines=2)
                    val tone=ControllerJournalUi.tone(entry.state)
                    StatePill(ControllerOperationRules.stateLabel(entry.state),tone=="good")
                }
                Text(entry.summary,style=MaterialTheme.typography.bodySmall,
                    color=if(ControllerJournalUi.tone(entry.state) in setOf("danger","warn"))
                        MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
                if(entry.evidence.isNotBlank()&&entry.evidence!=entry.summary)
                    Text(hubLabel("证据：","Evidence: ")+entry.evidence,
                        style=MaterialTheme.typography.labelSmall,
                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                Text("ID "+entry.id,style=MaterialTheme.typography.labelSmall,
                    fontFamily=FontFamily.Monospace)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement=Arrangement.spacedBy(6.dp),
                    verticalAlignment=Alignment.CenterVertically){
                    if(entry.send!=null){
                        TextButton(onClick={onOpen(entry.id)}){Text(hubLabel("查看任务","Open intent"))}
                        TextButton(enabled=refreshing.isEmpty(),onClick={refreshSend(entry.id)}){
                            Text(hubLabel("仅查询状态","Check status only"))
                        }
                    }else if(entry.operation!=null){
                        val phase=entry.operation.optString("localPhase")
                        val canRetry=phase in setOf("prepared","submitting","uncertain")&&
                            entry.operation.optString("localState")!="expired_unconfirmed"
                        if(entry.nextAction!="archive"){
                            TextButton(enabled=refreshing.isEmpty(),onClick={reconcileDirect(entry.id)}){
                                Text(hubLabel("仅查询状态","Check status only"))
                            }
                        }
                        if(canRetry)TextButton(enabled=refreshing.isEmpty(),onClick={
                            retryCredential="";retryTarget=entry
                        }){Text(if(phase=="prepared")hubLabel("重新验证并提交","Re-authenticate and submit")
                            else hubLabel("重新验证并重试","Re-authenticate and retry"))}
                    }
                    val canCloseLocal=(entry.operation!=null&&(
                        entry.operation.optBoolean("localFallback",false)||
                        entry.operation.optString("localPhase") in setOf("submitting","uncertain")||
                        entry.operation.optString("localState")=="acceptance_unknown"||
                        entry.operation.optString("canonicalState")=="outcome_unknown"))||
                        (entry.send!=null&&ControllerSendJournalFields.canonicalState(entry.send)=="outcome_unknown")
                    if(entry.nextAction=="archive"||ControllerOperationRules.canArchive(entry.operation?:JSONObject())){
                        TextButton(enabled=refreshing.isEmpty(),onClick={
                            if(entry.operation?.optBoolean("localFallback",false)==true)archiveTarget=entry
                            else archive(entry,false)
                        }){Text(hubLabel("归档本机记录","Archive local record"))}
                    }else if(canCloseLocal){
                        TextButton(enabled=refreshing.isEmpty(),onClick={archiveTarget=entry}){
                            Text(hubLabel("仅关闭本机记录…","Close local record only…"))
                        }
                    }
                }
            }
        }
        if(entries.size>5&&filtered.size>5)TextButton(onClick={expanded=!expanded}){
            Text(if(expanded)hubLabel("收起","Show fewer")
                else hubLabel("显示全部 ${filtered.size} 条","Show all ${filtered.size}"))
        }
    }
    archiveTarget?.let{entry->
        AlertDialog(onDismissRequest={archiveTarget=null},
            title={Text(hubLabel("仅关闭本机操作记录？","Close this local operation record?"))},
            text={Text(hubLabel("不会重发请求，也不会改变服务器上的操作结果。编号 ${entry.id} 的本地证据将被移除。若结果仍未知，请先通过“仅查询状态”核对，或确认已通过其他方式核查。",
                "Nothing is resent and server state is unchanged. Record ${entry.id} will be removed locally. If the outcome is still unknown, verify with Check status first."))},
            confirmButton={TextButton(enabled=refreshing.isEmpty(),onClick={
                val target=entry;archiveTarget=null
                archive(target,true)
            }){Text(hubLabel("确认仅本机关闭","Close locally"))}},
            dismissButton={TextButton(onClick={archiveTarget=null}){Text(hubLabel("取消","Cancel"))}})
    }
    retryTarget?.let{entry->
        AlertDialog(onDismissRequest={retryTarget=null;retryCredential=""},
            title={Text(hubLabel("重新验证并重试原操作","Re-authenticate and retry original operation"))},
            text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text(hubLabel("先精确查询原编号；若仍未知或尚未提交，只使用同一编号提交/重试。二次验证凭据不会保存。",
                    "The exact ID is reconciled first; any submit/retry reuses the same operation ID. Credentials are not stored."),
                    style=MaterialTheme.typography.bodySmall)
                Text("ID "+entry.id,style=MaterialTheme.typography.labelSmall,
                    fontFamily=FontFamily.Monospace)
                OutlinedTextField(retryCredential,{retryCredential=it},
                    modifier=Modifier.fillMaxWidth(),singleLine=true,
                    visualTransformation=PasswordVisualTransformation(),
                    label={Text(if(totp)hubLabel("二次验证 TOTP","TOTP") else hubLabel("管理员令牌","Admin token"))})
            }},
            confirmButton={TextButton(enabled=retryCredential.isNotBlank()&&refreshing.isEmpty(),onClick={
                val target=entry;val credential=retryCredential
                retryTarget=null;retryCredential="";refreshing="retry:"+target.id
                scope.launch{
                    try{
                        withContext(Dispatchers.IO){operationCoordinator.retry(target.id,credential,totp)}
                        reload++
                    }catch(_:Exception){error="重试未完成；原任务编号已保留，请先核对状态"}
                    finally{refreshing=""}
                }
            }){Text(hubLabel("验证并重试","Verify and retry"))}},
            dismissButton={TextButton(onClick={retryTarget=null;retryCredential=""}){Text(hubLabel("取消","Cancel"))}})
    }
}

@Composable
internal fun ControllerSendDialog(api:ControllerSecureClient,devices:List<JSONObject>,totp:Boolean,
                                 resumeId:String?,reply:ControllerSendDraft?,tick:Int,
                                 onDismiss:()->Unit,onChanged:(JSONObject?)->Unit){
    val coordinator=remember(api){ControllerSendCoordinator.forClient(api)}
    val scope=rememberCoroutineScope()
    var draft by remember(api){mutableStateOf(ControllerSendDraft())}
    var intent by remember(api){mutableStateOf<JSONObject?>(null)}
    var loaded by remember(api){mutableStateOf(false)}
    var busy by remember{mutableStateOf(false)}
    var saved by remember{mutableStateOf(false)}
    var error by remember{mutableStateOf("")}
    var credential by remember{mutableStateOf("")}
    var confirmNew by remember{mutableStateOf(false)}
    var confirmArchive by remember{mutableStateOf(false)}
    var firstLoad by remember(api){mutableStateOf(true)}
    LaunchedEffect(api,resumeId,tick){
        if(busy)return@LaunchedEffect
        try{
            val snapshot=withContext(Dispatchers.IO){
                if(firstLoad&&resumeId!=null)coordinator.open(resumeId)
                if(firstLoad&&resumeId==null&&reply!=null&&coordinator.activeId().isEmpty()&&coordinator.draft().message.isBlank())
                    coordinator.startDraft(reply)
                val active=coordinator.activeId()
                coordinator.draft() to if(active.isBlank())null else coordinator.find(active)
            }
            draft=snapshot.first;intent=snapshot.second;loaded=true;saved=true;firstLoad=false
        }catch(_:Exception){error="无法恢复本机加密任务；请重试，勿重复发送"}
    }
    LaunchedEffect(draft,loaded){
        if(!loaded||intent!=null)return@LaunchedEffect
        saved=false;delay(250)
        try{withContext(Dispatchers.IO){coordinator.saveDraft(draft)};saved=true}
        catch(_:Exception){error="草稿尚未保存，发送前将再次核验本机存储"}
    }
    val frozen=intent!=null
    val route=ControllerSendTarget.resolve(devices,draft)
    val device=devices.firstOrNull{it.optString("id")==draft.deviceId}
    val channels=device?.let{ControllerNodePolicy.channels(it)}
    val peerRoute=if(intent!=null)intent!!.getJSONObject("request").optString("transport")=="peer"
        else device!=null&&runCatching{ControllerPeerSendTransport.linkedSender(api,draft.deviceId)!=null}.getOrDefault(false)
    val archivable=intent?.let{runCatching{coordinator.canArchive(it)}.getOrDefault(false)}==true
    val closeableUnknown=intent?.let{ControllerSendJournalFields.canonicalState(it)=="outcome_unknown"}==true
    fun refresh(){
        val id=intent?.optString("id")?:return
        busy=true;credential=""
        scope.launch{
            try{intent=withContext(Dispatchers.IO){coordinator.refresh(id)};error="";onChanged(intent)}
            catch(_:Exception){error="状态暂不可确认，原任务已保留且未重发"}
            finally{busy=false}
        }
    }
    fun close(){
        credential=""
        if(frozen||!loaded){onDismiss();return}
        val finalDraft=draft;busy=true
        scope.launch{
            try{withContext(Dispatchers.IO){coordinator.saveDraft(finalDraft)};saved=true;onDismiss()}
            catch(_:Exception){error="草稿未保存，请重试关闭"}
            finally{busy=false}
        }
    }
    Dialog(onDismissRequest={close()},properties=DialogProperties(usePlatformDefaultWidth=false)){
        Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background){
            Column(Modifier.fillMaxSize().imePadding().padding(18.dp)){
                Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                    Text(hubLabel("发送加密短信","Send encrypted SMS"),Modifier.weight(1f),style=MaterialTheme.typography.titleLarge)
                    TextButton(onClick={close()}){Text(hubLabel("关闭","Close"))}
                }
                HorizontalDivider()
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),verticalArrangement=Arrangement.spacedBy(10.dp)){
                    if(!loaded)LinearProgressIndicator(Modifier.fillMaxWidth())
                    if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
                    if(intent!=null){
                        Text(ControllerSendFacts.summary(intent!!),fontWeight=FontWeight.SemiBold)
                        Text("ID "+intent!!.optString("id"),style=MaterialTheme.typography.labelSmall,
                            fontFamily=FontFamily.Monospace)
                        Text(hubLabel("已固定收件人、节点、SIM 版本和加密请求；修改内容请单独新建任务。",
                            "Recipient, node, SIM revision and encrypted request are fixed for this intent."),style=MaterialTheme.typography.bodySmall)
                        if(archivable||closeableUnknown)OutlinedButton(onClick={confirmArchive=true},enabled=!busy){
                            Text(if(closeableUnknown&&!archivable)hubLabel("关闭结果未知记录…","Close unknown-outcome record…")
                                else hubLabel("归档本机记录…","Archive local record…"))
                        }
                    }else Text(if(saved)hubLabel("草稿已在本机加密保存","Draft encrypted and saved locally")
                        else hubLabel("正在加密保存草稿…","Saving encrypted draft…"),style=MaterialTheme.typography.bodySmall)
                    if(reply!=null&&reply.deviceId!=draft.deviceId)
                        Text(hubLabel("已有草稿或发送任务已恢复。选择“新建回复”后才会切换至会话来源。",
                            "Existing work was restored. Start a new reply to use the conversation source."),style=MaterialTheme.typography.bodySmall)
                    if(draft.deviceId.isNotEmpty()&&route==null)
                        Text(hubLabel("所选节点已离线、权限受限或 SIM 已变化；请核对后重新选择，系统未切换发送路由。",
                            "The selected route is unavailable or changed. No alternate SIM has been selected."),color=MaterialTheme.colorScheme.error)
                    Text(hubLabel("发送节点","Sending node"),style=MaterialTheme.typography.labelLarge)
                    devices.filter{ControllerNodePolicy.canSend(it)||it.optString("id")==draft.deviceId}.forEach{node->
                        FilterChip(selected=node.optString("id")==draft.deviceId,enabled=!frozen&&!busy&&ControllerNodePolicy.canSend(node),
                            onClick={draft=draft.copy(deviceId=node.optString("id"),channelId="",channelRevision=0)},
                            label={Text(node.optString("name"))})
                    }
                    if(device!=null)Text(ControllerNodePolicy.sendModeLabel(device),style=MaterialTheme.typography.bodySmall)
                    Text(hubLabel("发送 SIM","Sending SIM"),style=MaterialTheme.typography.labelLarge)
                    if(channels!=null)for(i in 0 until channels.length()){
                        val channel=channels.optJSONObject(i)?:continue
                        val id=ControllerSendTarget.channelId(channel);val revision=ControllerSendTarget.revision(channel)
                        FilterChip(selected=id==draft.channelId&&revision==draft.channelRevision,enabled=!frozen&&!busy,
                            onClick={draft=draft.copy(channelId=id,channelRevision=revision)},
                            label={Text(channel.optString("alias").ifBlank{channel.optString("displayName").ifBlank{id}})})
                    }
                    OutlinedTextField(draft.recipient,{draft=draft.copy(recipient=it.take(40))},enabled=loaded&&!frozen&&!busy,
                        modifier=Modifier.fillMaxWidth(),label={Text(hubLabel("收件人号码","Recipient number"))})
                    OutlinedTextField(draft.message,{draft=draft.copy(message=it.take(4000))},enabled=loaded&&!frozen&&!busy,
                        modifier=Modifier.fillMaxWidth(),label={Text(hubLabel("短信内容","Message"))},minLines=3)
                    if(peerRoute)Text(hubLabel("使用独立 P2P 发送授权。此任务固定同一对端、请求编号与截止时间；传输切换不会创建新任务。",
                        "Uses the independent P2P send grant. Peer, request ID and expiry remain fixed across transport changes."),
                        style=MaterialTheme.typography.bodySmall)
                    if(!peerRoute&&intent?.optBoolean("observed")!=true)OutlinedTextField(credential,{credential=it},enabled=!busy,
                        modifier=Modifier.fillMaxWidth(),singleLine=true,visualTransformation=PasswordVisualTransformation(),
                        label={Text(if(totp)hubLabel("二次验证 TOTP","TOTP") else hubLabel("管理员令牌","Admin token"))})
                    if(intent!=null)OutlinedButton(onClick={refresh()},enabled=!busy){Text(hubLabel("仅查询原任务状态","Check original intent status"))}
                    TextButton(enabled=loaded&&!busy,onClick={confirmNew=true}){
                        Text(if(reply!=null)hubLabel("新建回复","Start a new reply") else hubLabel("新建短信","Start a new message"))
                    }
                }
                val canSubmit=loaded&&!busy&&route!=null&&draft.recipient.isNotBlank()&&draft.message.isNotBlank()&&
                    intent?.optBoolean("observed")!=true&&(intent==null||intent!!.optLong("expiresAt")>System.currentTimeMillis()/1000)&&
                    !archivable
                Button(enabled=canSubmit,onClick={
                    val auth=credential;credential="";busy=true;error=""
                    val frozenDraft=draft;val knownId=intent?.optString("id")
                    scope.launch{
                        try{
                            val prepared=if(knownId==null)withContext(Dispatchers.IO){coordinator.prepare(devices,frozenDraft)}
                                else intent!!
                            intent=prepared // Freeze UI before the first network side effect.
                            val id=prepared.getString("id")
                            intent=withContext(Dispatchers.IO){coordinator.submit(id,auth,totp)}
                            onChanged(intent)
                        }catch(failure:Exception){error=failure.message?:"发送任务已保留，请先核验状态";onChanged(intent)}
                        finally{busy=false}
                    }
                },modifier=Modifier.fillMaxWidth()){
                    Text(if(frozen)hubLabel("核验后按原请求重试","Check then retry original request") else hubLabel("确认发送","Confirm send"))
                }
            }
        }
    }
    if(confirmNew)AlertDialog(onDismissRequest={confirmNew=false},title={Text(hubLabel("新建独立草稿","Start a separate draft"))},
        text={Text(hubLabel("当前任务记录会保留。若之前的发送结果尚未确认，请先核对短信，避免重复发送。新草稿不会复制原短信正文。",
            "The current intent remains in Send center. Check any unknown outcome before sending again. The new draft starts with an empty message."))},
        confirmButton={TextButton(onClick={
            confirmNew=false;busy=true;credential=""
            scope.launch{
                try{
                    val next=reply?:ControllerSendDraft()
                    withContext(Dispatchers.IO){coordinator.startDraft(next)}
                    draft=next;intent=null;error="";saved=true;onChanged(null)
                }catch(_:Exception){error="新草稿未保存，原任务已保留"}
                finally{busy=false}
            }
        }){Text(hubLabel("新建草稿","Create draft"))}},
        dismissButton={TextButton(onClick={confirmNew=false}){Text(hubLabel("取消","Cancel"))}})
    if(confirmArchive&&intent!=null){
        val archivedId=intent!!.optString("id")
        AlertDialog(onDismissRequest={confirmArchive=false},
            title={Text(hubLabel("归档本机发送记录？","Archive local send record?"))},
            text={Text(hubLabel("不会重发短信或改变服务端结果。归档后编号 $archivedId 的本地记录会被移除；请确认已知晓短信实际结果。",
                "No SMS is resent and server state is unchanged. Local record $archivedId will be removed; verify the actual outcome first."))},
            confirmButton={TextButton(onClick={
                confirmArchive=false;busy=true
                scope.launch{
                    try{
                        withContext(Dispatchers.IO){coordinator.archive(archivedId,true)}
                        intent=null;onChanged(null);onDismiss()
                    }catch(_:Exception){error="该发送记录尚不能归档，请先核对状态"}
                    finally{busy=false}
                }
            }){Text(hubLabel("确认归档","Archive"))}},
            dismissButton={TextButton(onClick={confirmArchive=false}){Text(hubLabel("取消","Cancel"))}})
    }
}
