package me.happin.briscourier;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Base64;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.WebViewListener;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

public class MainActivity extends BridgeActivity {

    private static final int REQ_NATIVE_SCAN = 8802;
    private static final int REQ_NATIVE_CAMERA = 8803;
    private static volatile boolean scanPending = false;
    private volatile boolean cameraPending = false;
    private volatile boolean appInForeground = true;
    private final Handler uiHandler = new Handler(Looper.getMainLooper());
    private TtsEngine fgTts;

    private static final String PREFS_NAV = "bris_nav_state";

    private static final String PREFS_COOKIE_MIRROR = "bris_courier_cookie_mirror";
    private static final String PREFS_INSTALL_REPORT = "bris_install_report";
    private static final String INSTALL_ID_KEY = "install_id";
    private static final Object INSTALL_REPORT_LOCK = new Object();
    private final Set<String> installReportInFlight = Collections.synchronizedSet(new HashSet<>());
    private static final String[] KNOWN_COURIER_ORIGINS = new String[] {
        "https://bris.one2free.top",
        "https://bris.happin.me",
        "https://bris.ciggyrepublic01.com"
    };
    private static final String[] MIRROR_COOKIE_PREFIXES = new String[] {
        "__depoter_ua_vid=", "__depoter_ua_pass=", "__depoter_ua_", "__depoter_bot=", "bris_courier="
    };
    private static final String APP_UA_TOKEN = "BRIS-CourierApp";

    /**
     * 注入到脚夫页的原生扫码桥（1.2.0）：接管 window.openScanModal 为原生 ScanActivity，
     * 识别结果交回页面 processScannedCode；原生不可用（拒权限/异常）时退回 H5 扫码。
     */
    private static final String NATIVE_SCAN_BRIDGE_JS =
        "(function(){try{"
        + "var n=window.BrisNativeScan;"
        + "if(!n||typeof n.startScan!=='function')return 'no-native';"
        + "if(typeof window.openScanModal!=='function'||typeof window.processScannedCode!=='function')return 'no-page';"
        + "if(window.__brisNativeScanInstalled)return 'installed';"
        + "window.__brisNativeScanInstalled=true;"
        + "window.__brisOrigOpenScanModal=window.openScanModal;"
        + "var pending=null;"
        + "window.__brisNativeScanCallback=function(ok,code,reason){var r=pending;pending=null;if(r)r({ok:!!ok,code:code||'',reason:reason||''});};"
        + "function req(){return new Promise(function(resolve){pending=resolve;try{n.startScan();}catch(e){pending=null;resolve({ok:false,code:'',reason:'error'});}});}"
        + "function sleep(ms){return new Promise(function(r){setTimeout(r,ms);});}"
        + "window.openScanModal=function(){"
        + "if(window.__brisNativeScanRunning)return;"
        + "window.__brisNativeScanRunning=true;"
        + "(async function(){"
        + "var pickedAny=false,fallback=false;"
        + "try{"
        + "try{scanSessionPicked=new Set();scanLastText='';scanLastAt=0;scanPickLock=false;}catch(e){}"
        + "try{scanVoiceStop();scanVoiceWarmup();}catch(e){}"
        + "while(true){"
        + "var res=await req();"
        + "if(!res.ok){if(res.reason==='denied'||res.reason==='error'||res.reason==='unavailable')fallback=true;break;}"
        + "var before=scanSessionPicked.size;"
        + "try{await processScannedCode(res.code,false);}catch(e){}"
        + "var after=scanSessionPicked.size;"
        + "var el=document.getElementById('scanResult');"
        + "var msg=el?String(el.textContent||'').trim():'';"
        + "if(after>before){pickedAny=true;try{toast(msg||res.code);}catch(e){}await sleep(900);continue;}"
        + "try{window.alert(msg||('扫码未完成：'+res.code));}catch(e){}"
        + "break;"
        + "}"
        + "}catch(e){try{window.alert('扫码异常：'+((e&&e.message)||e));}catch(_){}"
        + "}finally{window.__brisNativeScanRunning=false;}"
        + "if(fallback){try{return window.__brisOrigOpenScanModal.call(window);}catch(e){}return;}"
        + "if(pickedAny){"
        + "try{await loadAll();renderApp();lastTaskSnapshot=taskSnapshot();scheduleRefresh();}catch(e){}"
        + "try{toast(rt('本次已扫 '+scanSessionPicked.size+' 包','本次已掃 '+scanSessionPicked.size+' 包','Scanned '+scanSessionPicked.size+' package(s)'));}catch(e){}"
        + "}"
        + "})();"
        + "};"
        + "return 'ok';"
        + "}catch(e){return 'err';}})()";

    /**
     * 注入到脚夫页的原生增强桥（1.4.0）：
     *  P2 TTS：接管 speechSynthesis.speak/cancel/getVoices → BrisNativeTts（原生 TextToSpeech + AudioFocus），播完回调 onend/onerror。
     *  P3 导航续播：每 1.5s 生成导航快照（抽稀路线、转向步骤、站点、到达半径、语言、静音）变化才 BrisNativeNav.syncState。
     *  P4 相机：接管 selfieFile / proofFileCam / cashProofFileCam / undeliverPhotoFile 的 click → BrisNativeCamera，
     *          回填 File 到 input.files 并派发 change（沿用 H5 原上传/核实逻辑）；拒权限/异常回退系统文件选择。
     *  P5 离线队列：包装 window.fetch，把幂等写请求（undelivered/arrived/heartbeat/track）网络异常或 5xx/408 时镜像到 BrisNativeQueue。
     */
    private static final String NATIVE_ENHANCE_JS =
        "(function(){try{"
        + "if(window.__brisNativeEnhanceV1)return 'installed';"
        + "window.__brisNativeEnhanceV1=true;"
        + "var out=[];"
        // ---------- P2: TTS ----------
        + "try{"
        + "if(window.BrisNativeTts&&typeof window.BrisNativeTts.speak==='function'&&window.speechSynthesis){"
        + "var synth=window.speechSynthesis,pending={},seq=0;"
        + "window.__brisTtsFinish=function(id,ok){var u=pending[id];if(!u)return;delete pending[id];try{"
        + "var ev={type:ok?'end':'error',utterance:u};"
        + "if(typeof u.onend==='function'&&ok)u.onend(ev);"
        + "if(typeof u.onerror==='function'&&!ok)u.onerror(ev);"
        + "if(typeof u.dispatchEvent==='function'){try{u.dispatchEvent(new Event(ok?'end':'error'));}catch(e){}}"
        + "}catch(e){}};"
        + "try{synth.getVoices=function(){return [];};}catch(e){}"
        + "synth.speak=function(u){if(!u)return;var id=++seq;pending[id]=u;try{"
        + "if(typeof u.onstart==='function'){try{u.onstart({type:'start',utterance:u});}catch(e){}}"
        + "window.BrisNativeTts.speak(String(u.text||''),String(u.lang||''),Number(u.rate)||1,u.volume==null?1:Number(u.volume),id);"
        + "}catch(e){try{delete pending[id];if(typeof u.onerror==='function')u.onerror({type:'error',error:'native-error',utterance:u});}catch(_){}}};"
        + "synth.cancel=function(){pending={};try{window.BrisNativeTts.stop();}catch(e){}};"
        + "try{Object.defineProperty(synth,'speaking',{get:function(){return false;},configurable:true});}catch(e){}"
        + "try{Object.defineProperty(synth,'pending',{get:function(){return false;},configurable:true});}catch(e){}"
        + "out.push('tts');"
        + "}"
        + "}catch(e){}"
        // ---------- P5: fetch 镜像到原生离线队列 ----------
        + "try{"
        + "if(window.BrisNativeQueue&&typeof window.BrisNativeQueue.enqueue==='function'&&!window.__brisFetchWrapped){"
        + "window.__brisFetchWrapped=true;"
        + "var origFetch=window.fetch.bind(window);"
        + "var WRITE_RE=/\\/api\\/courier\\/(order\\/undelivered|order\\/arrived|session\\/heartbeat|location\\/track)$/;"
        + "var brisMirror=function(u,init){try{"
        + "var body=init&&init.body;if(typeof body!=='string'||!body)return;"
        + "var abs=new URL(u,location.href);"
        + "if(abs.pathname.indexOf('/brisstore/')!==0)return;"
        + "if(!WRITE_RE.test(abs.pathname))return;"
        + "window.BrisNativeQueue.enqueue(abs.origin,abs.pathname,body);"
        + "}catch(e){}};"
        + "window.fetch=function(input,init){"
        + "var url=(typeof input==='string')?input:((input&&input.url)||'');"
        + "var method=String((init&&init.method)||((typeof input!=='string'&&input&&input.method)||'GET')).toUpperCase();"
        + "var p=origFetch(input,init);"
        + "try{if(method==='POST'&&WRITE_RE.test(url)){p.then(function(r){if(!r||r.status>=500||r.status===408)brisMirror(url,init);},function(){brisMirror(url,init);});}}catch(e){}"
        + "return p;};"
        + "out.push('queue');"
        + "}"
        + "}catch(e){}"
        // ---------- P4: 原生相机拍照 ----------
        + "try{"
        + "if(window.BrisNativeCamera&&typeof window.BrisNativeCamera.capture==='function'){"
        + "var camPending=null;"
        + "window.__brisNativeCameraCallback=function(ok,dataUrl,reason){var cb=camPending;camPending=null;if(cb)cb({ok:!!ok,dataUrl:dataUrl||'',reason:reason||''});};"
        + "var CAP_MODES={selfieFile:'selfie',proofFileCam:'photo',cashProofFileCam:'photo',undeliverPhotoFile:'photo'};"
        + "Object.keys(CAP_MODES).forEach(function(elId){"
        + "var el=document.getElementById(elId);"
        + "if(!el||el.__brisNativeCam)return;"
        + "el.__brisNativeCam=true;"
        + "var origClick=el.click;"
        + "el.click=function(){"
        + "var self=el;"
        + "camPending=function(res){"
        + "if(!res.ok){if(res.reason==='denied'||res.reason==='error'||res.reason==='unavailable'){try{origClick.call(self);}catch(e){}}return;}"
        + "try{"
        + "var parts=res.dataUrl.split(',');"
        + "var mime=(parts[0].match(/data:([^;]+)/)||[])[1]||'image/jpeg';"
        + "var bin=atob(parts[1]||'');"
        + "var arr=new Uint8Array(bin.length);"
        + "for(var i=0;i<bin.length;i++)arr[i]=bin.charCodeAt(i);"
        + "var fname=(elId==='selfieFile'?'selfie-':'photo-')+Date.now()+'.jpg';"
        + "var file=new File([arr],fname,{type:mime,lastModified:Date.now()});"
        + "var dt=new DataTransfer();dt.items.add(file);"
        + "try{self.files=dt.files;}catch(e){}"
        + "if(!self.files||!self.files.length){try{Object.defineProperty(self,'files',{value:dt.files,configurable:true});}catch(e){}}"
        + "self.dispatchEvent(new Event('change',{bubbles:true}));"
        + "}catch(e){try{origClick.call(self);}catch(_){}}"
        + "};"
        + "try{window.BrisNativeCamera.capture(CAP_MODES[elId]);}catch(e){camPending=null;try{origClick.call(el);}catch(_){}}"
        + "};"
        + "});"
        + "out.push('camera');"
        + "}"
        + "}catch(e){}"
        // ---------- P3: 导航快照同步 ----------
        + "try{"
        + "if(window.BrisNativeNav&&typeof window.BrisNativeNav.syncState==='function'){"
        + "var lastNavJson='';"
        + "var brisNavSnap=function(){try{"
        + "if(typeof navIsNavigating!=='function'||!navIsNavigating())return {active:false};"
        + "if(typeof navRoute==='undefined'||!navRoute||typeof navTarget==='undefined'||!navTarget)return {active:false};"
        + "var coords=navRoute.coords||[];if(coords.length<2)return {active:false};"
        + "var simp=[],lastLa=null,lastLn=null;"
        + "for(var i=0;i<coords.length;i++){var c=coords[i];if(!c)continue;var la=Number(c[0]),ln=Number(c[1]);if(!isFinite(la)||!isFinite(ln))continue;"
        + "if(i===0||i===coords.length-1||lastLa===null||Math.abs(la-lastLa)>0.0002||Math.abs(ln-lastLn)>0.0002){simp.push([Math.round(la*1e6)/1e6,Math.round(ln*1e6)/1e6]);lastLa=la;lastLn=ln;}}"
        + "if(simp.length<2)return {active:false};"
        + "var stopAlong=(navRoute.stopAlong||[]).slice();"
        + "var steps=[];"
        + "(navRoute.legs||[]).forEach(function(leg,li){"
        + "var legStart=(li>0&&stopAlong[li-1]!=null)?Number(stopAlong[li-1]):0;"
        + "(leg.steps||[]).forEach(function(st){"
        + "if(!st||st.type==='arrive')return;"
        + "var endAlong=Number(st.endAlong);if(!isFinite(endAlong))return;"
        + "var txt='';try{txt=String(navStepDisplayText(st)||'');}catch(e){}"
        + "if(!txt)return;"
        + "steps.push({along:Math.round(legStart+endAlong),text:txt});"
        + "});"
        + "});"
        + "var stops=[],ss=(navTarget.stops||[]);"
        + "for(var k=0;k<ss.length;k++){var s=ss[k];if(!s)continue;"
        + "var sla=Number(s.lat!=null?s.lat:s.destLat),sln=Number(s.lng!=null?s.lng:s.destLng);"
        + "if(!isFinite(sla)||!isFinite(sln)||(sla===0&&sln===0))continue;"
        + "var lb='';try{lb=String(navStopLabel(s)||'');}catch(e){}"
        + "stops.push({lat:sla,lng:sln,label:lb});"
        + "}"
        + "var langOut='zh-CN';try{if(R_LANG==='en')langOut='en-AU';else if(R_LANG==='zh-Hant')langOut='zh-TW';}catch(e){}"
        + "var radius=120;try{if(typeof navArriveRadius==='function')radius=Number(navArriveRadius())||120;}catch(e){}"
        + "var muted=false;try{muted=!!navMuted;}catch(e){}"
        + "return {active:true,muted:muted,lang:langOut,arriveRadius:radius,coords:simp,steps:steps.slice(0,400),stops:stops,stopAlong:(stops.length===stopAlong.length?stopAlong:[])};"
        + "}catch(e){return {active:false};}};"
        + "var brisNavTick=function(){try{var s=JSON.stringify(brisNavSnap());if(s!==lastNavJson){lastNavJson=s;window.BrisNativeNav.syncState(s);}}catch(e){}};"
        + "setInterval(brisNavTick,1500);"
        + "try{window.addEventListener('pagehide',function(){try{lastNavJson='';brisNavTick();}catch(e){}});}catch(e){}"
        + "brisNavTick();"
        + "out.push('nav');"
        + "}"
        + "}catch(e){}"
        + "return out.join(',');"
        + "}catch(e){return 'err';}})()";

    /** 退后台前采集页面状态（P1 基线 / 语言 / 位置共享开关 / 是否导航中），返回 JSON 字符串 */
    private static final String JS_COLLECT_STATE =
        "(function(){try{"
        + "var out={locShare:false,rider:'',assigned:[],lang:'zh-CN',nav:false};"
        + "try{for(var i=0;i<localStorage.length;i++){var k=localStorage.key(i);if(k&&k.indexOf('bris_loc_share_on:')===0&&localStorage.getItem(k)==='1'){out.locShare=true;}}}catch(e){}"
        + "try{if(typeof rider!=='undefined'&&rider)out.rider=String(rider);}catch(e){}"
        + "try{if(typeof orders!=='undefined'&&typeof rider!=='undefined'){out.assigned=orders.filter(function(o){return o&&o.courier===rider&&o.status==='assigned';}).map(function(o){return String(o.id);});}}catch(e){}"
        + "try{if(typeof R_LANG!=='undefined'){out.lang=R_LANG==='en'?'en-AU':(R_LANG==='zh-Hant'?'zh-TW':'zh-CN');}}catch(e){}"
        + "try{out.nav=(typeof navIsNavigating==='function')&&!!navIsNavigating();}catch(e){}"
        + "return JSON.stringify(out);"
        + "}catch(e){return '{}';}})()";

    private static final String LOCAL_PICKER_URL = "https://localhost/index.html?picker=1";

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        fgTts = new TtsEngine(this);
        fgTts.init();

        try {
            getWindow().setStatusBarColor(Color.parseColor("#F36462"));
            WindowInsetsControllerCompat insets =
                new WindowInsetsControllerCompat(getWindow(), getWindow().getDecorView());
            insets.setAppearanceLightStatusBars(false);
        } catch (Exception ignored) {
        }

        // Android 13+ 前台服务需要显示常驻通知，进入时申请通知权限
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.POST_NOTIFICATIONS }, 9001);
            }
        } catch (Exception ignored) {
        }

        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                WebView webView = getBridge() != null ? getBridge().getWebView() : null;
                if (webView != null && webView.canGoBack()) {
                    webView.goBack();
                    return;
                }
                showRootMenu(webView);
            }
        });

        // WebView Cookie 持久化加固：接受 Cookie/第三方 Cookie、追加脚夫端 UA 标识、回填镜像 Cookie；
        // 注册 1.4.0 原生桥：TTS / 相机 / 导航快照 / 离线队列（扫码桥沿用 1.2.0）
        try {
            CookieManager cookieManager = CookieManager.getInstance();
            cookieManager.setAcceptCookie(true);
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView != null) {
                cookieManager.setAcceptThirdPartyCookies(webView, true);
                applyCourierUserAgent(webView);
                restoreMirroredCookies();
                webView.addJavascriptInterface(new ScanBridge(), "BrisNativeScan");
                webView.addJavascriptInterface(new TtsBridge(), "BrisNativeTts");
                webView.addJavascriptInterface(new CameraBridge(), "BrisNativeCamera");
                webView.addJavascriptInterface(new NavBridge(), "BrisNativeNav");
                webView.addJavascriptInterface(new QueueBridge(), "BrisNativeQueue");
                webView.addJavascriptInterface(new AppBridge(), "BrisNativeApp");
                getBridge().addWebViewListener(new WebViewListener() {
                    @Override
                    public void onPageLoaded(WebView wv) {
                        injectNativeScanBridge(wv);
                        injectEnhanceBridge(wv);
                        onCourierPageLoaded(wv);
                    }
                });
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- Cookie 持久化 / UA 标识 ----------

    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return v == null ? "" : v;
        } catch (Exception e) {
            return "";
        }
    }

    private int appVersionCode() {
        try {
            android.content.pm.PackageInfo info = getPackageManager().getPackageInfo(getPackageName(), 0);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) return (int) info.getLongVersionCode();
            return info.versionCode;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * App 首次启动 / 升级后首次启动匿名上报（每个站点每个版本成功上报一次）：
     * POST {origin}/brisapp/api/install/report；installId 本地生成并长期保存；不采集 IMEI/手机号等敏感信息。
     * 仅在进入脚夫端页面后触发，失败不提示，下次打开页面自动重试。
     */
    private void reportFirstLaunchIfNeeded(String origin) {
        try {
            if (TextUtils.isEmpty(origin)) return;
            final String version = appVersionName();
            final String reportKey = origin + "|" + version;
            SharedPreferences sp = getSharedPreferences(PREFS_INSTALL_REPORT, MODE_PRIVATE);
            if (version.equals(sp.getString("reported:" + origin, ""))) return;
            if (!installReportInFlight.add(reportKey)) return;

            final String installId;
            synchronized (INSTALL_REPORT_LOCK) {
                String existingId = sp.getString(INSTALL_ID_KEY, "");
                if (TextUtils.isEmpty(existingId)) {
                    existingId = UUID.randomUUID().toString();
                    sp.edit().putString(INSTALL_ID_KEY, existingId).apply();
                }
                installId = existingId;
            }
            final int versionCode = appVersionCode();
            JSONObject body = new JSONObject();
            body.put("installId", installId);
            body.put("platform", "android");
            body.put("version", version);
            body.put("versionCode", versionCode);
            body.put("build", String.valueOf(versionCode));
            body.put("appVersion", version);
            body.put("appBuild", String.valueOf(versionCode));
            String model = ((Build.MANUFACTURER == null ? "" : Build.MANUFACTURER.trim()) + " "
                + (Build.MODEL == null ? "" : Build.MODEL.trim())).trim();
            body.put("deviceModel", model);
            body.put("osVersion", "Android " + Build.VERSION.RELEASE + " (SDK " + Build.VERSION.SDK_INT + ")");
            body.put("channel", "app");
            final String payload = body.toString();
            final String reportOrigin = origin;
            new Thread(() -> {
                HttpURLConnection conn = null;
                try {
                    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
                    URL u = new URL(reportOrigin + "/brisapp/api/install/report");
                    conn = (HttpURLConnection) u.openConnection();
                    conn.setConnectTimeout(8000);
                    conn.setReadTimeout(10000);
                    conn.setRequestMethod("POST");
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    conn.setRequestProperty("Accept", "application/json");
                    conn.setRequestProperty("User-Agent", APP_UA_TOKEN + (TextUtils.isEmpty(version) ? "" : "/" + version) + " (Android)");
                    conn.setDoOutput(true);
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bytes);
                        os.flush();
                    }
                    int code = conn.getResponseCode();
                    if (code >= 200 && code < 300) {
                        sp.edit().putString("reported:" + reportOrigin, version).apply();
                    }
                } catch (Exception ignored) {
                } finally {
                    if (conn != null) conn.disconnect();
                    installReportInFlight.remove(reportKey);
                }
            }, "BrisInstallReport").start();
        } catch (Exception ignored) {
        }
    }

    private void applyCourierUserAgent(WebView webView) {
        try {
            if (webView == null) return;
            String ua = webView.getSettings().getUserAgentString();
            if (ua == null) ua = "";
            if (ua.contains(APP_UA_TOKEN)) return;
            String version = appVersionName();
            String token = APP_UA_TOKEN + (TextUtils.isEmpty(version) ? "" : "/" + version);
            webView.getSettings().setUserAgentString(ua + " " + token);
        } catch (Exception ignored) {
        }
    }

    private void flushCookies() {
        try {
            CookieManager.getInstance().flush();
        } catch (Exception ignored) {
        }
    }

    private static String originOf(String url) {
        try {
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return null;
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            String authority = uri.getEncodedAuthority();
            if (host == null || "localhost".equals(host) || authority == null) return null;
            return uri.getScheme() + "://" + authority;
        } catch (Exception e) {
            return null;
        }
    }

    private void onCourierPageLoaded(WebView webView) {
        try {
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url)) return;
            String origin = originOf(url);
            String path = Uri.parse(url).getPath();
            if (origin != null && path != null && path.startsWith("/brisstore/courier")) {
                mirrorCookies(origin);
                reportFirstLaunchIfNeeded(origin);
            }
            flushCookies();
        } catch (Exception ignored) {
        }
    }

    private void mirrorCookies(String origin) {
        try {
            if (TextUtils.isEmpty(origin)) return;
            String all = CookieManager.getInstance().getCookie(origin);
            if (TextUtils.isEmpty(all)) return;
            StringBuilder keep = new StringBuilder();
            for (String part : all.split(";")) {
                String pair = part.trim();
                if (pair.isEmpty()) continue;
                for (String prefix : MIRROR_COOKIE_PREFIXES) {
                    if (pair.startsWith(prefix)) {
                        if (keep.length() > 0) keep.append("; ");
                        keep.append(pair);
                        break;
                    }
                }
            }
            if (keep.length() == 0) return;
            SharedPreferences sp = getSharedPreferences(PREFS_COOKIE_MIRROR, MODE_PRIVATE);
            sp.edit().putString(origin, keep.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    private void restoreMirroredCookies() {
        try {
            SharedPreferences sp = getSharedPreferences(PREFS_COOKIE_MIRROR, MODE_PRIVATE);
            CookieManager cm = CookieManager.getInstance();
            boolean changed = false;
            for (String origin : KNOWN_COURIER_ORIGINS) {
                String saved = sp.getString(origin, null);
                if (TextUtils.isEmpty(saved)) continue;
                String existing = cm.getCookie(origin);
                for (String part : saved.split(";")) {
                    String pair = part.trim();
                    int eq = pair.indexOf('=');
                    if (eq <= 0) continue;
                    String name = pair.substring(0, eq);
                    if (!TextUtils.isEmpty(existing) && existing.contains(name + "=")) continue;
                    cm.setCookie(origin, pair + "; Path=/; Secure");
                    changed = true;
                }
            }
            if (changed) cm.flush();
        } catch (Exception ignored) {
        }
    }

    // ---------- 生命周期：前后台切换 ----------

    @Override
    public void onPause() {
        super.onPause();
        appInForeground = false;
        try {
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView != null) {
                String url = webView.getUrl();
                String origin = originOf(url);
                String path = url != null ? Uri.parse(url).getPath() : null;
                if (origin != null && path != null && path.startsWith("/brisstore/courier")) mirrorCookies(origin);
            }
        } catch (Exception ignored) {
        }
        flushCookies();
        // 延迟 700ms 再判断：扫码页/拍照页覆盖 MainActivity 也会触发 onPause，此时 App 仍在用，不应启动守护
        uiHandler.postDelayed(this::maybeStartGuard, 700);
    }

    @Override
    public void onStop() {
        super.onStop();
        flushCookies();
    }

    @Override
    public void onResume() {
        super.onResume();
        appInForeground = true;
        // 回到前台：停掉后台守护，恢复 H5 自己轮询 / 定位 / 语音
        try {
            stopService(new Intent(this, CourierGuardService.class));
        } catch (Exception ignored) {
        }
    }

    private void maybeStartGuard() {
        if (appInForeground || isFinishing() || isDestroyed()) return;
        if (cameraPending || scanPending) return;
        try {
            if (getBridge() == null) return;
            WebView webView = getBridge().getWebView();
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return;
            Uri uri = Uri.parse(url);
            String host = uri.getHost();
            String path = uri.getPath();
            if (host == null || "localhost".equals(host) || path == null || !path.startsWith("/brisstore/courier")) return;
            String origin = originOf(url);
            if (origin == null) return;
            String cookie = CookieManager.getInstance().getCookie(origin);
            if (cookie == null || !cookie.contains("bris_courier=")) return;
            webView.evaluateJavascript(JS_COLLECT_STATE, value -> {
                if (appInForeground || isFinishing() || isDestroyed()) return;
                try {
                    JSONObject st = new JSONObject("{}");
                    if (value != null && !"null".equals(value) && value.length() > 2) {
                        String raw = new JSONArray("[" + value + "]").getString(0);
                        st = new JSONObject(raw);
                    }
                    startGuard(origin, st);
                } catch (Exception e) {
                    try {
                        startGuard(origin, new JSONObject());
                    } catch (Exception ignored) {
                    }
                }
            });
        } catch (Exception ignored) {
        }
    }

    private void startGuard(String origin, JSONObject st) {
        if (appInForeground || isFinishing() || isDestroyed()) return;
        try {
            Intent i = new Intent(this, CourierGuardService.class);
            i.putExtra(CourierGuardService.EXTRA_BASE_URL, origin);
            i.putExtra(CourierGuardService.EXTRA_LOC_SHARE, st.optBoolean("locShare", false));
            i.putExtra(CourierGuardService.EXTRA_LANG, st.optString("lang", "zh-CN"));
            i.putExtra(CourierGuardService.EXTRA_RIDER, st.optString("rider", ""));
            i.putExtra(CourierGuardService.EXTRA_NAV_ACTIVE, st.optBoolean("nav", false));
            JSONArray assigned = st.optJSONArray("assigned");
            if (assigned != null) i.putExtra(CourierGuardService.EXTRA_ASSIGNED, assigned.toString());
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(i);
            } else {
                startService(i);
            }
        } catch (Exception ignored) {
        }
    }

    // ---------- 原生扫码（1.2.0） ----------

    public class ScanBridge {
        @JavascriptInterface
        public void startScan() {
            runOnUiThread(MainActivity.this::launchNativeScan);
        }
    }

    private void injectNativeScanBridge(WebView webView) {
        try {
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return;
            String path = Uri.parse(url).getPath();
            if (path == null || !path.startsWith("/brisstore/courier")) return;
            webView.evaluateJavascript(NATIVE_SCAN_BRIDGE_JS, null);
        } catch (Exception ignored) {
        }
    }

    private void injectEnhanceBridge(WebView webView) {
        try {
            if (webView == null) return;
            String url = webView.getUrl();
            if (TextUtils.isEmpty(url) || !url.startsWith("https://")) return;
            String path = Uri.parse(url).getPath();
            if (path == null || !path.startsWith("/brisstore/courier")) return;
            webView.evaluateJavascript(NATIVE_ENHANCE_JS, null);
        } catch (Exception ignored) {
        }
    }

    private void launchNativeScan() {
        if (isFinishing() || isDestroyed()) {
            deliverScanResult(false, "", "error");
            return;
        }
        if (scanPending) return;
        scanPending = true;
        try {
            startActivityForResult(new Intent(this, ScanActivity.class), REQ_NATIVE_SCAN);
        } catch (Exception e) {
            scanPending = false;
            deliverScanResult(false, "", "error");
        }
    }

    private void deliverScanResult(boolean ok, String code, String reason) {
        try {
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView == null) return;
            String js = "window.__brisNativeScanCallback && window.__brisNativeScanCallback("
                + (ok ? "true" : "false") + "," + JSONObject.quote(code) + "," + JSONObject.quote(reason) + ")";
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    // ---------- 原生语音（P2） ----------

    public class TtsBridge {
        @JavascriptInterface
        public void speak(String text, String lang, float rate, float volume, int id) {
            final String t = text == null ? "" : text;
            final String l = lang == null ? "" : lang;
            fgTts.speak(t, l, rate, volume, ok -> uiHandler.post(() -> deliverTtsDone(id, ok)));
        }

        @JavascriptInterface
        public void stop() {
            fgTts.stop();
        }
    }

    private void deliverTtsDone(int id, boolean ok) {
        try {
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView == null) return;
            webView.evaluateJavascript("window.__brisTtsFinish && window.__brisTtsFinish(" + id + "," + (ok ? "true" : "false") + ")", null);
        } catch (Exception ignored) {
        }
    }

    // ---------- 原生相机（P4） ----------

    public class CameraBridge {
        @JavascriptInterface
        public void capture(String mode) {
            final String m = mode == null ? "photo" : mode;
            runOnUiThread(() -> launchNativeCamera(m));
        }
    }

    private void launchNativeCamera(String mode) {
        if (isFinishing() || isDestroyed()) {
            deliverCameraResult(false, "", "error");
            return;
        }
        if (cameraPending) return;
        cameraPending = true;
        try {
            Intent i = new Intent(this, CaptureActivity.class);
            i.putExtra(CaptureActivity.EXTRA_MODE, "selfie".equals(mode) ? "selfie" : "photo");
            startActivityForResult(i, REQ_NATIVE_CAMERA);
        } catch (Exception e) {
            cameraPending = false;
            deliverCameraResult(false, "", "error");
        }
    }

    private void deliverCameraResult(boolean ok, String dataUrl, String reason) {
        try {
            WebView webView = getBridge() != null ? getBridge().getWebView() : null;
            if (webView == null) return;
            String js = "window.__brisNativeCameraCallback && window.__brisNativeCameraCallback("
                + (ok ? "true" : "false") + "," + JSONObject.quote(dataUrl == null ? "" : dataUrl)
                + "," + JSONObject.quote(reason == null ? "" : reason) + ")";
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) {
        }
    }

    /** 拍照结果压缩：最长边 1600、JPEG 82，转 base64 dataURL */
    private static String encodeCapturedFile(String path) {
        try {
            if (TextUtils.isEmpty(path)) return "";
            File f = new File(path);
            if (!f.exists() || f.length() <= 0) return "";
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeFile(path, bounds);
            int w = bounds.outWidth, h = bounds.outHeight;
            if (w <= 0 || h <= 0) return "";
            int maxDim = Math.max(w, h), sample = 1;
            while (maxDim / sample > 1600) sample *= 2;
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            Bitmap bmp = BitmapFactory.decodeFile(path, opts);
            if (bmp == null) return "";
            int bw = bmp.getWidth(), bh = bmp.getHeight(), bm = Math.max(bw, bh);
            if (bm > 1600) {
                float sc = 1600f / bm;
                Bitmap scaled = Bitmap.createScaledBitmap(bmp, Math.max(1, Math.round(bw * sc)), Math.max(1, Math.round(bh * sc)), true);
                if (scaled != bmp) bmp.recycle();
                bmp = scaled;
            }
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 82, bos);
            bmp.recycle();
            byte[] bytes = bos.toByteArray();
            try {
                f.delete();
            } catch (Exception ignored) {
            }
            return "data:image/jpeg;base64," + Base64.encodeToString(bytes, Base64.NO_WRAP);
        } catch (Exception e) {
            return "";
        }
    }

    // ---------- 导航快照（P3）/ 离线队列（P5）桥 ----------

    public class NavBridge {
        @JavascriptInterface
        public void syncState(String json) {
            try {
                getSharedPreferences(PREFS_NAV, MODE_PRIVATE).edit().putString("json", json == null ? "" : json).apply();
            } catch (Exception ignored) {
            }
        }
    }

    public class QueueBridge {
        @JavascriptInterface
        public void enqueue(String origin, String path, String body) {
            try {
                if (TextUtils.isEmpty(origin) || TextUtils.isEmpty(path) || TextUtils.isEmpty(body)) return;
                if (body.length() > 262144) return;
                OfflineQueue.get(MainActivity.this).enqueue(origin, path, body);
            } catch (Exception ignored) {
            }
        }
    }

    // 壳内「检查更新 / 重新安装」：用系统浏览器打开 https 链接（只允许 https）
    public class AppBridge {
        @JavascriptInterface
        public void openExternal(String url) {
            try {
                if (TextUtils.isEmpty(url)) return;
                Uri uri = Uri.parse(url.trim());
                if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) return;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            startActivity(new Intent(Intent.ACTION_VIEW, uri));
                        } catch (Exception ignored) {
                        }
                    }
                });
            } catch (Exception ignored) {
            }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == REQ_NATIVE_SCAN) {
            scanPending = false;
            boolean ok = false;
            String code = "", reason = "canceled";
            if (data != null && data.hasExtra(ScanActivity.EXTRA_OK)) {
                ok = data.getBooleanExtra(ScanActivity.EXTRA_OK, false);
                String c = data.getStringExtra(ScanActivity.EXTRA_CODE);
                String r = data.getStringExtra(ScanActivity.EXTRA_REASON);
                if (c != null) code = c;
                if (r != null) reason = r;
            }
            deliverScanResult(ok, code, reason);
            return;
        }
        if (requestCode == REQ_NATIVE_CAMERA) {
            cameraPending = false;
            boolean ok = false;
            String path = "", reason = "canceled";
            if (data != null && data.hasExtra(CaptureActivity.EXTRA_OK)) {
                ok = data.getBooleanExtra(CaptureActivity.EXTRA_OK, false);
                String p = data.getStringExtra(CaptureActivity.EXTRA_PATH);
                String r = data.getStringExtra(CaptureActivity.EXTRA_REASON);
                if (p != null) path = p;
                if (r != null) reason = r;
            }
            if (ok && !TextUtils.isEmpty(path)) {
                final String finalPath = path;
                new Thread(() -> {
                    String dataUrl = encodeCapturedFile(finalPath);
                    runOnUiThread(() -> {
                        if (TextUtils.isEmpty(dataUrl)) deliverCameraResult(false, "", "error");
                        else deliverCameraResult(true, dataUrl, "");
                    });
                }).start();
            } else {
                deliverCameraResult(false, "", TextUtils.isEmpty(reason) ? "canceled" : reason);
            }
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    private void showRootMenu(WebView webView) {
        if (isFinishing() || isDestroyed()) return;
        new AlertDialog.Builder(this)
            .setTitle("BRIS 脚夫端")
            .setMessage("切换站点或退出应用")
            .setPositiveButton("切换站点", (dialog, which) -> {
                if (webView != null) {
                    webView.loadUrl(LOCAL_PICKER_URL);
                }
            })
            .setNeutralButton("退出", (dialog, which) -> finish())
            .setNegativeButton("取消", null)
            .show();
    }

    @Override
    public void onDestroy() {
        try {
            if (fgTts != null) fgTts.shutdown();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}