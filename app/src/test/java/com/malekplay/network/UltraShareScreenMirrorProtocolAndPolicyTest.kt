package com.malekplay.network

import android.content.pm.ServiceInfo
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class UltraShareScreenMirrorProtocolAndPolicyTest {
    @Test
    fun boundedDecodeQueueKeepsLatestIdrAfterCodecConfiguration() {
        val queue = BoundedMirrorDecodeFrameQueue(maxFrames = 4, maxBytes = 1024)
        val config = mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_CONFIG, 0, 8)
        val oldDelta = mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_DELTA, 1, 16)
        val newerDelta = mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_DELTA, 2, 16)
        val latestIdr = mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_IDR, 3, 32)

        assertTrue(queue.offer(config).accepted)
        assertTrue(queue.offer(oldDelta).accepted)
        assertTrue(queue.offer(newerDelta).accepted)
        val idrResult = queue.offer(latestIdr)

        assertTrue(idrResult.accepted)
        assertTrue("Replacing stale dependent frames must be observable.", idrResult.droppedVideoFrame)
        assertEquals(2, queue.size())
        assertEquals(
            UltraShareScreenMirrorProtocol.FrameType.VIDEO_CONFIG,
            queue.poll()?.header?.frameType
        )
        assertEquals(
            UltraShareScreenMirrorProtocol.FrameType.VIDEO_IDR,
            queue.poll()?.header?.frameType
        )
        assertEquals(0, queue.bytes())
    }

    @Test
    fun boundedDecodeQueueEnforcesByteLimitAndOwnsPayloadMemory() {
        val queue = BoundedMirrorDecodeFrameQueue(maxFrames = 3, maxBytes = 8)
        val sourcePayload = ByteArray(4) { 7 }
        val source = UltraShareScreenMirrorProtocol.MediaFrame(
            header = mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.AUDIO_FRAME, 1, 4).header,
            payload = sourcePayload
        )

        assertTrue(queue.offer(source).accepted)
        sourcePayload.fill(0)
        assertEquals(7.toByte(), queue.poll()?.payload?.first())
        assertFalse(queue.offer(mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.AUDIO_FRAME, 2, 9)).accepted)
        assertEquals(0, queue.bytes())
        assertEquals(0, queue.size())
    }

    @Test
    fun boundedDecodeQueueRejectsDependentFramesWhenOnlyConfigAndIdrRemain() {
        val queue = BoundedMirrorDecodeFrameQueue(maxFrames = 2, maxBytes = 128)
        assertTrue(queue.offer(mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_CONFIG, 0, 8)).accepted)
        assertTrue(queue.offer(mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_IDR, 1, 16)).accepted)

        val result = queue.offer(mirrorFrame(UltraShareScreenMirrorProtocol.FrameType.VIDEO_DELTA, 2, 16))

        assertFalse(result.accepted)
        assertTrue(result.droppedVideoFrame)
        assertTrue("A rejected IDR/delta must request a fresh keyframe.", result.shouldRequestKeyframe)
        assertEquals(2, queue.size())
        assertEquals(24, queue.bytes())
    }

    private fun mirrorFrame(
        type: UltraShareScreenMirrorProtocol.FrameType,
        mediaSeq: Long,
        payloadSize: Int
    ) = UltraShareScreenMirrorProtocol.MediaFrame(
        header = UltraShareScreenMirrorProtocol.MediaFrameHeader(
            frameType = type,
            flags = 0,
            sessionId = "0123456789abcdef0123456789abcdef",
            wireSeq = mediaSeq,
            mediaSeq = mediaSeq,
            timestampUs = mediaSeq * 33_333L,
            width = 640,
            height = 360,
            rotation = 0
        ),
        payload = ByteArray(payloadSize) { (it and 0x7f).toByte() }
    )

    @Test
    fun codecResourcesAreReleasedOnlyAfterWorkerHasExited() {
        val allowWorkerExit = CountDownLatch(1)
        val workerExited = CountDownLatch(1)
        val releaseCalled = CountDownLatch(1)
        val worker = Thread {
            try {
                allowWorkerExit.await()
            } finally {
                workerExited.countDown()
            }
        }.apply { start() }

        val cleanup = releaseResourcesAfterWorkerExit(
            worker = worker,
            releaseThreadName = "TestCodecRelease"
        ) {
            releaseCalled.countDown()
        }

        assertFalse(
            "Native resources must remain alive while the codec worker is active.",
            releaseCalled.await(100, TimeUnit.MILLISECONDS)
        )
        allowWorkerExit.countDown()
        assertTrue(workerExited.await(2, TimeUnit.SECONDS))
        assertTrue(releaseCalled.await(2, TimeUnit.SECONDS))
        cleanup.join(2_000L)
        assertFalse("Cleanup worker should finish after releasing resources.", cleanup.isAlive)
    }

    @Test
    fun renderedFrameCallbackGateOnlySignalsOncePerDecoder() {
        val gate = OneShotFrameRenderGate()
        assertTrue(gate.markRendered())
        repeat(120) {
            assertFalse("Subsequent rendered frames must not wake the callback path.", gate.markRendered())
        }

        // A newly configured decoder gets a fresh one-shot gate.
        assertTrue(OneShotFrameRenderGate().markRendered())
    }

    @Test
    fun viewerControlActionsMustMatchTheActiveMirrorSession() {
        val activeSession = "11223344556677889900aabbccddeeff"

        assertTrue(isCurrentMirrorControlSession(activeSession, activeSession))
        assertTrue(isCurrentMirrorControlSession(activeSession, activeSession.uppercase()))
        assertFalse(
            isCurrentMirrorControlSession(
                activeSession,
                "ffeeddccbbaa00998877665544332211"
            )
        )
        assertFalse(isCurrentMirrorControlSession(null, activeSession))
        assertFalse(isCurrentMirrorControlSession(activeSession, "not-a-session"))
    }


    @Test
    fun onlyReadyMeshAuthorityCanStartScreenMirroring() {
        assertTrue(UltraShareScreenMirrorPolicy.canStartScreenMirroring(true, true))
        assertFalse(UltraShareScreenMirrorPolicy.canStartScreenMirroring(true, false))
        assertFalse(UltraShareScreenMirrorPolicy.canStartScreenMirroring(false, true))
        assertFalse(UltraShareScreenMirrorPolicy.canStartScreenMirroring(false, false))
        assertNull(UltraShareScreenMirrorPolicy.screenMirrorStartBlockedReason(true, true))
        assertEquals(
            "جارٍ تجهيز غرفة Mesh الآمنة؛ انتظر اكتمال اتصال الأجهزة قبل بدء مشاركة الشاشة.",
            UltraShareScreenMirrorPolicy.screenMirrorStartBlockedReason(true, false)
        )
        assertEquals(
            "مشاركة الشاشة متاحة لمنشئ المجموعة فقط؛ الجهاز المنضم يشاهد البث ولا يلتقط شاشته.",
            UltraShareScreenMirrorPolicy.screenMirrorStartBlockedReason(false, true)
        )
        assertEquals(
            "مشاركة الشاشة متاحة لمنشئ المجموعة فقط؛ الجهاز المنضم يشاهد البث ولا يلتقط شاشته.",
            UltraShareScreenMirrorPolicy.screenMirrorStartBlockedReason(false, false)
        )
    }

    @Test
    fun activeScreenMirrorKeepsTemporaryRoomAlive() {
        assertTrue(UltraShareScreenMirrorPolicy.shouldKeepRoomAliveForMirroring(true, false, false))
        assertTrue(UltraShareScreenMirrorPolicy.shouldKeepRoomAliveForMirroring(false, true, false))
        assertTrue(UltraShareScreenMirrorPolicy.shouldKeepRoomAliveForMirroring(false, false, true))
        assertFalse(UltraShareScreenMirrorPolicy.shouldKeepRoomAliveForMirroring(false, false, false))
    }

    @Test
    fun screenMirrorStreamPortDoesNotCollideWithMeshDirectControlPort() {
        assertTrue(UltraShareScreenMirrorPolicy.DEFAULT_STREAM_PORT in 1024..65535)
        assertNotEquals(38_746, UltraShareScreenMirrorPolicy.DEFAULT_STREAM_PORT)
        assertEquals(38_747, UltraShareScreenMirrorPolicy.DEFAULT_STREAM_PORT)
    }

    private val sessionId = "0123456789abcdef0123456789abcdef"
    private val hostPeerId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    private val viewerPeerId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
    private val streamKey = ByteArray(32) { (it * 7 + 3).toByte() }

    @Test fun policyEnforcesAndroid6Through16CompatibilityGates() {
        (23..36).forEach { sdk ->
            assertTrue("API $sdk must support MediaProjection", UltraShareScreenMirrorPolicy.supportsMediaProjection(sdk))
        }
        (23..28).forEach { sdk ->
            assertFalse(UltraShareScreenMirrorPolicy.supportsSystemAudioCapture(sdk))
            assertFalse(UltraShareScreenMirrorPolicy.supportsAudioPlaybackCapture(sdk))
            assertFalse(UltraShareScreenMirrorPolicy.requiresTypedMediaProjectionForegroundService(sdk))
            assertEquals(0, UltraShareScreenMirrorPolicy.mediaProjectionForegroundServiceType(sdk))
        }
        (29..36).forEach { sdk ->
            assertTrue(UltraShareScreenMirrorPolicy.supportsSystemAudioCapture(sdk))
            assertTrue(UltraShareScreenMirrorPolicy.supportsAudioPlaybackCapture(sdk))
            assertTrue(UltraShareScreenMirrorPolicy.requiresTypedMediaProjectionForegroundService(sdk))
            assertEquals(
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
                UltraShareScreenMirrorPolicy.mediaProjectionForegroundServiceType(sdk)
            )
        }
        (23..33).forEach { sdk ->
            assertFalse(UltraShareScreenMirrorPolicy.requiresMediaProjectionCallback(sdk))
        }
        (34..36).forEach { sdk ->
            assertTrue(UltraShareScreenMirrorPolicy.requiresMediaProjectionCallback(sdk))
        }
    }

    @Test fun alignedVideoSizePreservesAspectRatioAndCodecAlignment() {
        val portrait = UltraShareScreenMirrorPolicy.computeAlignedVideoSize(
            sourceWidth = 1080,
            sourceHeight = 2400,
            maxLongEdge = 1280,
            maxShortEdge = 720,
            widthAlignment = 16,
            heightAlignment = 16
        )
        assertTrue(portrait.first % 16 == 0)
        assertTrue(portrait.second % 16 == 0)
        assertTrue(portrait.second > portrait.first)
        assertTrue(portrait.second <= 1280)

        val landscape = UltraShareScreenMirrorPolicy.computeAlignedVideoSize(
            sourceWidth = 2400,
            sourceHeight = 1080,
            maxLongEdge = 1280,
            maxShortEdge = 720,
            widthAlignment = 16,
            heightAlignment = 16
        )
        assertTrue(landscape.first % 16 == 0)
        assertTrue(landscape.second % 16 == 0)
        assertTrue(landscape.first > landscape.second)
        assertTrue(landscape.first <= 1280)
    }

    @Test fun controlMessagesRoundTripAndStayIsolatedFromMeshMpmc() {
        val startMsg = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
            sessionId = sessionId,
            senderPeerId = hostPeerId,
            revision = 4L,
            streamPort = 38_747,
            streamKey = streamKey,
            config = UltraShareScreenMirrorProtocol.StreamConfig(1280, 720, 30, 2_500_000, audioEnabled = true)
        )
        val wire = UltraShareScreenMirrorProtocol.encodeControl(startMsg)
        assertTrue(UltraShareScreenMirrorProtocol.isMirrorControlPayload(wire))
        assertEquals(null, UltraShareMeshControlProtocol.decode(wire))

        val decoded = requireNotNull(UltraShareScreenMirrorProtocol.decodeControl(wire))
        assertEquals(startMsg.type, decoded.type)
        assertEquals(sessionId, decoded.sessionId)
        assertEquals(hostPeerId, decoded.senderPeerId)
        assertEquals(4L, decoded.revision)
        assertEquals(38_747, decoded.streamPort)
        assertArrayEquals(streamKey, decoded.streamKey)
        assertEquals(startMsg.config, decoded.config)

        val viewerMsg = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_VIEWER_STATE,
            sessionId = sessionId,
            senderPeerId = viewerPeerId,
            revision = 1L,
            viewerAction = UltraShareScreenMirrorProtocol.ViewerAction.REQUEST_IDR
        )
        val decodedViewer = requireNotNull(
            UltraShareScreenMirrorProtocol.decodeControl(
                UltraShareScreenMirrorProtocol.encodeControl(viewerMsg)
            )
        )
        assertEquals(UltraShareScreenMirrorProtocol.ViewerAction.REQUEST_IDR, decodedViewer.viewerAction)
    }

    @Test fun viewerCapabilityControlMessageRoundTripsWithBoundedValues() {
        val capabilities = UltraShareScreenMirrorPolicy.ViewerVideoCapabilities(
            maxLongEdge = 854,
            maxShortEdge = 480,
            maxFps = 20,
            maxBitrateBps = 1_000_000
        )
        val message = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_VIEWER_STATE,
            sessionId = sessionId,
            senderPeerId = viewerPeerId,
            revision = 2L,
            viewerAction = UltraShareScreenMirrorProtocol.ViewerAction.CAPABILITIES,
            viewerCapabilities = capabilities
        )
        val decoded = requireNotNull(
            UltraShareScreenMirrorProtocol.decodeControl(
                UltraShareScreenMirrorProtocol.encodeControl(message)
            )
        )
        assertEquals(UltraShareScreenMirrorProtocol.ViewerAction.CAPABILITIES, decoded.viewerAction)
        assertEquals(capabilities, decoded.viewerCapabilities)
    }

    @Test fun nonCapabilityViewerActionsRejectUnexpectedCapabilityPayload() {
        val invalid = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_VIEWER_STATE,
            sessionId = sessionId,
            senderPeerId = viewerPeerId,
            revision = 2L,
            viewerAction = UltraShareScreenMirrorProtocol.ViewerAction.REQUEST_IDR,
            viewerCapabilities = UltraShareScreenMirrorPolicy.ViewerVideoCapabilities.CONSERVATIVE_UNKNOWN
        )
        assertThrows(IllegalArgumentException::class.java) {
            UltraShareScreenMirrorProtocol.encodeControl(invalid)
        }
    }

    @Test fun automaticProfileNeverExceedsBaselineAndClampsToWeakViewer() {
        val profile = UltraShareScreenMirrorPolicy.resolveCaptureProfile(
            mode = UltraShareScreenMirrorPolicy.MirrorQualityMode.AUTO,
            viewerCapabilities = listOf(
                UltraShareScreenMirrorPolicy.ViewerVideoCapabilities(
                    maxLongEdge = 480,
                    maxShortEdge = 320,
                    maxFps = 12,
                    maxBitrateBps = 400_000
                )
            )
        )
        assertEquals(480, profile.maxWidth)
        assertEquals(320, profile.maxHeight)
        assertEquals(12, profile.fps)
        assertEquals(400_000, profile.bitrateBps)
    }

    @Test fun malformedControlFramesAreRejected() {
        assertNull(UltraShareScreenMirrorProtocol.decodeControl(byteArrayOf(1, 2, 3, 4)))
        val badKeyMsg = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
            sessionId = sessionId,
            senderPeerId = hostPeerId,
            revision = 1L,
            streamPort = 38_747,
            streamKey = ByteArray(8),
            config = UltraShareScreenMirrorProtocol.StreamConfig(720, 1280, 30, 2_000_000, false)
        )
        assertThrows(IllegalArgumentException::class.java) {
            UltraShareScreenMirrorProtocol.encodeControl(badKeyMsg)
        }
    }

    @Test fun mutualHandshakeAuthenticatesAuthorizedPeersAndRejectsImpostors() {
        val hostToViewerIn = PipedInputStream()
        val hostToViewerOut = PipedOutputStream(hostToViewerIn)
        val viewerToHostIn = PipedInputStream()
        val viewerToHostOut = PipedOutputStream(viewerToHostIn)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val hostFuture = executor.submit<UltraShareScreenMirrorProtocol.StreamCipherSession> {
                UltraShareScreenMirrorProtocol.performHostStreamHandshake(
                    input = viewerToHostIn,
                    output = hostToViewerOut,
                    sessionId = sessionId,
                    hostPeerId = hostPeerId,
                    streamKey = streamKey,
                    isAuthorizedViewer = { id -> id == viewerPeerId }
                ).second
            }
            val viewerFuture = executor.submit<UltraShareScreenMirrorProtocol.StreamCipherSession> {
                UltraShareScreenMirrorProtocol.performViewerStreamHandshake(
                    input = hostToViewerIn,
                    output = viewerToHostOut,
                    expectedSessionId = sessionId,
                    expectedHostPeerId = hostPeerId,
                    localViewerPeerId = viewerPeerId,
                    streamKey = streamKey
                )
            }

            val hostCipher = hostFuture.get()
            val viewerCipher = viewerFuture.get()
            hostCipher.use { h ->
                viewerCipher.use { v ->
                    val secretVideo = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x65, 0x42, 0x11, 0x7F)
                    val wireBuf = ByteArrayOutputStream()
                    h.writeFrame(
                        out = wireBuf,
                        frameType = UltraShareScreenMirrorProtocol.FrameType.VIDEO_IDR,
                        flags = 1,
                        mediaSeq = 42L,
                        timestampUs = 999_000L,
                        width = 720,
                        height = 1280,
                        rotation = 0,
                        payload = secretVideo
                    )
                    val wireBytes = wireBuf.toByteArray()
                    assertNotEquals(secretVideo.toList(), wireBytes.takeLast(secretVideo.size))

                    val received = v.readFrame(ByteArrayInputStream(wireBytes))
                    assertEquals(UltraShareScreenMirrorProtocol.FrameType.VIDEO_IDR, received.header.frameType)
                    assertEquals(42L, received.header.mediaSeq)
                    assertEquals(720, received.header.width)
                    assertEquals(1280, received.header.height)
                    assertArrayEquals(secretVideo, received.payload)

                    // Tampering with encrypted payload must fail GCM authentication.
                    val tampered = wireBytes.copyOf()
                    tampered[tampered.lastIndex] = (tampered.last().toInt() xor 0xFF).toByte()
                    assertThrows(SecurityException::class.java) {
                        v.readFrame(ByteArrayInputStream(tampered))
                    }

                    // Replaying wireBytes must fail strict monotonic wireSeq check.
                    assertThrows(SecurityException::class.java) {
                        v.readFrame(ByteArrayInputStream(wireBytes))
                    }
                }
            }
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun unauthorizedViewerIsRejectedDuringHandshake() {
        val hostToViewerIn = PipedInputStream()
        val hostToViewerOut = PipedOutputStream(hostToViewerIn)
        val viewerToHostIn = PipedInputStream()
        val viewerToHostOut = PipedOutputStream(viewerToHostIn)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val hostFuture = executor.submit<Throwable?> {
                try {
                    UltraShareScreenMirrorProtocol.performHostStreamHandshake(
                        input = viewerToHostIn,
                        output = hostToViewerOut,
                        sessionId = sessionId,
                        hostPeerId = hostPeerId,
                        streamKey = streamKey,
                        isAuthorizedViewer = { false }
                    )
                    null
                } catch (t: Throwable) {
                    t
                }
            }
            val viewerFuture = executor.submit<Throwable?> {
                try {
                    UltraShareScreenMirrorProtocol.performViewerStreamHandshake(
                        input = hostToViewerIn,
                        output = viewerToHostOut,
                        expectedSessionId = sessionId,
                        expectedHostPeerId = hostPeerId,
                        localViewerPeerId = viewerPeerId,
                        streamKey = streamKey
                    )
                    null
                } catch (t: Throwable) {
                    t
                }
            }

            assertTrue(hostFuture.get() is SecurityException)
            assertTrue(viewerFuture.get() != null)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun wrongStreamKeyIsRejectedByViewer() {
        val hostToViewerIn = PipedInputStream()
        val hostToViewerOut = PipedOutputStream(hostToViewerIn)
        val viewerToHostIn = PipedInputStream()
        val viewerToHostOut = PipedOutputStream(viewerToHostIn)

        val executor = Executors.newFixedThreadPool(2)
        try {
            val hostFuture = executor.submit<Throwable?> {
                try {
                    UltraShareScreenMirrorProtocol.performHostStreamHandshake(
                        input = viewerToHostIn,
                        output = hostToViewerOut,
                        sessionId = sessionId,
                        hostPeerId = hostPeerId,
                        streamKey = streamKey,
                        isAuthorizedViewer = { true }
                    )
                    null
                } catch (t: Throwable) {
                    t
                }
            }
            val viewerFuture = executor.submit<Throwable?> {
                try {
                    UltraShareScreenMirrorProtocol.performViewerStreamHandshake(
                        input = hostToViewerIn,
                        output = viewerToHostOut,
                        expectedSessionId = sessionId,
                        expectedHostPeerId = hostPeerId,
                        localViewerPeerId = viewerPeerId,
                        streamKey = ByteArray(32) { 0x55 }
                    )
                    null
                } catch (t: Throwable) {
                    t
                }
            }

            assertTrue(hostFuture.get() is SecurityException)
            assertTrue(viewerFuture.get() is SecurityException)
        } finally {
            executor.shutdownNow()
        }
    }

    @Test fun videoSequenceTrackerDetectsTrueVideoLossWithoutFalseDropsOnAudio() {
        val tracker = VideoStreamSequenceTracker()
        // Before IDR arrives, orphan P-frames are ignored.
        val orphan = tracker.onVideoFrame(mediaSeq = 1L, isIdr = false)
        assertFalse(orphan.shouldFeedToDecoder)
        assertFalse(orphan.shouldRequestKeyframe)

        // IDR unlocks decoding; consecutive video seqs 2, 3, 4 proceed uninterrupted.
        val idr = tracker.onVideoFrame(mediaSeq = 2L, isIdr = true)
        assertTrue(idr.shouldFeedToDecoder)
        assertFalse(tracker.awaitingIdr)

        assertTrue(tracker.onVideoFrame(mediaSeq = 3L, isIdr = false).shouldFeedToDecoder)
        assertTrue(tracker.onVideoFrame(mediaSeq = 4L, isIdr = false).shouldFeedToDecoder)

        // Real video frame 5 is lost -> frame 6 triggers awaitingIdr + keyframe request.
        val gap = tracker.onVideoFrame(mediaSeq = 6L, isIdr = false)
        assertFalse(gap.shouldFeedToDecoder)
        assertTrue(gap.shouldRequestKeyframe)
        assertTrue(gap.droppedGapDetected)
        assertTrue(tracker.awaitingIdr)

        // Subsequent P-frame 7 remains blocked until IDR 8 arrives.
        assertFalse(tracker.onVideoFrame(mediaSeq = 7L, isIdr = false).shouldFeedToDecoder)
        val recover = tracker.onVideoFrame(mediaSeq = 8L, isIdr = true)
        assertTrue(recover.shouldFeedToDecoder)
        assertFalse(tracker.awaitingIdr)
    }

    @Test
    fun streamStallWatchdogRequestsIdrAfterFirstFrameAndReconnectsAfterBoundedRetries() {
        val tracker = MirrorViewerPlaybackTracker()
        tracker.onConnectedToSource(1_000L)
        tracker.onVideoConfigReceived()
        tracker.onFirstFrameRendered(2_000L)

        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(5_499L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(5_500L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(7_999L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(8_000L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(10_500L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.RECONNECT,
            tracker.evaluateStreamStallWatchdog(13_000L)
        )
    }

    @Test
    fun streamStallWatchdogResetsAfterVideoProgressResumes() {
        val tracker = MirrorViewerPlaybackTracker()
        tracker.onConnectedToSource(1_000L)
        tracker.onFirstFrameRendered(2_000L)

        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(5_500L)
        )
        tracker.onVideoFrameReceived(6_000L)
        tracker.onVideoOutputProgress(6_000L)

        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(9_499L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(9_500L)
        )
    }

    @Test
    fun protectedScreenPauseDoesNotTriggerFalseStallReconnect() {
        val tracker = MirrorViewerPlaybackTracker()
        tracker.onConnectedToSource(1_000L)
        tracker.onFirstFrameRendered(2_000L)
        tracker.onProtectedScreenStateChanged(active = true, nowMs = 3_000L)

        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(30_000L)
        )

        tracker.onProtectedScreenStateChanged(active = false, nowMs = 31_000L)
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(34_499L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(34_500L)
        )
    }

    @Test
    fun streamStallWatchdogDetectsDecoderOutputFreezeEvenWhenPacketsContinue() {
        val tracker = MirrorViewerPlaybackTracker()
        tracker.onConnectedToSource(1_000L)
        tracker.onFirstFrameRendered(2_000L)

        // Incoming video packets continue, but the decoder produces no output.
        tracker.onVideoFrameReceived(5_000L)
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(5_500L)
        )
        tracker.onVideoFrameReceived(6_000L)
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(8_000L)
        )
        tracker.onVideoFrameReceived(8_000L)
        tracker.onVideoOutputProgress(8_100L)
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(11_499L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateStreamStallWatchdog(11_500L)
        )
    }

    @Test
    fun streamStallWatchdogDoesNotTriggerBeforeFirstRenderedFrameOrAfterDecoderFailure() {
        val tracker = MirrorViewerPlaybackTracker()
        tracker.onConnectedToSource(1_000L)
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(30_000L)
        )
        tracker.onFirstFrameRendered(2_000L)
        tracker.onDecoderFailure("decoder failed")
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateStreamStallWatchdog(30_000L)
        )
    }

    @Test fun avcCodecSpecificDataSplitsAnnexBSequenceParameterAndPictureParameterSets() {
        val sps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e)
        val pps = byteArrayOf(0, 0, 1, 0x68, 0xce.toByte(), 0x06)
        val combined = sps + pps

        val split = splitAvcCodecSpecificData(combined)

        assertTrue(split != null)
        assertArrayEquals(sps, split!!.sps)
        assertArrayEquals(pps, split.pps)
    }

    @Test fun avcCodecSpecificDataRejectsPayloadWithoutBothParameterSets() {
        val spsOnly = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x1e)
        assertNull(splitAvcCodecSpecificData(spsOnly))
    }

    @Test fun decoderInputFeederHandlesUnavailableBufferWithoutQueueBuildup() {
        val tracker = VideoStreamSequenceTracker().apply { awaitingIdr = false }
        var keyframeRequests = 0
        var drops = 0
        var drainCalls = 0
        val adapter = object : VideoCodecBufferAdapter {
            override fun dequeueInputBuffer(timeoutUs: Long): Int = -1
            override fun getInputBuffer(index: Int) = null
            override fun queueInputBuffer(index: Int, offset: Int, size: Int, ptsUs: Long, flags: Int) {
                throw AssertionError("Must not queue when no input buffer was acquired")
            }
            override fun drainOutputs(renderToSurface: Boolean) {
                drainCalls++
            }
        }

        val result = VideoDecoderBufferFeeder.feedFrame(
            adapter = adapter,
            bytes = byteArrayOf(0, 0, 0, 1, 0x41, 0x10),
            ptsUs = 1_000L,
            isIdr = false,
            renderToSurface = true,
            sequenceTracker = tracker,
            onRequestKeyframe = { keyframeRequests++ },
            onFrameDropped = { drops++ }
        )

        assertEquals(VideoInputFeedResult.DROPPED_NO_INPUT_BUFFER, result)
        assertEquals(1, keyframeRequests)
        assertEquals(1, drops)
        assertTrue(drainCalls >= 2)
        assertTrue(tracker.awaitingIdr)
        // Follow-up delta frame must be skipped until IDR arrives.
        assertFalse(tracker.onVideoFrame(mediaSeq = 10L, isIdr = false).shouldFeedToDecoder)
    }

    @Test fun decoderInputFeederNeverTruncatesOversizedFrameAndRecoversCleanly() {
        val tracker = VideoStreamSequenceTracker().apply { awaitingIdr = false }
        var keyframeRequests = 0
        var drops = 0
        val smallBuffer = java.nio.ByteBuffer.allocate(8)
        var queuedSize = -1
        var queuedIndex = -1
        val adapter = object : VideoCodecBufferAdapter {
            override fun dequeueInputBuffer(timeoutUs: Long): Int = 3
            override fun getInputBuffer(index: Int) = smallBuffer
            override fun queueInputBuffer(index: Int, offset: Int, size: Int, ptsUs: Long, flags: Int) {
                queuedIndex = index
                queuedSize = size
            }
            override fun drainOutputs(renderToSurface: Boolean) = Unit
        }

        val oversized = ByteArray(32) { 0x5A }
        val result = VideoDecoderBufferFeeder.feedFrame(
            adapter = adapter,
            bytes = oversized,
            ptsUs = 2_000L,
            isIdr = false,
            renderToSurface = true,
            sequenceTracker = tracker,
            onRequestKeyframe = { keyframeRequests++ },
            onFrameDropped = { drops++ }
        )

        assertEquals(VideoInputFeedResult.REJECTED_OVERSIZED_OR_EMPTY_FRAME, result)
        // Returned the dequeued slot empty (size 0) without writing truncated frame bytes.
        assertEquals(3, queuedIndex)
        assertEquals(0, queuedSize)
        assertEquals(0, smallBuffer.position())
        assertEquals(1, keyframeRequests)
        assertEquals(1, drops)
        assertTrue(tracker.awaitingIdr)

        // When a sufficiently sized buffer arrives for IDR, the full frame is queued.
        val largeBuffer = java.nio.ByteBuffer.allocate(64)
        var queuedFlags = -1
        val okAdapter = object : VideoCodecBufferAdapter {
            override fun dequeueInputBuffer(timeoutUs: Long): Int = 4
            override fun getInputBuffer(index: Int) = largeBuffer
            override fun queueInputBuffer(index: Int, offset: Int, size: Int, ptsUs: Long, flags: Int) {
                queuedIndex = index
                queuedSize = size
                queuedFlags = flags
            }
            override fun drainOutputs(renderToSurface: Boolean) = Unit
        }
        val idrPayload = ByteArray(24) { 0x65 }
        val fed = VideoDecoderBufferFeeder.feedFrame(
            adapter = okAdapter,
            bytes = idrPayload,
            ptsUs = 3_000L,
            isIdr = true,
            renderToSurface = true,
            sequenceTracker = tracker,
            onRequestKeyframe = { keyframeRequests++ }
        )
        assertEquals(VideoInputFeedResult.FED, fed)
        assertEquals(4, queuedIndex)
        assertEquals(24, queuedSize)
        // IDR is carried in the H.264 payload; decoder input uses no KEY_FRAME flag.
        assertEquals(0, queuedFlags)
    }

    @Test fun automaticMirrorQualityStartsAtConservativeBaseline() {
        val profile = UltraShareScreenMirrorPolicy.resolveCaptureProfile(
            mode = UltraShareScreenMirrorPolicy.MirrorQualityMode.AUTO
        )
        assertEquals(640, profile.maxWidth)
        assertEquals(360, profile.maxHeight)
        assertEquals(15, profile.fps)
        assertEquals(600_000, profile.bitrateBps)
    }

    @Test fun manualMirrorQualityIsClampedToWeakestViewer() {
        val profile = UltraShareScreenMirrorPolicy.resolveCaptureProfile(
            mode = UltraShareScreenMirrorPolicy.MirrorQualityMode.MANUAL,
            preset = UltraShareScreenMirrorPolicy.MirrorQualityPreset.ULTRA,
            viewerCapabilities = listOf(
                UltraShareScreenMirrorPolicy.ViewerVideoCapabilities(
                    maxLongEdge = 854,
                    maxShortEdge = 480,
                    maxFps = 20,
                    maxBitrateBps = 1_000_000
                ),
                UltraShareScreenMirrorPolicy.ViewerVideoCapabilities(
                    maxLongEdge = 1280,
                    maxShortEdge = 720,
                    maxFps = 30,
                    maxBitrateBps = 2_000_000
                )
            )
        )
        assertEquals(854, profile.maxWidth)
        assertEquals(480, profile.maxHeight)
        assertEquals(20, profile.fps)
        assertEquals(1_000_000, profile.bitrateBps)
    }

    @Test fun unknownLegacyViewerNeverUnlocksHighQualityInManualMode() {
        val profile = UltraShareScreenMirrorPolicy.resolveCaptureProfile(
            mode = UltraShareScreenMirrorPolicy.MirrorQualityMode.MANUAL,
            preset = UltraShareScreenMirrorPolicy.MirrorQualityPreset.HIGH
        )
        assertEquals(640, profile.maxWidth)
        assertEquals(360, profile.maxHeight)
        assertEquals(15, profile.fps)
        assertEquals(600_000, profile.bitrateBps)
    }

    @Test fun encoderSelectionNeverInflatesAdvertisedFpsOrBitrate() {
        val profile = UltraShareScreenMirrorPolicy.CaptureProfile(
            maxWidth = 1280,
            maxHeight = 720,
            fps = 30,
            bitrateBps = 2_500_000
        )
        val constrained = H264CodecDescriptor(
            name = "OMX.vendor.constrained.avc",
            isSoftwareOnly = false,
            supportsSurfaceColorFormat = true,
            widthAlignment = 16,
            heightAlignment = 16,
            maxSupportedFps = 10,
            maxSupportedBitrateBps = 250_000,
            supportsSizeAndRate = { _, _, fps -> fps <= 10 }
        )
        val candidate = selectH264EncoderCandidates(
            descriptors = listOf(constrained),
            sourceWidth = 720,
            sourceHeight = 1280,
            baseProfile = profile
        ).first()
        assertEquals(10, candidate.fps)
        assertEquals(250_000, candidate.bitrateBps)
    }

    @Test fun encoderSelectionSkipsIncompatibleHardwareAndFallsBackOnFailure() {
        val profile = UltraShareScreenMirrorPolicy.CaptureProfile(
            maxWidth = 1280,
            maxHeight = 720,
            fps = 30,
            bitrateBps = 2_500_000
        )
        val incompatibleHw = H264CodecDescriptor(
            name = "OMX.vendor.bad.avc",
            isSoftwareOnly = false,
            supportsSurfaceColorFormat = true,
            widthAlignment = 16,
            heightAlignment = 16,
            maxSupportedFps = 15,
            maxSupportedBitrateBps = 1_000_000,
            supportsSizeAndRate = { _, _, _ -> false }
        )
        val secondaryHw = H264CodecDescriptor(
            name = "OMX.vendor.good.avc",
            isSoftwareOnly = false,
            supportsSurfaceColorFormat = true,
            widthAlignment = 16,
            heightAlignment = 16,
            maxSupportedFps = 30,
            maxSupportedBitrateBps = 4_000_000,
            supportsSizeAndRate = { w, h, fps -> w <= 1280 && h <= 1280 && fps <= 30 }
        )
        val softwareFallback = H264CodecDescriptor(
            name = "c2.android.avc.encoder",
            isSoftwareOnly = true,
            supportsSurfaceColorFormat = true,
            widthAlignment = 2,
            heightAlignment = 2,
            maxSupportedFps = 30,
            maxSupportedBitrateBps = 2_000_000,
            supportsSizeAndRate = { _, _, _ -> true }
        )

        val candidates = selectH264EncoderCandidates(
            descriptors = listOf(incompatibleHw, secondaryHw, softwareFallback),
            sourceWidth = 1080,
            sourceHeight = 2400,
            baseProfile = profile
        )
        // Incompatible hardware must be excluded; secondary hardware precedes software fallback.
        assertEquals(listOf("OMX.vendor.good.avc", "c2.android.avc.encoder"), candidates.map { it.codecName })

        // If secondary hardware fails configure(), configureFirstWorkingH264Encoder falls back to software.
        val attempted = mutableListOf<String?>()
        val (chosen, token) = configureFirstWorkingH264Encoder(candidates) { candidate ->
            attempted += candidate.codecName
            if (candidate.codecName == "OMX.vendor.good.avc") {
                throw IllegalStateException("Simulated configure failure")
            }
            "configured:${candidate.codecName}"
        }
        assertEquals(listOf("OMX.vendor.good.avc", "c2.android.avc.encoder"), attempted)
        assertEquals("c2.android.avc.encoder", chosen.codecName)
        assertTrue(chosen.isSoftwareFallback)
        assertEquals("configured:c2.android.avc.encoder", token)

        // When every candidate fails, an IllegalStateException is surfaced cleanly after trying all candidates.
        val allFailedAttempted = mutableListOf<String?>()
        val failure = runCatching {
            configureFirstWorkingH264Encoder(candidates) { candidate ->
                allFailedAttempted += candidate.codecName
                throw IllegalStateException("Simulated failure for ${candidate.codecName}")
            }
        }.exceptionOrNull()
        assertTrue(failure is IllegalStateException)
        assertEquals(listOf("OMX.vendor.good.avc", "c2.android.avc.encoder"), allFailedAttempted)
    }

    @Test
    fun mirrorOffersFromNonAuthorityAreIgnored() {
        val unauthorizedStart = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
            sessionId = sessionId,
            senderPeerId = viewerPeerId,
            revision = 1L,
            streamPort = UltraShareScreenMirrorPolicy.DEFAULT_STREAM_PORT,
            streamKey = streamKey,
            config = UltraShareScreenMirrorProtocol.StreamConfig(720, 1280, 30, 1_500_000, false)
        )
        val offer = applyIncomingMirrorControlMessage(
            currentOffer = null,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Untrusted peer",
            message = unauthorizedStart,
            terminatedSessionRevisions = mutableMapOf()
        )
        assertNull(offer)
    }

    @Test fun staleMirrorStopNeverClearsNewerSessionOnSameHost() {
        val oldSessionId = "11111111111111111111111111111111"
        val newSessionId = "22222222222222222222222222222222"
        val cfg = UltraShareScreenMirrorProtocol.StreamConfig(720, 1280, 30, 2_500_000, true)
        val terminated = mutableMapOf<String, Long>()

        // Start session 1, then start session 2 on the same hostAddress.
        val startOld = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
            sessionId = oldSessionId,
            senderPeerId = hostPeerId,
            revision = 1L,
            streamPort = 38_747,
            streamKey = streamKey,
            config = cfg
        )
        val startNew = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
            sessionId = newSessionId,
            senderPeerId = hostPeerId,
            revision = 1L,
            streamPort = 38_747,
            streamKey = streamKey,
            config = cfg
        )
        var offer = applyIncomingMirrorControlMessage(
            currentOffer = null,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = startOld,
            terminatedSessionRevisions = terminated
        )
        offer = applyIncomingMirrorControlMessage(
            currentOffer = offer,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = startNew,
            terminatedSessionRevisions = terminated
        )
        assertEquals(newSessionId, offer?.sessionId)

        // Late MIRROR_STOP from oldSessionId on the exact same hostAddress must NOT clear newSessionId.
        val staleStopOldSession = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_STOP,
            sessionId = oldSessionId,
            senderPeerId = hostPeerId,
            revision = 2L
        )
        offer = applyIncomingMirrorControlMessage(
            currentOffer = offer,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = staleStopOldSession,
            terminatedSessionRevisions = terminated
        )
        assertEquals(newSessionId, offer?.sessionId)

        // Update newSessionId to revision 3; stale MIRROR_STOP with revision 2 for newSessionId must be ignored.
        val updateNew = startNew.copy(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_UPDATE,
            revision = 3L
        )
        offer = applyIncomingMirrorControlMessage(
            currentOffer = offer,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = updateNew,
            terminatedSessionRevisions = terminated
        )
        assertEquals(3L, offer?.revision)

        val staleStopLowerRev = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_STOP,
            sessionId = newSessionId,
            senderPeerId = hostPeerId,
            revision = 2L
        )
        offer = applyIncomingMirrorControlMessage(
            currentOffer = offer,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = staleStopLowerRev,
            terminatedSessionRevisions = terminated
        )
        assertEquals(newSessionId, offer?.sessionId)

        // Valid MIRROR_STOP for newSessionId with revision >= 3 stops it cleanly.
        val validStop = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_STOP,
            sessionId = newSessionId,
            senderPeerId = hostPeerId,
            revision = 4L
        )
        offer = applyIncomingMirrorControlMessage(
            currentOffer = offer,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = validStop,
            terminatedSessionRevisions = terminated
        )
        assertEquals(null, offer)

        // Replayed/late MIRROR_START for stopped oldSessionId at revision <= 2 must stay ignored.
        val replayOld = applyIncomingMirrorControlMessage(
            currentOffer = offer,
            hostAddress = "192.168.43.1",
            authorityId = hostPeerId,
            hostDisplayName = "Host",
            message = startOld,
            terminatedSessionRevisions = terminated
        )
        assertEquals(null, replayOld)
    }

    @Test
    fun audioModesRespectAndroidVersionAndMutuallyExclusivePolicy() {
        // Android 6-9 (API 23-28): only NONE and MICROPHONE are available.
        (23..28).forEach { sdk ->
            val modes = UltraShareScreenMirrorPolicy.availableAudioModes(sdk)
            assertEquals(
                listOf(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE
                ),
                modes
            )
            assertFalse(UltraShareScreenMirrorPolicy.supportsAudioPlaybackCapture(sdk))
            assertTrue(UltraShareScreenMirrorPolicy.supportsMicrophoneCapture(sdk))
            // Requesting internal audio on API 23-28 safely falls back to NONE (video-only).
            assertEquals(
                UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
                UltraShareScreenMirrorPolicy.resolveEffectiveAudioMode(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO,
                    sdkInt = sdk,
                    hasRecordAudioPermission = true
                )
            )
            // Microphone requires RECORD_AUDIO permission; denial falls back to NONE without breaking video.
            assertEquals(
                UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
                UltraShareScreenMirrorPolicy.resolveEffectiveAudioMode(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE,
                    sdkInt = sdk,
                    hasRecordAudioPermission = false
                )
            )
            assertEquals(
                UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE,
                UltraShareScreenMirrorPolicy.resolveEffectiveAudioMode(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE,
                    sdkInt = sdk,
                    hasRecordAudioPermission = true
                )
            )
        }

        // Android 10-16 (API 29-36): NONE, INTERNAL_AUDIO, MICROPHONE are mutually exclusive choices.
        (29..36).forEach { sdk ->
            val modes = UltraShareScreenMirrorPolicy.availableAudioModes(sdk)
            assertEquals(
                listOf(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO,
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE
                ),
                modes
            )
            assertEquals(
                UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO,
                UltraShareScreenMirrorPolicy.resolveEffectiveAudioMode(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO,
                    sdkInt = sdk,
                    hasRecordAudioPermission = true
                )
            )
            assertEquals(
                UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE,
                UltraShareScreenMirrorPolicy.resolveEffectiveAudioMode(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE,
                    sdkInt = sdk,
                    hasRecordAudioPermission = true
                )
            )
            assertEquals(
                UltraShareScreenMirrorPolicy.MirrorAudioMode.NONE,
                UltraShareScreenMirrorPolicy.resolveEffectiveAudioMode(
                    UltraShareScreenMirrorPolicy.MirrorAudioMode.INTERNAL_AUDIO,
                    sdkInt = sdk,
                    hasRecordAudioPermission = false
                )
            )
        }
    }

    @Test
    fun audioSpecificConfigAndMicrophoneSelectionHandleSampleRatesAndChannels() {
        // 48kHz stereo AAC-LC ASC: 0x11, 0x90
        assertEquals(48_000 to 2, parseAudioSpecificConfig(byteArrayOf(0x11, 0x90.toByte())))
        // 44.1kHz mono AAC-LC ASC: objectType=2 (00010), freqIdx=4 (0100), ch=1 (0001) => 0x12, 0x08
        assertEquals(44_100 to 1, parseAudioSpecificConfig(byteArrayOf(0x12, 0x08)))
        // 16kHz mono AAC-LC ASC: freqIdx=8 (1000), ch=1 => 0x14, 0x08
        assertEquals(16_000 to 1, parseAudioSpecificConfig(byteArrayOf(0x14, 0x08)))

        val candidates = listOf(
            MicrophoneAudioConfig(48_000, 12, 2, 8192),
            MicrophoneAudioConfig(44_100, 16, 1, 4096),
            MicrophoneAudioConfig(16_000, 16, 1, 2048)
        )
        val selected = selectMicrophoneAudioConfiguration(
            candidates = candidates,
            probeMinBuffer = { sampleRate, _ -> if (sampleRate == 48_000) -1 else 2048 },
            tryOpen = { config, bufBytes ->
                if (config.sampleRate == 44_100 && config.channelCount == 1) "mic-$bufBytes" else null
            }
        )
        assertEquals(MicrophoneAudioConfig(44_100, 16, 1, 4096) to "mic-4096", selected)
        assertEquals(
            null,
            selectMicrophoneAudioConfiguration<String>(
                candidates = candidates,
                probeMinBuffer = { _, _ -> 2048 },
                tryOpen = { _, _ -> null }
            )
        )

        // Control message preserves MirrorAudioMode across encode/decode
        val msg = UltraShareScreenMirrorProtocol.ControlMessage(
            type = UltraShareScreenMirrorProtocol.ControlType.MIRROR_START,
            sessionId = "11111111111111111111111111111111",
            senderPeerId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            revision = 1L,
            streamPort = 39000,
            streamKey = ByteArray(32) { it.toByte() },
            config = UltraShareScreenMirrorProtocol.StreamConfig(
                width = 1280,
                height = 720,
                fps = 30,
                bitrateBps = 4_000_000,
                audioEnabled = true,
                audioMode = UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE
            )
        )
        val decoded = UltraShareScreenMirrorProtocol.decodeControl(
            UltraShareScreenMirrorProtocol.encodeControl(msg)
        )
        assertEquals(UltraShareScreenMirrorPolicy.MirrorAudioMode.MICROPHONE, decoded?.config?.audioMode)
        assertTrue(decoded?.config?.audioEnabled == true)
    }

    @Test
    fun firstFrameTrackerDoesNotMarkStreamingBeforeSurfaceRenderAndRunsBoundedWatchdog() {
        val tracker = MirrorViewerPlaybackTracker(MirrorViewerStage.OFFER_ACCEPTED)
        assertEquals(MirrorViewerStage.OFFER_ACCEPTED, tracker.stage)
        assertFalse(tracker.firstFrameRendered)

        tracker.onConnectedToSource(nowMs = 1_000L)
        assertEquals(MirrorViewerStage.CONNECTED_TO_SOURCE, tracker.stage)
        assertFalse(tracker.firstFrameRendered)

        tracker.onVideoConfigReceived()
        assertEquals(MirrorViewerStage.VIDEO_CONFIG_RECEIVED, tracker.stage)
        assertFalse(tracker.firstFrameRendered)

        tracker.onVideoFrameReceived()
        assertEquals(MirrorViewerStage.FRAME_RECEIVED, tracker.stage)
        assertFalse(tracker.firstFrameRendered)

        tracker.onFrameDecoded(renderedToSurface = true)
        assertEquals(MirrorViewerStage.FRAME_DECODED, tracker.stage)
        assertFalse(tracker.firstFrameRendered)

        // Watchdog should trigger bounded keyframe retries while awaiting first frame.
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateFirstFrameWatchdog(nowMs = 2_000L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateFirstFrameWatchdog(nowMs = 3_600L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
            tracker.evaluateFirstFrameWatchdog(nowMs = 6_200L)
        )

        // Only OnFrameRenderedListener confirmation advances to FIRST_FRAME_RENDERED.
        assertTrue(tracker.onFirstFrameRendered())
        assertEquals(MirrorViewerStage.FIRST_FRAME_RENDERED, tracker.stage)
        assertTrue(tracker.firstFrameRendered)

        // After first frame rendered, watchdog does nothing.
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            tracker.evaluateFirstFrameWatchdog(nowMs = 20_000L)
        )

        // Surface/decoder reset drops back from FIRST_FRAME_RENDERED until new frame renders,
        // preserving VIDEO_CONFIG_RECEIVED when SPS/PPS was already received, and bounded timeout
        // fires if no rendered frame arrives within FIRST_FRAME_TOTAL_TIMEOUT_MS.
        tracker.onSurfaceOrDecoderReset(nowMs = 30_000L)
        assertFalse(tracker.firstFrameRendered)
        assertEquals(MirrorViewerStage.VIDEO_CONFIG_RECEIVED, tracker.stage)
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.TIMED_OUT,
            tracker.evaluateFirstFrameWatchdog(nowMs = 45_500L)
        )

        // When no VIDEO_CONFIG has arrived yet, surface reset returns to CONNECTED_TO_SOURCE.
        val noConfigTracker = MirrorViewerPlaybackTracker(MirrorViewerStage.OFFER_ACCEPTED).apply {
            onConnectedToSource(nowMs = 1_000L)
            onVideoFrameReceived()
            onFirstFrameRendered()
            onSurfaceOrDecoderReset(nowMs = 5_000L)
        }
        assertFalse(noConfigTracker.firstFrameRendered)
        assertEquals(MirrorViewerStage.CONNECTED_TO_SOURCE, noConfigTracker.stage)

        // A slow legacy device gets five keyframe recovery attempts over a 15-second window.
        val slowDeviceTracker = MirrorViewerPlaybackTracker(MirrorViewerStage.OFFER_ACCEPTED).apply {
            onConnectedToSource(nowMs = 1_000L)
        }
        listOf(3_600L, 6_200L, 8_800L, 11_400L, 14_000L).forEach { retryAt ->
            assertEquals(
                MirrorViewerPlaybackTracker.WatchdogAction.REQUEST_KEYFRAME,
                slowDeviceTracker.evaluateFirstFrameWatchdog(nowMs = retryAt)
            )
        }
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.NONE,
            slowDeviceTracker.evaluateFirstFrameWatchdog(nowMs = 15_999L)
        )
        assertEquals(
            MirrorViewerPlaybackTracker.WatchdogAction.TIMED_OUT,
            slowDeviceTracker.evaluateFirstFrameWatchdog(nowMs = 16_000L)
        )
    }
}
