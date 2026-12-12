package ru.govorun.desktop

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.MaterialTheme
import androidx.compose.material.Surface
import androidx.compose.material.darkColors
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalComposeUiApi::class)
class InviteDialogTest {
    private val link = "govorun://join/1234567890abcdef?via=" + "0123456789abcdef".repeat(4) +
        "&lan=192.168.1.12:40555&relay=https://server.example/api"

    @Test fun renderedCodeCanBeScannedAtTheReportedWindowSizeAndWithDisplayScaling() {
        val windows = listOf(Triple(1365, 769, 1f), Triple(810, 580, 1f),
            Triple(1024, 600, 1.5f), Triple(1365, 769, 2f))
        for ((width, height, scale) in windows) {
            withDialog(width, height, scale) { scene ->
                val png = scene.render().use { image -> image.encodeToData()!!.use { it.bytes } }
                val frame = png.inputStream().use { ImageIO.read(it) }
                val pixels = frame.getRGB(0, 0, width, height, null, 0, width)
                val bitmap = BinaryBitmap(HybridBinarizer(RGBLuminanceSource(width, height, pixels)))
                val scanned = runCatching { QRCodeReader().decode(bitmap).text }.getOrNull()
                assertEquals(link, scanned, "QR on the rendered ${width}x${height} frame at scale $scale")

                val code = assertNotNull(scene.findNode {
                    "QR-код проекта" in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
                })
                val bounds = code.boundsInWindow
                assertEquals(code.size.width, code.size.height)
                assertEquals(code.size.width.toFloat(), bounds.width, 1f, "Clipped QR width")
                assertEquals(code.size.height.toFloat(), bounds.height, 1f, "Clipped QR height")
                assertTrue(assertNotNull(scene.withText("Приглашение в проект")).boundsInWindow.bottom <= bounds.top)
                assertTrue(bounds.bottom <= assertNotNull(scene.withText("Копировать ссылку")).boundsInWindow.top)
            }
        }
    }

    @Test fun copyingWritesTheInviteAndConfirmsItInsideTheDialog() {
        val clipboard = Clipboard("test")
        withDialog(clipboard = { clipboard }) { scene ->
            assertNull(scene.withText("Ссылка скопирована"))
            scene.clickCopy()
            assertEquals(link, clipboard.getData(DataFlavor.stringFlavor))
            assertNotNull(scene.withText("Ссылка скопирована"))
        }
    }

    @Test fun unavailableClipboardShowsAnErrorAndAllowsRetry() {
        val clipboard = Clipboard("test")
        var busy = true
        withDialog(clipboard = { if (busy) throw IllegalStateException("Clipboard busy") else clipboard }) { scene ->
            scene.clickCopy()
            assertNotNull(scene.withText("Не удалось скопировать ссылку. Попробуйте ещё раз."))
            assertNull(scene.withText("Ссылка скопирована"))
            busy = false
            scene.clickCopy()
            assertEquals(link, clipboard.getData(DataFlavor.stringFlavor))
            assertNotNull(scene.withText("Ссылка скопирована"))
        }
    }

    private fun withDialog(
        width: Int = 1365, height: Int = 769, scale: Float = 1f,
        clipboard: () -> Clipboard = { error("Clipboard not used in this test") },
        verify: (ImageComposeScene) -> Unit
    ) {
        val scene = ImageComposeScene(width, height, density = Density(scale)) {
            MaterialTheme(colors = darkColors()) {
                Surface(Modifier.fillMaxSize()) { Invite(link, clipboard) {} }
            }
        }
        try {
            scene.render().close()
            verify(scene)
        } finally {
            scene.close()
        }
    }

    private fun ImageComposeScene.clickCopy() {
        val button = assertNotNull(withText("Копировать ссылку"))
        assertTrue(button.config[SemanticsActions.OnClick].action!!.invoke())
        render().close()
    }

    private fun ImageComposeScene.withText(label: String) = findNode { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == label }
    }

    private fun ImageComposeScene.findNode(matches: (SemanticsNode) -> Boolean): SemanticsNode? {
        fun find(node: SemanticsNode): SemanticsNode? {
            if (matches(node)) return node
            return node.children.firstNotNullOfOrNull(::find)
        }
        return semanticsOwners.firstNotNullOfOrNull { find(it.rootSemanticsNode) }
    }
}
