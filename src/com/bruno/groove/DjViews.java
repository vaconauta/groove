package com.bruno.groove;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;

/** Controles desenhados do DJ: knob, fader, prato (jog), grade de pads e pad XY. */
final class DjViews {
    interface OnValue {
        void value(float v);
    }

    static Paint label(float dp) {
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        p.setTextSize(9.5f * dp);
        p.setColor(Views.MUTED);
        return p;
    }

    // ───────────────────────── Knob ─────────────────────────

    /** Botão giratório: arraste para cima/baixo; toque duplo volta ao neutro. bipolar = centro é o zero. */
    static final class Knob extends View {
        float value, def;
        final boolean bipolar;
        final String name;
        int color = Views.ACCENT;
        OnValue listener;
        private final float dp;
        private final Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG), arc = new Paint(Paint.ANTI_ALIAS_FLAG),
                cap = new Paint(Paint.ANTI_ALIAS_FLAG), tick = new Paint(Paint.ANTI_ALIAS_FLAG), lbl;
        private float lastY;
        private long lastTap;
        private final RectF r = new RectF();

        Knob(Context c, String name, float def, boolean bipolar) {
            super(c);
            this.name = name;
            this.def = def;
            this.value = def;
            this.bipolar = bipolar;
            dp = c.getResources().getDisplayMetrics().density;
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3.5f * dp);
            ring.setColor(Views.LINE);
            ring.setStrokeCap(Paint.Cap.ROUND);
            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeWidth(3.5f * dp);
            arc.setStrokeCap(Paint.Cap.ROUND);
            tick.setStrokeWidth(2.2f * dp);
            tick.setStrokeCap(Paint.Cap.ROUND);
            tick.setColor(Views.TEXT);
            lbl = label(dp);
            lbl.setTextSize(8.5f * dp);
        }

        void set(float v, boolean notify) {
            value = Math.max(0, Math.min(1, v));
            if (notify && listener != null) listener.value(value);
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    lastY = e.getY();
                    long now = SystemClock.uptimeMillis();
                    if (now - lastTap < 300) {
                        set(def, true);
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    }
                    lastTap = now;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dv = (lastY - e.getY()) / (150 * dp);
                    lastY = e.getY();
                    float old = value;
                    float nv = value + dv;
                    // "trava" suave no neutro (fácil de voltar ao centro do EQ)
                    if ((old - def) * (nv - def) < 0) { nv = def; performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); }
                    set(nv, true);
                    return true;
            }
            return true;
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float lblH = 10 * dp;
            float rad = Math.min(w, h - lblH) / 2f - 1.5f * dp;
            float cx = w / 2f, cy = (h - lblH) / 2f + 1 * dp;
            r.set(cx - rad, cy - rad, cx + rad, cy + rad);
            cv.drawArc(r, 135, 270, false, ring);
            arc.setColor(color);
            float a0 = bipolar ? 270 : 135, sweep = bipolar ? (value - 0.5f) * 270 : value * 270;
            if (value <= 0.001f && !bipolar) { arc.setColor(Views.CORAL); }
            cv.drawArc(r, a0, sweep, false, arc);
            cap.setShader(new RadialGradient(cx, cy - rad * 0.3f, rad, 0xFF3D3229, 0xFF1C1612, Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, rad * 0.72f, cap);
            double ang = Math.toRadians(135 + value * 270);
            cv.drawLine(cx + (float) Math.cos(ang) * rad * 0.25f, cy + (float) Math.sin(ang) * rad * 0.25f,
                    cx + (float) Math.cos(ang) * rad * 0.62f, cy + (float) Math.sin(ang) * rad * 0.62f, tick);
            lbl.setColor(value <= 0.001f && !bipolar && def > 0 ? Views.CORAL : Views.MUTED);
            cv.drawText(name, cx, h - 2 * dp, lbl);
        }
    }

    // ───────────────────────── Fader ─────────────────────────

    /** Fader vertical (canal/pitch) ou horizontal (crossfader). center = ponto de "trava" (pitch 0, xfader meio). */
    static final class Fader extends View {
        float value;
        final boolean vertical;
        float center = -1;      // valor com trava (−1 = nenhuma)
        float vuL, vuR;         // 0..1 (só desenha se vertical)
        boolean showVu;
        String top = "", bottom = "";
        OnValue listener;
        private final float dp;
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG), thumb = new Paint(Paint.ANTI_ALIAS_FLAG),
                line = new Paint(Paint.ANTI_ALIAS_FLAG), vu = new Paint(), lbl;
        private long lastTap;
        private float grabOffset;

        Fader(Context c, boolean vertical, float value) {
            super(c);
            this.vertical = vertical;
            this.value = value;
            dp = c.getResources().getDisplayMetrics().density;
            track.setColor(0xFF0E0B09);
            line.setColor(Views.TEXT);
            line.setStrokeWidth(2 * dp);
            lbl = label(dp);
        }

        void set(float v, boolean notify) {
            value = Math.max(0, Math.min(1, v));
            if (notify && listener != null) listener.value(value);
            invalidate();
        }

        private float span() {
            return (vertical ? getHeight() : getWidth()) - 2 * pad();
        }

        private float pad() {
            return (vertical ? 14 : 18) * dp;
        }

        private float posOf(float v) {
            return vertical ? pad() + (1 - v) * span() : pad() + v * span();
        }

        private float valueAt(float p) {
            float t = (p - pad()) / span();
            return vertical ? 1 - t : t;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float p = vertical ? e.getY() : e.getX();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    getParent().requestDisallowInterceptTouchEvent(true);
                    long now = SystemClock.uptimeMillis();
                    if (center >= 0 && now - lastTap < 300) {
                        set(center, true);
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        lastTap = 0;
                        return true;
                    }
                    lastTap = now;
                    // pegou no botão: arrasta relativo; fora dele: pula para onde tocou
                    float tp = posOf(value);
                    grabOffset = Math.abs(p - tp) < 16 * dp ? p - tp : 0;
                    if (grabOffset == 0) set(valueAt(p), true);
                    return true;
                }
                case MotionEvent.ACTION_MOVE: {
                    float nv = valueAt(p - grabOffset);
                    if (center >= 0 && Math.abs(nv - center) < 0.012f) nv = center; // trava
                    set(nv, true);
                    return true;
                }
            }
            return true;
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight();
            float tw = 5 * dp;
            if (vertical) {
                float cx = w / 2f;
                if (showVu) cx = w * 0.42f;
                cv.drawRoundRect(cx - tw / 2, pad(), cx + tw / 2, h - pad(), tw, tw, track);
                // marcas
                line.setColor(0x44E9DCC4);
                line.setStrokeWidth(1);
                for (int i = 0; i <= 10; i++) {
                    float y = pad() + i * span() / 10f;
                    cv.drawLine(cx + tw, y, cx + tw + (i % 5 == 0 ? 7 : 4) * dp, y, line);
                }
                if (center >= 0) {
                    line.setColor(Views.ACCENT);
                    line.setStrokeWidth(1.5f * dp);
                    float yc = posOf(center);
                    cv.drawLine(cx - tw - 5 * dp, yc, cx - tw, yc, line);
                }
                if (showVu) drawVu(cv, w * 0.78f, pad(), h - pad());
                float y = posOf(value);
                thumb.setShader(new LinearGradient(0, y - 11 * dp, 0, y + 11 * dp, 0xFF4A3E33, 0xFF231C17, Shader.TileMode.CLAMP));
                cv.drawRoundRect(cx - 13 * dp, y - 9 * dp, cx + 13 * dp, y + 9 * dp, 4 * dp, 4 * dp, thumb);
                line.setColor(Views.TEXT);
                line.setStrokeWidth(2 * dp);
                cv.drawLine(cx - 10 * dp, y, cx + 10 * dp, y, line);
                if (!top.isEmpty()) cv.drawText(top, cx, 10 * dp, lbl);
                if (!bottom.isEmpty()) cv.drawText(bottom, cx, h - 2 * dp, lbl);
            } else {
                float cy = h / 2f;
                cv.drawRoundRect(pad(), cy - tw / 2, w - pad(), cy + tw / 2, tw, tw, track);
                line.setColor(0x44E9DCC4);
                line.setStrokeWidth(1);
                for (int i = 0; i <= 10; i++) {
                    float x = pad() + i * span() / 10f;
                    cv.drawLine(x, cy + tw, x, cy + tw + (i % 5 == 0 ? 7 : 4) * dp, line);
                }
                float x = posOf(value);
                thumb.setShader(new LinearGradient(x - 12 * dp, 0, x + 12 * dp, 0, 0xFF4A3E33, 0xFF231C17, Shader.TileMode.CLAMP));
                cv.drawRoundRect(x - 10 * dp, cy - 13 * dp, x + 10 * dp, cy + 13 * dp, 4 * dp, 4 * dp, thumb);
                line.setColor(Views.TEXT);
                line.setStrokeWidth(2 * dp);
                cv.drawLine(x, cy - 10 * dp, x, cy + 10 * dp, line);
                lbl.setTextAlign(Paint.Align.LEFT);
                if (!top.isEmpty()) cv.drawText(top, 2 * dp, cy - 12 * dp, lbl);
                lbl.setTextAlign(Paint.Align.RIGHT);
                if (!bottom.isEmpty()) cv.drawText(bottom, w - 2 * dp, cy - 12 * dp, lbl);
                lbl.setTextAlign(Paint.Align.CENTER);
            }
        }

        private void drawVu(Canvas cv, float x, float top, float bot) {
            float segH = 3 * dp, gap = 1.5f * dp;
            int n = (int) ((bot - top) / (segH + gap));
            float[] lv = {vuL, vuR};
            for (int ch = 0; ch < 2; ch++) {
                float level = (float) Math.max(0, 1 + Math.log10(Math.max(1e-4, lv[ch])) / 2.4); // ~ -48 dB a 0
                for (int i = 0; i < n; i++) {
                    float t = i / (float) n;
                    boolean on = t < level;
                    int col = t > 0.9f ? Views.CORAL : (t > 0.72f ? 0xFFE8D06F : 0xFF6FC2A4);
                    vu.setColor(on ? col : 0xFF241D17);
                    float yb = bot - i * (segH + gap);
                    float xx = x + ch * 5 * dp;
                    cv.drawRect(xx, yb - segH, xx + 3.5f * dp, yb, vu);
                }
            }
        }
    }

    // ───────────────────────── Jog (prato) ─────────────────────────

    /**
     * Prato: miolo = vinil (encostar segura, girar faz scratch); anel de fora = empurra o pitch (nudge).
     * O marcador gira com a música (33⅓ rpm).
     */
    static final class Jog extends View {
        interface Listener {
            void scratch(boolean touching, float rate);
            void nudge(float amount);
        }

        Listener listener;
        double angle;          // posição do marcador (radianos)
        boolean vinyl = true, playing, loopOn, scratching;
        int color = Views.ACCENT;
        String centerText = "";
        private final float dp;
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG), groove = new Paint(Paint.ANTI_ALIAS_FLAG), txt;
        private int mode; // 0 nada, 1 vinil, 2 anel
        private double lastAng;
        private long lastT;
        private float rate;
        private final Runnable still = new Runnable() { // dedo parado no vinil = prato parado
            @Override public void run() {
                if (mode == 1) {
                    rate *= 0.5f;
                    if (Math.abs(rate) < 0.02f) rate = 0;
                    listener.scratch(true, rate);
                    postDelayed(this, 25);
                }
            }
        };

        Jog(Context c) {
            super(c);
            dp = c.getResources().getDisplayMetrics().density;
            groove.setStyle(Paint.Style.STROKE);
            groove.setStrokeWidth(1);
            txt = label(dp);
            txt.setTextSize(11 * dp);
        }

        private double angAt(float x, float y) {
            return Math.atan2(y - getHeight() / 2f, x - getWidth() / 2f);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            float cx = getWidth() / 2f, cy = getHeight() / 2f, R = Math.min(cx, cy);
            float d = (float) Math.hypot(e.getX() - cx, e.getY() - cy);
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    lastAng = angAt(e.getX(), e.getY());
                    lastT = e.getEventTime();
                    rate = 0;
                    if (d < R * 0.72f && vinyl) {
                        mode = 1;
                        scratching = true;
                        listener.scratch(true, 0);
                        postDelayed(still, 25);
                    } else mode = 2;
                    invalidate();
                    return true;
                case MotionEvent.ACTION_MOVE: {
                    double a = angAt(e.getX(), e.getY());
                    double da = a - lastAng;
                    if (da > Math.PI) da -= 2 * Math.PI;
                    if (da < -Math.PI) da += 2 * Math.PI;
                    long t = e.getEventTime();
                    float dt = Math.max(1, t - lastT) / 1000f;
                    lastAng = a;
                    lastT = t;
                    float rotPerSec = (float) (da / (2 * Math.PI) / dt);
                    if (mode == 1) {
                        // 33⅓ rpm = 0,555 voltas/s = velocidade normal
                        float target = rotPerSec / 0.5556f;
                        rate = rate * 0.4f + target * 0.6f;
                        listener.scratch(true, rate);
                        removeCallbacks(still);
                        postDelayed(still, 40);
                        angle += da;
                    } else if (mode == 2) {
                        listener.nudge(Math.max(-0.12f, Math.min(0.12f, rotPerSec * 0.08f)));
                    }
                    invalidate();
                    return true;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    removeCallbacks(still);
                    if (mode == 1) listener.scratch(false, 0);
                    else if (mode == 2) listener.nudge(0);
                    mode = 0;
                    scratching = false;
                    invalidate();
                    return true;
            }
            return true;
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f, R = Math.min(cx, cy) - 2 * dp;
            // anel externo (nudge)
            p.setShader(null);
            p.setColor(mode == 2 ? 0xFF3A2F26 : 0xFF241D17);
            cv.drawCircle(cx, cy, R, p);
            // vinil
            float vr = R * 0.84f;
            p.setShader(new RadialGradient(cx, cy, vr, 0xFF2A2420, 0xFF0D0B0A, Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, vr, p);
            p.setShader(null);
            groove.setColor(0x18FFFFFF);
            for (float k = 0.42f; k < 0.98f; k += 0.07f) cv.drawCircle(cx, cy, vr * k, groove);
            // selo central
            p.setColor(scratching ? Views.CORAL : color);
            cv.drawCircle(cx, cy, vr * 0.36f, p);
            p.setColor(0xFF15110E);
            cv.drawCircle(cx, cy, 2.5f * dp, p);
            // marcador girando
            float mx = cx + (float) Math.cos(angle - Math.PI / 2) * vr * 0.9f;
            float my = cy + (float) Math.sin(angle - Math.PI / 2) * vr * 0.9f;
            p.setColor(0xFFF6ECDD);
            cv.drawCircle(mx, my, 3.5f * dp, p);
            // anel de loop
            if (loopOn) {
                groove.setColor(0xFF6FC2A4);
                groove.setStrokeWidth(3 * dp);
                cv.drawCircle(cx, cy, R - 1.5f * dp, groove);
                groove.setStrokeWidth(1);
            }
            if (!centerText.isEmpty()) {
                txt.setColor(Views.ON_ACCENT);
                cv.drawText(centerText, cx, cy + 4 * dp, txt);
            }
        }
    }

    // ───────────────────────── Grade de pads ─────────────────────────

    /** 8 pads (4×2) com nome, legenda e cor; segurar/soltar e toque longo. */
    static final class Pads extends View {
        interface Listener {
            void down(int i);
            void up(int i);
            void longPress(int i);
        }

        final String[] title = new String[8], sub = new String[8];
        final int[] color = new int[8];
        final boolean[] lit = new boolean[8], dim = new boolean[8];
        Listener listener;
        private final float dp;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), t1, t2;
        private final int[] held = new int[16];
        private final RectF r = new RectF();
        private final Runnable[] longs = new Runnable[8];
        private final boolean[] longDone = new boolean[8];

        Pads(Context c) {
            super(c);
            dp = c.getResources().getDisplayMetrics().density;
            t1 = label(dp);
            t1.setTextSize(12.5f * dp);
            t2 = label(dp);
            t2.setTextSize(9 * dp);
            java.util.Arrays.fill(held, -1);
            for (int i = 0; i < 8; i++) {
                int k = i;
                longs[i] = () -> {
                    longDone[k] = true;
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    if (listener != null) listener.longPress(k);
                };
            }
        }

        private int padAt(float x, float y) {
            int col = (int) (x / (getWidth() / 4f)), row = (int) (y / (getHeight() / 2f));
            if (col < 0 || col > 3 || row < 0 || row > 1) return -1;
            return row * 4 + col;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_POINTER_DOWN) {
                getParent().requestDisallowInterceptTouchEvent(true);
                int i = e.getActionIndex(), id = e.getPointerId(i);
                int pad = padAt(e.getX(i), e.getY(i));
                if (pad >= 0 && id < 16) {
                    held[id] = pad;
                    longDone[pad] = false;
                    postDelayed(longs[pad], 550);
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    if (listener != null) listener.down(pad);
                }
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_POINTER_UP || a == MotionEvent.ACTION_CANCEL) {
                int i = e.getActionIndex(), id = e.getPointerId(i);
                if (a == MotionEvent.ACTION_CANCEL) {
                    for (int k = 0; k < 16; k++) release(k);
                } else if (id < 16) release(id);
            }
            invalidate();
            return true;
        }

        private void release(int id) {
            int pad = held[id];
            if (pad < 0) return;
            held[id] = -1;
            removeCallbacks(longs[pad]);
            if (listener != null && !longDone[pad]) listener.up(pad);
        }

        boolean pressed(int pad) {
            for (int h : held) if (h == pad) return true;
            return false;
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth() / 4f, h = getHeight() / 2f, g = 3 * dp, rad = 8 * dp;
            for (int i = 0; i < 8; i++) {
                int col = i % 4, row = i / 4;
                r.set(col * w + g, row * h + g, (col + 1) * w - g, (row + 1) * h - g);
                boolean on = lit[i] || pressed(i);
                int base = color[i] == 0 ? 0xFF3A2F26 : color[i];
                if (dim[i]) {
                    fill.setColor(0xFF221B16);
                    cv.drawRoundRect(r, rad, rad, fill);
                    fill.setStyle(Paint.Style.STROKE);
                    fill.setStrokeWidth(1.5f * dp);
                    fill.setColor((base & 0x00FFFFFF) | 0x66000000);
                    cv.drawRoundRect(r, rad, rad, fill);
                    fill.setStyle(Paint.Style.FILL);
                } else {
                    fill.setAlpha(255); // a borda do pad apagado deixa alpha baixo no pincel
                    fill.setShader(new LinearGradient(0, r.top, 0, r.bottom, on ? lighten(base) : darken(base, 0.55f),
                            on ? base : darken(base, 0.35f), Shader.TileMode.CLAMP));
                    cv.drawRoundRect(r, rad, rad, fill);
                    fill.setShader(null);
                    if (on) { // brilho
                        fill.setColor(0x33FFFFFF);
                        cv.drawRoundRect(r.left, r.top, r.right, r.top + 4 * dp, rad, rad, fill);
                    }
                }
                int tc = dim[i] ? Views.MUTED : (on ? Views.ON_ACCENT : Views.TEXT);
                t1.setColor(tc);
                t2.setColor(dim[i] ? 0xFF6B5D50 : (on ? 0xCC2A1A08 : 0xBBE9DCC4));
                boolean two = sub[i] != null && !sub[i].isEmpty() && r.height() > 34 * dp;
                if (title[i] != null) cv.drawText(fit(title[i], t1, r.width() - 6 * dp), r.centerX(),
                        r.centerY() + (two ? -1 * dp : 4.5f * dp), t1);
                if (two) cv.drawText(fit(sub[i], t2, r.width() - 6 * dp), r.centerX(), r.centerY() + 12 * dp, t2);
            }
        }

        private static String fit(String s, Paint p, float w) {
            if (p.measureText(s) <= w) return s;
            int n = p.breakText(s, true, w - p.measureText("…"), null);
            return s.substring(0, Math.max(0, n)) + "…";
        }

        static int darken(int c, float f) {
            int r = (int) (((c >> 16) & 0xFF) * f), g = (int) (((c >> 8) & 0xFF) * f), b = (int) ((c & 0xFF) * f);
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }

        static int lighten(int c) {
            int r = Math.min(255, ((c >> 16) & 0xFF) + 50), g = Math.min(255, ((c >> 8) & 0xFF) + 50), b = Math.min(255, (c & 0xFF) + 50);
            return 0xFF000000 | (r << 16) | (g << 8) | b;
        }
    }

    // ───────────────────────── Pad XY ─────────────────────────

    /** Superfície XY: encostar liga o efeito, X e Y mexem nos dois parâmetros; soltar desliga (ou trava). */
    static final class XyPad extends View {
        interface Listener {
            void xy(boolean on, float x, float y);
        }

        Listener listener;
        String xLabel = "", yLabel = "", name = "";
        String[] xMarks;       // divisões rotuladas (ex.: 1/8 1/4 1/2 1 2)
        int color = 0xFFC98BE0;
        boolean latched;
        float x = 0.5f, y = 0.5f;
        boolean touching;
        private final float dp;
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG), grid = new Paint(), txt, big;

        XyPad(Context c) {
            super(c);
            dp = c.getResources().getDisplayMetrics().density;
            grid.setColor(0x22E9DCC4);
            txt = label(dp);
            big = label(dp);
            big.setTextSize(15 * dp);
            big.setColor(0x55E9DCC4);
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            int a = e.getActionMasked();
            float nx = Math.max(0, Math.min(1, e.getX() / getWidth())), ny = Math.max(0, Math.min(1, 1 - e.getY() / getHeight()));
            if (a == MotionEvent.ACTION_DOWN) getParent().requestDisallowInterceptTouchEvent(true);
            if (a == MotionEvent.ACTION_DOWN || a == MotionEvent.ACTION_MOVE) {
                touching = true;
                x = nx;
                y = ny;
                if (listener != null) listener.xy(true, x, y);
            } else if (a == MotionEvent.ACTION_UP || a == MotionEvent.ACTION_CANCEL) {
                touching = false;
                if (listener != null && !latched) listener.xy(false, x, y);
            }
            invalidate();
            return true;
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight(), rad = 12 * dp;
            fill.setShader(new LinearGradient(0, 0, w, h, 0xFF241C2A, 0xFF15110E, Shader.TileMode.CLAMP));
            cv.drawRoundRect(0, 0, w, h, rad, rad, fill);
            fill.setShader(null);
            if (xMarks != null) {
                int n = xMarks.length;
                for (int i = 0; i < n; i++) {
                    float gx = n == 1 ? w / 2 : w * i / (n - 1f);
                    float px = Math.max(10 * dp, Math.min(w - 10 * dp, gx));
                    cv.drawLine(px, 0, px, h, grid);
                    txt.setColor(0x88E9DCC4);
                    cv.drawText(xMarks[i], px, h - 5 * dp, txt);
                }
            }
            for (int i = 1; i < 4; i++) cv.drawLine(0, h * i / 4, w, h * i / 4, grid);
            cv.drawText(name, w / 2, h / 2 + 5 * dp, big);
            txt.setColor(Views.MUTED);
            txt.setTextAlign(Paint.Align.LEFT);
            cv.drawText("↑ " + yLabel, 6 * dp, 14 * dp, txt);
            txt.setTextAlign(Paint.Align.RIGHT);
            cv.drawText(xLabel + " →", w - 6 * dp, h - 18 * dp, txt);
            txt.setTextAlign(Paint.Align.CENTER);
            if (touching || latched) {
                float px = x * w, py = (1 - y) * h;
                fill.setShader(new RadialGradient(px, py, 60 * dp, (color & 0x00FFFFFF) | 0x99000000, color & 0x00FFFFFF, Shader.TileMode.CLAMP));
                cv.drawCircle(px, py, 60 * dp, fill);
                fill.setShader(null);
                fill.setColor(color);
                cv.drawCircle(px, py, 9 * dp, fill);
                grid.setColor((color & 0x00FFFFFF) | 0x66000000);
                cv.drawLine(px, 0, px, h, grid);
                cv.drawLine(0, py, w, py, grid);
                grid.setColor(0x22E9DCC4);
            }
        }
    }

    private DjViews() {}
}
