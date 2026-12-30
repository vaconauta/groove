package com.bruno.groove;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.util.Range;
import android.util.Size;

import com.google.mediapipe.framework.image.BitmapImageBuilder;
import com.google.mediapipe.framework.image.MPImage;
import com.google.mediapipe.tasks.components.containers.Category;
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark;
import com.google.mediapipe.tasks.core.BaseOptions;
import com.google.mediapipe.tasks.core.Delegate;
import com.google.mediapipe.tasks.vision.core.RunningMode;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker;
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Câmera frontal → MediaPipe Hand Landmarker → 21 pontos por mão (até 2 mãos).
 * A imagem chega em pé e espelhada (como um espelho): a mão direita aparece à direita.
 * Coordenadas normalizadas 0..1 na imagem (x para a direita, y para baixo).
 */
final class HandTracker {
    static final String TAG = "GrooveHands";

    // pontos do modelo
    static final int WRIST = 0, THUMB_TIP = 4, INDEX_MCP = 5, INDEX_TIP = 8, MIDDLE_MCP = 9, MIDDLE_TIP = 12,
            RING_MCP = 13, RING_TIP = 16, PINKY_MCP = 17, PINKY_TIP = 20;
    /** Ligações do esqueleto da mão (pares de pontos), para desenhar. */
    static final int[] BONES = {0, 1, 1, 2, 2, 3, 3, 4, 0, 5, 5, 6, 6, 7, 7, 8, 5, 9, 9, 10, 10, 11, 11, 12,
            9, 13, 13, 14, 14, 15, 15, 16, 13, 17, 17, 18, 18, 19, 19, 20, 0, 17};

    static final class Hand {
        final float[] x = new float[21], y = new float[21], z = new float[21];
        boolean right;  // mão direita da pessoa (segundo o modelo)
        float score;

        float cx() { return (x[WRIST] + x[INDEX_MCP] + x[MIDDLE_MCP] + x[RING_MCP] + x[PINKY_MCP]) / 5f; }
        float cy() { return (y[WRIST] + y[INDEX_MCP] + y[MIDDLE_MCP] + y[RING_MCP] + y[PINKY_MCP]) / 5f; }

        /** Tamanho da palma (pulso → base do dedo médio), na proporção da imagem: régua para os gestos. */
        float palm(float aspect) { return dist(WRIST, MIDDLE_MCP, aspect); }

        float dist(int a, int b, float aspect) {
            float dx = (x[a] - x[b]) * aspect, dy = y[a] - y[b];
            return (float) Math.sqrt(dx * dx + dy * dy);
        }

        /** Polegar encostando no dedo (ponta 8, 12, 16 ou 20)? Com folga para não piscar. */
        boolean pinch(int tip, float aspect, boolean wasOn) {
            float r = dist(THUMB_TIP, tip, aspect) / Math.max(1e-4f, palm(aspect));
            return r < (wasOn ? 0.45f : 0.32f);
        }

        /** Quantos dedos estão levantados (estendidos), 0..5. */
        int fingersUp(float aspect) {
            int n = 0;
            int[][] f = {{8, 6}, {12, 10}, {16, 14}, {20, 18}};
            for (int[] p : f) if (dist(WRIST, p[0], aspect) > dist(WRIST, p[1], aspect) * 1.12f) n++;
            // polegar: ponta longe da base do mindinho em relação à base do polegar
            if (dist(THUMB_TIP, PINKY_MCP, aspect) > dist(2, PINKY_MCP, aspect) * 1.15f) n++;
            return n;
        }
    }

    static final class Frame {
        final List<Hand> hands;
        final int width, height;  // da imagem (em pé)
        final long latencyMs;     // da chegada do quadro até o resultado
        final long timeMs;

        Frame(List<Hand> hands, int w, int h, long lat, long t) {
            this.hands = hands; width = w; height = h; latencyMs = lat; timeMs = t;
        }

        float aspect() { return width / (float) Math.max(1, height); }
    }

    interface Listener {
        /** Na thread do MediaPipe: copie o que precisar e poste na UI. */
        void onFrame(Frame f);

        void onError(String msg);
    }

    private final Context ctx;
    private final Listener listener;
    private HandlerThread thread;
    private Handler handler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private HandLandmarker landmarker;
    private int sensorW, sensorH, rot;
    private boolean swap;
    private ByteBuffer rgba;
    private final Bitmap[] pool = new Bitmap[3];
    private int poolIdx;
    private volatile Bitmap latest;
    private volatile boolean busy;
    private long lastTs;
    String backend = "";
    /** Graus a mais para girar a imagem (se o celular estiver em uma posição que a conta não pegou). */
    int extraRot;

    HandTracker(Context c, Listener l) {
        ctx = c.getApplicationContext();
        listener = l;
    }

    /** Último quadro da câmera (em pé, espelhado), para desenhar atrás das mãos. */
    Bitmap preview() { return latest; }

    /** displayDeg: rotação da tela (0/90/180/270). */
    @SuppressLint("MissingPermission")
    void start(int displayDeg) {
        thread = new HandlerThread("hands");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.post(() -> {
            try {
                if (landmarker == null) landmarker = build();
                openCamera(displayDeg);
            } catch (Throwable e) {
                Log.e(TAG, "start", e);
                listener.onError(e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    void stop() {
        if (handler == null) return;
        Handler h = handler;
        HandlerThread t = thread;
        handler = null;
        thread = null;
        h.post(() -> {
            try {
                if (session != null) session.close();
                if (camera != null) camera.close();
                if (reader != null) reader.close();
            } catch (Throwable ignored) {
            }
            session = null;
            camera = null;
            reader = null;
            t.quitSafely();
        });
    }

    void close() {
        stop();
        HandLandmarker l = landmarker;
        landmarker = null;
        if (l != null) new Thread(() -> { try { Thread.sleep(400); l.close(); } catch (Throwable ignored) {} }).start();
    }

    private HandLandmarker build() throws Exception {
        ByteBuffer model;
        try (InputStream in = ctx.getAssets().open("hand_landmarker.task")) {
            byte[] b = new byte[in.available() > 0 ? in.available() : 8 << 20];
            int n = 0, r;
            while ((r = in.read(b, n, b.length - n)) > 0) {
                n += r;
                if (n == b.length) b = java.util.Arrays.copyOf(b, b.length * 2);
            }
            model = ByteBuffer.allocateDirect(n).order(ByteOrder.nativeOrder());
            model.put(b, 0, n).rewind();
        }
        Exception last = null;
        for (Delegate d : new Delegate[]{Delegate.GPU, Delegate.CPU}) {
            try {
                HandLandmarker.HandLandmarkerOptions o = HandLandmarker.HandLandmarkerOptions.builder()
                        .setBaseOptions(BaseOptions.builder().setModelAssetBuffer(model).setDelegate(d).build())
                        .setRunningMode(RunningMode.LIVE_STREAM)
                        .setNumHands(2)
                        .setMinHandDetectionConfidence(0.5f)
                        .setMinHandPresenceConfidence(0.5f)
                        .setMinTrackingConfidence(0.5f)
                        .setResultListener(this::onResult)
                        .setErrorListener(e -> { busy = false; listener.onError(String.valueOf(e.getMessage())); })
                        .build();
                HandLandmarker l = HandLandmarker.createFromOptions(ctx, o);
                backend = d == Delegate.GPU ? "GPU" : "CPU";
                Log.i(TAG, "MediaPipe na " + backend);
                return l;
            } catch (Exception e) {
                Log.w(TAG, "delegate " + d + " falhou: " + e);
                last = e;
            }
        }
        throw last;
    }

    @SuppressLint("MissingPermission")
    private void openCamera(int displayDeg) throws CameraAccessException {
        CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
        String id = null;
        int sensorDeg = 270;
        for (String c : cm.getCameraIdList()) {
            CameraCharacteristics ch = cm.getCameraCharacteristics(c);
            Integer f = ch.get(CameraCharacteristics.LENS_FACING);
            if (f != null && f == CameraCharacteristics.LENS_FACING_FRONT) {
                id = c;
                Integer so = ch.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (so != null) sensorDeg = so;
                break;
            }
        }
        if (id == null) throw new IllegalStateException("câmera frontal não encontrada");
        CameraCharacteristics ch = cm.getCameraCharacteristics(id);
        StreamConfigurationMap map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size best = new Size(640, 480);
        if (map != null) {
            double bestScore = 1e18;
            for (Size s : map.getOutputSizes(ImageFormat.YUV_420_888)) {
                // perto de 640×480: pequeno o bastante para ser rápido, grande o bastante para mãos a 1-2 m
                double sc = Math.abs(s.getWidth() * s.getHeight() - 640 * 480) + 2000 * Math.abs(s.getWidth() / (double) s.getHeight() - 4 / 3.0);
                if (sc < bestScore) { bestScore = sc; best = s; }
            }
        }
        sensorW = best.getWidth();
        sensorH = best.getHeight();
        // frontal: gira o quadro cru (sensor + rotação da tela), depois espelha. Conferido no S24: sensor 270 + tela 90 → 0
        rot = ((sensorDeg + displayDeg + extraRot) % 360 + 360) % 360;
        swap = rot == 90 || rot == 270;
        int ow = swap ? sensorH : sensorW, oh = swap ? sensorW : sensorH;
        rgba = ByteBuffer.allocateDirect(ow * oh * 4);
        for (int i = 0; i < pool.length; i++) pool[i] = Bitmap.createBitmap(ow, oh, Bitmap.Config.ARGB_8888);
        Log.i(TAG, "câmera " + id + " " + sensorW + "x" + sensorH + " sensor " + sensorDeg + "° tela " + displayDeg + "° → girar " + rot + "°");

        reader = ImageReader.newInstance(sensorW, sensorH, ImageFormat.YUV_420_888, 3);
        reader.setOnImageAvailableListener(this::onImage, handler);
        Range<Integer> fps = null;
        Range<Integer>[] ranges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        if (ranges != null) for (Range<Integer> r : ranges)
            if (r.getUpper() == 30 && (fps == null || r.getLower() > fps.getLower())) fps = r;
        final Range<Integer> fpsRange = fps;
        cm.openCamera(id, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice c) {
                camera = c;
                try {
                    //noinspection deprecation
                    c.createCaptureSession(Collections.singletonList(reader.getSurface()), new CameraCaptureSession.StateCallback() {
                        @Override public void onConfigured(CameraCaptureSession s) {
                            session = s;
                            try {
                                CaptureRequest.Builder rb = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                rb.addTarget(reader.getSurface());
                                if (fpsRange != null) rb.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange);
                                s.setRepeatingRequest(rb.build(), null, handler);
                            } catch (Exception e) {
                                listener.onError("câmera: " + e.getMessage());
                            }
                        }

                        @Override public void onConfigureFailed(CameraCaptureSession s) {
                            listener.onError("a câmera recusou a configuração");
                        }
                    }, handler);
                } catch (Exception e) {
                    listener.onError("câmera: " + e.getMessage());
                }
            }

            @Override public void onDisconnected(CameraDevice c) {
                c.close();
                camera = null;
            }

            @Override public void onError(CameraDevice c, int error) {
                c.close();
                camera = null;
                listener.onError("a câmera deu erro " + error + (error == ERROR_CAMERA_IN_USE ? " (em uso por outro app)" : ""));
            }
        }, handler);
    }

    private void onImage(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        try {
            Image.Plane[] p = img.getPlanes();
            Native.yuvToRgba(p[0].getBuffer(), p[1].getBuffer(), p[2].getBuffer(), sensorW, sensorH, p[0].getRowStride(),
                    p[1].getRowStride(), p[1].getPixelStride(), rot, true, rgba);
        } finally {
            img.close();
        }
        Bitmap bm = pool[poolIdx];
        poolIdx = (poolIdx + 1) % pool.length;
        rgba.rewind();
        bm.copyPixelsFromBuffer(rgba);
        latest = bm;
        HandLandmarker l = landmarker;
        if (l == null || busy) return; // a IA ainda está no quadro anterior: só atualiza a imagem
        long ts = SystemClock.uptimeMillis();
        if (ts <= lastTs) ts = lastTs + 1;
        lastTs = ts;
        busy = true;
        try {
            MPImage mp = new BitmapImageBuilder(bm).build();
            l.detectAsync(mp, ts);
        } catch (Throwable e) {
            busy = false;
            Log.w(TAG, "detect", e);
        }
    }

    private void onResult(HandLandmarkerResult res, MPImage input) {
        busy = false;
        long now = SystemClock.uptimeMillis();
        List<Hand> out = new ArrayList<>(2);
        List<List<NormalizedLandmark>> lms = res.landmarks();
        List<List<Category>> hd = res.handedness();
        for (int i = 0; i < lms.size(); i++) {
            List<NormalizedLandmark> pts = lms.get(i);
            if (pts.size() < 21) continue;
            Hand h = new Hand();
            for (int k = 0; k < 21; k++) {
                NormalizedLandmark p = pts.get(k);
                h.x[k] = p.x();
                h.y[k] = p.y();
                h.z[k] = p.z();
            }
            if (i < hd.size() && !hd.get(i).isEmpty()) {
                Category c = hd.get(i).get(0);
                h.right = "Right".equalsIgnoreCase(c.categoryName());
                h.score = c.score();
            }
            out.add(h);
        }
        int w = swap ? sensorH : sensorW, hh = swap ? sensorW : sensorH;
        listener.onFrame(new Frame(out, w, hh, now - res.timestampMs(), now));
    }
}
