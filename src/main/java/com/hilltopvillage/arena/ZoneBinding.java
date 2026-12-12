package com.hilltopvillage.arena;

import java.util.Objects;

/**
 * Zone binding from arenas.yml (per-arena geometry).
 * Holds the template name and optional share for a zone.
 */
public final class ZoneBinding {

    private final String template;
    private final double share; // -1 = not set (default to point count)

    public ZoneBinding(String template, double share) {
        this.template = template;
        this.share = share;
    }

    public String getTemplate() {
        return template;
    }

    public double getShare() {
        return share;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ZoneBinding other)) return false;
        return Double.compare(share, other.share) == 0 && Objects.equals(template, other.template);
    }

    @Override
    public int hashCode() {
        return Objects.hash(template, share);
    }
}