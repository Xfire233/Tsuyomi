<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

<p align="center">
  <img src="tsuyomi-android/app/src/main/res/drawable-nodpi/tsuyomi_launcher_artwork.png" alt="Tsuyomi" width="128" height="128">
</p>

<h1 align="center">Tsuyomi</h1>

<p align="center">Android 轻小说阅读器 · 本地书籍与网站阅读</p>

<p align="center">
  <a href="https://github.com/Xfire233/Tsuyomi/releases">下载 APK</a> ·
  <a href="https://github.com/Xfire233/Tsuyomi/issues">反馈问题</a> ·
  <a href="CONTRIBUTING.md">参与贡献</a>
</p>

阅读自己的电子书，或安装扩展浏览小说网站。支持 **Android 10 及以上版本**，目前为 **Beta 测试版**。

## 下载与安装

前往 [GitHub Releases](https://github.com/Xfire233/Tsuyomi/releases)，下载最新发布的 `.apk` 文件并安装。每个版本的更新内容和已知问题也在发布页中。

**更新时直接安装新版 APK，不要先卸载旧版。** 卸载会删除应用数据；更新前建议备份重要书籍和进度。

## 主要功能

- **本地阅读**：导入 EPUB、TXT、MOBI、AZW3 电子书。
- **网站阅读**：通过扩展浏览书目、搜索小说、阅读章节或论坛帖子。
- **阅读设置**：分页或滚动阅读，调整字号、行距、主题与自定义配色。
- **书架管理**：收藏夹、标签、稍后再读，以及阅读进度和书签。
- **离线阅读**：提前下载章节，断网后继续阅读。
- **备份与迁移**：导出书架、进度和设置，也可选择包含本地原书的完整备份。

## 开始使用

### 读本地书

打开 **书架 → 右上角菜单 → 导入本地书籍**，选择书籍文件。导入后，点书架上的封面即可阅读，不需要网站账号。

### 读网站内容

扩展用来连接不同网站，需要单独安装。官方扩展目前提供 **文库8、ESJZone、百合会（Yamibo）**。

1. 打开 **浏览**，在 **可安装** 列表中选择来源，点 **安装**，查看权限后确认。
2. 在 **已安装** 列表中点 **进入来源**，浏览或搜索想读的书。
3. 如果提示登录或验证，按页面提示打开网站，亲自完成后返回重试。

官方来源列表已配置，无需手动填写仓库地址。也可导入本地 `.hxp` 扩展包，但请只安装你信任的文件。扩展的下载、源码和更新记录见[扩展仓库](https://github.com/Chachaanteng/tsuyomi-extensions)。

需要离线阅读时，先在有网时下载目标章节，并确认下载完成。加入书架不等于已经下载正文和插图。

### 备份与换机

在 **更多 → 数据** 中导出备份。想连同本地书籍文件一起保存，选择 **导出完整备份（含本地原书）**；普通 JSON 备份不包含书籍正文。换机后，在同一页面选择备份文件恢复。

备份不包含网站登录状态或缓存，换机后需要重新登录并下载网站内容。

## 使用须知

- 本地书籍不支持 DRM 加密文件；不同电子书的排版兼容性可能有差异。
- 网站能否访问、是否需要账号、支持哪些搜索和收藏功能，取决于具体来源与网站。Tsuyomi 不自动破解验证码，也不能绕过网站访问限制。
- ESJZone 目录中指向文库8的外链章节暂不支持读取；独立的文库8扩展不受此限制。
- 提供黑白墨水屏模式，但尚未完成墨水屏真机验证；目前优先维护普通手机和平板上的使用体验。

遇到问题可[提交 Issue](https://github.com/Xfire233/Tsuyomi/issues)，附上应用版本、设备型号和复现步骤。请先遮去截图、日志中的账号、Cookie 等私人信息。

## 开发与贡献

使用 Kotlin 与 Jetpack Compose 开发。参与开发请阅读[贡献指南](CONTRIBUTING.md)与 [Android 构建说明](tsuyomi-android/CONTRIBUTING.md)；扩展作者可查看[协议文档](tsuyomi-protocol)。

## 隐私与许可证

不要求注册 Tsuyomi 账号，不收集使用统计或自动上传崩溃报告，也不依赖 Google Play Services。使用网站扩展时，应用会连接相应网站。

Tsuyomi 不提供或托管小说内容，也不隶属于内容网站。请遵守版权规定、所在地法律及网站服务条款。

项目使用 [Apache License 2.0](LICENSE)，第三方许可与归属见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。受 Tachiyomi 等开源阅读器启发，但不是其分支或官方关联项目。
