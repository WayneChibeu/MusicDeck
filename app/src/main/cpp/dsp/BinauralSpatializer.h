/*
 * Copyright (c) 2026 Wayne Chibeu. All rights reserved.
 * MusicDeck Audio DSP Engine - Binaural 3D Spatializer.
 *
 * Simple head model for headphones. Each ear hears the near channel directly and
 * a delayed, low-passed (head-shadow) copy of the far channel. The delay is the
 * interaural time difference (ITD, up to ~0.55 ms), the low-pass models the
 * interaural level difference (ILD) of the head. This moves the stereo image
 * outside the head and adds front/back depth. It is not full HRTF convolution
 * and it has no head tracking.
 *
 * Mono bass (DC) level stays the same at every strength (normalized).
 */

#ifndef MUSICDECK_BINAURAL_SPATIALIZER_H
#define MUSICDECK_BINAURAL_SPATIALIZER_H

#include <cmath>
#include <algorithm>
#include <vector>

namespace musicdeck {

class BinauralSpatializer {
public:
    BinauralSpatializer() {
        setSampleRate(48000);
    }

    void setSampleRate(int sampleRate) {
        if (sampleRate < 8000 || sampleRate == mSampleRate) return;
        mSampleRate = sampleRate;
        const int maxDelay = static_cast<int>(std::ceil(0.0009f * sampleRate)) + 2;
        mDelayL.assign(maxDelay, 0.0f);
        mDelayR.assign(maxDelay, 0.0f);
        mDelaySize = maxDelay;
        mWriteIdx = 0;
        updateShadowCoeff();
        mSmoothCoeff = 1.0f - std::exp(-1.0f / (0.015f * static_cast<float>(sampleRate)));
        reset();
    }

    void setStrength(float strength) {
        mTargetStrength = std::clamp(strength, 0.0f, 1.0f);
    }

    /**
     * Selects a binaural head preset. Each preset changes the head size model:
     * interaural delay (ITD), head-shadow cutoff frequency and cross-ear level.
     * 0 = Balanced, 1 = Wide Stage, 2 = Close Room, 3 = Cinema.
     */
    void setPreset(int preset) {
        switch (preset) {
            case 1: // Wide Stage: larger head, more delay, brighter shadow (speaker-like width)
                mMaxDelayUs = 700.0f;
                mShadowHz = 2200.0f;
                mMaxCrossGain = 0.50f;
                break;
            case 2: // Close Room: smaller head, less delay, darker shadow (intimate, close sound)
                mMaxDelayUs = 430.0f;
                mShadowHz = 1400.0f;
                mMaxCrossGain = 0.55f;
                break;
            case 3: // Cinema: large room model, long delay, strong shadow
                mMaxDelayUs = 800.0f;
                mShadowHz = 2800.0f;
                mMaxCrossGain = 0.42f;
                break;
            default: // Balanced
                mMaxDelayUs = 550.0f;
                mShadowHz = 1800.0f;
                mMaxCrossGain = 0.45f;
                break;
        }
        updateShadowCoeff();
    }

    void reset() {
        std::fill(mDelayL.begin(), mDelayL.end(), 0.0f);
        std::fill(mDelayR.begin(), mDelayR.end(), 0.0f);
        mWriteIdx = 0;
        mLpStateL = 0.0f;
        mLpStateR = 0.0f;
        mCurStrength = mTargetStrength;
    }

    inline void processSample(float& left, float& right) {
        if (mDelaySize <= 0) return;

        const float inL = left;
        const float inR = right;

        // Always keep the delay lines filled
        mDelayL[mWriteIdx] = inL;
        mDelayR[mWriteIdx] = inR;

        mCurStrength += mSmoothCoeff * (mTargetStrength - mCurStrength);
        if (mCurStrength < 0.001f) {
            mWriteIdx = (mWriteIdx + 1) % mDelaySize;
            mLpStateL = inL;
            mLpStateR = inR;
            return;
        }

        const float s = mCurStrength;

        // Interaural time difference from the selected head preset (up to ~0.8 ms)
        const float delaySamples = std::min((mMaxDelayUs * 1.0e-6f) * static_cast<float>(mSampleRate) * s,
                                            static_cast<float>(mDelaySize - 2));
        float readPos = static_cast<float>(mWriteIdx) - delaySamples;
        if (readPos < 0.0f) readPos += static_cast<float>(mDelaySize);
        const int i0 = static_cast<int>(readPos);
        const float frac = readPos - static_cast<float>(i0);
        const int i1 = (i0 + 1) % mDelaySize;

        const float delayedL = mDelayL[i0] + frac * (mDelayL[i1] - mDelayL[i0]);
        const float delayedR = mDelayR[i0] + frac * (mDelayR[i1] - mDelayR[i0]);

        // Head shadow: one-pole low-pass around 1.8 kHz on the cross path
        mLpStateL = (1.0f - mHeadShadowCoeff) * delayedL + mHeadShadowCoeff * mLpStateL;
        mLpStateR = (1.0f - mHeadShadowCoeff) * delayedR + mHeadShadowCoeff * mLpStateR;

        // Interaural level difference: up to -7 dB cross path at full strength
        const float crossGain = mMaxCrossGain * s;
        // Normalize so mono bass stays at the same level
        const float norm = 1.0f / (1.0f + crossGain);
        left = (inL + crossGain * mLpStateR) * norm;
        right = (inR + crossGain * mLpStateL) * norm;

        mWriteIdx = (mWriteIdx + 1) % mDelaySize;
    }

private:
    void updateShadowCoeff() {
        if (mSampleRate <= 0) return;
        constexpr float pi = 3.14159265358979323846f;
        mHeadShadowCoeff = std::exp(-2.0f * pi * mShadowHz / static_cast<float>(mSampleRate));
    }

    int mSampleRate = 0;
    int mDelaySize = 0;
    int mWriteIdx = 0;
    float mTargetStrength = 0.0f;
    float mCurStrength = 0.0f;
    float mSmoothCoeff = 0.001f;
    float mMaxDelayUs = 550.0f;
    float mShadowHz = 1800.0f;
    float mMaxCrossGain = 0.45f;
    float mHeadShadowCoeff = 0.8f;
    float mLpStateL = 0.0f;
    float mLpStateR = 0.0f;
    std::vector<float> mDelayL;
    std::vector<float> mDelayR;
};

} // namespace musicdeck

#endif // MUSICDECK_BINAURAL_SPATIALIZER_H
