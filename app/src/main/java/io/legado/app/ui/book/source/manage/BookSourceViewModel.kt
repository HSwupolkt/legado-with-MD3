package io.legado.app.ui.book.source.manage

import android.app.Application
import android.net.Uri
import android.text.TextUtils
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParser
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import io.legado.app.constant.AppConst
import io.legado.app.constant.AppPattern
import io.legado.app.data.entities.BookSource
import io.legado.app.data.entities.BookSourcePart
import io.legado.app.data.repository.BookSourceRepository
import io.legado.app.data.repository.UploadRepository
import io.legado.app.domain.gateway.BookSourceCheckFailure
import io.legado.app.domain.gateway.BookSourceCheckGateway
import io.legado.app.domain.gateway.BookSourceCheckResult
import io.legado.app.domain.gateway.BookSourceCheckStatus
import io.legado.app.domain.gateway.CheckSourceSettings
import io.legado.app.domain.gateway.CheckSourceSettingsGateway
import io.legado.app.domain.gateway.OtherSettingsGateway
import io.legado.app.help.book.ContentProcessor
import io.legado.app.help.http.decompressed
import io.legado.app.help.http.newCallResponseBody
import io.legado.app.help.http.okHttpClient
import io.legado.app.help.source.BookSourceExport
import io.legado.app.help.source.SourceHelp
import io.legado.app.ui.widget.components.importComponents.BaseImportUiState
import io.legado.app.ui.widget.components.importComponents.ImportItemWrapper
import io.legado.app.ui.widget.components.importComponents.ImportStatus
import io.legado.app.utils.GSON
import io.legado.app.utils.NetworkUtils
import io.legado.app.utils.inputStream
import io.legado.app.utils.isAbsUrl
import io.legado.app.utils.isUri
import io.legado.app.utils.splitNotBlank
import java.io.File
import java.io.Reader
import java.io.StringReader
import kotlinx.collections.immutable.toImmutableList
import kotlinx.collections.immutable.toImmutableSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class BookSourceViewModel(
    private val application: Application,
    private val repository: BookSourceRepository,
    private val uploadRepository: UploadRepository,
    private val otherSettingsGateway: OtherSettingsGateway,
    private val checkGateway: BookSourceCheckGateway,
    private val checkSettingsGateway: CheckSourceSettingsGateway,
) : ViewModel() {
    companion object {
        const val FILTER_ENABLED = "@enabled"
        const val FILTER_DISABLED = "@disabled"
        const val FILTER_LOGIN = "@login"
        const val FILTER_NO_GROUP = "@noGroup"
        const val FILTER_ENABLED_EXPLORE = "@enabledExplore"
        const val FILTER_DISABLED_EXPLORE = "@disabledExplore"
        const val PREFIX_GROUP = "group:"

        /**
         * 导入预览里回填旧实体的上限。
         *
         * 少量导入时直接带上旧实体，编辑对比最方便；两万条时再复制一份旧实体就是白占几十 MB，
         * 这时预览不再回填，保存阶段按批现查（见 [saveImportedSources]）。
         */
        private const val IMPORT_OLD_DATA_LIMIT = 2000

        /** 入库时每批多少条：批越大越快，但一批的实体副本也会同时驻留，[SAVE_BATCH] 条是折中。 */
        private const val SAVE_BATCH = 500
    }

    private val searchKey = MutableStateFlow("")
    private val isSearchMode = MutableStateFlow(false)
    private val filter = MutableStateFlow<String?>(null)
    private val selectedIds = MutableStateFlow<Set<String>>(emptySet())
    private val sort = MutableStateFlow(BookSourceSort.Default)
    private val sortAscending = MutableStateFlow(true)
    private val groupByDomain = MutableStateFlow(false)
    private val localItems = MutableStateFlow<List<BookSourcePart>?>(null)
    private val enabledOverrides = MutableStateFlow<Map<String, Boolean>>(emptyMap())
    private val importState =
        MutableStateFlow<BaseImportUiState<BookSource>>(BaseImportUiState.Idle)
    private val _effects = MutableSharedFlow<BookSourceEffect>(extraBufferCapacity = 16)
    val effects = _effects.asSharedFlow()

    init {
        viewModelScope.launch {
            var wasRunning = false
            checkGateway.state.collect { state ->
                if (wasRunning && !state.isRunning) {
                    val message = if (state.cancelledCount > 0) {
                        application.getString(
                            io.legado.app.R.string.book_source_check_cancelled,
                            state.succeededCount,
                            state.failedCount,
                            state.cancelledCount,
                        )
                    } else {
                        application.getString(
                            io.legado.app.R.string.book_source_check_completed,
                            state.succeededCount,
                            state.failedCount,
                        )
                    }
                    _effects.tryEmit(BookSourceEffect.ShowSnackbar(message))
                }
                wasRunning = state.isRunning
            }
        }
    }

    private val sourceFilter = combine(searchKey, filter) { query, activeFilter ->
        SourceFilter(query, activeFilter)
    }

    private val sourceSort = combine(sort, sortAscending, groupByDomain) {
            activeSort,
            ascending,
            byDomain,
        ->
        SourceSort(activeSort, ascending, byDomain)
    }

    private val importedOrFilteredItems = combine(
        repository.flowAll(),
        localItems,
        sourceFilter,
    ) { sourceItems, local, activeFilter ->
        if (local == null) {
            sourceItems.filterFor(activeFilter.name, activeFilter.query)
        } else {
            val latestById = sourceItems.associateBy { it.bookSourceUrl }
            local.mapNotNull { latestById[it.bookSourceUrl] }
        }
    }

    private val visibleItems = combine(importedOrFilteredItems, localItems, sourceSort) {
            items,
            local,
            activeSort,
        ->
        if (local == null) {
            items.sortFor(activeSort.sort, activeSort.ascending, activeSort.groupByDomain)
        } else {
            items
        }
    }

    private val listConfiguration = combine(
        sourceFilter,
        isSearchMode,
        selectedIds,
        sourceSort,
        enabledOverrides,
    ) { activeFilter, searchMode, selected, activeSort, pendingEnabled ->
        ListConfiguration(activeFilter, searchMode, selected, activeSort, pendingEnabled)
    }

    private val listState = combine(
        visibleItems,
        repository.flowGroups(),
        listConfiguration,
    ) { visible, groups, configuration ->
        BookSourceUiState(
            items = visible.map { source ->
                BookSourceItemUi(
                    id = source.bookSourceUrl,
                    domain = NetworkUtils.getSubDomainOrNull(source.bookSourceUrl) ?: "#",
                    name = source.bookSourceName,
                    group = source.bookSourceGroup,
                    enabled = configuration.enabledOverrides[source.bookSourceUrl] ?: source.enabled,
                    enabledExplore = source.enabledExplore,
                    hasLoginUrl = source.hasLoginUrl,
                    hasExploreUrl = source.hasExploreUrl,
                    customOrder = source.customOrder,
                )
            }.toImmutableList(),
            selectedIds = configuration.selectedIds.intersect(visible.map { it.bookSourceUrl }.toSet())
                .toImmutableSet(),
            searchKey = configuration.filter.query,
            groupFilterName = configuration.filter.name?.displayName(application),
            activeFilter = configuration.filter.name,
            groups = groups.toImmutableList(),
            sort = configuration.sort.sort,
            sortAscending = configuration.sort.ascending,
            groupByDomain = configuration.sort.groupByDomain,
            interaction = io.legado.app.ui.widget.components.list.InteractionState(
                isSearchMode = configuration.isSearchMode,
            ),
        )
    }.flowOn(Dispatchers.Default)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookSourceUiState())

    private data class SourceFilter(
        val query: String,
        val name: String?,
    )

    private data class SourceSort(
        val sort: BookSourceSort,
        val ascending: Boolean,
        val groupByDomain: Boolean,
    )

    private data class ListConfiguration(
        val filter: SourceFilter,
        val isSearchMode: Boolean,
        val selectedIds: Set<String>,
        val sort: SourceSort,
        val enabledOverrides: Map<String, Boolean>,
    )

    val uiState = combine(
        listState,
        importState,
        checkGateway.state,
        checkSettingsGateway.settings,
    ) { state, importing, check, settings ->
        state.copy(
            items = state.items.map { item ->
                item.copy(
                    checkMessage = check.results[item.id]?.displayMessage(application)
                )
            }
                .toImmutableList(),
            importState = importing,
            checkProgress = if (check.isRunning) application.getString(
                io.legado.app.R.string.progress_show,
                check.currentSourceName,
                check.completed,
                check.total,
            ) else null,
            checkOptions = BookSourceCheckOptionsUi(
                timeoutSeconds = settings.timeoutMillis / 1000,
                threadCount = settings.threadCount,
                writeSourceComment = settings.writeSourceComment,
                quickMode = settings.quickMode,
                checkDomain = settings.checkDomain,
                checkSearch = settings.checkSearch,
                checkDiscovery = settings.checkDiscovery,
                checkInfo = settings.checkInfo,
                checkCategory = settings.checkCategory,
                checkContent = settings.checkContent,
            ),
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), BookSourceUiState())

    fun onIntent(intent: BookSourceIntent) {
        when (intent) {
            is BookSourceIntent.SetSearchMode -> {
                isSearchMode.value = intent.enabled
                if (!intent.enabled) searchKey.value = ""
            }

            is BookSourceIntent.SetSearchQuery -> {
                localItems.value = null; searchKey.value = intent.query
            }

            is BookSourceIntent.SetSelection -> selectedIds.value = intent.ids
            is BookSourceIntent.ToggleSelection -> selectedIds.update { if (intent.id in it) it - intent.id else it + intent.id }
            is BookSourceIntent.SetFilter -> {
                localItems.value = null; filter.value = intent.filter
            }

            is BookSourceIntent.SetSort -> {
                localItems.value = null; sort.value = intent.sort
            }

            BookSourceIntent.ToggleSortDirection -> {
                localItems.value = null; sortAscending.update { !it }
            }

            BookSourceIntent.ToggleGroupByDomain -> {
                localItems.value = null; groupByDomain.update { !it }
            }

            is BookSourceIntent.SetEnabled -> setEnabled(intent.id, intent.enabled)
            is BookSourceIntent.SetEnabledForSelection -> launch {
                repository.setEnabled(
                    intent.enabled,
                    parts(intent.ids)
                )
            }

            is BookSourceIntent.SetExploreEnabled -> updateExplore(intent.ids, intent.enabled)
            is BookSourceIntent.Delete -> launch { repository.deleteSourceParts(parts(intent.ids)); selectedIds.update { it - intent.ids } }
            is BookSourceIntent.MoveToEdge -> moveToEdge(intent.ids, intent.toTop)
            is BookSourceIntent.MoveItem -> moveItem(intent.from, intent.to)
            BookSourceIntent.SaveSortOrder -> saveSortOrder()
            is BookSourceIntent.CommitSortOrder -> commitSortOrder(intent.ids, intent.ascending)
            is BookSourceIntent.AddToGroup -> updateGroups(intent.ids, intent.group, true)
            is BookSourceIntent.RemoveFromGroup -> updateGroups(intent.ids, intent.group, false)
            is BookSourceIntent.UpdateGroup -> updateGroup(intent.old, intent.new)
            is BookSourceIntent.DeleteGroup -> updateGroup(intent.group, "")
            is BookSourceIntent.DeleteGroups -> deleteGroups(intent.groups)
            is BookSourceIntent.CheckSelectedInterval -> checkInterval(intent.ids)
            is BookSourceIntent.StartCheck -> {
                if (checkGateway.state.value.isRunning) {
                    _effects.tryEmit(
                        BookSourceEffect.ShowSnackbar(
                            application.getString(io.legado.app.R.string.source_already_checking)
                        )
                    )
                } else {
                    viewModelScope.launch {
                        checkSettingsGateway.update(intent.options.toSettings())
                        _effects.emit(BookSourceEffect.StartCheck(intent.ids, intent.keyword))
                    }
                }
            }

            is BookSourceIntent.UpdateCheckOptions -> viewModelScope.launch {
                checkSettingsGateway.update(intent.options.toSettings())
            }

            BookSourceIntent.CancelCheck -> _effects.tryEmit(BookSourceEffect.CancelCheck)
            is BookSourceIntent.Import -> importSources(intent.input)
            is BookSourceIntent.Export -> exportSources(intent.uri, intent.ids)
            is BookSourceIntent.Upload -> uploadSources(intent.ids)
            is BookSourceIntent.ToggleImportItem -> updateImportItems { items ->
                items.mapIndexed { index, item -> if (index == intent.index) item.copy(isSelected = !item.isSelected) else item }
            }

            is BookSourceIntent.ToggleImportAll -> updateImportItems { items ->
                items.map {
                    it.copy(
                        isSelected = intent.selected
                    )
                }
            }

            is BookSourceIntent.UpdateImportItem -> updateImportItems { items ->
                items.mapIndexed { index, item -> if (index == intent.index) item.copy(data = intent.source) else item }
            }

            is BookSourceIntent.SelectImportStatus -> selectImportStatus(intent.status)
            is BookSourceIntent.SetImportKeepName -> updateImportOptions { it.copy(keepOriginalName = intent.enabled) }
            is BookSourceIntent.SetImportKeepGroup -> updateImportOptions {
                it.copy(
                    keepOriginalGroup = intent.enabled
                )
            }

            is BookSourceIntent.SetImportKeepEnable -> updateImportOptions {
                it.copy(
                    keepOriginalEnable = intent.enabled
                )
            }

            is BookSourceIntent.SetImportCustomGroup -> updateImportOptions {
                it.copy(
                    customGroup = intent.group?.trim()?.takeIf(String::isNotEmpty),
                    isAddGroup = intent.add
                )
            }

            BookSourceIntent.CancelImport -> importState.value = BaseImportUiState.Idle
            BookSourceIntent.SaveImportedSources -> saveImportedSources()
        }
    }

    private fun launch(block: suspend () -> Unit) =
        viewModelScope.launch(Dispatchers.IO) { block() }

    private fun setEnabled(id: String, enabled: Boolean) {
        enabledOverrides.update { it + (id to enabled) }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                repository.setEnabled(id, enabled)
                repository.flowAll().first { sources ->
                    sources.firstOrNull { it.bookSourceUrl == id }?.enabled == enabled
                }
            }
            enabledOverrides.update { it - id }
        }
    }

    private suspend fun parts(ids: Set<String>) =
        repository.getAllPart().filter { it.bookSourceUrl in ids }
    private fun updateExplore(ids: Set<String>, enabled: Boolean) =
        launch { repository.setExploreEnabled(enabled, parts(ids)) }

    private fun updateGroups(ids: Set<String>, group: String, add: Boolean) = launch {
        val changed = parts(ids).map { part ->
            part.copy().apply { if (add) addGroup(group) else removeGroup(group) }
        }
        repository.updateGroups(changed)
    }

    private fun updateGroup(old: String, new: String) = launch {
        val sources = repository.getByGroup(old)
        sources.forEach { source ->
            source.bookSourceGroup?.splitNotBlank(",")?.toHashSet()
                ?.apply { remove(old); if (new.isNotBlank()) add(new) }
                ?.let { source.bookSourceGroup = TextUtils.join(",", it) }
        }
        repository.updateSources(*sources.toTypedArray())
    }

    private fun deleteGroups(groups: List<String>) = launch {
        val toRemove = groups.toSet()
        val allSources = mutableMapOf<String, io.legado.app.data.entities.BookSource>()
        groups.forEach { group ->
            repository.getByGroup(group).forEach { source ->
                val current = allSources.getOrPut(source.bookSourceUrl) { source }
                current.bookSourceGroup?.splitNotBlank(",")?.toHashSet()?.let { set ->
                    set.removeAll(toRemove)
                    current.bookSourceGroup = TextUtils.join(",", set)
                }
            }
        }
        if (allSources.isNotEmpty()) {
            repository.updateSources(*allSources.values.toTypedArray())
        }
    }

    private fun moveToEdge(ids: Set<String>, toTop: Boolean) = launch {
        repository.moveToEdge(parts(ids), toTop)
    }

    private fun moveItem(from: Int, to: Int) {
        if (sort.value != BookSourceSort.Default || groupByDomain.value) return
        val moved = (localItems.value ?: uiState.value.items.map { item ->
            BookSourcePart(bookSourceUrl = item.id, customOrder = item.customOrder)
        }).toMutableList()
        if (from !in moved.indices || to !in moved.indices) return
        moved.add(to, moved.removeAt(from)); localItems.value = moved
    }

    private fun saveSortOrder() {
        val items = localItems.value ?: return
        launch {
            repository.updateOrder(items.mapIndexed { index, item -> item.copy(customOrder = index + 1) }); localItems.value =
            null
        }
    }

    /**
     * 提交拖动后的顺序。
     *
     * 被拖动的这一批书源放回它们原本占的位次（所以带分组/搜索过滤时不会把可见项挤到最前面），
     * 然后把全表的 customOrder 归一化成唯一值：`customOrder` 会因为导入、合并出现重复，
     * 重复的序号无法表达交换后的顺序，不能直接沿用它们分配槽位。
     *
     * 升序列表里越靠前 customOrder 越小，降序列表里越靠前 customOrder 越大，否则保存后
     * 重新排序会把列表整体反转。
     */
    private fun commitSortOrder(ids: List<String>, ascending: Boolean) = launch {
        if (ids.isEmpty()) return@launch
        val ordered = reorderBookSources(repository.getAllPart(), ids, ascending)
        if (ordered.isNotEmpty()) repository.updateOrder(ordered)
    }

    private fun checkInterval(ids: Set<String>) {
        val items = uiState.value.items
        val positions = items.mapIndexedNotNull { index, item -> index.takeIf { item.id in ids } }
        if (positions.isNotEmpty()) selectedIds.value =
            items.subList(positions.min(), positions.max() + 1).map { it.id }.toSet()
    }

    private fun importSources(input: String) {
        importState.value = BaseImportUiState.Loading
        launch {
            runCatching {
                val sources = when {
                    input.isAbsUrl() -> {
                        okHttpClient.newCallResponseBody {
                            if (input.endsWith("#requestWithoutUA")) {
                                url(input.substringBeforeLast("#requestWithoutUA"))
                                header(AppConst.UA_NAME, "null")
                            } else {
                                url(input)
                            }
                        }.decompressed().byteStream().bufferedReader().use { reader ->
                            parseImportSources(reader)
                        }
                    }

                    input.isUri() -> {
                        input.toUri().inputStream(application).getOrThrow()
                            .bufferedReader()
                            .use { reader ->
                                parseImportSources(reader)
                            }
                    }

                    else -> StringReader(input).use { reader ->
                        parseImportSources(reader)
                    }
                }
                // 比对只需要「这条 url 在库里吗、旧记录的更新时间是多少」，因此只查两列。
                // 以前这里直接 repository.getAll()，两万条书源的旧实体要再占几十 MB，
                // 大包导入在预览阶段就 OOM。
                val stamps = repository.getAllStamps()
                    .associate { it.bookSourceUrl to it.lastUpdateTime }
                // 少量导入时回填旧实体，编辑对比最方便；上万条时回填等于把旧数据再复制一份，
                // 预览就不再带旧实体，保存阶段按批现查。
                val oldSources = if (sources.size <= IMPORT_OLD_DATA_LIMIT) {
                    repository.getByUrls(sources.map { it.bookSourceUrl })
                        .associateBy { it.bookSourceUrl }
                } else {
                    emptyMap<String, BookSource>()
                }
                val settings = otherSettingsGateway.currentSettings
                BaseImportUiState.Success(
                    // 整份原文可能是几十 MB，留在 UI 状态里纯属浪费；只需要一个能区分本次导入的标识。
                    source = input.toImportToken(),
                    items = sources.map { source ->
                        val status = bookSourceImportStatus(
                            newLastUpdateTime = source.lastUpdateTime,
                            oldLastUpdateTime = stamps[source.bookSourceUrl],
                        )
                        ImportItemWrapper(
                            data = source,
                            oldData = oldSources[source.bookSourceUrl],
                            isSelected = status != ImportStatus.Existing,
                            status = status,
                        )
                    },
                    keepOriginalName = settings.importKeepName,
                    keepOriginalGroup = settings.importKeepGroup,
                    keepOriginalEnable = settings.importKeepEnable,
                )
            }.onSuccess { importState.value = it }
                .onFailure {
                    importState.value = BaseImportUiState.Error(
                        it.localizedMessage
                            ?: application.getString(io.legado.app.R.string.book_source_import_failed)
                    )
                }
        }
    }

    /**
     * 读取一份导入数据。`reader` 由调用方负责关闭；`sourceUrls` 清单会继续远程拉取并递归解析。
     */
    private suspend fun parseImportSources(reader: Reader): List<BookSource> {
        val document = try {
            parseBookSourceImport(reader)
        } catch (e: BookSourceImportFormatException) {
            // 解析异常来自 Gson，原文是英文；统一换成可本地化的格式错误提示。
            throw IllegalStateException(
                application.getString(io.legado.app.R.string.invalid_format), e
            )
        }
        val sources = when (document) {
            is BookSourceImportDocument.Sources -> document.sources
            is BookSourceImportDocument.RemoteUrls -> document.urls.flatMap { readRemoteSources(it) }
        }
        require(sources.all { it.bookSourceUrl.isNotBlank() }) {
            application.getString(io.legado.app.R.string.book_source_invalid_source)
        }
        return sources
    }

    private suspend fun readRemoteSources(sourceUrl: String): List<BookSource> =
        okHttpClient.newCallResponseBody {
            if (sourceUrl.endsWith("#requestWithoutUA")) {
                url(sourceUrl.substringBeforeLast("#requestWithoutUA"))
                header(AppConst.UA_NAME, "null")
            } else {
                url(sourceUrl)
            }
        }.decompressed().byteStream().bufferedReader().use { streamReader ->
            parseImportSources(streamReader)
        }

    private fun updateImportItems(transform: (List<ImportItemWrapper<BookSource>>) -> List<ImportItemWrapper<BookSource>>) {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        importState.value = state.copy(items = transform(state.items), version = state.version + 1)
    }

    private fun updateImportOptions(
        transform: (BaseImportUiState.Success<BookSource>) -> BaseImportUiState.Success<BookSource>
    ) {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        val updated = transform(state)
        importState.value = updated
        viewModelScope.launch {
            otherSettingsGateway.update { settings ->
                settings.copy(
                    importKeepName = updated.keepOriginalName,
                    importKeepGroup = updated.keepOriginalGroup,
                    importKeepEnable = updated.keepOriginalEnable,
                )
            }
        }
    }

    private fun selectImportStatus(status: ImportStatus) {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        val matching = state.items.filter { it.status == status }
        val select = matching.any { !it.isSelected }
        importState.value = state.copy(
            items = state.items.map { if (it.status == status) it.copy(isSelected = select) else it }
        )
    }

    private fun saveImportedSources() {
        val state = importState.value as? BaseImportUiState.Success<BookSource> ?: return
        launch {
            // 分批入库：两万条书源一次性 copy 再 insert，会同时持有「导入数据 + 整份副本」两份实体。
            // 分批之后每批的临时对象都能及时回收，配合上面的轻量比对，内存占用与条数基本无关。
            val selected = state.items.filter { it.isSelected }.map { it.data }
            var imported = 0
            selected.chunked(SAVE_BATCH).forEach { batch ->
                // 旧数据在这里现查：预览阶段可能为了省内存没有回填 oldData，
                // 保存时按当前列表分片查询，既补齐「保留原名/分组/启用」需要的旧值，也不会一次读整表。
                val olds = repository.getByUrls(batch.map { it.bookSourceUrl })
                    .associateBy { it.bookSourceUrl }
                val sources = batch.map { source ->
                    source.copy().apply {
                        olds[source.bookSourceUrl]?.let { old ->
                            if (state.keepOriginalName) bookSourceName = old.bookSourceName
                            if (state.keepOriginalGroup) bookSourceGroup = old.bookSourceGroup
                            if (state.keepOriginalEnable) {
                                enabled = old.enabled
                                enabledExplore = old.enabledExplore
                            }
                            customOrder = old.customOrder
                        }
                        state.customGroup?.let { group ->
                            bookSourceGroup = if (state.isAddGroup) {
                                linkedSetOf<String>().apply {
                                    bookSourceGroup?.splitNotBlank(AppPattern.splitGroupRegex)
                                        ?.let(::addAll)
                                    add(group)
                                }.joinToString(",")
                            } else group
                        }
                    }
                }
                // 排序号整理留到全部入库后统一做一次：每批都做等于几十次全表扫描。
                imported += SourceHelp.insertBookSources(sources, adjustOrder = false)
            }
            // 只在排序号确实异常时才会重排全表，放到后台跑，不拖慢「导入完成」的提示。
            viewModelScope.launch(Dispatchers.IO) { SourceHelp.adjustSortNumber() }
            ContentProcessor.upReplaceRules()
            importState.value = BaseImportUiState.Idle
            _effects.tryEmit(BookSourceEffect.ImportFinished)
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(
                        io.legado.app.R.string.book_source_import_success_count,
                        imported,
                    )
                )
            )
        }
    }

    private fun exportSources(uri: Uri, ids: Set<String>) = launch {
        var exported = 0
        runCatching {
            // 边读边写：整表一次性 GSON.toJson 会在内存里先拼出几十 MB 的字符串，
            // 两万条书源时低内存设备直接 OOM，失败提示就是用户看到的「导出报错」。
            val output = application.contentResolver.openOutputStream(uri)
                ?: error(application.getString(io.legado.app.R.string.book_source_export_open_failed))
            try {
                exported = BookSourceExport.writeTo(output, exportPageProvider(ids))
            } finally {
                runCatching { output.close() }
            }
        }.onSuccess {
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(
                        io.legado.app.R.string.book_source_export_success_count,
                        exported,
                    )
                )
            )
        }.onFailure {
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(
                        io.legado.app.R.string.book_source_export_failed,
                        // OOM 之类的错误 localizedMessage 是 null，只显示「导出失败：」等于没说，
                        // 退回 toString 至少能看到异常类型。
                        it.localizedMessage ?: it.toString(),
                    )
                )
            )
        }
    }

    private fun uploadSources(ids: Set<String>) = launch {
        runCatching {
            // 上传同样不能拿整份字符串当请求体：String → ByteArray 会再复制一份。
            // 先流式写到缓存文件，交给 OkHttp 以文件形式分块发送，内存占用和条数无关。
            val tempFile = File(application.cacheDir, "bookSource-upload.json")
            try {
                val count = BookSourceExport.writeTo(tempFile, exportPageProvider(ids))
                uploadRepository.upload(
                    fileName = "bookSource.json",
                    file = tempFile,
                    contentType = "application/json",
                ) to count
            } finally {
                runCatching { tempFile.delete() }
            }
        }.onSuccess { (url, count) ->
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    message = application.getString(
                        io.legado.app.R.string.book_source_upload_success_count,
                        count,
                        url,
                    ),
                    actionLabel = application.getString(io.legado.app.R.string.copy_url),
                    url = url,
                )
            )
        }.onFailure {
            _effects.tryEmit(
                BookSourceEffect.ShowSnackbar(
                    application.getString(
                        io.legado.app.R.string.book_source_upload_failed,
                        it.localizedMessage ?: it.toString(),
                    )
                )
            )
        }
    }

    /**
     * 导出的数据源：每次调用返回下一页，返回空列表表示没有更多。
     *
     * [ids] 为空表示整表导出，按 offset 分页；否则把选中的 url 分片批量查询，
     * 避免一条 `in (...)` 塞进两万个变量（SQLite 上限 999）。
     */
    private fun exportPageProvider(ids: Set<String>): suspend () -> List<BookSource> {
        if (ids.isEmpty()) {
            var offset = 0
            return {
                repository.getPage(BookSourceExport.PAGE_SIZE, offset).also { offset += it.size }
            }
        }
        val batches = ids.toList().chunked(BookSourceRepository.IN_QUERY_CHUNK)
        var batchIndex = 0
        val pending = ArrayDeque<BookSource>()
        return {
            while (pending.isEmpty() && batchIndex < batches.size) {
                pending.addAll(repository.getByUrls(batches[batchIndex++]))
            }
            buildList {
                while (pending.isNotEmpty() && size < BookSourceExport.PAGE_SIZE) {
                    add(pending.removeFirst())
                }
            }
        }
    }

}

/** 导入数据的顶层形态。 */
internal sealed interface BookSourceImportDocument {
    /** 顶层就是书源数据：书源数组，或单个书源对象。 */
    data class Sources(val sources: List<BookSource>) : BookSourceImportDocument

    /** 顶层对象只声明了要远程拉取的地址清单。 */
    data class RemoteUrls(val urls: List<String>) : BookSourceImportDocument
}

/** 导入数据不是可识别的书源 JSON，调用方负责翻译成本地化文案。 */
internal class BookSourceImportFormatException(cause: Throwable? = null) :
    Exception(cause?.message, cause)

/**
 * 流式读取一份导入 JSON。
 *
 * 顶层数组逐元素反序列化：既不保留整份文本，也不建整棵 JsonElement 树，只留下解析出的书源对象。
 * 顶层对象（单个书源 / `sourceUrls` 清单）体积很小，直接建树判断形态。
 */
internal fun parseBookSourceImport(reader: Reader): BookSourceImportDocument {
    val jsonReader = JsonReader(reader).apply {
        strictness = Strictness.LENIENT
    }
    return try {
        when (jsonReader.peek()) {
            JsonToken.BEGIN_ARRAY -> BookSourceImportDocument.Sources(
                readSourceArray(jsonReader)
            )

            JsonToken.BEGIN_OBJECT -> readSourceObject(jsonReader)
            else -> throw BookSourceImportFormatException()
        }
    } catch (e: BookSourceImportFormatException) {
        throw e
    } catch (e: Exception) {
        // EOF、语法错误、字段类型不符都属于「文件本身不可用」。
        throw BookSourceImportFormatException(e)
    }
}

private fun readSourceArray(jsonReader: JsonReader): List<BookSource> {
    val sources = ArrayList<BookSource>()
    jsonReader.beginArray()
    while (jsonReader.hasNext()) {
        // reader 版的 fromJson 只消费一个值，不校验其后的文档内容；
        // 数组后面残留其他内容会被忽略，用于兼容手工拼接的导入文件。
        val source: BookSource? = GSON.fromJson(jsonReader, BookSource::class.java)
        if (source != null) sources.add(source)
    }
    jsonReader.endArray()
    return sources
}

private fun readSourceObject(jsonReader: JsonReader): BookSourceImportDocument {
    val objectValue = JsonParser.parseReader(jsonReader).asJsonObject
    val sourceUrls = objectValue.get("sourceUrls")
    if (sourceUrls == null) {
        return BookSourceImportDocument.Sources(
            listOfNotNull(GSON.fromJson(objectValue, BookSource::class.java))
        )
    }
    if (!sourceUrls.isJsonArray) throw BookSourceImportFormatException()
    return BookSourceImportDocument.RemoteUrls(
        sourceUrls.asJsonArray.map { element ->
            if (!element.isJsonPrimitive) throw BookSourceImportFormatException()
            element.asString
        }
    )
}

/**
 * 导入条目相对库里的旧记录是什么状态。
 *
 * 抽成纯函数是为了能单测：大批量导入的判定口径必须和以前一致——
 * 没有旧记录算新增，更新时间更晚算更新，其余算已有。
 */
internal fun bookSourceImportStatus(
    newLastUpdateTime: Long,
    oldLastUpdateTime: Long?,
): ImportStatus = when {
    oldLastUpdateTime == null -> ImportStatus.New
    newLastUpdateTime > oldLastUpdateTime -> ImportStatus.Update
    else -> ImportStatus.Existing
}

/**
 * 导入状态里保存的「来源标识」。
 *
 * 两万条书源的原文是几十 MB，留在界面状态里等于白占一份内存；
 * 界面只把它当作「这是不是同一次导入」的 key，用长度加哈希足够区分。
 */
internal fun String.toImportToken(): String = "${length}:${hashCode()}"

internal fun reorderBookSources(
    stored: List<BookSourcePart>,
    ids: List<String>,
    ascending: Boolean,
): List<BookSourcePart> {
    if (ids.isEmpty() || stored.isEmpty()) return emptyList()
    // 与界面的手动排序保持一致，重复序号的条目也保留原相对顺序。
    val uiOrder = stored.sortFor(BookSourceSort.Default, ascending, byDomain = false)
    val byId = uiOrder.associateBy { it.bookSourceUrl }
    val dragged = ids.mapNotNull { byId[it] }
    if (dragged.isEmpty()) return emptyList()
    val draggedIds = dragged.map { it.bookSourceUrl }.toSet()
    val positions = uiOrder.withIndex()
        .filter { it.value.bookSourceUrl in draggedIds }
        .map { it.index }
    val reordered = uiOrder.toMutableList()
    positions.forEachIndexed { index, position ->
        reordered[position] = dragged[index]
    }
    return reordered.mapIndexed { index, part ->
        part.copy(customOrder = if (ascending) index + 1 else reordered.size - index)
    }
}

private fun BookSourceCheckOptionsUi.toSettings() = CheckSourceSettings(
    timeoutMillis = timeoutSeconds * 1000,
    threadCount = threadCount,
    writeSourceComment = writeSourceComment,
    quickMode = quickMode,
    checkDomain = checkDomain,
    checkSearch = checkSearch,
    checkDiscovery = checkDiscovery,
    checkInfo = checkInfo,
    checkCategory = checkCategory,
    checkContent = checkContent,
).normalized()

private fun BookSourceCheckResult.displayMessage(application: Application): String {
    val errorDetail = detail ?: application.getString(io.legado.app.R.string.unknown_error)
    return when (status) {
        BookSourceCheckStatus.Pending -> application.getString(
            io.legado.app.R.string.book_source_check_waiting
        )

        BookSourceCheckStatus.Running -> application.getString(
            io.legado.app.R.string.book_source_check_running
        )

        BookSourceCheckStatus.Succeeded -> application.getString(
            io.legado.app.R.string.book_source_check_succeeded
        )

        BookSourceCheckStatus.Cancelled -> application.getString(
            io.legado.app.R.string.book_source_check_item_cancelled
        )

        BookSourceCheckStatus.Failed -> when (failure) {
            BookSourceCheckFailure.SourceMissing -> application.getString(
                io.legado.app.R.string.book_source_check_source_missing
            )

            BookSourceCheckFailure.SaveFailed -> application.getString(
                io.legado.app.R.string.book_source_check_save_failed,
                errorDetail,
            )

            BookSourceCheckFailure.Incomplete -> application.getString(
                io.legado.app.R.string.book_source_check_incomplete
            )

            BookSourceCheckFailure.CheckFailed,
            null -> application.getString(
                io.legado.app.R.string.book_source_check_failed,
                errorDetail,
            )
        }
    }
}

private fun List<BookSourcePart>.filterFor(filter: String?, query: String): List<BookSourcePart> =
    filter { source ->
        val filterMatch = when (filter) {
            null -> true; BookSourceViewModel.FILTER_ENABLED -> source.enabled; BookSourceViewModel.FILTER_DISABLED -> !source.enabled
            BookSourceViewModel.FILTER_LOGIN -> source.hasLoginUrl; BookSourceViewModel.FILTER_NO_GROUP -> source.bookSourceGroup.isNullOrBlank()
            BookSourceViewModel.FILTER_ENABLED_EXPLORE -> source.enabledExplore; BookSourceViewModel.FILTER_DISABLED_EXPLORE -> !source.enabledExplore
            else -> filter.startsWith(BookSourceViewModel.PREFIX_GROUP) && source.bookSourceGroup?.split(
                ","
            )?.contains(filter.removePrefix(BookSourceViewModel.PREFIX_GROUP)) == true
        }
        filterMatch && (query.isBlank() || listOf(
            source.bookSourceName,
            source.bookSourceUrl,
            source.bookSourceGroup
        ).any { it?.contains(query, true) == true })
    }

private fun List<BookSourcePart>.sortFor(
    sort: BookSourceSort,
    ascending: Boolean,
    byDomain: Boolean
): List<BookSourcePart> {
    if (byDomain) {
        val domains = associateWith { NetworkUtils.getSubDomainOrNull(it.bookSourceUrl) ?: "#" }
        return sortedWith(compareBy<BookSourcePart> { domains.getValue(it) == "#" }
            .thenBy { domains.getValue(it) }
            .thenByDescending { it.lastUpdateTime })
    }
    val comparator = when (sort) {
        BookSourceSort.Name -> compareBy<BookSourcePart> { it.bookSourceName }
        BookSourceSort.Url -> compareBy { it.bookSourceUrl }; BookSourceSort.Weight -> compareBy { it.weight }
        BookSourceSort.Update -> compareByDescending<BookSourcePart> { it.lastUpdateTime }; BookSourceSort.Respond -> compareBy { it.respondTime }
        BookSourceSort.Enable -> compareByDescending<BookSourcePart> { it.enabled }.thenBy { it.bookSourceName }
        BookSourceSort.Default -> compareBy { it.customOrder }
    }
    return if (ascending) sortedWith(comparator) else sortedWith(comparator.reversed())
}

private fun String.displayName(application: Application) = when (this) {
    BookSourceViewModel.FILTER_ENABLED -> application.getString(io.legado.app.R.string.enabled)
    BookSourceViewModel.FILTER_DISABLED -> application.getString(io.legado.app.R.string.disabled)
    BookSourceViewModel.FILTER_LOGIN -> application.getString(io.legado.app.R.string.need_login)
    BookSourceViewModel.FILTER_NO_GROUP -> application.getString(io.legado.app.R.string.no_group)
    BookSourceViewModel.FILTER_ENABLED_EXPLORE -> application.getString(io.legado.app.R.string.enabled_explore)
    BookSourceViewModel.FILTER_DISABLED_EXPLORE -> application.getString(io.legado.app.R.string.disabled_explore)
    else -> removePrefix(BookSourceViewModel.PREFIX_GROUP)
}
