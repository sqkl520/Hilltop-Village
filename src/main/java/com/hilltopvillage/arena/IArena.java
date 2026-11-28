package com.hilltopvillage.arena;

import com.hilltopvillage.core.GameState;
import org.bukkit.Location;
import org.bukkit.entity.Player;

import java.util.List;
import java.util.UUID;

/**
 * Arena interface - represents a single game instance.
 * Inspired by BedWars1058's IArena pattern.
 *
 * <p>Each arena is an independent game instance with its own:
 * - Player list
 * - Game state (WAITING → STARTING → RUNNING → ENDING)
 * - Wave manager
 * - Node system
 * - Shop instances
 *
 * <p>Multiple arenas can run simultaneously on different worlds or regions.
 */
public interface IArena {

    // ========== Basic Info ==========

    /**
     * Arena unique identifier (e.g. "arena1", "skylands", "desert_fortress").
     * Must match the ID in arenas.yml.
     */
    String getArenaId();

    /**
     * Display name shown to players (supports color codes).
     * Example: "§6§lSkylands Fortress"
     */
    String getDisplayName();

    /**
     * Arena world name.
     */
    String getWorldName();

    // ========== Game State ==========

    /**
     * Current game state.
     * WAITING → waiting for players to join
     * STARTING → countdown before game starts (10 seconds)
     * RUNNING → game in progress
     * ENDING → game over, cleaning up
     */
    GameState getState();

    /**
     * Change arena state.
     * Triggers state transition logic (e.g. WAITING→STARTING starts countdown).
     */
    void setState(GameState state);

    // ========== Player Management ==========

    /**
     * All players currently in this arena (alive + spectators).
     */
    List<Player> getPlayers();

    /**
     * Add a player to this arena.
     * Teleports the player to the arena's waiting area and switches them to adventure mode.
     *
     * <p><b>起始物品不在这里发</b>：开局时才由 {@code onGameStart()} 换上 starter-kit
     * （等待期玩家仍是空手）。{@code addPlayer} 一侧只做背包快照（交给
     * {@code PlayerGoodsManager}）与传送/游戏模式，不发放任何物品。</p>
     *
     * @return true if joined successfully, false if arena is full/disabled
     */
    boolean addPlayer(Player player);

    /**
     * Remove a player from this arena.
     * Teleports the player to the <b>lobby spawn</b> (server-wide waiting area, not the arena's
     * own waiting area), restores their saved inventory/exp/vitals, and switches them back to
     * survival.
     *
     * <p><b>背包只在「无快照」时才清空</b>：正常路径走 {@code PlayerGoodsManager.restore()}
     * 归还快照，绝不动玩家自己的物品。只有快照缺失且离场瞬间确实处于对局中
     * （STARTING / RUNNING / WAVE_INTERMISSION，见
     * {@code ArenaInstance.shouldClearInventoryOnMissingSnapshot}）时，才把背包视为
     * 「带出了游戏物品」而清空——结算/重置窗口的幽灵成员不会被清。</p>
     *
     * @param player player to remove
     */
    void removePlayer(Player player);

    /**
     * Check if a player is in this arena.
     */
    boolean isPlayer(UUID uuid);

    /**
     * Check if a player is in this arena.
     */
    boolean isPlayer(Player player);

    // ========== Game Control ==========

    /**
     * Start the game immediately (skip countdown).
     * Only works if state is WAITING or STARTING.
     */
    void startGame();

    /**
     * Stop the game immediately.
     * Kicks all players, resets arena state.
     */
    void stopGame();

    /**
     * Current wave number (1-based).
     * Returns 0 if game hasn't started.
     */
    int getCurrentWave();

    /**
     * Total waves to victory.
     */
    int getTotalWaves();

    // ========== Locations ==========

    /**
     * Core location (village core that players must defend).
     */
    Location getCoreLocation();

    /**
     * Lobby spawn point (where players wait before game starts).
     *
     * <p>实现返回的是<b>本竞技场在 arenas.yml 里配置的等待区</b>；未单独配置时跟随 core
     * （{@code ArenaDefinition} 构造期已回退），两者都没有（未部署）时返回 {@code null}。
     * <b>不会</b>回退到 {@link #getSpawnPoints()} 的第一个出生点——出生点是开局传送目标，
     * 与等待区是两个不同用途的坐标。</p>
     */
    Location getLobbySpawn();

    /**
     * Player spawn points (for in-game respawn).
     */
    List<Location> getSpawnPoints();

    // ========== Messaging ==========

    /**
     * Send an i18n message to all players in this arena.
     *
     * @param key message key from messages.yml
     * @param args message arguments
     */
    void broadcastI18n(String key, Object... args);

    // ========== Status ==========

    /**
     * Check if arena is enabled in arenas.yml.
     */
    boolean isEnabled();

    /**
     * Check if arena is available for join.
     * Returns true if the arena is deployed, state is WAITING, and player count < max.
     */
    boolean isAvailable();

    /**
     * 竞技场是否已完成部署。
     *
     * <p><b>合取实际退化为「至少 1 个玩家出生点」</b>：实现是
     * {@code hasSpawnPoints() && hasEffectiveMobSpawnPoints()}，而后者在玩家出生点非空时
     * 恒为真（旧存档双用回退：独立怪物刷怪点为空就用玩家出生点刷怪）。因此只要有一个玩家
     * 出生点，即使没配独立刷怪点也会被判为已部署——这是刻意保留的兼容语义，不是漏判。
     * 未部署的竞技场不应出现在可选列表中，也不允许开局。</p>
     */
    boolean isDeployed();

    /**
     * 竞技场世界是否已加载。
     *
     * <p>false 表示「不可用」：arenas.yml 里写了这个竞技场，但对应的地图存档不存在或未被加载。
     * 与 {@link #isDeployed()}（世界在、但还没配生成点）是两种不同的状态。</p>
     */
    boolean isWorldAvailable();

    /**
     * Check if arena is full.
     */
    boolean isFull();

    /**
     * Current player count.
     */
    int getPlayerCount();

    /**
     * Minimum players to start.
     */
    int getMinPlayers();

    /**
     * Maximum players allowed.
     */
    int getMaxPlayers();
}
