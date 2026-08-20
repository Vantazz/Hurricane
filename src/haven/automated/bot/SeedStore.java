package haven.automated.bot;

import haven.Coord;
import haven.GameUI;
import haven.Loading;
import haven.MCache;

import java.io.*;
import java.util.*;

/**
 * The walls the operator has vouched for, kept across relogs.
 *
 * <h3>Why this is not just a set of tiles</h3>
 *
 * Absolute tile coordinates do not survive a relog or a level transition — the
 * server re-seats the coordinate space and every {@code Coord} in the client
 * moves. The only stable identity is the grid id, so each mark is stored as
 * <b>(grid id, offset inside that grid)</b> and resolved back to a live tile
 * whenever that grid is loaded. Saving raw tiles would have produced marks that
 * looked fine and pointed at the wrong rock, which for this particular bot is
 * the worst possible failure.
 *
 * <h3>Lifetime</h3>
 *
 * One shared store, loaded from disk on first use and written on every change.
 * It therefore survives closing the window, stopping the bot, and quitting the
 * client. The marks are the operator's, not any one bot run's.
 */
public class SeedStore {
    /** Beside botareas.txt and friends, in the game folder. */
    public static final String FILE = "mineseeds.txt";

    /** One mark: a grid and an offset inside it. */
    public static final class Mark {
        public final long grid;
        public final Coord off;

        public Mark(long grid, Coord off) {
            this.grid = grid;
            this.off = off;
        }

        public boolean equals(Object o) {
            if (!(o instanceof Mark)) return false;
            Mark m = (Mark) o;
            return (grid == m.grid) && off.equals(m.off);
        }

        public int hashCode() { return Objects.hash(grid, off); }
        public String toString() { return grid + " " + off.x + " " + off.y; }
    }

    private final Set<Mark> marks = new LinkedHashSet<>();
    private final File file;

    private static SeedStore shared = null;

    /** The one store. Loaded from disk the first time it is asked for. */
    public static synchronized SeedStore get() {
        if (shared == null) shared = new SeedStore(new File(FILE));
        return shared;
    }

    public SeedStore(File file) {
        this.file = file;
        load();
    }

    // ── converting ───────────────────────────────────────────────────────────

    /** The grid-relative form of a live tile, or null if its grid is not loaded. */
    public static Mark markOf(GameUI gui, Coord tile) {
        try {
            MCache.Grid g = gui.ui.sess.glob.map.getgridt(tile);
            if (g == null) return null;
            return new Mark(g.id, tile.sub(g.ul));
        } catch (RuntimeException e) {  // Loading is a RuntimeException
            return null;
        }
    }

    /** Where a mark currently is, or null while its grid is elsewhere. */
    public static Coord tileOf(GameUI gui, Mark m) {
        try {
            for (MCache.Grid g : gui.ui.sess.glob.map.loadedGrids()) {
                if (g.id == m.grid) return g.ul.add(m.off);
            }
        } catch (RuntimeException e) {  // Loading is a RuntimeException
        }
        return null;
    }

    // ── the marks ────────────────────────────────────────────────────────────

    /** Mark a tile clear. Returns false if its grid could not be identified. */
    public synchronized boolean add(GameUI gui, Coord tile) {
        Mark m = markOf(gui, tile);
        if (m == null) return false;
        marks.add(m);
        save();
        return true;
    }

    /** Take a mark back. Returns true if there was one there. */
    public synchronized boolean remove(GameUI gui, Coord tile) {
        Mark m = markOf(gui, tile);
        if (m == null) return false;
        boolean had = marks.remove(m);
        if (had) save();
        return had;
    }

    public synchronized boolean marked(GameUI gui, Coord tile) {
        Mark m = markOf(gui, tile);
        return (m != null) && marks.contains(m);
    }

    public synchronized void clear() {
        marks.clear();
        save();
    }

    public synchronized int size() { return marks.size(); }

    /** Every mark whose grid is loaded right now, as live tiles. */
    public synchronized Set<Coord> here(GameUI gui) {
        Set<Coord> ret = new HashSet<>();
        for (Mark m : marks) {
            Coord tc = tileOf(gui, m);
            if (tc != null) ret.add(tc);
        }
        return ret;
    }

    // ── disk ─────────────────────────────────────────────────────────────────

    private void load() {
        if (!file.exists()) return;
        try (BufferedReader r = new BufferedReader(new FileReader(file))) {
            String line;
            while ((line = r.readLine()) != null) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split("\\s+");
                if (p.length != 3) continue;
                try {
                    marks.add(new Mark(Long.parseLong(p[0]),
                                       new Coord(Integer.parseInt(p[1]), Integer.parseInt(p[2]))));
                } catch (NumberFormatException ignored) {}
            }
        } catch (IOException e) {
            System.err.println("mine seeds: could not read " + file + ": " + e);
        }
    }

    private void save() {
        try (PrintWriter w = new PrintWriter(new FileWriter(file))) {
            w.println("# Walls marked clear for the mining bot.");
            w.println("# gridId offsetX offsetY -- grid-relative so they survive a relog.");
            for (Mark m : marks) w.println(m);
        } catch (IOException e) {
            System.err.println("mine seeds: could not write " + file + ": " + e);
        }
    }
}
