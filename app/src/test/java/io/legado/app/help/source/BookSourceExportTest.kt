package io.legado.app.help.source

import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON
import io.legado.app.utils.fromJsonArray
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * 批量导出的行为基线。
 *
 * 两万条书源不能先在内存里拼成一个几十 MB 的字符串再落盘/上传，所以导出改成逐页序列化。
 * 这里守住三件事：结果与整表序列化完全等价、分页边界不漏条不重复、空表也是一个合法数组。
 */
class BookSourceExportTest {

    @Test
    fun `streams every page into one json array`() = runBlocking {
        val all = (1..451).map { source(it) }
        val json = export(all)
        val parsed = GSON.fromJsonArray<BookSource>(json).getOrThrow()
        assertEquals(all.map { it.bookSourceUrl }, parsed.map { it.bookSourceUrl })
        // 逐字段等价：流式写出如果漏了字段，重新序列化的结果会和整表序列化不同
        assertEquals(GSON.toJson(all), GSON.toJson(parsed))
    }

    @Test
    fun `exact page size does not stop early`() = runBlocking {
        val all = (1..400).map { source(it) }
        val parsed = GSON.fromJsonArray<BookSource>(export(all)).getOrThrow()
        assertEquals(400, parsed.size)
        assertEquals("https://example.com/400", parsed.last().bookSourceUrl)
    }

    @Test
    fun `single page keeps order`() = runBlocking {
        val all = listOf(source(3), source(1), source(2))
        val parsed = GSON.fromJsonArray<BookSource>(export(all)).getOrThrow()
        assertEquals(all.map { it.bookSourceUrl }, parsed.map { it.bookSourceUrl })
    }

    @Test
    fun `empty table exports empty array`() = runBlocking {
        assertEquals(0, countOf(export(emptyList())))
        assertEquals("[]", export(emptyList()))
    }

    @Test
    fun `export is compact and skips null fields`() = runBlocking {
        val json = export(listOf(source(1)))
        assertFalse("导出不应缩进，两万条时空白会显著放大文件", json.contains("\n"))
        assertFalse("null 字段不应落盘", json.contains("bookSourceGroup\":"))
    }

    private suspend fun export(sources: List<BookSource>): String {
        var offset = 0
        val out = ByteArrayOutputStream()
        val count = BookSourceExport.writeTo(out) {
            sources.drop(offset).take(BookSourceExport.PAGE_SIZE).also { offset += it.size }
        }
        assertEquals("写入条数应与源数据一致", sources.size, count)
        return out.toString("UTF-8")
    }

    private fun countOf(json: String): Int =
        GSON.fromJsonArray<BookSource>(json).getOrThrow().size

    private fun source(index: Int) = BookSource(
        bookSourceUrl = "https://example.com/$index",
        bookSourceName = "书源$index",
        bookSourceGroup = null,
    )
}