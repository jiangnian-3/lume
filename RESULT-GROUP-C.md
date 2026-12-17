# Group C — 地址/更新安全与 Generic 强化

状态：**未完成验收，不能合并/交付为已完成**。本记录截至 2026-12-18；没有运行本地 Gradle。共享工作树已在 `zh-cn` 集成提交 `d15aba990634d925a5b0b2ea4e8d616cea30f141` 并推送 `fork/zh-cn`；GitHub Actions `zh-build` run `50117356168` 正在运行，尚无结论/截图/APK。该集成提交也包含 A/B/镜头的共享变更；验收仍按全流程执行。

## 交付范围与当前实现

### 签名地址配置与 APK 更新元数据

- `SourceHosts` 对 `hosts.json` 的原始 UTF-8 bytes 验签后才解析；签名是严格 JSON envelope `{keyId, signature}`，用 Tink Ed25519 verifier 和 APK release certificate 分离的 metadata 公钥。缓存把 payload+envelope 放在同一文件，由同目录临时文件、fsync 与原子替换更新。
- 地址文件带 `configVersion`、`issuedAt`、`expiresAt`。高水位版本和 payload digest 配对持久化；拒绝回滚、同版本不同内容、过期/未来时间和超限输入。地址覆盖在到期时不再参与 `SourceRegistry.activeHosts`；进程内到期 timer 重建 source 回到 APK 内置地址，并清已过期缓存，不清高水位。
- `hosts.json` 为 412 bytes，SHA-256 `53c7feb4df31abbf0d2abf163d38b6205bd6fefb17df0d20a834fa76f2df6e66`；当前 key id `lume-metadata-2026-12-18`。`tools/verify_hosts_signature.py`、OpenSSL 和 Android instrumentation test fixture 对当前文件/签名做校验。instrumentation test 尚未在 Emulator 上运行。
- `AppUpdater` 对 app 与 Translate 清单都要求签名 envelope、期望 package/tag/version/flavor/repository release path、正 versionCode、APK 文件名、精确 size 和 SHA-256；只在满足已安装 versionCode 单调性后下载，并保留 Android 安装器确认。未签名或旧格式发布不会提供升级。
- Release workflows 现在仅生成 manifest 与已签 APK，在 draft release/Actions artifact 中暂存，不接触 metadata 私钥、不公开发布。`tools/finalize_signed_release.sh` 在本地检查 APK/manifest 一致、由独立离线 Ed25519 key 签名并上传 metadata 后才发布 draft。**本次没有实际 APK，因此没有生产 manifest、也没有实际 release 发布/客户端取回证据。**
- 元数据签名私钥不在仓库或 GitHub Actions，保存在工作区内的 gitignored 本地目录，权限 0600；不把私钥值、路径或内容写进公开产物。
- 热更新地址目前尝试 fork raw、同一 GitHub 仓库的 jsDelivr 副本及配置的 pack index origin。后两 URL 不是独立托管/独立故障域；没有授权配置 Gitee 等独立镜像，也没有中国移动/家宽可达性数据，故不能声称镜像容灾已完成。

### GenericSourceEngine

- 声明式 generic schema 支持精确 HTTPS host-scoped headers、image headers、公共固定 token、GET/POST form/flat JSON body，及最多 8 条受限 RE2/J image URL 替换规则；未加入 JS/脚本执行。
- `GenericSourceEngine` 构造时对**实际 manifest**重新验证 base URL 和 legacy headers，修正旧 stored packs 只用 synthetic `source.invalid` 检查的问题；正式 pack 必须 HTTPS。HTTP 只留在 internal loopback 单测构造器，实际 App 仍受 cleartext guard 限制。
- Coil 和 `DownloadStore` 共用 `ImageReferers.requestHeadersForImage()` 组装下载图片头；固定 token/header 只来自配置的精确 HTTPS image host。请求上的 scoped tag 在离开原 HTTPS host 或改为 cleartext 时剥除 Referer 与配置头。
- Baozi 示例 `docs/packs/generic/baozi-html.json` 和内置 `baozi-generic-live.json` 使用公开站点 `https://www.twbzmg.com`、页面/CDN Referer 及 bzcdn→static-tw image host rewrite。独立只读探针在 `/home/hatch/workspace/lume-zh/work/generic-live-probe/` 保存 classify、latest、search 的响应；本轮 curl 实测三个路径均 HTTP 200。之前静态页面/首图探针也成功，但这不是 App 中搜索→详情→章节→图片渲染的验收。
- 新增 `ci/test-generic-source.sh`，通过 UI 选择 bundled generic source、打开真实站作品、验证封面和 reader 图像，并保存 PNG/UI XML/logcat。脚本尚未在模拟器运行，未检查截图。
- CopyManga 与 WNACG 不适合当前 generic schema 的完整路径：CopyManga 需要 API 分组/复合章节身份、`words` 阅读顺序和 source-specific 分页；WNACG 需要从 `fast_img_host`/`imglist` 等提取图片，且常规页面缺真实 chapters 的契约。继续沿用 A/B 的原生 Kotlin adapters，不能声称由 generic 配置完整替代。

## 当前验证结果

本轮实际运行并通过：

- `git diff --check`
- `python3 -m unittest discover -s tools -p 'test_*.py'`：**3 tests passed**（manifest generator 使用假 APK fixtures）
- `python3 tools/verify_hosts_signature.py`：精确 bytes/envelope/keyId/freshness 与 Android test fixture 相同且签名验证成功
- `python3 -m py_compile tools/*.py`
- `bash -n` generic UI smoke 与签名/发布脚本
- PyYAML 解析 Release、Translate Release、zh-build workflow，并对所有嵌入的 `run` shell 执行 `bash -n`
- 用非发布临时 manifest 执行离线 signer；脚本自验 + 独立 OpenSSL Ed25519 验证成功

尚未运行/取得：任何 Gradle/Kotlin 编译或 JVM 单测、Android connected instrumentation、release R8、真实 update 下载/安装、Emulator real-site reader screenshot、**已完成的** GitHub Actions CI 结论、实际 APK 和手机 Download 回读。Actions run `50117356168` 正在运行；按约束不在本机运行 Gradle；构建应由 `fork/zh-cn` Actions 完成。

## 已处理的独立审查问题

2026-12-18 只读复核确认了 generic 图片下载头/token 缺失、persisted generic schema 验证 synthetic base URL、HTTP 文档与 App cleartext policy 不一致、运行中 host override 到期、metadata 私钥仍被 GitHub Actions 使用等问题。当前源码已分别加入图片下载共同 header builder、实际 manifest validation、HTTPS-only（loopback test seam）、到期时自动重建、离线独立 Ed25519 key/draft release finalizer。相关 Kotlin 尚未编译；这属于源码修复，不是通过验收。

## 未完成门禁 / 下一步

1. 集成 A/B/相机共享变更后，推送 `fork/zh-cn`。跑 Gradle/Kotlin unit tests、`:feature:novel:testDebugUnitTest`、API 33 Android instrumentation、reader 和 generic real-site emulator smoke；修复 CI 失败后再推。
2. 下载并亲自检查 CI 的 catalogue/details/reader PNG、UI hierarchy、logcat；至少要确认 generic reader 真正显示页面图而不是封面/占位图。CI 日志/截图本身尚无。
3. API 26+ Tink verifier / R8 runtime instrumentation、redirect 后 headers 绝不外泄、DownloadStore 图片 token 端到端、expiry 后内存中 source 回退仍需 CI/Android 证据。
4. 独立 hosts 镜像与中国网络可达性未建立；若没有授权托管来源，要在交付报告中保留为已知部署限制，不得把 raw+jsDelivr 说成独立容灾。
5. 获得实际已签 manga APK 后，按主会话安排同签名 APK 到手机 Download，回读字节数和 SHA-256；不远程安装。条漫相机最终效果仍待 Zachary 真机直接验收。

**结论：** Group C 的关键代码/工具已形成一套可审查的实现草案，并通过静态/Python 签名生成检查；CI 已启动但未完成，Kotlin、Emulator、production release/镜像与手机证据缺失，**不得标记完成**。
