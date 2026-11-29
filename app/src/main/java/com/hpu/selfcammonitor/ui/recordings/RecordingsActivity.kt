package com.hpu.selfcammonitor.ui.recordings

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.ui.video.VideoListActivity
import com.hpu.selfcammonitor.utils.DateFolder
import com.hpu.selfcammonitor.utils.StorageUtil
import com.hpu.selfcammonitor.utils.StorageUtil.DeleteResult
import com.hpu.selfcammonitor.utils.ToastUtil
import com.hpu.selfcammonitor.utils.VideoItem
import java.io.InputStream

/**
 * 录像日期列表（MediaStore 单一数据源）：把 MediaStore 中的录像按天聚合成日期分组。
 */
class RecordingsActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: FolderAdapter
    private lateinit var tvFileCount: TextView
    private lateinit var tvSelectedCount: TextView
    private lateinit var btnSelectAll: Button
    private lateinit var btnCancelSelect: Button
    private lateinit var btnDelete: Button
    private lateinit var btnExport: Button
    private lateinit var buttonCard: LinearLayout
    private lateinit var btnBack: ImageButton
    private lateinit var emptyView: LinearLayout

    private var folderList: List<DateFolder> = emptyList()
    private var isSelectMode = false
    private val selectedFolders = mutableSetOf<DateFolder>()

    // 当前展示的对话框，onDestroy 时统一 dismiss，避免窗口泄漏
    private var activeDialog: AlertDialog? = null

    // 需用户授权后才能删除的录像（Android 10+ 非本 App 归属条目）
    private var pendingDeleteUris = mutableListOf<Uri>()

    private val deletePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && pendingDeleteUris.isNotEmpty()) {
            var ok = 0
            for (uri in pendingDeleteUris) if (StorageUtil.deleteVideo(this, uri)) ok++
            pendingDeleteUris.clear()
            ToastUtil.show(this, "已删除 $ok 个视频")
            exitSelectMode()
            loadFolderList()
        } else {
            pendingDeleteUris.clear()
        }
    }

    private fun showManagedDialog(builder: AlertDialog.Builder): AlertDialog {
        activeDialog?.dismiss()
        return builder.create().also { activeDialog = it; it.show() }
    }

    private val pickDocumentLauncher = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri?.let { exportSelectedFolders(it) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_recordings)

        recyclerView = findViewById(R.id.recyclerView)
        recyclerView.layoutManager = LinearLayoutManager(this)
        tvFileCount = findViewById(R.id.tvFileCount)
        tvSelectedCount = findViewById(R.id.tvSelectedCount)
        btnSelectAll = findViewById(R.id.btnSelectAll)
        btnCancelSelect = findViewById(R.id.btnCancelSelect)
        btnDelete = findViewById(R.id.btnDelete)
        btnExport = findViewById(R.id.btnExport)
        buttonCard = findViewById(R.id.buttonCard)
        emptyView = findViewById(R.id.emptyView)
        btnBack = findViewById(R.id.btnBack)
        btnBack.setOnClickListener { if (isSelectMode) exitSelectMode() else finish() }

        setupAdapter()
        btnSelectAll.setOnClickListener {
            if (selectedFolders.size == folderList.size) selectedFolders.clear()
            else { selectedFolders.clear(); selectedFolders.addAll(folderList) }
            adapter.selectedFolders = selectedFolders
            adapter.notifyDataSetChanged()
            adapter.onSelectionChanged?.invoke(selectedFolders.size)
            updateSelectedCount()
            updateDeleteButton()
        }
        btnCancelSelect.setOnClickListener { exitSelectMode() }
        btnDelete.setOnClickListener { deleteSelectedFolders() }
        btnExport.setOnClickListener { if (selectedFolders.isNotEmpty()) showExportFolderSelector() }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { if (isSelectMode) exitSelectMode() else finish() }
        })
    }

    override fun onResume() {
        super.onResume()
        loadFolderList()
    }

    // 代次号防止旧的后台查询结果覆盖新结果
    private var loadGeneration = 0

    /** 从 MediaStore 查询所有录像并聚合，查询放后台，结果回主线程统一刷新 */
    private fun loadFolderList() {
        val gen = ++loadGeneration
        Thread {
            val videos = StorageUtil.queryVideos(this)
            val groups = videos.groupBy { it.dateFolder }
                .map { (date, items) -> DateFolder(date, items) }
                .sortedByDescending { it.date }
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != loadGeneration) return@runOnUiThread
                folderList = groups
                adapter.updateData(folderList)
                updateFileCountDisplay()
                updateEmptyState()
            }
        }.start()
    }

    private fun setupAdapter() {
        adapter = FolderAdapter(
            folders = folderList.toMutableList(),
            onFolderClick = { folder ->
                val intent = Intent(this, VideoListActivity::class.java)
                intent.putExtra("date_folder", folder.date)
                startActivity(intent)
            },
            onFolderLongClick = { folder ->
                if (!isSelectMode) { enterSelectMode(folder); true } else false
            }
        )
        adapter.onSelectionChanged = { runOnUiThread { updateSelectedCount(); updateDeleteButton() } }
        recyclerView.adapter = adapter
    }

    private fun updateEmptyState() {
        emptyView.visibility = if (folderList.isEmpty()) View.VISIBLE else View.GONE
        recyclerView.visibility = if (folderList.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun enterSelectMode(firstFolder: DateFolder) {
        isSelectMode = true
        selectedFolders.clear()
        selectedFolders.add(firstFolder)
        adapter.isSelectMode = true
        adapter.selectedFolders = selectedFolders
        adapter.onSelectionChanged?.invoke(selectedFolders.size)
        adapter.notifyDataSetChanged()
        showSelectUI()
        updateSelectedCount()
        updateDeleteButton()
    }

    private fun exitSelectMode() {
        isSelectMode = false
        selectedFolders.clear()
        adapter.isSelectMode = false
        adapter.selectedFolders = selectedFolders
        adapter.notifyDataSetChanged()
        hideSelectUI()
    }

    private fun updateDeleteButton() {
        btnDelete.isEnabled = selectedFolders.isNotEmpty()
        updateButtonCardVisibility()
    }

    private fun updateButtonCardVisibility() {
        buttonCard.visibility = if (isSelectMode && selectedFolders.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun showSelectUI() {
        btnBack.visibility = View.GONE
        tvFileCount.visibility = View.GONE
        btnSelectAll.visibility = View.VISIBLE
        tvSelectedCount.visibility = View.VISIBLE
        btnCancelSelect.visibility = View.VISIBLE
        updateSelectedCount()
        updateButtonCardVisibility()
    }

    private fun hideSelectUI() {
        btnBack.visibility = View.VISIBLE
        tvFileCount.visibility = View.VISIBLE
        btnSelectAll.visibility = View.GONE
        tvSelectedCount.visibility = View.GONE
        btnCancelSelect.visibility = View.GONE
        buttonCard.visibility = View.GONE
        updateFileCountDisplay()
    }

    private fun updateFileCountDisplay() {
        tvFileCount.text = "共 ${folderList.size} 个文件夹"
    }

    private fun updateSelectedCount() {
        tvSelectedCount.text = "已选 ${selectedFolders.size} 项"
    }

    private fun deleteSelectedFolders() {
        val toDelete = selectedFolders.toSet()
        if (toDelete.isEmpty()) return
        val total = toDelete.sumOf { it.count }
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("确认删除")
                .setMessage("删除 ${toDelete.size} 天的 $total 个视频？系统相册中也会同步消失。")
                .setPositiveButton("删除") { _, _ ->
                    // 批量删除放后台，避免大量 ContentResolver.delete 阻塞主线程
                    Thread {
                        var ok = 0
                        var authSender: android.content.IntentSender? = null
                        val needAuth = mutableListOf<android.net.Uri>()
                        for (folder in toDelete) {
                            for (video in folder.videos) {
                                when (val result = StorageUtil.deleteVideoDetailed(this, video.uri)) {
                                    is DeleteResult.Deleted -> ok++
                                    is DeleteResult.NeedAuth -> {
                                        needAuth.add(video.uri)
                                        if (authSender == null) authSender = result.sender
                                    }
                                    is DeleteResult.Failed -> Unit
                                }
                            }
                        }
                        runOnUiThread {
                            if (isFinishing || isDestroyed) return@runOnUiThread
                            if (authSender != null) {
                                pendingDeleteUris.clear()
                                pendingDeleteUris.addAll(needAuth)
                                deletePermissionLauncher.launch(
                                    IntentSenderRequest.Builder(authSender!!).build()
                                )
                            } else {
                                ToastUtil.show(this, "已删除 $ok 个视频")
                                exitSelectMode()
                                loadFolderList()
                            }
                        }
                    }.start()
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun showExportFolderSelector() {
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("选择导出位置")
                .setMessage("将选中的 ${selectedFolders.size} 天的视频导出到外部存储")
                .setPositiveButton("选择文件夹") { _, _ -> pickDocumentLauncher.launch(null) }
                .setNegativeButton("取消", null)
        )
    }

    private fun showExportProgressDialog(message: String): AlertDialog {
        val density = resources.displayMetrics.density
        val progressBar = ProgressBar(this).apply {
            isIndeterminate = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val textView = TextView(this).apply {
            text = message
            textSize = 16f
            setPadding((24 * density).toInt(), 0, 0, 0)
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            val hp = (24 * density).toInt()
            val vp = (16 * density).toInt()
            setPadding(hp, vp, hp, vp)
            addView(progressBar)
            addView(textView)
        }
        return AlertDialog.Builder(this).setView(container).setCancelable(true).create().also {
            activeDialog = it
            it.show()
        }
    }

    private fun exportSelectedFolders(treeUri: Uri) {
        val snapshot = selectedFolders.toList()
        if (snapshot.isEmpty()) return
        val allVideos = snapshot.flatMap { it.videos }
        if (allVideos.isEmpty()) { ToastUtil.show(this, "所选日期没有视频"); return }

        val progress = showExportProgressDialog("正在导出 ${allVideos.size} 个视频...")
        val rootDocument = DocumentFile.fromTreeUri(this, treeUri)
        if (rootDocument == null) {
            progress.dismiss()
            ToastUtil.show(this, "无法访问目标文件夹")
            return
        }

        // 文件复制放后台线程，避免多/大视频阻塞主线程导致 ANR
        Thread {
            var success = 0
            val failed = mutableListOf<String>()
            for (folder in snapshot) {
                val targetFolder = rootDocument.findFile(folder.date) ?: rootDocument.createDirectory(folder.date)
                if (targetFolder == null) {
                    folder.videos.forEach { failed.add("${folder.date}/${it.name}") }
                    continue
                }
                for (video in folder.videos) {
                    try {
                        if (copyUriToDocument(video, targetFolder)) success++ else failed.add("${folder.date}/${video.name}")
                    } catch (e: Exception) {
                        failed.add("${folder.date}/${video.name}")
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.dismiss()
                val message = if (failed.isEmpty()) "成功导出 $success 个文件"
                else "成功导出 $success 个文件，失败：${failed.joinToString(limit = 5)}"
                showManagedDialog(
                    AlertDialog.Builder(this).setTitle("导出完成").setMessage(message)
                        .setPositiveButton("确定") { _, _ -> exitSelectMode() }
                )
            }
        }.start()
    }

    private fun copyUriToDocument(video: VideoItem, targetDir: DocumentFile): Boolean {
        val destFile = targetDir.createFile("video/mp4", video.name) ?: return false
        return try {
            val destStream = contentResolver.openOutputStream(destFile.uri)
            if (destStream == null) {
                try { destFile.delete() } catch (_: Exception) {}
                false
            } else {
                val src: InputStream? = contentResolver.openInputStream(video.uri)
                if (src == null) {
                    try { destFile.delete() } catch (_: Exception) {}
                    false
                } else {
                    src.use { input -> destStream.use { out -> input.copyTo(out, 8192) } }
                    true
                }
            }
        } catch (e: Exception) {
            try { destFile.delete() } catch (_: Exception) {}
            Log.e("Export", "导出失败: ${video.name}", e)
            false
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        activeDialog?.dismiss()
        activeDialog = null
    }
}
