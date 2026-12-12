package ru.govorun.desktop

import java.nio.file.Files
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import ru.govorun.intercom.hex

class DesktopFilesTest {
    @Test fun resumingAnInterruptedDownloadRequestsOnlyTheMissingChunks() {
        val directory = createTempDirectory("govorun-files-").toFile()
        try {
            val store = DesktopStore(directory.toPath())
            val data = ByteArray(ARCHIVE_PART + 5) { (it % 193).toByte() }
            val hash = MessageDigest.getInstance("SHA-256").digest(data).hex()
            val file = ArchivedFile("document", hash, data.size.toLong(), "secret")
            assertFails {
                store.download(file) { part ->
                    check(part == 0) { "Network lost" }
                    file.seal(0, data.copyOfRange(0, ARCHIVE_PART))
                }
            }
            assertFalse(store.has(hash))
            val requested = mutableListOf<Int>()
            store.download(file) { part ->
                requested += part
                file.seal(part, data.copyOfRange(ARCHIVE_PART, data.size))
            }
            assertEquals(listOf(1), requested)
            val destination = directory.toPath().resolve("export")
            store.export(hash, destination)
            assertContentEquals(data, Files.readAllBytes(destination))
        } finally { directory.deleteRecursively() }
    }
}
