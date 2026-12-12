package ru.govorun.desktop

import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.awt.ComposeWindow
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import java.awt.Dimension
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.nio.file.Path
import javax.swing.JOptionPane

fun main(args: Array<String>) {
    if (args.firstOrNull() == "--version") { println("Govorun 0.4.2"); return }
    val override = args.firstOrNull { it.startsWith("--profile=") }?.substringAfter('=')?.let(Path::of)
    if ("--station" in args || "--station-console" in args) {
        runStation(override ?: stationDirectory(), "--station-console" in args)
        return
    }
    val directory = override ?: profileDirectory()
    val client = try { DesktopSession(directory) } catch (error: Exception) {
        JOptionPane.showMessageDialog(null, error.message ?: "Не удалось открыть профиль", "Говорун", JOptionPane.ERROR_MESSAGE)
        return
    }
    Runtime.getRuntime().addShutdownHook(Thread { client.close() })
    application {
        val state by client.state.collectAsState()
        val ptt = remember { PttKey() }
        Window(
            onCloseRequest = { client.close(); exitApplication() },
            title = if (state.title.isEmpty()) "Говорун" else "${state.title} · Говорун",
            icon = painterResource("govorun.svg"),
            state = rememberWindowState(width = 1260.dp, height = 820.dp),
            onPreviewKeyEvent = { event ->
                val key = listOf(Key.F6, Key.F7, Key.F8, Key.F9, Key.F10, Key.F11, Key.F12)[state.preferences.key - 6]
                if (event.key == key && state.active.isNotEmpty()) {
                    if (event.type == KeyEventType.KeyDown && !ptt.pressed) { ptt.pressed = true; client.start() }
                    if (event.type == KeyEventType.KeyUp && ptt.pressed) { ptt.pressed = false; client.release() }
                    true
                } else if (event.key == Key.Escape && event.type == KeyEventType.KeyDown && state.live) {
                    client.stop(); true
                } else false
            },
        ) {
            WindowSafety(window, ptt, client)
            GovorunDesk(window, client, state)
        }
    }
}

private class PttKey { var pressed = false }

@androidx.compose.runtime.Composable
private fun WindowSafety(window: ComposeWindow, ptt: PttKey, client: DesktopSession) {
    DisposableEffect(window) {
        window.minimumSize = Dimension(810, 580)
        val listener = object : WindowAdapter() {
            override fun windowLostFocus(event: WindowEvent) {
                ptt.pressed = false
                client.release()
            }
        }
        window.addWindowFocusListener(listener)
        onDispose { window.removeWindowFocusListener(listener) }
    }
}
