# 条漫竖屏分镜阅读

## 设计说明

保留 Webtoon 的 `LazyColumn` 连续长图布局，不把超长条漫图放入翻页器，也不把整张长图缩到屏幕高度。开启分镜后，现有 `PageAnalyzer` 提供的垂直 bands 用作相机目标；阅读器按目标格中心滚动列表，并用现有 `ReaderZoomFrame` 的视口变换同步缓慢平移、缩放到格内。下一格位置仍以 `ReaderAnchor.pageOffset` 保存，继续沿用阅读器已有的章节/页进度存取，不增加另一套进度状态。未检测到有效分格或单格过长时，按屏高切成有重叠的阅读段，保证上下文不断档。

## 参考项目

- [Mangaka/Kurenai：Animated Chapters](https://github.com/fleurdeur/Mangaka/blob/main/docs/ANIMATED_CHAPTERS.md)，GPL-3.0。参考其低分辨率 gutters、阅读顺序与导演镜头的思路；本实现未复制其代码，使用 Lume 自带 `PageAnalysis` / `PageAnalyzer` 和本项目的 Compose 相机。
- [Leaf Reader](https://github.com/bclark/leaf-reader)。查阅其 panel camera、fallback 和纯逻辑测试的架构说明；未复制代码或加入检测依赖。

出处说明也写在 `ReaderWebtoonPanels.kt` 与 `ReaderScreen.kt` 的实现注释中。

## 修改文件

- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderScreen.kt`：把逐格导航接到 Webtoon 长列表；焦点位置恢复、滚动/列表相机定位、页面间前进与后退。
- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderPage.kt`：相机目标的缓动缩放和平移、竖向滑动手势、变换裁切。
- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderWebtoonPanels.kt`：垂直格排序、检测区域过长时切片、屏高兜底段、由保存进度映射回分镜的纯逻辑。
- `feature/comics/src/test/java/com/lume/app/ui/screens/ReaderWebtoonPanelsTest.kt`：格排序、兜底覆盖/重叠、长格切片和进度映射测试。
- `feature/comics/src/main/java/com/lume/app/ui/screens/ReaderSettingsSheet.kt`：在 Webtoon 设置内呈现已有的“引导式分镜阅读”开关；翻页模式继续使用同一设置，不改其原有导航逻辑。
- `core/common/src/main/res/values/strings.xml`、`core/common/src/main/res/values-zh-rCN/strings.xml`：同步更新操作提示。
- `.github/workflows/zh-build.yml`：在 manga APK 构建之前运行 comics JVM 单元测试。

## 操作方式

1. 在阅读器设置中选用“条漫（Webtoon）”模式，再开启“引导式分镜阅读”。关闭此开关即可退出分镜，回到普通连续滚动。
2. 点按当前画面前进一格；向上滑动前进、向下滑动后退。启用“音量键翻页”后，音量减前进、音量加后退。
3. 镜头以约 850 ms 的缓动平移/缩放到当前格。控制栏隐藏时，点按屏幕顶部约 16% 区域可显示控制栏，再进设置关闭分镜。E-ink 模式下关闭镜头动画。
4. 当前页与格中心沿用阅读器的章节/页锚点保存；重新打开章节时映射回包含该进度的格附近。

## 兜底策略

- `PageAnalyzer` 没有返回多个有用 bands（分析失败、没有 gutters 或整页一格）时，按可见屏高的约 84% 产生连续分段，相邻段重叠约 12%。
- 检测出的单个超屏高 band 也会被切成带重叠的屏高段；普通检测格仍按从上到下排序。
- 图像比例尚未缓存时使用分析器结果或已测量的页面高度；单页分析最多等待 2.5 秒，失败/超时后该页直接使用屏高兜底，不会反复等待；无法取得比例时至少保留一屏的安全目标。

## 已知限制

- 自研检测器基于灰度和 gutters，不理解语义；无边框、满版、气泡越框、复杂拼贴可能被视作一个大格，之后使用屏高切段而非真正的画格边界。
- 垂直分镜按从上到下排序；并排内容落在相同高度时按左到右作为稳定次序，不做文字方向/语义识别。
- 在网络图片无法读取且比例也未知时，兜底以屏幕高度为估算基准；图片真正加载后页面仍按阅读器现有尺寸回报更新。
- 当前分镜模式以逐格导航为主，会暂时禁用列表自由拖动、自动滚动和双击缩放；退出开关即可立即恢复普通滚动、自动滚动及原有双击缩放行为。

## 验证与交付

- 分镜逻辑单测：`./gradlew --no-configuration-cache :feature:comics:testDebugUnitTest`，GitHub Actions 通过。
- 翻译资源校验：`python3 ../tools/verify_resources.py`，通过（英文与简体中文资源名集合和格式占位符一致）。
- 分支：`zh-cn`，推送 commit：`cf591fe22febcfcbfe452ce888bed4c77d78cc87`。
- Actions：[`zh-build` 成功运行 49315308670](https://github.com/jiangnian-3/lume/actions/runs/49315308670)，该运行对应上述 commit；包含 comics 单测及 `:app:assembleMangaRelease`。
- CI 构建产物下载后，本地用现有 keystore 签名并通过 zipalign / apksigner 校验；无口令写入仓库或报告。
- APK：`../lume-zh-panel.apk`，**6,765,056 bytes**，SHA-256：`d1b9d588d4e75ec741f5a846c1c03e00b10ea0ff54e6af37508f6e29ab5d1e86`。
- 包名：`com.lume.app`；版本：`1.29.0-zh`（versionCode 98）。
- 校验：`zipalign -c -P 16 -v 4` 通过；`apksigner verify --verbose --print-certs` 成功，APK Signature Scheme v2、v3 通过，单一 RSA 4096 签名者。
