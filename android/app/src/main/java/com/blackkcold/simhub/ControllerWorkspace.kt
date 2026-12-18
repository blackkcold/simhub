package com.blackkcold.simhub

import android.net.Uri
import android.app.Activity
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import android.view.WindowManager
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal object ControllerCommandProgress {
    fun describe(cmd:JSONObject):String = when(val state=cmd.optString("state","queued")){
        "queued"->"排队中：等待设备唤醒领取（节能模式可能需要数分钟）"
        "dispatched"->"设备已领取，等待最终执行 ACK"
        "outcome_unknown"->"设备结果待确认，请勿重复发送"
        "submitted"->if(cmd.optString("type")=="device.location_once")
            "位置已加密排队，等待上传回执" else "短信已提交系统，尚未确认发送"
        "sent"->"系统已发送，等待运营商回执"
        "delivered"->"运营商已确认送达"
        "succeeded"->"任务执行成功"
        "failed"->"任务失败："+cmd.optJSONObject("result")?.optString("reason").orEmpty().take(160)
        "rejected"->"设备拒绝任务"
        "expired"->"任务已过期，执行结果未确认"
        else->"任务状态：$state"
    }
}

private data class ControllerLoadBatch(
    val payload:String,val sequence:Long,val nextTime:Long,val nextSeq:Long,
    val unreadable:Int,val finalFragment:Boolean,val appendFragment:Boolean
)
private data class ControllerLoadResult(
    val devices:List<JSONObject>,val totpRequired:Boolean,
    val batches:List<ControllerLoadBatch>,val highWater:Long,val settingsError:String
)
/** First history request must initialize both cursors before incremental requests. */
internal object ControllerPagingPolicy {
    fun isInitialPage(mode:String,lastEventSeq:Long):Boolean =
        mode=="latest" || (mode=="delta" && lastEventSeq<=0L)
}

/** Stable conversation identity and conservative phone normalization. */
internal object ControllerConversation {
    fun key(device:String,channel:String,revision:Int,address:String):String {
        val digits=address.filter{it.isDigit()}
        val number=when {
            digits.length==15 && digits.startsWith("0086")->digits.drop(4)
            digits.length==13 && digits.startsWith("86")->digits.drop(2)
            digits.length==11 && digits.startsWith("1")->digits
            address.trim().startsWith("+")->"+$digits"
            digits.isNotBlank()->digits
            else->address.trim().lowercase()
        }
        return "$device|$channel|$revision|$number"
    }
}

/** Presentation-only SIM labels. Preserve channel identity in sourceId/thread keys. */
internal object ControllerSourceLabel {
    fun name(node:JSONObject?,channelId:String,revision:Int,tag:String):String {
        if(channelId.isBlank() || revision<=0)return "历史 SIM · 来源待确认"
        val state=node?.optJSONObject("state")
        val channels=state?.optJSONArray("channels") ?: state?.optJSONArray("subscriptions") ?: JSONArray()
        for(i in 0 until channels.length()){
            val item=channels.optJSONObject(i)?:continue
            val id=item.optString("id").ifBlank{item.optString("channelId")}
            val rev=item.optInt("revision",item.optInt("channelRevision",1))
            if(id!=channelId || rev!=revision)continue
            for(key in listOf("alias","displayName","carrierName")){
                val value=item.optString(key).trim()
                if(value.isNotBlank() && value!=channelId && value.length<=80 &&
                    !value.matches(Regex("[0-9a-fA-F-]{20,}")))return value
            }
            val slot=item.optInt("slotIndex",item.optInt("slot",-1))
            if(slot in 0..7)return "SIM ${slot+1}"
        }
        val display=tag.trim()
        if(display.isNotEmpty() && display!=channelId && display.length<=48 &&
            !display.matches(Regex("[0-9a-fA-F-]{20,}")))return display
        return "历史 SIM"
    }
}

/** Single Jetpack Compose surface: no WebView, nested browser shell or duplicate navigation. */
@Composable
fun ControllerWorkspace(visible:Boolean,revision:Int,onScan:()->Unit,
                        onSwitchNode:()->Unit,tab:Int,onSelectTab:(Int)->Unit,
                        refreshTick:Int=0,modifier:Modifier=Modifier){
    val context=LocalContext.current
    val scope=rememberCoroutineScope()
    var profiles by remember(revision){mutableStateOf(ControllerProfiles.list(context))}
    var selected by remember(revision){mutableStateOf(ControllerProfiles.selected(context))}
    val client=remember(selected){selected?.let{ControllerSecureClient(context.applicationContext,it)}}
    val inbox=remember(selected){ControllerInboxState()}
    val inboxPrivacy=remember(inbox){ControllerInboxPrivacy(inbox)}
    var add by remember{mutableStateOf(false)}
    var addUrl by remember{mutableStateOf("")}
    var pairing by remember(selected){mutableStateOf(client?.pendingPairing())}
    var error by remember(selected){mutableStateOf("")}
    var busy by remember(selected){mutableStateOf(false)}
    var authorized by remember(selected){mutableStateOf(client?.hasGrant()==true)}
    var devices by remember(selected){mutableStateOf<List<JSONObject>>(emptyList())}
    var page by remember(selected){mutableIntStateOf(0)}
    var cursors by remember(selected){mutableStateOf(listOf<Pair<Long,Long>>())}
    var unreadable by remember(selected){mutableIntStateOf(0)}
    var lastEventSeq by remember(selected){mutableLongStateOf(0L)}
    var showWrite by remember(selected){mutableStateOf(false)}
    var historySearch by remember(selected){mutableStateOf<ControllerSearchFilter?>(null)}
    var composeReply by remember(selected){mutableStateOf<ControllerSendDraft?>(null)}
    var resumeSendId by remember(selected){mutableStateOf<String?>(null)}
    var sendJournalTick by remember(selected){mutableIntStateOf(0)}
    var operationRows by remember(selected){mutableStateOf<List<JSONObject>>(emptyList())}
    var operationNotice by remember(selected){mutableStateOf("")}
    var privateSettingsError by remember(selected){mutableStateOf("")}
    var pendingSimSettings by remember(selected){mutableStateOf<Pair<JSONObject,JSONObject>?>(null)}
    var showReset by remember{mutableStateOf(false)}
    var resetCredential by remember{mutableStateOf("")}
    var selfRevokeOperationId by remember{mutableStateOf<String?>(null)}
    var selectedDevice by remember{mutableStateOf<JSONObject?>(null)}
    var loadedLocationDevice by remember(selected){mutableStateOf("")}
    var locationSample by remember(selected){mutableStateOf<ControllerLocationSample?>(null)}
    val nativeLanguage=LocalConfiguration.current.locales.get(0)?.language
    val nativeLabel:(String,String)->String={zh,en->if(nativeLanguage=="zh")zh else en}
    var locationState by remember(selected){mutableStateOf(nativeLabel("尚未读取","Not loaded"))}
    var locationLoading by remember(selected){mutableStateOf(false)}
    var pendingManageAction by remember{mutableStateOf<Pair<JSONObject,String>?>(null)}
    var manageValue by remember{mutableStateOf("")}
    var manageCredential by remember{mutableStateOf("")}
    var manageConfirm by remember{mutableStateOf("")}
    var manageChannelIndex by remember{mutableIntStateOf(-1)}
    var manageBusy by remember{mutableStateOf(false)}
    var manageError by remember{mutableStateOf("")}
    var manageOperationId by remember{mutableStateOf<String?>(null)}
    var actionError by remember{mutableStateOf("")}
    var actionBusy by remember{mutableStateOf(false)}
    var pendingSensitiveTask by remember { mutableStateOf<Pair<JSONObject,String>?>(null) }
    var sensitiveCredential by remember { mutableStateOf("") }
    var serverVersion by remember{mutableStateOf("—")}
    var poolStatus by remember(selected){mutableStateOf<JSONObject?>(null)}
    var auditRows by remember(selected){mutableStateOf<List<JSONObject>>(emptyList())}
    var adminOverviewError by remember(selected){mutableStateOf("")}
    var secondFactorTotp by remember(selected){mutableStateOf(true)}
    var requireLocalUnlock by remember(selected){mutableStateOf(client?.requireLocalUnlock()==true)}
    var localUnlocked by remember(selected){mutableStateOf(!requireLocalUnlock)}
    var localAuthError by remember(selected){mutableStateOf("")}
    var lastCommandId by remember(selected){mutableStateOf("")}
    var lastCommandPeer by remember(selected){mutableStateOf("")}
    var lastCommandState by remember(selected){mutableStateOf("")}
    var lastCommandDevice by remember(selected){mutableStateOf("")}
    var commandHistory by remember(selected){mutableStateOf<List<JSONObject>>(emptyList())}
    var commandHistoryError by remember(selected){mutableStateOf("")}
    var expandCommands by remember(selected){mutableStateOf(false)}
    var commandTick by remember(selected){mutableIntStateOf(0)}
    var pendingLoad by remember(selected){mutableStateOf("")}
    // Controller-only screen capture protection, including Android Recents.
    DisposableEffect(context,visible){
        val window=(context as? Activity)?.window
        if(visible)window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose{if(visible)window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)}
    }

    // Access is gated by a fresh Keystore-backed CryptoObject proof; existing Vault\n    // encryption keys are unchanged, preventing migration-related data loss.
    fun authenticateLocal(enable:Boolean=false){
        val activity=context as? Activity
        if(activity==null){localAuthError="当前设备无法打开系统身份验证";return}
        try{
            LocalAuthProof.authenticate(activity,"SIM Hub 管理中心",{
                if(!activity.isFinishing && !activity.isDestroyed) {
                    localAuthError=""
                    if(enable){client?.setRequireLocalUnlock(true);requireLocalUnlock=true}
                    selected?.let{ControllerAccessGate.grant(it)}
                    localUnlocked=true
                }
            },{error->localAuthError=error})
        }catch(e:Exception){localAuthError=e.message?:"系统身份验证不可用"}
    }
    val activity=context as? androidx.activity.ComponentActivity
    DisposableEffect(activity,selected,requireLocalUnlock){
        val observer=LifecycleEventObserver{_,event->
            if(event==Lifecycle.Event.ON_STOP){
                historySearch=null
                operationNotice=""
                locationSample=null;loadedLocationDevice=""
                locationState=nativeLabel("尚未读取","Not loaded")
            }
            if(event==Lifecycle.Event.ON_STOP && requireLocalUnlock){
                selected?.let{ControllerAccessGate.clear(it)}
                localUnlocked=false;inboxPrivacy.clear();lastEventSeq=0L;page=0;cursors=emptyList();pendingLoad=""
                loadedLocationDevice="";locationSample=null;locationState=nativeLabel("已锁定","Locked")
            }
        }
        activity?.lifecycle?.addObserver(observer)
        onDispose{activity?.lifecycle?.removeObserver(observer)}
    }
    fun chooseOrigin(value:String){
        ControllerProfiles.select(context,value)
        selected=value;onSelectTab(0)
    }
    // Exactly one load at a time. A second user request is queued, never discarded.
    var peerBackupActive by remember(selected){mutableStateOf(false)}
    var peerBackupUntil by remember(selected){mutableLongStateOf(0L)}
    val peerBackupCursors=remember(selected){mutableMapOf<String,JSONObject?>()}

    fun load(mode:String="delta"){
        val api=client?:return
        if(!api.hasGrant() || (requireLocalUnlock && !localUnlocked))return
        if(mode=="delta" && page>0)return // Historical browsing is a stable window.
        if(busy){pendingLoad=mode;return}
        val initialPage=ControllerPagingPolicy.isInitialPage(mode,lastEventSeq)
        busy=true
        scope.launch {
            try {
                if(peerBackupActive&&System.currentTimeMillis()<peerBackupUntil)throw java.io.IOException("relay_retry_backoff")
                val data=withContext(Dispatchers.IO){
                    val d=api.api("/api/v1/devices")
                    val auth=api.api("/api/v1/auth/check")
                    val all=d.optJSONArray("devices")?:JSONArray()
                    val rawNodes=(0 until all.length()).mapNotNull{all.optJSONObject(it)}
                    var settingsError=""
                    val privateSettings=try{ControllerVaultSettings(api).load().settings}
                        catch(_:Exception){settingsError="私密 SIM 标签未完成同步，请刷新或升级中继；发送仍按固定 SIM 身份校验";null}
                    val nodes=if(privateSettings==null)rawNodes else rawNodes.map{ControllerVaultSettingsCrypto.decorate(it,privateSettings)}
                    val byId=nodes.associateBy{it.optString("id")}
                    val delta=mode=="delta" && !initialPage
                    // Read the sequence watermark *before* the latest-time page.
                    // Concurrent uploads can then safely be replayed as delta.
                    val highWater=if(initialPage)
                        api.api("/api/v1/events?latest=1&limit=1").optLong("nextSince",0L)
                        else 0L
                    val requested=if(mode=="older")page+1 else 0
                    val cursor=if(requested>0)cursors.getOrNull(requested-1) else null
                    if(mode=="older" && cursor==null)
                        throw IllegalStateException("历史游标已失效，请返回最新短信重试")
                    val suffix=if(cursor!=null)
                        "&beforeTime=${cursor.first}&beforeSeq=${cursor.second}" else ""
                    val result=ArrayList<ControllerLoadBatch>()
                    var sequence=lastEventSeq
                    val vault=api.vault()
                    try {
                        // 50 bounded ciphertext events per batch. Up to eight batches
                        // each refresh; remaining events resume from the ACKed cursor.
                        val rounds=if(delta)8 else 1
                        for(batchIndex in 0 until rounds){
                            val events=if(delta)
                                api.api("/api/v1/events?since=$sequence&scope=sms&limit=50")
                            else api.api("/api/v1/events?order=occurred&scope=sms&limit=50"+suffix)
                            val rows=events.optJSONArray("events")?:JSONArray()
                            if(rows.length()>50)throw IllegalStateException("Relay batch exceeds negotiated limit")
                            val messages=JSONArray()
                            var failures=0
                            var highest=sequence
                            for(i in 0 until rows.length()){
                                val item=rows.optJSONObject(i)?:throw IllegalStateException("Malformed event")
                                val eventSeq=item.optLong("seq",0)
                                if(eventSeq<=0)throw IllegalStateException("Invalid event sequence")
                                if(delta && eventSeq<=highest)
                                    throw IllegalStateException("Non-monotonic delta sequence")
                                highest=maxOf(highest,eventSeq)
                                if(!item.optString("kind").startsWith("sms."))continue
                                val node=byId[item.optString("deviceId")]
                                var plaintext=JSONObject()
                                var failed=false
                                try{
                                    if(node==null)throw SecurityException("Unknown node")
                                    plaintext=api.decryptEvent(item,node,vault)
                                }catch(_:Exception){failed=true;failures++}
                                val kind=item.optString("kind")
                                val direction=plaintext.optString("direction")
                                val inbound=kind=="sms.received"||direction=="in"||
                                    (kind=="sms.history"&&direction!="out")
                                val sender=if(inbound)plaintext.optString("sender") else plaintext.optString("recipient")
                                val address=sender.ifBlank{plaintext.optString("sender",plaintext.optString("recipient","未知"))}
                                val ch=plaintext.optString("channelId")
                                val rev=plaintext.optInt("channelRevision")
                                val provenance=ControllerSourceLabel.name(node,ch,rev,plaintext.optString("simTag"))
                                val otp=plaintext.optJSONObject("otp")?.optString("value").orEmpty()
                                // Do not coalesce separate devices/SIM revisions
                                // merely because their phone number is the same.
                                val thread=ControllerConversation.key(item.optString("deviceId"),ch,rev,address)
                                messages.put(JSONObject().put("id",item.optString("deviceId")+":"+item.optString("eventId"))
                                    .put("thread",thread).put("sender",plaintext.optString("contactName").ifBlank{address}.take(100))
                                     .put("address",address.take(120))
                                    .put("body",if(failed)"" else plaintext.optString("body").take(4000))
                                    .put("timestamp",item.optLong("occurredAt")).put("inbound",inbound)
                                    .put("device",node?.optString("name")?.take(100)?:"未知设备")
                                    .put("sim",provenance.take(90))
                                    .put("sourceId",(item.optString("deviceId")+"|"+ch+"|"+rev).take(160))
                                    .put("deviceId",item.optString("deviceId")).put("channelId",ch).put("channelRevision",rev)
                                    .put("otp",otp.take(20)).put("failed",failed))
                            }
                            // A single SMS may contain many escapable characters.
                            // Split after JSON encoding, not just by event count.
                            // Only the final fragment may advance the event cursor.
                            val fragments=ArrayList<JSONArray>()
                            var fragment=JSONArray()
                            var encodedSize=256
                            for(j in 0 until messages.length()){
                                val entry=messages.getJSONObject(j)
                                val length=entry.toString().length+1
                                if(fragment.length()>0 && encodedSize+length>400_000){
                                    fragments.add(fragment);fragment=JSONArray();encodedSize=256
                                }
                                fragment.put(entry);encodedSize+=length
                            }
                            fragments.add(fragment)
                            for(j in fragments.indices){
                                val final=j==fragments.lastIndex
                                val payload=JSONObject().put("type","snapshot").put("v",1)
                                    .put("messages",fragments[j])
                                    .put("unreadable",if(final)failures else 0)
                                    .put("hasMore",events.optBoolean("hasMore"))
                                    .put("hasNewer",requested>0).put("incremental",delta)
                                result.add(ControllerLoadBatch(payload.toString(),
                                    if(final)highest else sequence,
                                    events.optLong("nextBeforeTime"),events.optLong("nextBeforeSeq"),
                                    if(final)failures else 0,final,j>0))
                            }
                            sequence=highest
                            if(!delta || rows.length()<50)break
                        }
                    }finally{vault.fill(0)}
                    // A purge/reset may race the page request itself. Verify the
                    // metadata again before publishing any decrypted batch.
                    val verified=api.api("/api/v1/devices").getJSONArray("devices")
                    val verifiedNodes=(0 until verified.length()).map{verified.getJSONObject(it)}
                    if(ControllerHistoryScope.fingerprint(nodes)!=ControllerHistoryScope.fingerprint(verifiedNodes))
                        throw ControllerSearchScopeChanged()
                    ControllerLoadResult(nodes,auth.optBoolean("totpRequired",true),result,highWater,settingsError)
                }
                if(!api.hasGrant()||(requireLocalUnlock && !localUnlocked))return@launch
                if(peerBackupActive){inboxPrivacy.clear();peerBackupActive=false;peerBackupCursors.clear()}
                if(inboxPrivacy.observe(data.devices)){
                    lastEventSeq=0L;page=0;cursors=emptyList();unreadable=0;historySearch=null
                    devices=data.devices;pendingLoad="latest"
                    error=nativeLabel("短信范围已变化，正在重新读取最新历史","SMS scope changed; reloading current history")
                    return@launch
                }
                // Main-thread ACK: only successfully accepted decrypted content
                // allows an event cursor or historical-page index to move.
                for(batch in data.batches){
                    if(!inbox.accept(batch.payload,append=mode=="older" || (mode=="delta" && !initialPage) || batch.appendFragment,
                                     preferOlder=mode=="older"))
                        throw IllegalStateException("短信批次未接收；游标未推进，可安全重试")
                    if(mode=="delta" && !initialPage && batch.finalFragment)
                        lastEventSeq=maxOf(lastEventSeq,batch.sequence,data.highWater)
                    else if(mode=="older" && batch.finalFragment){
                        page+=1
                        if(batch.nextTime>0 && batch.nextSeq>0)
                            cursors=cursors.take(page)+listOf(batch.nextTime to batch.nextSeq)
                    }else if(initialPage && batch.finalFragment){
                        page=0
                        cursors=if(batch.nextTime>0 && batch.nextSeq>0)
                            listOf(batch.nextTime to batch.nextSeq) else emptyList()
                        lastEventSeq=maxOf(lastEventSeq,data.highWater)
                    }
                    if(initialPage)unreadable=batch.unreadable
                    else unreadable+=batch.unreadable
                }
                devices=data.devices
                privateSettingsError=data.settingsError
                inbox.relabel(devices)
                selectedDevice=selectedDevice?.let{old->devices.firstOrNull{it.optString("id")==old.optString("id")}}
                secondFactorTotp=data.totpRequired
                authorized=true;error=""
            }catch(e:Exception){
                error=e.message?:"无法连接管理中心"
                if(e !is SecurityException && selected!=null){
                    val peers=PeerHubGateway.linked(context,selected!!)
                    if(peers.isNotEmpty())try{
                        val fallback=withContext(Dispatchers.IO){
                            val messages=JSONArray();var more=false;var accepted=0
                            val reachable=mutableListOf<JSONObject>()
                            for(peer in peers){
                                val peerId=peer.getString("id")
                                if(mode=="older"&&peerBackupActive&&peerBackupCursors.containsKey(peerId)&&peerBackupCursors[peerId]==null)continue
                                val request=JSONObject().put("action","sms.page").put("limit",100)
                                if(mode=="older"&&peerBackupActive)peerBackupCursors[peerId]?.let{request.put("cursor",it)}
                                val result=runCatching{PeerHubGateway.request(context,peerId,UUID.randomUUID().toString(),request,false)}.getOrNull()?:continue
                                if(result.optString("state")!="succeeded")continue
                                accepted++
                                val relayId=peer.optString("relayDeviceId")
                                val rows=result.optJSONArray("messages")?:JSONArray()
                                for(i in 0 until rows.length()){
                                    val row=rows.getJSONObject(i)
                                    val channel=row.optString("channelId");val channelRevision=row.optInt("channelRevision",0)
                                    row.put("deviceId",relayId)
                                    if(channel.isNotBlank()&&channelRevision>0){
                                        row.put("sourceId","$relayId|$channel|$channelRevision")
                                        row.put("thread",ControllerConversation.key(relayId,channel,channelRevision,row.optString("address")))
                                    }
                                    messages.put(row)
                                }
                                val status=runCatching{PeerHubGateway.request(context,peerId,UUID.randomUUID().toString(),JSONObject().put("action","device.state"),false)}.getOrNull()
                                status?.optJSONObject("device")?.let{state->
                                    val previous=devices.firstOrNull{it.optString("id")==relayId}
                                    reachable.add(JSONObject().put("id",relayId).put("name",previous?.optString("name")?:peer.optString("name")).put("online",true).put("state",state).put("peerSendGranted",com.blackkcold.simhub.p2p.PeerGrantPolicy.allows(peer,"sms.send",false)))
                                }
                                peerBackupCursors[peerId]=if(result.optBoolean("hasMore"))result.optJSONObject("cursor") else null
                                more=more||result.optBoolean("hasMore")
                            }
                            if(accepted==0)throw java.io.IOException("已授权 P2P 节点也不可达")
                            JSONObject().put("type","snapshot").put("v",1).put("messages",messages).put("hasMore",more).toString() to reachable
                        }
                        if(!api.hasGrant()||(requireLocalUnlock&&!localUnlocked))return@launch
                        if(!peerBackupActive||mode!="older")inboxPrivacy.clear()
                        if(!inbox.accept(fallback.first,append=peerBackupActive&&mode=="older",preferOlder=mode=="older"))throw java.io.IOException("P2P 短信批次未接收")
                        devices=fallback.second
                        if(!peerBackupActive){page=0;cursors=emptyList();lastEventSeq=0}
                        if(mode=="older")page++
                        peerBackupActive=true;peerBackupUntil=System.currentTimeMillis()+20000
                        error="Relay 暂不可达，已切换到独立授权的 P2P；云端管理待 Relay 恢复"
                    }catch(backup:Exception){error=backup.message?:error}
                }
                if(e is ControllerSearchScopeChanged){
                    inboxPrivacy.clear();historySearch=null;lastEventSeq=0L;page=0;cursors=emptyList();unreadable=0
                    pendingLoad="latest"
                    error=nativeLabel("设备或短信清除状态已变化，旧结果已清除","Device or SMS purge state changed; previous results were cleared")
                }else if(e is SecurityException){
                    authorized=false;inboxPrivacy.clear();devices=emptyList();historySearch=null
                    lastCommandId="";lastCommandState="";lastEventSeq=0
                }
            }finally{busy=false}
        }
    }
    fun loadLocation(device:JSONObject){
        val api=client?:return
        if(!authorized || (requireLocalUnlock && !localUnlocked) || locationLoading)return
        val id=device.optString("id")
        if(id.isEmpty())return
        locationLoading=true;locationState=nativeLabel("正在安全读取…","Loading encrypted location…")
        scope.launch {
            try{
                val sample=withContext(Dispatchers.IO){
                    val envelope=api.api("/api/v1/devices/"+Uri.encode(id)+"/location")
                        .optJSONObject("location") ?: return@withContext null
                    if(envelope.optString("deviceId")!=id)throw SecurityException("Location identity mismatch")
                    val vault=api.vault()
                    try {
                        ControllerLocationFacts.parse(api.decryptEvent(envelope,device,vault),envelope)
                            ?: throw IllegalStateException("Invalid location coordinates")
                    }finally{vault.fill(0)}
                }
                if(selectedDevice?.optString("id")==id && authorized && (!requireLocalUnlock || localUnlocked)){
                    locationSample=sample;loadedLocationDevice=id
                    locationState=if(sample==null)nativeLabel("没有已保存的加密位置","No encrypted position saved")
                        else nativeLabel("最近一次位置快照","Last recorded location")
                }
            }catch(error:Exception){
                if(selectedDevice?.optString("id")==id && authorized){
                    locationSample=null;loadedLocationDevice=id
                    locationState=nativeLabel("位置读取或解密失败","Location read/decryption failed")
                }
            }finally{locationLoading=false}
        }
    }
    fun refreshDelta(){load("delta")}
    fun loadOlderPage(){load("older")}
    fun navigateToLatest(){load("latest")}
    /** Remote commands are E2EE encrypted, idempotent and acknowledged asynchronously. */
    fun queueDeviceAction(device:JSONObject,action:String,credential:String?=null,channelIndex:Int=-1){
        if((action.startsWith("ota-") || action=="restore-history") && credential==null){
            pendingSensitiveTask=device to action
            sensitiveCredential=""
            return
        }
        if(actionBusy || !authorized || (requireLocalUnlock && !localUnlocked))return
        val commandType=when(action){
            "sync-recent"->"sms.sync_recent"
            "sync-older"->"sms.sync_older"
            "restore-history"->"sms.restore_history"
            "refresh"->"device.refresh_state"
            "location-once"->"device.location_once"
            "diagnostics"->"diagnostics.request"
            "ota-install"->"ota.install"
            "ota-cancel"->"ota.cancel"
            "network-enable"->"device.network_policy"
            "network-disable"->"device.network_policy"
            else->return
        }
        val state=device.optJSONObject("state")?:JSONObject()
        if(action=="location-once" && (
            state.optBoolean("locationSharingEnabled")!=true ||
            state.optBoolean("locationRemoteAllowed")!=true)){
            actionError="远程定位需要在 SIM 节点本机开启授权";return
        }
        if(action.startsWith("ota-") && (
            device.optString("nodeType")!="android" || !state.optBoolean("remoteOtaSupported") ||
            !(state.optInt("sdk")>=36 || state.optBoolean("remoteOtaDeveloperOverride")) ||
            !state.optBoolean("remoteOtaAuthorized") || !state.optBoolean("remoteOtaInstallPermission"))) {
            actionError="节点不满足远程更新能力或授权条件";return
        }
        if(action=="restore-history" && device.optInt("appVersionCode",state.optInt("appVersionCode",0))<50){
            actionError="节点版本暂不支持历史恢复，请先升级";return
        }
        if(action=="ota-cancel" && state.optString("remoteOtaStage") !in
            listOf("checking","downloading","verified"))return
        actionError="";actionBusy=true
        scope.launch{
            try{
                val (commandId,record)=withContext(Dispatchers.IO){
                    val api=client?:throw SecurityException("管理授权已失效")
                    val deviceId=device.getString("id")
                    val id=UUID.randomUUID().toString()
                    val now=System.currentTimeMillis()/1000
                    val energy=state.optString("effectiveEnergyMode",
                        state.optString("energyMode","balanced"))
                    val minTtl=if(!state.optBoolean("foregroundRelay") || energy=="eco")1200L
                        else if(energy=="balanced")300L else 180L
                    val end=now+maxOf(if(action=="ota-install")3600L else 900L,minTtl)
                    val payload=JSONObject().put("v",2).put("action",commandType)
                        .put("commandId",id).put("issuedAt",now).put("expiresAt",end)
                    if(action=="sync-recent" || action=="sync-older")payload.put("maxMessages",100)
                    if(action=="ota-install")payload.put("targetVersion","latest")
                    if(action.startsWith("network-")){
                        val enabled=action=="network-enable"
                        payload.put("enabled",enabled)
                        if(enabled){
                            val channel=ControllerNodePolicy.channels(device).optJSONObject(channelIndex)
                                ?:throw IllegalStateException("请选择有效 SIM 通道")
                            payload.put("channelId",channel.optString("id")
                                .ifBlank{channel.optString("channelId")})
                            payload.put("channelRevision",channel.optInt("revision",
                                channel.optInt("channelRevision",1)))
                            if(payload.optString("channelId").isBlank())
                                throw IllegalStateException("SIM 通道 ID 不可用")
                        }
                    }
                    val cipher=api.encryptCommand(device,id,commandType,now,end,payload)
                    val body=JSONObject().put("commandId",id).put("idempotencyKey",id)
                        .put("type",commandType).put("createdAt",now)
                        .put("expiresAt",end).put("ciphertext",cipher)
                    val needsElevation=action.startsWith("ota-") || action=="restore-history" || action.startsWith("network-")
                    // Durable encrypted intent exists before any elevation/POST side effect.
                    val record=ControllerOperationCoordinator.forClient(api).execute(
                        ControllerOperationSpec(
                            type=commandType,
                            subjectId=deviceId,
                            method="POST",
                            path="/api/v1/devices/"+Uri.encode(deviceId)+"/commands",
                            body=body,
                            operationId=id,
                            requiresElevation=needsElevation,
                            initialEvidence=JSONObject().put("commandId",id).put("requested",true)
                        ),
                        credential=credential,
                        totp=secondFactorTotp
                    )
                    id to record
                }
                lastCommandId=commandId;lastCommandPeer="";lastCommandDevice=device.optString("name")
                val canonical=record.optString("canonicalState")
                val canonicalKnown=OperationContract.isCanonical(canonical)
                val outcome=if(canonicalKnown)OperationContract.outcomeFor(canonical) else ""
                lastCommandState=ControllerOperationRules.summary(record)
                if(!canonicalKnown||record.optString("localPhase")!="observed"||
                    !(outcome=="success"||outcome=="pending")){
                    actionError=ControllerOperationRules.summary(record)
                }else{
                    actionError=""
                    lastCommandState="任务已入队，等待设备领取及最终 ACK · "+ControllerOperationRules.summary(record)
                }
                operationRows=withContext(Dispatchers.IO){ControllerOperationJournal(api=client!!).list()}
                operationNotice=ControllerOperationRules.summary(record)+" · "+record.optString("operationId")
                sendJournalTick++;commandTick++
            }catch(e:Exception){actionError=e.message?:"任务下发失败，请检查网络及设备状态"}
            finally{actionBusy=false}
        }
    }
    LaunchedEffect(busy,pendingLoad){
        if(!busy && pendingLoad.isNotBlank()){
            val next=pendingLoad;pendingLoad=""
            load(next)
        }
    }
    LaunchedEffect(selected,visible,localUnlocked,requireLocalUnlock){
        if(visible && (!requireLocalUnlock || localUnlocked) && client?.hasGrant()==true){
            authorized=true;refreshDelta()
        }
    }
    LaunchedEffect(selected,visible,authorized,localUnlocked,requireLocalUnlock){
        if(visible && authorized && (!requireLocalUnlock || localUnlocked))while(true){
            delay(60000)
            if(!busy){
                if(peerBackupActive){if(page==0)refreshDelta()}
                else if(page==0)refreshDelta()
                else try{
                    // Deep history keeps its cursor, but must still observe remote
                    // privacy changes instead of retaining erased rows indefinitely.
                    val latest=withContext(Dispatchers.IO){
                        val rows=client!!.api("/api/v1/devices").getJSONArray("devices")
                        (0 until rows.length()).map{rows.getJSONObject(it)}
                    }
                    if(inboxPrivacy.observe(latest)){
                        lastEventSeq=0L;page=0;cursors=emptyList();unreadable=0;historySearch=null
                        devices=latest;pendingLoad="latest"
                        error=nativeLabel("短信范围已变化，正在重新读取最新历史","SMS scope changed; reloading current history")
                    }
                }catch(failure:Exception){
                    if(failure is kotlinx.coroutines.CancellationException)throw failure
                    error=nativeLabel("历史隐私状态暂未确认，请刷新重试","History privacy status could not be refreshed; please retry")
                    if(failure is SecurityException||failure is ControllerSecureClient.ApiFailure&&failure.status in listOf(401,403)){
                        authorized=false;inboxPrivacy.clear();devices=emptyList();historySearch=null
                        lastEventSeq=0L;page=0;cursors=emptyList()
                    }
                }
            }
        }
    }
    LaunchedEffect(selected,visible,authorized,tab,localUnlocked){
        if(!visible || !authorized || tab!=3 || (requireLocalUnlock && !localUnlocked))return@LaunchedEffect
        val api=client?:return@LaunchedEffect
        try{
            val (pool,audits)=withContext(Dispatchers.IO){
                val p=api.api("/api/v1/pool")
                val a=api.api("/api/v1/audit?limit=12").optJSONArray("audit")?:JSONArray()
                p to (0 until a.length()).mapNotNull{a.optJSONObject(it)}
            }
            poolStatus=pool;auditRows=audits;adminOverviewError=""
        }catch(e:Exception){adminOverviewError=e.message?:"管理记录读取失败"}
    }
    LaunchedEffect(pairing,selected,visible){
        if(!visible)return@LaunchedEffect
        val api=client?:return@LaunchedEffect
        while(pairing!=null && !api.hasGrant()){
            delay(2400)
            try{
                if(withContext(Dispatchers.IO){api.pollPairing()}){
                    authorized=true;pairing=null;refreshDelta();break
                }
            }catch(e:Exception){error=e.message?:"配对失败";pairing=null;break}
        }
    }
    LaunchedEffect(refreshTick){if(refreshTick>0 && visible && authorized && (!requireLocalUnlock || localUnlocked))refreshDelta()}
    // Command progress is durable on Relay, not an ephemeral two-minute poll.
    // Continue observing queued/ACKed commands across Eco-mode wakeups and app restarts.
    LaunchedEffect(selected,visible,authorized,localUnlocked,requireLocalUnlock,commandTick){
        val api=client?:return@LaunchedEffect
        if(!visible || !authorized || (requireLocalUnlock && !localUnlocked))return@LaunchedEffect
        while(true){
            if(!busy){
                try{
                    if(lastCommandPeer.isNotEmpty()&&lastCommandId.isNotEmpty()){
                        val status=withContext(Dispatchers.IO){ControllerSendCoordinator.forClient(api).refresh(lastCommandId)}
                        lastCommandState=ControllerSendFacts.summary(status)
                        sendJournalTick++
                    }
                    val (recent,operations)=withContext(Dispatchers.IO){
                        val recent=api.api("/api/v1/commands/recent?limit=50").optJSONArray("commands")?:JSONArray()
                        ControllerSendCoordinator.forClient(api).observe((0 until recent.length()).mapNotNull{recent.optJSONObject(it)})
                        // Reuse this existing observation loop for GET-only recovery
                        // of outstanding direct actions; no duplicate polling loop.
                        ControllerOperationCoordinator.forClient(api).reconcileOutstanding()
                        recent to ControllerOperationJournal(api=api).list()
                    }
                    operationRows=operations
                    commandHistory=(0 until recent.length()).mapNotNull{recent.optJSONObject(it)}
                    sendJournalTick++
                    commandHistoryError=""
                    val current=commandHistory.firstOrNull{it.optString("commandId")==lastCommandId}
                    val direct=operationRows.firstOrNull{it.optString("operationId")==lastCommandId}
                    if(direct!=null&&lastCommandPeer.isEmpty())
                        lastCommandState=ControllerOperationRules.summary(direct)
                    else if(current!=null&&lastCommandPeer.isEmpty())
                        lastCommandState=ControllerCommandProgress.describe(current)
                }catch(e:Exception){
                    commandHistoryError=e.message?:"任务状态暂不可用，稍后将继续重试"
                }
            }
            // Active tasks deserve timely progress without permanent high-rate polling.
            val awaiting=commandHistory.any{it.optString("state") in
                listOf("queued","dispatched","submitted")}
            delay(if(awaiting)15000L else 60000L)
        }
    }
    if(!visible)return
    if(requireLocalUnlock && !localUnlocked && authorized){
        Box(modifier.fillMaxSize(),contentAlignment=Alignment.Center){
            Column(Modifier.padding(24.dp).widthIn(max=430.dp),
                verticalArrangement=Arrangement.spacedBy(14.dp),
                horizontalAlignment=Alignment.CenterHorizontally){
                HubIcon(R.drawable.ic_hub_shield,Modifier.size(44.dp))
                Text(hubLabel("管理中心已锁定","Management center locked"),
                    style=MaterialTheme.typography.titleLarge)
                Text(hubLabel("使用系统身份验证继续访问加密短信与设备管理。",
                    "Authenticate with your device to view encrypted messages and manage nodes."))
                if(localAuthError.isNotEmpty())Text(localAuthError,color=MaterialTheme.colorScheme.error)
                Button(onClick={authenticateLocal()},modifier=Modifier.fillMaxWidth()){
                    Text(hubLabel("使用系统指纹或锁屏解锁","Unlock with device authentication"))
                }
            }
        }
        return
    }
    Column(modifier.fillMaxSize()) {
        if(tab==2 || tab==3)PeerEntryCard()
        if(selected==null){
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center){
                Column(Modifier.padding(24.dp),horizontalAlignment=Alignment.CenterHorizontally){
                    HubIcon(R.drawable.ic_hub_shield,Modifier.size(44.dp))
                    Spacer(Modifier.height(18.dp))
                    Text(hubLabel("连接管理中心","Connect management center"),style=MaterialTheme.typography.titleLarge)
                    Spacer(Modifier.height(12.dp))
                    Button(onClick=onScan){Text(hubLabel("扫描配置二维码","Scan configuration QR"))}
                    TextButton(onClick={add=true}){Text(hubLabel("输入管理地址","Enter management URL"))}
                }
            }
        }else if(!authorized){
            Box(Modifier.weight(1f),contentAlignment=Alignment.Center){
                Column(Modifier.padding(22.dp).widthIn(max=460.dp),
                    verticalArrangement=Arrangement.spacedBy(14.dp)){
                    HubIcon(R.drawable.ic_hub_shield,Modifier.size(40.dp))
                    Text(hubLabel("安全授权管理终端","Authorize controller securely"),style=MaterialTheme.typography.titleLarge)
                    Text(hubLabel("在本机浏览器中登录管理后台（可使用已注册的 Passkey/指纹），解锁共享 Vault 后批准此手机。无需第二台设备。",
                        "Sign in in this phone’s browser, unlock the shared Vault, and approve this device. No second phone is required."),
                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                    if(pairing!=null){
                        Text(hubLabel("配对码  ","Pairing code  ")+pairing!!.code,
                            style=MaterialTheme.typography.headlineMedium)
                        OutlinedButton(onClick={
                            val clipboard=context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val clip=ClipData.newPlainText("SIM Hub 一次性配对码",pairing!!.code)
                            if(Build.VERSION.SDK_INT>=33){
                                clip.description.extras=android.os.PersistableBundle().apply{
                                    putBoolean(ClipDescription.EXTRA_IS_SENSITIVE,true)
                                }
                            }
                            clipboard.setPrimaryClip(clip)
                        },modifier=Modifier.fillMaxWidth()) { Text(hubLabel("复制配对码，粘贴到本机浏览器","Copy pairing code for this phone’s browser")) }
                        Text("终端指纹：${client?.identityFingerprint()}",
                            style=MaterialTheme.typography.labelSmall)
                        Text(hubLabel("请在本机浏览器打开后台：连接管理手机 → 待授权终端，核对本页配对码并批准。返回 App 后会自动完成加密授权。",
                            "Open the management website in this phone’s browser, approve the pending controller after checking its pairing code, then return to the app."),
                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                        Button(onClick={
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                Uri.parse(selected + "/?controller=local")))
                        },modifier=Modifier.fillMaxWidth()) { Text(hubLabel("在本机浏览器认证并批准","Approve in browser")) }
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    }else{
                        if(client?.hasGrant()==true)OutlinedButton(onClick={
                            authorized=true;refreshDelta()
                        },modifier=Modifier.fillMaxWidth()){Text("重试已授权终端连接")}
                        Button(enabled=!busy && client?.hasGrant()!=true,onClick={
                            busy=true;scope.launch {
                                try{pairing=withContext(Dispatchers.IO){
                                    client!!.beginPairing(android.os.Build.MANUFACTURER+" "+android.os.Build.MODEL)
                                };error=""}catch(e:Exception){error=e.message?:"无法发起配对"}
                                finally{busy=false}
                            }
                        },modifier=Modifier.fillMaxWidth()){Text(hubLabel("申请管理终端授权","Request device authorization"))}
                    }
                    if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
                }
            }
        }else{
            if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error,
                modifier=Modifier.padding(horizontal=16.dp,vertical=6.dp))
            if(operationNotice.isNotBlank())Text(operationNotice,
                style=MaterialTheme.typography.labelSmall,
                color=MaterialTheme.colorScheme.primary,
                modifier=Modifier.padding(horizontal=16.dp,vertical=4.dp))
            if(tab==0){
                LazyColumn(Modifier.weight(1f),
                    contentPadding=PaddingValues(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
                                HubIcon(R.drawable.ic_hub_dashboard,Modifier.size(31.dp),MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)){
                                    Text(hubLabel("管理中心","Management center"),
                                        style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
                                    Text(Uri.parse(selected.orEmpty()).host?:selected.orEmpty(),
                                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                StatePill(hubLabel("E2EE 已授权","E2EE authorized"),true)
                            }
                        }
                    }
                    item{
                        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            ControllerMetric(hubLabel("设备总数","Total nodes"),devices.size.toString(),
                                R.drawable.ic_hub_devices,Modifier.weight(1f))
                            ControllerMetric(hubLabel("在线设备","Online nodes"),devices.count{it.optBoolean("online")}.toString(),
                                R.drawable.ic_hub_network,Modifier.weight(1f))
                        }
                    }
                    item{
                        Row(horizontalArrangement=Arrangement.spacedBy(10.dp)){
                            ControllerMetric(hubLabel("已加载短信","Loaded SMS"),inbox.messages.size.toString(),
                                R.drawable.ic_hub_messages,Modifier.weight(1f))
                            ControllerMetric(hubLabel("待处理任务","Pending tasks"),
                                commandHistory.count{it.optString("state") in listOf("queued","dispatched","submitted")}.toString(),
                                R.drawable.ic_hub_tasks,Modifier.weight(1f))
                        }
                    }
                    if(unreadable>0)item{
                        HubCard(Modifier.fillMaxWidth()){
                            Text(hubLabel("部分短信无法解密","Messages could not be decrypted"),
                                color=MaterialTheme.colorScheme.error)
                            Text(hubLabel("请检查历史设备密钥。","Check historical node keys."),
                                style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            HubSectionTitle(hubLabel("快捷操作","Quick actions"))
                            Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                FilledTonalButton(onClick={onSelectTab(1)},modifier=Modifier.weight(1f)){
                                    HubIcon(R.drawable.ic_hub_messages,Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(hubLabel("短信","Inbox"))
                                }
                                FilledTonalButton(onClick={onSelectTab(2)},modifier=Modifier.weight(1f)){
                                    HubIcon(R.drawable.ic_hub_devices,Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(hubLabel("设备","Devices"))
                                }
                            }
                            if(devices.any{ControllerNodePolicy.canSend(it)})
                                OutlinedButton(onClick={showWrite=true},modifier=Modifier.fillMaxWidth()){
                                    HubIcon(R.drawable.ic_hub_send,Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(hubLabel("发送加密短信","Send encrypted SMS"))
                                }
                            OutlinedButton(onClick={refreshDelta()},modifier=Modifier.fillMaxWidth()){
                                Text(hubLabel("刷新加密数据","Refresh encrypted data"))
                            }
                        }
                    }
                    if(client!=null)item{
                        ControllerSendCenter(client,sendJournalTick,{id->
                            resumeSendId=id;composeReply=null;showWrite=true
                        },secondFactorTotp)
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                                Text(hubLabel("远程任务","Remote tasks"),
                                    style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold,
                                    modifier=Modifier.weight(1f))
                                IconButton(onClick={commandTick++}){
                                    HubIcon(R.drawable.ic_hub_sync,description=hubLabel("刷新任务","Refresh tasks"))
                                }
                            }
                            if(commandHistoryError.isNotEmpty())
                                Text(commandHistoryError,color=MaterialTheme.colorScheme.error)
                            if(commandHistory.isEmpty())
                                Text(hubLabel("暂无任务","No recent tasks"))
                            commandHistory.take(if(expandCommands)50 else 5).forEachIndexed{index,cmd->
                                if(index>0)HorizontalDivider()
                                ControllerTaskRow(cmd)
                            }
                            if(commandHistory.size>5)TextButton(onClick={expandCommands=!expandCommands}){
                                Text(if(expandCommands)hubLabel("收起","Show fewer") else hubLabel("全部任务","All tasks"))
                            }
                        }
                    }
                }
            }else if(tab==1){
                Box(Modifier.weight(1f)){
                    if(!inbox.unlocked && busy){
                        Box(Modifier.fillMaxSize(),contentAlignment=Alignment.Center){
                            Column(horizontalAlignment=Alignment.CenterHorizontally){
                                CircularProgressIndicator()
                                Spacer(Modifier.height(12.dp))
                                Text(hubLabel("正在验证终端并加载加密短信","Authenticating and loading encrypted SMS"))
                            }
                        }
                    }else NativeControllerInbox(inbox,
                        onRefresh={refreshDelta()},
                        onOlder={loadOlderPage()},
                        onNewer={navigateToLatest()},
                        onOpenLogin={refreshDelta()},
                        onWrite={showWrite=true},
                         onReply={sms->
                             composeReply=ControllerSendDraft(sms.deviceId,sms.channelId,sms.channelRevision,sms.address,"")
                             resumeSendId=null;showWrite=true
                         },
                         canCompose=devices.any{ControllerNodePolicy.canSend(it)},
                         isLoading=busy,onSearchAll={historySearch=it})
                }
            }else if(tab==2){
                LazyVerticalGrid(columns=GridCells.Adaptive(300.dp),modifier=Modifier.weight(1f),
                    contentPadding=PaddingValues(16.dp),
                    horizontalArrangement=Arrangement.spacedBy(12.dp),
                    verticalArrangement=Arrangement.spacedBy(12.dp)){
                    item(span={GridItemSpan(maxLineSpan)}){
                        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically){
                            Column(Modifier.weight(1f)){
                                Text(hubLabel("已连接设备","Connected devices"),
                                    style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
                                Text(devices.size.toString()+hubLabel(" 台设备"," nodes"),
                                    style=MaterialTheme.typography.bodySmall,
                                    color=MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick={refreshDelta()}){
                                HubIcon(R.drawable.ic_hub_sync,description=hubLabel("刷新设备","Refresh devices"))
                            }
                        }
                    }
                    if(privateSettingsError.isNotBlank())item(span={GridItemSpan(maxLineSpan)}){
                        Text(privateSettingsError,color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                    }
                    item(span={GridItemSpan(maxLineSpan)}){
                        OutlinedButton(onClick={
                            context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                Uri.parse(selected+"/")))
                        },modifier=Modifier.fillMaxWidth()){
                            HubIcon(R.drawable.ic_hub_add,Modifier.size(19.dp))
                            Spacer(Modifier.width(8.dp))
                            Text(hubLabel("添加 SIM 节点（网页安全配对）","Add SIM node (secure Web enrollment)"))
                        }
                    }
                    if(devices.isEmpty())item(span={GridItemSpan(maxLineSpan)}){
                        HubCard(Modifier.fillMaxWidth()){
                            Text(hubLabel("暂无已配对设备","No enrolled devices"))
                            Text(hubLabel("请在网页管理后台添加 SIM 节点。","Enroll SIM nodes in the web console."),
                                style=MaterialTheme.typography.bodySmall)
                        }
                    }
                    gridItems(devices,key={it.optString("id")}){device->
                        ControllerDeviceCard(device){
                            selectedDevice=device;actionError=""
                            loadedLocationDevice="";locationSample=null
                            locationState=nativeLabel("尚未读取","Not loaded")
                        }
                    }
                }
            }else{
                LazyColumn(Modifier.weight(1f),contentPadding=PaddingValues(16.dp),
                    verticalArrangement=Arrangement.spacedBy(12.dp)){
                    item{
                        Text(hubLabel("管理设置","Management settings"),
                            style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold)
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            Row(verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(9.dp)){
                                HubIcon(R.drawable.ic_hub_share,Modifier.size(22.dp),
                                    MaterialTheme.colorScheme.primary)
                                HubSectionTitle(hubLabel("共享短信池","Shared SMS pool"))
                            }
                            if(adminOverviewError.isNotBlank())
                                Text(adminOverviewError,style=MaterialTheme.typography.bodySmall,
                                    color=MaterialTheme.colorScheme.error)
                            val pool=poolStatus
                            if(pool==null)Text(hubLabel("读取管理空间状态中…","Loading shared-pool status…"),
                                style=MaterialTheme.typography.bodySmall)
                            else {
                                if(pool.optBoolean("rotationRequired"))
                                    Text(hubLabel("密钥轮换待完成：共享上传已暂停，请完成安全轮换。",
                                        "Key rotation pending; shared uploads are paused."),
                                        color=MaterialTheme.colorScheme.error)
                                InfoRow(hubLabel("密钥版本","Key epoch"),pool.optString("epoch","—"))
                                val members=pool.optJSONArray("members")?:JSONArray()
                                InfoRow(hubLabel("共享成员","Pool members"),members.length().toString())
                                for(i in 0 until members.length()){
                                    val member=members.optJSONObject(i)?:continue
                                    val linked=devices.firstOrNull{it.optString("id")==member.optString("id")}
                                    val memberName=linked?.optString("name")?.takeIf{it.isNotBlank()}
                                        ?:member.optString("name").ifBlank{"SIM Node"}
                                    val status=when {
                                        !member.optBoolean("requested")->hubLabel("待设备启用","Node not enabled")
                                        member.optBoolean("approved")->hubLabel("已授权","Authorized")
                                        else->hubLabel("等待批准","Awaiting approval")
                                    }
                                    InfoRow(memberName,status)
                                }
                            }
                        }
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            HubSectionTitle(hubLabel("安全审计记录","Security audit"))
                            if(auditRows.isEmpty())Text(hubLabel("暂无近期审计记录","No recent audit records"),
                                style=MaterialTheme.typography.bodySmall)
                            if(operationRows.isNotEmpty()){
                                HorizontalDivider(Modifier.padding(vertical=8.dp))
                                Text(hubLabel("本机操作日志","Local operation journal"),
                                    style=MaterialTheme.typography.labelLarge)
                                operationRows.take(3).forEach{row->
                                    Text(ControllerOperationRules.typeLabel(row.optString("type"))+" · "+
                                        ControllerOperationRules.summary(row)+" · "+row.optString("operationId").take(18),
                                        style=MaterialTheme.typography.bodySmall,
                                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            auditRows.take(8).forEach{entry->
                                Row(Modifier.fillMaxWidth().padding(vertical=5.dp),
                                    verticalAlignment=Alignment.CenterVertically,
                                    horizontalArrangement=Arrangement.spacedBy(8.dp)){
                                    HubIcon(R.drawable.ic_hub_shield,Modifier.size(16.dp),
                                        MaterialTheme.colorScheme.onSurfaceVariant)
                                    Column(Modifier.weight(1f)){
                                        Text(entry.optString("action").take(70),
                                            style=MaterialTheme.typography.bodySmall)
                                        val ts=entry.optLong("occurred_at",0L)
                                        if(ts>0)Text(android.text.format.DateFormat.format(
                                            "MM-dd HH:mm",ts*1000).toString(),
                                            style=MaterialTheme.typography.labelSmall,
                                            color=MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Text(entry.optString("result").take(16),
                                        style=MaterialTheme.typography.labelSmall)
                                }
                            }
                        }
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            Row(verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(11.dp)){
                                HubIcon(R.drawable.ic_hub_dashboard,Modifier.size(28.dp),
                                    MaterialTheme.colorScheme.primary)
                                Column(Modifier.weight(1f)){
                                    Text(hubLabel("管理空间","Workspace"),fontWeight=FontWeight.SemiBold)
                                    Text(Uri.parse(selected).host?:selected.orEmpty(),
                                        style=MaterialTheme.typography.bodySmall,
                                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                StatePill(hubLabel("已授权","Authorized"),true)
                            }
                            InfoRow(hubLabel("设备身份","Controller ID"),client?.controllerId()?.take(12).orEmpty()+"…")
                            HorizontalDivider(Modifier.padding(vertical=10.dp))
                            OutlinedButton(onClick={add=true},modifier=Modifier.fillMaxWidth()){
                                Text(hubLabel("添加管理地址","Add management URL"))
                            }
                            profiles.forEach{origin->
                                TextButton(onClick={chooseOrigin(origin)},
                                    modifier=Modifier.fillMaxWidth()){
                                    Text(Uri.parse(origin).host?:origin)
                                }
                            }
                        }
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            Row(verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(9.dp)){
                                HubIcon(R.drawable.ic_hub_shield,Modifier.size(24.dp),
                                    MaterialTheme.colorScheme.primary)
                                Text(hubLabel("安全与访问","Security & access"),
                                    style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment=Alignment.CenterVertically){
                                Column(Modifier.weight(1f)){
                                    Text(hubLabel("返回时验证身份","Require unlock on return"),
                                        fontWeight=FontWeight.Medium)
                                    Text(hubLabel("系统生物识别/锁屏是应用门禁，不是硬件认证绑定的 Vault 密钥。",
                                        "System unlock is an app gate, not an auth-bound Vault key."),
                                        style=MaterialTheme.typography.bodySmall,
                                        color=MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Switch(checked=requireLocalUnlock,onCheckedChange={enabled->
                                    if(enabled)authenticateLocal(enable=true)
                                    else{
                                        client?.setRequireLocalUnlock(false)
                                        requireLocalUnlock=false;localUnlocked=true
                                    }
                                })
                            }
                            HorizontalDivider(Modifier.padding(vertical=10.dp))
                            OutlinedButton(onClick={showReset=true},modifier=Modifier.fillMaxWidth()){
                                Text(hubLabel("撤销此手机的管理授权…","Revoke this controller…"))
                            }
                        }
                    }
                    item{
                        HubCard(Modifier.fillMaxWidth()){
                            Row(verticalAlignment=Alignment.CenterVertically,
                                horizontalArrangement=Arrangement.spacedBy(9.dp)){
                                HubIcon(R.drawable.ic_hub_tasks,Modifier.size(24.dp),
                                    MaterialTheme.colorScheme.primary)
                                Text(hubLabel("系统与版本","System & updates"),
                                    style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
                            }
                            InfoRow(hubLabel("Android 版本","Android app"),BuildConfig.VERSION_NAME)
                            InfoRow(hubLabel("Relay 版本","Relay version"),serverVersion)
                            OutlinedButton(onClick={
                                scope.launch{
                                    try{serverVersion=withContext(Dispatchers.IO){
                                        client!!.api("/api/v1/version").optString("version","未知")
                                    }}catch(e:Exception){error=e.message?:"版本检查失败"}
                                }
                            },modifier=Modifier.fillMaxWidth()){
                                Text(hubLabel("检查服务器版本","Check Relay version"))
                            }
                            OutlinedButton(onClick={
                                context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                                    Uri.parse(selected+"/")))
                            },modifier=Modifier.fillMaxWidth()){
                                Text(hubLabel("打开网页高级管理","Open advanced Web management"))
                            }
                        }
                    }
                }
            }

        }
    }
    if(add)AlertDialog(onDismissRequest={add=false},title={Text(hubLabel("添加管理空间","Add management space"))},
        text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
            OutlinedTextField(addUrl,{addUrl=it},label={Text("HTTPS 管理地址")},
                singleLine=true,modifier=Modifier.fillMaxWidth())
            TextButton(onClick={add=false;onScan()}){Text(hubLabel("扫描配置二维码","Scan configuration QR"))}
        }},confirmButton={TextButton(onClick={
            val origin=ControllerProfiles.add(context,addUrl)
            if(origin==null)error="请输入合法的 HTTPS 管理地址"
            else{profiles=ControllerProfiles.list(context);chooseOrigin(origin);addUrl="";add=false}
        }){Text(hubLabel("添加","Add"))}},dismissButton={TextButton(onClick={add=false}){Text(hubLabel("取消","Cancel"))}})
    if(showReset)AlertDialog(onDismissRequest={if(!busy){showReset=false;selfRevokeOperationId=null}},
        title={Text(hubLabel("清除本机授权？","Remove local authorization?"))},
        text={Column(verticalArrangement=Arrangement.spacedBy(10.dp)){
            Text("建议先撤销云端管理终端，再删除此手机的本地密钥。不会影响 SIM 节点短信。")
            OutlinedTextField(resetCredential,{resetCredential=it},
                label={Text(if(secondFactorTotp)"二次验证 TOTP（云端撤销）" else "管理员令牌（云端撤销）")},
                singleLine=true,visualTransformation=PasswordVisualTransformation())
            if(error.isNotEmpty())Text(error,color=MaterialTheme.colorScheme.error)
        }},
        confirmButton={
            TextButton(enabled=!busy&&(selfRevokeOperationId==null||resetCredential.isNotBlank()),onClick={
                val api=client?:return@TextButton
                busy=true
                scope.launch{
                    val operationIdForRevoke=selfRevokeOperationId?:UUID.randomUUID().toString()
                    try{
                        val credential=resetCredential
                        val retryId=selfRevokeOperationId
                        val operationId=operationIdForRevoke
                        val record=withContext(Dispatchers.IO){
                            val coordinator=ControllerOperationCoordinator.forClient(api)
                            if(retryId!=null){
                                coordinator.retry(retryId,credential.ifBlank{null},secondFactorTotp)
                            }else{
                                coordinator.execute(
                                    ControllerOperationSpec(
                                        type="controller.revoke",
                                        subjectKind="controller",
                                        subjectId=api.controllerId(),
                                        method="POST",
                                        path="/api/v1/controllers/revoke",
                                        body=JSONObject().put("controllerId",api.controllerId()),
                                        operationId=operationId,
                                        requiresElevation=credential.isNotBlank(),
                                        initialEvidence=JSONObject().put("controllerIdSafe",api.controllerId().take(24))
                                    ),
                                    credential=credential.ifBlank{null},
                                    totp=secondFactorTotp
                                )
                            }
                        }
                        val canonical=record.optString("canonicalState")
                        val succeeded=OperationContract.isCanonical(canonical)&&
                            OperationContract.outcomeFor(canonical)=="success"
                        if(!succeeded){
                            selfRevokeOperationId=record.optString("operationId").ifBlank{operationId}
                            error="无法确认云端撤销："+ControllerOperationRules.summary(record)+
                                " · 编号 "+record.optString("operationId")
                        }else{
                            val receiptId=record.optString("operationId")
                            api.localReset();authorized=false;inboxPrivacy.clear();devices=emptyList();historySearch=null
                            lastCommandId="";operationRows=emptyList();selfRevokeOperationId=null
                            operationNotice="已撤销云端管理终端 "+receiptId.take(12)+"…；本机加密操作记录与密钥已清除"
                            showReset=false;resetCredential="";error=""
                        }
                    }catch(e:Exception){
                        val pendingId=selfRevokeOperationId
                        if(pendingId==null){
                            val createdId=operationIdForRevoke
                            val persisted=withContext(Dispatchers.IO){
                                runCatching{ControllerOperationJournal(api=api).find(createdId)!=null}.getOrDefault(false)
                            }
                            if(persisted)selfRevokeOperationId=createdId
                        }
                        error="无法撤销云端授权："+(e.message?:"请检查网络或二次验证")
                    }
                    finally{busy=false}
                }
            }){Text(hubLabel("撤销云端并清除本机","Revoke on server and remove locally"))}
        },
        dismissButton={
            TextButton(onClick={
                // Explicit offline-only fallback; this does not revoke Relay access.
                client?.localReset();authorized=false;inboxPrivacy.clear();devices=emptyList();historySearch=null
                lastCommandId="";operationRows=emptyList();selfRevokeOperationId=null
                operationNotice="已仅清除此手机授权；云端撤销未确认，相关本机加密记录已随授权清除"
                resetCredential="";showReset=false
            }){Text(hubLabel("仅清除此手机","Remove only from this phone"))}
        })
    selectedDevice?.let{device->
        if(pendingSensitiveTask==null)Dialog(onDismissRequest={selectedDevice=null},
            properties=DialogProperties(usePlatformDefaultWidth=false)){
            Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background){
                ControllerDeviceDetails(device,busy=actionBusy,
                    lastStatus=if(lastCommandDevice==device.optString("name"))lastCommandState else "",
                    operationStatus=operationRows.firstOrNull{
                        it.optJSONObject("subject")?.optString("kind")=="device"&&
                            it.optJSONObject("subject")?.optString("id")==device.optString("id")
                    }?.let{ControllerOperationRules.summary(it)+" · "+it.optString("operationId")}.orEmpty(),
                    error=actionError,
                    onClose={selectedDevice=null;actionError="";
                        locationSample=null;loadedLocationDevice=""},
                    onAction={action->queueDeviceAction(device,action)},
                    onManage={action->
                        pendingManageAction=device to action
                        manageValue=device.optString("name")
                        manageCredential="";manageConfirm="";manageChannelIndex=-1;manageError=""
                        manageOperationId=null
                    },
                    onAdvanced={
                        context.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW,
                            Uri.parse(selected+"/")))
                    },
                    locationSample=if(loadedLocationDevice==device.optString("id"))locationSample else null,
                    locationStatus=locationState,
                    locationLoading=locationLoading,
                    onLocationLoad={loadLocation(device)},
                    onLocationOpen={
                        val sample=locationSample
                        if(sample!=null && loadedLocationDevice==device.optString("id")){
                            context.startActivity(android.content.Intent(
                                android.content.Intent.ACTION_VIEW,Uri.parse(sample.openStreetMapUrl())))
                        }
                    },onSimEdit={channel->pendingSimSettings=device to channel})
            }
        }
    }
    pendingSimSettings?.let{(device,channel)->
        if(client!=null)ControllerSimSettingsDialog(client,device,channel,
            onClose={pendingSimSettings=null},onSaved={snapshot->
                devices=devices.map{ControllerVaultSettingsCrypto.decorate(it,snapshot.settings)}
                selectedDevice=selectedDevice?.let{old->devices.firstOrNull{it.optString("id")==old.optString("id")}}
                inbox.relabel(devices);privateSettingsError="";pendingSimSettings=null
            })
    }
    pendingManageAction?.let{(device,action)->
        val destructive=action in listOf("purge","revoke","delete","location-purge")
        val sensitive=destructive || action=="network" || action=="reset-request"
        val channels=ControllerNodePolicy.channels(device)
        val title=when(action){
            "rename"->hubLabel("修改设备名称","Rename node")
            "network"->hubLabel("备用移动数据策略","Mobile network fallback")
            "purge"->hubLabel("清理中继短信","Purge relay SMS")
            "location-purge"->hubLabel("清理中继位置","Purge relay location")
            "revoke"->hubLabel("撤销设备授权","Revoke device")
            "reset-request"->hubLabel("请求重置设备","Request device reset")
            else->hubLabel("强制删除设备","Force delete device")
        }
        AlertDialog(
            onDismissRequest={if(!manageBusy){pendingManageAction=null;manageOperationId=null}},
            title={Text(title)},
            text={Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement=Arrangement.spacedBy(10.dp)){
                Text(device.optString("name").ifBlank{"SIM Node"},
                    fontWeight=FontWeight.SemiBold)
                if(action=="rename")OutlinedTextField(manageValue,{manageValue=it.take(80)},
                    enabled=manageOperationId==null,
                    label={Text(hubLabel("新设备名称","Device name"))},singleLine=true)
                if(action=="network"){
                    Text(hubLabel("Android 只能使用系统设定的默认数据 SIM；选择监控卡不会切换系统默认卡。",
                        "Android can only use the system's default mobile data SIM. This choice does not change it."),
                        style=MaterialTheme.typography.bodySmall)
                    Row(verticalAlignment=Alignment.CenterVertically,
                        modifier=Modifier.clickable{manageChannelIndex=-1}){
                        RadioButton(selected=manageChannelIndex==-1,onClick={manageChannelIndex=-1})
                        Text(hubLabel("关闭备用数据监控","Disable fallback"))
                    }
                    for(i in 0 until channels.length()){
                        val ch=channels.optJSONObject(i)?:continue
                        Row(verticalAlignment=Alignment.CenterVertically,
                            modifier=Modifier.clickable{manageChannelIndex=i}){
                            RadioButton(selected=manageChannelIndex==i,onClick={manageChannelIndex=i})
                            Text(ch.optString("alias").ifBlank{ch.optString("displayName")
                                .ifBlank{ch.optString("carrierName").ifBlank{"SIM ${i+1}"}}})
                        }
                    }
                }
                if(action=="reset-request"){
                    Text(hubLabel("将标记设备为待重置并阻止后续任务；设备下次上线后执行本地清理。此操作不能由手机端撤回。",
                        "Marks the node reset-pending and blocks further commands; local cleanup runs when the node reconnects."),
                        color=MaterialTheme.colorScheme.error,style=MaterialTheme.typography.bodySmall)
                }
                if(destructive){
                    Text(when(action){
                        "purge"->hubLabel("删除该设备在中继服务器保存的短信内容及共享池副本，不能撤销。保留必要发送状态以防止重复发送；设备本地原始短信不受影响。",
                            "Permanently delete this node's relay SMS content and shared copies. Minimal send receipts remain to prevent duplicate sending; local phone SMS is preserved.")
                        "location-purge"->hubLabel("只删除服务器保存的位置密文，不会改变手机本机权限。",
                            "Delete only Relay location ciphertext; local permission is unchanged.")
                        "revoke"->hubLabel("撤销云端设备授权，设备需要重新配对。","Re-enrollment is required after revoke.")
                        else->hubLabel("强制删除设备与云端记录，需重新配对。","Deletes the node and cloud records; re-enrollment required.")
                    },color=MaterialTheme.colorScheme.error,
                        style=MaterialTheme.typography.bodySmall)
                    if(action=="purge" || action=="delete" || action=="location-purge")
                        OutlinedTextField(manageConfirm,{manageConfirm=it},
                            label={Text(when(action){"purge"->"输入 PURGE";"location-purge"->"输入 LOCATION";else->"输入 DELETE"})},
                            singleLine=true)
                }
                if(sensitive||manageOperationId!=null)OutlinedTextField(manageCredential,{manageCredential=it},
                    label={Text(if(secondFactorTotp)"管理员二次验证 TOTP" else "管理员令牌")},
                    singleLine=true,visualTransformation=PasswordVisualTransformation())
                if(manageError.isNotBlank())
                    Text(manageError,color=MaterialTheme.colorScheme.error,
                        style=MaterialTheme.typography.bodySmall)
            }},
            confirmButton={TextButton(
                enabled=!manageBusy && (action!="rename" || manageOperationId!=null || manageValue.trim().isNotEmpty()) &&
                    ((!sensitive&&manageOperationId==null) || manageCredential.isNotBlank()) &&
                    (action!="purge" || manageConfirm=="PURGE") &&
                    (action!="location-purge" || manageConfirm=="LOCATION") &&
                    (action!="delete" || manageConfirm=="DELETE") &&
                    (action!="network" || manageChannelIndex==-1 ||
                        channels.optJSONObject(manageChannelIndex)!=null),
                onClick={
                    if(action=="network"){
                        queueDeviceAction(device,if(manageChannelIndex>=0)"network-enable" else "network-disable",
                            manageCredential,manageChannelIndex)
                        pendingManageAction=null;manageCredential=""
                    }else{
                        val api=client
                        if(api==null){manageError="管理终端授权不可用"}
                        else {
                            manageBusy=true;manageError=""
                            val value=manageValue.trim()
                            val credential=manageCredential
                            scope.launch{
                                val retryId=manageOperationId
                                val operationId=retryId?:UUID.randomUUID().toString()
                                try{
                                    val record=withContext(Dispatchers.IO){
                                        val coordinator=ControllerOperationCoordinator.forClient(api)
                                        if(retryId!=null){
                                            coordinator.retry(retryId,credential,secondFactorTotp)
                                        }else{
                                            val uri="/api/v1/devices/"+Uri.encode(device.getString("id"))
                                            val spec=when(action){
                                                "rename"->ControllerOperationSpec(type="device.rename",
                                                    subjectId=device.getString("id"),method="POST",path=uri+"/manage",
                                                    body=JSONObject().put("action","rename").put("name",value),
                                                    operationId=operationId)
                                                "revoke"->ControllerOperationSpec(type="device.revoke",
                                                    subjectId=device.getString("id"),method="POST",path=uri+"/manage",
                                                    body=JSONObject().put("action","revoke"),requiresElevation=true,
                                                    operationId=operationId)
                                                "purge"->ControllerOperationSpec(type="privacy.sms_purge",
                                                    subjectId=device.getString("id"),method="DELETE",path=uri+"/sms",
                                                    requiresElevation=true,operationId=operationId)
                                                "location-purge"->ControllerOperationSpec(type="privacy.location_purge",
                                                    subjectId=device.getString("id"),method="DELETE",path=uri+"/location",
                                                    requiresElevation=true,operationId=operationId)
                                                "delete"->ControllerOperationSpec(type="device.delete",
                                                    subjectId=device.getString("id"),method="DELETE",path=uri,
                                                    requiresElevation=true,operationId=operationId)
                                                "reset-request"->ControllerOperationSpec(type="device.reset",
                                                    subjectId=device.getString("id"),method="POST",path=uri+"/reset-request",
                                                    requiresElevation=true,operationId=operationId)
                                                else->throw IllegalArgumentException("Unsupported device action")
                                            }
                                            coordinator.execute(spec,credential=credential, totp=secondFactorTotp)
                                        }
                                    }
                                    val canonical=record.optString("canonicalState")
                                    val canonicalKnown=OperationContract.isCanonical(canonical)
                                    val outcome=if(canonicalKnown)OperationContract.outcomeFor(canonical) else ""
                                    // A reset request is accepted as soon as the Relay
                                    // records it as queued; waiting for the node to act
                                    // would leave the dialog stuck on "retry".
                                    val acceptedPending=action=="reset-request"&&outcome=="pending"
                                    val succeeded=canonicalKnown&&(outcome=="success"||acceptedPending)
                                    operationRows=withContext(Dispatchers.IO){ControllerOperationJournal(api=api).list()}
                                    sendJournalTick++;commandTick++
                                    operationNotice=ControllerOperationRules.summary(record)+" · "+record.optString("operationId")
                                    if(!succeeded){
                                        manageOperationId=record.optString("operationId").ifBlank{operationId}
                                        manageError=ControllerOperationRules.summary(record)+
                                            " · 编号 "+record.optString("operationId")
                                    }else{
                                        manageOperationId=null
                                        pendingManageAction=null
                                        if(action=="location-purge"){
                                            locationSample=null
                                            loadedLocationDevice=device.optString("id")
                                            locationState=nativeLabel("服务器位置密文已删除","Relay location deleted")
                                        }else if(destructive){
                                            // A removed or revoked source must disappear from
                                            // the decrypted inbox immediately, not on next restart.
                                            inboxPrivacy.clear();historySearch=null;lastEventSeq=0L;page=0;cursors=emptyList()
                                            if(action!="purge")selectedDevice=null
                                            load("latest")
                                        }else refreshDelta()
                                    }
                                }catch(e:Exception){
                                    val persisted=withContext(Dispatchers.IO){
                                        runCatching{ControllerOperationJournal(api=api).find(operationId)!=null}.getOrDefault(false)
                                    }
                                    if(persisted)manageOperationId=operationId
                                    manageError=e.message?:"操作失败，请检查权限和设备状态"
                                }
                                finally{manageBusy=false;manageCredential="";manageConfirm=""}
                            }
                        }
                    }
                }){Text(if(manageOperationId!=null)hubLabel("重新验证并重试","Re-authenticate and retry")
                    else hubLabel("确认","Confirm"))}},
            dismissButton={TextButton(enabled=!manageBusy,onClick={
                pendingManageAction=null;manageOperationId=null;manageCredential="";manageConfirm="";manageError=""
            }){Text(hubLabel("取消","Cancel"))}}
        )
    }
    pendingSensitiveTask?.let{pending->
        val (device,action)=pending
        AlertDialog(onDismissRequest={pendingSensitiveTask=null;sensitiveCredential=""},
            icon={HubIcon(R.drawable.ic_hub_shield,Modifier.size(28.dp),
                MaterialTheme.colorScheme.primary)},
            title={Text(when(action){
                "restore-history"->hubLabel("确认恢复本机短信历史","Confirm history recovery")
                "ota-install"->hubLabel("确认远程安装","Confirm remote installation")
                else->hubLabel("取消待处理更新","Cancel pending update")})},
            text={
                Column(verticalArrangement=Arrangement.spacedBy(12.dp)){
                    Text(when(action){
                        "restore-history"->hubLabel("将重置本机历史短信上传索引并从最新短信重新导入。已有短信按 ID 去重，后续可重复使用“同步更早短信”补齐；服务端明确清除的短信仍不可恢复。",
                            "Reset the local upload index and replay recent history. Older history can be requested in pages. Explicit relay purges remain irreversible.")
                        "ota-install"->hubLabel("仅请求安装最新签名版本；安卓系统仍可能要求在设备上确认。任务入队不等于更新成功。",
                            "Only a newer signed build is requested. Android may still require confirmation; queued is not installed.")
                        else->hubLabel("仅能取消尚未提交系统安装器的更新。","Cancellation is limited to updates not yet committed to Android.")},
                        style=MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(sensitiveCredential,{sensitiveCredential=it},
                        label={Text(if(secondFactorTotp)hubLabel("二次验证 TOTP","TOTP")
                            else hubLabel("管理员令牌","Admin token"))},
                        singleLine=true,visualTransformation=PasswordVisualTransformation(),
                        modifier=Modifier.fillMaxWidth())
                }
            },
            confirmButton={TextButton(enabled=sensitiveCredential.isNotBlank()&&!actionBusy,onClick={
                val auth=sensitiveCredential
                pendingSensitiveTask=null;sensitiveCredential=""
                queueDeviceAction(device,action,auth)
            }){Text(hubLabel("确认提交","Confirm"))}},
            dismissButton={TextButton(onClick={pendingSensitiveTask=null;sensitiveCredential=""}){
                Text(hubLabel("取消","Cancel"))
            }})
    }
    if(historySearch!=null&&client!=null&&authorized&&(!requireLocalUnlock||localUnlocked)){
        ControllerHistorySearchDialog(client,historySearch!!,onDismiss={historySearch=null},
            onReply={sms->
                composeReply=ControllerSendDraft(sms.deviceId,sms.channelId,sms.channelRevision,sms.address,"")
                resumeSendId=null;showWrite=true
            },canCompose=devices.any{ControllerNodePolicy.canSend(it)})
    }
    if(showWrite&&client!=null){
        ControllerSendDialog(client,devices.filter{!peerBackupActive||it.optBoolean("peerSendGranted")},secondFactorTotp,resumeSendId,composeReply,sendJournalTick,
            onDismiss={showWrite=false;resumeSendId=null;composeReply=null},
            onChanged={intent->
                sendJournalTick++
                if(intent!=null){
                    lastCommandId=intent.optString("id")
                    lastCommandPeer=intent.optJSONObject("request")?.optString("peerId").orEmpty()
                    lastCommandDevice=intent.optString("deviceName")
                    lastCommandState=ControllerSendFacts.summary(intent)
                    commandTick++
                }
            })
    }
}
