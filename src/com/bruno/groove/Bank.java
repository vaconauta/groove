package com.bruno.groove;

import android.content.Context;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Banco de sons (.sf2) compartilhado por todas as telas + ciclo de vida do stream de áudio.
 * Telas chamam acquire() no onStart e release() no onStop: trocar de tela não derruba o áudio
 * (o onStart da nova vem antes do onStop da antiga), sair do app libera o alto-falante.
 */
final class Bank {
    static final String DEFAULT_SF2 = "GeneralUser-GS.sf2";

    interface Done {
        void run(String error);
    }

    private static final Handler ui = new Handler(Looper.getMainLooper());
    private static int users;
    private static boolean loading;

    static void acquire() {
        if (users++ == 0 && Native.loaded) Native.start();
    }

    static void release() {
        if (--users == 0 && Native.loaded) {
            Native.stopSong();
            Native.stop();
        }
    }

    static File customFile(Context c) {
        return new File(c.getFilesDir(), "custom.sf2");
    }

    static boolean usingCustom(Context c) {
        return c.getSharedPreferences("groove", Context.MODE_PRIVATE).getBoolean("customSf", false)
                && customFile(c).exists();
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (InputStream is = in) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream(1 << 20);
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = is.read(buf)) > 0) bo.write(buf, 0, n);
            return bo.toByteArray();
        }
    }

    /** Garante o banco carregado; done roda na UI (error == null se deu certo). */
    static void ensure(Context c, Done done) {
        if (Native.loaded) {
            done.run(null);
            return;
        }
        load(c, null, done);
    }

    /** uri != null: importa um .sf2 do usuário (e guarda cópia); null: o salvo ou o padrão. */
    static void load(Context ctx, Uri uri, Done done) {
        Context c = ctx.getApplicationContext();
        if (loading) {
            ui.postDelayed(() -> ensure(c, done), 150);
            return;
        }
        loading = true;
        new Thread(() -> {
            String err = null;
            try {
                byte[] data;
                if (uri != null) {
                    data = readAll(c.getContentResolver().openInputStream(uri));
                    try (FileOutputStream fo = new FileOutputStream(customFile(c))) { fo.write(data); }
                    c.getSharedPreferences("groove", Context.MODE_PRIVATE).edit()
                            .putBoolean("customSf", true).remove("presetIdx").apply();
                } else if (usingCustom(c)) {
                    data = readAll(new FileInputStream(customFile(c)));
                } else {
                    data = readAll(c.getAssets().open(DEFAULT_SF2));
                }
                if (!Native.load(data)) err = "Esse arquivo não parece um SoundFont (.sf2) válido.";
                else Native.loaded = true;
            } catch (IOException | SecurityException e) {
                err = "Não consegui ler o arquivo: " + e.getMessage();
            }
            String fe = err;
            ui.post(() -> {
                loading = false;
                if (fe == null) {
                    android.content.SharedPreferences pr = c.getSharedPreferences("groove", Context.MODE_PRIVATE);
                    Native.setVolume(pr.getInt("master", 82) / 100f * 1.1f);
                    Native.setReverb(pr.getInt("reverb", 30) / 100f * 0.6f);
                    if (users > 0) Native.start();
                }
                done.run(fe);
            });
        }).start();
    }

    static void useDefault(Context c, Done done) {
        c.getSharedPreferences("groove", Context.MODE_PRIVATE).edit()
                .putBoolean("customSf", false).remove("presetIdx").apply();
        Native.loaded = false;
        load(c, null, done);
    }

    private Bank() {}
}
