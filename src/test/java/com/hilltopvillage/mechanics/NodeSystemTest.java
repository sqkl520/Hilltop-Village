package com.hilltopvillage.mechanics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.Material;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.bukkit.configuration.file.YamlConfiguration;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.world.WorldMock;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.config.ConfigManager;
import com.hilltopvillage.config.GameConfig;
import com.hilltopvillage.core.GameManager;
import com.hilltopvillage.core.PlayerData;
import com.hilltopvillage.testsupport.MockBukkitTestBase;

/**
 * {@link NodeSystem} 的回归测试。
 *
 * <p><b>本轮瞄准的修复（round1）</b>：{@code saveNodesToConfig()} 改为返回
 * {@code boolean}，{@code removeNode(Location)} 把该结果<b>原样向上传播</b>
 * （{@code NodeSystem.java:250-252,262-309,389-410}）。旧实现无论写盘成败都返回
 * {@code void}，调用方（GUI / 命令）只能报「已删除」—— 而磁盘上的 {@code nodes.yml}
 * 根本没更新，重启后节点<b>幽灵复活</b>，管理员以为删掉了。</p>
 *
 * <p><b>刻意不断言「内存回滚」</b>：{@code removeNode} 写盘失败时<b>不回滚</b>内存删除，
 * 这是有意的（{@code :400-405}）。{@code NodeData.deactivate()} 不可逆，
 * 重建一个新对象会把该节点当前血量一起丢掉 —— 等于给玩家<b>免费修满</b>。
 * 因此本测试在失败分支反而断言「内存里确实已经没了」：一个「顺手修好」成
 * 回滚内存的实现会通过天真的 {@code assertFalse}，却在悄悄重新打开刷血漏洞。</p>
 */
@DisplayName("NodeSystem 能量节点")
class NodeSystemTest extends MockBukkitTestBase {

    private static final String WORLD = "hilltop_arena1";
    private static final int NODE_X = 10;
    private static final int NODE_Y = 64;
    private static final int NODE_Z = 10;

    private Logger logger;
    private WorldMock world;
    private File nodesFile;
    private NodeSystem system;
    /** 生效配置（M16 的用例要改 base-health 再重读） */
    private GameConfig config;
    private GameManager gameManager;

    @BeforeEach
    void setUp() {
        logger = Logger.getLogger("node-test-" + System.nanoTime());
        config = new GameConfig();
        config.setNodeBaseHealth(100.0);

        HilltopVillagePlugin plugin = MechanicsFixtures.mockPlugin(logger, dataFolder.toFile(), config);
        world = server.addSimpleWorld(WORLD);

        gameManager = mock(GameManager.class);
        // 先赋局部变量再 thenReturn（同 MechanicsFixtures 注释里的 Mockito 重入坑）
        ConfigManager configManager = plugin.getConfigManager();
        when(gameManager.getConfigManager()).thenReturn(configManager);
        when(gameManager.getPlugin()).thenReturn(plugin);
        when(gameManager.getGameWorld()).thenReturn(world);
        when(gameManager.getArenaId()).thenReturn("arena1");

        nodesFile = new File(dataFolder.toFile(), "nodes.yml");
        system = new NodeSystem(gameManager);
    }

    // ---------------------------------------------------------------- 工具

    /** 放一个重生锚并在其正上方调用 addNode（addNode 向下查一格）。 */
    private int placeAndAddNode(int x, int y, int z) {
        world.getBlockAt(x, y, z).setType(Material.RESPAWN_ANCHOR);
        return system.addNode(new Location(world, x, y + 1, z));
    }

    private Location nodeLocation(int x, int y, int z) {
        return new Location(world, x, y, z);
    }

    private List<?> readNodesEntries() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.loadFromString(Files.readString(nodesFile.toPath(), StandardCharsets.UTF_8));
        return yaml.getMapList("nodes");
    }

    // ---------------------------------------------------------------- 1. 核心修复

    @Test
    @DisplayName("文件可写时 removeNode 返回 true 且磁盘条目真的消失")
    void removeNodeReturnsTrueWhenWriteSucceeds() throws Exception {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z), "前置条件：节点应被成功添加");
        assertEquals(1, system.getTotalCount());
        assertEquals(1, readNodesEntries().size(), "前置条件：nodes.yml 应已写入 1 条");

        assertTrue(system.removeNode(nodeLocation(NODE_X, NODE_Y, NODE_Z)),
                "写盘成功时应返回 true —— 否则 GUI 会把一次成功报成失败");
        assertEquals(0, system.getTotalCount(), "内存中的节点也应被删除");
        assertEquals(0, readNodesEntries().size(),
                "nodes.yml 里的条目必须真的消失，否则重启后节点会幽灵复活");
    }

    /**
     * 损坏的 {@code nodes.yml} → 拒写 → {@code removeNode} 返回 false，
     * <b>但内存里的节点仍然已被删除</b>。
     *
     * <p>后一半断言是这条测试的真正价值：它把「不回滚内存」这个<b>有意设计</b>
     * 钉在测试里。将来若有人为了「让失败更干净」加上回滚，这里会红 ——
     * 而那不是一次改进，是把免费修满节点的漏洞重新打开。</p>
     */
    @Test
    @DisplayName("nodes.yml 损坏时 removeNode 返回 false（内存删除不回滚）")
    void removeNodeReturnsFalseWhenFileUnwritable() throws Exception {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z), "前置条件：节点应被成功添加");

        // 写入一个 nodesValidator 必然拒绝的内容：nodes 段不是列表
        Files.writeString(nodesFile.toPath(), "nodes: \"not-a-list\"\n", StandardCharsets.UTF_8);
        var capture = attachLogCapture(logger);

        assertFalse(system.removeNode(nodeLocation(NODE_X, NODE_Y, NODE_Z)),
                "文件不可用时应返回 false，让调用方能如实告诉管理员「没保存成功」");

        assertEquals(0, system.getTotalCount(),
                "内存删除【不】应回滚：重建 NodeData 会把血量一起重置，等于免费修满节点");
        assertTrue(capture.anyContains("will reappear after a restart"),
                "必须明确告知「重启后会复活」，否则管理员会以为删除已生效；实际：" + capture.lines());
    }

    @Test
    @DisplayName("saveNodesToConfig 在只读降级后持续返回 false 并告警")
    void saveReturnsFalseOnceFileIsQuarantined() {
        // 先让 loadNodesFromConfig 撞上坏文件 → NODES_READ_ONLY 锁存
        try {
            Files.writeString(nodesFile.toPath(), "  \n", StandardCharsets.UTF_8);   // 空文件 → SUSPECT
        } catch (Exception e) {
            throw new AssertionError("前置条件写入失败", e);
        }
        system.loadNodesFromConfig();

        var capture = attachLogCapture(logger);
        assertFalse(system.saveNodesToConfig(),
                "只读降级后必须拒写 —— 整份覆写会把其它竞技场的节点条目一起抹掉");
        assertTrue(capture.anyMatch(line -> line.startsWith(Level.WARNING.getName() + "|")
                        && (line.contains("Refusing to save") || line.contains("Refusing to write"))),
                "拒写必须留日志；实际捕获：" + capture.lines());
    }

    @Test
    @DisplayName("不存在的节点 removeNode 返回 false，不做任何写盘")
    void removeNodeReturnsFalseForUnknownLocation() {
        assertFalse(system.removeNode(new Location(world, 99, 64, 99)),
                "不存在的坐标应直接返回 false（不是「写盘失败」，而是「本来就没有」）");
        assertFalse(nodesFile.exists(), "没有节点时不该创建 nodes.yml");
    }

    // ---------------------------------------------------------------- 2. 大小写一致性

    /**
     * 写回过滤必须忽略世界名大小写。
     *
     * <p>守的是 fix6 Y1-N1：{@code contains} 是精确比较，服主把 {@code arenas.yml} 里的
     * 世界名改大小写后，旧条目会失配而<b>永不被过滤</b> —— 表现为「删除节点不落盘、
     * 下次加载幽灵复活」。这条修复没有任何玩家可见的即时症状，只有长期数据腐坏。</p>
     */
    @Test
    @DisplayName("写回过滤忽略世界名大小写，旧条目被清掉而不是重复")
    void saveFiltersExistingEntriesIgnoringWorldNameCase() throws Exception {
        // 手工写入一条「大小写不同」的旧条目（模拟改过 arenas.yml 的服主）
        YamlConfiguration seed = new YamlConfiguration();
        seed.set("nodes", List.of(java.util.Map.of(
                "world", "Hilltop_Arena1", "x", 1, "y", 64, "z", 1)));
        Files.writeString(nodesFile.toPath(), seed.saveToString(), StandardCharsets.UTF_8);

        // 本实例的世界名是全小写，注册一个新节点后落盘
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z), "前置条件：新节点应添加成功");

        List<?> entries = readNodesEntries();
        assertEquals(1, entries.size(),
                "写回应只留下本世界的新条目；实际条目数 " + entries.size()
                        + "（=2 说明大小写不同的旧条目没被过滤，删除节点将来会幽灵复活）");
        assertEquals(WORLD, ((java.util.Map<?, ?>) entries.get(0)).get("world"));
    }

    // ---------------------------------------------------------------- 3. 数值边界

    @Test
    @DisplayName("damageNode 被当前血量截断，归零后移出活跃集")
    void damageNodeClampsToCurrentHealthAndDeactivates() {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
        assertEquals(1, system.getActiveCount());

        assertEquals(30.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 30.0),
                "正常伤害应原样返回");
        assertEquals(70.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 1e9),
                "超出剩余血量的伤害必须被截断为剩余值 —— 返回 1e9 会让战报/统计溢出");
        assertEquals(0, system.getActiveCount(), "血量归零后节点必须退出活跃集");
    }

    @Test
    @DisplayName("非有限值与负伤害被忽略")
    void damageNodeRejectsInvalidInput() {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));

        assertEquals(0.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), -5.0));
        assertEquals(0.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), Double.NaN));
        assertEquals(0.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z),
                Double.POSITIVE_INFINITY));
        assertEquals(1, system.getActiveCount(), "无效输入不得改变节点状态");
    }

    @Test
    @DisplayName("addNode 拒绝非重生锚方块与重复坐标")
    void addNodeValidatesBlockTypeAndDuplicates() {
        // 非重生锚：addNode 向下查到 STONE
        world.getBlockAt(20, 64, 20).setType(Material.STONE);
        assertEquals(1, system.addNode(new Location(world, 20, 65, 20)),
                "返回 1 = 不是有效节点方块");
        assertEquals(0, system.getTotalCount());

        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z), "第一次添加应成功");
        assertEquals(2, system.addNode(new Location(world, NODE_X, NODE_Y + 1, NODE_Z)),
                "返回 2 = 已存在");
        assertEquals(1, system.getTotalCount());
    }

    // ---------------------------------------------------------------- 4. 配置加载

    @Test
    @DisplayName("loadNodesFromConfig 在文件损坏时保留现有节点")
    void loadKeepsNodesWhenFileUnusable() throws Exception {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
        assertEquals(0, placeAndAddNode(NODE_X + 2, NODE_Y, NODE_Z));
        assertEquals(2, system.getTotalCount());

        Files.writeString(nodesFile.toPath(), "nodes: oops\n", StandardCharsets.UTF_8);
        var capture = attachLogCapture(logger);

        system.loadNodesFromConfig();

        assertEquals(2, system.getTotalCount(),
                "文件损坏时必须保留现有节点 —— 只有「文件不存在」才是清空语义。"
                        + "把损坏当空配置会让 /hilltop deploy reloadnodes 静默抹掉整个竞技场");
        assertTrue(capture.anyMatch(line -> line.startsWith(Level.SEVERE.getName() + "|")),
                "损坏必须打 SEVERE；实际：" + capture.lines());
    }

    @Test
    @DisplayName("nodes.yml 不存在时从空列表开始")
    void loadStartsEmptyWhenFileAbsent() {
        assertFalse(nodesFile.exists(), "前置条件：构造函数不应创建 nodes.yml");
        assertEquals(0, system.getTotalCount());
        assertEquals(0, system.getActiveCount());
    }

    @Test
    @DisplayName("resetAllNodes 把打残的节点恢复满血并重新激活")
    void resetAllNodesRestoresHealthAndActivity() {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
        system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 1e9);
        assertEquals(0, system.getActiveCount(), "前置条件：节点应已被摧毁");

        system.resetAllNodes();

        assertEquals(1, system.getActiveCount(),
                "新一局必须把节点恢复活跃 —— 否则上一局打残的节点会跨局残留，开局即劣势");
        assertEquals(100.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 1e9),
                "血量应已回满 100");
    }

    // ---------------------------------------------------------------- 5. 查询与纯工具

    @Test
    @DisplayName("getNodeAt 对视角/小数坐标不敏感（normalizeLocation）")
    void getNodeAtIgnoresPitchAndFractionalCoordinates() {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));

        // Location 的小数部分是 floor 的（getBlockX/Z 语义），因此偏移必须保持在同一方块内
        Location withAngle = new Location(world, NODE_X + 0.7, NODE_Y + 0.4, NODE_Z + 0.3, 45f, 30f);
        assertNotNull(system.getNodeAt(withAngle),
                "节点查找必须按整数方块坐标归一化；带 yaw/pitch 的玩家位置查不到节点会让修复交互失效");
        assertNull(system.getNodeAt(new Location(world, NODE_X + 5, NODE_Y, NODE_Z)));
    }

    // ---------------------------------------------------------------- 6. 全量审计 W3

    /**
     * <b>M2</b>：修复计数必须覆盖两条路径。
     *
     * <p>旧实现只在「已摧毁 → 复活」分支调 {@code addNodeRepaired()}，而玩家最常见的行为是修
     * 一个还活着只是掉血的节点 —— 那条路径返回 true（{@code NodeListener} 据此扣掉材料）
     * 却一次都不记数。该统计在结算摘要、{@code /hilltop stats} 与 NODES 排行榜三处可见，
     * 所以「最常做的事永远记 0」。这里同时把两条路径的计数各断言一次，加上「满血不计数」
     * 的反向对照 —— 一条只测总量的用例抓不到「复活记两次」这种修正过头的实现。</p>
     */
    @Nested
    @DisplayName("M2：修复计数覆盖两条路径")
    class RepairCounting {

        private PlayerMock healer;
        private PlayerData healerData;

        @BeforeEach
        void rigHealer() {
            healer = server.addPlayer("Healer");
            healer.teleport(new Location(world, NODE_X, NODE_Y + 1, NODE_Z));
            healerData = new PlayerData(healer.getUniqueId());
            when(gameManager.getPlayerData(any(Player.class))).thenReturn(healerData);
            when(gameManager.getPlayers()).thenReturn(java.util.Set.of(healer.getUniqueId()));
        }

        @Test
        @DisplayName("★ 修「活跃但受损」节点也计数（M2 的主体：这是最常见的一条路径）")
        void repairingADamagedActiveNodeCounts() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
            assertEquals(30.0, system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 30.0));
            assertEquals(1, system.getActiveCount(), "前置条件：节点仍须是活跃的（受损但未摧毁）");
            assertEquals(0, healerData.getNodesRepaired(), "前置条件：还没修过");

            assertTrue(system.repairNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), healer, 20.0),
                    "活跃受损节点必须真的被修复（返回 true 才会扣材料）");

            assertEquals(1, healerData.getNodesRepaired(),
                    "★ 修「活跃但受损」节点必须计 1 次。旧实现只在复活分支计数，"
                            + "于是材料被扣、结算摘要与排行榜永远是 0");
        }

        @Test
        @DisplayName("复活已摧毁节点计 1 次，且【不】因移到汇合处而记成 2")
        void revivingADestroyedNodeCountsExactlyOnce() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
            system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 1e9);
            assertEquals(0, system.getActiveCount(), "前置条件：节点应已被摧毁");

            assertTrue(system.repairNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), healer, 1e9),
                    "足量修复应把节点救回来");

            assertEquals(1, healerData.getNodesRepaired(),
                    "复活路径只能计 1 次。把 addNodeRepaired 移到汇合处却忘了删旧那一次的实现，"
                            + "会让复活记 2 —— 这条就是抓它的");
        }

        @Test
        @DisplayName("满血节点不修复、不计数（P2-20 反向对照）")
        void fullNodeNeitherRepairsNorCounts() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));

            assertFalse(system.repairNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), healer, 50.0),
                    "满血节点必须返回 false，让 NodeListener 不扣材料");
            assertEquals(0, healerData.getNodesRepaired(),
                    "没真的修就不该计数 —— 否则「右键满血节点」成了刷统计的手段");
        }
    }

    /**
     * <b>M16</b>：{@code nodes.base-health} 改动必须到达已注册节点。
     *
     * <p>旧实现里 {@code NodeData.maxHealth} 是 {@code final}，复用分支不刷新，于是管理员把
     * 100 改成 300 后下一局仍按 100 恢复 —— 唯一办法是删 nodes.yml 重新部署。修复加的是
     * {@code setMaxHealth}，它同时负责把 currentHealth 夹到新上限并重算 active；本组用例
     * 正是按这三个语义逐条断言的。</p>
     */
    @Nested
    @DisplayName("M16：配置改 base-health 后已注册节点同步")
    class MaxHealthRefresh {

        /** 把节点配置写成新上限并触发一次 loadNodesFromConfig（不重开对局）。 */
        private void reloadWithBaseHealth(double newMax) {
            config.setNodeBaseHealth(newMax);
            system.loadNodesFromConfig();
        }

        @Test
        @DisplayName("★ 调高上限：maxHealth 跟着变，下一局 resetAllNodes 回满到新值")
        void raisingTheCapReachesRegisteredNodes() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
            assertEquals(100.0, system.getNodeAt(nodeLocation(NODE_X, NODE_Y, NODE_Z)).getMaxHealth());

            reloadWithBaseHealth(300.0);

            NodeSystem.NodeData node = system.getNodeAt(nodeLocation(NODE_X, NODE_Y, NODE_Z));
            assertEquals(300.0, node.getMaxHealth(),
                    "★ 配置改了上限，已注册节点的 maxHealth 必须同步。旧实现它是 final，"
                            + "管理员只能删 nodes.yml 重新部署才生效");
            system.resetAllNodes();
            assertEquals(300.0, node.getCurrentHealth(), "下一局开局必须回满到【新】上限 300");
        }

        @Test
        @DisplayName("调高上限不白送血量：当前残血保持不变（只夹到新上限）")
        void raisingTheCapDoesNotHealTheNode() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
            system.damageNode(nodeLocation(NODE_X, NODE_Y, NODE_Z), 40.0);   // 60/100

            reloadWithBaseHealth(300.0);

            assertEquals(60.0, system.getNodeAt(nodeLocation(NODE_X, NODE_Y, NODE_Z)).getCurrentHealth(),
                    "调高上限后当前血量必须还是 60，不能顺手变成 300 —— "
                            + "那等于给场上玩家免费修满一次");
        }

        @Test
        @DisplayName("调低上限：当前血量被夹到新上限，节点仍在活跃索引里")
        void loweringTheCapClampsCurrentHealthAndKeepsActive() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));   // 100/100

            reloadWithBaseHealth(30.0);

            NodeSystem.NodeData node = system.getNodeAt(nodeLocation(NODE_X, NODE_Y, NODE_Z));
            assertEquals(30.0, node.getMaxHealth());
            assertEquals(30.0, node.getCurrentHealth(),
                    "调低上限时当前血量必须夹到 30。留着 100 会让 isNodeFull() 与 repair() 的 "
                            + "Math.min 都自相矛盾（血量高于上限）");
            assertTrue(node.isActive(), "血量仍 > 0，节点必须是活跃的");
            assertEquals(1, system.getActiveCount(), "活跃索引必须与 isActive() 一致");
        }
    }

    /**
     * <b>L29</b>：多节点 buff 叠加。<b>为什么只有这一条需要新增：</b>单节点路径已由
     * {@code NodeBuffEffectsConsumerTest} 真实驱动（{@code applyAllBuffs} + {@code performTicks}），
     * 残留的缺口只是「两个以上节点同时生效」—— 那里 {@code min(active-1, cap)} 的算术才开始分叉。
     */
    @Nested
    @DisplayName("L29：多节点 buff 叠加")
    class MultiNodeBuffs {

        private PlayerMock buffed;

        @BeforeEach
        void rigBuffTarget() {
            buffed = server.addPlayer("Buffed");
            // 站在第一个节点正上方：三个节点都放在 1 格内，保证 buffRadius 全部命中
            buffed.teleport(new Location(world, NODE_X, NODE_Y + 1, NODE_Z));
            when(gameManager.isGameRunning()).thenReturn(true);
            when(gameManager.getPlayers()).thenReturn(java.util.Set.of(buffed.getUniqueId()));
            config.getNodeBuffEffects().clear();
            config.getNodeBuffEffects().put(org.bukkit.potion.PotionEffectType.SPEED, 0);
            config.setNodeBuffRadius(20.0);
            config.setNodeBuffRefreshTicks(20);
        }

        private void addThreeAdjacentNodes() {
            assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
            assertEquals(0, placeAndAddNode(NODE_X + 1, NODE_Y, NODE_Z));
            assertEquals(0, placeAndAddNode(NODE_X + 2, NODE_Y, NODE_Z));
            assertEquals(3, system.getActiveCount(), "前置条件：三个节点都必须活跃");
        }

        @Test
        @DisplayName("★ 三节点 cap=3 → amplifier = min(3-1, 3) = 2")
        void threeNodesReachTheConfiguredCap() {
            config.setNodeBuffStackCap(3);
            addThreeAdjacentNodes();

            system.applyAllBuffs();
            server.getScheduler().performTicks(25);
            system.stopBuffTask();

            var effect = buffed.getPotionEffect(org.bukkit.potion.PotionEffectType.SPEED);
            assertNotNull(effect, "站在三个活跃节点旁必须获得增益");
            assertEquals(2, effect.getAmplifier(),
                    "★ 三节点 + cap=3 ⇒ amplifier 应为 min(3-1, 3) = 2。"
                            + "旧测试只注册过一个节点，这条叠加算术从未被驱动过");
        }

        @Test
        @DisplayName("★ 三节点但 cap=1 → amplifier 被压在 1（上限真的生效）")
        void stackCapClampsTheAmplifier() {
            config.setNodeBuffStackCap(1);
            addThreeAdjacentNodes();

            system.applyAllBuffs();
            server.getScheduler().performTicks(25);
            system.stopBuffTask();

            var effect = buffed.getPotionEffect(org.bukkit.potion.PotionEffectType.SPEED);
            assertNotNull(effect);
            assertEquals(1, effect.getAmplifier(),
                    "★ cap=1 时三节点也只能给到 amplifier 1。若这条与上一条同值，"
                            + "说明 cap 参数根本没参与运算，叠加是无上限的");
        }
    }

    /**
     * <b>L29 第三条</b>：{@code gameWorld} 为 null 时 {@code loadNodesFromConfig} 必须保留注册表。
     *
     * <p>这是部署期与「竞技场世界尚未加载」时唯一安全的语义：{@code NodeSystem:174-177} 的
     * 世界名比对在 world 为 null 时对每个条目都 continue，若接着把空集合当成「配置里没有节点」
     * 就会把内存里的注册表清空 —— 表现为「改完 arenas.yml 世界名，重启后节点全丢」。</p>
     */
    @Test
    @DisplayName("★ L29：gameWorld 为 null 时 loadNodesFromConfig 保留现有注册表，不清空")
    void loadWithNullGameWorldKeepsTheRegistry() {
        assertEquals(0, placeAndAddNode(NODE_X, NODE_Y, NODE_Z));
        assertEquals(0, placeAndAddNode(NODE_X + 2, NODE_Y, NODE_Z));
        assertEquals(2, system.getTotalCount(), "前置条件：应有 2 个已注册节点");

        when(gameManager.getGameWorld()).thenReturn(null);
        system.loadNodesFromConfig();

        assertEquals(2, system.getTotalCount(),
                "★ 世界未加载时读盘会把每个条目都按「不属于本世界」跳过 —— 若把这个结果当成"
                        + "「配置里没有节点」，内存注册表就会被清空（世界恢复后地图变成 0 节点）");
        assertEquals(2, system.getActiveCount(), "活跃索引也不得被动过");
    }
}
