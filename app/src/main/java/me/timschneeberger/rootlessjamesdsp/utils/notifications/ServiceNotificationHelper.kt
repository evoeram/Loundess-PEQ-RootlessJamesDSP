package me.timschneeberger.rootlessjamesdsp.utils.notifications

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.DrawableRes
import androidx.annotation.RequiresApi
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.getSystemService
import androidx.core.graphics.drawable.IconCompat
import me.timschneeberger.rootlessjamesdsp.BuildConfig
import me.timschneeberger.rootlessjamesdsp.R
import me.timschneeberger.rootlessjamesdsp.activity.AppCompatibilityActivity
import me.timschneeberger.rootlessjamesdsp.activity.EngineLauncherActivity
import me.timschneeberger.rootlessjamesdsp.activity.MainActivity
import me.timschneeberger.rootlessjamesdsp.model.IEffectSession
import me.timschneeberger.rootlessjamesdsp.receiver.PowerStateReceiver
import me.timschneeberger.rootlessjamesdsp.recording.RecordingState
import me.timschneeberger.rootlessjamesdsp.service.RootlessAudioProcessorService
import me.timschneeberger.rootlessjamesdsp.utils.SdkCheck
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppName
import me.timschneeberger.rootlessjamesdsp.utils.extensions.ContextExtensions.getAppNameFromUid
import me.timschneeberger.rootlessjamesdsp.utils.isRootless
import me.timschneeberger.rootlessjamesdsp.utils.preferences.Preferences
import me.timschneeberger.rootlessjamesdsp.utils.sdkAbove
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject


object ServiceNotificationHelper: KoinComponent {
    private val preferences: Preferences.App by inject()

    fun pushPermissionPromptNotification(context: Context) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STARTUP)
            .setContentTitle(context.getString(R.string.notification_request_permission_title))
            .setContentText(context.getString(R.string.notification_request_permission))
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, EngineLauncherActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                                Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_STARTUP, it)
            }
    }

    fun pushServiceNotification(context: Context, sessions: Array<IEffectSession>) {
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, createServiceNotification(context, sessions))
    }

    /** Loopback-режим: список «активных приложений» неприменим — захват микса целиком. */
    fun pushLoopbackNotification(context: Context) {
        context.getSystemService<NotificationManager>()
            ?.notify(
                Notifications.ID_SERVICE_STATUS,
                createServiceNotification(
                    context,
                    context.getString(if (isRootless()) R.string.notification_processing_title else R.string.notification_processing_disabled_title),
                    context.getString(R.string.notification_loopback_active),
                ),
            )
    }

    fun pushServiceNotificationLegacy(context: Context) {
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, createServiceNotificationLegacy(context))
    }

    fun createServiceNotificationLegacy(context: Context): Notification {
        return createServiceNotification(
            context,
            context.getString(
                if(preferences.get<Boolean>(R.string.key_powered_on)) R.string.notification_processing_title
                else R.string.notification_processing_disabled_title
            ),
            context.getString(R.string.notification_processing_legacy)
        )
    }

    fun createServiceNotification(context: Context, sessions: Array<IEffectSession>): Notification {
        // Дедуп по имени: ленты Shorts/Reels на каждый свайп создают новый sid —
        // без дедупа одно приложение повторялось в «Active apps» на каждую сессию
        val apps = sessions.map {
            // Rootless uses UIDs primarily internally, while Root has a guaranteed package name
            if(isRootless()) {
                context.getAppNameFromUid(it.uid)
                    ?: it.packageName
            }
            else {
                context.getAppName(it.packageName)
                    ?: context.getAppNameFromUid(it.uid)
                    ?: it.packageName as CharSequence
            }
        }.distinct().joinToString(", ")

        // Rootless: if service active it is always processing audio
        val enabled = isRootless() || preferences.get<Boolean>(R.string.key_powered_on)

        return createServiceNotification(context,
            context.getString(
                if(enabled) R.string.notification_processing_title
                else R.string.notification_processing_disabled_title
            ), when {
                sessions.isNotEmpty() -> context.getString(R.string.notification_processing, apps)
                else -> context.getString(R.string.notification_idle)
            })
    }

    private fun createServiceNotification(
        context: Context,
        title: String,
        message: String
    ) = NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STATUS)
        .setShowWhen(false)
        .setOnlyAlertOnce(true)
        .setCategory(Notification.CATEGORY_SERVICE)
        .setContentTitle(title)
        .setContentText(message)
        .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
        // Android 14+ (API 34): DEFERRED делает FGS-уведомление менее навязчивым —
        // оно показывается в статусбаре, но не всплывает как alert,
        // позволяя alert-уведомлениям (session loss, app compat) всплывать поверх.
        .apply {
            sdkAbove(Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            }
        }
        .setContentIntent(
            PendingIntent.getActivity(
                context,
                0,
                Intent(context, MainActivity::class.java).apply {
                    addFlags(
                        Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK
                    )
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
        .setOngoing(true)
        .apply {
            // While a recording is running its stop button takes the place of
            // the usual stop-capture one: stopping capture is implied by
            // stopping the recording, and a second tap would lose the file.
            // (Port 890a0469.)
            if(isRootless() && RecordingState.isActive)
                addAction(NotificationCompat.Action(
                    0,
                    context.getString(R.string.action_stop_recording),
                    PendingIntent.getService(
                        context,
                        0,
                        Intent(context, RootlessAudioProcessorService::class.java).apply {
                            action = RecordingState.ACTION_NOTIFICATION_STOP
                        },
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                    )
                ))
            if(isRootless())
                addAction(createStopAction(context))
            else
                addAction(createRootPowerAction(context))
        }
        .build()

    fun pushDisabledNotification(context: Context) {
        context.getSystemService<NotificationManager>()
            ?.notify(Notifications.ID_SERVICE_STATUS, createDisabledNotification(context))
    }

    // Постоянное «выключенное» уведомление: висит всегда (по запросу пользователя),
    // дублирует включение DSP из приложения через EngineLauncherActivity
    private fun createDisabledNotification(context: Context) =
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_STATUS)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .setContentTitle(context.getString(R.string.notification_processing_disabled_title))
            .setContentText(context.getString(R.string.notification_disabled_hint))
            .setSmallIcon(R.drawable.ic_tune_vertical_variant_24dp)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(
                            Intent.FLAG_ACTIVITY_CLEAR_TASK
                                    or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                    or Intent.FLAG_ACTIVITY_NEW_TASK
                        )
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setOngoing(true)
            .addAction(
                NotificationCompat.Action(
                    IconCompat.createWithResource(context, R.drawable.ic_baseline_play_arrow_24dp),
                    context.getString(R.string.action_start),
                    createStartPendingIntent(context)
                )
            )
            .build()

    private fun isDirectMode() =
        preferences.get<String>(R.string.key_processing_mode).toIntOrNull() == 2

    // Кнопка Start повторяет запуск из MainActivity: в Direct mode сервис стартует
    // напрямую без consent-запроса, в capture mode нужен запрос разрешения.
    // Прозрачный лончер ставим в задачу приложения (только NEW_TASK): после consent
    // возвращается MainActivity. MULTIPLE_TASK создавал отдельную задачу — после
    // её закрытия система возвращалась на рабочий стол, приложение «сворачивалось»
    private fun createStartPendingIntent(context: Context): PendingIntent {
        if (isDirectMode()) {
            return PendingIntent.getForegroundService(
                context,
                0,
                Intent(context, RootlessAudioProcessorService::class.java).apply {
                    action = RootlessAudioProcessorService.ACTION_START
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }
        return PendingIntent.getActivity(
            context,
            0,
            Intent(context, EngineLauncherActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    // Root: сервис живёт постоянно, тумблер питания шлётся через PowerStateReceiver;
    // сервис сам переиздаёт уведомление по key_powered_on
    private fun createRootPowerAction(context: Context): NotificationCompat.Action {
        val isOn = preferences.get<Boolean>(R.string.key_powered_on)
        val intent = Intent(context, PowerStateReceiver::class.java).apply {
            putExtra(PowerStateReceiver.EXTRA_ENABLED, !isOn)
        }
        return NotificationCompat.Action(
            IconCompat.createWithResource(
                context,
                if (isOn) R.drawable.ic_close_24dp else R.drawable.ic_baseline_play_arrow_24dp
            ),
            context.getString(if (isOn) R.string.action_stop else R.string.action_start),
            PendingIntent.getBroadcast(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    fun pushSessionLossNotification(context: Context, mediaProjectionStartIntent: Intent?) =
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_SESSION_LOSS)
            .setContentTitle(context.getString(R.string.session_control_loss_notification_title))
            .setContentText(context.getString(R.string.session_control_loss_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createRetryAction(context, mediaProjectionStartIntent))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    Intent(context, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                                or Intent.FLAG_ACTIVITY_CLEAR_TOP
                                or Intent.FLAG_ACTIVITY_NEW_TASK)
                    },
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_SESSION_LOSS, it)
            }

    @RequiresApi(Build.VERSION_CODES.Q)
    fun pushAppIssueNotification(context: Context, projectionIntent: Intent?, appUid: Int) {
        NotificationCompat.Builder(context, Notifications.CHANNEL_SERVICE_APP_COMPAT)
            .setContentTitle(context.getString(R.string.session_app_compat_notification_title))
            .setContentText(context.getString(R.string.session_app_compat_notification))
            .setSmallIcon(R.drawable.ic_baseline_warning_24dp)
            .addAction(createAppTroubleshootAction(context, projectionIntent, appUid))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    context,
                    0,
                    createAppTroubleshootIntent(context, projectionIntent, appUid, false),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .build()
            .let {
                context.getSystemService<NotificationManager>()
                    ?.notify(Notifications.ID_SERVICE_APPCOMPAT, it)
            }
    }

    private fun createAction(
        context: Context,
        @StringRes textRes: Int,
        @DrawableRes iconRes: Int,
        intent: Intent
    ): NotificationCompat.Action {
        return NotificationCompat.Action(
            IconCompat.createWithResource(context, iconRes),
            context.getString(textRes),
            // UPDATE_CURRENT, а не ONE_SHOT: уведомление переиздаётся при сменах сессий,
            // одноразовый PendingIntent давал «холостые» нажатия stop-кнопки
            PendingIntent.getService(
                context,
                0,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        )
    }

    private fun createStopAction(context: Context) =
        createAction(
            context,
            R.string.action_stop,
            R.drawable.ic_close_24dp,
            if (SdkCheck.isQ && isRootless()) {
                with(Intent(context, RootlessAudioProcessorService::class.java)) {
                    action = RootlessAudioProcessorService.ACTION_STOP
                    this
                }
            }
            else throw IllegalStateException()
        )

    private fun createRetryAction(context: Context, mediaProjectionStartIntent: Intent?) =
        mediaProjectionStartIntent?.let {
            createAction(
                context,
                R.string.action_retry,
                R.drawable.ic_baseline_refresh_24dp,
                it
            )
        }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun createAppTroubleshootAction(context: Context, projectionIntent: Intent?, uid: Int) =
        projectionIntent?.let {
            createAction(
                context,
                R.string.action_fix,
                R.drawable.ic_twotone_chevron_right_24dp,
                createAppTroubleshootIntent(context, it, uid, directLaunch = false)
            )
        }


    @RequiresApi(Build.VERSION_CODES.Q)
    fun createAppTroubleshootIntent(
        ctx: Context,
        mediaProjectionData: Intent?,
        appUid: Int,
        directLaunch: Boolean
    ): Intent {
        return Intent(ctx, AppCompatibilityActivity::class.java).apply {
            action = RootlessAudioProcessorService.ACTION_START
            putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_UID, appUid)
            putExtra(RootlessAudioProcessorService.EXTRA_APP_COMPAT_INTERNAL_CALL, directLaunch)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK
                    or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }


    fun createStopIntent(ctx: Context) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_STOP
                this
            }
        }
        else throw IllegalStateException()

    fun createStartIntent(ctx: Context, mediaProjectionData: Intent? = null) =
        if (SdkCheck.isQ && isRootless()) {
            with(Intent(ctx, RootlessAudioProcessorService::class.java)) {
                action = RootlessAudioProcessorService.ACTION_START
                putExtra(RootlessAudioProcessorService.EXTRA_MEDIA_PROJECTION_DATA, mediaProjectionData)
                this
            }
        }
        else throw IllegalStateException()
}