package haven.checks;

import haven.Coord;
import haven.automated.bot.Mining;

import java.util.*;

/**
 * Cave-in safety: {@link Mining}.
 *
 * This is the one suite here where a failure means a dead character rather
 * than a cosmetic bug, so it is worth being fussy about. The rule the old bot
 * got wrong was not the reasoning but the <i>reading</i> — see the class notes
 * on Mining — and the first section below pins that reading down.
 */
public class MiningCheck extends Check {
    public String name() { return "Mining cave-in safety"; }

    private static byte[] sdt(int str) { return new byte[]{(byte) str, 0, 0, 0}; }
    private static Coord c(int x, int y) { return new Coord(x, y); }

    public void run() throws Exception {
        section("the dust number, decoded from the overlay sdt");
        // Cavein does: str = sdt.uint8(); number = round(str / 30.0)
        eq("str 30 -> 1", Mining.dustNumber(Mining.DUST, sdt(30)), 1);
        eq("str 60 -> 2", Mining.dustNumber(Mining.DUST, sdt(60)), 2);
        eq("str 240 -> 8", Mining.dustNumber(Mining.DUST, sdt(240)), 8);
        eq("the high byte stays unsigned", Mining.dustNumber(Mining.DUST, sdt(200)), 7);
        eq("another resource is not dust", Mining.dustNumber("gfx/fx/eq", sdt(30)), null);
        eq("empty sdt is not dust", Mining.dustNumber(Mining.DUST, new byte[0]), null);
        eq("no resource is not dust", Mining.dustNumber(null, sdt(30)), null);

        section("both overlay mills are recognised");
        // The one that got a character killed. Server-sent gob overlays carry
        // OCache.OlSprite; client-added ones carry Sprite.Mill.FromRes. They
        // are identical in shape with no common supertype, so code checking
        // for one silently never matches the other -- and dust comes on the
        // one that was being missed.
        haven.Indir<haven.Resource> ind = () -> { throw new haven.Loading("no client here"); };
        haven.OCache.OlSprite server = new haven.OCache.OlSprite(ind, sdt(90));
        haven.Sprite.Mill.FromRes client = new haven.Sprite.Mill.FromRes(ind, sdt(90));
        eq("server overlay: sdt reachable", haven.Overlays.sdt(server)[0], (byte) 90);
        eq("client overlay: sdt reachable", haven.Overlays.sdt(client)[0], (byte) 90);
        yes("server overlay: resource reachable", haven.Overlays.res(server) == ind);
        yes("client overlay: resource reachable", haven.Overlays.res(client) == ind);
        eq("a mill carrying neither says so", haven.Overlays.res(owner -> null), null);

        section("clues built from a reading");
        Map<Coord, Integer> one = new HashMap<>();
        one.put(c(5, 5), 1);

        Mining m = new Mining(null);
        m.state.put(c(4, 4), Mining.OPEN);              // floor: definitely not a bomb
        m.state.put(c(5, 4), Mining.SAFE);
        m.because.put(c(5, 4), "cleared by a zero");    // proven not a bomb
        List<Mining.Clue> kb = m.clues(one);
        eq("one clue", kb.size(), 1);
        eq("floor and proven-clear neighbours dropped", kb.get(0).tiles.size(), 6);
        eq("bombs still to find", kb.get(0).mines, 1);

        // Safe to dig is NOT the same as proven not a bomb. A supported wall is
        // safe because the roof is held up, which says nothing about whether it
        // counts toward this number -- discounting it under-counts the bombs
        // left to find, and that is the direction that clears tiles wrongly.
        Mining ms = new Mining(null);
        ms.state.put(c(4, 4), Mining.OPEN);
        ms.state.put(c(5, 4), Mining.SAFE);
        ms.because.put(c(5, 4), "supported");
        eq("a supported wall stays in the count", ms.clues(one).get(0).tiles.size(), 7);
        Mining mk = new Mining(null);
        mk.state.put(c(4, 4), Mining.OPEN);
        mk.state.put(c(5, 4), Mining.SAFE);
        mk.because.put(c(5, 4), "you marked it");
        eq("so does one you marked", mk.clues(one).get(0).tiles.size(), 7);

        Mining m2 = new Mining(null);
        m2.state.put(c(4, 4), Mining.MINE);
        List<Mining.Clue> kb2 = m2.clues(one);
        eq("a known bomb is counted, not re-guessed", kb2.get(0).tiles.size(), 7);
        eq("...and the remainder drops", kb2.get(0).mines, 0);

        section("deduction, both directions");
        Mining m3 = new Mining(null);
        for (Coord n : Mining.around8(c(5, 5))) m3.state.put(n, Mining.OPEN);
        m3.state.put(c(6, 6), Mining.UNKNOWN);
        m3.solve(m3.clues(one));
        eq("the cornered tile is a bomb", m3.at(c(6, 6)), Mining.MINE);

        Mining m4 = new Mining(null);
        for (Coord n : Mining.around8(c(5, 5))) m4.state.put(n, Mining.OPEN);
        m4.state.put(c(6, 6), Mining.UNKNOWN);
        Map<Coord, Integer> zero = new HashMap<>();
        zero.put(c(5, 5), 0);
        m4.solve(m4.clues(zero));
        eq("a fully accounted-for clue clears its tiles", m4.at(c(6, 6)), Mining.SAFE);

        Mining m5 = new Mining(null);
        List<Mining.Clue> pair = new ArrayList<>(Arrays.asList(
            new Mining.Clue(new HashSet<>(Arrays.asList(c(1, 1), c(1, 2))), 1),
            new Mining.Clue(new HashSet<>(Arrays.asList(c(1, 1), c(1, 2), c(1, 3))), 2)));
        m5.solve(pair);
        eq("the subset rule finds the bomb in the difference", m5.at(c(1, 3)), Mining.MINE);
        eq("and leaves the shared tiles alone", m5.at(c(1, 1)), Mining.UNKNOWN);

        section("which reading clears a wall, and in what order");
        // seeded, knownBomb, supported, zeroCleared
        eq("nothing known -> stays unknown", Mining.reading(false, false, false, false), null);
        eq("a support clears it", Mining.reading(false, false, true, false), "supported");
        eq("a zero clears it", Mining.reading(false, false, false, true), "cleared by a zero");
        eq("a known bomb survives a later zero", Mining.reading(false, true, false, true), Mining.WAS_MINE);
        eq("a known bomb survives a support", Mining.reading(false, true, true, false), Mining.WAS_MINE);
        eq("what you marked outranks a bomb deduction", Mining.reading(true, true, false, false), "you marked it");
        eq("...and outranks everything else", Mining.reading(true, false, true, true), "you marked it");

        section("nothing unproven is ever dug");
        Mining m6 = new Mining(null);
        m6.state.put(c(0, 0), Mining.SAFE);
        yes("a proven wall is mineable", m6.mineable(c(0, 0)));
        boolean refused = true;
        for (int st : new int[]{Mining.UNKNOWN, Mining.MINE, Mining.OPEN}) {
            m6.state.put(c(3, 3), st);
            if (m6.mineable(c(3, 3))) refused = false;
        }
        no("a tile never seen is mineable", m6.mineable(c(9, 9)));
        verdict("unknown, bomb and floor are all refused", refused);
    }
}
