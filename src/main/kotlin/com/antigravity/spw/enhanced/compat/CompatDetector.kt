package com.antigravity.spw.enhanced.compat

import com.antigravity.spw.enhanced.logger.PluginLogger
import com.xuncorp.spw.workshop.api.PluginContext
import com.xuncorp.spw.workshop.api.PluginPermission
import com.xuncorp.spw.workshop.api.WorkshopApi
import java.lang.management.ManagementFactory
import javax.management.ObjectName

data class CompatReport(
    val hasLibraryRead: Boolean,
    val hasClassTransform: Boolean,
    val spwLyricsActive: Boolean,
    val amllReceiverRegistered: Boolean
)

object CompatDetector {
    private const val TAG = "Compat"

    fun inspect(context: PluginContext, logger: PluginLogger): CompatReport {
        val hasLibraryRead = runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.LIBRARY_READ)
        }.getOrDefault(false)

        val hasClassTransform = runCatching {
            WorkshopApi.manager.isPermissionGranted(PluginPermission.CLASS_TRANSFORM)
        }.getOrDefault(false)

        val spwLyricsActive = SpwLyricsJmxClient.isEndpointActive()
        val amllRegistered = isAmllJmxPresent()

        logger.info(
            TAG,
            "环境检测: plugin=${context.pluginId}@${context.pluginVersion}, " +
                "spw=${context.spwVersion} (${context.spwChannel}), " +
                "api=0.1.0-dev25, " +
                "permissions=[LIBRARY_READ=$hasLibraryRead, CLASS_TRANSFORM=$hasClassTransform], " +
                "spwLyricsJmx=$spwLyricsActive, amllJmx=$amllRegistered"
        )
        if (!hasLibraryRead) {
            logger.warn(TAG, "未授予 LIBRARY_READ 权限，播放进度记忆与歌曲元数据识别将降级。")
        }
        if (!hasClassTransform) {
            logger.warn(TAG, "未授予 CLASS_TRANSFORM 权限，底栏滚动标题与迷你歌词 UI Hook 将不会启用。")
        }
        return CompatReport(
            hasLibraryRead = hasLibraryRead,
            hasClassTransform = hasClassTransform,
            spwLyricsActive = spwLyricsActive,
            amllReceiverRegistered = amllRegistered
        )
    }

    private fun isAmllJmxPresent(): Boolean = try {
        val mbs = ManagementFactory.getPlatformMBeanServer()
        mbs.queryNames(ObjectName("dev.gaboron.spw:*"), null)
            .any { it.canonicalName.contains("amll", ignoreCase = true) || it.canonicalName.contains("Ttml", ignoreCase = true) }
    } catch (_: Throwable) {
        false
    }
}
