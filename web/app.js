import {renderNodeDashboard} from './device-dashboard.js';
import {validateNodeLocation} from './device-location.js';
import {createToastHost} from './toast.js';
import {NotificationCenter} from './notifications.js';
import {bindNotificationUI} from './notification-ui.js';
import {tr, applyI18n, getLocale, setLocale, localizeMessage} from './i18n.js';
import {IntentJournal, SendCoordinator} from './send-intents.js';
import {renderOperationsPanel} from './operations-center.js';
import {VaultSettingsClient} from './vault-settings.js';
import {LocalHistoryIndex, HistoryLoadBudget, normalizeSearch, eventSearchId, summarizeHistoryCoverage} from './history-search.js';
import {HistoryBackfill, HISTORY_PAGE_SIZE, validateHistoryPage} from './history-backfill.js';
const $ = (id) => document.getElementById(id);
// Resolve the public deployment identity before login; no auth/session data is exposed.
async function loadChannelBranding(){
  try{
    const response=await fetch('/api/v1/branding',{credentials:'same-origin',cache:'no-store'});
    if(!response.ok)return;
    const info=await response.json();
    if(info.channel!=='stable'&&info.channel!=='dev')return;
    const dev=info.channel==='dev';
    document.documentElement.dataset.channel=info.channel;
    document.querySelectorAll('[data-dev-indicator]').forEach(el=>{el.hidden=!dev;});
    document.title=dev?'SIM Hub Dev':'SIM Hub';
    const theme=document.querySelector('meta[name="theme-color"]');
    if(theme)theme.content=dev?'#E87936':'#0c1223';
  }catch(_error){/* Unavailable branding cannot block local login/offline shell. */}
}
loadChannelBranding();
const androidShell = new URLSearchParams(location.search).get('native') === '1';
const samePhoneControllerApproval = new URLSearchParams(location.search).get('controller') === 'local';
let samePhoneApprovalOpened = false;
if(androidShell)document.documentElement.classList.add('simhub-android-shell');

const enc = new TextEncoder();
const dec = new TextDecoder();
const VAULT_STORE = 'simhub_vault_v1';
const PBKDF2_ITER = 310000;
const DEFAULT_SESSION_IDLE_MS = 8 * 60 * 60 * 1000;
const SESSION_VAULT_CACHE = 'simhub_session_vault_v1';
const TRUSTED_VAULT_CACHE = 'simhub_trusted_vault_v1';
const TRUSTED_VAULT_CONFIG = 'simhub_trusted_vault_options_v1';
let authenticated=false;
let passwordConfigured=false;
const PHONE_OVERRIDES_STORE = 'simhub_phone_overrides_v1';
let phoneOverrides={};
let channelAliases={},vaultSettingsClient=null,remoteSettingsAvailable=true;
let sessionIdleMs = DEFAULT_SESSION_IDLE_MS;

let vaultKey=null,vaultRaw=null,devices=[],events=[],decryptedEvents=[],lastSeq=0,oldestSeq=0,pollTimer=null,eventSource=null,autoLockTimer=null,refreshTimer=null,lastActivity=Date.now();
let csrfToken='',stepUpUntil=0,secondFactorIsTotp=true,activeStepUp=null,enrolling=false,initialEventsLoaded=false,passkeyCount=0;
let olderCursor=null,historyHasMore=true,visibleCount=40,activeConversationKey=null,diagnosticsDeviceId=null;
let historyFetchInFlight=null,loadObserver=null,lastAutoScroll=-1;
let historyRequestController=null,incrementalCaughtUp=false;
const historyIndex=new LocalHistoryIndex();
const historyBudget=new HistoryLoadBudget();
const historyBackfill=new HistoryBackfill({
  loadPage:signal=>fetchHistoryPage({limit:HISTORY_PAGE_SIZE,signal}),
  hasMore:()=>!!vaultKey&&initialEventsLoaded&&historyHasMore,
  onChange:()=>{if(vaultKey)renderHistoryCoverage();}
});
let poolState=null,globalVault=null;
const expandedDeviceDetails=new Set();
// Decrypted coordinates live in this tab's RAM only and disappear on Vault lock.
const locationCache=new Map(),locationMaps=new Set();
let enrollStep=1,enrollMode='package',nodeBaseUrl='',enrollStartingDevices=new Set();
const eventIds=new Set();
let securityEpoch=0;
let eventDataGeneration=0;
let intentJournal=null,sendCoordinator=null,recentCommands=[];
let serverOperations=[],operationJournalFilter={type:'all',state:'all',query:''},operationJournalRequestSeq=0;
const vaultLockChannel=typeof BroadcastChannel==='function'?new BroadcastChannel('simhub-vault-lock-v1'):null;
const deviceKeyCache=new Map();
const titleKeys={inbox:['title_inbox','subtitle_inbox'],send:['title_send','subtitle_send'],devices:['title_devices','subtitle_devices'],settings:['title_settings','subtitle_settings']};

function b64u(bytes){let s='';for(let i=0;i<bytes.length;i+=0x8000)s+=String.fromCharCode(...bytes.subarray(i,i+0x8000));return btoa(s).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/g,'');}
function unb64u(s){s=s.replace(/-/g,'+').replace(/_/g,'/');s+='='.repeat((4-(s.length%4))%4);const raw=atob(s),out=new Uint8Array(raw.length);for(let i=0;i<raw.length;i++)out[i]=raw.charCodeAt(i);return out;}
function field(v){return b64u(enc.encode(String(v==null?'':v)));}
function eventAad(deviceId,eventId,kind,occurredAt,subscriptionId,hasOtp){return 'simhub-event-v2|'+field(deviceId)+'|'+field(eventId)+'|'+field(kind)+'|'+occurredAt+'|'+field(subscriptionId)+'|'+(hasOtp?'1':'0');}
function commandAad(deviceId,commandId,type,createdAt,expiresAt,idempotencyKey){return 'simhub-command-v2|'+field(deviceId)+'|'+field(commandId)+'|'+field(type)+'|'+createdAt+'|'+expiresAt+'|'+field(idempotencyKey);}
function uuid(){return crypto.randomUUID?crypto.randomUUID():String(Date.now())+'-'+b64u(crypto.getRandomValues(new Uint8Array(12)));}
function escapeHtml(v){return String(v==null?'':v).replace(/[&<>'"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;',"'":'&#39;','"':'&quot;'}[c]));}
const toastHost=createToastHost($('toast'),localizeMessage);
function toast(msg,options){toastHost.show(msg,options);}
let notificationUI;
const notificationCenter=new NotificationCenter(()=>notificationUI?.render());
const offlineTimers=new Map(),offlineNotified=new Set(),knownCommandStates=new Map();
let commandsSnapshotInitialized=false;
function fmtTime(ts){if(!ts)return '—';return new Intl.DateTimeFormat(getLocale()==='zh-CN'?'zh-CN':'en',{month:'short',day:'2-digit',hour:'2-digit',minute:'2-digit'}).format(new Date(ts*1000));}
function deviceName(id){const d=devices.find(x=>x.id===id);return d?d.name:tr('sim_node');}

// Temporary browser-tab vault recovery: an encrypted blob in sessionStorage and an
// origin-bound, non-extractable WebCrypto key in IndexedDB. No raw key or admin token
// is written to persistent string storage. XSS/compromised browsers remain a threat.
async function tabVaultKey(){
  const db=await new Promise((resolve,reject)=>{const req=indexedDB.open('simhub_session_crypto_v1',1);req.onupgradeneeded=()=>req.result.createObjectStore('keys');req.onsuccess=()=>resolve(req.result);req.onerror=()=>reject(req.error);});
  try{
    const existing=await new Promise((resolve,reject)=>{const tx=db.transaction('keys','readonly'),q=tx.objectStore('keys').get('vault');q.onsuccess=()=>resolve(q.result);q.onerror=()=>reject(q.error);});
    if(existing)return existing;
    const key=await crypto.subtle.generateKey({name:'AES-GCM',length:256},false,['encrypt','decrypt']);
    await new Promise((resolve,reject)=>{const tx=db.transaction('keys','readwrite');tx.objectStore('keys').put(key,'vault');tx.oncomplete=resolve;tx.onerror=()=>reject(tx.error);});
    return key;
  }finally{db.close();}
}
function clearTabVault(){try{sessionStorage.removeItem(SESSION_VAULT_CACHE);}catch{}}
function trustedOptions(){
  try{const p=JSON.parse(localStorage.getItem(TRUSTED_VAULT_CONFIG)||'null');
    return {enabled:p?.enabled===true,duration:[900,3600,28800].includes(p?.duration)?p.duration:28800};
  }catch{return {enabled:false,duration:28800};}
}
function clearTrustedVault(){try{localStorage.removeItem(TRUSTED_VAULT_CACHE);}catch{}}
async function storeTrustedVault(){
  const config=trustedOptions();
  if(!config.enabled||!vaultRaw||!authenticated)return;
  const epoch=securityEpoch,snapshot=vaultKey;
  const secret=new Uint8Array(vaultRaw),iv=crypto.getRandomValues(new Uint8Array(12));
  try{
    const key=await tabVaultKey();
    const ct=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:enc.encode('simhub-trusted-vault-v1')},key,secret);
    if(epoch!==securityEpoch||snapshot!==vaultKey||!authenticated||!trustedOptions().enabled)return;
    localStorage.setItem(TRUSTED_VAULT_CACHE,JSON.stringify({v:1,iv:b64u(iv),
      ct:b64u(new Uint8Array(ct)),expiresAt:Date.now()+Math.min(config.duration*1000,sessionIdleMs)}));
  }finally{secret.fill(0);}
}
async function restoreTrustedVault(){
  if(!authenticated||!trustedOptions().enabled)return false;
  const epoch=securityEpoch;
  let raw;
  try{
    const data=JSON.parse(localStorage.getItem(TRUSTED_VAULT_CACHE)||'null');
    if(!data||data.v!==1||Date.now()>=data.expiresAt)throw Error('Expired');
    raw=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(data.iv),
      additionalData:enc.encode('simhub-trusted-vault-v1')},await tabVaultKey(),unb64u(data.ct)));
    if(raw.byteLength!==32)throw Error('Invalid Vault Key');
    if(epoch!==securityEpoch||!authenticated||!trustedOptions().enabled)return false;
    await importVault(raw,epoch);await loadPhoneOverrides();
    if(epoch!==securityEpoch||!vaultKey)return false;
    showUnlocked();await fullRefresh();
    if(epoch!==securityEpoch||!vaultKey)return false;
    refreshVersionInfo().catch(()=>{});startRealtime();return true;
  }catch{if(epoch===securityEpoch)clearTrustedVault();return false;}
  finally{raw?.fill(0);}
}
async function setAdminPassword(){
  const value=$('newAdminPassword').value;
  if(value.length<12)throw Error('请输入至少 12 位管理员密码');
  if(!confirm('修改管理员密码会撤销全部设备的管理员会话，需要重新登录。确认继续？'))return;
  await ensureStepUp();
  await api('/api/v1/auth/password',{method:'POST',body:{newPassword:value}});
  $('newAdminPassword').value='';authenticated=false;csrfToken='';clearTrustedVault();lockVault();
  toast('管理员密码已更新，全部会话已撤销，请重新登录');
}
async function updateTrustedOptions(){
  await ensureStepUp();
  const enabled=$('vaultTrustEnabled').checked,duration=Number($('vaultTrustDuration').value);
  localStorage.setItem(TRUSTED_VAULT_CONFIG,JSON.stringify({enabled,duration}));
  if(enabled)await storeTrustedVault();else clearTrustedVault();
  toast(enabled?'已允许本设备有效期内免重复解锁':'已关闭自动解锁');
}
async function loadGlobalVault(){
  globalVault=await api('/api/v1/vault');
  return globalVault;
}
function showVaultStage(){
  authenticated=true;
  $('authStage').hidden=true;$('vaultStage').hidden=false;
  const exists=!!globalVault?.initialized;
  $('vaultGateTitle').textContent=exists?'解锁共享 Vault':'首次初始化共享 Vault';
  $('createVaultBtn').hidden=exists;
  $('vaultUnlockBtn').hidden=!exists;
  $('gateHint').textContent=exists?'全局 Vault 已就绪。所有管理终端输入同一 Vault 密码即可访问已配对的短信。':
    '首次部署只创建一次。已有本地 Vault 时会优先迁移原密钥，避免旧短信失效。';
}
async function finishLogin(){
  await loadGlobalVault();
  showVaultStage();
  if(globalVault.initialized)await restoreTrustedVault();
}
function promptLoginTotp(){
  return new Promise((resolve,reject)=>{
    const d=$('loginOtpDialog'),form=$('loginOtpForm'),input=$('totp'),cancel=$('loginOtpCancel');
    const clean=(value)=>{form.removeEventListener('submit',submit);cancel.removeEventListener('click',dismiss);
      d.removeEventListener('cancel',dismiss);d.close();input.value='';
      if(value)resolve(value);else reject(new Error('已取消二次验证'));};
    const submit=e=>{e.preventDefault();clean(input.value.trim());};
    const dismiss=e=>{e.preventDefault();clean('');};
    form.addEventListener('submit',submit);cancel.addEventListener('click',dismiss);
    d.addEventListener('cancel',dismiss);input.value='';d.showModal();input.focus();
  });
}

async function cacheTabVault(){
  if(!vaultRaw||!vaultKey)return;
  const epoch=securityEpoch,snapshot=vaultKey,raw=new Uint8Array(vaultRaw),iv=crypto.getRandomValues(new Uint8Array(12));
  try{
    const key=await tabVaultKey();
    const ct=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:enc.encode('simhub-session-tab-v1')},key,raw);
    if(epoch===securityEpoch&&snapshot===vaultKey)sessionStorage.setItem(SESSION_VAULT_CACHE,JSON.stringify({v:1,iv:b64u(iv),ct:b64u(new Uint8Array(ct)),lastActivity}));
  }catch(e){console.warn('Session vault resume unavailable',e.name);}
  finally{raw.fill(0);}
}
async function restoreTabVault(){
  const epoch=securityEpoch;
  let saved;
  try{saved=JSON.parse(sessionStorage.getItem(SESSION_VAULT_CACHE)||'null');}catch{}
  if(!saved||saved.v!==1||!Number.isFinite(saved.lastActivity)||Date.now()-saved.lastActivity>=sessionIdleMs||saved.lastActivity>Date.now()+60000){clearTabVault();return false;}
  let raw;
  try{
    const key=await tabVaultKey();
    raw=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(saved.iv),additionalData:enc.encode('simhub-session-tab-v1')},key,unb64u(saved.ct)));
    if(raw.byteLength!==32)throw new Error('Invalid vault key length');
    if(epoch!==securityEpoch||!authenticated)return false;
    await importVault(raw,epoch);
    lastActivity=saved.lastActivity;try{const restored=JSON.parse(sessionStorage.getItem(SESSION_VAULT_CACHE));restored.lastActivity=lastActivity;sessionStorage.setItem(SESSION_VAULT_CACHE,JSON.stringify(restored));}catch{}armAutoLock();
    await loadPhoneOverrides();if(epoch!==securityEpoch||!vaultKey)return false;
    showUnlocked();await fullRefresh();if(epoch!==securityEpoch||!vaultKey)return false;
    refreshVersionInfo().catch(()=>{});startRealtime();
    return true;
  }catch(e){if(epoch===securityEpoch){clearTabVault();if(vaultKey)lockVault();}return false;}
  finally{raw?.fill(0);}
}
async function resumeExistingSession(){
  try{
    await api('/api/v1/auth/check');authenticated=true;
    await loadGlobalVault();
    if(globalVault.initialized && await restoreTabVault())return;
    await finishLogin();
  }catch{authenticated=false;clearTabVault();}
}

async function loadPhoneOverrides(){
  phoneOverrides={};
  if(!vaultKey)return;
  const epoch=securityEpoch,snapshot=vaultKey;
  try{
    const saved=JSON.parse(localStorage.getItem(PHONE_OVERRIDES_STORE)||'null');if(!saved)return;
    const clear=await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(saved.iv),additionalData:enc.encode('simhub-phone-overrides-v1')},vaultKey,unb64u(saved.ct));
    const parsed=JSON.parse(dec.decode(clear));if(epoch===securityEpoch&&snapshot===vaultKey&&parsed&&typeof parsed==='object'&&!Array.isArray(parsed))phoneOverrides=parsed;
  }catch{if(epoch===securityEpoch)phoneOverrides={};}
}
async function savePhoneOverrides(){
  if(!vaultKey)throw Error('Vault locked');
  const epoch=securityEpoch,key=vaultKey;
  const iv=crypto.getRandomValues(new Uint8Array(12));
  const ct=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:enc.encode('simhub-phone-overrides-v1')},vaultKey,enc.encode(JSON.stringify(phoneOverrides)));
  if(epoch!==securityEpoch||key!==vaultKey)throw Error('Vault locked');
  localStorage.setItem(PHONE_OVERRIDES_STORE,JSON.stringify({v:1,iv:b64u(iv),ct:b64u(new Uint8Array(ct))}));
}
function ensureVaultSettings(){
  if(!vaultKey||!globalVault?.initialized)throw Error('Vault locked');
  if(!vaultSettingsClient||vaultSettingsClient.key!==vaultKey){
    const key=vaultKey,epoch=securityEpoch;
    vaultSettingsClient?.close();
    vaultSettingsClient=new VaultSettingsClient({vaultId:globalVault.vaultId,keyId:globalVault.keyId,
      key,api,isCurrent:()=>key===vaultKey&&epoch===securityEpoch});
  }
  return vaultSettingsClient;
}
async function loadVaultSettings(){
  if(!vaultKey||!globalVault?.initialized)return;
  const epoch=securityEpoch;
  try{
    const result=await ensureVaultSettings().load({v:1,phoneOverrides,channelAliases});
    if(epoch!==securityEpoch||!vaultKey)return;
    phoneOverrides=result.settings.phoneOverrides;channelAliases=result.settings.channelAliases;
    remoteSettingsAvailable=true;if($('metadataSyncStatus'))$('metadataSyncStatus').textContent=getLocale()==='zh-CN'?'SIM 标签已加密同步':'SIM labels synchronized with end-to-end encryption';
  }catch(error){
    if(error.status===404&&error.code==='not_found'){remoteSettingsAvailable=false;return;}
    throw error;
  }
}
async function updateVaultSetting(section,id,value){
  const epoch=securityEpoch;
  const result=await ensureVaultSettings().update(section,id,value,{v:1,phoneOverrides,channelAliases});
  if(epoch!==securityEpoch||!vaultKey)throw Error('Vault locked');
  phoneOverrides=result.settings.phoneOverrides;channelAliases=result.settings.channelAliases;
  await savePhoneOverrides();
  renderDevices();renderDeviceSelectors();renderInbox();updateReplyChannels();
}
function phoneOverrideKey(device,ch){return device.id+'|'+ch.id+'|'+String(ch.revision||ch.channelRevision||1);}
async function editSimPhone(deviceId,channelId){
  const d=devices.find(x=>x.id===deviceId),ch=nodeChannels(d).find(x=>String(x.id)===channelId);
  if(!d||!ch)throw Error('SIM 通道不存在');
  const input=prompt(remoteSettingsAvailable?'设置显示号码（加密同步到已授权的管理终端；留空清除）':'设置 SIM 显示号码（当前 Relay 仅支持本机加密保存）',ch.phoneNumber||'');
  if(input===null)return;
  const number=input.trim();
  if(number&&!/^\+?[0-9 ()-]{5,24}$/.test(number))throw Error('电话号码格式无效');
  const key=phoneOverrideKey(d,ch);
  if(remoteSettingsAvailable){await updateVaultSetting('phoneOverrides',key,number);return;}
  if(number)phoneOverrides[key]=number;else delete phoneOverrides[key];
  await savePhoneOverrides();renderDevices();renderDeviceSelectors();renderInbox();updateReplyChannels();
}
async function editSimAlias(deviceId,channelId){
  const d=devices.find(x=>x.id===deviceId),ch=nodeChannels(d).find(x=>String(x.id)===channelId);
  if(!d||!ch)throw Error('SIM 通道不存在');
  const input=prompt('设置 SIM 标签（加密同步到已授权的管理终端；留空恢复设备标签）',channelAliases[phoneOverrideKey(d,ch)]||'');
  if(input===null)return;
  await updateVaultSetting('channelAliases',phoneOverrideKey(d,ch),input.trim());
}
async function deriveWrapKey(passphrase,salt,iterations=PBKDF2_ITER){const base=await crypto.subtle.importKey('raw',enc.encode(passphrase),'PBKDF2',false,['deriveKey']);return crypto.subtle.deriveKey({name:'PBKDF2',salt:salt,iterations,hash:'SHA-256'},base,{name:'AES-GCM',length:256},false,['encrypt','decrypt']);}
async function wrapVaultRaw(raw,passphrase){if(passphrase.length<10)throw new Error('Use a vault passphrase of at least 10 characters.');const salt=crypto.getRandomValues(new Uint8Array(16)),iv=crypto.getRandomValues(new Uint8Array(12)),wrapKey=await deriveWrapKey(passphrase,salt);const ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv:iv,additionalData:enc.encode('simhub-vault-wrap-v1')},wrapKey,raw));localStorage.setItem(VAULT_STORE,JSON.stringify({v:1,kdf:'PBKDF2-SHA256',iterations:PBKDF2_ITER,salt:b64u(salt),iv:b64u(iv),ct:b64u(ct)}));}
async function importVault(raw,epoch=securityEpoch){
  const copy=new Uint8Array(raw);
  try{
    if(globalVault?.initialized && await globalKeyId(copy)!==globalVault.keyId)throw Error('Vault 密钥与服务器登记身份不一致');
    const key=await crypto.subtle.importKey('raw',copy,{name:'AES-GCM'},false,['encrypt','decrypt']);
    if(epoch!==securityEpoch)throw Error('Vault lock cancelled the unlock request');
    if(vaultRaw)vaultRaw.fill(0);
    vaultRaw=new Uint8Array(copy);vaultKey=key;deviceKeyCache.clear();resetAutoLock();await cacheTabVault();
    if(epoch!==securityEpoch||key!==vaultKey)throw Error('Vault lock cancelled the unlock request');
  }finally{copy.fill(0);}
}
async function globalKeyId(raw){return b64u(new Uint8Array(await crypto.subtle.digest('SHA-256',raw)).slice(0,16));}
async function makeGlobalEnvelope(raw,passphrase){
  if(passphrase.length<10)throw Error('Vault 密码至少 10 位');
  const salt=crypto.getRandomValues(new Uint8Array(16)),iv=crypto.getRandomValues(new Uint8Array(12));
  const wrapKey=await deriveWrapKey(passphrase,salt);
  const ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,
    additionalData:enc.encode('simhub-vault-wrap-v1')},wrapKey,raw));
  return {v:1,kdf:'PBKDF2-SHA256',iterations:PBKDF2_ITER,salt:b64u(salt),iv:b64u(iv),ct:b64u(ct)};
}
async function initGlobalVault(raw,passphrase){
  if(globalVault?.initialized)throw Error('共享 Vault 已存在，禁止再次创建');
  const vaultId=crypto.randomUUID(),keyId=await globalKeyId(raw);
  const envelope=await makeGlobalEnvelope(raw,passphrase);
  await ensureStepUp();
  await api('/api/v1/vault/initialize',{method:'POST',body:{vaultId,keyId,envelope}});
  await loadGlobalVault();
  localStorage.removeItem(VAULT_STORE);
}
async function unwrapLegacyVault(passphrase){
  const old=JSON.parse(localStorage.getItem(VAULT_STORE)||'null');
  if(!old?.ct)throw Error('本机没有待迁移的旧 Vault');
  const key=await deriveWrapKey(passphrase,unb64u(old.salt),old.iterations);
  try{return new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(old.iv),
    additionalData:enc.encode('simhub-vault-wrap-v1')},key,unb64u(old.ct)));}
  catch{throw Error('旧 Vault 密码不正确，无法自动迁移');}
}
async function importRecoveryFlow(){
  const epoch=securityEpoch;
  const text=$('recoveryKey').value.trim(),prefix='SIMHUB-RECOVERY-V1:';
  if(!text.startsWith(prefix))throw Error('恢复密钥格式无效');
  const raw=unb64u(text.slice(prefix.length));
  if(raw.length!==32)throw Error('恢复密钥长度无效');
  try{
    if(!globalVault)await loadGlobalVault();
    if(globalVault.initialized){
      if(await globalKeyId(raw)!==globalVault.keyId)throw Error('恢复密钥不属于当前共享 Vault，已阻止混用');
    }else await initGlobalVault(raw,$('passphrase').value);
    await importVault(raw,epoch);$('recoveryKey').value='';$('passphrase').value='';
    toast('共享 Vault 已通过恢复密钥解锁');
  }finally{raw.fill(0);}
}
async function unlockVault(passphrase){
  const epoch=securityEpoch;
  if(!globalVault)await loadGlobalVault();
  if(!globalVault.initialized)throw Error('尚未初始化共享 Vault');
  const e=globalVault.envelope,wrapKey=await deriveWrapKey(passphrase,unb64u(e.salt),e.iterations);
  let raw;
  try{raw=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(e.iv),
    additionalData:enc.encode('simhub-vault-wrap-v1')},wrapKey,unb64u(e.ct)));}
  catch{throw Error('共享 Vault 密码错误');}
  try{
    if(await globalKeyId(raw)!==globalVault.keyId)throw Error('共享 Vault 密钥指纹不一致，已停止解锁');
    await importVault(raw,epoch);$('passphrase').value='';
  }finally{raw.fill(0);}
}
async function keyIdForRaw(raw){const digest=new Uint8Array(await crypto.subtle.digest('SHA-256',raw));return b64u(digest.slice(0,12));}
async function deriveLegacyDevice(deviceId){if(!vaultRaw)throw new Error('Vault locked');const ikm=await crypto.subtle.importKey('raw',vaultRaw,'HKDF',false,['deriveBits']);const bits=await crypto.subtle.deriveBits({name:'HKDF',hash:'SHA-256',salt:enc.encode('simhub-device-v1'),info:enc.encode(deviceId)},ikm,256);const raw=new Uint8Array(bits),key=await crypto.subtle.importKey('raw',raw,{name:'AES-GCM'},false,['encrypt','decrypt']);return {raw:raw,key:key,kid:await keyIdForRaw(raw),mode:'legacy'};}
async function wrapNodeKey(raw,kid){const iv=crypto.getRandomValues(new Uint8Array(12)),aad=enc.encode('simhub-node-key-wrap-v1|'+kid),ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv:iv,additionalData:aad},vaultKey,raw));return {v:1,alg:'A256GCM',iv:b64u(iv),ct:b64u(ct)};}
async function unwrapNodeKey(envelope,kid){const raw=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(envelope.iv),additionalData:enc.encode('simhub-node-key-wrap-v1|'+kid)},vaultKey,unb64u(envelope.ct)));if(await keyIdForRaw(raw)!==kid)throw new Error('Wrapped node key does not match key id');return raw;}
async function encryptBootstrapNodeKey(nodeRaw,bootstrapRaw,kid){
  const key=await crypto.subtle.importKey('raw',bootstrapRaw,{name:'AES-GCM'},false,['encrypt']);
  const iv=crypto.getRandomValues(new Uint8Array(12)),aad=enc.encode('simhub-bootstrap-node-key-v1|'+kid);
  const ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv:iv,additionalData:aad},key,nodeRaw));
  return {v:1,alg:'A256GCM',iv:b64u(iv),ct:b64u(ct)};
}
async function deviceCrypto(deviceId){const epoch=securityEpoch,snapshot=vaultKey;if(!snapshot)throw Error('Vault locked');if(deviceKeyCache.has(deviceId))return deviceKeyCache.get(deviceId);const info=devices.find(x=>x.id===deviceId);let out;if(info&&info.keyId&&info.wrappedKey){const raw=await unwrapNodeKey(info.wrappedKey,info.keyId),key=await crypto.subtle.importKey('raw',raw,{name:'AES-GCM'},false,['encrypt','decrypt']);out={raw:raw,key:key,kid:info.keyId,mode:'node'};}else out=await deriveLegacyDevice(deviceId);if(epoch!==securityEpoch||snapshot!==vaultKey){out.raw.fill(0);throw Error('Vault locked');}deviceKeyCache.set(deviceId,out);return out;}
/** Safe failure category only: never surface raw ciphertext, plaintext or keys. */
function decryptFailureCategory(e,error){
  const d=devices.find(x=>x.id===e.deviceId);
  const kid=e.ciphertext?.kid||'';
  if(d?.state?.cryptoKeyId && d?.keyId && d.state.cryptoKeyId!==d.keyId)return 'device_key_diverged';
  if(error?.message==='Node key mismatch')return 'historical_key_missing';
  if(error?.message==='Wrapped node key does not match key id')return 'node_key_invalid';
  if(e.ciphertext?.v===1)return 'legacy_vault_unavailable';
  if(kid && d?.keyId && kid!==d.keyId &&
     !(d?.historicalWrappedKeys||[]).some(k=>k.keyId===kid))return 'historical_key_missing';
  if(error?.name==='OperationError')return 'vault_key_mismatch_or_integrity';
  return 'unreadable_ciphertext';
}
function renderDecryptNotice(){
  const el=$('decryptNotice');if(!el)return;
  const failures=decryptedEvents.filter(e=>e.kind.startsWith('sms.')&&e.decryptError);
  if(!failures.length){el.hidden=true;el.textContent='';return;}
  const counts={};for(const e of failures){const code=e.decryptCategory||'unreadable_ciphertext';counts[code]=(counts[code]||0)+1;}
  const primary=Object.entries(counts).sort((a,b)=>b[1]-a[1])[0]?.[0]||'unreadable_ciphertext';
  const detail=tr('decrypt_issue_'+primary);
  el.hidden=false;
  el.textContent=tr('decrypt_notice',{count:failures.length})+' '+detail+' '+tr('decrypt_recovery_hint');
}
async function decryptEvent(e){const cipher=e.ciphertext;if(cipher&&cipher.v===1){const pt=await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(cipher.iv),additionalData:enc.encode('simhub-event-v1')},vaultKey,unb64u(cipher.ct));return JSON.parse(dec.decode(pt));}if(!cipher||cipher.v!==2)throw new Error('Unsupported ciphertext version');let d=await deviceCrypto(e.deviceId);if(cipher.kid!==d.kid){const info=devices.find(x=>x.id===e.deviceId);if(info&&info.pendingKeyId===cipher.kid&&info.pendingWrappedKey){const raw=await unwrapNodeKey(info.pendingWrappedKey,info.pendingKeyId),key=await crypto.subtle.importKey('raw',raw,{name:'AES-GCM'},false,['decrypt']);d={raw:raw,key:key,kid:info.pendingKeyId,mode:'pending-node'};}else{const hist=(info?.historicalWrappedKeys||[]).find(k=>k.keyId===cipher.kid);if(hist){const raw=await unwrapNodeKey(hist.wrappedKey,hist.keyId),key=await crypto.subtle.importKey('raw',raw,{name:'AES-GCM'},false,['decrypt']);d={raw,key,kid:hist.keyId,mode:'retired-node'};}else{const legacy=await deriveLegacyDevice(e.deviceId);if(cipher.kid!==legacy.kid)throw new Error('Node key mismatch');d=legacy;}}}const aad=eventAad(e.deviceId,e.eventId,e.kind,e.occurredAt,e.subscriptionId,e.hasOtp),pt=await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(cipher.iv),additionalData:enc.encode(aad)},d.key,unb64u(cipher.ct));return JSON.parse(dec.decode(pt));}
function versionAtLeast(v,target){const parse=s=>{const m=/^(\d+)\.(\d+)\.(\d+)(?:-dev\.[1-9]\d*)?$/.exec(String(s||''));return m?m.slice(1).map(Number):null;},a=parse(v),b=parse(target);if(!a||!b)return false;for(let i=0;i<3;i++)if(a[i]!==b[i])return a[i]>b[i];return true;}
function otaView(device){
  const state=device?.state||{},raw=state.remoteOtaStage||'idle';
  const installed=Number(device?.appVersionCode||state.appVersionCode||0);
  const target=Number(state.remoteOtaTargetCode||0);
  const awaiting=['checking','downloading','verified','installing','awaiting_confirmation','verification_pending'].includes(raw);
  // A reported actual package version confirms installation, not completion of command ACK.
  if(awaiting&&target>0&&installed>=target)return {stage:'version_confirmed',cancelable:false};
  const age=Math.max(0,Date.now()/1000-Number(state.remoteOtaUpdatedAt||0));
  if(raw==='installing'&&age>900)return {stage:'verification_pending',cancelable:false};
  return {stage:raw,cancelable:['checking','downloading','verified'].includes(raw)};
}
async function encryptCommand(deviceId,outer,payload){const info=devices.find(x=>x.id===deviceId);if(!versionAtLeast(info&&info.appVersion,'0.1.5')){const iv=crypto.getRandomValues(new Uint8Array(12)),ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv:iv,additionalData:enc.encode('simhub-command-v1')},vaultKey,enc.encode(JSON.stringify(payload))));return {v:1,alg:'A256GCM',iv:b64u(iv),ct:b64u(ct)};}const d=await deviceCrypto(deviceId),iv=crypto.getRandomValues(new Uint8Array(12)),aad=commandAad(deviceId,outer.commandId,outer.type,outer.createdAt,outer.expiresAt,outer.idempotencyKey),ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv:iv,additionalData:enc.encode(aad)},d.key,enc.encode(JSON.stringify(payload))));return {v:2,alg:'A256GCM',kid:d.kid,iv:b64u(iv),ct:b64u(ct)};}

async function api(path,opts){opts=opts||{};const method=opts.method||'GET',body=Object.prototype.hasOwnProperty.call(opts,'body')?opts.body:null,headers={};if(body!==null)headers['Content-Type']='application/json';if(vaultKey&&Date.now()-lastActivity<60000)headers['X-SimHub-Activity']='1';if(!['GET','HEAD'].includes(method)&&path!=='/api/v1/auth/session'&&csrfToken)headers['X-SimHub-CSRF']=csrfToken;let res;
  // Only retry idempotent reads: never resend SMS, enrollment, or update POSTs.
  const safe=method==='GET'||method==='HEAD';
  for(let attempt=0;attempt<4;attempt++){
    if(opts.signal?.aborted)throw opts.signal.reason||new DOMException('Request stopped','AbortError');
    try{
      res=await fetch(path,{method:method,headers:headers,body:body===null?undefined:JSON.stringify(body),cache:'no-store',credentials:'same-origin',signal:opts.signal});
      if(!safe||![502,503,504].includes(res.status)||attempt===3)break;
    }catch(error){
      if(opts.signal?.aborted||error.name==='AbortError'||!safe||attempt===3)throw error;
    }
    await new Promise((resolve,reject)=>{
      const finish=()=>{opts.signal?.removeEventListener('abort',cancel);resolve();};
      const timer=setTimeout(finish,250*Math.pow(2,attempt));
      const cancel=()=>{clearTimeout(timer);opts.signal?.removeEventListener('abort',cancel);reject(opts.signal.reason||new DOMException('Request stopped','AbortError'));};
      opts.signal?.addEventListener('abort',cancel,{once:true});
      if(opts.signal?.aborted)cancel();
    });
  }
  let data={};try{data=await res.json();}catch(e){}if(!res.ok){if(res.status===401&&vaultKey&&path!=='/api/v1/auth/check'){authenticated=false;lockVault();}throw Object.assign(new Error(data.message||data.error||('HTTP '+res.status)),{status:res.status,code:data.error});}if(data.csrfToken)csrfToken=data.csrfToken;if(typeof data.totpRequired==='boolean')secondFactorIsTotp=data.totpRequired;
  if(typeof data.passwordConfigured==='boolean'){passwordConfigured=data.passwordConfigured;
    const status=$('adminPasswordStatus');if(status)status.textContent=passwordConfigured?'已设置独立管理员密码':'未设置独立密码：当前仍使用 Admin Token 登录';}if(typeof data.passkeyCount==='number')passkeyCount=data.passkeyCount;if(typeof data.sessionIdleTtlSeconds==='number')sessionIdleMs=Math.max(60000,data.sessionIdleTtlSeconds*1000);if(data.username&&$('username'))$('username').value=data.username;return data;}
async function establishSession(){
  try{const session=await api('/api/v1/auth/check');authenticated=true;return session;}catch{}
  const password=$('adminToken').value,username=$('username').value.trim();
  if(!username||!password)throw Error('请输入用户名和密码');
  const start=await api('/api/v1/auth/start',{method:'POST',body:{username,password}});
  // First-login responses may not include totpRequired. Bind step-up UX
  // to the server's actual challenge stage, not the initial default.
  secondFactorIsTotp=!!start.requiresTotp;
  $('adminToken').value='';
  let result=start;
  if(start.requiresTotp) {
    const totp=await promptLoginTotp();
    result=await api('/api/v1/auth/session',{method:'POST',body:{username,challengeId:start.challengeId,totp}});
  }
  authenticated=true;
  return result;
}
async function logoutSession(){try{await api('/api/v1/auth/logout',{method:'POST',body:{logout:true}});}catch(e){}authenticated=false;csrfToken='';stepUpUntil=0;clearTabVault();clearTrustedVault();}
async function ensureStepUp(){
  if(Date.now()<stepUpUntil-5000)return;
  const label=secondFactorIsTotp?'请输入当前 6 位 TOTP 验证码以确认敏感操作：':'开发模式：请再次输入管理员 Token：';
  if(activeStepUp)return activeStepUp;
  activeStepUp=(async()=>{
    if(passkeyCount>0&&window.PublicKeyCredential){
      try{await passkeyElevate();return;}catch(err){toast('通行密钥未完成，使用 TOTP 或恢复凭据验证');}
    }
    const value=await askStepUp(label);
    const body=secondFactorIsTotp?{totp:value.trim()}:{adminToken:value.trim()};
    const result=await api('/api/v1/auth/elevate',{method:'POST',body});
    stepUpUntil=result.elevatedUntil*1000;
  })();
  try{await activeStepUp;}finally{activeStepUp=null;}
}

function askStepUp(label){
  return new Promise((resolve,reject)=>{
    const dialog=$('stepupDialog'),form=$('stepupForm'),input=$('stepupValue'),cancel=$('stepupCancel');
    $('stepupPrompt').textContent=label;
    input.value='';input.type=secondFactorIsTotp?'text':'password';
    input.maxLength=secondFactorIsTotp?6:1024;
    input.inputMode=secondFactorIsTotp?'numeric':'text';
    input.autocomplete=secondFactorIsTotp?'one-time-code':'off';
    const finish=(value)=>{form.removeEventListener('submit',submit);cancel.removeEventListener('click',dismiss);dialog.removeEventListener('cancel',dismiss);dialog.close();if(value)resolve(value);else reject(new Error('已取消二次验证'));};
    const submit=e=>{e.preventDefault();finish(input.value.trim());};
    const dismiss=e=>{e.preventDefault();finish('');};
    form.addEventListener('submit',submit);cancel.addEventListener('click',dismiss);dialog.addEventListener('cancel',dismiss);
    dialog.showModal();input.focus();
  });
}
// Credential serialization works in Safari as well as Chromium (toJSON is optional).
function credentialJson(credential){
  if(typeof credential.toJSON==='function')return credential.toJSON();
  const response=credential.response;
  const to64=x=>x==null?null:b64u(new Uint8Array(x));
  if(response.attestationObject){
    return {id:credential.id,rawId:to64(credential.rawId),type:'public-key',
      response:{clientDataJSON:to64(response.clientDataJSON),
        attestationObject:to64(response.attestationObject),
        transports:response.getTransports?response.getTransports():[]}};
  }
  return {id:credential.id,rawId:to64(credential.rawId),type:'public-key',
    response:{clientDataJSON:to64(response.clientDataJSON),
      authenticatorData:to64(response.authenticatorData),
      signature:to64(response.signature),userHandle:to64(response.userHandle)}};
}
function publicKeyOptions(options){
  const o=Object.assign({},options,{challenge:unb64u(options.challenge)});
  if(o.user)o.user=Object.assign({},o.user,{id:unb64u(o.user.id)});
  if(o.excludeCredentials)o.excludeCredentials=o.excludeCredentials.map(x=>({...x,id:unb64u(x.id)}));
  if(o.allowCredentials)o.allowCredentials=o.allowCredentials.map(x=>({...x,id:unb64u(x.id)}));
  return o;
}
async function passkeyAuthenticate(mode){
  if(!window.PublicKeyCredential||!navigator.credentials)throw new Error('当前浏览器不支持通行密钥');
  const login=mode==='login',url='/api/v1/auth/passkeys/'+mode;
  const start=await api(url+'/options',{method:'POST',body:{username:$('username').value.trim()}});
  const credential=await navigator.credentials.get({publicKey:publicKeyOptions(start.options)});
  if(!credential)throw new Error('通行密钥验证已取消');
  return api(url+'/verify',{method:'POST',body:{
    username:$('username').value.trim(),challengeId:start.challengeId,credential:credentialJson(credential)}});
}
async function passkeyElevate(){
  const result=await passkeyAuthenticate('elevate');
  stepUpUntil=result.elevatedUntil*1000;
}
async function passkeyLogin(){
  await passkeyAuthenticate('login');
  await api('/api/v1/auth/check');
  await finishLogin();
  toast('通行密钥登录成功');
}
async function refreshPasskeys(){
  const result=await api('/api/v1/auth/passkeys');
  passkeyCount=result.passkeys.length;
  $('passkeysList').innerHTML=result.passkeys.map(item=>
    '<div class="passkey-row"><span><strong>'+escapeHtml(item.label)+
    '</strong><small>'+escapeHtml(fmtTime(item.lastUsedAt||item.createdAt))+
    '</small></span><button class="danger mini" data-passkey-id="'+escapeHtml(item.id)+'" type="button">移除</button></div>'
  ).join('') || '<p class="hint">尚未注册通行密钥；建议至少注册两把。</p>';
}
async function registerPasskey(){
  if(!window.PublicKeyCredential||!navigator.credentials)throw new Error('当前浏览器不支持通行密钥');
  await ensureStepUp();
  const label=$('passkeyLabel').value.trim()||'SIM Hub Passkey';
  const start=await api('/api/v1/auth/passkeys/register/options',{method:'POST',body:{}});
  const credential=await navigator.credentials.create({publicKey:publicKeyOptions(start.options)});
  if(!credential)throw new Error('通行密钥注册已取消');
  await api('/api/v1/auth/passkeys/register/verify',{method:'POST',body:{
    challengeId:start.challengeId,credential:credentialJson(credential),label}});
  $('passkeyLabel').value='';
  await refreshPasskeys();
  toast('通行密钥已添加');
}
async function removePasskey(id){
  if(!confirm('确定移除此通行密钥？请确认仍有其他登录及恢复途径。'))return;
  await ensureStepUp();
  await api('/api/v1/auth/passkeys/remove',{method:'POST',body:{id}});
  await refreshPasskeys();
  toast('通行密钥已移除');
}
function setConnected(on){$('relayDot').classList.toggle('ok',on);$('relayText').textContent=tr(on?'relay_connected':'relay_disconnected');}
function showUnlocked(){if(!vaultKey)return;notificationCenter.locale=getLocale();notificationCenter.setScope($('username').value||'admin').catch(()=>{});if(samePhoneControllerApproval && !samePhoneApprovalOpened){samePhoneApprovalOpened=true;queueMicrotask(()=>{if(!vaultKey)return;document.querySelector('[data-view="devices"]')?.click();openControllerConnect();refreshControllerRequests().catch(e=>toast(e.message));});}$('loggedInUser').hidden=false;$('loggedInUser').textContent=$('username').value.trim();$('newSmsBtn').hidden=true;refreshPasskeys().catch(()=>{});$('lockedPanel').hidden=true;$('appContent').hidden=false;$('lockBtn').hidden=false;$('vaultStatus').textContent=tr('vault_unlocked');setConnected(true);
  // Respect a notification deep link after authentication / Vault unlock.
  if(!samePhoneControllerApproval){
    const requested=new URLSearchParams(location.search).get('view');
    if(['inbox','devices','settings'].includes(requested)){
      switchView(requested);
      const clean=new URL(location.href);clean.searchParams.delete('view');
      history.replaceState(history.state,'',clean.pathname+clean.search+clean.hash);
    }
  }
}
function purgeSensitiveUI(){
  // Hidden DOM is still observable to local browser extensions and scripts.
  // Wipe all decrypted data and one-time credentials, not merely app arrays.
  for(const id of ['inboxItems','conversationMessages','conversationTitle','conversationMeta','deviceList','smsPoolMembers','diagnosticsOutput','diagnosticsTitle','enrollLink','replyTo','replyBody','sendTo','sendBody','recoveryKey','gateRecoveryKey','newAdminPassword','newVaultPassphrase','confirmVaultPassphrase','adminToken','totp','passphrase','stepupValue','enrollName','search','passkeysList','nodeEndpointValue','deviceDetailContent','deviceDetailTitle','enrollFinishTitle','enrollFinishText','deviceSummary','controllerPending','controllerAuthorized','controllerConnectLink','controllerQr']){
    const el=$(id);if(!el)continue;
    if('value' in el)el.value='';
    if(id==='diagnosticsOutput')el.textContent='';
    else if(!('value' in el))el.replaceChildren();
  }
  // Never trust the scroll container to contain only authored child nodes.
  // Keep its pagination shell intact, but erase unexpected injected nodes as well.
  const inboxRoot=$('inboxList');
  if(inboxRoot){
    for(const child of [...inboxRoot.childNodes]){
      const known=child.nodeType===1 && (
        ['inboxItems','emptyInbox','loadSentinel'].includes(child.id) ||
        child.classList?.contains('pager-actions'));
      if(!known)child.remove();
    }
  }
  for(const id of ['deviceFilter','simFilter','sendDevice','sendSubscription','replyDevice','replySubscription']){
    const el=$(id);if(el)el.replaceChildren();
  }
  const link=$('openEnroll');if(link){link.removeAttribute('href');link.hidden=true;}
  expandedDeviceDetails.clear();
  const enroll=$('enrollResult');if(enroll)enroll.hidden=true;
  if($('enrollQr'))$('enrollQr').replaceChildren();
  if($('pairCodeInput'))$('pairCodeInput').value='';
  if($('pairCodeStatus'))$('pairCodeStatus').textContent='';
  for(const id of ['enrollDialog','deviceDetailDialog','loginOtpDialog','controllerConnectDialog','sendCenterDialog']){const d=$(id);if(d?.open)d.close();}
  nodeBaseUrl='';enrollStartingDevices.clear();
  const dialog=$('diagnosticsDialog');if(dialog?.open)dialog.close();
  const stepup=$('stepupDialog');if(stepup?.open){stepup.dispatchEvent(new Event('cancel',{cancelable:true}));if(stepup.open)stepup.close();}
  const operations=$('commandActivity');if(operations)operations.replaceChildren();
  for(const id of ['sendIntentList','operationJournalList','replyDraftStatus','backupStatus','metadataSyncStatus','updateStatus','updateAgentHelp','historyCoverage','historyExplanation','historyNodeCoverage'])$(id)?.replaceChildren();
  for(const id of ['operationSearch','operationTypeFilter','operationStateFilter']){const el=$(id);if(el)if('value' in el)el.value='';}
  const lifecycle=$('lifecycleHistory');if(lifecycle)lifecycle.replaceChildren();
  const badge=$('smsUnreadBadge');if(badge){badge.textContent='';badge.hidden=true;}
  if($('notifyHistoryList'))$('notifyHistoryList').replaceChildren();
  for(const timer of offlineTimers.values())clearTimeout(timer);
  offlineTimers.clear();offlineNotified.clear();knownCommandStates.clear();commandsSnapshotInitialized=false;
}
function lockVault(broadcast=true){
  securityEpoch++;androidNativePage=0;
  clearHistoryState();
  intentJournal?.close();intentJournal=null;sendCoordinator=null;recentCommands=[];
  serverOperations=[];operationJournalFilter={type:'all',state:'all',query:''};
  vaultSettingsClient?.close();vaultSettingsClient=null;channelAliases={};remoteSettingsAvailable=true;
  if(androidShell&&window.SimHubNativeInbox?.postMessage)
    window.SimHubNativeInbox.postMessage(JSON.stringify({type:'locked'}));
  phoneOverrides={};clearTabVault();activeConversationKey=null;diagnosticsDeviceId=null;
  $('smsLayout').classList.remove('conversation-open');
  purgeSensitiveUI();
  $('loggedInUser').hidden=true;$('newSmsBtn').hidden=true;stepUpUntil=0;
  vaultKey=null;if(vaultRaw)vaultRaw.fill(0);vaultRaw=null;
  for(const value of deviceKeyCache.values())value.raw?.fill(0);
  deviceKeyCache.clear();
  poolState=null;devices=[];events=[];decryptedEvents=[];eventIds.clear();
  locationCache.clear();locationMaps.clear();
  simProfileIndex.clear();simProfileIndexVersion='';lastSeq=0;oldestSeq=0;
  initialEventsLoaded=false;olderCursor=null;historyHasMore=true;visibleCount=40;lastAutoScroll=-1;
  clearInterval(pollTimer);pollTimer=null;clearTimeout(autoLockTimer);autoLockTimer=null;
  clearTimeout(refreshTimer);refreshTimer=null;clearTimeout(updatePolling);updatePolling=null;
  if(eventSource){eventSource.close();eventSource=null;}
  $('lockedPanel').hidden=false;$('appContent').hidden=true;$('lockBtn').hidden=true;
  clearTrustedVault();
  $('authStage').hidden=authenticated;$('vaultStage').hidden=!authenticated;
  if(authenticated)showVaultStage();
  $('vaultStatus').textContent=tr('vault_locked');setConnected(false);
  if(broadcast)try{vaultLockChannel?.postMessage({action:'lock'});}catch{}
  toast('Vault locked');
}
if(vaultLockChannel)vaultLockChannel.onmessage=e=>{if(e.data?.action==='lock')lockVault(false);};

function armAutoLock(){clearTimeout(autoLockTimer);if(!vaultKey)return;const remaining=Math.max(0,sessionIdleMs-(Date.now()-lastActivity));autoLockTimer=setTimeout(()=>enforceAutoLock(),remaining);}
function resetAutoLock(){lastActivity=Date.now();try{const s=JSON.parse(sessionStorage.getItem(SESSION_VAULT_CACHE)||'null');if(s){s.lastActivity=lastActivity;sessionStorage.setItem(SESSION_VAULT_CACHE,JSON.stringify(s));}}catch{}armAutoLock();}
function enforceAutoLock(){if(!vaultKey)return false;if(Date.now()-lastActivity>=sessionIdleMs){lockVault();return true;}armAutoLock();return false;}
function noteActivity(){if(!vaultKey)return;if(enforceAutoLock())return;if(Date.now()-lastActivity>2000)resetAutoLock();}
['pointerdown','keydown','touchstart'].forEach(ev=>document.addEventListener(ev,noteActivity,{passive:true}));
document.addEventListener('visibilitychange',()=>{if(document.visibilityState==='visible')enforceAutoLock();});
window.addEventListener('focus',enforceAutoLock);
window.addEventListener('pageshow',enforceAutoLock);

async function connectAndUnlock(){
  await establishSession();
  if(!authenticated)throw Error('请先登录');
  await loadGlobalVault();
  showVaultStage();
  await unlockVault($('passphrase').value);
  await loadPhoneOverrides();showUnlocked();await fullRefresh();refreshVersionInfo().catch(()=>{});startRealtime();
  await storeTrustedVault();
}
async function loginFlow(){await establishSession();await finishLogin();}
async function importGateRecovery(){
  $('recoveryKey').value=$('gateRecoveryKey').value;
  await importRecoveryFlow();
  $('gateRecoveryKey').value='';
  await loadPhoneOverrides();showUnlocked();await fullRefresh();refreshVersionInfo().catch(()=>{});startRealtime();
  await storeTrustedVault();
}
async function createVaultFlow(){
  if(!authenticated)throw Error('请先登录');
  const epoch=securityEpoch;
  await loadGlobalVault();
  if(globalVault.initialized){showVaultStage();throw Error('共享 Vault 已初始化，只需输入原密码');}
  const passphrase=$('passphrase').value;
  let raw;
  if(localStorage.getItem(VAULT_STORE)){
    raw=await unwrapLegacyVault(passphrase);
  }else{
    if(!confirm('将首次创建全局 Vault。若现有节点由另一 Vault 配对，需重新配对或重新同步手机原始短信。继续？'))return;
    raw=crypto.getRandomValues(new Uint8Array(32));
  }
  try{
    await initGlobalVault(raw,passphrase);
    showVaultStage();
    await importVault(raw,epoch);
    $('passphrase').value='';
    await loadPhoneOverrides();showUnlocked();await fullRefresh();refreshVersionInfo().catch(()=>{});startRealtime();
    await storeTrustedVault();
  }finally{raw.fill(0);}
}
async function changeGlobalVaultPassphrase(){
  if(!vaultRaw || !globalVault?.initialized)throw Error('请先解锁共享 Vault');
  const password=$('newVaultPassphrase').value;
  if(password.length<10)throw Error('新 Vault 密码至少 10 位');
  if(password!==$('confirmVaultPassphrase').value)throw Error('两次输入的 Vault 密码不一致');
  const raw=new Uint8Array(vaultRaw);
  try{
    const envelope=await makeGlobalEnvelope(raw,password);
    await ensureStepUp();
    await api('/api/v1/vault/rewrap',{method:'POST',body:{
      vaultId:globalVault.vaultId,keyId:globalVault.keyId,
      expectedGeneration:globalVault.generation,envelope}});
    await loadGlobalVault();
    localStorage.removeItem(VAULT_STORE);
    $('newVaultPassphrase').value='';$('confirmVaultPassphrase').value='';
    toast('共享 Vault 密码已更新；所有管理终端将使用新密码解锁');
  }finally{raw.fill(0);}
}

async function loadDevices(){
  const epoch=securityEpoch;
  const d=await api('/api/v1/devices');if(epoch!==securityEpoch||!vaultKey)return;
  const next=d.devices||[];
  const previousSms=new Map(devices.map(x=>[x.id,x.smsEpoch||0]));
  if(devices.length && (devices.some(x=>!next.some(n=>n.id===x.id)) ||
      next.some(x=>previousSms.has(x.id) && previousSms.get(x.id)!==(x.smsEpoch||0)))){
    resetEventCache();
  }
  // Notify only after an observed online->offline transition persists for 120 seconds.
  for(const prior of devices){
    const current=next.find(x=>x.id===prior.id);
    if(!current||current.revoked){
      clearTimeout(offlineTimers.get(prior.id));offlineTimers.delete(prior.id);offlineNotified.delete(prior.id);
      continue;
    }
    if(prior.online&&!current.online&&!offlineTimers.has(prior.id)){
      const timer=setTimeout(()=>{
        offlineTimers.delete(prior.id);
        if(!vaultKey||!devices.some(x=>x.id===prior.id&&!x.online&&!x.revoked))return;
        offlineNotified.add(prior.id);
        notificationCenter.record({id:'offline:'+prior.id+':'+Date.now(),
          kind:'device_offline',deviceId:prior.id}).catch(()=>{});
      },120000);
      offlineTimers.set(prior.id,timer);
    }
    if(current.online){
      clearTimeout(offlineTimers.get(prior.id));offlineTimers.delete(prior.id);
      if(offlineNotified.delete(prior.id))notificationCenter.record({
        id:'recovered:'+prior.id+':'+Date.now(),kind:'device_recovered',deviceId:prior.id}).catch(()=>{});
    }
  }
  const oldKeys=new Map(devices.map(x=>[x.id,[x.keyId,x.wrappedKey,x.pendingKeyId,x.historicalWrappedKeys].map(v=>JSON.stringify(v||'')).join('|')]));
  for(const node of next)if(oldKeys.get(node.id)!==[node.keyId,node.wrappedKey,node.pendingKeyId,node.historicalWrappedKeys].map(v=>JSON.stringify(v||'')).join('|'))deviceKeyCache.delete(node.id);
  devices=next;
  // Decrypt SIM numbers locally; the Relay only stores an opaque Node-Key envelope.
  for(const d of devices){
    if(epoch!==securityEpoch||!vaultKey)return;
    const n=d.state?.encryptedSimNumbers;
    if(!n||!vaultKey)continue;
    try{
      const event={deviceId:d.id,eventId:n.eventId,kind:'device.sim_inventory',occurredAt:n.occurredAt,subscriptionId:'-1',hasOtp:false,ciphertext:n.ciphertext};
      const clear=await decryptEvent(event);
      if(epoch!==securityEpoch||!vaultKey)return;
      d.state._phoneNumbers=Array.isArray(clear.numbers)?clear.numbers:[];
    }catch(err){console.warn('SIM number inventory unavailable',d.id,err.name);}
  }
  if(epoch!==securityEpoch||!vaultKey)return;
  renderDevices();renderDeviceSelectors();updateReplyDevices();renderInbox();syncSendControls();
}
async function ingestEvents(batch,notify=true,signal,bounded=false){
  const epoch=securityEpoch, dataGeneration=eventDataGeneration;
  let changed=false;
  for(const e of batch){
    if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey||signal?.aborted)return false;
    // The location endpoint is opt-in: general SMS/event refresh never decrypts coordinates.
    if(e.kind==='device.location')continue;
    const id=e.deviceId+':'+e.eventId;
    if(eventIds.has(id))continue;
    // An SMS uploaded today can carry an older provider timestamp. Keep it visible
    // instead of discarding new Relay sequences solely due to message age.
    let row;
    try{
      const payload=await decryptEvent(e);row=Object.assign({},e,{payload});
    }catch(err){row=Object.assign({},e,{payload:null,decryptError:true,decryptCategory:decryptFailureCategory(e,err)});}
    // Reset and cancellation are independent of Vault lock. Do not restore old
    // plaintext after a purge or mark an interrupted decryption as ingested.
    if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey||signal?.aborted)return false;
    if(eventIds.has(id))continue; // A concurrent incremental page may have won.
    historyBudget.addEvent(row,bounded);
    events.push(e);eventIds.add(id);decryptedEvents.push(row);changed=true;
    historyIndex.addEvent(row);
    if(notify&&!row.decryptError)maybeNotify(row);
  }
  return changed;
}
async function loadEvents(){
  if(!vaultKey)return;
  const epoch=securityEpoch, dataGeneration=eventDataGeneration;
  const bootstrapping=!initialEventsLoaded;
  if(!initialEventsLoaded){
    const head=await api('/api/v1/events?latest=1&limit=1');if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    lastSeq=head.events?.[0]?.seq||0;
    const response=await api('/api/v1/events?order=occurred&scope=sms&limit=100');if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    const first=validateHistoryPage(response,null,100);
    await ingestEvents(first.events,false);
    if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    olderCursor=first.cursor;historyHasMore=first.hasMore;
    // Recent uploads can contain old-dated messages excluded by occurredAt paging.
    // Historical/overlapping pages must never advance the incremental cursor.
    // Catch up from the head captured BEFORE either initial page was requested.
    // Keep the newest unfiltered page: SIM profile and device events still
    // supply historical source labels and operational notifications.
    const newest=await api('/api/v1/events?latest=1&limit=100');
    if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    await ingestEvents(newest.events||[],false);
    if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    initialEventsLoaded=true;renderInbox();
  }
  let changed=false,loops=0,caughtUp=false;
  while(loops++<3){
    const r=await api('/api/v1/events?since='+lastSeq+'&limit=100');if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    const batch=r.events||[];
    if(!batch.length){caughtUp=true;break;}
    changed=await ingestEvents(batch,!bootstrapping)||changed;
    if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
    lastSeq=Math.max(lastSeq,...batch.map(e=>Number(e.seq)||0));
    if(batch.length<100){caughtUp=true;break;}
  }
  if(epoch===securityEpoch&&dataGeneration===eventDataGeneration&&vaultKey){
    incrementalCaughtUp=caughtUp;
    if(changed)renderInbox();else renderHistoryCoverage();
  }
}
async function loadOlder(){
  if(!vaultKey)return;
  if(historyFetchInFlight)return historyFetchInFlight;
  const threads=buildThreads(filteredEvents());
  if(visibleCount<threads.length){visibleCount=Math.min(visibleCount+30,threads.length);renderInbox();return;}
  if(historyBudget.limited)return;
  if(!historyHasMore||!olderCursor)return;
  const epoch=securityEpoch, dataGeneration=eventDataGeneration;
  await fetchHistoryPage();
  if(epoch!==securityEpoch||dataGeneration!==eventDataGeneration||!vaultKey)return;
  visibleCount=Math.min(visibleCount+30,buildThreads(filteredEvents()).length);renderInbox();
}
function clearHistoryState(){
  historyBackfill.reset();historyRequestController?.abort();historyRequestController=null;
  historyFetchInFlight=null;historyIndex.clear();historyBudget.clear();incrementalCaughtUp=false;
}
async function fetchHistoryPage({limit=50,signal}={}){
  // A background backfill can follow a manual page, but never issue concurrent
  // requests for the same checkpoint. Manual loadOlder already joins this task.
  if(historyFetchInFlight)await historyFetchInFlight;
  if(signal?.aborted)throw signal.reason||new DOMException('History stopped','AbortError');
  if(!vaultKey||!initialEventsLoaded||!historyHasMore)return {loaded:0};
  if(!olderCursor)throw Error('History checkpoint unavailable. Refresh before continuing.');
  const epoch=securityEpoch,dataGeneration=eventDataGeneration,cursor={...olderCursor};
  const controller=new AbortController(),abort=()=>controller.abort();
  signal?.addEventListener('abort',abort,{once:true});
  historyRequestController=controller;
  const current=()=>epoch===securityEpoch&&dataGeneration===eventDataGeneration&&!!vaultKey&&!controller.signal.aborted;
  const task=(async()=>{
    const response=await api('/api/v1/events?order=occurred&scope=sms&limit='+limit+'&beforeTime='+cursor.time+'&beforeSeq='+cursor.seq,{signal:controller.signal});
    if(!current())return {loaded:0};
    const page=validateHistoryPage(response,cursor,limit),before=decryptedEvents.length;
    await ingestEvents(page.events,false,controller.signal,true);
    if(!current())return {loaded:0};
    // Commit only after every row, including unreadable rows, has been ingested.
    // Incremental lastSeq is deliberately independent of this history cursor.
    olderCursor=page.cursor;historyHasMore=page.hasMore;
    return {loaded:decryptedEvents.length-before};
  })();
  historyFetchInFlight=task;renderHistoryCoverage();
  try{return await task;}catch(error){if(!controller.signal.aborted)throw error;return {loaded:0};}
  finally{
    signal?.removeEventListener('abort',abort);
    if(historyFetchInFlight===task)historyFetchInFlight=null;
    if(historyRequestController===controller)historyRequestController=null;
    if(epoch===securityEpoch&&dataGeneration===eventDataGeneration&&vaultKey)renderInbox();
  }
}
async function releaseHistoryCache(){
  if(!vaultKey)return;
  const epoch=securityEpoch;
  resetEventCache();renderInbox();
  await fullRefresh();
  if(epoch===securityEpoch&&vaultKey&&!initialEventsLoaded)await loadEvents();
}

let refreshing=null;
async function fullRefresh(){
  if(refreshing)return refreshing;
  const epoch=securityEpoch;
  refreshing=(async()=>{try{try{await loadVaultSettings();}catch(error){if(epoch===securityEpoch&&vaultKey&&$('metadataSyncStatus'))$('metadataSyncStatus').textContent='SIM 标签同步暂不可用 / SIM label sync unavailable: '+error.message;}if(epoch!==securityEpoch||!vaultKey)return;await loadDevices();if(epoch!==securityEpoch||!vaultKey)return;await loadPool();if(epoch!==securityEpoch||!vaultKey)return;await loadEvents();if(epoch!==securityEpoch||!vaultKey)return;await loadCommandActivity();if(epoch!==securityEpoch||!vaultKey)return;await loadLifecycleHistory();if(epoch===securityEpoch&&vaultKey)setConnected(true);}catch(e){if(epoch===securityEpoch)setConnected(false);throw e;}finally{refreshing=null;}})();
  return refreshing;
}
function scheduleRefresh(){clearTimeout(refreshTimer);refreshTimer=setTimeout(()=>{if(vaultKey)fullRefresh().catch(e=>toast(e.message));},150);}
function startRealtime(){if(!vaultKey)return;if(eventSource)eventSource.close();if('EventSource'in window){eventSource=new EventSource('/api/v1/stream',{withCredentials:true});eventSource.addEventListener('change',scheduleRefresh);eventSource.onopen=()=>{if(vaultKey)setConnected(true);};eventSource.onerror=()=>setConnected(false);}clearInterval(pollTimer);pollTimer=setInterval(()=>{if(vaultKey)fullRefresh().catch(()=>{});},60000);}

function deviceCanSendSms(d){
  if(!d||d.revoked||d.resetRequestedAt)return false;
  const state=d.state||{};
  // Modem agents are independent send-capable nodes, not Android SMS role holders.
  if(d.nodeType==='modem'||state.nodeType==='modem')
    return state.smsOperational!==false && nodeChannels(d).length>0;
  if(!nodeChannels(d).length)return false;
  // Companion nodes are read-only by default. A developer test override must be
  // explicitly reported, time-limited by the node, and revalidated before sending.
  if(state.smsMode==='companion')
    return state.smsDeveloperOverride===true && state.smsSendPermission===true &&
      state.smsSendAllowed===true;
  if(state.smsMode!=='default')return false;
  if(state.smsSendPermission!==true)return false;
  return state.smsSendAllowed!==false;
}
function sendingDevices(){return devices.filter(deviceCanSendSms);}
function hasSmsSending(){return sendingDevices().length>0;}
function syncSendControls(){
  $('newSmsBtn').hidden=!vaultKey || !document.getElementById('view-inbox').classList.contains('active') || !hasSmsSending();
  if(activeConversationKey && !hasSmsSending())$('replyComposer').hidden=true;
}
function renderDeviceSelectors(){const filters=$('deviceFilter'),send=$('sendDevice'),oldF=filters.value,oldS=send.value;filters.innerHTML='<option value="">'+escapeHtml(tr('all_devices'))+'</option>'+devices.map(d=>'<option value="'+escapeHtml(d.id)+'">'+escapeHtml(d.name)+'</option>').join('');send.innerHTML='<option value="">'+escapeHtml(tr('sim_node'))+'</option>'+sendingDevices().map(d=>'<option value="'+escapeHtml(d.id)+'">'+escapeHtml(d.name)+'</option>').join('');if(Array.from(filters.options).some(o=>o.value===oldF))filters.value=oldF;if(Array.from(send.options).some(o=>o.value===oldS))send.value=oldS;updateSubscriptionSelector();}
// Indexed once per event-generation rather than re-sorting every decrypted SMS
// and SIM source label while rendering a conversation.
let simProfileIndexVersion='',simProfileIndex=new Map();
function latestSimProfiles(){
  const version=eventDataGeneration+':'+decryptedEvents.length;
  if(simProfileIndexVersion===version)return simProfileIndex;
  const next=new Map();
  for(const e of decryptedEvents){
    if(e.kind!=='sim.profile'||!e.payload)continue;
    const p=e.payload,channel=String(p.channelId||''),revision=Number(p.channelRevision||1);
    if(!channel)continue;
    const key=e.deviceId+'|'+channel+'|'+revision,old=next.get(key);
    if(!old||Number(e.occurredAt||0)>=Number(old.occurredAt||0))next.set(key,e);
  }
  simProfileIndex=next;simProfileIndexVersion=version;
  return next;
}
function nodeChannels(d){
  if(!d||!d.state)return[];
  const channels=Array.isArray(d.state.channels)&&d.state.channels.length?d.state.channels:(d.state.subscriptions||[]).map(s=>Object.assign({id:s.channelId||String(s.subscriptionId),localId:String(s.subscriptionId),revision:s.channelRevision||1,kind:'android-sim'},s));
  const phones=d.state._phoneNumbers||[];
  const profiles=latestSimProfiles();
  return channels.map(ch=>{
    const found=phones.find(n=>String(n.channelId)===String(ch.id));
    const profile=profiles.get(d.id+'|'+String(ch.id)+'|'+Number(ch.revision||ch.channelRevision||1))?.payload;
    return {...ch,alias:channelAliases[phoneOverrideKey(d,ch)]||profile?.tag||ch.alias,
      phoneNumber:String(phoneOverrides[phoneOverrideKey(d,ch)]||found?.number||
        (profile?.tail?'••••'+profile.tail:'')).trim()};
  });
}
function channelTitle(ch){return (ch.phoneNumber?ch.phoneNumber+' · ':'')+(ch.alias||ch.displayName||ch.carrierName||ch.id);}
function messageChannelLabel(e){
  const p=e.payload||{},revision=Number(p.channelRevision||0);
  if(!p.channelId||!revision)return tr('historical_sim_unverified');
  const d=devices.find(x=>x.id===e.deviceId);
  const channel=nodeChannels(d).find(ch=>String(ch.id)===String(p.channelId)&&
    Number(ch.revision||ch.channelRevision||1)===revision);
  return channel?channelTitle(channel):(p.simTag||p.channelId)+' · '+(getLocale()==='zh-CN'?'历史版本':'historical revision');
}
function updateSubscriptionSelector(preferred,revision){
  const el=$('sendSubscription'),selected=preferred??el.value,priorRevision=revision??Number(el.selectedOptions[0]?.dataset.revision||0);
  const d=devices.find(x=>x.id===$('sendDevice').value),channels=nodeChannels(d);
  el.innerHTML='<option value="">'+escapeHtml(tr('sim_subscription'))+'</option>'+channels.map(ch=>'<option value="'+escapeHtml(String(ch.id))+'" data-local-id="'+escapeHtml(String(ch.localId==null?'':ch.localId))+'" data-revision="'+escapeHtml(String(ch.revision||ch.channelRevision||1))+'">'+escapeHtml(channelTitle(ch))+' · '+escapeHtml(ch.carrierName||ch.kind||'')+'</option>').join('');
  if([...el.options].some(o=>o.value===selected&&Number(o.dataset.revision)===priorRevision))el.value=selected;
}
function renderCommandActivity(commands){
  const box=$('commandActivity');if(!box||!vaultKey)return;
  const zh=getLocale()==='zh-CN';
  const types={'sms.send':zh?'发送短信':'SMS send','sms.sync_recent':zh?'同步最近短信':'Sync recent','sms.sync_older':zh?'同步更早短信':'Sync older','sms.sync_history':zh?'同步更早短信':'Sync older','sms.restore_history':zh?'恢复本机历史':'Restore history','diagnostics.request':zh?'设备诊断':'Diagnostics','device.refresh_state':zh?'刷新设备状态':'Refresh device','device.network_policy':zh?'联网策略':'Network policy','node.rotate_key':zh?'密钥轮换':'Key rotation','ota.install':zh?'远程 APK 更新':'Remote APK update','ota.cancel':zh?'取消远程更新':'Cancel remote update'};
  const statuses={queued:zh?'已排队':'Queued',dispatched:zh?'已下发':'Dispatched',outcome_unknown:zh?'结果待确认，请勿重复发送':'Outcome unknown; do not resend',submitted:zh?'已提交运营商':'Submitted',sent:zh?'已发送':'Sent',delivered:zh?'已送达':'Delivered',succeeded:zh?'节点已执行':'Executed',failed:zh?'失败':'Failed',rejected:zh?'已拒绝':'Rejected',expired:zh?'已过期，执行结果未确认':'Expired; execution not confirmed'};
  box.innerHTML=commands.length?commands.map(c=>{
    const detail=c.result||{};
    const status=c.type==='ota.install'
      ?({queued:zh?'等待设备领取':'Queued',dispatched:zh?'设备已领取':'Dispatched',
          outcome_unknown:zh?'结果待确认':'Outcome unknown',
          submitted:zh?'已接收安装请求，等待版本确认':'Installation requested, awaiting version verification',
          succeeded:zh?'更新已确认':'Update confirmed',
          failed:zh?'更新失败':'Update failed',
          rejected:zh?'设备拒绝':'Rejected',
          expired:zh?'命令过期':'Expired'}[c.state]||c.state||'—')
      :(statuses[c.state]||c.state||'—');
    const progress=c.type.startsWith('sms.sync_')&&c.state==='succeeded'
      ?' · '+(zh?'扫描':'Scanned')+' '+escapeHtml(detail.scanned??'—')+', '+(zh?'新排队':'New queued')+' '+escapeHtml(detail.queued??'—'):'';
    const reason=detail.reason?' · '+escapeHtml(detail.reason):'';
    return '<div class="command-item"><span class="command-label">'+escapeHtml(types[c.type]||c.type)+'<small>'+escapeHtml(deviceName(c.deviceId))+' · '+fmtTime(c.createdAt)+'</small></span><span class="command-status">'+escapeHtml(status)+progress+reason+'</span></div>';
  }).join(''):'<p class="hint">'+(zh?'暂无设备操作。':'No recent device operations.')+'</p>';
}
async function loadCommandActivity(){
  if(!vaultKey)return;
  const epoch=securityEpoch;
  const result=await api('/api/v1/commands/recent?limit=20');
  if(epoch!==securityEpoch||!vaultKey)return;
  const commands=result.commands||[];
  recentCommands=commands;
  if(commandsSnapshotInitialized){
    for(const c of commands){
      const id=String(c.id||c.commandId||''),state=String(c.state||'');
      const previous=knownCommandStates.get(id);
      if(!id||!previous||previous===state)continue;
      const isFail=['failed','rejected','expired'].includes(state);
      const isDone=['succeeded','delivered'].includes(state);
      if(!isFail&&!isDone)continue;
      const update=c.type==='ota.install';
      notificationCenter.record({id:'command:'+id+':'+state,
        kind:update?(isFail?'update_failed':'update_done'):(isFail?'task_failed':'task_done'),
        deviceId:c.deviceId||''}).catch(()=>{});
    }
  }
  for(const c of commands)if(c.id||c.commandId)knownCommandStates.set(String(c.id||c.commandId),String(c.state||''));
  commandsSnapshotInitialized=true;
  renderCommandActivity(commands);
  await renderSendCenter();
}
async function loadLifecycleHistory(){
  if(!vaultKey)return;
  const epoch=securityEpoch;
  const result=await api('/api/v1/audit?limit=200');
  const container=$('lifecycleHistory');
  if(!container||!vaultKey||epoch!==securityEpoch)return;
  const relevant=(result.audit||[]).filter(row=>row.action.startsWith('device.reset.')||row.action.startsWith('device.revoke')||row.action.startsWith('device.token.')||row.action==='device.sms.purge').slice(0,20);
  container.textContent=relevant.map(row=>fmtTime(row.occurred_at)+' · '+row.action+' · '+row.target).join('\n')||'暂无设备清理记录';
}
function resetEventCache(){
  eventDataGeneration++;
  clearHistoryState();
  events=[];decryptedEvents=[];eventIds.clear();
  simProfileIndex.clear();simProfileIndexVersion='';
  lastSeq=0;oldestSeq=0;initialEventsLoaded=false;olderCursor=null;historyHasMore=true;visibleCount=40;lastAutoScroll=-1;
  activeConversationKey=null;
  $('smsLayout').classList.remove('conversation-open');
}
let updatePolling=null;
async function refreshUpdateInfo(force=false){
  const zh=getLocale()==='zh-CN', el=$('updateStatus');
  if(!el||!vaultKey)return;
  const epoch=securityEpoch;
  el.textContent=zh?'正在查询版本信息…':'Checking available updates…';
  let result;
  try{result=await api('/api/v1/update'+(force?'?refresh=1':''));}catch(error){if(epoch===securityEpoch&&vaultKey)el.textContent=(zh?'检查失败：':'Check failed: ')+error.message;return;}
  if(epoch!==securityEpoch||!vaultKey)return;
  const phase=result.phase||'idle', latest=result.latest||null;
  const states={queued:'排队中',checking:'检查版本',downloading:'下载中',
    verifying_image:'验证签名并拉取镜像',verified_image:'已验证镜像',backup:'备份数据',switching:'切换容器',
    verifying:'正在验证',complete:'更新成功',rolling_back:'自动回滚中',
    rolled_back:'已回滚',failed:'更新失败',rollback_failed:'回滚失败',
    interrupted:'更新中断',idle:'就绪'};
  const status=states[phase]||phase;
  const ignored=result.ignoredLatest;
  const version=latest||'—';
  const discovery=result.releaseError
    ?(zh?' · 检查失败：':' · Release check failed: ')+result.releaseError
    :(result.latestFromCache
      ?(zh?' · 缓存 ':' · Cached ')+Math.max(0,Number(result.cacheAgeSeconds||0))+'s'
      :(result.latestCheckedAt?(zh?' · 刚刚已检查':' · Checked just now'):'')); 
  el.textContent=(zh?'服务端 ':'Server ')+'v'+(result.installed||'?')+
      (zh?' · 最新 ':' · Latest ')+(latest?'v'+latest:'—')+' · '+status+
      (result.available?(zh?' · 发现新版本':' · Update available'):'')+
      (ignored?(zh?'（已忽略）':' (ignored)'):'')+
      discovery+(result.error?' · '+result.error:'');
  $('applyUpdateBtn').hidden=!result.canInstall||
    ['queued','checking','downloading','building','verifying_image','verified_image','backup','switching','verifying','rolling_back'].includes(phase);
  $('ignoreUpdateBtn').hidden=!latest||!result.available;
  $('ignoreUpdateBtn').textContent=ignored?(zh?'恢复提醒':'Restore reminders'):(zh?'忽略此版本':'Ignore this version');
  $('updateAgentHelp').textContent=(result.agent&&result.mode==='rootless-verified')?'':(zh?
    '安全更新未启用：请迁移到 Rootless Docker，以普通用户运行 scripts/install-updater.sh；不支持旧版 root 更新器。':
    'Verified updater unavailable. Configure rootless Docker and run scripts/install-updater.sh without sudo; legacy root updater is disabled.');
  if(result.agentError)$('updateAgentHelp').textContent+=' · '+result.agentError;
  const backup=result.lastBackup,backupStatus=$('backupStatus');
  if(backupStatus)backupStatus.textContent=backup?.integrityChecked===true&&/^[a-f0-9]{64}$/.test(backup.sha256||'')?
    (zh?'最近升级备份：':'Last upgrade backup: ')+fmtTime(backup.createdAt)+' · '+Math.ceil(Number(backup.bytes||0)/1024)+' KiB · '+(zh?'数据库版本 ':'DB schema ')+Number(backup.schemaVersion)+'\nSHA-256: '+backup.sha256+'\n'+
      (zh?'完整性已校验；恢复演练需在部署主机执行 verify_backup.py --restore-check。':'Integrity checked; run verify_backup.py --restore-check on the deployment host for a restore rehearsal.'):
    (zh?'更新器尚未报告已校验的备份。可在部署主机运行 scripts/backup.sh，并用 scripts/verify_backup.py --restore-check 验证恢复。':'No verified backup reported by the updater. Run scripts/backup.sh and scripts/verify_backup.py --restore-check on the deployment host.');
  clearTimeout(updatePolling);
  if(['queued','checking','downloading','building','verifying_image','verified_image','backup','switching','verifying','rolling_back'].includes(phase))
    updatePolling=setTimeout(()=>refreshUpdateInfo().catch(e=>toast(e.message)),3500);
}
async function applyServerUpdate(){
  const status=await api('/api/v1/update');
  if(!status.agent||status.mode!=='rootless-verified'||!status.available||status.ignoredLatest)throw new Error('No installable update');
  if(!confirm((status.channel==='dev'?'将安装 GitHub Dev 测试版本 v':'将安装 GitHub Stable 正式版本 v')+status.latest+'，将备份数据库并短暂重启服务。是否继续？'))return;
  await ensureStepUp();
  await api('/api/v1/update/apply',{method:'POST',body:{version:status.latest}});
  toast('升级任务已提交');await refreshUpdateInfo();
}
async function toggleIgnoreUpdate(){
  const status=await api('/api/v1/update');
  if(!status.latest)throw new Error('No release found');
  await ensureStepUp();
  await api('/api/v1/update/ignore',{method:'POST',
    body:{version:status.ignoredLatest?null:status.latest}});
  await refreshUpdateInfo();
}

async function refreshVersionInfo(){
  const el=$('deploymentInfo');
  if(!el)return;
  const info=await api('/api/v1/version');
  const deployed=info.deployedAt||null;
  const launched=info.startedAt?new Date(info.startedAt*1000).toLocaleString():null;
  const buildDate=deployed?new Date(deployed).toLocaleString():null;
  const zh=getLocale()==='zh-CN';
  const releaseChannel=info.channel==='dev'?'DEV / 测试版':'STABLE / 稳定版';
  el.textContent='SIM Hub '+releaseChannel+' · v'+(info.version||'?')+' · '+(buildDate?(zh?'部署：':'Deployed: ')+buildDate:(zh?'服务启动：':'Started: ')+(launched||'—'));
  if($('deploymentInfoSettings'))$('deploymentInfoSettings').textContent=el.textContent;
  nodeBaseUrl=info.nodeBaseUrl||(!info.separateSurfaces?location.origin:'');
  $('nodeEndpointValue').value=nodeBaseUrl;
  $('copyNodeEndpoint').disabled=!nodeBaseUrl;
  $('nodeAddressHint').textContent=nodeBaseUrl?tr('ux_node_valid'):tr('ux_node_missing');
}

async function loadPool(){
  if(!vaultKey)return;
  poolState=await api('/api/v1/pool');
  renderPool();
}
function renderPool(){
  const target=$('smsPoolMembers');if(!target)return;
  if(!poolState){target.textContent='尚未加载设备同步状态';return;}
  target.innerHTML='<p class="hint">仅已在 Android 主动开启的设备可加入。管理员必须解锁 Vault 并批准加密密钥分发。</p>'+
    (poolState.rotationRequired?'<p role="alert" class="hint">已撤销成员访问，但新密钥尚未分发。共享上传已安全暂停。<button class="primary mini" data-pool-action="rotate">完成待处理密钥轮换</button></p>':'')+
    poolState.members.map(m=>{
      const d=devices.find(x=>x.id===m.id);
      const status=!m.requested?'待设备开启':m.approved?'已授权':'等待授权';
      const action=m.requested&&!m.approved?'<button class="primary mini" data-pool-action="approve" data-id="'+escapeHtml(m.id)+'">授权加入</button>':
        m.approved?'<button class="danger mini" data-pool-action="revoke" data-id="'+escapeHtml(m.id)+'">撤销共享</button>':'';
      return '<div class="row between wrap pool-member"><span><strong>'+escapeHtml(d?.name||m.name||m.id)+'</strong> · '+
        escapeHtml(status)+'</span>'+action+'</div>';
    }).join('')+'<small class="hint">密钥版本：'+escapeHtml(String(poolState.epoch||0))+'</small>';
}
async function poolVaultEncrypt(raw,epoch){
  const iv=crypto.getRandomValues(new Uint8Array(12));
  const ct=new Uint8Array(await crypto.subtle.encrypt(
    {name:'AES-GCM',iv,additionalData:enc.encode('simhub-pool-vault-v1|default|'+epoch)},vaultKey,raw));
  return {v:1,alg:'A256GCM',iv:b64u(iv),ct:b64u(ct)};
}
async function poolVaultDecrypt(envelope,epoch){
  const raw=await crypto.subtle.decrypt({name:'AES-GCM',iv:unb64u(envelope.iv),
    additionalData:enc.encode('simhub-pool-vault-v1|default|'+epoch)},vaultKey,unb64u(envelope.ct));
  return new Uint8Array(raw);
}
async function poolMemberEncrypt(deviceId,raw,epoch){
  const node=await deviceCrypto(deviceId),iv=crypto.getRandomValues(new Uint8Array(12));
  const ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,
    additionalData:enc.encode('simhub-pool-member-v1|default|'+deviceId+'|'+epoch)},node.key,raw));
  return {v:1,alg:'A256GCM',iv:b64u(iv),ct:b64u(ct)};
}
async function poolNewKey(){
  const raw=crypto.getRandomValues(new Uint8Array(32));
  const digest=new Uint8Array(await crypto.subtle.digest('SHA-256',raw));
  return {raw,keyId:b64u(digest.slice(0,12))};
}
async function grantPoolDevice(deviceId){
  if(!vaultKey)throw new Error('Vault locked');
  await ensureStepUp();
  await loadPool();
  const state=poolState,m=state.members.find(m=>m.id===deviceId);
  if(!m?.requested)throw new Error('请先在 Android 设备开启共享');
  let raw,keyId,vaultEnvelope,epoch=state.epoch;
  if(!epoch){
    epoch=1;const k=await poolNewKey();raw=k.raw;keyId=k.keyId;
    vaultEnvelope=await poolVaultEncrypt(raw,epoch);
  }else{
    raw=await poolVaultDecrypt(state.vaultEnvelope,epoch);
    keyId=state.keyId;
    const digest=b64u(new Uint8Array(await crypto.subtle.digest('SHA-256',raw)).slice(0,12));
    if(digest!==keyId)throw new Error('共享密钥身份不匹配');
  }
  try{
    const memberEnvelope=await poolMemberEncrypt(deviceId,raw,epoch);
    const historyEnvelopes={};
    for(const past of (state.keys||[]).filter(k=>k.epoch<epoch)){
      const pastRaw=await poolVaultDecrypt(past.vaultEnvelope,past.epoch);
      try{
        const digest=b64u(new Uint8Array(await crypto.subtle.digest('SHA-256',pastRaw)).slice(0,12));
        if(digest!==past.keyId)throw new Error('历史池密钥身份不匹配');
        historyEnvelopes[String(past.epoch)]=await poolMemberEncrypt(deviceId,pastRaw,past.epoch);
      }finally{pastRaw.fill(0);}
    }
    await api('/api/v1/pool/authorize',{method:'POST',body:{deviceId,epoch,keyId,
      vaultEnvelope,memberEnvelope,historyEnvelopes}});
  }finally{raw.fill(0);}
  await loadPool();
}
async function rotatePool(){
  await ensureStepUp();
  await loadPool();
  if(!poolState?.epoch)return;
  const key=await poolNewKey(),epoch=poolState.epoch+1;
  try{
    const members={};
    for(const m of poolState.members.filter(m=>m.requested&&m.approved))
      members[m.id]=await poolMemberEncrypt(m.id,key.raw,epoch);
    const vaultEnvelope=await poolVaultEncrypt(key.raw,epoch);
    await api('/api/v1/pool/rotate',{method:'POST',body:{keyId:key.keyId,expectedEpoch:poolState.epoch,vaultEnvelope,members}});
  }finally{key.raw.fill(0);}
  await loadPool();
}
async function revokePoolDevice(deviceId){
  await ensureStepUp();
  await api('/api/v1/pool/revoke',{method:'POST',body:{deviceId}});
  try{await rotatePool();}catch(e){await loadPool();throw new Error('共享权限已撤销，但需要完成密钥轮换：'+e.message);}
}


function deviceButtons(d) {
  const action=(key,label,danger=false)=>'<button class="'+(danger?'danger':'ghost')+' mini" type="button" data-action="'+key+'" data-id="'+escapeHtml(d.id)+'">'+escapeHtml(label)+'</button>';
  const ota=d.state||{},sdk=Number(ota.sdk||0);
  const otaVisible=d.nodeType==='android'&&versionAtLeast(d.appVersion,'0.13.3')&&
    ota.remoteOtaSupported===true&&(sdk>=36 || ota.remoteOtaDeveloperOverride===true);
  const otaReady=otaVisible&&ota.remoteOtaAuthorized===true&&
    ota.remoteOtaInstallPermission===true;
  const zh=getLocale()==='zh-CN';
  const otaStatus=otaView(d);
  const otaStage={checking:'检查版本',downloading:'下载中',verified:'已校验',
    installing:'安装中',awaiting_confirmation:'等待手机确认',
    verification_pending:'状态待核实',version_confirmed:'目标版本已安装 · 等待回执',
    succeeded:'已更新',failed:'更新失败',idle:'空闲'}[otaStatus.stage]||'待检测';
  const otaLabel=zh?otaStage:({verification_pending:'Verification pending',version_confirmed:'Target version installed · awaiting ACK'}[otaStatus.stage]||otaStatus.stage);
  const otaCancelable=otaReady&&otaStatus.cancelable;
  const otaDetails=otaVisible?'<div class="action-group"><h4>'+
    (zh?'应用远程更新':'Remote app updates')+'</h4><p class="hint">'+
    escapeHtml(sdk<36?(zh?'开发者测试模式 · 无法保证免确认安装':'Developer test mode · silent install not guaranteed'):
      (zh?'Android 16+ · 系统决定是否需要确认安装':'Android 16+ · Android may request confirmation'))+
    ' · '+escapeHtml(otaLabel)+(ota.remoteOtaError?' · '+escapeHtml(ota.remoteOtaError):'')+
    '</p>'+(otaReady?action('ota-install',zh?'更新到最新签名版':'Update to latest signed version'):'<p class="hint">'+
       escapeHtml(ota.remoteOtaAuthorized!==true
         ?(zh?'请先在安卓设备设置中允许远程应用更新':'Enable remote updates on the Android device first')
         :(zh?'请先在安卓设备上授权安装未知来源应用':'Grant the Android install-sources permission first'))+
    '</p>')+(otaCancelable?action('ota-cancel',zh?'取消未提交的更新':'Cancel pending update'):'')+'</div>':'';

  return '<div class="detail-actions">'+
    '<div class="action-group"><h4>'+escapeHtml(tr('ux_sms_actions'))+'</h4><div class="row wrap">'+
    action('refresh',tr('action_refresh'))+
    (d.nodeType==='android'?action('sync-recent',tr('sync_recent_100'))+action('sync-older',tr('sync_older_100')):'')+
    action('diagnostics',tr('action_diagnostics'))+
    (d.nodeType==='android'&&versionAtLeast(d.appVersion,'0.17.0')?
      action('restore-history',zh?'重建本机历史索引':'Rebuild local SMS history'):'')+
    (d.nodeType==='android'&&versionAtLeast(d.appVersion,'0.5.0')?action('network',tr('mobile_fallback')):'')+
    '</div></div>'+otaDetails+'<details class="action-group destructive-group"><summary>'+escapeHtml(tr('ux_security_actions'))+'</summary><div class="row wrap">'+
    (!d.keyId&&!d.pendingKeyId&&versionAtLeast(d.appVersion,'0.2.0')?action('rotate-key',tr('action_rotate')):'')+
    action('purge-sms',tr('ux_clear_relay'))+
    (!d.revoked? action('revoke',tr('action_revoke'),true):'')+
    (!d.resetRequestedAt&&!d.revoked?action('reset-device',tr('ux_unpair'),true):'')+
    action('force-delete',tr('ux_force_delete'),true)+
    '</div></details></div>';
}
function deviceStatusText(d) {
  return d.resetRequestedAt?tr('ux_reset_pending'):d.revoked?tr('revoked'):d.online?tr('online'):tr('offline');
}
function renderDeviceDetail(id) {
  const d=devices.find(x=>x.id===id);
  if(!d)return false;
  const content=$('deviceDetailContent');
  const previousScroll=content.scrollTop;
  const mapFrame=content.querySelector('.node-map-frame');
  const oldMapSrc=mapFrame?.querySelector('iframe')?.getAttribute('src');
  const expanded=[...content.querySelectorAll('.node-tasks-details')].map(x=>x.open);
  $('deviceDetailTitle').textContent=d.name;
  content.innerHTML=renderNodeDashboard(d,{
    escapeHtml,fmtTime,deviceStatusText,channels:nodeChannels(d),
    buttons:deviceButtons(d),zh:getLocale()==='zh-CN',
    locationInfo:locationCache.get(d.id)||null,mapVisible:locationMaps.has(d.id)
  });
  // Preserve a deliberately loaded map across routine status refreshes.
  // Rebuilding its iframe on each SSE update would repeatedly disclose position.
  const nextMap=content.querySelector('.node-map-frame');
  if(mapFrame && nextMap && oldMapSrc===nextMap.querySelector('iframe')?.getAttribute('src'))
    nextMap.replaceWith(mapFrame);
  content.querySelectorAll('.node-tasks-details').forEach((x,i)=>{x.open=expanded[i]||false;});
  content.scrollTop=previousScroll;
  return true;
}
function openDeviceDetail(id) {
  if(!vaultKey||!renderDeviceDetail(id))return;
  $('deviceDetailDialog').dataset.deviceId=id;
  if(!$('deviceDetailDialog').open)$('deviceDetailDialog').showModal();
}
function renderDevices() {
  const box=$('deviceList'),online=devices.filter(d=>d.online).length;
  $('deviceSummary').textContent=devices.length?tr('ux_device_count',{total:devices.length,online:online}):tr('ux_device_intro');
  if(!devices.length){
    box.innerHTML='<div class="empty card"><p>'+escapeHtml(tr('no_devices'))+'</p><p class="hint">'+escapeHtml(tr('ux_no_device_help'))+'</p></div>';
  }else{
    box.innerHTML=devices.map(d=>{
      const s=d.state||{},subs=nodeChannels(d),status=deviceStatusText(d);
      const chips=subs.slice(0,3).map(ch=>'<span class="sim-chip">'+escapeHtml(ch.displayName||ch.carrierName||ch.phoneNumber||'SIM')+'</span>').join('');
      return '<article class="card device-card"><button class="device-open" type="button" data-device-open="'+escapeHtml(d.id)+'" aria-label="查看 '+escapeHtml(d.name)+' 详情">'+
        '<span class="device-head"><span class="device-identity"><span class="device-icon" aria-hidden="true"><svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round"><rect x="7" y="2.5" width="10" height="19" rx="2.5"/><path d="M11 18h2"/></svg></span><span class="device-titles"><strong>'+escapeHtml(d.name)+'</strong><small>'+escapeHtml(d.model||d.nodeType||'SIM 节点')+' · '+escapeHtml(d.smsCount??0)+' SMS</small></span></span><span class="status-pill '+(d.online?'online':'')+'">'+escapeHtml(status)+'</span></span>'+
        '<span class="device-chips">'+(chips||'<span class="sim-chip">'+escapeHtml(tr('ux_not_reported'))+'</span>')+'</span>'+
        '<span class="device-card-footer"><span>'+escapeHtml(d.connectionPolicy==='RELAY_WITH_P2P_BACKUP'?'Relay · P2P 备用能力（须单独授权）':'Relay 接入')+' · '+escapeHtml(s.batteryPct==null?'电量 —':s.batteryPct+'%')+' · '+escapeHtml(s.network||tr('ux_unknown_network'))+'</span><span>详情 ›</span></span>'+
        '</button></article>';
    }).join('');
  }
  const detail=$('deviceDetailDialog');
  if(detail?.open&&!renderDeviceDetail(detail.dataset.deviceId))detail.close();
}
function collapseMessageEvents(source){
  const rank={'sms.history':0,'sms.sent':2,'sms.delivered':3,'sms.failed':4},byProvider=new Map(),rest=[];
  for(const e of source){
    const p=e.payload||{},providerId=p.providerId;
    if(p.direction==='out'&&providerId!=null){
      // Provider IDs may repeat across SIM revisions or correspondents. Fold
      // sent/delivered updates only within the same stable physical source.
      const key=JSON.stringify([eventSimKey(e),canonicalAddress(messageAddress(e)),String(providerId)]),old=byProvider.get(key);
      if(!old||(rank[e.kind]||0)>=(rank[old.kind]||0))byProvider.set(key,e);
    }else rest.push(e);
  }
  return rest.concat(Array.from(byProvider.values()));
}
function eventIsInbound(e){
  const p=e.payload||{};
  return e.kind==='sms.received'||p.direction==='in'||(e.kind==='sms.history'&&p.direction!=='out');
}
function messageAddress(e){
  const p=e.payload||{};
  return String((eventIsInbound(e)?p.sender:p.recipient)||p.sender||p.recipient||'').trim();
}
function messageChannel(e){
  const p=e.payload||{},id=String(p.channelId||''),revision=Number(p.channelRevision||0);
  // Android subscription IDs may be recycled after a SIM change.
  if(!id||!revision)return 'unverified:'+String(e.subscriptionId||'');
  return id;
}
function canonicalAddress(value){
  const clean=String(value||'').trim().replace(/[\s()\-]/g,'').toLowerCase();
  const intl=clean.startsWith('00')?'+'+clean.slice(2):clean;
  return /^\+861[3-9]\d{9}$/.test(intl)?intl.slice(3):intl;
}
// The same correspondent on different Nodes/SIM revisions is a distinct conversation.
// Keep the physical source in the stable key; never silently pick a sending SIM.
function threadKey(e){return eventSimKey(e)+'|'+canonicalAddress(messageAddress(e));}
function eventSimKey(e){
  const p=e.payload||{},ch=String(p.channelId||''),rev=Number(p.channelRevision||0);
  return e.deviceId+'|'+(ch&&rev?ch+'|'+rev:'unverified:'+String(p.subscriptionId??e.subscriptionId??-1));
}
function refreshSimFilter(){
  const el=$('simFilter'),prior=el.value;
  const known=new Map();
  for(const e of decryptedEvents){
    if(!e.kind.startsWith('sms.'))continue;
    const key=eventSimKey(e);
    if(!known.has(key))known.set(key,deviceName(e.deviceId)+' · '+messageChannelLabel(e));
  }
  el.innerHTML='<option value="">'+escapeHtml(tr('all_sims'))+'</option>'+
    [...known.entries()].sort((a,b)=>a[1].localeCompare(b[1])).map(([key,label])=>
      '<option value="'+escapeHtml(key)+'">'+escapeHtml(label)+'</option>').join('');
  if([...el.options].some(o=>o.value===prior))el.value=prior;
}
function filteredEvents(){
  const q=normalizeSearch($('search').value.trim()),dev=$('deviceFilter').value,
    sim=$('simFilter').value,kind=$('kindFilter').value;
  const matches=q?historyIndex.search(q):null;
  const matchingDevices=q?new Set(devices.filter(d=>normalizeSearch(deviceName(d.id)).includes(q)).map(d=>d.id)):null;
  const matching=decryptedEvents.filter(e=>
    e.kind.startsWith('sms.')&&(!dev||e.deviceId===dev)&&(!sim||eventSimKey(e)===sim)&&
    (!kind||e.kind===kind))
    .filter(e=>!q||matches.has(eventSearchId(e))||matchingDevices.has(e.deviceId));
  // Filter before folding status updates: a later delivery record with no
  // body must not hide a matching historical record for the same provider ID.
  return collapseMessageEvents(matching);
}
function buildThreads(source){
  const threads=new Map();
  for(const e of source){
    const key=threadKey(e);
    if(!threads.has(key))threads.set(key,[]);
    threads.get(key).push(e);
  }
  return [...threads.entries()].map(([key,messages])=>{
    messages.sort((a,b)=>(a.occurredAt||0)-(b.occurredAt||0));
    return {key,messages,latest:messages[messages.length-1]};
  }).sort((a,b)=>(b.latest.occurredAt||0)-(a.latest.occurredAt||0));
}

function renderHistoryCoverage(){
  const summary=$('historyCoverage');if(!summary||!vaultKey)return;
  const zh=getLocale()==='zh-CN',coverage=summarizeHistoryCoverage(decryptedEvents,devices,$('deviceFilter').value);
  const number=value=>Number(value).toLocaleString(zh?'zh-CN':'en');
  const retained=coverage.retained===null?(zh?'未知':'unknown'):number(coverage.retained);
  let state;
  if(historyBudget.limited)state=zh?'达到本机加载上限；仍有历史未检索':'Local loading budget reached; some history remains unsearched';
  else if(!initialEventsLoaded)state=zh?'正在读取最新记录':'Reading recent records';
  else if(historyBackfill.status==='running')state=zh?'正在加载历史，可停止':'Loading history; you can stop';
  else if(historyBackfill.status==='stopping')state=zh?'正在停止':'Stopping';
  else if(historyBackfill.status==='error')state=zh?'历史加载中断，可继续':'History interrupted; resume is available';
  else if(historyHasMore)state=historyBackfill.status==='paused'?(zh?'已停止，可继续加载':'Stopped; you can resume'):(zh?'仍有更早的 Relay 记录':'Earlier Relay records remain');
  else state=zh?'已读到本次 Relay 历史末尾':'Reached the Relay history end in this scan';
  if(initialEventsLoaded&&!incrementalCaughtUp)state+=zh?'；新上传记录仍在追赶':'; catching up with new uploads';
  summary.textContent=zh?
    '已加载 '+number(coverage.loaded)+' 条记录 · 可检索 '+number(coverage.searchable)+' 条 · Relay 最近统计 '+retained+' 条 · '+state:
    number(coverage.loaded)+' records loaded · '+number(coverage.searchable)+' searchable · Relay last reported '+retained+' · '+state;
  $('historyDetailsTitle').textContent=zh?'检索范围与上传状态':'Search coverage and uploads';
  $('historyExplanation').textContent=(zh?
    '搜索仅覆盖本次解锁后已加载且可解密的记录；索引只在此页面内存中保留，锁定后清除。历史加载覆盖所有设备的 Relay 保留记录。统计按设备范围，不随 SIM、类型或关键词筛选变化；同一短信可能有多条状态记录。Relay 统计是最近一次快照，并非历史总量。':
    'Search covers records loaded and decrypted in this unlocked tab. The index stays in memory and is cleared on lock. History loading reads Relay-retained records for all devices. Counts follow the device scope, before SIM, type or text filters; one SMS can have multiple status records. Relay counts are a recent snapshot, not the total phone history.')+
    (coverage.unreadable?(zh?' 当前有 '+number(coverage.unreadable)+' 条记录无法解密，不包含在正文检索中。':' '+number(coverage.unreadable)+' records could not be decrypted and are excluded from text search.'):'')+
    (zh?' 回溯上限为 '+number(historyBudget.maxRows)+' 条事件或约 '+number(historyBudget.maxEstimatedBytes/1048576)+' MiB 数据（估计值）。达到上限会停止加载并保留“未检索”提示；释放缓存后会从最新记录重新开始。':
      ' Backfill stops at '+number(historyBudget.maxRows)+' loaded events or about '+number(historyBudget.maxEstimatedBytes/1048576)+' MiB of estimated data, with partial coverage clearly marked. Releasing the cache restarts from recent records.');
  const unknown=coverage.pendingUnknownNodes;
  $('historyNodeCoverage').textContent=zh?
    '节点最近上报待上传事件 '+number(coverage.pending)+(unknown?'；另有未上报的节点':'')+'（包含非短信事件）。节点尚未上传或尚未扫描的短信不在 Relay 与当前检索范围内；队列为 0 也不代表全部手机历史已上传。需要补传时，请在设备详情中同步历史。':
    'Nodes last reported '+number(coverage.pending)+' queued events'+(unknown?'; some node counts are unavailable':'')+' (including non-SMS events). Unuploaded or unscanned phone SMS are outside Relay and this search. A zero queue does not prove that all phone history was uploaded. Request history sync from device details when needed.';
  const load=$('historyLoadAll'),stop=$('historyStop');
  load.textContent=historyBudget.limited?(zh?'已达到加载上限':'Loading budget reached'):!historyHasMore?(zh?'已到 Relay 历史末尾':'Relay history end reached'):
    ['paused','error'].includes(historyBackfill.status)?(zh?'继续加载历史':'Resume history'):(zh?'加载全部 Relay 历史':'Load all Relay history');
  load.disabled=!initialEventsLoaded||!historyHasMore||historyBackfill.running||historyBudget.limited;
  const clear=$('historyClear');clear.hidden=!historyBudget.limited;
  clear.textContent=zh?'释放历史缓存':'Release history cache';
  stop.textContent=historyBackfill.status==='stopping'?(zh?'停止中…':'Stopping…'):(zh?'停止':'Stop');
  stop.hidden=!historyBackfill.running;stop.disabled=historyBackfill.status==='stopping';
  $('loadOlderBtn').disabled=!!historyFetchInFlight;
}

function renderInbox(){
  refreshSimFilter();
  syncSendControls();
  renderDecryptNotice();
  renderHistoryCoverage();
  const threads=buildThreads(filteredEvents()),show=threads.slice(0,visibleCount);
  const list=$('inboxList'),previousTop=list.scrollTop;
  $('emptyInbox').hidden=!!show.length;
  $('loadOlderBtn').hidden=(!historyHasMore||historyBudget.limited)&&threads.length<=visibleCount;
  $('loadNewerBtn').hidden=true;
  notificationUI?.render();
  $('inboxItems').innerHTML=show.map(t=>{
    const e=t.latest,p=e.payload||{},who=p.contactName||messageAddress(e)||tr('unknown');
    const body=e.decryptError?'['+tr('decrypt_failed')+']':p.body||'';
    return '<button type="button" class="message'+(activeConversationKey===t.key?' active':'')+
      '" data-thread="'+escapeHtml(t.key)+'"><span class="avatar">'+escapeHtml(who.slice(0,1).toUpperCase())+
      '</span><span class="message-body"><span class="message-title"><strong>'+escapeHtml(who)+
      '</strong><span class="message-meta-right"><span class="message-sim-tag" title="'+escapeHtml(messageChannelLabel(e))+'">'+
      escapeHtml(messageChannelLabel(e))+'</span><small class="meta">'+fmtTime(e.occurredAt)+'</small></span></span>'+
      '<span class="message-preview">'+escapeHtml(body)+'</span><small class="meta">'+
      escapeHtml(deviceName(e.deviceId))+'</small></span></button>';
  }).join('');
  list.scrollTop=previousTop;
  renderConversation();
  publishAndroidInbox();
}
// Native Android receives only a bounded, already decrypted SMS snapshot. The
// Master Vault Key and Node Keys never enter the native bridge. Native data
// lives in process memory and is wiped by a Vault lock message.
let androidNativePage=0;
const ANDROID_NATIVE_PAGE_SIZE=160;
function allNativeEventsCount(){return collapseMessageEvents(decryptedEvents).filter(e=>e.kind.startsWith('sms.')).length;}
function publishAndroidInbox(){
  if(typeof androidShell==='undefined'||!androidShell||!window.SimHubNativeInbox?.postMessage)return;
  if(!vaultKey){
    window.SimHubNativeInbox.postMessage(JSON.stringify({type:'locked'}));return;
  }
  const allNativeEvents=collapseMessageEvents(decryptedEvents)
    .filter(e=>e.kind.startsWith('sms.'))
    .sort((a,b)=>(b.occurredAt||0)-(a.occurredAt||0));
  const rows=allNativeEvents.slice(androidNativePage*ANDROID_NATIVE_PAGE_SIZE,
      (androidNativePage+1)*ANDROID_NATIVE_PAGE_SIZE).map(e=>{
      const p=e.payload||{};
      return {id:String(e.deviceId||'')+':'+String(e.eventId||''),
        thread:String(threadKey(e)).slice(0,160),
        sender:String(p.contactName||messageAddress(e)||tr('unknown')).slice(0,100),
        body:String(p.body||'').slice(0,4000),
        timestamp:Number(e.occurredAt||0),inbound:eventIsInbound(e),
        device:String(deviceName(e.deviceId)||'').slice(0,100),
        sim:String(messageChannelLabel(e)||'').slice(0,90),
        otp:String(eventIsInbound(e)?p.otp?.value||'':'').slice(0,20),
        failed:!!e.decryptError};
    });
  const payload={type:'snapshot',v:1,messages:rows,
    hasMore:!!historyHasMore || allNativeEvents.length>(androidNativePage+1)*ANDROID_NATIVE_PAGE_SIZE,
    hasNewer:androidNativePage>0,
    unreadable:decryptedEvents.filter(e=>e.decryptError&&e.kind.startsWith('sms.')).length};
  try{
    // Bound Android IPC payload size; large SMS histories load incrementally.
    while(rows.length>0 && JSON.stringify(payload).length>400000){rows.pop();payload.hasMore=true;}
    window.SimHubNativeInbox.postMessage(JSON.stringify(payload));
  }catch(e){console.warn('Native inbox synchronization unavailable',e.name);}
}
if(androidShell){
  window.SimHubNativeShell={
    openView:(view)=>{
      if(view==='send')switchView('send');
      else if(['devices','settings','inbox'].includes(view))switchView(view);
    },
    refresh:()=>{if(vaultKey)fullRefresh().catch(e=>toast(e.message));else publishAndroidInbox();},
    loadOlder:async()=>{
      try{
        const needed=(androidNativePage+1)*ANDROID_NATIVE_PAGE_SIZE;
        if(allNativeEventsCount()<=needed && historyHasMore){
          for(let i=0;i<8 && allNativeEventsCount()<=needed && historyHasMore;i++){
            const prevCount=decryptedEvents.length,prevVisible=visibleCount;
            await loadOlder();
            if(prevCount===decryptedEvents.length && prevVisible===visibleCount)break;
          }
        }
        if(allNativeEventsCount()>needed)androidNativePage++;
        publishAndroidInbox();
      }catch(e){toast(e.message);}
    },
    loadNewer:()=>{androidNativePage=Math.max(0,androidNativePage-1);publishAndroidInbox();},
    snapshot:()=>publishAndroidInbox(),
  };
}
function updateReplyDevices(){
  const el=$('replyDevice'),chosen=el.value;
  el.innerHTML='<option value="">'+escapeHtml(tr('sim_node'))+'</option>'+
    sendingDevices().map(d=>'<option value="'+escapeHtml(d.id)+'">'+escapeHtml(d.name)+'</option>').join('');
  if([...el.options].some(x=>x.value===chosen))el.value=chosen;
  updateReplyChannels();
}
function updateReplyChannels(preferred,revision){
  const d=devices.find(x=>x.id===$('replyDevice').value),channels=nodeChannels(d);
  const el=$('replySubscription'),selected=preferred??el.value,priorRevision=revision??Number(el.selectedOptions[0]?.dataset.revision||0);
  el.innerHTML='<option value="">'+escapeHtml(tr('sim_subscription'))+'</option>'+
    channels.map(ch=>'<option value="'+escapeHtml(String(ch.id))+'" data-revision="'+Number(ch.revision||ch.channelRevision||1)+'">'+escapeHtml(channelTitle(ch))+'</option>').join('');
  if([...el.options].some(x=>x.value===selected&&Number(x.dataset.revision)===priorRevision))el.value=selected;
  const selectedChannel=channels.find(ch=>String(ch.id)===el.value);
  $('replyChannelLabel').textContent=selectedChannel?(d.name+' · '+channelTitle(selectedChannel)):tr('choose_channel');
}
function messageTags(e){
  const inbound=eventIsInbound(e),d=devices.find(x=>x.id===e.deviceId),id=messageChannel(e),
    revision=Number(e.payload?.channelRevision||0),
    historic=!e.payload?.channelId||!revision,
    channel=historic?null:nodeChannels(d).find(ch=>String(ch.id)===id&&
      Number(ch.revision||ch.channelRevision||1)===revision),
    digits=String(e.payload?.simTail||channel?.phoneNumber||'').replace(/\D/g,''),
    sim=historic?(getLocale()==='zh-CN'?'历史 SIM · 归属待确认':'Historical SIM · unverified'):
      (e.payload?.simTag||channel?.alias||channel?.displayName||channel?.carrierName||'SIM')+(digits.length>=4?' · ••••'+digits.slice(-4):' · '+(getLocale()==='zh-CN'?'号码未知':'number unknown')),
    status=inbound?tr('received'):(e.kind==='sms.failed'?tr('failed'):e.kind==='sms.delivered'?'✓✓':tr('sent'));
  return [fmtTime(e.occurredAt),status,deviceName(e.deviceId),sim].map((v,i)=>
    '<span class="message-tag'+(historic&&i===3?' warning':'')+'">'+escapeHtml(v)+'</span>').join('');
}
function renderConversation(){
  if(!activeConversationKey){
    $('conversationTitle').textContent=tr('choose_conversation');
    $('conversationMeta').textContent='';
    $('conversationMessages').innerHTML='<p class="hint">'+escapeHtml(tr('choose_conversation_hint'))+'</p>';
    $('replyComposer').hidden=true;
    return;
  }
  $('replyComposer').hidden=!hasSmsSending();
  if(activeConversationKey==='__new'){
    $('conversationTitle').textContent=tr('new_sms');
    $('conversationMeta').textContent='';
    $('conversationMessages').innerHTML='<p class="hint">'+escapeHtml(tr('new_sms_hint'))+'</p>';
    return;
  }
  const searching=!!$('search').value.trim();
  const messages=buildThreads(searching?filteredEvents():collapseMessageEvents(decryptedEvents)).find(t=>t.key===activeConversationKey)?.messages||[];
  if(!messages.length){
    $('conversationMessages').innerHTML='<p class="hint">'+escapeHtml(tr('load_older'))+'</p>';
    return;
  }
  const last=messages[messages.length-1];
  const pane=$('conversationMessages');
  const previousKey=pane.dataset.threadKey;
  const nearBottom=pane.scrollHeight-pane.scrollTop-pane.clientHeight<100;
  const oldScroll=pane.scrollTop;
  $('conversationTitle').textContent=last.payload?.contactName||messageAddress(last)||tr('unknown');
  $('conversationMeta').textContent=deviceName(last.deviceId)+' · '+messageChannelLabel(last)+
    (searching?(getLocale()==='zh-CN'?' · 搜索匹配':' · Search matches'):'');
  $('conversationMessages').innerHTML=messages.map(e=>{
    const p=e.payload||{},inbound=eventIsInbound(e),
      status=inbound?tr('received'):(e.kind==='sms.failed'?tr('failed'):e.kind==='sms.delivered'?'✓✓':tr('sent')),
      body=e.decryptError?'['+tr('decrypt_failed')+']':p.body||'';
    const otp=p.otp?.value&&inbound?'<div class="otp"><code>'+escapeHtml(p.otp.value)+
      '</code><button class="ghost mini copy-otp" data-otp="'+escapeHtml(p.otp.value)+'" type="button">'+escapeHtml(tr('copy'))+'</button></div>':'';
    return '<div class="bubble'+(inbound?'':' outbound')+'"><p>'+escapeHtml(body)+
      '</p>'+otp+'<div class="message-tags">'+messageTags(e)+'</div></div>';
  }).join('');
  pane.dataset.threadKey=activeConversationKey;
  if(previousKey!==activeConversationKey||nearBottom)pane.scrollTop=pane.scrollHeight;
  else pane.scrollTop=oldScroll;
}
function replyEligible(){
  const device=$('replyDevice').value,channel=$('replySubscription').value,dest=$('replyTo').value.trim();
  if(!deviceCanSendSms(devices.find(d=>d.id===device))||!channel||!/^\+?[0-9 ()-]{3,40}$/.test(dest))return false;
  if(activeConversationKey==='__new')return true;
  const selected=buildThreads(collapseMessageEvents(decryptedEvents)).find(t=>t.key===activeConversationKey);
  const p=selected?.latest?.payload||{},revision=Number(p.channelRevision||0);
  const current=nodeChannels(devices.find(d=>d.id===device)).find(ch=>String(ch.id)===channel);
  if(!current)return false;
  return selected?.messages.some(e=>e.deviceId===device &&
    String(e.payload?.channelId||'')===channel &&
    Number(e.payload?.channelRevision||0)===Number(current.revision||current.channelRevision||1))===true;
}
function refreshReplyEligibility(){$('replySend').disabled=!replyEligible();}
function openConversation(key){
  const selected=buildThreads(collapseMessageEvents(decryptedEvents)).find(x=>x.key===key);
  if(!selected)return;
  activeConversationKey=key;
  notificationCenter.markRead(selected.messages.filter(e=>e.kind==='sms.received').map(e=>'sms:'+e.deviceId+':'+e.eventId)).catch(()=>{});
  const last=selected.latest,number=messageAddress(last);
  const eligible=[...selected.messages].reverse().find(e=>{
    const d=devices.find(x=>x.id===e.deviceId);
    const ch=nodeChannels(d).find(c=>String(c.id)===String(e.payload?.channelId||''));
    return deviceCanSendSms(d) && ch &&
      Number(ch.revision||ch.channelRevision||1)===Number(e.payload?.channelRevision||0);
  });
  const did=eligible?.deviceId||'',channel=eligible?messageChannel(eligible):'';
  updateReplyDevices();$('replyDevice').value=did;updateReplyChannels(channel,Number(eligible?.payload?.channelRevision||0));
  $('replyTo').value=number;
  $('replyBody').value='';updateReplyCount();
  $('replyOptions').open=false;
  const canReply=!!eligible&&replyEligible();
  refreshReplyEligibility();
  if(!canReply && hasSmsSending()){$('replyOptions').open=true;toast('原会话没有可用的发送 SIM；请新建短信并选择有效通道');}
  syncResponsiveConversation();
  renderInbox();
  restoreComposerDraft(true).catch(e=>toast(e.message));
}
function openNewMessage(){
  if(!hasSmsSending())return;
  // Explicit New SMS detaches the composer from any unresolved old intent.
  freshReplyDraftSession='reply:new:'+uuid();
  switchView('inbox');activeConversationKey='__new';
  updateReplyDevices();
  $('replyDevice').value='';
  updateReplyChannels();
  $('replyTo').value='';$('replyBody').value='';refreshReplyEligibility();
  $('replyOptions').open=true;
  syncResponsiveConversation();
  renderInbox();$('replyTo').focus();
  restoreComposerDraft(true).catch(e=>toast(e.message));
}
function countSmsSegments(value){
  const basic="@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà";
  const extended="^{}\\[~]|€",gsm=[...value].every(ch=>basic.includes(ch)||extended.includes(ch));
  const units=gsm?[...value].reduce((n,ch)=>n+(extended.includes(ch)?2:1),0):value.length;
  return units===0?0:Math.ceil(units/(gsm?(units<=160?160:153):(units<=70?70:67)));
}
function updateReplyCount(){
  const v=$('replyBody').value;
  $('replyCount').textContent=tr('chars_parts',{chars:v.length,parts:countSmsSegments(v)});
}
function ensureSendCoordinator(){
  if(!vaultKey)throw Error('Vault locked');
  if(!intentJournal||intentJournal.key!==vaultKey){
    const key=vaultKey,epoch=securityEpoch;
    intentJournal?.close();
    intentJournal=new IntentJournal({scope:(globalVault?.vaultId||'local')+':'+(globalVault?.keyId||'vault'),key,
      isCurrent:()=>vaultKey===key&&securityEpoch===epoch});
    sendCoordinator=new SendCoordinator({journal:intentJournal,api,encrypt:encryptCommand,validate:validateSmsRoute});
  }
  return sendCoordinator;
}
function validateSmsRoute(deviceId,payload){
  const d=devices.find(x=>x.id===deviceId);
  const ch=nodeChannels(d).find(x=>String(x.id)===String(payload.channelId));
  if(!deviceCanSendSms(d)||!ch||Number(ch.revision||ch.channelRevision||1)!==Number(payload.channelRevision))
    throw Error('发送设备或 SIM 版本已改变，请重新选择。 / The saved SIM route is no longer valid.');
}
let composeDraftSession='compose',freshReplyDraftSession='reply:__new';
const conversationDraftSessions=new Map();
function composerDraftId(reply){
  if(!reply)return composeDraftSession;
  const conversation=activeConversationKey||'__new';
  if(conversation==='__new')return freshReplyDraftSession;
  return conversationDraftSessions.get(conversation)||'reply:'+conversation;
}
function beginIndependentDraft(reply){
  // A new SMS is a new local draft, never a retry with a new command ID.
  // Older uncertain intents stay in the encrypted Send center for reconciliation.
  const next=uuid();
  if(reply){
    const conversation=activeConversationKey||'__new';
    if(conversation==='__new')freshReplyDraftSession='reply:new:'+next;
    else conversationDraftSessions.set(conversation,'reply:'+conversation+':new:'+next);
    $('replyBody').value='';updateReplyCount();
  }else{
    composeDraftSession='compose:new:'+next;
    $('sendTo').value='';$('sendBody').value='';updateCharCount();
  }
}
function composerSnapshot(reply){
  const prefix=reply?'reply':'send',channel=$(prefix+'Subscription');
  return {deviceId:$(prefix+'Device').value,channelId:channel.value,
    channelRevision:Number(channel.selectedOptions[0]?.dataset.revision||0),
    to:$(prefix+'To').value.trim(),body:$(prefix+'Body').value};
}
async function saveComposerDraft(reply=true){
  if(!vaultKey)return;
  ensureSendCoordinator();const epoch=securityEpoch,id=composerDraftId(reply);
  const snapshot=composerSnapshot(reply);
  await intentJournal.saveDraft(id,snapshot);
  if(epoch===securityEpoch&&reply&&id===composerDraftId(true)&&$('replyDraftStatus'))
    $('replyDraftStatus').textContent=getLocale()==='zh-CN'?'草稿已在本机加密保存':'Draft encrypted on this device';
}
async function restoreComposerDraft(reply=true){
  if(!vaultKey)return;
  const originalBody=$(reply?'replyBody':'sendBody').value;
  ensureSendCoordinator();const epoch=securityEpoch,id=composerDraftId(reply),draft=await intentJournal.draft(id);
  if(epoch!==securityEpoch||!vaultKey||id!==composerDraftId(reply)||!draft?.body||$(reply?'replyBody':'sendBody').value!==originalBody)return;
  const prefix=reply?'reply':'send';
  $(prefix+'Body').value=draft.body;$(prefix+'To').value=draft.to||'';
  $(prefix+'Device').value=draft.deviceId||'';
  if(reply)updateReplyChannels(draft.channelId,Number(draft.channelRevision));
  else updateSubscriptionSelector(draft.channelId,Number(draft.channelRevision));
  if(reply){updateReplyCount();refreshReplyEligibility();$('replyOptions').open=true;}
  else updateCharCount();
  if($('replyDraftStatus'))$('replyDraftStatus').textContent=getLocale()==='zh-CN'?'已恢复加密草稿；发送前核对 SIM':'Encrypted draft restored; verify the SIM before sending';
}
function sendStateLabel(state){
  const zh=getLocale()==='zh-CN';
  const labels={prepared:['尚未提交','Not submitted'],acceptance_unknown:['接收结果待核对，请勿新建重发','Acceptance unknown; do not create another send'],
    expired_unconfirmed:['已过期，执行结果待核对','Expired; verify the node outcome'],queued:['等待节点领取','Waiting for node'],
    dispatched:['节点已领取','Received by node'],submitted:['已提交运营商','Submitted to carrier'],sent:['已发送','Sent'],delivered:['已送达','Delivered'],
    failed:['发送失败','Failed'],rejected:['已拒绝','Rejected'],expired:['命令已过期','Expired'],outcome_unknown:['执行结果未知，请核对节点','Outcome unknown; check the node']};
  return labels[state]?.[zh?0:1]||state;
}
async function renderSendCenter(){
  const box=$('sendIntentList');if(!box||!vaultKey)return;
  ensureSendCoordinator();const epoch=securityEpoch,items=await intentJournal.list(),zh=getLocale()==='zh-CN';
  if(epoch!==securityEpoch||!vaultKey)return;
  box.innerHTML=items.length?items.map(item=>{
    const recent=recentCommands.find(c=>String(c.id||c.commandId)===item.id&&c.deviceId===item.deviceId);
    const state=recent?.state||item.state;
    const retry=['prepared','submitting','uncertain'].includes(item.phase)&&item.outer.expiresAt>Date.now()/1000;
    const terminal=item.phase==='observed'&&['sent','delivered','succeeded','failed','rejected','expired'].includes(item.state);
    const unresolvedExpired=item.state==='expired_unconfirmed';
    const archive=terminal||unresolvedExpired;
    const archiveLabel=unresolvedExpired?(zh?'关闭待核对记录':'Close unresolved record'):(zh?'归档本机记录':'Archive local record');
    return '<article class="send-intent"><div><strong>'+escapeHtml(item.payload.to)+'</strong><p class="hint">'+escapeHtml(deviceName(item.deviceId))+' · '+escapeHtml(item.payload.channelId)+' · v'+Number(item.payload.channelRevision)+' · '+fmtTime(item.createdAt)+'</p><p role="status">'+escapeHtml(sendStateLabel(state))+'</p><small class="hint">'+escapeHtml(item.id)+'</small></div><div class="row wrap"><button class="ghost mini" data-intent-action="check" data-id="'+escapeHtml(item.id)+'">'+(zh?'核对状态':'Check status')+'</button>'+(retry?'<button class="ghost mini" data-intent-action="retry" data-id="'+escapeHtml(item.id)+'">'+(zh?'继续原请求':'Resume same request')+'</button>':'')+(archive?'<button class="ghost mini'+(unresolvedExpired?' danger':'')+'" data-intent-action="archive"'+(unresolvedExpired?' data-confirm="1"':'')+' data-id="'+escapeHtml(item.id)+'">'+escapeHtml(archiveLabel)+'</button>':'')+'</div></article>';
  }).join(''):'<p class="hint">'+(zh?'暂无本机发送记录。草稿和发送意图均加密保存在此浏览器。':'No local sends. Drafts and send intents are encrypted in this browser.')+'</p>';
  await loadOperationJournal(epoch);
}
async function loadOperationJournal(epoch=securityEpoch){
  const box=$('operationJournalList');if(!box||!vaultKey)return;
  const requestSeq=++operationJournalRequestSeq;
  try{
    const data=await api('/api/v1/operations?limit=50');
    if(requestSeq!==operationJournalRequestSeq||epoch!==securityEpoch||!vaultKey)return;
    serverOperations=Array.isArray(data.operations)?data.operations:[];
    renderOperationJournal();
  }catch(error){
    if(requestSeq!==operationJournalRequestSeq||epoch!==securityEpoch||!vaultKey)return;
    serverOperations=[];
    const zh=getLocale()==='zh-CN';
    box.innerHTML='<div class="operation-empty"><strong>'+escapeHtml(zh?'操作日志暂不可用':'Operation journal unavailable')+'</strong><p>'+escapeHtml(zh?'当前 Relay 可能为旧版本或暂时离线；本机记录仍可正常使用。':'This Relay may be older or offline; local records remain available.')+'</p></div>';
  }
}
function renderOperationJournal(){
  const box=$('operationJournalList');if(!box)return;
  // A refreshed list may no longer contain the previously selected value;
  // reset visibly instead of filtering on an option the select cannot show.
  if(operationJournalFilter.type!=='all'&&!serverOperations.some(op=>op.type===operationJournalFilter.type))operationJournalFilter.type='all';
  if(operationJournalFilter.state!=='all'&&!serverOperations.some(op=>op.state===operationJournalFilter.state))operationJournalFilter.state='all';
  box.innerHTML=renderOperationsPanel(serverOperations,{locale:getLocale(),escapeHtml,fmtTime,
    type:operationJournalFilter.type,state:operationJournalFilter.state,query:operationJournalFilter.query});
  const search=$('operationSearch');
  if(search){
    let composing=false;
    const applySearch=()=>{const value=search.value;operationJournalFilter.query=value;const pos=search.selectionStart;renderOperationJournal();const fresh=$('operationSearch');if(fresh){fresh.focus();fresh.setSelectionRange(pos,pos);}};
    search.oncompositionstart=()=>{composing=true;};
    search.oncompositionend=()=>{composing=false;applySearch();};
    search.oninput=()=>{if(!composing)applySearch();};
  }
  const typeSelect=$('operationTypeFilter');
  if(typeSelect)typeSelect.onchange=e=>{operationJournalFilter.type=e.target.value;renderOperationJournal();};
  const stateSelect=$('operationStateFilter');
  if(stateSelect)stateSelect.onchange=e=>{operationJournalFilter.state=e.target.value;renderOperationJournal();};
}
async function handleSendIntent(button){
  const coordinator=ensureSendCoordinator(),id=button.dataset.id;
  if(button.dataset.confirm==='1'&&!confirm(getLocale()==='zh-CN'?'该记录已过期且服务器结果未确认。关闭只会移除本机副本，不会删除节点或短信证据。确认关闭？':'This local record expired with an unconfirmed server outcome. Closing removes only the local copy, not node evidence. Close it?'))return;
  button.disabled=true;
  try{
    if(button.dataset.intentAction==='archive')await intentJournal.archive(id);
    else if(button.dataset.intentAction==='retry'){
      if(!confirm(getLocale()==='zh-CN'?'先核对服务器，再按原设备、SIM、正文和请求编号继续。结果不明时不会新建短信。继续？':'Check the saved command and resume only the same request, SIM and message?'))return;
      await ensureStepUp();await coordinator.retry(id);
    }else{
      const result=await coordinator.reconcile(id);
      toast(result.command?sendStateLabel(result.item.state):(getLocale()==='zh-CN'?'服务器暂未找到此请求；请保留原记录':'Command not found; retain the original record'));
    }
    await renderSendCenter();
  }finally{button.disabled=false;}
}
async function sendConversationReply(){
  const btn=$('replySend');
  if(btn.disabled)return;
  const dest=$('replyTo').value.trim(),device=$('replyDevice').value,channel=$('replySubscription').value;
  if(!replyEligible())throw new Error('历史短信来源或当前 SIM 版本无法验证；请新建短信并显式选择通道');
  const sendDevice=$('sendDevice'),sendSub=$('sendSubscription');
  sendDevice.value=device;updateSubscriptionSelector(channel,Number($('replySubscription').selectedOptions[0]?.dataset.revision||0));
  if(sendSub.value!==channel)throw new Error('该 SIM 通道已失效，重新选择后再发送');
  const originalBody=$('replyBody').value;
  $('sendTo').value=dest;$('sendBody').value=originalBody;
  btn.disabled=true;
  try{
    await sendSms(composerDraftId(true));
    // The existing encrypted command path performs confirmation and step-up.
    // Preserve the draft if user cancels or network fails.
    if(!$('sendBody').value&&$('replyBody').value===originalBody){
      $('replyBody').value='';updateReplyCount();
    }
  }finally{refreshReplyEligibility();}
}
async function queueCommand(deviceId,type,payload,ttl,draftId='compose'){const epoch=securityEpoch;if(type==='sms.send'||type==='sms.restore_history'||type==='node.rotate_key'||type==='device.network_policy'||type==='ota.install'||type==='ota.cancel')await ensureStepUp();if(epoch!==securityEpoch||!vaultKey)throw Error('Vault locked');const target=devices.find(d=>d.id===deviceId),power=target?.state||{};
  const energy=power.effectiveEnergyMode||power.energyMode||'balanced';
  // A compact background policy must not make remote commands expire before
  // the next eligible fetch. Preserve a finite expiry and the encrypted AAD.
  const minimumTtl=(!power.foregroundRelay||energy==='eco')?1200:(energy==='balanced'?300:180);
  ttl=Math.max(ttl||120,minimumTtl);
  if(type==='sms.send')return ensureSendCoordinator().submit({draftId,deviceId,payload,ttl});
  const createdAt=Math.floor(Date.now()/1000),commandId=uuid(),idempotencyKey=commandId,expiresAt=createdAt+ttl,inner=Object.assign({v:2,action:type,commandId:commandId,issuedAt:createdAt,expiresAt:expiresAt},payload),outer={commandId:commandId,idempotencyKey:idempotencyKey,type:type,createdAt:createdAt,expiresAt:expiresAt};outer.ciphertext=await encryptCommand(deviceId,outer,inner);if(epoch!==securityEpoch||!vaultKey)throw Error('Vault locked');return api('/api/v1/devices/'+encodeURIComponent(deviceId)+'/commands',{method:'POST',body:outer});}
async function sendSms(draftId=composerDraftId(false)){const deviceId=$('sendDevice').value,select=$('sendSubscription'),channelId=select.value,opt=select.selectedOptions[0],to=$('sendTo').value.trim(),body=$('sendBody').value;if(!deviceCanSendSms(devices.find(d=>d.id===deviceId)))throw new Error('该设备当前是只读短信模式，不能发送');if(!deviceId||!channelId)throw new Error('Choose an online SIM Node and SMS channel.');if(!/^\+?[0-9 ()-]{3,40}$/.test(to))throw new Error('Recipient number format is invalid.');if(!body.trim())throw new Error('Message is empty.');const selected=devices.find(x=>x.id===deviceId);if(selected&&selected.state&&selected.state.smsOperational===false)throw new Error('The selected node reports SMS unavailable. Fix the SMS role, permissions or SIM first.');if(selected?.state?.effectiveEnergyMode==='eco'||selected?.state?.energyMode==='eco'||selected?.state?.foregroundRelay===false){
  if(!confirm((getLocale()==='zh-CN'?'该设备使用省电/非前台模式，发送可能延迟约 15 分钟。请确认接收方及发送时效要求。':'This device may check remote commands only every 15 minutes. Confirm the recipient and acceptable delay.')))return;
}
if(!confirm(tr('confirm_send',{device:deviceName(deviceId),to:to})))return;const localId=opt?opt.dataset.localId:'',revision=opt?Number(opt.dataset.revision||1):1,payload={channelId:channelId,channelRevision:revision,to:to,body:body};if(/^\d+$/.test(localId))payload.subscriptionId=Number(localId);try{const result=await queueCommand(deviceId,'sms.send',payload,180,draftId);if($('sendBody').value===body)$('sendBody').value='';updateCharCount();toast(sendStateLabel(result.state||'queued'));}finally{await renderSendCenter();}}
async function createEnrollment(){
  if(!vaultRaw)throw new Error('Vault must be unlocked.');
  const epoch=securityEpoch;
  await ensureStepUp();
  if(epoch!==securityEpoch||!vaultKey)throw Error('Vault locked while creating enrollment');
  const type=$('enrollType').value==='modem'?'modem':'android',name=$('enrollName').value.trim()||(type==='modem'?'DJI / Modem SIM Node':'Android SIM Node');
  const nodeRaw=crypto.getRandomValues(new Uint8Array(32)),bootstrapRaw=crypto.getRandomValues(new Uint8Array(32)),kid=await keyIdForRaw(nodeRaw);
  let value='';
  try{
    const wrapped=await wrapNodeKey(nodeRaw,kid),bootstrapEnvelope=await encryptBootstrapNodeKey(nodeRaw,bootstrapRaw,kid),bootstrap=b64u(bootstrapRaw),bootstrapHash=b64u(new Uint8Array(await crypto.subtle.digest('SHA-256',bootstrapRaw)));
    const capabilities=type==='modem'?['sms.receive','sms.send','sms.history','signal.basic','signal.radio']:['sms.receive','sms.send','sms.history','signal.basic','dual-sim'];
    const r=await api('/api/v1/enrollments',{method:'POST',body:{ttlSeconds:600,nodeType:type,capabilities:capabilities,keyId:kid,wrappedKey:wrapped,bootstrapEnvelope:bootstrapEnvelope,bootstrapHash:bootstrapHash}});
    if(epoch!==securityEpoch||!vaultKey)throw Error('Vault locked while creating enrollment');
    const server=r.server||location.origin;
    if(type==='modem'){
      value=JSON.stringify({version:4,server:server,token:r.token,bootstrap:bootstrap,name:name,nodeType:'modem'},null,2);
      $('openEnroll').hidden=true;
    }else{
      value='simhub://enroll?v=4&server='+encodeURIComponent(server)+'&token='+encodeURIComponent(r.token)+'&bootstrap='+encodeURIComponent(bootstrap)+'&name='+encodeURIComponent(name);
      // Never hand bootstrap credentials to another app through a custom-Scheme
      // intent chooser: copy and paste the one-time package INSIDE the Agent.
      $('openEnroll').removeAttribute('href');$('openEnroll').hidden=true;
    }
    $('enrollLink').value=value;$('enrollResult').hidden=false;
    const qr=$('enrollQr');qr.replaceChildren();
    if(type==='android'&&typeof QRCode!=='undefined')new QRCode(qr,{text:value,width:248,height:248,correctLevel:QRCode.CorrectLevel.L});
    toast(tr(type==='modem'?'enroll_modem_done':'enroll_android_done'));
  }finally{
    nodeRaw.fill(0);bootstrapRaw.fill(0);
  }
}
async function sha256Hex(text){
  const bytes=new Uint8Array(await crypto.subtle.digest('SHA-256',enc.encode(text)));
  return Array.from(bytes,b=>b.toString(16).padStart(2,'0')).join('');
}


/** Encrypted controller grant: plaintext Master Vault never touches the Relay. */
async function refreshControllerRequests(){
  if(!authenticated||!vaultKey)return;
  const epoch=securityEpoch;
  const [pending,authorized]=await Promise.all([
    api('/api/v1/controllers/pending'),api('/api/v1/controllers')
  ]);
  if(epoch!==securityEpoch||!vaultKey)return;
  const box=$('controllerPending'),list=pending.pending||[];
  box.replaceChildren();
  if(!list.length){const p=document.createElement('p');p.className='hint';p.textContent='暂无待授权请求';box.append(p);}
  for(const req of list){
    const line=document.createElement('div');line.className='card subtle';
    line.style.margin='8px 0';
    const title=document.createElement('strong');title.textContent=req.label+' · '+req.fingerprint;
    const code=document.createElement('input');code.placeholder='手机上的 6 位配对码';
    code.inputMode='numeric';code.maxLength=6;code.pattern='[0-9]{6}';
    const btn=document.createElement('button');btn.className='primary';btn.textContent='核对并授权';
    btn.onclick=async()=>{
      if(!/^\d{6}$/.test(code.value)){toast('请输入手机上的 6 位配对码');return;}
      btn.disabled=true;
      try{await approveAndroidController(req,code.value);await refreshControllerRequests();}
      catch(e){toast(e.message);}finally{btn.disabled=false;}
    };
    line.append(title,code,btn);box.append(line);
  }
  const regs=$('controllerAuthorized');regs.replaceChildren();
  for(const item of authorized.controllers||[]){
    const row=document.createElement('div');row.className='row between';
    const name=document.createElement('span');name.textContent=item.label+(item.revokedAt?' · 已撤销':' · 已授权');
    row.append(name);
    if(!item.revokedAt){
      const btn=document.createElement('button');btn.className='danger mini';btn.textContent='撤销';
      btn.onclick=async()=>{
        if(!confirm('撤销此管理终端的服务端访问权限？'))return;
        btn.disabled=true;
        try{await ensureStepUp();await api('/api/v1/controllers/revoke',{method:'POST',body:{controllerId:item.id}});await refreshControllerRequests();}
        catch(e){toast(e.message);}finally{btn.disabled=false;}
      };
      row.append(btn);
    }
    regs.append(row);
  }
}
async function approveAndroidController(req,pairingCode){
  if(!vaultRaw||vaultRaw.length!==32)throw Error('必须先在本浏览器解锁原 Vault');
  const epoch=securityEpoch;
  await ensureStepUp();
  if(epoch!==securityEpoch||!vaultRaw||vaultRaw.length!==32)throw Error('授权期间 Vault 已被锁定');
  const other=await crypto.subtle.importKey('spki',unb64u(req.exchangePublic),
    {name:'ECDH',namedCurve:'P-256'},false,[]);
  const local=await crypto.subtle.generateKey({name:'ECDH',namedCurve:'P-256'},
    true,['deriveBits']);
  const shared=new Uint8Array(await crypto.subtle.deriveBits({name:'ECDH',public:other},local.privateKey,256));
  const requestId=req.requestId,origin=location.origin;
  const salt=crypto.getRandomValues(new Uint8Array(16)),iv=crypto.getRandomValues(new Uint8Array(12));
  const hkdf=await crypto.subtle.importKey('raw',shared,'HKDF',false,['deriveKey']);
  shared.fill(0);
  const key=await crypto.subtle.deriveKey({name:'HKDF',hash:'SHA-256',salt,
    info:enc.encode('simhub-controller-grant-v1|'+requestId+'|'+origin)},
    hkdf,{name:'AES-GCM',length:256},false,['encrypt']);
  if(epoch!==securityEpoch||!vaultKey)throw Error('授权期间 Vault 已被锁定');
  const vaultCopy=new Uint8Array(vaultRaw);
  let ct;
  try{ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,
    additionalData:enc.encode('simhub-controller-vault-v1|'+requestId+'|'+origin)},
    key,vaultCopy));}finally{vaultCopy.fill(0);}
  const epk=new Uint8Array(await crypto.subtle.exportKey('spki',local.publicKey));
  if(epoch!==securityEpoch||!vaultKey)throw Error('授权期间 Vault 已被锁定');
  const vaultKeyId=await globalKeyId(vaultRaw);
  if(epoch!==securityEpoch||!vaultKey)throw Error('授权期间 Vault 已被锁定');
  await api('/api/v1/controllers/approve',{method:'POST',body:{
    requestId,pairingCode,vaultId:globalVault?.vaultId,vaultKeyId,
    vaultEnvelope:{v:1,epk:b64u(epk),salt:b64u(salt),iv:b64u(iv),ct:b64u(ct)}
  }});
  toast('管理终端已授权，可在手机继续连接');
}

/** Credential-free QR for pairing a management console (not a SIM node). */
function managementControllerLink(origin){
  const url=new URL(origin);
  if(url.protocol!=='https:'||url.username||url.password||url.search||url.hash||url.pathname!=='/')
    throw new Error('管理端需要有效的 HTTPS 根域名才能生成二维码');
  return 'simhub://controller?url='+encodeURIComponent(url.origin);
}
function openControllerConnect(){
  const qr=$('controllerQr'),hint=$('controllerConnectHint');
  const dialog=$('controllerConnectDialog');
  $('controllerConnectLink').value='';qr.replaceChildren();
  // Same-phone approval: the browser performs normal HTTPS WebAuthn/passkey
  // authentication and Vault decryption; only the user's explicit tap returns
  // to the Android app. Never include a code, key or token in the deep link.
  if(samePhoneControllerApproval && !dialog.querySelector('.controller-return-to-app')){
    const back=document.createElement('a');
    back.className='ghost controller-return-to-app';
    back.href='simhub://controller?resume=1';
    back.textContent='返回 SIM Hub 管理中心';
    back.style.display='inline-block';
    back.style.padding='12px 0';
    hint.parentElement?.insertBefore(back,hint.nextSibling);
  }
  $('controllerCopyLink').disabled=false;$('controllerCopyAddress').disabled=false;
  try{
    const link=managementControllerLink(location.origin);
    $('controllerConnectLink').value=link;
    if(typeof QRCode!=='undefined'){
      new QRCode(qr,{text:link,width:232,height:232,correctLevel:QRCode.CorrectLevel.M});
      hint.textContent='扫码只会保存本服务器地址，手机仍需账号、OTP 及 Vault 授权。';
    }else{
      hint.textContent='二维码组件不可用，请复制配置链接。';
    }
  }catch(e){
    hint.textContent=e.message;
    $('controllerCopyLink').disabled=true;
    $('controllerCopyAddress').disabled=true;
  }
  dialog.showModal();
}
function closeControllerConnect(){
  $('controllerConnectDialog').close();
  $('controllerQr').replaceChildren();
}
function setSettingsCategory(category,open=true) {
  const titles={security:tr('ux_account_security'),notifications:tr('notifications'),system:tr('ux_system_updates')};
  const root=document.querySelector('.settings-shell');
  if(!root||!titles[category])return;
  root.dataset.category=category;
  root.classList.toggle('has-selection',open);
  $('settingsCategoryTitle').textContent=titles[category];
  root.querySelectorAll('[data-settings-link]').forEach(button=>{
    const selected=button.dataset.settingsLink===category;
    button.classList.toggle('active',selected);
    button.setAttribute('aria-current',selected?'page':'false');
  });
  root.querySelectorAll('[data-settings-group]').forEach(panel=>{panel.hidden=panel.dataset.settingsGroup!==category;});
}
function updateEnrollUI() {
  const body=$('enrollCard');
  body.dataset.enrollStep=String(enrollStep);
  body.dataset.enrollMode=enrollMode;
  document.querySelectorAll('[data-progress]').forEach(el=>{
    const step=Number(el.dataset.progress);
    el.classList.toggle('current',step===enrollStep);
    el.classList.toggle('done',step<enrollStep);
  });
  document.querySelectorAll('[data-enroll-mode-choice]').forEach(el=>{
    const selected=el.dataset.enrollModeChoice===enrollMode;
    el.classList.toggle('selected',selected);el.setAttribute('aria-pressed',String(selected));
    el.disabled=el.dataset.enrollModeChoice==='code'&&$('enrollType').value!=='android';
  });
  $('enrollBack').hidden=enrollStep===1;
  $('enrollNext').textContent=enrollStep===1?tr('ux_next'):enrollStep===2?tr('ux_continue'):tr('ux_finish');
  $('enrollNext').hidden=enrollStep===2&&enrollMode==='code';
}
function setEnrollMode(mode) {
  if(mode==='code'&&$('enrollType').value!=='android'){toast(tr('ux_invalid_method'));return;}
  enrollMode=mode;updateEnrollUI();
}
function showEnrollStep(step) {
  enrollStep=Math.max(1,Math.min(3,step));
  updateEnrollUI();
}
function closeEnrollDialog() {
  if($('enrollDialog').open)$('enrollDialog').close();
  $('enrollLink').value='';$('enrollQr').replaceChildren();$('enrollResult').hidden=true;
  $('pairCodeInput').value='';$('pairCodeStatus').textContent='';
  $('enrollName').value='';$('openEnroll').removeAttribute('href');$('openEnroll').hidden=true;
}
async function openEnrollDialog() {
  if(!vaultKey){toast(tr('vault_locked'));return;}
  enrollStartingDevices=new Set(devices.map(d=>d.id));
  $('enrollType').value='android';
  setEnrollMode('package');
  showEnrollStep(1);
  $('enrollDialog').showModal();
  refreshVersionInfo().catch(error=>{$('nodeAddressHint').textContent=error.message;});
}
async function advanceEnroll() {
  if(enrollStep===1){
    if(enrollMode==='code'&&$('enrollType').value!=='android')throw Error(tr('ux_invalid_method'));
    showEnrollStep(2);return;
  }
  if(enrollStep===2){
    if(enrollMode==='package'&&$('enrollResult').hidden)throw Error(tr('ux_missing_package'));
    showEnrollStep(3);return;
  }
  closeEnrollDialog();await fullRefresh();
}
async function refreshEnrolledDeviceStatus() {
  await fullRefresh();
  const connected=devices.filter(d=>!enrollStartingDevices.has(d.id));
  if(connected.length){
    $('enrollFinishTitle').textContent=tr('ux_new_device');
    $('enrollFinishText').textContent=tr('ux_new_device_note',{names:connected.map(d=>d.name).join(', ')});
  }else{
    $('enrollFinishTitle').textContent=tr('ux_pending_title');
    $('enrollFinishText').textContent=tr(enrollMode==='code'?'ux_pending_code':'ux_pending_package');
  }
}

async function approveDevicePairCode(){
  if(!vaultRaw||!vaultKey)throw Error(tr('ux_pair_unlock'));
  const code=$('pairCodeInput').value.trim();
  if(!/^\d{8}$/.test(code))throw Error(tr('ux_pair_length'));
  const epoch=securityEpoch;
  const item=await api('/api/v1/pairings/lookup?code='+encodeURIComponent(code));
  if(epoch!==securityEpoch||!vaultKey)throw Error('Vault 已锁定');
  const fingerprint=(await sha256Hex(item.publicKey)).slice(0,12).toUpperCase();
  $('pairCodeStatus').textContent=tr('ux_pair_candidate',{name:item.name,model:item.model,fingerprint:fingerprint});
  if(!confirm(tr('ux_pair_confirm',{fingerprint:fingerprint,name:item.name})))return;
  await ensureStepUp();
  if(epoch!==securityEpoch||!vaultKey)throw Error('Vault 已锁定');
  const nodeRaw=crypto.getRandomValues(new Uint8Array(32));
  const tokenBytes=crypto.getRandomValues(new Uint8Array(48));
  const deviceToken=b64u(tokenBytes);
  let shared;
  try{
    const keyId=await keyIdForRaw(nodeRaw);
    const wrappedKey=await wrapNodeKey(nodeRaw,keyId);
    const peer=await crypto.subtle.importKey('spki',unb64u(item.publicKey),{name:'ECDH',namedCurve:'P-256'},false,[]);
    const ephemeral=await crypto.subtle.generateKey({name:'ECDH',namedCurve:'P-256'},true,['deriveBits']);
    shared=new Uint8Array(await crypto.subtle.deriveBits({name:'ECDH',public:peer},ephemeral.privateKey,256));
    const base=await crypto.subtle.importKey('raw',shared,'HKDF',false,['deriveKey']);
    const key=await crypto.subtle.deriveKey({name:'HKDF',hash:'SHA-256',salt:enc.encode('simhub-pair-v1|'+item.requestId),info:enc.encode('node-key')},base,{name:'AES-GCM',length:256},false,['encrypt']);
    const iv=crypto.getRandomValues(new Uint8Array(12));
    const plaintext=enc.encode(JSON.stringify({nodeKey:b64u(nodeRaw),deviceToken}));
    const ct=new Uint8Array(await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:enc.encode('simhub-pair-v1|'+item.requestId+'|'+keyId)},key,plaintext));
    const spki=b64u(new Uint8Array(await crypto.subtle.exportKey('spki',ephemeral.publicKey)));
    await api('/api/v1/pairings/'+encodeURIComponent(item.requestId)+'/approve',{method:'POST',body:{
      code,keyId,wrappedKey,
      envelope:{v:1,alg:'A256GCM',iv:b64u(iv),ct:b64u(ct),publicKey:spki},
      deviceTokenHash:await sha256Hex(deviceToken),
      completeProofHash:await sha256Hex('simhub-pair-complete-v1|'+item.requestId+'|'+deviceToken)
    }});
    $('pairCodeStatus').textContent=tr('ux_pair_approved',{name:item.name});
    $('pairCodeInput').value='';
    showEnrollStep(3);
    await refreshEnrolledDeviceStatus();
  }finally{
    nodeRaw.fill(0);tokenBytes.fill(0);if(shared)shared.fill(0);
  }
}
async function rotateDeviceKey(deviceId){await ensureStepUp();const d=devices.find(x=>x.id===deviceId);if(!d||d.keyId)throw new Error('Device already uses an independent node key.');if(d.pendingKeyId)throw new Error('A node-key rotation is already pending.');const raw=crypto.getRandomValues(new Uint8Array(32)),kid=await keyIdForRaw(raw),wrapped=await wrapNodeKey(raw,kid);await api('/api/v1/devices/'+encodeURIComponent(deviceId),{method:'PATCH',body:{pendingKeyId:kid,pendingWrappedKey:wrapped}});try{await queueCommand(deviceId,'node.rotate_key',{keyId:kid,nodeKey:b64u(raw)},300);}finally{raw.fill(0);}toast('Node-key rotation queued. It will activate after the device confirms the new key.');}
async function copy(text,msg){await navigator.clipboard.writeText(text);toast(msg||tr('copied'));}
function updateCharCount(){const value=$('sendBody').value;$('smsCount').textContent=tr('chars_parts',{chars:value.length,parts:countSmsSegments(value)});}
function maybeNotify(e){
  if(e.kind!=='sms.received'||!vaultKey)return;
  const id='sms:'+e.deviceId+':'+e.eventId;
  notificationCenter.record({id,kind:e.payload?.otp?.value?'otp':'sms',
    deviceId:e.deviceId,sourceEventId:e.eventId,createdAt:Date.now()}).then(()=>{
    if(document.visibilityState==='visible'&&$('view-inbox')?.classList.contains('active')&&activeConversationKey===threadKey(e))
      notificationCenter.markRead([id]).catch(()=>{});
  }).catch(()=>{});
}
async function refreshDiagnostics(){
  if(!diagnosticsDeviceId||!vaultKey)return;
  const epoch=securityEpoch;
  const pane=$('diagnosticsOutput');pane.textContent='正在获取最近诊断结果…';
  try{
    const path='/api/v1/events?order=occurred&kind=device.diagnostics&limit=20&device='+encodeURIComponent(diagnosticsDeviceId);
    const result=await api(path),records=[];
    if(epoch!==securityEpoch||!vaultKey)return;
    for(const e of result.events||[]){
      if(epoch!==securityEpoch||!vaultKey)return;
      try{
        const payload=await decryptEvent(e);
        if(epoch!==securityEpoch||!vaultKey)return;
        // Never render the encrypted SIM inventory or any secret envelopes in support UI.
        const sanitized={...payload};
        delete sanitized.encryptedSimNumbers;
        records.push({time:new Date(e.occurredAt*1000).toLocaleString(),requestId:payload.requestId||null,diagnostics:sanitized});
      }catch(err){records.push({time:e.occurredAt,error:'无法解密诊断结果'});}
    }
    if(epoch===securityEpoch&&vaultKey)pane.textContent=records.length?JSON.stringify(records,null,2):'暂无诊断记录。点击设备上的“健康检查”后，再刷新结果。';
  }catch(e){if(epoch===securityEpoch&&vaultKey)pane.textContent='诊断读取失败：'+e.message;}
}
async function openDiagnostics(id){
  diagnosticsDeviceId=id;
  $('diagnosticsTitle').textContent='设备健康检查 · '+deviceName(id);
  $('diagnosticsDialog').showModal();
  await refreshDiagnostics();
}

async function configureNetworkFallback(id){
  const d=devices.find(x=>x.id===id),list=nodeChannels(d);
  if(!d||!versionAtLeast(d.appVersion,'0.5.0'))throw Error('Android Agent 需升级到 v0.5.0');
  const options=list.map((ch,i)=>(i+1)+'. '+channelTitle(ch)).join('\n');
  const chosen=prompt('Wi-Fi 断开后，Android 只能自动使用系统预设的默认数据 SIM。\\n先在手机系统设置中启用移动数据并设定默认 SIM。\\n输入序号选择需要监控的 SIM；输入 0 关闭。\\n'+options,'0');
  if(chosen===null)return;
  if(!/^\d+$/.test(chosen.trim()))throw Error('无效选项');
  const choice=Number(chosen.trim());
  if(choice<0||choice>list.length)throw Error('无效选项');
  const channel=list[choice-1],enabled=choice>0;
  await queueCommand(id,'device.network_policy',{enabled,channelId:enabled?String(channel.id):'',channelRevision:enabled?Number(channel.revision||channel.channelRevision||1):0},900);
  toast(enabled?'备用数据策略已提交；请确认 Android 系统默认数据 SIM 一致':'关闭备用数据监控已提交');
}
async function loadEncryptedLocation(id){
  if(!vaultKey)throw Error('Vault locked');
  const epoch=securityEpoch;
  try{
    const result=await api('/api/v1/devices/'+encodeURIComponent(id)+'/location');
    if(epoch!==securityEpoch||!vaultKey)return;
    const encrypted=result?.location;
    if(!encrypted){
      locationCache.set(id,{kind:'none'});locationMaps.delete(id);
    }else{
      if(encrypted.deviceId!==id||encrypted.kind!=='device.location')
        throw Error('Location identity mismatch');
      const payload=await decryptEvent(encrypted);
      if(epoch!==securityEpoch||!vaultKey)return;
      const point=validateNodeLocation(payload,encrypted);
      if(!point)throw Error('Invalid encrypted coordinate or accuracy');
      locationCache.set(id,{kind:'loaded',location:point});
      // New sample must require a new explicit external-map disclosure.
      locationMaps.delete(id);
    }
  }catch(error){
    if(epoch!==securityEpoch||!vaultKey)return;
    locationCache.set(id,{kind:'error'});
    locationMaps.delete(id);
    throw error;
  }finally{
    if(epoch===securityEpoch&&vaultKey&&$('deviceDetailDialog')?.open
       &&$('deviceDetailDialog').dataset.deviceId===id)renderDeviceDetail(id);
  }
}
async function handleDeviceAction(btn){
  const id=btn.dataset.id,action=btn.dataset.action;
  const d=devices.find(x=>x.id===id);
  if(!d)return;
  const zh=getLocale()==='zh-CN';
  if(action==='location-load'){
    await loadEncryptedLocation(id);
    return;
  }
  if(action==='location-map'){
    if(!locationCache.get(id)?.location)throw Error(zh?'先读取并解密位置':'Load and decrypt the location first');
    locationMaps.add(id);
    renderDeviceDetail(id);
    return;
  }
  if(action==='location-purge'){
    if(!confirm(zh?'删除该设备在 Relay 保存的加密位置。不会关闭手机上的本机共享授权。':'Delete this device\'s stored encrypted position from Relay? This does not disable local permission.'))return;
    await ensureStepUp();
    await api('/api/v1/devices/'+encodeURIComponent(id)+'/location',{method:'DELETE'});
    locationCache.set(id,{kind:'none'});locationMaps.delete(id);
    renderDeviceDetail(id);
    toast(zh?'服务器位置密文已删除':'Encrypted location deleted');
    return;
  }
  if(action==='location-remote'){
    const state=d.state||{};
    if(state.locationSharingEnabled!==true||state.locationRemoteAllowed!==true)
      throw Error(zh?'该设备未在本机允许远程定位':'Remote location is not authorized on the device');
    await queueCommand(id,'device.location_once',{},1200);
    toast(zh?'已排队：手机需处于前台且具有本机授权；稍后点击“读取加密位置”核实回执':'Queued: the phone must be in foreground with permission. Load encrypted position after the ACK.');
    await loadCommandActivity();
    return;
  }
  if(action==='ota-cancel'){
    if(!confirm(zh?'仅能取消尚未提交系统安装器的更新。继续？':'Cancel this update if installation has not been committed?'))return;
    await queueCommand(id,'ota.cancel',{},900);
    toast(zh?'已请求取消；以设备返回的状态为准':'Cancellation requested; wait for device confirmation');
    return;
  }
  if(action==='ota-install'){
    const state=d.state||{};
    if(d.nodeType!=='android'||!versionAtLeast(d.appVersion,'0.13.3')||
       state.remoteOtaSupported!==true||
       (Number(state.sdk||0)<36&&state.remoteOtaDeveloperOverride!==true)||
       state.remoteOtaAuthorized!==true||state.remoteOtaInstallPermission!==true)
      throw new Error(zh?'该设备未满足远程更新授权条件':'Remote update is not authorized on this device');
    if(!confirm(zh
      ?'只会安装 SIM Hub 官方 GitHub Release 的更高签名版本。Android 仍可能要求设备端确认；升级后将尝试恢复中继。立即向 '+d.name+' 下发更新？'
      :'Only a newer signed SIM Hub GitHub Release will be installed. Android may require device confirmation. Update '+d.name+'?'))return;
    await queueCommand(id,'ota.install',{targetVersion:'latest'},3600);
    toast(zh?'远程更新已排队；并不代表安装完成':'Remote update queued, not yet installed');
    await loadCommandActivity();
    return;
  }
  if(action==='purge-sms'){
    if(!confirm(zh?'清除该设备在服务器中的短信内容和共享副本；保留必要发送状态以防止重复发送。手机上的原始短信不受影响。确认继续？':'Delete relay SMS content and shared copies? Minimal send receipts remain to prevent duplicate sending. Messages on the phone are preserved.'))return;
    await ensureStepUp();
    const result=await api('/api/v1/devices/'+encodeURIComponent(id)+'/sms',{method:'DELETE'});
    await fullRefresh();
    toast((zh?'已清除服务器短信 ':'Relay SMS removed: ')+result.deleted);
    return;
  }
  if(action==='reset-device'){
    if(!versionAtLeast(d.appVersion,d.nodeType==='modem'?'0.3.2':'0.5.3')){
      toast(zh?'请先升级设备端至 v0.5.3；离线或无法升级的设备可强制删除':'Upgrade Agent to v0.5.3 before bidirectional unpair; force delete is available');
      return;
    }
    if(!confirm(zh?'将停止该设备短信功能，等待设备上线后自动解除配对并清理服务器数据；手机原始短信不受影响。确认继续？':'Stop relay access and queue a remote unpair. The device will reset on its next connection. Continue?'))return;
    await ensureStepUp();
    await api('/api/v1/devices/'+encodeURIComponent(id)+'/reset-request',{method:'POST',body:{}});
    await fullRefresh();
    toast(zh?'已申请重置；等待设备确认':'Unpair requested; awaiting device');
    return;
  }
  if(action==='force-delete'){
    if(!confirm(zh?'强制删除将立即撤销所有服务器凭据、删除服务器短信和设备历史。离线手机无法收到即时重置通知。继续？':'Force delete immediately removes relay records and credentials. An offline device cannot be notified immediately. Continue?'))return;
    if(!confirm(zh?'此操作不可撤销。再次确认强制删除设备：'+d.name:'Permanently delete relay records for: '+d.name+'?'))return;
    await ensureStepUp();
    await api('/api/v1/devices/'+encodeURIComponent(id),{method:'DELETE'});
    await fullRefresh();
    toast(zh?'服务器设备数据已清除':'Relay device records deleted');
    return;
  }if(action==='edit-sim'){await editSimPhone(id,btn.dataset.channel);return;}if(action==='edit-sim-alias'){await editSimAlias(id,btn.dataset.channel);return;}if(action==='network'){await configureNetworkFallback(id);return;}if(action==='refresh'){await queueCommand(id,'device.refresh_state',{});toast('Refresh queued');}else if(action==='sync-recent'){const d=devices.find(x=>x.id===id);if(!versionAtLeast(d?.appVersion,'0.5.0'))throw new Error('请先升级 Android 节点至 v0.5.0 后再同步最近 100 条');await queueCommand(id,'sms.sync_recent',{maxMessages:100},900);toast('最近 100 条同步请求已入队');}else if(action==='sync-older'){const d=devices.find(x=>x.id===id);await queueCommand(id,versionAtLeast(d?.appVersion,'0.5.0')?'sms.sync_older':'sms.sync_history',{maxMessages:100},900);toast('更早 100 条同步请求已入队'); }else if(action==='restore-history'){
    const d=devices.find(x=>x.id===id);
    if(!d||!versionAtLeast(d.appVersion,'0.17.0'))throw Error('请先更新 Android 节点至 v0.17.0');
    const notice=getLocale()==='zh-CN'
      ?'这将重建本机上传索引，重新上传最新短信。已有消息会按事件 ID 去重；继续使用“同步更早短信”补齐历史。服务器明确清除的数据不会恢复。请确认有足够空间。'
      :'Rebuild the local upload index and replay recent messages. Existing messages remain deduplicated; use Sync older for further history. Explicitly purged messages remain purged.';
    if(!confirm(notice))return;
    await queueCommand(id,'sms.restore_history',{},1200);
    toast(getLocale()==='zh-CN'?'历史恢复请求已入队':'History recovery queued');
  }else if(action==='diagnostics'){await openDiagnostics(id);await queueCommand(id,'diagnostics.request',{});toast('健康检查已入队，稍后刷新结果');}else if(action==='rotate-key'){await rotateDeviceKey(id);}else if(action==='revoke'&&confirm(tr('confirm_revoke'))){await ensureStepUp();await api('/api/v1/devices/'+encodeURIComponent(id),{method:'PATCH',body:{revoke:true}});await fullRefresh();}}
function syncResponsiveConversation(){
  const layout=$('smsLayout');
  if(!layout)return;
  const mobile=window.matchMedia('(max-width: 760px)').matches;
  const inbox=document.getElementById('view-inbox')?.classList.contains('active');
  layout.classList.toggle('conversation-open',mobile&&inbox&&!!activeConversationKey);
}
function switchView(name){
  if(name==='settings'&&vaultKey){refreshUpdateInfo().catch(()=>{});notificationUI?.render();}
  if(name!=='inbox'){
    // Preserve the selected thread for desktop, but never leave a mobile overlay
    // floating above another section or behind the persistent bottom dock.
    $('smsLayout').classList.remove('conversation-open');
  }
  document.querySelectorAll('.nav').forEach(x=>x.classList.toggle('active',x.dataset.view===name));document.querySelectorAll('.view').forEach(x=>x.classList.toggle('active',x.id==='view-'+name));$('viewTitle').textContent=tr(titleKeys[name][0]);$('viewSubtitle').textContent=tr(titleKeys[name][1]);if(name==='send')updateSubscriptionSelector();syncSendControls();syncResponsiveConversation();}

function relocalizeDynamic(){
  applyI18n();
  const active=document.querySelector('.nav.active')?.dataset.view||'inbox';
  switchView(active);
  notificationCenter.locale=getLocale();notificationUI?.render();
  setConnected($('relayDot').classList.contains('ok'));
  $('gateHint').textContent=globalVault?.initialized?'已连接共享 Vault':'等待连接管理中心';
  if(vaultKey)$('vaultStatus').textContent=tr('vault_unlocked');
  renderDeviceSelectors();
  renderDevices();
  renderInbox();
  updateEnrollUI();
  const category=document.querySelector('.settings-shell')?.dataset.category||'security';
  setSettingsCategory(category,document.querySelector('.settings-shell')?.classList.contains('has-selection'));
  updateCharCount();
}

function wire(){
  applyI18n();
  $('gateHint').textContent=globalVault?.initialized?'已连接共享 Vault':'等待连接管理中心';
  $('languageSelect').onchange=()=>{setLocale($('languageSelect').value);relocalizeDynamic();};
  $('loginForm').onsubmit=e=>{e.preventDefault();loginFlow().catch(err=>toast(err.message));};
  $('vaultUnlockBtn').onclick=()=>connectAndUnlock().catch(e=>toast(e.message));
  $('gateImportRecovery').onclick=()=>importGateRecovery().catch(e=>toast(e.message));
  const leaveAccount=async()=>{await logoutSession();lockVault();toast('已退出管理员登录');};
  $('vaultLogoutBtn').onclick=()=>leaveAccount().catch(e=>toast(e.message));
  $('logoutBtn').onclick=()=>leaveAccount().catch(e=>toast(e.message));
  const trust=trustedOptions();
  $('vaultTrustEnabled').checked=trust.enabled;$('vaultTrustDuration').value=String(trust.duration);
  $('vaultTrustEnabled').onchange=()=>updateTrustedOptions().catch(e=>{toast(e.message);$('vaultTrustEnabled').checked=trustedOptions().enabled;});
  $('vaultTrustDuration').onchange=()=>updateTrustedOptions().catch(e=>{toast(e.message);$('vaultTrustDuration').value=String(trustedOptions().duration);});
  $('passkeyLoginBtn').onclick=()=>passkeyLogin().catch(e=>toast(e.message));
  $('registerPasskeyBtn').onclick=()=>registerPasskey().catch(e=>toast(e.message));
  $('passkeysList').onclick=e=>{const b=e.target.closest('button[data-passkey-id]');if(b)removePasskey(b.dataset.passkeyId).catch(err=>toast(err.message));};
  $('createVaultBtn').onclick=()=>createVaultFlow().catch(e=>toast(e.message));
  $('importKeyBtn').onclick=()=>importRecoveryFlow().catch(e=>toast(e.message));
  $('changeVaultPassphrase').onclick=()=>changeGlobalVaultPassphrase().catch(e=>toast(e.message));
  $('lockBtn').onclick=lockVault;
  $('refreshBtn').onclick=()=>vaultKey?fullRefresh().catch(e=>toast(e.message)):toast(tr('vault_locked'));
  document.querySelectorAll('.nav').forEach(b=>b.onclick=()=>switchView(b.dataset.view));
  $('search').oninput=()=>{visibleCount=40;lastAutoScroll=-1;renderInbox();};
  $('deviceFilter').onchange=()=>{visibleCount=40;lastAutoScroll=-1;renderInbox();};
  $('kindFilter').onchange=()=>{visibleCount=40;lastAutoScroll=-1;renderInbox();};
  $('simFilter').onchange=()=>{visibleCount=40;lastAutoScroll=-1;renderInbox();};
  const saveDraft=reply=>saveComposerDraft(reply).catch(e=>{if(vaultKey)toast(e.message);});
  $('sendDevice').onchange=()=>{updateSubscriptionSelector('',0);saveDraft(false);};
  $('sendSubscription').onchange=()=>saveDraft(false);
  $('sendTo').oninput=()=>saveDraft(false);
  $('sendBody').oninput=()=>{updateCharCount();saveDraft(false);};
  $('newSmsBtn').onclick=openNewMessage;
  $('newComposeDraft').onclick=()=>beginIndependentDraft(false);
  $('backConversation').onclick=()=>{activeConversationKey=null;syncResponsiveConversation();renderInbox();$('search').focus({preventScroll:true});};
  window.addEventListener('resize',syncResponsiveConversation,{passive:true});
  window.addEventListener('orientationchange',syncResponsiveConversation,{passive:true});
  $('replyDevice').onchange=()=>{updateReplyChannels('',0);refreshReplyEligibility();saveDraft(true);};
  $('replySubscription').onchange=()=>{updateReplyChannels($('replySubscription').value);refreshReplyEligibility();saveDraft(true);};
  $('replyBody').oninput=()=>{updateReplyCount();saveDraft(true);};
  $('replyTo').oninput=()=>{refreshReplyEligibility();saveDraft(true);};
  $('replySend').onclick=()=>sendConversationReply().catch(e=>toast(e.message));
  $('replyNewDraft').onclick=()=>beginIndependentDraft(true);
  $('conversationMessages').onclick=e=>{const b=e.target.closest('.copy-otp');if(b)copy(b.dataset.otp,tr('otp_copied')).catch(err=>toast(err.message));};
  $('loadOlderBtn').onclick=()=>loadOlder().catch(e=>toast(e.message));
  $('historyLoadAll').onclick=()=>historyBackfill.start().catch(e=>{if(vaultKey)toast(e.message);});
  $('historyStop').onclick=()=>historyBackfill.cancel();
  $('historyClear').onclick=()=>releaseHistoryCache().catch(e=>{if(vaultKey)toast(e.message);});
  const inboxScroller=$('inboxList');
  const maybeLoadMore=()=>{
    if(!vaultKey||historyFetchInFlight||(!historyHasMore&&visibleCount>=buildThreads(filteredEvents()).length))return;
    if(inboxScroller.scrollTop<lastAutoScroll+16)return;
    if(inboxScroller.scrollTop+inboxScroller.clientHeight<inboxScroller.scrollHeight-240)return;
    lastAutoScroll=inboxScroller.scrollTop;
    loadOlder().catch(e=>toast(e.message));
  };
  inboxScroller.addEventListener('scroll',maybeLoadMore,{passive:true});
  if('IntersectionObserver' in window){
    loadObserver=new IntersectionObserver(entries=>{
      if(entries[0]?.isIntersecting&&inboxScroller.scrollTop>0)maybeLoadMore();
    },{root:inboxScroller,rootMargin:'0px 0px 240px 0px'});
    loadObserver.observe($('loadSentinel'));
  }
  $('loadNewerBtn').onclick=()=>{$('inboxList').scrollTop=0;};
  $('sendBtn').onclick=()=>sendSms().catch(e=>toast(e.message));
  $('openSendCenter').onclick=()=>{$('sendCenterDialog').showModal();renderSendCenter().catch(e=>toast(e.message));};
  $('closeSendCenter').onclick=()=>$('sendCenterDialog').close();
  $('refreshSendCenter').onclick=()=>loadCommandActivity().then(()=>renderSendCenter()).catch(e=>toast(e.message));
  $('sendIntentList').onclick=e=>{const b=e.target.closest('[data-intent-action]');if(b)handleSendIntent(b).catch(err=>toast(err.message));};
  $('controllerConnectBtn').onclick=()=>{openControllerConnect();refreshControllerRequests().catch(e=>toast(e.message));};
  $('controllerApprovalRefresh').onclick=()=>refreshControllerRequests().catch(e=>toast(e.message));
  $('controllerConnectClose').onclick=closeControllerConnect;
  $('controllerConnectDialog').addEventListener('cancel',()=>queueMicrotask(()=> $('controllerQr').replaceChildren()));
  $('controllerCopyLink').onclick=()=>copy($('controllerConnectLink').value,'已复制管理配置链接').catch(e=>toast(e.message));
  $('controllerCopyAddress').onclick=()=>copy(location.origin,'已复制管理域名').catch(e=>toast(e.message));
  $('addDeviceBtn').onclick=()=>openEnrollDialog().catch(e=>toast(e.message));
  $('closeEnroll').onclick=closeEnrollDialog;
  $('enrollDialog').addEventListener('cancel',()=>{queueMicrotask(closeEnrollDialog);});
  $('enrollBack').onclick=()=>showEnrollStep(enrollStep-1);
  $('enrollNext').onclick=()=>advanceEnroll().catch(e=>toast(e.message));
  $('enrollRefreshDevices').onclick=()=>refreshEnrolledDeviceStatus().catch(e=>toast(e.message));
  $('enrollType').onchange=()=>{if($('enrollType').value!=='android'&&enrollMode==='code')enrollMode='package';updateEnrollUI();};
  document.querySelectorAll('[data-enroll-mode-choice]').forEach(b=>b.onclick=()=>setEnrollMode(b.dataset.enrollModeChoice));
  $('copyNodeEndpoint').onclick=()=>{if(nodeBaseUrl)copy(nodeBaseUrl,tr('ux_address_copied')).catch(e=>toast(e.message));};
  $('deviceDetailClose').onclick=()=>$('deviceDetailDialog').close();
  $('settingsBack').onclick=()=>document.querySelector('.settings-shell').classList.remove('has-selection');
  document.querySelectorAll('[data-settings-link]').forEach(b=>b.onclick=()=>setSettingsCategory(b.dataset.settingsLink,true));
  setSettingsCategory('security',false);
  $('enrollBtn').onclick=async()=>{
    if(enrolling)return;
    enrolling=true;const btn=$('enrollBtn');btn.disabled=true;btn.setAttribute('aria-busy','true');
    try{$('enrollResult').hidden=true;await createEnrollment();}catch(e){toast(e.message);}
    finally{enrolling=false;btn.disabled=false;btn.removeAttribute('aria-busy');}
  };
  $('copyEnroll').onclick=()=>copy($('enrollLink').value,tr('enrollment_link_copied')).catch(e=>toast(e.message));
  $('approvePairCode').onclick=async()=>{const b=$('approvePairCode');if(b.disabled)return;b.disabled=true;try{await approveDevicePairCode();}catch(e){$('pairCodeStatus').textContent=e.message;toast(e.message);}finally{b.disabled=false;}};
  $('exportKeyBtn').onclick=async()=>{try{if(!vaultRaw)throw new Error(tr('vault_locked'));await ensureStepUp();if(!confirm('恢复密钥可解密所有短信。确认复制到系统剪贴板？'))return;await copy('SIMHUB-RECOVERY-V1:'+b64u(vaultRaw),tr('recovery_key_copied'));}catch(e){toast(e.message);}};
  notificationUI=bindNotificationUI({center:notificationCenter,getLocale,tr,toast,switchView,isUnlocked:()=>!!vaultKey,deviceName});
  $('setAdminPassword').onclick=()=>setAdminPassword().catch(e=>toast(e.message));
  $('revokeAllBtn').onclick=async()=>{if(confirm('撤销所有管理员会话，包括本设备？')){await ensureStepUp();await api('/api/v1/auth/revoke-all',{method:'POST',body:{confirm:true}});csrfToken='';lockVault();toast('所有管理员会话已撤销');}};
  $('forgetBtn').onclick=async()=>{if(confirm(tr('confirm_forget'))){await logoutSession();localStorage.removeItem(VAULT_STORE);localStorage.removeItem(PHONE_OVERRIDES_STORE);lockVault();toast(tr('credentials_forgotten'));}};
  $('diagnosticsClose').onclick=()=>$('diagnosticsDialog').close();
  $('diagnosticsRefresh').onclick=()=>refreshDiagnostics().catch(e=>toast(e.message));
  $('deviceList').onclick=e=>{const b=e.target.closest('[data-device-open]');if(b)openDeviceDetail(b.dataset.deviceOpen);};
  $('deviceDetailContent').onclick=e=>{const b=e.target.closest('button[data-action]');if(b)handleDeviceAction(b).catch(err=>toast(err.message));};
  $('refreshCommandActivity').onclick=()=>loadCommandActivity().catch(e=>toast(e.message));
  $('refreshPoolBtn').onclick=()=>loadPool().catch(e=>toast(e.message));
  $('checkUpdateBtn').onclick=()=>refreshUpdateInfo(true).catch(e=>toast(e.message));
  $('applyUpdateBtn').onclick=()=>applyServerUpdate().catch(e=>toast(e.message));
  $('ignoreUpdateBtn').onclick=()=>toggleIgnoreUpdate().catch(e=>toast(e.message));
  $('smsPoolMembers').onclick=e=>{const button=e.target.closest('[data-pool-action]');if(!button)return;
    const task=button.dataset.poolAction==='rotate'?rotatePool():
      button.dataset.poolAction==='approve'?grantPoolDevice(button.dataset.id):revokePoolDevice(button.dataset.id);
    task.catch(err=>toast(err.message));};
  $('inboxList').onclick=e=>{const b=e.target.closest('button[data-thread]');if(b)openConversation(b.dataset.thread);};
  if('serviceWorker' in navigator)navigator.serviceWorker.register('/sw.js')
    .then(()=>notificationUI?.render())
    .catch(error=>{
      console.warn('SIM Hub notification worker registration failed',error?.name||'error');
      notificationUI?.setWorkerError();
    });
  relocalizeDynamic();
}
wire();
resumeExistingSession().catch(()=>{});
