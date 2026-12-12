package com.hilltopvillage.util;

import java.io.File;
import java.io.IOException;
import java.nio.charset.MalformedInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.logging.Logger;

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * 配置文件安全读写。
 *
 * <p>解决两个独立问题：① 裸 {@code FileConfiguration} 的写盘方法（{@code File} 重载）直接开文件流截断目标再写；② {@code YamlConfiguration.loadConfiguration(File)}
 * 内部吞掉 {@code InvalidConfigurationException} 返回空配置，调用方 try/catch 永不触发。
 * 而截断产物（0 字节、截在列表/字符串中间）往往还能<b>成功解析</b>，所以读取侧必须叠加
 * 语义哨兵，不能只看「有没有抛异常」。</p>
 *
 * <p><b>为什么读盘不用 {@code loadConfiguration(File)}：</b>它把解析失败降级成「空配置 + SEVERE 日志」，
 * 调用方无法区分「文件损坏」与「文件本来就空」。本类改用 {@code Files.readString} +
 * {@link YamlConfiguration#loadFromString(String)}，让解析异常真的抛出来。</p>
 *
 * <p><b>为什么写盘不用 {@code save(File)}：</b>它先截断目标文件再写，进程在中间退出就留下半截文件。
 * 本类写「同目录唯一临时名 + {@code ATOMIC_MOVE}」，失败时目标文件保持原样。</p>
 *
 * <p>本类不持有任何 Bukkit 单例/插件实例，{@link Logger} 由调用方传入，因此可直接单测。</p>
 */
public final class YamlFiles {

    private YamlFiles() {
    }

    /**
     * 读盘结果。{@code config == null} 表示「文件存在但不可用」，调用方必须进入只读降级。
     *
     * @param config  解析并通过哨兵的配置；不可用时为 {@code null}
     * @param status  读盘结论
     * @param detail  不可用的原因（写进日志/供调用方展示）；完全正常时为 {@code null}
     */
    public record Loaded(YamlConfiguration config, Status status, String detail) {

        /** 是否可以安全使用这份配置（含「文件不存在 → 空的可写配置」这一合法情形）。 */
        public boolean usable() {
            return config != null;
        }

        /**
         * 「文件确实存在、读到了并可用」——{@code ABSENT} 之外的所有 usable 情形。
         *
         * <p>闸门与各模块的只读集合用它作为<b>解封</b>判据，而不是枚举 {@code OK}：
         * 新增一个「可用但有告警」的状态时，写成 {@code status == OK} 的地方会静默失去解封能力，
         * 于是管理员把文件修好后仍然一整个进程都不能保存。</p>
         */
        public boolean readFromDisk() {
            return config != null && status != Status.ABSENT;
        }
    }

    public enum Status {
        /** 文件不存在（首次运行）→ config 是可写的空配置，不是错误 */
        ABSENT,
        /** 文件存在，解析通过且语义哨兵通过 */
        OK,
        /**
         * 文件存在、解析通过、语义哨兵只报了「非典型形态」→ <b>可用且可写</b>，只是打一条 WARNING。
         *
         * <p>与 {@link #SUSPECT} 的分界是「能不能确定它不可能是配置」：这里是「可能是，只是不常见」
         * （例如只写了 2 个键的覆盖文件、富竞技场后面跟一个只写 world 的竞技场）。</p>
         */
        OK_WITH_WARNING,
        /**
         * 读盘失败（I/O 或编码问题）→ <b>不隔离</b>，原文件原样留在磁盘上，本进程只读。
         *
         * <p>与 {@link #PARSE_FAILED} 刻意分开：字节可能是<b>完好</b>的（GBK 存盘、杀毒软件临时占用），
         * 把这类文件改名成 {@code .corrupt} 等于用一个不可逆动作处理一个「只是这次读不到」的问题。</p>
         */
        READ_FAILED,
        /** 解析失败 → 已隔离为 {@code *.corrupt} */
        PARSE_FAILED,
        /** 解析成功但语义哨兵不通过 → 已隔离为 {@code *.corrupt} */
        SUSPECT,
        /** 隔离动作本身失败（文件被占用/只读）→ 磁盘原件保留 */
        QUARANTINE_FAILED
    }

    /**
     * 语义哨兵的返回值：{@code null} = 完全没问题；否则「为什么」+「严重到要不要隔离」。
     *
     * <p><b>为什么哨兵不能只返回一个字符串</b>（本波修复的核心）：本仓库的配置同时有
     * <b>插件写入</b>与<b>人工编辑</b>两个作者，两者的「典型形状」不同。旧哨兵只有
     * 「通过 / 不通过」两态，于是每一处「看起来不像出厂文件」的判断都只能接到
     * {@code Files.move + 锁只读 + 拒绝从模板重建} 这条不可逆链上——富竞技场后面跟一个
     * 只写 {@code world} 的竞技场、只写了 2 个键的覆盖文件、只写 {@code refresh-ticks} 的
     * display.yml，全都会让真配置消失。</p>
     *
     * <p>现在只有<b>根本不可能是配置</b>的形状（空/无 YAML 文档/不是一个映射）才
     * {@link #fatal(String)}；「合法但非典型」一律 {@link #warning(String)}：文件照常使用、
     * 照常可写，日志留一条能看懂的 WARNING。</p>
     *
     * @param severity 严重度
     * @param detail   面向管理员的英文说明（写进日志）
     */
    public record Verdict(Severity severity, String detail) {

        public enum Severity {
            /** 可用；只是形状不常见，打一条 WARNING 供诊断 */
            WARNING,
            /** 根本不可能是这份文件的配置 → 隔离 */
            FATAL
        }

        public Verdict {
            Objects.requireNonNull(severity, "severity");
            Objects.requireNonNull(detail, "detail");
        }

        /** 合法但非典型：文件照用、照写，只打一条 WARNING。 */
        public static Verdict warning(String detail) {
            return new Verdict(Severity.WARNING, detail);
        }

        /** 根本不可能是配置：隔离整份文件。 */
        public static Verdict fatal(String detail) {
            return new Verdict(Severity.FATAL, detail);
        }

        /** 是否严重到必须隔离。 */
        public boolean fatal() {
            return severity == Severity.FATAL;
        }
    }

    /**
     * 读盘 + 校验 + 失败隔离。
     *
     * <p>隔离用 {@link Files#move} 而不是 {@code File.renameTo}：{@code renameTo} 跨文件系统会静默返回
     * false，{@code Files.move} 会抛异常，才能如实记录「隔离失败、原件保留」。</p>
     *
     * <p><b>读失败与解析失败必须分开处理</b>（CF1）：{@code Files.readString} 与
     * {@code loadFromString} 共用一个 {@code catch} 时，一次杀软占用或一次「用 GBK 编辑器存了 UTF-8 文件」
     * 都会被归成 {@code PARSE_FAILED} 并把<b>字节完好</b>的文件改名。隔离是重命名，不是删除，但对管理员
     * 来说后果一样：原文件从数据目录消失、本进程拒写、日志只说「解析失败」。所以读层失败一律
     * {@link Status#READ_FAILED} + <b>不动磁盘</b>，只有真的解析不动的内容才隔离。</p>
     *
     * @param file      目标文件
     * @param validator 语义哨兵：返回 {@code null} = 通过；返回 {@link Verdict#fatal} = 隔离；
     *                  返回 {@link Verdict#warning} = 可用但要打一条 WARNING。
     *                  没有哨兵时传 {@code null}（只读文件、纯解析校验场景）
     * @param logger    日志出口（Bukkit 侧传 {@code plugin.getLogger()}）
     * @return 读盘结果；{@code usable() == false} 时调用方必须拒绝写盘
     */
    public static Loaded load(File file, Function<YamlConfiguration, Verdict> validator, Logger logger) {
        if (!file.exists()) {
            return new Loaded(new YamlConfiguration(), Status.ABSENT, null);
        }
        final String raw;
        try {
            raw = Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (MalformedInputException invalidEncoding) {
            // 字节完好、只是不是 UTF-8（GBK/ANSI 编辑器存盘是常见来源）⇒ 绝不隔离。
            // 隔离对这份文件毫无帮助：把它改回 UTF-8 再读一次就好，而改名会让管理员先去找文件。
            return readFailed(file, "the file is not valid UTF-8 (re-save it as UTF-8): "
                    + invalidEncoding, logger);
        } catch (IOException readFailure) {
            // 文件被占用 / 权限 / 盘掉线。StatsManager 对同一风险刻意不隔离，此处对齐。
            return readFailed(file, "the file could not be read: " + readFailure, logger);
        }
        // 空文件 / 只有空白 = 截断写最典型产物。文件已存在 ⇒ 不可能是首次运行
        if (raw.isBlank()) {
            return quarantine(file, Status.SUSPECT, "file is empty or has no YAML document", logger);
        }
        YamlConfiguration yaml = new YamlConfiguration();
        try {
            yaml.loadFromString(raw);                       // 解析错误会真的抛出来
        } catch (Exception parseFailure) {
            return quarantine(file, Status.PARSE_FAILED, parseFailure.toString(), logger);
        }
        Verdict verdict = validator == null ? null : validator.apply(yaml);
        if (verdict != null && verdict.fatal()) {
            return quarantine(file, Status.SUSPECT, verdict.detail(), logger);
        }
        if (verdict != null && verdict.severity() == Verdict.Severity.WARNING) {
            // 合法但非典型：文件照用、照写，只留一条可诊断的 WARNING（不隔离 = 不惩罚手写文件）
            warnLegalButUntypical(file, verdict.detail(), logger);
            return new Loaded(yaml, Status.OK_WITH_WARNING, verdict.detail());
        }
        return new Loaded(yaml, Status.OK, null);
    }

    /**
     * 「合法但非典型」的 WARNING 只对该文件打<b>一次</b>（W1-A）。
     *
     * <p><b>为什么不能每次 load() 都打：</b>这条 WARNING 是给管理员看「你这份文件形状不常见」的
     * 一次性诊断，而不是「又发生了一次事件」。但 {@code load()} 会被高频复用到写路径上——
     * {@link YamlFileGate#load()} 无条件调它，而闸门的 {@code load()} 挂在每一条 admin / 部署写盘前
     * （{@code AdminDeployManager} 的 saveSpawnPoints / saveShopNpcLocation / 旧版迁移、
     * {@code ArenaAdminService} 的删点 / 删村 / 删节点、{@code ArenaManager.load}）。
     * 于是「富竞技场后面跟一个只写 world 的竞技场」这种 CF9 明确要求<b>长期容忍</b>的合法形状，
     * 会在向导的每一次点击、每一次部署保存时各刷一条一模一样的 WARNING —— 日志被自己的诊断灌满，
     * 而 CHANGELOG 承诺的是「一条 WARNING」。</p>
     *
     * <p>闸门自己的 {@code warned} AtomicBoolean 只护住「拒写提示」这一条路径，护不住本方法，
     * 所以判重必须落在这里：以<b>绝对路径 + 告警内容</b>为键，内容变了（管理员改了文件形状，
     * 或换了一种非典型形态）才重新告警。条数以「进程内出现过的不同文件 × 不同内容」为界，
     * 配置文件的种类是有限的常量集合，不构成泄漏。刻意<b>不</b>在
     * {@code /hilltop reloadconfig} 里清空它：管理员要的是「文件现在什么样」，而答案没变时
     * 再刷一遍同样的字只是噪音。</p>
     */
    private static final java.util.Map<String, String> WARNED_UNTYPICAL = new java.util.concurrent.ConcurrentHashMap<>();

    /** 见 {@link #WARNED_UNTYPICAL}：同一文件同一内容只告警一次。 */
    private static void warnLegalButUntypical(File file, String detail, Logger logger) {
        String key = file.getAbsolutePath();
        if (detail.equals(WARNED_UNTYPICAL.put(key, detail))) {
            return;                       // 同样的形态已经说过一次了
        }
        logger.warning(file.getName() + ": " + detail
                + " — the file is legal and will be used as-is (nothing was renamed)");
    }

    /**
     * 清空「合法但非典型只告警一次」的去重表。
     *
     * <p>仅供测试使用：生产路径没有任何理由忘记它——去重的语义正是「本进程内说过就不再说」。
     * 测试需要从干净状态验证「第一次告警、第二次静默」时才调。</p>
     */
    public static void resetWarningDedupe() {
        WARNED_UNTYPICAL.clear();
    }

    /**
     * 读层失败：原文件一字不动，本进程对该文件只读。
     *
     * <p>打 SEVERE 而不只是返回状态，是因为调用方多数只判 {@code usable()} 并降级到一个更安静的
     * 提示（"running with defaults"）；没有这一行就没人知道「文件没坏、只是读不到」。</p>
     */
    private static Loaded readFailed(File file, String detail, Logger logger) {
        logger.severe(file.getName() + " could not be read (" + detail + "); the file was left untouched"
                + " and this run is READ-ONLY for it. Fix the cause (encoding/permissions/file lock)"
                + " and run /hilltop reloadconfig, or restart the server");
        return new Loaded(null, Status.READ_FAILED, detail);
    }

    /**
     * 原子写：唯一临时名（同目录）+ ATOMIC_MOVE + REPLACE_EXISTING。
     *
     * <p>单用 REPLACE_EXISTING 在 Windows 上是「先删再 rename」，非原子；ATOMIC_MOVE 才走
     * MoveFileEx(MOVEFILE_REPLACE_EXISTING)。tmp 与目标同目录 ⇒ 不会跨分区，
     * 万一抛 AtomicMoveNotSupportedException 再降级为普通 move。</p>
     *
     * <p>失败时抛 {@link IOException}（<b>不</b>静默吞掉）：调用方必须如实告诉管理员「没保存成功」。</p>
     */
    public static void write(File file, YamlConfiguration yaml) throws IOException {
        File target = file.getAbsoluteFile();
        File parent = target.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("cannot create directory " + parent);
        }
        File tmp = new File(parent, target.getName() + "." + System.nanoTime() + ".tmp");
        try {
            Files.write(tmp.toPath(), yaml.saveToString().getBytes(StandardCharsets.UTF_8));
            try {
                Files.move(tmp.toPath(), target.toPath(),
                        StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException fallback) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            if (tmp.exists() && !tmp.delete()) {
                tmp.deleteOnExit();
            }
        }
    }

    /**
     * 该文件的隔离产物**前缀**（{@code <name>.corrupt}）。
     *
     * <p>真正的隔离文件名是 {@code <name>.corrupt.<时间戳>}（见 {@link #quarantinedCopy}），
     * 这个名字只用作前缀与「是否隔离过」的判据依据。</p>
     */
    public static File corruptFile(File file) {
        return new File(file.getAbsoluteFile().getParentFile(), file.getName() + ".corrupt");
    }

    /**
     * 为一次隔离生成带时间戳的落点：{@code <name>.corrupt.<yyyyMMdd-HHmmss-SSS>}。
     *
     * <p><b>为什么不再覆盖同一份 {@code .corrupt}</b>：隔离的用途是<b>留下证据</b>给人看，
     * 不是给人恢复的（恢复要的是最后一次<b>有效</b>的备份，那不是 {@code .corrupt}）。
     * 固定名 + {@code REPLACE_EXISTING} 会让第二次损坏抹掉第一次的现场——而「一周内坏两次」
     * 恰恰是最需要两次现场同时在场才能看出规律的情况。改用时间戳后每次损坏各自留一份。</p>
     *
     * <p>时间戳精确到毫秒并加序号兜底：同一毫秒内连续隔离两次时（几乎只可能出现在测试里）
     * 追加 {@code -2}、{@code -3} 直到不重名，保证<b>绝不覆盖</b>。</p>
     */
    public static File quarantinedCopy(File file) {
        File dir = file.getAbsoluteFile().getParentFile();
        String stamp = java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS"));
        File candidate = new File(dir, file.getName() + ".corrupt." + stamp);
        int seq = 2;
        while (candidate.exists()) {
            candidate = new File(dir, file.getName() + ".corrupt." + stamp + "-" + seq);
            seq++;
            if (seq > 1000) {
                // 理论上到不了；真到了就退化成覆盖固定名，也比抛异常中止加载流程好
                return corruptFile(file);
            }
        }
        return candidate;
    }

    /**
     * 该文件是否**存在任意一份**隔离产物（{@code <name>.corrupt} 或 {@code <name>.corrupt.<时间戳>}）。
     */
    public static boolean hasQuarantinedCopy(File file) {
        if (corruptFile(file).exists()) return true;
        File dir = file.getAbsoluteFile().getParentFile();
        File[] siblings = dir == null ? null : dir.listFiles();
        if (siblings == null) return false;
        String prefix = file.getName() + ".corrupt.";
        for (File sibling : siblings) {
            if (sibling.getName().startsWith(prefix)) return true;
        }
        return false;
    }

    /**
     * 磁盘上**最新一份**隔离产物；一份都没有时返回 {@code null}（CF11）。
     *
     * <p><b>为什么需要它：</b>所有「文件缺失但有隔离现场」的恢复提示此前都点名
     * {@link #corruptFile}——一个 {@link #quarantine} 在正常路径下<b>从不产生</b>的固定名
     * （真实落点总是带毫秒时间戳，见 {@link #quarantinedCopy}）。于是管理员按提示去数据目录找
     * {@code game-settings.yml.corrupt} 什么也找不到，唯一正确的补救步骤（把带时间戳的那份复制回
     * 原名再重启）反而没被传达。这里把提示里该写的名字算出来，让每个调用点都能说真话。</p>
     *
     * <p>「最新」按文件名<b>字典序</b>取最大：时间戳格式固定为 {@code yyyyMMdd-HHmmss-SSS}，
     * 定长且高位在前，字典序即时间序；同毫秒的 {@code -2}、{@code -3} 序号后缀也天然排在后面。
     * 固定名 {@code <name>.corrupt} 是前缀形式，字典序上恒小于任何带时间戳的名字，因此只在
     * 「只剩下历史固定名」时才被选中——这正是期望的语义。</p>
     */
    public static File newestQuarantinedCopy(File file) {
        File fixed = corruptFile(file);
        String prefix = file.getName() + ".corrupt.";
        File dir = file.getAbsoluteFile().getParentFile();
        File[] siblings = dir == null ? null : dir.listFiles();
        File newest = null;
        if (siblings != null) {
            for (File sibling : siblings) {
                if (!sibling.getName().startsWith(prefix)) continue;
                if (newest == null || sibling.getName().compareTo(newest.getName()) > 0) {
                    newest = sibling;
                }
            }
        }
        if (newest != null) return newest;
        return fixed.exists() ? fixed : null;
    }

    /**
     * 「这个文件当前处于隔离态」——**磁盘与闸门两个信号缺一不可**。
     *
     * <p>为什么必须两个都看，而不是挑一个：</p>
     * <ul>
     *   <li><b>只看 {@code .corrupt}</b>：服主把坏文件挪走/删除、又没放回原文件时，
     *       {@code !file.exists()} 为真，会被判成「首次安装」而重建出厂模板。</li>
     *   <li><b>只看闸门</b>：{@link YamlFileGate} 的 {@code readOnly} 是实例级 volatile，
     *       <b>重启即失效</b>；而 {@code .corrupt} 留在磁盘上。最坏的那条数据覆盖链
     *       正发生在重启之后——重启后新 gate 是干净的，模板照样被写回去。</li>
     * </ul>
     *
     * <p>隔离产物自 S10 系列修复起带时间戳（{@link #quarantinedCopy}），因此这里的磁盘判据
     * 必须用 {@link #hasQuarantinedCopy}（前缀匹配）而<b>不能</b>再判固定名是否存在，
     * 否则历史 {@code .corrupt} 会让隔离态永远判不出来。</p>
     */
    public static boolean isQuarantined(File file, YamlFileGate gate) {
        return (gate != null && gate.isReadOnly()) || hasQuarantinedCopy(file);
    }

    /**
     * 把不可用的文件挪成 {@code *.corrupt.<时间戳>}，并返回「不可用」的结论。
     *
     * <p><b>不再覆盖</b>：每次隔离各自留一份现场（{@link #quarantinedCopy}）。</p>
     */
    private static Loaded quarantine(File file, Status status, String detail, Logger logger) {
        File corrupt = quarantinedCopy(file);
        try {
            Files.move(file.toPath(), corrupt.toPath(), StandardCopyOption.REPLACE_EXISTING);
            logger.severe(file.getName() + " is unusable (" + detail + "); renamed to "
                    + corrupt.getName() + "; this run is READ-ONLY for that file");
            return new Loaded(null, status, detail);
        } catch (IOException moveFailure) {
            logger.severe(file.getName() + " is unusable (" + detail + ") and quarantine FAILED ("
                    + moveFailure.getMessage() + "); original kept; this run is READ-ONLY");
            return new Loaded(null, Status.QUARANTINE_FAILED, detail);
        }
    }

    // ------------------------------------------------------------------
    // 逐文件语义哨兵（PLAN D1.2-③）
    //
    // 这一层是「拦住截断却解析成功」的唯一手段：实测 0 字节、截在列表中间、截在字符串中间
    // 都能被 snakeyaml 成功解析。哨兵只对「文件已存在」生效（文件不存在时 load() 直接返回
    // ABSENT，不会调用 validator），因此首次运行不会被误杀。
    //
    // 【本波的判级纪律（CF9 / CF12 / D14 的共同结论）】
    // 隔离（Files.move + 锁只读 + 拒绝从模板重建）是**不可逆**动作，只留给「根本不可能是配置」
    // 的形状：没有 YAML 文档、顶层不是映射、这一份文件的核心段整个不存在。凡是「合法但非典型」
    // ——稀疏覆盖文件、富段后面跟薄段、只写了一个板级标量的 display.yml——一律 Verdict.warning：
    // 文件照用照写，日志留一条可诊断的 WARNING。
    //
    // 为什么必须连 usable 语义一起放宽：load() 在 fatal 时返回 config == null，而调用方
    // （ArenaManager.load / ConfigManager.initDisplayFile）把 usable == false 当成「不写盘」。
    // 只把判级从 SUSPECT 改成「打条日志就返回 null 配置」等于让文件从「被隔离」变成
    // 「读不到也不能用」，反而更难诊断。
    // ------------------------------------------------------------------

    /**
     * 文件里连一个顶层键都没有 = 没有 YAML 文档（纯注释 / {@code {}} / 空文件已在 load 里被拦下）。
     *
     * <p>这是唯一一类「与配置内容无关」的形态：它不携带任何信息，也就不可能是一份配置。</p>
     */
    private static boolean hasNoDocument(YamlConfiguration yaml) {
        return yaml.getKeys(false).isEmpty();
    }

    /** {@code arenas.yml} 的哨兵。{@code ArenaManager} 持有该文件的 gate，三个写入方共用。 */
    public static Function<YamlConfiguration, Verdict> arenasValidator() {
        return yaml -> {
            if (hasNoDocument(yaml)) {
                return Verdict.fatal("the file contains no YAML document (only comments or an empty map)");
            }
            // ① schema-version：存在就要求 ≥1；缺键放行（旧版文件可能没有）。
            //    值非法不隔离 —— ArenaManager 读它时本就有默认值，一个坏的数字不该让整份
            //    竞技场配置消失（这是 CF12 同族的「形状判断不得当隔离触发器」）。
            String schemaWarning = null;
            if (yaml.contains("schema-version") && yaml.getInt("schema-version", 0) < 1) {
                schemaWarning = "schema-version is present but invalid: " + yaml.get("schema-version");
            }
            // ② 顶层必须有 arenas 段——截在 arenas 段之前的文件不会有它。
            //    这一条保留 fatal：顶层有内容却没有 arenas 段时，本文件对加载器毫无意义，
            //    而同层的 lobby / 大厅出生点等配置只能靠隔离现场保住（那些键写不回去）。
            //
            //    CF9 后半：`arenas: []`（列表写法）必须和 `arenas: {}` 同等对待。
            //    两者语义都是「0 个竞技场」，而列表写法是管理员想清空时更自然的选择。
            //    旧实现让 `[]` 掉进下面这个 instanceof 失败分支 → fatal → 整份文件被改名隔离
            //    → registry 清空、闸门锁只读、ensureFile 因 .corrupt 存在而拒绝从模板重建
            //    → 零竞技场 + 全部写盘被拒 + 改名回来还会再次被隔离，只能重启。
            //    同一种意图写成 `{}` 却只是 WARNING —— 这种不对称本身就是缺陷。
            Object arenasNode = yaml.get("arenas");
            if (arenasNode instanceof java.util.List<?> list && list.isEmpty()) {
                // 空列表 = 合法的「0 个竞技场」，与 `{}` 同档
                return schemaWarning == null
                        ? Verdict.warning("the 'arenas' section is an empty list (0 arenas will load);"
                                + " add arenas and run /hilltop reloadconfig")
                        : Verdict.warning(schemaWarning + " (0 arenas declared)");
            }
            if (!(arenasNode instanceof ConfigurationSection arenas)) {
                return Verdict.fatal("top-level 'arenas' section is missing");
            }
            Set<String> arenaIds = arenas.getKeys(false);
            // ③ arenas 空：段在、只是没有竞技场。0 个竞技场是合法状态（出厂模板以外的部署常见），
            //    因此不再按截断处理；「arenas 是空的但 lobby/default-arena 还在」同样只是非典型，
            //    照用 + WARNING（旧实现把它当截断证据 → 整份文件改名，与 CF9 同一类误杀）。
            if (arenaIds.isEmpty()) {
                if (yaml.contains("default-arena") || yaml.contains("lobby")) {
                    return Verdict.warning("the 'arenas' section has no arenas while default-arena/lobby still exist"
                            + " (truncated write? 0 arenas will load; add arenas and run /hilltop reloadconfig)");
                }
                return schemaWarning == null ? null : Verdict.warning(schemaWarning + " (0 arenas declared)");
            }
            // ④ 至少要有一个竞技场声明了非空 world，否则 ArenaManager.readDefinition 会把它们全部
            //    skip 掉。这里同样只告警不隔离：ArenaManager.load 随后会为每个竞技场打一条
            //    「Skipping invalid arena definition ...」点名原因，可诊断性比整份改名的黑箱好得多。
            boolean anyUsableWorld = false;
            // ⑤ 截断特征（fix-round1 monsters-config-dc-003 + CF9）
            //
            //    旧实现把「键集合被 {world} 覆盖」直接当作截断签名，于是
            //    arenas:<id>: { world: xxx } 会被判 SUSPECT → 整份文件改名 .corrupt →
            //    ArenaManager.load() 清空 registry、本进程拒写。这是误杀：加载器明确接受这种形态。
            //    ArenaManager.validationFailure：「core 缺失是合法的（core == null 表示尚未部署）」，
            //    且 readDefinition 对缺 game 段走 Builder 初值，所以最小竞技场段是合法配置。
            //
            //    **CF9** 又从同一前提里抓出第二个误杀：把「薄段出现在一个饱满竞技场之后」当成
            //    截断证据。这个推理只对**插件写入**成立（写中断只会留下键序前缀），而本文件同样
            //    服务人工编辑——管理员照着仓库文档给第二个竞技场写 `arena2: {world: xxx}` 是完全
            //    合法的部署方式，结果整份 arenas.yml 被改名、所有竞技场消失。
            //    现在两种形态都只 WARNING：真的被截断的那份文件里，尾部薄竞技场会以
            //    「未部署」出现在 /hilltop list 里（可见、可用向导重建），比整份配置消失好得多。
            boolean sawRichArena = false;
            boolean sawEmptyArena = false;
            boolean sawThinAfterRich = false;
            for (String id : arenaIds) {
                ConfigurationSection arena = arenas.getConfigurationSection(id);
                if (arena == null) {
                    continue;
                }
                String world = arena.getString("world");
                if (world != null && !world.isBlank()) {
                    anyUsableWorld = true;
                }
                Set<String> arenaKeys = arena.getKeys(false);
                boolean thin = arenaKeys.stream().allMatch(ARENA_TRUNCATION_ALLOWED_KEYS::contains);
                if (thin && arenaKeys.isEmpty()) {
                    sawEmptyArena = true;
                } else if (thin && sawRichArena) {
                    sawThinAfterRich = true;
                }
                if (!thin) {
                    sawRichArena = true;
                }
            }
            if (!anyUsableWorld) {
                return Verdict.warning("no arena declares a non-blank 'world'"
                        + " (every arena will be skipped; check arenas.*.world)");
            }
            if (sawEmptyArena) {
                return Verdict.warning("an arena section is completely empty"
                        + " (truncated write? that arena will be skipped)");
            }
            if (sawThinAfterRich) {
                return Verdict.warning("an arena declares only " + ARENA_TRUNCATION_ALLOWED_KEYS
                        + " after a fuller arena (truncated write? the minimal form itself is legal)");
            }
            return schemaWarning == null ? null : Verdict.warning(schemaWarning);
        };
    }

    /**
     * {@code nodes.yml} 的哨兵：顶层 {@code nodes} 必须存在且是列表；空列表合法（0 节点是正常状态）。
     *
     * <p><b>这一条保留 fatal</b>（不在 CF9/CF12/D14 的放宽范围内）：{@code NodeSystem.loadNodesFromConfig}
     * 对「不可用」的处理是<b>保留现有节点、拒绝写入</b>，对「可用但没有 nodes 列表」的处理是把这个竞技场
     * 的节点全部判定为已删除并清掉。也就是说，放行一个丢了 {@code nodes:} 键的截断文件，代价是
     * 内存里的节点全没、下一次保存把磁盘上的节点列表也写成空的——这不是「非典型但合法」，
     * 而是加载器无法与「管理员真的想删掉全部节点」区分的形态，只有 {@code nodes: []} 才是后者。</p>
     */
    public static Function<YamlConfiguration, Verdict> nodesValidator() {
        return yaml -> {
            if (hasNoDocument(yaml)) {
                return Verdict.fatal("the file contains no YAML document (only comments or an empty map)");
            }
            return yaml.isList("nodes")
                    ? null
                    : Verdict.fatal("top-level 'nodes' list is missing (a truncated file? write"
                            + " 'nodes: []' if you really want zero nodes)");
        };
    }

    /**
     * {@code game-settings.yml} 的哨兵：已知顶层键的命中数只作为<b>告警</b>，不再作为隔离判据。
     *
     * <p><b>CF12</b>：旧实现要求 ≥3 个已知顶层键，理由是「出厂文件有 19 个键，3 很宽松」。
     * 但加载器的契约是逐键 {@code if (contains)}——缺键 = 保持默认值（{@code ConfigManager}
     * 多处明写），所以一个只写 {@code villager-health: 200.0} + {@code min-players: 2} 的
     * 覆盖文件是完全合法的配置，却被判 SUSPECT、整份改名、本进程拒写，且因为留下
     * {@code .corrupt} 而拒绝从模板重建——与 CF9 同级的不可逆误杀。</p>
     *
     * <p>现在命中不足只打 WARNING：它对管理员仍然有用（「你这份文件里几乎没有一个我认识的键，
     * 是不是放错了文件 / 缩进错了？」），但代价不再是把文件没收。</p>
     *
     * @see #GAME_SETTINGS_KNOWN_TOP_LEVEL_KEYS
     */
    public static Function<YamlConfiguration, Verdict> gameSettingsValidator() {
        return yaml -> {
            if (hasNoDocument(yaml)) {
                return Verdict.fatal("the file contains no YAML document (only comments or an empty map)");
            }
            int hits = 0;
            for (String key : GAME_SETTINGS_KNOWN_TOP_LEVEL_KEYS) {
                if (yaml.contains(key)) {
                    hits++;
                }
            }
            if (hits >= 3) {
                return null;
            }
            // 拼写错误由 ConfigManager.warnUnknownTopLevelKeys 单独点名（它知道每个键的语义），
            // 这里只回答「你这份文件几乎不含我认识的键」——两者不重复刷同一句话。
            return Verdict.warning("only " + hits + " known top-level key(s) present (out of "
                    + GAME_SETTINGS_KNOWN_TOP_LEVEL_KEYS.size() + "); a sparse override file is legal"
                    + " (missing keys keep their defaults), just double-check it is the right file");
        };
    }

    /**
     * {@code monsters-config.yml} 的哨兵：至少 1 个怪物段，且每个怪物段至少命中 1 个已知键。
     *
     * <p><b>为什么不再要求 {@code entity-type}（fix-round1 monsters-config-dc-004）：</b>旧判定
     * 「至少 1 个段带 {@code entity-type}」只对<b>出厂文件</b>成立，对<b>手写文件</b>不成立。
     * 文件头 {@code monsters-config.yml:8-24} 列出的「生效」字段有 10 项，{@code entity-type} 只是
     * 第 1 项；而它恰好是<b>唯一没有 GUI 编辑器</b>的键（其余装备/攻击键都能在怪物设置页改）。
     * 于是「服主只改装备、不写 entity-type」这种完全合法的编辑会被判 SUSPECT，
     * 整份文件被重命名为 {@code *.corrupt}——为一个可选键丢掉全部配置，代价与收益倒挂。</p>
     *
     * <p><b>新判定为什么不算放水：</b>改为「每个怪物段都必须至少命中一个
     * {@link #MONSTER_KNOWN_KEYS}」，覆盖面反而<b>更宽</b>——旧规则只查
     * 「有没有任意一个段带 entity-type」，新规则对<b>每个</b>段都要求它是本插件认识的形态。
     * 真正该拦的形态（0 个段 = 截断在第一个段之前、段内全是拼错/未知键 = 写到一半或写坏）
     * 依然被拦住，只是不再因为缺一个可选键而误杀整份文件。</p>
     */
    public static Function<YamlConfiguration, Verdict> monstersConfigValidator() {
        return yaml -> {
            if (hasNoDocument(yaml)) {
                return Verdict.fatal("the file contains no YAML document (only comments or an empty map)");
            }
            int sections = 0;
            for (String key : yaml.getKeys(false)) {
                ConfigurationSection section = yaml.getConfigurationSection(key);
                if (section == null) {
                    continue; // 顶层标量不是怪物段，不计入也不判可疑
                }
                sections++;
                if (MONSTER_KNOWN_KEYS.stream().noneMatch(section::contains)) {
                    return Verdict.fatal("monster section '" + key + "' has none of the known keys "
                            + MONSTER_KNOWN_KEYS);
                }
            }
            return sections >= 1
                    ? null
                    : Verdict.fatal("no monster section found (file truncated before the first entry?)");
        };
    }

    /**
     * {@code monsters-config.yml} 中「本插件认识的」怪物子键。
     *
     * <p>取文件头 {@code monsters-config.yml:8-24} 两张清单的并集：10 个生效键 + 10 个不生效键。
     * 「不生效」的键也收，是因为出厂文件里确实写着它们（被 {@code game-settings.yml} 覆盖），
     * 它们同样能证明这一段是正常的怪物段而不是截断/拼错的产物。改动时与文件头同步。</p>
     */
    private static final Set<String> MONSTER_KNOWN_KEYS = Set.of(
            "entity-type", "base-damage", "itemsadder-id", "custom-model-data",
            "main-hand", "off-hand", "helmet", "chestplate", "leggings", "boots",
            "display-name", "display-egg", "health", "speed", "hook-velocity",
            "cooldown-ticks", "stun-duration-ticks", "airdrop-mob-count",
            "explode-damage-multiplier", "entity-explosion");

    // display.yml 的哨兵已移出本类，见 DisplayConfigLoader#validator()（D14）。
    //
    // 移走的原因：这条哨兵曾经在本类里自备一份「scoreboard / tab 的已知子键」清单，与
    // DisplayConfigLoader 的解析分支各自演化，于是 refresh-ticks / header-footer-mode /
    // player-name.* 这些加载器零 warning 接受的写法全被判成「bare header (truncated file?)」
    // 并隔离。判定「这份文件像不像展示配置」所依据的知识就是解析器本身，把两者放在同一个
    // 文件里，是唯一能让它们不再漂移的做法。

    /**
     * {@code messages.yml} 的哨兵：{@code en} 或 {@code zh} <b>至少一个</b>是段且 ≥50 个键。
     *
     * <p>不要求两者都在——服主可能只保留一种语言。实测出厂文件 en/zh 各 1012 个键，50 极宽松。</p>
     *
     * <p><b>为什么不跟着 CF9/CF12/D14 一起放宽</b>：这条哨兵不是「形状判断」，而是「这份文件到底
     * 装了多少文案」的<b>内容</b>判断，而且它守的后果与另三条不同——{@code LanguageManager} 在
     * 「磁盘可用」时会走 D4 的出厂文案同步，把缺失的键写回磁盘。一份只剩几个键的 messages.yml
     * 若被判可用，会在下一次同步时被补上一千多个键（服主刻意最小化的文件被就地撑大）。
     * 保持原判级是刻意的：本波只动那三条会产生「误判 → 不可逆隔离」的哨兵。</p>
     */
    public static Function<YamlConfiguration, Verdict> messagesValidator() {
        return yaml -> {
            if (hasNoDocument(yaml)) {
                return Verdict.fatal("the file contains no YAML document (only comments or an empty map)");
            }
            for (String locale : List.of("en", "zh")) {
                ConfigurationSection section = yaml.getConfigurationSection(locale);
                if (section != null && section.getKeys(true).size() >= MESSAGES_MIN_KEYS) {
                    return null;
                }
            }
            return Verdict.fatal("neither 'en' nor 'zh' has at least " + MESSAGES_MIN_KEYS + " keys");
        };
    }

    /** messages.yml 的语言段最少键数（哨兵下限，不是功能约束）。 */
    private static final int MESSAGES_MIN_KEYS = 50;

    /**
     * 「一个竞技场段的键集合若只被这些键覆盖，它<b>可能</b>是截断写产物」——出厂模板的竞技场段永远
     * 有更多键，且 {@code ArenaManager.clearDeploymentData} 只删部署期键、保留 world/enabled/display-name。
     *
     * <p><b>这里只是「必要不充分」条件</b>（fix-round1 monsters-config-dc-003）：光凭键集合不足以定罪，
     * 因为删掉 {@code core} 后的最小竞技场段正是加载器认可的「尚未部署」形态
     * （{@code ArenaManager.validationFailure}：{@code core == null} 合法）。</p>
     *
     * <p><b>CF9 之后它连「附加信号」都不再触发隔离</b>：白名单命中只用于拼一句更具体的 WARNING
     * 文案（空段 / 富段之后的薄段），文件一律照用照写。理由见 {@link #arenasValidator()} ⑤：
     * 「截断只砍文件尾部」只对插件写入成立，对人工编辑的文件不成立——而后者才是这条哨兵的
     * 主要输入。</p>
     */
    private static final Set<String> ARENA_TRUNCATION_ALLOWED_KEYS = Set.of("world");

    /**
     * {@code game-settings.yml} 顶层已知键集合，<b>唯一一份</b>（L66）。
     *
     * <p>它同时服务两个用途：① {@link #gameSettingsValidator()} 判断「这份文件里到底有没有几个
     * 我认识的字」；② {@code ConfigManager.warnUnknownTopLevelKeys()} 点名拼错的顶层键。</p>
     *
     * <p><b>L66：为什么必须收敛成一份。</b>此前本类与 {@code ConfigManager} 各持一份手工镜像，
     * 两处 javadoc 都写着「改动时两处必须同步」——而两份用途不同的清单里，只有一份驱动告警，
     * 另一份驱动（当时的）隔离判据。给 {@code game-settings.yml} 新增一个顶层段时漏改后者，
     * 合法的新段会被「没见过」并在旧实现下把整份文件判可疑。现在只有这一个
     * {@code public static final} 常量，{@code ConfigManager} 直接引用它，
     * {@code SpawnSpreadMergeWhitelistTest} 的相等性测试也就退化成「两边是同一个对象」。</p>
     */
    public static final Set<String> GAME_SETTINGS_KNOWN_TOP_LEVEL_KEYS = Set.of(
            "world-name", "core", "min-players", "max-players", "victory-waves",
            "wave-interval-seconds", "wave-timeout-seconds", "defeat-countdown-seconds",
            "villager-health", "rejoin-timeout-seconds", "empty-arena-end-seconds", "map-restore", "scoreboard",
            "hammer", "fireball", "shop", "starter-kit", "nodes", "spawning",
            "monsters", "waves", "squads");
}
