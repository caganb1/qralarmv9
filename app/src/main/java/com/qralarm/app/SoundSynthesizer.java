package com.qralarm.app;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Log;

/**
 * Peaceful procedural audio composer using AudioTrack.
 *
 * Design goal: wake the user gently, not startle them. Every stage is built
 * entirely from pure sine waves (Math.sin) combined into calm, consonant
 * chords (root + major third + perfect fifth — a simple major triad), with
 * a soft linear attack envelope at the start of every loop cycle so the
 * sound never "jumps in" abruptly.
 *
 *   STAGE_CALM   (0) — soft A3 major triad (220 / 277.18 / 329.63 Hz), long 1.5s attack
 *   STAGE_MEDIUM (1) — same triad one octave brighter (440 / 554.37 / 659.25 Hz), 0.8s attack
 *   STAGE_LOUD   (2) — full triad + octave doubling for fullness, 0.4s attack
 *
 * None of the three stages use square, saw, or triangle waveforms — only
 * superposed sine partials, which stays musical even at higher volume.
 *
 * Usage:
 *   SoundSynthesizer synth = new SoundSynthesizer();
 *   synth.play(SoundSynthesizer.STAGE_CALM, 0.15f);   // start quiet
 *   synth.setVolume(0.8f);                             // later, ramp up
 *   synth.stop();
 */
public class SoundSynthesizer {

    private static final String TAG       = "SoundSynthesizer";
    private static final int    SAMPLE_HZ = 44100;

    public static final int STAGE_CALM   = 0;
    public static final int STAGE_MEDIUM = 1;
    public static final int STAGE_LOUD   = 2;

    private AudioTrack       track;
    private HandlerThread    writeThread;
    private Handler          writeHandler;
    private volatile boolean running = false;
    private volatile float   volume  = 1.0f;

    // ── Public API ────────────────────────────────────────────────────────────

    public void play(int stage, float initialVolume) {
        stop(); // release any previous track
        volume = initialVolume;

        short[] samples = buildSamples(stage);

        int minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_HZ,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_16BIT);
        int bufSize = Math.max(minBuf, samples.length * 2);

        track = new AudioTrack.Builder()
                .setAudioAttributes(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setLegacyStreamType(AudioManager.STREAM_ALARM)
                        .build())
                .setAudioFormat(new AudioFormat.Builder()
                        .setSampleRate(SAMPLE_HZ)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build())
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build();

        track.setStereoVolume(volume, volume);
        track.play();

        running = true;
        writeThread = new HandlerThread("SynthWriter");
        writeThread.start();
        writeHandler = new Handler(writeThread.getLooper());
        writeHandler.post(() -> streamLoop(samples));
    }

    public void setVolume(float v) {
        volume = Math.max(0f, Math.min(1f, v));
        if (track != null) {
            try { track.setStereoVolume(volume, volume); }
            catch (IllegalStateException ignored) {}
        }
    }

    public void stop() {
        running = false;
        if (writeThread != null) {
            writeThread.quitSafely();
            writeThread = null;
        }
        if (track != null) {
            try {
                track.pause();
                track.flush();
                track.release();
            } catch (IllegalStateException ignored) {}
            track = null;
        }
    }

    public boolean isPlaying() {
        return running && track != null;
    }

    // ── Sample generators ─────────────────────────────────────────────────────

    private short[] buildSamples(int stage) {
        switch (stage) {
            case STAGE_CALM:   return buildTriad(220.00, 277.18, 329.63, 4.0, 1.5, 0.55);
            case STAGE_MEDIUM: return buildTriad(440.00, 554.37, 659.25, 2.0, 0.8, 0.70);
            default:           return buildTriad(220.00, 277.18, 329.63, 2.0, 0.4, 0.85,
                                                   440.00, 554.37, 659.25);
        }
    }

    /**
     * Builds one loop cycle of a calm major-triad chord made purely from
     * sine partials, with a soft linear attack envelope at the start.
     *
     * @param rootHz     root note frequency
     * @param thirdHz    major third frequency
     * @param fifthHz    perfect fifth frequency
     * @param loopSecs   length of one loop cycle, in seconds
     * @param attackSecs duration of the linear fade-in at the start of the loop
     * @param peakAmp    peak amplitude (0..1) for the combined chord before
     *                   final headroom normalization
     * @param extraHz    optional extra partials (e.g. an octave doubling for
     *                   the louder stage) layered on top at half amplitude
     */
    private short[] buildTriad(double rootHz, double thirdHz, double fifthHz,
                                double loopSecs, double attackSecs, double peakAmp,
                                double... extraHz) {
        final int N = (int) (SAMPLE_HZ * loopSecs);
        final int attackSamples = Math.max(1, (int) (SAMPLE_HZ * attackSecs));

        short[] buf = new short[N * 2]; // stereo

        for (int i = 0; i < N; i++) {
            double t = (double) i / SAMPLE_HZ;

            // Sum of pure sine partials forming a major triad — no harsh waveforms.
            double chord = Math.sin(2.0 * Math.PI * rootHz  * t)
                          + Math.sin(2.0 * Math.PI * thirdHz * t)
                          + Math.sin(2.0 * Math.PI * fifthHz * t);

            // Optional extra partials (e.g. octave doubling), layered softer.
            for (double extra : extraHz) {
                chord += 0.5 * Math.sin(2.0 * Math.PI * extra * t);
            }

            // Average the partials so volume scales sensibly regardless of
            // how many tones are layered, then apply peak amplitude.
            int partialCount = 3 + extraHz.length;
            double normalized = (chord / partialCount) * peakAmp;

            // Soft linear attack envelope: fades in from 0 to 1 across attackSamples,
            // then sustains. This is what makes the wake-up feel gentle rather than abrupt.
            double envelope = (i < attackSamples) ? (double) i / attackSamples : 1.0;

            short sample = (short) (normalized * envelope * Short.MAX_VALUE);
            buf[i * 2]     = sample; // L
            buf[i * 2 + 1] = sample; // R
        }
        return buf;
    }

    // ── Stream loop (runs on writeThread) ────────────────────────────────────

    private void streamLoop(short[] samples) {
        final int CHUNK = 2048; // shorts per write
        int pos = 0;
        while (running) {
            int toWrite = Math.min(CHUNK, samples.length - pos);
            if (toWrite <= 0) { pos = 0; continue; }
            if (track == null) break;
            try {
                int written = track.write(samples, pos, toWrite);
                if (written < 0) {
                    Log.e(TAG, "AudioTrack.write error: " + written);
                    break;
                }
                pos += written;
                if (pos >= samples.length) pos = 0; // loop
            } catch (IllegalStateException e) {
                break;
            }
        }
    }
}
