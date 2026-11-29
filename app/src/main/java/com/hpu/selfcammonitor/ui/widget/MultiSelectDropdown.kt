package com.hpu.selfcammonitor.ui.widget

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.AttributeSet
import android.util.Log
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.hpu.selfcammonitor.R
import com.hpu.selfcammonitor.utils.ObjectDetector
import com.hpu.selfcammonitor.utils.ToastUtil

/**
 * 多选式下拉控件（自绘）。
 *
 * 为什么不用系统控件：
 * 1. Material 的 [com.google.android.material.textfield.MaterialAutoCompleteTextView] 没有多选 API
 *    （1.10 / 1.11 均无 setItemChecked / isItemChecked / checkedItemCount）；
 * 2. 框架 AutoCompleteTextView 的弹层是「点选即关闭」的单选语义，直接套用会变成
 *    「勾一项就得重新点开一次下拉」。
 * 因此这里用 MaterialButton 作触发器 + PopupWindow 自绘弹层，弹层内放复选框，
 * 勾选后弹层保持打开，可连续勾选。
 *
 * 选项来源：[ObjectDetector.TARGET_CLASS_OPTIONS]（与检测器共用同一份清单，
 * 设置页展示什么，检测器就支持什么，不会出现「界面能选但模型不支持」的错位）。
 */
class MultiSelectDropdown @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "MultiSelectDropdown"
    }

    /** 选项：(类别 ID, 名称)，顺序即展示顺序 */
    private val options: List<Pair<Int, String>> = ObjectDetector.TARGET_CLASS_OPTIONS

    /** 当前选中的类别 ID（保留用户勾选顺序） */
    private val selected = linkedSetOf<Int>()

    /** 弹层内的复选框：类别 ID → 复选框 */
    private val checkBoxes = mutableMapOf<Int, MaterialCheckBox>()

    private var popup: PopupWindow? = null

    /** 程序化同步勾选框时的抑制位，避免触发回调递归 */
    private var syncing = false

    /** 触发按钮 */
    private val trigger: MaterialButton

    /** 勾选变化回调，参数为当前选中的类别 ID 集合 */
    var onSelectionChanged: ((Set<Int>) -> Unit)? = null

    init {
        orientation = VERTICAL
        LayoutInflater.from(context).inflate(R.layout.view_multi_select_dropdown, this, true)
        trigger = findViewById(R.id.btnMultiSelectTrigger)
        trigger.isAllCaps = false
        trigger.maxLines = 1
        trigger.ellipsize = TextUtils.TruncateAt.END
        trigger.gravity = Gravity.START or Gravity.CENTER_VERTICAL
        trigger.setOnClickListener { togglePopup() }
        updateSummary()
    }

    /**
     * 设置选中的类别（程序化回填，不触发 [onSelectionChanged]）。
     *
     * 非法 ID 会被忽略；传入空集时按第一个选项（person）处理 ——
     * 服务侧对空配置也是回退 person，界面与实际行为必须一致。
     */
    fun setSelected(ids: Set<Int>) {
        val valid = ids.filter { id -> options.any { it.first == id } }
        selected.clear()
        selected.addAll(if (valid.isEmpty()) listOf(options.first().first) else valid)
        syncCheckBoxes()
        updateSummary()
    }

    /** 当前选中的类别 ID 集合 */
    fun getSelected(): Set<Int> = selected.toSet()

    /** 当前选中的类别名称（按选项固定顺序，便于展示与保存） */
    fun getSelectedNames(): List<String> =
        options.filter { selected.contains(it.first) }.map { it.second }

    /**
     * 保存用的配置串：逗号分隔的类别名。
     * 与 CameraService.parseTargetClasses 的格式兼容（名称大小写不敏感）。
     */
    fun getSelectionSpec(): String = getSelectedNames().joinToString(",")

    // ==================== 弹层 ====================

    private fun togglePopup() {
        if (popup?.isShowing == true) {
            popup?.dismiss()
        } else {
            showPopup()
        }
    }

    private fun showPopup() {
        // 窗口还没挂上时弹 Popup 会抛 BadTokenException（token 为空）——直接忽略本次展开
        if (!isAttachedToWindow || windowToken == null) {
            Log.w(TAG, "窗口尚未就绪，忽略本次展开")
            return
        }
        val content = LayoutInflater.from(context).inflate(R.layout.view_multi_select_popup, null)

        val container = content.findViewById<LinearLayout>(R.id.containerCheckboxes)
        checkBoxes.clear()
        for ((id, name) in options) {
            val cb = MaterialCheckBox(context).apply {
                // 同时显示 ID：配置串里可以写 ID，用户能对上检测日志里的类别编号
                text = "$name ($id)"
                isChecked = selected.contains(id)
                setTextColor(ContextCompat.getColor(context, R.color.text_primary))
                setOnCheckedChangeListener { _, checked -> onCheckedChanged(id, checked) }
            }
            container.addView(cb)
            checkBoxes[id] = cb
        }

        content.findViewById<MaterialButton>(R.id.btnSelectAll).setOnClickListener {
            applySelection(options.map { it.first })
        }
        content.findViewById<MaterialButton>(R.id.btnPersonOnly).setOnClickListener {
            applySelection(listOf(options.first().first))
        }
        content.findViewById<MaterialButton>(R.id.btnDone).setOnClickListener {
            popup?.dismiss()
        }

        val density = resources.displayMetrics.density
        val background = GradientDrawable().apply {
            cornerRadius = 12f * density
            setColor(ContextCompat.getColor(context, R.color.surface))
            setStroke(
                (1f * density).toInt().coerceAtLeast(1),
                ContextCompat.getColor(context, R.color.divider)
            )
        }

        val anchorWidth = if (measuredWidth > 0) {
            measuredWidth
        } else {
            // 尚未完成布局时兜底为「屏宽 - 左右 16dp 边距」，与按钮通栏宽度基本一致
            resources.displayMetrics.widthPixels - (16 * resources.displayMetrics.density).toInt() * 2
        }
        val window = PopupWindow(
            content,
            anchorWidth,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true
        ).apply {
            setBackgroundDrawable(background)
            elevation = 8f * density
            // 焦点态：复选框可正常点击，返回键可关闭弹层
            isFocusable = true
            setOnDismissListener { popup = null }
        }
        popup = window

        // 先量一次内容高度，再决定向下还是向上展开：贴近屏幕底部时向上弹，避免被裁切
        content.measure(
            View.MeasureSpec.makeMeasureSpec(anchorWidth, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val popupHeight = content.measuredHeight

        val location = IntArray(2)
        getLocationInWindow(location)
        val belowSpace = resources.displayMetrics.heightPixels - location[1] - height
        val aboveSpace = location[1]
        val yOffset = if (belowSpace >= popupHeight || belowSpace >= aboveSpace) {
            0
        } else {
            -(popupHeight + height)
        }
        window.showAsDropDown(this, 0, yOffset)
    }

    // ==================== 勾选变更 ====================

    private fun onCheckedChanged(id: Int, checked: Boolean) {
        if (syncing) return
        if (!checked && selected.size <= 1 && selected.contains(id)) {
            // 不允许清空最后一项：服务侧遇到空集合会回退 person，
            // 界面若允许清空就会出现「界面显示未选，实际却在检测 person」的错位
            syncCheckBoxes()
            ToastUtil.show(context, "至少需要保留一个检测类别")
            return
        }
        if (checked) selected.add(id) else selected.remove(id)
        updateSummary()
        onSelectionChanged?.invoke(getSelected())
    }

    /** 全选 / 仅人物等批量操作 */
    private fun applySelection(ids: List<Int>) {
        val valid = ids.filter { id -> options.any { it.first == id } }
        if (valid.isEmpty()) return   // 不允许批量操作把选择清空
        selected.clear()
        selected.addAll(valid)
        syncCheckBoxes()
        updateSummary()
        onSelectionChanged?.invoke(getSelected())
    }

    /** 把选中状态同步到弹层内的复选框（不触发业务回调） */
    private fun syncCheckBoxes() {
        syncing = true
        try {
            for ((id, cb) in checkBoxes) {
                cb.isChecked = selected.contains(id)
            }
        } finally {
            syncing = false
        }
    }

    /** 刷新触发按钮上的摘要文字 */
    private fun updateSummary() {
        val names = getSelectedNames()
        trigger.text = when {
            names.isEmpty() -> context.getString(R.string.multi_select_none)
            names.size <= 3 -> names.joinToString(", ")
            else -> context.getString(R.string.multi_select_count, names.size)
        }
        Log.d(TAG, "检测目标类别: 已选=${getSelected()} 摘要=${trigger.text}")
    }

    override fun onDetachedFromWindow() {
        // 页面销毁时务必关掉弹层，否则窗口泄漏
        popup?.dismiss()
        popup = null
        super.onDetachedFromWindow()
    }
}
