# SPW Enhanced Playback（Salt Player for Windows 综合增强插件）

> 本项目由 AI 辅助生成与开发。

**SPW Enhanced Playback** 是面向 **Salt Player for Windows (SPW)** 创意工坊（Workshop）的独立增强插件，基于官方 [spw-workshop-api](https://github.com/Moriafly/spw-workshop-api)（PF4J 规范）使用 Kotlin 与 Compose Desktop 构建。插件不修改播放器本体文件，也不修改任何原始音频文件。

---

## 核心功能

四个功能模块均支持单独开关与参数配置，底栏增强之间共享同一条原生布局安全接管链：

### 1. 播放进度记忆
- 按设定间隔自动持久化当前播放位置（避免每秒写盘），并在切歌、暂停、关闭播放器时及时保存。
- 下次启动播放器识别到曲目一致、文件有效且满足最小恢复位置时，自动恢复至上次进度。
- 歌曲已播放完毕或剩余时间不足 5 秒时，按配置从头开始播放。

### 2. 歌曲名称自动滚动
- 100% 保留 Salt Player 底栏原版字体、字号、字重、颜色与间距，仅在曲名超出显示区域时平滑横向循环滚动。
- 支持整数配置的滚动速度与首尾停顿时间，正反向匀速平稳过渡；切歌自动重置状态，关闭后立即恢复原生显示。
- 同步支持底栏歌手名称：开启增强迷你歌词后，歌曲信息行中的歌手名称（包括无译文时的歌曲信息回退行）在超出可用宽度时独立横向循环滚动，未超出时保持静态。
- 关闭增强迷你歌词后，在 Salt Player 1.21.0+ 原生底栏中仍保留原生歌词、时间与布局；仅当原生第二行显示歌手且名称超出宽度时，由插件提供独立横向滚动。
- 歌曲标题与歌手名称分别维护滚动进度与重置状态，歌手文本变化或切歌时互不干扰。

### 3. 迷你歌词模式
- 将底栏曲名区域切换为实时歌词显示（支持逐字/逐行歌词，超宽自动滚动），非悬停时隐藏播放控制按钮并铺满底栏宽度展示歌词。
- 支持 6 种内置歌词换句与切歌过渡动画（无动画、淡入淡出、垂直滚动、平滑滑动、缩放淡入、逐字显示）及多档动画时长，支持设置变更即时预览。
- 支持独立「逐字高亮同步」开关：当歌词包含真实逐字时间戳时，跟随播放进度平滑高亮（兼容暂停、恢复与拖动进度条）；普通 LRC 歌词自动降级显示。
- 支持自定义底部信息显示模式（仅歌名 / 歌名 - 歌手 / 歌手 - 歌名 / 不显示），单语歌词更新时底部歌名与歌手保持稳定不闪烁；歌曲信息行中的长歌手名称可独立横向滚动。
- 统一双行显示规则：**第一行优先显示原文，第二行优先显示翻译（有翻译且开启时）；无翻译且允许显示音译时显示罗马音，否则按设定显示底部歌曲信息**；仅有翻译时安全回退显示翻译，无歌词时回退显示歌曲与歌手。
- 鼠标移入底栏平滑恢复原歌曲信息与原生播放控制按钮，移出后平滑回到迷你歌词模式，专辑封面缩略图始终保持原样。
- 从全屏播放页返回底栏时自动复位悬停态并恢复迷你歌词，无需移动鼠标触发。

### 4. 进度条歌词时间戳预览（Seekbar Lyric Preview）
- 鼠标悬停在底栏播放器的原生进度条上时，浮层实时显示指针所指的目标时间及对应歌词；无需点击或拖动即可提前查看该位置的演唱内容。
- 目标时间、进度条边界、Hover 与拖动/Seek 均由宿主原生 `MiniTimeSeekbar` 计算和处理；插件只读消费目标毫秒时间，不重写进度条、不自行推算定位、不因预览改变播放进度或播放状态。
- 复用当前歌曲已经解析完成的完整歌词时间轴，按 `start <= target < next.start` 二分定位；起点之前或最后一句尾奏结束后显示“暂无歌词”，不崩溃、不显示相邻歌曲的旧歌词。
- 原文、翻译、罗马音来自解析器已建立的同行关联，预览不使用数组下标猜测；开启对应显示开关时可按原文 → 翻译 → 罗马音顺序显示三种内容，翻译和罗马音可独立隐藏。
- 所有音译与罗马音显示由统一策略控制：本插件的「显示罗马音」与 AMLL into SPW 的「显示音译」总开关共同生效，任一关闭时，预览与增强迷你歌词都会隐藏 AMLL 生成注音、歌词自带罗马音/中文谐音/空耳等辅助音译，只保留原文、翻译和逐字高亮；重新打开后立即恢复，无需重新应用歌词或重启。
- 搭配 AMLL into SPW `1.4.4` 时会依据其当前「显示音译」和「日语注音方式」决定最终显示：总开关开启且允许罗马音时展示 AMLL 已生成注音或已准备文档保留的罗马音，否则回退 SPW-Lyrics 原始轨道；总开关关闭或日语方式为不显示/振假名时，日语行隐藏整行罗马音。AMLL 主界面的振假名例外仍由其自身保留，本插件不伪造或删除振假名；AMLL 当前不提供自动机器翻译，翻译仍来自歌词上游内容。
- 重新应用歌词或切歌后跟随新的 AMLL 文档刷新，旧注音不串入新歌词；AMLL 不可用、尚未刷新或结构不匹配时回退 SPW-Lyrics 原始时间轴与角色。修改总开关只更新显示策略，不清空歌词缓存，也不删除 AMLL 已生成数据。
- 原文存在真实逐字/词片时间戳且“逐字高亮同步”开启时，以主题强调色轻量标记当前词片；普通 LRC、翻译和罗马音不生成虚假的逐字时间。
- 浮层基于 Salt 主题色绘制不透明渐变卡片，配 18 dp 圆角、细描边与柔和阴影；时间独立成徽标，原文加粗，翻译与罗马音采用不同字重、颜色与斜体层级，并用主题强调色短分隔线区分。出现时淡入并轻微上移缩放，内容仅在句、词或辅助轨变化时交叉淡化，不让毫秒跳动触发持续动画。卡片限制宽度、按内容动态高度并自动换行/省略，自动避让窗口边缘；关闭“进度条歌词预览”后立即恢复宿主原生时间提示。
- 当前实机适配 Salt Player `1.21.0.0` 已确认的底栏进度条结构；未识别到宿主目标时只降级预览并保留原生进度条及既有功能。
- 本功能定位底栏（迷你胶囊）顶部原生 `MiniTimeSeekbar` 的时间预览；大屏主进度条已由 AMLL into SPW 提供预览交互，本插件不重复实现，也不修改 AMLL。

---

## 与 SPW-Lyrics 及其他插件的兼容性

本插件采用**严格只读式歌词消费架构**：

- 不注册歌词搜索源，不覆盖 `onBeforeLoadLyrics` / `onAfterLoadLyrics`，不干扰任何歌词插件的搜索、匹配、逐字加载、偏移校正与缓存。
- **原生兼容 [SPW-Lyrics](https://github.com/GaBoron/SPW-Lyrics)**：通过公开的同 JVM JMX v1 契约（`dev.gaboron.spw:type=Lyrics,version=1`）只读读取当前已选中的 TTML / SPL 歌词与 `offsetMs`（仅应用一次偏移）。
- **SPW-Lyrics 角色优先**：TTML 的 `ttm:role="x-roman"` / `x-translation` 与 SPL 显式槽位继续用于保留逐字与时间结构；当 JMX 同时提供结构化行类型时，以 `translation` / `romanization` 字段一对一校正辅助轨归属，不通过字段内容或语言猜测角色。
- **可选只读兼容 AMLL into SPW `1.4.4`**：只读投影 AMLL 当前文档的已生成注音、自带/对齐罗马音、已完成的翻译/罗马音分类以及当前渲染使用的 `romanization`、`japaneseRubyMode` 显示策略；对宿主合并副文本使用 AMLL 的显式角色分类校正显示归属，不按内容猜测。不调用其生成算法，也不写入 AMLL 的文件、配置或交互状态。该适配针对已实机验证的 `1.4.4` 内部结构；AMLL 未启用、升级改变结构或读取失败时自动退回 SPW-Lyrics 原始时间轴并限频告警。
- 当未安装 `SPW-Lyrics` 或其交还宿主本地歌词时，无缝消费 Salt Player 官方 `PlaybackExtensionPoint` 歌词回调。
- 仅作用于底栏组件，与全屏歌词、歌词管理、封面匹配等社区插件互不冲突；关闭功能或停用插件后自动注销全部 Hook。

### 推荐搭配插件

以下社区插件均为独立开源项目，与本插件无代码依赖，推荐一同使用以获得更完整的桌面播放体验：

- **[AMLL into SPW](https://github.com/GaBoron/AMLL-into-SPW)**：为 Salt Player 提供 Apple Music 风格的动态全屏歌词与播放界面。
- **[SPW-Lyrics](https://github.com/GaBoron/SPW-Lyrics)**：提供多来源逐字歌词、翻译与音译自动匹配，与本插件底栏迷你歌词无缝衔接。

更多社区插件可访问 **[Salt Player 插件专题页（salt-player-plugins）](https://github.com/topics/salt-player-plugins)** 或查看 **[Salt Player 创意工坊官方文档](https://saltplayer.com/workshop/)**。

---

## 安装与使用

### 运行前提
- **系统**：Windows 10 / Windows 11 (x64)
- **宿主**：Salt Player for Windows `1.21.0`（已适配新版原生迷你歌词布局，并保留 `1.20.x` 结构兼容路径；支持 Microsoft Store 与 Steam 渠道）

### 安装步骤
1. 前往 [GitHub Releases](https://github.com/KylinZhangQAQ/SaltPlayerEnhancedControls/releases) 页面下载最新版本的 `.spmod` 安装包（或自行本地构建）。
2. 打开 **Salt Player for Windows**，进入 **设置 → 创意工坊 → 模组管理**。
3. 点击 **本地导入**，选择下载的 `.spmod` 插件包并启用。
4. 按提示授予以下权限：
   - **读取曲库信息（`library-read`）**：用于播放进度记忆的歌曲识别与元数据读取（只读，不修改音频文件）。
   - **类变换（`class-transform`）**：用于底栏歌曲名称滚动与迷你歌词模式（若不授予，播放进度记忆仍可独立运行）。
5. 初次启用并授权后建议重启一次 Salt Player 确保全部功能生效。

### 配置说明
在模组列表中点击本插件的 **设置** 按钮，可分别调整四个分组：
- **播放进度记忆**：启用开关、自动保存、保存间隔（秒）、恢复上次位置、最小恢复位置（秒）、播完从头开始
- **歌曲名称自动滚动**：启用开关、滚动速度（dp/秒）、开头/末尾停顿时间（毫秒）、仅超出时滚动
- **迷你歌词模式**：启用开关、进度条歌词预览开关、显示翻译、显示罗马音、逐字高亮同步、底部信息显示模式、歌词切换动画、动画时长（毫秒）、歌词滚动速度（dp/秒）、开头/末尾停顿时间（毫秒）、鼠标悬停恢复原始底栏、无歌词时显示方式
- **日志与诊断**：日志级别（`DEBUG` / `INFO` / `WARN` / `ERROR`）

---

## 日志与数据位置

运行配置、播放进度记录与日志均保存在 Salt Player 官方分配的插件数据目录下（无硬编码路径）：

- **Microsoft Store（MSIX）版**：
  `%LOCALAPPDATA%\Packages\Sakawish.SaltPlayerforWindows_q65q631pyh094\LocalCache\Roaming\Salt Player for Windows\workshop\data\com.spw.enhancedplayback\`
- **Steam 版**：
  `%APPDATA%\Salt Player for Windows\workshop\data\com.spw.enhancedplayback\`

目录内包含 `config.json`、`playback_memory.json` 及 `logs/enhanced-playback.log`（2MB 自动轮转，路径已哈希脱敏）。从早期版本升级时会自动迁移旧数据目录并清理旧目录。

---

## 本地构建

构建环境要求：**JDK 25+**（支持使用 JDK 26 以 `--release 25` 编译）与 Gradle 9+。

```powershell
gradle clean test build --no-daemon
```

构建完成后，最终插件包位于 `build/libs/spw-enhanced-playback-<版本号>.spmod`。

---

## 更新日志与许可证

- 开源仓库：[KylinZhangQAQ/SaltPlayerEnhancedControls](https://github.com/KylinZhangQAQ/SaltPlayerEnhancedControls)
- 面向用户的版本更新记录见 [CHANGELOG.md](CHANGELOG.md)。
- 版本递增、更新日志边界与发布前检查流程见 [RELEASING.md](RELEASING.md)。
- 本项目基于 [Apache License 2.0](LICENSE) 开源。
