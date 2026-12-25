package fun.bm.mili.nexus.client;

import com.mojang.logging.LogUtils;
import fun.bm.mili.nexus.media.MediaMessages;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.client.sounds.SoundManager;
import net.minecraft.client.sounds.WeighedSoundEvents;
import net.minecraft.resources.Identifier;
import net.minecraft.sounds.SoundSource;
import org.slf4j.Logger;

import java.util.HashMap;
import java.util.Map;

/**
 * 客户端媒体播放落地 —— 把 {@code MEDIA_PLAY} 真正接到原版声音系统。
 *
 * <p><b>真实性边界</b>：只对<b>已在客户端注册的声音</b>（原版或资源包提供的
 * sounds.json 事件）生效，通过 {@link SoundManager#getSoundEvent(Identifier)}
 * 判定；不存在时如实回报 {@code MISSING_RESOURCE}，不伪造播放。
 *
 * <p><b>已支持</b>：{@code PLAY}（含音量/循环/起始 tick）、{@code STOP}。
 * 暂停/恢复/音量变更/循环切换/跳转依赖 {@code SoundEngine} 未公开的单实例控制，
 * 本 Mod 不做“假装生效”的实现，只记 debug 日志。
 */
public final class MediaPlayback {

    private static final Logger LOGGER = LogUtils.getLogger();

    /** 播放结果，交由调用方决定如何回执。 */
    public enum Result {
        /** 已交给原版声音引擎。 */
        PLAYED,
        /** 资源标识无法解析为 Identifier。 */
        INVALID_ID,
        /** 客户端没有该声音（缺失或尚未加载）。 */
        MISSING_RESOURCE,
        /** 声音引擎不可用。 */
        ERROR
    }

    private final Map<String, SoundInstance> active = new HashMap<>();

    /** 尝试按描述符播放。 */
    public Result play(final MediaMessages.MediaPlay play) {
        final Minecraft client = Minecraft.getInstance();
        if (client == null || client.getSoundManager() == null) {
            return Result.ERROR;
        }
        final Identifier location;
        try {
            location = Identifier.parse(play.resourceId());
        } catch (final Throwable t) {
            LOGGER.debug("[Nexus] media resource id not parseable: {}", play.resourceId());
            return Result.INVALID_ID;
        }
        final SoundManager sounds = client.getSoundManager();
        final WeighedSoundEvents event = sounds.getSoundEvent(location);
        if (event == null) {
            LOGGER.debug("[Nexus] media sound not registered: {}", location);
            return Result.MISSING_RESOURCE;
        }
        // 同一轨道重复播放：先停旧的，避免叠加。
        stop(play.trackId());

        final float volume = Float.isFinite(play.volume())
                ? Math.max(0.0f, Math.min(4.0f, play.volume())) : 1.0f;
        final int delayTicks = Math.max(0, play.startMs()) / 50;
        final SimpleSoundInstance instance = new SimpleSoundInstance(location, SoundSource.MASTER,
                volume, 1.0f, SoundInstance.createUnseededRandom(), play.loop(),
                delayTicks, SoundInstance.Attenuation.NONE, 0.0D, 0.0D, 0.0D, true);
        final var result = sounds.play(instance);
        this.active.put(play.trackId(), instance);
        LOGGER.debug("[Nexus] media play '{}' -> {} ({}), result={}",
                play.trackId(), location, event, result);
        return Result.PLAYED;
    }

    /** 停止并移除一个轨道（无在播轨道时静默）。 */
    public void stop(final String trackId) {
        final SoundInstance instance = this.active.remove(trackId);
        if (instance == null) {
            return;
        }
        try {
            final SoundManager sounds = Minecraft.getInstance().getSoundManager();
            if (sounds != null) {
                sounds.stop(instance);
            }
            LOGGER.debug("[Nexus] media stop '{}'", trackId);
        } catch (final Throwable t) {
            LOGGER.debug("[Nexus] media stop '{}' failed: {}", trackId, t.toString());
        }
    }

    /**
     * 当前客户端无法真正执行的轨道级控制：只记 debug，不伪装成功。
     */
    public boolean unsupportedControl(final String trackId, final String control) {
        LOGGER.debug("[Nexus] media control '{}' on '{}' not supported by this client mod",
                control, trackId);
        return false;
    }

    /** 会话结束时清空全部在播轨道。 */
    public void clear() {
        for (final String trackId : this.active.keySet().toArray(new String[0])) {
            stop(trackId);
        }
        this.active.clear();
    }

    public boolean isPlaying(final String trackId) {
        return this.active.containsKey(trackId);
    }
}
