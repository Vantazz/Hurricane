package haven.automated.bots;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.MCache;
import haven.WItem;
import haven.Window;
import haven.automated.bot.Act;
import haven.automated.bot.Almanac;
import haven.automated.bot.Bot;
import haven.automated.bot.Dialogs;
import haven.automated.bot.Gobs;
import haven.automated.bot.Inv;
import haven.automated.bot.Progress;
import haven.automated.bot.Supplies;
import haven.automated.helpers.FishingAtlas;
import haven.automated.movement.Waters;
import haven.automated.world.Anchor;

import java.awt.Color;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Fishing, from surveying the water to delivering the catch.
 *
 * Two jobs that share everything except what they do when they get there:
 *
 * <ul>
 * <li><b>Survey.</b> Cast once every tenth tile of water, write the reading
 *     into the atlas, and drop a marker on the map so the result can be seen
 *     rather than read out of a file. Each spot is sampled <b>once</b>: the
 *     hour and the moon move all the figures together without changing which
 *     water is good water, and the world is very nearly infinite, so re-reading
 *     known water is time not spent on water nobody has seen. When everything
 *     in reach is done it moves on to the frontier and keeps going — the survey
 *     never finishes, which is why it is a job you leave running.</li>
 * <li><b>Fish.</b> Go to the best spot the atlas knows for a chosen fish — or
 *     to one marked by hand — and work it, mending the rod as parts break,
 *     until the hold is full or the tackle runs out.</li>
 * </ul>
 *
 * They are two jobs, not two phases, and neither turns into the other on its
 * own: a bot left running overnight that quietly changed what it was doing is
 * a bot that did something nobody asked for.
 *
 * <h2>The boat is the interesting part</h2>
 *
 * Afloat, the terrain rules invert: water is the floor and land is the wall.
 * That is not something this bot implements — it is a property of how the
 * character is moving, so it lives in {@link haven.automated.movement.MoveProfile}
 * and every layer of the walker reads it from there. What is left here is the
 * job: which water, and what to do when we arrive.
 *
 * The one rule the router must never break is very deep ocean. It damages a
 * hull quickly, a broken hull in open sea drowns the character, and there is no
 * second character. So {@code gfx/tiles/odeeper} is excluded as a wall rather
 * than penalised as a cost — a cost is something a planner will pay if the
 * detour is long enough, and no detour is worth that.
 *
 * <h2>Deep water is a moat</h2>
 *
 * Nothing that walks can reach a boat sitting on deep water, so the usual
 * "something is close, stop working and run" is not merely unnecessary out
 * there, it is harmful: the only route away from the bank crosses the shallows
 * the animal is standing in. The bot tells {@link haven.automated.bot.Safety}
 * where it is safe and the flee step declines to fire while it holds.
 *
 * <h2>Guesses</h2>
 *
 * Everything this job depends on that cannot be read off the screen is a public
 * field, and its live value goes in the panel. Petal names, the caption of the
 * choice window, resource names, whether placing a wheelbarrow leaves you
 * pushing it — every one of those is one edit away from correct once the panel
 * has been looked at, instead of another run.
 */
public class Angler extends Bot {
    public enum Mode {
        /** Map the water: cast once per lattice tile and write down the offer. */
        SURVEY,
        /** Work the best known spot for {@link #target}. */
        FISH,
    }

    // ── What to do ───────────────────────────────────────────────────────────

    public Mode mode = Mode.SURVEY;
    /** The tackle. Named {@code gear} rather than {@code rig} because
     *  {@link Bot#rig()} is the method that builds the helpers, and a field
     *  and a method of the same name in the same class is a reader's trap. */
    public final FishingRig gear = new FishingRig();
    public final FishingLog atlas = new FishingLog();
    /**
     * Which fish to chase in {@link Mode#FISH}, in order of preference.
     *
     * A set rather than one name, because the window offers several at once and
     * the useful instruction is "any of these, best first" rather than "this one
     * or nothing". Empty means no preference: take whatever is on offer with the
     * highest chance.
     */
    public final Set<String> targets = new LinkedHashSet<>();
    /** Take whatever the window offers when none of the chosen fish are on it.
     *  Off by default: a bot silently catching the wrong fish for six hours is
     *  worse than one that says the spot has gone quiet. */
    public boolean anyFish = false;

    /** The first choice, for messages and for atlas lookups that want one name. */
    public String target() {
        for (String s : targets) return s;
        return null;
    }

    /** The chosen fish, for a message. */
    public String wanted() {
        return targets.isEmpty() ? "anything biting" : targets.toString();
    }

    /** Is this one of the fish we are after? */
    public boolean wants(String fish) {
        if (fish == null) return false;
        for (String s : targets) if (s.equalsIgnoreCase(fish)) return true;
        return false;
    }

    /**
     * The fish's name, out of what the row is labelled with.
     *
     * The window writes it as "Chub:" — the colon is punctuation belonging to
     * the layout, and leaving it on meant every comparison against a fish name
     * failed and no row was ever chosen. The bot then closed the window and
     * moved on, which looked exactly like the window not being handled at all.
     */
    public static String fishName(String label) {
        if (label == null) return null;
        String s = label.trim();
        while (s.endsWith(":") || s.endsWith(".")) s = s.substring(0, s.length() - 1).trim();
        return s.isEmpty() ? null : s;
    }

    // ── Where things are ─────────────────────────────────────────────────────

    /** Where the catch is delivered at base. */
    public Anchor delivery;
    /** Cupboards holding lines, hooks, lures and bait. A mark is permission:
     *  nothing outside it is opened. */
    public Anchor tackle;
    /** Water at base to launch from after a hearth trip. Optional — without it
     *  the nearest water to wherever the hearth put us is used. */
    public Anchor homeWater;

    /**
     * A spot to fish, marked by hand, overriding the atlas.
     *
     * The atlas is the surveyor's output and the fisher's input, which means
     * the fisher cannot be tested until the surveyor works. This breaks that
     * dependency: mark a patch of water and the fisher treats it as the best
     * place for every fish under every condition, so the catching half — rod
     * mending, the choice window, filling the barrows, the trip home — can be
     * exercised on its own.
     *
     * Deliberately a mark rather than a setting, so it survives a relog and is
     * drawn on the ground like everything else. Clear it and the atlas takes
     * over again.
     */
    public Anchor bestSpot;

    // ── Things that are guesses, kept public and printed ─────────────────────

    public String BOAT = "gfx/terobjs/vehicle/rowboat";
    public String BARROW = "gfx/terobjs/vehicle/wheelbarrow";
    public String PILE = "gfx/terobjs/stockpile";
    /** The menu action that casts. By resource, which is identity, rather than
     *  by the word on the button, which is a caption. */
    public String FISH_ACTION = "paginae/act/fish";
    /** The caption on the window listing what is biting. */
    public String FISH_WINDOW = "This is bait";
    /** The pose worn while a line is in the water. */
    public String FISH_POSE = "fishidle";
    // ── Debugging shortcuts ──────────────────────────────────────────────────
    //
    // Both of these make the bot do the whole trip on one fish, so the stowing
    // and delivery legs can be exercised without first catching a boatload.
    // They are wrong for real use and are meant to be turned off.

    /** Go ashore and pile up as soon as anything has been caught, rather than
     *  waiting for the pack to fill. */
    public boolean stowAfterOneFish = true;
    /** Count a barrow as full once one pile has gone into it. */
    public boolean pilePerBarrow = true;

    // ── Tuning ───────────────────────────────────────────────────────────────

    /** How far apart the survey samples, in tiles. */
    public int surveyStep = 10;
    /** Drop a map marker at every spot sampled. */
    public boolean markSpots = true;
    /** What those markers are called, so ours can be found, replaced and
     *  cleared without touching the player's own. */
    public static final String MARK_PREFIX = "Fish: ";
    /** How near a tile the character must be before casting at it. */
    public double castRangeTiles = 3.0;
    /** How far out to look for more water to survey. */
    public int reachTiles = 60;
    /** How many landings to try before giving up on getting ashore. More than
     *  one because the nearest is not always reachable, and few because a spot
     *  that fails the landing check will fail it again. */
    public int landingTries = 5;
    /** How long one cast may take before it counts as having gone nowhere. */
    public int castPatienceMs = 45_000;
    /** How long to give the line to actually go in after pressing "Aim for".
     *  Judging the outcome before it starts reads as an instant failure. */
    public int castStartMs = 5_000;
    /** How long the character must be continuously idle before a cast counts as
     *  over. The fishing pose flickers; one sample in the gap is not the end. */
    public int castSettleMs = 2_500;
    /** How long a caught fish may take to appear in the pack after the roll is
     *  answered. The window closes first. */
    public int catchSettleMs = 2_000;
    /**
     * How long to give the choice window to appear.
     *
     * The cast is not instant: the character winds up, throws, and the list of
     * fish comes back when the server is ready — measured at around three
     * seconds. This was 2.5s, which lost the race by a whisker every time. The
     * window then turned up unattended, the next cast found it sitting there
     * and closed it as a leftover, and the log read "no window came up" twice
     * for a window that had appeared twice.
     *
     * Generous now, because the cost of waiting too long is a pause and the
     * cost of waiting too little is the entire job. The wait ends early the
     * moment the window shows up, so this only costs anything when a cast has
     * genuinely produced nothing — a fishingpole, which raises no window at all.
     */
    public int windowMs = 12_000;
    /** How long to give the window's ROWS to arrive once it is on screen. The
     *  frame comes up first and is filled a moment later. */
    public int rowsMs = 3_000;

    /** Storage spots in the boat, and creels worn. Both are what the player
     *  said they have; both are also checked against what is found. */
    public int barrowsCarried = 2;
    public String creelCaption = "Creel";
    /** Baits or lures per line-and-hook when restocking. */
    public int tipsPerSet = 5;
    /** How much of the free space to fill with tackle. */
    public double stockFraction = 0.5;
    /** Below this many of anything, go home and restock. */
    public int spareLines = 1, spareHooks = 1, spareTips = 2;

    /** Free squares to leave in the pack before calling it full. */
    public int keepFreeSlots = 2;
    /** How far from the hearth to look for somewhere to leave the boat while
     *  the errands are done. */
    public int boatParkTiles = 12;

    /** How close a newly-seen stockpile must be to the spot we aimed at before
     *  it counts as the one we just made. Gobs appear as the map streams in, so
     *  "new" alone identifies nothing. */
    public double pileNearTiles = 3;
    /** How far from the pile the wheelbarrow may be set down. Loading wants
     *  them within a click of each other, but not so tight that a couple of
     *  trees leave nowhere at all. */
    public int barrowSiteTiles = 6;

    public double drinkBelow = 0.55;
    public double eatBelow = 0.80, eatUpTo = 0.99;
    /** What to eat when the marked food store is used. */
    public String food = "Grub-Grub";

    // ── Running state ────────────────────────────────────────────────────────

    private int sampled = 0, caught = 0, delivered = 0, trips = 0;
    /**
     * Barrows whose pile came back full.
     *
     * The nearest thing to "remembering their states" that is honest. A load in
     * a boat is drawn as a mesh with no id and no contents anyone can query, so
     * there is nothing to inspect — what there is, is the observation that a
     * dump into this one left fish behind, and that is worth keeping. It is
     * reset by a delivery, which is the event that empties them.
     */
    private int fullBarrows = 0;
    /** Tiles a cast could not be got to, so the survey stops re-trying them. */
    private final java.util.Set<Coord> unreachable = new java.util.HashSet<>();
    private final Progress progress = new Progress();

    public Angler(GameUI gui) {
        super(gui, "Angler");
        loadBarrows();
    }

    @Override
    protected void rig() {
        super.rig();
        atlas.load();
        // Out there, nothing can reach us — so do not run from it. See the
        // class note: fleeing from open water is strictly worse than staying.
        safety().sanctuary = this::inSanctuary;
        progress.limit = 5;
    }

    public boolean surveyMode() { return mode == Mode.SURVEY; }

    /**
     * Build the helpers without starting anything.
     *
     * For the panel, which reads through this object continuously and cannot
     * ask a single question of an unrigged one — every helper is null until
     * {@link #rig} has run, so the whole reading block failed with a null
     * pointer and printed "readings unavailable" until some step happened to be
     * pressed. The readings are most wanted exactly when nothing is running.
     */
    public void ready() { rig(); }

    /** Are we somewhere nothing on legs can get at us? */
    public boolean inSanctuary() {
        Coord t = Waters.here(gui);
        return t != null && Waters.unreachableByLand(gui, t);
    }

    // ── The round ────────────────────────────────────────────────────────────

    public void run() {
        trace("run()");
        rig();
        say("starting — " + mode + (mode == Mode.FISH ? (" for " + wanted()) : "") + ".",
            Color.WHITE);
        try {
            while (!stopping() && !Thread.interrupted()) {
                check();
                if (!boatAccountedFor()) {
                    fail("lost track of the boat — it is not under us, not on our "
                         + "shoulder and not in sight. Last seen at "
                         + ((lastBoatTile == null) ? "nowhere it ever was"
                            : (lastBoatTile.x + "," + lastBoatTile.y))
                         + ". Stopping rather than working without it.");
                    break;
                }
                if (fled()) continue;
                if (!drinkIfNeeded(drinkBelow)) break;
                if (eatIfNeeded()) continue;

                // Empty the pack before deciding there is nowhere to put
                // anything. A catch in hand and a barrow with room in it is a
                // trip ashore, not a trip home — asking the other way round
                // sent a full-ish pack home while the barrows stood empty.
                if (wantsStowing()) {
                    if (!stowCatch()) break;
                    continue;
                }
                if (needsRestock()) {
                    if (!homeRun()) break;
                    continue;
                }
                // The rod before the boat.
                //
                // Mending needs nothing but the pack, and a rod that cannot be
                // mended means a trip home — so doing it after launching meant
                // carrying the boat to the water, setting it down, getting in,
                // and then immediately getting out, lifting it again and
                // hearthing, for a decision that could have been taken standing
                // on the bank. Every part of that is the wrong way round.
                if (!mendRod()) break;
                if (!afloat()) {
                    if (!launch()) break;
                    continue;
                }
                if (!(mode == Mode.SURVEY ? surveyOnce() : fishOnce())) break;

                if (!progressed()) {
                    fail(stuckOn() + " — stopping rather than going round again.");
                    break;
                }
            }
        } catch (InterruptedException e) {
            status("Stopped.");
        } catch (Throwable t) {
            gui.error("Angler: " + t);
            t.printStackTrace();
        }
        say("stopped (" + sampled + " sampled, " + caught + " caught, "
            + delivered + " delivered, " + trips + " trips).", Color.WHITE);
    }

    /**
     * Did the round change anything?
     *
     * The position is part of it, and deliberately: a surveyor pushing out to
     * the frontier can go several rounds without sampling anything, and that is
     * work rather than a stall. Standing still and sampling nothing is the
     * thing worth catching.
     */
    private boolean progressed() {
        Coord at = Waters.here(gui);
        return progress.saw(sampled + "/" + caught + "/" + delivered + "/"
                            + inventory().free() + "/" + note
                            + "/" + ((at == null) ? "?" : (at.x + "," + at.y)));
    }

    private String stuckOn() {
        if (gear.state(this) == FishingRig.State.NO_POLE)
            return "the " + gear.pole + " is not equipped";
        if (gear.state(this) != FishingRig.State.READY)
            return "the rod is " + gear.state(this) + " and there is nothing to mend it with";
        if (!afloat())
            return "it cannot get into a boat";
        if (mode == Mode.FISH && fishingSpot() == null)
            return "nothing in the atlas holds " + wanted() + " — survey first";
        return "a round went by with nothing to show for it";
    }

    private boolean fled() throws InterruptedException {
        return safety().fleeIfNeeded();
    }

    // ── Keeping going ────────────────────────────────────────────────────────

    private boolean eatIfNeeded() throws InterruptedException {
        if (meters().energy() >= eatBelow) return false;
        note = "eating";
        // What is carried first. A trip to a cupboard from the middle of a lake
        // is an hour, and a fish is food.
        if (meters().eatTo(food, eatOption, eatUpTo)) return true;
        for (String fish : FishingAtlas.fishingOptions) {
            if (inventory().count(fish) <= 0) continue;
            if (meters().eatTo(fish, eatOption, eatUpTo)) return true;
        }
        warn("hungry with nothing to eat — heading home.");
        return homeRun();
    }

    // ── State the round branches on ──────────────────────────────────────────

    /** How many fish of any species are being carried. */
    /**
     * Every fish resource lives under this.
     *
     * Which makes "is this a fish" a fact about the item rather than a guess
     * about its label. Counting by NAME could not be made to work: matching on
     * "contains" counted a Filet of Trout as a Trout, and the pack read as full
     * of catch when nothing had been caught; matching exactly counted nothing at
     * all if the item is not labelled precisely as the menu named it, and the
     * bot then fished for ever because its pack never filled. The resource is
     * neither ambiguous nor a matter of wording.
     */
    public static final String FISH_RES = "gfx/invobjs/fish-";

    public boolean isFish(haven.WItem w) {
        String rn = haven.automated.bot.Inv.resOf(w);
        return rn != null && rn.startsWith(FISH_RES);
    }

    public int fishCarried() {
        int n = 0;
        for (haven.WItem w : inventory().allCarried())
            if (isFish(w)) n += haven.automated.bot.Inv.amount(w);
        return n;
    }

    /**
     * Which species are actually in hand, so a dump does one pass per kind
     * rather than thirty-nine.
     *
     * One walk of the containers for all thirty-nine names — see
     * {@link haven.automated.bot.Inv#countAll}. Asked separately this was
     * thirty-nine walks, and the panel asks twice a second.
     */
    public List<String> speciesCarried() {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        for (haven.WItem w : inventory().allCarried()) {
            if (!isFish(w)) continue;
            String n = haven.automated.bot.Inv.nameOf(w);
            if (n != null && !n.trim().isEmpty()) out.add(n.trim());
        }
        return new ArrayList<>(out);
    }

    public boolean packFull() {
        return inventory().free() <= keepFreeSlots;
    }

    /** Pack full, but there is still a barrow with room — pack it and carry on
     *  fishing. Once every barrow is full as well, it is a trip home instead. */
    public boolean wantsStowing() {
        if (mode == Mode.SURVEY) return false;
        boolean enough = stowAfterOneFish ? (fishCarried() > 0) : packFull();
        return enough && barrowRoom();
    }

    /**
     * Is there a wheelbarrow aboard that is not known to be full?
     *
     * Unknown counts as room, deliberately. A slot nobody has looked in is not
     * a full slot — it is one to go and check, and checking it costs a trip
     * ashore, while assuming it is full costs the whole run: the job stops
     * fishing and goes home with a boat that is half empty.
     *
     * Asked of the slots rather than of a counter. A count of "how many barrows
     * are full" is a second copy of the same fact, and the copy drifts: it is
     * incremented where the filling happens, never decremented when a barrow
     * turns out to have been full already, and reset in one place out of two.
     * The slots are read from the boat.
     */
    public boolean barrowRoom() {
        return !(slotKnownFull(Boolean.TRUE) && slotKnownFull(Boolean.FALSE));
    }

    private boolean slotKnownFull(Boolean end) {
        Boolean v = slotState(end);
        return v != null && v.booleanValue();
    }

    /**
     * Time to go home for supplies.
     *
     * Never while surveying. Surveying asks the water what is down there and
     * never lands a fish, so nothing is consumed and nothing fills up: a run
     * that goes home to restock is a run that has decided to stop mapping and
     * do an hour of errands for no reason. Its rig is mended out of what is
     * already carried, and if that runs out it stops and says so — which is the
     * useful answer, because the survey is a job you set going and read the log
     * of afterwards.
     */
    public boolean needsRestock() {
        if (mode == Mode.SURVEY) return false;
        // Nothing about the rod here. That is mendRod's business, and it comes
        // LATER in the round.
        //
        // This used to test the spares, and it fired before anything had tried
        // to mend anything: a rod that was merely unassembled — or one the panel
        // could not read as READY — sent the character home on the first round,
        // before a single cast, while the parts to fix it sat in the pack.
        // mendRod already puts the rod together out of what is carried and only
        // then, if it cannot, goes home. One decision, in one place, after the
        // attempt rather than before it.
        // Both, not either — and "full" means every slot KNOWN full.
        //
        // A full pack on its own is not a reason to go home; it is a reason to
        // go ashore and empty it into a barrow, which is what wantsStowing is
        // for. And one barrow filled is not every barrow filled: while any slot
        // is empty or simply unlooked-at there is somewhere to put fish, so the
        // job carries on. Going home with a half-loaded boat is the expensive
        // version of being wrong here.
        if (barrowRoom()) return false;         // somewhere left to put fish
        // Every barrow full. Go home as soon as there is a catch that cannot go
        // anywhere — normally that means a full pack, but under the one-fish
        // debug setting the pack never fills, and a boat with two loaded
        // barrows and a fish in hand has plainly finished its trip.
        return packFull() || (stowAfterOneFish && fishCarried() > 0);
    }

    /**
     * Put the rod back together out of what is carried.
     *
     * Surveying stops here rather than going shopping — see
     * {@link #needsRestock}. Fishing treats a missing part as a trip home,
     * because a fishing run that stops for want of one hook has thrown away the
     * rest of the afternoon.
     */
    private boolean mendRod() throws InterruptedException {
        // Let the rod finish loading before judging it.
        //
        // UNKNOWN means the server has not described the item yet — the count
        // of nested Contents comes back -1 — and it is not a state to act on.
        // Acting on it treats a working rod as a broken one, which on the first
        // round of a run means going home before casting.
        if (gear.state(this) == FishingRig.State.UNKNOWN) {
            waits().until(() -> gear.state(this) != FishingRig.State.UNKNOWN, 3_000);
            if (gear.state(this) == FishingRig.State.UNKNOWN) {
                warn("cannot read what the " + gear.pole + " is wearing yet — waiting.");
                return true;                     // try again next round
            }
        }
        FishingRig.State before = gear.state(this);
        FishingRig.State st = gear.mendFully(this);
        if (before != FishingRig.State.READY || st != FishingRig.State.READY)
            trace("mendRod: " + before + " -> " + st + "; on the pole: " + gear.parts(this)
                  + "; " + gear.describe(this));
        if (st == FishingRig.State.READY) return true;
        if (st == FishingRig.State.NO_POLE) {
            fail("wear the " + gear.pole + " — nothing can be done without it.");
            return false;
        }
        if (mode == Mode.SURVEY) {
            fail("the rod is " + st + " and there is nothing carried to mend it with"
                 + " (" + gear.linesLeft(this) + " lines, " + gear.hooksLeft(this)
                 + " hooks, " + gear.tipsLeft(this) + " " + gear.tipKind() + "s)."
                 + " Surveying does not go shopping — restock and start it again.");
            return false;
        }
        warn("rod is " + st + "; going home to restock.");
        return homeRun();
    }

    // ── Casting ──────────────────────────────────────────────────────────────

    /** Is a line in the water right now? */
    public boolean fishing() {
        try {
            Gob me = (gui.map == null) ? null : gui.map.player();
            return me != null && me.getPoses().contains(FISH_POSE);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Arm the fish action and aim it at a tile.
     *
     * Two messages, not one: the action arms a cursor and the cursor then wants
     * a target. Both are addressed by position rather than by pointing — the
     * bot never moves the mouse — and the target is the middle of the tile,
     * because a click on a tile's corner is a click on whichever of four tiles
     * the rounding picks.
     *
     * @return true if the action was fired at all. Whether anything came of it
     *         is the caller's question and is answered by the window.
     */
    /*
     * The window is destroyed by anything that is not "Aim for".
     *
     * Moving, another click, any other interaction — the list of fish vanishes.
     * That is why nothing here reads it, hands the answer back, and then goes
     * looking for it again to press a button: by then it is gone, and the
     * failure looks like the window never appearing.
     *
     * Casting and choosing therefore happen together, and the character is
     * stopped before either.
     */
    public boolean cast(Coord tile) throws InterruptedException {
        return cast(tile, FISH_ACTION);
    }

    public boolean cast(Coord tile, String action) throws InterruptedException {
        trace("cast(" + tile + ") -- menuActRes " + action);
        // Shut any window left over from the last cast, first.
        //
        // One still on screen is a hole in the middle of the view that the next
        // ground click can land in, and it also means the "did a window appear"
        // test afterwards is answered by the OLD one. Either way the cast reads
        // as having gone nowhere while the character does something nobody
        // asked for.
        Window stale = Dialogs.first(gui, FISH_WINDOW);
        if (stale != null) {
            trace("cast: closing a leftover '" + FISH_WINDOW + "' window first");
            Dialogs.close(stale);
            waits().until(() -> Dialogs.first(gui, FISH_WINDOW) == null, 1_500);
        }
        // Put down anything still armed from the last attempt, or arming this
        // one finds the cursor already busy and the ground click fires the OLD
        // action instead.
        actions().disarm(waits(), 1_000);
        // Dead still before casting. The window that comes back is closed by
        // any movement at all, so a character still gliding to a stop loses it
        // before anything can be pressed.
        stopMoving();
        waits().idle(gui, 10_000);
        if (!actions().hasMenuRes(action)) {
            fail("no " + action + " in the menu — is the rod equipped? "
                 + "Actions mentioning 'fish': " + actions().actionsLike("fish"));
            return false;
        }
        if (!actions().menuActRes(action)) {
            fail("the " + action + " action would not fire.");
            return false;
        }
        // Wait for the cursor to arm rather than pausing a guessed length: the
        // click that follows is swallowed if it arrives first, which reads as
        // "the cast did nothing".
        if (!waits().until(() -> actions().armed(), 2_000))
            trace("cast: the cursor never armed (it is " + actions().cursorName()
                  + ") — clicking anyway");
        actions().clickGround(Waters.centre(tile), 1);
        return true;
    }

    /**
     * What a cast at this tile is offering, right now.
     *
     * An empty map means the cast produced no window — for a fishingpole that
     * is normal and for a casting-rod it means this water holds nothing worth
     * listing. Null means the cast itself did not happen, which is a different
     * problem and must not be recorded as "nothing here".
     */
    public Map<String, Integer> read(Coord tile) throws InterruptedException {
        return read(tile, FISH_ACTION);
    }

    public Map<String, Integer> read(Coord tile, String action) throws InterruptedException {
        if (!cast(tile, action)) return null;
        Window win = null;
        long by = System.currentTimeMillis() + windowMs;
        while (System.currentTimeMillis() < by && win == null) {
            check();
            win = Dialogs.first(gui, FISH_WINDOW);
            if (win == null) Thread.sleep(haven.automated.bot.Wait.POLL_MS);
        }
        Map<String, Integer> out = new LinkedHashMap<>();
        if (win == null) {
            trace("read: no '" + FISH_WINDOW + "' window came up in " + windowMs + "ms");
            return out;
        }
        // Let the rows finish arriving.
        //
        // The window is created first and filled afterwards — a dump taken too
        // early shows the frame and its close button and nothing else, which
        // reads as water holding no fish. The old wait was 600ms for the row
        // count to CHANGE, which is both too short and the wrong test: it also
        // "succeeds" the moment the count goes from zero to zero.
        //
        // Wait for content, not for change, and give it the same patience the
        // window itself gets.
        final Window w = win;
        if (!waits().until(() -> !Dialogs.rows(w).isEmpty(), rowsMs))
            trace("read: the window never filled in — " + Dialogs.tree(w));

        for (Dialogs.Row row : Dialogs.rows(win)) {
            // Without the colon — the atlas is keyed by fish name, and a key of
            // "Chub:" never matches a fish called Chub.
            String name = fishName(row.name());
            if (name == null || name.isEmpty()) continue;
            int pct = row.lastNumber();
            out.put(name, Math.max(pct, 0));
        }
        // A window with no rows in it is not the same as water with no fish in
        // it, and the reading alone cannot tell them apart. Print what is
        // actually in the window so the next person does not have to guess at
        // the widget layout the way the first one did.
        if (out.isEmpty()) trace("read: window had no rows -- " + Dialogs.tree(win));
        trace("read " + tile + " -> " + out);
        return out;
    }

    // ── Survey ───────────────────────────────────────────────────────────────

    /**
     * Cast once at the next tile nobody has cast at, write down what it said,
     * and pin it on the map.
     */
    public boolean surveyOnce() throws InterruptedException {
        note = "surveying";
        // Only a casting-rod is asked what is down there.
        //
        // A fishingpole simply fishes; no window appears, so every reading
        // would come back empty and the atlas would fill up with a confident
        // record that the whole lake holds nothing. An empty log is far better
        // than a wrong one, so this refuses rather than surveys badly.
        if (!gear.usesLures()) {
            fail("surveying needs a casting-rod — a " + gear.pole
                 + " raises no list of what is biting, so every reading would "
                 + "record the water as empty.");
            return false;
        }
        Coord next = nextSample();
        if (next == null) return exploreOnward();
        if (!goNear(next)) {
            unreachable.add(next);
            warn("couldn't get within casting range of " + next.x + "," + next.y
                 + " — skipping it.");
            return true;
        }
        Map<String, Integer> got = read(next, FISH_ACTION);
        if (got == null) return false;                  // the cast itself failed
        Window win = Dialogs.first(gui, FISH_WINDOW);
        Dialogs.close(win);
        FishingLog.Sample s = atlas.record(gui, next, got);
        sampled++;
        markOnMap(next, s);
        status("Sampled " + next.x + "," + next.y + " (" + Almanac.now(gui) + "): "
               + (got.isEmpty() ? "nothing" : got.toString()));
        return true;
    }

    /**
     * Write the reading onto the map itself.
     *
     * A survey whose results live in a text file is a survey nobody reads. The
     * map is where a fact about a place belongs: the marker draws on the
     * minimap while playing, persists between sessions, and can be searched by
     * name — so "where do I go for sturgeon" is answered by looking, which is
     * the whole point of spending a day gathering it.
     *
     * Coloured by how good the spot is, so a glance at the map reads as a
     * heatmap rather than as a wall of pins. Empty water is marked too, and
     * dully: knowing where not to bother is worth having, and a gap in the pins
     * would otherwise be ambiguous between "nothing here" and "never looked".
     */
    private void markOnMap(Coord tile, FishingLog.Sample s) {
        if (!markSpots) return;
        String top = (s == null) ? null : s.top();
        int pct = (s == null) ? 0 : s.topChance();
        String name = MARK_PREFIX + ((top == null) ? "nothing" : top);
        java.awt.Color c;
        if (pct <= 0) c = new java.awt.Color(120, 120, 120);
        else if (pct < 10) c = new java.awt.Color(120, 190, 255);
        else if (pct < 25) c = new java.awt.Color(90, 220, 120);
        else c = new java.awt.Color(255, 210, 60);
        if (!haven.automated.world.MapMarks.remark(gui, tile, MARK_PREFIX, name, c, true))
            trace("markOnMap: couldn't place a marker at " + tile
                  + " — the map file may not know that grid yet");
    }

    /**
     * The next tile worth casting at.
     *
     * Reached by a flood over sailable water rather than picked by distance,
     * and that is not a refinement — the nearest water tile to a boat is
     * frequently on the other side of a spit of sand, and a survey that chose
     * by distance would spend the day rowing at a lake it is not on.
     */
    public Coord nextSample() {
        Coord me = Waters.here(gui);
        if (me == null) return null;
        for (Coord c : Waters.flood(gui, me, reachTiles, Waters.DEFAULT_FLOOD)) {
            if (!FishingLog.onLattice(c, surveyStep)) continue;
            if (unreachable.contains(c)) continue;
            if (atlas.sampled(gui, c)) continue;
            return c;
        }
        return null;
    }

    /**
     * Everything in reach is sampled, so go and find water that is not.
     *
     * This is what makes the surveyor a job you set going for a day or two. The
     * world is very nearly infinite, so the survey is never finished and there
     * is never a reason to stop and wait — there is always more water, and the
     * only thing between the bot and it is distance. Waiting would be the one
     * wrong answer: it would sit still on a fully-mapped lake for ever.
     *
     * The frontier is the far edge of the water we can currently reach, and it
     * is chosen with a bias towards <b>carrying on the way we were already
     * going</b>. Without that bias the far edge flips between opposite ends of
     * a lake as the boat crosses the middle, and the survey spends the day
     * rowing back and forth over ground it has already done.
     */
    private boolean exploreOnward() throws InterruptedException {
        Coord me = Waters.here(gui);
        if (me == null) return false;
        List<Coord> water = Waters.flood(gui, me, reachTiles, Waters.DEFAULT_FLOOD);
        Coord far = frontier(me, water);
        if (far == null) {
            fail("every lattice tile in this stretch of water is sampled ("
                 + atlas.size() + " spots) and there is no further water to reach "
                 + "from here — carry the boat to new water and start it again.");
            return false;
        }
        note = "exploring";
        status("All sampled within reach — pushing on to " + far.x + "," + far.y
               + " (" + atlas.size() + " spots so far).");
        if (!walkTo(() -> Waters.centre(far), 3.0)) {
            // Not a failure worth stopping for: the far edge of a flood is
            // frequently a corner the boat cannot round. Strike it out and the
            // next round picks a different one.
            unreachable.add(far);
            trace("exploreOnward: couldn't reach " + far + " — skipping it");
        }
        return true;
    }

    /** Which way the survey is heading, so it keeps going that way. */
    private Coord2d heading = null;

    /**
     * The far edge of reachable water, preferring straight on.
     *
     * Distance alone is not enough — see {@link #exploreOnward}. The bias is
     * deliberately mild: a tile behind us can still win if it is much further
     * out, which is what lets the sweep turn a corner instead of grinding into
     * the end of an inlet.
     */
    private Coord frontier(Coord me, List<Coord> water) {
        Coord best = null;
        double bestScore = -Double.MAX_VALUE;
        double near = reachTiles * 0.5;
        for (Coord c : water) {
            if (unreachable.contains(c)) continue;
            double d = c.dist(me);
            if (d < near) continue;                 // not a frontier, just water
            double score = d;
            if (heading != null) {
                Coord2d dir = new Coord2d(c.x - me.x, c.y - me.y);
                double len = dir.abs();
                if (len > 1e-6) {
                    double dot = ((dir.x * heading.x) + (dir.y * heading.y)) / len;
                    score += dot * reachTiles * 0.4;
                }
            }
            if (score > bestScore) { bestScore = score; best = c; }
        }
        if (best != null) {
            Coord2d dir = new Coord2d(best.x - me.x, best.y - me.y);
            double len = dir.abs();
            if (len > 1e-6) heading = dir.div(len);
        }
        return best;
    }

    // ── Fish ─────────────────────────────────────────────────────────────────

    /**
     * Where to fish: the hand-marked spot if there is one, else the atlas.
     *
     * The mark wins outright and under all conditions. It is an override, and
     * an override that the atlas could argue with would not be one — the point
     * of it is to be able to work the catching half before there is an atlas to
     * consult.
     */
    public Coord fishingSpot() {
        if (bestSpot != null) {
            haven.Area a = bestSpot.tiles(gui);
            if (a != null)
                return new Coord(a.ul.x + ((a.br.x - a.ul.x) / 2),
                                 a.ul.y + ((a.br.y - a.ul.y) / 2));
        }
        // The best spot for ANY of the chosen fish, best chance winning.
        Coord best = null;
        int bestPct = -1;
        for (String fish : targets) {
            Coord c = atlas.best(gui, fish);
            if (c == null) continue;
            int pct = atlas.bestChance(gui, fish);
            if (pct > bestPct) { bestPct = pct; best = c; }
        }
        return best;
    }

    /**
     * Fish a spot, and keep fishing it.
     *
     * <b>The cast does not end.</b> Firing the fish action puts the line in the
     * water and it stays there; what happens next is that a window appears,
     * offering the fish that are around. Pressing "Aim for" is a roll — you get
     * that fish or you do not — and then another window comes along, and so on,
     * for as long as the line is in.
     *
     * So this casts ONCE and then answers windows. Everything the earlier
     * versions did between windows was destructive:
     *
     * <ul>
     *   <li><b>Casting again</b> tore down the window that had just been
     *       answered and cancelled the line that was already in the water. The
     *       round kept interrupting itself and no fish could ever arrive.</li>
     *   <li><b>Moving</b> closes the window outright, so the walk that ran
     *       "back to the spot" between rolls threw away the roll.</li>
     * </ul>
     *
     * Neither happens while the pose says the line is in. The only things that
     * end this are the pose dropping — line gone, bait gone, rod come apart —
     * and being asked to stop.
     */
    public boolean fishOnce() throws InterruptedException {
        if (targets.isEmpty() && !anyFish) {
            fail("pick at least one fish to go after (or tick 'any fish'), "
                 + "or run the surveyor instead.");
            return false;
        }
        Coord spot = fishingSpot();
        if (spot == null) {
            // Not a mode switch. Surveying and fishing are two jobs, and one
            // quietly becoming the other is how a bot left running overnight
            // does something nobody asked for.
            fail("nowhere to fish for " + wanted() + ": the atlas has none of "
                 + "them on this level"
                 + (bestSpot == null ? " and no spot is marked."
                    : " and the marked spot is not on this level.")
                 + " Run the surveyor, or mark a spot by hand.");
            return false;
        }
        note = "fishing";

        // From the boat, always.
        //
        // Nothing here is meant to happen on foot: the spots are water, and
        // walking to one means wading into it. The round loop launches before
        // fishing, but "afloat" can be false for a moment after a stow — the
        // boat is right there and not yet boarded — and a single pass through
        // here in that moment sends the character paddling out to the fishing
        // spot instead of rowing to it. Refusing costs one round.
        if (!afloat()) {
            trace("fishOnce: not in the boat yet — launching before fishing");
            return launch();
        }

        // Get there and cast — but ONLY if the line is not already in.
        //
        // Walking is what kills the window, so once fishing has started the
        // character does not move again for any reason until it stops.
        if (!fishing()) {
            if (!goNear(spot)) {
                warn("couldn't get to the spot at " + spot.x + "," + spot.y + ".");
                unreachable.add(spot);
                return true;
            }
            stopMoving();
            waits().idle(gui, 5_000);
            if (!cast(spot)) return false;
            if (!waits().until(() -> fishing() || haven.automated.bot.Wait.busy(gui)
                                     || Dialogs.first(gui, FISH_WINDOW) != null,
                               castStartMs)) {
                // Nothing started at all. Usually a rod the server will not
                // fish with — "You need a fully equipped fishing pole to fish."
                FishingRig.State was = gear.state(this);
                FishingRig.State now = gear.mendFully(this);
                warn("the cast started nothing. Rod read " + was + ", after mending "
                     + now + "; on the pole: " + gear.parts(this));
                return true;
            }
            trace("fishOnce: line in the water (pose=" + fishing() + ")");
        }

        // Now answer windows for as long as the line is in the water.
        int had = fishCarried();
        int rolls = 0;
        while (!stopping()) {
            check();
            if (fled()) return true;

            // Asked here, before another roll, not after the last one.
            //
            // It used to be checked only when a catch had been COUNTED in the
            // same breath as the roll — and the count is taken the moment the
            // window closes, which is a moment before the fish actually arrives.
            // So it read zero, rolled again, and the catch turned up during the
            // next roll where nobody was looking at it. With one fish per barrow
            // for testing that meant a boat full of fish and one barrow used.
            if (wantsStowing() || needsRestock()) {
                trace("fishOnce: stopping after " + rolls + " roll(s) — "
                      + fishCarried() + " fish, slots " + slotsLine());
                break;
            }

            Window win = null;
            boolean broke = false;
            long by = System.currentTimeMillis() + windowMs;
            while (System.currentTimeMillis() < by && win == null) {
                check();
                win = Dialogs.first(gui, FISH_WINDOW);
                if (win != null) break;
                // Watch the rod while waiting, not afterwards.
                //
                // A line snaps or a bait is taken and the window simply stops
                // coming — so the wait ran its full length before anyone looked,
                // and the round after that was the one that mended. Twelve
                // seconds of standing still for something that is knowable the
                // moment it happens. The rod is only judged once the line is
                // demonstrably out, because the state moves about while fishing.
                if (!fishing() && !haven.automated.bot.Wait.busy(gui)
                    && gear.state(this) != FishingRig.State.READY) {
                    broke = true;
                    break;
                }
                Thread.sleep(haven.automated.bot.Wait.POLL_MS);
            }
            if (broke) {
                trace("fishOnce: the rod is " + gear.state(this) + " after " + rolls
                      + " roll(s) — mending before casting again; on the pole: "
                      + gear.parts(this));
                break;
            }
            if (win == null) {
                // No window this time round. If the line is still in, that is
                // simply a slow one and we keep waiting; if it is not, the cast
                // is over and the caller decides what to do next.
                if (fishing()) continue;
                trace("fishOnce: the line is out after " + rolls + " roll(s); on the "
                      + "pole: " + gear.parts(this));
                break;
            }

            final Window w = win;
            if (!waits().until(() -> !Dialogs.rows(w).isEmpty(), rowsMs))
                trace("fishOnce: the window never filled in — " + Dialogs.tree(w));

            // Chosen fish first, best chance among them; otherwise the best on
            // offer. "Aim for" is the button on each row, and the last number
            // on the row is the final percentage — after the bait multiplier.
            Map<String, Integer> offer = new LinkedHashMap<>();
            Dialogs.Row want = null, top = null;
            int wantPct = -1, topPct = -1;
            for (Dialogs.Row row : Dialogs.rows(win)) {
                String n = fishName(row.name());
                if (n == null) continue;
                int pct = row.lastNumber();
                offer.put(n, Math.max(pct, 0));
                if (pct > topPct) { topPct = pct; top = row; }
                if (wants(n) && pct > wantPct) { wantPct = pct; want = row; }
            }
            if (!offer.isEmpty()) atlas.record(gui, spot, offer);
            // Chosen fish win; otherwise take the best on offer. ALWAYS.
            //
            // This used to be gated on the "any fish" box, so with a species
            // picked and that box unticked every window was declined and the
            // line sat in the water rolling nothing. Preference is not a
            // refusal: the instruction is "these first, otherwise the highest
            // percentage", and a roll not taken is a roll wasted.
            if (want == null) {
                want = top;
                wantPct = topPct;
                if (want != null && !targets.isEmpty())
                    trace("fishOnce: none of " + wanted() + " here — taking the best "
                          + "on offer instead");
            }
            if (want == null) {
                // Genuinely nothing to press.
                warn("nothing to aim for at " + spot.x + "," + spot.y
                     + " — rows read: " + Dialogs.describe(win));
                Dialogs.close(win);
                return true;
            }

            String aimed = fishName(want.name());
            rolls++;
            trace("fishOnce: aiming for " + aimed + " at " + wantPct + "% (roll "
                  + rolls + ") — press " + (Dialogs.press(want) ? "sent" : "FAILED"));

            // The roll resolves into a fish or into nothing. Either way the
            // window goes; what must NOT happen here is a cast or a step.
            int was = fishCarried();
            waits().until(() -> fishCarried() > was
                                || Dialogs.first(gui, FISH_WINDOW) == null
                                || (!fishing() && !haven.automated.bot.Wait.busy(gui)
                                    && gear.state(this) != FishingRig.State.READY),
                          castPatienceMs);
            // Let the fish actually land before counting it. The window closing
            // is the roll being answered, not the result arriving.
            waits().until(() -> fishCarried() > was, catchSettleMs);
            int got = fishCarried() - was;
            if (got > 0) {
                caught += got;
                status("Caught " + got + " " + aimed + " (" + caught + " this run).");
            }
        }

        return fishCarried() >= had;
    }

    // ── Getting to a tile ────────────────────────────────────────────────────

    /**
     * Get within casting range of a tile of water.
     *
     * Not onto it. The boat has its own width, so aiming at the middle of the
     * target tile asks the walker to put the hull exactly where the line is
     * meant to go — and the arrival tolerance is what makes that fine, because
     * a cast reaches several tiles.
     */
    public boolean goNear(Coord tile) throws InterruptedException {
        // Near enough is near enough. Do not move.
        //
        // This is the first test on purpose. A cast reaches several tiles, so
        // being inside that range is the whole requirement, and anything
        // cleverer than a distance check will sometimes disagree with itself
        // between rounds — which is what walked the character a little further
        // from the water after every failed cast, casting from further out each
        // time and never getting back.
        Coord me = Waters.here(gui);
        if (me != null && me.dist(tile) <= castRangeTiles) return true;
        // Out of range: put down any stale cast before walking, or the walk
        // clicks are read as targets for it and nothing moves.
        actions().disarm(waits(), 1_000);
        return walkInSight(Waters.centre(tile), castRangeTiles);
    }

    // ── The boat ─────────────────────────────────────────────────────────────

    // ── Keeping hold of the boat ─────────────────────────────────────────────

    /*
     * Losing the boat is the expensive failure of this job, and losing a
     * wheelbarrow is worse — they are not cheap and they are not where you left
     * them. Neither loss announces itself: the character simply walks away and
     * everything afterwards works, right up to the point where there is nothing
     * to get into.
     *
     * So the boat is latched by id the first time it is seen and watched every
     * round. Three states count as safe — we are in it, it is on our shoulder,
     * or we can see it — and anything else is reported with the last place it
     * was, which is the only piece of information worth having at that point.
     */

    /** Which boat is ours, once we have met one. */
    private long boatId = 0;
    /** Where it was last actually seen, so a loss report says where to look. */
    private Coord lastBoatTile = null;
    /** Consecutive rounds it has been out of sight. Grace, because a grid that
     *  has not streamed in is not a boat that has been lost. */
    private int boatMissing = 0;
    /** How many rounds of that before saying so. */
    public int boatGraceRounds = 6;

    /** The boat: the one we are in, then the one we know, then any in sight. */
    public Gob boat() {
        Gob riding = vehicles().ridden();
        if (riding != null && Gobs.is(riding, BOAT)) { remember(riding); return riding; }
        if (boatId != 0) {
            for (Gob g : Gobs.all(gui, BOAT)) {
                if (g.id == boatId) { remember(g); return g; }
            }
        }
        Gob near = Gobs.nearest(here(), Gobs.all(gui, BOAT));
        if (near != null) remember(near);
        return near;
    }

    private void remember(Gob b) {
        if (b == null) return;
        if (boatId != b.id) {
            boatId = b.id;
            trace("boat: ours is now id " + b.id);
        }
        lastBoatTile = b.rc.floor(MCache.tilesz);
        boatMissing = 0;
    }

    /**
     * Do we still have the boat?
     *
     * Called every round. Reports rather than recovers, because recovery from
     * "the boat is somewhere else" is a decision about a valuable object and
     * belongs to the player — and because a bot that quietly went looking would
     * be a bot wandering off with a hold full of fish.
     */
    public boolean boatAccountedFor() {
        if (afloat()) { boat(); return true; }
        if (carrier().loaded() && carrier().loadId() == boatId && boatId != 0) {
            boatMissing = 0;
            return true;
        }
        if (boat() != null) return true;
        // Carrying something, but we cannot tell what. Not a loss.
        if (carrier().loaded() && boatId == 0) return true;
        if (++boatMissing < boatGraceRounds) {
            trace("boat out of sight (" + boatMissing + "/" + boatGraceRounds + ")");
            return true;
        }
        return false;
    }

    /** Wheelbarrows lying on the ground near us — none of which should be
     *  there once a round has finished. */
    public int barrowsOut() {
        Coord2d me = here();
        if (me == null) return 0;
        int n = 0;
        for (Gob g : Gobs.all(gui, BARROW))
            if (g.rc.dist(me) < 20 * MCache.tilesz.x) n++;
        return n;
    }

    /**
     * Get afloat.
     *
     * How every run begins and how every run resumes: the standing start is the
     * boat on the shoulder, wherever the character happens to be, because every
     * trip home ends that way.
     *
     * <b>Wherever</b> includes three floors down a mine. Getting from there to
     * a mark on the surface is cross-level travel, which is what
     * {@link #goTo} exists for — doors, portals, mine holes, all of it. So this
     * asks for the mark and lets the framework work out the route, rather than
     * checking first whether the mark is on this level. That check was the bug:
     * a mark that does not resolve here is precisely the case that needs the
     * traveller, and guarding the call with it meant the character never moved
     * and then reported no water nearby — true, and about the wrong place.
     */
    public boolean launch() throws InterruptedException {
        note = "launching";
        if (afloat()) return true;

        if (!carrier().loaded() && boat() == null) {
            fail("no boat: pick the rowboat up before starting, or leave it in "
                 + "the water at the marked home water.");
            return false;
        }

        if (carrier().loaded()) {
            if (homeWater == null) {
                fail("carrying the boat and no home water is marked — mark the "
                     + "spot you launch from.");
                return false;
            }
            if (!at(homeWater) && !goTo(homeWater))
                trace("launch: goTo(home water) said no — looking around anyway");

            Coord spot = Waters.launchIn(gui, homeWater.tiles(gui), here());
            if (spot == null) {
                fail(homeWater.tiles(gui) == null
                     ? "couldn't get to the marked home water — it is not on this "
                       + "level and there is no route to it."
                     : "the marked home water holds nothing a boat can sit on — "
                       + "re-mark it over the launch spot itself.");
                return false;
            }
            // Beside the water, never in it: a hull cannot be set down on
            // ground the character is standing on, and that refusal looks
            // exactly like a placement that never happened.
            Coord bank = Waters.landBeside(gui, spot);
            final Coord2d aim = Waters.centre((bank == null) ? spot : bank);
            if (!walkTo(() -> aim, 1.5))
                warn("couldn't get right up to the bank — trying to launch anyway.");

            Gob held = carrier().held(BOAT);
            status("Putting the boat in at " + spot.x + "," + spot.y + ".");
            if (!carrier().putDown(held, Waters.centre(spot), 0)) {
                fail("the boat would not go down at " + spot.x + "," + spot.y + ".");
                return false;
            }
        }

        Gob b = boat();
        if (b == null) {
            fail("no " + Gobs.shortName(BOAT) + " in sight to get into.");
            return false;
        }
        // Stopping, not returning true.
        //
        // These used to say "carry on" and the round loop obliged: back to the
        // top, still not afloat, launch again, walk beside a boat we are already
        // beside, several hundred times a second. The stuck check cannot catch
        // that — it sits after the fishing step, and a launch that never
        // finishes never reaches one.
        if (!walkBeside(b)) {
            fail("couldn't get a clear run at the boat to board it.");
            return false;
        }
        if (!vehicles().board(b)) {
            fail("couldn't board the boat — its state byte reads "
                 + Gobs.state(b) + " " + Gobs.bits(Gobs.state(b)) + ".");
            return false;
        }
        // Aboard, by the same reading the planner uses. If those two ever
        // disagree again, this says so here rather than as a silent spin.
        if (!afloat()) {
            fail("in the boat but the planner does not call it afloat — "
                 + "profile is " + haven.automated.movement.MoveProfile.detect(gui)
                 + ", boat is on " + Waters.describe(gui, b.rc.floor(MCache.tilesz)) + ".");
            return false;
        }

        trips++;
        return true;
    }


    // ── Emptying the pack into a barrow ──────────────────────────────────────

    /**
     * Take the catch ashore and pack it into a wheelbarrow's stockpile.
     *
     * The whole errand, because half of it is not a state worth being left in:
     * a character standing on a beach beside an open stockpile with a boat
     * drifting off is not somewhere the next round can pick up from.
     */
    public boolean stowCatch() throws InterruptedException {
        note = "stowing the catch";
        List<String> species = speciesCarried();
        if (species.isEmpty()) return true;

        if (!ashore()) return false;

        Gob boat = boat();
        if (boat == null) { fail("lost the boat while going ashore."); return false; }

        // The pile comes out of the PACK, not out of the barrow.
        //
        // This had it the wrong way round: it set a barrow down and right-clicked
        // the ground expecting a stockpile to fall out of it. The barrows start
        // empty — that is the whole point of the trip — so there was nothing in
        // one to tip, and the step failed with a question about the barrow's
        // state when the barrow was never the problem.
        //
        // A stockpile is BEGUN by placing a fish: take one into the hand,
        // right-click the ground to raise the ghost, put it down. That is the
        // pile. Everything else then goes onto it.
        Gob pile = makePile(species.get(0));
        if (pile == null) return false;

        // Beside the pile before applying anything to it: the shift-itemact is
        // a straight run like every other click.
        if (!walkBeside(pile))
            warn("couldn't get a clear run at the pile — dumping from here anyway.");
        int moved = 1;                                   // the one that made it
        for (String fish : speciesCarried()) {
            check();
            int n = containers().dumpInto(pile, fish, actions());
            moved += n;
            trace("stowCatch: " + n + " " + fish + " onto the pile");
            if (n == 0 && inventory().countEverywhere(fish) > 0)
                trace("stowCatch: the pile would not take " + fish);
        }
        status("Piled up " + moved + " fish.");
        // Nothing goes in the boat while fish are still in the pack.
        //
        // The point of the errand is to empty the pack into a barrow. Loading a
        // pile that does not contain the catch and rowing off with it leaves
        // the fish exactly where they were, and the next round comes straight
        // back ashore to do it again.
        if (fishCarried() > 0)
            warn("still carrying " + fishCarried() + " fish " + speciesCarried()
                 + " after filling the pile — the pile may be full.");

        // Now the barrow, beside the pile, and the pile into it.
        // An EMPTY one, specifically. The server hands out whichever load its
        // probe hits, so taking the first and hoping is how a full barrow got
        // carried to a fresh pile and filled a second time.
        Gob barrow = takeEmptyBarrow(boat);
        if (barrow == null) return false;

        // Beside the pile, because that is what the next step needs.
        //
        // This used to pick ground near the CHARACTER, which is a different
        // place — the walk to the pile and the dumping move them about — and it
        // put the barrow wherever we happened to end up. Loading wants the two
        // within a click of each other.
        // The pile does not count as being in the way of the ground beside it.
        // It is what we are trying to stand next to, and it is in front of
        // every tile around it from wherever we happen to be.
        java.util.Set<Long> notInTheWay = new java.util.HashSet<>();
        notInTheWay.add(pile.id);
        Coord pileTile = pile.rc.floor(MCache.tilesz);
        // And the barrow must be able to REACH the pile from wherever it is set
        // down.
        //
        // Loading it is done by taking hold of the barrow and right-clicking the
        // stockpile, and that push is a straight run at the BARROW's width — no
        // routing, same as every other click. So a site that is clear, flat and
        // empty can still be useless: put the barrow down with a tree between it
        // and the pile and it will never get there, the pile stays on the ground,
        // and the failure reads as "taking hold of it did not take" when taking
        // hold worked perfectly.
        final double barrowHalf = footprint(barrow);
        final Coord2d pileAt = pile.rc;
        haven.automated.movement.Obstacles.Field lane = null;
        try {
            java.util.Set<Long> free = new java.util.HashSet<>(notInTheWay);
            free.add(barrow.id);
            free.addAll(haven.automated.movement.MoveProfile.shouldered(gui, gui.map.player()));
            lane = haven.automated.movement.Obstacles.index(
                haven.automated.movement.Obstacles.near(
                    haven.Utils.getAllGobs(gui), pileAt,
                    (barrowSiteTiles + 4) * MCache.tilesz.x,
                    (gui.map == null) ? -1 : gui.map.plgob, free));
        } catch (RuntimeException e) {
        }
        final haven.automated.movement.Obstacles.Field lanes = lane;
        java.util.function.Predicate<Coord> canReachPile = c ->
            lanes == null || lanes.segClearOf(Waters.centre(c), pileAt, barrowHalf);

        Coord land = Waters.clearGroundNear(gui, pileTile, 1, barrowSiteTiles, true,
                                            notInTheWay, barrowHalf, canReachPile);
        if (land == null) land = Waters.clearGroundNear(gui, Waters.here(gui), 2,
                                                        barrowSiteTiles, true,
                                                        notInTheWay, barrowHalf,
                                                        canReachPile);
        if (land == null) {
            fail("nowhere to set the barrow down that it can also be pushed to the "
                 + "pile from — it needs a clear straight lane at the barrow's own "
                 + "width (" + String.format("%.1f", barrowHalf) + "). "
                 + Waters.siteReport(gui, pileTile, barrowSiteTiles, true, notInTheWay));
            return false;
        }
        // Walk BESIDE it, through the walker, which routes round whatever is in
        // the way. Not onto it — a site with somebody standing on it refuses.
        final Coord2d barrowAt = Waters.centre(land);
        if (!walkBeside(barrowAt))
            warn("couldn't get beside " + land.x + "," + land.y
                 + " — trying the placement from here anyway.");
        if (!carrier().putDown(barrow, barrowAt, 0)) {
            fail("the wheelbarrow would not go down at " + land.x + "," + land.y
                 + " (the line above says which part refused).");
            return false;
        }
        barrow = Gobs.nearest(here(), Gobs.all(gui, BARROW));
        if (barrow == null) { fail("the wheelbarrow vanished after being placed."); return false; }
        trace("stowCatch: barrow " + barrow.id + " rbuf "
              + haven.automated.bot.Vehicles.rbuf(barrow)
              + " (" + describeBarrow(barrow) + "); sdt state " + Gobs.state(barrow));

        // What it looks like standing there with nothing in it. Certain, because
        // we chose an empty one and have not put anything in it yet.
        learnBarrow(barrow, false);
        if (!takePile(barrow, pile)) return false;
        // And what it looks like with a pile in it. Also certain: takePile only
        // returns true once the stockpile has gone from the world.
        learnBarrow(barrow, true);

        // One pile fills a barrow, for now.
        //
        // A debugging measure and marked as one: it is how the delivery leg gets
        // exercised without landing a boatload of fish first. Turn
        // pilePerBarrow off and the old reading comes back — a barrow is full
        // when a dump into it left fish behind.
        if (pilePerBarrow || fishCarried() > 0) {
            fullBarrows++;
            status("barrow " + fullBarrows + " of " + barrowsCarried + " full"
                   + (pilePerBarrow ? " (one pile per barrow, for debugging)"
                      : " — " + fishCarried() + " fish would not fit"));
        }

        if (!carrier().lift(this, barrow)) {
            fail("couldn't pick the wheelbarrow back up.");
            return false;
        }
        if (!walkBeside(boat) || !vehicles().stow(boat)) {
            fail("couldn't put the wheelbarrow back in the boat.");
            return false;
        }
        // It went back with a pile in it, into the end it came out of — with one
        // slot free, the stow has nowhere else to go.
        stowedBarrow(true);
        trace("stowCatch: slots now " + slotsLine());
        return launch();
    }

    /**
     * Start a stockpile by placing one fish on the ground.
     *
     * Four steps, and the third is the one with no analogue anywhere else here:
     * an item in the hand right-clicked on bare ground becomes a placement
     * ghost, the same ghost a shouldered object raises. See
     * {@link haven.automated.bot.Placing#startFromHand}.
     *
     * <b>The placement click is a straight run</b>, so the site has to be in
     * sight of wherever the character ends up standing. That is a job for the
     * walker, not for the site search: {@code walkBeside(spot)} routes round
     * whatever is in the way and stops BESIDE it. Standing on the site is the
     * one thing that makes the placement refuse.
     */
    public Gob makePile(String fish) throws InterruptedException {
        // Dry, flat, empty. Nothing about what is visible from here — a tree
        // between us and good ground is the walker's problem, not a reason to
        // reject the ground.
        Coord spot = Waters.clearGroundNear(gui, Waters.here(gui), 2, 8, true);
        if (spot == null) {
            fail("no site for a stockpile within 8 tiles — it must be dry, level "
                 + "and empty. " + Waters.siteReport(gui, Waters.here(gui), 8, true, null));
            return null;
        }
        final Coord2d at = Waters.centre(spot);
        if (!walkBeside(at))
            warn("couldn't get beside " + spot.x + "," + spot.y
                 + " — trying the placement from here anyway.");

        // Anywhere we are carrying it, not just the pack — the creels count,
        // and they are where the catch usually is.
        // A real fish, by resource, and of the species asked for.
        haven.WItem w = null;
        for (haven.WItem c : inventory().allCarried()) {
            if (!isFish(c)) continue;
            String n = haven.automated.bot.Inv.nameOf(c);
            if (n != null && n.equals(fish)) { w = c; break; }
        }
        if (w == null) {
            fail("no " + fish + " anywhere on the character to start a pile with, "
                 + "though the count says " + inventory().countEverywhere(fish)
                 + ". Are the creels open?");
            return null;
        }
        if (!inventory().toHand(w)) {
            fail("couldn't get a " + fish + " onto the cursor.");
            return null;
        }
        java.util.Set<Long> before = pileIds();
        if (!placer().startFromHand(at)) {
            inventory().clearHand();
            fail("right-clicking the ground with a " + fish + " in hand raised no "
                 + "placement ghost.");
            return null;
        }
        if (!placer().at(at, 0)) {
            placer().cancel();
            inventory().clearHand();
            fail("the " + fish + " would not go down at " + spot.x + "," + spot.y + ".");
            return null;
        }
        // New AND where we put it.
        //
        // "A stockpile that was not in the list before" is not the same as "the
        // stockpile we just made", and the difference is not small: gobs appear
        // as the map streams in, so a pile at the base coming into view counts
        // as new. Taking that one meant every later step worked on a pile
        // thirty-odd tiles away — the fish were carried to it, the barrow site
        // was measured from it, and the placement walked the character across
        // the map. Nothing reported an error, because each step did exactly what
        // it was told about the wrong object.
        //
        // The old trace hid it too: it printed the spot we aimed at rather than
        // where the gob it found actually was, so the two never appeared to
        // differ. It prints the gob's own position now.
        Gob[] found = new Gob[1];
        boolean got = waits().until(() -> {
            for (Gob g : Gobs.all(gui, PILE)) {
                if (before.contains(g.id)) continue;
                if (g.rc.dist(at) > pileNearTiles * MCache.tilesz.x) continue;
                found[0] = g;
                return true;
            }
            return false;
        }, 8_000);                       // the placement walks us there first
        if (!got) {
            // The fish is somewhere between the pack and the ground. Put the
            // interface back to a state the next step can work from: a ghost
            // still up or an item still on the cursor swallows every click
            // after it, so the failure would be blamed on whatever came next.
            placer().cancel();
            inventory().clearHand();
            Coord2d at2 = here();
            fail("the " + fish + " was committed but no " + Gobs.shortName(PILE)
                 + " appeared within " + pileNearTiles + " tiles of "
                 + spot.x + "," + spot.y
                 + String.format(" — we are %.1f tiles from it",
                                 (at2 == null) ? -1 : at2.dist(at) / MCache.tilesz.x)
                 + ". Either the walk there was blocked, or PILE is the wrong "
                 + "resource (it is '" + PILE + "').");
            return null;
        }
        trace("makePile: " + found[0].id + " at "
              + found[0].rc.floor(MCache.tilesz) + " (aimed at " + spot + ")");
        return found[0];
    }

    /**
     * Right-click bare ground to tip the barrow's stockpile out.
     *
     * Confirmed by a stockpile gob appearing that was not there before, not by
     * a pause — a barrow with nothing in it produces no pile and no complaint,
     * and a bot that assumed the pile was there then applies a fish to nothing.
     */
    public Gob dropPile(Gob barrow) throws InterruptedException {
        java.util.Set<Long> before = pileIds();
        final Coord spot = dryGroundNear();
        if (spot == null) { fail("nowhere clear to tip the pile out."); return null; }
        final Coord2d dropAt = Waters.centre(spot);
        // Take hold of the barrow first, exactly as when loading it. A
        // right-click on the ground while not holding one is a click on the
        // ground.
        if (barrow != null && !grabBarrow(barrow)) return null;
        trace("dropPile: right-clicking ground at " + spot);
        actions().clickGround(dropAt, 3);
        // New and near, for the same reason as makePile: a pile streaming into
        // view somewhere else is new too, and taking it sends every later step
        // across the map.
        Gob[] found = new Gob[1];
        boolean got = waits().until(() -> {
            for (Gob g : Gobs.all(gui, PILE)) {
                if (before.contains(g.id)) continue;
                if (g.rc.dist(dropAt) > pileNearTiles * MCache.tilesz.x) continue;
                found[0] = g;
                return true;
            }
            return false;
        }, 8_000);
        if (!got) {
            fail("no stockpile came out of the wheelbarrow — is there one in it? "
                 + "(barrow state " + Gobs.state(barrow) + " "
                 + Gobs.bits(Gobs.state(barrow)) + ")");
            return null;
        }
        return found[0];
    }

    /**
     * Load a stockpile into a wheelbarrow.
     *
     * Two clicks, in this order: take hold of the barrow, then right-click the
     * pile. Right-clicking the pile on its own was the old version and it does
     * something else entirely — with no barrow in hand it is just a click on a
     * stockpile.
     *
     * Both need a clear run at their target, since neither click routes.
     *
     * Gone from the world is the proof. A barrow that is full, or a pile that is
     * too big for one, refuses in silence.
     */
    public boolean takePile(Gob barrow, Gob pile) throws InterruptedException {
        if (pile == null) return true;
        if (barrow == null) { fail("no wheelbarrow to put the pile in."); return false; }
        long id = pile.id;

        if (!grabBarrow(barrow)) return false;

        if (!walkBeside(pile)) {
            fail("couldn't get a clear run at the stockpile.");
            return false;
        }
        actions().rightClick(pile);
        boolean gone = waits().until(() -> {
            for (Gob g : Gobs.all(gui, PILE)) if (g.id == id) return false;
            return true;
        }, 4_000);
        // And that it went INTO the barrow.
        //
        // The pile vanishing is not proof by itself — it is equally consistent
        // with the pile having been picked up some other way, or with the gob
        // simply going out of sight. The barrow says outright whether it is
        // carrying anything, so ask it. Rowing off with an empty barrow and a
        // pack still full of fish is the failure this prevents.
        if (gone) {
            waits().until(() -> Boolean.TRUE.equals(
                haven.automated.bot.Vehicles.barrowLoaded(barrow)), 2_000);
            Boolean loaded = haven.automated.bot.Vehicles.barrowLoaded(barrow);
            if (Boolean.FALSE.equals(loaded)) {
                fail("the stockpile went, but the wheelbarrow is still empty ("
                     + describeBarrow(barrow) + "). Not taking an empty barrow back "
                     + "to the boat.");
                return false;
            }
            trace("takePile: barrow now " + describeBarrow(barrow));
        }
        if (!gone)
            warn("the stockpile is still on the ground. Barrow rbuf "
                 + haven.automated.bot.Vehicles.rbuf(barrow) + ": "
                 + describeBarrow(barrow) + "; cursor " + actions().cursorName()
                 + String.format("; barrow is %.1f tiles from the pile",
                                 barrow.rc.dist(pile.rc) / MCache.tilesz.x)
                 + ". Either the push had something in the way, or the barrow is full.");
        return gone;
    }

    /**
     * Take hold of a wheelbarrow, and know that it worked.
     *
     * The pointer changing to {@link haven.automated.bot.Act#HAND} is the sign,
     * and it is the only one — a barrow is not lifted and not ridden, so there
     * is no pose, no vhand and no occupancy to read. Without it this was a
     * right-click followed by a fixed pause and a hope, and a barrow that was
     * never taken hold of failed silently at the NEXT step, where the pile
     * simply refused to move for no visible reason.
     */
    public boolean grabBarrow(Gob barrow) throws InterruptedException {
        if (barrow == null) { fail("no wheelbarrow to take hold of."); return false; }
        if (actions().holding()) return true;
        if (!walkBeside(barrow)) {
            fail("couldn't get a clear run at the wheelbarrow to take hold of it.");
            return false;
        }
        actions().rightClick(barrow);
        if (!waits().until(() -> actions().holding(), 4_000)) {
            fail("right-clicked the " + Gobs.shortName(Gobs.name(barrow))
                 + " but never got hold of it — the cursor is '"
                 + actions().cursorName() + "', and it should be '" + Act.HAND + "'.");
            return false;
        }
        trace("grabBarrow: holding " + barrow.id + " (cursor " + actions().cursorName() + ")");
        return true;
    }

    // ── Telling the two wheelbarrows apart ───────────────────────────────────
    //
    // A load in a boat is drawn as a MESH of the boat and has no gob of its own,
    // so while they are aboard there is nothing to identify, count or query.
    // Taking one out and hoping is what made the job try to fill a full one:
    // both barrows look identical the moment they are stowed.
    //
    // What CAN be read is the state a barrow wears once it is out — the same
    // ResDrawable state byte Cart uses to tell a tilted load from a parked one.
    // Which value means "has a stockpile in it" is not written down anywhere, so
    // it is learned by demonstration: whatever it wears just before a pile goes
    // in is empty, whatever it wears just after is full. Both are certain,
    // because in both cases we did it.

    private final java.util.Set<Integer> fullLook = new java.util.LinkedHashSet<>();
    private final java.util.Set<Integer> emptyLook = new java.util.LinkedHashSet<>();
    private static final String BARROW_FILE = "anglerbarrows.txt";

    /** The barrow's own state, in the terms the game uses for it. */
    public static String describeBarrow(Gob b) {
        int v = haven.automated.bot.Vehicles.rbuf(b);
        if (v < 0) return "unreadable";
        return (((v & ~1) != 0) ? "FULL" : "empty")
             + (((v & 1) != 0) ? ", held" : ", loose");
    }

    public Integer barrowLook(Gob b) {
        return (b == null) ? null : haven.automated.movement.Cart.lookOf(b);
    }

    /** Record what a barrow looks like in a state we know it to be in. */
    public void learnBarrow(Gob b, boolean full) {
        Integer v = barrowLook(b);
        if (v == null) return;
        boolean fresh;
        if (full) { fresh = fullLook.add(v); emptyLook.remove(v); }
        else      { fresh = emptyLook.add(v); fullLook.remove(v); }
        if (fresh) {
            trace("barrow state " + v + " means " + (full ? "FULL" : "EMPTY"));
            saveBarrows();
        }
    }

    /**
     * TRUE full, FALSE empty, null unreadable.
     *
     * Read straight off the barrow's state byte, which says so outright: 0
     * empty and not being pulled, 1 empty and being pulled, 6 full and not
     * being pulled, 7 full and being pulled. The low bit is our hand on it; the
     * rest is whether there is anything in it.
     *
     * Nothing is learned, remembered or inferred here any more. The learned
     * look tables below survive only as a fallback for a state nobody has
     * documented — if the byte reads, the byte wins.
     */
    public Boolean barrowIsFull(Gob b) {
        Boolean loaded = haven.automated.bot.Vehicles.barrowLoaded(b);
        if (loaded != null) return loaded;
        Integer v = barrowLook(b);
        if (v == null) return null;
        if (fullLook.contains(v)) return Boolean.TRUE;
        if (emptyLook.contains(v)) return Boolean.FALSE;
        return null;
    }

    /**
     * Get an EMPTY wheelbarrow off the boat.
     *
     * The server decides which load a probe brings out, so the right one is not
     * something that can be asked for — it is something to check for and put
     * back. A full one goes straight back aboard and the next is tried.
     */
    public Gob takeEmptyBarrow(Gob boat) throws InterruptedException {
        return takeBarrow(boat, false);
    }

    /** The full one, for delivering. Same dance, other answer. */
    public Gob takeFullBarrow(Gob boat) throws InterruptedException {
        return takeBarrow(boat, true);
    }

    /**
     * Get the wheelbarrow we actually want off the boat.
     *
     * They are told apart by WHERE THEY ARE, not by what they look like. Cargo
     * has no gob id, but the two barrows sit at different points along the hull
     * and {@link haven.automated.bot.Vehicles#loads} reads that off the same
     * sweep it already does. So each end is a slot with a remembered state:
     * FRONT and BACK, each empty or full.
     *
     * The state byte is still learned alongside, because it is a free
     * cross-check — if what comes out disagrees with the slot we asked for, the
     * bookkeeping is wrong and it says so rather than quietly filling a full
     * barrow a second time.
     */
    private Gob takeBarrow(Gob boat, boolean wantFull) throws InterruptedException {
        Boolean end = slotWith(wantFull);
        if (end == null) {
            trace("takeBarrow: no slot known to be "
                  + (wantFull ? "full" : "empty") + " — taking either and looking");
        }
        if (!carrier().loaded()) {
            if (!walkBeside(boat))
                warn("couldn't get a clear run at the boat to unload it — trying anyway.");
            if (!vehicles().unload(boat, end)) {
                fail("nothing came off the boat. Cargo last counted: "
                     + vehicles().lastCargo() + "; probing allowed here: "
                     + vehicles().canProbe() + ". Are the wheelbarrows aboard?");
                return null;
            }
            tookFrom = end;
        }
        Gob b = carrier().held(BARROW);
        if (b == null) {
            Gob any = carrier().load();
            fail("something came off the boat but it is not a "
                 + Gobs.shortName(BARROW) + ". BARROW is '" + BARROW
                 + "'; what is on the shoulder is "
                 + ((any == null) ? "nothing this can see" : Gobs.name(any)) + ".");
            return null;
        }

        // What we actually got. If the state byte knows, believe it over the
        // bookkeeping and correct the slot we took it from.
        Boolean got = barrowIsFull(b);
        if (got != null && tookFrom != null) setSlot(tookFrom, got);
        if (got != null && got.booleanValue() != wantFull) {
            trace("takeBarrow: wanted " + (wantFull ? "full" : "empty") + ", the "
                  + endName(tookFrom) + " one is " + (got ? "full" : "empty")
                  + " — putting it back and taking the other");
            if (!vehicles().stow(boat)) {
                fail("couldn't put the wrong wheelbarrow back in the boat.");
                return null;
            }
            Boolean other = (tookFrom == null) ? null : Boolean.valueOf(!tookFrom);
            if (!vehicles().unload(boat, other)) {
                fail("couldn't get the other wheelbarrow out of the boat.");
                return null;
            }
            tookFrom = other;
            b = carrier().held(BARROW);
            if (b == null) { fail("the other load is not a wheelbarrow."); return null; }
            Boolean got2 = barrowIsFull(b);
            if (got2 != null && tookFrom != null) setSlot(tookFrom, got2);
        }
        trace("takeBarrow: using the " + endName(tookFrom) + " barrow "
              + b.id + " (state " + barrowLook(b) + "), slots " + slotsLine());
        return b;
    }

    // ── The two slots ────────────────────────────────────────────────────────
    //
    // TRUE is the forward end, FALSE the after end — the ends of the hull as
    // Vehicles.loads orders them. Which is genuinely the bow does not matter;
    // what matters is that the same end always gets the same name.

    /** Whether each end holds a full barrow. null where it is not known. */
    private Boolean frontFull = null, backFull = null;
    /** The end the barrow on our shoulder came out of, so putting it back can
     *  be recorded. With one slot free the stow can only fill that one. */
    private Boolean tookFrom = null;

    private static String endName(Boolean front) {
        return (front == null) ? "either" : (front ? "FRONT" : "BACK");
    }

    private void setSlot(Boolean front, Boolean full) {
        if (front == null) return;
        if (front) frontFull = full; else backFull = full;
    }

    private Boolean slotState(Boolean front) {
        if (front == null) return null;
        return front ? frontFull : backFull;
    }

    /** An end known to hold what we want, or null if neither is known. */
    private Boolean slotWith(boolean full) {
        if (frontFull != null && frontFull == full) return Boolean.TRUE;
        if (backFull != null && backFull == full) return Boolean.FALSE;
        return null;
    }

    /** Record what went back aboard. */
    public void stowedBarrow(boolean full) {
        if (tookFrom != null) setSlot(tookFrom, full);
        tookFrom = null;
    }

    public String slotsLine() {
        return "front=" + (frontFull == null ? "?" : (frontFull ? "full" : "empty"))
             + " back=" + (backFull == null ? "?" : (backFull ? "full" : "empty"));
    }

    private void saveBarrows() {
        java.io.File f = haven.automated.areas.BotAreaManager.dataFile(BARROW_FILE);
        java.io.File dir = f.getParentFile();
        if (dir != null) dir.mkdirs();
        try (java.io.PrintWriter w = new java.io.PrintWriter(f, "UTF-8")) {
            w.println("# Wheelbarrow states. full|N or empty|N");
            for (int v : fullLook) w.println("full|" + v);
            for (int v : emptyLook) w.println("empty|" + v);
        } catch (Exception ignored) {
        }
    }

    private void loadBarrows() {
        java.io.File f = haven.automated.areas.BotAreaManager.dataFile(BARROW_FILE);
        if (!f.exists()) return;
        try {
            for (String line : java.nio.file.Files.readAllLines(
                     f.toPath(), java.nio.charset.StandardCharsets.UTF_8)) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                String[] p = line.split(java.util.regex.Pattern.quote("|"));
                if (p.length < 2) continue;
                int v = Integer.parseInt(p[1].trim());
                if (p[0].equals("full")) fullLook.add(v); else emptyLook.add(v);
            }
        } catch (Exception ignored) {
        }
    }

    /** What is known about telling them apart, for the panel. */
    public String barrowLine() {
        Gob b = boat();
        StringBuilder s = new StringBuilder("barrows: slots " + slotsLine()
                                            + "; " + vehicles().describeLoads(b));
        for (Gob g : Gobs.all(gui, BARROW)) {
            int v = haven.automated.bot.Vehicles.rbuf(g);
            s.append("; ").append(g.id).append(" rbuf=").append(v)
             .append(v < 0 ? "" : ((v & ~1) != 0 ? " FULL" : " empty"))
             .append((v > 0 && (v & 1) != 0) ? " (held)" : "");
        }
        return s.toString();
    }

    /**
     * How much room a thing needs where it is put down.
     *
     * Its own half-extent, from its own collision box — never a guess and never
     * a shared constant. Half a tile is right for a stockpile and nowhere near
     * right for a boat, and a site chosen at the wrong size is one the server
     * refuses without saying why: "the ghost would not go down" with nothing to
     * indicate that the ground was the problem.
     */
    public double footprint(Gob g) {
        double half = MCache.tilesz.x / 2;
        if (g == null) return half;
        try {
            haven.automated.movement.Obstacles.Box box =
                haven.automated.movement.Obstacles.boxOf(g);
            if (box != null) half = Math.max(box.half.x, box.half.y);
        } catch (RuntimeException e) {
        }
        return half;
    }

    private java.util.Set<Long> pileIds() {
        java.util.Set<Long> out = new java.util.HashSet<>();
        for (Gob g : Gobs.all(gui, PILE)) out.add(g.id);
        return out;
    }

    /** Ground near us to put something on: dry, level and empty. Everything
     *  this bot sets down is a stockpile or stands beside one, and all three
     *  conditions are refused in silence when they are not met. */
    private Coord dryGroundNear() {
        return Waters.clearGroundNear(gui, Waters.here(gui), 2, 8, true);
    }

    /**
     * Bring the boat to the nearest shore and step out of it.
     *
     * The shore is chosen by flooding the water rather than by looking for the
     * nearest land, for the same reason every other route here is: land across
     * a headland is near and unreachable.
     */
    public boolean ashore() throws InterruptedException {
        note = "going ashore";
        if (!afloat()) return true;
        Coord me = Waters.here(gui);

        // Not "water that touches land" — water the hop works from.
        //
        // Those are different questions and the difference is the character's
        // life. Getting out throws them a tile clear of the boat along the
        // bearing of the click, so what has to be dry is the ground a tile or
        // two out, not the tile clicked; a water tile with a single strip of
        // sand beside it and sea beyond touches land and is not somewhere to
        // get out. Waters.landings only returns spots where the whole landing
        // corridor is dry.
        List<Coord> spots = Waters.landings(gui, me, reachTiles, landingTries);
        if (spots.isEmpty()) {
            fail("no landing within " + reachTiles + " tiles — nowhere the boat can "
                 + "be left without stepping into the water. "
                 + Waters.landingReport(gui, here()));
            return false;
        }

        int shortOf = 0;
        for (Coord spot : spots) {
            check();
            // Tight, because the hop starts wherever the boat actually stops.
            // Arrival is not the gate, though: the landing check below is, and
            // it is made from the real position — so a walk that stopped a
            // little short is worth testing rather than abandoning.
            if (!walkTo(() -> Waters.centre(spot), 1.0))
                trace("ashore: didn't quite reach " + spot.x + "," + spot.y
                      + " — checking the landing from here anyway");

            Coord2d at = here();
            if (Waters.landingBearing(gui, at) == null) {
                // Two quite different failures, and telling them apart is the
                // whole diagnosis.
                //
                // If the spot we AIMED at still has a corridor, the spot was
                // fine and the boat simply is not on it — a walk that stopped
                // short, or a goal snapped out of ground the hull may not enter,
                // and the fix is about the walk. If the spot has lost its
                // corridor too, the spot was never any good and the fix is about
                // how landings are chosen. Reported as one line rather than
                // inferred later from two.
                Coord2d want = Waters.centre(spot);
                boolean spotStillGood = Waters.landingBearing(gui, want) != null;
                double off = (at == null) ? -1 : at.dist(want) / MCache.tilesz.x;
                if (spotStillGood) {
                    shortOf++;
                    trace(String.format(
                        "ashore: %d,%d HAS a landing but the boat stopped %.2f tiles "
                        + "off it, and from where it actually is there is none. %s",
                        spot.x, spot.y, off, Waters.landingReport(gui, at)));
                    // One more go, much tighter. The boat is already alongside;
                    // this is closing a gap, not routing.
                    if (walkTo(() -> want, 0.35)
                        && Waters.landingBearing(gui, here()) != null) {
                        trace("ashore: closed the gap — " + Waters.landingReport(gui, here()));
                        if (vehicles().leave()) return true;
                    }
                } else {
                    trace("ashore: " + Waters.landingReport(gui, at) + " — trying the next spot");
                }
                continue;
            }
            trace("ashore: " + Waters.landingReport(gui, at));
            if (vehicles().leave()) return true;
        }
        fail("couldn't get out of the boat at any of " + spots.size()
             + " landings tried"
             + (shortOf > 0
                ? (" — " + shortOf + " of them were good spots the boat could not be "
                   + "brought onto. That is a routing limit, not a shortage of "
                   + "shoreline: the hull is planned at "
                   + haven.automated.movement.MoveProfile.detect(gui)
                   + ", and land is grown by that radius, so water close enough to "
                   + "hop from may be water the boat is not allowed to enter.")
                : ".")
             + " " + Waters.landingReport(gui, here()));
        return false;
    }

    // ── The trip home ────────────────────────────────────────────────────────

    /**
     * Everything at base: deliver the catch, restock the tackle, and get back
     * out on the water.
     *
     * Hearth travel rather than rowing, and the boat comes along because
     * anything on the shoulder does. That is the whole reason the boat is
     * picked up rather than left: a boat left on a beach is a boat to be rowed
     * back to.
     */
    public boolean homeRun() throws InterruptedException {
        note = "going home";
        // Why we are going, so the check at the end can ask whether it worked.
        //
        // Without that check this branch is the loop FRAMEWORK.md warns about:
        // the round comes back here every pass, the stall detector never runs
        // because the branch continues before reaching it, and a bot with an
        // unmarked tackle area walks home for ever without ever saying that the
        // tackle area is unmarked.
        boolean wentForSupplies = needsRestock();
        if (!ashore()) return false;

        Gob boat = boat();
        if (boat != null && !carrier().loaded()) {
            if (!walkBeside(boat)) warn("couldn't get a clear run at the boat to lift it.");
            if (!vehicles().lift(this, boat))
                warn("couldn't pick the boat up — going home without it.");
        }
        if (!goHome()) return false;

        // Put the boat down by the hearth before doing anything else.
        //
        // Everything after this is errands — cupboards, a delivery area, doors
        // — and doing them with a hull on the shoulder is what marched the boat
        // all the way to the tackle cupboard. It is also slower and wider than
        // it needs to be at every step.
        //
        // It used to ask for the nearest LAND tile, which standing at the
        // hearth is the tile under our own feet: the placement was refused, the
        // warning was one line, and the run carried on carrying it. A site has
        // to be dry, level, empty and not underneath us — the same rule as
        // every other placement — and we stand beside it rather than on it.
        if (carrier().loaded()) {
            Gob held = carrier().held(BOAT);
            Coord spot = Waters.clearGroundNear(gui, Waters.here(gui), 2, boatParkTiles,
                                                true, null, footprint(held));
            if (spot == null) {
                warn("nowhere clear and flat within " + boatParkTiles
                     + " tiles of the hearth to leave the boat — carrying it round "
                     + "the errands instead. " + Waters.siteReport(gui, Waters.here(gui),
                                                                   boatParkTiles, true, null));
            } else {
                Coord2d at = Waters.centre(spot);
                if (!walkBeside(at))
                    warn("couldn't get beside " + spot.x + "," + spot.y
                         + " — trying to set the boat down anyway.");
                if (carrier().putDown(held, at, 0)) {
                    remember(boat());
                    status("Left the boat at " + spot.x + "," + spot.y
                           + " while doing the errands.");
                } else {
                    warn("couldn't set the boat down by the hearth — the line above "
                         + "says which part refused. Carrying it round the errands.");
                }
            }
        }

        if (!deliver()) return false;

        // Empty-handed before the cupboards.
        //
        // A container is opened by clicking it, and a click needs a clear run —
        // which a character with a wheelbarrow on their shoulder does not have.
        // The restock then walks all the way there and opens nothing, which
        // reads as the cupboards being wrong.
        if (carrier().loaded()) {
            Gob load = carrier().load();
            Gob b = boat();
            boolean stowed = (b != null) && walkBeside(b) && vehicles().stow(b);
            if (stowed) {
                stowedBarrow(false);
                trace("homeRun: put the " + Gobs.shortName(Gobs.name(load))
                      + " back in the boat before restocking");
            } else {
                Coord park = Waters.clearGroundNear(gui, Waters.here(gui), 2,
                                                    boatParkTiles, true, null,
                                                    footprint(load));
                if (park != null && walkBeside(Waters.centre(park))
                    && carrier().putDown(load, Waters.centre(park), 0))
                    trace("homeRun: set the " + Gobs.shortName(Gobs.name(load))
                          + " down at " + park.x + "," + park.y + " before restocking");
                else
                    warn("carrying something into the cupboards — they may not open.");
            }
        }

        if (!restock()) return false;

        if (wentForSupplies && needsRestock()) {
            fail("came all the way home and still need supplies — "
                 + (tackle == null ? "no tackle area is marked."
                    : delivery == null ? "no delivery area is marked, so the pack is still full."
                    : "the marked cupboards did not have "
                      + gear.linesLeft(this) + " lines / " + gear.hooksLeft(this)
                      + " hooks / " + gear.tipsLeft(this) + " " + gear.tipKind()
                      + "s worth of restocking, and the pack has "
                      + inventory().free() + " squares free."));
            return false;
        }

        // Back to where the boat was left, before looking for it.
        //
        // The errands go wherever the marks are — the tackle cupboards were a
        // level change and ninety tiles away this time — and the boat is at the
        // hearth where it was parked. Asking for it from the cupboards finds
        // nothing in sight, and the run then ends on "no boat: pick the rowboat
        // up before starting", having done everything else correctly.
        //
        // The hearth is where it is, and the hearth is one action away.
        if (!carrier().loaded() && boat() == null) {
            trace("homeRun: no boat in sight from here — going back to the hearth for it"
                  + ((lastBoatTile == null) ? ""
                     : (" (left at " + lastBoatTile.x + "," + lastBoatTile.y + ")")));
            if (!goHome())
                warn("couldn't get back to the hearth to collect the boat.");
        }

        // And back out. The boat has to be carried to the water: a hull sitting
        // on grass cannot be boarded, so leaving it where the deliveries were
        // done and then trying to get in would fail at the last step of an
        // otherwise complete trip.
        Gob home = boat();
        if (home == null && !carrier().loaded()) {
            fail("restocked, but the boat is not where it was left"
                 + ((lastBoatTile == null) ? "."
                    : (" (" + lastBoatTile.x + "," + lastBoatTile.y + ")."))
                 + " Stopping rather than leaving without it.");
            return false;
        }
        if (home != null && !carrier().loaded()) {
            if (!walkBeside(home)) warn("couldn't get a clear run at the boat to carry it out.");
            else if (!vehicles().lift(this, home)) {
                fail("couldn't pick the boat back up to carry it to the water.");
                return false;
            }
        }
        trips++;
        return launch();
    }

    /**
     * Empty every full barrow into the delivery area.
     *
     * The stockpile is left standing there — that is what a delivery area is —
     * so this is the one place a pile is not picked back up.
     */
    public boolean deliver() throws InterruptedException {
        if (delivery == null) {
            warn("no delivery area marked — the catch stays in the boat.");
            return true;
        }
        // Nothing to deliver means nothing to unload.
        //
        // This used to start by taking a barrow off the boat whatever the state
        // of the trip, so a run that came home for BAIT hauled a wheelbarrow out
        // for no reason and then carried it round the errands — and a
        // wheelbarrow on the shoulder is why the cupboards would not open.
        if (!slotKnownFull(Boolean.TRUE) && !slotKnownFull(Boolean.FALSE)
            && fishCarried() == 0) {
            trace("deliver: nothing aboard is known to be full and no fish carried "
                  + "(slots " + slotsLine() + ") — leaving the boat alone");
            return true;
        }
        note = "delivering";
        Gob boat = boat();
        if (boat == null) { warn("no boat at base to unload."); return true; }

        for (int i = 0; i < barrowsCarried; i++) {
            check();
            // A FULL one — the point of the trip. Taking whichever came out
            // first meant an empty barrow could be carried to the delivery area
            // and tipped out to no effect, while the full one stayed aboard.
            Gob barrow = takeFullBarrow(boat);
            if (barrow == null) break;                   // nothing left aboard
            if (Boolean.FALSE.equals(barrowIsFull(barrow))) {
                // Every full one has been dealt with. Put this back rather than
                // walking it to the delivery area to tip out nothing.
                trace("deliver: that one is empty — putting it back, done");
                if (walkBeside(boat) && vehicles().stow(boat)) stowedBarrow(false);
                break;
            }
            if (!goTo(delivery))
                trace("deliver: goTo(delivery) said no — looking around anyway");
            Coord spot = deliverySpot();
            if (spot == null) {
                fail("the delivery area is not on this level, or is full.");
                return false;
            }
            if (!carrier().putDown(barrow, Waters.centre(spot), 0)) {
                fail("couldn't set the wheelbarrow down in the delivery area.");
                return false;
            }
            barrow = Gobs.nearest(here(), Gobs.all(gui, BARROW));

            Gob pile = dropPile(barrow);
            if (pile == null) return false;
            // Emptied, and we watched it happen — so whatever it wears now is
            // what empty looks like.
            learnBarrow(barrow, false);
            // And it stays. Left standing is the delivery.
            delivered++;
            status("Delivered a barrow's pile (" + delivered + " so far).");

            if (barrow == null) barrow = Gobs.nearest(here(), Gobs.all(gui, BARROW));
            if (!carrier().lift(this, barrow)) {
                warn("couldn't pick the emptied wheelbarrow back up.");
                return false;
            }
            if (!walkBeside(boat) || !vehicles().stow(boat)) {
                warn("couldn't put the wheelbarrow back in the boat.");
                return false;
            }
            stowedBarrow(false);
        }
        fullBarrows = 0;
        // Everything aboard has been tipped out, so both ends are empty
        // whatever the bookkeeping had drifted to.
        setSlot(Boolean.TRUE, Boolean.FALSE);
        setSlot(Boolean.FALSE, Boolean.FALSE);

        // Whatever is still in the pack goes in the last pile too.
        List<String> left = speciesCarried();
        if (!left.isEmpty()) {
            Gob pile = Gobs.nearest(here(), Gobs.in(gui, delivery, PILE));
            if (pile != null && walkBeside(pile)) {
                for (String fish : left) containers().dumpInto(pile, fish, actions());
            }
        }
        return true;
    }

    /** Free ground inside the delivery mark to set a pile on. */
    private Coord deliverySpot() {
        return Waters.landIn(gui, (delivery == null) ? null : delivery.tiles(gui), here());
    }

    /**
     * Fill up on tackle from the marked cupboards.
     *
     * The ratio is one line to one hook to several baits, because that is the
     * rate they are actually used up at, and the total is capped at a fraction
     * of the room available so there is still somewhere to put fish.
     */
    public boolean restock() throws InterruptedException {
        if (tackle == null) {
            warn("no tackle area marked — nothing to restock from.");
            return true;
        }
        note = "restocking";
        upkeep.openEquippedContainers();
        int space = FishingRig.tackleSpace(this, creelCaption);
        int budget = (int) Math.max(1, Math.floor(space * stockFraction));
        int sets = Math.max(1, budget / (2 + tipsPerSet));
        Map<String, Integer> want = gear.shoppingList(sets, tipsPerSet);

        // What is CARRIED, before and after. Not what is on screen: an open
        // cupboard full of hooks is not a pocket full of hooks, and a restock
        // that cannot tell the difference walks in, opens everything, works out
        // that it already has what it came for, and leaves empty-handed with a
        // cheerful report.
        int had = gear.linesLeft(this) + gear.hooksLeft(this) + gear.tipsLeft(this);
        status("Restocking " + want + " (room for " + space + ", taking " + budget
               + "; carrying " + had + " pieces of tackle now).");
        int took = Supplies.restock(this, tackle, want);
        int now = gear.linesLeft(this) + gear.hooksLeft(this) + gear.tipsLeft(this);
        tell("restocked " + took + " items; carried tackle " + had + " -> " + now
             + " (" + gear.linesLeft(this) + " lines, " + gear.hooksLeft(this)
             + " hooks, " + gear.tipsLeft(this) + " " + gear.tipKind() + "s).");
        if (took <= 0 && now <= had) {
            warn("nothing actually came out of the marked cupboards — check they "
                 + "hold " + want.keySet() + " and that the pack has room.");
        }
        return true;
    }

    // ── Steps, for testing one thing at a time ───────────────────────────────

    /*
     * Every one of these is a whole interaction that fails in a way that
     * surfaces minutes away from its cause when it happens inside a round trip.
     * Being able to stand next to the thing and press one button is the
     * difference between settling a guess in a glance and reconstructing it
     * from chat afterwards.
     */

    public void stepLaunch() throws InterruptedException { rig(); launch(); }
    public void stepAshore() throws InterruptedException { rig(); ashore(); }
    public void stepMend() throws InterruptedException {
        rig();
        tell("rod: " + gear.describe(this));
        tell("after mending: " + gear.mendFully(this));
    }

    public void stepCastHere() throws InterruptedException {
        rig();
        Coord me = Waters.here(gui);
        if (me == null) { fail("nowhere to cast from."); return; }
        Map<String, Integer> got = read(me);
        Dialogs.close(Dialogs.first(gui, FISH_WINDOW));
        tell("cast at " + me.x + "," + me.y + " -> "
             + (got == null ? "the cast failed" : got.isEmpty() ? "no window" : got.toString()));
    }

    public void stepSurveyOne() throws InterruptedException { rig(); surveyOnce(); }
    public void stepFishOnce() throws InterruptedException { rig(); fishOnce(); }
    public void stepStow() throws InterruptedException { rig(); stowCatch(); }
    public void stepDeliver() throws InterruptedException { rig(); deliver(); }
    public void stepRestock() throws InterruptedException { rig(); restock(); }
    public void stepHome() throws InterruptedException { rig(); homeRun(); }

    public void stepUnloadBoat() throws InterruptedException {
        rig();
        Gob b = boat();
        if (b == null) { fail("no boat in sight."); return; }
        tell("the boat is carrying " + vehicles().cargo(b) + " thing(s).");
        if (!walkBeside(b)) { warn("couldn't get a clear run at it."); return; }
        tell("unload: " + vehicles().unload(b));
    }

    public void stepStowBoat() throws InterruptedException {
        rig();
        Gob b = boat();
        if (b == null) { fail("no boat in sight."); return; }
        if (!walkBeside(b)) { warn("couldn't get a clear run at it."); return; }
        tell("stow: " + vehicles().stow(b));
    }

    public void stepReport() {
        rig();
        // A real count, taken here because this runs on a bot thread where the
        // renderer can actually answer. The panel then shows it until the next
        // time somebody asks.
        Gob b = boat();
        if (b != null) vehicles().cargo(b);
        tell(vitalsLine());
        tell(waterLine());
        tell(landingLine());
        tell(boatLine());
        tell(gear.describe(this));
        tell(atlasLine());
        tell(actionLine());
    }

    // ── Live readings, for the panel ─────────────────────────────────────────

    public String vitalsLine() {
        return String.format("energy %.0f%%  stam %.0f%%  hp %s  |  %s",
                             meters().energyShown(), meters().stamina() * 100,
                             haven.automated.bot.Vitals.healthShown(),
                             Almanac.now(gui));
    }

    public String waterLine() {
        Coord t = Waters.here(gui);
        return "on " + Waters.describe(gui, t)
            + (inSanctuary() ? "  SAFE (nothing can reach)" : "")
            + "  afloat=" + afloat();
    }

    /**
     * How the walker is currently modelling us.
     *
     * Worth a row of its own because the two numbers in it are the difference
     * between a boat that can leave a bank and one that reports being enclosed
     * against it. Routing happens at the hull's WIDTH; the reach is only used
     * to decide how far back to stand from something being clicked. If the
     * width ever reads anywhere near the reach, the collision box is being read
     * as a square and that is the bug.
     */
    public String profileLine() {
        try {
            // The walker's last reading, not a fresh one. This runs in a widget
            // tick; working out a profile there walks every gob and drives the
            // towing detector from a second thread. Trap 21.
            return "walking as: " + haven.automated.movement.MoveProfile.last();
        } catch (RuntimeException e) {
            return "walking as: unreadable (" + e + ")";
        }
    }

    /** Whether the character could get out of the boat from where they are,
     *  and where they would come down. The one reading worth having before
     *  anything sends a step-out click. */
    public String landingLine() {
        return "getting out: " + Waters.landingReport(gui, here());
    }

    /**
     * The boat, as a live reading.
     *
     * The cargo count is the LAST one taken, never a fresh one. Counting means
     * a few hundred round trips to the render thread, and this line is redrawn
     * twice a second from inside a widget tick — where a round trip cannot
     * complete at all, because the answer is delivered under the very lock the
     * tick is holding. Doing it here hung the client outright.
     *
     * A stale number costs nothing and is marked as stale.
     */
    public String boatLine() {
        Gob b = boat();
        StringBuilder s = new StringBuilder("boat: ");
        if (b == null) s.append("none in sight");
        else s.append(Gobs.shortName(Gobs.name(b))).append(" id ").append(b.id)
              .append(" state ").append(Gobs.state(b)).append(' ')
              .append(Gobs.bits(Gobs.state(b)));
        int load = vehicles().lastCargo();
        s.append(" cargo ").append((load < 0) ? "not looked yet"
                                   : String.format("%d (%.0fs ago)", load,
                                                   vehicles().cargoAge()));
        s.append(" | ours id ").append(boatId).append(" last at ")
         .append((lastBoatTile == null) ? "?" : (lastBoatTile.x + "," + lastBoatTile.y))
         .append(boatMissing > 0 ? (" MISSING " + boatMissing + " rounds") : "");
        s.append(" | riding: ").append(vehicles().describe());
        s.append(" carrying: ").append(carrier().loaded())
         .append(" id ").append(carrier().loadId());
        s.append(" barrows full ").append(fullBarrows).append('/').append(barrowsCarried)
         .append(", on the ground near me ").append(barrowsOut());
        return s.toString();
    }

    /**
     * What the round loop would do next, and on what grounds.
     *
     * The three decisions that route the whole job — stow, go home, or fish —
     * are each a conjunction of several readings, and from outside they all look
     * like "it went home again". This prints the readings.
     */
    public String planLine() {
        StringBuilder b = new StringBuilder("next: ");
        if (mode == Mode.SURVEY) {
            b.append("survey (never stows, never restocks)");
        } else if (wantsStowing()) {
            b.append("STOW — ").append(fishCarried()).append(" fish, slots ")
             .append(slotsLine());
        } else if (needsRestock()) {
            b.append("HOME — ");
            if (gear.state(this) != FishingRig.State.READY)
                b.append("rod is ").append(gear.state(this))
                 .append(" and spares are line ").append(gear.linesLeft(this))
                 .append('/').append(spareLines)
                 .append(", hook ").append(gear.hooksLeft(this)).append('/').append(spareHooks)
                 .append(", tip ").append(gear.tipsLeft(this)).append('/').append(spareTips);
            else
                b.append("nowhere left to put fish — slots ").append(slotsLine())
                 .append(", pack ").append(inventory().free()).append(" free");
        } else {
            b.append("FISH — pack ").append(inventory().free()).append(" free, slots ")
             .append(slotsLine()).append(", rod ").append(gear.state(this));
        }
        return b.toString();
    }

    /**
     * Everything carried whose name mentions a fish but is not one.
     *
     * The count matches species names EXACTLY, because a Filet of Trout is not
     * a Trout. That is right, and it is also the one thing that can silently
     * make a full pack read as empty: if the caught item is not named exactly
     * what the menu called it, nothing is counted, the bot never decides to go
     * ashore, and it fishes for ever with no sign of why. So the near misses
     * are printed rather than left to be guessed at.
     */
    public List<String> notCountedAsFish() {
        List<String> out = new ArrayList<>();
        for (haven.WItem w : inventory().allCarried()) {
            if (isFish(w)) continue;
            String n = haven.automated.bot.Inv.nameOf(w);
            if (n == null) continue;
            for (String fish : FishingAtlas.fishingOptions) {
                if (n.contains(fish)) { out.add(n + " [" + haven.automated.bot.Inv.resOf(w) + "]"); break; }
            }
        }
        return out;
    }

    public String bagLine() {
        List<String> odd = notCountedAsFish();
        return "pack " + inventory().free() + " free, creels "
            + containers().freeIn(creelCaption) + " free, fish " + fishCarried()
            + " " + speciesCarried()
            + (odd.isEmpty() ? "" : ("; NOT counted as fish: " + odd));
    }

    public String atlasLine() {
        Coord me = Waters.here(gui);
        return atlas.census(gui, target())
            + "; map marks " + haven.automated.world.MapMarks.count(gui, MARK_PREFIX)
            + (me == null ? "" : "; here: " + atlas.at(gui, me));
    }

    public String actionLine() {
        return "fish action " + (actions().hasMenuRes(FISH_ACTION) ? "present" : "MISSING")
            + "; menu actions like 'fish': " + actions().actionsLike("fish")
            + "; pose fishing=" + fishing()
            + "; cursor " + actions().cursorName();
    }

    public String nextLine() {
        Coord n = nextSample();
        return "next sample: " + ((n == null) ? "none within reach"
                                  : (n.x + "," + n.y))
            + "; skipped " + unreachable.size()
            + "; sampled " + sampled + ", caught " + caught
            + ", delivered " + delivered + ", trips " + trips;
    }

    public String marksLine() {
        Coord s = fishingSpot();
        return mode + "; delivery " + describe(delivery) + ", tackle " + describe(tackle)
            + ", water " + describe(homeWater) + ", spot " + describe(bestSpot)
            + "; will fish at " + ((s == null) ? "nowhere yet"
                                   : (s.x + "," + s.y + (bestSpot == null ? " (atlas)" : " (marked)")));
    }

    private String describe(Anchor a) {
        if (a == null) return "unmarked";
        haven.Area t = a.tiles(gui);
        return (t == null) ? "elsewhere" : (t.ul.x + "," + t.ul.y);
    }

    /** Everything guessed, with its live value, in one place. */
    public String guessLine() {
        return "guesses: window='" + FISH_WINDOW + "' pose=" + FISH_POSE
            + " lift=" + carrier().liftAction
            + " cursor=" + actions().cursorName()
            + (actions().holding() ? " (HOLDING)" : "")
            + " hop=" + Waters.hopMinTiles + ".." + Waters.hopMaxTiles + " tiles"
            + " step=" + surveyStep + " reach=" + reachTiles
            + (stowAfterOneFish || pilePerBarrow
               ? "  DEBUG: stow after one fish=" + stowAfterOneFish
                 + ", one pile fills a barrow=" + pilePerBarrow
               : "");
    }
}
