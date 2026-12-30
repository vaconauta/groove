package com.bruno.groove;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** DJ: 2 decks estilo CDJ + mixer + pads + efeitos XY + sampler + biblioteca + gravar o set. */
public final class DjActivity extends Activity implements DjWave.Detail.Listener, DjWave.Overview.Listener, StemService.Listener {
    static final float[] RANGES = {0.08f, 0.16f, 0.5f};

    final Handler ui = new Handler(Looper.getMainLooper());
    Ui u;
    SharedPreferences prefs;
    final DjWave.Deck[] decks = {new DjWave.Deck(0), new DjWave.Deck(1)};
    final DeckUi[] dui = new DeckUi[2];
    private final double[] st = new double[24];

    /** Retrato da grade para o Desfazer dos ajustes de BPM/fase. */
    private static final class GridSnap {
        final float bpm;
        final double first;
        final int down;
        final double[] beats;

        GridSnap(TrackStore.Info i) {
            bpm = i.bpm;
            first = i.firstBeat;
            down = i.downIdx;
            beats = i.beats == null ? null : i.beats.clone();
        }

        void apply(TrackStore.Info i) {
            i.bpm = bpm;
            i.firstBeat = first;
            i.downIdx = down;
            i.beats = beats == null ? null : beats.clone();
        }
    }

    private final java.util.ArrayDeque<GridSnap>[] gridUndo = new java.util.ArrayDeque[]{new java.util.ArrayDeque<>(), new java.util.ArrayDeque<>()};
    private final GridSnap[] gridPrev = new GridSnap[2];
    DjPads pads;
    DjLibrary library;
    Midi midi;
    private FrameLayout centerSwap, overlay;
    private DjWave.Phase phaseView;
    private LinearLayout mixerView;
    View fxView;
    private TextView tabMixer, tabFx, tabAuto, tabCreate, recBtn, statusText, autoStatus, autoDjBtn;
    private View autoView, createView;
    AutoMix auto;
    BeatLab beatLab;
    private DjViews.Knob[][] knobs = new DjViews.Knob[2][5];
    private DjViews.Fader[] faders = new DjViews.Fader[2];
    private DjViews.Fader xfader;
    private TextView[] cueBtns = new TextView[2];
    private boolean ready, recording;
    private long recStart;
    int samplerMask;
    boolean quantize = true;

    /** Peças da tela de um deck. */
    final class DeckUi {
        final int d;
        TextView title, meta, play, cue, sync, key, slip, view, loopBtn, rangeBtn, pitchLabel;
        DjWave.Detail detail;
        DjWave.Overview overview;
        DjViews.Jog jog;
        DjViews.Fader tempo;
        DjViews.Pads padGrid;
        FrameLayout body;
        View jogBody, padBody;
        LinearLayout padTabs;
        int padMode, rangeIdx, lastFlags = -1, loopBeats = 4;
        boolean showPads;
        long tempoTouched;

        DeckUi(int d) {
            this.d = d;
        }
    }

    // ───────────────────────── ciclo de vida ─────────────────────────

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        u = new Ui(this);
        prefs = getSharedPreferences("dj", MODE_PRIVATE);
        quantize = prefs.getBoolean("quantize", true);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Views.BG);
        getWindow().setNavigationBarColor(Views.BG);
        pads = new DjPads(this);
        auto = new AutoMix(this);
        beatLab = new BeatLab(this);
        auto.recipe = prefs.getInt("recipe", AutoMix.SUAVE);
        library = new DjLibrary(this);
        midi = new Midi(this);
        midi.sink = this::midiAction;
        midi.status = s -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Views.BG);
        LinearLayout col = u.col();
        root.addView(col);
        col.addView(buildTop(), new LinearLayout.LayoutParams(-1, u.dp(40)));
        for (int d = 0; d < 2; d++) dui[d] = new DeckUi(d);
        for (int d = 0; d < 2; d++) {
            dui[d].detail = new DjWave.Detail(this, decks[d]);
            dui[d].detail.listener = this;
            dui[d].detail.top = d == 0;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, u.dp(44));
            lp.setMargins(u.dp(6), 0, u.dp(6), 0);
            col.addView(dui[d].detail, lp);
            if (d == 0) {
                phaseView = new DjWave.Phase(this, decks[0], decks[1]);
                LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(-1, u.dp(26));
                plp.setMargins(u.dp(6), 0, u.dp(6), 0);
                col.addView(phaseView, plp);
            }
        }
        LinearLayout body = u.row();
        body.setGravity(Gravity.TOP);
        body.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(4));
        body.addView(buildDeck(0), new LinearLayout.LayoutParams(0, -1, 1f));
        centerSwap = new FrameLayout(this);
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(u.dp(222), -1);
        clp.setMargins(u.dp(6), 0, u.dp(6), 0);
        body.addView(buildCenter(), clp);
        body.addView(buildDeck(1), new LinearLayout.LayoutParams(0, -1, 1f));
        col.addView(body, new LinearLayout.LayoutParams(-1, 0, 1f));

        overlay = new FrameLayout(this);
        overlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(-1, -1);
        olp.topMargin = u.dp(40);
        root.addView(overlay, olp);
        setContentView(root);
        immersive();

        statusText.setText("Afinando…");
        Bank.ensure(this, err -> {
            if (err != null) { statusText.setText(err); return; }
            ready = true;
            statusText.setText("");
            Native.dj(Native.D_QUANTIZE, 0, quantize ? 1 : 0);
            applySettings();
            pads.initSampler();
            ui.post(frame);
            if (getIntent().hasExtra("djtest")) selfTest();
        });
        if (!MusicLibrary.hasPermission(this)) MusicLibrary.requestPermission(this);
    }

    /** Teste pelo adb: carrega no deck A, toca (key lock / andamento opcionais) e registra falhas de áudio no log. */
    private void selfTest() {
        String f = getIntent().getStringExtra("djtest").toLowerCase(Locale.ROOT);
        boolean kl = getIntent().getBooleanExtra("kl", false), beat = getIntent().getBooleanExtra("beat", false);
        float tempo = getIntent().getFloatExtra("tempo", 1f);
        new Thread(() -> {
            MusicLibrary.Song pick = null;
            for (MusicLibrary.Song s : MusicLibrary.all(this, false))
                if (s.durationMs > 60_000 && s.display().toLowerCase(Locale.ROOT).contains(f)) { pick = s; break; }
            MusicLibrary.Song song = pick;
            if (song == null) { android.util.Log.i("GrooveTest", "música não encontrada"); return; }
            ui.post(() -> doLoad(0, song));
            for (int i = 0; i < 100 && !decks[0].loaded(); i++) try { Thread.sleep(100); } catch (InterruptedException ignored) {}
            String f2 = getIntent().getStringExtra("djtest2");
            if (f2 != null) { // 2ª música no deck B (para testar o remix voz A + base B)
                MusicLibrary.Song p2 = null;
                for (MusicLibrary.Song s : MusicLibrary.all(this, false))
                    if (s.durationMs > 60_000 && s.display().toLowerCase(Locale.ROOT).contains(f2.toLowerCase(Locale.ROOT))) { p2 = s; break; }
                MusicLibrary.Song s2 = p2;
                if (s2 != null) {
                    ui.post(() -> doLoad(1, s2));
                    for (int i = 0; i < 100 && !decks[1].loaded(); i++) try { Thread.sleep(100); } catch (InterruptedException ignored) {}
                }
            }
            if (getIntent().getBooleanExtra("mash", false)) {
                for (int i = 0; i < 1; i++) {
                    String[] err = {"?"};
                    java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
                    ui.post(() -> { showCenter(2); err[0] = auto.mashup(0); l.countDown(); });
                    try { l.await(); } catch (InterruptedException ignored) {}
                    android.util.Log.i("GrooveTest", "mashup: " + (err[0] == null ? "OK " + auto.status : err[0]));
                    if (err[0] == null) break;
                    try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                }
                for (int i = 0; i < 180 && !auto.mashOn; i++) {
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                    if (i % 5 == 0) android.util.Log.i("GrooveTest", "esperando: " + auto.status);
                }
                int secs = getIntent().getIntExtra("secs", 120);
                boolean rec = getIntent().getBooleanExtra("rec", false);
                if (rec) ui.post(this::startRec);
                for (int i = 0; i < secs / 2; i++) {
                    try { Thread.sleep(2000); } catch (InterruptedException ignored) {}
                    android.util.Log.i("GrooveTest", "t=" + (i + 1) * 2 + "s " + measureRemix() + " · " + auto.status);
                }
                if (rec) {
                    java.util.concurrent.CountDownLatch l2 = new java.util.concurrent.CountDownLatch(1);
                    ui.post(() -> { Native.recStop(); recording = false; l2.countDown(); });
                    try { l2.await(); Thread.sleep(500); } catch (InterruptedException ignored) {}
                    java.io.File out = new java.io.File(getExternalFilesDir(null), "export/remix.wav");
                    //noinspection ResultOfMethodCallIgnored
                    out.getParentFile().mkdirs();
                    try (java.io.InputStream in = new java.io.FileInputStream(recFile()); java.io.OutputStream o = new java.io.FileOutputStream(out)) {
                        byte[] buf = new byte[1 << 16];
                        int n;
                        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                    } catch (java.io.IOException e) {
                        android.util.Log.i("GrooveTest", "gravação: " + e);
                    }
                    android.util.Log.i("GrooveTest", "gravação salva em " + out);
                }
                android.util.Log.i("GrooveTest", "fim do teste");
                return;
            }
            ui.post(() -> {
                Native.djd(Native.D_TEMPO, 0, tempo);
                Native.dj(Native.D_KEYLOCK, 0, kl ? 1 : 0);
                Native.dj(Native.D_PLAY, 0, 1);
                if (beat) { showCenter(3); beatLab.voiceRemix(0); }
                android.util.Log.i("GrooveTest", "tocando " + song.display() + " kl=" + kl + " tempo=" + tempo + " beat=" + beat);
            });
            for (int i = 0; i < 12; i++) {
                try { Thread.sleep(5000); } catch (InterruptedException ignored) {}
                android.util.Log.i("GrooveTest", "t=" + (i + 1) * 5 + "s " + Native.status() + " · stems " + StemService.stage + " · " + beatLab.status.replace((char) 10, ' '));
            }
        }).start();
    }

    /**
     * Medição do remix (voz em A, base em B) no último compasso: erro de fase (ms), compasso alinhado,
     * consonância das notas da voz com a harmonia da base (0..1) e voz/base em dB.
     */
    private String measureRemix() {
        DjWave.Deck V = decks[0], B = decks[1];
        if (!V.loaded() || !B.loaded() || !V.playing() || !B.playing() || V.stems == null) return "(voz parada)";
        double vph = V.beat(V.pos), bph = B.beat(B.pos);
        double d = vph - bph;
        double frac = d - Math.floor(d + 0.5);
        double ms = frac * 60000.0 / Math.max(1, B.effBpm);
        int barOff = (int) Math.floorMod(Math.round(d), 4);
        double[] rv = {Math.max(0, BeatGrid.posAt(V.info, vph - 4)), V.pos};
        double[] rb = {Math.max(0, BeatGrid.posAt(B.info, bph - 4)), B.pos};
        int ksV = Math.round(prefs.getFloat("keyshift0", 0)), ksB = Math.round(prefs.getFloat("keyshift1", 0));
        float[] cv = Harmony.chroma(V.stems[3], rv, V.srcRate());
        float[] cb;
        if (B.stems != null) {
            float[] b1 = Harmony.chroma(B.stems[1], rb, B.srcRate()), b2 = Harmony.chroma(B.stems[2], rb, B.srcRate());
            cb = new float[12];
            for (int k = 0; k < 12; k++) cb[k] = 1.2f * b1[k] + b2[k];
        } else cb = Harmony.chroma(B.handle, rb, B.srcRate());
        float[] v12 = new float[12], b12 = new float[12];
        for (int k = 0; k < 12; k++) {
            v12[Math.floorMod(k + ksV, 12)] = cv[k];
            b12[Math.floorMod(k + ksB, 12)] = cb[k];
        }
        double dot = 0, nv = 0, nb = 0;
        for (int k = 0; k < 12; k++) { dot += v12[k] * b12[k]; nv += v12[k] * v12[k]; nb += b12[k] * b12[k]; }
        double cons = nv > 0 && nb > 0 ? dot / Math.sqrt(nv * nb) : 0;
        int[] local = Harmony.bestShift(v12, b12);
        float ev = Harmony.energy(V.stems[3], rv, V.srcRate())[0], eb = Harmony.energy(B.handle, rb, B.srcRate())[0];
        double db = 20 * Math.log10((ev + 1e-6) / (eb + 1e-6));
        return String.format(Locale.ROOT, "fase %+.0f ms · compasso %s · consonância %.2f (melhor aqui %+d) · voz/base %+.1f dB · %s",
                ms, barOff == 0 ? "ok" : "+" + barOff + " tempos", cons, local[0], db, Native.status());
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

    @Override protected void onStart() {
        super.onStart();
        Bank.acquire();
        StemService.listener = this;
    }

    @Override protected void onResume() {
        super.onResume();
        immersive();
    }

    @Override protected void onStop() {
        if (StemService.listener == this) StemService.listener = null;
        Bank.release();
        super.onStop();
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        if (recording) stopRec(false);
        midi.close();
        if (isFinishing() && Native.loaded) {
            for (int d = 0; d < 2; d++) {
                Native.dj(Native.D_PLAY, d, 0);
                Native.dj(Native.D_EJECT, d);
            }
            Native.dj(Native.M_FX_OFF, 0);
            Native.dj(Native.M_FX_OFF, 1);
            Native.dj(Native.M_FX_OFF, 2);
            Native.dj(Native.M_SPLIT, 0, 0);
            for (DjWave.Deck dk : decks) releaseHandles(dk);
        }
        super.onDestroy();
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == MusicLibrary.REQ_AUDIO && MusicLibrary.hasPermission(this)) library.reload();
    }

    @Override public void onBackPressed() {
        if (overlay.getVisibility() == View.VISIBLE) { hideOverlay(); return; }
        super.onBackPressed();
    }

    @Override public void stemsChanged() {
        String k = StemService.runningKey;
        statusText.setText(k != null ? StemService.stage : (StemService.lastError != null ? "Stems: " + StemService.lastError : ""));
        // stems novos de uma música que está num deck: liga sem parar a música
        String lk = StemService.liveKey;
        for (DjWave.Deck dk : decks) {
            if (dk.song == null) continue;
            String key = dk.song.key();
            if (dk.stems == null && key.equals(lk)) attachLive(dk);
            else if (dk.stems == null && TrackStore.hasStems(this, key) && !key.equals(k)) attachStems(dk);
            else if (dk.liveStems && !key.equals(lk)) {
                if (key.equals(StemService.liveFailedKey)) detachStems(dk); // falhou: volta à mistura
                else if (TrackStore.hasStems(this, key)) dk.liveStems = false; // os buffers parciais ficaram completos
            }
        }
        pads.refresh();
        library.refreshList();
    }

    // ───────────────────────── barra de cima ─────────────────────────

    private View buildTop() {
        LinearLayout bar = u.row();
        bar.setPadding(u.dp(6), u.dp(2), u.dp(6), u.dp(2));
        TextView back = u.text("‹", 26, Views.TEXT, true);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> finish());
        bar.addView(back, new LinearLayout.LayoutParams(u.dp(32), -1));
        TextView lib = u.chip("♫  Biblioteca", v -> showLibrary(-1));
        u.setChip(lib, true);
        bar.addView(lib, u.gap(8));
        statusText = u.text("", 12, Views.MUTED, false);
        statusText.setSingleLine(true);
        statusText.setEllipsize(android.text.TextUtils.TruncateAt.END);
        bar.addView(statusText, new LinearLayout.LayoutParams(0, -2, 1f));
        recBtn = u.chip("● Gravar set", v -> { if (recording) stopRec(true); else startRec(); });
        recBtn.setTextColor(Views.CORAL);
        bar.addView(recBtn, u.gap(8));
        bar.addView(u.chip("Ajustes", v -> settings()));
        return bar;
    }

    // ───────────────────────── deck ─────────────────────────

    private View buildDeck(int d) {
        DeckUi k = dui[d];
        LinearLayout col = u.col();
        col.setBackground(u.round(Views.CARD, 14));
        col.setPadding(u.dp(6), u.dp(4), u.dp(6), u.dp(6));

        LinearLayout head = u.row();
        k.title = u.text(d == 0 ? "A · toque para carregar" : "B · toque para carregar", 13, Views.TEXT, true);
        k.title.setSingleLine(true);
        k.title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        k.title.setOnClickListener(v -> deckMenu(v, d));
        head.addView(k.title, new LinearLayout.LayoutParams(0, -2, 1f));
        k.meta = u.text("", 12, Views.MUTED, true);
        k.meta.setSingleLine(true);
        k.meta.setGravity(Gravity.END);
        k.meta.setOnClickListener(v -> deckMenu(v, d));
        head.addView(k.meta, new LinearLayout.LayoutParams(u.dp(150), -2));
        col.addView(head);

        k.overview = new DjWave.Overview(this, decks[d]);
        k.overview.listener = this;
        LinearLayout.LayoutParams olp = new LinearLayout.LayoutParams(-1, u.dp(14));
        olp.setMargins(0, u.dp(3), 0, u.dp(3));
        col.addView(k.overview, olp);

        k.body = new FrameLayout(this);
        k.jogBody = buildJogBody(d);
        k.padBody = buildPadBody(d);
        k.body.addView(k.jogBody);
        k.body.addView(k.padBody);
        k.padBody.setVisibility(View.GONE);
        col.addView(k.body, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout tr = u.row();
        tr.setPadding(0, u.dp(4), 0, 0);
        k.cue = deckBtn("CUE", 0xFFF0A23B);
        k.cue.setOnTouchListener((v, e) -> {
            int a = e.getActionMasked();
            if (a == android.view.MotionEvent.ACTION_DOWN) { Native.dj(Native.D_CUE, d, 1); v.setPressed(true); }
            else if (a == android.view.MotionEvent.ACTION_UP || a == android.view.MotionEvent.ACTION_CANCEL) { Native.dj(Native.D_CUE, d, 0); v.setPressed(false); }
            return true;
        });
        k.play = deckBtn("▶ ❚❚", 0xFF6FC2A4);
        k.play.setOnClickListener(v -> Native.dj(Native.D_PLAY, d, decks[d].playing() ? 0 : 1));
        k.sync = deckBtn("SYNC", 0xFF7FA7E8);
        k.sync.setOnClickListener(v -> {
            boolean on = !decks[d].has(Native.F_SYNC);
            DjWave.Deck o = decks[1 - d];
            if (on && (!o.loaded() || o.info.bpm <= 0)) {
                Toast.makeText(this, "Carregue uma música no deck " + (d == 0 ? "B" : "A") + " para sincronizar com ela", Toast.LENGTH_SHORT).show();
                return;
            }
            if (on && (decks[d].info == null || decks[d].info.bpm <= 0)) {
                Toast.makeText(this, "Este deck está sem BPM: use Grade → bater o BPM", Toast.LENGTH_SHORT).show();
                return;
            }
            Native.dj(Native.D_SYNC, d, on ? 1 : 0);
            // como o Master Tempo do CDJ: o sync muda o andamento, nunca o tom da voz
            if (on && prefs.getBoolean("syncKeylock", true)) Native.dj(Native.D_KEYLOCK, d, 1);
        });
        k.sync.setOnLongClickListener(v -> { resetPitch(d, true); return true; });
        k.key = deckBtn("KEY", 0xFFC98BE0);
        k.key.setOnClickListener(v -> Native.dj(Native.D_KEYLOCK, d, decks[d].has(Native.F_KEYLOCK) ? 0 : 1));
        k.key.setOnLongClickListener(v -> { keyShiftDialog(d); return true; });
        k.slip = deckBtn("SLIP", 0xFF66C8D9);
        k.slip.setOnClickListener(v -> Native.dj(Native.D_SLIP, d, decks[d].has(Native.F_SLIP) ? 0 : 1));
        k.view = deckBtn("PADS", 0xFFE07FA0);
        k.view.setOnClickListener(v -> togglePads(d));
        TextView[] all = {k.cue, k.play, k.sync, k.key, k.slip, k.view};
        for (int i = 0; i < all.length; i++) {
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, u.dp(40), i < 2 ? 1.25f : 1f);
            if (i < all.length - 1) lp.rightMargin = u.dp(4);
            tr.addView(all[i], lp);
        }
        col.addView(tr);
        return col;
    }

    private TextView deckBtn(String s, int color) {
        TextView t = u.text(s, 12, Views.TEXT, true);
        t.setGravity(Gravity.CENTER);
        t.setTag(color);
        t.setBackground(u.round(Views.CARD2, 10));
        return t;
    }

    void lightBtn(TextView t, boolean on) {
        int c = (int) t.getTag();
        t.setBackground(u.round(on ? c : Views.CARD2, 10));
        t.setTextColor(on ? Views.ON_ACCENT : Views.TEXT);
    }

    private View buildJogBody(int d) {
        DeckUi k = dui[d];
        k.loopBeats = prefs.getInt("loopBeats", k.loopBeats);
        LinearLayout row = u.row();
        row.setGravity(Gravity.CENTER_VERTICAL);

        // coluna de loop
        LinearLayout lc = u.col();
        k.loopBtn = small("LOOP 4", 0xFF6FC2A4, v -> {
            if (decks[d].has(Native.F_LOOP)) Native.dj(Native.D_LOOP_EXIT, d);
            else Native.dj(Native.D_LOOP_BEATS, d, 0, k.loopBeats, 0, 0);
        });
        k.loopBtn.setOnLongClickListener(v -> { loopLenMenu(v, d); return true; });
        lc.addView(k.loopBtn, smallLp());
        LinearLayout hh = u.row();
        hh.addView(small("½", 0xFF6FC2A4, v -> {
            if (decks[d].has(Native.F_LOOP)) Native.dj(Native.D_LOOP_SCALE, d, 0, 0.5f, 0, 0);
            k.loopBeats = Math.max(1, k.loopBeats / 2); // também ajusta o próximo loop
            prefs.edit().putInt("loopBeats", k.loopBeats).apply();
            paintLoopBtn(d);
        }), new LinearLayout.LayoutParams(0, u.dp(30), 1f));
        View sp = new View(this);
        hh.addView(sp, new LinearLayout.LayoutParams(u.dp(4), 1));
        hh.addView(small("2×", 0xFF6FC2A4, v -> {
            if (decks[d].has(Native.F_LOOP)) Native.dj(Native.D_LOOP_SCALE, d, 0, 2f, 0, 0);
            k.loopBeats = Math.min(32, k.loopBeats * 2);
            prefs.edit().putInt("loopBeats", k.loopBeats).apply();
            paintLoopBtn(d);
        }), new LinearLayout.LayoutParams(0, u.dp(30), 1f));
        lc.addView(hh, smallLp());
        LinearLayout bj = u.row();
        bj.addView(small("◀ 4", 0xFFF0A23B, v -> Native.dj(Native.D_BEATJUMP, d, 0, -4, 0, 0)), new LinearLayout.LayoutParams(0, u.dp(30), 1f));
        bj.addView(new View(this), new LinearLayout.LayoutParams(u.dp(4), 1));
        bj.addView(small("4 ▶", 0xFFF0A23B, v -> Native.dj(Native.D_BEATJUMP, d, 0, 4, 0, 0)), new LinearLayout.LayoutParams(0, u.dp(30), 1f));
        lc.addView(bj, smallLp());
        lc.addView(small("RELOOP", 0xFF6FC2A4, v -> Native.dj(Native.D_RELOOP, d)), smallLp());
        row.addView(lc, new LinearLayout.LayoutParams(u.dp(70), -2));

        // prato
        k.jog = new DjViews.Jog(this);
        k.jog.color = d == 0 ? Views.ACCENT : 0xFF6FC2A4;
        k.jog.vinyl = prefs.getBoolean("vinyl", true);
        k.jog.listener = new DjViews.Jog.Listener() {
            @Override public void scratch(boolean touching, float rate) {
                Native.dj(Native.D_SCRATCH, d, touching ? 1 : 0, rate, 0, 0);
            }

            @Override public void nudge(float amount) {
                Native.djf(Native.D_NUDGE, d, amount);
            }
        };
        row.addView(k.jog, new LinearLayout.LayoutParams(0, -1, 1f));

        // pitch
        LinearLayout tc = u.col();
        tc.setGravity(Gravity.CENTER_HORIZONTAL);
        k.rangeIdx = prefs.getInt("range", 0);
        k.rangeBtn = small("±8%", 0xFFE8D06F, v -> {
            k.rangeIdx = (k.rangeIdx + 1) % RANGES.length;
            prefs.edit().putInt("range", k.rangeIdx).apply();
            paintRange(d);
            applyTempo(d);
        });
        tc.addView(k.rangeBtn, new LinearLayout.LayoutParams(-1, u.dp(26)));
        k.tempo = new DjViews.Fader(this, true, 0.5f);
        k.tempo.center = 0.5f;
        k.tempo.top = "−";
        k.tempo.bottom = "+";
        k.tempo.listener = v -> { k.tempoTouched = SystemClock.uptimeMillis(); applyTempo(d); };
        tc.addView(k.tempo, new LinearLayout.LayoutParams(-1, 0, 1f));
        k.pitchLabel = u.text("0.0%", 10, Views.MUTED, true);
        k.pitchLabel.setGravity(Gravity.CENTER);
        k.pitchLabel.setOnClickListener(v -> resetPitch(d, false)); // toque no % = volta ao andamento original
        k.pitchLabel.setOnLongClickListener(v -> { resetPitch(d, true); return true; });
        tc.addView(k.pitchLabel, new LinearLayout.LayoutParams(-1, -2));
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(u.dp(50), -1);
        tlp.leftMargin = u.dp(4);
        row.addView(tc, tlp);
        paintRange(d);
        paintLoopBtn(d);
        return row;
    }

    private LinearLayout.LayoutParams smallLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, u.dp(30));
        lp.bottomMargin = u.dp(4);
        return lp;
    }

    TextView small(String s, int color, View.OnClickListener l) {
        TextView t = u.text(s, 11, Views.TEXT, true);
        t.setGravity(Gravity.CENTER);
        t.setTag(color);
        t.setBackground(u.round(Views.CARD2, 8));
        t.setOnClickListener(l);
        return t;
    }

    private void paintRange(int d) {
        dui[d].rangeBtn.setText("±" + Math.round(RANGES[dui[d].rangeIdx] * 100) + "%");
    }

    void paintLoopBtn(int d) {
        int b = dui[d].loopBeats;
        dui[d].loopBtn.setText("LOOP " + b);
    }

    private void loopLenMenu(View anchor, int d) {
        PopupMenu pm = new PopupMenu(this, anchor);
        int[] opts = {1, 2, 4, 8, 16, 32};
        for (int o : opts) pm.getMenu().add(0, o, o, "Loop de " + o + (o == 1 ? " batida" : " batidas"));
        pm.setOnMenuItemClickListener(it -> {
            dui[d].loopBeats = it.getItemId();
            prefs.edit().putInt("loopBeats", dui[d].loopBeats).apply();
            paintLoopBtn(d);
            return true;
        });
        pm.show();
    }

    /** Volta ao andamento original (sai do sync); com tudo, zera também o key shift. */
    void resetPitch(int d, boolean all) {
        if (decks[d].has(Native.F_SYNC)) Native.dj(Native.D_SYNC, d, 0);
        Native.djd(Native.D_TEMPO, d, 1.0);
        dui[d].tempo.set(0.5f, false);
        dui[d].tempoTouched = SystemClock.uptimeMillis();
        if (all) {
            Native.dj(Native.D_KEYSHIFT, d, 0, 0, 0, 0);
            prefs.edit().putFloat("keyshift" + d, 0).apply();
        }
        Toast.makeText(this, all ? "Deck " + (d == 0 ? "A" : "B") + ": andamento e tom originais"
                : "Deck " + (d == 0 ? "A" : "B") + ": andamento original (0%)", Toast.LENGTH_SHORT).show();
    }

    private void applyTempo(int d) {
        DeckUi k = dui[d];
        float pitch = (0.5f - k.tempo.value) * 2 * RANGES[k.rangeIdx]; // descer o fader = mais rápido (como no CDJ)
        if (decks[d].has(Native.F_SYNC)) Native.dj(Native.D_SYNC, d, 0); // mexeu no pitch: sai do sync
        Native.djd(Native.D_TEMPO, d, 1 + pitch);
    }

    private View buildPadBody(int d) {
        DeckUi k = dui[d];
        k.padMode = prefs.getInt("padMode" + d, k.padMode);
        LinearLayout col = u.col();
        k.padTabs = u.row();
        String[] modes = {"CUES", "ROLL", "FX", "SAMP", "STEMS", "SALTO", "BATER", "NOTAS"};
        for (int i = 0; i < modes.length; i++) {
            int m = i;
            TextView t = u.text(modes[i], 9f, Views.TEXT, true);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setOnClickListener(v -> pads.setMode(d, m));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, u.dp(24), 1f);
            lp.rightMargin = u.dp(3);
            k.padTabs.addView(t, lp);
        }
        col.addView(k.padTabs);
        k.padGrid = new DjViews.Pads(this);
        k.padGrid.listener = new DjViews.Pads.Listener() {
            @Override public void down(int i) { pads.down(d, i); }
            @Override public void up(int i) { pads.up(d, i); }
            @Override public void longPress(int i) { pads.longPress(d, i); }
        };
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, 0, 1f);
        glp.topMargin = u.dp(3);
        col.addView(k.padGrid, glp);
        return col;
    }

    void togglePads(int d) {
        DeckUi k = dui[d];
        k.showPads = !k.showPads;
        k.jogBody.setVisibility(k.showPads ? View.GONE : View.VISIBLE);
        k.padBody.setVisibility(k.showPads ? View.VISIBLE : View.GONE);
        k.view.setText(k.showPads ? "JOG" : "PADS");
        pads.refresh();
    }

    private void deckMenu(View anchor, int d) {
        DjWave.Deck dk = decks[d];
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "Carregar música…");
        if (dk.loaded()) {
            boolean has = TrackStore.hasStems(this, dk.song.key());
            if (!has) pm.getMenu().add(0, 2, 1, StemService.queued(dk.song.key()) ? "Separando stems…" : "Separar stems (voz, bateria, baixo)");
            pm.getMenu().add(0, 3, 2, "Mandar trecho/loop para o Estúdio");
            pm.getMenu().add(0, 4, 3, "Grade: dobrar BPM (×2)");
            pm.getMenu().add(0, 5, 4, "Grade: metade do BPM (÷2)");
            pm.getMenu().add(0, 6, 5, "Grade: o 1 é aqui");
            pm.getMenu().add(0, 7, 6, "Grade: empurrar ◀");
            pm.getMenu().add(0, 8, 7, "Grade: empurrar ▶");
            pm.getMenu().add(0, 9, 8, "Grade: bater o BPM (tap)");
            if (BeatGrid.dyn(dk.info)) pm.getMenu().add(0, 11, 9, "Grade: usar fixa (hoje segue a banda)");
            pm.getMenu().add(0, 12, 10, "Refazer análise (BPM, grade, tom)");
            pm.getMenu().add(0, 13, 11, dui[d].detail.gridEdit ? "Grade: parar de arrastar na onda" : "Grade: arrastar na onda");
            pm.getMenu().add(0, 14, 12, "Grade: desfazer ajuste");
            pm.getMenu().add(0, 10, 13, "Ejetar");
        }
        pm.setOnMenuItemClickListener(it -> {
            switch (it.getItemId()) {
                case 1: showLibrary(d); break;
                case 2: startStems(dk.song); break;
                case 3: sendToStudio(d); break;
                case 4: if (dk.info.bpm * 2 <= 300) { BeatGrid.doubleIt(dk.info); gridChanged(d); } break;
                case 5: if (dk.info.bpm / 2 >= 40) { BeatGrid.halve(dk.info); gridChanged(d); } break;
                case 6: BeatGrid.downbeatAt(dk.info, dk.pos); gridChanged(d); break;
                case 7: BeatGrid.shift(dk.info, -dk.srcRate() * 0.01); gridChanged(d); break;
                case 8: BeatGrid.shift(dk.info, dk.srcRate() * 0.01); gridChanged(d); break;
                case 9: tapBpm(d); break;
                case 10: eject(d); break;
                case 11: BeatGrid.toFixed(dk.info, Math.round(dk.info.bpm * 100) / 100.0); gridChanged(d); break;
                case 12: reanalyze(d); break;
                case 13:
                    dui[d].detail.gridEdit = !dui[d].detail.gridEdit;
                    dui[d].detail.invalidate();
                    Toast.makeText(this, dui[d].detail.gridEdit
                            ? "Arraste a onda para ajustar a grade" : "Grade travada", Toast.LENGTH_SHORT).show();
                    break;
                case 14: undoGrid(d); break;
            }
            return true;
        });
        pm.show();
    }

    /** A grade do deck mudou: grava, manda para o motor e redesenha (seções inclusive). */
    private void gridChanged(int d) {
        DjWave.Deck dk = decks[d];
        if (dk.info == null) return;
        if (gridPrev[d] != null) {
            gridUndo[d].push(gridPrev[d]);
            while (gridUndo[d].size() > 20) gridUndo[d].removeLast();
        }
        gridPrev[d] = new GridSnap(dk.info);
        commitGrid(d);
        Toast.makeText(this, String.format(Locale.ROOT, "Grade: %.2f BPM%s", dk.info.bpm,
                BeatGrid.dyn(dk.info) ? " (segue a banda)" : ""), Toast.LENGTH_SHORT).show();
    }

    /** Grava e aplica a grade atual (sem mexer na pilha de desfazer). */
    private void commitGrid(int d) {
        DjWave.Deck dk = decks[d];
        if (dk.info == null) return;
        TrackStore.saveBeats(this, dk.info);
        TrackStore.save(this, dk.info);
        BeatGrid.send(d, dk.info);
        dk.gridVer++;
        if (dui[d].detail != null) dui[d].detail.invalidate();
        if (dui[d].overview != null) dui[d].overview.invalidate();
    }

    /** Volta a grade ao estado antes do último ajuste (BPM, fase, "o 1", ×2…). */
    private void undoGrid(int d) {
        GridSnap s = gridUndo[d].poll();
        if (s == null) {
            Toast.makeText(this, "Sem ajuste de grade para desfazer", Toast.LENGTH_SHORT).show();
            return;
        }
        s.apply(decks[d].info);
        gridPrev[d] = new GridSnap(decks[d].info);
        commitGrid(d);
        Toast.makeText(this, String.format(Locale.ROOT, "Grade: desfeito (%.2f BPM)", decks[d].info.bpm),
                Toast.LENGTH_SHORT).show();
    }

    private void reanalyze(int d) {
        DjWave.Deck dk = decks[d];
        if (dk.song == null || dk.handle == 0) return;
        MusicLibrary.Song song = dk.song;
        int h = dk.handle;
        dui[d].meta.setText("analisando…");
        new Thread(() -> {
            TrackStore.Info info = TrackStore.analyze(this, song.key(), h);
            byte[] w = TrackStore.wave(this, song.key());
            ui.post(() -> {
                if (dk.song != song) return;
                dk.info = info;
                dk.wave = w;
                gridChanged(d);
            });
        }).start();
    }

    private void setGrid(int d, double bpm, double first) {
        DjWave.Deck dk = decks[d];
        if (dk.info == null || bpm < 40 || bpm > 300) return;
        BeatGrid.toFixed(dk.info, bpm);
        dk.info.firstBeat = first;
        gridChanged(d);
    }

    private void tapBpm(int d) {
        long[] taps = new long[8];
        int[] n = {0};
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(12), u.dp(20), u.dp(8));
        TextView val = u.text("Toque no ritmo da música", 16, Views.TEXT, true);
        val.setGravity(Gravity.CENTER);
        box.addView(val);
        TextView tap = u.chip("TAP", null);
        u.setChip(tap, true);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, u.dp(80));
        lp.topMargin = u.dp(12);
        box.addView(tap, lp);
        double[] bpm = {0};
        long[] lastTap = {0};
        tap.setOnClickListener(v -> {
            long now = SystemClock.elapsedRealtime();
            if (n[0] > 0 && now - taps[(n[0] - 1) % taps.length] > 2000) n[0] = 0;
            taps[n[0] % taps.length] = now;
            lastTap[0] = now;
            n[0]++;
            int c = Math.min(n[0], taps.length);
            if (c >= 3) {
                bpm[0] = 60000.0 * (c - 1) / (now - taps[(n[0] - c) % taps.length]);
                val.setText(String.format(Locale.ROOT, "%.1f BPM", bpm[0]));
            }
        });
        new AlertDialog.Builder(this).setTitle("Bater o BPM").setView(box)
                .setPositiveButton("Usar", (dd, w) -> {
                    if (bpm[0] <= 0) return;
                    double b = Math.round(bpm[0] * 10) / 10.0;
                    // a grade nasce no momento dos toques, não na fase da estimativa antiga
                    double rate = decks[d].srcRate();
                    double beatLen = 60.0 / b * rate;
                    double atTap = decks[d].pos - (SystemClock.elapsedRealtime() - lastTap[0]) / 1000.0 * rate;
                    double ph = decks[d].beat(atTap); // batida na grade antiga (preserva o compasso)
                    setGrid(d, b, atTap - Math.round(ph) * beatLen);
                })
                .setNegativeButton("Cancelar", null).show();
    }

    private void keyShiftDialog(int d) {
        DjWave.Deck dk = decks[d], other = decks[1 - d];
        float[] shift = {prefs.getFloat("keyshift" + d, 0)};
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(10), u.dp(20), u.dp(6));
        TextView val = u.text("", 22, Views.TEXT, true);
        val.setGravity(Gravity.CENTER);
        Runnable show = () -> {
            int s = Math.round(shift[0]);
            String k = dk.info != null && dk.info.musicalKey >= 0 ? shifted(dk.info, s) : "";
            val.setText((s > 0 ? "+" : "") + s + " semitom" + (Math.abs(s) == 1 ? "" : "s") + (k.isEmpty() ? "" : "  →  " + k));
            Native.dj(Native.D_KEYSHIFT, d, 0, shift[0], 0, 0);
            prefs.edit().putFloat("keyshift" + d, shift[0]).apply();
        };
        LinearLayout row = u.row();
        row.addView(u.chip("−", v -> { shift[0] = Math.max(-6, shift[0] - 1); show.run(); }), u.gap(8));
        row.addView(val, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(u.chip("+", v -> { shift[0] = Math.min(6, shift[0] + 1); show.run(); }));
        box.addView(row);
        if (dk.info != null && other.info != null && dk.info.musicalKey >= 0 && other.info.musicalKey >= 0) {
            TextView match = u.chip("Combinar com o deck " + (d == 0 ? "B" : "A") + " (" + other.info.keyName() + ")", v -> {
                shift[0] = matchShift(dk.info, other.info);
                show.run();
            });
            u.setChip(match, true);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = u.dp(12);
            box.addView(match, lp);
        }
        TextView hint = u.text("Muda o tom sem mudar o andamento (usa o mesmo motor do key lock).", 12, Views.MUTED, false);
        hint.setPadding(0, u.dp(10), 0, 0);
        box.addView(hint);
        show.run();
        new AlertDialog.Builder(this).setTitle("Tom do deck " + (d == 0 ? "A" : "B")).setView(box)
                .setPositiveButton("OK", null)
                .setNeutralButton("Zerar", (dd, w) -> { shift[0] = 0; show.run(); }).show();
    }

    private static String shifted(TrackStore.Info i, int s) {
        TrackStore.Info t = new TrackStore.Info();
        t.musicalKey = (i.musicalKey >= 12 ? 12 : 0) + Math.floorMod(i.musicalKey % 12 + s, 12);
        return t.keyName() + " (" + t.camelot() + ")";
    }

    /** Semitons para o tom deste deck "casar" com o outro (mesmo tom ou relativo). */
    static int matchShift(TrackStore.Info me, TrackStore.Info other) {
        int myPc = me.musicalKey % 12, otPc = other.musicalKey % 12;
        boolean myMin = me.musicalKey >= 12, otMin = other.musicalKey >= 12;
        int target = otPc;
        if (myMin && !otMin) target = otPc - 3;      // relativa menor do outro
        else if (!myMin && otMin) target = otPc + 3; // relativa maior do outro
        int diff = Math.floorMod(target - myPc, 12);
        return diff > 6 ? diff - 12 : diff;
    }

    // ───────────────────────── centro: mixer / FX ─────────────────────────

    private View buildCenter() {
        LinearLayout col = u.col();
        LinearLayout tabs = u.row();
        tabs.setBackground(u.round(Views.CARD2, 40));
        tabMixer = u.chip("MIX", v -> showCenter(0));
        tabFx = u.chip("FX", v -> showCenter(1));
        tabAuto = u.chip("AUTO", v -> showCenter(2));
        tabCreate = u.chip("CRIAR", v -> showCenter(3));
        for (TextView t : new TextView[]{tabMixer, tabFx, tabAuto, tabCreate}) {
            t.setTextSize(10);
            tabs.addView(t, new LinearLayout.LayoutParams(0, u.dp(28), 1f));
        }
        col.addView(tabs);
        mixerView = buildMixer();
        fxView = pads.buildXy();
        autoView = buildAuto();
        createView = beatLab.buildPanel();
        centerSwap.addView(mixerView);
        centerSwap.addView(fxView);
        centerSwap.addView(autoView);
        centerSwap.addView(createView);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 0, 1f);
        lp.topMargin = u.dp(4);
        col.addView(centerSwap, lp);
        showCenter(0);
        return col;
    }

    private void showCenter(int which) {
        mixerView.setVisibility(which == 0 ? View.VISIBLE : View.GONE);
        fxView.setVisibility(which == 1 ? View.VISIBLE : View.GONE);
        autoView.setVisibility(which == 2 ? View.VISIBLE : View.GONE);
        createView.setVisibility(which == 3 ? View.VISIBLE : View.GONE);
        u.setChip(tabMixer, which == 0);
        u.setChip(tabFx, which == 1);
        u.setChip(tabAuto, which == 2);
        u.setChip(tabCreate, which == 3);
    }

    /** Aba AUTO: transição automática, mashup e Auto DJ. */
    private View buildAuto() {
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        LinearLayout col = u.col();
        col.setBackground(u.round(Views.CARD, 14));
        col.setPadding(u.dp(8), u.dp(6), u.dp(8), u.dp(8));
        sv.addView(col);
        col.addView(u.text("TRANSIÇÃO", 10, Views.MUTED, true));
        FlowLayout rf = new FlowLayout(this, u.dp(5));
        TextView[] rc = new TextView[AutoMix.RECIPES.length];
        for (int i = 0; i < rc.length; i++) {
            int k = i;
            rc[i] = u.chip(AutoMix.RECIPES[i], v -> {
                auto.recipe = k;
                prefs.edit().putInt("recipe", k).apply();
                for (int j = 0; j < rc.length; j++) u.setChip(rc[j], j == k);
            });
            rc[i].setTextSize(11);
            u.setChip(rc[i], auto.recipe == i);
            rf.addView(rc[i]);
        }
        col.addView(rf);
        TextView go = u.chip("▶  MIXAR NA PRÓXIMA FRASE", v -> {
            String err = auto.start(auto.recipe);
            if (err != null) Toast.makeText(this, err, Toast.LENGTH_SHORT).show();
        });
        u.setChip(go, true);
        go.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams glp = new LinearLayout.LayoutParams(-1, u.dp(40));
        glp.topMargin = u.dp(6);
        col.addView(go, glp);
        TextView stop = u.chip("■  Cancelar", v -> auto.cancel());
        stop.setTextSize(11);
        stop.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-1, -2);
        slp.topMargin = u.dp(4);
        col.addView(stop, slp);

        TextView mh = u.text("REMIX AO VIVO (voz de uma, base da outra)", 10, Views.MUTED, true);
        mh.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(mh);
        for (int v0 = 0; v0 < 2; v0++) {
            int vd = v0;
            TextView m = u.chip(vd == 0 ? "Voz de A na base de B" : "Voz de B na base de A", v -> {
                String err = auto.mashup(vd);
                if (err != null) Toast.makeText(this, err, Toast.LENGTH_LONG).show();
            });
            m.setTextSize(11);
            LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(-1, -2);
            mlp.topMargin = u.dp(4);
            col.addView(m, mlp);
        }

        TextView ms = u.chip("■  Parar remix", v -> auto.stopMash());
        ms.setTextSize(11);
        ms.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams mslp = new LinearLayout.LayoutParams(-1, -2);
        mslp.topMargin = u.dp(4);
        col.addView(ms, mslp);
        TextView mx = u.text("Tom casado pelas notas que a voz canta × harmonia da base; os trechos cantados caem no 1 das frases, um atrás do outro.", 10, Views.MUTED, false);
        mx.setPadding(0, u.dp(4), 0, 0);
        col.addView(mx);

        TextView ah = u.text("AUTO DJ", 10, Views.MUTED, true);
        ah.setPadding(0, u.dp(10), 0, u.dp(2));
        col.addView(ah);
        autoDjBtn = u.chip("Auto DJ: desligado", v -> {
            auto.setAutoDj(!auto.autoDj);
            autoDjBtn.setText(auto.autoDj ? "Auto DJ: LIGADO" : "Auto DJ: desligado");
            u.setChip(autoDjBtn, auto.autoDj);
        });
        autoDjBtn.setTextSize(11);
        col.addView(autoDjBtn, new LinearLayout.LayoutParams(-1, -2));

        autoStatus = u.text(auto.status, 12, Views.TEXT, false);
        autoStatus.setPadding(0, u.dp(10), 0, 0);
        col.addView(autoStatus);
        return sv;
    }

    // ── controles do mixer para a automação (mexe na tela também) ──
    float faderValue(int d) { return faders[d].value; }
    float knobValue(int d, int idx) { return knobs[d][idx].value; }
    float xfaderValue() { return xfader.value; }
    void autoFader(int d, float v) { faders[d].set(v, true); }
    void autoXf(float v) { if (Math.abs(xfader.value - v) > 0.004f) xfader.set(v, true); }
    void autoKnob(int d, int idx, float v) { knobs[d][idx].set(v, true); }
    void autoKnobIf(int d, int idx, float v) { if (Math.abs(knobs[d][idx].value - v) > 0.004f) knobs[d][idx].set(v, true); }

    private LinearLayout buildMixer() {
        LinearLayout col = u.col();
        col.setBackground(u.round(Views.CARD, 14));
        col.setPadding(u.dp(4), u.dp(4), u.dp(4), u.dp(4));
        LinearLayout strips = u.row();
        strips.setGravity(Gravity.TOP);
        for (int d = 0; d < 2; d++) {
            if (d == 1) strips.addView(buildCueCol(), new LinearLayout.LayoutParams(u.dp(40), -1));
            strips.addView(buildStrip(d), new LinearLayout.LayoutParams(0, -1, 1f));
        }
        col.addView(strips, new LinearLayout.LayoutParams(-1, 0, 1f));
        xfader = new DjViews.Fader(this, false, 0.5f);
        xfader.center = 0.5f;
        xfader.top = "A";
        xfader.bottom = "B";
        xfader.listener = v -> Native.djf(Native.M_XFADER, 0, v);
        col.addView(xfader, new LinearLayout.LayoutParams(-1, u.dp(34)));
        return col;
    }

    private View buildStrip(int d) {
        LinearLayout row = u.row();
        LinearLayout kn = u.col();
        String[] names = {"GANHO", "AGUDO", "MÉDIO", "GRAVE", "FILTRO"};
        for (int i = 0; i < 5; i++) {
            int idx = i;
            DjViews.Knob k = new DjViews.Knob(this, names[i], 0.5f, true);
            k.color = i == 4 ? 0xFFC98BE0 : (d == 0 ? Views.ACCENT : 0xFF6FC2A4);
            k.listener = v -> mixerKnob(d, idx, v);
            knobs[d][i] = k;
            kn.addView(k, new LinearLayout.LayoutParams(-1, 0, 1f));
        }
        DjViews.Fader f = new DjViews.Fader(this, true, 1f);
        f.showVu = true;
        f.top = d == 0 ? "A" : "B";
        f.listener = v -> Native.djf(Native.M_FADER, d, v);
        faders[d] = f;
        if (d == 0) {
            row.addView(kn, new LinearLayout.LayoutParams(0, -1, 1f));
            row.addView(f, new LinearLayout.LayoutParams(u.dp(36), -1));
        } else {
            row.addView(f, new LinearLayout.LayoutParams(u.dp(36), -1));
            row.addView(kn, new LinearLayout.LayoutParams(0, -1, 1f));
        }
        return row;
    }

    private View buildCueCol() {
        LinearLayout col = u.col();
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        col.setPadding(0, u.dp(10), 0, 0);
        TextView h = u.text("FONE", 9, Views.MUTED, true);
        h.setGravity(Gravity.CENTER);
        col.addView(h);
        for (int d = 0; d < 2; d++) {
            int dd = d;
            TextView c = small(d == 0 ? "A" : "B", 0xFFE8D06F, null);
            c.setOnClickListener(v -> {
                boolean on = !Boolean.TRUE.equals(v.getTag(R_CUE_ON));
                v.setTag(R_CUE_ON, on);
                lightBtn((TextView) v, on);
                Native.dj(Native.M_CUE, dd, on ? 1 : 0);
                if (on && !prefs.getBoolean("split", false))
                    Toast.makeText(this, "Pré-escuta só faz sentido com fone dividido (Ajustes) ou placa USB", Toast.LENGTH_SHORT).show();
            });
            cueBtns[d] = c;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(u.dp(34), u.dp(30));
            lp.topMargin = u.dp(6);
            col.addView(c, lp);
        }
        return col;
    }

    private static final int R_CUE_ON = 0x7f0a0001;

    private void mixerKnob(int d, int idx, float v) {
        switch (idx) {
            case 0: Native.djf(Native.M_TRIM, d, (v - 0.5f) * 24f); break;           // −12..+12 dB
            case 1: Native.dj(Native.M_EQ, d, 2, v, 0, 0); break;                     // agudo
            case 2: Native.dj(Native.M_EQ, d, 1, v, 0, 0); break;                     // médio
            case 3: Native.dj(Native.M_EQ, d, 0, v, 0, 0); break;                     // grave
            case 4: Native.djf(Native.M_FILTER, d, (v - 0.5f) * 2f); break;          // −1..+1
        }
    }

    // ───────────────────────── 60 fps ─────────────────────────

    private int frameN;
    private final Runnable frame = new Runnable() {
        @Override public void run() {
            Native.djState(st);
            for (int d = 0; d < 2; d++) {
                DjWave.Deck dk = decks[d];
                double[] s = st;
                int o = d * 11;
                dk.pos = s[o]; dk.loopIn = s[o + 1]; dk.loopOut = s[o + 2]; dk.slipPos = s[o + 3];
                double oldCue = dk.cuePoint;
                dk.cuePoint = s[o + 4]; dk.rate = (float) s[o + 5]; dk.vuL = (float) s[o + 6]; dk.vuR = (float) s[o + 7];
                dk.flags = (int) s[o + 8]; dk.effBpm = s[o + 9]; dk.tempo = s[o + 10];
                if (dk.info != null && dk.loaded() && Math.abs(oldCue - dk.cuePoint) > 1 && Math.abs(dk.info.cue - dk.cuePoint) > 1) {
                    dk.info.cue = dk.cuePoint;
                    TrackStore.save(DjActivity.this, dk.info);
                }
                updateDeck(d);
            }
            samplerMask = (int) st[23];
            if (frameN++ % 3 == 0) pads.tick();
            if (frameN % 120 == 0 && StemService.runningKey == null && !recording) {
                CharSequence cur = statusText.getText();
                if (cur.length() == 0 || cur.toString().contains(" ms · ")) statusText.setText(Native.status());
            }
            if (recording) {
                long s = (SystemClock.elapsedRealtime() - recStart) / 1000;
                recBtn.setText(String.format(Locale.ROOT, "■ %d:%02d", s / 60, s % 60));
            }
            phaseView.invalidate();
            if (frameN % 6 == 0) { // a separação progressiva prioriza a partir da agulha
                String rk = StemService.runningKey;
                for (DjWave.Deck dk : decks)
                    if (rk != null && dk.song != null && rk.equals(dk.song.key()) && dk.loaded()) { StemService.focusFrames = dk.pos; break; }
            }
            auto.tick();
            beatLab.tick();
            if (frameN % 10 == 0 && autoStatus != null && !autoStatus.getText().toString().equals(auto.status)) autoStatus.setText(auto.status);
            ui.postDelayed(this, 16);
        }
    };

    private void updateDeck(int d) {
        DjWave.Deck dk = decks[d];
        DeckUi k = dui[d];
        k.detail.invalidate();
        k.overview.invalidate();
        faders[d].vuL = dk.vuL;
        faders[d].vuR = dk.vuR;
        faders[d].invalidate();
        if (!k.showPads) {
            k.jog.angle = dk.seconds() * 2 * Math.PI * 0.5556;
            k.jog.loopOn = dk.has(Native.F_LOOP) || dk.has(Native.F_ROLL);
            k.jog.invalidate();
        }
        // pitch: com sync o motor manda; reflete no fader (se você não está mexendo)
        double pct = (dk.tempo - 1) * 100;
        if (frameN % 4 == 0) {
            float ks = prefs.getFloat("keyshift" + d, 0);
            boolean pitched = (Math.abs(pct) > 0.05 && !dk.has(Native.F_KEYLOCK)) || Math.abs(ks) > 0.01f;
            k.pitchLabel.setText(String.format(Locale.ROOT, "%+.1f%%", pct) + (Math.abs(ks) > 0.01f ? String.format(Locale.ROOT, "\n%+d st", Math.round(ks)) : ""));
            k.pitchLabel.setTextColor(pitched ? Views.CORAL : Views.MUTED); // coral = o tom está diferente do original
            if (dk.loaded()) {
                double left = dk.length() - dk.seconds();
                String key = dk.info.musicalKey >= 0 ? "  " + dk.info.camelot() : "";
                k.meta.setText(String.format(Locale.ROOT, "%.1f%s  −%d:%02d", dk.effBpm, key, (int) left / 60, (int) left % 60));
                k.meta.setTextColor(dk.playing() && left < 30 ? Views.CORAL : Views.MUTED);
            }
        }
        if (SystemClock.uptimeMillis() - k.tempoTouched > 600) {
            float range = RANGES[k.rangeIdx];
            float v = (float) (0.5 - (dk.tempo - 1) / (2 * range));
            if (Math.abs(v - k.tempo.value) > 0.002f && v >= 0 && v <= 1) k.tempo.set(v, false);
        }
        int f = dk.flags;
        if (f != k.lastFlags) {
            k.lastFlags = f;
            lightBtn(k.play, dk.playing() && !dk.has(Native.F_CUE_PREVIEW));
            lightBtn(k.sync, dk.has(Native.F_SYNC));
            lightBtn(k.key, dk.has(Native.F_KEYLOCK));
            lightBtn(k.slip, dk.has(Native.F_SLIP));
            lightBtn(k.loopBtn, dk.has(Native.F_LOOP));
            pads.refresh();
        }
        // CUE pisca quando parado fora do ponto de cue (convite para marcar)
        boolean blink = dk.loaded() && !dk.playing() && Math.abs(dk.pos - dk.cuePoint) > dk.srcRate() * 0.02
                && (SystemClock.uptimeMillis() / 400) % 2 == 0;
        lightBtn(k.cue, dk.has(Native.F_CUE_PREVIEW) || blink);
    }

    // ───────────────────────── carregar música ─────────────────────────

    void showLibrary(int deck) {
        overlay.removeAllViews();
        overlay.addView(library.build(deck));
        overlay.setVisibility(View.VISIBLE);
    }

    void showOverlay(View v) {
        overlay.removeAllViews();
        overlay.addView(v);
        overlay.setVisibility(View.VISIBLE);
    }

    void hideOverlay() {
        overlay.setVisibility(View.GONE);
        overlay.removeAllViews();
    }

    void load(int d, MusicLibrary.Song song) {
        DjWave.Deck dk = decks[d];
        if (dk.playing()) {
            new AlertDialog.Builder(this).setMessage("O deck " + (d == 0 ? "A" : "B") + " está tocando. Trocar a música mesmo assim?")
                    .setPositiveButton("Trocar", (x, w) -> { Native.dj(Native.D_PLAY, d, 0); doLoad(d, song); })
                    .setNegativeButton("Cancelar", null).show();
            return;
        }
        doLoad(d, song);
    }

    private void doLoad(int d, MusicLibrary.Song song) {
        DjWave.Deck dk = decks[d];
        if (dk.loading) return;
        dk.loading = true;
        dk.status = "Abrindo…";
        DeckUi k = dui[d];
        k.title.setText(song.display());
        k.meta.setText("abrindo…");
        new Thread(() -> {
            int h = MusicLibrary.decode(this, song.uri);
            if (h == 0) {
                ui.post(() -> {
                    dk.loading = false;
                    k.title.setText("Não abriu: " + song.title);
                    k.meta.setText("");
                    Toast.makeText(this, Native.lastError(), Toast.LENGTH_LONG).show();
                });
                return;
            }
            TrackStore.Info info = TrackStore.get(this, song.key());
            byte[] wave = info != null ? TrackStore.wave(this, song.key()) : null;
            if (info == null || info.frames == 0 || wave == null || info.version < TrackStore.VERSION) {
                ui.post(() -> { dk.status = "Analisando BPM, tom e onda…"; k.meta.setText("analisando…"); });
                info = TrackStore.analyze(this, song.key(), h);
                wave = TrackStore.wave(this, song.key());
            }
            info.plays++;
            info.lastPlayed = System.currentTimeMillis();
            TrackStore.save(this, info);
            TrackStore.Info fi = info;
            byte[] fw = wave;
            ui.post(() -> {
                int oldH = dk.handle;
                int[] oldStems = dk.stems;
                if (auto.running) auto.cancel();
                else if (auto.mashOn) auto.stopMash();
                dk.song = song;
                dk.info = fi;
                gridPrev[d] = new GridSnap(fi);
                gridUndo[d].clear();
                if (dui[d].detail != null) dui[d].detail.gridEdit = false;
                dk.wave = fw;
                dk.handle = h;
                dk.stems = null;
                dk.liveStems = false;
                dk.loading = false;
                Native.djLoad(d, h, null, false, fi.cue);
                BeatGrid.send(d, fi);
                dk.gridVer++;
                Native.dj(Native.D_KEYSHIFT, d, 0, 0, 0, 0);
                prefs.edit().putFloat("keyshift" + d, 0).apply();
                pads.fxReset(d);
                pads.resetStems(d);
                // o motor segura o áudio antigo até trocar; liberar o nosso número é seguro
                if (oldH != 0 && oldH != h) Native.release(oldH);
                if (oldStems != null) for (int s : oldStems) Native.release(s);
                dui[d].title.setText(song.display());
                dk.flags |= Native.F_LOADED;
                pads.refresh();
                if (TrackStore.hasStems(this, song.key())) attachStems(dk);
                else if (song.key().equals(StemService.liveKey)) attachLive(dk);
                else if (StemService.npuModelPresent(this) && prefs.getBoolean("autoStems", true) && !StemService.queued(song.key()))
                    StemService.enqueue(this, song); // progressivo: em segundos já dá para mexer nos stems
            });
        }).start();
    }

    /** Liga no deck os stems parciais da separação progressiva em andamento. */
    void attachLive(DjWave.Deck dk) {
        if (dk.song == null || dk.stems != null || !dk.song.key().equals(StemService.liveKey)) return;
        int[] hs = Native.stemsLiveHandles();
        if (hs == null) return;
        dk.stems = hs;
        dk.liveStems = true;
        Native.djLoad(dk.index, dk.handle, hs, true, 0);
        pads.refresh();
    }

    /** Tira os stems do deck (volta à mistura) sem parar a música. */
    private void detachStems(DjWave.Deck dk) {
        if (dk.stems == null) return;
        int[] old = dk.stems;
        dk.stems = null;
        dk.liveStems = false;
        Native.djLoad(dk.index, dk.handle, null, true, 0);
        for (int s : old) Native.release(s);
        pads.refresh();
    }

    /** Carrega os stems salvos e troca o áudio do deck sem parar a música. */
    void attachStems(DjWave.Deck dk) {
        if (dk.song == null || dk.stems != null) return;
        MusicLibrary.Song song = dk.song;
        new Thread(() -> {
            int[] hs = new int[4];
            for (int i = 0; i < 4; i++) {
                hs[i] = Native.loadPcm(TrackStore.stemFile(this, song.key(), i).getPath());
                if (hs[i] == 0) {
                    for (int j = 0; j < i; j++) Native.release(hs[j]);
                    return;
                }
            }
            ui.post(() -> {
                if (dk.song != song) { for (int s : hs) Native.release(s); return; }
                dk.stems = hs;
                Native.djLoad(dk.index, dk.handle, hs, true, 0);
                pads.refresh();
            });
        }).start();
    }

    private void releaseHandles(DjWave.Deck dk) {
        if (dk.handle != 0) Native.release(dk.handle);
        if (dk.stems != null) for (int s : dk.stems) Native.release(s);
        dk.handle = 0;
        dk.stems = null;
        dk.liveStems = false;
    }

    private void eject(int d) {
        DjWave.Deck dk = decks[d];
        if (auto.running) auto.cancel();
        else if (auto.mashOn) auto.stopMash();
        pads.releasePads(d);
        Native.dj(Native.D_PLAY, d, 0);
        Native.dj(Native.D_EJECT, d);
        pads.fxReset(d);
        pads.resetStems(d);
        releaseHandles(dk);
        dk.song = null;
        dk.info = null;
        dk.wave = null;
        dk.liveStems = false;
        gridPrev[d] = null;
        gridUndo[d].clear();
        dui[d].title.setText((d == 0 ? "A" : "B") + " · toque para carregar");
        dui[d].meta.setText("");
        pads.refresh();
    }

    void startStems(MusicLibrary.Song s) {
        if (s == null) return;
        if (TrackStore.hasStems(this, s.key())) { Toast.makeText(this, "Essa já tem stems", Toast.LENGTH_SHORT).show(); return; }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 77);
        boolean first = !StemService.modelReady(this);
        StemService.enqueue(this, s);
        Toast.makeText(this, first ? "Baixando o modelo (84 MB, 1ª vez) e separando \"" + s.title + "\"…"
                : "Separando \"" + s.title + "\" em segundo plano…", Toast.LENGTH_LONG).show();
        stemsChanged();
    }

    // ───────────────────────── waveform: listeners ─────────────────────────

    @Override public void seek(int deck, double frames) {
        Native.djd(Native.D_SEEK, deck, frames);
    }

    @Override public void nudge(int deck, float amount) {
        Native.djf(Native.D_NUDGE, deck, amount);
    }

    @Override public void gridEdited(int deck) {
        gridChanged(deck);
    }

    // ───────────────────────── mandar para o Estúdio ─────────────────────────

    private void sendToStudio(int d) {
        DjWave.Deck dk = decks[d];
        if (!dk.loaded()) return;
        double bf = dk.beatFrames() > 0 ? dk.beatFrames() : dk.srcRate() * 0.5;
        double start, frames;
        if (dk.has(Native.F_LOOP)) { start = dk.loopIn; frames = dk.loopOut - dk.loopIn; }
        else { // sem loop: 4 compassos a partir do compasso atual
            double b = Math.floor(dk.beat(dk.pos) / 4) * 4;
            start = BeatGrid.posAt(dk.info, b);
            frames = BeatGrid.posAt(dk.info, b + 16) - start;
        }
        int bars = Math.max(1, (int) Math.round(frames / (bf * 4)));
        List<Project> all = Project.all(this);
        String[] items = new String[all.size() + 1];
        items[0] = "＋ Projeto novo (" + Math.round(dk.info.bpm) + " BPM)";
        for (int i = 0; i < all.size(); i++) items[i + 1] = all.get(i).name + " · " + (int) all.get(i).bpm + " BPM";
        boolean stems = dk.stems != null;
        new AlertDialog.Builder(this).setTitle("Mandar " + bars + (bars == 1 ? " compasso" : " compassos") + " para…")
                .setItems(items, (x, which) -> {
                    Project p;
                    if (which == 0) {
                        p = Templates.empty();
                        p.name = "Remix · " + dk.song.title;
                        p.bpm = Math.round(dk.info.bpm);
                    } else p = all.get(which - 1);
                    if (stems) pickStemAndSend(p, dk, start, frames, bars);
                    else addClip(p, dk, -1, start, frames, bars);
                }).show();
    }

    private void pickStemAndSend(Project p, DjWave.Deck dk, double start, double frames, int bars) {
        String[] names = {"Música inteira", "Voz (acapella)", "Bateria", "Baixo", "Outros (harmonia)", "Instrumental (sem voz)"};
        new AlertDialog.Builder(this).setTitle("O que mandar").setItems(names, (x, w) -> {
            if (w == 5) { // instrumental = bateria + baixo + outros em 3 clipes juntos
                addClip(p, dk, 0, start, frames, bars);
                addClip(p, dk, 1, start, frames, bars);
                addClip(p, dk, 2, start, frames, bars);
            } else addClip(p, dk, w == 0 ? -1 : new int[]{3, 0, 1, 2}[w - 1], start, frames, bars);
        }).show();
    }

    private void addClip(Project p, DjWave.Deck dk, int stem, double start, double frames, int bars) {
        Project.AudioRef ref = new Project.AudioRef();
        ref.src = stem < 0 ? "uri:" + dk.song.uri : "pcm:" + TrackStore.stemFile(this, dk.song.key(), stem).getPath();
        ref.title = dk.song.title + (stem < 0 ? "" : " · " + TrackStore.STEM_NAMES[stem]);
        ref.rate = (int) dk.srcRate();
        ref.srcBpm = dk.info.bpm;
        ref.start = (long) start;
        ref.frames = (long) frames;
        if (p.tracks.size() >= Project.MAX_TRACKS) { Toast.makeText(this, "Projeto cheio (16 canais)", Toast.LENGTH_SHORT).show(); return; }
        Project.Track t = p.addTrack(ref.title, 0, 0);
        t.audio = true;
        Project.Clip c = new Project.Clip();
        c.audio = true;
        c.track = p.tracks.size() - 1;
        c.ref = ref;
        c.lenBars = bars;
        int lane = 0;
        for (Project.Clip q : p.playlist) lane = Math.max(lane, q.lane + 1);
        c.lane = Math.min(Project.LANES - 1, lane);
        p.playlist.add(c);
        p.songMode = true;
        p.save(this);
        Toast.makeText(this, "Mandado para \"" + p.name + "\" (Playlist, pista " + (c.lane + 1) + ")", Toast.LENGTH_LONG).show();
    }

    // ───────────────────────── gravar o set ─────────────────────────

    private File recFile() {
        return new File(getCacheDir(), "set.wav");
    }

    private void startRec() {
        if (!ready) return;
        if (!Native.recStart(recFile().getPath())) {
            Toast.makeText(this, "Não deu para começar a gravar", Toast.LENGTH_SHORT).show();
            return;
        }
        recording = true;
        recStart = SystemClock.elapsedRealtime();
        recBtn.setBackground(u.round(Views.CORAL, 40));
        recBtn.setTextColor(Views.ON_ACCENT);
    }

    private void stopRec(boolean save) {
        Native.recStop();
        recording = false;
        recBtn.setText("● Gravar set");
        recBtn.setBackground(u.round(Views.CARD2, 40));
        recBtn.setTextColor(Views.CORAL);
        if (!save) return;
        String title = "Set " + new SimpleDateFormat("dd-MM HH'h'mm", Locale.ROOT).format(new Date());
        LinearLayout box = u.col();
        box.setPadding(u.dp(22), u.dp(18), u.dp(22), u.dp(10));
        TextView msg = u.text("Salvando o set em M4A…", 15, Views.TEXT, false);
        ProgressBar bar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        box.addView(msg);
        box.addView(bar, new LinearLayout.LayoutParams(-1, u.dp(24)));
        AlertDialog dlg = new AlertDialog.Builder(this).setView(box).setCancelable(false).create();
        dlg.show();
        new Thread(() -> {
            Uri uri = null;
            String err = null;
            try {
                uri = AudioFiles.wavToM4a(this, recFile(), title, f -> ui.post(() -> bar.setProgress((int) (f * 1000))));
            } catch (Exception e) {
                err = e.getMessage();
            }
            //noinspection ResultOfMethodCallIgnored
            recFile().delete();
            Uri fu = uri;
            String fe = err;
            ui.post(() -> {
                dlg.dismiss();
                if (fu == null) { Toast.makeText(this, "Não salvou: " + fe, Toast.LENGTH_LONG).show(); return; }
                new AlertDialog.Builder(this).setTitle("Set salvo!").setMessage("\"" + title + ".m4a\" está em Música/Groove.")
                        .setPositiveButton("Mandar…", (d, w) -> AudioFiles.share(this, fu, title))
                        .setNegativeButton("OK", null).show();
            });
        }).start();
    }

    // ───────────────────────── ajustes ─────────────────────────

    private void applySettings() {
        Native.dj(Native.M_XFCURVE, 0, prefs.getInt("xfcurve", 0));
        Native.dj(Native.M_SPLIT, 0, prefs.getBoolean("split", false) ? 1 : 0);
        Native.djf(Native.M_CUEMIX, 0, prefs.getFloat("cuemix", 0.3f));
        Native.dj(Native.S_VOLUME, 0, 0, prefs.getFloat("samplerVol", 0.8f), 0, 0);
    }

    private void settings() {
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(6), u.dp(20), u.dp(10));
        sv.addView(box);

        box.addView(u.section("Curva do crossfader"));
        FlowLayout xf = new FlowLayout(this, u.dp(8));
        String[] curves = {"Suave (mixar)", "Corte rápido (scratch)", "Potência constante"};
        TextView[] cc = new TextView[3];
        for (int i = 0; i < 3; i++) {
            int k = i;
            cc[i] = u.chip(curves[i], v -> {
                prefs.edit().putInt("xfcurve", k).apply();
                for (int j = 0; j < 3; j++) u.setChip(cc[j], j == k);
                applySettings();
            });
            u.setChip(cc[i], prefs.getInt("xfcurve", 0) == i);
            xf.addView(cc[i]);
        }
        box.addView(xf);

        box.addView(u.section("Fone dividido (sem placa de som)"));
        TextView split = u.chip("", null);
        Runnable ps = () -> {
            boolean on = prefs.getBoolean("split", false);
            split.setText(on ? "Ligado: esquerdo = pré-escuta, direito = master" : "Desligado (som normal em estéreo)");
            u.setChip(split, on);
        };
        split.setOnClickListener(v -> { prefs.edit().putBoolean("split", !prefs.getBoolean("split", false)).apply(); ps.run(); applySettings(); });
        ps.run();
        box.addView(split);
        LinearLayout cm = u.row();
        cm.setPadding(0, u.dp(8), 0, 0);
        cm.addView(u.text("Ouvido esquerdo: pré-escuta ↔ master", 12, Views.MUTED, false), new LinearLayout.LayoutParams(u.dp(240), -2));
        cm.addView(u.seek(100, Math.round(prefs.getFloat("cuemix", 0.3f) * 100), v -> {
            prefs.edit().putFloat("cuemix", v / 100f).apply();
            applySettings();
        }), new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(cm);

        box.addView(u.section("Decks"));
        FlowLayout ft = new FlowLayout(this, u.dp(8));
        TextView q = u.chip("Quantize (cues e loops caem no tempo)", null);
        q.setOnClickListener(v -> {
            quantize = !quantize;
            prefs.edit().putBoolean("quantize", quantize).apply();
            Native.dj(Native.D_QUANTIZE, 0, quantize ? 1 : 0);
            u.setChip(q, quantize);
        });
        u.setChip(q, quantize);
        ft.addView(q);
        TextView vin = u.chip("Prato em modo vinil (scratch)", null);
        vin.setOnClickListener(v -> {
            boolean on = !prefs.getBoolean("vinyl", true);
            prefs.edit().putBoolean("vinyl", on).apply();
            for (DeckUi k : dui) k.jog.vinyl = on;
            u.setChip(vin, on);
        });
        u.setChip(vin, prefs.getBoolean("vinyl", true));
        ft.addView(vin);
        box.addView(ft);
        LinearLayout sv2 = u.row();
        sv2.setPadding(0, u.dp(8), 0, 0);
        sv2.addView(u.text("Volume do sampler", 12, Views.MUTED, false), new LinearLayout.LayoutParams(u.dp(160), -2));
        sv2.addView(u.seek(100, Math.round(prefs.getFloat("samplerVol", 0.8f) * 100), v -> {
            prefs.edit().putFloat("samplerVol", v / 100f).apply();
            applySettings();
        }), new LinearLayout.LayoutParams(0, -2, 1f));
        box.addView(sv2);

        box.addView(u.section("Controladora MIDI (USB-C / Bluetooth)"));
        FlowLayout mf = new FlowLayout(this, u.dp(8));
        mf.addView(u.chip(midi.deviceName.isEmpty() ? "Conectar" : "Conectado: " + midi.deviceName, v -> midi.connect()));
        mf.addView(u.chip("Aprender controles…", v -> learnDialog()));
        mf.addView(u.chip("Apagar mapeamento", v -> {
            midi.clearMappings();
            Toast.makeText(this, "Mapeamento apagado", Toast.LENGTH_SHORT).show();
        }));
        box.addView(mf);
        new AlertDialog.Builder(this).setTitle("Ajustes do DJ").setView(sv).setPositiveButton("OK", null).show();
    }

    private void learnDialog() {
        String[] items = new String[Midi.ACTIONS.length];
        for (int i = 0; i < items.length; i++) {
            String m = midi.mappingOf(Midi.ACTIONS[i][0]);
            items[i] = Midi.ACTIONS[i][1] + (m == null ? "" : "   ✓ " + m);
        }
        new AlertDialog.Builder(this).setTitle("Toque na ação e mexa no controle")
                .setItems(items, (d, w) -> {
                    midi.learning = Midi.ACTIONS[w][0];
                    Toast.makeText(this, "Agora mexa no controle para \"" + Midi.ACTIONS[w][1] + "\"", Toast.LENGTH_LONG).show();
                })
                .setNegativeButton("Fechar", null).show();
    }

    private void midiAction(String id, int kind, float v, boolean pressed) {
        int d = id.endsWith("_b") ? 1 : 0;
        String base = id.contains("_") ? id.substring(0, id.lastIndexOf('_')) : id;
        switch (base) {
            case "play": if (pressed) Native.dj(Native.D_PLAY, d, decks[d].playing() ? 0 : 1); break;
            case "cue": Native.dj(Native.D_CUE, d, pressed ? 1 : 0); break;
            case "sync": if (pressed) Native.dj(Native.D_SYNC, d, decks[d].has(Native.F_SYNC) ? 0 : 1); break;
            case "loop": if (pressed) dui[d].loopBtn.performClick(); break;
            case "fader": faders[d].set(v, true); break;
            case "xfader": xfader.set(v, true); break;
            case "gain": knobs[d][0].set(v, true); break;
            case "hi": knobs[d][1].set(v, true); break;
            case "mid": knobs[d][2].set(v, true); break;
            case "low": knobs[d][3].set(v, true); break;
            case "filter": knobs[d][4].set(v, true); break;
            case "tempo": dui[d].tempo.set(1 - v, true); break;
            case "master":
                Native.setVolume(v * 1.1f);
                getSharedPreferences("groove", MODE_PRIVATE).edit().putInt("master", Math.round(v * 100)).apply();
                break;
            case "jogtouch": Native.dj(Native.D_SCRATCH, d, pressed ? 1 : 0, 0, 0, 0); break;
            case "jog":
                if (decks[d].has(Native.F_SPECIAL) || !pressed) break;
                // jog relativo: com o prato "encostado" é scratch; sem, é nudge
                Native.djf(Native.D_NUDGE, d, Math.max(-0.15f, Math.min(0.15f, v * 0.01f)));
                ui.removeCallbacks(nudgeReset[d]);
                ui.postDelayed(nudgeReset[d], 60);
                break;
            default:
                if (base.startsWith("pad")) {
                    int i = id.charAt(3) - '1';
                    if (i >= 0 && i < 8) { if (pressed) pads.down(d, i); else pads.up(d, i); }
                }
        }
    }

    private final Runnable[] nudgeReset = {() -> Native.djf(Native.D_NUDGE, 0, 0), () -> Native.djf(Native.D_NUDGE, 1, 0)};
}
