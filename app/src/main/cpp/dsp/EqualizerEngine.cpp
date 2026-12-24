/*
 * Copyright (c) 2026 Wayne Chibeu. All rights reserved.
 * MusicDeck Audio DSP Engine - Native C++ Audio Processing Pipeline.
 */

#include "EqualizerEngine.h"
#include <algorithm>
#include <cmath>

namespace musicdeck {

EqualizerEngine::EqualizerEngine() {
    mSpatializer.setSampleRate(mSampleRate);
    const float sr = static_cast<float>(mSampleRate);
    // Very slow gain change (8 s): evens out track-to-track loudness, not loud/quiet parts inside a song
    mSoundCheckGainCoeff = 1.0f - std::exp(-1.0f / (8.000f * sr));
    // Short 15 ms smoothing for switches and output controls
    mSwitchSmoothCoeff = 1.0f - std::exp(-1.0f / (0.015f * sr));
    mOutputSmoothCoeff = mSwitchSmoothCoeff;
    updateFilters_locked();
    updateHeadroom_locked();
}

void EqualizerEngine::setSampleRate(int sampleRate) {
    std::lock_guard<std::mutex> lock(mMutex);
    if (sampleRate > 0 && mSampleRate != sampleRate) {
        mSampleRate = sampleRate;
        mLimiter.setSampleRate(sampleRate);
        mReverb.setSampleRate(sampleRate);
        mCrossfeed.setSampleRate(sampleRate);
        mSpatializer.setSampleRate(sampleRate);
        const float sr = static_cast<float>(sampleRate);
        mSoundCheckGainCoeff = 1.0f - std::exp(-1.0f / (8.000f * sr));
        mSwitchSmoothCoeff = 1.0f - std::exp(-1.0f / (0.015f * sr));
        mOutputSmoothCoeff = mSwitchSmoothCoeff;
        updateFilters_locked();
        reset();
    }
}

void EqualizerEngine::setBandGain(int band, float gainDb) {
    if (band < 0 || band >= NUM_EQ_BANDS) return;
    std::lock_guard<std::mutex> lock(mMutex);
    mBandGains[band] = gainDb;
    
    // Reconfigure only the modified band
    mEqFiltersL[band].configure(FilterType::PeakingEQ, mBandFrequencies[band], static_cast<float>(mSampleRate), gainDb, mBandQ[band]);
    mEqFiltersR[band].configure(FilterType::PeakingEQ, mBandFrequencies[band], static_cast<float>(mSampleRate), gainDb, mBandQ[band]);
    updateHeadroom_locked();
}

void EqualizerEngine::setBassBoostStrength(float strength) {
    std::lock_guard<std::mutex> lock(mMutex);
    // Strength is 0.0 to 1.0. Map to 0.0dB .. +12.0dB boost
    float clamped = std::max(0.0f, std::min(1.0f, strength));
    mBassBoostGainDb = clamped * 12.0f;

    // Musical warmth low-shelf at 80 Hz with Q = 0.85f
    mBassFilterL.configure(FilterType::LowShelf, 80.0f, static_cast<float>(mSampleRate), mBassBoostGainDb, 0.85f);
    mBassFilterR.configure(FilterType::LowShelf, 80.0f, static_cast<float>(mSampleRate), mBassBoostGainDb, 0.85f);
    updateHeadroom_locked();
}

void EqualizerEngine::setVolumeBoost(float gainDb) {
    std::lock_guard<std::mutex> lock(mMutex);
    mVolumeBoostDb = std::max(0.0f, std::min(12.0f, gainDb));
    updateHeadroom_locked();
}

void EqualizerEngine::setKaraokeEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mMutex);
    mKaraokeEnabled = enabled;
}

void EqualizerEngine::setKaraokeDepth(float depth) {
    std::lock_guard<std::mutex> lock(mMutex);
    mKaraokeDepthTarget = std::max(0.0f, std::min(1.0f, depth));
}

void EqualizerEngine::setSoundCheckEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mMutex);
    mSoundCheckEnabled = enabled;
}

void EqualizerEngine::setBalance(float balance) {
    std::lock_guard<std::mutex> lock(mMutex);
    mBalanceTarget = std::max(-1.0f, std::min(1.0f, balance));
}

void EqualizerEngine::setMonoEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mMutex);
    mMonoEnabled = enabled;
}

void EqualizerEngine::setVirtualizerStrength(float strength) {
    std::lock_guard<std::mutex> lock(mMutex);
    mVirtualizerTarget = std::max(0.0f, std::min(1.0f, strength));
    updateEffectMix_locked();
}

void EqualizerEngine::setSpatialPreset(int preset) {
    std::lock_guard<std::mutex> lock(mMutex);
    mSpatializer.setPreset(preset);
}

void EqualizerEngine::setAutoEq(const int* types, const float* freqs, const float* gains,
                                const float* qs, int count, float preampDb, bool enabled) {
    std::lock_guard<std::mutex> lock(mMutex);
    mAutoEqEnabled = enabled;
    mAutoEqCount = std::max(0, std::min(NUM_AUTOEQ_BANDS, count));
    for (int i = 0; i < mAutoEqCount; ++i) {
        mAutoEqTypes[i] = types[i];
        mAutoEqFreqs[i] = freqs[i];
        mAutoEqGains[i] = gains[i];
        mAutoEqQs[i] = qs[i];
    }
    mAutoEqPreamp = std::pow(10.0f, std::max(-30.0f, std::min(12.0f, preampDb)) / 20.0f);
    const float sr = static_cast<float>(mSampleRate);
    for (int i = 0; i < NUM_AUTOEQ_BANDS; ++i) {
        if (i < mAutoEqCount) {
            FilterType type = FilterType::PeakingEQ;
            switch (mAutoEqTypes[i]) {
                case 1: type = FilterType::LowShelf; break;
                case 2: type = FilterType::HighShelf; break;
                case 3: type = FilterType::LowPass; break;
                case 4: type = FilterType::HighPass; break;
                default: type = FilterType::PeakingEQ; break;
            }
            mAutoEqFiltersL[i].configure(type, mAutoEqFreqs[i], sr, mAutoEqGains[i], mAutoEqQs[i]);
            mAutoEqFiltersR[i].configure(type, mAutoEqFreqs[i], sr, mAutoEqGains[i], mAutoEqQs[i]);
            mAutoEqFiltersL[i].reset();
            mAutoEqFiltersR[i].reset();
        } else {
            mAutoEqFiltersL[i].configure(FilterType::PeakingEQ, 1000.0f, sr, 0.0f, 1.0f);
            mAutoEqFiltersR[i].configure(FilterType::PeakingEQ, 1000.0f, sr, 0.0f, 1.0f);
            mAutoEqFiltersL[i].reset();
            mAutoEqFiltersR[i].reset();
        }
    }
}

void EqualizerEngine::setReplayGain(float linearGain, bool hasGain) {
    std::lock_guard<std::mutex> lock(mMutex);
    mExternalGainLinear = std::max(0.01f, std::min(4.0f, linearGain));
    mExternalGainActive = hasGain;
}

void EqualizerEngine::setCrossfeedStrength(float strength) {
    std::lock_guard<std::mutex> lock(mMutex);
    mCrossfeedTarget = std::max(0.0f, std::min(1.0f, strength));
    updateEffectMix_locked();
}

// 3D Spatial Audio and Headphone Crossfeed both feed sound from one ear to the other.
// Share one crossfeed budget so the combined cross-ear gain never exceeds one full
// crossfeed (the crossfeed effect at 100%). Each effect stays at its own slider value
// when it fits in the budget; otherwise both are scaled down in proportion to how
// much cross-ear gain each one actually adds.
void EqualizerEngine::updateEffectMix_locked() {
    constexpr float MAX_CROSS_GAIN = 0.5f;   // Crossfeed at full strength (normalized mono DC cross gain)
    constexpr float SPATIAL_CROSS_K = 0.45f; // Spatializer cross gain = (K * s) / (1 + K * s)

    const float spatialTarget = mVirtualizerTarget;
    const float crossTarget = mCrossfeedTarget;

    const float spatialGain = (SPATIAL_CROSS_K * spatialTarget) / (1.0f + SPATIAL_CROSS_K * spatialTarget);
    const float crossGain = MAX_CROSS_GAIN * crossTarget;
    const float totalGain = spatialGain + crossGain;

    float spatial = spatialTarget;
    float cross = crossTarget;
    if (totalGain > MAX_CROSS_GAIN) {
        const float scale = MAX_CROSS_GAIN / totalGain;
        const float scaledSpatialGain = spatialGain * scale;
        // Invert the spatializer gain curve to get its scaled slider strength
        spatial = scaledSpatialGain / (SPATIAL_CROSS_K * (1.0f - scaledSpatialGain));
        cross = crossTarget * scale;
    }
    mSpatializer.setStrength(spatial);
    mCrossfeed.setStrength(cross);
}

void EqualizerEngine::setCrossfeedMode(int mode) {
    std::lock_guard<std::mutex> lock(mMutex);
    mCrossfeed.setPreset(mode);
}

void EqualizerEngine::setReverbParams(bool enabled, float roomSize, float damping, float wetLevel) {
    std::lock_guard<std::mutex> lock(mMutex);
    mReverb.setEnabled(enabled);
    mReverb.setParams(roomSize, damping, wetLevel);
}

void EqualizerEngine::setEnabled(bool enabled) {
    std::lock_guard<std::mutex> lock(mMutex);
    mEnabled = enabled;
}

void EqualizerEngine::reset() {
    for (int i = 0; i < NUM_EQ_BANDS; ++i) {
        mEqFiltersL[i].reset();
        mEqFiltersR[i].reset();
    }
    mBassFilterL.reset();
    mBassFilterR.reset();
    mKaraokeFilterMidLP.reset();
    mKaraokeFilterMidHP.reset();
    mReverb.reset();
    mLimiter.reset();
    mCrossfeed.reset();
    mSpatializer.reset();
    // Keep the current Sound Check gain across seek/track change to avoid a level jump
    // and start a fresh loudness average for the new track
    mSoundCheckPowerSum = 0.0;
    mSoundCheckFrameCount = 0;
    mCurrentHeadroomLinear = mTargetHeadroomLinear;
    for (int i = 0; i < NUM_AUTOEQ_BANDS; ++i) {
        mAutoEqFiltersL[i].reset();
        mAutoEqFiltersR[i].reset();
    }
    // Snap switch crossfades to their targets after a seek/track change
    mEnabledMix = mEnabled ? 1.0f : 0.0f;
    mKaraokeMix = mKaraokeEnabled ? 1.0f : 0.0f;
    mKaraokeDepth = mKaraokeDepthTarget;
    mBalanceCurrent = mBalanceTarget;
    mMonoMix = mMonoEnabled ? 1.0f : 0.0f;
    mFftProcessor.reset();
}

void EqualizerEngine::updateFilters_locked() {
    float sr = static_cast<float>(mSampleRate);
    for (int i = 0; i < NUM_EQ_BANDS; ++i) {
        mEqFiltersL[i].configure(FilterType::PeakingEQ, mBandFrequencies[i], sr, mBandGains[i], mBandQ[i]);
        mEqFiltersR[i].configure(FilterType::PeakingEQ, mBandFrequencies[i], sr, mBandGains[i], mBandQ[i]);
    }
    mBassFilterL.configure(FilterType::LowShelf, 80.0f, sr, mBassBoostGainDb, 0.85f);
    mBassFilterR.configure(FilterType::LowShelf, 80.0f, sr, mBassBoostGainDb, 0.85f);
    // Dual Crossover: 2nd-order Butterworth LowPass at 180Hz preserves kick/bass; HighPass at 4000Hz preserves cymbals/air
    mKaraokeFilterMidLP.configure(FilterType::LowPass, 180.0f, sr, 0.0f, 0.707f);
    mKaraokeFilterMidHP.configure(FilterType::HighPass, 4000.0f, sr, 0.0f, 0.707f);
    // Reconfigure any loaded AutoEQ bands for the new sample rate
    for (int i = 0; i < mAutoEqCount; ++i) {
        FilterType type = FilterType::PeakingEQ;
        switch (mAutoEqTypes[i]) {
            case 1: type = FilterType::LowShelf; break;
            case 2: type = FilterType::HighShelf; break;
            case 3: type = FilterType::LowPass; break;
            case 4: type = FilterType::HighPass; break;
            default: type = FilterType::PeakingEQ; break;
        }
        mAutoEqFiltersL[i].configure(type, mAutoEqFreqs[i], sr, mAutoEqGains[i], mAutoEqQs[i]);
        mAutoEqFiltersR[i].configure(type, mAutoEqFreqs[i], sr, mAutoEqGains[i], mAutoEqQs[i]);
    }
}

void EqualizerEngine::updateHeadroom_locked() {
    float maxBoostDb = 0.0f;
    for (int i = 0; i < NUM_EQ_BANDS; ++i) {
        if (mBandGains[i] > maxBoostDb) {
            maxBoostDb = mBandGains[i];
        }
    }
    if (mBassBoostGainDb > maxBoostDb) {
        maxBoostDb = mBassBoostGainDb;
    }

    // Auto-headroom trim: -0.6 * maxBoostDb prevents filter saturation while preserving perceived punch
    float trimDb = (maxBoostDb > 0.05f) ? (-0.6f * maxBoostDb) : 0.0f;
    float netDb = trimDb + mVolumeBoostDb;

    mTargetHeadroomLinear = std::pow(10.0f, netDb / 20.0f);
}


// Measure Sound Check on the final post-EQ, post-reverb signal and apply the gain.
// This keeps the target level even when a big EQ boost or reverb would otherwise
// lift the loudness above the target. It does not pump on short loud parts because
// the level is averaged over the whole track so far.
inline void EqualizerEngine::applySoundCheckOutput(float& left, float& right) {
    if (mSoundCheckEnabled) {
        if (mExternalGainActive) {
            // ReplayGain / R128 tag or track scan: right level from the first note
            mSoundCheckTargetGain = std::max(0.063f, std::min(2.82f, mExternalGainLinear));
        } else {
            // RMS target before applying the gain, so EQ and reverb changes pass through
            const float power = (left * left + right * right) * 0.5f;
            // Skip near-silent frames so gaps do not pull the average down
            if (power > 1e-7f) {
                mSoundCheckPowerSum += static_cast<double>(power);
                ++mSoundCheckFrameCount;
            }
            if (mSoundCheckFrameCount > 0) {
                const double meanPower = mSoundCheckPowerSum / static_cast<double>(mSoundCheckFrameCount);
                const float rms = static_cast<float>(std::sqrt(meanPower));
                if (rms > 1e-4f) {
                    const float desired = 0.158f / rms;
                    // Limit the range: cut up to -24 dB, boost up to +9 dB
                    mSoundCheckTargetGain = std::max(0.063f, std::min(2.82f, desired));
                }
            }
        }
    } else {
        mSoundCheckTargetGain = 1.0f;
    }
    // Smoothly slew toward the target and apply the gain to the output.
    mSoundCheckGain += mSoundCheckGainCoeff * (mSoundCheckTargetGain - mSoundCheckGain);
    left *= mSoundCheckGain;
    right *= mSoundCheckGain;
}

// Final output stage shared by the EQ path and the bypassed path:
// stereo balance, mono downmix, Sound Check gain, and peak limiter.
inline void EqualizerEngine::processOutputStage(float& left, float& right) {
    applySoundCheckOutput(left, right);
    mLimiter.process(left, right);

    // Balance and mono only cut or average, so they stay safe after the limiter.
    // They also stay out of the Sound Check measurement so it is not undone.
    mBalanceCurrent += mOutputSmoothCoeff * (mBalanceTarget - mBalanceCurrent);
    const float monoTarget = mMonoEnabled ? 1.0f : 0.0f;
    mMonoMix += mOutputSmoothCoeff * (monoTarget - mMonoMix);

    if (mMonoMix > 1e-4f) {
        const float mid = (left + right) * 0.5f;
        left += (mid - left) * mMonoMix;
        right += (mid - right) * mMonoMix;
    }
    if (mBalanceCurrent > 1e-4f) {
        left *= 1.0f - mBalanceCurrent;
    } else if (mBalanceCurrent < -1e-4f) {
        right *= 1.0f + mBalanceCurrent;
    }
}

void EqualizerEngine::process(float* buffer, int numFrames) {
    if (buffer == nullptr || numFrames <= 0) return;
    std::lock_guard<std::mutex> lock(mMutex);

    const bool needOutputStage = mSoundCheckEnabled || mMonoEnabled ||
        std::abs(mBalanceTarget) > 1e-4f || std::abs(mBalanceCurrent) > 1e-4f ||
        mMonoMix > 1e-4f || std::abs(mSoundCheckGain - 1.0f) > 1e-4f;
    const bool eqActive = mEnabled || mEnabledMix > 1e-4f || mKaraokeMix > 1e-4f;
    if (mMonoBuffer.size() < static_cast<size_t>(numFrames)) {
        mMonoBuffer.resize(numFrames);
    }
    if (!eqActive && !needOutputStage) {
        // EQ bypassed with nothing to process: pass audio through, but feed the FFT visualizer
        for (int i = 0; i < numFrames; ++i) {
            mMonoBuffer[i] = (buffer[i * 2] + buffer[i * 2 + 1]) * 0.5f;
        }
        mFftProcessor.pushSamples(mMonoBuffer.data(), numFrames);
        return;
    }

    const float eqTarget = mEnabled ? 1.0f : 0.0f;
    const float karaokeTarget = mKaraokeEnabled ? 1.0f : 0.0f;

    if (!eqActive) {
        // EQ bypassed: run only the output stage and pass the audio through unchanged
        for (int i = 0; i < numFrames; ++i) {
            float left = buffer[i * 2];
            float right = buffer[i * 2 + 1];
            processOutputStage(left, right);
            buffer[i * 2] = left;
            buffer[i * 2 + 1] = right;
            mMonoBuffer[i] = (left + right) * 0.5f;
        }
        mFftProcessor.pushSamples(mMonoBuffer.data(), numFrames);
        return;
    }

    for (int i = 0; i < numFrames; ++i) {
        // Smooth headroom slew to prevent slider zipper noise
        mCurrentHeadroomLinear += 0.002f * (mTargetHeadroomLinear - mCurrentHeadroomLinear);
        // Smooth EQ bypass and Karaoke switching to prevent clicks
        mEnabledMix += mSwitchSmoothCoeff * (eqTarget - mEnabledMix);
        mKaraokeMix += mSwitchSmoothCoeff * (karaokeTarget - mKaraokeMix);
        mKaraokeDepth += mSwitchSmoothCoeff * (mKaraokeDepthTarget - mKaraokeDepth);

        const float dryL = buffer[i * 2];
        const float dryR = buffer[i * 2 + 1];
        float left = dryL * mCurrentHeadroomLinear * (mAutoEqEnabled ? mAutoEqPreamp : 1.0f);
        float right = dryR * mCurrentHeadroomLinear * (mAutoEqEnabled ? mAutoEqPreamp : 1.0f);

        // 0. Real-Time Karaoke Mode (Dual-Crossover Vocal Cut: Sub-Bass + High-End Sparkle)
        if (mKaraokeMix > 1e-4f) {
            float mid = (left + right) * 0.5f;
            float side = (left - right) * 0.5f;
            float midLow = mKaraokeFilterMidLP.process(mid);
            float midHigh = mKaraokeFilterMidHP.process(mid);
            float keptMid = mid + (midLow + midHigh - mid) * mKaraokeDepth;
            const float cutL = keptMid + side;
            const float cutR = keptMid - side;
            left += (cutL - left) * mKaraokeMix;
            right += (cutR - right) * mKaraokeMix;
        }

        // 0.5. Headphone Crossfeed (Bauer Binaural DSP / BS2B: acoustic head shadow & crossfeed)
        mCrossfeed.processSample(left, right);

        // 1. 3D Binaural Spatializer (ITD delay + head-shadow low-pass)
        mSpatializer.processSample(left, right);

        // 2. Resonant Bass Boost (Low-shelf)
        if (mBassBoostGainDb > 0.05f) {
            left = mBassFilterL.process(left);
            right = mBassFilterR.process(right);
        }

        // 3. Multi-Band Parametric Equalizer (5 bands cascaded)
        for (int b = 0; b < NUM_EQ_BANDS; ++b) {
            left = mEqFiltersL[b].process(left);
            right = mEqFiltersR[b].process(right);
        }
        if (mAutoEqEnabled) {
            for (int b = 0; b < mAutoEqCount; ++b) {
                left = mAutoEqFiltersL[b].process(left);
                right = mAutoEqFiltersR[b].process(right);
            }
        }

        // 3.5. Studio Algorithmic Reverb (Freeverb: 8 combs + 4 allpasses)
        mReverb.processSample(left, right);

        // 4. Blend processed signal with dry signal for a click-free EQ bypass
        left = dryL + (left - dryL) * mEnabledMix;
        right = dryR + (right - dryR) * mEnabledMix;

        // 5. Output stage: balance, mono downmix, Sound Check, peak limiter
        processOutputStage(left, right);

        buffer[i * 2] = left;
        buffer[i * 2 + 1] = right;
        mMonoBuffer[i] = (left + right) * 0.5f;
    }

    mFftProcessor.pushSamples(mMonoBuffer.data(), numFrames);
}

void EqualizerEngine::process(int16_t* buffer, int numFrames) {
    if (buffer == nullptr || numFrames <= 0) return;
    constexpr float int16ToFloat = 1.0f / 32768.0f;
    constexpr float floatToInt16 = 32767.0f;

    std::lock_guard<std::mutex> lock(mMutex);

    const bool needOutputStage = mSoundCheckEnabled || mMonoEnabled ||
        std::abs(mBalanceTarget) > 1e-4f || std::abs(mBalanceCurrent) > 1e-4f ||
        mMonoMix > 1e-4f || std::abs(mSoundCheckGain - 1.0f) > 1e-4f;
    const bool eqActive = mEnabled || mEnabledMix > 1e-4f || mKaraokeMix > 1e-4f;
    if (mMonoBuffer.size() < static_cast<size_t>(numFrames)) {
        mMonoBuffer.resize(numFrames);
    }
    if (!eqActive && !needOutputStage) {
        // EQ bypassed with nothing to process: pass audio through, but feed the FFT visualizer
        for (int i = 0; i < numFrames; ++i) {
            float left = static_cast<float>(buffer[i * 2]) * int16ToFloat;
            float right = static_cast<float>(buffer[i * 2 + 1]) * int16ToFloat;
            mMonoBuffer[i] = (left + right) * 0.5f;
        }
        mFftProcessor.pushSamples(mMonoBuffer.data(), numFrames);
        return;
    }

    const float eqTarget = mEnabled ? 1.0f : 0.0f;
    const float karaokeTarget = mKaraokeEnabled ? 1.0f : 0.0f;

    if (!eqActive) {
        // EQ bypassed: run only the output stage and pass the audio through unchanged
        for (int i = 0; i < numFrames; ++i) {
            float left = static_cast<float>(buffer[i * 2]) * int16ToFloat;
            float right = static_cast<float>(buffer[i * 2 + 1]) * int16ToFloat;
            processOutputStage(left, right);
            const int32_t outL = static_cast<int32_t>(left * floatToInt16);
            const int32_t outR = static_cast<int32_t>(right * floatToInt16);
            buffer[i * 2] = static_cast<int16_t>(std::max(-32768, std::min(32767, outL)));
            buffer[i * 2 + 1] = static_cast<int16_t>(std::max(-32768, std::min(32767, outR)));
            mMonoBuffer[i] = (left + right) * 0.5f;
        }
        mFftProcessor.pushSamples(mMonoBuffer.data(), numFrames);
        return;
    }

    for (int i = 0; i < numFrames; ++i) {
        mCurrentHeadroomLinear += 0.002f * (mTargetHeadroomLinear - mCurrentHeadroomLinear);
        mEnabledMix += mSwitchSmoothCoeff * (eqTarget - mEnabledMix);
        mKaraokeMix += mSwitchSmoothCoeff * (karaokeTarget - mKaraokeMix);
        mKaraokeDepth += mSwitchSmoothCoeff * (mKaraokeDepthTarget - mKaraokeDepth);

        const float dryL = static_cast<float>(buffer[i * 2]) * int16ToFloat;
        const float dryR = static_cast<float>(buffer[i * 2 + 1]) * int16ToFloat;
        float left = dryL * mCurrentHeadroomLinear * (mAutoEqEnabled ? mAutoEqPreamp : 1.0f);
        float right = dryR * mCurrentHeadroomLinear * (mAutoEqEnabled ? mAutoEqPreamp : 1.0f);

        // 0. Real-Time Karaoke Mode (Dual-Crossover Vocal Cut: Sub-Bass + High-End Sparkle)
        if (mKaraokeMix > 1e-4f) {
            float mid = (left + right) * 0.5f;
            float side = (left - right) * 0.5f;
            float midLow = mKaraokeFilterMidLP.process(mid);
            float midHigh = mKaraokeFilterMidHP.process(mid);
            float keptMid = mid + (midLow + midHigh - mid) * mKaraokeDepth;
            const float cutL = keptMid + side;
            const float cutR = keptMid - side;
            left += (cutL - left) * mKaraokeMix;
            right += (cutR - right) * mKaraokeMix;
        }

        // 0.5. Headphone Crossfeed (Bauer Binaural DSP / BS2B: acoustic head shadow & crossfeed)
        mCrossfeed.processSample(left, right);

        // 1. 3D Binaural Spatializer (ITD delay + head-shadow low-pass)
        mSpatializer.processSample(left, right);

        // 2. Resonant Bass Boost
        if (mBassBoostGainDb > 0.05f) {
            left = mBassFilterL.process(left);
            right = mBassFilterR.process(right);
        }

        // 3. Multi-Band Parametric Equalizer
        for (int b = 0; b < NUM_EQ_BANDS; ++b) {
            left = mEqFiltersL[b].process(left);
            right = mEqFiltersR[b].process(right);
        }
        if (mAutoEqEnabled) {
            for (int b = 0; b < mAutoEqCount; ++b) {
                left = mAutoEqFiltersL[b].process(left);
                right = mAutoEqFiltersR[b].process(right);
            }
        }

        // 3.5. Studio Algorithmic Reverb (Freeverb: 8 combs + 4 allpasses)
        mReverb.processSample(left, right);

        // 4. Blend processed signal with dry signal for a click-free EQ bypass
        left = dryL + (left - dryL) * mEnabledMix;
        right = dryR + (right - dryR) * mEnabledMix;

        // 5. Output stage: balance, mono downmix, Sound Check, peak limiter
        processOutputStage(left, right);

        // 6. Convert back to int16 with safety clamping
        int32_t outL = static_cast<int32_t>(left * floatToInt16);
        int32_t outR = static_cast<int32_t>(right * floatToInt16);

        buffer[i * 2] = static_cast<int16_t>(std::max(-32768, std::min(32767, outL)));
        buffer[i * 2 + 1] = static_cast<int16_t>(std::max(-32768, std::min(32767, outR)));
        mMonoBuffer[i] = (left + right) * 0.5f;
    }

    mFftProcessor.pushSamples(mMonoBuffer.data(), numFrames);
}

void EqualizerEngine::getVisualizerBins(float* outBins, int numBins) {
    mFftProcessor.getBands(outBins, numBins);
}

} // namespace musicdeck
