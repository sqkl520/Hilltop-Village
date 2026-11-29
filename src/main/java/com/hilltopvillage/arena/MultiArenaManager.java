package com.hilltopvillage.arena;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.core.GameManager;
import com.hilltopvillage.core.GameState;
import com.hilltopvillage.core.PlayerGoodsManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.WorldCreator;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Multi-Arena Manager - manages all running arena instances.
 * Inspired by BedWars1058's ArenaManager pattern.
 *
 * <p>Responsibilities:
 * - Load arena definitions from arenas.yml
 * - Create and destroy arena instances
 * - Route players to arenas
 * - Track which arena each player is in
 */
public class MultiArenaManager {

    private final HilltopVillagePlugin plugin;
    private final ArenaManager definitionManager; // Loads definitions from arenas.yml

    // Active arena instances (arenaId → ArenaInstance)
    private final Map<String, ArenaInstance> activeArenas;

    // Player to arena mapping (UUID → arenaId)
    private final Map<UUID, String> playerArenaMap;

    // 掉线重连窗口（UUID → 重连记录），超时未归则执行完整离开流程
    private final Map<UUID, PendingRejoin> pendingRejoins;
    private BukkitTask rejoinExpiryTask;

    // ===== 启用队列（对应 BedWars1058 的 Arena.getEnableQueue） =====
    /** 待启用竞技场 ID 队列（串行处理，一次只加载一个） */
    private final LinkedList<String> enableQueue = new LinkedList<>();
    /** 竞技场生命周期状态 */
    private final Map<String, ArenaStatus> statuses = new ConcurrentHashMap<>();
    private BukkitTask enableQueueTask;

    // ===== 退役实例隔离窗口 =====
    /**
     * 已退役（禁用/停止）但可能仍有「延迟 reset / 结算倒计时」待执行的实例（arenaId → 退役记录）。
     *
     * <p>{@code ArenaInstance.scheduleReset()} 只排一个延迟任务且不保存句柄，实例被移出
     * {@link #activeArenas} 后该任务仍会触发：它会清理整个世界（怪物/商店/村民/掉落物）
     * 并触发该世界的地图回滚。若期间同世界的新实例已经开局，新局就会被这个旧任务破坏。
     * 因此在窗口期内把这些世界视为「被占用」，禁止创建同世界的新实例。</p>
     */
    private final Map<String, RetiredArena> retiredArenas = new ConcurrentHashMap<>();
    private BukkitTask retiredCleanupTask;
    /** 因世界仍在隔离窗口内而排队等待的竞技场（仅用于避免重复刷日志） */
    private final Set<String> quarantineDeferred = ConcurrentHashMap.newKeySet();

    /**
     * 「上一次重载确认过的 {@code enabled}」基线（ID → 值），只由 {@link #reloadDefinitions()} 维护。
     *
     * <p><b>为什么不能直接用「当前 registry」当翻转判据（L4-FLIP-SWALLOWED）：</b>翻转检测靠
     * 「重载前后的差异」。A1 的不变量「admin 写盘成功 ⇒ 立即 {@code ArenaManager.load()}」
     * 给 registry 增加了一条谁都能触发的隐式重建路径 —— 管理员手改 {@code enabled} 之后只要
     * 在游戏里点一下向导 / 执行一条部署命令，registry 就被那次写盘刷新成新值；等到
     * {@code /hilltop reloadconfig} 再取「重载前快照」时，它已经等于文件，差异消失，
     * 竞技场既不入队也不退役，而文案承诺它立即生效。</p>
     *
     * <p>基线记录的是「上一次由本方法真正比较过的值」，admin 写盘不会碰它，
     * 于是无论中间插了多少次隐式重建，下一次 reloadconfig 比较的仍然是管理员上次确认过的状态。</p>
     */
    private final Map<String, Boolean> lastAppliedEnabled = new LinkedHashMap<>();

    /**
     * 因对局进行中而没能立即退役的竞技场（ID → 首次请求关闭的时刻，毫秒）。
     *
     * <p><b>为什么必须有这条记录（L4-MIDMATCH-WARNING-LIES）：</b>旧实现在 {@code enabled}
     * 由 true 翻成 false、而该竞技场正在打（RUNNING / WAVE_INTERMISSION / STARTING）时，
     * {@link #disableArena(String)} 返回 {@code arena-disable-in-progress}，代码打一条
     * 「本局照常打完，之后不会再被启用」的 WARNING —— 但<b>没有任何东西兑现那句话</b>：
     * 不记录、不在对局结束时复查、实例自己的定义快照里 {@code enabled} 仍然是 true。
     * 结果是对局打完后竞技场照常停在 READY、可加入、还能自动开下一局，
     * 管理员被自己的日志骗了。</p>
     *
     * <p>现在把请求记下来，并在「实例回到空闲（WAITING 且地图回滚完成）」时兑现：
     * {@link ArenaInstance#completeResetAfterRestore()} 会回调 {@link #applyPendingDisable}。</p>
     */
    private final Map<String, Long> pendingDisables = new ConcurrentHashMap<>();

    /** 隔离窗口已经结束、但该世界仍在回滚中时，最多再等这么久（防止回滚残留导致世界被永久隔离） */
    private static final int QUARANTINE_RESTORE_EXTRA_SECONDS = 60;

    /** 单条重连记录（保留玩家名用于离线移除时的广播） */
    private record PendingRejoin(String arenaId, String playerName, long expireAt) {}

    /**
     * 退役实例记录。
     *
     * @param arena            已退役的实例（仅用于插件关闭时的兜底同步清理）
     * @param worldName        其占用的世界
     * @param remainingSeconds 隔离窗口剩余秒数，需覆盖旧实例可能仍在排队的结算倒计时 + 延迟 reset
     */
    private record RetiredArena(ArenaInstance arena, String worldName, int remainingSeconds) {}

    public MultiArenaManager(HilltopVillagePlugin plugin) {
        this.plugin = plugin;
        this.definitionManager = new ArenaManager(plugin);
        this.activeArenas = new ConcurrentHashMap<>();
        this.playerArenaMap = new ConcurrentHashMap<>();
        this.pendingRejoins = new ConcurrentHashMap<>();
        startRejoinExpiryTask();
    }

    /** 每秒扫描一次重连窗口，超时未归的玩家执行完整离开流程 */
    private void startRejoinExpiryTask() {
        rejoinExpiryTask = Bukkit.getScheduler().runTaskTimer(plugin, this::expirePendingRejoins, 20L, 20L);
    }

    /** 处理超时的重连记录 */
    private void expirePendingRejoins() {
        if (pendingRejoins.isEmpty()) return;
        long now = System.currentTimeMillis();
        for (Map.Entry<UUID, PendingRejoin> entry : new ArrayList<>(pendingRejoins.entrySet())) {
            PendingRejoin pending = entry.getValue();
            if (now <= pending.expireAt()) continue;

            pendingRejoins.remove(entry.getKey());
            playerArenaMap.remove(entry.getKey());

            ArenaInstance arena = activeArenas.get(pending.arenaId());
            if (arena == null) continue;

            Player player = Bukkit.getPlayer(entry.getKey());
            if (player != null && player.isOnline()) {
                // 异常情况：玩家在线但窗口已过期（如插件重载），走完整离开流程
                arena.removePlayer(player);
            } else {
                // 离线：只清理竞技场状态，物品快照保留在磁盘上供下次登录归还
                arena.removeOfflinePlayer(entry.getKey(), pending.playerName());
            }
            plugin.getLogger().info("Rejoin window expired, player removed from the arena: " + pending.playerName());
        }
    }

    /** 插件关闭时停止重连扫描、启用队列与退役隔离任务 */
    public void shutdown() {
        if (rejoinExpiryTask != null) {
            rejoinExpiryTask.cancel();
            rejoinExpiryTask = null;
        }
        stopEnableQueueTask();
        stopRetiredCleanupTask();
        pendingRejoins.clear();
        enableQueue.clear();
        quarantineDeferred.clear();
        // 待退役请求随进程结束作废：它们的唯一兑现点是「实例打完这一局」，
        // 而进程关闭时对局不再继续。重启后 enabled: false 会从文件重新读出来，
        // 启动流程本来就不会启用它 —— 保留这条记录反而会挡住下一次合法 enable。
        pendingDisables.clear();
        // retiredArenas 特意保留：随后的 stopAllArenasNow() 还要用它们做兜底同步清理
    }

    /**
     * 玩家离开服务器时的统一入口。
     * 对局进行中，或 arenas.yml 的 {@code settings.auto-leave-on-quit=false} →
     * 保留重连窗口（不归还物品、不移出竞技场）；其他情况 → 正常离开竞技场。
     *
     * <p>{@code auto-leave-on-quit=false} 只是把「离开」改为「保留位置」，
     * 原有的对局进行中重连窗口逻辑（超时清理、登录恢复）完全不变；
     * 若重连功能本身已关闭（{@code rejoin-timeout-seconds<=0}）则无法保留位置，仍按正常离开处理。</p>
     */
    public void handleQuit(Player player) {
        ArenaInstance arena = getPlayerArena(player);
        if (arena == null) return;

        GameState state = arena.getState();
        boolean inProgress = state == GameState.RUNNING || state == GameState.WAVE_INTERMISSION;
        int timeout = plugin.getConfigManager().getActiveConfig().getRejoinTimeoutSeconds();

        // settings.auto-leave-on-quit=false：退服时一律保留竞技场位置（等待/倒计时阶段也不例外）
        boolean keepPosition = !isAutoLeaveOnQuit() || inProgress;

        if (!keepPosition || timeout <= 0) {
            leaveArena(player);
            return;
        }

        pendingRejoins.put(player.getUniqueId(),
                new PendingRejoin(arena.getArenaId(), player.getName(),
                        System.currentTimeMillis() + timeout * 1000L));
        arena.broadcastI18n("player-reconnecting", player.getName(), String.valueOf(timeout));
    }

    /**
     * 玩家登录时尝试恢复未过期的重连窗口。
     *
     * @return true 表示已恢复到竞技场（调用方不应再执行大厅落地）
     */
    public boolean tryRejoin(Player player) {
        // fix（cross-pattern-7）：先 get 后 remove，恢复动作全部成功后才消费记录。
        // 原实现在这里就 remove()，其后任一步抛异常都会让重连记录永久丢失，玩家无法重试；
        // 改为各终止路径末尾才 remove，异常时记录仍在，下次登录可重试（超时由扫描任务清理）。
        PendingRejoin pending = pendingRejoins.get(player.getUniqueId());
        if (pending == null) return false;

        ArenaInstance arena = activeArenas.get(pending.arenaId());
        if (arena == null) {
            // fix-critical D2：实例已退役（disable / stop）但延迟 reset 还没跑完。
            // 该玩家的 UUID 可能还留在退役实例的 players 里 —— 不摘除的话，reset() 的
            // 「在线残留」分支会把他当成幽灵成员走 removePlayer，而快照已在 onPlayerJoin
            // 被正常归还 → restore 返回 false → （旧实现）背包被 clear。
            // 必须先摘除、再归还物品：dropMember 本身绝不碰快照/背包。
            dropFromRetired(pending.arenaId(), player.getUniqueId());
            playerArenaMap.remove(player.getUniqueId());
            restoreGoodsOnFailedRejoin(player);
            pendingRejoins.remove(player.getUniqueId());
            return false;
        }

        if (!arena.rejoin(player)) {
            // 竞技场已结束或玩家已被移出：按正常流程送回大厅
            arena.removePlayer(player);
            playerArenaMap.remove(player.getUniqueId());
            // P2-11：重连窗口内登录且局已结束 → removePlayer 对「已被 reset 清出 players 集合」
            // 的玩家会早退（第一行 !players.contains 分支），跳过其物品归还；这里补一次，
            // 保证物品当场归还而不是拖到下一次登录（期间对局货币可在大厅消费，经济口径漏洞）。
            // restore 幂等：无快照时返回 false 且不发送提示，不会重复归还。
            restoreGoodsOnFailedRejoin(player);
            pendingRejoins.remove(player.getUniqueId());
            return false;
        }
        pendingRejoins.remove(player.getUniqueId());
        return true;
    }

    /**
     * 重连失败后的物品归还兜底（P2-11）。
     *
     * <p>正常路径下 {@code removePlayer} 内部已归还；但「重连窗口内登录且局已结束并完成
     * reset」的时序里，reset 已把玩家从 players 集合清出，removePlayer 第一行即早退，
     * 归还被跳过。restore 幂等，无快照时为无害空操作。</p>
     */
    private void restoreGoodsOnFailedRejoin(Player player) {
        // fix5 M-03：管理器可能因初始化失败为 null（主类 catch Throwable 置 null），
        // null 时静默返回——与快照功能整体禁用的语义一致（此时本来就不会生成快照）
        PlayerGoodsManager goods = plugin.getPlayerGoodsManager();
        if (goods == null) return;
        if (goods.has(player)) {
            if (goods.restore(player)) {
                plugin.getLanguageManager().send(player, "goods-restored");
            }
        }
    }

    /**
     * 从退役实例中静默摘除一名成员（fix-critical D2）。
     *
     * <p>退役实例是「已离开 {@link #activeArenas} 但仍持有 players 集合」的实例，
     * 只有 {@link #retiredArenas} 能到达它。本方法不处理世界/回滚，只清玩家侧残留，
     * 且完全依赖 {@link ArenaInstance#dropMember(UUID)} 的「不碰背包」语义
     * ——调用它时玩家的快照可能已被 Join 路径正常归还并消耗。</p>
     *
     * <p>幂等：队列里没有该实例、或该 UUID 本来就不在实例里时，安全返回 false。</p>
     *
     * @param arenaId 退役实例的竞技场 ID
     * @param uuid    要摘除的玩家 UUID
     * @return true 表示确实摘除了一个残留成员
     */
    private boolean dropFromRetired(String arenaId, UUID uuid) {
        RetiredArena retired = retiredArenas.get(arenaId);
        if (retired == null) return false;
        boolean dropped = retired.arena().dropMember(uuid);
        if (dropped) {
            plugin.getLogger().info("Removed stale member " + uuid + " from retired arena " + arenaId
                    + " (their snapshot was already returned on login)");
        }
        return dropped;
    }

    /** 该竞技场当前是否仍有玩家处于重连窗口内（fix5 M-04：空置倒计时的前置守卫） */
    public boolean hasPendingRejoinForArena(String arenaId) {
        for (PendingRejoin pending : pendingRejoins.values()) {
            if (pending.arenaId().equals(arenaId)) return true;
        }
        return false;
    }

    /**
     * Load all arena definitions from arenas.yml.
     * Does NOT start arena instances yet.
     */
    public void loadArenaDefinitions() {
        definitionManager.load();
        // 启动即基线：这一轮文件内容就是「管理员看到的 enabled」。不填的话，
        // 进程内第一次 reloadDefinitions 会拿「重载后 registry」当 before 自比，
        // 于是启动后第一次 reloadconfig 永远检测不到翻转（L4-FLIP-SWALLOWED 的启动侧同款）。
        lastAppliedEnabled.clear();
        for (ArenaDefinition definition : definitionManager.getRegistry().list()) {
            lastAppliedEnabled.put(definition.getId(), definition.isEnabled());
        }
        plugin.getLogger().info("Loaded " + definitionManager.getRegistry().size() + " arena definitions");
    }

    /* ========== 启用队列（对应 BedWars1058 的 enableQueue） ========== */

    /**
     * 将竞技场加入启用队列（对应 BedWars1058 的 {@code Arena.addToEnableQueue}）。
     *
     * <p>队列<b>串行</b>处理：一次只加载一个竞技场，加载完成后自动处理下一个，
     * 与 BedWars1058 的 {@code removeFromEnableQueue()} → 加载队首 的行为一致。</p>
     *
     * @param arenaId 竞技场 ID
     * @return true 表示已加入队列（或已就绪）
     */
    public boolean enableArena(String arenaId) {
        // 键必须归一化：ArenaRegistry.get() 是大小写不敏感的，而 activeArenas / enableQueue / statuses
        // 一律以定义里的规范 ID（小写）为键（ArenaInstance.arenaId 也取自 definition.getId()）。
        // 若不归一化，getArena(...) 的精确键查找会失配：/hilltop enable Arena1 会造出一个「拿不到的实例」。
        // 归一化必须在所有 containsKey / contains 检查之前完成，否则归一到规范 ID 后会被重复入队。
        ArenaDefinition definition = definitionManager.getArena(arenaId);
        if (definition != null) arenaId = definition.getId();

        if (activeArenas.containsKey(arenaId)) {
            return true; // 已就绪
        }
        if (enableQueue.contains(arenaId)) {
            return true; // 已在队列中
        }

        if (definition == null) {
            plugin.getLogger().warning("Arena definition not found: " + arenaId);
            return false;
        }
        if (!definition.isEnabled()) {
            plugin.getLogger().warning("Arena is disabled in the config (enabled: false): " + arenaId);
            return false;
        }
        // 未部署核心（arenas.yml 无 core）时不能启用：ArenaInstance 构造要用 coreLocation.getWorld()，null 会 NPE
        if (definition.getCore() == null) {
            plugin.getLogger().warning("Refusing to enable arena " + arenaId
                    + ": no core deployed (arenas.yml has no core section for this arena)");
            return false;
        }

        enableQueue.add(arenaId);
        statuses.put(arenaId, ArenaStatus.QUEUED);
        plugin.getLogger().info("Arena " + arenaId + " added to the enable queue");

        ensureEnableQueueTaskRunning();
        return true;
    }

    /** 每 tick 处理一个待启用竞技场（串行加载，避免一次性卡住服务器） */
    private void ensureEnableQueueTaskRunning() {
        if (enableQueueTask != null) return;
        enableQueueTask = Bukkit.getScheduler().runTaskTimer(plugin, this::processEnableQueue, 1L, 1L);
    }

    /**
     * 处理启用队列队首（对应 BedWars1058 的 {@code RestoreAdapter.onEnable} → {@code Arena.init()}）。
     *
     * <p>只有世界成功加载后才会初始化竞技场；初始化完成的竞技场才进入 {@link ArenaStatus#READY}，
     * 与 BedWars1058「init 末尾 changeStatus(waiting) 才算就绪」一致。</p>
     */
    private void processEnableQueue() {
        if (enableQueue.isEmpty()) {
            stopEnableQueueTask();
            return;
        }

        String arenaId = enableQueue.poll();
        ArenaDefinition definition = definitionManager.getArena(arenaId);
        if (definition == null) {
            statuses.put(arenaId, ArenaStatus.DISABLED);
            return;
        }

        // 兜底：定义入队后 core 可能被移除/重载（未部署核心），此路径绝不能走到 new ArenaInstance(...)
        if (definition.getCore() == null) {
            plugin.getLogger().warning("Refusing to enable arena " + arenaId
                    + ": no core deployed (arenas.yml has no core section for this arena)");
            statuses.put(arenaId, ArenaStatus.DISABLED);
            return;
        }

        // 一个世界只能对应一个竞技场：同世界的另一个竞技场已就绪/排队时拒绝启用
        String conflict = findWorldConflict(arenaId, definition.getWorldName());
        if (conflict != null) {
            plugin.getLogger().warning("Refusing to enable arena " + arenaId + ": world " + definition.getWorldName()
                    + " is already owned by arena " + conflict + " (one world can only back one arena;"
                    + " sharing a world would make the two map rollbacks corrupt each other)");
            statuses.put(arenaId, ArenaStatus.DISABLED);
            return;
        }

        // 世界尚未就绪：仍处于退役实例的隔离窗口内，或正在回滚 → 放回队尾稍后自动重试
        String worldName = definition.getWorldName();
        boolean worldBusy = isWorldQuarantined(worldName)
                || plugin.getMapRestoreManager().isRestoring(worldName);
        if (worldBusy) {
            enableQueue.addLast(arenaId);
            statuses.put(arenaId, ArenaStatus.QUEUED);
            if (quarantineDeferred.add(arenaId)) {
                plugin.getLogger().info("Arena " + arenaId + " deferred: world " + worldName
                        + " is still in the previous instance's retire quarantine or is still rolling back;"
                        + " will retry automatically");
            }
            return;
        }
        quarantineDeferred.remove(arenaId);

        statuses.put(arenaId, ArenaStatus.LOADING);

        // 1) 确保世界已加载
        if (!ensureWorldLoaded(definition.getWorldName())) {
            plugin.getLogger().warning("Failed to enable arena " + arenaId + ": world " + definition.getWorldName()
                    + " could not be loaded (is the world folder missing from the server root?)");
            statuses.put(arenaId, ArenaStatus.DISABLED);
            return;
        }

        // 2) 创建并初始化竞技场实例
        try {
            ArenaInstance arena = new ArenaInstance(plugin, definition);
            activeArenas.put(arenaId, arena);
            statuses.put(arenaId, ArenaStatus.READY);
            plugin.getLogger().info("Arena ready: " + arenaId);
        } catch (Exception exception) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE, "Failed to initialize arena " + arenaId, exception);
            statuses.put(arenaId, ArenaStatus.DISABLED);
        }
    }

    /** 世界未加载时尝试从磁盘加载（Paper 只自动加载 level-name 世界） */
    private boolean ensureWorldLoaded(String worldName) {
        if (worldName == null || worldName.isBlank()) return false;
        if (Bukkit.getWorld(worldName) != null) return true;

        File folder = new File(Bukkit.getWorldContainer(), worldName);
        if (!new File(folder, "level.dat").exists()) return false;

        try {
            return Bukkit.createWorld(new WorldCreator(worldName)) != null;
        } catch (Exception exception) {
            plugin.getLogger().log(java.util.logging.Level.WARNING, "Failed to load world: " + worldName, exception);
            return false;
        }
    }

    private void stopEnableQueueTask() {
        if (enableQueueTask != null) {
            enableQueueTask.cancel();
            enableQueueTask = null;
        }
    }

    /**
     * 禁用竞技场（对应 BedWars1058 的 {@code /bw disable}）。
     *
     * <p>用于<b>维护</b>：踢出玩家、从可加入列表中移除。对局进行中时拒绝禁用，
     * 与 BedWars1058「There is a game running on this Arena, please disable after the game!」一致。</p>
     *
     * @param arenaId 竞技场 ID
     * @return 操作结果说明的 i18n 键；成功返回 "deploy.ok"
     */
    public String disableArena(String arenaId) {
        // 键必须归一化（与 enableArena / resolveArenaId 同口径）：ArenaRegistry.get() 大小写不敏感，
        // 而 activeArenas / enableQueue / statuses 一律以定义里的规范 ID 为键；原样比较用户输入
        // 会让 /hilltop disable Arena1 直接返回 arena-not-found。
        if (arenaId != null && !arenaId.isBlank()) {
            ArenaDefinition definition = definitionManager.getArena(arenaId);
            if (definition != null) arenaId = definition.getId();
        }
        final String canonicalId = arenaId;
        if (!definitionManager.getRegistry().list().stream()
                .anyMatch(def -> def.getId().equals(canonicalId))) {
            return "arena-not-found";
        }

        ArenaInstance arena = activeArenas.get(arenaId);
        if (arena == null) {
            enableQueue.remove(arenaId);
            statuses.put(arenaId, ArenaStatus.DISABLED);
            return "arena-already-disabled";
        }

        GameState state = arena.getState();
        if (state == GameState.RUNNING || state == GameState.WAVE_INTERMISSION
                || state == GameState.STARTING) {
            return "arena-disable-in-progress";
        }

        // 踢出残留玩家并移除实例。
        // stopGame() 只调度「延迟 reset」且无法取消，实例移除后该任务仍会触发并清理整个世界；
        // 因此退役时把该世界放进隔离窗口，窗口结束前不允许创建同世界的新实例。
        arena.stopGame();
        purgePlayerArenaMapping(arenaId);
        retireArena(arenaId, arena);
        activeArenas.remove(arenaId);
        statuses.put(arenaId, ArenaStatus.DISABLED);

        plugin.getLogger().info("Arena disabled: " + arenaId);
        return "deploy.ok";
    }

    /**
     * 启用所有配置中标记为 enabled 的竞技场（插件启动时调用）。
     * 与 BedWars1058 启动时把所有合法竞技场加入启用队列的行为一致。
     */
    public void enableAllConfiguredArenas() {
        for (ArenaDefinition definition : definitionManager.getRegistry().list()) {
            if (definition.isEnabled()) {
                enableArena(definition.getId());
            } else {
                statuses.put(definition.getId(), ArenaStatus.DISABLED);
            }
        }
    }

    /** 竞技场生命周期状态 */
    public ArenaStatus getStatus(String arenaId) {
        if (activeArenas.containsKey(arenaId)) return ArenaStatus.READY;
        if (enableQueue.contains(arenaId)) {
            ArenaStatus s = statuses.get(arenaId);
            return s == null ? ArenaStatus.QUEUED : s;
        }
        ArenaStatus s = statuses.get(arenaId);
        return s == null ? ArenaStatus.DISABLED : s;
    }

    /** 当前启用队列（只读） */
    public List<String> getEnableQueue() {
        return Collections.unmodifiableList(new ArrayList<>(enableQueue));
    }

    /**
     * 停止并移除竞技场实例（不走「禁用」语义，供插件关闭/重置使用）。
     *
     * @param arenaId arena ID
     */
    public void stopArena(String arenaId) {
        ArenaInstance arena = activeArenas.get(arenaId);
        if (arena == null) {
            plugin.getLogger().warning("Arena " + arenaId + " is not running");
            return;
        }

        // 插件关闭阶段不能走延迟 reset：onDisable 期间 plugin.isEnabled() 仍可能为 true，
        // 若创建延迟任务会在禁用流程结束时被取消，导致地图只清理不恢复。
        if (!plugin.isEnabled()) {
            arena.resetNow();
        } else {
            arena.stopGame();
            // 启用阶段：stopGame() 留下无法取消的延迟 reset，退役时需隔离其世界
            retireArena(arenaId, arena);
        }
        // 两条分支共用：退役后该竞技场的映射条目必须清掉（离线玩家不走 removePlayer）
        purgePlayerArenaMapping(arenaId);
        activeArenas.remove(arenaId);
        plugin.getLogger().info("Stopped arena: " + arenaId);
    }

    /**
     * 插件关闭专用：同步清理所有竞技场并完成地图回滚，不创建延迟任务。
     *
     * <p>逐个竞技场做异常隔离：禁用阶段移除最后一名玩家可能触发结算倒计时
     * （无条件 {@code runTaskTimer}）并抛出 {@code IllegalPluginAccessException}；
     * 单个竞技场失败不能中断其余竞技场，也不能让调用方跳过随后的
     * {@code MapRestoreManager.restoreAllNow()}。</p>
     */
    public void stopAllArenasNow() {
        for (String arenaId : new ArrayList<>(activeArenas.keySet())) {
            ArenaInstance arena = activeArenas.get(arenaId);
            if (arena == null) continue;
            resetArenaNow(arenaId, arena);
            activeArenas.remove(arenaId);
        }

        // 已退役实例的延迟 reset 尚未执行就被禁用：同样做同步清理，
        // 避免残留商店 NPC / 村民 / 掉落物（方块部分由 restoreAllNow 兜底）
        for (String arenaId : new ArrayList<>(retiredArenas.keySet())) {
            RetiredArena retired = retiredArenas.remove(arenaId);
            if (retired == null) continue;
            resetArenaNow(arenaId, retired.arena());
        }
    }

    /** 同步停止单个竞技场；异常只记录日志，保证调用方继续处理其余竞技场与地图回滚。 */
    private void resetArenaNow(String arenaId, ArenaInstance arena) {
        try {
            arena.resetNow();
        } catch (RuntimeException exception) {
            plugin.getLogger().log(java.util.logging.Level.SEVERE,
                    "Failed to stop arena synchronously, skipped: " + arenaId, exception);
        }
    }

    /* ========== 竞技场世界唯一性与退役隔离 ========== */

    /**
     * 竞技场退役：把实例标记为「延迟 reset 待失效」，并在窗口期内隔离它占用的世界。
     *
     * <p>{@code ArenaInstance.scheduleReset()} 的延迟任务没有可取消的句柄，实例移出
     * {@link #activeArenas} 后仍会触发一次完整重置（清怪/商店/村民/掉落物 + 地图回滚）。
     * 隔离窗口 = 那次延迟 reset 的最大耗时 + 2 秒余量，窗口结束前同世界的新实例不会被创建
     * （启用请求留在队列里自动重试）。</p>
     *
     * <p>本方法刻意<b>不</b>接收退役前的 {@link GameState}：两个入口（{@link #disableArena}
     * / {@link #stopArena}）都在此之前先 {@code arena.stopGame()}，而 {@code stopGame()} 的第一步
     * 就是 {@code cancelEndSequence()}，所以退役时不可能还有活跃的结算倒计时——窗口长度与
     * 退役时的状态无关。旧实现按 VICTORY/DEFEAT 多留一份
     * {@code defeat-countdown-seconds}，那段时间没有任何排队的重置任务。</p>
     */
    private void retireArena(String arenaId, ArenaInstance arena) {
        // fix-critical D2 纵深防御：退役瞬间就把不在线的成员摘干净。
        // stopGame() 的踢人循环走 ArenaInstance#getPlayers()（只返回在线玩家），
        // 离线成员会一直留在实例的 players 集合里；等到延迟 reset 时若该玩家恰好重登，
        // reset() 的「在线残留」分支会把他当成幽灵成员走 removePlayer，
        // 而快照已在 onPlayerJoin 被正常归还 → restore 返回 false → 背包被 clear。
        // dropMember 只清集合与统计，绝不碰背包/传送（见其 javadoc）。
        // 必须在 retiredArenas.put 之前做：之后调用方已拿不到实例。
        // 行为变更：退役后本场所有成员（含离线）立刻离场，重连窗口不再有效
        // （竞技场正在回滚，本就不该让玩家重连回去）——CHANGELOG 需说明。
        for (UUID stale : arena.getOfflineMembers()) {
            arena.dropMember(stale);
        }

        String worldName = arena.getWorldName();
        int graceSeconds = computeRetireGraceSeconds();
        retiredArenas.put(arenaId, new RetiredArena(arena, worldName, graceSeconds));
        ensureRetiredCleanupTaskRunning();
        plugin.getLogger().info("Arena " + arenaId + " retired: world " + worldName
                + " quarantined for " + graceSeconds + "s until its delayed reset expires");
    }

    /**
     * 隔离窗口秒数 = {@code settings.arena-reset-delay} + 2 秒余量。
     *
     * <p><b>为什么不再加 {@code defeat-countdown-seconds}：</b>退役的唯一入口是
     * {@link #disableArena} / {@link #stopArena}，两者都在调 {@link #retireArena} 之前先
     * {@code arena.stopGame()}，而 {@code stopGame()} 的第一步就是
     * {@code cancelEndSequence()} —— 结算倒计时已被取消，退役后不可能还有第二段延迟 reset
     * 排在它后面。旧实现给 VICTORY/DEFEAT 额外加一份 {@code defeat-countdown-seconds}，
     * 那段时间没有任何排队的重置任务，只是白白延长世界隔离（玩家多等几十秒才能重开）。</p>
     *
     * <p>窗口只有 {@code settings.arena-reset-delay} 一项，见 {@link #retireArena} 的说明。</p>
     */
    private int computeRetireGraceSeconds() {
        return definitionManager.getArenaResetDelaySeconds() + 2;
    }

    private void ensureRetiredCleanupTaskRunning() {
        if (retiredCleanupTask != null) return;
        retiredCleanupTask = Bukkit.getScheduler().runTaskTimer(plugin, this::processRetiredArenas, 20L, 20L);
    }

    private void stopRetiredCleanupTask() {
        if (retiredCleanupTask != null) {
            retiredCleanupTask.cancel();
            retiredCleanupTask = null;
        }
    }

    /**
     * 每秒递减隔离窗口。
     *
     * <p>窗口结束且该世界已不在回滚中时解除隔离；若窗口结束但世界仍在回滚，
     * 最多再等 {@link #QUARANTINE_RESTORE_EXTRA_SECONDS} 秒，避免回滚操作异常残留
     * 导致该世界被永久隔离、启用队列空转。</p>
     */
    private void processRetiredArenas() {
        if (retiredArenas.isEmpty()) {
            stopRetiredCleanupTask();
            return;
        }

        boolean releasedAny = false;
        for (Map.Entry<String, RetiredArena> entry : new ArrayList<>(retiredArenas.entrySet())) {
            RetiredArena retired = entry.getValue();
            int remaining = retired.remainingSeconds() - 1;
            boolean restoring = plugin.getMapRestoreManager().isRestoring(retired.worldName());

            boolean windowOver = remaining <= 0 && (!restoring
                    || remaining <= -QUARANTINE_RESTORE_EXTRA_SECONDS);
            if (!windowOver) {
                retiredArenas.put(entry.getKey(),
                        new RetiredArena(retired.arena(), retired.worldName(), remaining));
                continue;
            }
            if (restoring) {
                plugin.getLogger().warning("Arena " + entry.getKey() + " exceeded the maximum quarantine wait but world "
                        + retired.worldName() + " is still rolling back; releasing the quarantine"
                        + " (a new match will wait for the rollback itself)");
            }

            retiredArenas.remove(entry.getKey());
            releasedAny = true;
            // 日志按真实原因分支：仍在回滚时不能说「可以再次启用」——那一刻启用请求会被
            // 回滚本身挡住（processEnableQueue 的 world-busy 检查），两句话连读会自相矛盾。
            if (restoring) {
                plugin.getLogger().info("Arena " + entry.getKey()
                        + " quarantine released while world " + retired.worldName()
                        + " is still rolling back; enable requests stay queued until the rollback finishes");
            } else {
                plugin.getLogger().info("Arena " + entry.getKey() + " quarantine finished, world "
                        + retired.worldName() + " can be enabled again");
            }
        }

        // 有世界被解封且仍有排队请求时，恢复启用队列处理
        if (releasedAny && !enableQueue.isEmpty()) {
            ensureEnableQueueTaskRunning();
        }
    }

    /** 该世界是否仍被某个退役实例的延迟 reset 占用。 */
    private boolean isWorldQuarantined(String worldName) {
        if (worldName == null) return false;
        for (RetiredArena retired : retiredArenas.values()) {
            if (worldName.equalsIgnoreCase(retired.worldName())) return true;
        }
        return false;
    }

    /**
     * 查找占用了同一世界的另一个竞技场（已就绪实例或启用队列中的定义）。
     *
     * <p>加载阶段已拒绝「一个世界对应多个竞技场」的配置（见 {@code ArenaManager.load()}），
     * 这里做运行期兜底：避免通过 {@code /hilltop enable}（启用队列）造出
     * 两个共享世界的活动实例（共享世界会让地图回滚互相破坏）。</p>
     *
     * @return 冲突的竞技场 ID；无冲突返回 null
     */
    private String findWorldConflict(String arenaId, String worldName) {
        if (worldName == null || worldName.isBlank()) return null;

        for (ArenaInstance active : activeArenas.values()) {
            if (!active.getArenaId().equals(arenaId) && worldName.equalsIgnoreCase(active.getWorldName())) {
                return active.getArenaId();
            }
        }
        for (String queuedId : enableQueue) {
            if (queuedId.equals(arenaId)) continue;
            ArenaDefinition queued = definitionManager.getArena(queuedId);
            if (queued != null && worldName.equalsIgnoreCase(queued.getWorldName())) return queuedId;
        }
        return null;
    }

    /**
     * Get an active arena instance by ID.
     *
     * @param arenaId arena ID
     * @return arena instance, or null if not running
     */
    public ArenaInstance getArena(String arenaId) {
        return activeArenas.get(arenaId);
    }

    /**
     * Get all active arena instances.
     */
    public Collection<ArenaInstance> getActiveArenas() {
        return Collections.unmodifiableCollection(activeArenas.values());
    }

    /**
     * Get the arena a player is currently in.
     *
     * @param player player
     * @return arena instance, or null if not in any arena
     */
    public ArenaInstance getPlayerArena(Player player) {
        String arenaId = playerArenaMap.get(player.getUniqueId());
        return arenaId == null ? null : activeArenas.get(arenaId);
    }

    /**
     * Join a player to an arena.
     *
     * @param player player
     * @param arenaId arena ID
     * @return true if joined successfully
     */
    public boolean joinArena(Player player, String arenaId) {
        // C3-01：显式 ID 先经定义侧归一化（ArenaRegistry.get 大小写不敏感，activeArenas 按规范 ID
        // 精确键查找）——否则 /hilltop join Arena1 会拿不到实例而误报 arena-not-found，
        // 与 stop/enable/disable 的归一化口径分裂。
        String canonicalId = arenaId;
        if (arenaId != null && !arenaId.isBlank()) {
            ArenaDefinition def = definitionManager.getArena(arenaId);
            if (def != null) canonicalId = def.getId();
        }
        ArenaInstance arena = canonicalId == null ? null : activeArenas.get(canonicalId);
        if (arena == null) {
            plugin.getLanguageManager().send(player, "arena-not-found", arenaId);
            return false;
        }

        if (arena.addPlayer(player)) {
            playerArenaMap.put(player.getUniqueId(), canonicalId);
            return true;
        }

        return false;
    }

    /**
     * Remove a player from their current arena.
     *
     * @param player player
     */
    public void leaveArena(Player player) {
        ArenaInstance arena = getPlayerArena(player);
        if (arena != null) {
            arena.removePlayer(player);
            playerArenaMap.remove(player.getUniqueId());
        }
    }

    /**
     * 玩家被移出竞技场时清除「玩家 → 竞技场」映射。
     *
     * <p>由 {@link ArenaInstance#removePlayer} / {@link ArenaInstance#removeOfflinePlayer} 统一回调。
     * 这两条路径既可能源自 {@link #leaveArena}，也可能源自批量踢人
     * （{@code stopGame()} / {@code finishSession()} / {@code resetNow()}），
     * 后者原先不会经过 {@code leaveArena}，映射因此残留：玩家已在大厅却仍被判为「在竞技场内」，
     * 导致登录落地、大厅复活点、退服重连窗口、烈焰蛋竞技场判定全部走错分支。</p>
     */
    public void forgetPlayerArena(UUID uuid) {
        if (uuid != null) playerArenaMap.remove(uuid);
    }

    /**
     * 竞技场退役时兜底清除该竞技场名下的全部映射。
     *
     * <p>离线玩家不会经过 {@code removePlayer}（他们走的是重连超时分支），
     * 因此退役/停止竞技场时需要按 arenaId 反查一次，避免这些条目指向已从
     * {@link #activeArenas} 移除的实例、变成永久垃圾。</p>
     */
    private void purgePlayerArenaMapping(String arenaId) {
        if (arenaId == null) return;
        playerArenaMap.entrySet().removeIf(entry -> arenaId.equals(entry.getValue()));
    }

    /**
     * Auto-join a player to any available arena.
     * Prefers arenas with more players (to avoid spreading players thin).
     *
     * @param player player
     * @return true if joined successfully
     */
    public boolean autoJoinArena(Player player) {
        // Get all available arenas
        List<ArenaInstance> available = new ArrayList<>();
        for (ArenaInstance arena : activeArenas.values()) {
            if (arena.isAvailable()) {
                available.add(arena);
            }
        }

        if (available.isEmpty()) {
            plugin.getLanguageManager().send(player, "no-arenas-available");
            return false;
        }

        // Sort by player count (descending) - prefer fuller arenas
        available.sort((a, b) -> Integer.compare(b.getPlayerCount(), a.getPlayerCount()));

        // Join the first one
        ArenaInstance arena = available.get(0);
        return joinArena(player, arena.getArenaId());
    }

    /**
     * Get the default arena (for /hilltop join with no arguments).
     */
    public ArenaInstance getDefaultArena() {
        ArenaDefinition defaultDef = definitionManager.getDefaultArena();
        if (defaultDef == null) {
            return null;
        }
        return activeArenas.get(defaultDef.getId());
    }

    /**
     * Get the first active arena (fallback when no default arena exists).
     */
    public ArenaInstance getFirstActiveArena() {
        return activeArenas.values().stream().findFirst().orElse(null);
    }

    /**
     * 解析目标竞技场 <b>ID</b>（可解析出已被禁用、尚无实例的竞技场）。
     *
     * <p>优先级：显式 ID → 玩家所在竞技场 → 默认竞技场 → 第一个已配置的竞技场。</p>
     *
     * <p><b>显式 ID 未命中不回退</b>：只要传入了非空 arenaId 但没有任何定义匹配，
     * 直接返回 null（调用方据此报 {@code arena-not-found}）——旧行为会静默落回
     * 「玩家所在 → 默认 → 第一个」链，`/hilltop enable <typo>` 会误操作另一个竞技场。
     * 仅 arenaId 为 null / 空白时才走回退链。</p>
     *
     * <p>与 {@link #resolveArena(String, Player)} 的区别：后者返回运行时实例，
     * 因此无法用于 {@code /hilltop enable} 这类需要操作「未启用竞技场」的场景。</p>
     *
     * @param arenaId 显式竞技场 ID（可为 null）
     * @param player  命令发送者（可为 null）
     * @return 竞技场 ID；显式 ID 未命中或（未提供 ID 且）无任何已配置竞技场时返回 null
     */
    public String resolveArenaId(String arenaId, Player player) {
        // 键必须归一化：ArenaRegistry.get() 大小写不敏感，但 activeArenas（以及 getArena / disableArena /
        // getStatus）都按定义里的规范 ID 做精确键查找；原样返回用户输入会让 /hilltop disable Arena1 之类的
        // 调用失配（拿不到实例、状态回落成 DISABLED）。
        // 只调用一次 getArena，保证 null 判定与取 ID 用的是同一个对象。
        if (arenaId != null && !arenaId.isBlank()) {
            ArenaDefinition explicit = definitionManager.getArena(arenaId);
            return explicit != null ? explicit.getId() : null;
        }
        if (player != null) {
            String current = playerArenaMap.get(player.getUniqueId());
            if (current != null) return current;
        }
        ArenaDefinition def = definitionManager.getDefaultArena();
        if (def != null) return def.getId();

        List<ArenaDefinition> all = definitionManager.getRegistry().list();
        return all.isEmpty() ? null : all.get(0).getId();
    }

    /**
     * Resolve the target arena for a command.
     * Priority: explicit arenaId → player's current arena → default arena → first active arena.
     *
     * <p><b>显式 ID 未命中不回退</b>：只要传入了非空 arenaId 但没有任何活动实例匹配，
     * 直接返回 null（调用方据此报 {@code arena-not-found}）——旧行为会静默落回
     * 「玩家所在 → 默认 → 第一个活动」链，`/hilltop stop <typo>` 会停掉另一个竞技场的对局。
     * 仅 arenaId 为 null / 空白时才走回退链。</p>
     *
     * @param arenaId explicit arena ID (may be null)
     * @param player  command sender if a player (may be null)
     * @return resolved arena, or null if none found (explicit ID given but unknown → also null)
     */
    public ArenaInstance resolveArena(String arenaId, Player player) {
        if (arenaId != null && !arenaId.isBlank()) {
            // 先精确命中活动实例（原有语义保留）；再按定义归一化大小写查一次
            // （ArenaRegistry.get() 大小写不敏感，但 activeArenas 按规范 ID 精确键）。
            // 两种情况都未命中时直接返回 null，绝不掉进回退链（M-09：打错的 ID 静默改靶）。
            ArenaInstance explicit = activeArenas.get(arenaId);
            if (explicit != null) return explicit;
            ArenaDefinition explicitDef = definitionManager.getArena(arenaId);
            if (explicitDef == null) return null;
            return activeArenas.get(explicitDef.getId());
        }
        if (player != null) {
            ArenaInstance playerArena = getPlayerArena(player);
            if (playerArena != null) return playerArena;
        }
        ArenaInstance def = getDefaultArena();
        if (def != null) return def;
        return getFirstActiveArena();
    }

    /**
     * 重读 arenas.yml 里的竞技场定义，并把 {@code enabled} 的**翻转**立即应用（入队 / 退役）。
     *
     * <p><b>安全性（为什么可以在对局进行中调用）：</b>{@link ArenaInstance} 在构造时就把
     * {@link ArenaDefinition} 存成自己的 {@code volatile definition} 快照（见
     * {@code ArenaInstance#definition}），本方法只替换 {@code definitionManager} 的 registry，
     * 全程不触碰 {@code activeArenas}、不调 {@code stopGame()} / {@code disableArena()}
     * / {@code retireArena()}，也不动玩家映射与地图回滚记账。因此运行中的实例继续用旧快照
     * 跑完本局（对局中改 arenas.yml 不会让在打的玩家掉线或换数值）；受影响的只有
     * 「之后新建的实例」与「之后按 ID / 世界解析到的命令目标」，与
     * {@code SetupWizard#finishDeployment} 早已在用的路径完全一致。</p>
     *
     * <p><b>L4：{@code enabled} 的翻转必须立即生效。</b>旧实现只重建 registry，而
     * {@code /hilltop reloadconfig} 的恢复性入队被 {@code arenasBefore == 0} 门控
     * （只有「本进程此前 0 个定义」才重新入队，见 {@code HilltopCommandHandler}），
     * 因此日常改完 {@code enabled: true} 后执行 reloadconfig，竞技场<b>永远不会</b>入队 ——
     * 而文案却承诺「改完执行 reloadconfig 即可生效」。现在按「新旧 registry 的 enabled 差异」
     * 精确应用翻转：只有管理员真的在文件里改了这一个布尔值才会入队 / 退役。</p>
     *
     * <p><b>为什么只认「翻转」而不是「定义里写着 true 却没有实例」</b>：后者会把管理员运行期
     * {@code /hilltop disable} 掉的竞技场在每一次 reloadconfig 时悄悄打开 —— 那正是
     * {@code arenasBefore == 0} 那道安全闸要防的事。{@code /hilltop disable} 不改文件，
     * 因此「文件里的值变了」与「管理员运行期关过它」在翻转判定下天然可区分。</p>
     *
     * <p>新出现的竞技场（旧 registry 里没有该 ID）不在这里入队：与启动时一样，
     * 是否自动启用由 {@code settings.auto-start-arenas} 与管理员显式 {@code /hilltop enable} 决定，
     * 也给管理员留出「先补完部署再开局」的机会。</p>
     *
     * <p>本方法刻意<b>不</b>把任何竞技场无条件放进启用队列：向导部署完成时也调用本方法，
     * 不能被连带启用无关竞技场。</p>
     *
     * @return 重载后 registry 里的定义数量（arenas.yml 仍不可用时为 0）
     */
    public int reloadDefinitions() {
        // 比较基线：优先用「上一次重载确认过的值」（见 lastAppliedEnabled），没有（本进程第一次
        // 重载）才退回当前 registry。
        //
        // L4-FLIP-SWALLOWED：旧实现只用「当前 registry」当 before。而 A1 的不变量
        // 「写盘成功 ⇒ 立即 load()」把每一次 admin 写盘（向导点击、部署命令、管理 GUI 的
        // 删点/删村/删节点）都变成了隐式重建 —— 管理员先手改文件、再在游戏里点一下向导，
        // registry 就已经被那次写盘刷新成新值；等他执行 /hilltop reloadconfig 时
        // 「重载前」的快照已经等于文件，翻转永远检测不到，竞技场既不入队也不退役，
        // 而文案承诺它立即生效。用一份只由本方法维护的基线就能绕开这个交错：
        // 它记录的是「管理员上一次确认过的 enabled」，admin 写盘不会动它。
        Map<String, Boolean> effectiveBefore = new LinkedHashMap<>();
        for (ArenaDefinition definition : definitionManager.getRegistry().list()) {
            effectiveBefore.put(definition.getId(), definition.isEnabled());
        }
        if (!lastAppliedEnabled.isEmpty()) {
            // 基线里有的以基线为准（它才是「上次真正比较过的」）；registry 里新增的 ID
            // （新导入的竞技场）沿用当前值 —— 与原有语义一致，新增场不在这里入队。
            effectiveBefore.putAll(lastAppliedEnabled);
        }

        definitionManager.reload();
        int loaded = definitionManager.getRegistry().size();
        int flipped = applyEnabledFlips(effectiveBefore);

        // 基线推进到文件此刻的内容。之所以在 applyEnabledFlips 之后才写：
        // 它自己会调 enableArena / disableArena，那些都不改文件里的 enabled，
        // 所以这里取到的仍是「管理员写在文件里的值」。
        lastAppliedEnabled.clear();
        for (ArenaDefinition definition : definitionManager.getRegistry().list()) {
            lastAppliedEnabled.put(definition.getId(), definition.isEnabled());
        }

        plugin.getLogger().info("Reloaded arena definitions (" + loaded + " loaded)"
                + (flipped == 0 ? "" : ", applied " + flipped + " 'enabled' change(s)"));
        return loaded;
    }

    /**
     * 把 registry 里 {@code enabled} 相对旧快照的翻转应用到运行时状态。
     *
     * <p>{@code false → true} 走 {@link #enableArena(String)}（串行启用队列，世界仍在退役隔离窗口内
     * 时自动排队重试）；{@code true → false} 走 {@link #disableArena(String)}（内部完成踢人 /
     * 归还背包 / 退役隔离登记）。两者都不直接操作实例，因此对局进行中的实例只会被
     * {@code disableArena} 拒绝 —— 此时如实打一条 WARNING 说明「本局打完后才生效」，不留静默。</p>
     *
     * @param enabledBefore 重载前各竞技场的 {@code enabled} 值（ID → 值）
     * @return 实际应用了翻转的竞技场数量
     */
    private int applyEnabledFlips(Map<String, Boolean> enabledBefore) {
        int applied = 0;
        for (ArenaDefinition definition : definitionManager.getRegistry().list()) {
            String arenaId = definition.getId();
            Boolean before = enabledBefore.get(arenaId);
            // 旧 registry 里没有 = 新增竞技场：与启动语义一致，等 auto-start 或显式 enable 处理
            if (before == null || before == definition.isEnabled()) continue;

            if (definition.isEnabled()) {
                if (enableArena(arenaId)) {
                    applied++;
                    plugin.getLogger().info("arenas.yml now enables " + arenaId
                            + ": added it to the enable queue (this reload takes effect immediately)");
                }
                // enableArena 被拒时自己已打 WARNING 点名原因（缺 core / 世界冲突 / 未加载）
            } else {
                String result = disableArena(arenaId);
                applied++;
                if ("arena-disable-in-progress".equals(result)) {
                    // 对局进行中不能踢人：登记待退役，本局打完后由
                    // ArenaInstance#completeResetAfterRestore 回调 applyPendingDisable 兑现。
                    // 旧实现只打日志不记录，于是「之后不会再被启用」是一句空话（L4-MIDMATCH-WARNING-LIES）。
                    pendingDisables.putIfAbsent(arenaId, System.currentTimeMillis());
                    plugin.getLogger().warning("arenas.yml now disables " + arenaId
                            + ", but a match is in progress: the instance keeps running this game"
                            + " and will be retired as soon as it finishes"
                            + " (the arena stays joinable until then; run /hilltop stop " + arenaId
                            + " to end it now)");
                } else {
                    // 已立即退役：登记不再需要（若有上一次未兑现的请求，也一并作废）
                    pendingDisables.remove(arenaId);
                    plugin.getLogger().info("arenas.yml now disables " + arenaId + ": " + result
                            + " (this reload takes effect immediately)");
                }
            }
        }
        return applied;
    }

    /**
     * 兑现「对局结束后退役」的承诺（L4-MIDMATCH-WARNING-LIES）。
     *
     * <p>由 {@link ArenaInstance#completeResetAfterRestore()} 在实例回到空闲 WAITING 时回调：
     * 此刻对局已结束、地图已回滚完成，{@code disableArena} 不会再被「对局进行中」拒绝。</p>
     *
     * <p>登记来自 {@link #applyEnabledFlips}（管理员在文件里把 {@code enabled} 改成 false 时
     * 该竞技场正在打）。兑现时重新读一次文件里的 {@code enabled}：管理员可能在对局期间又把它
     * 改回 true，那种情况下应<b>取消</b>这次待退役请求，而不是照旧关掉。</p>
     *
     * @param arenaId 竞技场 ID
     * @return true = 本次调用真的把它退役了
     */
    public boolean applyPendingDisable(String arenaId) {
        if (arenaId == null) return false;
        if (pendingDisables.remove(arenaId) == null) return false;

        ArenaDefinition definition = definitionManager.getArena(arenaId);
        if (definition != null && definition.isEnabled()) {
            // 对局期间管理员把 enabled 改回了 true → 撤销退役请求
            plugin.getLogger().info("Pending disable for " + arenaId
                    + " cancelled: arenas.yml now says enabled: true again");
            return false;
        }

        String result = disableArena(arenaId);
        if ("arena-disable-in-progress".equals(result)) {
            // 理论上到不了（回调点在回滚完成后、状态已 WAITING）。真到了就重新登记，
            // 宁可下一次再试，也不能把这条请求悄悄丢掉。
            pendingDisables.putIfAbsent(arenaId, System.currentTimeMillis());
            plugin.getLogger().warning("Pending disable for " + arenaId
                    + " could not be applied yet (" + result + "); it stays queued");
            return false;
        }
        plugin.getLogger().info("Pending disable for " + arenaId + " applied after the match ended: " + result);
        return true;
    }

    /** 是否有针对该竞技场的「对局结束后退役」请求尚未兑现（诊断用）。 */
    public boolean hasPendingDisable(String arenaId) {
        return arenaId != null && pendingDisables.containsKey(arenaId);
    }

    /**
     * 让所有活动竞技场的 AdminDeployManager 重新从 arenas.yml 读取部署数据。
     *
     * <p>每个 {@code AdminDeployManager} 在构造时就把整份 arenas.yml 读进内存副本，
     * {@code saveSpawnPoints()} 时整份写回。因此重置竞技场 A（删掉 A 的键）之后，
     * 管理员只要在竞技场 B 执行一次部署命令，B 就会用构造时的旧副本回写，
     * 把 A 被删掉的键全部「复活」（重启后表现为「重置没生效」）。
     * 删除了某竞技场的键之后必须调用本方法，让其它竞技场改用最新文件内容。</p>
     *
     * <p>逐个竞技场做异常隔离：单个竞技场重读失败只记录日志，不影响其余竞技场。</p>
     */
    public void reloadAllDeploymentData() {
        for (ArenaInstance arena : new ArrayList<>(getActiveArenas())) {
            if (arena == null) continue;
            try {
                GameManager gameManager = arena.getGameManager();
                if (gameManager == null || gameManager.getAdminDeployManager() == null) continue;
                gameManager.getAdminDeployManager().loadSpawnPoints();
            } catch (Exception exception) {
                plugin.getLogger().log(java.util.logging.Level.SEVERE,
                        "Failed to reload arena deployment data, skipped: " + arena.getArenaId(), exception);
            }
        }
    }

    // ========== arenas.yml settings 段（全局设置，转发给定义管理器读取） ==========

    /** 插件启动时是否自动启用所有已启用的竞技场（{@code settings.auto-start-arenas}，缺省 true） */
    public boolean isAutoStartArenas() {
        return definitionManager.isAutoStartArenas();
    }

    /** 玩家退服时是否自动离开竞技场（{@code settings.auto-leave-on-quit}，缺省 true） */
    public boolean isAutoLeaveOnQuit() {
        return definitionManager.isAutoLeaveOnQuit();
    }

    /** 游戏开始倒计时（秒，{@code settings.start-countdown}，缺省 10） */
    public int getStartCountdownSeconds() {
        return definitionManager.getStartCountdownSeconds();
    }

    /** 竞技场重置延迟（tick，{@code settings.arena-reset-delay} 秒 × 20，缺省 100 tick = 5 秒） */
    public long getArenaResetDelayTicks() {
        return definitionManager.getArenaResetDelaySeconds() * 20L;
    }

    // ========== World Management (参考 BedWars1058) ==========

    /**
     * 大厅出生点（来自 arenas.yml 的 lobby.world + lobby.spawn）。
     * 未配置或世界未加载时返回 null。
     */
    public Location getLobbySpawn() {
        return definitionManager.getLobbySpawn();
    }

    /**
     * 把当前位置写为大厅出生点（fix4 反馈9，{@code /hilltop lobby setspawn}）。
     * 写盘走定义管理器的「重读盘 + 只改 lobby.spawn 键」路径，写后即时生效。
     *
     * @param location 新的出生点（须位于大厅世界；世界校验由命令层完成）
     * @return true = 已写入磁盘并同步内存；false = 写盘失败
     */
    public boolean setLobbySpawn(Location location) {
        return definitionManager.updateLobbySpawn(location);
    }

    /**
     * 降级路径：{@code lobby.world} 未配置或世界不存在时，在<b>任意世界</b>设置大厅出生点，
     * 同时把 {@code lobby.world} 写为当前位置的世界（{@code /hilltop lobby setspawn} 专用）。
     *
     * <p>判定与写盘都委托 {@link ArenaManager#isConfiguredLobbyWorldMissing()} /
     * {@link ArenaManager#updateLobbySpawnAndWorld(Location)}；命令层先判再调，
     * 正常路径（大厅世界存在）仍走 {@link #setLobbySpawn(Location)} 的严格校验。</p>
     *
     * @param location 管理员当前位置
     * @return true = 已写入磁盘并同步内存；false = 写盘失败
     */
    public boolean setLobbySpawnAndWorld(Location location) {
        return definitionManager.updateLobbySpawnAndWorld(location);
    }

    /**
     * {@code lobby.world} 是否未配置 / 指向的世界当前不存在（只看显式配置，不含主世界回退）。
     *
     * <p>供 {@code /hilltop lobby setspawn} 判断是否走「任意世界」降级路径，
     * 以及向导完成提示判断大厅是否配置好。</p>
     */
    public boolean isConfiguredLobbyWorldMissing() {
        return definitionManager.isConfiguredLobbyWorldMissing();
    }

    /** {@code lobby.spawn} 是否仍是出厂占位值（{@code 0.5 / 100.0 / 0.5}），见 {@link ArenaManager} */
    public boolean isLobbySpawnFactoryDefault() {
        return definitionManager.isLobbySpawnFactoryDefault();
    }

    /**
     * 大厅世界（未配置或未加载返回 null）。
     */
    public World getLobbyWorld() {
        String name = definitionManager.getLobbyWorldName();
        return name == null ? null : Bukkit.getWorld(name);
    }

    /**
     * Check if a world is a lobby world.
     * ✅ 用于监听器判断是否在大厅世界（需要保护）
     *
     * <p>大小写不敏感比较（fix4 附带修复，仿 P2-29/C2-01）：Bukkit 的世界查找不区分大小写
     * （{@code Bukkit.getWorld("lobby")} 能找到文件夹为 {@code Lobby} 的世界），若此处精确
     * {@code equals} 而 arenas.yml 的 {@code lobby.world} 大小写与实际文件夹不符，大厅保护 /
     * 大厅复活 / 准入判定会全部静默失效。{@link #getLobbySpawn()} 走的是大小写不敏感的
     * Bukkit 查找，两边口径由此统一。</p>
     *
     * @param worldName world name
     * @return true if it's the lobby world
     */
    public boolean isLobbyWorld(String worldName) {
        if (worldName == null) return false;
        String lobbyWorld = definitionManager.getLobbyWorldName();
        return lobbyWorld != null && lobbyWorld.equalsIgnoreCase(worldName);
    }

    /**
     * 传送玩家回大厅（大厅未配置时回退到主世界出生点）。
     */
    public void sendToLobby(Player player) {
        Location spawn = getLobbySpawn();
        player.teleport(spawn != null ? spawn : Bukkit.getWorlds().get(0).getSpawnLocation());
    }

    /**
     * 将玩家置于大厅状态：传送到大厅出生点并重置血量/饱食/模式/药水/飞行。
     * 玩家已在大厅时不重复传送（避免每次进服拉扯视角）。
     *
     * @return true 表示执行了传送
     */
    public boolean applyLobbyState(Player player) {
        boolean teleported = false;
        Location spawn = getLobbySpawn();
        if (spawn != null && (player.getWorld() != spawn.getWorld()
                || player.getLocation().distanceSquared(spawn) > 4.0)) {
            player.teleport(spawn);
            teleported = true;
        }

        player.setGameMode(org.bukkit.GameMode.SURVIVAL);
        player.setHealth(player.getMaxHealth());
        player.setFoodLevel(20);
        player.setSaturation(20f);
        player.setFireTicks(0);
        player.setFallDistance(0f);
        player.setAllowFlight(false);
        player.setFlying(false);
        for (var effect : new ArrayList<>(player.getActivePotionEffects())) {
            player.removePotionEffect(effect.getType());
        }
        return teleported;
    }

    /**
     * Get the arena instance by world name.
     * ✅ 用于根据世界查找对应的竞技场
     *
     * <p>世界唯一性由 {@code ArenaManager.load()}（加载阶段拒绝重复世界的定义）与
     * {@link #findWorldConflict(String, String)}（启用阶段兜底）共同保证，
     * 因此同一世界最多只有一个活动实例，这里的首次命中即唯一结果。</p>
     *
     * @param worldName world name
     * @return arena instance, or null if not found
     */
    public ArenaInstance getArenaByWorld(String worldName) {
        if (worldName == null) return null;

        for (ArenaInstance arena : activeArenas.values()) {
            if (worldName.equalsIgnoreCase(arena.getWorldName())) {
                return arena;
            }
        }

        return null;
    }

    /**
     * Get the definition manager (for admin commands).
     */
    public ArenaManager getDefinitionManager() {
        return definitionManager;
    }

    /**
     * Check if a player is in any arena.
     */
    public boolean isInArena(Player player) {
        return playerArenaMap.containsKey(player.getUniqueId());
    }

    /**
     * 按给定状态顺序统计活动竞技场数量。
     *
     * <p>返回数组与 {@code states} 一一对应（调用方按返回顺序拼到 i18n 文本里）。
     * {@code counts[0]} 恒为 {@link #activeArenas} 的全量大小，因此<b>调用方必须把所有
     * {@link ArenaInstance#getState()} 的可达取值都列进 {@code states}</b>，否则未列出的状态
     * 会「计入总数却不落入任何桶」，分桶之和与 {@code counts[0]} 对不上。</p>
     *
     * <p>正确调用见 {@code ArenaCommand#handleArenas}：WAITING / STARTING / RUNNING / ENDING /
     * VICTORY / DEFEAT 六个状态已全部覆盖。注意 {@code VICTORY} / {@code DEFEAT} 并不是瞬时值 ——
     * {@code ArenaInstance.beginEndSequence()} 会把竞技场稳定停在这两态直到结算倒计时
     * （{@code defeat-countdown-seconds}）走完才转 {@code ENDING}，是可被 {@code /hilltop arenas}
     * 观察到的窗口。{@code WAVE_INTERMISSION} 只属于 {@code GameManager}，{@code ArenaInstance}
     * 从不停留在该状态，故不需要列出。</p>
     */
    public int[] countByState(GameState... states) {
        int[] counts = new int[states.length + 1];
        for (ArenaInstance arena : activeArenas.values()) {
            GameState state = arena.getState();
            for (int i = 0; i < states.length; i++) {
                if (state == states[i]) {
                    counts[i + 1]++;
                    break;
                }
            }
        }
        counts[0] = activeArenas.size();
        return counts;
    }
}
