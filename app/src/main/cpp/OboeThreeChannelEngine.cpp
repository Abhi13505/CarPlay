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

    oboe::AudioStreamBuilder builder;
    // CRITICAL API 27 TS7 RULE: Explicitly force OpenSL ES (never auto-select AAudio on Oreo).
    builder.setAudioApi(oboe::AudioApi::OpenSLES)
           ->setDirection(oboe::Direction::Output)
           ->setPerformanceMode(oboe::PerformanceMode::None) // Avoid FAST-mixer underruns on A7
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

    // Target 220-500 ms buffer capacity for Ch1 media stability over bursty 2.4 GHz Wi-Fi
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
    ch1Enabled_.store(false, std::memory_order_relaxed);
    ch2Enabled_.store(false, std::memory_order_relaxed);
    ch3Enabled_.store(false, std::memory_order_relaxed);

    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
    currentDuck_.store(1.0f, std::memory_order_relaxed);
}

void OboeThreeChannelEngine::setChannel(int channel, bool enabled) {
    if (channel == 1) ch1Enabled_.store(enabled, std::memory_order_relaxed);
    else if (channel == 2) ch2Enabled_.store(enabled, std::memory_order_relaxed);
    else if (channel == 3) ch3Enabled_.store(enabled, std::memory_order_relaxed);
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
    const bool c1 = ch1Enabled_.load(std::memory_order_relaxed);
    const bool c2 = ch2Enabled_.load(std::memory_order_relaxed);
    const bool c3 = ch3Enabled_.load(std::memory_order_relaxed);

    const float targetDuck = c3 ? 0.08f : (c2 ? 0.25f : 1.0f);
    const double inc1 = kTwoPi * 261.63 / sampleRate_;
    const double inc2 = kTwoPi * 659.25 / sampleRate_;
    const double inc3 = kTwoPi * 440.00 / sampleRate_;

    for (int32_t i = 0; i < numFrames; ++i) {
        duck_ += (targetDuck - duck_) * 0.004f;

        double sample = 0.0;
        if (c1) {
            sample += std::sin(phase1_) * 0.22 * duck_;
            phase1_ += inc1;
            if (phase1_ > kTwoPi) phase1_ -= kTwoPi;
        }
        if (c2) {
            const bool on = ((framesRendered_ + i) % (sampleRate_ / 2)) < (sampleRate_ / 3);
            sample += std::sin(phase2_) * (on ? 0.24 : 0.02);
            phase2_ += inc2;
            if (phase2_ > kTwoPi) phase2_ -= kTwoPi;
        }
        if (c3) {
            sample += std::sin(phase3_) * 0.20;
            phase3_ += inc3;
            if (phase3_ > kTwoPi) phase3_ -= kTwoPi;
        }

        if (sample > 0.98) sample = 0.98;
        else if (sample < -0.98) sample = -0.98;

        const auto pcm = static_cast<int16_t>(sample * 32767.0);
        const int32_t idx = i * 2;
        out[idx] = pcm;
        out[idx + 1] = pcm;
    }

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
