package haven.automated.bot;

import haven.Coord;
import haven.GameUI;
import haven.MCache;

import java.io.*;
import java.util.*;

/**
 * Everything the miner has learned about a cave, kept across stops and relogs.
 *
 * <h3>Why the whole board and not just the marks</h3>
 *
 * Most of what the bot knows can be worked out again from scratch: which tiles
 * are floor, which walls a support is holding up. Three things cannot, because
 * they came from an observation that will not happen twice:
 *
 * <ul>
 *   <li><b>zero</b> — a wall cleared because a tile opened and no dust came.
 *       That absence was visible for a few seconds, once.</li>
 *   <li><b>dust</b> — a reading and its number. Dust despawns on a client-side
 *       timer, so a number seen an hour ago is gone from the world but is still
 *       true about the rock.</li>
 *   <li><b>bomb</b> — a wall deduction has condemned. Re-derivable from the dust
 *       readings, but cheap to keep and the safe thing to remember.</li>
 * </ul>
 *
 * Plus <b>mark</b>, the walls the operator vouched for.
 *
 * Without these, stopping the bot to go and drink threw away the entire
 * session: it would come back knowing nothing but the marks and have no safe
 * move. Knowledge about a cave is worth more than any one bot run and belongs
 * outside it.
 *
 * <h3>Grid-relative, always</h3>
 *
 * Absolute tile coordinates do not survive a relog — the server re-seats the
 * coordinate space and every {@code Coord} moves. Each fact is stored against
 * <b>(grid id, offset in that grid)</b> and resolved back when that grid is
 * loaded. Saving raw tiles would produce a board that looked right and pointed
 * at the wrong rock, which for this bot is the worst failure there is.
 */
public class CaveMemory {
    /** Beside botareas.txt and friends, in the game folder. */
    public static final String FILE = "minememory.txt";

    /**
     * Bumped whenever a stored kind changes meaning. On a mismatch every
     * learned fact is dropped and only the operator's marks are kept.
     *
     * Version 2 moved the zero record from the eight tiles it cleared onto the
     * tile that opened. Same word, opposite meaning -- so read back under the
     * new rule, each old record cleared its own eight neighbours and the safe
     * area bloomed one tile outward in every direction on restart. A stored
     * meaning cannot change without a version, and the migration for learned
     * data is simply to forget it.
     */
    public static final int VERSION = 2;

    public static final String MARK = "mark";
    /** A tile that OPENED with no dust. Clears its eight neighbours, and stays checkable. */
    public static final String ZERO = "opened";
    public static final String BOMB = "bomb";
    public static final String DUST = "dust";

    /** One fact: a kind, a grid, an offset in it, and a number where one applies. */
    public static final class Fact {
        public final String kind;
        public final long grid;
        public final Coord off;
        public final int value;

        public Fact(String kind, long grid, Coord off, int value) {
            this.kind = kind; this.grid = grid; this.off = off; this.value = value;
        }

        /** Identity ignores the value, so a re-read of the same dust replaces it. */
        public boolean equals(Object o) {
            if (!(o instanceof Fact)) return false;
            Fact f = (Fact) o;
            return kind.equals(f.kind) && (grid == f.grid) && off.equals(f.off);
        }

        public int hashCode() { return Objects.hash(kind, grid, off); }
        public String toString() { return kind + " " + grid + " " + off.x + " " + off.y + " " + value; }
    }

    private final Map<Fact, Fact> facts = new LinkedHashMap<>();
    private final File file;
    private boolean dirty = false;

    private static CaveMemory shared = null;

    public static synchronized CaveMemory get() {
        if (shared == null) shared = new CaveMemory(new File(FILE));
        return shared;
    }

    public CaveMemory(File file) {
        this.file = file;
        load();
    }

    // ── converting ───────────────────────────────────────────────────────────

    /** The grid and offset a live tile sits at, or null if its grid is not loaded. */
    public static long[] gridOf(GameUI gui, Coord tile) {
        try {
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(tile);
            if (g == null) return null;
            Coord off = tile.sub(g.ul);
            return new long[]{g.id, off.x, off.y};
        } catch (RuntimeException e) {   // Loading is a RuntimeException
            return null;
        }
    }

    public static Coord tileOf(GameUI gui, Fact f) {
        try {
            for (MCache.Grid g : gui.ui.sess.glob.map.loadedGrids()) {
                if (g.id == f.grid) return g.ul.add(f.off);
            }
        } catch (RuntimeException e) {
        }
        return null;
    }

    // ── remembering ──────────────────────────────────────────────────────────

    public synchronized boolean put(GameUI gui, String kind, Coord tile, int value) {
        long[] g = gridOf(gui, tile);
        if (g == null) return false;
        Fact f = new Fact(kind, g[0], new Coord((int) g[1], (int) g[2]), value);
        Fact old = facts.put(f, f);
        if ((old == null) || (old.value != value)) dirty = true;
        return true;
    }

    public boolean put(GameUI gui, String kind, Coord tile) { return put(gui, kind, tile, 0); }

    public synchronized boolean forget(GameUI gui, String kind, Coord tile) {
        long[] g = gridOf(gui, tile);
        if (g == null) return false;
        boolean had = facts.remove(new Fact(kind, g[0], new Coord((int) g[1], (int) g[2]), 0)) != null;
        if (had) dirty = true;
        return had;
    }

    public synchronized boolean has(GameUI gui, String kind, Coord tile) {
        long[] g = gridOf(gui, tile);
        if (g == null) return false;
        return facts.containsKey(new Fact(kind, g[0], new Coord((int) g[1], (int) g[2]), 0));
    }

    /** Every fact of one kind whose grid is loaded, as live tiles to values. */
    public synchronized Map<Coord, Integer> here(GameUI gui, String kind) {
        Map<Coord, Integer> ret = new HashMap<>();
        for (Fact f : facts.keySet()) {
            if (!f.kind.equals(kind)) continue;
            Coord tc = tileOf(gui, f);
            if (tc != null) ret.put(tc, facts.get(f).value);
        }
        return ret;
    }

    public synchronized int count(String kind) {
        int n = 0;
        for (Fact f : facts.keySet()) if (f.kind.equals(kind)) n++;
        return n;
    }

    /** Drop one kind. Marks and learned state are forgotten separately on purpose. */
    public synchronized void clear(String kind) {
        facts.keySet().removeIf(f -> f.kind.equals(kind));
        dirty = true;
        save();
    }

    /** Everything the bot worked out, keeping what the operator marked. */
    public synchronized void clearLearned() {
        facts.keySet().removeIf(f -> !f.kind.equals(MARK));
        dirty = true;
        save();
    }

    /** Write if anything changed. Called once per pass rather than per fact. */
    public synchronized void flush() {
        if (dirty) save();
    }

    // ── disk ─────────────────────────────────────────────────────────────────

    private void load() {
        if (!file.exists()) return;
        int ver = 1;   // files written before versioning
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.startsWith("# v")) {
                    try { ver = Integer.parseInt(line.substring(3).trim()); } catch (NumberFormatException ignored) {}
                    continue;
                }
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split("\\s+");
                if (p.length < 4) continue;
                try {
                    Fact f = new Fact(p[0], Long.parseLong(p[1]),
                                      new Coord(Integer.parseInt(p[2]), Integer.parseInt(p[3])),
                                      (p.length > 4) ? Integer.parseInt(p[4]) : 0);
                    facts.put(f, f);
                } catch (NumberFormatException ignored) {}
            }
        } catch (IOException e) {
            System.err.println("cave memory: could not read " + file + ": " + e);
        }
        if (ver != VERSION) {
            int before = facts.size();
            facts.keySet().removeIf(f -> !f.kind.equals(MARK));
            System.out.println("cave memory: file is v" + ver + ", this is v" + VERSION
                + " -- dropped " + (before - facts.size())
                + " learned fact(s), kept " + facts.size() + " mark(s)");
            dirty = true;
            save();
        }
    }

    private void save() {
        try (PrintWriter w = new PrintWriter(new FileWriter(file))) {
            w.println("# v" + VERSION);
            w.println("# What the mining bot has learned. Survives stopping it and relogging.");
            w.println("# kind gridId offX offY value");
            w.println("#   mark = you vouched for it   zero = opened with no dust");
            w.println("#   bomb = deduction condemned it   dust = a reading, value is the number");
            for (Fact f : facts.keySet()) w.println(facts.get(f));
            dirty = false;
        } catch (IOException e) {
            System.err.println("cave memory: could not write " + file + ": " + e);
        }
    }
}
