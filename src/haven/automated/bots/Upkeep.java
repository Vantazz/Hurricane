package haven.automated.bots;

import haven.Coord;
import haven.Coord2d;
import haven.FlowerMenu;
import haven.GItem;
import haven.GameUI;
import haven.Gob;
import haven.IMeter;
import haven.Inventory;
import haven.ItemInfo;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Utils;
import haven.WItem;
import haven.Widget;
import haven.Window;
import haven.automated.AUtils;
import haven.automated.areas.MarkedArea;
import haven.automated.movement.Steersman;
import haven.resutil.FoodInfo;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static haven.OCache.posres;

/**
 * Keeping the character fed and watered, as a framework service rather than as
 * something each bot reinvents.
 *
 * Both needs follow the same shape as everything else here: the resource is a
 * {@link MarkedArea} the player designated in game, resolved through its grid
 * anchor at the moment of use, and all travel goes through {@link Steersman}. A
 * bot asks for a stamina or energy floor and doesn't learn anything about water
 * tiles, barrels, containers or flower menus.
 *
 * Stamina comes from drinking, energy from eating — the two meters the client
 * calls "stam" and "nrj".
 */
public class Upkeep {
    /**
     * How far outside a marked area to look for containers.
     *
     * Small on purpose, same reasoning as WaterRefill: marking a Food area is
     * the player saying "the food is in THESE containers". A generous margin
     * turns that into "any chest in the base" and sends the bot touring the
     * neighbourhood. Two tiles only forgives a container whose centre sits just
     * off the marked tiles.
     */
    private static final int SEARCH_MARGIN_TILES = 2;
    private static final long OPEN_TIMEOUT_MS = 8_000;
    private static final long EAT_TIMEOUT_MS = 12_000;
    /** Safety valve: never loop eating or drinking forever. */
    private static final int MAX_ROUNDS = 40;

    private final GameUI gui;
    private final Steersman steer;

    public MarkedArea waterArea, foodArea;
    public Consumer<String> statusSink = null;

    public Upkeep(GameUI gui, Steersman steer) {
        this.gui = gui;
        this.steer = steer;
    }

    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
    }

    private void say(String s, Color c) {
        gui.msg(s, c);
        status(s);
    }

    // ── Meters ───────────────────────────────────────────────────────────────

    public double stamina() { return meter("stam"); }
    public double energy()  { return meter("nrj"); }

    private double meter(String name) {
        try {
            IMeter.Meter m = gui.getmeter(name, 0);
            return (m == null) ? 1.0 : m.a;
        } catch (RuntimeException e) {
            return 1.0;
        }
    }

    // ── Water ────────────────────────────────────────────────────────────────

    /**
     * Drink until stamina reaches {@code target}, refilling at the marked water
     * area if what we're carrying runs dry.
     *
     * @return true if the target was met.
     */
    public boolean ensureStamina(double target) throws InterruptedException {
        if (stamina() >= target) return true;

        // Cheapest first: something on the belt may already hold water.
        status("Drinking...");
        AUtils.drinkTillFull(gui, target, target);
        if (stamina() >= target) return true;

        if (!refillWater()) return false;

        status("Drinking...");
        AUtils.drinkTillFull(gui, target, target);
        return stamina() >= target;
    }

    /**
     * Travel to the marked water and fill every container that wants water.
     *
     * Deliberately independent of stamina. Filling containers and restoring
     * stamina are different jobs — a character at full stamina with empty skins
     * still needs a refill before setting off, and gating the trip on thirst
     * makes it impossible to stock up.
     */
    public boolean refillWater() throws InterruptedException {
        if (waterArea == null) {
            say("Upkeep: no Water area is set.", Color.YELLOW);
            return false;
        }
        status("Going to '" + waterArea.name + "' for water...");
        if (!goTo(waterArea)) {
            say("Upkeep: couldn't reach the water area.", Color.RED);
            return false;
        }
        // goTo aims at the middle of the marked rectangle and stops there. The
        // script needs to be standing ON water or within a tile of a barrel, so
        // arriving "at" the area is not close enough -- which is exactly what
        // "You must be on a water tile or next to a water barrel" was saying.
        Gob barrel = nearestBarrel();
        if (barrel != null) {
            // Walk at the barrel itself with a tolerance tighter than the one
            // tile the script insists on, and let the barrel stop us.
            //
            // Not Approach: that solves for having a clear line to a thing and
            // is satisfied standing 1.3 tiles off it, while
            // RefillWaterContainers.maxDistanceToBarrel is one tile exactly. So
            // it would arrive, decide it was close enough, not move, and the
            // script would refuse -- which it did, every time except the once
            // the character happened to start far enough away that the walk
            // overshot close enough.
            status("Stepping up to the barrel...");
            double was = steer.arriveTolTiles;
            try {
                steer.arriveTolTiles = 0.8;
                steer.walkTo(() -> barrel.rc);
            } finally {
                steer.arriveTolTiles = was;
            }
            double off = barrel.rc.dist(gui.map.player().rc) / MCache.tilesz.x;
            status(String.format("At the barrel, %.1f tiles off.", off));
        }
        // The script clicks the world, so anything still in hand turns those
        // clicks into that action instead.
        haven.automated.bot.Act.clearCursor(gui);

        // The filling itself is the standalone Refill Water Containers script,
        // not the copy in bots/WaterRefill.
        //
        // Two implementations of the same job existed and this called the wrong
        // one. The script is the one that has actually been used: it finds its
        // own containers by resource name, so nothing has to pre-open every
        // equipped slot to make them visible -- which is what was opening
        // creels and quivers and everything else that is not a waterskin, and
        // most of why a refill took as long as it did.
        //
        // run() is synchronous and returns when the job is done.
        int before = emptyContainers();
        new haven.automated.RefillWaterContainers(gui).run();
        int after = emptyContainers();
        status("Refill: " + before + " wanted water, " + after + " still do");
        if ((after > 0) && (after >= before)) {
            say("Upkeep: nothing got filled at '" + waterArea.name + "'.", Color.YELLOW);
            return false;
        }
        return true;
    }

    /** How far from the marked water a barrel may be and still be the one meant. */
    public double barrelSearchTiles = 12;

    /**
     * The nearest water barrel, or null if there is none in reach.
     *
     * A barrel with something other than water in it is still a barrel by
     * resource name, so the script does its own checking of the contents; this
     * only has to get the character close enough for it to look.
     */
    private Gob nearestBarrel() {
        Gob me = gui.map.player();
        if (me == null) return null;
        double reach = barrelSearchTiles * MCache.tilesz.x;
        Gob best = null;
        double bd = Double.MAX_VALUE;
        java.util.List<Gob> snap = new java.util.ArrayList<>();
        synchronized (gui.ui.sess.glob.oc) {
            for (Gob g : gui.ui.sess.glob.oc) snap.add(g);
        }
        for (Gob g : snap) {
            try {
                Resource res = g.getres();
                if (res == null || !res.name.startsWith("gfx/terobjs/barrel")) continue;
                double d = g.rc.dist(me.rc);
                if ((d < reach) && (d < bd)) { bd = d; best = g; }
            } catch (Loading ignored) {}
        }
        return best;
    }

    // ── Container census ─────────────────────────────────────────────────────

    /* Both delegate to WaterRefill so the number reported and the set actually
     * filled are produced by the same code — they disagreed before, which made
     * "11 belt containers" and "nothing got filled" both true at once. */

    /** How many carried containers currently want water. */
    public int emptyContainers() {
        return new WaterRefill(gui, steer).count();
    }

    /**
     * Is there anything left to drink?
     *
     * Deliberately the same reading GameUI.drink makes -- the same item names,
     * the same contents check -- so that "nothing on your hotbelt to drink"
     * and this answering false are always the same fact. Anything looser and
     * the bot goes for water while it is still carrying some, or sits on an
     * empty skin believing it has one.
     *
     * Note this is not the opposite of emptyContainers(): one skin empty out of
     * three is a container wanting water, but it is not being out of water.
     */
    public boolean hasWater() {
        try {
            java.util.List<WItem> containers = new java.util.ArrayList<>();
            for (Inventory i : gui.getAllInventories())
                containers.addAll(i.getItemsPartial("Waterskin", "Waterflask", "Kuksa", "Bucket", "glassjug"));
            haven.Equipory eq = gui.getequipory();
            if (eq != null) {
                for (int i = 6; i <= 7; i++) {
                    try {
                        if (eq.slots[i].item.res.get().basename().equals("bucket-water"))
                            containers.add(eq.slots[i]);
                    } catch (Loading | NullPointerException ignored) {}
                }
            }
            for (WItem wi : containers) {
                ItemInfo.Contents cont = wi.item.getcontents();
                if ((cont != null) && (cont.content != null) && "Water".equals(cont.content.name))
                    return true;
            }
        } catch (RuntimeException e) {
        }
        return false;
    }

    /** Where the empty containers are, so a zero count can be explained. */
    public String containerCensus() {
        return new WaterRefill(gui, steer).census();
    }

    /**
     * Belt contents only exist as widgets while the belt window is open, so a
     * closed belt makes its waterskins invisible to the refill code rather than
     * merely unreachable.
     */
    public boolean beltWindowOpen() {
        for (Widget w = gui.lchild; w != null; w = w.prev) {
            if (w instanceof GItem.ContentsWindow && ((GItem.ContentsWindow) w).myOwnEquipory)
                return true;
        }
        return false;
    }

    /**
     * Open equipped containers so their contents become visible.
     *
     * Requiring the player to leave their belt open by hand was never a real
     * limitation, just an unhandled step: the client already owns the window and
     * {@code wndshow(true)} opens it.
     *
     * Two routes, safest first. An item the client already knows is a container
     * has a {@code contentswnd} we can simply show — no server round-trip and no
     * side effects. Only if that finds nothing do we fall back to {@code iact},
     * and then only on items whose NAME says they're containers, because iact on
     * an arbitrary equipped item would use, eat or wield it.
     */
    public boolean openEquippedContainers() throws InterruptedException {
        haven.Equipory eq = gui.getequipory();
        if (eq == null) return false;
        boolean touched = false;

        for (WItem wi : eq.slots) {
            if (wi == null) continue;
            try {
                if (wi.item.contentswnd != null) {
                    wi.item.contentswnd.wndshow(true);
                    touched = true;
                }
            } catch (RuntimeException ignored) {
            }
        }
        if (touched) {
            Thread.sleep(250);
            if (beltWindowOpen()) return true;
        }

        for (WItem wi : eq.slots) {
            if (wi == null) continue;
            try {
                if (wi.item.contentswnd != null) continue;   // handled above
                String nm = wi.item.getname();
                if (nm == null) continue;
                String l = nm.toLowerCase();
                if (!(l.contains("belt") || l.contains("pouch")
                      || l.contains("sack") || l.contains("bindle")))
                    continue;
                wi.item.wdgmsg("iact", Coord.z, 0);
                touched = true;
                Thread.sleep(300);
            } catch (RuntimeException ignored) {
            }
        }
        if (touched) Thread.sleep(400);
        return beltWindowOpen();
    }

    public String beltHint() {
        return beltWindowOpen() ? "" : "  (no belt/pouch window — its containers can't be seen)";
    }


    // ── Food ─────────────────────────────────────────────────────────────────

    /**
     * Eat until energy reaches {@code target}, fetching from the marked food
     * area's container when nothing edible is to hand.
     */
    public boolean ensureEnergy(double target) throws InterruptedException {
        if (energy() >= target) return true;

        if (eatFromInventory(target)) return true;

        if (foodArea == null) {
            say("Upkeep: hungry and no Food area is set.", Color.YELLOW);
            return false;
        }
        status("Out of food — going to '" + foodArea.name + "'...");
        if (!goTo(foodArea)) {
            say("Upkeep: couldn't reach the food area.", Color.RED);
            return false;
        }
        if (!fetchFood()) {
            say("Upkeep: found no food at '" + foodArea.name + "'.", Color.RED);
            return false;
        }
        eatFromInventory(target);
        return energy() >= target;
    }

    /** Eat whatever edible things are already open to us. */
    private boolean eatFromInventory(double target) throws InterruptedException {
        for (int round = 0; round < MAX_ROUNDS; round++) {
            if (energy() >= target) return true;
            WItem food = anyFood();
            if (food == null) return false;
            double before = energy();
            status(String.format("Eating (energy %.0f%%)...", energy() * 100));
            FlowerMenu.setNextSelection("Eat");
            food.item.wdgmsg("iact", Coord.z, gui.ui.modflags());

            // Wait for the meter to move; a stomach that's full stops rising and
            // there's no point grinding through the whole larder.
            long deadline = System.currentTimeMillis() + EAT_TIMEOUT_MS;
            boolean moved = false;
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(200);
                if (energy() > before + 0.001) { moved = true; break; }
            }
            if (!moved) {
                say("Upkeep: eating stopped having an effect — stomach is probably full.",
                    Color.YELLOW);
                return energy() >= target;
            }
        }
        return energy() >= target;
    }

    /** First item in any open inventory that carries food information. */
    private WItem anyFood() {
        for (Inventory inv : gui.getAllInventories()) {
            for (Widget w = inv.child; w != null; w = w.next) {
                if (!(w instanceof WItem)) continue;
                WItem wi = (WItem) w;
                if (isFood(wi)) return wi;
            }
        }
        return null;
    }

    private static boolean isFood(WItem wi) {
        try {
            List<ItemInfo> info = wi.item.info();
            return ItemInfo.find(FoodInfo.class, info) != null;
        } catch (Loading l) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Open the nearest container in the food area and pull food out of it.
     *
     * @return true if anything edible ended up in our inventory.
     */
    private boolean fetchFood() throws InterruptedException {
        List<Gob> containers = containersInFoodArea();
        if (containers.isEmpty()) return false;

        status("Found " + containers.size() + " container(s) in '" + foodArea.name + "'");
        int n = 0;
        for (Gob c : containers) {
            n++;
            // WALK there first, and finish walking. Right-clicking from range
            // makes the server walk us over, but the next iteration's click then
            // redirects the character mid-stride — which is why this used to
            // sprint between containers opening almost none of them.
            status("Walking to container " + n + "/" + containers.size() + "...");
            if (!walkNear(c)) {
                status("Couldn't reach that container — trying the next");
                continue;
            }

            List<Inventory> before = gui.getAllInventories();
            status("Opening container " + n + "/" + containers.size() + "...");
            gui.map.wdgmsg("click", Coord.z, c.rc.floor(posres), 3, 0, 0,
                           (int) c.id, c.rc.floor(posres), 0, -1);

            Inventory opened = null;
            long deadline = System.currentTimeMillis() + OPEN_TIMEOUT_MS;
            while (System.currentTimeMillis() < deadline && opened == null) {
                Thread.sleep(200);
                for (Inventory inv : gui.getAllInventories()) {
                    if (!before.contains(inv)) { opened = inv; break; }
                }
            }
            if (opened == null) {
                status("That one didn't open — trying the next");
                continue;
            }

            int taken = 0;
            for (Widget w = opened.child; w != null; w = w.next) {
                if (!(w instanceof WItem)) continue;
                WItem wi = (WItem) w;
                if (!isFood(wi)) continue;
                wi.item.wdgmsg("transfer", Coord.z);
                taken++;
                Thread.sleep(150);
                if (taken >= 5) break;      // a few meals is plenty
            }
            closeWindowOf(opened);
            if (taken > 0) {
                status("Took " + taken + " item(s) of food");
                Thread.sleep(400);
                return true;
            }
            status("No food in that one — trying the next");
        }
        return false;
    }

    /** Walk to within interaction range of a gob and actually arrive. */
    private boolean walkNear(Gob g) throws InterruptedException {
        Gob me = gui.map.player();
        if (me != null && me.rc.dist(g.rc) <= MCache.tilesz.x * 2.5) return true;
        steer.arriveTolTiles = 2.5;
        Steersman.Result r = steer.walkTo(() -> g.rc);
        if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
        return r == Steersman.Result.ARRIVED;
    }

    /**
     * Things that actually open an inventory.
     *
     * Previously this accepted every gob under {@code gfx/terobjs/}, which is
     * fences, walls, trees, signs and litter as much as it is chests — so the
     * bot toured the scenery right-clicking it. Editable so an unusual storage
     * gob can be added without a rebuild.
     */
    public static final List<String> CONTAINER_NAMES = new ArrayList<>(List.of(
        "chest", "crate", "cupboard", "kist", "coffer", "box", "basket",
        "barrel", "larder", "cabinet", "wardrobe", "shelf", "rack",
        "table", "stockpile", "cauldron", "pot"));

    /**
     * Does this open an inventory?
     *
     * The canonical list first, then the words.
     *
     * {@link haven.automated.bot.Containers#STORES} comes from the client's own
     * container list and is exact; this class's {@link #CONTAINER_NAMES} is a
     * substring match over basenames, which is why it reaches things the
     * canonical list has never heard of — a table with food on it, a stockpile,
     * a cauldron — and also why it silently misses ones it should have: nothing
     * in it matches {@code stonecasket}, so a larder kept in caskets read as
     * empty and the bot went hungry beside it.
     *
     * The union is both halves doing what each is good at, and it means a
     * container the deposit side will happily fill is one the fetch side can
     * certainly open. Two readings of "is this a container" that disagree is
     * FRAMEWORK.md trap 24, and the way it shows up here is food going into a
     * crate and never coming out.
     */
    private static boolean isContainer(String rn) {
        if (rn == null || !rn.startsWith("gfx/terobjs/")) return false;
        if (haven.automated.bot.Containers.isStore(rn)) return true;
        String base = rn.substring(rn.lastIndexOf('/') + 1).toLowerCase();
        for (String n : CONTAINER_NAMES)
            if (base.contains(n)) return true;
        return false;
    }

    /** Containers inside the food area, nearest first. */
    private List<Gob> containersInFoodArea() {
        List<Gob> out = new ArrayList<>();
        haven.Area a = foodArea.tileArea();
        if (a == null) return out;
        haven.Area search = a.margin(SEARCH_MARGIN_TILES);
        Gob me = gui.map.player();
        for (Gob g : Utils.getAllGobs(gui)) {
            try {
                Resource res = g.getres();
                if (res == null || res.name == null) continue;
                if (!isContainer(res.name)) continue;
                if (!search.contains(g.rc.floor(MCache.tilesz))) continue;
                out.add(g);
            } catch (Loading ignored) {
            }
        }
        if (me != null)
            out.sort((x, y) -> Double.compare(x.rc.dist(me.rc), y.rc.dist(me.rc)));
        return out;
    }

    private void closeWindowOf(Inventory inv) {
        for (Widget w = inv.parent; w != null; w = w.parent) {
            if (w instanceof Window) {
                w.wdgmsg("close");
                return;
            }
        }
    }

    // ── Shared ───────────────────────────────────────────────────────────────

    /** Travel to a marked area through its grid anchor (works unloaded). */
    private boolean goTo(MarkedArea area) throws InterruptedException {
        steer.arriveTolTiles = 3;
        Steersman.Result r = steer.walkTo(() ->
            (gui.botAreaManager == null) ? area.centerWorld()
                                         : gui.botAreaManager.resolveCenter(area));
        if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
        return r == Steersman.Result.ARRIVED;
    }

    private static Coord2d tileCentre(Coord tc) {
        return new Coord2d((tc.x + 0.5) * MCache.tilesz.x, (tc.y + 0.5) * MCache.tilesz.y);
    }
}
