package haven.automated.bot;

import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.MCache;
import haven.automated.movement.MoveDebug;
import haven.automated.movement.Steersman;
import haven.automated.world.Anchor;
import haven.automated.world.Traveller;

import java.awt.Color;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What every bot is, minus the job it does.
 *
 * Each bot written against this client so far grew its own copy of the same
 * scaffolding — a stop flag, a status line that also goes to chat, a lazily
 * built walker and traveller, an interruptible check — and each copy drifted.
 * That is the thing this class exists to stop, and it is the rule the whole
 * framework is built on:
 *
 * <p><b>If a second bot could conceivably need it, it does not belong in a
 * bot.</b> Put it here, or in one of the helpers this class exposes, and let
 * the bot be nothing but its job. See {@code FRAMEWORK.md}.
 *
 * <h2>What a subclass gets</h2>
 *
 * <ul>
 * <li>{@link #steer} — the walker, and {@link #travel} for crossing levels.</li>
 * <li>{@link #wait} — condition waits, never fixed sleeps.</li>
 * <li>{@link #act} — clicks, held items, flower menus, menu actions.</li>
 * <li>{@link #inv}, {@link #boxes} — carrying and containers.</li>
 * <li>{@link #craft}, {@link #vitals}, {@link #safe} — recipes, health, danger.</li>
 * <li>{@link #place} — putting carried objects down on a chosen spot.</li>
 * <li>{@link #status}/{@link #say} — reporting that reaches the window and the
 *     system chat, deduplicated so a polling loop cannot flood it.</li>
 * </ul>
 *
 * <h2>What a subclass owes</h2>
 *
 * Call {@link #check()} in every loop, and {@link #safe}.{@code fleeIfNeeded()}
 * between actions. Report failures with a reason. Never sleep a fixed length
 * waiting for the server.
 */
public abstract class Bot implements Runnable, Wait.Check {
    public final GameUI gui;

    /** What the bot is called in its own messages. */
    protected final String name;

    protected Steersman steer;
    protected Traveller travel;

    protected Wait wait;
    protected Act act;
    protected Inv inv;
    protected Containers boxes;
    protected Craft craft;
    protected Vitals vitals;
    protected Safety safe;
    protected haven.automated.bots.Upkeep upkeep;
    protected Placing place;
    protected Carry carry;
    protected Vehicles rides;

    /** Where status goes besides the chat — usually the bot's own window. */
    public Consumer<String> statusSink = null;

    /** A one-word description of what it is doing, for panels and stall
     *  reports. Cheap to set, and the first thing anyone asks. */
    public volatile String note = "idle";

    /** The flower-menu petal that eats a thing. */
    public String eatOption = "Eat";

    private volatile boolean stop = false;
    private String lastSaid = null;

    protected Bot(GameUI gui, String name) {
        this.gui = gui;
        this.name = name;
    }

    // ── Lifecycle ────────────────────────────────────────────────────────────

    public void halt() { stop = true; }

    public boolean stopping() { return stop; }

    /** Throws if the bot has been asked to stop. Call it in every loop; a loop
     *  without it cannot be turned off. */
    public void check() throws InterruptedException {
        if (stop || Thread.interrupted()) throw new InterruptedException();
    }

    /**
     * Build the helpers. Idempotent, so a bot can be started again.
     *
     * Subclasses that need to configure the walker should override, call
     * {@code super.rig()}, and adjust {@link #steer} afterwards.
     */
    protected void rig() {
        if (steer == null) {
            steer = new Steersman(gui);
            steer.statusSink = this::status;
        }
        if (travel == null && gui.botAreaManager != null) {
            travel = new Traveller(gui, gui.botAreaManager.world(), steer);
            travel.statusSink = this::status;
        }
        if (wait == null) wait = new Wait(this);
        if (act == null) {
            act = new Act(gui, wait);
            act.noteSink = s -> say(s, Color.YELLOW);
        }
        if (inv == null) inv = new Inv(gui, wait);
        if (boxes == null) boxes = new Containers(gui, wait, inv);
        if (craft == null) craft = new Craft(gui, wait, act);
        if (vitals == null) vitals = new Vitals(gui, wait, inv, act);
        if (place == null) place = new Placing(gui, wait, act);
        if (carry == null) {
            carry = new Carry(gui, wait, act, place, steer);
            carry.noteSink = s -> say(s, Color.YELLOW);
        }
        if (rides == null) {
            rides = new Vehicles(gui, wait, act, carry);
            rides.noteSink = s -> say(s, Color.YELLOW);
        }
        if (upkeep == null) {
            upkeep = new haven.automated.bots.Upkeep(gui, steer);
            upkeep.statusSink = this::status;
        }
        // From the bots' own shared marks, never from the framework's test
        // window — that window holds whatever was last being poked at.
        Needs.load(gui);
        upkeep.waterArea = Needs.waterArea(gui);
        upkeep.foodArea = Needs.foodArea(gui);
        if (safe == null) {
            safe = new Safety(gui, steer, wait);
            safe.statusSink = this::status;
            safe.saySink = s -> say(s, Color.YELLOW);
        }
        stop = false;
    }

    /**
     * Drink, and go and fill up if there is nothing to drink.
     *
     * Call between actions in any bot that runs unattended. Stamina runs out on
     * every job here, and a character who stops to do nothing about it is a
     * character who has quietly stopped working.
     *
     * @return false only if it needed water and could not get any.
     */
    public boolean drinkIfNeeded(double target) throws InterruptedException {
        if (upkeep == null) return true;
        if (vitals.stamina() >= target) return true;
        trace(String.format("drinkIfNeeded(stam %.0f%% < %.0f%%) -- Upkeep.ensureStamina",
                            vitals.stamina() * 100, target * 100));
        note = "drinking";
        // Something on the belt first; only fetch if there is nothing to drink.
        haven.automated.AUtils.drinkTillFull(gui, target, target);
        if (vitals.stamina() >= target) return true;
        Needs.load(gui);
        boolean ok = Supplies.refill(this, Needs.water);
        if (ok) haven.automated.AUtils.drinkTillFull(gui, target, target);
        return vitals.stamina() >= target;
    }

    /**
     * Fill every water container, whether or not the character is thirsty.
     *
     * Separate from {@link #drinkIfNeeded} on purpose. Drinking and refilling
     * are different jobs that happen to appear together: a character with full
     * skins needs no drink and may still want them topped up before a long run,
     * and a test of the refill that quietly drinks instead tests nothing.
     */
    public boolean refillWater() throws InterruptedException {
        Needs.load(gui);
        return Supplies.refill(this, Needs.water);
    }

    /** Fetch food from the marked cupboards and eat up to {@code upTo}. */
    public boolean eatFromStores(String food, double upTo) throws InterruptedException {
        Needs.load(gui);
        return Supplies.eatFrom(this, Needs.food, food, upTo);
    }

    // ── The helpers, for code that is not a subclass ─────────────────────────

    /*
     * A job frequently grows a part that is about the job rather than about the
     * bot — a fishing rig, a chopping map — and that part is not a subclass, so
     * the protected fields above are out of its reach. Handing it the whole
     * {@link Bot} and letting it ask is better than passing five helpers to
     * every constructor, and far better than the alternative these accessors
     * exist to prevent: the part quietly building its own {@code Wait} or
     * {@code Inv} and drifting from the one the bot is using.
     *
     * Named so as not to collide with the reporting methods bots already have
     * — several of them have a {@code vitals()} that returns a line of text for
     * a panel.
     */
    public Wait waits() { return wait; }
    public Act actions() { return act; }
    public Inv inventory() { return inv; }
    public Containers containers() { return boxes; }
    public Craft recipes() { return craft; }
    public Vitals meters() { return vitals; }
    public Safety safety() { return safe; }
    public Placing placer() { return place; }
    public Carry carrier() { return carry; }
    public Vehicles vehicles() { return rides; }
    public Steersman walker() { return steer; }

    // ── Reporting ────────────────────────────────────────────────────────────

    /**
     * A line of running commentary.
     *
     * Deduplicated with numbers masked out, so "2 tiles to go" repeating a
     * hundred times a second does not bury everything else — a polling loop that
     * floods the chat is a loop nobody reads.
     */
    public void status(String s) {
        if (statusSink != null) statusSink.accept(s);
        if (s == null) return;
        String key = s.replaceAll("[-+0-9.,]+", "#");
        if (key.equals(lastSaid)) return;
        lastSaid = key;
        gui.msg(MoveDebug.stamp() + s, Color.LIGHT_GRAY);
    }

    /** Something worth saying once, in colour, prefixed with the bot's name. */
    public void say(String s, Color c) {
        String line = name + ": " + s;
        lastSaid = line.replaceAll("[-+0-9.,]+", "#");
        gui.msg(MoveDebug.stamp() + line, c);
        if (statusSink != null) statusSink.accept(s);
    }

    /** Every step announces itself, so a log shows the path taken rather than
     *  leaving it to be inferred from which message failed. */
    public static boolean tracing = true;

    private String lastTrace = null;
    private int repeats = 0;

    public void trace(String what) {
        if (!tracing) return;
        if (what.equals(lastTrace)) {
            // Collapse a repeat rather than burying the log in it.
            if (++repeats % 20 != 0) return;
            gui.msg(MoveDebug.stamp() + "  -> " + what + " (x" + repeats + ")",
                    new Color(150, 150, 200));
            return;
        }
        lastTrace = what;
        repeats = 0;
        gui.msg(MoveDebug.stamp() + "  -> " + what, new Color(150, 150, 200));
    }

    public void fail(String s) { say(s, Color.RED); }
    public void warn(String s) { say(s, Color.YELLOW); }
    public void tell(String s) { say(s, Color.WHITE); }

    // ── Getting places ───────────────────────────────────────────────────────

    /** Where the character is, or null. */
    public Coord2d here() { return Gobs.here(gui); }

    /**
     * Is the character on or <em>beside</em> a mark?
     *
     * Forgiving by three tiles, and that is right for what it is usually asked:
     * "am I at the cupboards" means the room, and a bot that walks to a mark
     * full of furniture legitimately stops outside it.
     *
     * It is exactly wrong for a job that has to be standing <b>in</b> the marked
     * ground to work at all — see {@link #in}. Three tiles outside a thicket is
     * not in the thicket, and nothing about the character says so: it waits,
     * collects nothing, and eventually reports that the thicket must be marked
     * on the wrong tile. The mark was fine; the question was.
     */
    public boolean at(Anchor a) {
        trace("at(" + ((a == null) ? "null" : a.name) + ")");
        haven.Coord t = Gobs.hereTile(gui);
        return t != null && a != null && a.contains(gui, t, 3);
    }

    /** Is the character standing <b>inside</b> the mark? Exact, no skirt. */
    public boolean in(Anchor a) {
        haven.Coord t = Gobs.hereTile(gui);
        return t != null && a != null && a.contains(gui, t, 0);
    }

    /** How many tiles of a mark to try standing on before giving up. */
    public int standInTries = 12;
    /** Tight enough to land on the tile aimed at rather than beside it. */
    private static final double STAND_TOL = 0.4;

    /**
     * Get the character standing on a tile inside the mark.
     *
     * For the jobs where being in the marked ground <em>is</em> the work —
     * standing in a thicket to be bitten, standing on a spot to be reached by
     * something. {@link #goTo} is not that: its last leg aims at the middle of
     * the rectangle and it is best-effort by design, so it reports success from
     * beside the mark as readily as from inside it.
     *
     * Tiles are tried nearest first, and each attempt is judged by <b>where the
     * character actually ends up</b> rather than by what the walk returned. A
     * tolerance tight enough to guarantee landing on one particular tile is also
     * tight enough for the walker to report falling short of it while standing
     * on it, so the walk's own answer is the wrong thing to believe here. The
     * ground underfoot is not.
     *
     * @return true only if the character is genuinely inside the mark.
     */
    public boolean standIn(Anchor a) throws InterruptedException {
        if (a == null) return false;
        if (in(a)) return true;
        trace("standIn(" + a.name + ")");
        // Another level entirely is the traveller's problem, and its result is
        // deliberately ignored: what matters is what can be reached once it
        // stops, which is what the rest of this measures.
        if (a.tiles(gui) == null) goTo(a);
        haven.Area area = a.tiles(gui);
        if (area == null) {
            trace("standIn: the mark is not on this level");
            return false;
        }
        java.util.List<haven.Coord> tiles = new java.util.ArrayList<>();
        for (haven.Coord tc : area) tiles.add(tc);
        Coord2d me = here();
        if (me != null) {
            final Coord2d from = me;
            tiles.sort(java.util.Comparator.comparingDouble(c -> tileCentre(c).dist(from)));
        }
        int tried = 0;
        for (haven.Coord tc : tiles) {
            if (tried++ >= standInTries) break;
            check();
            status("Stepping into '" + a.name + "'...");
            final Coord2d to = tileCentre(tc);
            walkTo(() -> to, STAND_TOL);
            if (in(a)) return true;
        }
        trace("standIn -> still outside after " + tried + " tile(s)");
        return in(a);
    }

    /** The middle of a tile, in world coordinates. */
    public static Coord2d tileCentre(haven.Coord tc) {
        return new Coord2d((tc.x + 0.5) * MCache.tilesz.x,
                           (tc.y + 0.5) * MCache.tilesz.y);
    }

    /**
     * Cross to a mark, possibly through doors and across levels.
     *
     * Best-effort by design. Its last leg aims at the middle of the marked
     * rectangle, and a rectangle full of furniture has no middle to stand in —
     * so this legitimately reports failure while leaving the character right
     * beside the thing it was sent to. Treat "did not arrive" as "look around
     * and see", never as "give up": what matters is what is visible afterwards.
     */
    public boolean goTo(Anchor a) throws InterruptedException {
        trace("goTo(" + ((a == null) ? "null" : a.name) + ") -- Traveller.travelTo");
        if (travel == null) { trace("goTo: no Traveller"); return false; }
        clearForWalk("goTo");
        Traveller.Result r = travel.travelTo(a);
        trace("goTo -> " + r);
        return r == Traveller.Result.ARRIVED;
    }

    /**
     * Put down anything in hand before walking. Every walk, of either kind.
     *
     * An armed action is the normal state while one is running, and cancelling
     * wholesale would throw away work in flight -- but nothing mid-action
     * should be walking anywhere, and a flower menu grabs the mouse and the
     * keyboard, so walking with one up is walking nowhere.
     *
     * This lived inside {@link #walkTo} and so covered only one of the two ways
     * to walk. {@link #goTo} crosses levels through the Traveller and had no
     * such guard, which is how a mine cursor armed underground survived all the
     * way into the trip out for water and left the character standing still
     * with the clicks going nowhere.
     */
    protected void clearForWalk(String who) throws InterruptedException {
        if (act == null) return;
        if (act.menu() != null) {
            trace(who + ": a flower menu was open — closing it");
            act.clearMenu();
        }
        // Unconditionally, not when something thinks the cursor looks armed.
        // Both this and clearCursor used to gate on checkCursorImage, so an
        // action it failed to recognise meant no right-click was sent at all --
        // and the walk went out with a pickaxe in hand. A right-click on empty
        // ground costs nothing; missing one costs the whole walk.
        if (!Act.holdingLoad(gui)) {          // a held load is not an action
            String before = act.cursorName();
            Act.disarm(gui);
            // Say what the cursor was and what it became. root.cursor is set by
            // the server, so this distinguishes "the click never went" from
            // "the click went and the server did not act on it" -- which is the
            // one thing repeated guessing here has failed to settle.
            try { Thread.sleep(200); } catch (InterruptedException e) { throw e; }
            String after = act.cursorName();
            if (!java.util.Objects.equals(before, after) || !act.armed())
                trace(who + ": cursor " + before + " -> " + after);
            else
                trace(who + ": right-click sent, cursor still " + after);
        }
    }

    /** Walk to a point on this level. */
    public boolean walkTo(Supplier<Coord2d> to, double tolTiles)
            throws InterruptedException {
        Coord2d t = to.get();
        Coord2d me = here();
        trace(String.format("walkTo(%s, tol %.1f) from %s -- Steersman.walkTo",
                            (t == null) ? "null" : t.floor(MCache.tilesz).toString(),
                            tolTiles,
                            (me == null) ? "?" : me.floor(MCache.tilesz).toString()));
        // Put down anything armed before walking.
        //
        // An armed cursor eats map clicks: the walker issues a step, the server
        // reads it as "do it here", and the character does not move. The log
        // then shows click after click from an unchanged tile and a route being
        // replanned around somebody who never left — which looks like a
        // pathfinding fault and is not one.
        //
        // Only before a WALK. An armed action is the normal state while an
        // action is running, and cancelling it wholesale would throw away work
        // in flight; but nothing that is mid-action should be walking anywhere.
        // A menu grabs the mouse and the keyboard, so walking with one up is
        // walking nowhere. Same guard as the armed cursor below, same reason.
        clearForWalk("walkTo");
        steer.arriveTolTiles = tolTiles;
        Steersman.Result r = steer.walkTo(to);
        Coord2d now = here();
        trace("walkTo -> " + r + " now at "
              + ((now == null) ? "?" : now.floor(MCache.tilesz).toString()));
        // A walk that ended exactly where it began is worth explaining.
        //
        // The server simply ignores movement in several states — a line in the
        // water, a channelled action, a stun — and from the walker's side all of
        // them look identical: clicks go out, the position never changes, the
        // route is replanned around a character who never left. That reads as a
        // pathfinding fault and is not one, so the states that could account for
        // it get printed here rather than guessed at afterwards.
        if (r != Steersman.Result.ARRIVED && me != null && now != null
            && now.dist(me) < (MCache.tilesz.x / 2)) {
            trace("walkTo: did not move at all — " + whyStuck());
        }
        if (r == Steersman.Result.INTERRUPTED) throw new InterruptedException();
        return r == Steersman.Result.ARRIVED;
    }

    /** Everything about our own state that can stop the server moving us. */
    public String whyStuck() {
        StringBuilder b = new StringBuilder();
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            b.append("poses=").append((me == null) ? "?" : me.getPoses());
        } catch (RuntimeException e) {
            b.append("poses=unreadable");
        }
        b.append(" cursor=").append(act.cursorName())
         .append(" armed=").append(act.armed())
         .append(" busy=").append(Wait.busy(gui))
         .append(" hand=").append(gui.vhand != null)
         .append(" placing=").append(place.active())
         .append(" ").append(haven.automated.movement.MoveProfile.last());
        return b.toString();
    }

    /**
     * Walk somewhere a click on this object will actually work.
     *
     * Not merely near it — see {@link Approach}. A click is a straight run from
     * wherever you stand, so the line has to be empty at body width, which is
     * the same thing the framework has always verified before clicking a
     * doorway.
     */
    public boolean walkBeside(Gob g) throws InterruptedException {
        if (g == null) { trace("walkBeside(null)"); return false; }
        trace("walkBeside(" + Gobs.shortName(Gobs.name(g)) + " id " + g.id
              + " at " + g.rc.floor(MCache.tilesz) + ") -- Approach.to");
        clearForWalk("walkBeside");
        boolean ok = Approach.to(gui, steer, g, this::status, this::trace);
        trace("walkBeside -> " + ok);
        return ok;
    }

    /**
     * Walk somewhere a click on this patch of GROUND will actually work.
     *
     * The same rule as {@link #walkBeside(Gob)} — a click is a straight run —
     * for a spot with no object on it, which is what placing something is. The
     * walker routes there; only the last stretch has to be clear.
     *
     * It deliberately stops beside the spot rather than on it. A placement
     * refuses when the site has somebody standing on it, so arriving is the one
     * outcome worth ruling out.
     */
    public boolean walkBeside(Coord2d spot) throws InterruptedException {
        return walkBeside(spot, 1.5 * MCache.tilesz.x);
    }

    public boolean walkBeside(Coord2d spot, double standOff) throws InterruptedException {
        if (spot == null) { trace("walkBeside(null spot)"); return false; }
        trace("walkBeside(" + spot.floor(MCache.tilesz) + ") -- Approach.toSpot");
        boolean ok = Approach.toSpot(gui, steer, spot, standOff, this::status, this::trace);
        trace("walkBeside(spot) -> " + ok);
        return ok;
    }

    /**
     * Get within range of a spot with a clear line to it — and no closer.
     *
     * For actions that reach rather than touch. A plain {@code walkTo} with a
     * tolerance knows nothing about sight lines, so it walks in, finds the shot
     * blocked, and repositions from there; every one of those is a wasted trip.
     * See {@link Approach#within}.
     */
    public boolean walkInSight(Coord2d spot, double maxTiles) throws InterruptedException {
        if (spot == null) { trace("walkInSight(null)"); return false; }
        trace("walkInSight(" + spot.floor(MCache.tilesz) + ", " + maxTiles
              + " tiles) -- Approach.within");
        boolean ok = Approach.within(gui, steer, spot, maxTiles, this::status, this::trace);
        trace("walkInSight -> " + ok);
        return ok;
    }

    /**
     * Teleport to the hearth fire, and wait until we are actually there.
     *
     * The long way home for anything that has wandered — and everything on the
     * shoulder comes with you, which is what makes it the way to bring a boat
     * back rather than row it. It is a channelled action, so it can be
     * interrupted by being hit, and the only honest confirmation is that the
     * ground underneath has changed.
     *
     * Waited on rather than slept through. The old version of this in the
     * fishing script slept eight seconds and carried on regardless, which
     * cannot tell a completed teleport from one that was knocked out of you.
     *
     * @return true if the character actually moved somewhere else.
     */
    public boolean goHome() throws InterruptedException {
        trace("goHome() -- travel,hearth");
        Coord2d was = here();
        note = "travelling home";
        status("Travelling to the hearth fire...");
        gui.act("travel", "hearth");
        // The channel starts, then the character is somewhere else. Watch for
        // the SECOND of those.
        //
        // This used to wait out the busy meter first and only then look at the
        // position. Arrival is the position changing; the meter is whatever the
        // character happens to be doing, and it can stay up long after the
        // teleport has landed — so the run sat in a thirty-second wait having
        // already arrived, printing nothing, looking exactly like a bot that
        // teleported and then died.
        wait.until(() -> Wait.busy(gui), 2_000);
        boolean moved = wait.until(() -> {
            Coord2d now = here();
            if (now != null && was != null && now.dist(was) > 4 * MCache.tilesz.x)
                return true;
            // Or: the channel has finished and there is a hearth fire here.
            //
            // Displacement alone cannot answer this. Travelling home from
            // somewhere you are already standing moves you barely at all, so a
            // successful teleport read as "did not move", the trip home failed,
            // and the run stopped — with the character standing exactly where
            // it wanted to be. Being AT the hearth is the thing that was asked
            // for; how far it was is incidental.
            return !Wait.busy(gui) && atHearth();
        }, 30_000);
        trace("goHome -> " + (moved ? "arrived" : "did not move")
              + " (busy=" + Wait.busy(gui) + ", at hearth=" + atHearth() + ")");
        // Now let the arrival settle, briefly. Anything still running is not
        // worth thirty seconds of standing still.
        if (moved) wait.idle(gui, 5_000);
        if (!moved) warn("the hearth travel did not take — was it interrupted?");
        return moved;
    }

    /** The hearth fire. Known, not guessed — it is what the object inspector
     *  shows standing on one. */
    public static String HEARTH = "gfx/terobjs/pow";
    /** How near a hearth fire counts as being at it. */
    public double hearthTiles = 12;

    /** Is there a hearth fire within reach of us? */
    public boolean atHearth() {
        try {
            Coord2d me = here();
            if (me == null) return false;
            for (Gob g : haven.Utils.getAllGobs(gui)) {
                // By ownership, not by path: a fireplace is the same
                // resource, and counting one as the hearth means reporting
                // ourselves home beside somebody's cooking fire.
                if (!Gobs.isHearth(g)) continue;
                if (g.rc.dist(me) <= hearthTiles * MCache.tilesz.x) return true;
            }
        } catch (RuntimeException e) {
        }
        return false;
    }

    /** Are we in something that is floating? The walker's own reading, so a
     *  bot and the route it is being given cannot disagree about it. */
    public boolean afloat() {
        try {
            return haven.automated.movement.MoveProfile.detect(gui).afloat;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Stop walking, now. */
    public void stopMoving() {
        Coord2d me = here();
        if (me != null && gui.map != null)
            gui.map.wdgmsg("click", haven.Coord.z, me.floor(haven.OCache.posres), 1, 0);
    }
}
