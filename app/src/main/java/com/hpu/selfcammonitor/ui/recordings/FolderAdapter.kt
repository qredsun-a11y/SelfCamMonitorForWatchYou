package com.hpu.selfcammonitor.ui.recordings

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
import com.hpu.selfcammonitor.utils.DateFolder
import com.hpu.selfcammonitor.utils.FileSizeFormatter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class FolderAdapter(
    private val folders: MutableList<DateFolder>,
    private val onFolderClick: (DateFolder) -> Unit,
    private val onFolderLongClick: (DateFolder) -> Boolean
) : RecyclerView.Adapter<FolderAdapter.ViewHolder>() {

    var isSelectMode = false
    var selectedFolders = mutableSetOf<DateFolder>()
    var onSelectionChanged: ((Int) -> Unit)? = null

    fun updateData(newFolders: List<DateFolder>) {
        // folders 是构造参数（val），此处用可变列表替换内容
        folders.clear()
        folders.addAll(newFolders)
        notifyDataSetChanged()
    }

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val cardItem: CardView = view.findViewById(R.id.cardItem)
        val tvName: TextView = view.findViewById(android.R.id.text1)
        val tvInfo: TextView = view.findViewById(android.R.id.text2)
        val checkBox: CheckBox = view.findViewById(R.id.checkbox)

        fun applySelectionTint(selected: Boolean) {
            cardItem.setCardBackgroundColor(
                if (selected) Color.parseColor("#1A2196F3")
                else ContextCompat.getColor(itemView.context, R.color.surface)
            )
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_folder, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val folder = folders[position]
        val friendly = friendlyDate(folder.date)
        val info = "${folder.count} 个视频，${FileSizeFormatter.format(folder.totalSize)}"
        holder.tvName.text = folder.date
        holder.tvInfo.text = if (friendly.isNotEmpty()) "$friendly · $info" else info

        holder.checkBox.visibility = if (isSelectMode) View.VISIBLE else View.GONE
        holder.checkBox.isChecked = selectedFolders.contains(folder)
        holder.applySelectionTint(selectedFolders.contains(folder))

        holder.checkBox.setOnCheckedChangeListener(null)
        holder.itemView.setOnClickListener(null)
        holder.itemView.setOnLongClickListener(null)

        if (isSelectMode) {
            val clickListener = View.OnClickListener {
                val newChecked = !selectedFolders.contains(folder)
                if (newChecked) selectedFolders.add(folder) else selectedFolders.remove(folder)
                holder.checkBox.isChecked = newChecked
                holder.applySelectionTint(newChecked)
                onSelectionChanged?.invoke(selectedFolders.size)
            }
            holder.itemView.setOnClickListener(clickListener)
            holder.checkBox.setOnCheckedChangeListener { _, isChecked ->
                if (isChecked && !selectedFolders.contains(folder)) {
                    selectedFolders.add(folder)
                    holder.applySelectionTint(true)
                    onSelectionChanged?.invoke(selectedFolders.size)
                } else if (!isChecked && selectedFolders.contains(folder)) {
                    selectedFolders.remove(folder)
                    holder.applySelectionTint(false)
                    onSelectionChanged?.invoke(selectedFolders.size)
                }
            }
        } else {
            holder.itemView.setOnClickListener { onFolderClick(folder) }
            holder.itemView.setOnLongClickListener { onFolderLongClick(folder) }
        }
    }

    private fun friendlyDate(dateStr: String): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
        if (dateStr == sdf.format(Date())) return "今天"
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        if (dateStr == sdf.format(yesterday.time)) return "昨天"
        return ""
    }

    override fun getItemCount() = folders.size
}
