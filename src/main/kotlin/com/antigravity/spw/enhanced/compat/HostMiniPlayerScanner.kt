package com.antigravity.spw.enhanced.compat

import java.lang.classfile.ClassFile
import java.lang.classfile.instruction.ConstantInstruction
import java.lang.classfile.instruction.InvokeInstruction
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipFile

/**
 * 宿主底栏（MiniPlayer）Hook 目标描述符。
 * 所有类名均使用点分格式（如 com.xuncorp.voxzen.ui.player.mini.xxx），供 HookRegistrar 直接使用。
 */
data class MiniPlayerTargets(
    val miniPlayerClass: String,
    val coverItemClass: String,
    val collapseMethod: String,
    val expandMethod: String?,
    val controlClass: String,
    val controlMethod: String,
    val menuWrapperClass: String?,
    val menuWrapperMethod: String?,
    val hoverStateClass: String?,
    val hoverSetterMethod: String?
)

/**
 * 基于 JVM 25 Class-File API 对宿主 com/xuncorp/voxzen/ui/player/mini/ 包进行结构扫描，
 * 定位底栏各 Composable 与悬停状态方法，避免硬编码混淆后的 Unicode 标识符。
 */
object HostMiniPlayerScanner {
    private const val MINI_PACKAGE_PREFIX = "com/xuncorp/voxzen/ui/player/mini/"
    private const val ANCHOR_CLASS_NAME = "com.xuncorp.voxzen.ui.player.mini.MiniPlayerLayoutScope"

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
        var collapseMethod: String? = null
        var expandMethod: String? = null
        var controlInternal: String? = null
        var controlMethod: String? = null
        var menuInternal: String? = null

        val miniPlayerInvokes = mutableListOf<Triple<String, String, String>>()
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

                // 候选悬停状态 ViewModel：仅含 1 个 MutableState 字段 + (Z)V setter
                if (model.fields().size == 1 &&
                    model.fields()[0].fieldType().stringValue() == "Landroidx/compose/runtime/MutableState;"
                ) {
                    val hasBoolSetter = model.methods().any { it.methodType().stringValue() == "(Z)V" }
                    val hasBoolGetter = model.methods().any { it.methodType().stringValue() == "()Z" }
                    if (hasBoolSetter && hasBoolGetter) {
                        hoverCandidates.add(owner)
                    }
                }

                for (method in model.methods()) {
                    val mName = method.methodName().stringValue()
                    val mDesc = method.methodType().stringValue()
                    val code = method.code().orElse(null) ?: continue

                    var hasMiniPlayerMarker = false
                    var hasMiniControlMarker = false
                    var hasMiniMenuMarker = false
                    var hasCollapseMarker = false
                    var hasExpandMarker = false
                    val calledMiniTargets = mutableListOf<Triple<String, String, String>>()

                    for (el in code) {
                        when (el) {
                            is ConstantInstruction -> {
                                val rawVal: Any? = el.constantValue()
                                val v = rawVal as? String ?: continue
                                if (v.contains("MiniPlayer (MiniPlayerContent.kt")) hasMiniPlayerMarker = true
                                if (v.contains("MiniPlayerControl (MiniPlayerControl.kt")) hasMiniControlMarker = true
                                if (v.contains("MiniPlayerMenu (MiniPlayerMenu.kt")) hasMiniMenuMarker = true
                                if (v.contains("Collapse (MiniPlayerCoverItem.kt")) hasCollapseMarker = true
                                if (v.contains("Expand (MiniPlayerCoverItem.kt")) hasExpandMarker = true
                            }
                            is InvokeInstruction -> {
                                val targetOwner = el.owner().asInternalName()
                                if (targetOwner.startsWith(MINI_PACKAGE_PREFIX)) {
                                    calledMiniTargets.add(
                                        Triple(targetOwner, el.name().stringValue(), el.type().stringValue())
                                    )
                                }
                            }
                            else -> Unit
                        }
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
                    if (hasCollapseMarker && mDesc == "(Lcom/xuncorp/pisces/PiscesMediaItem;ZLandroidx/compose/runtime/Composer;I)V") {
                        coverItemInternal = owner
                        collapseMethod = mName
                    }
                    if (hasExpandMarker && mDesc == "(Lcom/xuncorp/pisces/PiscesMediaItem;Landroidx/compose/runtime/Composer;I)V") {
                        expandMethod = mName
                    }

                    // 记录 MiniPlayer 内部所有调用，用于确定 HoverState 类与 MenuWrapper
                    if (owner == miniPlayerInternal || hasMiniPlayerMarker) {
                        miniPlayerInvokes.addAll(calledMiniTargets)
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
        val collapse = collapseMethod ?: return null
        val ctrl = controlInternal ?: return null
        val ctrlMethod = controlMethod ?: return null

        // 查找在 MiniPlayer 中被调用的悬停状态 setter：(Z)V
        var hoverClass: String? = null
        var hoverMethod: String? = null
        for ((tOwner, tName, tDesc) in miniPlayerInvokes) {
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
            collapseMethod = collapse,
            expandMethod = expandMethod,
            controlClass = ctrl.replace('/', '.'),
            controlMethod = ctrlMethod,
            menuWrapperClass = menuWrapperClass?.replace('/', '.'),
            menuWrapperMethod = menuWrapperMethod,
            hoverStateClass = hoverClass?.replace('/', '.'),
            hoverSetterMethod = hoverMethod
        )
    }
}
