package com.malekplay.network

import android.net.Uri
import java.io.File
import java.net.NetworkInterface
import java.net.ServerSocket
import java.security.MessageDigest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
class UltraShareBatchEndToEndTest {
    @Test
    fun defaultReceiveDirectoryIsNamedMalekPlayer() {
        val directory = UltraShareCore.defaultReceiveDirectory(RuntimeEnvironment.getApplication())
        assertEquals("MalekPlayer", directory.name)
    }

    @Test
    fun approvedKotlinSenderTransfersAndPublishesMultipleMediaFilesOverTcp() = runBlocking {
        val host = NetworkInterface.getNetworkInterfaces().toList()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: error("No private IPv4 interface available for the Kotlin batch integration test.")

        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        val controlPort = freePort()
        val receivedDirectory = kotlin.io.path.createTempDirectory("ultrashare-kotlin-e2e").toFile()
        val sourceDirectory = kotlin.io.path.createTempDirectory("ultrashare-kotlin-source").toFile()
        val receiverResult = CompletableDeferred<UltraShareBatchTransport.BatchOutcome>()
        val controlReady = CompletableDeferred<Unit>()
        val dataReady = CompletableDeferred<Int>()
        val secret = "123456789"
        val receiver = launch(Dispatchers.IO) {
            UltraShareBatchTransport.serveMany(
                port = 0, pairingSecret = secret, destinationDirectory = receivedDirectory,
                onListening = { if (!dataReady.isCompleted) dataReady.complete(it) },
                onBatchFinished = { _, result -> if (!receiverResult.isCompleted) receiverResult.complete(result) },
                allowLoopbackForTest = true
            )
        }
        val control = launch(Dispatchers.IO) {
            UltraShareControlChannel.serveOnce(
                pairingSecret = secret, port = controlPort,
                onListening = { if (!controlReady.isCompleted) controlReady.complete(Unit) },
                onRequest = { UltraShareControlChannel.Decision.ACCEPTED },
                allowLoopbackForTest = true
            )
        }
        try {
            withTimeout(5000) { dataReady.await(); controlReady.await() }
            val dataPort = dataReady.await()
            assertEquals(UltraShareControlChannel.Decision.ACCEPTED,
                UltraShareControlChannel.request(host, secret, "Kotlin E2E sender", controlPort))

            val mp4Bytes = ByteArray(1_350_000) { index -> (index * 31).toByte() }
            byteArrayOf(0, 0, 0, 24).copyInto(mp4Bytes, 0)
            "ftypisom".toByteArray().copyInto(mp4Bytes, 4)
            val secondMp4 = ByteArray(740_000) { index -> (index * 17).toByte() }
            byteArrayOf(0, 0, 0, 24).copyInto(secondMp4, 0)
            "ftypmp42".toByteArray().copyInto(secondMp4, 4)
            val firstSource = File(sourceDirectory, "first.mp4").apply { writeBytes(mp4Bytes) }
            val duplicateDirectory = File(sourceDirectory, "duplicate-source").apply { mkdirs() }
            val duplicateSource = File(duplicateDirectory, "first.mp4").apply { writeBytes(mp4Bytes) }
            val secondSource = File(sourceDirectory, "second.mp4").apply { writeBytes(secondMp4) }
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val sent = UltraShareBatchTransport.sendBatch(
                resolver = resolver,
                sources = listOf(
                    UltraShareBatchTransport.Source(Uri.fromFile(firstSource), "first.mp4", "video/mp4", firstSource.length()),
                    UltraShareBatchTransport.Source(Uri.fromFile(duplicateSource), "first.mp4", "video/mp4", duplicateSource.length()),
                    UltraShareBatchTransport.Source(Uri.fromFile(secondSource), "second.mp4", "video/mp4", secondSource.length())
                ),
                host = host, port = dataPort, pairingSecret = secret
            )
            val received = withTimeout(20_000) { receiverResult.await() }
            assertEquals(3, sent.files.size)
            assertTrue(sent.files.all { it.status == UltraShareBatchProtocol.FileStatus.COMPLETED })
            assertEquals(3, received.files.size)
            assertTrue(received.files.all { it.status == UltraShareBatchProtocol.FileStatus.COMPLETED })
            for ((name, expected) in listOf(
                "first.mp4" to mp4Bytes,
                "first (1).mp4" to mp4Bytes,
                "second.mp4" to secondMp4
            )) {
                val actual = File(receivedDirectory, name)
                assertTrue("Missing published file: $name", actual.isFile)
                assertArrayEquals(expected, actual.readBytes())
                assertArrayEquals(
                    MessageDigest.getInstance("SHA-256").digest(expected),
                    MessageDigest.getInstance("SHA-256").digest(actual.readBytes())
                )
            }
        } finally {
            UltraShareControlChannel.closeSession(host)
            control.cancelAndJoin()
            receiver.cancelAndJoin()
            sourceDirectory.deleteRecursively()
            receivedDirectory.deleteRecursively()
        }
    }
    @Test
    fun largeFileStreamsAcrossManyEncryptedChunksAndPreservesSha256() = runBlocking {
        val host = NetworkInterface.getNetworkInterfaces().toList()
            .asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: error("No private IPv4 interface available for the large-file transfer test.")
        fun freePort(): Int = ServerSocket(0).use { it.localPort }

        val root = kotlin.io.path.createTempDirectory("ultrashare-large-file").toFile()
        val source = File(root, "large-stream.mp4")
        val receivedDirectory = File(root, "received").apply { mkdirs() }
        val controlPort = freePort()
        val dataReady = CompletableDeferred<Int>()
        val controlReady = CompletableDeferred<Unit>()
        val receiverResult = CompletableDeferred<UltraShareBatchTransport.BatchOutcome>()
        val secret = "731905284"
        val expectedDigest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        java.io.FileOutputStream(source).use { output ->
            val header = byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()
            output.write(header)
            expectedDigest.update(header)
            var written = header.size
            val totalBytes = 24 * 1024 * 1024
            while (written < totalBytes) {
                val count = minOf(buffer.size, totalBytes - written)
                for (index in 0 until count) buffer[index] = ((written + index) * 31).toByte()
                output.write(buffer, 0, count)
                expectedDigest.update(buffer, 0, count)
                written += count
            }
        }
        val expectedHash = expectedDigest.digest()

        val receiver = launch(Dispatchers.IO) {
            UltraShareBatchTransport.serveMany(
                port = 0, pairingSecret = secret, destinationDirectory = receivedDirectory,
                onListening = { if (!dataReady.isCompleted) dataReady.complete(it) },
                onBatchFinished = { _, result -> if (!receiverResult.isCompleted) receiverResult.complete(result) },
                allowLoopbackForTest = true
            )
        }
        val control = launch(Dispatchers.IO) {
            UltraShareControlChannel.serveOnce(
                pairingSecret = secret, port = controlPort,
                onListening = { if (!controlReady.isCompleted) controlReady.complete(Unit) },
                onRequest = { UltraShareControlChannel.Decision.ACCEPTED },
                allowLoopbackForTest = true
            )
        }
        try {
            withTimeout(5_000) { dataReady.await(); controlReady.await() }
            assertEquals(
                UltraShareControlChannel.Decision.ACCEPTED,
                UltraShareControlChannel.request(host, secret, "Large-file regression", controlPort)
            )
            val sent = UltraShareBatchTransport.sendBatch(
                resolver = RuntimeEnvironment.getApplication().contentResolver,
                sources = listOf(
                    UltraShareBatchTransport.Source(
                        Uri.fromFile(source), source.name, "video/mp4", source.length()
                    )
                ),
                host = host, port = dataReady.await(), pairingSecret = secret
            )
            val received = withTimeout(90_000) { receiverResult.await() }
            assertEquals(UltraShareBatchProtocol.FileStatus.COMPLETED, sent.files.single().status)
            assertEquals(UltraShareBatchProtocol.FileStatus.COMPLETED, received.files.single().status)
            val published = File(receivedDirectory, source.name)
            assertTrue("The large file was not published.", published.isFile)
            assertEquals(source.length(), published.length())
            val actualDigest = MessageDigest.getInstance("SHA-256")
            File(published.path).inputStream().use { input ->
                val verifyBuffer = ByteArray(1024 * 1024)
                while (true) {
                    val count = input.read(verifyBuffer)
                    if (count < 0) break
                    actualDigest.update(verifyBuffer, 0, count)
                }
            }
            assertArrayEquals(expectedHash, actualDigest.digest())
        } finally {
            UltraShareControlChannel.closeSession(host)
            control.cancelAndJoin()
            receiver.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    @Test
    fun slowMediaStorePublicationDoesNotBlockTheNextQueuedReceiveSocket() = runBlocking {
        val host = NetworkInterface.getNetworkInterfaces().toList()
            .asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: error("No private IPv4 interface available for the receive queue test.")
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        val secret = "765432109"
        val controlPort = freePort()
        val sourceDirectory = kotlin.io.path.createTempDirectory("ultrashare-queue-source").toFile()
        val receivedDirectory = kotlin.io.path.createTempDirectory("ultrashare-queue-received").toFile()
        val dataReady = CompletableDeferred<Int>()
        val controlReady = CompletableDeferred<Unit>()
        val publicationStarted = CompletableDeferred<Unit>()
        val releasePublication = CompletableDeferred<Unit>()
        val publicationCount = java.util.concurrent.atomic.AtomicInteger(0)
        val receiver = launch(Dispatchers.IO) {
            UltraShareBatchTransport.serveMany(
                port = 0,
                pairingSecret = secret,
                destinationDirectory = receivedDirectory,
                maxPeers = 1,
                onListening = { if (!dataReady.isCompleted) dataReady.complete(it) },
                onBatchFinished = { _, _ ->
                    if (publicationCount.incrementAndGet() == 1) {
                        publicationStarted.complete(Unit)
                        releasePublication.await()
                    }
                },
                allowLoopbackForTest = true
            )
        }
        val control = launch(Dispatchers.IO) {
            UltraShareControlChannel.serveOnce(
                pairingSecret = secret,
                port = controlPort,
                onListening = { if (!controlReady.isCompleted) controlReady.complete(Unit) },
                onRequest = { UltraShareControlChannel.Decision.ACCEPTED },
                allowLoopbackForTest = true
            )
        }
        try {
            withTimeout(5_000) { dataReady.await(); controlReady.await() }
            assertEquals(
                UltraShareControlChannel.Decision.ACCEPTED,
                UltraShareControlChannel.request(host, secret, "Queue concurrency test", controlPort)
            )
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            suspend fun send(name: String, seed: Int) {
                val payload = ByteArray(256 * 1024 + seed) { ((it * 31 + seed) and 0xff).toByte() }.also {
                    byteArrayOf(0, 0, 0, 24).copyInto(it, 0)
                    "ftypisom".toByteArray().copyInto(it, 4)
                }
                val file = File(sourceDirectory, name).apply { writeBytes(payload) }
                val outcome = UltraShareBatchTransport.sendBatch(
                    resolver = resolver,
                    sources = listOf(UltraShareBatchTransport.Source(
                        Uri.fromFile(file), name, "video/mp4", file.length()
                    )),
                    host = host,
                    port = dataReady.await(),
                    pairingSecret = secret
                )
                assertEquals(UltraShareBatchProtocol.FileStatus.COMPLETED, outcome.files.single().status)
            }
            send("queued-first.mp4", 1)
            withTimeout(5_000) { publicationStarted.await() }
            // The first publication deliberately remains blocked. With a single receive
            // permit, the next batch must still be accepted instead of being refused.
            withTimeout(15_000) { send("queued-second.mp4", 2) }
            assertTrue(File(receivedDirectory, "queued-first.mp4").isFile)
            assertTrue(File(receivedDirectory, "queued-second.mp4").isFile)
        } finally {
            releasePublication.complete(Unit)
            UltraShareControlChannel.closeSession(host)
            control.cancelAndJoin()
            receiver.cancelAndJoin()
            sourceDirectory.deleteRecursively()
            receivedDirectory.deleteRecursively()
        }
    }

    @Test
    fun kotlinSenderInteroperatesWithPythonV2ReceiverOverRealTcp() = runBlocking {
        assumeTrue("Enable cross-language socket test in CI", System.getenv("ULTRASHARE_CROSS_LANG") == "1")
        val host = NetworkInterface.getNetworkInterfaces().toList()
            .asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: error("No private IPv4 interface available for the cross-language test.")
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        val controlPort = freePort()
        var dataPort = freePort()
        while (dataPort == controlPort) dataPort = freePort()
        var root = File(System.getProperty("user.dir")).absoluteFile
        while (!File(root, "desktop/ultra_share_v2_cross_language_receiver.py").isFile && root.parentFile != null) {
            root = root.parentFile!!
        }
        val script = File(root, "desktop/ultra_share_v2_cross_language_receiver.py")
        check(script.isFile) { "Missing Python V2 receiver test harness: $script" }
        val temp = kotlin.io.path.createTempDirectory("ultrashare-cross-language").toFile()
        val output = File(temp, "received")
        val source = File(temp, "python-interop.mp4")
        val readyControl = File(temp, "control.ready")
        val readyData = File(temp, "data.ready")
        val resultFile = File(temp, "result.json")
        val logFile = File(temp, "python.log")
        val secret = "123456789"
        val payload = ByteArray(1_400_000) { index -> (index * 29).toByte() }.also { bytes ->
            byteArrayOf(0, 0, 0, 24).copyInto(bytes, 0)
            "ftypisom".toByteArray().copyInto(bytes, 4)
        }
        source.writeBytes(payload)
        val process = ProcessBuilder(
            System.getenv("PYTHON")?.takeIf { it.isNotBlank() } ?: "python3",
            script.absolutePath,
            "--control-port", controlPort.toString(),
            "--data-port", dataPort.toString(),
            "--secret", secret,
            "--output", output.absolutePath,
            "--control-ready", readyControl.absolutePath,
            "--data-ready", readyData.absolutePath,
            "--result", resultFile.absolutePath
        ).directory(root).redirectErrorStream(true).redirectOutput(logFile).start()
        try {
            withTimeout(15_000) {
                while (!readyControl.isFile || !readyData.isFile) {
                    if (!process.isAlive) error("Python receiver exited early: ${logFile.readText()}")
                    delay(50)
                }
            }
            assertEquals(UltraShareControlChannel.Decision.ACCEPTED,
                UltraShareControlChannel.request(host, secret, "Kotlin to Python", controlPort))
            val resolver = RuntimeEnvironment.getApplication().contentResolver
            val sent = try {
                UltraShareBatchTransport.sendBatch(
                    resolver,
                    listOf(UltraShareBatchTransport.Source(Uri.fromFile(source), source.name, "video/mp4", source.length())),
                    host, dataPort, secret
                )
            } catch (failure: Exception) {
                val receiverResult = resultFile.takeIf { it.isFile }?.readText() ?: "not produced"
                val receiverLog = logFile.takeIf { it.isFile }?.readText() ?: "not produced"
                throw AssertionError(
                    "Kotlin to Python V2 transfer failed; receiverResult=$receiverResult; receiverLog=$receiverLog",
                    failure
                )
            }
            assertEquals(1, sent.files.size)
            assertEquals(UltraShareBatchProtocol.FileStatus.COMPLETED, sent.files.single().status)
            val exitCode = withContext(Dispatchers.IO) {
                if (process.waitFor(25, TimeUnit.SECONDS)) process.exitValue() else -1
            }
            assertEquals("Python receiver failed: ${logFile.readText()}", 0, exitCode)
            val report = resultFile.readText()
            assertTrue("Python did not report a completed file: $report", report.contains("\"status\": 2"))
            assertArrayEquals(payload, File(output, source.name).readBytes())
        } finally {
            UltraShareControlChannel.closeSession(host)
            if (process.isAlive) process.destroyForcibly()
            temp.deleteRecursively()
        }
    }
    @Test
    fun pythonSenderInteroperatesWithKotlinV2ReceiverOverRealTcp() = runBlocking {
        assumeTrue("Enable cross-language socket test in CI", System.getenv("ULTRASHARE_CROSS_LANG") == "1")
        val host = NetworkInterface.getNetworkInterfaces().toList()
            .asSequence().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: error("No private IPv4 interface available for the cross-language test.")
        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        val controlPort = freePort()
        val receivedDirectory = kotlin.io.path.createTempDirectory("ultrashare-python-to-kotlin").toFile()
        val temp = kotlin.io.path.createTempDirectory("ultrashare-python-sender").toFile()
        val source = File(temp, "python-sender.mp4")
        val resultFile = File(temp, "result.json")
        val logFile = File(temp, "python.log")
        val receiverResult = CompletableDeferred<UltraShareBatchTransport.BatchOutcome>()
        val controlReady = CompletableDeferred<Unit>()
        val dataReady = CompletableDeferred<Int>()
        val secret = "123456789"
        val payload = ByteArray(1_100_000) { index -> (index * 13).toByte() }.also { bytes ->
            byteArrayOf(0, 0, 0, 24).copyInto(bytes, 0)
            "ftypmp42".toByteArray().copyInto(bytes, 4)
        }
        source.writeBytes(payload)
        val receiver = launch(Dispatchers.IO) {
            UltraShareBatchTransport.serveMany(
                port = 0, pairingSecret = secret, destinationDirectory = receivedDirectory,
                onListening = { if (!dataReady.isCompleted) dataReady.complete(it) },
                onBatchFinished = { _, result -> if (!receiverResult.isCompleted) receiverResult.complete(result) },
                allowLoopbackForTest = true
            )
        }
        val control = launch(Dispatchers.IO) {
            UltraShareControlChannel.serveOnce(
                pairingSecret = secret, port = controlPort,
                onListening = { if (!controlReady.isCompleted) controlReady.complete(Unit) },
                onRequest = { UltraShareControlChannel.Decision.ACCEPTED },
                allowLoopbackForTest = true
            )
        }
        var process: Process? = null
        try {
            withTimeout(5_000) { dataReady.await(); controlReady.await() }
            var root = File(System.getProperty("user.dir")).absoluteFile
            while (!File(root, "desktop/ultra_share_v2_cross_language_sender.py").isFile && root.parentFile != null) {
                root = root.parentFile!!
            }
            val script = File(root, "desktop/ultra_share_v2_cross_language_sender.py")
            check(script.isFile) { "Missing Python V2 sender test harness: $script" }
            val runningProcess = ProcessBuilder(
                System.getenv("PYTHON")?.takeIf { it.isNotBlank() } ?: "python3",
                script.absolutePath,
                "--host", host,
                "--control-port", controlPort.toString(),
                "--data-port", dataReady.await().toString(),
                "--secret", secret,
                "--source", source.absolutePath,
                "--result", resultFile.absolutePath
            ).directory(root)
                .redirectErrorStream(true).redirectOutput(logFile).start()
            process = runningProcess
            val exitCode = withContext(Dispatchers.IO) {
                if (runningProcess.waitFor(30, TimeUnit.SECONDS)) runningProcess.exitValue() else -1
            }
            val senderResult = resultFile.takeIf { it.isFile }?.readText() ?: "not produced"
            val senderLog = logFile.takeIf { it.isFile }?.readText() ?: "not produced"
            assertEquals(
                "Python sender failed; result=$senderResult; log=$senderLog",
                0,
                exitCode
            )
            val result = withTimeout(15_000) { receiverResult.await() }
            assertEquals(1, result.files.size)
            assertEquals(UltraShareBatchProtocol.FileStatus.COMPLETED, result.files.single().status)
            assertArrayEquals(payload, File(receivedDirectory, source.name).readBytes())
            val report = resultFile.readText()
            assertTrue("Python sender did not report success: $report", report.contains("\"status\": 2"))
        } finally {
            process?.takeIf { it.isAlive }?.destroyForcibly()
            control.cancelAndJoin()
            receiver.cancelAndJoin()
            temp.deleteRecursively()
            receivedDirectory.deleteRecursively()
        }
    }
    @Test
    fun emptyMediaIsRejectedAndWrongMediaFamilyIsRejected() {
        val empty = File.createTempFile("ultrashare-empty-", ".mp3")
        try {
            empty.writeBytes(byteArrayOf())
            assertTrue(empty.length() == 0L)
            assertFalse(UltraShareMediaSignature.isValid(empty, "empty.mp3", "audio/mpeg"))
            assertFalse(UltraShareMediaSignature.isValid(empty, "empty.pdf", "application/pdf"))
            assertFalse(UltraShareMediaSignature.isValid(empty, "empty.mp3", "video/mp4"))
        } finally {
            empty.delete()
        }
    }

    @Test
    fun independentRoomEndpointsCanSendAndReceiveAtTheSameTime() = runBlocking {
        val host = NetworkInterface.getNetworkInterfaces().toList()
            .asSequence()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList().asSequence() }
            .filterIsInstance<java.net.Inet4Address>()
            .firstOrNull { it.isSiteLocalAddress && !it.isLoopbackAddress }
            ?.hostAddress ?: error("No private IPv4 interface available for the simultaneous transfer test.")

        fun freePort(): Int = ServerSocket(0).use { it.localPort }
        val controlPort = freePort()
        val secret = "864209753"
        val root = kotlin.io.path.createTempDirectory("ultrashare-duplex").toFile()
        val sourceA = File(root, "from-peer-a.mp4")
        val sourceB = File(root, "from-peer-b.mp4")
        val destinationA = File(root, "received-by-a")
        val destinationB = File(root, "received-by-b")
        val readyA = CompletableDeferred<Int>()
        val readyB = CompletableDeferred<Int>()
        val readyControl = CompletableDeferred<Unit>()
        val resultA = CompletableDeferred<UltraShareBatchTransport.BatchOutcome>()
        val resultB = CompletableDeferred<UltraShareBatchTransport.BatchOutcome>()

        fun mediaBytes(seed: Int): ByteArray = ByteArray(900_000) { index ->
            ((index * 19 + seed) and 0xff).toByte()
        }.also { bytes ->
            byteArrayOf(0, 0, 0, 24).copyInto(bytes, 0)
            "ftypisom".toByteArray().copyInto(bytes, 4)
        }

        val payloadA = mediaBytes(7)
        val payloadB = mediaBytes(29)
        sourceA.writeBytes(payloadA)
        sourceB.writeBytes(payloadB)

        val receiverA = launch(Dispatchers.IO) {
            UltraShareBatchTransport.serveMany(
                port = 0,
                pairingSecret = secret,
                destinationDirectory = destinationA,
                onListening = { readyA.complete(it) },
                onBatchFinished = { _, batch -> resultA.complete(batch) },
                allowLoopbackForTest = true
            )
        }
        val receiverB = launch(Dispatchers.IO) {
            UltraShareBatchTransport.serveMany(
                port = 0,
                pairingSecret = secret,
                destinationDirectory = destinationB,
                onListening = { readyB.complete(it) },
                onBatchFinished = { _, batch -> resultB.complete(batch) },
                allowLoopbackForTest = true
            )
        }
        val control = launch(Dispatchers.IO) {
            UltraShareControlChannel.serveOnce(
                pairingSecret = secret,
                port = controlPort,
                onListening = { readyControl.complete(Unit) },
                onRequest = { UltraShareControlChannel.Decision.ACCEPTED },
                allowLoopbackForTest = true
            )
        }

        try {
            withTimeout(5_000) {
                readyA.await()
                readyB.await()
                readyControl.await()
            }
            val dataPortA = readyA.await()
            val dataPortB = readyB.await()
            assertEquals(
                UltraShareControlChannel.Decision.ACCEPTED,
                UltraShareControlChannel.request(
                    host = host,
                    pairingSecret = secret,
                    peerName = "Simultaneous room peer",
                    port = controlPort
                )
            )

            val resolver = RuntimeEnvironment.getApplication().contentResolver
            // Both directions start together. Each endpoint has its own receive
            // directory and TCP listener, so one transfer must not serialize/block
            // the independent transfer merely because both share a peer identity.
            val transfers = listOf(
                async(Dispatchers.IO) {
                    UltraShareBatchTransport.sendBatch(
                        resolver,
                        listOf(UltraShareBatchTransport.Source(
                            Uri.fromFile(sourceA), sourceA.name, "video/mp4", sourceA.length()
                        )),
                        host,
                        dataPortA,
                        secret
                    )
                },
                async(Dispatchers.IO) {
                    UltraShareBatchTransport.sendBatch(
                        resolver,
                        listOf(UltraShareBatchTransport.Source(
                            Uri.fromFile(sourceB), sourceB.name, "video/mp4", sourceB.length()
                        )),
                        host,
                        dataPortB,
                        secret
                    )
                }
            )
            val sent = withTimeout(30_000) { transfers.awaitAll() }
            val received = withTimeout(30_000) { listOf(resultA.await(), resultB.await()) }

            assertEquals(2, sent.size)
            assertTrue(sent.all { batch ->
                batch.files.size == 1 &&
                    batch.files.single().status == UltraShareBatchProtocol.FileStatus.COMPLETED
            })
            assertTrue(received.all { batch ->
                batch.files.size == 1 &&
                    batch.files.single().status == UltraShareBatchProtocol.FileStatus.COMPLETED
            })
            assertArrayEquals(payloadA, File(destinationA, sourceA.name).readBytes())
            assertArrayEquals(payloadB, File(destinationB, sourceB.name).readBytes())
        } finally {
            UltraShareControlChannel.closeSession(host)
            UltraShareControlChannel.closeServerSession(host)
            control.cancelAndJoin()
            receiverA.cancelAndJoin()
            receiverB.cancelAndJoin()
            root.deleteRecursively()
        }
    }

}
