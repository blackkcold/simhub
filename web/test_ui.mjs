#!/usr/bin/env node
// Browser regression checks: modal geometry, interaction hit targets,
// responsive breakpoints and a unified new-message composer.
import assert from "node:assert/strict";
import {spawn} from "node:child_process";
import {mkdtemp, mkdir, rm} from "node:fs/promises";
import {tmpdir} from "node:os";
import {join} from "node:path";
import {chromium} from "playwright";

const tmp=await mkdtemp(join(tmpdir(),"simhub-ui-"));
await mkdir("ui-snapshots",{recursive:true});
const port=18983,root=process.cwd();
const server=spawn(process.env.SIMHUB_PYTHON||"python3",["server/simhub_server.py"],{
  cwd:root,env:{...process.env,SIMHUB_ADMIN_TOKEN:"A".repeat(48),
    SIMHUB_REQUIRE_TOTP:"false",SIMHUB_BIND:"127.0.0.1",
    SIMHUB_PORT:String(port),SIMHUB_DB:join(tmp,"test.db"),
    SIMHUB_WEB_ROOT:join(root,"web"),
    SIMHUB_MANAGEMENT_ORIGIN:"http://127.0.0.1:"+port,
    SIMHUB_PUBLIC_BASE_URL:"http://127.0.0.1:"+port},stdio:"pipe"});
// Drain child pipes: a long browser suite must not block the Relay's request
// logger once its OS pipe buffer fills. Retain only a bounded failure tail.
let serverOutput='';
const drain=chunk=>{serverOutput=(serverOutput+String(chunk)).slice(-16000);};
server.stdout.on('data',drain);server.stderr.on('data',drain);
let browser;
try {
  let ready=false;
  for(let i=0;i<100;i++){
    await new Promise(resolve=>setTimeout(resolve,75));
    try{const r=await fetch("http://127.0.0.1:"+port+"/readyz");if(r.ok){ready=true;break;}}catch{}
  }
  assert.ok(ready,"Server did not start for UI test");
  browser=await chromium.launch({headless:true,args:["--no-sandbox"]});
  // Geometry/theme fixtures need fresh pages, not ten cold service-worker
  // caches that can exhaust the production IP asset budget in under a minute.
  const visualContext=await browser.newContext();
  for(const width of [360,375,768,1024,1440]){
    for(const theme of ["light","dark"]){
      const context=visualContext;
      const page=await context.newPage(),errors=[],consoleErrors=[],httpErrors=[];
      await page.setViewportSize({width,height:900});await page.emulateMedia({colorScheme:theme});
      page.on("console",m=>{if(m.type()==="error")consoleErrors.push(m.text());});
      page.on("response",r=>{if(r.status()>=400)httpErrors.push(r.status()+" "+r.url());});
      page.on("requestfailed",r=>httpErrors.push(r.failure()?.errorText+" "+r.url()));
      page.on("pageerror",e=>errors.push(e.message));
      await page.goto("http://127.0.0.1:"+port+"/",{waitUntil:"networkidle"});
      if(width<=375){
        const gateOverflow=await page.locator("main").evaluate(el=>getComputedStyle(el).overflowY);
        assert.notEqual(gateOverflow,"hidden","Locked mobile login must remain vertically scrollable");
      }
      assert.equal(await page.locator("#username").count(),1);
      assert.equal(await page.locator("#passkeyLoginBtn").count(),1);
      assert.equal(await page.evaluate(()=>typeof window.QRCode),"function","Offline QR renderer must load");
      assert.equal(await page.locator("#approvePairCode").count(),1);
      assert.equal(await page.locator("#controllerConnectBtn").count(),1);
      assert.equal(await page.locator("#controllerConnectDialog").count(),1);
      await page.evaluate(()=>document.querySelector("#stepupDialog").showModal());
      const positions=await page.evaluate(()=>{
        const d=document.querySelector("#stepupDialog").getBoundingClientRect();
        const i=document.querySelector("#stepupValue").getBoundingClientRect();
        const b=document.querySelector(".stepup-actions").getBoundingClientRect();
        return {dialog:d.width,inputBottom:i.bottom,buttonsTop:b.top,right:d.right};
      });
      assert.ok(positions.dialog<=500,"Dialog is too wide at "+width);
      assert.ok(positions.right<=width+2,"Dialog overflows viewport at "+width);
      assert.ok(positions.buttonsTop-positions.inputBottom>=16,"Buttons touch input at "+width+" "+JSON.stringify(positions));
      // A Toast within a native modal must be in the dialog top layer, not behind its backdrop.
      await page.evaluate(()=>document.getElementById('refreshBtn').click());
      await page.waitForFunction(()=>document.getElementById('toast').classList.contains('show'));
      assert.equal(await page.locator('#toast').evaluate(t=>t.parentElement?.id),
        'stepupDialog','Toast must portal inside active modal at '+width);
      assert.equal(await page.locator('#toast .toast-message').count(),1);
            await page.locator("#stepupDialog").evaluate(d=>d.close());
      await page.waitForFunction(()=>document.getElementById('toast').parentElement===document.body);
      assert.equal(await page.locator('#smsUnreadBadge').count(),1);
      assert.equal(await page.locator('[data-notify-pref]').count(),11);
      assert.equal(await page.locator('#notifyHistoryList').count(),1);
      const notifyContract=await page.evaluate(async()=>{
        const m=await import('/notifications.js');
        const n=new m.NotificationCenter();
        const key='test-ui-'+Math.random().toString(36).slice(2);
        await n.setScope(key);
        await n.record({id:'sms:fixture:1',kind:'sms',deviceId:'fixture',createdAt:Date.now()});
        await n.record({id:'sms:fixture:1',kind:'sms',deviceId:'fixture',createdAt:Date.now()});
        const count=n.unread(),length=n.rows.length;
        await n.markRead(['sms:fixture:1']);
        const unreadAfter=n.unread();
        await n.clear();
        n.channel?.close();
        return {count,length,unreadAfter,cleared:n.rows.length};
      });
      assert.deepEqual(notifyContract,{count:1,length:1,unreadAfter:0,cleared:0});
      // Foreground preference and browser permission must be independent states.
      const notificationState=await page.evaluate(async()=>{
        const m=await import('/notifications.js');
        m.setNotificationPref('foreground',false);
        const paused=await m.sendBrowserNotification('sms','test-foreground','zh-CN');
        m.setNotificationPref('foreground',true);
        const saved=Object.getOwnPropertyDescriptor(window,'Notification');
        Object.defineProperty(window,'Notification',{configurable:true,value:{permission:'granted'}});
        try{
          window.dispatchEvent(new Event('focus'));
          const button=document.getElementById('notifyBtn');
          return {paused:paused.reason,permission:document.getElementById('notifyPermission').dataset.state,
            disabled:button.disabled,label:button.textContent.trim(),testDisabled:document.getElementById('notifyTestBtn').disabled};
        }finally{
          if(saved)Object.defineProperty(window,'Notification',saved);
          else delete window.Notification;
          window.dispatchEvent(new Event('focus'));
        }
      });
      assert.equal(notificationState.paused,'foreground_paused');
      assert.equal(notificationState.permission,'granted');
      assert.equal(notificationState.disabled,true);
      assert.equal(notificationState.testDisabled,false);
      assert.ok(notificationState.label&&!notificationState.label.includes('启用浏览器通知'),
        'Granted state must not advertise requesting permission');
      const retention=await page.evaluate(async()=>{
        const {NotificationStore}=await import('/notification-store.js');
        const store=new NotificationStore(),scope='expiry-fixture-'+Math.random().toString(36).slice(2);
        await store.insert(scope,{id:'old',kind:'sms',createdAt:Date.now()-31*86400000});
        const visible=(await store.list(scope)).length;
        await store.prune(scope);
        return {visible,stored:(await store.all(scope)).length};
      });
      assert.deepEqual(retention,{visible:0,stored:0});

      await page.evaluate(()=>{
        document.querySelector("#lockedPanel").hidden=true;
        document.querySelector("#appContent").hidden=false;
        document.querySelector("#newSmsBtn").hidden=false;
      });
      if(!await page.locator("#newSmsBtn").evaluate(el=>!!el.onclick)){
        console.error("UI-MODULE-LOADING",JSON.stringify(await page.evaluate(async()=>{
          const r=await fetch("/app.js",{cache:"no-store"});
          return {status:r.status,mime:r.headers.get("content-type"),script:document.querySelector("script[src]")?.outerHTML};
        })),consoleErrors,httpErrors,errors);
      }
      assert.equal(await page.locator("#simFilter").count(),1,"SIM source filter must exist");
      await page.locator('.nav[data-view="settings"]').click();
      await page.locator('[data-settings-link="security"]').click();
      const vaultGap=await page.evaluate(()=>{
        const input=document.getElementById('confirmVaultPassphrase').getBoundingClientRect();
        const action=document.getElementById('changeVaultPassphrase').getBoundingClientRect();
        return {gap:action.top-input.bottom,actionRight:action.right};
      });
      assert.ok(vaultGap.gap>=14,'Vault action touches password field: '+JSON.stringify(vaultGap));
      assert.ok(vaultGap.actionRight<=width+2,'Vault action overflows viewport');
      await page.locator('.nav[data-view="inbox"]').click();
      // The real navigation correctly re-hides New SMS without a send-capable node;
      // restore the visual fixture before testing the read-only action guard.
      await page.evaluate(()=>{document.getElementById('newSmsBtn').hidden=false;});
      // No enrolled send-capable device: forcing the button visible for this
      // layout fixture must not bypass the read-only sender policy.
      await page.locator("#newSmsBtn").click();
      assert.equal(await page.locator("#replyComposer").isVisible(),false,
        "Read-only device must not enter SMS compose");
      // Isolate responsive composer geometry from the device capability check.
      await page.evaluate(()=>{
        document.getElementById("replyComposer").hidden=false;
        document.getElementById("replyOptions").open=true;
        document.getElementById("smsLayout").classList.add("conversation-open");
      });
      await page.locator("#replyTo").fill("+8613800138000");
      await page.locator("#replyBody").fill("Hello");
      const composer=await page.locator("#replyComposer").boundingBox();
      assert.ok(composer&&composer.width<=width+1,"Composer overflows screen");
      await page.screenshot({path:"ui-snapshots/simhub-"+width+"-"+theme+".png",fullPage:true});
      assert.deepEqual(errors,[],"Browser errors at "+width+" / "+theme);
      await page.close();
    }
  }
  await visualContext.close();
  // Regression: arbitrary-length phone numbers / message previews must never
  // enlarge a thread beyond its column, and the floating dock must not scroll.
  // Reuse one page and resize it. Creating 13 sessions would incorrectly trip
  // the Relay's production IP request budget without exercising responsiveness.
  const responsiveContext=await browser.newContext({viewport:{width:320,height:812},colorScheme:"light"});
  const responsivePage=await responsiveContext.newPage(),responsiveErrors=[];
  responsivePage.on("pageerror",e=>responsiveErrors.push(e.message));
  const responsiveResponse=await responsivePage.goto("http://127.0.0.1:"+port+"/",{waitUntil:"domcontentloaded"});
  assert.ok(responsiveResponse?.ok(),"Responsive test page failed to load");
  await responsivePage.locator("#lockedPanel").waitFor({state:"attached"});
  await responsivePage.evaluate(()=>{
    document.getElementById("lockedPanel").hidden=true;
    document.getElementById("appContent").hidden=false;
  });
  for(const width of [320,360,375,390,430,600,760,768,900,1024,1180,1366,1920]){
    const page=responsivePage,jsErrors=responsiveErrors;
    await page.setViewportSize({width,height:812});
    await page.locator('.nav[data-view="inbox"]').click();
    await page.evaluate(()=>{
      document.getElementById("lockedPanel").hidden=true;
      document.getElementById("appContent").hidden=false;
      document.getElementById("newSmsBtn").hidden=false;
      const text="【模拟通知】 "+("这是一条包含超长号码和短信正文的测试消息 1234567890 ".repeat(16));
      document.getElementById("inboxItems").innerHTML=Array.from({length:26},(_,i)=>
        '<button type="button" class="message"><span class="avatar">9</span>'+
        '<span class="message-body"><span class="message-title"><strong>'+
        '10682635927538612345678901234567890'+i+'</strong><small class="meta">2026-10-08 17:55</small></span>'+
        '<span class="message-preview">'+text+'</span><small class="meta">'+text+'</small></span></button>').join("");
      document.getElementById("replyComposer").hidden=false;
      document.getElementById("conversationTitle").textContent="超长 SIM 号码 "+("12345678901234567890".repeat(8));
      document.getElementById("conversationMessages").innerHTML='<div class="bubble"><p>'+text+'</p></div>';
      document.getElementById("replyTo").value="+861380000000012345678901234";
      document.getElementById("replyBody").value=text;
      document.getElementById("replyDevice").innerHTML='<option>Android phone '+("X".repeat(100))+'</option>';
      document.getElementById("replySubscription").innerHTML='<option>SIM '+("0".repeat(100))+'</option>';
    });
    const layout=await page.evaluate(()=>{
      const rect=id=>{const r=document.querySelector(id).getBoundingClientRect();return {x:r.left,y:r.top,right:r.right,bottom:r.bottom,width:r.width,height:r.height};};
      const doc=document.documentElement;
      return {docWidth:doc.scrollWidth,viewport:window.innerWidth,
        list:rect(".sms-sidebar"),message:rect("#inboxItems .message"),
        panel:rect("#conversationPanel"),previewStyle:getComputedStyle(document.querySelector(".message-preview")).display};
    });
    assert.ok(layout.docWidth<=width+1,`Horizontal page overflow at ${width}: ${JSON.stringify(layout)}`);
    assert.ok(layout.message.right<=layout.list.right+1,`Message overlaps another column at ${width}`);
    if(width>900){
      const listOverflow=await page.locator("#inboxList").evaluate(el=>({scroll:el.scrollHeight,client:el.clientHeight,overflow:getComputedStyle(el).overflowY}));
      assert.ok(listOverflow.scroll>listOverflow.client&&listOverflow.overflow==="auto",`Inbox must scroll independently at ${width}: ${JSON.stringify(listOverflow)}`);
      const cardSize=await page.locator('#inboxItems .message').first().evaluate(el=>({height:el.getBoundingClientRect().height,flex:getComputedStyle(el).flexShrink}));
      assert.ok(cardSize.height>=76 && Number(cardSize.flex)===0,`Inbox cards must not shrink at ${width}: ${JSON.stringify(cardSize)}`);
      await page.locator('#inboxList').evaluate(el=>{el.scrollTop=el.scrollHeight;});
      const actualScroll=await page.locator('#inboxList').evaluate(el=>el.scrollTop);
      assert.ok(actualScroll>0,`Inbox scrollTop must advance at ${width}`);
    }
    assert.equal(layout.previewStyle,"block",`SMS preview must ellipsize as a block at ${width}`);
    if(width>900){
      assert.ok(layout.list.right+5<=layout.panel.x,`Desktop SMS columns overlap at ${width}`);
    }else if(width>760){
      assert.ok(layout.panel.y>=layout.list.bottom-1,`Tablet columns must stack at ${width}`);
    }else{
      const before=await page.locator(".sidebar").boundingBox();
      assert.ok(layout.list.height>=200,`Inbox must remain useful at ${width}: ${JSON.stringify(layout)}`);
      assert.ok(layout.list.bottom>=before.y-40,`Inbox must fill viewport above floating dock at ${width}: ${JSON.stringify(layout)}`);
      assert.ok(before&&before.y>=width*0,`Mobile floating dock not rendered at ${width}`);
      assert.ok(before.y>600&&before.y+before.height<=812,`Dock must sit at bottom at ${width}: ${JSON.stringify(before)}`);
      assert.ok(before.x>=8&&before.x+before.width<=width-8,`Dock must float with margins at ${width}`);
      await page.evaluate(()=>window.scrollTo(0,document.documentElement.scrollHeight));
      const after=await page.locator(".sidebar").boundingBox();
      assert.ok(Math.abs(after.y-before.y)<=2,`Bottom dock scrolls with SMS content at ${width}`);
      assert.ok(after.y+after.height<=812,`Dock outside viewport after scrolling at ${width}`);
      const dockHit=await page.evaluate(()=>{
        const box=document.querySelector(".sidebar").getBoundingClientRect();
        return document.elementFromPoint(box.left+box.width/2,box.top+box.height/2)?.closest(".sidebar")!==null;
      });
      assert.ok(dockHit,`Bottom dock is blocked by content at ${width}`);
      await page.evaluate(()=>{window.scrollTo(0,0);document.getElementById("smsLayout").classList.add("conversation-open");});
      const conversation=await page.locator("#conversationPanel").boundingBox();
      const dock=await page.locator(".sidebar").boundingBox();
      assert.ok(conversation&&conversation.y>=0&&conversation.y+conversation.height<=dock.y-5,
        `Mobile conversation dialog overlaps bottom dock at ${width}`);
      assert.ok(conversation.x>=0&&conversation.x+conversation.width<=width+1,
        `Mobile conversation dialog exceeds viewport at ${width}`);
      await page.locator("#backConversation").click();
      assert.equal(await page.locator("#conversationPanel").isVisible(),false,
        `Back should dismiss mobile conversation at ${width}`);
      const nav=page.locator('.nav[data-view="devices"]');
      await nav.click();
      assert.ok(await page.locator("#view-devices").isVisible(),`Mobile navigation must work at ${width}`);
    }
    assert.deepEqual(jsErrors,[],`Responsive JS errors at ${width}`);
  }
  await responsiveContext.close();
  // Android shell retains the Vault gate but removes the PWA's duplicated dock.
  {
    const nativeContext=await browser.newContext({viewport:{width:390,height:844}});
    const nativePage=await nativeContext.newPage();
    const errors=[];
    nativePage.on("pageerror",e=>errors.push(e.message));
    await nativePage.goto("http://127.0.0.1:"+port+"/?native=1",{waitUntil:"domcontentloaded"});
    await nativePage.waitForFunction(()=>document.documentElement.classList.contains('simhub-android-shell'));
    assert.equal(await nativePage.locator(".sidebar").isVisible(),false,
      "Native shell must not show the PWA navigation");
    assert.equal(await nativePage.locator(".topbar").isVisible(),false,
      "Native shell must not show a second app header");
    assert.equal(await nativePage.locator("#appContent").isVisible(),false,
      "Vault-gated SMS content must stay hidden before authentication");
    assert.equal(await nativePage.locator("#loginForm").isVisible(),true,
      "Android login must be reachable");
    assert.deepEqual(errors,[],"Android shell JavaScript errors");
    await nativeContext.close();
  }
  // Reopening an active browser tab must not demand the Vault passphrase again.
  const c=await browser.newContext({viewport:{width:1120,height:800}});
  const p=await c.newPage();
  await p.goto("http://127.0.0.1:"+port+"/",{waitUntil:"networkidle"});
  await p.locator("#username").fill("admin");
  await p.locator("#adminToken").fill("A".repeat(48));
  await p.locator("#unlockBtn").click();
  await p.locator("#passphrase").fill("session-resume-test-passphrase");
  p.once("dialog",d=>d.accept());
  const setupProblems=[];
  p.on("pageerror",e=>setupProblems.push("page: "+e.message));
  p.on("response",r=>{if(r.url().includes("/api/")&&r.status()>=400)
    setupProblems.push("HTTP "+r.status()+" "+r.url());});
  await p.locator("#createVaultBtn").click();
  await p.locator("#stepupValue").fill("A".repeat(48));
  await p.locator("#stepupForm").evaluate(form=>form.requestSubmit());
  try {await p.waitForFunction(()=>!!sessionStorage.getItem("simhub_session_vault_v1"),null,{timeout:12000});}
  catch(e){
    const detail=await p.evaluate(()=>({
      toast:document.querySelector("#toast")?.textContent,
      gate:document.querySelector("#gateHint")?.textContent,
      vaultShown:!document.querySelector("#vaultStage")?.hidden,
      createShown:!document.querySelector("#createVaultBtn")?.hidden,
      hasSnapshot:!!sessionStorage.getItem("simhub_session_vault_v1"),
      status:document.querySelector("#vaultStatus")?.textContent
    }));
    console.error("GLOBAL-VAULT-INIT-FAILED",JSON.stringify({detail,setupProblems}));
    throw e;
  }
  assert.equal(await p.locator("#createVaultBtn").isVisible(),false,"Global Vault must not offer creation after initialization");
  const loginErrors=[];
  p.on("response",response=>{if(response.url().includes("/api/")&&response.status()>=400)loginErrors.push({url:response.url(),status:response.status()});});
  p.on("pageerror",error=>loginErrors.push({pageError:error.message}));
  try{await p.waitForFunction(()=>!document.getElementById("appContent").hidden,null,{timeout:12000});}
  catch(error){
    const state=await p.evaluate(()=>({toast:document.getElementById("toast").textContent,username:document.getElementById("username").value,tokenSize:document.getElementById("adminToken").value.length,vault:!!localStorage.getItem("simhub_vault_v1"),snapshot:!!sessionStorage.getItem("simhub_session_vault_v1"),locked:document.getElementById("lockedPanel").hidden}));
    console.error("SESSION-LOGIN-DEBUG",JSON.stringify({state,loginErrors}));
    throw error;
  }
  // v0.10.0 device onboarding: both user-selected methods must work without
  // relocating the administrator to Settings or exposing bootstrap secrets.
  await p.locator('.nav[data-view="devices"]').click();
  await p.locator("#controllerConnectBtn").click();
  assert.equal(await p.locator("#controllerConnectDialog").evaluate(el=>el.open),true);
  assert.equal(await p.locator("#controllerCopyLink").isDisabled(),true,
    "HTTP local test host cannot generate management QR");
  await p.locator("#controllerConnectClose").click();
  // Unified operation center: existing Send center dialog projects recovery evidence,
  // preserves exact operation IDs, escapes content and filters without another screen.
  const syntheticOperations = [
    {operationId:"op-ui-purge-<123456>",type:"privacy.sms_purge",subject:{kind:"device",id:"device-ui-demo"},
      state:"succeeded",outcome:"success",evidence:{deletedCount:4,smsEpochAfter:2,purged:true},createdAt:1,updatedAt:3},
    {operationId:"op-ui-unknown-123456",type:"ota.install",subject:{kind:"device",id:"device-ui-demo"},
      state:"outcome_unknown",outcome:"unknown",evidence:{otaStage:"verification_pending"},createdAt:1,updatedAt:4},
  ];
  await p.route("**/api/v1/operations?*", route => route.fulfill({status:200,contentType:"application/json",body:JSON.stringify({operations:syntheticOperations})}));
  await p.locator('.nav[data-view="inbox"]').click();
  await p.locator("#openSendCenter").click();
  assert.equal(await p.locator("#sendCenterDialog").evaluate(el=>el.open),true,"Operation center must reuse Send center dialog");
  await p.locator("#operationJournalList .operation-row").first().waitFor({state:"visible",timeout:8000});
  assert.equal(await p.locator("#operationJournalList .operation-row").count(),2,"Both server operations must render");
  assert.match(await p.locator("#operationJournalList").textContent(),/Purge SMS|清除短信/);
  assert.match(await p.locator("#operationJournalList").textContent(),/Outcome unknown|结果未知/);
  assert.ok(await p.locator("#operationJournalList").evaluate(el=>el.innerHTML.includes("&lt;123456&gt;")&&!el.innerHTML.includes("<123456>")),
    "Operation IDs must be escaped in the UI");
  const operationLayout=await p.locator("#sendCenterDialog").evaluate(dialog=>{
    const rect=dialog.getBoundingClientRect(),rows=[...dialog.querySelectorAll(".operation-row")];
    return {width:rect.width,right:rect.right,docWidth:document.documentElement.scrollWidth,rows:rows.length,
      overflow:rows.some(row=>row.getBoundingClientRect().right>rect.right+2)};
  });
  assert.equal(operationLayout.rows,2);
  assert.ok(operationLayout.right<=1122&&!operationLayout.overflow,"Operation rows must fit the dialog");
  await p.locator("#operationStateFilter").selectOption("outcome_unknown");
  await p.waitForFunction(()=>document.querySelectorAll("#operationJournalList .operation-row").length===1);
  assert.equal(await p.locator("#operationJournalList .operation-row").count(),1,"State filter must narrow results");
  await p.locator("#operationSearch").fill("ota");
  await p.waitForFunction(()=>document.querySelectorAll("#operationJournalList .operation-row").length===1);
  await p.locator("#operationStateFilter").selectOption("all");
  await p.locator("#operationSearch").fill("");
  await p.waitForFunction(()=>document.querySelectorAll("#operationJournalList .operation-row").length===2);
  await p.locator("#closeSendCenter").click();
  await p.unroute("**/api/v1/operations?*");
  await p.locator('.nav[data-view="devices"]').click();

  await p.locator("#addDeviceBtn").click();
  assert.equal(await p.locator("#enrollDialog").evaluate(el=>el.open),true,"Device wizard must open on Devices");
  assert.equal(await p.locator("#enrollCard").getAttribute("data-enroll-step"),"1");
  await p.locator('[data-enroll-mode-choice="code"]').click();
  await p.locator("#enrollNext").click();
  assert.equal(await p.locator("#enrollCard").getAttribute("data-enroll-step"),"2");
  assert.equal(await p.locator("#enrollCard").getAttribute("data-enroll-mode"),"code");
  await p.waitForFunction(()=>!!document.getElementById("nodeEndpointValue").value,null,{timeout:5000});
  assert.equal(await p.locator("#nodeEndpointValue").inputValue(),"http://127.0.0.1:"+port);
  assert.equal(await p.locator("#copyNodeEndpoint").isEnabled(),true);
  await p.locator("#closeEnroll").click();
  assert.equal(await p.locator("#enrollDialog").evaluate(el=>el.open),false);
  await p.locator("#addDeviceBtn").click();
  await p.locator("#enrollNext").click();
  assert.equal(await p.locator("#enrollCard").getAttribute("data-enroll-mode"),"package");
  assert.equal(await p.locator("#enrollBtn").isVisible(),true);
  assert.equal(await p.locator("#enrollLink").isVisible(),false);
  await p.locator("#closeEnroll").click();
  await p.locator("#languageSelect").selectOption("en");
  await p.locator("#addDeviceBtn").click();
  assert.equal(await p.locator('[data-i18n="ux_package_mode"]').textContent(),"Scan QR / copy link");
  await p.locator('[data-enroll-mode-choice="code"]').click();
  await p.locator("#enrollNext").click();
  await p.locator("#pairCodeInput").fill("123");
  await p.locator("#approvePairCode").click();
  assert.match(await p.locator("#pairCodeStatus").textContent(),/8-digit pairing code/);
  await p.locator("#closeEnroll").click();
  await p.locator("#languageSelect").selectOption("zh-CN");
  await p.locator('.nav[data-view="settings"]').click();
  await p.locator('[data-settings-link="system"]').click();
  assert.equal(await p.locator('[data-settings-group="system"]').isVisible(),true);
  assert.equal(await p.locator('[data-settings-group="security"]').first().isVisible(),false);
  await p.locator('[data-settings-link="security"]').click();
  assert.equal(await p.locator('[data-settings-group="security"]').first().isVisible(),true);
  // A desktop settings category never stretches unrelated cards into the same row.
  assert.equal(await p.locator(".settings-grid").evaluate(el=>getComputedStyle(el).gridTemplateColumns.split(" ").length),1);
  await p.reload({waitUntil:"domcontentloaded"});
  await p.waitForFunction(()=>!document.getElementById("appContent").hidden,null,{timeout:12000});
  assert.equal(await p.locator("#lockedPanel").isVisible(),false,"Refresh must restore Vault in a valid active tab");
  const sibling=await c.newPage();
  await sibling.goto("http://127.0.0.1:"+port+"/",{waitUntil:"domcontentloaded"});
  await sibling.locator("#passphrase").fill("session-resume-test-passphrase");
  await sibling.locator("#vaultUnlockBtn").click();
  await sibling.waitForFunction(()=>!document.getElementById("appContent").hidden,null,{timeout:12000});
  // A completely separate browser profile has no old local Vault; it must
  // unlock the one Relay-registered root using the existing password.
  const fresh=await browser.newContext({viewport:{width:1100,height:800}});
  const freshPage=await fresh.newPage();
  const freshProblems=[];
  freshPage.on('pageerror',e=>freshProblems.push({error:e.message}));
  freshPage.on('response',r=>{if(r.url().includes('/api/')&&r.status()>=400)freshProblems.push({status:r.status,path:new URL(r.url()).pathname});});
  await freshPage.goto("http://127.0.0.1:"+port+"/?view=devices",{waitUntil:"domcontentloaded"});
  await freshPage.locator("#username").fill("admin");
  await freshPage.locator("#adminToken").fill("A".repeat(48));
  await freshPage.locator("#unlockBtn").click();
  try{await freshPage.locator("#vaultUnlockBtn").waitFor({state:"visible"});}
  catch(error){
    const state=await freshPage.evaluate(()=>({toast:document.getElementById('toast')?.textContent,
      gate:document.getElementById('gateHint')?.textContent,authHidden:document.getElementById('authStage')?.hidden,
      vaultHidden:document.getElementById('vaultStage')?.hidden,appHidden:document.getElementById('appContent')?.hidden,
      hasShell:!!document.getElementById('loginForm'),body:document.body?.textContent.slice(0,300)}));
    console.error('FRESH-PROFILE-LOGIN-FAILED',JSON.stringify({state,freshProblems}));throw error;
  }
  assert.equal(await freshPage.locator("#createVaultBtn").isVisible(),false);
  assert.equal(await freshPage.evaluate(()=>localStorage.getItem("simhub_vault_v1")),null);
  await freshPage.locator("#passphrase").fill("session-resume-test-passphrase");
  await freshPage.locator("#vaultUnlockBtn").click();
  await freshPage.waitForFunction(()=>!document.getElementById("appContent").hidden,null,{timeout:12000});
  assert.equal(await freshPage.locator('#view-devices').evaluate(el=>el.classList.contains('active')),true,
    'Cold notification deep link must survive login and Vault unlock');
  assert.equal(new URL(freshPage.url()).searchParams.has('view'),false);
  await fresh.close();
  // Full-history controls operate through actual encrypted Relay responses.
  // The only plaintext here is synthetic test data; the app still decrypts it.
  {
    const ciphertexts=await p.evaluate(async()=>{
      const utf8=new TextEncoder(),decode=s=>Uint8Array.from(atob(s.replace(/-/g,'+').replace(/_/g,'/')),c=>c.charCodeAt(0));
      const encode=b=>btoa(String.fromCharCode(...b)).replace(/\+/g,'-').replace(/\//g,'_').replace(/=+$/,'');
      const envelope=(await (await fetch('/api/v1/vault')).json()).envelope;
      const base=await crypto.subtle.importKey('raw',utf8.encode('session-resume-test-passphrase'),'PBKDF2',false,['deriveKey']);
      const wrapping=await crypto.subtle.deriveKey({name:'PBKDF2',hash:'SHA-256',salt:decode(envelope.salt),iterations:envelope.iterations},base,{name:'AES-GCM',length:256},false,['decrypt']);
      const raw=new Uint8Array(await crypto.subtle.decrypt({name:'AES-GCM',iv:decode(envelope.iv),additionalData:utf8.encode('simhub-vault-wrap-v1')},wrapping,decode(envelope.ct)));
      const key=await crypto.subtle.importKey('raw',raw,'AES-GCM',false,['encrypt']);raw.fill(0);
      const encrypt=async body=>{
        const iv=crypto.getRandomValues(new Uint8Array(12));
        const ct=await crypto.subtle.encrypt({name:'AES-GCM',iv,additionalData:utf8.encode('simhub-event-v1')},key,
          utf8.encode(JSON.stringify({body,sender:'+12025550123',direction:'in',channelId:'history-sim',channelRevision:1})));
        return {v:1,alg:'A256GCM',iv:encode(iv),ct:encode(new Uint8Array(ct))};
      };
      return {common:await encrypt('Synthetic history record'),needle:await encrypt('PRIVATE_HISTORY_NEEDLE_1205')};
    });
    const historyRows=Array.from({length:1205},(_,i)=>({seq:1205-i,occurredAt:1700000000+1205-i,
      deviceId:'history-node',eventId:'history-'+(1205-i),kind:'sms.received',subscriptionId:'-1',hasOtp:false,
      ciphertext:i===1204?ciphertexts.needle:ciphertexts.common}));
    const historyRequests=[];let hold=true,releaseHeld,enteredHeld;
    const held=new Promise(resolve=>enteredHeld=resolve);
    await p.route('**/api/v1/devices',route=>route.fulfill({status:200,contentType:'application/json',body:JSON.stringify({devices:[{
      id:'history-node',name:'Synthetic history node',nodeType:'android',online:false,revoked:false,appVersion:'0.1.0',
      smsCount:1205,smsEpoch:0,state:{pendingEvents:7},capabilities:[]}]})}));
    await p.route('**/api/v1/events?*',async route=>{
      const query=new URL(route.request().url()).searchParams,limit=Number(query.get('limit')||100);
      let result;
      if(query.get('order')==='occurred'){
        const before=Number(query.get('beforeSeq')||0),available=historyRows.filter(e=>!before||e.seq<before),events=available.slice(0,limit);
        historyRequests.push({before,limit});
        result={events,hasMore:available.length>events.length,nextBeforeTime:events.at(-1)?.occurredAt??null,nextBeforeSeq:events.at(-1)?.seq??null};
        if(before&&hold){hold=false;enteredHeld();await new Promise(resolve=>releaseHeld=resolve);}
      }else result={events:query.get('latest')==='1'?historyRows.slice(0,limit).reverse():[]};
      await route.fulfill({status:200,contentType:'application/json',body:JSON.stringify(result)}).catch(()=>{});
    });
    await p.reload({waitUntil:'domcontentloaded'});
    await p.waitForFunction(()=>!document.getElementById('historyLoadAll').disabled,null,{timeout:12000});
    await p.locator('.nav[data-view="inbox"]').click();
    await p.locator('#search').fill('PRIVATE_HISTORY_NEEDLE_1205');
    assert.equal(await p.locator('#inboxItems .message').count(),0,'Unloaded old text is not advertised as searched');
    await p.locator('#historyLoadAll').click();await held;
    await p.locator('#historyStop').click();
    await p.waitForFunction(()=>document.getElementById('historyLoadAll').textContent.includes('继续'),null,{timeout:5000});
    releaseHeld();
    assert.equal(historyRequests.filter(x=>x.before).length,1,'Stop does not fetch further pages');
    await p.locator('#historyLoadAll').click();
    await p.waitForFunction(()=>document.getElementById('historyCoverage').textContent.includes('已加载 1,205'),null,{timeout:15000});
    assert.equal(historyRequests[1].before,historyRequests[2].before,'Resume repeats only the uncommitted page');
    assert.ok(historyRequests.every(x=>x.limit<=500),'Every history request stays below the Relay limit');
    assert.equal(await p.locator('#historyLoadAll').isDisabled(),true);
    assert.equal(await p.locator('#inboxItems .message').count(),1,'The oldest encrypted record becomes searchable');
    await p.locator('#inboxItems .message').click();
    assert.match(await p.locator('#conversationMessages').textContent(),/PRIVATE_HISTORY_NEEDLE_1205/);
    const persisted=await p.evaluate(()=>Object.values(localStorage).concat(Object.values(sessionStorage)).join('\n'));
    assert.ok(!persisted.includes('PRIVATE_HISTORY_NEEDLE_1205'),'Search and SMS plaintext never enter browser storage');
    await p.locator('.history-details summary').click();
    assert.match(await p.locator('#historyNodeCoverage').textContent(),/尚未上传或尚未扫描/);
    await p.locator('.history-details summary').click();
    await p.setViewportSize({width:375,height:844});await p.locator('#backConversation').click();
    const historyLayout=await p.evaluate(()=>({width:document.documentElement.scrollWidth,
      actions:document.querySelector('.history-actions').getBoundingClientRect().right,
      list:document.querySelector('.sms-sidebar').getBoundingClientRect().height}));
    assert.ok(historyLayout.width<=376&&historyLayout.actions<=376,'History controls must fit a phone viewport');
    assert.ok(historyLayout.list>=200,'History controls leave a useful inbox on mobile');
    await p.screenshot({path:'ui-snapshots/simhub-history-mobile.png',fullPage:true});
    await p.setViewportSize({width:1120,height:800});
    await p.unroute('**/api/v1/events?*');await p.unroute('**/api/v1/devices');
    await p.reload({waitUntil:'domcontentloaded'});
    await p.waitForFunction(()=>!document.getElementById('appContent').hidden,null,{timeout:12000});
    assert.equal(await p.locator('#search').inputValue(),'','Reload does not persist the plaintext search query');
    assert.equal(await p.locator('#inboxItems .message').count(),0,'History cache does not persist between page loads');
  }
  // Exercise the real ES-module application through a synthetic Relay API
  // response, not inaccessible module-local browser variables. The final item
  // has an old provider timestamp but a newer Relay sequence.
  const synthetic=Array.from({length:32},(_,i)=>({
    deviceId:"synthetic-node",eventId:"synthetic-event-"+i,
    kind:"sms.history",seq:50000+i,
    occurredAt:i===31?100:1790000000+i,
    subscriptionId:"-1",hasOtp:false,
    ciphertext:{v:2,kid:"synthetic-wrong-key",iv:"AA",ct:"AA"}
  }));
  await p.route("**/api/v1/events?since=*",route=>route.fulfill({
    status:200,contentType:"application/json",
    body:JSON.stringify({events:synthetic})
  }));
  await p.locator("#refreshBtn").click();
  await p.waitForFunction(()=>document.getElementById("decryptNotice").textContent.includes("32"),null,{timeout:15000});
  assert.equal(await p.locator("#decryptNotice").isVisible(),true);
  const warning=await p.locator("#decryptNotice").textContent();
  assert.ok(!warning.includes("synthetic-wrong-key"),"Do not display ciphertext key material");
  await p.unroute("**/api/v1/events?since=*");
  // Use synthetic secrets only: test that hidden DOM, fields, links and even
  // diagnostic dialogs are destroyed when locking one of two active tabs.
  await p.evaluate(()=>{
    document.getElementById("inboxList").innerHTML='<div>PRIVATE_SMS_TEST_MARKER</div>';
    document.getElementById("deviceList").innerHTML='<div>PRIVATE_SIM_TEST_MARKER</div>';
    document.getElementById("conversationMessages").textContent='PRIVATE_THREAD_TEST_MARKER';
    document.getElementById("sendBody").value="PRIVATE_DRAFT_TEST_MARKER";
    document.getElementById("replyBody").value="PRIVATE_REPLY_TEST_MARKER";
    document.getElementById("recoveryKey").value="PRIVATE_KEY_TEST_MARKER";
    document.getElementById("enrollLink").value="PRIVATE_BOOTSTRAP_TEST_MARKER";
    document.getElementById("openEnroll").href="simhub://enroll?token=PRIVATE_LINK_TEST_MARKER";
    document.getElementById("enrollResult").hidden=false;
    document.getElementById("diagnosticsDialog").showModal();
    document.getElementById("diagnosticsOutput").textContent="PRIVATE_DIAG_TEST_MARKER";
  });
  // Programmatic click models the idle-expiry path even while a modal is open:
  // a pointer click cannot reach controls behind an active <dialog>.
  await p.evaluate(()=>document.getElementById("lockBtn").click());
  const leak=await p.evaluate(()=>{
    const ids=['inboxList','deviceList','conversationMessages','diagnosticsOutput','enrollLink','sendBody','replyBody','recoveryKey','historyCoverage','historyExplanation','historyNodeCoverage'];
    return {fields:ids.map(id=>{const el=document.getElementById(id);return {id,content:el.value??el.textContent??'',html:el.innerHTML}}),
      link:document.getElementById("openEnroll").getAttribute('href'),
      dialog:document.getElementById("diagnosticsDialog").open,
      appHidden:document.getElementById("appContent").hidden,
      sessionSnapshot:sessionStorage.getItem("simhub_session_vault_v1")};
  });
  assert.ok(leak.appHidden,"Locked Vault must hide app");
  assert.equal(leak.link,null,"Pairing href must be destroyed");
  assert.equal(leak.dialog,false,"Sensitive diagnostics dialog must close");
  assert.equal(leak.sessionSnapshot,null,"Local tab recovery must be invalidated");
  assert.ok(leak.fields.every(f=>!f.content&&!f.html),`Sensitive DOM not purged: ${JSON.stringify(leak.fields)}`);
  await sibling.waitForFunction(()=>document.getElementById("appContent").hidden,null,{timeout:12000});
  await p.reload({waitUntil:"domcontentloaded"});
  assert.equal(await p.locator("#appContent").isVisible(),false,"Manual lock must invalidate tab recovery");
  await sibling.close();
  await c.close();
  console.log("PASS: UI breakpoints, light/dark, dialog spacing and SMS new-compose");
} catch(error){
  console.error('UI-RELAY-TAIL',serverOutput.slice(-4000));throw error;
} finally {
  if(browser)await browser.close();
  server.kill("SIGTERM");
  await rm(tmp,{recursive:true,force:true});
}
