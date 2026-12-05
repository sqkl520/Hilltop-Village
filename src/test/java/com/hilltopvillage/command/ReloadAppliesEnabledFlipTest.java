package com.hilltopvillage.command;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.hilltopvillage.arena.ArenaStatus;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.core.GameState;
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
    @DisplayName("★ L4-FLIP-SWALLOWED：手改 enabled 后先经一次 admin 写盘（隐式重建），reloadconfig 仍须入队")
    void anAdminWriteBetweenTheEditAndTheReloadDoesNotSwallowTheFlip() throws IOException {
        writeArenasYml(true, 1);
        arenaManager.reloadDefinitions();
        arenaManager.enableArena(FLIP_ARENA_ID);
        server.getScheduler().performTicks(10);
        assertNotNull(arenaManager.getArena(FLIP_ARENA_ID), "前置条件：竞技场应已就绪");

        // 管理员在文件里把它改成 enabled: false
        writeArenasYml(false, 1);

        // 然后（还没来得及 reloadconfig）在游戏里做了一次 admin 写盘。
        // A1 的不变量让每一次这样的写盘都顺手重建 registry —— 于是「重载前快照」被提前刷新成
        // 文件里的新值。取真实写入口：管理 GUI 的删点路径（无 live 实例时走 YAML 兜底）。
        assertTrue(plugin.getArenaAdminService().deleteSpawnPoint(FLIP_ARENA_ID, 0),
                "前置条件：admin 写盘应成功（这一步会重建 registry，模拟 A1 的隐式刷新）");
        assertEquals(false, arenaManager.getDefinitionManager().getArena(FLIP_ARENA_ID).isEnabled(),
                "前置条件：registry 已被那次写盘刷新成 enabled: false —— "
                        + "这正是旧实现的翻转判定会踩到的状态（before 也变成 false 了）");

        // 现在才 reloadconfig
        runReloadconfig();

        // 旧实现：before == false == after → 检测不到翻转 → 竞技场照常 READY、可加入，
        // 而文案承诺「改完执行 reloadconfig 即可生效」。
        assertNull(arenaManager.getArena(FLIP_ARENA_ID),
                "★ L4-FLIP-SWALLOWED：中间插了一次 admin 写盘也不能吞掉这次翻转。"
                        + "状态=" + arenaManager.getStatus(FLIP_ARENA_ID));
        assertEquals(ArenaStatus.DISABLED, arenaManager.getStatus(FLIP_ARENA_ID),
                "★ 状态必须是 DISABLED（不是 READY / QUEUED）：它已经不该被加入了");
    }

    /**
     * ★ L4-MIDMATCH-WARNING-LIES：对局进行中被关掉的竞技场，打完这一局必须真的退役。
     *
     * <p>旧实现只打一条「本局打完后不再启用」的 WARNING，却<b>什么都没实现</b>：
     * 不记录、不复查、实例自己的定义快照里 {@code enabled} 仍是 true，于是对局结束后它照常
     * 停在 READY、可加入、还能自动开下一局 —— 管理员被自己的日志骗了。</p>
     *
     * <p>本用例真的把实例推进到 RUNNING，再执行 reloadconfig 触发翻转，然后断言：
     * ① 此时确实没能立即退役（仍 READY，WARNING 内容不再谎称「本局之后才会……而什么都不做」）；
     * ② 有待退役记录；③ 打完后（完成重置回调）它真的变成 DISABLED、实例消失。</p>
     */
    @Test
    @DisplayName("★ L4-MIDMATCH-WARNING-LIES：对局中改成 enabled: false → 打完后必须真的退役")
    void aDisableRequestedMidMatchIsAppliedWhenTheMatchEnds() throws IOException {
        writeArenasYml(true, 1);
        arenaManager.reloadDefinitions();
        arenaManager.enableArena(FLIP_ARENA_ID);
        server.getScheduler().performTicks(10);
        var live = arenaManager.getArena(FLIP_ARENA_ID);
        assertNotNull(live, "前置条件：竞技场应已就绪");

        // 真的开一局：WAITING → RUNNING
        live.startGame();
        assertEquals(GameState.RUNNING, live.getState(), "前置条件：对局必须真的在跑，否则 disableArena 不会被拒");

        // 管理员在对局期间把它改成 enabled: false 并生效
        writeArenasYml(false, 1);
        runReloadconfig();

        assertNotNull(arenaManager.getArena(FLIP_ARENA_ID),
                "对局进行中不能踢人：实例必须继续跑完这一局（disableArena 返回 in-progress）");
        assertTrue(arenaManager.hasPendingDisable(FLIP_ARENA_ID),
                "★ L4-MIDMATCH-WARNING-LIES：被拒的退役请求必须被记下来。"
                        + "旧实现只打日志，什么记录都没有 —— 那句「之后不再启用」因此永远无法兑现");

        // 打完这一局：stopGame 会排一次延迟 reset，reset 完成后实例回到 WAITING 并回调兑现点。
        // 直接调 resetNow 是「打完并完成回滚」的同步等价形态（stopGame 的任务链最终就走到它）。
        live.resetNow();
        server.getScheduler().performTicks(20);

        assertNull(arenaManager.getArena(FLIP_ARENA_ID),
                "★ 对局结束后必须真的退役 —— 这就是那句 WARNING 的承诺。"
                        + "旧实现在这里仍留着实例（READY、还能加入），管理员只收到一句空头支票");
        assertEquals(ArenaStatus.DISABLED, arenaManager.getStatus(FLIP_ARENA_ID),
                "★ 退役后状态必须是 DISABLED");
        assertFalse(arenaManager.hasPendingDisable(FLIP_ARENA_ID),
                "请求兑现后必须从待退役表里摘掉，否则它会影响下一次合法 enable");
    }

    @Test
    @DisplayName("对照：待退役期间不得再收新玩家（否则会一局接一局地开下去）")
    void pendingDisableStopsAcceptingNewPlayers() throws IOException {
        writeArenasYml(true, 1);
        arenaManager.reloadDefinitions();
        arenaManager.enableArena(FLIP_ARENA_ID);
        server.getScheduler().performTicks(10);
        var live = arenaManager.getArena(FLIP_ARENA_ID);
        assertNotNull(live, "前置条件：竞技场应已就绪");
        live.startGame();

        writeArenasYml(false, 1);
        runReloadconfig();
        assertTrue(arenaManager.hasPendingDisable(FLIP_ARENA_ID), "前置条件：请求已登记");

        // ★ 必须先让实例真的回到 WAITING 再断言 —— 否则测的不是 pendingDisable 这道闸。
        //
        //   旧写法停在 startGame() 之后就直接断言 false，而 addPlayer 里「ENDING/回滚期间是硬屏障」
        //   那道状态检查在 pendingDisable 闸<b>之后</b>同样返回 false。实测变异：把 hasPendingDisable
        //   那句整个删掉，这个用例依然 6/6 全绿 —— 它证明的其实是状态屏障，不是它声称的那道闸。
        //   这里直接把状态推回 WAITING（生产里就是「本局打完、延迟重置结束」的那一刻），
        //   于是只剩下 pendingDisable 一道防线，删掉它这条必然变红。
        live.setState(GameState.WAITING);
        assertEquals(GameState.WAITING, live.getState(), "前置条件：实例已回到可接受加入的状态");

        PlayerMock newcomer = server.addPlayer("Newcomer");
        assertFalse(live.addPlayer(newcomer),
                "★ 已排定退役的竞技场不得再收新玩家 —— 收进来就意味着它还能再开一局，"
                        + "与「本局打完后不再启用」直接矛盾");
    }

    /**
     * 游戏参数（非 enabled）的改动只对<b>之后新建的实例</b>生效，在打的这一局沿用开局快照。
     *
     * <p>此前这个方法漏了 {@code @Test}，JUnit 5 从不执行它 —— 于是 CHANGELOG 声称「游戏参数只对新实例
     * 生效」有覆盖，实际零覆盖。补注解之后它才真的跑。</p>
     */
    @Test
    @DisplayName("游戏参数改动只对新实例生效，在打的局沿用开局快照")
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
