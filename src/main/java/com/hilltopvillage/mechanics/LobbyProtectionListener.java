package com.hilltopvillage.mechanics;

import com.hilltopvillage.HilltopVillagePlugin;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.block.Block;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.weather.WeatherChangeEvent;

import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 大厅世界保护（对应 BedWars1058 的 MULTIARENA 大厅保护）。
 *
 * <p>大厅内的破坏、放置、伤害、饥饿、天气、掉落物、爆炸、容器交互全部被阻止；
 * 管理员可通过 {@code /hilltop build} 开启建造模式豁免（用于整修大厅）。</p>
 *
 * <p>只作用于大厅世界，竞技场世界不受影响。</p>
 */
public class LobbyProtectionListener implements Listener {

    /** 掉落到该 Y 值以下时传送回大厅出生点 */
    private static final double VOID_Y_THRESHOLD = 0.0;

    private final HilltopVillagePlugin plugin;
    /** 建造模式（豁免大厅保护的管理员） */
    private final Set<UUID> buildMode = ConcurrentHashMap.newKeySet();

    public LobbyProtectionListener(HilltopVillagePlugin plugin) {
        this.plugin = plugin;
    }

    /** 切换建造模式，返回切换后的状态 */
    public boolean toggleBuildMode(Player player) {
        UUID uuid = player.getUniqueId();
        if (buildMode.remove(uuid)) {
            plugin.getLanguageManager().send(player, "build-mode-off");
            return false;
        }
        buildMode.add(uuid);
        plugin.getLanguageManager().send(player, "build-mode-on");
        return true;
    }

    public boolean isBuildMode(Player player) {
        return buildMode.contains(player.getUniqueId());
    }

    /**
     * 退出清理入口：摘掉离玩家的建造模式标记。
     *
     * <p>buildMode 是纯内存的会话态，退出即失效 —— 管理员重进后需重新 /hilltop build。
     * 与 hammerListener / fireballListener 的 cleanupPlayer 同一种写法，
     * 由主类的 onPlayerQuit 统一调用。</p>
     */
    public void cleanupPlayer(Player player) {
        buildMode.remove(player.getUniqueId());
    }

    /** 玩家是否处于大厅世界 */
    private boolean inLobby(Entity entity) {
        if (entity == null || entity.getWorld() == null) return false;
        return plugin.getMultiArenaManager().isLobbyWorld(entity.getWorld().getName());
    }

    /** 方块是否位于大厅世界 */
    private boolean inLobby(Block block) {
        if (block == null || block.getWorld() == null) return false;
        return plugin.getMultiArenaManager().isLobbyWorld(block.getWorld().getName());
    }

    /** 是否应放行（建造模式 / 非大厅） */
    private boolean exempt(Player player) {
        return player == null || !inLobby(player) || isBuildMode(player);
    }

    private void deny(Player player) {
        plugin.getLanguageManager().send(player, "lobby-protected");
    }

    /* ========== 方块 ========== */

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBreak(BlockBreakEvent event) {
        if (exempt(event.getPlayer())) return;
        event.setCancelled(true);
        deny(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockPlace(BlockPlaceEvent event) {
        if (exempt(event.getPlayer())) return;
        event.setCancelled(true);
        deny(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent event) {
        if (exempt(event.getPlayer())) return;
        event.setCancelled(true);
        deny(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent event) {
        if (exempt(event.getPlayer())) return;
        event.setCancelled(true);
        deny(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent event) {
        if (!inLobby(event.getEntity())) return;
        event.blockList().clear();
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent event) {
        if (!inLobby(event.getBlock())) return;
        event.blockList().clear();
        event.setCancelled(true);
    }

    /**
     * P2-22：大厅内禁止引燃（打火石 / 火焰蔓延 / 闪电 / 劫掠者 / 火球等一切来源）。
     *
     * <p>火一旦点燃就会蔓延烧毁装饰方块，而大厅不在 {@code MapRestoreManager} 的回滚范围内，
     * 烧毁不可恢复。建造模式的管理员豁免（用 {@code /hilltop build} 整修大厅时可能需要试点火）；
     * 自然引燃（{@code event.getPlayer() == null}，如闪电/烈焰人）不给豁免，直接拦。</p>
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockIgnite(BlockIgniteEvent event) {
        if (!inLobby(event.getBlock())) return;
        Player igniter = event.getPlayer();
        if (igniter != null && isBuildMode(igniter)) return;
        event.setCancelled(true);
    }

    /**
     * P2-22：大厅内禁止火焰烧毁方块。
     *
     * <p>{@link BlockBurnEvent} 不携带玩家（火可能由自然因素蔓延而来），只按世界判定；
     * 建造模式的豁免不适用于本事件，但点火入口已在 {@link #onBlockIgnite} 拦下，
     * 建造模式下也点不出新火。对已存在的火（如插件异常残留）依然兜底。</p>
     */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockBurn(BlockBurnEvent event) {
        if (!inLobby(event.getBlock())) return;
        event.setCancelled(true);
    }

    /* ========== 伤害 ========== */

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDamage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (!inLobby(player)) return;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHunger(FoodLevelChangeEvent event) {
        if (!(event.getEntity() instanceof Player player)) return;
        if (!inLobby(player)) return;
        event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onWeatherChange(WeatherChangeEvent event) {
        if (!plugin.getMultiArenaManager().isLobbyWorld(event.getWorld().getName())) return;
        // 大厅禁止下雨
        if (event.toWeatherState()) {
            event.setCancelled(true);
        }
    }

    /* ========== 交互 / 掉落物 ========== */

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDropItem(PlayerDropItemEvent event) {
        if (exempt(event.getPlayer())) return;
        event.setCancelled(true);
    }

    /** 阻止大厅内打开容器（工作台/箱子/熔炉等） */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        if (event.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        if (exempt(event.getPlayer())) return;

        Block block = event.getClickedBlock();
        if (block == null) return;

        Material type = block.getType();
        if (type.isInteractable() && !isHarmless(type)) {
            event.setCancelled(true);
            deny(event.getPlayer());
        }
    }

    /**
     * 允许交互的无害方块。
     *
     * <p><b>M5：为什么门 / 活板门 / 栅栏门 / 日光探测器必须在这里。</b>
     * {@code onInteract} 的判据是 {@code type.isInteractable() && !isHarmless(type)}，
     * 而 {@code DoorBlock} / {@code TrapDoorBlock} / {@code FenceGateBlock} /
     * {@code DaylightDetectorBlock} 都实现了与 {@code USE_WITHOUT_ITEM_ARGS} 参数签名完全匹配的
     * {@code useWithoutItem(...)}，因此 {@link Material#isInteractable()} 对它们全部为 true。
     * 旧白名单只有拉杆与按钮，于是玩家在大厅里随手开一扇装饰门就会被取消动作并收到
     * 「你不能在这里这么做」——作用域限大厅世界（{@code exempt()} 对非大厅放行），但仍是
     * 每局都碰得到的误报。这些类型只会改变自己的开合/反相状态，不打开 GUI、不产生物品、
     * 不动其它方块，属于「无害装饰」。</p>
     *
     * <p><b>为什么用 Tag 而不是逐条枚举：</b>门类材料的枚举会随每个版本新增木材/铜氧化态
     * 而漂移（1.21.4 已从 13 种木材涨到含铜门在内 21 种），漏一个就退回同一 bug；而漏掉的
     * 那一个通常正是新版本最多人用的。{@code Tag.DOORS} / {@code TRAPDOORS} / {@code FENCE_GATES}
     * 由服务端数据包定义，天然跟随版本。按钮从枚举改为 {@code Tag.BUTTONS} 同理
     * （{@code Tags.BUTTONS} = 木质 + 石质，涵盖旧清单里的全部 14 种）。</p>
     *
     * <p>注意<b>不能</b>改成「敏感类型黑名单」：{@code isInteractable()} 还对箱子、熔炉、工作台、
     * 铁砧、附魔台、酿造台、告示牌、床、重生锚等为 true，漏列即等于在大厅里开放容器与方块改写；
     * 白名单的失败方向是「多拦一个装饰」，黑名单的失败方向是「放行一个能改地图的方块」。</p>
     */
    private boolean isHarmless(Material type) {
        if (isTagged(Tag.DOORS, type) || isTagged(Tag.TRAPDOORS, type)
                || isTagged(Tag.FENCE_GATES, type) || isTagged(Tag.BUTTONS, type)) {
            return true;
        }
        return type == Material.LEVER || type == Material.DAYLIGHT_DETECTOR;
    }

    /**
     * 空安全的 tag 查询。
     *
     * <p>正常运行时这些静态 tag 一定非 null（服务端启动时由数据包注册）；但 tag 的解析依赖
     * 世界/数据包已就绪，测试与极早期调用方未必满足。返回 false 即「不在白名单」——
     * 也就是退回旧行为（拦住），这是本方法唯一安全的默认方向。</p>
     */
    private static boolean isTagged(Tag<Material> tag, Material type) {
        return tag != null && type != null && tag.isTagged(type);
    }

    /** 阻止大厅内操作盔甲架 / 物品展示框 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onInteractEntity(PlayerInteractEntityEvent event) {
        Entity target = event.getRightClicked();
        if (!(target instanceof ArmorStand) && !(target instanceof ItemFrame)) return;
        if (exempt(event.getPlayer())) return;
        event.setCancelled(true);
    }

    /** 阻止大厅内伤害盔甲架 / 展示框 / 商店村民（无论伤害来源是玩家、生物还是环境） */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityDamage(org.bukkit.event.entity.EntityDamageByEntityEvent event) {
        Entity victim = event.getEntity();
        if (!(victim instanceof ArmorStand) && !(victim instanceof ItemFrame)
                && !(victim instanceof Villager)) return;
        // 按受害实体所在世界判定：竞技场内的村民必须照常被怪物攻击（核心玩法），
        // 不能因为受害类型在大厅受保护就被一并拦下。
        if (!inLobby(victim)) return;
        // 玩家伤害源保留建造模式豁免；非玩家伤害源（生物近战 / 箭 / 火焰 / 岩浆 / 仙人掌）
        // 无豁免可言，一律拦下——否则大厅装饰会被生物或环境破坏，而大厅不在回滚范围内。
        if (event.getDamager() instanceof Player player && exempt(player)) return;
        event.setCancelled(true);
    }

    /* ========== 虚空保护 ========== */

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        // 先做最廉价的 Y 轴判断：99.99% 的移动事件都远高于 0，
        // 可整段跳过 inLobby() → isLobbyWorld() → getString("lobby.world") + getWorld(toLowerCase)
        Location to = event.getTo();
        if (to == null || to.getY() > VOID_Y_THRESHOLD) return;

        Player player = event.getPlayer();
        if (!inLobby(player)) return;

        Location lobby = plugin.getMultiArenaManager().getLobbySpawn();
        if (lobby != null) {
            player.teleport(lobby);
        } else {
            player.teleport(player.getWorld().getSpawnLocation());
        }
        player.setFallDistance(0f);
    }
}
