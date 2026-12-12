/*
 * SPDX-FileCopyrightText: 2024 The Calyx Institute
 * SPDX-License-Identifier: Apache-2.0
 */

package com.stevesoltys.seedvault.repo

import com.stevesoltys.seedvault.getRandomByteArray
import com.stevesoltys.seedvault.proto.Snapshot
import com.stevesoltys.seedvault.transport.TransportTest
import io.mockk.Runs
import io.mockk.coEvery
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.calyxos.seedvault.chunker.Chunk
import org.calyxos.seedvault.chunker.Chunker
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

internal class BackupReceiverTest : TransportTest() {

    private val blobCache: BlobCache = mockk()
    private val blobCreator: BlobCreator = mockk()
    private val chunker: Chunker = mockk()

    private val backupReceiver = BackupReceiver(
        blobCache = blobCache,
        blobCreator = blobCreator,
        crypto = crypto,
        replaceableChunker = chunker,
    )

    @Test
    fun `ownership is enforced`() = runBlocking {
        every { chunker.addBytes(ByteArray(0)) } returns emptySequence()

        backupReceiver.addBytes("foo", ByteArray(0))
        assertThrows<IllegalStateException> {
            backupReceiver.addBytes("bar", ByteArray(0))
        }
        every { chunker.finalize() } returns emptySequence()
        assertThrows<IllegalStateException> {
            backupReceiver.readFromStream("bar", ByteArrayInputStream(ByteArray(0)))
        }
        assertThrows<IllegalStateException> {
            backupReceiver.finalize("bar")
        }
        // finalize with proper owner
        backupReceiver.finalize("foo")
        // now "bar" can add bytes
        backupReceiver.addBytes("bar", ByteArray(0))
    }

    @Test
    fun `concurrent calls are rejected while creating a blob`() = runBlocking {
        val bytes = byteArrayOf(1)
        val chunk = Chunk(0, bytes.size, bytes, "hash")
        val uploadStarted = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        every { chunker.addBytes(bytes) } returns sequenceOf(chunk)
        every { chunker.finalize() } returns emptySequence()
        every { blobCache["hash"] } returns null
        coEvery { blobCreator.createNewBlob(chunk) } coAnswers {
            uploadStarted.complete(Unit)
            finishUpload.await()
            blob1
        }
        coEvery { blobCache.saveNewBlob("hash", blob1) } just Runs

        val first = async(Dispatchers.Default) {
            backupReceiver.addBytes("foo", bytes)
        }
        uploadStarted.await()

        for (owner in listOf("foo", "bar")) {
            assertThrows<IllegalStateException> {
                backupReceiver.addBytes(owner, bytes)
            }
            assertThrows<IllegalStateException> {
                backupReceiver.readFromStream(owner, ByteArrayInputStream(bytes))
            }
            assertThrows<IllegalStateException> {
                backupReceiver.finalize(owner)
            }
        }
        finishUpload.complete(Unit)
        first.await()

        assertThrows<IllegalStateException> {
            backupReceiver.finalize("bar")
        }
        val result = backupReceiver.finalize("foo")
        assertEquals(listOf("hash"), result.chunkIds)
        val barData = backupReceiver.finalize("bar")
        assertEquals(emptyList<String>(), barData.chunkIds)
        assertEquals(emptyMap<String, Snapshot.Blob>(), barData.blobMap)
    }

    @Test
    fun `stream retains exclusive access through finalization`() = runBlocking {
        val bytes = byteArrayOf(1)
        val chunk = Chunk(0, bytes.size, bytes, "hash")
        val uploadStarted = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        every { chunker.addBytes(bytes) } returns emptySequence()
        every { chunker.finalize() } returns sequenceOf(chunk)
        every { blobCache["hash"] } returns null
        coEvery { blobCreator.createNewBlob(chunk) } coAnswers {
            uploadStarted.complete(Unit)
            finishUpload.await()
            blob1
        }
        coEvery { blobCache.saveNewBlob("hash", blob1) } just Runs

        val first = async(start = CoroutineStart.UNDISPATCHED) {
            backupReceiver.readFromStream("foo", ByteArrayInputStream(bytes))
        }
        uploadStarted.await()
        // we can't finalize while still uploading the blob
        assertThrows<IllegalStateException> {
            backupReceiver.finalize("foo")
        }
        finishUpload.complete(Unit)
        // now reading is done and should have finalized our blob with "hash"
        assertEquals(listOf("hash"), first.await().chunkIds)
    }

    @Test
    fun `cancelled operation releases exclusive access`() = runBlocking {
        val bytes = byteArrayOf(1)
        val chunk = Chunk(0, bytes.size, bytes, "hash")
        val uploadStarted = CompletableDeferred<Unit>()
        val finishUpload = CompletableDeferred<Unit>()
        every { chunker.addBytes(bytes) } returns sequenceOf(chunk)
        every { chunker.finalize() } returns emptySequence()
        every { blobCache["hash"] } returns null
        coEvery { blobCreator.createNewBlob(chunk) } coAnswers {
            uploadStarted.complete(Unit)
            finishUpload.await()
            blob1
        }

        val operation = launch(start = CoroutineStart.UNDISPATCHED) {
            backupReceiver.addBytes("foo", bytes)
        }
        // we are canceling the upload operation while it is ongoing
        uploadStarted.await()
        operation.cancelAndJoin()
        // finalizing still works fine
        val fooData = backupReceiver.finalize("foo")
        val barData = backupReceiver.finalize("bar")
        // foo got a chunk, but never uploaded the blob for it
        assertEquals(listOf("hash"), fooData.chunkIds)
        assertEquals(emptyMap<String, Snapshot.Blob>(), fooData.blobMap)
        // bar got nothing
        assertEquals(emptyList<String>(), barData.chunkIds)
        assertEquals(emptyMap<String, Snapshot.Blob>(), barData.blobMap)
    }

    @Test
    fun `reentrant access is rejected without blocking`() = runBlocking {
        val bytes = byteArrayOf(1)
        val chunk = Chunk(0, bytes.size, bytes, "hash")
        every { chunker.addBytes(bytes) } returns sequenceOf(chunk)
        every { chunker.finalize() } returns emptySequence()
        every { blobCache["hash"] } returns null
        coEvery { blobCreator.createNewBlob(chunk) } coAnswers {
            // finalizing while still creating new blobs is illegal
            assertThrows<IllegalStateException> {
                backupReceiver.finalize("foo")
            }
            // but does continue
            blob1
        }
        coEvery { blobCache.saveNewBlob("hash", blob1) } just Runs

        backupReceiver.addBytes("foo", bytes)
        // finalizing after creating new blobs is fine
        val fooData = backupReceiver.finalize("foo")
        assertEquals(listOf("hash"), fooData.chunkIds)
        assertEquals(mapOf("hash" to blob1), fooData.blobMap)
    }

    @Test
    fun `add bytes and finalize`() = runBlocking {
        val bytes = getRandomByteArray()
        val chunkBytes1 = getRandomByteArray()
        val chunkBytes2 = getRandomByteArray()
        val chunk1 = Chunk(0, chunkBytes1.size, chunkBytes1, "hash1")
        val chunk2 = Chunk(0, chunkBytes2.size, chunkBytes2, "hash2")

        // chunk1 is new, but chunk2 is already cached
        every { chunker.addBytes(bytes) } returns sequenceOf(chunk1)
        every { chunker.finalize() } returns sequenceOf(chunk2)
        every { blobCache["hash1"] } returns null
        every { blobCache["hash2"] } returns blob2
        coEvery { blobCreator.createNewBlob(chunk1) } returns blob1
        coEvery { blobCache.saveNewBlob("hash1", blob1) } just Runs

        // add bytes and finalize
        backupReceiver.addBytes("foo", bytes)
        val backupData = backupReceiver.finalize("foo")

        // assert that backupData includes all chunks and blobs
        assertEquals(listOf("hash1", "hash2"), backupData.chunkIds)
        assertEquals(setOf("hash1", "hash2"), backupData.blobMap.keys)
        assertEquals(blob1, backupData.blobMap["hash1"])
        assertEquals(blob2, backupData.blobMap["hash2"])
    }

    @Test
    fun readFromStream() = runBlocking {
        val bytes = getRandomByteArray()
        val chunkBytes1 = getRandomByteArray()
        val chunkBytes2 = getRandomByteArray()
        val chunk1 = Chunk(0, chunkBytes1.size, chunkBytes1, "hash1")
        val chunk2 = Chunk(0, chunkBytes2.size, chunkBytes2, "hash2")

        // chunk1 is new, but chunk2 is already cached
        every { chunker.addBytes(bytes) } returns sequenceOf(chunk1)
        every { chunker.finalize() } returns sequenceOf(chunk2)
        every { blobCache["hash1"] } returns null
        every { blobCache["hash2"] } returns blob2
        coEvery { blobCreator.createNewBlob(chunk1) } returns blob1
        coEvery { blobCache.saveNewBlob("hash1", blob1) } just Runs

        // add bytes and finalize
        val backupData = backupReceiver.readFromStream("foo", ByteArrayInputStream(bytes))

        // assert that backupData includes all chunks and blobs
        assertEquals(listOf("hash1", "hash2"), backupData.chunkIds)
        assertEquals(setOf("hash1", "hash2"), backupData.blobMap.keys)
        assertEquals(blob1, backupData.blobMap["hash1"])
        assertEquals(blob2, backupData.blobMap["hash2"])

        // data should be all empty when calling finalize again
        every { chunker.finalize() } returns emptySequence()
        val backupDataEnd = backupReceiver.finalize("foo")
        assertEquals(emptyList<String>(), backupDataEnd.chunkIds)
        assertEquals(emptyMap<String, Snapshot.Blob>(), backupDataEnd.blobMap)
    }

    @Test
    fun `readFromStream auto-finalizes when it throws`() = runBlocking {
        val inputStream: InputStream = mockk()

        every { inputStream.read(any<ByteArray>()) } throws IOException()
        every { chunker.finalize() } returns emptySequence()

        assertThrows<IOException> {
            backupReceiver.readFromStream("foo", inputStream)
        }

        verify {
            chunker.finalize()
        }

        // bytes can be added with different owner now
        every { chunker.addBytes(ByteArray(0)) } returns emptySequence()
        backupReceiver.addBytes("bar", ByteArray(0))
    }

    @Test
    fun `stream finalization failure is not retried`() = runBlocking {
        val bytes = byteArrayOf(1)
        val chunk = Chunk(0, bytes.size, bytes, "hash")
        val failure = IOException("upload failed")
        every { chunker.addBytes(bytes) } returns emptySequence()
        every { chunker.finalize() } returns sequenceOf(chunk)
        every { blobCache["hash"] } returns null
        coEvery { blobCreator.createNewBlob(chunk) } throws failure

        val thrown = assertThrows<IOException> {
            backupReceiver.readFromStream("foo", ByteArrayInputStream(bytes))
        }
        assertSame(failure, thrown)
        verify(exactly = 1) { chunker.finalize() }

        // finalizing for other owner after a failure is fine
        every { chunker.finalize() } returns emptySequence()
        val barData = backupReceiver.finalize("bar")
        // but has no data, because we didn't add any
        assertEquals(emptyList<String>(), barData.chunkIds)
        assertEquals(emptyMap<String, Snapshot.Blob>(), barData.blobMap)
    }

    @Test
    fun `stream cleanup preserves original failure`() = runBlocking {
        val input = mockk<InputStream>()
        val failure = IOException("read failed")
        val cleanupFailure = IOException("cleanup failed")
        every { input.read(any<ByteArray>()) } throws failure
        every { chunker.finalize() } throws cleanupFailure

        val thrown = assertThrows<IOException> {
            backupReceiver.readFromStream("foo", input)
        }
        assertSame(failure, thrown)
        assertSame(cleanupFailure, thrown.suppressed.single())
        every { chunker.finalize() } returns emptySequence()
        backupReceiver.finalize("bar")
        Unit
    }

    @Test
    fun `finalizing happens even if creating new blob throws`() = runBlocking {
        val bytes = getRandomByteArray()
        val chunkBytes1 = getRandomByteArray()
        val chunkBytes2 = getRandomByteArray()
        val chunk1 = Chunk(0, chunkBytes1.size, chunkBytes1, chunkId1)
        val chunk2 = Chunk(0, chunkBytes2.size, chunkBytes2, chunkId2)

        // chunk1 is new, but chunk2 is already cached
        every { chunker.addBytes(bytes) } returns sequenceOf(chunk1)
        every { chunker.finalize() } returns sequenceOf(chunk2)
        every { blobCache[chunkId1] } returns blob1
        every { blobCache[chunkId2] } returns null
        coEvery { blobCreator.createNewBlob(chunk2) } throws IOException()

        assertThrows<IOException> {
            backupReceiver.finalize("foo")
        }

        // now we can finalize again with different owner
        every { chunker.finalize() } returns emptySequence()
        val backupData = backupReceiver.finalize("foo")

        // data should be all empty, not include blob1
        assertEquals(emptyList<String>(), backupData.chunkIds)
        assertEquals(emptyMap<String, Snapshot.Blob>(), backupData.blobMap)
    }
}
