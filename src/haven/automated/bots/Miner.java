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
    /** Go and eat below this much energy; go and drink below this much stamina. */
    public double minEnergy = 0.25, minStamina = 0.35;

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
                return upkeep.ensureStamina(minStamina) && upkeep.ensureEnergy(minEnergy);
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
                if (!upkeep.ensureEnergy(minEnergy)) {
                    fail("out of energy and nothing to eat -- set a food area in Bot Needs");
                    break;
                }
                if (!upkeep.ensureStamina(minStamina)) {
                    fail("out of stamina and nothing to drink -- set a water area in Bot Needs");
                    break;
                }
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

    /**
     * The safe wall that best advances toward the goal.
     *
     * Distance is measured through the rock rather than as the crow flies, so
     * the bot does not keep choosing a tile whose progress is blocked by a
     * mine it will never be allowed to dig.
     */
    private Coord pick(Coord me, Set<Coord> walkable) {
        Map<Coord, Integer> depth = rockDepth(me, walkable);
        long now = System.currentTimeMillis();
        Coord best = null;
        double bestScore = Double.MAX_VALUE;
        for (Map.Entry<Coord, Integer> e : cave.state.entrySet()) {
            if (e.getValue() != Mining.SAFE) continue;
            Coord c = e.getKey();
            if (walkable.contains(c)) continue;
            Long until = shelved.get(c);
            if (until != null && now < until) continue;
            boolean standable = false;
            for (Coord a : Mining.around4(c)) if (walkable.contains(a)) { standable = true; break; }
            if (!standable) continue;
            Integer d = depth.get(c);
            double toGoal = (d != null) ? d : dist(c, goal);
            if (best == null || toGoal * 1000 + dist(c, me) < bestScore) {
                bestScore = toGoal * 1000 + dist(c, me);
                best = c;
            }
        }
        return best;
    }

    /** Breadth-first through rock from a point ahead of the character, giving digging distance. */
    private Map<Coord, Integer> rockDepth(Coord me, Set<Coord> walkable) {
        double dx = goal.x - me.x, dy = goal.y - me.y;
        double len = Math.sqrt(dx * dx + dy * dy);
        Coord seed = (len < 1) ? goal
            : me.add((int) Math.round(dx * Math.min(60.0 / len, 1.0)),
                     (int) Math.round(dy * Math.min(60.0 / len, 1.0)));
        Map<Coord, Integer> depth = new HashMap<>();
        Deque<Coord> q = new ArrayDeque<>();
        if (!walkable.contains(seed)) { depth.put(seed, 0); q.add(seed); }
        else for (Coord n : Mining.around4(seed)) if (!walkable.contains(n)) { depth.put(n, 1); q.add(n); }
        while (!q.isEmpty()) {
            Coord c = q.poll();
            int d = depth.get(c);
            if (d > 300) continue;
            for (Coord n : Mining.around4(c)) {
                if (depth.containsKey(n) || walkable.contains(n)) continue;
                depth.put(n, d + 1); q.add(n);
            }
        }
        return depth;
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
