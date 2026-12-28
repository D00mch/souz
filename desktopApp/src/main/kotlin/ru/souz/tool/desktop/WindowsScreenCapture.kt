package ru.souz.tool.desktop

import com.sun.jna.platform.win32.KnownFolders
import com.sun.jna.platform.win32.Shell32Util
import java.awt.GraphicsEnvironment
import java.awt.Rectangle
import java.awt.Robot
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

internal fun captureWindowsDesktop(filePrefix: String): Path {
    val screens = GraphicsEnvironment.getLocalGraphicsEnvironment().screenDevices
    val captures = screens.map { screen ->
        val bounds = screen.defaultConfiguration.bounds
        bounds to Robot(screen).createScreenCapture(bounds)
    }
    val image = stitchDesktopScreens(captures)
    val desktop = Path.of(Shell32Util.getKnownFolderPath(KnownFolders.FOLDERID_Desktop))
    return writeDesktopScreenshot(desktop, filePrefix, image)
}

internal fun stitchDesktopScreens(screens: List<Pair<Rectangle, BufferedImage>>): BufferedImage {
    check(screens.isNotEmpty()) { "No screens are available." }
    val desktop = screens.map { it.first }.reduce(Rectangle::union)
    val result = BufferedImage(desktop.width, desktop.height, BufferedImage.TYPE_INT_RGB)
    val graphics = result.createGraphics()
    try {
        // AWT provides logical monitor bounds and scales each capture to those coordinates.
        for ((bounds, image) in screens) {
            graphics.drawImage(image, bounds.x - desktop.x, bounds.y - desktop.y, bounds.width, bounds.height, null)
        }
    } finally {
        graphics.dispose()
    }
    return result
}

internal fun writeDesktopScreenshot(desktop: Path, filePrefix: String, image: BufferedImage): Path {
    // Leave room for the unique suffix on Windows filesystems.
    val file = Files.createTempFile(desktop, filePrefix.take(110) + "-", ".png")
    try {
        check(ImageIO.write(image, "png", file.toFile())) { "No PNG writer is available." }
        return file
    } catch (failure: Exception) {
        try {
            Files.deleteIfExists(file)
        } catch (cleanupFailure: Exception) {
            failure.addSuppressed(cleanupFailure)
        }
        throw failure
    }
}
