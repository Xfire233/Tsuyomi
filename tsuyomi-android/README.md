<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<p align="center">
  <img src="app/src/main/res/drawable-nodpi/tsuyomi_launcher_artwork.png" alt="Tsuyomi 应用图标" width="128" height="128">
</p>

<h1 align="center">Tsuyomi for Android</h1>

<p align="center">本地优先的原生 Android 轻小说阅读器</p>

使用 Kotlin 与 Jetpack Compose 构建，支持 **Android 10 及以上版本**（`minSdk 29`）。

## 下载与更新

从 [GitHub Releases](https://github.com/Xfire233/Tsuyomi/releases) 下载 APK，以发布页面列出的版本和制品为准。应用目前处于 Beta 预发布阶段，尚不是稳定版。

更新时不要先卸载旧版，否则 Android 会删除应用数据。请先导出重要数据备份。

首次安装来源、处理验证与离线下载，请见[按版本区分的使用指南](../README.md#使用指南)。

## 功能与状态

- **发现与阅读**：浏览来源、搜索、查看目录与阅读，保存进度和书签。
- **本地阅读（0.5.0-beta.1 预发布）**：导入 EPUB、TXT、MOBI、AZW3，使用同一阅读器保存进度与书签，并可选择含原书的备份归档。
- **本地书架**：收藏夹、稍后阅读、标签、排序与多种布局。
- **离线与备份**：缓存章节和封面，导入或导出本地数据。
- **网站收藏与更新**：查看网站收藏并在确认后操作；更新检查默认关闭。
- **来源扩展**：从官方签名目录或本地文件安装扩展，由[独立仓库](https://github.com/Chachaanteng/tsuyomi-extensions)维护。

当前开发候选（未发布标识 `0.8.0-beta.2` / `versionCode` `10`）已接入 Wenku8、ESJZone、Yamibo、统一聚合搜索、架构重构 v3.1（Room v21 按账号隔离存储、合屏书架与智能夹、受限共享封面内存池、独立持久离线插图存储、批量取消收藏及无图竖卡文库本封套），以及 Standard UI 打磨（11 套共享阅读主题与 Transfer v6 主题扩展、零抖动分页文字 Tab、详情/目录与阅读器完成状态修复）、`.hxp` 可选单色 SVG 来源图标 `display.icon`、聚合搜索作者／发帖者语义区分与独立媒体连接池；新增能力不等于已包含在公开发布 APK 中。[0.5.0-beta.1 预发布](https://github.com/Xfire233/Tsuyomi/releases/tag/android-v0.5.0-beta.1)已提供本地阅读与黑白 E-ink 呈现，不代表稳定版 0.5.0 验收；E-ink 改善与完整恢复验证暂停，实机、TalkBack 与该制品的手机验收仍未完成。应用不提供 CAPTCHA 求解或反爬绕过；安全验证由用户在受控页面完成。

当前候选能力、延期／未解决项及对应 issue 统一维护在[根 README](../README.md#当前开发候选与已知限制)，版本级用户可见变更见 [`CHANGELOG.md`](CHANGELOG.md)；[实现计划与 TODO](../README.md#实现计划--todo)也只在根入口维护，不在组件入口重复列账。

## 开发与贡献

构建、本地 API 29 验证与 Android 贡献说明见 [`CONTRIBUTING.md`](CONTRIBUTING.md)。完整质量门由 [`QUALITY_GATES.md`](docs/process/QUALITY_GATES.md) 维护。Monorepo 与协议入口见[根 README](../README.md)及 [`tsuyomi-protocol`](../tsuyomi-protocol)。

## 隐私、内容与许可

Tsuyomi 不要求账号，不接入遥测、远程功能开关或自动崩溃上报，也不依赖 Google Play Services。项目不托管或提供小说正文，不隶属于内容网站；用户与扩展作者应遵守适用法律、版权和网站服务条款。请勿公开 Cookie、Token、账号、数据库或未脱敏网页内容。

Tsuyomi 是独立项目，与内容网站及所研究的阅读器项目无官方关系。项目自有代码、文档与原创素材使用 [Apache License 2.0](LICENSES/Apache-2.0.txt)；第三方依赖和研究来源的版权、许可及采用边界详见 [`THIRD_PARTY_NOTICES.md`](THIRD_PARTY_NOTICES.md)。
