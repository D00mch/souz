package ru.souz.tool.desktop

import io.mockk.mockk
import org.junit.jupiter.api.io.TempDir
import ru.souz.llms.ToolInvocationMeta
import java.awt.Color
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class WindowsScreenCaptureTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun stitchesNegativeOriginsAndScaledPixels() {
        val stitched = stitchDesktopScreens(listOf(
            Rectangle(-4, -1, 4, 3) to solidImage(8, 6, Color.RED),
            Rectangle(0, 0, 5, 4) to solidImage(5, 4, Color.GREEN),
        ))

        assertEquals(9, stitched.width)
        assertEquals(5, stitched.height)
        assertEquals(Color.RED.rgb, stitched.getRGB(0, 0))
        assertEquals(Color.RED.rgb, stitched.getRGB(3, 2))
        assertEquals(Color.GREEN.rgb, stitched.getRGB(4, 1))
        assertEquals(Color.GREEN.rgb, stitched.getRGB(8, 4))
        assertEquals(Color.BLACK.rgb, stitched.getRGB(8, 0))
    }

    @Test
    fun failsWithoutDisplays() {
        assertFailsWith<IllegalStateException> { stitchDesktopScreens(emptyList()) }
    }

    @Test
    fun keepsBothCapturesWhenPrefixMatches() {
        val first = writeDesktopScreenshot(temp, "Screenshot_now", solidImage(1, 1, Color.RED))
        val second = writeDesktopScreenshot(temp, "Screenshot_now", solidImage(1, 1, Color.GREEN))

        assertNotEquals(first, second)
        assertEquals(Color.RED.rgb, ImageIO.read(first.toFile()).getRGB(0, 0))
        assertEquals(Color.GREEN.rgb, ImageIO.read(second.toFile()).getRGB(0, 0))
    }

    @Test
    fun usesWindowsOutputPathAndSanitizesSuffix() {
        val file = temp.resolve("saved.png")
        val tool = ToolTakeScreenshot(mockk(), captureOnWindows = { prefix ->
            assertTrue(prefix.endsWith("_local-name"))
            file
        })

        assertEquals(
            "Screenshot saved to: $file",
            tool.invoke(ToolTakeScreenshot.Input("../../local-name"), ToolInvocationMeta.localDefault()),
        )
    }

    private fun solidImage(width: Int, height: Int, color: Color) =
        BufferedImage(width, height, BufferedImage.TYPE_INT_RGB).apply {
            val graphics = createGraphics()
            try {
                graphics.color = color
                graphics.fillRect(0, 0, width, height)
            } finally {
                graphics.dispose()
            }
        }
}
