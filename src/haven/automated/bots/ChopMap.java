package haven.automated.bots;

import haven.Area;
import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Utils;
import haven.automated.world.Anchor;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Base64;

/**
 * What is left of a patch of woodland to cut.
 *
 * <h2>Why not blocks</h2>
 *
 * Dividing the ground into squares and clearing them one at a time makes the
 * job answerable but makes it slow, and slow in an insulting way: the character
 * walks to the middle of a square of open grass to establish that a square of
 * open grass has no trees in it. It could see that from where it stood.
 *
 * Seeing is the whole point. The client knows, for every tile whose grid is
 * loaded, whether anything is standing on it — so ground can be struck off the
 * job the moment it comes into view, without going anywhere near it. What is
 * left is exactly the ground that still has trees on it, plus the ground nobody
 * has looked at yet, and those are the only two things worth walking towards.
 *
 * The remainder stops being a rectangle almost immediately, which does not
 * matter to anything: nothing here needs the job to be a shape, only a set of
 * tiles that shrinks.
 *
 * <h2>What a cleared tile means</h2>
 *
 * Seen, and nothing on it. That is a lasting fact — trees do not appear in an
 * afternoon — so it is remembered across sessions and the job resumes rather
 * than restarting. A tile with a tree on it stays in the job until the tree is
 * gone AND the tile has been looked at again, so felling something never
 * silently drops the ground it stood on.
 */
public class ChopMap {
    /** Trees, logs and stumps all live under this prefix. */
    static final String TREE_PREFIX = "gfx/terobjs/trees/";
    static final String OLD_TRUNK = "gfx/terobjs/trees/oldtrunk";
    /**
     * A tree stands on its own tile and no other.
     *
     * Keeping a ring around each trunk sounded harmless and is a trap: a tree
     * standing just OUTSIDE the marked ground then holds the tiles inside it
     * live for ever — the job can never be finished, because finishing it
     * depends on felling something that was never part of it. Mark an area up to
     * the edge of a wood and it is permanently unclearable.
     *
     * A tile with a tree on it is work. Its neighbours are their own business.
     */
    private static final int TRUNK_TILES = 0;
    /** How far from the character object data can be trusted, in tiles.
     *  Comfortably inside the range gobs are sent over. */
    private static final int SIGHT_TILES = 40;

    public final Anchor area;
    private final long[] cleared;
    private final int w, h;
    private int done = 0;
    private String written = null;

    public ChopMap(Anchor area) {
        this.area = area;
        this.w = Math.max(1, area.size.x);
        this.h = Math.max(1, area.size.y);
        this.cleared = new long[((w * h) + 63) / 64];
        load();
        loadLogs();
    }

    public int size() { return w * h; }

    public int cleared() { return done; }

    public boolean finished() { return done >= (w * h); }

    private boolean get(int i) { return (cleared[i >> 6] & (1L << (i & 63))) != 0; }

    private void set(int i) {
        if (get(i)) return;
        cleared[i >> 6] |= 1L << (i & 63);
        done++;
    }

    /**
     * Put a tile back into the job.
     *
     * Clearing was treated as one-way, on the reasoning that trees do not
     * appear in an afternoon. They do not — but knowledge of them does: terrain
     * arrives before the objects standing on it, so ground can be looked at,
     * honestly found bare, and struck off minutes before the tree on it is sent.
     * Without a way back, that tile is finished for good while a tree stands on
     * it, which is a tree highlighted purple on ground the map calls done.
     *
     * The same gap swallows felled timber: a log dropped on already-cleared
     * ground inside the marked rectangle is claimed by the job and still sits on
     * a tile nobody will ever visit.
     */
    private void unset(int i) {
        if (!get(i)) return;
        cleared[i >> 6] &= ~(1L << (i & 63));
        done--;
    }

    /**
     * Is this absolute tile still part of the job?
     *
     * The marked rectangle is where the job STARTED, not what it is. A tree
     * falls outward and its timber lands beyond the line somebody drew; that
     * timber is plainly still the job, and reaching for it with a margin only
     * moves the line somewhere equally arbitrary — wide enough and it swallows
     * the delivery pile, narrow enough and it abandons a log.
     *
     * So the ground follows the world: anything with a tree or a log on it is
     * in, wherever it is, and anything looked at and found bare is out. What is
     * drawn is then exactly what is left to do.
     */
    public boolean live(GameUI gui, Coord tc) {
        Coord ul = area.ul(gui);
        if (ul == null) return false;
        Coord rel = tc.sub(ul);
        if (extra.contains(rel)) return true;
        if (rel.x < 0 || rel.y < 0 || rel.x >= w || rel.y >= h) return false;
        return !get((rel.y * w) + rel.x);
    }

    /**
     * Strike off everything currently in view that has no tree on it.
     *
     * Only over loaded ground, because "nothing is standing there" is a claim
     * about somewhere you can see. Over a thousand tiles square that is a few
     * grids at a time, and every pass leaves the job smaller.
     *
     * @return how many tiles were newly struck off.
     */
    public int observe(GameUI gui) {
        Coord ul = area.ul(gui);
        if (ul == null || gui.map == null || gui.map.glob == null) return 0;
        MCache map = gui.map.glob.map;

        // Where the trunks are, so their ground stays in the job.
        java.util.Set<Coord> keep = new java.util.HashSet<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            String rn;
            try {
                Resource res = g.getres();
                if (res == null || res.name == null) continue;
                rn = res.name;
            } catch (Loading l) {
                continue;
            }
            if (g.id == inHand || onOurShoulder(gui, g)) continue;
            // Logs keep their ground in the job too.
            //
            // A felled tree leaves timber where it stood, and ground with a log
            // on it is not finished ground — striking it off means the sweep can
            // declare a wood clear while its logs are still lying in it, and
            // whatever is left over from a full cart is simply abandoned.
            if (!isTree(rn) && !isLog(rn)) continue;
            Coord tc = g.rc.floor(MCache.tilesz);
            for (int dy = -TRUNK_TILES; dy <= TRUNK_TILES; dy++)
                for (int dx = -TRUNK_TILES; dx <= TRUNK_TILES; dx++)
                    keep.add(tc.add(dx, dy));
        }

        // Only what we can actually see.
        //
        // A loaded GRID is not a seen tile. Terrain arrives well before the
        // objects standing on it and reaches much further out, so "this grid is
        // loaded and I can see no tree there" is a statement about somewhere the
        // trees have simply not been sent yet. Believing it clears the whole
        // area in one pass, the moment the job starts, and — because being
        // cleared is meant to be a lasting fact — writes that to disk and calls
        // the wood finished for good.
        //
        // Objects stream in around the character, so the ground we can honestly
        // speak about is the ground near the character. Everything further off
        // stays in the job until we have been near it, which is what walking the
        // area is FOR.
        Gob me = gui.map.player();
        if (me == null) return 0;
        Coord at = me.rc.floor(MCache.tilesz);
        // Where logs are, and where they no longer are.
        //
        // Both halves matter: writing them down and never striking them out
        // leaves the job chasing timber somebody has already carried away.
        java.util.Set<Coord> seen = new java.util.HashSet<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            String rn;
            try {
                Resource res = g.getres();
                if (res == null || res.name == null) continue;
                rn = res.name;
            } catch (Loading l) {
                continue;
            }
            if (g.id == inHand || !isLog(rn)) continue;
            if (onOurShoulder(gui, g)) continue;
            seen.add(g.rc.floor(MCache.tilesz));
        }

        int before = done;
        Area job = Area.sized(ul, new Coord(w, h));
        Area sight = Area.sized(at.sub(SIGHT_TILES, SIGHT_TILES),
                                new Coord((SIGHT_TILES * 2) + 1, (SIGHT_TILES * 2) + 1));
        for (MCache.Grid g : map.loadedGrids()) {
            Area gd = Area.sized(g.ul, MCache.cmaps);
            Area ol = gd.overlap(job);
            if (ol == null) continue;
            ol = ol.overlap(sight);
            if (ol == null) continue;
            for (Coord tc : ol) {
                Coord rel = tc.sub(ul);
                int i = (rel.y * w) + rel.x;
                // The delivery ground is never work, whatever is standing on it.
                //
                // This test lived only in claim(), which covers timber thrown
                // there by a felling and nothing else — and the sweep below is
                // the other half. A log is a log to `keep`, so every log the job
                // had just carefully stacked put its own tile straight back into
                // the job: painted green as outstanding work, written onto the
                // list of logs to go and fetch, and offered to nearestLive as
                // somewhere to walk. The bot delivers a load and is then sent
                // back to collect it.
                //
                // It also cannot settle. Ground is only struck off by being
                // looked at and found bare, and the delivery pile is never bare
                // — so the wood can never be finished while the pile stands, and
                // the state is written to disk, which is why it survives a
                // restart.
                //
                // Struck off rather than merely skipped, so a ledger already
                // poisoned by earlier runs is repaired the first time the sweep
                // passes over it.
                if (excluded(gui, tc)) {
                    logs.remove(rel);
                    set(i);
                    continue;
                }
                if (seen.contains(tc)) logs.add(rel);
                else logs.remove(rel);          // looked at, and nothing there
                // Something on it: back into the job, whatever was thought
                // before. Nothing on it: out of the job.
                if (keep.contains(tc)) unset(i);
                else set(i);
            }
        }
        // Ground the job has taken on leaves it again once it is bare.
        //
        // Only leaves. Ground is not taken on by observation — a log lying in
        // somebody's yard two hundred tiles away is not this job's business
        // merely for being visible, and the delivery pile is emphatically not.
        // Ground joins when a tree WE fell drops timber onto it, which is the
        // only case where the marked rectangle is wrong about its own work.
        for (java.util.Iterator<Coord> it = extra.iterator(); it.hasNext(); ) {
            Coord abs = it.next().add(ul);
            // Excluded ground goes whether or not we can see it.
            //
            // The sight rule below is about the WORLD — whether anything is
            // standing there is a claim you have to be near to make. Whether a
            // tile is inside the delivery mark is a fact about the marks, known
            // from anywhere, and a tile that got in here before the exclusion
            // was applied would otherwise only be released by standing next to
            // it and finding it bare. It never is bare: the pile is on it.
            if (excluded(gui, abs)) { it.remove(); continue; }
            if (!sight.contains(abs)) continue;         // cannot speak about it
            if (!keep.contains(abs)) it.remove();
        }

        // Written when something actually changed, not every time we look.
        //
        // Saving unconditionally turned a sweep that runs twice a second into a
        // file written twice a second, for a set of facts that mostly does not
        // move. Cheap to get right: compare what is recorded against what was
        // recorded, and only touch the disk when they differ.
        String now = logs.toString() + extra.toString();
        if (done != before || !now.equals(written)) {
            written = now;
            save();
        }
        return done - before;
    }

    /**
     * Where logs have been seen, remembered until they are seen gone.
     *
     * Knowing a tile is unfinished is not the same as knowing what is on it. A
     * log left behind — the odd one out of a pair when the cart filled up —
     * stops existing the moment its grid unloads, and from then on the only way
     * back to it is the bot happening to walk past. Over a wood that is worked
     * outwards, it never does: the job moves away from that ground and the log
     * sits there for good.
     *
     * So a log seen is a log written down, at a position anchored the same way
     * the area is, and struck out only when the place it was is looked at and
     * found empty. Then it can be fetched deliberately rather than stumbled
     * upon.
     */
    private final java.util.Set<Coord> logs = new java.util.LinkedHashSet<>();
    /** Ground outside the marked rectangle that has work standing on it. */
    private final java.util.Set<Coord> extra = new java.util.LinkedHashSet<>();
    /** Ground that is never work, however much timber is stacked on it. */
    private Anchor exclude = null;

    public ChopMap exclude(Anchor a) { this.exclude = a; return this; }

    /**
     * Is this the log we are carrying, judged by where it is rather than by
     * which one it is?
     *
     * Identity is the better test and is not always available — the object of a
     * log just lifted takes a moment to arrive, and until then nothing knows
     * what is in our hands. Position always is: a carried log sits AT the
     * character, and nothing lying on the ground can, because the character is
     * standing there.
     *
     * Without this the job marks whatever ground it walks a log across and
     * unmarks it a step later, which is the green square that follows the
     * character about.
     */
    private static boolean onOurShoulder(GameUI gui, Gob g) {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            if (me == null || !me.getPoses().contains("banzai")) return false;
            return g.rc.dist(me.rc) < MCache.tilesz.x;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * A log in somebody's hands is not a log on the ground.
     *
     * Everything here reasons about what is standing on a tile, and a carried
     * load is standing on nothing — it is being carried across it. Counted as
     * work it marks whatever ground the character happens to be crossing,
     * unmarks it again a step later, and follows them about the delivery area
     * putting the job back onto ground that was finished. It also makes the
     * carried log a thing to go and fetch, which is a walk to one's own feet.
     */
    private volatile long inHand = 0;

    public void inHand(long gobId) { this.inHand = gobId; }

    /** Remembered logs, nearest first, in world coordinates. */
    public Coord2d nearestLog(GameUI gui, Coord2d from) {
        Coord ul = area.ul(gui);
        if (ul == null || from == null || logs.isEmpty()) return null;
        Coord me = from.floor(MCache.tilesz);
        Coord best = null;
        long bestD = Long.MAX_VALUE;
        for (Coord c : logs) {
            int tx = ul.x + c.x, ty = ul.y + c.y;
            long dx = tx - me.x, dy = ty - me.y;
            long d = (dx * dx) + (dy * dy);
            if (d < bestD) { bestD = d; best = new Coord(tx, ty); }
        }
        if (best == null) return null;
        return new Coord2d((best.x + 0.5) * MCache.tilesz.x,
                           (best.y + 0.5) * MCache.tilesz.y);
    }

    public int logsLeft() { return logs.size(); }

    /**
     * Take on the ground a felling has just put timber on.
     *
     * A tree stands inside the marked ground; where its trunk lands is decided
     * by the tree. So the one case where the rectangle is wrong about its own
     * work is the moment after a chop, and this is that moment: the logs that
     * have just appeared are ours, wherever they fell, and their ground is added
     * until they are carried off it.
     *
     * The tree's own tile is not treated specially — it becomes bare like any
     * other and is struck off by the ordinary sweep.
     */
    public void claim(GameUI gui, Coord2d at) {
        Coord ul = area.ul(gui);
        if (ul == null || at == null) return;
        Coord abs = at.floor(MCache.tilesz);
        if (excluded(gui, abs)) return;
        Area job = Area.sized(ul, new Coord(w, h));
        Coord rel = abs.sub(ul);
        if (job.contains(abs)) unset((rel.y * w) + rel.x);   // live again
        else extra.add(rel);
        logs.add(rel);
        save();
    }

    /** Strike one off by hand, for ground that turns out to be unreachable. */
    public void forget(GameUI gui, Coord2d at) {
        Coord ul = area.ul(gui);
        if (ul == null || at == null) return;
        logs.remove(at.floor(MCache.tilesz).sub(ul));
        saveLogs();
    }

    /**
     * The nearest tile still in the job, or null if there are none.
     *
     * Somewhere to walk when nothing is visible to work on — and it is always
     * ground nobody has looked at, because anything looked at and empty is no
     * longer in the job.
     */
    public Coord2d nearestLive(GameUI gui, Coord2d from) {
        Coord ul = area.ul(gui);
        if (ul == null || from == null) return null;
        Coord me = from.floor(MCache.tilesz);
        Coord best = null;
        long bestD = Long.MAX_VALUE;
        for (Coord rel : extra) {
            int tx = ul.x + rel.x, ty = ul.y + rel.y;
            long dx = tx - me.x, dy = ty - me.y;
            long d = (dx * dx) + (dy * dy);
            if (d < bestD) { bestD = d; best = new Coord(tx, ty); }
        }
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                if (get((y * w) + x)) continue;
                int tx = ul.x + x, ty = ul.y + y;
                long dx = tx - me.x, dy = ty - me.y;
                long d = (dx * dx) + (dy * dy);
                if (d < bestD) { bestD = d; best = new Coord(tx, ty); }
            }
        }
        if (best == null) return null;
        return new Coord2d((best.x + 0.5) * MCache.tilesz.x,
                           (best.y + 0.5) * MCache.tilesz.y);
    }

    /** Paint the remaining job, whatever shape it has ended up. */
    public MCache.LocalOverlay overlay(GameUI gui, MCache.OverlayInfo info) {
        final ChopMap self = this;
        return new MCache.LocalOverlay() {
            public MCache.OverlayInfo id() { return info; }

            public void fill(Area a, boolean[] buf) {
                Coord ul = self.area.ul(gui);
                if (ul == null) return;
                for (Coord lc : a) {
                    if (self.live(gui, lc)) buf[a.ri(lc)] = true;
                }
            }
        };
    }

    /**
     * Strike off the ground around a point we could not get to.
     *
     * Not the single tile: whatever stopped us reaching it stops us reaching its
     * neighbours too, and striking one at a time means walking at a wall once
     * per tile behind it.
     */
    public void strike(GameUI gui, Coord2d at) {
        Coord ul = area.ul(gui);
        if (ul == null || at == null) return;
        Coord tc = at.floor(MCache.tilesz);
        for (int dy = -STRIKE_TILES; dy <= STRIKE_TILES; dy++) {
            for (int dx = -STRIKE_TILES; dx <= STRIKE_TILES; dx++) {
                int x = (tc.x + dx) - ul.x, y = (tc.y + dy) - ul.y;
                if (x < 0 || y < 0 || x >= w || y >= h) continue;
                set((y * w) + x);
            }
        }
        save();
    }

    private static final int STRIKE_TILES = 6;

    public static boolean isTree(String rn) {
        return rn.startsWith(TREE_PREFIX)
            && !rn.endsWith("log") && !rn.endsWith("stump") && !rn.equals(OLD_TRUNK);
    }

    public static boolean isLog(String rn) {
        return rn.startsWith(TREE_PREFIX) && rn.endsWith("log");
    }

    // ── Remembering it ───────────────────────────────────────────────────────

    /** Named for the ground, so re-marking starts over and a different patch
     *  does not inherit this one's progress. */
    private String key() {
        return area.gridId + "_" + area.off.x + "_" + area.off.y
            + "_" + area.size.x + "x" + area.size.y;
    }

    private File file() {
        return Anchor.dataFile("treechopper-" + key() + ".seen");
    }

    private File logFile() {
        return Anchor.dataFile("treechopper-" + key() + ".logs");
    }

    private boolean excluded(GameUI gui, Coord abs) {
        return exclude != null && exclude.contains(gui, abs, EXCLUDE_MARGIN);
    }

    /** A little beyond the delivery ground, so a log stacked at its edge does
     *  not drag the job back onto the pile. */
    private static final int EXCLUDE_MARGIN = 3;

    private void saveLogs() {
        try (java.io.PrintWriter w = new java.io.PrintWriter(logFile())) {
            for (Coord c : logs) w.println("l " + c.x + " " + c.y);
            for (Coord c : extra) w.println("x " + c.x + " " + c.y);
        } catch (Exception ignored) {
        }
    }

    private void loadLogs() {
        File f = logFile();
        if (!f.isFile()) return;
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                 new java.io.FileReader(f))) {
            String line;
            while ((line = r.readLine()) != null) {
                String[] p = line.trim().split("\s+");
                if (p.length < 3) continue;
                Coord c = new Coord(Integer.parseInt(p[1]), Integer.parseInt(p[2]));
                if ("l".equals(p[0])) logs.add(c);
                else extra.add(c);
            }
        } catch (Exception ignored) {
        }
    }

    public void save() {
        saveLogs();
        try (FileOutputStream o = new FileOutputStream(file())) {
            byte[] raw = new byte[cleared.length * 8];
            for (int i = 0; i < cleared.length; i++)
                for (int b = 0; b < 8; b++)
                    raw[(i * 8) + b] = (byte) (cleared[i] >>> (b * 8));
            o.write(Base64.getEncoder().encode(raw));
        } catch (Exception ignored) {
        }
    }

    private void load() {
        File f = file();
        if (!f.isFile()) return;
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] enc = new byte[(int) f.length()];
            int n = in.read(enc);
            if (n <= 0) return;
            byte[] raw = Base64.getDecoder().decode(new String(enc, 0, n).trim());
            for (int i = 0; i < cleared.length && ((i * 8) + 7) < raw.length; i++) {
                long v = 0;
                for (int b = 7; b >= 0; b--)
                    v = (v << 8) | (raw[(i * 8) + b] & 0xffL);
                cleared[i] = v;
            }
            done = 0;
            for (int i = 0; i < w * h; i++) if (get(i)) done++;
        } catch (Exception ignored) {
        }
    }

    /** Forget everything seen and start the sweep over. */
    public void reset() {
        java.util.Arrays.fill(cleared, 0L);
        logs.clear();
        extra.clear();
        done = 0;
        File f = file();
        if (f.isFile()) f.delete();
    }
}
