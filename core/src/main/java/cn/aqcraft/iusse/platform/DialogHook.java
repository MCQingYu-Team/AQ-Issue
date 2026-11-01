package cn.aqcraft.iusse.platform;

import cn.aqcraft.iusse.config.Category;
import cn.aqcraft.iusse.config.Priority;

/** 图形对话框（Paper 原版对话框 / mod 客户端界面）；返回 false 表示该玩家打不开，核心回退到指令。 */
public interface DialogHook {

    boolean open(Sender player);

    boolean openDuplicate(Sender player, Category category, Priority priority, String title, String body,
                          int number, String similarTitle, String similarUrl);
}
