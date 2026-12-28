// CourierGuard.swift —— 后台守护（对应 Android CourierGuardService.java）
// P1 会话保活 + 新单通知：25s 心跳、按 refreshSeconds（10~300s）轮询 bundle，新派 assigned 订单 → 本地通知 + 语音
// P3 锁屏/后台导航续播：读取页面写入的导航快照（bris_nav_state），原生定位投影沿程里程，播报转向/到站/偏航
// P1b 驾驶模式位置续传：位置共享开启时按 rules.location 间隔上报 track
// P5 弱网写队列：重放离线队列（JSON 持久化，语义同 Android OfflineQueue）
//
// 并发模型（避免阻塞主线程）：
//  - control 串行队列：拥有全部可变状态（running/baseUrl/lang/rider/locShare/locationEnabled/navActive/interval/refresh/点位缓冲/导航解析状态）
//  - worker 串行队列：所有 HTTP 请求（同步等待信号量）、bundle 轮询、位置上传、队列重放
//  - timerQueue：DispatchSourceTimer 定时器（到点后切到 control 检查 running 再派发）
//  - 主线程：CLLocationManager（delegate 回调）、UIApplication 后台任务
// 规则：worker 可 control.sync 读快照；control 只向 worker / main 异步派发；不反向同步等待。

import Foundation
import UIKit
import CoreLocation
import UserNotifications

final class CourierGuard: NSObject, CLLocationManagerDelegate {

    static let shared = CourierGuard()

    // MARK: - 常量（与 Android CourierGuardService 一致）

    private let HEARTBEAT_SEC: TimeInterval = 25
    private let MAX_QUEUE = 300
    private let API_BUNDLE = "/brisstore/api/courier/bundle"
    private let API_TRACK = "/brisstore/api/courier/location/track"
    private let API_HEARTBEAT = "/brisstore/api/courier/session/heartbeat"
    private let defaultsNavKey = "bris_nav_state"
    private let assignedKeyPrefix = "bris_guard_assigned:"

    // MARK: - 状态（仅 control 队列访问）

    private let control = DispatchQueue(label: "me.happin.briscourier.guard.control")
    private let worker = DispatchQueue(label: "me.happin.briscourier.guard.worker")
    private let timerQueue = DispatchQueue(label: "me.happin.briscourier.guard.timer")

    private var running = false
    private var baseUrl = ""
    private var userAgent = ""
    private var lang = "zh-CN"
    private var rider = ""
    private var locShare = false
    private var locationEnabled = false
    private var navActive = false
    private var intervalMs: Int64 = 15000
    private var refreshMs: Int64 = 30000

    private var pointQueue: [[String: Any]] = []
    private var lastBufferedAt: Int64 = 0
    private var lastLat = Double.nan
    private var lastLng = Double.nan

    // 导航快照解析状态
    private var navMuted = false
    private var navX: [Double] = []
    private var navY: [Double] = []
    private var navCum: [Double] = []
    private var navLat0 = 0.0
    private var navLng0 = 0.0
    private var navSteps: [(along: Double, text: String)] = []
    private var navStops: [(lat: Double, lng: Double, along: Double)] = []
    private var navStopLabel: [String] = []
    private var navNextStep = 0
    private var navNextStop = 0
    private var navArriveRadius = 120.0
    private var navAlong = -1.0
    private var navSegHint = 0
    private var offRouteSince: Int64 = 0
    private var lastOffRouteSpeak: Int64 = 0

    // MARK: - 其他（各自由单一线程/队列访问）

    private let tts = CourierTts()                 // 守护专用 TTS 实例（与前台桥互不打断，同 Android 两个 TtsEngine）
    private var timers: [String: DispatchSourceTimer] = [:]   // timerQueue
    private var locationManager: CLLocationManager?           // main
    private var bgTask: UIBackgroundTaskIdentifier = .invalid // main
    private var notifSeq = 0                                  // worker

    private override init() {
        super.init()
    }

    // MARK: - 对外入口（host 调用）

    /// 退后台后由 host 在 0.7s 后调用（state 来自页面 state.report / 兜底采集）
    func start(origin: String, locShare: Bool, lang: String, rider: String, navActive: Bool, assigned: [String]?, userAgent: String) {
        control.async {
            self.startLocked(origin: origin, locShare: locShare, lang: lang, rider: rider,
                             navActive: navActive, assigned: assigned, userAgent: userAgent)
        }
    }

    /// 回前台停守护（对应 Android MainActivity.onResume → stopService）
    func stop() {
        control.async { self.stopLocked() }
    }

    // MARK: - 启停（control）

    private func startLocked(origin: String, locShare: Bool, lang: String, rider: String,
                             navActive: Bool, assigned: [String]?, userAgent: String) {
        if origin.isEmpty { return }
        let firstStart = !running
        baseUrl = origin
        self.locShare = locShare
        self.navActive = navActive
        if !lang.isEmpty { self.lang = lang }
        if !rider.isEmpty { self.rider = rider }
        if let a = assigned { saveAssignedLocked(origin, Set(a)) }
        if !userAgent.isEmpty { self.userAgent = userAgent }
        if !firstStart { return }

        running = true
        locationEnabled = locShare
        if navActive { loadNavStateLocked() }
        DispatchQueue.main.async { self.beginBgTaskMain() }

        worker.async { [weak self] in
            guard let self = self else { return }
            if !self.isRunning() { return }
            self.pollBundle(initial: true)
            if !self.isRunning() { return }
            self.control.async {
                if !self.running { return }
                if self.locationEnabled || self.navActive {
                    DispatchQueue.main.async { self.startLocationOnMain() }
                }
                self.scheduleAllTimersLocked()
            }
            self.sendHeartbeat()
        }
    }

    private func stopLocked() {
        if !running { return }
        running = false
        cancelAllTimers()
        DispatchQueue.main.async { self.stopLocationOnMain() }
        DispatchQueue.main.async { self.endBgTaskMain() }
        tts.stopSilently()
        pointQueue.removeAll()
        locationEnabled = false
        navActive = false
        navMuted = false
        navX = []; navY = []; navCum = []
        navSteps = []; navStops = []; navStopLabel = []
        navNextStep = 0; navNextStop = 0
        navArriveRadius = 120; navAlong = -1; navSegHint = 0
        offRouteSince = 0; lastOffRouteSpeak = 0
        lastLat = .nan; lastLng = .nan; lastBufferedAt = 0
    }

    private func isRunning() -> Bool {
        return control.sync { running }
    }

    // MARK: - 定时器

    private func makeTimer(_ key: String, after: TimeInterval, every: TimeInterval?, _ handler: @escaping () -> Void) {
        timerQueue.async {
            self.timers[key]?.cancel()
            let t = DispatchSource.makeTimerSource(queue: self.timerQueue)
            if let every = every {
                t.schedule(deadline: .now() + after, repeating: every, leeway: .milliseconds(250))
            } else {
                t.schedule(deadline: .now() + after, leeway: .milliseconds(250))
            }
            t.setEventHandler { [weak self] in
                guard let self = self else { return }
                self.control.async {
                    if self.running { handler() }
                }
            }
            self.timers[key] = t
            t.resume()
        }
    }

    private func cancelTimer(_ key: String) {
        timerQueue.async {
            self.timers[key]?.cancel()
            self.timers[key] = nil
        }
    }

    private func cancelAllTimers() {
        timerQueue.async {
            for (_, t) in self.timers { t.cancel() }
            self.timers.removeAll()
        }
    }

    private func scheduleAllTimersLocked() {
        let intervalSec = Double(intervalMs) / 1000.0
        let refreshSec = Double(refreshMs) / 1000.0
        makeTimer("upload", after: min(intervalSec, 5.0), every: intervalSec) { [weak self] in
            guard let self = self else { return }
            if self.locationEnabled { self.worker.async { self.uploadPending() } }
        }
        makeTimer("heartbeat", after: HEARTBEAT_SEC, every: HEARTBEAT_SEC) { [weak self] in
            guard let self = self else { return }
            self.worker.async { self.sendHeartbeat() }
        }
        makeTimer("poll", after: refreshSec, every: refreshSec) { [weak self] in
            guard let self = self else { return }
            self.worker.async { self.pollBundle(initial: false) }
        }
        makeTimer("queue", after: 6.0, every: 8.0) { [weak self] in
            guard let self = self else { return }
            self.worker.async { self.drainOfflineQueue() }
        }
    }

    private func rescheduleUploadTimerLocked() {
        let intervalSec = Double(intervalMs) / 1000.0
        makeTimer("upload", after: intervalSec, every: intervalSec) { [weak self] in
            guard let self = self else { return }
            if self.locationEnabled { self.worker.async { self.uploadPending() } }
        }
    }

    private func reschedulePollTimerLocked() {
        let refreshSec = Double(refreshMs) / 1000.0
        makeTimer("poll", after: refreshSec, every: refreshSec) { [weak self] in
            guard let self = self else { return }
            self.worker.async { self.pollBundle(initial: false) }
        }
    }

    // MARK: - P1 轮询 bundle / 新单通知（worker）

    private func pollBundle(initial: Bool) {
        let origin = control.sync { baseUrl }
        if origin.isEmpty { return }
        let r = http(origin, "GET", API_BUNDLE, nil)
        if r.code == 401 || r.code == 403 {
            stop()
            return
        }
        if r.code != 200 { return }
        guard let data = r.body.data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return }
        if let ok = jBool(j["ok"]), ok == false { return }

        if let cfg = j["config"] as? [String: Any], let rules = cfg["rules"] as? [String: Any] {
            let courier = rules["courier"] as? [String: Any]
            var rs = jInt(courier?["refreshSeconds"]) ?? 30
            rs = max(10, min(300, rs))
            let newMs = rs * 1000
            control.sync {
                if newMs != refreshMs {
                    refreshMs = newMs
                    if running { reschedulePollTimerLocked() }
                }
                applyLocationRulesLocked(rules)
            }
        }

        if let ver = j["verification"] as? [String: Any],
           let rn = jStr(ver["rider_name"]), !rn.isEmpty {
            control.sync { rider = rn }
        }
        let riderNow = control.sync { rider }
        if riderNow.isEmpty { return }

        var assigned = Set<String>()
        if let orders = j["orders"] as? [Any] {
            for case let o as [String: Any] in orders {
                let no = jStr(o["order_no"]) ?? jStr(o["id"]) ?? ""
                let st = jStr(o["status"]) ?? ""
                let c = jStr(o["courier"]) ?? ""
                if !no.isEmpty && st == "assigned" && riderNow == c {
                    assigned.insert(no)
                }
            }
        }
        let knownOpt: Set<String>? = control.sync { loadAssignedLocked(origin) }
        guard var known = knownOpt else {
            control.sync { saveAssignedLocked(origin, assigned) }
            return
        }
        let fresh = assigned.filter { !known.contains($0) }
        if !fresh.isEmpty {
            known.formUnion(fresh)
            control.sync { saveAssignedLocked(origin, known) }
            notifyNewOrders(Array(fresh))
        } else if assigned != known {
            control.sync { saveAssignedLocked(origin, assigned) }
        }
    }

    private func notifyNewOrders(_ ids: [String]) {
        if ids.isEmpty { return }
        let (langNow, muted) = control.sync { (lang, navMuted) }
        let title = tr("新订单提醒", "新訂單提醒", "New order", langNow)
        let joined = ids.joined(separator: ", ")
        let body = tr(joined + " 已派给你，共 \(ids.count) 单，请打开 App 查看",
                      joined + " 已派給你，共 \(ids.count) 單，請打開 App 查看",
                      joined + " assigned · \(ids.count) order(s). Tap to open.",
                      langNow)
        let content = UNMutableNotificationContent()
        content.title = title
        content.body = body
        content.sound = .default
        let seq = notifSeq % 20
        notifSeq += 1
        let req = UNNotificationRequest(identifier: "bris-order-\(seq)-\(Int(Date().timeIntervalSince1970 * 1000))",
                                        content: content, trigger: nil)
        UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)

        if !muted {
            let voice = tr("你有新订单，共 \(ids.count) 单", "你有新訂單，共 \(ids.count) 單", "New order assigned. \(ids.count) order(s).", langNow)
            tts.speakBackground(text: voice, lang: langNow, rate: 1, volume: 1)
        }
    }

    private func loadAssignedLocked(_ origin: String) -> Set<String>? {
        guard let s = UserDefaults.standard.string(forKey: assignedKeyPrefix + origin),
              let data = s.data(using: .utf8),
              let arr = (try? JSONSerialization.jsonObject(with: data)) as? [Any] else { return nil }
        var set = Set<String>()
        for v in arr { if let str = jStr(v) { set.insert(str) } }
        return set
    }

    private func saveAssignedLocked(_ origin: String, _ set: Set<String>) {
        let arr = Array(set)
        if let data = try? JSONSerialization.data(withJSONObject: arr, options: []),
           let s = String(data: data, encoding: .utf8) {
            UserDefaults.standard.set(s, forKey: assignedKeyPrefix + origin)
        }
    }

    // MARK: - 心跳 / 位置规则（worker / control）

    private func sendHeartbeat() {
        let origin = control.sync { baseUrl }
        if origin.isEmpty { return }
        let r = http(origin, "POST", API_HEARTBEAT, nil)
        if r.code == 401 { stop() }
    }

    /// 仅 control 调用
    private func applyLocationRulesLocked(_ rules: [String: Any]) {
        let loc = rules["location"] as? [String: Any]
        let enabled = jBool(loc?["enabled"]) ?? false
        if !locShare || !enabled {
            if locationEnabled && !navActive {
                locationEnabled = false
                DispatchQueue.main.async { self.stopLocationOnMain() }
            } else if !locShare {
                locationEnabled = false
            }
            return
        }
        let ms = jInt(loc?["uploadIntervalMs"]) ?? 15000
        var clamped = max(3000, min(15000, ms))
        if let delivery = rules["delivery"] as? [String: Any], let fresh0 = jInt(delivery["locationFreshSeconds"]), fresh0 >= 30 {
            let fresh = min(3600, fresh0)
            clamped = min(clamped, fresh * 500)
        }
        clamped = max(3000, clamped)
        let changed = clamped != intervalMs
        intervalMs = clamped
        if changed && running {
            rescheduleUploadTimerLocked()
        }
    }

    private func uploadPending() {
        let (origin, batch, runningNow) = control.sync { (baseUrl, Array(pointQueue.prefix(200)), running) }
        if !runningNow || batch.isEmpty { return }
        let payload: [String: Any] = ["source": "gps", "points": batch]
        guard let data = try? JSONSerialization.data(withJSONObject: payload, options: []),
              let body = String(data: data, encoding: .utf8) else { return }
        let r = http(origin, "POST", API_TRACK, body)
        if r.code == 401 {
            stop()
            return
        }
        if r.code >= 200 && r.code < 300 {
            control.sync {
                let n = min(batch.count, pointQueue.count)
                if n > 0 { pointQueue.removeFirst(n) }
            }
        }
    }

    // MARK: - P5 离线队列重放（worker）

    private func drainOfflineQueue() {
        drainQueue(requireRunning: true)
    }

    /// 前台重放（回前台/每 8s，对应 iOS 无前台服务时由 host 定时驱动；Android 前台由页面自身 fetch 兜底）
    func replayQueueInForeground() {
        worker.async { [weak self] in
            guard let self = self else { return }
            if self.isRunning() { return }
            self.drainQueue(requireRunning: false)
        }
    }

    private func drainQueue(requireRunning: Bool) {
        let entries = OfflineQueueStore.shared.list(limit: 20)
        for e in entries {
            if requireRunning && !isRunning() { break }
            let r = http(e.origin, "POST", e.path, e.body)
            if r.code >= 200 && r.code < 300 {
                OfflineQueueStore.shared.remove(id: e.id)
            } else if r.code == 401 {
                if requireRunning { stop() }
                break
            } else if r.code >= 400 && r.code < 500 && r.code != 408 && r.code != 429 {
                OfflineQueueStore.shared.remove(id: e.id)
            } else {
                OfflineQueueStore.shared.bumpAttempt(id: e.id)
                break
            }
        }
    }

    // MARK: - 定位（main 负责 CLLocationManager，control 负责处理）

    private func startLocationOnMain() {
        if locationManager == nil {
            let m = CLLocationManager()
            m.delegate = self
            m.desiredAccuracy = kCLLocationAccuracyBest
            m.distanceFilter = 5
            m.activityType = .otherNavigation
            locationManager = m
        }
        guard let m = locationManager else { return }
        let want = control.sync { running && (locationEnabled || navActive) }
        if !want { return }
        let st: CLAuthorizationStatus
        if #available(iOS 14.0, *) {
            st = m.authorizationStatus
        } else {
            st = CLLocationManager.authorizationStatus()
        }
        switch st {
        case .notDetermined:
            m.requestWhenInUseAuthorization()
        case .authorizedWhenInUse:
            m.requestAlwaysAuthorization()
            beginUpdatingOnMain(m, always: false)
        case .authorizedAlways:
            beginUpdatingOnMain(m, always: true)
        default:
            break
        }
    }

    private func beginUpdatingOnMain(_ m: CLLocationManager, always: Bool) {
        m.allowsBackgroundLocationUpdates = always
        m.pausesLocationUpdatesAutomatically = false
        m.showsBackgroundLocationIndicator = true
        m.startUpdatingLocation()
        if let l = m.location, Date().timeIntervalSince(l.timestamp) < 120 {
            handleFix(l)
        }
    }

    private func stopLocationOnMain() {
        locationManager?.stopUpdatingLocation()
    }

    @available(iOS 14.0, *)
    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) {
        handleAuthorizationChange()
    }

    func locationManager(_ manager: CLLocationManager, didChangeAuthorization status: CLAuthorizationStatus) {
        if #available(iOS 14.0, *) {} else { handleAuthorizationChange() }
    }

    private func handleAuthorizationChange() {
        control.async {
            if self.running && (self.locationEnabled || self.navActive) {
                DispatchQueue.main.async { self.startLocationOnMain() }
            }
        }
    }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let loc = locations.last else { return }
        handleFix(loc)
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        // 忽略定位失败，等待下一次回调
    }

    private func handleFix(_ loc: CLLocation) {
        let lat = loc.coordinate.latitude
        let lng = loc.coordinate.longitude
        if lat == 0 && lng == 0 { return }
        control.async {
            if !self.running { return }
            let now = Int64(Date().timeIntervalSince1970 * 1000)
            if self.locationEnabled { self.bufferTrackPointLocked(loc, now) }
            if self.navActive { self.navOnFixLocked(lat: lat, lng: lng, now: now) }
        }
    }

    /// 仅 control 调用
    private func bufferTrackPointLocked(_ loc: CLLocation, _ now: Int64) {
        let lat = loc.coordinate.latitude
        let lng = loc.coordinate.longitude
        if lat == lastLat && lng == lastLng && now - lastBufferedAt < 1500 { return }
        var point: [String: Any] = [:]
        point["clientPointId"] = UUID().uuidString
        point["lat"] = round(lat, 7)
        point["lng"] = round(lng, 7)
        point["recordedAt"] = isoUtc(now)
        if loc.horizontalAccuracy >= 0 { point["accuracyM"] = round(loc.horizontalAccuracy, 1) }
        if loc.speed >= 0 { point["speedMps"] = round(loc.speed, 2) }
        if loc.course >= 0 { point["heading"] = round(loc.course, 1) }
        while pointQueue.count >= MAX_QUEUE { pointQueue.removeFirst() }
        pointQueue.append(point)
        lastLat = lat
        lastLng = lng
        lastBufferedAt = now
        if pointQueue.count >= 100 {
            worker.async { [weak self] in self?.uploadPending() }
        }
    }

    // MARK: - P3 导航快照解析与后台续播（control）

    private func loadNavStateLocked() {
        guard let s = UserDefaults.standard.string(forKey: defaultsNavKey), !s.isEmpty,
              let data = s.data(using: .utf8),
              let j = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any],
              (jBool(j["active"]) ?? false) else {
            navActive = false
            return
        }
        navMuted = jBool(j["muted"]) ?? false
        var r = jDouble(j["arriveRadius"]) ?? 120
        if r < 20 || r > 5000 { r = 120 }
        navArriveRadius = r
        guard let coords = j["coords"] as? [Any], coords.count >= 2 else {
            navActive = false
            return
        }
        let n = coords.count
        let first = coords[0] as? [Any] ?? []
        navLat0 = jDouble(first.count > 0 ? first[0] : nil) ?? .nan
        navLng0 = jDouble(first.count > 1 ? first[1] : nil) ?? .nan
        let cosLat = cos(navLat0 * .pi / 180.0)
        navX = [Double](repeating: 0, count: n)
        navY = [Double](repeating: 0, count: n)
        navCum = [Double](repeating: 0, count: n)
        for i in 0..<n {
            let c = coords[i] as? [Any] ?? []
            let cLat = jDouble(c.count > 0 ? c[0] : nil) ?? .nan
            let cLng = jDouble(c.count > 1 ? c[1] : nil) ?? .nan
            navX[i] = (cLng - navLng0) * 111320.0 * cosLat
            navY[i] = (cLat - navLat0) * 110540.0
            if i > 0 {
                navCum[i] = navCum[i - 1] + hypot(navX[i] - navX[i - 1], navY[i] - navY[i - 1])
            }
        }
        navSteps = []
        if let steps = j["steps"] as? [Any] {
            for case let st as [String: Any] in steps {
                let txt = jStr(st["text"]) ?? ""
                if txt.isEmpty { continue }
                let along = jDouble(st["along"]) ?? 0
                navSteps.append((along: along, text: txt))
            }
        }
        navStops = []
        navStopLabel = []
        let stops = j["stops"] as? [Any]
        let stopAlong = j["stopAlong"] as? [Any]
        if let stops = stops {
            for (i, item) in stops.enumerated() {
                guard let s2 = item as? [String: Any] else { continue }
                var along = -1.0
                if let sa = stopAlong, i < sa.count { along = jDouble(sa[i]) ?? -1 }
                let lat = jDouble(s2["lat"]) ?? 0
                let lng = jDouble(s2["lng"]) ?? 0
                navStops.append((lat: lat, lng: lng, along: along))
                navStopLabel.append(jStr(s2["label"]) ?? "")
            }
        }
        navNextStep = 0
        navNextStop = 0
        navAlong = -1
        navSegHint = 0
        offRouteSince = 0
        lastOffRouteSpeak = 0
    }

    /// 投影到路线折线：返回 (along, lateral)，局部平面坐标计算（与 Android navProject 一致）
    private func navProjectLocked(lat: Double, lng: Double) -> (along: Double, lateral: Double)? {
        let n = navX.count
        if n < 2 { return nil }
        let cosLat = cos(navLat0 * .pi / 180.0)
        let px = (lng - navLng0) * 111320.0 * cosLat
        let py = (lat - navLat0) * 110540.0
        var bestD2 = Double.greatestFiniteMagnitude
        var bestAlong = 0.0
        let from = max(0, navSegHint - 40)
        let to = min(n - 1, navSegHint + 40)
        for pass in 0..<2 {
            let a = pass == 0 ? from : 0
            let b = pass == 0 ? to : n - 1
            if a < b {
                for i in a..<b {
                    let ax = navX[i], ay = navY[i]
                    let dx = navX[i + 1] - ax, dy = navY[i + 1] - ay
                    let len2 = dx * dx + dy * dy
                    var t = len2 <= 0 ? 0 : ((px - ax) * dx + (py - ay) * dy) / len2
                    t = max(0, min(1, t))
                    let qx = ax + dx * t, qy = ay + dy * t
                    let d2 = (px - qx) * (px - qx) + (py - qy) * (py - qy)
                    if d2 < bestD2 {
                        bestD2 = d2
                        bestAlong = navCum[i] + sqrt(len2) * t
                        if pass == 0 { navSegHint = i }
                    }
                }
            }
            if bestD2 < 90.0 * 90.0 { break }
        }
        return (bestAlong, sqrt(bestD2))
    }

    private func navOnFixLocked(lat: Double, lng: Double, now: Int64) {
        if navX.isEmpty { return }
        guard let pr = navProjectLocked(lat: lat, lng: lng) else { return }
        let along = pr.along
        let lateral = pr.lateral
        navAlong = along

        // 偏航：偏离 > 90m 持续 10s，播报间隔 60s
        if lateral > 90 {
            if offRouteSince == 0 {
                offRouteSince = now
            } else if now - offRouteSince > 10000 && now - lastOffRouteSpeak > 60000 {
                lastOffRouteSpeak = now
                speakLocked(trLocked("您已偏离路线，请返回路线", "您已偏離路線，請返回路線", "You are off route. Please return to the route."))
            }
        } else {
            offRouteSince = 0
        }

        // 到站：距离 <= arriveRadius 或沿程已过站 +100m
        while navNextStop < navStops.count {
            let st = navStops[navNextStop]
            let d = distMeters(lat, lng, st.lat, st.lng)
            let passed = st.along > 0 && along > st.along + 100
            if d <= navArriveRadius || passed {
                let label = navNextStop < navStopLabel.count ? navStopLabel[navNextStop] : ""
                speakLocked(trLocked("已到达 " + label, "已到達 " + label, "You have arrived at " + label))
                navNextStop += 1
                return
            }
            break
        }

        // 转向：剩余 <= 280m 播报，落后 > 80m 跳过
        var i = navNextStep
        while i < navSteps.count {
            let rem = navSteps[i].along - along
            if rem < -80 {
                navNextStep = i + 1
                i += 1
                continue
            }
            if rem <= 280 {
                speakLocked(navSteps[i].text)
                navNextStep = i + 1
            }
            break
        }
    }

    private func distMeters(_ lat1: Double, _ lng1: Double, _ lat2: Double, _ lng2: Double) -> Double {
        let dLat = (lat2 - lat1) * .pi / 180.0
        let dLng = (lng2 - lng1) * .pi / 180.0
        let a = sin(dLat / 2) * sin(dLat / 2)
            + cos(lat1 * .pi / 180.0) * cos(lat2 * .pi / 180.0) * sin(dLng / 2) * sin(dLng / 2)
        return 6371000.0 * 2 * atan2(sqrt(a), sqrt(1 - a))
    }

    private func tr(_ zh: String, _ tw: String, _ en: String, _ langCode: String) -> String {
        if langCode == "zh-TW" { return tw }
        if langCode == "en-AU" { return en }
        return zh
    }

    /// 用当前页面语言翻译（仅 control 调用）
    private func trLocked(_ zh: String, _ tw: String, _ en: String) -> String {
        return tr(zh, tw, en, lang)
    }

    /// 仅 control 调用
    private func speakLocked(_ text: String) {
        if text.isEmpty || navMuted { return }
        tts.speakBackground(text: text, lang: lang, rate: 1, volume: 1)
    }

    /// 仅 control 调用
    private func announceLocked(_ zh: String, _ tw: String, _ en: String) {
        speakLocked(trLocked(zh, tw, en))
    }

    // MARK: - HTTP（Cookie 复用 WKWebView 会话，对应 Android http()）

    private struct HttpResult {
        let code: Int
        let body: String
    }

    private final class HttpResultBox {
        private let lock = NSLock()
        private var value: HttpResult?
        func set(_ v: HttpResult) { lock.lock(); value = v; lock.unlock() }
        func get() -> HttpResult? { lock.lock(); defer { lock.unlock() }; return value }
    }

    private final class NoRedirectDelegate: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
            completionHandler(nil)
        }
    }

    private lazy var httpSession: URLSession = {
        let cfg = URLSessionConfiguration.ephemeral
        cfg.httpShouldSetCookies = false
        cfg.httpCookieStorage = nil
        cfg.httpCookieAcceptPolicy = .never
        cfg.timeoutIntervalForRequest = 15
        cfg.timeoutIntervalForResource = 20
        cfg.requestCachePolicy = .reloadIgnoringLocalCacheData
        cfg.urlCache = nil
        return URLSession(configuration: cfg, delegate: NoRedirectDelegate(), delegateQueue: nil)
    }()

    private func cookieHeaderSync(_ origin: String) -> String {
        let sem = DispatchSemaphore(value: 0)
        let box = HttpResultBox2()
        CourierCookieMirror.shared.header(for: origin) { h in
            box.value = h
            sem.signal()
        }
        if sem.wait(timeout: .now() + 4) == .timedOut { return "" }
        return box.value
    }

    private final class HttpResultBox2 {
        var value = ""
    }

    private func http(_ origin: String, _ method: String, _ path: String, _ jsonBody: String?) -> HttpResult {
        guard let url = URL(string: origin + path) else { return HttpResult(code: -1, body: "") }
        let cookie = cookieHeaderSync(origin)
        if cookie.isEmpty { return HttpResult(code: 401, body: "") }
        let ua = control.sync { userAgent }
        var req = URLRequest(url: url, cachePolicy: .reloadIgnoringLocalCacheData, timeoutInterval: 15)
        req.httpMethod = method
        req.setValue(cookie, forHTTPHeaderField: "Cookie")
        req.setValue("application/json", forHTTPHeaderField: "Accept")
        req.setValue(origin, forHTTPHeaderField: "Origin")
        req.setValue(origin + "/brisstore/courier/", forHTTPHeaderField: "Referer")
        if !ua.isEmpty { req.setValue(ua, forHTTPHeaderField: "User-Agent") }
        if let jsonBody = jsonBody {
            req.httpBody = jsonBody.data(using: .utf8)
            req.setValue("application/json; charset=utf-8", forHTTPHeaderField: "Content-Type")
        } else if method == "POST" {
            req.httpBody = Data()
        }

        let sem = DispatchSemaphore(value: 0)
        let box = HttpResultBox()
        let task = httpSession.dataTask(with: req) { data, resp, _ in
            let code = (resp as? HTTPURLResponse)?.statusCode ?? -1
            let body = data.flatMap { String(data: $0, encoding: .utf8) } ?? ""
            box.set(HttpResult(code: code, body: body))
            sem.signal()
        }
        task.resume()
        if sem.wait(timeout: .now() + 25) == .timedOut {
            task.cancel()
            return HttpResult(code: -1, body: "")
        }
        return box.get() ?? HttpResult(code: -1, body: "")
    }

    // MARK: - JSON / 数值工具

    private func jBool(_ v: Any?) -> Bool? {
        if let b = v as? Bool { return b }
        if let n = v as? NSNumber { return n.boolValue }
        return nil
    }

    private func jInt(_ v: Any?) -> Int64? {
        if let n = v as? NSNumber { return n.int64Value }
        if let s = v as? String { return Int64(s) }
        return nil
    }

    private func jDouble(_ v: Any?) -> Double? {
        if let n = v as? NSNumber { return n.doubleValue }
        if let s = v as? String { return Double(s) }
        return nil
    }

    private func jStr(_ v: Any?) -> String? {
        if let s = v as? String { return s }
        if let n = v as? NSNumber { return n.stringValue }
        return nil
    }

    private func round(_ v: Double, _ decimals: Int) -> Double {
        let f = pow(10.0, Double(decimals))
        return (v * f).rounded() / f
    }

    private static let isoFormatter: DateFormatter = {
        let fmt = DateFormatter()
        fmt.locale = Locale(identifier: "en_US_POSIX")
        fmt.timeZone = TimeZone(identifier: "UTC")
        fmt.dateFormat = "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'"
        return fmt
    }()

    private func isoUtc(_ millis: Int64) -> String {
        return CourierGuard.isoFormatter.string(from: Date(timeIntervalSince1970: Double(millis) / 1000.0))
    }

    // MARK: - 后台任务（main）

    private func beginBgTaskMain() {
        if bgTask != .invalid { return }
        bgTask = UIApplication.shared.beginBackgroundTask(withName: "bris-courier-guard") { [weak self] in
            self?.endBgTaskMain()
        }
    }

    private func endBgTaskMain() {
        if bgTask != .invalid {
            UIApplication.shared.endBackgroundTask(bgTask)
            bgTask = .invalid
        }
    }
}