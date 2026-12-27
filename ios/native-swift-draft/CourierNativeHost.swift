// CourierNativeHost.swift —— BRIS 脚夫端 iOS 原生桥（1.4.0 草案，对应 Android P1–P5）
//
// ⚠️ 状态：本文件在 Windows 环境编写，未经 Xcode 编译/真机验证（本机无 macOS/Xcode）。
// 集成步骤（需在 Mac 上完成）：
//   1. 把本文件加入 ios/App/App target（Xcode → Add Files to "App"）。
//   2. 在 Capacitor 的自定义桥接控制器（或 AppDelegate 拿到 CAPBridgeViewController 的 webView 后）调用：
//          CourierNativeHost.shared.install(webView: webView, viewController: bridgeVC)
//   3. 在 AppDelegate：
//          extension AppDelegate { func application(_ app: UIApplication, open url: URL, options: ...) ... }
//      不需要额外改动；Info.plist 已含 UIBackgroundModes=location、相机/定位/相册权限文案。
//   4. 首次编译时在 Signing & Capabilities 打开 Background Modes → Location updates；真机测试后台定位需选「始终允许」。
//
// 与 Android 侧同契约：注入同一个 NATIVE_ENHANCE_JS（window.BrisNativeTts / BrisNativeCamera / BrisNativeNav / BrisNativeQueue），
// iOS 端用 WKScriptMessageHandler("brisNative") 承接，再注入 JS shim 把四个桥对象转成 postMessage。

import Foundation
import WebKit
import CoreLocation
import AVFoundation
import UIKit
import UserNotifications

final class CourierNativeHost: NSObject, WKScriptMessageHandler, CLLocationManagerDelegate, AVSpeechSynthesizerDelegate, UIImagePickerControllerDelegate, UINavigationControllerDelegate, UNUserNotificationCenterDelegate {

    static let shared = CourierNativeHost()

    private weak var webView: WKWebView?
    private weak var hostVC: UIViewController?
    private let synthesizer = AVSpeechSynthesizer()
    private let locationManager = CLLocationManager()
    private var onTtsDone: [Int: () -> Void] = [:]
    private var cameraCallback: ((Bool, String, String) -> Void)?
    private var bridgeInstalled = false

    // 后台守护状态（P1/P3/P5）
    private var baseURL: String = ""
    private var rider: String = ""
    private var lang: String = "zh-CN"
    private var knownAssigned: Set<String> = []
    private var knownAssignedKey: String { "bris_guard_assigned_\(baseURL)" }
    private var pollTimer: Timer?
    private var heartbeatTimer: Timer?
    private var lastFixAt = Date.distantPast

    // 导航续播（P3）
    private var navActive = false
    private var navMuted = false
    private var navX: [Double] = [], navY: [Double] = [], navCum: [Double] = []
    private var navLat0 = 0.0, navLng0 = 0.0
    private var navStepsAlong: [Double] = [], navStepText: [String] = []
    private var navNextStep = 0
    private var navStops: [(lat: Double, lng: Double, along: Double, label: String)] = []
    private var navNextStop = 0
    private var navArriveRadius = 120.0
    private var offRouteSince: Date?
    private var lastOffRouteSpeak = Date.distantPast

    // ===================== 安装 =====================

    func install(webView: WKWebView, viewController: UIViewController) {
        self.webView = webView
        self.hostVC = viewController
        if !bridgeInstalled {
            bridgeInstalled = true
            let ucc = webView.configuration.userContentController
            ucc.add(self, name: "brisNative")
            ucc.addUserScript(WKUserScript(source: Self.iosShimJs, injectionTime: .atDocumentStart, forMainFrameOnly: false))
            synthesizer.delegate = self
            locationManager.delegate = self
            locationManager.allowsBackgroundLocationUpdates = true
            locationManager.pausesLocationUpdatesAutomatically = false
            locationManager.desiredAccuracy = kCLLocationAccuracyBest
            locationManager.distanceFilter = 5
            UNUserNotificationCenter.current().delegate = self
        }
    }

    /// 在页面加载完成后注入（与 Android 相同逻辑的四个桥对象由 shim 提供，NATIVE_ENHANCE_JS 由壳在页面加载后 evaluate）
    static let iosShimJs = """
    (function(){
      if(window.__brisIosShim)return; window.__brisIosShim=true;
      function post(name,payload){try{window.webkit.messageHandlers.brisNative.postMessage(Object.assign({name:name},payload||{}));}catch(e){}}
      window.BrisNativeTts={speak:function(t,l,r,v,id){post('tts.speak',{text:String(t||''),lang:String(l||''),rate:Number(r)||1,volume:v==null?1:Number(v),id:id||0});},stop:function(){post('tts.stop',{});}};
      var pending=null;
      window.__brisNativeCameraCallback=function(ok,dataUrl,reason){var cb=pending;pending=null;if(cb)cb({ok:!!ok,dataUrl:dataUrl||'',reason:reason||''});};
      window.BrisNativeCamera={capture:function(mode){pending=function(res){try{
        if(!res.ok){if(window.__brisIosCamFallback){var f=window.__brisIosCamFallback;window.__brisIosCamFallback=null;try{f();}catch(e){}}return;}
        var parts=res.dataUrl.split(',');var bin=atob(parts[1]||'');var arr=new Uint8Array(bin.length);for(var i=0;i<bin.length;i++)arr[i]=bin.charCodeAt(i);
        var file=new File([arr],'photo-'+Date.now()+'.jpg',{type:'image/jpeg'});var dt=new DataTransfer();dt.items.add(file);
        if(window.__brisIosCamInput){try{window.__brisIosCamInput.files=dt.files;window.__brisIosCamInput.dispatchEvent(new Event('change',{bubbles:true}));}catch(e){}}
      }catch(e){}};post('camera.capture',{mode:String(mode||'photo')});}};
      window.BrisNativeNav={syncState:function(json){post('nav.syncState',{json:String(json||'')});}};
      window.BrisNativeQueue={enqueue:function(origin,path,body){post('queue.enqueue',{origin:String(origin||''),path:String(path||''),body:String(body||'')});}};
    })();
    """

    // ===================== WKScriptMessageHandler =====================

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let body = message.body as? [String: Any], let name = body["name"] as? String else { return }
        switch name {
        case "tts.speak":
            let text = body["text"] as? String ?? ""
            let lg = body["lang"] as? String ?? "zh-CN"
            let rate = (body["rate"] as? Double) ?? 1.0
            let volume = (body["volume"] as? Double) ?? 1.0
            let id = (body["id"] as? Int) ?? 0
            speak(text: text, lang: lg, rate: Float(rate), volume: Float(volume), isNav: false) { [weak self] ok in
                self?.eval("window.__brisTtsFinish && window.__brisTtsFinish(\(id),\(ok ? "true" : "false"))")
            }
        case "tts.stop":
            stopSpeaking()
        case "camera.capture":
            presentCamera(mode: body["mode"] as? String ?? "photo")
        case "nav.syncState":
            let json = body["json"] as? String ?? ""
            UserDefaults.standard.set(json, forKey: "bris_nav_state")
            loadNavState(json)
        case "queue.enqueue":
            let origin = body["origin"] as? String ?? ""
            let path = body["path"] as? String ?? ""
            let payload = body["body"] as? String ?? ""
            OfflineQueueStore.shared.enqueue(origin: origin, path: path, body: payload)
        default:
            break
        }
    }

    private func eval(_ js: String) {
        DispatchQueue.main.async { [weak self] in self?.webView?.evaluateJavaScript(js, completionHandler: nil) }
    }

    // ===================== P2 TTS =====================

    private func speak(text: String, lang: String, rate: Float, volume: Float, isNav: Bool, done: (() -> Void)? = nil) {
        guard !text.isEmpty else { done?(); return }
        let utt = AVSpeechUtterance(string: text)
        utt.voice = AVSpeechSynthesisVoice(language: normalizeLang(lang))
        utt.rate = AVSpeechUtteranceDefaultSpeechRate * max(0.5, min(1.5, rate))
        utt.volume = max(0, min(1, volume))
        utt.postUtteranceDelay = 0.05
        navUtteranceIds[utt.speechString] = isNav
        if let done = done { ttsDoneHandlers[utt.speechString] = done }
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .voicePrompt, options: [.duckOthers, .interruptSpokenAudioAndMixWithOthers])
            try session.setActive(true, options: [])
        } catch {}
        synthesizer.speak(utt)
    }

    private var ttsDoneHandlers: [String: () -> Void] = [:]
    private var navUtteranceIds: [String: Bool] = [:]

    private func normalizeLang(_ lang: String) -> String {
        let l = lang.replacingOccurrences(of: "_", with: "-").lowercased()
        if l.hasPrefix("en-au") { return "en-AU" }
        if l.hasPrefix("en") { return "en-US" }
        if l.hasPrefix("zh-tw") || l.hasPrefix("zh-hk") || l.hasPrefix("zh-hant") { return "zh-TW" }
        return "zh-CN"
    }

    private func stopSpeaking() {
        synthesizer.stopSpeaking(at: .immediate)
        let handlers = ttsDoneHandlers
        ttsDoneHandlers.removeAll()
        handlers.values.forEach { $0() }
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        if let h = ttsDoneHandlers.removeValue(forKey: utterance.speechString) { h() }
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        if let h = ttsDoneHandlers.removeValue(forKey: utterance.speechString) { h() }
    }

    // ===================== P4 相机 =====================

    private func presentCamera(mode: String) {
        DispatchQueue.main.async { [weak self] in
            guard let self = self, let vc = self.hostVC, UIImagePickerController.isSourceTypeAvailable(.camera) else {
                self?.eval("window.__brisNativeCameraCallback && window.__brisNativeCameraCallback(false,'','unavailable')")
                return
            }
            let picker = UIImagePickerController()
            picker.sourceType = .camera
            picker.cameraDevice = (mode == "selfie") ? .front : .rear
            picker.delegate = self
            picker.modalPresentationStyle = .fullScreen
            self.eval("(function(){window.__brisIosCamInput=document.getElementById('selfieFile');})()")
            vc.present(picker, animated: true)
        }
    }

    func imagePickerController(_ picker: UIImagePickerController, didFinishPickingMediaWithInfo info: [UIImagePickerController.InfoKey: Any]) {
        picker.dismiss(animated: true) { [weak self] in
            guard let self = self else { return }
            guard let image = info[.originalImage] as? UIImage else {
                self.eval("window.__brisNativeCameraCallback && window.__brisNativeCameraCallback(false,'','error')")
                return
            }
            let maxDim: CGFloat = 1600
            let scale = min(1, maxDim / max(image.size.width, image.size.height))
            let size = CGSize(width: image.size.width * scale, height: image.size.height * scale)
            UIGraphicsBeginImageContextWithOptions(size, true, 1)
            image.draw(in: CGRect(origin: .zero, size: size))
            let resized = UIGraphicsGetImageFromCurrentImageContext() ?? image
            UIGraphicsEndImageContext()
            guard let data = resized.jpegData(compressionQuality: 0.82) else {
                self.eval("window.__brisNativeCameraCallback && window.__brisNativeCameraCallback(false,'','error')")
                return
            }
            let dataUrl = "data:image/jpeg;base64," + data.base64EncodedString()
            // 回传后由页面 shim 写入当前拍照输入并派发 change
            self.eval("window.__brisNativeCameraCallback && window.__brisNativeCameraCallback(true,\(self.jsQuote(dataUrl)),'')")
        }
    }

    func imagePickerControllerDidCancel(_ picker: UIImagePickerController) {
        picker.dismiss(animated: true) { [weak self] in
            self?.eval("window.__brisNativeCameraCallback && window.__brisNativeCameraCallback(false,'','canceled')")
        }
    }

    private func jsQuote(_ s: String) -> String {
        if let d = try? JSONSerialization.data(withJSONObject: [s]), let arr = String(data: d, encoding: .utf8) {
            return String(arr.dropFirst().dropLast())
        }
        return "\"\""
    }

    // ===================== P1/P3/P5 后台守护 =====================

    func startBackgroundGuard(baseURL: String, rider: String, lang: String, locShare: Bool, navActive: Bool, assigned: [String]) {
        self.baseURL = baseURL
        self.rider = rider
        self.lang = lang
        UserDefaults.standard.set(assigned, forKey: knownAssignedKey)
        knownAssigned = Set(assigned)
        self.navActive = navActive
        if let json = UserDefaults.standard.string(forKey: "bris_nav_state") { loadNavState(json) }
        let status = locationManager.authorizationStatus
        if status == .authorizedAlways || status == .authorizedWhenInUse {
            locationManager.startUpdatingLocation()
        } else {
            locationManager.requestAlwaysAuthorization()
        }
        pollTimer?.invalidate()
        pollTimer = Timer.scheduledTimer(withTimeInterval: 30, repeats: true) { [weak self] _ in self?.pollBundle() }
        heartbeatTimer?.invalidate()
        heartbeatTimer = Timer.scheduledTimer(withTimeInterval: 25, repeats: true) { [weak self] _ in self?.postJSON(path: "/brisstore/api/courier/session/heartbeat", body: nil) { _, _ in } }
        pollBundle()
    }

    func stopBackgroundGuard() {
        pollTimer?.invalidate(); pollTimer = nil
        heartbeatTimer?.invalidate(); heartbeatTimer = nil
        locationManager.stopUpdatingLocation()
    }

    private func cookieHeader() -> String {
        let store = WKWebsiteDataStore.default().httpCookieStore
        var header = ""
        let sem = DispatchSemaphore(value: 0)
        store.getAllCookies { cookies in
            header = cookies.map { "\($0.name)=\($0.value)" }.joined(separator: "; ")
            sem.signal()
        }
        _ = sem.wait(timeout: .now() + 2)
        return header
    }

    private func postJSON(path: String, body: String?, done: @escaping (Int, Data?) -> Void) {
        guard let url = URL(string: baseURL + path) else { done(-1, nil); return }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.setValue(cookieHeader(), forHTTPHeaderField: "Cookie")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue(baseURL, forHTTPHeaderField: "Origin")
        if let body = body {
            req.httpBody = body.data(using: .utf8)
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        }
        URLSession.shared.dataTask(with: req) { data, resp, _ in
            let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
            done(code, data)
        }.resume()
    }

    private func pollBundle() {
        guard let url = URL(string: baseURL + "/brisstore/api/courier/bundle") else { return }
        var req = URLRequest(url: url)
        req.setValue(cookieHeader(), forHTTPHeaderField: "Cookie")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        URLSession.shared.dataTask(with: req) { [weak self] data, resp, _ in
            guard let self = self, let data = data, (resp as? HTTPURLResponse)?.statusCode == 200,
                  let j = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else { return }
            if let ver = j["verification"] as? [String: Any], let rn = ver["rider_name"] as? String, !rn.isEmpty { self.rider = rn }
            let orders = j["orders"] as? [[String: Any]] ?? []
            var assigned = Set<String>()
            for o in orders {
                let no = (o["order_no"] as? String) ?? (o["id"] as? String) ?? ""
                let st = o["status"] as? String ?? ""
                let c = o["courier"] as? String ?? ""
                if !no.isEmpty && st == "assigned" && c == self.rider { assigned.insert(no) }
            }
            let base = self.knownAssigned.isEmpty ? UserDefaults.standard.stringArray(forKey: self.knownAssignedKey) : Array(self.knownAssigned)
            let known = Set(base ?? [])
            let fresh = assigned.subtracting(known)
            self.knownAssigned = assigned
            UserDefaults.standard.set(Array(assigned), forKey: self.knownAssignedKey)
            if !fresh.isEmpty && !known.isEmpty {
                self.notifyNewOrders(Array(fresh).sorted())
            }
            self.drainQueue()
        }.resume()
    }

    private func notifyNewOrders(_ ids: [String]) {
        let content = UNMutableNotificationContent()
        content.title = lang == "en-AU" ? "New order" : (lang == "zh-TW" ? "新訂單提醒" : "新订单提醒")
        content.body = ids.joined(separator: ", ")
        content.sound = .default
        let req = UNNotificationRequest(identifier: "bris-order-\(Date().timeIntervalSince1970)", content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req)
        DispatchQueue.main.async { [weak self] in
            let text = self?.lang == "en-AU" ? "New order assigned" : (self?.lang == "zh-TW" ? "你有新訂單" : "你有新订单")
            self?.speak(text: text, lang: self?.lang ?? "zh-CN", rate: 1, volume: 1, isNav: true)
        }
    }

    private func drainQueue() {
        for entry in OfflineQueueStore.shared.list(limit: 20) {
            postJSON(path: entry.path, body: entry.body) { [weak self] code, _ in
                if code >= 200 && code < 300 { OfflineQueueStore.shared.remove(id: entry.id) }
                else if code >= 400 && code < 500 && code != 408 && code != 429 { OfflineQueueStore.shared.remove(id: entry.id) }
                else { OfflineQueueStore.shared.bump(entry.id) }
                _ = self
            }
        }
    }

    // ===================== 定位 / 导航续播（P3） =====================

    private func loadNavState(_ json: String) {
        guard let data = json.data(using: .utf8),
              let j = try? JSONSerialization.jsonObject(with: data) as? [String: Any],
              (j["active"] as? Bool) == true,
              let coords = j["coords"] as? [[Double]], coords.count >= 2 else {
            DispatchQueue.main.async { self.navActive = false }
            return
        }
        navMuted = (j["muted"] as? Bool) ?? false
        navArriveRadius = (j["arriveRadius"] as? Double) ?? 120
        navLat0 = coords[0][0]; navLng0 = coords[0][1]
        let cosLat = cos(navLat0 * .pi / 180)
        navX = []; navY = []; navCum = []; var cum = 0.0
        for (i, c) in coords.enumerated() {
            let x = (c[1] - navLng0) * 111320.0 * cosLat
            let y = (c[0] - navLat0) * 110540.0
            if i > 0 { cum += hypot(x - navX[i - 1], y - navY[i - 1]) }
            navX.append(x); navY.append(y); navCum.append(cum)
        }
        navStepsAlong = []; navStepText = []
        for st in (j["steps"] as? [[String: Any]] ?? []) {
            if let a = st["along"] as? Double, let t = st["text"] as? String, !t.isEmpty { navStepsAlong.append(a); navStepText.append(t) }
        }
        navStops = []
        let stopAlong = j["stopAlong"] as? [Double] ?? []
        for (i, s) in (j["stops"] as? [[String: Any]] ?? []).enumerated() {
            let lat = (s["lat"] as? Double) ?? 0, lng = (s["lng"] as? Double) ?? 0
            let along = i < stopAlong.count ? stopAlong[i] : -1
            navStops.append((lat, lng, along, (s["label"] as? String) ?? ""))
        }
        navNextStep = 0; navNextStop = 0
        DispatchQueue.main.async { self.navActive = true }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        let now = Date()
        if now.timeIntervalSince(lastFixAt) < 1.0 { return }
        lastFixAt = now
        // P1b 位置共享：开启时上报轨迹（每次一个点）
        // （locShare 开关由壳决定是否调用 enableLocationSharing(true)）
        if locationSharingEnabled {
            let point: [String: Any] = [
                "clientPointId": UUID().uuidString,
                "lat": loc.coordinate.latitude,
                "lng": loc.coordinate.longitude,
                "recordedAt": ISO8601DateFormatter.bris.string(from: now),
                "accuracyM": loc.horizontalAccuracy,
                "speedMps": max(0, loc.speed),
                "heading": loc.course >= 0 ? loc.course : 0
            ]
            if let data = try? JSONSerialization.data(withJSONObject: ["source": "gps", "points": [point]]),
               let body = String(data: data, encoding: .utf8) {
                postJSON(path: "/brisstore/api/courier/location/track", body: body) { _, _ in }
            }
        }
        guard navActive, !navX.isEmpty else { return }
        navOnFix(lat: loc.coordinate.latitude, lng: loc.coordinate.longitude, now: now)
    }

    var locationSharingEnabled = false

    private func navOnFix(lat: Double, lng: Double, now: Date) {
        let cosLat = cos(navLat0 * .pi / 180)
        let px = (lng - navLng0) * 111320.0 * cosLat
        let py = (lat - navLat0) * 110540.0
        var bestD2 = Double.greatestFiniteMagnitude, along = 0.0
        let n = navX.count
        if n >= 2 {
            for i in 0..<(n - 1) {
                let ax = navX[i], ay = navY[i]
                let dx = navX[i + 1] - ax, dy = navY[i + 1] - ay
                let len2 = dx * dx + dy * dy
                let t = len2 <= 0 ? 0 : max(0, min(1, ((px - ax) * dx + (py - ay) * dy) / len2))
                let qx = ax + dx * t, qy = ay + dy * t
                let d2 = (px - qx) * (px - qx) + (py - qy) * (py - qy)
                if d2 < bestD2 { bestD2 = d2; along = navCum[i] + sqrt(len2) * t }
            }
        }
        let lateral = sqrt(bestD2)
        if lateral > 90 {
            if offRouteSince == nil { offRouteSince = now }
            else if now.timeIntervalSince(offRouteSince!) > 10, now.timeIntervalSince(lastOffRouteSpeak) > 60 {
                lastOffRouteSpeak = now
                speakNav(tr("您已偏离路线，请返回路线", "您已偏離路線，請返回路線", "You are off route. Please return to the route."))
            }
        } else { offRouteSince = nil }
        while navNextStop < navStops.count {
            let s = navStops[navNextStop]
            let d = CLLocation(latitude: lat, longitude: lng).distance(from: CLLocation(latitude: s.lat, longitude: s.lng))
            if d <= navArriveRadius || (s.along > 0 && along > s.along + 100) {
                speakNav(tr("已到达 \(s.label)", "已到達 \(s.label)", "You have arrived at \(s.label)"))
                navNextStop += 1
                return
            }
            break
        }
        var i = navNextStep
        while i < navStepsAlong.count {
            let rem = navStepsAlong[i] - along
            if rem < -80 { i += 1; continue }
            if rem <= 280 { speakNav(navStepText[i]); i += 1 }
            break
        }
        navNextStep = i
    }

    private func speakNav(_ text: String) {
        guard !navMuted else { return }
        DispatchQueue.main.async { [weak self] in self?.speak(text: text, lang: self?.lang ?? "zh-CN", rate: 1, volume: 1, isNav: true) }
    }

    private func tr(_ zh: String, _ tw: String, _ en: String) -> String {
        if lang == "zh-TW" { return tw }
        if lang == "en-AU" { return en }
        return zh
    }

    // 前台通知（App 在前台也展示新单横幅）
    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification, withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        completionHandler([.banner, .sound])
    }
}

/// P5 离线队列：JSON 文件持久化（App 重启后仍在），与 Android SQLite 同语义：去重、上限 300、重试计数
final class OfflineQueueStore {
    static let shared = OfflineQueueStore()
    struct Entry: Codable { var id: Int; var origin: String; var path: String; var body: String; var attempts: Int }
    private var items: [Entry] = []
    private let fileURL: URL = {
        let dir = FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0]
        return dir.appendingPathComponent("bris_offline_queue.json")
    }()

    init() { load() }

    private func load() {
        if let d = try? Data(contentsOf: fileURL), let arr = try? JSONDecoder().decode([Entry].self, from: d) { items = arr }
    }

    private func save() { if let d = try? JSONEncoder().encode(items) { try? d.write(to: fileURL) } }

    func enqueue(origin: String, path: String, body: String) {
        if items.contains(where: { $0.origin == origin && $0.path == path && $0.body == body }) { return }
        let nextId = (items.map { $0.id }.max() ?? 0) + 1
        items.append(Entry(id: nextId, origin: origin, path: path, body: body, attempts: 0))
        if items.count > 300 { items.removeFirst(items.count - 300) }
        save()
    }

    func list(limit: Int) -> [Entry] { Array(items.prefix(limit)) }

    func remove(id: Int) { items.removeAll { $0.id == id }; save() }

    func bump(_ id: Int) {
        if let i = items.firstIndex(where: { $0.id == id }) {
            items[i].attempts += 1
            if items[i].attempts > 60 { items.remove(at: i) }
            save()
        }
    }
}

extension ISO8601DateFormatter {
    static let bris: ISO8601DateFormatter = {
        let f = ISO8601DateFormatter()
        f.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        return f
    }()
}