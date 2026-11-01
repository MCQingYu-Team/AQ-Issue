package cn.aqcraft.iusse;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Level;
import java.util.logging.Logger;

import cn.aqcraft.iusse.channel.ChannelManager;
import cn.aqcraft.iusse.channel.ChannelResult;
import cn.aqcraft.iusse.channel.GitHubChannel;
import cn.aqcraft.iusse.channel.Submission;
import cn.aqcraft.iusse.config.Category;
import cn.aqcraft.iusse.config.LangConfig;
import cn.aqcraft.iusse.config.PluginConfig;
import cn.aqcraft.iusse.config.Priority;
import cn.aqcraft.iusse.github.GitHubApi;
import cn.aqcraft.iusse.platform.ConfigView;
import cn.aqcraft.iusse.platform.DialogHook;
import cn.aqcraft.iusse.platform.MiniYaml;
import cn.aqcraft.iusse.platform.Platform;
import cn.aqcraft.iusse.platform.Sender;
import cn.aqcraft.iusse.session.CooldownManager;
import cn.aqcraft.iusse.tracking.FeedbackQueue;
import cn.aqcraft.iusse.tracking.IssueTracker;
import cn.aqcraft.iusse.util.Sanitizer;
import cn.aqcraft.iusse.util.Similarity;
import cn.aqcraft.iusse.util.Text;

/**
 * AQIssue 平台无关核心：Paper 插件与各 mod 加载器共用。
 * <p>
 * 平台层只需实现 {@link Platform}/{@link Sender}，注册指令转发到
 * {@link cn.aqcraft.iusse.command.IssueCommand}，并在玩家进服时调用
 * {@link IssueTracker#flushPending(Sender)}。
 */
public class AqIssue {

    /** 重复检测的 Issue 列表缓存时间，避免每次提交都打一次 API。 */
    private static final long DUPLICATE_CACHE_MILLIS = 300000L;
    private static final long HOUR_MILLIS = 3600000L;

    private final Platform platform;
    private DialogHook dialog;

    private ConfigView config;
    private PluginConfig pluginConfig;
    private LangConfig lang;
    private CooldownManager cooldownManager;
    private GitHubApi gitHubApi;
    private ChannelManager channelManager;
    private IssueTracker issueTracker;
    private FeedbackQueue feedbackQueue;
    private Platform.TaskHandle purgeTask;

    private final Object duplicateLock = new Object();
    private volatile List<GitHubApi.IssueSummary> recentIssues;
    private volatile long recentIssuesAt;

    /** 无对话框平台上「疑似重复」后等待 /iusse confirm 的提交。 */
    private final Map<UUID, PendingSubmit> pendingConfirm = new ConcurrentHashMap<UUID, PendingSubmit>();

    public AqIssue(Platform platform) {
        this.platform = platform;
    }

    public void setDialog(DialogHook dialog) {
        this.dialog = dialog;
    }

    public boolean hasDialog() {
        return dialog != null;
    }

    public void enable() {
        reloadConfigFile();
        this.lang = new LangConfig(this);
        this.pluginConfig = new PluginConfig(this);
        this.cooldownManager = new CooldownManager();
        this.gitHubApi = new GitHubApi(this);
        this.channelManager = new ChannelManager(this);
        this.issueTracker = new IssueTracker(this);
        this.feedbackQueue = new FeedbackQueue(this);

        channelManager.reload();
        issueTracker.start();
        feedbackQueue.start();

        purgeTask = platform.repeatAsync(new Runnable() {
            @Override
            public void run() {
                cooldownManager.purge(pluginConfig.getCooldownSeconds());
            }
        }, HOUR_MILLIS, HOUR_MILLIS);

        logStartupSummary();
    }

    public void disable() {
        if (purgeTask != null) {
            purgeTask.cancel();
            purgeTask = null;
        }
        if (issueTracker != null) {
            issueTracker.stop();
        }
        if (feedbackQueue != null) {
            feedbackQueue.stop();
        }
        if (channelManager != null) {
            channelManager.stopAll();
        }
        if (cooldownManager != null) {
            cooldownManager.clear();
        }
        pendingConfirm.clear();
    }

    private void logStartupSummary() {
        getLogger().info("语言文件：" + lang.getFileName() + " (" + lang.getLocale() + ")");
        if (pluginConfig.isRepoConfigured()) {
            getLogger().info("GitHub 仓库：" + pluginConfig.getRepoUrl());
        }
        if (pluginConfig.isGitHubEnabled() && !pluginConfig.hasToken()) {
            getLogger().warning("GitHub 渠道已启用，但未填写 PAT（channels.github.token），该渠道会投递失败。");
        }
        if (!pluginConfig.isGitHubEnabled() && !pluginConfig.isDiscordEnabled() && !pluginConfig.isOneBotEnabled()) {
            getLogger().warning("未启用任何投递渠道，请在 config.yml 的 channels 段中至少开启一个。");
        }
        Platform.QqLookupInfo qq = platform.qqLookupInfo();
        getLogger().info("QQ 绑定查询：" + (qq == null ? "当前平台不支持（无 EasyBot）" : qq.detail));
    }

    /** 重新读取配置与语言文件（/iusse reload）。 */
    public void reloadAll() {
        reloadConfigFile();
        pluginConfig.load();
        lang.load();
        feedbackQueue.reschedule();
        recentIssues = null;
        recentIssuesAt = 0L;
        cooldownManager.clear();
        pendingConfirm.clear();
        channelManager.reload();
        issueTracker.reschedule();
        logStartupSummary();
    }

    // ------------------------------------------------------------------
    // 配置文件
    // ------------------------------------------------------------------

    private void reloadConfigFile() {
        this.config = loadYaml("config.yml", "config.yml");
    }

    /**
     * 读取数据目录下的 YAML；文件缺失时从 jar 复制一份，缺键回退到 jar 内置版本。
     *
     * @param fileName      数据目录中的文件名
     * @param bundledName   jar 内 aqissue/ 下的默认文件名
     */
    public ConfigView loadYaml(String fileName, String bundledName) {
        File file = new File(getDataFolder(), fileName);
        if (!file.exists()) {
            String copyFrom = resourceExists(fileName) ? fileName : bundledName;
            if (resourceExists(fileName) || fileName.equals(bundledName)) {
                saveResource(copyFrom, file);
            } else {
                getLogger().warning("jar 内未找到 " + fileName + "，将使用内置默认文本。");
            }
        }
        ConfigView defaults = new ConfigView(parseResource(bundledName), null);
        Map<String, Object> data = null;
        if (file.isFile()) {
            InputStream in = null;
            try {
                in = new FileInputStream(file);
                data = MiniYaml.parse(in);
            } catch (Exception e) {
                getLogger().log(Level.SEVERE, "读取 " + file.getPath() + " 失败，本次使用内置默认值", e);
            } finally {
                closeQuietly(in);
            }
        }
        return new ConfigView(data, defaults);
    }

    private static boolean resourceExists(String name) {
        InputStream in = openResource(name);
        closeQuietly(in);
        return in != null;
    }

    /** 打开 jar 内 aqissue/ 下的资源。 */
    public static InputStream openResource(String name) {
        return AqIssue.class.getResourceAsStream("/aqissue/" + name);
    }

    private Map<String, Object> parseResource(String name) {
        InputStream in = openResource(name);
        if (in == null) {
            return null;
        }
        try {
            return MiniYaml.parse(in);
        } catch (Exception e) {
            getLogger().log(Level.SEVERE, "解析内置 " + name + " 失败", e);
            return null;
        } finally {
            closeQuietly(in);
        }
    }

    private void saveResource(String name, File target) {
        InputStream in = openResource(name);
        if (in == null) {
            return;
        }
        OutputStream out = null;
        try {
            File parent = target.getParentFile();
            if (parent != null && !parent.exists() && !parent.mkdirs()) {
                throw new IOException("无法创建目录 " + parent);
            }
            out = new FileOutputStream(target);
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        } catch (IOException e) {
            getLogger().log(Level.WARNING, "写出默认文件 " + target.getPath() + " 失败", e);
        } finally {
            closeQuietly(in);
            closeQuietly(out);
        }
    }

    private static void closeQuietly(java.io.Closeable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (IOException ignored) {
                // 忽略
            }
        }
    }

    // ------------------------------------------------------------------
    // 消息
    // ------------------------------------------------------------------

    public void send(Sender player, String key, Object... placeholders) {
        player.sendMessage(lang.prefixed(key, placeholders));
    }

    public void sendRaw(Sender player, String message) {
        player.sendMessage(lang.prefix() + message);
    }

    // ------------------------------------------------------------------
    // 入口
    // ------------------------------------------------------------------

    /** /iusse 无参：有对话框就打开，没有就显示用法。 */
    public void openDialog(Sender player) {
        if (dialog == null) {
            for (String line : lang.usageLines()) {
                player.sendMessage(line);
            }
            return;
        }
        if (!checkCooldown(player)) {
            return;
        }
        if (channelManager.isEmpty()) {
            send(player, "submit.no-channel");
            return;
        }
        try {
            if (!dialog.open(player)) {
                for (String line : lang.usageLines()) {
                    player.sendMessage(line);
                }
            }
        } catch (Throwable throwable) {
            logError("打开反馈对话框失败", throwable);
            send(player, "dialog.unsupported");
        }
    }

    /**
     * 校验来自对话框或指令的输入，通过后开始投递。
     *
     * @return true 表示校验通过并已开始投递
     */
    public boolean submitFromInput(Sender player, String categoryId, String title, String body,
                                   String priorityRaw) {
        Category category = pluginConfig.findCategory(categoryId);
        if (category == null) {
            send(player, "general.unknown-category", "id", categoryId);
            return false;
        }
        if (channelManager.isEmpty()) {
            send(player, "submit.no-channel");
            return false;
        }
        if (!checkCooldown(player)) {
            return false;
        }

        boolean bypass = isBypassing(player);

        String cleanTitle = Text.oneLine(Text.plain(title));
        if (cleanTitle.isEmpty()) {
            send(player, "submit.title-too-short", "min", pluginConfig.getMinTitleLength());
            return false;
        }
        if (!bypass) {
            if (cleanTitle.length() < pluginConfig.getMinTitleLength()) {
                send(player, "submit.title-too-short", "min", pluginConfig.getMinTitleLength());
                return false;
            }
            if (cleanTitle.length() > pluginConfig.getMaxTitleLength()) {
                send(player, "submit.title-too-long", "max", pluginConfig.getMaxTitleLength());
                return false;
            }
        }

        String cleanBody = body == null ? "" : body.trim();
        if (cleanBody.isEmpty()) {
            send(player, "submit.body-empty");
            return false;
        }
        if (!bypass && cleanBody.length() > pluginConfig.getMaxBodyLength()) {
            send(player, "submit.body-too-long", "max", pluginConfig.getMaxBodyLength());
            return false;
        }

        boolean maskable = pluginConfig.isMaskSensitive() && category.isMaskSensitive();
        boolean maskQq = maskable && pluginConfig.isMaskQq();
        Sanitizer.Result safeTitle = Sanitizer.mask(cleanTitle, maskable, maskQq);
        Sanitizer.Result safeBody = Sanitizer.mask(cleanBody, maskable, maskQq);
        if (safeTitle.isMasked() || safeBody.isMasked()) {
            send(player, "submit.mask-notice");
        }

        return submitValidated(player, category, resolvePriority(priorityRaw),
                safeTitle.getText(), safeBody.getText());
    }

    private Priority resolvePriority(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return pluginConfig.getDefaultPriority();
        }
        Priority priority = pluginConfig.findPriority(raw);
        return priority == null ? pluginConfig.getDefaultPriority() : priority;
    }

    private boolean submitValidated(final Sender player, final Category category,
                                    final Priority priority, final String title, final String body) {
        if (!pluginConfig.isDuplicateCheck() || !gitHubApi.isAvailable()) {
            submit(player, category, priority, title, body);
            return true;
        }

        send(player, "submit.checking-duplicate");
        final UUID playerId = player.getUniqueId();
        platform.runAsync(new Runnable() {
            @Override
            public void run() {
                final GitHubApi.IssueSummary similar = findSimilar(stripTitlePrefix(title));
                platform.runSync(new Runnable() {
                    @Override
                    public void run() {
                        Sender online = platform.player(playerId);
                        if (online == null || !online.isOnline()) {
                            return;
                        }
                        if (similar == null) {
                            submit(online, category, priority, title, body);
                            return;
                        }
                        send(online, "submit.duplicate-found",
                                "number", similar.number, "title", similar.title);
                        if (dialog == null || !dialog.openDuplicate(online, category, priority, title, body,
                                similar.number, similar.title, similar.url)) {
                            pendingConfirm.put(playerId, new PendingSubmit(category, priority, title, body,
                                    System.currentTimeMillis()));
                            send(online, "submit.duplicate-confirm", "url", similar.url);
                        }
                    }
                });
            }
        });
        return true;
    }

    /**
     * /iusse confirm：确认提交上一条被判为疑似重复的反馈（无对话框平台）。
     *
     * @return false 表示没有待确认的提交
     */
    public boolean confirmPending(Sender player) {
        PendingSubmit pending = pendingConfirm.remove(player.getUniqueId());
        if (pending == null || System.currentTimeMillis() - pending.createdAt > 600000L) {
            return false;
        }
        if (!checkCooldown(player)) {
            return true;
        }
        submit(player, pending.category, pending.priority, pending.title, pending.body);
        return true;
    }

    // ------------------------------------------------------------------
    // 重复检测
    // ------------------------------------------------------------------

    private GitHubApi.IssueSummary findSimilar(String title) {
        String normalized = Similarity.normalize(title);
        if (normalized.isEmpty()) {
            return null;
        }
        List<GitHubApi.IssueSummary> issues = recentIssues();
        double threshold = pluginConfig.getDuplicateThreshold();

        GitHubApi.IssueSummary best = null;
        double bestScore = 0.0D;
        for (GitHubApi.IssueSummary issue : issues) {
            if (issue.number <= 0) {
                continue;
            }
            String other = Similarity.normalize(issue.title);
            if (!Similarity.isSimilar(normalized, other, threshold)) {
                continue;
            }
            double score = Similarity.dice(normalized, other);
            if (score >= bestScore) {
                bestScore = score;
                best = issue;
            }
        }
        return best;
    }

    private List<GitHubApi.IssueSummary> recentIssues() {
        List<GitHubApi.IssueSummary> cached = recentIssues;
        if (cached != null && System.currentTimeMillis() - recentIssuesAt < DUPLICATE_CACHE_MILLIS) {
            return cached;
        }
        synchronized (duplicateLock) {
            cached = recentIssues;
            if (cached != null && System.currentTimeMillis() - recentIssuesAt < DUPLICATE_CACHE_MILLIS) {
                return cached;
            }
            List<GitHubApi.IssueSummary> fetched;
            try {
                fetched = gitHubApi.listIssues("open", 50);
            } catch (Exception e) {
                getLogger().fine("读取已有反馈列表失败，本次跳过重复检测：" + e.getMessage());
                fetched = Collections.emptyList();
            }
            recentIssues = fetched;
            recentIssuesAt = System.currentTimeMillis();
            return fetched;
        }
    }

    private String stripTitlePrefix(String title) {
        if (title == null) {
            return "";
        }
        String prefix = pluginConfig.getTitlePrefix();
        if (!prefix.isEmpty() && title.startsWith(prefix)) {
            return title.substring(prefix.length()).trim();
        }
        return title.trim();
    }

    public boolean isBypassing(Sender player) {
        String permission = pluginConfig.getBypassPermission();
        return !permission.isEmpty() && player.hasPermission(permission);
    }

    public boolean checkCooldown(Sender player) {
        if (isBypassing(player)) {
            return true;
        }
        long remaining = cooldownManager.remaining(player.getUniqueId(), pluginConfig.getCooldownSeconds());
        if (remaining > 0) {
            send(player, "submit.cooldown", "seconds", remaining);
            return false;
        }
        return true;
    }

    // ------------------------------------------------------------------
    // 投递
    // ------------------------------------------------------------------

    public Submission buildSubmission(String playerName, String playerUuid, Category category,
                                      Priority priority, String title, String body) {
        Priority effective = priority == null ? pluginConfig.getDefaultPriority() : priority;
        boolean withPlayer = pluginConfig.isIncludePlayerInfo();
        String fallbackLink = pluginConfig.isGitHubEnabled() && pluginConfig.isRepoConfigured()
                ? pluginConfig.getRepoUrl() : null;
        Submission submission = new Submission(
                withPlayer ? playerName : null,
                withPlayer ? playerUuid : null,
                category.getId(),
                Text.plain(category.getName()),
                collectLabels(category, effective),
                Text.oneLine(pluginConfig.getTitlePrefix() + title),
                body,
                pluginConfig.isIncludeServerInfo() ? platform.serverDescription() : null,
                new Date(),
                fallbackLink);
        submission.setChannelExtras(pluginConfig.isShowServerInChannels(),
                pluginConfig.isShowTimeInChannels());
        submission.setPriorityName(effective.hasLabel() ? Text.plain(effective.getName()) : null);
        return submission;
    }

    public void submit(final Sender player, final Category category, final Priority priority,
                       final String title, final String body) {
        send(player, "submit.submitting");

        final Submission submission = buildSubmission(player.getName(), player.getUniqueId().toString(),
                category, priority, title, body);
        final UUID playerId = player.getUniqueId();
        final String playerName = player.getName();
        channelManager.submitAll(submission, new ChannelManager.Callback() {
            @Override
            public void accept(List<ChannelResult> results) {
                handleResults(playerId, playerName, category, priority, submission, results);
            }
        });
    }

    private void handleResults(UUID playerId, String playerName, Category category, Priority priority,
                               Submission submission, List<ChannelResult> results) {
        boolean anySuccess = false;
        boolean queued = false;
        StringBuilder log = new StringBuilder();
        for (ChannelResult result : results) {
            if (result.isSuccess()) {
                anySuccess = true;
            }
            if (log.length() > 0) {
                log.append("；");
            }
            log.append(result.getDisplayName()).append(result.isSuccess() ? " 成功" : " 失败")
                    .append('(').append(result.getDetail()).append(')');
        }

        if (anySuccess) {
            cooldownManager.markSubmitted(playerId);
            trackIssue(submission, results);
        } else if (!results.isEmpty()) {
            queued = feedbackQueue.enqueue(playerId.toString(), playerName,
                    category.getId(), submission.getCategoryName(),
                    priority == null ? "" : priority.getId(),
                    stripTitlePrefix(submission.getTitle()), submission.getBody());
        }
        getLogger().info("玩家 " + playerName + "，分类 " + category.getId() + " -> " + log);

        Sender player = platform.player(playerId);
        if (player == null || !player.isOnline()) {
            return;
        }
        if (results.isEmpty()) {
            send(player, "submit.no-channel");
            return;
        }

        player.sendMessage(lang.prefixed(anySuccess ? "submit.result-header-success" : "submit.all-failed"));
        for (ChannelResult result : results) {
            player.sendMessage(lang.text(result.isSuccess() ? "submit.result-line-ok" : "submit.result-line-fail",
                    "channel", result.getDisplayName(),
                    "detail", result.getDetail()));
        }
        if (queued) {
            send(player, "submit.queue-failed");
        }
    }

    public void trackIssue(Submission submission, List<ChannelResult> results) {
        if (submission == null || !pluginConfig.isTrackingEnabled()) {
            return;
        }
        for (ChannelResult result : results) {
            if (!result.isSuccess() || !GitHubChannel.ID.equals(result.getChannelId())) {
                continue;
            }
            String link = result.getLink();
            int number = parseIssueNumber(link);
            if (number > 0) {
                issueTracker.track(number, link,
                        submission.getPlayerUuid(), submission.getPlayerName(),
                        submission.getTitle(), submission.getCategoryName(),
                        submission.getPriorityName());
            }
        }
    }

    private static int parseIssueNumber(String link) {
        if (link == null) {
            return 0;
        }
        int index = link.lastIndexOf('/');
        if (index < 0 || index == link.length() - 1) {
            return 0;
        }
        try {
            return Integer.parseInt(link.substring(index + 1).trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private List<String> collectLabels(Category category, Priority priority) {
        Set<String> merged = new LinkedHashSet<String>();
        for (String label : pluginConfig.getLabels()) {
            if (label != null && !label.trim().isEmpty()) {
                merged.add(label.trim());
            }
        }
        for (String label : category.getLabels()) {
            if (label != null && !label.trim().isEmpty()) {
                merged.add(label.trim());
            }
        }
        if (priority != null && priority.hasLabel()) {
            merged.add(priority.getLabel());
        }
        return new ArrayList<String>(merged);
    }

    // ------------------------------------------------------------------
    // getter
    // ------------------------------------------------------------------

    public Platform getPlatform() {
        return platform;
    }

    public Logger getLogger() {
        return platform.logger();
    }

    public File getDataFolder() {
        return platform.dataFolder();
    }

    public String getVersion() {
        return platform.version();
    }

    /** config.yml 视图（缺键回退 jar 内置默认值）。 */
    public ConfigView getConfig() {
        return config;
    }

    public PluginConfig getPluginConfig() {
        return pluginConfig;
    }

    public LangConfig getLang() {
        return lang;
    }

    public ChannelManager getChannelManager() {
        return channelManager;
    }

    public GitHubApi getGitHubApi() {
        return gitHubApi;
    }

    public IssueTracker getIssueTracker() {
        return issueTracker;
    }

    public FeedbackQueue getFeedbackQueue() {
        return feedbackQueue;
    }

    public void logError(String message, Throwable throwable) {
        getLogger().log(Level.SEVERE, message, throwable);
    }

    private static final class PendingSubmit {
        final Category category;
        final Priority priority;
        final String title;
        final String body;
        final long createdAt;

        PendingSubmit(Category category, Priority priority, String title, String body, long createdAt) {
            this.category = category;
            this.priority = priority;
            this.title = title;
            this.body = body;
            this.createdAt = createdAt;
        }
    }
}
