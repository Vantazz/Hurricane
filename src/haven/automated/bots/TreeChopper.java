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
import haven.automated.movement.Cart;
import haven.automated.movement.Obstacles;
import haven.automated.movement.MoveProfile;
import haven.automated.movement.Steersman;
import haven.automated.world.Anchor;
import haven.automated.world.Traveller;

import java.awt.Color;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static haven.OCache.posres;

/**
 * Fells the trees in one patch of ground and carts the logs to another.
 *
 * The first real bot on this framework, and shaped to be the template for the
 * rest: it holds no coordinates of its own and no dependency on anyone else's.
 * Both ends of the job are its OWN {@link Anchor}s, saved in its own file — not
 * entries borrowed from the marked-area registry, which is a testing interface
 * for the movement framework and free to be emptied or repurposed between one
 * run and the next. An anchor is a grid and an offset, re-resolved on every use,
 * so the job survives the coordinate re-anchoring a cave trip causes and the
 * same code works for any character and any patch of forest.
 *
 * Travel between the two ends goes through {@link Traveller}, so level changes,
 * doorways and hauling a loaded cart through them are inherited rather than
 * restated.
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
    /** Logs land outside the marked area when a tree falls outward, so the job
     *  reaches this far past it to pick them up. */
    private static final int LOG_MARGIN_TILES = 16;
    /** And never this close to the delivery ground, whose logs are done. */
    private static final int DELIVERY_KEEPOUT_TILES = 4;
    /** Close enough to swing an axe at; a tree's own footprint stops us nearer. */
    private static final double APPROACH_TILES = 3;
    /** Close enough to lift. Beside it, because the click that lifts is a
     *  straight run and every tile of it is unrouted. */
    private static final double LOG_APPROACH_TILES = 1.2;
    /** Close enough to stow into, without needing to be exact. */
    private static final double CART_REACH_TILES = 2.5;
    /** How far a parked cart may be from the next tree before it is worth
     *  moving. Under this, carrying the logs beats threading the cart. */
    private static final double CART_WORK_TILES = 12;
    /** How close to park it when it is worth moving. */
    private static final double CART_PARK_TILES = 6;
    /** Chopping is slow — a big tree with a poor axe takes a while. */
    private static final long CHOP_TIMEOUT_MS = 180_000;
    private static final long LIFT_TIMEOUT_MS = 15_000;
    /** A placement either takes or it does not; it does not take fifteen
     *  seconds to find out, and waiting that long only delays saying so. */
    private static final long PLACE_TIMEOUT_MS = 4_000;
    /** How long a felled tree may take to turn into logs. */
    private static final long FALL_TIMEOUT_MS = 20_000;
    /** Below this stamina, chopping stops making progress. */
    private static final double MIN_STAMINA = 0.25;
    /** Carrying pose. */
    private static final String CARRY_POSE = "banzai";
    /** Reported once per run so the packing can be checked against what the
     *  hitbox overlay draws, rather than argued about. */
    private boolean sizeSaid = false;
    /**
     * How far along the delivery area the pile has got.
     *
     * Only an optimisation, and deliberately only that: it says where to start
     * looking, never where a log must go. Everything it points past has already
     * been tested and found occupied, so nothing is missed by skipping it — and
     * if it is ever wrong, the worst case is a gap left behind the front rather
     * than a log placed on top of another.
     */
    private Coord2d fillAt = null;

    public final GameUI gui;
    public Anchor chopArea, dropArea;
    /** Flower-menu option used to fell a tree. Exposed because a mismatch here
     *  silently cancels the menu, and it's cheaper to retype than to rebuild. */
    public String chopOption = "Chop";
    public Consumer<String> statusSink = null;

    private volatile boolean stop = false;
    private Steersman steer;
    private Upkeep upkeep;

    /** Stamina to keep above. Chopping drains it, and a character who runs dry
     *  mid-run just stops working — so this is part of the loop, not an errand
     *  for afterwards. */
    public double drinkBelow = 0.55;
    /**
     * Energy to keep above, and what to top it up to.
     *
     * On the meter's own 0..1 scale, which the game shows times ten thousand —
     * 0.30 here is the 3000% on screen. Topped up well past the floor because
     * every trip to the larder is a walk out of the wood and back.
     */
    public double eatBelow = 0.30;
    public double eatTo = 0.70;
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

    public TreeChopper(GameUI gui, Anchor chopArea, Anchor dropArea) {
        this.gui = gui;
        this.chopArea = chopArea;
        this.dropArea = dropArea;
    }

    public void halt() {
        stop = true;
    }

    // ── One step at a time ───────────────────────────────────────────────────
    //
    // The job is a chain of interactions with the game, and each link of it is a
    // guess about a protocol nobody documented: which click takes a log off a
    // cart, whether a placement needs the server's ghost first, what the cart
    // does when it is already full. Run only as a whole, a wrong guess anywhere
    // shows up as "the bot stopped" twenty seconds after the thing that actually
    // failed, and every test costs a walk to the woods.
    //
    // So each link can be pulled on its own, from a button, wherever the
    // character happens to be standing. That is not a debugging aid bolted on
    // afterwards; it is how the remaining unknowns get settled.

    /** Ready to take single steps without a full run. */
    /**
     * Drink, and go and fill up if the belt is dry.
     *
     * Uses the framework's own upkeep and the shared Water mark rather than
     * anything chopper-specific: every bot that runs for hours needs this, and
     * the mark for it belongs where every bot can see it.
     */
    private boolean drinkIfNeeded() throws InterruptedException {
        if (upkeep == null || steer == null) return true;
        double stam;
        try {
            haven.IMeter.Meter m = gui.getmeter("stam", 0);
            stam = (m == null) ? 1 : m.a;
        } catch (RuntimeException e) {
            return true;
        }
        if (stam >= drinkBelow) return true;
        status(String.format("Stamina %.0f%% — drinking.", stam * 100));
        // Re-read rather than trust what rig() found. A mark can be moved from
        // the window while the job is running, and the run that most needs a
        // corrected water spot is the one already under way.
        haven.automated.bot.Needs.load(gui);
        upkeep.waterArea = haven.automated.bot.Needs.waterArea(gui);
        boolean ok = upkeep.ensureStamina(drinkBelow);
        if (!ok) say("Tree Chopper: couldn't get a drink — is a Water area marked?",
                     Color.YELLOW);
        return ok;
    }

    /**
     * Eat, and go and fetch something if there is nothing to hand.
     *
     * Chopping is the hungriest thing a character does, and the two meters fail
     * in different ways. Stamina running out stops the axe immediately and
     * loudly. Energy running out does not stop anything — it just quietly takes
     * the character's health with it over an afternoon, which on a job that
     * happily runs for hours unattended is the more expensive of the two.
     *
     * What counts as food is read from the item itself ({@code FoodInfo}) by
     * {@link Upkeep}, never from a list of names here: a chopper that has
     * opinions about lunch is a chopper that eats the seeds.
     *
     * Deliberately NOT a reason to end the run. A tree can be felled hungry, so
     * an unmarked Food area is worth saying once and working through — unlike
     * water, where an empty stamina bar means no more chopping at all.
     */
    private void eatIfNeeded() throws InterruptedException {
        if (upkeep == null) return;
        double nrj;
        try {
            haven.IMeter.Meter m = gui.getmeter("nrj", 0);
            nrj = (m == null) ? 1 : m.a;
        } catch (RuntimeException e) {
            return;
        }
        if (nrj >= eatBelow) return;
        status(String.format("Energy %.0f%% — eating.", nrj * 10_000));
        haven.automated.bot.Needs.load(gui);
        upkeep.foodArea = haven.automated.bot.Needs.foodArea(gui);
        if (upkeep.ensureEnergy(eatTo)) { saidHungry = false; return; }
        if (!saidHungry) {
            saidHungry = true;
            say("Tree Chopper: nothing to eat — mark a Food area, or the health "
                + "will go with the energy. Carrying on regardless.", Color.YELLOW);
        }
    }

    /** So an unmarked larder is one line rather than one per round. */
    private boolean saidHungry = false;

    /**
     * Build the helpers, and re-read the shared marks.
     *
     * <h3>Each piece guarded by its own absence</h3>
     *
     * This used to build the walker and the upkeep together, inside
     * {@code if (steer == null)}. Two things with different lifetimes behind one
     * condition, and the result was not a subtle one: {@link #run} makes its own
     * walker and never called this at all, so through an entire run
     * {@code upkeep} stayed null — and {@link #drinkIfNeeded} opens by returning
     * true when it is. The chopper has therefore never taken a drink during a
     * real run. Every part of the water handling was correct, reachable only
     * from the step buttons, and dead where it mattered.
     *
     * That is the shape to watch for: a facility that works when you test it and
     * never runs in production, because the thing that builds it is gated on
     * something unrelated. Nothing reports it — the bot simply chops until its
     * stamina runs out and stops with a reason that is true and unhelpful.
     */
    private void rig() {
        if (steer == null) {
            steer = new Steersman(gui);
            steer.statusSink = this::status;
        }
        if (upkeep == null) {
            upkeep = new Upkeep(gui, steer);
            upkeep.statusSink = this::status;
        }
        if (travel == null && gui.botAreaManager != null) {
            travel = new Traveller(gui, gui.botAreaManager.world(), steer);
            travel.statusSink = this::status;
        }
        // From the bots' shared marks, never from the framework's test window —
        // that window holds whatever was last being poked at.
        haven.automated.bot.Needs.load(gui);
        upkeep.waterArea = haven.automated.bot.Needs.waterArea(gui);
        upkeep.foodArea = haven.automated.bot.Needs.foodArea(gui);
        stop = false;
    }

    /** Take one log off the cart, reporting what happened either way. */
    public void stepTakeFromCart() throws InterruptedException {
        rig();
        say(takeFromCart() ? "Step: took a log off the cart."
                           : "Step: couldn't take anything off the cart.", Color.WHITE);
    }

    /** Put the carried log into the cart. */
    public void stepStow() throws InterruptedException {
        rig();
        if (!carrying()) {
            say("Step: not carrying anything to stow.", Color.YELLOW);
            return;
        }
        say(stow() ? "Step: stowed a log." : "Step: the cart wouldn't take it.",
            Color.WHITE);
    }

    /** Put the carried log down in the delivery area, free-placed. */
    public void stepPlace() throws InterruptedException {
        rig();
        if (!carrying()) {
            say("Step: not carrying anything to place.", Color.YELLOW);
            return;
        }
        if (dropArea == null) {
            say("Step: no delivery area marked.", Color.YELLOW);
            return;
        }
        say(placeCarried() ? "Step: placed a log." : "Step: couldn't place it.",
            Color.WHITE);
    }

    /** Say what is actually on the cart, and adopt that as the count. */
    public void stepCount() {
        rig();
        int n = countCartLoad();
        if (n < 0) {
            say("Step: no cart in sight.", Color.YELLOW);
            return;
        }
        inCart = n;
        say("Step: the cart is carrying " + n + " (of " + cartLoad + ").", Color.WHITE);
    }

    /**
     * How much is on the cart, read rather than remembered.
     *
     * Counting our own stowing works right up to the first thing that happens
     * without us — a load already on the cart when the job starts, one taken off
     * by hand, a run resumed after a restart — and then the number is fiction
     * and the bot sets off for the delivery area with two logs or tries to stow
     * a seventh into a full cart.
     *
     * The load is meshes of the cart, so the count is how many distinct meshes
     * the renderer reports over its bed. Distinct, because the sweep is finer
     * than a bag and would otherwise count the same one several times.
     *
     * @return the count, or -1 if there is no cart to look at.
     */
    public int countCartLoad() {
        Gob cart = cart();
        if (cart == null) return -1;
        Set<Integer> meshes = new HashSet<>();
        for (Coord sc : overCart(cart)) {
            Object[] hit = gui.map.probeAt(sc, 1000);
            if (isBag(hit, cart.id)) meshes.add((Integer) hit[4]);
        }
        return meshes.size();
    }

    /**
     * Say what we are doing, where it can actually be read.
     *
     * A status label is overwritten faster than anyone can read it, so a bot
     * whose only voice is the label is a bot that cannot be debugged: it stops,
     * and the one line that would have said why was replaced a tenth of a second
     * later. The chat log keeps them.
     *
     * Deduplicated by WORDING rather than by text, so a line carrying a running
     * count says itself once instead of once per tick, and the log reads as a
     * list of decisions rather than a stream.
     */
    private void status(String s) {
        if (statusSink != null) statusSink.accept(s);
        if (s == null) return;
        String key = s.replaceAll("[-+0-9.,]+", "#");
        if (key.equals(lastSaid)) return;
        lastSaid = key;
        gui.msg(haven.automated.movement.MoveDebug.stamp() + s, Color.LIGHT_GRAY);
    }

    private String lastSaid = null;

    private void say(String s, Color c) {
        lastSaid = s.replaceAll("[-+0-9.,]+", "#");
        gui.msg(haven.automated.movement.MoveDebug.stamp() + s, c);
        if (statusSink != null) statusSink.accept(s);
    }

    /**
     * Where the job actually is, in one line.
     *
     * Every failure so far has been reported as a symptom seen from outside —
     * it walked oddly, it stopped, it said something unhelpful — and each one
     * has cost a run to guess at. The bot knows which step it is on, what it is
     * holding, where the cart is and what it decided; none of that was being
     * said. Saying it costs one line and ends the guessing.
     */
    private void phase(String what) {
        Coord2d me = here();
        Gob c = cart();
        Gob h = heldLog();
        gui.msg(haven.automated.movement.MoveDebug.stamp() + String.format(
            "TC[%s] me=%s cart=%s%s held=%s inCart=%d plan=%d",
            what,
            (me == null) ? "?" : String.format("%.0f,%.0f", me.x / MCache.tilesz.x,
                                               me.y / MCache.tilesz.y),
            (c == null) ? "none" : String.format("%.0f,%.0f", c.rc.x / MCache.tilesz.x,
                                                 c.rc.y / MCache.tilesz.y),
            towing() ? " (towed)" : "",
            (h == null) ? "no" : "yes", inCart, lastPlan),
            java.awt.Color.CYAN);
    }

    private int lastPlan = 0;

    private void check() throws InterruptedException {
        if (stop || Thread.interrupted()) throw new InterruptedException();
    }

    /**
     * Drop everything and get clear if something dangerous is near.
     *
     * The walker looks after itself while walking. A bot is mostly not walking:
     * it stands still to chop, stands still while a tree falls, stands still to
     * put a log down. Those are the moments an animal arrives, and nothing was
     * watching during any of them — the job would keep swinging an axe until
     * something killed it.
     *
     * Getting clear is the walker's business, so it is simply told to go
     * somewhere; ground near a hazard is refused, which turns any distant point
     * into a retreat. Work resumes afterwards from wherever the job actually is,
     * which is the benefit of a job made of priorities rather than a sequence.
     *
     * @return true if we had to run, so the caller abandons what it was doing.
     */
    /**
     * Put ground between us and the thing, in a direction chosen rather than
     * drawn from a hat.
     *
     * The first version ran to a random bearing at twice the keep-out distance.
     * Random is wrong twice over: it is as likely to run TOWARDS the animal as
     * away, and it takes no account of what is between — which is how a retreat
     * became an attempt to cross a cliff, followed by a walk back when the
     * danger passed. Neither the distance nor the direction had anything to do
     * with the animal.
     *
     * Directly away is the one bearing that is always an improvement. Where that
     * is blocked — a cliff, a wall, the sea — the neighbouring bearings are
     * tried in turn, widening away from straight-back, so the retreat bends
     * around the obstacle instead of arguing with it.
     */
    private void retreat() throws InterruptedException {
        Coord2d me = here();
        Coord2d from = steer.dangerAt();
        if (me == null) return;
        Coord2d away = (from == null) ? null : me.sub(from);
        double base = (away == null || away.abs() < 1e-6)
            ? 0 : Math.atan2(away.y, away.x);
        double far = (steer.alarmTiles + 4) * MCache.tilesz.x;
        for (int i = 0; i < 7; i++) {
            check();
            // Straight back, then a little to each side of it.
            double ang = base + (((i + 1) / 2) * (Math.PI / 5) * (((i % 2) == 0) ? 1 : -1));
            final Coord2d to = me.add(Coord2d.sc(ang, far));
            if (walkTo(() -> to, 4)) return;
        }
        status("Nowhere to back off to — holding.");
    }

    private boolean fled() throws InterruptedException {
        if (steer == null || !steer.inDanger()) return false;
        say(String.format("Tree Chopper: something is %.0f tiles off — backing away.",
                          steer.dangerTiles()), Color.YELLOW);
        clearHand();
        retreat();
        long deadline = System.currentTimeMillis() + 120_000;
        while (steer.inDanger() && System.currentTimeMillis() < deadline) {
            check();
            Thread.sleep(500);
        }
        status("Clear again — back to work.");
        return true;
    }

    // ── Main loop ────────────────────────────────────────────────────────────

    public void run() {
        if (chopArea == null || dropArea == null) {
            gui.error("Tree Chopper: pick both a chop area and a delivery area first.");
            return;
        }
        // Through rig(), not by hand.
        //
        // Building the walker here and nothing else is what left the upkeep
        // unbuilt for the whole of every run — see rig(). One place that makes
        // the helpers, used by the run and by the step buttons alike, so a
        // facility cannot be present in one and missing in the other.
        rig();
        // Find out what we are already carrying before deciding there is
        // nothing to do.
        //
        // The count is ours to keep once the job is running, but at the start of
        // one we have kept nothing: a cart loaded by hand, or left loaded by the
        // last run, reads as empty. The job then has no logs to deliver, no
        // trees left to fell, and quits — with five logs on the cart.
        recall();
        int aboard = countCartLoad();
        if (aboard > 0) {
            inCart = aboard;
            say("Tree Chopper: the cart already has " + aboard + " aboard.", Color.WHITE);
        }
        say("Tree Chopper: starting.", Color.WHITE);

        try {
            while (!stop && !Thread.interrupted()) {
                // Finish what is in our hands first. Anything else leaves a log
                // held through a walk, a chop, or a shutdown.
                if (placing()) { finishPlacing(); continue; }
                if (carrying()) { if (!handleCarried()) break; continue; }

                // Counted, not sampled.
                //
                // Reading the load off the cart by sweeping it for meshes sounds
                // more honest than remembering, and it is less accurate: a sweep
                // finds what it happens to hit, so a load of five reports as
                // four and the delivery sets off short. What we put in is a
                // number we actually know. The sweep still ends the unloading —
                // that is a question about whether anything is left, which it
                // answers well — but it does not get to overrule the count.
                if (inCart >= cartLoad) { if (!deliverLoad()) break; continue; }

                if (fled()) continue;
                // Thirst and hunger, between actions, with hands free — the
                // carrying and delivery rules above have already run, so
                // nothing is on the shoulder to be dropped by a trip to the
                // well. Running dry mid-chop is a bot that has silently
                // stopped working; running out of energy is one that is
                // silently spending the character's health instead.
                if (!drinkIfNeeded()) break;
                eatIfNeeded();

                // Look before walking anywhere.
                //
                // Every tile in view with nothing on it leaves the job here and
                // now, without going near it. Most of a wood is the gaps between
                // the trees, so most of the job is finished this way — by
                // looking at it.
                // What we are holding is not scenery, and not work either.
                Gob hand = heldLog();
                map().inHand((hand == null) ? 0 : hand.id);
                map().observe(gui);

                Gob log = nearestLog();
                if (log != null) { if (!collect(log)) break; continue; }

                Gob tree = nearestTree();
                if (tree != null) { if (!chop(tree)) break; continue; }

                // Nothing in sight — but something was written down.
                //
                // A log noted earlier and now out of view is real work with a
                // known address, and worth a walk before going looking for
                // unseen ground. Fetched deliberately rather than hoped for.
                Coord2d marked = map().nearestLog(gui, here());
                if (marked != null) {
                    status("Fetching a log left behind (" + map().logsLeft()
                           + " noted)...");
                    final Coord2d to = marked;
                    boolean got = walkTo(() -> to, 3);
                    // Arrived, or could not get there — either way this note has
                    // had its chance.
                    //
                    // A note is struck off by looking at its ground and finding
                    // it bare, and that only happens for ground inside the
                    // sweep. A note that survives its own visit is therefore a
                    // note that will be fetched again immediately, from the spot
                    // it names, for ever: arrive, nothing to do, walk nowhere,
                    // arrive. Twice a second, which is what the log shows.
                    //
                    // Standing on it and finding nothing to pick up is an answer.
                    // Take it.
                    map().observe(gui);
                    if (nearestLog() == null) {
                        if (!got) say("Tree Chopper: couldn't reach a noted log — "
                                      + "forgetting it.", Color.YELLOW);
                        map().forget(gui, to);
                    }
                    continue;
                }

                // Nothing in sight to work on. Whatever is left is ground nobody
                // has looked at, so go and look at the nearest of it.
                Coord2d unseen = map().nearestLive(gui, here());
                if (unseen == null && inCart > 0) { if (!deliverLoad()) break; continue; }
                if (unseen == null) {
                    if (inCart > 0) { if (!deliverLoad()) break; continue; }
                    say("Tree Chopper: area cleared — " + chopped + " trees felled, "
                        + delivered + " logs delivered.", Color.GREEN);
                    return;
                }
                status(String.format("Looking over the rest (%d of %d tiles left)...",
                                     map().size() - map().cleared(), map().size()));
                final Coord2d look = unseen;
                if (!walkTo(() -> look, SIGHT_TILES)) {
                    // Cannot get there to look at it. Strike it off rather than
                    // trying for ever — an unreachable corner is a fact about
                    // the ground, not a reason to stop.
                    map().strike(gui, look);
                    say("Tree Chopper: can't reach part of the area — skipping it.",
                        Color.YELLOW);
                }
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

        // Bring the cart to the work before parking it, not after.
        //
        // Parking first drops it wherever the character happened to be standing
        // when the job started — which is the spot you pressed Start on, not the
        // spot the work is — and then every log of every tree is a round trip
        // back to it. The cart is the thing the logs go in, so it belongs where
        // the logs will be.
        if (!stationCart(tree.rc)) return true;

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

        Gob cur = gob(id);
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
                Coord2d fell = (cur == null) ? null : cur.rc;
                say("Tree Chopper: felled a " + name + " (" + chopped + ").", Color.WHITE);
                awaitLogs();
                claimFallen(fell);
                return true;
            }
            if (working()) everWorked = true;
            if (steer.inDanger()) {
                say("Tree Chopper: something's coming — leaving this tree.",
                    Color.YELLOW);
                return true;                    // the loop gets us clear
            }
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
     * The timber this felling produced is now the job's, wherever it landed.
     *
     * Only what fell here: logs near where the tree stood, not every log in
     * sight. A tree decides where its own trunk goes, which is the one thing the
     * marked ground cannot know in advance — and the only reason it should ever
     * grow.
     */
    private void claimFallen(Coord2d where) {
        if (where == null) return;
        for (Gob g : logsNear()) {
            if (g.rc.dist(where) > FELL_SPREAD * MCache.tilesz.x) continue;
            map().claim(gui, g.rc);
        }
    }

    /** How far a felled tree can throw its timber. */
    private static final double FELL_SPREAD = 12;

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
            // The one wait that must not be cut short for anything ordinary —
            // moving here is what a falling tree kills you for. A thing that
            // hunts is not ordinary, and it is coming whether we wait or not.
            if (steer.inDanger()) return;
            if (logsNear().size() > seen) break;
            Thread.sleep(200);
        }
        Thread.sleep(1500);                             // the stragglers
    }

    // ── Loading ──────────────────────────────────────────────────────────────

    /** Walk to a log on the ground and pick it up. */
    private boolean collect(Gob log) throws InterruptedException {
        long id = log.id;
        // Hands free. The cart is already stationed near the work by the time
        // any log exists, so this is only ever the first log of a run.
        if (towing() && !stationCart(log.rc)) return true;

        // Right up to it, not "near enough".
        //
        // A click on a thing is a straight run at it — the server does no
        // routing whatever — so stopping three tiles short and clicking hands
        // the last three tiles to something that will walk them through a stump,
        // a fence or the cart. The walker exists to cover exactly that ground,
        // so let it: arrive beside the log and the click has nothing left to get
        // wrong.
        status("Walking to a log...");
        // Through Approach, not a plain walk to the log's middle.
        //
        // "Lift" arms the cursor and the next click is a STRAIGHT RUN at the
        // target with no routing whatever, so the run has to be clear before
        // the click is sent. Walking to the log's centre with a tolerance does
        // not establish that: it stops wherever it happens to stop, at whatever
        // angle, and a log that has fallen against a stump, a tree or another
        // log is then approached across ground the character cannot cross. The
        // lift silently does nothing and the log gets written off as unreachable
        // when the only thing wrong was the side it was tried from.
        //
        // Approach tests candidate spots around it at body width, keeps only
        // the ones with an unobstructed line to the log, and hands the nearest
        // to the walker. That is the whole of "don't pick things up from angles
        // that aren't clear", and it is the same call every other interaction
        // in this framework goes through.
        Gob cur = gob(id);
        if (cur == null) return true;
        if (!haven.automated.bot.Approach.to(gui, steer, cur, this::status)) {
            failed.add(id);
            say("Tree Chopper: no clear angle on that log — skipping it.",
                Color.YELLOW);
            return true;
        }
        cur = gob(id);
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
        carriedId = id;
        return true;
    }

    /** Put the log we are carrying into the cart. */
    private boolean stow() throws InterruptedException {
        Gob cart = fetchCart();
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
        phase("deliver:start");
        status("Hauling " + inCart + " logs to the delivery area...");

        // Come to the EDGE of the delivery ground, not its middle.
        //
        // Travelling to an area aims at its centre, and the centre of a delivery
        // area is the pile — so a loaded cart is hauled straight into the logs
        // it delivered last time and wedges among them. The middle is the one
        // part of that ground guaranteed to be occupied.
        //
        // The edge is reachable, is next to the work, and is where the planning
        // wants to happen from anyway. From there the cart is hauled to its
        // planned place by the framework, which is a short, considered move
        // rather than a blind run at a coordinate.
        Coord2d edge = edgeOf(dropArea);
        if (edge == null) {
            if (!goTo(dropArea)) {                      // another level entirely
                say("Tree Chopper: couldn't reach the delivery area.", Color.RED);
                return false;
            }
        } else {
            final Coord2d to = edge;
            steer.arriveWithLoad = true;
            boolean got;
            try {
                got = walkTo(() -> to, 2.5);
            } finally {
                steer.arriveWithLoad = false;
            }
            if (!got && !goTo(dropArea)) {
                say("Tree Chopper: couldn't reach the delivery area.", Color.RED);
                return false;
            }
        }

        // Decide everything, then do it.
        //
        // The cart's place was never planned: it was wherever the walk to the
        // area happened to stop, and the only question asked afterwards was
        // whether that spot was tolerable. It usually is not — arriving at an
        // area means arriving in the middle of it — so the cart stood among the
        // stack, its clearance overlapped the spots, and the placement that
        // needed one of them had nowhere to go. Checking after the fact cannot
        // fix a position that has already been taken.
        //
        // A delivery is one decision with two halves: where the logs go, and
        // where the cart goes so that it is not among them. Both are settled
        // here, against the ground as it is now, before anything is hauled or
        // put down.

        int load = Math.max(1, inCart);
        if (logBox() == null) {
            // One-off: nothing in the world to measure and nothing remembered.
            // Put the cart down, take a log, and now a log exists to be
            // measured. Written to disk, so this never happens twice.
            status("Learning what a log measures...");
            if (towing() && !setCartDown()) return false;
            if (!takeFromCart()) {
                say("Tree Chopper: can't tell how big a log is — nothing to "
                    + "measure. Fell one tree and it will be remembered.",
                    Color.YELLOW);
                return false;
            }
        }

        // Where the logs go — worked out with no cart in the picture, because
        // the cart is about to be put wherever the logs are not.
        phase("deliver:arrived");
        List<Coord2d> plan = stackPlan(load, null, false);
        lastPlan = plan.size();
        if (plan.isEmpty()) {
            say("Tree Chopper: no room in the delivery area.", Color.RED);
            return false;
        }

        // Where the cart goes: clear of every one of those, clear of everything
        // already on the ground, and near enough to unload from.
        phase("deliver:planned");
        List<Coord2d> parks = parkSpots(plan);
        Gob c = cart();
        Obstacles.Box cb = (c == null) ? null : Obstacles.boxOf(c);
        showPlan(plan, parks.isEmpty() ? null : parks.get(0), parkRoom(),
                 (cb == null) ? null : cb.half);
        say(String.format("Tree Chopper: %d logs, %d spots planned, %d places for "
                          + "the cart.", load, plan.size(), parks.size()), Color.WHITE);
        if (parks.isEmpty()) {
            say("Tree Chopper: nowhere to stand the cart clear of the pile.",
                Color.RED);
            return false;
        }

        // Now execute. The hauler decides which of the planned spots it can
        // actually reach — that is its question, not the planner's.
        if (!towing() && !pickCartUp()) {
            say("Tree Chopper: couldn't pick the cart up to move it.", Color.RED);
            return false;
        }
        boolean parked = false;
        for (Coord2d cand : parks) {
            check();
            status("Moving the cart to its place...");
            steer.arriveWithLoad = true;
            boolean got;
            try {
                // Tightly. The clearance around the planned spot is exactly the
                // room the pile needs left alone, so arriving a tolerance away
                // from it spends that clearance — the cart ends up "roughly
                // there", which for a reservation means not there at all.
                got = walkTo(() -> cand, 1.0);
            } finally {
                steer.arriveWithLoad = false;
            }
            if (!got) {
                say("Tree Chopper: can't get the cart there — trying another.",
                    Color.YELLOW);
                continue;
            }
            if (!setCartDown()) return false;
            parked = true;
            phase("deliver:parked");
            c = cart();
            cb = (c == null) ? null : Obstacles.boxOf(c);

            // The plan stands.
            //
            // It was made first and the parking place was chosen to protect it,
            // with enough room reserved that any landing the hauling mechanic
            // can produce is still clear of it. Re-deriving the log spots around
            // wherever the cart stopped would undo exactly the work that made
            // the spot safe, and produce a layout nobody planned or drew.
            //
            // Only the picture is updated, to show where the cart truly is.
            showPlan(plan, (c == null) ? cand : c.rc, parkRoom(),
                     (cb == null) ? null : cb.half);
            break;
        }
        if (!parked) {
            say("Tree Chopper: couldn't get the cart to any of its places.",
                Color.RED);
            return false;
        }

        // Take them off one at a time. Each one is carried to its own spot and
        // put down there, so the loop empties the cart and stacks it in one
        // pass rather than piling everything at the tailgate first.
        // Unload into the plan, in order.
        //
        // Each log goes to the spot that was worked out for it and drawn on the
        // ground, so what happens is what was shown. If a planned spot has been
        // taken since — somebody else's log, an animal stood on it — the
        // REMAINDER is replanned and drawn again, rather than every log being
        // quietly improvised.
        int guard = cartLoad + 4;
        int at = 0;
        while (inCart > 0 && guard-- > 0) {
            check();
            if (at >= plan.size()) {
                plan = stackPlan(inCart, null, true);
                at = 0;
                showPlan(plan, (c == null) ? null : c.rc, parkRoom(),
                         (cb == null) ? null : cb.half);
                if (plan.isEmpty()) {
                    say("Tree Chopper: nowhere left to put these — " + inCart
                        + " still in the cart.", Color.YELLOW);
                    break;
                }
            }
            Coord2d target = plan.get(at);
            // Somebody may have filled it while we were fetching.
            if (blocked(target, logBox() == null ? new Coord2d(MCache.tilesz.x,
                        MCache.tilesz.x / 2) : logBox().half, blockers(true))) {
                plan = stackPlan(inCart, null, true);
                at = 0;
                showPlan(plan, (c == null) ? null : c.rc, parkRoom(),
                         (cb == null) ? null : cb.half);
                if (plan.isEmpty()) break;
                target = plan.get(0);
            }
            phase("unload:took");
            if (!takeFromCart()) break;
            if (!placeCarried(target)) return false;
            at++;
        }
        if (inCart > 0) {
            say("Tree Chopper: couldn't empty the cart — " + inCart + " left in it.",
                Color.YELLOW);
            inCart = 0;                                 // don't loop on it
        }
        status("Delivered " + delivered + " logs.");
        if (!pickCartUp()) {
            say("Tree Chopper: couldn't pick the cart back up.", Color.RED);
            return false;
        }
        // Whether there is anything to go back FOR is the loop's question, and
        // it can answer it from here. Walking to the trees to find out is a
        // journey across the map to read a number we already hold — and on the
        // last load of a finished wood it is that journey twice, to announce
        // there is nothing to do.
        return true;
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

        // Find a load ON the cart, and address that.
        //
        // Right-clicking the cart takes the CART: its load is not made of
        // objects, it is made of meshes belonging to the cart, and a click that
        // names no mesh names the whole thing. So the pixels above the bed are
        // swept with the renderer's own hit test until one of them reports the
        // cart with a mesh under it — that mesh is a bag — and the click is then
        // sent for exactly that, with exactly the arguments a real click there
        // would have carried.
        //
        // Nothing here guesses. A sweep that finds no mesh means the cart is
        // empty, which is a fact worth having rather than a click worth trying.
        for (Coord sc : overCart(now)) {
            check();
            Object[] hit = gui.map.probeAt(sc, 1000);
            if (!isBag(hit, id)) continue;
            gui.map.clickProbed(sc, now.rc, 3, hit);
            if (awaitCarry(true, 2000)) {
                inCart--;
                // Whatever we are now holding is what came off the cart: the one
                // log in the world that is exactly where we are and was not
                // there a moment ago.
                carriedId = 0;
                Gob me = gui.map.player();
                double best = MCache.tilesz.x;
                for (Gob g : logsNear()) {
                    if (me == null) break;
                    double d = g.rc.dist(me.rc);
                    if (d < best) { best = d; carriedId = g.id; }
                }
                return true;
            }
        }
        status("Nothing left on the cart to take.");
        inCart = 0;
        return false;
    }

    /**
     * Every screen point that lies over the cart's body, from here.
     *
     * Worked out in the world and projected, not measured in pixels off the
     * cart's centre. A pixel offset is a statement about the camera: turn it
     * ninety degrees and "forty above and twenty left" is over the cart's bed
     * from one angle and over the grass beside it from another, which is a
     * sweep that finds six bags facing north and none facing east. Zoom moves it
     * again.
     *
     * The cart's body, by contrast, is somewhere real. A lattice over its
     * footprint at several heights, each point projected to wherever the camera
     * is currently putting it, covers the same object from every angle and at
     * every zoom, because it is describing the object rather than the view of
     * it.
     */
    private List<Coord> overCart(Gob cart) {
        List<Coord> out = new ArrayList<>();
        Coord3f base;
        try {
            base = cart.getc();
        } catch (RuntimeException e) {
            return out;
        }
        if (base == null) return out;
        double c = Math.cos(cart.a), sn = Math.sin(cart.a);
        for (double up = 0; up <= BAG_UP; up += BAG_STEP) {
            for (double along = -BAG_LONG; along <= BAG_LONG; along += BAG_STEP) {
                for (double side = -BAG_WIDE; side <= BAG_WIDE; side += BAG_STEP) {
                    // The lattice turns with the cart, so a long cart is covered
                    // along its length whichever way it is parked.
                    float x = (float) (base.x + (along * c) - (side * sn));
                    float y = (float) (base.y + (along * sn) + (side * c));
                    Coord3f sc;
                    try {
                        sc = gui.map.screenxf(new Coord3f(x, y, (float) (base.z + up)));
                    } catch (RuntimeException e) {
                        continue;
                    }
                    if (sc == null) continue;
                    Coord p = new Coord((int) sc.x, (int) sc.y);
                    if (p.x < 0 || p.y < 0 || p.x >= gui.map.sz.x || p.y >= gui.map.sz.y)
                        continue;
                    out.add(p);
                }
            }
        }
        return out;
    }

    /** The body to sweep, in world units: half a cart long, half a cart wide,
     *  and up as far as a stacked load stands. */
    private static final double BAG_LONG = 14;
    private static final double BAG_WIDE = 8;
    private static final double BAG_UP = 14;
    private static final double BAG_STEP = 3.5;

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
        return placeCarried(null);
    }

    /**
     * Put the carried log down — at the place that was planned for it.
     *
     * Given a target, that target is used. Given none, one is worked out. The
     * distinction matters more than it sounds: working one out per log means
     * each placement is decided against a world that the previous placement
     * changed, so the logs go down in a sequence of locally sensible spots that
     * is not the plan, and the plan drawn on the ground is a picture of
     * something nobody is doing. Which makes it useless for exactly the purpose
     * it exists for.
     *
     * A plan is a commitment. Re-deriving it per step is not planning, it is
     * improvising with extra drawing.
     */
    private boolean placeCarried(Coord2d target) throws InterruptedException {
        Coord2d spot = (target != null) ? target : stackSpot();
        if (spot == null) {
            say(dropArea.tiles(gui) == null
                ? "Tree Chopper: the delivery area isn't on this level."
                : "Tree Chopper: the delivery area is full — mark a bigger one.",
                Color.RED);
            return false;
        }
        // Stand BESIDE it, never on it.
        //
        // A character has a hitbox like anything else, and a log cannot be put
        // down inside one — least of all our own. Walking to the spot and then
        // placing there asks the server to fit a log into the ground we are
        // standing on, which it refuses, and the refusal looks exactly like a
        // placement that never happened.
        //
        // Beside means on the side we came from, so getting there never crosses
        // the ground the log is about to occupy, and far enough out that our own
        // width and the log's do not meet.
        Obstacles.Box lb = logBox();
        Coord2d half = (lb == null) ? new Coord2d(MCache.tilesz.x, MCache.tilesz.x / 2)
                                    : lb.half;
        Coord2d from = here();
        Coord2d off = (from == null) ? null : from.sub(spot);
        if (off == null || off.abs() < 1e-6) off = new Coord2d(0, -1);
        double back = Math.max(half.x, half.y) + MoveProfile.FOOT_RADIUS
            + (MCache.tilesz.x / 2);
        final Coord2d stand = spot.add(off.mul(back / off.abs()));
        // Move if we are far from it — or if we are ON it, however close that
        // is. Judging only by distance means the one position that certainly
        // will not work, standing exactly where the log goes, is the one
        // position that never triggers a walk.
        Coord2d foot = new Coord2d(MoveProfile.FOOT_RADIUS, MoveProfile.FOOT_RADIUS);
        // Stand where the placement can be walked in a straight line.
        //
        // Placing is not done from where you are: the action walks the
        // character straight at the spot and puts the log down on arrival. So
        // the only thing that matters about where we stand is whether that
        // straight line is clear — a hitbox anywhere across it stops the walk
        // short and the placement never happens, which reads as "I can't place
        // it" from somewhere that looks perfectly reasonable.
        //
        // Two conditions, and they are the whole of it: nothing across the line,
        // and not standing on the spot itself, since a log cannot be put down
        // inside a body.
        List<Obstacles.Poly> around = Obstacles.near(
            Utils.getAllGobs(gui), spot, SIGHT_TILES * MCache.tilesz.x,
            (gui.map == null) ? -1 : gui.map.plgob,
            (heldLog() == null) ? null
                : java.util.Collections.singleton(heldLog().id));
        Obstacles.Field field = Obstacles.index(around);

        // The line is tested up to the EDGE of the spot, not into it.
        //
        // A spot is chosen to touch its neighbours — that is what packing means
        // — so a line drawn to its middle ends inside them, whichever way it
        // comes from. In the first row there is one neighbour and it is behind,
        // so most approaches survive; in the second there is one alongside, and
        // every approach fails. Four logs placed and the fifth impossible is
        // exactly that shape.
        //
        // What must be clear is the ground crossed. The last stretch is the spot
        // itself, and the spot is empty by construction.
        // Stop short by a BODY, not by a log.
        //
        // The line was cut a whole half-log before the spot, to avoid the
        // neighbours it is packed against. That excludes precisely the stretch
        // that decides the question: the last stride, where the character has to
        // fit between those neighbours. A point can pass through a gap a body
        // cannot, so the test said the approach was open and the walk stopped a
        // hair short of the spot — near enough to look right, far enough that
        // nothing can be put down.
        //
        // Only the target's own footprint is exempt now, and only by a body's
        // width: everything up to arm's length of the spot is tested at the
        // width of the thing that has to travel it.
        double stopShort = MoveProfile.FOOT_RADIUS;
        List<Blocker> solid = blockers(true);
        Coord2d body = new Coord2d(MoveProfile.FOOT_RADIUS, MoveProfile.FOOT_RADIUS);
        int tried = 0, inStuff = 0, noLine = 0, noWalk = 0;

        Coord2d stood = here();
        boolean ok = (stood != null)
            && !overlap(stood, 0, foot, spot, 0, half)
            && lineOpen(field, stood, spot, stopShort);
        if (!ok) {
            status("Lining up on the spot...");
            double lead = (from == null) ? 0 : Math.atan2(from.y - spot.y, from.x - spot.x);
            outer:
            for (double r = back; r <= back + (6 * MCache.tilesz.x);
                 r += MCache.tilesz.x / 2) {
                for (int i = 0; i < 24; i++) {
                    // Outward from where we already are first, so the shortest
                    // walk is tried before the tidiest one.
                    double ang = lead + (((i + 1) / 2) * (Math.PI / 12)
                                         * (((i % 2) == 0) ? 1 : -1));
                    Coord2d cand = spot.add(Coord2d.sc(ang, r));
                    tried++;
                    if (overlap(cand, 0, foot, spot, 0, half)) { inStuff++; continue; }
                    // Somewhere to stand has to be somewhere one can stand.
                    if (blocked(cand, body, solid)) { inStuff++; continue; }
                    if (!lineOpen(field, cand, spot, stopShort)) { noLine++; continue; }
                    final Coord2d to = cand;
                    if (!walkTo(() -> to, 0.8)) { noWalk++; continue; }
                    Coord2d now = here();
                    if (now == null) continue;
                    if (overlap(now, 0, foot, spot, 0, half)) continue;
                    if (!lineOpen(field, now, spot, stopShort)) continue;
                    ok = true;
                    break outer;
                }
            }
        }
        if (!ok) {
            phase("place:noline");
            say(String.format("Tree Chopper: nowhere to stand for that spot "
                              + "(%d tried, %d in something, %d blocked line, "
                              + "%d unwalkable).", tried, inStuff, noLine, noWalk),
                Color.YELLOW);
            return false;
        }
        phase("place:lined");

        // Start the placement. Which log it is does not matter.
        //
        // It matters to nobody: the logs are identical and the order they go
        // down in was decided when the plan was made. What is needed is the
        // right-click that turns "carrying" into "placing", and that was made to
        // depend on finding the carried log in the object list — where it is
        // not always to be found, since a load on the shoulder is drawn on the
        // character rather than standing in the world.
        //
        // The renderer knows where it is, because it is drawing it. Ask the
        // renderer, the same way the bags on a cart are asked about.
        if (!placing()) startPlacing();
        // The plan says where the log's BOX must land. A placement positions the
        // OBJECT, and the two differ by the box's offset — so convert, or every
        // log lands half its own length away from where it was planned.
        Obstacles.Box lbox = logBox();
        Coord2d put = (lbox == null) ? spot : lbox.place(spot, 0);
        if (!placing() || !gui.map.placeAt(put, 0)) {
            // No ghost: the server would not free-place it. Putting it down
            // where we stand still empties our hands and still counts as
            // delivered — it is only untidy, and untidy beats stuck.
            say("Tree Chopper: no free placement offered — setting it down here.",
                Color.YELLOW);
            gui.map.wdgmsg("click", Coord.z, put.floor(posres), 1, 0);
        }
        if (!awaitPlaced(put, PLACE_TIMEOUT_MS)) {
            // Once more, from the top of the exchange.
            //
            // The ghost appearing and then vanishing with the log still on our
            // shoulder means the server ended the placement without making
            // anything — a refusal, and refusals here are usually momentary: a
            // step still finishing, a neighbour settling. Asking again costs a
            // second. Giving up costs the delivery.
            phase("place:retry");
            if (!placing()) startPlacing();
            if (placing()) gui.map.placeAt(put, 0);
            if (!awaitPlaced(put, PLACE_TIMEOUT_MS)) {
                say("Tree Chopper: the log wouldn't go down there.", Color.RED);
                return false;
            }
        }
        phase("place:done");
        delivered++;
        carriedId = 0;
        // Make sure the walker can see what we just put down.
        //
        // The route planner will not fetch an unknown hitbox itself — the
        // uncached lookup goes to disk and doing that on the thread that issues
        // clicks would stall the walk. So it treats anything it has not been
        // told about as thin air, which for a log we have this second placed in
        // its path is a route drawn straight through it.
        //
        // Nothing stops US asking, here, off that thread. One warm entry covers
        // every log of the same kind for the rest of the session.
        // Ask the CACHE to learn it, not just ourselves.
        //
        // Measuring a log now reads its resource layers directly, which answers
        // our question and teaches the client nothing — and the route planner
        // does not read resources, it reads the cached box map and treats
        // anything missing from it as thin air. So since measuring stopped
        // going through the cache, every log placed became invisible to the
        // walker: routes drawn straight through a pile it had just built.
        //
        // The cache is filled from a gob. Hand it the gob, here, off the thread
        // that must not stall for it.
        for (Gob g : logsNear()) {
            try {
                haven.automated.helpers.HitBoxes.addHitBox(g);
            } catch (RuntimeException ignored) {
            }
        }
        status("Delivered " + delivered + " logs.");
        return true;
    }

    /**
     * Turn carrying into placing.
     *
     * The object one is carrying can be right-clicked, and where it is on screen
     * is a question for the thing drawing it. Failing that, the gob if there
     * happens to be one — but that is the fallback now rather than the method,
     * because it is the half that keeps not being there.
     */
    private void startPlacing() throws InterruptedException {
        // Wait for the log to exist, then right-click it.
        //
        // This already works — it is how every log that does get placed gets
        // placed. What it is not is instant: a log taken off a cart is made by
        // the server, and asking for it in the same breath as the lift finishes
        // sometimes asks too early. The first log of a load is found because by
        // then it has arrived; the next is not, and the difference is a fraction
        // of a second rather than anything about the log.
        //
        // So wait for it rather than replacing the mechanism around it.
        Gob held = heldLog();
        for (int i = 0; (held == null) && carrying() && i < 12; i++) {
            check();
            Thread.sleep(150);
            held = heldLog();
        }
        if (held == null) return;
        rightClick(held);
        awaitPlacing(2000);
    }

    private boolean awaitPlacing(long ms) throws InterruptedException {
        long deadline = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (placing()) return true;
            Thread.sleep(80);
        }
        return false;
    }

    /** Finish a placement that was already in progress when we looked. */
    private void finishPlacing() throws InterruptedException {
        Coord2d spot = stackSpot();
        if (spot == null) spot = here();
        if (spot != null) gui.map.placeAt(spot, 0);
        Thread.sleep(400);
    }

    /**
     * Where the next log goes, and where the rest of this load will go after it.
     *
     * Planned as a set rather than one at a time, because the parking spot has
     * to avoid all of them. Deciding each placement only when its turn comes
     * means the cart is parked before anyone knows what ground the load needs,
     * and the answer to "where shall I put the cart" turns out to be "on the
     * fourth log".
     *
     * Everything is measured with the collision data the walker uses — the boxes
     * Shift+B draws — so the packing, the routing between spots and the parking
     * all believe in the same shapes. A private measurement here would be a
     * second opinion, and a second opinion about size is logs stacked at a
     * spacing nothing else agrees with.
     */
    private List<Coord2d> stackPlan(int n) { return stackPlan(n, null, true); }

    private List<Coord2d> stackPlan(int n, Blocker extra, boolean withCart) {
        haven.Area a = dropArea.tiles(gui);
        if (a == null) return new ArrayList<>();
        Obstacles.Box lb = logBox();
        if (lb == null) return new ArrayList<>();       // not yet knowable
        Coord2d half = lb.half;

        // Sweep finely and take the first spot that fits.
        //
        // Spacing was worked out arithmetically before — a log's width plus a
        // gap — and that only packs tightly if the width is exactly right. It is
        // one number, derived from data I do not control, and being wrong by a
        // factor leaves a log-sized hole beside every log, which is what the
        // pile looked like.
        //
        // The overlap test does not need that number to be right. It asks the
        // hitboxes directly, and hitboxes are what "touching" means. So the
        // lattice is made much finer than any log and the first position that
        // does not overlap anything wins: the result is tangential by
        // construction, at the resolution of the step, whatever a log turns out
        // to measure.
        double x0 = (a.ul.x * MCache.tilesz.x) + half.x;
        double y0 = (a.ul.y * MCache.tilesz.y) + half.y;
        double x1 = (a.br.x * MCache.tilesz.x) - half.x;
        double y1 = (a.br.y * MCache.tilesz.y) - half.y;

        // Start where the pile got to, not at the corner.
        //
        // A fine lattice is what makes the packing tight, and it is also what
        // makes starting from the corner impossible: a delivery area can be a
        // thousand tiles across, and six steps to the tile over that is tens of
        // millions of positions to test before reaching the end of a pile that
        // is already there. Every log would cost more than the one before it.
        //
        // The pile only ever grows forwards, so the ground behind the front has
        // been tested already and will not have changed. Resuming from the front
        // makes a placement cost the width of one log instead of the width of
        // the world — and the cursor is remembered, so a session that picks the
        // job back up does not start by re-proving all of it.
        if (fillAt != null && withCart) {
            y0 = Math.max(y0, Math.min(fillAt.y, y1));
            if (fillAt.y >= y0) x0 = Math.max(x0, Math.min(fillAt.x, x1));
        }

        List<Blocker> solid = blockers(withCart);
        if (extra != null) solid.add(extra);
        List<Coord2d> plan = new ArrayList<>();
        boolean firstRow = true;

        // Slide until it touches, rather than trying every notch.
        //
        // A lattice can only ever pack to its own resolution: at a sixth of a
        // tile every log sits up to a sixth of a tile from its neighbour, and
        // making that tighter means testing more positions, over a delivery area
        // that may be a thousand tiles across. Resolution and cost trade off
        // against each other and neither is what was wanted.
        //
        // Neither is needed. When a position fails, WHY it failed is known — the
        // box it ran into — and so is the exact distance that would clear it:
        // the far edge of that box, plus our own half-width. Jumping straight
        // there lands touching. It is exact rather than fine, so the packing is
        // as tight as the shapes allow, and each log costs one test per obstacle
        // in its way instead of one per notch of the world.
        for (double y = y0; y <= y1 && plan.size() < n; firstRow = false) {
            double from = firstRow ? x0 : ((a.ul.x * MCache.tilesz.x) + half.x);
            // How far down this row actually reaches, so the next one can sit
            // against it.
            //
            // Stepping by a log's own width assumes a row contains nothing but
            // our own logs at our own angle. It usually does not: a log already
            // on the ground, lying at whatever angle it was dropped, pushes our
            // logs aside within the row and reaches further down than they do.
            // The next row then starts against a log that is not there, and the
            // visible result is one tidy row and a gap before the next.
            double reach = y + half.y;
            for (double x = from; x <= x1 && plan.size() < n; ) {
                Coord2d w = new Coord2d(x, y);
                double clear = clearX(w, half, solid, plan);
                if (clear > x) {
                    // Ran into something. Resume touching its far side.
                    x = clear;
                    continue;
                }
                plan.add(w);
                fillAt = new Coord2d(x, y);
                reach = Math.max(reach, y + half.y);
                x += 2 * half.x;                    // the next one starts touching
            }
            // Only our own logs decide where the next row sits.
            //
            // Counting everything near the row was wrong in a way that scales
            // badly: one tall object anywhere along it — a cart, say — pushes
            // the WHOLE next row past that object's far edge, and every row
            // after inherits the gap. What should have been a hole beside the
            // cart becomes a stripe of empty ground across the entire area.
            //
            // Sliding around obstacles is already handled within a row, which is
            // where it belongs. A row's depth is the depth of the logs in it.
            y = reach + half.y;                     // next row rests on this one
        }
        return plan;
    }

    private Coord2d stackSpot() {
        List<Coord2d> plan = stackPlan(1);
        return plan.isEmpty() ? null : plan.get(0);
    }

    /**
     * Show the whole intention before acting on any of it.
     *
     * Every placement of this load, at the footprint it will occupy, plus the
     * cart where it is about to be parked. Published the moment it is worked out
     * and before anything moves, because the interesting failures are all
     * decided at that instant — a spot that is not against the edge, two that
     * are not touching, a cart standing on the fourth one. Afterwards there is
     * only the wreckage to look at.
     */
    private void showPlan(List<Coord2d> plan, Coord2d park, Coord2d parkHalf,
                          Coord2d cartHalf) {
        List<double[][]> out = new ArrayList<>();
        Obstacles.Box lb = logBox();
        Coord2d half = (lb == null) ? new Coord2d(MCache.tilesz.x, MCache.tilesz.x / 2)
                                    : lb.half;
        for (Coord2d c : plan) out.add(box(c, 0, half));
        if (park != null && parkHalf != null) {
            out.add(box(park, 0, parkHalf));            // the ground reserved
            if (cartHalf != null) out.add(box(park, 0, cartHalf));  // the cart itself
        }
        haven.automated.movement.MoveDebug.enabled = true;
        haven.automated.movement.MoveDebug.reserved(out);
    }

    /** A rectangle as the debug layer wants it. */
    private static double[][] box(Coord2d at, double ang, Coord2d half) {
        double c = Math.cos(ang), s = Math.sin(ang);
        double[] xs = new double[4], ys = new double[4];
        double[][] corner = {{-half.x, -half.y}, {half.x, -half.y},
                             {half.x, half.y}, {-half.x, half.y}};
        for (int i = 0; i < 4; i++) {
            xs[i] = at.x + (corner[i][0] * c) - (corner[i][1] * s);
            ys[i] = at.y + (corner[i][0] * s) + (corner[i][1] * c);
        }
        return new double[][]{xs, ys};
    }

    /**
     * Something on the ground, as a box in the world.
     *
     * {@code at} is the middle of the BOX, not the middle of the object. Those
     * differ whenever the collision shape is offset from its owner, which is
     * most of the time, and conflating them puts every test half a log out.
     */
    /**
     * Is the run from here to there open, stopping short of the destination?
     *
     * The tail of the line is inside the thing being approached, and the things
     * packed against it, so it is excluded — what is being asked is whether the
     * ground BETWEEN is crossable, not whether the destination is empty.
     */
    private static boolean lineOpen(Obstacles.Field field, Coord2d from, Coord2d to,
                                    double stopShort) {
        Coord2d d = to.sub(from);
        double len = d.abs();
        if (len <= stopShort) return true;          // already inside the last leg
        Coord2d end = from.add(d.mul((len - stopShort) / len));
        return field.segClearOf(from, end, MoveProfile.FOOT_RADIUS);
    }

    private static final class Blocker {
        final Coord2d at, half;
        final double ang;
        Blocker(Coord2d at, double ang, Coord2d half) {
            this.at = at; this.ang = ang; this.half = half;
        }

        static Blocker of(Gob g, Obstacles.Box box) {
            double ang;
            try {
                ang = g.a;
            } catch (RuntimeException e) {
                ang = 0;
            }
            return new Blocker(box.at(g.rc, ang), ang, box.half);
        }
    }

    /**
     * Everything near the delivery area that a log cannot be put on top of.
     *
     * Logs, the cart, and anything else standing there — read from the same
     * collision boxes the walker routes around. Not the log on our own shoulder:
     * it is a gob, and it is exactly where we are, so counting it makes wherever
     * we stand look occupied.
     */
    private List<Blocker> blockers(boolean withCart) {
        List<Blocker> out = new ArrayList<>();
        Gob held = heldLog();
        Gob cart = withCart ? null : cart();
        long self = (gui.map == null) ? -1 : gui.map.plgob;
        Coord2d centre = dropArea.centre(gui);
        if (centre == null) return out;
        double reach = Math.max(dropArea.size.x, dropArea.size.y) * MCache.tilesz.x;
        for (Gob g : Utils.getAllGobs(gui)) {
            // Ourselves, never. We have a hitbox like anything else and we are
            // standing in the delivery area by definition — so counting it means
            // the ground under our feet is not available, the pile starts
            // wherever we happened to be rather than at the edge, and the moment
            // we step aside the reason for that is gone. A plan is about where
            // things will REST; we are the one thing in the area guaranteed to
            // move.
            if (g.id == self) continue;
            if (held != null && g.id == held.id) continue;
            // And not the cart, when the cart is the thing being placed.
            if (cart != null && g.id == cart.id) continue;
            if (g.rc == null || g.rc.dist(centre) > reach) continue;
            String rn = resName(g);
            if (rn == null) continue;
            Obstacles.Box box = Obstacles.boxOf(g);
            if (box == null) continue;                  // nothing known: not solid
            out.add(Blocker.of(g, box));
        }
        return out;
    }

    private boolean blocked(Coord2d at, Coord2d half, List<Blocker> solid) {
        for (Blocker b : solid)
            if (overlap(at, 0, half, b.at, b.ang, b.half)) return true;
        return false;
    }

    /**
     * The smallest x at or after {@code at} where a log of this size fits.
     *
     * Returns the given x when nothing is in the way; otherwise the x at which
     * it would rest against whatever it hit — its far edge plus our own
     * half-width, so the two touch and do not overlap. Everything already on the
     * ground and everything already planned is considered, and the furthest of
     * them wins, since clearing the nearest may still leave us inside another.
     */
    private double clearX(Coord2d at, Coord2d half, List<Blocker> solid,
                          List<Coord2d> planned) {
        double want = at.x;
        for (Blocker b : solid) {
            if (!overlap(new Coord2d(want, at.y), 0, half, b.at, b.ang, b.half)) continue;
            want = Math.max(want, edgeX(b) + half.x);
        }
        for (Coord2d q : planned) {
            if (!overlap(new Coord2d(want, at.y), 0, half, q, 0, half)) continue;
            want = Math.max(want, q.x + half.x + half.x);
        }
        return want;
    }

    /** How far a blocker reaches along x, at whatever angle it is lying. */
    private static double edgeX(Blocker b) {
        double c = Math.cos(b.ang), s = Math.sin(b.ang);
        return b.at.x + Math.abs(c * b.half.x) + Math.abs(s * b.half.y);
    }

    /** How much contact counts as clearance rather than collision. A hundredth
     *  of a world unit: far below anything visible, far above the rounding of
     *  the arithmetic that produces tangency. */
    private static final double TOUCHING = 0.01;

    /** Separating-axis test for two rectangles. */
    private static boolean overlap(Coord2d ac, double aa, Coord2d ah,
                                   Coord2d bc, double ba, Coord2d bh) {
        double[][] axes = {
            {Math.cos(aa), Math.sin(aa)}, {-Math.sin(aa), Math.cos(aa)},
            {Math.cos(ba), Math.sin(ba)}, {-Math.sin(ba), Math.cos(ba)},
        };
        double dx = bc.x - ac.x, dy = bc.y - ac.y;
        for (double[] ax : axes) {
            double gap = Math.abs((dx * ax[0]) + (dy * ax[1]));
            // Touching is not overlapping.
            //
            // Without that hair of tolerance, two boxes placed exactly edge to
            // edge — which is the whole object of the packing — report as
            // colliding. The consequences are not local: a row placed tangent to
            // the row above it collides with every log in it, so the solver
            // shoves the new row a full log to the right for each one, and what
            // comes out is a second column offset from the first with a gap
            // where the row should have been. It reads as a spacing problem and
            // is a comparison problem.
            if (gap > spread(ah, aa, ax) + spread(bh, ba, ax) - TOUCHING) return false;
        }
        return true;
    }

    /** How far a rectangle reaches along an axis, from its middle. */
    private static double spread(Coord2d half, double ang, double[] ax) {
        double c = Math.cos(ang), s = Math.sin(ang);
        return (Math.abs(((c * ax[0]) + (s * ax[1])) * half.x)
              + Math.abs(((-s * ax[0]) + (c * ax[1])) * half.y));
    }

    /** A log's own size, from the shared collision data. */
    /**
     * A log's footprint, or null if nothing is known about one yet.
     *
     * Null rather than a guess. Everything downstream — how tightly to pack,
     * where the cart may stand, what to draw — is derived from this one shape,
     * so a number invented here is not a small inaccuracy, it is a plan about an
     * object that does not exist. Waiting until a log has actually been seen
     * costs a moment; guessing costs the whole delivery.
     */
    private Obstacles.Box logBox() {
        for (Gob g : logsNear()) {
            Obstacles.Box b = Obstacles.boxOf(g);
            if (b == null) continue;
            if (!sizeSaid) {
                sizeSaid = true;
                say(String.format(
                    "Tree Chopper: a log is %.2f x %.2f tiles, box offset %.2f, %.2f.",
                    (2 * b.half.x) / MCache.tilesz.x, (2 * b.half.y) / MCache.tilesz.x,
                    b.off.x / MCache.tilesz.x, b.off.y / MCache.tilesz.x), Color.WHITE);
            }
            remember(b);
            return b;
        }
        return known;
    }

    /**
     * What a log measures, kept beyond the sight of one.
     *
     * A load in a cart is not a set of objects — it is drawn as part of the cart
     * — so a bot that arrives with six logs aboard and none on the ground can
     * see no log anywhere in the world. Asked how big one is, it can only
     * honestly say it does not know, and then it cannot plan the delivery it
     * came to make. The cart being full is precisely when the answer matters and
     * precisely when nothing is there to measure.
     *
     * A log's size is a fact about the game rather than about this moment, so it
     * is written down the first time one is seen — felling a tree, lifting one
     * off the ground, carrying one — and read back on any later run.
     */
    private Obstacles.Box known = null;

    private void remember(Obstacles.Box b) {
        if (b == null || known != null) return;
        known = b;
        try (java.io.PrintWriter w =
                 new java.io.PrintWriter(Anchor.dataFile("treechopper-logbox.txt"))) {
            w.println(b.off.x + " " + b.off.y + " " + b.half.x + " " + b.half.y);
        } catch (Exception ignored) {
        }
    }

    private void recall() {
        java.io.File f = Anchor.dataFile("treechopper-logbox.txt");
        if (!f.isFile()) return;
        try (java.io.BufferedReader r =
                 new java.io.BufferedReader(new java.io.FileReader(f))) {
            String[] p = String.valueOf(r.readLine()).trim().split("\s+");
            if (p.length < 4) return;
            known = new Obstacles.Box(
                new Coord2d(Double.parseDouble(p[0]), Double.parseDouble(p[1])),
                new Coord2d(Double.parseDouble(p[2]), Double.parseDouble(p[3])));
        } catch (Exception ignored) {
        }
    }

    /**
     * Somewhere to leave the cart that does not spoil the delivery.
     *
     * Two things it must miss: the ground the load is about to be stacked on,
     * and the room the character needs to walk between those spots and the cart.
     * So the stack is planned first and the parking is chosen against it —
     * nearest spot to where we already are that fouls none of it.
     */
    /** The ground a parked cart is promised, its own size plus room to pass. */
    private Coord2d parkRoom() {
        Gob cart = cart();
        Obstacles.Box cb = (cart == null) ? null : Obstacles.boxOf(cart);
        Coord2d ch = (cb == null) ? new Coord2d(MCache.tilesz.x, MCache.tilesz.x) : cb.half;
        // Room for the cart, room to walk past it, and room for the fact that a
        // towed load stops where it stops.
        //
        // A cart is parked by walking to a spot and letting go; it settles a
        // settling-distance behind the puller, and that distance is measured
        // rather than commanded. Reserving only the cart's own size therefore
        // reserves the wrong ground — the cart lands beside the reservation and
        // on the pile.
        //
        // Two ways out of that and only one of them works. Insisting the cart
        // land exactly on the spot asks for something the game does not offer.
        // Re-planning the logs around wherever it stopped throws away the plan
        // that the spot was chosen to protect, which is the whole point of
        // having planned. So the reservation simply covers the imprecision: any
        // landing the mechanic can produce is inside ground already promised to
        // the cart, and the logs keep the places they were given.
        double slack = MoveProfile.FOOT_RADIUS + settleDist() + (MCache.tilesz.x / 2);
        return new Coord2d(ch.x + slack, ch.y + slack);
    }

    /** How far behind the puller a load comes to rest, as measured. */
    private double settleDist() {
        try {
            Cart c = MoveProfile.detect(gui).cart;
            if (c != null) return c.settle;
        } catch (RuntimeException ignored) {
        }
        return 1.5 * MCache.tilesz.x;
    }

    /**
     * Every spot the cart could legally stand, nearest first.
     *
     * Legal here means two things and neither is about routing: the cart's own
     * footprint clears everything already on the ground, and standing there
     * costs the load none of the places it needs. Whether the cart can be
     * BROUGHT to one is a different question with a different answer, and the
     * hauler is the only thing that can answer it — so this offers candidates
     * rather than picking one.
     */
    private List<Coord2d> parkSpots(List<Coord2d> plan) {
        List<Coord2d> out = new ArrayList<>();
        Coord2d me = here();
        Gob cart = cart();
        if (me == null || cart == null) return out;
        Coord2d room = parkRoom();
        Obstacles.Box lb = logBox();
        Coord2d lh = (lb == null) ? new Coord2d(MCache.tilesz.x, MCache.tilesz.x / 2)
                                  : lb.half;
        List<Blocker> solid = blockers(false);

        for (double r = 2 * MCache.tilesz.x; r <= 20 * MCache.tilesz.x;
             r += 2 * MCache.tilesz.x) {
            for (int i = 0; i < 16; i++) {
                Coord2d c = me.add(Coord2d.sc(i * 2 * Math.PI / 16, r));
                if (blocked(c, room, solid)) continue;
                // Clear of every planned log, at the room a cart needs — which
                // includes the width a body needs to walk past it, because a
                // spot the character cannot get by is a spot the pile cannot be
                // reached through.
                boolean clashes = false;
                for (Coord2d q : plan) {
                    if (overlap(c, 0, room, q, 0, lh)) { clashes = true; break; }
                }
                if (clashes) continue;
                out.add(c);
            }
        }
        return out;
    }

    private Coord2d parkSpot(int n) {
        Coord2d me = here();
        Gob cart = cart();
        if (me == null || cart == null) return null;
        Obstacles.Box cbox = Obstacles.boxOf(cart);
        Coord2d ch = (cbox == null) ? new Coord2d(MCache.tilesz.x, MCache.tilesz.x)
                                    : cbox.half;

        // Reserve generously, because where the cart ENDS UP is not exactly
        // where the character stops. A load settles somewhere behind whoever was
        // pulling it, along the last direction of travel, and the settling
        // distance is measured rather than known. So the ground promised to the
        // cart is its own size plus that slack plus a body's width to get past
        // it — an over-reservation costs a couple of stacking spots, while an
        // under-reservation costs the placement that lands under the cart.
        // The hauler puts the cart where it is asked, so the reservation is the
        // cart plus room to walk past it — not a guess at where it might drift.
        double slack = MoveProfile.FOOT_RADIUS + (MCache.tilesz.x / 2);
        Coord2d room = new Coord2d(ch.x + slack, ch.y + slack);

        // What the ground can take at all, cart aside.
        //
        // Insisting the whole load fits is the wrong bar: a delivery area with
        // room for three logs cannot be made to hold six by parking elsewhere,
        // so every candidate fails, no spot is chosen, and the cart is left
        // exactly where it was — on the ground the load needed. The cart's job
        // is not to make room that does not exist, it is not to take any away.
        int fits = stackPlan(n, null, false).size();

        List<Blocker> solid = blockers(false);
        for (double r = 2 * MCache.tilesz.x; r <= 16 * MCache.tilesz.x;
             r += 2 * MCache.tilesz.x) {
            Coord2d best = null;
            double bestD = Double.MAX_VALUE;
            for (int i = 0; i < 16; i++) {
                Coord2d c = me.add(Coord2d.sc(i * 2 * Math.PI / 16, r));
                if (blocked(c, room, solid)) continue;
                // The question is not "does this spot miss the plan I made
                // without it" — that plan is about a world with no cart in it,
                // and it stops describing anything the moment the cart is
                // parked. The question is whether the load still fits WITH the
                // cart here. So the plan is made again, with the cart in it.
                // Planned without the cart where it currently stands — it is
                // about to be somewhere else — and with it where it is going.
                if (stackPlan(n, new Blocker(c, 0, room), false).size() < fits) continue;
                double d = c.dist(me);
                if (d < bestD) { bestD = d; best = c; }
            }
            if (best != null) return best;
        }
        return null;
    }

    // ── The cart ─────────────────────────────────────────────────────────────

    /**
     * Get the cart parked within working distance of a spot.
     *
     * Left where it is if it is already near enough — hauling it three tiles
     * costs more than carrying a log those three tiles, and moving it at all
     * means threading it back out through the trees it is standing among.
     * Otherwise it is picked up, towed over and set down, and if the towing walk
     * cannot get all the way in it is set down wherever it reached: a cart a
     * little way off is a longer carry, while a cart still in our hands is no
     * chopping at all.
     */
    private boolean stationCart(Coord2d work) throws InterruptedException {
        Gob c = fetchCart();
        if (c == null) return true;                     // nothing to station
        if (!towing() && c.rc.dist(work) <= CART_WORK_TILES * MCache.tilesz.x)
            return true;                                // close enough already
        if (!towing() && !pickCartUp()) {
            say("Tree Chopper: couldn't pick the cart up to move it.", Color.YELLOW);
            return true;                                // work without it
        }
        status("Bringing the cart to the trees...");
        walkTo(() -> work, CART_PARK_TILES);            // best effort
        if (setCartDown()) { parkFails = 0; return true; }
        // Two ways this can be true and only one of them is worth retrying.
        // Whatever is refusing the click is not going to stop refusing it
        // because we asked a third time, and looping on it is the freeze.
        if (++parkFails >= 3) {
            say("Tree Chopper: giving up on the cart — stopping.", Color.RED);
            return false;
        }
        return true;
    }

    private int parkFails = 0;

    private boolean towing() {
        try {
            return MoveProfile.detect(gui).cart != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The cart we are working with: the one in hand, else the one we have been
     *  using, else the nearest one there is. */
    /**
     * Where the cart was last seen, so it can be gone back to.
     *
     * A cart out of view is not a cart that has ceased to exist, but every
     * question the bot asks about one is answered from the object list — so the
     * moment it drops out of range the cart becomes "no cart in sight" and the
     * job stops. That happens routinely: it is parked among the trees, the
     * character runs from an animal, and the run ends holding a log with a
     * perfectly good cart forty tiles away.
     *
     * A remembered position is enough. Walking back to it brings the cart into
     * view, and being in view is all the rest of the code needs.
     */
    private Coord2d cartAt = null;

    /**
     * Get the cart in view, going back for it if that is what it takes.
     *
     * @return the cart, or null if it is genuinely not to be found.
     */
    private Gob fetchCart() throws InterruptedException {
        Gob c = cart();
        if (c != null) return c;
        if (cartAt == null) return null;
        say("Tree Chopper: the cart's out of sight — going back to where I left it.",
            Color.WHITE);
        final Coord2d to = cartAt;
        if (!walkTo(() -> to, 4)) {
            say("Tree Chopper: couldn't get back to the cart.", Color.RED);
            return null;
        }
        c = cart();
        if (c == null) {
            say("Tree Chopper: the cart isn't where I left it.", Color.RED);
            cartAt = null;
        }
        return c;
    }

    private Gob cart() {
        try {
            Cart c = MoveProfile.detect(gui).cart;
            if (c != null) {
                cartId = c.gobId;
                Gob g = gob(cartId);
                if (g != null) cartAt = g.rc;
                return g;
            }
        } catch (RuntimeException ignored) {
        }
        Gob known = (cartId == 0) ? null : gob(cartId);
        if (known != null) { cartAt = known.rc; return known; }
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
        if (best != null) cartAt = best.rc;
        return best;
    }

    /**
     * Let go of the cart.
     *
     * Asked ONCE, because it is a toggle.
     *
     * Picking a cart up and putting it down are the same click, so a retry does
     * not make a dropped message more likely to land — it undoes the one that
     * did. Re-asking every two seconds produced exactly that: down, up, down,
     * up, for as long as the timer ran, which is not a stuck cart but a bot
     * fighting itself. Whether the state has caught up is a question for the
     * detector, and the answer to a slow detector is to wait, not to click
     * again.
     */
    private boolean setCartDown() throws InterruptedException {
        if (!towing()) return true;
        status("Setting the cart down...");
        Gob c = cart();
        if (c == null) return true;
        Integer wore = Cart.lookOf(c);
        Cart.lift(gui, c);
        // Give the click time to land, then say what we did.
        //
        // Waiting for the detector to work it out on its own is waiting for
        // evidence that may not exist: it recognises a parked cart by what a
        // parked one of its kind looks like, and in a wood there is no second
        // cart to have learned that from. So it holds its belief, we hold our
        // status line, and the cart sits on the ground between us.
        Thread.sleep(600);
        Cart.letGo(gob(c.id), wore);
        long deadline = System.currentTimeMillis() + LIFT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (!towing()) {
                // Tell the walker we meant it.
                //
                // The walker watches for a load coming off the rope, because a
                // cart that fouls a gatepost is simply left behind with nothing
                // in the protocol to announce it — so it goes back and fetches
                // it. That is right when the rope broke and exactly wrong when
                // we untied it: park the cart, and the next walk anywhere sees a
                // cart we were towing and are not, decides it was dropped by
                // accident, walks back and picks it up again.
                //
                // Losing it and putting it down look identical from outside. The
                // difference is intent, and intent is ours to declare.
                steer.forgetTow();
                return true;
            }
            Thread.sleep(150);
        }
        say("Tree Chopper: the cart won't go down — it may be stuck on something.",
            Color.YELLOW);
        return false;
    }

    private boolean pickCartUp() throws InterruptedException {
        if (towing()) return true;
        Gob c = fetchCart();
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

    /**
     * A spot just outside the nearest edge of an area, from where we stand.
     *
     * Null when the area is not on this level, which is the caller's cue to do
     * the long journey first.
     */
    private Coord2d edgeOf(Anchor area) {
        haven.Area a = area.tiles(gui);
        Coord2d me = here();
        if (a == null || me == null) return null;
        double x0 = a.ul.x * MCache.tilesz.x, y0 = a.ul.y * MCache.tilesz.y;
        double x1 = a.br.x * MCache.tilesz.x, y1 = a.br.y * MCache.tilesz.y;
        double pad = 2 * MCache.tilesz.x;
        double cx = Math.max(x0, Math.min(me.x, x1));
        double cy = Math.max(y0, Math.min(me.y, y1));
        double dl = Math.abs(me.x - x0), dr = Math.abs(me.x - x1);
        double dt = Math.abs(me.y - y0), db = Math.abs(me.y - y1);
        double best = Math.min(Math.min(dl, dr), Math.min(dt, db));
        if (best == dl) return new Coord2d(x0 - pad, cy);
        if (best == dr) return new Coord2d(x1 + pad, cy);
        if (best == dt) return new Coord2d(cx, y0 - pad);
        return new Coord2d(cx, y1 + pad);
    }

    /** Cross the world to an area, doorways and all. */
    private boolean goTo(Anchor area) throws InterruptedException {
        Traveller.Result r = travel.travelTo(area);
        if (r == Traveller.Result.ARRIVED) return true;
        return false;
    }

    private boolean walkTo(java.util.function.Supplier<Coord2d> target, double tolTiles)
            throws InterruptedException {
        // What we are carrying is not an obstacle to us.
        steer.carried.clear();
        Gob h = heldLog();
        if (h != null) steer.carried.add(h.id);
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

    private boolean atArea(Anchor area, int margin) {
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return false;
        return area.contains(gui, me.rc.floor(MCache.tilesz), margin);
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
        return nearest(TreeChopper::isTree);
    }

    private Gob nearestLog() {
        return nearest(TreeChopper::isLog);
    }

    /**
     * The log we are carrying — by identity, not by proximity.
     *
     * "The nearest log to me" is the same thing right up until logs are stacked
     * touching each other, which is the entire point of the delivery area: then
     * the nearest one is somebody else's, already on the ground, and the
     * right-click that was meant to start a placement instead prods a log we
     * have no business touching. Nothing happens, no ghost appears, and the
     * placement reports that none was offered.
     *
     * We know which one it is, because we picked it up.
     */
    private long carriedId = 0;

    private Gob heldLog() {
        if (carriedId != 0) {
            Gob g = gob(carriedId);
            if (g != null) return g;
        }
        // Identity is preferred and is not always available.
        //
        // It is recorded the instant a lift succeeds, and the log's gob does not
        // always exist that instant — a log taken off a cart is a thing the
        // server has only just made. Nothing then remembers what we are holding,
        // the right-click that would begin a placement is never sent, and the
        // character stands over the spot holding a log with no idea it has one.
        //
        // So when nothing is remembered but we are plainly carrying something,
        // the log on our own shoulder is claimed: while carried it sits AT us,
        // and nothing else can, because two bodies cannot share a tile. That is
        // a much tighter test than "the nearest log", which is what made
        // proximity unsafe in a tidy stack.
        if (!carrying()) return null;
        Gob me = (gui.map == null) ? null : gui.map.player();
        if (me == null) return null;
        // A tile, not half of one. A carried log is drawn on the shoulder, so
        // its position is near ours rather than exactly ours — and a tile is
        // still well inside the spacing of a stack.
        Gob best = null;
        double bestD = MCache.tilesz.x * 1.2;
        for (Gob g : logsNear()) {
            double d = g.rc.dist(me.rc);
            if (d < bestD) { bestD = d; best = g; }
        }
        if (best != null) carriedId = best.id;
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

    /** Did this probe land on something sitting ON the given cart? */
    private static boolean isBag(Object[] hit, long cartId) {
        if (hit == null || hit.length < 5) return false;
        if (!(hit[1] instanceof Integer)
            || ((Integer) hit[1]).longValue() != (int) cartId) return false;
        // A mesh of the cart is a thing on the cart. No mesh is the cart itself,
        // and clicking that picks the cart up.
        return (hit[4] instanceof Integer) && ((Integer) hit[4]) >= 0;
    }

    private interface NameTest { boolean ok(String rn); }

    /**
     * The nearest thing of this kind that is still part of the job.
     *
     * Membership is the map's to decide, not a rectangle's. The map grows over
     * whatever is standing outside the marked ground and lets go of whatever has
     * been carried away, so asking it is asking about the world as it is —
     * which is the whole reason it exists, and the reason there is no margin
     * here to get wrong.
     */
    private ChopMap map;

    /** How near to get before counting ground as looked at. */
    private static final double SIGHT_TILES = 8;

    public void useMap(ChopMap m) { this.map = m; }

    public ChopMap map() {
        if (map == null || !map.area.equals2(chopArea))
            map = new ChopMap(chopArea).exclude(dropArea);
        return map;
    }

    public String progressText() {
        if (chopArea == null) return "";
        ChopMap m = map();
        int left = m.size() - m.cleared();
        return left + " of " + m.size() + " tiles left";
    }

    /** Start the sweep over. */
    public void resetProgress() {
        if (chopArea != null) map().reset();
        say("Tree Chopper: progress reset.", Color.WHITE);
    }

    private Gob nearest(NameTest test) {
        Gob me = gui.map.player();
        if (me == null) return null;
        Gob best = null;
        double bestD = Double.MAX_VALUE;
        Gob hand = heldLog();
        for (Gob g : Utils.getAllGobs(gui)) {
            if (failed.contains(g.id)) continue;
            if (hand != null && g.id == hand.id) continue;   // already ours
            String rn = resName(g);
            if (rn == null || !test.ok(rn)) continue;
            if (!map().live(gui, g.rc.floor(MCache.tilesz))) continue;
            double d = g.rc.dist(me.rc);
            if (d < bestD) { bestD = d; best = g; }
        }
        return best;
    }

    private Gob nearest(NameTest test, haven.Area area) {
        return nearest(test, area, g -> true);
    }

    private Gob nearest(NameTest test, haven.Area area,
                        java.util.function.Predicate<Gob> want) {
        Gob me = gui.map.player();
        if (me == null) return null;
        Gob best = null;
        double bestD = Double.MAX_VALUE;
        for (Gob g : Utils.getAllGobs(gui)) {
            if (failed.contains(g.id)) continue;
            String rn = resName(g);
            if (rn == null || !test.ok(rn)) continue;
            if (!area.contains(g.rc.floor(MCache.tilesz))) continue;
            if (!want.test(g)) continue;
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

    /**
     * Did the log actually go down?
     *
     * The carry POSE was the only test, and the pose is not the fact. It can
     * linger after the log has left the shoulder, and when it does the bot
     * waits out both placement timeouts and announces that the log would not go
     * down — standing next to the log, on the ground, exactly where it asked
     * for it. Eight seconds and a failed delivery for a placement that worked.
     *
     * The log itself is the evidence and we know which one it is, because we
     * picked it up. A log that has been put down is a log lying at the SPOT
     * rather than riding on the character.
     *
     * The pose is still believed when it clears, since that is the quick
     * answer; this only stops the slow answer being wrong.
     */
    private boolean awaitPlaced(Coord2d put, long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            check();
            if (!carrying()) return true;
            // Or: the log has stopped being attached to us.
            //
            // Stated, not inferred. Lifting attaches the load to a bone of the
            // lifter — the LOG gets a Following aimed at the character — so the
            // attachment going away is the server saying it is down. Position
            // cannot answer this: the placement walks the character onto the
            // spot, so "the log is where I put it" and "the log is on my
            // shoulder" describe the same two coordinates, which is why judging
            // by distance did not help.
            if (carriedId != 0) {
                Gob g = gob(carriedId);
                if (g != null && !(g.getattr(haven.Moving.class) instanceof haven.Following)) {
                    say("Tree Chopper: the carry pose is still up but the log is "
                        + "no longer attached — it went down.", Color.YELLOW);
                    return true;
                }
            }
            Thread.sleep(100);
        }
        return false;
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
