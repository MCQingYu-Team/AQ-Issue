package cn.aqcraft.iusse;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import cn.aqcraft.iusse.integration.EasyBotBridge;
import cn.aqcraft.iusse.platform.Platform;
import cn.aqcraft.iusse.platform.Sender;

/** Paper/Bukkit 平台实现。 */
public final class BukkitPlatform implements Platform {

    private final JavaPlugin plugin;

    public BukkitPlatform(JavaPlugin plugin) {
        this.plugin = plugin;
    }

    private static long ticks(long millis) {
        return Math.max(1L, millis / 50L);
    }

    @Override
    public Logger logger() {
        return plugin.getLogger();
    }

    @Override
    public File dataFolder() {
        return plugin.getDataFolder();
    }

    @Override
    @SuppressWarnings("deprecation")
    public String version() {
        return plugin.getDescription().getVersion();
    }

    @Override
    public String serverDescription() {
        return Bukkit.getName() + " " + Bukkit.getVersion();
    }

    @Override
    public void runAsync(Runnable task) {
        Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
    }

    @Override
    public void runSync(Runnable task) {
        if (!plugin.isEnabled()) {
            return;
        }
        Bukkit.getScheduler().runTask(plugin, task);
    }

    @Override
    public void runLater(Runnable task, long delayMillis) {
        Bukkit.getScheduler().runTaskLater(plugin, task, ticks(delayMillis));
    }

    @Override
    public TaskHandle repeatAsync(Runnable task, long delayMillis, long periodMillis) {
        final BukkitTask handle = Bukkit.getScheduler()
                .runTaskTimerAsynchronously(plugin, task, ticks(delayMillis), ticks(periodMillis));
        return new TaskHandle() {
            @Override
            public void cancel() {
                handle.cancel();
            }
        };
    }

    @Override
    public Sender player(UUID uuid) {
        Player player = Bukkit.getPlayer(uuid);
        return player == null ? null : new BukkitSender(player);
    }

    @Override
    public List<String> onlinePlayerNames() {
        List<String> names = new ArrayList<String>();
        for (Player player : Bukkit.getOnlinePlayers()) {
            names.add(player.getName());
        }
        return names;
    }

    @Override
    public long queryQq(String playerName) {
        return EasyBotBridge.queryQq(playerName);
    }

    @Override
    public QqLookupInfo qqLookupInfo() {
        boolean available = EasyBotBridge.isAvailable();
        boolean ready = available && EasyBotBridge.isReady();
        String strategy = EasyBotBridge.getQueryStrategy();
        boolean queryable = ready && strategy != null && !strategy.isEmpty();
        String detail;
        if (!available) {
            detail = EasyBotBridge.describePluginPresence() + "；" + EasyBotBridge.getFailureReason();
        } else if (queryable) {
            detail = "已就绪（查询方式 " + strategy + "）";
        } else {
            detail = EasyBotBridge.queryFailureSummary();
        }
        return new QqLookupInfo(available, ready, queryable, detail);
    }
}
