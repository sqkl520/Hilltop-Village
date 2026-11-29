package com.hilltopvillage.doc;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;

import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;

/**
 * 运行时命令文档生成器（启动时异步写出 {@code commands.md}）。
 *
 * <p>维护义务：本类内容为硬编码文本，修正命令行为/文案时必须与 README 命令表、
 * {@code plugin.yml} usage 同步核对（fix5 M-18 教训：leave 击杀口径、start 前置、
 * 三命令的可选参数行曾与实现脱节）。</p>
 */
public class CommandsDocumentGenerator {

    /**
     * 串行化 {@code commands.md} 的整段写盘（建临时文件 → 写满 → 移动 → 清理）。
     *
     * <p>进程级 {@code static} 锁：写的是同一个数据目录下的同一个文件名，与实例无关。
     * 用 {@link ReentrantLock} 而不是 {@code synchronized}，是为了让「临界区」在代码里
     * 有明确的起止行，测试可以按行观察。</p>
     */
    private static final ReentrantLock WRITE_LOCK = new ReentrantLock();

    private final JavaPlugin plugin;

    /**
     * 本实例使用的原子移动实现。生产环境恒为 {@link #atomicMove}。
     *
     * <p>存在的唯一理由是让 {@code generate()} 这条<b>真实调用链</b>（含降级 WARNING 打到哪里）
     * 能被端到端验证：否则「降级会记一条 WARNING」这句话只有读 javadoc 的人相信，
     * 没有任何测试能证明它真的走到了插件的 logger。</p>
     */
    private final AtomicMover atomicMover;

    public CommandsDocumentGenerator(JavaPlugin plugin) {
        this(plugin, CommandsDocumentGenerator::atomicMove);
    }

    /** 包内可见：供测试注入必然被拒的原子移动，以走完真实的降级分支。 */
    CommandsDocumentGenerator(JavaPlugin plugin, AtomicMover atomicMover) {
        this.plugin = plugin;
        this.atomicMover = atomicMover;
    }

    public void generate() {
        File docFile = new File(plugin.getDataFolder(), "commands.md");
        StringBuilder md = new StringBuilder();

        md.append("# 村民守卫战PLUS — 命令文档\n\n");
        md.append("> 本文档由插件在服务器启动时自动生成/更新。\n");
        md.append("> 最后更新: ").append(new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new java.util.Date())).append("\n\n");
        md.append("---\n\n");

        md.append("## 基础命令\n\n");

        md.append("### `/hilltop join`\n\n");
        md.append("- **功能**: 加入游戏等待队列。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时自动选择可用竞技场）。\n");
        md.append("- **使用示例**: `/hilltop join`\n");
        md.append("- **注意事项**: 需在游戏状态为 WAITING 或 STARTING 时使用，游戏开始后无法加入。\n\n");

        md.append("### `/hilltop leave`\n\n");
        md.append("- **功能**: 退出游戏。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop leave`\n");
        md.append("- **注意事项**: 中途离开只累计击杀/阵亡/修复节点数与获取水晶，不计胜负（胜/负场与场次需要打到结算）。撤离后物品快照原样归还。\n\n");

        md.append("### `/hilltop gui`\n\n");
        md.append("- **功能**: 打开竞技场选择菜单（带状态与人数）。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop gui`\n");
        md.append("- **注意事项**: 仅限玩家使用（控制台不可执行）。菜单中彩色条目代表可加入状态，灰色条目不可加入。\n\n");

        md.append("### `/hilltop lobby`\n\n");
        md.append("- **功能**: 返回大厅。\n");
        md.append("- **权限**: 无（所有玩家可用）；`setspawn` 子命令需 `hilltopvillage.admin`。\n");
        md.append("- **参数**: `setspawn` — 可选（管理员），把当前位置设为大厅出生点。\n");
        md.append("- **使用示例**: `/hilltop lobby`, `/hilltop lobby setspawn`\n");
        md.append("- **注意事项**: 若当前在竞技场中，会先退出该竞技场再传送到大厅；人在任意世界都能回大厅，已站在大厅出生点附近（4 格内）时不重复传送。大厅未配置（`lobby.world` 为空或其世界不存在）时回退到主世界出生点并给出提示。仅限玩家使用。`lobby setspawn` 通常必须在**大厅世界内**执行，位置（含朝向）即刻写入 `arenas.yml` 的 `lobby.spawn` 并即时生效（新登录、大厅复活与 `/hilltop lobby` 立即使用新出生点，无需重启）；若 `lobby.world` 为空或指向的世界不存在，可在**任意世界**执行，此时会一并把 `lobby.world` 写为当前世界并明确播报。\n\n");

        // 顶层快捷命令：与 /hilltop lobby 同一实现（HilltopCommandHandler 在 handle() 开头分流），
        // 因此「注意事项」与上面那条完全重合，这里只写入口差异，避免同一条规则维护两份表述。
        md.append("### `/hub`\n\n");
        md.append("- **功能**: 返回大厅 —— `/hilltop lobby` 的顶层快捷命令。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: 无（多余参数会被拒绝并提示用法）。\n");
        md.append("- **使用示例**: `/hub`\n");
        md.append("- **注意事项**: 行为与 `/hilltop lobby` 完全一致（同一实现），见上一条的全部注意事项。仅限玩家使用。\n\n");

        md.append("### `/lobby [setspawn]`\n\n");
        md.append("- **功能**: 返回大厅 —— `/hilltop lobby` 的顶层快捷命令；`setspawn` 子命令同样可用。\n");
        md.append("- **权限**: 无（所有玩家可用）；`setspawn` 子命令需 `hilltopvillage.admin`。\n");
        md.append("- **参数**: `setspawn` — 可选（管理员），把当前位置设为大厅出生点。\n");
        md.append("- **使用示例**: `/lobby`, `/lobby setspawn`\n");
        md.append("- **注意事项**: 参数原样转发给 `/hilltop lobby`，行为与它完全一致（含大厅世界校验与降级路径），详见上一条。仅限玩家使用。\n\n");

        md.append("### `/hilltop list`\n\n");
        md.append("- **功能**: 列出所有竞技场。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop list`\n");
        md.append("- **注意事项**: 显示每个竞技场的编号、名称、状态与当前人数。\n\n");

        md.append("### `/hilltop status`\n\n");
        md.append("- **功能**: 查看当前游戏状态。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: 可选 `[竞技场]` — 不填时按你所在的场 → 默认场依次解析。\n");
        md.append("- **使用示例**: `/hilltop status`, `/hilltop status arena2`\n");
        md.append("- **注意事项**: 显示内容包括竞技场、游戏状态、当前波次、场内玩家数、存活怪物数、能量节点状态等。\n\n");

        md.append("### `/hilltop stats [玩家名]`\n\n");
        md.append("- **功能**: 查看自己或他人的统计。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: `[玩家名]` — 可选，指定要查看的玩家（不填则查看自己）。\n");
        md.append("- **使用示例**: `/hilltop stats`, `/hilltop stats Steve`\n");
        md.append("- **注意事项**: 显示胜率、K/D、修复节点数、累计获取能量水晶、最高波次等持久化数据。控制台执行时需带玩家名。\n\n");

        md.append("### `/hilltop top <类型>`\n\n");
        md.append("- **功能**: 查看排行榜。\n");
        md.append("- **权限**: 无（所有玩家可用）。\n");
        md.append("- **参数**: `<类型>` — 排行榜类型：`kills` / `wins` / `games` / `best-wave` / `nodes` / `deaths` / `crystals`（前 10 名）。\n");
        md.append("- **使用示例**: `/hilltop top kills`, `/hilltop top crystals`\n");
        md.append("- **注意事项**: 无参数或类型无效时会列出可用类型。`crystals` = 累计击杀获取的能量水晶榜。\n\n");

        md.append("### `/hilltop hammer`\n\n");
        md.append("- **功能**: 获取神圣之锤（Sacred Hammer）。\n");
        md.append("- **权限**: `hilltopvillage.admin`（管理员；普通玩家请通过村民商店购买）。\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop hammer`\n");
        // fix6 Y3-M-09：原句「每位玩家同时只能持有一把锤子」失实（该限制从未存在，
        // 命令与商店均无条件发放，冷却按 UUID 记、与持有多寡无关）
        md.append("- **注意事项**: 锤子右键可触发蓄力重击（Smash），左键为普通攻击。可重复获取多把锤子，它们共享同一冷却（冷却按玩家计算，与持有数量无关）。\n\n");

        md.append("### `/hilltop fireball`\n\n");
        md.append("- **功能**: 获取烈焰蛋（Fireball）。\n");
        md.append("- **权限**: `hilltopvillage.admin`（管理员；普通玩家请通过村民商店购买）。\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop fireball`\n");
        md.append("- **注意事项**: 右键投掷，命中后爆炸造成范围伤害与击退。仅限玩家使用。\n\n");

        md.append("### `/hilltop help`\n\n");
        md.append("- **功能**: 查看命令帮助。\n");
        md.append("- **权限**: 无（所有玩家可用；管理段按权限裁剪）。\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop help`\n");
        md.append("- **注意事项**: 列出所有可用命令及简要说明。展示内容按执行者权限裁剪——普通玩家只看到玩家命令，管理员（`hilltopvillage.admin`）额外看到管理段。\n\n");

        md.append("### `/hilltop lang <en|zh>`\n\n");
        md.append("- **功能**: 切换插件语言显示。\n");
        md.append("- **权限**: 无（所有玩家可用；改**全服默认**并落盘需 `hilltopvillage.admin`）。\n");
        md.append("- **参数**: `<en|zh>` — 目标语言代码，en = English，zh = 中文。\n");
        md.append("- **使用示例**: `/hilltop lang en`, `/hilltop lang zh`\n");
        md.append("- **注意事项**: 切换后你收到的消息将以所选语言显示。普通玩家的偏好是**本次会话有效**（重登后回到全服默认）；管理员/控制台执行则同时更新全服默认并保存到 config.yml。消息文本可在 `plugins/HilltopVillage/messages.yml` 中自定义编辑。\n\n");

        md.append("---\n\n");
        md.append("## 管理命令\n\n");
        md.append("> 以下命令需要 `hilltopvillage.admin` 权限。\n\n");

        md.append("### `/hilltop start`\n\n");
        md.append("- **功能**: 启动游戏。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时按你所在的场 → 默认场依次解析；`enable`/`disable` 才是按所在世界）。\n");
        md.append("- **使用示例**: `/hilltop start`\n");
        md.append("- **注意事项**: 需已完成部署——玩家出生点与怪物刷怪点两套坐标各至少 1 个（用 `/hilltop setup` 向导或 `/hilltop deploy addspawn` / `addmobspawn` 配置），且人数达到本场下限。\n\n");

        md.append("### `/hilltop stop`\n\n");
        md.append("- **功能**: 停止当前游戏。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时按你所在的场 → 默认场依次解析；`enable`/`disable` 才是按所在世界）。\n");
        md.append("- **使用示例**: `/hilltop stop`\n");
        md.append("- **注意事项**: 强制结束游戏，所有进行中的波次和怪物将被清除，如需重新开始请再次执行 start 命令。\n\n");

        md.append("### `/hilltop arenas`\n\n");
        md.append("- **功能**: 查看详细竞技场状态与故障原因。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop arenas`\n");
        md.append("- **注意事项**: 逐场展示状态、玩家数、世界加载情况，并标注未部署 / 世界缺失 / 配置禁用等故障原因及处置提示。\n\n");

        md.append("### `/hilltop enable [竞技场]`\n\n");
        md.append("- **功能**: 将竞技场加入启用队列。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时优先按管理员所在世界解析）。\n");
        md.append("- **使用示例**: `/hilltop enable`, `/hilltop enable arena2`\n");
        md.append("- **注意事项**: 加入队列后要等世界加载与初始化完成，状态变为「就绪」后才可加入。已就绪 / 已在队列中的竞技场会提示而不会重复入队。\n\n");

        md.append("### `/hilltop disable [竞技场]`\n\n");
        md.append("- **功能**: 禁用竞技场用于维护。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时优先按管理员所在世界解析）。\n");
        md.append("- **使用示例**: `/hilltop disable`, `/hilltop disable arena2`\n");
        md.append("- **注意事项**: 踢出玩家并从可加入列表移除。**对局进行中会被拒绝**，请等本局结束。禁用后立即重新启用会有几秒隔离等待（等上一局的地图回滚跑完）。\n\n");

        md.append("### `/hilltop build`\n\n");
        md.append("- **功能**: 切换大厅建造模式。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop build`\n");
        md.append("- **注意事项**: 开启后临时解除大厅保护，用于整修大厅；再次执行关闭。**仅大厅世界可用**——不在大厅世界（且当前未处于建造模式）执行会收到 `build.not-in-lobby` 提示并被拒绝。仅限玩家使用。\n\n");

        md.append("### `/hilltop tps`\n\n");
        md.append("- **功能**: TPS / MSPT 诊断。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop tps`\n");
        md.append("- **注意事项**: 输出服务器与对局双层级诊断信息（TPS/MSPT、内存、在线/对局玩家、波次、怪物、节点、各世界实体/区块计数）。MSPT 超过 50ms 时附排查建议。\n\n");

        md.append("### `/hilltop deploy`\n\n");
        md.append("- **功能**: 打开管理员部署菜单。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy`\n");
        md.append("- **注意事项**: 显示当前部署状态、所有可用的部署子命令及说明。搭配以下子命令使用。\n\n");

        md.append("### `/hilltop deploy setcore`\n\n");
        md.append("- **功能**: 将管理员当前所在坐标设置为游戏核心位置。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy setcore`\n");
        md.append("- **注意事项**: 核心是村庄守卫的核心建筑，怪物将以此为目标。请站在核心上方执行命令。设置后会播放粒子效果作为视觉反馈。\n\n");

        md.append("### `/hilltop deploy setwaiting`\n\n");
        md.append("- **功能**: 将管理员当前所在坐标设置为本竞技场的等待区（玩家 `/hilltop join` 后、开局前的落点）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy setwaiting`\n");
        md.append("- **注意事项**: 等待区是**可选**项，写入 `arenas.yml` 的 `arenas.<id>.waiting-location`；不设置时玩家会在核心重生点上等待开局。对局进行中会拒绝（等待区只影响之后加入的玩家）。与部署向导第 2 步的 [设为等待区] 按钮等价。\n\n");

        md.append("### `/hilltop deploy addspawn`\n\n");
        md.append("- **功能**: 将管理员当前所在坐标添加为玩家出生点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy addspawn`\n");
        md.append("- **注意事项**: 玩家出生点是开局时玩家被传送到的位置（阵亡复活用核心坐标，不是这里）；**不**影响怪物刷怪。至少需要 1 个玩家出生点才能开局。可设置多个，粒子预览统一显示为绿色。站在想要的位置执行命令即可精准记录坐标。\n\n");

        md.append("### `/hilltop deploy listspawns`\n\n");
        md.append("- **功能**: 列出所有已设置的玩家出生点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy listspawns`\n");
        md.append("- **注意事项**: 显示每个出生点的编号、坐标。编号从 1 开始，用于 delspawn 命令。\n\n");

        md.append("### `/hilltop deploy delspawn <编号>`\n\n");
        md.append("- **功能**: 删除指定编号的玩家出生点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `<编号>` — 出生点编号（从 1 开始；用 listspawns 查看）。\n");
        md.append("- **使用示例**: `/hilltop deploy delspawn 2`\n");
        md.append("- **注意事项**: 删除后剩余出生点的编号会前移，请重新用 listspawns 确认编号。\n\n");

        md.append("### `/hilltop deploy showparticles`\n\n");
        md.append("- **功能**: 在所有玩家出生点周围展示粒子效果（30 秒）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy showparticles`\n");
        md.append("- **注意事项**: 只展示**玩家出生点**（绿色光柱 + 环绕螺旋），不涉及怪物刷怪点 / 节点 / 村民 / 商店。无出生点时会提示 `particles.no-spawnpoints` 且不产生任何粒子。重复执行会重置计时。其它点位类型的粒子预览请用 `/hilltop setup` 各步骤里的 [显示粒子] 按钮。\n\n");

        md.append("### `/hilltop deploy clearspawns`\n\n");
        md.append("- **功能**: 清除所有玩家出生点（需二次确认）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy clearspawns`\n");
        md.append("- **注意事项**: 执行后需在 15 秒内输入 `/hilltop deploy confirmclear` 确认。超时或未确认则操作取消。清除后仍需重新添加出生点，否则无法开局（本操作不影响怪物刷怪点）。\n\n");

        md.append("### `/hilltop deploy confirmclear`\n\n");
        md.append("- **功能**: 确认清除所有玩家出生点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy confirmclear`\n");
        md.append("- **注意事项**: 此命令仅在 `/hilltop deploy clearspawns` 执行后 15 秒内有效。\n\n");

        md.append("### `/hilltop deploy addmobspawn`\n\n");
        md.append("- **功能**: 将管理员当前所在坐标添加为怪物刷怪点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy addmobspawn`\n");
        md.append("- **注意事项**: 怪物从刷怪点周围生成。若未设置独立刷怪点，旧存档会回退用玩家出生点刷怪，但新部署请两套点各设至少 1 个（`/hilltop start` 会检查）。可设置多个。\n\n");

        md.append("### `/hilltop deploy listmobspawns`\n\n");
        md.append("- **功能**: 列出所有已设置的怪物刷怪点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy listmobspawns`\n");
        md.append("- **注意事项**: 显示每个刷怪点的编号、坐标。编号从 1 开始，用于 delmobspawn 命令。\n\n");

        md.append("### `/hilltop deploy delmobspawn <编号>`\n\n");
        md.append("- **功能**: 删除指定编号的怪物刷怪点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `<编号>` — 刷怪点编号（从 1 开始；用 listmobspawns 查看）。\n");
        md.append("- **使用示例**: `/hilltop deploy delmobspawn 1`\n");
        md.append("- **注意事项**: 删除后剩余刷怪点的编号会前移。\n\n");

        md.append("### `/hilltop deploy clearmobspawns`\n\n");
        md.append("- **功能**: 清除所有怪物刷怪点（需二次确认）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy clearmobspawns`\n");
        md.append("- **注意事项**: 执行后需在 15 秒内输入 `/hilltop deploy confirmclearmob` 确认。清除后怪物将回退到玩家出生点刷怪。\n\n");

        md.append("### `/hilltop deploy confirmclearmob`\n\n");
        md.append("- **功能**: 确认清除所有怪物刷怪点。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy confirmclearmob`\n");
        md.append("- **注意事项**: 此命令仅在 `/hilltop deploy clearmobspawns` 执行后 15 秒内有效。\n\n");

        md.append("### `/hilltop deploy reloadnodes`\n\n");
        md.append("- **功能**: 从 `nodes.yml` 重新读取节点注册表。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy reloadnodes`\n");
        md.append("- **注意事项**: 只重新读取注册表，**不**扫描世界方块（节点注册请用向导第 4 步 [添加节点]，已废弃扫描式命令）。\n\n");

        md.append("### `/hilltop deploy setshop`\n\n");
        md.append("- **功能**: 将管理员当前所在坐标设为商店 NPC 位置，并立即生成商店村民。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy setshop`\n");
        md.append("- **注意事项**: 需站在目标竞技场世界内执行。位置按竞技场持久化在 `arenas.yml` 的 `arenas.<id>.shop-npc`，可重复执行覆盖旧位置（NPC 先移除再生成）。与向导第 6 步 [设置商店位置] 等效。\n\n");

        md.append("### `/hilltop deploy clearshop`\n\n");
        md.append("- **功能**: 清除本竞技场的商店 NPC（位置条目 + 实体）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy clearshop`\n");
        md.append("- **注意事项**: 删除 `arenas.yml` 的 `arenas.<id>.shop-npc` 并移除「正站在本竞技场世界」的商店村民实体（商店 NPC 为插件级单例，别处竞技场 / 大厅的商店不受影响）。**对局进行中会被拒绝**，需先 `/hilltop stop`。清除后商店变为「未设置」，向导第 7 步与最终确认会重新要求设置。\n\n");

        md.append("### `/hilltop deploy addvillager`\n\n");
        md.append("- **功能**: 将管理员当前所在坐标登记为村民位置。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy addvillager`\n");
        md.append("- **注意事项**: 村民是怪物进攻的目标，**全部阵亡则对局失败**。至少需要 1 个。可多次执行登记多个村民。\n\n");

        md.append("### `/hilltop deploy listvillagers`\n\n");
        md.append("- **功能**: 列出所有已登记的村民。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy listvillagers`\n");
        md.append("- **注意事项**: 显示每个村民的编号、坐标。编号从 1 开始，用于 delvillager 命令。\n\n");

        md.append("### `/hilltop deploy delvillager <编号>`\n\n");
        md.append("- **功能**: 删除指定编号的村民。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `<编号>` — 村民编号（从 1 开始；用 listvillagers 查看）。\n");
        md.append("- **使用示例**: `/hilltop deploy delvillager 2`\n");
        md.append("- **注意事项**: 删除后剩余村民的编号会前移。\n\n");

        md.append("### `/hilltop deploy clearvillagers`\n\n");
        md.append("- **功能**: 清除所有村民（需二次确认）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy clearvillagers`\n");
        md.append("- **注意事项**: 执行后需在 15 秒内输入 `/hilltop deploy confirmclearvillagers` 确认。清除后需重新登记，否则无法开局（村民为必填项）。\n\n");

        md.append("### `/hilltop deploy confirmclearvillagers`\n\n");
        md.append("- **功能**: 确认清除所有村民。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop deploy confirmclearvillagers`\n");
        md.append("- **注意事项**: 此命令仅在 `/hilltop deploy clearvillagers` 执行后 15 秒内有效。\n\n");

        md.append("### `/hilltop setup`\n\n");
        md.append("- **功能**: 8 步引导式部署向导（世界 → 核心 → 出生点+刷怪点 → 节点 → 村民 → 商店 → 预览 → 完成）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无（向导进行中可用 `goto <步骤>` 回跳）。\n");
        md.append("- **使用示例**: `/hilltop setup`\n");
        md.append("- **注意事项**: 需站在目标竞技场世界内执行；每步自动保存，可随时 [保存并返回大厅] 后回来继续。完成收尾时该竞技场自动加入启用队列（`enabled: true` 时）。一般通过聊天栏可点击按钮操作，无需手动输入子命令。\n\n");

        md.append("### `/hilltop manage`\n\n");
        md.append("- **功能**: 打开竞技场管理 GUI。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop manage`\n");
        md.append("- **注意事项**: 仅限玩家在游戏内使用。列表页展示全部已配置的竞技场（含已禁用、未部署、世界未加载的），点击进入详情页可查看生成点 / 能量节点 / 村民 / 商店 NPC 与对局参数；左键条目可传送到该坐标，右键删除单条，Shift+左键预览粒子。详情页还提供启用 / 禁用竞技场与「恢复初始状态」（重置）：重置会踢出场内玩家、清空该竞技场的全部部署数据与节点，并强制回滚地图方块，需要二次确认；对局进行中或正在启用队列加载中的竞技场会被拒绝，重置后因核心坐标被清空需重新部署才能再次启用。\n\n");

        md.append("### `/hilltop reloadconfig`\n\n");
        md.append("- **功能**: 重新加载游戏配置文件。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop reloadconfig`\n");
        md.append("- **注意事项**: 同时从 `game-settings.yml`（波次配置、怪物基础属性、锤子参数、节点设置等）与 `monsters-config.yml`（怪物实体类型、攻击伤害、装备与模型）重新加载配置，并重新读取 `arenas.yml` 的竞技场定义，无需重启服务器即可使修改生效。进行中的对局仍沿用开局时的设置；若 `arenas.yml` 此前损坏被隔离、本次已修好，本命令会把竞技场定义读回来（必要时按 `settings.auto-start-arenas` 重新启用），无需重启。`arenas.yml` 里 `enabled: true/false` 的**翻转会立即生效**（当场入队 / 退役）；`game.*` 四个游戏参数只对**之后新建的实例**生效，已加载的竞技场保持开局时的数值，需 `/hilltop disable` + `/hilltop enable` 或改用 `/hilltop manage` 的参数页。\n\n");

        md.append("### `/hilltop shop reload`\n\n");
        md.append("- **功能**: 重载商店配置文件 `shop.yml`。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop shop reload`\n");
        md.append("- **注意事项**: 无需重启即可刷新商店商品、价格与货币设置。\n\n");

        md.append("### `/hilltop shop give <玩家> [数量]`\n\n");
        md.append("- **功能**: 给在线玩家发放商店货币（能量水晶）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `<玩家>` — 在线玩家名；`[数量]` — 发放数量（默认 1，上限 6400）。\n");
        md.append("- **使用示例**: `/hilltop shop give Steve 64`\n");
        md.append("- **注意事项**: 这是服主手工发放货币的**唯一正确方式**。货币靠物品内的 PDC 标记识别，用原版 `/give` 发放或用铁砧改名得到的绿宝石**不会**被商店当作货币，无法用于购买。背包放不下的部分会掉落在目标玩家脚下。**任何世界均可用（含大厅）** —— 目标玩家在大厅时同样可以收到货币，可用于活动奖励、补偿等场景。\n\n");

        md.append("### `/hilltop wave clear [竞技场]`\n\n");
        md.append("- **功能**: 强制清除当前波所有存活怪物并结束该波（进入休整期）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时按你所在的场 → 默认场依次解析）。\n");
        md.append("- **使用示例**: `/hilltop wave clear`, `/hilltop wave clear arena2`\n");
        md.append("- **注意事项**: 仅在波次进行中（RUNNING）有效；强制清除的怪物**不掉落货币、不计击杀统计**，并向全场广播说明。休整期执行会被拒绝并提示改用 `wave skip`。字段 `wave-timeout-seconds` 默认为 0（自动超时保险已禁用），本命令是卡怪时的手动兜底。\n\n");

        md.append("### `/hilltop wave skip [竞技场]`\n\n");
        md.append("- **功能**: 跳过休整期，立即开始下一波（一步到位）。\n");
        md.append("- **权限**: `hilltopvillage.admin`\n");
        md.append("- **参数**: `[竞技场]` — 可选，竞技场 ID（不填时按你所在的场 → 默认场依次解析）。\n");
        md.append("- **使用示例**: `/hilltop wave skip`, `/hilltop wave skip arena2`\n");
        md.append("- **注意事项**: 休整期直接开新波；波次进行中执行则先强制清波再立即开始下一波。人数低于该竞技场下限时拒绝（不判负）。越过最后一波时正常走胜利结算。\n\n");

        md.append("---\n\n");
        md.append("## 配置中心命令\n\n");
        md.append("> 以下命令需要 `hilltopvillage.config.admin` 权限。\n\n");

        md.append("### `/hilltop config`\n\n");
        md.append("- **功能**: 打开游戏配置 GUI 菜单。\n");
        md.append("- **权限**: `hilltopvillage.config.admin`\n");
        md.append("- **参数**: 无。\n");
        md.append("- **使用示例**: `/hilltop config`\n");
        md.append("- **注意事项**: 通过 GUI 界面配置游戏规则、锤子参数、节点设置、怪物属性和波次组合。左键/右键/Shift+点击可进行不同操作。关闭菜单后自动保存配置。\n\n");

        md.append("### `/hilltop config nodes repairitem <材料名>`\n\n");
        md.append("- **功能**: 设置修复能量节点所需的物品材料。\n");
        md.append("- **权限**: `hilltopvillage.config.nodes`\n");
        md.append("- **参数**: `<材料名>` — Minecraft 材料名称（如 IRON_INGOT、GOLD_INGOT）。\n");
        md.append("- **使用示例**: `/hilltop config nodes repairitem IRON_INGOT`\n");
        md.append("- **注意事项**: 材料名需使用大写英文，且必须为有效的 Minecraft 材料枚举名。\n\n");

        md.append("---\n\n");
        md.append("## 权限节点\n\n");
        md.append("| 权限节点 | 说明 |\n");
        md.append("|---|---|\n");
        md.append("| `hilltopvillage.admin` | 管理员权限，包含 start/stop/deploy/reloadconfig/enable/disable/arenas/hammer/fireball/build/tps/wave 等（`help` 不在其列：所有玩家可用，内容按权限裁剪） |\n");
        md.append("| `hilltopvillage.config.admin` | 配置中心管理员权限，包含 config 主命令 |\n");
        md.append("| `hilltopvillage.config.rules` | 游戏规则配置权限 |\n");
        md.append("| `hilltopvillage.config.items` | 锤子与物品参数配置权限 |\n");
        md.append("| `hilltopvillage.config.nodes` | 能量节点配置权限 |\n");
        md.append("| `hilltopvillage.config.monsters` | 怪物属性配置权限 |\n");
        md.append("| `hilltopvillage.config.waves` | 波次组合配置权限 |\n\n");

        md.append("---\n\n");
        md.append("## 注意事项\n\n");
        md.append("1. **命令别名**: `/hilltop` 命令也可使用 `/hv` 或 `/htv` 作为别名。\n");
        md.append("2. **控制台限制**: 采用黑名单模型——仅以下命令不可由控制台执行：`join` / `leave` / `lobby` / `gui` / `hammer` / `fireball` / `setup` / `deploy` / `config` / `manage` / `build`。其余命令（含 `status` / `reloadconfig` / `start` / `stop` / `enable` / `disable` / `arenas` / `list` / `stats`（带玩家名） / `top` / `tps` / `help` / `lang` / `shop reload` / `shop give` / `wave clear` / `wave skip`）均可在控制台执行（管理命令仍需 OP / `hilltopvillage.admin` 权限）。\n");
        // fix6 Y3-M-10：原链路缺节点/村民/商店三必填，且把 reloadnodes（仅重读文件）排进流程
        // 暗示它负责注册节点——照链操作会得到 0 节点 + 0 村民的可开局场
        md.append("3. **部署流程**: 建议直接运行 `/hilltop setup` 向导完成部署（8 步引导，含节点 / 村民 / 商店三个必填项）。手动命令顺序：`setcore → addspawn → addmobspawn → addvillager → setshop → start`（节点请在向导第 4 步添加；`reloadnodes` 仅重读 nodes.yml，不扫描地图）。\n");
        md.append("4. **配置保存**: 使用 GUI 关闭菜单时配置会自动保存，`/hilltop reloadconfig` 用于手动重载外部编辑的配置。\n");
        md.append("5. **粒子展示**: `/hilltop deploy showparticles` 只画当前已设置的**玩家出生点**（绿色）；没有任何出生点时会提示 `particles.no-spawnpoints`，不产生粒子。其它点位类型的粒子预览在 `/hilltop setup` 向导各步骤的 [显示粒子] 按钮里。\n");
        md.append("6. **多语言**: 使用 `/hilltop lang <en|zh>` 切换语言。所有消息文本可在 `plugins/HilltopVillage/messages.yml` 中自定义编辑。\n");

        final String content = md.toString();
        final java.util.logging.Logger logger = plugin.getLogger();
        Bukkit.getScheduler().runTaskAsynchronously(plugin, () -> {
            try {
                writeAtomically(docFile.toPath(), content.getBytes(StandardCharsets.UTF_8),
                        (source, target) -> moveIntoPlace(source, target,
                                atomicMover, logger::warning));
                logger.info("Command reference generated: " + docFile.getAbsolutePath());
            } catch (IOException e) {
                logger.warning("Failed to generate the command reference commands.md: " + e.getMessage());
            }
        });
    }

    /**
     * 原子写：同目录临时文件 + {@code ATOMIC_MOVE}（唯一降级路径是 {@link AtomicMoveNotSupportedException}）。
     *
     * <p>为什么不能直接写目标文件：{@code Files.write} 会先截断再写，崩溃、磁盘满、权限变化或
     * 并发读取都会看到空文件/半截文档；而本类只在启动时生成一次，没有重试，也没有旧版本可回退。</p>
     *
     * <p><b>保证的边界（诚实版，不要在这里写「失败一律保留旧目标」）：</b></p>
     * <ul>
     *   <li><b>主路径（{@code ATOMIC_MOVE} 成功）</b>：确实要么是完整的旧文档，要么是完整的新文档，
     *       中途失败不会留下半截内容。</li>
     *   <li><b>降级路径（文件系统不支持原子替换）</b>：降级用的是<b>非原子</b>的
     *       {@code Files.move(REPLACE_EXISTING)}。在 Windows 上它的实现是
     *       <b>先删除目标、再改名</b>（JDK {@code sun/nio/fs/WindowsFileCopy.move}：
     *       {@code DeleteFile(targetPath)} 之后才 {@code MoveFileEx(..., 0)}），
     *       所以改名一旦失败，<b>旧文档已经没了</b>——这条路径<b>不保留旧目标</b>。</li>
     * </ul>
     *
     * <p>降级路径只在临时文件与目标同目录、但该文件系统仍不支持原子替换时出现
     * （SMB 网络盘、FUSE / VirtualBox 共享目录、部分 NFS 等；本地 NTFS / ext4 / APFS 上不可达）。
     * 由于它一旦发生就可能丢旧文件，降级会记一条 WARNING 点名 {@code ATOMIC_MOVE} 不受支持，
     * 让运维能从日志判断「这份文档所在的位置不适合原子替换」。之所以不在此处做
     * 「备份旧目标 → 失败则还原」：在不支持原子替换的文件系统上，还原本身也只能靠非原子写，
     * 那个窗口无法真正关闭；而 {@code commands.md} 是每次启动都会重新生成的可再生产物，
     * 丢失的代价是「某次启动没有文档」，不是数据损失。真实保证靠日志暴露，不靠这段还原假象。</p>
     *
     * <p><b>并发</b>：本方法对同一 JVM 内的调用是串行的（{@link #WRITE_LOCK}）。
     * 没有它，两个线程会各自 {@code createTempFile}、各自 {@code move}：主路径上后移动者
     * 静默覆盖先移动者；降级路径（先删目标再改名）上两次移动重叠会真的丢文件。
     * 锁覆盖「建临时文件 → 写满 → 移动 → 清理」整段，而不只是 {@code move} 那一行。
     * 临时文件在 {@code finally} 里清理。</p>
     */
    static void writeAtomically(Path target, byte[] content) throws IOException {
        // 这条重载没有插件 logger 可用，但绝不能因此把降级告警吞掉（那会让「降级一定会被记录」
        // 这条 javadoc 承诺在最容易被人顺手调用的入口上失效）。用类名 logger 兜底。
        writeAtomically(target, content, (source, destination) -> moveIntoPlace(source, destination,
                CommandsDocumentGenerator::atomicMove,
                java.util.logging.Logger.getLogger(CommandsDocumentGenerator.class.getName())::warning));
    }

    /**
     * 包内可见的移动接缝：只为故障注入（测试）存在，生产路径始终走
     * {@link #moveIntoPlace}（含真实的降级分支）。
     */
    static void writeAtomically(Path target, byte[] content, MoveStep moveStep) throws IOException {
        WRITE_LOCK.lock();
        try {
            Path absoluteTarget = target.toAbsolutePath();
            Path parent = absoluteTarget.getParent();
            if (parent != null && !Files.isDirectory(parent)) {
                Files.createDirectories(parent);
            }
            Path tmp = Files.createTempFile(parent, absoluteTarget.getFileName() + ".", ".tmp");
            try {
                Files.write(tmp, content);
                moveStep.move(tmp, absoluteTarget);
            } finally {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanupFailure) {
                    // 清理失败也必须是可观测的：为了一个 IO 失败去调 DeleteOnExitHook 会在
                    // 类初始化里再取一次锁（JDK DeleteOnExitHook 的 add() 是 synchronized），
                    // 而临时文件本身已被删掉/被搬走的情况下这个附加动作几乎没有价值。
                    java.util.logging.Logger.getLogger(CommandsDocumentGenerator.class.getName())
                            .warning("Could not delete the temporary command-document file " + tmp
                                    + ": " + cleanupFailure.getMessage());
                }
            }
        } finally {
            WRITE_LOCK.unlock();
        }
    }

    /**
     * 把暂存文件搬到最终位置：先试原子移动，文件系统不支持时降级为非原子移动。
     *
     * <p>抽成包内可见的独立方法是为了让<b>降级分支本身</b>可被直接执行。
     * 此前它藏在 {@code private} 方法里，测试只能替换整个 {@link MoveStep} 接缝，
     * 异常在删除任何文件之前就抛出，于是这段生产逻辑从未被任何测试执行过。</p>
     *
     * @param atomicMove   真正执行原子移动的一步；测试注入一个必然抛
     *                     {@link AtomicMoveNotSupportedException} 的实现，用来把控制流
     *                     推进下面的 catch 分支。<b>被跳过的只有「原子移动」这一步，
     *                     catch 分支里的逻辑全部是生产代码。</b>
     * @param warningSink 降级告警的接收端（生产环境是插件 logger 的 WARNING）
     */
    static void moveIntoPlace(Path source, Path target, AtomicMover atomicMove,
            Consumer<String> warningSink) throws IOException {
        try {
            atomicMove.move(source, target);
        } catch (AtomicMoveNotSupportedException fallback) {
            // 到这里的代价必须让运维看得见：下面这次移动在 Windows 上是「先删目标、再改名」，
            // 改名失败就是旧文档已经没了（见 writeAtomically 的 javadoc）。
            warningSink.accept("The file system at " + target
                    + " does not support ATOMIC_MOVE; falling back to a NON-atomic replace."
                    + " On Windows this deletes the previous file before renaming, so a failure"
                    + " there leaves no commands.md behind (it is regenerated on the next start)."
                    + " Cause: " + fallback.getMessage());
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** 真正的一次原子移动；单独成方法以便 {@link #moveIntoPlace} 可被注入替换。 */
    private static void atomicMove(Path source, Path target) throws IOException {
        Files.move(source, target,
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    /** 原子移动接缝：只被 {@link #moveIntoPlace} 使用，测试用它注入「文件系统不支持」。 */
    @FunctionalInterface
    interface AtomicMover {
        void move(Path source, Path target) throws IOException;
    }

    /** 移动接缝：{@link IOException} 原样上抛，由 {@code generate()} 的 catch 记 WARNING。 */
    @FunctionalInterface
    interface MoveStep {
        void move(Path source, Path target) throws IOException;
    }
}
