package com.hilltopvillage.mechanics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.world.WorldMock;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.admin.AdminDeployManager;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.config.ConfigManager;
import com.hilltopvillage.config.GameConfig;
import com.hilltopvillage.core.GameManager;
import com.hilltopvillage.core.WaveManager;
import com.hilltopvillage.testsupport.MockBukkitTestBase;

/**
 * {@link VillagerSystem} 的回归测试。
 *
 * <p><b>本轮（wave 2）瞄准的三条审计发现是同一个根因</b>，因此测试也刻意写成「同一条性质
 * 的三种表象」，而不是三个孤立断言：</p>
 *
 * <ul>
 *   <li><b>M3</b> 账本按对象身份 {@code keying}：区块卸载再加载后 {@code CraftVillager} 是新对象，
 *       {@code contains} miss → 伤害白名单失效、阵亡不记账。判别性测试必须<b>换掉实体对象、
 *       保留 UUID</b>，再看系统是否仍认得它 —— 直接复用同一个 mock 在两个实现下都通过。</li>
 *   <li><b>M4</b> 存活数用 {@code isValid()}：区块未加载时它恒为 false，存活数偏低，
 *       且 {@code handleVillagerDeath} 会在其它村民未加载时算出 0 → 立刻判负。</li>
 *   <li><b>M19</b> 清理只删 {@code isValid()} 的再无条件 {@code clear()}：未加载区块里的村民
 *       既没被 {@code remove()}、引用也丢了，下一局同坐标再生成一只。</li>
 * </ul>
 *
 * <p><b>为什么要 mock 每只 {@link Villager}</b>：{@code spawnAll()} 在
 * {@code setRemoveWhenFarAway(false)} 处必抛 {@code UnimplementedOperationException}
 * （MockBukkit 4.45.0 在本方法里的第一个未实现调用）。用 Mockito mock 掉整只村民即可绕开，
 * 且顺带让 {@code getUniqueId()/isValid()/isDead()} 完全可控 —— 这三者正是被测逻辑的输入。
 * 代价是 {@code Bukkit.getEntity(uuid)} 找不到它们，所以 {@link VillagerSystem} 留了一个
 * 包内可见的实体解析器注入口，测试用 {@link #entities} 这张「UUID → 当前对象」表喂它。</p>
 */
@DisplayName("VillagerSystem 待保护村民")
class VillagerSystemTest extends MockBukkitTestBase {

    private static final String ARENA_ID = "arena1";
    private static final int DEPLOYED = 3;

    private Logger logger;
    private GameManager gameManager;
    private AdminDeployManager deployManager;
    private WaveManager waveManager;
    private MultiArenaManager arenaManager;
    private ArenaInstance arena;
    private WorldMock world;
    private VillagerSystem system;

    /** 当前「服务端里真实存在」的村民：UUID → 实体对象。更新它 = 模拟区块重载换对象。 */
    private final Map<UUID, Villager> entities = new LinkedHashMap<>();

    /** {@code spawnAll()} 依次返回的村民（与部署坐标一一对应）。 */
    private final List<Villager> spawned = new ArrayList<>();

    /**
     * 模拟「区块是否已加载」。为 false 时实体解析一律失败 ——
     * 这正是 {@code Bukkit.getEntity} 在未加载区块里的行为。
     */
    private boolean chunksLoaded = true;

    @BeforeEach
    void setUp() {
        logger = Logger.getLogger("villager-test-" + System.nanoTime());
        GameConfig config = new GameConfig();
        config.setVillagerHealth(20.0);
        HilltopVillagePlugin plugin = MechanicsFixtures.mockPlugin(logger, dataFolder.toFile(), config);
        world = server.addSimpleWorld(ARENA_ID);

        arena = mock(ArenaInstance.class);
        arenaManager = mock(MultiArenaManager.class);
        when(arenaManager.getArena(ARENA_ID)).thenReturn(arena);
        when(plugin.getMultiArenaManager()).thenReturn(arenaManager);

        deployManager = mock(AdminDeployManager.class);
        waveManager = mock(WaveManager.class);
        gameManager = mock(GameManager.class);
        when(gameManager.getAdminDeployManager()).thenReturn(deployManager);
        when(gameManager.getWaveManager()).thenReturn(waveManager);
        // 先取到局部变量再桩：直接在 thenReturn(...) 里调用 plugin.getConfigManager()
        // 会在桩未闭合时重入 plugin 的桩，抛 UnfinishedStubbingException。
        ConfigManager configManager = plugin.getConfigManager();
        when(gameManager.getConfigManager()).thenReturn(configManager);
        when(gameManager.getArenaId()).thenReturn(ARENA_ID);
        when(gameManager.getPlugin()).thenReturn(plugin);
        when(waveManager.getActiveMobs()).thenReturn(new java.util.HashSet<>());

        // 世界必须是 spy：村民的「区块是否加载」正是通过 world#getChunkAt 建模的
        // （未加载时它不会把实体放回可解析表），getEntities 也要能按用例替换。
        world = spy(world);
        when(gameManager.getGameWorld()).thenReturn(world);
        when(world.getEntities()).thenReturn(new ArrayList<>());
        doAnswer(invocation -> {
            chunksLoaded = true;
            return invocation.callRealMethod();
        }).when(world).getChunkAt(any(Location.class));

        system = new VillagerSystem(plugin, gameManager, this::lookupEntity);
    }

    // ---------------------------------------------------------------- 工具

    /** 实体解析器替身：区块未加载时返回 null（与 {@code Bukkit.getEntity} 一致）。 */
    private Entity lookupEntity(UUID id) {
        return chunksLoaded ? entities.get(id) : null;
    }

    /**
     * 让下一次 {@code spawnAll()} 生成 {@code count} 只可控村民。
     *
     * <p>三件事缺一不可：</p>
     * <ol>
     *   <li>部署位置列表（否则 {@code spawnAll} 早退，日志说「没有部署村民」）；</li>
     *   <li>{@code world.spawnEntity} 的 spy 替身 —— 用 {@code doReturn} 而非
     *       {@code when(...).thenReturn(...)}，因为 {@code spawnEntity} 是泛型方法，
     *       {@code when} 形式在桩求值时就会真的把实体生成进世界；</li>
     *   <li>每只村民的 PDC 与 UUID —— 未桩时 {@code getPersistentDataContainer()} 返回 null
     *       （{@code configureVillager} 的 {@code pdc.set} 立刻 NPE），
     *       {@code getUniqueId()} 返回 null（账本 key 为 null，一切按 UUID 的判定全失效）。</li>
     * </ol>
     */
    private void deployVillagers(int count) {
        spawned.clear();
        entities.clear();
        chunksLoaded = true;

        List<Location> positions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            positions.add(new Location(world, i * 2, 64, 0));
        }
        when(deployManager.getVillagers()).thenReturn(positions);

        PersistentDataContainer pdc = mock(PersistentDataContainer.class);
        List<Villager> mocks = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            Villager villager = mock(Villager.class);
            when(villager.getUniqueId()).thenReturn(UUID.randomUUID());
            when(villager.isValid()).thenReturn(true);
            when(villager.isDead()).thenReturn(false);
            when(villager.getPersistentDataContainer()).thenReturn(pdc);
            mocks.add(villager);
        }
        spawned.addAll(mocks);

        World spyWorld = world;
        // 用 doAnswer 逐个返回：spawnEntity 是泛型方法 <T extends Entity> T spawnEntity(...)，
        // 直接传数组会被当成「返回 Object[]」，Mockito 抛
        // WrongTypeOfReturnValue: Object[] cannot be returned by spawnEntity()。
        // 取模而不是自增：spawnAll 可被调用多次（幂等测试），游标必须能回绕。
        java.util.concurrent.atomic.AtomicInteger cursor = new java.util.concurrent.atomic.AtomicInteger();
        doAnswer(invocation -> mocks.get(cursor.getAndIncrement() % mocks.size()))
                .when(spyWorld).spawnEntity(any(Location.class), eq(EntityType.VILLAGER));
        for (int i = 0; i < count; i++) {
            positions.set(i, new Location(spyWorld, i * 2, 64, 0));
        }
    }

    /**
     * 让系统「记得」一只村民：把它作为已生成的成功结果登记进实体表。
     *
     * <p>为什么不依赖 {@code spawnAll()} 自己去填 {@link #entities}：{@code spawnAll} 只知道
     * {@code spawnEntity} 返回的对象，而「服务端还认不认这个 UUID」由 {@code Bukkit.getEntity}
     * 回答 —— 那是本表模拟的东西。两者分开才能构造出「账本记得、服务端暂时取不到」这种
     * 真实存在的情形（区块卸载）。</p>
     */
    private void spawnAndRegister() {
        system.spawnAll();
        for (Villager villager : spawned) {
            entities.put(villager.getUniqueId(), villager);
        }
    }

    /**
     * 模拟区块卸载后重新加载：同一个 UUID 换成一个<b>全新的对象</b>。
     *
     * <p>这就是 {@code CraftVillager} 在 unload→load 之后的样子（{@code CraftEntity.equals}
     * 比较底层 NMS 实体引用，所以新旧对象不相等）。旧实现按对象身份记账，在这一步之后
     * 就认不出自己的村民了。</p>
     */
    private Villager reloadVillager(int index) {
        Villager old = spawned.get(index);
        UUID id = old.getUniqueId();
        // 先取到局部变量再桩：在 thenReturn(...) 里直接调另一个 mock 的方法会让 Mockito
        // 在桩未闭合时重入，抛 UnfinishedStubbingException（本仓库多处注释记录的同一个坑）。
        PersistentDataContainer pdc = old.getPersistentDataContainer();
        Villager fresh = mock(Villager.class);
        when(fresh.getUniqueId()).thenReturn(id);
        when(fresh.isValid()).thenReturn(true);
        when(fresh.isDead()).thenReturn(false);
        when(fresh.getPersistentDataContainer()).thenReturn(pdc);
        spawned.set(index, fresh);
        entities.put(id, fresh);
        return fresh;
    }

    /** 伪造一只村民的死亡事件（实体仍在实体表里，但已不再 valid）。 */
    private void killVillager(int index) {
        Villager villager = spawned.get(index);
        when(villager.isValid()).thenReturn(false);

        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(villager);
        when(event.getDrops()).thenReturn(new ArrayList<>());
        system.handleVillagerDeath(event);
    }

    // ---------------------------------------------------------------- 1. 分母

    @Test
    @DisplayName("分母不随阵亡递减：部署 3 只、死 1 只后仍是 3，存活 2")
    void totalCountDoesNotShrinkWhenVillagerDies() {
        deployVillagers(DEPLOYED);
        assertEquals(0, system.getTotalCount(), "spawnAll 之前分母应为 0，否则上一局的总数会渗进下一局");

        spawnAndRegister();

        assertEquals(DEPLOYED, system.getTotalCount(), "刚生成完时总数应等于部署数");
        assertEquals(DEPLOYED, system.getAliveCount(), "刚生成完时存活数应等于部署数");

        killVillager(0);

        assertEquals(DEPLOYED, system.getTotalCount(),
                "死一只后总数必须仍是 " + DEPLOYED + "。若显示成 "
                        + system.getAliveCount() + "/" + system.getTotalCount()
                        + " 中后者跟着变成 2，就是 round1 修掉的那个 bug（玩家看不出总共要守几只）");
        assertEquals(DEPLOYED - 1, system.getAliveCount(), "存活数应减 1");
    }

    @Test
    @DisplayName("clearAll 把分母归零，避免下一局沿用上一局的部署数")
    void clearAllResetsTotalCount() {
        deployVillagers(DEPLOYED);
        spawnAndRegister();
        killVillager(0);
        assertEquals(DEPLOYED, system.getTotalCount());

        system.clearAll();

        assertEquals(0, system.getTotalCount(),
                "清理后分母必须归零 —— 否则下一局在 spawnAll 之前就会显示上一局的总数");
        assertEquals(0, system.getAliveCount());
        assertFalse(system.hasAlive(), "没有村民时 hasAlive 必须为 false");
    }

    @Test
    @DisplayName("重复 spawnAll 只重算分母，不累加")
    void spawnAllIsIdempotent() {
        deployVillagers(DEPLOYED);
        system.spawnAll();
        system.spawnAll();

        assertEquals(DEPLOYED, system.getTotalCount(),
                "spawnAll 会先清空账本，因此重复调用不得让分母翻倍");
        assertEquals(DEPLOYED, system.getAliveCount());
    }

    @Test
    @DisplayName("没有部署村民时总数为 0 且打 WARNING")
    void spawnAllWithoutDeploymentWarns() {
        when(deployManager.getVillagers()).thenReturn(new ArrayList<>());
        var capture = attachLogCapture(logger);

        system.spawnAll();

        assertEquals(0, system.getTotalCount());
        assertTrue(capture.anyMatch(line -> line.startsWith(Level.WARNING.getName() + "|")
                        && line.contains("no villagers deployed")),
                "没有村民时「全员阵亡即失败」永远不会触发 —— 这条日志是服主唯一的线索；"
                        + "实际捕获：" + capture.lines());
    }

    // ---------------------------------------------------------------- 2. 区块重载后仍然认得（M3）

    /**
     * M3 的判别性测试：换掉实体对象、保留 UUID，系统必须仍然认它。
     *
     * <p>旧实现断言「对象在列表里」，重载后的新对象不在 → 这一条必然红。
     * 仅仅「伤害被取消」不够判别：非白名单村民本来也会被取消，所以要同时断言
     * <b>怪物近战会被放行</b> —— 只有认出「这是我的村民」才会走到白名单判定。</p>
     */
    @Test
    @DisplayName("M3: 区块重载换掉实体对象后，伤害白名单与阵亡记账仍然有效")
    void ledgerSurvivesChunkReload() {
        deployVillagers(1);
        spawnAndRegister();

        Villager reloaded = reloadVillager(0);

        Monster zombie = mock(Monster.class);
        EntityDamageEvent melee = damageEvent(reloaded, EntityDamageEvent.DamageCause.ENTITY_ATTACK, zombie);
        system.handleVillagerDamage(melee);
        verify(melee, never()).setCancelled(true);
        // 上一条只有在「按 UUID 认领成功」时才可能成立：认不出的村民会一律被取消。
        // 再补一条环境伤害，确认认领之后白名单的另一半也照常工作。
        EntityDamageEvent lava = damageEvent(reloaded, EntityDamageEvent.DamageCause.LAVA);
        system.handleVillagerDamage(lava);
        verify(lava).setCancelled(true);

        // 阵亡记账同样必须跨重载有效：认不出 → 直接 return → 全灭判负永不触发
        killVillager(0);
        assertEquals(0, system.getAliveCount(), "重载后的对象阵亡必须照样从账本里扣掉");
        verify(arena).triggerDefeat("defeat-villagers-dead");
    }

    @Test
    @DisplayName("M3: 重载后的对象重复收到死亡事件不会把账本扣成负数")
    void duplicateDeathEventIsIgnored() {
        deployVillagers(1);
        spawnAndRegister();

        killVillager(0);
        killVillager(0);

        assertEquals(0, system.getAliveCount(),
                "同一个 UUID 的第二次死亡事件必须被 containsKey 挡掉，"
                        + "否则计数会变成 -1（或触发一次假的「部分阵亡」广播）");
    }

    // ---------------------------------------------------------------- 3. 存活数不再探测瞬时有效性（M4）

    /**
     * M4：全部村民都躺在未加载区块里时，存活数必须仍然等于账本大小。
     *
     * <p>旧实现用 {@code isValid()} 探测，未加载时恒为 false → 存活 0。
     * 关键是这条<b>不能</b>只断言数字：还要断言「不会因为全未知而判负」，
     * 即 {@code triggerDefeat} 一次都不许被调用 —— 「全未知满足 alive==0」正是
     * 审计报告点名的那条硬约束。</p>
     */
    @Test
    @DisplayName("M4: 区块未加载时存活数不塌成 0，也不因此判负")
    void unloadedVillagersStillCountAsAlive() {
        deployVillagers(DEPLOYED);
        spawnAndRegister();

        // 模拟所有村民所在区块被卸载：实体对象取不到，且 isValid() 在真实服务端也会翻成 false
        chunksLoaded = false;
        for (Villager villager : spawned) {
            when(villager.isValid()).thenReturn(false);
        }

        assertEquals(DEPLOYED, system.getAliveCount(),
                "★ 取不到实体只意味着「不知道」，必须推定存活。"
                        + " 旧实现（isValid 探测）在这里返回 0 —— 侧边栏/tab 显示 0/3，玩家以为家没了");
        assertTrue(system.hasAlive(), "未加载的村民仍算存活");

        // 再让一只村民在其它村民未加载时阵亡：会计口径必须是「还剩 2 只」，
        // 绝不能因为另两只取不到就当成全灭。
        chunksLoaded = true;
        killVillager(0);
        chunksLoaded = false;

        assertEquals(DEPLOYED - 1, system.getAliveCount());
        verify(arena, never()).triggerDefeat(anyString());
    }

    @Test
    @DisplayName("M4: 全部阵亡判定只在真实死亡事件把账本清空时触发")
    void defeatOnlyTriggersWhenLedgerIsEmpty() {
        deployVillagers(2);
        spawnAndRegister();

        killVillager(0);
        verify(arena, never()).triggerDefeat(anyString());

        killVillager(1);
        verify(arena).triggerDefeat("defeat-villagers-dead");
    }

    // ---------------------------------------------------------------- 4. 清理真的清掉实体（M19）

    /**
     * M19 前半：区块未加载时 {@code clearAll()} 必须先把区块拉起来、再 {@code remove()}，
     * 而不是「取不到就跳过、然后无条件清空引用」。
     *
     * <p>这里用 {@link #chunksLoaded} 建模「未加载」，并断言实体的 {@code remove()} 真的被调用 ——
     * 旧实现丢引用不删实体的失败形态，在实体层面就是这个 mock 从来没收到 {@code remove()}。</p>
     */
    @Test
    @DisplayName("M19: 区块未加载时 clearAll 先重载再 remove，不丢下孤儿实体")
    void clearAllRemovesEntitiesEvenWhenChunksAreUnloaded() {
        deployVillagers(DEPLOYED);
        spawnAndRegister();

        chunksLoaded = false;

        system.clearAll();

        for (int i = 0; i < DEPLOYED; i++) {
            verify(spawned.get(i)).remove();
        }
        assertEquals(0, system.getAliveCount(), "账本仍要清空 —— 本局已经结束了");
    }

    /**
     * M19 后半：孤儿清理的判据是「UUID 不在账本里」，不是「对象不在列表里」。
     *
     * <p>旧判据对区块重载出来的新对象恒为真 → 会把本局正在保护的村民当孤儿删掉。
     * 所以这条测试有<b>两半</b>：重载后的本局村民必须<b>不</b>被删；真正的外来残留必须被删。</p>
     */
    @Test
    @DisplayName("M19: cleanupOrphans 按 UUID 判定，不误删重载后的本局村民")
    void cleanupOrphansUsesUuidNotObjectIdentity() {
        deployVillagers(1);
        spawnAndRegister();
        Villager reloaded = reloadVillager(0);

        Villager stranger = mock(Villager.class);
        UUID strangerId = UUID.randomUUID();
        PersistentDataContainer marker = spawned.get(0).getPersistentDataContainer();
        when(stranger.getUniqueId()).thenReturn(strangerId);
        when(stranger.getPersistentDataContainer()).thenReturn(marker);
        // PDC 的 has(...) 默认返回 false（未桩的 mock）—— 不桩这一句，残留会在
        // 「有没有本插件标记」这一步就被跳过，测试变成「什么都没发生也绿」。
        when(marker.has(any(NamespacedKey.class), eq(PersistentDataType.BYTE))).thenReturn(true);

        when(world.getEntities()).thenReturn(List.of(reloaded, stranger));

        system.cleanupOrphans();

        verify(reloaded, never()).remove();
        verify(stranger).remove();
    }

    /**
     * M19 收尾：区块加载时，账本里的村民被「接管」（不做任何事），账本外的被清掉。
     *
     * <p>注意这里刻意<b>不</b>要求把残留补登记进账本 —— 补登记会让上一局的鬼变成
     * 本局的分母，进而让全灭判定永远无法达成。</p>
     */
    @Test
    @DisplayName("M19: 区块加载时账本内的村民保留，账本外的残留被清除")
    void entitiesLoadEventAdoptsLedgerMembersAndRemovesResidue() {
        deployVillagers(1);
        spawnAndRegister();

        Villager mine = reloadVillager(0);
        Villager residue = mock(Villager.class);
        when(residue.getUniqueId()).thenReturn(UUID.randomUUID());

        system.handleVillagerLoaded(mine);
        system.handleVillagerLoaded(residue);

        verify(mine, never()).remove();
        verify(residue).remove();
        assertEquals(1, system.getAliveCount(),
                "接管不得改变账本：残留若被补登记，本局分母与全灭判定就都错了");
    }

    // ---------------------------------------------------------------- 5. 生成健壮性（M19 / M20）

    /**
     * 单只村民生成失败不得中止整批，且分母必须等于<b>实际生成</b>的数量。
     *
     * <p>旧实现里 {@code spawnAll} 中途抛异常时 {@code deployedTotal} 停在 0，
     * 而账本里已经有村民 —— 「存活 2 / 总数 0」，全灭判定也跟着失效。</p>
     */
    @Test
    @DisplayName("单只生成失败只跳过那一只，分母按实际生成数计")
    void failingVillagerDoesNotAbortTheBatch() {
        deployVillagers(DEPLOYED);
        Villager broken = spawned.get(1);
        doThrow(new IllegalStateException("boom")).when(broken).setRemoveWhenFarAway(false);

        var capture = attachLogCapture(logger);
        system.spawnAll();

        assertEquals(DEPLOYED - 1, system.getTotalCount(),
                "分母必须按实际生成成功的数量计 —— 少一只却按计划数计，"
                        + "存活数永远到不了 0，全灭判负永远不会触发");
        assertEquals(DEPLOYED - 1, system.getAliveCount());
        assertTrue(capture.anyMatch(line -> line.contains("Failed to spawn a villager")),
                "跳过一只必须留下 SEVERE 级别的线索：" + capture.lines());
    }

    /**
     * M20：非有限的 {@code villager-health} 不得流进 {@code setHealth}。
     *
     * <p>{@code Math.max(1.0, NaN)} 仍是 NaN，而 {@code CraftLivingEntity#setHealth} 对 NaN 抛
     * IAE → 生成半途中止。这里断言的是「拿到的一定是有限且在界内的值」，
     * 而不是某个具体数字 —— 具体值由 {@link ConfigManager} 的归一化定义。</p>
     */
    @Test
    @DisplayName("M20: villager-health 为 NaN 时退回默认值，生成不中断")
    void nonFiniteVillagerHealthFallsBackToDefault() {
        GameConfig config = gameManager.getConfigManager().getActiveConfig();
        config.setVillagerHealth(Double.NaN);
        deployVillagers(1);

        system.spawnAll();

        Villager villager = spawned.get(0);
        org.mockito.ArgumentCaptor<Double> health = org.mockito.ArgumentCaptor.forClass(Double.class);
        verify(villager).setHealth(health.capture());
        assertTrue(Double.isFinite(health.getValue()),
                "NaN 直接进 setHealth 会让原版抛 IAE、中断整批生成；实际传入：" + health.getValue());
        assertEquals(ConfigManager.DEFAULT_VILLAGER_HEALTH, health.getValue(), 1e-9);
        assertEquals(1, system.getAliveCount(), "生成必须成功完成");
    }

    @Test
    @DisplayName("M20: villager-health 超出上限时被夹到上限")
    void oversizedVillagerHealthIsClamped() {
        GameConfig config = gameManager.getConfigManager().getActiveConfig();
        config.setVillagerHealth(50_000.0);
        deployVillagers(1);

        system.spawnAll();

        org.mockito.ArgumentCaptor<Double> health = org.mockito.ArgumentCaptor.forClass(Double.class);
        verify(spawned.get(0)).setHealth(health.capture());
        assertEquals(ConfigManager.MAX_VILLAGER_HEALTH, health.getValue(), 1e-9);
    }

    // ---------------------------------------------------------------- 6. 伤害白名单

    @Test
    @DisplayName("环境伤害被取消，怪物近战放行")
    void environmentalDamageCancelledButMonsterMeleeAllowed() {
        deployVillagers(1);
        spawnAndRegister();
        Villager villager = spawned.get(0);

        EntityDamageEvent suffocation = damageEvent(villager, EntityDamageEvent.DamageCause.SUFFOCATION);
        system.handleVillagerDamage(suffocation);
        verify(suffocation).setCancelled(true);

        EntityDamageEvent lava = damageEvent(villager, EntityDamageEvent.DamageCause.LAVA);
        system.handleVillagerDamage(lava);
        verify(lava).setCancelled(true);

        Monster zombie = mock(Monster.class);
        EntityDamageEvent melee = damageEvent(villager, EntityDamageEvent.DamageCause.ENTITY_ATTACK, zombie);
        system.handleVillagerDamage(melee);
        verify(melee, never()).setCancelled(true);
    }

    /**
     * 玩家造成的「战斗类」伤害也必须被取消。
     *
     * <p>这条守的是白名单的<b>第二半</b>：只查 cause 不查来源，玩家一刀就能屠村。
     * 只测环境伤害的测试对「去掉来源判定」这个改动完全不敏感。</p>
     */
    @Test
    @DisplayName("玩家近战与玩家引爆的 ENTITY_EXPLOSION 被取消")
    void playerCausedCombatDamageCancelled() {
        deployVillagers(1);
        spawnAndRegister();
        Villager villager = spawned.get(0);
        PlayerMock player = server.addPlayer();

        EntityDamageEvent playerMelee = damageEvent(villager,
                EntityDamageEvent.DamageCause.ENTITY_ATTACK, player);
        system.handleVillagerDamage(playerMelee);
        verify(playerMelee).setCancelled(true);

        // ENTITY_EXPLOSION 在白名单里（为放行甲虫自爆），但玩家引爆时必须被来源判定拦下
        EntityDamageEvent playerTnt = damageEvent(villager,
                EntityDamageEvent.DamageCause.ENTITY_EXPLOSION, player);
        system.handleVillagerDamage(playerTnt);
        verify(playerTnt).setCancelled(true);
    }

    @Test
    @DisplayName("非本系统登记的村民不受影响")
    void unregisteredVillagerDamageIgnored() {
        deployVillagers(1);
        spawnAndRegister();

        Villager stranger = mock(Villager.class);
        when(stranger.getUniqueId()).thenReturn(UUID.randomUUID());
        EntityDamageEvent event = damageEvent(stranger, EntityDamageEvent.DamageCause.LAVA);
        system.handleVillagerDamage(event);

        verify(event, never()).setCancelled(true);
    }

    // ---------------------------------------------------------------- 7. 阵亡广播

    @Test
    @DisplayName("部分阵亡广播存活数，死亡掉落被清空")
    void partialDeathBroadcastsAliveCountAndClearsDrops() {
        deployVillagers(DEPLOYED);
        spawnAndRegister();

        Villager villager = spawned.get(0);
        when(villager.isValid()).thenReturn(false);
        EntityDeathEvent event = mock(EntityDeathEvent.class);
        when(event.getEntity()).thenReturn(villager);
        List<org.bukkit.inventory.ItemStack> drops = new ArrayList<>();
        drops.add(new org.bukkit.inventory.ItemStack(org.bukkit.Material.EMERALD, 5));
        when(event.getDrops()).thenReturn(drops);

        system.handleVillagerDeath(event);

        assertTrue(drops.isEmpty(),
                "村民死亡掉落必须被清空 —— 否则玩家/怪物会把 «待保护目标» 当资源点刷");
        verify(event).setDroppedExp(0);
        verify(gameManager).broadcastI18n(eq("villager-died"), eq(String.valueOf(DEPLOYED - 1)));
    }

    // ---------------------------------------------------------------- 工具

    private EntityDamageEvent damageEvent(Villager target, EntityDamageEvent.DamageCause cause) {
        return damageEvent(target, cause, null);
    }

    /**
     * 造一个可控的伤害事件。
     *
     * <p>用 mock 而不是真构造器：Paper 1.21.4 的 {@code EntityDamageEvent} 公开构造器
     * 已废弃，需要 {@code DamageSource}，而 {@code DamageSource} 只能在服务端构建。
     * mock 直接桩 {@code getDamageSource()} 反而更贴近被测代码的读取路径。</p>
     */
    private EntityDamageEvent damageEvent(Villager target, EntityDamageEvent.DamageCause cause,
                                          org.bukkit.entity.Entity source) {
        EntityDamageEvent event = mock(EntityDamageEvent.class);
        when(event.getEntity()).thenReturn(target);
        when(event.getCause()).thenReturn(cause);

        org.bukkit.damage.DamageSource damageSource = mock(org.bukkit.damage.DamageSource.class);
        when(damageSource.getCausingEntity()).thenReturn(source);
        when(damageSource.getDirectEntity()).thenReturn(source);
        when(event.getDamageSource()).thenReturn(damageSource);
        return event;
    }
}