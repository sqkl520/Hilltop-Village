package com.hilltopvillage.mechanics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyDouble;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.world.WorldMock;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.arena.ArenaInstance;
import com.hilltopvillage.arena.MultiArenaManager;
import com.hilltopvillage.config.GameConfig;
import com.hilltopvillage.core.GameManager;
import com.hilltopvillage.core.PlayerData;
import com.hilltopvillage.testsupport.MockBukkitTestBase;

/**
 * {@link HammerListener} 的回归测试。
 *
 * <p><b>本轮瞄准的修复（round1）</b>：{@code onPlayerMove} 里「超时判定」被移到
 * 「空中早退」<b>之前</b>（{@code HammerListener.java:302-315}）。修复前，
 * {@code !isOnGroundNow} 会先 return，于是悬空（梯子 / 水 / 鞘翅 / 漂浮）中的玩家
 * 永不超时 —— 后果是三重且全部玩家可见：</p>
 * <ol>
 *   <li>蓄力 BossBar 常驻不消失；</li>
 *   <li>{@code onFallDamage} 的免摔落永久生效（等于无敌）；</li>
 *   <li>{@code isSmashActive} 挡住重新蓄力（再也开不了锤）。</li>
 * </ol>
 *
 * <p><b>本组必须成对断言</b>：「空中 + 已超时 → 必须失效」单独测的话，
 * 一个「干脆从不允许猛击」的实现也能通过。同方法内的对照组
 * 「空中 + 未超时 → 必须仍有效」才让这条测试有判别力。</p>
 */
@DisplayName("HammerListener 重锤猛击")
class HammerListenerTest extends MockBukkitTestBase {

    private static final String WORLD = "hilltop_arena1";

    private Logger logger;
    private WorldMock world;
    private GameManager gameManager;
    private PlayerMock player;
    private PlayerData data;
    private GameConfig config;
    private HammerListener listener;
    private HilltopVillagePlugin plugin;

    @BeforeEach
    void setUp() {
        logger = Logger.getLogger("hammer-test-" + System.nanoTime());
        config = new GameConfig();
        plugin = MechanicsFixtures.mockPlugin(logger, dataFolder.toFile(), config);

        world = server.addSimpleWorld(WORLD);

        ArenaInstance arena = mock(ArenaInstance.class);
        gameManager = mock(GameManager.class);
        when(arena.getGameManager()).thenReturn(gameManager);
        MultiArenaManager arenaManager = mock(MultiArenaManager.class);
        when(arenaManager.getPlayerArena(any(Player.class))).thenReturn(arena);
        when(plugin.getMultiArenaManager()).thenReturn(arenaManager);

        when(gameManager.getGameWorld()).thenReturn(world);
        when(gameManager.isGameRunning()).thenReturn(true);
        when(gameManager.isSettlementPhase()).thenReturn(false);

        player = server.addPlayer("Hammer");
        player.teleport(new Location(world, 8, 100, 8));

        data = new PlayerData(player.getUniqueId());
        // 两个重载都要桩：HammerListener 调的是 Player 版本，只桩 UUID 版本会让它
        // 拿到 Mockito 的默认 mock，测试因错误的原因通过。
        when(gameManager.getPlayerData(any(Player.class))).thenReturn(data);
        when(gameManager.getPlayerData(any(UUID.class))).thenReturn(data);

        listener = new HammerListener(plugin);
    }

    /** 构造一个「同 Y、有位移」的移动事件：Y 不变 ⇒ 不触发续期，只走超时判定。 */
    private PlayerMoveEvent levelMove() {
        Location from = new Location(world, 8, 100, 8);
        Location to = new Location(world, 8, 100, 9);
        PlayerMoveEvent event = new PlayerMoveEvent(player, from, to);
        assertTrue(event.hasChangedPosition(), "前置条件：事件必须被视为位置变化，否则监听器首行就 return");
        return event;
    }

    // ---------------------------------------------------------------- 1. 核心修复

    @Nested
    @DisplayName("超时判定先于空中早退（本轮修复）")
    class TimeoutOrdering {

        @Test
        @DisplayName("空中且已超时 → 猛击失效；空中但未超时 → 保持有效")
        void timeoutFiresWhileAirborne() {
            long timeout = config.getHammerSmashTimeoutTicks();
            assertTrue(timeout > 0, "前置条件：出厂配置的猛击超时应为正数");

            // 场景 A（修复目标）：起手于 tick 0，世界时间已越过超时线，玩家仍悬空
            data.activateSmash(100.0, 0L);
            world.setGameTime(timeout + 50);
            assertFalse(player.isOnGround(), "前置条件：玩家必须处于悬空状态，否则测不到这条路径");

            listener.onPlayerMove(levelMove());

            assertFalse(data.isSmashActive(),
                    "悬空且已超时的猛击必须被回收。若仍是 true，就是 round1 的 bug："
                            + "BossBar 常驻、免摔落永久生效、且玩家再也开不了锤");

            // 场景 B（对照）：同样的悬空状态，但起手时间在超时线之内
            data.activateSmash(100.0, world.getGameTime());
            listener.onPlayerMove(levelMove());

            assertTrue(data.isSmashActive(),
                    "对照：悬空但未超时【必须】保持有效。若这里也是 false，"
                            + "说明实现根本不允许猛击，上面那条断言其实什么都没证明");
        }

        /**
         * 续期必须先于超时判定：正在下降的玩家不能被判超时。
         *
         * <p>守的是 {@code :302-304} 与 {@code :309} 的<b>相对顺序</b>。
         * 若把超时判定挪到续期之前，一次长时间下落（例如从 Y=200 掉到 Y=50）
         * 会在半空被判超时，玩家眼看要落地却突然失去蓄力 —— 伤害归零、
         * 免摔落消失，直接摔死。这是一条只有在「顺序错」时才出现的 bug。</p>
         */
        @Test
        @DisplayName("下降中的玩家每帧续期，不会在半空被判超时")
        void descendingPlayerRenewsBeforeTimeoutCheck() {
            long timeout = config.getHammerSmashTimeoutTicks();
            world.setGameTime(timeout + 50);      // 世界时间已过超时线
            data.activateSmash(200.0, 0L);        // 起手时间很旧

            // 本帧 Y 明显低于上一次（触发续期）：100.0 < 200.0 - 0.01
            Location from = new Location(world, 8, 150, 8);
            Location to = new Location(world, 8, 100, 8);
            listener.onPlayerMove(new PlayerMoveEvent(player, from, to));

            assertTrue(data.isSmashActive(),
                    "正在下降的玩家必须被续期而不是判超时 —— 否则长距离下落会在半空失去蓄力，"
                            + "同时丢掉免摔落，直接把玩家摔死");
            assertEquals(world.getGameTime(), data.getSmashActivateTick(),
                    "续期必须把起手时间刷新到当前 tick");
        }

        @Test
        @DisplayName("结算窗口与旁观状态下猛击被清理")
        void settlementAndSpectatorClearSmash() {
            data.activateSmash(100.0, world.getGameTime());
            when(gameManager.isSettlementPhase()).thenReturn(true);
            listener.onPlayerMove(levelMove());
            assertFalse(data.isSmashActive(),
                    "结算窗口内不得继续蓄力 —— 否则满档猛击会砸在已经定局的对局上");

            when(gameManager.isSettlementPhase()).thenReturn(false);
            data.activateSmash(100.0, world.getGameTime());
            player.setGameMode(org.bukkit.GameMode.SPECTATOR);
            listener.onPlayerMove(levelMove());
            assertFalse(data.isSmashActive(), "旁观者不得保留蓄力状态（幽灵猛击主路径）");
        }
    }

    // ---------------------------------------------------------------- 2. 档位阶梯

    @Nested
    @DisplayName("伤害档位阶梯（纯逻辑）")
    class TierLadder {

        private Method method(String name, Class<?>... params) {
            try {
                Method m = HammerListener.class.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                throw new AssertionError("方法 " + name + " 不存在；若已改名/公开化，请同步本测试", e);
            }
        }

        @SuppressWarnings("unchecked")
        private <T> T invoke(Method m, Object... args) {
            try {
                return (T) m.invoke(listener, args);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("反射调用失败", e);
            }
        }

        /**
         * 边界必须是<b>闭区间下界</b>：{@code >= high → 2}，{@code >= medium → 1}。
         *
         * <p>测四个点而不是两个：{@code 4.99/5.0} 与 {@code 9.99/10.0} 各自成对，
         * 才能区分 {@code >=} 与 {@code >}。只测 5.0 的话，写成 {@code >} 的实现
         * 在 5.0 处返回 0 也会被抓到；但只测 4.99 就抓不到 —— 两端都要有。</p>
         */
        @Test
        @DisplayName("阈值边界为闭区间（4.99/5.0/9.99/10.0）")
        void tierThresholdsAreInclusive() {
            Method tier = method("getHammerTier", GameConfig.class, double.class);
            double medium = config.getHammerMediumCharge();
            double high = config.getHammerHighCharge();

            assertEquals(0, (int) invoke(tier, config, medium - 0.01),
                    "略低于中档阈值应仍是 0 档");
            assertEquals(1, (int) invoke(tier, config, medium),
                    "恰好等于中档阈值应为 1 档（闭区间下界）");
            assertEquals(1, (int) invoke(tier, config, high - 0.01),
                    "略低于高档阈值应仍是 1 档");
            assertEquals(2, (int) invoke(tier, config, high),
                    "恰好等于高档阈值应为 2 档（闭区间下界）");
        }

        @Test
        @DisplayName("三档的伤害与半径各自独立可配")
        void tierDamageAndRadiusComeFromConfig() {
            Method damage = method("getTierDamage", GameConfig.class, int.class);
            Method radius = method("getTierRadius", GameConfig.class, int.class);

            assertEquals(config.getHammerLowDamage(), (double) invoke(damage, config, 0));
            assertEquals(config.getHammerMediumDamage(), (double) invoke(damage, config, 1));
            assertEquals(config.getHammerHighDamage(), (double) invoke(damage, config, 2));

            assertEquals(config.getHammerLowRadius(), (double) invoke(radius, config, 0));
            assertEquals(config.getHammerMediumRadius(), (double) invoke(radius, config, 1));
            assertEquals(config.getHammerHighRadius(), (double) invoke(radius, config, 2));

            // 三档必须真的不同，否则「分级」是假的（配置被写成同一个值也应当被发现）
            assertTrue(config.getHammerLowDamage() < config.getHammerMediumDamage()
                            && config.getHammerMediumDamage() < config.getHammerHighDamage(),
                    "出厂配置的三档伤害应严格递增");
            assertTrue(config.getHammerLowRadius() < config.getHammerMediumRadius()
                            && config.getHammerMediumRadius() < config.getHammerHighRadius(),
                    "出厂配置的三档半径应严格递增");
        }
    }

    // ---------------------------------------------------------------- 3. PDC 防伪

    @Nested
    @DisplayName("重锤识别（PDC 唯一口径）")
    class Identification {

        @Test
        @DisplayName("工厂产物被识别为重锤")
        void createdHammerIsRecognised() {
            ItemStack hammer = listener.createHammer();
            assertNotNull(hammer, "createHammer 不应返回 null（无 ItemsAdder 时应回退原版物品）");
            assertTrue(listener.isHammer(hammer), "工厂产出的锤必须被 isHammer 识别");
        }

        /**
         * 仅同名、无 PDC 的仿制品必须被拒绝。
         *
         * <p>守的是「PDC 为唯一口径」：fix5 M-01 删掉了显示名回退，
         * 因为显示名可被铁砧逐字符复现 —— 也就等于伪造入口。若回退被重新加回来，
         * 玩家用铁砧改个名字就能拿到无限锤。</p>
         */
        @Test
        @DisplayName("同名但无 PDC 的仿制品被拒绝")
        void lookalikeWithoutPdcIsRejected() {
            ItemStack genuine = listener.createHammer();
            ItemStack fake = new ItemStack(Material.IRON_AXE);
            ItemMeta meta = fake.getItemMeta();
            meta.setDisplayName(genuine.getItemMeta().getDisplayName());
            if (genuine.getItemMeta().hasLore()) {
                meta.setLore(genuine.getItemMeta().getLore());
            }
            fake.setItemMeta(meta);

            assertFalse(listener.isHammer(fake),
                    "仅复制显示名与 lore 的仿制品必须被拒绝 —— 否则铁砧改名就是无限锤");
            assertFalse(listener.isHammer(new ItemStack(Material.AIR)),
                    "空物品不得被识别为重锤");
            assertFalse(listener.isHammer(null), "null 必须安全返回 false");
        }
    }

    // ---------------------------------------------------------------- 4. 全量审计 W3

    /**
     * 猛击落地的三个契约（M1 / M17 / L30）。
     *
     * <p><b>三件事必须在同一个夹具里测：</b>它们都是 {@code executeSmash} 一次调用的副作用，
     * 而这三条缺陷的成因又彼此独立（M1 是时序、M17 是取错坐标、L30 是零向量），
     * 拆成三个各建一次世界的类只会把夹具成本乘三。</p>
     *
     * <p><b>为什么要 spy 世界：</b>{@code WorldMock#spawnParticle} 的每个重载都抛
     * {@code UnimplementedOperationException}，而 {@code HammerEffectRenderer} 三档特效
     * 必然调它；同时 M17 的判据是「{@code getNearbyLivingEntities} 收到的圆心」，
     * 只有 spy 才能把实参接下来。</p>
     */
    @Nested
    @DisplayName("猛击落地：摔落豁免 / 落点圆心 / 零向量击退")
    class SmashLanding {

        private org.bukkit.World spyWorld;
        /** AOE 收到的圆心，按调用顺序记录 */
        private final java.util.List<Location> aoeCenters = new java.util.ArrayList<>();
        /** AOE 附近的实体（由各用例填充） */
        private java.util.List<org.bukkit.entity.LivingEntity> nearby = java.util.List.of();

        @BeforeEach
        void spyWorldAndStubParticles() {
            // executeSmash 的伤害提示走 getFor(Player, String, Object, Object)（两个 vararg），
            // 而 MechanicsFixtures 只桩了「零个/一个 vararg」的重载 —— Mockito 的 varargs
            // 匹配不会跨 arity 命中，缺这一条会让 PlayerMock.sendActionBar 收到 null 并 NPE，
            // 报错点离真正的漏桩处很远。刻意在这里补、不改共享夹具：其它 4 个类的用例不经过这条路径。
            when(plugin.getLanguageManager().getFor(any(Player.class), any(String.class), any(), any()))
                    .thenReturn("x");

            // spy 而非新世界：player 与 MockBukkit 的实体表都绑在原对象上，
            // 换一个实例会让 Location 的世界身份判等失败（见 HookClawHunterGoalTest 的同一记录）。
            var real = (WorldMock) server.getWorld(WORLD);
            spyWorld = org.mockito.Mockito.spy(real);

            // 三档特效用到的全部重载（带/不带 data、Location/三 double 两族）
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), any(Location.class), anyInt());
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), any(Location.class), anyInt(),
                    anyDouble(), anyDouble(), anyDouble());
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), any(Location.class), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble());
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt());
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt(),
                    anyDouble(), anyDouble(), anyDouble());
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble());
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), any(Location.class), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble(), any(Object.class));
            org.mockito.Mockito.doNothing().when(spyWorld).spawnParticle(
                    any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble(), any(Object.class));

            // AOE 与余震的实体查询：按调用顺序记下圆心，返回本用例准备好的实体
            org.mockito.Mockito.doAnswer(invocation -> {
                aoeCenters.add(invocation.getArgument(0));
                return nearby;
            }).when(spyWorld).getNearbyLivingEntities(any(Location.class), anyDouble(), anyDouble(),
                    anyDouble(), org.mockito.ArgumentMatchers.<java.util.function.Predicate<org.bukkit.entity.LivingEntity>>any());
        }

        /** 反射调 {@code executeSmash(player, data, fallDistance, landing)}。 */
        private void smash(double fallDistance, Location landing) {
            try {
                Method m = HammerListener.class.getDeclaredMethod(
                        "executeSmash", Player.class, PlayerData.class, double.class, Location.class);
                m.setAccessible(true);
                m.invoke(listener, player, data, fallDistance, landing);
            } catch (NoSuchMethodException e) {
                throw new AssertionError("executeSmash(Player, PlayerData, double, Location) 不存在；"
                        + "M17 要求落点作为显式参数传入，签名变更时请同步本测试", e);
            } catch (ReflectiveOperationException e) {
                throw new AssertionError("反射调用 executeSmash 失败", e);
            }
        }

        /** 玩家主手放一把真锤，并把蓄力态置为「已激活」。 */
        private void armHammer() {
            ItemStack hammer = listener.createHammer();
            hammer.setAmount(1);
            player.getInventory().setItemInMainHand(hammer);
            data.activateSmash(100.0, world.getGameTime());
        }

        /**
         * <b>M1</b>：猛击结算后坠落距离必须归零。
         *
         * <p>旧实现的豁免只写在 {@code onFallDamage} 里（{@code if (data.isSmashActive()) cancel}），
         * 而 {@code executeSmash} 的第四句就是 {@code deactivateSmash()}——vanilla 的 FALL 结算
         * 排在 {@code PlayerMoveEvent} 之后，届时 {@code isSmashActive()} 早已是 false，豁免永不命中：
         * 10 格≈7 点、20 格≈17 点，可致死并触发 {@code checkTeamWipe}。</p>
         *
         * <p><b>为什么断言 fallDistance 而不是 FALL 事件被取消：</b>事件侧的取消在本修复里
         * 不再是主路径（保留为兜底），而伤害量的唯一来源是 {@code fallDistance}；
         * 归零就是「这一摔不疼」的定义本身，也不依赖 MockBukkit 没有的原版伤害结算。</p>
         */
        @Test
        @DisplayName("★ M1：猛击结算把 fallDistance 归零（否则落地吃整段摔伤，可致死）")
        void smashClearsFallDistance() {
            armHammer();
            Location landing = new Location(spyWorld, 8, 60, 8);

            // 前置：模拟一路自由落体后进入结算那一刻的坠落距离
            player.setFallDistance(12.0f);
            assertTrue(player.getFallDistance() > 0f, "前置条件：坠落距离必须先是非零，否则本测试测不到清零");

            smash(12.0, landing);

            assertEquals(0.0f, player.getFallDistance(), 0.001f,
                    "★ 猛击落地必须把 fallDistance 归零。旧实现只靠 onFallDamage 的 isSmashActive() 豁免，"
                            + "而 deactivateSmash() 在同一个方法里先执行 —— 豁免永不命中，"
                            + "10 格约 7 点、20 格约 17 点，可致死并触发队伍全灭判负");

            // 对照：击退仍然照常施加（证明真的走完了结算，不是提前 return）
            assertTrue(player.getVelocity().getY() > 0,
                    "对照：猛击后玩家应被向上弹起；若这里不成立，说明 executeSmash 半途 return，"
                            + "上面那条断言其实什么都没证明");
        }

        /**
         * <b>M17</b>：AOE 圆心必须是 {@code event.getTo()}，不是 {@code player.getLocation()}。
         *
         * <p>{@code PlayerMoveEvent} 在 Paper 的 {@code absMoveTo} 之前派发，因此监听器执行时
         * 玩家实体仍站在移动<b>之前</b>的位置。终端速度下落每 tick 约 3.92 格，相对三档
         * 4.0 / 5.0 / 6.5 的半径已经足够偏出 —— 高层猛击会打空落点旁的怪、反而伤害飞过路径上的怪，
         * 粒子也出现在半空。</p>
         */
        @Test
        @DisplayName("★ M17：AOE 圆心取落点坐标，不取移动前的 player.getLocation()")
        void areaDamageIsCentredOnTheLandingPoint() {
            armHammer();
            // 玩家实体停在移动前的位置（Y=100，正是 onPlayerMove 派发时读到的那一个）
            player.teleport(new Location(spyWorld, 8, 100, 8));
            // 落点离得很远：终端速度下落一 tick 的距离量级（3.92 格）
            Location landing = new Location(spyWorld, 8, 96.08, 8);

            smash(4.0, landing);

            assertFalse(aoeCenters.isEmpty(), "AOE 必须真的查询过附近实体");
            Location center = aoeCenters.get(0);
            assertEquals(landing.getY(), center.getY(), 0.001,
                    "★ AOE 圆心必须是 event.getTo() 的 Y。旧实现传 player.getLocation()，"
                            + "而 PlayerMoveEvent 先于 absMoveTo 派发 —— 圆心会停在移动前 3.92 格高的地方，"
                            + "高层猛击因此打空落点旁的怪、打到飞过的路径上");
            assertEquals(landing.getX(), center.getX(), 0.001, "X 也必须取落点");
            assertEquals(landing.getZ(), center.getZ(), 0.001, "Z 也必须取落点");
        }

        /**
         * <b>L30</b>：实体与落点坐标重合时，击退向量必须是有限值。
         *
         * <p>{@code Vector#normalize()} 对零向量产出的三个分量全是 {@code NaN}，而
         * {@code CraftEntity#setVelocity} 会走 {@code checkFinite()} 抛
         * {@link IllegalArgumentException} —— 在 AOE 的 {@code for} 循环里意味着循环半途中止：
         * 靠前的实体吃伤害与击退，靠后的静默不吃。</p>
         *
         * <p><b>为什么用 mock 实体也能测：</b>Mockito 的 {@code setVelocity} 不会做有限性检查，
         * 所以旧实现在这里不抛异常 —— 但断言的是<b>写进去的值本身</b>。旧实现写的是 NaN，
         * 这条就红；新实现写的是有限数，这条才绿。这正好把「为什么会让循环中断」固定在数据上。</p>
         */
        @Test
        @DisplayName("★ L30：实体与落点重合时击退向量仍有限（旧实现是 NaN，会让 AOE 循环半途中止）")
        void knockbackStaysFiniteWhenEntitySitsOnTheImpactPoint() {
            armHammer();
            Location landing = new Location(spyWorld, 8, 60, 8);

            org.bukkit.entity.Zombie onThePoint = mock(org.bukkit.entity.Zombie.class);
            when(onThePoint.isValid()).thenReturn(true);
            when(onThePoint.isInvulnerable()).thenReturn(false);
            when(onThePoint.getLocation()).thenReturn(landing.clone());
            nearby = java.util.List.of(onThePoint);

            smash(4.0, landing);

            org.mockito.ArgumentCaptor<org.bukkit.util.Vector> applied =
                    org.mockito.ArgumentCaptor.forClass(org.bukkit.util.Vector.class);
            org.mockito.Mockito.verify(onThePoint, org.mockito.Mockito.atLeastOnce())
                    .setVelocity(applied.capture());
            org.bukkit.util.Vector velocity = applied.getValue();
            assertTrue(Double.isFinite(velocity.getX()) && Double.isFinite(velocity.getY())
                            && Double.isFinite(velocity.getZ()),
                    "★ 重合实体的击退向量必须是有限值，实际 " + velocity
                            + "。旧实现在这里对零向量调 normalize() 得到 NaN，"
                            + "CraftEntity#setVelocity 的 checkFinite() 会抛 IAE，AOE 循环随之半途中止");
        }
    }

    // ---------------------------------------------------------------- 6. 事件接线（M17/M1）

    /**
     * <b>M17 / M1 必须从 {@code PlayerMoveEvent} 走一遍，不能只测 {@code executeSmash} 的契约。</b>
     *
     * <p><b>为什么原来的三条用例不够：</b>它们是反射调
     * {@code executeSmash(player, data, fallDistance, landing)}，落点由<b>测试自己</b>传进去。
     * 于是「调用处传的是 {@code player.getLocation()} 还是 {@code event.getTo()}」完全没被测到 ——
     * 而 M17 的缺陷恰恰就在那一行。同理，M1 的 {@code setFallDistance(0f)} 藏在
     * {@code executeSmash} 内部，删除整条函数调用（或把 {@code onPlayerMove} 的落地分支改成另外
     * 一条路径）同样不会被发现。两条「每局必现」的修复，回归网只到方法契约层就截断了。</p>
     *
     * <p><b>怎么让 {@code onPlayerMove} 真的落地：</b>{@code isPlayerOnGround(player, to)} 先看
     * {@code player.isOnGround()}，否则查 {@code to} 下方 0.1 格的方块是否 solid。MockBukkit 的
     * {@code PlayerMock#isOnGround()} 恒为 false，所以在落点下方放一块实心方块 —— 这也是
     * 真实场景的形态（玩家踩在方块上）。</p>
     */
    @Nested
    @DisplayName("M17 / M1 的事件接线（onPlayerMove → executeSmash）")
    class MoveEventWiring {

        private org.bukkit.World spyWorld;
        private final java.util.List<Location> aoeCenters = new java.util.ArrayList<>();

        @BeforeEach
        void spyWorld() {
            when(plugin.getLanguageManager().getFor(any(Player.class), any(String.class), any(), any()))
                    .thenReturn("x");
            spyWorld = org.mockito.Mockito.spy(server.getWorld(WORLD));
            doNothingParticles(spyWorld);
            org.mockito.Mockito.doAnswer(invocation -> {
                aoeCenters.add(invocation.getArgument(0));
                return java.util.List.of();
            }).when(spyWorld).getNearbyLivingEntities(any(Location.class), anyDouble(), anyDouble(),
                    anyDouble(), org.mockito.ArgumentMatchers
                            .<java.util.function.Predicate<org.bukkit.entity.LivingEntity>>any());
            when(gameManager.getGameWorld()).thenReturn(spyWorld);
        }

        /** 三档特效用到的全部 {@code spawnParticle} 重载都要桩掉（MockBukkit 抛 Unimplemented）。 */
        private void doNothingParticles(org.bukkit.World world) {
            var stub = org.mockito.Mockito.doNothing();
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), any(Location.class), anyInt());
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), any(Location.class), anyInt(),
                    anyDouble(), anyDouble(), anyDouble());
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), any(Location.class), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble());
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt());
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt(),
                    anyDouble(), anyDouble(), anyDouble());
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble());
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), any(Location.class), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble(), any(Object.class));
            stub.when(world).spawnParticle(any(org.bukkit.Particle.class), anyDouble(), anyDouble(), anyDouble(), anyInt(),
                    anyDouble(), anyDouble(), anyDouble(), anyDouble(), any(Object.class));
        }

        /** 玩家主手放一把真锤，并从 Y=100 起手蓄力。 */
        private void armAt(double startY) {
            ItemStack hammer = listener.createHammer();
            hammer.setAmount(1);
            player.getInventory().setItemInMainHand(hammer);
            player.teleport(new Location(spyWorld, 8, startY, 8));
            data.activateSmash(startY, spyWorld.getGameTime());
        }

        /**
         * ★ M17：一次真实的「从 Y=100 下落到 Y=60」的移动事件，AOE 圆心必须是落点。
         *
         * <p>玩家实体停在移动<b>之前</b>的位置（Y=100）——这正是 Paper 在
         * {@code absMoveTo} 之前派发 {@code PlayerMoveEvent} 时的真实形态。旧实现把
         * {@code player.getLocation()} 传给 {@code applyAreaDamage}，圆心因此停在 40 格高的半空。</p>
         */
        @Test
        @DisplayName("★ M17：onPlayerMove 落地 → AOE 圆心取 event.getTo()，不是移动前的 getLocation()")
        void smashFromAMoveEventUsesTheDestinationAsCentre() {
            Location landing = new Location(spyWorld, 8, 60, 8);
            // 落点下方放实心方块，让 isPlayerOnGround(player, to) 为真
            spyWorld.getBlockAt(landing.clone().subtract(0, 1, 0)).setType(Material.STONE);
            armAt(100.0);

            Location from = new Location(spyWorld, 8, 99.0, 8);
            PlayerMoveEvent event = new PlayerMoveEvent(player, from, landing);
            assertTrue(event.hasChangedPosition(), "前置条件：事件必须被视为位置变化");
            // 前置：玩家实体仍站在移动前的 Y 上（onPlayerMove 读取到的就是它）
            assertEquals(100.0, player.getLocation().getY(), 0.001,
                    "前置条件：玩家必须仍站在移动之前的位置 —— 这就是 M17 的全部前提");

            listener.onPlayerMove(event);

            assertFalse(aoeCenters.isEmpty(),
                    "★ 落地必须真的走到 AOE。为空通常意味着 onPlayerMove 的落地分支被改道了 —— "
                            + "M1 的 setFallDistance(0f) 与 M17 的落点圆心都在那条分支里");
            assertEquals(landing.getY(), aoeCenters.get(0).getY(), 0.001,
                    "★ M17：圆心 Y 必须是 event.getTo()（" + landing.getY() + "），"
                            + "而不是移动前玩家实体所在的 " + player.getLocation().getY() + "。"
                            + "旧实现传 player.getLocation()，高层猛击因此打空落点旁的怪、"
                            + "打到飞过的路径上");
            assertEquals(landing.getX(), aoeCenters.get(0).getX(), 0.001);
            assertEquals(landing.getZ(), aoeCenters.get(0).getZ(), 0.001);
        }

        /**
         * ★ M1：同一条事件路径上，结算之后坠落距离必须归零。
         *
         * <p>与上一条的区别是「测什么」：M17 守落点几何，M1 守那一次
         * {@code player.setFallDistance(0f)}。删掉它（或删掉整条 {@code executeSmash} 调用）
         * 会在这里变红 —— 而落地瞬间剩下的 {@code fallDistance} 就是 vanilla FALL 结算
         * 完整打给玩家的伤害，10 格≈7 点、20 格≈17 点，可致死并触发全灭判负。</p>
         */
        @Test
        @DisplayName("★ M1：onPlayerMove 结算后 fallDistance 归零（否则落地吃整段摔伤）")
        void smashFromAMoveEventClearsFallDistance() {
            Location landing = new Location(spyWorld, 8, 60, 8);
            spyWorld.getBlockAt(landing.clone().subtract(0, 1, 0)).setType(Material.STONE);
            armAt(100.0);
            // 模拟一路自由落体到此刻：vanilla 维护的坠落距离
            player.setFallDistance(40.0f);
            assertTrue(player.getFallDistance() > 0f, "前置条件：坠落距离必须非零，否则测不到清零");

            listener.onPlayerMove(new PlayerMoveEvent(player, new Location(spyWorld, 8, 99.0, 8), landing));

            assertEquals(0.0f, player.getFallDistance(), 0.001f,
                    "★ M1：落地结算必须把 fallDistance 归零。旧实现只靠 onFallDamage 在 "
                            + "isSmashActive() 时取消，而 deactivateSmash() 在同一个方法里先执行 —— "
                            + "豁免永不命中，40 格下落的摔伤会原样结算（可现在 60 的 Y 上一路摔下来）");
            // 对照：真的走完了结算（玩家被弹起），不是提前 return
            assertTrue(player.getVelocity().getY() > 0,
                    "对照：猛击后玩家应被向上弹起；若这里不成立，说明落地结算半途 return，"
                            + "上一条断言其实什么都没证明");
        }
    }

    // ---------------------------------------------------------------- 5. 共享击退方向

    /**
     * {@link Knockback#awayFrom} 的契约。
     *
     * <p>这是 L30 修复的<b>本体</b>：把「可能为零的向量取方向」这个动作收敛到一处，
     * 让锤子与烈焰蛋不可能再各自漂移（烈焰蛋早就有守卫，锤子没有，这就是它们分歧的证明）。
     * 直接测它而不是只测两个调用方，是因为调用方各自的退化处理（锤子覆盖 Y、烈焰蛋走垂直分支）
     * 会掩盖「方向本身是不是 NaN」。</p>
     */
    @Nested
    @DisplayName("Knockback.awayFrom（L30 的共享守卫）")
    class SharedKnockback {

        private final Location center = new Location(null, 0, 64, 0);

        @Test
        @DisplayName("两坐标重合 → 零向量，且三个分量都不是 NaN")
        void coincidentPointsYieldZeroVector() {
            org.bukkit.util.Vector away = Knockback.awayFrom(center, center.clone());
            assertTrue(Double.isFinite(away.getX()) && Double.isFinite(away.getY())
                            && Double.isFinite(away.getZ()),
                    "重合点必须得到有限的零向量，实际 " + away
                            + "。Vector#normalize() 对零向量产 NaN，正是 L30 的根因");
            assertEquals(0.0, away.lengthSquared(), 1e-12, "退化结果就是原点的零向量");
        }

        @Test
        @DisplayName("近到无法定方向（<1e-3 格）也走零向量，不给浮点噪声当方向")
        void nearlyCoincidentPointsAlsoYieldZeroVector() {
            Location almost = center.clone().add(1e-5, 0, 0);
            assertEquals(0.0, Knockback.awayFrom(center, almost).lengthSquared(), 1e-12,
                    "1e-3 格以内的两点在任何实体碰撞箱内都不构成有意义的方向，应统一走退化分支");
        }

        @Test
        @DisplayName("正常间距 → 单位向量，方向由 from 指向 to")
        void normalSpacingYieldsUnitVectorPointingAway() {
            Location east = center.clone().add(2.0, 0, 0);
            org.bukkit.util.Vector away = Knockback.awayFrom(center, east);
            assertEquals(1.0, away.length(), 1e-9, "非退化情形必须归一化");
            assertEquals(1.0, away.getX(), 1e-9, "方向应为 +X（to 在 from 的东侧）");

            // 反向：顺序颠倒必须得到相反方向，否则「推开」会变成「吸过来」
            assertEquals(-1.0, Knockback.awayFrom(east, center).getX(), 1e-9,
                    "参数顺序颠倒必须得到相反方向 —— 调用方一处传 (落点, 实体)、一处传 (实体, 爆点)，"
                            + "写反就会把玩家吸向爆心");
        }

        @Test
        @DisplayName("null 参数不抛异常，返回零向量")
        void nullArgumentsAreSafe() {
            assertEquals(0.0, Knockback.awayFrom(null, center).lengthSquared(), 1e-12);
            assertEquals(0.0, Knockback.awayFrom(center, null).lengthSquared(), 1e-12);
        }
    }
}
