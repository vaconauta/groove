package com.bruno.groove;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

/**
 * Superfície multitoque. Cada dedo é uma nota com expressão própria.
 *
 * PIANO: 2 fileiras de 2 oitavas. Velocidade = altura do toque na tecla (mais embaixo = mais forte).
 *        Deslizar na horizontal: com Glide, bend contínuo; sem Glide, glissando tecla a tecla.
 *        Mover na vertical: vibrato.
 * BRAÇO: grade afinada como violão (E A D G B E), casa 0 a 12; mesmos desenhos de acorde do violão.
 *        Empurrar a corda (vertical) = bend até 1 tom. Deslizar na horizontal = slide
 *        (com Glide é contínuo, "fretless"; sem Glide trava nas casas).
 */
final class KeyboardView extends View {
    static final int PIANO = 0, BRACO = 1;
    private static final int[] WHITE = {0, 2, 4, 5, 7, 9, 11};
    private static final int[] TUNING = {40, 45, 50, 55, 59, 64}; // E2 A2 D3 G3 B3 E4
    private static final int FRETS = 13;
    private static final int WHITES_PER_ROW = 15;
    private static final float BLACK_H = 0.62f;

    int mode = PIANO;
    int pianoBase = 36;  // C2: fileira de baixo C2–C4, de cima C4–C6
    int capo = 0;        // deslocamento do braço em semitons
    boolean glide;

    private final float dp;
    private final float[] light = new float[128];
    private final int[] held = new int[128];
    private final SparseArray<Touch> touches = new SparseArray<>();

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chordName = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint chordNotes = new Paint(Paint.ANTI_ALIAS_FLAG);
    private Shader ivory, ivoryLit, ebony, wood, glowShader;
    private float glowRad;
    private final int[] activeBuf = new int[128];
    private final RectF r = new RectF();

    private static final class Touch {
        int note, shown;
        float x0, y0, vel, sentBend = Float.NaN, sentVib = Float.NaN;
        float x, y;
    }

    KeyboardView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        stroke.setStyle(Paint.Style.STROKE);
        label.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        label.setTextAlign(Paint.Align.CENTER);
        chordName.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        chordName.setTextAlign(Paint.Align.CENTER);
        chordNotes.setTextAlign(Paint.Align.CENTER);
        glowRad = 70 * dp;
        glowShader = new RadialGradient(0, 0, glowRad, 0x66F0A23B, 0x00F0A23B, Shader.TileMode.CLAMP);
        glow.setShader(glowShader);
    }

    // ───────────────────────── geometria ─────────────────────────

    private float rowGap() {
        return 10 * dp;
    }

    private float pianoRowH() {
        return (getHeight() - rowGap()) / 2f;
    }

    /** Fileira 0 = de cima (agudo), 1 = de baixo. */
    private float pianoRowTop(int row) {
        return row == 0 ? 0 : pianoRowH() + rowGap();
    }

    private int rowBase(int row) {
        return row == 0 ? pianoBase + 24 : pianoBase;
    }

    private float whiteW() {
        return getWidth() / (float) WHITES_PER_ROW;
    }

    private static int whiteNote(int base, int wi) {
        return base + 12 * (wi / 7) + WHITE[wi % 7];
    }

    private static boolean hasBlackAfter(int wi) {
        int pc = WHITE[wi % 7];
        return pc == 0 || pc == 2 || pc == 5 || pc == 7 || pc == 9;
    }

    /** {nota, posição vertical relativa 0..1 na tecla}; nota -1 se fora. */
    private float[] hitPiano(float x, float y) {
        float rowH = pianoRowH();
        int row = y < rowH + rowGap() / 2 ? 0 : 1;
        float top = pianoRowTop(row);
        float rel = Math.max(0, Math.min(1, (y - top) / rowH));
        int base = rowBase(row);
        float ww = whiteW();
        int wi = Math.max(0, Math.min(WHITES_PER_ROW - 1, (int) (x / ww)));
        if (rel < BLACK_H) {
            float half = ww * 0.3f;
            if (wi > 0 && hasBlackAfter(wi - 1) && x < wi * ww + half)
                return new float[]{whiteNote(base, wi - 1) + 1, rel / BLACK_H};
            if (wi < WHITES_PER_ROW - 1 && hasBlackAfter(wi) && x > (wi + 1) * ww - half)
                return new float[]{whiteNote(base, wi) + 1, rel / BLACK_H};
        }
        return new float[]{whiteNote(base, wi), rel};
    }

    private float stringH() {
        return getHeight() / 6f;
    }

    private float fretW() {
        return getWidth() / (float) FRETS;
    }

    /** Fileira 0 (em cima) = mi agudo, como na tablatura. */
    private int stringOfRow(int row) {
        return 5 - row;
    }

    private int bracoNote(float x, float y) {
        int row = Math.max(0, Math.min(5, (int) (y / stringH())));
        int col = Math.max(0, Math.min(FRETS - 1, (int) (x / fretW())));
        return TUNING[stringOfRow(row)] + capo + col;
    }

    // ───────────────────────── toque ─────────────────────────

    @Override public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                requestUnbufferedDispatch(e); // entrega o toque sem esperar o vsync: menos latência
                // segue
            case MotionEvent.ACTION_POINTER_DOWN: {
                int i = e.getActionIndex();
                down(e.getPointerId(i), e.getX(i), e.getY(i), e.getTouchMajor(i));
                break;
            }
            case MotionEvent.ACTION_MOVE:
                for (int i = 0; i < e.getPointerCount(); i++) move(e.getPointerId(i), e.getX(i), e.getY(i));
                break;
            case MotionEvent.ACTION_POINTER_UP:
                up(e.getPointerId(e.getActionIndex()));
                break;
            case MotionEvent.ACTION_UP:
                up(e.getPointerId(e.getActionIndex()));
                performClick();
                break;
            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                break;
        }
        postInvalidateOnAnimation();
        return true;
    }

    private static void on(int id, int key, float vel) {
        Native.noteOn(id, key, vel);
        RecordSession r = RecordSession.active;
        if (r != null) r.noteOn(id, key, vel);
    }

    private static void off(int id) {
        Native.noteOff(id);
        RecordSession r = RecordSession.active;
        if (r != null) r.noteOff(id);
    }

    private void press(Touch t, int note) {
        t.note = note;
        t.shown = note;
        held[note]++;
        light[note] = 1f;
    }

    private void unpress(Touch t) {
        if (held[t.shown] > 0) held[t.shown]--;
    }

    private void down(int id, float x, float y, float major) {
        Touch t = new Touch();
        t.x0 = t.x = x;
        t.y0 = t.y = y;
        int note;
        if (mode == PIANO) {
            float[] h = hitPiano(x, y);
            note = (int) h[0];
            t.vel = 0.28f + 0.72f * (float) Math.pow(h[1], 0.8);
        } else {
            note = bracoNote(x, y);
            float size = major / dp; // dedo encostado de leve ≈ 6dp, apertado ≈ 14dp+
            t.vel = Math.max(0.5f, Math.min(1f, 0.55f + (size - 6f) * 0.045f));
        }
        if (note < 0 || note > 127) return;
        press(t, note);
        touches.put(id, t);
        on(id, note, t.vel);
    }

    private void move(int id, float x, float y) {
        Touch t = touches.get(id);
        if (t == null) return;
        t.x = x;
        t.y = y;
        float bend = 0, vib = 0;
        if (mode == PIANO) {
            float dy = Math.abs(y - t.y0);
            vib = Math.min(1f, dy / (pianoRowH() * 0.45f)) * 0.6f;
            if (glide) {
                bend = (x - t.x0) / (whiteW() * 7f / 12f);
                showNote(t, t.note + Math.round(bend));
            } else {
                int n = (int) hitPiano(x, t.y0)[0]; // hit na altura original: subir/descer não troca de tecla
                if (n != t.shown && n >= 0 && n <= 127) {
                    unpress(t);
                    press(t, n);
                    t.sentBend = t.sentVib = Float.NaN;
                    on(id, n, t.vel); // glissando
                }
            }
        } else {
            float slide = (x - t.x0) / fretW();
            if (!glide) slide = Math.round(slide);
            float push = Math.min(1f, Math.abs(y - t.y0) / (stringH() * 1.1f)) * 2f; // até 1 tom
            bend = slide + push;
            showNote(t, t.note + Math.round(bend));
        }
        if (Float.isNaN(t.sentBend) || Math.abs(bend - t.sentBend) > 0.004f) {
            Native.bend(id, bend);
            t.sentBend = bend;
        }
        if (Float.isNaN(t.sentVib) || Math.abs(vib - t.sentVib) > 0.01f) {
            Native.vibrato(id, vib);
            t.sentVib = vib;
        }
    }

    private void showNote(Touch t, int n) {
        if (n == t.shown || n < 0 || n > 127) return;
        if (held[t.shown] > 0) held[t.shown]--;
        t.shown = n;
        held[n]++;
        light[n] = 1f;
    }

    private void up(int id) {
        Touch t = touches.get(id);
        if (t == null) return;
        unpress(t);
        touches.remove(id);
        off(id);
    }

    void releaseAll() {
        for (int i = 0; i < touches.size(); i++) {
            unpress(touches.valueAt(i));
            off(touches.keyAt(i));
        }
        touches.clear();
        invalidate();
    }

    // ───────────────────────── desenho ─────────────────────────

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        float rh = pianoRowH();
        ivory = new LinearGradient(0, 0, 0, rh, 0xFFF7EFE2, 0xFFDCCDB6, Shader.TileMode.CLAMP);
        ivoryLit = new LinearGradient(0, 0, 0, rh, 0xFFFFC266, 0xFFE8892A, Shader.TileMode.CLAMP);
        ebony = new LinearGradient(0, 0, 0, rh * BLACK_H, 0xFF3A2F27, 0xFF110D0A, Shader.TileMode.CLAMP);
        wood = new LinearGradient(0, 0, 0, h, 0xFF3D2718, 0xFF24160D, Shader.TileMode.CLAMP);
    }

    @Override protected void onDraw(Canvas cv) {
        cv.drawColor(Views.BG);
        if (mode == PIANO) drawPiano(cv);
        else drawBraco(cv);
        drawTouchLabels(cv);
        drawGlows(cv);
        drawChord(cv);

        boolean animating = touches.size() > 0;
        for (int n = 0; n < 128; n++) {
            if (held[n] == 0 && light[n] > 0.01f) {
                light[n] *= 0.86f;
                animating = true;
            } else if (held[n] == 0) light[n] = 0;
        }
        if (animating) postInvalidateOnAnimation();
    }

    private float lit(int note) {
        return note < 0 || note > 127 ? 0 : (held[note] > 0 ? 1f : light[note]);
    }

    private void drawPiano(Canvas cv) {
        float ww = whiteW(), rh = pianoRowH(), gap = Math.max(1.5f, dp * 1.2f), rad = 7 * dp;
        label.setTextSize(11 * dp);
        for (int row = 0; row < 2; row++) {
            float top = pianoRowTop(row);
            int base = rowBase(row);
            cv.save();
            cv.translate(0, top);
            for (int wi = 0; wi < WHITES_PER_ROW; wi++) {
                int n = whiteNote(base, wi);
                r.set(wi * ww + gap, 0, (wi + 1) * ww - gap, rh);
                fill.setShader(ivory);
                fill.setAlpha(255);
                cv.drawRoundRect(r, rad, rad, fill);
                float l = lit(n);
                if (l > 0) {
                    fill.setShader(ivoryLit);
                    fill.setAlpha((int) (255 * l));
                    cv.drawRoundRect(r, rad, rad, fill);
                }
                if (n % 12 == 0) {
                    label.setColor(l > 0.5f ? Views.ON_ACCENT : 0xFF8A7864);
                    cv.drawText(Chords.NAMES[0] + (n / 12 - 1), r.centerX(), rh - 12 * dp, label);
                }
            }
            fill.setAlpha(255);
            for (int wi = 0; wi < WHITES_PER_ROW - 1; wi++) {
                if (!hasBlackAfter(wi)) continue;
                int n = whiteNote(base, wi) + 1;
                float cx = (wi + 1) * ww, bw = ww * 0.3f;
                r.set(cx - bw, 0, cx + bw, rh * BLACK_H);
                fill.setShader(ebony);
                fill.setAlpha(255);
                cv.drawRoundRect(r, rad * 0.6f, rad * 0.6f, fill);
                float l = lit(n);
                if (l > 0) {
                    fill.setShader(null);
                    fill.setColor(Views.ACCENT);
                    fill.setAlpha((int) (235 * l));
                    cv.drawRoundRect(r, rad * 0.6f, rad * 0.6f, fill);
                }
                // reflexo na borda de baixo da tecla preta
                fill.setShader(null);
                fill.setColor(0x22FFFFFF);
                cv.drawRect(r.left + bw * 0.25f, r.bottom - 6 * dp, r.right - bw * 0.25f, r.bottom - 4 * dp, fill);
            }
            cv.restore();
        }
        fill.setShader(null);
        fill.setAlpha(255);
    }

    private void drawBraco(Canvas cv) {
        int w = getWidth(), h = getHeight();
        float fw = fretW(), sh = stringH();
        fill.setShader(wood);
        cv.drawRect(0, 0, w, h, fill);
        fill.setShader(null);

        // casa 0 (cordas soltas): faixa mais escura + pestana
        fill.setColor(0xFF1B120B);
        cv.drawRect(0, 0, fw, h, fill);
        fill.setColor(0xFFEDE3CC);
        cv.drawRect(fw - 5 * dp, 0, fw, h, fill);

        // marcações (bolinhas) por casa: o braço é desenhado em relação ao capo (coluna 0 = pestana)
        fill.setColor(0x55E9DCC4);
        for (int c = 1; c < FRETS; c++) {
            int fret = c % 12 == 0 ? 12 : c % 12;
            float cx = c * fw + fw / 2;
            if (fret == 3 || fret == 5 || fret == 7 || fret == 9) cv.drawCircle(cx, h / 2f, 7 * dp, fill);
            if (fret == 12) {
                cv.drawCircle(cx, sh * 1.5f + sh * 0.5f, 7 * dp, fill);
                cv.drawCircle(cx, sh * 3.5f + sh * 0.5f, 7 * dp, fill);
            }
        }

        // trastes
        for (int c = 2; c < FRETS + 1; c++) {
            float x = c * fw;
            fill.setColor(0xFF8F887E);
            cv.drawRect(x - 2.2f * dp, 0, x + 1.2f * dp, h, fill);
            fill.setColor(0xFFD8D3CA);
            cv.drawRect(x - 1.2f * dp, 0, x, h, fill);
        }

        // número da casa
        label.setTextSize(10 * dp);
        label.setColor(0x88E9DCC4);
        for (int c = 0; c < FRETS; c++) {
            String s = c == 0 && capo == 0 ? "solta" : String.valueOf(c);
            cv.drawText(s, c * fw + fw / 2, h - 4 * dp, label);
        }

        // cordas: graves enroladas (bronze), agudas lisas (aço)
        for (int row = 0; row < 6; row++) {
            int s = stringOfRow(row);
            float y = row * sh + sh / 2;
            float thick = (1.2f + (5 - s) * 0.55f) * dp;
            boolean active = false;
            for (int i = 0; i < touches.size(); i++) {
                if ((int) (touches.valueAt(i).y0 / sh) == row) active = true;
            }
            stroke.setStrokeWidth(thick + (active ? 2 * dp : 0));
            stroke.setColor(active ? Views.ACCENT : (s <= 2 ? 0xFFC9A876 : 0xFFDAD6CE));
            float wob = 0;
            if (active) {
                // corda vibrando: desenha a corda "tremida" de leve
                wob = (float) Math.sin(System.nanoTime() / 9_000_000.0) * 1.6f * dp;
            }
            cv.drawLine(fw, y + wob, w, y - wob, stroke);
            stroke.setColor(active ? Views.ACCENT : (s <= 2 ? 0xFF9C8058 : 0xFFAFAAA2));
            cv.drawLine(0, y, fw, y, stroke);
        }

        // notas sob os dedos
        label.setTextSize(15 * dp);
        for (int i = 0; i < touches.size(); i++) {
            Touch t = touches.valueAt(i);
            int row = Math.max(0, Math.min(5, (int) (t.y0 / sh)));
            float cy = row * sh + sh / 2 + (t.y - t.y0);
            float cx = t.x;
            fill.setColor(Views.ACCENT);
            cv.drawCircle(cx, cy, 22 * dp, fill);
            label.setColor(Views.ON_ACCENT);
            cv.drawText(Chords.NAMES[t.shown % 12], cx, cy + 5 * dp, label);
        }
    }

    /** Nota (com oitava) sob cada dedo no piano; no braço o próprio desenho já mostra. */
    private void drawTouchLabels(Canvas cv) {
        if (mode != PIANO) return;
        label.setTextSize(13 * dp);
        fill.setShader(null);
        for (int i = 0; i < touches.size(); i++) {
            Touch t = touches.valueAt(i);
            String s = Chords.NAMES[t.shown % 12] + (t.shown / 12 - 1);
            float tw = label.measureText(s) + 16 * dp;
            float cx = Math.max(tw / 2, Math.min(getWidth() - tw / 2, t.x));
            float cy = t.y - 38 * dp;
            if (cy < 18 * dp) cy = t.y + 38 * dp;
            r.set(cx - tw / 2, cy - 12 * dp, cx + tw / 2, cy + 12 * dp);
            fill.setColor(Views.ACCENT);
            fill.setAlpha(235);
            cv.drawRoundRect(r, 12 * dp, 12 * dp, fill);
            label.setColor(Views.ON_ACCENT);
            cv.drawText(s, cx, cy + 5 * dp, label);
        }
        fill.setAlpha(255);
    }

    private int activeCount() {
        int n = 0;
        for (int i = 0; i < 128; i++) if (held[i] > 0) activeBuf[n++] = i;
        return n;
    }

    /** Acorde em formação no topo: nome em cifra + notas com oitava (para estudo). */
    private void drawChord(Canvas cv) {
        int n = activeCount();
        String name = Chords.detect(activeBuf, n);
        if (name == null) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(Chords.NAMES[activeBuf[i] % 12]).append(activeBuf[i] / 12 - 1);
        }

        chordName.setTextSize(17 * dp);
        chordNotes.setTextSize(11 * dp);
        float w = Math.max(chordName.measureText(name), chordNotes.measureText(sb.toString())) + 34 * dp;
        float h = 46 * dp, cx = getWidth() / 2f, cy = h / 2 + 6 * dp;
        r.set(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2);
        fill.setShader(null);
        fill.setColor(0xD915110E);
        cv.drawRoundRect(r, 14 * dp, 14 * dp, fill);
        stroke.setColor(0x33F0A23B);
        stroke.setStrokeWidth(dp);
        cv.drawRoundRect(r, 14 * dp, 14 * dp, stroke);
        chordName.setColor(Views.ACCENT);
        cv.drawText(name, cx, cy - 2 * dp, chordName);
        chordNotes.setColor(Views.MUTED);
        cv.drawText(sb.toString(), cx, cy + 16 * dp, chordNotes);
    }

    private void drawGlows(Canvas cv) {
        for (int i = 0; i < touches.size(); i++) {
            Touch t = touches.valueAt(i);
            cv.save();
            cv.translate(t.x, t.y);
            cv.drawCircle(0, 0, glowRad, glow);
            cv.restore();
        }
    }
}
