package com.bruno.groove;

import android.app.Activity;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Intent;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** WAV → M4A (AAC) com o encoder nativo, salvo em Música/Groove (aparece em qualquer player) e compartilhar. */
final class AudioFiles {
    interface Progress {
        void at(float p);
    }

    /** Converte e publica. Devolve a Uri no MediaStore (ou null). Bloqueia: chame fora da UI. */
    static Uri wavToM4a(Activity a, File wav, String title, Progress prog) throws IOException {
        ContentResolver cr = a.getContentResolver();
        ContentValues v = new ContentValues();
        v.put(MediaStore.Audio.Media.DISPLAY_NAME, safe(title) + ".m4a");
        v.put(MediaStore.Audio.Media.TITLE, title);
        v.put(MediaStore.Audio.Media.ARTIST, "Groove");
        v.put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4");
        v.put(MediaStore.Audio.Media.RELATIVE_PATH, Environment.DIRECTORY_MUSIC + "/Groove");
        v.put(MediaStore.Audio.Media.IS_PENDING, 1);
        Uri uri = cr.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, v);
        if (uri == null) throw new IOException("não consegui criar o arquivo em Música");
        try (ParcelFileDescriptor pfd = cr.openFileDescriptor(uri, "rw")) {
            if (pfd == null) throw new IOException("sem acesso ao arquivo");
            encode(wav, pfd, prog);
        } catch (IOException | RuntimeException e) {
            cr.delete(uri, null, null);
            throw e;
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Audio.Media.IS_PENDING, 0);
        cr.update(uri, done, null, null);
        return uri;
    }

    static void share(Activity a, Uri uri, String title) {
        Intent i = new Intent(Intent.ACTION_SEND);
        i.setType("audio/mp4");
        i.putExtra(Intent.EXTRA_STREAM, uri);
        i.putExtra(Intent.EXTRA_TITLE, title);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        a.startActivity(Intent.createChooser(i, "Mandar \"" + title + "\""));
    }

    private static String safe(String s) {
        String r = s.replaceAll("[\\\\/:*?\"<>|]", " ").trim();
        return r.isEmpty() ? "Groove" : r;
    }

    private static int readIntLE(InputStream in) throws IOException {
        byte[] b = new byte[4];
        if (in.read(b) != 4) throw new IOException("WAV curto");
        return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt();
    }

    private static void encode(File wav, ParcelFileDescriptor out, Progress prog) throws IOException {
        try (FileInputStream in = new FileInputStream(wav)) {
            // cabeçalho WAV (o nosso, 44 bytes: PCM 16 bits estéreo)
            byte[] hdr = new byte[44];
            if (in.read(hdr) != 44) throw new IOException("WAV inválido");
            ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
            int rate = hb.getInt(24);
            int channels = hb.getShort(22);
            long dataBytes = wav.length() - 44;

            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 256_000);
            fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            MediaMuxer mux = new MediaMuxer(out.getFileDescriptor(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int trackIdx = -1;
            boolean inDone = false, outDone = false, muxing = false;
            long readBytes = 0;
            byte[] chunk = new byte[16384];
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            try {
                while (!outDone) {
                    if (!inDone) {
                        int ii = codec.dequeueInputBuffer(5000);
                        if (ii >= 0) {
                            ByteBuffer buf = codec.getInputBuffer(ii);
                            int want = Math.min(chunk.length, buf.capacity());
                            int n = in.read(chunk, 0, want);
                            long pts = readBytes / (2L * channels) * 1_000_000L / rate;
                            if (n <= 0) {
                                codec.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inDone = true;
                            } else {
                                buf.clear();
                                buf.put(chunk, 0, n);
                                codec.queueInputBuffer(ii, 0, n, pts, 0);
                                readBytes += n;
                                if (prog != null && dataBytes > 0) prog.at(readBytes / (float) dataBytes);
                            }
                        }
                    }
                    int oi = codec.dequeueOutputBuffer(info, 5000);
                    if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        trackIdx = mux.addTrack(codec.getOutputFormat());
                        mux.start();
                        muxing = true;
                    } else if (oi >= 0) {
                        ByteBuffer ob = codec.getOutputBuffer(oi);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                        if (info.size > 0 && muxing) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            mux.writeSampleData(trackIdx, ob, info);
                        }
                        codec.releaseOutputBuffer(oi, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                    }
                }
            } finally {
                codec.stop();
                codec.release();
                if (muxing) mux.stop();
                mux.release();
            }
        }
    }

    private AudioFiles() {}
}
