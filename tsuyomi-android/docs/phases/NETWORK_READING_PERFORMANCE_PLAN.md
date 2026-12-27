<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# 网络与缓存实施计划：快速打开一本书，连续翻到下一章

**状态：#73 的实施与历史机制证据已收录，后续审计修正见下；真实来源延迟预算未验收。** #73 当时保留 600 ms、原有 raw store、串行前台优先和 OkHttp；未发布新协议、插件或传输引擎。主仓保护点 `0e4114191392ea88f53dc3a1b3b3401f6e661a81`。以下旧包收据不代表审计修正后的构建、安装或性能结果。当前预取时机以 [Reader](../architecture/READER.md) 为准。

对应工作包 [#73](https://github.com/Xfire233/Tsuyomi/issues/73)；它是提案，不替代本计划或授予发布权限。

**历史存储对照（N0 局部 + N1a）。** `.local/network-n0/results.json`：同一 Windows/JDK 17，使用真实 `FileHostNetworkCache`、`QuotaFileStore` 和 8 KiB 合成正文，分开构造 8/480 项库；每个新实例先单列首次 miss（`ordinal = -1`），再取 30 个稳定态 miss。480 项的稳定态 P50 为 845.24 → 0.35 ms、P95 为 902.48 → 0.51 ms，无关文件 touch 从每次 480 个降到 0；首次 miss 单样本为 849.09 → 810.48 ms，后者也是零 touch。旧定向 `FileHostNetworkCacheTest` 7/7 和 `:app:compileOnlineKotlin` 不覆盖本次共享 backing 与语义键修正。当前冷查有多少扫描成本、同进程重开效果如何，不能由此组旧数值推出。

**历史 Reader 对照（N1b）。** 同一 API 29 工作机、同一独立测试 APK 对比已含 N1a 的旧 Reader 与 N1b 候选；两条新回归在旧版均失败、候选均通过。人为扣住目录时，旧版直到释放后才看到目标正文；候选在释放前已显示正确正文，目录返回后真实 Next 操作能打开正确下一章。普通 Continue 重用缓存正文与定位，观察到缺图走在线策略及紧邻章预取；同输入显式离线只读磁盘图，无章节请求。计数来自受控来源/媒体，可见性来自 Compose，不是线上耗时或真实 HTTP 字节。

**历史相邻章接手（N2）。** `.local/network-n2/receipt.json` 绑定同一测试 APK、API 29 工作机及前后独立夹具；正确的 Before 收据确实运行到 Next 计数断言（审计收据第 1 项）。扣住响应后点真实“下一章”，普通章目标获取 2 → 1，论坛 Scroll 第 2 页获取 2 → 1；候选 Paged、Dual 也各取一次，显式刷新另取一次。候选 `final-ordinary.txt` 4/4、`final-forum.txt` 1/1；同时保留原正文与定位至目标就绪。这里是受控来源/提供者获取次数，不是线上 HTTP 分布。论坛引擎旧 8/8 与后跑的 2/2 不是同一验证（审计收据第 2 项）。

**预取时机：保留默认 600 ms（历史对照）。** API 29 普通滚动 Reader，下一章由合成来源延迟 420 ms 返回；600 与 250 ms 两组各 20 次操作，每种节奏各 4 次。正文已显示后，分别停留 420 / 850 / 1600 ms 再翻章，从实际点按到观察到正确目标段落的中位数分别为 559.5 → 278.5、207 → 107、97 → 99.5 ms。350 ms 返回时，无用读取启动数从 0/4 增到 4/4（均被取消）；1100 ms 返回时两组都已完成 4/4 次未使用读取。这说明提前预取有收益也有成本，不足以全局缩短；没有据此引入读速模型。每臂先后单独运行，使用真实窗口时钟，不是线上时延分布、论坛结果或剩余阅读时间预测器对照。

**#73 已选行为与历史证据（N1、N3–N5）。**

- 离线下载将目标尺寸解码和落盘字节复核分开；批内证据只保留已准入资源的大小和摘要。写完后复核，包括 Detail 最终缓存状态更新：后写入逐出早先图片时不报完整，且下载不预热 Reader 位图缓存。历史 `final-media.txt` 4/4，另有 Detail 下载动作和论坛页/span 用例；普通正文本轮复用证据与限制见审计 §2.3–§2.5。
- 同源排队选 B：同一来源一个活动请求，计划更新/批量下载排在交互之后，队首后台请求最多被超越四次。模拟混合负载中，前台排队 140 → 60 逻辑毫秒，均为 16 次传输、128 响应字节、零 429；更新完成时间 520 → 540。C 在只有一个处理槽的限速夹具发生两次 429。保留已发事务的排他性，不据 manifest 的并发上限推断请求独立。正式 gateway 调度和策略测试 24/24；该数据不是设备排队 P95。
- 不加第二层 HTTP 缓存。实际安装的三份 HXP 在抽取的 22 个前台获取用例中，19 个为 network-only，3 个 Wenku8 legacy 用例允许 raw 命中；用例数不是流量占比。工作机留存 27 条 HTTP 200 raw 记录，均无 ETag/Last-Modified；不能外推服务器永远不发。保留归一化重放，没有实施/宣称 304 合并。策略实测有了可缓存的重复响应与验证器再重开 N4。
- 保留共享 OkHttp/H2。没有证据说明当前正常冷读由首次直连握手主导；旧定向 TLS/缓存收据的适用范围见审计收据第 4 项。没有受控 H3 端点的同输入增益，不试验全局竞速或更换引擎。

**历史 360 次用户动作对照（API 29、普通滚动 Reader）。** `.local/network-73-final/journey-stats.json` 的 `N0` / `N6` 只是旧夹具两臂名称：旧臂已含 N1a、计时新臂含 N1b/N2/N3，先于下载批末对账及后续审计修正；不是原始 checkpoint 对最新包。两臂同一测试包，每臂六种动作、每种 30 次有效操作，按每臂 5 次交替，无失败。`cold` 是热进程内数据冷，`reopen` 是同进程磁盘恢复；不是冷启动或冷连接。计时从窗口接收点按到观察到唯一正确段落首次绘制；合成源注入 60 ms 往返及 120 ms 正文处理延迟，不是真实 HTTPS、线传字节或物理呈现时间。

| 操作 | 历史旧臂 P95 | 历史计时臂 P95 |
|---|---:|---:|
| 内容冷，直接开章 | 1003 ms | 740 ms |
| 同进程从磁盘恢复精确位置 | 437 ms | 416 ms |
| 显式离线打开 | 418 ms | 502 ms |
| 下一章：预取已完成 | 159 ms | 171 ms |
| 下一章：读取在途 | 400 ms | 314 ms |
| 下一章：未预取 | 559 ms | 579 ms |

历史两臂的 `reopen`、`offline` 均未调合成来源；`next_inflight` 取得正确正文，目标获取每次 2 → 1。`offline`、`next_completed`、`next_not_started` 尾部反而变慢，不能从端到端数据归因；这些数据不证实相应预算达标。另一个旧生产包冒烟收据 `integration.json` 验证 Wenku8 Home→Detail→Reader、进程重启后 Library 续到相同段落及 Yamibo 正文；ESJZone 显示超时/重试，Wenku8 显示重试/验证，均非在线搜索成功。受控搜索结果选中→Detail 通过。未据此宣称真实站点压测、完整 CI、人审或发布。

**建议：保留 OkHttp，首先改“等待谁”和“是否需要这次请求”。** 首次打开不让目录、封面或网站收藏状态阻塞已可展示的详情或正文；连续阅读让前台接手正在加载的同一目标；重复进入优先用已验证的本地内容。之后才为实际仍受网络限制的路径调整同源并发、HTTP 缓存或传输引擎。成功看目标正文真正可读的时刻，不看请求结束、占位图出现或平均下载速度。

**审计修正后的重新测量。** 同一台 API 29 工作机、同一测试 APK、六种条件各臂 30 个窗口输入到正确段落绘制观察（共 360 次，失败 0）。按「旧 Reader → 本轮最终 Reader」列 P95：内容冷开章 936 → 685 ms，在途 Next 384 → 285 ms，已预取 Next 168 → 183 ms，未预取 Next 550 → 554 ms，同进程磁盘续读 378 → 425 ms，显式离线 420 → 438 ms。后两类均为零合成来源读取；没有锁等待、sync 或 touch 的单独耗时，不能从表中倒推其原因。测试臂和工作机在线包来自同一版源码、不同构建变体，不声称二进制相同或线上 P95 已达标。最终工作机真实 Library Continue 回到相同段落，HXP 未变。完整 `:core:network:testDebugUnitTest` 与 `:reader:engine:test` 分别实跑 144/144；XML、APK 摘要和分组原始行保存在本地 `network-73-audit` 收据目录。

## 一、从当前实现出发

以下路径和符号由审计修正后的源码可复核，Android 模块相对 `tsuyomi-android/`。有机制不代表它在某台设备上占主要耗时。

| 链路 | 当前实际行为 | 对下一步的影响 |
|---|---|---|
| Home / Search / Detail | `app` 的 `SourceHomeController`、`SourceFlowController` 已支持带查询与游标的 Home 快照、同账号详情重放；`SourceSearchRouteOwner` 跨来源最多三个子任务，现代在线搜索单独要求网络。`SourceRouteScopedOwners.kt:267–375` 对独立端点可并行启动 Detail/Directory；相同端点可在同一原生操作中复用一次已准入响应，URL 相同本身不足以复用。在线目录目前仍取新。 | 不再造一层 Home 缓存或重复做 Detail 并行；查哪些 UI 动作还在等待无关结果。同一 HTTP 页服务两个投影时，区分省一次 GET 与省一次解析。 |
| 正文与论坛 | `SourceReaderRouteOwner.claimChapterPreload`、`ForumReaderRouteOwner` / `ForumReaderController.prefetchAdjacent` 接手同目标在途工作；普通章先查归一化磁盘。首次打开稳定 `150 ms` 后、连续顺向翻章时立即（`0 ms`）预取一相邻目标及至多两张当前插图（2026-12-12/13 授权修订原 `600 ms` 延迟），且未消费投机预取不直接占用持久归一化正文配额或改变下载角标；论坛只取已知故事范围内的下一物理页或已验证作者章。 | 只消费仍获准的同目标正文或已接手的失败；不因失败自动补发。以前一章留屏不能证明新章已绘制。 |
| 插件执行 | 生产者 `src/{wenku8,esjzone,yamibo}/index.mts`：Wenku8 legacy Home/Detail/Directory/Chapter 声明 `default`；现代搜索、更新、远端书架用 `network-only`。ESJ 多个读操作共用详情页；Yamibo 物理页、PID 与作者语义章节不等价，某些搜索有第二步。两者通用 GET 构造器用 `network-only`。SDK 还独立约束签名操作。 | HTTP 状态、插件解析成功、目录完整、论坛目标已定位是四件事。先消除无用请求/重复解析，再考虑变更生产者协议；Android 不根据站名猜 URL 和页序。 |
| 传输与调度 | `core/network` 的 `PinnedHttpsHostTransport` 已共享基础 `OkHttpClient`，派生 client 复用底层池，支持 HTTP/2、HTTP/1.1；自管逐跳重定向、地址检查、单次交付、取消和超时，不用 OkHttp 磁盘缓存。`HostNetworkGateway.kt:617–655` 普通缓存未命中后按 source ID 进进程级互斥；受保护事务也占同一通道。媒体走单独入口，并非所有流量都过这把锁。物理交换超时不包含前面的排队。 | 先测队列、连接是否复用、TTFB 和站点限速。不靠调 `Dispatcher.maxRequests` 改一个更外层的协程锁。扩展工作树三份 manifest 配置的并发上限为 2，不等于已安装版本均为 2，更不等于应无条件打满。 |
| 原始响应缓存 | `SourceGatewayFactory` 按规范根目录共享 64 MiB / 512 项 raw backing；各网关保留自己的会话分区和传输。`HostNetworkCache` 的语义别名按活跃扩展版本分域；同分区和解码模式的 method+URL 可跨版。`DEFAULT` 命中报 `FRESH`；`VALIDATE` 不查 raw，且不合并 304。 | 遵守 [SOURCES](../architecture/SOURCES.md#network-cache-and-diagnostics) 和 [Host API](../../../tsuyomi-protocol/docs/hxp-host-api-v1.md#request)；不能把 `FRESH` 当 HTTP 新鲜度，把 `VALIDATED` 当服务器确认，或把 raw 命中当已准入章节。 |
| 已验证内容、媒体和离线下载 | `NormalizedSourceStore` 有 256 MiB / 20,000 项配额；`NormalizedForumReaderStore` 对页面、边界和 span 有依赖证据。`HostCoverLoader` 已按完整媒体请求与 owner 合并在途任务，封面/插图分预算。显式章节下载要求正文及所需图片落盘读回；`UpdateCoordinator` 与批量下载各自有序处理。 | 不用新图片库再建一个无账号分区的缓存；不要把投机内存命中当成离线下载完成。更新/下载可能与读者争同源通道，这与图片解码争 CPU/内存应分别测。 |

**已有证据和缺口。** 历史同机回环 TLS/HTTP1.1 四次顺序 GET，公共地址场景中位总时长 17.64 → 9.47 ms、握手 4 → 1，但首次调用 5.72 → 6.51 ms；另一组保存筛选的 Yamibo Home、每请求模拟 80 ms，首卡中位 430 → 213 ms，请求 3 → 1。历史 Yamibo 一次 Detail 5,329.5 ms，其中目录 **3,116.7 ms、零物理请求**，QuickJS 约 168 ms；未埋点的空窗不能全算作鉴权。近期 Wenku8 原数据首屏与进程重入已恢复封面，不是首帧计时。这些分别是旧受控对比、旧单次 trace、功能冒烟，**均非此 checkpoint 的 P95**。本地证据定位：`.local/reform-perf-20261106/execution.json`、`.local/source-investigation-20261110/POST_FIX_REVIEW_AND_REPAIR_HANDOFF.md` §性能证据（`DIRECTORY op9`）、同目录 `cover-first-screen-20261112.json`。没有这些私有文件也可按第五节复现基线。

**交叉核验口径。** 将原始 `human-568841-stages.txt` 按 `op=9` 提取，213 条事件均为 `req=0` 且 `dropped=0`；ACTION 首尾相差 3,116.643 ms，`PARSER` 两标记相差 167.841 ms（含宿主桥接，不全是 JS 执行），616,034 → 1,673,208 µs 之间有 **1,057.174 ms 无阶段标记**。后者不能分摊为磁盘、Room、调度或鉴权耗时。`op=6` 的 368.2 ms 是写入完成到状态读取开始的等待，并非 `STATUS_READ` 自身用时。它只有一次成功建连，不是 IPv6 黑洞证据。当前 `SourceCredentialStore.getSnapshot/durableAccount` 已有进程内 memo，不重做历史修复。

## 二、同类客户端与技术选择

| 一手参考 | 借什么 | 不照搬什么 |
|---|---|---|
| 轻小说客户端 Hikari：固定版本的 [Reader 控制器](https://github.com/Xfire233/hikari_novel_flutter_plus/blob/a1feba6d1dd8dbbdd2b5ae042e44f2ec54d26bef/lib/pages/reader/controller.dart)、[正文仓库](https://github.com/Xfire233/hikari_novel_flutter_plus/blob/a1feba6d1dd8dbbdd2b5ae042e44f2ec54d26bef/lib/pages/reader/reader_content_repository.dart)、[预取策略](https://github.com/Xfire233/hikari_novel_flutter_plus/blob/a1feba6d1dd8dbbdd2b5ae042e44f2ec54d26bef/lib/pages/reader/reader_preload_policy.dart) | 正文缓存优先，加载代次与 UI 发布分离；基于读速、实测加载时间和 idle 决定是否预取，拖动时不预测。适合测试长章慢读与短章连翻的差别。 | 不因一个代次过期就让旧任务无限跑，不照搬阈值或站点专用传输。相同站点的参考价值是流程，而不是它的延迟可转移。 |
| 漫画客户端 Mihon：[ChapterLoader](https://github.com/mihonapp/mihon/blob/4823ba69ca65fa707fb89406f3a4c43c9e0053dd/app/src/main/java/eu/kanade/tachiyomi/ui/reader/loader/ChapterLoader.kt)、[HttpPageLoader](https://github.com/mihonapp/mihon/blob/4823ba69ca65fa707fb89406f3a4c43c9e0053dd/app/src/main/java/eu/kanade/tachiyomi/ui/reader/loader/HttpPageLoader.kt) | 先调度正在看的页，再算周边窗口；活动 job 去重，滚出窗口取消，优先级随可见性变。章节目录和页图加载分离。 | 文本读者不需要一次预载一批大图；非空页面不等于论坛语义章节完整。借“当前页不排在预测工作后面”，不借并发数。 |
| [Maven Central](https://repo.maven.apache.org/maven2/com/squareup/okhttp3/okhttp/maven-metadata.xml)、[OkHttp 5.5.1 发布记录](https://github.com/square/okhttp/blob/parent-5.5.1/CHANGELOG.md)、[EventListener](https://github.com/square/okhttp/blob/parent-5.5.1/okhttp/src/commonJvmAndroid/kotlin/okhttp3/EventListener.kt) | 本次调研可核实的最新稳定版就是项目 `libs.versions.toml` 的 **5.5.1**。保留共享池、协程取消和已有阶段事件；队列若在 OkHttp 之外则必须在真正的持锁点测。 | 不因库支持新 DNS/ECH 就默认开启；也不把没发生 TLS 事件当作零毫秒新握手。升级库不是本轮性能任务。 |
| [Android 官方传输栈对照](https://developer.android.com/media/media3/exoplayer/network-stacks)、[离线优先指南](https://developer.android.com/topic/architecture/data-layer/offline-first)、[RFC 9111 §4](https://www.rfc-editor.org/rfc/rfc9111.html#section-4) | 可见内容优先从本地取得；HTTP 条件请求使用表示身份、验证器和响应指令。HttpEngine/Cronet 可作为真实 H3 对照。 | 流媒体的推荐栈不是短文本的结论。平台 HttpEngine 需 API 34 或 S Extension 7，API 29 不能全靠它；Play Services 不可假设存在，embedded 有包体和第二套栈成本。换 Ktor/Retrofit 外观不减少一次请求，换 Coil 也不能替代已存在的媒体权限与去重。 |

交叉报告的同行表不整体采用。这里对照的 Hikari Flutter 版本是 Dart Dio、Drift/Hive 与章节文件，而非 Android OkHttp/Room；保留其可核实的阅读策略。[Kotatsu 的固定源码](https://github.com/KotatsuApp/Kotatsu/blob/34f6e5232bf7f0bcdf8f3fbddb986697518e82a4/app/src/main/kotlin/org/koitharu/kotatsu/core/parser/MangaLoaderContextImpl.kt)能确认共享注入的 OkHttp 与独立浏览器执行器，不能证明本项目的最佳并发数。报告未给可核验的 Legado `PreDownloadManager` 源码版本，或能证明“仅图片头即足以确认下载完成”的 Coil 依据；两者不作为验收依据。

## 三、哪些旧决定应当推翻

**按正常使用的成本决策。** 可以替换 gateway、缓存格式、SDK 契约乃至引擎；没有因“历史上已经这样写了”而不可动的锁或校验。一个限制要继续存在，需说明它防止哪种可到达的错读、错误写入、越权或丢数据，谁已经负责，以及它让每次打开多等多久。不为假设中的小概率事件再加整条链路的二次检查。

| 决策点 | 推荐替代；什么结果会改变决定 |
|---|---|
| 同源普通读的竞争 | 已选 B：按用户意图排序、同源仍串行。C 只作为独立普通读的候选；须证明依赖顺序、凭据安全、拒绝率与字节不恶化且前台尾部改善，才重开比较。不叠第二套调度，不拆受保护事务。 |
| 为拿最新目录才允许打开已读内容 | 推荐改变**展示**而非伪造新鲜度：同一 durable actor 已验证的目录/正文可先展示并打开已知章节；目录另行取新，失败保留旧目录。新目录替换后以稳定章节 ID 对账，不按行号重定位；不能证明的 forum 边界继续显示未决。手动刷新明确给出本站结果/失败。 |
| 所有阶段反复捕获相同身份 | 若 N0 发现其时间显著，改成每次用户动作只捕获一次不可变上下文，把检查留在真正对外发请求和提交给 UI/磁盘等边界；凭据/插件切换发失效信号。不为一次纯 DTO 转换重开会话或查磁盘。以真实切账号期间不串书/不串账号来验证，不以检查调用次数来验证。 |
| 以 HTTP 方法或站名一刀切缓存 | 按**动作语义**区分可展示内容与何时必须联系站点；modern search/native/update 的网络规则照旧。兼容且已准入的归一化内容可跨插件版本重放；raw 语义别名必须按活跃版本隔离，跨版本的仅是合格的 method+URL raw 记录。`network-only` 不禁止独立的本地展示，且本地结果不算新鲜刷新。 |
| 限定首地址、关闭快速回退，或全量换 H3 | 先分普通只读与不可重放操作。若 N0 显示首次连接占主要等待，普通读 A/B 默认 H2 与经过相同目标检查的多地址建连竞速（连接竞速不等于发送两次 HTTP）；保留单次提交写入。若仍明显受握手/丢包影响且源站支持 H3，再与真实协商成功的 H3 比。若挑战/解析/布局占主导，停止传输实验。 |

## 四、拟实施的用户路径与缓存规则

| 对象 / 动作 | 先给读者什么 | 网络和持久化策略 |
|---|---|---|
| 进入 Home、返回筛选页 | 匹配账号、筛选、游标的既有卡片；可见图优先 | 冷缺失只取目标页；先验证旧元数据再纠正封面用途，不能由 URL 推断公开。刷新与下一页分别提交，不用后者替换已展开列表。 |
| 搜索、详情、目录 | 搜索按来源独立出结果；详情文本、已知目录、可读首章各自就绪即可展示 | 在线发起新搜索按当前协议联系网站；离线只回同意图保存结果。旧目录可先展示，不算 fresh；同一详情/目录响应只在确为同一输入时共用获取，两种 DTO 独立验证，局部失败不清另一项。 |
| 单章、续读、论坛 | 先匹配本地章节/页、精确 locator；切章时旧正文保留至目标可呈现 | 普通读可复用就绪或在途的同目标、再按归一化磁盘与网络路径获取；已接手失败不落入另一条获取路径。精确普通本地续读不依赖 Detail/Directory，离线只取本地；论坛仍按真实页/边界/span 准入。显式刷新不加入普通缓存读，失败不把旧正文报为新鲜。 |
| 封面、插图 | 可见优先，正文不等图片齐备 | 沿用现有媒体分区、可见观察者合并、目标大小解码及分开的内存预算。关掉不再需要的投机观察者；明确用途/账号/引用上下文不同就不共用。图被逐出，当前图可按需补载，不阻塞翻章。 |
| 更新、下载、收藏 | 用户操作可取消，前台阅读不等整批结束 | WorkManager 仅做持久后台任务，不调度互动翻章。下载逐章让出通道、可恢复；正文与必需图读回才显示完成。更新、远端账户观察与写后回读不拿缓存冒充网站事实；写入不投机、不批量自动重放。 |

**HTTP 缓存不是书库（N4 候选，尚未实施）。** 只有真实重复响应与验证器证据支持时，才对照一套按宿主私有分区的 RFC 9111 缓存，或现有 store 的窄元数据；不叠两套。候选仍须保留语义别名分域、逐跳准入及分类拒绝，遵守 `no-store`、`no-cache`、`Vary`，不持久化敏感标头，不伪造 TTL。只有同分区、同表示且有完整已存 body 才考虑合并 304；无 body 的 304 不算成功、不循环重试。挑战、登录或解析失败不替换最后有效内容；私有保存的章节服从既有数据政策。

**在途任务接手，不是全局 URL 去重。** 普通章按来源/书/章、会话和读取意图认领；论坛另守目标类型、目录/边界及依赖。只有仍属当前前台的认领者接收原 typed failure，不换租约、不自动重取；投机失败保持静默。发布、位置与进度归前台；离线、刷新与普通读不互借网络任务，显式 Retry、取消和来源/凭据退役拒绝旧结果。保留一个相邻目标槽；自适应取数时间是候选，不扩大窗口。

### 交叉审阅后纳入的工作项及边界

下列“纠偏/补充”沿用交叉报告的编号以便回查；N0–N6 仍是唯一实施顺序。先解决可复现的额外工作，再决定是否需要替换存储或调度设计。

**本地数据路径（纠偏 1，补充 1、3、6）。**

- **稳定态 miss 不打开无关旧正文。** `FileHostNetworkCache` 对 URL 旧布局按 header 建惰性索引；`SourceGatewayFactory` 让同进程网关共享该 backing。没有持久化完成标记。`HostNetworkGateway.request` 保留 `DEFAULT` 排队内复查，`VALIDATE` 不再做未使用的 lookup（审计 §1.2.1、§2.1）。
- **配额成本分库测，不全局删持久化。** `QuotaFileStore` 写临时文件后 `fd.sync()`，发布前 `scanEntries()`，成功读后更新 mtime。`CACHE` 可按 LRU 淘汰；归一化内容在 `NO_BACKUP`，配额不足应拒写而不是删读者数据。若扫描确属瓶颈，先试同一目录多实例共享的大小/条数索引、可重建缓存的节流 touch；重启可重建，配额和原子替换仍准确。只有可重新获取的数据才实验减少同步。`migrateForumOwner` 已有标记，分首次迁移和已迁移测；`writePage` 写页及 PID 索引，只有第 1 页另写初始记录。不把合并记录格式设为前提。
- **目录离线角标仍校验正文及资源。** `SourceFlowController.cachedChapterIds` 合并候选枚举，每带图章节一次挂起切 Main；保留逐章解析和实际媒体复核。按书章/正文版本绑定的资源清单只是候选，须证明正文替换、图片损坏或逐出及账号切换不会报完整。
- **下载不是刷新。** 普通 `cacheChapter` 只在精确正文获取证据匹配时跳过 chapter client；证据不存在或不匹配就正常获取，不妨碍独立的离线重放。图像落盘、实际字节和整批末尾核验照旧，详见 [SOURCES](../architecture/SOURCES.md#network-cache-and-diagnostics) 与下方审计 §2.3–§2.5。

**先看到正文（纠偏 2、3，补充 2、3、4、5）。**

- **区分普通续读与显式离线。** `SourceRouteOwner.resumeReading` 使用精确保存位置与 owner-admitted 正文直接进入普通 Reader，不要求有 Detail/Directory。网络准入与本地呈现分开：匹配启用会话的普通续读可补缺图、预取；显式离线或来源禁用仍不联网。论坛不走普通捷径，详见审计 §1.2.4。
- **普通章正文与目录分开提交。** `SourceReaderRouteOwner.load` 先提交独立准入的目标正文，再由 `hydrateDirectory` 更新自己的 `readerDirectory`；匹配路由、选择、代次才发布到抽屉与上下章。仍需外部目录证明的读法不跳过依赖。历史屏障证据见 N1b。
- **区分恢复、绘制与可操作。** `SourceRoutes.kt:1335–1424` 有包解析 → route restore → 条件 load；热路由可使用绑定同一 back-stack entry、书章与包的内存快照，冷恢复仍读保存参数，不能直接借可变的全局选择。书签/排版偏好首次发射影响 `loading`、交互和后续预取；`ReaderScreen` 在文档非空时仍可绘制，不应以假默认设置换“首帧”。分别测路由解析、目标绘制和可翻章时刻。
- **减少重复 I/O，保留不同语义。** `prepareDetail` 已改用 `readDetailForRestore` 从同一归属记录派生摘要及当前版本有效的详情；旧摘要不等于新详情。`ModernSourceController` 与 legacy `admitSourceRead` 查库和切线程路径不同，成本尚未分离；不删除包、启用状态、账号或授权变更两侧的检查。
- **QuickJS 消除同一次调用的重复编码。** `QuickJsRuntimeLane.callJson` 复用同一 UTF-8 缓冲区检查限额和传 JNI；`SourceExtensionClient.callOptional` 保留 modern `CAPPED` 映射。`requirePolicyExports` 不是固定三次，也不能只检查一次永久有效：函数可被替换，lane 可重建。其余解析边界见审计 §3.3。
- **分页只复用等价的文本测量。** Scroll 已跳过普通单层 ruby 的预测量，复杂、多层或超宽注音仍有需要。Paged 已复用参数完全相同的段落/单元格计划（审计 §3.11）；同步分页尚在，未由此观察到长帧。若有实测再评估渐进分页；不搬走 Compose 测量 owner，不改精确锚点或进度语义。

**预取与传输（纠偏 4–6，补充 7、8）。**

- N2 已为现有读 owner 保留**一个相邻目标槽**，前台先认领再推进选择代次。普通与论坛图预取均启动独立 job，不等两张图全部结束才取下一正文；区分启动时间与带宽/CPU 竞争。按 2026-12-12/13 授权修订，首次进章在稳定 `150 ms` 后触发预取，连续顺向切章（上一目标亦属相邻顺翻且前序工作完成/顺接）可 `0 ms` 立即启动，且未消费预取与持久归一化配额/下载角标解耦；进度触发与超窗口多章预取仍不引入。
- N3 的有限并发候选只针对独立普通 HTTP 读。`VerifiedBrowserGetTransport` 的 pace 在取得浏览器之前，实例各有状态；`ControlledWebLoginSession` 的进程级 `tryLock` 忙时可失败，不是一个全局排队器。需要已验证浏览器或站点要求退让时，停止会争用该通道的投机网络工作，不暂停纯本地命中或无关来源，不将浏览器当额外并发槽。页面完成后确有 250 ms 等待，以容纳延迟 DOM；用本地静态页、延迟正文、短有效页、重定向和前台取消比较“内容已就绪即采集”，只有内容等价才缩短。既有主框架过滤、标题和最终 URL 修复不重做；不许诺每页净省 250 ms。
- N5 仅在普通直连冷读证据支持时试多地址。`PinnedHttpsHostTransport` 同时限制 DNS 结果、建连次数、HTTP 交换次数，且有复用连接检查；代理下一跳不是源站 IP。保持整组地址准入规则，分别计 TCP 尝试、TLS 结果、实际发出的 HTTP 次数；即便竞速也不得把一次动作变成两次提交。不把一次成功的 514 ms TCP 当作首选地址失败。用双地址受控夹具验证失效首地址/健康首地址，另测复用和取消；不向写事务、代理、匿名媒体或已验证浏览器全局开同一个开关。

### 审计逐项结论（§1–2）

编号对应本地审计原稿 `.local/NETWORK_73_VERIFICATION_AND_FULL_AUDIT.md`；规范由 [SOURCES](../architecture/SOURCES.md) 及其协议 owner 定义。以下区分当前源码、已留存的旧收据和建议。源码命中不等于执行通过；未删除来源、凭据/账号、包/授权、目录/依赖、取消、发布、数据完整性或传输准入围栏。

1. **§1.1 — 已有机制。** `SourceRequestLanes` 是同源一槽的 B，四次超越上限、等待取消及事务排他均保留（旧调度/策略 XML）；`readDetailForRestore`、`SourceReaderRouteOwner.hydrateDirectory`、在途认领和批末图片读回也已落地。独立机制证据分别见 `network-n1b/candidate.txt`、`network-n2/receipt.json` 及 `network-73-final/final-media.txt`、`final-routes.txt`；这些不替代审计修正的收据。
2. **§1.2.1 — raw 冷查寿命。** 旧实现每个 `SourceGatewayFactory.create` 构造 backing；现在同一规范缓存根共享 `FileHostNetworkCache` 与惰性 URL 索引，凭据分区及会话传输仍各自持有。进程重启仍可能扫描，无迁完哨兵。`SourceGatewayFactoryInstrumentedTest#successive_factory_sessions_reuse_the_raw_store_but_own_their_transports` 是定向验证入口；旧 `final480`、`ordinal=-1` 仅一个冷 miss，不拆分构造与查找耗时。
3. **§1.2.2 — 配额成本属实，归因未知。** `QuotaFileStore.scanEntries`、写入 `fd.sync()` 和读时实例锁内 `touch()` 仍在；旧冷 miss 是零 touch，旧 Reader 尾部无各库扫描、锁等待、touch、sync 的分段数据。不能称其中任何一项导致 `offline` / `next_completed` 回退。
4. **§1.2.3 — 接手失败已修。** `SourceFlowController.prefetchChapter` / `requestChapterBody` 和 `SourceReaderRouteOwner.claimChapterPreload` 向仍当前的认领者交付原 typed failure；不走第二次正文获取，旧页保留。未认领的失败静默，显式 Retry 使用新操作并拒绝迟到结果（`claimed_reader_prefetch_failure_uses_original_error_without_replay`、`explicit_reader_retry_rejects_late_claimed_prefetch_failure`）。论坛在稳定窗口结束前尚未发起的请求不计为接手失败。
5. **§1.2.4 — 直接续读已修，论坛不套捷径。** `prepareResumeLoad` 以同书保存 locator 和匹配本地正文恢复；没有 Detail/Directory 时可使用 Library 摘要和本地章信息，不能据此推导来源 URL、相邻章或网络权限。`navigateReader` 在导航前将已准备状态的 token 绑定到 Reader 参数。`disabled_cold_library_reader_restores_download_and_exact_progress_without_transport` 以无详情/目录的夹具覆盖此路径。论坛仍经 Detail 的 forum Reader，保留 PID/页/span 证明。
6. **§2.1 — 版本围栏已恢复，双查不一刀切。** `InMemoryHostNetworkCache` / `FileHostNetworkCache` 按活跃版本隔离语义别名，method+URL 的合格 raw 记录仍能跨版。旧版本化路径及头须互证，中间无版本别名不重放（`FileHostNetworkCacheTest#alias_migration_requires_a_versioned_path_and_matching_header`）。`HostNetworkGateway.request` 的 `DEFAULT` 内外查有消费方，内查能使用等待期间写入的结果；`VALIDATE` 不再执行两次无用 lookup，`NETWORK_ONLY` 也不查。保留单独的 `rememberLastGood`，未实施 ETag/Last-Modified 条件请求或 304 合并。
7. **§2.2 — N5 未实施属实，是停止决策。** `PinnedHttpsHostTransport` 仍选择首个已准入地址，关闭 `fastFallback` 和自动连接恢复；共享池及 HTTP/2 留用。多地址、DNS TTL 缓存、预热和 H3 都不是当前实现，没有证据说明首连足以主导正常冷读。不放宽整组地址、逐跳、取消及单次交付约束。
8. **§2.3 — 普通下载跳过正文获取须有精确证据。** 旧 `cacheChapter` 调用 chapter client 不必然发物理 GET。现在 `NormalizedSourceStore.ChapterAcquisition` / `readAcquiredDocument` 以匹配当前 package SHA、durable owner、书章及所选 chapter 请求（含 URL）的 SHA-256 证明实际保存字节；缺失、不符或读回失败不当作当前版复用。证据有界、可逐出，不改变既有正文格式或离线可读性；参见 `explicit_download_reacquires_unproven_or_nonmatching_normalized_body`。缺图仍由现有媒体 owner 获取，需原生目录准入时不绕过。
9. **§2.4 — 下载与状态解码不同。** `HostCoverLoader.cacheForOffline` 对盘上已有编码字节也做目标尺寸解码；有批内证据的 `verifyOffline` 流式核验精确大小及 SHA-256，仍在 store 实例锁内，但不重复解码或预热 Reader 位图。缺证据的离线状态检查及真正绘制仍可解码。禁止以文件头、文件存在或旧成功替代最终读回；见 `downloadReadbackChecksTheExactEncodedBytesIncludingSizeAndEof`。
10. **§2.5 — 状态扫描仅减少可证实重复工作。** `cachedChapterIds` / `cachedDocumentIds` 一次筛选并解析所有者候选，普通带图章节合并成一次挂起 Main 检查，不再每图 `runBlocking`；仍完整读取正文。`NormalizedForumReaderStore` 的论坛依赖与资源复核未替换；轻量清单是建议，不是完整性证据。
11. **§2.6 — UI 机制不等于阻塞瀑布。** `SourceRoutes` 的包解析、恢复、初始空偏好和效果确实存在；`ReaderScreen` 有正文时可独立绘制，尚无关键路径 trace 证明这些效果主导首帧或 jank。保留 exact entry/书章/包/授权和定位校验，分页见 §3.11。

**§1.3 收据边界（均为历史）。**

1. **N2 Before 文件不能互换。** `.local/network-n2/before-ordinary.txt` 因 `NoSuchMethodError: prepareChapter$default` 失败，`before-forum.txt` 在 `awaitMounted` 超时；两者都不能计数。但同目录的 `before-ordinary-final-probe.txt`（`Next must inherit the already-started acquisition`）与 `before-forum-physical.txt`（`scroll: Next reuses the in-flight page 2 acquisition`）均到达预期 1、实测 2 的目标断言。它们是有计数的预期回归失败，不是测试通过，也不是缺少 Before；`receipt.json` 将其与 After 的 1 次锚在同一有界夹具对照。
2. **论坛引擎 8 ≠ 2。** `.local/network-n2/forum-engine.xml` 保留 8/8 接手/权限撤销/取消等用例；后来的 `.local/network-73-final/TEST-org.tsuyomi.reader.engine.ForumReaderControllerTest.xml` 仅为两项下载/逐出检查的 2/2。`final-assemble.log` 的 `:reader:engine:test UP-TO-DATE` 不证明重跑了这 8 项或全套。
3. **旧 360 不是最新包。** `.local/network-73-final/journey-stats.json` 的合成 `N0` / `N6` 臂为 `8e3fc38e…` / `f86e1bb8…`，不同于同目录 `integration.json` 的生产冒烟 `productionAfter=04ce34c1…`（也不同于 `finalFixture=7e1cf1d3…`）。计时在下载批末对账与审计修正之前；两份收据不合并，不将旧 P95、获取次数或在线可用性当成本次结果。
4. **TLS、缓存及网关 XML 各有范围。** `.local/network-73-final/tls-cache.log` 是旧定向任务成功日志，无用例数；后留存的 `HostNetworkGatewaySchedulingTest` 与 `HostNetworkGatewayPolicyTest` XML 是调度 3、策略 21，未保留同次 `PinnedHttps*` / `FileHostNetworkCacheTest` 的 XML。后跑产物覆盖不推翻旧证据，但不能声明当前同一构建全过。生产 `integration.json` 的在线搜索重试/超时/验证也不算成功。

### 审计外围十一项（§3）

1. **`QuotaFileStore` — 部分采纳。** 现仅 raw backing 共享；锁是实例级，`writeSuspending` 的暂存不持发布锁，`inspect` 不 touch。全局单例/索引、迁移哨兵及减少同步均是建议，未证收益；必须保留跨实例配额、持久 LRU、`NO_BACKUP` 不误删和中断恢复。
2. **`SourceCoverCache` — 每图准入不等于每图捕获凭据。** 受保护在线分支才 `captureMediaOwner`；公开获取走 `HostNetworkGateway.fetchPublicMedia`（不用来源 Cookie），盘命中也不捕获受保护传输租约。观察 lineage、owner、option epoch、发布仍有检查；按批 memo 是建议，DAO/HMAC/线程成本未量化。
3. **`SourceExtensionClient` / `QuickJsRuntimeLane` — 已去重复 UTF-8 编码。** `callJson` 用同一字节数组检查 8 MiB 上限并传 JNI；`callOptional` 仅将对应 modern 上限错误映射为 `CAPPED`，不合并 native 参数错误。成功分类再解析仍可能传正文两次，拒绝时不进 parser。`SourceProjectionJsonCodec` 保留字节限额、迭代深度、重键、原始/解码 Unicode、物理页错误的较小包络；合并调用/换解析器只是建议，并非删去“五次无效扫描”。
4. **`SourceRequestLanes` — 未放宽。** 每 source ID 一进程槽，四次超越限制；受保护事务同槽，媒体有独立入口，并非全流量串行。C 的单槽限速对照出现 429；manifest 是上限不是请求独立性承诺，不能据此开通用并发。
5. **`HttpsRepositoryFetcher` / `SourceCatalogController` — 事实与候选。** `HttpURLConnection` 请求 `identity`、只收 2xx；多仓刷新逐个等待。共享客户端、gzip、304 或并行未实施，收益未知；须保住解压后限额、HTTPS 跳转、取消/总期限、窄重试、验签和安装串行，不混入来源 Cookie。
6. **`OfficialRepositoryClient.cached()` — 重读是耐久权威检查。** `loadCachedLocked` 重读签名状态及 durable floor 防止同目录其他 client 滞后；`UpdateSourceRuntime.readVerifiedPackage` 条件调用，不是固定每本 2–3 次。`mtime + size` 不能证明替换/ABA、撤销或回滚，用它跳过重验未采纳。
7. **`UpdateSourceProbe` — 每个走到打开阶段的候选建/关会话。** 不可用来源会先返回；raw backing 已共享，不应再推导每本两次配额扫描。`checkedLease` 和发布租约绑定该书/操作、包和授权；按源池化只是提议，不能复用已退役客户端或延迟失效。
8. **`SourceSearchRouteOwner` / `SourceSessionOwner` — 不是等价重复检查。** 聚合搜索有界并行；`SourceExtensionClient.searchDescriptor` 已在 client 内 memo（含纯缺失）。按 package SHA 全局缓存假定 JS 纯性/重建等价，未证。打开会话前后读取权威是跨挂起检测变动，Detail URL 比较决定目录独立或同响应复用；保留这些边界。
9. **`VerifiedBrowserGetTransport` — 固定 250 ms 属实，不是每次重建。** `onPageFinished` 后仍查主框架、挑战、标题与当前 owner；成功 GET 可保留匹配 warm WebView（最多 90 秒）。`ControlledWebLoginSession` 清理不是每次回退证据。DOM 提前结束仅是候选，须证明延迟正文、重定向、挑战、取消下的内容等价；不许诺净省 250 ms。
10. **`PublicationResourceAccess` — 包装器不等于独立连接池。** `PinnedHttpsHostTransport.DEFAULT_CLIENT` 共享底层池；实际复用仍取决于路由。绑定重读和未合并同 URL 的在途工作确实存在；单飞只是建议，需按出版物/原始摘要/代次/URL，保留字节预留、独立取消、撤销及晚结果拒绝。
11. **`ReaderPagination` — 已精确复用，不承诺尾延迟。** `measureTextSegment` 仅完整区间且有效样式等同计划时复用 `measured`；表格按单元格复用等价完整计划，切片/缩进变化保留原生重测。Paged 仍在 Compose `remember` 同步计算，不是已测卡顿；不直接移往 `Dispatchers.Default`，不把少一次调用写成省一半排版或 P95 收益。依然以最终片段的绘制、定位、可访问与命中几何验收。

## 五、怎么知道读者真的变快

**基准定义。** “合适网络”首轮定义为受控 HTTPS 服务、RTT 40–80 ms、下行 ≥10 Mbps、无注入丢包、服务处理 ≤150 ms/请求、无登录/验证交互；普通章节体量、目录条数和图字节固定并记录。另测高延迟/丢包、限速或 429、离线和用户快速跳转作对照，不能把它们混入优网分位数。真实站点只做经授权的少量原路径体验观察，不拿线上网站压测。硬件与 API、布局模式、输入数据、APK/HXP、网络协议、缓存状态和后台负载相同才作 A/B。分别记录进程冷/连接冷/数据冷、仅磁盘热的进程重入、同会话热、预取完成/在途/未启动。用独立夹具或可复制数据，不清工作账号的缓存制造冷启动。

**N0 本地成本对照。** 固定书章/位置和响应，分别在小库、接近配额的夹具库测规范命中、普通 raw miss、旧布局首次迁移/迁移后及 `NETWORK_ONLY` 对照；固定同批图片数与目标尺寸。按操作记录枚举条数、真正打开的文件数/字节、touch/sync 次数及用时、配额等待、DAO 次数、JNI 编码字节、图解码次数和目标帧，不采内容。分别阻塞目录、图片、预取三处，判断等待与资源竞争；分别保留显式离线与普通续读的物理请求数。**零网不等于零 I/O，零 I/O 也不等于已绘制。**

**#81 体验验收。** 以同一最终候选在原使用路径上的正确性和流畅度为准。整体提速 2× 是参考，不是交付门槛；不要求为收尾跑完整双基线矩阵。记录首击反馈、正确内容首次呈现和连续操作后的落点，覆盖冷启与首次/缓存开书、ESJZone 连续切章、Yamibo 目录与章末回复及开关、混排点按翻页、详情收藏与就地恢复。明显卡顿或空白、漏操作、重复提交、错位、越权和数据丢失不能由平均提速抵消。下表绝对体验预算仍用于定位和报告偏差；保留单项防回退和资源限制。定向回归、实际呈现与人工体验分列，未覆盖项保持待验。

**仅在报告整体提速时。** 保留原始源码及交互候选的独立输入，分别直接对最终同形态产物做 AB/BA 交替配对。冻结 13 项：冷启非空书架、返回历史、进智能夹、首入来源、搜索、缓存详情、续读、相邻章、混排图面翻页、论坛目录、阅读设置、本地 EPUB、同源更新竞争下前台阅读。按系统接纳启动或最后必要输入 UP 至正确目标首次呈现并验证操作。每项取最近秩 P95，速度比为基线除以候选；整对独立重采样 10,000 次，分别报告两线 13 项等权几何平均及 95% 区间。单项候选不得变慢，候选/基线区间上界 ≤1.05；绝对预算和资源限制独立报告。首组 30 对，区间明确失败不刷样；不确定只加独立 100 对确认组并单列初组。缺项、超时（10 s）、错误、越权、漏操作或重复提交阻断整线，不以幸存样本、工作量或绘制代理替代。模拟器后段排队不足以支持更换渲染器或编译选型。

**归因与入口。** 先确认安装包、测试包、实际编译状态、后台负载与执行分支。桌面新开（无附加参数、无恢复状态）与旧任务恢复、空库与非空库分列。优先按用户产物形态隔离首次类校验、编译、收缩和可调试性；不能把调试包与发布形态之差算成代码收益。说明消除的成本、用户少等的时间、如何排除同包波动和首用成本转移。固定矩阵不替代 Yamibo 持续滚动与刷新中滚动、混排连续翻页和 ESJ 已备、在途、未命中连续切章；逐项核对真实落点和副作用。

Android 正式应用使用 R8 优化非调试构建，保留 JNI 入口与按名称构造的异常；调试和 online 维持可诊断形态。安装验证使用完整应用而非裁剪的试验宿主。收缩策略不替代同形态验收、功能回归或实体设备检查。

**候选验收预算，非实测值。** 正式比较分位数时，先冻结对照与输入，再交替跑 baseline/candidate，每个核心场景每臂至少 30 次；P50、P95、样本数、失败数与字节一起报，接近边界或分布抖动时增加样本并报告范围。章间连续性再跑有长短章和图文混合的固定阅读序列；记录未命中/跳章，不只挑成功预取。

| 使用场景（起止均按用户动作） | 建议目标（优网、Standard） | 防止“假快”的观测 |
|---|---|---|
| 冷打开：点目标 → 正确的章节首段实际呈现；分别测直接进 Reader 与经 Detail 的各次动作 | 常规文本章单次打开 P95 ≤1.5 s；若源站本身超过预算，分列服务等待与客户端净开销，不宣称达标 | 单列首页首卡、首屏封面、详情可操作、目录可选、正文首帧；不含用户停留时间，不把旧正文或可点击空壳当目标。 |
| 冷进程、已读本地章：点击 → 可读 | P95 ≤300 ms；离线同输入正文零物理网络请求 | 进程重入和断网读同一书章及定位；前台新鲜目录检查独立计数，不得成为正文依赖。 |
| 连续切章：上一章最后动作 → **新章**可读 | 已预取完成 P95 ≤100 ms；常规连续阅读 ≥95% 切换在 200 ms 内，无整屏空白 | 同报未预取/在途组，统计同目标物理请求数、预取命中率和过期未用字节；跨页论坛在需要多次请求时单列，不压成普通单章。 |
| 后台更新/下载与前台同源竞争；首屏含图 | 与无竞争相比，前台 P95 多等 ≤100 ms 为目标；已缓存首屏图 P95 ≤300 ms（从卡片挂载计） | 分离排队、字节、解码、帧；冷图按体量单列。预取浪费字节目标 ≤投机字节的 20%，不以增加 429/错误、流量或内存峰值换达标。 |

`SourceReadTrace` / `EventListener` 已覆盖的阶段不重复埋点。补齐同一操作的 **用户输入 → 本地读取 → 排队 → DNS/连接/TLS（可无）→ 首字节/正文 → QuickJS/DTO → 布局 → 正确目标绘制**；并发子操作取关键路径，不相加嵌套时长。记录请求数、缓存层/命中与 304、在途接手/取消、线上传输字节、内存/磁盘峰值及慢帧；以 Perfetto/FrameTimeline（支持的设备）或 API 29 可用的帧/绘制见证交叉检查。仅使用有界本地调试标量，不记录 URL 查询、正文、Cookie、账号或阅读历史，不引入服务端遥测。超时、取消、源站异常分桶也计成功率，不能靠丢弃慢样本改善 P95。

**M3：分页与 Detail 目录本机对照（B01/B02/B03）。** 对照取本切片前的同一工作树：`0e4114191392ea88f53dc3a1b3b3401f6e661a81` 的相关源码加已存在的 Reader 完整段／表格单元复用；不能把以前 N0/N6 的网络 P95 当成本次 UI baseline。以下为同输入的**源码工作量**，不是实测时长或原生缓存 miss 数：

| 已有确定性夹具 | 改前 → 改后 | 终点见证 |
|---|---|---|
| `ReaderRichContentInstrumentedTest#pagedAndDualInitialRubyMountReportsActualTargetPagePrecision`，40 层同一 base 注音，一次实际发生拆分的准备 | 相同宽度下，固定 `漢` 单行探针从 43–44 次 `TextMeasurer.measure` 调用（含每层拆分及 base 的重复探针）降至 2–3 次（每种精确样式一次）；真实正文、注音及样式／范围不同的切片仍原生测量。 | 必须看到命中的注音页及正确列；双页保留左列图、目标 block/精度一致、零初始进度写。 |
| `BookDetailInstrumentedTest#directoryCountsUseAdmittedUnitsAndPreserveReadingAndRowTargets`，首个 case 880 条标准模式目录，未进入缓存选择 | 首次目录构建为未使用的可选 ID 做 880 次阶段查询、再遍历 880 个中间行构建 set → 0；已开启选择时仍检查当前可见条目，但单次遍历，无中间列表。E-ink 复用相同投影，不再在每次 toolbar 子组合中重新筛选。 | 标题及展开卷计数为 880 页，点击实际行／继续阅读返回完整正确的 target；后续 case 包括 authored fragment。`#cacheSelectionTogglesChaptersWithoutOpeningReaderAndOnlyCancelsWhileWorking` 核对可见范围批选、跨筛选保留的选择及真实章节 ID。 |

运行映射由既有 `:reader:ui:connectedDebugAndroidTest`（`org.tsuyomi.reader.ui.ReaderRichContentInstrumentedTest`）及 `:feature:book:connectedDebugAndroidTest`（`org.tsuyomi.feature.book.BookDetailInstrumentedTest`）各自承接，采用 `-Pandroid.testInstrumentationRunnerArguments.class=<全限定类名>#<方法名>` 精确选定上述方法。对获准的同一 API 29 测量设备，在两臂的相同执行块加同名 `android.os.Trace`（baseline 仅加 trace，不移植优化）：`Tsuyomi.Reader.prepareRuby`、`Tsuyomi.Reader.paginate`、`Tsuyomi.Detail.chapterRows`、`Tsuyomi.Detail.cacheSelectable`；在 Perfetto/System Trace 启用实际测试目标进程的 app traces 及 `gfx/view/sched`，把 paged 与 dual 各自按相同 case 顺序比较。普通目录 candidate 没有 `cacheSelectable` slice 是预期的跳过，不是测量失败。保留原始 trace/测试结果、APK 身份及相同设备／字体／视口／输入／进程热度，按上文交替采样，分开报 UI 主线程阶段次数／时长、失败和目标帧。语义显示与挂载是正确内容的见证，不等于第一张呈现帧；无法把绘制关联到已见证的正确内容时，该项保持未知。**本切片未执行 Android；运行时 trace、正确内容首帧与 P50/P95 均待验证。**

## 六、实施顺序、交付与回退

| 步骤 / 前置 | 改动 owner 与交付物 | 进入下一步或停止的判据 |
|---|---|---|
| **N0 基线与责任归因**，从 checkpoint 开始 | `app` 路由、`core/network`、Reader 的调试观测；用第五节同一旅程得到冷/热/竞争 waterfall、请求/体量与可读时刻。用障碍控制在途竞态，区别已完成缓存与真正接手。先回答最慢阶段及去掉一次等待能省多少。 | 无法定位的耗时写为 unknown；不据此换协议。基线已有目标内的场景只做无回退对照。不重复历史修复。 |
| **N1 优先解决本地重开**，依赖 N0 | N1a：先比较普通 raw miss 与迁移后规范直查、一次读详情的双语义投影；显式下载用字节校验替代不必要的重复解码。N1b：普通缓存优先续读与显式离线分开，正文与 Reader 目录分别发布。N1c：仅当本地 waterfall 指向它们，才改配额索引、章节资源清单、Room/QuickJS 或分页。同步修订 [SOURCES](../architecture/SOURCES.md)、[READER](../architecture/READER.md) 和受影响 UI 契约。 | 迁移后同类 miss 不读无关正文；用 `FileHostNetworkCacheTest` / `QuotaFileStoreTest` 的多实例、满额、取消及重启场景验证；下载后续写入驱逐早期图片时不能报完成。正文先于被阻塞的非必需目录可读，目录返回能更新实际 Reader。存储与显示切片可独立回退；新索引可删后重建，不删正文、进度或旧数据。 |
| **N2 前台接手预取**，依赖 N0，按普通章 → forum 接入 | `SourceRouteScopedOwners`、`ForumReaderRouteOwner` / `ForumReaderController`；按第四节的稳定窗口预取，支持飞行中同目标接手。拖动/跳章、弱网/计费/省流、后台及不适用 profile 停止投机，显式阅读不受限。 | 请求在屏障处时点下一章只产生一次底层获取；转读别章/切账号时不发布晚结果、不污染进度。若固定门槛即可达标，不引入读速模型。可独立回退到只消费已完成预取。 |
| **N3 将优先级放到真正的瓶颈处**，依赖 N0、与 N2 联调 | `HostNetworkGateway` / SDK、媒体调度与 `UpdateCoordinator`/下载消费者。可见正文/用户指令优先，下一章与首屏图按截止时间，未展示图、自动更新在后；后台批次在章节/请求之间让出，不中断已发送的写事务。对照第三节 B/C，旧任务用有界公平性避免长期饿死。429 按 Retry-After/现有节流退让，未用新版能力的插件仍按其声明上限。 | 竞争场景前台尾延迟/拒绝率、后台最终取得进展、站点负载均符合预算才替换旧通道；无排队瓶颈则跳过并发扩张。若 C 胜出，在同一变更改协议/架构和旧锁测试；回退到 B 不改数据。 |
| **N4 收敛缓存语义和容量**，依赖 N0，N1 确定用户动作语义 | `core/network`、`app` stores、`source:extension-manager`、协议及必要的三来源 producer。先确认站点实际是否提供验证器，以及 raw 命中占比；针对可缓存 legacy 文本对照标准 HTTP Cache 与“小型 last-good + normalized”。新增格式记录表示身份/元数据；未知旧条目不可当新鲜确认，按需转入、原子写新，保留有所有者证明的离线归一化数据。配额下优先回收可重取的投机/原始数据，明确保存的内容按原产品生命周期；统计同响应双写和写放大。 | 有验证器的 200→304 不重传 body，变更 200 正确换内容、无验证器正常开书；错误/变体/换账号不串；旧 HXP/缓存重入不用清数据。若大部分来源 network-only 且此层收益小，关闭新增 raw 缓存试验而不影响 N1/N2。 |
| **N5 传输挑战者**，仅 N0–N4 后冷开仍由网络支配 | `core/network` 先对比同版 OkHttp 下的地址选择、连接复用/H2；有 H3 端点才在单一只读实验入口比较 HttpEngine/Cronet。在同证书、同网络、同正文、同缓存和连接温度下记录实际协议、包体、首连、TTFB、CPU 与失败率；API 29/无 GMS 单列。 | 只有新引擎在真实可用设备范围改善端到端 P95 **至少 15%**、没有新增坏路径且值得维护，才提替换 ADR/版本锁/校验/许可；否则删除试验。若新栈全面胜出，允许替换而非永久双栈。 |
| **N6 原路径验收与清理**，只集成胜出的切片 | 用相同输入复跑第五节，逐来源看正文/首页/论坛，再看回退、升级和离线；记录新旧 APK/HXP、条件、正反例、未验证范围。删除落选实验、旧通道与已被替代的约束/测试；更新相应架构、变更日志。 | 同时报用户可读时刻、请求与耗费，不用编译或 HTTP 200 替代体验。若正确性退化，先撤受影响策略，不撤此前独立通过的切片。 |

**实施与数据迁移边界。** N1/N2 不依赖换库、协议发布或新插件。N3/N4 如变更 wire：先定宿主/生产者共享语义和最小版本，补协议 fixture/parity，再接 Android 及扩展；固定不可变扩展 commit 与 HXP 摘要，旧插件路径有明确行为，不用“工作树大概相同”验收。新 raw 格式独立命名、有配额、惰性写；回退先停用新读写与调度，再撤生产者对新能力的依赖，保留旧格式可读及用户下载/进度/收藏。不用删除用户数据回退，也不永久维护两套策略。依赖升级必须同步 lock、校验及许可。WebView 保留给其实际需要的用户交互，不用后台验证、转移账号凭据或重放写请求来做性能优化。

**按层取证，而不是跑全套代替验收：** 传输/调度复用 `HostNetworkGatewayPolicyTest`、`PinnedHttpsNativeSingleHandoffTest`、`FileHostNetworkCacheTest`，用可控延迟/304/429/断连；Reader 复用 `SourceRouteScopedOwnersInstrumentedTest`、`NormalizedSourceReplayInstrumentedTest`、`ForumReaderControllerTest`，观察在途切章的物理计数与正确目标绘制；媒体沿用 `HostCoverLoaderInstrumentedTest` 与首屏不滚动重入。UI 原路径取 Home 首屏、Search→Detail→Reader、Library 续读、连续翻章/论坛跨页及更新下载占用同源，比较同一书 ID/锚点。协议变化才加 protocol parity、扩展 fixture 与安装组合。确定性场景证明机制；工作设备原数据证明集成；人对阅读连续性的评价单列。按 [质量门](../process/QUALITY_GATES.md) 选择实际执行范围，串行 LOW 构建，不动冻结人审设备。

**对照实验细节。** N0 在双方共用的输入脚本里固定每次翻章的相对时刻、阅读停顿、跳转位置，以及后台更新/下载的到达时刻与负载。N2 接手的目标若仍在队列中，提升原任务优先级，不另排一次前台任务。N3 将已发送独占事务的剩余服务时间与调度器本可避免的等待分别报告；两者都计入读者总等待。
