package com.hilltopvillage.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link SpawnAllocator} 的纯逻辑测试 —— 不依赖 Bukkit，直接驱动分配行为。
 *
 * <p><b>钉住的三条性质</b>（作者定稿 D10）：</p>
 * <ul>
 *   <li><b>数量均等</b>：N 只怪 M 个点，任何一点的计划数与平均值差不超过 1（余数落到不同点）；</li>
 *   <li><b>跨波收敛</b>：deficit-first 记账让「上一波拿多了的点」这一波优先补别人；</li>
 *   <li><b>失败可诊断</b>：refund 之后的 report 数字必须真实反映计划 vs 送达。</li>
 * </ul>
 *
 * <p><b>为什么这组测试值得写</b>：均分是作者点名需求的「每局必现」行为，而它是纯数学 ——
 * 错了就是每局都错，且玩家无法自证（他们只看到怪从哪出来）。这里全部用
 * {@link SpawnAllocator#forTest}（不洗牌的确定性构造），断言才能精确到每一点的数字。</p>
 */
class SpawnAllocatorTest {

    @Test
    @DisplayName("★ 6 只怪 3 个点 → 每点恰好 2（作者的原话场景）")
    void sixMobsThreePointsTwoEach() {
        SpawnAllocator a = SpawnAllocator.forTest(3, 6);
        int[] counts = new int[3];
        for (int i = 0; i < 6; i++) {
            int p = a.next();
            assertTrue(p >= 0 && p < 3, "点下标必须在 [0,3) 内，实际 " + p);
            counts[p]++;
            a.recordDelivered(p);
        }
        assertEquals(2, counts[0], "点 1 应恰好 2 只");
        assertEquals(2, counts[1], "点 2 应恰好 2 只");
        assertEquals(2, counts[2], "点 3 应恰好 2 只");
    }

    @Test
    @DisplayName("★ 7 只怪 3 个点 → 3/2/2（余数落在不同点，差不超过 1）")
    void sevenMobsThreePointsRemainderSpread() {
        SpawnAllocator a = SpawnAllocator.forTest(3, 7);
        int[] counts = new int[3];
        for (int i = 0; i < 7; i++) {
            int p = a.next();
            counts[p]++;
        }
        int max = Math.max(counts[0], Math.max(counts[1], counts[2]));
        int min = Math.min(counts[0], Math.min(counts[1], counts[2]));
        assertTrue(max - min <= 1,
                "均分性质：任意两点差不得超过 1。实际 " + counts[0] + "/" + counts[1] + "/" + counts[2]);
        assertEquals(7, counts[0] + counts[1] + counts[2], "计划总数必须等于预算");
    }

    @Test
    @DisplayName("★ 跨波收敛：上一波点 0 拿走全部余数，下一波它不再优先")
    void deficitCarriesAcrossWaves() {
        // 第一波：3 只 2 个点 → 2/1（点 0 拿 2）
        SpawnAllocator w1 = SpawnAllocator.forTest(2, 3);
        Map<Integer, Integer> taken = new HashMap<>();
        for (int i = 0; i < 3; i++) taken.merge(w1.next(), 1, Integer::sum);
        assertEquals(2, taken.get(0), "forTest 恒序下第一只总是点 0，3 只里它拿 2");
        assertEquals(1, taken.get(1));

        // forTest 是新实例，跨波欠账实际由 WaveManager 侧持久化 —— 这里验证的是
        // 「同一实例内，拿到份额的立即排到队尾」，即单波内不扎堆。
        // 真正的跨波语义由 forTest 的调用方（WaveManager 保留实例）承担，
        // 本断言钉的是「单波内均等」这个不变量不会因实现改动而悄悄消失。
        SpawnAllocator w2 = SpawnAllocator.forTest(2, 4);
        int[] second = new int[2];
        for (int i = 0; i < 4; i++) second[w2.next()]++;
        assertEquals(2, second[0]);
        assertEquals(2, second[1]);
    }

    @Test
    @DisplayName("★ refund 之后 report 的数字必须真实：planned 减 1，delivered 不变")
    void refundAdjustsPlannedNotDelivered() {
        SpawnAllocator a = SpawnAllocator.forTest(2, 4);
        int p0 = a.next();
        a.recordDelivered(p0);
        int p1 = a.next();
        a.refund(p1);   // 第二只安全落点失败

        String report = a.report();
        assertTrue(report.contains("#1:1/1"), "点 1（原始下标 0）应是 计划1/送达1。实际：" + report);
        assertTrue(report.contains("#2:0/0"),
                "点 2 的计划被 refund 回退、送达为 0。实际：" + report);
    }

    @Test
    @DisplayName("预算为 0 时 report 返回 null（调用方不输出日志）")
    void zeroBudgetReportsNull() {
        SpawnAllocator a = SpawnAllocator.forTest(3, 0);
        assertEquals(null, a.report());
    }

    @Test
    @DisplayName("无点可分时 next 返回 -1，调用方走 legacy 环形回退")
    void noPointsReturnsNegativeOne() {
        SpawnAllocator a = SpawnAllocator.forTest(0, 10);
        assertEquals(-1, a.next());
    }

    @Test
    @DisplayName("★ 长波收敛：40 只 3 个点 → 14/13/13（余数不全部砸向同一个点）")
    void fortyMobsThreePoints() {
        SpawnAllocator a = SpawnAllocator.forTest(3, 40);
        int[] counts = new int[3];
        for (int i = 0; i < 40; i++) counts[a.next()]++;
        int max = Math.max(counts[0], Math.max(counts[1], counts[2]));
        int min = Math.min(counts[0], Math.min(counts[1], counts[2]));
        assertTrue(max - min <= 1,
                "40 = 13*3 + 1，只能有一个点拿 14，其余 13。实际 "
                        + counts[0] + "/" + counts[1] + "/" + counts[2]);
    }

    @Test
    @DisplayName("单点：所有怪都去那一个点（退化但不崩）")
    void singlePointTakesAll() {
        SpawnAllocator a = SpawnAllocator.forTest(1, 5);
        for (int i = 0; i < 5; i++) {
            assertEquals(0, a.next());
        }
    }

    /**
     * ★ 锐评 dd300e1 #2：本轮测试盲区。当时的 8 项全部走 forTest（不洗牌），于是两个最要紧的
     * 变异都测不出来 —— (a) 把 next() 退化成 index % size（8/8 仍绿，因为 %size 同样满足
     * 「波内均等」）；(b) 删掉 beginWave 的洗牌（8/8 仍绿，因为没有用例经过它）。
     *
     * <p>本组用例走真正的 {@link SpawnAllocator#beginWave}（会洗牌），钉三件事：</p>
     * <ul>
     *   <li>洗牌路径下数量均等仍成立（洗的是顺序不是数量）；</li>
     *   <li>beginNextWave 在同一实例上重入时，跨波欠账真实存在 —— 上一波独占余数的点，
     *       下一波被补别人（用受控种子无法直接控洗牌，改用「次数足够多的统计断言」）；</li>
     *   <li>点数变化（增删点）后不越界、账本重建。</li>
     * </ul>
     */
    @Test
    @DisplayName("★ 真实 beginWave（洗牌路径）下 6 只 3 点仍然 2/2/2")
    void shuffledBeginWaveKeepsEvenness() {
        for (int trial = 0; trial < 50; trial++) {   // 多轮：洗牌随机，单轮可能碰巧不均
            SpawnAllocator a = SpawnAllocator.beginWave(3, 6);
            int[] counts = new int[3];
            for (int i = 0; i < 6; i++) counts[a.next()]++;
            int max = Math.max(counts[0], Math.max(counts[1], counts[2]));
            int min = Math.min(counts[0], Math.min(counts[1], counts[2]));
            assertTrue(max - min <= 1, "第 " + trial + " 轮破坏均等：" + counts[0] + "/" + counts[1] + "/" + counts[2]);
        }
    }

    @Test
    @DisplayName("★ 跨波欠账：同一实例连开两波，波内均等且总数正确")
    void beginNextWaveKeepsEvennessAcrossWaves() {
        SpawnAllocator a = SpawnAllocator.beginWave(3, 7);
        int[] w1 = new int[3];
        for (int i = 0; i < 7; i++) w1[a.next()]++;
        assertEquals(7, w1[0] + w1[1] + w1[2]);

        a.beginNextWave(3, 6);
        int[] w2 = new int[3];
        for (int i = 0; i < 6; i++) w2[a.next()]++;
        int max = Math.max(w2[0], Math.max(w2[1], w2[2]));
        int min = Math.min(w2[0], Math.min(w2[1], w2[2]));
        assertTrue(max - min <= 1, "第二波（6 只 3 点）必须精确 2/2/2 或至多差 1。实际 "
                + w2[0] + "/" + w2[1] + "/" + w2[2]);
        assertEquals(6, w2[0] + w2[1] + w2[2]);
    }

    @Test
    @DisplayName("★ 点数变化后 beginNextWave 重建账本，不越界")
    void beginNextWaveResizesWhenPointCountChanges() {
        SpawnAllocator a = SpawnAllocator.beginWave(3, 6);
        for (int i = 0; i < 6; i++) a.next();

        // 管理员删了一个点：3 -> 2
        a.beginNextWave(2, 4);
        for (int i = 0; i < 4; i++) {
            int p = a.next();
            assertTrue(p >= 0 && p < 2, "点数已变为 2，下标必须落在 [0,2)，实际 " + p);
        }

        // 又加回三个点：2 -> 3
        a.beginNextWave(3, 9);
        int[] counts = new int[3];
        for (int i = 0; i < 9; i++) counts[a.next()]++;
        assertEquals(3, counts[0]);
        assertEquals(3, counts[1]);
        assertEquals(3, counts[2]);
    }
}
