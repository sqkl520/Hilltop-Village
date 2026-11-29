package com.hilltopvillage.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

import org.bukkit.World;
import org.bukkit.command.Command;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockito.Mockito;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.testsupport.MockBukkitTestBase;

/**
 * L4 —— {@code enabled} 的翻转必须被 {@code /hilltop reloadconfig} 立即应用。
 *
 * <p><b>缺陷原貌</b>：{@code reloadDefinitions()} 只重建 registry。而 reloadconfig 的
 * 「恢复性入队」被 {@code arenasBefore == 0} 门控（只有「本进程此前一个定义都没有」才重新入队，
 * 见 {@code HilltopCommandHandler}）—— 因此日常改完 {@code enabled: true} 后执行 reloadconfig，
 * 竞技场<b>永远不会</b>入队，而 {@code messages.yml} 与 {@code arenas.yml} 的文案却承诺
 * 「改完执行 reloadconfig 即可生效」。</p>
 *
 * <p><b>本类守什么</b>：删掉「翻转判定」后第一条必红；第二条是它的反面
 * （运行期 {@code /hilltop disable} 掉的竞技场不能被一次 reloadconfig 悄悄打开），
 * 用来排除「干脆无条件重新启用所有 enabled 的场」这种会把安全闸拆掉的实现。</p>
 */
class ReloadAppliesEnabledFlipTest extends MockBukkitTestBase {

    private static final String FLIP_ARENA_ID = "fliparena";
    private static final String FLIP_WORLD = "hilltop_arena2";

    private HilltopVillagePlugin plugin;
    private MultiArenaManager arenaManager;
    private PlayerMock admin;
    private Command bukkitCommand;

    @BeforeEach
    void setUp() {
        // 只用 loadFullPlugin：启用队列任务已排期但还没跑，因此出厂定义不会先建出实例，
        // 下面改写 arenas.yml 后第一次 reloadDefinitions 才是「这个文件」的第一次加载。
        plugin = loadFullPlugin();
        arenaManager = plugin.getMultiArenaManager();
        admin = server.addPlayer("FlipAdmin");
        admin.addAttachment(plugin, "hilltopvillage.admin", true);
        bukkitCommand = Mockito.mock(Command.class);
        Mockito.when(bukkitCommand.getName()).thenReturn("hilltop");
    }

    // ---------------------------------------------------------------- 夹具

    private File arenasFile() {
        return new File(plugin.getDataFolder(), "arenas.yml");
    }

    /**
     * 写一份 arenas.yml：一个竞技场，{@code enabled} 由参数决定。
     *
     * <p>世界用出厂模板里的 {@code hilltop_arena2}（{@code createFactoryWorlds} 已建好，
     * 且不属于默认竞技场 arena1，避免与其它用例的定义混淆）。</p>
     */
    private void writeArenasYml(boolean enabled, int minPlayers) throws IOException {
        Files.writeString(arenasFile().toPath(), """
                schema-version: 2
                lobby:
                  world: lobby
                arenas:
                  %s:
                    display-name: "Flip"
                    enabled: %s
                    world: %s
                    core:
                      x: 0.5
                      y: 64.0
                      z: 0.5
                    spawn-points:
                      - x: 1.0
                        y: 64.0
                        z: 1.0
                    game:
                      min-players: %d
                      max-players: 6
                      victory-waves: 20
                      wave-interval-seconds: 30
                """.formatted(FLIP_ARENA_ID, enabled, FLIP_WORLD, minPlayers));
        World world = server.getWorld(FLIP_WORLD);
        assertNotNull(world, "前置条件：" + FLIP_WORLD + " 世界应已建好（createFactoryWorlds）");
        world.getChunkAt(0, 0).load();
    }

    private List<String> runReloadconfig() {
        new HilltopCommandHandler(plugin).handle(admin, bukkitCommand, "hilltop", new String[]{"reloadconfig"});
        // 启用队列是每 tick 一个，10 tick 足够跑完一个竞技场
        server.getScheduler().performTicks(10);
        List<String> out = new ArrayList<>();
        String message;
        while ((message = admin.nextMessage()) != null) {
            out.add(message);
        }
        return out;
    }

    // ================================================================ 行为

    @Test
    @DisplayName("★ enabled: false → true 后 reloadconfig：竞技场立刻入队并建出实例")
    void flippingEnabledOnStartsTheArena() throws IOException {
        writeArenasYml(false, 1);
        arenaManager.reloadDefinitions();
        assertNull(arenaManager.getArena(FLIP_ARENA_ID),
                "前置条件：enabled: false 时不该有实例（此时它也还没入队）");

        // 管理员把文件里的 enabled 改成 true（其它键原样）后执行 reloadconfig
        writeArenasYml(true, 1);
        List<String> messages = runReloadconfig();

        assertNotNull(arenaManager.getArena(FLIP_ARENA_ID),
                "★ L4：enabled 的翻转必须立即生效。旧实现只重建 registry，"
                        + "而恢复性入队被 arenasBefore == 0 门控，日常 reloadconfig 永远不入队 —— "
                        + "竞技场一直不可 join，文案却承诺「改完执行 reloadconfig 即可生效」。"
                        + "实际状态=" + arenaManager.getStatus(FLIP_ARENA_ID) + "，播报=" + messages);
    }

    @Test
    @DisplayName("对照：运行期 /hilltop disable 掉的场，reloadconfig 不得把 enabled 的它重新打开")
    void runtimeDisableSurvivesAReload() throws IOException {
        writeArenasYml(true, 1);
        arenaManager.reloadDefinitions();
        arenaManager.enableArena(FLIP_ARENA_ID);
        server.getScheduler().performTicks(10);
        assertNotNull(arenaManager.getArena(FLIP_ARENA_ID), "前置条件：竞技场应已就绪");

        assertEquals("deploy.ok", arenaManager.disableArena(FLIP_ARENA_ID),
                "前置条件：运行期 disable 应成功");
        assertNull(arenaManager.getArena(FLIP_ARENA_ID));

        // 文件里 enabled 一直是 true（/hilltop disable 不改文件），此时 reloadconfig 不能把它悄悄打开
        runReloadconfig();

        assertNull(arenaManager.getArena(FLIP_ARENA_ID),
                "★ 翻转判定的另一面：文件里的值与重载前一样（都是 true），因此不构成翻转，"
                        + "不得入队。无条件「把 registry 里 enabled 的场全部入队」会拆掉"
                        + " arenasBefore == 0 那道安全闸 —— 管理员运行期关掉的场每次都自己回来");
        assertTrue(arenaManager.getEnableQueue().isEmpty(),
                "队列里也不该有它：实际队列=" + arenaManager.getEnableQueue());
    }

    @Test
    @DisplayName("游戏参数只对新实例生效：已加载的竞技场在 reloadconfig 后保持开局时的数值")
    void gameParamsOnlyApplyToNewInstances() throws IOException {
        writeArenasYml(true, 2);
        arenaManager.reloadDefinitions();
        arenaManager.enableArena(FLIP_ARENA_ID);
        server.getScheduler().performTicks(10);
        var live = arenaManager.getArena(FLIP_ARENA_ID);
        assertNotNull(live, "前置条件：竞技场应已就绪");
        assertEquals(2, live.getMinPlayers(), "前置条件：开局时 min-players = 2");

        // 手改 min-players 为 4（enabled 保持 true，不构成翻转）
        writeArenasYml(true, 4);
        runReloadconfig();

        assertEquals(2, arenaManager.getArena(FLIP_ARENA_ID).getMinPlayers(),
                "★ 已加载的实例保持它开局时的数值 —— 这正是 messages.yml 与 arenas.yml 现在写明的口径"
                        + "（旧文案笼统承诺「即可生效」，与实现不符）");
        assertEquals(4, arenaManager.getDefinitionManager().getArena(FLIP_ARENA_ID).getMinPlayers(),
                "但 registry 必须已经是新值：下一次 disable→enable 建出来的实例会读到 4");
    }
}
