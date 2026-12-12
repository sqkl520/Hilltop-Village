package com.hilltopvillage.arena;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Encapsulates the zone configuration for mob spawn points.
 * Phase 2: Per-point zone assignment with shared zone bindings.
 *
 * <p><b>Immutability:</b> Instances are immutable; {@link #normalizedTo(int)} returns a new instance
 * with the zone-by-point list resized while keeping zone bindings unchanged.</p>
 */
public final class MobSpawnPlan {

    /** Zone name for each mob spawn point (parallel to the points list). */
    private final List<String> zoneByPoint;

    /** Zone bindings: zone name → template + optional share. */
    private final Map<String, ZoneBinding> zoneBindings;

    public MobSpawnPlan(List<String> zoneByPoint, Map<String, ZoneBinding> zoneBindings) {
        this.zoneByPoint = zoneByPoint != null
                ? Collections.unmodifiableList(new java.util.ArrayList<>(zoneByPoint))
                : Collections.emptyList();
        this.zoneBindings = zoneBindings != null
                ? Collections.unmodifiableMap(new LinkedHashMap<>(zoneBindings))
                : Collections.emptyMap();
    }

    /** Returns the zone name for each mob spawn point (aligned with points list). */
    public List<String> getZoneByPoint() {
        return zoneByPoint;
    }

    /** Returns the zone bindings (zone name → ZoneBinding). */
    public Map<String, ZoneBinding> getZoneBindings() {
        return zoneBindings;
    }

    /**
     * Returns a new MobSpawnPlan with zoneByPoint resized to match the given point count.
     * <ul>
     *   <li>If newPointCount > current size: pads with "default" entries.</li>
     *   <li>If newPointCount < current size: trims the list.</li>
     *   <li>zoneBindings are copied unchanged.</li>
     * </ul>
     *
     * @param newPointCount desired number of mob spawn points (must be >= 0)
     * @return new MobSpawnPlan with resized zoneByPoint
     */
    public MobSpawnPlan normalizedTo(int newPointCount) {
        if (newPointCount < 0) {
            throw new IllegalArgumentException("newPointCount must be >= 0");
        }
        List<String> resized = new java.util.ArrayList<>(zoneByPoint);
        int current = resized.size();
        if (newPointCount > current) {
            for (int i = current; i < newPointCount; i++) {
                resized.add("default");
            }
        } else if (newPointCount < current) {
            resized = resized.subList(0, newPointCount);
        }
        return new MobSpawnPlan(resized, zoneBindings);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof MobSpawnPlan other)) return false;
        return Objects.equals(zoneByPoint, other.zoneByPoint)
                && Objects.equals(zoneBindings, other.zoneBindings);
    }

    @Override
    public int hashCode() {
        return Objects.hash(zoneByPoint, zoneBindings);
    }
}