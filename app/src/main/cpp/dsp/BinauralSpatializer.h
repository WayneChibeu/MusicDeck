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
        constexpr float pi = 3.14159265358979323846f;
        const int maxDelay = static_cast<int>(std::ceil(0.0008f * sampleRate)) + 2;
        mDelayL.assign(maxDelay, 0.0f);
        mDelayR.assign(maxDelay, 0.0f);
        mDelaySize = maxDelay;
        mWriteIdx = 0;
        mHeadShadowCoeff = std::exp(-2.0f * pi * 1800.0f / static_cast<float>(sampleRate));
        mSmoothCoeff = 1.0f - std::exp(-1.0f / (0.015f * static_cast<float>(sampleRate)));
        reset();
    }

    void setStrength(float strength) {
        mTargetStrength = std::clamp(strength, 0.0f, 1.0f);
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

        // Interaural time difference: up to 0.55 ms at full strength
        const float delaySamples = std::min(0.00055f * static_cast<float>(mSampleRate) * s,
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
        const float crossGain = 0.45f * s;
        // Normalize so mono bass stays at the same level
        const float norm = 1.0f / (1.0f + crossGain);
        left = (inL + crossGain * mLpStateR) * norm;
        right = (inR + crossGain * mLpStateL) * norm;

        mWriteIdx = (mWriteIdx + 1) % mDelaySize;
    }

private:
    int mSampleRate = 0;
    int mDelaySize = 0;
    int mWriteIdx = 0;
    float mTargetStrength = 0.0f;
    float mCurStrength = 0.0f;
    float mSmoothCoeff = 0.001f;
    float mHeadShadowCoeff = 0.8f;
    float mLpStateL = 0.0f;
    float mLpStateR = 0.0f;
    std::vector<float> mDelayL;
    std::vector<float> mDelayR;
};

} // namespace musicdeck

#endif // MUSICDECK_BINAURAL_SPATIALIZER_H
