package me.timschneeberger.rootlessjamesdsp.service

import android.annotation.SuppressLint
import android.app.Activity
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioPlaybackConfiguration
import android.media.AudioPlaybackConfigurationHidden
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicLong
import androidx.annotation.RequiresApi
import androidx.core.content.getSystemService
import androidx.lifecycle.Observer
import androidx.lifecycle.asLiveData
import dev.rikka.tools.refine.Refine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.androideq.AndroidEq
import me.timschneeberger.rootlessjamesdsp.audio.ProcessingMode
import me.timschneeberger.rootlessjamesdsp.loopback.LoopbackCaptureClient
import me.timschneeberger.rootlessjamesdsp.loopback.LoopbackPcmSource
import me.timschneeberger.rootlessjamesdsp.loopback.LoopbackCaptureUserService
import me.timschneeberger.rootlessjamesdsp.latency.LatencyTracer
import me.timschneeberger.rootlessjamesdsp.latency.LatencyTuning
import me.timschneeberger.rootlessjamesdsp.latency.PcmWriteUnits
import me.timschneeberger.rootlessjamesdsp.latency.QueueController
import me.timschneeberger.rootlessjamesdsp.voiceisolation.PlaybackBufferAdapter
import me.timschneeberger.rootlessjamesdsp.flavor.CrashlyticsImpl
import me.timschneeberger.rootlessjamesdsp.utils.RealtimeAffinity
import me.timschneeberger.rootlessjamesdsp.interop.JamesDspLocalEngine
import me.timschneeberger.rootlessjamesdsp.recording.ProcessedRecording
import me.timschneeberger.rootlessjamesdsp.recording.RecordingState
import me.timschneeberger.rootlessjamesdsp.interop.ProcessorMessageHandler
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.model.preference.AudioEncoding
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistDatabase
import me.timschneeberger.rootlessjamesdsp.model.room.AppBlocklistRepository
import me.timschneeberger.rootlessjamesdsp.model.room.BlockedApp
import me.timschneeberger.rootlessjamesdsp.model.rootless.SessionRecordingPolicyEntry
import me.timschneeberger.rootlessjamesdsp.session.rootless.OnRootlessSessionChangeListener
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionDatabase
import me.timschneeberger.rootlessjamesdsp.session.rootless.RootlessSessionManager
import me.timschneeberger.rootlessjamesdsp.session.rootless.SessionRecordingPolicyManager
import me.timschneeberger.rootlessjamesdsp.utils.Constants
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_PREFERENCES_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SAMPLE_RATE_UPDATED
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_HARD_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_RELOAD_LIVEPROG
import me.timschneeberger.rootlessjamesdsp.utils.Constants.ACTION_SERVICE_SOFT_REBOOT_CORE
import me.timschneeberger.rootlessjamesdsp.utils.ActivePlaybackSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.AudioSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.UsbHardwareSampleRateDetector
import me.timschneeberger.rootlessjamesdsp.utils.extensions.CompatExtensions.getParcelableAs
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.registerLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.sendLocalBroadcast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.toast
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.unregisterLocalReceiver
import me.timschneeberger.rootlessjamesdsp.utils.extensions.PermissionExtensions.hasRecordPermission
import me.timschneeberger.rootlessjamesdsp.utils.notifications.Notifications
import me.timschneeberger.rootlessjamesdsp.utils.notifications.ServiceNotificationHelper
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.android.ext.android.inject
import timber.log.Timber
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder


@RequiresApi(Build.VERSION_CODES.Q)
class RootlessAudioProcessorService : BaseAudioProcessorService() {
    // System services
    private lateinit var mediaProjectionManager: MediaProjectionManager
    private lateinit var notificationManager: NotificationManager
    private lateinit var audioManager: AudioManager

    private val sampleRatePlaybackCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>?) {
            if (!isRunning) return

            // Loopback: формат микса фиксирован при регистрации policy, чужие
            // сессии не отслеживаются — детект частоты и fast-path не нужны
            if (loopbackCapture) return

            // [SPL] Быстрый mute: событие приходит в момент создания/гибели
            // трека плеера — раньше, чем пересозданную сессию отдаст dumpsys
            // (~0.5с). Вешаем mute прямо из конфига, минуя опрос
            val fastEntries = ArrayList<Triple<Int, Int, Int>>()
            configs?.forEach { config ->
                try {
                    val hidden = Refine.unsafeCast<AudioPlaybackConfigurationHidden>(config)
                    val sid = hidden.sessionId
                    val uid = hidden.clientUid
                    if (sid > 0 && uid > 0) {
                        fastEntries.add(
                            Triple(
                                sid,
                                uid,
                                config.audioAttributes?.usage ?: AudioAttributes.USAGE_UNKNOWN,
                            )
                        )
                    }
                }
                catch (ex: Exception) {
                    // Hidden API недоступен — сессию подхватит dump-путь
                }
            }
            sessionManager?.sessionDatabase?.syncFromPlaybackConfigs(fastEntries)
            Timber.d("[SPL] fast configs: ${fastEntries.size} entries [${fastEntries.joinToString(",") { "${it.first}/${it.second}" }}]")

            if (isUsbOutputConnected() && followUsbHardwareRate()) {
                applicationScope.launch(Dispatchers.IO) {
                    val sourceRate = ActivePlaybackSampleRateDetector.detect(
                        this@RootlessAudioProcessorService,
                        Process.myUid(),
                    )
                    mainHandler.post {
                        if (sourceRate > 0 && sourceRate != lastUsbSourceSampleRate) {
                            lastUsbSourceSampleRate = sourceRate
                            scheduleUsbHardwareRateReconfiguration()
                        }
                    }
                }
                return
            }

            val generation = ++sampleRateDetectionGeneration
            val callbackRate = detectActiveContentSampleRate(configs)
            if (callbackRate > 0) {
                // Рейтинг контента скачет при каждом старте/паузе трека (в миксе
                // плееры с разными 44.1/48 кГц, новые плееры отдают ставку 0).
                // Рестарт пайплайна на каждый флип создавал окна без mute →
                // SPL-удар. Применяем только устоявшийся рейтинг: новое событие
                // сдвигает задержку и отменяет предыдущую заявку
                mainHandler.postDelayed({
                    if (generation == sampleRateDetectionGeneration && isRunning)
                        applyActiveContentSampleRate(callbackRate)
                }, CONTENT_RATE_SETTLE_DELAY_MS)
                return
            }

            applicationScope.launch(Dispatchers.IO) {
                val dumpRate = ActivePlaybackSampleRateDetector.detect(
                    this@RootlessAudioProcessorService,
                    Process.myUid(),
                )
                mainHandler.postDelayed({
                    if (generation == sampleRateDetectionGeneration && isRunning) {
                        applyActiveContentSampleRate(dumpRate)
                    }
                }, CONTENT_RATE_SETTLE_DELAY_MS)
            }
        }
    }
    private val usbRouteRestart = Runnable {
        if (isRunning && !isProcessorDisposing && !isServiceDisposing) {
            if (isUsbOutputConnected() && followUsbHardwareRate()) {
                Timber.i("USB audio route changed; detecting physical hardware rate")
                scheduleUsbHardwareRateReconfiguration()
            } else {
                Timber.i("USB audio route removed; rebuilding normal output")
                restartRecording()
            }
        }
    }
    private val usbAudioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
            if (addedDevices.none(::isUsbAudioDevice)) return
            mainHandler.removeCallbacks(usbRouteRestart)
            // USB profiles are populated asynchronously after the device-added callback.
            mainHandler.postDelayed(usbRouteRestart, USB_ROUTE_SETTLE_DELAY_MS)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
            if (removedDevices.none(::isUsbAudioDevice)) return
            activeUsbHardwareSampleRate = 0
            mainHandler.removeCallbacks(usbRouteRestart)
            mainHandler.post(usbRouteRestart)
        }
    }
    private var preferredMixerAttributesListener:
        AudioManager.OnPreferredMixerAttributesChangedListener? = null

    // Media projection token
    private var mediaProjection: MediaProjection? = null
    private var mediaProjectionStartIntent: Intent? = null

    // Processing
    @Volatile
    private var recreateRecorderRequested = false
    private var recorderThread: Thread? = null

    // BUG-02: per-run cancellation token. Каждый запуск capture-потока получает
    // уникальный generation; stopRecording() инвалидирует текущее поколение, и
    // цикл завершается детерминированно, не полагаясь на interrupt() (read()/
    // write()/Future.get() его не прерывают). captureLock охраняет ссылку потока.
    private val captureGeneration = AtomicLong(0)
    private val captureLock = Any()

    // Текущие ресурсы capture-потока: нужны stopRecording(), чтобы снять
    // блокирующие IO-вызовы до join (иначе поток не завершится за timeout)
    @Volatile
    private var activeAudioRecord: AudioRecord? = null
    private var activeContentSampleRate = 0
    private var activeUsbHardwareSampleRate = 0
    private var lastUsbSourceSampleRate = 0
    private var usbHardwareRateReconfigurationPending = false
    private var sampleRateDetectionGeneration = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private var preferredUsbMixerDevice: AudioDeviceInfo? = null
    private var preferredUsbMixerAudioAttributes: AudioAttributes? = null
    private lateinit var engine: JamesDspLocalEngine
    private val isRunning: Boolean
        get() = recorderThread != null

    // Privileged loopback capture (Shizuku): альтернативный источник PCM.
    // Оригинал не рендерится на устройство (AudioPolicy LOOP_BACK) — mute-
    // механика не нужна; sessionManager в этом режиме не создаётся
    private var loopbackCapture = false
    private var loopbackClient: LoopbackCaptureClient? = null

    // Session management
    private var sessionManager: RootlessSessionManager? = null
    private var sessionLossRetryCount = 0
    @Volatile
    private var notificationSessions: Array<IEffectSession> = emptyArray()

    // Idle detection
    @Volatile
    private var isProcessorIdle = false
    @Volatile
    private var suspendOnIdle = false
    // The processing thread sleeps here while idle and is poked when that may have changed
    private val idleGate = IdleGate()

    // Saves the processed audio to a file while the user has a recording
    // going. (Port 890a0469.)
    private val recording by lazy {
        ProcessedRecording(this) {
            // The notification shows the stop-recording button while active
            runCatching {
                if (loopbackCapture)
                    ServiceNotificationHelper.pushLoopbackNotification(applicationContext)
                else
                    ServiceNotificationHelper.pushServiceNotification(applicationContext, notificationSessions)
            }
            // A sleeping idle wait has to see a recording start or end
            idleGate.poke()
        }
    }

    // Exclude restricted apps flag
    private var excludeRestrictedSessions = false

    // Whether the app list names what to process rather than what to skip
    // (port d69429b, report K12)
    private var allowlistMode = false

    // Processing mode (Standard / Low-latency / Direct)
    private var processingMode: ProcessingMode = ProcessingMode.LOW_LATENCY

    // LatencyTracer для телеметрии (Low-latency mode)
    private var latencyTracer: LatencyTracer? = null

    // Active AudioTrack reference for smooth volume control
    @Volatile
    private var activeAudioTrack: AudioTrack? = null
    private var smoothVolumeEnabled = false
    private var smoothVolumeDb = 0.0

    // Termination flags
    @Volatile
    private var isProcessorDisposing = false
    private var isServiceDisposing = false

    // Shared preferences
    private val preferences: Preferences.App by inject()
    private val preferencesVar: Preferences.Var by inject()

    // Room databases
    private val applicationScope = CoroutineScope(SupervisorJob())
    private val blockedAppDatabase by lazy { AppBlocklistDatabase.getDatabase(this, applicationScope) }
    private val blockedAppRepository by lazy { AppBlocklistRepository(blockedAppDatabase.appBlocklistDao()) }
    private val blockedApps by lazy { blockedAppRepository.blocklist.asLiveData() }
    private val blockedAppObserver = Observer<List<BlockedApp>?> {
        Timber.d("blockedAppObserver: Database changed; ignored=${!isRunning || loopbackCapture}")
        if (isRunning && !loopbackCapture)
            requestRecreate()
    }

    override fun onCreate() {
        super.onCreate()

        // Listens for the screens' record requests and repairs recordings an
        // earlier run left behind. (Port 890a0469.)
        recording.attach()

        // Get reference to system services
        // Важно: MediaProjectionManager должен использовать applicationContext,
        // иначе MediaProjection удерживает ContextImpl сервиса → утечка через native GC root
        audioManager = applicationContext.getSystemService<AudioManager>()!!
        mediaProjectionManager = applicationContext.getSystemService<MediaProjectionManager>()!!
        notificationManager = getSystemService<NotificationManager>()!!

        // Privileged loopback (Shizuku) загружается ДО sessionManager: в этом
        // режиме mute-механика не создаётся вовсе — оригинал не рендерится на
        // устройство, глушить нечего, и mute-эффекты на сессиях только навредили
        // бы (заглушили бы сам loopback-микс)
        loopbackCapture = preferences.get<Boolean>(R.string.key_privileged_loopback)
        Timber.i("Privileged loopback capture: $loopbackCapture")

        // Setup session manager (только для MediaProjection-режима)
        if (!loopbackCapture) {
            sessionManager = RootlessSessionManager(this)
            sessionManager?.sessionDatabase?.setOnSessionLossListener(onSessionLossListener)
            sessionManager?.sessionDatabase?.setOnAppProblemListener(onAppProblemListener)
            sessionManager?.sessionDatabase?.registerOnSessionChangeListener(onSessionChangeListener)
            sessionManager?.sessionPolicyDatabase?.registerOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        }

        // Setup core engine
        engine = JamesDspLocalEngine(this, ProcessorMessageHandler())
        engine.syncWithPreferences()
        audioManager.registerAudioPlaybackCallback(
            sampleRatePlaybackCallback,
            Handler(Looper.getMainLooper()),
        )
        audioManager.registerAudioDeviceCallback(usbAudioDeviceCallback, mainHandler)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerPreferredMixerAttributesListener()
        }

        // Setup general-purpose broadcast receiver
        val filter = IntentFilter()
        filter.addAction(ACTION_PREFERENCES_UPDATED)
        filter.addAction(ACTION_SAMPLE_RATE_UPDATED)
        filter.addAction(ACTION_SERVICE_RELOAD_LIVEPROG)
        filter.addAction(ACTION_SERVICE_HARD_REBOOT_CORE)
        filter.addAction(ACTION_SERVICE_SOFT_REBOOT_CORE)
        filter.addAction(Constants.ACTION_SQUIG_PEQ_CHANGED)
        filter.addAction(Constants.ACTION_BINAURAL_SET_READY)
        filter.addAction(me.timschneeberger.rootlessjamesdsp.service.VolumeKeyAccessibilityService.ACTION_VOLUME_CHANGED)
        registerLocalReceiver(broadcastReceiver, filter)

        // Setup shared preferences
        preferences.registerOnSharedPreferenceChangeListener(preferencesListener)
        loadFromPreferences(getString(R.string.key_powersave_suspend))
        loadFromPreferences(getString(R.string.key_session_exclude_restricted))
        loadFromPreferences(getString(R.string.key_blocklist_allowlist_mode))
        loadFromPreferences(getString(R.string.key_processing_mode))

        // Load smooth volume settings at startup
        smoothVolumeEnabled = preferences.get(R.string.key_smooth_volume_enabled)
        smoothVolumeDb = preferences.get<Float>(R.string.key_smooth_volume_db).toDouble()
        Timber.i("Smooth volume on startup: enabled=$smoothVolumeEnabled, vol=${smoothVolumeDb}dB")

        // Setup database observer
        blockedApps.observeForever(blockedAppObserver)

        notificationManager.cancel(Notifications.ID_SERVICE_STARTUP)

        // No need to recreate in this stage
        recreateRecorderRequested = false

        // Launch foreground service. Shizuku captures in its own privileged
        // process, so this service has mediaPlayback rather than projection FGS type.
        val fgsType = if (processingMode == ProcessingMode.DIRECT || loopbackCapture)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        else
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        startForeground(
            Notifications.ID_SERVICE_STATUS,
            ServiceNotificationHelper.createServiceNotification(this, arrayOf()),
            fgsType
        )
    }

    override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {

        Timber.d("onStartCommand")

        // Handle intent action
        when (intent.action) {
            null -> {
                Timber.wtf("onStartCommand: intent.action is null")
            }
            ACTION_START -> {
                Timber.d("Starting service")
            }
            ACTION_STOP -> {
                Timber.d("Stopping service")
                // Без сброса ProfileManager считает DSP включённым и показывает overlay
                // «Ask on connection», а повторный старт сервиса молча возобновляет обработку
                preferences.set(R.string.key_powered_on, false)
                stopSelf()
                return START_NOT_STICKY
            }
            // The notification's Stop-recording button. Stops only the file;
            // the capture keeps going. (Port 890a0469.)
            RecordingState.ACTION_NOTIFICATION_STOP -> {
                recording.stop()
                return START_STICKY
            }
        }

        if (isRunning) {
            return START_NOT_STICKY
        }

        // Cancel outdated notifications
        notificationManager.cancel(Notifications.ID_SERVICE_SESSION_LOSS)
        notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)

        // Direct Mode and privileged loopback must work without projection extras.
        val isDirectMode = processingMode == ProcessingMode.DIRECT
        val needsProjection = !isDirectMode && !loopbackCapture
        mediaProjectionStartIntent = if (needsProjection)
            intent.extras?.getParcelableAs(EXTRA_MEDIA_PROJECTION_DATA)
        else
            null

        mediaProjection = if (!needsProjection) {
            null
        } else {
            try {
                mediaProjectionManager.getMediaProjection(
                    Activity.RESULT_OK,
                    mediaProjectionStartIntent!!
                )
            } catch (ex: Exception) {
                Timber.e("Failed to acquire media projection")
                sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
                Timber.e(ex)
                null
            }
        }

        mediaProjection?.registerCallback(projectionCallback, Handler(Looper.getMainLooper()))

        if (mediaProjection != null || !needsProjection) {
            startRecording()
            sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STARTED))
        } else {
            Timber.w("Failed to capture audio")
            stopSelf()
        }

        return START_REDELIVER_INTENT
    }

    override fun onDestroy() {
        isServiceDisposing = true

        // Сервис уничтожен — DSP больше не обрабатывает звук
        preferences.set(R.string.key_powered_on, false)

        // Release the projection FIRST (port b387a23, report K12-adjacent
        // teardown order): if anything below fails, the capture must still be
        // handed back or every app on the device stays silent until this
        // process is killed.
        // Native code holds an internal callback that retains MediaProjection → ContextImpl → Service.
        // unregisterCallback removes our callback; stop() releases the native projection.
        // Setting to null allows GC to collect the Service once native releases its reference.
        mediaProjection?.unregisterCallback(projectionCallback)
        mediaProjection?.stop()
        mediaProjection = null
        mediaProjectionStartIntent = null

        // Stop recording and release engine
        // Очищаем listener ДО обнуления ссылки: binder может продержать Stub
        // (native GC root) неопределённое время после unbind, и пока client жив,
        // его listener анонимно захватывает сервис → утечка (LeakCanary #3119e6b)
        loopbackClient?.listener = null
        loopbackClient?.stop()
        loopbackClient = null
        stopRecording()
        // Finish the file and stop listening for requests. Waits on the main
        // thread, so its timeout is the shorter one. (Port 890a0469.)
        try { recording.close() } catch (ex: Exception) { Timber.e(ex, "Failed to close the recording") }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            clearPreferredUsbMixer()
        }
        engine.close()

        // BUG-02: после onDestroy не должно остаться callbacks/coroutines,
        // способных перезапустить capture loop (usbRouteRestart, отложенные
        // определения ставок, detector-корутины)
        mainHandler.removeCallbacksAndMessages(null)
        applicationScope.cancel()

        // Stop foreground service
        stopForeground(STOP_FOREGROUND_REMOVE)

        // Notify app about service termination
        sendLocalBroadcast(Intent(Constants.ACTION_SERVICE_STOPPED))

        // Unregister database observer
        blockedApps.removeObserver(blockedAppObserver)
        audioManager.unregisterAudioPlaybackCallback(sampleRatePlaybackCallback)
        audioManager.unregisterAudioDeviceCallback(usbAudioDeviceCallback)
        mainHandler.removeCallbacks(usbRouteRestart)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            unregisterPreferredMixerAttributesListener()
        }

        // Unregister receivers and release resources
        unregisterLocalReceiver(broadcastReceiver)

        sessionManager?.sessionPolicyDatabase?.unregisterOnRestrictedSessionChangeListener(onSessionPolicyChangeListener)
        sessionManager?.sessionDatabase?.unregisterOnSessionChangeListener(onSessionChangeListener)
        sessionManager?.destroy()

        preferences.unregisterOnSharedPreferenceChangeListener(preferencesListener)
        // Уведомление состояния висит всегда: после остановки остаётся постоянное
        // «выключенное» уведомление с кнопкой запуска DSP
        ServiceNotificationHelper.pushDisabledNotification(this)

        stopSelf()
        super.onDestroy()
    }

    // Preferences listener
    private val preferencesListener = SharedPreferences.OnSharedPreferenceChangeListener {
            _, key ->
        loadFromPreferences(key)
    }

    // Projection termination callback
    // WeakReference предотвращает утечку сервиса через native GC root в MediaProjection callback.
    // См. LeakCanary: GC Root: Global variable in native code → MediaProjectionCallback → this$0 → Service
    private val projectionCallback = object: MediaProjection.Callback() {
        private val serviceRef = WeakReference(this@RootlessAudioProcessorService)
        private val prefsVar = preferencesVar
        override fun onStop() {
            val service = serviceRef.get() ?: return
            if(service.isServiceDisposing) {
                // Planned shutdown
                return
            }

            if(prefsVar.get<Boolean>(R.string.key_is_activity_active)) {
                // Activity in foreground, toast too disruptive
                return
            }

            Timber.w("Capture permission revoked. Stopping service.")

            service.sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))

            service.toast(service.getString(R.string.capture_permission_revoked_toast))

            service.notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
            service.stopSelf()
        }
    }

    // General purpose broadcast receiver
    private val broadcastReceiver: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                // Fs-зависимые ViPER extras (attack/release компрессора, полка
                // Clarity, постоянные времени AGC, LPF Cure, задержка tape)
                // пересчитываются в C только в root-режиме (jamesdsp.c при смене
                // fs); rootless-обёртка хранит коэффициенты, поэтому на смену fs
                // их нужно пересинхронизировать.
                // Каждая карточка, а не только этот список: большинство эффектов
                // выводит задержки/фильтры/постоянные времени из частоты в момент
                // прихода настроек и не имеет собственного rate-refresh, а sync
                // пересылает только изменившиеся карточки. clearCache делает
                // изменёнными все namespace, как при soft reboot (port fd2c634,
                // report K8). forceRefresh в JamesDspWrapper.setSamplingRate
                // намеренно остаётся false (K8.2): ветка forceRefresh в
                // JamesDSPSetSampleRate ничего не знает про peq_loudness/
                // dynamicEq/fetcomp и прочие JNI-эффекты форка — их пересобирает
                // только полный resync, который и делает эта строка.
                ACTION_SAMPLE_RATE_UPDATED -> { engine.clearCache(); engine.syncWithPreferences() }
                ACTION_PREFERENCES_UPDATED -> engine.syncWithPreferences()
                // A head set finished preparing in the background.
                Constants.ACTION_BINAURAL_SET_READY -> engine.syncWithPreferences(arrayOf(Constants.PREF_BINAURAL))
                Constants.ACTION_SQUIG_PEQ_CHANGED -> engine.syncWithPreferences(arrayOf(Constants.PREF_SQUIG, Constants.PREF_PEQ))
                ACTION_SERVICE_RELOAD_LIVEPROG -> engine.syncWithPreferences(arrayOf(Constants.PREF_LIVEPROG))
                ACTION_SERVICE_HARD_REBOOT_CORE -> restartRecording()
                ACTION_SERVICE_SOFT_REBOOT_CORE -> requestAudioRecordRecreation()
                me.timschneeberger.rootlessjamesdsp.service.VolumeKeyAccessibilityService.ACTION_VOLUME_CHANGED -> {
                    smoothVolumeDb = intent.getDoubleExtra(
                        me.timschneeberger.rootlessjamesdsp.service.VolumeKeyAccessibilityService.EXTRA_VOLUME_DB, 0.0
                    )
                    smoothVolumeEnabled = true
                    applySmoothVolume()
                    Timber.i("Smooth volume applied: ${smoothVolumeDb}dB")
                }
            }
        }
    }

    // Session loss listener
    private val onSessionLossListener = object: RootlessSessionDatabase.OnSessionLossListener {
        override fun onSessionLost(sid: Int) {
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_loss_ignore)) {
                // Check if retry count exceeded
                if(sessionLossRetryCount < SESSION_LOSS_MAX_RETRIES) {
                    // Retry
                    sessionLossRetryCount++
                    Timber.d("Session lost. Retry count: $sessionLossRetryCount/$SESSION_LOSS_MAX_RETRIES")
                    sessionManager?.pollOnce(false)
                    restartRecording()
                    return
                }
                else {
                    sessionLossRetryCount = 0
                    Timber.d("Giving up on saving session. User interaction required.")
                }

                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)
                ServiceNotificationHelper.pushSessionLossNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent)
                this@RootlessAudioProcessorService.toast(getString(R.string.session_control_loss_toast), false)
                Timber.w("Terminating service due to session loss")
                stopSelf()
            }
        }
    }

    // Session change listener
    private val onSessionChangeListener = object : OnRootlessSessionChangeListener {
        override fun onSessionChanged(sessionList: HashMap<Int, IEffectSession>) {
            isProcessorIdle = sessionList.size == 0
            idleGate.poke()
            Timber.d("onSessionChanged: isProcessorIdle=$isProcessorIdle")

            notificationSessions = sessionList.values.toTypedArray()

            ServiceNotificationHelper.pushServiceNotification(
                this@RootlessAudioProcessorService,
                notificationSessions
            )
        }
    }

    // App problem listener
    private val onAppProblemListener = object : RootlessSessionDatabase.OnAppProblemListener {
        override fun onAppProblemDetected(uid: Int) {
            // Push notification if enabled
            if(!preferences.get<Boolean>(R.string.key_session_app_problem_ignore)) {
                // Request users attention
                notificationManager.cancel(Notifications.ID_SERVICE_STATUS)

                // Determine if we should redirect instantly, or push a non-intrusive notification
                if(preferencesVar.get<Boolean>(R.string.key_is_activity_active) ||
                    preferencesVar.get<Boolean>(R.string.key_is_app_compat_activity_active)) {
                    startActivity(
                        ServiceNotificationHelper.createAppTroubleshootIntent(
                            this@RootlessAudioProcessorService,
                            mediaProjectionStartIntent,
                            uid,
                            directLaunch = true
                        )
                    )
                    notificationManager.cancel(Notifications.ID_SERVICE_APPCOMPAT)
                }
                else
                    ServiceNotificationHelper.pushAppIssueNotification(this@RootlessAudioProcessorService, mediaProjectionStartIntent, uid)

                this@RootlessAudioProcessorService.toast(getString(R.string.session_app_compat_toast), false)
                Timber.w("Terminating service due to app incompatibility; redirect user to troubleshooting options")
                stopSelf()
            }
        }
    }

    // Session policy change listener
    private val onSessionPolicyChangeListener = object : SessionRecordingPolicyManager.OnSessionRecordingPolicyChangeListener {
        override fun onSessionRecordingPolicyChanged(sessionList: HashMap<String, SessionRecordingPolicyEntry>, isMinorUpdate: Boolean) {
            if(!this@RootlessAudioProcessorService.excludeRestrictedSessions) {
                Timber.d("onRestrictedSessionChanged: blocked; excludeRestrictedSessions disabled")
                return
            }

            if(!isMinorUpdate) {
                Timber.d("onRestrictedSessionChanged: major update detected; requesting soft-reboot")
                requestAudioRecordRecreation()
            }
            else {
                Timber.d("onRestrictedSessionChanged: minor update detected")
            }
        }
    }

    private fun loadFromPreferences(key: String?){
        when (key) {
            getString(R.string.key_powersave_suspend) -> {
                suspendOnIdle = preferences.get<Boolean>(R.string.key_powersave_suspend)
                idleGate.poke()
                Timber.d("Suspend on idle set to $suspendOnIdle")
            }
            getString(R.string.key_session_exclude_restricted) -> {
                excludeRestrictedSessions = preferences.get<Boolean>(R.string.key_session_exclude_restricted)
                Timber.d("Exclude restricted set to $excludeRestrictedSessions")

                requestAudioRecordRecreation()
            }
            getString(R.string.key_privileged_loopback) -> {
                val newMode = preferences.get<Boolean>(R.string.key_privileged_loopback)
                if (newMode != loopbackCapture) {
                    Timber.i("Privileged loopback mode switched to $newMode; restarting capture")
                    loopbackCapture = newMode
                    if (isRunning) restartRecording()
                }
            }
            getString(R.string.key_blocklist_allowlist_mode) -> {
                allowlistMode = preferences.get<Boolean>(R.string.key_blocklist_allowlist_mode)
                Timber.d("App list allowlist mode set to $allowlistMode")

                // Android bakes the matching rules into the AudioRecord when
                // it is built, so flipping this changes nothing until the
                // recorder is rebuilt.
                requestAudioRecordRecreation()
            }
            getString(R.string.key_processing_mode) -> {
                        val modeInt = preferences.get<String>(R.string.key_processing_mode).toIntOrNull() ?: 1
                        val newMode = ProcessingMode.fromInt(modeInt)
                        Timber.i("Processing mode set to $newMode")
                        processingMode = newMode
                        // Всегда перенастраиваем AndroidEq и перезапускаем capture loop.
                        // При смене режима меняется supportsParametricEqCascade() (Direct→false, остальные→true),
                        // поэтому engine.syncWithPreferences() обязателен для перенастройки PEQ/GEQ.
                        AndroidEq.configure(androidEqSettings(newMode))
                        if (isRunning) {
                            restartRecording()
                            // Перенастраиваем engine: PEQ переключается между native cascade и GraphicEQ fallback
                            engine.syncWithPreferences()
                        }
                    }
            getString(R.string.key_android_eq_limiter) -> {
                if (AndroidEq.configure(androidEqSettings(processingMode))) {
                    if (isRunning) restartRecording()
                }
            }
            getString(R.string.key_android_eq_latency) -> {
                if (AndroidEq.configure(androidEqSettings(processingMode))) {
                    if (isRunning) restartRecording()
                }
            }
        }
    }

    /** Создаёт настройки AndroidEq из текущих preferences для заданного режима. */
    private fun androidEqSettings(mode: ProcessingMode = processingMode) = AndroidEq.Settings(
        enabled = mode == ProcessingMode.DIRECT,
        blockSize = preferences.get<String>(R.string.key_android_eq_latency).toIntOrNull() ?: AndroidEq.DEFAULT_BLOCK_SIZE,
        limiter = preferences.get<Boolean>(R.string.key_android_eq_limiter),
        sampleRate = determineSamplingRate(),
    )

    // Request recreation of the AudioRecord object to update AudioPlaybackRecordingConfiguration
    fun requestAudioRecordRecreation() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("recreateAudioRecorder: service or processor already disposing")
            return
        }

        recreateRecorderRequested = true
        idleGate.poke()
    }

    private fun requestRecreate() {
        recreateRecorderRequested = true
        idleGate.poke()
    }

    // Start recording thread
    @SuppressLint("BinaryOperationInTimber")
    private fun startRecording() {
        synchronized(captureLock) {
            if (recorderThread?.isAlive == true) {
                // BUG-02: два живых capture loop не должны существовать одновременно
                Timber.e("startRecording: capture thread already running; ignoring start request")
                return
            }
        }
        // Direct Mode: capture loop не запускается.
        // AndroidEq создаёт DynamicsProcessing для каждой сессии приложения.
        // RECORD_AUDIO permission не требуется в Direct Mode.
        if (AndroidEq.isEnabled) {
            Timber.i("Direct Mode: skipping capture loop, using Android EQ only")
            // В Direct Mode capture loop не запускается, но engine.sampleRate
            // нужен для корректного расчёта biquad-коэффициентов PEQ (fallback-merge).
            val directSampleRate = determineSamplingRate()
            if(engine.sampleRate.toInt() != directSampleRate) {
                Timber.d("Direct Mode: sample rate set to ${directSampleRate}Hz")
                engine.sampleRate = directSampleRate.toFloat()
            }
            // Синхронизируем настройки: supportsParametricEqCascade() теперь false → PEQ через fallback
            engine.syncWithPreferences()
            sessionManager?.pollOnce(false)
            synchronized(captureLock) {
                if (recorderThread?.isAlive == true) {
                    Timber.e("Direct Mode: capture thread already running; ignoring start request")
                    return
                }
                // Токен выделяем до создания потока: stop() инкрементит generation
                // после нас, и только что созданный поток гарантированно его увидит
                val runGeneration = captureGeneration.incrementAndGet()
                recorderThread = Thread {
                    while (captureGeneration.get() == runGeneration) {
                        try {
                            Thread.sleep(1000)
                        } catch (e: InterruptedException) {
                            break
                        }
                    }
                }
                recorderThread!!.start()
            }
            return
        }

        // Privileged loopback (Shizuku): Recording permission не нужна — sink
        // REMOTE_SUBMIX живёт в shell-процессе UserService. Формат фиксирован
        // policy (48 кГц стерео PCM16); смена ставки контента отключена.
        if (loopbackCapture) {
            Timber.i("Privileged loopback capture mode")
            // One client per processor service. Repeated start/stop cycles create
            // new generations inside it, not independent Shizuku bindings.
            val client = loopbackClient ?: LoopbackCaptureClient(applicationContext).also {
                loopbackClient = it
            }
            if (!client.isShizukuReady()) {
                Timber.e("Privileged loopback: Shizuku is not running or not granted")
                toast(getString(R.string.privileged_loopback_start_failed), false)
                ServiceNotificationHelper.pushDisabledNotification(this)
                stopSelf()
                return
            }
            client.listener = object : LoopbackCaptureClient.Listener {
                override fun onStarted(sampleRate: Int, channels: Int) {
                    Timber.i("[Loopback] pipeline source ready: ${sampleRate} Hz / $channels ch")
                }

                override fun onError(code: Int, message: String) {
                    Timber.e("[Loopback] fatal: $code $message")
                    toast(getString(R.string.privileged_loopback_start_failed), false)
                    stopSelf()
                }

                override fun onStopped() {
                    Timber.i("[Loopback] capture stopped")
                }
            }
            loopbackClient = client
        }

        // Sanity check (only for capture-loop modes; loopback не требует RECORD_AUDIO)
        if (!loopbackCapture && !hasRecordPermission()) {
            Timber.e("Record audio permission missing. Can't record")
            stopSelf()
            return
        }

        // Load preferences
        val requestedEncoding = if (loopbackCapture) AudioEncoding.PcmShort else AudioEncoding.fromInt(
            preferences.get<String>(R.string.key_audioformat_encoding).toIntOrNull() ?: 1
        )
        val sampleRate = if (loopbackCapture) LoopbackCaptureUserService.SAMPLE_RATE else determineSamplingRate()
        // A running recording cannot follow a rate change; it is stopped and
        // saved as it is. (Port 890a0469.)
        recording.onPipelineStarting(sampleRate)
        val requestedEncodingFormat = when (requestedEncoding) {
            AudioEncoding.PcmShort -> AudioFormat.ENCODING_PCM_16BIT
            else -> AudioFormat.ENCODING_PCM_FLOAT
        }
        val outputFormat = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            configurePreferredUsbMixer(sampleRate, requestedEncodingFormat)
        } else {
            null
        } ?: buildOutputAudioFormat(requestedEncodingFormat, sampleRate)
        val encodingFormat = requestedEncodingFormat
        val encoding = requestedEncoding
        val bufferSize = preferences.get<Float>(R.string.key_audioformat_buffersize).toInt()
        val bufferSizeBytes = when (encoding) {
            AudioEncoding.PcmFloat -> bufferSize * Float.SIZE_BYTES
            else -> bufferSize * Short.SIZE_BYTES
        }

        // Low-latency tuning (PEQHUB approach: persistence + debug override)
        val tuning = LatencyTuning.load(this, processingMode.isLowLatency())
        // Privileged capture already arrives in exact 20 ms blocks. Preserve that cadence
        // instead of aggregating it into the user buffer size (5632 frames = 117 ms on
        // this device): the AudioTrack may hold only 3844 frames, so every large block
        // starved the mixer and produced audible underruns in every DSP effect.
        val readFrames = if (loopbackCapture) LoopbackCaptureUserService.PCM_BLOCK_FRAMES
            else if (tuning.readFrames > 0) tuning.readFrames else bufferSize
        val readSamples = readFrames * 2 // 2 канала

        // Privileged capture and the output device have independent clocks. Bound
        // playback to seven 20 ms blocks so clock drift cannot accumulate into PCM
        // overflow; QueueController fades around a compensating drop when required.
        val maxQueueFrames = if (loopbackCapture && tuning.maxQueueFrames <= 0)
            readFrames * 7 else tuning.maxQueueFrames
        val queueControl = QueueController(maxQueueFrames)
        // Voice Isolation may grow the playback buffer in normal capture modes. Privileged
        // capture uses the fixed queue above: on this OEM, setBufferSizeInFrames() itself
        // causes a recurring underrun even when the requested size does not change.
        val voiceIsolationBuffer = PlaybackBufferAdapter(sampleRate)

        // LatencyTracer (PEQHUB approach: AudioTimestamp-based, marker detection)
        val tracer = LatencyTracer(sampleRate, tuning.trace)
        latencyTracer = tracer
        if (tuning.trace) {
            tracer.logConfig(org.json.JSONObject()
                .put("sample_rate", sampleRate)
                .put("buffer_size", bufferSize)
                .put("read_frames", readFrames)
                .put("track_buffer_frames", tuning.trackBufferFrames)
                .put("low_latency_track", tuning.lowLatencyTrack)
                .put("urgent_priority", tuning.urgentPriority)
                .put("max_queue_frames", maxQueueFrames)
                .put("processing_mode", processingMode.name))
        }

        Timber.i("Sample rate: $sampleRate; Encoding: ${encoding.name}; " +
                "Buffer size: $bufferSize; Buffer size (bytes): $bufferSizeBytes ; " +
                "HAL buffer size (bytes): ${determineBufferSize()}; " +
                "Mode: $processingMode; Read frames: $readFrames; Max queue: $maxQueueFrames")

        // Create recorder and track
        var recorder: AudioRecord? = null
        val track: AudioTrack
        try {
            if (loopbackCapture) {
                // UserService (shell UID) поднимет policy и начнёт качать PCM в
                // pcmSource; read() ниже блокируется до первого блока
                loopbackClient?.start()
            } else {
                recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
            }
            track = buildAudioTrack(
                outputFormat,
                bufferSize * bytesPerSample(outputFormat.encoding),
                tuning,
                privilegedCapture = loopbackCapture,
            )
            activeAudioTrack = track
            activeAudioRecord = recorder
            // Apply current smooth volume if enabled
            if (smoothVolumeEnabled) {
                applySmoothVolume()
            }
        }
        catch(ex: Exception) {
            Timber.e("Failed to create initial audio record/track")
            Timber.e(ex)
            toast(getString(R.string.privileged_loopback_start_failed), false)
            loopbackClient?.stop()
            loopbackClient = null
            stopSelf()
            return
        }

        if(engine.sampleRate.toInt() != sampleRate) {
            Timber.d("Sampling rate changed to ${sampleRate}Hz")
            engine.sampleRate = sampleRate.toFloat()
        }

        // Устанавливаем приоритет потока для Low-latency
        if (tuning.urgentPriority) {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            } catch (ex: Exception) {
                Timber.w("Failed to set URGENT_AUDIO priority: ${ex.message}")
            }
        }

        // TODO Move all audio-related code to C++
        val pcmSource: LoopbackPcmSource? = loopbackClient?.pcmSource
        // Клиент своего поколения: finally не должен остановить чужой (новый)
        // клиент после restart (BUG-02)
        val ownLoopbackClient = loopbackClient
        // Уникальный токен поколения выделяем до создания потока: stopRecording()
        // инкрементит generation после нас, и поток гарантированно увидит остановку.
        // Цикл завершается даже если interrupt() не достигнут блокирующим вызовом.
        val runGeneration = captureGeneration.incrementAndGet()
        val captureThread = Thread {
            try {
                // This thread does all DSP plus the enhancer inferences; on a 20 ms
                // budget it must not compete with UI/GC threads at default nice 0
                // (observed: ~2.4k nonvoluntary context switches while playing).
                // Unconditional, matching the voice-isolation worker; setting the
                // priority in startRecording() would only affect the main thread.
                try {
                    android.os.Process.setThreadPriority(
                        android.os.Process.THREAD_PRIORITY_URGENT_AUDIO,
                    )
                } catch (ex: Exception) {
                    Timber.w("Failed to set capture URGENT_AUDIO priority: ${ex.message}")
                }
                // The DSP chain is real-time work; keep it off the LITTLE cluster
                RealtimeAffinity.pin()
                // Rebuilding the processing pipeline must not overwrite the current
                // session-aware notification with a false "idle" state.
                if (loopbackCapture) {
                    // В loopback-режиме список сессий пуст — показываем статус захвата
                    ServiceNotificationHelper.pushLoopbackNotification(applicationContext)
                } else {
                    ServiceNotificationHelper.pushServiceNotification(
                        applicationContext,
                        notificationSessions,
                    )
                }

                // Буферы аллоцируются под readSamples, а не bufferSize
                val floatBuffer = FloatArray(readSamples)
                val floatOutBuffer = FloatArray(readSamples)
                val shortBuffer = ShortArray(readSamples)
                val shortOutBuffer = ShortArray(readSamples)
                val packedOutputBuffer = ByteBuffer
                    .allocateDirect(readSamples * Int.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder())

                // [SPL] Диагностика удара при переключении трека: capture снимает сигнал
                // до mute-эффекта, поэтому onset = момент физического старта трека.
                // Сравнение с логом "[SPL] attach" даёт окно немыленного звука
                var consecutiveSilentBlocks = 0
                var gapStartAt = 0L

                // Тишина в capture = трек рвётся: сейчас открывается окно
                // смерти сессии (release -> create), которое короче обычного
                // интервала опроса. Сообщаем sessionManager'у — он учащает
                // refs-опрос audioflinger, пока capture молчит
                var captureGapNotified = false
                fun notifyCaptureGap(active: Boolean) {
                    if (captureGapNotified == active) return
                    captureGapNotified = active
                    applicationScope.launch {
                        sessionManager?.onCaptureSilenceChanged(active)
                    }
                }

                fun isSilentBlock(buf: FloatArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i]
                        if (v > 5e-4f || v < -5e-4f) return false
                    }
                    return true
                }
                fun isSilentBlockShort(buf: ShortArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i].toInt()
                        if (v > 16 || v < -16) return false
                    }
                    return true
                }

                // Silence gate (port b980c22, report K12): session-based idle
                // never fires while an app sits paused holding its audio
                // session, so the pipeline used to process pure silence
                // indefinitely. After 20 s of digital silence (longer than
                // the longest reverb tail) the DSP chain and output track are
                // skipped; capture keeps running so the first non-silent
                // buffer resumes instantly and loses nothing. The gate counts
                // only true digital silence, and only under the existing
                // suspend-on-idle opt-in.
                var silenceGateSecs = 0.0
                var bufferGated = false
                fun updateSilenceGate(silentBuffer: Boolean, bufferSecs: Double): Boolean {
                    silenceGateSecs = if (silentBuffer) silenceGateSecs + bufferSecs else 0.0
                    return silenceGateSecs >= 20.0
                }
                fun isDigitallySilentShort(buf: ShortArray, n: Int): Boolean {
                    for (i in 0 until n) if (buf[i].toInt() != 0) return false
                    return true
                }
                fun isDigitallySilentFloat(buf: FloatArray, n: Int): Boolean {
                    for (i in 0 until n) {
                        val v = buf[i]
                        if (v > 1e-7f || v < -1e-7f) return false
                    }
                    return true
                }

                while (captureGeneration.get() == runGeneration) {
                    if(recreateRecorderRequested) {
                        recreateRecorderRequested = false
                        Timber.d("Recreating recorder without stopping thread...")

                        if (loopbackCapture) {
                            // Пересоздание = перезапуск UserService-захвата
                            // (policy перерегистрируется с тем же форматом)
                            pcmSource?.clear()
                            loopbackClient?.let { client ->
                                runCatching {
                                    client.stop()
                                    client.start()
                                }.onFailure {
                                    Timber.e(it, "[Loopback] capture restart failed")
                                    stopSelf()
                                    return@Thread
                                }
                            }
                            Timber.d("Loopback capture restarted")
                        } else {
                            // Suspend track, release recorder
                            recorder?.stop()
                            track.stop()
                            recorder?.release()

                            if (mediaProjection == null) {
                                Timber.e("Media projection handle is null, stopping service")
                                stopSelf()
                                return@Thread
                            }

                            // Recreate recorder with new AudioPlaybackRecordingConfiguration
                            recorder = buildAudioRecord(encodingFormat, sampleRate, bufferSizeBytes)
                            Timber.d("Recorder recreated")
                        }
                    }

                    // Suspend core while idle
                    // Loopback: recorder живёт в shell-процессе — только пропускаем
                    // обработку (очередь PCM переполняется и дропает старые блоки)
                    if(!loopbackCapture && isProcessorIdle && suspendOnIdle)
                    {
                        if(recorder?.state == AudioRecord.STATE_INITIALIZED &&
                            recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING)
                            recorder?.stop()
                        if(track.state == AudioTrack.STATE_INITIALIZED &&
                            track.playState != AudioTrack.PLAYSTATE_STOPPED)
                            track.stop()

                        // Asleep until a session appears, a rebuild is asked for
                        // or the thread is stopped (an interrupt ends the wait too)
                        try {
                            idleGate.awaitWhile {
                                isProcessorIdle && suspendOnIdle && !recreateRecorderRequested &&
                                        !isProcessorDisposing
                            }
                        }
                        catch(e: InterruptedException) {
                            break
                        }
                        continue
                    }

                    // Resume recorder if suspended (capture keeps running even
                    // while the silence gate holds the output stopped)
                    if(!loopbackCapture &&
                        recorder?.recordingState == AudioRecord.RECORDSTATE_STOPPED) {
                        recorder?.startRecording()
                        tracer.onRecorderStarted()
                    }

                    // Чтение маленькими блоками (Low-latency) или полный буфер (Standard)
                    tracer.beginBlock()
                    if(encoding == AudioEncoding.PcmShort) {
                        val samples = if (loopbackCapture)
                            pcmSource!!.read(shortBuffer, 0, shortBuffer.size)
                        else
                            recorder!!.read(shortBuffer, 0, shortBuffer.size, AudioRecord.READ_BLOCKING)
                        if (samples > 0) {
                            tracer.onRead(recorder, shortBuffer, samples)
                            if (isSilentBlockShort(shortBuffer, samples)) {
                                if (consecutiveSilentBlocks == 0)
                                    gapStartAt = android.os.SystemClock.elapsedRealtime()
                                consecutiveSilentBlocks++
                                if (consecutiveSilentBlocks >= 5)
                                    notifyCaptureGap(true)
                            }
                            else {
                                if (consecutiveSilentBlocks >= 5)
                                    Timber.i("[SPL] audio onset after ${android.os.SystemClock.elapsedRealtime() - gapStartAt}ms silence")
                                consecutiveSilentBlocks = 0
                                notifyCaptureGap(false)
                            }
                            // Silence gate (port b980c22, report K12): 20 s of
                            // digital silence (suspend-on-idle opt-in only)
                            // stops the output track and skips the DSP chain;
                            // capture keeps running, so the first non-silent
                            // block below resumes playback without losing it.
                            val bufferSecs = samples / 2.0 / sampleRate
                            // While a recording runs the gate must not skip
                            // the chain: the file is fed from the output step,
                            // so a skipped stretch would be missing from it
                            // and a 60 s pause would save as 20 s. The silence
                            // is recorded as silence instead. (Port 3f022e24.)
                            if (updateSilenceGate(suspendOnIdle && !RecordingState.isActive && isDigitallySilentShort(shortBuffer, samples), bufferSecs)) {
                                if (!bufferGated) {
                                    bufferGated = true
                                    if (track.playState != AudioTrack.PLAYSTATE_STOPPED)
                                        track.stop()
                                    Timber.i("Silence gate: DSP chain and output stopped after 20 s of digital silence")
                                }
                                continue
                            }
                            if (bufferGated) {
                                bufferGated = false
                                Timber.i("Silence gate: audio resumed, output restarted instantly")
                            }
                            // Resume track if suspended
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                track.play()
                                tracer.onTrackStarted()
                                queueControl.onTrackStarted()
                            }
                            // Обработка выполняется всегда, кроме закрытого
                            // silence-gate: после 20с цифровой тишины DSP-state
                            // затух ниже слышимости (дольше любого хвоста реверба).
                            // In-place: тот же буфер подаётся на вход и выход — нативный движок
                            // видит один и тот же массив и обрабатывает без промежуточной копии
                            engine.processInt16(shortBuffer, shortBuffer)
                            tracer.onProcessed()
                            if (queueControl.shouldDrop()) {
                                tracer.onDropped(samples / 2)
                            } else {
                                queueControl.shape(track, shortBuffer, samples)
                                val written = writeShortOutput(
                                    track,
                                    outputFormat.encoding,
                                    shortBuffer,
                                    samples,
                                    floatOutBuffer,
                                    packedOutputBuffer,
                                )
                                queueControl.onWritten(written)
                                tracer.onWritten(track, shortBuffer, written)
                                if (voiceIsolationBuffer.onBlock(track, engine.isVoiceIsolationActive(), engine.voiceIsolationHopMs(), allowResize = !loopbackCapture))
                                    Timber.d("${engine.voiceIsolationStats()} buffer=${voiceIsolationBuffer.status}")
                            }
                        }
                    }
                    else {
                        val samples = if (loopbackCapture)
                            throw IllegalStateException("Float encoding is not available in loopback mode")
                        else
                            recorder!!.read(floatBuffer, 0, floatBuffer.size, AudioRecord.READ_BLOCKING)
                        if (samples > 0) {
                            tracer.onRead(recorder, floatBuffer, samples)
                            if (isSilentBlock(floatBuffer, samples)) {
                                if (consecutiveSilentBlocks == 0)
                                    gapStartAt = android.os.SystemClock.elapsedRealtime()
                                consecutiveSilentBlocks++
                                if (consecutiveSilentBlocks >= 5)
                                    notifyCaptureGap(true)
                            }
                            else {
                                if (consecutiveSilentBlocks >= 5)
                                    Timber.i("[SPL] audio onset after ${android.os.SystemClock.elapsedRealtime() - gapStartAt}ms silence")
                                consecutiveSilentBlocks = 0
                                notifyCaptureGap(false)
                            }
                            // Silence gate (port b980c22, report K12): 20 s of
                            // digital silence (suspend-on-idle opt-in only)
                            // stops the output track and skips the DSP chain;
                            // capture keeps running, so the first non-silent
                            // block below resumes playback without losing it.
                            val bufferSecs = samples / 2.0 / sampleRate
                            // Same as the short path: a recording keeps the
                            // gate open so the file holds the whole timeline.
                            // (Port 3f022e24.)
                            if (updateSilenceGate(suspendOnIdle && !RecordingState.isActive && isDigitallySilentFloat(floatBuffer, samples), bufferSecs)) {
                                if (!bufferGated) {
                                    bufferGated = true
                                    if (track.playState != AudioTrack.PLAYSTATE_STOPPED)
                                        track.stop()
                                    Timber.i("Silence gate: DSP chain and output stopped after 20 s of digital silence")
                                }
                                continue
                            }
                            if (bufferGated) {
                                bufferGated = false
                                Timber.i("Silence gate: audio resumed, output restarted instantly")
                            }
                            // Resume track if suspended
                            if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                                track.play()
                                tracer.onTrackStarted()
                                queueControl.onTrackStarted()
                            }
                            // Обработка выполняется всегда, кроме закрытого
                            // silence-gate: после 20с цифровой тишины DSP-state
                            // затух ниже слышимости (дольше любого хвоста реверба).
                            // In-place: тот же буфер подаётся на вход и выход — нативный движок
                            // видит один и тот же массив и обрабатывает без промежуточной копии
                            engine.processFloat(floatBuffer, floatBuffer)
                            tracer.onProcessed()
                            if (queueControl.shouldDrop()) {
                                tracer.onDropped(samples / 2)
                            } else {
                                queueControl.shape(track, floatBuffer, samples)
                                val written = writeFloatOutput(
                                    track,
                                    outputFormat.encoding,
                                    floatBuffer,
                                    samples,
                                    shortOutBuffer,
                                    packedOutputBuffer,
                                )
                                queueControl.onWritten(written)
                                tracer.onWritten(track, floatBuffer, written)
                                if (voiceIsolationBuffer.onBlock(track, engine.isVoiceIsolationActive(), engine.voiceIsolationHopMs(), allowResize = !loopbackCapture))
                                    Timber.d("${engine.voiceIsolationStats()} buffer=${voiceIsolationBuffer.status}")
                            }
                        }
                    }
                }
                tracer.logLoopStop()
            } catch (e: IOException) {
                Timber.w(e)
                // ignore
            } catch (e: Exception) {
                if (captureGeneration.get() != runGeneration || isServiceDisposing) {
                    // Ожидаемая остановка: ресурсы снимал stopRecording() (BUG-02).
                    // Не считаем ошибкой — иначе каждый restart убивал бы сервис.
                    Timber.d("Capture thread interrupted during planned shutdown: ${e.message}")
                } else {
                    Timber.e("Exception in recorderThread raised")
                    Timber.e(e)
                    stopSelf()
                }
            } finally {
                // Clean up recorder and track — только ресурсы этого поколения (BUG-02)
                if(!loopbackCapture && recorder?.state != AudioRecord.STATE_UNINITIALIZED) {
                    runCatching { recorder?.stop() }
                }
                if(track.state != AudioTrack.STATE_UNINITIALIZED) {
                    runCatching { track.stop() }
                }

                runCatching { recorder?.release() }
                runCatching { track.release() }
                if (activeAudioRecord === recorder) activeAudioRecord = null
                if (activeAudioTrack === track) activeAudioTrack = null
                ownLoopbackClient?.stop()
            }
        }
        synchronized(captureLock) {
            recorderThread = captureThread
            captureThread.start()
        }
    }

    // Terminate recording thread. Детерминированная остановка (BUG-02):
    // сначала снимаем блокировки ввода-вывода (recorder/track/PCM source),
    // затем дожидаемся завершения потока. Возвращает false, если поток не
    // завершился за timeout — вызывающий код обязан НЕ сбрасывать флаги и
    // НЕ запускать новый поток, пока старый жив.
    fun stopRecording(): Boolean {
        val thread: Thread
        synchronized(captureLock) {
            thread = recorderThread ?: return true
            recorderThread = null
        }
        isProcessorDisposing = true
        idleGate.poke()
        captureGeneration.incrementAndGet()

        // read()/write()/Future.get() непрерываемы: interrupt() из них не выводит.
        // Остановка источников разблокирует поток, и он увидит смену generation.
        runCatching { activeAudioRecord?.stop() }
        activeAudioTrack?.let {
            runCatching { if (it.state != AudioTrack.STATE_UNINITIALIZED) it.stop() }
        }
        loopbackClient?.pcmSource?.close()

        thread.interrupt()
        thread.join(500)
        if (thread.isAlive) {
            Timber.e("stopRecording: capture thread did not terminate within 500 ms")
            // Возвращаем ссылку: повторный stopRecording сможет дождаться потока,
            // а isRunning/startRecording будут видеть живой поток и не запустят второй
            synchronized(captureLock) {
                if (recorderThread == null) recorderThread = thread
            }
            return false
        }
        return true
    }

    // Hard restart recording thread
    fun restartRecording() {
        if(isProcessorDisposing || isServiceDisposing) {
            Timber.e("restartRecording: service or processor already disposing")
            return
        }

        if (!stopRecording()) {
            // Старый поток жив: не сбрасываем флаги и не стартуем новый —
            // иначе два capture loop работают параллельно (BUG-02)
            Timber.e("restartRecording: previous capture thread did not stop; aborting restart")
            return
        }
        isProcessorDisposing = false
        recreateRecorderRequested = false

        // Сессии НЕ очищаем: mute-эффекты живут в сессиях плееров и не зависят
        // от нашего recorder. Очистка снимала mute с играющих приложений на всё
        // время рестарта (~0.5-0.8с) — при агрессивном автопреампе это SPL-удар

        startRecording()
    }

    private fun applySmoothVolume() {
        // Loudness correction follows the heard level, not the held index
        // (port 659c5293): the index stays put while smooth volume holds, so
        // the engine adds the held level to it.
        if (::engine.isInitialized)
            engine.setSmoothVolumeHoldDb(smoothVolumeDb)
        // Direct Mode: no AudioTrack, apply via DynamicsProcessing input gain
        if (processingMode == ProcessingMode.DIRECT) {
            AndroidEq.setSmoothVolumeDb(smoothVolumeDb)
            return
        }
        val track = activeAudioTrack ?: return
        // Convert dB to linear gain: gain = 10^(dB/20)
        // 0 dB = 1.0 (full volume), -60 dB ≈ 0.001 (near silence)
        val linearGain = Math.pow(10.0, smoothVolumeDb / 20.0).toFloat()
        try {
            track.setVolume(linearGain)
        } catch (e: Exception) {
            Timber.w(e, "Failed to set track volume for smooth volume")
        }
    }

    private fun restartForSampleRateChange(sampleRate: Int) {
        if (!isRunning || engine.sampleRate.toInt() == sampleRate) return

        Timber.i(
            "Output sample rate changed from ${engine.sampleRate.toInt()}Hz to ${sampleRate}Hz"
        )
        restartRecording()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerPreferredMixerAttributesListener() {
        preferredMixerAttributesListener =
            AudioManager.OnPreferredMixerAttributesChangedListener {
                    _: AudioAttributes,
                    _: AudioDeviceInfo,
                    _: AudioMixerAttributes? ->
                restartForSampleRateChange(determineSamplingRate())
            }
        audioManager.addOnPreferredMixerAttributesChangedListener(
            mainExecutor,
            preferredMixerAttributesListener!!,
        )
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterPreferredMixerAttributesListener() {
        preferredMixerAttributesListener?.let {
            audioManager.removeOnPreferredMixerAttributesChangedListener(it)
        }
        preferredMixerAttributesListener = null
    }

    private fun buildMediaAudioAttributes(): AudioAttributes {
        return AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            // Наш выходной трек неперехвачаем: в loopback-режиме иначе он
            // попадает в собственный capture (петля → тишина на устройстве)
            .setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_NONE)
            .build()
    }

    private fun isUsbAudioDevice(device: AudioDeviceInfo): Boolean {
        return device.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
            device.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
            device.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
    }

    private fun isUsbOutputConnected(): Boolean {
        return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any(::isUsbAudioDevice)
    }

    private fun followUsbHardwareRate(): Boolean {
        return preferences.get<String>(R.string.key_audioformat_rootless_usb_rate_mode) != "0"
    }

    private fun scheduleUsbHardwareRateReconfiguration() {
        if (usbHardwareRateReconfigurationPending || !isRunning || !isUsbOutputConnected()) return
        usbHardwareRateReconfigurationPending = true

        // Release our own USB stream so AudioFlinger exposes the rate selected by the
        // captured source application's remaining (silenced) hardware stream.
        val captureStopped = stopRecording()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            clearPreferredUsbMixer()
        }

        mainHandler.postDelayed({
            applicationScope.launch(Dispatchers.IO) {
                val hardwareRate = UsbHardwareSampleRateDetector.detect(
                    this@RootlessAudioProcessorService
                )
                mainHandler.post {
                    usbHardwareRateReconfigurationPending = false
                    if (isServiceDisposing) return@post
                    // Флаг сбрасываем только если поток реально завершился (BUG-02)
                    if (captureStopped) isProcessorDisposing = false
                    activeUsbHardwareSampleRate = hardwareRate
                    startRecording()
                }
            }
        }, USB_HARDWARE_RATE_SETTLE_DELAY_MS)
    }

    private fun buildOutputAudioFormat(encoding: Int, sampleRate: Int): AudioFormat {
        return AudioFormat.Builder()
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .build()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun configurePreferredUsbMixer(
        sampleRate: Int,
        requestedEncoding: Int,
    ): AudioFormat? {
        clearPreferredUsbMixer()

        val attributes = buildMediaAudioAttributes()
        return try {
            audioManager.getAudioDevicesForAttributes(attributes)
                .filter(::isUsbAudioDevice)
                .firstNotNullOfOrNull { device ->
                    val mixer = audioManager.getSupportedMixerAttributes(device)
                        .asSequence()
                        .filter {
                            it.format.sampleRate == sampleRate &&
                                it.format.channelCount == 2 &&
                                it.format.encoding in SUPPORTED_USB_OUTPUT_ENCODINGS
                        }
                        .sortedWith(
                            compareByDescending<AudioMixerAttributes> {
                                it.mixerBehavior ==
                                    AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                            }.thenByDescending {
                                it.format.encoding == requestedEncoding
                            }.thenBy {
                                usbEncodingPreference(it.format.encoding)
                            }
                        )
                        .firstOrNull()
                        ?: return@firstNotNullOfOrNull null

                    if (!audioManager.setPreferredMixerAttributes(attributes, device, mixer)) {
                        Timber.w("USB mixer rejected ${sampleRate}Hz")
                        return@firstNotNullOfOrNull null
                    }

                    preferredUsbMixerDevice = device
                    preferredUsbMixerAudioAttributes = attributes
                    Timber.i(
                        "Configured USB mixer at ${mixer.format.sampleRate}Hz, " +
                            "encoding=${mixer.format.encoding}, " +
                            "behavior=${mixer.mixerBehavior}"
                    )
                    mixer.format
                }
        } catch (exception: RuntimeException) {
            Timber.w(exception, "Failed to configure preferred USB mixer")
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun clearPreferredUsbMixer() {
        val device = preferredUsbMixerDevice
        val attributes = preferredUsbMixerAudioAttributes
        preferredUsbMixerDevice = null
        preferredUsbMixerAudioAttributes = null
        if (device == null || attributes == null) return

        try {
            audioManager.clearPreferredMixerAttributes(attributes, device)
        } catch (exception: RuntimeException) {
            Timber.w(exception, "Failed to clear preferred USB mixer")
        }
    }

    private fun writeFloatOutput(
        track: AudioTrack,
        outputEncoding: Int,
        samples: FloatArray,
        sampleCount: Int,
        shortBuffer: ShortArray,
        packedBuffer: ByteBuffer,
    ): Int {
        // What the recording gets is exactly what goes to the track.
        // (Port 890a0469.)
        recording.tap(samples, 0, sampleCount)
        return when (outputEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT ->
                track.write(samples, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            AudioFormat.ENCODING_PCM_16BIT -> {
                for (index in 0 until sampleCount) {
                    shortBuffer[index] = floatToPcm16(samples[index])
                }
                track.write(shortBuffer, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT -> {
                packedBuffer.clear()
                for (index in 0 until sampleCount) {
                    putPcmSample(packedBuffer, outputEncoding, samples[index])
                }
                packedBuffer.flip()
                writePackedAndCountSamples(track, packedBuffer, outputEncoding)
            }
            else -> error("Unsupported USB output encoding $outputEncoding")
        }
    }

    private fun writeShortOutput(
        track: AudioTrack,
        outputEncoding: Int,
        samples: ShortArray,
        sampleCount: Int,
        floatBuffer: FloatArray,
        packedBuffer: ByteBuffer,
    ): Int {
        // What the recording gets is exactly what goes to the track, handed
        // over after the smooth-volume shaping. (Port 890a0469.)
        recording.tap(samples, 0, sampleCount)
        return when (outputEncoding) {
            AudioFormat.ENCODING_PCM_16BIT ->
                track.write(samples, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            AudioFormat.ENCODING_PCM_FLOAT -> {
                for (index in 0 until sampleCount) {
                    floatBuffer[index] = samples[index] / 32768f
                }
                track.write(floatBuffer, 0, sampleCount, AudioTrack.WRITE_BLOCKING)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_32BIT -> {
                packedBuffer.clear()
                for (index in 0 until sampleCount) {
                    putPcmSample(packedBuffer, outputEncoding, samples[index] / 32768f)
                }
                packedBuffer.flip()
                writePackedAndCountSamples(track, packedBuffer, outputEncoding)
            }
            else -> error("Unsupported USB output encoding $outputEncoding")
        }
    }

    /**
     * Writes a packed [ByteBuffer] and converts the byte count returned by
     * `AudioTrack.write(ByteBuffer, …)` into interleaved samples so all
     * output paths share one unit system (see [PcmWriteUnits]).
     */
    private fun writePackedAndCountSamples(track: AudioTrack, buffer: ByteBuffer, encoding: Int): Int {
        val bytesWritten = track.write(buffer, buffer.remaining(), AudioTrack.WRITE_BLOCKING)
        return PcmWriteUnits.bytesToSamples(bytesWritten, bytesPerSample(encoding))
    }

    private fun putPcmSample(buffer: ByteBuffer, encoding: Int, value: Float) {
        val normalized = value.coerceIn(-1f, 1f)
        when (encoding) {
            AudioFormat.ENCODING_PCM_32BIT -> {
                val pcm = if (normalized <= -1f) Int.MIN_VALUE
                else (normalized * Int.MAX_VALUE).toInt()
                buffer.putInt(pcm)
            }
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val pcm = if (normalized <= -1f) -0x800000
                else (normalized * 0x7fffff).toInt()
                if (buffer.order() == ByteOrder.LITTLE_ENDIAN) {
                    buffer.put(pcm.toByte())
                    buffer.put((pcm shr 8).toByte())
                    buffer.put((pcm shr 16).toByte())
                } else {
                    buffer.put((pcm shr 16).toByte())
                    buffer.put((pcm shr 8).toByte())
                    buffer.put(pcm.toByte())
                }
            }
        }
    }

    private fun floatToPcm16(value: Float): Short {
        val normalized = value.coerceIn(-1f, 1f)
        return if (normalized <= -1f) Short.MIN_VALUE
        else (normalized * Short.MAX_VALUE).toInt().toShort()
    }

    private fun bytesPerSample(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> Short.SIZE_BYTES
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
        AudioFormat.ENCODING_PCM_FLOAT,
        AudioFormat.ENCODING_PCM_32BIT -> Int.SIZE_BYTES
        else -> error("Unsupported USB output encoding $encoding")
    }

    private fun usbEncodingPreference(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT -> 0
        AudioFormat.ENCODING_PCM_32BIT -> 1
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 2
        AudioFormat.ENCODING_PCM_16BIT -> 3
        else -> Int.MAX_VALUE
    }

    private fun buildAudioTrack(
        format: AudioFormat,
        bufferSizeBytes: Int,
        tuning: LatencyTuning = LatencyTuning(),
        privilegedCapture: Boolean = false,
    ): AudioTrack {
        val encoding = format.encoding
        val frameSizeInBytes = format.channelCount * bytesPerSample(encoding)

        val requestedBufferSize = if (((bufferSizeBytes % frameSizeInBytes) != 0 || bufferSizeBytes < 1)) {
            Timber.e("Invalid audio buffer size $bufferSizeBytes")
            128 * (bufferSizeBytes / 128)
        }
        else bufferSizeBytes
        val minimumBufferSize = AudioTrack.getMinBufferSize(
            format.sampleRate,
            format.channelMask,
            encoding,
        ).coerceAtLeast(0)
        // Privileged capture crosses a Binder boundary and needs headroom for its
        // occasional scheduling stalls. Keep playback at the device minimum, but
        // allocate 2x so the adaptive controller can absorb a stall without latency
        // accumulating in the input PCM queue.
        val capacityBufferSize = if (privilegedCapture)
            maxOf(requestedBufferSize, minimumBufferSize * 2)
        else maxOf(requestedBufferSize, minimumBufferSize)
        val bufferSize = capacityBufferSize.let { size ->
            val remainder = size % frameSizeInBytes
            if (remainder == 0) size else size + frameSizeInBytes - remainder
        }
        val targetBufferFrames = when {
            tuning.trackBufferFrames > 0 -> tuning.trackBufferFrames
            privilegedCapture -> minimumBufferSize / frameSizeInBytes
            else -> 0
        }

        Timber.d("Using buffer size $bufferSize; target frames: $targetBufferFrames")

        val trackBuilder = AudioTrack.Builder()
            .setAudioFormat(format)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setAudioAttributes(buildMediaAudioAttributes())
            .setBufferSizeInBytes(bufferSize)
            .setSessionId(allocateOutputSessionId())

        // Low-latency: PERFORMANCE_MODE_LOW_LATENCY запрашивает fast audio path
        if (tuning.lowLatencyTrack) {
            sdkAbove(Build.VERSION_CODES.M) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
        }

        val track = trackBuilder.build()

        if (targetBufferFrames > 0) {
            try {
                sdkAbove(Build.VERSION_CODES.M) {
                    track.setBufferSizeInFrames(targetBufferFrames)
                }
            } catch (ex: Exception) {
                Timber.w("Failed to set track buffer size: ${ex.message}")
            }
        }

        return track
    }

    /**
     * Счётчик sid глобальный: выданный «как обычно» id может попасть в окно
     * пула упреждающих mute (RootlessSessionDatabase) — тогдаmute пула, уже
     * висящий на этой сессии, заглушает наш собственный выходной трек в момент
     * его пересоздания (рестарт на смене частоты и т.п.) до перезапуска DSP.
     * Пропускаем занятые прогнозом id — пул достроится выше счётчика.
     */
    private fun allocateOutputSessionId(): Int {
        val database = sessionManager?.sessionDatabase ?: return audioManager.generateAudioSessionId()
        var sid = audioManager.generateAudioSessionId()
        var attempts = 0
        while (sid != android.media.audiofx.AudioEffect.ERROR_BAD_VALUE &&
            database.isPoolSid(sid) && attempts < 8
        ) {
            attempts++
            Timber.i("Output session id $sid hits the mute pool window; skipping")
            sid = audioManager.generateAudioSessionId()
        }
        return sid
    }

    @SuppressLint("MissingPermission")
    private fun buildAudioRecord(encoding: Int, sampleRate: Int, bufferSizeBytes: Int): AudioRecord {
        if (!hasRecordPermission()) {
            Timber.e("buildAudioRecord: RECORD_AUDIO not granted")
            throw RuntimeException("RECORD_AUDIO not granted")
        }

        val format = AudioFormat.Builder()
            .setEncoding(encoding)
            .setSampleRate(sampleRate)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minimumBufferSize = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_STEREO,
            encoding,
        ).coerceAtLeast(0)
        val recordBufferSize = maxOf(bufferSizeBytes, minimumBufferSize)

        // Переход DIRECT → capture-режим без повторной авторизации: projection нет,
        // и тихий NPE здесь ронял сервис без объяснений. Останавливаемся штатно
        // и просим перезапуск с главного экрана (там повторно запрашивается permission)
        val projection = mediaProjection
        if (projection == null) {
            Timber.e("buildAudioRecord: no active MediaProjection. Restart the service from the main screen to re-request capture permission")
            sendLocalBroadcast(Intent(Constants.ACTION_DISCARD_AUTHORIZATION))
            toast(getString(R.string.capture_permission_revoked_toast))
            throw IllegalStateException("MediaProjection is not active")
        }

        val configBuilder = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)

        // Read the app list the other way round when asked to: capture only
        // the apps on it rather than everything except them. Android refuses
        // a configuration that both matches and excludes uids, so this is one
        // branch or the other, never a mix (port d69429b/8ff9e05, K12).
        //
        // An empty list in this mode is treated as "not configured yet"
        // rather than "capture nothing": someone who has just turned the
        // mode on and picked no apps would otherwise get silence everywhere
        // and reasonably conclude the app was broken.
        //
        // In this mode there is no exclusion list to put anything on, so
        // everything that has to be kept out is filtered out of the allowlist
        // itself: our own uid (capturing ourselves is a loop) and restricted
        // uids (capturing one does not fail, it returns silence, and because
        // this effect re-routes the audio the user hears nothing at all).
        val restricted = if (excludeRestrictedSessions)
            sessionManager?.sessionPolicyDatabase?.getRestrictedUids()!!.toSet()
        else emptySet()
        val requested = if (allowlistMode) blockedApps.value?.map { it.uid }.orEmpty() else emptyList()
        val allowed = requested.filter { it != Process.myUid() && !restricted.contains(it) }
        if (allowlistMode && requested.size != allowed.size)
            Timber.w("buildAudioRecord: ${requested.size - allowed.size} allowlisted app(s) " +
                    "cannot be captured and were skipped; processing them would silence them")

        if (allowed.isNotEmpty()) {
            allowed.forEach { configBuilder.addMatchingUid(it) }
            sessionManager?.sessionDatabase?.setAllowedUids(allowed.toTypedArray())
            sessionManager?.sessionDatabase?.setExcludedUids(arrayOf())
            sessionManager?.pollOnce(false)

            Timber.d("buildAudioRecord: Allowed UIDs only: ${allowed.joinToString("; ")}")
        }
        else {
            val excluded = (if(excludeRestrictedSessions)
                sessionManager?.sessionPolicyDatabase?.getRestrictedUids()!!.toList()
            else {
                sessionManager?.pollOnce(false)
                emptyList()
            }).toMutableList()

            if (!allowlistMode)
                blockedApps.value?.map { it.uid }?.let {
                    excluded += it
                }
            excluded += Process.myUid()

            excluded.forEach { configBuilder.excludeUid(it) }
            sessionManager?.sessionDatabase?.setAllowedUids(null)
            sessionManager?.sessionDatabase?.setExcludedUids(excluded.toTypedArray())
            sessionManager?.pollOnce(false)

            Timber.d("buildAudioRecord: Excluded UIDs: ${excluded.joinToString("; ")}")
        }

        return AudioRecord.Builder()
            .setAudioFormat(format)
            .setBufferSizeInBytes(recordBufferSize)
            .setAudioPlaybackCaptureConfig(configBuilder.build())
            .build()
    }

    // Determine HAL sampling rate
    private fun determineSamplingRate(): Int {
        if (isUsbOutputConnected() && followUsbHardwareRate()) {
            activeUsbHardwareSampleRate
                .takeIf(AudioSampleRateDetector::isSupportedProcessingRate)
                ?.let { hardwareRate ->
                    Timber.i("Using physical USB sampling rate $hardwareRate")
                    return hardwareRate
                }

            UsbHardwareSampleRateDetector.detect(this)
                .takeIf(AudioSampleRateDetector::isSupportedProcessingRate)
                ?.let { hardwareRate ->
                    activeUsbHardwareSampleRate = hardwareRate
                    Timber.i("Using detected physical USB sampling rate $hardwareRate")
                    return hardwareRate
                }
        }

        activeContentSampleRate
            .takeIf(AudioSampleRateDetector::isSupportedProcessingRate)
            ?.let { contentRate ->
                Timber.i("Using active content sampling rate $contentRate")
                return contentRate
            }

        val srate = AudioSampleRateDetector.getActiveOutputSampleRate(audioManager)
        Timber.i("Real HAL sampling rate is $srate")
        return srate
    }

    private fun detectActiveContentSampleRate(
        configs: Collection<AudioPlaybackConfiguration>?,
    ): Int {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return 0

        return configs.orEmpty().mapNotNull { config ->
            try {
                val hidden = Refine.unsafeCast<AudioPlaybackConfigurationHidden>(config)
                val usage = config.audioAttributes.usage
                val capturedUsage = usage == AudioAttributes.USAGE_MEDIA ||
                    usage == AudioAttributes.USAGE_GAME ||
                    usage == AudioAttributes.USAGE_UNKNOWN
                hidden.getSampleRate().takeIf { rate ->
                    hidden.isActive() &&
                        hidden.getClientUid() != Process.myUid() &&
                        capturedUsage &&
                        AudioSampleRateDetector.isSupportedProcessingRate(rate)
                }
            } catch (exception: Throwable) {
                Timber.w(exception, "Failed to read active playback sample rate")
                null
            }
        }.maxOrNull() ?: 0
    }

    private fun applyActiveContentSampleRate(detectedRate: Int) {
        // Пауза обнуляет «активный» контент: сброс в 0 перезапускал пайплайн на
        // HAL-ставку, а возврат play — обратно на ставку контента (окно ~0.7s
        // после нажатия) — слышимый провал звука после каждого resume. Ставка
        // контента не может измениться, пока ничего не играет: держим последнюю
        // известную до появления реально другого рейтинга
        if (detectedRate == 0) return

        if (activeContentSampleRate != detectedRate) {
            Timber.i(
                "Active content sample rate changed from " +
                    "${activeContentSampleRate}Hz to ${detectedRate}Hz"
            )
            activeContentSampleRate = detectedRate
        }
        restartForSampleRateChange(determineSamplingRate())
    }

    // Determine HAL buffer size
    private fun determineBufferSize(): Int {
        val framesPerBuffer: String? = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
        return framesPerBuffer?.let { str -> Integer.parseInt(str).takeUnless { it == 0 } } ?: 256
    }

    companion object {
        private val SUPPORTED_USB_OUTPUT_ENCODINGS = setOf(
            AudioFormat.ENCODING_PCM_FLOAT,
            AudioFormat.ENCODING_PCM_32BIT,
            AudioFormat.ENCODING_PCM_24BIT_PACKED,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        private const val USB_ROUTE_SETTLE_DELAY_MS = 750L
        private const val USB_HARDWARE_RATE_SETTLE_DELAY_MS = 500L
        private const val CONTENT_RATE_SETTLE_DELAY_MS = 700L

        const val SESSION_LOSS_MAX_RETRIES = 1

        const val ACTION_START = BuildConfig.APPLICATION_ID + ".rootless.service.START"
        const val ACTION_STOP = BuildConfig.APPLICATION_ID + ".rootless.service.STOP"
        const val EXTRA_MEDIA_PROJECTION_DATA = "mediaProjectionData"
        const val EXTRA_APP_UID = "uid"
        const val EXTRA_APP_COMPAT_INTERNAL_CALL = "appCompatInternalCall"

        fun start(context: Context, data: Intent?) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStartIntent(context, data))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }

        fun stop(context: Context) {
            try {
                context.startForegroundService(ServiceNotificationHelper.createStopIntent(context))
            }
            catch(ex: Exception) {
                CrashlyticsImpl.recordException(ex)
            }
        }
    }
}
