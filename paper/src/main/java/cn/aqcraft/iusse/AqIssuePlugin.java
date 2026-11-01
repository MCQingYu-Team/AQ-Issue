package cn.aqcraft.iusse;

import java.util.List;

import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import cn.aqcraft.iusse.command.IssueCommand;
import cn.aqcraft.iusse.config.Category;
import cn.aqcraft.iusse.config.Priority;
import cn.aqcraft.iusse.dialog.FeedbackDialog;
import cn.aqcraft.iusse.listener.PlayerJoinListener;
import cn.aqcraft.iusse.platform.DialogHook;
import cn.aqcraft.iusse.platform.Sender;

/** Paper 插件入口：只负责把 Bukkit 接到平台无关的 {@link AqIssue} 上。 */
public class AqIssuePlugin extends JavaPlugin {

    private AqIssue core;

    @Override
    public void onEnable() {
        core = new AqIssue(new BukkitPlatform(this));
        final FeedbackDialog dialog = new FeedbackDialog(core);
        core.setDialog(new DialogHook() {
            @Override
            public boolean open(Sender player) {
                Player handle = unwrap(player);
                if (handle != null) {
                    dialog.open(handle);
                }
                return true;
            }

            @Override
            public boolean openDuplicate(Sender player, Category category, Priority priority, String title,
                                         String body, int number, String similarTitle, String similarUrl) {
                Player handle = unwrap(player);
                if (handle != null) {
                    dialog.openDuplicate(handle, category, priority, title, body, number, similarTitle, similarUrl);
                }
                return true;
            }
        });

        getServer().getPluginManager().registerEvents(new PlayerJoinListener(core), this);

        PluginCommand command = getCommand("iusse");
        if (command != null) {
            final IssueCommand executor = new IssueCommand(core);
            command.setExecutor(new CommandExecutor() {
                @Override
                public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
                    return executor.execute(new BukkitSender(sender), args);
                }
            });
            command.setTabCompleter(new TabCompleter() {
                @Override
                public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
                    return executor.complete(new BukkitSender(sender), args);
                }
            });
            List<String> aliases = command.getAliases();
            getLogger().info("指令注册成功：/" + command.getName()
                    + (aliases.isEmpty() ? "" : "（别名 /" + String.join("、/", aliases) + " ）"));
        } else {
            getLogger().severe("无法注册指令 /iusse —— plugin.yml 里的 commands 段可能与其他插件冲突。");
        }

        core.enable();
    }

    @Override
    public void onDisable() {
        if (core != null) {
            core.disable();
        }
    }

    public AqIssue getCore() {
        return core;
    }

    private static Player unwrap(Sender sender) {
        if (sender instanceof BukkitSender && ((BukkitSender) sender).handle() instanceof Player) {
            return (Player) ((BukkitSender) sender).handle();
        }
        return null;
    }
}
