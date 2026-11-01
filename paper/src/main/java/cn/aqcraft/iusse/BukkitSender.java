package cn.aqcraft.iusse;

import java.util.UUID;

import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import cn.aqcraft.iusse.platform.Sender;

/** 把 Bukkit 的 CommandSender 包装成核心模块的 {@link Sender}。 */
public final class BukkitSender implements Sender {

    private final CommandSender handle;

    public BukkitSender(CommandSender handle) {
        this.handle = handle;
    }

    public CommandSender handle() {
        return handle;
    }

    @Override
    public String getName() {
        return handle.getName();
    }

    @Override
    public UUID getUniqueId() {
        return handle instanceof Player ? ((Player) handle).getUniqueId() : null;
    }

    @Override
    public boolean isPlayer() {
        return handle instanceof Player;
    }

    @Override
    public boolean isOnline() {
        return !(handle instanceof Player) || ((Player) handle).isOnline();
    }

    @Override
    public boolean hasPermission(String permission) {
        return handle.hasPermission(permission);
    }

    @Override
    public void sendMessage(String message) {
        handle.sendMessage(message);
    }
}
