package ru.govorun.desktop

import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReplicaStoreTest {
    @Test fun replicasSurviveRestartAndNeverExceedTheComputerQuota() {
        val directory = createTempDirectory("govorun-station-").toFile()
        try {
            val subject = ReplicaFile("test-room", "author", "attachment", 2)
            val first = ByteArray(64) { 1 }
            val second = ByteArray(64) { 2 }
            val before = ReplicaStore(directory.toPath(), 100)
            assertTrue(before.put(subject, 0, first))
            assertTrue(before.put(subject, 0, first))
            assertFalse(before.put(subject, 1, second))
            val restarted = ReplicaStore(directory.toPath(), 100)
            assertEquals(64, restarted.used)
            assertContentEquals(first, restarted.part(subject, 0))
            assertNull(restarted.part(subject, 1))
        } finally { directory.deleteRecursively() }
    }

    @Test fun aReplicaQueueOnlyReturnsEnvelopesForTheirRecipient() {
        val directory = createTempDirectory("govorun-queue-").toFile()
        try {
            val archive = ReplicaStore(directory.toPath(), 1024)
            val envelope = ReplicaEnvelope("project-a", "author", "operator-a", "frame", "sealed", "file")
            archive.enqueue(envelope)
            assertTrue(archive.envelopes("project-a", "operator-b").isEmpty())
            assertTrue(archive.envelopes("project-b", "operator-a").isEmpty())
            assertEquals(listOf(envelope), archive.envelopes("project-a", "operator-a"))
        } finally { directory.deleteRecursively() }
    }
}
