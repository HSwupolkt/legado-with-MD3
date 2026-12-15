package io.legado.app.data.entities

/**
 * 书源导入比对用的轻量投影。
 *
 * 导入两万条书源时，如果为了判断「新增 / 更新 / 已有」把整张表读成 [BookSource]，
 * 仅仅旧数据就要再占几十 MB，低内存机器会在比对阶段就崩掉。
 * 判定只需要主键和更新时间，因此这里只查这两列。
 */
data class BookSourceStamp(
    val bookSourceUrl: String,
    val lastUpdateTime: Long,
)