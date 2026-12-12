package ru.govorun.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import org.junit.Assume.assumeTrue

class WindowsProjectTest {
    @Test fun offlineAdministratorsAndBackupStationKeepWorkingAfterTheAuthorAndFirstStationLeave() {
        assumeTrue("Requires TCP and discovery on a reachable Windows LAN", System.getenv("GOVORUN_DESKTOP_LAN_TEST") == "1")
        val root = createTempDirectory("govorun-lan-test-")
        val unreachable = "https://127.0.0.1:9/govorun.php"
        val owner = session(root.resolve("owner"), unreachable)
        val guest = session(root.resolve("guest"), unreachable)
        var station: DesktopSession? = null
        var backup: DesktopSession? = null
        try {
            owner.accept()
            guest.accept()
            owner.create("Смена", "Режиссёр", "event")
            await("Windows terminal network") { owner.state.value.active.isNotEmpty() && owner.state.value.network.isNotEmpty() }
            owner.invite(true)
            await("local invitation") { owner.state.value.invite.isNotEmpty() }
            val invite = owner.state.value.invite
            guest.join(invite, "Второй администратор")
            await("local application") { owner.state.value.requests.any { it.name == "Второй администратор" } }
            val guestRequest = owner.state.value.requests.single { it.name == "Второй администратор" }
            owner.approve(guestRequest, "", setOf("g0"))
            await("local admission") { guest.state.value.active.isNotEmpty() }
            owner.edit("admin", guestRequest.key, "1")
            await("second administrator") { guest.state.value.admin }
            guest.edit("title", "", "Смена без интернета")
            await("LAN replication") { owner.state.value.title == "Смена без интернета" }

            val stationRoot = root.resolve("station")
            station = DesktopSession(stationRoot, StationOptions("Копия", root.resolve("storage").toString(), 20_000_000,
                listOf(invite), unreachable))
            await("station application") { owner.state.value.requests.any { it.name == "Узел · Копия" } }
            val nodeRequest = owner.state.value.requests.single { it.name == "Узел · Копия" }
            owner.approve(nodeRequest, "", emptySet())
            owner.edit("station", nodeRequest.key, "1")
            await("Windows station") { owner.state.value.nodes.any { it.healthy && it.enabled } }
            backup = DesktopSession(root.resolve("backup"), StationOptions("Резерв", root.resolve("backup-storage").toString(), 20_000_000,
                listOf(invite), unreachable))
            await("backup station application") { owner.state.value.requests.any { it.name == "Узел · Резерв" } }
            val backupRequest = owner.state.value.requests.single { it.name == "Узел · Резерв" }
            owner.approve(backupRequest, "", emptySet())
            owner.edit("station", backupRequest.key, "1")
            await("two enabled stations") { owner.state.value.nodes.count { it.healthy && it.enabled } == 2 }
            val bytes = ByteArray(ARCHIVE_PART + 17) { it.toByte() }
            val source = Files.write(root.resolve("plan.bin"), bytes)
            owner.publishFile(source, "")
            await("file library and encrypted replica") {
                guest.state.value.library.any { it.text == "plan.bin" } &&
                    owner.state.value.nodes.count { it.used >= bytes.size + 56L } == 2
            }
            assertTrue(owner.state.value.relay?.online != true)
            assertTrue(guest.state.value.relay?.online != true)
            owner.close()
            station.close()
            val note = guest.state.value.library.single()
            guest.fetch(note.id)
            await("file requested with the author offline") { guest.state.value.library.single().local }
            val export = root.resolve("export.bin")
            guest.export(note.id, export)
            await("export") { Files.isRegularFile(export) }
            assertContentEquals(bytes, Files.readAllBytes(export))
            assertEquals("Смена без интернета", guest.state.value.title)
        } finally {
            backup?.close()
            station?.close()
            guest.close()
            owner.close()
            root.toFile().deleteRecursively()
        }
    }

    private fun session(path: Path, server: String): DesktopSession {
        DesktopStore(path).protect("settings", Json.encodeToString(Preferences(server = server)).encodeToByteArray())
        return DesktopSession(path)
    }

    private fun await(label: String, ready: () -> Boolean) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(28)
        while (System.nanoTime() < end && !ready()) Thread.sleep(100)
        assertTrue(ready(), "Timed out waiting for $label")
    }
}
