package haven.automated.movement;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.MCache;
import haven.MapView;
import haven.MiniMap;
import haven.Widget;

import java.awt.Color;
import java.util.List;

/**
 * Press a key, walk to what the mouse is pointing at — with the framework's own
 * walker.
 *
 * An ordinary left-click on the ground is <b>a straight run at the spot with no
 * routing whatever</b>, the single most important fact about this game's
 * protocol and the thing most of FRAMEWORK.md is downstream of. Click across a
 * stream and the character walks into the bank and stops; click past a boulder
 * and they shoulder it. The client's own ctrl+shift pathfinder helps, but only
 * inside a local grid of about forty tiles.
 *
 * This is the {@link Steersman} — the walker every bot in this tree uses, which
 * plans around collision boxes read from the same layers {@code Shift+B} draws,
 * keeps its distance from animals, and re-plans as the map streams in — made
 * available to a person, on a key.
 *
 * <h2>A press, not a mode</h2>
 *
 * It was a toggle first, which meant it had to intercept ordinary left-clicks to
 * be useful, and that is the wrong trade: it quietly changes what every click in
 * the game means for as long as it is on, and the good route is wanted for maybe
 * one walk in twenty. A press asks for it exactly when it is wanted and leaves
 * the mouse alone the rest of the time. Pressing again while walking stops.
 *
 * Point at the ground, or at the minimap — the minimap is the better half of
 * this, since pointing at somewhere half a map away is precisely the walk that
 * an unrouted click cannot do.
 *
 * <h2>Not a bot, and deliberately so</h2>
 *
 * It routes and it steers, and that is all. It will not flee, kite, dive into a
 * cave or hearth home; everything in {@link haven.automated.bot.Safety} is
 * deliberately not called. Surprising the player who is holding the mouse is
 * worse than stopping and saying why. That line is why this lives in
 * {@code movement/} and not in {@code bots/}.
 *
 * <h2>Carts and boats need no code here</h2>
 *
 * {@link Steersman} re-asks {@link MoveProfile#detect} on every planning pass
 * and hands a cart to {@link CartSolve} itself, so a walk while towing is
 * planned at the load's width and a walk while afloat is planned over water —
 * by the same reading every bot uses. What this adds is only what a person needs
 * on top: an arrival tolerance that matches the rig, an aim that means the water
 * beside the beach when the beach is unreachable, and a failure that says which
 * of the three worlds it failed in.
 */
public class WalkHere {
    /**
     * Destination and thread under one lock.
     *
     * A quick double-press can otherwise interleave a stop with a start and
     * leave two walkers steering one character, which reads as the character
     * stuttering between two destinations and is very hard to see as a race.
     */
    private static final Object lock = new Object();
    private static Thread thread = null;
    private static Coord2d dest = null;
    /**
     * Bumped on every new destination.
     *
     * A walker whose generation is stale exits quietly rather than reporting a
     * result for a walk that has already been superseded — otherwise pressing
     * again somewhere better produces "no way through there" about the place you
     * changed your mind about.
     */
    private static int generation = 0;

    private WalkHere() {}

    /** Where it is heading, or null when idle. */
    public static Coord2d destination() {
        synchronized (lock) { return dest; }
    }

    public static boolean walking() {
        synchronized (lock) { return thread != null && thread.isAlive(); }
    }

    // ── The key ──────────────────────────────────────────────────────────────

    /**
     * What the action button does: walk to whatever the mouse is over.
     *
     * Pressed while already walking, it stops instead. One key for both is
     * worth more than two keys for one each — the moment you want to cancel is
     * the moment you are watching the character go somewhere wrong, which is not
     * a moment for remembering a second binding.
     */
    public static void goToCursor(GameUI gui) {
        if (gui == null || gui.ui == null) return;
        if (walking()) {
            stop();
            gui.msg("Walk Here: stopped.", Color.WHITE);
            return;
        }
        // The minimap first. It is cheap and synchronous, and a cursor over the
        // minimap is also "over the map view" as far as bounds go on some
        // layouts — asking the map first would answer about the ground behind
        // the minimap rather than the place being pointed at.
        Coord2d far = fromMinimap(gui);
        if (far != null) { go(gui, far); return; }
        if (fromMapView(gui)) return;
        gui.msg("Walk Here: point at the ground or the minimap first.", Color.YELLOW);
    }

    /**
     * Terrain-pick the ground under the cursor.
     *
     * The same GPU pick a normal click uses, and like a click it answers
     * asynchronously — so this reports only whether the cursor was over the map
     * at all. Whether that pixel turned out to be ground is settled later, in
     * the callback.
     */
    private static boolean fromMapView(GameUI gui) {
        MapView mv = gui.map;
        if (mv == null || !shown(mv)) return false;
        Coord local = mv.rootxlate(gui.ui.mc);
        if (local.x < 0 || local.y < 0 || local.x >= mv.sz.x || local.y >= mv.sz.y)
            return false;
        mv.new Maptest(local) {
            protected void hit(Coord pc, Coord2d mc) { go(gui, mc); }

            protected void nohit(Coord pc) {
                gui.msg("Walk Here: that isn't ground.", Color.YELLOW);
            }
        }.run();
        return true;
    }

    /**
     * Where on the world the cursor is pointing on a minimap, or null.
     *
     * Every minimap in the interface is asked rather than one named field:
     * there is the corner map and there is the big map window, they are the same
     * widget, and a rule written against whichever one somebody had open when
     * this was written is a rule that fails on the other.
     *
     * Only the segment the session is on can be walked to. Segments are separate
     * coordinate sheets with no geometric relation to each other — a cave and
     * the surface — so a point on another one is not a place this character can
     * be sent, however confidently it can be drawn.
     */
    private static Coord2d fromMinimap(GameUI gui) {
        try {
            for (MiniMap mm : gui.ui.root.children(MiniMap.class)) {
                if (!shown(mm)) continue;
                Coord local = mm.rootxlate(gui.ui.mc);
                if (local.x < 0 || local.y < 0 || local.x >= mm.sz.x
                    || local.y >= mm.sz.y) continue;
                MiniMap.Location at = mm.xlate(local);
                MiniMap.Location sess = mm.sessloc;
                if (at == null || sess == null || at.seg != sess.seg) continue;
                return at.tc.sub(sess.tc).mul(MCache.tilesz).add(MCache.tilesz.div(2));
            }
        } catch (RuntimeException e) {
        }
        return null;
    }

    /** Visible, and so is everything it hangs off. A widget inside a closed
     *  window still has a position, and would otherwise answer for it. */
    private static boolean shown(Widget w) {
        for (Widget p = w; p != null; p = p.parent)
            if (!p.visible) return false;
        return true;
    }

    // ── Walking ──────────────────────────────────────────────────────────────

    /**
     * Head for a world coordinate, replacing whatever was already asked for.
     *
     * Returns immediately. The walk runs on its own thread, because every part
     * of it blocks — on a route search, on the character actually moving — and
     * this is reached from the UI thread.
     */
    public static void go(GameUI gui, Coord2d wc) {
        if (gui == null || wc == null) return;
        final int myGen;
        synchronized (lock) {
            // Interrupt the old walker and let it die in its own time. Never
            // joined: a keypress must not block behind a walker mid-sleep.
            if (thread != null && thread.isAlive()) thread.interrupt();
            dest = wc;
            myGen = ++generation;
            thread = new Thread(() -> run(gui, wc, myGen), "WalkHere");
            thread.setDaemon(true);
            thread.start();
        }
    }

    /**
     * Stop because the player has just told the character to do something else.
     *
     * Not politeness — necessity. The walker keeps issuing steps of its own for
     * as long as it is running, so a click meaning "go there instead" is
     * overruled a tenth of a second later by a walker that has not been told
     * anything changed. From outside that reads as the character fighting the
     * mouse, and there is nothing on screen to say what it is fighting with.
     * The client stops its own pathfinder and its checkpoint manager on a click
     * for exactly this reason; this joins them.
     *
     * Safe against stopping itself: the walker's steps go straight to the server
     * as widget messages and never come back through the mouse path this is
     * called from.
     *
     * @return whether there was anything to stop, so a caller can stay quiet
     *         when there was not.
     */
    public static boolean stopIfWalking(GameUI gui) {
        if (!walking()) return false;
        stop();
        if (gui != null) gui.msg("Walk Here: cancelled.", Color.WHITE);
        return true;
    }

    /** Stop where we are. */
    public static void stop() {
        synchronized (lock) {
            if (thread != null && thread.isAlive()) thread.interrupt();
            thread = null;
            dest = null;
            generation++;
        }
    }

    /**
     * How close counts as arrived, on foot, hauling, and afloat.
     *
     * One number cannot serve all three. A person pointing at the ground means
     * <em>there</em>, so on foot this is tight. But a towed cart settles a
     * distance behind whoever is pulling it and a hull carries its own momentum,
     * so demanding the same precision of either asks for something the mechanic
     * does not offer: the walker closes to as near as it can get, cannot get
     * nearer, and reports being stuck from a character standing on the spot.
     */
    public static double footTol = 1.0;
    public static double cartTol = 2.5;
    public static double boatTol = 3.0;

    private static double tolFor(MoveProfile p) {
        if (p == null) return footTol;
        if (p.cart != null) return cartTol;
        if (p.afloat) return boatTol;
        return footTol;
    }

    private static void run(GameUI gui, Coord2d wc, int myGen) {
        Steersman steer = new Steersman(gui);
        MoveProfile at = MoveProfile.ON_FOOT;
        try {
            at = MoveProfile.detect(gui);
        } catch (RuntimeException e) {
        }
        steer.arriveTolTiles = tolFor(at);
        announce(gui, at);

        // Afloat, a click on the beach is a click on a wall.
        //
        // Water is the floor and land is the wall, so the shore just pointed at
        // is not somewhere a boat can be — and the honest reading of the gesture
        // is "take me over there", not "refuse". So the aim moves to the water
        // nearest what was pointed at.
        //
        // Nearest over the WATER, not nearest by distance. The tile a ruler
        // picks is frequently on the far side of a sandbank, and a boat sent at
        // it spends the afternoon grinding against the bank it cannot cross.
        // Waters.flood walks outward over sailable tiles from where the boat
        // actually is, so everything it returns is somewhere the boat can get.
        final Coord2d aim = at.afloat ? afloatAim(gui, wc) : wc;
        if (aim != wc && current(myGen)) {
            gui.msg("Walk Here: that's dry land — sailing to the water beside it.",
                    Color.WHITE);
        }

        try {
            Steersman.Result r = steer.walkTo(() -> {
                // Called once per planning pass, which makes it the one place
                // that sees the rig change mid-walk — the player lets go of the
                // cart, or steps out of the boat. Re-asking here keeps the
                // arrival tolerance matched to what is actually being moved,
                // instead of to whatever was true when the key was pressed.
                steer.arriveTolTiles = tolFor(steer.profile());
                return aim;
            });
            if (!current(myGen)) return;                // a newer press won
            switch (r) {
                case ARRIVED:
                case INTERRUPTED:
                case NO_PLAYER:
                    break;      // arriving, being stopped and zoning all need no words
                case UNREACHABLE:
                    // Which world it could not find a way through matters, and
                    // is the first thing anyone asks. Afloat that sentence means
                    // "not connected by water"; hauling it usually means the
                    // cart will not fit through a gap the character would.
                    gui.msg("Walk Here: no way through to there" + inWhat(steer)
                            + ".", Color.YELLOW);
                    break;
                case STUCK:
                    gui.msg("Walk Here: there is a way, but I can't make progress "
                            + "along it" + inWhat(steer) + ".", Color.YELLOW);
                    break;
                default:
                    gui.msg("Walk Here: " + r, Color.YELLOW);
                    break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();         // superseded, or stopped
        } catch (Exception e) {
            if (current(myGen)) gui.error("Walk Here failed: " + e);
        } finally {
            synchronized (lock) {
                if (myGen == generation) {
                    thread = null;
                    dest = null;
                }
            }
        }
    }

    private static boolean current(int myGen) {
        synchronized (lock) { return myGen == generation; }
    }

    // ── Reading the rig ──────────────────────────────────────────────────────

    /**
     * Say what is being moved, when it is not simply a person.
     *
     * Nothing here decides anything — {@link MoveProfile#detect} already did,
     * and {@link Steersman} re-asks it every planning pass and hands a cart to
     * {@link CartSolve} on its own. This exists because autodetection that
     * nobody can see is indistinguishable from autodetection that is not
     * happening, and the first thing anyone wants to know when a haul routes
     * oddly is whether it knew it was a haul.
     *
     * Silent on foot. A line every time you press the key is noise.
     */
    private static void announce(GameUI gui, MoveProfile p) {
        if (p == null || gui == null) return;
        if (p.cart != null) {
            gui.msg("Walk Here: hauling " + p.label + " — routing at the load's "
                    + "width, round corners it can take.", Color.WHITE);
        } else if (p.afloat) {
            gui.msg("Walk Here: afloat in " + p.label + " — routing over water.",
                    Color.WHITE);
        } else if (p.rig) {
            gui.msg("Walk Here: riding " + p.label + ".", Color.WHITE);
        }
    }

    /** " with the cart" / " by water", or nothing at all on foot. */
    private static String inWhat(Steersman steer) {
        try {
            MoveProfile p = steer.profile();
            if (p == null) return "";
            if (p.cart != null) return " with the cart";
            if (p.afloat) return " by water";
        } catch (RuntimeException e) {
        }
        return "";
    }

    /**
     * How far from the requested point the substituted water may be.
     *
     * This exists to mean "you pointed at the beach, I'll come alongside". Water
     * fifty tiles from what was pointed at is not the water beside it, it is a
     * different destination — so past this the request is left alone and the
     * walker gets to give its own account of the trip.
     */
    public static double beachTiles = 12;

    /**
     * The reachable water nearest to what was pointed at.
     *
     * <h3>Unstreamed is not dry</h3>
     *
     * This is the whole of the correctness here and getting it backwards broke
     * every long voyage. {@code Waters.name} answers <b>null</b> for a tile the
     * map has not streamed in, and {@code Terrain.sailable(null)} is false — so
     * a test of the form "not sailable, therefore land" calls the entire ocean
     * dry the moment it is over the horizon. Which is exactly where a minimap
     * target is: the near half of the sea reads as water and works, the far half
     * reads as beach, gets "helpfully" replaced by a puddle within flood range
     * of the boat, and the voyage stops sixty tiles out. It looks like boat
     * routing being broken and it is this function throwing the destination
     * away before the router ever sees it.
     *
     * So the three answers are kept apart. <b>Readably water</b> — go there.
     * <b>Readably land</b> — come alongside it. <b>Cannot say</b> — do nothing
     * at all, and let the walker sail toward it and re-plan as the sea arrives,
     * which is what it is built to do.
     *
     * (The mirror of {@code Vehicles.leave}, where unreadable ground has to
     * count as water because the cost of being wrong is drowning. Same
     * distinction, opposite safe default — which is the point: "cannot say" has
     * to be reasoned about each time, never folded into whichever branch is
     * nearer to hand.)
     *
     * The candidates are flooded from the <b>boat</b> rather than measured from
     * the target, so everything offered is somewhere this hull can actually get
     * to — the nearest water to a point is frequently across a sandbank.
     */
    private static Coord2d afloatAim(GameUI gui, Coord2d wc) {
        try {
            Coord want = wc.floor(MCache.tilesz);
            String tile = Waters.name(gui, want);
            if (tile == null) return wc;                // cannot say: leave it alone
            if (Terrain.sailable(tile)) return wc;      // already water

            List<Coord> reach = Waters.flood(gui, Waters.here(gui));
            Coord best = null;
            long bestD = Long.MAX_VALUE;
            for (Coord c : reach) {
                long dx = c.x - want.x, dy = c.y - want.y;
                long d = (dx * dx) + (dy * dy);
                if (d < bestD) { bestD = d; best = c; }
            }
            if (best == null) return wc;
            if (bestD > (long) (beachTiles * beachTiles)) return wc;
            return Waters.centre(best);
        } catch (RuntimeException e) {
            return wc;
        }
    }
}
