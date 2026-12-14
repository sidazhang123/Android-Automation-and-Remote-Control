// 自动化面板只与协调服务交换已授权的任务和报告，所有显示内容均为纯文本。
import {deviceAvailability} from "./pairing.mjs?v=availability-1";

const $ = id => document.getElementById("automation-"+id);
const states = {queued:"排队中",running:"执行中",success:"已完成",failed:"失败",cancelled:"已停止",skipped:"已跳过",interrupted:"已中断"};
const sources = {web:"网页启动",phone:"手机启动",boot:"开机",daily:"每日定时",after:"跟随流程"};
const format = new Intl.DateTimeFormat("zh-CN",{month:"2-digit",day:"2-digit",hour:"2-digit",minute:"2-digit",second:"2-digit",hourCycle:"h23"});
const time = ms => Number.isFinite(ms)?format.format(ms):"—";
const state = e => (states[e.state]||"未知")+(e.state==="running"&&e.progress>=0?" "+e.progress+"%":"");
const name = (data,id) => data.modules?.find(m=>m.id===id)?.name||id;
const running = data => data.enabled && data.runs?.find(r=>r.state==="running");
const finished = new Set(["success","failed","cancelled","skipped","interrupted"]);
const element = (tag,text,cls="") => {
  const node=document.createElement(tag);
  node.textContent=text;
  node.className=cls;
  return node;
};

// 当设备状态过期或手机不在线时，保留只读的历史记录入口。
export function canStartAutomation(device, enabled, stale) {
  return Boolean(device && enabled && !stale && deviceAvailability(device)!=="offline");
}

// 只计算手机实际执行的时间。跳过、排队或缺少开始事件时不估算耗时。
function runMeta(run) {
  const source=sources[run.source]||"自动化";
  if(!finished.has(run.state)||!(run.startAt>0)||run.at<run.startAt)return source;
  const seconds=Math.round((run.at-run.startAt)/1000);
  return source+" · 耗时 "+(seconds<1?"不足 1 秒":seconds<60?seconds+" 秒":
    Math.floor(seconds/60)+" 分 "+(seconds%60)+" 秒");
}

// 仅回填终态。摘要按 Unicode 字符截短，事件序列与图片只在进入该次日志后读取。
export function activityResults(d, snapshot) {
  return (snapshot.runs||[]).filter(r=>finished.has(r.state)&&r.runId&&Number.isFinite(r.at)).map(r=>{
    const text=Array.from((r.text||"").replace(/\s+/gu," ").trim());
    return {runId:r.runId, at:r.at, title:name(snapshot,r.moduleId), state:r.state, status:states[r.state],
      message:text.length>90?text.slice(0,90).join("")+"…":text.join(""),
      meta:(d.name||d.id)+" · "+runMeta(r)};
  });
}

// 为弹窗和视频监视使用独立刷新代次，防止切换设备后旧结果覆盖新状态。
export function setupAutomation({request,appBase,log,current,device,stale}) {
  const panel=$("panel"), viewer=$("image"), select=$("module");
  let selected=null, data={}, runId="", version=0, watchVersion=0, liveRun="", liveDevice="";
  let panelTimer,liveTimer,hideTimer,messageTimer,lastList="",lastEvents="",lastOrder="",lastModules="";
  const sending=new Set();
  const pendingResults=new Map();
  let resultVersion=0;
  const query = id => "api/automation?deviceId="+encodeURIComponent(id);
  const message = text => {
    clearTimeout(messageTimer);
    $("message").textContent=text;
    messageTimer=setTimeout(()=>{$("message").textContent="";},3500);
  };

  // 点击摘要时以最新配对列表查找设备，使用该条记录的运行编号直达详情。
  function openRun(id,run,title) {
    const d=device(id);
    if(d)open(d,run,title);
  }
  // 停止使用授权已失效的内容，包括打开的查看器和尚未返回的摘要请求。
  function forget(id) {
    pendingResults.delete(id);
    log.syncResults(id,[],openRun);
    if(selected?.id===id){
      panel.close();
      clear();
    }
  }
  // 沿用设备列表的刷新节奏，每次最多并发两个概览。隐藏页面或远控期间不拉取全量历史。
  function refreshResults(items) {
    const generation=++resultVersion;
    const ids=new Set(items.map(d=>d.id));
    log.retainDevices(ids);
    for(const id of pendingResults.keys())if(!ids.has(id))pendingResults.delete(id);
    if(selected&&!ids.has(selected.id))forget(selected.id);
    let index=0;
    // 每个设备只允许最近的请求写入；网络错误不清除已展示的有效摘要。
    async function next() {
      while(index<items.length&&generation===resultVersion&&!document.hidden&&!current()){
        const d=items[index++];
        if(selected?.id===d.id||pendingResults.has(d.id))continue;
        pendingResults.set(d.id,generation);
        try {
          const snapshot=await request(query(d.id));
          if(pendingResults.get(d.id)===generation&&device(d.id))
            log.syncResults(d.id,activityResults(device(d.id),snapshot),openRun);
        } catch(error) {
          if(pendingResults.get(d.id)===generation&&[401,403].includes(error.status))forget(d.id);
        } finally {
          if(pendingResults.get(d.id)===generation)pendingResults.delete(d.id);
        }
      }
    }
    void next();void next();
  }

  // 创建指定任务的操作按钮，不接收任意脚本。
  function action(label,payload,cls="") {
    const button=element("button",label,cls);
    button.type="button";
    button.onclick=()=>send(selected,payload,button);
    return button;
  }
  // 连续点击去重，停止命令绑定运行编号。
  async function send(d,payload,button) {
    if(!d)return;
    const key=[d.id,payload.action,payload.moduleId,payload.runId,payload.commandId].join("/");
    if(sending.has(key))return;
    sending.add(key);
    button.disabled=true;
    const inPanel=()=>panel.open && selected?.id===d.id;
    try {
      await request("api/automation/commands",{...payload,id:crypto.randomUUID(),deviceId:d.id});
      if(inPanel())message({start:"已提交启动请求。",stop:"已提交停止请求。",cancel:"已撤销待领取的任务。"}[payload.action]);
      if(button===$("stop")&&liveRun===payload.runId)button.textContent="停止中…";
    } catch(error) {
      if(inPanel())message(error.message);
      if(button===$("stop")&&liveRun===payload.runId)$("caption").textContent=error.message;
    } finally {
      sending.delete(key);
      button.disabled=false;
      if(inPanel())reload();
    }
  }
  // 设备状态可能在弹窗存续期间变化，每次刷新重新核对。
  function updateLaunch() {
    const d=selected && device(selected.id);
    const active=Boolean(data.enabled && select.value);
    select.disabled=!active;
    $("start").disabled=!canStartAutomation(d,active,stale()) || sending.has([selected?.id,"start",select.value,"",""].join("/"));
    $("description").textContent=data.modules?.find(m=>m.id===select.value)?.description||"";
    $("hint").textContent=!d || stale() ? "暂时无法确认设备状态。" :
      deviceAvailability(d)==="offline" ? "手机离线，可查看已上报的记录。" :
      !active ? "请在手机上启用自动化，并等待模块列表同步。" :
      deviceAvailability(d)==="wakeable" ? "手机下一轮检查时领取，最长等待 30 分钟。手动启动只执行所选流程。" :
        "只执行所选流程。自动化与人工远控可以同时操作手机。";
  }
  // 概览只显示元数据，刷新保留未变化的列表和选择项。
  function render(snapshot) {
    data=snapshot;
    log.syncResults(selected.id,activityResults(selected,snapshot),openRun);
    const modules=JSON.stringify(data.modules);
    if(lastModules!==modules){
      lastModules=modules;
      const before=select.value;
      select.replaceChildren(...(data.modules||[]).map(m=>new Option(m.name,m.id)));
      if([...select.options].some(o=>o.value===before))select.value=before;
    }
    updateLaunch();
    const reachable=canStartAutomation(device(selected.id),data.enabled,stale());
    const now=reachable && running(data);
    const order=JSON.stringify([runId,data.commands,now,modules,reachable]);
    if(lastOrder!==order) {
      lastOrder=order;
      const rows=[];
      // 详情页只允许操作当前查看的实例，避免查看旧日志时误停其他运行。
      if(now&&(!runId||now.runId===runId)){
        const item=element("div","","automation-order");
        item.append(element("span",name(data,now.moduleId)+" · "+state(now)),
          action("停止自动化",{action:"stop",runId:now.runId},"automation-danger"));
        rows.push(item);
      }
      for(const cmd of data.commands||[]) {
        if(runId&&cmd.runId!==runId)continue;
        const item=element("div","","automation-order");
        const status=cmd.action==="stop"?"正在停止":cmd.claimed?"手机已领取":"等待领取";
        item.append(element("span",name(data,cmd.moduleId)+" · "+status));
        if(reachable && !cmd.claimed&&cmd.action==="start")item.append(action("撤销",{action:"cancel",commandId:cmd.id}));
        if(reachable && cmd.claimed&&cmd.action==="start"&&now?.runId!==cmd.runId)
          item.append(action("停止自动化",{action:"stop",runId:cmd.runId}));
        rows.push(item);
      }
      $("orders").replaceChildren(...rows);
    }
    const list=JSON.stringify([data.runs,modules,reachable]);
    if(list===lastList)return;
    lastList=list;
    const rows=[];
    for(const r of data.runs||[]){
      const row=element("button","","automation-run");
      row.type="button";
      const title=element("strong",name(data,r.moduleId));
      const historical=!reachable && ["queued","running"].includes(r.state);
      const badge=element("span",(historical?"最后上报 · ":"")+state(r),"automation-badge");
      badge.dataset.state=r.state;
      const meta=element("small",(sources[r.source]||"任务")+" · "+time(r.startAt||r.at));
      row.append(title,badge,meta,element("span",r.text||"","automation-summary"));
      row.onclick=()=>showRun(r.runId,title.textContent);
      rows.push(row);
    }
    $("runs").replaceChildren(...(rows.length?rows:[element("p","暂无运行记录","note")]));
  }

  // 同一详情页服务于历史列表与活动日志。进入时先清空上一条，避免短暂展示错误的报告。
  function showRun(id,title) {
    runId=id;lastEvents="";
    $("events").replaceChildren(element("li","正在读取日志…"));
    $("name").textContent=title;
    $("meta").textContent="";
    $("history").hidden=$("launch").hidden=true;
    $("detail").hidden=false;
    panel.querySelector(".automation-body").scrollTop=0;
    $("name").focus({preventScroll:true});
    reload();
  }

  // 根据同源图片编号按需加载，展示时由服务器再次验证授权。
  function renderEvents(events) {
    const signature=JSON.stringify(events);
    if(lastEvents===signature)return;
    lastEvents=signature;
    const rows=events.map(e=>{
      const li=element("li","");
      li.append(element("small",time(e.at)+" · "+state(e)),element("p",e.text||""));
      if(e.imageId){
        const img=document.createElement("img");
        img.alt="查看流程上报图片";img.loading="lazy";
        img.src=new URL("api/automation/images/"+encodeURIComponent(e.imageId),appBase).href;
        const button=element("button","","automation-preview");
        button.type="button";button.append(img);
        button.onclick=()=>{viewer.querySelector("img").src=img.src;viewer.showModal();};
        li.append(button);
      }
      return li;
    });
    $("events").replaceChildren(...(rows.length?rows:[element("li","记录已过期或暂无报告")]));
  }
  // 仅在面板可见时查询。授权失效立即清空已加载图文。
  async function load(v) {
    if(v!==version||!panel.open||!selected)return;
    const id=selected.id;
    try {
      if(document.hidden)return;
      const snapshot=await request(query(id));
      if(v!==version||!panel.open)return;
      render(snapshot);
      if(runId) {
        const run=snapshot.runs?.find(r=>r.runId===runId);
        $("meta").textContent=run?[state(run),runMeta(run),time(run.at)].join(" · "):"";
        const detail=await request(query(id)+"&runId="+encodeURIComponent(runId));
        if(v===version)renderEvents(detail.events||[]);
      }
    } catch(error) {
      if(v!==version)return;
      if([401,403].includes(error.status)){forget(id);return;}
      $("start").disabled=true;
      message(error.message);
    } finally {
      if(v===version&&panel.open)panelTimer=setTimeout(()=>load(v),running(data)||data.commands?.length?1500:5000);
    }
  }
  // 主动操作提升刷新代次，避免旧请求覆盖新结果。
  function reload(){clearTimeout(panelTimer);void load(++version);}
  // 关闭时清理携带历史信息的节点。
  function clear() {
    version++;clearTimeout(panelTimer);clearTimeout(messageTimer);
    viewer.close();viewer.querySelector("img").removeAttribute("src");
    for(const id of ["orders","runs","events","module","name","meta","description","device","hint","message"])$(id).replaceChildren();
    $("history").hidden=$("launch").hidden=false;$("detail").hidden=true;select.disabled=true;$("start").disabled=true;
    selected=null;data={};runId=lastList=lastEvents=lastOrder=lastModules="";
  }
  // 设备行、活动日志和远控工具入口复用同一弹窗。
  function open(d,run="",title="") {
    if(!d)return;
    pendingResults.delete(d.id);
    clear();selected=d;$("device").textContent=d.name||d.id;
    $("hint").textContent="正在同步手机状态…";
    panel.showModal();
    if(run)showRun(run,title);else reload();
  }
  // 远控会话只拉取精简状态。开始和结束提示独立于系统 Toast 能否被录入。
  function watch(d) {
    const v=++watchVersion;
    clearTimeout(liveTimer);clearTimeout(hideTimer);
    liveRun="";liveDevice=d?.id||"";$("live").hidden=true;
    if(!d)return;
    const since=Date.now();
    let terminal="";
    async function tick(){
      if(v!==watchVersion)return;
      try {
        if(document.hidden)return;
        const snapshot=await request(query(d.id)+"&live=1");
        if(v!==watchVersion)return;
        const r=running(snapshot);
        const end=snapshot.runs?.find(e=>!["queued","running"].includes(e.state));
        if(r){
          clearTimeout(hideTimer);
          if(liveRun!==r.runId)$("stop").textContent="停止自动化";
          liveRun=r.runId;$("live").hidden=false;$("stop").hidden=false;
          $("caption").textContent=name(snapshot,r.moduleId)+" · "+state(r);
        } else if(liveRun || (end && end.at>=since && end.runId!==terminal)){
          terminal=end?.runId||"";liveRun="";$("stop").hidden=true;$("live").hidden=false;
          $("caption").textContent=end?name(snapshot,end.moduleId)+" · "+state(end):"自动化已结束";
          hideTimer=setTimeout(()=>{$("live").hidden=true;},3000);
        }
      } catch(error){
        if(v===watchVersion && [401,403,404].includes(error.status)){forget(d.id);watch(null);return;}
      } finally {
        if(v===watchVersion)liveTimer=setTimeout(tick,1500);
      }
    }
    void tick();
  }
  $("stop").onclick=()=>{const d=current();if(d?.id===liveDevice&&liveRun)void send(d,{action:"stop",runId:liveRun},$("stop"));};
  $("start").onclick=()=>void send(selected,{action:"start",moduleId:select.value},$("start"));
  $("open").onclick=()=>open(current());
  $("back").onclick=()=>{
    runId="";$("detail").hidden=true;$("history").hidden=$("launch").hidden=false;
    $("events").replaceChildren();$("runs").querySelector("button")?.focus();reload();
  };
  $("close").onclick=()=>panel.close();
  $("image-close").onclick=()=>viewer.close();
  viewer.onclose=()=>viewer.querySelector("img").removeAttribute("src");
  panel.onclose=()=>{if(!panel.open&&selected)clear();};
  select.onchange=updateLaunch;
  document.addEventListener("visibilitychange",()=>{if(!document.hidden&&panel.open)reload();});
  return {open,watch,refreshResults};
}
