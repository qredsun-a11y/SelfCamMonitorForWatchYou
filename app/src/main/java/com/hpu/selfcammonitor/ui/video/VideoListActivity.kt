package com.hpu.selfcammonitor.ui.video

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.utils.StorageUtil
import com.hpu.selfcammonitor.utils.VideoItem
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录像列表（MediaStore 单一数据源）。
 * intent 传入 "date_folder"（yyyy-MM-dd）时按日期过滤，否则显示全部。
 */
class VideoListActivity : AppCompatActivity() {

    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: VideoAdapter
    private lateinit var tvTitle: TextView
    private lateinit var tvFileCount: TextView
    private lateinit var tvSelectedCount: TextView
    private lateinit var btnBack: ImageButton
    private lateinit var btnSelectAll: Button
    private lateinit var btnCancelSelect: Button
    private lateinit var btnDelete: Button
    private lateinit var btnExport: Button
    private lateinit var buttonCard: LinearLayout

    private lateinit var searchBar: CardView
    private lateinit var etSearch: EditText
    private lateinit var btnClearSearch: ImageButton

    private lateinit var emptyView: LinearLayout
    private lateinit var tvEmptyText: TextView

    private var allVideos: List<VideoItem> = emptyList()
    private var currentVideos: List<VideoItem> = emptyList()
    private var isSelectMode = false
    private val selectedVideos = mutableSetOf<VideoItem>()

    private var dateFolder: String? = null

    private val pickDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> uri?.let { exportSelectedVideos(it) } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_video_list)

        dateFolder = intent.getStringExtra("date_folder")
        initViews()
        setupAdapter()
        setupListeners()
        setupSearchBar()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isSelectMode) exitSelectMode() else finish()
            }
        })
    }

    override fun onResume() {
        super.onResume()
        loadVideos()   // 每次回到页面都刷新（录像可能在别处新增/删除）
    }

    private fun initViews() {
        recyclerView = findViewById(R.id.recyclerView)
        recyclerView.layoutManager = LinearLayoutManager(this)
        tvTitle = findViewById(R.id.tvTitle)
        tvFileCount = findViewById(R.id.tvFileCount)
        tvSelectedCount = findViewById(R.id.tvSelectedCount)
        btnBack = findViewById(R.id.btnBack)
        btnSelectAll = findViewById(R.id.btnSelectAll)
        btnCancelSelect = findViewById(R.id.btnCancelSelect)
        btnDelete = findViewById(R.id.btnDelete)
        btnExport = findViewById(R.id.btnExport)
        buttonCard = findViewById(R.id.buttonCard)
        searchBar = findViewById(R.id.searchBar)
        etSearch = findViewById(R.id.etSearch)
        btnClearSearch = findViewById(R.id.btnClearSearch)
        emptyView = findViewById(R.id.emptyView)
        tvEmptyText = findViewById(R.id.tvEmptyText)

        tvTitle.text = dateFolder ?: "全部录像"
    }

    private fun loadVideos() {
        val all = StorageUtil.queryVideos(this)
        allVideos = if (dateFolder.isNullOrEmpty()) all else all.filter { it.dateFolder == dateFolder }
        currentVideos = filterBySearch(allVideos, etSearch.text.toString())
        adapter.updateData(currentVideos)
        adapter.updateMetadata(buildDateTimeMap(currentVideos), buildDurationMap(currentVideos))
        updateFileCountDisplay()
        updateEmptyState()
    }

    /** MediaStore 已带时长/日期，直接格式化，不再用 MediaMetadataRetriever */
    private fun buildDateTimeMap(items: List<VideoItem>): Map<VideoItem, String> {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
        return items.associateWith { sdf.format(Date(it.dateAddedMs)) }
    }

    private fun buildDurationMap(items: List<VideoItem>): Map<VideoItem, String> {
        return items.associateWith { formatDuration(it.durationMs) }
    }

    private fun formatDuration(millis: Long): String {
        if (millis <= 0) return "0:00"
        val seconds = millis / 1000
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return if (hours > 0) String.format("%d:%02d:%02d", hours, minutes, secs)
        else String.format("%d:%02d", minutes, secs)
    }

    private fun setupAdapter() {
        adapter = VideoAdapter(
            inflater = layoutInflater,
            videos = currentVideos,
            onVideoPlayClick = { video -> if (!isSelectMode) playVideo(video) },
            onEnterSelectMode = { video -> if (!isSelectMode) enterSelectMode(video) }
        )
        adapter.onSelectionChanged = { runOnUiThread { updateSelectedCount(); updateDeleteButton() } }
        adapter.isSelectMode = isSelectMode
        adapter.selectedVideos = selectedVideos
        recyclerView.adapter = adapter
        loadVideos()
    }

    private fun setupSearchBar() {
        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                btnClearSearch.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                performSearch()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
        btnClearSearch.setOnClickListener {
            if (etSearch.text.isNotEmpty()) {
                etSearch.text.clear()
                performSearch()
            } else {
                etSearch.clearFocus()
                val imm = getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager
                imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
            }
        }
        etSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) { performSearch(); true } else false
        }
    }

    private fun filterBySearch(items: List<VideoItem>, raw: String): List<VideoItem> {
        val keyword = raw.trim().lowercase()
        return if (keyword.isEmpty()) items else items.filter { it.name.lowercase().contains(keyword) }
    }

    private fun performSearch() {
        currentVideos = filterBySearch(allVideos, etSearch.text.toString())
        adapter.updateData(currentVideos)
        adapter.updateMetadata(buildDateTimeMap(currentVideos), buildDurationMap(currentVideos))
        updateFileCountDisplay()
        updateEmptyState()
    }

    private fun updateEmptyState() {
        if (currentVideos.isEmpty()) {
            emptyView.visibility = View.VISIBLE
            recyclerView.visibility = View.GONE
            tvEmptyText.text = if (allVideos.isEmpty()) "暂无视频" else "没有匹配的视频"
        } else {
            emptyView.visibility = View.GONE
            recyclerView.visibility = View.VISIBLE
        }
    }

    private fun setupListeners() {
        btnBack.setOnClickListener { finish() }
        btnSelectAll.setOnClickListener {
            if (selectedVideos.size == currentVideos.size) selectedVideos.clear()
            else { selectedVideos.clear(); selectedVideos.addAll(currentVideos) }
            adapter.selectedVideos = selectedVideos
            adapter.onSelectionChanged?.invoke(selectedVideos.size)
            adapter.notifyDataSetChanged()
            updateSelectedCount()
            updateDeleteButton()
        }
        btnCancelSelect.setOnClickListener { exitSelectMode() }
        btnDelete.setOnClickListener { deleteSelectedVideos() }
        btnExport.setOnClickListener { if (selectedVideos.isNotEmpty()) showExportSelector() }
    }

    private fun enterSelectMode(firstVideo: VideoItem) {
        isSelectMode = true
        selectedVideos.clear()
        selectedVideos.add(firstVideo)
        adapter.isSelectMode = true
        adapter.selectedVideos = selectedVideos
        adapter.onSelectionChanged?.invoke(selectedVideos.size)
        adapter.notifyDataSetChanged()
        showSelectUI()
        updateSelectedCount()
        updateDeleteButton()
    }

    private fun exitSelectMode() {
        isSelectMode = false
        selectedVideos.clear()
        adapter.isSelectMode = false
        adapter.selectedVideos = selectedVideos
        adapter.onSelectionChanged?.invoke(0)
        adapter.notifyDataSetChanged()
        hideSelectUI()
    }

    private fun updateSelectedCount() {
        tvSelectedCount.text = "已选 ${selectedVideos.size} 项"
        Log.d("VideoList", "选中数量: ${selectedVideos.size}")
    }

    private fun updateDeleteButton() {
        btnDelete.isEnabled = selectedVideos.isNotEmpty()
        updateButtonCardVisibility()
    }

    private fun updateButtonCardVisibility() {
        buttonCard.visibility = if (isSelectMode && selectedVideos.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun showSelectUI() {
        btnBack.visibility = View.GONE
        tvTitle.visibility = View.GONE
        tvFileCount.visibility = View.GONE
        searchBar.visibility = View.GONE
        btnSelectAll.visibility = View.VISIBLE
        tvSelectedCount.visibility = View.VISIBLE
        btnCancelSelect.visibility = View.VISIBLE
        updateSelectedCount()
        updateButtonCardVisibility()
    }

    private fun hideSelectUI() {
        btnBack.visibility = View.VISIBLE
        tvTitle.visibility = View.VISIBLE
        tvFileCount.visibility = View.VISIBLE
        searchBar.visibility = View.VISIBLE
        btnSelectAll.visibility = View.GONE
        tvSelectedCount.visibility = View.GONE
        btnCancelSelect.visibility = View.GONE
        buttonCard.visibility = View.GONE
        updateFileCountDisplay()
    }

    private fun updateFileCountDisplay() {
        tvFileCount.text = "共 ${currentVideos.size} 个视频"
    }

    private fun deleteSelectedVideos() {
        val toDelete = selectedVideos.toSet()
        if (toDelete.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle("确认删除")
            .setMessage("删除 ${toDelete.size} 个视频？删除后系统相册中的对应视频也会消失。")
            .setPositiveButton("删除") { _, _ ->
                var ok = 0
                for (video in toDelete) if (StorageUtil.deleteVideo(this, video.uri)) ok++
                android.widget.Toast.makeText(this, "已删除 $ok 个视频", android.widget.Toast.LENGTH_SHORT).show()
                exitSelectMode()
                loadVideos()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showExportSelector() {
        AlertDialog.Builder(this)
            .setTitle("导出选中视频")
            .setMessage("将 ${selectedVideos.size} 个视频导出到外部存储")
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

    private fun exportSelectedVideos(treeUri: Uri) {
        if (selectedVideos.isEmpty()) return
        val progress = showExportProgressDialog("正在导出 ${selectedVideos.size} 个视频...")
        val rootDocument = DocumentFile.fromTreeUri(this, treeUri)
        var successCount = 0
        val failed = mutableListOf<String>()
        for (video in selectedVideos) {
            try {
                if (copyUriToDocument(video.uri, video.name, rootDocument)) successCount++
                else failed.add(video.name)
            } catch (e: Exception) {
                failed.add(video.name)
            }
        }
        progress.dismiss()
        val message = if (failed.isEmpty()) "成功导出 $successCount 个文件"
        else "成功导出 $successCount 个文件，失败：${failed.joinToString()}"
        AlertDialog.Builder(this).setTitle("导出完成").setMessage(message)
            .setPositiveButton("确定") { _, _ -> exitSelectMode() }.show()
    }

    private fun copyUriToDocument(sourceUri: Uri, fileName: String, rootDocument: DocumentFile?): Boolean {
        val destFile = rootDocument?.createFile("video/mp4", fileName) ?: return false
        return try {
            val destStream = contentResolver.openOutputStream(destFile.uri)
            if (destStream == null) {
                try { destFile.delete() } catch (_: Exception) {}
                false
            } else {
                val src: InputStream? = contentResolver.openInputStream(sourceUri)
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
            false
        }
    }

    private fun playVideo(video: VideoItem) {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(video.uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            startActivity(Intent.createChooser(intent, "播放视频"))
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "无法播放：${e.message}", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
