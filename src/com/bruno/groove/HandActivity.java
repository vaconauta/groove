package com.bruno.groove;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.Surface;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

/**
 * Instrumentos tocados com as mãos na frente da câmera (MediaPipe Hand Landmarker).
 * Teremim: a altura da mão direita é a nota; a altura da esquerda é o volume; pinça na direita cala.
 */
public class HandActivity extends Activity implements HandTracker.Listener {
    private static final int FINGER = 60;           // "dedo" do motor reservado para o teremim
    private static final float RANGE = 36;          // 3 oitavas na altura da tela
    private static final float TOP = 0.12f, BOTTOM = 0.88f; // faixa útil da imagem (y), fora disso satura
    private static final String[] NOTE = {"C", "C#", "D", "D#", "E", "F", "F#", "G", "G#", "A", "A#", "B"};
    private static final String[] SCALE_NAMES = {"Livre", "Maior", "Menor", "Penta maior", "Penta menor", "Blues"};
    private static final int[][] SCALES = {null, {0, 2, 4, 5, 7, 9, 11}, {0, 2, 3, 5, 7, 8, 10}, {0, 2, 4, 7, 9},
            {0, 3, 5, 7, 10}, {0, 3, 5, 6, 7, 10}};
    private static final String[] SOUND_NAMES = {"Violino", "Assobio", "Coral", "Flauta", "Synth", "Cello", "Ocarina", "Sax"};
    private static final int[] SOUND_PROGRAMS = {40, 78, 52, 73, 81, 42, 79, 65};

    private final Handler ui = new Handler(Looper.getMainLooper());
    private Ui u;
    private SharedPreferences prefs;
    private HandTracker tracker;
    private Stage stage;
    private TextView status, soundChip, scaleChip, keyChip, msg;
    private boolean started, audioReady;

    // estado do teremim (UI thread)
    private volatile HandTracker.Frame frame;
    private int sound, scale, tonic;
    private boolean playing, muted;
    private float note = -1, target = -1, snapped = -1;  // nota (MIDI contínuo)
    private float vol = 0.8f, gainSent = -1, bendSent = 99;
    private int center;                                   // tecla tocada; o bend leva até a nota
    private long lastSeen, lastTick, fpsT0;
    private int fpsN;
    private float fps;
    private HandTracker.Hand pitchHand, volHand;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        u = new Ui(this);
        prefs = getSharedPreferences("groove", MODE_PRIVATE);
        sound = prefs.getInt("handSound", 0);
        scale = prefs.getInt("handScale", 3);
        tonic = prefs.getInt("handTonic", 9); // Lá: penta menor de Lá cabe em quase tudo
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        stage = new Stage(this);
        root.addView(stage, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout bar = u.row();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(u.dp(12), u.dp(10), u.dp(12), u.dp(6));
        bar.addView(u.chip("‹", v -> finish()), gap());
        TextView title = u.text("Teremim", 18, Views.TEXT, true);
        bar.addView(title, gap());
        soundChip = u.chip("", v -> pickSound());
        bar.addView(soundChip, gap());
        scaleChip = u.chip("", v -> { scale = (scale + 1) % SCALES.length; snapped = -1; savePrefs(); });
        bar.addView(scaleChip, gap());
        keyChip = u.chip("", v -> { tonic = (tonic + 1) % 12; snapped = -1; savePrefs(); });
        keyChip.setOnLongClickListener(v -> { tonic = (tonic + 11) % 12; snapped = -1; savePrefs(); return true; });
        bar.addView(keyChip, gap());
        bar.addView(u.chip("↻", v -> rotateCamera()), gap());
        status = u.text("", 12, Views.MUTED, false);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(0, -2, 1f);
        status.setGravity(Gravity.END);
        bar.addView(status, slp);
        root.addView(bar, new FrameLayout.LayoutParams(-1, -2, Gravity.TOP));

        msg = u.text("", 15, Views.TEXT, false);
        msg.setGravity(Gravity.CENTER);
        msg.setShadowLayer(6, 0, 0, Color.BLACK);
        FrameLayout.LayoutParams mlp = new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM);
        mlp.bottomMargin = u.dp(18);
        root.addView(msg, mlp);
        setContentView(root);
        immersive();
        updateChips();

        tracker = new HandTracker(this, this);
        tracker.extraRot = prefs.getInt("handRot2", 0);
        msg.setText("Carregando o som…");
        Bank.ensure(this, err -> {
            if (err != null) { msg.setText(err); return; }
            audioReady = true;
            applySound();
            if (!started) msg.setText(help());
        });
    }

    private LinearLayout.LayoutParams gap() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = u.dp(8);
        return lp;
    }

    private String help() {
        return "Mão DIREITA: altura = nota   ·   Mão ESQUERDA: altura = volume   ·   Pinça na direita = silêncio";
    }

    private void savePrefs() {
        prefs.edit().putInt("handSound", sound).putInt("handScale", scale).putInt("handTonic", tonic).apply();
        updateChips();
    }

    private void updateChips() {
        soundChip.setText("♪ " + SOUND_NAMES[sound]);
        scaleChip.setText(SCALE_NAMES[scale]);
        keyChip.setText("Tom " + NOTE[tonic]);
        keyChip.setAlpha(scale == 0 ? 0.5f : 1f);
    }

    private void pickSound() {
        new AlertDialog.Builder(this).setTitle("Som").setItems(SOUND_NAMES, (d, i) -> {
            sound = i;
            savePrefs();
            applySound();
        }).show();
    }

    private void applySound() {
        if (!audioReady) return;
        int idx = Native.findPreset(0, SOUND_PROGRAMS[sound]);
        if (idx < 0) idx = Math.max(0, Native.findPreset(0, 0));
        if (playing) stopNote();
        Native.setPreset(idx);
    }

    private void rotateCamera() {
        tracker.extraRot = (tracker.extraRot + 90) % 360;
        prefs.edit().putInt("handRot2", tracker.extraRot).apply();
        restartCamera();
    }

    // ───────────────────────── ciclo de vida ─────────────────────────

    @Override protected void onStart() {
        super.onStart();
        Bank.acquire();
    }

    @Override protected void onResume() {
        super.onResume();
        immersive();
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startCamera();
        else requestPermissions(new String[]{Manifest.permission.CAMERA}, 7);
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] res) {
        super.onRequestPermissionsResult(code, perms, res);
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) startCamera();
        else msg.setText("Sem a câmera não dá para ver as mãos. Libere a câmera para o Groove nas configurações.");
    }

    @Override protected void onPause() {
        stopCamera();
        stopNote();
        super.onPause();
    }

    @Override protected void onStop() {
        Bank.release();
        super.onStop();
    }

    @Override protected void onDestroy() {
        tracker.close();
        super.onDestroy();
    }

    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c);
        restartCamera(); // virou o celular (paisagem para o outro lado): a imagem precisa girar diferente
    }

    private int displayDeg() {
        int r = getWindowManager().getDefaultDisplay().getRotation();
        return r == Surface.ROTATION_90 ? 90 : r == Surface.ROTATION_180 ? 180 : r == Surface.ROTATION_270 ? 270 : 0;
    }

    private void startCamera() {
        if (started) return;
        started = true;
        tracker.start(displayDeg());
        stage.postInvalidateOnAnimation();
    }

    private void stopCamera() {
        if (!started) return;
        started = false;
        tracker.stop();
    }

    private void restartCamera() {
        if (!started) return;
        stopCamera();
        startCamera();
    }

    private void immersive() {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = getWindow().getInsetsController();
            if (c != null) {
                c.hide(WindowInsets.Type.systemBars());
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        }
    }

    // ───────────────────────── mãos → som ─────────────────────────

    @Override public void onFrame(HandTracker.Frame f) {
        frame = f; // o desenho (a cada quadro da tela) lê daqui
    }

    @Override public void onError(String m) {
        ui.post(() -> msg.setText("Câmera/IA: " + m));
    }

    private float lowNote() { return 48 + tonic; } // a 3 oitavas acima: tônica em cima e em baixo

    /** Altura (y na imagem) → nota contínua. */
    private float noteAt(float y) {
        float p = 1f - (y - TOP) / (BOTTOM - TOP);
        p = Math.max(0f, Math.min(1f, p));
        return lowNote() + p * RANGE;
    }

    private float yOf(float n) {
        return BOTTOM - (n - lowNote()) / RANGE * (BOTTOM - TOP);
    }

    /** Nota da escala mais perto, com folga para não ficar pulando entre duas vizinhas. */
    private float snap(float n) {
        int[] sc = SCALES[scale];
        if (sc == null) return n;
        if (snapped >= 0 && Math.abs(n - snapped) < 0.75f) return snapped;
        float best = n, bd = 99;
        int base = (int) Math.floor(n) - 3;
        for (int k = base; k <= base + 7; k++) {
            int pc = ((k - tonic) % 12 + 12) % 12;
            for (int s : sc)
                if (s == pc && Math.abs(k - n) < bd) { bd = Math.abs(k - n); best = k; }
        }
        snapped = best;
        return best;
    }

    /** Roda a cada quadro da tela (até 120 Hz): suaviza a nota e o volume entre os quadros da câmera (30 Hz). */
    private void tick() {
        long now = SystemClock.uptimeMillis();
        float dt = lastTick == 0 ? 0.016f : Math.min(0.1f, (now - lastTick) / 1000f);
        lastTick = now;
        HandTracker.Frame f = frame;
        pitchHand = volHand = null;
        if (f != null && now - f.timeMs < 300) {
            List<HandTracker.Hand> hs = f.hands;
            if (hs.size() >= 2) {
                HandTracker.Hand a = hs.get(0), b = hs.get(1);
                pitchHand = a.cx() > b.cx() ? a : b;
                volHand = pitchHand == a ? b : a;
            } else if (hs.size() == 1) {
                HandTracker.Hand h = hs.get(0);
                if (h.cx() >= 0.5f) pitchHand = h; else volHand = h;
            }
        }
        float aspect = f == null ? 4 / 3f : f.aspect();
        if (pitchHand != null) {
            lastSeen = now;
            muted = pitchHand.pinch(HandTracker.INDEX_TIP, aspect, muted);
            target = snap(noteAt(pitchHand.cy()));
        }
        if (volHand != null) {
            float v = 1f - (volHand.cy() - 0.15f) / 0.7f;
            vol = Math.max(0f, Math.min(1f, v));
        } else if (pitchHand != null) {
            vol += (0.8f - vol) * Math.min(1f, dt * 4); // só a direita: volume fixo
        }

        if (!audioReady) return;
        boolean handHere = pitchHand != null || now - lastSeen < 150;
        if (handHere && target > 0) {
            if (!playing) {
                center = Math.round(lowNote() + RANGE / 2);
                note = target;
                Native.noteOn(FINGER, center, 0.85f);
                playing = true;
                gainSent = -1;
                bendSent = 99;
                Native.vibrato(FINGER, SCALES[scale] == null ? 0f : 0.12f);
            }
            // glide: na escala, desliza rápido até a nota; livre, só tira o tremido da detecção
            float tau = SCALES[scale] == null ? 0.05f : 0.03f;
            note += (target - note) * (1f - (float) Math.exp(-dt / tau));
            float bend = note - center;
            if (Math.abs(bend - bendSent) > 0.005f) { Native.bend(FINGER, bend); bendSent = bend; }
            float g = muted ? 0f : (float) Math.pow(vol, 1.6);
            if (Math.abs(g - gainSent) > 0.004f) { Native.fingerGain(FINGER, g); gainSent = g; }
        } else if (playing) {
            if (gainSent != 0f) { Native.fingerGain(FINGER, 0f); gainSent = 0f; }
            if (now - lastSeen > 450) stopNote();
        }
    }

    private void stopNote() {
        if (!playing) return;
        playing = false;
        Native.noteOff(FINGER);
        Native.fingerGain(FINGER, 1f);
        snapped = -1;
    }

    private String noteName(float n) {
        int k = Math.round(n);
        return NOTE[((k % 12) + 12) % 12] + (k / 12 - 1);
    }

    // ───────────────────────── desenho ─────────────────────────

    private final class Stage extends View {
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), dim = new Paint(), txt = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Rect src = new Rect();
        final RectF dst = new RectF();
        float sc, ox, oy, bw = 480, bh = 640;

        Stage(Context c) {
            super(c);
            dim.setColor(0x8C000000);
            txt.setColor(Views.TEXT);
            txt.setTextSize(u.dp(13));
        }

        float X(float nx) { return ox + nx * bw * sc; }

        float Y(float ny) { return oy + ny * bh * sc; }

        @Override protected void onDraw(Canvas c) {
            tick();
            int W = getWidth(), H = getHeight();
            Bitmap bm = tracker.preview();
            if (bm != null) { bw = bm.getWidth(); bh = bm.getHeight(); }
            sc = Math.max(W / bw, H / bh); // preenche a tela (corta as sobras), igual para imagem e pontos
            ox = (W - bw * sc) / 2;
            oy = (H - bh * sc) / 2;
            if (bm != null) {
                src.set(0, 0, bm.getWidth(), bm.getHeight());
                dst.set(ox, oy, ox + bw * sc, oy + bh * sc);
                c.drawBitmap(bm, src, dst, null);
            }
            c.drawRect(0, 0, W, H, dim);

            // linhas das notas (lado direito) e régua de volume (lado esquerdo)
            float xL = X(0.5f), xR = W;
            int[] scl = SCALES[scale];
            for (int k = (int) Math.ceil(lowNote()); k <= lowNote() + RANGE; k++) {
                int pc = ((k - tonic) % 12 + 12) % 12;
                boolean inScale = scl == null ? (NOTE[((k % 12) + 12) % 12].length() == 1) : contains(scl, pc);
                if (!inScale) continue;
                float y = Y(yOf(k));
                boolean root = pc == 0;
                boolean cur = playing && Math.round(note) == k;
                p.setStrokeWidth(u.dp(cur ? 3 : root ? 1.6f : 0.8f));
                p.setColor(cur ? Views.ACCENT : root ? 0xCCF6ECDD : 0x55F6ECDD);
                c.drawLine(xL, y, xR, y, p);
                txt.setColor(cur ? Views.ACCENT : 0xBBF6ECDD);
                txt.setTextSize(u.dp(root || cur ? 14 : 11));
                c.drawText(noteName(k), xR - u.dp(44), y - u.dp(3), txt);
            }
            // volume
            float vx = u.dp(28), vt = Y(0.15f), vb = Y(0.85f);
            p.setColor(0x44F6ECDD);
            p.setStrokeWidth(u.dp(10));
            p.setStrokeCap(Paint.Cap.ROUND);
            c.drawLine(vx, vt, vx, vb, p);
            p.setColor(muted ? Views.MUTED : Views.CORAL);
            c.drawLine(vx, vb, vx, vb - (vb - vt) * vol, p);
            p.setStrokeCap(Paint.Cap.BUTT);

            drawHand(c, volHand, Views.CORAL);
            drawHand(c, pitchHand, Views.ACCENT);

            // nota atual
            if (playing && pitchHand != null) {
                txt.setColor(muted ? Views.MUTED : Views.ACCENT);
                txt.setTextSize(u.dp(46));
                txt.setFakeBoldText(true);
                String s = muted ? "—" : noteName(note);
                c.drawText(s, X(pitchHand.cx()) - u.dp(110), Y(pitchHand.cy()) + u.dp(16), txt);
                txt.setFakeBoldText(false);
            }

            // status (a cada ~0,5 s)
            HandTracker.Frame f = frame;
            fpsN++;
            long now = SystemClock.uptimeMillis();
            if (now - fpsT0 > 500) {
                fps = 0; // quadros da câmera com mão analisada
                String st = tracker.backend.isEmpty() ? "iniciando…" : "IA na " + tracker.backend;
                if (f != null) st += " · " + f.latencyMs + " ms · " + f.hands.size() + (f.hands.size() == 1 ? " mão" : " mãos");
                status.setText(st);
                if (started && audioReady)
                    msg.setText(f == null || f.hands.isEmpty() ? help() : "");
                fpsT0 = now;
            }
            if (started) postInvalidateOnAnimation();
        }

        void drawHand(Canvas c, HandTracker.Hand h, int color) {
            if (h == null) return;
            p.setColor(color);
            p.setStrokeWidth(u.dp(3));
            for (int i = 0; i < HandTracker.BONES.length; i += 2) {
                int a = HandTracker.BONES[i], b = HandTracker.BONES[i + 1];
                c.drawLine(X(h.x[a]), Y(h.y[a]), X(h.x[b]), Y(h.y[b]), p);
            }
            for (int k = 0; k < 21; k++) c.drawCircle(X(h.x[k]), Y(h.y[k]), u.dp(k % 4 == 0 && k > 0 ? 5 : 3.5f), p);
            // centro da palma (o ponto que vale)
            p.setColor(Color.WHITE);
            c.drawCircle(X(h.cx()), Y(h.cy()), u.dp(7), p);
        }
    }

    private static boolean contains(int[] a, int v) {
        for (int x : a) if (x == v) return true;
        return false;
    }
}
