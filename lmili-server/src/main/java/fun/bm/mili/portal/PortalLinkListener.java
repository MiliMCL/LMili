package fun.bm.mili.portal;

import fun.bm.mili.config.modules.fixes.PortalLinkFixConfig;
import fun.bm.mili.lmili.utils.NullPlugin;
import fun.bm.mili.lmili.api.entity.PreEntityPortalEvent;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;

public class PortalLinkListener implements Listener {
    // Mili start - fix: use passed-in Mili plugin instance instead of iterating all plugins
    private static org.bukkit.plugin.Plugin plugin;

    private boolean registered = false;

    public void register(org.bukkit.plugin.Plugin miliPlugin) {
        if (registered) {
            return;
        }
        // Mili start - fix: 自举期（配置 onLoaded）尚无任何插件加载/启用，
        // getPlugin("Mili") 必为 null，旧回退逻辑只能拿到 none 或随机插件，
        // 结果 listener 根本没注册、传送门修复静默失效直到配置重载。
        // 服务端核心自身没有 plugin.yml，与 ResourcePackBootstrap 等既有
        // 模式一致，用 NullPlugin 作宿主注册。
        plugin = (miliPlugin != null && miliPlugin.isEnabled())
                ? miliPlugin
                : NullPlugin.INSTANCE;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        registered = true;
        // Mili end
    }
    // Mili end

    public void unregister() {
        org.bukkit.event.HandlerList.unregisterAll(this);
        // Mili start - fix: clear static plugin reference on unregister
        plugin = null;
        registered = false;
        // Mili end
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreEntityPortal(PreEntityPortalEvent event) {
        if (!PortalLinkFixConfig.enabled) return;

        Entity entity = event.getEntity();
        Location source = event.getPortalPos();
        World destWorld = event.getDestination();
        if (source == null || destWorld == null) return;

        PortalLinkManager.PortalPair existingPair = PortalLinkManager.findPair(source);
        if (existingPair != null) {
            Location dest = existingPair.getDestLocation();
            if (dest != null && dest.getWorld() != null) {
                event.setCancelled(true);
                entity.teleportAsync(dest, PlayerTeleportEvent.TeleportCause.NETHER_PORTAL);
                return;
            }
        }

        if (PortalLinkFixConfig.searchRadius > 0) {
            Location calculated = PortalLinkManager.calculateDestination(source);
            if (calculated != null && calculated.getWorld() != null
                    && calculated.getWorld().equals(destWorld)) {
                Location nearest = PortalLinkManager.findNearestPortal(
                        destWorld, calculated.getBlockX(), calculated.getBlockZ());
                if (nearest != null) {
                    Location entityLoc = entity.getLocation();
                    boolean alreadyCorrect = entityLoc.getWorld() != null
                            && entityLoc.getWorld().equals(destWorld)
                            && Math.abs(entityLoc.getBlockX() - nearest.getBlockX()) <= 2
                            && Math.abs(entityLoc.getBlockZ() - nearest.getBlockZ()) <= 2;
                    if (!alreadyCorrect) {
                        event.setCancelled(true);
                        entity.teleportAsync(nearest, PlayerTeleportEvent.TeleportCause.NETHER_PORTAL);
                        if (PortalLinkFixConfig.autoRecord) {
                            PortalLinkManager.registerPair(source, nearest);
                        }
                        return;
                    }
                }
            }
        }

        if (PortalLinkFixConfig.autoRecord && !event.isCancelled()) {
            World dw = event.getDestination();
            if (dw != null) {
                Location src = event.getPortalPos();
                boolean isNether = dw.getName().contains("nether");
                double factor = isNether ? 8.0 : 1.0 / 8.0;
                int destX = (int) Math.floor(src.getX() * factor);
                int destZ = (int) Math.floor(src.getZ() * factor);
                Location expected = new Location(dw, destX, src.getBlockY(), destZ);
                PortalLinkManager.registerPair(source, expected);
            }
        }
    }
}
