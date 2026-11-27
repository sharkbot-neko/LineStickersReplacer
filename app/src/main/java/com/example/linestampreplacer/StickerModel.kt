package com.example.linestampreplacer

/** 1 つのスタンプ画像（LINE の stickers フォルダ直下のファイル） */
data class StickerFile(
    val path: String,
    val relativePath: String,
    val pack: String,
    val name: String,
    val size: Long,
    val modified: Long
)

data class ShellResult(
    val exitCode: Int,
    val out: String,
    val err: String
) {
    val ok: Boolean get() = exitCode == 0

    fun requireOk(): String {
        if (!ok) {
            throw IllegalStateException(
                err.ifBlank { "コマンドが失敗しました (exit=$exitCode)" }
            )
        }
        return out
    }
}

/** Shizuku のユーザーサービスを通じて shell コマンドを実行するクライアント */
class ShellClient(private val service: IRemoteShellService) {

    fun exec(command: String): ShellResult {
        val bundle = service.exec(command)
        return ShellResult(
            exitCode = bundle.getInt("exit", -1),
            out = bundle.getString("out").orEmpty(),
            err = bundle.getString("err").orEmpty()
        )
    }

    fun execOk(command: String): String = exec(command).requireOk()
}

/** shell 用にパスを安全にクォートする */
fun shellQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
