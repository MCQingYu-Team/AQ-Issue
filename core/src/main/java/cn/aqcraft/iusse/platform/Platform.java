package cn.aqcraft.iusse.platform;

import java.io.File;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

/** 运行环境（Paper 插件 / Fabric / Forge / NeoForge）需提供的能力。 */
public interface Platform {

    Logger logger();

    /** 配置与数据所在目录（Paper: plugins/AQIssue，mod: config/aqissue）。 */
    File dataFolder();

    String version();

    /** 写入「服务端信息」时使用，如 "Fabric 1.21.1"。 */
    String serverDescription();

    void runAsync(Runnable task);

    /** 回到服务器主线程执行。 */
    void runSync(Runnable task);

    void runLater(Runnable task, long delayMillis);

    /** 周期性异步任务，返回可取消句柄。 */
    TaskHandle repeatAsync(Runnable task, long delayMillis, long periodMillis);

    /** 在线玩家；不在线返回 null。 */
    Sender player(UUID uuid);

    List<String> onlinePlayerNames();

    /** 按玩家名查绑定 QQ，查不到返回 0（Paper 下走 EasyBot）。 */
    long queryQq(String playerName);

    /** 用于自检与 /iusse qq 的 QQ 查询状态说明；null 表示该平台不支持查 QQ。 */
    QqLookupInfo qqLookupInfo();

    interface TaskHandle {
        void cancel();
    }

    final class QqLookupInfo {
        public final boolean available;
        public final boolean ready;
        public final boolean queryable;
        public final String detail;

        public QqLookupInfo(boolean available, boolean ready, boolean queryable, String detail) {
            this.available = available;
            this.ready = ready;
            this.queryable = queryable;
            this.detail = detail;
        }
    }
}
