package fun.bm.mili.config.modules.misc;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.DoNotLoad;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import fun.bm.mili.lmili.utils.AutoUpdateHelper;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.util.List;
import java.util.Set;

@ConfigClassInfo(
        category = EnumConfigCategory.MISC,
        name = "auto_update",
        comments = """
                按计划检查 GitHub Releases 获取更新的 LMili jar。
                默认关闭（opt-in）：只有服主显式把 enabled 设为 true 才会检查与下载。
                开启后，下载的新核心暂存在 auto_update/mili，并写入 auto_update/core.path，
                供 Hyacinthusclip 在下次重启时切换——即开启等于授权下载并在重启时替换核心。
                若设置了 target_jar_path，还会尝试直接替换该启动器 jar。"""
)
public class AutoUpdateConfig implements IConfigModule {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    @ConfigInfo(name = "enabled", comments = """
            是否自动检查并下载更新。默认关闭（false，opt-in）。
            设为 true 即授权：按 check_times 检查 GitHub Releases，下载新核心并暂存，
            下次重启时由 Hyacinthusclip 切换（设置 target_jar_path 时直接替换该 jar）。
            已有配置中显式写了 true 的服务器保持原行为；本默认值只影响新生成/缺键的配置。""")
    public static boolean enabled = false;

    @ConfigInfo(name = "check_times", comments = "每日检查时间列表（HH:mm），基于服务器本地时区。")
    public static List<String> checkTimes = List.of("06:00");

    @ConfigInfo(name = "allow_prerelease", comments = "选择更新时是否允许预发布版本。")
    public static boolean allowPrerelease = false;

    @ConfigInfo(name = "target_jar_path", comments = """
            可选的启动器 jar 路径，用于在下载成功后替换。
            留空则保留在 auto_update/mili 暂存，
            由 Hyacinthusclip 在重启时通过 auto_update/core.path 切换。""")
    public static String targetJarPath = "";

    @DoNotLoad
    public AutoUpdateHelper instance = null;

    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> exs) {
        if (enabled) {
            // 存量 toml 里的 enabled=true 可能只是旧版本默认值写入的、并非服主显式选择，
            // 与显式开启无法区分，故保留其行为但每次加载都明确提示，让服主能主动关闭。
            LOGGER.warn("[LMili] Auto-update 已开启（misc.auto_update.enabled=true）："
                    + "将按计划从 GitHub Releases 下载新核心并在重启时替换。"
                    + "如非本人意愿，请把 enabled 改为 false（新配置默认关闭）。");
            if (instance == null) {
                instance = new AutoUpdateHelper();
            }
            instance.load(false);
        } else if (instance != null) {
            // 热重载把 enabled 改为 false 时立即停掉已排程的检查，
            // 不能让关闭后仍按旧排程下载/替换核心。
            instance.shutdown();
        }
    }

    @Override
    public void onUnloaded(TomlConfigData configInstance) {
        if (instance != null) instance.shutdown();
    }
}
