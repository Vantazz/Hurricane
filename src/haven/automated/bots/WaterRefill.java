package haven.automated.bots;

import haven.Coord;
import haven.Coord2d;
import haven.Equipory;
import haven.GItem;
import haven.GameUI;
import haven.Gob;
import haven.Inventory;
import haven.ItemInfo;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Tiler;
import haven.Utils;
import haven.WItem;
import haven.Widget;
import haven.automated.areas.MarkedArea;
import haven.automated.movement.Steersman;
import haven.resutil.WaterTile;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static haven.OCache.posres;

/**
 * Filling water containers from a marked water area.
 *
 * A framework rewrite of {@link RefillWaterContainers}, which works only if you
 * are already standing in exactly the right spot. That script looks at the one
 * nearest barrel, demands you be within a single tile of it, and otherwise
 * prints an error and gives up — so a water area containing several barrels a
 * few tiles away fails outright even though it is full of water.
 *
 * This version treats the area as a set of SOURCES — every water barrel in it,
 * plus any fresh shallow tile — walks to them in turn, and moves on to the next
 * whenever one stops yielding. Success is judged by re-counting the containers
 * that still want water rather than by predicting whether an action will work,
 * which is what makes it robust to empty barrels, salt water and interaction
 * range all at once, without modelling any of them.
 *
 * The item-level fill sequence (take → itemact → put back) is kept from the
 * original, since that part is correct; the fixed millisecond sleeps are not,
 * and are replaced by waiting on the cursor actually changing.
 */
public class WaterRefill {
    /**
     * Close enough to actually use a barrel.
     *
     * The original's 1 tile wasn't a bad guess at the server's reach — it was
     * the working value; its mistake was refusing to WALK there. Set only a
     * little wider, because firing the fill from further out looks like it
     * worked and silently does nothing.
     */
    private static final double BARREL_REACH = MCache.tilesz.x * 1.3;
    /**
     * How far outside the marked area to look for sources.
     *
     * Small on purpose. Marking a water area is the player saying "use THESE
     * barrels"; a generous margin turns that into "use any barrel in the base",
     * which is how this ended up walking off to containers outside the bounds.
     * The couple of tiles are only to forgive a barrel whose centre sits just
     * off the marked tiles.
     */
    private static final int SEARCH_MARGIN_TILES = 2;
    private static final String BARREL_PREFIX = "gfx/terobjs/barrel";
    /** Fresh water. Salt (owater/odeep/odeeper) is undrinkable. */
    private static final String SHALLOW_FRESH = "gfx/tiles/water";
    private static final String DEEP_FRESH = "gfx/tiles/deep";
    /**
     * Modifier flags to try when using a container on a barrel, in order.
     *
     * 0 is a plain click — what a player does. 4 is MOD_META (alt), which is
     * what the original script hard-coded; whether the server actually wants it
     * isn't something the client source settles, and the original never
     * demonstrably succeeded at a barrel because it refused to walk into range.
     * So try the obvious one, and fall back rather than guess.
     */
    private static final int[] USE_MODIFIERS = {0, 4};

    /** Guard against looping forever on a source that reports progress oddly. */
    private static final int MAX_PASSES = 12;

    private final GameUI gui;
    private final Steersman steer;
    public Consumer<String> statusSink = null;

    public WaterRefill(GameUI gui, Steersman steer) {
        this.gui = gui;
        this.steer = steer;
    }

    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
    }

    public static class Result {
        public final boolean ok;
        public final int filled, remaining;
        public final String detail;

        Result(boolean ok, int filled, int remaining, String detail) {
            this.ok = ok; this.filled = filled; this.remaining = remaining; this.detail = detail;
        }

        public String toString() {
            return (ok ? "OK" : "INCOMPLETE") + " — filled " + filled
                + ", " + remaining + " still want water" + (detail.isEmpty() ? "" : " (" + detail + ")");
        }
    }

    // ── Sources ──────────────────────────────────────────────────────────────

    /** Somewhere water can be drawn from: a barrel, or a tile to stand on. */
    private static class Source {
        final Gob barrel;       // null for a water tile
        final Coord2d pos;

        Source(Gob barrel, Coord2d pos) { this.barrel = barrel; this.pos = pos; }

        String label() { return (barrel != null) ? "barrel" : "open water"; }
    }

    /**
     * Every source in the area, nearest first.
     *
     * Barrels come first at equal distance because drawing from one doesn't
     * require standing in the water, which is both slower and wetter.
     */
    private List<Source> findSources(MarkedArea area) {
        List<Source> out = new ArrayList<>();
        haven.Area a = area.tileArea();
        Gob me = gui.map.player();
        if (me == null) return out;
        Coord2d from = me.rc;

        if (a != null) {
            haven.Area search = a.margin(SEARCH_MARGIN_TILES);
            for (Gob g : Utils.getAllGobs(gui)) {
                if (!isWaterBarrel(g)) continue;
                if (!search.contains(g.rc.floor(MCache.tilesz))) continue;
                out.add(new Source(g, g.rc));
            }
            // One tile per source is plenty — standing on any of them works, so
            // take a handful of the nearest rather than every puddle in range.
            List<Coord2d> tiles = new ArrayList<>();
            for (Coord tc : search) {
                if (!shallowFresh(tc)) continue;
                tiles.add(tileCentre(tc));
            }
            tiles.sort((x, y) -> Double.compare(x.dist(from), y.dist(from)));
            for (int i = 0; i < Math.min(3, tiles.size()); i++)
                out.add(new Source(null, tiles.get(i)));
        }

        out.sort((x, y) -> {
            double dx = x.pos.dist(from), dy = y.pos.dist(from);
            if (Math.abs(dx - dy) > MCache.tilesz.x) return Double.compare(dx, dy);
            return Integer.compare(x.barrel != null ? 0 : 1, y.barrel != null ? 0 : 1);
        });
        return out;
    }

    private boolean isWaterBarrel(Gob g) {
        try {
            Resource res = g.getres();
            if (res == null || res.name == null || !res.name.startsWith(BARREL_PREFIX))
                return false;
            return g.ols.stream()
                .map(Gob.Overlay::getSprResName)
                .filter(n -> n != null && n.startsWith("gfx/terobjs/barrel-"))
                .anyMatch(n -> n.substring(n.lastIndexOf('-') + 1).equals("water"));
        } catch (Loading l) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Shallow fresh water: drinkable, and walkable (deep is impassable). */
    private boolean shallowFresh(Coord tc) {
        try {
            MCache mc = gui.ui.sess.glob.map;
            int t = mc.gettile(tc);
            if (!(mc.tiler(t) instanceof WaterTile)) return false;
            Resource res = mc.tilesetr(t);
            return res != null && SHALLOW_FRESH.equals(res.name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean standingOnFresh() {
        Gob me = gui.map.player();
        if (me == null) return false;
        Coord tc = me.rc.floor(MCache.tilesz);
        try {
            MCache mc = gui.ui.sess.glob.map;
            int t = mc.gettile(tc);
            if (!(mc.tiler(t) instanceof WaterTile)) return false;
            Resource res = mc.tilesetr(t);
            return res != null && (SHALLOW_FRESH.equals(res.name) || DEEP_FRESH.equals(res.name));
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Main ─────────────────────────────────────────────────────────────────

    public Result run(MarkedArea area) throws InterruptedException {
        int want = count();
        if (want == 0) return new Result(true, 0, 0, "nothing needed filling");

        List<Source> sources = findSources(area);
        if (sources.isEmpty())
            return new Result(false, 0, want, "no barrels or fresh water found in '" + area.name + "'");

        status("Found " + sources.size() + " water source(s); " + want + " container(s) to fill");
        int filledTotal = 0;
        int tried = 0;

        for (Source s : sources) {
            int remaining = count();
            if (remaining == 0) break;
            tried++;
            status("Going to " + s.label() + " (" + tried + "/" + sources.size() + ")...");
            if (!approach(s)) {
                status("Couldn't get to that " + s.label() + " — trying the next");
                continue;
            }
            int before = count();
            fillFrom(s);
            int after = count();
            filledTotal += Math.max(0, before - after);
            if (after == before) {
                // Empty barrel, out of reach, or the wrong kind of water. We
                // don't need to know which — it yielded nothing, so move on.
                status("That " + s.label() + " gave nothing — trying the next");
            } else {
                status("Filled " + (before - after) + " — " + after + " left");
            }
        }

        int left = count();
        return new Result(left == 0, filledTotal, left,
                          left == 0 ? "" : "ran out of usable sources");
    }

    /**
     * Get properly up against a source.
     *
     * The planner stops as soon as it is within the arrival tolerance of the
     * target, and the barrel is an obstacle it deliberately keeps clear of — so
     * a loose tolerance leaves the character standing a couple of tiles away,
     * politely respecting the very thing it came to use. Filling then fires into
     * thin air and quietly does nothing.
     *
     * So: walk with a tight tolerance, then close the last stride with a plain
     * click just outside the barrel, which lets the server's own collision slide
     * us flush against it. Success is judged by measured distance, not by
     * whether the walker declared arrival — getting as close as the obstacle
     * physically allows is the goal, and that may never satisfy a tolerance.
     */
    private boolean approach(Source s) throws InterruptedException {
        // Only skip the walk when already right on top of it. Being merely
        // "within reach" isn't good enough — that reach is my estimate, and if
        // it's optimistic we fire the fill from too far out and silently do
        // nothing. Closing the distance costs a second and removes the doubt.
        if (snug(s)) return true;

        double saveTol = steer.arriveTolTiles;
        long saveGiveUp = steer.noProgressGiveUpMs;
        try {
            steer.arriveTolTiles = 1.0;
            steer.noProgressGiveUpMs = 20_000;   // don't grind 90s on one approach
            Steersman.Result r = steer.walkTo(() -> s.barrel != null ? s.barrel.rc : s.pos);
            if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
        } finally {
            steer.arriveTolTiles = saveTol;
            steer.noProgressGiveUpMs = saveGiveUp;
        }
        Thread.sleep(250);
        if (snug(s)) return true;

        if (s.barrel != null) {
            nudgeUpTo(s.barrel);
            if (usable(s)) return true;
        }
        Gob me = gui.map.player();
        if (me != null) {
            status(String.format("Still %.1f tiles from the %s (need %.1f) — skipping",
                                 me.rc.dist(s.pos) / MCache.tilesz.x, s.label(),
                                 BARREL_REACH / MCache.tilesz.x));
        }
        return false;
    }

    /**
     * Close the final stride with a direct click just outside the barrel.
     *
     * Deliberately not routed through the planner: we WANT to end up touching
     * the obstacle, which is exactly what the planner's clearance margin exists
     * to prevent. The server stops us against its collision box, which is as
     * close as the game allows.
     */
    private void nudgeUpTo(Gob barrel) throws InterruptedException {
        Gob me = gui.map.player();
        if (me == null) return;
        Coord2d away = me.rc.sub(barrel.rc);
        double len = away.abs();
        Coord2d dir = (len < 1e-6) ? new Coord2d(1, 0) : away.div(len);
        Coord2d target = barrel.rc.add(dir.mul(MCache.tilesz.x * 0.7));
        gui.map.wdgmsg("click", Coord.z, target.floor(posres), 1, 0);

        // Wait for the shuffle to finish: either we get in range or we stop.
        long deadline = System.currentTimeMillis() + 4_000;
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
            Gob p = gui.map.player();
            if (p == null) return;
            if (p.rc.dist(barrel.rc) <= BARREL_REACH) return;
            if (p.getattr(haven.Moving.class) == null) return;   // stopped moving
        }
    }

    /** Close enough to bother trying. */
    private boolean usable(Source s) {
        Gob me = gui.map.player();
        if (me == null) return false;
        if (s.barrel != null)
            return me.rc.dist(s.barrel.rc) <= BARREL_REACH;
        return standingOnFresh();
    }

    /** Close enough that walking further would gain nothing. */
    private boolean snug(Source s) {
        Gob me = gui.map.player();
        if (me == null) return false;
        if (s.barrel != null)
            return me.rc.dist(s.barrel.rc) <= MCache.tilesz.x * 0.75;
        return standingOnFresh();
    }

    // ── Containers ────────────────────────────────────────────────────────────

    /** Known water containers and how much they hold when full. */
    /**
     * What holds water, and how much of it.
     *
     * Waterskins are a mid-game item, and a list that stops at them leaves the
     * facility useless before and after that window. The capacity is what
     * decides "is it already full", and an item missing from this map is not
     * merely unfilled — it is invisible to the whole script.
     */
    private static final Map<String, Float> CAPACITY = new java.util.HashMap<String, Float>() {{
        put("gfx/invobjs/waterskin", 3.0f);
        put("gfx/invobjs/small/waterskin", 3.0f);
        put("gfx/invobjs/waterflask", 2.0f);
        put("gfx/invobjs/small/waterflask", 2.0f);
        put("gfx/invobjs/glassjug", 5.0f);
        put("gfx/invobjs/small/glassjug", 5.0f);
        put("gfx/invobjs/bucket", 10.0f);
        put("gfx/invobjs/small/bucket", 10.0f);
        put("gfx/invobjs/birchbark-kuksa", 1.0f);
        put("gfx/invobjs/small/birchbark-kuksa", 1.0f);
    }};

    /**
     * One fillable container, remembered together with WHERE IT CAME FROM.
     *
     * This pairing is the fix for containers silently failing to refill. The
     * original enumerated belt items by scanning every equipory contents window
     * (belt, pouches, anything else equipped) but then put every one of them
     * back into the window captioned "Belt". With only the belt open that is
     * accidentally correct; open a pouch as well and its items get dropped into
     * belt slots instead, so they never get filled.
     */
    private static class Slot {
        final WItem item;
        final Widget back;      // widget the "drop" goes to
        final Object at;        // Coord for an Inventory, Integer for the Equipory

        Slot(WItem item, Widget back, Object at) {
            this.item = item; this.back = back; this.at = at;
        }

        void putBack() {
            if (at instanceof Coord) back.wdgmsg("drop", (Coord) at);
            else back.wdgmsg("drop", (Integer) at);
        }
    }

    /** Every container that currently wants water, wherever it lives. */
    private List<Slot> wanting() {
        List<Slot> out = new ArrayList<>();
        if (gui.maininv != null)
            collect(gui.maininv, out);
        // Every open equipory contents window: belt, pouches, sacks alike. Each
        // item keeps a reference to its own inventory, so put-back is correct
        // regardless of how many are open.
        for (Widget w = gui.lchild; w != null; w = w.prev) {
            if (!(w instanceof GItem.ContentsWindow)) continue;
            if (!((GItem.ContentsWindow) w).myOwnEquipory) continue;
            for (Widget ww : w.children()) {
                Inventory inv = Inventory.fromWidget(ww);
                if (inv != null) collect(inv, out);
            }
        }
        // Every equipment slot, not just the two pouch ones.
        //
        // Equipped items address their slots by index rather than by grid
        // position, and this looked at 19 and 20 because those are where a
        // pouch goes. A bucket is carried in the hands, which is a different
        // index entirely — so a bucket in hand was invisible to the whole
        // script, however carefully its capacity was recorded. Nothing about a
        // slot number says whether the thing in it holds water; wants() decides
        // that, so every slot is worth asking about.
        Equipory eq = gui.getequipory();
        if (eq != null) {
            for (int slot = 0; slot < eq.slots.length; slot++) {
                try {
                    WItem wi = eq.slots[slot];
                    if (wi != null && wants(wi)) out.add(new Slot(wi, eq, slot));
                } catch (RuntimeException ignored) {
                }
            }
        }
        return out;
    }

    private void collect(Inventory inv, List<Slot> out) {
        for (Widget w = inv.child; w != null; w = w.next) {
            if (!(w instanceof WItem)) continue;
            WItem wi = (WItem) w;
            if (!wants(wi)) continue;
            Coord idx = wi.c.sub(1, 1).div(Inventory.sqsz);
            out.add(new Slot(wi, inv, idx));
        }
    }

    /** A known container that isn't already full of water. */
    /** Liquids turned down, so each is only reported once. */
    private static final java.util.Set<String> refused =
        java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static boolean wants(WItem wi) {
        try {
            String rn = wi.item.res.get().name;
            Float cap = CAPACITY.get(rn);
            if (cap == null) return false;
            ItemInfo.Contents.Content content = null;
            for (ItemInfo info : wi.item.info()) {
                if (info instanceof ItemInfo.Contents)
                    content = ((ItemInfo.Contents) info).content;
            }
            if (content == null) return true;                    // bone dry
            // Held to an EXACT "Water" before, and that is why a part-full
            // bucket was skipped while every other container worked: empty is
            // handled by the line above, so the string only ever gets tested on
            // something that already has liquid in it, and a bucket does not
            // call its contents exactly that. The failure is invisible — the
            // bucket is simply never offered for filling.
            //
            // Contains, not equals, and case-insensitively. What is actually in
            // there is printed the first time something is turned down, so a
            // liquid this does not recognise names itself instead of being
            // silently ignored.
            String what = (content.name == null) ? "" : content.name;
            if (!what.toLowerCase().contains("water")) {
                if (refused.add(what))
                    System.err.println("WaterRefill: not filling a "
                                       + rn.substring(rn.lastIndexOf(0x2f) + 1) + " holding \"" + what
                                       + "\" — add it if that is water.");
                return false;
            }
            return content.count < cap;
        } catch (Loading l) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Filling ────────────────────────────────────────────────────────────

    /**
     * Fill everything this source will fill.
     *
     * Repeats while containers keep getting filled: a barrel may hold enough for
     * only some of them, and stopping at the first pass would leave the rest dry
     * with no indication why.
     */
    private void fillFrom(Source s) throws InterruptedException {
        for (int mode = 0; mode < USE_MODIFIERS.length; mode++) {
            int mf = USE_MODIFIERS[mode];
            boolean progressed = false;

            for (int pass = 0; pass < MAX_PASSES; pass++) {
                List<Slot> slots = wanting();
                if (slots.isEmpty()) return;
                if (!usable(s)) return;
                int before = slots.size();

                for (Slot slot : slots)
                    fillOne(s, slot, mf);

                Thread.sleep(250);                      // let the last fill land
                if (wanting().size() >= before) break;  // this pass achieved nothing
                progressed = true;
            }
            if (progressed) {
                if (mode > 0) status("(used modifier " + mf + " to draw from the barrel)");
                return;
            }
        }
    }

    /**
     * take -> use on the source -> put back.
     *
     * Timings are the original script's, deliberately. These messages are queued
     * and processed in order server-side, so waiting for the cursor to visibly
     * change between each one buys nothing and costs a round trip per container
     * - with a beltful of skins that turned half a second of work into several.
     * The approach logic is what needed fixing; this loop did not.
     */
    private boolean waitFor(java.util.function.BooleanSupplier c, long ms)
            throws InterruptedException {
        long by = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < by) {
            if (c.getAsBoolean()) return true;
            Thread.sleep(20);
        }
        return c.getAsBoolean();
    }

    private void fillOne(Source s, Slot slot, int modflags) throws InterruptedException {
        try {
            // Wait for the cursor to actually hold it.
            //
            // This slept five milliseconds and then acted. The take is a round
            // trip: at five milliseconds the cursor is still empty, so the
            // itemact reaches a server that sees an empty hand and does nothing
            // at all — silently, as every wrong message here does. The vessel
            // goes straight back forty milliseconds later, so the whole failed
            // exchange takes a twentieth of a second and looks, on screen, like
            // the bucket was never picked up.
            //
            // The same race as the firebrand in GrubStocker, and the same fix:
            // wait on the condition, never on a guess at the round trip.
            slot.item.item.wdgmsg("take", Coord.z);
            if (!waitFor(() -> gui.vhand != null, 3_000)) {
                status("A vessel never reached the cursor — the take did not take.");
                return;
            }

            if (s.barrel != null) {
                // Format taken from MapView.iteminteract, which is what a real
                // click with an item in hand sends:
                //   {pc, mc, modflags, ...ClickData.clickargs()}
                // and clickargs for a gob is {0, id, rc, 0, -1}.
                gui.map.wdgmsg("itemact", Coord.z, s.barrel.rc.floor(posres), modflags, 0,
                               (int) s.barrel.id, s.barrel.rc.floor(posres), 0, -1);
            } else {
                Gob me = gui.map.player();
                Coord2d at = (me != null) ? me.rc : s.pos;
                gui.map.wdgmsg("itemact", Coord.z, at.floor(posres), 0);
            }
            // And let the fill happen before taking it away again. Confirmed
            // by the cursor emptying where the game does that for us, with a
            // bounded fallback where it does not.
            waitFor(() -> gui.vhand == null, 1_500);

            if (gui.vhand != null) {
                slot.putBack();
                waitFor(() -> gui.vhand == null, 2_000);
            }
        } catch (RuntimeException ignored) {
        }
    }

    // ── Counting ────────────────────────────────────────────────────────────

    /** Containers still wanting water. */
    public int count() {
        return wanting().size();
    }

    /** Where they are, so a zero count can be explained. */
    public String census() {
        int inv = 0, belt = 0, pouch = 0;
        for (Slot s : wanting()) {
            if (s.back == gui.maininv) inv++;
            else if (s.at instanceof Integer) pouch++;
            else belt++;
        }
        return inv + " inventory, " + belt + " belt, " + pouch + " pouch";
    }

    private static Coord2d tileCentre(Coord tc) {
        return new Coord2d((tc.x + 0.5) * MCache.tilesz.x, (tc.y + 0.5) * MCache.tilesz.y);
    }
}
