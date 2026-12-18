# Lume Phase 3 — 工作记录

更新时间：2026-12-18 04:59 UTC。状态：**未完成**。`zh-cn` 与 `fork/zh-cn` 已推送 Phase 3 代码提交 `ca04dad415198a8a552ca43a9632819312421b2c` 及 Pica selected-line follow-up `16aa0ec94fa60b4d4916e985d5a82526e3d89202`；之后有报告-only commits。当前 Actions 没有这两个代码 SHA 的 run，手动 dispatch 仍返回 HTTP 422 `Actions has been disabled for this repository`。本轮完成的只有静态/离线检查；没有 Kotlin/Gradle 构建、模拟器出图、新 APK、手机回读或真机验收。Build-only workflow 已提交但 runner 未执行。此前 APK 与当前代码不同，不能作为本轮交付。保持未完成状态。

## 当前续跑状态（2026-12-18 04:59 UTC）

- `ca04dad` / `16aa0ec`：JM/Pica/CopyManga/WNACG catalogue sections；JM 的空封面字段回退到 SDK 生成 URL；WNACG detail 请求限时和规范域检查；Sources 页长按开线路面板、根地址无凭据测速、选线写入后重建实际 source route，单击行进入该源目录；Pica SDK 使用清单里的 API line hosts 并将保存线路放到 JUKOMU configuration 优先位；`zh-build` 删除 JVM/断言 gate，只做 host-signature check 与 release assemble/upload。
- Pica 使用 pinned JUKOMU SDK 的 `TimeOption.DAY1/DAY7/DAY30` leaderboard 与 `getRandomAlbums()`；清单持有四个 SDK API hosts，选中的线路通过 `PicaConfiguration.domains(...)` 注入。JM sections 接 SDK random, serialization 和 categories sort；CopyManga sections 10 个；WNACG sections 9 个。各路由/响应需由 CI/live 实测确认。
- Lines probe 是无 cookies/headers 的 HTTPS root status 响应检测：最多 6 hosts/source、3 并发、3 秒；它不证明目录、登录或挑战通过。保存的线路用于 JM `lineHost` 或其他引擎实际请求 URL，不只是 radio state。单击源行现在直接导航到 Browse。静态代码尚未编译，故不算实现验收。
- 实测：`python3 -m unittest discover -s ci -p 'test_*.py' -v` 9 passed；`python3 tools/verify_hosts_signature.py` 通过，payload 412 bytes、SHA-256 `53c7feb4df31abbf0d2abf163d38b6205bd6fefb17df0d20a834fa76f2df6e66`；全部 source JSON、EN/ZH XML 解析、翻译键完整；`git diff --check` 通过。Jm/Pica 新 tests 与 Copy/WNACG Kotlin tests 未运行。
- GitHub：push 成功、fork 读取到当前代码 SHA；`GET .../actions/runs?head_sha=ca04dad...` 与 `...16aa0ec...` 均空。`gh workflow run zh-build.yml --repo jiangnian-3/lume --ref zh-cn` → 422 Actions disabled。API read-only 显示 `workflow state=active` 与 repo actions `enabled=true`，状态矛盾未解；不再空推/盲改权限。未有当前 commit 的 APK artifact。
- 看过全部 10 张原真机 camera 截图（存档 contact sheets：`work/phase3-realdevice-review/camera-01-05.jpg`、`camera-06-10.jpg`），确认过度局部/对白和边界裁切及近似连续帧；看过 source errors contact sheet，JM 初始化错误与 WNACG detail spinner 均可见。它们是问题证据，不是新构建或修复验收。没有新模拟器图和 Zachary 的 phone feedback。
- 最新可证手机交付仍是旧 commit `8b534d3` APK：`8,187,299 bytes`，SHA-256 `d6fa0407286e31f45aa23b3d3d7d12be282bc5f929433974d378dafd0d6e55cd`，`/sdcard/Download/lume/Lume-Phase3-50170468460-manga-release.apk`。它没有 `ca04dad` 或 `16aa0ec` 的改动；本轮未覆盖、未安装、未远程启动。
- **下一门**：解决/获得获准的 remote build runner，构建并修 compile errors，再运行 emulator smoke / four-source flow / Pica secure-login path / Generic real site / updater tests；对新 APK 做生产证书与 zipalign 核验、推入 `/sdcard/Download/lume/` 并回读精确字节/hash。然后等 Zachary 真机测 camera。`RESULT-GROUP-C.md` 的并发 diff 仍未触碰。

历史阶段记录如下，按记录时点理解；若与上述 04:59 状态冲突，以当前续跑状态为准。

历史状态快照，记录于 2026-12-18 04:06 CST。状态：**未完成**。当前 `zh-cn`/`fork/zh-cn` HEAD 为 `516af4034f23ffc91479706cf9a6e097df564fc2`。最新 CI run `50138191734` 的 Kotlin/JVM tests、Manga release 构建、临时 CI 签名及 Android instrumentation 均通过，但 API 33 UI smoke 在进入阅读器前失败；根因已从日志、失败截图及公开页面结构定位到 Generic HTML 引擎把 Baozi `amp-list` 中的 AMP Mustache 模板卡片（`{{comic_id}}`、`{{name}}`）当作真实条目解析，随后对模板封面 URL 构造 `URI` 时抛 `Illegal character in path`，目录只显示 Retry。已在未提交的 `GenericSourceEngine.kt` 中过滤双大括号模板 ID/标题，并让无效可选封面/图片不再中断整页；回归测试补入模板卡片及坏封面场景。该修复尚未推送、未获 CI 验证。此前 run 的已构建 APK 仅为未签名发布产物/临时 CI 签名测试副本，不是最终同证书交付物。四源真实 App 流程、Pica 登录、Generic/Baozi 实际出图、更新回滚/篡改负测、正式签名 APK 与手机 Download 回读仍未验收；镜头体验还须 Zachary 真机测试。不得宣称 Phase 3 完成。

## 历史续跑与 CI 实证（2026-12-18 04:06 CST）

- 当前 `fork/zh-cn` HEAD：`516af40`（完整 SHA `516af4034f23ffc91479706cf9a6e097df564fc2`），工作树另有未提交的 `RESULT-PHASE3.md`、`GenericSourceEngine.kt` 与 `GenericSourceEngineTest.kt` 修改。
- Run `50138191734`（head `516af40`）：source schema/comics JVM tests、Manga release APK、临时 CI-only 签名、以及 Android instrumentation tests 都通过；后续 `ci/test-apk.sh` 在 `OPEN_BAOZI_POPULAR_AND_CAPTURE_COVER` 阶段失败，读者/引导镜头和 Generic reader 阶段未运行。失败 screenshot `work/ci/run-50138191734-artifacts/apk-autotest-evidence/evidence/states/baozi-popular-cover.png` 已亲自检查：目录显示 Retry 和 `Illegal character in path at index 36: https://static-tw.baozimh.com/cover/{comic_id}.jpg?...`，不是镜头截图，也不是实际读者图。完整失败日志保存在 `work/ci/run-50138191734-failed.log`。
- 根因：新鲜的公开 Baozi listing HTML 中，真实 SSR 卡片后包含 `amp-list` 的 `<template type="amp-mustache">`，模板属性里有 `/comic/{{comic_id}}`、标题 `{{name}}` 和 `/cover/{{comic_id}}.jpg`。Native `BaoziParsing` 已过滤 unresolved `{{...}}` href/图片；Generic HTML listing 过去没有模板过滤，导致其 URI 解析异常中断列表。仅靠调整 Selector/图片域名并不能解决 ID 与标题也是模板值的问题。
- 修复已在本地工作树实现并加 `GenericSourceEngineTest.genericHtmlFlowUsesConfiguredRulesForListingDetailsChaptersAndPages` 回归样例：JSON/HTML listings 会跳过 unresolved double-brace ID/title；异常/未解析可选 cover 不再中断 listing；pages 中坏 URL 会被跳过，空页仍会报明确错误。更新前备份在 `backups/phase3-generic-template-pre-20261218-0358/`，报告更新前副本在 `backups/phase3-report-pre-run501381-20261218-0406/`。目前只跑了 `git diff --check`，没有在本机运行 Gradle；新 Kotlin 测试与修复要由下一次 CI 验证。
- Run `50138191734` artifact 中未签名 release APK 为 **8,132,212 bytes**，SHA-256 `e0aee2840af145698041589da7a3be12715effd6c9e66b90d4583185cfbd0cd8`；临时 CI 签名副本为 **8,183,203 bytes**、SHA-256 `558e01e844b17423b69410bc624c5f1d60c250bc696733f1f215ec6286402907`。后者证书为 ephemeral CI-only key，仅用于安装冒烟；两个文件都不是手机交付物。正常 push 的 opt-in real-source 检查跳过，四源 live workflow 尚需单独调度。


## 本轮新增的真实公开源探针（2026-12-17 15:04 UTC）

隐私审查后用无 cookie、无账号的只读请求验证了 CopyManga、WNACG 和 Baozi 页面；原始 HTML/JSON、图片及 WNACG 临时 `verify` 图片 URL 已删除，仅保留去敏后的结构计数、文件摘要和限制说明于 `work/phase3-live-probes/probe-summary.json`。

- CopyManga：搜索 API 应用码 200（1 条、总数 4203）；详情 1 个分组；章节 8/8；阅读响应 31 张图片与 31 个 `words` 排序项；首张图片下载 231,346 字节且魔数可识别。均为公开 API/图片 fetch，不是 App reader 验收。
- WNACG：列表找到 40 个图库链接，详情 HTTP 请求成功；一个已知有效图集的静态 `imglist` 有 172 张编号页图，末尾还带站点收藏推广图片，首张实际图片下载 1,216,888 字节、魔数可识别。已在 `WnacgParsing.pages` 按精确推广图路径过滤该尾项，并加 parser 回归用例；还修复 `WnacgEngine.kt` 中多出的 `{`。新增后的 Kotlin 测试未跑 Gradle。
- Baozi：公开章节页面请求成功，静态响应中有 106 个图片标记/250 个图片域名引用；尚未验证 Generic pack 在 Lume 中完成配置、读章和出图。
- `LiveSourcesTest` 现在最多尝试首 5 个有章节的热门标题，避免某一本空图库误判整站失败；若全无可读页仍然报 FAIL。该 Kotlin 修改尚未由 Gradle/CI 执行。
- 本轮还发现 `ImageReferers.kt` 的 fixed-token/header 合并块被重复声明（Kotlin 编译会冲突），已合并为一份。必须等 CI 证明编译，不能把静态编辑当作构建通过。

## C 组 2026-12-18 续跑状态（未验收）

最新实现、独立审查发现的问题与修复、静态检查结果及所有未完成门禁见 [`RESULT-GROUP-C.md`](RESULT-GROUP-C.md)。本轮把历史审查中“仍用 APK RSA key 签 metadata”的结论改为独立 offline Ed25519 metadata key，并重新签了 hosts fixture；又修正下载页图片请求未带 generic `imageHeaders`/fixed token、persisted pack validation base URL 不真实、HTTP 泛型源实际不通和 hosts 到期后进程内 overrides 不回退的问题。集成提交已推送 `fork`，CI run `50117356168` 正在运行；仍未得到 Kotlin/Android CI 结论、Emulator PNG、APK 或手机回读。以下旧 C 审查记录只保留作历史问题发现，不代表当前代码。

## 历史 C 组独立静态审查提示（2026-12-17 14:43 UTC；已被 12-18 续跑部分替换）

只读审查已完成，未跑 Gradle。审查确认当时签入的 `docs/packs/hosts.json.sig` 与 App 内 RSA 公钥相符、精确 payload 验签通过；updates manifest generator 在合成 APK fixture 上可重复生成同一字节。该结果不等于 APK/CI/模拟器验收。

审查还发现下列实现与原方案/构建门禁冲突，部分代码在随后被 C 组修改，故需按最新 diff 再验：

- 原 `RESULT-UPDATE-SCHEME.md` 明确建议 Tink Ed25519、签名 envelope 有 `keyId`、精确字节验签，且 metadata 私钥不放 GitHub Actions；当前活跃路径仍是 APK release certificate 的 RSA public-key pin 和纯 Base64 `.sig`，release workflow 从 GitHub Actions 取 release keystore 做 manifest 签名。原计划要求的 key ID/离线元数据密钥尚未落实；`DetachedSignature.kt` 的 Ed25519/Tink 代码原先未被调用且缺 Tink 依赖，必须选定单一方案并与原设计对齐，或在最终报告明确拒收偏差。
- 发布流程当时先将带三 flavor manifest 的 release 设为 latest，随后才上传 manga/ranobe APK，存在短暂 404 窗口；当时也没有 CI 检查 `hosts.json` 与 `.sig` 必须配对。尚未看到修复证据。
- 15:17 UTC 检视 `HostOverrides.acceptableUrl()` 时仍发现 `uri` 未声明却被使用，且 scheme/port/userinfo 等条件没有正确的 `if` 保护；这是确定的 Kotlin 编译/验证 blocker。15:20 UTC 主会话已补入 URI parse fail-closed 与显式拒绝条件，并把非 HTTPS、userinfo、非默认端口、query、fragment、`..` 路径加入 `HostOverridesTest`；`git diff --check` 通过，Kotlin/JVM 测试尚未执行，仍须 CI 确认。
- `ImageReferers.kt` 的 fixed-token/header 合并块重复声明（Kotlin 编译冲突）已由主会话合并成一份并做了文本声明计数检查；仍须 Gradle/CI。
- Hosts 镜像仍是同一 GitHub 仓库的 jsDelivr 副本，未达原方案中的独立托管镜像；地区可达性未由大陆真机验证。

C 组还在编辑 `AppHttp`、`SourceHosts`、Generic 和 CI 测试；后续改动需重新审计，不能将这份早期只读审查当成当前最终状态。

## 镜头调研结论与实施方案

### 真机现象

已逐张查看 Zachary 提供的 10 张真机图：`workspace/user/files/1000557489_8_biw5.jpg` 至 `1000557498_9_auqo.jpg`。图中出现过度局部的近景、格内对白/画面边界被裁，以及相邻步骤仍是同一幅内容但只平移很小距离。仅检查“屏幕中心正确”和“画面与视口近似填满”不足以证明镜头体验正确。

### 根因定位

当前代码与检查把“选中区域尽量填屏”当作目标，却没有把完整格可见和有意义的步间差异作为硬门槛：

- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderWebtoonPanels.kt`：`guidedPanelScale()` 可在裁切不超过 `GUIDED_PANEL_MAX_OVERSCAN = 1.12` 时走 cover，且用 `GUIDED_PANEL_FILL = 0.98` 撑屏，绝对最大缩放为 12 倍。`guidedPanelStops()` 在 panel 宽高比略超视口阈值时切成重叠窗，固定 overlap 为 18%，没有最小窗间位移；最后一个窗口被贴到尾部时可能只移动很短距离。`fallbackPanelRects()` 在区域超过视口高度的 84% 时切片，末片同样可能只比前一片偏移少量。
- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderPaged.kt`：`panelMove()` 把目标缩放设为 `max(guidedPanelScale(...), pageCover)`。即使完整 panel 的 containment scale 小于 pageCover，camera 仍可能被 pageCover 下限顶大，造成区域溢出/局部显示。
- `ci/validate_guided_geometry.py` 当前要求目标区域的最大维度占视口 94%–106%，反而奖励“几乎撑满”，没有检查目标内容完整率或自动缩放相对页面基准的上限。`ci/validate_guided_sequence.py` 只检查所有编号步骤存在且顺序正确；`ci/test-apk.sh` 只要求 PNG 哈希不相同，极小镜头变化也能通过。
- 现有 `PageAnalysis` 已提供 panels 与 bands 两种检测结果；本次优先修 framing 与 stop planning，不另引入未验证的检测模型。

### 现成项目/方法调查

| 参考 | 已核实的做法 | 对本次的用途与限制 |
|---|---|---|
| YACReader Android User Guide | panel-by-panel 居中当前格、可调边距；可在首格前/末格后显示整页；检测布局不够可靠时按整页一个 panel；另提供 full fit、fit width/height、fill screen 等独立适配模式。文档没有发布数值 zoom cap 或最小步间距。 | 采纳“整页适配是独立且合法的结果”“不确定时退回整页”“边距可调”，不照抄未公开参数。https://android.yacreader.com/user-guide |
| ComiXology Guided View 访谈 | digital editors 手工框选视窗并安排叙事顺序，手机尺寸预览后人工调整；复杂、斜格、跨格文字/动作需按叙事意图处理，不是通用自动裁切规则。 | 用作质量原则：对白与叙事完整优先；测试需逐帧看真实图，不把几何中心当体验验收。https://bookriot.com/new-ways-reading-comics/ 以及 https://freaksugar.com/interview-magic-behind-comixology/ |
| Chika | MPL-2.0 的 Android panel-by-panel reader；README 明确有 merge/divide planner：把很小的相邻格并成一个舒适视窗，对过大的格做 bubble-aware cut；README 未给通用数字 zoom cap 或最小位移值。 | 采纳“相邻微小目标合并”“只有确实太大的区域才拆，拆分需保护对白”的规划结构；不复制代码或模型。https://github.com/batunii/chika |
| Leaf Reader | README 说明它是 Chika 的友好 fork，继承同一 panel detector/camera 基础。 | 不把它计为独立算法证据；只作 Chika 架构的旁证。https://github.com/bclark/leaf-reader |
| Yomihon | README 将 panel-by-panel 标作 experimental/offline；官方 changelog 记录 0.3.1 加入该模式。公开用户文档未给最大缩放或最小移动阈值。 | 证明开源 Android 阅读器已有实验性自动逐格方向，但不提供可直接照用的数值策略。https://github.com/yomihon/yomihon 与 https://yomihon.github.io/changelogs |
| Mihon | 主仓库 feature request #3736 和关联 PR #4045 在本次检索时仍标为 Open；不能把未合并 PR 当成稳定版能力。 | 将提案/PR 当作待发展方向，不把 fork 或未合并实现当稳定对照。https://github.com/mihonapp/mihon/issues/3736 与 https://github.com/mihonapp/mihon/pull/4045 |
| Mangaka / Kurenai | `fleurdeur/Mangaka` README 明示 GPL-3.0；公开 README 未给可复用的数值 camera cap 或 stop-distance 规则。 | 只参考读者功能，不复制 GPL 代码。https://github.com/fleurdeur/Mangaka |
| Kumiko | AGPL-3.0 的 Python/OpenCV comics cutter，目标是检测面板并输出位置/JSON；项目定位不是一套手机 reader camera zoom policy。 | 仅作检测/阅读顺序对照，不将检测工具误称为镜头方案，也不引入其代码。https://github.com/njean42/kumiko |
| DynamicManga | IEEE TMM 2017 论文将 panel、人物和 speech balloons 纳入 ROI/key-window；panel window 由完整 panel 界定。论文明确：若起止 key window 的位置和尺寸相似，就直接展示起始窗口，避免视觉上突兀的短 pan/zoom。 | 直接支持“无意义小移动应删/合并”和“对白/人物参与构图”的策略；不是通用产品数值，不复制论文代码。论文：https://www.cs.cityu.edu.hk/~rynson/papers/tmm16b.pdf；出版记录：https://scholars.cityu.edu.hk/en/publications/dynamicmanga-animating-still-manga-via-camera-movement |

### 选定方案

1. **先完整适配，不再 cover 裁格。** 自动 camera 对检测到的整个格使用 contain scale，并留安全边距；zoom 以图片/页面基准限制在不超过 2.5 倍作为首轮实现目标（与现有双击 zoom 的 2.5 倍取同一尺度），放不满屏就留边，不为了 fill 切对白。Telephoto 0.19.0 文档确认 `ZoomSpec.minZoomFactor` 相对 content base scale，允许将最小倍数设到低于 1，从 API 层消除当前 page-cover 强制放大的理由。正式阈值以集成后的模拟器全帧验证为准。https://github.com/saket/telephoto/blob/0.19.0/zoomable/src/commonMain/kotlin/me/saket/telephoto/zoomable/ZoomSpec.kt
2. **语义格优先保持一格一步。** 已识别的 panel 不因“略宽于视口”自动被切成半格；整格 containment 优先。仅整页/无可靠分格时使用纵向 fallback slices；特别宽/高且必须拆分时，拆分结果需有足够覆盖与步间位移，尾部不够一个有效步就并回上一步/整格适配。
3. **设置相邻步骤的最小可感知差异。** 初始目标为相机窗口中心至少移动短边视口的 25%，或发生相当量级的缩放/内容差异；小于阈值且相邻窗口高度重叠的视图合并。终测同时使用屏幕空间几何变化和截图像素变化，不能只看文件 hash。
4. **对白保护。** panel bounding box 加安全留白；相机取景边界必须完整落在 viewport 内。模拟器实际截图由我逐帧检查，验证对白、整格边界与前后格没有被遮罩误切；不确定分格时回退显示整页/完整区域。
5. **新校验直接针对失败模式。** 保留旧的页序、完整 stop capture、非空截图检查；新增每帧自动 zoom 上限、目标格完整率、相邻帧截图差异下限。当前 `validate_guided_geometry.py` 的 0.94–1.06 fill 目标需替换为 containment 检查。最低像素差异阈值将以真机问题截图与模拟器结果一起校准，不能以“哈希有一位不同”代替体验差异。

### 为什么这条路径有望一次解决

故障点已落到实际代码：过度放大来自 cover/fill、12 倍上限和 pageCover 下限；小步来自两个切片算法尾部没有最小推进距离；旧校验明确奖励近乎撑满并允许任意不相同的帧。新方案复用现成的 PageAnalysis 检测、Compose/Telephoto 相机、CI 截图流水线，只改变自动取景目标和对照指标；YACReader 的整页 fallback、Chika 的小格合并/对白安全拆分、DynamicManga 的短移动消除分别覆盖三个已定位根因。验证要逐帧检查真实模拟器出图；仍不声称模拟器等同真机体验，成品上手机后等待 Zachary 真机测试。

## 代理工具与 roster 实测

- 子代理扩展目录：`/home/hatch/.pi/agent/extensions/pi-subagents`；`package.json` 显示 `pi-subagents` 版本 `2.9.2`。
- 实际派发工具名：`functions.Agent`（工具界面名 `Agent`），使用类型 `general-purpose`、thinking `max`。
- `Agent` 工具所列类型原样为：`general-purpose`、`Explore`、`Plan`、`builder`、`researcher`、`writer`。
- 扩展 `functions.subagent` 的当前命名 agent roster 原样为：`builder`、`researcher`、`verifier`、`writer`。`ultra` 是工作模式说法，不是 roster 中的 agent 名；本次按用户澄清使用 `general-purpose` + thinking `max`。
- 首次 `isolation: worktree` 启动得到工具错误：`Cannot run with isolation: "worktree" — not a git repo, no commits yet, or git worktree add failed.` 随即改为同一工作树 `isolation: off`，不提交/不推送，明确划分文件范围。
- A：`jm-pica-builder`，general-purpose/max，ID `47db3163-3eb3-40d`，JMComic + PicaComic。
- B：`wnacg-copy-builder`，general-purpose/max，ID `20e18d98-3e46-4d3`，WNACG + CopyManga；先评估现有 GenericSourceEngine 能否覆盖 CopyManga，不可覆盖时才落专用引擎。
- 当前代码代理为 A、B 两个；加主会话共三个并行角色，低于总并发 4 上限。子代理没有推送或本地 Gradle 的授权。

## 早期续跑状态快照（2026-12-17 22:12 CST；已由上方 23:17 CST 更新）

以下内容保留该时点的原始记录，不代表当前状态；本轮真实公开源探针、WNACG 解析修正、C 组审查和未完成门禁见上文。

- 镜头实现已修改：`guidedPanelScale` 改为 contain framing、0.94 安全留边、自动倍率上限 2.5；分页模式放开低于 base scale 的 guided 最小缩放，移除强制 page-cover；检测到的语义格不再拆成半格切片；只对整页/无检测结果使用纵向 fallback，合并相机中心移动不足视口 25% 的相邻目标；fallback 尾段也有最小推进门槛。
- 镜头校验已修改：`ci/validate_guided_geometry.py` 现在检查目标比例缩放上限、中心和完整 viewport containment，不再要求填满视口；`ci/validate_guided_sequence.py` 对连续截图采样比较中央画面，要求每对相邻截图至少 15% 采样像素发生可感知变化；`ci/test-apk.sh` 的错误口径同步更新。
- 新增 `ci/test_guided_validators.py`，9 项 Python 回归测试通过（含端到端 stop 顺序/截图变化门）；`py_compile`、`bash -n ci/test-apk.sh` 与 `git diff --check` 均通过。**尚未执行 Gradle、模拟器或真机**，故镜头真实截图判定、实际 zoom log 的兼容性和阈值校准待 CI/模拟器验证；真机仍必须由 Zachary 测试。
- 摄像头与 CI 修改前备份在 `/home/hatch/workspace/lume-zh/backups/phase3-camera-pre-20261217/`、`/home/hatch/workspace/lume-zh/backups/phase3-ci-pre-20261217/`；当前 camera/CI 实现快照另存于 `/home/hatch/workspace/lume-zh/backups/phase3-camera-post-20261217-2145/`；为 shared source wiring 补做一次按实际 diff 重建的集成前快照 `/home/hatch/workspace/lume-zh/backups/phase3-wiring-pre-integration-20261217/`；副本已按锚点校验。
- B 组已有 WNACG、CopyManga 引擎、资产、fixture 与解析测试文件；主会话已将两个 engine id、site-only 分类/显示名与 `ComicsModule` factory 接入，并新加 `ComicsModuleSourceRegistrationTest.kt` 的 factory wiring 回归测试，避免内置 JSON 找不到引擎。但 `RESULT-GROUP-B.md` 不存在，未看到完整验证报告，不能标记交付；CopyManga generic 可表达性、两源真实站流程及模拟器出图仍待核。
- A 组原生 JM/Pica 引擎与 `NativeSourceImageFetcher` 已落盘，并追加了 `RESULT-GROUP-A.md`（自报静态检查/源码 API 查证通过，但明确未跑 Gradle、CI、模拟器、真站或 Pica 登录）；A 会话刚结束。父会话正复核其 image-fetch/Reader/DownloadStore 集成与文件边界，不能把该报告误读成验收通过。Pica 凭据继续核对是否仅走加密存储且不外泄。
- C 组更新安全与 Generic 加强正在续跑。已出现 `SignedMetadataVerifier.kt`、`SourceHosts.kt`、签名元数据测试草稿和 `GenericSourceEngine.kt`/测试改动，但 `HostOverrides.kt` 当前可见的 diff 有重复 `expiresAt` 字段和缺失 `if` 的条件表达式，编译无效；此文件归 C 组当前工作范围，先让它完成/自修，再由主会话审查，不并行覆盖。签名公钥/发布密钥配置、原始字节验签、回滚/过期/原子缓存、App updates manifest 与 Generic 四项能力均未验收。
- 子代理扩展先前遇到 gateway concurrency error；按续跑要求改用已存在的独立 Pi 会话 `lume-group-a-20261217` / `lume-group-c-20261217`，分别追加续跑。已发现一次额外 A 组 Pi 启动造成同 session 重叠并停止了额外单元；当前只保留既有 A/C Pi 单元，须持续检查具体 session 文件、进程和日志，避免同 cwd 撞车。原始 session 文件未覆盖。
- 仓库仍在 `/home/hatch/workspace/lume-zh/lume-ci`，分支 `zh-cn`，最近提交 `613931f`；工作树有未提交的 Phase 3 修改。未推送 fork、未运行 Gradle/CI、未做模拟器/真实站验证、未生成/上传 APK，也未做手机 Download 字节与 SHA-256 回读。

## 仍需完成的验收门

1. 让 A/B/C 自修并分别留下报告；主会话逐项审核实现/测试和边界，不采信无日志或 fixture 之外的“真实站通过”声明。
2. 修复相机 Python validator 的真实运行问题，按 `ci/test-apk.sh` 使用的 Baozi 快照调通几何阈值、截图差异阈值，检查整格/对白/遮罩；只在真实模拟器截图出来后确认其出图质量，不把这当真机体验验收。
3. 完成四源 search→detail→chapter→image 的真实站和模拟器出图核验；检验 Pica 凭据安全路径、CopyManga cache/串行退避，禁止 EH/漫画柜。
4. 审核 hosts 签名、防回滚/同版本摘要固定/过期/缓存原子替换，完成 API 26+ verifier 负测；完成带签名的每 flavor App 更新清单、size/SHA 与允许 host 校验；若私钥/签名发布渠道没有安全配置，保持 fail-closed 并在报告中明确阻塞，不能跳过验签。
5. Generic 真实配置实测自定义安全请求头、POST、图片 host 正则替换、固定 token；确认脚本/JS 执行仍不支持。
6. 集成后推 `zh-cn` 到 fork 触发 GitHub Actions；CI 失败根据日志修复再推，不在本地运行 Gradle。
7. 依据 BRIEF 完成签名 APK、手机 `Download` 推送及回读字节数/SHA-256；不远程安装。报告准确注明还等 Zachary 对条漫镜头做真机直接验收。
8. 更新本文件与各组结果文件，列出具体 CI run、APK 字节数和 SHA、手机读回证据、未完成事项；全部验收门通过之前状态不得写成完成。
