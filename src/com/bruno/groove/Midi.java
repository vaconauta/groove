package com.bruno.groove;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.midi.MidiDevice;
import android.media.midi.MidiDeviceInfo;
import android.media.midi.MidiManager;
import android.media.midi.MidiOutputPort;
import android.media.midi.MidiReceiver;
import android.os.Handler;
import android.os.Looper;

import org.json.JSONObject;

import java.io.IOException;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Controladora DJ USB/Bluetooth via android.media.midi, com "aprender" (MIDI learn):
 * escolha uma ação na lista e mexa no botão/knob da controladora.
 */
final class Midi {
    static final int BUTTON = 0, ABS = 1, REL = 2;

    interface Sink {
        void action(String id, int kind, float value, boolean pressed);
    }

    interface Status {
        void status(String text);
    }

    /** Ações que podem ser mapeadas: {id, nome, tipo}. */
    static final String[][] ACTIONS = {
        {"play_a", "Play A", "0"}, {"cue_a", "Cue A", "0"}, {"sync_a", "Sync A", "0"},
        {"play_b", "Play B", "0"}, {"cue_b", "Cue B", "0"}, {"sync_b", "Sync B", "0"},
        {"pad1_a", "Pad 1 A", "0"}, {"pad2_a", "Pad 2 A", "0"}, {"pad3_a", "Pad 3 A", "0"}, {"pad4_a", "Pad 4 A", "0"},
        {"pad5_a", "Pad 5 A", "0"}, {"pad6_a", "Pad 6 A", "0"}, {"pad7_a", "Pad 7 A", "0"}, {"pad8_a", "Pad 8 A", "0"},
        {"pad1_b", "Pad 1 B", "0"}, {"pad2_b", "Pad 2 B", "0"}, {"pad3_b", "Pad 3 B", "0"}, {"pad4_b", "Pad 4 B", "0"},
        {"pad5_b", "Pad 5 B", "0"}, {"pad6_b", "Pad 6 B", "0"}, {"pad7_b", "Pad 7 B", "0"}, {"pad8_b", "Pad 8 B", "0"},
        {"loop_a", "Loop 4 A", "0"}, {"loop_b", "Loop 4 B", "0"},
        {"fader_a", "Fader A", "1"}, {"fader_b", "Fader B", "1"}, {"xfader", "Crossfader", "1"},
        {"gain_a", "Ganho A", "1"}, {"hi_a", "Agudo A", "1"}, {"mid_a", "Médio A", "1"}, {"low_a", "Grave A", "1"}, {"filter_a", "Filtro A", "1"},
        {"gain_b", "Ganho B", "1"}, {"hi_b", "Agudo B", "1"}, {"mid_b", "Médio B", "1"}, {"low_b", "Grave B", "1"}, {"filter_b", "Filtro B", "1"},
        {"tempo_a", "Pitch A", "1"}, {"tempo_b", "Pitch B", "1"},
        {"jog_a", "Jog A (girar)", "2"}, {"jog_b", "Jog B (girar)", "2"},
        {"jogtouch_a", "Jog A (encostar)", "0"}, {"jogtouch_b", "Jog B (encostar)", "0"},
        {"master", "Volume master", "1"},
    };

    private final Context ctx;
    private final SharedPreferences prefs;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Map<String, String> byMidi = new HashMap<>(); // "cc:1:7" → ação
    private MidiManager mm;
    private MidiDevice device;
    private MidiOutputPort port;
    Sink sink;
    Status status;
    String learning; // ação aguardando o próximo controle
    String deviceName = "";

    Midi(Context c) {
        ctx = c.getApplicationContext();
        prefs = ctx.getSharedPreferences("midi", Context.MODE_PRIVATE);
        try {
            JSONObject o = new JSONObject(prefs.getString("map", "{}"));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                byMidi.put(k, o.getString(k));
            }
        } catch (Exception ignored) {
        }
    }

    static int kindOf(String id) {
        for (String[] a : ACTIONS) if (a[0].equals(id)) return Integer.parseInt(a[2]);
        return BUTTON;
    }

    String mappingOf(String action) {
        for (Map.Entry<String, String> e : byMidi.entrySet()) if (e.getValue().equals(action)) return e.getKey();
        return null;
    }

    void clearMappings() {
        byMidi.clear();
        prefs.edit().putString("map", "{}").apply();
    }

    private void save() {
        try {
            JSONObject o = new JSONObject();
            for (Map.Entry<String, String> e : byMidi.entrySet()) o.put(e.getKey(), e.getValue());
            prefs.edit().putString("map", o.toString()).apply();
        } catch (Exception ignored) {
        }
    }

    /** Conecta na primeira controladora que tem saída MIDI. */
    void connect() {
        mm = (MidiManager) ctx.getSystemService(Context.MIDI_SERVICE);
        if (mm == null) { say("Este aparelho não tem suporte a MIDI"); return; }
        MidiDeviceInfo pick = null;
        for (MidiDeviceInfo info : mm.getDevices()) if (info.getOutputPortCount() > 0) { pick = info; break; }
        if (pick == null) { say("Nenhuma controladora encontrada. Ligue pelo USB-C (adaptador OTG) e tente de novo."); return; }
        MidiDeviceInfo info = pick;
        String n = info.getProperties().getString(MidiDeviceInfo.PROPERTY_NAME);
        deviceName = n == null ? "Controladora" : n;
        mm.openDevice(info, dev -> {
            if (dev == null) { say("Não consegui abrir \"" + deviceName + "\""); return; }
            device = dev;
            port = dev.openOutputPort(0);
            if (port == null) { say("A controladora não mandou porta de saída"); return; }
            port.connect(new MidiReceiver() {
                private int running;

                @Override public void onSend(byte[] msg, int off, int count, long ts) {
                    int i = off, end = off + count;
                    while (i < end) {
                        int b = msg[i] & 0xFF;
                        if (b >= 0xF8) { i++; continue; } // clock/tempo real: ignora
                        if (b >= 0x80) { running = b; i++; }
                        if (running == 0 || i >= end) break;
                        int type = running & 0xF0, ch = running & 0x0F;
                        if (type == 0xC0 || type == 0xD0) { i++; continue; }
                        if (i + 1 >= end) break;
                        int d1 = msg[i] & 0x7F, d2 = msg[i + 1] & 0x7F;
                        i += 2;
                        handle(type, ch, d1, d2);
                    }
                }
            });
            say("Conectado: " + deviceName);
        }, ui);
    }

    void close() {
        try {
            if (port != null) port.close();
            if (device != null) device.close();
        } catch (IOException ignored) {
        }
        port = null;
        device = null;
    }

    private void say(String s) {
        ui.post(() -> { if (status != null) status.status(s); });
    }

    private void handle(int type, int ch, int d1, int d2) {
        String key;
        boolean pressed;
        float value;
        if (type == 0x90 || type == 0x80) {
            key = "note:" + ch + ":" + d1;
            pressed = type == 0x90 && d2 > 0;
            value = pressed ? 1 : 0;
        } else if (type == 0xB0) {
            key = "cc:" + ch + ":" + d1;
            pressed = d2 > 0;
            value = d2;
        } else if (type == 0xE0) { // pitch bend (alguns pitch faders)
            key = "pb:" + ch;
            pressed = true;
            value = ((d2 << 7) | d1) / 16383f * 127f;
        } else return;
        ui.post(() -> {
            if (learning != null) {
                byMidi.values().remove(learning);
                byMidi.put(key, learning);
                save();
                String done = learning;
                learning = null;
                if (status != null) status.status("Aprendido: " + nameOf(done));
                return;
            }
            String act = byMidi.get(key);
            if (act == null || sink == null) return;
            int kind = kindOf(act);
            if (kind == ABS) sink.action(act, ABS, value / 127f, true);
            else if (kind == REL) { // jog: 1..63 = horário, 65..127 = anti-horário (ou centrado em 64)
                int v = (int) value;
                float delta = v == 64 ? 0 : (v < 64 ? v : v - 128);
                sink.action(act, REL, delta, true);
            } else sink.action(act, BUTTON, value, pressed);
        });
    }

    static String nameOf(String id) {
        for (String[] a : ACTIONS) if (a[0].equals(id)) return a[1];
        return id;
    }
}
