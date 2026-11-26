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
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.ui.video.VideoListActivity
import com.hpu.selfcammonitor.utils.DateFolder
import com.hpu.selfcammonitor.utils.StorageUtil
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
        adapter.updateData(folderList)
        updateFileCountDisplay()
        updateEmptyState()
    }

    /** 从 MediaStore 查询所有录像，按日期聚合成 DateFolder */
    private fun loadFolderList() {
        val videos = StorageUtil.queryVideos(this)
        folderList = videos.groupBy { it.dateFolder }
            .map { (date, items) -> DateFolder(date, items) }
            .sortedByDescending { it.date }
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
        AlertDialog.Builder(this)
            .setTitle("确认删除")
            .setMessage("删除 ${toDelete.size} 天的 $total 个视频？系统相册中也会同步消失。")
            .setPositiveButton("删除") { _, _ ->
                var ok = 0
                for (folder in toDelete) {
                    for (video in folder.videos) if (StorageUtil.deleteVideo(this, video.uri)) ok++
                }
                Toast.makeText(this, "已删除 $ok 个视频", Toast.LENGTH_SHORT).show()
                exitSelectMode()
                loadFolderList()
                adapter.updateData(folderList)
                updateFileCountDisplay()
                updateEmptyState()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportFolderSelector() {
        AlertDialog.Builder(this)
            .setTitle("选择导出位置")
            .setMessage("将选中的 ${selectedFolders.size} 天的视频导出到外部存储")
            .setPositiveButton("选择文件夹") { _, _ -> pickDocumentLauncher.launch(null) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportProgressDialog(message: String): AlertDialog {
        val density = resources.displayMetrics.density
        val progressBar = ProgressBar(this).apply { isIndeterminate = true }
        val textView = TextView(this).apply {
            text = message
            textSize = 16f
            setPadding((24 * density).toInt(), 0, 0, 0)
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
        return AlertDialog.Builder(this).setView(container).setCancelable(false).create().apply { show() }
    }

    private fun exportSelectedFolders(treeUri: Uri) {
        if (selectedFolders.isEmpty()) return
        val allVideos = selectedFolders.flatMap { it.videos }
        if (allVideos.isEmpty()) { Toast.makeText(this, "所选日期没有视频", Toast.LENGTH_SHORT).show(); return }

        val progress = showExportProgressDialog("正在导出 ${allVideos.size} 个视频...")
        val rootDocument = DocumentFile.fromTreeUri(this, treeUri)
        if (rootDocument == null) {
            progress.dismiss()
            Toast.makeText(this, "无法访问目标文件夹", Toast.LENGTH_SHORT).show()
            return
        }

        var success = 0
        val failed = mutableListOf<String>()
        for (folder in selectedFolders) {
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
        progress.dismiss()
        val message = if (failed.isEmpty()) "成功导出 $success 个文件"
        else "成功导出 $success 个文件，失败：${failed.joinToString(limit = 5)}"
        AlertDialog.Builder(this).setTitle("导出完成").setMessage(message)
            .setPositiveButton("确定") { _, _ -> exitSelectMode() }.show()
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
}
