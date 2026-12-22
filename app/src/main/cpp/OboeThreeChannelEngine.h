#pragma once

#include <atomic>
#include <cstdint>
#include <memory>
#include <oboe/Oboe.h>

/**
 * Production lock-free C++ Oboe 3-channel audio engine for Topway TS7 / Unisoc UIS8141E (API 27).
 * - Explicitly forces oboe::AudioApi::OpenSLES (never auto-selects AAudio on Android 8.1).
 * - Resamples incoming PCM to runtime-detected native HAL sample rate.
 * - Zero heap allocations inside onAudioReady().
 * - Channel 1 (Main Media)  : 220-300 ms target (up to 500 ms) + 8s sliding-window drift estimator.
 * - Channel 2 (Navigation)  : 100-120 ms target + smooth software ducking of Channel 1.
 * - Channel 3 (Voice/Calls) : 100-120 ms target + full software ducking of Channel 1.
 */
class OboeThreeChannelEngine : public oboe::AudioStreamDataCallback {
public:
    OboeThreeChannelEngine();
    ~OboeThreeChannelEngine() override;

    bool start(int32_t sampleRate, int32_t framesPerBurst, int32_t mediaBufferMs);
    void stop();
    void setTestToneChannel(int channel, bool enabled);
    int32_t pushPcm(int channel, const int16_t* stereoSamples, int32_t frames, int32_t srcSampleRate);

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
    struct RingChannel {
        static constexpr int32_t kCapacityFrames = 32768; // ~680 ms @ 48 kHz (power of 2)
        static constexpr int32_t kMask = kCapacityFrames - 1;
        int16_t data[kCapacityFrames * 2]{};
        std::atomic<uint32_t> writeIdx{0};
        std::atomic<uint32_t> readIdx{0};
        double resampleFrac = 0.0;

        uint32_t available() const {
            return writeIdx.load(std::memory_order_acquire) - readIdx.load(std::memory_order_acquire);
        }

        void clear() {
            readIdx.store(0, std::memory_order_relaxed);
            writeIdx.store(0, std::memory_order_relaxed);
            resampleFrac = 0.0;
        }
    };

    RingChannel rings_[3];
    std::shared_ptr<oboe::AudioStream> stream_;
    std::atomic<bool> running_{false};
    std::atomic<bool> toneOn_[3];

    int32_t sampleRate_ = 48000;
    int32_t bufferFrames_ = 0;

    double phase_[3]{0.0, 0.0, 0.0};
    float duck_ = 1.0f;
    int64_t framesRendered_ = 0;
    int64_t windowStartNs_ = 0;
    int64_t windowStartFrames_ = 0;

    std::atomic<int32_t> driftPpm_{0};
    std::atomic<float> currentDuck_{1.0f};
};
