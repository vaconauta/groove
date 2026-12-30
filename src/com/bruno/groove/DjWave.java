package com.bruno.groove;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.MotionEvent;
import android.view.View;

/** Estado de um deck no lado Java + as duas vistas de onda (detalhe rolando e visão geral). */
final class DjWave {
    static final int LOW = 0xFF3F7BE0, MID = Views.ACCENT, HIGH = 0xFFF6ECDD;
    static final int[] HOT_COLORS = {0xFFE4683C, 0xFFF0A23B, 0xFFE8D06F, 0xFF9AD16B, 0xFF6FC2A4, 0xFF66C8D9, 0xFF7FA7E8, 0xFFC98BE0};

    /** O que o deck tem carregado + o último estado lido do motor. */
    static final class Deck {
        final int index;
        MusicLibrary.Song song;
        TrackStore.Info info;
        byte[] wave;
        int handle;
        int[] stems;
        boolean liveStems; // stems progressivos ainda sendo separados (onde falta, o motor toca a mistura)
        boolean loading;
        String status = "";
        // estado do motor (djState)
        double pos, loopIn, loopOut, slipPos, cuePoint, effBpm, tempo = 1;
        float rate, vuL, vuR;
        int flags;

        Deck(int i) {
            index = i;
        }

        boolean loaded() { return (flags & Native.F_LOADED) != 0 && info != null; }
        /** Stems completos (para análise: voz, harmonia); os progressivos ainda têm buracos. */
        boolean fullStems() { return stems != null && !liveStems; }
        boolean playing() { return (flags & Native.F_PLAYING) != 0; }
        boolean has(int f) { return (flags & f) != 0; }
        double srcRate() { return info != null && info.rate > 0 ? info.rate : 44100; }
        double seconds() { return pos / srcRate(); }
        double length() { return info != null ? info.frames / srcRate() : 0; }
        /** Duração da batida (na posição atual; a grade dinâmica muda ao longo da música). */
        double beatFrames() { return info != null && info.bpm > 0 ? BeatGrid.beatLenAt(info, pos) : 0; }

        /** Fase em batidas (0 = tempo 1 da grade). */
        double beat(double p) { return BeatGrid.phase(info, p); }

        double quantized(double p) { return BeatGrid.quantize(info, p); }

        // seções (refeitas quando a grade muda: gridVer++)
        int gridVer;
        private int secVer = -1;
        private byte[] secWave;
        private java.util.List<BeatGrid.Section> secs = java.util.Collections.emptyList();

        java.util.List<BeatGrid.Section> sections() {
            if (info == null || wave == null) return java.util.Collections.emptyList();
            if (secVer != gridVer || secWave != wave) {
                secs = BeatGrid.sections(info, wave);
                secVer = gridVer;
                secWave = wave;
            }
            return secs;
        }

        BeatGrid.Section sectionAt(double p) {
            for (BeatGrid.Section s : sections()) if (p >= s.start && p < s.end) return s;
            return null;
        }
    }

    static final int[] SECTION_COLORS = {0xFF3F7BE0, 0xFFF0A23B, 0xFFE4683C};

    /** Onda de detalhe: rola com a música; arrastar = buscar (parado) ou empurrar (tocando); pinça = zoom. */
    static final class Detail extends View {
        interface Listener {
            void seek(int deck, double frames);
            void nudge(int deck, float amount);
            void gridEdited(int deck);
        }

        Deck d;
        Listener listener;
        float secondsVisible = 7f;
        boolean top; // A em cima (rótulo)
        boolean gridEdit; // arrastar a onda desloca a grade em vez de buscar/empurrar
        private final float dp;
        private final Paint p = new Paint(), txt = DjViews.label(1);
        private float[] lo = new float[0], mi = new float[0], hi = new float[0];
        private float lastX, pinch0, sv0;
        private boolean dragging, pinching;

        Detail(Context c, Deck d) {
            super(c);
            this.d = d;
            dp = c.getResources().getDisplayMetrics().density;
            txt.setTextSize(10 * dp);
            txt.setTextAlign(Paint.Align.LEFT);
        }

        private float playX() {
            return getWidth() * 0.38f;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!d.loaded()) return false;
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    getParent().requestDisallowInterceptTouchEvent(true);
                    lastX = e.getX();
                    dragging = true;
                    return true;
                case MotionEvent.ACTION_POINTER_DOWN:
                    if (e.getPointerCount() == 2) {
                        pinching = true;
                        pinch0 = Math.max(30 * dp, Math.abs(e.getX(0) - e.getX(1)));
                        sv0 = secondsVisible;
                        listener.nudge(d.index, 0);
                    }
                    return true;
                case MotionEvent.ACTION_MOVE:
                    if (pinching && e.getPointerCount() >= 2) {
                        float s = Math.max(30 * dp, Math.abs(e.getX(0) - e.getX(1)));
                        secondsVisible = Math.max(1.5f, Math.min(40f, sv0 * pinch0 / s));
                        invalidate();
                    } else if (dragging && !pinching) {
                        float dx = e.getX() - lastX;
                        lastX = e.getX();
                        double secPerPx = secondsVisible / getWidth();
                        if (gridEdit && d.info != null) {
                            BeatGrid.shift(d.info, dx * secPerPx * d.srcRate());
                            invalidate();
                        } else if (d.playing()) listener.nudge(d.index, Math.max(-0.2f, Math.min(0.2f, -dx * 0.004f)));
                        else listener.seek(d.index, Math.max(0, d.pos - dx * secPerPx * d.srcRate()));
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    dragging = pinching = false;
                    if (gridEdit) listener.gridEdited(d.index);
                    else listener.nudge(d.index, 0);
                    return true;
            }
            return true;
        }

        @Override protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            cv.drawColor(0xFF0F0C0A);
            float mid = h / 2f;
            if (!d.loaded() || d.wave == null) {
                txt.setColor(Views.MUTED);
                cv.drawText(d.loading ? d.status : (d.index == 0 ? "A · vazio" : "B · vazio"), 8 * dp, mid + 4 * dp, txt);
                return;
            }
            int pts = d.wave.length / 3;
            float wps = d.info.wavePerSec;
            double sec0 = d.seconds() - secondsVisible * playX() / w;
            double secPerPx = secondsVisible / w;
            if (lo.length < w * 4) { lo = new float[w * 4]; mi = new float[w * 4]; hi = new float[w * 4]; }
            int nl = 0, nm = 0, nh = 0;
            float amp = mid - 2 * dp;
            for (int x = 0; x < w; x++) {
                double s = sec0 + x * secPerPx;
                int i = (int) (s * wps);
                if (i < 0 || i >= pts) continue;
                // pico no intervalo do pixel (não some batida com zoom afastado)
                int i2 = Math.min(pts - 1, (int) ((s + secPerPx) * wps));
                int a = 0, b = 0, c = 0;
                for (int k = i; k <= i2; k++) {
                    a = Math.max(a, d.wave[3 * k] & 0xFF);
                    b = Math.max(b, d.wave[3 * k + 1] & 0xFF);
                    c = Math.max(c, d.wave[3 * k + 2] & 0xFF);
                }
                float fl = a / 255f * amp, fm = b / 255f * amp * 0.85f, fh = c / 255f * amp * 0.6f;
                lo[nl++] = x; lo[nl++] = mid - fl; lo[nl++] = x; lo[nl++] = mid + fl;
                mi[nm++] = x; mi[nm++] = mid - fm; mi[nm++] = x; mi[nm++] = mid + fm;
                hi[nh++] = x; hi[nh++] = mid - fh; hi[nh++] = x; hi[nh++] = mid + fh;
            }
            p.setStrokeWidth(1.2f);
            p.setColor(LOW);
            cv.drawLines(lo, 0, nl, p);
            p.setColor(MID);
            cv.drawLines(mi, 0, nm, p);
            p.setColor(HIGH);
            cv.drawLines(hi, 0, nh, p);

            // parte já tocada mais escura
            p.setColor(0x66000000);
            cv.drawRect(0, 0, playX(), h, p);

            // loop
            if (d.has(Native.F_LOOP) || d.has(Native.F_ROLL)) {
                float lx0 = (float) ((d.loopIn / d.srcRate() - sec0) / secPerPx), lx1 = (float) ((d.loopOut / d.srcRate() - sec0) / secPerPx);
                p.setColor(d.has(Native.F_ROLL) ? 0x447FA7E8 : 0x446FC2A4);
                cv.drawRect(lx0, 0, lx1, h, p);
                p.setColor(d.has(Native.F_ROLL) ? 0xFF7FA7E8 : 0xFF6FC2A4);
                cv.drawRect(lx0, 0, lx0 + 2 * dp, h, p);
                cv.drawRect(lx1 - 2 * dp, 0, lx1, h, p);
            }

            // seções (faixa fina embaixo, com o nome no começo de cada uma)
            for (BeatGrid.Section sc : d.sections()) {
                float sx0 = (float) ((sc.start / d.srcRate() - sec0) / secPerPx), sx1 = (float) ((sc.end / d.srcRate() - sec0) / secPerPx);
                if (sx1 < 0 || sx0 > w) continue;
                p.setColor(SECTION_COLORS[sc.level] & 0x99FFFFFF);
                cv.drawRect(Math.max(0, sx0), h - 3 * dp, Math.min(w, sx1), h, p);
                if (sx0 >= 0) {
                    txt.setColor(SECTION_COLORS[sc.level]);
                    cv.drawText(sc.name, sx0 + 3 * dp, h - 5 * dp, txt);
                }
            }

            // grade de batidas (compasso mais forte, frase de 8 compassos mais forte ainda)
            if (d.info.bpm > 0) {
                double r = d.srcRate();
                double b0 = Math.floor(d.beat(sec0 * r));
                for (double b = b0; ; b++) {
                    double fr = BeatGrid.posAt(d.info, b);
                    float x = (float) ((fr / r - sec0) / secPerPx);
                    if (x > w) break;
                    if (x < 0) continue;
                    long bi = (long) b;
                    boolean bar = (bi % 4 + 4) % 4 == 0;
                    boolean phrase = (bi % (BeatGrid.PHRASE_BARS * 4) + BeatGrid.PHRASE_BARS * 4) % (BeatGrid.PHRASE_BARS * 4) == 0;
                    p.setColor(phrase ? 0xFFFFD27A : (bar ? 0xCCE4683C : 0x44FFFFFF));
                    float hw = (phrase ? 1.5f : (bar ? 1 : 0.5f)) * dp;
                    cv.drawRect(x - hw, 0, x + hw, bar ? h : 6 * dp, p);
                    if (bar) cv.drawRect(x - 0.5f * dp, h - 6 * dp, x + 0.5f * dp, h, p);
                }
            }

            // cue e hot cues
            drawMarker(cv, d.cuePoint, sec0, secPerPx, 0xFFF0A23B, "CUE");
            for (int k = 0; k < 8; k++)
                if (d.info.hot[k] >= 0) drawMarker(cv, d.info.hot[k], sec0, secPerPx, HOT_COLORS[k], String.valueOf(k + 1));

            // posição fantasma do slip
            if (d.has(Native.F_SLIP_ACTIVE)) {
                float sx = (float) ((d.slipPos / d.srcRate() - sec0) / secPerPx);
                p.setColor(0xAA7FA7E8);
                cv.drawRect(sx - 1 * dp, 0, sx + 1 * dp, h, p);
            }

            // agulha
            p.setColor(0xFFFFFFFF);
            cv.drawRect(playX() - 1 * dp, 0, playX() + 1 * dp, h, p);
            txt.setColor(top ? 0x99F0A23B : 0x996FC2A4);
            cv.drawText(d.index == 0 ? "A" : "B", 4 * dp, 12 * dp, txt);
            if (gridEdit) {
                txt.setColor(0xFFF0A23B);
                txt.setTextAlign(Paint.Align.RIGHT);
                cv.drawText("grade · arraste", w - 6 * dp, 12 * dp, txt);
                txt.setTextAlign(Paint.Align.LEFT);
            }
        }

        private void drawMarker(Canvas cv, double frames, double sec0, double secPerPx, int color, String label) {
            if (frames < 0) return;
            float x = (float) ((frames / d.srcRate() - sec0) / secPerPx);
            if (x < -20 || x > getWidth() + 20) return;
            p.setColor(color);
            cv.drawRect(x - 1 * dp, 0, x + 1 * dp, getHeight(), p);
            float tw = txt.measureText(label) + 6 * dp;
            cv.drawRect(x, 0, x + tw, 12 * dp, p);
            txt.setColor(Views.ON_ACCENT);
            cv.drawText(label, x + 3 * dp, 10 * dp, txt);
        }
    }

    /** Visão geral: a música inteira; toque/arraste para buscar. */
    static final class Overview extends View {
        interface Listener {
            void seek(int deck, double frames);
        }

        Deck d;
        Listener listener;
        private Bitmap bmp;
        private byte[] bmpFor;
        private final float dp;
        private final Paint p = new Paint();

        Overview(Context c, Deck d) {
            super(c);
            this.d = d;
            dp = c.getResources().getDisplayMetrics().density;
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (!d.loaded()) return false;
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN) getParent().requestDisallowInterceptTouchEvent(true);
            if (e.getActionMasked() == MotionEvent.ACTION_DOWN || e.getActionMasked() == MotionEvent.ACTION_MOVE) {
                double f = Math.max(0, Math.min(1, e.getX() / getWidth())) * d.info.frames;
                listener.seek(d.index, f);
            }
            return true;
        }

        private void build() {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0 || d.wave == null) return;
            bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            int pts = d.wave.length / 3;
            float mid = h / 2f;
            for (int x = 0; x < w; x++) {
                int i0 = (int) ((long) x * pts / w), i1 = Math.max(i0 + 1, (int) ((long) (x + 1) * pts / w));
                int a = 0, b = 0, cc = 0;
                for (int k = i0; k < i1 && k < pts; k++) {
                    a = Math.max(a, d.wave[3 * k] & 0xFF);
                    b = Math.max(b, d.wave[3 * k + 1] & 0xFF);
                    cc = Math.max(cc, d.wave[3 * k + 2] & 0xFF);
                }
                p.setColor(LOW);
                c.drawLine(x, mid - a / 255f * mid, x, mid + a / 255f * mid, p);
                p.setColor(MID);
                c.drawLine(x, mid - b / 255f * mid * 0.8f, x, mid + b / 255f * mid * 0.8f, p);
                p.setColor(HIGH);
                c.drawLine(x, mid - cc / 255f * mid * 0.5f, x, mid + cc / 255f * mid * 0.5f, p);
            }
            bmpFor = d.wave;
        }

        @Override protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            cv.drawColor(0xFF0F0C0A);
            if (!d.loaded() || d.wave == null) return;
            if (bmp == null || bmpFor != d.wave || bmp.getWidth() != w) build();
            if (bmp != null) cv.drawBitmap(bmp, 0, 0, null);
            // seções na base
            for (BeatGrid.Section sc : d.sections()) {
                p.setColor(SECTION_COLORS[sc.level]);
                cv.drawRect((float) (sc.start / d.info.frames * w), h - 3 * dp, (float) (sc.end / d.info.frames * w) - 1 * dp, h, p);
            }
            float x = (float) (d.pos / Math.max(1, d.info.frames) * w);
            p.setColor(0x88000000);
            cv.drawRect(0, 0, x, h, p);
            for (int k = 0; k < 8; k++) {
                if (d.info.hot[k] < 0) continue;
                float hx = (float) (d.info.hot[k] / d.info.frames * w);
                p.setColor(HOT_COLORS[k]);
                cv.drawRect(hx - 1 * dp, 0, hx + 1 * dp, h * 0.4f, p);
            }
            p.setColor(0xFFFFFFFF);
            cv.drawRect(x - 1 * dp, 0, x + 1 * dp, h, p);
            // aviso de fim (últimos 30 s piscam)
            double left = d.length() - d.seconds();
            if (d.playing() && left < 30 && ((System.currentTimeMillis() / 400) % 2 == 0)) {
                p.setColor(0x55E4683C);
                cv.drawRect(0, 0, w, h, p);
            }
        }
    }

    /**
     * Medidor de fase entre as duas ondas: onde cada deck está na frase (compasso.batida) e o quanto B
     * está adiantado/atrasado em relação a A. Verde = casado; a diferença de andamento aparece no meio.
     */
    static final class Phase extends View {
        final Deck a, b;
        private final float dp;
        private final Paint p = new Paint(), txt = DjViews.label(1);

        Phase(Context c, Deck a, Deck b) {
            super(c);
            this.a = a;
            this.b = b;
            dp = c.getResources().getDisplayMetrics().density;
            txt.setTextSize(10 * dp);
        }

        private static String where(Deck d) {
            double ph = d.beat(d.pos);
            long beat = (long) Math.floor(ph + 1e-6);
            int inBar = (int) ((beat % 4 + 4) % 4) + 1;
            int bar = (int) ((Math.floor(beat / 4.0) % BeatGrid.PHRASE_BARS + BeatGrid.PHRASE_BARS) % BeatGrid.PHRASE_BARS) + 1;
            return bar + "." + inBar;
        }

        @Override protected void onDraw(Canvas cv) {
            int w = getWidth(), h = getHeight();
            cv.drawColor(Views.BG);
            float ty = 11 * dp, by = h - 6 * dp;
            boolean okA = a.loaded() && a.info.bpm > 0, okB = b.loaded() && b.info.bpm > 0;
            txt.setTextAlign(Paint.Align.LEFT);
            if (okA) {
                txt.setColor(0xFFF0A23B);
                cv.drawText("A  " + where(a), 8 * dp, ty, txt);
            }
            if (okB) {
                txt.setTextAlign(Paint.Align.RIGHT);
                txt.setColor(0xFF6FC2A4);
                cv.drawText(where(b) + "  B", w - 8 * dp, ty, txt);
            }
            float x0 = 8 * dp, x1 = w - 8 * dp, cx = w / 2f;
            p.setColor(Views.CARD2);
            cv.drawRect(x0, by - 1.5f * dp, x1, by + 1.5f * dp, p);
            p.setColor(0x88FFFFFF);
            cv.drawRect(cx - 0.75f * dp, by - 5 * dp, cx + 0.75f * dp, by + 5 * dp, p);
            if (!okA || !okB) return;

            // B relativo a A, nas batidas de B (meio-tempo conta na batida mais longa)
            double mult = BeatGrid.syncMult(b.info.bpm, a.info.bpm * a.tempo);
            double unit = Math.max(1, 1 / mult);
            double e = a.beat(a.pos) / mult - b.beat(b.pos);
            e -= unit * Math.floor(e / unit + 0.5);
            double off = -e / unit; // −0,5..+0,5 da batida: + = B adiantado
            double ms = -e * b.beatFrames() / b.srcRate() / Math.max(0.05, b.tempo) * 1000;
            boolean both = a.playing() && b.playing();
            double ae = Math.abs(off);
            int col = !both ? 0xFF888888 : (ae < 0.04 ? 0xFF9AD16B : (ae < 0.12 ? 0xFFE8D06F : 0xFFE4683C));
            float mx = (float) (cx + off * 2 * (x1 - cx));
            p.setColor(col);
            cv.drawRect(Math.min(cx, mx), by - 1.5f * dp, Math.max(cx, mx), by + 1.5f * dp, p);
            cv.drawRect(mx - 2 * dp, by - 5 * dp, mx + 2 * dp, by + 5 * dp, p);

            double pct = a.effBpm > 0 ? (b.effBpm * mult / a.effBpm - 1) * 100 : 0;
            txt.setTextAlign(Paint.Align.CENTER);
            txt.setColor(both ? col : Views.MUTED);
            String m = mult == 2 ? "   B em meio-tempo" : (mult == 0.5 ? "   B em tempo dobrado" : "");
            String lbl = (both ? (ae < 0.04 ? "B casado" : String.format(java.util.Locale.ROOT, "B %s %d ms", ms > 0 ? "adiantado" : "atrasado", Math.abs(Math.round(ms))))
                    : "toque os dois para ver a fase")
                    + String.format(java.util.Locale.ROOT, "   ·   andamento %+.1f%%", pct) + m;
            cv.drawText(lbl, cx, ty, txt);
        }
    }

    private DjWave() {}
}
