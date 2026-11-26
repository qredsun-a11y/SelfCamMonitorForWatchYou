package com.hpu.selfcammonitor.ui.video

import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.utils.FileSizeFormatter
import com.hpu.selfcammonitor.utils.VideoItem

class VideoAdapter(
    private val inflater: LayoutInflater,
    private var videos: List<VideoItem>,
    private val onVideoPlayClick: (VideoItem) -> Unit,     // 普通模式点击播放
    private val onEnterSelectMode: (VideoItem) -> Unit     // 长按进入多选模式
) : RecyclerView.Adapter<VideoAdapter.VideoViewHolder>() {

    var isSelectMode = false
    var selectedVideos = mutableSetOf<VideoItem>()
    var onSelectionChanged: ((Int) -> Unit)? = null

    private var dateTimeMap: Map<VideoItem, String> = emptyMap()
    private var durationMap: Map<VideoItem, String> = emptyMap()

    fun updateData(newVideos: List<VideoItem>) {
        this.videos = newVideos
        notifyDataSetChanged()
    }

    fun updateMetadata(dateTime: Map<VideoItem, String>, duration: Map<VideoItem, String>) {
        this.dateTimeMap = dateTime
        this.durationMap = duration
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VideoViewHolder {
        val view = inflater.inflate(R.layout.item_recording, parent, false)
        return VideoViewHolder(view)
    }

    override fun onBindViewHolder(holder: VideoViewHolder, position: Int) {
        val video = videos[position]
        holder.bind(video, dateTimeMap[video] ?: "", durationMap[video] ?: "", isSelectMode, selectedVideos.contains(video))

        holder.itemView.setOnClickListener(null)
        holder.itemView.setOnLongClickListener(null)
        holder.checkBox.setOnCheckedChangeListener(null)

        if (isSelectMode) {
            val clickListener = View.OnClickListener {
                val newChecked = !selectedVideos.contains(video)
                if (newChecked) selectedVideos.add(video) else selectedVideos.remove(video)
                holder.checkBox.isChecked = newChecked
                holder.applySelectionTint(newChecked)
                onSelectionChanged?.invoke(selectedVideos.size)
            }
            holder.itemView.setOnClickListener(clickListener)
            holder.checkBox.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && !selectedVideos.contains(video)) {
                    selectedVideos.add(video)
                    holder.applySelectionTint(true)
                    onSelectionChanged?.invoke(selectedVideos.size)
                } else if (!isChecked && selectedVideos.contains(video)) {
                    selectedVideos.remove(video)
                    holder.applySelectionTint(false)
                    onSelectionChanged?.invoke(selectedVideos.size)
                }
            }
        } else {
            holder.itemView.setOnClickListener { onVideoPlayClick(video) }
            holder.itemView.setOnLongClickListener {
                onEnterSelectMode(video)
                true
            }
        }
    }

    override fun getItemCount() = videos.size

    class VideoViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val cardItem: CardView = view.findViewById(R.id.cardItem)
        val tvTitle: TextView = view.findViewById(android.R.id.text1)
        private val tvTypeBadge: TextView = view.findViewById(R.id.tvTypeBadge)
        private val tvMeta: TextView = view.findViewById(R.id.tvMeta)
        private val tvFileName: TextView = view.findViewById(R.id.tvFileName)
        val checkBox: CheckBox = view.findViewById(R.id.checkbox)

        fun bind(video: VideoItem, dateTime: String, duration: String, isSelectMode: Boolean, isSelected: Boolean) {
            val timePart = dateTime.substringAfter(' ', "")
            tvTitle.text = timePart.ifEmpty { video.name }

            when {
                video.isMotion -> {
                    tvTypeBadge.visibility = View.VISIBLE
                    tvTypeBadge.text = "运动触发"
                    tvTypeBadge.setBackgroundResource(R.drawable.bg_badge_motion)
                    tvTypeBadge.setTextColor(ContextCompat.getColor(itemView.context, R.color.status_stopped))
                }
                video.isContinuous -> {
                    tvTypeBadge.visibility = View.VISIBLE
                    tvTypeBadge.text = "连续录像"
                    tvTypeBadge.setBackgroundResource(R.drawable.bg_badge_video)
                    tvTypeBadge.setTextColor(ContextCompat.getColor(itemView.context, R.color.primary))
                }
                else -> tvTypeBadge.visibility = View.GONE
            }

            val datePart = dateTime.substringBefore(' ', "")
            val meta = listOf(
                datePart.ifEmpty { "日期未知" },
                "时长 ${duration.ifEmpty { "--:--" }}",
                FileSizeFormatter.format(video.size)
            ).joinToString(" · ")
            tvMeta.text = meta

            tvFileName.text = "文件名：${video.name}"

            checkBox.visibility = if (isSelectMode) View.VISIBLE else View.GONE
            checkBox.isChecked = isSelected
            applySelectionTint(isSelected)
        }

        fun applySelectionTint(selected: Boolean) {
            cardItem.setCardBackgroundColor(
                if (selected) Color.parseColor("#1A2196F3")
                else ContextCompat.getColor(itemView.context, R.color.surface)
            )
        }
    }
}
