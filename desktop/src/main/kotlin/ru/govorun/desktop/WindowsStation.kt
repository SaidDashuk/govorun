package ru.govorun.desktop

import com.sun.jna.Native
import com.sun.jna.platform.win32.Advapi32
import com.sun.jna.platform.win32.WinError
import com.sun.jna.platform.win32.WinNT
import com.sun.jna.platform.win32.Winsvc
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlinx.serialization.json.Json

private const val service = "GovorunStation"

internal fun runStation(directory: Path, console: Boolean) {
    if (console) {
        val client = station(directory)
        val stopped = CountDownLatch(1)
        Runtime.getRuntime().addShutdownHook(Thread { stopped.countDown(); client.close() })
        try { stopped.await() } finally { client.close() }
        return
    }
    val api = Advapi32.INSTANCE
    val callback = Winsvc.SERVICE_MAIN_FUNCTION { _, _ ->
        val stopping = CountDownLatch(1)
        val state = Winsvc.SERVICE_STATUS().apply { dwServiceType = WinNT.SERVICE_WIN32_OWN_PROCESS }
        var registered: Winsvc.SERVICE_STATUS_HANDLE? = null
        fun update(current: Int, error: Int = 0) {
            synchronized(state) {
                state.dwCurrentState = current
                state.dwWin32ExitCode = error
                state.dwControlsAccepted = if (current == Winsvc.SERVICE_RUNNING) Winsvc.SERVICE_ACCEPT_STOP or Winsvc.SERVICE_ACCEPT_SHUTDOWN else 0
                state.dwWaitHint = if (current == Winsvc.SERVICE_START_PENDING || current == Winsvc.SERVICE_STOP_PENDING) 10_000 else 0
                state.dwCheckPoint = if (state.dwWaitHint != 0) 1 else 0
                registered?.let { api.SetServiceStatus(it, state) }
            }
        }
        val handler = Winsvc.HandlerEx { control, _, _, _ ->
            when (control) {
                Winsvc.SERVICE_CONTROL_STOP, Winsvc.SERVICE_CONTROL_SHUTDOWN -> {
                    update(Winsvc.SERVICE_STOP_PENDING)
                    stopping.countDown()
                }
                Winsvc.SERVICE_CONTROL_INTERROGATE -> synchronized(state) { registered?.let { api.SetServiceStatus(it, state) } }
            }
            WinError.ERROR_SUCCESS
        }
        registered = api.RegisterServiceCtrlHandlerEx(service, handler, null)
        if (registered != null) {
            update(Winsvc.SERVICE_START_PENDING)
            try {
                station(directory).use {
                    update(Winsvc.SERVICE_RUNNING)
                    stopping.await()
                    update(Winsvc.SERVICE_STOP_PENDING)
                }
                update(Winsvc.SERVICE_STOPPED)
            } catch (_: Exception) { update(Winsvc.SERVICE_STOPPED, WinError.ERROR_SERVICE_NOT_ACTIVE) }
        }
        java.lang.ref.Reference.reachabilityFence(handler)
    }
    @Suppress("UNCHECKED_CAST")
    val entries = Winsvc.SERVICE_TABLE_ENTRY().toArray(2) as Array<Winsvc.SERVICE_TABLE_ENTRY>
    entries[0].lpServiceName = service
    entries[0].lpServiceProc = callback
    check(api.StartServiceCtrlDispatcher(entries)) { "Windows service error ${Native.getLastError()}" }
    java.lang.ref.Reference.reachabilityFence(callback)
}

internal fun stationDirectory(): Path = Path.of(System.getenv("ProgramData") ?: error("ProgramData unavailable"), "Govorun", "Station")

private fun station(path: Path): DesktopSession {
    val config = Json { ignoreUnknownKeys = true }.decodeFromString<StationOptions>(Files.readString(path.resolve("station.json")).removePrefix("\uFEFF"))
    require(config.name.isNotBlank() && config.quota >= 0)
    return DesktopSession(path, config)
}
