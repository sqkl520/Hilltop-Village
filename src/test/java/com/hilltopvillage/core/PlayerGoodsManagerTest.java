package com.hilltopvillage.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockbukkit.mockbukkit.entity.PlayerMock;

import com.hilltopvillage.testsupport.BareHost;
import com.hilltopvillage.testsupport.MockBukkitTestBase;

/**
 * {@link PlayerGoodsManager} 的「进竞技场前快照 / 离场归还」契约测试。
 *
 * <p>本类守的是<b>整个插件里最贵的一类缺陷：玩家物品永久丢失</b>。
 * 前一轮修掉的高危 bug 是 {@code restore()} 先把快照从 {@code goods} 移除、再把内容写回背包 ——
 * 中途任何一个 Bukkit 调用抛出，唯一的快照副本与玩家背包会同时消失，没有任何补偿路径。
 * 现在的实现是 {@code get()} 读快照 → 全部写回成功 → 才 {@code remove()}。</p>
 *
 * <p><b>夹具为什么这么写</b>：MockBukkit 4.45.0 的
 * {@code PlayerInventoryMock#setArmorContents(null)} 会抛
 * {@code NullPointerException: ItemStack was null}（真实 Bukkit 允许 null = 清空盔甲）。
 * 生产代码 {@code clearInventory()} 正是传 {@code null}，因此必须 spy 一份
 * {@link PlayerInventory} 把该方法置为 no-op，否则 {@code save()}/{@code restore()} 根本跑不到
 * 被断言的那几行 —— 那样写出来的测试是假绿。</p>
 *
 * <p>{@code lastSmashY} 式的"顺手记一笔"不在本类，本类只关心快照的生命周期。</p>
 */
class PlayerGoodsManagerTest extends MockBukkitTestBase {

    private BareHost host;
    private PlayerGoodsManager manager;
    private PlayerMock rawPlayer;
    private Player player;
    private PlayerInventory inventory;

    /** 让注入的 {@code setExp} 失败可以开关，以便「失败 → 重试成功」两步走。 */
    private final AtomicBoolean failOnSetExp = new AtomicBoolean(false);

    @BeforeEach
    void setUp() {
        host = loadBareHost();
        manager = new PlayerGoodsManager(host);

        rawPlayer = server.addPlayer("GoodsHolder");
        PlayerInventory realInventory = rawPlayer.getInventory();

        // B-4：MockBukkit 的 setArmorContents(null) 会 NPE，而生产代码 clearInventory() 就传 null。
        inventory = spy(realInventory);
        doNothing().when(inventory).setArmorContents(any());
        // 兜底：mock 端 getItemInOffHand() 可能返回 null，生产代码会直接 .clone()
        doReturn(new ItemStack(Material.AIR)).when(inventory).getItemInOffHand();

        player = spy(rawPlayer);
        doReturn(inventory).when(player).getInventory();
        // setExp 既要做「注入失败」的开关，又要在正常情况下真的写进去 —— 因此
        // 非失败分支必须 callRealMethod()，否则 restore 的 setExp 变成空操作，
        // 「经验是否归还」这条断言会永久为假（假红/假绿两个方向都会踩）。
        doAnswer(invocation -> {
            if (failOnSetExp.get()) {
                throw new IllegalStateException("injected mid-restore failure (test)");
            }
            return invocation.callRealMethod();
        }).when(player).setExp(anyFloat());
    }

    /** 往玩家背包第 0 格放一份物品。 */
    private void giveItem(Material material, int amount) {
        inventory.setItem(0, new ItemStack(material, amount));
    }

    /** 读第 0 格物品；空格返回 null。 */
    private ItemStack slotZero() {
        ItemStack item = inventory.getContents()[0];
        return item == null || item.getType() == Material.AIR ? null : item;
    }

    // ------------------------------------------------------------------ L18

    /**
     * <b>L18：快照的落盘形状必须是「36 主背包 + 4 盔甲（armor 段）+ 1 副手」。</b>
     *
     * <p><b>缺陷原貌：</b>{@code snapshot.contents = getContents().clone()} 拿到的是
     * <b>41</b> 格（36 主背包 + 4 盔甲 + 1 副手），而 javadoc 声称 {@link #writeItems} 只序列化
     * 主背包段。实际写出时 36..39（盔甲）也进了 {@code contents} 段，与 {@code armor} 段重复 ——
     * 磁盘上同一件盔甲两份。读回时 {@code readItems(..., 36)} 按 36 截断，那 5 格被静默丢掉，
     * {@code restore} 的「三写顺序补回」因此无米下锅。</p>
     *
     * <p><b>为什么用「读 buildYaml 的键集合」而不是「重启后再归还」：</b>MockBukkit 的
     * {@code ItemStack} 序列化产物（{@code ItemStackMirror}）无法被 snakeyaml 反序列化回对象，
     * 任何「真的落盘再读回」的用例都会在 {@code loadFromString} 抛出与本案无关的 YAMLException。
     * 而 L18 的判据恰好完全落在<b>写侧的形状</b>上（哪些槽位进了哪个段），
     * 于是直接检查序列化结果即可，且比重启往返更精确地点名缺陷。</p>
     */
    @Test
    @DisplayName("★ L18：contents 段只含 36 个主背包槽，盔甲在 armor 段、副手在 off-hand 键")
    void snapshotShapeIsThirtySixPlusFourPlusOne() throws Exception {
        giveItem(Material.DIAMOND, 7);
        inventory.setItem(36, new ItemStack(Material.DIAMOND_HELMET));
        inventory.setItem(40, new ItemStack(Material.SHIELD));

        assertTrue(manager.save(player), "save 应新建快照");

        org.bukkit.configuration.file.YamlConfiguration yaml = builtYaml();
        String base = "players." + player.getUniqueId();

        for (int slot = 36; slot <= 40; slot++) {
            assertFalse(yaml.contains(base + ".contents." + slot),
                    "★ L18：contents 段出现了槽位 " + slot + "。"
                            + "36..39 是盔甲、40 是副手，它们各有自己的段/键。"
                            + "旧实现取 getContents()（41 格）整份写进 contents，"
                            + "造成「同一件盔甲存两份」且读回时按 36 截断、后 5 格被静默丢弃");
        }
        assertTrue(yaml.contains(base + ".contents.0"), "主背包第 0 格必须仍在 contents 段里");
        assertEquals(Material.DIAMOND_HELMET,
                ((ItemStack) yaml.get(base + ".armor.0")).getType(),
                "盔甲必须落在 armor 段（唯一权威位置）");
        assertNotNull(yaml.get(base + ".off-hand"),
                "副手必须落在 off-hand 键");

        // 读侧：按 36 / 4 截断重建 —— contents 段里的槽位下标必须全部 < 36
        assertEquals(List.of(0), itemSlots(yaml.getConfigurationSection(base + ".contents")),
                "contents 段只应有那 1 件钻石（槽位 0）。它不是「整份 41 格」——"
                        + "旧实现会把盔甲 4 格一起塞进来（槽位 36..39 出现在这里）");
        assertEquals(List.of(0), itemSlots(yaml.getConfigurationSection(base + ".armor")),
                "armor 段恰好只有那 1 件头盔（槽位 0）");
    }

    /**
     * <b>L18 的另一半：{@code restore} 的三写顺序是载荷性的（
     * {@code setContents → setArmorContents → setItemInOffHand}）。</b>
     *
     * <p>为什么必须单独钉：{@code setContents(array36)} 会把 36..40 号槽（盔甲 + 副手）一并清空，
     * 所以「先写盔甲再写 contents」会让玩家<b>每次离场都丢盔甲与副手</b>。这是一个纯粹靠顺序
     * 成立的实现，而顺序最容易被「整理代码」的人顺手改掉。判据是
     * {@link PlayerInventory#setContents} / {@link PlayerInventory#setArmorContents} 的<b>调用先后</b>：
     * 在每次 {@code setContents} 的记录点上看盔甲槽当前是什么值。</p>
     */
    @Test
    @DisplayName("★ L18：restore 必须在 setContents 之后才写盔甲（顺序颠倒 = 每次离场丢盔甲）")
    void restoreWritesContentsBeforeArmor() {
        giveItem(Material.DIAMOND, 7);
        inventory.setItem(36, new ItemStack(Material.DIAMOND_HELMET));
        assertTrue(manager.save(player), "save 应新建快照");

        List<String> order = new java.util.ArrayList<>();
        // 用 doAnswer 包住已有 spy：不调用真实实现（MockBukkit 的 setContents 会顺手清盔甲槽，
        // 而我们要观察的正是「谁先谁后」，不是它清没清）。
        doAnswer(invocation -> {
            order.add("contents");
            return null;
        }).when(inventory).setContents(any(ItemStack[].class));
        doAnswer(invocation -> {
            order.add("armor");
            return null;
        }).when(inventory).setArmorContents(any(ItemStack[].class));

        assertTrue(manager.restore(player), "restore 应成功");

        assertEquals(List.of("contents", "armor"), order,
                "★ 三写顺序必须是 setContents → setArmorContents → setItemInOffHand。"
                        + "setContents(array36) 会清空 36..40（盔甲 + 副手），所以它必须排在最前、"
                        + "由后两次写补回；顺序一颠倒，玩家每次离场都丢盔甲与副手。实际：" + order);
    }

    /** 反射调私有的 {@code buildYaml()}：拿到的就是即将落盘的那份 YAML。 */
    private org.bukkit.configuration.file.YamlConfiguration builtYaml() throws Exception {
        java.lang.reflect.Method method = PlayerGoodsManager.class.getDeclaredMethod("buildYaml");
        method.setAccessible(true);
        return (org.bukkit.configuration.file.YamlConfiguration) method.invoke(manager);
    }

    /** 一个按槽位索引存储的段里出现的槽位下标（升序）。 */
    private static List<Integer> itemSlots(org.bukkit.configuration.ConfigurationSection section) {
        assertNotNull(section, "段必须存在");
        return section.getKeys(false).stream().map(Integer::parseInt).sorted().toList();
    }

    // ------------------------------------------------------------------ W1-C

    /**
     * <b>W1-C / CF11：SEVERE 里点名的隔离文件必须真的存在。</b>
     *
     * <p>缺陷原貌：{@code loadFromDisk()} 的解析失败分支打印
     * {@code FILE_NAME + ".corrupt"}（{@code player-goods.yml.corrupt}），而
     * {@code quarantineCorruptFile()} 走 {@code YamlFiles.quarantinedCopy}，
     * 真实落点永远是 {@code <name>.corrupt.<yyyyMMdd-HHmmss-SSS>}。固定名在任何代码路径下
     * 都不会被创建 —— 管理员照提示去恢复只会一无所获。</p>
     *
     * <p>判别方式：从日志里抠出文件名，再去数据目录断言它是真实文件。
     * 只断言「日志含 .corrupt」的旧写法对固定名同样通过。</p>
     */
    @Test
    @DisplayName("★ W1-C：SEVERE 点名的隔离文件必须真实存在（player-goods.yml.corrupt 从不产生）")
    void quarantineLogNamesAFileThatActuallyExists() throws Exception {
        new PlayerGoodsManager(host);            // 先建一次，确保 dataFolder 就绪
        java.io.File goodsFile = new java.io.File(host.getDataFolder(), "player-goods.yml");
        // 解析必然失败：`name: [unclosed` 让 snakeyaml 直接抛
        MockBukkitTestBase.TestPaths.write(goodsFile, "players:\n  550e8400-e29b-41d4-a716-446655440000:\n"
                + "    player-name: [unclosed\n");
        var logs = attachLogCapture(host.getLogger());

        new PlayerGoodsManager(host);

        String severe = logs.lines().stream()
                .filter(line -> line.startsWith("SEVERE|") && line.contains("could not be parsed"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("应有一条「解析失败」的 SEVERE；实际：" + logs.lines()));
        String named = quarantineFileNameFrom(severe);
        assertNotNull(named, "SEVERE 里必须点名隔离后的文件名；实际：" + severe);

        assertTrue(new java.io.File(host.getDataFolder(), named).isFile(),
                "★ W1-C：日志说「renamed to " + named + "」，但数据目录里没有这个文件。"
                        + "旧实现打印的固定名 player-goods.yml.corrupt 正是这种从不产生的提示。实际文件："
                        + java.util.Arrays.toString(host.getDataFolder().list()));
        assertEquals(named, com.hilltopvillage.util.YamlFiles.newestQuarantinedCopy(goodsFile).getName(),
                "提示里点名的必须是「最新一份隔离现场」，两者必须同名");
    }

    /** 从 {@code renamed to <name> (...)} 里抠出文件名；抠不到返回 null。 */
    private static String quarantineFileNameFrom(String line) {
        String marker = "renamed to ";
        int start = line.indexOf(marker);
        if (start < 0) return null;
        start += marker.length();
        int end = start;
        while (end < line.length() && !Character.isWhitespace(line.charAt(end))
                && line.charAt(end) != '(' && line.charAt(end) != ';') {
            end++;
        }
        return end > start ? line.substring(start, end) : null;
    }

    // ------------------------------------------------------------------ (a)

    @Test
    @DisplayName("(a) save → restore 完整往返，物品原样归还")
    void saveThenRestoreRoundTrips() {
        giveItem(Material.DIAMOND, 7);
        // 注意：Mockito spy 是「拷贝字段」而非「委托代理」，因此在 spy 上设状态、
        // 也从 spy 上读状态 —— 读写 rawPlayer 只会碰到一份不再被生产代码使用的副本。
        player.setLevel(12);
        player.setExp(0.5f);

        assertTrue(manager.save(player), "首次 save 应新建快照并返回 true");
        assertTrue(manager.has(player), "save 后必须持有快照");
        assertEquals(null, slotZero(), "save 必须清空背包，否则玩家带着原物品进竞技场");
        assertEquals(0, player.getLevel(), "save 必须清零等级");

        assertTrue(manager.restore(player), "restore 应返回 true");
        ItemStack restored = slotZero();
        assertNotNull(restored, "restore 没有把物品写回背包 —— 这就是物品丢失");
        assertEquals(Material.DIAMOND, restored.getType());
        assertEquals(7, restored.getAmount());
        assertEquals(12, player.getLevel(), "等级未归还");
        assertEquals(0.5f, player.getExp(), 1e-6, "经验未归还");
        assertFalse(manager.has(player), "restore 成功后快照必须被消费掉");
    }

    // ------------------------------------------------------------------ (b)

    @Test
    @DisplayName("(b) 快照只被消费一次：归还后再次 restore 返回 false 且不动背包")
    void snapshotConsumedExactlyOnce() {
        giveItem(Material.EMERALD, 4);
        manager.save(player);

        assertTrue(manager.restore(player));

        assertFalse(manager.has(player), "首次归还后不应再持有快照");
        assertTrue(manager.pendingUuids().isEmpty(), "归还后待还清单必须为空：" + manager.pendingUuids());

        // 二次归还：必须走 null 快照的快速失败分支，不能重复发一份物品
        assertFalse(manager.restore(player), "第二次 restore 必须返回 false（快照已消费）");
        ItemStack after = slotZero();
        assertNotNull(after, "背包不该被第二次 restore 清空");
        assertEquals(4, after.getAmount(), "物品不该被二次归还放大成 8 个");
    }

    @Test
    @DisplayName("(c) 无快照时 restore 返回 false，且完全不碰背包")
    void restoreWithoutSnapshotIsNoOp() {
        giveItem(Material.GOLD_INGOT, 3);
        assertFalse(manager.restore(player), "无快照必须返回 false");
        ItemStack untouched = slotZero();
        assertNotNull(untouched, "无快照时 restore 不得清空背包");
        assertEquals(Material.GOLD_INGOT, untouched.getType());
        assertEquals(3, untouched.getAmount());
    }

    // ------------------------------------------------------------------ (c')

    @Test
    @DisplayName("(c') restore 中途抛异常时快照必须存活，且重试能成功归还")
    void snapshotSurvivesMidRestoreException() {
        giveItem(Material.DIAMOND, 7);
        manager.save(player);

        failOnSetExp.set(true);
        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> manager.restore(player),
                "注入的 setExp 异常必须原样上抛，不能被吞掉");
        assertTrue(thrown.getMessage().contains("injected mid-restore"),
                "抛出的不是注入的那个异常，测试夹具失效：" + thrown.getMessage());

        // 核心断言：写回失败时快照必须还在内存里。旧实现（先 remove 再写回）此处为 false，
        // 玩家的 7 个钻石从此既不在背包、也没有快照 —— 永久丢失。
        assertTrue(manager.has(player),
                "restore 中途失败后快照被销毁 —— 玩家物品永久丢失（这正是本轮要守的 bug）");
        assertTrue(manager.pendingUuids().contains(player.getUniqueId()),
                "待还清单里必须仍有该玩家：" + manager.pendingUuids());

        // 重试路径必须真的可用（快照存活才有意义）
        failOnSetExp.set(false);
        assertTrue(manager.restore(player), "异常消除后重试归还必须成功");
        ItemStack restored = slotZero();
        assertNotNull(restored, "重试归还后背包仍为空");
        assertEquals(Material.DIAMOND, restored.getType());
        assertEquals(7, restored.getAmount());
        assertFalse(manager.has(player), "重试成功后快照必须被消费");
    }

    // ------------------------------------------------------------------ (d)

    @Test
    @DisplayName("(d) 二次 save 不覆盖原始快照")
    void doubleSaveKeepsOriginalSnapshot() {
        giveItem(Material.DIAMOND, 3);
        assertTrue(manager.save(player), "首次 save 应成功");

        // 玩家在本局里获得了别的东西，再次触发 save（例如重连 / 重复加入）
        inventory.clear();
        giveItem(Material.COAL, 9);
        assertFalse(manager.save(player), "已有快照时 save 必须返回 false（明确未新建）");
        assertEquals(null, slotZero(), "二次 save 仍应清空当前背包");

        assertTrue(manager.restore(player));
        ItemStack restored = slotZero();
        assertNotNull(restored, "原始快照丢失");
        assertEquals(Material.DIAMOND, restored.getType(),
                "归还的是本局捡到的煤，而不是进竞技场前的钻石 —— 原始快照被覆盖了");
        assertEquals(3, restored.getAmount());
    }

    @Test
    @DisplayName("(d') 二次 save 返回 false 时也不改变快照数量")
    void doubleSaveDoesNotDuplicateSnapshot() {
        giveItem(Material.DIAMOND, 1);
        manager.save(player);
        manager.save(player);
        manager.save(player);
        assertEquals(1, manager.pendingUuids().size(),
                "重复 save 产生了多份快照：" + manager.pendingUuids());
    }

    /**
     * <b>L18 的第三半：副手物品必须真的被写回。</b>
     *
     * <p>为什么单独钉：上面那条顺序测试只断言了 {@code setContents} 与 {@code setArmorContents}
     * 的先后，<b>从未断言 {@code setItemInOffHand}</b> —— 方法名里写了它，断言里没有。
     * 实测变异：把生产代码里整个 {@code if (snapshot.offHand != null) { setItemInOffHand(...) }}
     * 块删掉，全套 1103 项测试<b>依然全绿</b>。而后果是玩家每次离场都永久丢失副手物品 ——
     * 盾牌、不死图腾这类东西就放在副手。</p>
     *
     * <p>判据不能用「读回来 inventory 的副手槽」：MockBukkit 的 setContents 会清空该槽，
     * 真实写回与否取决于生产代码是否显式重建。这里直接监视调用本身。</p>
     */
    @Test
    @DisplayName("★ L18：restore 必须把副手物品写回去（不写 = 每次离场永久丢副手）")
    void restoreWritesOffHandItem() {
        ItemStack totem = new ItemStack(Material.TOTEM_OF_UNDYING);
        doReturn(totem.clone()).when(inventory).getItemInOffHand();
        giveItem(Material.DIAMOND, 3);
        assertTrue(manager.save(player), "save 应新建快照");

        java.util.List<ItemStack> offHandWrites = new java.util.ArrayList<>();
        doAnswer(invocation -> {
            offHandWrites.add(invocation.getArgument(0));
            return null;
        }).when(inventory).setItemInOffHand(any(ItemStack.class));

        assertTrue(manager.restore(player), "restore 应成功");

        assertEquals(1, offHandWrites.size(),
                "★ restore 必须恰好写一次副手槽。这里若为 0，说明生产代码里那段 "
                        + "setItemInOffHand 被删了或绕过了 —— 玩家每次离场会永久丢失副手物品");
        assertNotNull(offHandWrites.get(0), "写回的副手物品不该是 null");
        assertEquals(Material.TOTEM_OF_UNDYING, offHandWrites.get(0).getType(),
                "写回的必须是快照里那件副手物品，而不是别的东西");
    }
}
