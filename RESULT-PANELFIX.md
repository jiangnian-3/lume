# Lume 条漫逐格修复（Panel Fix）

## 结论

这次问题不是“镜头动画没有调用”，而是条漫阅读器把**页式分格结果丢掉了**：`PageAnalyzer` 已经同时计算了页式 panels 和条漫 bands，但 Webtoon 分镜入口只取 `layout.bands`。页式多格图于是被压成“按整页宽度的横带”推进；横带高度接近一屏时，镜头缩放约等于 1，用户看到的就是普通滚动，且会停在图间留白。

本修复保留两种输入：

- 页式多格图：使用 `panelsLeftToRight`，按行聚类（上到下、同行左到右）逐格推进。
- 长条/单列图：使用 `bands`，继续按全宽横带推进；超长单格才走屏高兜底。

相机现在以当前格的矩形计算 containment scale，最小放大倍率为 1、上限 4.5，留约 6% 的边缘呼吸空间；已有 850 ms 平滑相机动画继续生效。空白 gutter 不再单独成为目标。

## 根因与真实包子页证据

### 原来的数据流

`core/data/.../PageAnalyzer.kt` 的 `compute()` 同时生成：

- `PageAnalysis.panels(grid, PanelOrder.LeftToRight)` → `panelsLeftToRight`
- `PageAnalysis.panels(grid, PanelOrder.Vertical)` → `bands`

但原来的 `WebtoonReader.panelsFor()` 调用是：

```kotlin
webtoonPanelSequence(layout?.bands.orEmpty(), pageHeight, viewportHeight)
```

所以页式图即使识别出左右并排的格，也只剩“整行横带”。这正好解释了真机现象：一屏同时看到多个格、按屏高重复、黑/白 gutter 被镜头停留。

### 实测样本

样本取自 `baozi-work/baozi-page-3.png`（原图 1200×1906），测试资源是同一页缩小到 400×635 的 `core/model/src/test/resources/fixtures/baozi-page-3.png`，SHA-256：

```text
aa36c80c7d38178cb3384a04ec0c9a31dea72cf46c7bc94a3a6519eb69ef10218
```

用现有 `PageAnalysis` 的同一套灰度、背景、gutter、面积阈值跑页式检测，打印出的 5 个 panel 矩形（归一化坐标，`left,top,right,bottom`）是：

```text
0: (0.0375, 0.0362, 0.6025, 0.4331)
1: (0.6100, 0.0362, 0.9550, 0.4331)
2: (0.0375, 0.4488, 0.9550, 0.6016)
3: (0.0375, 0.6173, 0.9550, 0.7811)
4: (0.0375, 0.7969, 0.9550, 0.9480)
```

`PanelOrder.Vertical` 对同一页给出 4 条横带：顶部左右两个格所在的同一行，以及下面三个全宽横格。也就是说，原检测器不是只返回一个整页兜底；**实际根因是 reader 选错了 `bands` 字段**。

这份真实页样本现在由 `PageAnalysisTest` 直接读入并断言：5 个 zoom panel（顶部左右两格分别保留），组成 4 个视觉行；前两格同行左格先，下面 3 格各占一行，坐标大致正确。Webtoon reader 会按 5 个矩形逐个推进，而不是把顶部左右两格合并；`PanelOrder.Vertical` 对同一页仍由 model 测试断言为 4 条横带。测试样本不是只测手工构造的矩形。

## 现成方案调研与取舍

已在落代码前搜索并保存候选资料到 `baozi-work/candidates/`；没有直接把不兼容的 Python、GPL/AGPL 代码或模型塞进 Lume。

| 候选 | 方案 / 许可 | Android/Kotlin/离线评估 | 取舍 |
| --- | --- | --- | --- |
| Lume `PageAnalysis` / `PageAnalyzer` | 自有 Kotlin；无模型、无新依赖 | 已在 app 内；灰度 gutter + 递归 XY cut；对本次有清晰白边的包子页有效，长条 bands 也已有 | 直接修 reader 选用已有 panels；最小风险、无需引入模型 |
| [Kumiko](https://github.com/njean42/kumiko) | Python/OpenCV；AGPL-3.0 | contour、Sobel/LSD、panel split 很完整，但不是 Android/Kotlin 库；引入会带 AGPL 和 OpenCV 体积/移植成本 | 只作为算法对照，不搬代码；Lume 现有 gutter 检测已覆盖本样本 |
| [Chika](https://github.com/batunii/chika) | MPL-2.0 Kotlin Multiplatform；TFLite YOLO panel/text 模型 | Android 离线可行，已有 ordering/planner/camera；模型约几 MB，但模型训练数据/权利和第三方运行时需要完整 notice，且主要面向 Manga109，不能假设对包子 manhwa 更好 | 不引入模型；借鉴“检测→排序→规划→相机”的架构检查，Lume 当前问题可由已有检测结果解决 |
| [Leaf Reader](https://github.com/bclark/leaf-reader) | MPL-2.0 fork；GutterRefiner、planner、TFLite | Kotlin/Android 方向最接近；但其当前 panel detector 模型在第三方 notice 中是 AGPL，且需要额外模型/runtime；gutter refiner 适合 ML 框二次切分，不是本项目最小补丁 | 不复制代码/模型；用其 containment camera 和 gutter/refinement 思路做评估，继续使用 Lume 自有实现 |
| [Yomihon](https://github.com/yomihon/yomihon) | Apache-2.0 app；实验性 LiteRT/TFLite panel reader | Android 离线，模型单独放 asset；模型归属和 attribution 仍需随包处理，且该功能是 experimental | 不引入；可作为未来 ML fallback 参考 |
| [Mangaka/Kurenai](https://github.com/fleurdeur/Mangaka) | GPL-3.0；Animated Chapters 的 Kotlin gutter detector/director | 行/列 gutter 检测和导演镜头与需求相似，但该实现服务于动画/旁白 pipeline，GPL 不适合直接搬入本 Apache-2.0 fork | 不复制；保留原有注释中的“思路参考”标注 |
| [Manga-Panel-Extractor](https://github.com/adenzu/Manga-Panel-Extractor) | MIT；Python，classical + YOLOv5 | classical 算法可参考，AI 依赖模型；README 明确对 manhwa/webtoon 不保证 | 不搬；Python/OpenCV 不是本地 Android 最小路径 |
| [comics-panel](https://github.com/pakkio/comics-panel) | classical contour/watershed/projection；Python | 无模型但依赖 Python/OpenCV；策略丰富，包含 projection fallback | 不搬；Lume 需要纯 Kotlin/JVM/Android 逻辑 |
| [DeepPanelAndroid](https://github.com/pedrovgs/DeepPanelAndroid) | Apache-2.0 Android/TensorFlow Lite ML | 能离线，但依赖训练模型，非 gutter 检测；模型对不同彩色 manhwa 页的泛化不能由 README 保证 | 不引入模型；本次真实页已有确定性正确检测 |
| `ComicPanelSegmentation` / `AnComicsViewer` | MIT；Python OpenCV/Hough 或 adaptive threshold/contour | 可作为复杂边框/投影思路，但都不是可直接链接的 Kotlin Android 模块 | 不搬，避免新增 OpenCV 和维护面 |

本次实际采用的是“现成的 Lume detector + 现成的 row/column gutter 思路”，不是重新造一个 ML detector。候选源代码快照和搜索结果留在 workspace 供后续比较；本提交没有复制候选项目代码。

## 改动

- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderWebtoonPanels.kt`
  - `orderedWebtoonPanels()` 对 reduced-image 检测的轻微 top 偏差做行聚类，再按行内 left 排序。
  - `preferredWebtoonPanels()`：有真实并排行时选页式 panels；没有并排行时保留全宽 bands，避免长条误切成列。
  - 单个非整页检测结果不再无条件退回屏高切片。
  - 空 panel 结果、或仅有一个全页/超屏高检测结果时，才使用屏高兜底；fallback 仍是 84% 视口高度、相邻段 12% overlap。单个已检出的局部格高于 84% 屏高时，也会只在该格矩形内重叠切片。
  - `guidedPanelScale()` 按 panel 宽高计算放大和居中所需 scale。
- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderScreen.kt`
  - Webtoon 分镜从 `layout.bands` 改为根据页式 panel/长条 band 选择 `preferredWebtoonPanels()`。
  - 镜头目标改用 `guidedPanelScale()`；平滑移动、按格导航、进度保存链路保持不变。
- `core/model/src/test/java/com/lume/app/domain/page/PageAnalysisTest.kt`
  - 增加真实包子页 fixture 的 5 格 / 4 横带 / 坐标和顺序断言。
- `core/model/src/test/resources/fixtures/baozi-page-3.png`
  - 真实包子页的缩小测试样本。
- `feature/comics/src/test/java/com/lume/app/ui/screens/ReaderWebtoonPanelsTest.kt`
  - 页式左右格优先、长条不退化、单个局部 panel、单个超屏 panel 的重叠兜底、相机 scale、真实包子页 4 行/5 个顺序 zoom stops、fallback overlap 和进度映射测试。

## 操作与已知限制

- 开启 Webtoon 的引导式分镜后，点按/滑动继续按格前进；格子矩形会被居中并放大到尽量占满屏幕，已有动画在非 e-ink 模式下约 850 ms。
- 页式检测依赖清晰 gutter/边框。斜切格、无边框满版拼贴、气泡跨越整个 gutter、复杂重叠 panel 仍可能被识别为一个大区域；此时会安全地按屏高分段，不会凭空制造格子。
- 一格一图的长条页面不会被按列切割；整页超出视口时 fallback 保持约 12% 重叠，避免边界丢字，但它不是语义级 panel detector。
- 阅读方向本次按需求固定为先上后下、同行左到右；现有翻页模式的原有方向逻辑不改。
- 本地 Gradle daemon/Java IPC 在当前工作区已知反复失败，本轮按指令停止本地构建，以下以 GitHub Actions 为准。

## 验证与交付

- 分支：`zh-cn`
- CI 命令：`./gradlew --no-configuration-cache :core:model:test :core:data:testDebugUnitTest :feature:comics:testDebugUnitTest`
- CI 构建命令：`./gradlew --no-configuration-cache :app:assembleMangaRelease`
- Actions 第一次验证：run 49659298833 失败于 `realBaoziPageVerticalBandsKeepFourStoryRows` 的行数断言。根因是测试把视觉“4 行”误当成相机“4 个 stop”；实际正确体验是 4 行共 5 格（顶部同行两格分开推进），不能把这两格合并。修订测试改为同时断言四个 row tiers 和 5 个 zoom stops，再继续跑后续 CI。
- Actions 最终验证：[`zh-build` 成功运行 49666169270](https://github.com/jiangnian-3/lume/actions/runs/49666169270)，对应实现 commit `0d184a949cb453108b7bd79c72a439b1a3decb62`；三组单测和 `:app:assembleMangaRelease` 均成功，manga artifact 已上传。
- 签名 APK：`../lume-zh-panelfix.apk`，**6,785,607 bytes**，SHA-256：`a580cbae9f4bbf826889647a97aeb147eb4e9598fa90b2ac82820d54589c6e20`。
- APK 验证：`zipalign -c -P 16 -v 4` 通过；`apksigner verify --verbose --print-certs` 通过，APK Signature Scheme v2/v3 均为 true；证书 SHA-256：`5e350e02cdad96de98b0ffff8e941ea0210ad1bfa73a029f5d9282c9df2a79d1`，与既有 release key 一致。
- 手机传输：已通过 SSH/Cloudflare 隧道复制到 `/sdcard/Download/lume-zh-panelfix.apk`。手机端 `wc -c` = **6,785,607**，`sha256sum` = `a580cbae9f4bbf826889647a97aeb147eb4e9598fa90b2ac82820d54589c6e20`，与本地完全一致。
