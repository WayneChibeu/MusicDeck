/*
 * Copyright (c) 2026 Wayne Chibeu. All rights reserved.
 * MusicDeck Audio DSP Engine - Native C++ Audio Processing Pipeline.
 */

#ifndef MUSICDECK_EQUALIZER_ENGINE_H
#define MUSICDECK_EQUALIZER_ENGINE_H

#include <vector>
#include <mutex>
#include "BiquadFilter.h"
#include "Limiter.h"
#include "FftProcessor.h"
#include "Freeverb.h"
#include "BauerCrossfeed.h"
#include "BinauralSpatializer.h"

namespace musicdeck {

constexpr int NUM_EQ_BANDS = 5;
constexpr int NUM_AUTOEQ_BANDS = 10;

/**
 * Multi-band Native Audio Processing Engine.
 * Manages 5-band parametric biquad EQ, resonant sub-bass shelf,
 * dynamic auto-headroom compensation, stereo spatializer, and studio peak limiter.
 */
class EqualizerEngine {
public:
    EqualizerEngine();
    ~EqualizerEngine() = default;

    /**
     * Initializes or updates sample rate and recomputes all filter coefficients.
     */
    void setSampleRate(int sampleRate);

    /**
     * Sets the gain for a specific EQ band.
     * @param band Index from 0 to 4.
     * @param gainDb Gain in decibels, typically -15.0dB to +15.0dB.
     */
    void setBandGain(int band, float gainDb);

    /**
     * Sets the Bass Boost strength.
     * @param strength Normalized value from 0.0f to 1.0f (or 0 to 1000).
     */
    void setBassBoostStrength(float strength);

    /**
     * Sets digital Volume Boost gain in decibels.
     * @param gainDb Gain in decibels (e.g. 0.0dB to +12.0dB).
     */
    void setVolumeBoost(float gainDb);

    /**
     * Enables or disables real-time Karaoke mode (center-channel vocal suppression).
     */
    void setKaraokeEnabled(bool enabled);

    /**
     * Sets how deeply Karaoke mode removes the center channel.
     * @param depth 0.0f (almost no cut) to 1.0f (full dual-crossover cut).
     */
    void setKaraokeDepth(float depth);

    /**
     * Enables or disables Sound Check (automatic loudness normalization).
     */
    void setSoundCheckEnabled(bool enabled);

    /**
     * Sets stereo balance.
     * @param balance -1.0f (full left) to +1.0f (full right), 0.0f is center.
     */
    void setBalance(float balance);

    /**
     * Enables or disables mono downmix (same signal in both ears).
     */
    void setMonoEnabled(bool enabled);

    /**
     * Sets the 3D Binaural Spatializer strength.
     * @param strength Normalized value from 0.0f to 1.0f.
     */
    void setVirtualizerStrength(float strength);

    /**
     * Selects a binaural head preset for the 3D Binaural Spatializer.
     * 0 = Balanced, 1 = Wide Stage, 2 = Close Room, 3 = Cinema.
     */
    void setSpatialPreset(int preset);

    /**
     * Loads an imported AutoEQ / parametric correction profile (up to 10 biquads).
     * type: 0 = PeakingEQ, 1 = LowShelf, 2 = HighShelf, 3 = LowPass, 4 = HighPass.
     */
    void setAutoEq(const int* types, const float* freqs, const float* gains,
                   const float* qs, int count, float preampDb, bool enabled);

    /**
     * Applies an external loudness gain (from ReplayGain / R128 tags or a track scan).
     * When hasGain is false, Sound Check falls back to its own adaptive measurement.
     */
    void setReplayGain(float linearGain, bool hasGain);

    /**
     * Sets Headphone Crossfeed (Bauer Binaural) strength.
     * @param strength Normalized value from 0.0f to 1.0f.
     */
    void setCrossfeedStrength(float strength);

    /**
     * Sets Headphone Crossfeed preset mode (1: Meier, 2: Bauer, 3: Chu Moy).
     */
    void setCrossfeedMode(int mode);

    /**
     * Configures atmospheric reverb parameters for Slowed + Reverb.
     * @param enabled Enable or bypass reverb.
     * @param roomSize Room size (0.0f to 1.0f).
     * @param damping High-frequency absorption (0.0f to 1.0f).
     * @param wetLevel Wet signal mix level (0.0f to 1.0f).
     */
    void setReverbParams(bool enabled, float roomSize, float damping, float wetLevel);

    /**
     * Enables or bypasses the equalizer processing.
     */
    void setEnabled(bool enabled);

    /**
     * Clears filter delay lines to prevent pops when seeking or transitioning tracks.
     */
    void reset();

    /**
     * Processes interleaved stereo 32-bit floating point audio in place.
     * @param buffer Array of interleaved samples [L, R, L, R, ...]
     * @param numFrames Number of stereo frames (total floats = numFrames * 2)
     */
    void process(float* buffer, int numFrames);

    /**
     * Processes interleaved stereo 16-bit PCM audio in place.
     * @param buffer Array of interleaved 16-bit samples [L, R, L, R, ...]
     * @param numFrames Number of stereo frames
     */
    void process(int16_t* buffer, int numFrames);

    /**
     * Retrieves the latest normalized 32-band spectrum magnitude array.
     */
    void getVisualizerBins(float* outBins, int numBins);

private:
    void updateFilters_locked();
    void updateHeadroom_locked();
    void updateEffectMix_locked();
    inline void processOutputStage(float& left, float& right);
    inline void applySoundCheckOutput(float& left, float& right);

    int mSampleRate = 44100;
    bool mEnabled = true;

    // Filter frequencies for the 5 bands
    const float mBandFrequencies[NUM_EQ_BANDS] = { 60.0f, 230.0f, 910.0f, 3600.0f, 14000.0f };
    const float mBandQ[NUM_EQ_BANDS] = { 1.1f, 1.0f, 1.0f, 1.0f, 1.1f };

    float mBandGains[NUM_EQ_BANDS] = { 0.0f, 0.0f, 0.0f, 0.0f, 0.0f };
    float mBassBoostGainDb = 0.0f;
    float mVolumeBoostDb = 0.0f;
    bool mKaraokeEnabled = false;
    // Crossfeed targets before shared-budget scaling
    float mVirtualizerTarget = 0.0f;
    float mCrossfeedTarget = 0.0f;

    // Smooth EQ bypass crossfade and karaoke switch (15 ms) to prevent clicks
    float mEnabledMix = 1.0f;
    float mKaraokeMix = 0.0f;
    float mSwitchSmoothCoeff = 0.0015f;

    // Karaoke cut depth (default 80% = softer cut) and smoothing
    float mKaraokeDepthTarget = 0.8f;
    float mKaraokeDepth = 0.8f;

    // AutoEQ / imported parametric correction profile
    bool mAutoEqEnabled = false;
    int mAutoEqCount = 0;
    int mAutoEqTypes[NUM_AUTOEQ_BANDS] = { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0 };
    float mAutoEqFreqs[NUM_AUTOEQ_BANDS] = { 0.0f };
    float mAutoEqGains[NUM_AUTOEQ_BANDS] = { 0.0f };
    float mAutoEqQs[NUM_AUTOEQ_BANDS] = { 1.0f };
    float mAutoEqPreamp = 1.0f;
    BiquadFilter mAutoEqFiltersL[NUM_AUTOEQ_BANDS];
    BiquadFilter mAutoEqFiltersR[NUM_AUTOEQ_BANDS];

    // Stereo balance and mono downmix (output stage, smoothed)
    float mBalanceTarget = 0.0f;
    float mBalanceCurrent = 0.0f;
    bool mMonoEnabled = false;
    float mMonoMix = 0.0f;
    float mOutputSmoothCoeff = 0.0015f;

    // Sound Check (track-to-track loudness normalization)
    bool mSoundCheckEnabled = false;
    bool mExternalGainActive = false;
    float mExternalGainLinear = 1.0f;
    double mSoundCheckPowerSum = 0.0;
    long long mSoundCheckFrameCount = 0;
    float mSoundCheckGain = 1.0f;
    float mSoundCheckTargetGain = 1.0f;
    float mSoundCheckGainCoeff = 0.00002f;

    // Dynamic Headroom Compensation
    float mTargetHeadroomLinear = 1.0f;
    float mCurrentHeadroomLinear = 1.0f;

    // Stereo Biquad Filters for the 5 bands
    BiquadFilter mEqFiltersL[NUM_EQ_BANDS];
    BiquadFilter mEqFiltersR[NUM_EQ_BANDS];

    // Stereo Bass Boost Low-Shelf Filters
    BiquadFilter mBassFilterL;
    BiquadFilter mBassFilterR;

    // Real-Time Karaoke Dual-Crossover Vocal Suppression Filters (Sub-Bass & High-End Air)
    BiquadFilter mKaraokeFilterMidLP;
    BiquadFilter mKaraokeFilterMidHP;

    // Output Coupled Stereo Limiter
    Limiter mLimiter;

    // 3D Binaural Spatializer (ITD + head shadow)
    BinauralSpatializer mSpatializer;

    // Atmospheric Algorithmic Reverb (Freeverb)
    Freeverb mReverb;

    // Headphone Crossfeed (Bauer Binaural DSP / BS2B)
    BauerCrossfeed mCrossfeed;

    // Real-Time 60 FPS FFT Spectrum Analyzer
    FftProcessor mFftProcessor;
    std::vector<float> mMonoBuffer;
    std::vector<float> mTempFloatBuffer;

    std::mutex mMutex;
};

} // namespace musicdeck

#endif // MUSICDECK_EQUALIZER_ENGINE_H
