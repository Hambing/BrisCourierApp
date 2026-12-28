// CourierCameraViewController.swift —— 原生拍照页（对应 Android CaptureActivity.java + MainActivity.encodeCapturedFile）
// - mode=selfie 用前置摄像头（自拍身份核实），其他用后置（送达/收款/未送达凭证）
// - 文案/按钮与 Android 一致：标题、关闭、闪光灯（连续补光=手电筒）、拍照
// - 拍照结果压缩为 JPEG（最长边 1600、质量 82）后转 base64 dataURL 回传页面；失败 reason=error，取消=canceled，无权限=denied，无相机=unavailable

import UIKit
import AVFoundation

final class CourierCameraViewController: UIViewController, AVCapturePhotoCaptureDelegate {

    /// 结果回调（ok, dataUrl, reason）
    var onFinish: ((Bool, String, String) -> Void)?

    private let selfie: Bool
    private let session = AVCaptureSession()
    private let sessionQueue = DispatchQueue(label: "me.happin.briscourier.camera.session")
    private let photoOutput = AVCapturePhotoOutput()
    private var previewLayer: AVCaptureVideoPreviewLayer?
    private var device: AVCaptureDevice?
    private var torchOn = false
    private var capturing = false
    private var finished = false
    private var configured = false

    private let flashButton = UIButton(type: .system)
    private let shutterButton = UIButton(type: .system)
    private let titleLabel = UILabel()

    init(selfie: Bool) {
        self.selfie = selfie
        super.init(nibName: nil, bundle: nil)
    }

    required init?(coder: NSCoder) {
        self.selfie = false
        super.init(coder: coder)
    }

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

    private func rgb(_ hex: Int) -> UIColor {
        return UIColor(red: CGFloat((hex >> 16) & 0xFF) / 255.0,
                       green: CGFloat((hex >> 8) & 0xFF) / 255.0,
                       blue: CGFloat(hex & 0xFF) / 255.0, alpha: 1)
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

    private func buildUi() {
        let top = UIStackView()
        top.axis = .horizontal
        top.alignment = .center
        top.spacing = 8
        top.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(top)

        titleLabel.text = selfie ? "自拍核实：请正对脸部" : "拍摄凭证照片"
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

        flashButton.setTitle("闪光灯：关", for: .normal)
        flashButton.addTarget(self, action: #selector(onFlash), for: .touchUpInside)
        view.addSubview(flashButton)

        shutterButton.setTitle("拍照", for: .normal)
        shutterButton.setTitleColor(.white, for: .normal)
        shutterButton.titleLabel?.font = .systemFont(ofSize: 18)
        shutterButton.backgroundColor = rgb(0xF36462)
        shutterButton.contentEdgeInsets = UIEdgeInsets(top: 16, left: 40, bottom: 16, right: 40)
        shutterButton.addTarget(self, action: #selector(onShutter), for: .touchUpInside)
        shutterButton.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(shutterButton)

        NSLayoutConstraint.activate([
            top.topAnchor.constraint(equalTo: view.safeAreaLayoutGuide.topAnchor, constant: 10),
            top.leadingAnchor.constraint(equalTo: view.leadingAnchor, constant: 16),
            top.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -12),

            flashButton.trailingAnchor.constraint(equalTo: view.trailingAnchor, constant: -16),
            flashButton.bottomAnchor.constraint(equalTo: shutterButton.topAnchor, constant: -40),

            shutterButton.centerXAnchor.constraint(equalTo: view.centerXAnchor),
            shutterButton.bottomAnchor.constraint(equalTo: view.safeAreaLayoutGuide.bottomAnchor, constant: -24)
        ])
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
            let position: AVCaptureDevice.Position = self.selfie ? .front : .back
            let dev = AVCaptureDevice.default(.builtInWideAngleCamera, for: .video, position: position)
                ?? AVCaptureDevice.default(for: .video)
            guard let camera = dev else {
                DispatchQueue.main.async { self.finish(false, "", "unavailable") }
                return
            }
            do {
                self.session.beginConfiguration()
                self.session.sessionPreset = .photo
                let input = try AVCaptureDeviceInput(device: camera)
                guard self.session.canAddInput(input), self.session.canAddOutput(self.photoOutput) else {
                    self.session.commitConfiguration()
                    DispatchQueue.main.async { self.finish(false, "", "error") }
                    return
                }
                self.session.addInput(input)
                self.session.addOutput(self.photoOutput)
                self.session.commitConfiguration()
                self.device = camera
                self.configured = true

                DispatchQueue.main.async {
                    let layer = AVCaptureVideoPreviewLayer(session: self.session)
                    layer.videoGravity = .resizeAspectFill
                    layer.frame = self.view.bounds
                    if let conn = layer.connection, conn.isVideoOrientationSupported {
                        conn.videoOrientation = .portrait
                    }
                    if self.selfie, let conn = layer.connection, conn.isVideoMirroringSupported {
                        conn.automaticallyAdjustsVideoMirroring = false
                        conn.isVideoMirrored = true
                    }
                    self.view.layer.insertSublayer(layer, at: 0)
                    self.previewLayer = layer
                    let hasTorch = camera.hasTorch
                    self.flashButton.isEnabled = hasTorch
                    if !hasTorch {
                        self.flashButton.setTitle("无闪光灯", for: .normal)
                        self.flashButton.alpha = 0.5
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

    @objc private func onFlash() {
        guard let dev = device, dev.hasTorch else { return }
        torchOn.toggle()
        let on = torchOn
        sessionQueue.async {
            do {
                try dev.lockForConfiguration()
                if on {
                    try dev.setTorchModeOn(level: AVCaptureDevice.maxAvailableTorchLevel)
                } else {
                    dev.torchMode = .off
                }
                dev.unlockForConfiguration()
                DispatchQueue.main.async {
                    self.flashButton.setTitle(on ? "闪光灯：开" : "闪光灯：关", for: .normal)
                }
            } catch {
                self.torchOn = false
                DispatchQueue.main.async {
                    self.flashButton.setTitle("闪光灯：关", for: .normal)
                }
            }
        }
    }

    @objc private func onShutter() {
        if capturing || finished { return }
        capturing = true
        shutterButton.isEnabled = false
        shutterButton.setTitle("拍摄中…", for: .normal)
        sessionQueue.async { [weak self] in
            guard let self = self else { return }
            let settings = AVCapturePhotoSettings()
            if let conn = self.photoOutput.connection(with: .video) {
                if conn.isVideoOrientationSupported { conn.videoOrientation = .portrait }
                if self.selfie, conn.isVideoMirroringSupported {
                    conn.automaticallyAdjustsVideoMirroring = false
                    conn.isVideoMirrored = true
                }
            }
            self.photoOutput.capturePhoto(with: settings, delegate: self)
        }
    }

    // MARK: - 拍照结果

    func photoOutput(_ output: AVCapturePhotoOutput, didFinishProcessingPhoto photo: AVCapturePhoto, error: Error?) {
        if finished { return }
        guard error == nil, let data = photo.fileDataRepresentation() else {
            capturing = false
            DispatchQueue.main.async {
                self.shutterButton.isEnabled = true
                self.shutterButton.setTitle("拍照", for: .normal)
            }
            return
        }
        let dataUrl = Self.encodeCapturedJPEG(data)
        if let du = dataUrl, !du.isEmpty {
            finish(true, du, "")
        } else {
            capturing = false
            DispatchQueue.main.async {
                self.shutterButton.isEnabled = true
                self.shutterButton.setTitle("拍照", for: .normal)
            }
        }
    }

    /// 最长边压到 ≤1600、JPEG 质量 82，转 data:image/jpeg;base64,...
    static func encodeCapturedJPEG(_ data: Data) -> String? {
        guard let img = UIImage(data: data), img.size.width > 0, img.size.height > 0 else { return nil }
        let w = img.size.width, h = img.size.height
        let maxDim = max(w, h)
        var target = img
        if maxDim > 1600 {
            let sc = 1600.0 / maxDim
            let newSize = CGSize(width: max(1, (w * sc).rounded()), height: max(1, (h * sc).rounded()))
            UIGraphicsBeginImageContextWithOptions(newSize, true, 1.0)
            img.draw(in: CGRect(origin: .zero, size: newSize))
            if let scaled = UIGraphicsGetImageFromCurrentImageContext() { target = scaled }
            UIGraphicsEndImageContext()
        }
        guard let jpeg = target.jpegData(compressionQuality: 0.82) else { return nil }
        return "data:image/jpeg;base64," + jpeg.base64EncodedString()
    }

    // MARK: - 结束

    private func finish(_ ok: Bool, _ dataUrl: String, _ reason: String, animated: Bool = true) {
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
            self.dismiss(animated: true) { cb?(ok, dataUrl, reason) }
        } else {
            cb?(ok, dataUrl, reason)
        }
    }
}