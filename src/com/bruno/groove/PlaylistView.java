package com.bruno.groove;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

/**
 * Playlist estilo FL: pistas na vertical, compassos na horizontal.
 *  Toque no vazio = coloca o padrão escolhido; toque num clipe = apaga;
 *  arrastar clipe = move; arrastar a borda direita = estica (padrão repete);
 *  segurar um clipe = abre (padrão no piano roll / opções do áudio); arrastar no vazio = rola;
 *  pinça = zoom; régua = posiciona a reprodução.
 */
final class PlaylistView extends View {
    interface Listener {
        void beforeEdit();
        void edited();
        void seek(int tick);
        void open(Project.Clip c);
    }

    private static final int NONE = 0, PAN = 1, MOVE = 2, RESIZE = 3, PINCH = 4, PENDING_EMPTY = 5,
            PENDING_CLIP = 6, PENDING_RESIZE = 7, RULER = 8;

    Project project;
    Listener listener;
    int brush;               // padrão que o toque coloca
    double playhead = -1;

    private final float dp, laneH0, rulerH, headW, slop;
    private float pxPerBar, laneH, scrollX, scrollY;
    private boolean fitted;

    private int mode = NONE;
    private float downX, downY, lastX, lastY;
    private Project.Clip drag;
    private int origStart, origLen, origLane;
    private float pinchS, pinchF, pinchPpb, pinchScroll;
    private boolean editStarted, longFired;
    private final Runnable longPress = () -> {
        if ((mode == PENDING_CLIP || mode == PENDING_RESIZE) && drag != null) {
            longFired = true;
            mode = NONE;
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
            listener.open(drag);
        }
    };

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    PlaylistView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        laneH0 = 44 * dp;
        rulerH = 26 * dp;
        headW = 64 * dp;
        slop = 10 * dp;
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
    }

    void setProject(Project p) {
        project = p;
        if (!fitted) fit();
        invalidate();
    }

    private float gl() { return headW; }
    private float bx(double bar) { return gl() + (float) ((bar - scrollX) * pxPerBar); }
    private double xb(float x) { return (x - gl()) / pxPerBar + scrollX; }
    private float ly(int lane) { return rulerH + (lane - scrollY) * laneH; }
    private int yl(float y) { return (int) Math.floor((y - rulerH) / laneH + scrollY); }

    private void fit() {
        if (getWidth() == 0 || project == null) return;
        int span = Math.max(16, project.songBars() + 4);
        pxPerBar = Math.max(18 * dp, (getWidth() - headW) / (float) span);
        laneH = laneH0;
        scrollX = 0;
        scrollY = 0;
        fitted = true;
    }

    private void clamp() {
        scrollX = Math.max(0, Math.min(Math.max(0, project.songBars() + 32 - (getWidth() - headW) / pxPerBar), scrollX));
        float vis = (getHeight() - rulerH) / laneH;
        scrollY = Math.max(0, Math.min(Math.max(0, Project.LANES - vis), scrollY));
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (project == null) return;
        if (!fitted) fit();
        clamp();
    }

    void setPlayhead(double tick, boolean follow) {
        playhead = tick;
        if (!follow || tick < 0 || mode != NONE || project == null) return;
        double bar = tick / project.barTicks();
        float x = bx(bar);
        if (x < gl() || x > getWidth() - 4 * dp) {
            scrollX = (float) Math.floor(bar);
            clamp();
        }
    }

    private Project.Clip clipAt(float x, float y) {
        int lane = yl(y);
        double bar = xb(x);
        for (int i = project.playlist.size() - 1; i >= 0; i--) {
            Project.Clip c = project.playlist.get(i);
            if (c.lane == lane && bar >= c.startBar && bar < c.startBar + c.lenBars) return c;
        }
        return null;
    }

    private void startEdit() {
        if (!editStarted) {
            editStarted = true;
            listener.beforeEdit();
        }
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (project == null) return false;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x;
                downY = lastY = y;
                editStarted = longFired = false;
                drag = null;
                if (y < rulerH) {
                    mode = RULER;
                    listener.seek((int) Math.max(0, Math.floor(xb(x))) * project.barTicks());
                } else if (x < gl()) {
                    mode = PENDING_EMPTY;
                } else {
                    Project.Clip c = clipAt(x, y);
                    if (c != null) {
                        drag = c;
                        origStart = c.startBar;
                        origLen = c.lenBars;
                        origLane = c.lane;
                        float right = bx(c.startBar + c.lenBars);
                        mode = x > right - Math.max(16 * dp, (right - bx(c.startBar)) * 0.25f) ? PENDING_RESIZE : PENDING_CLIP;
                        postDelayed(longPress, 450);
                    } else mode = PENDING_EMPTY;
                }
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2) {
                    removeCallbacks(longPress);
                    if ((mode == MOVE || mode == RESIZE) && drag != null) {
                        drag.startBar = origStart;
                        drag.lenBars = origLen;
                        drag.lane = origLane;
                    }
                    mode = PINCH;
                    pinchS = Math.max(40 * dp, Math.abs(e.getX(0) - e.getX(1)));
                    pinchF = (e.getX(0) + e.getX(1)) / 2;
                    pinchPpb = pxPerBar;
                    pinchScroll = scrollX;
                }
                break;
            case MotionEvent.ACTION_MOVE: {
                boolean far = Math.hypot(x - downX, y - downY) > slop;
                if (far) removeCallbacks(longPress);
                switch (mode) {
                    case PINCH: {
                        if (e.getPointerCount() < 2) break;
                        float s = Math.max(40 * dp, Math.abs(e.getX(0) - e.getX(1)));
                        float f = (e.getX(0) + e.getX(1)) / 2;
                        double barAtF = (pinchF - gl()) / pinchPpb + pinchScroll;
                        pxPerBar = Math.max(8 * dp, Math.min(160 * dp, pinchPpb * s / pinchS));
                        scrollX = (float) (barAtF - (f - gl()) / pxPerBar);
                        clamp();
                        break;
                    }
                    case PENDING_EMPTY:
                        if (far) mode = PAN;
                        break;
                    case PAN:
                        scrollX -= (x - lastX) / pxPerBar;
                        scrollY -= (y - lastY) / laneH;
                        clamp();
                        break;
                    case PENDING_CLIP:
                        if (!far) break;
                        mode = MOVE;
                        startEdit();
                        // segue
                    case MOVE:
                        drag.startBar = Math.max(0, origStart + (int) Math.round((x - downX) / pxPerBar));
                        drag.lane = Math.max(0, Math.min(Project.LANES - 1, yl(y)));
                        break;
                    case PENDING_RESIZE:
                        if (!far) break;
                        mode = RESIZE;
                        startEdit();
                        // segue
                    case RESIZE:
                        drag.lenBars = Math.max(1, origLen + (int) Math.round((x - downX) / pxPerBar));
                        break;
                }
                lastX = x;
                lastY = y;
                break;
            }
            case MotionEvent.ACTION_UP:
                removeCallbacks(longPress);
                if (longFired) { mode = NONE; break; }
                if (mode == PENDING_EMPTY && x >= gl() && y >= rulerH) {
                    int lane = yl(y);
                    if (lane >= 0 && lane < Project.LANES && brush >= 0 && brush < project.patterns.size()) {
                        listener.beforeEdit();
                        Project.Clip c = new Project.Clip();
                        c.pattern = brush;
                        c.lane = lane;
                        c.startBar = (int) Math.max(0, Math.floor(xb(x)));
                        c.lenBars = project.patterns.get(brush).bars;
                        project.playlist.add(c);
                        listener.edited();
                    }
                } else if (mode == PENDING_CLIP || mode == PENDING_RESIZE) {
                    listener.beforeEdit();
                    project.playlist.remove(drag);
                    listener.edited();
                } else if (mode == MOVE || mode == RESIZE) {
                    listener.edited();
                }
                mode = NONE;
                drag = null;
                break;
            case MotionEvent.ACTION_CANCEL:
                removeCallbacks(longPress);
                mode = NONE;
                break;
        }
        invalidate();
        return true;
    }

    @Override protected void onDraw(Canvas cv) {
        if (project == null) return;
        int w = getWidth(), h = getHeight();
        cv.drawColor(0xFF1A1511);
        float vis = (h - rulerH) / laneH;
        int l0 = Math.max(0, (int) scrollY), l1 = Math.min(Project.LANES - 1, (int) Math.ceil(scrollY + vis));

        // pistas
        for (int lane = l0; lane <= l1; lane++) {
            float y = ly(lane);
            fill.setColor(lane % 2 == 0 ? 0xFF211A15 : 0xFF1D1713);
            cv.drawRect(gl(), y, w, y + laneH, fill);
        }
        // grade de compassos (forte a cada 4)
        int b0 = (int) Math.floor(scrollX), b1 = (int) Math.ceil(xb(w));
        for (int b = b0; b <= b1; b++) {
            float x = bx(b);
            line.setColor(b % 4 == 0 ? 0xFF4A3D31 : 0xFF2A221C);
            line.setStrokeWidth(b % 4 == 0 ? 1.6f * dp : 1);
            cv.drawLine(x, rulerH, x, h, line);
        }
        line.setStrokeWidth(1);

        // clipes
        float rad = 6 * dp;
        text.setTextAlign(Paint.Align.LEFT);
        for (Project.Clip c : project.playlist) {
            if (c.lane < l0 - 1 || c.lane > l1 + 1) continue;
            float x0 = bx(c.startBar), x1 = bx(c.startBar + c.lenBars);
            if (x1 < gl() || x0 > w) continue;
            float y = ly(c.lane);
            r.set(x0 + 1.5f, y + 2, x1 - 1.5f, y + laneH - 2);
            int col;
            String label;
            if (c.audio) {
                col = c.track >= 0 && c.track < project.tracks.size() ? project.tracks.get(c.track).color : 0xFF7FA7E8;
                label = (c.clipId == 0 ? "… " : "♪ ") + (c.ref != null ? c.ref.title : "Áudio");
            } else {
                Project.Pattern pt = c.pattern < project.patterns.size() ? project.patterns.get(c.pattern) : null;
                col = pt != null ? pt.color : 0xFF888888;
                label = pt != null ? pt.name : "?";
            }
            fill.setColor(col);
            fill.setAlpha(c == drag ? 255 : 210);
            cv.drawRoundRect(r, rad, rad, fill);
            // miolo escuro com as notas em miniatura (padrão) ou faixa (áudio)
            fill.setColor(0x55000000);
            cv.drawRoundRect(r.left + 2 * dp, r.top + 16 * dp, r.right - 2 * dp, r.bottom - 2 * dp, rad * 0.7f, rad * 0.7f, fill);
            if (!c.audio && c.pattern < project.patterns.size()) drawMini(cv, c, project.patterns.get(c.pattern));
            text.setColor(Views.ON_ACCENT);
            text.setTextSize(11 * dp);
            cv.save();
            cv.clipRect(r);
            cv.drawText(label, r.left + 6 * dp, r.top + 13 * dp, text);
            cv.restore();
            // separadores de repetição do padrão
            if (!c.audio && c.pattern < project.patterns.size()) {
                int pb = project.patterns.get(c.pattern).bars;
                line.setColor(0x66000000);
                for (int k = pb; k < c.lenBars; k += pb) cv.drawLine(bx(c.startBar + k), r.top, bx(c.startBar + k), r.bottom, line);
            }
        }

        // cabeçalho das pistas
        fill.setColor(0xFF15110E);
        cv.drawRect(0, rulerH, gl(), h, fill);
        text.setColor(Views.MUTED);
        text.setTextSize(11 * dp);
        for (int lane = l0; lane <= l1; lane++) cv.drawText("Pista " + (lane + 1), 8 * dp, ly(lane) + laneH / 2 + 4 * dp, text);

        // régua
        fill.setColor(0xFF15110E);
        cv.drawRect(0, 0, w, rulerH, fill);
        text.setColor(Views.TEXT);
        text.setTextSize(11 * dp);
        int step = pxPerBar < 22 * dp ? 4 : 1;
        cv.save();
        cv.clipRect(gl(), 0, w, rulerH);
        for (int b = (b0 / step) * step; b <= b1; b += step) cv.drawText(String.valueOf(b + 1), bx(b) + 4 * dp, rulerH - 8 * dp, text);
        // fim da música
        float xe = bx(project.songBars());
        fill.setColor(Views.CORAL);
        cv.drawRect(xe - 1.5f * dp, 0, xe + 1.5f * dp, rulerH, fill);
        cv.restore();
        text.setColor(Views.MUTED);
        text.setTextSize(10 * dp);
        cv.drawText("SONG", 8 * dp, rulerH - 9 * dp, text);

        if (playhead >= 0) {
            float x = bx(playhead / project.barTicks());
            if (x >= gl() && x <= w) {
                fill.setColor(Views.ACCENT);
                cv.drawRect(x - 1 * dp, 0, x + 1 * dp, h, fill);
            }
        }
    }

    private void drawMini(Canvas cv, Project.Clip c, Project.Pattern pt) {
        int lo = 127, hi = 0;
        for (int t = 0; t < project.tracks.size(); t++) for (int[] n : Project.notes(pt, t)) {
            if (project.tracks.get(t).isDrums()) continue;
            lo = Math.min(lo, n[2]);
            hi = Math.max(hi, n[2]);
        }
        float top = r.top + 18 * dp, bot = r.bottom - 4 * dp;
        float range = Math.max(12, hi - lo + 1);
        int patT = pt.bars * project.barTicks();
        float barPx = pxPerBar;
        fill.setColor(0xCCFFFFFF);
        for (int rep = 0; rep < c.lenBars; rep += pt.bars) {
            float base = bx(c.startBar + rep);
            for (int t = 0; t < project.tracks.size(); t++) {
                boolean drum = project.tracks.get(t).isDrums();
                for (int[] n : Project.notes(pt, t)) {
                    if (n[0] >= patT || rep + n[0] / (float) project.barTicks() >= c.lenBars) continue;
                    float x0 = base + n[0] / (float) project.barTicks() * barPx;
                    float x1 = Math.max(x0 + 1.5f, base + (n[0] + n[1]) / (float) project.barTicks() * barPx);
                    if (x0 > r.right) break;
                    float y = drum ? bot - 1.5f : bot - (n[2] - lo + 0.5f) / range * (bot - top);
                    cv.drawRect(x0, y - 1, Math.min(x1, r.right - 2), y + 1, fill);
                }
            }
        }
    }
}
