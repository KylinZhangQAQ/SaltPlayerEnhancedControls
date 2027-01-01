package com.spw.enhancedplayback.compat

import java.lang.classfile.ClassFile
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * 宿主底栏（MiniPlayer）Hook 目标描述符。
 * 所有类名均使用点分格式（如 com.xuncorp.voxzen.ui.player.mini.xxx），供 HookRegistrar 直接使用。
 * 同时兼容 SPW 1.20.x（Collapse/Expand 结构）与 SPW 1.21.x+（MiniPlayerTrackInfo + 原生内联迷你歌词结构）。
 */
data class MiniPlayerTargets(
    val miniPlayerClass: String,
    val coverItemClass: String,
    val collapseMethod: String? = null,
    val expandMethod: String? = null,
    val trackInfoMethod: String? = null,
    val controlClass: String,
    val controlMethod: String,
    val menuWrapperClass: String?,
    val menuWrapperMethod: String?,
    val hoverStateClass: String?,
    val hoverSetterMethod: String?,
    val timeHoverOwnerClass: String? = null,
    val timeHoverMethod: String? = null,
    val timeHoverModelClass: String? = null
)

/**
 * 基于 JVM 25 Class-File API 对宿主 com/xuncorp/voxzen/ui/player/mini/ 包进行结构扫描，
 * 定位底栏各 Composable 与悬停状态方法，避免硬编码混淆后的 Unicode 标识符。
 */
object HostMiniPlayerScanner {
    private const val MINI_PACKAGE_PREFIX = "com/xuncorp/voxzen/ui/player/mini/"
    private const val ANCHOR_CLASS_NAME = "com.xuncorp.voxzen.ui.player.mini.MiniPlayerLayoutScope"
    private const val ANIMATED_VISIBILITY_OWNER = "androidx/compose/animation/AnimatedVisibilityKt"
    private val TIME_HOVER_DESCRIPTOR =
        Regex("""^\(L(com/xuncorp/voxzen/ui/player/mini/[^;]+);Landroidx/compose/runtime/Composer;I\)V$""")
    private const val ANIMATED_VISIBILITY_ROW_DESC =
        "(Landroidx/compose/foundation/layout/RowScope;ZLandroidx/compose/ui/Modifier;" +
            "Landroidx/compose/animation/EnterTransition;Landroidx/compose/animation/ExitTransition;" +
            "Ljava/lang/String;Lkotlin/jvm/functions/Function3;Landroidx/compose/runtime/Composer;II)V"

    fun resolveHostArchivePath(): Path? {
        return try {
            val anchor = Class.forName(ANCHOR_CLASS_NAME, false, Thread.currentThread().contextClassLoader)
            val uri = anchor.protectionDomain?.codeSource?.location?.toURI() ?: return null
            val path = Path.of(uri)
            if (Files.isRegularFile(path)) path else null
        } catch (_: Throwable) {
            null
        }
    }

    fun scanArchive(archivePath: Path): MiniPlayerTargets? {
        if (!Files.isRegularFile(archivePath)) return null

        var miniPlayerInternal: String? = null
        var coverItemInternal: String? = null
        var coverItemHasAnimatedVisibility = false
        var collapseMethod: String? = null
        var expandMethod: String? = null
        var trackInfoMethod: String? = null
        var controlInternal: String? = null
        var controlMethod: String? = null
        var menuInternal: String? = null
        var timeHoverOwnerInternal: String? = null
        var timeHoverMethodName: String? = null
        var timeHoverModelInternal: String? = null

        val invokesByOwner = mutableMapOf<String, MutableList<Triple<String, String, String>>>()
        val wrapperCandidates = mutableListOf<Triple<String, String, String>>() // owner, method, targetOwner
        val hoverCandidates = mutableSetOf<String>()

        ZipFile(archivePath.toFile()).use { zip ->
            val cf = ClassFile.of()
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                val name = entry.name
                if (!name.startsWith(MINI_PACKAGE_PREFIX) || !name.endsWith(".class")) continue
                val bytes = zip.getInputStream(entry).readAllBytes()
                val model = cf.parse(bytes)
                val owner = model.thisClass().asInternalName()

                // 候选悬停状态 ViewModel：仅含 1 个 MutableState 字段 + (Z)V setter 与 ()Z getter
                if (model.fields().size == 1 &&
                    model.fields()[0].fieldType().stringValue() == "Landroidx/compose/runtime/MutableState;"
                ) {
                    val hasBoolSetter = model.methods().any { it.methodType().stringValue() == "(Z)V" }
                    val hasBoolGetter = model.methods().any { it.methodType().stringValue() == "()Z" }
                    if (hasBoolSetter && hasBoolGetter) {
                        hoverCandidates.add(owner)
                    }
                }

                val ownerInvokes = invokesByOwner.getOrPut(owner) { mutableListOf() }

                for (method in model.methods()) {
                    val mName = method.methodName().stringValue()
                    val mDesc = method.methodType().stringValue()
                    val code = method.code().orElse(null) ?: continue

                    var hasMiniPlayerMarker = false
                    var hasMiniControlMarker = false
                    var hasMiniMenuMarker = false
                    var hasCoverItemMarker = false
                    var hasCollapseMarker = false
                    var hasExpandMarker = false
                    var hasTrackInfoMarker = false
                    var hasTimeHoverMarker = false
                    var callsRowAnimatedVisibility = false
                    val calledMiniTargets = mutableListOf<Triple<String, String, String>>()

                    for (el in code) {
                        when (el) {
                            is ConstantInstruction -> {
                                val rawVal: Any? = el.constantValue()
                                val v = rawVal as? String ?: continue
                                if (v.contains("MiniPlayer (MiniPlayerContent.kt")) hasMiniPlayerMarker = true
                                if (v.contains("MiniPlayerControl (MiniPlayerControl.kt")) hasMiniControlMarker = true
                                if (v.contains("MiniPlayerMenu (MiniPlayerMenu.kt")) hasMiniMenuMarker = true
                                if (v.contains("MiniPlayerCoverItem (MiniPlayerCoverItem.kt")) hasCoverItemMarker = true
                                if (v.contains("Collapse (MiniPlayerCoverItem.kt")) hasCollapseMarker = true
                                if (v.contains("Expand (MiniPlayerCoverItem.kt")) hasExpandMarker = true
                                if (v.contains("MiniPlayerTrackInfo (MiniPlayerCoverItem.kt")) hasTrackInfoMarker = true
                                if (v.contains("MiniTimeHoverPopup (MiniTime.kt")) hasTimeHoverMarker = true
                            }
                            is InvokeInstruction -> {
                                val targetOwner = el.owner().asInternalName()
                                val targetName = el.name().stringValue()
                                val targetDesc = el.type().stringValue()
                                if (targetOwner == ANIMATED_VISIBILITY_OWNER &&
                                    targetName == "AnimatedVisibility" &&
                                    targetDesc == ANIMATED_VISIBILITY_ROW_DESC
                                ) {
                                    callsRowAnimatedVisibility = true
                                }
                                if (targetOwner.startsWith(MINI_PACKAGE_PREFIX)) {
                                    calledMiniTargets.add(Triple(targetOwner, targetName, targetDesc))
                                }
                            }
                            else -> Unit
                        }
                    }

                    if (calledMiniTargets.isNotEmpty()) {
                        ownerInvokes.addAll(calledMiniTargets)
                    }

                    if (hasMiniPlayerMarker) {
                        miniPlayerInternal = owner
                    }
                    if (hasMiniControlMarker && mDesc == "(Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;II)V") {
                        controlInternal = owner
                        controlMethod = mName
                    }
                    if (hasMiniMenuMarker) {
                        menuInternal = owner
                    }
                    // 兼容 SPW 1.20.x 与 1.21.x+：直接通过主入口 MiniPlayerCoverItem 定位底栏封面与文字容器类，
                    // 不再强依赖 1.21.0 已重构移除的旧 Collapse 方法签名
                    if (hasCoverItemMarker) {
                        coverItemInternal = owner
                        if (callsRowAnimatedVisibility) {
                            coverItemHasAnimatedVisibility = true
                        }
                    }
                    if (hasCollapseMarker && mDesc == "(Lcom/xuncorp/pisces/PiscesMediaItem;ZLandroidx/compose/runtime/Composer;I)V") {
                        if (coverItemInternal == null) coverItemInternal = owner
                        collapseMethod = mName
                    }
                    if (hasExpandMarker && mDesc == "(Lcom/xuncorp/pisces/PiscesMediaItem;Landroidx/compose/runtime/Composer;I)V") {
                        expandMethod = mName
                    }
                    if (hasTrackInfoMarker) {
                        if (coverItemInternal == null) coverItemInternal = owner
                        trackInfoMethod = mName
                    }
                    // SPW 1.21.0：原生进度条悬停模型只通过唯一的 MiniTimeHoverPopup(model, Composer, changed)
                    // 向 UI 暴露目标毫秒时间与锚点。只记录该无默认参数的调用目标，供预览替换原生时间提示。
                    if (hasTimeHoverMarker) {
                        TIME_HOVER_DESCRIPTOR.matchEntire(mDesc)?.let { match ->
                            timeHoverOwnerInternal = owner
                            timeHoverMethodName = mName
                            timeHoverModelInternal = match.groupValues[1]
                        }
                    }

                    if (mDesc == "(Lkotlin/jvm/functions/Function0;Landroidx/compose/ui/Modifier;Landroidx/compose/runtime/Composer;II)V") {
                        for ((tOwner, _, _) in calledMiniTargets) {
                            wrapperCandidates.add(Triple(owner, mName, tOwner))
                        }
                    }
                }
            }
        }

        val mp = miniPlayerInternal ?: return null
        val cover = coverItemInternal ?: return null
        val ctrl = controlInternal ?: return null
        val ctrlMethod = controlMethod ?: return null
        // 至少需确认封面项含 RowScope.AnimatedVisibility 挂载点，或匹配到旧版 Collapse/新版 TrackInfo 结构
        if (!coverItemHasAnimatedVisibility && collapseMethod == null && trackInfoMethod == null) {
            return null
        }

        // 与 Zip 条目遍历顺序无关：统一在全包扫描完成后解析 MiniPlayer 调用的悬停状态 setter：(Z)V
        var hoverClass: String? = null
        var hoverMethod: String? = null
        val mpInvokes = invokesByOwner[mp].orEmpty()
        for ((tOwner, tName, tDesc) in mpInvokes) {
            if (tDesc == "(Z)V" && tOwner in hoverCandidates) {
                hoverClass = tOwner
                hoverMethod = tName
                break
            }
        }

        // 查找包装 MiniPlayerMenu 的 2 参数 Composable（供迷你歌词模式下隐藏右侧菜单释放宽度）
        var menuWrapperClass: String? = null
        var menuWrapperMethod: String? = null
        if (menuInternal != null) {
            val match = wrapperCandidates.firstOrNull { (_, _, targetOwner) -> targetOwner == menuInternal }
            if (match != null) {
                menuWrapperClass = match.first
                menuWrapperMethod = match.second
            }
        }

        return MiniPlayerTargets(
            miniPlayerClass = mp.replace('/', '.'),
            coverItemClass = cover.replace('/', '.'),
            collapseMethod = collapseMethod,
            expandMethod = expandMethod,
            trackInfoMethod = trackInfoMethod,
            controlClass = ctrl.replace('/', '.'),
            controlMethod = ctrlMethod,
            menuWrapperClass = menuWrapperClass?.replace('/', '.'),
            menuWrapperMethod = menuWrapperMethod,
            hoverStateClass = hoverClass?.replace('/', '.'),
            hoverSetterMethod = hoverMethod,
            timeHoverOwnerClass = timeHoverOwnerInternal?.replace('/', '.'),
            timeHoverMethod = timeHoverMethodName,
            timeHoverModelClass = timeHoverModelInternal?.replace('/', '.')
        )
    }
}
