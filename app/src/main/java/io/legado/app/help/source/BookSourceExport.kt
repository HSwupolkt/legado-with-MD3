package io.legado.app.help.source

import com.google.gson.stream.JsonWriter
import io.legado.app.data.entities.BookSource
import io.legado.app.utils.GSON
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter

/**
 * 书源的流式导出。
 *
 * 原来的写法是 `GSON.toJson(整表)`：两万条书源要先在内存里拼出一个几十 MB 的字符串，
 * 再一次性写文件或当成上传请求体。拼接过程和请求体又会各复制一份，堆只有 256~512 MB
 * 的机器直接 OOM，表现出来就是「导出报错 / 文件只有一半 / 上传失败」。
 *
 * 这里改成「取一页 → 写一页 → 丢一页」：内存里最多只有一页实体和一小段序列化缓冲，
 * 条数再多也只受磁盘和网络限制。输出仍是标准 JSON 数组，导入口径完全不变。
 */
object BookSourceExport {

    /** 每页读取的条数。太小会让 SQLite 查询次数变多，太大又失去流式的意义。 */
    const val PAGE_SIZE = 200

    private const val BUFFER_SIZE = 64 * 1024

    /**
     * 边取边写到 [out]，返回写入的条数。
     *
     * [out] 由调用方负责关闭：系统文件选择器给的 Uri 输出流如果在这里关掉，
     * 调用方就没机会补写或做善后。
     */
    suspend fun writeTo(
        out: OutputStream,
        nextPage: suspend () -> List<BookSource>,
    ): Int {
        val writer = BufferedWriter(OutputStreamWriter(out, Charsets.UTF_8), BUFFER_SIZE)
        return writePages(writer, nextPage)
    }

    /** 边取边写到 [file]，返回写入的条数。 */
    suspend fun writeTo(
        file: File,
        nextPage: suspend () -> List<BookSource>,
    ): Int {
        file.parentFile?.mkdirs()
        return file.outputStream().use { out ->
            writeTo(out, nextPage)
        }
    }

    private suspend fun writePages(
        writer: BufferedWriter,
        nextPage: suspend () -> List<BookSource>,
    ): Int {
        val jsonWriter = JsonWriter(writer).apply {
            // 与 GSON 的默认设置保持一致：null 字段不落盘。
            serializeNulls = false
            // 不缩进：两万条书源的 pretty 版会多出一大截空白，紧凑格式体积只占一小部分。
            setIndent(null)
        }
        var count = 0
        jsonWriter.beginArray()
        while (true) {
            val page = nextPage()
            if (page.isEmpty()) break
            for (source in page) {
                GSON.toJson(source, BookSource::class.java, jsonWriter)
            }
            count += page.size
        }
        jsonWriter.endArray()
        jsonWriter.flush()
        writer.flush()
        return count
    }
}