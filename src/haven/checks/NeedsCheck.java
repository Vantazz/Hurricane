package haven.checks;

import haven.Coord;
import haven.automated.world.Anchor;

/**
 * The ground marks bots share, and the ones the miner has of its own.
 *
 * Only the part that survives without a client: whether a mark's name comes
 * back off disk intact. It matters here because the mining marks are the first
 * whose names contain a space, and {@link Anchor#store} writes the name last
 * into a space-separated line. Had the split not been bounded, "mine water"
 * would have loaded as "mine" and the mark would simply never be found again.
 */
public class NeedsCheck extends Check {
    public String name() { return "Needs ground marks"; }

    private Anchor round(String name) {
        Anchor a = new Anchor(name, 12345L, new Coord(3, 4), new Coord(5, 6));
        return Anchor.parse(a.store());
    }

    public void run() {
        section("a mark survives being written and read back");
        Anchor w = round("water");
        eq("name", w.name, "water");
        eq("grid", w.gridId, 12345L);
        eq("offset", w.off, new Coord(3, 4));
        eq("size", w.size, new Coord(5, 6));

        section("names with a space, which the mining marks use");
        eq("mine water", round("mine water").name, "mine water");
        eq("mine food", round("mine food").name, "mine food");
        // The names Needs matches on, verbatim. If one of these ever changes,
        // the mark still saves and simply never loads again -- silent.
        eq("and its grid still parses", round("mine water").gridId, 12345L);
        eq("and its size still parses", round("mine food").size, new Coord(5, 6));

        section("a malformed line is not a mark");
        eq("too few fields", Anchor.parse("1 2 3"), null);
        eq("not numbers", Anchor.parse("x y z w v name"), null);
        eq("nothing at all", Anchor.parse(null), null);
    }
}
