package fun.bm.mili.config.modules.function;

import com.mojang.logging.LogUtils;
import fun.bm.mili.config.TomlConfigData;
import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.config.flags.HotReloadUnsupported;
import fun.bm.mili.lmili.config.flags.TransformedConfig;
import fun.bm.mili.lmili.enums.EnumConfigCategory;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

@ConfigClassInfo(category = EnumConfigCategory.FUNCTION, name = "secure_seed")
public class SecureSeedConfig implements IConfigModule {

    private static final Logger LOGGER = LogUtils.getClassLogger();

    /** V1 不安全警告只打一次（进程内），热重载不重复刷屏。 */
    private static final AtomicBoolean V1_WARNED = new AtomicBoolean(false);

    /**
     * 默认值保持 enabled=true、version=1 不变是刻意的兼容取舍：
     * 已有世界按 V1 生成矿石/结构，切换版本或关闭都会让新区块与旧区块
     * 生成不一致（区块错误）。因此不能靠改默认值"修复"V1 不安全——
     * 缺键的旧服配置会吃到新默认值，等于无确认切换。只能靠注释与
     * 启动警告提示：新世界在首次生成前改 version=2，旧世界保持原设置。
     */
    @Override
    public void onLoaded(TomlConfigData configInstance, @Nullable Set<Exception> e) {
        if (enabled && version == 1 && V1_WARNED.compareAndSet(false, true)) {
            LOGGER.warn("[LMili] SecureSeed 当前为 version=1（Blake2b），不安全："
                    + "熵足够时 GPU/ASIC 集群可在数分钟内逆向种子。"
                    + "新世界请在首次生成区块前把 function.secure_seed.version 改为 2；"
                    + "已有世界切勿切换版本或关闭 SecureSeed，否则会导致区块错误，"
                    + "旧存档必须保持原设置。");
        }
    }

    @TransformedConfig(name = "enabled", directory = {"misc", "secure_seed"})
    @ConfigInfo(name = "enabled", comments = """
                     启用安全种子后，所有矿石与结构将使用 1024 位种子生成，而非原版的 64 位种子，使传统种子破解失效。
            ***** 警告：V1（version=1）不安全！Blake2b 在熵足够时可被 GPU/ASIC 集群在数分钟内逆向，
            并面临地形高程攻击风险。新世界请在首次生成区块前把 version 改为 2。*****
            ***** 警告：如果你的旧存档也在使用安全种子，必须保持开启且保持原 version！
            关闭或切换版本都会导致区块错误、损坏存档。旧存档必须保持原设置，不要为了"更安全"中途切换。*****""")
    @HotReloadUnsupported
    public static boolean enabled = true;

    @ConfigInfo(name = "version", comments = """
            版本 1：Blake2b（不安全，在熵足够时 GPU/ASIC 集群可在数分钟内逆向）
            版本 2：Blake3 加盐密钥派生（推荐，不可逆）
            默认保持 1 是为了兼容已按 V1 生成的存档，不是推荐新世界使用 V1：
            新世界请在首次生成区块前改为 2。
            ***** 警告：已有存档切换版本会导致区块错误！旧存档必须保持原 version，不要中途切换。*****""")
    @HotReloadUnsupported
    public static int version = 1;

    @ConfigInfo(name = "salt", comments = """
            为 V2 加密操作自动生成 256 位盐值。
            首次启动时生成一次 —— 请勿分享或修改（修改会导致区块错误）！
            与 Blake3 带密钥哈希一起使用，使种子不可逆。""")
    @HotReloadUnsupported
    public static String salt = generateSalt();

    private static String generateSalt() {
        byte[] saltBytes = new byte[32];
        new SecureRandom().nextBytes(saltBytes);
        return Base64.getEncoder().encodeToString(saltBytes);
    }
}
