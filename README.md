# SPW Enhanced Playback（Salt Player for Windows 综合增强插件）

> 本项目由 AI 辅助生成与开发。

**SPW Enhanced Playback** 是面向 **Salt Player for Windows (SPW)** 创意工坊（Workshop）的独立增强插件，基于官方 [spw-workshop-api](https://github.com/Moriafly/spw-workshop-api)（PF4J 规范）使用 Kotlin 与 Compose Desktop 构建。插件不修改播放器本体文件，也不修改任何原始音频文件。

---

## 核心功能

三个功能模块完全独立，均支持单独开关与参数配置：

### 1. 播放进度记忆
- 按设定间隔自动持久化当前播放位置（避免每秒写盘），并在切歌、暂停、关闭播放器时及时保存。
- 下次启动播放器识别到曲目一致、文件有效且满足最小恢复位置时，自动恢复至上次进度。
- 歌曲已播放完毕或剩余时间不足 5 秒时，按配置从头开始播放。

### 2. 歌曲名称自动滚动
- 100% 保留 Salt Player 底栏原版字体、字号、字重、颜色与间距，仅在曲名超出显示区域时平滑横向循环滚动。
- 支持整数配置的滚动速度与首尾停顿时间，正反向匀速平稳过渡；切歌自动重置状态，关闭后立即恢复原生显示。

### 3. 迷你歌词模式
- 将底栏曲名区域切换为实时歌词显示（支持逐字/逐行歌词，超宽自动滚动），非悬停时隐藏播放控制按钮并铺满底栏宽度展示歌词。
- 支持 6 种内置歌词换句与切歌过渡动画（无动画、淡入淡出、垂直滚动、平滑滑动、缩放淡入、逐字显示）及多档动画时长，支持设置变更即时预览。
- 支持独立「逐字高亮同步」开关：当歌词包含真实逐字时间戳时，跟随播放进度平滑高亮（兼容暂停、恢复与拖动进度条）；普通 LRC 歌词自动降级显示。
- 支持自定义底部信息显示模式（仅歌名 / 歌名 - 歌手 / 歌手 - 歌名 / 不显示），单语歌词更新时底部歌名与歌手保持稳定不闪烁。
- 统一双行显示规则：**第一行优先显示原文，第二行显示翻译（有翻译且开启时）或按设定显示底部歌曲信息**；仅有翻译时安全回退显示翻译，无歌词时回退显示歌曲与歌手。
- 鼠标移入底栏平滑恢复原歌曲信息与原生播放控制按钮，移出后平滑回到迷你歌词模式，专辑封面缩略图始终保持原样。
- 从全屏播放页返回底栏时自动复位悬停态并恢复迷你歌词，无需移动鼠标触发。

---

## 与 SPW-Lyrics 及其他插件的兼容性

本插件采用**严格只读式歌词消费架构**：

- 不注册歌词搜索源，不覆盖 `onBeforeLoadLyrics` / `onAfterLoadLyrics`，不干扰任何歌词插件的搜索、匹配、逐字加载、偏移校正与缓存。
- **原生兼容 [SPW-Lyrics](https://github.com/GaBoron/SPW-Lyrics)**：通过公开的同 JVM JMX v1 契约（`dev.gaboron.spw:type=Lyrics,version=1`）只读读取当前已选中的 TTML / SPL 歌词与 `offsetMs`（仅应用一次偏移）。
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
- **迷你歌词模式**：启用开关、显示翻译、显示音译、逐字高亮同步、底部信息显示模式、歌词切换动画、动画时长（毫秒）、歌词滚动速度（dp/秒）、开头/末尾停顿时间（毫秒）、鼠标悬停恢复原始底栏、无歌词时显示方式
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
- 本项目基于 [Apache License 2.0](LICENSE) 开源。
