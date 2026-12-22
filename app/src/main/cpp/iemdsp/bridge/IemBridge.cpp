#include "IemBridge.h"

#include "iem/IemEngine.h"
#include "iem/IemParams.h"

#include <mutex>
#include <new>
#include <utility>

namespace {

struct IemBridge
{
    std::mutex mutex;
    iem::IemEngineConfig config{};
    iem::IemEngine engine{};
    iem::IemParams params{};
    bool prepared = false;
};

} // namespace

void *iem_bridge_create(uint32_t host_sample_rate, uint32_t max_block_frames)
{
    IemBridge *bridge = new (std::nothrow) IemBridge();
    if (bridge == nullptr) return nullptr;
    bridge->config.host_sample_rate = host_sample_rate;
    bridge->config.max_host_block_frames = max_block_frames;
    if (!bridge->engine.Prepare(bridge->config, bridge->params))
    {
        delete bridge;
        return nullptr;
    }
    bridge->prepared = true;
    return bridge;
}

void iem_bridge_destroy(void *bridge)
{
    if (bridge == nullptr) return;
    delete static_cast<IemBridge *>(bridge);
}

int iem_bridge_reprepare(void *bridge, uint32_t host_sample_rate,
                         uint32_t max_block_frames)
{
    if (bridge == nullptr) return 0;
    auto *b = static_cast<IemBridge *>(bridge);
    iem::IemEngineConfig config = b->config;
    config.host_sample_rate = host_sample_rate;
    config.max_host_block_frames = max_block_frames;
    iem::IemEngine replacement;
    if (!replacement.Prepare(config, b->params)) return 0;
    std::lock_guard<std::mutex> lock(b->mutex);
    b->config = config;
    b->engine = std::move(replacement);
    b->prepared = true;
    return 1;
}

int iem_bridge_apply(void *bridge, int param, int v1, int v2, int v3)
{
    if (bridge == nullptr) return 0;
    auto *b = static_cast<IemBridge *>(bridge);
    /* Snapshot the config and the parameters under the lock; everything
     * heavy happens without it. */
    iem::IemEngineConfig config;
    iem::IemParams current;
    {
        std::lock_guard<std::mutex> lock(b->mutex);
        config = b->config;
        current = b->params;
    }
    iem::IemParams next = current;
    const iem::ParamUpdate update =
        iem::UpdateIemParameterSnapshot(next, param, v1, v2, v3);
    if (update == iem::ParamUpdate::NOT_IEM || update == iem::ParamUpdate::INVALID)
        return 0;
    if (update == iem::ParamUpdate::UPDATED)
    {
        std::lock_guard<std::mutex> lock(b->mutex);
        if (b->prepared && !iem::HasStructuralDifference(b->params, next))
        {
            b->engine.ApplyParams(next);
            b->params = next;
            return 1;
        }
    }
    /* Structural change or the first prepare: build the replacement without
     * holding the lock - the active engine keeps rendering meanwhile - then
     * swap it in. */
    iem::IemEngine replacement;
    if (!replacement.Prepare(config, next)) return 0;
    std::lock_guard<std::mutex> lock(b->mutex);
    b->engine = std::move(replacement);
    b->params = next;
    b->prepared = true;
    return 2;
}

int iem_bridge_process(void *bridge, float *stereo_interleaved, size_t frames)
{
    if (bridge == nullptr) return 0;
    auto *b = static_cast<IemBridge *>(bridge);
    std::lock_guard<std::mutex> lock(b->mutex);
    if (!b->prepared) return 0;
    return b->engine.Process(stereo_interleaved, frames) ? 1 : 0;
}

int iem_bridge_active(const void *bridge)
{
    if (bridge == nullptr) return 0;
    auto *b = static_cast<const IemBridge *>(bridge);
    std::lock_guard<std::mutex> lock(const_cast<std::mutex &>(b->mutex));
    return (b->prepared && b->params.enable) ? 1 : 0;
}
