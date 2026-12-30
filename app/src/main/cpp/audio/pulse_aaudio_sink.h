/*
 * pulse_aaudio_sink.h — M7 audio bridge, host side.
 *
 * Role: turn raw s16le PCM (fed by a future FIFO reader draining a real
 * PulseAudio daemon's module-pipe-sink — see ../DESIGN.md) into AAudio
 * output. This file deliberately knows nothing about the PulseAudio wire
 * protocol; that is terminated by the real pulseaudio binary.
 *
 * Fixed negotiated format for M7 v1: s16le, 48000 Hz, 2ch interleaved.
 */
#pragma once

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define ARCHBOX_AUDIO_DEFAULT_SAMPLE_RATE 48000
#define ARCHBOX_AUDIO_DEFAULT_CHANNELS 2
/* Power of two, in frames. 8192 frames @48kHz stereo ≈ 170 ms of slack. */
#define ARCHBOX_AUDIO_RING_FRAMES 8192

/*
 * Writes interleaved s16 frames into the ring. Called by the future FIFO
 * reader thread (TODO(M7-2) in pulse_aaudio_sink.c) — also exposed to Kotlin
 * via JNI for tests / early wiring.
 *
 * Returns frames actually written (short write when the ring is nearly full;
 * caller should treat that as "drop/stall upstream", never block the AAudio
 * callback thread). Returns -1 if the sink was never started.
 */
long archbox_audio_write_pcm(const int16_t *frames, size_t frame_count);

/* Starts the AAudio output stream. Idempotent. 0 on success, <0 on failure. */
int archbox_audio_start(int sample_rate, int channels);

/* Stops and destroys the stream, clears the ring. Idempotent. */
void archbox_audio_stop(void);

int archbox_audio_is_started(void);

/*
 * TODO(M7-2): FIFO reader thread seam.
 *
 * The reader (to be implemented in pulse_aaudio_sink.c) will:
 *   open(fifo_path, O_RDONLY)         // blocks until PA's pipe-sink opens O_WRONLY
 *   loop { read up to N frames; archbox_audio_write_pcm(...) }
 *   on EOF (PA died): reopen / clear ring, keep AAudio stream alive on silence.
 * Format is fixed by the PA config side (s16le/48k/stereo), so no parsing
 * or resampling happens here.
 */

#ifdef __cplusplus
}
#endif
