/*
 * LoudnessCorrectionProcessor — time-domain loudness compensation for
 * RootlessJamesDSP.
 *
 * Ported from EqualizerAPO's filters/loudnessCorrection/LoudnessCorrectionFilter
 * (Copyright (C) 2017 Alexander Walch, GPLv2).
 *
 * Principle (Fletcher–Munson loudness compensation):
 *  At low listening volumes the human ear is less sensitive to bass and
 *  (to a lesser degree) treble. This filter measures the difference between
 *  the current playback volume and a user-defined reference level, then
 *  applies a low-shelf boost at 75 Hz and a high-shelf boost at 10 kHz that
 *  scales with that difference. A pre-amp attenuation keeps the overall
 *  loudness roughly constant.
 *
 * Two modes are supported:
 *  - Mode 0 (Classic): Fletcher-Munson heuristic with two shelves (original).
 *  - Mode 1 (ISO 226:2023): Uses the ISO 226:2023 equal-loudness-level contour
 *    formula to compute the exact frequency-dependent gain curve that
 *    compensates for the perceptual difference between the reference and
 *    current listening level. Applied as a 29-band 1/3-octave peaking-EQ
 *    cascade (20 Hz – 12.5 kHz).
 *
 * Differences from the EqualizerAPO original:
 *  - No Windows VolumeController / background polling thread. The current
 *    playback volume is pushed in from the Kotlin layer (which can read the
 *    Android media stream volume) via setVolume().
 *  - Coefficient recomputation runs on a background designer thread, not on
 *    the audio thread (ported from RootlessViPER4Android 2860bc23, which
 *    moved the same work outside the engine lock): a design request bumps a
 *    generation counter, the designer snapshots the config, works out the
 *    coefficients off-thread and publishes them; the audio thread adopts a
 *    published design at the next block boundary and a late result for an
 *    older generation never replaces a newer one.
 *  - Uses the existing ported BiQuad class with S-slope shelf mode, which
 *    produces coefficient math identical to the original's
 *    upDateBiquadCoefficients() runtime update path.
 *  - Processes interleaved stereo float audio in-place, mirroring
 *    ParametricEqProcessor's integration pattern.
 */

#pragma once

#include "../biquad/BiQuad.h"
#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <mutex>
#include <thread>
#include <vector>

/* Loudness compensation mode */
#define LOUDNESS_MODE_CLASSIC   0  /* Fletcher-Munson: two-shelf heuristic */
#define LOUDNESS_MODE_ISO226    1  /* ISO 226:2023: 29-band contour-based */

/* Number of ISO 226 frequency bands */
#define ISO226_NUM_BANDS 29

/* First-order RC high-pass (6 dB/oct) used as the trailing stage of an
 * odd-order subsonic cascade: y[n] = alpha * (y[n-1] + x[n] - x[n-1])
 * with alpha = rc / (rc + dt), rc = 1 / (2*pi*fc), dt = 1/sampleRate.
 * The first-order stage runs FIRST in the cascade (closest to the input).
 * Shared spec between C (peq_loudness.c), C++ and Kotlin
 * (LoudnessCurveCalculator). */
struct FirstOrderHighPass
{
    double alpha;
    double x1, y1;
    bool active;

    FirstOrderHighPass() : alpha(0.0), x1(0.0), y1(0.0), active(false) {}

    void configure(double cutoffHz, double sampleRate, bool enable)
    {
        active = enable;
        x1 = 0.0;
        y1 = 0.0;
        alpha = 0.0;
        if (!enable)
            return;
        double rc = 1.0 / (2.0 * M_PI * cutoffHz);
        double dt = 1.0 / sampleRate;
        alpha = rc / (rc + dt);
    }

    inline double process(double sample)
    {
        double result = alpha * (y1 + sample - x1);
        x1 = sample;
        y1 = result;
        return result;
    }

    inline void removeDenormals()
    {
        const double denorm_limit = 2.2250738585072014e-308; // DBL_MIN
        if (std::abs(x1) < denorm_limit) x1 = 0.0;
        if (std::abs(y1) < denorm_limit) y1 = 0.0;
    }
};

class LoudnessCorrectionProcessor
{
public:
    LoudnessCorrectionProcessor();
    ~LoudnessCorrectionProcessor();

    // Set base parameters and allocate filter state.
    // Called from the config thread only.
    //   sampleRate      — current DSP sample rate (Hz)
    //   referenceLevel  — volume level at which no correction is needed (dB)
    //   referenceOffset — offset subtracted from the reference level (dB)
    //   attenuation     — correction strength scaler, clamped to [0, 2]
    //   mode            — 0 = classic (Fletcher-Munson), 1 = ISO 226:2023
    void configure(double sampleRate, double referenceLevel,
                   double referenceOffset, double attenuation,
                   int mode = LOUDNESS_MODE_CLASSIC);

    // Push the current playback volume (dB). Safe to call from any thread.
    // Coefficients are recomputed lazily on the next process() call.
    void setVolume(double volumeDb);

    // Enable / disable the entire loudness correction.
    void setEnabled(bool enabled);
    bool isEnabled() const { return enabled; }

    // Set user-tunable shelf/contour parameters.
    // Defaults match the original EqualizerAPO hardcoded values.
    //   lsFreq     — low shelf center frequency (Hz, default 75)
    //   lsSlope    — low shelf S slope (default 0.52)
    //   lsRatio    — low shelf gain ratio (default 0.55)
    //   hsFreq     — high shelf center frequency (Hz, default 10000)
    //   hsSlope    — high shelf S slope (default 0.90)
    //   hsRatio    — high shelf gain ratio (default 0.225)
    //   isoBasePhon — ISO 226 base phon level (default 80)
    //   isoQ       — ISO 226 peaking Q (default 4.318)
    void setTuningParams(double lsFreq, double lsSlope, double lsRatio,
                         double hsFreq, double hsSlope, double hsRatio,
                         double isoBasePhon, double isoQ);

    // Set subsonic (infrasonic) high-pass filter parameters.
    //   enable  — whether the subsonic filter is active
    //   freq    — cutoff frequency (Hz, 5–200)
    //   order   — filter order 1–8, 6 dB/oct per order. Implemented as
    //             floor(order/2) 2nd-order biquad stages plus one first-order
    //             stage for odd orders (shared spec with C and Kotlin UI).
    //   qFactor — Q of each 2nd-order stage (0.1–2.0, Butterworth = 0.707)
    void setSubsonicFilter(bool enable, double freq, int order, double qFactor);

    // Process interleaved stereo float audio in-place.
    // Each frame is [L, R]. numFrames = number of frames (not samples).
    // Called from the audio thread, AFTER the main JamesDSP chain.
    void processInterleaved(float* data, size_t numFrames);

    // Process deinterleaved stereo float audio in-place.
    void processDeinterleaved(float* left, float* right, size_t numFrames);

private:
    // ---- Config snapshot (BUG-06) ----
    // Written by the config thread under configMutex; the audio thread copies
    // it under the same short lock before recomputing coefficients. Setters
    // never touch biquads directly, and the audio thread never reads
    // half-written parameters, so no torn coefficients are possible.
    struct ConfigParams
    {
        double sampleRate;
        double referenceLevel;
        double referenceOffset;
        double attenuation;
        int mode;
        double lsFreq, lsSlope, lsRatio;
        double hsFreq, hsSlope, hsRatio;
        double isoBasePhon, isoQ;
        bool subsonicEnabled;
        double subsonicFreq;
        int subsonicOrder;
        double subsonicQ;
    };
    ConfigParams config;
    std::mutex configMutex;

    // Current volume — written from config thread, read by the designer
    std::atomic<double> volumeDb;

    std::atomic<bool> enabled;

    static const int MAX_SUBSONIC_STAGES = 4; // 4 biquads = 8th order

    /* Everything recomputeCoefficients() produces: the scalar gates and the
       whole filter cascade with fresh state. The audio thread processes
       through its own copy, so a design in flight never touches filters a
       block is running through. */
    struct CoeffBlock
    {
        double attFactor;
        bool neutral;
        int activeMode;
        int activeSubsonicStages;
        bool activeSubsonicFirstOrder;

        BiQuad lowShelfL;
        BiQuad lowShelfR;
        BiQuad highShelfL;
        BiQuad highShelfR;

        BiQuad subsonicL[MAX_SUBSONIC_STAGES];
        BiQuad subsonicR[MAX_SUBSONIC_STAGES];
        FirstOrderHighPass subsonicFirstL; // odd-order trailing stage
        FirstOrderHighPass subsonicFirstR;

        BiQuad isoBandsL[ISO226_NUM_BANDS];
        BiQuad isoBandsR[ISO226_NUM_BANDS];
        double isoPreampLinear;
        int isoActiveBandCount;
    };

    // ---- Design pipeline (ported from 2860bc23) ----
    // designGen counts design requests. The designer snapshots config+volume,
    // remembers the gen, works out the coefficients without any lock the
    // audio thread waits on, and publishes only if no newer request arrived.
    // published holds the latest finished design under publishMutex; applied
    // is the audio thread's own copy, adopted at a block boundary.
    std::atomic<unsigned> designGen;
    std::atomic<unsigned> publishedGen;
    unsigned appliedGen;
    CoeffBlock published;
    mutable std::mutex publishMutex;
    CoeffBlock applied;

    // Designer thread: sleeps on designCv until a requestDesign() sets
    // designWake, then runs one design and sleeps again.
    std::thread designer;
    bool designerAlive;
    std::mutex designMutex;
    std::condition_variable designCv;
    bool designWake;
    bool designStop;

    // ---- Temp buffers for deinterleaved processing (audio thread only) ----
    std::vector<float> tmpL;
    std::vector<float> tmpR;

    // Compute shelf gains from the volume difference.
    // Mirrors getLShelfParamter / getHShelfParamter from the original.
    void getLowShelfParams(const ConfigParams& cfg, double volume,
                           double& freq, double& s, double& gain, double& preAmp);
    void getHighShelfParams(const ConfigParams& cfg, double volume,
                            double& freq, double& s, double& gain);

    // Recompute biquad coefficients from the given volume + parameters into
    // [out]. Runs on the designer thread (or on the audio thread once at
    // startup before the first design is published, like the old lazy path).
    // Pure maths on the snapshot: it touches no shared state but [out].
    // Filter state policy: biquads are rebuilt with cleared state, which is
    // applied between audio blocks — a click-free boundary.
    void recomputeCoefficients(double volume, const ConfigParams& cfg,
                               CoeffBlock& out);

    // Compute ISO 226:2023 loudness correction gains for all 29 bands.
    // Returns the max positive gain (for pre-amp computation).
    double computeIso226Gains(const ConfigParams& cfg, double volume,
                              double gains[ISO226_NUM_BANDS]);

    // ---- Design pipeline helpers ----
    // Bump the design generation and wake the designer. Called by every
    // setter that changes what the design depends on.
    void requestDesign();
    // One design pass: snapshot config+volume, work out the coefficients,
    // publish unless a newer request overtook this one.
    void designOnce();
    // Designer thread body.
    void designerLoop();
    // Audio thread: adopt the latest published design, if any. Cheap: a copy
    // of one small block, once per change, never mid-block.
    void adoptPublished();

    // ISO 226:2023 Table 1 data (29 one-third-octave bands)
    static const double iso226Freqs[ISO226_NUM_BANDS];
    static const double iso226Af[ISO226_NUM_BANDS];
    static const double iso226Lu[ISO226_NUM_BANDS];
    static const double iso226Tf[ISO226_NUM_BANDS];
};
