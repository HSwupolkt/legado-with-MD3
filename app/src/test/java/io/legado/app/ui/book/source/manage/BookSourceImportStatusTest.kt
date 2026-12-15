package io.legado.app.ui.book.source.manage

import io.legado.app.ui.widget.components.importComponents.ImportStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 大批量导入的判定口径。
 *
 * 导入两万条书源时不再把旧书源实体整份读进内存，只查「url → 更新时间」，
 * 因此判定逻辑必须与原来完全一致，不能因为换了数据来源就改变新增/更新/已有的归属。
 */
class BookSourceImportStatusTest {

    @Test
    fun `missing old record is new`() {
        assertEquals(ImportStatus.New, bookSourceImportStatus(100L, null))
    }

    @Test
    fun `newer update time is update`() {
        assertEquals(ImportStatus.Update, bookSourceImportStatus(101L, 100L))
    }

    @Test
    fun `same update time is existing`() {
        assertEquals(ImportStatus.Existing, bookSourceImportStatus(100L, 100L))
    }

    @Test
    fun `older update time is existing`() {
        assertEquals(ImportStatus.Existing, bookSourceImportStatus(99L, 100L))
    }

    @Test
    fun `import token does not keep the whole document`() {
        val document = "x".repeat(2_000_000)
        val token = document.toImportToken()
        assertTrue("导入标识不应携带原文，实际长度 ${token.length}", token.length < 32)
        assertEquals("同一份原文必须得到同一个标识", token, document.toImportToken())
    }
}