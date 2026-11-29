package com.hilltopvillage.admin;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.arena.ArenaDefinition;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.arena.ArenaManager;
import com.hilltopvillage.arena.ArenaStatus;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.core.GameState;
import com.hilltopvillage.mechanics.MapRestoreManager;
import com.hilltopvillage.mechanics.NodeSystem;
import com.hilltopvillage.shop.NpcManager;
import com.hilltopvillage.util.YamlFiles;
import org.bukkit.Bukkit;
import org.bukkit.Location;

import java.io.File;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.logging.Level;

/**
 * 竞技场「恢复初始状态」的编排器（竞技场管理 GUI 的「重置竞技场」按钮）。
 *
 * <p>一次重置 = 把某个竞技场彻底还原成「从未部署过」的样子：</p>
 * <ol>
 *   <li>退役并移除活动实例（内部完成踢人 / 归还背包 / 送回大厅 / 退役隔离窗口登记）</li>
 *   <li>删除 nodes.yml 中属于该竞技场世界的全部节点条目</li>
 *   <li>清空 arenas.yml 中的部署数据（core / spawn-points / villagers / shop-npc / game.* / 半径偏移）</li>
 *   <li>强制回滚该世界的地图方块改动（{@link MapRestoreManager}）</li>
 * </ol>
 *
 * <p>重置完成后该竞技场仍留在 registry 中、显示为「未部署」，可以重新走一遍部署流程 ——
 * 这是本服务与「删除竞技场」的本质区别。</p>
 *
 * <p><b>重置成功 ≠ 自动恢复可用</b>：第 3 步删掉的 {@code core} 是 {@code enableArena} 的硬前提，
 * 因此重启用判定会短路为 {@link ReinstateSkip#MISSING_CORE}（INFO 级日志，属预期行为），
 * 竞技场保持 DISABLED，等管理员重新部署后再由 {@code /hilltop enable} 启用。
 * 未启用的具体原因通过 {@link Outcome#reinstateSkipped()} 交给 GUI 显示。</p>
 *
 * <p><b>线程约束：必须在 Bukkit 主线程调用。</b>{@link MapRestoreManager} 的方块操作带主线程断言，
 * 本服务内部也不使用任何异步任务；{@link #reset} 的完成回调同样保证在主线程触发。</p>
 *
 * <p><b>为什么第 4 步「禁用实例」必须最先做</b>：实例消失才能杜绝重置期间有新玩家加入或自动开局。
 * 且<b>必须走 {@link MultiArenaManager#disableArena(String)}</b>，
 * 绝不能自己调 {@code ArenaInstance#stopGame()}：后者只调度「延迟 reset」而无法取消，
 * 退役隔离窗口的登记就在 {@code disableArena} 内部；绕过它会让旧实例的延迟 reset 到点后清空整个世界。</p>
 */
public final class ArenaResetService {

    /** 日志统一前缀（管理类操作走日志而非 i18n，便于服主排查） */
    private static final String LOG = "[manage-reset] ";

    private final HilltopVillagePlugin plugin;

    /**
     * in-flight 门：key = 规范化后的竞技场 ID（registry 的查找忽略大小写，见 {@code ArenaRegistry}）。
     * 只做「有没有正在跑的重置」判定，不保存状态；用 {@code remove} 的返回值充当幂等门。
     */
    private final Map<String, Boolean> inFlight = new ConcurrentHashMap<>();

    public ArenaResetService(HilltopVillagePlugin plugin) {
        this.plugin = plugin;
    }

    /** 重置准入判定结果 */
    public enum Gate {

        /** 可以重置 */
        OK,

        /** registry 里没有这个竞技场 */
        ARENA_NOT_FOUND,

        /** 状态为 QUEUED / LOADING：启用队列正在加载，此时重置会与旧定义建实例竞争 */
        STATUS_PENDING,

        /** {@code definition.getCore() == null}：尚未部署，无需重置 */
        MISSING_CORE,

        /** 实例存在且 GameState ∈ {RUNNING, WAVE_INTERMISSION, STARTING} */
        GAME_IN_PROGRESS,

        /** 实例存在且 GameState == ENDING：上一次地图回滚未完成 */
        RESET_IN_PROGRESS,

        /** 本服务已有正在执行的重置任务 */
        ALREADY_RESETTING
    }

    /**
     * 重置完成后「没有重新启用竞技场」的具体原因。
     *
     * <p>注意与入口闸门 {@link Gate#MISSING_CORE} 是两回事：闸门说的是「这个竞技场本来就还没部署，
     * 没什么可重置的」，本枚举说的是「重置已经成功完成，但（按设计或按配置）不把它重新放回启用队列」。</p>
     */
    public enum ReinstateSkip {

        /** 重置前就没有活动实例（wasReady == false），本来就不需要重新启用 */
        NOT_READY_BEFORE,

        /** 核心坐标已被本次重置清空 —— 预期行为：需管理员重新部署后再启用 */
        MISSING_CORE,

        /** 配置中该竞技场为 enabled: false，不自动启用 */
        CONFIG_DISABLED,

        /** 定义、核心、enabled 都正常，enableArena 却拒绝了 —— 非预期，需要排查 */
        ENABLE_REJECTED,

        /**
         * 第 8 步失败后连节点回滚也失败 —— 此时绝不能重新启用，否则又回到
         * 「可玩但 0 节点」的坏图；竞技场保持 DISABLED，等修好 nodes.yml 后手动 enable。
         */
        NODE_ROLLBACK_FAILED
    }

    /**
     * 一次重置的结果快照。
     *
     * @param arenaId             规范化后的竞技场 ID
     * @param dataCleared         部署数据（arenas.yml）是否已清空
     * @param nodesCleared        重置结束后该世界的节点是否仍处于「已清空」状态（本来就没有节点也为 true）；
     *                            第 8 步失败后若节点回滚成功则置 false
     * @param shopNpcCleared      是否清掉了一个商店 NPC 位置：第 7 步 despawn 掉了实体，**或**
     *                            arenas.yml 里确实配置了位置且本次重置删掉了部署数据。
     *                            两个证据取并集（见 {@code outcome(...)} 的注释）—— 单取 registry
     *                            快照正是 L55 的撒谎来源，单取「实体被删」会漏掉「实体根本没生成」的情形。
     * @param mapRestored         地图方块是否已完整回滚（含「本来就无需回滚」的情形）
     * @param mapRestoreSkipped   是否跳过了地图回滚（无需回滚，或世界未加载无法回滚）
     * @param reinstated          是否成功把竞技场重新放回启用队列。
     *                            成功收尾与 nodes / deployment 中止都会尝试恢复；但节点回滚失败时
     *                            会主动保持 DISABLED，此时为 false
     * @param statusAfter         重置结束后的竞技场状态
     * @param blockedBy           非 {@link Gate#OK} 表示这次调用根本没开始（此时其余字段均为 false / 未尝试）
     * @param blocksPendingBefore 本次重置开始前该世界待回滚的方块数
     * @param failStep            null = 全成功；否则为失败步骤名：
     *                            {@code nodes} / {@code shop-npc} / {@code deployment} / {@code restore}，
     *                            兜底的未预期异常记为 {@code internal}
     * @param reinstateSkipped    未重新启用的原因；reinstated == true 时为 null。
     *                            <p>仅在真正走「重新启用判定」且判定为不启用（或被拒）时非 null。
     *                            地图回滚失败（failStep = {@code restore}）与 blockedBy != OK 这两条路径
     *                            压根没进入重启用判定，此时同样为 null —— 调用方应先看 blockedBy / failStep
     *                            判断整体成败，再用本字段为「重置成功但未启用」选择文案。</p>
     *                            <p>{@code nodes}/{@code deployment} 中止<b>通常</b>会进入重启用判定（见 {@code abort}）：
     *                            恢复成功时本字段为 null 且 {@code reinstated == true}；恢复不了时
     *                            本字段给出具体原因，GUI 据此补一句「竞技场仍是禁用状态 + 恢复方式」。
     *                            节点回滚也失败时走 {@link ReinstateSkip#NODE_ROLLBACK_FAILED}，不会再启用。</p>
     */
    public record Outcome(
            String arenaId,
            boolean dataCleared,
            boolean nodesCleared,
            boolean shopNpcCleared,
            boolean mapRestored,
            boolean mapRestoreSkipped,
            boolean reinstated,
            ArenaStatus statusAfter,
            Gate blockedBy,
            int blocksPendingBefore,
            String failStep,
            ReinstateSkip reinstateSkipped
    ) {}

    /**
     * 一次重置的上下文（准入通过后创建，供完成 / 中止路径复用）。
     *
     * <p><b>为什么不是 record</b>：{@code shopNpcDespawned} 是第 7 步<b>之后</b>才知道的事实，
     * 而前 6 步的中止路径（第 5 步 nodes）已经需要这个上下文对象。做成不可变 record 就只有两条路：
     * 让每条中止路径各自多传一个 boolean（7 个调用点、参数表更长），或者在第 5 步之前就去删
     * 商店 NPC —— 后者会在 nodes 中止时留下「竞技场被重新启用但商店 NPC 实体已被删掉」的洞。
     * 因此只把这一个「观测结果」做成可变字段，其余仍然 final。</p>
     *
     * @param hadShopNpc registry 快照里的「已配置商店 NPC」——**只用于日志与诊断**，
     *                   不再进 {@link Outcome#shopNpcCleared()}（见 L55）
     */
    private static final class ResetCtx {

        private final String arenaId;
        private final String world;
        private final boolean worldLoaded;
        private final boolean wasReady;
        private final boolean hadShopNpc;
        private final int pendingBlocksBefore;
        private final long startedAt;
        /** 第 7 步是否真的清掉了一个实体：{@link Outcome#shopNpcCleared()} 的唯一来源 */
        private boolean shopNpcDespawned;

        private ResetCtx(String arenaId, String world, boolean worldLoaded, boolean wasReady,
                         boolean hadShopNpc, int pendingBlocksBefore, long startedAt) {
            this.arenaId = arenaId;
            this.world = world;
            this.worldLoaded = worldLoaded;
            this.wasReady = wasReady;
            this.hadShopNpc = hadShopNpc;
            this.pendingBlocksBefore = pendingBlocksBefore;
            this.startedAt = startedAt;
        }

        String arenaId() { return arenaId; }
        String world() { return world; }
        boolean worldLoaded() { return worldLoaded; }
        boolean wasReady() { return wasReady; }
        boolean hadShopNpc() { return hadShopNpc; }
        int pendingBlocksBefore() { return pendingBlocksBefore; }
        long startedAt() { return startedAt; }
        boolean shopNpcDespawned() { return shopNpcDespawned; }
        void markShopNpcDespawned(boolean despawned) { this.shopNpcDespawned = despawned; }
    }

    // ========== 查询 ==========

    /**
     * 判定该竞技场当前能否重置。
     *
     * <p>顺序说明：{@link Gate#ALREADY_RESETTING} 放在最前。一次正在执行的重置中途会先删掉
     * core、再把状态压回 DISABLED，此时其余判定只会给出误导性结论（MISSING_CORE / STATUS_PENDING），
     * 只有「正在重置」才是调用方真正需要看到的答案。</p>
     */
    public Gate canReset(String arenaId) {
        ArenaDefinition definition = resolve(arenaId);
        String key = definition == null ? arenaId : definition.getId();
        if (key != null && inFlight.containsKey(key)) return Gate.ALREADY_RESETTING;
        if (definition == null) return Gate.ARENA_NOT_FOUND;

        MultiArenaManager multi = plugin.getMultiArenaManager();
        if (multi.getStatus(definition.getId()).isPending()) return Gate.STATUS_PENDING;
        if (definition.getCore() == null) return Gate.MISSING_CORE;

        ArenaInstance live = multi.getArena(definition.getId());
        if (live != null) {
            GameState state = live.getState();
            if (state == GameState.RUNNING || state == GameState.WAVE_INTERMISSION
                    || state == GameState.STARTING) {
                return Gate.GAME_IN_PROGRESS;
            }
            if (state == GameState.ENDING) return Gate.RESET_IN_PROGRESS;
        }
        return Gate.OK;
    }

    /** 本服务是否有针对该竞技场的 in-flight 重置任务（无论它最终成功与否）。 */
    public boolean isResetting(String arenaId) {
        ArenaDefinition definition = resolve(arenaId);
        String key = definition == null ? arenaId : definition.getId();
        return key != null && inFlight.containsKey(key);
    }

    // ========== 执行 ==========

    /**
     * 执行完整重置。
     *
     * <p>回调保证在主线程、且<b>只调用一次</b>；注意它<b>可能在本调用栈内同步触发</b>
     * （世界没有任何待回滚方块时 {@code MapRestoreManager} 会直接回完成通知），
     * 调用方不得假设回调一定发生在 {@code reset} 返回之后。</p>
     */
    public void reset(String arenaId, Consumer<Outcome> onDone) {
        long startedAt = System.currentTimeMillis();

        ArenaDefinition definition = resolve(arenaId);
        Gate gate = canReset(arenaId);
        if (gate != Gate.OK) {
            deliver(onDone, blockedOutcome(arenaId, definition, gate));
            return;
        }

        String key = definition.getId();
        // 主线程内重入只可能来自「完成后立刻再点一次」与上一条回调的交错，putIfAbsent 足够
        if (inFlight.putIfAbsent(key, Boolean.TRUE) != null) {
            deliver(onDone, blockedOutcome(arenaId, definition, Gate.ALREADY_RESETTING));
            return;
        }

        try {
            proceed(key, startedAt, onDone);
        } catch (RuntimeException exception) {
            // 兜底：无论中途哪里抛异常，都必须把门释放并给调用方一个结果，否则 GUI 会永久等待。
            // 若异常发生在 restoreWithResult 已收下回调之后，那次回调会因门已被摘掉而自动失声（见 finish）。
            plugin.getLogger().log(Level.SEVERE, LOG + "failed arena=" + key + " step=internal", exception);
            if (releaseInFlight(key)) {
                // pendingFor 按世界名为键，不能传竞技场 ID（见 blockedOutcome 的同处说明）。
                // 这里已处异常兜底路径，任何二次 NPE 都会让回调彻底失声，故仍做空判。
                deliver(onDone, new Outcome(key, false, false, false, false, false, false,
                        safeStatus(key), null, pendingFor(definition == null ? null : definition.getWorldName()),
                        "internal", null));
            }
        }
    }

    /**
     * 插件关闭时清理 in-flight 记录（不中断正在进行的回滚，回滚由
     * {@link MapRestoreManager#restoreAllNow()} 兜底）。
     *
     * <p><b>必须先记日志再清：</b>清掉之后，那条重置流程的回调会走
     * {@link #finish} 的 {@code releaseInFlight == false} 静默返回，而 step 8 早已把
     * arenas.yml 的部署数据删掉。于是磁盘上留下「空部署」，而日志里既没有重置成功的结尾、
     * 也没有失败原因——运维无法区分「这个竞技场本来就是空部署」与「一次重置被关闭打断」。
     * 逐个 key 打一条 WARNING 是唯一能把这两种情况分开的证据。</p>
     */
    public void shutdown() {
        if (!inFlight.isEmpty()) {
            plugin.getLogger().warning(LOG + "shutting down with " + inFlight.size()
                    + " arena reset(s) still in flight: " + String.join(", ", inFlight.keySet())
                    + " — their deployment data may already be cleared, and no completion will be delivered");
        }
        inFlight.clear();
    }

    // ========== 12 步序列 ==========

    private void proceed(String arenaId, long startedAt, Consumer<Outcome> onDone) {
        MultiArenaManager multi = plugin.getMultiArenaManager();
        MapRestoreManager mapRestore = plugin.getMapRestoreManager();

        // 1. 定义必然存在（canReset 已判定 OK）
        ArenaDefinition definition = multi.getDefinitionManager().getArena(arenaId);
        String world = definition.getWorldName();
        boolean worldLoaded = world != null && Bukkit.getWorld(world) != null;

        // 3. 实例引用必须在 disableArena 之前取：disableArena 会把实例从 activeArenas 移除
        ArenaInstance live = multi.getArena(arenaId);
        boolean wasReady = live != null;

        int pendingBefore = pendingFor(world);
        plugin.getLogger().info(LOG + "start arena=" + arenaId + " world=" + world
                + " wasReady=" + wasReady + " pendingBlocks=" + pendingBefore);

        ResetCtx ctx = new ResetCtx(arenaId, world, worldLoaded, wasReady,
                definition.getShopNpc() != null, pendingBefore, startedAt);

        // 4. 最先禁用实例：踢人 / 归还背包 / 送回大厅 / 退役隔离窗口登记都在 disableArena 内部
        // ⚠️ 从本行起竞技场已 DISABLED，而第 5/8 步都可能失败并中止 —— 那两处中止负责把它恢复回去
        if (wasReady) multi.disableArena(arenaId);

        // 5. 一次落盘删除该世界在 nodes.yml 的全部条目（世界未加载也能做）
        File dataFolder = plugin.getDataFolder();
        File nodesFile = new File(dataFolder, "nodes.yml");
        // 5a. AD2：「nodes 账本可不可核实」必须从 nodes.yml **实际是怎么变成不可读的**反推，
        //     而不是从它此刻长什么样反推。
        //
        //     真实的失效链只有一条：YamlFiles.load 解析失败 / 哨兵判 fatal → quarantine() 调
        //     Files.move 把它改名成 nodes.yml.corrupt.<时间戳>。也就是说，
        //     ——文件不可读之后，nodes.yml **根本不存在**。
        //     旧实现的守卫写成 `if (nodesFile.exists()) { probe... }`，于是它恰好在它要防的那个
        //     场景里为假：文件已被隔离改名 ⇒ 跳过预检 ⇒ readNodesForWorld 见「文件不存在」返回空
        //     列表（与「本来就没有节点」同形）⇒ expectedNodes=0，`expectedNodes > 0` 恒假 ⇒
        //     照常清内存节点、清部署数据、报一次全绿。修复必须补上「不存在」这一支，并且要能区分
        //     「从未部署」（合法，可以继续）与「被隔离过」（不可核实，必须中止）。
        //
        //     可用的观测事实有两个，都是本进程自己留下的、不依赖去猜磁盘：
        //     ① NodeSystem.isNodesReadOnly(nodesFile)：任一读入口判定过该文件不可用（静态集合，
        //        NodeSystem 全部写入口共享）；② YamlFiles.hasQuarantinedCopy(nodesFile)：磁盘上
        //        确有 .corrupt.<时间戳> 现场（覆盖「上一次进程隔离、本进程还没读过」的情形）。
        //     两者任一为真 ⇒ 节点条目不可核实 ⇒ 中止并把 step 记为 nodes。
        if (nodesFile.exists()) {
            YamlFiles.Loaded probe = YamlFiles.load(nodesFile, YamlFiles.nodesValidator(), plugin.getLogger());
            if (!probe.usable()) {
                abort(ctx, "nodes", "nodes.yml is unreadable (" + probe.status()
                                + "), so the node entries for this world cannot be verified or cleared",
                        false, false, onDone);
                return;
            }
        } else if (NodeSystem.isNodesReadOnly(nodesFile) || YamlFiles.hasQuarantinedCopy(nodesFile)) {
            // 文件不存在 + 隔离痕迹 = 被 quarantine 改名走了，不是「从未部署」。
            // 此刻内存里的节点表可能是最后一份好数据，重置会把它连同部署数据一起抹掉。
            java.io.File newest = YamlFiles.newestQuarantinedCopy(nodesFile);
            String hint = newest == null
                    ? "its quarantined copy is no longer on disk"
                    : "the quarantined copy is " + newest.getName()
                            + " — restore it to nodes.yml (or write 'nodes: []' if you really want zero nodes)"
                            + " and run /hilltop reloadconfig before resetting";
            abort(ctx, "nodes", "nodes.yml was quarantined after a failed read, so the node entries for this world"
                    + " cannot be verified or cleared; " + hint, false, false, onDone);
            return;
        }
        List<Location> nodeBackup = NodeSystem.readNodesForWorld(dataFolder, world);
        int expectedNodes = nodeBackup.size();
        int removedNodes = NodeSystem.clearNodesForWorld(dataFolder, world);
        plugin.getLogger().info(LOG + "nodes-cleared arena=" + arenaId + " count=" + removedNodes);
        // clearNodesForWorld 的返回值 0 有两种含义（没有条目 / 写入失败），用清点结果消歧
        if (expectedNodes > 0 && removedNodes == 0) {
            abort(ctx, "nodes", "nodes.yml write failed (counted " + expectedNodes + ", removed 0)",
                    false, false, onDone);
            return;
        }

        // 6. 内存一致：退役实例的节点表仍持有这些节点，清掉并幂等重写一次 nodes.yml
        // ⚠️ 必须在第 5 步成功之后：本步的 clearAllNodes 会无条件把内存清空并重写 nodes.yml，
        //    若第 5 步因写盘失败中止，这里再清一次就会让「内存已删、磁盘还在」的节点彻底消失。
        //
        //    AD2 的第二处：本步的返回值以前被丢弃（clearAllNodes 只返回 int），于是在「第 5 步
        //    顺利删干净、这一路的只读降级却拦下重写」这种组合下，重置仍会报一次全绿。现在它返回
        //    ClearResult，落盘失败就按 nodes 步骤中止。内存删除本身不可逆，但**部署数据还没动**，
        //    中止后可恢复（第 8 步才是不可逆的那一步）。
        NodeSystem liveNodes = live == null ? null : live.getNodeSystem();
        if (liveNodes != null) {
            NodeSystem.ClearResult cleared = liveNodes.clearAllNodes();
            if (!cleared.diskCleared()) {
                abort(ctx, "nodes", "nodes.yml write was refused or failed while clearing the in-memory node table"
                                + " (" + cleared.removed() + " node(s) dropped in memory, disk NOT updated)",
                        false, false, onDone);
                return;
            }
        }

        // 7. 商店 NPC：第 8 步只会删掉 arenas.yml 里的位置（= 下次不再生成），
        //    已经站在世界里的村民实体不会因此消失，且它带 PDC 标记、右键仍能打开商店。
        //    这里按「实体所在世界 == 本竞技场世界」精确清掉它。
        //    ⚠️ 绝不能改用 NpcManager.cleanupOrphans()：那会删掉所有世界的商店 NPC，
        //    包括大厅与其它竞技场的（商店是插件级单例，位置在哪个世界就归哪个竞技场）。
        //
        //    L55：返回值必须接进 Outcome，不能只进日志。旧实现里 "是否清掉了商店" 完全取自
        //    registry 快照（ResetCtx.hadShopNpc），而两个写路径此前只刷 deploy manager 不刷
        //    registry —— 于是「Cleared the shop NPC location」这条播报双向都可能撒谎。
        //    A1 修好写入口后 registry 已经可信，但这里仍以**实际清掉的实体**为准：
        //    它是这一步唯一能被观察到的事实，而不是一份可能被外部编辑甩开的快照。
        boolean shopNpcDespawned = despawnOwnShopNpc(world);
        ctx.markShopNpcDespawned(shopNpcDespawned);
        if (shopNpcDespawned) {
            plugin.getLogger().info(LOG + "shop-npc-despawned arena=" + arenaId + " world=" + world);
        }

        // 8. 清空部署数据（内部重建 registry，definition 引用自此变陈旧）
        ArenaManager definitions = multi.getDefinitionManager();
        boolean dataOk = definitions.clearDeploymentData(arenaId);
        if (dataOk) plugin.getLogger().info(LOG + "deployment-cleared arena=" + arenaId);
        if (!dataOk) {
            // #4：第 5 步删节点不可逆，而 core 没被清掉 → abort 会把竞技场重新启用。
            // 必须先按第 5 步前的快照把节点补回，否则重启用出来的是一张「可玩但 0 节点」的坏图。
            boolean nodesRolledBack = true;
            if (!nodeBackup.isEmpty()) {
                nodesRolledBack = NodeSystem.restoreNodesForWorld(dataFolder, world, nodeBackup);
                if (nodesRolledBack) {
                    plugin.getLogger().info(LOG + "nodes-rolled-back arena=" + arenaId
                            + " count=" + nodeBackup.size());
                } else {
                    plugin.getLogger().severe(LOG + "nodes-rollback-failed arena=" + arenaId
                            + " count=" + nodeBackup.size()
                            + " —— the arena will stay DISABLED to avoid a 0-node playable arena");
                }
            }
            // nodesCleared 表达「删除是否仍然生效」：回滚成功 → false；回滚失败/无节点 → true。
            abort(ctx, "deployment",
                    "clearDeploymentData returned false (arena missing or arenas.yml write failed)"
                            + (nodesRolledBack ? "; nodes restored" : "; NODE ROLLBACK FAILED"),
                    !nodesRolledBack || nodeBackup.isEmpty(), false, nodesRolledBack, onDone);
            return;
        }

        // 9. 让其它竞技场的 AdminDeployManager 重读最新 arenas.yml：
        //    否则它们下次 saveSpawnPoints 会用构造时的整份旧副本回写，把刚删的键全部「复活」
        multi.reloadAllDeploymentData();
        // 9b. M-16：本竞技场的向导「部署期上下文」缓存同样必须失效。
        //     reloadAllDeploymentData 只覆盖活动实例与定义侧的 AdminDeployManager，不触达
        //     SetupWizard.deploymentContexts —— 那个缓存的 GameManager 里有一份重置前的
        //     内存版 NodeSystem；同会话再走 /hilltop setup 第 4 步增删节点时，它以内存为准
        //     整份写回 nodes.yml，把刚被重置清空的节点全部「复活」。丢弃缓存后下次取用重建。
        plugin.getSetupWizard().invalidateDeploymentContext(arenaId);

        // 10. 地图回滚
        int pending = pendingFor(world);
        if (pending == 0) {
            // 没有待回滚方块 = 地图本来就是干净的，等价于回滚成功
            finish(ctx, true, true, null, true, true, onDone);
            return;
        }
        if (!worldLoaded) {
            // 世界没加载就动不了方块：保持 DISABLED，等世界可用后由管理员重试
            plugin.getLogger().warning(LOG + "aborted arena=" + arenaId
                    + " step=restore reason=world not loaded, cannot roll back " + pending + " block change(s)");
            finish(ctx, false, true, "restore", true, true, onDone);
            return;
        }

        // 回调可能在本调用栈内同步触发，finish 必须重入安全
        boolean accepted = mapRestore.restoreWithResult(world, mapOk ->
                finish(ctx, mapOk, false, mapOk ? null : "restore", true, true, onDone));
        plugin.getLogger().info(LOG + "restore-requested arena=" + arenaId + " blocks=" + pending
                + " accepted=" + accepted);
        if (!accepted) {
            // 世界名空白 / 世界不可用：restoreWithResult 直接返回 false 且不回调，必须自己收尾
            plugin.getLogger().warning(LOG + "aborted arena=" + arenaId
                    + " step=restore reason=restoreWithResult rejected the request (blank world name or world unavailable)");
            finish(ctx, false, false, "restore", true, true, onDone);
        }
    }

    /**
     * 第 12 步：收尾。
     *
     * <p><b>重入安全</b>：{@code MapRestoreManager.restoreWithResult} 有三条到达本方法的路径 ——</p>
     * <ul>
     *   <li><b>同步回调</b>：日志为空（或世界名合法且世界已加载但请求被合并后又立即完成）时，
     *       回调在 {@code reset()} 的调用栈内直接执行；</li>
     *   <li><b>合并回调</b>：世界已有活动回滚任务时，本服务的回调被追加进该任务的完成列表，
     *       稍后（或同一 tick 的后续批次）触发；</li>
     *   <li><b>无回调</b>：世界名空白 / 世界不可用 → 返回 false 且不回调，
     *       由 {@link #proceed} 主动调用本方法收尾。</li>
     * </ul>
     * <p>以及 {@code proceed} 中途失败/抛异常时的中止路径。所有路径统一用
     * {@link #releaseInFlight(String)} 的 {@code remove} 返回值当唯一门：只有摘掉 in-flight 记录的
     * 那一次调用会执行副作用（重新启用竞技场）并回调，其余一律静默返回 —— 因此
     * 「只回调一次」与「enableArena 只执行一次」同时成立。</p>
     */
    private void finish(ResetCtx ctx, boolean mapRestored, boolean mapRestoreSkipped, String failStep,
                        boolean nodesCleared, boolean dataCleared, Consumer<Outcome> onDone) {
        if (!releaseInFlight(ctx.arenaId())) return;

        boolean reinstated = false;
        ReinstateSkip reinstateSkipped = null;
        String step = failStep;
        if (!mapRestored) {
            // 与 ArenaInstance.reset 的保守策略一致：不回滚成功就保持 DISABLED，不开放一张半恢复的地图。
            // 这条路径不进入重启用判定，reinstateSkipped 保持 null（整体失败由 failStep 表达）。
            step = "restore";
            if (!mapRestoreSkipped) {
                plugin.getLogger().severe(LOG + "restore-failed arena=" + ctx.arenaId() + " world=" + ctx.world());
            }
        } else {
            reinstateSkipped = reinstate(ctx);
            reinstated = reinstateSkipped == null;
        }

        Outcome outcome = outcome(ctx, nodesCleared, dataCleared, mapRestored, mapRestoreSkipped,
                reinstated, reinstateSkipped, null, step);
        logDone(ctx, outcome);
        deliver(onDone, outcome);
    }

    /**
     * 中止：记录 WARN、尝试把竞技场恢复成重置前的启用状态、释放 in-flight 门、回调一次，
     * 后续步骤一律不再执行。
     *
     * <p><b>为什么中止必须恢复启用状态</b>：{@link #proceed} 在 nodes / deployment 两步之前就已
     * {@code disableArena}（第 4 步），而这两步失败时 {@code core} 与 {@code enabled} 都还没被改动 ——
     * 只要第 5 步的节点删除还能回滚，竞技场就是<b>完全可恢复</b>的。若中止就此收尾，它会永远停在
     * DISABLED，管理员只看得到一句「Partially successful」，无从得知需要重新 enable。因此这里统一走
     * {@link #reinstateRestoring(ResetCtx)}：判定前置与成功路径的 {@link #reinstate(ResetCtx)} 完全相同，
     * 因此中止后竞技场会回到<b>重置前</b>的启用状态（本来启用过的 → 重新入队；本来就没启用的 → 保持禁用）。</p>
     *
     * <p><b>例外</b>：第 8 步失败且节点回滚也失败时，{@code nodes.yml} 已经补不回来。此时重新启用只会
     * 得到一张 0 节点空图，因此调用方传 {@code tryReinstate=false}，竞技场保持 DISABLED，并通过
     * {@link ReinstateSkip#NODE_ROLLBACK_FAILED} 告诉 GUI 先修文件再手动 enable。</p>
     *
     * <p>恢复失败时把跳过原因透出到 {@link Outcome#reinstateSkipped()}，GUI 才会补一句「竞技场仍是禁用
     * 状态 + 怎么恢复」；恢复成功时它为 null，{@code reinstated} 为 true。</p>
     */
    private void abort(ResetCtx ctx, String step, String reason, boolean nodesCleared, boolean dataCleared,
                       Consumer<Outcome> onDone) {
        abort(ctx, step, reason, nodesCleared, dataCleared, true, onDone);
    }

    /**
     * 中止的完整形态。
     *
     * @param tryReinstate false = 破坏性副作用无法回滚（节点补不回来），宁可保持 DISABLED
     *                     也不能重新启用出一张 0 节点空图
     */
    private void abort(ResetCtx ctx, String step, String reason, boolean nodesCleared, boolean dataCleared,
                       boolean tryReinstate, Consumer<Outcome> onDone) {
        plugin.getLogger().warning(LOG + "aborted arena=" + ctx.arenaId() + " step=" + step + " reason=" + reason);
        if (!releaseInFlight(ctx.arenaId())) return;

        ReinstateSkip skip = tryReinstate
                ? reinstateRestoring(ctx)
                : ReinstateSkip.NODE_ROLLBACK_FAILED;
        Outcome outcome = outcome(ctx, nodesCleared, dataCleared, false, false, skip == null, skip, null, step);
        logDone(ctx, outcome);
        deliver(onDone, outcome);
    }

    /**
     * 中止路径专用的恢复启用：与 {@link #reinstate(ResetCtx)} 同一套判定，额外只做一件事 ——
     * 在恢复不了时补一行 WARNING，把「竞技场停在 DISABLED」讲明白（{@code reinstate} 自己的日志
     * 只说未启用的原因，不说后果）。
     *
     * <p>不改变判定语义：{@link ReinstateSkip#NOT_READY_BEFORE} 在这里同样是<b>正常</b>情形
     * （重置前该竞技场本来就没启用，{@code canReset} 也允许对「已部署但未启用」的竞技场重置），
     * 因此不走 WARNING、也不影响返回值。</p>
     *
     * @return null = 已成功放回启用队列；否则为未恢复的具体原因
     */
    private ReinstateSkip reinstateRestoring(ResetCtx ctx) {
        ReinstateSkip skip = reinstate(ctx);
        if (skip == null) {
            plugin.getLogger().info(LOG + "abort-reinstated arena=" + ctx.arenaId()
                    + " the arena was restored to its pre-reset enabled state");
            return null;
        }
        if (skip != ReinstateSkip.NOT_READY_BEFORE) {
            plugin.getLogger().warning(LOG + "abort-reinstate-skipped arena=" + ctx.arenaId()
                    + " reason=" + skip + "; the arena is left DISABLED");
        }
        return skip;
    }

    /**
     * 第 12 步的重新启用判定：让新 ArenaDefinition 装配进新 ArenaInstance 的唯一途径。
     *
     * <p><b>为什么必须先查 core</b>：本次重置刚刚删掉了 arenas.yml 里的 {@code core}，而
     * {@link MultiArenaManager#enableArena(String)} 在 {@code definition.getCore() == null} 时会
     * 直接返回 false 并打印「拒绝启用竞技场 …：尚未部署核心」——既不进启用队列也不会重试。
     * 那既不是错误也不该报 WARN（核心被清空正是重置的预期结果），因此在调用前先自行短路，
     * 把「未启用的原因」如实回传给 GUI。</p>
     *
     * @return null = 已成功放回启用队列；否则为未启用的具体原因
     */
    private ReinstateSkip reinstate(ResetCtx ctx) {
        if (!ctx.wasReady()) {
            plugin.getLogger().info(LOG + "reinstate-skipped arena=" + ctx.arenaId()
                    + " reason=NOT_READY_BEFORE no active instance before the reset, nothing to re-enable");
            return ReinstateSkip.NOT_READY_BEFORE;
        }

        try {
            MultiArenaManager multi = plugin.getMultiArenaManager();
            ArenaDefinition fresh = multi.getDefinitionManager().getArena(ctx.arenaId());
            if (fresh == null) {
                // 定义在重置过程中被外部删除：不该发生，按「本该成功却被拒」处理
                plugin.getLogger().warning(LOG + "reinstate-rejected arena=" + ctx.arenaId()
                        + " reason=ENABLE_REJECTED the arena definition no longer exists");
                return ReinstateSkip.ENABLE_REJECTED;
            }
            if (fresh.getCore() == null) {
                plugin.getLogger().info(LOG + "reinstate-skipped arena=" + ctx.arenaId()
                        + " reason=MISSING_CORE core location cleared, redeploy before enabling");
                return ReinstateSkip.MISSING_CORE;
            }
            if (!fresh.isEnabled()) {
                plugin.getLogger().info(LOG + "reinstate-skipped arena=" + ctx.arenaId()
                        + " reason=CONFIG_DISABLED the arena is enabled: false in the config");
                return ReinstateSkip.CONFIG_DISABLED;
            }
            if (multi.enableArena(ctx.arenaId())) return null;

            plugin.getLogger().warning(LOG + "reinstate-rejected arena=" + ctx.arenaId()
                    + " reason=ENABLE_REJECTED enableArena returned false (core and enabled are both fine)");
            return ReinstateSkip.ENABLE_REJECTED;
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, LOG + "reinstate-failed arena=" + ctx.arenaId(), exception);
            return ReinstateSkip.ENABLE_REJECTED;
        }
    }

    // ========== 工具 ==========

    /** 按 registry 的「忽略大小写」口径解析竞技场定义；不存在或 id 空白返回 null。 */
    private ArenaDefinition resolve(String arenaId) {
        if (arenaId == null || arenaId.isBlank()) return null;
        return plugin.getMultiArenaManager().getDefinitionManager().getArena(arenaId);
    }

    /**
     * 摘掉 in-flight 记录；返回 true 表示本次调用是「赢家」。
     * 所有终态路径都必须先过这道门，这是幂等与「只回调一次」的唯一保证。
     */
    private boolean releaseInFlight(String arenaId) {
        return arenaId != null && inFlight.remove(arenaId) != null;
    }

    private Outcome outcome(ResetCtx ctx, boolean nodesCleared, boolean dataCleared, boolean mapRestored,
                            boolean mapRestoreSkipped, boolean reinstated, ReinstateSkip reinstateSkipped,
                            Gate blockedBy, String failStep) {
        return new Outcome(ctx.arenaId(),
                dataCleared,
                nodesCleared,
                // L55：「是否清掉了商店」不能只取 registry 快照（ctx.hadShopNpc()）—— 两个 shop-npc
                // 写路径此前只刷 deploy manager 不刷 registry，于是这条播报在「清了却报没清」与
                // 「没清却报清了」两个方向都会撒谎。现在取两个**独立的**证据之并集：
                // ① 第 7 步确实 despawn 掉了一个站在本竞技场世界的实体（可观察的事实）；
                // ② arenas.yml 里确实写着这个位置、且本次重置真的把部署数据删掉了（dataCleared）。
                // 只取 ① 会漏掉「配置里有位置、但实体没生成出来」这种常见情形（世界未加载 /
                // respawnFromConfig 失败），而那正是「已清除商店 NPC 位置」这句文案要覆盖的。
                ctx.shopNpcDespawned() || (ctx.hadShopNpc() && dataCleared),
                mapRestored,
                mapRestoreSkipped,
                reinstated,
                safeStatus(ctx.arenaId()),
                blockedBy,
                ctx.pendingBlocksBefore(),
                failStep,
                reinstateSkipped);
    }

    /**
     * 未开始执行时的结果（blockedBy != OK）。此时一个字段都不该谎报成功，
     * 但 {@code blocksPendingBefore} / {@code statusAfter} 仍尽力给出真实值，供 GUI 提示用。
     */
    private Outcome blockedOutcome(String arenaId, ArenaDefinition definition, Gate gate) {
        String key = definition == null ? arenaId : definition.getId();
        // pendingFor 按世界名为键（MapRestoreManager.journals 以世界名为键），传竞技场 ID 会恒查空。
        return new Outcome(key, false, false, false, false, false, false,
                safeStatus(key), gate, pendingFor(definition == null ? null : definition.getWorldName()),
                null, null);
    }

    /**
     * 查询某世界待回滚方块数。世界名为空（拿到定义但 world 未配置）时返回 0：
     * {@link MapRestoreManager#getPendingCount(String)} 的底层是 ConcurrentHashMap，传 null 会抛 NPE。
     */
    private int pendingFor(String worldName) {
        if (worldName == null || worldName.isBlank()) return 0;
        return plugin.getMapRestoreManager().getPendingCount(worldName);
    }

    /**
     * 清掉「本竞技场世界里」的商店 NPC 实体，返回是否确实清掉了一个。
     *
     * <p>插件级商店是单例（{@link com.hilltopvillage.shop.NpcManager} 只持有一个实体），
     * 位置在哪个世界就归哪个竞技场，因此用<b>世界名相等</b>作为归属判定：世界不匹配说明这个商店
     * 是别的竞技场或大厅的，保持不动。判定与清除统一走
     * {@link NpcManager#despawnIfInWorld(String)}（商店清除入口共用同一份语义）。</p>
     *
     * <p>世界不加载也不会误判——插件全库没有任何 {@code unloadWorld} 调用，竞技场世界一旦加载
     * 就常驻，因此 {@code npc.getLocation()} 恒可用。</p>
     */
    private boolean despawnOwnShopNpc(String world) {
        if (world == null || world.isBlank() || plugin.getShopManager() == null) return false;
        NpcManager npcManager = plugin.getShopManager().getNpcManager();
        if (npcManager == null) return false;

        return npcManager.despawnIfInWorld(world);
    }

    /** 查状态；id 为 null / 空白时返回 DISABLED，避免把 null 传进底层映射（会抛 NPE）。 */
    private ArenaStatus safeStatus(String arenaId) {
        if (arenaId == null || arenaId.isBlank()) return ArenaStatus.DISABLED;
        return plugin.getMultiArenaManager().getStatus(arenaId);
    }

    private void logDone(ResetCtx ctx, Outcome outcome) {
        plugin.getLogger().info(LOG + "done arena=" + ctx.arenaId()
                + " mapRestored=" + outcome.mapRestored()
                + " reinstated=" + outcome.reinstated()
                + " statusAfter=" + outcome.statusAfter()
                + " elapsedMs=" + (System.currentTimeMillis() - ctx.startedAt()));
    }

    /** 回调异常不得影响本服务状态：吞掉并记日志，绝不向上冒泡破坏调用方流程。 */
    private void deliver(Consumer<Outcome> onDone, Outcome outcome) {
        if (onDone == null) return;
        try {
            onDone.accept(outcome);
        } catch (RuntimeException exception) {
            plugin.getLogger().log(Level.SEVERE, LOG + "callback-failed arena=" + outcome.arenaId(), exception);
        }
    }
}
