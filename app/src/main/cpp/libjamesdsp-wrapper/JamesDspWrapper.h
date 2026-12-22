#ifndef DSPHOST_H
#define DSPHOST_H

#include <jni.h>
#include <vector>

#include <Effects/dynamicEq.h>
#include <Effects/lufs_normalizer.h>
#include <Effects/fet_compressor.h>
#include <Effects/viper_clarity.h>
#include <Effects/field_surround.h>
#include <Effects/psychoacoustic_bass.h>
#include <Effects/stereo_imager.h>
#include <Effects/diff_surround.h>
#include <Effects/viper_bass.h>
#include <Effects/tube_simulator.h>
#include <Effects/analogx.h>
#include <Effects/dynamic_system.h>
#include <Effects/mbc.h>
#include <Effects/viper_agc.h>
#include <Effects/cure.h>
#include <Effects/tape.h>

// Forward declaration (opaque pointer for C interop)
class ParametricEqProcessor;
class LoudnessCorrectionProcessor;

typedef struct
{
    void* dsp;
    JavaVM* vm;
    jobject callbackInterface;
    jmethodID callbackOnLiveprogOutput;
    jmethodID callbackOnLiveprogExec;
    jmethodID callbackOnLiveprogResult;
    jmethodID callbackOnVdcParseError;
    ParametricEqProcessor* parametricEq;
    LoudnessCorrectionProcessor* loudnessCorrection;
    dynamicEq_t* dynamicEq;
    lufs_normalizer_t* lufsNormalizer;
    fet_compressor_t* fetCompressor;
    viper_clarity_t* viperClarity;
    field_surround_t* fieldSurround;
    psychoacoustic_bass_t* psychoBass;
    stereo_imager_t* stereoImager;
    diff_surround_t* diffSurround;
    viper_bass_t* viperBass;
    viper_bass_t* bassMono;
    tube_simulator_t* tubeSim;
    analogx_t* analogX;
    dynamic_system_t* dynSystem;
    mbc_t* mbc;
    viper_agc_t* viperAgc;
    cure_t* cure;
    tape_t* tape;
    // IEM spatial audio engine (see iemdsp/bridge/IemBridge.h); NULL when the
    // engine could not be built at the current rate
    void* iemBridge;
    // Mono downmix, the very last stage (issue #6): per-channel gains before
    // the sum, negative balance attenuates the right channel
    int monoDownmix;
    float monoLeftGain, monoRightGain;
    // Audio-thread-only conversion scratch. Retained across blocks to avoid
    // allocator work and zero-initialisation in the PCM16 real-time path.
    std::vector<float> pcm16Scratch;
} JamesDspWrapper;

/* C interop function */
static void receiveLiveprogStdOut(const char* buffer, void* userData);

#endif // DSPHOST_H
