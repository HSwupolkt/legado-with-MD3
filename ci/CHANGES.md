# 3.26.34 改动记录

对上游 [`HapeLee/legado-with-MD3`](https://github.com/HapeLee/legado-with-MD3) `3.26.34` 的全部改动都记录在这里，代码以补丁形式存放在 `ci/`。

## 改动一览

| # | 改动 | 补丁 |
| --- | --- | --- |
| 1 | 搜索 OOM 修复 | `ci/search-oom-fix.patch.gz.b64` |
| 2 | 搜索期间屏蔽验证码（设置项） | 同上 |
| 3 | 两万条书源批量导出 / 导入 | `ci/book-source-bulk-fix/part-00..03` |
| 4 | 导出单测改纯 JVM | `ci/book-source-bulk-fix/part-04` |

合计 29 个源文件改动（含 4 个新增类、3 个测试文件、四个语系的 `strings.xml`）。

## 1. 搜索 OOM

症状：书源上万后并发搜索直接闪退。

根因：搜索结果一次性堆在内存，低内存机型堆不够就直接 `OutOfMemoryError`。

修复：

- 新增 `SearchGuard`：限制搜索并发、提供 `effectiveConcurrency`、搜索期间统一登记/注销；
- `SearchBooksUseCase` 改流式加载 + 批量写库，进度回调节流，错误日志采样；
- 验证码等待加 120 秒超时，不再无限阻塞；
- `AndroidManifest.xml` 开 `android:largeHeap`。

## 2. 搜索期间屏蔽验证码

设置里新增「搜索时跳过验证码」开关，默认开启。

涉及：`PreferKey.skipVerificationDuringSearch`、`OtherSettings`、`FeatureSettingsRepositories`、`OtherConfigContract/Screen/ViewModel`、`SettingsSearchCatalog`、四个 `strings.xml`；判断统一走 `SourceVerificationHelp.shouldSkipVerification()`。

## 3. 两万条书源批量导出 / 导入

症状：书源到 2 万条，系统文件夹选择器导出报错、文件不完整；上传到 URL 导出同样失败；导入大包时预览卡死。

| 根因 | 修法 |
| --- | --- |
| 导出用 `GSON.toJson(整表)` 先在内存拼几十 MB 字符串 | 新增 `BookSourceExport`：分页取 → `JsonWriter` 逐条写 → 边写边丢 |
| 上传把整串 JSON 转 `ByteArray` 再复制一份 | 先写缓存文件，再把 `File` 交给 OkHttp |
| 导入用 `getAll()` 把整表旧实体读进内存比对 | 改用 `BookSourceStamp`（URL + 更新时间）轻量投影 |
| `Success.source` 挂着几十 MB 原文 | 只存 `length:hashCode` 标识 |
| 保存时一次性 `copy()` 再整体插入 | 按 500 条分批入库，每批现查旧值 |
| `ImportItemWrapper` 是 data class，两万条时深比较卡死 | 改为普通类（引用相等） |

排序号整理在全部入库后统一做一次（`SourceHelp.insertBookSources(list, adjustOrder)`）。

## 测试

| 文件 | 覆盖 |
| --- | --- |
| `BookSourceExportTest` | 流式导出与整表序列化逐字段等价、分页边界不漏不重、空表输出 `[]` |
| `BookSourceImportStatusTest` | 新增/更新/已有的判定口径与原来一致，标识不带原文 |
| `SearchGuardTest` | 并发限流与搜索期间标记 |
| `SourceVerificationHelpTest` | 开关开启/关闭时的跳过判定 |
| `OtherSettingsMappingTest` | 设置项读写映射（27 → 28 键） |

```bash
./gradlew :app:testAppCoreDebugUnitTest \
  --tests 'io.legado.app.help.source.BookSourceExportTest' \
  --tests 'io.legado.app.ui.book.source.manage.BookSourceImportStatusTest'
```

## 构建

`.github/workflows/build-apk.yml`：拉 `3.26.34` + 子模块 → JDK 21 + SDK 37.2 → 应用 `ci/` 下的补丁 → 把改动提交到分支 `fix/3.26.34` → `:app:assembleAppCoreDebug` → 上传 artifact 并建 Release。

本仓库是 fork，GitHub 默认暂停 fork 的 Actions，需在 Actions 页面手动启用后才能跑。

本地构建需要约 8 GB 内存：

```bash
python3 scripts/prepare-ui-forks.py
./gradlew :app:assembleAppCoreDebug
```

## 构建产物

| 项 | 值 |
| --- | --- |
| 文件 | `legado-3.26.34-sourcefix.apk` |
| 大小 | 88,523,545 字节 |
| sha256 | `58b63dcb115549dd06b8655f57c34d6b29f1f5accde9a747cc183a242c1f2d50` |
| 包名 / 版本 | `io.legato.kazusa.debug` / `3.26.34_debug` |
| minSdk / targetSdk | 26 / 37 |
| 已确认包含 | `BookSourceExport`、`SearchGuard`、`skipVerificationDuringSearch` |

待 GitHub Actions 启用后，该 APK 会作为本仓库 Release 的资产发布。
