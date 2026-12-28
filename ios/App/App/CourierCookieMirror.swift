// CourierCookieMirror.swift —— Cookie 持久化加固（对应 Android MainActivity 的 Cookie 镜像/回填）
// - iOS WKWebView 的 WKHTTPCookieStore 默认持久化；本类额外把登录相关 Cookie 按 origin 镜像到 UserDefaults，
//   启动/回前台时回填缺失项（已有同名 Cookie 不覆盖），字段/前缀/已知站点与 Android 完全一致。
// - 同时提供给后台守护（CourierGuard）拉取按 origin 过滤后的 Cookie 请求头。

import Foundation
import WebKit

final class CourierCookieMirror {

    static let shared = CourierCookieMirror()

    /// 与 Android MainActivity.KNOWN_COURIER_ORIGINS 一致
    static let knownOrigins = [
        "https://bris.one2free.top",
        "https://bris.happin.me",
        "https://bris.ciggyrepublic01.com"
    ]

    /// 与 Android MainActivity.MIRROR_COOKIE_PREFIXES 一致的 Cookie 名
    private static let mirrorNames: Set<String> = [
        "__depoter_ua_vid", "__depoter_ua_pass", "__depoter_bot", "bris_courier"
    ]
    private static let mirrorNamePrefixes = ["__depoter_ua_"]

    private let defaultsKey = "bris_courier_cookie_mirror_v1"
    private let workQueue = DispatchQueue(label: "me.happin.briscourier.cookiemirror")

    private init() {}

    // MARK: - Origin / 路径工具（对应 Android originOf）

    /// https、非 localhost、含端口 → "https://host[:port]"
    static func originString(from url: URL?) -> String? {
        guard let url = url, let scheme = url.scheme?.lowercased(), scheme == "https" else { return nil }
        guard let host = url.host, !host.isEmpty, host.lowercased() != "localhost" else { return nil }
        if let port = url.port {
            return "\(scheme)://\(host):\(port)"
        }
        return "\(scheme)://\(host)"
    }

    /// 只处理脚夫端页面路径 /brisstore/courier*
    static func isCourierPath(_ url: URL?) -> Bool {
        guard let url = url else { return false }
        return url.path.hasPrefix("/brisstore/courier")
    }

    static func isMirroredCookie(name: String) -> Bool {
        if mirrorNames.contains(name) { return true }
        for p in mirrorNamePrefixes {
            if name.hasPrefix(p) { return true }
        }
        return false
    }

    static func domainMatches(cookieDomain: String, host: String) -> Bool {
        var d = cookieDomain.lowercased()
        if d.hasPrefix(".") { d = String(d.dropFirst()) }
        let h = host.lowercased()
        if d.isEmpty { return false }
        return h == d || h.hasSuffix("." + d)
    }

    // MARK: - 镜像

    /// 读取 WKHTTPCookieStore 中该 origin 的登录相关 Cookie 并写入 UserDefaults（按 origin 覆盖保存，与 Android 相同）
    func mirror(origin: String, completion: (() -> Void)? = nil) {
        guard let url = URL(string: origin), let host = url.host else { completion?(); return }
        WKWebsiteDataStore.default().httpCookieStore.getAllCookies { [weak self] cookies in
            guard let self = self else { completion?(); return }
            var pairs: [String] = []
            for c in cookies {
                guard Self.domainMatches(cookieDomain: c.domain, host: host) else { continue }
                guard Self.isMirroredCookie(name: c.name) else { continue }
                pairs.append("\(c.name)=\(c.value)")
            }
            let joined = pairs.joined(separator: "; ")
            self.workQueue.async {
                if !joined.isEmpty {
                    let d = UserDefaults.standard
                    var map = (d.dictionary(forKey: self.defaultsKey) as? [String: String]) ?? [:]
                    map[origin] = joined
                    d.set(map, forKey: self.defaultsKey)
                }
                completion?()
            }
        }
    }

    // MARK: - 回填（启动 / 回前台）

    /// 把镜像的 Cookie 回填到 WKHTTPCookieStore：已有同名 Cookie（同 host）不覆盖，缺失的补回（Path=/; Secure; 1 年有效）
    func restore(completion: (() -> Void)? = nil) {
        workQueue.async { [weak self] in
            guard let self = self else { completion?(); return }
            let d = UserDefaults.standard
            let map = (d.dictionary(forKey: self.defaultsKey) as? [String: String]) ?? [:]
            var origins = Set(Self.knownOrigins)
            for k in map.keys { origins.insert(k) }
            var jobs: [(host: String, name: String, value: String)] = []
            for origin in origins {
                guard let saved = map[origin], !saved.isEmpty else { continue }
                guard let host = URL(string: origin)?.host else { continue }
                for part in saved.split(separator: ";") {
                    let pair = part.trimmingCharacters(in: .whitespacesAndNewlines)
                    guard let eq = pair.firstIndex(of: "=") else { continue }
                    let name = String(pair[pair.startIndex..<eq]).trimmingCharacters(in: .whitespaces)
                    let value = String(pair[pair.index(after: eq)...]).trimmingCharacters(in: .whitespaces)
                    if name.isEmpty { continue }
                    jobs.append((host, name, value))
                }
            }
            if jobs.isEmpty { completion?(); return }

            let store = WKWebsiteDataStore.default().httpCookieStore
            store.getAllCookies { existing in
                var existingByHost: [String: Set<String>] = [:]
                for c in existing {
                    var dom = c.domain.lowercased()
                    if dom.hasPrefix(".") { dom = String(dom.dropFirst()) }
                    existingByHost[dom, default: []].insert(c.name)
                }
                var toSet: [HTTPCookie] = []
                for job in jobs {
                    if existingByHost[job.host.lowercased()]?.contains(job.name) == true { continue }
                    let props: [HTTPCookiePropertyKey: Any] = [
                        .name: job.name,
                        .value: job.value,
                        .domain: job.host,
                        .path: "/",
                        .secure: "TRUE",
                        .expires: Date(timeIntervalSinceNow: 86400 * 365)
                    ]
                    if let cookie = HTTPCookie(properties: props) {
                        toSet.append(cookie)
                    }
                }
                if toSet.isEmpty { completion?(); return }
                let group = DispatchGroup()
                for cookie in toSet {
                    group.enter()
                    store.setCookie(cookie) { group.leave() }
                }
                group.notify(queue: self.workQueue) {
                    completion?()
                }
            }
        }
    }

    // MARK: - 请求头

    /// 按 origin 生成 Cookie 请求头（对应 Android CookieManager.getCookie(origin) 的用途）
    func header(for origin: String, completion: @escaping (String) -> Void) {
        guard let url = URL(string: origin), let host = url.host else { completion(""); return }
        let path = url.path.isEmpty ? "/" : url.path
        let https = (url.scheme?.lowercased() == "https")
        WKWebsiteDataStore.default().httpCookieStore.getAllCookies { cookies in
            let now = Date()
            var pairs: [String] = []
            for c in cookies {
                guard Self.domainMatches(cookieDomain: c.domain, host: host) else { continue }
                if let exp = c.expiresDate, exp < now { continue }
                if c.isSecure && !https { continue }
                let cp = c.path.isEmpty ? "/" : c.path
                if !(path == cp || path.hasPrefix(cp.hasSuffix("/") ? cp : cp + "/")) { continue }
                pairs.append("\(c.name)=\(c.value)")
            }
            completion(pairs.joined(separator: "; "))
        }
    }

    /// 保存过的镜像里该 origin 是否已有指定 Cookie（同步读 UserDefaults，供退后台快速判断）
    func mirroredHasCookie(origin: String, name: String) -> Bool {
        let map = (UserDefaults.standard.dictionary(forKey: defaultsKey) as? [String: String]) ?? [:]
        guard let saved = map[origin] else { return false }
        return saved.contains("\(name)=")
    }
}