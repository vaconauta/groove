package com.bruno.groove;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;


/** Instrumento multitoque: núcleo C++ (Oboe + SoundFont), tela em paisagem. */
public final class InstrumentActivity extends Activity {
    private static final int REQ_SF2 = 7;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private KeyboardView keys;
    private TextView instBtn, rangeView, statusView, pianoSeg, bracoSeg, glideChip, sustainChip;
    private FrameLayout panel, loading;
    private TextView loadingText;
    private boolean sustain, recording;
    private TextView recChip;

    static final String EXTRA_RECORD = "record", EXTRA_BANK = "bank", EXTRA_PROGRAM = "program";

    private int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()));
    }

    private GradientDrawable round(int color, float r) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(r));
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setSingleLine(true);
        if (bold) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        return t;
    }

    private TextView chip(String s, View.OnClickListener l) {
        TextView t = text(s, 14, Views.TEXT, true);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        t.setBackground(round(Views.CARD2, 40));
        t.setOnClickListener(l);
        return t;
    }

    private void setChip(TextView t, boolean on) {
        t.setBackground(round(on ? Views.ACCENT : Views.CARD2, 40));
        t.setTextColor(on ? Views.ON_ACCENT : Views.TEXT);
    }

    private LinearLayout.LayoutParams gapLp() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
        lp.rightMargin = dp(8);
        return lp;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("groove", MODE_PRIVATE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(Views.BG);
        getWindow().setNavigationBarColor(Views.BG);

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Views.BG);
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        root.addView(col);

        // ── barra de controles ──
        LinearLayout bar = new LinearLayout(this);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(8), dp(6), dp(8), dp(6));

        TextView back = text("‹", 28, Views.TEXT, true);
        back.setGravity(Gravity.CENTER);
        back.setOnClickListener(v -> { stopRecording(); finish(); });
        bar.addView(back, new LinearLayout.LayoutParams(dp(40), dp(40)));

        instBtn = chip("Carregando…", v -> togglePanel());
        setChip(instBtn, true);
        bar.addView(instBtn, gapLp());

        LinearLayout seg = new LinearLayout(this);
        seg.setBackground(round(Views.CARD2, 40));
        pianoSeg = chip("Piano", v -> setMode(KeyboardView.PIANO));
        bracoSeg = chip("Braço", v -> setMode(KeyboardView.BRACO));
        seg.addView(pianoSeg);
        seg.addView(bracoSeg);
        bar.addView(seg, gapLp());

        TextView minus = chip("−", v -> shift(-1));
        bar.addView(minus, gapLp());
        rangeView = text("", 13, Views.TEXT, true);
        rangeView.setGravity(Gravity.CENTER);
        bar.addView(rangeView, new LinearLayout.LayoutParams(dp(78), -2));
        TextView plus = chip("+", v -> shift(1));
        bar.addView(plus, gapLp());

        glideChip = chip("Glide", v -> {
            keys.glide = !keys.glide;
            setChip(glideChip, keys.glide);
            prefs.edit().putBoolean("glide" + keys.mode, keys.glide).apply();
        });
        bar.addView(glideChip, gapLp());

        sustainChip = chip("Sustain", v -> {
            sustain = !sustain;
            setChip(sustainChip, sustain);
            Native.setSustain(sustain);
        });
        bar.addView(sustainChip, gapLp());

        TextView revLabel = text("Reverb", 12, Views.MUTED, true);
        bar.addView(revLabel);
        SeekBar rev = new SeekBar(this);
        rev.setMax(100);
        rev.setProgress(prefs.getInt("reverb", 30));
        rev.setProgressTintList(ColorStateList.valueOf(Views.ACCENT));
        rev.setThumbTintList(ColorStateList.valueOf(Views.ACCENT));
        rev.setProgressBackgroundTintList(ColorStateList.valueOf(Views.LINE));
        rev.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int v, boolean user) {
                Native.setReverb(v / 100f * 0.6f);
                if (user) prefs.edit().putInt("reverb", v).apply();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        bar.addView(rev, new LinearLayout.LayoutParams(dp(120), -2));

        statusView = text("", 11, Views.MUTED, false);
        statusView.setPadding(dp(6), 0, dp(4), 0);
        bar.addView(statusView);

        // modo gravação (vindo do Estúdio): REC + Parar no começo da barra
        recording = getIntent().getBooleanExtra(EXTRA_RECORD, false) && RecordSession.active != null;
        if (recording) {
            recChip = chip("● contando…", null);
            recChip.setBackground(round(Views.CORAL, 40));
            recChip.setTextColor(Views.ON_ACCENT);
            bar.addView(recChip, 1, gapLp());
            TextView stop = chip("■ Parar", v -> { stopRecording(); finish(); });
            setChip(stop, true);
            bar.addView(stop, 2, gapLp());
        }

        HorizontalScrollView barScroll = new HorizontalScrollView(this);
        barScroll.setHorizontalScrollBarEnabled(false);
        barScroll.addView(bar);
        col.addView(barScroll, new LinearLayout.LayoutParams(-1, -2));

        // ── superfície ──
        keys = new KeyboardView(this);
        LinearLayout.LayoutParams klp = new LinearLayout.LayoutParams(-1, 0, 1f);
        klp.setMargins(dp(6), 0, dp(6), dp(6));
        col.addView(keys, klp);

        // ── painel de instrumentos (sobreposto) ──
        panel = new FrameLayout(this);
        panel.setBackgroundColor(0xF215110E);
        panel.setVisibility(View.GONE);
        panel.setOnClickListener(v -> togglePanel());
        FrameLayout.LayoutParams plp = new FrameLayout.LayoutParams(-1, -1);
        plp.topMargin = dp(56);
        root.addView(panel, plp);

        // ── carregando ──
        loading = new FrameLayout(this);
        loading.setBackgroundColor(Views.BG);
        LinearLayout lcol = new LinearLayout(this);
        lcol.setOrientation(LinearLayout.VERTICAL);
        lcol.setGravity(Gravity.CENTER);
        ProgressBar pb = new ProgressBar(this);
        pb.setIndeterminateTintList(ColorStateList.valueOf(Views.ACCENT));
        lcol.addView(pb);
        loadingText = text("Afinando os instrumentos…", 15, Views.MUTED, false);
        loadingText.setPadding(0, dp(14), 0, 0);
        lcol.addView(loadingText);
        loading.addView(lcol, new FrameLayout.LayoutParams(-1, -1, Gravity.CENTER));
        root.addView(loading, new FrameLayout.LayoutParams(-1, -1));

        setContentView(root);
        immersive();

        setMode(prefs.getInt("mode", KeyboardView.PIANO));
        keys.pianoBase = prefs.getInt("pianoBase", 36);
        keys.capo = prefs.getInt("capo", 0);
        updateRange();

        loadSoundFont(null);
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

    // ───────────────────────── SoundFont ─────────────────────────

    /** uri != null: importa um .sf2 escolhido pelo usuário (e guarda uma cópia). */
    private void loadSoundFont(Uri uri) {
        loading.setVisibility(View.VISIBLE);
        keys.releaseAll();
        Bank.Done done = err -> {
            if (err != null) {
                if (uri != null) {
                    loadingText.setText(err);
                    ui.postDelayed(() -> Bank.useDefault(this, e2 -> onLoaded()), 2500);
                } else {
                    loadingText.setText(err + "\nToque para tentar de novo");
                    loading.setOnClickListener(v -> {
                        loading.setOnClickListener(null);
                        loadSoundFont(null);
                    });
                }
                return;
            }
            onLoaded();
        };
        if (uri != null) {
            Native.loaded = false;
            Bank.load(this, uri, done);
        } else Bank.ensure(this, done);
    }

    private void onLoaded() {
        loading.setVisibility(View.GONE);
        loading.setOnClickListener(null);
        int idx = prefs.getInt("presetIdx", -1);
        if (idx < 0 || idx >= Native.presetCount()) idx = Math.max(0, Native.findPreset(0, 0));
        if (recording) { // grava com o som do canal escolhido
            int bank = getIntent().getIntExtra(EXTRA_BANK, 0), prog = getIntent().getIntExtra(EXTRA_PROGRAM, 0);
            int r = Native.findPreset(bank, prog);
            if (r < 0 && bank == 128) r = Native.findPreset(128, 0);
            if (r >= 0) idx = r;
        }
        selectPreset(idx, !recording);
        buildPanel();
        ui.post(statusTick);
    }

    private void selectPreset(int idx, boolean save) {
        Native.setPreset(idx);
        instBtn.setText(displayName(idx) + "  ▾");
        if (save) prefs.edit().putInt("presetIdx", idx).apply();
    }

    private String displayName(int idx) {
        for (Instruments.Family f : Instruments.ALL)
            for (Instruments.Item it : f.items)
                if (Native.findPreset(0, it.program) == idx) return it.name;
        return Native.presetName(idx).trim();
    }

    private void togglePanel() {
        panel.setVisibility(panel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
    }

    private void buildPanel() {
        panel.removeAllViews();
        ScrollView sv = new ScrollView(this);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(20), dp(12), dp(20), dp(24));
        sv.addView(list);
        panel.addView(sv, new FrameLayout.LayoutParams(-1, -1));

        boolean custom = Bank.usingCustom(this);
        int found = 0;
        for (Instruments.Family f : Instruments.ALL) {
            FlowLayout flow = new FlowLayout(this, dp(8));
            for (Instruments.Item it : f.items) {
                int idx = Native.findPreset(0, it.program);
                if (idx < 0) continue;
                flow.addView(chip(it.name, v -> { selectPreset(idx, true); togglePanel(); }));
                found++;
            }
            if (flow.getChildCount() == 0) continue;
            list.addView(sectionTitle(f.name));
            list.addView(flow);
        }

        // todos os presets do arquivo (útil com .sf2 que não segue o General MIDI)
        int n = Native.presetCount();
        if (custom || found == 0) {
            list.addView(sectionTitle("Todos os sons deste arquivo (" + n + ")"));
            FlowLayout all = new FlowLayout(this, dp(8));
            for (int i = 0; i < n; i++) {
                int idx = i;
                all.addView(chip(Native.presetName(i).trim(), v -> { selectPreset(idx, true); togglePanel(); }));
            }
            list.addView(all);
        }

        list.addView(sectionTitle("Banco de sons"));
        FlowLayout files = new FlowLayout(this, dp(8));
        files.addView(chip("Carregar .sf2 do celular…", v -> {
            Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("*/*");
            startActivityForResult(i, REQ_SF2);
        }));
        if (custom) files.addView(chip("Voltar ao GeneralUser GS", v -> {
            panel.setVisibility(View.GONE);
            loading.setVisibility(View.VISIBLE);
            Bank.useDefault(this, err -> onLoaded());
        }));
        list.addView(files);
        TextView credit = text(custom ? "Usando seu SoundFont" : "Sons: GeneralUser GS, de S. Christian Collins (uso livre)",
                12, Views.MUTED, false);
        credit.setPadding(0, dp(14), 0, 0);
        list.addView(credit);
    }

    private TextView sectionTitle(String s) {
        TextView t = text(s.toUpperCase(), 11, Views.MUTED, true);
        t.setLetterSpacing(0.12f);
        t.setPadding(0, dp(16), 0, dp(8));
        return t;
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_SF2 && res == RESULT_OK && data != null && data.getData() != null) {
            panel.setVisibility(View.GONE);
            loadSoundFont(data.getData());
        }
    }

    // ───────────────────────── controles ─────────────────────────

    private void setMode(int m) {
        keys.releaseAll();
        keys.mode = m;
        keys.glide = prefs.getBoolean("glide" + m, m == KeyboardView.BRACO);
        setChip(pianoSeg, m == KeyboardView.PIANO);
        setChip(bracoSeg, m == KeyboardView.BRACO);
        setChip(glideChip, keys.glide);
        prefs.edit().putInt("mode", m).apply();
        updateRange();
        keys.invalidate();
    }

    private void shift(int dir) {
        keys.releaseAll();
        if (keys.mode == KeyboardView.PIANO) {
            keys.pianoBase = Math.max(12, Math.min(72, keys.pianoBase + dir * 12));
            prefs.edit().putInt("pianoBase", keys.pianoBase).apply();
        } else {
            keys.capo = Math.max(-12, Math.min(12, keys.capo + dir));
            prefs.edit().putInt("capo", keys.capo).apply();
        }
        updateRange();
        keys.invalidate();
    }

    private void updateRange() {
        if (rangeView == null || keys == null) return;
        if (keys.mode == KeyboardView.PIANO) {
            int lo = keys.pianoBase / 12 - 1;
            rangeView.setText("C" + lo + "–C" + (lo + 4));
        } else {
            rangeView.setText(keys.capo == 0 ? "Afinação E" : (keys.capo > 0 ? "Capo " + keys.capo : "↓ " + (-keys.capo) + " st"));
        }
    }

    private void stopRecording() {
        if (!recording) return;
        recording = false;
        keys.releaseAll();
        RecordSession r = RecordSession.active;
        Native.stopSong();
        Native.setMetronome(false);
        if (r != null) {
            r.finish(this);
            int n = r.captured.size();
            android.widget.Toast.makeText(this, n == 0 ? "Nada gravado" : n + (n == 1 ? " nota gravada" : " notas gravadas"),
                    android.widget.Toast.LENGTH_SHORT).show();
        }
    }

    @Override public void onBackPressed() {
        stopRecording();
        super.onBackPressed();
    }

    private final Runnable statusTick = new Runnable() {
        @Override public void run() {
            if (recording && recChip != null && RecordSession.active != null) {
                int n = RecordSession.active.captured.size();
                recChip.setText(Native.isCounting() ? "● contando…" : "● REC  " + n + (n == 1 ? " nota" : " notas"));
            }
            statusView.setText(Native.status());
            ui.postDelayed(this, recording ? 150 : 1500);
        }
    };

    @Override protected void onStart() {
        super.onStart();
        Bank.acquire();
    }

    @Override protected void onResume() {
        super.onResume();
        immersive();
    }

    @Override protected void onPause() {
        keys.releaseAll();
        if (Native.loaded) Native.setSustain(false);
        sustain = false;
        setChip(sustainChip, false);
        super.onPause();
    }

    @Override protected void onStop() {
        Bank.release(); // último a sair libera o alto-falante
        super.onStop();
    }

    @Override protected void onDestroy() {
        stopRecording();
        ui.removeCallbacksAndMessages(null);
        super.onDestroy();
    }
}
