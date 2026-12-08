package com.example.audio

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.media.AudioManager
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.KeyEvent
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.example.MainActivity
import com.example.R
import com.example.data.local.prefs.UserPreferencesRepository
import com.example.domain.model.AppLanguage
import com.example.domain.model.PrayerName
import com.example.notifications.NoorAlarmReceiver
import com.example.notifications.NoorNotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

object AdhanVolumeStopPolicy {
    const val STARTUP_IGNORE_WINDOW_MS = 350L

    fun shouldStopOnVolumeChange(
        playbackStartedAtElapsedMs: Long,
        nowElapsedMs: Long,
        previousVolume: Int,
        newVolume: Int
    ): Boolean {
        if (playbackStartedAtElapsedMs <= 0L) return false
        if (nowElapsedMs - playbackStartedAtElapsedMs < STARTUP_IGNORE_WINDOW_MS) return false
        return previousVolume < 0 || newVolume < 0 || previousVolume != newVolume
    }

    fun shouldStopOnVolumeButton(
        playbackStartedAtElapsedMs: Long,
        nowElapsedMs: Long,
        suppressSelfUntilElapsedMs: Long = 0L
    ): Boolean {
        if (playbackStartedAtElapsedMs <= 0L) return false
        if (nowElapsedMs - playbackStartedAtElapsedMs < STARTUP_IGNORE_WINDOW_MS) return false
        if (nowElapsedMs < suppressSelfUntilElapsedMs) return false
        return true
    }
}

private data class VolumeStreamSnapshot(
    val alarm: Int,
    val music: Int,
    val ring: Int,
    val notification: Int,
    val ringerMode: Int
)

/**
 * Foreground Media Playback Service for reliable prayer-time Adhan playback
 * even when the app is closed, the phone screen is off/locked, or Do Not Disturb is active.
 * Holds a timed PARTIAL_WAKE_LOCK across preference load and MediaPlayer playback,
 * routes audio on AudioAttributes.USAGE_ALARM (DND bypass), guarantees offline fallback,
 * exposes a 1-tap Stop action, and intercepts hardware Volume keys across all lock states.
 */
class AdhanPlaybackService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var adhanPlayer: AdhanAudioPlayer
    private var wakeLock: PowerManager.WakeLock? = null
    private var activePlayJob: Job? = null
    private var safetyStopJob: Job? = null
    private var volumeWatcherJob: Job? = null
    private var mediaSession: MediaSession? = null
    private var volumeReceiver: BroadcastReceiver? = null
    private var volumeSettingsObserver: ContentObserver? = null
    @Volatile
    private var baselineVolumes: VolumeStreamSnapshot? = null
    @Volatile
    private var playbackStartedAtElapsedMs: Long = 0L

    override fun onCreate() {
        super.onCreate()
        activeServiceInstance = this
        adhanPlayer = AdhanAudioPlayer(applicationContext)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun acquirePlaybackWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK,
                    "NOOR:AdhanPlaybackWakeLock"
                ).apply { setReferenceCounted(false) }
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(MAX_WAKE_LOCK_MS)
            }
        } catch (_: Exception) {
        }
    }

    private fun releasePlaybackWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun captureVolumeSnapshot(): VolumeStreamSnapshot? {
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return runCatching {
            VolumeStreamSnapshot(
                alarm = am.getStreamVolume(AudioManager.STREAM_ALARM),
                music = am.getStreamVolume(AudioManager.STREAM_MUSIC),
                ring = am.getStreamVolume(AudioManager.STREAM_RING),
                notification = am.getStreamVolume(AudioManager.STREAM_NOTIFICATION),
                ringerMode = am.ringerMode
            )
        }.getOrNull()
    }

    internal fun refreshVolumeSnapshot() {
        baselineVolumes = captureVolumeSnapshot()
    }

    private fun hasVolumeSnapshotChanged(): Boolean {
        val base = baselineVolumes ?: return false
        val current = captureVolumeSnapshot() ?: return false
        return current != base
    }

    private fun isDeviceLockedOrScreenOff(): Boolean {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val screenOff = pm?.isInteractive == false
        val locked = km?.isKeyguardLocked == true
        return screenOff || locked
    }

    private fun armVolumeButtonStopControls() {
        if (playbackStartedAtElapsedMs <= 0L) {
            playbackStartedAtElapsedMs = SystemClock.elapsedRealtime()
        }
        _isAdhanPlaying.value = true
        refreshVolumeSnapshot()

        if (volumeReceiver == null) {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(ctx: Context?, intent: Intent?) {
                    if (intent?.action != ACTION_VOLUME_CHANGED) return
                    val now = SystemClock.elapsedRealtime()
                    if (now < suppressSelfVolumeUntilElapsedMs) {
                        refreshVolumeSnapshot()
                        return
                    }
                    if (AdhanVolumeStopPolicy.shouldStopOnVolumeButton(
                            playbackStartedAtElapsedMs = playbackStartedAtElapsedMs,
                            nowElapsedMs = now,
                            suppressSelfUntilElapsedMs = suppressSelfVolumeUntilElapsedMs
                        )
                    ) {
                        finishAndStop()
                    }
                }
            }
            val registered = runCatching {
                ContextCompat.registerReceiver(
                    this,
                    receiver,
                    IntentFilter(ACTION_VOLUME_CHANGED),
                    ContextCompat.RECEIVER_EXPORTED
                )
            }.isSuccess
            if (registered) {
                volumeReceiver = receiver
            }
        }

        if (volumeSettingsObserver == null) {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    if (!_isAdhanPlaying.value) return
                    val now = SystemClock.elapsedRealtime()
                    if (now < suppressSelfVolumeUntilElapsedMs) {
                        refreshVolumeSnapshot()
                        return
                    }
                    if (!AdhanVolumeStopPolicy.shouldStopOnVolumeButton(
                            playbackStartedAtElapsedMs = playbackStartedAtElapsedMs,
                            nowElapsedMs = now,
                            suppressSelfUntilElapsedMs = suppressSelfVolumeUntilElapsedMs
                        )
                    ) {
                        refreshVolumeSnapshot()
                        return
                    }
                    val uriKey = uri?.toString()?.lowercase().orEmpty()
                    val isVolumeUri = uriKey.contains("volume") || uriKey.contains("mode_ringer")
                    if (isVolumeUri || hasVolumeSnapshotChanged()) {
                        finishAndStop()
                    }
                }
            }
            val registeredObserver = runCatching {
                contentResolver.registerContentObserver(
                    Settings.System.CONTENT_URI,
                    true,
                    observer
                )
            }.isSuccess
            if (registeredObserver) {
                volumeSettingsObserver = observer
            }
        }

        if (volumeWatcherJob?.isActive != true) {
            volumeWatcherJob = scope.launch {
                while (isActive && _isAdhanPlaying.value) {
                    delay(VOLUME_POLL_INTERVAL_MS)
                    val now = SystemClock.elapsedRealtime()
                    if (now < suppressSelfVolumeUntilElapsedMs ||
                        now - playbackStartedAtElapsedMs < AdhanVolumeStopPolicy.STARTUP_IGNORE_WINDOW_MS
                    ) {
                        refreshVolumeSnapshot()
                    } else if (hasVolumeSnapshotChanged()) {
                        finishAndStop()
                        break
                    }
                }
            }
        }

        if (mediaSession == null) {
            runCatching {
                val session = MediaSession(this, "NOORAdhanVolumeStopSession").apply {
                    @Suppress("DEPRECATION")
                    setFlags(
                        MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                            MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                    )
                    setCallback(object : MediaSession.Callback() {
                        override fun onStop() {
                            finishAndStop()
                        }

                        override fun onPause() {
                            finishAndStop()
                        }

                        override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                            val event = IntentCompat.getParcelableExtra(
                                mediaButtonIntent,
                                Intent.EXTRA_KEY_EVENT,
                                KeyEvent::class.java
                            )
                            val code = event?.keyCode
                            val isStopKey = code == KeyEvent.KEYCODE_VOLUME_UP ||
                                code == KeyEvent.KEYCODE_VOLUME_DOWN ||
                                code == KeyEvent.KEYCODE_VOLUME_MUTE ||
                                code == KeyEvent.KEYCODE_HEADSETHOOK ||
                                code == KeyEvent.KEYCODE_MEDIA_STOP ||
                                code == KeyEvent.KEYCODE_MEDIA_PAUSE ||
                                code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                            if (isStopKey && _isAdhanPlaying.value) {
                                Handler(Looper.getMainLooper()).post { finishAndStop() }
                                return true
                            }
                            return super.onMediaButtonEvent(mediaButtonIntent)
                        }
                    })
                    setPlaybackToRemote(
                        object : VolumeProvider(VOLUME_CONTROL_RELATIVE, 100, 50) {
                            override fun onAdjustVolume(direction: Int) {
                                if (direction != 0 && _isAdhanPlaying.value) {
                                    Handler(Looper.getMainLooper()).post { finishAndStop() }
                                }
                            }
                        }
                    )
                    setPlaybackState(
                        PlaybackState.Builder()
                            .setState(PlaybackState.STATE_PLAYING, 0L, 1f)
                            .setActions(
                                PlaybackState.ACTION_STOP or
                                    PlaybackState.ACTION_PAUSE or
                                    PlaybackState.ACTION_PLAY_PAUSE or
                                    PlaybackState.ACTION_PLAY
                            )
                            .build()
                    )
                    isActive = true
                }
                mediaSession = session
            }
        }
    }

    private fun disarmVolumeButtonStopControls() {
        _isAdhanPlaying.value = false
        playbackStartedAtElapsedMs = 0L
        baselineVolumes = null
        volumeWatcherJob?.cancel()
        volumeWatcherJob = null
        volumeReceiver?.let { receiver ->
            runCatching { unregisterReceiver(receiver) }
            volumeReceiver = null
        }
        volumeSettingsObserver?.let { observer ->
            runCatching { contentResolver.unregisterContentObserver(observer) }
            volumeSettingsObserver = null
        }
        mediaSession?.let { session ->
            runCatching {
                session.setPlaybackState(
                    PlaybackState.Builder()
                        .setState(PlaybackState.STATE_STOPPED, 0L, 0f)
                        .build()
                )
                session.isActive = false
                session.release()
            }
            mediaSession = null
        }
    }

    private fun armSafetyAutoStop() {
        safetyStopJob?.cancel()
        safetyStopJob = scope.launch {
            delay(MAX_PLAYBACK_SAFETY_MS)
            finishAndStop()
        }
    }

    private fun finishAndStop() {
        servicePlayGeneration.incrementAndGet()
        activePlayJob?.cancel()
        activePlayJob = null
        safetyStopJob?.cancel()
        safetyStopJob = null
        disarmVolumeButtonStopControls()
        adhanPlayer.stop()
        runCatching {
            (applicationContext as? com.example.NoorApplication)?.adhanAudioPlayer?.stop()
        }
        releasePlaybackWakeLock()
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(NOTIFICATION_ID)
        }
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { stopSelf() }
    }

    private fun promoteToForegroundSafely(notification: Notification): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_ADHAN -> {
                finishAndStop()
                return START_NOT_STICKY
            }
            ACTION_PLAY_ADHAN -> {
                val playGen = servicePlayGeneration.incrementAndGet()
                activePlayJob?.cancel()
                acquirePlaybackWakeLock()
                _isAdhanPlaying.value = true
                val prayerKey = intent.getStringExtra(EXTRA_PRAYER_KEY) ?: PrayerName.FAJR.name
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "حان وقت الأذان · Adhan"
                val body = intent.getStringExtra(EXTRA_BODY) ?: ""
                val isTestAlarm = intent.getBooleanExtra(EXTRA_IS_TEST_ALARM, false)
                val intentVoiceId = intent.getStringExtra(EXTRA_VOICE_ID).orEmpty()
                val intentLocalPath = intent.getStringExtra(EXTRA_CUSTOM_LOCAL_PATH).orEmpty()

                ensureChannel()
                val notification = buildNotification(title, body, attachFullScreenIntent = true)
                val inForeground = promoteToForegroundSafely(notification)
                armVolumeButtonStopControls()
                if (!inForeground) {
                    // If an OEM ROM rejected startForeground(), still post a loud alarm banner while playing directly
                    NoorNotificationHelper.showNotification(
                        context = applicationContext,
                        notificationId = NOTIFICATION_ID,
                        channelId = NoorNotificationHelper.CHANNEL_PRAYER,
                        title = title,
                        body = body,
                        silentBecauseAdhanPlays = false
                    )
                }

                activePlayJob = scope.launch {
                    val prayer = runCatching { PrayerName.valueOf(prayerKey) }.getOrDefault(PrayerName.FAJR)
                    try {
                        val prefs = withContext(Dispatchers.IO) {
                            UserPreferencesRepository(applicationContext).getPreferencesOnce()
                        }
                        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        val isSilentOrVibrate = audioManager != null &&
                            audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL

                        val allowedByDedup = AdhanDuplicateGuard.shouldAllowPlayback(
                            applicationContext,
                            prayer,
                            isTestAlarm = isTestAlarm
                        )
                        if (!allowedByDedup) {
                            finishAndStop()
                            return@launch
                        }

                        // By default adhanRespectSilentMode is FALSE so Adhan plays even in Silent / Vibrate / DND.
                        // Respect mute ONLY when the user explicitly opted into adhanRespectSilentMode or notification-only mode.
                        val audioEnabled = isTestAlarm || (prefs.adhanSoundEnabled && !prefs.adhanNotificationOnly)
                        val mutedByPreference = !isTestAlarm && prefs.adhanRespectSilentMode && isSilentOrVibrate

                        if (!audioEnabled || mutedByPreference) {
                            // User chose notification-only or silent mode: post a standard prayer alert before stopping service
                            NoorNotificationHelper.showNotification(
                                context = applicationContext,
                                notificationId = 2000 + prayer.ordinal,
                                channelId = NoorNotificationHelper.CHANNEL_PRAYER,
                                title = title,
                                body = body,
                                silentBecauseAdhanPlays = mutedByPreference
                            )
                            finishAndStop()
                            return@launch
                        }

                        // Resolve the user's chosen voice (live preference first, falling back to Intent extra)
                        val resolvedVoiceId = prefs.adhanConfig.voiceIdForPrayer(prayer)
                            .ifBlank { intentVoiceId }
                            .ifBlank { AdhanCatalog.DEFAULT_VOICE_ID }
                        var voice = withContext(Dispatchers.IO) {
                            AdhanCatalog.resolveVoice(resolvedVoiceId, prefs.customAdhanRecords, applicationContext)
                        }

                        // Guarantee custom imported/cached local file path attached at schedule time is preserved
                        if (voice.localFilePath.isNullOrBlank() &&
                            intentLocalPath.isNotBlank() &&
                            File(intentLocalPath).let { it.exists() && it.length() > 0L }
                        ) {
                            voice = voice.copy(
                                localFilePath = intentLocalPath,
                                isDownloadedOffline = true
                            )
                        }

                        val anyOfflineAdhanPath = withContext(Dispatchers.IO) {
                            AdhanCatalog.findAnyVerifiedOfflineFile(applicationContext)?.absolutePath
                        }

                        val offlineTag = if (voice.isDownloadedOffline) {
                            if (prefs.language == AppLanguage.ARABIC) " (محلي)" else " (Offline)"
                        } else ""
                        val subText = if (prefs.language == AppLanguage.ARABIC) {
                            "${voice.nameAr}$offlineTag${if (body.isNotBlank()) " · $body" else ""}"
                        } else {
                            "${voice.nameEn}$offlineTag${if (body.isNotBlank()) " · $body" else ""}"
                        }
                        runCatching {
                            val updatedNotif = buildNotification(title, subText, attachFullScreenIntent = false)
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIFICATION_ID, updatedNotif)
                        }

                        if (!isActive || playGen != servicePlayGeneration.get()) return@launch
                        if (!isTestAlarm) {
                            AdhanDuplicateGuard.markPlayed(applicationContext, prayer)
                        }
                        armSafetyAutoStop()
                        armVolumeButtonStopControls()

                        adhanPlayer.playVoice(
                            voice = voice,
                            isAlarmPlayback = true,
                            volume = prefs.adhanVolume,
                            fallbackOfflinePath = anyOfflineAdhanPath,
                            onCompleted = { finishAndStop() }
                        )
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Stopped intentionally while resolving audio source
                    } catch (_: Exception) {
                        if (!isActive || playGen != servicePlayGeneration.get()) return@launch
                        // Never silently die when DataStore or notification update fails — still play the scheduled voice!
                        val fallbackVoiceId = intentVoiceId.ifBlank { AdhanCatalog.DEFAULT_VOICE_ID }
                        var fallbackVoice = AdhanCatalog.resolveVoice(fallbackVoiceId, emptyList(), applicationContext)
                        if (fallbackVoice.localFilePath.isNullOrBlank() &&
                            intentLocalPath.isNotBlank() &&
                            File(intentLocalPath).let { it.exists() && it.length() > 0L }
                        ) {
                            fallbackVoice = fallbackVoice.copy(
                                localFilePath = intentLocalPath,
                                isDownloadedOffline = true
                            )
                        }
                        val anyOfflinePath = runCatching {
                            AdhanCatalog.findAnyVerifiedOfflineFile(applicationContext)?.absolutePath
                        }.getOrNull()
                        armSafetyAutoStop()
                        armVolumeButtonStopControls()
                        adhanPlayer.playVoice(
                            voice = fallbackVoice,
                            isAlarmPlayback = true,
                            volume = 1.0f,
                            fallbackOfflinePath = anyOfflinePath,
                            onCompleted = { finishAndStop() }
                        )
                    }
                }
            }
            ACTION_PLAY_REMINDER_SOUND -> {
                val playGen = servicePlayGeneration.incrementAndGet()
                activePlayJob?.cancel()
                acquirePlaybackWakeLock()
                _isAdhanPlaying.value = true
                val voiceId = intent.getStringExtra(EXTRA_VOICE_ID).orEmpty()
                val title = intent.getStringExtra(EXTRA_TITLE) ?: "تذكير نور · NOOR Reminder"
                val body = intent.getStringExtra(EXTRA_BODY) ?: ""
                val isTestAlarm = intent.getBooleanExtra(EXTRA_IS_TEST_ALARM, false)

                ensureChannel()
                val notification = buildNotification(title, body, attachFullScreenIntent = true)
                promoteToForegroundSafely(notification)
                armVolumeButtonStopControls()

                activePlayJob = scope.launch {
                    try {
                        val prefs = withContext(Dispatchers.IO) {
                            UserPreferencesRepository(applicationContext).getPreferencesOnce()
                        }
                        if (!isActive || playGen != servicePlayGeneration.get()) return@launch
                        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        val isSilentOrVibrate = audioManager != null &&
                            audioManager.ringerMode != AudioManager.RINGER_MODE_NORMAL

                        val canPlayAudio = isTestAlarm || !(prefs.adhanRespectSilentMode && isSilentOrVibrate)
                        if (!canPlayAudio || voiceId == AdhanCatalog.SYSTEM_DEFAULT_ID) {
                            NoorNotificationHelper.showNotification(
                                context = applicationContext,
                                notificationId = 2290,
                                channelId = NoorNotificationHelper.CHANNEL_REMINDER,
                                title = title,
                                body = body,
                                silentBecauseAdhanPlays = false
                            )
                            finishAndStop()
                            return@launch
                        }

                        val voice = withContext(Dispatchers.IO) {
                            AdhanCatalog.resolveVoice(voiceId, prefs.customAdhanRecords, applicationContext)
                        }
                        val anyOfflineAdhanPath = withContext(Dispatchers.IO) {
                            AdhanCatalog.findAnyVerifiedOfflineFile(applicationContext)?.absolutePath
                        }
                        if (!isActive || playGen != servicePlayGeneration.get()) return@launch
                        val soundLabel = if (prefs.language == AppLanguage.ARABIC) voice.nameAr else voice.nameEn
                        val subText = if (body.isNotBlank()) "$soundLabel · $body" else soundLabel
                        runCatching {
                            val updatedNotif = buildNotification(title, subText, attachFullScreenIntent = false)
                            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                            nm.notify(NOTIFICATION_ID, updatedNotif)
                        }

                        armSafetyAutoStop()
                        armVolumeButtonStopControls()
                        adhanPlayer.playVoice(
                            voice = voice,
                            isAlarmPlayback = true,
                            volume = prefs.adhanVolume,
                            fallbackOfflinePath = anyOfflineAdhanPath,
                            onCompleted = { finishAndStop() }
                        )
                    } catch (_: kotlinx.coroutines.CancellationException) {
                        // Stopped intentionally
                    } catch (_: Exception) {
                        finishAndStop()
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (activeServiceInstance === this) {
            activeServiceInstance = null
        }
        activePlayJob?.cancel()
        safetyStopJob?.cancel()
        disarmVolumeButtonStopControls()
        adhanPlayer.stop()
        releasePlaybackWakeLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "NOOR Adhan Playback",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Live Adhan audio playback and Stop Adhan controls (bypasses Do Not Disturb)"
                setSound(null, null)
                enableVibration(true)
                setBypassDnd(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(
        title: String,
        subtitle: String,
        attachFullScreenIntent: Boolean = false
    ): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_SHORTCUT_ROUTE, "prayers")
        }
        val contentPendingIntent = PendingIntent.getActivity(
            this,
            5101,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, NoorAlarmReceiver::class.java).apply {
            action = ACTION_STOP_ADHAN
        }
        val stopPendingIntent = PendingIntent.getBroadcast(
            this,
            5102,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setStyle(NotificationCompat.BigTextStyle().bigText(subtitle))
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setSilent(true)
            .setOngoing(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(contentPendingIntent)
            .addAction(android.R.drawable.ic_media_pause, "إيقاف الأذان / Stop", stopPendingIntent)

        if (attachFullScreenIntent && isDeviceLockedOrScreenOff()) {
            val lockScreenIntent = AdhanLockScreenActivity.createLaunchIntent(
                context = this,
                title = title,
                subtitle = subtitle
            )
            val fullScreenPendingIntent = PendingIntent.getActivity(
                this,
                5103,
                lockScreenIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.setFullScreenIntent(fullScreenPendingIntent, true)
        }

        return builder.build()
    }

    companion object {
        const val CHANNEL_ID = "noor_adhan_playback"
        const val NOTIFICATION_ID = 4205
        private const val MAX_WAKE_LOCK_MS = 5L * 60L * 1000L
        private const val MAX_PLAYBACK_SAFETY_MS = 4L * 60L * 1000L
        private const val VOLUME_POLL_INTERVAL_MS = 150L
        private const val ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

        private val _isAdhanPlaying = MutableStateFlow(false)
        val isAdhanPlaying: StateFlow<Boolean> = _isAdhanPlaying.asStateFlow()

        @Volatile
        private var activeServiceInstance: AdhanPlaybackService? = null

        @Volatile
        private var suppressSelfVolumeUntilElapsedMs: Long = 0L

        private val servicePlayGeneration = AtomicInteger(0)

        fun notifySelfVolumeAdjustment(durationMs: Long = 600L) {
            suppressSelfVolumeUntilElapsedMs = SystemClock.elapsedRealtime() + durationMs
            activeServiceInstance?.refreshVolumeSnapshot()
        }

        fun isAnyAdhanActive(context: Context): Boolean {
            if (_isAdhanPlaying.value || activeServiceInstance != null) return true
            val appPlayer = (context.applicationContext as? com.example.NoorApplication)?.adhanAudioPlayer
            return appPlayer?.isPlayingNow == true
        }

        const val ACTION_PLAY_ADHAN = "com.example.audio.ACTION_PLAY_ADHAN"
        const val ACTION_PLAY_REMINDER_SOUND = "com.example.audio.ACTION_PLAY_REMINDER_SOUND"
        const val ACTION_STOP_ADHAN = "com.example.audio.ACTION_STOP_ADHAN"
        const val EXTRA_PRAYER_KEY = "extra_prayer_key"
        const val EXTRA_VOICE_ID = "extra_voice_id"
        const val EXTRA_CUSTOM_LOCAL_PATH = "extra_custom_local_path"
        const val EXTRA_TITLE = "extra_title"
        const val EXTRA_BODY = "extra_body"
        const val EXTRA_IS_TEST_ALARM = "extra_is_test_alarm"
        const val EXTRA_SHORTCUT_ROUTE = "extra_shortcut_route"

        fun startAdhan(
            context: Context,
            prayer: PrayerName,
            title: String,
            body: String,
            isTestAlarm: Boolean = false,
            voiceId: String? = null,
            customLocalPath: String? = null
        ): Boolean {
            return try {
                val intent = Intent(context, AdhanPlaybackService::class.java).apply {
                    action = ACTION_PLAY_ADHAN
                    putExtra(EXTRA_PRAYER_KEY, prayer.name)
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_BODY, body)
                    putExtra(EXTRA_IS_TEST_ALARM, isTestAlarm)
                    if (!voiceId.isNullOrBlank()) {
                        putExtra(EXTRA_VOICE_ID, voiceId)
                    }
                    if (!customLocalPath.isNullOrBlank()) {
                        putExtra(EXTRA_CUSTOM_LOCAL_PATH, customLocalPath)
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun startReminderSound(
            context: Context,
            voiceId: String,
            title: String,
            body: String,
            isTestAlarm: Boolean = false
        ): Boolean {
            if (voiceId.isBlank() || voiceId == AdhanCatalog.SYSTEM_DEFAULT_ID) return false
            return try {
                val intent = Intent(context, AdhanPlaybackService::class.java).apply {
                    action = ACTION_PLAY_REMINDER_SOUND
                    putExtra(EXTRA_VOICE_ID, voiceId)
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_BODY, body)
                    putExtra(EXTRA_IS_TEST_ALARM, isTestAlarm)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun stopAdhan(context: Context) {
            servicePlayGeneration.incrementAndGet()
            _isAdhanPlaying.value = false
            runCatching {
                val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                nm?.cancel(NOTIFICATION_ID)
            }
            runCatching {
                (context.applicationContext as? com.example.NoorApplication)?.adhanAudioPlayer?.stop()
            }
            val instance = activeServiceInstance
            if (instance != null) {
                if (Looper.myLooper() == Looper.getMainLooper()) {
                    instance.finishAndStop()
                } else {
                    Handler(Looper.getMainLooper()).post {
                        activeServiceInstance?.finishAndStop()
                    }
                }
                return
            }
            runCatching {
                val intent = Intent(context, AdhanPlaybackService::class.java).apply {
                    action = ACTION_STOP_ADHAN
                }
                context.startService(intent)
            }
        }
    }
}
