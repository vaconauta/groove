package com.bruno.groove;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.List;

/** Início: instrumento ao vivo, novo projeto e a lista de projetos salvos. */
public final class HomeActivity extends Activity {
    private static final String[][] PRESETS = {
        {"Pop", "G D Em C"},
        {"Balada", "C Am F G"},
        {"Sertanejo", "Em C G D"},
        {"Bossa", "| Am7 | D7(9) | G7M | E7(b9) |"},
        {"Samba", "| Dm | A7 | Dm | A7 | Gm | Dm | E7 A7 | Dm |"},
        {"Forró", "| G | G | C | D7 | G | G | D7 | G |"},
        {"Reggae", "| G | C | G | D |"},
        {"Blues 12", "| A7 | D7 | A7 | A7 | D7 | D7 | A7 | A7 | E7 | D7 | A7 | E7 |"},
        {"Valsa", "| C | C | G7 | G7 | G7 | G7 | C | C |"},
    };

    private Ui u;
    private LinearLayout list;
    private SharedPreferences prefs;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        u = new Ui(this);
        prefs = getSharedPreferences("groove", MODE_PRIVATE);
        getWindow().setStatusBarColor(Views.BG);
        getWindow().setNavigationBarColor(Views.BG);

        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Views.BG);
        LinearLayout col = u.col();
        col.setPadding(u.dp(18), u.dp(22), u.dp(18), u.dp(24));
        sv.addView(col);

        LinearLayout head = u.row();
        android.widget.ImageView logo = new android.widget.ImageView(this);
        try { logo.setImageDrawable(getPackageManager().getApplicationIcon(getPackageName())); } catch (Exception ignored) {}
        LinearLayout.LayoutParams llp = new LinearLayout.LayoutParams(u.dp(60), u.dp(60));
        llp.rightMargin = u.dp(12);
        head.addView(logo, llp);
        LinearLayout titles = u.col();
        titles.addView(u.text("Groove", 32, Views.TEXT, true));
        titles.addView(u.text("seu estúdio de bolso", 14, Views.MUTED, false));
        head.addView(titles);
        col.addView(head);

        LinearLayout actions = u.row();
        actions.setPadding(0, u.dp(18), 0, u.dp(6));
        actions.addView(bigCard("Instrumento", "tocar ao vivo, piano ou braço", true,
                v -> startActivity(new Intent(this, InstrumentActivity.class))), cardLp(true));
        actions.addView(bigCard("Novo projeto", "a partir de um ritmo", false, v -> newProject()), cardLp(false));
        col.addView(actions);
        LinearLayout dj = u.row();
        LinearLayout.LayoutParams djLp = new LinearLayout.LayoutParams(0, u.dp(96), 2f);
        djLp.rightMargin = u.dp(10);
        dj.addView(bigCard("DJ", "2 decks, mixer, auto mix, mashup", true,
                v -> startActivity(new Intent(this, DjActivity.class))), djLp);
        dj.addView(bigCard("Lab de IA", "NPU e GPU do aparelho", false, v -> AiLab.show(this)),
                new LinearLayout.LayoutParams(0, u.dp(96), 1f));
        col.addView(dj);
        LinearLayout hands = u.row();
        hands.setPadding(0, u.dp(10), 0, 0);
        hands.addView(bigCard("Mãos no ar", "teremim pela câmera: mexa as mãos e toque", false,
                v -> startActivity(new Intent(this, HandActivity.class))), new LinearLayout.LayoutParams(0, u.dp(96), 1f));
        col.addView(hands);

        TextView title = u.section("Seus projetos");
        title.setPadding(0, u.dp(18), 0, u.dp(4));
        col.addView(title);
        list = u.col();
        col.addView(list);
        TextView credits = u.text("Créditos e licenças", 13, Views.MUTED, false);
        credits.setPadding(0, u.dp(22), 0, u.dp(8));
        credits.setGravity(Gravity.CENTER);
        credits.setOnClickListener(v -> Credits.show(this));
        col.addView(credits, new LinearLayout.LayoutParams(-1, -2));
        setContentView(sv);
        if (getIntent().getBooleanExtra("ailab", false)) AiLab.show(this, true); // adb: am start ... --ez ailab true
        if (getIntent().getBooleanExtra("hands", false)) startActivity(new Intent(this, HandActivity.class)); // --ez hands true
        if (getIntent().hasExtra("djtest")) { // adb: --es djtest "trecho do nome" [--ez kl true] [--ef tempo 1.06] [--ez beat true]
            Intent t = new Intent(this, DjActivity.class);
            if (getIntent().getExtras() != null) t.putExtras(getIntent().getExtras());
            startActivity(t);
        }
        if (getIntent().hasExtra("aistems")) AiLab.stemsTest(this, getIntent().getStringExtra("aistems")); // --es aistems "trecho do nome"

        seedOnce();
        Bank.ensure(this, err -> {}); // já vai carregando os sons enquanto você escolhe
    }

    @Override protected void onResume() {
        super.onResume();
        refresh();
    }

    private LinearLayout.LayoutParams cardLp(boolean left) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, u.dp(108), 1f);
        if (left) lp.rightMargin = u.dp(10);
        return lp;
    }

    private View bigCard(String t, String sub, boolean accent, View.OnClickListener l) {
        LinearLayout c = u.col();
        c.setGravity(Gravity.BOTTOM);
        c.setPadding(u.dp(16), u.dp(14), u.dp(16), u.dp(14));
        c.setBackground(u.round(accent ? Views.ACCENT : Views.CARD, 20));
        c.addView(u.text(t, 19, accent ? Views.ON_ACCENT : Views.TEXT, true));
        c.addView(u.text(sub, 12, accent ? 0xCC2A1A08 : Views.MUTED, false));
        c.setOnClickListener(l);
        return c;
    }

    private void refresh() {
        list.removeAllViews();
        List<Project> all = Project.all(this);
        if (all.isEmpty()) {
            TextView e = u.text("Nenhum projeto ainda. Toque em \"Novo projeto\".", 14, Views.MUTED, false);
            e.setPadding(0, u.dp(10), 0, 0);
            list.addView(e);
        }
        for (Project p : all) list.addView(projectCard(p));
    }

    private View projectCard(Project p) {
        LinearLayout c = u.row();
        c.setBackground(u.round(Views.CARD, 16));
        c.setPadding(u.dp(14), u.dp(12), u.dp(14), u.dp(12));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = u.dp(8);
        c.setLayoutParams(lp);

        LinearLayout dots = u.col();
        for (int i = 0; i < Math.min(4, p.tracks.size()); i++) {
            View d = new View(this);
            d.setBackground(u.round(p.tracks.get(i).color, 6));
            LinearLayout.LayoutParams dl = new LinearLayout.LayoutParams(u.dp(22), u.dp(5));
            dl.bottomMargin = u.dp(3);
            dots.addView(d, dl);
        }
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-2, -2);
        dlp.rightMargin = u.dp(14);
        c.addView(dots, dlp);

        LinearLayout txt = u.col();
        TextView n = u.text(p.name, 16, Views.TEXT, true);
        n.setSingleLine(true);
        txt.addView(n);
        String meta = (p.style.isEmpty() ? "" : p.style + "  ·  ") + (int) p.bpm + " BPM  ·  " + p.patterns.size() + (p.patterns.size() == 1 ? " padrão" : " padrões")
                + "  ·  " + p.tracks.size() + " canais";
        txt.addView(u.text(meta, 12, Views.MUTED, false));
        c.addView(txt, new LinearLayout.LayoutParams(0, -2, 1f));
        c.addView(u.text(System.currentTimeMillis() - p.updated < 60_000 ? "agora"
                : DateUtils.getRelativeTimeSpanString(p.updated).toString(), 11, Views.MUTED, false));

        c.setOnClickListener(v -> open(p));
        c.setOnLongClickListener(v -> { menu(v, p); return true; });
        return c;
    }

    private void open(Project p) {
        startActivity(new Intent(this, StudioActivity.class).putExtra(StudioActivity.EXTRA_ID, p.id));
    }

    private void menu(View anchor, Project p) {
        PopupMenu pm = new PopupMenu(this, anchor);
        pm.getMenu().add(0, 1, 0, "Renomear");
        pm.getMenu().add(0, 2, 1, "Duplicar");
        pm.getMenu().add(0, 3, 2, "Excluir");
        pm.setOnMenuItemClickListener(item -> {
            if (item.getItemId() == 1) {
                u.askText(this, "Nome do projeto", p.name, false, s -> {
                    if (s.isEmpty()) return;
                    p.name = s;
                    p.save(this);
                    refresh();
                });
            } else if (item.getItemId() == 2) {
                Project c = p.copy();
                c.name = p.name + " (cópia)";
                c.save(this);
                refresh();
            } else {
                new AlertDialog.Builder(this)
                        .setMessage("Excluir \"" + p.name + "\"? Não dá para desfazer.")
                        .setPositiveButton("Excluir", (d, w) -> {
                            //noinspection ResultOfMethodCallIgnored
                            p.file(this).delete();
                            refresh();
                        })
                        .setNegativeButton("Cancelar", null).show();
            }
            return true;
        });
        pm.show();
    }

    // ───────────────────────── novo projeto ─────────────────────────

    private void newProject() {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = u.col();
        box.setPadding(u.dp(20), u.dp(8), u.dp(20), u.dp(8));
        sv.addView(box);

        box.addView(u.section("Ritmo"));
        FlowLayout styles = new FlowLayout(this, u.dp(8));
        int[] sel = {prefs.getInt("newStyle", 3)}; // -1 = em branco
        TextView blank = u.chip("Em branco", null);
        styles.addView(blank);
        for (Styles.Style s : Styles.ALL) styles.addView(u.chip(s.name, null));
        Runnable paint = () -> {
            for (int i = 0; i < styles.getChildCount(); i++) u.setChip((TextView) styles.getChildAt(i), i - 1 == sel[0]);
        };
        for (int i = 0; i < styles.getChildCount(); i++) {
            int idx = i - 1;
            styles.getChildAt(i).setOnClickListener(v -> { sel[0] = idx; paint.run(); });
        }
        paint.run();
        box.addView(styles);

        box.addView(u.section("Acordes (um por compasso, ou use | para dividir)"));
        EditText prog = new EditText(this);
        prog.setText(prefs.getString("newProg", PRESETS[3][1]));
        prog.setTextColor(Views.TEXT);
        prog.setTextSize(17);
        prog.setBackground(u.round(Views.CARD2, 12));
        prog.setPadding(u.dp(12), u.dp(10), u.dp(12), u.dp(10));
        box.addView(prog);
        FlowLayout presets = new FlowLayout(this, u.dp(6));
        presets.setPadding(0, u.dp(8), 0, 0);
        for (String[] ps : PRESETS) {
            TextView c = u.chip(ps[0], v -> prog.setText(ps[1]));
            c.setTextSize(12);
            presets.addView(c);
        }
        box.addView(presets);

        box.addView(u.section("Tom"));
        LinearLayout tr = u.row();
        int[] tone = {0};
        TextView tv = u.text("original", 15, Views.TEXT, true);
        tv.setGravity(Gravity.CENTER);
        Runnable paintTone = () -> tv.setText(tone[0] == 0 ? "original" : (tone[0] > 0 ? "+" : "") + tone[0] + " semitons");
        tr.addView(u.chip("−", v -> { tone[0] = Math.max(-11, tone[0] - 1); paintTone.run(); }), u.gap(8));
        tr.addView(tv, new LinearLayout.LayoutParams(u.dp(130), -2));
        tr.addView(u.chip("+", v -> { tone[0] = Math.min(11, tone[0] + 1); paintTone.run(); }));
        box.addView(tr);

        new AlertDialog.Builder(this)
                .setTitle("Novo projeto")
                .setView(sv)
                .setPositiveButton("Criar", (d, w) -> {
                    String txt = prog.getText().toString();
                    prefs.edit().putInt("newStyle", sel[0]).putString("newProg", txt).apply();
                    Project p = sel[0] < 0 ? Templates.empty() : Templates.generate(Styles.ALL[sel[0]], txt, tone[0]);
                    p.save(this);
                    open(p);
                })
                .setNegativeButton("Cancelar", null)
                .show();
    }

    /** Na primeira vez, deixa uns projetos prontos pra tocar e fuçar. */
    private void seedOnce() {
        if (prefs.getBoolean("seeded", false)) return;
        String[][] demos = {
            {"Bossa Nova", "| Am7 | D7(9) | G7M | E7(b9) |"},
            {"Baião", "| G | G | C | D7 | G | G | D7 | G |"},
            {"Samba", "| Dm | A7 | Dm | A7 | Gm | Dm | E7 A7 | Dm |"},
            {"Pop", "G D Em C"},
            {"Blues Shuffle", "| A7 | D7 | A7 | A7 | D7 | D7 | A7 | A7 | E7 | D7 | A7 | E7 |"},
        };
        for (int i = demos.length - 1; i >= 0; i--) {
            Project p = Templates.generate(Styles.byName(demos[i][0]), demos[i][1], 0);
            p.save(this);
        }
        prefs.edit().putBoolean("seeded", true).apply();
    }
}
