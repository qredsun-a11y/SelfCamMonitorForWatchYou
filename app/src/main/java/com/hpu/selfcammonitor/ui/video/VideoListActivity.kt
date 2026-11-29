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
import androidx.activity.result.IntentSenderRequest
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.cardview.widget.CardView
import androidx.documentfile.provider.DocumentFile
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.utils.StorageUtil
import com.hpu.selfcammonitor.utils.StorageUtil.DeleteResult
import com.hpu.selfcammonitor.utils.ToastUtil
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
            loadVideos()
        } else {
            pendingDeleteUris.clear()
        }
    }

    private fun showManagedDialog(builder: AlertDialog.Builder): AlertDialog {
        activeDialog?.dismiss()
        return builder.create().also { activeDialog = it; it.show() }
    }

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

    // MediaStore 查询放后台，用代次号防止旧结果覆盖新结果
    private var loadGeneration = 0

    private fun loadVideos() {
        val gen = ++loadGeneration
        val keyword = etSearch.text.toString()
        Thread {
            val all = StorageUtil.queryVideos(this)
            val filteredFolder = if (dateFolder.isNullOrEmpty()) all else all.filter { it.dateFolder == dateFolder }
            val result = filterBySearch(filteredFolder, keyword)
            runOnUiThread {
                if (isFinishing || isDestroyed || gen != loadGeneration) return@runOnUiThread
                allVideos = filteredFolder
                currentVideos = result
                adapter.updateData(currentVideos)
                adapter.updateMetadata(buildDateTimeMap(currentVideos), buildDurationMap(currentVideos))
                updateFileCountDisplay()
                updateEmptyState()
            }
        }.start()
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
        // 数据由 onResume 的 loadVideos() 统一加载，避免进页面查两遍 MediaStore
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
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("确认删除")
                .setMessage("删除 ${toDelete.size} 个视频？删除后系统相册中的对应视频也会消失。")
                .setPositiveButton("删除") { _, _ ->
                    // 批量删除放后台，避免大量 ContentResolver.delete 阻塞主线程
                    Thread {
                        var ok = 0
                        var authSender: android.content.IntentSender? = null
                        val needAuth = mutableListOf<android.net.Uri>()
                        for (video in toDelete) {
                            when (val result = StorageUtil.deleteVideoDetailed(this, video.uri)) {
                                is DeleteResult.Deleted -> ok++
                                is DeleteResult.NeedAuth -> {
                                    needAuth.add(video.uri)
                                    if (authSender == null) authSender = result.sender
                                }
                                is DeleteResult.Failed -> Unit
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
                                loadVideos()
                            }
                        }
                    }.start()
                }
                .setNegativeButton("取消", null)
        )
    }

    private fun showExportSelector() {
        showManagedDialog(
            AlertDialog.Builder(this)
                .setTitle("导出选中视频")
                .setMessage("将 ${selectedVideos.size} 个视频导出到外部存储")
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

    private fun exportSelectedVideos(treeUri: Uri) {
        val snapshot = selectedVideos.toList()
        if (snapshot.isEmpty()) return
        val progress = showExportProgressDialog("正在导出 ${snapshot.size} 个视频...")
        val rootDocument = DocumentFile.fromTreeUri(this, treeUri)
        if (rootDocument == null) {
            progress.dismiss()
            ToastUtil.show(this, "无法访问目标文件夹")
            return
        }
        // 文件复制放后台线程，避免多/大视频阻塞主线程导致 ANR
        Thread {
            var successCount = 0
            val failed = mutableListOf<String>()
            for (video in snapshot) {
                try {
                    if (copyUriToDocument(video.uri, video.name, rootDocument)) successCount++
                    else failed.add(video.name)
                } catch (e: Exception) {
                    failed.add(video.name)
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.dismiss()
                val message = if (failed.isEmpty()) "成功导出 $successCount 个文件"
                else "成功导出 $successCount 个文件，失败：${failed.joinToString(limit = 5)}${if (failed.size > 5) " 等 ${failed.size} 个" else ""}"
                showManagedDialog(
                    AlertDialog.Builder(this).setTitle("导出完成").setMessage(message)
                        .setPositiveButton("确定") { _, _ -> exitSelectMode() }
                )
            }
        }.start()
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
            ToastUtil.show(this, "无法播放：${e.message?.take(60) ?: "未知错误"}")
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        activeDialog?.dismiss()
        activeDialog = null
    }
}
