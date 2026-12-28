// CourierTts.swift —— 原生语音播报（对应 Android TtsEngine.java）
// - AVSpeechSynthesizer + AVAudioSession(.playback / .voicePrompt / duckOthers)
// - 语言按页面 lang 映射：zh-CN / zh-TW / en-AU，语音缺失时逐级回退（与 Android resolveLocale/fallbackLocale 对应）
// - 播完/取消按 utterance 实例回调（JS 桥用 __brisTtsFinish(id, ok)）；stop() 把所有未完成回调按 ok=true 结束（避免页面 onend 永不触发）
// - 前台桥（页面的 speechSynthesis）与后台守护各持有一个实例，互不打断（与 Android fgTts / 服务内 tts 两个实例一致）

import Foundation
import AVFoundation

final class CourierTts: NSObject, AVSpeechSynthesizerDelegate {

    private let synthesizer = AVSpeechSynthesizer()
    /// utterance 实例 → 待回调
    private var handlers: [ObjectIdentifier: (_ ok: Bool) -> Void] = [:]
    private let lock = NSLock()

    override init() {
        super.init()
        synthesizer.delegate = self
    }

    /// 页面桥播报；id 为页面侧序号，播完调用 callback(id, ok)
    func speak(text: String, lang: String, rate: Float, volume: Float, id: Int, done: @escaping (Int, Bool) -> Void) {
        guard !text.isEmpty else { done(id, false); return }
        speakInternal(text: text, lang: lang, rate: rate, volume: volume) { ok in done(id, ok) }
    }

    /// 后台守护播报（导航转向/到达/偏航/新单语音），无回调
    func speakBackground(text: String, lang: String, rate: Float = 1, volume: Float = 1) {
        guard !text.isEmpty else { return }
        speakInternal(text: text, lang: lang, rate: rate, volume: volume, done: nil)
    }

    private func speakInternal(text: String, lang: String, rate: Float, volume: Float, done: ((Bool) -> Void)?) {
        let utterance = AVSpeechUtterance(string: text)
        utterance.voice = Self.resolveVoice(lang)
        let r = rate <= 0 ? 1 : min(2, rate)
        utterance.rate = AVSpeechUtteranceDefaultSpeechRate * max(0.1, r)
        utterance.volume = volume <= 0 ? 1 : min(1, volume)
        utterance.preUtteranceDelay = 0
        utterance.postUtteranceDelay = 0.05

        activateSession()

        lock.lock()
        if let done = done {
            handlers[ObjectIdentifier(utterance)] = done
        }
        lock.unlock()

        synthesizer.speak(utterance)
    }

    /// 对应 Android TtsEngine.stop()：打断当前播报，未完成的回调按 ok=true（已结束）回调，避免页面卡住
    func stop() {
        lock.lock()
        let pending = handlers
        handlers.removeAll()
        lock.unlock()
        synthesizer.stopSpeaking(at: .immediate)
        for (_, h) in pending { h(true) }
        deactivateSessionIfIdle()
    }

    /// 直接静默停止（退出守护/销毁时用，不触发任何页面回调）
    func stopSilently() {
        lock.lock()
        handlers.removeAll()
        lock.unlock()
        synthesizer.stopSpeaking(at: .immediate)
    }

    private func finish(_ utterance: AVSpeechUtterance, ok: Bool) {
        lock.lock()
        let h = handlers.removeValue(forKey: ObjectIdentifier(utterance))
        lock.unlock()
        h?(ok)
        deactivateSessionIfIdle()
    }

    // MARK: - AVSpeechSynthesizerDelegate

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didFinish utterance: AVSpeechUtterance) {
        finish(utterance, ok: true)
    }

    func speechSynthesizer(_ synthesizer: AVSpeechSynthesizer, didCancel utterance: AVSpeechUtterance) {
        finish(utterance, ok: true)
    }

    // MARK: - 语言与语音

    /// 与 Android resolveLocale 对应：返回目标语言的候选语音列表，逐级回退
    static func voiceCandidates(_ lang: String) -> [String] {
        let l = (lang.replacingOccurrences(of: "_", with: "-")).lowercased()
        if l.hasPrefix("en-au") { return ["en-AU", "en-GB", "en-US", "en"] }
        if l.hasPrefix("en-gb") { return ["en-GB", "en-AU", "en-US", "en"] }
        if l.hasPrefix("en") { return ["en-US", "en-GB", "en-AU", "en"] }
        if l.hasPrefix("zh-tw") || l.hasPrefix("zh-hk") || l.hasPrefix("zh-hant") || l.hasPrefix("zh-mo") {
            return ["zh-TW", "zh-HK", "zh-CN"]
        }
        if l.hasPrefix("zh") { return ["zh-CN", "zh-TW", "en-US"] }
        return [Locale.current.identifier]
    }

    static func resolveVoice(_ lang: String) -> AVSpeechSynthesisVoice? {
        for code in voiceCandidates(lang) {
            if let v = AVSpeechSynthesisVoice(language: code) { return v }
        }
        return AVSpeechSynthesisVoice(language: "en-US")
    }

    // MARK: - 音频会话

    private func activateSession() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .voicePrompt, options: [.duckOthers])
            try session.setActive(true, options: [])
        } catch {
            // 音频会话失败不阻断播报（系统可能仍可出声）
        }
    }

    private func deactivateSessionIfIdle() {
        let busy: Bool
        lock.lock()
        busy = !handlers.isEmpty || synthesizer.isSpeaking
        lock.unlock()
        if busy { return }
        do {
            try AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        } catch {
        }
    }
}