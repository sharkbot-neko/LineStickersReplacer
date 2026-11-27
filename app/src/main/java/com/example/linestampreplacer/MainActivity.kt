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
import java.util.LinkedHashSet
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private val requestCode = 1001
    private val uiHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "sticker-actions") }

    private lateinit var statusText: TextView
    private lateinit var linePathInput: EditText
    private lateinit var saveRootInput: EditText
    private lateinit var searchInput: EditText
    private lateinit var selectionCount: TextView
    private lateinit var backupCheck: CheckBox
    private lateinit var convertCheck: CheckBox
    private lateinit var stickerGrid: RecyclerView

    private var shell: IRemoteShellService? = null
    private var shellClient: ShellClient? = null
    private var bindingService = false
    private var permissionRequestSent = false
    private lateinit var serviceArgs: Shizuku.UserServiceArgs

    private val allItems = mutableListOf<StickerFile>()
    private val itemsByPath = LinkedHashMap<String, StickerFile>()
    private val selectedPaths = LinkedHashSet<String>()
    private var pendingReplaceTarget: StickerFile? = null

    private lateinit var adapter: StickerAdapter
    private lateinit var thumbnails: ThumbnailLoader
    private var progressDialog: AlertDialog? = null

    private val replaceLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) onReplacementPicked(uri)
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
                refreshList()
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

        findViewById<Button>(R.id.refreshButton).setOnClickListener { refreshList() }
        findViewById<Button>(R.id.selectAllButton).setOnClickListener { selectAll() }
        findViewById<Button>(R.id.clearButton).setOnClickListener { clearSelection() }
        findViewById<Button>(R.id.saveButton).setOnClickListener { saveSelected() }
        findViewById<Button>(R.id.replaceButton).setOnClickListener { pickReplacement() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = applyFilter()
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

    private fun refreshList() {
        val client = shellClient
        if (client == null) {
            toast("Shizuku のシェルサービスに接続されていません")
            return
        }

        val root = linePathInput.text.toString().trim().trimEnd('/')
        showProgress("スタンプ一覧を読み込み中...")
        ioExecutor.execute {
            try {
                val command =
                    "find ${shellQuote(root)} -type f | while IFS= read -r f; do stat -c '%s|%Y|%n' \"\$f\"; done"
                val output = client.execOk(command)
                val parsed = output.lineSequence().mapNotNull { line -> parseSticker(line, root) }.toList()
                    .sortedBy { it.relativePath }

                uiHandler.post {
                    allItems.clear()
                    allItems.addAll(parsed)
                    itemsByPath.clear()
                    parsed.forEach { itemsByPath[it.path] = it }
                    selectedPaths.retainAll(itemsByPath.keys)
                    thumbnails.reset()
                    applyFilter()
                    setStatus("接続済み (uid=${Shizuku.getUid()}) / ${parsed.size} 件の画像")
                }
            } catch (t: Throwable) {
                val message = "読み込み失敗: ${t.message ?: t}"
                uiHandler.post { setStatus(message); toast(message) }
            } finally {
                uiHandler.post { dismissProgress() }
            }
        }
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

    private fun applyFilter() {
        val query = searchInput.text.toString().trim()
        val visible = if (query.isEmpty()) {
            allItems.toList()
        } else {
            allItems.filter { it.relativePath.contains(query, ignoreCase = true) }
        }
        adapter.submit(visible, selectedPaths)
        updateSelectionCount()
    }

    private fun updateSelectionCount() {
        selectionCount.text = "選択: ${selectedPaths.size}"
    }

    private fun toggleSelection(path: String) {
        if (!selectedPaths.add(path)) selectedPaths.remove(path)
        adapter.submit(adapter.displayedItems(), selectedPaths)
        updateSelectionCount()
    }

    private fun selectAll() {
        adapter.displayedItems().forEach { selectedPaths.add(it.path) }
        adapter.submit(adapter.displayedItems(), selectedPaths)
        updateSelectionCount()
    }

    private fun clearSelection() {
        selectedPaths.clear()
        adapter.submit(adapter.displayedItems(), selectedPaths)
        updateSelectionCount()
    }

    private fun selectedItems(): List<StickerFile> = selectedPaths.mapNotNull { itemsByPath[it] }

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
        val target = selectedItems().singleOrNull()
        if (target == null) {
            toast("置き換える画像を 1 つだけ選択してください")
            return
        }
        pendingReplaceTarget = target
        replaceLauncher.launch(arrayOf("image/*"))
    }

    private fun onReplacementPicked(uri: Uri) {
        val target = pendingReplaceTarget ?: return
        pendingReplaceTarget = null

        val incomingDir = File(getExternalFilesDir(null), "incoming").apply { mkdirs() }
        val raw = File(incomingDir, "replacement_raw")
        val converted = File(incomingDir, "replacement_512.png")
        val convert = convertCheck.isChecked

        ioExecutor.execute {
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    raw.outputStream().use { output -> input.copyTo(output) }
                } ?: throw IllegalStateException("画像を読み込めませんでした")

                val source = if (convert) {
                    val original = BitmapFactory.decodeFile(raw.path)
                        ?: throw IllegalStateException("画像をデコードできませんでした")
                    val scaled = Bitmap.createScaledBitmap(original, 512, 512, true)
                    scaled.compress(Bitmap.CompressFormat.PNG, 100, converted.outputStream())
                    original.recycle()
                    scaled.recycle()
                    converted
                } else {
                    raw
                }

                uiHandler.post { confirmReplace(target, source) }
            } catch (t: Throwable) {
                val message = "画像の準備に失敗: ${t.message}"
                uiHandler.post { setStatus(message); toast(message) }
            }
        }
    }

    private fun confirmReplace(target: StickerFile, source: File) {
        val backup = backupCheck.isChecked
        val message = buildString {
            append("「${target.relativePath}」を置き換えます。\n")
            append("元の画像: ${formatSize(target.size)}\n")
            if (backup) append("置き換え前にバックアップを作成します。\n")
            if (convertCheck.isChecked) append("選択画像を 512x512 PNG に変換します。")
        }
        AlertDialog.Builder(this)
            .setTitle("画像を置き換え")
            .setMessage(message)
            .setPositiveButton("実行") { _, _ -> doReplace(target, source) }
            .setNegativeButton("キャンセル", null)
            .show()
    }

    private fun doReplace(target: StickerFile, source: File) {
        val saveRoot = saveRootInput.text.toString().trim().trimEnd('/')
        val backup = backupCheck.isChecked
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val backupPath = "$saveRoot/backup/$stamp/${target.pack}/${target.name}"

        runBackground(
            message = "置き換え中...",
            action = {
                val script = StringBuilder("set -e\n")
                script.append("test -f ${shellQuote(target.path)}\n")
                if (backup) {
                    script.append("mkdir -p ${shellQuote(backupPath.substringBeforeLast('/'))}\n")
                    script.append("cp ${shellQuote(target.path)} ${shellQuote(backupPath)}\n")
                }
                script.append("cp ${shellQuote(source.path)} ${shellQuote(target.path)}\n")
                requireShell().execOk(script.toString())
                "「${target.relativePath}」を置き換えました"
            },
            onSuccess = {
                thumbnails.cacheFileFor(target).delete()
                refreshList()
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
                selectedPaths.clear()
                selectedPaths.add(item.path)
                applyFilter()
                pickReplacement()
            }
            .setNeutralButton("保存") { _, _ ->
                selectedPaths.clear()
                selectedPaths.add(item.path)
                applyFilter()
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
