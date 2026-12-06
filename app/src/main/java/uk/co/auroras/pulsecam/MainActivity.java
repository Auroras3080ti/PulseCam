package uk.co.auroras.pulsecam;

import android.Manifest;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Typeface;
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
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.nio.ByteBuffer;
import java.util.Collections;

public class MainActivity extends Activity {

    private static final int REQ_CAMERA = 1;
    private static final int FINGER_OFF_FRAMES = 8;

    private TextView bpmText, statusText;
    private ProgressBar progress;
    private PulseView pulseView;
    private Button startButton;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private HandlerThread camThread;
    private Handler cam;
    private CameraDevice device;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest.Builder request;

    private final PulseDetector detector = new PulseDetector();
    private volatile boolean running;
    private volatile boolean fingerOn;
    private int offFrames;
    private long lastBeatShown;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        buildUi();
    }

    private int dp(float v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(Color.rgb(18, 18, 24));
        root.setPadding(dp(24), dp(40), dp(24), dp(24));
        root.setGravity(Gravity.CENTER_HORIZONTAL);

        TextView title = new TextView(this);
        title.setText("PulseCam");
        title.setTextColor(Color.WHITE);
        title.setTextSize(22);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        bpmText = new TextView(this);
        bpmText.setText("--");
        bpmText.setTextColor(Color.rgb(255, 72, 96));
        bpmText.setTextSize(96);
        bpmText.setTypeface(Typeface.DEFAULT_BOLD);
        bpmText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(24);
        root.addView(bpmText, lp);

        TextView unit = new TextView(this);
        unit.setText("BPM");
        unit.setTextColor(Color.LTGRAY);
        unit.setTextSize(18);
        unit.setGravity(Gravity.CENTER);
        root.addView(unit, new LinearLayout.LayoutParams(-1, -2));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(-1, dp(8));
        pp.topMargin = dp(16);
        root.addView(progress, pp);

        statusText = new TextView(this);
        statusText.setText("Press Start, then gently cover the rear camera and flash with your fingertip.");
        statusText.setTextColor(Color.WHITE);
        statusText.setTextSize(16);
        statusText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams sp = new LinearLayout.LayoutParams(-1, -2);
        sp.topMargin = dp(16);
        root.addView(statusText, sp);

        pulseView = new PulseView(this);
        LinearLayout.LayoutParams wp = new LinearLayout.LayoutParams(-1, 0, 1f);
        wp.topMargin = dp(16);
        wp.bottomMargin = dp(16);
        root.addView(pulseView, wp);

        startButton = new Button(this);
        startButton.setText("Start");
        startButton.setOnClickListener(v -> {
            if (running) stopMeasuring(); else startMeasuring();
        });
        root.addView(startButton, new LinearLayout.LayoutParams(-1, dp(56)));

        TextView note = new TextView(this);
        note.setText("For general interest only, not a medical device. The flash can make the lens warm.");
        note.setTextColor(Color.GRAY);
        note.setTextSize(12);
        note.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(-1, -2);
        np.topMargin = dp(12);
        root.addView(note, np);

        setContentView(root);
    }

    // ---------------------------------------------------------------- start / stop

    private void startMeasuring() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAMERA);
            return;
        }
        detector.reset();
        pulseView.clear();
        bpmText.setText("--");
        progress.setProgress(0);
        fingerOn = false;
        offFrames = 0;
        running = true;
        startButton.setText("Stop");
        statusText.setText("Starting camera…");
        openCamera();
    }

    private void stopMeasuring() {
        running = false;
        startButton.setText("Start");
        closeCamera();
        int bpm = detector.getBpm();
        statusText.setText(bpm > 0 ? "Last reading: " + bpm + " BPM" : "Stopped.");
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

    private void openCamera() {
        camThread = new HandlerThread("pulse-camera");
        camThread.start();
        cam = new Handler(camThread.getLooper());
        CameraManager mgr = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            String id = null;
            boolean hasFlash = false;
            for (String c : mgr.getCameraIdList()) {
                CameraCharacteristics ch = mgr.getCameraCharacteristics(c);
                Integer facing = ch.get(CameraCharacteristics.LENS_FACING);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_BACK) continue;
                Boolean flash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (id == null || (Boolean.TRUE.equals(flash) && !hasFlash)) {
                    id = c;
                    hasFlash = Boolean.TRUE.equals(flash);
                }
            }
            if (id == null) {
                fail("No rear camera found.");
                return;
            }
            if (!hasFlash) setStatus("No flash found – try in bright light.");

            CameraCharacteristics ch = mgr.getCameraCharacteristics(id);
            Size size = pickSmallSize(ch);
            Range<Integer> fps = pickFps(ch);

            reader = ImageReader.newInstance(size.getWidth(), size.getHeight(), ImageFormat.YUV_420_888, 3);
            reader.setOnImageAvailableListener(this::onFrame, cam);

            final Range<Integer> fpsRange = fps;
            mgr.openCamera(id, new CameraDevice.StateCallback() {
                @Override public void onOpened(CameraDevice d) {
                    device = d;
                    if (!running) { closeCamera(); return; }
                    startSession(fpsRange);
                }
                @Override public void onDisconnected(CameraDevice d) { d.close(); device = null; }
                @Override public void onError(CameraDevice d, int error) {
                    d.close(); device = null;
                    fail("Camera error (" + error + "). Is another app using it?");
                }
            }, cam);
        } catch (CameraAccessException | SecurityException e) {
            fail("Could not open camera: " + e.getMessage());
        }
    }

    @SuppressWarnings("deprecation")
    private void startSession(Range<Integer> fps) {
        try {
            request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(reader.getSurface());
            request.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO);
            request.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON);
            request.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_TORCH);
            if (fps != null) request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps);

            device.createCaptureSession(Collections.singletonList(reader.getSurface()),
                    new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                s.setRepeatingRequest(request.build(), null, cam);
                                setStatus("Cover the rear camera and flash with your fingertip.");
                                // Lock exposure once it has settled so auto-exposure doesn't fight the signal
                                cam.postDelayed(() -> lockExposure(true), 2000);
                            } catch (CameraAccessException | IllegalStateException e) {
                                fail("Camera stopped: " + e.getMessage());
                            }
                        }
                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            fail("Could not configure the camera.");
                        }
                    }, cam);
        } catch (CameraAccessException | IllegalStateException e) {
            fail("Could not start camera: " + e.getMessage());
        }
    }

    private void lockExposure(boolean lock) {
        if (session == null || request == null || !running) return;
        try {
            request.set(CaptureRequest.CONTROL_AE_LOCK, lock);
            request.set(CaptureRequest.CONTROL_AWB_LOCK, lock);
            session.setRepeatingRequest(request.build(), null, cam);
        } catch (CameraAccessException | IllegalStateException ignored) {
        }
    }

    private static Size pickSmallSize(CameraCharacteristics ch) {
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size best = new Size(320, 240);
        if (map == null) return best;
        Size[] sizes = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (sizes == null || sizes.length == 0) return best;
        Size pick = null;
        for (Size s : sizes) {
            if (s.getWidth() < 160 || s.getHeight() < 120) continue;
            if (pick == null || s.getWidth() * s.getHeight() < pick.getWidth() * pick.getHeight()) pick = s;
        }
        return pick != null ? pick : sizes[sizes.length - 1];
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
        try { if (session != null) session.close(); } catch (Exception ignored) { }
        session = null;
        try { if (device != null) device.close(); } catch (Exception ignored) { }
        device = null;
        try { if (reader != null) reader.close(); } catch (Exception ignored) { }
        reader = null;
        request = null;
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

            // A fingertip lit by the flash gives a bright, strongly red image
            boolean finger = v > 150 && y > 25;
            if (finger) {
                offFrames = 0;
                if (!fingerOn) { fingerOn = true; detector.reset(); }
                double red = y + 1.402 * (v - 128);
                detector.add(t, red);
            } else if (fingerOn && ++offFrames >= FINGER_OFF_FRAMES) {
                fingerOn = false;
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
            statusText.setText("Cover the rear camera and flash with your fingertip.");
            bpmText.setText("--");
            progress.setProgress(0);
            pulseView.clear();
            return;
        }
        pulseView.update(detector);
        int bpm = detector.getBpm();
        progress.setProgress((int) (detector.getProgress() * 100));
        if (bpm > 0) {
            bpmText.setText(String.valueOf(bpm));
            statusText.setText("Keep still and breathe normally.");
        } else {
            statusText.setText("Measuring… keep your finger still.");
        }
        long beat = detector.getBeatSerial();
        if (beat != lastBeatShown) {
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
