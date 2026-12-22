package rs.checksum;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.ComponentActivity;
import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.PickVisualMediaRequest;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.camera.core.ImageCapture;
import androidx.camera.core.ImageCaptureException;
import androidx.camera.core.TorchState;
import androidx.camera.view.CameraController;
import androidx.camera.view.LifecycleCameraController;
import androidx.camera.view.PreviewView;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;

import java.io.File;
import java.io.IOException;

/** A photo is returned to the composer for review. Nothing is submitted here. */
public final class ChatCameraActivity extends ComponentActivity {
    static final String CAPTURE = "capture";
    private PreviewView preview;
    private LifecycleCameraController camera;
    private TextView hint;
    private ImageButton shutter, gallery, light;
    private boolean capturing;

    private final ActivityResultLauncher<PickVisualMediaRequest> picker = registerForActivityResult(
            new ActivityResultContracts.PickVisualMedia(), uri -> {
                if (uri == null) return;
                setResult(RESULT_OK, new Intent().setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION));
                finish();
            });
    private final ActivityResultLauncher<String> permission = registerForActivityResult(
            new ActivityResultContracts.RequestPermission(), granted -> {
                if (granted) startCamera();
                else hint.setText("Нет доступа к камере. Выбери фото из галереи.");
            });

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Ui ui = new Ui(this);
        LinearLayout root = ui.box(null, false);
        root.setBackgroundColor(Color.BLACK);
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            var bars = insets.getInsets(WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });
        LinearLayout top = ui.box(root, true);
        ui.pad(top, 8, 4);
        ui.icon(top, R.drawable.ic_back, "Назад", this::finish).setColorFilter(Ui.WHITE);
        ui.expand(ui.label(top, "Фото чека", 20, Ui.WHITE, true));
        preview = new PreviewView(this);
        preview.setScaleType(PreviewView.ScaleType.FIT_CENTER);
        preview.setContentDescription("Коснись чека для фокусировки");
        root.addView(preview, new LinearLayout.LayoutParams(-1, 0, 1));

        hint = ui.label(root, "Помести чек в кадр целиком", 15, Ui.WHITE, false);
        hint.setGravity(Gravity.CENTER);
        ui.pad(hint, 16, 8);
        LinearLayout actions = ui.box(root, true);
        ui.pad(actions, 12, 16);
        gallery = sideAction(ui, actions, R.drawable.ic_photo, "Галерея", this::chooseImage);
        shutter = new ImageButton(this);
        shutter.setContentDescription("Сфотографировать чек");
        var ring = new GradientDrawable();
        ring.setShape(GradientDrawable.OVAL);
        ring.setStroke(ui.dp(3), Ui.WHITE);
        shutter.setBackground(ring);
        var circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Ui.WHITE);
        shutter.setImageDrawable(circle);
        shutter.setScaleType(android.widget.ImageView.ScaleType.FIT_XY);
        ui.pad(shutter, 7, 7);
        shutter.setOnClickListener(v -> capture());
        actions.addView(shutter, ui.dp(78), ui.dp(78));
        light = sideAction(ui, actions, R.drawable.ic_flash, "Фонарик", () ->
                camera.enableTorch(!Integer.valueOf(TorchState.ON).equals(camera.getTorchState().getValue())));
        ((View) light.getParent()).setVisibility(View.INVISIBLE);
        enableShutter(false);
        setContentView(root);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
        else if (saved == null) permission.launch(Manifest.permission.CAMERA);
        else hint.setText("Нет доступа к камере. Выбери фото из галереи.");
    }

    private ImageButton sideAction(Ui ui, LinearLayout actions, int icon, String title, Runnable run) {
        LinearLayout column = ui.box(actions, false);
        ui.expand(column);
        column.setGravity(Gravity.CENTER);
        ImageButton button = ui.icon(column, icon, title, run);
        button.setColorFilter(Ui.WHITE);
        TextView caption = ui.label(column, title, 13, Ui.WHITE, false);
        caption.setGravity(Gravity.CENTER);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        column.setOnClickListener(v -> button.performClick());
        column.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return button;
    }

    private void chooseImage() {
        if (capturing) return;
        try {
            picker.launch(new PickVisualMediaRequest.Builder()
                    .setMediaType(ActivityResultContracts.PickVisualMedia.ImageOnly.INSTANCE).build());
        } catch (android.content.ActivityNotFoundException | SecurityException e) {
            Toast.makeText(this, "Не удалось открыть галерею", Toast.LENGTH_LONG).show();
        }
    }

    private void enableShutter(boolean ready) {
        shutter.setEnabled(ready);
        shutter.setAlpha(ready ? 1f : .35f);
    }

    private void startCamera() {
        try {
            camera = new LifecycleCameraController(this);
            camera.setEnabledUseCases(CameraController.IMAGE_CAPTURE);
            camera.setCameraSelector(ScannerActivity.receiptCamera());
            camera.setImageCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY);
            camera.setTapToFocusEnabled(true);
            preview.setController(camera);
            preview.getPreviewStreamState().observe(this, state ->
                    enableShutter(!capturing && state == PreviewView.StreamState.STREAMING));
            camera.getTorchState().observe(this, state ->
                    light.setColorFilter(state == TorchState.ON ? 0xffffce64 : Ui.WHITE));
            camera.bindToLifecycle(this);
            var ready = camera.getInitializationFuture();
            ready.addListener(() -> {
                if (isDestroyed() || isFinishing()) return;
                try {
                    ready.get();
                    var info = camera.getCameraInfo();
                    if (info != null && info.hasFlashUnit())
                        ((View) light.getParent()).setVisibility(View.VISIBLE);
                } catch (Exception e) {
                    unavailable();
                }
            }, ContextCompat.getMainExecutor(this));
        } catch (RuntimeException e) {
            unavailable();
        }
    }

    private void unavailable() {
        enableShutter(false);
        hint.setText("Камера недоступна. Выбери фото из галереи.");
    }

    private void capture() {
        if (capturing || camera == null) return;
        capturing = true;
        enableShutter(false);
        gallery.setEnabled(false);
        hint.setText("Сохраняю фото…");
        File output;
        try {
            output = File.createTempFile("receipt-", ".jpg", getCacheDir());
        } catch (IOException e) {
            retry();
            return;
        }
        try {
            camera.takePicture(new ImageCapture.OutputFileOptions.Builder(output).build(),
                    ContextCompat.getMainExecutor(this), new ImageCapture.OnImageSavedCallback() {
                @Override public void onImageSaved(ImageCapture.OutputFileResults result) {
                    if (isFinishing() || isDestroyed()) {
                        output.delete();
                        return;
                    }
                    setResult(RESULT_OK, new Intent().putExtra(CAPTURE, output.getName()));
                    finish();
                }

                @Override public void onError(ImageCaptureException e) {
                    output.delete();
                    retry();
                }
            });
        } catch (RuntimeException e) {
            output.delete();
            retry();
        }
    }

    private void retry() {
        capturing = false;
        gallery.setEnabled(true);
        enableShutter(preview.getPreviewStreamState().getValue() == PreviewView.StreamState.STREAMING);
        hint.setText("Не удалось сделать фото. Попробуй ещё раз.");
    }
}
