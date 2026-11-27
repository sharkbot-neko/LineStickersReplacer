package com.example.linestampreplacer

import android.content.ComponentName
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val requestCode = 1001
    private val pageSize = 24
    private val uiHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "sticker-actions") }

    private lateinit var statusText: TextView
    private lateinit var linePathInput: EditText
    private lateinit var saveRootInput: EditText
    private lateinit var searchInput: EditText
    private lateinit var selectionCount: TextView
    private lateinit var pageInfo: TextView
    private lateinit var prevPageButton: Button
    private lateinit var nextPageButton: Button
    private lateinit var backupCheck: CheckBox
    private lateinit var convertCheck: CheckBox
    private lateinit var stickerGrid: RecyclerView

    private var shell: IRemoteShellService? = null
    private var shellClient: ShellClient? = null
    private var bindingService = false
    private var permissionRequestSent = false
    private lateinit var serviceArgs: Shizuku.UserServiceArgs

    // 現在ページのアイテムだけを保持する（全件はメモリに載せない）
    private val itemsByPath = LinkedHashMap<String, StickerFile>()
    // ページをまたいで選択を保持するため、選択したアイテムだけは別途保持する
    private val selectedFiles = LinkedHashMap<String, StickerFile>()
    private var currentPage = 1
    private var totalPages = 1
    private var totalFiles = 0
    private var loadGeneration = 0
    private val pendingReplaceTargets = mutableListOf<StickerFile>()

    private lateinit var adapter: StickerAdapter
    private lateinit var thumbnails: ThumbnailLoader
    private var progressDialog: AlertDialog? = null

    private val replaceLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) onReplacementPicked(uris)
        }

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code != requestCode) return@OnRequestPermissionResultListener
        if (result == PackageManager.PERMISSION_GRANTED) {
            toast("Shizuku の許可を取得しました")
            onShizukuReady()
        } else {
            permissionRequestSent = false
            setStatus("Shizuku の許可がありません。アプリの許可が必要です。")
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener {
        onShizukuReady()
    }

    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shell = null
        shellClient = null
        bindingService = false
        permissionRequestSent = false
        setStatus("Shizuku サービスが停止しました。Shizuku を再起動してください。")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            bindingService = false
            if (binder != null && binder.pingBinder()) {
                shell = IRemoteShellService.Stub.asInterface(binder)
                shellClient = shell?.let { ShellClient(it) }
                setStatus("Shizuku 接続済み (uid=${Shizuku.getUid()})")
                loadPage()
            } else {
                setStatus("シェルサービスの接続に失敗しました")
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            bindingService = false
            shell = null
            shellClient = null
            setStatus("シェルサービスが切断されました")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        statusText = findViewById(R.id.statusText)
        linePathInput = findViewById(R.id.linePathInput)
        saveRootInput = findViewById(R.id.saveRootInput)
        searchInput = findViewById(R.id.searchInput)
        selectionCount = findViewById(R.id.selectionCount)
        pageInfo = findViewById(R.id.pageInfo)
        prevPageButton = findViewById(R.id.prevPageButton)
        nextPageButton = findViewById(R.id.nextPageButton)
        backupCheck = findViewById(R.id.backupCheck)
        convertCheck = findViewById(R.id.convertCheck)
        stickerGrid = findViewById(R.id.stickerGrid)

        adapter = StickerAdapter(
            onToggle = { path -> toggleSelection(path) },
            onLongPress = { path -> itemsByPath[path]?.let { showDetail(it) } },
            bindThumbnail = { item, view -> thumbnails.bind(item, view) }
        )
        stickerGrid.layoutManager = GridLayoutManager(this, 3)
        stickerGrid.adapter = adapter

        thumbnails = ThumbnailLoader(
            cacheDir = File(getExternalFilesDir(null), "thumbs"),
            shellProvider = { shellClient },
            uiHandler = uiHandler,
            onCacheReady = { adapter.notifyDataSetChanged() }
        )

        serviceArgs = Shizuku.UserServiceArgs(
            ComponentName(packageName, RemoteShellService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("sticker_shell")
            .tag("line_stamp_replacer_shell")
            .version(1)

        findViewById<Button>(R.id.refreshButton).setOnClickListener {
            currentPage = 1
            selectedFiles.clear()
            loadPage()
        }
        prevPageButton.setOnClickListener {
            if (currentPage > 1) {
                currentPage--
                loadPage()
            }
        }
        nextPageButton.setOnClickListener {
            if (currentPage < totalPages) {
                currentPage++
                loadPage()
            }
        }
        findViewById<Button>(R.id.selectAllButton).setOnClickListener { selectAll() }
        findViewById<Button>(R.id.clearButton).setOnClickListener { clearSelection() }
        findViewById<Button>(R.id.saveButton).setOnClickListener { saveSelected() }
        findViewById<Button>(R.id.replaceButton).setOnClickListener { pickReplacement() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                currentPage = 1
                loadPage()
            }
        })

        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        checkShizuku()
    }

    override fun onDestroy() {
        thumbnails.shutdown()
        ioExecutor.shutdownNow()
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        if (shell != null) {
            try {
                Shizuku.unbindUserService(serviceArgs, serviceConnection, true)
            } catch (_: Throwable) {
            }
        }
        dismissProgress()
        super.onDestroy()
    }

    // ---- Shizuku ------------------------------------------------------------

    private fun checkShizuku() {
        if (Shizuku.isPreV11() || !Shizuku.pingBinder()) {
            setStatus("Shizuku が見つかりません。Shizuku をインストールして起動してください。")
            return
        }
        onShizukuReady()
    }

    private fun onShizukuReady() {
        if (!Shizuku.pingBinder()) {
            setStatus("Shizuku が起動していません")
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            if (!permissionRequestSent) {
                permissionRequestSent = true
                setStatus("Shizuku の許可を待っています...")
                Shizuku.requestPermission(requestCode)
            }
            return
        }
        permissionRequestSent = false
        bindShellService()
    }

    private fun bindShellService() {
        if (shell != null || bindingService) return
        bindingService = true
        try {
            Shizuku.bindUserService(serviceArgs, serviceConnection)
            setStatus("シェルサービスに接続中...")
        } catch (t: Throwable) {
            bindingService = false
            setStatus("シェルサービスの開始に失敗: ${t.message}")
        }
    }

    private fun setStatus(message: String) {
        statusText.text = message
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ---- 一覧 ----------------------------------------------------------------

    /** 現在ページに必要なファイル名だけを shell で取得し、画像はこのページ分だけ読み込む */
    private fun loadPage() {
        val client = shellClient
        if (client == null) {
            toast("Shizuku のシェルサービスに接続されていません")
            return
        }

        val root = linePathInput.text.toString().trim().trimEnd('/')
        val query = searchInput.text.toString().trim()
        val generation = ++loadGeneration
        setStatus("ページを読み込み中...")

        ioExecutor.execute {
            try {
                val total = client.execOk("${baseFindCommand(root, query)} | wc -l")
                    .trim().toIntOrNull() ?: 0
                val pages = maxOf(1, (total + pageSize - 1) / pageSize)
                val page = minOf(currentPage, pages)
                val start = (page - 1) * pageSize + 1
                val end = page * pageSize
                val command = "${baseFindCommand(root, query)} | sort | sed -n '${start},${end}p' | " +
                        "while IFS= read -r f; do stat -c '%s|%Y|%n' \"\$f\"; done"
                val output = client.execOk(command)
                val parsed = output.lineSequence().mapNotNull { parseSticker(it, root) }.toList()

                // 検索入力やページ移動が連続した場合、古い結果は捨てる
                if (generation != loadGeneration) return@execute

                uiHandler.post {
                    if (generation != loadGeneration) return@post
                    currentPage = page
                    totalPages = pages
                    totalFiles = total
                    itemsByPath.clear()
                    parsed.forEach { itemsByPath[it.path] = it }
                    thumbnails.preparePage(parsed)
                    // ここで新しいページを渡す（古い displayedItems を再送信すると一覧が空になる）
                    adapter.submit(parsed, selectedFiles.keys)
                    updateSelectionCount()
                    updatePageInfo()
                    setStatus("接続済み (uid=${Shizuku.getUid()}) / 全 $totalFiles 件")
                }
            } catch (t: Throwable) {
                if (generation == loadGeneration) {
                    val message = "読み込み失敗: ${t.message ?: t}"
                    uiHandler.post { setStatus(message); toast(message) }
                }
            }
        }
    }

    private fun baseFindCommand(root: String, query: String): String {
        val find = "find ${shellQuote(root)} -type f"
        return if (query.isEmpty()) find else "$find | grep -i -F -- ${shellQuote(query)}"
    }

    private fun updatePageInfo() {
        pageInfo.text = "ページ $currentPage / $totalPages (全 $totalFiles 件)"
        prevPageButton.isEnabled = currentPage > 1
        nextPageButton.isEnabled = currentPage < totalPages
    }

    private fun parseSticker(line: String, root: String): StickerFile? {
        val parts = line.split("|", limit = 3)
        if (parts.size < 3) return null
        val path = parts[2]
        if (!path.startsWith(root)) return null
        val relative = path.removePrefix(root).trimStart('/')
        if (relative.isEmpty()) return null
        return StickerFile(
            path = path,
            relativePath = relative,
            pack = relative.substringBefore('/'),
            name = path.substringAfterLast('/'),
            size = parts[0].trim().toLongOrNull() ?: 0L,
            modified = parts[1].trim().toLongOrNull() ?: 0L
        )
    }

    private fun refreshAdapterSelection() {
        adapter.submit(adapter.displayedItems(), selectedFiles.keys)
        updateSelectionCount()
    }

    private fun updateSelectionCount() {
        selectionCount.text = "選択: ${selectedFiles.size}"
    }

    private fun toggleSelection(path: String) {
        val item = itemsByPath[path] ?: return
        if (selectedFiles.containsKey(path)) selectedFiles.remove(path) else selectedFiles[path] = item
        refreshAdapterSelection()
    }

    private fun selectAll() {
        adapter.displayedItems().forEach { selectedFiles[it.path] = it }
        refreshAdapterSelection()
    }

    private fun clearSelection() {
        selectedFiles.clear()
        refreshAdapterSelection()
    }

    private fun selectedItems(): List<StickerFile> = selectedFiles.values.toList()

    // ---- 保存 ----------------------------------------------------------------

    private fun saveSelected() {
        val targets = selectedItems()
        if (targets.isEmpty()) {
            toast("保存する画像を選択してください")
            return
        }
        val root = saveRootInput.text.toString().trim().trimEnd('/')
        if (root.isEmpty()) {
            toast("保存先を入力してください")
            return
        }

        runBackground("保存中...", {
            val script = StringBuilder("set -e\n")
            for (item in targets) {
                val dir = "$root/${item.pack}"
                // LINE のスタンプは拡張子なしで保存されていることが多いので .png を付ける
                val outName = if (item.name.contains('.')) item.name else "${item.name}.png"
                script.append("mkdir -p ${shellQuote(dir)}\n")
                script.append("cp ${shellQuote(item.path)} ${shellQuote("$dir/$outName")}\n")
            }
            requireShell().execOk(script.toString())
            "${targets.size} 件を $root に保存しました"
        })
    }

    // ---- 置き換え -------------------------------------------------------------

    private fun pickReplacement() {
        val targets = selectedItems()
        if (targets.isEmpty()) {
            toast("置き換える画像を選択してください")
            return
        }
        pendingReplaceTargets.clear()
        pendingReplaceTargets.addAll(targets)
        replaceLauncher.launch(arrayOf("image/*"))
    }

    private fun onReplacementPicked(uris: List<Uri>) {
        val targets = pendingReplaceTargets.toList()
        pendingReplaceTargets.clear()
        if (targets.isEmpty()) return

        // 1 枚なら全対象に適用、同数なら順番に対応付ける
        if (uris.size != 1 && uris.size != targets.size) {
            toast("画像は 1 枚、または置き換え先と同数（${targets.size} 枚）を選択してください")
            return
        }

        val incomingDir = File(getExternalFilesDir(null), "incoming").apply { mkdirs() }
        incomingDir.listFiles()?.forEach { if (it.isFile) it.delete() }
        val convert = convertCheck.isChecked
        val backup = backupCheck.isChecked

        ioExecutor.execute {
            try {
                val prepared = uris.mapIndexed { index, uri ->
                    val raw = File(incomingDir, "replacement_${index}_raw")
                    contentResolver.openInputStream(uri)?.use { input ->
                        raw.outputStream().use { output -> input.copyTo(output) }
                    } ?: throw IllegalStateException("画像を読み込めませんでした (${index + 1} 枚目)")

                    if (!convert) return@mapIndexed raw

                    val original = BitmapFactory.decodeFile(raw.path)
                        ?: throw IllegalStateException("画像をデコードできませんでした (${index + 1} 枚目)")
                    val scaled = Bitmap.createScaledBitmap(original, 512, 512, true)
                    val out = File(incomingDir, "replacement_${index}_512.png")
                    out.outputStream().use { scaled.compress(Bitmap.CompressFormat.PNG, 100, it) }
                    original.recycle()
                    scaled.recycle()
                    out
                }
                val sources = if (prepared.size == 1) List(targets.size) { prepared[0] } else prepared
                uiHandler.post { confirmReplace(targets, sources, convert, backup) }
            } catch (t: Throwable) {
                val message = "画像の準備に失敗: ${t.message}"
                uiHandler.post { setStatus(message); toast(message) }
            }
        }
    }

    private fun confirmReplace(
        targets: List<StickerFile>,
        sources: List<File>,
        converted: Boolean,
        backup: Boolean
    ) {
        val sameImage = sources.distinctBy { it.path }.size == 1
        val message = buildString {
            append("${targets.size} 件の画像を置き換えます。\n")
            if (sameImage) {
                append("選択した 1 枚をすべてに適用します。\n")
            } else {
                append("選択した ${sources.size} 枚を選択順に対応付けます。\n")
            }
            if (targets.size <= 8) {
                targets.forEachIndexed { index, target ->
                    val mapping = if (sameImage) "" else " ← 選択画像 ${index + 1}"
                    append("${index + 1}. ${target.relativePath}$mapping\n")
                }
            } else {
                append("例: ${targets.first().relativePath} ほか ${targets.size - 1} 件\n")
            }
            if (backup) append("置き換え前にバックアップを作成します。\n")
            if (converted) append("選択画像を 512x512 PNG に変換します。")
        }
        AlertDialog.Builder(this)
            .setTitle("画像を置き換え")
            .setMessage(message)
            .setPositiveButton("実行") { _, _ -> doReplace(targets, sources, backup) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun doReplace(targets: List<StickerFile>, sources: List<File>, backup: Boolean) {
        val saveRoot = saveRootInput.text.toString().trim().trimEnd('/')
        if (backup && saveRoot.isEmpty()) {
            toast("バックアップ先の保存先を入力してください")
            return
        }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())

        runBackground(
            message = "${targets.size} 件を置き換え中...",
            action = {
                val script = StringBuilder("set -e\n")
                // 先に全対象の存在を確認し、途中で失敗して半分だけ置き換わるのを防ぐ
                targets.forEach { script.append("test -f ${shellQuote(it.path)}\n") }
                targets.forEachIndexed { index, target ->
                    val source = sources[index]
                    val backupPath = "$saveRoot/backup/$stamp/${target.pack}/${target.name}"
                    if (backup) {
                        script.append("mkdir -p ${shellQuote(backupPath.substringBeforeLast('/'))}\n")
                        script.append("cp ${shellQuote(target.path)} ${shellQuote(backupPath)}\n")
                    }
                    script.append("cp ${shellQuote(source.path)} ${shellQuote(target.path)}\n")
                }
                requireShell().execOk(script.toString())
                "${targets.size} 件を置き換えました"
            },
            onSuccess = {
                targets.forEach { thumbnails.cacheFileFor(it).delete() }
                selectedFiles.clear()
                loadPage()
            }
        )
    }

    // ---- 詳細ダイアログ -------------------------------------------------------

    private fun showDetail(item: StickerFile) {
        val view = layoutInflater.inflate(R.layout.dialog_detail, null)
        val imageView = view.findViewById<ImageView>(R.id.detailImage)
        view.findViewById<TextView>(R.id.detailPath).text = item.relativePath
        view.findViewById<TextView>(R.id.detailInfo).text = buildString {
            append(formatSize(item.size))
            append(" / ")
            append(SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(item.modified * 1000)))
        }

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setPositiveButton("置き換え") { _, _ ->
                selectedFiles.clear()
                selectedFiles[item.path] = item
                refreshAdapterSelection()
                pickReplacement()
            }
            .setNeutralButton("保存") { _, _ ->
                selectedFiles.clear()
                selectedFiles[item.path] = item
                refreshAdapterSelection()
                saveSelected()
            }
            .setNegativeButton("閉じる", null)
            .show()

        thumbnails.loadLarge(item) { bitmap ->
            if (bitmap != null && dialog.isShowing) imageView.setImageBitmap(bitmap)
        }
    }

    // ---- 共通処理 -------------------------------------------------------------

    private fun requireShell(): ShellClient =
        shellClient ?: throw IllegalStateException("シェルサービスに接続されていません")

    private fun runBackground(
        message: String,
        action: () -> String,
        onSuccess: (() -> Unit)? = null
    ) {
        showProgress(message)
        ioExecutor.execute {
            var success: String? = null
            var failure: String? = null
            try {
                success = action()
            } catch (t: Throwable) {
                failure = t.message ?: t.toString()
            }
            uiHandler.post {
                dismissProgress()
                if (success != null) {
                    onSuccess?.invoke()
                    toast(success)
                    setStatus(success)
                } else {
                    val text = "失敗: $failure"
                    toast(text)
                    setStatus(text)
                }
            }
        }
    }

    private fun showProgress(message: String) {
        dismissProgress()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_progress, null)
        view.findViewById<TextView>(R.id.progressText).text = message
        progressDialog = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(false)
            .show()
    }

    private fun dismissProgress() {
        progressDialog?.dismiss()
        progressDialog = null
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format(Locale.getDefault(), "%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format(Locale.getDefault(), "%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}
