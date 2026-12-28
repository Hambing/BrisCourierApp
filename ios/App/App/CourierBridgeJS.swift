// CourierBridgeJS.swift —— 注入脚夫页的原生桥 JS（与 Android 侧同一套契约）
// 页面加载完成（documentEnd）后由 CourierNativeHost 以 WKUserScript 注入，仅作用于 https 且路径以 /brisstore/courier 开头的页面。
//  - shim：window.BrisNativeScan / BrisNativeTts / BrisNativeCamera / BrisNativeNav / BrisNativeQueue → webkit.messageHandlers.brisNative.postMessage
//  - 扫码桥：与 android MainActivity.NATIVE_SCAN_BRIDGE_JS 同逻辑
//  - 增强桥：与 android MainActivity.NATIVE_ENHANCE_JS 同逻辑（TTS / 离线队列 / 相机 / 导航快照）
//  - 状态上报：state.report（字段同 JS_COLLECT_STATE）+ page.loaded

import Foundation

enum CourierBridgeJS {

    /// 页面桥（shim + 扫码桥 + 增强桥 + 状态上报 + page.loaded）
    static let pageBridge: String = #"""
(function(){
try{
if(location.protocol!=='https:')return;
if(location.pathname.indexOf('/brisstore/courier')!==0)return;
if(window.__brisIosPageBridgeInstalled)return;

// ---------- 原生桥 shim（postMessage → WKScriptMessageHandler "brisNative"） ----------
try{
var post=function(name,payload){try{var m={name:name};if(payload){for(var k in payload){if(Object.prototype.hasOwnProperty.call(payload,k))m[k]=payload[k];}}window.webkit.messageHandlers.brisNative.postMessage(m);}catch(e){}};
window.__brisIosPost=post;
window.BrisNativeScan={startScan:function(){post('scan.start',{});}};
window.BrisNativeTts={speak:function(t,l,r,v,id){post('tts.speak',{text:String(t==null?'':t),lang:String(l==null?'':l),rate:Number(r)||1,volume:v==null?1:Number(v),id:Number(id)||0});},stop:function(){post('tts.stop',{});}};
window.BrisNativeCamera={capture:function(mode){post('camera.capture',{mode:String(mode||'photo')});}};
window.BrisNativeNav={syncState:function(json){post('nav.syncState',{json:String(json||'')});}};
window.BrisNativeQueue={enqueue:function(origin,path,body){post('queue.enqueue',{origin:String(origin||''),path:String(path||''),body:String(body||'')});}};
window.BrisNativeApp={openExternal:function(url){post('app.openExternal',{url:String(url||'')});}};
window.__brisIosPageBridgeInstalled=true;
}catch(e){}

// ---------- 扫码桥（与 Android NATIVE_SCAN_BRIDGE_JS 同逻辑） ----------
try{
(function(){try{
var n=window.BrisNativeScan;
if(!n||typeof n.startScan!=='function')return 'no-native';
if(typeof window.openScanModal!=='function'||typeof window.processScannedCode!=='function')return 'no-page';
if(window.__brisNativeScanInstalled)return 'installed';
window.__brisNativeScanInstalled=true;
window.__brisOrigOpenScanModal=window.openScanModal;
var pending=null;
window.__brisNativeScanCallback=function(ok,code,reason){var r=pending;pending=null;if(r)r({ok:!!ok,code:code||'',reason:reason||''});};
function req(){return new Promise(function(resolve){pending=resolve;try{n.startScan();}catch(e){pending=null;resolve({ok:false,code:'',reason:'error'});}});}
function sleep(ms){return new Promise(function(r){setTimeout(r,ms);});}
window.openScanModal=function(){
if(window.__brisNativeScanRunning)return;
window.__brisNativeScanRunning=true;
(async function(){
var pickedAny=false,fallback=false;
try{
try{scanSessionPicked=new Set();scanLastText='';scanLastAt=0;scanPickLock=false;}catch(e){}
try{scanVoiceStop();scanVoiceWarmup();}catch(e){}
while(true){
var res=await req();
if(!res.ok){if(res.reason==='denied'||res.reason==='error'||res.reason==='unavailable')fallback=true;break;}
var before=scanSessionPicked.size;
try{await processScannedCode(res.code,false);}catch(e){}
var after=scanSessionPicked.size;
var el=document.getElementById('scanResult');
var msg=el?String(el.textContent||'').trim():'';
if(after>before){pickedAny=true;try{toast(msg||res.code);}catch(e){}await sleep(900);continue;}
try{window.alert(msg||('扫码未完成：'+res.code));}catch(e){}
break;
}
}catch(e){try{window.alert('扫码异常：'+((e&&e.message)||e));}catch(_){}
}finally{window.__brisNativeScanRunning=false;}
if(fallback){try{return window.__brisOrigOpenScanModal.call(window);}catch(e){}return;}
if(pickedAny){
try{await loadAll();renderApp();lastTaskSnapshot=taskSnapshot();scheduleRefresh();}catch(e){}
try{toast(rt('本次已扫 '+scanSessionPicked.size+' 包','本次已掃 '+scanSessionPicked.size+' 包','Scanned '+scanSessionPicked.size+' package(s)'));}catch(e){}
}
})();
};
return 'ok';
}catch(e){return 'err';}})();
}catch(e){}

// ---------- 增强桥（与 Android NATIVE_ENHANCE_JS 同逻辑） ----------
try{
(function(){try{
if(window.__brisNativeEnhanceV1)return 'installed';
window.__brisNativeEnhanceV1=true;
var out=[];
// P2: TTS（不依赖 WKWebView 自带 speechSynthesis 对象）
try{
if(window.BrisNativeTts&&typeof window.BrisNativeTts.speak==='function'){
var synth=window.speechSynthesis;
if(!synth){try{synth={};window.speechSynthesis=synth;}catch(e){synth=null;}}
if(synth){
var pending={},seq=0;
window.__brisTtsFinish=function(id,ok){var u=pending[id];if(!u)return;delete pending[id];try{
var ev={type:ok?'end':'error',utterance:u};
if(typeof u.onend==='function'&&ok)u.onend(ev);
if(typeof u.onerror==='function'&&!ok)u.onerror(ev);
if(typeof u.dispatchEvent==='function'){try{u.dispatchEvent(new Event(ok?'end':'error'));}catch(e){}}
}catch(e){}};
try{synth.getVoices=function(){return [];};}catch(e){}
try{synth.speak=function(u){if(!u)return;var id=++seq;pending[id]=u;try{
if(typeof u.onstart==='function'){try{u.onstart({type:'start',utterance:u});}catch(e){}}
window.BrisNativeTts.speak(String(u.text||''),String(u.lang||''),Number(u.rate)||1,u.volume==null?1:Number(u.volume),id);
}catch(e){try{delete pending[id];if(typeof u.onerror==='function')u.onerror({type:'error',error:'native-error',utterance:u});}catch(_){}}};}catch(e){}
try{synth.cancel=function(){pending={};try{window.BrisNativeTts.stop();}catch(e){}};}catch(e){}
try{Object.defineProperty(synth,'speaking',{get:function(){return false;},configurable:true});}catch(e){}
try{Object.defineProperty(synth,'pending',{get:function(){return false;},configurable:true});}catch(e){}
out.push('tts');
}
}
}catch(e){}
// P5: fetch 镜像到原生离线队列
try{
if(window.BrisNativeQueue&&typeof window.BrisNativeQueue.enqueue==='function'&&!window.__brisFetchWrapped){
window.__brisFetchWrapped=true;
var origFetch=window.fetch.bind(window);
var WRITE_RE=/\/api\/courier\/(order\/undelivered|order\/arrived|session\/heartbeat|location\/track)$/;
var brisMirror=function(u,init){try{
var body=init&&init.body;if(typeof body!=='string'||!body)return;
var abs=new URL(u,location.href);
if(abs.pathname.indexOf('/brisstore/')!==0)return;
if(!WRITE_RE.test(abs.pathname))return;
window.BrisNativeQueue.enqueue(abs.origin,abs.pathname,body);
}catch(e){}};
window.fetch=function(input,init){
var url=(typeof input==='string')?input:((input&&input.url)||'');
var method=String((init&&init.method)||((typeof input!=='string'&&input&&input.method)||'GET')).toUpperCase();
var p=origFetch(input,init);
try{if(method==='POST'&&WRITE_RE.test(url)){p.then(function(r){if(!r||r.status>=500||r.status===408)brisMirror(url,init);},function(){brisMirror(url,init);});}}catch(e){}
return p;};
out.push('queue');
}
}catch(e){}
// P4: 原生相机拍照
try{
if(window.BrisNativeCamera&&typeof window.BrisNativeCamera.capture==='function'){
var camPending=null;
window.__brisNativeCameraCallback=function(ok,dataUrl,reason){var cb=camPending;camPending=null;if(cb)cb({ok:!!ok,dataUrl:dataUrl||'',reason:reason||''});};
var CAP_MODES={selfieFile:'selfie',proofFileCam:'photo',cashProofFileCam:'photo',undeliverPhotoFile:'photo'};
var brisBindCam=function(){
Object.keys(CAP_MODES).forEach(function(elId){
var el=document.getElementById(elId);
if(!el||el.__brisNativeCam)return;
el.__brisNativeCam=true;
var origClick=el.click;
el.click=function(){
var self=el;
camPending=function(res){
if(!res.ok){if(res.reason==='denied'||res.reason==='error'||res.reason==='unavailable'){try{origClick.call(self);}catch(e){}}return;}
try{
var parts=res.dataUrl.split(',');
var mime=(parts[0].match(/data:([^;]+)/)||[])[1]||'image/jpeg';
var bin=atob(parts[1]||'');
var arr=new Uint8Array(bin.length);
for(var i=0;i<bin.length;i++)arr[i]=bin.charCodeAt(i);
var fname=(elId==='selfieFile'?'selfie-':'photo-')+Date.now()+'.jpg';
var file=new File([arr],fname,{type:mime,lastModified:Date.now()});
var dt=new DataTransfer();dt.items.add(file);
try{self.files=dt.files;}catch(e){}
if(!self.files||!self.files.length){try{Object.defineProperty(self,'files',{value:dt.files,configurable:true});}catch(e){}}
self.dispatchEvent(new Event('change',{bubbles:true}));
}catch(e){try{origClick.call(self);}catch(_){}}
};
try{window.BrisNativeCamera.capture(CAP_MODES[elId]);}catch(e){camPending=null;try{origClick.call(el);}catch(_){}}
};
});
};
brisBindCam();
if(!document.getElementById('selfieFile')||!document.getElementById('proofFileCam')||!document.getElementById('cashProofFileCam')||!document.getElementById('undeliverPhotoFile')){
var brisCamTries=0;
var brisCamTimer=setInterval(function(){brisBindCam();if(++brisCamTries>20)clearInterval(brisCamTimer);},500);
}
out.push('camera');
}
}catch(e){}
// P3: 导航快照同步
try{
if(window.BrisNativeNav&&typeof window.BrisNativeNav.syncState==='function'){
var lastNavJson='';
var brisNavSnap=function(){try{
if(typeof navIsNavigating!=='function'||!navIsNavigating())return {active:false};
if(typeof navRoute==='undefined'||!navRoute||typeof navTarget==='undefined'||!navTarget)return {active:false};
var coords=navRoute.coords||[];if(coords.length<2)return {active:false};
var simp=[],lastLa=null,lastLn=null;
for(var i=0;i<coords.length;i++){var c=coords[i];if(!c)continue;var la=Number(c[0]),ln=Number(c[1]);if(!isFinite(la)||!isFinite(ln))continue;
if(i===0||i===coords.length-1||lastLa===null||Math.abs(la-lastLa)>0.0002||Math.abs(ln-lastLn)>0.0002){simp.push([Math.round(la*1e6)/1e6,Math.round(ln*1e6)/1e6]);lastLa=la;lastLn=ln;}}
if(simp.length<2)return {active:false};
var stopAlong=(navRoute.stopAlong||[]).slice();
var steps=[];
(navRoute.legs||[]).forEach(function(leg,li){
var legStart=(li>0&&stopAlong[li-1]!=null)?Number(stopAlong[li-1]):0;
(leg.steps||[]).forEach(function(st){
if(!st||st.type==='arrive')return;
var endAlong=Number(st.endAlong);if(!isFinite(endAlong))return;
var txt='';try{txt=String(navStepDisplayText(st)||'');}catch(e){}
if(!txt)return;
steps.push({along:Math.round(legStart+endAlong),text:txt});
});
});
var stops=[],ss=(navTarget.stops||[]);
for(var k=0;k<ss.length;k++){var s=ss[k];if(!s)continue;
var sla=Number(s.lat!=null?s.lat:s.destLat),sln=Number(s.lng!=null?s.lng:s.destLng);
if(!isFinite(sla)||!isFinite(sln)||(sla===0&&sln===0))continue;
var lb='';try{lb=String(navStopLabel(s)||'');}catch(e){}
stops.push({lat:sla,lng:sln,label:lb});
}
var langOut='zh-CN';try{if(R_LANG==='en')langOut='en-AU';else if(R_LANG==='zh-Hant')langOut='zh-TW';}catch(e){}
var radius=120;try{if(typeof navArriveRadius==='function')radius=Number(navArriveRadius())||120;}catch(e){}
var muted=false;try{muted=!!navMuted;}catch(e){}
return {active:true,muted:muted,lang:langOut,arriveRadius:radius,coords:simp,steps:steps.slice(0,400),stops:stops,stopAlong:(stops.length===stopAlong.length?stopAlong:[])};
}catch(e){return {active:false};}};
var brisNavTick=function(){try{var s=JSON.stringify(brisNavSnap());if(s!==lastNavJson){lastNavJson=s;window.BrisNativeNav.syncState(s);}}catch(e){}};
setInterval(brisNavTick,1500);
try{window.addEventListener('pagehide',function(){try{lastNavJson='';brisNavTick();}catch(e){}});}catch(e){}
brisNavTick();
out.push('nav');
}
}catch(e){}
return out.join(',');
}catch(e){return 'err';}})();
}catch(e){}

// ---------- 页面状态上报（退后台守护启动用，字段同 JS_COLLECT_STATE） ----------
try{
(function(){
var report=function(){try{
var out={locShare:false,rider:'',assigned:[],lang:'zh-CN',nav:false};
try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(k&&k.indexOf('bris_loc_share_on:')===0&&localStorage.getItem(k)==='1'){out.locShare=true;}}}catch(e){}
try{if(typeof rider!=='undefined'&&rider)out.rider=String(rider);}catch(e){}
try{if(typeof orders!=='undefined'&&typeof rider!=='undefined'){out.assigned=orders.filter(function(o){return o&&o.courier===rider&&o.status==='assigned';}).map(function(o){return String(o.id);});}}catch(e){}
try{if(typeof R_LANG!=='undefined'){out.lang=R_LANG==='en'?'en-AU':(R_LANG==='zh-Hant'?'zh-TW':'zh-CN');}}catch(e){}
try{out.nav=(typeof navIsNavigating==='function')&&!!navIsNavigating();}catch(e){}
post('state.report',{state:JSON.stringify(out)});
}catch(e){}};
try{setTimeout(report,1500);setInterval(report,10000);document.addEventListener('visibilitychange',function(){if(document.hidden)report();});window.addEventListener('pagehide',report);}catch(e){}
})();
}catch(e){}

try{post('page.loaded',{href:String(location.href||''),ua:String(navigator.userAgent||'')});}catch(e){}
}catch(e){}})();
"""#

    /// 退后台采集页面状态兜底脚本（与 Android MainActivity.JS_COLLECT_STATE 完全一致）
    static let collectState: String = """
    (function(){try{\
    var out={locShare:false,rider:'',assigned:[],lang:'zh-CN',nav:false};\
    try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(k&&k.indexOf('bris_loc_share_on:')===0&&localStorage.getItem(k)==='1'){out.locShare=true;}}}catch(e){}\
    try{if(typeof rider!=='undefined'&&rider)out.rider=String(rider);}catch(e){}\
    try{if(typeof orders!=='undefined'&&typeof rider!=='undefined'){out.assigned=orders.filter(function(o){return o&&o.courier===rider&&o.status==='assigned';}).map(function(o){return String(o.id);});}}catch(e){}\
    try{if(typeof R_LANG!=='undefined'){out.lang=R_LANG==='en'?'en-AU':(R_LANG==='zh-Hant'?'zh-TW':'zh-CN');}}catch(e){}\
    try{out.nav=(typeof navIsNavigating==='function')&&!!navIsNavigating();}catch(e){}\
    return JSON.stringify(out);\
    }catch(e){return '{}';}})()
    """
}