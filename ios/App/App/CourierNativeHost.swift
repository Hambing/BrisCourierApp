// CourierNativeHost.swift —— iOS 原生桥宿主（对应 Android MainActivity 的原生桥 + 生命周期 + 守护启停）
// - WKScriptMessageHandler("brisNative") 接收注入 JS 的消息：
//   scan.start / tts.speak / tts.stop / camera.capture / nav.syncState / queue.enqueue / state.report / page.loaded / app.openExternal
// - attach 时注入 CourierBridgeJS.pageBridge（documentEnd、仅主帧、脚本内部再判断 https + /brisstore/courier）
// - 前后台切换：退后台 0.7s 后镜像 Cookie、检查当前页与 bris_courier Cookie 并采集页面状态 → 启动 CourierGuard；
//   回前台停守护、回填 Cookie、每 8s 重放离线队列
// - 通知权限：启动申请 UNUserNotificationCenter [.alert, .sound, .badge]，前台也展示横幅与声音

import Foundation
import UIKit
import WebKit
import UserNotifications

final class CourierNativeHost: NSObject, WKScriptMessageHandler, UNUserNotificationCenterDelegate {

    static let shared = CourierNativeHost()

    private weak var webView: WKWebView?
    private weak var viewController: UIViewController?

    private var attached = false
    private var observersAdded = false
    private var notifRequested = false

    private var scanPending = false
    private var cameraPending = false
    private var cachedState: [String: Any] = [:]
    private var lastUA = ""

    private let fgTts = CourierTts()
    private var queueTimer: Timer?
    private var bgWorkItem: DispatchWorkItem?

    // 首次启动上报（对应 Android reportFirstLaunchIfNeeded）
    private let installReportQueue = DispatchQueue(label: "me.happin.briscourier.install-report")
    private var installReportInFlight = Set<String>()

    private override init() {
        super.init()
    }

    // MARK: - 接入（由 CourierBridgeViewController.capacitorDidLoad 调用）

    func attach(webView: WKWebView, viewController: UIViewController) {
        DispatchQueue.main.async {
            self.attachOnMain(webView: webView, viewController: viewController)
        }
    }

    private func attachOnMain(webView: WKWebView, viewController: UIViewController) {
        self.webView = webView
        self.viewController = viewController

        if !attached {
            attached = true
            let ucc = webView.configuration.userContentController
            ucc.add(self, name: "brisNative")
            let script = WKUserScript(source: CourierBridgeJS.pageBridge,
                                      injectionTime: .atDocumentEnd,
                                      forMainFrameOnly: true)
            ucc.addUserScript(script)
            // 若接入时当前文档已加载过（不是新文档），补注入一次；脚本自身幂等（__brisIosPageBridgeInstalled）
            webView.evaluateJavaScript(CourierBridgeJS.pageBridge, completionHandler: nil)
        }

        if !observersAdded {
            observersAdded = true
            let nc = NotificationCenter.default
            nc.addObserver(self, selector: #selector(onDidEnterBackground), name: UIApplication.didEnterBackgroundNotification, object: nil)
            nc.addObserver(self, selector: #selector(onWillEnterForeground), name: UIApplication.willEnterForegroundNotification, object: nil)
            nc.addObserver(self, selector: #selector(onDidBecomeActive), name: UIApplication.didBecomeActiveNotification, object: nil)
        }

        UNUserNotificationCenter.current().delegate = self
        if !notifRequested {
            notifRequested = true
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound, .badge]) { _, _ in }
        }
    }

    // MARK: - JS → 原生

    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.name == "brisNative", let body = message.body as? [String: Any] else { return }
        let name = body["name"] as? String ?? ""
        switch name {
        case "scan.start":
            launchScan()
        case "tts.speak":
            let text = body["text"] as? String ?? ""
            let lang = body["lang"] as? String ?? ""
            let rate = (body["rate"] as? NSNumber)?.floatValue ?? 1
            let volume = (body["volume"] as? NSNumber)?.floatValue ?? 1
            let id = (body["id"] as? NSNumber)?.intValue ?? 0
            DispatchQueue.main.async {
                self.fgTts.speak(text: text, lang: lang, rate: rate, volume: volume, id: id) { rid, ok in
                    DispatchQueue.main.async { self.deliverTtsDone(rid, ok) }
                }
            }
        case "tts.stop":
            DispatchQueue.main.async { self.fgTts.stop() }
        case "camera.capture":
            launchCamera(mode: body["mode"] as? String ?? "photo")
        case "nav.syncState":
            let json = body["json"] as? String ?? ""
            DispatchQueue.main.async {
                UserDefaults.standard.set(json, forKey: "bris_nav_state")
            }
        case "queue.enqueue":
            let origin = body["origin"] as? String ?? ""
            let path = body["path"] as? String ?? ""
            let payload = body["body"] as? String ?? ""
            OfflineQueueStore.shared.enqueue(origin: origin, path: path, body: payload)
        case "state.report":
            if let s = body["state"] as? String,
               let d = s.data(using: .utf8),
               let obj = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any] {
                cachedState = obj
            }
        case "page.loaded":
            let href = body["href"] as? String ?? ""
            let ua = body["ua"] as? String ?? ""
            if !ua.isEmpty { lastUA = ua }
            handlePageLoaded(href: href)
        case "app.openExternal":
            // 壳内「检查更新 / 重新安装」等外部链接：必须用系统 Safari 打开（WKWebView 内装不了 OTA / 免费自签流程）
            guard let raw = body["url"] as? String,
                  let url = URL(string: raw),
                  let scheme = url.scheme?.lowercased(), scheme == "https" else { return }
            DispatchQueue.main.async {
                UIApplication.shared.open(url, options: [:], completionHandler: nil)
            }
        default:
            break
        }
    }

    private func handlePageLoaded(href: String) {
        guard let url = URL(string: href),
              let origin = CourierCookieMirror.originString(from: url),
              url.path.hasPrefix("/brisstore/courier") else { return }
        // 对应 Android onCourierPageLoaded：页面加载后镜像登录相关 Cookie，并上报首次启动（每个站点每个版本成功上报一次）
        CourierCookieMirror.shared.mirror(origin: origin, completion: nil)
        reportFirstLaunchIfNeeded(origin: origin)
    }

    // MARK: - App 首次启动 / 升级后首次启动上报

    private func appVersionString() -> String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? ""
    }

    private func appBuildString() -> String {
        (Bundle.main.infoDictionary?["CFBundleVersion"] as? String) ?? ""
    }

    private func iosDeviceIdentifier() -> String {
        var info = utsname()
        uname(&info)
        let mirror = Mirror(reflecting: info.machine)
        let identifier = mirror.children.reduce("") { acc, element in
            guard let value = element.value as? Int8, value != 0 else { return acc }
            return acc + String(UnicodeScalar(UInt8(value)))
        }
        return identifier.isEmpty ? "iPhone" : identifier
    }

    /// POST {origin}/brisapp/api/install/report；installId 存 UserDefaults 长期保留；不采集 IMEI/手机号等敏感信息。
    /// 仅在进入脚夫端页面后触发，失败不提示，下次打开页面自动重试。
    private func reportFirstLaunchIfNeeded(origin: String) {
        let version = appVersionString()
        let build = appBuildString()
        let reportedKey = "bris_install_reported_" + origin
        let defaults = UserDefaults.standard
        if (defaults.string(forKey: reportedKey) ?? "") == version { return }

        let flightKey = origin + "|" + version
        var proceed = false
        var installId = ""
        installReportQueue.sync {
            if (defaults.string(forKey: reportedKey) ?? "") == version { return }
            if installReportInFlight.contains(flightKey) { return }
            installReportInFlight.insert(flightKey)
            if let existing = defaults.string(forKey: "bris_install_id"), !existing.isEmpty {
                installId = existing
            } else {
                installId = UUID().uuidString
                defaults.set(installId, forKey: "bris_install_id")
            }
            proceed = true
        }
        guard proceed else { return }
        guard let url = URL(string: origin + "/brisapp/api/install/report") else {
            installReportQueue.async { self.installReportInFlight.remove(flightKey) }
            return
        }
        let payload: [String: Any] = [
            "installId": installId,
            "platform": "ios",
            "version": version,
            "versionCode": Int(build) ?? 0,
            "build": build,
            "appVersion": version,
            "appBuild": build,
            "deviceModel": iosDeviceIdentifier(),
            "osVersion": "iOS " + UIDevice.current.systemVersion,
            "channel": "app"
        ]
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 12
        req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue("BRIS-CourierApp" + (version.isEmpty ? "" : "/" + version) + " (iOS)", forHTTPHeaderField: "User-Agent")
        req.httpBody = try? JSONSerialization.data(withJSONObject: payload, options: [])
        URLSession.shared.dataTask(with: req) { [weak self] _, response, _ in
            defer { self?.installReportQueue.async { self?.installReportInFlight.remove(flightKey) } }
            if let http = response as? HTTPURLResponse, http.statusCode >= 200, http.statusCode < 300 {
                defaults.set(version, forKey: reportedKey)
            }
        }.resume()
    }

    // MARK: - 原生扫码

    private func launchScan() {
        DispatchQueue.main.async {
            if self.scanPending { return }
            guard let host = self.topViewController() else {
                self.deliverScan(ok: false, code: "", reason: "error")
                return
            }
            self.scanPending = true
            let vc = CourierScanViewController()
            vc.modalPresentationStyle = .fullScreen
            vc.onFinish = { [weak self] ok, code, reason in
                guard let self = self else { return }
                DispatchQueue.main.async {
                    self.scanPending = false
                    self.deliverScan(ok: ok, code: code, reason: reason)
                }
            }
            host.present(vc, animated: true, completion: nil)
        }
    }

    private func deliverScan(ok: Bool, code: String, reason: String) {
        let js = "window.__brisNativeScanCallback && window.__brisNativeScanCallback("
            + (ok ? "true" : "false") + "," + Self.jsString(code) + "," + Self.jsString(reason) + ")"
        evalJS(js)
    }

    // MARK: - 原生相机

    private func launchCamera(mode: String) {
        DispatchQueue.main.async {
            if self.cameraPending { return }
            guard let host = self.topViewController() else {
                self.deliverCamera(ok: false, dataUrl: "", reason: "error")
                return
            }
            self.cameraPending = true
            let vc = CourierCameraViewController(selfie: mode == "selfie")
            vc.modalPresentationStyle = .fullScreen
            vc.onFinish = { [weak self] ok, dataUrl, reason in
                guard let self = self else { return }
                DispatchQueue.main.async {
                    self.cameraPending = false
                    self.deliverCamera(ok: ok, dataUrl: dataUrl, reason: reason)
                }
            }
            host.present(vc, animated: true, completion: nil)
        }
    }

    private func deliverCamera(ok: Bool, dataUrl: String, reason: String) {
        let js = "window.__brisNativeCameraCallback && window.__brisNativeCameraCallback("
            + (ok ? "true" : "false") + "," + Self.jsString(dataUrl) + "," + Self.jsString(reason) + ")"
        evalJS(js)
    }

    // MARK: - TTS 回调

    private func deliverTtsDone(_ id: Int, _ ok: Bool) {
        evalJS("window.__brisTtsFinish && window.__brisTtsFinish(\(id),\(ok ? "true" : "false"))")
    }

    // MARK: - JS 工具

    private func evalJS(_ js: String) {
        DispatchQueue.main.async {
            self.webView?.evaluateJavaScript(js, completionHandler: nil)
        }
    }

    private static func jsString(_ s: String) -> String {
        if let d = try? JSONSerialization.data(withJSONObject: [s], options: []),
           let str = String(data: d, encoding: .utf8), str.count >= 2 {
            return String(str.dropFirst().dropLast())
        }
        return "\"\""
    }

    private func topViewController() -> UIViewController? {
        var top: UIViewController? = viewController
        while let p = top?.presentedViewController {
            top = p
        }
        return top
    }

    // MARK: - 生命周期

    @objc private func onDidEnterBackground() {
        bgWorkItem?.cancel()
        stopQueueTimer()
        // 退后台先镜像当前脚夫页 Cookie（对应 Android onPause）
        if let url = webView?.url,
           let origin = CourierCookieMirror.originString(from: url),
           url.path.hasPrefix("/brisstore/courier") {
            CourierCookieMirror.shared.mirror(origin: origin, completion: nil)
        }
        // 延迟 700ms 再判断：扫码/拍照页存在时不启动守护（对应 Android uiHandler.postDelayed(maybeStartGuard, 700)）
        let item = DispatchWorkItem { [weak self] in
            self?.maybeStartGuard()
        }
        bgWorkItem = item
        DispatchQueue.main.asyncAfter(deadline: .now() + 0.7, execute: item)
    }

    @objc private func onWillEnterForeground() {
        bgWorkItem?.cancel()
        bgWorkItem = nil
        CourierGuard.shared.stop()
        CourierCookieMirror.shared.restore(completion: nil)
    }

    @objc private func onDidBecomeActive() {
        bgWorkItem?.cancel()
        bgWorkItem = nil
        CourierGuard.shared.stop()
        CourierCookieMirror.shared.restore(completion: nil)
        startQueueTimer()
        // 回前台立即补跑一次离线队列
        CourierGuard.shared.replayQueueInForeground()
    }

    // MARK: - 退后台启动守护（对应 Android maybeStartGuard / startGuard）

    private func maybeStartGuard() {
        if scanPending || cameraPending { return }
        DispatchQueue.main.async {
            if UIApplication.shared.applicationState != .background { return }
            guard let wv = self.webView, let url = wv.url,
                  let origin = CourierCookieMirror.originString(from: url),
                  url.path.hasPrefix("/brisstore/courier") else { return }
            CourierCookieMirror.shared.header(for: origin) { header in
                DispatchQueue.main.async {
                    if UIApplication.shared.applicationState != .background { return }
                    if self.scanPending || self.cameraPending { return }
                    if !header.contains("bris_courier=") { return }
                    self.collectState { st in
                        DispatchQueue.main.async {
                            if UIApplication.shared.applicationState != .background { return }
                            let locShare = st["locShare"] as? Bool ?? false
                            let rider = st["rider"] as? String ?? ""
                            let lang = st["lang"] as? String ?? "zh-CN"
                            let nav = st["nav"] as? Bool ?? false
                            let assigned = (st["assigned"] as? [Any])?.map { "\($0)" }
                            CourierGuard.shared.start(origin: origin, locShare: locShare, lang: lang,
                                                      rider: rider, navActive: nav, assigned: assigned,
                                                      userAgent: self.lastUA)
                        }
                    }
                }
            }
        }
    }

    /// 退后台采集页面状态：优先 evaluate 兜底脚本（JS_COLLECT_STATE 同款），失败则用最近一次 state.report 缓存
    private func collectState(_ done: @escaping ([String: Any]) -> Void) {
        guard let wv = webView else {
            done(cachedState)
            return
        }
        wv.evaluateJavaScript(CourierBridgeJS.collectState) { [weak self] result, _ in
            DispatchQueue.main.async {
                if let s = result as? String,
                   let d = s.data(using: .utf8),
                   let obj = (try? JSONSerialization.jsonObject(with: d)) as? [String: Any],
                   !obj.isEmpty {
                    self?.cachedState = obj
                    done(obj)
                } else {
                    done(self?.cachedState ?? [:])
                }
            }
        }
    }

    // MARK: - 前台离线队列重放（每 8s）

    private func startQueueTimer() {
        stopQueueTimer()
        let t = Timer(timeInterval: 8.0, repeats: true) { _ in
            if UIApplication.shared.applicationState != .background {
                CourierGuard.shared.replayQueueInForeground()
            }
        }
        RunLoop.main.add(t, forMode: .common)
        queueTimer = t
    }

    private func stopQueueTimer() {
        queueTimer?.invalidate()
        queueTimer = nil
    }

    // MARK: - UNUserNotificationCenterDelegate（前台也展示新单通知）

    func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification,
                                withCompletionHandler completionHandler: @escaping (UNNotificationPresentationOptions) -> Void) {
        if #available(iOS 14.0, *) {
            completionHandler([.banner, .sound, .badge])
        } else {
            completionHandler([.alert, .sound])
        }
    }
}