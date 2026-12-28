// CourierScanViewController.swift —— 原生扫码页（对应 Android ScanActivity.java）
// - 后置摄像头 AVFoundation 预览 + AVCaptureMetadataOutput（QR / Code39，系统离线识别，无第三方依赖）
// - 手电筒补光（天猫/弱光可开灯），文案/按钮与 Android 一致
// - 扫到第一个 trim 后非空的码立即回调；取消 → reason "canceled"；无权限 → "denied"；启动失败 → "error"

import UIKit
import AVFoundation

final class CourierScanViewController: UIViewController, AVCaptureMetadataOutputObjectsDelegate {

    /// 结果回调（ok, code, reason）
    var onFinish: ((Bool, String, String) -> Void)?

    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "me.happin.briscourier.scan.session")
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var device: AVCaptureDevice?
    private var torchOn = false
    private var finished = false
    private var configured = false

    private let torchButton = UIButton(type: .system)
    private let titleLabel = UILabel()

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        buildUi()
        checkPermissionAndStart()
    }

    override var prefersStatusBarHidden: Bool { true }

    override func viewWillDisappear(_ animated: Bool) {
        super.viewWillDisappear(animated)
        if !finished {
            finish(false, "", "canceled", animated: false)
        }
        stopSession()
    }

    // MARK: - UI

    private func buildUi() {
        let top = UIStackView()
        top.axis = .horizontal
        top.alignment = .center
        top.spacing = 8
        top.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(top)

        titleLabel.text = "对准包裹标签上的二维码或条形码"
        titleLabel.textColor = .white
        titleLabel.font = .systemFont(ofSize: 16)
        titleLabel.layer.shadowColor = UIColor.black.cgColor
        titleLabel.layer.shadowOpacity = 1
        titleLabel.layer.shadowOffset = CGSize(width: 0, height: 1)
        titleLabel.layer.shadowRadius = 2
        titleLabel.numberOfLines = 2
        titleLabel.setContentHuggingPriority(.defaultLow, for: .horizontal)
        top.addArrangedSubview(titleLabel)

        let closeBtn = overlayButton("关闭", fontSize: 15)
        closeBtn.addTarget(self, action: #selector(onClose), for: .touchUpInside)
        top.addArrangedSubview(closeBtn)

        let hint = UILabel()
        hint.text = "光线暗时点下方按钮开灯；扫完点左上角「关闭」结束"
        hint.textColor = UIColor(white: 1, alpha: 0.8)
        hint.font = .systemFont(ofSize: 12)
        hint.textAlignment = .center
        hint.numberOfLines = 2
        hint.layer.shadowColor = UIColor.black.cgColor
        hint.layer.shadowOpacity = 1
        hint.layer.shadowOffset = CGSize(width: 0, height: 1)
        hint.layer.shadowRadius = 2
        hint.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(hint)

        torchButton.setTitle("手电筒：关", for: .normal)
        torchButton.setTitleColor(.white, for: .normal)
        torchButton.titleLabel?.font = .systemFont(ofSize: 17)
        torchButton.backgroundColor = UIColor(white: 0, alpha: 0.7)
        torchButton.contentEdgeInsets = UIEdgeInsets(top: 14, left: 28, bottom: 14, right: 28)
        torchButton.addTarget(self, action: #selector(onTorch), for: .touchUpInside)
        torchButton.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(torchButton)

        NSLayoutConstraint.activate([
            top.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 10),
            top.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            top.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -12),

            torchButton.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            torchButton.bottomAnchor.constraint(equalTo: hint.topAnchor, constant: -20),

            hint.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            hint.leadingAnchor.constraint(greaterThanOrEqualTo: view.leadingAnchor, constant: 16),
            hint.trailingAnchor.constraint(lessThanOrEqualTo: view.trailingAnchor, constant: -16),
            hint.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -16)
        ])
    }

    private func overlayButton(_ title: String, fontSize: CGFloat) -> UIButton {
        let b = UIButton(type: .system)
        b.setTitle(title, for: .normal)
        b.setTitleColor(.white, for: .normal)
        b.titleLabel?.font = .systemFont(ofSize: fontSize)
        b.backgroundColor = UIColor(white: 0, alpha: 0.7)
        b.contentEdgeInsets = UIEdgeInsets(top: 8, left: 18, bottom: 8, right: 18)
        b.translatesAutoresizingMaskIntoConstraints = false
        return b
    }

    // MARK: - 权限与摄像头

    private func checkPermissionAndStart() {
        switch AVCaptureDevice.authorizationStatus(for: .video) {
        case .authorized:
            startCamera()
        case .notDetermined:
            AVCaptureDevice.requestAccess(for: .video) { [weak self] granted in
                DispatchQueue.main.async {
                    if granted { self?.startCamera() } else { self?.finish(false, "", "denied") }
                }
            }
        default:
            finish(false, "", "denied")
        }
    }

    private func startCamera() {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if self.configured { return }
            guard let dev = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: .back)
                ?? AVCaptureDevice.default(for: .video) else {
                DispatchQueue.main.async { self.finish(false, "", "error") }
                return
            }
            do {
                self.session.beginConfiguration()
                self.session.sessionPreset = .high
                let input = try AVCaptureDeviceInput(device: dev)
                guard self.session.canAddInput(input) else {
                    self.session.commitConfiguration()
                    DispatchQueue.main.async { self.finish(false, "", "error") }
                    return
                }
                self.session.addInput(input)
                let output = AVCaptureMetadataOutput()
                guard self.session.canAddOutput(output) else {
                    self.session.commitConfiguration()
                    DispatchQueue.main.async { self.finish(false, "", "error") }
                    return
                }
                self.session.addOutput(output)
                output.setMetadataObjectsDelegate(self, queue: .main)
                var types: [AVMetadataObject.ObjectType] = [.qr]
                if output.availableMetadataObjectTypes.contains(.code39) {
                    types.append(.code39)
                }
                output.metadataObjectTypes = types.filter { output.availableMetadataObjectTypes.contains($0) }
                self.session.commitConfiguration()
                self.device = dev
                self.configured = true

                DispatchQueue.main.async {
                    let layer = AVCaptureVideoPreviewLayer(session: self.session)
                    layer.videoGravity = .resizeAspectFill
                    layer.frame = self.view.bounds
                    self.view.layer.insertSublayer(layer, at: 0)
                    self.previewLayer = layer
                    let hasTorch = dev.hasTorch
                    self.torchButton.isEnabled = hasTorch
                    if !hasTorch {
                        self.torchButton.setTitle("无闪光灯", for: .normal)
                        self.torchButton.alpha = 0.5
                    }
                }
                if !self.session.isRunning { self.session.startRunning() }
            } catch {
                DispatchQueue.main.async { self.finish(false, "", "error") }
            }
        }
    }

    private func stopSession() {
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            if self.session.isRunning { self.session.stopRunning() }
        }
    }

    override func viewDidLayoutSubviews() {
        super.viewDidLayoutSubviews()
        previewLayer?.frame = view.bounds
    }

    // MARK: - 按钮

    @objc private func onClose() {
        finish(false, "", "canceled")
    }

    @objc private func onTorch() {
        guard let dev = device, dev.hasTorch else { return }
        torchOn.toggle()
        let on = torchOn
        sessionQueue.async {
            do {
                try dev.lockForConfiguration()
                if dev.isTorchAvailable || !on {
                    if on {
                        try dev.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel)
                    } else {
                        dev.torchMode = .off
                    }
                }
                dev.unlockForConfiguration()
                DispatchQueue.main.async {
                    self.torchButton.setTitle(on ? "手电筒：开" : "手电筒：关", for: .normal)
                }
            } catch {
                self.torchOn = false
                DispatchQueue.main.async {
                    self.torchButton.setTitle("手电筒：关", for: .normal)
                }
            }
        }
    }

    // MARK: - 识别回调

    func metadataOutput(_ output: AVCaptureMetadataOutput, didOutput metadataObjects: [AVMetadataObject], from connection: AVCaptureConnection) {
        if finished { return }
        for obj in metadataObjects {
            guard let code = obj as? AVMetadataMachineReadableCodeObject else { continue }
            if let raw = code.stringValue?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty {
                finish(true, raw, "")
                return
            }
        }
    }

    // MARK: - 结束

    private func finish(_ ok: Bool, _ code: String, _ reason: String, animated: Bool = true) {
        if finished { return }
        finished = true
        if torchOn, let dev = device, dev.hasTorch {
            sessionQueue.async {
                try? dev.lockForConfiguration()
                dev.torchMode = .off
                dev.unlockForConfiguration()
            }
            torchOn = false
        }
        let cb = onFinish
        onFinish = nil
        if animated {
            stopSession()
            self.dismiss(animated: true) { cb?(ok, code, reason) }
        } else {
            cb?(ok, code, reason)
        }
    }
}