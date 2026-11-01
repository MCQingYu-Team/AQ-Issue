package cn.aqcraft.iusse.gui;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import cn.aqcraft.iusse.AqIssue;
import cn.aqcraft.iusse.config.Category;
import cn.aqcraft.iusse.config.Priority;
import cn.aqcraft.iusse.github.MiniJson;
import cn.aqcraft.iusse.platform.DialogHook;
import cn.aqcraft.iusse.platform.Sender;

/**
 * mod 端的对话框实现：给装了客户端 mod 的玩家发界面包，没装的返回 false 让核心回退到指令。
 * 收到的包需由加载器切回服务器主线程后交给 {@link #handle}。
 */
public final class GuiServer implements DialogHook {

    /** 向某个玩家发送一条 JSON 消息。 */
    public interface Transport {
        void send(Sender player, String json);
    }

    private static final long PENDING_MILLIS = 600000L;

    private final AqIssue plugin;
    private final Transport transport;
    private final Set<UUID> modded = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<UUID, Pending>();

    public GuiServer(AqIssue plugin, Transport transport) {
        this.plugin = plugin;
        this.transport = transport;
    }

    public boolean hasClientMod(Sender player) {
        return player.getUniqueId() != null && modded.contains(player.getUniqueId());
    }

    /** 某些加载器能直接查询客户端是否注册了频道，用这个标记。 */
    public void markClientMod(UUID uuid) {
        modded.add(uuid);
    }

    public void forget(UUID uuid) {
        modded.remove(uuid);
        pending.remove(uuid);
    }

    @Override
    public boolean open(Sender player) {
        if (!hasClientMod(player)) {
            return false;
        }
        transport.send(player, GuiProtocol.openMessage(plugin));
        return true;
    }

    @Override
    public boolean openDuplicate(Sender player, Category category, Priority priority, String title, String body,
                                 int number, String similarTitle, String similarUrl) {
        if (!hasClientMod(player)) {
            return false;
        }
        pending.put(player.getUniqueId(), new Pending(category, priority, title, body));
        transport.send(player, GuiProtocol.duplicateMessage(plugin, number, similarTitle, similarUrl));
        return true;
    }

    public void handle(Sender player, String json) {
        if (player.getUniqueId() == null || json == null) {
            return;
        }
        Map<String, Object> message;
        try {
            message = MiniJson.parseObject(json);
        } catch (RuntimeException e) {
            plugin.getLogger().fine("忽略格式错误的界面包：" + e.getMessage());
            return;
        }
        String type = MiniJson.string(message, "type");
        if (GuiProtocol.C_HELLO.equals(type)) {
            modded.add(player.getUniqueId());
        } else if (GuiProtocol.C_SUBMIT.equals(type)) {
            modded.add(player.getUniqueId());
            plugin.submitFromInput(player,
                    nonNull(MiniJson.string(message, "category")),
                    nonNull(MiniJson.string(message, "title")),
                    nonNull(MiniJson.string(message, "body")),
                    MiniJson.string(message, "priority"));
        } else if (GuiProtocol.C_CONFIRM.equals(type)) {
            Pending entry = pending.remove(player.getUniqueId());
            if (entry == null || System.currentTimeMillis() - entry.createdAt > PENDING_MILLIS) {
                plugin.send(player, "submit.no-pending");
                return;
            }
            if (plugin.checkCooldown(player)) {
                plugin.submit(player, entry.category, entry.priority, entry.title, entry.body);
            }
        }
    }

    private static String nonNull(String value) {
        return value == null ? "" : value;
    }

    private static final class Pending {
        final Category category;
        final Priority priority;
        final String title;
        final String body;
        final long createdAt = System.currentTimeMillis();

        Pending(Category category, Priority priority, String title, String body) {
            this.category = category;
            this.priority = priority;
            this.title = title;
            this.body = body;
        }
    }
}
