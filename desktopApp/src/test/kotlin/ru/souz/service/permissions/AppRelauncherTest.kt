package ru.souz.service.permissions

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import javax.tools.ToolProvider
import kotlin.io.path.createDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppRelauncherTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `source launcher passes paths with spaces through the Java argument file`() {
        val classes = temp.resolve("class path").createDirectory()
        val source = temp.resolve("MainKt.java").apply {
            writeText("""
                package ru.souz;
                public class MainKt {
                    public static void main(String[] args) {
                        System.out.println(System.getProperty("souz.desktop.relaunch.args"));
                        System.out.print(System.getProperty("java.io.tmpdir"));
                    }
                }
            """.trimIndent())
        }
        val compiler = ToolProvider.getSystemJavaCompiler()
        assertEquals(0, compiler.run(null, null, null, "-d", classes.toString(), source.toString()))

        val file = temp.resolve("Java arguments.txt")
        AppRelauncher.writeWindowsSourceArguments(file, classes.toString())
        val java = Path.of(System.getProperty("java.home"), "bin", "java")
        val process = ProcessBuilder(java.toString(), "@$file").redirectErrorStream(true).start()
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.exitValue(), output)
            assertEquals(listOf(file, temp), output.lines().map { Path.of(it) })
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
        }
    }
}
