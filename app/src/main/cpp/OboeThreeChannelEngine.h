#pragma once

#include <atomic>
#include <cstdint>
#include <oboe/Oboe.h>

/**
 * Zero-GC C++ Oboe 3-channel audio engine tailored for Topway TS7 / Unisoc UIS8141E (API 27).
 * - Explicitly forces oboe::AudioApi::OpenSLES (never AAudio on Android 8.1).
 * - Accepts runtime-queried native sample rate & frames-per-burst from AudioManager.
 * - Uses PerformanceMode::None to avoid Cortex-A7 FAST-mixer underruns.
 * - Zero heap allocations inside onAudioReady().
 * - Slow 8-second sliding-window drift estimator with +/-150 ppm deadband.
 */
class OboeThreeChannelEngine : public oboe::AudioStreamDataCallback {
public:
    OboeThreeChannelEngine() = default;
    ~OboeThreeChannelEngine() override;

    bool start(int32_t sampleRate, int32_t framesPerBurst, int32_t mediaBufferMs);
    void stop();
    void setChannel(int channel, bool enabled);

    bool isRunning() const { return running_.load(std::memory_order_acquire); }
    int32_t getSampleRate() const { return sampleRate_; }
    int32_t getBufferFrames() const { return bufferFrames_; }
    int32_t getUnderruns() const;
    int32_t getDriftPpm() const { return driftPpm_.load(std::memory_order_relaxed); }
    float getDuckFactor() const { return currentDuck_.load(std::memory_order_relaxed); }
    const char* getAudioApiName() const { return "Oboe OpenSLES"; }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* stream,
        void* audioData,
        int32_t numFrames
    ) override;

private:
    std::shared_ptr<oboe::AudioStream> stream_;
    std::atomic<bool> running_{false};
    std::atomic<bool> ch1Enabled_{false};
    std::atomic<bool> ch2Enabled_{false};
    std::atomic<bool> ch3Enabled_{false};

    int32_t sampleRate_ = 48000;
    int32_t bufferFrames_ = 0;

    // Oscillator & smooth software ducking state (accessed only on audio callback thread)
    double phase1_ = 0.0;
    double phase2_ = 0.0;
    double phase3_ = 0.0;
    float duck_ = 1.0f;
    int64_t framesRendered_ = 0;

    // Slow 8-second sliding-window drift estimator
    int64_t windowStartNs_ = 0;
    int64_t windowStartFrames_ = 0;

    std::atomic<int32_t> driftPpm_{0};
    std::atomic<float> currentDuck_{1.0f};
};
