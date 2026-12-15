# 3.26.34 功能补丁

对上游 `3.26.34` 的三个改动，逐段 `git apply` 即可。全部改动都在本仓库，不依赖其他仓库。

| 文件 | 内容 |
| --- | --- |
| `search-oom-fix.patch.gz.b64` | 搜索 OOM 修复 + 搜索期间屏蔽验证码开关 |
| `book-source-bulk-fix/part-00..03` | 两万条书源批量导出/导入修复（四段拼接后 gunzip） |
| `book-source-bulk-fix/part-04` | 把导出单测改成纯 JVM |

## 一键应用

```bash
git clone --depth=1 --branch 3.26.34 https://github.com/HapeLee/legado-with-MD3.git legado
cd legado && git submodule update --init --recursive --depth=1

git clone --depth=1 https://github.com/HSwupolkt/legado-with-MD3.git /tmp/patchsrc
bash /tmp/patchsrc/ci/apply-all-patches.sh .
```

## 构建

本仓库是 fork，GitHub 已把本 fork 的 Actions 暂停（`Workflows are not currently being run on this fork`），所以 `.github/workflows/build-apk.yml` 现在不会自动跑。

启用后它就能直接构建（不依赖其他仓库）：拉上游 `3.26.34` → JDK 21 + SDK 37.2 → 应用 `ci/` 下的三段补丁 → `:app:assembleAppCoreDebug` → 上传 artifact 并建 Release。

也可以在本地编（需要约 8 GB 内存）：

```bash
python3 scripts/prepare-ui-forks.py
./gradlew :app:assembleAppCoreDebug
./gradlew :app:testAppCoreDebugUnitTest \
  --tests 'io.legado.app.help.source.BookSourceExportTest' \
  --tests 'io.legado.app.ui.book.source.manage.BookSourceImportStatusTest'
```

## 改动概要

**搜索 OOM**：两万书源并发搜索把结果堆在内存里，低内存设备直接闪退。新增 `SearchGuard` 限制并发、`SearchBooksUseCase` 改流式加载与批量写库、验证码等待加 120 秒超时、开 `largeHeap`。

**验证码开关**：设置里新增「搜索时跳过验证码」（默认开），`SourceVerificationHelp.shouldSkipVerification()` 统一判断。

**书源批量导出/导入**：导出原来是 `GSON.toJson(整表)` 先在内存拼几十 MB 字符串，两万条直接 OOM 被 `runCatching` 吞成「导出失败」。改为分页取 → `JsonWriter` 逐条写；上传改为先写缓存文件再交给 OkHttp；导入改用 `BookSourceStamp` 轻量投影比对、每 500 条分批入库；`ImportItemWrapper` 改普通类避免深比较卡死。
