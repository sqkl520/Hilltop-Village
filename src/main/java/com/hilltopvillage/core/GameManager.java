package com.hilltopvillage.core;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.admin.AdminDeployManager;
import com.hilltopvillage.arena.ArenaDefinition;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.arena.ZoneBinding;
import com.hilltopvillage.config.ConfigManager;
import com.hilltopvillage.config.GameConfig;
import com.hilltopvillage.mechanics.NodeSystem;
import com.hilltopvillage.util.DisplayEntityManager;
import com.hilltopvillage.util.LanguageManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.scheduler.BukkitTask;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class GameManager {

    private final HilltopVillagePlugin plugin;
    private final String arenaId;
    private GameState state;
    private int currentWave;
    private int totalWaves;
    /** 本波开始刷怪的时间戳（毫秒）；波次超时保险据此计算该波已持续多久（P0-C） */
    private long waveStartMillis;
    /** 本波是否已执行过超时保险的第一阶段（传送+高亮），避免每 3 秒重复传送 */
    private boolean waveStuckRelocated;
    /**
     * 本波刷怪批次是否仍在补刷；由 {@link WaveManager#spawnWave(int, Runnable)} 的完成回调复位。
     * {@link WaveManager#isWaveCleared()} 只认 {@code activeMobs}，刷怪点找不到安全落点时批次
     * 只增计数不登记实体，activeMobs 会在仍有剩余批次时提前为空而被误判清波（剩余只数静默丢弃）。
     * 读写均在主线程（调度任务），无需 volatile。
     */
    private boolean waveSpawning = false;
    /** 第一阶段（传送高亮）之后，再宽限多少秒仍未清波则强制清除残怪（第二阶段硬兜底） */
    private static final int WAVE_STUCK_PURGE_GRACE_SECONDS = 15;
    private final ConcurrentHashMap<UUID, PlayerData> playerDataMap;
    private final Set<UUID> players;
    /**
     * 结算期标志（P2-13）：{@link #haltGame()} 已调用（结算倒计时窗口）但状态尚未切换。
     *
     * <p>{@code haltGame()} 刻意不改变 {@link GameState}（结算期间玩家留在场上查看战报），
     * 于是 {@link #isGameRunning()} 在结算窗口内仍返回 true，锤/修节点等门控因此放行。
     * 本标志把「停止波次调度但仍在结算倒计时」这一段单独标出来，供
     * {@link #isSettlementPhase()} 做统一口径的门控。</p>
     *
     * <p>置位：{@link #haltGame()}；复位：{@link #endGame(boolean)} / {@link #stopGame()} /
     * {@link #startGame()}（新局开始）。若全部收尾路径都未走到（异常），保持 true 是保守方向
     * ——门控继续拒绝玩法动作，而不是放行。volatile：门控发生在事件线程，置位在结算调度路径。</p>
     */
    private volatile boolean settlementPhase = false;
    private final WaveManager waveManager;
    private final NodeSystem nodeSystem;
    private final DisplayEntityManager displayEntityManager;
    private final AdminDeployManager adminDeployManager;
    private final ConfigManager configManager;
    private Location coreLocation;
    private World gameWorld;
    private BukkitTask waveCheckTask;
    /** 休整期「排队下一波」的延迟任务句柄（取消见 {@link #cancelWaveScheduler()}） */
    private BukkitTask waveSchedulerTask;
    private List<Location> arenaSpawnPoints;
    /**
     * 怪物刷怪点（STORY-1.2：与玩家出生点分离的第二套坐标）。
     *
     * <p>向后兼容：旧存档的 {@code mob-spawn-points} 为空时，刷怪回退到玩家出生点
     * （{@link #getMobSpawnPointsView()} 内部处理），因此本字段为空<b>不</b>代表刷不了怪。</p>
     */
    private List<Location> arenaMobSpawnPoints;
    /** 游戏自然结束（胜利/失败）时的回调，由 ArenaInstance 注入用于状态机同步与统计结算 */
    private java.util.function.Consumer<Boolean> onGameEndCallback;

    /**
     * 设置游戏自然结束回调（ArenaInstance 用于同步竞技场状态机与统计结算）
     * @param callback 参数为 true 表示胜利，false 表示失败
     */
    public void setOnGameEndCallback(java.util.function.Consumer<Boolean> callback) {
        this.onGameEndCallback = callback;
    }

    /**
     * 多竞技场构造函数（每个竞技场实例拥有独立的 GameManager）
     * @param plugin 插件实例
     * @param arenaId 竞技场 ID
     * @param world 竞技场世界
     * @param coreLocation 核心位置
     * @param spawnPoints 生成点列表
     */
    public GameManager(HilltopVillagePlugin plugin, String arenaId, World world, Location coreLocation, List<Location> spawnPoints) {
        this(plugin, arenaId, world, coreLocation, spawnPoints, List.of());
    }

    /**
     * 多竞技场构造函数（带怪物刷怪点）。
     *
     * @param plugin 插件实例
     * @param arenaId 竞技场 ID
     * @param world 竞技场世界
     * @param coreLocation 核心位置
     * @param spawnPoints 玩家出生点列表
     * @param mobSpawnPoints 怪物刷怪点列表（null/空 = 未部署，刷怪回退到玩家出生点）
     */
    public GameManager(HilltopVillagePlugin plugin, String arenaId, World world, Location coreLocation,
                       List<Location> spawnPoints, List<Location> mobSpawnPoints) {
        this.plugin = plugin;
        this.arenaId = arenaId;
        this.arenaSpawnPoints = new ArrayList<>(spawnPoints == null ? List.of() : spawnPoints);
        this.arenaMobSpawnPoints = new ArrayList<>(mobSpawnPoints == null ? List.of() : mobSpawnPoints);
        this.state = GameState.WAITING;
        this.currentWave = 0;
        this.playerDataMap = new ConcurrentHashMap<>();
        this.players = Collections.newSetFromMap(new ConcurrentHashMap<>());

        // 多竞技场模式：使用传入的参数
        this.gameWorld = world;
        this.coreLocation = coreLocation;

        // configManager 必须在 totalWaves 赋值前初始化，确保从 GameConfig 读取。
        // 使用插件级共享单例（而非 new ConfigManager(plugin)）：否则每个竞技场会持有
        // 一份独立的 GameConfig 快照，导致 GUI / reloadconfig 的修改对 NodeSystem、
        // WaveManager 等读不到（须重启才生效），且与 SetupWizard 的 saveToFile() 写入
        // 不同实例、互相覆盖。GameConfig 是只读快照，共享无副作用。
        this.configManager = plugin.getConfigManager();
        this.totalWaves = configManager.getActiveConfig().getVictoryWaves();
        this.waveManager = new WaveManager(this);
        this.nodeSystem = new NodeSystem(this);
        // fix6 Y4-A2：DisplayEntityManager 收窄为无构造参数的纯粒子工具（清理队列链已删）
        this.displayEntityManager = new DisplayEntityManager();
        this.adminDeployManager = new AdminDeployManager(plugin, this);
    }

    /**
     * 获取竞技场 ID
     */
    public String getArenaId() {
        return arenaId;
    }

    /**
     * 本竞技场的人数下限。
     *
     * <p>以该竞技场自己在 arenas.yml 里的 {@code game.min-players} 为准
     * （即 {@link ArenaInstance#getMinPlayers()}）——玩家可能有意把某个竞技场配成单人开局，
     * 全局 game-settings.yml 的 min-players 只作为拿不到竞技场实例时的兜底。
     * 两个消费者（{@code ArenaInstance} 的自动开局判定与这里的开局校验/人数不足判负）
     * 必须取同一个值，否则会出现「竞技场认为已达标 → 进入 RUNNING，
     * 但 GameManager 因人数不足直接 return，既不刷怪也不走波次」的卡死对局。</p>
     *
     * <p>刻意<b>不缓存到字段</b>：GameManager 在本竞技场 {@code ArenaInstance} 的构造期间创建，
     * 那时实例尚未注册进 {@link MultiArenaManager}，缓存会把兜底值固化下来。
     * 两处调用（开局校验、人数不足判负）都不在热路径上，实时查询开销可忽略。</p>
     */
    private int getArenaMinPlayers() {
        ArenaInstance arena = liveArena();
        return arena != null ? arena.getMinPlayers() : configManager.getActiveConfig().getMinPlayers();
    }

    /**
     * 本竞技场的通关波数。
     *
     * <p>与 {@link #getArenaMinPlayers()} 同理：per-arena 值优先，拿不到实例时回落到全局
     * {@code game-settings.yml}。之所以要实时取，是因为 {@code ArenaInstance.getTotalWaves()}
     * 已把 {@code arenas.<id>.game.victory-waves} 显示在记分板上——若这里仍读全局值，
     * 就会出现「记分板写 20 波、实际第 10 波就结算」的显示与逻辑不一致。</p>
     */
    private int getArenaVictoryWaves() {
        ArenaInstance arena = liveArena();
        return arena != null ? arena.getTotalWaves() : configManager.getActiveConfig().getVictoryWaves();
    }

    /** 本竞技场的波次间隔秒数；per-arena 值优先，拿不到实例时回落全局值。 */
    private int getArenaWaveIntervalSeconds() {
        ArenaInstance arena = liveArena();
        return arena != null ? arena.getWaveIntervalSeconds() : configManager.getActiveConfig().getWaveIntervalSeconds();
    }

    /**
     * 本竞技场对应的活动实例；未启用（或正被启用队列加载）时返回 null。
     *
     * <p>刻意<b>不缓存</b>：GameManager 在本竞技场 {@code ArenaInstance} 的构造期间创建，
     * 那时实例尚未注册进 {@link MultiArenaManager}，缓存会把 null 或全局兜底值固化下来。</p>
     */
    private ArenaInstance liveArena() {
        MultiArenaManager multiArenaManager = plugin.getMultiArenaManager();
        return multiArenaManager == null ? null : multiArenaManager.getArena(arenaId);
    }

    /**
     * 本竞技场生效的节点搜索半径（M-14 死配置接线，作者决策 D-1「per-arena 优先、全局兜底」）。
     *
     * <p>{@code arenas.<id>.node-search-radius} 大于 0 时以它为准；未配置（读入 0，即
     * 旧存档缺键或出厂模板未填）时回退全局 {@code game-settings.yml} 的 {@code nodes.search-radius}。
     * 值 {@code <=0} 按既有语义表示禁用节点寻路，两个 AI Goal 各自处理。</p>
     *
     * <p>与 {@link #getArenaMinPlayers()} 同范式：实时查询不缓存（构造期实例还没注册进
     * MultiArenaManager，缓存会把兜底值固化）；调用点是 30-tick 节流的 retarget 非热路径。</p>
     */
    public int getNodeSearchRadius() {
        ArenaInstance arena = liveArena();
        ArenaDefinition definition = arena != null ? arena.getDefinition() : null;
        if (definition != null && definition.getNodeSearchRadius() > 0) {
            return definition.getNodeSearchRadius();
        }
        return configManager.getActiveConfig().getNodeSearchRadius();
    }

    /** 本竞技场生效的刷怪半径下限；per-arena {@code spawn-radius-min} 大于 0 时优先，否则全局兜底（M-14）。 */
    public int getSpawnRadiusMin() {
        ArenaInstance arena = liveArena();
        ArenaDefinition definition = arena != null ? arena.getDefinition() : null;
        if (definition != null && definition.getSpawnRadiusMin() > 0) {
            return definition.getSpawnRadiusMin();
        }
        return configManager.getActiveConfig().getSpawnRadiusMin();
    }

    /** 本竞技场生效的刷怪半径上限；per-arena {@code spawn-radius-max} 大于 0 时优先，否则全局兜底（M-14）。 */
    public int getSpawnRadiusMax() {
        ArenaInstance arena = liveArena();
        ArenaDefinition definition = arena != null ? arena.getDefinition() : null;
        if (definition != null && definition.getSpawnRadiusMax() > 0) {
            return definition.getSpawnRadiusMax();
        }
        return configManager.getActiveConfig().getSpawnRadiusMax();
    }

    /**
     * 本竞技场生效的刷怪 Y 偏移；per-arena {@code spawn-y-offset} 配置过（非 0）时优先，
     * 否则全局 {@code spawning.spawn-y-offset} 兜底（M-14）。
     *
     * <p>0 是两层的合法值（= 不偏移），因此判定用「!= 0」而非「> 0」——负数偏移（生成点下方）同样合法。</p>
     */
    public int getSpawnYOffset() {
        ArenaInstance arena = liveArena();
        ArenaDefinition definition = arena != null ? arena.getDefinition() : null;
        if (definition != null && definition.getSpawnYOffset() != 0) {
            return definition.getSpawnYOffset();
        }
        return configManager.getActiveConfig().getSpawnYOffset();
    }

    public void startGame() {
        if (state != GameState.WAITING) return;
        if (players.size() < getArenaMinPlayers()) return;

        // Check if spawn points are configured
        if (!hasSpawnPoints()) {
            plugin.getLogger().warning("Cannot start game: No spawn points configured!");
            // 走 i18n（每个玩家各自语言），与 ArenaSelectionGUI 的未部署提示保持同一套键
            broadcastI18n("arena-no-spawn-points");
            return;
        }

        // STORY-1.2 双保险：仅当两套点都为空时才拦截（旧存档双用回退的场不在此列，
        // 它们在 hasSpawnPoints() 已通过、hasEffectiveMobSpawnPoints() 同样通过）
        if (!hasEffectiveMobSpawnPoints()) {
            plugin.getLogger().warning("Cannot start game: No mob spawn points configured for arena " + arenaId + "!");
            broadcastI18n("arena-no-mob-spawns");
            return;
        }

        // P2-13：新一局开始，清除结算期标志（上一局异常路径未复位的兜底）
        settlementPhase = false;

        // 旧存档双用告警（每局一次）：spawn-points 非空但 mob-spawn-points 为空时，
        // 怪物与玩家将共用同一套坐标 —— 提醒服主补部署怪物刷怪点
        if (isLegacyDualUseSpawns()) {
            plugin.getLogger().warning("Arena " + arenaId + " uses legacy dual-use spawn points "
                    + "(mob-spawn-points not deployed): mobs will spawn at player spawn locations. "
                    + "Please deploy dedicated mob spawn points with /hilltop deploy addmobspawn.");
        }

        state = GameState.STARTING;
        broadcastI18n("game-start");

        // 从配置文件加载节点（同步，无需回调）
        nodeSystem.loadNodesFromConfig();
        // 新一局开始：loadNodesFromConfig 为了让管理员 reload（/hilltop deploy reloadnodes）
        // 保留现场，会沿用同坐标节点的血量与 active 状态。这里是唯一真正的开局点
        // （ArenaInstance.onGameStart → startGame），因此在此显式重置，避免残血/已摧毁节点跨局残留。
        nodeSystem.resetAllNodes();
        nodeSystem.applyAllBuffs();
        state = GameState.RUNNING;
        currentWave = 0;
        // 每局开始时重读通关波数：竞技场此刻必然已注册进 MultiArenaManager，能拿到 per-arena 值，
        // 同时管理 GUI 在上一局结束后改过的参数也会在此生效（构造函数那次赋值只是未开局时的兜底）
        this.totalWaves = getArenaVictoryWaves();
        startNextWave();
    }

    public void startNextWave() {
        // 入口先作废排队句柄：上一波结束时的排队若未被中断（如结算打断），
        // 本调用与残留回调会各自推进一次，形成双开波次。
        cancelWaveScheduler();

        if (state == GameState.DEFEAT || state == GameState.VICTORY) return;

        currentWave++;
        if (currentWave > totalWaves) {
            endGame(true);
            return;
        }

        state = GameState.RUNNING;

        broadcastI18n("wave-start", currentWave);

        // 波次刷新时复活阵亡玩家（需要至少一个活跃节点）
        respawnDeadPlayers();

        // 先置位再刷：spawnWave 在「已满容量 / 剩余为 0」时会同步跑完回调，
        // 顺序反过来会把回调写下的 false 覆盖回 true，本波永远判不清。
        waveSpawning = true;
        try {
            waveManager.spawnWave(currentWave, () -> waveSpawning = false);
        } catch (RuntimeException exception) {
            // 刷怪入口抛异常时 onComplete 不会执行，标志会永久留在 true，使 checkWaveCompletion
            // 的清波判定短路；此处兜底复位后原样上抛，不吞异常。
            waveSpawning = false;
            throw exception;
        }

        // P0-C 波次超时保险：记录本波开始时间并重置保险阶段标记（见 handleWaveTimeout）
        waveStartMillis = System.currentTimeMillis();
        waveStuckRelocated = false;

        // Cancel any leftover check task from a previous wave before starting a new one
        if (waveCheckTask != null) {
            waveCheckTask.cancel();
            waveCheckTask = null;
        }

        // Single repeating task: first fire after 5 s, then every 3 s (60 ticks)
        waveCheckTask = new BukkitRunnable() {
            @Override
            public void run() {
                checkWaveCompletion();
            }
        }.runTaskTimer(plugin, 100L, 60L);
    }

    /**
     * 波次刷新时复活阵亡玩家。
     *
     * <p>规则：<b>至少一个活跃节点</b>时，所有阵亡玩家直接在核心重生（无倒计时、无无敌时间）；
     * 无活跃节点时保持旁观，等待节点被修复后的下一波。</p>
     */
    public void respawnDeadPlayers() {
        boolean hasActiveNode = nodeSystem.getActiveCount() > 0;
        Location core = coreLocation;

        for (UUID uuid : players) {
            PlayerData data = playerDataMap.get(uuid);
            if (data == null || data.isAlive()) continue;

            Player player = Bukkit.getPlayer(uuid);
            if (player == null || !player.isOnline()) continue;

            // M-07①：玩家还停在死亡画面（未点复活）时不能刷新复活——teleport/加血对
            // 死者不生效，却会把 PlayerData.alive 置回 true；此后玩家点复活会被置为
            // 旁观，形成「alive=true + 旁观」的幽灵态：respawnDeadPlayers 因 alive 恒真
            // 永远跳过，玩家永久旁观，且 hasAlivePlayer() 恒真抑制全灭判负。
            // 跳过这类玩家：他们点复活时正常进旁观，下一波刷新再复活，语义自洽。
            if (player.isDead()) continue;

            if (!hasActiveNode) {
                plugin.getLanguageManager().send(player, "respawn-blocked-no-node");
                continue;
            }

            data.setAlive(true);
            player.setGameMode(org.bukkit.GameMode.SURVIVAL);
            if (core != null) {
                player.teleport(core);
            }
            player.setHealth(player.getMaxHealth());
            player.setFoodLevel(20);
            player.setFireTicks(0);
            // 退出旁观状态
            ArenaInstance arena = plugin.getMultiArenaManager().getArena(arenaId);
            if (arena != null) arena.setSpectator(uuid, false);
            plugin.getLanguageManager().send(player, "respawned");
        }
    }

    /**
     * 当前是否有存活玩家（供全灭判定使用）。
     *
     * <p>全灭判定的唯一存活依据：死亡事件（PlayerLifecycleListener.checkTeamWipe）
     * 与波次 tick 复检（checkWaveCompletion）都调本方法，不各自拼循环。</p>
     */
    public boolean hasAlivePlayer() {
        for (UUID uuid : players) {
            PlayerData data = playerDataMap.get(uuid);
            if (data != null && data.isAlive()) return true;
        }
        return false;
    }

    public void checkWaveCompletion() {
        if (state != GameState.RUNNING && state != GameState.WAVE_INTERMISSION) {
            // Game ended by other means — stop the repeating task
            if (waveCheckTask != null) {
                waveCheckTask.cancel();
                waveCheckTask = null;
            }
            return;
        }

        // STORY-1.5 tick 复检：全灭（无存活玩家 + 无活跃节点）不只靠死亡事件判一次，
        // 每 3 秒复检一次。与"只剩猎手/抛投者不清波"的原软锁组合（怪不清波则 waveCleared
        // 恒 false，但人死光+节点全毁后本应判负而非无限卡住）。
        //
        // slice-09-logic-004：本 tick **不覆盖休整期** —— 清波分支（下方）在转入
        // WAVE_INTERMISSION 之前就 cancel 了自己的句柄，直到下一波 startNextWave 才重建。
        // 原注释声称"覆盖休整期"，与代码不符。休整期由三条旁路兜住：排队回调的人数守卫
        // （onWaveComplete 内）、removeOfflinePlayer 的 min-players 判负、以及 ArenaInstance
        // 的空置值守；且休整期无怪可清，此处的全灭判负在休整期并无可触发面。
        if (!hasAlivePlayer() && nodeSystem.getActiveCount() == 0) {
            ArenaInstance arena = liveArena();
            if (arena != null) {
                arena.triggerDefeat("defeat-all-down");
            }
            // 触发失败后取消自身：triggerDefeat → haltGame 会停波次调度，
            // 但本 tick 任务的句柄仍在，必须显式取消避免 ENDING 后继续 tick
            if (waveCheckTask != null) {
                waveCheckTask.cancel();
                waveCheckTask = null;
            }
            return;
        }

        // P0-C 波次超时保险：清波判定前先跑一次超时检查，必要时传送高亮残怪或强制清除。
        // 放在 isWaveCleared() 之前，使「第二阶段强制清除」后同一 tick 即判为清波，无需多等 3 秒。
        handleWaveTimeout();

        // 批次未跑完不得判清波：批次间隙 activeMobs 可能暂时为空（落点失败只增计数不登记实体），
        // 此时判清会切走状态，让任务顶部的 state != RUNNING 守卫自我取消，剩余只数被丢弃。
        if (!waveSpawning && waveManager.isWaveCleared()) {
            // Wave done — cancel task before proceeding
            if (waveCheckTask != null) {
                waveCheckTask.cancel();
                waveCheckTask = null;
            }
            onWaveComplete();
        }
        // else: wave still in progress, task will fire again in 60 ticks
    }

    /**
     * 波次超时保险（P0-C 根因兜底，独立于 AI 修复的最终安全网）。
     *
     * <p>三种特殊怪在无合法目标时可能静止但仍 persistent 占着 activeMobs，而清波判定只剔除
     * {@code !isValid()} 的怪 —— 对卡地形 / 木桩但仍 valid 的最后一只怪恒为 false，波次永不清，
     * 玩家存活却死等，形成只能 {@code /stop} 的软锁。本方法保证任何形态的卡死最终都会被打破：</p>
     * <ol>
     *   <li>某波持续超过 {@code wave-timeout-seconds} 仍未清 → 第一阶段：把残怪传送到最近玩家身边并高亮，
     *       让玩家能找到并清掉（{@link WaveManager#relocateStuckMobsToPlayers()}）；</li>
     *   <li>再宽限 {@link #WAVE_STUCK_PURGE_GRACE_SECONDS} 秒仍未清 → 第二阶段：强制清除残怪
     *       （{@link WaveManager#purgeStuckMobs()}），硬保证清波。</li>
     * </ol>
     *
     * <p>仅在 {@link GameState#RUNNING}（本波刷怪中）生效；休整期 activeMobs 已空，无需介入。
     * {@code wave-timeout-seconds <= 0} 表示禁用该保险 —— fix4 反馈12 起<b>默认即为 0（禁用）</b>，
     * 代码路径与配置钩子保留，需要时把值调回正数（如 120）即可重新启用。</p>
     */
    private void handleWaveTimeout() {
        if (state != GameState.RUNNING) return;
        int timeoutSeconds = configManager.getActiveConfig().getWaveTimeoutSeconds();
        if (timeoutSeconds <= 0) return; // 显式禁用

        long elapsedSeconds = (System.currentTimeMillis() - waveStartMillis) / 1000L;
        if (elapsedSeconds < timeoutSeconds) return;

        if (!waveStuckRelocated) {
            int handled = waveManager.relocateStuckMobsToPlayers();
            if (handled > 0) {
                broadcastI18n("wave-stuck-relocate", currentWave, handled);
            }
            waveStuckRelocated = true;
        } else if (elapsedSeconds >= (long) timeoutSeconds + WAVE_STUCK_PURGE_GRACE_SECONDS) {
            int purged = waveManager.purgeStuckMobs();
            if (purged > 0) {
                broadcastI18n("wave-stuck-purge", currentWave, purged);
            }
        }
    }

    private void onWaveComplete() {
        broadcastI18n("wave-complete", currentWave);

        // 最后一波清空必须当场判胜，不能进休整期。isGameRunning() 在 WAVE_INTERMISSION 仍为 true，
        // 这段 intervalSeconds 窗口内任何人 /hilltop leave 都会让 removeOfflinePlayer 的
        // min-players 检查走 endGame(false)，把已通关的一局记成失败；随后排队回调因 state
        // 已非 WAVE_INTERMISSION 而不再开波，胜利便永久丢失。
        if (currentWave >= totalWaves) {
            endGame(true);
            return;
        }

        state = GameState.WAVE_INTERMISSION;

        // 排队前先作废旧句柄：本方法可能被重复调用，重复排队会双开波次
        cancelWaveScheduler();

        // 实时读取：管理 GUI 改了波次间隔后，无需等到下一局，从本次休整期起即按新值倒计时
        int intervalSeconds = getArenaWaveIntervalSeconds();
        waveSchedulerTask = new BukkitRunnable() {
            @Override
            public void run() {
                // 任务已触发，句柄失效（startNextWave 的入口取消因此是空操作）
                waveSchedulerTask = null;
                // 保留既有语义：只有仍处于休整期才推进下一波
                if (state == GameState.WAVE_INTERMISSION) {
                    // STORY-1.5 休整期空波拦截：休整期掉光人/人数不足时不再开新一波，
                    // 而是走失败结算（triggerDefeat 幂等；零玩家时广播无受众但结算流程正常）。
                    // 注意：不能省掉本守卫只靠 tick 复检 —— tick 复检只认"无人存活+无活跃节点"，
                    // 而"1 人存活 + 有活跃节点 + min=2"的缺员不断线局仍需在此判负。
                    if (players.size() < getArenaMinPlayers()) {
                        ArenaInstance arena = liveArena();
                        if (arena != null) {
                            arena.triggerDefeat("defeat-not-enough-players");
                        }
                        return;
                    }
                    startNextWave();
                }
            }
        }.runTaskLater(plugin, 20L * intervalSeconds);
    }

    /**
     * fix4 反馈12：管理员强制推进波次（{@code /hilltop wave clear}）的结果码。
     */
    public enum ForceWaveResult {
        /** RUNNING：已强清全部存活怪物并强制完成当前波，进入休整期 */
        WAVE_CLEARED,
        /** WAVE_INTERMISSION：已跳过休整倒计时，立即开始下一波 */
        WAVE_SKIPPED,
        /** 当前无进行中的对局（WAITING / 结算窗口 / 已结束） */
        NOT_RUNNING,
        /** 休整期人数低于下限，未开始下一波（正常排队回调在此情形会判负） */
        NOT_ENOUGH_PLAYERS
    }

    /**
     * fix4 反馈12：管理员强制推进波次。
     *
     * <p>行为随当前状态而定：</p>
     * <ul>
     *   <li><b>RUNNING</b>（本波刷怪中）：用 {@link WaveManager#purgeStuckMobs()} 强清全部存活
     *       怪物（走 {@code discardMob}：不掉落货币、不计击杀统计，与超时保险第二阶段的语义一致），
     *       取消波次 tick 并直接 {@link #onWaveComplete()} 进入休整期 —— 与
     *       {@code checkWaveCompletion()} 判定清波后的路径完全一致；</li>
     *   <li><b>WAVE_INTERMISSION</b>（休整期）：跳过倒计时立即 {@link #startNextWave()}，
     *       保留与排队回调相同的人数下限守卫（不足时返回
     *       {@link ForceWaveResult#NOT_ENOUGH_PLAYERS} 且不判负，把决定权留给管理员）；</li>
     *   <li><b>其它状态 / 结算窗口</b>：拒绝（{@link ForceWaveResult#NOT_RUNNING}）。</li>
     * </ul>
     *
     * <p>广播：清波路径向全场广播 {@code wave-clear-broadcast}（含波次号与被清怪物数）；
     * 跳休整路径在确实开新波后广播 {@code wave-skip-broadcast}。若强推开波恰好越过最后一波，
     * {@link #startNextWave()} 自身会走胜利结算（{@code game-victory}），不再补发跳过播报。</p>
     *
     * @return 结果码，见 {@link ForceWaveResult}
     */
    public ForceWaveResult forceAdvanceWave() {
        // 结算窗口（haltGame 已调用、状态未切换）内不做任何推进：结算流程正在收尾
        if (settlementPhase) return ForceWaveResult.NOT_RUNNING;

        if (state == GameState.RUNNING) {
            int purged = waveManager.purgeStuckMobs();
            // 与 checkWaveCompletion 的清波路径一致：先取消 tick 任务，再走完成流程
            if (waveCheckTask != null) {
                waveCheckTask.cancel();
                waveCheckTask = null;
            }
            int clearedWave = currentWave;
            // 先播报「为什么突然清波」（管理员强清），再走常规 wave-complete 广播
            broadcastI18n("wave-clear-broadcast", clearedWave, purged);
            onWaveComplete();
            return ForceWaveResult.WAVE_CLEARED;
        }

        if (state == GameState.WAVE_INTERMISSION) {
            // 与排队回调同口径的人数守卫：不足下限时不擅自开波
            if (players.size() < getArenaMinPlayers()) {
                return ForceWaveResult.NOT_ENOUGH_PLAYERS;
            }
            cancelWaveScheduler();
            // 先播「跳过休整」，再由 startNextWave 播 wave-start，读序自然。
            // 若下一波越过最后一波（currentWave + 1 > totalWaves），startNextWave 会直接
            // 走胜利结算（game-victory 即最终消息），此处不补发跳过播报。
            if (currentWave + 1 <= totalWaves) {
                broadcastI18n("wave-skip-broadcast", currentWave + 1);
            }
            startNextWave();
            return ForceWaveResult.WAVE_SKIPPED;
        }

        return ForceWaveResult.NOT_RUNNING;
    }

    /**
     * 作废尚未触发的「排队下一波」任务（幂等，不改变 {@link GameState}）。
     *
     * <p>该排队回调只检查状态是否仍为 {@link GameState#WAVE_INTERMISSION}，而
     * {@link #haltGame()} <b>刻意不改变状态</b>（结算期间玩家需留在场上查看战报）。
     * 于是休整期内触发失败判定时 {@code haltGame()} 停不掉这个回调，倒计时期间
     * 它仍会命中并 {@code startNextWave() → spawnWave()}，重新刷出一批怪物
     * （随后被 {@code finishSession → stopGame → clearAllMobs} 清掉，属短时异常但可观测）。</p>
     *
     * <p>因此所有中断路径（{@link #haltGame()}、{@link #stopGame()}、{@link #endGame(boolean)}）
     * 与 {@link #startNextWave()} 入口都必须调用本方法。</p>
     */
    private void cancelWaveScheduler() {
        if (waveSchedulerTask != null) {
            waveSchedulerTask.cancel();
            waveSchedulerTask = null;
        }
    }

    public void endGame(boolean victory) {
        state = victory ? GameState.VICTORY : GameState.DEFEAT;
        settlementPhase = false;
        broadcastI18n(victory ? "game-victory" : "game-defeat");

        // 刷怪批次被中途取消时不会触发 onComplete 回调（见 WaveManager#cancelSpawnTask），
        // 标志会残留为 true 并让下一次清波判定永久短路。三个终止入口
        // （endGame / stopGame / haltGame）各自复位一次 —— 原注释声称「所有终止路径都经过本方法」，
        // 对 stopGame / haltGame 而言是假的（它们直接清怪、不经这里）。
        waveSpawning = false;

        if (waveCheckTask != null) {
            waveCheckTask.cancel();
            waveCheckTask = null;
        }

        // 若在休整期内自然结束（如人数不足判负），残留的排队回调会重新刷怪
        cancelWaveScheduler();

        waveManager.clearAllMobs();

        playerDataMap.values().forEach(PlayerData::deactivateSmash);

        // 通知 ArenaInstance 同步状态机与统计结算（胜利/失败后进入清理阶段）
        if (onGameEndCallback != null) {
            onGameEndCallback.accept(victory);
        }
    }

    public void stopGame() {
        state = GameState.WAITING;
        settlementPhase = false;
        currentWave = 0;
        // 与 endGame / haltGame 同款复位：本方法同样会 clearAllMobs 中断刷怪批次，
        // 批次回调因此不会执行，不复位就会把「仍在刷怪」的假象带进下一局
        // （startNextWave 虽会覆盖，但 reset 路径到下一局之间有一个窗口）。
        waveSpawning = false;
        if (waveCheckTask != null) {
            waveCheckTask.cancel();
            waveCheckTask = null;
        }
        cancelWaveScheduler();
        // 节点系统改为配置文件加载，无需取消任务
        nodeSystem.stopBuffTask();
        waveManager.clearAllMobs();
        playerDataMap.values().forEach(PlayerData::deactivateSmash);
    }

    /**
     * 清空本局玩家集合与对应的 {@link PlayerData}（跨局清理）。
     *
     * <p>供竞技场重置路径调用：处于掉线重连窗口的玩家不会经过
     * {@code ArenaInstance.removePlayer(Player)}，若只在 GameManager 外部清集合，
     * 这些离线玩家会跨局残留，污染开局人数校验、刷怪数量与存活判定。</p>
     *
     * <p>本方法<b>不做</b>统计结算，也不触发人数不足的 {@link #endGame(boolean)} 判定
     * （因此不会与重置流程互相重入）。本局统计的落库在
     * {@code ArenaInstance.removePlayer(Player)} 中完成，调用方应先走完对局收尾流程再调用本方法。</p>
     */
    public void clearAllPlayers() {
        players.clear();
        playerDataMap.values().forEach(PlayerData::deactivateSmash);
        playerDataMap.clear();
    }

    /**
     * 停止波次调度、清除怪物与节点 Buff，但<b>不改变 GameManager 状态</b>。
     * 供失败/胜利结算使用（玩家需要留在场上查看统计）。
     *
     * <p>slice-09-conc-004：这里必须显式停 {@code buffTask}。buffTask 的唯一退出条件是
     * 「{@code !isGameRunning()}」，而本方法刻意不改变状态（结算期仍为 RUNNING /
     * WAVE_INTERMISSION），结算倒计时改的是 {@code ArenaInstance.state} —— 两者是不同的
     * 状态机。漏掉这一句，节点 Buff 会在整个结算倒计时期间按 {@code buffRefreshTicks}
     * 继续对仍在场玩家重放。</p>
     *
     * <p>与 {@link #stopGame()} 的取消清单保持一致：将来任何「只以 {@code isGameRunning()}
     * 为出口」的周期任务，都必须同时登记到这两个方法里。</p>
     */
    public void haltGame() {
        // P2-13：进入结算期窗口（状态刻意不变，见字段注释）。重复调用幂等。
        settlementPhase = true;
        // 与 endGame / stopGame 同款复位：末尾的 clearAllMobs 会中断刷怪批次，
        // onComplete 回调不再执行，标志必须在此手工归零，否则清波判定会永久短路。
        waveSpawning = false;
        if (waveCheckTask != null) {
            waveCheckTask.cancel();
            waveCheckTask = null;
        }
        // 本方法刻意不改状态（仍可能是 WAVE_INTERMISSION），排队回调因此不会被状态拦住，
        // 必须显式取消，否则结算倒计时期间会重新刷怪并播报 wave-start
        cancelWaveScheduler();
        // slice-09-conc-004：buffTask 与上面两个句柄同属「结算期必须停下的周期任务」。
        // 它只在自己检测到 !isGameRunning() 时自停，而本方法不改状态 ⇒ 不会自停。
        nodeSystem.stopBuffTask();
        waveManager.clearAllMobs();
    }

    public void addPlayer(Player player) {
        players.add(player.getUniqueId());
        playerDataMap.computeIfAbsent(player.getUniqueId(), PlayerData::new);
    }

    public void removePlayer(Player player) {
        removeOfflinePlayer(player.getUniqueId());
    }

    /**
     * 按 UUID 移除玩家（玩家可能已离线，不做任何实体操作）。
     * 供重连超时清理使用。
     */
    public void removeOfflinePlayer(UUID uuid) {
        players.remove(uuid);
        PlayerData data = playerDataMap.remove(uuid);
        if (data != null) {
            data.deactivateSmash();
        }

        // STORY-1.5：人数不足判负覆盖休整期（原先只认 RUNNING，休整期掉人不判负）。
        // 状态覆盖面统一为 isGameRunning()（RUNNING + WAVE_INTERMISSION）；
        // 阈值仍是 min-players（与 ArenaInstance "0 人才停"阈值不同是设计使然，P1-5 范畴，本 Story 不动）。
        if (players.size() < getArenaMinPlayers() && isGameRunning()) {
            endGame(false);
        }
    }

    /**
     * 向所有在线 OP 发送 i18n 消息（或纯文本）。
     *
     * @param key  messages.yml 中的消息键
     * @param args 占位符参数 {0}, {1}, ...
     */
    public void broadcastToOps(String key, Object... args) {
        LanguageManager lm = plugin.getLanguageManager();
        for (Player op : Bukkit.getOnlinePlayers()) {
            if (op.isOp()) {
                op.sendMessage(lm.getFor(op, key, args));
            }
        }
    }

    public PlayerData getPlayerData(UUID playerId) {
        return playerDataMap.get(playerId);
    }

    public PlayerData getPlayerData(Player player) {
        return playerDataMap.get(player.getUniqueId());
    }

    public GameState getState() {
        return state;
    }

    public int getCurrentWave() {
        return currentWave;
    }

    public int getTotalWaves() {
        return totalWaves;
    }

    public Set<UUID> getPlayers() {
        return Collections.unmodifiableSet(players);
    }

    /** 当前等待/参与游戏的玩家数（供命令层做 start 前的人数校验提示） */
    public int getPlayerCount() {
        return players.size();
    }

    public WaveManager getWaveManager() {
        return waveManager;
    }

    public NodeSystem getNodeSystem() {
        return nodeSystem;
    }

    public DisplayEntityManager getDisplayEntityManager() {
        return displayEntityManager;
    }

    public AdminDeployManager getAdminDeployManager() {
        return adminDeployManager;
    }

    public ConfigManager getConfigManager() {
        return configManager;
    }

    /**
     * 本局核心位置（防御性拷贝）；<b>尚未部署核心时返回 {@code null}</b>。
     *
     * <p><b>为什么必须空安全：</b>arena 持有的实例由启用队列构造，构造前已拒绝未部署核心，
     * 因此「core 非 null」只对这一条构造路径成立。{@code SetupWizard.createDeploymentContext}
     * 会用 {@code definition.getCore()}（可能为 null）直接 new 一个 GameManager 做部署期读取，
     * 此时 {@code coreLocation} 就是 null。旧实现是 {@code coreLocation.clone()}，
     * 在这条路径上会在方法内部抛 NPE —— 调用方三个 {@code if (core != null)} 守卫因此全是死的
     * （守卫永远等不到 null，异常在取值的瞬间就已经抛出）。现在按「null = 未部署」如实返回，
     * 调用方的判空才真正生效。</p>
     */
    public Location getCoreLocation() {
        return coreLocation == null ? null : coreLocation.clone();
    }

    public World getGameWorld() {
        return gameWorld;
    }

    public HilltopVillagePlugin getPlugin() {
        return plugin;
    }

    public boolean isGameRunning() {
        return state == GameState.RUNNING || state == GameState.WAVE_INTERMISSION;
    }

    /**
     * 是否处于「结算窗口」：{@link #haltGame()} 已调用（停止刷怪与波次调度），
     * 但 {@link GameState} 尚未切到 VICTORY/DEFEAT（故意保持原状态让玩家留在场上看战报）。
     *
     * <p>此窗口内 {@link #isGameRunning()} 仍可能返回 true，但一切玩法动作
     * （开锤 / 修节点 / 投掷等）都应被拒绝——结算已定，操作只会虚增战报或产生幽灵效果。</p>
     *
     * <p>P2-13 统一门控口径：技能 / 修节点门控应写「{@code !isGameRunning() || isSettlementPhase()} 拒绝」
     * （fix5 X6-④ 起为唯一推荐口径）。</p>
     */
    public boolean isSettlementPhase() {
        return settlementPhase;
    }

    /**
     * 获取生成点列表（防御性拷贝）
     */
    public List<Location> getSpawnPoints() {
        return new ArrayList<>(arenaSpawnPoints);
    }

    /**
     * 检查是否有配置的生成点
     */
    public boolean hasSpawnPoints() {
        return !arenaSpawnPoints.isEmpty();
    }

    /**
     * 是否有<b>生效的</b>怪物刷怪坐标（新部署的独立刷怪点，或旧存档的双用回退）。
     *
     * <p>开局拦截的唯一依据：仅当两套点都为空时返回 false。</p>
     */
    public boolean hasEffectiveMobSpawnPoints() {
        return !arenaMobSpawnPoints.isEmpty() || !arenaSpawnPoints.isEmpty();
    }

    /**
     * 是否处于「旧存档双用」状态：玩家出生点非空、但独立怪物刷怪点为空。
     *
     * <p>此时怪物与玩家共用 spawn-points，开局不拦截，但记 warning 日志提醒服主补部署。</p>
     */
    public boolean isLegacyDualUseSpawns() {
        return arenaMobSpawnPoints.isEmpty() && !arenaSpawnPoints.isEmpty();
    }

    /**
     * 怪物刷怪坐标的<b>只读视图</b>（含双用回退：独立刷怪点为空时回退到玩家出生点）。
     *
     * <p>供 {@code WaveManager.getRandomSpawnLocation()} 热路径使用：与玩家出生点视图
     * 相同的只读视图约定（不可跨部署改动缓存，取出元素后必须 {@code clone()} 再改）。</p>
     *
     * <p>视图可能绑定在 {@code arenaMobSpawnPoints} 或 {@code arenaSpawnPoints} 上，
     * 两者在 {@code set*} 方法中都可能被整体替换，因此调用方每次需要时重新调用本方法。</p>
     */
    public List<Location> getMobSpawnPointsView() {
        List<Location> effective = arenaMobSpawnPoints.isEmpty() ? arenaSpawnPoints : arenaMobSpawnPoints;
        return Collections.unmodifiableList(effective);
    }

    /**
     * 部署向导更新核心位置后刷新内存
     */
    public void setCoreLocation(Location location) {
        this.coreLocation = location != null ? location.clone() : null;
    }

    /**
     * 部署导更新生成点后刷新内存列表
     */
    public void setSpawnPoints(List<Location> spawnPoints) {
        this.arenaSpawnPoints = new ArrayList<>(spawnPoints == null ? List.of() : spawnPoints);
    }

    /**
     * 部署命令/向导更新怪物刷怪点后刷新内存列表
     */
    public void setMobSpawnPoints(List<Location> mobSpawnPoints) {
        this.arenaMobSpawnPoints = new ArrayList<>(mobSpawnPoints == null ? List.of() : mobSpawnPoints);
    }

    /**
     * Returns the zone bindings for mob spawn points from the arena definition.
     * Returns an unmodifiable map, or empty map if not available.
     */
    public Map<String, ZoneBinding> getZoneBindings() {
        ArenaInstance arena = liveArena();
        if (arena != null && arena.getDefinition() != null) {
            return arena.getDefinition().getMobSpawnZones();
        }
        return Collections.emptyMap();
    }

    /**
     * Returns the zone names for each mob spawn point (aligned with getMobSpawnPointsView indices).
     * Returns a list of zone names, or null/empty if no zones are configured.
     */
    public List<String> getMobSpawnPointZones() {
        ArenaInstance arena = liveArena();
        if (arena != null && arena.getDefinition() != null) {
            return arena.getDefinition().getMobSpawnPointZones();
        }
        return Collections.emptyList();
    }

    /**
     * Returns the zone names for each mob spawn point aligned with getMobSpawnPointsView().
     * If isLegacyDualUseSpawns() is true (dual-use fallback), returns a list of "default"
     * matching the player spawn points size.
     */
    public List<String> getMobSpawnZonesView() {
        if (isLegacyDualUseSpawns()) {
            // Dual-use fallback: return "default" for each player spawn point
            return Collections.nCopies(arenaSpawnPoints.size(), "default");
        }
        return getMobSpawnPointZones();
    }

    /**
     * 向所有在线 OP 发送原始文本消息。
     */
    public void broadcastRawToOps(String message) {
        for (Player op : Bukkit.getOnlinePlayers()) {
            if (op.isOp()) {
                op.sendMessage(message);
            }
        }
    }

    /**
     * 向所有游戏内玩家发送 i18n 消息，每个玩家使用其各自的语言偏好。
     *
     * @param key  messages.yml 中的消息键
     * @param args 占位符参数 {0}, {1}, ...
     */
    public void broadcastI18n(String key, Object... args) {
        LanguageManager lm = plugin.getLanguageManager();
        for (UUID playerId : players) {
            Player player = Bukkit.getPlayer(playerId);
            if (player != null && player.isOnline()) {
                player.sendMessage(lm.getFor(player, key, args));
            }
        }
    }
}
