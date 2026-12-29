package com.nordfjell.nordqueue;

import com.google.inject.Inject;
import com.velocitypowered.api.command.CommandMeta;
import com.velocitypowered.api.command.CommandSource;
import com.velocitypowered.api.command.SimpleCommand;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PostLoginEvent;
import com.velocitypowered.api.event.connection.PreLoginEvent;
import com.velocitypowered.api.event.player.KickedFromServerEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyPingEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.Plugin;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerPing;
import com.velocitypowered.api.scheduler.ScheduledTask;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.kyori.adventure.title.Title;
import org.slf4j.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

@Plugin(
        id = "nordqueue",
        name = "NordQueue",
        version = "2.0.10",
        description = "Lightweight queue and backend failover for Nord Fjell",
        authors = {"Nord Fjell"})
public final class NordQueuePlugin {
    private final ProxyServer proxy;
    private final Logger logger;
    private final Path dataDirectory;
    private final MiniMessage miniMessage = MiniMessage.miniMessage();
    private final PlainTextComponentSerializer plainText = PlainTextComponentSerializer.plainText();
    private final QueueState<Player> queueState = new QueueState<>();
    private final Object taskLock = new Object();
    private final ConcurrentHashMap<QueueState.Attempt<Player>, ScheduledTask> attemptTimeouts =
            new ConcurrentHashMap<>();
    private final Object priorityUpdateLock = new Object();
    private final PriorityPlayerStore priorityStore;
    private volatile PriorityPlayerStore.Snapshot priorityPlayers =
            new PriorityPlayerStore.Snapshot(java.util.Set.of(), java.util.Set.of());
    private final AtomicLong taskGeneration = new AtomicLong();
    private volatile boolean stopping;

    private volatile Settings settings = Settings.defaults();
    private ScheduledTask displayTask;
    private ScheduledTask transferTask;
    private volatile BanDatabaseReader banReader;
    private ScheduledExecutorService banReaderWorker;
    private QueueNoticeFeature notices;
    private QueueTabFeature queueTab;
    private QueueActionBarFeature actionBar;
    private final Object admissionHistoryLock = new Object();
    private final Deque<Long> admissionHistory = new ArrayDeque<>();
    private String reportedBanProblem = "";
    private final AtomicBoolean settingsReloadPending = new AtomicBoolean();

    @Inject
    public NordQueuePlugin(ProxyServer proxy, Logger logger, @DataDirectory Path dataDirectory) {
        this.proxy = proxy;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
        this.priorityStore = new PriorityPlayerStore(dataDirectory.resolve("priority.db"));
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        reloadSettings();
        configureBanReader();
        notices =
                new QueueNoticeFeature(
                        this, proxy, logger, dataDirectory.resolve("notice.properties"));
        queueTab =
                new QueueTabFeature(this, proxy, logger, dataDirectory.resolve("tab.properties"));
        actionBar =
                new QueueActionBarFeature(
                        this, proxy, logger, dataDirectory.resolve("actionbar.properties"));
        notices.start();
        queueTab.start();
        actionBar.start();
        registerCommands();
        startTasks();
        logger.info("NordQueue enabled: {} -> {}", settings.queueServer, settings.mainServer);
    }

    @Subscribe
    public void onPreLogin(PreLoginEvent event) {
        Settings config = settings;
        int protocol = event.getConnection().getProtocolVersion().getProtocol();
        if (event.getResult().isAllowed()
                && protocol >= 0
                && (protocol < config.minimumClientProtocol
                        || protocol > config.maximumClientProtocol)) {
            event.setResult(
                    PreLoginEvent.PreLoginComponentResult.denied(
                            miniMessage.deserialize(
                                    config.incompatibleClientMessage,
                                    Placeholder.unparsed(
                                            "versions", config.supportedClientVersions))));
        }
    }

    @Subscribe
    public void onPostLogin(PostLoginEvent event) {
        queueState.begin(event.getPlayer().getUniqueId(), event.getPlayer());
        if (activeBan(event.getPlayer()).isEmpty()) enqueue(event.getPlayer());
    }

    @Subscribe
    public void onDisconnect(DisconnectEvent event) {
        if (notices != null) notices.disconnected(event.getPlayer());
        if (queueTab != null) queueTab.disconnected(event.getPlayer());
        synchronized (queueState) {
            QueueState.Attempt<Player> attempt = queueState.pending();
            if (queueState.end(event.getPlayer().getUniqueId(), event.getPlayer())
                    && attempt != null
                    && attempt.session.owner == event.getPlayer()) cancelTimeout(attempt);
        }
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        synchronized (taskLock) {
            stopping = true;
            taskGeneration.incrementAndGet();
            if (displayTask != null) displayTask.cancel();
            if (transferTask != null) transferTask.cancel();
            queueState.close();
            attemptTimeouts.values().forEach(ScheduledTask::cancel);
            attemptTimeouts.clear();
            if (notices != null) notices.stop();
            if (queueTab != null) queueTab.stop();
            if (actionBar != null) actionBar.stop();
            BanDatabaseReader reader = banReader;
            if (reader != null) reader.close();
            if (banReaderWorker != null) banReaderWorker.shutdownNow();
        }
    }

    @Subscribe
    public void onKickedFromServer(KickedFromServerEvent event) {
        if (!event.getServer().getServerInfo().getName().equalsIgnoreCase(settings.mainServer))
            return;
        if (!isCurrent(event.getPlayer())) return;
        String reason = event.getServerKickReason().map(plainText::serialize).orElse("");
        if (AuthenticationDisconnects.terminal(reason)) {
            remove(event.getPlayer());
            Component message =
                    event.getServerKickReason()
                            .orElseGet(
                                    () ->
                                            component(
                                                    "<red>Authentication timed out. Reconnect and use /login before chatting.</red>"));
            event.setResult(KickedFromServerEvent.DisconnectPlayer.create(message));
            return;
        }
        // Ordinary backend failures return existing players to limbo. A failed transfer
        // from limbo stays there and the connection future applies the retry backoff.
        proxy.getServer(settings.queueServer)
                .ifPresent(
                        queue -> {
                            Component message =
                                    event.getServerKickReason()
                                            .orElse(Component.text("Main server is unavailable."));
                            if (isOnServer(event.getPlayer(), settings.queueServer)) {
                                event.setResult(KickedFromServerEvent.Notify.create(message));
                            } else {
                                event.setResult(
                                        KickedFromServerEvent.RedirectPlayer.create(
                                                queue, message));
                            }
                        });
    }

    @Subscribe
    public void onServerPostConnect(ServerPostConnectEvent event) {
        Player player = event.getPlayer();
        if (!isCurrent(player)) return;
        String current = currentServerName(player).orElse("");
        if (notices != null) notices.connected(player);
        if (queueTab != null)
            queueTab.connected(player, current.equalsIgnoreCase(settings.queueServer));
        if (current.equalsIgnoreCase(settings.queueServer)) {
            activeBan(player)
                    .ifPresentOrElse(ban -> showBanNotice(player, ban), () -> enqueue(player));
        } else if (current.equalsIgnoreCase(settings.mainServer)) {
            arrivedAtMain(player);
        }
    }

    private void arrivedAtMain(Player player) {
        Optional<SuspendedBan> ban = activeBan(player);
        if (ban.isPresent() || !banAdmissionReady()) {
            remove(player);
            proxy.getServer(settings.queueServer)
                    .ifPresentOrElse(
                            queue -> player.createConnectionRequest(queue).fireAndForget(),
                            () ->
                                    player.disconnect(
                                            ban.map(this::banMessage)
                                                    .orElse(
                                                            Component.text(
                                                                    "Ban checks are temporarily unavailable."))));
            return;
        }
        QueueState.Attempt<Player> completed = queueState.arrived(session(player));
        if (completed != null) {
            cancelTimeout(completed);
            if (queueState.priority(completed) && queueState.markAdmissionCounted(completed))
                recordPrioritySkip();
        }
        player.clearTitle();
    }

    @Subscribe(priority = Short.MIN_VALUE)
    public void onServerPreConnect(ServerPreConnectEvent event) {
        Optional<RegisteredServer> destination = event.getResult().getServer();
        if (destination.isEmpty()
                || !destination
                        .get()
                        .getServerInfo()
                        .getName()
                        .equalsIgnoreCase(settings.mainServer)) return;
        if (!isCurrent(event.getPlayer())) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            return;
        }
        if (!banAdmissionReady()) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            event.getPlayer()
                    .sendActionBar(
                            Component.text(
                                    "Ban checks are temporarily synchronizing. Please wait."));
            return;
        }
        Optional<SuspendedBan> ban = activeBan(event.getPlayer());
        if (ban.isPresent()) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            showBanNotice(event.getPlayer(), ban.get());
            return;
        }
        if (!isOnServer(event.getPlayer(), settings.mainServer)
                && !queueState.consumeAdmission(session(event.getPlayer()), settings.mainServer)) {
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            event.getPlayer().sendActionBar(component(settings.waitMessage));
        }
    }

    @Subscribe
    public void onProxyPing(ProxyPingEvent event) {
        int inGame =
                proxy.getServer(settings.mainServer)
                        .map(server -> server.getPlayersConnected().size())
                        .orElse(0);
        QueueSnapshot snapshot = snapshot();
        int regular = snapshot.regularSize();
        int priority = snapshot.prioritySize();
        int total = inGame + regular + priority;
        List<ServerPing.SamplePlayer> sample =
                List.of(
                        sample("§6In-game: §f" + inGame, "nordfjell-ingame"),
                        sample("§6Queue: §f" + regular, "nordfjell-queue"),
                        sample("§6Priority queue: §f" + priority, "nordfjell-priority"),
                        sample("§7... total " + total + " ...", "nordfjell-total"));
        event.setPing(
                event.getPing()
                        .asBuilder()
                        .onlinePlayers(total)
                        .maximumPlayers(1)
                        .samplePlayers(sample)
                        .build());
    }

    private static ServerPing.SamplePlayer sample(String text, String id) {
        return new ServerPing.SamplePlayer(
                text, UUID.nameUUIDFromBytes(id.getBytes(StandardCharsets.UTF_8)));
    }

    public boolean isQueued(UUID uuid) {
        return queueState.contains(uuid);
    }

    public boolean isPriorityQueued(UUID uuid) {
        return queueState.priority(uuid);
    }

    public int position(UUID uuid) {
        return snapshot().position(uuid);
    }

    public int priorityQueueSize() {
        return queueState.prioritySize();
    }

    public int regularQueueSize() {
        return queueState.regularSize();
    }

    public QueueSnapshot snapshot() {
        return queueState.snapshot();
    }

    public String queueServerName() {
        return settings.queueServer;
    }

    int skippedLastHour() {
        long cutoff = nowMillis() - TimeUnit.HOURS.toMillis(1);
        synchronized (admissionHistoryLock) {
            while (!admissionHistory.isEmpty() && admissionHistory.peekFirst() < cutoff)
                admissionHistory.removeFirst();
            return admissionHistory.size();
        }
    }

    private void recordPrioritySkip() {
        synchronized (admissionHistoryLock) {
            admissionHistory.addLast(nowMillis());
        }
    }

    private void enqueue(Player player) {
        if (activeBan(player).isPresent()) return;
        queueState.enqueue(session(player), isPriorityPlayer(player), nowMillis());
    }

    private void enqueueRegular(Player player) {
        if (activeBan(player).isPresent()) return;
        queueState.enqueue(session(player), false, nowMillis());
    }

    private boolean isPriorityPlayer(Player player) {
        PriorityPlayerStore.Snapshot priorities = priorityPlayers;
        return priorities.uuids().contains(player.getUniqueId())
                || priorities.names().contains(player.getUsername().toLowerCase(Locale.ROOT));
    }

    private void remove(Player player) {
        queueState.removeQueued(session(player));
    }

    private QueueState.Session<Player> session(Player player) {
        return queueState.find(player.getUniqueId(), player);
    }

    private boolean isCurrent(Player player) {
        return player.isActive() && session(player) != null;
    }

    private static long nowMillis() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }

    private void startTasks() {
        synchronized (taskLock) {
            if (stopping) return;
            long generation = taskGeneration.incrementAndGet();
            if (displayTask != null) displayTask.cancel();
            if (transferTask != null) transferTask.cancel();
            displayTask =
                    proxy.getScheduler()
                            .buildTask(
                                    this,
                                    () -> {
                                        if (!stopping && generation == taskGeneration.get())
                                            updateTitles();
                                    })
                            .delay(500, TimeUnit.MILLISECONDS)
                            .repeat(settings.displayIntervalMillis, TimeUnit.MILLISECONDS)
                            .schedule();
            transferTask =
                    proxy.getScheduler()
                            .buildTask(this, () -> tryTransfer(generation))
                            .delay(1, TimeUnit.SECONDS)
                            .repeat(settings.transferIntervalSeconds, TimeUnit.SECONDS)
                            .schedule();
        }
    }

    private final QueueRenderCache<Title> titles = new QueueRenderCache<>();

    private void updateTitles() {
        Settings config = settings;
        refreshBans();
        QueueSnapshot snapshot = snapshot();
        var frame = titles.frame(snapshot, config, 0, 0);
        for (UUID id : snapshot.orderedIds()) {
            Player player = proxy.getPlayer(id).orElse(null);
            if (player == null
                    || !isCurrent(player)
                    || !isQueued(id)
                    || !isOnServer(player, config.queueServer)) continue;
            player.showTitle(frame.computeIfAbsent(id, key -> queueTitle(snapshot, key, config)));
        }
    }

    private Title queueTitle(QueueSnapshot snapshot, UUID id, Settings config) {
        int position = snapshot.position(id);
        boolean first = position == 1;
        boolean priority = snapshot.isPriority(id);
        String title =
                priority
                        ? (first ? config.priorityFirstTitle : config.priorityPositionTitle)
                        : (first ? config.firstTitle : config.positionTitle);
        String subtitle =
                priority
                        ? config.prioritySubtitle
                        : first ? config.firstSubtitle : config.positionSubtitle;
        var tags =
                TagResolver.resolver(
                        Placeholder.unparsed("position", Integer.toString(position)),
                        Placeholder.unparsed("size", Integer.toString(snapshot.size())),
                        Placeholder.unparsed(
                                "regular_size", Integer.toString(snapshot.regularSize())),
                        Placeholder.unparsed(
                                "priority_size", Integer.toString(snapshot.prioritySize())));
        return centeredText(
                miniMessage.deserialize(title, tags),
                miniMessage.deserialize(subtitle, tags),
                config);
    }

    private void tryTransfer(long generation) {
        Transfer transfer = reserveTransfer(generation);
        if (transfer == null) return;
        synchronized (taskLock) {
            QueueState.Attempt<Player> attempt = transfer.attempt();
            if (stopping || !queueState.relevant(attempt)) {
                queueState.finish(attempt, false, nowMillis(), 0);
                return;
            }
            connect(transfer);
        }
    }

    private record Transfer(
            QueueState.Attempt<Player> attempt, RegisteredServer main, Settings config) {}

    private Transfer reserveTransfer(long generation) {
        synchronized (taskLock) {
            if (stopping || generation != taskGeneration.get() || !banAdmissionReady()) return null;
            Settings config = settings;
            RegisteredServer main = proxy.getServer(config.mainServer).orElse(null);
            if (main == null) return null;
            queueState.prune(Player::isActive);
            var attempt =
                    queueState.select(
                            () -> main.getPlayersConnected().size(),
                            config.mainCapacity,
                            nowMillis(),
                            TimeUnit.SECONDS.toMillis(config.minimumWaitSeconds),
                            TimeUnit.SECONDS.toMillis(config.transferIntervalSeconds),
                            config.mainServer,
                            player ->
                                    isOnServer(player, config.queueServer)
                                            && activeBan(player).isEmpty());
            return attempt == null ? null : new Transfer(attempt, main, config);
        }
    }

    private void connect(Transfer transfer) {
        var attempt = transfer.attempt();
        Player player = attempt.session.owner;
        Settings config = transfer.config();
        try {
            ScheduledTask timeout =
                    proxy.getScheduler()
                            .buildTask(this, () -> expireTransfer(attempt))
                            .delay(config.connectionAttemptTimeoutSeconds, TimeUnit.SECONDS)
                            .schedule();
            attemptTimeouts.put(attempt, timeout);
            player.sendActionBar(component(config.connectingMessage));
            player.createConnectionRequest(transfer.main())
                    .connect()
                    .whenComplete((result, error) -> finishTransfer(transfer, result, error));
        } catch (RuntimeException exception) {
            queueState.finish(
                    attempt,
                    false,
                    nowMillis(),
                    TimeUnit.SECONDS.toMillis(config.failedRetrySeconds));
            cancelTimeout(attempt);
            logger.warn("Could not start a queued backend connection", exception);
        }
    }

    private void expireTransfer(QueueState.Attempt<Player> attempt) {
        Player player = attempt.session.owner;
        synchronized (taskLock) {
            if (queueState.expire(attempt)) {
                logger.warn(
                        "Backend connection attempt timed out for {}; disconnecting the old session",
                        player.getUsername());
                player.disconnect(
                        Component.text(
                                "Connection to the main server timed out. Please reconnect."));
            }
            cancelTimeout(attempt);
        }
    }

    private void finishTransfer(
            Transfer transfer, ConnectionRequestBuilder.Result result, Throwable throwable) {
        var attempt = transfer.attempt();
        Settings config = transfer.config();
        if (throwable == null
                && result != null
                && result.getStatus() == ConnectionRequestBuilder.Status.CONNECTION_CANCELLED
                && queueState.admissionConsumed(attempt)
                && queueState.relevant(attempt)) {
            // Another request for this same player may have consumed the admission.
            // Keep its reservation until arrival/disconnect/watchdog, not until this cancellation.
            return;
        }
        boolean successful = throwable == null && result != null && result.isSuccessful();
        if (queueState.finish(
                attempt,
                successful,
                nowMillis(),
                TimeUnit.SECONDS.toMillis(config.failedRetrySeconds))) {
            cancelTimeout(attempt);
            if (successful
                    && queueState.priority(attempt)
                    && queueState.markAdmissionCounted(attempt)) recordPrioritySkip();
        }
    }

    private void cancelTimeout(QueueState.Attempt<Player> attempt) {
        ScheduledTask task = attemptTimeouts.remove(attempt);
        if (task != null) task.cancel();
    }

    private boolean isOnServer(Player player, String name) {
        return currentServerName(player).map(server -> server.equalsIgnoreCase(name)).orElse(false);
    }

    private Optional<String> currentServerName(Player player) {
        return player.getCurrentServer().map(connection -> connection.getServerInfo().getName());
    }

    private Component component(String template) {
        return miniMessage.deserialize(template);
    }

    private Optional<SuspendedBan> activeBan(Player player) {
        BanDatabaseReader reader = banReader;
        return reader == null ? Optional.empty() : reader.active(player.getUsername());
    }

    private boolean banAdmissionReady() {
        BanDatabaseReader reader = banReader;
        return reader == null || reader.ready();
    }

    private void refreshBans() {
        reportBanHealth();
        for (Player player : proxy.getAllPlayers()) {
            if (!isCurrent(player)) continue;
            Optional<SuspendedBan> active = activeBan(player);
            if (active.isPresent()) enforceBan(player, active.get());
            else if (queueState.hasBanNotice(session(player))) releaseBan(player);
        }
    }

    private void reportBanHealth() {
        BanDatabaseReader reader = banReader;
        String problem = reader == null ? "" : reader.problem();
        if (!problem.equals(reportedBanProblem)) {
            if (problem.isEmpty())
                logger.info("NordBans database reader recovered; main admission is available.");
            else
                logger.error(
                        "NordBans database unavailable ({}); main admission is closed.", problem);
            reportedBanProblem = problem;
        }
    }

    private void enforceBan(Player player, SuspendedBan ban) {
        showBanNotice(player, ban);
        if (isOnServer(player, settings.mainServer))
            proxy.getServer(settings.queueServer)
                    .ifPresent(queue -> player.createConnectionRequest(queue).fireAndForget());
    }

    private void releaseBan(Player player) {
        // Use the exact active connection, not a name lookup that can target a replacement session.
        synchronized (queueState) {
            if (!isCurrent(player) || activeBan(player).isPresent()) return;
            queueState.clearBanNotice(session(player));
            player.clearTitle();
            if (isOnServer(player, settings.queueServer)) {
                player.sendMessage(component(settings.banExpiredMessage));
                enqueueRegular(player);
            }
        }
    }

    private void showBanNotice(Player player, SuspendedBan ban) {
        if (!isCurrent(player)) return;
        remove(player);
        showBanTitle(player, ban);
        if (queueState.markBanNotice(session(player))) player.sendMessage(banMessage(ban));
    }

    private void showBanTitle(Player player, SuspendedBan ban) {
        String remaining = formatRemaining(ban.remainingMillis(System.currentTimeMillis()));
        Component title =
                miniMessage.deserialize(
                        settings.banTitle,
                        Placeholder.unparsed("reason", ban.reason()),
                        Placeholder.unparsed("remaining", remaining));
        Component subtitle =
                miniMessage.deserialize(
                        settings.banSubtitle,
                        Placeholder.unparsed("reason", ban.reason()),
                        Placeholder.unparsed("remaining", remaining));
        player.showTitle(centeredText(title, subtitle, settings));
    }

    private static Title centeredText(Component title, Component subtitle, Settings settings) {
        Component displayedTitle = title;
        Component displayedSubtitle = subtitle;
        if (settings.centerTextSize == CenterTextSize.SMALL) {
            displayedTitle = Component.empty();
            displayedSubtitle = title.append(Component.space()).append(subtitle);
        }
        return Title.title(
                displayedTitle,
                displayedSubtitle,
                Title.Times.times(
                        Duration.ZERO, Duration.ofMillis(settings.titleStayMillis), Duration.ZERO));
    }

    private Component banMessage(SuspendedBan ban) {
        return miniMessage.deserialize(
                settings.banMessage,
                Placeholder.unparsed("reason", ban.reason()),
                Placeholder.unparsed(
                        "remaining",
                        formatRemaining(ban.remainingMillis(System.currentTimeMillis()))));
    }

    private static String formatRemaining(long remainingMillis) {
        long minutes = Math.max(1L, (remainingMillis + 59_999L) / 60_000L);
        long days = minutes / (24L * 60L);
        minutes %= 24L * 60L;
        long hours = minutes / 60L;
        minutes %= 60L;
        List<String> parts = new ArrayList<>(3);
        if (days > 0) parts.add(days + "d");
        if (hours > 0) parts.add(hours + "h");
        if (minutes > 0 || parts.isEmpty()) parts.add(minutes + "m");
        return String.join(" ", parts);
    }

    private void registerCommands() {
        CommandMeta meta =
                proxy.getCommandManager()
                        .metaBuilder("queue")
                        .aliases("qposition")
                        .plugin(this)
                        .build();
        proxy.getCommandManager().register(meta, new QueueCommand());

        CommandMeta adminMeta =
                proxy.getCommandManager().metaBuilder("nordqueue").plugin(this).build();
        proxy.getCommandManager().register(adminMeta, new AdminCommand());
    }

    private boolean reloadSettings() {
        try {
            Files.createDirectories(dataDirectory);
            Path config = dataDirectory.resolve("config.properties");
            Properties properties = new Properties();
            if (Files.exists(config)) {
                try (InputStream input = Files.newInputStream(config)) {
                    properties.load(input);
                }
            }
            Settings defaults = Settings.defaults();
            putDefault(properties, "queue-server", defaults.queueServer);
            putDefault(properties, "main-server", defaults.mainServer);
            putDefault(properties, "main-capacity", Integer.toString(defaults.mainCapacity));
            putDefault(
                    properties, "minimum-wait-seconds", Long.toString(defaults.minimumWaitSeconds));
            putDefault(
                    properties,
                    "transfer-interval-seconds",
                    Long.toString(defaults.transferIntervalSeconds));
            putDefault(
                    properties, "failed-retry-seconds", Long.toString(defaults.failedRetrySeconds));
            putDefault(
                    properties,
                    "connection-attempt-timeout-seconds",
                    Long.toString(defaults.connectionAttemptTimeoutSeconds));
            putDefault(
                    properties,
                    "display-interval-millis",
                    Long.toString(defaults.displayIntervalMillis));
            putDefault(properties, "title-stay-millis", Long.toString(defaults.titleStayMillis));
            putDefault(properties, "center-text-size", defaults.centerTextSize.configValue);
            putDefault(properties, "first-title", defaults.firstTitle);
            putDefault(properties, "first-subtitle", defaults.firstSubtitle);
            putDefault(properties, "priority-first-title", defaults.priorityFirstTitle);
            putDefault(properties, "priority-position-title", defaults.priorityPositionTitle);
            putDefault(properties, "priority-subtitle", defaults.prioritySubtitle);
            putDefault(properties, "position-title", defaults.positionTitle);
            putDefault(properties, "position-subtitle", defaults.positionSubtitle);
            putDefault(properties, "connecting-message", defaults.connectingMessage);
            putDefault(properties, "wait-message", defaults.waitMessage);
            putDefault(properties, "ban-title", defaults.banTitle);
            putDefault(properties, "ban-subtitle", defaults.banSubtitle);
            putDefault(properties, "ban-message", defaults.banMessage);
            putDefault(properties, "ban-expired-message", defaults.banExpiredMessage);
            putDefault(properties, "nordbans-database-path", defaults.nordBansDatabasePath);
            putDefault(
                    properties,
                    "minimum-client-protocol",
                    Integer.toString(defaults.minimumClientProtocol));
            putDefault(
                    properties,
                    "maximum-client-protocol",
                    Integer.toString(defaults.maximumClientProtocol));
            putDefault(properties, "supported-client-versions", defaults.supportedClientVersions);
            putDefault(
                    properties, "incompatible-client-message", defaults.incompatibleClientMessage);
            try (OutputStream output = Files.newOutputStream(config)) {
                properties.store(
                        output, "NordQueue configuration. MiniMessage formatting is supported.");
            }
            Settings loaded = Settings.from(properties);
            if (loaded.mainServer.isEmpty()
                    || loaded.queueServer.isEmpty()
                    || loaded.mainServer.equalsIgnoreCase(loaded.queueServer)) {
                throw new IllegalArgumentException("Main and queue must name distinct servers");
            }
            if ((!loaded.mainServer.equalsIgnoreCase(settings.mainServer)
                            || !loaded.queueServer.equalsIgnoreCase(settings.queueServer))
                    && !proxy.getAllPlayers().isEmpty()) {
                throw new IllegalArgumentException(
                        "Changing server names with connected players requires a proxy restart");
            }
            synchronized (priorityUpdateLock) {
                PriorityPlayerStore.Snapshot priorities = priorityStore.load();
                synchronized (taskLock) {
                    settings = loaded;
                    priorityPlayers = priorities;
                    queueState.rebalance(this::isPriorityPlayer);
                }
                logger.info("Loaded {} priority player entries", priorities.size());
            }
            return true;
        } catch (IOException | RuntimeException exception) {
            logger.error(
                    "Could not load NordQueue configuration; keeping previous settings", exception);
            return false;
        }
    }

    private void configureBanReader() {
        String configured = settings.nordBansDatabasePath.trim();
        BanDatabaseReader previous = banReader;
        if (configured.isEmpty()) {
            banReader = null;
            if (previous != null) previous.close();
            return;
        }
        Path path = Path.of(configured);
        if (!path.isAbsolute()) path = dataDirectory.resolve(path).normalize();
        BanDatabaseReader next = new BanDatabaseReader(path);
        next.refresh();
        banReader = next;
        if (previous != null) previous.close();
        if (banReaderWorker == null) {
            banReaderWorker =
                    Executors.newSingleThreadScheduledExecutor(
                            task -> {
                                Thread thread = new Thread(task, "NordQueue-ban-reader");
                                thread.setDaemon(true);
                                return thread;
                            });
            banReaderWorker.scheduleWithFixedDelay(
                    () -> {
                        BanDatabaseReader active = banReader;
                        if (active != null) active.refresh();
                    },
                    250,
                    250,
                    TimeUnit.MILLISECONDS);
        }
    }

    private static void putDefault(Properties properties, String key, String value) {
        properties.putIfAbsent(key, value);
    }

    private final class QueueCommand implements SimpleCommand {
        @Override
        public void execute(Invocation invocation) {
            CommandSource source = invocation.source();
            if (!(source instanceof Player player)) {
                source.sendPlainMessage("This command is only available to players.");
                return;
            }
            int position = position(player.getUniqueId());
            Optional<SuspendedBan> ban = activeBan(player);
            if (ban.isPresent()) {
                source.sendMessage(banMessage(ban.get()));
                return;
            }
            if (position <= 0) {
                source.sendRichMessage("<green>You are connected to the main server.</green>");
                return;
            }
            String queueName = isPriorityQueued(player.getUniqueId()) ? "priority queue" : "queue";
            source.sendRichMessage(
                    "<gold>Position in "
                            + queueName
                            + ": <yellow>"
                            + position
                            + "</yellow></gold> <gray>(regular: "
                            + regularQueueSize()
                            + ", priority: "
                            + priorityQueueSize()
                            + ")</gray>");
        }
    }

    private final class AdminCommand implements SimpleCommand {
        @Override
        public boolean hasPermission(Invocation invocation) {
            return invocation.source().hasPermission("nordqueue.admin");
        }

        @Override
        public void execute(Invocation invocation) {
            String[] arguments = invocation.arguments();
            if (arguments.length == 1 && arguments[0].equalsIgnoreCase("reload")) {
                queueReload(invocation.source());
                return;
            }
            if (arguments.length == 1 && arguments[0].equalsIgnoreCase("health")) {
                invocation.source().sendPlainMessage(healthSummary());
                return;
            }
            if (arguments.length == 3 && arguments[0].equalsIgnoreCase("priority")) {
                managePriority(invocation.source(), arguments[1], arguments[2]);
                return;
            }
            invocation
                    .source()
                    .sendRichMessage(
                            "<gold>NordQueue:</gold> <yellow>"
                                    + regularQueueSize()
                                    + "</yellow> regular, <yellow>"
                                    + priorityQueueSize()
                                    + "</yellow> priority. <gray>Use /nordqueue reload or "
                                    + "/nordqueue priority &lt;add|remove|status&gt; &lt;username|uuid&gt;</gray>");
        }

        private String healthSummary() {
            BanDatabaseReader reader = banReader;
            String bans = reader == null ? "disabled" : reader.problem();
            return (notices == null ? "notices=unavailable" : notices.health())
                    + "; "
                    + (queueTab == null ? "tab=unavailable" : queueTab.health())
                    + "; "
                    + (actionBar == null ? "actionbar=unavailable" : actionBar.health())
                    + "; bans="
                    + (bans.isEmpty() ? "ready" : bans);
        }

        private void queueReload(CommandSource source) {
            if (!settingsReloadPending.compareAndSet(false, true)) {
                source.sendPlainMessage("NordQueue reload is already pending.");
                return;
            }
            source.sendPlainMessage("NordQueue reload queued.");
            proxy.getScheduler()
                    .buildTask(
                            NordQueuePlugin.this,
                            () -> {
                                try {
                                    boolean ok = reloadFeatures(source);
                                    source.sendPlainMessage(
                                            ok
                                                    ? "NordQueue configuration reloaded."
                                                    : "NordQueue reload rejected; previous settings retained.");
                                } catch (RuntimeException error) {
                                    logger.error("NordQueue reload failed", error);
                                    source.sendPlainMessage(
                                            "NordQueue reload failed; previous settings retained.");
                                } finally {
                                    settingsReloadPending.set(false);
                                }
                            })
                    .schedule();
        }

        private boolean reloadFeatures(CommandSource source) {
            if (!reloadSettings()) return false;
            configureBanReader();
            startTasks();
            if (queueTab != null && !queueTab.reload()) return false;
            if (actionBar != null && !actionBar.reload()) return false;
            return notices == null || notices.reload(source);
        }

        private void managePriority(CommandSource source, String action, String identity) {
            final String normalized;
            try {
                normalized = PriorityPlayerStore.normalize(identity);
            } catch (IllegalArgumentException exception) {
                source.sendPlainMessage("Invalid identity: " + exception.getMessage() + ".");
                return;
            }
            proxy.getScheduler()
                    .buildTask(
                            NordQueuePlugin.this,
                            () ->
                                    updatePriority(
                                            source, action.toLowerCase(Locale.ROOT), normalized))
                    .schedule();
        }
    }

    private void updatePriority(CommandSource source, String action, String identity) {
        try {
            synchronized (priorityUpdateLock) {
                if (action.equals("status")) {
                    boolean priority = priorityPlayers.contains(identity);
                    source.sendPlainMessage(
                            priority
                                    ? identity + " has priority."
                                    : identity + " does not have priority.");
                    return;
                }

                PriorityPlayerStore.Update update;
                if (action.equals("add")) update = priorityStore.add(identity);
                else if (action.equals("remove")) update = priorityStore.remove(identity);
                else {
                    source.sendRichMessage(
                            "<red>Unknown action.</red> <gray>Use add, remove, or status.</gray>");
                    return;
                }

                priorityPlayers = update.snapshot();
                queueState.rebalance(this::isPriorityPlayer);
                if (action.equals("add")) {
                    source.sendPlainMessage(
                            update.changed()
                                    ? "Priority added for " + identity + "."
                                    : identity + " already has priority.");
                } else {
                    source.sendPlainMessage(
                            update.changed()
                                    ? "Priority removed for " + identity + "."
                                    : identity + " did not have priority.");
                }
            }
        } catch (IOException | RuntimeException exception) {
            logger.error("Could not {} priority for {}", action, identity, exception);
            source.sendRichMessage(
                    "<red>Could not update priority. The previous roster is still active.</red>");
        }
    }

    private enum CenterTextSize {
        LARGE("large"),
        SMALL("small");

        private final String configValue;

        CenterTextSize(String configValue) {
            this.configValue = configValue;
        }

        static CenterTextSize parse(String value) {
            for (CenterTextSize size : values()) {
                if (size.configValue.equalsIgnoreCase(value.trim())) return size;
            }
            throw new IllegalArgumentException("center-text-size must be large or small");
        }
    }

    private record Settings(
            String queueServer,
            String mainServer,
            int mainCapacity,
            long minimumWaitSeconds,
            long transferIntervalSeconds,
            long failedRetrySeconds,
            long connectionAttemptTimeoutSeconds,
            long displayIntervalMillis,
            long titleStayMillis,
            CenterTextSize centerTextSize,
            String firstTitle,
            String firstSubtitle,
            String priorityFirstTitle,
            String priorityPositionTitle,
            String prioritySubtitle,
            String positionTitle,
            String positionSubtitle,
            String connectingMessage,
            String waitMessage,
            String banTitle,
            String banSubtitle,
            String banMessage,
            String banExpiredMessage,
            String nordBansDatabasePath,
            int minimumClientProtocol,
            int maximumClientProtocol,
            String supportedClientVersions,
            String incompatibleClientMessage) {
        private Settings {
            if (minimumClientProtocol < 0 || maximumClientProtocol < minimumClientProtocol) {
                throw new IllegalArgumentException("Invalid client protocol range");
            }
            if ((minimumClientProtocol != 0 || maximumClientProtocol != Integer.MAX_VALUE)
                    && supportedClientVersions.isBlank()) {
                throw new IllegalArgumentException(
                        "supported-client-versions is required for a custom protocol range");
            }
            if (incompatibleClientMessage.isBlank()) {
                throw new IllegalArgumentException("incompatible-client-message must not be empty");
            }
        }

        private static Settings defaults() {
            return new Settings(
                    "queue",
                    "main",
                    100,
                    5L,
                    1L,
                    5L,
                    30L,
                    1000L,
                    2200L,
                    CenterTextSize.LARGE,
                    "<gold>You are first in queue</gold>",
                    "<yellow>Connecting...</yellow>",
                    "<gold>You are first in priority queue</gold>",
                    "<gold>Position in priority queue: <position></gold>",
                    "<yellow>Priority players waiting: <priority_size></yellow>",
                    "<gold>Position in queue: <position></gold>",
                    "<gray>Players waiting: <size></gray>",
                    "<yellow>Connecting to the server...</yellow>",
                    "<gold>Please wait for your turn.</gold>",
                    "<red>Temporarily banned</red>",
                    "<gray><reason> • <remaining> remaining</gray>",
                    "<red>You are temporarily banned.</red><newline><gray>Reason: <white><reason></white></gray><newline><gray>Remaining: <white><remaining></white></gray>",
                    "<green>Your temporary ban has expired. You joined the end of the queue.</green>",
                    "",
                    0,
                    Integer.MAX_VALUE,
                    "",
                    "Incompatible client! Please use <versions>.");
        }

        private static Settings from(Properties p) {
            Settings d = defaults();
            return new Settings(
                    p.getProperty("queue-server", d.queueServer).trim(),
                    p.getProperty("main-server", d.mainServer).trim(),
                    positiveInt(p, "main-capacity", d.mainCapacity),
                    nonNegativeLong(p, "minimum-wait-seconds", d.minimumWaitSeconds),
                    positiveLong(p, "transfer-interval-seconds", d.transferIntervalSeconds),
                    positiveLong(p, "failed-retry-seconds", d.failedRetrySeconds),
                    Math.min(
                            300L,
                            positiveLong(
                                    p,
                                    "connection-attempt-timeout-seconds",
                                    d.connectionAttemptTimeoutSeconds)),
                    Math.max(
                            250L,
                            positiveLong(p, "display-interval-millis", d.displayIntervalMillis)),
                    Math.max(1000L, positiveLong(p, "title-stay-millis", d.titleStayMillis)),
                    CenterTextSize.parse(
                            p.getProperty("center-text-size", d.centerTextSize.configValue)),
                    p.getProperty("first-title", d.firstTitle),
                    p.getProperty("first-subtitle", d.firstSubtitle),
                    p.getProperty("priority-first-title", d.priorityFirstTitle),
                    p.getProperty("priority-position-title", d.priorityPositionTitle),
                    p.getProperty("priority-subtitle", d.prioritySubtitle),
                    p.getProperty("position-title", d.positionTitle),
                    p.getProperty("position-subtitle", d.positionSubtitle),
                    p.getProperty("connecting-message", d.connectingMessage),
                    p.getProperty("wait-message", d.waitMessage),
                    p.getProperty("ban-title", d.banTitle),
                    p.getProperty("ban-subtitle", d.banSubtitle),
                    p.getProperty("ban-message", d.banMessage),
                    p.getProperty("ban-expired-message", d.banExpiredMessage),
                    p.getProperty("nordbans-database-path", d.nordBansDatabasePath),
                    Integer.parseInt(
                            p.getProperty(
                                            "minimum-client-protocol",
                                            Integer.toString(d.minimumClientProtocol))
                                    .trim()),
                    Integer.parseInt(
                            p.getProperty(
                                            "maximum-client-protocol",
                                            Integer.toString(d.maximumClientProtocol))
                                    .trim()),
                    p.getProperty("supported-client-versions", d.supportedClientVersions).trim(),
                    p.getProperty("incompatible-client-message", d.incompatibleClientMessage)
                            .trim());
        }

        private static int positiveInt(Properties p, String key, int fallback) {
            try {
                return Math.max(1, Integer.parseInt(p.getProperty(key)));
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }

        private static long positiveLong(Properties p, String key, long fallback) {
            try {
                return Math.max(1L, Long.parseLong(p.getProperty(key)));
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }

        private static long nonNegativeLong(Properties p, String key, long fallback) {
            try {
                return Math.max(0L, Long.parseLong(p.getProperty(key)));
            } catch (RuntimeException ignored) {
                return fallback;
            }
        }
    }
}
