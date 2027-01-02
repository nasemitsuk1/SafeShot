package com.safeshot.app.core.shizuku

import android.util.Log
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuRemoteProcess
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

interface ShellCommandRunner {
    fun isAvailable(): Boolean
    fun exec(vararg command: String, timeoutMs: Long = 5_000L): ShellResult
}

object ShizukuShellExecutor : ShellCommandRunner {

    private const val LOG_TAG = "ShizukuShell"

    private val newProcessMethod by lazy {
        runCatching {
            Shizuku::class.java.getDeclaredMethod(
                "newProcess",
                Array<String>::class.java,
                Array<String>::class.java,
                String::class.java
            ).apply { isAccessible = true }
        }.getOrNull()
    }

    override fun isAvailable(): Boolean = ShizukuBridge.isReady()

    override fun exec(vararg command: String, timeoutMs: Long): ShellResult {
        if (command.isEmpty()) {
            return ShellResult(-1, "", "Empty command")
        }
        ShizukuBridge.ensureHiddenApiBypassInitialized()
        if (!ShizukuBridge.isReady()) {
            return ShellResult(-1, "", "Shizuku is not ready")
        }
        val method = newProcessMethod
            ?: return ShellResult(-1, "", "Shizuku.newProcess unavailable")

        var process: Process? = null
        return try {
            val cmdArray: Array<String> = arrayOf(*command)
            process = method.invoke(null, cmdArray, null, null) as? Process
                ?: return ShellResult(-1, "", "Failed to spawn Shizuku process")

            val outBuffer = ByteArrayOutputStream()
            val errBuffer = ByteArrayOutputStream()
            val stdoutThread = startDrainThread(process.inputStream, outBuffer, "shizuku-stdout")
            val stderrThread = startDrainThread(process.errorStream, errBuffer, "shizuku-stderr")

            val safeTimeoutMs = timeoutMs.coerceAtLeast(500L)
            val completed = if (process is ShizukuRemoteProcess) {
                process.waitForTimeout(safeTimeoutMs, TimeUnit.MILLISECONDS)
            } else {
                process.waitFor(safeTimeoutMs, TimeUnit.MILLISECONDS)
            }

            if (!completed) {
                process.destroy()
                stdoutThread.join(250L)
                stderrThread.join(250L)
                Log.w(LOG_TAG, "Command timed out (${safeTimeoutMs}ms): ${command.joinToString(" ")}")
                return ShellResult(
                    exitCode = -1,
                    stdout = outBuffer.toString(Charsets.UTF_8.name()),
                    stderr = "Command timed out after ${safeTimeoutMs}ms"
                )
            }

            val exitCode = if (process is ShizukuRemoteProcess) {
                process.waitFor()
            } else {
                process.exitValue()
            }
            stdoutThread.join(1_000L)
            stderrThread.join(1_000L)

            val stdout = outBuffer.toString(Charsets.UTF_8.name())
            val stderr = errBuffer.toString(Charsets.UTF_8.name())
            if (exitCode != 0) {
                Log.w(LOG_TAG, "Command failed (exit=$exitCode): ${command.joinToString(" ")} | err=$stderr")
            }
            ShellResult(
                exitCode = exitCode,
                stdout = stdout,
                stderr = stderr
            )
        } catch (t: Throwable) {
            Log.w(LOG_TAG, "Command threw for ${command.joinToString(" ")}", t)
            ShellResult(-1, "", t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { process?.inputStream?.close() }
            runCatching { process?.errorStream?.close() }
            runCatching { process?.outputStream?.close() }
            runCatching { process?.destroy() }
        }
    }

    private fun startDrainThread(
        input: InputStream,
        output: ByteArrayOutputStream,
        threadName: String
    ): Thread {
        return Thread({
            runCatching {
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                }
            }
        }, threadName).apply {
            isDaemon = true
            start()
        }
    }
}
