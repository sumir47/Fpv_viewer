// kepyur_jni.cpp - Native C++20 JNI bridge wrapping gilankpam/kepyur (GPL-2.0)
// Two-thread demod/decode pipeline with SPSC rings, auto carrier-offset tracking,
// and low-latency RGBA strip output modeled after abdukir/mi9-wifi-fpv/rx/fpvrx.cpp.

#include <jni.h>
#include <android/log.h>
#include <time.h>

#include <algorithm>
#include <atomic>
#include <cmath>
#include <complex>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <unistd.h>
#include <vector>

#include "video.h"

#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, "kepyur_fpv", __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "kepyur_fpv", __VA_ARGS__)

using cf = kp::cf;

static inline double now_mono() {
  struct timespec t{};
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec + t.tv_nsec * 1e-9;
}

template <class T>
struct Spsc {
  std::vector<T> b;
  size_t mask;
  alignas(64) std::atomic<size_t> w{0};
  alignas(64) std::atomic<size_t> r{0};

  explicit Spsc(size_t n_pow2) : b(n_pow2), mask(n_pow2 - 1) {}

  size_t free_space() const {
    const size_t wr = w.load(std::memory_order_relaxed);
    const size_t rd = r.load(std::memory_order_acquire);
    return b.size() - (wr - rd);
  }

  size_t push(const T *p, size_t n) {
    const size_t wr = w.load(std::memory_order_relaxed);
    const size_t rd = r.load(std::memory_order_acquire);
    const size_t fr = b.size() - (wr - rd);
    if (n > fr) n = fr;
    if (n == 0) return 0;
    const size_t idx = wr & mask;
    const size_t first = std::min(n, b.size() - idx);
    std::memcpy(b.data() + idx, p, first * sizeof(T));
    if (n > first) {
      std::memcpy(b.data(), p + first, (n - first) * sizeof(T));
    }
    w.store(wr + n, std::memory_order_release);
    return n;
  }

  size_t pop(T *p, size_t n) {
    const size_t rd = r.load(std::memory_order_relaxed);
    const size_t wr = w.load(std::memory_order_acquire);
    const size_t avail = wr - rd;
    if (n > avail) n = avail;
    if (n == 0) return 0;
    const size_t idx = rd & mask;
    const size_t first = std::min(n, b.size() - idx);
    std::memcpy(p, b.data() + idx, first * sizeof(T));
    if (n > first) {
      std::memcpy(p + first, b.data(), (n - first) * sizeof(T));
    }
    r.store(rd + n, std::memory_order_release);
    return n;
  }

  void clear() {
    r.store(w.load(std::memory_order_acquire), std::memory_order_release);
  }
};

static double mean_freq_hz(const cf *x, size_t n, double fs) {
  if (n < 2) return 0.0;
  double acc = 0.0;
  for (size_t i = 1; i < n; i++) {
    acc += std::arg(x[i] * std::conj(x[i - 1]));
  }
  return acc / static_cast<double>(n - 1) * fs / (2.0 * M_PI);
}

struct RxEngine {
  double fs;
  std::atomic<bool> stop{false};
  std::atomic<bool> autoShift{true};
  std::atomic<bool> shiftChanged{false};
  std::atomic<bool> resetShiftMeas{true};
  std::atomic<double> wantShiftHz{0.0};
  std::atomic<double> rmsCounts{0.0};
  std::atomic<double> clipFrac{0.0};
  std::atomic<uint64_t> droppedSamples{0};

  Spsc<cf> iqRing;
  Spsc<float> discRing;

  kp::FrontEnd fe;

  std::mutex fbMutex;
  std::vector<uint8_t> fbRgba;
  int fbW = 0;
  int fbH = 0;
  uint64_t fbSeq = 0;
  uint64_t fbStripSeq = 0;
  double latMs = 0.0;

  std::thread demodThread;
  std::thread decodeThread;

  RxEngine(double fsIn, int stdForce, bool colour, bool comb, bool smoothLines, bool strips)
      : fs(fsIn),
        iqRing(1u << 22),     // ~4M complex samples (~200 ms at 20 MSPS)
        discRing(1u << 21),   // ~2M float samples (~100 ms at 20 MSPS)
        fe(fsIn, 0.0,
           [this](const kp::Frame &f) { onFrame(f); },
           makeDecoderOpts(stdForce, colour),
           makePictureOpts(comb, smoothLines, strips)) {
    demodThread = std::thread([this] { runDemod(); });
    decodeThread = std::thread([this] { runDecode(); });
    LOGI("RxEngine started: fs=%.1f MSPS std=%d colour=%d comb=%d smooth=%d strips=%d",
         fsIn / 1e6, stdForce, colour ? 1 : 0, comb ? 1 : 0, smoothLines ? 1 : 0, strips ? 1 : 0);
  }

  ~RxEngine() {
    stop.store(true, std::memory_order_release);
    if (demodThread.joinable()) demodThread.join();
    if (decodeThread.joinable()) decodeThread.join();
    LOGI("RxEngine stopped (dropped=%llu)",
         static_cast<unsigned long long>(droppedSamples.load()));
  }

  static kp::DecoderOpts makeDecoderOpts(int stdForce, bool colour) {
    kp::DecoderOpts o{};
    o.width = 720;
    o.fields = true;
    o.std_force = stdForce;
    o.colour = colour;
    o.follow_levels = true;
    o.flywheel = true;
    o.hold = true;
    o.coast = true;
    o.coast_s = 5.0;
    o.channel_filter = true;
    o.filter_colour = true;
    return o;
  }

  static kp::PictureOpts makePictureOpts(bool comb, bool smoothLines, bool strips) {
    kp::PictureOpts p{};
    p.comb = comb;
    p.smooth_lines = smoothLines;
    p.strips = strips;
    return p;
  }

  void onFrame(const kp::Frame &f) {
    if (!f.data || f.width <= 0 || f.height <= 0) return;
    std::lock_guard<std::mutex> lock(fbMutex);
    const size_t stride = static_cast<size_t>(f.width) * 4;
    if (fbW != f.width || fbH != f.height) {
      fbW = f.width;
      fbH = f.height;
      fbRgba.assign(stride * static_cast<size_t>(fbH), 0);
    }
    const int y0 = std::max(0, std::min(fbH, f.y0));
    const int y1 = std::max(y0, std::min(fbH, f.y1));
    if (y1 > y0) {
      const size_t off = static_cast<size_t>(y0) * stride;
      const size_t bytes = static_cast<size_t>(y1 - y0) * stride;
      std::memcpy(fbRgba.data() + off, f.data + off, bytes);
    }
    if (f.times.t_last > 0.0) {
      latMs = (now_mono() - f.times.t_last) * 1000.0;
    }
    fbStripSeq++;
    if (f.finished()) {
      fbSeq++;
    }
  }

  void runDemod() {
    std::vector<cf> x(16384);
    std::vector<float> d;
    std::vector<cf> meas;
    meas.reserve(1000000);
    double measAt = 0.0;
    uint64_t tick = 0;
    kp::DecoderStats st{};
    const size_t measTarget = static_cast<size_t>(std::min(2.0e6, fs * 0.08));

    while (!stop.load(std::memory_order_acquire)) {
      const size_t n = iqRing.pop(x.data(), x.size());
      if (n == 0) {
        usleep(200);
        continue;
      }

      if (resetShiftMeas.exchange(false, std::memory_order_acq_rel)) {
        meas.clear();
        measAt = 0.0;
      }

      if (autoShift.load(std::memory_order_relaxed)) {
        const double t = now_mono();
        if (meas.size() < measTarget &&
            (measAt == 0.0 || (t - measAt > 2.0 && (!meas.empty() || st.acquiring)))) {
          const size_t take = std::min(n, measTarget - meas.size());
          meas.insert(meas.end(), x.begin(), x.begin() + take);
          if (meas.size() >= measTarget) {
            const double f = mean_freq_hz(meas.data(), meas.size(), fs);
            if (std::fabs(f) < 0.4 * fs) {
              wantShiftHz.store(f, std::memory_order_relaxed);
              shiftChanged.store(true, std::memory_order_release);
            }
            meas.clear();
            measAt = t;
          }
        }
      }

      if (shiftChanged.exchange(false, std::memory_order_acq_rel)) {
        fe.set_shift(wantShiftHz.load(std::memory_order_relaxed));
      }

      fe.demod(x.data(), n, d);
      if ((++tick & 31u) == 1u) {
        st = fe.stats();
      }

      size_t off = 0;
      while (off < d.size() && !stop.load(std::memory_order_acquire)) {
        const size_t pushed = discRing.push(d.data() + off, d.size() - off);
        off += pushed;
        if (pushed == 0) {
          usleep(100);
        }
      }
    }
  }

  void runDecode() {
    std::vector<float> d(8192);
    while (!stop.load(std::memory_order_acquire)) {
      d.resize(8192);
      const size_t n = discRing.pop(d.data(), d.size());
      if (n == 0) {
        usleep(200);
        continue;
      }
      d.resize(n);
      fe.decode(d, now_mono());
    }
  }

  void feedBytes(const int8_t *raw, int byteLen) {
    const int n = byteLen / 2;
    if (n <= 0) return;

    // Convert int8 I/Q -> float complex [-1..1] with block DC removal
    constexpr float kInv128 = 1.0f / 128.0f;
    double sumR = 0.0, sumI = 0.0, sumPow = 0.0;
    int clips = 0;
    for (int i = 0; i < n; i++) {
      const int bi = raw[i * 2];
      const int bq = raw[i * 2 + 1];
      sumR += bi;
      sumI += bq;
      sumPow += static_cast<double>(bi * bi + bq * bq);
      if (bi >= 126 || bi <= -126 || bq >= 126 || bq <= -126) clips++;
    }
    const float meanR = static_cast<float>(sumR / n);
    const float meanI = static_cast<float>(sumI / n);
    rmsCounts.store(std::sqrt(sumPow / (2.0 * n)), std::memory_order_relaxed);
    clipFrac.store(static_cast<double>(clips) / n, std::memory_order_relaxed);

    thread_local std::vector<cf> tmp;
    if (tmp.size() < static_cast<size_t>(n)) tmp.resize(static_cast<size_t>(n));
    for (int i = 0; i < n; i++) {
      tmp[i] = cf((raw[i * 2] - meanR) * kInv128, (raw[i * 2 + 1] - meanI) * kInv128);
    }

    const size_t pushed = iqRing.push(tmp.data(), static_cast<size_t>(n));
    if (pushed < static_cast<size_t>(n)) {
      droppedSamples.fetch_add(static_cast<size_t>(n) - pushed, std::memory_order_relaxed);
    }
  }
};

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeCreate(
    JNIEnv *, jclass, jdouble sampleRateHz, jint stdForce,
    jboolean colour, jboolean comb, jboolean smoothLines, jboolean strips) {
  auto *eng = new RxEngine(
      sampleRateHz, stdForce, colour == JNI_TRUE,
      comb == JNI_TRUE, smoothLines == JNI_TRUE, strips == JNI_TRUE);
  return reinterpret_cast<jlong>(eng);
}

JNIEXPORT void JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeDestroy(
    JNIEnv *, jclass, jlong handle) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  delete eng;
}

JNIEXPORT void JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeFeedIq(
    JNIEnv *env, jclass, jlong handle, jbyteArray iqBytes, jint byteLen) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  if (!eng || !iqBytes || byteLen < 2) return;
  const jsize cap = env->GetArrayLength(iqBytes);
  const int len = std::min(static_cast<int>(cap), static_cast<int>(byteLen));
  jbyte *ptr = env->GetByteArrayElements(iqBytes, nullptr);
  if (!ptr) return;
  eng->feedBytes(reinterpret_cast<const int8_t *>(ptr), len);
  env->ReleaseByteArrayElements(iqBytes, ptr, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeSetShift(
    JNIEnv *, jclass, jlong handle, jdouble shiftHz, jboolean autoMode) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  if (!eng) return;
  eng->autoShift.store(autoMode == JNI_TRUE, std::memory_order_relaxed);
  eng->wantShiftHz.store(shiftHz, std::memory_order_relaxed);
  eng->shiftChanged.store(true, std::memory_order_release);
  if (autoMode == JNI_TRUE) {
    eng->resetShiftMeas.store(true, std::memory_order_release);
  }
}

JNIEXPORT void JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeSetPictureOpts(
    JNIEnv *, jclass, jlong handle, jboolean comb, jboolean smoothLines, jboolean strips) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  if (!eng) return;
  eng->fe.set_picture(RxEngine::makePictureOpts(
      comb == JNI_TRUE, smoothLines == JNI_TRUE, strips == JNI_TRUE));
}

// Copies the latest RGBA frame into outRgba (direct ByteBuffer) if size fits.
// Returns 1 if a new frame/strip was copied, 0 if unchanged, -1 if buffer too small.
// seqOut (length >= 1): updated fbStripSeq atomically read under lock.
// metaOut (length >= 12):
//  [0]=width, [1]=height, [2]=frameSeq, [3]=acquiring, [4]=colour,
//  [5]=stdCode (0=auto/?,1=NTSC,2=PAL), [6]=lockPct*10, [7]=lineUs*1000,
//  [8]=syncSnr*10, [9]=shiftKHz, [10]=rms*10, [11]=clipPct*100
JNIEXPORT jint JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativePollFrame(
    JNIEnv *env, jclass, jlong handle, jlong lastStripSeq,
    jobject outRgba, jintArray metaOut, jlongArray seqOut) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  if (!eng) return 0;

  const auto st = eng->fe.stats();
  jint meta[12]{};
  int stdCode = 0;
  if (st.std_name) {
    if (std::strcmp(st.std_name, "NTSC") == 0) stdCode = 1;
    else if (std::strcmp(st.std_name, "PAL") == 0) stdCode = 2;
  }

  jint ret = 0;
  jlong curSeq = lastStripSeq;
  {
    std::lock_guard<std::mutex> lock(eng->fbMutex);
    meta[0] = eng->fbW;
    meta[1] = eng->fbH;
    meta[2] = static_cast<jint>(eng->fbSeq & 0x7FFFFFFF);
    curSeq = static_cast<jlong>(eng->fbStripSeq);

    if (eng->fbW > 0 && eng->fbH > 0 &&
        static_cast<uint64_t>(lastStripSeq) != eng->fbStripSeq) {
      const size_t need = eng->fbRgba.size();
      void *dst = outRgba ? env->GetDirectBufferAddress(outRgba) : nullptr;
      const jlong cap = outRgba ? env->GetDirectBufferCapacity(outRgba) : 0;
      if (dst && cap >= static_cast<jlong>(need)) {
        std::memcpy(dst, eng->fbRgba.data(), need);
        ret = 1;
      } else {
        ret = -1; // caller should reallocate ByteBuffer to meta[0]*meta[1]*4
      }
    }
  }
  if (seqOut && env->GetArrayLength(seqOut) >= 1 && ret == 1) {
    env->SetLongArrayRegion(seqOut, 0, 1, &curSeq);
  }

  meta[3] = st.acquiring ? 1 : 0;
  meta[4] = st.colour ? 1 : 0;
  meta[5] = stdCode;
  meta[6] = static_cast<jint>(std::lround(st.lock_recent * 1000.0f));
  meta[7] = static_cast<jint>(std::lround(st.line_us * 1000.0));
  meta[8] = static_cast<jint>(std::lround(st.sync_snr * 10.0f));
  meta[9] = static_cast<jint>(std::lround(eng->wantShiftHz.load(std::memory_order_relaxed) / 1000.0));
  meta[10] = static_cast<jint>(std::lround(eng->rmsCounts.load(std::memory_order_relaxed) * 10.0));
  meta[11] = static_cast<jint>(std::lround(eng->clipFrac.load(std::memory_order_relaxed) * 10000.0));

  if (metaOut && env->GetArrayLength(metaOut) >= 12) {
    env->SetIntArrayRegion(metaOut, 0, 12, meta);
  }
  return ret;
}

JNIEXPORT jlong JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeGetStripSeq(
    JNIEnv *, jclass, jlong handle) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  if (!eng) return 0;
  std::lock_guard<std::mutex> lock(eng->fbMutex);
  return static_cast<jlong>(eng->fbStripSeq);
}

JNIEXPORT jlong JNICALL
Java_com_fpvviewer_hackrf_KepyurNative_nativeGetDropped(
    JNIEnv *, jclass, jlong handle) {
  auto *eng = reinterpret_cast<RxEngine *>(handle);
  return eng ? static_cast<jlong>(eng->droppedSamples.load(std::memory_order_relaxed)) : 0;
}

} // extern "C"
