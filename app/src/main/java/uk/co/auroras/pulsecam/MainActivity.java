package uk.co.auroras.pulsecam;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.Range;
import android.util.Size;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 1;
    private static final int FINGER_OFF_FRAMES = 8;
    private static final int RED = Color.rgb(255, 72, 96);
    private static final int GREEN = Color.rgb(80, 220, 120);

    private TextView bpmText, statusText, fingerText, cameraText;
    private ProgressBar progress;
    private PulseView pulseView;
    private Button startButton, switchButton;
    private TextureView preview;
    private GradientDrawable previewRing;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread camThread;
    private Handler cam;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Surface previewSurface;
    private CaptureRequest.Builder request;
    private String torchCameraId;          // used when the chosen camera has no flash of its own

    private final List<String> backCameras = new ArrayList<>();
    private final List<Boolean> cameraHasFlash = new ArrayList<>();
    private int cameraIndex = 0;

    private final PulseDetector detector = new PulseDetector();
    private volatile boolean running;
    private volatile boolean fingerOn;
    private volatile double lastRedness, lastBrightness;
    private int offFrames;
    private long fingerSince;
    private boolean exposureLocked;
    private long lastBeatShown;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        findBackCameras();
        buildUi();
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    // ---------------------------------------------------------------- UI

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 18, 24));
        root.setPadding(dp(20), dp(32), dp(20), dp(16));
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        // Top row: camera view on the left, BPM on the right
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        root.addView(top, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout previewCol = new LinearLayout(this);
        previewCol.setOrientation(LinearLayout.VERTICAL);
        previewCol.setGravity(Gravity.CENTER_HORIZONTAL);
        top.addView(previewCol, new LinearLayout.LayoutParams(dp(150), -2));

        FrameLayout frame = new FrameLayout(this);
        previewRing = new GradientDrawable();
        previewRing.setShape(GradientDrawable.RECTANGLE);
        previewRing.setCornerRadius(dp(16));
        previewRing.setStroke(dp(4), Color.DKGRAY);
        previewRing.setColor(Color.BLACK);
        frame.setBackground(previewRing);
        frame.setPadding(dp(5), dp(5), dp(5), dp(5));
        preview = new TextureView(this);
        frame.addView(preview, new FrameLayout.LayoutParams(-1, -1));
        previewCol.addView(frame, new LinearLayout.LayoutParams(dp(140), dp(140)));

        TextView previewLabel = label("What the camera sees", 12, Color.LTGRAY);
        previewCol.addView(previewLabel);

        LinearLayout bpmCol = new LinearLayout(this);
        bpmCol.setOrientation(LinearLayout.VERTICAL);
        bpmCol.setGravity(Gravity.CENTER);
        top.addView(bpmCol, new LinearLayout.LayoutParams(0, -2, 1f));

        bpmText = label("--", 72, RED);
        bpmText.setTypeface(Typeface.DEFAULT_BOLD);
        bpmCol.addView(bpmText);
        bpmCol.addView(label("BPM", 18, Color.LTGRAY));

        fingerText = label("Finger: not detected", 15, Color.LTGRAY);
        LinearLayout.LayoutParams fp = new LinearLayout.LayoutParams(-1, -2);
        fp.topMargin = dp(14);
        root.addView(fingerText, fp);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, dp(8));
        pp.topMargin = dp(10);
        root.addView(progress, pp);

        statusText = label("Press Start. The camera view lets you see where to put your finger.", 16, Color.WHITE);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = dp(10);
        root.addView(statusText, sp);

        pulseView = new PulseView(this);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-1, 0, 1f);
        wp.topMargin = dp(10);
        wp.bottomMargin = dp(10);
        root.addView(pulseView, wp);

        TextView help = label("Rest your fingertip lightly over the camera lens AND the flash. "
                + "When it's right, the camera view turns solid red and the finger line turns green. "
                + "If the view still shows the room, try the other lens or press Switch camera.", 13, Color.LTGRAY);
        root.addView(help, new LinearLayout.LayoutParams(-1, -2));

        cameraText = label("", 12, Color.GRAY);
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(-1, -2);
        cp.topMargin = dp(6);
        root.addView(cameraText, cp);
        updateCameraLabel();

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, dp(56));
        bp.topMargin = dp(8);
        root.addView(buttons, bp);

        startButton = new Button(this);
        startButton.setText("Start");
        startButton.setOnClickListener(v -> {
            if (running) stopMeasuring(); else startMeasuring();
        });
        buttons.addView(startButton, new LinearLayout.LayoutParams(0, -1, 1f));

        switchButton = new Button(this);
        switchButton.setText("Switch camera");
        switchButton.setEnabled(backCameras.size() > 1);
        switchButton.setOnClickListener(v -> switchCamera());
        buttons.addView(switchButton, new LinearLayout.LayoutParams(0, -1, 1f));

        root.addView(label("For general interest only, not a medical device.", 11, Color.GRAY));

        setContentView(root);
    }

    private TextView label(String text, float size, int color) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextSize(size);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private void updateCameraLabel() {
        if (cameraText == null) return;
        if (backCameras.isEmpty()) { cameraText.setText("No rear camera found"); return; }
        cameraText.setText("Using rear camera " + (cameraIndex + 1) + " of " + backCameras.size()
                + (cameraHasFlash.get(cameraIndex) ? " (has flash)" : ""));
    }

    // ---------------------------------------------------------------- start / stop

    private void startMeasuring() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        if (backCameras.isEmpty()) findBackCameras();
        if (backCameras.isEmpty()) { statusText.setText("No rear camera found."); return; }
        detector.reset();
        pulseView.clear();
        bpmText.setText("--");
        progress.setProgress(0);
        fingerOn = false;
        offFrames = 0;
        exposureLocked = false;
        running = true;
        startButton.setText("Stop");
        statusText.setText("Starting camera…");
        if (preview.isAvailable()) {
            openCamera();
        } else {
            preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
                @Override public void onSurfaceTextureAvailable(SurfaceTexture s, int w, int h) {
                    if (running && device == null) openCamera();
                }
                @Override public void onSurfaceTextureSizeChanged(SurfaceTexture s, int w, int h) { }
                @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture s) { return true; }
                @Override public void onSurfaceTextureUpdated(SurfaceTexture s) { }
            });
        }
    }

    private void stopMeasuring() {
        running = false;
        startButton.setText("Start");
        closeCamera();
        int bpm = detector.getBpm();
        statusText.setText(bpm > 0 ? "Last reading: " + bpm + " BPM" : "Stopped.");
        fingerText.setText("Finger: not detected");
        fingerText.setTextColor(Color.LTGRAY);
        previewRing.setStroke(dp(4), Color.DKGRAY);
    }

    private void switchCamera() {
        if (backCameras.size() < 2) return;
        cameraIndex = (cameraIndex + 1) % backCameras.size();
        updateCameraLabel();
        if (running) {
            closeCamera();
            running = false;
            startMeasuring();
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == REQ_CAMERA) {
            if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
                startMeasuring();
            } else {
                statusText.setText("Camera permission is needed to measure your pulse.");
            }
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (running) stopMeasuring();
    }

    // ---------------------------------------------------------------- camera

    /** Lists rear cameras, the one with a flash first. */
    private void findBackCameras() {
        backCameras.clear();
        cameraHasFlash.clear();
        torchCameraId = null;
        CameraManager mgr = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            List<String> withFlash = new ArrayList<>(), without = new ArrayList<>();
            for (String id : mgr.getCameraIdList()) {
                CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                if (Boolean.TRUE.equals(ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE))) withFlash.add(id);
                else without.add(id);
            }
            for (String id : withFlash) { backCameras.add(id); cameraHasFlash.add(true); }
            for (String id : without) { backCameras.add(id); cameraHasFlash.add(false); }
            if (!withFlash.isEmpty()) torchCameraId = withFlash.get(0);
        } catch (CameraAccessException | SecurityException ignored) {
        }
        if (cameraIndex >= backCameras.size()) cameraIndex = 0;
    }

    private void openCamera() {
        camThread = new HandlerThread("pulse-camera");
        camThread.start();
        cam = new Handler(camThread.getLooper());
        CameraManager mgr = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            String id = backCameras.get(cameraIndex);
            boolean ownFlash = cameraHasFlash.get(cameraIndex);
            if (torchCameraId == null) setStatus("No flash found – try in bright light.");

            CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
            Size size = pickSmallSize(ch, ImageFormat.YUV_420_888, 160, 120);
            Size pSize = pickSmallSize(ch, -1, 320, 240);
            Range<Integer> fps = pickFps(ch);
            Integer orientation = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
            final int sensorDeg = orientation == null ? 90 : orientation;

            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(this::onFrame, cam);

            SurfaceTexture st = preview.getSurfaceTexture();
            if (st != null) {
                st.setDefaultBufferSize(pSize.getWidth(), pSize.getHeight());
                previewSurface = new Surface(st);
                ui.post(() -> rotatePreview(sensorDeg));
            }

            final Range<Integer> fpsRange = fps;
            mgr.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    device = d;
                    if (!running) { closeCamera(); return; }
                    startSession(fpsRange, ownFlash);
                }
                @Override public void onDisconnected(CameraDevice d) { d.close(); device = null; }
                @Override public void onError(CameraDevice d, int error) {
                    d.close(); device = null;
                    fail("Camera error (" + error + "). Is another app using it? Try Switch camera.");
                }
            }, cam);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            fail("Could not open camera: " + e.getMessage());
        }
    }

    /** Rotates the square preview so it matches how you hold the phone. */
    private void rotatePreview(int sensorDeg) {
        float w = preview.getWidth(), h = preview.getHeight();
        Matrix m = new Matrix();
        m.postRotate(sensorDeg, w / 2f, h / 2f);
        preview.setTransform(m);
    }

    @SuppressWarnings("deprecation")
    private void startSession(Range<Integer> fps, boolean ownFlash) {
        try {
            request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(reader.getSurface());
            List<Surface> outputs = new ArrayList<>();
            outputs.add(reader.getSurface());
            if (previewSurface != null) {
                request.addTarget(previewSurface);
                outputs.add(previewSurface);
            }
            request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            request.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
            if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);

            device.createCaptureSession(outputs, new CameraCaptureSession.StateCallback() {
                @Override public void onConfigured(CameraCaptureSession s) {
                    session = s;
                    try {
                        s.setRepeatingRequest(request.build(), null, cam);
                        if (!ownFlash) turnOnSeparateTorch();
                    } catch (CameraAccessException | IllegalStateException e) {
                        fail("Camera stopped: " + e.getMessage());
                    }
                }
                @Override public void onConfigureFailed(CameraCaptureSession s) {
                    fail("Could not configure this camera. Try Switch camera.");
                }
            }, cam);
        } catch (CameraAccessException | IllegalStateException e) {
            fail("Could not start camera: " + e.getMessage());
        }
    }

    /** If the chosen lens has no flash of its own, try to switch the phone's torch on directly. */
    private void turnOnSeparateTorch() {
        if (torchCameraId == null) return;
        try {
            ((CameraManager) getSystemService(CAMERA_SERVICE)).setTorchMode(torchCameraId, true);
        } catch (Exception e) {
            setStatus("This lens can't use the flash at the same time. Try Switch camera.");
        }
    }

    private void turnOffSeparateTorch() {
        if (torchCameraId == null || cameraHasFlash.isEmpty() || cameraHasFlash.get(cameraIndex)) return;
        try {
            ((CameraManager) getSystemService(CAMERA_SERVICE)).setTorchMode(torchCameraId, false);
        } catch (Exception ignored) {
        }
    }

    /** Lock exposure once a finger is on, so auto-exposure doesn't fight the pulse signal. */
    private void setExposureLock(boolean lock) {
        if (session == null || request == null || !running || exposureLocked == lock) return;
        try {
            request.set(CaptureRequest.CONTROL_AE_LOCK, lock);
            request.set(CaptureRequest.CONTROL_AWB_LOCK, lock);
            session.setRepeatingRequest(request.build(), null, cam);
            exposureLocked = lock;
        } catch (CameraAccessException | IllegalStateException ignored) {
        }
    }

    /** Smallest output size at least minW x minH. format -1 means preview (SurfaceTexture). */
    private static Size pickSmallSize(CameraCharacteristics ch, int format, int minW, int minH) {
        Size fallback = new Size(Math.max(320, minW), Math.max(240, minH));
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) return fallback;
        Size[] sizes = format == -1 ? map.getOutputSizes(SurfaceTexture.class) : map.getOutputSizes(format);
        if (sizes == null || sizes.length == 0) return fallback;
        Size pick = null;
        for (Size s : sizes) {
            if (s.getWidth() < minW || s.getHeight() < minH) continue;
            if (pick == null || s.getWidth() * s.getHeight() < pick.getWidth() * pick.getHeight()) pick = s;
        }
        if (pick != null) return pick;
        Size[] sorted = Arrays.copyOf(sizes, sizes.length);
        Arrays.sort(sorted, (a, b) -> Integer.compare(b.getWidth() * b.getHeight(), a.getWidth() * a.getHeight()));
        return sorted[0];
    }

    private static Range<Integer> pickFps(CameraCharacteristics ch) {
        Range<Integer>[] ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges == null) return null;
        Range<Integer> best = null;
        for (Range<Integer> r : ranges) {
            if (r.getUpper() > 30) continue;
            if (best == null || r.getUpper() > best.getUpper()
                    || (r.getUpper().equals(best.getUpper()) && r.getLower() > best.getLower())) best = r;
        }
        return best;
    }

    private void closeCamera() {
        turnOffSeparateTorch();
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        try { if (device != null) device.close(); } catch (Exception ignored) { }
        device = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        reader = null;
        if (previewSurface != null) { previewSurface.release(); previewSurface = null; }
        request = null;
        exposureLocked = false;
        if (camThread != null) { camThread.quitSafely(); camThread = null; }
    }

    // ---------------------------------------------------------------- frames

    private void onFrame(ImageReader r) {
        Image img = null;
        try {
            img = r.acquireLatestImage();
            if (img == null || !running) return;
            int w = img.getWidth(), h = img.getHeight();
            Image.Plane[] p = img.getPlanes();
            double y = planeMean(p[0], w, h);
            double v = planeMean(p[2], w / 2, h / 2);   // Cr: how red the image is
            double t = img.getTimestamp() / 1e9;
            lastRedness = v;
            lastBrightness = y;

            // A fingertip lit by the flash gives a bright, strongly red image
            boolean finger = v > 150 && y > 25;
            if (finger) {
                offFrames = 0;
                if (!fingerOn) {
                    fingerOn = true;
                    fingerSince = System.currentTimeMillis();
                    detector.reset();
                }
                if (!exposureLocked && System.currentTimeMillis() - fingerSince > 1000) {
                    setExposureLock(true);
                    detector.reset();     // start clean once brightness is fixed
                }
                double red = y + 1.402 * (v - 128);
                detector.add(t, red);
            } else if (fingerOn && ++offFrames >= FINGER_OFF_FRAMES) {
                fingerOn = false;
                setExposureLock(false);
                detector.reset();
            }
            ui.post(this::refresh);
        } catch (IllegalStateException ignored) {
            // reader closed while stopping
        } finally {
            if (img != null) img.close();
        }
    }

    private static double planeMean(Image.Plane pl, int w, int h) {
        ByteBuffer b = pl.getBuffer();
        int rs = pl.getRowStride(), ps = pl.getPixelStride(), lim = b.limit();
        long sum = 0;
        int n = 0;
        for (int yy = h / 4; yy < 3 * h / 4; yy += 2) {
            int row = yy * rs;
            for (int xx = w / 4; xx < 3 * w / 4; xx += 2) {
                int idx = row + xx * ps;
                if (idx < lim) { sum += b.get(idx) & 0xFF; n++; }
            }
        }
        return n == 0 ? 0 : (double) sum / n;
    }

    // ---------------------------------------------------------------- UI updates

    private void refresh() {
        if (!running) return;
        if (!fingerOn) {
            int redPct = (int) Math.max(0, Math.min(100, (lastRedness - 128) / (150 - 128) * 100));
            fingerText.setText("Finger: not detected (red " + redPct + "% of needed)");
            fingerText.setTextColor(Color.LTGRAY);
            previewRing.setStroke(dp(4), Color.DKGRAY);
            statusText.setText(lastBrightness < 25
                    ? "Too dark – make sure your finger also covers the flash."
                    : "Cover the lens and the flash with your fingertip until the camera view is solid red.");
            bpmText.setText("--");
            progress.setProgress(0);
            pulseView.clear();
            return;
        }
        fingerText.setText("Finger: detected ✓");
        fingerText.setTextColor(GREEN);
        previewRing.setStroke(dp(4), GREEN);
        pulseView.update(detector);
        int bpm = detector.getBpm();
        progress.setProgress((int) (detector.getProgress() * 100));
        if (bpm > 0) {
            bpmText.setText(String.valueOf(bpm));
            statusText.setText("Keep still and breathe normally.");
        } else if (detector.getProgress() >= 0.95f) {
            statusText.setText("Signal unclear – press more lightly and keep very still.");
        } else {
            statusText.setText("Measuring… keep your finger still.");
        }
        long beat = detector.getBeatSerial();
        if (beat != lastBeatShown && bpm > 0) {
            lastBeatShown = beat;
            bpmText.animate().scaleX(1.08f).scaleY(1.08f).setDuration(90)
                    .withEndAction(() -> bpmText.animate().scaleX(1f).scaleY(1f).setDuration(160));
        }
    }

    private void setStatus(String s) {
        ui.post(() -> statusText.setText(s));
    }

    private void fail(String msg) {
        ui.post(() -> {
            running = false;
            startButton.setText("Start");
            closeCamera();
            statusText.setText(msg);
        });
    }
}
