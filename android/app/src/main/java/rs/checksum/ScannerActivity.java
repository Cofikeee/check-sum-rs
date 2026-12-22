package rs.checksum;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraCharacteristics;
import android.os.Bundle;
import android.util.Log;
import android.util.Size;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.OptIn;
import androidx.camera.camera2.interop.Camera2CameraInfo;
import androidx.camera.camera2.interop.ExperimentalCamera2Interop;
import androidx.camera.core.AspectRatio;
import androidx.camera.core.Camera;
import androidx.camera.core.CameraInfo;
import androidx.camera.core.CameraSelector;
import androidx.camera.core.FocusMeteringAction;
import androidx.camera.core.ImageAnalysis;
import androidx.camera.core.ImageProxy;
import androidx.camera.core.Preview;
import androidx.camera.core.TorchState;
import androidx.camera.core.resolutionselector.AspectRatioStrategy;
import androidx.camera.core.resolutionselector.ResolutionSelector;
import androidx.camera.core.resolutionselector.ResolutionStrategy;
import androidx.camera.lifecycle.ProcessCameraProvider;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.lifecycle.Lifecycle;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

@OptIn(markerClass = ExperimentalCamera2Interop.class)
public final class ScannerActivity extends ComponentActivity {
    static final String RESULT_URL = "receipt_url";
    private static final String TAG = "ReceiptCamera";
    private static final String HINT = "Коснись QR-кода для фокусировки";
    private final ExecutorService analyzer = Executors.newSingleThreadExecutor();
    private final ActivityResultLauncher<String> permission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startCamera();
                else fail("Разреши доступ к камере в настройках приложения");
            });
    private Ui ui;
    private PreviewView viewfinder;
    private Camera camera;
    private TextView hint;
    private Button zoom, torch;
    private View marker;
    private float touchX, touchY;
    private int focusNumber;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        ui = new Ui(this);
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        viewfinder = new PreviewView(this);
        viewfinder.setScaleType(PreviewView.ScaleType.FILL_CENTER);
        root.addView(viewfinder);
        root.addView(new ScanGuide(this));
        marker = new View(this);
        marker.setVisibility(View.INVISIBLE);
        root.addView(marker, ui.dp(62), ui.dp(62));

        FrameLayout controls = new FrameLayout(this);
        root.addView(controls);
        ViewCompat.setOnApplyWindowInsetsListener(controls, (v, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left + ui.dp(18), bars.top + ui.dp(12),
                    bars.right + ui.dp(18), bars.bottom + ui.dp(16));
            return insets;
        });
        LinearLayout top = ui.box(null, true);
        controls.addView(top, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));
        ui.button(top, "Закрыть", true, this::finish)
                .setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        top.addView(new View(this), new LinearLayout.LayoutParams(0, 0, 1));
        torch = ui.button(top, "Фонарик", false, this::toggleTorch);
        torch.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        torch.setVisibility(View.GONE);

        LinearLayout bottom = ui.box(null, false);
        bottom.setGravity(Gravity.CENTER);
        controls.addView(bottom, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        zoom = ui.button(bottom, "2×", false, this::toggleZoom);
        zoom.setLayoutParams(new LinearLayout.LayoutParams(-2, -2));
        zoom.setVisibility(View.GONE);
        ui.gap(bottom, 10);
        hint = ui.label(bottom, HINT, 15, Ui.WHITE, false);
        hint.setGravity(Gravity.CENTER);
        ui.round(hint, ui.dark ? 0xcf1e1f22 : 0xcf102c27, 16);
        ui.pad(hint, 14, 12);
        setContentView(root);

        viewfinder.setContentDescription("Фокусировка по центру QR-кода");
        viewfinder.setOnTouchListener((v, event) -> {
            if (event.getActionMasked() == MotionEvent.ACTION_UP) {
                touchX = event.getX();
                touchY = event.getY();
                v.performClick();
            }
            return true;
        });
        viewfinder.setOnClickListener(v -> {
            focusAt(touchX > 0 ? touchX : v.getWidth() / 2f, touchY > 0 ? touchY : v.getHeight() / 2f);
            touchX = touchY = 0;
        });
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
            startCamera();
        else permission.launch(Manifest.permission.CAMERA);
    }

    private void startCamera() {
        var provider = ProcessCameraProvider.getInstance(this);
        provider.addListener(() -> {
            if (isDestroyed() || isFinishing()) return;
            try {
                bind(provider.get());
            } catch (Exception e) {
                Log.e(TAG, "Camera setup failed", e);
                fail("Не удалось открыть камеру. Добавь фото чека через «Чат с GPT».");
            }
        }, ContextCompat.getMainExecutor(this));
    }

    private static boolean supports(CameraInfo info, int mode) {
        int[] modes = Camera2CameraInfo.from(info).getCameraCharacteristic(
                CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (modes != null) for (int m : modes) if (m == mode) return true;
        return false;
    }

    private static List<CameraInfo> preferAutoFocus(List<CameraInfo> back) {
        // Keep the device's primary camera first among cameras with equivalent AF.
        for (int mode : new int[]{CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE,
                CameraCharacteristics.CONTROL_AF_MODE_AUTO}) {
            for (CameraInfo info : back) if (supports(info, mode)) return Collections.singletonList(info);
        }
        return back;
    }

    static CameraSelector receiptCamera() {
        return new CameraSelector.Builder()
                .requireLensFacing(CameraSelector.LENS_FACING_BACK)
                .addCameraFilter(ScannerActivity::preferAutoFocus).build();
    }

    private void bind(ProcessCameraProvider provider) {
        ResolutionSelector resolution = new ResolutionSelector.Builder()
                .setAspectRatioStrategy(new AspectRatioStrategy(AspectRatio.RATIO_16_9,
                        AspectRatioStrategy.FALLBACK_RULE_AUTO))
                .setResolutionStrategy(new ResolutionStrategy(new Size(1920, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER))
                .build();
        Preview preview = new Preview.Builder().setResolutionSelector(resolution).build();
        preview.setSurfaceProvider(viewfinder.getSurfaceProvider());
        ImageAnalysis frames = new ImageAnalysis.Builder().setResolutionSelector(resolution)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST).build();
        ReceiptQrDecoder decoder = new ReceiptQrDecoder();
        frames.setAnalyzer(analyzer, frame -> analyze(decoder, frame));
        camera = provider.bindToLifecycle(this, receiptCamera(), preview, frames);
        CameraInfo info = camera.getCameraInfo();
        boolean continuous = supports(info, CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
        var previewInfo = preview.getResolutionInfo();
        var frameInfo = frames.getResolutionInfo();
        if (previewInfo != null && frameInfo != null) {
            Log.i(TAG, "Preview " + previewInfo.getResolution() + ", analysis " + frameInfo.getResolution()
                    + ", continuous AF supported: " + continuous);
        }
        if (info.hasFlashUnit()) {
            torch.setVisibility(View.VISIBLE);
            info.getTorchState().observe(this, value ->
                    torch.setText(value == TorchState.ON ? "Выключить свет" : "Фонарик"));
        }
        info.getZoomState().observe(this, value -> {
            if (value.getMaxZoomRatio() >= 2f) zoom.setVisibility(View.VISIBLE);
            zoom.setText(value.getZoomRatio() > 1.5f ? "1×" : "2×");
        });
        // Acquire the center once, then let CameraX resume continuous-picture AF.
        // Cameras with only single-shot AUTO need repeated triggers.
        viewfinder.getPreviewStreamState().observe(this, stream -> {
            viewfinder.removeCallbacks(centerFocus);
            if (stream == PreviewView.StreamState.STREAMING) viewfinder.post(centerFocus);
        });
    }

    private final Runnable centerFocus = new Runnable() {
        @Override public void run() {
            if (camera == null || !getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.STARTED)) return;
            if (marker.getVisibility() != View.VISIBLE) {
                var point = viewfinder.getMeteringPointFactory()
                        .createPoint(viewfinder.getWidth() / 2f, viewfinder.getHeight() / 2f);
                var action = new FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF)
                        .setAutoCancelDuration(2, TimeUnit.SECONDS).build();
                if (camera.getCameraInfo().isFocusMeteringSupported(action))
                    camera.getCameraControl().startFocusAndMetering(action);
            }
            CameraInfo info = camera.getCameraInfo();
            if (!supports(info, CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                    && supports(info, CameraCharacteristics.CONTROL_AF_MODE_AUTO))
                viewfinder.postDelayed(this, 3000);
        }
    };

    private void analyze(ReceiptQrDecoder decoder, ImageProxy frame) {
        try {
            String url = decoder.decode(frame);
            if (url != null) runOnUiThread(() -> {
                if (isFinishing() || !getLifecycle().getCurrentState().isAtLeast(Lifecycle.State.RESUMED)) return;
                setResult(RESULT_OK, new Intent().putExtra(RESULT_URL, url));
                finish();
            });
        } finally {
            frame.close();
        }
    }

    private void focusAt(float x, float y) {
        if (camera == null) return;
        var point = viewfinder.getMeteringPointFactory().createPoint(x, y, 0.17f);
        var action = new FocusMeteringAction.Builder(point,
                FocusMeteringAction.FLAG_AF | FocusMeteringAction.FLAG_AE)
                .setAutoCancelDuration(3, TimeUnit.SECONDS).build();
        if (!camera.getCameraInfo().isFocusMeteringSupported(action)) {
            Toast.makeText(this, "Камера не поддерживает фокус по точке", Toast.LENGTH_SHORT).show();
            return;
        }
        int request = ++focusNumber;
        marker.setX(x - marker.getWidth() / 2f);
        marker.setY(y - marker.getHeight() / 2f);
        showMarker(Color.WHITE);
        hint.setText("Фокусировка…");
        var result = camera.getCameraControl().startFocusAndMetering(action);
        result.addListener(() -> {
            if (isDestroyed() || request != focusNumber) return;
            boolean sharp = false;
            try {
                sharp = result.get().isFocusSuccessful();
            } catch (Exception ignored) {
                // The camera can cancel metering when zooming or going into the background.
            }
            showMarker(sharp ? Ui.guideColor(this) : 0xffffc56a);
            hint.setText(sharp ? "Фокус наведён" : "Отодвинь телефон и попробуй ещё раз");
        }, ContextCompat.getMainExecutor(this));
        marker.postDelayed(() -> {
            if (request != focusNumber) return;
            focusNumber++;
            marker.setVisibility(View.INVISIBLE);
            hint.setText(HINT);
        }, 3000);
    }

    private void showMarker(int color) {
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setStroke(ui.dp(3), color);
        marker.setBackground(circle);
        marker.setVisibility(View.VISIBLE);
    }

    private void toggleTorch() {
        boolean on = Integer.valueOf(TorchState.ON).equals(camera.getCameraInfo().getTorchState().getValue());
        camera.getCameraControl().enableTorch(!on);
    }

    private void toggleZoom() {
        var state = camera.getCameraInfo().getZoomState().getValue();
        if (state != null) camera.getCameraControl().setZoomRatio(state.getZoomRatio() > 1.5f ? 1f : 2f);
    }

    private void fail(String reason) {
        Toast.makeText(this, reason, Toast.LENGTH_LONG).show();
        finish();
    }

    @Override protected void onDestroy() {
        viewfinder.removeCallbacks(centerFocus);
        super.onDestroy();
        analyzer.shutdown();
    }
}
