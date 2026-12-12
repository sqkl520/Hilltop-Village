package com.hilltopvillage.arena;

import org.bukkit.Location;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Objects;

/**
 * Immutable definition of one arena.
 *
 * <p>Locations are copied on input and output so callers cannot mutate the
 * definition through Bukkit's mutable Location type.</p>
 *
 * <p><b>空值契约：</b>{@link #getCore()} 与 {@link #getShopNpc()} 允许返回 null，
 * 表示该竞技场<b>尚未部署</b>（管理员重置竞技场会清掉 arenas.yml 里的 core / shop-npc 段，
 * 但竞技场定义仍留在 registry 中，以便在 GUI 里显示为「未部署」并重新部署）。
 * 调用方必须容忍 null——例如 {@code ArenaInstance} 不允许在 core 为 null 时创建实例。</p>
 */
public final class ArenaDefinition {

    private final String id;
    private final String displayName;
    private final boolean enabled;
    private final String worldName;
    private final Location waitingLocation;  // ✅ 等待区位置（游戏开始前玩家等待的地方）
    private final Location core;             // null = 尚未部署
    private final Location shopNpc;          // null = 本竞技场未配置商店 NPC
    private final List<Location> spawnPoints;
    /** 怪物刷怪点（STORY-1.2：与玩家出生点 {@link #spawnPoints} 分离的第二套坐标） */
    private final List<Location> mobSpawnPoints;
    /** 怪物刷怪点的 zone 分配（Phase 2：每点独立配置），索引与 mobSpawnPoints 对齐 */
    private final List<String> mobSpawnPointZones;
    /** 怪物刷怪点的 zone 绑定（Phase 2：每点独立配置） */
    private final Map<String, ZoneBinding> mobSpawnZones;
    /** Phase 2: 整合的怪物刷怪计划（zoneByPoint + zoneBindings） */
    private final MobSpawnPlan mobSpawnPlan;
    private final int nodeSearchRadius;
    private final int spawnRadiusMin;
    private final int spawnRadiusMax;
    private final int spawnYOffset;
    private final int minPlayers;
    private final int maxPlayers;
    private final int victoryWaves;
    private final int waveIntervalSeconds;

    /**
     * @param core 竞技场核心位置；<b>null 表示尚未部署</b>（读取方必须容忍 null）
     */
    public ArenaDefinition(String id, String displayName, boolean enabled, String worldName,
                           Location waitingLocation, Location core, List<Location> spawnPoints,
                           int nodeSearchRadius, int spawnRadiusMin, int spawnRadiusMax, int spawnYOffset) {
        this(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints, nodeSearchRadius,
                spawnRadiusMin, spawnRadiusMax, spawnYOffset, 2, 6, 20, 30, null);
    }

    /**
     * @param core 竞技场核心位置；<b>null 表示尚未部署</b>（读取方必须容忍 null）
     */
    public ArenaDefinition(String id, String displayName, boolean enabled, String worldName,
                           Location waitingLocation, Location core, List<Location> spawnPoints,
                           int nodeSearchRadius, int spawnRadiusMin, int spawnRadiusMax, int spawnYOffset,
                           int minPlayers, int maxPlayers, int victoryWaves,
                           int waveIntervalSeconds) {
        this(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints, nodeSearchRadius,
                spawnRadiusMin, spawnRadiusMax, spawnYOffset, minPlayers, maxPlayers, victoryWaves,
                waveIntervalSeconds, null);
    }

    /**
     * @param core    竞技场核心位置；<b>null 表示尚未部署</b>（读取方必须容忍 null）
     * @param shopNpc 本竞技场的商店 NPC 位置；null 表示未配置
     */
    public ArenaDefinition(String id, String displayName, boolean enabled, String worldName,
                           Location waitingLocation, Location core, List<Location> spawnPoints,
                           int nodeSearchRadius, int spawnRadiusMin, int spawnRadiusMax, int spawnYOffset,
                           int minPlayers, int maxPlayers, int victoryWaves,
                           int waveIntervalSeconds, Location shopNpc) {
        this(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints, List.of(),
                Collections.emptyList(), Collections.emptyMap(), null,
                nodeSearchRadius, spawnRadiusMin, spawnRadiusMax, spawnYOffset,
                minPlayers, maxPlayers, victoryWaves, waveIntervalSeconds, shopNpc);
    }

    /**
     * @param core            竞技场核心位置；<b>null 表示尚未部署</b>（读取方必须容忍 null）
     * @param shopNpc         本竞技场的商店 NPC 位置；null 表示未配置
     * @param mobSpawnPoints  怪物刷怪点；null/空 视为未部署（旧存档缺该键时自动兼容）
     */
    public ArenaDefinition(String id, String displayName, boolean enabled, String worldName,
                           Location waitingLocation, Location core, List<Location> spawnPoints,
                           List<Location> mobSpawnPoints,
                           int nodeSearchRadius, int spawnRadiusMin, int spawnRadiusMax, int spawnYOffset,
                           int minPlayers, int maxPlayers, int victoryWaves,
                           int waveIntervalSeconds, Location shopNpc) {
        this(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints, mobSpawnPoints,
                Collections.emptyList(), Collections.emptyMap(), null,
                nodeSearchRadius, spawnRadiusMin, spawnRadiusMax, spawnYOffset,
                minPlayers, maxPlayers, victoryWaves, waveIntervalSeconds, shopNpc);
    }

    /**
     * @param core                 竞技场核心位置；<b>null 表示尚未部署</b>（读取方必须容忍 null）
     * @param shopNpc              本竞技场的商店 NPC 位置；null 表示未配置
     * @param mobSpawnPoints       怪物刷怪点；null/空 视为未部署（旧存档缺该键时自动兼容）
     * @param mobSpawnPointZones   怪物刷怪点的 zone 列表，与 mobSpawnPoints 索引对齐
     * @param mobSpawnZones        怪物刷怪点的 zone 绑定（Phase 2：每点独立配置）
     * @param mobSpawnPlan         Phase 2: 整合的怪物刷怪计划（zoneByPoint + zoneBindings）
     */
    public ArenaDefinition(String id, String displayName, boolean enabled, String worldName,
                           Location waitingLocation, Location core, List<Location> spawnPoints,
                           List<Location> mobSpawnPoints,
                           List<String> mobSpawnPointZones,
                           Map<String, ZoneBinding> mobSpawnZones,
                           MobSpawnPlan mobSpawnPlan,
                           int nodeSearchRadius, int spawnRadiusMin, int spawnRadiusMax, int spawnYOffset,
                           int minPlayers, int maxPlayers, int victoryWaves,
                           int waveIntervalSeconds, Location shopNpc) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("Arena ID must not be blank");
        }
        if (worldName == null || worldName.isBlank()) {
            throw new IllegalArgumentException("Arena world name must not be blank");
        }
        this.id = id;
        this.displayName = displayName;
        this.enabled = enabled;
        this.worldName = worldName;
        // 等待区未配置时跟随 core；core 也为 null（未部署）时保持 null，由调用方兜底
        this.waitingLocation = copyLocation(waitingLocation != null ? waitingLocation : core);
        this.core = copyLocation(core);
        this.shopNpc = copyLocation(shopNpc);
        List<Location> copies = new ArrayList<>();
        if (spawnPoints != null) {
            for (Location spawnPoint : spawnPoints) {
                copies.add(copyLocation(Objects.requireNonNull(spawnPoint, "spawnPoint")));
            }
        }
        this.spawnPoints = Collections.unmodifiableList(copies);
        // 怪物刷怪点：与玩家出生点同口径的防御性拷贝（null → 空列表 = 未部署）
        List<Location> mobCopies = new ArrayList<>();
        if (mobSpawnPoints != null) {
            for (Location mobSpawnPoint : mobSpawnPoints) {
                mobCopies.add(copyLocation(Objects.requireNonNull(mobSpawnPoint, "mobSpawnPoint")));
            }
        }
        this.mobSpawnPoints = Collections.unmodifiableList(mobCopies);
        this.mobSpawnZones = mobSpawnZones != null ? Collections.unmodifiableMap(new LinkedHashMap<>(mobSpawnZones))
                : Collections.emptyMap();
        this.mobSpawnPointZones = mobSpawnPointZones != null ? Collections.unmodifiableList(new ArrayList<>(mobSpawnPointZones))
                : Collections.emptyList();
        this.mobSpawnPlan = mobSpawnPlan;
        this.nodeSearchRadius = nodeSearchRadius;
        this.spawnRadiusMin = spawnRadiusMin;
        this.spawnRadiusMax = spawnRadiusMax;
        this.spawnYOffset = spawnYOffset;
        this.minPlayers = minPlayers;
        this.maxPlayers = maxPlayers;
        this.victoryWaves = victoryWaves;
        this.waveIntervalSeconds = waveIntervalSeconds;
    }

    public String getId() { return id; }
    public String getDisplayName() { return displayName; }
    public boolean isEnabled() { return enabled; }
    public String getWorldName() { return worldName; }
    /** 等待区位置；未配置且 core 也为空（未部署）时返回 null */
    public Location getWaitingLocation() { return copyLocation(waitingLocation); }
    /** 竞技场核心位置；<b>null = 尚未部署</b>（重置竞技场会清掉该位置） */
    public Location getCore() { return copyLocation(core); }
    /** 本竞技场的商店 NPC 位置；null = 未配置 */
    public Location getShopNpc() { return copyLocation(shopNpc); }

    /** Returns an immutable list containing defensive copies of all locations. */
    public List<Location> getSpawnPoints() {
        List<Location> copies = new ArrayList<>(spawnPoints.size());
        for (Location spawnPoint : spawnPoints) copies.add(copyLocation(spawnPoint));
        return Collections.unmodifiableList(copies);
    }

    /**
     * Returns an immutable list containing defensive copies of all mob spawn locations.
     *
     * <p>STORY-1.2：玩家出生点与怪物刷怪点分离。开局传送玩家走 {@link #getSpawnPoints()}，
     * {@code WaveManager} 刷怪走本方法。旧存档缺 {@code mob-spawn-points} 键时返回空列表，
     * 生效的兼容语义由 {@code GameManager#hasEffectiveMobSpawnPoints()} 决定（双用回退）。</p>
     */
    public List<Location> getMobSpawnPoints() {
        List<Location> copies = new ArrayList<>(mobSpawnPoints.size());
        for (Location mobSpawnPoint : mobSpawnPoints) copies.add(copyLocation(mobSpawnPoint));
        return Collections.unmodifiableList(copies);
    }

    /**
     * Returns the zone names for each mob spawn point (aligned with getMobSpawnPoints indices).
     */
    public List<String> getMobSpawnPointZones() {
        return mobSpawnPointZones;
    }

    /**
     * Returns the zone bindings for mob spawn points (Phase 2).
     * Returns an unmodifiable map of zone name -> ZoneBinding.
     */
    public Map<String, ZoneBinding> getMobSpawnZones() {
        return mobSpawnZones;
    }

    /**
     * Returns the MobSpawnPlan (Phase 2: zoneByPoint + zoneBindings).
     */
    public MobSpawnPlan getMobSpawnPlan() {
        return mobSpawnPlan;
    }

    public int getNodeSearchRadius() { return nodeSearchRadius; }
    public int getSpawnRadiusMin() { return spawnRadiusMin; }
    public int getSpawnRadiusMax() { return spawnRadiusMax; }
    public int getSpawnYOffset() { return spawnYOffset; }
    public int getMinPlayers() { return minPlayers; }
    public int getMaxPlayers() { return maxPlayers; }
    public int getVictoryWaves() { return victoryWaves; }
    public int getWaveIntervalSeconds() { return waveIntervalSeconds; }

    /**
     * 派生一个只替换 4 个游戏参数的新定义，其余字段（世界、坐标、启用状态、名称）原样保留。
     *
     * <p>本类不可变、没有 setter，管理员在竞技场管理 GUI 改参数时走这条路径。</p>
     *
     * <p><b>刻意不提供「整体替换定义」的方法</b>：管理 GUI 只改数值，用 {@code refreshDefinition}
     * 之类的整体替换会把坐标类字段一并带过来，而 {@code AdminDeployManager} 手里还有一份
     * 自己的生成点副本，两者一旦不同步就会出现「GUI 显示 3 个生成点、实际刷 2 个」这类静默错位。</p>
     *
     * @param minPlayers          最少开局人数（&ge; 1）
     * @param maxPlayers          人数上限（&ge; minPlayers）
     * @param victoryWaves        通关波数（&ge; 1）
     * @param waveIntervalSeconds 波次间隔秒数（&ge; 1）
     */
    public ArenaDefinition withGameParams(int minPlayers, int maxPlayers,
                                          int victoryWaves, int waveIntervalSeconds) {
        return new ArenaDefinition(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints,
                mobSpawnPoints, mobSpawnPointZones, mobSpawnZones, mobSpawnPlan,
                nodeSearchRadius, spawnRadiusMin, spawnRadiusMax, spawnYOffset,
                minPlayers, maxPlayers, victoryWaves, waveIntervalSeconds, shopNpc);
    }

    /**
     * 派生一个只替换「等待区位置」的新定义，其余字段原样保留。
     *
     * <p>用途：{@code AdminDeployManager.setWaitingLocation()} 落盘后由
     * {@code ArenaInstance.applyWaitingLocation()} 把新值推送给本实例 —— {@code ArenaInstance}
     * 持有的 {@code definition} 是构造期快照，而 {@link #getWaitingLocation()} 直接读它
     * （不像 core / spawn-points 那样实时读 {@code GameManager}），不推送的话
     * 「部署后不重启服务器」的玩家 join 时仍会被传到旧等待区。</p>
     *
     * <p>与 {@link #withGameParams} 同一克制口径：只换本字段，绝不整体替换坐标集合
     * （生成点 / 村民 / 商店仍以 {@code AdminDeployManager} 持有的副本为准）。</p>
     *
     * @param waitingLocation 新的等待区位置；null 表示「未单独设置」（构造函数会回退到 core）
     */
    public ArenaDefinition withWaitingLocation(Location waitingLocation) {
        return new ArenaDefinition(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints,
                mobSpawnPoints, mobSpawnPointZones, mobSpawnZones, mobSpawnPlan,
                nodeSearchRadius, spawnRadiusMin, spawnRadiusMax, spawnYOffset,
                minPlayers, maxPlayers, victoryWaves, waveIntervalSeconds, shopNpc);
    }

    public static Builder builder(String id, String worldName, Location core) {
        return new Builder(id, worldName, core);
    }

    public static Builder builder(String id, String worldName, Location waitingLocation, Location core) {
        return new Builder(id, worldName, waitingLocation, core);
    }

    /** 位置防御性拷贝；null 原样返回（core / shop-npc 允许为空 = 未部署） */
    private static Location copyLocation(Location location) {
        return location == null ? null : location.clone();
    }

    public static final class Builder {
        private final String id;
        private final String worldName;
        private final Location waitingLocation;
        private final Location core;
        private Location shopNpc;
        private String displayName;
        private boolean enabled = true;
        private List<Location> spawnPoints = List.of();
        private List<Location> mobSpawnPoints = List.of();
        private List<String> mobSpawnPointZones = List.of();
        private Map<String, ZoneBinding> mobSpawnZones = new LinkedHashMap<>();
        private MobSpawnPlan mobSpawnPlan;
        private int nodeSearchRadius;
        private int spawnRadiusMin;
        private int spawnRadiusMax;
        private int spawnYOffset;
        private int minPlayers = 2;
        private int maxPlayers = 6;
        private int victoryWaves = 20;
        private int waveIntervalSeconds = 30;

        private Builder(String id, String worldName, Location core) {
            this.id = id;
            this.worldName = worldName;
            this.waitingLocation = core;  // 默认等待区和核心位置相同
            this.core = core;
        }

        private Builder(String id, String worldName, Location waitingLocation, Location core) {
            this.id = id;
            this.worldName = worldName;
            this.waitingLocation = waitingLocation;
            this.core = core;
        }

        public Builder displayName(String value) { displayName = value; return this; }
        public Builder enabled(boolean value) { enabled = value; return this; }
        public Builder spawnPoints(List<Location> value) { spawnPoints = value; return this; }
        /** 怪物刷怪点（对应 arenas.yml 的 {@code arenas.<id>.mob-spawn-points}） */
        public Builder mobSpawnPoints(List<Location> value) { mobSpawnPoints = value; return this; }
        /** 怪物刷怪点的 zone 列表（Phase 2：每点独立配置） */
        public Builder mobSpawnPointZones(List<String> value) { mobSpawnPointZones = value; return this; }
        /** 怪物刷怪点的 zone 绑定（Phase 2：每点独立配置） */
        public Builder mobSpawnZones(Map<String, ZoneBinding> value) { mobSpawnZones = value; return this; }
        /** Phase 2: 整合的怪物刷怪计划（zoneByPoint + zoneBindings） */
        public Builder mobSpawnPlan(MobSpawnPlan value) { mobSpawnPlan = value; return this; }
        /** 商店 NPC 位置（null = 本竞技场未配置，对应 arenas.yml 的 {@code arenas.<id>.shop-npc}） */
        public Builder shopNpc(Location value) { shopNpc = value; return this; }
        public Builder nodeSearchRadius(int value) { nodeSearchRadius = value; return this; }
        public Builder spawnRadiusMin(int value) { spawnRadiusMin = value; return this; }
        public Builder spawnRadiusMax(int value) { spawnRadiusMax = value; return this; }
        public Builder spawnYOffset(int value) { spawnYOffset = value; return this; }
        public Builder minPlayers(int value) { minPlayers = value; return this; }
        public Builder maxPlayers(int value) { maxPlayers = value; return this; }
        public Builder victoryWaves(int value) { victoryWaves = value; return this; }
        public Builder waveIntervalSeconds(int value) { waveIntervalSeconds = value; return this; }

        public ArenaDefinition build() {
            return new ArenaDefinition(id, displayName, enabled, worldName, waitingLocation, core, spawnPoints,
                    mobSpawnPoints, mobSpawnPointZones, mobSpawnZones, mobSpawnPlan,
                    nodeSearchRadius, spawnRadiusMin, spawnRadiusMax, spawnYOffset,
                    minPlayers, maxPlayers, victoryWaves, waveIntervalSeconds, shopNpc);
        }
    }
}