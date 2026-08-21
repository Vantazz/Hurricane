package haven.automated.bot;

import haven.*;
import haven.automated.AUtils;
import haven.res.gfx.fx.cavewarn.Cavein;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static haven.MCache.tilesz;

/**
 * What is safe to mine, and how to know it.
 *
 * Kept apart from the job that uses it so that the rules about not dying are
 * not interleaved with the rules about where to walk next. Only the tunneller
 * needs this today -- digging a cellar is not dangerous -- so this is a
 * structural split rather than shared code looking for a second caller.
 *
 * <h3>The model</h3>
 *
 * It is minesweeper, played for real stakes. A wall either is a bomb or is
 * not. Open a clear wall next to bombs and it drops dust carrying the count of
 * bombs among its eight neighbours; open a clear wall with none beside it and
 * no dust appears at all. Open a bomb and the roof comes down on the
 * character.
 *
 * There is therefore no such thing as a cautious guess. A wall is mined only
 * once it is <i>proven</i> clear, by one of four readings:
 *
 * <ol>
 *   <li><b>You marked it.</b> A tile the operator vouched for. The board has to
 *       be opened somewhere and everything else here is downstream of a tile
 *       that was already opened safely.</li>
 *   <li><b>Supported.</b> Inside the radius of a ladder, mine support, column
 *       or mine beam. Structural, and independent of any observation.</li>
 *   <li><b>Cleared by a zero.</b> A tile was opened and <i>no</i> dust
 *       appeared, so none of its eight neighbours is a bomb.</li>
 *   <li><b>Deduced.</b> Ordinary minesweeper reasoning over the dust numbers.</li>
 * </ol>
 *
 * Anything not on that list is UNKNOWN, and UNKNOWN is never dug.
 *
 * <h3>Why the old bot caused cave-ins</h3>
 *
 * Reading (2) is sound but it was <i>observed</i> three ways that all fail
 * silently, and every failure marks up to eight tiles permanently safe:
 *
 * <ul>
 *   <li>It polled for 300&nbsp;ms. The dust arrives from the server, so on any
 *       slow round trip the poll simply ends first — and the framework's first
 *       rule is that a fixed wait cannot tell "it did not happen" from "not
 *       yet".</li>
 *   <li>It looked for {@code ol.spr instanceof Cavein}. An overlay's sprite is
 *       built lazily from its {@link Sprite.Mill}, so a dust overlay that has
 *       arrived but not yet ticked has a null {@code spr} and reads as no
 *       dust at all.</li>
 *   <li>It judged absence without first confirming the mining had actually
 *       landed, so a mine that failed outright counted as a clean sweep.</li>
 * </ul>
 *
 * All three are fixed here: dust is recognised by the overlay's
 * <i>resource</i> and its number decoded straight from the overlay's sdt, so
 * neither answer waits on a sprite; and {@link #sweep} refuses to conclude
 * anything unless the tile really did open and the dust window really did
 * elapse.
 */
public class Mining {
    /** The dust resource, from Cavein's own {@code @FromResource} annotation. */
    public static final String DUST = "gfx/fx/cavewarn";
    /** Cavein decodes its number as {@code round(sdt.uint8() / 30)}. */
    public static final double DUST_PER_MINE = 30.0;

    /** Support radii, in world units. Public so a wrong one is one edit, not a debugging session. */
    public static final Map<String, Double> SUPPORTS = new LinkedHashMap<String, Double>() {{
        put("gfx/terobjs/ladder", 100.0);
        put("gfx/terobjs/minesupport", 100.0);
        put("gfx/terobjs/column", 125.0);
        put("gfx/terobjs/minebeam", 150.0);
    }};

    /** Mining beside a loose rock wakes what is inside it. Tiles kept clear around one. */
    public int looseRockSkirt = 3;
    public String looseRockRes = "gfx/terobjs/looserock";

    /**
     * How long to keep watching for dust after a tile opens, in ms.
     *
     * This is the number the old bot had at 300. It is not a cosmetic delay:
     * everything the "no dust means all clear" reading concludes rests on
     * having waited long enough to be sure, so it is generous on purpose.
     */
    public int dustWindowMs = 750;

    /* There is deliberately no switch for how much inference to trust.
     *
     * A cave-in kills or maims a character, so "quicker, but it gets you
     * killed sometimes" is not a trade worth offering. What is left is the
     * safest model that still digs at all.
     *
     * Note which of the three readings is actually the weak one. Deduction
     * works from a dust number that is there and correct -- positive evidence.
     * The zero rule works from dust being *absent*, which is the reading that
     * failed and cost a character. Gating the second while trusting the first
     * by default, as this did at first, had it backwards. */

    // ── tile states ──────────────────────────────────────────────────────────
    public static final int UNKNOWN = 0;   // wall, danger unknown
    public static final int OPEN = 1;      // walkable cave floor
    public static final int SAFE = 2;      // wall proven safe to mine
    public static final int MINE = 3;      // wall proven dangerous

    private final GameUI gui;
    /** ConcurrentHashMap: the render thread reads this for the overlay. */
    public final Map<Coord, Integer> state = new ConcurrentHashMap<>();
    /** Why a tile is SAFE, for the debug panel. */
    public final Map<Coord, String> because = new ConcurrentHashMap<>();

    /**
     * Walls the operator has vouched for by hand.
     *
     * The board has to be opened somewhere. Every other reading here is
     * downstream of a tile that was already safely opened, so with nothing
     * marked and no support in range there is no first move that is not a
     * coin flip — and a coin flip is a dead character. These are that first
     * move, and they are the one input the bot will not second-guess.
     */
    public final Set<Coord> seeds = ConcurrentHashMap.newKeySet();

    /** Everything learned, grid-relative, on disk, across stops and relogs. */
    public CaveMemory memory = CaveMemory.get();

    public void seed(Coord tc) {
        seeds.add(tc);
        if(memory != null) { memory.put(gui, CaveMemory.MARK, tc); memory.flush(); }
    }

    public void unseed(Coord tc) {
        seeds.remove(tc);
        if(memory != null) { memory.forget(gui, CaveMemory.MARK, tc); memory.flush(); }
    }

    public Mining(GameUI gui) {
        this.gui = gui;
    }

    public int at(Coord tc) {
        Integer s = state.get(tc);
        return (s == null) ? UNKNOWN : s;
    }

    /** Keep a fact that cannot be worked out again later. */
    private void remember(String kind, Coord tc, int value) {
        if(memory != null) memory.put(gui, kind, tc, value);
    }

    private void set(Coord tc, int s, String why) {
        state.put(tc, s);
        if (s == SAFE) because.put(tc, why); else because.remove(tc);
    }

    /** Drop everything learned. Marked seeds are the operator's, not ours, and survive. */
    public void forget() {
        state.clear();
        because.clear();
        dust.clear();
    }

    // ── reading dust ─────────────────────────────────────────────────────────

    /**
     * The number a dust overlay would show, from its resource name and sdt
     * alone. Split out so the arithmetic the whole safety model rests on can
     * be checked without a client.
     */
    public static Integer dustNumber(String resname, byte[] sdt) {
        if (!DUST.equals(resname) || sdt == null || sdt.length < 1) return null;
        return (int) Math.round((sdt[0] & 0xFF) / DUST_PER_MINE);
    }

    /**
     * The number on a dust overlay, or null if this overlay is not dust.
     *
     * Read from the overlay resource and sdt rather than from its sprite: the
     * sprite is built lazily and is null for the first moments after the
     * overlay arrives, which is exactly when a bot that has just mined
     * something comes looking.
     */
    public static Integer dustNumber(Gob.Overlay ol) {
        if (ol == null) return null;
        // Via Overlays, because there are two mills of identical shape and
        // dust comes on the one this used to miss -- see that class.
        String name = Overlays.name(ol);
        if (name != null) return dustNumber(name, Overlays.sdt(ol));
        // Cannot say from the mill: no resource, or still loading. The sprite
        // may nonetheless be built if the overlay has been around a while.
        if (ol.spr instanceof Cavein) return ((Cavein) ol.spr).number;
        return null;
    }

    /** Dust seen this scan: floor tile -> number. */
    public final Map<Coord, Integer> dust = new ConcurrentHashMap<>();

    /** Every dust reading currently on screen. */
    public Map<Coord, Integer> readDust() {
        Map<Coord, Integer> found = new HashMap<>();
        OCache oc = gui.ui.sess.glob.oc;
        List<Gob> snapshot = new ArrayList<>();
        synchronized (oc) { for (Gob g : oc) snapshot.add(g); }
        for (Gob g : snapshot) {
            List<Gob.Overlay> ols;
            synchronized (g.ols) { ols = new ArrayList<>(g.ols); }
            for (Gob.Overlay ol : ols) {
                Integer n = dustNumber(ol);
                if (n == null) continue;
                Coord tc = g.rc.floor(tilesz);
                Integer prev = found.get(tc);
                // Two readings on one tile: believe the more dangerous.
                found.put(tc, (prev == null) ? n : Math.max(prev, n));
            }
        }
        return found;
    }

    /** Is there dust on this tile right now? */
    public boolean dustAt(Coord tc) {
        return readDust().containsKey(tc);
    }

    // ── supports ─────────────────────────────────────────────────────────────

    /** Is this wall inside the radius of a support, and so safe whatever the dust says? */
    public static boolean supported(Coord tc, List<Gob> supports) {
        Coord2d centre = new Coord2d((tc.x + 0.5) * tilesz.x, (tc.y + 0.5) * tilesz.y);
        for (Gob s : supports) {
            try {
                Resource res = s.getres();
                if (res == null) continue;
                Double r = SUPPORTS.get(res.name);
                if (r == null) continue;
                if (s.rc.dist(centre) <= r) return true;
            } catch (Loading ignored) {}
        }
        return false;
    }

    public List<Gob> supports() {
        return new ArrayList<>(AUtils.getAllSupports(gui));
    }

    // ── constraint solving ───────────────────────────────────────────────────

    public static final class Clue {
        public final Set<Coord> tiles;
        public int mines;

        public Clue(Set<Coord> tiles, int mines) {
            this.tiles = new HashSet<>(tiles);
            this.mines = mines;
        }

        public boolean equals(Object o) {
            if (!(o instanceof Clue)) return false;
            Clue c = (Clue) o;
            return mines == c.mines && tiles.equals(c.tiles);
        }

        public int hashCode() { return Objects.hash(tiles, mines); }
        public String toString() { return tiles.size() + " tiles, " + mines + " mines"; }
    }

    /**
     * Turn the dust readings into constraints.
     *
     * A support-covered neighbour is left in the unknown set rather than
     * discounted. Whether the server's number counts supported walls is not
     * something this codebase can state, and leaving them in can only ever
     * make a deduction fire less often — the safe direction to be wrong in.
     */
    public List<Clue> clues(Map<Coord, Integer> readings) {
        List<Clue> kb = new ArrayList<>();
        for (Map.Entry<Coord, Integer> e : readings.entrySet()) {
            Set<Coord> unknown = new HashSet<>();
            int known = 0;
            for (Coord n : around8(e.getKey())) {
                int s = at(n);
                if (s == MINE) { known++; continue; }
                if (s == OPEN) continue;                 // already floor: not a bomb
                if (s == SAFE && provenClear(n)) continue;
                unknown.add(n);                          // includes supported and marked walls
            }
            int left = e.getValue() - known;
            if (!unknown.isEmpty() && left >= 0) {
                Clue c = new Clue(unknown, left);
                if (!kb.contains(c)) kb.add(c);
            }
        }
        return kb;
    }

    /**
     * Is this wall <i>proven not to be a bomb</i>, as opposed to merely safe to dig?
     *
     * Not the same question as {@link #mineable}, and conflating them is
     * unsound. A supported wall is safe to dig because the roof is held up, and
     * a marked wall is safe because the operator says so -- neither is evidence
     * about whether it counts toward a neighbour's dust number. Discounting
     * those from a clue under-counts the bombs still to find, which is the
     * direction that clears tiles it should not.
     *
     * Only a zero and a deduction actually prove the tile is not a bomb.
     */
    private boolean provenClear(Coord tc) {
        String why = because.get(tc);
        return "cleared by a zero".equals(why) || "deduced".equals(why);
    }

    /**
     * Minesweeper deduction. Returns how many tiles it settled.
     *
     * Both directions are the same reasoning applied to the same clue, so
     * both are trusted. Note the costs are not symmetric: being wrong about a
     * mine loses a tile the bot declines to dig, being wrong about safe loses
     * the character -- which is why the inputs are checked so hard upstream.
     */
    public int solve(List<Clue> kb) {
        int settled = 0;
        boolean changed = true;
        while (changed) {
            changed = false;
            for (Clue c : kb) {
                c.tiles.removeIf(t -> {
                    int s = at(t);
                    if (s == MINE) { c.mines--; return true; }
                    return s == OPEN || s == SAFE;
                });
            }
            for (Clue c : new ArrayList<>(kb)) {
                if (c.tiles.isEmpty() || c.mines < 0 || c.mines > c.tiles.size()) { kb.remove(c); continue; }
                if (c.mines == c.tiles.size()) {
                    for (Coord t : c.tiles) if (at(t) != MINE) { set(t, MINE, null); remember(CaveMemory.BOMB, t, 0); settled++; changed = true; }
                    kb.remove(c);
                } else if (c.mines == 0) {
                    for (Coord t : c.tiles) if (at(t) != SAFE) {
                        set(t, SAFE, "deduced"); settled++; changed = true;
                        say("    deduced clear: " + t.x + "," + t.y + " (a clue of "
                            + c.tiles.size() + " tiles had all its bombs accounted for)");
                    }
                    kb.remove(c);
                }
            }
            // Subset rule: a clue wholly inside another splits the difference off.
            List<Clue> extra = new ArrayList<>();
            for (Clue a : kb) {
                for (Clue b : kb) {
                    if (a == b || a.tiles.isEmpty() || b.tiles.isEmpty()) continue;
                    if (a.tiles.size() >= b.tiles.size() || !b.tiles.containsAll(a.tiles)) continue;
                    Set<Coord> diff = new HashSet<>(b.tiles);
                    diff.removeAll(a.tiles);
                    int dm = b.mines - a.mines;
                    if (dm < 0 || dm > diff.size()) continue;
                    if (dm == diff.size()) {
                        for (Coord t : diff) if (at(t) != MINE) { set(t, MINE, null); remember(CaveMemory.BOMB, t, 0); settled++; changed = true; }
                    } else if (dm == 0) {
                        for (Coord t : diff) if (at(t) != SAFE) {
                            set(t, SAFE, "deduced"); settled++; changed = true;
                            say("    deduced clear: " + t.x + "," + t.y + " (subset rule)");
                        }
                    } else {
                        Clue nc = new Clue(diff, dm);
                        if (!kb.contains(nc) && !extra.contains(nc)) extra.add(nc);
                    }
                }
            }
            if (!extra.isEmpty()) { kb.addAll(extra); changed = true; }
        }
        return settled;
    }

    // ── the one question a bot actually asks ─────────────────────────────────

    /**
     * May this wall be mined?
     *
     * Re-read immediately before swinging, never cached from when the tile was
     * chosen: the walk to it takes seconds, and a support can be picked up or
     * a loose rock can wander in during them.
     */
    public boolean mineable(Coord tc) {
        return at(tc) == SAFE;
    }

    // ── reading the world ────────────────────────────────────────────────────

    /** Cave floor you can stand on, as Terrain classifies it. */
    public boolean floor(Coord tc) {
        try {
            MCache mc = gui.ui.sess.glob.map;
            int id = mc.gettile(tc);
            if (id == 0) return false;
            Resource res = mc.tilesetr(id);
            return (res != null) && !haven.automated.movement.Terrain.blocked(res.name);
        } catch (Loading e) {
            return false;
        }
    }

    /** Rock that has not been dug yet. Distinct from "cannot say", which is neither. */
    public boolean rock(Coord tc) {
        try {
            MCache mc = gui.ui.sess.glob.map;
            int id = mc.gettile(tc);
            if (id == 0) return false;
            Resource res = mc.tilesetr(id);
            if (res == null) return false;
            return res.name.startsWith("gfx/tiles/rocks/") || res.name.equals("gfx/tiles/cave");
        } catch (Loading e) {
            return false;
        }
    }

    public static final String WAS_MINE = "#mine";

    /**
     * Which reading, if any, clears one wall tile -- the provenance string, or
     * null for UNKNOWN. Pure so the precedence can be checked without a client.
     *
     * The order is the point. A tile the operator marked outranks everything,
     * including a deduction calling it a bomb: they are the ones who can see
     * the cave, and second-guessing the one input the bot cannot derive would
     * leave it with no first move at all. A bomb outranks the two observational
     * readings, so a tile that deduction has condemned is not quietly cleared
     * again by a later zero.
     */
    public static String reading(boolean seeded, boolean known, boolean supported, boolean zeroCleared) {
        if (seeded) return "you marked it";
        if (known) return WAS_MINE;
        if (supported) return "supported";
        if (zeroCleared) return "cleared by a zero";
        return null;
    }

    /** How many tiles the last scan looked at, for the panel. */
    public int scanned = 0;

    /**
     * Re-read the world and re-derive everything derivable.
     *
     * SAFE is <b>not</b> sticky here. The old bot never revisited a green tile,
     * so one bad reading stayed authoritative for the rest of the session; every
     * pass now rebuilds SAFE from the three sources that can still be checked —
     * supports that are still standing, tiles cleared by an observed zero, and
     * deduction — and drops anything that no longer has a reason.
     */
    public void scan(Coord centre, int radius) {
        List<Gob> sup = supports();
        // Re-resolve the operator marks every pass: they are stored against a
        // grid id, so the live tile they name changes whenever the server
        // re-seats the coordinate space.
        Map<Coord, Integer> zeros = Collections.emptyMap();
        if(memory != null) {
            seeds.clear();
            seeds.addAll(memory.here(gui, CaveMemory.MARK).keySet());
            // A tile that opened with no dust clears its eight neighbours --
            // unless dust has since been seen on it, which means the original
            // reading was wrong and the clearing is withdrawn.
            Map<Coord, Integer> seen = memory.here(gui, CaveMemory.DUST);
            Map<Coord, Integer> zsrc = memory.here(gui, CaveMemory.ZERO);
            Map<Coord, Integer> z = new HashMap<>();
            for(Coord src : zsrc.keySet()) {
                if(seen.containsKey(src) || dustAt(src)) {
                    say("    withdrawing the clearing from " + src.x + "," + src.y
                        + " -- dust has since been seen there");
                    continue;
                }
                for(Coord nb : around8(src)) z.put(nb, 0);
            }
            zeros = z;
            // Bombs are remembered outright: re-deriving them needs the dust
            // that condemned them, and dust does not last.
            for(Coord tc : memory.here(gui, CaveMemory.BOMB).keySet())
                set(tc, MINE, null);
        }


        int n = 0;
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dy = -radius; dy <= radius; dy++) {
                Coord tc = centre.add(dx, dy);
                n++;
                if (floor(tc)) { set(tc, OPEN, null); continue; }
                if (!rock(tc)) continue;                       // cannot say: leave it alone
                String why = reading(seeds.contains(tc), at(tc) == MINE,
                                     supported(tc, sup), zeros.containsKey(tc));
                if (WAS_MINE.equals(why)) continue;            // dangerous stays dangerous
                set(tc, (why == null) ? UNKNOWN : SAFE, why);
            }
        }
        scanned = n;

        // Loose rocks wake up if you dig beside them.
        OCache oc = gui.ui.sess.glob.oc;
        List<Gob> snap = new ArrayList<>();
        synchronized (oc) { for (Gob g : oc) snap.add(g); }
        for (Gob g : snap) {
            try {
                Resource res = g.getres();
                if (res == null || !looseRockRes.equals(res.name)) continue;
                Coord c = g.rc.floor(tilesz);
                for (int dx = -looseRockSkirt; dx <= looseRockSkirt; dx++)
                    for (int dy = -looseRockSkirt; dy <= looseRockSkirt; dy++) {
                        Coord tc = c.add(dx, dy);
                        if (at(tc) != OPEN) set(tc, MINE, null);
                    }
            } catch (Loading ignored) {}
        }

        dust.clear();
        // Readings seen in past sessions first, then anything on screen now.
        if(memory != null) dust.putAll(memory.here(gui, CaveMemory.DUST));
        // Every reading on screen goes to disc, not just the one from the tile
        // this bot happened to open. Dust despawns on a client-side timer, so a
        // number not written down the moment it is seen is gone for good --
        // including dust from a previous session, from mining done by hand, and
        // from tiles opened before the bot was started. Each one is a clue the
        // solver can still use long after the cloud has faded.
        for(Map.Entry<Coord, Integer> e : readDust().entrySet()) {
            Integer had = dust.get(e.getKey());
            dust.put(e.getKey(), e.getValue());
            if((had == null) || !had.equals(e.getValue()))
                remember(CaveMemory.DUST, e.getKey(), e.getValue());
        }
        for (Coord d : dust.keySet()) set(d, OPEN, null);
        solve(clues(dust));
        if(memory != null) memory.flush();
    }

    /**
     * Judge what opening a tile revealed.
     *
     * The whole "no dust means the neighbours are clear" reading lives or dies
     * here, so it refuses to conclude anything it has not earned:
     *
     * <ul>
     *   <li>If the tile did not actually become floor, the mining did not land
     *       and there is nothing to read. Not a clean sweep — <i>no</i> sweep.</li>
     *   <li>Dust seen: record the number and let the solver use it.</li>
     *   <li>Nothing after the full window: only then are the eight neighbours
     *       clear, and the reason is recorded so a later pass can re-derive it.</li>
     * </ul>
     *
     * @return true if the tile opened and could be judged either way.
     */
    public boolean sweep(Coord mined, Wait wait) throws InterruptedException {
        if (!wait.until(() -> floor(mined), 5000)) {
            // Never conclude from a swing that did not land.
            return false;
        }
        set(mined, OPEN, null);
        long t0 = System.currentTimeMillis();
        if (wait.until(() -> dustAt(mined), dustWindowMs)) {
            say("    dust at " + mined.x + "," + mined.y + " after "
                + (System.currentTimeMillis() - t0) + "ms -- nothing cleared by absence");
            Integer num = readDust().get(mined);
            if (num != null) {
                dust.put(mined, num);
                // Dust despawns on a client-side timer, so a number seen now is
                // gone in a few minutes but stays true about the rock. Keep it.
                remember(CaveMemory.DUST, mined, num);
                solve(clues(dust));
            }
            return true;
        }
        // Waited the whole window with the tile open and saw nothing.
        say("    no dust at " + mined.x + "," + mined.y + " after " + dustWindowMs
            + "ms -- clearing its 8 neighbours");
        List<Gob> sup = supports();
        for (Coord nb : around8(mined)) {
            if (at(nb) == OPEN || !rock(nb)) continue;
            if (at(nb) == MINE && !supported(nb, sup)) continue;   // a known mine outranks a zero
            set(nb, SAFE, "cleared by a zero");
        }
        // Kept against the tile that OPENED, not against the eight it cleared.
        // That way the record stays checkable: if dust ever turns up on this
        // tile after all, it stops clearing anything, and the eight go back to
        // unknown by themselves on the next pass. Recording the conclusion
        // instead of the observation would have made a missed dust permanent.
        remember(CaveMemory.ZERO, mined, 0);
        if (memory != null) memory.flush();
        return true;
    }

    /**
     * Opening a wall can leave a boulder standing on the new floor.
     *
     * It is a gob, not terrain, so the tile reads as perfectly walkable while
     * the router cannot get through it -- which shows up as the walk failing
     * over and over on a tile one step away.
     */
    public String boulderRes = "gfx/terobjs/bumlings/";

    /** The boulder sitting on this tile, or null. */
    public Gob boulderAt(Coord tile) {
        OCache oc = gui.ui.sess.glob.oc;
        List<Gob> snap = new ArrayList<>();
        synchronized(oc) { for(Gob g : oc) snap.add(g); }
        for(Gob g : snap) {
            try {
                Resource res = g.getres();
                if((res != null) && res.name.startsWith(boulderRes) && g.rc.floor(tilesz).equals(tile))
                    return g;
            } catch(Loading ignored) {}
        }
        return null;
    }

    // ── the log ──────────────────────────────────────────────────────────────

    /** Where the per-tile record goes. Set by the bot; System.out if left alone. */
    public java.util.function.Consumer<String> log = System.out::println;

    /** Every tile opened this session, newest last, for the window to show. */
    public final List<String> journal = Collections.synchronizedList(new ArrayList<String>());

    private String lastBoard = null;

    /**
     * Print the board, but only when it is not the one already on screen.
     *
     * Two pictures three milliseconds apart saying the same thing is noise
     * that buries the one that changed.
     */
    public void showBoard(Coord centre, String when) {
        String body = picture(centre, "");
        if(body.equals(lastBoard))
            return;
        lastBoard = body;
        say(picture(centre, when));
    }

    private void say(String s) {
        journal.add(s);
        while(journal.size() > 400) journal.remove(0);
        if(log != null) log.accept(s);
    }

    private static char glyph(int st) {
        switch(st) {
        case OPEN: return '.';
        case SAFE: return 'S';
        case MINE: return 'X';
        default:   return '?';
        }
    }

    /**
     * The rock around a tile, as a 5x5 picture with the reason for every
     * cleared wall spelled out.
     *
     * Printed either side of every swing. When something clears a wall it
     * should not have, the only useful question is which reading did it, and
     * that is answerable in one glance here instead of by re-deriving the whole
     * board afterwards. '.' floor, 'S' cleared, 'X' bomb, '?' unknown.
     */
    public String picture(Coord centre, String when) {
        List<String> out = new ArrayList<>();
        out.add("mine " + when + " " + centre.x + "," + centre.y);
        for(int dy = -2; dy <= 2; dy++) {
            StringBuilder row = new StringBuilder("    ");
            for(int dx = -2; dx <= 2; dx++) {
                Coord tc = centre.add(dx, dy);
                char g = glyph(at(tc));
                row.append(((dx == 0) && (dy == 0)) ? ("[" + g + "]") : (" " + g + " "));
            }
            out.add(row.toString());
        }
        // Every cleared wall in view, and why -- the part that matters when a
        // clearing looks wrong.
        int cleared = 0;
        for(int dy = -2; dy <= 2; dy++) {
            for(int dx = -2; dx <= 2; dx++) {
                Coord tc = centre.add(dx, dy);
                if(at(tc) != SAFE)
                    continue;
                cleared++;
                out.add("      " + tc.x + "," + tc.y + " clear: " + because.getOrDefault(tc, "?"));
            }
        }
        if(cleared == 0)
            out.add("      nothing cleared in view");
        // And the readings driving any deduction.
        List<String> ds = new ArrayList<>();
        for(Map.Entry<Coord, Integer> e : dust.entrySet()) {
            if((Math.abs(e.getKey().x - centre.x) <= 3) && (Math.abs(e.getKey().y - centre.y) <= 3))
                ds.add(e.getKey().x + "," + e.getKey().y + "=" + e.getValue());
        }
        out.add("      dust in view: " + (ds.isEmpty() ? "none" : String.join(" ", ds)));
        return String.join(System.lineSeparator(), out);
    }

    // ── swinging ─────────────────────────────────────────────────────────────

    /** The Mine action, found by its display name rather than a guessed string. */
    public String mineAction = "Mine";

    public MenuGrid.Pagina minePagina() {
        try {
            for (MenuGrid.Pagina p : gui.menu.paginae) {
                try {
                    Resource r = p.res();
                    if (r == null) continue;
                    Resource.AButton a = r.flayer(Resource.action);
                    if (a != null && mineAction.equals(a.name)) return p;
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
        return null;
    }

    /** Re-issue the action at most this many times before giving up on a wall. */
    public int maxRestarts = 5;
    /**
     * Give up on a wall after this long with <b>no new progress bar</b>, in ms.
     *
     * Measured from the last sign of progress, never from when the wall was
     * started. A hard cap on total time was the wrong shape: some walls simply
     * take a long time, and abandoning one that was being mined perfectly well
     * because a clock ran out is how the bot came to wander off mid-wall and
     * start a different one.
     */
    public int stallMs = 30000;

    /**
     * Absolute backstop, in ms. Not a policy -- purely so a wall can never spin
     * forever if both the bar and the pose lie. Hours, deliberately.
     */
    public int wallTimeoutMs = 3600000;
    /**
     * How long the character must be visibly idle before mining counts as
     * having stopped, in ms.
     *
     * Deliberately long. The character mines on by itself, bar after bar, and
     * there is a gap between bars where nothing is running and the pose can
     * lapse. Reading one of those gaps as "it has finished" and re-issuing the
     * action does not restart anything — it <i>cancels</i> the mining that was
     * already happening, and the cancellation then reads as another stop.
     */
    public int idleGraceMs = 9000;
    /** Below this stamina the game refuses the work, so stop asking. */
    public double tooTiredBelow = 0.30;

    /**
     * The meters, and a way to top them up. Set by the bot that owns this.
     *
     * Mining is hard labour and drains stamina as it goes. When it runs out the
     * action simply stops, which from out here is indistinguishable from the
     * wall being finished or the swing being interrupted -- so the loop
     * re-issued, got a few more seconds of work out of an empty bar, and
     * stalled again. Saying the numbers on a stall is what tells the three
     * apart; being able to go and drink is what fixes the common one.
     */
    public java.util.function.DoubleSupplier stamina = null, energy = null;
    public java.util.function.BooleanSupplier recover = null;

    private String meters() {
        StringBuilder b = new StringBuilder();
        if(stamina != null) b.append(String.format(" stam %.0f%%", stamina.getAsDouble() * 100));
        if(energy != null) b.append(String.format(" nrj %.0f%%", energy.getAsDouble() * 100));
        return (b.length() == 0) ? " (meters unknown)" : b.toString();
    }

    /** Is the character visibly working right now? */
    private boolean working() {
        if (gui.prog != null) return true;
        Gob p = gui.map.player();
        return (p != null) && p.getPoses().contains("pickan");
    }

    /**
     * Watch an ordered wall until it goes, or until the character has really
     * stopped rather than merely being between bars.
     *
     * @return true if the wall is gone.
     */
    private boolean untilGone(Coord wall, Wait wait, long by) throws InterruptedException {
        long lastProgress = System.currentTimeMillis();
        long lastBusy = lastProgress;
        int bars = 0;
        boolean barUp = false;
        while (System.currentTimeMillis() <= by) {
            if (wait.until(() -> floor(wall), 200)) return true;
            // A new bar starting is the one unambiguous sign of progress. The
            // pose only says it is holding a pick, which it goes on doing while
            // nothing whatever is happening.
            boolean nowBar = (gui.prog != null);
            if (nowBar && !barUp) {
                bars++;
                lastProgress = System.currentTimeMillis();
            }
            barUp = nowBar;
            long now = System.currentTimeMillis();
            if (working()) lastBusy = now;
            // Two ways to be stopped: gone idle, or busy-looking but getting
            // nowhere. Both are measured from the last actual progress, so a
            // wall that keeps producing bars is never abandoned for taking long.
            if (((now - lastBusy) >= idleGraceMs) || ((now - lastProgress) >= stallMs)) {
                say("    stalled on " + wall.x + "," + wall.y + " after " + bars + " bar(s), "
                    + ((now - lastProgress) / 1000) + "s since the last one --" + meters());
                return false;
            }
        }
        return floor(wall);
    }

    /**
     * Dig out one wall tile, having already walked next to it.
     *
     * <b>A wall takes an unknown number of progress bars.</b> The action is
     * issued once and the character then works through them on its own; the
     * wall being replaced by cave floor is the only thing that means finished.
     * Watching a single bar and calling it done — which is what this did at
     * first — walks off mid-wall and starts swinging at the next tile while the
     * character is still busy on this one.
     *
     * So the action is issued once and then simply watched. It is re-issued
     * only if the character genuinely stops with the wall still standing, and
     * even then only after {@link #idleGraceMs}, because re-issuing on top of
     * mining that is still going cancels it.
     *
     * Checks {@link #mineable} once more on the way in. The tile was chosen
     * before the walk, and the walk takes seconds — long enough for a support
     * to be picked up, for a loose rock to be revealed, or for a fresh dust
     * reading to have condemned the tile. Acting on the older answer is the
     * shape of every avoidable cave-in.
     *
     * @return true if the wall was opened and read.
     */
    public boolean strike(Coord wall, Wait wait) throws InterruptedException {
        if (!mineable(wall)) return false;
        MenuGrid.Pagina pag = minePagina();
        if (pag == null) return false;

        long by = System.currentTimeMillis() + wallTimeoutMs;
        int issued = 0;
        try {
            while (!floor(wall)) {
                if (issued >= maxRestarts || System.currentTimeMillis() > by) return false;
                // Too tired is not a thing another swing fixes. Stop, so the
                // job can decide what to do, instead of re-issuing into a
                // refusal every eight seconds.
                if ((stamina != null) && (stamina.getAsDouble() < tooTiredBelow)) {
                    say("    too tired to mine " + wall.x + "," + wall.y + " --" + meters());
                    return false;
                }
                issued++;
                // No right-click here. It cancels whatever is running, and if
                // the idle read above was wrong that cancels the very mining
                // this is trying to continue -- which is how a wall gets
                // restarted forever and never finishes.
                if (issued > 1)
                    say("    re-issuing on " + wall.x + "," + wall.y + " (attempt " + issued + ")");
                pag.button().use(new MenuGrid.Interaction());
                if (!gui.map.botMineSelectTile(wall, 3000)) return false;
                // It may never start, or the wall may go before anything is
                // looked at if this was the last bar of all.
                if (!wait.until(() -> working() || floor(wall), 8000)) continue;
                if (untilGone(wall, wait, by)) break;
                // It stopped with the wall still standing. Before asking it to
                // swing again at an empty stamina bar, go and fill it.
                if (recover != null) {
                    // Come out of mining state BEFORE recovering. Recovery
                    // walks to the water, and this is inside the try, so the
                    // finally that tears the selection down has not run and
                    // cannot: the action is still armed and the selection still
                    // live. A walk issued from here goes out mid-mine, which is
                    // why the first trip for water worked (it came from the
                    // round loop, not from in here) and every later one had the
                    // character standing still with the pickaxe out.
                    gui.map.botCancelSelection();
                    AUtils.rightClick(gui);
                    wait.until(() -> !working(), 3000);
                    if (!recover.getAsBoolean()) {
                        say("    cannot recover to keep mining " + wall.x + "," + wall.y + " --" + meters());
                        return false;
                    }
                    say("    topped up, resuming " + wall.x + "," + wall.y + " --" + meters());
                }
                // Stopped early with the wall still up: interrupted, or out of
                // stamina. Round again and order it once more.
            }
        } finally {
            // Leave selection mode behind, whatever happened. The right-click
            // alone never did it: the Selector is client-side state holding a
            // UI grab, and only destroying it takes it down.
            gui.map.botCancelSelection();
            AUtils.rightClick(gui);
        }
        boolean read = sweep(wall, wait);
        showBoard(wall, read ? "AFTER opening" : "AFTER (unreadable -- nothing concluded)");
        return read;
    }

    public static List<Coord> around8(Coord c) {
        List<Coord> l = new ArrayList<>(8);
        for (int dx = -1; dx <= 1; dx++)
            for (int dy = -1; dy <= 1; dy++)
                if (dx != 0 || dy != 0) l.add(c.add(dx, dy));
        return l;
    }

    public static List<Coord> around4(Coord c) {
        return Arrays.asList(c.add(1, 0), c.add(-1, 0), c.add(0, 1), c.add(0, -1));
    }
}
