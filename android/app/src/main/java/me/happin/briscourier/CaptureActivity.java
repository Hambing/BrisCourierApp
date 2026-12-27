package me.happin.briscourier;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Bundle;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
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
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.Preview;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.google.common.util.concurrent.ListenableFuture;

import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * P4 原生相机拍照页：CameraX 预览 + ImageCapture。
 * mode=selfie 用前摄（自拍身份核实），mode=photo 用后摄（送达/收款/未送达凭证）；支持闪光灯与取消。
 * 结果返回 JPEG 文件绝对路径，由 MainActivity 压缩成 dataURL 回传页面。
 */
public class CaptureActivity extends AppCompatActivity {

    public static final String EXTRA_MODE = "mode";
    public static final String EXTRA_OK = "ok";
    public static final String EXTRA_PATH = "path";
    public static final String EXTRA_REASON = "reason";
    private static final int REQ_CAMERA = 8804;

    private PreviewView previewView;
    private Button flashBtn;
    private Button shutterBtn;
    private ExecutorService captureExecutor;
    private ProcessCameraProvider cameraProvider;
    private ImageCapture imageCapture;
    private Camera camera;
    private boolean selfie = false;
    private boolean torchOn = false;
    private boolean capturing = false;
    private volatile boolean finished = false;

    @Override
    protected void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        String mode = getIntent() != null ? getIntent().getStringExtra(EXTRA_MODE) : "photo";
        selfie = "selfie".equals(mode);
        captureExecutor = Executors.newSingleThreadExecutor();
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
        title.setText(selfie ? "自拍核实：请正对脸部" : "拍摄凭证照片");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        title.setShadowLayer(2f, 0f, 1f, Color.BLACK);
        top.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button closeBtn = overlayButton("关闭");
        closeBtn.setOnClickListener(v -> finishWith(false, "", "canceled"));
        top.addView(closeBtn);
        root.addView(top, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        flashBtn = overlayButton("闪光灯：关");
        flashBtn.setOnClickListener(v -> toggleFlash());
        FrameLayout.LayoutParams flashLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.END | Gravity.BOTTOM);
        flashLp.rightMargin = dp(16);
        flashLp.bottomMargin = dp(120);
        root.addView(flashBtn, flashLp);

        shutterBtn = new Button(this);
        shutterBtn.setText("拍照");
        shutterBtn.setAllCaps(false);
        shutterBtn.setTextColor(Color.WHITE);
        shutterBtn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        shutterBtn.setBackgroundColor(Color.parseColor("#F36462"));
        shutterBtn.setPadding(dp(40), dp(16), dp(40), dp(16));
        shutterBtn.setMinHeight(0);
        shutterBtn.setMinimumHeight(0);
        shutterBtn.setMinWidth(0);
        shutterBtn.setMinimumWidth(0);
        shutterBtn.setOnClickListener(v -> takePhoto());
        FrameLayout.LayoutParams shutterLp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        shutterLp.bottomMargin = dp(40);
        root.addView(shutterBtn, shutterLp);

        setContentView(root);
    }

    private void toggleFlash() {
        if (camera == null) return;
        boolean hasFlash = camera.getCameraInfo().hasFlashUnit();
        if (!hasFlash) return;
        torchOn = !torchOn;
        try {
            camera.getCameraControl().enableTorch(torchOn);
            flashBtn.setText(torchOn ? "闪光灯：开" : "闪光灯：关");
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
                imageCapture = new ImageCapture.Builder()
                    .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                    .setTargetResolution(new Size(1600, 1200))
                    .build();
                CameraSelector selector = new CameraSelector.Builder()
                    .requireLensFacing(selfie ? CameraSelector.LENS_FACING_FRONT : CameraSelector.LENS_FACING_BACK)
                    .build();
                cameraProvider.unbindAll();
                camera = cameraProvider.bindToLifecycle(this, selector, preview, imageCapture);
                boolean hasFlash = camera.getCameraInfo().hasFlashUnit();
                flashBtn.setEnabled(hasFlash);
                if (!hasFlash) flashBtn.setText("无闪光灯");
                if (torchOn && hasFlash) camera.getCameraControl().enableTorch(true);
            } catch (Exception e) {
                finishWith(false, "", "error");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private void takePhoto() {
        if (capturing || imageCapture == null || finished) return;
        capturing = true;
        shutterBtn.setEnabled(false);
        shutterBtn.setText("拍摄中…");
        try {
            File dir = new File(getCacheDir(), "capture");
            if (!dir.exists()) dir.mkdirs();
            File out = new File(dir, "cap-" + System.currentTimeMillis() + ".jpg");
            ImageCapture.OutputFileOptions opts = new ImageCapture.OutputFileOptions.Builder(out).build();
            imageCapture.takePicture(opts, captureExecutor, new ImageCapture.OnImageSavedCallback() {
                @Override
                public void onImageSaved(@NonNull ImageCapture.OutputFileResults outputFileResults) {
                    finishWith(true, out.getAbsolutePath(), "");
                }

                @Override
                public void onError(@NonNull ImageCaptureException exception) {
                    capturing = false;
                    runOnUiThread(() -> {
                        if (shutterBtn != null) {
                            shutterBtn.setEnabled(true);
                            shutterBtn.setText("拍照");
                        }
                    });
                }
            });
        } catch (Exception e) {
            capturing = false;
            shutterBtn.setEnabled(true);
            shutterBtn.setText("拍照");
        }
    }

    private void finishWith(boolean ok, String path, String reason) {
        if (finished) return;
        finished = true;
        runOnUiThread(() -> {
            Intent data = new Intent();
            data.putExtra(EXTRA_OK, ok);
            data.putExtra(EXTRA_PATH, path == null ? "" : path);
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
            if (captureExecutor != null) captureExecutor.shutdownNow();
        } catch (Exception ignored) {
        }
        super.onDestroy();
    }
}