/*
 * pulse_aaudio_sink.c — M7 audio bridge, host AAudio sink.
 *
 * What this is:    SPSC ring buffer + AAudio output stream + JNI entry points
 *                  for com.archbox.audio.AudioBridge.
 * What this is NOT: a PulseAudio protocol implementation. The PA daemon is a
 *                  real pulseaudio binary (see DESIGN.md); a future FIFO
 *                  reader thread feeds us raw PCM via archbox_audio_write_pcm().
 *
 * Build with -DARCHBOX_AUDIO_TEST=ON to hear a 440 Hz sine instead of silence
 * when the ring is empty (device smoke test, no PA needed).
 */
#define _GNU_SOURCE
#include "pulse_aaudio_sink.h"

#include <aaudio/AAudio.h>
#include <android/log.h>
#include <jni.h>
#include <sys/stat.h>
#include <unistd.h>

#include <errno.h>
#include <math.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#define LOG_TAG "archaudio"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ---------------------------------------------------------------- ring -- */

typedef struct {
  int16_t *samples; /* capacity_frames * channels, interleaved */
  size_t capacity_frames; /* power of two */
  size_t mask;
  int channels;
  atomic_size_t head; /* write cursor, monotonic frames (producer) */
  atomic_size_t tail; /* read cursor, monotonic frames (consumer) */
} archbox_ring_t;

static archbox_ring_t g_ring;
static AAudioStream *g_stream;
static atomic_int g_started;
static atomic_int g_channels_atomic;
static atomic_int g_sample_rate_atomic;

static int ring_init(archbox_ring_t *ring, size_t capacity_frames, int channels) {
  memset(ring, 0, sizeof(*ring));
  ring->samples = calloc(capacity_frames * (size_t)channels, sizeof(int16_t));
  if (!ring->samples) return -ENOMEM;
  ring->capacity_frames = capacity_frames;
  ring->mask = capacity_frames - 1;
  ring->channels = channels;
  atomic_init(&ring->head, 0);
  atomic_init(&ring->tail, 0);
  return 0;
}

static void ring_destroy(archbox_ring_t *ring) {
  free(ring->samples);
  ring->samples = NULL;
}

static void ring_reset(archbox_ring_t *ring) {
  atomic_store_explicit(&ring->tail, 0, memory_order_relaxed);
  atomic_store_explicit(&ring->head, 0, memory_order_relaxed);
}

/* Producer side (FIFO reader thread / JNI). Returns frames written. */
static size_t ring_write(archbox_ring_t *ring, const int16_t *frames,
                         size_t frame_count) {
  if (!ring->samples || ring->channels <= 0) return 0;
  size_t head = atomic_load_explicit(&ring->head, memory_order_relaxed);
  size_t tail = atomic_load_explicit(&ring->tail, memory_order_acquire);
  size_t avail = ring->capacity_frames - (head - tail);
  size_t n = frame_count < avail ? frame_count : avail;
  if (n == 0) return 0;

  size_t idx = head & ring->mask;
  size_t first = ring->capacity_frames - idx;
  if (first > n) first = n;
  memcpy(&ring->samples[idx * (size_t)ring->channels], frames,
         first * (size_t)ring->channels * sizeof(int16_t));
  if (n > first) {
    memcpy(ring->samples, frames + first * (size_t)ring->channels,
           (n - first) * (size_t)ring->channels * sizeof(int16_t));
  }
  atomic_store_explicit(&ring->head, head + n, memory_order_release);
  return n;
}

/* Consumer side (AAudio callback only). Returns frames read. */
static size_t ring_read(archbox_ring_t *ring, int16_t *out, size_t frame_count) {
  size_t tail = atomic_load_explicit(&ring->tail, memory_order_relaxed);
  size_t head = atomic_load_explicit(&ring->head, memory_order_acquire);
  size_t avail = head - tail;
  size_t n = frame_count < avail ? frame_count : avail;
  if (n == 0) return 0;

  size_t idx = tail & ring->mask;
  size_t first = ring->capacity_frames - idx;
  if (first > n) first = n;
  memcpy(out, &ring->samples[idx * (size_t)ring->channels],
         first * (size_t)ring->channels * sizeof(int16_t));
  if (n > first) {
    memcpy(out + first * (size_t)ring->channels, ring->samples,
           (n - first) * (size_t)ring->channels * sizeof(int16_t));
  }
  atomic_store_explicit(&ring->tail, tail + n, memory_order_release);
  return n;
}

/* ------------------------------------------------------------- AAudio --- */

#ifdef ARCHBOX_AUDIO_TEST
static double g_sine_phase; /* callback thread only */
static double g_sine_step;
#endif

static aaudio_data_callback_result_t sink_callback(AAudioStream *stream,
                                                     void *user_data,
                                                     void *audio_data,
                                                     int32_t num_frames) {
  (void)stream;
  (void)user_data;
  if (num_frames <= 0) return AAUDIO_CALLBACK_RESULT_CONTINUE;

  int16_t *out = (int16_t *)audio_data;
  int channels = atomic_load(&g_channels_atomic);
  if (channels <= 0) channels = ARCHBOX_AUDIO_DEFAULT_CHANNELS;

  size_t got = ring_read(&g_ring, out, (size_t)num_frames);
  size_t missing = (size_t)num_frames - got;

  if (missing > 0) {
#ifdef ARCHBOX_AUDIO_TEST
    /* Smoke test tone: fill the gap with a quiet 440 Hz sine. */
    double step = g_sine_step;
    double phase = g_sine_phase;
    const double amp = 0.25 * 32767.0;
    for (size_t i = got; i < (size_t)num_frames; i++) {
      int16_t v = (int16_t)lrint(amp * sin(phase));
      phase += step;
      if (phase >= 2.0 * M_PI) phase -= 2.0 * M_PI;
      for (int c = 0; c < channels; c++) out[i * (size_t)channels + c] = v;
    }
    g_sine_phase = phase;
#else
    memset(out + got * (size_t)channels, 0,
           missing * (size_t)channels * sizeof(int16_t));
#endif
  }
  return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

int archbox_audio_start(int sample_rate, int channels) {
  if (atomic_load(&g_started)) return 0;
  if (sample_rate <= 0) sample_rate = ARCHBOX_AUDIO_DEFAULT_SAMPLE_RATE;
  if (channels != 1 && channels != 2) channels = ARCHBOX_AUDIO_DEFAULT_CHANNELS;

  if (!g_ring.samples) {
    int rc = ring_init(&g_ring, ARCHBOX_AUDIO_RING_FRAMES, channels);
    if (rc != 0) return rc;
  } else if (g_ring.channels != channels) {
    ring_destroy(&g_ring);
    int rc = ring_init(&g_ring, ARCHBOX_AUDIO_RING_FRAMES, channels);
    if (rc != 0) return rc;
  }
  ring_reset(&g_ring);
  atomic_store(&g_channels_atomic, channels);
  atomic_store(&g_sample_rate_atomic, sample_rate);
#ifdef ARCHBOX_AUDIO_TEST
  g_sine_phase = 0.0;
  g_sine_step = 2.0 * M_PI * 440.0 / (double)sample_rate;
#endif

  AAudioStreamBuilder *builder = NULL;
  aaudio_result_t rc = AAudio_createStreamBuilder(&builder);
  if (rc != AAUDIO_OK) return (int)rc;

  AAudioStreamBuilder_setDirection(builder, AAUDIO_DIRECTION_OUTPUT);
  AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
  /* setChannelCount is the API-26 spelling; setChannelMask needs API 32. */
  AAudioStreamBuilder_setChannelCount(builder, channels);
  AAudioStreamBuilder_setSampleRate(builder, sample_rate);
  AAudioStreamBuilder_setSharingMode(builder, AAUDIO_SHARING_MODE_SHARED);
  AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
  AAudioStreamBuilder_setDataCallback(builder, sink_callback, NULL);

  rc = AAudioStreamBuilder_openStream(builder, &g_stream);
  AAudioStreamBuilder_delete(builder);
  if (rc != AAUDIO_OK) {
    g_stream = NULL;
    LOGE("AAudio open failed: %d", (int)rc);
    return (int)rc;
  }
  rc = AAudioStream_requestStart(g_stream);
  if (rc != AAUDIO_OK) {
    LOGE("AAudio start failed: %d", (int)rc);
    AAudioStream_close(g_stream);
    g_stream = NULL;
    return (int)rc;
  }
  atomic_store(&g_started, 1);
  LOGI("AAudio sink started: %d Hz, %d ch, I16", sample_rate, channels);
  return 0;
}

void archbox_audio_stop(void) {
  if (!atomic_load(&g_started) && !g_stream) return;
  atomic_store(&g_started, 0);
  if (g_stream) {
    AAudioStream_requestStop(g_stream);
    AAudioStream_close(g_stream);
    g_stream = NULL;
  }
  if (g_ring.samples) ring_reset(&g_ring);
  LOGI("AAudio sink stopped");
}

int archbox_audio_is_started(void) { return atomic_load(&g_started); }

long archbox_audio_write_pcm(const int16_t *frames, size_t frame_count) {
  if (!frames) return -1;
  if (!g_ring.samples) return -1; /* not started yet; caller drops or retries */
  return (long)ring_write(&g_ring, frames, frame_count);
}

/*
 * TODO(M7-2): FIFO reader thread goes here.
 *   static void *fifo_reader_main(void *arg) { open(<fifo>, O_RDONLY);
 *     loop: read() chunk -> archbox_audio_write_pcm(); EOF -> reopen. }
 *   archbox_audio_start_fifo_reader(const char *fifo_path);
 *   archbox_audio_stop_fifo_reader(void);
 * Deliberately not stubbed with a fake body: an empty loop that silently
 * discards PCM would look "working" while producing only silence.
 */

/* ----------------------------------------------------------------- JNI -- */

JNIEXPORT jint JNICALL Java_com_archbox_audio_AudioBridge_nativeStart(
    JNIEnv *env, jclass clazz, jint sample_rate, jint channels) {
  (void)env;
  (void)clazz;
  return (jint)archbox_audio_start((int)sample_rate, (int)channels);
}

JNIEXPORT jint JNICALL Java_com_archbox_audio_AudioBridge_nativeStop(
    JNIEnv *env, jclass clazz) {
  (void)env;
  (void)clazz;
  archbox_audio_stop();
  return 0;
}

JNIEXPORT jboolean JNICALL Java_com_archbox_audio_AudioBridge_nativeIsStarted(
    JNIEnv *env, jclass clazz) {
  (void)env;
  (void)clazz;
  return archbox_audio_is_started() ? JNI_TRUE : JNI_FALSE;
}

/* data: s16le interleaved bytes. Returns frames written (0 if not started). */
JNIEXPORT jint JNICALL Java_com_archbox_audio_AudioBridge_nativeWritePcmBytes(
    JNIEnv *env, jclass clazz, jbyteArray data) {
  (void)clazz;
  if (!data) return 0;
  int channels = atomic_load(&g_channels_atomic);
  if (channels <= 0) channels = ARCHBOX_AUDIO_DEFAULT_CHANNELS;

  jsize len = (*env)->GetArrayLength(env, data);
  size_t total_frames = (size_t)(len / (2 * channels));
  if (total_frames == 0) return 0;

  /* GetArrayLength already done above: keep other JNI out of the critical section. */
  jbyte *bytes = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
  if (!bytes) return 0;
  /* Chunk through a stack buffer: byte* is not guaranteed 2-byte aligned. */
  int16_t buf[1024];
  size_t done = 0;
  const jbyte *p = bytes;
  while (done < total_frames) {
    size_t chunk = total_frames - done;
    if (chunk > 1024 / (size_t)channels) chunk = 1024 / (size_t)channels;
    memcpy(buf, p, chunk * (size_t)channels * sizeof(int16_t));
    long w = archbox_audio_write_pcm(buf, chunk);
    if (w <= 0) break;
    done += (size_t)w;
    p += (size_t)w * (size_t)channels * sizeof(int16_t);
    if ((size_t)w < chunk) break; /* ring full: short write, drop the rest */
  }
  (*env)->ReleasePrimitiveArrayCritical(env, data, bytes, 0);
  return (jint)done;
}

/* data: interleaved shorts. Returns frames written (0 if not started). */
JNIEXPORT jint JNICALL Java_com_archbox_audio_AudioBridge_nativeWritePcmShorts(
    JNIEnv *env, jclass clazz, jshortArray data) {
  (void)clazz;
  if (!data) return 0;
  int channels = atomic_load(&g_channels_atomic);
  if (channels <= 0) channels = ARCHBOX_AUDIO_DEFAULT_CHANNELS;

  jsize len = (*env)->GetArrayLength(env, data);
  jshort *shorts = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
  if (!shorts) return 0;
  long w = archbox_audio_write_pcm((const int16_t *)shorts,
                                   (size_t)(len / channels));
  (*env)->ReleasePrimitiveArrayCritical(env, data, shorts, 0);
  return (jint)(w > 0 ? w : 0);
}

/* Creates the pipe-sink FIFO (0600) if missing. 0 ok, -errno otherwise. */
JNIEXPORT jint JNICALL Java_com_archbox_audio_AudioBridge_nativePrepareFifo(
    JNIEnv *env, jclass clazz, jstring path) {
  (void)clazz;
  if (!path) return -EINVAL;
  const char *cpath = (*env)->GetStringUTFChars(env, path, NULL);
  if (!cpath) return -ENOMEM;

  struct stat st;
  jint result = 0;
  if (stat(cpath, &st) == 0) {
    if (!S_ISFIFO(st.st_mode)) {
      LOGE("prepareFifo: %s exists and is not a FIFO", cpath);
      result = -EEXIST;
    }
  } else if (mkfifo(cpath, 0600) != 0) {
    result = -(jint)errno;
    LOGE("prepareFifo: mkfifo(%s) failed: %s", cpath, strerror(errno));
  }
  (*env)->ReleaseStringUTFChars(env, path, cpath);
  return result;
}

/*
 * TODO(M7-3): launch the bundled Android pulseaudio daemon as a host child
 * process and return 0 once its socket accepts connections. Intended impl:
 *   argv = { daemon_path,
 *            "--daemonize=no", "--exit-idle-time=-1",
 *            "--log-target=file:<log_path>", "--log-level=warn",
 *            "-n",  // don't load system default.pa
 *            "-L", "module-native-protocol-unix socket=<socket> auth-anonymous=1",
 *            "-L", "module-pipe-sink file=<fifo> sink_name=archbox format=s16le"
 *                 " rate=48000 channels=2 channel_map=front-left,front-right",
 *            "-L", "module-set-default-sink sink=archbox" }
 *   fork()+execv() (never system()), keep pid for archbox_audio_stop daemon
 *   teardown, waitpid() on stop. Daemon binary packaging itself is TODO(M7-3)
 *   in the app build (see DESIGN.md step 3) — until then this honestly
 *   returns -ENOSYS instead of pretending to start something.
 */
JNIEXPORT jint JNICALL Java_com_archbox_audio_AudioBridge_nativeStartPulseDaemon(
    JNIEnv *env, jclass clazz, jstring daemon_path, jstring socket_path,
    jstring fifo_path, jstring log_path) {
  (void)clazz;
  const char *d = (*env)->GetStringUTFChars(env, daemon_path, NULL);
  const char *s = (*env)->GetStringUTFChars(env, socket_path, NULL);
  const char *f = (*env)->GetStringUTFChars(env, fifo_path, NULL);
  const char *l = (*env)->GetStringUTFChars(env, log_path, NULL);
  LOGE("TODO(M7-3): pulseaudio daemon not launched yet "
       "(daemon=%s socket=%s fifo=%s log=%s)",
       d ? d : "?", s ? s : "?", f ? f : "?", l ? l : "?");
  if (d) (*env)->ReleaseStringUTFChars(env, daemon_path, d);
  if (s) (*env)->ReleaseStringUTFChars(env, socket_path, s);
  if (f) (*env)->ReleaseStringUTFChars(env, fifo_path, f);
  if (l) (*env)->ReleaseStringUTFChars(env, log_path, l);
  return -ENOSYS;
}
