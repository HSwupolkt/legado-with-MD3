package io.legado.app.help.search

import java.util.concurrent.atomic.AtomicInteger

/**
 * 搜索护栏。
 *
 * 解决两个在“书源数万 + 搜索线程数很高”时必然放大的问题：
 * 1. 搜索开始前把所有书源一次性加载成完整 [io.legado.app.data.entities.BookSource]，
 *    2 万书源会把 256 MB 堆直接打满；
 * 2. 用户把线程数调到 64/128/256 时，同时在飞的搜索页、JS 引擎、解析 DOM 成倍增加。
 *
 * 这里只做两件事：给并发设一个基于堆大小和书源总量的硬上限；标记搜索会话，
 * 供验证码逻辑判断“当前是否在搜索”。
 */
object SearchGuard {

    /** 搜索期间 UI 进度事件的最小间隔，避免 2 万书源产生 2 万次列表重排。 */
    const val PROGRESS_INTERVAL_MS = 250L

    /** 搜索结果写库的批大小，避免每个书源都单独开一次事务。 */
    const val SAVE_BATCH_SIZE = 16

    /** 两次进度事件之间最多积压的搜索结果数，防止短时间大量结果撑高内存。 */
    const val PROGRESS_MAX_PENDING_BOOKS = 500

    private val activeSearches = AtomicInteger(0)

    fun enterSearch() {
        activeSearches.incrementAndGet()
    }

    fun exitSearch() {
        activeSearches.updateAndGet { current -> if (current > 0) current - 1 else 0 }
    }

    val isSearching: Boolean
        get() = activeSearches.get() > 0

    internal fun resetForTest() {
        activeSearches.set(0)
    }

    fun effectiveConcurrency(requested: Int, totalSources: Int): Int {
        val maxHeapMb = Runtime.getRuntime().maxMemory() / (1024L * 1024L)
        return effectiveConcurrency(requested, totalSources, maxHeapMb)
    }

    internal fun effectiveConcurrency(
        requested: Int,
        totalSources: Int,
        maxHeapMb: Long,
    ): Int {
        val heapCap = when {
            maxHeapMb <= 255L -> 2
            maxHeapMb <= 383L -> 3
            maxHeapMb <= 511L -> 4
            maxHeapMb <= 767L -> 6
            else -> 8
        }
        val sourceCap = when {
            totalSources >= 10_000 -> 4
            totalSources >= 5_000 -> 6
            else -> 8
        }
        return minOf(requested.coerceAtLeast(1), heapCap, sourceCap)
    }
}
