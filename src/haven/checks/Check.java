package haven.checks;

import java.util.*;

/**
 * A tiny check harness, and the runner for all of them.
 *
 * Deliberately not JUnit. This tree has no test dependency and no test target,
 * and adding one costs a jar to fetch, a classpath to keep in step and an
 * ant target to maintain — for a handful of assertions over pure arithmetic.
 * A {@code main} and an {@code eq} do the same job and cannot rot.
 *
 * <h3>What belongs here</h3>
 *
 * Logic that can be checked <b>without a running client</b>: geometry,
 * arithmetic, state machines, precedence rules. Anything that needs a session,
 * a GL context or a live server does not go here — {@code haven.test} is the
 * robot harness for that, and most bot behaviour is only really provable in
 * game.
 *
 * The point of these is not coverage. It is that the next person to touch this
 * code is very likely an AI with no memory of why a number is what it is, and
 * a failing check is the cheapest possible way to say "that mattered".
 *
 * <h3>Running them</h3>
 *
 * <pre>Run-Tests.bat</pre>
 *
 * <h3>Adding one</h3>
 *
 * Subclass, implement {@link #name} and {@link #run}, and add it to
 * {@link #ALL}. That list is the whole registry.
 */
public abstract class Check {
    /** Every check that runs. Add new ones here. */
    public static final Check[] ALL = {
        new PlobSnapCheck(),
        new MiningCheck(),
        new LandSurveyCheck(),
        new MemoryCheck(),
        new NeedsCheck(),
        new MinerCheck(),
        new SteerCheck(),
        new CrossingCheck(),
    };

    private int fails = 0, ran = 0;

    public abstract String name();
    public abstract void run() throws Exception;

    // ── assertions ───────────────────────────────────────────────────────────

    protected void eq(String what, Object got, Object want) {
        ran++;
        boolean ok = Objects.equals(got, want);
        if (!ok) fails++;
        report(what, str(got), ok, str(want));
    }

    /** A double, where {@code want} of null means "expected NaN" (nothing found). */
    protected void num(String what, double got, Double want) {
        ran++;
        boolean ok = (want == null) ? Double.isNaN(got)
                                    : (!Double.isNaN(got) && Math.abs(got - want) < 1e-6);
        if (!ok) fails++;
        report(what, str(got), ok, (want == null) ? "none" : fmt(want));
    }

    protected void yes(String what, boolean got) { eq(what, got, true); }
    protected void no(String what, boolean got) { eq(what, got, false); }

    /** For a check that does its own looping and just needs to record a verdict. */
    protected void verdict(String what, boolean ok) {
        ran++;
        if (!ok) fails++;
        report(what, ok ? "ok" : "no", ok, "ok");
    }

    protected void section(String s) {
        System.out.println("\n  " + s);
    }

    private void report(String what, String got, boolean ok, String want) {
        System.out.printf("    %-56s %-10s %s%n", what, got,
                          ok ? "ok" : ("FAIL, wanted " + want));
    }

    private static String fmt(double d) {
        return (d == Math.rint(d)) ? String.valueOf((long) d) : String.format("%.4f", d);
    }

    private static String str(Object o) {
        if (o instanceof Double) {
            double d = (Double) o;
            return Double.isNaN(d) ? "none" : fmt(d);
        }
        return String.valueOf(o);
    }

    public int fails() { return fails; }
    public int ran() { return ran; }

    // ── runner ───────────────────────────────────────────────────────────────

    public static void main(String[] args) {
        int fails = 0, ran = 0, broke = 0;
        for (Check c : ALL) {
            System.out.println("\n== " + c.name() + " ==");
            try {
                c.run();
            } catch (Throwable t) {
                broke++;
                System.out.println("    THREW " + t);
                t.printStackTrace(System.out);
            }
            fails += c.fails();
            ran += c.ran();
        }
        System.out.println();
        if (fails == 0 && broke == 0) {
            System.out.println(ran + " checks, all ok");
            System.exit(0);
        }
        System.out.println(ran + " checks, " + fails + " FAILED"
                           + ((broke > 0) ? (", " + broke + " threw") : ""));
        System.exit(1);
    }
}
