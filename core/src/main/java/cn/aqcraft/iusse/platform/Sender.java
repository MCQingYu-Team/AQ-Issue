package cn.aqcraft.iusse.platform;

import java.util.UUID;

/** 指令发送者 / 在线玩家的抽象。消息为带 § 颜色码的文本。 */
public interface Sender {

    String getName();

    /** 控制台返回 null。 */
    UUID getUniqueId();

    boolean isPlayer();

    boolean isOnline();

    boolean hasPermission(String permission);

    void sendMessage(String message);
}
