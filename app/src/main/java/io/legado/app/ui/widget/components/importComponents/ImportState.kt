package io.legado.app.ui.widget.components.importComponents

import java.util.UUID

// 单个条目的状态包装
//
// 这里刻意不用 data class：一次导入两万条书源时，Compose 判断界面是否需要更新会调用 equals，
// 按值比较会把每条书源几十个字段都比一遍，点一次勾选就能卡住几秒。
// 条目本身不可变、每次修改都产生新实例，按引用比较既不会漏掉更新，也不会做深比较。
class ImportItemWrapper<T>(
    val data: T,// 具体的数据对象 (ReplaceRule, BookSource, etc.)
    val oldData: T? = null,
    val isSelected: Boolean = true,
    val status: ImportStatus = ImportStatus.New, // 用于UI显示颜色
    // 每次导入生成的条目唯一 id；批量导入可能出现完全相同的条目，
    // Lazy item key 不能用 data.hashCode()，否则重复条目会崩溃
    val entryId: String = UUID.randomUUID().toString()
) {

    fun copy(
        data: T = this.data,
        oldData: T? = this.oldData,
        isSelected: Boolean = this.isSelected,
        status: ImportStatus = this.status,
        entryId: String = this.entryId,
    ): ImportItemWrapper<T> = ImportItemWrapper(
        data = data,
        oldData = oldData,
        isSelected = isSelected,
        status = status,
        entryId = entryId,
    )

}

// 导入状态枚举
enum class ImportStatus {
    New,      // 新增 绿
    Update,   // 更新 黄
    Existing, // 已有 灰
    Error     // 错误 红
}

// 整个导入流程的 UI State
sealed interface BaseImportUiState<out T> {
    data object Idle : BaseImportUiState<Nothing>
    data object Loading : BaseImportUiState<Nothing>
    data class Error(val msg: String) : BaseImportUiState<Nothing>
    data class Success<T>(
        val source: String,
        val items: List<ImportItemWrapper<T>>,
        val version: Int = 0,
        // 导入配置项
        val keepOriginalName: Boolean = false,
        val keepOriginalGroup: Boolean = false,
        val keepOriginalEnable: Boolean = false,
        val customGroup: String? = null,
        val isAddGroup: Boolean = false
    ) : BaseImportUiState<T>
}
