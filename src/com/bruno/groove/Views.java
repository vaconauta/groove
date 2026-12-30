package com.bruno.groove;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Shader;
import android.view.View;

/** Paleta e componentes desenhados em Canvas. */
final class Views {
    static final int BG = 0xFF15110E, CARD = 0xFF211A15, CARD2 = 0xFF2D241D, LINE = 0xFF3A2F26;
    static final int ACCENT = 0xFFF0A23B, ACCENT_DARK = 0xFFC9761F, CORAL = 0xFFE4683C;
    static final int TEXT = 0xFFF6ECDD, MUTED = 0xFFA08F7C, ON_ACCENT = 0xFF2A1A08;

    /** Play/stop circular com degradê âmbar. */
    static final class PlayButton extends View {
        private final Paint circle = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glyph = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint glow = new Paint(Paint.ANTI_ALIAS_FLAG);
        private boolean playing;

        PlayButton(Context c) {
            super(c);
            glyph.setColor(ON_ACCENT);
            glow.setColor(ACCENT);
            setClickable(true);
        }

        void setPlaying(boolean p) {
            playing = p;
            invalidate();
        }

        @Override protected void onDraw(Canvas cv) {
            float w = getWidth(), h = getHeight(), cx = w / 2f, cy = h / 2f;
            float r = Math.min(w, h) / 2f * 0.84f;
            glow.setAlpha(playing ? 70 : 40);
            cv.drawCircle(cx, cy, Math.min(w, h) / 2f, glow);
            circle.setShader(new LinearGradient(cx, cy - r, cx, cy + r,
                    playing ? CORAL : 0xFFF7B95A, playing ? 0xFFB8481F : ACCENT_DARK, Shader.TileMode.CLAMP));
            cv.drawCircle(cx, cy, r, circle);
            float g = r * 0.38f;
            if (playing) {
                float q = g * 0.85f;
                cv.drawRoundRect(cx - q, cy - q, cx + q, cy + q, q * 0.22f, q * 0.22f, glyph);
            } else {
                Path p = new Path();
                float o = g * 0.16f;
                p.moveTo(cx - g * 0.7f + o, cy - g);
                p.lineTo(cx - g * 0.7f + o, cy + g);
                p.lineTo(cx + g + o, cy);
                p.close();
                cv.drawPath(p, glyph);
            }
        }
    }

    /** Bolinhas dos tempos do compasso; o 1 é maior. Na contagem, ficam coral. */
    static final class BeatView extends View {
        private final Paint on = new Paint(Paint.ANTI_ALIAS_FLAG), off = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int beats = 4, active = -1;
        private boolean counting;

        BeatView(Context c) {
            super(c);
            off.setColor(LINE);
        }

        void set(int beats, int active, boolean counting) {
            if (beats == this.beats && active == this.active && counting == this.counting) return;
            this.beats = beats;
            this.active = active;
            this.counting = counting;
            invalidate();
        }

        @Override protected void onDraw(Canvas cv) {
            float h = getHeight(), w = getWidth();
            float r = h * 0.28f, gap = h * 1.15f;
            float x0 = w / 2f - gap * (beats - 1) / 2f;
            on.setColor(counting ? CORAL : ACCENT);
            for (int i = 0; i < beats; i++) {
                float rr = i == 0 ? r * 1.25f : r;
                cv.drawCircle(x0 + i * gap, h / 2f, i == active ? rr * 1.15f : rr * 0.8f, i == active ? on : off);
            }
        }
    }
}
