package com.nbbnbb.spw.navidrome;

import com.nbbnbb.spw.navidrome.svc.Sync;
import com.xuncorp.spw.workshop.api.PlaybackExtensionPoint;
import org.pf4j.Extension;

/**
 * 播放扩展点：只做「拷贝参数 + 内存读 + 立刻返回」。
 *
 * <p>这些回调处在宿主播放流程的关键路径上：禁止网络请求、写盘、锁等待；任何异常都吞掉，绝不影响播放。
 */
@Extension
public final class PlaybackExtension implements PlaybackExtensionPoint {

    @Override
    public void onStateChanged(State state) {
        Sync.onState(state == null ? "" : state.name());
    }

    @Override
    public void onIsPlayingChanged(boolean isPlaying) {
        Sync.onPlaying(isPlaying);
    }

    @Override
    public void onSeekTo(long position) {
        Sync.onSeek(position);
    }

    @Override
    public void onPositionUpdated(long position) {
        Sync.onPosition(position);
    }

    @Override
    public String updateLyrics(MediaItem mediaItem) {
        return Sync.lyricsFor(mediaItem);
    }

    @Override
    public String onBeforeLoadLyrics(MediaItem mediaItem) {
        return Sync.lyricsFor(mediaItem);
    }

    @Override
    public String onAfterLoadLyrics(MediaItem mediaItem) {
        return Sync.lyricsFor(mediaItem);
    }
}
