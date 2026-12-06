package com.hilltopvillage.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.logging.Logger;
import java.util.stream.Stream;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.hilltopvillage.config.DisplayConfigLoader;

/**
 * {@link YamlFiles} 的行为测试。
 *
 * <p><b>为什么必须用「真实文件 + 真实 YamlConfiguration」而不是 mock：</b>本类要拦的两个问题
 * （截断写产物能被成功解析、{@code loadConfiguration} 吞异常）都是第三方库的<b>实际行为</b>，
 * mock 掉就测不到了。测试用 {@link TempDir} 隔离，无需 MockBukkit。</p>
 */
class YamlFilesTest {

    private static final Logger LOG = Logger.getLogger("YamlFilesTest");

    /**
     * 找出某个文件的所有隔离产物（{@code <name>.corrupt} 或 {@code <name>.corrupt.<时间戳>}）。
     *
     * <p>隔离产物自 S10 系列修复起带时间戳，固定名只作为前缀——测试不能再硬编码
     * {@code arenas.yml.corrupt}，否则实现一改成带时间戳就全线飘红（那正是这次改动的现象）。</p>
     */
    private static List<Path> quarantineFiles(Path dir, String baseName) throws IOException {
        try (Stream<Path> stream = Files.list(dir)) {
            return stream
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.equals(baseName + ".corrupt") || n.startsWith(baseName + ".corrupt.");
                    })
                    .sorted()
                    .toList();
        }
    }

    /** 恰好一份隔离产物；多于一份说明发生了重复隔离，调用方通常应该失败。 */
    private static Path singleQuarantine(Path dir, String baseName) throws IOException {
        List<Path> all = quarantineFiles(dir, baseName);
        assertEquals(1, all.size(),
                "期望恰好一份隔离产物，实际：" + all.stream().map(p -> p.getFileName().toString()).toList());
        return all.get(0);
    }

    /**
     * 最小「形态正常」的 arenas.yml：竞技场段除 world 外还有别的键。
     *
     * <p>只写 {@code world} 一个键会被哨兵②b 判为截断特征（这正是本组用例要区分的东西），
     * 所以凡是「期望通过」的样本都不能用单键竞技场段。</p>
     */
    private static final String REALISTIC_ARENA =
            "arenas:\n  arena1:\n    display-name: x\n    enabled: true\n    world: hilltop_arena1\n";

    // ---------------------------------------------------------------- 读盘：隔离与判定

    @Test
    @DisplayName("0 字节文件 → SUSPECT，原文件移为 .corrupt，config 为 null")
    void emptyFileIsSuspectAndQuarantined(@TempDir Path dir) throws IOException {
        File file = dir.resolve("arenas.yml").toFile();
        Files.write(file.toPath(), new byte[0]);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        assertEquals(YamlFiles.Status.SUSPECT, loaded.status());
        assertFalse(loaded.usable());
        assertNull(loaded.config());
        assertFalse(file.exists(), "被隔离的原文件不应留在原地");
        assertFalse(quarantineFiles(dir, "arenas.yml").isEmpty(), ".corrupt 应被创建");
        assertEquals(0, Files.size(singleQuarantine(dir, "arenas.yml")), ".corrupt 应保留原内容");
    }

    @Test
    @DisplayName("只有注释的文件 → SUSPECT（解析不抛，但已存在却无文档）")
    void commentOnlyFileIsSuspect(@TempDir Path dir) throws IOException {
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), "# 只有注释\n# 没有文档\n", StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        assertEquals(YamlFiles.Status.SUSPECT, loaded.status());
        assertFalse(loaded.usable());
        assertFalse(quarantineFiles(dir, "arenas.yml").isEmpty());
    }

    @Test
    @DisplayName("缩进错位 → PARSE_FAILED（解析异常真的抛出并被接住）")
    void badIndentationIsParseFailed(@TempDir Path dir) throws IOException {
        File file = dir.resolve("game-settings.yml").toFile();
        Files.writeString(file.toPath(), "arenas:\n arena1:\n world: x\n   y: 2\n", StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.gameSettingsValidator(), LOG);

        assertEquals(YamlFiles.Status.PARSE_FAILED, loaded.status());
        assertFalse(loaded.usable());
        assertFalse(quarantineFiles(dir, "game-settings.yml").isEmpty());
    }

    @Test
    @DisplayName("截断在列表中间 → SUSPECT：靠语义哨兵，不是靠异常")
    void truncatedListIsSuspectOnlyBecauseOfSentinel(@TempDir Path dir) throws IOException {
        // 实测：snakeyaml 对这份输入【不抛异常】，解析出 [{x=1.0, y=null}]。
        // 所以只有校验器能拦住它 —— 这是本类相对「只换 loadFromString」的实质增量。
        String truncated = "spawn-points:\n  - x: 1.0\n    y:";

        File withoutSentinel = dir.resolve("no-sentinel.yml").toFile();
        Files.writeString(withoutSentinel.toPath(), truncated, StandardCharsets.UTF_8);
        YamlFiles.Loaded unchecked = YamlFiles.load(withoutSentinel, null, LOG);
        assertEquals(YamlFiles.Status.OK, unchecked.status(),
                "无哨兵时必须解析成功（证明这一层不是异常兜住的）");
        assertEquals(1, unchecked.config().getMapList("spawn-points").size());

        File withSentinel = dir.resolve("arenas.yml").toFile();
        Files.writeString(withSentinel.toPath(), truncated, StandardCharsets.UTF_8);
        YamlFiles.Loaded checked = YamlFiles.load(withSentinel, YamlFiles.arenasValidator(), LOG);
        assertEquals(YamlFiles.Status.SUSPECT, checked.status());
        assertFalse(checked.usable());
        assertNotNull(checked.detail());
        assertTrue(checked.detail().contains("arenas"), "detail 应说明缺什么：" + checked.detail());
    }

    @Test
    @DisplayName("文件不存在 → ABSENT，返回可写的空配置（不是错误）")
    void absentFileIsUsableEmptyConfig(@TempDir Path dir) {
        File file = dir.resolve("nodes.yml").toFile();

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.nodesValidator(), LOG);

        assertEquals(YamlFiles.Status.ABSENT, loaded.status());
        assertTrue(loaded.usable());
        assertNotNull(loaded.config());
        assertTrue(loaded.config().getKeys(false).isEmpty());
        assertNull(loaded.detail());
        assertFalse(file.exists(), "load 不应顺手创建文件");
    }

    @Test
    @DisplayName("已有的 .corrupt 不被覆盖：每次隔离各留一份现场")
    void existingCorruptIsPreservedNotOverwritten(@TempDir Path dir) throws IOException {
        File file = dir.resolve("arenas.yml").toFile();
        // 上一次损坏留下的现场
        Path previous = dir.resolve("arenas.yml.corrupt");
        Files.writeString(previous, "old-scene\n", StandardCharsets.UTF_8);
        // 这一次又坏了
        Files.write(file.toPath(), new byte[0]);

        YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        // 旧现场必须原封不动
        assertEquals("old-scene\n", Files.readString(previous, StandardCharsets.UTF_8),
                "★ 上一次损坏的现场不得被抹掉——两份现场同时在场才看得出复发规律");

        // 并且新生成了第二份（固定名 + 本次带时间戳的副本）
        List<Path> all = quarantineFiles(dir, "arenas.yml");
        assertEquals(2, all.size(),
                "应有两份现场（旧的固定名 + 本次时间戳），实际：" + all.stream().map(p -> p.getFileName().toString()).toList());
        Path fresh = all.stream().filter(p -> !p.equals(previous)).findFirst().orElseThrow();
        assertEquals(0, Files.size(fresh), "新现场应是这次的空文件内容");
    }

    @Test
    @DisplayName("时间戳命名下 isQuarantined 仍能判出隔离态")
    void isQuarantinedDetectsTimestampedCopy(@TempDir Path dir) throws IOException {
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(dir.resolve("arenas.yml.corrupt.20261121-223015-123"), "x\n", StandardCharsets.UTF_8);

        assertTrue(YamlFiles.isQuarantined(file, null),
                "★ 判据必须前缀匹配：只判固定名的话，带时间戳的隔离产物会让「已隔离」永远判不出来");
        assertTrue(YamlFiles.hasQuarantinedCopy(file));
    }

    @Test
    @DisplayName("合法出厂 arenas.yml → OK，且 saveToString() 后注释逐字保留")
    void factoryArenasLoadsAndKeepsComments(@TempDir Path dir) throws IOException {
        String factory = readResource("/arenas.yml");
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), factory, StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        assertEquals(YamlFiles.Status.OK, loaded.status());
        assertNotNull(loaded.config());
        assertTrue(file.exists(), "OK 的文件不应被隔离");
        assertTrue(quarantineFiles(dir, "arenas.yml").isEmpty());

        String saved = loaded.config().saveToString();

        // 整行注释（含文件头、缩进内的说明）必须逐字保留
        List<String> before = commentLines(factory);
        List<String> after = commentLines(saved);
        assertEquals(before, after, "整行注释必须逐字保留（数量 " + before.size() + "）");
        assertTrue(before.size() > 20, "出厂文件应有大量注释，前置条件检查");

        // 行尾注释的文本也必须保留（缩进/空白由 yaml 库重排，不要求空白一致）
        assertEquals(inlineCommentTexts(factory), inlineCommentTexts(saved),
                "行尾注释文本必须保留");
    }

    @Test
    @DisplayName("出厂 nodes/game-settings/monsters/messages 全部通过各自哨兵")
    void factoryFilesPassTheirSentinel(@TempDir Path dir) throws IOException {
        assertFactoryOk(dir, "/game-settings.yml", YamlFiles.gameSettingsValidator());
        assertFactoryOk(dir, "/monsters-config.yml", YamlFiles.monstersConfigValidator());
        assertFactoryOk(dir, "/messages.yml", YamlFiles.messagesValidator());

        // nodes.yml 不在 resources 里（首次运行走 ABSENT）→ 用最小合法内容验证
        File nodes = dir.resolve("nodes.yml").toFile();
        Files.writeString(nodes.toPath(), "nodes: []\n", StandardCharsets.UTF_8);
        assertEquals(YamlFiles.Status.OK, YamlFiles.load(nodes, YamlFiles.nodesValidator(), LOG).status(),
                "空 nodes 列表合法（0 节点是正常状态）");
    }

    // ---------------------------------------------------------------- 语义哨兵单测
    //
    // 判级纪律（CF9 / CF12 / D14）：哨兵现在返回 YamlFiles.Verdict，三态——
    //   null            = 没问题
    //   warning(...)    = 合法但非典型：文件照用照写，只 WARNING
    //   fatal(...)      = 根本不可能是配置：隔离
    // 下面每条断言都刻意写清「为什么这一档而不是那一档」，因为把 warning 写成 fatal
    // 就是本波要修的那个缺陷本身。

    @Test
    @DisplayName("arenas 哨兵：只有「没有 arenas 段」才是 fatal；空 arenas / 坏 schema-version 只告警")
    void arenasSentinelFatalsOnlyWhenItCannotBeArenasConfig() {
        assertFatal(YamlFiles.arenasValidator(), "schema-version: 2\n", "顶层有内容却没有 arenas 段");
        assertFatal(YamlFiles.arenasValidator(), "arenas: not-a-section\n", "arenas 是标量，不可能是配置");
        assertFatal(YamlFiles.arenasValidator(), "# 只有注释\n", "没有 YAML 文档");

        // CF9 后半：`arenas: []` 与 `arenas: {}` 语义都是「0 个竞技场」，必须同档 WARNING。
        // 旧实现让 `[]` 掉进 instanceof 失败 → fatal → 整份文件改名隔离、闸门锁只读、
        // ensureFile 因 .corrupt 存在而拒绝重建模板 —— 零竞技场且只能重启才能恢复；
        // 而同样意图写成 `{}` 只是 WARNING。这种不对称本身就是缺陷，这条断言把它钉住。
        assertWarning(YamlFiles.arenasValidator(), "arenas: []\n",
                "空列表与空段同义（0 个竞技场），不得当 fatal");

        // CF9：这两种曾是 fatal（整份文件改名 + 拒绝从模板重建），现在只告警。
        assertWarning(YamlFiles.arenasValidator(),
                "default-arena: arena1\nlobby:\n  world: lobby\narenas: {}\n",
                "0 个竞技场是合法状态，不是截断证据");
        assertWarning(YamlFiles.arenasValidator(), "schema-version: 0\n" + REALISTIC_ARENA,
                "坏 schema-version 由 ArenaManager 读路径兜底，不该没收整份文件");

        assertOk(YamlFiles.arenasValidator(), REALISTIC_ARENA);
        // 旧文件没有 schema-version 也放行
        assertOk(YamlFiles.arenasValidator(),
                "arenas:\n  arena1:\n    display-name: x\n    enabled: true\n    world: w\n");
    }

    @Test
    @DisplayName("★ CF9：富竞技场后面跟一个只写 world 的竞技场 → 可用 + WARNING，绝不隔离")
    void thinArenaAfterRichArenaIsWarnedNotQuarantined(@TempDir Path dir) throws IOException {
        // 缺陷原貌：admin 按仓库自带文档加第二个 arena（`arena2: {world: hilltop_arena2}`，
        // loader 在 validationFailure 里明说「core 缺失 = 未部署」是合法的），
        // arenasValidator 报 "looks like a truncated write"，Files.move 把整份 arenas.yml
        // 改名成 .corrupt → 0 arena 可用 + 进程拒写 + 拒绝从模板重建，恢复必须改文件结构才能出环。
        String body = "arenas:\n"
                + "  arena1:\n    display-name: x\n    enabled: true\n    world: w1\n"
                + "  arena2:\n    world: w2\n";
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), body, StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        assertEquals(YamlFiles.Status.OK_WITH_WARNING, loaded.status(), "应在告警档：" + loaded.detail());
        assertTrue(loaded.usable(), "★ 告警档必须 usable —— 否则只是从「被隔离」变成「读不到也不能用」");
        assertNotNull(loaded.config());
        assertTrue(file.exists(), "★ 合法文件绝不能被改名");
        assertTrue(quarantineFiles(dir, "arenas.yml").isEmpty(), "不应产生 .corrupt");
        assertEquals("w2", loaded.config().getString("arenas.arena2.world"), "配置内容必须原样可用");
    }

    // ============================================================ W1-A：告警只打一次

    /**
     * <b>W1-A：同一条「合法但非典型」的 WARNING 只打一次，不是每次 load() 都打。</b>
     *
     * <p>为什么这是缺陷而不是洁癖：{@code YamlFileGate.load()} 无条件调用本方法，而闸门的
     * {@code load()} 挂在<b>每一条</b> admin / 部署写盘之前（{@code AdminDeployManager} 的
     * 三个保存入口、{@code ArenaAdminService} 的删点 / 删村 / 删节点、{@code ArenaManager.load}）。
     * 于是 CF9 明确要求长期容忍的合法形状（富竞技场 + 只写 world 的竞技场），会在向导的每一次点击、
     * 每一次部署保存时各刷一条一模一样的 WARNING —— 日志被自己的诊断灌满，
     * 而 CHANGELOG 承诺的是「一条 WARNING」。</p>
     *
     * <p>判别方式：同一个文件连读 5 次，只允许出现 1 条。然后<b>改内容</b>成另一种非典型形态再读，
     * 必须再出现 1 条 —— 否则「去重」会退化成「这个文件这辈子只许告警一次」，
     * 那会把「管理员改坏了另一处」永久藏起来。</p>
     */
    @Test
    @DisplayName("★ W1-A：合法但非典型的 WARNING 每个文件只打一次，形态变了才重新告警")
    void warningIsEmittedOncePerFileAndShape(@TempDir Path dir) throws IOException {
        YamlFiles.resetWarningDedupe();                 // 静态去重表可能被别的用例填过
        Logger logger = Logger.getLogger("YamlFilesTest-warn-once-" + System.nanoTime());
        CountingHandler handler = new CountingHandler();
        logger.addHandler(handler);
        try {
            File file = dir.resolve("arenas.yml").toFile();
            String thinAfterRich = "arenas:\n"
                    + "  arena1:\n    display-name: x\n    enabled: true\n    world: w1\n"
                    + "  arena2:\n    world: w2\n";
            Files.writeString(file.toPath(), thinAfterRich, StandardCharsets.UTF_8);

            // 模拟 5 次写前闸门读盘（每一次都是真实发生在向导点击里的那条路径）
            for (int attempt = 0; attempt < 5; attempt++) {
                YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), logger);
                assertEquals(YamlFiles.Status.OK_WITH_WARNING, loaded.status(),
                        "第 " + (attempt + 1) + " 次读盘仍应判为告警档：" + loaded.detail());
            }
            assertEquals(1, handler.count(),
                    "★ W1-A：同一文件同一形态连读 5 次只允许 1 条 WARNING。"
                            + "多于 1 条 = 闸门的每一次 load() 都在刷同一句话（旧实现），"
                            + "CHANGELOG 承诺的「一条 WARNING」不成立");

            // 换成另一种非典型形态：新问题必须重新可见
            String noWorld = "arenas:\n  a:\n    enabled: true\n    display-name: x\n";
            Files.writeString(file.toPath(), noWorld, StandardCharsets.UTF_8);
            YamlFiles.load(file, YamlFiles.arenasValidator(), logger);
            assertEquals(2, handler.count(),
                    "形态变了（这次是「没有任何竞技场声明 world」）就必须重新告警 —— "
                            + "去重若按「文件」而不是「文件 + 内容」做，管理员改坏的第二处会被永久藏起来");
        } finally {
            logger.removeHandler(handler);
            YamlFiles.resetWarningDedupe();
        }
    }

    /** 只数 WARNING 行数的 handler（按记录对象计，不是按消息内容匹配）。 */
    private static final class CountingHandler extends java.util.logging.Handler {
        private final java.util.concurrent.atomic.AtomicInteger warnings =
                new java.util.concurrent.atomic.AtomicInteger();

        @Override
        public void publish(java.util.logging.LogRecord record) {
            if (record != null && record.getLevel() == java.util.logging.Level.WARNING) {
                warnings.incrementAndGet();
            }
        }

        int count() {
            return warnings.get();
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    }

    @Test
    @DisplayName("arenas 哨兵：空竞技场段也降为告警（ArenaManager 会逐竞技场点名 skip）")
    void emptyArenaSectionIsWarned(@TempDir Path dir) throws IOException {
        // 实测 `arena1: {}` 解析出 getKeys(false) == []，段对象仍存在。
        String body = "arenas:\n  arena1: {}\n";
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), body, StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        assertEquals(YamlFiles.Status.OK_WITH_WARNING, loaded.status(), loaded.detail());
        assertTrue(loaded.usable());
        assertTrue(file.exists());
        assertEquals(body, Files.readString(file.toPath(), StandardCharsets.UTF_8), "文件字节不得变");
    }

    @Test
    @DisplayName("arenas 哨兵：单竞技场裸 {world}（core 未部署）→ 无告警放行（dc-003）")
    void arenasSentinelAcceptsMinimalCorelessArena() {
        assertOk(YamlFiles.arenasValidator(), "arenas:\n  arena1:\n    world: hilltop_arena1\n",
                "手写的最小竞技场段是加载器认可的「尚未部署」形态");
        assertOk(YamlFiles.arenasValidator(), "arenas:\n  arena1:\n    world: are\n",
                "单竞技场裸 world 不当截断证据");
        assertOk(YamlFiles.arenasValidator(),
                "arenas:\n  arena1:\n    world: w1\n  arena2:\n    world: w2\n",
                "两个薄段并列不构成尾部截断证据");
    }

    @Test
    @DisplayName("arenas 哨兵：没有任何非空 world → 告警但不隔离")
    void arenasSentinelRequiresAtLeastOneUsableWorld() {
        assertWarning(YamlFiles.arenasValidator(),
                "arenas:\n  a:\n    enabled: true\n    display-name: x\n", "world 缺失");
        assertWarning(YamlFiles.arenasValidator(),
                "arenas:\n  a:\n    world: \"  \"\n    enabled: true\n", "world 是空白串");
        // 半配置竞技场（只有 enabled，无 world）+ 一个正常竞技场 → 完全放行（loader 会 skip 前者）
        assertOk(YamlFiles.arenasValidator(),
                "arenas:\n  stray:\n    enabled: false\n  arena1:\n    display-name: x\n"
                        + "    enabled: true\n    world: hilltop_arena1\n");
        assertOk(YamlFiles.arenasValidator(),
                "arenas:\n  arena1:\n    display-name: x\n    enabled: true\n    world: hilltop_arena1\n",
                "刚被重置过的竞技场不能误判");
    }

    @Test
    @DisplayName("nodes 哨兵：缺 nodes 键 / 不是列表仍是 fatal（放行会让节点账本静默清空）")
    void nodesSentinel() {
        assertFatal(YamlFiles.nodesValidator(), "other: 1\n");
        assertFatal(YamlFiles.nodesValidator(), "nodes:\n  a: 1\n");
        assertFatal(YamlFiles.nodesValidator(), "# 只有注释\n");
        assertOk(YamlFiles.nodesValidator(), "nodes: []\n");
        assertOk(YamlFiles.nodesValidator(), "nodes:\n  - world: w\n");
    }

    @Test
    @DisplayName("★ CF12：只写 1~2 个键的覆盖文件是合法配置 → 可用 + WARNING")
    void sparseGameSettingsOverrideIsWarnedNotQuarantined(@TempDir Path dir) throws IOException {
        // 缺陷原貌：>=3 个已知顶层键才放行；而 loader 的契约是逐键 if (contains)、缺键 = 保持默认值，
        // 所以 1~2 个键完全合法。旧实现把这种文件判 SUSPECT → 整份改名 → 拒绝从模板重建。
        String body = "villager-health: 200.0\nmin-players: 2\n";
        File file = dir.resolve("game-settings.yml").toFile();
        Files.writeString(file.toPath(), body, StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.gameSettingsValidator(), LOG);

        assertEquals(YamlFiles.Status.OK_WITH_WARNING, loaded.status(), loaded.detail());
        assertTrue(loaded.usable());
        assertTrue(file.exists(), "★ 稀疏覆盖文件不得被改名");
        assertEquals(200.0, loaded.config().getDouble("villager-health"), 1e-9);
    }

    @Test
    @DisplayName("game-settings 哨兵：只有空文档才是 fatal")
    void gameSettingsSentinelFatalsOnlyOnEmptyDocument() {
        assertFatal(YamlFiles.gameSettingsValidator(), "# 只有注释\n");
        assertWarning(YamlFiles.gameSettingsValidator(), "world-name: world\nmin-players: 2\n",
                "2 个已知键仍然合法（缺键 = 默认值）");
        assertWarning(YamlFiles.gameSettingsValidator(), "total-nonsense: 1\n",
                "完全不认识的键也只是告警（拼写错误由 ConfigManager 点名）");
        assertOk(YamlFiles.gameSettingsValidator(),
                "world-name: world\nmin-players: 2\nmax-players: 6\n");
    }

    @Test
    @DisplayName("monsters 哨兵：空文档/无怪物段/段内全未知键仍是 fatal；缺 entity-type 放行（dc-004）")
    void monstersSentinel() {
        assertFatal(YamlFiles.monstersConfigValidator(), "schema: 1\n", "顶层全是标量 = 没有怪物段");
        assertFatal(YamlFiles.monstersConfigValidator(), "# 只剩注释\n", "空文档");
        assertFatal(YamlFiles.monstersConfigValidator(), "beetle:\n  healht: 40\n",
                "唯一子键是拼错的未知键");

        assertOk(YamlFiles.monstersConfigValidator(), "beetle:\n  main-hand: IRON_SWORD\n",
                "只写装备键（无 entity-type）是合法手写配置");
        assertOk(YamlFiles.monstersConfigValidator(),
                "beetle:\n  base-damage: 4.0\n  helmet: IRON_HELMET\n");
        assertOk(YamlFiles.monstersConfigValidator(), "beetle:\n  health: 40\n");
        assertOk(YamlFiles.monstersConfigValidator(), "beetle:\n  entity-type: CAVE_SPIDER\n");
        assertOk(YamlFiles.monstersConfigValidator(),
                "beetle:\n  entity-type: CAVE_SPIDER\nhunter:\n  main-hand: BOW\n");
    }

    @Test
    @DisplayName("monsters 哨兵：出厂 monsters-config.yml 仍通过，且隔离路径对空文档仍生效")
    void monstersSentinelKeepsRealTruncationDetection(@TempDir Path dir) throws IOException {
        assertFactoryOk(dir, "/monsters-config.yml", YamlFiles.monstersConfigValidator());

        File empty = dir.resolve("monsters-config.yml").toFile();
        Files.write(empty.toPath(), new byte[0]);
        YamlFiles.Loaded loaded = YamlFiles.load(empty, YamlFiles.monstersConfigValidator(), LOG);
        assertEquals(YamlFiles.Status.SUSPECT, loaded.status());
        assertFalse(quarantineFiles(dir, "monsters-config.yml").isEmpty(), "空文件仍须被隔离");
    }

    @Test
    @DisplayName("messages 哨兵：en/zh 至少一个 ≥50 键；只有一种语言也放行")
    void messagesSentinel() {
        assertFatal(YamlFiles.messagesValidator(), "en:\n  a: b\nzh:\n  c: d\n");
        assertFatal(YamlFiles.messagesValidator(), "# 只有注释\n");
        StringBuilder onlyZh = new StringBuilder("zh:\n");
        for (int i = 0; i < 50; i++) {
            onlyZh.append("  k").append(i).append(": v\n");
        }
        assertOk(YamlFiles.messagesValidator(), onlyZh.toString(), "只有 zh 也应放行");
    }

    // ---------------------------------------------------------------- CF1 / CF2：读失败

    @Test
    @DisplayName("★ CF2：路径被目录占据（读失败）→ READ_FAILED，原文件不动、不隔离")
    void readFailureIsReadFailedAndLeavesDiskAlone(@TempDir Path dir) throws IOException {
        // 镜像 StatsManagerTest:381 的手法：目标路径若是个非空目录，Files.readString 必然抛 IOException。
        // 缺陷原貌：读失败与解析失败共用同一个 catch → quarantine(PARSE_FAILED) → 健康文件被改名。
        Path target = dir.resolve("game-settings.yml");
        Files.createDirectories(target.resolve("child"));
        File file = target.toFile();

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.gameSettingsValidator(), LOG);

        assertEquals(YamlFiles.Status.READ_FAILED, loaded.status(),
                "★ 读失败必须与 PARSE_FAILED 可区分，否则 CF1 会绿着回归");
        assertFalse(loaded.usable(), "读不到就不能用（调用方据此进只读降级）");
        assertNull(loaded.config());
        assertNotNull(loaded.detail());
        assertTrue(target.toFile().isDirectory(), "★ 绝不能把读不到的东西改成 .corrupt");
        assertTrue(quarantineFiles(dir, "game-settings.yml").isEmpty(), "读失败不得产生任何隔离产物");
    }

    @Test
    @DisplayName("★ CF1：GBK 存盘的 UTF-8 文件 → READ_FAILED，提示写清「用 UTF-8 重存」，文件字节不变")
    void malformedEncodingIsReadFailedAndNotQuarantined(@TempDir Path dir) throws IOException {
        // 真实来源：game-settings.yml / messages.yml / display.yml 中文注释密集，
        // 用 GBK/ANSI 编辑器存一次就会让 Files.readString(UTF_8) 抛 MalformedInputException。
        // 字节是完好的（只是编码不对），隔离对这份文件毫无帮助——改名只会让管理员先去找文件。
        String chinese = "world-name: 世界\n# 中文注释\nmin-players: 2\n";
        byte[] gbk = chinese.getBytes(java.nio.charset.Charset.forName("GBK"));
        File file = dir.resolve("game-settings.yml").toFile();
        Files.write(file.toPath(), gbk);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.gameSettingsValidator(), LOG);

        assertEquals(YamlFiles.Status.READ_FAILED, loaded.status(), String.valueOf(loaded.detail()));
        assertFalse(loaded.usable());
        assertTrue(loaded.detail().contains("UTF-8"),
                "提示必须写明「请用 UTF-8 重存」，否则管理员只会看到一串解码异常：" + loaded.detail());
        assertTrue(file.exists(), "★ 字节完好的文件绝不能被改名");
        assertArrayEquals(gbk, Files.readAllBytes(file.toPath()), "原字节必须逐字节保留");
        assertTrue(quarantineFiles(dir, "game-settings.yml").isEmpty());
    }

    @Test
    @DisplayName("CF1 对照：真正的解析失败仍然隔离为 PARSE_FAILED（两条链没有合并回一条）")
    void parseFailureStillQuarantines(@TempDir Path dir) throws IOException {
        File file = dir.resolve("game-settings.yml").toFile();
        Files.writeString(file.toPath(), "arenas:\n arena1:\n world: x\n   y: 2\n", StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.gameSettingsValidator(), LOG);

        assertEquals(YamlFiles.Status.PARSE_FAILED, loaded.status());
        assertFalse(loaded.usable());
        assertFalse(file.exists(), "解析失败要留现场（.corrupt）");
        assertEquals(1, quarantineFiles(dir, "game-settings.yml").size());
    }

    // ---------------------------------------------------------------- CF11：恢复提示点名的文件名

    @Test
    @DisplayName("★ CF11：newestQuarantinedCopy 返回真实存在的最新那份（带时间戳），而不是固定名")
    void newestQuarantinedCopyNamesTheFileThatActuallyExists(@TempDir Path dir) throws IOException {
        File target = dir.resolve("game-settings.yml").toFile();
        // 缺陷原貌：所有恢复提示都打印 <name>.corrupt，而 quarantine() 正常路径只产生
        // <name>.corrupt.<yyyyMMdd-HHmmss-SSS> —— 提示里的名字在磁盘上根本不存在。
        Path older = dir.resolve("game-settings.yml.corrupt.20260101-000000-000");
        Path newer = dir.resolve("game-settings.yml.corrupt.20261129-101500-123");
        Files.writeString(older, "old\n", StandardCharsets.UTF_8);
        Files.writeString(newer, "new\n", StandardCharsets.UTF_8);

        File newest = YamlFiles.newestQuarantinedCopy(target);

        assertNotNull(newest);
        assertEquals(newer.getFileName().toString(), newest.getName(),
                "★ 必须点名真实存在且最新的那份，而不是 .corrupt 前缀");
        assertTrue(newest.exists(), "返回的名字必须真的能在数据目录里找到");
    }

    @Test
    @DisplayName("CF11：只有历史固定名时退回它；一份都没有时返回 null")
    void newestQuarantinedCopyFallsBackToFixedName(@TempDir Path dir) throws IOException {
        File target = dir.resolve("display.yml").toFile();
        assertNull(YamlFiles.newestQuarantinedCopy(target), "没有任何隔离现场时返回 null（调用方退回前缀名）");

        Files.writeString(dir.resolve("display.yml.corrupt"), "legacy\n", StandardCharsets.UTF_8);
        File fixed = YamlFiles.newestQuarantinedCopy(target);
        assertNotNull(fixed);
        assertEquals("display.yml.corrupt", fixed.getName());
    }

    @Test
    @DisplayName("CF11 端到端：隔离一次后 newestQuarantinedCopy 就是 quarantine() 真正写出的那个文件")
    void newestQuarantinedCopyMatchesWhatQuarantineWrote(@TempDir Path dir) throws IOException {
        File file = dir.resolve("arenas.yml").toFile();
        Files.write(file.toPath(), new byte[0]);

        YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);

        File evidence = YamlFiles.newestQuarantinedCopy(file);
        assertNotNull(evidence, "隔离后必须能找到现场 —— 提示要打印的就是这个名字");
        assertTrue(evidence.exists());
        assertTrue(evidence.getName().startsWith("arenas.yml.corrupt."),
                "真实落点带时间戳：" + evidence.getName());
        assertEquals(0, Files.size(evidence.toPath()));
    }

    // ---------------------------------------------------------------- D17：display 哨兵 × 加载器

    /**
     * <b>D17 的表驱动核心</b>：{@code DisplayConfigLoader} 零 warning 接受的每一种最小
     * {@code display.yml}，{@code DisplayConfigLoader.validator()} 都必须返回 {@code null}。
     *
     * <p>用例不是手写的，而是从加载器公开的 {@code BOARD_KEYS} / {@code TAB_KEYS} 生成——
     * 这两份清单就是解析分支真正读取的键。于是「validator 拒绝 parser 接受的东西」在结构上
     * 不可能再发生：新增一个板级键时，只要它进了清单，本用例自动把它纳进覆盖面。</p>
     */
    @Test
    @DisplayName("★ D17：加载器零 warning 接受的每种最小形状，display 哨兵必须放行")
    void everyShapeTheDisplayLoaderAcceptsIsAcceptedByItsValidator() {
        List<String> shapes = new java.util.ArrayList<>();
        // 每个 scoreboard 标量键单独成段（skip lines：它不是标量）
        for (String key : DisplayConfigLoader.BOARD_KEYS) {
            if (key.equals("lines")) continue;
            String value = switch (key) {
                case "enabled" -> "true";
                case "title" -> "scoreboard.title";
                case "refresh-ticks" -> "10";
                default -> throw new AssertionError("新的 board 键需要在这里给出最小取值：" + key);
            };
            shapes.add("scoreboard:\n  " + key + ": " + value + "\n");
        }
        // tab 段：每个顶层键单独出现
        for (String key : DisplayConfigLoader.TAB_KEYS) {
            switch (key) {
                case "enabled" -> shapes.add("tab:\n  enabled: true\n");
                case "refresh-ticks" -> shapes.add("tab:\n  refresh-ticks: 20\n");
                case "header-footer-mode" -> shapes.add("tab:\n  header-footer-mode: always\n");
                case "contexts" -> shapes.add("tab:\n  contexts:\n    lobby: true\n");
                case "header" -> shapes.add("tab:\n  header:\n    - key: tab.header.title\n");
                case "footer" -> shapes.add("tab:\n  footer:\n    - key: tab.footer.hint\n");
                case "player-name" -> shapes.add("tab:\n  player-name:\n    alive: tab.name.alive\n");
                default -> throw new AssertionError("新的 tab 键需要在这里给出最小取值：" + key);
            }
        }
        assertTrue(shapes.size() >= 10, "覆盖面太小，前置条件检查：" + shapes.size());

        for (String shape : shapes) {
            YamlConfiguration yaml = parse(shape);
            DisplayConfigLoader.Result parsed = DisplayConfigLoader.parse(yaml);
            assertTrue(parsed.warnings().isEmpty(),
                    "前置条件：加载器必须零 warning 接受它 ← " + shape + "，实际 " + parsed.warnings());
            assertNull(DisplayConfigLoader.validator().apply(yaml),
                    "★ 加载器接受、哨兵却拒绝 —— 这正是 D14：" + shape);
        }
    }

    @Test
    @DisplayName("★ D14：三种曾被误判为「bare header」的最小 display.yml 现在可用且留在磁盘上")
    void minimalDisplayShapesAreUsableNotQuarantined(@TempDir Path dir) throws IOException {
        // 缺陷原貌：DISPLAY_BOARD_KEYS 缺 refresh-ticks、DISPLAY_TAB_KEYS 缺
        // refresh-ticks / header-footer-mode / player-name，于是这三种「display.yml 文档里写着的写法」
        // 全被判成 "bare header (truncated file?)" → Files.move → initDisplayFile 永久拒绝重建。
        List<String> shapes = List.of(
                "scoreboard:\n  refresh-ticks: 5\n",
                "tab:\n  header-footer-mode: always\n",
                "tab:\n  player-name:\n    alive: tab.name.alive\n");

        for (String shape : shapes) {
            File file = dir.resolve("display.yml").toFile();
            Files.writeString(file.toPath(), shape, StandardCharsets.UTF_8);

            YamlFiles.Loaded loaded = YamlFiles.load(file, DisplayConfigLoader.validator(), LOG);

            assertEquals(YamlFiles.Status.OK, loaded.status(),
                    "合法最小展示配置不得被判可疑 ← " + shape.replace("\n", "\\n") + "：" + loaded.detail());
            assertTrue(loaded.usable(), "必须 usable，否则 ConfigManager 会当成「不写盘」");
            assertTrue(file.exists(), "★ 文件必须留在原地 ← " + shape.replace("\n", "\\n"));
            assertTrue(quarantineFiles(dir, "display.yml").isEmpty());
            Files.deleteIfExists(file.toPath());
        }
    }

    @Test
    @DisplayName("D14：display 哨兵对「两段都没有 / 段存在但空」只告警，对未知子键只告警")
    void displayValidatorWarnsInsteadOfQuarantining() {
        assertWarning(DisplayConfigLoader.validator(), "other-key: 1\n",
                "两段都没有 → 整份回退内置默认布局，但顶层还有别的键，隔离它们没意义");
        assertWarning(DisplayConfigLoader.validator(), "scoreboard: {}\n", "段存在但一个键都没有");
        assertWarning(DisplayConfigLoader.validator(), "scoreboard:\n  refresh-tick: 5\n",
                "拼错的子键（少个 s）：加载器会忽略它，哨兵只该提醒");
        assertOk(DisplayConfigLoader.validator(), "scoreboard:\n  lines: []\n", "显式空列表 = 只留标题");
        assertOk(DisplayConfigLoader.validator(), "tab:\n  enabled: false\n");
    }

    @Test
    @DisplayName("D14：出厂 display.yml 零告警 —— 否则每次升级都会在日志里刷一条假警告")
    void shippedDisplayTemplateIsSilentForItsOwnValidator() throws IOException {
        YamlConfiguration shipped = parse(readResource("/display.yml"));
        assertNull(DisplayConfigLoader.validator().apply(shipped),
                "出厂模板必须零告警：哨兵与解析器现在共用同一份键集，模板里的每个键都该被认出来");
    }

    // ---------------------------------------------------------------- 写盘

    @Test
    @DisplayName("write() 后读回内容一致，目录里无 .tmp 残留")
    void writeRoundTripLeavesNoTempFile(@TempDir Path dir) throws IOException {
        File file = dir.resolve("game-settings.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("min-players", 2);
        yaml.set("nodes.repair-item", "GOLDEN_PICKAXE");
        yaml.set("waves.1.mobs", List.of("explode-beetle", "hook-claw-hunter"));

        YamlFiles.write(file, yaml);

        assertTrue(file.exists());
        YamlConfiguration reread = parse(Files.readString(file.toPath(), StandardCharsets.UTF_8));
        assertEquals(2, reread.getInt("min-players"));
        assertEquals("GOLDEN_PICKAXE", reread.getString("nodes.repair-item"));
        assertEquals(List.of("explode-beetle", "hook-claw-hunter"), reread.getStringList("waves.1.mobs"));
        assertTrue(tempFiles(dir).isEmpty(), "不应留下 .tmp：" + tempFiles(dir));
        try (Stream<Path> entries = Files.list(dir)) {
            assertEquals(1, entries.count(), "目录里只应有目标文件");
        }
    }

    @Test
    @DisplayName("write() 覆盖已有文件时保留未改动的注释（读→改→写 全链）")
    void writeAfterLoadKeepsComments(@TempDir Path dir) throws IOException {
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), readResource("/arenas.yml"), StandardCharsets.UTF_8);

        YamlFiles.Loaded loaded = YamlFiles.load(file, YamlFiles.arenasValidator(), LOG);
        loaded.config().set("arenas.arena1.game.min-players", 3);
        YamlFiles.write(file, loaded.config());

        String saved = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        assertEquals(commentLines(readResource("/arenas.yml")), commentLines(saved),
                "改一个值不应该吃掉任何整行注释");
        assertEquals(3, loaded.config().getInt("arenas.arena1.game.min-players"));
    }

    @Test
    @DisplayName("write() 自动创建缺失的父目录")
    void writeCreatesParentDirectory(@TempDir Path dir) throws IOException {
        File file = dir.resolve("nested/deeper/x.yml").toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("a", 1);

        YamlFiles.write(file, yaml);

        assertTrue(file.exists());
    }

    @Test
    @DisplayName("写失败必须抛 IOException，不静默（目标位置被目录占据）")
    void writeFailurePropagates(@TempDir Path dir) throws IOException {
        // 跨平台可复现的失败：目标路径是个非空目录，move 必然抛 IOException。
        Path target = dir.resolve("blocked.yml");
        Files.createDirectories(target.resolve("child"));
        File file = target.toFile();
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.set("a", 1);

        assertThrows(IOException.class, () -> YamlFiles.write(file, yaml));
        assertTrue(tempFiles(dir).isEmpty(), "失败也必须清掉 .tmp：" + tempFiles(dir));
    }

    // ------------------------------------------------ 写失败路径：分平台各测「本平台真实会失败」的形态
    //
    // 背景（round5-37）：旧用例是
    //     Assumptions.assumeFalse(isWindows(), "Windows 的 setWritable(false) 语义不可靠");
    //     file.setWritable(false);  assertThrows(IOException.class, () -> YamlFiles.write(file, yaml));
    // 守卫方向装反了喵 —— 它跳过的 Windows 恰恰是唯一会抛 AccessDeniedException 的平台，
    // 而它真跑的 Linux 上 YamlFiles.write 会静默成功，于是 assertThrows 必红喵。
    //
    // 根因在语义层，不在写错一行判断：YamlFiles.write 走「同目录 tmp + ATOMIC_MOVE」，
    // 而 POSIX 的 rename(2) 只校验【目录】的写权限，完全不看被覆盖文件的权限位 ——
    // 所以 0444 目标会被成功覆盖（真实 Linux JVM 非 root 实测 threw=false，目标内容被改掉）喵。
    // Windows 恰好相反：MoveFileEx 在目标带 FILE_ATTRIBUTE_READONLY 时返回 ERROR_ACCESS_DENIED，
    // 所以「目标只读」在 Windows 上是可靠的失败构造，在 POSIX 上根本不是喵。
    //
    // 因此不能用「一条用例 + 一条平台假设」去覆盖两套不同语义（任何单一守卫都必然在
    // 另一半平台上错），改为按平台各测各的【真实】失败形态：
    //   · POSIX  ：父目录 0555 → 同目录 tmp 创建被拒（不经过 rename 语义，POSIX 上恒成立）
    //   · Windows：目标文件只读 → ATOMIC_MOVE 被拒（MoveFileEx 的文档语义）
    // 两条用例互斥执行：任一平台上都是「一条真跑、一条带原因显式跳过」，skip 总数恒为 1喵。

    @Test
    @DisplayName("POSIX：父目录不可写 → tmp 建不出来 → 抛 IOException，原文件与目录现场不变")
    void writeIntoUnwritableDirectoryThrows(@TempDir Path dir) throws IOException {
        Assumptions.assumeTrue(isPosix(),
                "非 POSIX 文件系统：没有权限位可设，本用例的失败构造不存在"
                        + "（Windows 侧由 writeToReadOnlyFileThrows 覆盖）");
        Path work = Files.createDirectories(dir.resolve("ro-dir"));
        File file = work.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), REALISTIC_ARENA, StandardCharsets.UTF_8);

        // 只收回写位，保留 r-x：要造的是「目录内不能新建文件」，不是「目录不可读/不可进入」，
        // 后者会让 tempFiles() 的现场检查也失败，测不出想测的东西喵。
        Set<PosixFilePermission> originalPerms = Files.getPosixFilePermissions(work);
        Set<PosixFilePermission> readExecOnly = EnumSet.of(
                PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE,
                PosixFilePermission.GROUP_READ, PosixFilePermission.GROUP_EXECUTE,
                PosixFilePermission.OTHERS_READ, PosixFilePermission.OTHERS_EXECUTE);
        Files.setPosixFilePermissions(work, readExecOnly);
        try {
            // 前置校验：权限得真的生效才谈得上「测失败路径」。root（容器/WSL 默认用户）与
            // 某些挂载（ACL、FUSE、Windows 盘）会无视权限位，那种环境下断言 IOException
            // 只会得到一条与被测代码无关的假失败，因此如实跳过并写清原因喵。
            Assumptions.assumeFalse(Files.isWritable(work),
                    "当前用户或文件系统无视目录写权限（root / ACL 挂载），无法构造真实失败");

            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("arenas.arena1.game.min-players", 3);

            assertThrows(IOException.class, () -> YamlFiles.write(file, yaml),
                    "目录不可写时 tmp 创建必然失败，write() 必须抛 IOException 而不是静默丢数据");
            assertEquals(REALISTIC_ARENA, Files.readString(file.toPath(), StandardCharsets.UTF_8),
                    "写失败时目标文件必须保持原样（原子写的核心承诺）");
            assertTrue(tempFiles(work).isEmpty(), "失败也必须清掉 .tmp：" + tempFiles(work));
        } finally {
            // 不还原就删不掉目录内容，@TempDir 清理会连测试一起报 error喵。
            Files.setPosixFilePermissions(work, originalPerms);
        }
    }

    @Test
    @DisplayName("Windows：目标文件只读 → ATOMIC_MOVE 被拒 → 抛 IOException，原文件内容不变")
    void writeToReadOnlyFileThrows(@TempDir Path dir) throws IOException {
        Assumptions.assumeTrue(isWindows(),
                "POSIX 的 rename(2) 不校验目标文件权限位，只读目标会被静默覆盖"
                        + "（POSIX 侧由 writeIntoUnwritableDirectoryThrows 覆盖）");
        File file = dir.resolve("arenas.yml").toFile();
        Files.writeString(file.toPath(), REALISTIC_ARENA, StandardCharsets.UTF_8);
        // 前置条件也用 assumption 而不是 assert：某些文件系统（FAT/exFAT 经 SMB 挂载等）
        // 的只读位不生效，那是环境问题而不是 YamlFiles 的缺陷，不该判红喵。
        Assumptions.assumeTrue(file.setWritable(false), "本机造不出只读文件");
        try {
            Assumptions.assumeFalse(file.canWrite(), "只读位未生效（非常规文件系统？），无法构造真实失败");

            YamlConfiguration yaml = new YamlConfiguration();
            yaml.set("arenas.arena1.game.min-players", 3);

            assertThrows(IOException.class, () -> YamlFiles.write(file, yaml),
                    "MoveFileEx 覆盖只读目标会返回 ERROR_ACCESS_DENIED，write() 必须把它抛出来");
            assertEquals(REALISTIC_ARENA, Files.readString(file.toPath(), StandardCharsets.UTF_8),
                    "写失败时目标文件必须保持原样（原子写的核心承诺）");
            assertTrue(tempFiles(dir).isEmpty(), "失败也必须清掉 .tmp：" + tempFiles(dir));
        } finally {
            assertTrue(file.setWritable(true), "还原只读位失败，@TempDir 可能清理不掉");
        }
    }

    // ---------------------------------------------------------------- helpers

    private static void assertFactoryOk(Path dir, String resource,
                                        java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator)
            throws IOException {
        File file = dir.resolve(Path.of(resource).getFileName().toString()).toFile();
        Files.writeString(file.toPath(), readResource(resource), StandardCharsets.UTF_8);
        YamlFiles.Loaded loaded = YamlFiles.load(file, validator, LOG);
        assertEquals(YamlFiles.Status.OK, loaded.status(), resource + " 应通过哨兵：" + loaded.detail());
    }

    /** 哨兵必须判 FATAL（= 会隔离整份文件）。 */
    private static void assertFatal(java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator,
                                    String text) {
        assertFatal(validator, text, "");
    }

    private static void assertFatal(java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator,
                                    String text, String why) {
        YamlFiles.Verdict verdict = validator.apply(parse(text));
        assertNotNull(verdict, "应判 fatal：" + why + " ← " + text.replace("\n", "\\n"));
        assertTrue(verdict.fatal(), "应判 fatal 但只是 warning（" + verdict.detail() + "）：" + why
                + " ← " + text.replace("\n", "\\n"));
    }

    /**
     * 哨兵必须判 WARNING：合法但非典型 —— <b>文件照用照写，绝不隔离</b>。
     *
     * <p>这一档是本波（CF9 / CF12 / D14）退守的位置：任何「形状不像出厂文件」的判断都必须
     * 落在这里，而不是 {@link #assertFatal}。</p>
     */
    private static void assertWarning(java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator,
                                      String text) {
        assertWarning(validator, text, "");
    }

    private static void assertWarning(java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator,
                                      String text, String why) {
        YamlFiles.Verdict verdict = validator.apply(parse(text));
        assertNotNull(verdict, "应至少打一条 warning：" + why + " ← " + text.replace("\n", "\\n"));
        assertFalse(verdict.fatal(), "★ 只能是 warning（隔离是不可逆动作）：" + verdict.detail() + " ← "
                + why + " ← " + text.replace("\n", "\\n"));
    }

    private static void assertOk(java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator,
                                 String text) {
        assertOk(validator, text, "");
    }

    private static void assertOk(java.util.function.Function<YamlConfiguration, YamlFiles.Verdict> validator,
                                 String text, String why) {
        assertNull(validator.apply(parse(text)), "不应判可疑：" + why + " ← " + text.replace("\n", "\\n"));
    }

    private static YamlConfiguration parse(String text) {
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(text);
        } catch (InvalidConfigurationException exception) {
            throw new AssertionError("测试输入本身应是合法 YAML：" + text.replace("\n", "\\n"), exception);
        }
        return yaml;
    }

    private static String readResource(String name) throws IOException {
        try (InputStream in = YamlFilesTest.class.getResourceAsStream(name)) {
            assertNotNull(in, "资源不存在：" + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static List<String> commentLines(String text) {
        return text.lines().filter(line -> line.stripLeading().startsWith("#"))
                .map(String::strip).toList();
    }

    private static List<String> inlineCommentTexts(String text) {
        return text.lines()
                .filter(line -> !line.stripLeading().startsWith("#"))
                .map(line -> {
                    int hash = line.indexOf('#');
                    return hash < 0 ? null : line.substring(hash).strip();
                })
                .filter(java.util.Objects::nonNull)
                .toList();
    }

    private static List<Path> tempFiles(Path dir) throws IOException {
        try (Stream<Path> entries = Files.list(dir)) {
            return entries.filter(p -> p.getFileName().toString().endsWith(".tmp")).toList();
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /**
     * 是否支持 POSIX 权限位。
     *
     * <p>用「文件系统是否提供 {@code PosixFileAttributeView}」判定，而不是 {@code os.name}：
     * 真正决定 {@code setPosixFilePermissions} 能不能用的，是这条路径落在哪个文件系统上
     * （Linux/macOS 的本地盘 = 有；Windows 盘、某些网络挂载 = 没有），不是内核名字喵。</p>
     */
    private static boolean isPosix() {
        try {
            return Files.getFileStore(Path.of(System.getProperty("java.io.tmpdir", ".")))
                    .supportsFileAttributeView(PosixFileAttributeView.class);
        } catch (IOException | RuntimeException unsupported) {
            return false;
        }
    }
}
