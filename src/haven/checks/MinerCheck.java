package haven.checks;

import haven.Coord;
import haven.automated.bots.Miner;

import java.util.*;

/**
 * Choosing which wall to open next: {@link Miner#spread}.
 *
 * Drawn maps rather than a cave. The one that matters is the last: a wall
 * sitting behind a known bomb used to score as though it were on the way to
 * the goal, because the old search flooded through bombs it would never dig.
 * Four minutes went into each of those.
 */
public class MinerCheck extends Check {
    public String name() { return "Miner wall choice"; }

    private static final int WALK = 1, DIG = 40, NEVER = -1;

    private static Coord c(int x, int y) { return new Coord(x, y); }

    /** A map drawn as rows of characters: '.' floor, '#' diggable, 'X' bomb. */
    private static Miner.Ground map(String... rows) {
        return tc -> {
            if ((tc.y < 0) || (tc.y >= rows.length)) return NEVER;
            String r = rows[tc.y];
            if ((tc.x < 0) || (tc.x >= r.length())) return NEVER;
            switch (r.charAt(tc.x)) {
            case '.': return WALK;
            case '#': return DIG;
            default:  return NEVER;
            }
        };
    }

    public void run() {
        section("costs accumulate along the cheapest route");
        // Open corridor: walking four tiles costs four.
        Map<Coord, Integer> open = Miner.spread(c(0, 0), map("....."), 9999);
        eq("one step of floor", open.get(c(1, 0)), WALK);
        eq("four steps of floor", open.get(c(4, 0)), 4 * WALK);

        section("digging costs more than walking, and it prefers to walk");
        // Two ways from (0,0) to (2,0): straight through one wall, or round.
        Map<Coord, Integer> around = Miner.spread(c(0, 0), map(
            ".#.",
            "..."), 9999);
        // Down, across two, back up: four moves, against 41 to dig through.
        eq("going the long way round beats digging one wall",
           around.get(c(2, 0)), 4 * WALK);
        // With the detour blocked, it pays for the wall.
        Map<Coord, Integer> through = Miner.spread(c(0, 0), map(
            ".#.",
            "XXX"), 9999);
        eq("no detour, so it digs", through.get(c(2, 0)), DIG + WALK);

        section("a bomb is impassable, not merely expensive");
        // The only route to the far side is through the bomb at (1,0).
        Map<Coord, Integer> walled = Miner.spread(c(0, 0), map(
            ".X#",
            "XXX"), 9999);
        eq("the bomb itself is never reached", walled.get(c(1, 0)), null);
        // This is the wall that used to be chosen and mined for nothing: it is
        // near the goal, but everything leading to it is a bomb.
        eq("nor is the wall behind it", walled.get(c(2, 0)), null);

        section("a wall that opens nothing itself but is the only way through");
        // (1,0) leads only to (2,0), which opens onto a whole corridor. It is
        // worth digging precisely because of what is beyond it.
        Map<Coord, Integer> gate = Miner.spread(c(0, 0), map(
            ".#..........",
            "XXXXXXXXXXXX"), 9999);
        eq("the gate costs one dig", gate.get(c(1, 0)), DIG);
        eq("and everything past it is then cheap", gate.get(c(11, 0)), DIG + (10 * WALK));
        yes("so the far end is reachable at all", gate.get(c(11, 0)) != null);

        section("the budget bounds the search rather than hanging on it");
        Map<Coord, Integer> huge = Miner.spread(c(0, 0), tc -> WALK, 500);
        yes("it stopped early", huge.size() < 5000);
        yes("but did settle something", huge.size() > 100);
    }
}
