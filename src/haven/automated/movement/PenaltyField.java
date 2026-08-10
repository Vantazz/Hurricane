package haven.automated.movement;

import haven.Coord;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Decaying memory of places that did not work.
 *
 * This single mechanism replaces every stuck-recovery device the old walker
 * carried — the stuck-spot no-go blobs, the rejected cliff edges, the flee
 * blacklist, the frozen-leg counter, both stuck timeouts and the breadcrumb
 * rewind. When the character fails to make the progress the plan predicted, the
 * cells it failed to traverse get more expensive and the next replan routes
 * differently. No condition is enumerated, so it covers the cases nobody
 * thought of: shut gates, hitboxes the client doesn't know about, another player
 * standing in a doorway, terrain the server disagrees about.
 *
 * Crucially the weights DECAY, so a route closed by something temporary reopens
 * on its own instead of being poisoned for the rest of the walk.
 */
public class PenaltyField {
    /** Cost added per stamp, in cells of detour. */
    public double stampWeight = 70;
    /** Seconds for a stamp to fall to half strength. */
    public double halfLife = 18;
    /** Stamps below this are dropped. */
    private static final double FLOOR = 2.0;

    public static class Entry {
        public final Coord tile;
        public final double weight;
        Entry(Coord tile, double weight) { this.tile = tile; this.weight = weight; }
    }

    private static class Mark {
        double weight;
        long at;
    }

    private final Map<Coord, Mark> marks = new HashMap<>();

    /** Add penalty to a tile, accumulating if it's already suspect. */
    public synchronized void stamp(Coord tile) {
        stamp(tile, stampWeight);
    }

    public synchronized void stamp(Coord tile, double weight) {
        Mark m = marks.get(tile);
        long now = System.currentTimeMillis();
        if (m == null) {
            m = new Mark();
            marks.put(tile, m);
        } else {
            m.weight = decayed(m, now);
        }
        m.weight += weight;
        m.at = now;
    }

    /** Stamp a small blob so the replan commits to a genuinely different way. */
    public synchronized void stampBlob(Coord tile, int radiusTiles) {
        for (int dy = -radiusTiles; dy <= radiusTiles; dy++) {
            for (int dx = -radiusTiles; dx <= radiusTiles; dx++) {
                double d = Math.hypot(dx, dy);
                if (d > radiusTiles) continue;
                double falloff = 1.0 - (d / (radiusTiles + 1.0));
                stamp(tile.add(dx, dy), stampWeight * falloff);
            }
        }
    }

    private double decayed(Mark m, long now) {
        double dt = (now - m.at) / 1000.0;
        return m.weight * Math.pow(0.5, dt / halfLife);
    }

    /** Current live penalties, pruning anything that has faded out. */
    public synchronized List<Entry> live() {
        long now = System.currentTimeMillis();
        List<Entry> out = new ArrayList<>(marks.size());
        marks.entrySet().removeIf(e -> {
            double w = decayed(e.getValue(), now);
            if (w < FLOOR) return true;
            out.add(new Entry(e.getKey(), w));
            return false;
        });
        return out;
    }

    public synchronized void clear() {
        marks.clear();
    }

    public synchronized int size() {
        return marks.size();
    }
}
