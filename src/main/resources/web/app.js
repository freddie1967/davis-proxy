"use strict";
const $=id=>document.getElementById(id);
const num=n=>Number(n).toLocaleString();
const stamp=s=>s?s.replace(/\.\d+(?=Z$)/,"").replace("T"," ").replace("Z"," UTC"):"—";
const age=n=>n<0?"—":(n/1000).toFixed(1)+" s";
const samples=[];
let previous=null, revision=null, configLoaded=false;
const groups=[
  ["Serial connection",[
    ["serial.port","Serial device","text","Linux /dev/ttyUSB0 or Windows COM3"],
    ["serial.baud","Baud rate","number",1200,19200],
    ["station.loop2","LOOP2 support","bool"],
    ["station.loop-batch","Physical LOOP1 batch","number",1,20]]],
  ["Client connections",[
    ["tcp.bind","TCP bind address","text","Private LAN IP or loopback"],
    ["tcp.port","TCP port","number",1,65535],
    ["tcp.max-clients","Maximum clients","number",1,5],
    ["tcp.packet-interval-ms","Client delivery interval (ms)","number",1000,5000],
    ["cache.loop1-max-age-seconds","Maximum LOOP1 age (s)","number",3,30],
    ["cache.loop2-max-age-seconds","Maximum LOOP2 age (s)","number",5,120]]],
  ["Logger archive",[
    ["archive.enabled","Read logger archive","bool"],
    ["archive.refresh-seconds","Fallback refresh (s)","number",30,3600],
    ["archive.cache.enabled","Persist archive to disk","bool"]]],
  ["Console clock",[
    ["clock.sync.enabled","Automatic clock synchronisation","bool"],
    ["clock.sync.time","Daily check time","text","HH:mm"],
    ["clock.sync.zone","Console timezone","text","UTC, Europe/London or system"],
    ["clock.sync.threshold-seconds","Adjustment threshold (s)","number",5,3600]]]
];
function set(id,v){$(id).textContent=v}
async function api(path,options){
  const r=await fetch(path,options);
  if(!r.ok)throw new Error((await r.text()).slice(0,300));
  return r.json();
}
function graph(){
  const canvas=$("activity"),c=canvas.getContext("2d"),w=canvas.width,h=canvas.height;
  c.clearRect(0,0,w,h);const left=44,right=w-10,top=14,bottom=h-26;
  const max=Math.max(4,...samples.flatMap(p=>[p.physical,p.client]));
  c.font="12px system-ui";c.fillStyle="#617481";c.strokeStyle="#dce6eb";c.lineWidth=1;
  for(let i=0;i<=4;i++){const y=bottom-(bottom-top)*i/4;c.beginPath();c.moveTo(left,y);c.lineTo(right,y);c.stroke();c.fillText((max*i/4).toFixed(1),5,y+4)}
  const now=Date.now();
  for(const [key,color] of [["physical","#d3993d"],["client","#167987"]]){
    c.beginPath();c.strokeStyle=color;c.lineWidth=3;let first=true;
    for(const p of samples){
      const x=right-(right-left)*(now-p.time)/60000,y=bottom-(bottom-top)*p[key]/max;
      if(first){c.moveTo(x,y);first=false}else c.lineTo(x,y);
    }
    c.stroke();
  }
}
function render(s){
  set("version","Version "+s.version);set("footer-version",s.version);
  const status=$("connection");status.className="status "+(s.ready?"ok":s.connected?"":"bad");
  status.lastElementChild.textContent=s.ready?"Station ready":s.connected?"Synchronising":"Station offline";
  set("station",s.ready?"Online":s.connected?"Initialising":"Offline");set("serial-port",s.serialPort);
  set("clients",s.activeClients+" / "+s.maxClients);set("tcp-port","TCP port "+s.tcpPort);
  set("archive-count",num(s.archiveCount));set("archive-status",!s.archiveEnabled?"Archive disabled":s.archiveAvailable?"Verified cache":"Synchronising / unavailable");
  set("loop1-age",age(s.loop1AgeMs));set("loop2-age","LOOP2: "+age(s.loop2AgeMs));
  set("pointer",s.nextRecord<0?"—":num(s.nextRecord));$("marker").hidden=s.nextRecord<0;
  // CSS custom style via DOM is permitted by the page's style policy; the marker is a physical index.
  $("marker").style.transform="rotate("+(s.nextRecord/s.archiveCapacity*360)+"deg)";
  $("ring").setAttribute("aria-label","Next logger record "+(s.nextRecord<0?"unknown":s.nextRecord));
  set("logger-interval",s.loggerInterval>0?s.loggerInterval+" min interval":"Interval unknown");
  set("capacity-label",num(s.archiveCount)+" / "+num(s.archiveCapacity));
  $("capacity").max=s.archiveCapacity;$("capacity").value=s.archiveCount;
  set("oldest",stamp(s.oldest));set("newest",stamp(s.newest));set("refresh",stamp(s.lastArchiveRefresh));
  set("physical1",num(s.physicalLoop1));set("physical2",num(s.physicalLoop2));
  set("sent1",num(s.sentLoop1));set("sent2",num(s.sentLoop2));set("transfers",num(s.archiveRequests));
  const sec=Math.max(0,Math.floor((Date.now()-Date.parse(s.started))/1000));
  set("uptime","Uptime "+Math.floor(sec/3600)+"h "+Math.floor(sec%3600/60)+"m");
  const now=Date.now(), physical=s.physicalLoop1+s.physicalLoop2,client=s.sentLoop1+s.sentLoop2;
  if(previous&&previous.started===s.started&&now-previous.time<8000){
    const factor=2000/(now-previous.time);
    samples.push({time:now,physical:Math.max(0,(physical-previous.physical)*factor),client:Math.max(0,(client-previous.client)*factor)});
  }else samples.length=0;
  previous={time:now,physical,client,started:s.started};
  while(samples.length&&now-samples[0].time>60000)samples.shift();
  graph();set("last-update","Updated "+new Date().toLocaleTimeString());
}
async function poll(){
  try{render(await api("/api/status"))}
  catch{const st=$("connection");st.className="status bad";st.lastElementChild.textContent="Dashboard unavailable";set("last-update","Status refresh failed");previous=null}
  finally{setTimeout(poll,2000)}
}
function message(text,type=""){const node=$("config-message");node.textContent=text;node.className="notice "+type}
async function loadConfig(){
  $("save").disabled=true;
  try{
    const s=await api("/api/config");revision=s.revision;const fields=$("fields");fields.replaceChildren();
    for(const [group,items] of groups){
      const panel=document.createElement("fieldset"),legend=document.createElement("legend");legend.textContent=group;panel.append(legend);
      for(const [key,title,type,a,b] of items){
        const row=document.createElement("div");row.className="field";
        const label=document.createElement("label");label.htmlFor=key;label.textContent=title;
        const desc=document.createElement("small");desc.textContent=key;label.append(desc);
        const control=document.createElement(type==="bool"?"select":"input");control.id=key;control.name=key;control.disabled=!s.editable;
        if(type==="bool"){for(const [value,name] of [["true","Enabled"],["false","Disabled"]]){const o=document.createElement("option");o.value=value;o.textContent=name;control.append(o)}control.value=s.fields[key].trim().toLowerCase()}
        else{control.type=type;control.required=true;control.value=s.fields[key];if(type==="number"){control.min=a;control.max=b;control.step=1}else{control.maxLength=1024;control.placeholder=a||""}}
        row.append(label,control);panel.append(row);
      }
      fields.append(panel);
    }
    $("save").disabled=!s.editable;configLoaded=true;
    message(s.editable?"Configuration editing enabled. Save changes, then manually restart the proxy when convenient.":"Read-only mode. Enable web.edit-enabled in the properties file and restart to allow edits.");
  }catch(e){message(e.message,"error")}
}
document.querySelectorAll(".tab").forEach(tab=>tab.addEventListener("click",()=>{
  document.querySelectorAll(".tab").forEach(t=>{t.classList.toggle("selected",t===tab);t.setAttribute("aria-selected",String(t===tab))});
  for(const id of ["overview","settings"])$(id).hidden=tab.dataset.page!==id;
  if(tab.dataset.page==="settings"&&!configLoaded)loadConfig();
}));
$("reload").addEventListener("click",()=>{if(confirm("Reload from disk and discard unsaved edits?"))loadConfig()});
$("config-form").addEventListener("submit",async e=>{
  e.preventDefault();if(!confirm("Save settings for the next restart? The running proxy will remain unchanged."))return;
  $("save").disabled=true;
  try{
    const data=new URLSearchParams(new FormData(e.currentTarget));data.set("revision",revision);
    const s=await api("/api/config",{method:"POST",headers:{"X-Davis-Config":"1","Content-Type":"application/x-www-form-urlencoded"},body:data});
    revision=s.revision;message("Saved successfully. Restart the proxy manually when ready to apply the new settings.","success");
  }catch(err){message(err.message,"error")}finally{$("save").disabled=false}
});
poll();
