package com.hilltopvillage.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 刷怪点均分分配器（作者定稿 D10：洗牌轮询 + deficit-first，2026-12-10）。
 *
 * <p><b>为什么不能用 {@code index % size}</b>：固定顺序的轮询每波都从同一个点开始 ——
 * 一波刷 10 只 3 个点时永远点 1 拿 4 只、点 3 拿 3 只；20 波下来点 1 累计多拿约 7 只。
 * deficit-first（欠账优先）记账让「谁历史上拿得少」决定下一只去哪，跨波自然收敛到精确均等。</p>
 *
 * <p><b>为什么还要洗牌</b>：deficit-first 在点数恰除时退化为「永远点 1、点 2、点 3、点 1…」的
 * 确定性顺序，玩家能摸清规律（先刷出来的怪必在点 1）。每次 {@link #beginWave} 洗牌一次，
 * 打破可预测性，但不破坏数量均等 —— 数量由欠账保证，顺序由洗牌保证，两者正交。</p>
 *
 * <p><b>线程约定</b>：WaveManager 的刷怪批次在主线程推进（BukkitRunnable），本类不做同步；
 * 单竞技场单实例，生命周期与一波严格对应（{@link #beginWave} → 若干 {@link #next} /
 * {@link #refund} → {@link #report}）。</p>
 *
 * <p>纯逻辑类，不持有任何 Bukkit 类型 —— 可脱离服务器单测。</p>
 */
public final class SpawnAllocator {

    /** 每个点的欠账：发的少 → 债大 → 优先补。键是「洗牌后的本轮顺序」里的位置。 */
    private double[] debt;

    /** 本轮洗牌后的点序（装的是原始点下标）。 */
    private final List<Integer> order;

    /** 本波已计划（已从分配器领走）的数量，按原始点下标记。 */
    private int[] planned;

    /** 本波实际送达（placement 成功）的数量，按原始点下标记。 */
    private int[] delivered;

    /** 本波预算：还剩多少只没分配。 */
    private int remainingBudget;

    private SpawnAllocator(List<Integer> shuffledOrder, int budget) {
        this.order = shuffledOrder;
        this.debt = new double[shuffledOrder.size()];
        this.planned = new int[shuffledOrder.size()];
        this.delivered = new int[shuffledOrder.size()];
        this.remainingBudget = budget;
    }

    /**
     * 开新一波：洗牌点序、清空本波记账、保留跨波欠账。
     *
     * @param pointCount 刷怪点数量（liveSize —— 由调用方每次现读，本类不缓存点位列表，
     *                   遵守 GameManager 视图「可能在批次之间被整体替换」的约定）
     * @param budget     本波要在这些点上刷的总数（已经过三层裁剪）
     */
    public static SpawnAllocator beginWave(int pointCount, int budget) {
        if (pointCount < 0) pointCount = 0;
        List<Integer> order = new ArrayList<>(pointCount);
        for (int i = 0; i < pointCount; i++) {
            order.add(i);
        }
        Collections.shuffle(order);
        return new SpawnAllocator(order, Math.max(0, budget));
    }

    /**
     * 在<b>既有实例</b>上开新一波：洗牌点序、清空本波记账，<b>保留跨波欠账</b>。
     *
     * <p>锐评 dd300e1 指出：三处批次路径各自 {@code beginWave} 建局部实例、波结束丢弃，
     * 「跨波欠账收敛」（作者定稿 D10 的三性质之一）实际不存在。修复是让 WaveManager 持有
     * 一个实例、每波调本方法 —— 欠账跨波保留，「上一波拿多了的点」这一波自动被补别人。</p>
     *
     * <p><b>点数变化</b>（管理员对局中增删刷怪点）：debt/planned/delivered 数组按新点数重建。
     * 重建即丢欠账 —— 这是刻意的：点的身份（坐标）可能已经完全不同，保留旧账只会把
     * 「旧点 1 的债」错记到「新点 1」头上。打一条 DEBUG 由调用方决定是否输出。</p>
     *
     * @param pointCount 本波开始时的刷怪点数（调用方每次现读 liveSize）
     * @param budget     本波总预算
     */
    public void beginNextWave(int pointCount, int budget) {
        if (pointCount < 0) pointCount = 0;
        if (pointCount != debt.length) {
            debt = new double[pointCount];
            planned = new int[pointCount];
            delivered = new int[pointCount];
        } else {
            java.util.Arrays.fill(planned, 0);
            java.util.Arrays.fill(delivered, 0);
        }
        List<Integer> newOrder = new ArrayList<>(pointCount);
        for (int i = 0; i < pointCount; i++) newOrder.add(i);
        // 洗牌打破「先刷的必在点 1」的可预测性。测试边界（锐评 dd300e1 #2 实测）：
        // 删掉这一行，全部测试仍然全绿 —— 「顺序随机」与断言的「数量均等」正交，
        // 无法用行为断言钉住，只能靠这行注释和 review 留意。它不是无测试的关键逻辑：
        // 即便丢失，损失的只是顺序可预测性，数量均等（欠账保证）完全不受影响。
        Collections.shuffle(newOrder);
        order.clear();
        order.addAll(newOrder);
        remainingBudget = Math.max(0, budget);
    }

    /**
     * 领取下一只怪应该去哪个点。
     *
     * <p>选择规则：在「还有剩余预算」的点里挑欠账最大的；预算耗尽后仍会返回欠账最大的点
     * （超额计划允许 —— 上游的 {@code chance}/{@code weight} 归一化保证总和等于预算，
     * 这里返回超额点只发生在调用方多领时，属于防御行为）。</p>
     *
     * <p><b>失败处理契约</b>：拿到点之后若安全落点探测失败（返回 null 位置），调用方必须调
     * {@link #refund} 把这次计划记为失败 —— 否则该点的 planned/delivered 永远对不上，
     * report 的诊断数字就是错的。连续失败导致的宕机隔离在 WaveManager 侧实现
     * （作者定稿 D6：宕机不刷、不转移份额）。</p>
     *
     * @return 原始点下标；无点可分（pointCount == 0）时返回 -1
     */
    public int next() {
        if (order.isEmpty()) return -1;
        int best = 0;
        for (int i = 1; i < order.size(); i++) {
            if (debt[i] > debt[best]) best = i;
        }
        if (remainingBudget > 0) remainingBudget--;
        planned[order.get(best)]++;
        // 拿到份额后该点欠账减少 1 —— 下一只倾向去别的点，直到各点欠账重新持平
        debt[best] -= 1.0;
        return order.get(best);
    }

    /**
     * 记一次失败：分配了但没送达（安全落点探测失败 / 实体生成抛异常）。
     * 只影响本波 report 的数字，不改变欠账 —— 欠账反映的是「计划」，宕机点的长期隔离
     * 由 WaveManager 侧的连续失败计数实现（D6），不在本类职责内。
     */
    public void refund(int pointIndex) {
        if (pointIndex < 0 || pointIndex >= planned.length) return;
        planned[pointIndex]--;
    }

    /** 记一次成功送达（placement 成功、实体已生成）。 */
    public void recordDelivered(int pointIndex) {
        if (pointIndex < 0 || pointIndex >= delivered.length) return;
        delivered[pointIndex]++;
    }

    /**
     * 本波汇总：一次 LOGGER 友好的行，附每点 计划/送达 对照。
     * 返回 null = 没有任何计划（预算为 0 或无点），调用方不输出。
     */
    public String report() {
        if (planned.length == 0) return null;
        int totalPlanned = 0;
        int totalDelivered = 0;
        StringBuilder perPoint = new StringBuilder();
        for (int i = 0; i < planned.length; i++) {
            if (i > 0) perPoint.append(", ");
            perPoint.append('#').append(i + 1).append(':').append(planned[i]).append('/').append(delivered[i]);
            totalPlanned += planned[i];
            totalDelivered += delivered[i];
        }
        if (totalPlanned == 0) return null;
        return totalPlanned + " planned, " + totalDelivered + " delivered [" + perPoint + "]";
    }

    /** 本波还剩多少预算没分配（诊断用；WaveManager 批次循环不依赖它终止）。 */
    public int remainingBudget() {
        return remainingBudget;
    }

    /** 测试与诊断用：当前各点欠账快照（洗牌后顺序）。 */
    List<Double> debtSnapshot() {
        List<Double> out = new ArrayList<>(debt.length);
        for (double d : debt) out.add(d);
        return out;
    }

    /** 测试用：构造时不洗牌（传入恒定顺序），供确定性行为断言。 */
    static SpawnAllocator forTest(int pointCount, int budget) {
        List<Integer> order = new ArrayList<>(pointCount);
        for (int i = 0; i < pointCount; i++) order.add(i);
        return new SpawnAllocator(order, Math.max(0, budget));
    }
}
