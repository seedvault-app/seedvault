/*
 * SPDX-FileCopyrightText: 2026 The Calyx Institute
 * SPDX-License-Identifier: Apache-2.0
 */

package com.stevesoltys.seedvault.transport.backup

import android.app.backup.BackupTransport.TRANSPORT_OK
import com.stevesoltys.seedvault.backend.BackendManager
import com.stevesoltys.seedvault.repo.BackupReceiver
import com.stevesoltys.seedvault.repo.BlobCache
import com.stevesoltys.seedvault.repo.BlobCreator
import com.stevesoltys.seedvault.repo.Loader
import com.stevesoltys.seedvault.repo.hexFromProto
import com.stevesoltys.seedvault.ui.notification.BackupNotificationManager
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.calyxos.seedvault.core.backends.AppBackupFileType
import org.calyxos.seedvault.core.backends.Backend
import org.calyxos.seedvault.core.backends.BackendSaver
import org.calyxos.seedvault.core.toHexString
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.random.Random

private const val BLOCK_SIZE = 1024 * 1024

internal class FullBackupIntegrationTest : BackupTest() {

    private val backendManager = mockk<BackendManager>()
    private val backend = mockk<Backend>()
    private val blobCache = mockk<BlobCache>()
    private val savedBlobs = mutableMapOf<String, ByteArray>()
    private val receiver = BackupReceiver(blobCache, BlobCreator(crypto, backendManager), crypto)
    private val backup = FullBackup(
        settingsManager, mockk<BackupNotificationManager>(), receiver, inputFactory
    )

    private val input = Random(1234).nextBytes(BLOCK_SIZE * 32 + 12345)

    private fun setUp(inputStream: InputStream) {
        every { settingsManager.quota } returns Long.MAX_VALUE
        every { inputFactory.getInputStream(data) } returns inputStream
        every { data.close() } just Runs
        every { crypto.gearTableKey } returns ByteArray(32) { it.toByte() }
        every { crypto.repoId } returns repoId
        every { crypto.sha256(any()) } answers {
            MessageDigest.getInstance("SHA-256").digest(firstArg())
        }
        every { crypto.getAdForVersion(any()) } returns byteArrayOf(1)
        every { crypto.getRandomBytes(any()) } answers { ByteArray(firstArg()) }
        every { crypto.newEncryptingStream(any(), any()) } answers { firstArg<OutputStream>() }
        every { crypto.newDecryptingStream(any(), any()) } answers { firstArg<InputStream>() }
        every { backendManager.backend } returns backend
        every { blobCache[any()] } returns null
        every { blobCache.saveNewBlob(any(), any()) } just Runs
        coEvery { backend.save(any<AppBackupFileType.Blob>(), any()) } coAnswers {
            val handle = firstArg<AppBackupFileType.Blob>()
            val saver = secondArg<BackendSaver>()
            val output = ByteArrayOutputStream()
            val size = saver.save(output)
            savedBlobs[handle.name] = output.toByteArray()
            size
        }
        coEvery { backend.load(any<AppBackupFileType.Blob>()) } coAnswers {
            val handle = firstArg<AppBackupFileType.Blob>()
            ByteArrayInputStream(checkNotNull(savedBlobs[handle.name]))
        }
    }

    @Test
    fun `sequential sends from different threads preserve data`() = runBlocking {
        val pipeInput = PipedInputStream(64 * 1024)
        val pipeOutput = PipedOutputStream(pipeInput)
        setUp(pipeInput)
        assertEquals(TRANSPORT_OK, backup.performFullBackup(packageInfo, data))
        val writerExecutor = Executors.newSingleThreadExecutor()
        val sendExecutors = List(4) { Executors.newSingleThreadExecutor() }
        try {
            val writer = writerExecutor.submit {
                pipeOutput.use { it.write(input) }
            }
            val sendThreads = mutableSetOf<Thread>()
            for (offset in input.indices step BLOCK_SIZE) {
                val numBytes = minOf(BLOCK_SIZE, input.size - offset)
                val executor = sendExecutors[(offset / BLOCK_SIZE) % sendExecutors.size]
                val result = executor.submit<Pair<Int, Thread>> {
                    runBlocking { backup.sendBackupData(numBytes) } to Thread.currentThread()
                }.get(30, TimeUnit.SECONDS)
                assertEquals(TRANSPORT_OK, result.first)
                sendThreads.add(result.second)
            }
            assertEquals(sendExecutors.size, sendThreads.size)
            writer.get(30, TimeUnit.SECONDS)
            assertBackupContents()
        } finally {
            pipeInput.close()
            pipeOutput.close()
            val executors = sendExecutors + writerExecutor
            executors.forEach { it.shutdownNow() }
            executors.forEach {
                assertTrue(it.awaitTermination(30, TimeUnit.SECONDS), "Worker did not stop")
            }
        }
    }

    private suspend fun assertBackupContents() {
        val result = backup.finishBackup()
        assertTrue(result.chunkIds.size > 1, "The input must produce multiple chunks")
        assertEquals(result.chunkIds.toSet(), result.blobMap.keys)
        val loader = Loader(crypto, backendManager)
        val restored = ByteArrayOutputStream()
        result.chunkIds.forEach { chunkId ->
            val blob = result.blobMap.getValue(chunkId)
            val blobId = blob.id.hexFromProto()
            val saved = savedBlobs.getValue(blobId)
            assertEquals(blob.length, saved.size)
            val chunk = loader.loadFile(AppBackupFileType.Blob(repoId, blobId)).use {
                it.readAllBytes()
            }
            assertEquals(blob.uncompressedLength, chunk.size)
            assertEquals(chunkId, MessageDigest.getInstance("SHA-256").digest(chunk).toHexString())
            restored.write(chunk)
        }
        assertArrayEquals(input, restored.toByteArray())
    }
}
