# 3.26.34 功能补丁

这个目录放的是对上游 `3.26.34` 的三段改动，逐段 `git apply` 即可。

| 文件 | 内容 |
| --- | --- |
| `search-oom-fix.patch.gz.b64` | 搜索 OOM 修复 + 搜索期间屏蔽验证码开关 |
| `book-source-bulk-fix/part-00..03` | 两万条书源批量导出/导入修复（四段拼接后 gunzip） |
| `book-source-bulk-fix/part-04` | 把导出单测改成纯 JVM（避免 CI 上 Robolectric 拖死） |

## 应用

```bash
git clone --depth=1 --branch 3.26.34 https://github.com/HapeLee/legado-with-MD3.git legado
cd legado && git submodule update --init --recursive --depth=1
git remote add patchsrc https://github.com/HSwupolkt/legado-with-MD3.git
git fetch patchsrc main --depth=1

git show FETCH_HEAD:ci/search-oom-fix.patch.gz.b64 | base64 -d | gunzip > /tmp/1.patch
git apply --3way /tmp/1.patch

for part in 00 01 02 03; do git show "FETCH_HEAD:ci/book-source-bulk-fix/part-$part"; done \
  | base64 -d | gunzip > /tmp/2.patch
git apply --3way /tmp/2.patch

git show FETCH_HEAD:ci/book-source-bulk-fix/part-04 | base64 -d | gunzip > /tmp/3.patch
git apply --3way /tmp/3.patch
```

## 构建与 APK

本仓库是 fork，GitHub 已将本 fork 的 Actions 暂停（`Workflows are not currently being run on this fork`），所以这里跑不了构建。

APK 由 [`HSwupolkt/legado-md3-build`](https://github.com/HSwupolkt/legado-md3-build) 的 Actions 拉起本仓库的补丁构建：

- p流水线：https://github.com/HSwupolkt/legado-md3-build/blob/main/.github/workflows/build-apk.yml
- **APK 下载**：https://github.com/HSwupolkt/legado-md3-build/releases

要在本 fork 里直接出 APK，需要先在 fork 页面的 Actions 标签里手动启用 workflow（Settings → Actions → Enable），或者把仓库脱离 fork 网络。
