// CourierBridgeViewController.swift —— 根控制器（替代模板 storyboard 里的 CAPBridgeViewController）
// - A1：重写 webViewConfiguration(for:) 在 UA 上追加 BRIS-CourierApp/<CFBundleShortVersionString>（网关据此识别 App 走专用等待授权页）
// - capacitorDidLoad 时把 webView 交给 CourierNativeHost：注册 brisNative 消息处理器 + 注入页面桥 JS + 生命周期/通知

import UIKit
import WebKit
import Capacitor

class CourierBridgeViewController: CAPBridgeViewController {

    override func webViewConfiguration(for instanceConfiguration: InstanceConfiguration) -> WKWebViewConfiguration {
        let config = super.webViewConfiguration(for: instanceConfiguration)
        let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""
        let token = version.isEmpty ? "BRIS-CourierApp" : "BRIS-CourierApp/\(version)"
        let ua = config.applicationNameForUserAgent ?? ""
        if !ua.contains("BRIS-CourierApp") {
            config.applicationNameForUserAgent = ua.isEmpty ? token : "\(ua) \(token)"
        }
        return config
    }

    override func capacitorDidLoad() {
        super.capacitorDidLoad()
        if let webView = self.webView {
            CourierNativeHost.shared.attach(webView: webView, viewController: self)
        }
    }
}