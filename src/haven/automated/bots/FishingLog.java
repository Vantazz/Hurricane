package haven.automated.bots;

import haven.Coord;
import haven.GameUI;
import haven.MCache;
import haven.automated.bot.Almanac;
import haven.automated.world.Anchor;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * What the water holds, tile by tile, written down.
 *
 * Fishing runs off a hidden node map: some tiles carry some fish at some
 * prominence, modified by the hour and by the phase of the moon. None of that
 * is published. What <em>is</em> published is what a cast at a given spot
 * offers right now, and that is one sample of the thing. Enough samples make a
 * map, and the map is the only way to answer "where should I stand to catch a
 * sturgeon" without casting everywhere again every time.
 *
 * <h2>Samples are anchored to grids, not to coordinates</h2>
 *
 * Absolute tile coordinates are re-based every session and every level change,
 * so a log of them describes somewhere different tomorrow — which is worse than
 * having no log, because it looks authoritative. Every entry here is an
 * {@link Anchor}: a grid id, an offset inside that grid, and a size of one
 * tile. Grid ids are stable identity, so a spot recorded last week resolves to
 * the same water this week, and resolves to <em>nothing</em> rather than to the
 * wrong place when we are somewhere else entirely.
 *
 * <h2>One sample per spot, and conditions are only a note</h2>
 *
 * The hour and the phase of the moon move the figures up and down and shift
 * the nodes about a little, but the system behind that is opaque and modelling
 * it would be inventing a theory rather than recording an observation. Worse,
 * it would be expensive in the only currency this job has: the world is very
 * nearly infinite, so a survey that re-samples known water every time the light
 * changes never gets to the water it has not seen. A spot is therefore sampled
 * <b>once</b>, and what it offered is the answer.
 *
 * The conditions at the time are still written down — as information beside the
 * reading, not as part of its key. They cost one field and they are the first
 * thing anyone would want if the figures ever need explaining.
 */
public class FishingLog {
    private static final String FILE = "fishinglog.txt";

    /** One cast's worth of information about one tile. */
    public static final class Sample {
        public final Anchor spot;
        public final String daypart, moon;
        /** Fish name to the final percentage the window showed. */
        public final Map<String, Integer> chances;
        /** Real time, so a stale sample can be told from a fresh one. */
        public final long when;

        public Sample(Anchor spot, String daypart, String moon,
                      Map<String, Integer> chances, long when) {
            this.spot = spot;
            this.daypart = daypart;
            this.moon = moon;
            this.chances = chances;
            this.when = when;
        }

        public int chance(String fish) {
            Integer v = chances.get(fish);
            return (v == null) ? 0 : v;
        }

        /** The same water. */
        public boolean sameSpot(Anchor a) {
            return a != null && spot != null && spot.equals2(a);
        }

        /** The best thing here, for a map marker or a summary. */
        public String top() {
            String name = null;
            int best = -1;
            for (Map.Entry<String, Integer> e : chances.entrySet()) {
                if (e.getValue() > best) { best = e.getValue(); name = e.getKey(); }
            }
            return (name == null) ? null : (name + " " + best + "%");
        }

        public int topChance() {
            int best = 0;
            for (int v : chances.values()) best = Math.max(best, v);
            return best;
        }
    }

    private final List<Sample> samples = new ArrayList<>();
    private boolean loaded = false;

    // ── Recording ────────────────────────────────────────────────────────────

    /**
     * Note what a cast at this tile offered.
     *
     * An <em>empty</em> reading is recorded too, and that is deliberate: "this
     * tile has nothing under these conditions" is exactly as useful as a list
     * of fish, and without it the survey has no way to tell water it has
     * checked from water it has not, so it checks the empty spots forever.
     */
    public synchronized Sample record(GameUI gui, Coord tile, Map<String, Integer> chances) {
        Anchor spot = anchor(gui, tile);
        if (spot == null) return null;
        Map<String, Integer> copy = new LinkedHashMap<>(chances);
        // One sample per spot. A second cast is a re-reading of the same thing,
        // so it replaces rather than accumulates.
        samples.removeIf(s -> s.sameSpot(spot));
        Sample s = new Sample(spot, Almanac.daypart(gui), Almanac.moon(gui), copy,
                              System.currentTimeMillis());
        samples.add(s);
        save(gui);
        return s;
    }

    /** A one-tile mark on the water under a tile. */
    public static Anchor anchor(GameUI gui, Coord tile) {
        if (tile == null) return null;
        return Anchor.of(gui, "spot", tile, tile.add(1, 1));
    }

    // ── Asking ───────────────────────────────────────────────────────────────

    /** Has this tile been cast at? Once is enough — see the class note. */
    public synchronized boolean sampled(GameUI gui, Coord tile) {
        Anchor a = anchor(gui, tile);
        if (a == null) return false;
        for (Sample s : samples) if (s.sameSpot(a)) return true;
        return false;
    }

    /**
     * The best place for a fish, as a tile on this level — or null.
     *
     * Simply the highest figure recorded anywhere, because a spot is sampled
     * once and that reading is what is known about it. The hour and the moon
     * move every figure up and down together; they do not change which water is
     * good water, which is the only question being asked here.
     *
     * Anything that does not resolve on this level is skipped rather than
     * guessed at — {@link Anchor#ul} deliberately answers null for ground it
     * cannot place, and treating that as the origin would send the boat to the
     * corner of the world.
     */
    public synchronized Coord best(GameUI gui, String fish) {
        Coord bestTile = null;
        int bestPct = 0;
        for (Sample s : samples) {
            int pct = s.chance(fish);
            if (pct <= bestPct) continue;
            Coord ul = s.spot.ul(gui);
            if (ul == null) continue;                   // not on this level
            bestPct = pct;
            bestTile = ul;
        }
        return bestTile;
    }

    /** The chance the best known spot offers, for saying out loud. */
    public synchronized int bestChance(GameUI gui, String fish) {
        int top = 0;
        for (Sample s : samples) {
            if (s.spot.ul(gui) == null) continue;
            top = Math.max(top, s.chance(fish));
        }
        return top;
    }

    /** Every fish ever seen anywhere, so the window can offer real names
     *  rather than the whole species list. */
    public synchronized java.util.Set<String> fishSeen() {
        java.util.Set<String> out = new TreeSet<>();
        for (Sample s : samples) out.addAll(s.chances.keySet());
        return out;
    }

    public synchronized int size() { return samples.size(); }

    /** How many samples resolve to somewhere on this level. */
    public synchronized int here(GameUI gui) {
        int n = 0;
        for (Sample s : samples) if (s.spot.ul(gui) != null) n++;
        return n;
    }

    /** A summary for a debug panel. */
    public synchronized String census(GameUI gui, String fish) {
        StringBuilder b = new StringBuilder();
        b.append(samples.size()).append(" spots sampled, ").append(here(gui))
         .append(" on this level");
        if (fish != null && !fish.isEmpty()) {
            Coord t = best(gui, fish);
            b.append("; best ").append(fish).append(": ");
            b.append((t == null) ? "unknown"
                     : (t.x + "," + t.y + " at " + bestChance(gui, fish) + "%"));
        }
        return b.toString();
    }

    /** What a given tile is known to hold, for a debug panel. */
    public synchronized String at(GameUI gui, Coord tile) {
        Anchor a = anchor(gui, tile);
        if (a == null) return "(tile not placeable)";
        StringBuilder b = new StringBuilder();
        for (Sample s : samples) {
            if (!s.sameSpot(a)) continue;
            if (b.length() > 0) b.append(" / ");
            b.append(s.daypart).append(' ').append(s.moon).append(": ")
             .append(s.chances.isEmpty() ? "nothing" : s.chances.toString());
        }
        return (b.length() == 0) ? "never sampled" : b.toString();
    }

    // ── Storage ──────────────────────────────────────────────────────────────

    /**
     * One line per sample:
     * {@code gridId offX offY | daypart | moon | Fish:pct,Fish:pct | epochMs}
     *
     * Pipe-separated because fish and phase names contain spaces, and a format
     * that splits on whitespace would cut "Silver Bream" in half and quietly
     * log a fish that does not exist.
     */
    public synchronized void save(GameUI gui) {
        File f = Anchor.dataFile(FILE);
        try (PrintWriter w = new PrintWriter(f)) {
            w.println("# spot | daypart | moon | fish:pct,... | when");
            for (Sample s : samples) {
                StringBuilder ch = new StringBuilder();
                for (Map.Entry<String, Integer> e : s.chances.entrySet()) {
                    if (ch.length() > 0) ch.append(',');
                    ch.append(e.getKey().replace(',', ' ').replace(':', ' '))
                      .append(':').append(e.getValue());
                }
                w.println(s.spot.store() + " | " + s.daypart + " | " + s.moon
                          + " | " + ch + " | " + s.when);
            }
        } catch (Exception e) {
        }
    }

    public synchronized void load() {
        if (loaded) return;
        loaded = true;
        File f = Anchor.dataFile(FILE);
        if (!f.isFile()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split("\\|", -1);
                if (p.length < 5) continue;
                Anchor spot = Anchor.parse(p[0].trim());
                if (spot == null) continue;
                Map<String, Integer> chances = new LinkedHashMap<>();
                for (String bit : p[3].trim().split(",")) {
                    int c = bit.lastIndexOf(':');
                    if (c <= 0) continue;
                    try {
                        chances.put(bit.substring(0, c).trim(),
                                    Integer.parseInt(bit.substring(c + 1).trim()));
                    } catch (NumberFormatException e) {
                    }
                }
                long when = 0;
                try {
                    when = Long.parseLong(p[4].trim());
                } catch (NumberFormatException e) {
                }
                samples.add(new Sample(spot, p[1].trim(), p[2].trim(), chances, when));
            }
        } catch (Exception e) {
        }
    }

    public synchronized void clear(GameUI gui) {
        samples.clear();
        save(gui);
    }

    // ── The survey lattice ───────────────────────────────────────────────────

    /**
     * Is this tile one of the ones the survey samples?
     *
     * Every tenth tile in both directions, which is the request and also about
     * the right density: fishing nodes are broad enough that a sample speaks
     * for its neighbourhood, and casting on every tile of a nearly infinite
     * world is not a job that finishes.
     *
     * Taken modulo the session coordinate rather than against a remembered
     * origin, and that is exact rather than approximate: grids are aligned to
     * {@link MCache#cmaps}, which is a hundred tiles, so a tile's position
     * within its grid and its session coordinate agree modulo ten. The lattice
     * therefore lands on the same water after a relog, which a lattice measured
     * from wherever the bot happened to start would not.
     */
    public static boolean onLattice(Coord tile, int step) {
        if (tile == null || step <= 1) return true;
        return Math.floorMod(tile.x, step) == 0 && Math.floorMod(tile.y, step) == 0;
    }

    /** The lattice tile nearest a point, for aiming at one. */
    public static Coord snapToLattice(Coord tile, int step) {
        if (tile == null || step <= 1) return tile;
        return new Coord(Math.round((float) tile.x / step) * step,
                         Math.round((float) tile.y / step) * step);
    }
}
