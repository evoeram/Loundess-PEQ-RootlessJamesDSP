# The IEM spatial engine, vendored from NEURAX-FX/ViPERFX_RE (IEMDSP),
# itself derived from the GPL-3.0-or-later IEM Plug-in Suite. See NOTICE
# and upstream/UPSTREAM.md for provenance. Static library, linked into the
# wrapper library and the root-mode system effect through bridge/IemBridge.
# Included from the parent CMakeLists, so everything anchors on
# CMAKE_CURRENT_LIST_DIR.

add_library(iemdsp STATIC
        ${CMAKE_CURRENT_LIST_DIR}/bridge/IemBridge.cpp
        ${CMAKE_CURRENT_LIST_DIR}/pffft/pffft.c
        ${CMAKE_CURRENT_LIST_DIR}/resources/generated/IemResources.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/AlignedPlanarBuffer.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/FannDialogNet.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/Grain.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/GranularEncoder.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloDialogExtractor.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloDiffusion.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloDownmixDecoder.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloDownmixParams.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloDownmixProcessor.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloEncoder.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloLfeSynth.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloStft.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HaloSurroundAssigner.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/HeadphoneEq.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/IemEngine.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/IemParams.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/IemPipeline.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/IemTelemetry.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/Ku100Decoder.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/LinkedLookaheadLimiter.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/MultiEncoder.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/PartitionedMatrixConvolver.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/PlanarBlockScheduler.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/SceneRotator.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/SphericalHarmonics.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/StereoEncoder.cpp
        ${CMAKE_CURRENT_LIST_DIR}/src/StreamingResampler.cpp
        ${CMAKE_CURRENT_LIST_DIR}/upstream/efficientSHvanilla.cpp)

target_include_directories(iemdsp PUBLIC
        ${CMAKE_CURRENT_LIST_DIR}
        ${CMAKE_CURRENT_LIST_DIR}/bridge
        ${CMAKE_CURRENT_LIST_DIR}/include
        ${CMAKE_CURRENT_LIST_DIR}/pffft
        ${CMAKE_CURRENT_LIST_DIR}/resources/generated)

target_compile_features(iemdsp PUBLIC cxx_std_17)
target_compile_options(iemdsp PRIVATE -O2 -fno-exceptions -fno-rtti)
