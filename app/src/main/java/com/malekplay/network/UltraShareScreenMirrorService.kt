package com.malekplay.network

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.malekplay.MainActivity
import com.malekplay.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom
import java.util.UUID

/**
 * Dedicated `mediaProjection` Foreground Service owning the host's screen-mirroring lifecycle.
 *
 * Kept intentionally separate from [UltraShareForegroundService] (`dataSync`) so:
 * - Android 14+ (API 34+) strict `FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION` rules are met
 *   (foreground promotion occurs strictly with an active MediaProjection consent token).
 * - File transfers, QR pairing, and Android 15 `dataSync` limits remain completely unaffected.
 */
internal fun isCurrentMirrorControlSession(activeSessionId: String?, messageSessionId: String): Boolean {
    val active = UltraShareScreenMirrorProtocol.canonicalId(activeSessionId) ?: return false
    val incoming = UltraShareScreenMirrorProtocol.canonicalId(messageSessionId) ?: return false
    return active == incoming
}

class UltraShareScreenMirrorService : Service() {

    data class MirrorHostState(
        val active: Boolean = false,
        val starting: Boolean = false,
        val sessionId: String = "",
        val streamPort: Int = 0,
        val viewerCount: Int = 0,
        val width: Int = 0,
        val height: Int = 0,
        val fps: Int = 0,
        val bitrateBps: Int = 0,
        val audioRequested: Boolean = false,
        val audioActive: Boolean = false,
        val audioMode: UltraShareScreenMirrorPolicy.MirrorAudioMode =
            UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
        val requestedAudioMode: UltraShareScreenMirrorPolicy.MirrorAudioMode =
            UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
        val error: String? = null,
        val statusMessage: String? = null
    )

    private var broadcasterHub: ScreenMirrorBroadcasterHub? = null
    private var screenCapturer: AndroidScreenMirrorCapturer? = null
    private var mediaProjection: MediaProjection? = null

    @Volatile private var activeSessionId: String? = null
    @Volatile private var activeStreamKey: ByteArray? = null
    @Volatile private var activeConfig: UltraShareScreenMirrorProtocol.StreamConfig? = null
    @Volatile private var activeRevision: Long = 0L
    @Volatile private var latestAudioWarning: String? = null
    private val viewerCapabilities = java.util.concurrent.ConcurrentHashMap<String, UltraShareScreenMirrorPolicy.ViewerVideoCapabilities>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_MIRRORING -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
                val dataIntent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_RESULT_DATA)
                }
                val enableAudio = intent.getBooleanExtra(EXTRA_ENABLE_AUDIO, false)
                val requestedModeWire = intent.getIntExtra(
                    EXTRA_AUDIO_MODE,
                    if (enableAudio) UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO.wire
                    else UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE.wire
                )
                val requestedAudioMode = UltraShareScreenMirrorPolicy.MirrorAudioMode.fromWire(
                    requestedModeWire,
                    audioEnabledFallback = enableAudio
                )
                val qualityMode = runCatching {
                    UltraShareScreenMirrorPolicy.MirrorQualityMode.valueOf(
                        intent.getStringExtra(EXTRA_QUALITY_MODE) ?: "AUTO"
                    )
                }.getOrDefault(UltraShareScreenMirrorPolicy.MirrorQualityMode.AUTO)
                val qualityPreset = runCatching {
                    UltraShareScreenMirrorPolicy.MirrorQualityPreset.valueOf(
                        intent.getStringExtra(EXTRA_QUALITY_PRESET) ?: "HIGH"
                    )
                }.getOrDefault(UltraShareScreenMirrorPolicy.MirrorQualityPreset.HIGH)
                if (resultCode != Activity.RESULT_OK || dataIntent == null) {
                    mutableHostState.value = MirrorHostState(
                        active = false,
                        error = "لم يتم منح إذن التقاط الشاشة من النظام."
                    )
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
                mutableHostState.value = MirrorHostState(
                    active = false,
                    starting = true,
                    statusMessage = "تم استلام إذن التقاط الشاشة؛ جارٍ تشغيل خدمة البث…"
                )
                UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "CONSENT_RECEIVED")
                try {
                    startForegroundForMediaProjection()
                    UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "FOREGROUND_PROMOTED")
                    mutableHostState.value = mutableHostState.value.copy(
                        statusMessage = "خدمة البث تعمل؛ جارٍ إنشاء جلسة التقاط الشاشة…"
                    )
                    startMirroringSession(resultCode, dataIntent, requestedAudioMode, qualityMode, qualityPreset)
                } catch (failure: Exception) {
                    UltraShareDiagnostics.failure("SCREEN_MIRROR_FOREGROUND_START", failure)
                    stopMirroringSessionInternal(notifyStop = false)
                    mutableHostState.value = MirrorHostState(
                        active = false,
                        starting = false,
                        error = failure.localizedMessage ?: "تعذر تشغيل خدمة بث الشاشة.",
                        statusMessage = "فشل بدء خدمة بث الشاشة."
                    )
                    stopSelf(startId)
                    return START_NOT_STICKY
                }
            }
            ACTION_STOP_MIRRORING -> {
                stopMirroringSession(reason = "أوقفت مشاركة الشاشة الجماعية.")
                stopSelf()
            }
            else -> {
                stopSelf(startId)
            }
        }
        return START_NOT_STICKY
    }

    private fun startForegroundForMediaProjection() {
        ensureNotificationChannel()
        val notification = buildNotification("جارٍ بث شاشة الهاتف للمجموعة…")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startMirroringSession(
        resultCode: Int,
        resultData: Intent,
        requestedAudioMode: UltraShareScreenMirrorPolicy.MirrorAudioMode,
        qualityMode: UltraShareScreenMirrorPolicy.MirrorQualityMode,
        qualityPreset: UltraShareScreenMirrorPolicy.MirrorQualityPreset
    ) {
        // Do not remove the mediaProjection foreground promotion here. Android requires
        // this service to remain foreground while the projection session is created.
        stopMirroringSessionInternal(notifyStop = false, stopForeground = false)
        latestAudioWarning = null
        val audioRequested = requestedAudioMode != UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE
        mutableHostState.value = MirrorHostState(
            active = false,
            starting = true,
            audioRequested = audioRequested,
            requestedAudioMode = requestedAudioMode,
            statusMessage = "جارٍ تهيئة بث الشاشة الجماعية…"
        )
        try {
            // Capability reports are scoped to one mirror session; never carry
            // decoder limits from a previous room into a newly created stream.
            viewerCapabilities.clear()
            val hostPeerId = UltraShareScreenMirrorProtocol.canonicalId(
                UltraShareDiscovery.localPeerId(this)
            ) ?: error("تعذر تحديد هوية الجهاز للبث الجماعي.")
            val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            mutableHostState.value = mutableHostState.value.copy(
                statusMessage = "تم التحقق من المضيف؛ جارٍ إنشاء MediaProjection…"
            )
            UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "PROJECTION_CREATE")
            val projection = mgr.getMediaProjection(resultCode, resultData)
                ?: error("تعذر إنشاء جلسة MediaProjection من النظام.")
            mediaProjection = projection
            mutableHostState.value = mutableHostState.value.copy(
                statusMessage = "تم إنشاء جلسة التقاط الشاشة؛ جارٍ تجهيز قناة الفيديو…"
            )
            UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "PROJECTION_CREATED")

            val sessionId = UltraShareScreenMirrorProtocol.canonicalId(UUID.randomUUID().toString())
                ?: error("Invalid session ID")
            val streamKey = ByteArray(UltraShareScreenMirrorProtocol.STREAM_KEY_BYTES)
                .also { SecureRandom().nextBytes(it) }
            activeSessionId = sessionId
            activeStreamKey = streamKey
            activeRevision = 1L

            val hub = ScreenMirrorBroadcasterHub(
                sessionId = sessionId,
                hostPeerId = hostPeerId,
                streamKey = streamKey,
                authorizedViewerIdsProvider = { authorizedViewersProvider() },
                onViewerCountChanged = { count ->
                    mutableHostState.value = mutableHostState.value.copy(viewerCount = count)
                    updateNotificationText(
                        if (count > 0) "الشاشة الجماعية نشطة • $count مشاهد متصل"
                        else "الشاشة الجماعية نشطة • بانتظار المشاهدين"
                    )
                },
                onKeyframeRequested = {
                    screenCapturer?.requestKeyframe()
                }
            )
            val boundPort = hub.start(UltraShareScreenMirrorPolicy.DEFAULT_STREAM_PORT)
            broadcasterHub = hub
            mutableHostState.value = mutableHostState.value.copy(
                statusMessage = "قناة الفيديو جاهزة؛ جارٍ تشغيل مشفّر الشاشة…"
            )
            UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "BROADCASTER_READY")

            val capturer = AndroidScreenMirrorCapturer(
                context = this,
                mediaProjection = projection,
                hub = hub,
                requestedAudioMode = requestedAudioMode,
                qualityMode = qualityMode,
                qualityPreset = qualityPreset,
                initialViewerCapabilities = viewerCapabilities.values.toList(),
                onConfigChanged = { cfg ->
                    activeConfig = cfg
                    val rev = ++activeRevision
                    val prev = mutableHostState.value
                    val resolvedStatus = when {
                        latestAudioWarning != null -> latestAudioWarning!!
                        audioRequested && !cfg.audioEnabled ->
                            if (requestedAudioMode == UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO) {
                                "الشاشة الجماعية نشطة (بدون صوت؛ الصوت الداخلي يتطلب Android 10+ وإذن الصوت)"
                            } else {
                                "الشاشة الجماعية نشطة (فيديو فقط؛ تعذر تشغيل الميكروفون)"
                            }
                        cfg.audioMode == UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE ->
                            "الشاشة الجماعية نشطة بصوت الميكروفون — يمكن استخدام أي تطبيق آخر مع استمرار البث"
                        cfg.audioMode == UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO ->
                            "الشاشة الجماعية نشطة بالصوت الداخلي — يمكن استخدام أي تطبيق آخر مع استمرار البث"
                        else ->
                            "الشاشة الجماعية نشطة — يمكن استخدام أي تطبيق آخر مع استمرار البث"
                    }
                    mutableHostState.value = prev.copy(
                        active = true,
                        starting = false,
                        sessionId = sessionId,
                        streamPort = boundPort,
                        width = cfg.width,
                        height = cfg.height,
                        fps = cfg.fps,
                        bitrateBps = cfg.bitrateBps,
                        audioActive = cfg.audioEnabled,
                        audioMode = cfg.audioMode,
                        error = null,
                        statusMessage = resolvedStatus
                    )
                    buildOfferControlMessage(
                        type = if (rev <= 2L) {
                            UltraShareScreenMirrorProtocol.ControlType.MIRROR_START
                        } else {
                            UltraShareScreenMirrorProtocol.ControlType.MIRROR_UPDATE
                        },
                        hostPeerId = hostPeerId
                    )?.let { bytes -> onControlBroadcastRequired?.invoke(bytes) }
                },
                onProjectionStopped = { reason ->
                    stopMirroringSession(reason ?: "توقف بث الشاشة.")
                    stopSelf()
                },
                onAudioStateChanged = { mode, note ->
                    latestAudioWarning = note
                    val prev = mutableHostState.value
                    mutableHostState.value = prev.copy(
                        audioActive = mode != UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
                        audioMode = mode,
                        statusMessage = note ?: prev.statusMessage
                    )
                }
            )
            screenCapturer = capturer
            activeInstance = this
            UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "CAPTURER_START")
            capturer.start()
            UltraShareDiagnostics.event("SCREEN_MIRROR_STAGE", "CAPTURER_CONFIGURED")
        } catch (failure: Exception) {
            UltraShareDiagnostics.failure("SCREEN_MIRROR_START", failure)
            stopMirroringSessionInternal(notifyStop = false)
            mutableHostState.value = MirrorHostState(
                active = false,
                starting = false,
                error = failure.localizedMessage ?: "تعذر بدء مشاركة الشاشة."
            )
            stopSelf()
        }
    }

    private fun buildOfferControlMessage(
        type: UltraShareScreenMirrorProtocol.ControlType,
        hostPeerId: String
    ): ByteArray? {
        val sid = activeSessionId ?: return null
        val key = activeStreamKey ?: return null
        val cfg = activeConfig ?: return null
        val port = broadcasterHub?.boundPort?.takeIf { it in 1024..65535 } ?: return null
        return runCatching {
            UltraShareScreenMirrorProtocol.encodeControl(
                UltraShareScreenMirrorProtocol.ControlMessage(
                    type = type,
                    sessionId = sid,
                    senderPeerId = hostPeerId,
                    revision = activeRevision.coerceAtLeast(1L),
                    streamPort = port,
                    streamKey = key,
                    config = cfg
                )
            )
        }.getOrNull()
    }

    private fun stopMirroringSession(reason: String?) {
        stopMirroringSessionInternal(notifyStop = true)
        mutableHostState.value = MirrorHostState(
            active = false,
            starting = false,
            statusMessage = reason
        )
        notifyRoomLifecycleChanged()
    }

    private fun stopMirroringSessionInternal(
        notifyStop: Boolean,
        stopForeground: Boolean = true
    ) {
        if (activeInstance === this) activeInstance = null
        val sid = activeSessionId
        val hostId = UltraShareScreenMirrorProtocol.canonicalId(
            UltraShareDiscovery.localPeerId(this)
        )
        if (notifyStop && sid != null && hostId != null) {
            val stopBytes = runCatching {
                UltraShareScreenMirrorProtocol.encodeControl(
                    UltraShareScreenMirrorProtocol.ControlMessage(
                        type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_STOP,
                        sessionId = sid,
                        senderPeerId = hostId,
                        revision = ++activeRevision
                    )
                )
            }.getOrNull()
            if (stopBytes != null) {
                runCatching { onControlBroadcastRequired?.invoke(stopBytes) }
            }
        }
        runCatching { screenCapturer?.stop() }
        screenCapturer = null
        runCatching { broadcasterHub?.close() }
        broadcasterHub = null
        runCatching { mediaProjection?.stop() }
        mediaProjection = null
        activeSessionId = null
        activeConfig = null
        activeStreamKey?.fill(0)
        activeStreamKey = null
        if (stopForeground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onDestroy() {
        stopMirroringSessionInternal(notifyStop = true)
        // Keep the terminal failure visible to the UI. Previously onDestroy() replaced
        // the error emitted by startMirroringSession() with an empty state immediately.
        val lastState = mutableHostState.value
        val stoppedUnexpectedly = lastState.active || lastState.starting
        mutableHostState.value = lastState.copy(
            active = false,
            starting = false,
            sessionId = "",
            streamPort = 0,
            viewerCount = 0,
            width = 0,
            height = 0,
            fps = 0,
            bitrateBps = 0,
            audioActive = false,
            error = lastState.error ?: if (stoppedUnexpectedly) {
                "توقفت خدمة بث الشاشة قبل اكتمال الجلسة."
            } else {
                null
            },
            statusMessage = if (stoppedUnexpectedly && lastState.error == null) {
                "توقفت خدمة بث الشاشة بشكل غير متوقع."
            } else {
                lastState.statusMessage
            }
        )
        notifyRoomLifecycleChanged()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val existing = mgr.getNotificationChannel(CHANNEL_ID)
        if (existing == null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "الشاشة الجماعية (UltraShare)",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "إشعار دائم أثناء مشاركة شاشة الهاتف مع أجهزة المجموعة"
                setShowBadge(false)
            }
            mgr.createNotificationChannel(channel)
        }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, UltraShareScreenMirrorService::class.java).setAction(ACTION_STOP_MIRRORING),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_ultra_share_notification)
            .setContentTitle("مشاركة الشاشة الجماعية نشطة")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, "إيقاف المشاركة", stopIntent)
            .build()
    }

    private fun updateNotificationText(text: String) {
        if (activeInstance !== this || activeSessionId == null) return
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        mgr.notify(NOTIFICATION_ID, buildNotification(text))
    }

    companion object {
        const val ACTION_START_MIRRORING = "com.malekplay.network.action.START_SCREEN_MIRROR"
        const val ACTION_STOP_MIRRORING = "com.malekplay.network.action.STOP_SCREEN_MIRROR"
        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_RESULT_DATA = "extra_result_data"
        const val EXTRA_ENABLE_AUDIO = "extra_enable_audio"
        const val EXTRA_AUDIO_MODE = "extra_audio_mode"
        const val EXTRA_QUALITY_MODE = "extra_quality_mode"
        const val EXTRA_QUALITY_PRESET = "extra_quality_preset"

        private const val CHANNEL_ID = "ultra_share_screen_mirror"
        private const val NOTIFICATION_ID = 4207

        private val mutableHostState = MutableStateFlow(MirrorHostState())
        val hostState: StateFlow<MirrorHostState> = mutableHostState.asStateFlow()

        @Volatile private var activeInstance: UltraShareScreenMirrorService? = null
        @Volatile var authorizedViewersProvider: () -> Set<String> = { emptySet() }
        @Volatile var onControlBroadcastRequired: ((ByteArray) -> Unit)? = null
        @Volatile var onRoomLifecycleChanged: (() -> Unit)? = null

        internal fun notifyRoomLifecycleChanged() {
            runCatching { onRoomLifecycleChanged?.invoke() }
        }

        fun startMirroring(
            context: Context,
            resultCode: Int,
            data: Intent,
            enableAudio: Boolean,
            audioMode: UltraShareScreenMirrorPolicy.MirrorAudioMode =
                if (enableAudio) UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO
                else UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
            qualityMode: UltraShareScreenMirrorPolicy.MirrorQualityMode =
                UltraShareScreenMirrorPolicy.MirrorQualityMode.AUTO,
            qualityPreset: UltraShareScreenMirrorPolicy.MirrorQualityPreset =
                UltraShareScreenMirrorPolicy.MirrorQualityPreset.HIGH
        ) {
            val intent = Intent(context, UltraShareScreenMirrorService::class.java).apply {
                action = ACTION_START_MIRRORING
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_RESULT_DATA, data)
                putExtra(EXTRA_ENABLE_AUDIO, audioMode != UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE)
                putExtra(EXTRA_AUDIO_MODE, audioMode.wire)
                putExtra(EXTRA_QUALITY_MODE, qualityMode.name)
                putExtra(EXTRA_QUALITY_PRESET, qualityPreset.name)
            }
            mutableHostState.value = MirrorHostState(
                active = false,
                starting = true,
                statusMessage = "تم إرسال طلب تشغيل بث الشاشة إلى أندرويد…"
            )
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (failure: Exception) {
                UltraShareDiagnostics.failure("SCREEN_MIRROR_SERVICE_DISPATCH", failure)
                mutableHostState.value = MirrorHostState(
                    active = false,
                    starting = false,
                    error = failure.localizedMessage ?: "تعذر إرسال طلب تشغيل خدمة بث الشاشة.",
                    statusMessage = "فشل إرسال طلب تشغيل خدمة البث."
                )
            }
        }

        fun stopMirroring(context: Context) {
            if (!mutableHostState.value.active && !mutableHostState.value.starting && activeInstance == null) {
                return
            }
            val intent = Intent(context, UltraShareScreenMirrorService::class.java).setAction(ACTION_STOP_MIRRORING)
            runCatching { context.startService(intent) }
        }

        internal fun currentOfferPayloadForHost(hostPeerId: String): ByteArray? =
            activeInstance?.buildOfferControlMessage(
                UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
                hostPeerId
            )

        internal fun pruneUnauthorizedViewers() {
            activeInstance?.broadcasterHub?.pruneUnauthorizedViewers()
        }

        internal fun disconnectViewer(viewerPeerId: String, sessionId: String) {
            val instance = activeInstance ?: return
            if (!isCurrentMirrorControlSession(instance.activeSessionId, sessionId)) {
                UltraShareDiagnostics.event("SCREEN_MIRROR_CONTROL", "VIEWER_LEAVE_REJECTED_STALE_SESSION")
                return
            }
            instance.viewerCapabilities.remove(viewerPeerId)
            instance.screenCapturer?.updateViewerCapabilities(instance.viewerCapabilities.values.toList())
            instance.broadcasterHub?.disconnectViewer(viewerPeerId)
        }

        internal fun updateViewerCapabilities(
            viewerPeerId: String,
            sessionId: String,
            capabilities: UltraShareScreenMirrorPolicy.ViewerVideoCapabilities
        ) {
            val instance = activeInstance ?: return
            if (!isCurrentMirrorControlSession(instance.activeSessionId, sessionId)) {
                UltraShareDiagnostics.event("SCREEN_MIRROR_CONTROL", "CAPABILITIES_REJECTED_STALE_SESSION")
                return
            }
            if (viewerPeerId !in authorizedViewersProvider()) {
                UltraShareDiagnostics.event("SCREEN_MIRROR_CONTROL", "CAPABILITIES_REJECTED_UNAUTHORIZED")
                return
            }
            val previous = instance.viewerCapabilities.put(viewerPeerId, capabilities)
            if (previous == capabilities) return
            instance.screenCapturer?.updateViewerCapabilities(instance.viewerCapabilities.values.toList())
            UltraShareDiagnostics.event(
                "SCREEN_MIRROR_CONTROL",
                "VIEWER_CAPABILITIES_ACCEPTED",
                mapOf(
                    "viewerPeerId" to viewerPeerId,
                    "maxLongEdge" to capabilities.maxLongEdge,
                    "maxShortEdge" to capabilities.maxShortEdge,
                    "maxFps" to capabilities.maxFps,
                    "maxBitrateBps" to capabilities.maxBitrateBps
                )
            )
        }

        internal fun requestKeyframeFromViewer(viewerPeerId: String, sessionId: String) {
            val instance = activeInstance ?: return
            if (!isCurrentMirrorControlSession(instance.activeSessionId, sessionId)) {
                UltraShareDiagnostics.event("SCREEN_MIRROR_CONTROL", "KEYFRAME_REQUEST_REJECTED_STALE_SESSION")
                return
            }
            val allowed = authorizedViewersProvider()
            if (viewerPeerId !in allowed) {
                UltraShareDiagnostics.event(
                    "SCREEN_MIRROR_CONTROL",
                    "KEYFRAME_REQUEST_REJECTED_UNAUTHORIZED"
                )
                return
            }
            val capturer = instance.screenCapturer
            if (capturer == null) {
                UltraShareDiagnostics.event(
                    "SCREEN_MIRROR_CONTROL",
                    "KEYFRAME_REQUEST_SKIPPED_NO_ACTIVE_CAPTURER"
                )
                return
            }
            UltraShareDiagnostics.event(
                "SCREEN_MIRROR_CONTROL",
                "KEYFRAME_REQUEST_ACCEPTED"
            )
            capturer.requestKeyframe()
        }
    }
}
