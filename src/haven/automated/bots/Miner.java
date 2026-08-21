package haven.automated.bots;

import haven.*;
import haven.automated.bot.Bot;
import haven.automated.bot.Mining;
import haven.automated.bot.Progress;

import java.util.*;

import static haven.MCache.tilesz;

/**
 * Digs a safe tunnel toward a goal tile.
 *
 * The job only: which wall to open next, and getting to it. Everything about
 * <i>whether</i> a wall is safe lives in {@link Mining}, kept separate so the
 * rules about not dying are not interleaved with the rules about walking.
 *
 * <h3>What changed from the old MinesweeperBot</h3>
 *
 * <ul>
 *   <li><b>Movement is the framework's.</b> It drove {@code pfLeftClick} and
 *       then watched {@code gui.map.pfthread} to decide it had arrived — a
 *       thread going away means the search finished, not that the character
 *       got anywhere, so a failed route read as a successful walk and the bot
 *       swung at a wall it was not standing next to. {@code walkTo} answers
 *       the question actually being asked.</li>
 *   <li><b>Safety is re-checked after the walk</b>, not just when the tile was
 *       picked.</li>
 *   <li><b>It stops with a reason</b> rather than looping on a mine it cannot
 *       reach.</li>
 *   <li><b>A wall takes many progress bars.</b> The old loop watched one and
 *       moved on, so it walked away mid-wall and started swinging at the next
 *       tile while the character was still busy on this one. Cave floor where
 *       the wall stood is the only thing that means finished.</li>
 * </ul>
 */
public class Miner extends Bot {
    public final Mining cave;
    private volatile Coord goal;

    /** How far around the character to re-read the world each pass. */
    public int scanRadius = 20;
    /** How far the walkable flood-fill may run before it is someone else's problem. */
    public int reachLimit = 200;
    /** Tiles the router may be off by and still count as standing next to the wall. */
    public double standTol = 0.4;
    /**
     * When to go and top up, and how full to fill.
     *
     * Two numbers, not one. Passing the trigger as the target means it drinks
     * to exactly the level that sent it for a drink, so the first swing puts it
     * back under and it walks the whole way to the water again -- which for a
     * miner is a tunnel several hundred tiles long. Trigger low, fill high.
     */
    public double minStamina = 0.35, drinkTo = 0.95;
    public double minEnergy = 0.25, eatTo = 0.90;

    public Miner(GameUI gui, Coord goal) {
        super(gui, "Miner");
        this.cave = new Mining(gui);
        this.cave.log = this::trace;
        this.goal = goal;
    }

    public void goal(Coord c) { this.goal = c; }
    public Coord goal() { return goal; }

    private final Progress progress = new Progress();
    /** Walls that would not go, and when to stop skipping them. */
    private final Map<Coord, Long> shelved = new HashMap<>();

    public void run() {
        rig();
        // rig() points upkeep at the shared water and food. A miner is levels
        // down and a long tunnel from those, so it uses its own if any are
        // marked -- Needs falls back to the shared ones when they are not.
        haven.automated.bot.Needs.load(gui);
        upkeep.waterArea = haven.automated.bot.Needs.mineWaterArea(gui);
        upkeep.foodArea = haven.automated.bot.Needs.mineFoodArea(gui);
        if (upkeep.waterArea == null) warn("no water marked -- it will stop when it gets thirsty");
        if (upkeep.foodArea == null) warn("no food marked -- it will stop when it runs out of energy");

        // Upkeep only exists after rig(). Hand the safety model the meters so a
        // stall can say why, and a way to top up so it can carry on.
        cave.stamina = () -> upkeep.stamina();
        cave.energy = () -> upkeep.energy();
        cave.recover = () -> {
            try {
                topUp();
                return (upkeep.stamina() >= minStamina) && (upkeep.energy() >= minEnergy);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        };
        tell("mining toward " + goal.x + "," + goal.y + ".");
        try {
            while (!stopping()) {
                check();
                if (safe.fleeIfNeeded()) continue;
                // Mining is hard labour and burns both. Doing this here is the
                // whole point of the bot being able to run unattended -- having
                // to stop it to drink loses everything it had worked out.
                topUp();   // best effort; being a little thirsty is not a reason to stop
                if (!round()) break;
                if (!progress.saw(shape())) {
                    fail("nothing changed for " + progress.idleRounds() + " rounds — " + why());
                    break;
                }
            }
        } catch (InterruptedException e) {
            status("Stopped.");
        }
    }

    /**
     * Eat and drink if either has run low.
     *
     * Judged by the meter afterwards, never by what the call returned.
     * {@code ensureStamina} answers whether it reached the target, so filling
     * to 95% and stopping at 80% reads as failure -- and stopping a mining run
     * that has plenty of stamina, because it has slightly less than asked for,
     * is worse than the shortfall. What matters is whether it is above the
     * level that sent it.
     *
     * @return false only if it is still under the trigger afterwards.
     */
    private boolean topUp() throws InterruptedException {
        // Refill on the containers being empty, not on stamina being gone.
        //
        // Waiting for thirst means noticing only once there is nothing left to
        // drink -- by which point the character is at the far end of a tunnel
        // with an empty bar and has to crawl the whole way back. Carrying water
        // is what makes the trip unnecessary, so the trip is worth making while
        // it is still cheap and the character can still walk.
        int empty = upkeep.emptyContainers();
        if (empty > 0) {
            status("Out of water in " + empty + " container(s) -- going to refill.");
            upkeep.refillWater();
        }

        if (upkeep.energy() < minEnergy) {
            status("Going to eat...");
            upkeep.ensureEnergy(eatTo);
            if (upkeep.energy() < minEnergy)
                warn(String.format("could not eat (%.0f%% energy) -- carrying on until the"
                                   + " game refuses the work", upkeep.energy() * 100));
        }
        if (upkeep.stamina() < minStamina) {
            status("Going to drink...");
            upkeep.ensureStamina(drinkTo);
            if (upkeep.stamina() < minStamina)
                warn(String.format("could not drink (%.0f%% stamina) -- carrying on until the"
                                   + " game refuses the work", upkeep.stamina() * 100));
        }
        return true;
    }

    /** What the world looks like, so an unchanging one can be noticed. */
    private String shape() {
        Coord me = me();
        long safeN = cave.state.values().stream().filter(v -> v == Mining.SAFE).count();
        long openN = cave.state.values().stream().filter(v -> v == Mining.OPEN).count();
        return me + "|" + safeN + "|" + openN + "|" + cave.dust.size();
    }

    private String why() {
        long mines = cave.state.values().stream().filter(v -> v == Mining.MINE).count();
        return "no reachable safe wall toward the goal (" + cave.dust.size() + " dust readings, "
             + mines + " tiles known dangerous, " + shelved.size() + " shelved)";
    }

    private Coord me() {
        Gob p = gui.map.player();
        return (p == null) ? null : p.rc.floor(tilesz);
    }

    private boolean round() throws InterruptedException {
        Coord me = me();
        if (me == null) { warn("no player gob"); return true; }
        if (me.equals(goal)) { tell("goal reached."); return false; }

        status("Reading the rock...");
        cave.scan(me, scanRadius);

        Set<Coord> walkable = reachable(me);
        if (walkable.contains(goal)) {
            status("Walking to the goal.");
            return !walkTo(() -> tileCentre(goal), standTol) || !me().equals(goal);
        }

        Coord wall = pick(me, walkable);
        if (wall == null) {
            fail(why());
            return false;
        }

        Coord stand = standFor(wall, walkable);
        if (stand == null) { shelve(wall, "nowhere to stand"); return true; }

        // What the decision was made on, before anything moves.
        cave.showBoard(wall, "CHOSEN, before walking (standing at " + stand.x + "," + stand.y + ")");

        // Opening a wall can leave a boulder on the new floor. It is a gob, so
        // the tile still reads walkable while the router cannot get through it
        // -- which looks exactly like the walk mysteriously failing one step
        // short, over and over.
        if (!clearBoulder(stand)) { shelve(wall, "a boulder is in the way and would not shift"); return true; }

        // Walking off mid-action cancels it, and a wall left half-dug reads
        // from out here exactly like one that would not go at all.
        wait.idle(gui);
        status("Walking to " + stand.x + "," + stand.y + " to open " + wall.x + "," + wall.y);
        walkTo(() -> tileCentre(stand), standTol);
        check();

        // Where the character actually is, not what the walk claimed.
        Coord now = me();
        if (now == null || !Mining.around4(wall).contains(now)) {
            shelve(wall, "could not get next to it");
            return true;
        }
        if (safe.fleeIfNeeded()) return true;

        // Re-read before swinging: the walk took seconds.
        cave.scan(now, scanRadius);
        if (!cave.mineable(wall)) {
            trace("dropped " + wall + " on re-check: " + cave.at(wall));
            return true;
        }

        status("Mining " + wall.x + "," + wall.y);
        if (!cave.strike(wall, wait)) {
            shelve(wall, String.format("the wall did not come down (stam %.0f%%, nrj %.0f%%)", upkeep.stamina() * 100, upkeep.energy() * 100));
            return true;
        }
        return true;
    }

    /** The petal that breaks up a boulder. A guess, so it is one edit and it is logged. */
    public String boulderOption = "Chip";

    /**
     * Get any boulder off a tile.
     *
     * @return true if the tile is clear of boulders afterwards.
     */
    private boolean clearBoulder(Coord tile) throws InterruptedException {
        Gob b = cave.boulderAt(tile);
        if (b == null) return true;
        status("Chipping the boulder on " + tile.x + "," + tile.y);
        trace("boulder " + haven.automated.bot.Gobs.name(b) + " on " + tile.x + "," + tile.y);
        for (int tries = 0; (tries < 3) && !stopping(); tries++) {
            check();
            if (cave.boulderAt(tile) == null) return true;
            walkBeside(b);
            if (!act.pickIfOffered(b, boulderOption)) {
                // The name was a guess. Say what it does offer rather than
                // only what it does not, and take the option if there is
                // exactly one -- an unambiguous menu needs no guess at all.
                java.util.List<String> opts = act.options(b);
                if (opts.size() == 1) {
                    warn("boulder offers '" + opts.get(0) + "', not '" + boulderOption
                         + "' -- using it and remembering that");
                    boulderOption = opts.get(0);
                    if (!act.pickIfOffered(b, boulderOption)) return false;
                } else {
                    fail("the boulder menu offers " + opts + ", none of them '" + boulderOption
                         + "' -- set Miner.boulderOption to the right one");
                    return false;
                }
            }
            // Chipping takes several bars, like mining. Gone is gone.
            wait.until(() -> cave.boulderAt(tile) == null, 60000);
        }
        return cave.boulderAt(tile) == null;
    }

    private void shelve(Coord wall, String reason) {
        shelved.put(wall, System.currentTimeMillis() + 30000);
        trace("shelved " + wall + ": " + reason);
    }

    /** Floor the character can actually walk over from here. */
    private Set<Coord> reachable(Coord from) {
        Set<Coord> seen = new HashSet<>();
        if (!cave.floor(from)) return seen;
        Deque<Coord> q = new ArrayDeque<>();
        q.add(from); seen.add(from);
        while (!q.isEmpty()) {
            Coord c = q.poll();
            if (Math.abs(c.x - from.x) > reachLimit || Math.abs(c.y - from.y) > reachLimit) continue;
            for (Coord n : Mining.around4(c)) {
                if (seen.contains(n) || !cave.floor(n)) continue;
                seen.add(n); q.add(n);
            }
        }
        return seen;
    }

    /** What it costs to enter a tile, or -1 for never. */
    public interface Ground {
        int cost(Coord tc);
    }

    /** Walking a tile, digging a proven wall, digging one not yet proven. */
    public int walkCost = 1, digCost = 40, unknownCost = 60;
    /** How many tiles the search may settle before it stops looking. */
    public int searchBudget = 20000;

    /**
     * Cheapest cost to reach every tile from a starting one. Dijkstra, 4-way.
     *
     * Takes the ground as an argument so the scoring can be checked against a
     * drawn map rather than a cave.
     */
    public static Map<Coord, Integer> spread(Coord from, Ground g, int budget) {
        Map<Coord, Integer> best = new HashMap<>();
        PriorityQueue<int[]> q = new PriorityQueue<>((a, b) -> Integer.compare(a[0], b[0]));
        best.put(from, 0);
        q.add(new int[]{0, from.x, from.y});
        int settled = 0;
        while (!q.isEmpty() && (settled < budget)) {
            int[] cur = q.poll();
            Coord c = new Coord(cur[1], cur[2]);
            Integer known = best.get(c);
            if ((known == null) || (cur[0] > known)) continue;    // a stale entry
            settled++;
            for (Coord n : Mining.around4(c)) {
                int step = g.cost(n);
                if (step < 0) continue;                           // never enterable
                int nd = cur[0] + step;
                Integer old = best.get(n);
                if ((old == null) || (nd < old)) {
                    best.put(n, nd);
                    q.add(new int[]{nd, n.x, n.y});
                }
            }
        }
        return best;
    }

    /**
     * The wall worth opening next.
     *
     * <h3>Why not the one nearest the goal</h3>
     *
     * That was the old rule and it threw away whole walls. It measured digging
     * distance by flooding through <i>any</i> non-walkable tile, <b>known bombs
     * included</b>. A wall whose only continuation is behind a bomb therefore
     * scored as though it were on the way, and four minutes went into opening
     * something that led nowhere, because the bomb behind it is never going to
     * be dug.
     *
     * <h3>What is asked instead</h3>
     *
     * How much does opening this reduce the cost of reaching the goal? Walking
     * is cheap, digging is dear, a wall not yet proven costs a little more than
     * one that has been, and <b>a bomb is impassable</b>. The score is what it
     * costs to reach the wall, plus an estimate of the digging still to come
     * past it.
     *
     * That settles the awkward case rather than dodging it. A wall that leads
     * nowhere is never reached by the search, so it cannot be chosen at all. A
     * wall that opens nothing by itself but is the only way through to ground
     * that does scores <i>well</i>, because everything beyond it becomes cheap
     * to reach through it -- which is the sense in which it was never really a
     * tile worth nothing.
     */
    private Coord pick(Coord me, Set<Coord> walkable) {
        Ground ground = tc -> {
            if (cave.floor(tc)) return walkCost;
            int st = cave.at(tc);
            if (st == Mining.MINE) return -1;       // never dug, so never routed through
            if (st == Mining.SAFE) return digCost;
            return unknownCost;                     // not proven yet, but it might be
        };
        Map<Coord, Integer> reach = spread(me, ground, searchBudget);

        long now = System.currentTimeMillis();
        Coord best = null;
        long bestScore = Long.MAX_VALUE, bestTo = 0, bestOn = 0;
        int candidates = 0, walledOff = 0;
        for (Map.Entry<Coord, Integer> e : cave.state.entrySet()) {
            if (e.getValue() != Mining.SAFE) continue;
            Coord c = e.getKey();
            if (walkable.contains(c)) continue;
            Long until = shelved.get(c);
            if ((until != null) && (now < until)) continue;
            boolean standable = false;
            for (Coord a : Mining.around4(c)) if (walkable.contains(a)) { standable = true; break; }
            if (!standable) continue;
            candidates++;
            Integer to = reach.get(c);
            if (to == null) { walledOff++; continue; }   // only reachable through a bomb
            long onward = Math.round(dist(c, goal) * digCost);
            if ((to + onward) < bestScore) {
                bestScore = to + onward;
                bestTo = to;
                bestOn = onward;
                best = c;
            }
        }
        if (best != null) {
            trace("picked " + best.x + "," + best.y + " of " + candidates + " candidate(s): "
                  + bestTo + " to reach + " + bestOn + " onward = " + bestScore
                  + ((walledOff > 0) ? (", " + walledOff + " walled off behind bombs") : ""));
        } else if (walledOff > 0) {
            trace(walledOff + " safe wall(s) exist, but every route to them runs through a known bomb");
        }
        return best;
    }

    /** The floor tile beside a wall that stands closest to the goal. */
    private Coord standFor(Coord wall, Set<Coord> walkable) {
        Coord best = null;
        double bd = Double.MAX_VALUE;
        for (Coord n : Mining.around4(wall)) {
            if (!walkable.contains(n)) continue;
            double d = dist(n, goal);
            if (d < bd) { bd = d; best = n; }
        }
        return best;
    }

    private static double dist(Coord a, Coord b) {
        int dx = a.x - b.x, dy = a.y - b.y;
        return Math.sqrt(dx * dx + dy * dy);
    }
}
