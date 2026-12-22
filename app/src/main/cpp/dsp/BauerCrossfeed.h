/*
 * Copyright (c) 2026 Wayne Chibeu. All rights reserved.
 * MusicDeck Audio DSP Engine - Bauer Binaural Crossfeed (BS2B).
 *
 * Implements an audiophile head-related transfer function (HRTF) crossfeed filter
 * based on Benjamin Bauer's acoustic head-shadow model and Boris Mikhaylov's BS2B.
 * Relieves extreme headphone isolation and listener fatigue by recreating the natural
 * acoustic soundstage of nearfield studio monitor loudspeakers.
 *
 * Output is normalized so mono bass (DC) gain is 1.0 for every preset.
 * Preset changes slew the coefficients over ~15 ms instead of jumping, so they do not click.
 */

#ifndef MUSICDECK_BAUER_CROSSFEED_H
#define MUSICDECK_BAUER_CROSSFEED_H

#include <cmath>
#include <algorithm>
#include <cstdint>

namespace musicdeck {

enum class CrossfeedPreset {
    SUBTLE_MEIER = 1,   // 650 Hz cutoff, -9.5 dB feed (Jan Meier curve: subtle, wide)
    STANDARD_BAUER = 2, // 700 Hz cutoff, -6.0 dB feed (Bauer BS2B: rock, jazz, classical)
    STUDIO_CHUMOY = 3   // 700 Hz cutoff, -4.5 dB feed (Chu Moy curve: full control room)
};

class BauerCrossfeed {
public:
    BauerCrossfeed() {
        mSmoothCoeff = 1.0f - std::exp(-1.0f / (0.015f * static_cast<float>(mSampleRate)));
        computeCoefficients();
        snapCoefficients();
    }

    void setSampleRate(int sampleRate) {
        if (sampleRate > 8000 && sampleRate != mSampleRate) {
            mSampleRate = sampleRate;
            mSmoothCoeff = 1.0f - std::exp(-1.0f / (0.015f * static_cast<float>(mSampleRate)));
            computeCoefficients();
            reset();
        }
    }

    void setStrength(float strength) {
        // Normalized 0.0f (bypassed) to 1.0f (full binaural crossfeed). Slew in processSample.
        mTargetStrength = std::clamp(strength, 0.0f, 1.0f);
    }

    float getStrength() const {
        return mTargetStrength;
    }

    void setPreset(CrossfeedPreset preset) {
        if (mPreset != preset) {
            mPreset = preset;
            computeCoefficients();
        }
    }

    void setPreset(int mode) {
        switch (mode) {
            case 1: setPreset(CrossfeedPreset::SUBTLE_MEIER); break;
            case 3: setPreset(CrossfeedPreset::STUDIO_CHUMOY); break;
            case 2:
            default: setPreset(CrossfeedPreset::STANDARD_BAUER); break;
        }
    }

    void reset() {
        mStateDirL = 0.0f;
        mStateDirR = 0.0f;
        mStateCrossL = 0.0f;
        mStateCrossR = 0.0f;
        mCurStrength = mTargetStrength;
        snapCoefficients();
    }

    /**
     * Processes a single stereo pair in-place.
     */
    inline void processSample(float& left, float& right) {
        if (mCurStrength < 0.001f && mTargetStrength < 0.001f) {
            // Bypassed: clear filter memory so re-enabling cannot pop
            mCurStrength = 0.0f;
            mStateDirL = 0.0f;
            mStateDirR = 0.0f;
            mStateCrossL = 0.0f;
            mStateCrossR = 0.0f;
            snapCoefficients();
            return;
        }

        // Slew strength and coefficients to avoid clicks on preset or slider change
        mCurStrength += mSmoothCoeff * (mTargetStrength - mCurStrength);
        mCurA1 += mSmoothCoeff * (mTargetA1 - mCurA1);
        mCurB0Dir += mSmoothCoeff * (mTargetB0Dir - mCurB0Dir);
        mCurB1Dir += mSmoothCoeff * (mTargetB1Dir - mCurB1Dir);
        mCurB0Cross += mSmoothCoeff * (mTargetB0Cross - mCurB0Cross);
        mCurB1Cross += mSmoothCoeff * (mTargetB1Cross - mCurB1Cross);

        const float inL = left;
        const float inR = right;

        // Direct path filtering
        const float dirL = mCurB0Dir * inL + mStateDirL;
        mStateDirL = mCurB1Dir * inL + mCurA1 * dirL;

        const float dirR = mCurB0Dir * inR + mStateDirR;
        mStateDirR = mCurB1Dir * inR + mCurA1 * dirR;

        // Crossfeed path filtering (low-pass acoustic shadow)
        const float crossL = mCurB0Cross * inL + mStateCrossL;
        mStateCrossL = mCurB1Cross * inL + mCurA1 * crossL;

        const float crossR = mCurB0Cross * inR + mStateCrossR;
        mStateCrossR = mCurB1Cross * inR + mCurA1 * crossR;

        // Binaural synthesis: direct ear signal + acoustic shadow of opposite channel
        const float outL = dirL + crossR;
        const float outR = dirR + crossL;

        // Wet/Dry mix
        left = (1.0f - mCurStrength) * inL + mCurStrength * outL;
        right = (1.0f - mCurStrength) * inR + mCurStrength * outR;
    }

private:
    void snapCoefficients() {
        mCurA1 = mTargetA1;
        mCurB0Dir = mTargetB0Dir;
        mCurB1Dir = mTargetB1Dir;
        mCurB0Cross = mTargetB0Cross;
        mCurB1Cross = mTargetB1Cross;
    }

    void computeCoefficients() {
        float fc = 700.0f;
        float gainDb = -6.0f;

        switch (mPreset) {
            case CrossfeedPreset::SUBTLE_MEIER:
                fc = 650.0f;
                gainDb = -9.5f;
                break;
            case CrossfeedPreset::STUDIO_CHUMOY:
                fc = 700.0f;
                gainDb = -4.5f;
                break;
            case CrossfeedPreset::STANDARD_BAUER:
            default:
                fc = 700.0f;
                gainDb = -6.0f;
                break;
        }

        const float g = std::pow(10.0f, gainDb / 20.0f);
        constexpr float pi = 3.14159265358979323846f;
        const float K = std::tan(pi * fc / static_cast<float>(mSampleRate));

        // Shared denominator pole
        mTargetA1 = (1.0f - K) / (1.0f + K);

        // Direct path filter coefficients (high-boost compensation)
        mTargetB0Dir = (1.0f + g * K) / (1.0f + K);
        mTargetB1Dir = -(1.0f - g * K) / (1.0f + K);

        // Crossfeed path filter coefficients (low-pass acoustic head shadow)
        mTargetB0Cross = (g * K) / (1.0f + K);
        mTargetB1Cross = mTargetB0Cross;

        // Mono DC gain is 2g (direct DC g + cross DC g). Normalize so bass level
        // is the same for every preset (Meier, Bauer, Chu Moy).
        const float norm = 1.0f / (2.0f * g);
        mTargetB0Dir *= norm;
        mTargetB1Dir *= norm;
        mTargetB0Cross *= norm;
        mTargetB1Cross *= norm;
    }

    int mSampleRate = 48000;
    float mTargetStrength = 0.0f;
    float mCurStrength = 0.0f;
    CrossfeedPreset mPreset = CrossfeedPreset::STANDARD_BAUER;
    float mSmoothCoeff = 0.001f;

    // Target filter coefficients
    float mTargetA1 = 0.0f;
    float mTargetB0Dir = 1.0f;
    float mTargetB1Dir = 0.0f;
    float mTargetB0Cross = 0.0f;
    float mTargetB1Cross = 0.0f;

    // Active (slewed) filter coefficients
    float mCurA1 = 0.0f;
    float mCurB0Dir = 1.0f;
    float mCurB1Dir = 0.0f;
    float mCurB0Cross = 0.0f;
    float mCurB1Cross = 0.0f;

    // Filter history states (Transposed Direct Form II)
    float mStateDirL = 0.0f;
    float mStateDirR = 0.0f;
    float mStateCrossL = 0.0f;
    float mStateCrossR = 0.0f;
};

} // namespace musicdeck

#endif // MUSICDECK_BAUER_CROSSFEED_H
