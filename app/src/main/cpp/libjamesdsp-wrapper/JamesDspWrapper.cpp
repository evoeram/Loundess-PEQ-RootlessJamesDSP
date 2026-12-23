#include <android/log.h>

#define TAG "JamesDspWrapper_JNI"
#include <Log.h>

#include <string>
#include <jni.h>
#include <vector>
#include <sched.h>

#include "JamesDspWrapper.h"
#include "JArrayList.h"
#include "EelVmVariable.h"
#include "biquad/ParametricEqProcessor.h"
#include "loudness/LoudnessCorrectionProcessor.h"
#include "IemBridge.h"

extern "C" {
#include "../EELStdOutExtension.h"
#include <jdsp_header.h>
}

// C interop
inline JamesDSPLib* cast(void* raw){
    if(raw == nullptr)
    {
        LOGE("JamesDspWrapper::cast: JamesDSPLib pointer is NULL")
    }
    return static_cast<JamesDSPLib*>(raw);
}

inline JamesDspWrapper* castWrapper(jlong raw){
    if(raw == 0)
    {
        LOGE("JamesDspWrapper::castWrapper: JamesDspWrapper pointer is NULL")
    }
    return reinterpret_cast<JamesDspWrapper*>(raw);
}

#define RETURN_IF_NULL(name, retval) \
    if(name == nullptr)      \
        return retval;

/* Mono downmix (issue #6): per-channel gains, then the sum at -6 dB so a
 * centred signal keeps its level. */
inline void monoDownmixApply(int enabled, float lGain, float rGain, float* buf, size_t frames)
{
    if (!enabled)
        return;
    for (size_t f = 0; f < frames; f++)
    {
        float m = 0.5f * (lGain * buf[f * 2] + rGain * buf[f * 2 + 1]);
        buf[f * 2] = m;
        buf[f * 2 + 1] = m;
    }
}

#define DECLARE_WRAPPER(retval) \
     if(self == 0L) \
        return retval; \
     auto* wrapper = castWrapper(self); \
     RETURN_IF_NULL(wrapper, retval)

#define DECLARE_DSP(retval) \
    DECLARE_WRAPPER(retval) \
    auto* dsp = cast(wrapper->dsp); \
    RETURN_IF_NULL(dsp, retval)

#define DECLARE_WRAPPER_V DECLARE_WRAPPER()
#define DECLARE_DSP_V DECLARE_DSP()
#define DECLARE_WRAPPER_B DECLARE_WRAPPER(false)
#define DECLARE_DSP_B DECLARE_DSP(false)

inline int32_t arySearch(int32_t *array, int32_t N, int32_t x)
{
    for (int32_t i = 0; i < N; i++)
    {
        if (array[i] == x)
            return i;
    }
    return -1;
}

#define FLOIDX 20000
/*inline void* GetStringForIndex(eel_string_context_state *st, float val, int32_t write)
{
    auto castedValue = (int32_t)(val + 0.5f);
    if (castedValue < FLOIDX)
        return nullptr;
    int32_t idx = arySearch(st->map, st->slot, castedValue);
    if (idx < 0)
        return nullptr;
    if (!write)
    {
        s_str *tmp = &st->m_literal_strings[idx];
        const char *s = s_str_c_str(tmp);
        return (void*)s;
    }
    else
        return (void*)&st->m_literal_strings[idx];
}*/

extern "C" JNIEXPORT jlong JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_alloc(JNIEnv *env, jobject obj, jobject callback)
{
    auto* self = new JamesDspWrapper();
    self->callbackInterface = env->NewGlobalRef(callback);
    /* BUG-07: store the JavaVM, not this thread's JNIEnv*. The stdout
     * callback fires on whatever thread executes the EEL code (often the
     * audio thread), where no JNIEnv exists; it must attach on demand. */
    env->GetJavaVM(&self->vm);
    self->parametricEq = new ParametricEqProcessor();
    self->loudnessCorrection = new LoudnessCorrectionProcessor();
    self->dynamicEq = new dynamicEq_t();
    dynamicEq_init(self->dynamicEq);
    self->lufsNormalizer = new lufs_normalizer_t();
    lufs_normalizer_init(self->lufsNormalizer);
    self->fetCompressor = new fet_compressor_t();
    fet_compressor_init(self->fetCompressor);
    self->viperClarity = new viper_clarity_t();
    viper_clarity_init(self->viperClarity);
    self->fieldSurround = new field_surround_t();
    field_surround_init(self->fieldSurround);
    self->psychoBass = new psychoacoustic_bass_t();
    psychoacoustic_bass_init(self->psychoBass);
    self->stereoImager = new stereo_imager_t();
    stereo_imager_init(self->stereoImager);
    self->diffSurround = new diff_surround_t();
    diff_surround_init(self->diffSurround);
    self->viperBass = new viper_bass_t();
    viper_bass_init(self->viperBass, false);
    self->bassMono = new viper_bass_t();
    viper_bass_init(self->bassMono, true);
    self->tubeSim = new tube_simulator_t();
    tube_simulator_init(self->tubeSim);
    self->analogX = new analogx_t();
    analogx_init(self->analogX);
    self->dynSystem = new dynamic_system_t();
    dynamic_system_init(self->dynSystem);
    self->mbc = new mbc_t();
    mbc_init(self->mbc);
    self->viperAgc = new viper_agc_t();
    viper_agc_init(self->viperAgc);
    self->cure = new cure_t();
    cure_init(self->cure);
    self->tape = new tape_t();
    tape_init(self->tape);
    self->iemBridge = iem_bridge_create(48000, 8192);
    self->monoDownmix = 0;
    self->monoLeftGain = 1.0f;
    self->monoRightGain = 1.0f;

    jclass callbackClass = env->GetObjectClass(callback);
    if (callbackClass == nullptr)
    {
        LOGE("JamesDspWrapper::ctor: Cannot find callback class");
        delete self;
        return 0;
    }
    else
    {
        self->callbackOnLiveprogOutput = env->GetMethodID(callbackClass, "onLiveprogOutput",
                                                      "(Ljava/lang/String;)V");
        self->callbackOnLiveprogExec = env->GetMethodID(callbackClass, "onLiveprogExec",
                                                    "(Ljava/lang/String;)V");
        self->callbackOnLiveprogResult = env->GetMethodID(callbackClass, "onLiveprogResult",
                                                          "(ILjava/lang/String;Ljava/lang/String;)V");
        self->callbackOnVdcParseError = env->GetMethodID(callbackClass, "onVdcParseError",
                                                          "()V");
        if (self->callbackOnLiveprogOutput == nullptr || self->callbackOnLiveprogExec == nullptr ||
            self->callbackOnLiveprogResult == nullptr || self->callbackOnVdcParseError == nullptr)
        {
            LOGE("JamesDspWrapper::ctor: Cannot find callback method");
            delete self;
            return 0;
        }
    }


    auto* _dsp = (JamesDSPLib*)malloc(sizeof(JamesDSPLib));
    memset(_dsp, 0, sizeof(JamesDSPLib));

    if(!_dsp)
    {
        LOGE("JamesDspWrapper::ctor: Failed to allocate memory for libjamesdsp class object");
        delete self;
        return 1;
    }

    JamesDSPGlobalMemoryAllocation();
    JamesDSPInit(_dsp, 128, 48000);

    if(!JamesDSPGetMutexStatus(_dsp))
    {
        LOGE("JamesDspWrapper::ctor: JamesDSPGetMutexStatus returned false. "
                    "Cannot run safely in multi-threaded environment.");
        JamesDSPFree(_dsp);
        JamesDSPGlobalMemoryDeallocation();
        delete self;
        return 2;
    }

    self->dsp = _dsp;

    LOGD("JamesDspWrapper::ctor: memory allocated at %lx", (long)self);
    return (long)self;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_free(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_V

    LOGD("JamesDspWrapper::dtor: freeing memory allocated at %lx", (long)self);

    // The handler is shared by the whole process; a newer engine may have
    // taken it. (Adapted from RootlessViPER4Android a5e1a278.)
    clearStdOutHandlerIfOwner(wrapper);

    JamesDSPFree(dsp);
    free(dsp);
    wrapper->dsp = nullptr;

    delete wrapper->parametricEq;
    wrapper->parametricEq = nullptr;

    delete wrapper->loudnessCorrection;
    wrapper->loudnessCorrection = nullptr;

    dynamicEq_destroy(wrapper->dynamicEq);
    delete wrapper->dynamicEq;
    wrapper->dynamicEq = nullptr;

    delete wrapper->lufsNormalizer;
    wrapper->lufsNormalizer = nullptr;

    delete wrapper->fetCompressor;
    wrapper->fetCompressor = nullptr;

    delete wrapper->viperClarity;
    wrapper->viperClarity = nullptr;

    delete wrapper->fieldSurround;
    wrapper->fieldSurround = nullptr;

    diff_surround_free(wrapper->diffSurround);
    delete wrapper->psychoBass;
    wrapper->psychoBass = nullptr;

    delete wrapper->stereoImager;
    wrapper->stereoImager = nullptr;

    delete wrapper->diffSurround;
    wrapper->diffSurround = nullptr;

    delete wrapper->viperBass;
    wrapper->viperBass = nullptr;

    delete wrapper->bassMono;
    wrapper->bassMono = nullptr;

    delete wrapper->tubeSim;
    wrapper->tubeSim = nullptr;

    delete wrapper->analogX;
    wrapper->analogX = nullptr;

    delete wrapper->dynSystem;
    wrapper->dynSystem = nullptr;

    delete wrapper->mbc;
    wrapper->mbc = nullptr;

    delete wrapper->viperAgc;
    wrapper->viperAgc = nullptr;

    delete wrapper->cure;
    wrapper->cure = nullptr;

    delete wrapper->tape;
    wrapper->tape = nullptr;

    iem_bridge_destroy(wrapper->iemBridge);
    wrapper->iemBridge = nullptr;

    JamesDSPGlobalMemoryDeallocation();

    env->DeleteGlobalRef(wrapper->callbackInterface);
    delete wrapper;

    LOGD("JamesDspWrapper::dtor: memory freed");
}

extern "C" JNIEXPORT jint JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_getBenchmarkSize(JNIEnv *env, jobject obj) {
    return MAX_BENCHMARK;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_runBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::runBenchmark: started");

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);

    JamesDSP_Start_benchmark();
    JamesDSP_Save_benchmark(c0, c1);

    env->ReleaseDoubleArrayElements(jc0, c0, 0);
    env->ReleaseDoubleArrayElements(jc1, c1, 0);
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_loadBenchmark(JNIEnv *env, jobject obj, jdoubleArray jc0, jdoubleArray jc1)
{
    LOGD("JamesDspWrapper::loadBenchmark: loading data");

    auto c0 = env->GetDoubleArrayElements(jc0, nullptr);
    auto c1 = env->GetDoubleArrayElements(jc1, nullptr);

    JamesDSP_Load_benchmark(c0, c1);

    env->ReleaseDoubleArrayElements(jc0, c0, JNI_ABORT);
    env->ReleaseDoubleArrayElements(jc1, c1, JNI_ABORT);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSamplingRate(JNIEnv *env,
                                                                                 jobject obj,
                                                                                 jlong self,
                                                                                 jfloat sample_rate,
                                                                                 jboolean force_refresh)
{
    DECLARE_DSP_V
    JamesDSPSetSampleRate(dsp, sample_rate, force_refresh);
    // The IEM engine resamples to its internal rate; a new host rate means a
    // new pair of resamplers. Parameters survive the rebuild.
    if (wrapper->iemBridge)
        iem_bridge_reprepare(wrapper->iemBridge, (uint32_t)sample_rate, 8192);
}


extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_isHandleValid(JNIEnv *env, jobject obj, jlong self)
{
    DECLARE_DSP_B // This macro returns false if the DSP object can't be accessed
    return true;
}

/* One IEM spatial parameter command; the ids are the 0x12000 block of
 * NEURAX-FX/ViPERFX_RE, shared with the root-mode effect. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setIemParameter(JNIEnv *env, jobject obj, jlong self, jint param, jint v1, jint v2, jint v3)
{
    DECLARE_WRAPPER_B
    if (wrapper->iemBridge == nullptr)
        return false;
    return iem_bridge_apply(wrapper->iemBridge, param, v1, v2, v3) != 0;
}

/* Mono downmix (issue #6), the last stage of the whole chain; balance is
 * -100..100 %, negative attenuates the right channel before the sum. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setMonoDownmix(JNIEnv *env, jobject obj, jlong self, jboolean enable, jfloat balance)
{
    DECLARE_WRAPPER_B
    if (balance > 100.0f) balance = 100.0f;
    if (balance < -100.0f) balance = -100.0f;
    wrapper->monoLeftGain = balance > 0.0f ? 1.0f - balance / 100.0f : 1.0f;
    wrapper->monoRightGain = balance < 0.0f ? 1.0f + balance / 100.0f : 1.0f;
    wrapper->monoDownmix = enable ? 1 : 0;
    return true;
}

/* ViPER extras post-chain in the ViPER4Android relative order (bass group ->
 * psycho bass -> FET comp -> Cure -> Field Surround -> DiffSurround -> Stereo
 * Imager -> Clarity -> AGC -> tube -> AnalogX), before loudness/LUFS. Each
 * stage bypasses itself when disabled. */
static bool extrasActive(const JamesDspWrapper* wrapper)
{
    return (wrapper->viperBass && wrapper->viperBass->enabled) ||
           (wrapper->bassMono && wrapper->bassMono->enabled) ||
           (wrapper->dynSystem && wrapper->dynSystem->enabled) ||
           (wrapper->psychoBass && wrapper->psychoBass->enabled) ||
           (wrapper->fetCompressor && wrapper->fetCompressor->enabled) ||
           (wrapper->cure && wrapper->cure->enabled) ||
           (wrapper->fieldSurround && wrapper->fieldSurround->enabled) ||
           (wrapper->diffSurround && wrapper->diffSurround->enabled) ||
           (wrapper->stereoImager && wrapper->stereoImager->enabled) ||
           (wrapper->viperClarity && wrapper->viperClarity->enabled) ||
           (wrapper->viperAgc && wrapper->viperAgc->enabled) ||
           (wrapper->tubeSim && wrapper->tubeSim->enabled) ||
           (wrapper->analogX && wrapper->analogX->enabled) ||
           (wrapper->mbc && wrapper->mbc->enabled);
}

static void extrasProcess(const JamesDspWrapper* wrapper, float* data, size_t frames)
{
    if (wrapper->viperBass && wrapper->viperBass->enabled)
        viper_bass_process_interleaved(wrapper->viperBass, data, frames);
    if (wrapper->bassMono && wrapper->bassMono->enabled)
        viper_bass_process_interleaved(wrapper->bassMono, data, frames);
    if (wrapper->dynSystem && wrapper->dynSystem->enabled)
        dynamic_system_process_interleaved(wrapper->dynSystem, data, frames);
    if (wrapper->psychoBass && wrapper->psychoBass->enabled)
        psychoacoustic_bass_process_interleaved(wrapper->psychoBass, data, frames);
    if (wrapper->mbc && wrapper->mbc->enabled)
        mbc_process_interleaved(wrapper->mbc, data, frames);
    if (wrapper->fetCompressor && wrapper->fetCompressor->enabled)
        fet_compressor_process_interleaved(wrapper->fetCompressor, data, frames);
    if (wrapper->cure && wrapper->cure->enabled)
        cure_process_interleaved(wrapper->cure, data, frames);
    if (wrapper->fieldSurround && wrapper->fieldSurround->enabled)
        field_surround_process_interleaved(wrapper->fieldSurround, data, frames);
    if (wrapper->diffSurround && wrapper->diffSurround->enabled)
        diff_surround_process_interleaved(wrapper->diffSurround, data, frames);
    if (wrapper->stereoImager && wrapper->stereoImager->enabled)
        stereo_imager_process_interleaved(wrapper->stereoImager, data, frames);
    if (wrapper->viperClarity && wrapper->viperClarity->enabled)
        viper_clarity_process_interleaved(wrapper->viperClarity, data, frames);
    if (wrapper->viperAgc && wrapper->viperAgc->enabled)
        viper_agc_process_interleaved(wrapper->viperAgc, data, frames);
    if (wrapper->tubeSim && wrapper->tubeSim->enabled)
        tube_simulator_process_interleaved(wrapper->tubeSim, data, frames);
    if (wrapper->analogX && wrapper->analogX->enabled)
        analogx_process_interleaved(wrapper->analogX, data, frames);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt16(JNIEnv *env, jobject obj, jlong self, jshortArray inputObj, jshortArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetShortArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        dsp->processInt16Multiplexd(dsp, input + offset, input + offset, inputLength / 2);

        // In-place path: the DSP output lives at input[offset..], so the PEQ,
        // Dynamic EQ and loudness chain must process that same region, not the
        // buffer start.
        const bool peqEnabled = wrapper->parametricEq && wrapper->parametricEq->isEnabled();
        /* The module is called even when disabled: it needs the block to
         * finish its click-free fade-out. It fast-paths when fully off. */
        const bool deqActive = wrapper->dynamicEq && dynamicEq_is_active(wrapper->dynamicEq);
        const bool loudEnabled = wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled();
        const bool lufsEnabled = wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled;
        const bool extrasOn = extrasActive(wrapper);
        /* Tape is called while enabled and while draining its fade-out. */
        const bool tapeOn = wrapper->tape && tape_is_active(wrapper->tape);
        /* (Fix) Spatial audio was silent on the 16-bit path: the IEM renderer
         * was invoked inside this block but missing from its gate, so with
         * IEM as the only active effect the whole post-chain was skipped.
         * Privileged loopback always runs 16-bit, which is where it showed. */
        const bool iemOn = iem_bridge_active(wrapper->iemBridge) != 0;
        if (peqEnabled || deqActive || loudEnabled || lufsEnabled || extrasOn || tapeOn || iemOn ||
    wrapper->monoDownmix)
        {
            size_t frames = inputLength / 2;
            if (wrapper->pcm16Scratch.size() < frames * 2)
                wrapper->pcm16Scratch.resize(frames * 2);
            auto& tmp = wrapper->pcm16Scratch;
            for (size_t i = 0; i < frames * 2; ++i)
                tmp[i] = (float)(input[offset + i]) / 32768.0f;
            if (peqEnabled)
                wrapper->parametricEq->processInterleaved(tmp.data(), frames);
            if (deqActive)
                dynamicEq_process_interleaved(wrapper->dynamicEq, tmp.data(), frames);
            if (extrasOn)
                extrasProcess(wrapper, tmp.data(), frames);
            if (tapeOn)
                tape_process_interleaved(wrapper->tape, tmp.data(), frames);
            if (loudEnabled)
                wrapper->loudnessCorrection->processInterleaved(tmp.data(), frames);
            if (lufsEnabled)
                lufs_normalizer_process_interleaved(wrapper->lufsNormalizer, tmp.data(), frames);
            if (wrapper->iemBridge)
                iem_bridge_process(wrapper->iemBridge, tmp.data(), frames);
            monoDownmixApply(wrapper->monoDownmix, wrapper->monoLeftGain, wrapper->monoRightGain,
                             tmp.data(), frames);
            for (size_t i = 0; i < frames * 2; ++i)
            {
                float v = tmp[i] * 32768.0f;
                if (v > 32767.0f) v = 32767.0f;
                if (v < -32768.0f) v = -32768.0f;
                input[offset + i] = (short)v;
            }
        }

        env->ReleaseShortArrayElements(inputObj, input, 0);
        return;
    }

    auto input = env->GetShortArrayElements(inputObj, nullptr);
    auto output = env->GetShortArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseShortArrayElements(outputObj, output, JNI_ABORT);
        return;
    }
    // DSP пишет в output[0..], поэтому PEQ и loudness тоже должны
    // читать/писать с начала буфера. Раньше использовался offsetIdx * 2,
    // что при offset > 0 приводило к обработке мусора и пропуску начала.
    dsp->processInt16Multiplexd(dsp, input + offset, output, inputLength / 2);

    // Apply the time-domain chain (PEQ, Dynamic EQ, loudness) on the int16
    // path via a float conversion.
    const bool peqEnabled = wrapper->parametricEq && wrapper->parametricEq->isEnabled();
    /* Called while disabled too, so the fade-out can finish. */
    const bool deqActive = wrapper->dynamicEq && dynamicEq_is_active(wrapper->dynamicEq);
    const bool loudEnabled = wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled();
    const bool lufsEnabled = wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled;
    const bool extrasOn = extrasActive(wrapper);
    /* Tape is called while enabled and while draining its fade-out. */
    const bool tapeOn = wrapper->tape && tape_is_active(wrapper->tape);
    /* (Fix) Same gate as above: IEM must be counted as active here too. */
    const bool iemOn = iem_bridge_active(wrapper->iemBridge) != 0;
    if (peqEnabled || deqActive || loudEnabled || lufsEnabled || extrasOn || tapeOn || iemOn ||
    wrapper->monoDownmix)
    {
        size_t frames = inputLength / 2;
        if (wrapper->pcm16Scratch.size() < frames * 2)
            wrapper->pcm16Scratch.resize(frames * 2);
        auto& tmp = wrapper->pcm16Scratch;
        for (size_t i = 0; i < frames * 2; ++i)
            tmp[i] = (float)(output[i]) / 32768.0f;
        if (peqEnabled)
            wrapper->parametricEq->processInterleaved(tmp.data(), frames);
        if (deqActive)
            dynamicEq_process_interleaved(wrapper->dynamicEq, tmp.data(), frames);
        if (extrasOn)
            extrasProcess(wrapper, tmp.data(), frames);
        if (tapeOn)
            tape_process_interleaved(wrapper->tape, tmp.data(), frames);
        if (loudEnabled)
            wrapper->loudnessCorrection->processInterleaved(tmp.data(), frames);
        if (lufsEnabled)
            lufs_normalizer_process_interleaved(wrapper->lufsNormalizer, tmp.data(), frames);
        if (wrapper->iemBridge)
            iem_bridge_process(wrapper->iemBridge, tmp.data(), frames);
        monoDownmixApply(wrapper->monoDownmix, wrapper->monoLeftGain, wrapper->monoRightGain,
                         tmp.data(), frames);
        for (size_t i = 0; i < frames * 2; ++i)
        {
            float v = tmp[i] * 32768.0f;
            if (v > 32767.0f) v = 32767.0f;
            if (v < -32768.0f) v = -32768.0f;
            output[i] = (short)v;
        }
    }

    env->ReleaseShortArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseShortArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt32(JNIEnv *env, jobject obj, jlong self, jintArray inputObj, jintArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetIntArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        dsp->processInt32Multiplexd(dsp, input + offset, input + offset, inputLength / 2);
        env->ReleaseIntArrayElements(inputObj, input, 0);
        return;
    }

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseIntArrayElements(outputObj, output, JNI_ABORT);
        return;
    }
    dsp->processInt32Multiplexd(dsp, input + offset, output, inputLength / 2);
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
}

extern "C"
JNIEXPORT jbooleanArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt24Packed(JNIEnv *env, jobject obj, jlong self, jbooleanArray inputObj)
{
    /* We need to use jbooleanArray (= unsigned 8-bit) instead of jbyteArray (= signed 8-bit) here! */

    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)

    auto inputLength = env->GetArrayLength(inputObj);
    /* BUG-12: the multiplexed PCM24 entry point takes a FRAME count.
     * Interleaved stereo packed PCM24 = 3 bytes per sample x 2 channels
     * = 6 bytes per frame; the previous inputLength/2 tripled it. */
    if (inputLength < 6 || (inputLength % 6) != 0)
    {
        LOGE("JamesDspWrapper::processInt24Packed: length %d is not a whole number of stereo frames", (int)inputLength);
        return inputObj;
    }
    auto outputObj = env->NewBooleanArray(inputLength);
    if (outputObj == nullptr)
        return nullptr;

    auto input = env->GetBooleanArrayElements(inputObj, nullptr);
    if (input == nullptr)
        return outputObj;
    auto output = env->GetBooleanArrayElements(outputObj, nullptr);
    if (output == nullptr)
    {
        env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
        return outputObj;
    }
    dsp->processInt24PackedMultiplexd(dsp, input, output, inputLength / 6);
    env->ReleaseBooleanArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseBooleanArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT jintArray JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processInt8U24(JNIEnv *env, jobject obj, jlong self, jintArray inputObj)
{
    // Return inputObj if DECLARE failed
    DECLARE_DSP(inputObj)

    auto inputLength = env->GetArrayLength(inputObj);
    auto outputObj = env->NewIntArray(inputLength);

    auto input = env->GetIntArrayElements(inputObj, nullptr);
    auto output = env->GetIntArrayElements(outputObj, nullptr);
    dsp->processInt8_24Multiplexd(dsp, input, output, inputLength / 2);
    env->ReleaseIntArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseIntArrayElements(outputObj, output, 0);
    return outputObj;
}

extern "C"
JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_processFloat(JNIEnv *env, jobject obj, jlong self, jfloatArray inputObj, jfloatArray outputObj, jint offset, jint size)
{
    DECLARE_DSP_V

    if(inputObj == nullptr || outputObj == nullptr)
        return;
    if(offset < 0)
        offset = 0;
    const jsize inputArrayLength = env->GetArrayLength(inputObj);
    const jsize outputArrayLength = env->GetArrayLength(outputObj);
    const jsize inputLength = size < 0 ? inputArrayLength - offset : size;
    if(offset > inputArrayLength || inputLength < 2 || (inputLength & 1) != 0 ||
       inputLength > inputArrayLength - offset || outputArrayLength < inputLength)
        return;

    if (env->IsSameObject(inputObj, outputObj))
    {
        auto input = env->GetFloatArrayElements(inputObj, nullptr);
        if(input == nullptr)
            return;
        dsp->processFloatMultiplexd(dsp, input + offset, input + offset, inputLength / 2);

        // In-place path: the DSP output lives at input[offset..], so the PEQ,
        // Dynamic EQ and loudness chain must process that same region.
        if (wrapper->parametricEq && wrapper->parametricEq->isEnabled())
            wrapper->parametricEq->processInterleaved(input + offset, inputLength / 2);

        if (wrapper->dynamicEq)
            dynamicEq_process_interleaved(wrapper->dynamicEq, input + offset, inputLength / 2);

        if (extrasActive(wrapper))
            extrasProcess(wrapper, input + offset, inputLength / 2);

        /* Tape is called while enabled and while draining its fade-out. */
        if (wrapper->tape && tape_is_active(wrapper->tape))
            tape_process_interleaved(wrapper->tape, input + offset, inputLength / 2);

        if (wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled())
            wrapper->loudnessCorrection->processInterleaved(input + offset, inputLength / 2);

        if (wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled)
            lufs_normalizer_process_interleaved(wrapper->lufsNormalizer, input + offset, inputLength / 2);

        /* The IEM spatial renderer runs last: it is a full stereo renderer
         * with its own output gain and limiter, and it bypasses itself. */
        if (wrapper->iemBridge)
            iem_bridge_process(wrapper->iemBridge, input + offset, inputLength / 2);

        monoDownmixApply(wrapper->monoDownmix, wrapper->monoLeftGain, wrapper->monoRightGain,
                         input + offset, inputLength / 2);

        env->ReleaseFloatArrayElements(inputObj, input, 0);
        return;
    }

    auto input = env->GetFloatArrayElements(inputObj, nullptr);
    auto output = env->GetFloatArrayElements(outputObj, nullptr);
    if(input == nullptr || output == nullptr)
    {
        if(input != nullptr) env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
        if(output != nullptr) env->ReleaseFloatArrayElements(outputObj, output, JNI_ABORT);
        return;
    }

    // DSP пишет в output[0..], поэтому PEQ и loudness тоже должны
    // читать/писать с начала буфера. Раньше использовался offset * 2,
    // что при offset > 0 приводило к обработке мусора и пропуску начала.
    dsp->processFloatMultiplexd(dsp, input + offset, output, inputLength / 2);

    // Apply the time-domain chain after the main DSP chain: PEQ first, then
    // Dynamic EQ, then loudness (which must see the corrected signal), then
    // LUFS targeting on the final program.
    if (wrapper->parametricEq && wrapper->parametricEq->isEnabled())
    {
        wrapper->parametricEq->processInterleaved(output, inputLength / 2);
    }

    if (wrapper->dynamicEq)
    {
        dynamicEq_process_interleaved(wrapper->dynamicEq, output, inputLength / 2);
    }

    if (extrasActive(wrapper))
    {
        extrasProcess(wrapper, output, inputLength / 2);
    }

    /* Tape is called while enabled and while draining its fade-out. */
    if (wrapper->tape && tape_is_active(wrapper->tape))
    {
        tape_process_interleaved(wrapper->tape, output, inputLength / 2);
    }

    if (wrapper->loudnessCorrection && wrapper->loudnessCorrection->isEnabled())
    {
        wrapper->loudnessCorrection->processInterleaved(output, inputLength / 2);
    }

    if (wrapper->lufsNormalizer && wrapper->lufsNormalizer->enabled)
    {
        lufs_normalizer_process_interleaved(wrapper->lufsNormalizer, output, inputLength / 2);
    }

    /* The IEM spatial renderer runs last: it is a full stereo renderer with
     * its own output gain and limiter, and it bypasses itself. */
    if (wrapper->iemBridge)
    {
        iem_bridge_process(wrapper->iemBridge, output, inputLength / 2);
    }

    monoDownmixApply(wrapper->monoDownmix, wrapper->monoLeftGain, wrapper->monoRightGain,
                     output, inputLength / 2);

    env->ReleaseFloatArrayElements(inputObj, input, JNI_ABORT);
    env->ReleaseFloatArrayElements(outputObj, output, 0);
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLimiter(JNIEnv *env, jobject obj, jlong self, jboolean enable, jfloat threshold, jfloat release)
{
    DECLARE_DSP_B
    JamesDSPSetOutputControlEnabled(dsp, enable ? 1 : 0);
    JLimiterSetCoefficients(dsp, threshold, release);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSmoothVolumeGain(JNIEnv *env, jobject obj, jlong self, jdouble gainDb)
{
    DECLARE_DSP_B
    JamesDSPSetSmoothVolumeGain(dsp, gainDb);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setPostGain(JNIEnv *env, jobject obj, jlong self, jfloat gain)
{
    DECLARE_DSP_B
    JamesDSPSetPostGain(dsp, gain);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setMultiEqualizer(JNIEnv *env, jobject obj, jlong self,
                                                                                   jboolean enable, jint filterType, jint interpolationMode,
                                                                                   jdoubleArray bands)
{
    DECLARE_DSP_B

    if(env->GetArrayLength(bands) != 30)
    {
        LOGE("JamesDspWrapper::setMultiEqualizer: Invalid EQ data. 30 semicolon-separated fields expected, "
                      "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setMultiEqualizer: EQ band pointer is NULL. Disabling EQ");
        MultimodalEqualizerDisable(dsp);
        return true;
    }

    if(enable)
    {
        auto* nativeBands = (env->GetDoubleArrayElements(bands, nullptr));
        MultimodalEqualizerAxisInterpolation(dsp, interpolationMode, filterType, nativeBands, nativeBands + 15);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        MultimodalEqualizerEnable(dsp, 1);
    }
    else
    {
        MultimodalEqualizerDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVdc(JNIEnv *env, jobject obj, jlong self,
                                                                       jboolean enable, jstring vdcContents)
{
    DECLARE_DSP_B
    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(vdcContents, nullptr);
        DDCStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(vdcContents, nativeString);

        int ret = DDCEnable(dsp, 1);
        if (ret <= 0)
        {
            LOGE("JamesDspWrapper::setVdc: Call to DDCEnable(wrapper->dsp) failed. Invalid DDC parameter?");
            LOGE("JamesDspWrapper::setVdc: Disabling DDC engine");
            env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnVdcParseError);

            DDCDisable(dsp);
            return false;
        }
    }
    else
    {
        DDCDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCompander(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat timeConstant, jint granularity, jint tfresolution, jdoubleArray bands)
{
    DECLARE_DSP_B

    if(bands == nullptr)
    {
        LOGW("JamesDspWrapper::setCompander: Compander band pointer is NULL. Disabling compander");
        CompressorDisable(dsp);
        return true;
    }

    if(env->GetArrayLength(bands) != 14)
    {
        LOGE("JamesDspWrapper::setCompander: Invalid compander data. 14 semicolon-separated fields expected, "
             "found %d fields instead.", env->GetArrayLength(bands));
        return false;
    }

    if(enable)
    {
        // Disable before re-configuring so the realtime thread never touches a
        // half-updated state (fixes stuck/garbled compander state on preset switch)
        CompressorDisable(dsp);
        CompressorSetParam(dsp, timeConstant, granularity, tfresolution, 0);
        auto* nativeBands = (env->GetDoubleArrayElements(bands, nullptr));
        CompressorSetGain(dsp, nativeBands, nativeBands + 7, 1);
        env->ReleaseDoubleArrayElements(bands, nativeBands, JNI_ABORT);
        CompressorEnable(dsp, 1);
    }
    else
    {
        CompressorDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setReverb(JNIEnv *env, jobject obj, jlong self,
                                                                          jboolean enable, jint preset)
{
    DECLARE_DSP_B
    if(enable)
    {
        // Disable before re-configuring: Reverb_SetParam rewrites the reverb
        // state that the realtime thread is reading (stuck/garbled reverb)
        ReverbDisable(dsp);
        Reverb_SetParam(dsp, preset);
        ReverbEnable(dsp);
    }
    else
    {
        ReverbDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setConvolver(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloatArray impulseResponse,
                                                                             jint irChannels, jint irFrames)
{
    DECLARE_DSP_B

    int success = 1;
    if(env->GetArrayLength(impulseResponse) <= 0)
    {
        LOGW("JamesDspWrapper::setConvolver: Impulse response array is empty. Disabling convolver");
        enable = false;
    }

    if(enable)
    {
        if(irFrames <= 0)
        {
            LOGW("JamesDspWrapper::setConvolver: Impulse response has zero frames");
        }

        LOGD("JamesDspWrapper::setConvolver: Impulse response loaded: channels=%d, frames=%d", irChannels, irFrames);

        Convolver1DDisable(dsp);

        auto* nativeImpulse = (env->GetFloatArrayElements(impulseResponse, nullptr));
        success = Convolver1DLoadImpulseResponse(dsp, nativeImpulse, irChannels, irFrames, 1);
        env->ReleaseFloatArrayElements(impulseResponse, nativeImpulse, JNI_ABORT);
    }

    if(enable)
        Convolver1DEnable(dsp);
    else
        Convolver1DDisable(dsp);

    if(success <= 0)
    {
        LOGD("JamesDspWrapper::setConvolver: Failed to update convolver. Convolver1DLoadImpulseResponse returned an error.");
        return false;
    }

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setEqPhaseMode(JNIEnv *env, jobject obj, jlong self, jboolean linearPhase)
{
    DECLARE_DSP_B
    ArbitraryResponseEqualizerSetPhaseMode(dsp, linearPhase ? 1 : 0);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEq(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring graphicEq)
{
    DECLARE_DSP_B
    if(graphicEq == nullptr || env->GetStringUTFLength(graphicEq) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEq: graphicEq is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeString = env->GetStringUTFChars(graphicEq, nullptr);
        ArbitraryResponseEqualizerStringParser(dsp, (char*)nativeString);
        env->ReleaseStringUTFChars(graphicEq, nativeString);

        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

/* The same, with a curve per ear. Sent only when the parametric EQ has a band
   assigned to one channel, which most people will never do, so the ordinary
   single-curve call above is left exactly as it was. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setGraphicEqStereo(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jstring eqLeft, jstring eqRight)
{
    DECLARE_DSP_B
    if(eqLeft == nullptr || eqRight == nullptr ||
       env->GetStringUTFLength(eqLeft) <= 0 || env->GetStringUTFLength(eqRight) <= 0)
    {
        LOGE("JamesDspWrapper::setGraphicEqStereo: a curve is empty or NULL. Disabling graphic eq.");
        enable = false;
    }

    if(enable)
    {
        const char *nativeLeft = env->GetStringUTFChars(eqLeft, nullptr);
        const char *nativeRight = env->GetStringUTFChars(eqRight, nullptr);
        ArbitraryResponseEqualizerStringParserStereo(dsp, (char*)nativeLeft, (char*)nativeRight);
        env->ReleaseStringUTFChars(eqLeft, nativeLeft);
        env->ReleaseStringUTFChars(eqRight, nativeRight);
        ArbitraryResponseEqualizerEnable(dsp, 1);
    }
    else
        ArbitraryResponseEqualizerDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCrossfeed(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jint mode, jint customFcut, jint customFeed)
{
    DECLARE_DSP_B
    // Disable before re-configuring: CrossfeedChangeMode/BS2BInit rewrite state
    // that the realtime thread is reading (stuck crossfeed on mode switch)
    CrossfeedDisable(dsp);
    if(mode == 99)
    {
        memset(&dsp->advXF.bs2b, 0, sizeof(dsp->advXF.bs2b));
        BS2BInit(&dsp->advXF.bs2b[1], (unsigned int)dsp->fs, ((unsigned int)customFcut | ((unsigned int)customFeed << 16)));
        dsp->advXF.mode = 1;
    }
    else
    {
       CrossfeedChangeMode(dsp, mode);
    }

    if(enable)
        CrossfeedEnable(dsp, 1);
    else
        CrossfeedDisable(dsp);

    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setBassBoost(JNIEnv *env, jobject obj, jlong self,
                                                                             jboolean enable, jfloat maxGain)
{
    DECLARE_DSP_B
    if(enable)
    {
        BassBoostSetParam(dsp, maxGain);
        BassBoostEnable(dsp);
    }
    else
    {
        BassBoostDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setStereoEnhancement(JNIEnv *env, jobject obj, jlong self,
                                                                                     jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    StereoEnhancementDisable(dsp);
    StereoEnhancementSetParam(dsp, level / 100.0f);
    if(enable)
    {
        StereoEnhancementEnable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setBinaural(JNIEnv *env, jobject obj, jlong self,
        jboolean enable, jfloat amount, jfloat width, jfloat surround, jfloat height, jfloat room)
{
    DECLARE_DSP_B
    BinauralUpmixSetParam(dsp, amount, width, surround, height, room);
    if (enable) BinauralUpmixEnable(dsp); else BinauralUpmixDisable(dsp);
    return true;
}

/* The nine pairs of the head set, left ear then right, taps each, already at
   the engine's rate. The engine copies them and checks every value, and keeps
   the set it had if this one is refused. */
extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setBinauralHrir(JNIEnv *env, jobject obj, jlong self,
        jfloatArray hrir, jint speakers, jint taps, jint fs, jint cOff)
{
    DECLARE_DSP_B
    if (!hrir || speakers <= 0 || taps <= 0 || env->GetArrayLength(hrir) != speakers * 2 * taps)
        return false;
    jfloat *p = env->GetFloatArrayElements(hrir, nullptr);
    if (!p) return false;
    const int rc = BinauralUpmixLoadHrir(dsp, p, speakers, taps, (float)fs, cOff);
    env->ReleaseFloatArrayElements(hrir, p, JNI_ABORT);
    return rc == 0;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setVacuumTube(JNIEnv *env, jobject obj, jlong self,
                                                                              jboolean enable, jfloat level)
{
    DECLARE_DSP_B
    if(enable)
    {
        VacuumTubeSetGain(dsp, level / 100.0f);
        VacuumTubeEnable(dsp);
    }
    else
    {
        VacuumTubeDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setHarmonicExpander(JNIEnv *env, jobject obj, jlong self,
    jboolean enable, jfloatArray harmonicGains, jfloat crossoverFreq, jfloat mix)
{
    DECLARE_DSP_B
    jfloat gains[9] = {0};
    if (harmonicGains != nullptr)
    {
        jsize len = env->GetArrayLength(harmonicGains);
        if (len > 9) len = 9;
        env->GetFloatArrayRegion(harmonicGains, 0, len, gains);
    }
    if (enable)
    {
        HarmonicExpanderSetParam(dsp, gains, crossoverFreq, mix / 100.0f);
        HarmonicExpanderEnable(dsp);
    }
    else
    {
        HarmonicExpanderDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setSubHarmonicExpander(JNIEnv *env, jobject obj, jlong self,
    jboolean enable, jfloatArray subHarmonicGains, jfloat crossoverFreq, jfloat mix)
{
    DECLARE_DSP_B
    jfloat gains[9] = {0};
    if (subHarmonicGains != nullptr)
    {
        jsize len = env->GetArrayLength(subHarmonicGains);
        if (len > 9) len = 9;
        env->GetFloatArrayRegion(subHarmonicGains, 0, len, gains);
    }
    if (enable)
    {
        SubHarmonicExpanderSetParam(dsp, gains, crossoverFreq, mix / 100.0f);
        SubHarmonicExpanderEnable(dsp);
    }
    else
    {
        SubHarmonicExpanderDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setNosR2R(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jdouble targetRate, jint bitDepth,
                                                                            jdouble resistorTolerance, jint deviationGrowth,
                                                                            jint harmony, jlong serialNumber,
                                                                            jdouble jitterAmount, jdouble harmonicsAmount, jboolean invertPhase)
{
    DECLARE_DSP_B
    if(enable)
    {
        NosR2RSetParam(dsp, targetRate, bitDepth, resistorTolerance, deviationGrowth,
                       harmony, (long)serialNumber, jitterAmount, harmonicsAmount, invertPhase ? 1 : 0);
        NosR2REnable(dsp);
    }
    else
    {
        NosR2RDisable(dsp);
    }
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLiveprog(JNIEnv *env, jobject obj, jlong self,
                                                                            jboolean enable, jstring id, jstring liveprogContent)
{
    DECLARE_DSP_B

    // Attach log listener
    setStdOutHandler(receiveLiveprogStdOut, wrapper);

    LiveProgDisable(dsp);

    const char *nativeString = env->GetStringUTFChars(liveprogContent, nullptr);
    if(nativeString == nullptr)
        return false;
    if(strlen(nativeString) < 1) {
        LOGD("JamesDspWrapper::setLiveprog: empty file")
        env->ReleaseStringUTFChars(liveprogContent, nativeString);
        return true;
    }

    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogExec, id);

    int ret = LiveProgStringParser(dsp, (char*)nativeString); // Ignore constness, libjamesdsp does not modify it
    env->ReleaseStringUTFChars(liveprogContent, nativeString);

    // NSEEL_code_getcodeerror may return NULL; route it through std::string so
    // NewStringUTF never receives a dangling or null pointer
    const char *compileError = NSEEL_code_getcodeerror(dsp->eel.vm);
    const std::string errorString = compileError != nullptr ? compileError : "";
    if(!errorString.empty())
    {
        LOGW("JamesDspWrapper::setLiveprog: NSEEL_code_getcodeerror: Syntax error in script file, cannot load. Reason: %s", errorString.c_str());
    }
    if(ret <= 0)
    {
        LOGW("JamesDspWrapper::setLiveprog: %s", checkErrorCode(ret));
    }

    jstring errorStringJni = env->NewStringUTF(errorString.c_str());
    env->CallVoidMethod(wrapper->callbackInterface, wrapper->callbackOnLiveprogResult, ret, id, errorStringJni);
    env->DeleteLocalRef(errorStringJni);

    // Only enable the engine when the script actually compiled; a broken
    // script must never enter the audio path
    if(enable && ret > 0)
        LiveProgEnable(dsp);
    else
        LiveProgDisable(dsp);
    return ret > 0;
}


extern "C" JNIEXPORT jobject JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_enumerateEelVariables(JNIEnv *env, jobject obj, jlong self)
{
    auto array = JArrayList(env);

    // Return empty array if DECLARE failed
    DECLARE_DSP(array.getJavaReference())

    // The VM table is rebuilt by LiveProgStringParser (under jdsp_lock) when a
    // script is (re)loaded; enumerate under the same lock and bail out when no
    // VM exists, otherwise this races with the parser and can read freed memory
    jdsp_lock(dsp);
    if(dsp->eel.vm == nullptr)
    {
        jdsp_unlock(dsp);
        return array.getJavaReference();
    }

    auto *ctx = (compileContext*)dsp->eel.vm;
    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            // TODO fix string handling (broke after last libjamesdsp update)
            const char *valid = nullptr;//(char*)GetStringForIndex(ctx->region_context, ctx->varTable_Values[i][j], 1);
            bool isString = valid;

            if (ctx->varTable_Names[i][j])
            {
                const char* name = ctx->varTable_Names[i][j];
                // Keep the string in a named local: std::to_string(...).c_str()
                // returns a pointer into a temporary that dies at the end of
                // the full expression (dangling pointer / use-after-free)
                const std::string numericValue = isString
                    ? std::string()
                    : std::to_string(ctx->varTable_Values[i][j]);
                const char* value = isString ? valid : numericValue.c_str();

                auto var = EelVmVariable(env, name, value, isString);
                array.add(var.getJavaReference());
            }
        }
    }

    jdsp_unlock(dsp);
    return array.getJavaReference();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_manipulateEelVariable(JNIEnv *env, jobject obj, jlong self,
                                                                                      jstring name, jfloat value)
{
    DECLARE_DSP_B
    const char *nativeName = env->GetStringUTFChars(name, nullptr);
    if(nativeName == nullptr)
        return false;

    // Writing varTable_Values races with script execution on the audio thread;
    // do it under jdsp_lock, and bail out when no VM is loaded
    jdsp_lock(dsp);
    if(dsp->eel.vm == nullptr)
    {
        jdsp_unlock(dsp);
        env->ReleaseStringUTFChars(name, nativeName);
        return false;
    }

    auto* ctx = (compileContext*)dsp->eel.vm;
    for (int i = 0; i < ctx->varTable_numBlocks; i++)
    {
        for (int j = 0; j < NSEEL_VARS_PER_BLOCK; j++)
        {
            if(!ctx->varTable_Names[i][j] || std::strcmp(ctx->varTable_Names[i][j], nativeName) != 0)
                continue;

            const char *valid = nullptr;//(char*)GetStringForIndex(ctx->region_context, ctx->varTable_Values[i][j], 1);
            if(valid)
            {
                LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' is a string; currently only numerical variables can be manipulated", nativeName);
                jdsp_unlock(dsp);
                env->ReleaseStringUTFChars(name, nativeName);
                return false;
            }

            ctx->varTable_Values[i][j] = value;

            jdsp_unlock(dsp);
            env->ReleaseStringUTFChars(name, nativeName);
            return true;
        }
    }

    LOGE("JamesDspWrapper::manipulateEelVariable: variable '%s' not found", nativeName);
    jdsp_unlock(dsp);
    env->ReleaseStringUTFChars(name, nativeName);
    return false;
}

extern "C" JNIEXPORT void JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_freezeLiveprogExecution(JNIEnv *env, jobject obj, jlong self,
                                                                                        jboolean freeze)
{
    DECLARE_DSP_V
    jdsp_lock(dsp);
    if(dsp->eel.vm != nullptr)
        dsp->eel.active = !freeze;
    jdsp_unlock(dsp);
}

extern "C" JNIEXPORT jstring JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_eelErrorCodeToString(JNIEnv *env,
                                                                                     jobject obj,
                                                                                     jint error_code)
{
    return env->NewStringUTF(checkErrorCode(error_code));
}

void receiveLiveprogStdOut(const char *buffer, void* userData)
{
    // Логирование в logcat (аналог fwrite(stdout) в Linux-версии)
    __android_log_print(ANDROID_LOG_INFO, "LiveProg", "%s", buffer);

    auto* self = static_cast<JamesDspWrapper*>(userData);
    if(self == nullptr || self->vm == nullptr || self->callbackInterface == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: Self reference is NULL");
        return;
    }

    /* BUG-07: obtain a JNIEnv for the CURRENT thread. The callback can fire
     * on the audio thread, which is not attached to the VM; using a JNIEnv
     * captured at alloc() time is a JNI error and crashed or leaked on some
     * devices. */
    JNIEnv* env = nullptr;
    bool attached = false;
    jint res = self->vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    if (res == JNI_EDETACHED)
    {
        if (self->vm->AttachCurrentThread(&env, nullptr) != JNI_OK)
        {
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: AttachCurrentThread failed");
            return;
        }
        attached = true;
    }
    else if (res != JNI_OK || env == nullptr)
    {
        LOGE("JamesDspWrapper::receiveLiveprogStdOut: GetEnv failed (%d)", res);
        return;
    }

    jstring msg = env->NewStringUTF(buffer);
    if (msg != nullptr)
    {
        env->CallVoidMethod(self->callbackInterface, self->callbackOnLiveprogOutput, msg);
        env->DeleteLocalRef(msg);
        if (env->ExceptionCheck())
        {
            LOGE("JamesDspWrapper::receiveLiveprogStdOut: exception in onLiveprogOutput");
            env->ExceptionDescribe();
            env->ExceptionClear();
        }
    }

    if (attached)
        self->vm->DetachCurrentThread();
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setParametricEq(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble preampDb,
    jdoubleArray freqArr, jdoubleArray gainArr, jdoubleArray qArr,
    jintArray typeArr, jintArray chanArr)
{
    DECLARE_WRAPPER_B
    if (wrapper->parametricEq == nullptr)
        return false;

    if (!enable)
    {
        wrapper->parametricEq->setEnabled(false);
        return true;
    }

    jsize count = env->GetArrayLength(freqArr);
    if (count <= 0 || count != env->GetArrayLength(gainArr) ||
        count != env->GetArrayLength(qArr) ||
        count != env->GetArrayLength(typeArr) ||
        count != env->GetArrayLength(chanArr))
    {
        LOGE("JamesDspWrapper::setParametricEq: array length mismatch or empty. count=%d", count);
        wrapper->parametricEq->setEnabled(false);
        return false;
    }

    auto* freqs  = env->GetDoubleArrayElements(freqArr, nullptr);
    auto* gains  = env->GetDoubleArrayElements(gainArr, nullptr);
    auto* qs     = env->GetDoubleArrayElements(qArr, nullptr);
    auto* types  = env->GetIntArrayElements(typeArr, nullptr);
    auto* chans  = env->GetIntArrayElements(chanArr, nullptr);

    std::vector<ParametricEqBandConfig> bands(count);
    for (jsize i = 0; i < count; ++i)
    {
        bands[i].filterType   = types[i];
        bands[i].frequency    = freqs[i];
        bands[i].gain         = gains[i];
        bands[i].q            = qs[i];
        bands[i].channelMode  = chans[i];
        bands[i].enabled      = true;
    }

    env->ReleaseDoubleArrayElements(freqArr, freqs, JNI_ABORT);
    env->ReleaseDoubleArrayElements(gainArr, gains, JNI_ABORT);
    env->ReleaseDoubleArrayElements(qArr, qs, JNI_ABORT);
    env->ReleaseIntArrayElements(typeArr, types, JNI_ABORT);
    env->ReleaseIntArrayElements(chanArr, chans, JNI_ABORT);

    wrapper->parametricEq->configure(sampleRate, bands.data(), bands.size(), preampDb);
    wrapper->parametricEq->setEnabled(true);

    LOGD("JamesDspWrapper::setParametricEq: configured %d bands, preamp=%.1f dB, sr=%.0f",
         count, preampDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDynamicEq(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jfloatArray configArr,
    jfloat mix, jint msMode)
{
    DECLARE_WRAPPER_B
    if (wrapper->dynamicEq == nullptr)
        return false;

    jsize length = configArr != nullptr ? env->GetArrayLength(configArr) : 0;
    if (length % DYNEQ_VALUES_PER_BAND != 0)
    {
        LOGE("JamesDspWrapper::setDynamicEq: config length %d is not a multiple of %d",
             length, DYNEQ_VALUES_PER_BAND);
        return false;
    }

    jsize count = length / DYNEQ_VALUES_PER_BAND;
    if (count > DYNEQ_MAX_BANDS)
        count = DYNEQ_MAX_BANDS;

    if (!enable || count == 0 || sampleRate <= 0.0)
    {
        dynamicEq_set_enabled(wrapper->dynamicEq, false);
        return true;
    }

    auto* config = env->GetFloatArrayElements(configArr, nullptr);
    if (config == nullptr)
        return false;

    dynamicEq_configure(wrapper->dynamicEq, sampleRate, config, (int)count);
    dynamicEq_set_mix_ms(wrapper->dynamicEq, (double)mix, (int)msMode);
    dynamicEq_set_enabled(wrapper->dynamicEq, true);

    env->ReleaseFloatArrayElements(configArr, config, JNI_ABORT);

    LOGD("JamesDspWrapper::setDynamicEq: configured %d bands, mix=%.0f%%, ms=%d, sr=%.0f",
         count, mix, msMode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessCorrection(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble referenceLevel,
    jdouble referenceOffset, jdouble attenuation, jdouble currentVolumeDb,
    jint mode)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    if (!enable)
    {
        wrapper->loudnessCorrection->setEnabled(false);
        return true;
    }

    // Biquad coefficients depend on sample rate; applying with sr=0 produces
    // invalid coefficients (division by zero). Skip until valid.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setLoudnessCorrection: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    wrapper->loudnessCorrection->configure(sampleRate, referenceLevel,
                                           referenceOffset, attenuation,
                                           (int)mode);
    wrapper->loudnessCorrection->setVolume(currentVolumeDb);
    wrapper->loudnessCorrection->setEnabled(true);

    LOGD("JamesDspWrapper::setLoudnessCorrection: refLevel=%.1f dB, refOffset=%.1f dB, att=%.2f, vol=%.1f dB, sr=%.0f, mode=%d",
         referenceLevel, referenceOffset, attenuation, currentVolumeDb, sampleRate, (int)mode);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessTuning(
    JNIEnv *env, jobject obj,
    jlong self,
    jdouble lsFreq, jdouble lsSlope, jdouble lsRatio,
    jdouble hsFreq, jdouble hsSlope, jdouble hsRatio,
    jdouble isoBasePhon, jdouble isoQ)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    wrapper->loudnessCorrection->setTuningParams(
        lsFreq, lsSlope, lsRatio,
        hsFreq, hsSlope, hsRatio,
        isoBasePhon, isoQ);

    LOGD("JamesDspWrapper::setLoudnessTuning: lsFreq=%.0f, lsSlope=%.2f, lsRatio=%.2f, "
         "hsFreq=%.0f, hsSlope=%.2f, hsRatio=%.3f, isoBasePhon=%.0f, isoQ=%.2f",
         lsFreq, lsSlope, lsRatio, hsFreq, hsSlope, hsRatio, isoBasePhon, isoQ);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessSubsonic(
    JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble freq, jint order, jdouble qFactor)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    wrapper->loudnessCorrection->setSubsonicFilter(
        enable, freq, (int)order, qFactor);

    LOGD("JamesDspWrapper::setLoudnessSubsonic: enable=%d, freq=%.1f Hz, order=%d, Q=%.3f",
         enable, freq, (int)order, qFactor);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLoudnessCorrectionVolume(JNIEnv *env, jobject obj,
    jlong self, jdouble currentVolumeDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->loudnessCorrection == nullptr)
        return false;

    wrapper->loudnessCorrection->setVolume(currentVolumeDb);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setLufsNormalizer(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble targetLufs,
    jdouble maxGainDb, jint mode)
{
    DECLARE_WRAPPER_B
    if (wrapper->lufsNormalizer == nullptr)
        return false;

    if (!enable)
    {
        lufs_normalizer_set_enabled(wrapper->lufsNormalizer, false);
        return true;
    }

    // K-weighting coefficients and window sizes depend on the sample rate;
    // applying with sr=0 would produce invalid filters. Re-applied when the
    // rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setLufsNormalizer: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    lufs_normalizer_configure(wrapper->lufsNormalizer, sampleRate,
                              targetLufs, maxGainDb, (int)mode);
    lufs_normalizer_set_enabled(wrapper->lufsNormalizer, true);

    LOGD("JamesDspWrapper::setLufsNormalizer: target=%.1f LUFS, maxGain=%.1f dB, mode=%d, sr=%.0f",
         targetLufs, maxGainDb, (int)mode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setFetCompressor(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble thresholdDb,
    jdouble ratio, jdouble attackMs, jdouble releaseMs, jdouble makeupDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->fetCompressor == nullptr)
        return false;

    if (!enable)
    {
        fet_compressor_set_enabled(wrapper->fetCompressor, false);
        return true;
    }

    // Attack/release coefficients depend on the sample rate; re-applied when
    // the rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setFetCompressor: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    fet_compressor_configure(wrapper->fetCompressor, sampleRate,
                             thresholdDb, ratio, attackMs, releaseMs, makeupDb);
    fet_compressor_set_enabled(wrapper->fetCompressor, true);

    LOGD("JamesDspWrapper::setFetCompressor: thr=%.1f dB, ratio=%.1f, att=%.1f ms, rel=%.1f ms, makeup=%.1f dB, sr=%.0f",
         thresholdDb, ratio, attackMs, releaseMs, makeupDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperClarity(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint mode, jdouble gainDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->viperClarity == nullptr)
        return false;

    if (!enable)
    {
        viper_clarity_set_enabled(wrapper->viperClarity, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setViperClarity: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    viper_clarity_configure(wrapper->viperClarity, sampleRate, mode, gainDb);
    viper_clarity_set_enabled(wrapper->viperClarity, true);

    LOGD("JamesDspWrapper::setViperClarity: mode=%d, gain=%.1f dB, sr=%.0f",
         (int)mode, gainDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setFieldSurround(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble strengthPct, jdouble midImagePct)
{
    DECLARE_WRAPPER_B
    if (wrapper->fieldSurround == nullptr)
        return false;

    // No sample-rate-dependent state: configure always applies.
    field_surround_configure(wrapper->fieldSurround, strengthPct, midImagePct);
    field_surround_set_enabled(wrapper->fieldSurround, enable ? true : false);

    LOGD("JamesDspWrapper::setFieldSurround: strength=%.0f%%, mid=%.0f%%",
         strengthPct, midImagePct);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setPsychoacousticBass(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble cutoffHz,
    jdouble intensity, jint harmonicOrder, jdouble originalLevel)
{
    DECLARE_WRAPPER_B
    if (wrapper->psychoBass == nullptr)
        return false;

    psychoacoustic_bass_configure(wrapper->psychoBass, sampleRate, cutoffHz,
                                  intensity, (int)harmonicOrder, originalLevel);
    psychoacoustic_bass_set_enabled(wrapper->psychoBass, enable ? true : false);

    LOGD("JamesDspWrapper::setPsychoacousticBass: cutoff=%.0f Hz, intensity=%.2f, order=%d, orig=%.2f, sr=%.0f",
         cutoffHz, intensity, (int)harmonicOrder, originalLevel, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setStereoImager(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble lowWidth,
    jdouble midWidth, jdouble highWidth, jdouble lowCrossoverHz,
    jdouble highCrossoverHz)
{
    DECLARE_WRAPPER_B
    if (wrapper->stereoImager == nullptr)
        return false;

    stereo_imager_configure(wrapper->stereoImager, sampleRate, lowWidth,
                            midWidth, highWidth, lowCrossoverHz,
                            highCrossoverHz);
    stereo_imager_set_enabled(wrapper->stereoImager, enable ? true : false);

    LOGD("JamesDspWrapper::setStereoImager: widths=%.2f/%.2f/%.2f, xover=%.0f/%.0f Hz, sr=%.0f",
         lowWidth, midWidth, highWidth, lowCrossoverHz, highCrossoverHz, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDiffSurround(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble delayMs,
    jboolean reverse, jdouble wetDryMix, jdouble lpCutoffHz)
{
    DECLARE_WRAPPER_B
    if (wrapper->diffSurround == nullptr)
        return false;

    diff_surround_configure(wrapper->diffSurround, sampleRate, delayMs,
                            reverse ? 1 : 0, wetDryMix, lpCutoffHz);
    diff_surround_set_enabled(wrapper->diffSurround, enable ? true : false);

    LOGD("JamesDspWrapper::setDiffSurround: delay=%.1f ms, reverse=%d, mix=%.2f, lp=%.0f Hz, sr=%.0f",
         delayMs, (int)(reverse ? 1 : 0), wetDryMix, lpCutoffHz, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperBass(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint mode, jdouble freqHz,
    jdouble gain, jboolean antiPop, jboolean mono)
{
    DECLARE_WRAPPER_B
    viper_bass_t *b = mono ? wrapper->bassMono : wrapper->viperBass;
    if (b == nullptr)
        return false;

    viper_bass_configure(b, sampleRate, (int)mode, freqHz, gain,
                         antiPop ? 1 : 0);
    viper_bass_set_enabled(b, enable ? true : false);

    LOGD("JamesDspWrapper::setViperBass: mono=%d, mode=%d, freq=%.0f Hz, gain=%.2f, antiPop=%d, sr=%.0f",
         (int)(mono ? 1 : 0), (int)mode, freqHz, gain, (int)(antiPop ? 1 : 0), sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setTubeSimulator(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint model, jdouble drive,
    jdouble mix)
{
    DECLARE_WRAPPER_B
    if (wrapper->tubeSim == nullptr)
        return false;

    tube_simulator_configure(wrapper->tubeSim, sampleRate, (int)model, drive, mix);
    tube_simulator_set_enabled(wrapper->tubeSim, enable ? true : false);

    LOGD("JamesDspWrapper::setTubeSimulator: model=%d, drive=%.2f, mix=%.2f, sr=%.0f",
         (int)model, drive, mix, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setAnalogX(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint mode)
{
    DECLARE_WRAPPER_B
    if (wrapper->analogX == nullptr)
        return false;

    analogx_configure(wrapper->analogX, sampleRate, (int)mode);
    analogx_set_enabled(wrapper->analogX, enable ? true : false);

    LOGD("JamesDspWrapper::setAnalogX: mode=%d, sr=%.0f", (int)mode, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setDynamicSystem(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble strength,
    jdouble xLowHz, jdouble xHighHz, jdouble yLowHz, jdouble yHighHz,
    jdouble sideGainLow, jdouble sideGainHigh)
{
    DECLARE_WRAPPER_B
    if (wrapper->dynSystem == nullptr)
        return false;

    dynamic_system_configure(wrapper->dynSystem, sampleRate, strength,
                             xLowHz, xHighHz, yLowHz, yHighHz,
                             sideGainLow, sideGainHigh);
    dynamic_system_set_enabled(wrapper->dynSystem, enable ? true : false);

    LOGD("JamesDspWrapper::setDynamicSystem: strength=%.2f, x=%.0f/%.0f, y=%.0f/%.0f, side=%.2f/%.2f, sr=%.0f",
         strength, xLowHz, xHighHz, yLowHz, yHighHz, sideGainLow, sideGainHigh,
         sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setMbc(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jfloatArray paramsObj)
{
    DECLARE_WRAPPER_B
    if (wrapper->mbc == nullptr || paramsObj == nullptr)
        return false;
    jsize len = env->GetArrayLength(paramsObj);
    if (len != MBC_PARAM_COUNT)
    {
        LOGE("JamesDspWrapper::setMbc: expected %d params, found %d",
             MBC_PARAM_COUNT, len);
        return false;
    }
    jfloat *params = env->GetFloatArrayElements(paramsObj, nullptr);
    if (params == nullptr)
        return false;

    mbc_configure(wrapper->mbc, sampleRate, params);
    mbc_set_enabled(wrapper->mbc, enable ? true : false);

    env->ReleaseFloatArrayElements(paramsObj, params, JNI_ABORT);

    LOGD("JamesDspWrapper::setMbc: enable=%d, sr=%.0f",
         (int)(enable ? 1 : 0), sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setViperAgc(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble targetPct,
    jdouble maxBoostDb)
{
    DECLARE_WRAPPER_B
    if (wrapper->viperAgc == nullptr)
        return false;

    if (!enable)
    {
        viper_agc_set_enabled(wrapper->viperAgc, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setViperAgc: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    viper_agc_configure(wrapper->viperAgc, sampleRate, targetPct, maxBoostDb);
    viper_agc_set_enabled(wrapper->viperAgc, true);

    LOGD("JamesDspWrapper::setViperAgc: target=%.0f%%, maxBoost=%.1f dB, sr=%.0f",
         targetPct, maxBoostDb, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setCure(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jint level)
{
    DECLARE_WRAPPER_B
    if (wrapper->cure == nullptr)
        return false;

    if (!enable)
    {
        cure_set_enabled(wrapper->cure, false);
        return true;
    }

    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setCure: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    cure_configure(wrapper->cure, sampleRate, level);
    cure_set_enabled(wrapper->cure, true);

    LOGD("JamesDspWrapper::setCure: level=%d, sr=%.0f", (int)level, sampleRate);
    return true;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_setTape(JNIEnv *env, jobject obj,
    jlong self, jboolean enable, jdouble sampleRate, jdouble wowPct, jdouble flutterPct,
    jdouble saturationPct, jdouble biasPct, jdouble headBumpDb, jdouble mixPct)
{
    DECLARE_WRAPPER_B
    if (wrapper->tape == nullptr)
        return false;

    if (!enable)
    {
        // The fade-out is drained by processInt16/processFloat: the module
        // stays active until the wet signal has faded to nothing.
        tape_set_enabled(wrapper->tape, false);
        return true;
    }

    // Depths, base offset and fade length depend on the sample rate;
    // re-applied when the rate becomes known.
    if (sampleRate <= 0.0)
    {
        LOGW("JamesDspWrapper::setTape: skipping, sample rate not yet known (%.0f)", sampleRate);
        return false;
    }

    tape_configure(wrapper->tape, sampleRate,
                   (float)wowPct, (float)flutterPct, (float)saturationPct,
                   (float)biasPct, (float)headBumpDb, (float)mixPct);
    tape_set_enabled(wrapper->tape, true);

    LOGD("JamesDspWrapper::setTape: wow=%.0f%%, flutter=%.0f%%, sat=%.0f%%, bias=%.0f, bump=%.1f dB, mix=%.0f%%, sr=%.0f",
         wowPct, flutterPct, saturationPct, biasPct, headBumpDb, mixPct, sampleRate);
    return true;
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *, void *)
{
#ifndef NO_CRASHLYTICS
    firebase::crashlytics::Initialize();
#endif
    LOGD("JNI_OnLoad called")
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_nativeSetThreadAffinity(
    JNIEnv *, jobject, jlong mask)
{
    cpu_set_t set;
    CPU_ZERO(&set);
    for (int cpu = 0; cpu < 64; cpu++)
        if (mask & (1LL << cpu))
            CPU_SET(cpu, &set);
    // pid 0 = calling thread; fails cleanly if the mask leaves the cgroup
    return sched_setaffinity(0, sizeof(set), &set) == 0 ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jlong JNICALL
Java_me_timschneeberger_rootlessjamesdsp_interop_JamesDspWrapper_nativeGetThreadAffinity(
    JNIEnv *, jobject)
{
    cpu_set_t set;
    CPU_ZERO(&set);
    if (sched_getaffinity(0, sizeof(set), &set) != 0)
        return 0;
    jlong mask = 0;
    for (int cpu = 0; cpu < CPU_SETSIZE && cpu < 64; cpu++)
        if (CPU_ISSET(cpu, &set))
            mask |= (1LL << cpu);
    return mask;
}
