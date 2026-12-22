/*
 * C bridge over the IEM spatial engine (IEMDSP) for the two effect hosts of
 * this repository: the local wrapper library and the root-mode system effect.
 *
 * The engine is built from a (param, value, value, value) command stream, the
 * protocol of NEURAX-FX/ViPERFX_RE's IEM parameter block (0x12000..0x12103),
 * so the app drives both hosts with the same numbers.
 *
 * Threading: process runs on the audio thread, apply on a settings or binder
 * thread. A structural change (encoder mode, render mode, ambisonics order,
 * headphone EQ, latency profile) rebuilds the engine on the calling thread
 * without holding the lock, so the active graph keeps rendering until the
 * replacement is swapped in - the same shape as ViPERFX_RE's DspGraphSlots
 * pending-graph fix. Non structural changes apply in place under the lock.
 */
#ifndef IEM_BRIDGE_H
#define IEM_BRIDGE_H

#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/* Returns NULL if the engine could not be built at this rate. */
void *iem_bridge_create(uint32_t host_sample_rate, uint32_t max_block_frames);

void iem_bridge_destroy(void *bridge);

/* Call on a rate change; rebuilds the engine and keeps the parameters.
 * Returns 1 on success, 0 if the rate is out of range or memory ran out. */
int iem_bridge_reprepare(void *bridge, uint32_t host_sample_rate,
                         uint32_t max_block_frames);

/* Applies one parameter command. Returns 1 applied in place, 2 the engine was
 * rebuilt (structural change), 0 the command was not an IEM parameter or was
 * rejected. */
int iem_bridge_apply(void *bridge, int param, int v1, int v2, int v3);

/* Renders in place over stereo interleaved samples. Returns 1 when rendered;
 * on 0 the buffer is untouched (bypass), including while disabled - the
 * engine fades itself in and out. */
int iem_bridge_process(void *bridge, float *stereo_interleaved, size_t frames);

/* 1 while the user switch is on and an engine is prepared. */
int iem_bridge_active(const void *bridge);

#ifdef __cplusplus
}
#endif

#endif /* IEM_BRIDGE_H */
