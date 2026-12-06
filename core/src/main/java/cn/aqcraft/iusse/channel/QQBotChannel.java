package cn.aqcraft.iusse.channel;

import java.io.IOException;
import java.net.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import cn.aqcraft.iusse.AqIssue;
import cn.aqcraft.iusse.config.PluginConfig;
import cn.aqcraft.iusse.github.MiniJson;
import cn.aqcraft.iusse.net.Http;
import cn.aqcraft.iusse.util.Text;

/**
 * QQ 官方机器人（QQ 机器人开放平台 API v2）通道。
 * <p>
 * 与旧的 OneBot 不同，这里直接调用腾讯官方 REST 接口，不需要 NapCat 之类的协议端：
 * <ol>
 *   <li>用 AppID / AppSecret 换取 {@code AppAccessToken}
 *       （{@code POST https://api.bot.qq.com/app/getAppAccessToken}）；</li>
 *   <li>带着 {@code Authorization: QQBot <token>} 调用
 *       {@code POST /v2/groups/{group_openid}/messages}（群聊）或
 *       {@code POST /v2/users/{openid}/messages}（单聊）发送纯文本。</li>
 * </ol>
 * 官方机器人只认 {@code openid}（每个机器人视角下的用户/群唯一标识），
 * 不认 QQ 号，也不支持 CQ 码 {@code @}；因此发送目标需要在
 * {@code channels.qqbot.group-openids} / {@code user-openids} 里事先填好。
 * <p>
 * 官方文档：<a href="https://bot.q.qq.com/wiki/develop/api-v2/">https://bot.q.qq.com/wiki/develop/api-v2/</a>
 */
public class QQBotChannel implements Channel {

    public static final String ID = "qqbot";

    /** QQ 单条文本消息不要过长，超出可能被服务端拒绝。 */
    private static final int MAX_MESSAGE_LENGTH = 1000;

    /** Markdown 模板「标题」参数的长度上限（平台侧一般更严，取保守值）。 */
    private static final int MAX_TEMPLATE_TITLE_LENGTH = 100;

    /** Markdown 模板「正文」参数的长度上限。 */
    private static final int MAX_TEMPLATE_CONTENT_LENGTH = 800;

    /** 纯文本消息里用到的分隔线——QQ 不渲染 Markdown，只能用字符做层次。 */
    private static final String SEPARATOR = "──────────────";

    private final AqIssue plugin;
    private final PluginConfig config;
    private final Proxy proxy;
    private final String disabledReason;

    /** 缓存的 AppAccessToken 及其过期时间（毫秒时间戳）。 */
    private volatile String accessToken;
    private volatile long tokenExpireAtMillis;

    public QQBotChannel(AqIssue plugin, PluginConfig config) {
        this.plugin = plugin;
        this.config = config;
        this.proxy = config.resolveProxy();

        String reason = null;
        if (!config.isQqBotEnabled()) {
            reason = "配置中未启用";
        } else if (config.getQqBotAppId().isEmpty()) {
            reason = "未填写 channels.qqbot.app-id";
        } else if (config.getQqBotAppSecret().isEmpty()) {
            reason = "未填写 channels.qqbot.app-secret";
        } else if (config.getQqBotApiBase().isEmpty()) {
            reason = "未填写 channels.qqbot.api-base";
        } else if (config.getQqBotGroupOpenids().isEmpty() && config.getQqBotUserOpenids().isEmpty()) {
            reason = "未配置 channels.qqbot.group-openids / user-openids（要发到哪里）";
        }
        this.disabledReason = reason;
    }

    @Override
    public String getId() {
        return ID;
    }

    @Override
    public String getDisplayName() {
        return "QQ 机器人";
    }

    @Override
    public boolean isEnabled() {
        return disabledReason == null;
    }

    @Override
    public String getDisabledReason() {
        return disabledReason == null ? "" : disabledReason;
    }

    // ------------------------------------------------------------------
    // 生命周期
    // ------------------------------------------------------------------

    @Override
    public void start() {
        plugin.getLogger().info("QQ 官方机器人已启用（AppID " + mask(config.getQqBotAppId())
                + "，api-base " + config.getQqBotApiBase() + "）");
    }

    @Override
    public void stop() {
        accessToken = null;
        tokenExpireAtMillis = 0L;
    }

    // ------------------------------------------------------------------
    // 投递
    // ------------------------------------------------------------------

    @Override
    public ChannelResult submit(Submission submission) throws IOException {
        String title = buildTitle(submission);
        String links = linksSuffix(submission);
        String body = buildBody(submission);

        // 纯文本：标题单独一行；模板：标题走参数，正文不再重复标题
        String plainText = Text.truncate(title + "\n" + body,
                Math.max(64, MAX_MESSAGE_LENGTH - links.length())) + links;
        String markdownText = Text.truncate(body, MAX_TEMPLATE_CONTENT_LENGTH) + links;

        int sentGroups = 0;
        int sentUsers = 0;
        String lastError = null;

        for (String groupOpenid : config.getQqBotGroupOpenids()) {
            try {
                if (sendGroup(groupOpenid, title, plainText, markdownText, true)) {
                    sentGroups++;
                }
            } catch (IOException e) {
                lastError = "群 " + groupOpenid + "：" + e.getMessage();
            }
        }

        for (String userOpenid : config.getQqBotUserOpenids()) {
            try {
                if (sendUser(userOpenid, title, plainText, markdownText, true)) {
                    sentUsers++;
                }
            } catch (IOException e) {
                lastError = "用户 " + userOpenid + "：" + e.getMessage();
            }
        }

        if (sentGroups == 0 && sentUsers == 0) {
            throw new IOException(lastError == null ? "QQ 机器人未成功发送到任何目标" : lastError);
        }
        return ChannelResult.success(this, describeSent(sentGroups, sentUsers));
    }

    /** 向群（group-openids）与单聊用户（user-openids）推送系统通知。 */
    @Override
    public boolean notifyAdmins(String message) {
        return notifyAdmins(message, true, true);
    }

    @Override
    public boolean notifyAdmins(String message, boolean groups, boolean privates) {
        // QQ 不认 MC 颜色代码，统一去色后再发
        String text = Text.truncate(Text.plain(message), MAX_MESSAGE_LENGTH);
        boolean delivered = false;
        if (groups) {
            for (String groupOpenid : config.getQqBotGroupOpenids()) {
                try {
                    if (sendGroup(groupOpenid, null, text, text, false)) {
                        delivered = true;
                    }
                } catch (IOException e) {
                    plugin.getLogger().fine("QQ 群通知发送失败（" + groupOpenid + "）：" + e.getMessage());
                }
            }
        }
        if (privates) {
            for (String userOpenid : config.getQqBotUserOpenids()) {
                try {
                    if (sendUser(userOpenid, null, text, text, false)) {
                        delivered = true;
                    }
                } catch (IOException e) {
                    plugin.getLogger().fine("QQ 单聊通知发送失败（" + userOpenid + "）：" + e.getMessage());
                }
            }
        }
        return delivered;
    }

    @Override
    public String checkStatus() throws IOException {
        String token = getAccessToken();
        long remainSeconds = (tokenExpireAtMillis - System.currentTimeMillis()) / 1000L;
        return "AccessToken 可用（剩余约 " + Math.max(0, remainSeconds) + " 秒）";
    }

    // ------------------------------------------------------------------
    // 发送
    // ------------------------------------------------------------------

    private boolean sendGroup(String groupOpenid, String title, String plainText, String markdownText,
                              boolean allowMarkdown) throws IOException {
        String url = config.getQqBotApiBase() + "/v2/groups/" + groupOpenid + "/messages";
        return postMessage(url, title, plainText, markdownText, allowMarkdown);
    }

    private boolean sendUser(String userOpenid, String title, String plainText, String markdownText,
                             boolean allowMarkdown) throws IOException {
        String url = config.getQqBotApiBase() + "/v2/users/" + userOpenid + "/messages";
        return postMessage(url, title, plainText, markdownText, allowMarkdown);
    }

    /**
     * 发送一条消息。
     * <p>
     * 配了 {@code channels.qqbot.markdown-template-id} 时优先发 Markdown 模板（{@code msg_type: 2}）；
     * 模板被平台驳回、参数名不匹配等情况会自动回退纯文本，不会让反馈投递失败。
     * 主动消息不携带 {@code msg_id}；Token 失效（401）会刷新一次后重试。
     */
    private boolean postMessage(String url, String title, String plainText, String markdownText,
                                boolean allowMarkdown) throws IOException {
        String templateId = allowMarkdown ? config.getQqBotMarkdownTemplateId() : "";
        String markdownError = null;
        if (templateId != null && !templateId.isEmpty()) {
            Http.Response markdown = postWithRetry(url, buildMarkdownPayload(templateId, title, markdownText));
            if (markdown.isSuccess()) {
                return true;
            }
            markdownError = describeError(markdown);
            plugin.getLogger().warning("QQ Markdown 模板发送失败，已回退纯文本：" + markdownError);
        }

        Http.Response response = postWithRetry(url, buildTextPayload(plainText));
        if (response.isSuccess()) {
            return true;
        }
        String detail = describeError(response);
        throw new IOException(markdownError == null ? detail : detail + "（模板：" + markdownError + "）");
    }

    /** Token 过期会被判 401，作废缓存后重试一次。 */
    private Http.Response postWithRetry(String url, String json) throws IOException {
        Http.Response response = postAuthed(url, json);
        if (response.getCode() == 401) {
            invalidateToken();
            response = postAuthed(url, json);
        }
        return response;
    }

    /** {@code msg_type: 0} 纯文本。 */
    private String buildTextPayload(String content) {
        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("content", content);
        payload.put("msg_type", 0);
        payload.put("msg_seq", 1);
        return MiniJson.write(payload);
    }

    /**
     * {@code msg_type: 2} Markdown 模板。
     * <p>
     * 参数名必须和 QQ 开放平台上审核通过的模板占位符一致，
     * 分别由 {@code markdown-title-key} / {@code markdown-content-key} 配置。
     */
    private String buildMarkdownPayload(String templateId, String title, String content) {
        List<Map<String, Object>> params = new ArrayList<Map<String, Object>>();
        params.add(markdownParam(config.getQqBotMarkdownTitleKey(),
                Text.truncate(title == null ? "" : title, MAX_TEMPLATE_TITLE_LENGTH)));
        params.add(markdownParam(config.getQqBotMarkdownContentKey(),
                Text.truncate(content == null ? "" : content, MAX_TEMPLATE_CONTENT_LENGTH)));

        Map<String, Object> markdown = new LinkedHashMap<String, Object>();
        markdown.put("custom_template_id", templateId);
        markdown.put("params", params);

        Map<String, Object> payload = new LinkedHashMap<String, Object>();
        payload.put("msg_type", 2);
        payload.put("markdown", markdown);
        payload.put("msg_seq", 1);
        return MiniJson.write(payload);
    }

    private static Map<String, Object> markdownParam(String key, String value) {
        List<String> values = new ArrayList<String>();
        values.add(value == null ? "" : value);

        Map<String, Object> param = new LinkedHashMap<String, Object>();
        param.put("key", key);
        param.put("values", values);
        return param;
    }

    private Http.Response postAuthed(String url, String json) throws IOException {
        Map<String, String> headers = new LinkedHashMap<String, String>();
        headers.put("Authorization", "QQBot " + getAccessToken());
        headers.put("X-Union-Appid", config.getQqBotAppId());
        return Http.postJson(url, headers, json, (int) Math.min(config.getQqBotTimeoutMillis(), Integer.MAX_VALUE), proxy);
    }

    // ------------------------------------------------------------------
    // AppAccessToken
    // ------------------------------------------------------------------

    /**
     * 取得（并缓存）AppAccessToken。官方有效期 7200 秒，这里在过期前 60 秒刷新。
     */
    private synchronized String getAccessToken() throws IOException {
        long now = System.currentTimeMillis();
        if (accessToken != null && now < tokenExpireAtMillis - 60000L) {
            return accessToken;
        }
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("appId", config.getQqBotAppId());
        body.put("clientSecret", config.getQqBotAppSecret());

        Http.Response response = Http.postJson(config.getQqBotTokenUrl(), null,
                MiniJson.write(body), (int) Math.min(config.getQqBotTimeoutMillis(), Integer.MAX_VALUE), proxy);
        if (!response.isSuccess()) {
            throw new IOException("获取 AccessToken 失败：" + describeError(response));
        }
        Map<String, Object> json;
        String token;
        try {
            json = MiniJson.parseObject(response.getBody());
            token = MiniJson.string(json, "access_token");
        } catch (RuntimeException e) {
            throw new IOException("获取 AccessToken 失败：响应不是合法 JSON");
        }
        if (token == null || token.isEmpty()) {
            throw new IOException("获取 AccessToken 失败：响应缺少 access_token");
        }
        long seconds = 7200L;
        Object rawExpires = json.get("expires_in");
        if (rawExpires != null) {
            try {
                seconds = Long.parseLong(String.valueOf(rawExpires).trim());
            } catch (NumberFormatException ignored) {
                // 用默认值 7200
            }
        }
        accessToken = token;
        tokenExpireAtMillis = now + seconds * 1000L;
        return token;
    }

    private void invalidateToken() {
        accessToken = null;
        tokenExpireAtMillis = 0L;
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /** 标题：{@code 【分类】标题}，两条路径（纯文本首行 / 模板 title 参数）共用。 */
    private String buildTitle(Submission submission) {
        return "【" + submission.getCategoryName() + "】" + submission.getTitle();
    }

    /** 末尾要附的链接（每条一行），超长时优先保留它们。 */
    private String linksSuffix(Submission submission) {
        StringBuilder suffix = new StringBuilder();
        for (String link : submission.getLinks()) {
            suffix.append('\n').append(link);
        }
        return suffix.toString();
    }

    /**
     * 正文主体：一行元信息 + 分隔线 + 内容。
     * <p>
     * QQ 群 / 单聊不渲染 Markdown，所以层次只能靠字符：元信息用「｜」并成一行，
     * 与正文之间用一条分隔线隔开。分类已经在标题里，这里不再重复。
     */
    private String buildBody(Submission submission) {
        StringBuilder builder = new StringBuilder(256);

        List<String> meta = new ArrayList<String>();
        String player = submission.getPlayerName();
        if (player != null && !player.isEmpty()) {
            meta.add("提交者：" + player);
        }
        String priority = submission.getPriorityName();
        if (priority != null) {
            meta.add("优先级：" + priority);
        }
        if (submission.isShowTimeInChannels()) {
            meta.add("时间：" + submission.getFormattedTime());
        }
        String server = submission.getServerInfo();
        if (submission.isShowServerInChannels() && server != null && !server.isEmpty()) {
            meta.add("服务端：" + server);
        }
        if (!meta.isEmpty()) {
            builder.append(String.join(" ｜ ", meta)).append('\n');
        }

        builder.append(SEPARATOR).append('\n');
        builder.append(submission.getBody() == null ? "" : submission.getBody());
        return builder.toString();
    }

    private static String describeSent(int groups, int users) {
        StringBuilder builder = new StringBuilder();
        if (groups > 0) {
            builder.append(groups).append(" 个群");
        }
        if (users > 0) {
            if (builder.length() > 0) {
                builder.append('、');
            }
            builder.append(users).append(" 个单聊");
        }
        return "已发送到 " + builder;
    }

    private String describeError(Http.Response response) {
        String detail = null;
        try {
            Map<String, Object> json = MiniJson.parseObject(response.getBody());
            detail = MiniJson.string(json, "message");
            if (detail == null || detail.isEmpty()) {
                detail = MiniJson.string(json, "msg");
            }
            if (detail == null || detail.isEmpty()) {
                String code = MiniJson.string(json, "code");
                if (code != null) {
                    detail = "code=" + code;
                }
            }
        } catch (RuntimeException ignored) {
            // 保留原始响应作兜底
        }
        String hint;
        switch (response.getCode()) {
            case 401:
                hint = "AccessToken 无效或已过期";
                break;
            case 403:
                hint = "机器人无权限发送（检查是否被踢出群 / 缺少主动消息权限）";
                break;
            case 404:
                hint = "openid 不存在或机器人不在该群";
                break;
            case 429:
                hint = "触发限流，或主动消息次数已用尽，稍后再试";
                break;
            default:
                hint = response.getCode() >= 500 ? "QQ 机器人服务端异常" : "请求被 QQ 机器人拒绝";
                break;
        }
        String message = hint + "（HTTP " + response.getCode() + "）";
        return detail == null || detail.isEmpty() ? message : message + "：" + detail;
    }

    private static String mask(String value) {
        if (value == null || value.length() <= 4) {
            return value == null ? "" : value;
        }
        return value.substring(0, 2) + "****" + value.substring(value.length() - 2);
    }
}
