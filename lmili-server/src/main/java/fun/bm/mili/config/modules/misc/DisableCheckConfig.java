package fun.bm.mili.config.modules.misc;

import fun.bm.mili.lmili.config.IConfigModule;
import fun.bm.mili.lmili.config.flags.ConfigClassInfo;
import fun.bm.mili.lmili.config.flags.ConfigInfo;
import fun.bm.mili.lmili.enums.EnumConfigCategory;

@ConfigClassInfo(category = EnumConfigCategory.MISC, name = "disable-check")
public class DisableCheckConfig implements IConfigModule {
    @ConfigInfo(name = "disable-op-move-check", comments = """
            禁用 OP 移动检查""")
    public static boolean disableOpMoveCheck = false;

    @ConfigInfo(name = "disable-op-fly-check", comments = """
            禁用 OP 飞行检查""")
    public static boolean disableOpFlyCheck = false;

    @ConfigInfo(name = "disable-mili-compatibility-check", comments = """
            跳过 lmili.json 准入检查（Mili 兼容性检查）。
            默认 false：没有 lmili.json、或 schedulerDelegation 不是
            LMILI_REQUIRED 的插件会在 enable 阶段被强制禁用。
            设为 true 时上述两种情况只输出警告并放行，插件照常注册
            身份与运行上下文；未适配 LMili 的插件可能出现线程安全、
            调度与配额问题，风险自担。lmili.json 的 conflicts 冲突
            检测不受本开关影响，始终生效。""")
    public static boolean disableMiliCompatibilityCheck = false;
}