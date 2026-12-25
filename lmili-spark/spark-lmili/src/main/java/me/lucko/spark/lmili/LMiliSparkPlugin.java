/*
 * This file is part of spark.
 *
 *  Copyright (c) lucko (Luck) <luck@lucko.me>
 *  Copyright (c) contributors
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package me.lucko.spark.lmili;

import me.lucko.spark.api.Spark;
import me.lucko.spark.common.SparkBuildInfo;
import me.lucko.spark.common.SparkPlatform;
import me.lucko.spark.common.SparkPlugin;
import me.lucko.spark.common.monitor.ping.PlayerPingProvider;
import me.lucko.spark.common.platform.PlatformInfo;
import me.lucko.spark.common.platform.serverconfig.ServerConfigProvider;
import me.lucko.spark.common.platform.world.WorldInfoProvider;
import me.lucko.spark.common.sampler.ThreadDumper;
import me.lucko.spark.common.sampler.source.ClassSourceLookup;
import me.lucko.spark.common.sampler.source.SourceMetadata;
import me.lucko.spark.common.tick.TickHook;
import me.lucko.spark.common.tick.TickReporter;
import me.lucko.spark.common.util.SparkTaskScheduler;
import me.lucko.spark.common.util.classfinder.ClassFinder;
import me.lucko.spark.common.util.classfinder.FallbackClassFinder;
import me.lucko.spark.lmili.scheduler.LMiliTaskScheduler;
import org.bukkit.command.CommandSender;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.logging.Level;
import java.util.stream.Stream;

/**
 * spark plugin entry point for LMili.
 *
 * <p>All scheduling is delegated to {@link LMiliTaskScheduler}, which routes through the
 * LMili unified scheduler API - the plugin never creates threads of its own.</p>
 */
public class LMiliSparkPlugin extends JavaPlugin implements SparkPlugin {

    private final LMiliTaskScheduler taskScheduler = new LMiliTaskScheduler(this);
    private final LMiliTickHook tickHook = new LMiliTickHook();
    private final LMiliTickReporter tickReporter = new LMiliTickReporter();

    private ThreadDumper gameThreadDumper;
    private SparkPlatform platform;

    @Override
    public void onEnable() {
        this.gameThreadDumper = new ThreadDumper.Specific(Thread.currentThread());

        getServer().getPluginManager().registerEvents(this.tickHook, this);
        getServer().getPluginManager().registerEvents(this.tickReporter, this);

        this.platform = new SparkPlatform(this);
        this.platform.enable();

        getLogger().info("spark v" + SparkBuildInfo.VERSION + " enabled on LMili");
    }

    @Override
    public void onDisable() {
        if (this.platform != null) {
            this.platform.disable();
        }
        this.taskScheduler.close();
    }

    @Override
    public boolean onCommand(CommandSender sender, org.bukkit.command.Command command, String label, String[] args) {
        this.platform.executeCommand(new LMiliCommandSender(sender), args);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, org.bukkit.command.Command command, String alias, String[] args) {
        return this.platform.tabCompleteCommand(new LMiliCommandSender(sender), args);
    }

    @Override
    public String getVersion() {
        return getDescription().getVersion();
    }

    @Override
    public Path getPluginDirectory() {
        return getDataFolder().toPath();
    }

    @Override
    public String getCommandName() {
        return "spark";
    }

    @Override
    public Stream<LMiliCommandSender> getCommandSenders() {
        return Stream.concat(
                getServer().getOnlinePlayers().stream(),
                Stream.of(getServer().getConsoleSender())
        ).map(LMiliCommandSender::new);
    }

    @Override
    public void executeAsync(Runnable task) {
        this.taskScheduler.execute(task);
    }

    @Override
    public void executeSync(Runnable task) {
        this.taskScheduler.sync(task);
    }

    @Override
    public SparkTaskScheduler getTaskScheduler() {
        return this.taskScheduler;
    }

    @Override
    public void log(Level level, String msg) {
        getLogger().log(level, msg);
    }

    @Override
    public void log(Level level, String msg, Throwable throwable) {
        getLogger().log(level, msg, throwable);
    }

    @Override
    public ThreadDumper getDefaultThreadDumper() {
        return this.gameThreadDumper;
    }

    @Override
    public TickHook createTickHook() {
        return this.tickHook;
    }

    @Override
    public TickReporter createTickReporter() {
        return this.tickReporter;
    }

    @Override
    public ClassSourceLookup createClassSourceLookup() {
        return new LMiliClassSourceLookup();
    }

    @Override
    public ClassFinder createClassFinder() {
        return FallbackClassFinder.INSTANCE;
    }

    @Override
    public Collection<SourceMetadata> getKnownSources() {
        return SourceMetadata.gather(
                Arrays.asList(getServer().getPluginManager().getPlugins()),
                org.bukkit.plugin.Plugin::getName,
                plugin -> plugin.getPluginMeta().getVersion(),
                plugin -> String.join(", ", plugin.getPluginMeta().getAuthors()),
                plugin -> plugin.getPluginMeta().getDescription()
        );
    }

    @Override
    public PlayerPingProvider createPlayerPingProvider() {
        return new LMiliPlayerPingProvider(getServer());
    }

    @Override
    public ServerConfigProvider createServerConfigProvider() {
        return new LMiliServerConfigProvider();
    }

    @Override
    public WorldInfoProvider createWorldInfoProvider() {
        return new LMiliWorldInfoProvider(getServer());
    }

    @Override
    public PlatformInfo getPlatformInfo() {
        return LMiliPlatformInfo.INSTANCE;
    }

    @Override
    public void registerApi(Spark api) {
        getServer().getServicesManager().register(Spark.class, api, this, ServicePriority.Normal);
    }
}
