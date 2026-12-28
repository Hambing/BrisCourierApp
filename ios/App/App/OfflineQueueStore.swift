// OfflineQueueStore.swift —— P5 弱网写操作可靠队列（对应 Android OfflineQueue.java）
// - H5 的幂等写请求（order/undelivered、order/arrived、session/heartbeat、location/track）
//   在网络异常或 5xx/408 时镜像入队，由守护服务/前台重放器用 WebView 会话 Cookie 重放。
// - JSON 文件持久化在 Application Support 目录，App 重启后仍在；同 origin+path+body 去重；
//   上限 300 条；attempts > 60 丢弃（与 Android SQLite 实现同语义）。

import Foundation

final class OfflineQueueStore {

    static let shared = OfflineQueueStore()

    struct Entry: Codable {
        let id: Int
        let origin: String
        let path: String
        let body: String
        var attempts: Int
    }

    private let queue = DispatchQueue(label: "me.happin.briscourier.offlinequeue")
    private var items: [Entry] = []
    private var loaded = false

    private lazy var fileURL: URL = {
        let fm = FileManager.default
        var dir = fm.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
            ?? fm.urls(for: .documentDirectory, in: .userDomainMask)[0]
        dir = dir.appendingPathComponent("BrisCourier", isDirectory: true)
        try? fm.createDirectory(at: dir, withIntermediateDirectories: true, attributes: nil)
        return dir.appendingPathComponent("bris_offline_queue.json")
    }()

    private init() {}

    private func ensureLoadedLocked() {
        guard !loaded else { return }
        loaded = true
        if let data = try? Data(contentsOf: fileURL),
           let arr = try? JSONDecoder().decode([Entry].self, from: data) {
            items = arr
        }
    }

    private func saveLocked() {
        if let data = try? JSONEncoder().encode(items) {
            try? data.write(to: fileURL, options: [.atomic])
        }
    }

    /// 入队：去重、上限 300（超过移除最早的）
    func enqueue(origin: String, path: String, body: String) {
        guard !origin.isEmpty, !path.isEmpty, !body.isEmpty else { return }
        // 与 Android MainActivity.QueueBridge 一致：body 超过 262144 字符丢弃
        guard body.count <= 262144 else { return }
        queue.sync {
            ensureLoadedLocked()
            if items.contains(where: { $0.origin == origin && $0.path == path && $0.body == body }) { return }
            let nextId = (items.map { $0.id }.max() ?? 0) + 1
            items.append(Entry(id: nextId, origin: origin, path: path, body: body, attempts: 0))
            if items.count > 300 {
                items.removeFirst(items.count - 300)
            }
            saveLocked()
        }
    }

    /// 按 id 升序取最多 limit 条
    func list(limit: Int) -> [Entry] {
        queue.sync {
            ensureLoadedLocked()
            return Array(items.prefix(max(0, limit)))
        }
    }

    func remove(id: Int) {
        queue.sync {
            ensureLoadedLocked()
            items.removeAll { $0.id == id }
            saveLocked()
        }
    }

    /// 重试计数 +1，并把 attempts > 60 的条目全部丢弃
    func bumpAttempt(id: Int) {
        queue.sync {
            ensureLoadedLocked()
            if let i = items.firstIndex(where: { $0.id == id }) {
                items[i].attempts += 1
            }
            items.removeAll { $0.attempts > 60 }
            saveLocked()
        }
    }

    func count() -> Int {
        queue.sync {
            ensureLoadedLocked()
            return items.count
        }
    }
}