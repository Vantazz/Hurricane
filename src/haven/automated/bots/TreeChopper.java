package haven.automated.bots;

import haven.Coord;
import haven.Coord2d;
import haven.Coord3f;
import haven.FlowerMenu;
import haven.GameUI;
import haven.Gob;
import haven.IMeter;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Utils;
import haven.automated.areas.MarkedArea;
import haven.automated.movement.Cart;
import haven.automated.movement.MoveProfile;
import haven.automated.movement.Steersman;
import haven.automated.world.Traveller;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static haven.OCache.posres;

/**
 * Fells the trees in one marked area and carts the logs to another.
 *
 * The first bot written against the area framework, and shaped to be the
 * template for the rest: it holds no coordinates of its own. Both ends of the
 * job are {@link MarkedArea}s, re-resolved from their grid anchors on every use,
 * so it survives the coordinate re-anchoring a cave trip causes and the same
 * code works for any character and any patch of forest. Travel between the two
 * ends goes through {@link Traveller}, so level changes, doorways and hauling a
 * loaded cart through them are inherited rather than restated.
 *
 * <h2>The shape of the job</h2>
 *
 * Work is a priority order rather than a schedule, which is what keeps it
 * recoverable: whatever state the character is found in, the highest applicable
 * rule fires and the job continues. Put the thing in your hands down; empty the
 * cart if it is full; stow a log that is lying about; fell a tree. Stopped and
 * restarted halfway through, it picks up from wherever it actually is rather
 * than from where a state machine thought it was.
 *
 * <h2>Two rules that are not negotiable</h2>
 *
 * <b>Do not move while a tree is falling.</b> A felled tree kills whoever is
 * standing where it lands, and where it lands is away from the chopper. Standing
 * still is therefore safe by construction and walking is not — so between the
 * chop and the logs appearing this issues no movement of any kind, not to line
 * up the next tree and not to fetch a log that has already dropped. It is the
 * one place where doing nothing is the whole of the correct behaviour.
 *
 * <b>Hands do one thing at a time.</b> Pulling a cart and carrying a log are the
 * same pair of hands, so the cart is put down before any log is touched and
 * picked back up before any travel. Every failure to respect that reads, in
 * game, as an action that silently does nothing.
 */
public class TreeChopper implements Runnable {
    /** Trees, logs and stumps all live under this prefix. */
    private static final String TREE_PREFIX = "gfx/terobjs/trees/";
    /** Felled trunk left by a murkwood; not a normal log, so left alone. */
    private static final String OLD_TRUNK = "gfx/terobjs/trees/oldtrunk";

    /** How many logs go in the cart before it is worth a trip. */
    public int cartLoad = 6;
    /** Logs land outside the marked area when a tree falls outward. */
    private static final int LOG_MARGIN_TILES = 12;
    /** Close enough to interact; the server walks the last stretch itself. */
    private static final double APPROACH_TILES = 3;
    /** Close enough to stow into, without needing to be exact. */
    private static final double CART_REACH_TILES = 2.5;
    /** Chopping is slow — a big tree with a poor axe takes a while. */
    private static final long CHOP_TIMEOUT_MS = 180_000;
    private static final long LIFT_TIMEOUT_MS = 15_000;
    /** How long a felled tree may take to turn into logs. */
    private static final long FALL_TIMEOUT_MS = 20_000;
    /** Below this stamina, chopping stops making progress. */
    private static final double MIN_STAMINA = 0.25;
    /** Carrying pose. */
    private static final String CARRY_POSE = "banzai";
    /** Spacing between delivered logs, in tiles. Two, because a log is longer
     *  than a tile and stacking them on one spot blocks the next approach. */
    private static final double STACK_SPACING_TILES = 2.0;

    public final GameUI gui;
    public MarkedArea chopArea, dropArea;
    /** Flower-menu option used to fell a tree. Exposed because a mismatch here
     *  silently cancels the menu, and it's cheaper to retype than to rebuild. */
    public String chopOption = "Chop";
    public Consumer<String> statusSink = null;

    private volatile boolean stop = false;
    private Steersman steer;
    private Traveller travel;
    /** The cart we are working with, once we have hold of one. */
    private long cartId = 0;
    /** Logs put in the cart since it was last emptied. Counted rather than read
     *  off the cart: what is on a cart is a set of meshes, not a list. */
    private int inCart = 0;
    /** Trees and logs that would not cooperate — out of reach, no axe, gone.
     *  Skipped so one bad object cannot loop the bot forever. */
    private final Set<Long> failed = new HashSet<>();
    private int chopped = 0, delivered = 0;

    public TreeChopper(GameUI gui, MarkedArea chopArea, MarkedArea dropArea) {
        this.gui = gui;
        this.chopArea = chopArea;
        this.dropArea = dropArea;
    }

    public void halt() {
        stop = true;
    }

    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
    }

    private void say(String s, Color c) {
        gui.msg(s, c);
        status(s);
    }

    private void check() throws InterruptedException {
        if (stop || Thread.interrupted()) throw new InterruptedException();
    }

    // ── Main loop ────────────────────────────────────────────────────────────

    public void run() {
        if (chopArea == null || dropArea == null) {
            gui.error("Tree Chopper: pick both a chop area and a delivery area first.");
            return;
        }
        steer = new Steersman(gui);
        steer.statusSink = this::status;
        travel = new Traveller(gui, gui.botAreaManager.world(), steer);
        travel.statusSink = this::status;
        say("Tree Chopper: starting.", Color.WHITE);

        try {
            while (!stop && !Thread.interrupted()) {
                // Finish what is in our hands first. Anything else leaves a log
                // held through a walk, a chop, or a shutdown.
                if (placing()) { finishPlacing(); continue; }
                if (carrying()) { if (!handleCarried()) break; continue; }

                if (inCart >= cartLoad) { if (!deliverLoad()) break; continue; }

                // Everything below happens at the trees.
                if (!atArea(chopArea, LOG_MARGIN_TILES)) {
                    status("Travelling to the chop area...");
                    if (!goTo(chopArea)) {
                        say("Tree Chopper: couldn't reach the chop area.", Color.RED);
                        break;
                    }
                    continue;
                }

                Gob log = nearestLog();
                if (log != null) { if (!collect(log)) break; continue; }

                Gob tree = nearestTree();
                if (tree != null) { if (!chop(tree)) break; continue; }

                // Nothing left standing and nothing left lying about.
                if (inCart > 0) { if (!deliverLoad()) break; continue; }
                say("Tree Chopper: area cleared — " + chopped + " trees felled, "
                    + delivered + " logs delivered.", Color.GREEN);
                return;
            }
        } catch (InterruptedException e) {
            status("Stopped.");
        } catch (Throwable t) {
            gui.error("Tree Chopper: " + t);
            t.printStackTrace();
        } finally {
            stopMoving();
        }
        if (stop) say("Tree Chopper: stopped (" + chopped + " felled, "
            + delivered + " delivered).", Color.WHITE);
    }

    /**
     * We are holding a log. Where does it belong?
     *
     * Standing in the delivery area it goes on the ground; anywhere else it goes
     * in the cart. Asked in that order because arriving at the delivery area
     * still holding one is the normal end of the unloading loop, and putting it
     * back in the cart there would be a circle.
     */
    private boolean handleCarried() throws InterruptedException {
        if (atArea(dropArea, 0)) return placeCarried();
        return stow();
    }

    // ── Felling ──────────────────────────────────────────────────────────────

    /** @return false to end the run. */
    private boolean chop(Gob tree) throws InterruptedException {
        if (stamina() < MIN_STAMINA) {
            say("Tree Chopper: out of stamina — stopping.", Color.YELLOW);
            return false;
        }
        long id = tree.id;
        String name = shortName(tree);

        // Hands free before the axe comes out.
        if (towing() && !setCartDown()) return true;

        status("Walking to a " + name + "...");
        if (!walkTo(() -> {
            Gob g = gob(id);
            return (g == null) ? null : g.rc;
        }, APPROACH_TILES)) {
            failed.add(id);
            say("Tree Chopper: couldn't reach a " + name + " — skipping it.", Color.YELLOW);
            return true;
        }
        if (gob(id) == null) return true;               // someone else felled it

        status("Chopping a " + name + "...");
        clearHand();
        FlowerMenu.setNextSelection(chopOption);
        rightClick(tree);

        long deadline = System.currentTimeMillis() + CHOP_TIMEOUT_MS;
        boolean everWorked = false;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (gob(id) == null) {
                chopped++;
                say("Tree Chopper: felled a " + name + " (" + chopped + ").", Color.WHITE);
                awaitLogs();
                return true;
            }
            if (working()) everWorked = true;
            if (stamina() < MIN_STAMINA) {
                say("Tree Chopper: out of stamina — stopping.", Color.YELLOW);
                return false;
            }
            Thread.sleep(250);
        }

        failed.add(id);
        if (!everWorked) {
            say("Tree Chopper: nothing happened when chopping — is an axe equipped, "
                + "and is \"" + chopOption + "\" the right menu option?", Color.RED);
            return false;                               // systematic; don't grind
        }
        say("Tree Chopper: gave up on a " + name + " — skipping it.", Color.YELLOW);
        return true;
    }

    /**
     * Stand absolutely still until the tree has finished falling.
     *
     * The trunk lands away from whoever chopped it, so the spot we are already
     * standing in is the one spot known to be safe — and it stays safe only for
     * as long as we stay in it. Every alternative here is a way of dying: walking
     * to the log that has just dropped, edging towards the next tree, even
     * letting the previous walk coast to its destination. So no click is issued,
     * and the walker is told to stop in case one was still in flight.
     *
     * Waiting on the logs rather than on a fixed delay because the fall takes as
     * long as it takes; the delay afterwards is for the rest of them, since they
     * do not all arrive in the same instant.
     */
    private void awaitLogs() throws InterruptedException {
        stopMoving();
        long deadline = System.currentTimeMillis() + FALL_TIMEOUT_MS;
        int seen = logsNear().size();
        while (System.currentTimeMillis() < deadline) {
            check();
            if (logsNear().size() > seen) break;
            Thread.sleep(200);
        }
        Thread.sleep(1500);                             // the stragglers
    }

    // ── Loading ──────────────────────────────────────────────────────────────

    /** Walk to a log on the ground and pick it up. */
    private boolean collect(Gob log) throws InterruptedException {
        long id = log.id;
        if (towing() && !setCartDown()) return true;

        status("Walking to a log...");
        if (!walkTo(() -> {
            Gob g = gob(id);
            return (g == null) ? null : g.rc;
        }, APPROACH_TILES)) {
            failed.add(id);
            say("Tree Chopper: couldn't reach a log — skipping it.", Color.YELLOW);
            return true;
        }
        Gob cur = gob(id);
        if (cur == null) return true;

        status("Lifting a log...");
        clearHand();
        gui.wdgmsg("act", "carry");
        leftClick(cur);
        if (!awaitCarry(true, LIFT_TIMEOUT_MS)) {
            failed.add(id);
            say("Tree Chopper: couldn't lift a log — skipping it.", Color.YELLOW);
            return true;
        }
        return true;
    }

    /** Put the log we are carrying into the cart. */
    private boolean stow() throws InterruptedException {
        Gob cart = cart();
        if (cart == null) {
            say("Tree Chopper: no cart in sight to load.", Color.RED);
            return false;
        }
        long id = cart.id;
        if (dist(cart) > CART_REACH_TILES * MCache.tilesz.x) {
            status("Carrying a log to the cart...");
            if (!walkTo(() -> {
                Gob g = gob(id);
                return (g == null) ? null : g.rc;
            }, CART_REACH_TILES)) {
                say("Tree Chopper: couldn't get the log to the cart.", Color.RED);
                return false;
            }
        }
        Gob now = gob(id);
        if (now == null) return true;
        rightClick(now);
        if (!awaitCarry(false, LIFT_TIMEOUT_MS)) {
            say("Tree Chopper: the cart wouldn't take the log — is it full?", Color.YELLOW);
            return false;
        }
        inCart++;
        status("Cart: " + inCart + "/" + cartLoad + " logs.");
        return true;
    }

    // ── Delivery ─────────────────────────────────────────────────────────────

    /**
     * Take the load to the delivery area and stack it.
     *
     * The cart comes with us, which means picking it back up first: everything
     * up to this point has been done with it parked, and travelling without it
     * would arrive with nothing to unload.
     */
    private boolean deliverLoad() throws InterruptedException {
        if (!towing() && !pickCartUp()) {
            say("Tree Chopper: couldn't pick the cart back up.", Color.RED);
            return false;
        }
        status("Hauling " + inCart + " logs to the delivery area...");
        if (!goTo(dropArea)) {
            say("Tree Chopper: couldn't reach the delivery area.", Color.RED);
            return false;
        }
        if (towing() && !setCartDown()) return false;

        // Take them off one at a time. Each one is carried to its own spot and
        // put down there, so the loop empties the cart and stacks it in one
        // pass rather than piling everything at the tailgate first.
        int guard = cartLoad + 4;
        while (inCart > 0 && guard-- > 0) {
            check();
            if (!takeFromCart()) break;
            if (!placeCarried()) return false;
        }
        if (inCart > 0) {
            say("Tree Chopper: couldn't empty the cart — " + inCart + " left in it.",
                Color.YELLOW);
            inCart = 0;                                 // don't loop on it
        }
        status("Delivered " + delivered + " logs. Heading back.");
        if (!pickCartUp()) {
            say("Tree Chopper: couldn't pick the cart back up.", Color.RED);
            return false;
        }
        return goTo(chopArea);
    }

    /**
     * Lift one log back out of the cart.
     *
     * A cart's load is drawn as part of the cart, not as objects of its own, so
     * there is no id to aim at and a plain right-click on the cart picks up the
     * CART. The click therefore has to go through the renderer's hit test, which
     * is the only thing that knows which mesh is under a given point — the same
     * route a human click takes.
     *
     * Sampled up the face of the cart because that is where a load sits, and the
     * topmost hit is the one nearest the top of the pile.
     */
    private boolean takeFromCart() throws InterruptedException {
        Gob cart = cart();
        if (cart == null) return false;
        long id = cart.id;
        if (dist(cart) > CART_REACH_TILES * MCache.tilesz.x
            && !walkTo(() -> {
                Gob g = gob(id);
                return (g == null) ? null : g.rc;
            }, CART_REACH_TILES))
            return false;

        Gob now = gob(id);
        if (now == null) return false;
        clearHand();
        status("Taking a log off the cart...");
        for (int up = 0; up <= 40 && !stop; up += 8) {
            check();
            Coord sc = screen(now, up);
            if (sc == null) continue;
            gui.map.clickAt(sc, 3);
            if (awaitCarry(true, 1200)) { inCart--; return true; }
        }
        return false;
    }

    /**
     * Put the carried log down where we want it, rather than where we stand.
     *
     * Right-clicking a held object asks the server for free placement, which it
     * answers by handing the client a ghost to position. Until that ghost exists
     * there is nothing to place, and once it does the placement is a message
     * with a position in it — so this waits for the one and then sends the
     * other, instead of clicking the ground and hoping.
     */
    private boolean placeCarried() throws InterruptedException {
        Coord2d spot = stackSpot();
        if (spot == null) {
            say("Tree Chopper: delivery area isn't resolvable.", Color.RED);
            return false;
        }
        // Near enough that the ghost lands where it is told.
        if (dist2(spot) > 6 * MCache.tilesz.x) {
            final Coord2d to = spot;
            status("Carrying a log to its spot...");
            if (!walkTo(() -> to, 3)) return false;
            spot = stackSpot();
            if (spot == null) return false;
        }

        Gob held = heldLog();
        if (held != null && !placing()) {
            rightClick(held);
            long deadline = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < deadline && !placing()) {
                check();
                Thread.sleep(100);
            }
        }
        if (!placing()) {
            // No ghost: the server would not free-place it. Putting it down
            // where we stand still empties our hands and still counts as
            // delivered — it is only untidy, and untidy beats stuck.
            gui.map.wdgmsg("click", Coord.z, spot.floor(posres), 1, 0);
        } else {
            gui.map.wdgmsg("place", spot.floor(posres), 0, 1, 0);
        }
        if (!awaitCarry(false, LIFT_TIMEOUT_MS)) {
            say("Tree Chopper: couldn't put the log down.", Color.RED);
            return false;
        }
        delivered++;
        status("Delivered " + delivered + " logs.");
        return true;
    }

    /** Finish a placement that was already in progress when we looked. */
    private void finishPlacing() throws InterruptedException {
        Coord2d spot = stackSpot();
        if (spot == null) spot = here();
        if (spot != null) gui.map.wdgmsg("place", spot.floor(posres), 0, 1, 0);
        Thread.sleep(400);
    }

    /**
     * The next place to put a log.
     *
     * A lattice at the load's own spacing, filled in reading order and skipping
     * anything already occupied, which packs the area without ever needing to
     * know what is already in it beyond "is this square taken". Logs all go down
     * on the same heading, so they lie in rows rather than a heap.
     */
    private Coord2d stackSpot() {
        haven.Area a = dropArea.tileArea();
        if (a == null) return null;
        List<Gob> logs = logsNear();
        double step = STACK_SPACING_TILES;
        for (double y = a.ul.y + 0.5; y <= a.br.y; y += step) {
            for (double x = a.ul.x + 0.5; x <= a.br.x; x += step) {
                Coord2d w = new Coord2d(x * MCache.tilesz.x, y * MCache.tilesz.y);
                boolean taken = false;
                for (Gob g : logs) {
                    if (g.rc.dist(w) < STACK_SPACING_TILES * MCache.tilesz.x * 0.75) {
                        taken = true;
                        break;
                    }
                }
                if (!taken) return w;
            }
        }
        return dropArea.centerWorld();                  // full: pile it up
    }

    // ── The cart ─────────────────────────────────────────────────────────────

    private boolean towing() {
        try {
            return MoveProfile.detect(gui).cart != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The cart we are working with: the one in hand, else the one we have been
     *  using, else the nearest one there is. */
    private Gob cart() {
        try {
            Cart c = MoveProfile.detect(gui).cart;
            if (c != null) { cartId = c.gobId; return gob(cartId); }
        } catch (RuntimeException ignored) {
        }
        Gob known = (cartId == 0) ? null : gob(cartId);
        if (known != null) return known;
        Gob me = gui.map.player();
        if (me == null) return null;
        Gob best = null;
        double bestD = Double.MAX_VALUE;
        for (Gob g : Utils.getAllGobs(gui)) {
            String rn = resName(g);
            if (rn == null || !rn.startsWith("gfx/terobjs/vehicle/")) continue;
            double d = g.rc.dist(me.rc);
            if (d < bestD) { bestD = d; best = g; }
        }
        if (best != null) cartId = best.id;
        return best;
    }

    private boolean setCartDown() throws InterruptedException {
        Gob c = cart();
        if (c == null) return true;
        status("Setting the cart down...");
        Cart.lift(gui, c);                              // the same action both ways
        long deadline = System.currentTimeMillis() + LIFT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (!towing()) return true;
            Thread.sleep(150);
        }
        say("Tree Chopper: couldn't put the cart down.", Color.YELLOW);
        return false;
    }

    private boolean pickCartUp() throws InterruptedException {
        if (towing()) return true;
        Gob c = cart();
        if (c == null) return false;
        long id = c.id;
        if (dist(c) > CART_REACH_TILES * MCache.tilesz.x
            && !walkTo(() -> {
                Gob g = gob(id);
                return (g == null) ? null : g.rc;
            }, CART_REACH_TILES))
            return false;
        Gob now = gob(id);
        if (now == null) return false;
        status("Picking the cart up...");
        Cart.lift(gui, now);
        long deadline = System.currentTimeMillis() + LIFT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (towing()) return true;
            Thread.sleep(150);
        }
        return false;
    }

    // ── Travel ───────────────────────────────────────────────────────────────

    /** Cross the world to an area, doorways and all. */
    private boolean goTo(MarkedArea area) throws InterruptedException {
        Traveller.Result r = travel.travelTo(area);
        if (r == Traveller.Result.ARRIVED) return true;
        return false;
    }

    private boolean walkTo(java.util.function.Supplier<Coord2d> target, double tolTiles)
            throws InterruptedException {
        steer.arriveTolTiles = tolTiles;
        Steersman.Result r = steer.walkTo(target);
        if (r == Steersman.Result.ARRIVED) return true;
        if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
        return false;
    }

    private void stopMoving() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            if (me != null && me.getattr(haven.Moving.class) != null)
                gui.map.wdgmsg("gk", 27);
        } catch (RuntimeException ignored) {
        }
    }

    private boolean atArea(MarkedArea area, int margin) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return false;
        haven.Area a = area.tileArea();
        if (a == null) return false;                    // not resolved = not here
        return a.margin(margin).contains(me.rc.floor(MCache.tilesz));
    }

    // ── World queries ────────────────────────────────────────────────────────

    private static boolean isTree(String rn) {
        return rn.startsWith(TREE_PREFIX)
            && !rn.endsWith("log") && !rn.endsWith("stump") && !rn.equals(OLD_TRUNK);
    }

    private static boolean isLog(String rn) {
        return rn.startsWith(TREE_PREFIX) && rn.endsWith("log");
    }

    private Gob nearestTree() {
        haven.Area a = chopArea.tileArea();
        return (a == null) ? null : nearest(TreeChopper::isTree, a);
    }

    private Gob nearestLog() {
        haven.Area a = chopArea.tileArea();
        return (a == null) ? null : nearest(TreeChopper::isLog, a.margin(LOG_MARGIN_TILES));
    }

    /** The log we are carrying, which is still a gob and still where we are. */
    private Gob heldLog() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        Gob best = null;
        double bestD = MCache.tilesz.x;
        for (Gob g : Utils.getAllGobs(gui)) {
            String rn = resName(g);
            if (rn == null || !isLog(rn)) continue;
            double d = g.rc.dist(me.rc);
            if (d < bestD) { bestD = d; best = g; }
        }
        return best;
    }

    private List<Gob> logsNear() {
        List<Gob> out = new ArrayList<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            String rn = resName(g);
            if (rn != null && isLog(rn)) out.add(g);
        }
        return out;
    }

    private interface NameTest { boolean ok(String rn); }

    private Gob nearest(NameTest test, haven.Area area) {
        Gob me = gui.map.player();
        if (me == null) return null;
        Gob best = null;
        double bestD = Double.MAX_VALUE;
        for (Gob g : Utils.getAllGobs(gui)) {
            if (failed.contains(g.id)) continue;
            String rn = resName(g);
            if (rn == null || !test.ok(rn)) continue;
            if (!area.contains(g.rc.floor(MCache.tilesz))) continue;
            double d = g.rc.dist(me.rc);
            if (d < bestD) { bestD = d; best = g; }
        }
        return best;
    }

    private static String resName(Gob g) {
        try {
            Resource res = g.getres();
            return (res == null) ? null : res.name;
        } catch (Loading l) {
            return null;
        }
    }

    private Gob gob(long id) {
        try {
            return gui.ui.sess.glob.oc.getgob(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String shortName(Gob g) {
        String n = resName(g);
        if (n == null) return "tree";
        int i = n.lastIndexOf('/');
        return (i < 0) ? n : n.substring(i + 1);
    }

    private Coord2d here() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        return (me == null) ? null : me.rc;
    }

    private double dist(Gob g) {
        Coord2d h = here();
        return (h == null || g == null) ? Double.MAX_VALUE : g.rc.dist(h);
    }

    private double dist2(Coord2d c) {
        Coord2d h = here();
        return (h == null || c == null) ? Double.MAX_VALUE : c.dist(h);
    }

    /** Where a point a little above a gob lands on screen, or null if it is not
     *  on screen at all. */
    private Coord screen(Gob g, int up) {
        try {
            Coord3f p = gui.map.screenxf(g.rc);
            if (p == null) return null;
            Coord c = new Coord((int) p.x, (int) p.y - up);
            if (c.x < 0 || c.y < 0 || c.x >= gui.map.sz.x || c.y >= gui.map.sz.y)
                return null;
            return c;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── Character state ──────────────────────────────────────────────────────

    private boolean carrying() {
        Gob me = (gui.map == null) ? null : gui.map.player();
        try {
            return me != null && me.getPoses().contains(CARRY_POSE);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean placing() {
        try {
            return gui.map != null && gui.map.placingItem();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private boolean awaitCarry(boolean want, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (carrying() == want) return true;
            Thread.sleep(100);
        }
        return false;
    }

    private boolean working() {
        if (gui.prog != null) return true;
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return false;
        try {
            Set<String> poses = me.getPoses();
            return poses.contains("treechop") || poses.contains("chopping")
                || poses.contains("pickan");
        } catch (RuntimeException e) {
            return false;
        }
    }

    private double stamina() {
        try {
            IMeter.Meter m = gui.getmeter("stam", 0);
            return (m == null) ? 1.0 : m.a;
        } catch (RuntimeException e) {
            return 1.0;
        }
    }

    private void clearHand() {
        try {
            if (gui.vhand != null) gui.vhand.item.wdgmsg("drop", Coord.z);
        } catch (RuntimeException ignored) {
        }
    }

    private void rightClick(Gob g) {
        gui.map.wdgmsg("click", Coord.z, g.rc.floor(posres), 3, 0, 0,
                       (int) g.id, g.rc.floor(posres), 0, -1);
    }

    private void leftClick(Gob g) {
        gui.map.wdgmsg("click", Coord.z, g.rc.floor(posres), 1, 0, 0,
                       (int) g.id, g.rc.floor(posres), 0, -1);
    }
}
