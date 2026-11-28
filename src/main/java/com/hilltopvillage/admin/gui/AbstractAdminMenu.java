package com.hilltopvillage.admin.gui;

import com.hilltopvillage.HilltopVillagePlugin;
import com.hilltopvillage.config.menu.AbstractConfigMenu;
import com.hilltopvillage.util.LanguageManager;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;

/**
 * 管理类 GUI 的公共基类：在 {@link AbstractConfigMenu} 之上补一个安全缺口。
 *
 * <p>缺口①：父类只处理 {@link InventoryClickEvent}，没有 {@link InventoryDragEvent} 处理器，
 * 因此玩家可以把 GUI 内的物品拖到自己的背包里。本类补上 {@link #guardDrag}。</p>
 *
 * <p><b>（此处曾记录「缺口②：父类在点击玩家自己背包时直接 return，不取消事件，
 * 于是 shift-click 能把物品塞进 GUI」。该描述是错的，已删除对应的 {@code guardClick}。）
 * </b>父类 {@code onClick} 在过滤 {@code getClickedInventory()} 之前就先
 * {@code event.setCancelled(true)}（见 {@code AbstractConfigMenu#onClick} 第一段），
 * 且它只对「top inventory 是本菜单」的点击放行；本类再叠一个等价谓词的处理器不会多取消
 * 任何一次事件，是纯重复。唯一载荷性的防护是 drag —— 那是另一个事件，父类从未处理。</p>
 *
 * <p><b>⚠ 关于 {@code setBackButton()}：</b>管理类 GUI 请<b>不要</b>调用父类的
 * {@link AbstractConfigMenu#setBackButton} —— 它固定占用 {@code size - 9}（54 格菜单即 slot 45），
 * 而管理 GUI 的底行（第 45 槽及之后）要放上一页 / 下一页等分页控件，会与返回按钮冲突。
 * 需要返回按钮时请自行在底行合适位置用 {@code setClickableItem(...)} 放置，
 * 文案使用 {@code manage.back} / {@code manage.page.*}。</p>
 *
 * <p>本类纯主线程使用：全部操作都发生在 Bukkit 事件线程与 GUI 交互流程内。</p>
 */
public abstract class AbstractAdminMenu extends AbstractConfigMenu {

    /** 主插件实例，供子类访问各 Manager。 */
    protected final HilltopVillagePlugin hilltop;

    protected AbstractAdminMenu(Player admin, String title, int size,
                                HilltopVillagePlugin plugin, LanguageManager lang) {
        super(admin, title, size, plugin, lang);
        this.hilltop = plugin;
    }

    /**
     * 缺口①：拦截一切涉及本菜单顶部容器的拖动，防止 GUI 物品被拖出。
     *
     * <p>只取消「raw slot 落在 top inventory 范围内」的拖动，玩家在自己背包内部的
     * 整理拖动不受影响。</p>
     */
    @EventHandler(priority = EventPriority.LOW)
    public void guardDrag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player)) return;
        if (!event.getWhoClicked().equals(admin)) return;
        if (event.getView().getTopInventory().getHolder() != this) return;

        int topSize = event.getView().getTopInventory().getSize();
        for (int rawSlot : event.getRawSlots()) {
            if (rawSlot < topSize) {
                event.setCancelled(true);
                return;
            }
        }
    }
}
