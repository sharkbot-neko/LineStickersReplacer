package com.example.linestampreplacer

import android.os.Bundle
import androidx.annotation.Keep
import java.io.InputStream
import java.io.InputStreamReader
import java.io.BufferedReader
import kotlin.text.Charsets

/**
 * Shizuku の UserService として shell (uid 2000) / root 権限で動作するサービス。
 * AndroidManifest への登録は不要（Shizuku が APK から直接ロードする）。
 */
@Keep
class RemoteShellService : IRemoteShellService.Stub() {

    override fun destroy() {
        // Shizuku から破棄を要求されたらプロセスを終了する
        System.exit(0)
    }

    override fun exec(command: String): Bundle {
        val result = Bundle()
        if (command.isBlank()) {
            result.putInt(KEY_EXIT, -1)
            result.putString(KEY_ERR, "empty command")
            return result
        }

        var process: Process? = null
        try {
            process = Runtime.getRuntime().exec(arrayOf("sh", "-c", command))
            val out = StringBuilder()
            val err = StringBuilder()

            // stdout / stderr を同時に読まないとパイプが詰まってデッドロックすることがある
            val outThread = Thread { drain(process.inputStream, out) }
            val errThread = Thread { drain(process.errorStream, err) }
            outThread.isDaemon = true
            errThread.isDaemon = true
            outThread.start()
            errThread.start()

            val exitCode = process.waitFor()
            outThread.join(READ_TIMEOUT_MS)
            errThread.join(READ_TIMEOUT_MS)

            result.putInt(KEY_EXIT, exitCode)
            result.putString(KEY_OUT, out.toString())
            result.putString(KEY_ERR, err.toString())
        } catch (t: Throwable) {
            result.putInt(KEY_EXIT, -1)
            result.putString(KEY_ERR, t.message ?: t.toString())
        } finally {
            process?.destroy()
        }
        return result
    }

    private fun drain(input: InputStream, target: StringBuilder) {
        try {
            BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    if (target.length > MAX_OUTPUT_CHARS) {
                        target.append("\n[truncated]")
                        break
                    }
                    target.append(line).append('\n')
                }
            }
        } catch (_: Throwable) {
            // 読み取り失敗は無視し、exit コードと err 側で判断する
        }
    }

    private companion object {
        const val KEY_EXIT = "exit"
        const val KEY_OUT = "out"
        const val KEY_ERR = "err"
        const val MAX_OUTPUT_CHARS = 8 * 1024 * 1024
        const val READ_TIMEOUT_MS = 10_000L
    }
}
