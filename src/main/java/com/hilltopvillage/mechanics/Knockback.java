package com.hilltopvillage.mechanics;

import org.bukkit.Location;
import org.bukkit.util.Vector;

/**
 * AOE 击退方向计算（锤子猛击与烈焰蛋爆炸共用）。
 *
 * <p><b>为什么要有这个类（L30）：</b>{@link Vector#normalize()} 对零向量返回的向量三个分量
 * 全是 {@code NaN}（它不做 epsilon 判断，直接除以 {@code length()}）。而
 * {@code CraftEntity#setVelocity} 会走 {@code checkFinite()}，拿到 NaN 抛
 * {@link IllegalArgumentException}——在 AOE 的 {@code for} 循环里意味着<b>循环半途中止</b>：
 * 靠前的实体吃到伤害与击退，靠后的实体静默不吃，异常再上抛到事件处理链。触发条件是
 * 「实体所在坐标与爆点重合」。烈焰蛋一侧早已有正确守卫，锤子一侧没有；两处各写一遍正是
 * 它们分歧的原因，所以收敛到这里。</p>
 *
 * <p><b>退化时返回零向量而不是抛异常或返回 null：</b>两个调用方对「实体就站在爆点上」的
 * 几何各有各的答案——锤子随后会显式覆盖 Y 分量（玩家分支 {@code setY(1.8*falloff+0.4)}、
 * 怪物分支 {@code setY(0.4)}），烈焰蛋的 {@code y <= 0.5} 分支会落到纯垂直弹飞。它们需要的
 * 共同前提只是「水平分量得是个有限的数」，也就是 0。零向量的三个分量都是 0，两边都能算出
 * 各自原本就有的退化结果，因此调用方不需要再各自分支。</p>
 */
final class Knockback {

    /**
     * 退化阈值（平方域）：低于此长度的向量归一化后的方向完全由浮点噪声决定，
     * 而量级小于 1e-3 格的两点在任何实体的碰撞箱内都不可能构成有意义的方向。
     */
    private static final double DEGENERATE_LENGTH_SQUARED = 1e-6;

    private Knockback() {
    }

    /**
     * 从 {@code from} 指向 {@code to} 的单位向量。
     *
     * <p>两点重合（或近到无法定方向）时返回零向量 {@code (0,0,0)}；调用方可以把它当成
     * 「只有自己的 Y 分量有意义」的输入，见类注释。</p>
     *
     * @param from 起点（锤子：猛击落点；烈焰蛋：被击退实体自身）
     * @param to   终点（锤子：被击退实体；烈焰蛋：爆点）
     * @return 单位向量；退化时为零向量（<b>绝不</b>是含 NaN 的向量）
     */
    static Vector awayFrom(Location from, Location to) {
        if (from == null || to == null) return new Vector();
        Vector direction = to.toVector().subtract(from.toVector());
        if (direction.lengthSquared() < DEGENERATE_LENGTH_SQUARED) return new Vector();
        return direction.normalize();
    }
}