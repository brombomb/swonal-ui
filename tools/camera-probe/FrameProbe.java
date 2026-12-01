package com.swonal.diagnostics.camera;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Bitmap;
import android.graphics.Matrix;
import android.os.Handler;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.FrameLayout;
import java.util.ArrayList;
import android.hardware.Camera;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Locale;

@SuppressWarnings("deprecation")
public class FrameProbe extends Activity implements SurfaceHolder.Callback {
    private Camera camera;
    private SurfaceView view;
    private TextView status;
    private boolean resumed, ready;
    private long start, last, longestGap;
    private int frames;
    private Button action;
    private ImageView playback;
    private final Handler timer = new Handler();
    private final ArrayList<byte[]> samples = new ArrayList<>();
    private final ArrayList<Long> timestamps = new ArrayList<>();
    private boolean testing, sampling;
    private int sampleWidth, sampleHeight, playbackDegrees;
    private boolean mirror;
    private long captureStart;

    private void startTest() {
        if (camera == null || frames == 0) return;
        resetTest();
        testing = true;
        action.setEnabled(false);
        status.setText("Step into position. Starting in 5 seconds.");
        timer.postDelayed(() -> {
            captureStart = SystemClock.elapsedRealtime();
            sampling = true;
            status.setText("Perform the movement · 8 seconds");
            timer.postDelayed(this::startReplay, 8000);
        }, 5000);
    }

    private void sample(byte[] data, int width, int height, long now) {
        long offset = now - captureStart;
        if (samples.size() >= 80 || (!timestamps.isEmpty() &&
            offset - timestamps.get(timestamps.size() - 1) < 100)) return;
        sampleWidth = Math.min(320, width);
        sampleHeight = Math.max(1, height * sampleWidth / width);
        byte[] luminance = new byte[sampleWidth * sampleHeight];
        for (int y = 0; y < sampleHeight; y++) {
            int row = (y * height / sampleHeight) * width;
            for (int x = 0; x < sampleWidth; x++)
                luminance[y * sampleWidth + x] = data[row + x * width / sampleWidth];
        }
        samples.add(luminance);
        timestamps.add(offset);
    }

    private void startReplay() {
        sampling = false;
        if (samples.size() < 2) {
            resetTest();
            status.setText("Too few frames to replay. Try another test.");
            return;
        }
        playback.setVisibility(android.view.View.VISIBLE);
        status.setText("Movement replay · " + samples.size() + " frames");
        showSample(0, SystemClock.uptimeMillis());
    }

    private void showSample(int index, long replayStart) {
        byte[] luminance = samples.get(index);
        int[] colors = new int[luminance.length];
        for (int i = 0; i < colors.length; i++)
            colors[i] = 0xff000000 | (luminance[i] & 255) * 0x010101;
        Bitmap raw = Bitmap.createBitmap(colors, sampleWidth, sampleHeight, Bitmap.Config.ARGB_8888);
        Matrix transform = new Matrix();
        transform.postRotate(playbackDegrees);
        if (mirror) transform.postScale(-1, 1);
        playback.setImageBitmap(Bitmap.createBitmap(raw, 0, 0, sampleWidth, sampleHeight, transform, true));
        int next = index + 1;
        if (next < samples.size())
            timer.postAtTime(() -> showSample(next, replayStart),
                replayStart + timestamps.get(next) - timestamps.get(0));
        else {
            action.setText("Run another form test");
            action.setEnabled(true);
        }
    }

    private void resetTest() {
        timer.removeCallbacksAndMessages(null);
        testing = sampling = false;
        samples.clear();
        timestamps.clear();
        playback.setImageDrawable(null);
        playback.setVisibility(android.view.View.GONE);
        action.setText("Start form test");
        action.setEnabled(camera != null && frames > 0);
    }

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout layout = new LinearLayout(this);
        layout.setOrientation(LinearLayout.VERTICAL);
        status = new TextView(this);
        status.setText("Waiting for camera");
        layout.addView(status);
        action = new Button(this);
        action.setText("Start form test");
        action.setEnabled(false);
        action.setOnClickListener(v -> startTest());
        layout.addView(action);
        FrameLayout stage = new FrameLayout(this);
        layout.addView(stage);
        view = new SurfaceView(this);
        stage.addView(view);
        playback = new ImageView(this);
        playback.setBackgroundColor(0xff000000);
        playback.setScaleType(ImageView.ScaleType.FIT_CENTER);
        playback.setVisibility(android.view.View.GONE);
        stage.addView(playback, new FrameLayout.LayoutParams(-1, -1));
        setContentView(layout);
        view.getHolder().addCallback(this);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA}, 1);
    }

    @Override public void onResume() { super.onResume(); resumed = true; open(); }
    @Override public void onPause() { resumed = false; close(); super.onPause(); }
    public void surfaceCreated(SurfaceHolder holder) { ready = true; open(); }
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}
    public void surfaceDestroyed(SurfaceHolder holder) { ready = false; close(); }
    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] grants) {
        super.onRequestPermissionsResult(code, perms, grants);
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) open();
        else status.setText("Camera permission required for this test");
    }

    private void open() {
        if (!resumed || !ready || camera != null ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        try {
            int count = Camera.getNumberOfCameras();
            if (count == 0) { status.setText("Android reports zero cameras"); return; }
            int id = 0;
            Camera.CameraInfo info = new Camera.CameraInfo();
            for (int i = 0; i < count; i++) {
                Camera.getCameraInfo(i, info);
                if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) { id = i; break; }
            }
            Camera.getCameraInfo(id, info);
            camera = Camera.open(id);
            Camera.Parameters params = camera.getParameters();
            for (Camera.Size size : params.getSupportedPreviewSizes()) {
                if (size.width == 640 && size.height == 480) { params.setPreviewSize(640, 480); break; }
            }
            params.setPreviewFormat(ImageFormat.NV21);
            camera.setParameters(params);
            Camera.Size size = camera.getParameters().getPreviewSize();
            int rotation = getWindowManager().getDefaultDisplay().getRotation() * 90;
            boolean front = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
            int degrees = front ? (360 - (info.orientation + rotation) % 360) % 360 :
                (info.orientation - rotation + 360) % 360;
            camera.setDisplayOrientation(degrees);
            int screenWidth = getResources().getDisplayMetrics().widthPixels;
            int displayWidth = degrees % 180 == 0 ? size.width : size.height;
            int displayHeight = degrees % 180 == 0 ? size.height : size.width;
            mirror = front;
            playbackDegrees = front ? (360 - degrees) % 360 : degrees;
            view.setLayoutParams(new FrameLayout.LayoutParams(screenWidth,
                screenWidth * displayHeight / displayWidth));
            camera.setPreviewDisplay(view.getHolder());
            String label = "Camera " + id + "   " + size.width + " × " + size.height;
            status.setText(label + "   Waiting for frames");
            frames = 0;
            longestGap = 0;
            camera.setPreviewCallbackWithBuffer((bytes, source) -> {
                if (source != camera || bytes == null) return;
                long now = SystemClock.elapsedRealtime();
                if (frames == 0) start = now;
                else longestGap = Math.max(longestGap, now - last);
                last = now;
                frames++;
                if (frames == 1) action.setEnabled(true);
                if (sampling) sample(bytes, size.width, size.height, now);
                if (!testing && frames > 1 && frames % 15 == 0 && now > start)
                    status.setText(String.format(Locale.US, "%s   %.1f fps   max gap %d ms   %d frames",
                        label, (frames - 1) * 1000.0 / (now - start), longestGap, frames));
                source.addCallbackBuffer(bytes);
            });
            for (int i = 0; i < 3; i++) camera.addCallbackBuffer(new byte[size.width * size.height * 3 / 2]);
            camera.startPreview();
        } catch (Exception ex) {
            close();
            status.setText("Camera unavailable: " + ex);
        }
    }

    private void close() {
        resetTest();
        action.setEnabled(false);
        if (camera == null) return;
        camera.setPreviewCallbackWithBuffer(null);
        camera.release();
        camera = null;
    }
}
