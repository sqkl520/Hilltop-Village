package com.hilltopvillage.command;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.admin.AdminDeployManager;
import com.hilltopvillage.arena.ArenaDefinition;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.arena.ArenaManager;
import com.hilltopvillage.core.GameManager;
import com.hilltopvillage.shop.NpcManager;
import com.hilltopvillage.util.LanguageManager;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public class SetupWizard implements Listener {

    /** 生成点 GUI 每页条目数（54 格 GUI：slots 0-44 为条目，45-53 为底部操作行） */
    private static final int SPAWNS_PER_PAGE = 45;

    private final HilltopVillagePlugin plugin;
    private final LanguageManager lang;
    private final ConcurrentHashMap<UUID, SetupSession> sessions = new ConcurrentHashMap<>();
    /**
     * 未部署竞技场的「部署期 GameManager」缓存（arenaId → GameManager）。
     *
     * <p>未部署竞技场没有正式 ArenaInstance（{@code MultiArenaManager.getArena()} 返回 null），
     * 因此拿不到挂在实例上的 GameManager / AdminDeployManager / NodeSystem。这里按需创建一个
     * 只依赖 ArenaDefinition + 已加载世界的部署期 GameManager，让向导能把坐标写进 arenas.yml，
     * 从而打破「没部署→没实例→setup 报无活动竞技场」的死锁。部署完成后随
     * {@link #finishDeployment(String)} 丢弃。</p>
     */
    private final ConcurrentHashMap<String, GameManager> deploymentContexts = new ConcurrentHashMap<>();
    /** PDC key：内部 tag 用持久化数据容器存储，不显示给玩家 */
    private final NamespacedKey TAG_KEY;

    public SetupWizard(HilltopVillagePlugin plugin) {
        this.plugin = plugin;
        this.lang = plugin.getLanguageManager();
        this.TAG_KEY = new NamespacedKey(plugin, "setup-tag");
    }

    /**
     * 解析本次部署目标竞技场的 GameManager。
     *
     * <p>按<b>玩家当前所在竞技场</b>解析（会话里存的 arenaId，缺失时按所在世界反查定义），
     * 不再写死默认竞技场 —— 这顺带修复了「向导只能部署默认场」的问题。解析交给
     * {@link #deploymentGameManager(String)}：已启用竞技场用其正式实例的 GameManager，
     * 未部署竞技场用部署期 GameManager。</p>
     *
     * @return 目标竞技场的 GameManager；玩家不在任何竞技场世界 / 世界未加载时返回 null
     */
    private GameManager gameManager(Player player) {
        String arenaId = resolveArenaId(player);
        return arenaId == null ? null : deploymentGameManager(arenaId);
    }

    /** 解析部署工具（走 {@link #gameManager(Player)} 的同一套按会话/世界解析逻辑） */
    private AdminDeployManager deploy(Player player) {
        GameManager gm = gameManager(player);
        return gm == null ? null : gm.getAdminDeployManager();
    }

    /**
     * 解析该玩家本次部署的目标竞技场 ID：优先会话里存的 arenaId，缺失时按玩家所在世界反查。
     *
     * @return 竞技场 ID；玩家不在任何已配置竞技场世界时返回 null
     */
    private String resolveArenaId(Player player) {
        SetupSession session = sessions.get(player.getUniqueId());
        if (session != null && session.arenaId != null) return session.arenaId;
        ArenaDefinition def = plugin.getMultiArenaManager().getDefinitionManager()
                .getArenaByWorld(player.getWorld().getName());
        return def == null ? null : def.getId();
    }

    /**
     * 目标竞技场的运行时（live）实例；未启用 / 无实例 / ID 解析失败时返回 null。
     *
     * <p>商店守卫（清除 / 移动）必须读 <b>live 实例状态</b>（{@link ArenaInstance#getState()}）：
     * {@code GameManager.getState()} 的 {@code STARTING} 是 startGame() 同步方法体内的瞬时帧、
     * 外部永不可观测（L4-01），用它判定会让开局倒计时期间的守卫成为死代码。
     * 无实例 = 未开打，一律放行。</p>
     */
    private ArenaInstance liveInstance(String arenaId) {
        if (arenaId == null || arenaId.isBlank()) return null;
        return plugin.getMultiArenaManager().getArena(arenaId);
    }

    /** 本次部署目标竞技场是否正处于对局窗口（含结算倒计时）；无实例 = 未开打，返回 false */
    private boolean isTargetArenaInGame(Player player) {
        ArenaInstance live = liveInstance(resolveArenaId(player));
        return live != null && NpcManager.isGameInProgress(live.getState());
    }

    /**
     * 取某竞技场的部署期 GameManager。
     *
     * <p>优先返回已启用竞技场<b>正式实例</b>的 GameManager（部署改动须由它写入，才能让运行中的对局
     * 立即生效，并避免两份 AdminDeployManager 各写一份 arenas.yml 竞态）；没有正式实例（竞技场尚未部署、
     * 未进启用队列）时，惰性创建一个<b>只依赖 ArenaDefinition + 已加载世界</b>的部署期 GameManager 并缓存。</p>
     *
     * <p>这正是打破「没部署→没 core→没实例→setup 报无活动竞技场→永远无法部署」死锁的关键：
     * 部署期 GameManager 的 core 允许为 null（{@link GameManager} 构造函数不解引用 core；向导读 core
     * 走 {@code AdminDeployManager.getCoreLocation()}，对 null 安全），且不启动任何 Bukkit 任务，
     * 部署完成后随 {@link #finishDeployment(String)} 丢弃，GC 安全。</p>
     *
     * @return GameManager；竞技场定义不存在或世界未加载时返回 null
     */
    private GameManager deploymentGameManager(String arenaId) {
        ArenaInstance live = plugin.getMultiArenaManager().getArena(arenaId);
        if (live != null) {
            // 已有正式实例：改用它，顺手丢弃可能残留的部署期上下文（避免两份并存写盘）
            deploymentContexts.remove(arenaId);
            return live.getGameManager();
        }
        GameManager cached = deploymentContexts.get(arenaId);
        if (cached != null) {
            // 每次取用时重读 arenas.yml：部署期上下文的 AdminDeployManager 在构造时缓存了整份文件副本，
            // 两次向导操作之间磁盘可能被外部写入（如管理 GUI 的商店清除、其它竞技场的部署命令），
            // 不刷新的话向导的下一次 saveSpawnPoints() 会拿旧内存值把外部改动整份写回（「清除没生效」）。
            cached.getAdminDeployManager().loadSpawnPoints();
            // M-16：NodeSystem 同样重载。部署期上下文的 NodeSystem 在创建时把 nodes.yml 读进内存，
            // 重置竞技场（ArenaResetService）清空 nodes.yml 后不回写这里的旧内存表；同会话重走第 4 步
            // 增删任一节点会以内存为准整份写回 → 被清空的节点复活。重载按世界过滤重读磁盘
            // （reset 后已空 → 重读得空表），部署期上下文无对局（无血量状态可洗），安全。
            // 守卫：仅当目标世界仍加载时重载——世界未加载时 loadNodesFromConfig 会把全部节点
            // 跳过并清空内存（保留旧内存更安全，世界恢复后玩家自然重进本分支刷新）。
            // 双保险：ArenaResetService 收尾还会调 invalidateDeploymentContext(arenaId) 直接丢弃上下文。
            org.bukkit.World arenaWorld = cached.getGameWorld();
            if (arenaWorld != null && Bukkit.getWorld(arenaWorld.getName()) != null) {
                cached.getNodeSystem().loadNodesFromConfig();
            }
            return cached;
        }
        return deploymentContexts.computeIfAbsent(arenaId, this::createDeploymentContext);
    }

    /** 为未部署竞技场创建部署期 GameManager（core 可为 null；世界未加载返回 null，computeIfAbsent 不缓存） */
    private GameManager createDeploymentContext(String arenaId) {
        ArenaDefinition def = plugin.getMultiArenaManager().getDefinitionManager().getArena(arenaId);
        if (def == null) return null;
        World world = Bukkit.getWorld(def.getWorldName());
        if (world == null) return null;  // 玩家正站在该世界里，正常必然已加载
        return new GameManager(plugin, def.getId(), world,
                def.getCore(), def.getSpawnPoints(), def.getMobSpawnPoints());
    }

    /**
     * 部署完成收尾：让 registry 读到刚写入磁盘的 core，并把竞技场放进启用队列获得正式实例，
     * 使其可被 /hilltop start / join 正常使用；随后丢弃部署期上下文。
     *
     * <p>仅当该竞技场当前还没有正式实例时才 reload+enable（re-setup 已部署竞技场时实例已在跑、无需重启；
     * {@code enabled: false} 的竞技场会被 {@code enableArena} 如实拒绝，符合预期）。</p>
     *
     * @return true = 该竞技场已就绪或已成功入队（玩家可 join）；false = 未能启用，
     *         需要服主检查 arenas.yml（{@code enabled: false} 时按 F-3 文案指引改 true 重启，
     *         或在 {@code auto-start-arenas=false} 时用 /hilltop enable 手动入队）
     */
    private boolean finishDeployment(String arenaId) {
        if (arenaId == null) return false;
        if (plugin.getMultiArenaManager().getArena(arenaId) == null) {
            // 部署数据已由 AdminDeployManager 写入 arenas.yml，但 registry 里的定义仍是旧快照（core 为空），
            // 必须先 reload 让 enableArena 读到非空 core，否则会被「尚未部署核心」拒绝。
            plugin.getMultiArenaManager().reloadDefinitions();
            plugin.getMultiArenaManager().enableArena(arenaId);
        }
        deploymentContexts.remove(arenaId);
        // enableArena 返回 true 覆盖三种情形：已就绪 / 刚入队 / 已在队列中；只有被拒绝才需要服主手动处理
        return plugin.getMultiArenaManager().getArena(arenaId) != null
                || plugin.getMultiArenaManager().getStatus(arenaId).isPending();
    }

    /**
     * 丢弃某竞技场的部署期上下文缓存（跨 lane 接口，供重置竞技场路径调用，见 M-16）。
     *
     * <p>部署期 GameManager 缓存里挂着 NodeSystem 等内存侧数据；竞技场重置（清空部署数据）
     * 后若缓存仍在，同会话再走向导第 4 步会把已清空的节点整份写回 nodes.yml（数据复活）。
     * 重置路径（ArenaResetService）在清空部署数据后调用本方法即可让下次取用重新构建。</p>
     *
     * @return true = 确有缓存被丢弃；false = 本就没有缓存
     */
    public boolean invalidateDeploymentContext(String arenaId) {
        return arenaId != null && deploymentContexts.remove(arenaId) != null;
    }

    public void start(Player player) {
        // 按玩家当前所在世界解析竞技场定义（不再写死默认竞技场）——这同时修复了
        // 「服主站在未部署竞技场世界里执行 setup 被提示无活动竞技场」的部署死锁。
        ArenaDefinition def = plugin.getMultiArenaManager().getDefinitionManager()
                .getArenaByWorld(player.getWorld().getName());
        if (def == null) {
            player.sendMessage(lang.getFor(player, "setup.no-arena-here"));
            return;
        }
        String arenaId = def.getId();

        // 部署期上下文须可用（世界已加载——玩家就站在里面，正常必然成立）
        if (deploymentGameManager(arenaId) == null) {
            player.sendMessage(lang.getFor(player, "setup.no-arena-here"));
            return;
        }

        // Fix 5: resume in-memory session instead of resetting
        SetupSession existing = sessions.get(player.getUniqueId());
        if (existing != null) {
            boolean arenaSwitched = existing.arenaId != null && !existing.arenaId.equals(arenaId);
            if (arenaSwitched) {
                // P2-2：内存会话属于另一个竞技场（换场）—— 步骤指针不能跟着走，从第 1 步重新开始
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.resumed-arena-mismatch",
                                existing.arenaId, arenaId)));
                existing.step = 1;
            }
            existing.arenaId = arenaId;  // 跨重连重建 / 换场时刷新目标竞技场
            if (arenaSwitched) {
                // 同步落盘（step=1 + 新 arenaId）：防止此刻重启后 config.yml 里的旧步骤指针再次接管
                plugin.getConfig().set("wizard.step." + player.getUniqueId(), existing.step);
                plugin.getConfig().set("wizard.arena." + player.getUniqueId(), existing.arenaId);
                plugin.saveConfig();
            }
            if (existing.step > 1) {
                sendResuming(player, existing.step, arenaId);
            }
            showStep(player, existing);
            return;
        }
        // Fix 4: restore step from persistent config after disconnect
        int savedStep = plugin.getConfig().getInt("wizard.step." + player.getUniqueId(), 0);
        // P2-2：同时读取上次进度所属的竞技场 —— wizard.step 只有步骤、没有竞技场，
        // 换场后恢复会把步骤指针接到另一个竞技场（并最终在完成时顶掉原场的半程记忆）
        String savedArena = plugin.getConfig().getString("wizard.arena." + player.getUniqueId());
        SetupSession session = new SetupSession();
        session.arenaId = arenaId;
        // P2-7：恢复条件放宽为 1..TOTAL_STEPS（step=8 恢复后由 showStepDone 的四项复核兜底，
        // 复核不过会自动跳回缺项步骤，不会再出现「step=8 落盘但被拒绝恢复」的死循环）
        if (savedStep >= 1 && savedStep <= TOTAL_STEPS) {
            if (savedArena != null && !savedArena.equals(arenaId)) {
                // P2-2：持久化进度属于另一个竞技场 —— 从第 1 步重新开始并说明原因
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.resumed-arena-mismatch", savedArena, arenaId)));
            } else {
                session.step = savedStep;
                // 第 1 步与全新开始无差别，不额外播报恢复横幅（避免「从第 1 步恢复」的怪话）
                if (savedStep > 1) {
                    sendResuming(player, savedStep, arenaId);
                }
            }
        }
        sessions.put(player.getUniqueId(), session);
        showStep(player, session);
    }

    /** 发送恢复横幅（setup.resuming；{0}=步骤、{1}=竞技场、{2}=世界名，便于服主自检目标是否正确） */
    private void sendResuming(Player player, int step, String arenaId) {
        ArenaDefinition def = arenaId == null ? null
                : plugin.getMultiArenaManager().getDefinitionManager().getArena(arenaId);
        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(lang.getFor(player, "setup.resuming", String.valueOf(step),
                        arenaId != null ? arenaId : "?",
                        def != null ? def.getWorldName() : "?")));
    }

    /**
     * M-02：坐标采集类子命令的世界守卫。
     *
     * <p>会话在竞技场世界建立后会一直存活（saveexit 也不销毁），聊天历史里的按钮在离开
     * 竞技场世界后仍可点击 —— 若无此守卫，大厅坐标会被静默写入 arenas.yml（不重启时开局
     * 会把玩家跨世界传送、村民生成到大厅；重启后坐标按竞技场世界重新绑定固化），而粒子
     * 预览因世界不匹配又看不到错误点，管理员几乎不可能自查发现。</p>
     *
     * <p>只对「采集 player.getLocation() 写入配置」的子命令生效；saveexit / goto / rescan /
     * preview / overview / spawngui / nodesgui / villagersgui / show-particles 等展示类或
     * 不采坐标的子命令不受此守卫限制。</p>
     *
     * @return true = 玩家不在会话目标竞技场世界内，已发送拒绝提示（调用方须立即 break）
     */
    private boolean blockedByWorldGuard(Player player, SetupSession s) {
        World target = arenaWorld(player);
        if (target != null && player.getWorld().equals(target)) return false;
        ArenaDefinition def = s != null && s.arenaId != null
                ? plugin.getMultiArenaManager().getDefinitionManager().getArena(s.arenaId)
                : null;
        String name = def == null ? "setup"
                : (def.getDisplayName() != null ? ChatColor.translateAlternateColorCodes('&', def.getDisplayName())
                        : def.getId());
        player.sendMessage(lang.getFor(player, "deploy.must-be-in-arena-world",
                name, def != null ? def.getWorldName() : "?"));
        return true;
    }

    /** 向导总步骤数（1 世界 → 2 核心 → 3 生成点 → 4 节点 → 5 村民 → 6 商店 → 7 预览 → 8 完成） */
    private static final int TOTAL_STEPS = 8;

    /**
     * 步骤守卫判定（纯函数，可单测）：子命令在 {@code step} 是否可用。
     *
     * <p>抽成静态方法是为了让「哪些按钮在哪些步骤有效」这条合同可以被单元测试钉住 ——
     * 它正是本次缺陷的症结所在：按钮在聊天历史里永远可点，是否真正执行完全取决于这个判定。</p>
     *
     * @param step         当前步骤
     * @param requiredStep 该子命令所属的步骤
     * @return true = 可用
     */
    static boolean stepAllows(int step, int requiredStep) {
        return step == requiredStep;
    }

    /**
     * 等待区按钮的步骤判定（纯函数，可单测）。
     *
     * <p>与其它按钮不同：[设为等待区] 只写 {@code waiting-location}，<b>不推进步骤、不碰核心</b>，
     * 是一次幂等的独立写操作，因此在世界确认之后（{@code step >= 2}）任一步骤都允许补点。
     * 这正是用户报告的诉求：「先设核心，再回头设等待区」。</p>
     *
     * @param step 当前步骤
     * @return true = 可以设置等待区
     */
    static boolean waitingSettableAt(int step) {
        return step >= 2 && step <= TOTAL_STEPS;
    }

    /** 过期按钮的回程命令（纯函数，可单测）：跳到该按钮所属的步骤 */
    static String recoveryCommand(int requiredStep) {
        return "/hilltop setup goto " + requiredStep;
    }

    /**
     * 统一的步骤守卫：按钮所属步骤与当前步骤不符时，播报「这行按钮已过期」并附可点击的跳转入口。
     *
     * <p><b>为什么需要它</b>：向导的按钮全部是 {@code ClickEvent.runCommand}，它们被点过一次之后
     * <b>仍留在聊天历史里、仍然可点</b>。第 2 步的 [设为核心] 会推进到第 3 步，于是同一行里
     * 紧挨着的 [设为等待区] 变成了过期按钮；管理员点它时，旧实现只回一句
     * {@code setup.unknown}（「未知的部署命令。」）—— 管理员并没有打错命令，他点的是<b>自己刚收到的
     * 那行按钮</b>，却被指责「命令未知」，既误导又堵死了他唯一想做的事。</p>
     *
     * <p>本方法把「过期」如实说出来，并给出<b>一键跳转</b>：{@code [跳到第 N 步]} 执行
     * {@code /hilltop setup goto N}，回到该按钮所属的步骤重新操作（{@code goto} 不改任何数据，
     * 只换视图与步骤指针，因此可以放心一键跳回）。</p>
     *
     * <p>跳转入口刻意做成「回到该步再点一次才写盘」：过期按钮本身<b>不产生任何副作用</b>，
     * 因此管理员不会因为手滑点到一行几小时前的旧按钮，就把脚下位置的坐标悄悄写进 arenas.yml
     * —— 尤其是 [设为核心] 的旧按钮，若照旧执行会把核心（重生点 / 村民生成点）搬到管理员
     * 此刻站着的地方。旧按钮的写盘语义一律保留在 {@code goto} 回去后的原按钮上。</p>
     *
     * <p>为什么不直接建议 {@code /hilltop deploy setwaiting}：该命令要求目标竞技场已有<b>运行实例</b>
     * （{@code HilltopCommandHandler.handleDeployCommand} 在 {@code deployArena == null} 时直接回
     * 「竞技场未部署」），而向导进行到第 3~7 步时竞技场尚未 enable，此刻跑它必然失败。
     * 因此跳转只指向向导内一定可用的 {@code goto}。</p>
     *
     * @param requiredStep 该按钮所属的步骤号
     * @return true = 步骤不符，已发送提示（调用方须立即 break）；false = 步骤相符，调用方继续
     */
    private boolean rejectStaleStep(Player player, SetupSession s, int requiredStep) {
        if (stepAllows(s.step, requiredStep)) return false;
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(
                lang.getFor(player, "setup.stale-step", String.valueOf(s.step),
                        String.valueOf(TOTAL_STEPS), String.valueOf(requiredStep))));
        List<Button> buttons = new ArrayList<>();
        buttons.add(new Button(lang.getFor(player, "setup.btn-back-to-step", String.valueOf(requiredStep)),
                recoveryCommand(requiredStep)));
        sendButtonLine(player, buttons);
        return true;
    }

    private void showStep(Player player, SetupSession s) {
        // 预览村民只服务于第 5 步村民管理：一旦离开该步就立即移除，
        // 避免它们残留到后续步骤、部署完成乃至开局（与开局生成的真村民混淆）。
        if (s.step != 5) {
            clearVillagerPreviews(player);
        }
        switch (s.step) {
            case 1: showStepWorld(player, s); break;
            case 2: showStepCore(player, s); break;
            case 3: showStepSpawns(player, s); break;
            case 4: showStepNodes(player, s); break;
            case 5: showStepVillagers(player, s); break;
            case 6: showStepShop(player, s); break;
            case 7: showStepPreview(player, s); break;
            case 8: showStepDone(player); break;
        }
    }

    // === Step 1: Confirm World ===
    private void showStepWorld(Player player, SetupSession s) {
        World world = player.getWorld();
        String msg = lang.getFor(player, "setup.step1", "1", "8")
                .replace("{world}", world.getName());
        sendClickableMsg(player, msg + " " + lang.getFor(player, "setup.btn-confirm-world"), "/hilltop setup confirm-world");
    }

    /** goto命令辅助：仅发送Step 1消息（不修改session） */
    private void sendStepWorldMessage(Player player, SetupSession s) {
        World world = player.getWorld();
        String msg = lang.getFor(player, "setup.step1", "1", "8")
                .replace("{world}", world.getName());
        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(msg + " " + lang.getFor(player, "setup.btn-confirm-world"))
                .clickEvent(ClickEvent.runCommand("/hilltop setup confirm-world")));
    }

    // === Step 2: Set Core (+ optional waiting area) ===
    private void showStepCore(Player player, SetupSession s) {
        String msg = lang.getFor(player, "setup.step2", "2", "8");
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        sendCoreButtons(player);
    }

    /** goto命令辅助：仅发送Step 2消息（不修改session） */
    private void sendStepCoreMessage(Player player, SetupSession s) {
        String msg = lang.getFor(player, "setup.step2", "2", "8");
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        sendCoreButtons(player);
    }

    /**
     * 第 2 步的两个按钮：`[设为核心]` 与 `[设为等待区]`（等待区可选，塞进本步而不新增步骤）。
     *
     * <p>两个按钮互不依赖、顺序任意、各自独立写盘：点 [设为等待区] 后停留在第 2 步（还会再发一次
     * 本行按钮），点 [设为核心] 才推进到第 3 步。分开渲染的原因即在于此 —— 若把两个按钮拼进
     * 同一行文本，点完等待区后无法只重发按钮而不重复整段说明。</p>
     */
    private void sendCoreButtons(Player player) {
        List<Button> buttons = new ArrayList<>();
        buttons.add(new Button(lang.getFor(player, "setup.btn-confirm-core"), "/hilltop setup confirm-core"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-confirm-waiting"), "/hilltop setup confirm-waiting"));
        sendButtonLine(player, buttons);
    }

    // === Step 3: Spawn Points（聊天栏优先，GUI 按需打开） ===
    private void showStepSpawns(Player player, SetupSession s) {
        // 不再自动打开 GUI：管理员需要先走到生成点位置，GUI 挡视角无法移动喵
        String msg = lang.getFor(player, "setup.step3", "3", "8");
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        // STORY-1.2：同一步内追加怪物刷怪点说明（两套点各需 ≥1，不新增向导步骤，总步数仍为 8）
        String mobMsg = lang.getFor(player, "setup.step3-mobspawns", "3", "8");
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(mobMsg));
        // 进度提示：显示已设置的玩家出生点与怪物刷怪点数量
        int spawnCount = deploy(player).getSpawnPoints().size();
        int mobCount = deploy(player).getMobSpawnPoints().size();
        String progress = lang.getFor(player, "setup.step3.progress", String.valueOf(spawnCount), String.valueOf(mobCount));
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(progress));
        sendSpawnButtons(player);
    }

    /**
     * 发送 Step 3 的可点击按钮行（添加当前位置 / 添加刷怪点 / 打开生成点总览 / 保存并返回大厅）。
     *
     * <p>F-9：两个子管理界面收进「生成点总览」枢纽，聊天栏只保留一个入口按钮；
     * 全流程唯一的 [完成] 按钮在总览 GUI 内（底行正中 slot 49），聊天栏不再放 [完成] 避免误触。</p>
     */
    private void sendSpawnButtons(Player player) {
        List<Button> buttons = new ArrayList<>();
        buttons.add(new Button(lang.getFor(player, "setup.btn-add-player-spawn"), "/hilltop setup addspawn"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-add-mob-spawn"), "/hilltop setup addmobspawn"));
        // F-9：总览入口（内含两个子管理界面与唯一 [完成]）
        buttons.add(new Button(lang.getFor(player, "setup.btn-open-overview"), "/hilltop setup overview"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-save-exit"), "/hilltop setup saveexit"));
        sendButtonLine(player, buttons);
    }

    /**
     * 打开生成点总览 GUI（F-9：第 3 步的枢纽界面——作者需求「将两个管理界面用一个界面链接起来，
     * 在那个链接界面添加完成按钮」）。聊天栏 [打开生成点总览] 按钮与命令 {@code /hilltop setup overview}
     * 均走这里；界面内显示两套点的计数与状态、两个子管理界面入口，以及全流程唯一的 [完成]。
     */
    private void showStepSpawnsOverview(Player player) {
        openWizardGui(player, buildSpawnsOverview(player));
    }

    /** 构建生成点总览界面（不打开；供同步打开与点击后的延迟切换共用） */
    private Inventory buildSpawnsOverview(Player player) {
        Inventory inv = Bukkit.createInventory(player, 54,
                lang.getFor(player, "setup.gui-spawns-overview-title"));
        refreshSpawnsOverview(inv, player);
        return inv;
    }

    /** 打开生成点管理 GUI（可从聊天按钮或命令随时重新打开，不再丢失入口；F-9 起亦可从总览进入） */
    private void showStepSpawnsGui(Player player, SetupSession s) {
        openWizardGui(player, buildSpawnGui(player, s));
    }

    /** 构建生成点管理界面（54 格，带翻页；不打开——F-9 总览内延迟切换复用） */
    private Inventory buildSpawnGui(Player player, SetupSession s) {
        Inventory inv = Bukkit.createInventory(player, 54,
                lang.getFor(player, "setup.gui-spawns-title"));
        refreshSpawnGui(inv, player, s.spawnPage);
        return inv;
    }

    /** 打开怪物刷怪点管理 GUI（STORY-1.2：与生成点 GUI 同布局，数据源为 mob-spawn-points） */
    private void showStepMobSpawnsGui(Player player, SetupSession s) {
        openWizardGui(player, buildMobSpawnGui(player, s));
    }

    /** 构建怪物刷怪点管理界面（不打开；F-9 总览内延迟切换复用） */
    private Inventory buildMobSpawnGui(Player player, SetupSession s) {
        Inventory inv = Bukkit.createInventory(player, 54,
                lang.getFor(player, "setup.gui-mobspawns-title"));
        refreshMobSpawnGui(inv, player, s.mobSpawnPage);
        return inv;
    }

    /**
     * 打开向导 GUI。
     *
     * <p>M-03 常驻化后本方法不再需要注册/注销监听器：监听器在 onEnable 注册一次、永不注销，
     * 「先开后注册」的顺序问题随之消失（事件处理器内部自带标题匹配 + 会话 null 判断）。</p>
     */
    private void openWizardGui(Player player, Inventory inv) {
        player.openInventory(inv);
    }

    private void refreshSpawnGui(Inventory inv, Player player, int page) {
        inv.clear();
        List<org.bukkit.Location> points = deploy(player).getSpawnPoints();
        // Show up to 45 entries per page in slots 0–44
        int startIdx = page * SPAWNS_PER_PAGE;
        int endIdx = Math.min(startIdx + SPAWNS_PER_PAGE, points.size());
        for (int i = startIdx; i < endIdx; i++) {
            org.bukkit.Location loc = points.get(i);
            int slot = i - startIdx;
            inv.setItem(slot, makeItem(Material.COMPASS,
                    lang.getFor(player, "setup.spawn-entry",
                            String.valueOf(i + 1), fmt(loc.getX()), fmt(loc.getY()), fmt(loc.getZ())),
                    lang.getFor(player, "setup.spawn-entry-lore"),
                    "setup-spawn-" + i));
        }
        // slot 45: prev page arrow (or placeholder)
        if (page > 0) {
            inv.setItem(45, makeItem(Material.ARROW, lang.getFor(player, "setup.btn-prev-page"), "setup-prev-page"));
        } else {
            inv.setItem(45, makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", "setup-noop"));
        }
        // slot 47: show particles
        inv.setItem(47, makeItem(Material.FIREWORK_STAR, lang.getFor(player, "setup.btn-show-particles"),
                lang.getFor(player, "setup.btn-show-particles-lore"), "setup-show-particles"));
        // slot 49: add current location
        inv.setItem(49, makeItem(Material.EMERALD_BLOCK, lang.getFor(player, "setup.btn-add-player-spawn"),
                lang.getFor(player, "setup.btn-add-lore"), "setup-add-spawn"));
        // slot 51: F-9 返回总览（[完成] 已统一收敛到总览 GUI，此处不再放第二个完成按钮）
        inv.setItem(51, makeItem(Material.RED_STAINED_GLASS_PANE,
                lang.getFor(player, "setup.btn-back-overview"), "setup-back-overview"));
        // slot 53: next page arrow (or placeholder)
        int maxPage = points.isEmpty() ? 0 : (points.size() - 1) / SPAWNS_PER_PAGE;
        if (page < maxPage) {
            inv.setItem(53, makeItem(Material.ARROW, lang.getFor(player, "setup.btn-next-page"), "setup-next-page"));
        } else {
            inv.setItem(53, makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", "setup-noop"));
        }
    }

    /**
     * 刷新生成点总览 GUI（F-9 枢纽，全 54 格无翻页）。
     *
     * <p>布局：两套点各一行「计数 + 状态」信息物品与子管理入口按钮（对称），
     * 底行唯一 [完成] 居中。校验与旧完成入口完全一致（两套各 ≥1）。</p>
     */
    private void refreshSpawnsOverview(Inventory inv, Player player) {
        inv.clear();
        int spawnCount = deploy(player).getSpawnPoints().size();
        int mobCount = deploy(player).getMobSpawnPoints().size();

        // 第 2 行：玩家出生点（信息 + 状态）
        inv.setItem(11, makeItem(Material.COMPASS,
                lang.getFor(player, "setup.overview-spawn-status",
                        String.valueOf(spawnCount)),
                spawnCount > 0 ? lang.getFor(player, "setup.overview-status-ok")
                        : lang.getFor(player, "setup.overview-status-missing"),
                "setup-noop"));
        // 第 2 行：怪物刷怪点（信息 + 状态）
        inv.setItem(15, makeItem(Material.SPAWNER,
                lang.getFor(player, "setup.overview-mobspawn-status",
                        String.valueOf(mobCount)),
                mobCount > 0 ? lang.getFor(player, "setup.overview-status-ok")
                        : lang.getFor(player, "setup.overview-status-missing"),
                "setup-noop"));
        // 第 3 行：两个子管理界面入口（与上方信息物品垂直对齐）
        inv.setItem(20, makeItem(Material.CHEST,
                lang.getFor(player, "setup.btn-open-gui"),
                lang.getFor(player, "setup.overview-open-gui-lore"), "setup-open-spawns-gui"));
        inv.setItem(24, makeItem(Material.CHEST,
                lang.getFor(player, "setup.btn-open-mobspawn-gui"),
                lang.getFor(player, "setup.overview-open-mobspawn-gui-lore"), "setup-open-mobspawns-gui"));
        // 底行正中：唯一 [完成]（F-9 的核心 —— 全流程只有一个完成入口）
        boolean ready = spawnCount > 0 && mobCount > 0;
        inv.setItem(49, makeItem(ready ? Material.GREEN_WOOL : Material.GRAY_WOOL,
                lang.getFor(player, "setup.btn-done"),
                ready ? lang.getFor(player, "setup.btn-done-lore")
                        : lang.getFor(player, "setup.overview-done-locked-lore"),
                "setup-overview-done"));
    }

    /**
     * 第 3 步完成收口：两套点各 ≥1 才推进到第 4 步（校验与旧双完成按钮完全一致）。
     *
     * <p>调用方：总览 GUI 的 [完成]、旧版 GUI 遗留 tag（{@code setup-spawns-done} /
     * {@code setup-mobspawns-done}）与命令 {@code /hilltop setup spawns-done}——
     * 三处自此共用同一份校验 + 推进 + 保存实现。</p>
     */
    private void tryFinishSpawnsStep(Player player, SetupSession s) {
        if (deploy(player).getSpawnPoints().isEmpty()) {
            player.sendMessage(lang.getFor(player, "setup.spawns-required"));
            return;
        }
        if (deploy(player).getMobSpawnPoints().isEmpty()) {
            player.sendMessage(lang.getFor(player, "setup.mobspawns-required"));
            return;
        }
        player.closeInventory();
        s.advance();
        autoSave(player);
        showStep(player, s);
    }

    /** 刷新怪物刷怪点管理 GUI（STORY-1.2：slot 布局与 refreshSpawnGui 完全一致，tags 加 mob- 前缀隔离） */
    private void refreshMobSpawnGui(Inventory inv, Player player, int page) {
        inv.clear();
        List<org.bukkit.Location> points = deploy(player).getMobSpawnPoints();
        // Show up to 45 entries per page in slots 0–44
        int startIdx = page * SPAWNS_PER_PAGE;
        int endIdx = Math.min(startIdx + SPAWNS_PER_PAGE, points.size());
        for (int i = startIdx; i < endIdx; i++) {
            org.bukkit.Location loc = points.get(i);
            int slot = i - startIdx;
            inv.setItem(slot, makeItem(Material.SPAWNER,
                    lang.getFor(player, "setup.mobspawn-entry",
                            String.valueOf(i + 1), fmt(loc.getX()), fmt(loc.getY()), fmt(loc.getZ())),
                    lang.getFor(player, "setup.spawn-entry-lore"),
                    "setup-mobspawn-" + i));
        }
        // slot 45: prev page arrow (or placeholder)
        if (page > 0) {
            inv.setItem(45, makeItem(Material.ARROW, lang.getFor(player, "setup.btn-prev-page"), "setup-mob-prev-page"));
        } else {
            inv.setItem(45, makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", "setup-noop"));
        }
        // slot 47: show particles
        inv.setItem(47, makeItem(Material.FIREWORK_STAR, lang.getFor(player, "setup.btn-show-particles"),
                lang.getFor(player, "setup.btn-particles-lore-mobspawn"), "setup-mob-show-particles"));
        // slot 49: add current location
        // lore 用独立的 btn-add-mobspawn-lore（锐评 dd300e1 #3）：btn-add-lore 已改成
        // 玩家出生点专属文案（讲「玩家平均分配」），刷怪点 GUI 复用它会让管理员在
        // 刷怪点加号上读到玩家的说明
        inv.setItem(49, makeItem(Material.EMERALD_BLOCK, lang.getFor(player, "setup.btn-add-mob-spawn"),
                lang.getFor(player, "setup.btn-add-mobspawn-lore"), "setup-add-mobspawn"));
        // slot 51: F-9 返回总览（[完成] 已统一收敛到总览 GUI，此处不再放第二个完成按钮）
        inv.setItem(51, makeItem(Material.RED_STAINED_GLASS_PANE,
                lang.getFor(player, "setup.btn-back-overview"), "setup-mob-back-overview"));
        // slot 53: next page arrow (or placeholder)
        int maxPage = points.isEmpty() ? 0 : (points.size() - 1) / SPAWNS_PER_PAGE;
        if (page < maxPage) {
            inv.setItem(53, makeItem(Material.ARROW, lang.getFor(player, "setup.btn-next-page"), "setup-mob-next-page"));
        } else {
            inv.setItem(53, makeItem(Material.GRAY_STAINED_GLASS_PANE, " ", "setup-noop"));
        }
    }

    // === Step 4: 节点管理（手动注册）===
    private void showStepNodes(Player player, SetupSession s) {
        // Step 4 改为直接发送说明 + 按钮，不再自动扫描
        String msg = lang.getFor(player, "setup.step4-nodes", "4", "8");
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        sendNodeButtons(player);
    }

    /** 发送节点管理按钮行 */
    private void sendNodeButtons(Player player) {
        List<Button> buttons = new ArrayList<>();
        buttons.add(new Button(lang.getFor(player, "setup.btn-add-node"), "/hilltop setup addnode"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-nodes-gui"), "/hilltop setup nodesgui"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-continue"), "/hilltop setup confirm-nodes"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-save-exit"), "/hilltop setup saveexit"));
        sendButtonLine(player, buttons);
    }

    // === Step 5: 村民管理 GUI ===

    /** 打开村民管理 GUI（54 格，参照节点管理；M-03 常驻化后无需重注册监听器） */
    private void showVillagersGui(Player player, SetupSession s) {
        Inventory inv = Bukkit.createInventory(player, 54,
                lang.getFor(player, "setup.gui-villagers-title"));

        refreshVillagersGui(inv, player, s.villagerPage);

        player.openInventory(inv);
    }

    /** 刷新村民管理 GUI */
    private void refreshVillagersGui(Inventory inv, Player player, int page) {
        inv.clear();

        List<Location> villagers = deploy(player).getVillagers();

        // 条目区域：slots 0-44
        int startIndex = page * SPAWNS_PER_PAGE;
        int endIndex = Math.min(startIndex + SPAWNS_PER_PAGE, villagers.size());

        for (int i = startIndex; i < endIndex; i++) {
            Location loc = villagers.get(i);
            int slot = i - startIndex;

            ItemStack item = new ItemStack(Material.VILLAGER_SPAWN_EGG);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                meta.displayName(Component.text(lang.getFor(player, "setup.villager-entry",
                        String.valueOf(i + 1))));
                List<Component> lore = new ArrayList<>();
                // P2-8：改走 i18n（EN 界面此前中英混杂；复用节点侧同款世界/坐标键）
                lore.add(Component.text(lang.getFor(player, "setup.node-entry-lore-world",
                        loc.getWorld() == null ? "?" : loc.getWorld().getName())));
                lore.add(Component.text(lang.getFor(player, "setup.node-entry-lore-coord",
                        String.valueOf(loc.getBlockX()), String.valueOf(loc.getBlockY()),
                        String.valueOf(loc.getBlockZ()))));
                lore.add(Component.text(""));
                lore.add(Component.text(lang.getFor(player, "setup.villager-entry-lore")));
                meta.lore(lore);
                meta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "villager-" + i);
                item.setItemMeta(meta);
            }
            inv.setItem(slot, item);
        }

        // 空列表提示
        if (villagers.isEmpty()) {
            ItemStack empty = new ItemStack(Material.BARRIER);
            ItemMeta meta = empty.getItemMeta();
            if (meta != null) {
                meta.displayName(Component.text(lang.getFor(player, "setup.villagers-empty")));
                meta.lore(List.of(Component.text(lang.getFor(player, "setup.villagers-required"))));
                empty.setItemMeta(meta);
            }
            inv.setItem(22, empty);
        }

        // 底部操作行
        if (page > 0) {
            inv.setItem(45, taggedItem(Material.ARROW, lang.getFor(player, "setup.btn-prev-page"),
                    null, "villager-prev-page"));
        }

        // slot 47: 显示粒子（F-7：黄色光柱 = 待保护村民，与生成点 GUI 布局一致）
        inv.setItem(47, taggedItem(Material.FIREWORK_STAR, lang.getFor(player, "setup.btn-show-particles"),
                lang.getFor(player, "setup.btn-particles-lore-villager"), "villager-show-particles"));

        inv.setItem(49, taggedItem(Material.VILLAGER_SPAWN_EGG,
                lang.getFor(player, "setup.btn-add-villager"),
                lang.getFor(player, "setup.btn-add-villager-lore"), "setup-add-villager-item"));

        inv.setItem(51, taggedItem(Material.LIME_WOOL,
                lang.getFor(player, "setup.btn-done"),
                lang.getFor(player, "setup.btn-done-lore"), "setup-villagers-done"));

        int maxPage = villagers.isEmpty() ? 0 : (villagers.size() - 1) / SPAWNS_PER_PAGE;
        if (page < maxPage) {
            inv.setItem(53, taggedItem(Material.ARROW, lang.getFor(player, "setup.btn-next-page"),
                    null, "villager-next-page"));
        }
    }

    /** 构造带 PDC 标签的物品（GUI 内部按钮统一走这里） */
    private ItemStack taggedItem(Material material, String name, String loreLine, String tag) {
        ItemStack item = new ItemStack(material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(Component.text(name));
            if (loreLine != null) {
                meta.lore(List.of(Component.text(loreLine)));
            }
            meta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, tag);
            item.setItemMeta(meta);
        }
        return item;
    }

    /**
     * 村民列表在聊天栏模式下操作后的反馈：
     * 若玩家正开着村民 GUI 则刷新它，否则重发聊天栏按钮行。
     */
    private void refreshVillagerGuiOrResend(Player player, SetupSession s) {
        String title = lang.getFor(player, "setup.gui-villagers-title");
        if (player.getOpenInventory().getTitle() != null
                && player.getOpenInventory().getTitle().equals(title)) {
            refreshVillagersGui(player.getOpenInventory().getTopInventory(), player, s.villagerPage);
        } else {
            sendVillagerButtons(player);
        }
    }

    // === 村民预览实体（第 5 步专用，见 VillagerPreviewManager） ===

    /**
     * 把本次部署竞技场世界内的村民预览实体同步为与已登记位置一一对应（序号 = 下标 + 1）。
     * 进入第 5 步、增删村民后调用；预览实体与开局真村民完全隔离（独立 PDC 标记 + 独立生命周期）。
     */
    private void syncVillagerPreviews(Player player) {
        AdminDeployManager d = deploy(player);
        if (d == null) return;
        World world = arenaWorld(player);
        if (world == null) return;
        plugin.getVillagerPreviewManager().syncPreviews(world, d.getVillagers(), player);
    }

    /** 清理本次部署竞技场世界内的村民预览实体（离开第 5 步 / 会话结束 / 部署完成时调用，幂等） */
    private void clearVillagerPreviews(Player player) {
        World world = arenaWorld(player);
        if (world == null) return;
        plugin.getVillagerPreviewManager().clearInWorld(world);
    }

    /** 本次会话目标竞技场世界（解析不到返回 null） */
    private World arenaWorld(Player player) {
        GameManager gm = gameManager(player);
        return gm == null ? null : gm.getGameWorld();
    }

    /** 本次会话目标竞技场的世界名（按 session.arenaId 反查定义；解析不到返回 "?"，供文案兜底） */
    private String arenaWorldName(SetupSession s) {
        if (s != null && s.arenaId != null) {
            ArenaDefinition def = plugin.getMultiArenaManager().getDefinitionManager().getArena(s.arenaId);
            if (def != null) return def.getWorldName();
        }
        return "?";
    }

    /** 打开节点管理 GUI（54格，类似生成点管理；M-03 常驻化后无需重注册监听器） */
    private void showStepNodesGui(Player player, SetupSession s) {
        Inventory inv = Bukkit.createInventory(player, 54,
                lang.getFor(player, "setup.gui-nodes-title"));

        refreshNodesGui(inv, player, s.nodePage);

        player.openInventory(inv);
    }

    /** 刷新节点管理 GUI */
    private void refreshNodesGui(Inventory inv, Player player, int page) {
        inv.clear();

        List<Location> nodeList = gameManager(player).getNodeSystem().getAllNodeLocations();

        // 条目区域：slots 0-44（45个）
        int totalPages = nodeList.isEmpty() ? 0 : (nodeList.size() - 1) / 45;
        int startIndex = page * 45;
        int endIndex = Math.min(startIndex + 45, nodeList.size());

        for (int i = startIndex; i < endIndex; i++) {
            Location loc = nodeList.get(i);
            int slot = i - startIndex;

            ItemStack item = new ItemStack(Material.BEACON);
            ItemMeta meta = item.getItemMeta();
            if (meta != null) {
                // P2-8：全部改走 i18n（EN 管理员的界面此前中英混杂）
                meta.displayName(Component.text(lang.getFor(player, "setup.node-entry", String.valueOf(i + 1))));
                List<Component> lore = new ArrayList<>();
                lore.add(Component.text(lang.getFor(player, "setup.node-entry-lore-world",
                        loc.getWorld() == null ? "?" : loc.getWorld().getName())));
                lore.add(Component.text(lang.getFor(player, "setup.node-entry-lore-coord",
                        String.valueOf(loc.getBlockX()), String.valueOf(loc.getBlockY()),
                        String.valueOf(loc.getBlockZ()))));
                lore.add(Component.text(""));
                lore.add(Component.text(lang.getFor(player, "setup.node-entry-lore-delete")));
                meta.lore(lore);

                // 使用 PDC 保存节点索引
                meta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "node-" + i);
                item.setItemMeta(meta);
            }
            inv.setItem(slot, item);
        }

        // 底部操作行：slots 45-53
        // Slot 45: 上一页
        if (page > 0) {
            ItemStack prevPage = new ItemStack(Material.ARROW);
            ItemMeta meta = prevPage.getItemMeta();
            if (meta != null) {
                meta.displayName(Component.text(lang.getFor(player, "setup.btn-prev-page")));
                meta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "node-prev-page");
                prevPage.setItemMeta(meta);
            }
            inv.setItem(45, prevPage);
        }

        // Slot 47: 显示粒子
        ItemStack showParticles = new ItemStack(Material.ENDER_EYE);
        ItemMeta particleMeta = showParticles.getItemMeta();
        if (particleMeta != null) {
            particleMeta.displayName(Component.text(lang.getFor(player, "setup.btn-show-particles")));
            List<Component> lore = new ArrayList<>();
            lore.add(Component.text(lang.getFor(player, "setup.nodes-info-lore")));
            particleMeta.lore(lore);
            particleMeta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "node-show-particles");
            showParticles.setItemMeta(particleMeta);
        }
        inv.setItem(47, showParticles);

        // Slot 49: 添加当前位置
        ItemStack addNode = new ItemStack(Material.EMERALD_BLOCK);
        ItemMeta addMeta = addNode.getItemMeta();
        if (addMeta != null) {
            addMeta.displayName(Component.text(lang.getFor(player, "setup.btn-add-node")));
            List<Component> lore = new ArrayList<>();
            lore.add(Component.text(lang.getFor(player, "setup.node-add-hint")));
            addMeta.lore(lore);
            addMeta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "setup-add-node-item");
            addNode.setItemMeta(addMeta);
        }
        inv.setItem(49, addNode);

        // Slot 51: 完成
        ItemStack done = new ItemStack(Material.LIME_WOOL);
        ItemMeta doneMeta = done.getItemMeta();
        if (doneMeta != null) {
            doneMeta.displayName(Component.text(lang.getFor(player, "setup.btn-done")));
            List<Component> lore = new ArrayList<>();
            lore.add(Component.text(lang.getFor(player, "setup.node-count",
                    String.valueOf(nodeList.size()))));
            doneMeta.lore(lore);
            doneMeta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "setup-nodes-done");
            done.setItemMeta(doneMeta);
        }
        inv.setItem(51, done);

        // Slot 53: 下一页
        if (page < totalPages) {
            ItemStack nextPage = new ItemStack(Material.ARROW);
            ItemMeta meta = nextPage.getItemMeta();
            if (meta != null) {
                meta.displayName(Component.text(lang.getFor(player, "setup.btn-next-page")));
                meta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, "node-next-page");
                nextPage.setItemMeta(meta);
            }
            inv.setItem(53, nextPage);
        }
    }

    // === Step 5: 待保护村民（聊天栏模式，可跳过） ===
    private void showStepVillagers(Player player, SetupSession s) {
        // deploy(player) 可为 null（锐评 dd300e1 #5）：goto 不做世界守卫、可由过期聊天按钮进入，
        // 会话建立后竞技场定义被删/世界被卸载时按 arenaId 反查不到 GameManager。
        // 旧的 goto 路径只发按钮、从不触 deploy()，改为同源入口后必须自兜。
        AdminDeployManager d = deploy(player);
        int villagerCount = d == null ? 0 : d.getVillagers().size();
        String msg = lang.getFor(player, "setup.step5-villagers",
                "5", String.valueOf(TOTAL_STEPS), String.valueOf(villagerCount));
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        // 进入第 5 步：同步预览实体（重连/重入时也能看到已登记村民的位置与序号）
        syncVillagerPreviews(player);
        sendVillagerButtons(player);
    }

    /**
     * 发送 Step 5 的可点击按钮行（添加村民 / 打开管理 GUI / 完成）。
     * 全部走 /hilltop setup 子命令，以便受步骤守卫保护（避免在第 6 步还能操作第 5 步）。
     */
    private void sendVillagerButtons(Player player) {
        List<Button> buttons = new ArrayList<>();
        buttons.add(new Button(lang.getFor(player, "setup.btn-add-villager"), "/hilltop setup addvillager"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-villagers-gui"), "/hilltop setup villagersgui"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-done"), "/hilltop setup villagers-done"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-save-exit"), "/hilltop setup saveexit"));
        sendButtonLine(player, buttons);
    }

    // === Step 6: Shop NPC（聊天栏模式，可跳过） ===
    private void showStepShop(Player player, SetupSession s) {
        String msg = lang.getFor(player, "setup.step5-shop", "6", String.valueOf(TOTAL_STEPS));
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        sendShopStatus(player);
        sendShopButtons(player);
    }

    /**
     * 发送 Step 6 的可点击按钮行（设置 / 预览粒子 / 清除 / 继续 / 保存并返回大厅）。
     * 商店为**强制步骤**：未设置商店位置不能完成部署；设置后停留本步可随时重设 / 清除，
     * 由 [继续] 进入第 7 步预览（preview 子命令负责校验并推进）。
     */
    private void sendShopButtons(Player player) {
        List<Button> buttons = new ArrayList<>();
        buttons.add(new Button(lang.getFor(player, "setup.btn-set-shop"), "/hilltop setup confirm-shop"));
        // F-7：商店位置预览（金色光柱；未设置时点按钮会提示「还没有设置商店位置」）
        buttons.add(new Button(lang.getFor(player, "setup.btn-show-particles"), "/hilltop setup showshopparticles"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-clear-shop"), "/hilltop setup clear-shop"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-continue"), "/hilltop setup preview"));
        buttons.add(new Button(lang.getFor(player, "setup.btn-save-exit"), "/hilltop setup saveexit"));
        sendButtonLine(player, buttons);
    }

    /** 发送 Step 6 的当前商店位置状态行（未设置时给出必填提示，清除后能立刻看到变化） */
    private void sendShopStatus(Player player) {
        Location shop = deploy(player).getShopNpcLocation();
        String value = shop == null
                ? lang.getFor(player, "setup.shop-status-unset")
                : fmt(shop.getX()) + ", " + fmt(shop.getY()) + ", " + fmt(shop.getZ());
        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(lang.getFor(player, "setup.shop-status", value)));
    }

    /** goto命令辅助：仅发送Step 6消息（不修改session） */
    private void sendStepShopMessage(Player player, SetupSession s) {
        String msg = lang.getFor(player, "setup.step5-shop", "6", String.valueOf(TOTAL_STEPS));
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        sendShopStatus(player);
        sendShopButtons(player);
    }

    // === Step 6: Config Preview (GUI) ===
    private void showStepPreview(Player player, SetupSession s) {
        Inventory inv = Bukkit.createInventory(player, 9,
                lang.getFor(player, "setup.gui-preview-title"));
        // P2-6：人数 / 通关波数改读 per-arena 值（arena2/arena3 与全局 game-settings 不同，
        // 此前预览显示全局值、实际开局按 per-arena 执行，预览与对局不符）：
        // 有 live 实例时优先实例 getter，否则从 ArenaDefinition 取
        int[] previewNumbers = previewGameNumbers(s);
        inv.setItem(0, infoItem(Material.GRASS_BLOCK, lang.getFor(player, "setup.preview-world",
                gameManager(player).getGameWorld().getName())));
        // Fix 6: use deploy(player).getCoreLocation() instead of gameManager to avoid stale/null NPE
        org.bukkit.Location core = deploy(player).getCoreLocation();
        if (core != null) {
            inv.setItem(1, infoItem(Material.BEACON, lang.getFor(player, "setup.preview-core",
                    fmt(core.getX()), fmt(core.getY()), fmt(core.getZ()))));
        } else {
            inv.setItem(1, infoItem(Material.BARRIER, lang.getFor(player, "setup.preview-core-not-set")));
        }
        inv.setItem(2, infoItem(Material.SPAWNER, lang.getFor(player, "setup.preview-spawns",
                String.valueOf(deploy(player).getSpawnPoints().size()))));
        inv.setItem(3, infoItem(Material.ZOMBIE_HEAD, lang.getFor(player, "setup.preview-mobspawns",
                String.valueOf(deploy(player).getMobSpawnPoints().size()))));
        inv.setItem(4, infoItem(Material.CRYING_OBSIDIAN, lang.getFor(player, "setup.preview-nodes",
                String.valueOf(gameManager(player).getNodeSystem().getTotalCount()))));
        inv.setItem(5, infoItem(Material.PLAYER_HEAD, lang.getFor(player, "setup.preview-players",
                String.valueOf(previewNumbers[0]), String.valueOf(previewNumbers[1]))));
        inv.setItem(6, infoItem(Material.CLOCK, lang.getFor(player, "setup.preview-waves",
                String.valueOf(previewNumbers[2]))));
        // 村民统计：预览 GUI 只有 9 格（slot 7/8 是重置/确认按钮），刷怪点占用 slot 3 后已无空位，
        // 因此村民数拼进 slot 5（人数项）的 lore 第二行，只读展示，不影响 setup-confirm 的强制校验
        ItemStack playersItem = inv.getItem(5);
        if (playersItem != null && playersItem.hasItemMeta()) {
            ItemMeta playersMeta = playersItem.getItemMeta();
            playersMeta.setLore(List.of(ChatColor.translateAlternateColorCodes('&',
                    lang.getFor(player, "setup.preview-villagers",
                            String.valueOf(deploy(player).getVillagers().size())))));
            playersItem.setItemMeta(playersMeta);
        }
        inv.setItem(7, makeItem(Material.RED_WOOL, lang.getFor(player, "setup.btn-reset"),
                lang.getFor(player, "setup.btn-reset-lore"), "setup-reset"));
        inv.setItem(8, makeItem(Material.GREEN_WOOL, lang.getFor(player, "setup.btn-confirm"),
                lang.getFor(player, "setup.btn-confirm-lore"), "setup-confirm"));
        player.openInventory(inv);
    }

    /**
     * P2-6：预览 GUI 的 [minPlayers, maxPlayers, victoryWaves]。
     *
     * <p>有 live 实例时走实例 getter（与实际对局同源）；无实例（未部署场）从会话目标竞技场的
     * {@link ArenaDefinition} 取；两者都解析不到时回退全局配置（兜底，正常不可达）。</p>
     */
    private int[] previewGameNumbers(SetupSession s) {
        String arenaId = s != null ? s.arenaId : null;
        if (arenaId != null) {
            ArenaInstance live = plugin.getMultiArenaManager().getArena(arenaId);
            if (live != null) {
                return new int[]{live.getMinPlayers(), live.getMaxPlayers(), live.getTotalWaves()};
            }
            ArenaDefinition def = plugin.getMultiArenaManager().getDefinitionManager().getArena(arenaId);
            if (def != null) {
                return new int[]{def.getMinPlayers(), def.getMaxPlayers(), def.getVictoryWaves()};
            }
        }
        var cfg = plugin.getConfigManager().getActiveConfig();
        return new int[]{cfg.getMinPlayers(), cfg.getMaxPlayers(), cfg.getVictoryWaves()};
    }

    // === Step 7: Done ===
    private void showStepDone(Player player) {
        // 收尾前先取出本次部署的目标竞技场（随后要移除会话）
        SetupSession session = sessions.get(player.getUniqueId());
        String arenaId = session != null ? session.arenaId : null;

        // P2-1：完成前最后屏障 —— 四项必填复核（preview 入口已有同样校验，但 goto 8 /
        // step=8 恢复两条旁路不经 preview；不通过则发送对应 required 提示并跳回缺项步骤）
        if (session != null && !validateCompletion(player, session)) {
            return;
        }

        // 兜底：向导中途未触发生成（如跳过又手动补配置）时，配置了商店位置则补生成。
        // P2-23：对局进行中（含结算倒计时）拒绝迁移单例 NPC（会撤走场内玩家的商店），
        // 跳过生成并提示；完成部署本身不拦截（正常流程 NPC 已在 confirm-shop 生成过）。
        // spawnNpc 返回 false（旧 NPC 在别世界且那场正在对局 / 坐标无效）同样提示。
        AdminDeployManager deploy = deploy(player);
        Location shopNpcLoc = deploy == null ? null : deploy.getShopNpcLocation();
        if (shopNpcLoc != null && isTargetArenaInGame(player)) {
            player.sendMessage(lang.getFor(player, "setup.shop-set-in-game"));
        } else if (shopNpcLoc != null) {
            // fix6 Y3-M-02：先区分「商店单例当前服务的他场在对局」——旧文案让 stop 本场，完全无效；
            // 命中时给出带正确竞技场 ID 的定向文案（spawnNpc 尚未执行、旧实体仍在原位）。
            String blockingArena = plugin.getShopManager().getNpcManager()
                    .findBlockingArenaId(shopNpcLoc);
            if (blockingArena != null) {
                player.sendMessage(lang.getFor(player, "setup.shop-blocked-other-arena", blockingArena));
            } else if (!plugin.getShopManager().getNpcManager().spawnNpc(shopNpcLoc)) {
                // 残余 false = 坐标 / 世界无效（罕见：来自损坏配置），沿用旧键
                player.sendMessage(lang.getFor(player, "setup.shop-set-in-game"));
            }
        }
        // 若玩家还开着向导 GUI（如预览后 goto 8），会话即将移除、界面点击将不再生效 —— 顺手关掉。
        // 这里的 closeInventory() 是**无条件**的：InventoryView#getTitle() 标了 @NotNull（且已废弃），
        // 旧写法 `if (getTitle() != null)` 那个守卫永远为真、等于没写，读起来却像「只关向导 GUI」。
        // 关掉玩家别的界面在此是可接受代价：本方法在部署完成的收尾路径上，玩家刚走完向导。
        player.closeInventory();
        String msg = lang.getFor(player, "setup.done");
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(msg));
        // 引导断点修复：完成横幅后必须先说清「部署完成 ≠ 已加入本场」——
        // addPlayer 的准入不关心玩家所在世界，但必须先 /hilltop join 才会登记为场内玩家，
        // 否则管理员直接 start 只会撞上「当前场内 0/N 名玩家」。arenaId 为 null 的兜底路径
        // （会话丢失）无法拼出具体 ID，改用不含占位符的降级键。
        player.sendMessage(LegacyComponentSerializer.legacySection().deserialize(
                arenaId != null
                        ? lang.getFor(player, "setup.done-next", arenaId)
                        : lang.getFor(player, "setup.done-next-fallback")));
        // 大厅出生点提醒：8 步向导只部署「竞技场」，大厅是独立的一步（向导全程不碰 lobby 段）。
        // 未配置时玩家进服会落到主世界出生点 —— 这里只提示、不阻断，部署本身照常算完成。
        sendLobbyReminderIfNeeded(player);
        // 等待区提醒：第 2 步的 [设为等待区] 是可选项，没点就走完时玩家 join 后会站在核心上等开局。
        // 同样只提示、不阻断。
        sendWaitingReminderIfNeeded(player, arenaId);
        player.sendMessage(
                LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.done-start"))
                        .clickEvent(ClickEvent.suggestCommand("/hilltop start")));
        sessions.remove(player.getUniqueId());
        // Fix 4: clear persisted step on successful completion
        plugin.getConfig().set("wizard.step." + player.getUniqueId(), null);
        // P2-2：一并清掉持久化的竞技场记录，避免残留旧场名在下次换场恢复时误触发 mismatch 提示
        plugin.getConfig().set("wizard.arena." + player.getUniqueId(), null);
        plugin.saveConfig();

        // 部署完成：启用竞技场，使其获得正式实例、可被 /hilltop start 使用
        boolean enableQueued = finishDeployment(arenaId);
        // F-3：按实际结果补启用指引 —— 自动入队成功与「未能启用（如 enabled: false）」给出不同文案，
        // 后者附可点击的 [启用竞技场] 按钮（对 auto-start-arenas=false 直接有效；enabled: false 需先改配置重启）
        if (arenaId != null) {
            if (enableQueued) {
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.enable-done-auto")));
            } else {
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.enable-done-manual")));
                sendClickableMsg(player, lang.getFor(player, "setup.btn-enable-arena", arenaId),
                        "/hilltop enable " + arenaId);
            }
        }
    }

    /**
     * 大厅出生点提醒（部署完成提示的一部分，<b>只提示不阻断</b>）。
     *
     * <p>8 步向导只覆盖竞技场侧的数据（核心 / 生成点 / 刷怪点 / 节点 / 村民 / 商店），
     * {@code arenas.yml} 的 {@code lobby} 段<b>全程不被写入</b>。服主走完 8 步后如果不另外设置大厅，
     * 就会撞上出厂模板的占位坐标（{@code 0.5 / 100.0 / 0.5}，主世界口径），玩家进服直接悬空或落到
     * 别的世界。而 {@code /hilltop lobby setspawn} 这个入口在向导里完全没有被提到过。</p>
     *
     * <p>判定口径（两条独立条件，命中任一即提醒）：</p>
     * <ol>
     *   <li>{@code lobby.world} 为空，或指向的世界当前不存在 → 大厅世界未定；</li>
     *   <li>{@code lobby.spawn} 仍是出厂占位值（{@code 0.5 / 100.0 / 0.5}）→ 出生点未自定义。</li>
     * </ol>
     *
     * <p>大厅世界与坐标都配置好时<b>完全不发消息</b>，正常流程的聊天栏输出保持原样。</p>
     */
    private void sendLobbyReminderIfNeeded(Player player) {
        ArenaManager definitions = plugin.getMultiArenaManager().getDefinitionManager();
        // 读的是 arenas.yml 的显式配置：world 为空 / 世界不存在都算「未配置」。
        // 刻意不用 getLobbyWorldName()（它会静默回退到主世界，正好掩盖了这个问题）。
        String configuredWorld = definitions.getConfiguredLobbyWorldName();
        boolean worldMissing = definitions.isConfiguredLobbyWorldMissing();
        boolean spawnDefault = definitions.isLobbySpawnFactoryDefault();
        if (!worldMissing && !spawnDefault) return;

        String reason = worldMissing
                ? (configuredWorld == null
                        ? lang.getFor(player, "setup.done-lobby-world-unset")
                        : lang.getFor(player, "setup.done-lobby-world-missing", configuredWorld))
                : lang.getFor(player, "setup.done-lobby-spawn-default");
        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(lang.getFor(player, "setup.done-lobby", reason))
                .clickEvent(ClickEvent.suggestCommand("/hilltop lobby setspawn")));
    }

    /**
     * 等待区提醒（部署完成提示的一部分，<b>只提示不阻断</b>）。
     *
     * <p>第 2 步的 [设为等待区] 是<b>可选</b>按钮：不点也能走完 8 步，此时 {@code arenas.<id>.waiting-location}
     * 不写盘，运行时 {@code ArenaDefinition} 会回退到核心 —— 玩家 {@code /hilltop join} 后会直接站在核心
     * 重生点上等开局。核心通常在村庄正中，等待期显得像「已经进场了」，所以这里给一句提醒。</p>
     *
     * <p>判定口径（命中任一即提醒）：</p>
     * <ol>
     *   <li>等待区未单独设置（内存里为 null，且定义里回退后仍为 null）；</li>
     *   <li>等待区与核心<b>是同一个点</b>（管理员把两者设在同处，等价于没单独设置）。</li>
     * </ol>
     *
     * <p><b>读内存而不是只读 registry 定义</b>：{@code ArenaInstance} 持有的定义是构造期快照，
     * 本次向导刚写入的等待区要等 {@link #finishDeployment(String)} 的 reload 才进 registry。
     * 只看定义会在「刚设完等待区」时误报。</p>
     */
    private void sendWaitingReminderIfNeeded(Player player, String arenaId) {
        AdminDeployManager d = deploy(player);
        ArenaDefinition def = arenaId != null
                ? plugin.getMultiArenaManager().getDefinitionManager().getArena(arenaId)
                : null;
        if (d == null && def == null) return;   // 目标竞技场解析不出（会话丢失等）：不额外打扰

        Location waiting = d != null ? d.getWaitingLocation() : null;
        if (waiting == null && def != null) waiting = def.getWaitingLocation();
        Location core = d != null ? d.getCoreLocation() : (def != null ? def.getCore() : null);

        // 两者都是核心（或 waiting 为 null 说明定义里也没得回退）→ 视为未单独设置
        if (waiting != null && core != null && !isSameSpot(waiting, core)) return;

        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(lang.getFor(player, "setup.done-no-waiting"))
                .clickEvent(ClickEvent.runCommand("/hilltop setup goto 2")));
    }

    /** 两个坐标是否同一个点（同世界 + 三轴坐标在浮点容差内相同；忽略朝向） */
    private static boolean isSameSpot(Location a, Location b) {
        if (a == null || b == null) return false;
        if (a.getWorld() != null && b.getWorld() != null && !a.getWorld().equals(b.getWorld())) return false;
        return Math.abs(a.getX() - b.getX()) < 1.0e-6
                && Math.abs(a.getY() - b.getY()) < 1.0e-6
                && Math.abs(a.getZ() - b.getZ()) < 1.0e-6;
    }

    /**
     * P2-1：完成前的四项必填复核（与 preview / 预览 GUI [确认保存] 的校验口径一致）。
     *
     * <p>{@code showStepDone} 是完成收尾的唯一收口，但存在两条不经 preview 校验的入口：
     * {@code goto 8} 与 step=8 的恢复路径（P2-7 放宽恢复条件后）。本方法把校验收敛进收尾本身，
     * 不通过时发送对应 required 提示、把会话跳回缺项所在步骤并重绘该步，返回 false。</p>
     *
     * @return true = 四项齐备，可继续收尾；false = 已在缺项步骤就地拦截
     */
    private boolean validateCompletion(Player player, SetupSession s) {
        AdminDeployManager d = deploy(player);
        if (d == null) return true;  // 解析不出部署管理器（世界被卸载等极端情况）不额外拦截
        int bounceTo;
        String requiredKey;
        if (d.getSpawnPoints().isEmpty()) {
            bounceTo = 3;
            requiredKey = "setup.spawns-required";
        } else if (d.getMobSpawnPoints().isEmpty()) {
            bounceTo = 3;
            requiredKey = "setup.mobspawns-required";
        } else if (isNodeSystemEmpty(player)) {
            // C1-01：节点 ≥1 也在本复核内（confirm-nodes 与 GUI 两个入口已有校验，
            // 但 goto 8 / step=8 恢复两条旁路不经过它们——0 节点开局首死即全队判负且无法复活）
            bounceTo = 4;
            requiredKey = "setup.nodes-required";
        } else if (d.getVillagers().isEmpty()) {
            bounceTo = 5;
            requiredKey = "setup.villagers-required";
        } else if (d.getShopNpcLocation() == null) {
            bounceTo = 6;
            requiredKey = "setup.shop-required";
        } else {
            return true;
        }
        player.sendMessage(lang.getFor(player, requiredKey));
        s.step = bounceTo;
        // 把弹回后的步骤同步落盘：否则 config.yml 里可能残留 step=8 的旧值（goto 8 刚写过），
        // 此刻重启会再次落到 8 再被弹回（自愈但多余）
        plugin.getConfig().set("wizard.step." + player.getUniqueId(), s.step);
        plugin.saveConfig();
        showStep(player, s);
        return false;
    }

    /**
     * 完成复核用：目标竞技场的节点系统是否为空（与 confirm-nodes / GUI 入口同一口径）。
     * 取不到 GameManager（理论极端情况）按"不额外拦截"处理，与校验主流程一致。
     */
    private boolean isNodeSystemEmpty(Player player) {
        GameManager gm = gameManager(player);
        return gm != null && gm.getNodeSystem().getTotalCount() < 1;
    }

    // === Command Handler (called from onCommand) ===
    public boolean handle(Player player, String sub) {
        SetupSession s = sessions.get(player.getUniqueId());
        // slice-06-logic-005：这条早退是「必须有进行中 session」的唯一保证 —— switch 内所有
        // `if (s == null)` 分支因此恒不成立（保留作防御，不要当成可达路径）。
        if (s == null) return false;

        // M-01：sub 现为完整余下参数串（分发层已拼接），按第一段分发、其余作为参数 ——
        // goto 是唯一双 token 子命令（goto <N>），此前数字在分发层被丢弃、此处永远拿不到
        String token = sub;
        String rest = "";
        int spaceIdx = sub.indexOf(' ');
        if (spaceIdx >= 0) {
            token = sub.substring(0, spaceIdx);
            rest = sub.substring(spaceIdx + 1).trim();
        }

        switch (token.toLowerCase(Locale.ROOT)) {
            case "confirm-world":
                // P2-1：步骤守卫（此前任意步骤可执行：聊天历史里点旧的 [确认] 就清核心并推进一步）
                if (rejectStaleStep(player, s, 1)) break;
                // M-02：世界守卫（确认世界本身也要求身处竞技场世界）
                if (blockedByWorldGuard(player, s)) break;
                // P2-4：仅当核心本就为空（未部署场）时才置空；已部署场重设向导时保留 core 到第 2 步
                // 真正重设 —— 避免只改商店的场在第 1 步就被物理删除 arenas.yml 的 core 三键
                AdminDeployManager cwDeploy = deploy(player);
                if (cwDeploy != null && cwDeploy.getCoreLocation() == null) {
                    cwDeploy.setCoreLocation(null); // ensure clean, saves world implicitly
                }
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            case "confirm-core":
                // P2-1：步骤守卫
                if (rejectStaleStep(player, s, 2)) break;
                // M-02：世界守卫（防在非竞技场世界把别世界坐标写为核心 → 开局/复活跨世界传送）
                if (blockedByWorldGuard(player, s)) break;
                // P2-10：写盘失败由随后的 autoSave 经 consumeSaveFailure 统一播报 setup.save-failed
                deploy(player).setCoreLocation(player.getLocation());
                player.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, player.getLocation().add(0, 1, 0), 15, 0.5, 0.5, 0.5, 0);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.5f);
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            case "confirm-waiting":
                // 第 2 步的可选按钮：把当前位置设为等待区（玩家 /hilltop join 后、开局前的落点）。
                //
                // **不推进步骤**使它成为一枚幂等的独立写操作（只写 arenas.<id>.waiting-location，
                // 不碰步骤指针、不碰核心），因此这里刻意不套「必须停在第 2 步」：
                // 管理员的常见路径是「点 [设为核心] 进了第 3 步 → 想起还没设等待区 → 回头点聊天历史里
                // 同一行的 [设为等待区]」。旧实现在此回「未知的部署命令。」——既说错了话（他没打错命令，
                // 点的是自己刚收到的按钮），又把唯一想做的事堵死（第 3 步没有任何入口回到等待区）。
                // 现在只要已确认世界（step >= 2）就允许补点，与 /hilltop deploy setwaiting 等价，
                // 但复用同一条写盘 + 失败播报链。
                if (!waitingSettableAt(s.step)) {
                    // 第 1 步尚未确认世界：保守拒绝，但仍然说人话 + 给可点击的跳转按钮
                    rejectStaleStep(player, s, 2);
                    break;
                }
                // M-02：世界守卫（等待区坐标同样取自 player.getLocation()，异世界坐标会被落盘成错误位置）
                if (blockedByWorldGuard(player, s)) break;
                // 对局进行中拒绝：与 /hilltop deploy setwaiting 同一保护口径 —— 等待区只影响之后
                // 加入的玩家，对局里改没有即时效果却会让管理员误以为在挪动场内玩家。此前本分支
                // 只在第 2 步可达（尚未开局），放宽到后续步骤后必须补上这道守卫。
                if (isTargetArenaInGame(player)) {
                    player.sendMessage(lang.getFor(player, "deploy.setwaiting-in-game"));
                    break;
                }
                // P2-10：写盘失败由随后的 autoSave 经 consumeSaveFailure 统一播报 setup.save-failed
                deploy(player).setWaitingLocation(player.getLocation());
                player.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, player.getLocation().add(0, 1, 0), 15, 0.5, 0.5, 0.5, 0);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.5f);
                // 刻意不 advance：等待区是可选设置，步骤的「前进」仍由各步自己的推进按钮负责
                autoSave(player);
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.waiting-set")));
                if (s.step == 2) {
                    // 仍在第 2 步：重发两个按钮，方便接着点 [设为核心]
                    sendCoreButtons(player);
                } else if (s.step < TOTAL_STEPS) {
                    // 从后续步骤补点：第 2 步的那两个按钮此刻都已过期，重发只会制造新的死按钮。
                    // 改为给一枚「继续第 N 步」的按钮（走 goto，只重绘当前步骤、不改数据），
                    // 让管理员一键回到他原本在做的那一步，继续手上有按钮可用。
                    sendButtonLine(player, Collections.singletonList(new Button(
                            lang.getFor(player, "setup.btn-resume-step", String.valueOf(s.step)),
                            recoveryCommand(s.step))));
                }
                // step == TOTAL_STEPS（第 8 步）什么都不补发：goto 8 会重跑完成收尾与启用流程，
                // 不能因为补设一次等待区就重放一遍完成横幅。正常流程里第 8 步的会话已被移除
                // （handle 早退），此处纯属防御。
                break;
            case "confirm-shop":
                // 聊天按钮入口：记录商店村民位置并立即生成（限步骤 6 使用）
                if (rejectStaleStep(player, s, 6)) break;
                // M-02：世界守卫（商店坐标同样取自 player.getLocation()）
                if (blockedByWorldGuard(player, s)) break;
                // 对局进行中拒绝（P2-23）：set 会先 despawn 旧实体再生成新实体，对局中移动
                // 会当场把场内玩家正在使用的商店撤掉、换到管理员脚下 —— 与清除入口的保护同一口径。
                // 判定读 live 实例状态（与 clear-shop 同源）；无实例 = 未开打，放行。
                if (isTargetArenaInGame(player)) {
                    player.sendMessage(lang.getFor(player, "setup.shop-set-in-game"));
                    sendShopButtons(player);
                    break;
                }
                // 只复制玩家的水平朝向（yaw），pitch 归零：村民不低头/抬头（F-4）。
                // 存盘与生成都用这份已归零的坐标，避免低头状态被写进 arenas.yml 后连重启也保留。
                Location shopNpcLocation = player.getLocation().clone();
                shopNpcLocation.setPitch(0f);
                // 先生成后存盘：spawnNpc 返回 false（旧 NPC 在别世界且那场正在对局，跨世界抽走被拒）
                // 时不写配置、整次操作原样拒绝 —— 避免「配置指向新位置、实体留在旧世界」的分叉状态
                // fix6 Y3-M-02：区分失败原因——被「他场对局」拒绝时报出正确 stop 目标场
                String blockingArena = plugin.getShopManager().getNpcManager()
                        .findBlockingArenaId(shopNpcLocation);
                if (blockingArena != null) {
                    player.sendMessage(lang.getFor(player, "setup.shop-blocked-other-arena", blockingArena));
                    sendShopButtons(player);
                    break;
                }
                if (!plugin.getShopManager().getNpcManager().spawnNpc(shopNpcLocation)) {
                    player.sendMessage(lang.getFor(player, "setup.shop-set-in-game"));
                    sendShopButtons(player);
                    break;
                }
                // P2-10：写盘失败由随后的 autoSaveSilent 经 consumeSaveFailure 统一播报
                deploy(player).setShopNpcLocation(shopNpcLocation);
                player.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, player.getLocation().add(0, 1, 0), 15, 0.5, 0.5, 0.5, 0);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1.5f);
                // 静默保存：粒子/音效已给反馈，避免 setup.saved 刷屏
                autoSaveSilent(player);
                // 刻意不 advance：停留第 6 步允许原地重设 / 清除，避免「设置完立刻跳走、想改只能 goto 6」；
                // 进入第 7 步改由 [继续]（preview 子命令）负责，其校验与本步一致
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.shop-set")));
                sendShopStatus(player);
                sendShopButtons(player);
                break;
            case "clear-shop":
                // 聊天按钮入口：清除商店位置与 NPC 实体（限步骤 6 使用；清除后留在本步）
                if (rejectStaleStep(player, s, 6)) break;
                if (deploy(player).getShopNpcLocation() == null) {
                    player.sendMessage(lang.getFor(player, "setup.shop-clear-none"));
                    sendShopButtons(player);
                    break;
                }
                // 对局进行中拒绝：商店 NPC 是插件级单例，清除会当场撤掉场内玩家正在使用的商店
                // （与管理 GUI 的清除口径一致，见 ArenaAdminService.deleteShopNpc）
                // M-05/L4-01：必须读 live 实例状态 —— GameManager 的 STARTING 是同步方法体内的
                // 瞬时帧、外部永不可观测，用它判定会让开局倒计时期间的守卫成为死代码。
                // 拒绝口径含结算倒计时（VICTORY/DEFEAT）：玩家仍在场内，清除同样会立刻撤走商店。
                ArenaInstance live = liveInstance(resolveArenaId(player));
                if (live != null && NpcManager.isGameInProgress(live.getState())) {
                    player.sendMessage(lang.getFor(player, "setup.shop-clear-in-game"));
                    sendShopButtons(player);
                    break;
                }
                // 清配置：setShopNpcLocation(null) 会同步删除 arenas.yml 的 shop-npc 键并打「已定论」标记
                deploy(player).setShopNpcLocation(null);
                // 清实体：只清「正站在目标竞技场世界」的单例实体，别处（其它竞技场/大厅）的商店保持不动
                plugin.getShopManager().getNpcManager().despawnIfInWorld(
                        gameManager(player).getGameWorld().getName());
                player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 0.8f, 1f);
                autoSaveSilent(player);
                // 不 advance：清除是「重来」的起点，留在第 6 步直接重新设置；
                // 第 7 步预览/最终确认会重新以 setup.shop-required 拦截（商店为必填项，这是预期行为）
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.shop-cleared")));
                sendShopStatus(player);
                sendShopButtons(player);
                break;
            case "showshopparticles":
                // F-7：商店位置预览（限步骤 6 使用；提示由预览方法统一发送）
                if (rejectStaleStep(player, s, 6)) break;
                deploy(player).showShopParticles(player, lang);
                // 重新发送按钮行，与生成点/刷怪点 GUI 的预览行为对齐
                sendShopButtons(player);
                break;
            case "addspawn":
                // 聊天按钮入口：添加玩家当前位置为生成点（限步骤3使用）
                if (rejectStaleStep(player, s, 3)) break;
                // M-02：世界守卫（saveexit 回大厅后聊天历史按钮仍可点，大厅坐标不得写入竞技场配置）
                if (blockedByWorldGuard(player, s)) break;
                deploy(player).addSpawnPoint(player.getLocation());
                player.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.05);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
                // 带序号的精简反馈：只报“生成点 #N 已添加”（&a 绿 = 已完成确认）
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.spawn-added",
                                String.valueOf(deploy(player).getSpawnPoints().size()))));
                // 聊天滚动后按钮不方便点：反馈之后重发按钮行（黄/青 = 可操作按钮，与绿色反馈区分）
                sendSpawnButtons(player);
                // 静默保存：不发 setup.saved 提示，避免 addspawn 高频操作时刷屏
                autoSaveSilent(player);
                break;
            case "addnode":
                // 聊天按钮入口：手动添加节点（检查脚下方块）
                if (rejectStaleStep(player, s, 4)) break;
                // M-02：世界守卫（防别世界重生锚注册进本竞技场 NodeSystem）
                if (blockedByWorldGuard(player, s)) break;
                int result = gameManager(player).getNodeSystem().addNode(player.getLocation());
                if (result == 0) {
                    int count = gameManager(player).getNodeSystem().getTotalCount();
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.node-added", String.valueOf(count))));
                    player.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.05);
                    player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
                    // 重新发送按钮行，让按钮永远在聊天栏底部
                    sendNodeButtons(player);
                } else if (result == 1) {
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.node-not-valid-block")));
                } else if (result == 2) {
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.node-already-exists")));
                }
                break;
            case "nodesgui":
                // 聊天按钮入口：打开节点管理 GUI
                // slice-06-logic-005：本段 if 恒不成立 —— handle() 入口的 `if (s == null) return false`
                // 已保证此处 s 非 null；保留为防御分支，但不要据此认为「无 session 时能临时建会话」。
                if (s == null) {
                    s = new SetupSession();
                    s.step = 4;
                    sessions.put(player.getUniqueId(), s);
                }
                if (rejectStaleStep(player, s, 4)) break;
                showStepNodesGui(player, s);
                break;
            case "confirm-nodes":
                // 聊天按钮入口：完成节点设置
                if (rejectStaleStep(player, s, 4)) break;
                // P2-3：节点 ≥1 校验 —— 0 节点的场任意玩家阵亡会立即判全队失败且无法复活
                // （复活依赖修复活跃节点，0 节点时这句指引是死路），必须拦截
                if (gameManager(player).getNodeSystem().getTotalCount() < 1) {
                    player.sendMessage(lang.getFor(player, "setup.nodes-required"));
                    sendNodeButtons(player);
                    break;
                }
                player.closeInventory();
                int nodeCount = gameManager(player).getNodeSystem().getTotalCount();
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.nodes-done", String.valueOf(nodeCount))));
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            case "rescan":
                // 已废弃：旧的扫描命令，现在引导用户使用新的手动注册方式
                player.sendMessage(lang.getFor(player, "setup.rescan-deprecated"));
                break;
            case "spawngui":
                // 聊天按钮入口：打开生成点管理 GUI（可随时重开，入口不再丢失）
                // listspawns 等部署场景也会路由到此处。
                // slice-06-logic-005：下面这段 if 恒不成立（handle() 入口已 `if (s == null) return false`），
                // 原注释「无进行中 session 时临时创建一个仅用于 GUI 的会话」与实现不符，已更正。
                if (s == null) {
                    s = new SetupSession();
                    s.step = 3;
                    sessions.put(player.getUniqueId(), s);
                }
                if (rejectStaleStep(player, s, 3)) break;
                showStepSpawnsGui(player, s);
                break;
            case "overview":
                // F-9：聊天按钮入口：打开生成点总览 GUI（第 3 步枢纽，内含唯一 [完成]）
                // slice-06-logic-005：与 spawngui 同型 —— 下面这段 if 恒不成立（handle() 入口已
                // `if (s == null) return false`），原注释的「无 session 时临时创建」不成立，已更正。
                if (s == null) {
                    s = new SetupSession();
                    s.step = 3;
                    sessions.put(player.getUniqueId(), s);
                }
                if (rejectStaleStep(player, s, 3)) break;
                showStepSpawnsOverview(player);
                break;
            case "show-particles":
                // GUI 按钮入口：显示所有生成点的粒子效果（限步骤3使用）
                if (rejectStaleStep(player, s, 3)) break;
                deploy(player).showSpawnPointParticles(player, lang);
                break;
            case "spawns-done":
                // 聊天按钮入口：完成生成点设置（F-9 起收敛到 tryFinishSpawnsStep，与总览 [完成] 同一路径；
                // README 已标注该命令仅向后兼容保留）
                if (rejectStaleStep(player, s, 3)) break;
                tryFinishSpawnsStep(player, s);
                break;
            case "addmobspawn":
                // 聊天按钮入口：添加玩家当前位置为怪物刷怪点（限步骤3使用）
                if (rejectStaleStep(player, s, 3)) break;
                // M-02：世界守卫
                if (blockedByWorldGuard(player, s)) break;
                deploy(player).addMobSpawnPoint(player.getLocation());
                player.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.05);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.mobspawn-added",
                                String.valueOf(deploy(player).getMobSpawnPoints().size()))));
                sendSpawnButtons(player);
                autoSaveSilent(player);
                break;
            case "mobspawngui":
                // 聊天按钮入口：打开怪物刷怪点管理 GUI（限步骤3使用）
                if (rejectStaleStep(player, s, 3)) break;
                showStepMobSpawnsGui(player, s);
                break;
            case "villagers-done":
                // 聊天按钮入口：完成村民设置，进入商店步骤（强制至少 1 个村民）
                if (rejectStaleStep(player, s, 5)) break;
                if (deploy(player).getVillagers().isEmpty()) {
                    player.sendMessage(lang.getFor(player, "setup.villagers-required"));
                    sendVillagerButtons(player);
                    break;
                }
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            case "addvillager":
                // 聊天按钮入口：登记当前位置为村民（限步骤 5 使用）
                if (rejectStaleStep(player, s, 5)) break;
                // M-02：世界守卫（村民生成到大厅是 L02-01 的后果之一）
                if (blockedByWorldGuard(player, s)) break;
                deploy(player).addVillager(player.getLocation());
                // 在该位置生成/刷新预览村民（编号 = 列表下标 + 1）
                syncVillagerPreviews(player);
                player.getWorld().spawnParticle(Particle.HAPPY_VILLAGER, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0);
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_YES, 1f, 1f);
                autoSaveSilent(player);
                player.sendMessage(lang.getFor(player, "setup.villager-added",
                        String.valueOf(deploy(player).getVillagers().size())));
                refreshVillagerGuiOrResend(player, s);
                break;
            case "villagersgui":
                // 打开村民管理 GUI（限步骤 5 使用）
                if (rejectStaleStep(player, s, 5)) break;
                showVillagersGui(player, s);
                break;
            case "preview":
                // 强制项校验（与预览 GUI 内的 [确认保存] 一致）
                if (deploy(player).getSpawnPoints().isEmpty()) {
                    player.sendMessage(lang.getFor(player, "setup.spawns-required"));
                    break;
                }
                if (deploy(player).getMobSpawnPoints().isEmpty()) {
                    player.sendMessage(lang.getFor(player, "setup.mobspawns-required"));
                    break;
                }
                if (deploy(player).getVillagers().isEmpty()) {
                    player.sendMessage(lang.getFor(player, "setup.villagers-required"));
                    break;
                }
                if (deploy(player).getShopNpcLocation() == null) {
                    player.sendMessage(lang.getFor(player, "setup.shop-required"));
                    break;
                }
                if (s.step != 7) {
                    s.step = 7;
                    autoSaveSilent(player);
                }
                // 进入预览 = 离开第 5 步：清掉村民预览实体（此命令直连 showStepPreview，不经 showStep）
                clearVillagerPreviews(player);
                showStepPreview(player, s);
                break;
            case "saveexit":
                // 保存进度并返回大厅（向导进度已按步骤持久化，稍后可在竞技场世界内 /hilltop setup 继续）
                // P2-5：先取目标竞技场信息（随后传送走，仍可按会话 arenaId 反查世界名）
                String exitWorld = arenaWorldName(s);
                autoSave(player);
                // 会话结束：清掉第 5 步的村民预览实体（玩家此刻还在竞技场世界，可正常解析世界）
                clearVillagerPreviews(player);
                // 无条件关闭当前界面：getTitle() 标了 @NotNull，旧守卫 `!= null` 恒真、等于没写。
                // 详见 finishDeployment 里同款注释。
                player.closeInventory();
                // 必须走「离开竞技场」流程：否则玩家人在大厅、插件仍认为他在竞技场中，
                // 后续 /hilltop join 会被 already-in-arena 拦住
                if (plugin.getMultiArenaManager().isInArena(player)) {
                    plugin.getMultiArenaManager().leaveArena(player);
                } else {
                    plugin.getMultiArenaManager().sendToLobby(player);
                }
                // P2-5：两行提示都带上目标世界名，服主无需凭记忆反推该回到哪个世界继续
                player.sendMessage(lang.getFor(player, "setup.saved-exit", exitWorld));
                // F-3：提前说明「部署走完后如何让玩家进场」，避免服主卡在最后一步不知要 enable
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.enable-hint", exitWorld)));
                break;
            case "goto":
                // M-01：数字参数来自分发层拼接的完整参数串（rest）
                if (rest.isEmpty()) {
                    player.sendMessage(lang.getFor(player, "setup.goto-usage"));
                    return true;
                }
                try {
                    int targetStep = Integer.parseInt(rest);
                    if (targetStep < 1 || targetStep > TOTAL_STEPS) {
                        player.sendMessage(lang.getFor(player, "setup.goto-invalid-step",
                                String.valueOf(TOTAL_STEPS)));
                        return true;
                    }
                    s.step = targetStep;
                    autoSaveSilent(player);
                    // 预览村民只属于第 5 步：跳进第 5 步就重建，跳到别处就清掉（goto 直连各步发送器、不经 showStep）
                    if (targetStep == 5) {
                        syncVillagerPreviews(player);
                    } else {
                        clearVillagerPreviews(player);
                    }
                    // 根据目标步骤发送相应消息。
                    // goto 必须走与 showStep 相同的入口（含说明文字），不能只发按钮 ——
                    // [跳到第 N 步]/[重新显示第 N 步] 的使用者很可能刚回来，缺少上下文
                    // 就是「只有按钮没有做法」这个报告的根源。case 1/2/6/7 本就与 showStep
                    // 同源；3/4/5 此前只发按钮行，是仅有的三处分叉。
                    switch (targetStep) {
                        case 1: sendStepWorldMessage(player, s); break;
                        case 2: sendStepCoreMessage(player, s); break;
                        case 3: showStepSpawns(player, s); break;
                        case 4: showStepNodes(player, s); break;
                        case 5: showStepVillagers(player, s); break;
                        case 6: sendStepShopMessage(player, s); break;
                        case 7: showStepPreview(player, s); break;
                        // P2-7：goto 8 此前只发提示不触发收尾（step=8 落盘但恢复守卫拒绝 →
                        // 重进从 1/8 重启）。现改为复用 showStepDone（幂等收尾 + 四项复核收口）
                        case 8: showStepDone(player); break;
                    }
                } catch (NumberFormatException e) {
                    player.sendMessage(lang.getFor(player, "setup.goto-invalid-number"));
                }
                break;
            default:
                player.sendMessage(lang.getFor(player, "setup.unknown"));
        }
        return true;
    }

    private void autoSave(Player player) {
        // 与 HilltopCommandHandler repairitem 同纪律：saveToFile() 的 false 涵盖只读闸门锁定
        // 与 IO 失败两条静默路径（见 ConfigManager#saveToFile 的 @return），丢弃它会让向导
        // 照报「已保存」，管理员重启后才发现设置没落盘。
        boolean saved = gameManager(player).getConfigManager().saveToFile();
        // Fix 4: persist current step so it survives disconnect
        SetupSession s = sessions.get(player.getUniqueId());
        if (s != null) {
            plugin.getConfig().set("wizard.step." + player.getUniqueId(), s.step);
            // P2-2：步骤与竞技场绑定持久化，恢复时用于识别「换了场」的错位
            plugin.getConfig().set("wizard.arena." + player.getUniqueId(), s.arenaId);
            plugin.saveConfig();
        }
        // P2-10：arenas.yml 写盘失败如实播报（此前全程静默、向导照报「已保存」）
        boolean arenaFailed = reportSaveFailureIfAny(player);
        // game-settings.yml / monsters-config.yml 的写盘结果同样必须消费；上面已播报过
        // arenas.yml 失败时不重复发同一条消息。
        if (!saved && !arenaFailed) {
            player.sendMessage(LegacyComponentSerializer.legacySection()
                    .deserialize(lang.getFor(player, "setup.save-failed")));
        }
        if (!saved || arenaFailed) return;
        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(lang.getFor(player, "setup.saved")));
    }

    /** 静默保存：与 autoSave 相同的持久化逻辑，但不发送 setup.saved 提示（高频操作防刷屏） */
    private void autoSaveSilent(Player player) {
        boolean saved = gameManager(player).getConfigManager().saveToFile();
        SetupSession s = sessions.get(player.getUniqueId());
        if (s != null) {
            plugin.getConfig().set("wizard.step." + player.getUniqueId(), s.step);
            plugin.getConfig().set("wizard.arena." + player.getUniqueId(), s.arenaId);
            plugin.saveConfig();
        }
        // P2-10：写盘失败必须播报（静默仅针对成功场景防刷屏）
        boolean arenaFailed = reportSaveFailureIfAny(player);
        if (!saved && !arenaFailed) {
            player.sendMessage(LegacyComponentSerializer.legacySection()
                    .deserialize(lang.getFor(player, "setup.save-failed")));
        }
    }

    /**
     * P2-10：消费 AdminDeployManager 的写盘失败标记并向管理员播报（有失败时返回 true）。
     */
    private boolean reportSaveFailureIfAny(Player player) {
        AdminDeployManager d = deploy(player);
        if (d != null && d.consumeSaveFailure()) {
            player.sendMessage(LegacyComponentSerializer.legacySection()
                    .deserialize(lang.getFor(player, "setup.save-failed")));
            return true;
        }
        return false;
    }

    // === GUI Click Handler ===
    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;

        String title = event.getView().getTitle();
        String overviewTitle = lang.getFor(player, "setup.gui-spawns-overview-title");
        String spawnsTitle = lang.getFor(player, "setup.gui-spawns-title");
        String mobSpawnsTitle = lang.getFor(player, "setup.gui-mobspawns-title");
        String nodesTitle = lang.getFor(player, "setup.gui-nodes-title");
        String villagersTitle = lang.getFor(player, "setup.gui-villagers-title");
        String previewTitle = lang.getFor(player, "setup.gui-preview-title");

        // 只处理 setup 向导的 GUI
        if (!title.equals(overviewTitle) && !title.equals(spawnsTitle) && !title.equals(mobSpawnsTitle)
                && !title.equals(nodesTitle) && !title.equals(villagersTitle) && !title.equals(previewTitle)) return;

        // 防御：向导 GUI 内一律禁止移动物品（即使 session 意外丢失）
        event.setCancelled(true);

        SetupSession s = sessions.get(player.getUniqueId());
        if (s == null) return;

        if (title.equals(overviewTitle)) {
            handleSpawnsOverviewClick(player, s, event);
        } else if (title.equals(spawnsTitle)) {
            handleSpawnGuiClick(player, s, event);
        } else if (title.equals(mobSpawnsTitle)) {
            handleMobSpawnGuiClick(player, s, event);
        } else if (title.equals(nodesTitle)) {
            handleNodesGuiClick(player, s, event);
        } else if (title.equals(villagersTitle)) {
            handleVillagersGuiClick(player, s, event);
        } else if (title.equals(previewTitle)) {
            handlePreviewGuiClick(player, s, event);
        }
    }

    /**
     * 生成点总览 GUI 点击处理（F-9 枢纽）。
     *
     * <p>子界面切换必须延迟 1 tick（点击处理器内同步 openInventory 会造成视图状态不一致）：
     * 先用 build* 重建目标界面，再 {@code runTask} 打开；返回总览时重建保证计数新鲜。</p>
     */
    private void handleSpawnsOverviewClick(Player player, SetupSession s, InventoryClickEvent event) {
        ItemStack item = event.getCurrentItem();
        if (item == null) return;
        String tag = getTag(item);
        if (tag == null) return;

        switch (tag) {
            case "setup-noop":
                break;
            case "setup-open-spawns-gui": {
                // 进入子管理：重建生成点界面后延迟打开（点击处理器内不可同步 openInventory）
                Inventory target = buildSpawnGui(player, s);
                Bukkit.getScheduler().runTask(plugin, () -> openWizardGui(player, target));
                break;
            }
            case "setup-open-mobspawns-gui": {
                Inventory target = buildMobSpawnGui(player, s);
                Bukkit.getScheduler().runTask(plugin, () -> openWizardGui(player, target));
                break;
            }
            case "setup-overview-done":
                // F-9：全流程唯一 [完成] —— 与旧双完成按钮/命令走同一收口（两套各 ≥1 才推进）
                tryFinishSpawnsStep(player, s);
                break;
            default:
                break;
        }
    }

    /** 村民管理 GUI 点击处理 */
    private void handleVillagersGuiClick(Player player, SetupSession s, InventoryClickEvent event) {
        ItemStack item = event.getCurrentItem();
        if (item == null) return;
        String tag = getTag(item);
        if (tag == null) return;

        switch (tag) {
            case "villager-prev-page":
                if (s.villagerPage > 0) {
                    s.villagerPage--;
                    refreshVillagersGui(event.getInventory(), player, s.villagerPage);
                }
                break;
            case "villager-next-page": {
                int maxPage = deploy(player).getVillagers().isEmpty() ? 0
                        : (deploy(player).getVillagers().size() - 1) / SPAWNS_PER_PAGE;
                if (s.villagerPage < maxPage) {
                    s.villagerPage++;
                    refreshVillagersGui(event.getInventory(), player, s.villagerPage);
                }
                break;
            }
            case "villager-show-particles":
                // F-7：村民预览（黄色光柱；空列表提示由预览方法内部统一发送）
                player.closeInventory();
                deploy(player).showVillagerParticles(player, lang);
                refreshVillagerGuiOrResend(player, s);
                break;
            case "setup-add-villager-item":
                // GUI 内添加：音效 + 粒子 + 刷新（M-02：世界守卫兜底，防止开着 GUI 被传送后误点）
                if (blockedByWorldGuard(player, s)) break;
                deploy(player).addVillager(player.getLocation());
                syncVillagerPreviews(player);
                player.getWorld().spawnParticle(Particle.HAPPY_VILLAGER,
                        player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0);
                player.playSound(player.getLocation(), Sound.ENTITY_VILLAGER_YES, 1f, 1f);
                refreshVillagersGui(event.getInventory(), player, s.villagerPage);
                autoSaveSilent(player);
                break;
            case "setup-villagers-done":
                if (deploy(player).getVillagers().isEmpty()) {
                    player.sendMessage(lang.getFor(player, "setup.villagers-required"));
                    break;
                }
                player.closeInventory();
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            default:
                // villager-<index>：点击删除
                if (tag.startsWith("villager-")) {
                    try {
                        int index = Integer.parseInt(tag.substring("villager-".length()));
                        if (deploy(player).removeVillager(index)) {
                            player.playSound(player.getLocation(), Sound.ENTITY_ITEM_BREAK, 0.8f, 1f);
                            // P2-9：仅当删除后当前页超界才回退（对齐生成点 GUI 的做法，:1477-1479），
                            // 不再无条件强制跳回第 1 页
                            int totalAfter = deploy(player).getVillagers().size();
                            int maxPageAfter = totalAfter == 0 ? 0 : (totalAfter - 1) / SPAWNS_PER_PAGE;
                            if (s.villagerPage > maxPageAfter) s.villagerPage = maxPageAfter;
                            // P2-9：补一条聊天反馈（生成点/刷怪点删除均有，村民此前只有音效）
                            player.sendMessage(LegacyComponentSerializer.legacySection()
                                    .deserialize(lang.getFor(player, "setup.villager-removed",
                                            String.valueOf(index + 1))));
                            // 删除该村民后同步预览：移除对应实体，后续村民序号整体前移
                            syncVillagerPreviews(player);
                            refreshVillagersGui(event.getInventory(), player, s.villagerPage);
                            autoSaveSilent(player);
                        }
                    } catch (NumberFormatException ignored) {
                        // slice-06-eh-005：标签由本插件生成（refreshVillagersGui 的 "villager-"+i），
                        // 正常路径不可达；真发生时说明 tag 格式已漂移，与 :1659 goto 同族一样要出声，
                        // 否则这第一信号被静默吞掉。
                        plugin.getLogger().warning("SetupWizard: non-numeric villager tag index \""
                                + tag + "\" from " + player.getName() + "; ignoring this click");
                        player.sendMessage(lang.getFor(player, "setup.goto-invalid-number"));
                    }
                }
                break;
        }
    }

    private void handleSpawnGuiClick(Player player, SetupSession s, InventoryClickEvent event) {
        ItemStack item = event.getCurrentItem();
        if (item == null) return;
        String tag = getTag(item);
        if (tag == null) return;

        switch (tag) {
            case "setup-noop":
                break;
            case "setup-prev-page":
                if (s.spawnPage > 0) {
                    s.spawnPage--;
                    refreshSpawnGui(event.getInventory(), player, s.spawnPage);
                }
                break;
            case "setup-next-page":
                int maxPage = deploy(player).getSpawnPoints().isEmpty() ? 0
                        : (deploy(player).getSpawnPoints().size() - 1) / SPAWNS_PER_PAGE;
                if (s.spawnPage < maxPage) {
                    s.spawnPage++;
                    refreshSpawnGui(event.getInventory(), player, s.spawnPage);
                }
                break;
            case "setup-add-spawn":
                // GUI 内添加：音效+粒子+刷新+重发按钮行（让按钮永远在聊天栏底部，方便关闭GUI后继续添加）
                // M-02：世界守卫兜底（防止开着 GUI 被传送后误点，坐标写入错误世界）
                if (blockedByWorldGuard(player, s)) break;
                deploy(player).addSpawnPoint(player.getLocation());
                player.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.05);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
                refreshSpawnGui(event.getInventory(), player, s.spawnPage);
                autoSaveSilent(player);
                // 重新发送按钮行，让管理员关闭GUI走到下一个点时能快速添加
                sendSpawnButtons(player);
                break;
            case "setup-show-particles":
                player.closeInventory();
                // 提示（含空列表提示）由预览方法统一发送，修复「无点位也报已启动」的双重提示
                deploy(player).showSpawnPointParticles(player, lang);
                // 重新发送按钮行，方便管理员关闭GUI后继续操作
                sendSpawnButtons(player);
                break;
            case "setup-spawns-done":
                // 旧版 GUI 遗留 tag（极少数场景：/reload 时玩家还开着旧版界面）——行为保持不变
                // （校验后完成第 3 步），新流程统一从总览 [完成] 收口
                tryFinishSpawnsStep(player, s);
                break;
            case "setup-back-overview": {
                // F-9：返回生成点总览（子管理界面已不再自带完成按钮）
                Inventory target = buildSpawnsOverview(player);
                Bukkit.getScheduler().runTask(plugin, () -> openWizardGui(player, target));
                break;
            }
            default:
                if (tag.startsWith("setup-spawn-")) {
                    int idx = Integer.parseInt(tag.substring("setup-spawn-".length()));
                    // S02-F3：此前丢弃返回值 → 写盘失败也照报「已移除」。与村民分支（:1860）对齐：
                    // 只有真的删掉才播「已移除」+ 复位页码 + 刷新 + 自动保存；
                    // 失败时给出一条如实的失败提示（setup.save-failed 的文案已覆盖「内存改过但没落盘」）。
                    if (!deploy(player).removeSpawnPoint(idx)) {
                        player.sendMessage(LegacyComponentSerializer.legacySection()
                                .deserialize(lang.getFor(player, "setup.save-failed")));
                        break;
                    }
                    // If removing caused current page to become empty, go back one page
                    int totalAfter = deploy(player).getSpawnPoints().size();
                    int maxPageAfter = totalAfter == 0 ? 0 : (totalAfter - 1) / SPAWNS_PER_PAGE;
                    if (s.spawnPage > maxPageAfter) s.spawnPage = maxPageAfter;
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.spawn-removed", String.valueOf(idx + 1))));
                    refreshSpawnGui(event.getInventory(), player, s.spawnPage);
                    autoSave(player);
                    sendSpawnButtons(player);
                }
        }
    }

    /**
     * Mob spawn GUI click handler (STORY-1.2: mirrors handleSpawnGuiClick, tags use mob- prefix).
     */
    private void handleMobSpawnGuiClick(Player player, SetupSession s, InventoryClickEvent event) {
        ItemStack item = event.getCurrentItem();
        if (item == null) return;
        String tag = getTag(item);
        if (tag == null) return;

        switch (tag) {
            case "setup-noop":
                break;
            case "setup-mob-prev-page":
                if (s.mobSpawnPage > 0) {
                    s.mobSpawnPage--;
                    refreshMobSpawnGui(event.getInventory(), player, s.mobSpawnPage);
                }
                break;
            case "setup-mob-next-page":
                int maxPage = deploy(player).getMobSpawnPoints().isEmpty() ? 0
                        : (deploy(player).getMobSpawnPoints().size() - 1) / SPAWNS_PER_PAGE;
                if (s.mobSpawnPage < maxPage) {
                    s.mobSpawnPage++;
                    refreshMobSpawnGui(event.getInventory(), player, s.mobSpawnPage);
                }
                break;
            case "setup-add-mobspawn":
                // M-02：世界守卫兜底（防止开着 GUI 被传送后误点）
                if (blockedByWorldGuard(player, s)) break;
                deploy(player).addMobSpawnPoint(player.getLocation());
                player.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.05);
                player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
                refreshMobSpawnGui(event.getInventory(), player, s.mobSpawnPage);
                autoSaveSilent(player);
                sendSpawnButtons(player);
                break;
            case "setup-mob-show-particles":
                player.closeInventory();
                // F-1 修复：原先误调 showSpawnPointParticles（发到玩家出生点）；
                // 现在走刷怪点专用方法（数据源 mob-spawn-points，空列表有独立提示）
                deploy(player).showMobSpawnPointParticles(player, lang);
                sendSpawnButtons(player);
                break;
            case "setup-mobspawns-done":
                // 旧版 GUI 遗留 tag（极少数场景：/reload 时玩家还开着旧版界面）——行为保持不变
                // （校验后完成第 3 步），新流程统一从总览 [完成] 收口
                tryFinishSpawnsStep(player, s);
                break;
            case "setup-mob-back-overview": {
                // F-9：返回生成点总览（子管理界面已不再自带完成按钮）
                Inventory target = buildSpawnsOverview(player);
                Bukkit.getScheduler().runTask(plugin, () -> openWizardGui(player, target));
                break;
            }
            default:
                if (tag.startsWith("setup-mobspawn-")) {
                    int idx = Integer.parseInt(tag.substring("setup-mobspawn-".length()));
                    // S02-F3：与上面 setup-spawn- 分支同口径 —— 写盘失败不得播「已移除」
                    if (!deploy(player).removeMobSpawnPoint(idx)) {
                        player.sendMessage(LegacyComponentSerializer.legacySection()
                                .deserialize(lang.getFor(player, "setup.save-failed")));
                        break;
                    }
                    int totalAfter = deploy(player).getMobSpawnPoints().size();
                    int maxPageAfter = totalAfter == 0 ? 0 : (totalAfter - 1) / SPAWNS_PER_PAGE;
                    if (s.mobSpawnPage > maxPageAfter) s.mobSpawnPage = maxPageAfter;
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.mobspawn-removed", String.valueOf(idx + 1))));
                    refreshMobSpawnGui(event.getInventory(), player, s.mobSpawnPage);
                    autoSave(player);
                    sendSpawnButtons(player);
                }
        }
    }

    private void handleNodesGuiClick(Player player, SetupSession s, InventoryClickEvent event) {
        ItemStack item = event.getCurrentItem();
        if (item == null) return;
        String tag = getTag(item);
        if (tag == null) return;

        switch (tag) {
            case "setup-noop":
                break;
            case "setup-add-node-item":
                // GUI 内添加节点：检查脚下方块并注册（M-02：世界守卫兜底，防止开着 GUI 被传送后误点）
                if (blockedByWorldGuard(player, s)) break;
                int addResult = gameManager(player).getNodeSystem().addNode(player.getLocation());
                if (addResult == 0) {
                    player.getWorld().spawnParticle(Particle.ELECTRIC_SPARK, player.getLocation().add(0, 1, 0), 10, 0.3, 0.3, 0.3, 0.05);
                    player.playSound(player.getLocation(), Sound.BLOCK_NOTE_BLOCK_PLING, 1f, 1f);
                    refreshNodesGui(event.getInventory(), player, s.nodePage);
                    autoSaveSilent(player);
                    // 重新发送按钮行
                    sendNodeButtons(player);
                } else if (addResult == 1) {
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.node-not-valid-block")));
                } else if (addResult == 2) {
                    player.sendMessage(LegacyComponentSerializer.legacySection()
                            .deserialize(lang.getFor(player, "setup.node-already-exists")));
                }
                break;
            case "node-show-particles":
                player.closeInventory();
                // 显示节点粒子（空列表提示由预览方法内部统一发送，不再外层补发「已启动」）
                List<Location> nodeLocations = gameManager(player).getNodeSystem().getAllNodeLocations();
                deploy(player).showNodeParticles(player, nodeLocations, lang);
                // 重新发送按钮行，与生成点/刷怪点 GUI 的预览行为对齐
                sendNodeButtons(player);
                break;
            case "setup-nodes-done":
                // P2-3：与 confirm-nodes 同口径的节点 ≥1 校验（0 节点场阵亡即全队判负且无法复活）
                if (gameManager(player).getNodeSystem().getTotalCount() < 1) {
                    player.sendMessage(lang.getFor(player, "setup.nodes-required"));
                    sendNodeButtons(player);
                    break;
                }
                player.closeInventory();
                int nodeCount = gameManager(player).getNodeSystem().getTotalCount();
                player.sendMessage(LegacyComponentSerializer.legacySection()
                        .deserialize(lang.getFor(player, "setup.nodes-done", String.valueOf(nodeCount))));
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            case "node-prev-page":
                if (s.nodePage > 0) {
                    s.nodePage--;
                    refreshNodesGui(event.getInventory(), player, s.nodePage);
                }
                break;
            case "node-next-page":
                List<Location> allNodes = gameManager(player).getNodeSystem().getAllNodeLocations();
                int maxNodePage = allNodes.isEmpty() ? 0 : (allNodes.size() - 1) / 45;
                if (s.nodePage < maxNodePage) {
                    s.nodePage++;
                    refreshNodesGui(event.getInventory(), player, s.nodePage);
                }
                break;
            default:
                if (tag.startsWith("node-")) {
                    // 删除节点（格式: node-0, node-1, ...）
                    // 需要排除 node-show-particles 和 node-prev-page/node-next-page
                    if (!tag.equals("node-show-particles") && !tag.equals("node-prev-page") && !tag.equals("node-next-page")) {
                        try {
                            int nodeIdx = Integer.parseInt(tag.substring("node-".length()));
                            List<Location> nodeList = gameManager(player).getNodeSystem().getAllNodeLocations();
                            if (nodeIdx >= 0 && nodeIdx < nodeList.size()) {
                                Location toRemove = nodeList.get(nodeIdx);
                                gameManager(player).getNodeSystem().removeNode(toRemove);
                                player.sendMessage(LegacyComponentSerializer.legacySection()
                                        .deserialize(lang.getFor(player, "setup.node-deleted", String.valueOf(nodeIdx + 1))));
                                // 如果删除后当前页为空，返回上一页
                                int totalAfterNode = nodeList.size() - 1;
                                int maxNodePageAfter = totalAfterNode == 0 ? 0 : (totalAfterNode - 1) / 45;
                                if (s.nodePage > maxNodePageAfter) s.nodePage = maxNodePageAfter;
                                refreshNodesGui(event.getInventory(), player, s.nodePage);
                                autoSave(player);
                                // 重新发送按钮行，方便用户修改位置后继续添加
                                sendNodeButtons(player);
                            }
                        } catch (NumberFormatException ignored) {
                            // slice-06-eh-005：同村民分支，标签由 refreshNodesGui 的 "node-"+i 生成，
                            // 正常路径不可达；真发生时是 tag 格式漂移的第一信号，必须留痕并告知玩家。
                            plugin.getLogger().warning("SetupWizard: non-numeric node tag index \""
                                    + tag + "\" from " + player.getName() + "; ignoring this click");
                            player.sendMessage(lang.getFor(player, "setup.goto-invalid-number"));
                        }
                    }
                }
        }
    }

    private void handlePreviewGuiClick(Player player, SetupSession s, InventoryClickEvent event) {
        ItemStack item = event.getCurrentItem();
        if (item == null) return;
        String tag = getTag(item);
        if (tag == null) return;

        switch (tag) {
            case "setup-confirm":
                // 强制项校验：生成点 / 村民 / 商店都是必须的
                if (deploy(player).getSpawnPoints().isEmpty()) {
                    player.closeInventory();
                    player.sendMessage(lang.getFor(player, "setup.spawns-required"));
                    s.step = 3;
                    showStep(player, s);
                    break;
                }
                // STORY-1.2：怪物刷怪点同样强制（新部署的场必须两套都配）
                if (deploy(player).getMobSpawnPoints().isEmpty()) {
                    player.closeInventory();
                    player.sendMessage(lang.getFor(player, "setup.mobspawns-required"));
                    s.step = 3;
                    showStep(player, s);
                    break;
                }
                if (deploy(player).getVillagers().isEmpty()) {
                    player.closeInventory();
                    player.sendMessage(lang.getFor(player, "setup.villagers-required"));
                    s.step = 5;
                    showStep(player, s);
                    break;
                }
                if (deploy(player).getShopNpcLocation() == null) {
                    player.closeInventory();
                    player.sendMessage(lang.getFor(player, "setup.shop-required"));
                    s.step = 6;
                    showStep(player, s);
                    break;
                }
                player.closeInventory();
                s.advance();
                autoSave(player);
                showStep(player, s);
                break;
            case "setup-reset":
                player.closeInventory();
                s.step = 1;
                showStep(player, s);
                break;
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player quitting = event.getPlayer();
        // M-03 常驻化后本事件对所有玩家触发：必须先判会话，只有离开的玩家确实有部署会话时
        // 才清理预览 —— 否则任意玩家在竞技场世界退出都会波及另一名管理员进行中的第 5 步预览
        SetupSession s = sessions.get(quitting.getUniqueId());
        if (s != null) {
            // 会话结束：清掉该玩家第 5 步留下的村民预览实体。必须在移除 session 之前清理，
            // 否则按会话 arenaId 解析目标世界会退化成按「所在世界」解析（离服瞬间仍可用，但越早越稳）。
            clearVillagerPreviews(quitting);
        }
        sessions.remove(quitting.getUniqueId());
    }

    // M-03 注：原 onSetupInventoryClose（ESC 关闭界面时 unregisterAll）已删除 —— 监听器常驻化后
    // 无需注销；该方法的唯一作用就是 unregister，且会连带注销其它管理员正开界面的监听（互踢根因）。
    // 关闭界面不清除 session，玩家可重新打开任意入口继续喵。

    public boolean hasSession(Player player) {
        return sessions.containsKey(player.getUniqueId());
    }

    // === Helpers ===
    private ItemStack makeItem(Material mat, String name, String tag) {
        return makeItem(mat, name, null, tag);
    }

    /** 创建 GUI 物品：displayName + 可选 lore 说明 + PDC 内部 tag（tag 不显示给玩家） */
    private ItemStack makeItem(Material mat, String name, String lore, String tag) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', name));
        if (lore != null) {
            meta.setLore(Collections.singletonList(ChatColor.translateAlternateColorCodes('&', lore)));
        }
        if (tag != null) {
            meta.getPersistentDataContainer().set(TAG_KEY, PersistentDataType.STRING, tag);
        }
        item.setItemMeta(meta);
        return item;
    }

    private ItemStack infoItem(Material mat, String name) {
        ItemStack item = new ItemStack(mat);
        ItemMeta meta = item.getItemMeta();
        meta.setDisplayName(ChatColor.translateAlternateColorCodes('&', name));
        item.setItemMeta(meta);
        return item;
    }

    private String getTag(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(TAG_KEY, PersistentDataType.STRING);
    }

    private void sendClickableMsg(Player player, String msg, String command) {
        player.sendMessage(LegacyComponentSerializer.legacySection()
                .deserialize(msg)
                .clickEvent(ClickEvent.runCommand(command)));
    }

    /**
     * 发送一行多个可点击按钮：每个按钮独立 ClickEvent.runCommand，段之间用空格分隔。
     * 点击立即执行命令（与 confirm 按钮模式一致），适合聊天栏操作入口。
     */
    private void sendButtonLine(Player player, List<Button> buttons) {
        Component line = Component.empty();
        for (int i = 0; i < buttons.size(); i++) {
            Button b = buttons.get(i);
            line = line.append(LegacyComponentSerializer.legacySection()
                    .deserialize(b.label)
                    .clickEvent(ClickEvent.runCommand(b.command)));
            if (i < buttons.size() - 1) {
                line = line.append(Component.text(" "));
            }
        }
        player.sendMessage(line);
    }

    /** 可点击按钮数据：显示文本 + 点击执行的命令 */
    private record Button(String label, String command) {
    }

    private String fmt(double d) { return String.format("%.1f", d); }

    public static class SetupSession {
        int step = 1;
        /** 本次部署的目标竞技场 ID（按玩家所在世界解析，见 {@link SetupWizard#start(Player)}） */
        String arenaId;
        int spawnPage = 0;     // Fix 3: current page in spawn point GUI
        int mobSpawnPage = 0;  // STORY-1.2: current page in mob spawn GUI
        int nodePage = 0;      // 节点管理 GUI 当前页码
        int villagerPage = 0;  // 村民管理 GUI 当前页码
        void advance() { step++; }
    }

    /* ========== 测试接缝 ========== */

    /**
     * 包可见的会话注入点，只供同包测试使用。
     *
     * <p><b>为什么需要它</b>：{@link SetupSession} 虽为 public static，但字段与方法全是包可见，
     * 而 sessions 是私有表。测试若只能调 start(player) 建会话，就必须依赖「玩家站在哪个世界、
     * arena1 是否已启用、config.yml 里有没有残留 step 指针」这一整串环境条件，
     * 任何一环变化都会让测试变成环境测试而不是行为测试。</p>
     *
     * <p><b>它不是生产路径</b>：{@link #handle(Player, String)} 是本类唯一的生产入口，
     * 本方法只写会话表，不发送任何消息、不落盘、不推进步骤。测试拿到会话之后再调
     * handle(player, "confirm-core") 走的仍然是与游戏内点击完全相同的代码路径。</p>
     *
     * @param player  目标玩家
     * @param step    初始步骤（1..TOTAL_STEPS）
     * @param arenaId 目标竞技场 ID，可为 null
     * @return 注入的会话，便于测试继续读取 step 断言实际推进结果
     */
    SetupSession injectSessionForTest(Player player, int step, String arenaId) {
        SetupSession session = new SetupSession();
        session.step = step;
        session.arenaId = arenaId;
        sessions.put(player.getUniqueId(), session);
        return session;
    }
}
