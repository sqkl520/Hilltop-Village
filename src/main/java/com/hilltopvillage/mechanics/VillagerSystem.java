package com.hilltopvillage.mechanics;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.config.ConfigManager;
import com.hilltopvillage.core.GameManager;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.world.EntitiesLoadEvent;
import org.bukkit.persistence.PersistentDataType;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.logging.Level;

/**
 * 待保护村民系统。
 *
 * <p>设计对应「村民全部阵亡 = 游戏失败」：管理员在部署向导中手动放置村民，
 * 数量取决于管理员放了多少个；村民血量在 {@code /hilltop config} 中配置。</p>
 *
 * <p>村民会被怪物自然攻击（原版僵尸本就以村民为目标）；<b>只有怪物的直接攻击能伤害村民</b>——
 * 玩家攻击与一切环境伤害（活埋 / 摔落 / 岩浆 / 溺水 / 爆炸 / 雷击 / 火 / 仙人掌等）全部被取消，
 * 且村民以 {@code setAI(false)} 锁定在部署位置，杜绝被玩家推入岩浆或坑洞。</p>
 *
 * <p><b>账本按 UUID 记账（M3 / M4 / M19 的同一处根因）：</b>本类曾用
 * {@code List<Villager>} + {@code contains} 记账、用 {@code isValid()} 当存活判据。两者在区块
 * 卸载/重载面前同时崩塌 —— 重载后 {@code CraftVillager} 是新对象，而
 * {@code CraftEntity.equals} 比较底层 NMS 实体引用，于是账本认不出自己的村民（伤害白名单失效、
 * 阵亡不记账），而 {@code isValid()} 在区块未加载时恒为 false（存活数偏低，甚至在村民都还活着时
 * 直接判负）。现账本只存 UUID（跨重载稳定），存活数只读账本，且<b>只在真实
 * {@link EntityDeathEvent} 上递减</b>：实体暂时取不到 = 「未知」，一律推定存活。</p>
 *
 * <p><b>事件注册方式：</b>本类<b>不再</b>实现 {@link Listener}，也不再由
 * {@code ArenaInstance} 逐个注册。村民事件统一由 {@link GlobalListener} 在
 * {@code HilltopVillagePlugin#onEnable()} 中<b>全局注册一次</b>，再按事件实体所在世界
 * 路由到对应竞技场的本实例处理。这样反复启用/禁用竞技场不会累积残留监听器
 * （每个残留监听器都会强引用其 GameManager → World，造成真实内存泄漏）。</p>
 */
public class VillagerSystem {

    /**
     * 村民标记 PDC 键名（{@code hilltopvillage:village-villager} 的键部分）。
     *
     * <p>字符串常量化后，静态方法可不依赖插件实例构造 {@link NamespacedKey}，
     * 供烈焰蛋 / 重锤 / 甲虫自爆三处 AOE 共用同一判定。</p>
     */
    public static final String VILLAGE_VILLAGER_KEY = "village-villager";

    /**
     * {@link #VILLAGE_VILLAGER_KEY} 对应的 {@link NamespacedKey} 惰性静态缓存（P2-21）。
     *
     * <p>本类为静态方法，拿不到实例字段，故用 volatile 静态缓存（同 {@code WaveManager.airdropKey}
     * 的"构造期缓存"思路，只是收归静态）。NamespacedKey 构造每次都做 String 处理 +
     * 校验，而 {@link #isVillageVillager(Entity)} 位于三处 AOE 判定的半热路径上。</p>
     */
    private static volatile NamespacedKey villageVillagerKey;

    /**
     * 获取（并首次构造）待保护村民的 PDC 键。
     */
    private static NamespacedKey villageVillagerKey(HilltopVillagePlugin plugin) {
        NamespacedKey key = villageVillagerKey;
        if (key == null) {
            key = new NamespacedKey(plugin, VILLAGE_VILLAGER_KEY);
            villageVillagerKey = key;
        }
        return key;
    }

    /**
     * 判断实体是否为本插件生成的待保护村民（供三处 AOE 豁免共用）。
     *
     * @param entity 待判定实体（null 安全）
     * @return PDC 含 {@code hilltopvillage:village-villager} 标记时返回 true
     */
    public static boolean isVillageVillager(Entity entity) {
        if (entity == null) return false;
        HilltopVillagePlugin plugin = HilltopVillagePlugin.getPlugin(HilltopVillagePlugin.class);
        if (plugin == null) return false;
        return entity.getPersistentDataContainer().has(
                villageVillagerKey(plugin), PersistentDataType.BYTE);
    }

    private final HilltopVillagePlugin plugin;
    private final GameManager gameManager;
    private final NamespacedKey villagerKey;

    /**
     * 村民账本：<b>key 是 UUID</b>，value 是部署坐标（取回实体用的线索，不参与任何存活判定）。
     *
     * <p><b>为什么不能按实体对象记账（M3）</b>：区块卸载再加载后 {@code CraftVillager} 是新对象，
     * {@code contains} 直接 miss —— {@link #handleVillagerDamage} 不再取消伤害（村民连玩家的剑与
     * 自然伤害都吃），{@link #handleVillagerDeath} 直接 return（死亡不记账 → 全灭判负永不触发）。
     * UUID 跨重载稳定，是唯一可靠的记账键。</p>
     *
     * <p><b>为什么还要存坐标（M19）</b>：{@code Bukkit.getEntity(uuid)} 只认已加载区块里的实体，
     * 而村民的部署坐标通常在玩家视距之外。清理时若不先按坐标 {@code getChunkAt} 重载，
     * 就又回到「取不到 → 跳过 remove → 引用丢失 → 下一局同坐标再生成一只」的老洞。
     * 坐标只是「把这具实体找回来」的线索；存活数一律只读本 map 的大小。</p>
     *
     * <p>并发：事件与 {@code ArenaInstance} 的重置流程都在主线程，但 {@code getAliveCount()}
     * 会被侧边栏 / tab 的定时任务读取，故仍用并发容器而不是 HashMap（沿用本项目
     * {@code ConcurrentHashMap} 管玩家数据/Mob 追踪的既有做法）。</p>
     */
    private final Map<UUID, Location> villagers = new ConcurrentHashMap<>();

    /**
     * {@code UUID → 实体} 的解析器。生产环境就是 {@link Bukkit#getEntity(UUID)}。
     *
     * <p>抽成字段纯粹为了可测：MockBukkit 的 {@code ServerMock#getEntity} 只认它自己 spawn 出来的
     * 实体，而本类的单元测试必须用 mock 村民（真 {@code VillagerMock} 在 4.45.0 上走到
     * {@code setRemoveWhenFarAway} 就抛 {@code UnimplementedOperationException}）。
     * 没有这个注入口，「按 UUID 找回实体」这条路径在单测里根本跑不起来 ——
     * 而它正是 M19 修复的核心。</p>
     */
    private final Function<UUID, Entity> entityLookup;

    /**
     * 本局部署的村民总数（分母真源，不随阵亡递减）。
     *
     * <p>{@link #getAliveCount()} 与 {@link #getTotalCount()} 若同读账本，
     * 分母会跟着 {@link #handleVillagerDeath} 的递减一起缩小
     * （部署 3 只、死 1 只后显示 {@code 2/2} 而非 {@code 2/3}），玩家无从判断总共要守几只。
     * 故在 {@link #spawnAll()} 填充账本后固化一份总数，仅在重新生成 / 清理时刷新。</p>
     */
    private volatile int deployedTotal;

    public VillagerSystem(HilltopVillagePlugin plugin, GameManager gameManager) {
        this(plugin, gameManager, Bukkit::getEntity);
    }

    /**
     * 带实体解析器的构造器（包内可见，仅供测试替换 {@link Bukkit#getEntity}）。
     *
     * <p>生产代码只应走 {@link #VillagerSystem(HilltopVillagePlugin, GameManager)}；
     * 这里用重载而不是给主构造器加默认参数，是为了让「正常路径」在调用处看不出来有注入口。</p>
     */
    VillagerSystem(HilltopVillagePlugin plugin, GameManager gameManager, Function<UUID, Entity> entityLookup) {
        this.plugin = plugin;
        this.gameManager = gameManager;
        this.villagerKey = new NamespacedKey(plugin, VILLAGE_VILLAGER_KEY);
        this.entityLookup = entityLookup;
    }

    /* ========== 生成 / 清理 ========== */

    /**
     * 按部署配置生成所有村民（游戏开始时调用）。
     *
     * <p>幂等：本方法自带「先清干净再生成」，调用方不需要预先清理（旧实现要求调用方先跑
     * {@link #cleanupOrphans()}，漏调一次就会在场上多出一批村民）。</p>
     */
    public void spawnAll() {
        List<Location> positions = gameManager.getAdminDeployManager().getVillagers();

        // M19 第一半：按部署坐标预载区块，且必须在任何扫描之前。
        // 未加载区块里的同标记残留对 world#getEntities() 不可见 —— 清理会漏掉它们，
        // 于是「清理过一次」和「真的没有残留」在旧实现里是两件事。预载之后，
        // 接下来两步看到的就是全量。坐标集合有界（部署村民数量级 1~10）、仅开局一次，
        // 与 ArenaInstance 对刷怪点 / 出生点的预载同模式。
        for (Location location : positions) {
            preloadChunk(location);
        }

        // 先按 UUID 清掉账本内的（此刻区块已加载，能真正 remove 而不是丢引用）
        clearAll();
        // 再清掉账本之外的同标记残留：上一局崩溃 / 强杀后留在未加载区块里、
        // 直到刚才的预载才现身的那些。放在本方法内部而不是指望调用方先调，
        // 是为了让「生成村民」这件事自带「地上不会多出一只」的保证（M19 的重复生成）。
        cleanupOrphans();

        if (positions.isEmpty()) {
            plugin.getLogger().warning("Arena " + gameManager.getArenaId() + " has no villagers deployed; the all-villagers-slain defeat will never trigger");
            return;
        }

        double health = resolveVillagerHealth();

        for (Location location : positions) {
            if (location == null || location.getWorld() == null) continue;
            Villager villager = null;
            try {
                villager = (Villager) location.getWorld()
                        .spawnEntity(location.clone().add(0.5, 0, 0.5), EntityType.VILLAGER);
                configureVillager(villager, health);
                villagers.put(villager.getUniqueId(), location.clone());
            } catch (RuntimeException perVillager) {
                // 单只失败不得中止整批：旧实现半途抛异常时 deployedTotal 停在 0，
                // 而账本里已经有村民 → 「存活 N / 总数 0」与全灭判定同时失真。
                // 记 SEVERE 让服主看得见，跳过这一只继续生成其余的。
                plugin.getLogger().log(Level.SEVERE, "Failed to spawn a villager at " + location
                        + " in arena " + gameManager.getArenaId() + "; skipping this one", perVillager);
                // 实体此时已经生成成功（异常发生在配置阶段），但它没进账本、也没走完
                // configureVillager —— 若标记恰好没打上，它就成了任何清理路径都找不到的孤儿。
                // 这里显式回收：宁可少一只、由 deployedTotal 如实反映，也不留一只打不死的鬼。
                if (villager != null) {
                    villager.remove();
                }
            }
        }

        // 分母在此固化。取「实际生成成功」的数量而不是 positions.size()：
        // 少生成一只时，若分母仍按计划数计，存活数永远到不了 0，全灭判负永远不会触发。
        deployedTotal = villagers.size();
        plugin.getLogger().info("Arena " + gameManager.getArenaId() + " spawned " + villagers.size() + " villager(s) to protect");
    }

    /** 把一只刚生成的村民配置成「待保护目标」（PDC 标记也在这一步打上）。 */
    private void configureVillager(Villager villager, double health) {
        villager.setPersistent(true);
        villager.setRemoveWhenFarAway(false);
        villager.setAdult();
        villager.setProfession(Villager.Profession.FARMER);
        villager.setInvulnerable(false);
        villager.setCollidable(true);
        villager.setSilent(false);
        // P0-B：锁定村民位置 —— 禁用自身 AI，村民不再游走，也不会被玩家推入岩浆/坑洞。
        // NoAI 实体仍是怪物的合法攻击目标（怪物照常寻路过来击杀），且不影响受伤判定；
        // 配合 setInvulnerable(false) 保证怪物伤害照常生效（村民可被怪物杀，不是全无敌）。
        villager.setAI(false);

        var maxHealth = villager.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealth != null) {
            // 先抬上限再设当前血量：顺序反了的话，「配置值 > 原版 20」的村民会在 setHealth
            // 处因超出当前上限而抛 IAE（M20 的另一半，与 NaN 是同一条失败链）。
            maxHealth.setBaseValue(health);
        }
        villager.setHealth(health);

        villager.setCustomName(plugin.getLanguageManager()
                .get("villager.display-name", plugin.getLanguageManager().getLocale(), health));
        villager.setCustomNameVisible(true);

        villager.getPersistentDataContainer().set(villagerKey, PersistentDataType.BYTE, (byte) 1);
    }

    /**
     * 取村民血量，并收敛成 {@code setBaseValue} / {@code setHealth} 一定接受的值。
     *
     * <p>M20 的第二道防线（第一道在 {@link ConfigManager} 的读盘归一化）。村民生成是
     * <b>唯一</b>会把这些数字交给原版校验的地方，所以这里必须自己再守一次：
     * {@code Math.max(1.0, NaN) == NaN}，而 {@code CraftLivingEntity#setHealth} 的范围检查
     * {@code d >= 0 && d <= getMaxHealth()} 对 NaN 恒为假 → 抛 IAE → 生成半途中止。</p>
     *
     * <p>非有限值<b>退回出厂默认</b>而不是「夹到边界」：NaN 不携带任何可推断的意图，
     * 夹成 1.0 会把一只本该 20 血的村民变成一击必死，是更难诊断的错。</p>
     */
    private double resolveVillagerHealth() {
        double raw = gameManager.getConfigManager().getActiveConfig().getVillagerHealth();
        if (!Double.isFinite(raw)) {
            plugin.getLogger().warning("Arena " + gameManager.getArenaId() + " has a non-finite villager-health ("
                    + raw + "); using " + ConfigManager.DEFAULT_VILLAGER_HEALTH + " for this game");
            return ConfigManager.DEFAULT_VILLAGER_HEALTH;
        }
        return Math.min(ConfigManager.MAX_VILLAGER_HEALTH,
                Math.max(ConfigManager.MIN_VILLAGER_HEALTH, raw));
    }

    /** 强制加载坐标所在区块（null 安全）；用于「清理前先让实体可见」与「卸载后按坐标找回实体」。 */
    private void preloadChunk(Location location) {
        if (location == null) return;
        World world = location.getWorld();
        if (world == null) return;
        world.getChunkAt(location);
    }

    /** 清理全部村民实体（游戏结束 / 竞技场重置时调用） */
    public void clearAll() {
        int unresolved = 0;
        for (Map.Entry<UUID, Location> entry : villagers.entrySet()) {
            Villager villager = resolveVillager(entry.getKey(), entry.getValue());
            if (villager != null) {
                villager.remove();
            } else {
                unresolved++;
            }
        }
        villagers.clear();
        // 重置分母：否则下一局在 spawnAll 前会沿用上一局的部署总数
        deployedTotal = 0;
        if (unresolved > 0) {
            // 取不到实体 = 它所在的世界/区块已经不在了（如竞技场世界被卸载）。
            // 此时账本仍要清空（本局已结束），但要对服主说明「这 N 只没有被我 remove 掉」，
            // 而不是静默地把它当成已清理 —— 那是旧实现丢引用的同一类沉默。
            plugin.getLogger().warning("Arena " + gameManager.getArenaId() + ": " + unresolved
                    + " villager(s) could not be resolved for removal (their world is gone);"
                    + " dropped from the ledger anyway");
        }
    }

    /**
     * 按 UUID 取回实体；区块已被卸载时先按账本坐标重载再取一次。
     *
     * @return 取不到（区块/世界不可用，或实体确实已不存在）时返回 null
     */
    private Villager resolveVillager(UUID id, Location hint) {
        Entity entity = entityLookup.apply(id);
        if (entity == null) {
            // 大多数「取不到」是区块被卸载而不是实体消失：村民 persistent + 不远离消失，
            // 卸载只是把对象从内存里挪走。按账本坐标重载一次即可拿回来。
            preloadChunk(hint);
            entity = entityLookup.apply(id);
        }
        return entity instanceof Villager villager ? villager : null;
    }

    /**
     * 清理世界中残留的村民实体（崩溃 / 重载后的孤儿实体）。
     *
     * <p>「残留」的判据是 <b>UUID 不在账本里</b>，不再是「对象不在列表里」—— 后者对区块重载
     * 出来的新对象恒为真，会把本局正在保护的村民当成孤儿删掉。孤儿来源只有两种：
     * 上一次运行崩溃/强杀留下的，以及 {@link #clearAll()} 取不回实体时丢下的。
     * 后者的区块在下次加载时由 {@link #handleVillagerLoaded(Villager)} 兜住。</p>
     */
    public void cleanupOrphans() {
        if (gameManager.getGameWorld() == null) return;
        int removed = 0;
        for (Entity entity : gameManager.getGameWorld().getEntities()) {
            if (!(entity instanceof Villager villager)) continue;
            if (!villager.getPersistentDataContainer().has(villagerKey, PersistentDataType.BYTE)) continue;
            if (villagers.containsKey(villager.getUniqueId())) continue;
            villager.remove();
            removed++;
        }
        if (removed > 0) {
            plugin.getLogger().info("Cleaned up " + removed + " leftover villager entity(ies)");
        }
    }

    /**
     * 区块加载时的接管判定（M19 的收尾，由 {@link GlobalListener#onVillagersLoad} 调用）。
     *
     * <p>带本插件 PDC 标记的村民在区块加载时必然落到两种情形之一：</p>
     * <ul>
     *   <li><b>UUID 在账本里</b> —— 本局正在保护的那一只，只是换了个 Java 对象。账本按 UUID
     *       记账，所以这里<b>什么都不用做</b>（这正是 M3 想要的「重载后依旧认得」）。</li>
     *   <li><b>UUID 不在账本里</b> —— 任何清理路径都够不着它的残留（典型：上一局崩溃时
     *       它正躺在未加载区块里）。就地清掉，而不是放任它躺到下个开局 —— 它既不提供保护
     *       也不计入存活，却会被怪物/玩家杀掉，还会在下一局以「同坐标多出一只」的形式被发现。</li>
     * </ul>
     *
     * <p>注意这里<b>不</b>把残留「补登记」进账本：账本一旦收下它，它就会以存活村民的身份
     * 影响本局计数与全灭判定，而它实际上不属于本局部署 —— 补登记会让「上局的鬼」变成
     * 「本局的分母」。</p>
     */
    void handleVillagerLoaded(Villager villager) {
        if (villagers.containsKey(villager.getUniqueId())) return;
        villager.remove();
        plugin.getLogger().info("Removed a leftover villager entity (not in this game's ledger) at "
                + villager.getLocation());
    }

    /* ========== 状态查询 ========== */

    /**
     * 本局存活村民数。
     *
     * <p><b>只读账本</b>，不探测实体有效性：账本只在真实 {@link #handleVillagerDeath} 上递减。
     * 旧实现用 {@code isValid() && !isDead()} 逐个探测，而区块未加载时两者同时为假 →
     * 存活数偏低（侧边栏 / tab 显示错误），更糟的是 {@link #handleVillagerDeath} 会在
     * 其它村民处于未加载区块时算出 0 → 村民还活着却立刻 {@code triggerDefeat}（M4）。</p>
     *
     * <p><b>硬约束</b>：绝不让「全未知」满足 {@code alive == 0}。取不到实体只意味着「不知道」，
     * 推定存活是唯一安全的方向 —— 反过来会让全灭判负在村民全都好好活着时触发。</p>
     */
    public int getAliveCount() {
        return villagers.size();
    }

    /**
     * 本局部署的村民<b>总数</b>（分母，不随阵亡递减）。
     *
     * <p>返回值取自 {@link #deployedTotal}，而不是账本大小 ——
     * 后者会因 {@link #handleVillagerDeath} 的递减而缩小，导致
     * 记分板 / TabList 的 {@code Villagers: {0}/{1}} 显示成 {@code 2/2} 这类"分母跟着死"的假象。</p>
     */
    public int getTotalCount() {
        return deployedTotal;
    }

    public boolean hasAlive() {
        return getAliveCount() > 0;
    }

    /* ========== 事件处理（由 GlobalListener 按世界路由后调用） ========== */

    /**
     * 村民伤害策略：<b>白名单放行</b>（取代早期只拦玩家直击的黑名单，堵死环境伤害绕过）。
     *
     * <p>唯一放行条件 = <b>战斗类 cause</b> 且 <b>溯源到敌对怪物</b>，其余一切来源全部取消：</p>
     * <ul>
     *   <li><b>放行</b>：溯源命中原版 {@link Monster} 或本插件登记的波次怪
     *       （{@code WaveManager.activeMobs}），且 cause 属战斗类
     *       —— 近战 {@code ENTITY_ATTACK} / 横扫 {@code ENTITY_SWEEP_ATTACK} /
     *       投射物 {@code PROJECTILE} / 怪物触发的实体爆炸 {@code ENTITY_EXPLOSION}
     *       （后者即甲虫自爆 STORY-1.6，溯源实体是甲虫）。</li>
     *   <li><b>取消</b>：玩家溯源的直击 / 横扫 / 投射物 / 药水；以及所有环境伤害
     *       —— 窒息 / 摔落 / 岩浆 / 溺水 / 雷击 / 火 / 点燃 / 仙人掌 / 虚空 等
     *       要么不在战斗白名单，要么溯源不到怪物，统一取消。从根上堵死
     *       「用泥土活埋、挖井摔死、引岩浆/点燃村民」零门槛强制全场失败。</li>
     * </ul>
     *
     * <p>烈焰蛋 / 重锤 AOE 的村民豁免（STORY-1.6）走各自目标过滤、不经本方法；
     * 即便漏到这里，其溯源实体是玩家，也会被白名单取消，豁免不受影响。</p>
     */
    public void handleVillagerDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Villager villager)) return;
        // 按 UUID 认领：区块重载后的新对象也能认出来（M3 的一半）
        if (!villagers.containsKey(villager.getUniqueId())) return;

        // 白名单：战斗类 cause + 溯源到敌对怪物，两者同时满足才放行；否则一律取消。
        if (isMonsterCombatCause(event.getCause()) && isHostileMonsterSource(event)) {
            return;
        }
        event.setCancelled(true);
    }

    /**
     * 战斗类伤害 cause 白名单：只有这几种 cause 才<i>可能</i>来自怪物的直接攻击。
     *
     * <p>{@code ENTITY_EXPLOSION} 保留在白名单内是为放行甲虫自爆（溯源是甲虫）；
     * 玩家点燃的 TNT 同为该 cause，但溯源是玩家，会在 {@link #isHostileMonsterSource}
     * 处被拦下。其余所有 cause（含 {@code BLOCK_EXPLOSION} 与全部环境伤害）
     * 不在白名单，直接取消。</p>
     */
    private static boolean isMonsterCombatCause(EntityDamageEvent.DamageCause cause) {
        return cause == EntityDamageEvent.DamageCause.ENTITY_ATTACK
                || cause == EntityDamageEvent.DamageCause.ENTITY_SWEEP_ATTACK
                || cause == EntityDamageEvent.DamageCause.PROJECTILE
                || cause == EntityDamageEvent.DamageCause.ENTITY_EXPLOSION;
    }

    /**
     * 溯源判定：伤害是否来自敌对怪物（原版 {@link Monster} 或本插件波次怪）。
     *
     * <p>同时检查 {@code getCausingEntity()}（责任实体，如射箭的骷髅、引爆的甲虫）
     * 与 {@code getDirectEntity()}（直接实体，如箭矢、爆炸源），任一命中怪物即放行；
     * 波次怪可能被配置成非 {@link Monster} 的实体类型（如 Phantom），故以
     * {@code activeMobs} 登记表兜底。玩家及无溯源（纯环境）一律返回 false。</p>
     */
    private boolean isHostileMonsterSource(EntityDamageEvent event) {
        var source = event.getDamageSource();
        return isHostileMonster(source.getCausingEntity())
                || isHostileMonster(source.getDirectEntity());
    }

    /** 实体是否为敌对怪物（原版 {@link Monster} 或已登记的波次怪）；玩家 / null 均否。 */
    private boolean isHostileMonster(Entity entity) {
        if (entity == null || entity instanceof Player) return false;
        if (entity instanceof Monster) return true;
        return gameManager.getWaveManager().getActiveMobs().contains(entity);
    }

    /**
     * 村民阵亡：更新账本，全部阵亡则触发失败。
     *
     * <p>这是<b>唯一</b>会让账本递减的地方（M4 的正面表述）：只有真实的
     * {@link EntityDeathEvent} 能证明村民死了，区块卸载、实体对象暂时取不到都不算。</p>
     */
    public void handleVillagerDeath(EntityDeathEvent event) {
        if (!(event.getEntity() instanceof Villager villager)) return;
        UUID id = villager.getUniqueId();
        if (!villagers.containsKey(id)) return;

        event.getDrops().clear();
        event.setDroppedExp(0);
        villagers.remove(id);

        int alive = getAliveCount();
        if (alive > 0) {
            gameManager.broadcastI18n("villager-died", String.valueOf(alive));
            return;
        }

        // 全部阵亡 → 失败结算
        ArenaInstance arena = plugin.getMultiArenaManager().getArena(gameManager.getArenaId());
        if (arena != null) {
            arena.triggerDefeat("defeat-villagers-dead");
        }
    }

    /* ========== 全局事件路由（整服只注册一次） ========== */

    /**
     * 全局唯一的村民事件监听器。
     *
     * <p>在 {@code HilltopVillagePlugin#onEnable()} 中注册一次，与 hammerListener / nodeListener
     * 等并列。收到村民相关事件后按<b>事件实体所在世界</b>找到对应竞技场，再委托给该竞技场的
     * {@link VillagerSystem} 实例处理，因此每个竞技场依旧保有各自独立的村民状态
     * （{@code ArenaInstance} 上的清理/生成/统计接口保持不变）。</p>
     *
     * <p>竞技场被禁用（实例已从 activeArenas 移除）或事件发生在非竞技场世界时，
     * 查找结果为空 → 直接忽略，不会误处理已卸载世界中残留的村民实体。</p>
     */
    public static final class GlobalListener implements Listener {

        private final HilltopVillagePlugin plugin;

        public GlobalListener(HilltopVillagePlugin plugin) {
            this.plugin = plugin;
        }

        @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
        public void onVillagerDamage(EntityDamageEvent event) {
            // 类型短路放在最前：EntityDamageEvent 是全服高频事件，非村民事件不应触发竞技场查找
            if (!(event.getEntity() instanceof Villager)) return;
            VillagerSystem system = resolve(event.getEntity());
            if (system != null) {
                system.handleVillagerDamage(event);
            }
        }

        @EventHandler(priority = EventPriority.MONITOR)
        public void onVillagerDeath(EntityDeathEvent event) {
            // 类型短路放在最前：避免为非村民死亡事件做无谓的竞技场查找
            if (!(event.getEntity() instanceof Villager)) return;
            VillagerSystem system = resolve(event.getEntity());
            if (system != null) {
                system.handleVillagerDeath(event);
            }
        }

        /**
         * 区块加载时按 PDC 重新认领村民（M19 的收尾）。
         *
         * <p>为什么需要这条：{@link #cleanupOrphans()} 只能扫到<b>已加载</b>区块里的实体，
         * 而崩溃残留常常躺在没人的区块里 —— 它们会一直活到某次区块加载。
         * 本监听把「标记 + 不在账本 = 残留」这条判据推广到每一次区块加载，
         * 于是残留最迟在它第一次现身时就被清掉，而不是等到下个开局。</p>
         */
        @EventHandler
        public void onVillagersLoad(EntitiesLoadEvent event) {
            for (Entity entity : event.getEntities()) {
                // PDC 判定放在竞技场查找之前：EntitiesLoadEvent 一次带几十个实体，
                // 绝大多数是无关实体，不该为它们做世界/竞技场解析。
                if (!(entity instanceof Villager villager)) continue;
                if (!villager.getPersistentDataContainer().has(
                        villageVillagerKey(plugin), PersistentDataType.BYTE)) continue;
                VillagerSystem system = resolve(villager);
                if (system != null) {
                    system.handleVillagerLoaded(villager);
                }
            }
        }

        /**
         * 按实体所在世界解析所属竞技场的村民系统。
         *
         * @return 竞技场未启用 / 世界非竞技场世界 / 世界为空时返回 null
         */
        private VillagerSystem resolve(Entity entity) {
            World world = entity.getWorld();
            if (world == null) return null;
            ArenaInstance arena = plugin.getMultiArenaManager().getArenaByWorld(world.getName());
            return arena == null ? null : arena.getVillagerSystem();
        }
    }
}