[English](README-EN.md) | 简体中文

# Hilltop Village 峰上村庄守卫战

**面向 Paper 服务器的合作 PvE 塔防插件** —— 多名玩家共同守护村民与能量节点，抵御逐波增强的怪物。与常见的竞技类小游戏插件不同，它主打**合作**：没有对抗队伍，输赢取决于全队能否一起撑过全部波次。

[![build](https://github.com/DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense/actions/workflows/build.yml/badge.svg)](https://github.com/DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense/actions/workflows/build.yml)
[![release](https://img.shields.io/github/v/release/DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense?include_prereleases&label=release)](https://github.com/DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense/releases)
[![license](https://img.shields.io/github/license/DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense?label=license)](LICENSE)

## 快速开始

```bash
# 1. 下载最新 JAR（或从 Releases 页面取）
gh release download --repo DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense \
    --pattern "*SNAPSHOT*.jar" --dir plugins/

# 2. 服务器要求：Paper 1.21.4+ / Java 21，放进 plugins/ 后重启

# 3. 进游戏，跟随 8 步向导把地图点位配完
/hilltop setup

# 4. 大厅出生点单独设一次（向导不碰这个）
/lobby setspawn

# 5. 开局
/hilltop join
```

首次启动会在 `plugins/HilltopVillage/` 生成全部配置文件，其中 `display.yml` 控制侧边栏与 Tab 栏布局。

> 📷 **截图区** —— 仓库目前还没有可用的游戏内截图。欢迎通过 Issue 提交，会补到这一节。

> ⚠️ **关于这个项目** —— 由一名中学生独立开发，AI 辅助编码。问题与建议请开 Issue；喜欢就点个 star。

## 功能特性

**玩法**

- **合作塔防玩法** —— 多名玩家组队，守护村民不被怪物杀光，撑过全部波次即为胜利
- **波次进攻系统** —— 怪物逐波来袭，难度递增，每波之间有休整期
- **能量节点系统** —— 重生锚方块作为能量节点，为附近玩家提供抗性提升 + 生命恢复 Buff；可被怪物破坏、可用世界树汁液修复；**全部被摧毁后玩家无法复活**
- **待保护村民** —— 只有怪物能伤害村民（玩家攻击与活埋/摔落/岩浆/溺水/爆炸/雷击/火/仙人掌等环境伤害全部无效），村民固定在部署位置不会走失；**村民全部阵亡即游戏失败**（数量由管理员部署决定）
- **死亡与重生** —— 阵亡后旁观等待下一波刷新，在核心复活；无活跃节点则无法复活
- **神圣重锤** —— 右键腾空蓄力猛击，从高处砸向地面，造成三档范围伤害 + 粒子冲击波 + 余震减速，支持 ItemsAdder 自定义模型；猛击有冷却（默认 8 秒）与使用次数上限（默认 30 次，耗尽碎裂需商店回购），跳砸与修节点仅在对局进行中可用
- **烈焰蛋** —— 仿起床战争 Fireball，右键投掷、飞行焰火粒子轨迹、命中爆炸范围伤害 + 击退 + 点燃（对玩家零伤害只弹飞不点燃，全技能零友伤），待保护村民完全豁免且不再触发近炸，冷却可配置
- **村民商店** —— 击杀波次怪物必掉能量水晶（默认每次 1~2 个，数量区间可调，且按怪种区分：打难打的怪更值），右键商店村民打开商店 GUI 购买道具；商品、价格、槽位全部可在 `shop.yml` 自定义；装备成长线：铁剑→钻石剑→下界合金剑与铁/钻石护甲散件（皮革套开局赠送）
- **特殊怪物 AI** —— 自爆甲虫（冲向节点自爆，自爆附带实体爆炸可配开关）、钩爪猎手（远程钩抓玩家 + 失明）、飞行抛投者（空降僵尸群），每种怪物可配盔甲/武器/自定义模型

**架构与体验**

- **多竞技场支持** —— 大厅 + 多个独立竞技场世界，可同时开多局互不干扰；玩家通过 `/hilltop gui` 选图加入
- **大厅系统** —— 进服统一落在大厅；大厅内禁止破坏/受伤/饥饿/天气，管理员可用 `/hilltop build` 临时解除
- **侧边栏记分板** —— 实时显示波次、存活、等待复活、节点、村民、个人击杀与本局水晶
- **玩家统计与排行榜** —— 胜率/K/D/最高波次等持久化，支持 `/hilltop stats` 与 `/hilltop top`
- **物品保护** —— 进竞技场时保存背包/经验/血量，离开时归还；快照落盘，服务器崩溃也不丢
- **掉线重连** —— 对局中掉线保留 60 秒（可配）重连窗口
- **地图恢复** —— 对局结束自动回滚被破坏/放置的方块，地图不会逐局劣化
- **图形化配置中心** —— 管理员通过 GUI 可视化配置游戏规则、波次组合、怪物属性、物品参数和能量节点，所见即所得
- **8 步部署向导** —— `/hilltop setup` 引导完成核心/出生点+刷怪点/节点/村民/商店部署，每步自动保存
- **多语言支持** —— 内置中英文双语，玩家可自行切换 `/hilltop lang <en|zh>`（偏好本次会话有效；管理员执行可改全服默认）
- **点位粒子预览** —— 部署向导 / 管理 GUI / 命令触发 30 秒粒子动画展示各点位位置，五类点位一色一义：出生点=绿、刷怪点=红、节点=蓝、村民=黄、商店=金

## 能量节点详解

能量节点使用**重生锚**方块。管理员在地图上放置多个重生锚（建议4-5个），并在部署向导第 4 步**手动注册为能量节点**（走到锚旁边点 [添加节点]）——节点**必须至少注册 1 个**，否则开局后任意一名玩家阵亡都会直接判全队失败、且全员无法复活。

**重生锚的双重功能**：
- **原版功能** —— 玩家可以充能后设置为重生点（死亡后在此复活）
- **节点功能** —— 为附近玩家提供抗性提升 + 生命恢复 Buff，可被怪物攻击，可用世界树汁液修复

**节点机制：**

- **增益光环** —— 每个活跃节点为半径 20 格（可配）内的玩家持续提供 **抗性提升 I + 生命恢复** Buff；靠近节点的玩家更耐打、回血更快。**活跃节点 = 生命值大于 0 的节点**：添加时所有节点全部登记为活跃；被怪物打空血后失活（光环消失），使用世界树汁液修复后重新激活
- **可被摧毁** —— 节点有生命值（默认 100），怪物的普通攻击和自爆甲虫的自爆都会削减节点生命；生命归零后节点失活，光环消失
- **可修复** —— 使用"世界树汁液"（默认恶魂之泪 GHAST_TEAR，击杀下界恶魂获得，也可在村民商店购买世界树汁液商品；材料可在 game-settings.yml 的 `nodes.repair-cost-item` 修改，管理员也可用 `/hilltop config` → 能量节点设置修改）右键失活节点，恢复 50 点生命（每次消耗 1 个）
- **增减节点** —— 想增加节点 = 在世界中多放重生锚，然后在部署向导第 4 步点击 [添加节点] 注册（对局中无法添加）；想移除节点 = 在节点管理 GUI 中点击对应节点删除。对局中节点方块受保护（不可挖除，防误操作），部署期可正常破坏

> 重生锚的充能和重生功能完全保留，玩家可以正常使用荧石为重生锚充能并设置为重生点。

## 商店系统

击杀波次怪物**每次击杀必掉 1~2 个能量水晶**（货币；`game-settings.yml` 中掉落概率门 `shop.currency-drop-chance` 默认 1.0 = 必掉，掉落数量区间由 `shop.currency-drop-min` / `shop.currency-drop-max` 控制、默认 1~2，均可调）。空投僵尸**不掉币**（反挂机设计）。**掉落按怪种区分**：自爆甲虫 1 个、钩爪猎手 1~2 个、飞行抛投者 2~3 个（越难打的怪越值）——可在 `game-settings.yml` 的 monsters 段按怪配置 `drop-min` / `drop-max`（写 -1 回退全局值，写 0/0 即该怪不掉）。结算战报、侧边栏与 `/hilltop stats`、`/hilltop top crystals` 会显示本局/历史获取水晶数。走到商店村民旁**右键**即可打开商店 GUI，左键商品图标完成购买。

**经济闭环**：怪物掉能量水晶 → 右键商店村民购买道具/世界树汁液 → 汁液右键失活节点修复 → 节点重新提供 Buff 帮助守村。

> 📖 `shop.yml` 的全部字段、五种 `type` 的细则与存量服务器升级须知，见 [村民商店自定义](docs/guides/shop-customization.md)。

**商店村民部署**：

- 部署向导第 6 步（`/hilltop setup`）走到目标位置点 [设置商店位置]（必填，未设置无法完成部署）；设置后停留本步，可随时再点 [设置商店位置] 覆盖位置，或点 [清除商店位置] 删除重来（清除后留在本步），准备好后点 [继续] 进入预览
- 也可用命令：`/hilltop deploy setshop` 设当前位置并立即生成 NPC、`/hilltop deploy clearshop` 清除本竞技场的商店（位置条目 + 实体）；`/hilltop manage` 详情页右键商店条目同样可清除
- 清除入口在**对局进行中会被拒绝**（商店 NPC 是插件级单例，清除会当场撤掉场内玩家正在使用的商店），请先 `/hilltop stop`
- 位置按竞技场持久化在 `arenas.yml` 的 `arenas.<id>.shop-npc` 节点，服务器重启自动恢复；启动时自动清理崩溃残留的重复实体
- 商店村民无敌（任何伤害无效）、不可推动交互，仅作为商店入口
- 朝向只保留水平方向：部署时只取玩家的 yaw、pitch 归零（村民不低头/抬头，旧存档里写坏的低头角度也会在重启恢复时自动纠正）；生成后还会水平转身看向 8 格内最近的玩家

**shop.yml 自定义商品**（`plugins/HilltopVillage/shop.yml`）：

商店默认 16 件商品（54 格 GUI，分区摆放）：工具/消耗品区（神圣重锤 5 / 烈焰蛋×8 3 / 世界树汁液×4 2 / **弓 15 / 箭×8 2**——新增弓箭线，弥补无远程手段打飞行抛投者的缺口）、武器区（**铁剑 8 / 钻石剑 25 / 下界合金剑 48**）、护甲区（**铁套散件各 6 / 钻石套散件各 14**，散件按件卖）。装备全部为**原版白板**（无附魔——附魔计划下个版本加入）。**开局自动发放皮革四件套**（连同石剑/面包/火把，见 `game-settings.yml` 的 `starter-kit` 段）。

```yaml
shop:
  currency:
    material: EMERALD      # 货币物品材质
    name: "&a能量水晶"      # 货币显示名（支持颜色码）
  npc:
    name: "&6商店村民"      # NPC 头顶名称
  gui:
    title: "&8村民商店"      # GUI 标题（留空走语言文件 shop.gui.title）
    size: 54               # GUI 尺寸（9 的倍数，最大 54；默认 54 = 6 行）
  items:
    sacred_hammer:
      slot: 10             # GUI 槽位号（0 ~ size-1）
      price: 5             # 价格（能量水晶数量）
      type: HAMMER         # HAMMER / FIREBALL / REPAIR_ITEM / MATERIAL / EQUIPMENT
      amount: 1            # 一次购买给的数量（HAMMER 固定 1，忽略）
      icon:
        material: NETHERITE_AXE
      name: "&6神圣重锤"     # 显示名（支持颜色码）
      lore:                # lore 行（价格行自动追加）
        - "&7右键腾空蓄力，落地猛击"
    iron_sword:
      slot: 11             # 装备商品示例
      price: 8
      type: EQUIPMENT      # 装备：按 icon.material 发 1 件到手里
      icon:
        material: IRON_SWORD # EQUIPMENT 必填：既是图标也是发货材质
      name: "&f铁剑"         # name/lore 会写到发到手里的装备上
      lore:
        - "&7比石剑更能打——第一件升级武器"
      unbreakable: false   # 可选：true = 不可破坏（不配 = 普通耐久）
```

- 所有商品条目、价格、名称、耐久都在 `shop.yml` 自定义；**服主可自由增删商品、改价格改槽位**
- `type` 五种取值：`HAMMER`（神圣重锤，无视 amount 固定 1 个）/ `FIREBALL`（烈焰蛋）/ `REPAIR_ITEM`（世界树汁液）/ `MATERIAL`（任意原版物品，按 `icon.material` 给 amount 个）/ `EQUIPMENT`（装备，按 `icon.material` 发 1 件；`icon.material` **必填** = 发货材质，`name` / `lore` 可选但会原样写到发货物上，`unbreakable` 可选 = 不可破坏）
- 修改后执行 `/hilltop shop reload`（管理员）无需重启即可生效；`shop.yml` 为空/损坏时该命令会**明确报失败**，商店保留上一份商品继续营业（首次启动则为空列表），**插件本身照常启用**——一份坏掉的商店配置不会拖垮竞技场、世界与命令
- 防刷保护：商店 GUI 内所有点击/拖拽一律取消（拿不走商品图标），购买有 250ms 冷却防连点重复扣费
- 货币防伪：能量水晶靠物品内的 PDC 标记识别，**用铁砧 / 命名牌把普通绿宝石改成货币名不会被当成钱**。服主手工发币请用 `/hilltop shop give <玩家> [数量]`（原版 `/give` 发的绿宝石没有标记，商店不认）

> **存量服务器升级提示**：`shop.yml` 是"**文件存在即不释放模板**"——升级到本版后，若服务器上已有旧 `shop.yml`，**新商品（弓/箭/剑/护甲等）不会自动出现**。请用新版模板更新服务器的 `shop.yml`（手动补入商品条目，或备份旧文件后删除让其重新生成再改回自定义项），然后执行 `/hilltop shop reload`。


## 部署指南（服主必读）

从零到开一局，共 6 个阶段。**首次部署请按顺序执行**。

> 📖 **配套深度文档**（仓库内 `docs/guides/`，中文）：本章是精简版，遇到细节可查
> [部署阶段 1/2/2.5 完整版](docs/guides/deploy-stages-1-2.md) ·
> [8 步向导逐步骤详解](docs/guides/setup-wizard.md) ·
> [竞技场生命周期与启用队列](docs/guides/arena-lifecycle.md)
> ｜ English: [arena-lifecycle](docs/guides/arena-lifecycle-EN.md) · [deploy-stages-1-2](docs/guides/deploy-stages-1-2-EN.md) · [setup-wizard](docs/guides/setup-wizard-EN.md)

### 阶段 1：准备世界

插件采用「大厅 + 竞技场」分离架构（多竞技场模式），至少需要 2 个世界：

| 世界 | 作用 | 说明 |
|------|------|------|
| **大厅世界** | 玩家进服等待、浏览菜单 | 例如 `lobby` |
| **竞技场世界** | 实际对局地图 | 例如 `hilltop_arena1`，每个竞技场一个独立世界 |

竞技场世界可以用 WorldEdit 复制、Multiverse 或直接复制世界文件夹创建。

> 大厅与竞技场**必须是不同世界** —— 插件据此区分保护规则与游戏逻辑。

#### 关于 `server.properties` 的 `level-name`

`level-name` 指定**服务器根目录下哪个文件夹被加载为主世界**（默认 `world`）。名字不匹配时服务器会新建一个世界，而不是加载你想要的那个。

Paper 启动时**只自动加载这一个世界**，其他世界即使文件夹存在也不会加载。

**本插件会自动加载缺少的世界**：只要世界文件夹（含 `level.dat`）存在于服务器根目录，插件启动时会用 `Bukkit.createWorld` 加载它（与 BedWars1058 的做法一致）。因此：

- **推荐**：把 `level-name` 设为你的**大厅世界名**，玩家进服直接落在大厅，无传送闪烁
  ```properties
  level-name=lobby
  ```
- **也可以不改**：插件会加载 `arenas.yml` 里引用的竞技场/大厅世界
- **大厅兜底**：若 `lobby.world` 留空或指向不存在的世界，插件自动回退到服务器主世界（`level-name` 世界），保证开箱可用

#### 大厅出生点（独立于 8 步向导的一步，别漏）

8 步部署向导（阶段 3）**只写竞技场的数据**（核心、生成点、刷怪点、节点、村民、商店），
**不会碰 `arenas.yml` 的 `lobby` 段**。所以大厅出生点必须在向导之外单独设一次：

```
# 站到你要当大厅的那个世界里，然后执行（管理员）
/hilltop lobby setspawn
```

| 情形 | 行为 |
|------|------|
| `lobby.world` 指向的世界存在 | 必须站在**那个世界**里执行（防误把竞技场坐标写成大厅出生点） |
| `lobby.world` 为空 / 指向的世界不存在 | 可在**任意世界**执行，插件会同时把 `lobby.world` 设为你当前所在世界，并明确播报 |

> **不设的后果**：出厂模板里 `lobby.spawn` 是占位值 `0.5 / 100.0 / 0.5`（主世界口径）。
> 若 `lobby.world` 也指向不存在的世界，插件会**静默回退到主世界** —— 玩家进服、复活、离开竞技场
> 都会落在主世界出生点（甚至是半空中），而日志里不会有任何报错。
> 部署向导第 8 步的完成提示里会按实际情况提醒这一条（只提示、不阻断，部署本身照常算完成）。
>
> 建议：把 `lobby.world` 写成真实的大厅世界名，再用 `setspawn` 把出生点定在大厅安全平台上。

### 阶段 2：配置竞技场

安装插件后，编辑 `plugins/HilltopVillage/arenas.yml`：

```yaml
default-arena: arena1

lobby:
  world: world          # 大厅世界名
  spawn:                # 大厅出生点（玩家进服落点）
    x: 0.5
    y: 100.0
    z: 0.5
    yaw: 0.0
    pitch: 0.0

arenas:
  arena1:
    display-name: "&6&l天空堡垒"
    enabled: true
    world: hilltop_arena1        # 竞技场世界（与大厅不同）
    waiting-location:            # 等待区（玩家加入后、开局前的落点）；可留空，留空则回退核心
      x: 100.5
      y: 80.0
      z: 100.5
    core:                        # 核心位置（玩家重生点）
      x: 100.0
      y: 64.0
      z: 100.0
    spawn-points: []             # 玩家出生点（用部署向导填，见阶段 3）
    mob-spawn-points: []         # 怪物刷怪点（与出生点分离的第二套坐标，同样用向导/命令填）
    game:
      min-players: 2
      max-players: 6
      victory-waves: 20
      wave-interval-seconds: 30
```

> 生效方式：重启服务器，或执行 `/hilltop reloadconfig`（会重新读取 arenas.yml；`enabled` 的翻转立即生效，`game.*` 参数只对之后新建的实例生效 —— 进行中的对局仍沿用开局时的设置，手动改完参数后需 `/hilltop disable` + `/hilltop enable` 才会让已加载的竞技场用上新值）。

### 阶段 2.5：进入竞技场世界

本插件**没有**传送进竞技场世界的命令（`setup`、`deploy` 等部署命令都要求你人已经站在目标世界里），所以第一次部署时，先用下面任一方式**自己传过去**：

| 方式 | 命令 | 说明 |
|------|------|------|
| 原版传送（需 OP） | `/execute in hilltop_arena1 run tp @s 100 64 100` | 把 `hilltop_arena1` 换成你的竞技场世界名；坐标换成地图中央。第一次用建议先飞起来（`/gamemode creative`）再传，免得掉进没加载好的区块 |
| Multiverse（如已安装） | `/mvtp hilltop_arena1` | 传到该世界的出生点 |
| 跨服传送插件（如已安装 MyWarp 等） | 按该插件用法 | 在竞技场世界设个地标，以后部署多个场都方便 |

> 传过去之后建议先飞一圈确认两件事：① 世界确实是你准备的那张地图（别传错世界）；② 当前模式是创造（`/gamemode creative`），后面放重生锚、摆村民、调地形都要用。向导第 1 步会显示当前所在世界名，对不上就点取消重传。

### 阶段 3：运行部署向导

进入**竞技场世界**（见阶段 2.5），执行：

```
/hilltop setup
```

> 向导会**按你当前所在的世界**自动认定要部署的竞技场（支持任意竞技场，不限默认场），因此哪怕该竞技场
> 还没配置核心、尚无运行实例，也能直接开始部署。若你不在任何已配置的竞技场世界里（见 `arenas.yml`），
> 向导会提示 `你当前不在任何已配置的竞技场世界里` 并告诉你如何传送进去。部署走完第 8 步后，该竞技场会
> **自动放进启用队列**（`enabled: true` 时），加载完成后玩家即可 `/hilltop join`、管理员可 `/hilltop start`；
> 若该场在 `arenas.yml` 中为 `enabled: false`（`arena2` / `arena3` 默认如此），请先改为 `true`，
> 然后执行 `/hilltop reloadconfig`（**这个翻转立即生效**，会当场入队）或重启服务器（启动时自动入队）。
> 注意 `/hilltop enable <竞技场>` **无法绕过该开关**——`enabled: false` 的场用 enable 会被拒绝；
> 手动入队仅适用于已部署且 `enabled: true` 的场。

| 步骤 | 内容 | 操作 |
|------|------|------|
| 1/8 确认世界 | 显示当前所在世界名 | 点击 [确认] |
| 2/8 设置核心 | 站在村庄核心位置（玩家重生点） | 点击 [设为核心]（进入第 3 步）；等待区可选——站到玩家集合点后点 [设为等待区] 再点 [设为核心]，两个按钮顺序任意 |
| 3/8 生成点管理 | 玩家出生点 + 怪物刷怪点（两套独立坐标，**各必须至少 1 个**） | 走到每个位置，点击聊天栏 [添加当前位置]（出生点）/ [添加刷怪点]（刷怪点）；点 [打开生成点总览] 进入枢纽界面（计数/状态一览、可进两个子管理界面查看/删除）；在总览中点唯一的 [完成]（两套点都配好才能离开本步） |
| 4/8 节点管理 | 能量节点（重生锚）的注册（**至少 1 个**） | 先在地图上**放置重生锚方块**，走到旁边点击 [添加节点]（无法右键注册的节点会有提示）；点 [继续] 进入下一步 |
| 5/8 村民放置 | 待保护村民的位置（**全部阵亡 = 游戏失败**，**至少 1 个**） | 走到目标位置点击 [添加村民] —— 登记处会**立刻生成一只不可伤害的预览村民**（头顶显示编号，仅本步可见，离开本步即清除）；或点 [打开村民管理] 打开 GUI 查看/删除（GUI 内 [显示粒子] 可黄色预览全部村民位置）；完成后点 [完成] |
| 6/8 商店位置 | 村民商店 NPC 的摆放位置（**必填，未设置无法完成部署**） | 站在目标位置点击 [设置商店位置]；[显示粒子] 可金色预览当前位置；点 [清除商店位置] 可删除重设，[继续] 进入下一步 |
| 7/8 配置预览 | 总览核心/出生点/刷怪点/节点/村民/人数/波次 | GUI 中点 [确认保存] |
| 8/8 部署完成 | 显示启动入口 + 启用指引（自动入队结果，未自动启用时附 [启用竞技场] 按钮） | 点击聊天栏的 /hilltop start |

> **强制项**：玩家出生点、怪物刷怪点、村民、商店位置四者缺一不可。缺少任意一项时点 [确认保存] 会被拒绝，并自动跳回对应步骤补齐。

> **等待区（可选）**：第 2 步除了 [设为核心]，还有一个 [设为等待区] 按钮 —— 把当前位置写进 `arenas.<id>.waiting-location`，作为玩家 `/hilltop join` 后、开局前的集合点（**不新增步骤，仍是 8 步**）。点它**不会**推进步骤，可以接着点 [设为核心]。**反过来也行**：点了 [设为核心] 进入第 3 步之后，聊天历史里那一行的 [设为等待区] 仍然有效（只要已确认世界，第 2~8 步都可以补点），补点成功后会给你一枚 [重新显示第 N 步] 按钮回到手头那一步。不设也能走完全程，此时玩家会直接站在核心重生点上等开局；第 8 步会在这种情况下给一句提醒（不阻断）。竞技场完成部署后也可用 `/hilltop deploy setwaiting` 设置（对局中拒绝）。

> **点到了过期按钮怎么办**：向导的按钮是聊天栏可点击组件，发出去之后会一直留在聊天历史里。若你在第 N 步点了属于更早步骤的按钮，向导不会再报「未知的部署命令」，而是明确告诉你「这个按钮属于第 X 步，你现在在第 N 步，没有改动任何设置」并附一个 [跳到第 X 步] 按钮 —— 点它即可回到那一步重新操作，不会产生任何副作用。

> **回改已过步骤**：`/hilltop setup goto <步骤>`（1-8）可跳回任意步骤重新操作。

> **粒子配色**：所有点位预览统一使用彩色光柱 + 环绕螺旋，五类点位一色一义 —— 玩家出生点=**绿**、怪物刷怪点=**红**、能量节点=**蓝**、待保护村民=**黄**、商店=**金**。向导第 3 步的两套点管理 GUI、第 4 步节点 GUI、第 5 步村民 GUI、第 6 步商店按钮，以及竞技场管理 GUI（`/hilltop manage`）的 Shift+左键预览全部遵循此配色。**例外**：命令 `/hilltop deploy showparticles` 只画**玩家出生点**（绿色），不看其它四类点；其它类型的预览请走向导里对应的 [显示粒子] 按钮。

**三个关键概念**

| 概念 | 作用 | 被摧毁的后果 |
|------|------|-------------|
| **核心**（Core） | 玩家的**重生点**，本身无血量 | 无（仅作为复活坐标） |
| **能量节点**（重生锚） | 真正的"血条"：为附近玩家提供抗性+回血 Buff，可被怪物攻击、可被汁液修复 | **全部被摧毁后，玩家阵亡将无法复活** |
| **村民** | 需要保护的村民，数量取决于你放了多少个 | **全部阵亡即游戏失败** |

### 阶段 4：调整游戏参数

```
/hilltop config
```

可视化 GUI 调整人数、波次、怪物属性、物品参数、节点与村民血量等。
修改后点 [保存并应用配置] —— **新配置在下一局开始时生效**。

也可直接编辑 `plugins/HilltopVillage/game-settings.yml` 后执行 `/hilltop reloadconfig`。

### 竞技场维护（启用 / 禁用）

竞技场采用 **BedWars1058 式的「启用队列」** 模型，可以单独关闭某个竞技场做维护，不影响其他竞技场：

```
/hilltop disable <竞技场>    # 关闭竞技场（维护）
/hilltop enable  <竞技场>    # 重新启用（加入启用队列）
```

| 命令 | 行为 |
|------|------|
| `/hilltop disable` | 踢出玩家 → 从可加入列表移除 → 状态变为「已禁用」。**对局进行中会被拒绝**（请等本局结束） |
| `/hilltop enable` | 加入**启用队列** → 加载世界 → 初始化 → 状态变为「就绪」，之后才可加入 |

**启用队列是串行处理的** —— 一次只加载一个竞技场，加载完成后自动处理下一个，避免一次性加载多个世界卡住服务器（与 BedWars1058 的 `enableQueue` 一致）。

> **禁用后立即启用会有几秒等待**：`/hilltop disable` 只是停止对局，该竞技场上一局遗留的延迟重置与地图回滚仍需跑完。为避免旧实例的重置清掉新一局，插件会把这个竞技场放入**隔离窗口**（默认 `arenas.yml` 的 `settings.arena-reset-delay` + 2 秒；若禁用时正处于结算阶段，还会加上 `defeat-countdown-seconds`）。窗口结束前执行 `/hilltop enable` **不会失败**，但会排在队列里自动重试，控制台会打印一次提示。

### 竞技场管理 GUI（`/hilltop manage`）

管理员执行 `/hilltop manage` 打开一个 54 格菜单，**所有已配置的竞技场都会出现在列表里** —— 包括 `enabled: false`、世界文件夹缺失、以及从未部署过的场次（未部署的会标注缺少核心坐标，且「启用」按钮会被拒绝，需先走 `/hilltop setup`）。

| 视图 | 能做什么 |
|------|---------|
| **列表** | 查看全部竞技场，左键进入详情 |
| **详情** | 状态 / 世界 / 人数 / 波次 / 部署计数 / 商店位置 / 参数摘要；启用、禁用、传送核心、进入各列表、**右键商店条目清除商店 NPC**（位置条目 + 实体；对局中拒绝） |
| **出生点 / 刷怪点 / 节点 / 村民列表** | 分页 45 条一页；**左键传送**过去、**右键删除**单条、**Shift+左键**用粒子预览位置（列表类型对应配色：出生点绿 / 刷怪点红 / 节点蓝 / 村民黄） |
| **游戏参数** | 编辑该竞技场的 `min-players` / `max-players` / `victory-waves` / `wave-interval-seconds`，左键后在聊天栏输入新值 |
| **恢复初始状态** | 清空该竞技场的全部部署数据 + 游戏参数 + 强制回滚地图方块，之后可重新部署 |

> **「恢复初始状态」会做什么**：删除该竞技场的核心坐标、全部玩家出生点、全部怪物刷怪点、全部村民、全部能量节点、商店 NPC（位置与实体）、per-arena 游戏参数与半径偏移，并强制回滚该世界的地图方块。**保留**世界、显示名与 `enabled` 开关，因此重置后该竞技场仍留在列表里显示为「未部署」。操作前有二次确认页（列出完整清除清单与实际在场人数），并有二次取消按钮。**对局进行中会被拒绝**，需先 `/hilltop stop <竞技场>`。因核心坐标被清空，重置后该竞技场不会自动重新启用，需重新部署后再 `/hilltop enable`。

> **参数编辑无需重启**：通过管理 GUI 修改的游戏参数会立即写入 `arenas.yml` 并推送到运行中的竞技场 —— 人数从下一局起生效，波次间隔与通关波数从下一个休整期起生效。**手动编辑 `arenas.yml` 后执行 `/hilltop reloadconfig`** 会重读定义：`enabled: true/false` 的**翻转立即生效**（新启用的竞技场当场入队、新禁用的当场退役），而 `game.*` 四个参数只对**之后新建的实例**生效 —— 已加载的竞技场保持开局时的数值（不会被踢出或中途换数值），要让它用上新值请 `/hilltop disable` + `/hilltop enable`，或直接用 `/hilltop manage` 的参数页。对局进行中（含结算倒计时）改参数会被拒绝，避免中途改动人数触发「人数不足判负」。

> **删除单条坐标为「过滤后序号」**：坐标损坏的条目在读取时会被跳过，因此 GUI 上的序号可能与 `arenas.yml` 的原始行号不一致。请始终在 GUI 里删除，不要照着 GUI 的序号去改文件。

> **一个世界只能对应一个竞技场**：插件在加载 `arenas.yml` 时会校验世界唯一性，重复世界的定义会被拒绝加载并打印明确警告（世界名不区分大小写）。这条约束是地图回滚正确性的前提 —— 回滚日志与恢复任务都以世界名为键，两个竞技场共用一个世界会导致一方结束时回滚掉另一方正在进行中的对局。

> **人数下限（`min-players`）以每个竞技场自己的配置为准**：`arenas.yml` 的 `game.min-players` 是该竞技场的权威值（例如把某个竞技场配成 `1` 即可单人开局）；未显式配置的竞技场才继承 `game-settings.yml` 的全局 `min-players`。注意：配置 GUI 里的 `min-players` 属于**全局默认值**，对已在 `arenas.yml` 写明的竞技场不生效。修改方式有两种 —— 用 `/hilltop manage` 的参数页（**立即生效**，人数下一局生效），或直接编辑 `arenas.yml` 后执行 `/hilltop reloadconfig`。

> **商店 NPC 由插件统一管理**：大厅与各竞技场的商店村民由部署向导生成、由服务器启停负责清理。**每局结束的地图回滚不会触碰任何 NPC**，商店在局间始终可用；只有 `/hilltop manage` 的「恢复初始状态」会清掉**该竞技场所在世界**的商店 NPC（位置与实体），不会影响大厅与其它竞技场。

**竞技场生命周期状态**（`/hilltop arenas` 可查看）：

| 状态 | 含义 |
|------|------|
| **已禁用** | `enabled: false`，或被 `/hilltop disable` 关闭 |
| **排队启用中** | 已在启用队列中等待 |
| **加载中...** | 正在加载世界 / 初始化 |
| **就绪** | 可以加入、可以开局 |
| **未部署** | 世界在，但还没配置生成点（运行 `/hilltop setup`） |
| **地图缺失** | 配置里写了，但世界存档不存在 |

> 只有「就绪」的竞技场才可能自动开局 —— 未部署/已禁用的竞技场即使有人加入也不会启动游戏。

### 阶段 5：验证部署

| 检查项 | 命令 | 期望结果 |
|--------|------|---------|
| 竞技场已加载 | `/hilltop list` | 列出你的竞技场 |
| 生成点已配置 | `/hilltop deploy listspawns` | 至少 1 个玩家出生点 |
| 刷怪点已配置 | `/hilltop deploy listmobspawns` | 至少 1 个怪物刷怪点 |
| 节点已注册 | 部署菜单 `/hilltop deploy` | 已知节点数 > 0 |
| 村民已注册 | `/hilltop deploy listvillagers` | 至少 1 个村民 |
| 商店已设置 | `/hilltop deploy setshop` 设置后到现场确认 NPC | 商店村民已生成；想重来用 `/hilltop deploy clearshop` |
| 大厅出生点已设置 | 站到大厅世界执行 `/hilltop lobby setspawn` | 提示已写入 `arenas.yml`；`lobby.world` 指的世界若不存在，会一并设为当前世界 |
| 整体状态 | `/hilltop status` | 显示波次/玩家/怪物/节点 |

> 若两套出生/刷怪坐标都为空，`/hilltop start` 会拒绝启动并提示先完成部署。

### 阶段 6：开一局

```
/hilltop join      # 玩家加入（或 /hilltop gui 打开选择菜单）
/hilltop start     # 管理员开局（需满足 min-players）
```

> **部署向导跑完 ≠ 已经开得了局。** 完成第 8 步后你本人仍在竞技场世界里，且**尚未登记为场内玩家** —— 此时直接 `/hilltop start` 会提示「当前场内 0/N 名玩家」。正确顺序是：
>
> 1. 先 `/hilltop join <竞技场ID>` 进入等待区（例如 `/hilltop join arena1`）；
> 2. 等场内人数达到 `min-players`（会自动倒计时开局），或由管理员 `/hilltop start <竞技场ID>` 强制开局；
> 3. 若 `join` 提示竞技场**未找到**，说明它还在启用队列里加载世界，稍等几秒重试即可（`/hilltop status` 可看状态）。

**手动命令速查（熟手）**

```
/hilltop deploy setcore        # 站在核心位置执行
/hilltop deploy setwaiting     # 站在等待区位置执行（可选，不设则用核心）
/hilltop deploy addspawn       # 站在玩家出生点位置执行（可多次）
/hilltop deploy listspawns     # 查看已设玩家出生点
/hilltop deploy addmobspawn    # 站在怪物刷怪点位置执行（可多次）
/hilltop deploy listmobspawns  # 查看已设怪物刷怪点
/hilltop deploy showparticles  # 粒子效果确认位置
/hilltop deploy reloadnodes    # 重新加载节点配置
/hilltop deploy addvillager    # 站在村民位置执行（可多次）
/hilltop deploy listvillagers  # 查看已登记村民
/hilltop deploy setshop        # 站在商店位置执行（立即生成商店 NPC）
/hilltop deploy clearshop      # 清除本竞技场的商店（对局中会拒绝）
/hilltop lobby setspawn        # 站在大厅世界执行：把当前位置设为大厅出生点（独立于 8 步向导）
```

## 游戏流程

### 一局是怎么跑起来的

```
① 玩家进服
     传送至【大厅世界】出生点，获得大厅保护（不可破坏/受伤/饥饿）

② 玩家加入竞技场
   /hilltop join  或  /hilltop gui 选图
     → 背包/经验/血量被保存（落盘），清空背包准备战斗
     → 传送至竞技场【等待区】
     → 侧边栏记分板出现（波次 / 存活 / 节点 / 村民 / 个人击杀）
     → 人数达到 min-players 后自动开始倒计时

③ 开局
     倒计时归零 → 玩家传送至【玩家出生点】、切换生存模式、发放开局套装（starter-kit）
     → 所有能量节点按配置血量激活，为附近玩家提供 Buff
     → 按配置生成待保护村民
     → 第一波怪物来袭

④ 波次循环
     怪物从【怪物刷怪点】出生  →  附近有玩家就打玩家，否则推进打【节点】
     每种怪物的刷新只数 = 配置 `count`（每人只数）× 在场人数（如第 1 波甲虫 6 / 猎手 2，
     2 人局实际刷出 12 只甲虫 + 4 只猎手），受 `total-mobs` 上限与全局/人均上限裁剪
     清空本波所有怪物  →  进入休整期（默认 30 秒）
                        →  期间阵亡玩家会在【核心】复活（需有活跃节点）
     休整结束  →  下一波刷新（人数不足则直接判负，不开空波）

⑤ 结束
   胜利：撑过全部波次（默认 20 波）
   失败：村民全部阵亡  或  节点全毁 + 全员阵亡  或  休整期人数不足
        （无存活玩家 + 无活跃节点时每 3 秒复检一次，3 秒内判负）
        ↓
   玩家留在场内看【本局战报】→ 倒计时（默认 20 秒）→ 传送回大厅
   → 背包/经验/血量原样归还 → 地图改动回滚 → 竞技场重置等待下一局
```

### 玩家要做什么

**目标**：撑过全部波次，同时保护村民不被打光。

| 手段 | 获取方式 | 效果 |
|------|---------|------|
| **神圣重锤** | 商店购买（或管理员 `/hilltop hammer`） | 右键腾空蓄力，落地猛击造成三档范围伤害（跳得越高伤害越高）；有冷却与次数上限，耗尽碎裂需回购 |
| **烈焰蛋** | 商店购买（或管理员 `/hilltop fireball`） | 右键投掷，命中爆炸造成范围伤害 + 击退 + 点燃（炸玩家 0 伤只弹飞、炸怪不变；村民豁免） |
| **世界树汁液** | 击杀下界恶魂 / 商店购买 | 右键失活的能量节点修复它 |
| **节点 Buff** | 站在活跃节点附近 | 抗性提升 + 生命恢复（节点 = 移动泉水） |

**资源循环**：击杀怪物 → 掉落能量水晶 → 右键商店村民购买道具 → 修复节点 / 补充弹药 → 继续防守。

### 怪物类型

| 怪物 | 行为 |
|------|------|
| **普通怪物**（僵尸等） | 附近有玩家时优先攻击玩家，否则推进攻击**能量节点** |
| **自爆甲虫** | 高速冲向最近节点并自爆（优先保护节点！） |
| **钩爪猎手** | 远程钩爪拖拽玩家 + 失明（小心被传送） |
| **飞行抛投者** | 飞到玩家上空空投僵尸群 |

### 死亡与复活规则

| 情况 | 结果 |
|------|------|
| 阵亡（尚有活跃节点） | 进入旁观，**等待下一波刷新**时在**核心**复活（无倒计时、无无敌时间） |
| 阵亡（节点已全部被摧毁） | 进入旁观，**无法复活** —— 必须等队友用汁液修复某个节点，下一波才能复活 |
| 对局中掉线 | 保留 **60 秒**（可配）重连窗口；窗口内重连直接回到战斗 |
| 重连超时 | 移出竞技场，物品快照保留在磁盘，下次登录自动归还 |

> 对局中想中途离开：`/hilltop leave` 回到大厅；阵亡观战时同样可用（观战提示里附可点击按钮）。

### 记分板

进入竞技场后自动显示侧边栏：

```
       村民守卫战
  波次: 7/20
  存活: 4
  等待复活: 1
  能量节点: 3/5
  村民: 6/8
  你的击杀: 42
  你的阵亡: 2
  本局水晶: 12
```

可在 `game-settings.yml` 的 `scoreboard.enabled` 关闭（需与 `display.yml` 的同名开关**同时**为 `true` 才显示）。

**布局可自定义**：侧边栏与玩家列表（Tab）的每一行都由 `display.yml` 控制——增删行、调整顺序、改显示条件、加分隔线与动画都不需要改代码。

```yaml
scoreboard:
  enabled: true
  refresh-ticks: 10
  lines:
    - separator: 20
    - key: scoreboard.wave
      args: [wave, totalWaves]
      when: in-game
    - key: scoreboard.kills
      args: [playerKills]
      when: alive
```

四种行型：`separator: N`（分隔线）、`blank: true`（空行）、`key: <i18n 键>`（静态文本）、`anim: [键1, 键2]`（动画，配 `frame-ticks`）。每行可用 `when` 指定可见条件（`waiting` / `starting` / `running` / `intermission` / `in-game` / `finished` / `start-countdown` / `waiting-for-players` / `alive` / `spectator` / `always`），用 `args` 取运行时数据（`wave` / `alivePlayers` / `playerKills` / `startCountdown` 等 18 个）。

改完执行 `/hilltop reloadconfig` 即刻生效。写错不会让侧边栏变空白——坏行被跳过并打一条英文 WARNING，整份文件坏掉时退回内置默认布局。

详见 [配置参考](docs/guides/config-reference.md#displayyml--侧边栏与-tab-栏布局)。

### 玩家列表（Tab）

Tab 栏也会显示本场信息：头/尾按上下文（大厅 / 对局 / 观战）分别渲染，玩家名按状态着色（存活 / 阵亡待复活 / 观战 / 管理员），并自动分带排序——存活的在前、阵亡的次之、观战者在后。

布局同样在 `display.yml` 的 `tab:` 段配置。若你已经在用别的插件管 Tab，请按「要让出的是哪一块」选开关，两个开关的语义并不相同：

- **只让出头/尾**（最常见，尤其是群组服代理侧跑 TAB）：设 `tab.header-footer-mode: never`。本插件停止写表头/表尾，并**把此前发过的擦一次**；名字与分带排序仍由本插件管理（代理侧 TAB 在 Velocity 上会覆盖 `UPDATE_DISPLAY_NAME`，两边设名字不会打架）。
- **整个 tab 都交出去**：设 `tab.enabled: false`。名字、分带排序、头/尾一起停。注意它**刻意不擦除**已发出的头/尾——只清缓存不再发包，所以刚关掉的那一刻玩家可能还留着一块冻结的旧表头。要真正清干净请改用 `header-footer-mode: never`。
- **只让出某一个上下文**：用 `tab.contexts.lobby/arena/spectator` 单独交出大厅 / 对局 / 观战其中一个。关掉后该上下文的名字与排序会复位成客户端默认，头/尾也会擦一次。

`header-footer-mode` 有三个值：`auto`（出厂）、`always`、`never`。`auto` 的行为取决于子服上有没有 **TAB-Bridge**（子服侧的后端插件）：检测到就让渡头/尾，检测不到就照常发——所以单机服上 `auto` 恒等于 `always`，不用代理的部署无需改配置。**群组服代理侧跑 TAB 时 `auto` 已经替你让渡了**，你不需要为此装 PlaceholderAPI 或 UserPrefix，那两个只影响「前缀能不能被解析成文本」，不影响「谁在管头/尾」。反过来说，若你确认代理侧 TAB 的 header/footer 已经用 `%server%` 条件关掉、想让本插件自己发，把它改成 `always` 即可。

若要让 `messages.yml` 里的文本（包括 `display.yml` 各行指向的 i18n 键值）支持 PlaceholderAPI 占位符——例如把玩家名前缀配成 `%UserPrefix_prefix%%player%`——装 PlaceholderAPI 即可，本插件会在渲染前解析。注意**只装 PAPI 不足以**让 `%UserPrefix_prefix%` 工作——那是 UserPrefix 插件注册的扩展，必须在同一台子服上另装 UserPrefix；PAPI 对未注册的扩展会原样返回，本插件会把这种残留占位符剔除并在控制台告警一次（不会把裸 `%xxx%` 发到客户端）。

### 统计与排行榜

每局结束后自动累计到 `plugins/HilltopVillage/player-stats.yml`：

```
/hilltop stats            # 查看自己的统计
/hilltop stats Steve      # 查看他人统计
/hilltop top kills        # 击杀排行榜（前 10）
/hilltop top wins         # 胜场排行榜
```

排行榜类型：`kills` · `wins` · `games` · `best-wave` · `nodes` · `deaths` · `crystals`

> 中途离开只累计击杀/阵亡/修复节点数，**不计胜负**。

### 地图恢复

对局中被破坏或放置的方块会在竞技场重置时**自动回滚**，地图不会因爆炸和玩家建造逐局劣化。

- 记录范围：**仅竞技场世界**且**对局进行中**的改动（管理员部署时的建造不受影响）
- 记录来源：方块破坏、方块放置、实体爆炸、方块爆炸、自然变化（冰/雪融化）、**水/熔岩的倾倒与扩散**
- 记录保真度：保存完整方块数据（`BlockData`，含朝向、上下半部、含水等）与方块实体数据（容器、告示牌等 `TileState`），不是只记材质
- 回滚分批执行（每 tick 最多 200 方块），不触发连锁物理更新；回滚**完整成功前竞技场不会开放下一局**，失败的方块会保留快照以便重试
  - 每 tick 的回滚方块数可用 JVM 参数调整：`-Dhilltop.maprestore.blocksPerTick=400`（默认 `200`）。调大回滚更快、单 tick 耗时更高；非法值（非数字 / ≤0）会回退到 200 并在控制台打 WARNING
- **记录上限**：单个世界最多记录 100 万个方块改动（约 140–170 MB）。达到上限后会**停止记录**并在控制台打一条 `SEVERE`，该局结束时的回滚将不完整
  - 为什么要有上限：服务器堆通常只有 3 GB，而 500 万方块记录约需 700–850 MB，足以直接 OOM。停在 100 万条并告警，比整个服务器崩溃要好
  - 正常对局几乎不可能触及；若你的地图确实需要更多，请连同堆大小一并调整后自行改大上限
- 可在 `game-settings.yml` 的 `map-restore.enabled` 关闭

### 物品保护

进入竞技场时背包/经验/血量被保存，离开时原样归还。快照**落盘存储**，即使服务器崩溃，重启后玩家登录也会自动归还。

## 大厅

玩家进服后统一在大厅等待，通过 `/hilltop join` 或 `/hilltop gui` 主动加入竞技场。

- **回大厅**：`/hilltop lobby`，或两条等价短命令 **`/hub`** 与 **`/lobby`**（无需权限，所有玩家可用；参数与行为与 `/hilltop lobby` 完全一致，`/lobby setspawn` 同样可用）
- **大厅保护**：破坏/放置方块、受伤、饥饿、天气、掉落物、容器交互在**大厅世界**内全部被阻止
- **建造模式**：管理员执行 `/hilltop build` 可临时解除大厅保护，用于整修大厅（再次执行关闭）。**仅大厅世界可用**——不在大厅世界（且当前未处于建造模式）执行会被拒绝并提示 `build.not-in-lobby`
- **虚空保护**：大厅内掉出世界底部会自动传送回大厅出生点
- 大厅世界与大堂出生点在 `arenas.yml` 的 `lobby.world` / `lobby.spawn` 配置
- **设置大厅出生点**：管理员站在大厅世界内执行 `/hilltop lobby setspawn`，把当前位置（含朝向）设为大厅出生点并写入 `arenas.yml`，**立即生效** —— 新登录、大厅复活与 `/hilltop lobby` 都会走新点，无需重启
  - **降级路径**：若 `lobby.world` 为空或指向的世界不存在（那个世界根本进不去），可在**任意世界**执行；插件会把 `lobby.world` 一并设为你当前所在世界并明确播报。只要 `lobby.world` 指向的世界存在，就仍严格要求站在那个世界里执行

> 击杀怪物捡起能量水晶，右键商店村民打开商店，可购买重锤/烈焰蛋/世界树汁液补充弹药与修复材料（详见"商店系统"章节）。

## 命令

> 📖 本章为速查表；附带完整参数说明与示例的版本见 [完整命令参考](docs/guides/commands-reference.md)。

> 「控制台」列：✅ = 可在服务器控制台执行（管理命令仍需 OP / `hilltopvillage.admin` 权限，即控制台默认拥有）；
> ❌ = 必须由玩家在游戏内执行。

| 命令 | 说明 | 控制台 |
|------|------|--------|
| `/hilltop join [竞技场]` | 加入竞技场（不填则自动匹配可用竞技场） | ❌ |
| `/hilltop leave` | 退出当前竞技场 | ❌ |
| `/hilltop lobby` | 返回大厅（任意世界可用；已站在大厅出生点附近时不重复传送；大厅未配置时落到主世界出生点并给出提示。子命令 `setspawn`：站在大厅世界内把当前位置设为大厅出生点并立即生效，管理员；`lobby.world` 不可用时可在任意世界执行，此时会同时写入 `lobby.world`） | ❌ |
| `/hub` | `/hilltop lobby` 的快捷命令 —— 返回大厅（行为完全一致，不接受任何参数） | ❌ |
| `/lobby [setspawn]` | `/hilltop lobby` 的快捷命令 —— 返回大厅；`/lobby setspawn` 把当前位置设为大厅出生点（管理员，规则同 `/hilltop lobby setspawn`） | ❌ |
| `/hilltop gui` | 打开竞技场选择菜单（带状态与人数） | ❌ |
| `/hilltop status [竞技场]` | 查看游戏状态（波次/玩家/怪物/节点/等待复活） | ✅ |
| `/hilltop stats [玩家名]` | 查看自己或他人的统计 | ✅（带玩家名时） |
| `/hilltop top <类型>` | 查看排行榜（kills/wins/games/best-wave/nodes/deaths/crystals） | ✅ |
| `/hilltop hammer` | 获取神圣重锤（管理员；玩家请去商店购买） | ❌ |
| `/hilltop fireball` | 获取烈焰蛋（管理员；玩家请去商店购买） | ❌ |
| `/hilltop lang <en\|zh>` | 切换语言（普通玩家改自己的会话语言；管理员/控制台改全服默认并落盘） | ✅ |
| `/hilltop start [竞技场]` | 启动游戏（管理员） | ✅ |
| `/hilltop stop [竞技场]` | 强制停止游戏（管理员） | ✅ |
| `/hilltop wave clear [竞技场]` | 强制清除当前波所有怪物并结束本波（进入休整期；被清怪物不产生掉落、不计击杀）（管理员 `hilltopvillage.admin`） | ✅ |
| `/hilltop wave skip [竞技场]` | 跳过休整期立即开始下一波（RUNNING 时等效"清波 + 跳过"一步到位；人数不足会拒绝且不判负）（管理员 `hilltopvillage.admin`） | ✅ |
| `/hilltop help` | 查看命令帮助（所有玩家可用；内容按权限分档） | ✅ |
| `/hilltop list` | 列出所有竞技场 | ✅ |
| `/hilltop arenas` | 查看详细竞技场状态与故障原因（管理员） | ✅ |
| `/hilltop manage` | 打开竞技场管理 GUI：查看任意竞技场、删除单个节点/出生点/刷怪点/村民/商店（详情页右键商店条目）、编辑游戏参数、恢复初始状态（管理员） | ❌ |
| `/hilltop enable [竞技场]` | 将竞技场加入启用队列（管理员） | ✅ |
| `/hilltop disable [竞技场]` | 禁用竞技场用于维护（管理员） | ✅ |
| `/hilltop deploy` | 打开部署菜单（管理员） | ❌ |
| `/hilltop setup` | 8 步引导式部署向导（管理员） | ❌ |
| `/hilltop config` | 打开配置中心 GUI（管理员） | ❌ |
| `/hilltop reloadconfig` | 重载游戏配置（game-settings.yml + monsters-config.yml + messages.yml + arenas.yml 定义）（管理员） | ✅ |
| `/hilltop shop reload` | 重载村民商店配置（管理员） | ✅ |
| `/hilltop shop give <玩家> [数量]` | 给在线玩家发放商店货币（能量水晶，默认 1、上限 6400）（管理员；任何世界均可用，含大厅） | ✅ |
| `/hilltop build` | 切换大厅建造模式（管理员，用于整修大厅；仅大厅世界可用） | ❌ |
| `/hilltop tps` | TPS/MSPT 诊断（管理员） | ✅ |

### 部署子命令 (`/hilltop deploy`)

| 命令 | 说明 |
|------|------|
| `confirmclear` | 确认清除所有生成点（`clearspawns` 的二次确认） |
| `setcore` | 将当前位置设为游戏核心 |
| `setwaiting` | 将当前位置设为等待区（玩家 join 后、开局前的集合点；可选，不设则用核心；对局中拒绝） |
| `addspawn` | 添加当前位置为玩家出生点 |
| `listspawns` | 列出所有已设置的玩家出生点 |
| `delspawn <id>` | 删除指定编号的玩家出生点 |
| `clearspawns` | 清除所有玩家出生点（需 `confirmclear` 确认） |
| `addmobspawn` | 添加当前位置为怪物刷怪点 |
| `listmobspawns` | 列出所有已设置的怪物刷怪点 |
| `delmobspawn <id>` | 删除指定编号的怪物刷怪点 |
| `clearmobspawns` | 清除所有怪物刷怪点（需 `confirmclearmob` 确认） |
| `reloadnodes` | 从 nodes.yml 重新读取节点注册表（不扫描方块；节点注册用向导第 4 步 [添加节点]） |
| `showparticles` | 展示所有玩家出生点的粒子效果（30 秒，绿色光柱） |
| `addvillager` | 将当前位置登记为村民位置（可多次，村民全灭 = 失败） |
| `listvillagers` | 列出所有已登记的村民 |
| `delvillager <id>` | 删除指定编号的村民 |
| `clearvillagers` | 清除所有村民 |
| `setshop` | 将当前位置设为商店 NPC 位置并立即生成 NPC |
| `clearshop` | 清除本竞技场的商店 NPC（位置条目 + 实体；对局中拒绝，需先 `stop`） |

### 部署向导子命令 (`/hilltop setup`)

向导进行中可用（一般通过聊天栏可点击按钮触发，无需手动输入）：

| 命令 | 说明 |
|------|------|
| `confirm-world` | 确认游戏世界（步骤 1） |
| `confirm-core` | 将当前位置设为村庄核心（步骤 2，确认后进入步骤 3） |
| `confirm-waiting` | 将当前位置设为等待区（**可选**；不推进步骤。步骤 2 中设置后停留本步；确认世界之后（步骤 2~8）都可通过聊天历史里的同一按钮补点，用于「先设核心、回头再设等待区」） |
| `addspawn` | 将当前位置添加为玩家出生点（步骤 3，反馈带序号） |
| `overview` | 打开生成点总览 GUI（步骤 3 枢纽：两套点计数/状态 + 两个子管理界面入口 + 唯一 [完成]） |
| `spawngui` | 打开玩家出生点管理 GUI（步骤 3，直达；界面内 [返回总览] 回到总览） |
| `spawns-done` | 完成生成点设置（步骤 3，仅向后兼容保留；与总览 [完成] 同一逻辑） |
| `addmobspawn` | 将当前位置添加为怪物刷怪点（步骤 3，反馈带序号） |
| `mobspawngui` | 打开怪物刷怪点管理 GUI（步骤 3，直达；界面内 [返回总览] 回到总览） |
| `confirm-nodes` | 确认能量节点设置（步骤 4，需至少 1 个节点） |
| `rescan` | 已废弃（只回提示；请用 [打开节点管理] GUI） |
| `villagers-done` | 完成村民放置，进入商店步骤（步骤 5，需至少 1 个村民） |
| `confirm-shop` | 将当前位置设为商店村民位置并立即生成 NPC（步骤 6，**必填**；设置后停留本步可覆盖/清除） |
| `showshopparticles` | 金色粒子预览商店位置（步骤 6，未设置时提示） |
| `clear-shop` | 清除本竞技场的商店位置与 NPC（步骤 6；清除后留在本步，对局中拒绝） |
| `preview` | 打开配置预览 GUI（步骤 7；spawn/村民/商店缺项会被拒绝并跳回补齐） |
| `goto <步骤>` | 跳转到指定步骤（1-8） |

> 步骤 3 部署两套独立坐标：先走到玩家出生点位置点击 [添加当前位置]（反馈为"生成点 #N 已添加"），再走到怪物刷怪点位置点击 [添加刷怪点]（反馈为"怪物刷怪点 #N 已添加"）。[打开生成点总览] 打开第 3 步枢纽界面：两套点的计数与配置状态一览，并可进入两个子管理界面（54 格 GUI，每页 45 个，各自带 [返回总览]）。唯一 [完成] 按钮在总览内（两套点都配好时显示绿色）——两套点各至少 1 个才能离开本步。
> 步骤 4 说明能量节点 = 世界中放置的重生锚：**走到锚旁边点击 [添加节点] 手动注册**（必须至少 1 个；0 节点开局后任意玩家阵亡都会直接判全队失败且无法复活）。[打开节点管理] GUI 可查看/删除已注册节点。
> 步骤 5 村民为**失败条件**：全部阵亡即游戏失败，请至少放置 1 个。走位点击 [添加村民] 记录，[打开村民管理] 核对，[完成] 进入下一步。
> 步骤 6 商店位置为**必填**：完成部署前必须设置商店村民位置。走到目标位置点 [设置商店位置]（设置后停留本步可覆盖 / 清除）；点 [清除商店位置] 删除重来（清除后留在本步），准备好后点 [继续] 进入预览。商店村民位置按竞技场持久化在 `arenas.yml` 的 `arenas.<id>.shop-npc` 节点，服务器重启后自动恢复；插件启动时会自动清理残留的重复商店村民实体。`/hilltop deploy setshop` / `/hilltop deploy clearshop` 与 `/hilltop manage` 详情页右键商店条目提供同样的设置 / 清除入口（清除对局中拒绝，需先 `stop`）。
> `/hilltop start` 前置校验：游戏已在进行中会提示先 stop；人数不足 min-players 会明确提示当前/所需人数，不再静默失败。

> **准入保护**：竞技场世界有传送准入保护——未加入对局的玩家无法用 `/tp`、`/execute in` 等外部手段传送进入竞技场世界（会提示"你还没有加入本竞技场"）；管理员豁免（便于部署），`/hilltop join` 正常加入不受影响。

### 配置子命令 (`/hilltop config`)

| 命令 | 说明 |
|------|------|
| `nodes repairitem <材料>` | 设置节点修复物品 |

## 权限

| 权限节点 | 默认 | 说明 |
|------|------|------|
| `hilltopvillage.admin` | OP | 管理员权限（包含所有子权限） |
| `hilltopvillage.config.admin` | OP | 配置中心 GUI 访问权限 |
| `hilltopvillage.config.rules` | false | 游戏规则配置权限 |
| `hilltopvillage.config.waves` | false | 波次配置权限 |
| `hilltopvillage.config.monsters` | false | 怪物属性配置权限 |
| `hilltopvillage.config.items` | false | 重锤/物品配置权限 |
| `hilltopvillage.config.nodes` | false | 能量节点配置权限 |

## 安装

1. 下载最新版本的 JAR 文件，放入服务器的 `plugins/` 目录
2. 重启服务器（或 `/plugman load HilltopVillage`）
3. 按 **[部署指南](#部署指南服主必读)** 的 6 个阶段完成部署

> 插件要求：**Paper 1.21.4+** / **Java 21**。首次启动会自动生成 `config.yml`、`arenas.yml`、`game-settings.yml`、`messages.yml`、`shop.yml`、`nodes.yml`、`spawnpoints.yml`。

### 生成的文件一览

| 文件 | 作用 |
|------|------|
| `config.yml` | 语言等基础设置 |
| `arenas.yml` | **多竞技场定义 + 大厅设置**（核心配置） |
| `game-settings.yml` | 所有游戏参数（可用 `/hilltop config` GUI 编辑） |
| `messages.yml` | 多语言文本 |
| `shop.yml` | 村民商店商品与价格 |
| `nodes.yml` | 能量节点坐标（部署向导写入） |
| `spawnpoints.yml` | 旧版商店村民位置的迁移来源（已不再写入；新位置见 `arenas.yml` 的 `arenas.<id>.shop-npc`） |
| `player-goods.yml` | 玩家物品快照（崩溃保护，自动维护） |
| `player-stats.yml` | 玩家统计（自动维护） |

## 配置

> 📖 三个配置文件的逐项解释（每个键管什么、默认值、改完要不要重启）见 [配置文件逐项解释](docs/guides/config-reference.md)。

### arenas.yml —— 竞技场与大厅（核心配置）

每个竞技场一个节点，包含世界、等待区、核心、生成点、人数与波次。

```yaml
default-arena: arena1          # /hilltop join 不带参数时加入的竞技场

lobby:
  world: world                 # 大厅世界
  spawn: {x: 0.5, y: 100.0, z: 0.5, yaw: 0.0, pitch: 0.0}

arenas:
  arena1:
    display-name: "&6&l天空堡垒"
    enabled: true
    world: hilltop_arena1      # 竞技场世界（必须与大厅不同）
    waiting-location: {x: 100.5, y: 80.0, z: 100.5}   # 开局前等待区
    core: {x: 100.0, y: 64.0, z: 100.0}               # 玩家重生点
    spawn-points: []           # 玩家出生点（部署向导写入）
    mob-spawn-points: []       # 怪物刷怪点（部署向导/命令写入）
    villagers: []              # 村民位置（部署向导写入）
    game:
      min-players: 2
      max-players: 6
      victory-waves: 20
      wave-interval-seconds: 30
```

### game-settings.yml —— 游戏参数

可用 `/hilltop config` 的 GUI 编辑，或直接改文件后 `/hilltop reloadconfig`。

```yaml
# 基础
min-players: 2                   # 开始游戏所需最少玩家（仅对「未在 arenas.yml 显式配置」的竞技场生效，见下方说明）
max-players: 6                   # 单局最大玩家数
victory-waves: 20                # 胜利所需波次
wave-interval-seconds: 30        # 波次之间休整时间
wave-timeout-seconds: 0          # 波次超时保险：默认关闭（0）；遇到异常情况用 /hilltop wave clear 或 wave skip 手动处理。改回正数（如 120）可重新启用"残怪传送到玩家并高亮 → 宽限 15 秒强制清除"的自动保险

# 阶段 1-3 新增
defeat-countdown-seconds: 20     # 失败后显示战报到传送回大厅的倒计时
villager-health: 20.0            # 村民最大生命值（全部阵亡 = 失败）
rejoin-timeout-seconds: 60       # 掉线重连窗口，0 = 关闭重连

map-restore:
  enabled: true                  # 对局结束回滚被破坏/放置的方块
scoreboard:
  enabled: true                  # 侧边栏记分板

# 节点
nodes:
  base-health: 100.0             # 节点初始血量
  buff-radius: 20.0              # Buff 生效半径
  repair-cost-item: GHAST_TEAR   # 修复物品
  repair-cost-amount: 1          # 每次修复消耗几个
  repair-amount-per-cost: 50.0   # 每消耗一个恢复多少血量
  buff-effects:                  # 节点增益（格式 "效果名:等级"，0 = I 级）
    - "RESISTANCE:0"
    - "REGENERATION:0"
  buff-refresh-ticks: 60         # 增益刷新周期
  buff-stack-cap: 3              # 多节点叠加的等级上限
  buff-duration-ticks: 100       # 单次增益持续时间

# 生成
spawning:
  spawn-radius-min: 20
  spawn-radius-max: 40
  spawn-y-offset: 0              # 生成高度偏移
  mob-cap-per-player: 15
  global-mob-cap: 80
  airdrop-max-per-dropper: 3     # 单个飞行抛投者整局空投轮数上限（防止空投失控卡服），0=禁用空投
```

# 开局初始套装（开局传送后向每名在场玩家发放；背包满则掉脚下）
# 默认：石剑 + 皮革四件套 + 面包x16 + 火把x8
starter-kit:
  enabled: true                  # 总开关：false = 不发放
  items:                         # material = 原版 Material 名，amount = 数量
    - material: STONE_SWORD
      amount: 1
    - material: LEATHER_HELMET
      amount: 1
    - material: LEATHER_CHESTPLATE
      amount: 1
    - material: LEATHER_LEGGINGS
      amount: 1
    - material: LEATHER_BOOTS
      amount: 1
    - material: BREAD
      amount: 16
    - material: TORCH
      amount: 8

### 波次配置（`game-settings.yml` 的 `waves` 段）

GUI 的「波次组合」页对应 `game-settings.yml` 末尾的 `waves` 段：数字键是波次编号，`default` 是未特别配置的波次所用的模板（出厂只单独配置了 1 / 5 / 10 三波，其余波次全部靠它）喵。每波三个字段：`count`（**每人只数**，实际刷 `count × 在场人数`）、`total-mobs`（**每人精确总数上限**，超出按比例裁剪、不足不补齐；三层裁剪取最小）、`weight`（仅当全波 `count` 全 0 / 缺失时的兼容权重）喵。

- **`total-mobs: 0` 可以停用一个波次**喵 —— 上限被裁到 0，一只不刷。这是「跳过某一波」的唯一受支持写法；**不要**用「删掉 `waves.default` 整段」来表达「不刷怪」，段缺失按「恢复出厂」处理并会被写回喵。
- **删除波次必须点 [保存并应用配置]**喵。删完不保存就 `/hilltop reloadconfig`，该波次会按磁盘内容**重新出现**（磁盘是权威）喵。
- 手工写进文件的新波次编号（如 `waves: {"7": ...}`）在 reload 或重启后**会真的生效**喵（旧版本会静默丢弃，1.1.0 已修）喵。

完整逐项说明见 [配置文件逐项解释](docs/guides/config-reference.md) 的 `waves` 段喵。

### config.yml

内部状态文件，**不含任何游戏参数**（游戏参数见 `game-settings.yml`），只保存语言与部署向导进度，插件自动维护。

```yaml
language: "zh"    # zh / en
```

完整说明请参考 `plugins/HilltopVillage/` 下的各配置文件（文件内均带中文注释）。

## 特殊怪物

| 怪物 | 实体类型 | 技能 |
|------|------|------|
| **自爆甲虫** | 洞穴蜘蛛 | 冲向能量节点自爆，造成大量节点伤害（`monsters.explode-beetle.entity-explosion` 可关闭附带实体爆炸，只结算节点伤害） |
| **钩爪猎手** | 骷髅 | 远程射出钩爪，将玩家传送到身边并施加失明+缓慢 |
| **飞行抛投者** | 幻翼 | 飞至玩家上方空投僵尸群 |

> 上表为默认实体类型，可在 `monsters-config.yml` 中通过 `entity-type` 修改（如把 `explode-beetle` 改为 `ZOMBIE`），改后执行 `/hilltop reloadconfig` 生效。

## 依赖

- Paper 1.21.4+
- Java 21
- ItemsAdder（可选，用于自定义物品/怪物模型）
- TAB-Bridge（可选，群组服子服侧装；装了就代表「代理侧可能在用 TAB」，`tab.header-footer-mode: auto` 据此让渡头/尾）
- PlaceholderAPI（可选，装了之后 `display.yml` / `messages.yml` 的文本可写 PAPI 占位符）

## 构建

需要 JDK 21 与 Maven 3.9.9。推荐在项目根目录使用随仓库提供的构建脚本 `tools/build.sh`（脚本会自动切到 `pom.xml` 所在目录，因此在任何位置调用都可以）：

```bash
./tools/build.sh clean package
```

`tools/build.sh` 会自动探测并切换 JDK 21（`JAVA_HOME` 已是 21 则直接沿用），所有参数原样透传给 Maven，不带参数时等价于 `mvn clean package`。例如：

```bash
./tools/build.sh -o compile                  # 离线编译
./tools/build.sh -DskipTests clean package   # 跳过测试构建
./tools/build.sh test                        # 仅运行测试
```

`tools/build.sh` 需要 Git Bash / MSYS 环境，原生 cmd / PowerShell 不能直接执行（改用 `tools\build.cmd`）。可用 `HV_JDK21_HOME` 覆盖 JDK 21 位置，`HV_JDK21_GLOB` 覆盖自动探测路径（默认 `/d/Java/zulu21.48.17-*`），`HV_MAVEN` 覆盖 Maven 路径。

手动方式：如果直接调用 `mvn`，必须先设置 JDK 21 的 `JAVA_HOME`。本机默认 shell 的 `JAVA_HOME` 指向 JDK 17，与编译目标 21 冲突；未切换时 `maven-enforcer-plugin` 会在 `validate` 阶段拦下构建并打印清晰的中文提示，不会再出现晦涩的「无效的目标发行版: 21」。

> `pom.xml` 的编译目标属性已从 `java.version` 改名为 `<java.target.version>21</java.target.version>`：避免遮蔽 JVM 系统属性 `java.version`，否则 enforcer 会把当前 JDK 17 误读成 21。

```bash
# Git Bash / MSYS
export JAVA_HOME="D:/Java/zulu21.48.17-ca-jdk21.0.10-win_x64"
"D:/maven/apache-maven-3.9.9/bin/mvn" clean package
```

```powershell
# 原生 PowerShell
$env:JAVA_HOME = "D:\Java\zulu21.48.17-ca-jdk21.0.10-win_x64"
D:\maven\apache-maven-3.9.9\bin\mvn.cmd clean package
```

JAR 文件将生成在 `target/` 目录。

## 许可证

本项目采用 [PolyForm Noncommercial License 1.0.0](https://polyformproject.org/licenses/noncommercial/1.0.0/)。

任何使用、修改或分发，都必须保留项目根目录下的 `LICENSE` 和 `NOTICE` 文件，并确保其内容完整。

## Star History

<a href="https://www.star-history.com/?repos=sqkl520%2FMinecraft-server-plugin-Hilltop-Defense&type=date&legend=top-left">
 <picture>
   <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense&type=date&theme=dark&legend=top-left" />
   <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense&type=date&legend=top-left" />
   <img alt="Star History Chart" src="https://api.star-history.com/chart?repos=DreamSkySoapyWater/Minecraft-server-plugin-Hilltop-Defense&type=date&legend=top-left" />
 </picture>
</a>