package fun.bm.mili.config.modules.experiment;

/**
 * 命令实验开关的常量持有类。
 *
 * <p>{@code experiment.command} 配置块已在 26.2 配置清理中移除：这些开关默认关闭，
 * 且被 NMS 补丁（{@code Commands} / {@code BaseCommandBlock}）以静态字段形式直接引用，
 * 无法随配置模块一并删除，故保留等价常量以维持编译与既有行为。</p>
 */
public final class CommandConfig {

    /** 是否注册 data 命令。 */
    public static final boolean data = false;

    /** 是否允许命令方块执行命令。 */
    public static final boolean commandBlock = false;

    /** 是否注册 waypoint 命令与定位栏。 */
    public static final boolean waypointsAndWaypointCommand = false;

    private CommandConfig() {}
}
