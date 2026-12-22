#include "OboeThreeChannelEngine.h"

#include <cmath>
#include <cstdlib>
#include <ctime>

namespace {
constexpr double kTwoPi = 6.28318530717958647692;
constexpr int64_t kDriftWindowNs = 8000000000LL; // 8 seconds
constexpr int32_t kDriftDeadbandPpm = 150;

int64_t monotonicNowNs() {
    struct timespec ts {};
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<int64_t>(ts.tv_sec) * 1000000000LL + static_cast<int64_t>(ts.tv_nsec);
}
} // namespace

OboeThreeChannelEngine::OboeThreeChannelEngine() {
    for (int i = 0; i < 3; ++i) {
        toneOn_[i].store(false, std::memory_order_relaxed);
    }
}

OboeThreeChannelEngine::~OboeThreeChannelEngine() {
    stop();
}

bool OboeThreeChannelEngine::start(int32_t sampleRate, int32_t framesPerBurst, int32_t mediaBufferMs) {
    if (running_.load(std::memory_order_acquire)) {
        return true;
    }

    sampleRate_ = (sampleRate >= 16000 && sampleRate <= 48000) ? sampleRate : 48000;
    const int32_t clampedMs = (mediaBufferMs >= 220 && mediaBufferMs <= 500) ? mediaBufferMs : 260;
    const int32_t safeBurst = (framesPerBurst >= 64 && framesPerBurst <= 2048) ? framesPerBurst : 256;

    for (int i = 0; i < 3; ++i) {
        rings_[i].clear();
    }

    oboe::AudioStreamBuilder builder;
    // CRITICAL API 27 TS7 RULE: Explicitly force OpenSL ES (never AAudio on Android 8.1).
    builder.setAudioApi(oboe::AudioApi::OpenSLES)
           ->setDirection(oboe::Direction::Output)
           ->setPerformanceMode(oboe::PerformanceMode::None) // Avoid Cortex-A7 FAST-mixer underruns
           ->setSharingMode(oboe::SharingMode::Shared)
           ->setFormat(oboe::AudioFormat::I16)
           ->setChannelCount(oboe::ChannelCount::Stereo)
           ->setSampleRate(sampleRate_)
           ->setFramesPerDataCallback(safeBurst)
           ->setDataCallback(this);

    oboe::Result result = builder.openStream(stream_);
    if (result != oboe::Result::OK || !stream_) {
        stream_.reset();
        return false;
    }

    const int32_t targetFrames = (sampleRate_ * clampedMs) / 1000;
    stream_->setBufferSizeInFrames(targetFrames);
    bufferFrames_ = stream_->getBufferSizeInFrames();

    framesRendered_ = 0;
    windowStartNs_ = monotonicNowNs();
    windowStartFrames_ = 0;
    driftPpm_.store(0, std::memory_order_relaxed);
    duck_ = 1.0f;
    currentDuck_.store(1.0f, std::memory_order_relaxed);

    result = stream_->requestStart();
    if (result != oboe::Result::OK) {
        stream_->close();
        stream_.reset();
        return false;
    }

    running_.store(true, std::memory_order_release);
    return true;
}

void OboeThreeChannelEngine::stop() {
    running_.store(false, std::memory_order_release);
    for (int i = 0; i < 3; ++i) {
        toneOn_[i].store(false, std::memory_order_relaxed);
        rings_[i].clear();
    }
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
    currentDuck_.store(1.0f, std::memory_order_relaxed);
}

void OboeThreeChannelEngine::setTestToneChannel(int channel, bool enabled) {
    if (channel >= 1 && channel <= 3) {
        toneOn_[channel - 1].store(enabled, std::memory_order_relaxed);
    }
}

int32_t OboeThreeChannelEngine::pushPcm(int channel, const int16_t* stereoSamples, int32_t frames, int32_t srcSampleRate) {
    if (channel < 1 || channel > 3 || !stereoSamples || frames <= 0 || srcSampleRate <= 0) {
        return 0;
    }
    RingChannel& ring = rings_[channel - 1];
    uint32_t w = ring.writeIdx.load(std::memory_order_relaxed);
    const uint32_t r = ring.readIdx.load(std::memory_order_acquire);
    int32_t freeFrames = RingChannel::kCapacityFrames - static_cast<int32_t>(w - r) - 1;
    if (freeFrames <= 0) return 0;

    // Lightweight linear resampler to match runtime-detected native HAL sample rate
    const double step = static_cast<double>(srcSampleRate) / static_cast<double>(sampleRate_);
    double pos = ring.resampleFrac;
    int32_t pushed = 0;

    while (pos < frames && pushed < freeFrames) {
        const int32_t i0 = static_cast<int32_t>(pos);
        const int32_t i1 = (i0 + 1 < frames) ? (i0 + 1) : i0;
        const float frac = static_cast<float>(pos - i0);

        const float l0 = stereoSamples[i0 * 2];
        const float r0 = stereoSamples[i0 * 2 + 1];
        const float l1 = stereoSamples[i1 * 2];
        const float r1 = stereoSamples[i1 * 2 + 1];

        const uint32_t dst = (w & RingChannel::kMask) * 2;
        ring.data[dst] = static_cast<int16_t>(l0 + (l1 - l0) * frac);
        ring.data[dst + 1] = static_cast<int16_t>(r0 + (r1 - r0) * frac);

        ++w;
        ++pushed;
        pos += step;
    }

    ring.resampleFrac = pos - frames;
    if (ring.resampleFrac < 0.0) ring.resampleFrac = 0.0;
    ring.writeIdx.store(w, std::memory_order_release);
    return pushed;
}

int32_t OboeThreeChannelEngine::getUnderruns() const {
    if (!stream_) return 0;
    auto xruns = stream_->getXRunCount();
    return xruns ? xruns.value() : 0;
}

oboe::DataCallbackResult OboeThreeChannelEngine::onAudioReady(
    oboe::AudioStream* /*stream*/,
    void* audioData,
    int32_t numFrames
) {
    auto* out = static_cast<int16_t*>(audioData);
    const bool t1 = toneOn_[0].load(std::memory_order_relaxed);
    const bool t2 = toneOn_[1].load(std::memory_order_relaxed);
    const bool t3 = toneOn_[2].load(std::memory_order_relaxed);

    const bool hasMedia = t1 || rings_[0].available() > 0;
    const bool hasNav = t2 || rings_[1].available() > 0;
    const bool hasVoice = t3 || rings_[2].available() > 0;

    const float targetDuck = hasVoice ? 0.08f : (hasNav ? 0.25f : 1.0f);
    const double inc[3] = {
        kTwoPi * 261.63 / sampleRate_,
        kTwoPi * 659.25 / sampleRate_,
        kTwoPi * 440.00 / sampleRate_
    };

    for (int32_t i = 0; i < numFrames; ++i) {
        duck_ += (targetDuck - duck_) * 0.004f;
        float mixL = 0.0f;
        float mixR = 0.0f;

        // Drain real PCM rings (Ch1 Media, Ch2 Nav, Ch3 Voice)
        for (int ch = 0; ch < 3; ++ch) {
            RingChannel& ring = rings_[ch];
            const uint32_t r = ring.readIdx.load(std::memory_order_relaxed);
            const uint32_t w = ring.writeIdx.load(std::memory_order_acquire);
            if (r != w) {
                const uint32_t src = (r & RingChannel::kMask) * 2;
                const float gain = (ch == 0) ? duck_ : 1.0f;
                mixL += (ring.data[src] / 32768.0f) * gain;
                mixR += (ring.data[src + 1] / 32768.0f) * gain;
                ring.readIdx.store(r + 1, std::memory_order_release);
            }
        }

        // Diagnostic test tones (only when activated inside Advanced Diagnostics)
        if (t1) {
            const float s = static_cast<float>(std::sin(phase_[0]) * 0.22 * duck_);
            mixL += s; mixR += s;
            phase_[0] += inc[0];
            if (phase_[0] > kTwoPi) phase_[0] -= kTwoPi;
        }
        if (t2) {
            const bool on = ((framesRendered_ + i) % (sampleRate_ / 2)) < (sampleRate_ / 3);
            const float s = static_cast<float>(std::sin(phase_[1]) * (on ? 0.24 : 0.02));
            mixL += s; mixR += s;
            phase_[1] += inc[1];
            if (phase_[1] > kTwoPi) phase_[1] -= kTwoPi;
        }
        if (t3) {
            const float s = static_cast<float>(std::sin(phase_[2]) * 0.20);
            mixL += s; mixR += s;
            phase_[2] += inc[2];
            if (phase_[2] > kTwoPi) phase_[2] -= kTwoPi;
        }

        if (mixL > 0.98f) mixL = 0.98f; else if (mixL < -0.98f) mixL = -0.98f;
        if (mixR > 0.98f) mixR = 0.98f; else if (mixR < -0.98f) mixR = -0.98f;

        out[i * 2] = static_cast<int16_t>(mixL * 32767.0f);
        out[i * 2 + 1] = static_cast<int16_t>(mixR * 32767.0f);
    }

    (void)hasMedia;
    framesRendered_ += numFrames;
    currentDuck_.store(duck_, std::memory_order_relaxed);

    const int64_t nowNs = monotonicNowNs();
    const int64_t elapsedNs = nowNs - windowStartNs_;
    if (elapsedNs >= kDriftWindowNs) {
        const double expected = static_cast<double>(elapsedNs) * sampleRate_ / 1e9;
        const double actual = static_cast<double>(framesRendered_ - windowStartFrames_);
        const int32_t rawPpm = static_cast<int32_t>((actual - expected) / expected * 1e6);
        driftPpm_.store((std::abs(rawPpm) < kDriftDeadbandPpm) ? 0 : rawPpm, std::memory_order_relaxed);
        windowStartNs_ = nowNs;
        windowStartFrames_ = framesRendered_;
    }

    return oboe::DataCallbackResult::Continue;
}
