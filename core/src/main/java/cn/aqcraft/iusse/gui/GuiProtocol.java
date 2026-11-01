package cn.aqcraft.iusse.gui;

import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import cn.aqcraft.iusse.AqIssue;
import cn.aqcraft.iusse.config.Category;
import cn.aqcraft.iusse.config.LangConfig;
import cn.aqcraft.iusse.config.PluginConfig;
import cn.aqcraft.iusse.config.Priority;
import cn.aqcraft.iusse.github.MiniJson;

/**
 * mod 客户端界面与服务端之间的消息格式。
 * <p>
 * 网络频道 {@link #CHANNEL} 上每个包只有一个字段：UTF-8 JSON 字符串（VarInt 长度前缀）。
 * 各加载器只负责收发这个字符串，界面文字、分类、长度限制全部由服务端下发，客户端不读配置。
 */
public final class GuiProtocol {

    public static final String NAMESPACE = "aqissue";
    public static final String PATH = "gui";
    public static final String CHANNEL = NAMESPACE + ":" + PATH;
    public static final int VERSION = 1;
    /** 单包上限，远低于原版自定义包 32KB/1MB 限制。 */
    public static final int MAX_BYTES = 30000;

    public static final Charset UTF_8 = Charset.forName("UTF-8");

    /** 服务端 → 客户端：打开反馈表单。 */
    public static final String S_OPEN = "open";
    /** 服务端 → 客户端：疑似重复，询问是否仍然提交。 */
    public static final String S_DUPLICATE = "duplicate";
    /** 客户端 → 服务端：提交表单。 */
    public static final String C_SUBMIT = "submit";
    /** 客户端 → 服务端：在重复提示里点了「仍然提交」。 */
    public static final String C_CONFIRM = "confirm";
    /** 客户端 → 服务端：握手，声明自己装了 mod。 */
    public static final String C_HELLO = "hello";

    private GuiProtocol() {
    }

    // ------------------------------------------------------------------
    // 服务端构造
    // ------------------------------------------------------------------

    public static String openMessage(AqIssue plugin) {
        PluginConfig config = plugin.getPluginConfig();
        LangConfig lang = plugin.getLang();

        List<Object> categories = new ArrayList<Object>();
        for (Category category : config.getCategories()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", category.getId());
            item.put("name", category.getName());
            item.put("description", category.getDescription());
            categories.add(item);
        }
        List<Object> priorities = new ArrayList<Object>();
        for (Priority priority : config.getPriorities()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("id", priority.getId());
            item.put("name", lang.plain("dialog.priority-option", "name", priority.getName()));
            item.put("default", Boolean.valueOf(priority.isDefault()));
            priorities.add(item);
        }

        Map<String, Object> text = new LinkedHashMap<String, Object>();
        for (String key : new String[]{"title", "body", "category-label", "title-label", "title-hint",
                "body-label", "body-hint", "priority-label", "confirm", "cancel"}) {
            text.put(key, lang.plain("dialog." + key));
        }

        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("type", S_OPEN);
        root.put("v", Integer.valueOf(VERSION));
        root.put("text", text);
        root.put("categories", categories);
        root.put("priorities", priorities);
        root.put("maxTitle", Integer.valueOf(config.getMaxTitleLength()));
        root.put("maxBody", Integer.valueOf(config.getMaxBodyLength()));
        return MiniJson.write(root);
    }

    public static String duplicateMessage(AqIssue plugin, int number, String similarTitle, String similarUrl) {
        LangConfig lang = plugin.getLang();
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("type", S_DUPLICATE);
        root.put("v", Integer.valueOf(VERSION));
        root.put("title", lang.plain("dialog.duplicate-title"));
        root.put("body", lang.plain("dialog.duplicate-body",
                "number", number, "title", similarTitle, "url", similarUrl));
        root.put("confirm", lang.plain("dialog.duplicate-confirm"));
        root.put("cancel", lang.plain("dialog.duplicate-cancel"));
        root.put("url", similarUrl);
        return MiniJson.write(root);
    }

    // ------------------------------------------------------------------
    // 客户端构造
    // ------------------------------------------------------------------

    public static String helloMessage() {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("type", C_HELLO);
        root.put("v", Integer.valueOf(VERSION));
        return MiniJson.write(root);
    }

    public static String submitMessage(String categoryId, String title, String body, String priorityId) {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("type", C_SUBMIT);
        root.put("category", categoryId);
        root.put("title", title);
        root.put("body", body);
        root.put("priority", priorityId);
        return MiniJson.write(root);
    }

    public static String confirmMessage() {
        Map<String, Object> root = new LinkedHashMap<String, Object>();
        root.put("type", C_CONFIRM);
        return MiniJson.write(root);
    }

    // ------------------------------------------------------------------
    // 二进制编解码（与 Minecraft FriendlyByteBuf.writeUtf 相同的格式）
    // ------------------------------------------------------------------

    public static byte[] encode(String json) {
        byte[] data = json.getBytes(UTF_8);
        if (data.length > MAX_BYTES) {
            throw new IllegalArgumentException("payload too large: " + data.length);
        }
        byte[] out = new byte[varIntSize(data.length) + data.length];
        int index = writeVarInt(out, 0, data.length);
        System.arraycopy(data, 0, out, index, data.length);
        return out;
    }

    /** @return null 表示格式不对或超长 */
    public static String decode(byte[] raw) {
        if (raw == null) {
            return null;
        }
        int length = 0;
        int shift = 0;
        int index = 0;
        while (true) {
            if (index >= raw.length || shift > 28) {
                return null;
            }
            int b = raw[index++] & 0xFF;
            length |= (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                break;
            }
            shift += 7;
        }
        if (length < 0 || length > MAX_BYTES || index + length > raw.length) {
            return null;
        }
        return new String(raw, index, length, UTF_8);
    }

    private static int varIntSize(int value) {
        int size = 1;
        while ((value & ~0x7F) != 0) {
            value >>>= 7;
            size++;
        }
        return size;
    }

    private static int writeVarInt(byte[] out, int index, int value) {
        while ((value & ~0x7F) != 0) {
            out[index++] = (byte) ((value & 0x7F) | 0x80);
            value >>>= 7;
        }
        out[index++] = (byte) value;
        return index;
    }
}
