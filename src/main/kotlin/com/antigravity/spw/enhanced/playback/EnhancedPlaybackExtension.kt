package com.antigravity.spw.enhanced.playback

import com.antigravity.spw.enhanced.EnhancedPlaybackPlugin
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint
import org.pf4j.Extension

/**
 * PF4J 播放扩展点实现。
 * 严格遵循只读消费原则：不重写 onBeforeLoadLyrics / onAfterLoadLyrics / updateLyrics，
 * 绝不干扰 SPW-Lyrics 或其他歌词插件的搜索、匹配与缓存流程。
 */
@Extension
class EnhancedPlaybackExtension : PlaybackExtensionPoint {

    override fun onStateChanged(state: PlaybackExtensionPoint.State) {
        EnhancedPlaybackPlugin.activeRuntime()?.playbackHub?.onStateChanged(state)
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        EnhancedPlaybackPlugin.activeRuntime()?.playbackHub?.onIsPlayingChanged(isPlaying)
    }

    override fun onPositionUpdated(position: Long) {
        EnhancedPlaybackPlugin.activeRuntime()?.playbackHub?.onPositionUpdated(position)
    }

    override fun onSeekTo(position: Long) {
        EnhancedPlaybackPlugin.activeRuntime()?.playbackHub?.onSeekTo(position)
    }

    override fun onLyricsLineUpdated(lyricsLine: PlaybackExtensionPoint.LyricsLine?) {
        EnhancedPlaybackPlugin.activeRuntime()?.playbackHub?.onLyricsLineUpdated(lyricsLine)
    }

    override fun onLyricsLinesUpdated(lyricsLines: List<PlaybackExtensionPoint.LyricsLine>) {
        EnhancedPlaybackPlugin.activeRuntime()?.playbackHub?.onLyricsLinesUpdated(lyricsLines)
    }
}
