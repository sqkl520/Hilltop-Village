package com.hilltopvillage.admin;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.admin.ArenaAdminService.ArenaView;
import com.hilltopvillage.admin.ArenaResetService.Outcome;
import com.hilltopvillage.admin.gui.ArenaManageGUI;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.testsupport.MockBukkitTestBase;

/**
 * CF15 —— admin 写盘接缝的三条回归（A1 的「无测试之门」）。
 *
 * <p><b>为什么需要一个新类而不是加进 {@code ArenaAdminServiceTest}</b>：那一类把
 * {@code MultiArenaManager} / {@code ArenaManager} / {@code ArenaRegistry} 整体 mock
 * （{@code when(registry.list()).thenAnswer(...)}），结构上<b>不可能</b>跑真实的
 * {@code load()} 与 {@code enableArena}。而 A1 的缺陷恰恰只在这条真实链路上可见：
 * 写盘、重建 registry、按新定义建实例。因此本类用真实插件 + 真实临时 dataFolder，
 * 只把 {@code arenas.yml} / {@code nodes.yml} 的内容当作输入。</p>
 *
 * <p>三条：</p>
 * <ol>
 *   <li><b>删点 → 下一次 enable 可见</b>（A1 的正面回归）。真实 registry、真实启用队列。
 *       今天删掉任何一处修复都会在这一条上变红。</li>
 *   <li><b>nodes.yml 不可读 → 重置必须报 nodes 步骤失败</b>（AD2 的消歧分支）。
 *       报告点名该分支「在它专为的那个场景里永不触发」，因为
 *       {@code readNodesForWorld} 对不可用文件返回空列表，而消歧条件是 {@code expectedNodes > 0}。</li>
 *   <li><b>参数页四字段合并不互相覆盖</b>（GUI 的 {@code applyParam}）。改 min-players 不得
 *       把 max-players / victory-waves / wave-interval 一起写回旧值。</li>
 * </ol>
 */
class ArenaAdminWriteInvariantTest extends MockBukkitTestBase {

    /** 本类专用的竞技场：只在临时 dataFolder 的 arenas.yml 里存在，与出厂模板无关。 */
    private static final String ARENA_ID = "probearena";
    private static final String WORLD_NAME = "hilltop_arena1";

    private HilltopVillagePlugin plugin;
    private MultiArenaManager arenaManager;
    private PlayerMock admin;

    @BeforeEach
    void setUp() {
        // loadFullPlugin（不是 WithArenas）：启用队列的任务已排期但还没跑，
        // 因此下面重写 arenas.yml 时不会有实例按出厂定义被建出来。
        plugin = loadFullPlugin();
        arenaManager = plugin.getMultiArenaManager();
        admin = server.addPlayer("WriteInvariantAdmin");
        admin.addAttachment(plugin, "hilltopvillage.admin", true);
    }

    // ---------------------------------------------------------------- 夹具

    private File arenasFile() {
        return new File(plugin.getDataFolder(), "arenas.yml");
    }

    private File nodesFile() {
        return new File(plugin.getDataFolder(), "nodes.yml");
    }

    /** 写一份只含 {@link #ARENA_ID} 的 arenas.yml，然后真的重读（真实 {@code ArenaManager.load()}）。 */
    private void writeArenasYml(int spawnPointCount, int minPlayers) throws IOException {
        StringBuilder sp = new StringBuilder();
        for (int i = 1; i <= spawnPointCount; i++) {
            sp.append("      - x: ").append(i).append(".0\n")
              .append("        y: 64.0\n")
              .append("        z: ").append(i).append(".0\n");
        }
        String body = """
                schema-version: 2
                lobby:
                  world: lobby
                arenas:
                  %s:
                    display-name: "Probe"
                    enabled: true
                    world: %s
                    core:
                      x: 0.5
                      y: 64.0
                      z: 0.5
                    spawn-points:
                %s    game:
                      min-players: %d
                      max-players: 6
                      victory-waves: 20
                      wave-interval-seconds: 30
                """.formatted(ARENA_ID, WORLD_NAME, sp, minPlayers);
        Files.writeString(arenasFile().toPath(), body);
        arenaManager.reloadDefinitions();
        assertNotNull(arenaManager.getDefinitionManager().getArena(ARENA_ID),
                "前置条件：arena 必须被真实 load() 读进 registry（检查临时 arenas.yml 的形状）");
    }

    private YamlConfiguration readArenasYml() {
        return YamlConfiguration.loadConfiguration(arenasFile());
    }

    // ================================================================ ① A1 回归

    @Nested
    @DisplayName("① 删点后 registry 立刻是 2，再 enable 得到的就是 2 个点")
    class DeleteIsVisibleToTheNextEnable {

        @Test
        @DisplayName("★ 未启用竞技场删一个生成点 → registry 2 → enable 后新 GameManager 也是 2")
        void deleteSurvivesTheNextEnable() throws IOException {
            writeArenasYml(3, 2);
            assertEquals(3, arenaManager.getDefinitionManager().getArena(ARENA_ID)
                    .getSpawnPoints().size(), "前置条件：3 个生成点");

            // 无 live 实例 → 走 ArenaAdminService 的 YAML 兜底路径（真实 deleteYamlEntry 序号记账）
            assertTrue(plugin.getArenaAdminService().deleteSpawnPoint(ARENA_ID, 0),
                    "删除应成功");

            assertEquals(2, arenaManager.getDefinitionManager().getArena(ARENA_ID)
                            .getSpawnPoints().size(),
                    "★ A1：写盘成功 ⇒ registry 必须已重建。旧实现只刷 deploy manager，"
                            + "registry 仍是 3 —— 于是下一次 enable 用已删除的坐标传送玩家，"
                            + "而 RAID GUI 同时显示 2 个点（两个数据源各自为政）");

            World world = server.getWorld(WORLD_NAME);
            assertNotNull(world, "前置条件：hilltop_arena1 世界存在（createFactoryWorlds）");
            world.getChunkAt(0, 0).load();

            assertTrue(arenaManager.enableArena(ARENA_ID), "enable 应被接受（core 与 enabled 都正常）");
            server.getScheduler().performTicks(5);

            ArenaInstance live = arenaManager.getArena(ARENA_ID);
            assertNotNull(live, "前置条件：arena 应已就绪（status=" + arenaManager.getStatus(ARENA_ID) + "）");
            assertEquals(2, live.getGameManager().getSpawnPoints().size(),
                    "★ 新实例必须按重建后的定义构造出 2 个点；旧实现这里是 2 个磁盘值 + 3 个内存值"
                            + "的分裂态（GUI 少、gameplay 多）");
            assertEquals(live.getGameManager().getSpawnPoints().size(),
                    live.getGameManager().getAdminDeployManager().getSpawnPoints().size(),
                    "报告 5.1 的次级发现：AdminDeployManager 与 GameManager 必须看到同一份列表。"
                            + "只修 A1 的 reload 不够 —— loadSpawnPoints 也必须把结果推给 GameManager");
        }
    }

    // ================================================================ ② AD2

    @Nested
    @DisplayName("② nodes.yml 不可读 → 重置报 nodes 步骤失败，不谎报全绿")
    class UnreadableNodesAbortsTheReset {

        @Test
        @DisplayName("★ nodes.yml 被隔离时 Outcome.failStep == nodes")
        void quarantinedNodesFailsTheReset() throws IOException {
            writeArenasYml(1, 1);

            // nodes.yml 存在但内容为空 → 与生产相同的 SUSPECT → 隔离 → 不可用
            Path nodes = nodesFile().toPath();
            Files.createDirectories(nodes.getParent());
            Files.writeString(nodes, "   \n");

            AtomicReference<Outcome> captured = new AtomicReference<>();
            plugin.getArenaResetService().reset(ARENA_ID, captured::set);

            Outcome outcome = captured.get();
            assertNotNull(outcome, "重置必须回调一次（同步或异步都算）");
            assertEquals("nodes", outcome.failStep(),
                    "★ AD2：nodes.yml 读不到时不能继续往下清内存节点、删部署数据并报一次全绿。"
                            + "旧实现的消歧条件 expectedNodes > 0 && removedNodes == 0 恒为假（读不到时"
                            + " expectedNodes 就是 0），于是这个分支在它专为的场景里永不触发");
            assertFalse(outcome.dataCleared(),
                    "中止发生在第 8 步之前 —— 部署数据不得被清掉，否则 core 丢了还得重新部署");
        }
    }

    // ================================================================ ③ GUI 四字段合并

    @Nested
    @DisplayName("③ 参数页改一项不得覆盖另外三项")
    class ParamMergeDoesNotClobber {

        @Test
        @DisplayName("★ 改 min-players：max / victory-waves / wave-interval 原样保留")
        void onlyTheEditedFieldChanges() throws Exception {
            writeArenasYml(1, 2);

            ArenaView view = plugin.getArenaAdminService().describe(ARENA_ID);
            assertNotNull(view, "前置条件：describe 应拿到视图");
            assertEquals(2, view.minPlayers());

            ArenaManageGUI gui = new ArenaManageGUI(admin, plugin);
            invokeApplyParam(gui, view, "MIN_PLAYERS", "min-players", 5);

            YamlConfiguration disk = readArenasYml();
            String base = "arenas." + ARENA_ID + ".game.";
            assertEquals(5, disk.getInt(base + "min-players"),
                    "被编辑的那一项必须写入：" + disk.saveToString());
            assertEquals(6, disk.getInt(base + "max-players"),
                    "★ applyParam 必须把新值合进**另外三项**再一次性写盘。"
                            + "若把未编辑的项当成 0/默认值回写，这里会变成 0");
            assertEquals(20, disk.getInt(base + "victory-waves"),
                    "通关波数不得被一次 min-players 编辑抹成默认值");
            assertEquals(30, disk.getInt(base + "wave-interval-seconds"),
                    "波次间隔同理；它若被改成 0 还会让 validGameParams 拒绝整次写入");
        }

        /**
         * 反射调用 {@code ArenaManageGUI#applyParam(ArenaView, Param, String, int)}。
         *
         * <p>{@code Param} 是私有嵌套枚举、{@code applyParam} 是私有方法 —— 报告点名它们
         * 「同包可达」不成立（{@code gui} 是子包），因此这里只能反射驱动。刻意<b>不</b>放宽
         * 生产代码的可见性：为了一条候选断言可见性不是正确理由。</p>
         */
        private void invokeApplyParam(ArenaManageGUI gui, ArenaView view,
                                      String paramName, String label, int value) throws Exception {
            Class<?> paramClass = Class.forName(
                    "com.hilltopvillage.admin.gui.ArenaManageGUI$Param");
            Object param = null;
            for (Object constant : paramClass.getEnumConstants()) {
                if (((Enum<?>) constant).name().equals(paramName)) param = constant;
            }
            assertNotNull(param, "找不到 Param." + paramName);
            Method apply = ArenaManageGUI.class.getDeclaredMethod("applyParam",
                    ArenaView.class, paramClass, String.class, int.class);
            apply.setAccessible(true);
            apply.invoke(gui, view, param, label, value);
        }
    }

    // ---------------------------------------------------------------- 工具

    /** 便于断言列表内容时避免重复写 lambda。 */
    private static List<Location> copyOf(List<Location> locations) {
        return new ArrayList<>(locations);
    }
}
