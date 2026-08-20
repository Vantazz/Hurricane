package haven.automated.bots;

import haven.Coord;
import haven.Coord2d;
import haven.FlowerMenu;
import haven.GameUI;
import haven.Gob;
import haven.IMeter;
import haven.ISBox;
import haven.Inventory;
import haven.Loading;
import haven.MCache;
import haven.Resource;
import haven.Utils;
import haven.WItem;
import haven.Window;
import haven.automated.movement.MoveProfile;
import haven.automated.movement.Obstacles;
import haven.automated.bot.Bot;
import haven.automated.bot.Gobs;
import haven.automated.bot.Inv;
import haven.automated.bot.Progress;
import haven.automated.bot.Vitals;
import haven.automated.movement.Steersman;
import haven.automated.world.Anchor;
import haven.automated.world.Traveller;

import java.awt.Color;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static haven.OCache.posres;

/**
 * Keeps the larder stocked with grub-grubs.
 *
 * A round trip rather than a task: stand in a thicket until the ticks that
 * attach to you fill the inventory, cook them at a fireplace, put the food in a
 * cupboard, go back. The bot's own ground — thicket, fireplace, cupboards,
 * woodpile — is marked from its window and stored in its own file, exactly as
 * the {@link TreeChopper}'s is, so nothing here depends on a shared registry.
 *
 * <h2>Standing still is the dangerous part</h2>
 *
 * This job earns its food by being bitten. Every tick that attaches leaves a
 * wound, wounds take the ceiling off the character's health, and a character
 * whose ceiling reaches the floor is dead — so a bot that simply loops will kill
 * the character it is working for, slowly and without ever doing anything wrong.
 * Healing is what stops that, healing wants energy, and the food being made is
 * the energy. So eating is not an errand this job runs when convenient; it is
 * part of the loop, and it outranks the work.
 *
 * The other standing danger is the ordinary one: an animal arriving while the
 * character is rooted in a thicket. The same check the chopper uses guards this,
 * and here it matters more, because the whole job is standing still.
 */
public class GrubStocker extends Bot {
    /** What the ticks are called, and what they become. */
    private static final String TICK = "Tick";
    private static final String FOOD = "Grub-Grub";
    /** The recipe's window caption, so a wrongly-set craft window is noticed
     *  rather than repeatedly told to make something else. */
    public String recipe = "Grub-Grub";

    /** How many ticks one grub-grub costs. Below this the recipe cannot be
     *  filled, which is what "done cooking" actually means. */
    public int ticksPerGrub = 2;

    /** The menu action that puts a lit brand on the cursor, by the name written
     *  on its button. Looked up rather than guessed — the action string behind
     *  it is not the button's name and guessing it got a silent nothing. */
    /** The fireplace's own menu option that lights it, by the word on the
     *  petal. An action with a progress bar, not a recipe and not a brand. */
    public String lightOption = "Light my Fire";

    /** The craft-menu button that makes a firebrand, for a fireplace too cold to
     *  relight itself. */
    public String lightAction = "Light fire";

    /**
     * What that recipe produces, by item name.
     *
     * A guess, and exposed for it. The craft puts the brand in the pack, so
     * something has to name it to find it again — and a wrong name here is
     * silent in the worst way: the brand burns down untouched while the bot
     * reports that nothing was made. The failure prints the pack's contents
     * alongside it so correcting this is one edit.
     */
    public String brandName = "Firebrand";

    /** The fireplace menu option that opens it for cooking, by the word on the
     *  petal. Its neighbour is "Put out", which is why this is not an index. */
    public String fireplaceOption = "Open";

    /** And the option that actually eats the thing in hand. */
    public String eatOption = "Eat";

    /**
     * Energy to keep above, as the meter reads it (0..1).
     *
     * The meter runs 0..1 and the game shows it times ten thousand — 0.7741
     * here is 7741% on screen — so "stay above 8000%" is 0.80, measured rather
     * than assumed. Everything displayed uses the game's scale so the two never
     * have to be converted by hand again.
     */
    public double eatBelow = 0.80;
    /** Eat up to here before going back to work. Full, not merely safe: the
     *  trip to eat costs more than the food does. */
    public double eatUpTo = 0.99;

    /** Stamina to keep above. Below this the bot drinks, fetching water from
     *  the framework's marked Water area if the belt is dry. */
    public double drinkBelow = 0.55;

    /**
     * How hurt is too hurt to keep picking ticks up.
     *
     * Below this the bot stops gathering and waits, because gathering is what
     * is doing the damage and healing only happens on a full stomach. It is not
     * a survival margin — it is the point past which working is costing more
     * health than the trip is worth.
     */
    public double restBelow = 0.20;

    /** And back to work at this much health. */
    public double restUntil = 0.95;

    /** How full the inventory has to get before it is worth a trip. */
    public int keepFreeSlots = 1;

    /**
     * A hole kept clear for firewood, in slots.
     *
     * Filling the pack to the last square looks efficient and is not: the fire
     * goes out eventually, and a block will not fit through a one-square gap,
     * so the bot arrives at the woodpile unable to pick anything up and has no
     * way to make room without abandoning the trip. Cheaper to never let it
     * happen than to recover from it.
     */
    /** A block is two squares WIDE and one tall. isRoom(x, y) takes width
     *  first, so this is (2, 1): (1, 2) asks for a vertical pair, which is a
     *  different hole and one a pack may well not have. */
    public Coord fuelSize = new Coord(2, 1);

    /** And a stick, which is not a block and does not need a block's room. */
    public Coord stickSize = new Coord(1, 1);

    public Anchor thicket, fire, store, wood;

    private int made = 0, stocked = 0;

    public GrubStocker(GameUI gui, Anchor thicket, Anchor fire, Anchor store, Anchor wood) {
        super(gui, "Grub Stocker");
        this.thicket = thicket;
        this.fire = fire;
        this.store = store;
        this.wood = wood;
    }





    @Override
    protected void rig() {
        super.rig();
        progress.limit = STUCK_PASSES;
    }

    // ── The round ────────────────────────────────────────────────────────────

    public void run() {
        trace("run()");
        if (thicket == null || fire == null || store == null) {
            gui.error("Grub Stocker: mark the thicket, the fireplace and the cupboards first.");
            return;
        }
        rig();
        say("starting.", Color.WHITE);
        try {
            while (!stopping() && !Thread.interrupted()) {
                if (fled()) continue;
                // Health first, always. The food is the point of the job and it
                // is also what keeps the job survivable, so eating outranks
                // making, carrying and storing.
                if (eatIfNeeded()) continue;
                if (!drinkIfNeeded(drinkBelow)) break;

                int ticks = count(TICK);
                int food = count(FOOD);
                boolean full = packFull();

                if (food > 0 && (full || ticks < ticksPerGrub)) {
                    if (!deposit()) break;
                    continue;
                }
                if (ticks >= ticksPerGrub && (full || food > 0)) {
                    if (!cook()) break;
                    continue;
                }
                if (!gather()) break;

                // Nothing changed for several passes running.
                //
                // Every step here can answer "not yet, try me again", which is
                // right for waiting on a walk or a craft and wrong when the
                // reason will still be true next time — the fire is out, the
                // pack is too full to carry a block, so it walks to the pile,
                // fails, walks back, and does that until someone notices. A
                // round that changes nothing at all is that, and it is worth
                // saying out loud rather than doing quietly forever.
                if (!progressed()) {
                    say("" + stuckOn() + " — stopping rather than "
                        + "going round again.", Color.RED);
                    break;
                }
            }
        } catch (InterruptedException e) {
            status("Stopped.");
        } catch (Throwable t) {
            gui.error("Grub Stocker: " + t);
            t.printStackTrace();
        }
        say("stopped (" + made + " made, " + stocked + " stored).",
            Color.WHITE);
    }

    /**
     * Did this pass change anything worth continuing for?
     *
     * "Anything" is deliberately broad — a tick gained, a grub made, one put
     * away, a step taken — because the point is only to tell a slow round from
     * a round that cannot finish. A few passes of grace, so a genuine wait for
     * a walk or a craft is never mistaken for a stall.
     */
    private final Progress progress = new Progress();

    private boolean progressed() {
        return progress.saw(count(TICK) + "/" + count(FOOD) + "/" + made + "/"
                            + stocked + "/" + inv.free() + "/" + note);
    }

    private static final int STUCK_PASSES = 5;

    /** The most likely reason a round changed nothing, in words. */
    private String stuckOn() {
        if (!roomForFuel() && "lighting".equals(note))
            return "the fire needs fuel and there is no room in the pack for a block";
        if ("lighting".equals(note))
            return "it cannot get the fire lit";
        if (count(TICK) > 0 && count(FOOD) == 0)
            return "it has ticks it cannot cook";
        if (count(FOOD) > 0)
            return "it has food it cannot put away";
        return "a round went by with nothing to show for it";
    }

    // ── Collecting ───────────────────────────────────────────────────────────

    /**
     * Stand in the thicket and let the ticks come.
     *
     * They attach on their own and land in the equipment slot; all the bot does
     * is move them into the inventory and wait. The client already transfers
     * them when told to, so this asks for that rather than reimplementing it.
     */
    /**
     * Full enough to stop gathering.
     *
     * The reserve has to be held back *before* it is gone, which is not what a
     * "can a block still fit?" test measures. Stopping the moment a block no
     * longer fits leaves exactly the state the reserve exists to prevent — the
     * fuel run then refuses for want of room every single time, and the bot
     * walks to the woodpile and back forever without ever picking anything up.
     * So gathering stops while the hole is still there, with a slot or two over
     * for the kindling.
     */
    private boolean packFull() {
        if (gui.maininv == null) return false;
        if (gui.maininv.getFreeSpace() <= keepFreeSlots) return true;
        // Room for TWO blocks, so there is still room for one afterwards.
        //
        // A reserve counted in slots does not reserve anything: a block needs a
        // 2x1 gap, and three free squares scattered around a pack are not one.
        // Nor is it enough to stop while a single gap remains — the next tick
        // lands in it. Stopping while two would fit means one still fits after
        // whatever arrives next.
        return !roomFor(fuelSize, 2);
    }

    /** Slots kept clear: a block, two sticks, and whatever else was asked for. */
    private int fuelReserve() {
        // Room for one block, and nothing else.
        //
        // This was a block plus two sticks plus slack — seven squares, most of
        // a row left empty every trip for kindling that is not needed at all.
        // Lighting takes a block and a menu option.
        return keepFreeSlots + (fuelSize.x * fuelSize.y);
    }

    /** Is there somewhere a block could go? */
    public boolean roomForFuel() {
        return roomFor(fuelSize, 1);
    }

    /** Is there room for {@code want} items of this shape? */
    private boolean roomFor(Coord size, int want) {
        return inv.roomFor(size, want);
    }

    /** How many items of this shape would fit right now. */
    private int fitCount(Coord size) {
        return inv.fits(size);
    }

    /** Shape and count together, for the panel: a slot total says nothing about
     *  whether a block will go in. */
    public String packRoom() {
        return inv.free() + " free, blocks that fit: " + fitCount(fuelSize);
    }

    private boolean gather() throws InterruptedException {
        trace("gather()");
        // Inside it, not near it.
        //
        // The ticks attach to a character standing in the thicket, so the
        // marked ground is not somewhere to arrive at — it is somewhere to be.
        // This asked at() before, which is forgiving by three tiles: the bot
        // settled outside the mark, waited, collected nothing, and after two
        // minutes announced that the thicket was probably marked on the wrong
        // tile. It was not. Every part of that report was produced by a bot
        // standing three tiles from where it needed to be.
        if (!in(thicket)) {
            status("Stepping into the thicket...");
            if (!standIn(thicket)) {
                say("couldn't get into the thicket — is anything standing on it?",
                    Color.RED);
                return false;
            }
            return true;
        }
        note = "gathering";
        status("Collecting ticks (" + count(TICK) + " so far)...");
        haven.automated.GrubGrubBot.transferTicks = true;
        try {
            long quiet = System.currentTimeMillis();
            int had = count(TICK);
            while (!stopping()) {
                check();
                if (fled()) return true;
                if (eatIfNeeded()) return true;
                if (restIfHurt()) return true;
                if (packFull()) return true;
                // Still standing in it.
                //
                // Nothing here moves the character on purpose, but plenty can
                // move it anyway — being shoved, a knock, a step taken to get
                // clear of something. Waiting is indistinguishable from working
                // in this loop, so a character that has drifted off the mark
                // collects nothing and says nothing about it. Going back round
                // re-enters the thicket rather than waiting outside it.
                if (!in(thicket)) {
                    status("Drifted out of the thicket — stepping back in.");
                    return true;
                }
                int now = count(TICK);
                if (now != had) {
                    had = now;
                    quiet = System.currentTimeMillis();
                    status("Collecting ticks (" + now + " so far)...");
                }
                // Nothing biting for a long while is worth saying — but now
                // that standing inside the mark is guaranteed, the mark being
                // on the wrong TILE is no longer the thing to suspect. What is
                // left is the ground itself.
                if (System.currentTimeMillis() - quiet > 120_000) {
                    say("nothing has bitten in two minutes, and I am standing "
                        + "inside the mark at " + Gobs.hereTile(gui)
                        + " — is that ground actually a thicket?", Color.YELLOW);
                    quiet = System.currentTimeMillis();
                }
                Thread.sleep(400);
            }
        } finally {
            haven.automated.GrubGrubBot.transferTicks = false;
        }
        return true;
    }

    // ── Cooking ──────────────────────────────────────────────────────────────

    private boolean cook() throws InterruptedException {
        trace("cook()");
        if (!at(fire)) {
            status("Carrying ticks to the fire...");
            if (!goTo(fire)) {
                say("couldn't reach the fireplace.", Color.RED);
                return false;
            }
            return true;
        }
        Gob fireplace = fireplaceIn(fire);
        if (fireplace == null) {
            say("no fireplace in the marked spot.", Color.RED);
            return false;
        }
        if (!lit(fireplace) && !light(fireplace)) return true;   // try again next pass

        // Open it. A recipe cannot be crafted at a fireplace that has not been
        // opened, which is a menu choice on the fireplace and not something the
        // craft window does for you.
        if (!pick(fireplace, fireplaceOption)) {
            say("couldn't open the fireplace.", Color.RED);
            return false;
        }

        if (!crafting() || !recipe.equals(gui.makewnd.cap)) {
            status("Opening the " + recipe + " recipe...");
            gui.wdgmsg("act", "craft", recipeName());
            long deadline = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < deadline
                   && (!crafting() || !recipe.equals(gui.makewnd.cap))) {
                check();
                Thread.sleep(150);
            }
        }
        if (!crafting() || gui.makewnd.makeWidget == null
            || !recipe.equals(gui.makewnd.cap)) {
            say("couldn't open the " + recipe + " recipe.", Color.RED);
            return false;
        }
        note = "cooking";
        status("Cooking...");
        int before = count(FOOD);
        // Keep crafting while the recipe can still be filled.
        //
        // One press of Craft All made one grub-grub, so the press is not the
        // whole job. And waiting for the ticks to reach zero cannot be the way
        // to tell it is finished: the recipe eats two at a time, so an odd
        // number always leaves one behind and that wait would never return.
        // What ends the job is the recipe no longer being fillable — or a pass
        // that consumes nothing, which means something else is wrong and going
        // round again will not fix it.
        while (!stopping() && count(TICK) >= ticksPerGrub) {
            check();
            idle();
            final int had = count(TICK);
            gui.makewnd.makeWidget.wdgmsg("make", 1);   // craft all
            if (!until(() -> count(TICK) < had, 10_000)) {
                say("Craft made nothing of " + had + " ticks.",
                    Color.YELLOW);
                break;
            }
            until(() -> gui.prog == null, 120_000);
        }
        int got = count(FOOD) - before;
        if (got > 0) made += got;
        say("cooked " + Math.max(0, got) + " (" + made + " so far).",
            Color.WHITE);
        return true;
    }

    /** The resource-ish name the craft action wants. Exposed because it is the
     *  one string here that cannot be checked without trying it. */
    public String craftAction = "grubgrub";

    private String recipeName() { return craftAction; }

    // ── The fire ─────────────────────────────────────────────────────────────

    /**
     * Is it burning?
     *
     * Read from the object's own state rather than guessed from its overlays: a
     * lit fireplace carries a fire, and an unlit one does not.
     */
    private boolean lit(Gob fireplace) {
        int st = state(fireplace);
        return st >= 0 && (st & litMask) != 0;
    }

    /**
     * How lit a fireplace reads, as the state byte the server sends.
     *
     * Overlay names were the wrong place to look: a fireplace's overlays are the
     * things standing ON it — a spit, a pot — and a burning fire is not among
     * them, so a lit fireplace read as out. The state byte is what actually
     * changes when it is lit, which is why the object inspector shows it.
     *
     * The threshold is a reading, not a derivation, so it is a field: the panel
     * prints the live value beside it and a wrong guess here is one number to
     * correct rather than a rewrite.
     */
    public int litMask = 4;

    /**
     * The bit that says there is fuel in it.
     *
     * One bit, not a threshold. Four states off one fireplace settle it:
     * 2 is 0b0010 empty and cold, 10 is 0b1010 burnt out, 11 is 0b1011 fuelled,
     * 15 is 0b1111 lit. Bit 0 is the only difference between 10 and 11, which is
     * exactly the change made by putting a block in — and a burnt-out fireplace has
     * of course consumed what it had, so it reads no fuel.
     *
     * Comparing the whole byte against an "empty" value got that backwards and
     * called a burnt-out fireplace fuelled, which would skip the block and then try
     * to light nothing.
     */
    public int fuelMask = 1;

    private static int state(Gob g) {
        return Gobs.state(g);
    }

    /**
     * Light it: fuel, then a brand, then a hurried right-click.
     *
     * Three separate things can go wrong and each is reported rather than
     * retried blindly — no fuel at the stockpile, no sticks to strike with, and
     * the brand burning out before it reaches the fireplace. The last is expected
     * and simply repeated; the first two are worth a human knowing about.
     */
    /**
     * Light the fireplace.
     *
     * A block in it and one menu option. No kindling, no firebrand, no race
     * against a burning stick — all of which I built an elaborate machine for
     * before checking what the fireplace itself offers. The block goes in by
     * being used on the fireplace, and "Light my Fire" is an ordinary action with
     * a progress bar, finished when the bar is.
     *
     * State bytes seen on one fireplace: 2 empty and cold, 10 burnt out, 11
     * fuelled, 15 lit. Bit 0 is fuel, bit 2 is the flame, and bit 3 appears to
     * be "has been burning", which is presumably what decides whether it can
     * relight itself — but that last one is inferred, so the menu is asked
     * rather than the byte.
     */
    private boolean light(Gob fireplace) throws InterruptedException {
        trace("light()");
        note = "lighting";
        say("the fire's out (state " + Gobs.state(fireplace) + ") — lighting it.",
            Color.WHITE);
        for (int go = 0; go < LIGHT_TRIES && !stopping(); go++) {
            check();
            idle();

            // Fuel first either way: nothing lights an empty fireplace.
            if (!fuelled(fireplace) && !refuel(fireplace)) return false;
            if (!walkBeside(fireplace)) {
                fail("couldn't get to the fireplace to light it.");
                return false;
            }

            // Ask the fireplace which of the two it needs.
            //
            // A fireplace that is merely burnt out still has heat in it and offers
            // to relight itself — one menu option, an ordinary action with a
            // progress bar, no kindling at all. A cold one does not offer it,
            // and then the only way in is the long way: two sticks, a firebrand,
            // and the brand used on the fireplace before it burns down.
            //
            // Which of those applies is asked of the menu rather than worked out
            // from the state byte, because the byte does not obviously say. 2 is
            // empty and cold, 10 is burnt out, 11 is fuelled, 15 is lit — but
            // whether 11 is warm enough to skip the brand is not something those
            // numbers settle, and the menu answers it directly every time.
            status("Lighting the fire...");
            if (pickIfOffered(fireplace, lightOption)) {
                wait.until(() -> gui.prog != null, 2_000);
                wait.until(() -> gui.prog == null, 60_000);
                if (waitLit(fireplace)) return true;
                status("Didn't catch (state " + Gobs.state(fireplace) + ") — trying again.");
                continue;
            }

            // Cold. The long way.
            status("Stone cold — making a firebrand.");
            if (count("Branch") + count("Stick") < 2 && !fetchSticks()) return false;
            if (!walkBeside(fireplace)) {
                fail("couldn't get back to the fireplace with the kindling.");
                return false;
            }
            if (!craft.show(lightAction, lightCap, recipe)) {
                fail("no \"" + lightAction + "\" recipe. Candidates: "
                     + actionsLike("fire"));
                return false;
            }
            if (lightCap == null) {
                lightCap = gui.makewnd.cap;
                tell("light recipe is \"" + lightCap + "\".");
            }
            craft.press(haven.automated.bot.Craft.ONE);

            // The brand is lit when it arrives and burns down from there, so
            // nothing may happen between it appearing and it being used.
            //
            // Watched in BOTH places it can land, which is the whole of this
            // bug. It only ever watched the cursor — and a craft puts its
            // product in the PACK. So the brand was made, correctly, every
            // time; the loop then stared at an empty cursor for fifteen
            // seconds, reported that no brand had appeared, and went round to
            // make another one while the last was burning down in the
            // inventory. Nothing was wrong with the crafting or with the click
            // that follows it; the bot was looking in the wrong hand.
            boolean got = false;
            long by = System.currentTimeMillis() + 15_000;
            while (System.currentTimeMillis() < by && !got) {
                check();
                if (gui.vhand != null) {                 // straight to the cursor
                    useOn(fireplace);
                    got = true;
                    break;
                }
                if (inv.first(brandName) != null) {
                    // Onto the cursor first: applying an item to something is a
                    // message from the cursor, so a brand sitting in the pack
                    // has nothing to send.
                    if (toHand(brandName)) {
                        // Twice, because the first can still land a beat early
                        // and there is no time to make another brand.
                        got = applyHeldTo(fireplace) || applyHeldTo(fireplace);
                    }
                    break;
                }
                Thread.sleep(5);
            }
            if (!got) {
                // With what is actually carried, so a wrong name is one glance
                // rather than another run.
                warn("pressed Craft but no \"" + brandName + "\" appeared on the "
                     + "cursor or in the pack. Carrying: " + packList());
                continue;
            }
            if (waitLit(fireplace)) return true;
            status("The brand went out — trying again.");
        }
        fail("couldn't get the fire lit.");
        return false;
    }

    private boolean pickIfOffered(Gob g, String option) throws InterruptedException {
        trace("pickIfOffered()");
        return act.pickIfOffered(g, option);
    }

    /** Everything in the pack, for a message about something not being in it. */
    private String packList() {
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        try {
            for (WItem w : gui.maininv.getAllItems()) {
                String n = haven.automated.bot.Inv.nameOf(w);
                if (n != null) names.add(n);
            }
        } catch (RuntimeException e) {
            return "(unreadable)";
        }
        return names.isEmpty() ? "nothing" : String.join(", ", names);
    }

    /**
     * Get a named item onto the cursor, and know the SERVER agrees it is there.
     *
     * {@code gui.vhand != null} is the client having made the widget, and it
     * becomes true a moment before the server has finished the transfer. An
     * itemact sent inside that moment is delivered with a cursor the server
     * still considers empty — so it is read as a bare right-click, and on a
     * fireplace a bare right-click opens it. The brand then burns down in hand
     * while the bot waits for a fire that was never lit.
     *
     * Nothing about that failure looks like a timing problem: the click was
     * sent, the fireplace responded, and the response was a perfectly ordinary
     * menu. It is the same message being correct and arriving one beat early.
     *
     * So both halves are waited on — the thing is on the cursor AND it has left
     * the pack. The second is the server's own acknowledgement, and it is the
     * one that was missing. Still a condition, never a sleep.
     */
    private boolean toHand(String name) throws InterruptedException {
        WItem it = inv.first(name);
        if (it == null) return false;
        int had = count(name);
        it.item.wdgmsg("take", Coord.z);
        return until(() -> {
            WItem h = gui.vhand;
            if (h == null) return false;
            String n = haven.automated.bot.Inv.nameOf(h);
            return n != null && n.contains(name) && count(name) < had;
        }, 3_000);
    }

    /**
     * Apply whatever is in hand to a gob, and notice if it did not take.
     *
     * A flower menu coming up is the tell: an itemact that the server accepted
     * as an itemact does not raise one. If it does, the click was read as an
     * empty hand after all — so the menu is closed rather than left hanging for
     * the next interaction to trip over, and the caller gets to try again while
     * the brand is still burning.
     */
    private boolean applyHeldTo(Gob g) throws InterruptedException {
        if (gui.vhand == null) return false;
        useOn(g);
        if (wait.until(() -> act.menu() != null, 600)) {
            act.clearMenu();
            status("That opened the fireplace instead — the brand wasn't in hand yet.");
            return false;
        }
        return true;
    }

    private static final int LIGHT_TRIES = 6;

    /** Does the fireplace have fuel in it? See {@link #fuelMask}. */
    private boolean fuelled(Gob fireplace) {
        return Gobs.stateBit(fireplace, fuelMask);
    }

    private boolean refuel(Gob fireplace) throws InterruptedException {
        trace("refuel()");
        if (count("Block") < 1 && !fetchWood()) return false;
        List<WItem> blocks = gui.maininv.getItemsPartial("Block");
        if (blocks.isEmpty()) return false;
        // Same trip home as the kindling: fetching the block walked to the
        // woodpile, and the fireplace is not there.
        if (!walkBeside(fireplace)) {
            say("couldn't get back to the fireplace with the block.",
                Color.RED);
            return false;
        }
        status("Putting a block in the fireplace...");
        // The same race as the brand, and the same fix: a block applied a beat
        // early opens the fireplace instead of going into it.
        if (!toHand("Block")) {
            say("the block never reached the cursor.", Color.YELLOW);
            return false;
        }
        if (!applyHeldTo(fireplace) && !applyHeldTo(fireplace)) return false;
        return until(() -> fuelled(fireplace) || gui.vhand == null);
    }

    private boolean fetchWood() throws InterruptedException {
        trace("fetchWood()");
        if (wood == null) {
            say("no woodpile marked, and the fire needs fuel.", Color.RED);
            return false;
        }
        return take(WBLOCK, "Block", 1, "a block", fuelSize);
    }

    private boolean fetchSticks() throws InterruptedException {
        trace("fetchSticks()");
        if (wood == null) {
            say("no woodpile marked, and the fire needs kindling.",
                Color.RED);
            return false;
        }
        // Two are needed at once, and one trip may not bring both.
        //
        // The retry existed but never ran: take() reports whether it got the
        // whole amount, and a pass that brought one of two counted as a failure
        // and abandoned the errand with a single stick. A short pass is a
        // reason to go round again; only a pass that brings nothing is a stop.
        for (int go = 0; go < 4 && !stopping(); go++) {
            int have = count("Branch") + count("Stick");
            if (have >= 2) return true;
            take(BRANCH, "Branch", 2 - have, "kindling", stickSize);
            if (count("Branch") + count("Stick") <= have) break;
        }
        int have = count("Branch") + count("Stick");
        if (have < 2)
            say("only got " + have + " kindling, need 2.", Color.YELLOW);
        return have >= 2;
    }

    /**
     * Walk up to a stockpile and pull items out of it.
     *
     * Two things were wrong with doing this by hand. The walk went to the
     * middle of the marked ground and then right-clicked the pile from wherever
     * that happened to be — a click at range, straight through whatever stood
     * between, with none of the routing the framework exists to provide. And
     * the click alone takes nothing: it opens the pile, and what actually moves
     * an item is the window's Take button, which counts down from the number in
     * its box. So this routes to the pile like any other target, then asks the
     * box to transfer, which is the same call the button makes.
     */
    private boolean take(String pileRes, String itemName, int want, String what,
                         Coord size) throws InterruptedException {
        trace("take(" + want + " x " + itemName + " from " + shortName(pileRes) + ")");
        if (want <= 0) return true;
        if (!at(wood) && !goTo(wood)) {
            say("couldn't reach the woodpile.", Color.RED);
            return false;
        }
        final Gob pile = gobIn(wood, pileRes);
        if (pile == null) {
            say("no " + shortName(pileRes) + " in the marked woodpile.",
                Color.RED);
            return false;
        }
        // Room for the thing being fetched, not for the largest thing this bot
        // ever fetches. A branch is one square; refusing to go and get one
        // because a block would not fit is how the fuel run came back
        // empty-handed from a pack with space in it.
        //
        // And as many as fit rather than all or nothing: two sticks in two
        // trips still lights a fire, whereas refusing both because only one
        // will fit lights nothing at all.
        // Something that stacks needs no slot of its own if one is already
        // carried — it merges into what is there. Requiring a free square
        // regardless is how a pack with kindling in it refused to pick up more.
        int fits = stacksHere(itemName) ? want : fitCount(size);
        if (fits <= 0) {
            say("no room in the pack for " + what + " ("
                + gui.maininv.getFreeSpace() + " free, one needs "
                + size.x + "x" + size.y + ").", Color.YELLOW);
            return false;
        }
        if (fits < want) want = fits;

        // Right up to it, not "near enough".
        //
        // Two tiles of tolerance meant the walk to the marked ground usually
        // satisfied the approach on its own, so nothing walked to the pile and
        // the click was a reach across whatever stood in between. The chopper
        // arrives beside a log at 1.2 tiles for exactly this reason: the walker
        // is what finds a spot with clearance, and it only gets to do that if
        // it is actually asked to move.
        status("Walking to the " + shortName(pileRes) + "...");
        if (!walkBeside(pile)) {
            say("couldn't get to the " + shortName(pileRes) + ".",
                Color.RED);
            return false;
        }

        // Whichever box the click puts on screen — identified by being new,
        // not by its name.
        //
        // A pile of blocks is named for the item it holds, not for the pile, so
        // matching the two by their resource names is a guess about a naming
        // convention. Which window opened when we clicked is not a guess.
        // Clicking a pile that is already open closes it again.
        //
        // That is what turned a second trip into a dead end: the first take
        // opened the window, the retry clicked the same pile, the window shut,
        // and there was nothing left to take from. So the window we opened is
        // remembered and reused for as long as it stays on screen.
        // A remembered window has to still be a window that exists.
        //
        // Checking only that it has a parent kept a box that had been closed and
        // detached in a way that left the reference looking live — so the pile
        // was never clicked, the take was made against a dead widget, and the
        // bot walked back to the fire with nothing, forever. The live set is the
        // authority on what is open.
        ISBox box = piles.get(pileRes);
        if (box != null && (box.parent == null || !boxes.boxes().contains(box))) {
            piles.remove(pileRes);
            box = null;
        }
        if (box == null) {
            java.util.Set<ISBox> before =
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            before.addAll(gui.ui.root.children(ISBox.class));
            status("Opening the " + shortName(pileRes) + "...");
            rightClick(pile);
            long opened = System.currentTimeMillis() + 5000;
            while (System.currentTimeMillis() < opened && box == null) {
                check();
                for (ISBox b : gui.ui.root.children(ISBox.class)) {
                    if (!before.contains(b)) { box = b; break; }
                }
                if (box == null) Thread.sleep(150);
            }
            if (box == null) {
                java.util.Set<ISBox> open = gui.ui.root.children(ISBox.class);
                if (open.size() == 1) box = open.iterator().next();
            }
            if (box != null) piles.put(pileRes, box);
        }
        if (box == null) {
            say("the " + shortName(pileRes) + " didn't open.", Color.RED);
            return false;
        }
        say("" + shortName(pileRes) + " holds " + box.count() + "/"
            + box.capacity() + " of " + shortName(box.stackName()) + ".", Color.WHITE);
        if (box.count() < want) {
            if (box.count() <= 0) {
                say("the " + shortName(pileRes) + " is empty.", Color.RED);
                return false;
            }
            want = box.count();
        }

        // One at a time, and wait for each to arrive.
        //
        // Asking for two sends two messages back to back and then checks the
        // total once, which cannot tell "the second is still in flight" from
        // "the second never happened" — so one branch came back and the trip
        // was reported as done. Each item is now its own request and its own
        // confirmation, and the first one that does not arrive ends the run
        // rather than being averaged away.
        int start = count(itemName);
        status("Taking " + want + " x " + itemName + "...");
        for (int i = 0; i < want && !stopping(); i++) {
            int had = count(itemName);
            box.transfer(-1, 1);                    // -1 is out of the pile
            long by = System.currentTimeMillis() + 3000;
            while (System.currentTimeMillis() < by && count(itemName) <= had) {
                check();
                Thread.sleep(100);
            }
            if (count(itemName) <= had) {
                say("the " + shortName(pileRes) + " gave up only "
                    + (count(itemName) - start) + " of " + want + " "
                    + itemName + ".", Color.YELLOW);
                break;
            }
        }
        int got = count(itemName) - start;
        if (got <= 0) {
            say("took nothing from the " + shortName(pileRes) + ".",
                Color.RED);
            return false;
        }
        say("took " + got + " " + itemName + ".", Color.WHITE);
        return got >= want;
    }

    /**
     * Walk to somewhere you can reach a thing from, rather than at the thing.
     *
     * A log can be walked to because its middle is ground you may stand on. A
     * cupboard's middle is inside the cupboard: there is no route to it and
     * there never was, so asking the walker for one gets "no way through here"
     * every time, correctly. What is wanted is a spot beside it — outside its
     * box, far enough out for the character's own width — and those are ordinary
     * reachable points. The ring is tried nearest first, and the walker still
     * does all the judging about which are actually reachable; this only stops
     * asking it for the one point that cannot be.
     */



    /** Stockpile windows this bot opened, so they are not clicked shut again. */
    private final java.util.Map<String, ISBox> piles = new java.util.HashMap<>();

    private static String shortName(String res) {
        return Gobs.shortName(res);
    }

    // ── Storing ──────────────────────────────────────────────────────────────

    private boolean deposit() throws InterruptedException {
        trace("deposit()");
        // Objects arrive after the ground does.
        //
        // Stepping through a door puts the character in the house before the
        // house's contents have been sent, so a look taken straight afterwards
        // finds nothing and concludes there is nothing there.
        until(() -> !cupboards().isEmpty(), 3000);

        List<Gob> cups = cupboards();
        if (cups.isEmpty() && !at(store)) {
            // Only for getting to the right level.
            //
            // This leg aims at the middle of the marked rectangle and is the
            // one that reports "no way through here". Its result is ignored on
            // purpose: what matters is what can be seen once it stops.
            status("Taking the food to the cupboards...");
            goTo(store);
            until(() -> !cupboards().isEmpty(), 3000);
            cups = cupboards();
        }
        if (cups.isEmpty()) {
            // Everything needed to tell a bad mark from a bad resolution,
            // without touching anything that was not marked.
            List<Gob> seen = storesInView();
            fail("no containers inside the mark " + mark(store) + " — "
                 + haven.automated.bot.Containers.describe(seen)
                 + " in the room at " + Gobs.tilesOf(seen, 8)
                 + ", standing at " + Gobs.hereTile(gui) + " g" + playerGrid()
                 + ". Re-mark them, or the mark is resolving to the wrong ground.");
            return false;
        }

        // Nearest first, so the shortest walk is the one that usually works.
        final Coord2d from = here();
        if (from != null) cups.sort((a, b) -> Double.compare(a.rc.dist(from), b.rc.dist(from)));

        int unreachable = 0;
        for (Gob cup : cups) {
            check();
            if (count(FOOD) == 0) return true;
            note = "storing";

            // Up to this one, by the walker, with its own clearance — not a
            // click across the room.
            status("Walking to a cupboard...");
            if (!walkBeside(cup)) {
                unreachable++;
                status("Couldn't get to that cupboard — trying the next.");
                continue;
            }

            status("Filling a cupboard...");
            // Wait for the cupboard's window, not for a length of time.
            int open = openCupboards();
            rightClick(cup);
            if (!until(() -> openCupboards() > open)) {
                say("that cupboard didn't open.", Color.YELLOW);
                continue;
            }
            int before = count(FOOD);
            for (WItem w : gui.maininv.getItemsPartial(FOOD)) {
                check();
                int had = count(FOOD);
                w.item.wdgmsg("transfer", Coord.z);
                // Each item confirmed on its way in; a full cupboard stops the
                // run here rather than being read as a successful transfer.
                if (!until(() -> count(FOOD) < had, 2000)) break;
            }
            int moved = before - count(FOOD);
            stocked += Math.max(0, moved);
            lastStore = (moved == 0) ? "full, took nothing"
                                     : ("took " + moved + ", " + count(FOOD) + " left on me");
            if (moved == 0) status("That cupboard is full — trying another.");
        }
        if (count(FOOD) > 0) {
            say("" + count(FOOD) + " still on me — "
                + (unreachable == cups.size()
                   ? "couldn't get to any of the " + cups.size() + " cupboards."
                   : "cupboards are full (" + unreachable + " of " + cups.size()
                     + " unreachable)."), Color.YELLOW);
            return false;
        }
        return true;
    }

    // ── Staying alive ────────────────────────────────────────────────────────

    /**
     * Eat if energy has fallen, and say what the numbers were.
     *
     * The threshold is the one figure in this job that cannot be derived — it
     * belongs to a readout, and readouts disagree about scale. So the values are
     * reported whenever a decision is made on them, which turns setting it
     * correctly into reading one line rather than guessing.
     */
    /**
     * Stop gathering while badly hurt, and wait it out on a full stomach.
     *
     * The bites are what does the damage, so carrying on is the one thing that
     * stops it healing. Nothing else has to happen here — health comes back on
     * its own given energy — so this eats to keep the stomach full and does
     * nothing else until there is enough health to go back to work.
     */
    private boolean restIfHurt() throws InterruptedException {
        trace("restIfHurt()");
        double hp = health();
        if (hp < 0 || hp >= restBelow) return false;

        note = "resting";
        say(String.format("health %.0f%% — leaving the thicket to heal.", hp * 100),
            Color.YELLOW);

        // Get out of the thicket, and keep pulling ticks off on the way.
        //
        // Both halves of this were wrong before. Stopping the transfer left the
        // ticks that were already attached still attached — the transfer is what
        // takes them OFF — and standing in the thicket while doing it kept
        // adding more. So the "rest" did nothing but hold the character still
        // while it was eaten, which is worse than not resting at all.
        //
        // The transfer stays on for the whole rest: anything that latches on
        // during the walk out still gets removed.
        haven.automated.GrubGrubBot.transferTicks = true;
        // Somewhere safe, not merely somewhere else.
        //
        // The cupboards are indoors, well away from the thicket, and already
        // marked — so there is a known-reachable, known-safe place to sit out a
        // heal without inventing one. Walking a fixed distance "away" from the
        // thicket only guarantees a different patch of wilderness.
        if (store != null && goTo(store)) {
            status("Resting by the cupboards.");
        } else {
            warn("couldn't get to the cupboards — resting away from the thicket.");
            Coord2d me = here();
            Coord2d from = (thicket == null) ? null : thicket.centre(gui);
            if (me != null && from != null) {
                Coord2d away = me.sub(from);
                double base = (away.abs() < 1e-6) ? 0 : Math.atan2(away.y, away.x);
                double far = restAwayTiles * MCache.tilesz.x;
                for (int i = 0; i < 7 && !stopping(); i++) {
                    check();
                    double ang = base + (((i + 1) / 2) * (Math.PI / 5)
                                         * (((i % 2) == 0) ? 1 : -1));
                    final Coord2d to = from.add(Coord2d.sc(ang, far));
                    if (walkTo(() -> to, 3)) break;
                }
            }
        }

        while (!stopping()) {
            check();
            if (fled()) return true;
            double now = health();
            if (now < 0 || now >= restUntil) break;
            status(String.format("Resting — health %.0f%%, energy %.0f%%, ticks %d.",
                                 now * 100, meter("nrj") * 10000, count(TICK)));
            // Healing runs on energy, so the only useful thing to do while
            // waiting is keep it topped up.
            if (meter("nrj") < eatUpTo) eatIfNeeded();
            Thread.sleep(2000);
        }
        if (!stopping())
            say(String.format("health back to %.0f%% — carrying on.", health() * 100),
                Color.WHITE);
        return true;
    }

    /** How far out of the thicket to go before waiting to heal. */
    public double restAwayTiles = 12;

    private boolean eatIfNeeded() throws InterruptedException {
        trace("eatIfNeeded()");
        double nrj = meter("nrj"), hp = health();
        // While resting the bar is "full", not "safe": healing spends energy,
        // and the wait is only as long as the stomach lasts.
        double want = "resting".equals(note) ? eatUpTo : eatBelow;
        if (nrj >= want) return false;
        List<WItem> food = gui.maininv.getItemsPartial(FOOD);
        if (food.isEmpty()) {
            say(String.format("energy %.0f%%, health %.0f%% — and "
                              + "nothing to eat yet.", nrj * 10000, hp * 100),
                Color.YELLOW);
            return false;
        }
        say(String.format("energy %.0f%%, health %.0f%% — eating.",
                          nrj * 10000, hp * 100), Color.WHITE);
        // Up to full, not up to the line.
        //
        // Stopping the moment it is safe again means eating one, working a
        // minute, and eating again — and each of those interruptions costs more
        // than the food does. Fill up while the food is in hand.
        for (int bite = 0; bite < 20 && !stopping(); bite++) {
            check();
            List<WItem> have = gui.maininv.getItemsPartial(FOOD);
            if (have.isEmpty()) break;
            if (meter("nrj") >= eatUpTo) break;
            double was = meter("nrj");
            have.get(0).item.wdgmsg("iact", Coord.z, 0);
            if (!chooseFrom(eatOption, FOOD)) break;
            until(() -> meter("nrj") > was);
        }
        say(String.format("energy now %.0f%%.", meter("nrj") * 10000),
            Color.WHITE);
        return true;
    }

    private double meter(String name) {
        return vitals.meter(name);
    }

    /** Back off from anything dangerous; the job is standing still, so this is
     *  the whole of its self-preservation. */
    private boolean fled() throws InterruptedException {
        trace("fled()");
        return safe.fleeIfNeeded();
    }

    // ── Odds and ends ────────────────────────────────────────────────────────

    /**
     * How many of a thing are carried — items, not slots.
     *
     * Counting widgets is only right while nothing stacks. Two branches sitting
     * in one stack are one widget, so a pack holding plenty of kindling read as
     * holding one stick, and the bot went back for another forever. Every
     * stackable item carries its own number and that is what gets counted.
     */
    private int count(String name) {
        return inv.count(name);
    }

    /** The number on a stack, or 1 for a thing that does not stack. */
    private static int amount(WItem w) {
        return Inv.amount(w);
    }

    /**
     * Is any of this already carried, so more of it may merge in?
     *
     * Deliberately "any", not "a stack of more than one": a lone branch has no
     * number on it yet and is exactly the case that has to work — a pack with
     * one branch and no free square must still be able to take a second. This
     * only ever lets the attempt proceed; whether the item actually arrives is
     * confirmed one at a time afterwards, so being wrong here costs a click and
     * says so, rather than refusing a trip that would have worked.
     */
    private boolean stacksHere(String name) {
        return inv.stacksHere(name);
    }





    /** The nearest thing of this kind standing on the marked ground. */
    private Gob gobIn(Anchor a, String prefix) {
        return Gobs.nearest(here(), gobsNear(a, prefix, Gobs.FIND_MARGIN));
    }

    /**
     * Things of a kind on or beside the marked ground.
     *
     * Counting and finding are different questions and want different answers.
     * A count has to be exact — a skirt around the mark pulled in the cupboards
     * standing next to it and reported five where there were three. Finding
     * something to walk to does not: an object whose centre sits a tile outside
     * the rectangle is still the object that was marked, and refusing to see it
     * leaves the bot standing next to a cupboard insisting there are none.
     */
    private List<Gob> gobsNear(Anchor a, String prefix, int margin) {
        return Gobs.within(gui, a, prefix, margin);
    }

    /** How far outside a mark an object may stand and still be its object. */
    private static final int FIND_MARGIN = 2;

    private List<Gob> gobsIn(Anchor a, String prefix) {
        return Gobs.in(gui, a, prefix);
    }

    /**
     * Fire a menu action by the name shown on its button.
     *
     * The wire name of an action and the name a player reads are different
     * things, and only one of them can be checked against what is on screen.
     * So the menu is searched for the button, and the action it carries is sent
     * — which is exactly what clicking it does, without touching the mouse.
     */
    private boolean menuAct(String name) {
        trace("menuAct()");
        return act.menuAct(name);
    }

    /** Menu actions whose names mention a word, so a wrong guess is one look. */
    public String actionsLike(String word) {
        return act.actionsLike(word);
    }

    /** Did the fireplace catch? Reported by its own state, not by hope. */
    private boolean waitLit(Gob fireplace) throws InterruptedException {
        long by = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < by) {
            check();
            if (lit(fireplace)) {
                say("fire lit.", Color.WHITE);
                return true;
            }
            Thread.sleep(100);
        }
        return false;
    }

    /**
     * Wait until something is true.
     *
     * Every fixed pause in this file was a guess at how long the server would
     * take, and a guess that is too short fails silently while one that is too
     * long wastes the only part of a fire-lighting that matters. There is
     * always a state that says whether the thing happened; this waits on that
     * and returns whether it did, so a caller cannot mistake "I slept" for "it
     * worked".
     */
    private boolean until(java.util.function.BooleanSupplier cond)
            throws InterruptedException {
        return wait.until(cond);
    }

    private boolean until(java.util.function.BooleanSupplier cond, int within)
            throws InterruptedException {
        return wait.until(cond, within);
    }

    /** Wait for any action in progress to finish. */
    private void idle() throws InterruptedException {
        wait.idle(gui);
    }

    /** The caption the light-fire recipe actually opens under, once seen. */
    private String lightCap = null;

    /**
     * Is the light-fire recipe on screen?
     *
     * Identified as "a visible craft window that is not the food one", because
     * its caption is not knowable in advance and the only window this bot ever
     * competes with is its own. The caption is remembered the first time it is
     * seen and reported, so it stops being a guess after one run.
     */
    private boolean lightRecipeOpen() {
        if (!crafting()) return false;
        String cap = gui.makewnd.cap;
        if (lightCap != null) return lightCap.equalsIgnoreCase(cap);
        return !recipe.equalsIgnoreCase(cap);
    }

    /**
     * Use whatever is on the cursor on a gob.
     *
     * Not the same message as clicking it. A plain "click" is what an empty
     * hand sends, and the server treats it as one — so right-clicking the
     * fireplace while holding a lit brand poked the fireplace and did nothing with
     * the brand, which then burned out. Applying a held item is "itemact",
     * which is what the map sends when a held item is interacted with.
     */
    private void useOn(Gob g) {
        trace("useOn()");
        act.useOn(g);
    }

    /**
     * Right-click a thing and take an option from the flower menu it raises.
     *
     * A fireplace has to be opened before anything can be cooked at it, and
     * opening it is a menu choice — the click alone only asks the question. The
     * options are logged the first time they are seen, so which one this should
     * be is a reading rather than a guess.
     */
    private boolean pick(Gob g, String option) throws InterruptedException {
        trace("pick()");
        return act.pick(g, option);
    }

    /**
     * Take a named option from whatever flower menu has just been raised.
     *
     * Shared, because raising the menu and answering it are two separate steps
     * and every caller that forgot the second one looked like it had worked:
     * the fireplace opened a menu nobody answered, and so did eating. If a menu
     * goes up, something has to choose from it.
     */
    private boolean chooseFrom(String option, String what) throws InterruptedException {
        trace("chooseFrom()");
        return act.chooseFrom(option, what);
    }

    private FlowerMenu flowerMenu() {
        return act.menu();
    }

    private void rightClick(Gob g) {
        trace("rightClick()");
        act.rightClick(g);
    }

    // ── What it can see, for the panel ───────────────────────────────────────
    //
    // Everything below is read on demand rather than remembered, so the panel
    // is a window onto the world and not onto the bot's opinion of it. The two
    // differing is the interesting case, and a panel fed from the bot's own
    // beliefs could never show it.

    /** Set as work happens, so the panel can say what the bot last did. */
    public volatile String note = "idle";
    /** What the last cupboard did with what it was offered. */
    public volatile String lastStore = "—";

    public String vitals() {
        double nrj = meter("nrj"), st = meter("stam");
        double d = (steer == null) ? -1 : steer.dangerTiles();
        // Energy on the game's own scale, so the number here and the number on
        // screen are the same number.
        //
        // The hp meter is HARD health, which is why it read 100% beside a bar
        // saying 168/286: soft and max health are not in the meter at all, they
        // arrive as the meter's tooltip and the client already parses them out.
        // For this bot they are the whole point — tick wounds eat max health —
        // so both are shown and the meter is labelled for what it is.
        // The health tooltip, verbatim.
        //
        // I labelled the meter "hhp" and that was a guess dressed as a fact.
        // The server sends all three health figures in one string and the
        // client's parse throws the middle one away, so the panel now prints
        // the string it arrived as, alongside the meter, and neither has to be
        // interpreted by me to be useful.
        double[] h = hp3();
        String hps = (h == null) ? "?"
            : String.format("%.0f/%.0f %.0f%%%s", h[0], h[2], health() * 100,
                            (health() < restBelow) ? " RESTING" : "");
        return String.format("energy %.0f%% (eat<%.0f%%)  hp %s (rest<%.0f%%)  stam %.0f%%  danger %s",
                             nrj * 10000, eatBelow * 10000, hps, restBelow * 100,
                             st * 100,
                             (d < 0) ? "?" : (d > 900 ? "none" : String.format("%.0ft", d)));
    }

    /**
     * Health as a fraction of maximum: how much is gone, whatever took it.
     *
     * The tooltip carries three figures — 154/270/286 is current, hard, and
     * maximum. The meter is the middle over the last, so it read 95% while
     * barely half the health was actually there, because it answers "how much
     * has been wounded away" and not "how hurt am I". Wounds and ordinary
     * damage heal the same way and are waited out the same way, so the only
     * figure this bot needs is the first over the last.
     *
     * @return 0..1, or -1 before the tooltip has arrived.
     */
    public double health() {
        return vitals.health();
    }

    /** Max health, or -1 if the tooltip has not arrived yet. */
    public double maxHealth() {
        return vitals.maxHealth();
    }

    /** Current, hard and maximum health, or null if not yet known. */
    private static double[] hp3() {
        return Vitals.hp();
    }

    /** What is in the marked woodpile ground, by kind. */
    public String piles() {
        // How many piles are marked, and what is in whichever are open.
        //
        // A stockpile's contents are not on the gob — the state byte tells you
        // roughly how tall it looks and nothing more. The real number arrives
        // when it is opened, in the box the window is built around, which is
        // also where the game gets the figure it draws.
        StringBuilder b = new StringBuilder("piles: ");
        b.append("wblock x").append(gobsIn(wood, WBLOCK).size());
        b.append("  branch x").append(gobsIn(wood, BRANCH).size());
        b.append("   open:");
        boolean any = false;
        for (ISBox box : gui.ui.root.children(ISBox.class)) {
            String n = box.stackName();
            n = (n == null) ? "?" : n.substring(n.lastIndexOf('/') + 1);
            b.append(' ').append(n).append(' ')
             .append(box.count()).append('/').append(box.capacity());
            any = true;
        }
        if (!any) b.append(" none");
        return b.toString();
    }

    /** What an open stockpile of this kind holds, or -1 if none is open. */
    public int pileCount(String what) {
        for (ISBox box : gui.ui.root.children(ISBox.class)) {
            String n = box.stackName();
            if (n != null && n.contains(what)) return box.count();
        }
        return -1;
    }

    /**
     * The state bytes of a set of objects, verbatim.
     *
     * A stockpile's height is its contents and the server sends that as state,
     * so this is almost certainly the count — but "almost certainly" is how the
     * last several days went. Printed raw, it takes one glance at a pile you can
     * count by eye to know what the number means, and nothing has to be assumed
     * in the meantime.
     */
    private static String counts(List<Gob> gs) {
        if (gs.isEmpty()) return "";
        StringBuilder b = new StringBuilder(" [");
        for (int i = 0; i < gs.size() && i < 6; i++) {
            if (i > 0) b.append(',');
            b.append(state(gs.get(i)));
        }
        return b.append(']').toString();
    }

    private static final String WBLOCK = "gfx/terobjs/stockpile-wblock";
    private static final String BRANCH = "gfx/terobjs/stockpile-branch";

    public String bag() {
        int free;
        try {
            free = gui.maininv.getFreeSpace();
        } catch (RuntimeException e) {
            free = -1;
        }
        return String.format("free %d  ticks %d  %s %d  blocks %d  sticks %d",
                             free, count(TICK), FOOD, count(FOOD), count("Block"),
                             count("Branch") + count("Stick"));
    }

    public String fireplace() {
        Gob h = (fire == null) ? null : gobIn(fire, FIREPLACE);
        if (h == null) return "fireplace: none in the marked area";
        Coord2d me = here();
        double d = (me == null) ? -1 : h.rc.dist(me) / MCache.tilesz.x;
        int st = state(h);
        return String.format("fireplace: state %d %s -> %s, fuel %s, %.0ft away  light[%s]  ols[%s]",
                             st, bits(st), lit(h) ? "LIT" : "out",
                             fuelled(h) ? "yes" : "no", d, actionsLike("fire"), ols(h));
    }

    private static final String FIREPLACE = Gobs.POW;

    /**
     * The fireplace in the marked ground — and never the hearth fire.
     *
     * They are the same resource, so "find a pow in the mark" finds whichever
     * is standing there, and in most people's house the hearth is standing
     * there too. Every report of this bot poking the hearth fire, trying to
     * light it and waiting for it to cook is that search returning the wrong
     * one of two identical-looking objects.
     *
     * Ownership separates them; see {@link Gobs#isHearth}. If the mark contains
     * nothing but the hearth, that is said plainly rather than worked around,
     * because the answer is to mark the fireplace and no amount of trying
     * harder will produce one.
     */
    private Gob fireplaceIn(Anchor a) {
        Gob hearthSeen = null;
        for (Gob g : Gobs.in(gui, a, Gobs.POW)) {
            if (Gobs.isFireplace(g)) return g;
            hearthSeen = g;
        }
        if (hearthSeen != null) {
            say("the only fire in the marked spot is your HEARTH fire ("
                + Gobs.powLine(hearthSeen) + ") — mark the fireplace instead; "
                + "cooking on a hearth is not what this does.", Color.YELLOW);
        }
        return null;
    }

    /** The state byte spelled out, because that is how it reads: the three
     *  samples that pinned the flame down differed by single bits, and the next
     *  surprise will too. */
    private static String bits(int v) {
        return Gobs.bits(v);
    }

    /** Overlay names as the object inspector shows them, since what a fireplace
     *  wears turned out to be a poor guide and is still worth seeing. */
    private static String ols(Gob g) {
        return Gobs.overlays(g);
    }

    public String shelves() {
        // Counted where it can actually be counted.
        //
        // Nothing outside a cupboard says how full it is, and its state byte
        // says nothing either — a shelf of them came back 14 and 6 with no
        // relation to contents. What is open, though, is a plain inventory with
        // a known grid size, so free space is a subtraction.
        int wnds = 0, free = 0, slots = 0;
        for (Inventory inv : gui.ui.root.children(Inventory.class)) {
            Window w = inv.getparent(Window.class);
            if (w == null || w.cap == null || !w.cap.startsWith("Cupboard")) continue;
            wnds++;
            free += inv.getFreeSpace();
            slots += inv.isz.x * inv.isz.y;
        }
        List<Gob> mine = cupboards();
        int seen = storesInView().size();
        return "containers: " + haven.automated.bot.Containers.describe(mine)
            + " in area " + at(mine) + ", "
            + seen + " in view, "
            + wnds + " open" + (wnds == 0 ? "" : " — " + free + "/" + slots + " free")
            + "   last: " + lastStore;
    }

    /** The tiles a set of objects stand on, so a wrong count is a wrong list. */
    private static String at(List<Gob> gs) {
        if (gs.isEmpty()) return "";
        StringBuilder b = new StringBuilder("[");
        for (int i = 0; i < gs.size() && i < 8; i++) {
            Coord t = gs.get(i).rc.floor(MCache.tilesz);
            if (i > 0) b.append(' ');
            b.append(t.x).append(',').append(t.y);
        }
        return b.append(']').toString();
    }

    /** How many cupboard windows are on screen. */
    /**
     * Open container windows in the world.
     *
     * By ownership rather than by caption. Watching for a title beginning
     * "Cupboard" opens a crate perfectly well and then reports that it did not
     * open, because it is waiting for the wrong word.
     */
    private int openCupboards() {
        return boxes.openStoreCount();
    }

    /**
     * The cupboards this bot may use: the marked ones, and only ever those.
     *
     * There was briefly a fallback here that used any cupboard in the room when
     * the mark turned up empty. That is not a fallback, it is the bot deciding
     * for itself what it is allowed to open — and the containers it would have
     * reached for belong to somebody, possibly not the person running it. A
     * mark is permission. When permission cannot be resolved the answer is to
     * stop and say so, never to widen the permission until something matches.
     *
     * If this comes back empty while cupboards are plainly in front of you, the
     * mark is resolving to the wrong ground and that is the bug to fix. The
     * failure message carries what is needed to tell which.
     */
    private List<Gob> cupboards() {
        // Exactly the marked ones. No skirt.
        //
        // The forgiving margin is right for finding a thing to walk to and wrong
        // here, because this is a permission question: a cupboard a tile outside
        // the rectangle is a cupboard that was not marked, and opening it is the
        // bot deciding for itself what it may put its hands in. It also fails
        // silently in the direction that matters — the neighbour gets filled and
        // nobody notices until something is missing.
        return haven.automated.bot.Containers.storesIn(gui, store);
    }

    /** Free slots across every open container, whatever kind it is. */
    public int shelfSpace() {
        return boxes.storeSpace();
    }

    /**
     * Every container in view, marked or not.
     *
     * Only ever for saying what is actually in the room when the marked set
     * comes back empty — which tells a bad mark from a mark resolving to the
     * wrong ground. Never for deciding what to open: that is cupboards(), and
     * it is exact, because a mark is permission.
     */
    private List<Gob> storesInView() {
        List<Gob> out = new ArrayList<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            if (haven.automated.bot.Containers.isStore(resName(g))) out.add(g);
        }
        return out;
    }

    private String resName(Gob g) {
        return Gobs.name(g);
    }



    public String craft() {
        // Closing the craft window does not destroy it.
        //
        // It is made once at login and shown and hidden thereafter, so its
        // caption still names the last recipe long after you have shut it. The
        // caption answers "which recipe", never "is it open" — that is what
        // being visible answers.
        if (!crafting()) {
            return "craft: closed" + ((gui.makewnd == null || gui.makewnd.cap == null)
                                      ? "" : " (last: " + gui.makewnd.cap + ")");
        }
        return "craft: " + gui.makewnd.cap
            + (recipe.equals(gui.makewnd.cap) ? " (right recipe)" : " (WRONG recipe)");
    }

    /** Is the craft window actually on screen? */
    public boolean crafting() {
        return craft.open();
    }

    public String ground() {
        Coord2d me = here();
        return "marked: thicket " + mark(thicket) + "  fire " + mark(fire)
            + "  cupboards " + mark(store) + "  wood " + mark(wood)
            + "   free " + (gui.maininv == null ? -1 : gui.maininv.getFreeSpace())
            + " (" + packRoom() + ")"
            + ", fuel room " + (roomForFuel() ? "yes" : "NO") + ", idle " + progress.idleRounds()
            + "   me " + (me == null ? "?" : me.floor(MCache.tilesz).toString())
            + " g" + playerGrid();
    }

    /**
     * Where a mark actually lands, in tiles.
     *
     * "here" was not enough to tell a miscount from a misplaced mark: a count
     * of five cupboards in a room of thirty is the right answer if the marked
     * rectangle only covers five, and the wrong answer if it covers all of
     * them. The resolved rectangle and its size say which.
     */
    /** The grid the character is standing on, which is what an anchor has to
     *  match to be genuinely here. */
    private long playerGrid() {
        try {
            Gob me = gui.map.player();
            if (me == null) return -1;
            MCache.Grid g = gui.map.glob.map.getgrid(
                me.rc.floor(MCache.tilesz).div(MCache.cmaps));
            return (g == null) ? -1 : g.id;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    private String mark(Anchor a) {
        if (a == null) return "-";
        haven.Area t = a.tiles(gui);
        if (t == null) return "elsewhere(g" + a.grid() + ")";
        // Whether its own grid is loaded, or the position was inferred from the
        // saved map — "here" via the second is how ground you are not standing
        // on reports as being underfoot.
        return String.format("%d,%d %dx%d%s", t.ul.x, t.ul.y,
                             t.br.x - t.ul.x, t.br.y - t.ul.y,
                             a.gridHere(gui) ? "" : "?guessed");
    }

    // ── One step at a time ───────────────────────────────────────────────────

    public void stepGather() throws InterruptedException { rig(); gather(); }

    public void stepCook() throws InterruptedException { rig(); cook(); }

    public void stepDeposit() throws InterruptedException { rig(); deposit(); }

    public void stepLight() throws InterruptedException {
        trace("stepLight()");
        rig();
        Gob fireplace = fireplaceIn(fire);
        if (fireplace == null) { say("Step: no fireplace in the marked spot.", Color.YELLOW); return; }
        if (lit(fireplace)) { say("Step: it's already lit.", Color.WHITE); return; }
        light(fireplace);
    }

    public void stepReport() {
        trace("stepReport()");
        rig();
        say(String.format("energy %.0f%%, health %.0f%%, ticks %d, "
                          + "%s %d, free slots %d.",
                          meter("nrj") * 10000, health() * 100, count(TICK),
                          FOOD, count(FOOD), gui.maininv.getFreeSpace()), Color.WHITE);
    }
}
