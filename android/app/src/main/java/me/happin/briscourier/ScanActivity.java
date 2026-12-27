package me.happin.briscourier;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.Image;
import android.os.Bundle;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.ExperimentalGetImage;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.barcode.BarcodeScanner;
import com.google.mlkit.vision.barcode.BarcodeScannerOptions;
import com.google.mlkit.vision.barcode.BarcodeScanning;
import com.google.mlkit.vision.common.InputImage;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 原生扫码页：CameraX 预览 + MLKit 条码识别（离线模型，不依赖 Google Play 服务），带手电筒补光。
 * 识别到包裹上的二维码 / Code39 后返回给 MainActivity，再由 JS 桥回调脚夫页的 processScannedCode 走取货/接单流程。
 */
public class ScanActivity extends AppCompatActivity {

    public static final String EXTRA_OK = "ok";
    public static final String EXTRA_CODE = "code";
    public static final String EXTRA_REASON = "reason";
    private static final int REQ_CAMERA = 8801;

    private PreviewView previewView;
    private Button torchBtn;
    private ExecutorService analysisExecutor;
    private BarcodeScanner scanner;
    private ProcessCameraProvider cameraProvider;
    private Camera camera;
    private boolean torchOn = false;
    private volatile boolean finished = false;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        analysisExecutor = Executors.newSingleThreadExecutor();
        BarcodeScannerOptions options = new BarcodeScannerOptions.Builder()
            .setBarcodeFormats(Barcode.FORMAT_QR_CODE, Barcode.FORMAT_CODE_39)
            .build();
        scanner = BarcodeScanning.getClient(options);
        buildUi();
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, new String[]{ Manifest.permission.CAMERA }, REQ_CAMERA);
        } else {
            startCamera();
        }
    }

    private int dp(int v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private Button overlayButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setBackgroundColor(Color.parseColor("#B3000000"));
        b.setPadding(dp(18), dp(8), dp(18), dp(8));
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        return b;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        previewView = new PreviewView(this);
        previewView.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        root.addView(previewView, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        top.setPadding(dp(16), dp(14), dp(12), dp(8));
        TextView title = new TextView(this);
        title.setText("对准包裹标签上的二维码或条形码");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setShadowLayer(2f, 0f, 1f, Color.BLACK);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button closeBtn = overlayButton("关闭");
        closeBtn.setOnClickListener(v -> finishWith(false, "", "canceled"));
        top.addView(closeBtn);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP);
        root.addView(top, topLp);

        torchBtn = overlayButton("手电筒：关");
        torchBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        torchBtn.setPadding(dp(28), dp(14), dp(28), dp(14));
        torchBtn.setOnClickListener(v -> toggleTorch());
        FrameLayout.LayoutParams torchLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        torchLp.bottomMargin = dp(48);
        root.addView(torchBtn, torchLp);

        TextView hint = new TextView(this);
        hint.setText("光线暗时点下方按钮开灯；扫完点左上角「关闭」结束");
        hint.setTextColor(Color.parseColor("#CCFFFFFF"));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setGravity(Gravity.CENTER);
        hint.setShadowLayer(2f, 0f, 1f, Color.BLACK);
        FrameLayout.LayoutParams hintLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hintLp.bottomMargin = dp(16);
        root.addView(hint, hintLp);

        setContentView(root);
    }

    private void toggleTorch() {
        if (camera == null || !camera.getCameraInfo().hasFlashUnit()) return;
        torchOn = !torchOn;
        try {
            camera.getCameraControl().enableTorch(torchOn);
            torchBtn.setText(torchOn ? "手电筒：开" : "手电筒：关");
        } catch (Exception ignored) {
        }
    }

    private void startCamera() {
        final ListenableFuture<ProcessCameraProvider> future = ProcessCameraProvider.getInstance(this);
        future.addListener(() -> {
            try {
                cameraProvider = future.get();
                Preview preview = new Preview.Builder().build();
                preview.setSurfaceProvider(previewView.getSurfaceProvider());
                ImageAnalysis analysis = new ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setTargetResolution(new Size(1280, 720))
                    .build();
                analysis.setAnalyzer(analysisExecutor, this::analyze);
                CameraSelector selector = new CameraSelector.Builder().requireLensFacing(CameraSelector.LENS_FACING_BACK).build();
                cameraProvider.unbindAll();
                camera = cameraProvider.bindToLifecycle(this, selector, preview, analysis);
                boolean hasFlash = camera.getCameraInfo().hasFlashUnit();
                torchBtn.setEnabled(hasFlash);
                if (!hasFlash) torchBtn.setText("无闪光灯");
                if (torchOn && hasFlash) camera.getCameraControl().enableTorch(true);
            } catch (Exception e) {
                finishWith(false, "", "error");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    @ExperimentalGetImage
    private void analyze(@NonNull ImageProxy imageProxy) {
        if (finished) {
            imageProxy.close();
            return;
        }
        try {
            Image mediaImage = imageProxy.getImage();
            if (mediaImage == null) {
                imageProxy.close();
                return;
            }
            int rotation = imageProxy.getImageInfo().getRotationDegrees();
            InputImage input = InputImage.fromMediaImage(mediaImage, rotation);
            scanner.process(input)
                .addOnSuccessListener(barcodes -> {
                    if (finished) return;
                    String value = firstValue(barcodes);
                    if (value != null) finishWith(true, value, "");
                })
                .addOnCompleteListener(task -> imageProxy.close());
        } catch (Exception e) {
            imageProxy.close();
        }
    }

    @Nullable
    private static String firstValue(List<Barcode> barcodes) {
        if (barcodes == null) return null;
        for (Barcode b : barcodes) {
            String raw = b.getRawValue();
            if (raw != null) {
                raw = raw.trim();
                if (raw.length() > 0) return raw;
            }
        }
        return null;
    }

    private void finishWith(boolean ok, String code, String reason) {
        if (finished) return;
        finished = true;
        runOnUiThread(() -> {
            Intent data = new Intent();
            data.putExtra(EXTRA_OK, ok);
            data.putExtra(EXTRA_CODE, code == null ? "" : code);
            data.putExtra(EXTRA_REASON, reason == null ? "" : reason);
            setResult(ok ? RESULT_OK : RESULT_CANCELED, data);
            finish();
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_CAMERA) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) startCamera();
            else finishWith(false, "", "denied");
        }
    }

    @Override
    protected void onDestroy() {
        finished = true;
        try {
            if (cameraProvider != null) cameraProvider.unbindAll();
        } catch (Exception ignored) {
        }
        try {
            if (scanner != null) scanner.close();
        } catch (Exception ignored) {
        }
        try {
            if (analysisExecutor != null) analysisExecutor.shutdownNow();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}