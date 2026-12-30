package com.bruno.groove;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

/**
 * Piano roll de um canal, no padrão atual.
 *
 * Lápis (padrão): toque no vazio = cria nota (duração = última usada); toque numa nota = apaga;
 *                 arrastar nota = move; arrastar a borda direita = estica; arrastar no vazio = rola.
 * Selecionar:     arrastar no vazio = retângulo de seleção; toque numa nota = marca/desmarca;
 *                 arrastar uma nota marcada = move todas as marcadas.
 * 2 dedos:        pinça = zoom (horizontal e vertical separados) + rolagem.
 * Régua (topo):   toque = posiciona a reprodução. Coluna de teclas: toque = ouve a nota.
 * Faixa de baixo: velocity (arraste na altura das barras; com seleção, só as marcadas).
 */
final class PianoRollView extends View {
    interface Listener {
        void beforeEdit();       // tira o "retrato" p/ desfazer
        void edited();           // notas mudaram: reenviar ao motor + salvar
        void preview(int key, boolean on);
        void seek(int tick);
        void selectionChanged(int count);
    }

    private static final int NONE = 0, PAN = 1, MOVE = 2, RESIZE = 3, VEL = 4, KEYS = 5, PINCH = 6,
            PENDING_EMPTY = 7, PENDING_NOTE = 8, PENDING_RESIZE = 9, RULER = 10, PENDING_RECT = 11, RECT = 12,
            PENDING_GROUP = 13, GROUP = 14;

    /** Área de transferência compartilhada entre canais e padrões: {início relativo, dur, tecla, vel}. */
    private static final ArrayList<int[]> clipboard = new ArrayList<>();
    private static int clipSpan;

    Project project;
    int track;
    Listener listener;
    int snap = Project.SIXTEENTH;
    int lastLen = Project.PPQ;
    double playhead = -1;
    boolean selectTool;

    private final float dp, keyW, rulerH, velH, slop;
    private float pxPerTick, rowH, scrollX, scrollY;
    private boolean fitted;

    private int mode = NONE;
    private float downX, downY, lastX, lastY;
    private int[] drag;
    private int origStart, origLen, origKey, previewKey = -1;
    private float pinchSx, pinchSy, pinchFx, pinchFy, pinchPpt, pinchRowH, pinchScrollX, pinchScrollY;
    private boolean editStarted;
    private final Set<int[]> selected = Collections.newSetFromMap(new IdentityHashMap<>());
    private final ArrayList<int[]> groupOrig = new ArrayList<>(); // {ref index...} valores originais p/ mover
    private final ArrayList<int[]> groupRefs = new ArrayList<>();
    private float rectX0, rectY0, rectX1, rectY1;

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint line = new Paint();
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dash = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();

    PianoRollView(Context c) {
        super(c);
        dp = c.getResources().getDisplayMetrics().density;
        keyW = 76 * dp;
        rulerH = 26 * dp;
        velH = 58 * dp;
        slop = 10 * dp;
        text.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        dash.setStyle(Paint.Style.STROKE);
        dash.setStrokeWidth(1.5f * dp);
        dash.setColor(0xCCFFFFFF);
        dash.setPathEffect(new DashPathEffect(new float[]{6 * dp, 4 * dp}, 0));
    }

    void setTrack(Project p, int t) {
        boolean wasDrums = project != null && track < project.tracks.size() && tr().isDrums();
        project = p;
        track = t;
        selected.clear();
        if (tr().isDrums()) orderDrumRows();
        if (!fitted || wasDrums != tr().isDrums()) {
            fitted = false;
            fit();
        }
        if (listener != null) listener.selectionChanged(0);
        invalidate();
    }

    private Project.Track tr() {
        return project.tracks.get(track);
    }

    private List<int[]> notes() {
        return project.notes(track);
    }

    // ───────────────────────── linhas (teclas) ─────────────────────────

    private boolean drums() {
        return tr().isDrums();
    }

    /** Ordem das peças no roll de bateria: as usadas no canal primeiro (fixada ao abrir o canal). */
    private int[] drumRows = Instruments.DRUM_ROWS;

    private void orderDrumRows() {
        int[] all = Instruments.DRUM_ROWS;
        int[] out = new int[all.length];
        int k = 0;
        for (int key : all) for (int[] n : notes()) if (n[2] == key) { out[k++] = key; break; }
        for (int key : all) {
            boolean used = false;
            for (int i = 0; i < k; i++) if (out[i] == key) { used = true; break; }
            if (!used) out[k++] = key;
        }
        drumRows = out;
    }

    private int rows() {
        return drums() ? drumRows.length : 128;
    }

    private int rowKey(int row) {
        return drums() ? drumRows[Math.max(0, Math.min(rows() - 1, row))] : 127 - Math.max(0, Math.min(127, row));
    }

    private int keyRow(int key) {
        if (!drums()) return 127 - key;
        for (int i = 0; i < drumRows.length; i++) if (drumRows[i] == key) return i;
        return -1;
    }

    /** Cursor de reprodução; a tela vira a página quando ele sai da área visível (se você não está mexendo). */
    void setPlayhead(double ph, boolean follow) {
        playhead = ph;
        if (!follow || ph < 0 || mode != NONE || project == null || pxPerTick <= 0) return;
        float x = tx(ph);
        if (x < gridL() || x > getWidth() - 4 * dp) {
            int bar = project.barTicks();
            scrollX = (float) (Math.floor(ph / bar) * bar);
            clampScroll();
        }
    }

    private static boolean black(int key) {
        int pc = key % 12;
        return pc == 1 || pc == 3 || pc == 6 || pc == 8 || pc == 10;
    }

    // ───────────────────────── geometria ─────────────────────────

    private float gridL() { return keyW; }
    private float gridT() { return rulerH; }
    private float gridB() { return getHeight() - velH; }

    private float tx(double tick) { return gridL() + (float) ((tick - scrollX) * pxPerTick); }
    private int xt(float x) { return (int) Math.floor((x - gridL()) / pxPerTick + scrollX); }
    private float ry(int row) { return gridT() + (row - scrollY) * rowH; }
    private int yr(float y) { return (int) Math.floor((y - gridT()) / rowH + scrollY); }

    private int patTicks() {
        return project.bars() * project.barTicks();
    }

    private void fit() {
        if (getWidth() == 0 || project == null) return;
        int span = Math.min(patTicks(), project.barTicks() * 4);
        pxPerTick = (getWidth() - keyW) / (float) span;
        rowH = (drums() ? 30 : 22) * dp;
        scrollX = 0;
        int lo = 127, hi = 0;
        for (int[] n : notes()) {
            int row = keyRow(n[2]);
            if (row < 0) continue;
            lo = Math.min(lo, row);
            hi = Math.max(hi, row);
        }
        if (drums()) scrollY = 0;
        else if (lo <= hi) scrollY = (lo + hi) / 2f - visibleRows() / 2f;
        else scrollY = keyRow(64) - visibleRows() / 2f;
        clampScroll();
        fitted = true;
    }

    private float visibleRows() {
        return (gridB() - gridT()) / rowH;
    }

    private void clampScroll() {
        float maxX = Math.max(0, patTicks() + project.barTicks() - (getWidth() - keyW) / pxPerTick);
        scrollX = Math.max(0, Math.min(maxX, scrollX));
        scrollY = Math.max(0, Math.min(Math.max(0, rows() - visibleRows()), scrollY));
    }

    @Override protected void onSizeChanged(int w, int h, int ow, int oh) {
        if (project == null) return;
        if (!fitted) fit();
        else clampScroll();
    }

    private int snapFloor(int t) {
        return Math.max(0, (int) Math.floor(t / (double) snap) * snap);
    }

    private int snapRound(int t) {
        return (int) Math.round(t / (double) snap) * snap;
    }

    private int[] noteAt(float x, float y) {
        int row = yr(y), tick = xt(x);
        List<int[]> ns = notes();
        for (int i = ns.size() - 1; i >= 0; i--) {
            int[] n = ns.get(i);
            if (keyRow(n[2]) == row && tick >= n[0] && tick < n[0] + n[1]) return n;
        }
        return null;
    }

    // ───────────────────────── operações de edição (barra do Studio) ─────────────────────────

    int selectedCount() {
        return selected.size();
    }

    private List<int[]> targets() {
        if (selected.isEmpty()) return new ArrayList<>(notes());
        ArrayList<int[]> out = new ArrayList<>();
        for (int[] n : notes()) if (selected.contains(n)) out.add(n);
        return out;
    }

    void selectAll() {
        selected.clear();
        selected.addAll(notes());
        changed(false);
    }

    void clearSelection() {
        selected.clear();
        changed(false);
    }

    boolean copy() {
        List<int[]> src = selected.isEmpty() ? notes() : targets();
        if (src.isEmpty()) return false;
        int min = Integer.MAX_VALUE, max = 0;
        for (int[] n : src) { min = Math.min(min, n[0]); max = Math.max(max, n[0] + n[1]); }
        min = (min / snap) * snap;
        clipboard.clear();
        for (int[] n : src) clipboard.add(new int[]{n[0] - min, n[1], n[2], n[3]});
        clipSpan = Math.max(snap, (int) Math.ceil((max - min) / (double) snap) * snap);
        return true;
    }

    boolean hasClipboard() {
        return !clipboard.isEmpty();
    }

    /** Cola no cursor de reprodução (ou no começo da tela) e deixa o que colou selecionado. */
    void paste() {
        if (clipboard.isEmpty()) return;
        int at = playhead > 0 ? snapFloor((int) playhead) : snapFloor((int) Math.max(0, scrollX));
        pasteAt(at);
    }

    private void pasteAt(int at) {
        listener.beforeEdit();
        selected.clear();
        for (int[] c : clipboard) {
            int start = at + c[0];
            if (start >= patTicks()) continue;
            int[] n = {start, Math.max(1, Math.min(c[1], patTicks() - start)), c[2], c[3]};
            notes().add(n);
            selected.add(n);
        }
        Project.sort(notes());
        changed(true);
    }

    /** Duplica a seleção (ou o canal todo) logo depois do fim dela. */
    void duplicate() {
        if (!copy()) return;
        int min = Integer.MAX_VALUE;
        for (int[] n : targets()) min = Math.min(min, n[0]);
        pasteAt((min / snap) * snap + clipSpan);
    }

    void deleteSelection() {
        if (selected.isEmpty()) return;
        listener.beforeEdit();
        notes().removeIf(selected::contains);
        selected.clear();
        changed(true);
    }

    void quantize() {
        List<int[]> ts = targets();
        if (ts.isEmpty()) return;
        listener.beforeEdit();
        for (int[] n : ts) n[0] = Math.max(0, snapRound(n[0]));
        Project.sort(notes());
        changed(true);
    }

    void transpose(int semis) {
        List<int[]> ts = targets();
        if (ts.isEmpty() || drums()) return;
        listener.beforeEdit();
        for (int[] n : ts) n[2] = Math.max(0, Math.min(127, n[2] + semis));
        changed(true);
    }

    private void changed(boolean edit) {
        if (edit) listener.edited();
        listener.selectionChanged(selected.size());
        invalidate();
    }

    // ───────────────────────── toque ─────────────────────────

    private void startEdit() {
        if (!editStarted) {
            editStarted = true;
            listener.beforeEdit();
        }
    }

    private void previewOn(int key) {
        if (previewKey >= 0) listener.preview(previewKey, false);
        previewKey = key;
        listener.preview(key, true);
    }

    private void previewOff() {
        if (previewKey >= 0) listener.preview(previewKey, false);
        previewKey = -1;
    }

    private void tapPreview(int key) {
        previewOn(key);
        postDelayed(this::previewOff, 260);
    }

    @Override public boolean onTouchEvent(MotionEvent e) {
        if (project == null) return false;
        float x = e.getX(), y = e.getY();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = lastX = x;
                downY = lastY = y;
                editStarted = false;
                drag = null;
                if (y > gridB()) {
                    mode = VEL;
                    startEdit();
                    editVel(x, y);
                } else if (y < gridT()) {
                    mode = RULER;
                    listener.seek(Math.max(0, Math.min(project.loopTicks() - 1, snapFloor(xt(x)))));
                } else if (x < gridL()) {
                    mode = KEYS;
                    previewOn(rowKey(yr(y)));
                } else {
                    int[] n = noteAt(x, y);
                    if (selectTool) {
                        if (n != null) { drag = n; mode = PENDING_GROUP; }
                        else { mode = PENDING_RECT; rectX0 = rectX1 = x; rectY0 = rectY1 = y; }
                    } else if (n != null) {
                        drag = n;
                        origStart = n[0];
                        origLen = n[1];
                        origKey = n[2];
                        float right = tx(n[0] + n[1]);
                        mode = x > right - Math.max(14 * dp, (right - tx(n[0])) * 0.3f) ? PENDING_RESIZE : PENDING_NOTE;
                    } else mode = PENDING_EMPTY;
                }
                break;

            case MotionEvent.ACTION_POINTER_DOWN:
                if (e.getPointerCount() == 2) {
                    cancelDrag();
                    previewOff();
                    mode = PINCH;
                    pinchSx = Math.max(40 * dp, Math.abs(e.getX(0) - e.getX(1)));
                    pinchSy = Math.max(40 * dp, Math.abs(e.getY(0) - e.getY(1)));
                    pinchFx = (e.getX(0) + e.getX(1)) / 2;
                    pinchFy = (e.getY(0) + e.getY(1)) / 2;
                    pinchPpt = pxPerTick;
                    pinchRowH = rowH;
                    pinchScrollX = scrollX;
                    pinchScrollY = scrollY;
                }
                break;

            case MotionEvent.ACTION_MOVE:
                onMove(e, x, y);
                break;

            case MotionEvent.ACTION_UP:
                onUp(x, y);
                mode = NONE;
                break;

            case MotionEvent.ACTION_CANCEL:
                cancelDrag();
                previewOff();
                mode = NONE;
                break;
        }
        invalidate();
        return true;
    }

    /** Desfaz um arraste em andamento (2º dedo encostou ou o gesto foi cancelado). */
    private void cancelDrag() {
        if ((mode == MOVE || mode == RESIZE) && drag != null) {
            drag[0] = origStart;
            drag[1] = origLen;
            drag[2] = origKey;
        } else if (mode == GROUP) {
            for (int i = 0; i < groupRefs.size(); i++) {
                int[] n = groupRefs.get(i), o = groupOrig.get(i);
                n[0] = o[0];
                n[2] = o[2];
            }
        }
    }

    private void onMove(MotionEvent e, float x, float y) {
        boolean far = Math.hypot(x - downX, y - downY) > slop;
        switch (mode) {
            case PINCH: {
                if (e.getPointerCount() < 2) return;
                float sx = Math.max(40 * dp, Math.abs(e.getX(0) - e.getX(1)));
                float sy = Math.max(40 * dp, Math.abs(e.getY(0) - e.getY(1)));
                float fx = (e.getX(0) + e.getX(1)) / 2, fy = (e.getY(0) + e.getY(1)) / 2;
                float minPpt = (getWidth() - keyW) / (float) (project.barTicks() * 32);
                float maxPpt = 48 * dp / Project.SIXTEENTH;
                double tickAtF = (pinchFx - gridL()) / pinchPpt + pinchScrollX;
                double rowAtF = (pinchFy - gridT()) / pinchRowH + pinchScrollY;
                pxPerTick = Math.max(minPpt, Math.min(maxPpt, pinchPpt * sx / pinchSx));
                rowH = Math.max(12 * dp, Math.min(56 * dp, pinchRowH * sy / pinchSy));
                scrollX = (float) (tickAtF - (fx - gridL()) / pxPerTick);
                scrollY = (float) (rowAtF - (fy - gridT()) / rowH);
                clampScroll();
                break;
            }
            case PENDING_EMPTY:
                if (far) mode = PAN;
                // segue
            case PAN:
                if (mode == PAN) {
                    scrollX -= (x - lastX) / pxPerTick;
                    scrollY -= (y - lastY) / rowH;
                    clampScroll();
                }
                break;
            case PENDING_NOTE:
                if (!far) break;
                mode = MOVE;
                startEdit();
                // segue
            case MOVE: {
                int dt = Math.round((x - downX) / pxPerTick);
                drag[0] = Math.max(0, Math.min(patTicks() - drag[1], snapRound(origStart + dt)));
                int key = rowKey(yr(y));
                if (key != drag[2]) {
                    drag[2] = key;
                    previewOn(key);
                }
                break;
            }
            case PENDING_RESIZE:
                if (!far) break;
                mode = RESIZE;
                startEdit();
                // segue
            case RESIZE: {
                int dt = Math.round((x - downX) / pxPerTick);
                int maxLen = Math.max(1, patTicks() - drag[0]);
                drag[1] = Math.min(maxLen, Math.max(snap, snapRound(origLen + dt)));
                break;
            }
            case PENDING_RECT:
                if (!far) break;
                mode = RECT;
                // segue
            case RECT:
                rectX1 = x;
                rectY1 = y;
                selectRect();
                break;
            case PENDING_GROUP:
                if (!far) break;
                if (!selected.contains(drag)) { selected.clear(); selected.add(drag); }
                mode = GROUP;
                startEdit();
                groupRefs.clear();
                groupOrig.clear();
                for (int[] n : notes()) if (selected.contains(n)) { groupRefs.add(n); groupOrig.add(n.clone()); }
                listener.selectionChanged(selected.size());
                // segue
            case GROUP: {
                int dt = snapRound(Math.round((x - downX) / pxPerTick));
                int dRow = yr(y) - yr(downY);
                int min = Integer.MAX_VALUE, maxEnd = 0;
                for (int[] o : groupOrig) { min = Math.min(min, o[0]); maxEnd = Math.max(maxEnd, o[0] + o[1]); }
                dt = Math.max(dt, -min); // não deixa nada ir para antes do início
                dt = Math.min(dt, patTicks() - maxEnd); // nem passar do fim do padrão
                dt = Math.max(dt, -min);
                for (int i = 0; i < groupRefs.size(); i++) {
                    int[] n = groupRefs.get(i), o = groupOrig.get(i);
                    n[0] = o[0] + dt;
                    int row = keyRow(o[2]);
                    if (row >= 0) n[2] = rowKey(row + dRow);
                }
                break;
            }
            case VEL:
                editVel(x, y);
                break;
            case KEYS: {
                int key = rowKey(yr(y));
                if (key != previewKey) previewOn(key);
                break;
            }
        }
        lastX = x;
        lastY = y;
    }

    private void selectRect() {
        float l = Math.min(rectX0, rectX1), rr = Math.max(rectX0, rectX1);
        float t = Math.min(rectY0, rectY1), b = Math.max(rectY0, rectY1);
        int t0 = xt(l), t1 = xt(rr), r0 = yr(t), r1 = yr(b);
        selected.clear();
        for (int[] n : notes()) {
            int row = keyRow(n[2]);
            if (row >= r0 && row <= r1 && n[0] < t1 && n[0] + n[1] > t0) selected.add(n);
        }
        listener.selectionChanged(selected.size());
    }

    private void onUp(float x, float y) {
        List<int[]> ns = notes();
        switch (mode) {
            case PENDING_EMPTY: {
                int tick = snapFloor(xt(x));
                if (tick >= patTicks()) break;
                int key = rowKey(yr(y));
                listener.beforeEdit();
                int len = Math.max(1, Math.min(drums() ? snap : lastLen, patTicks() - tick));
                ns.add(new int[]{tick, len, key, 100});
                Project.sort(ns);
                tapPreview(key);
                listener.edited();
                break;
            }
            case PENDING_NOTE:
            case PENDING_RESIZE:
                listener.beforeEdit();
                ns.remove(drag);
                selected.remove(drag);
                listener.edited();
                break;
            case MOVE:
            case RESIZE:
                previewOff();
                if (!drums()) lastLen = drag[1];
                Project.sort(ns);
                listener.edited();
                break;
            case PENDING_RECT: // toque no vazio com a seleção: limpa
                selected.clear();
                listener.selectionChanged(0);
                break;
            case PENDING_GROUP: // toque numa nota: marca/desmarca
                if (!selected.remove(drag)) selected.add(drag);
                tapPreview(drag[2]);
                listener.selectionChanged(selected.size());
                break;
            case GROUP:
                Project.sort(ns);
                listener.edited();
                break;
            case VEL:
                listener.edited();
                break;
            case KEYS:
                previewOff();
                break;
        }
        drag = null;
    }

    private void editVel(float x, float y) {
        int v = Math.max(1, Math.min(127, Math.round((getHeight() - 6 * dp - y) / (velH - 12 * dp) * 127)));
        float tol = 10 * dp;
        boolean any = false;
        for (int[] n : notes()) {
            if (!selected.isEmpty() && !selected.contains(n)) continue;
            if (Math.abs(tx(n[0]) - x) <= tol) {
                n[3] = v;
                any = true;
            }
        }
        if (any) invalidate();
    }

    // ───────────────────────── desenho ─────────────────────────

    @Override protected void onDraw(Canvas cv) {
        if (project == null) return;
        int w = getWidth(), h = getHeight();
        float gl = gridL(), gt = gridT(), gb = gridB();
        Project.Track t = tr();
        cv.drawColor(0xFF1A1511);

        int firstRow = Math.max(0, (int) Math.floor(scrollY));
        int lastRow = Math.min(rows() - 1, (int) Math.ceil(scrollY + visibleRows()));
        cv.save();
        cv.clipRect(gl, gt, w, gb);
        for (int row = firstRow; row <= lastRow; row++) {
            int key = rowKey(row);
            float y = ry(row);
            fill.setColor(drums() ? (row % 2 == 0 ? 0xFF221B16 : 0xFF1D1713) : (black(key) ? 0xFF1A1410 : 0xFF241D17));
            cv.drawRect(gl, y, w, y + rowH, fill);
            if (!drums() && key % 12 == 0) {
                line.setColor(0xFF3A2F26);
                cv.drawLine(gl, y + rowH, w, y + rowH, line);
            }
        }

        int bar = project.barTicks();
        int t0 = Math.max(0, xt(gl)), t1 = xt(w) + 1;
        int sub = Project.SIXTEENTH * pxSpacingFactor();
        for (int tk = (t0 / sub) * sub; tk <= t1; tk += sub) {
            float x = tx(tk);
            if (tk % bar == 0) { line.setColor(0xFF5A4A3B); line.setStrokeWidth(2 * dp); }
            else if (tk % Project.PPQ == 0) { line.setColor(0xFF3A2F26); line.setStrokeWidth(1.2f * dp); }
            else { line.setColor(0xFF2A221C); line.setStrokeWidth(1); }
            cv.drawLine(x, gt, x, gb, line);
        }
        line.setStrokeWidth(1);

        // notas-fantasma dos outros canais melódicos (mesmo padrão)
        if (!drums()) {
            fill.setColor(0x33E9DCC4);
            for (int i = 0; i < project.tracks.size(); i++) {
                if (i == track || project.tracks.get(i).isDrums() || project.tracks.get(i).audio) continue;
                for (int[] n : project.notes(i)) {
                    float x0 = tx(n[0]), x1 = tx(n[0] + n[1]);
                    if (x1 < gl || x0 > w) continue;
                    float y = ry(keyRow(n[2]));
                    cv.drawRect(x0, y + rowH * 0.35f, x1, y + rowH * 0.65f, fill);
                }
            }
        }

        float rad = 4 * dp;
        for (int[] n : notes()) {
            int row = keyRow(n[2]);
            if (row < firstRow - 1 || row > lastRow + 1 || row < 0) continue;
            float x0 = tx(n[0]), x1 = tx(n[0] + n[1]);
            if (x1 < gl || x0 > w) continue;
            float y = ry(row);
            r.set(x0 + 1, y + 1.5f, Math.max(x0 + 6 * dp, x1 - 1), y + rowH - 1.5f);
            fill.setColor(t.color);
            fill.setAlpha(110 + n[3] * 145 / 127);
            cv.drawRoundRect(r, rad, rad, fill);
            if (n == drag || selected.contains(n)) {
                line.setColor(0xFFFFFFFF);
                line.setStyle(Paint.Style.STROKE);
                line.setStrokeWidth(2 * dp);
                cv.drawRoundRect(r, rad, rad, line);
                line.setStyle(Paint.Style.FILL);
                line.setStrokeWidth(1);
            }
            fill.setColor(0x55000000);
            if (r.width() > 18 * dp) cv.drawRect(r.right - 5 * dp, r.top + 4 * dp, r.right - 3 * dp, r.bottom - 4 * dp, fill);
        }

        float xl = tx(patTicks());
        if (xl < w) {
            fill.setColor(0xAA0E0B09);
            cv.drawRect(Math.max(gl, xl), gt, w, gb, fill);
        }
        if (mode == RECT) {
            fill.setColor(0x22FFFFFF);
            float l = Math.min(rectX0, rectX1), rr = Math.max(rectX0, rectX1);
            float tp = Math.min(rectY0, rectY1), bt = Math.max(rectY0, rectY1);
            cv.drawRect(l, tp, rr, bt, fill);
            cv.drawRect(l, tp, rr, bt, dash);
        }
        cv.restore();

        drawKeys(cv, firstRow, lastRow);
        drawRuler(cv, t0, t1, bar);
        drawVelocity(cv, t);

        if (playhead >= 0) {
            float x = tx(playhead);
            if (x >= gl && x <= w) {
                fill.setColor(Views.ACCENT);
                cv.drawRect(x - 1 * dp, 0, x + 1 * dp, h, fill);
            }
        }
    }

    /** Quantas semicolcheias por linha de grade, conforme o zoom (não deixa a grade virar borrão). */
    private int pxSpacingFactor() {
        float px = Project.SIXTEENTH * pxPerTick;
        if (px >= 8 * dp) return 1;
        if (px * 4 >= 8 * dp) return 4;
        return 16;
    }

    private void drawKeys(Canvas cv, int firstRow, int lastRow) {
        float gt = gridT(), gb = gridB();
        cv.save();
        cv.clipRect(0, gt, keyW, gb);
        fill.setColor(0xFF15110E);
        cv.drawRect(0, gt, keyW, gb, fill);
        text.setTextAlign(Paint.Align.LEFT);
        for (int row = firstRow; row <= lastRow; row++) {
            int key = rowKey(row);
            float y = ry(row);
            boolean on = key == previewKey;
            if (drums()) {
                fill.setColor(on ? Views.ACCENT : (row % 2 == 0 ? 0xFF2D241D : 0xFF282019));
                cv.drawRect(0, y + 0.5f, keyW - 2 * dp, y + rowH - 0.5f, fill);
                text.setColor(on ? Views.ON_ACCENT : Views.TEXT);
                text.setTextSize(Math.min(11 * dp, rowH * 0.42f));
                String name = Instruments.drumName(key);
                int fit = text.breakText(name, true, keyW - 10 * dp, null); // corta pela largura, não por letras
                cv.drawText(name, 0, fit, 6 * dp, y + rowH / 2 + text.getTextSize() * 0.35f, text);
            } else {
                boolean b = black(key);
                fill.setColor(on ? Views.ACCENT : (b ? 0xFF1E1813 : 0xFFEDE3D3));
                cv.drawRect(0, y + 0.5f, b ? keyW * 0.62f : keyW - 2 * dp, y + rowH - 0.5f, fill);
                if (key % 12 == 0 && rowH >= 11 * dp) {
                    text.setColor(on ? Views.ON_ACCENT : 0xFF7A6855);
                    text.setTextSize(Math.min(11 * dp, rowH * 0.6f));
                    text.setTextAlign(Paint.Align.RIGHT);
                    cv.drawText("C" + (key / 12 - 1), keyW - 7 * dp, y + rowH / 2 + text.getTextSize() * 0.35f, text);
                    text.setTextAlign(Paint.Align.LEFT);
                }
            }
        }
        cv.restore();
    }

    private void drawRuler(Canvas cv, int t0, int t1, int bar) {
        int w = getWidth();
        fill.setColor(0xFF15110E);
        cv.drawRect(0, 0, w, gridT(), fill);
        text.setTextSize(11 * dp);
        text.setTextAlign(Paint.Align.LEFT);
        cv.save();
        cv.clipRect(gridL(), 0, w, gridT());
        for (int tk = (t0 / bar) * bar; tk <= t1; tk += bar) {
            float x = tx(tk);
            text.setColor(tk < patTicks() ? Views.TEXT : 0xFF5A4A3B);
            cv.drawText(String.valueOf(tk / bar + 1), x + 5 * dp, gridT() - 8 * dp, text);
            line.setColor(0xFF5A4A3B);
            cv.drawLine(x, gridT() * 0.45f, x, gridT(), line);
        }
        cv.restore();
        text.setColor(Views.MUTED);
        text.setTextSize(10 * dp);
        cv.drawText(drums() ? "PEÇA" : "NOTA", 8 * dp, gridT() - 9 * dp, text);
    }

    private void drawVelocity(Canvas cv, Project.Track t) {
        int w = getWidth(), h = getHeight();
        float top = gridB();
        fill.setColor(0xFF15110E);
        cv.drawRect(0, top, w, h, fill);
        line.setColor(0xFF2A221C);
        cv.drawLine(0, top, w, top, line);
        text.setColor(Views.MUTED);
        text.setTextSize(10 * dp);
        text.setTextAlign(Paint.Align.LEFT);
        cv.drawText("VELOCITY", 8 * dp, top + 18 * dp, text);
        cv.save();
        cv.clipRect(gridL(), top, w, h);
        float base = h - 6 * dp, span = velH - 12 * dp;
        for (int[] n : notes()) {
            float x = tx(n[0]);
            if (x < gridL() - 4 * dp || x > w) continue;
            float yv = base - span * n[3] / 127f;
            fill.setColor(selected.isEmpty() || selected.contains(n) ? t.color : 0xFF4A3E33);
            fill.setAlpha(200);
            cv.drawRect(x, yv, x + 3 * dp, base, fill);
            cv.drawCircle(x + 1.5f * dp, yv, 3.5f * dp, fill);
        }
        cv.restore();
    }
}
