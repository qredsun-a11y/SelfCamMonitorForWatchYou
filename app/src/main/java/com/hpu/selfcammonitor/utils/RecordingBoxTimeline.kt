package com.hpu.selfcammonitor.utils

import android.util.Log
import java.util.ArrayDeque

/**
 * 录像期间的识别框时间轴。
 *
 * 录像开始时创建，记录系统墙钟起点；YOLO 每次产出快照时追加一条，
 * 转码时按视频 PTS（相对起点的毫秒）查询该时刻应显示的框。
 *
 * 线程安全：add() 由 YOLO 协程调用，frameAt() 由转码线程调用，
 * 采用 ArrayDeque + synchronized（避免 CopyOnWriteArrayList 每次 add 都全量复制数组）。
 *
 * 注意：条目在录像结束后要供转码器按 PTS 从 0 到末尾顺序回查，因此不能按墙钟时间
 * 淘汰旧条目，也不能合并"内容相同但处于不同时刻"的有框条目——那会让长录像前段
 * 丢框，或让 TTL 把持续显示的框误判为过期。这里只做两种无损优化：
 *  1) 合并连续空框（frameAt 回溯时跳过空框，空框不参与定位，语义完全等价）；
 *  2) 极端长录像下的容量上限兜底，丢弃最旧条目并记日志，避免内存无限增长。
 */
class RecordingBoxTimeline {
    companion object {
        private const val TAG = "RecordingBoxTimeline"
        // 兜底上限：约 30 分钟 @10fps 的快照量；正常分段录像不会触及
        private const val MAX_ENTRIES = 20_000
    }

    /** 一帧可用于烙框的数据：框坐标 + 其所在的 JPEG 像素空间尺寸 */
    data class Frame(
        val boxes: List<OverlayBox>,
        val jpegWidth: Int,
        val jpegHeight: Int
    )

    private val startMs: Long = System.currentTimeMillis()
    private val entries = ArrayDeque<Entry>()
    private val lock = Any()

    private data class Entry(val atMs: Long, val frame: Frame)

    @Volatile
    private var trimmed = false

    /** 追加一次检测结果；空框也记录，用于标记"此刻无目标"以清除旧框 */
    fun add(snapshot: DetectionSnapshot) {
        val atMs = (snapshot.detectedAtMs - startMs).coerceAtLeast(0L)
        val frame = Frame(snapshot.boxes, snapshot.jpegWidth, snapshot.jpegHeight)
        synchronized(lock) {
            // 连续空框合并：frameAt 回溯时会跳过所有空框条目，空框不参与定位，
            // 追加多条连续空框不提供任何额外信息，静止画面下可抑制条目线性增长
            val last = entries.peekLast()
            if (last != null && frame.boxes.isEmpty() && last.frame.boxes.isEmpty()) {
                return
            }
            entries.addLast(Entry(atMs, frame))
            while (entries.size > MAX_ENTRIES) {
                entries.removeFirst()
                if (!trimmed) {
                    trimmed = true
                    Log.w(TAG, "时间轴条目超过 $MAX_ENTRIES，开始丢弃最旧条目（长录像前段可能缺框）")
                }
            }
        }
    }

    /**
     * 查询 videoTimeMs 时刻应显示的框。
     *
     * 回溯规则：先找 atMs <= videoTimeMs 的最新条目。
     *  - 该条目有框 → 以它的 atMs 判 TTL，返回它
     *  - 该条目是空框 → 说明"此刻未检出目标"，但不代表此前画出的框失效：
     *    继续向前回溯最近一条**有框**条目，仍以该条目的 atMs 判 TTL。
     *
     * 即：空框只表示"这一拍没有新检出"，不覆盖已画出的框。
     * TTL 始终以"最后一次有框检出"为基准，因此单帧漏检（YOLO 抖动、
     * 目标被类别过滤掉）不会让框立刻消失，框能稳定持续 ttlMs。
     *
     * 回溯不会导致陈旧框：一旦回溯到的有框条目超出 TTL 仍返回 null，
     * 而更早的条目只会更旧，同样过期。
     */
    fun frameAt(videoTimeMs: Long, ttlMs: Long): Frame? {
        synchronized(lock) {
            val it = entries.descendingIterator()
            while (it.hasNext()) {
                val e = it.next()
                // 未来才产生的条目不参与本次查询
                if (e.atMs > videoTimeMs) continue
                // 空框：跳过，继续向前回溯最近的有框条目
                if (e.frame.boxes.isEmpty()) continue
                // TTL 以有框条目的时间戳为基准；更早的条目只会更旧，无需再查
                if (videoTimeMs - e.atMs > ttlMs) return null
                return e.frame
            }
        }
        return null
    }

    fun size(): Int = synchronized(lock) { entries.size }

    fun elapsedMs(): Long = System.currentTimeMillis() - startMs

    /** 时间轴里是否至少出现过一个框（决定是否值得转码） */
    fun hasAnyBoxes(): Boolean = synchronized(lock) {
        entries.any { it.frame.boxes.isNotEmpty() }
    }
}
