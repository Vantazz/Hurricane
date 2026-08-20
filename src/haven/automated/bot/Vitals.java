package haven.automated.bot;

import haven.GameUI;
import haven.IMeter;
import haven.WItem;

/**
 * How the character is doing, on the scales the game actually uses.
 *
 * <h2>Energy is the meter times ten thousand</h2>
 *
 * {@code getmeter("nrj").a} runs 0..1 and the game displays it times ten
 * thousand — 0.7741 here is 7741% on screen. A threshold quoted as "stay above
 * 8000%" is therefore 0.80. Anything printed for a human should use
 * {@link #energyShown()} so the panel and the screen never disagree.
 *
 * <h2>The health meter is hard health, which is usually the wrong number</h2>
 *
 * The health tooltip carries three figures: current, hard, and maximum —
 * {@code 154/270/286}. The meter is the middle over the last, so it reads 95%
 * while barely half the health is actually there, because it answers "how much
 * has been wounded away" rather than "how hurt am I". The client's own parse
 * discards the middle figure to draw its bar, so the raw tooltip is captured
 * before that happens.
 *
 * For a bot the useful figure is nearly always current over maximum: wounds and
 * ordinary damage heal the same way and are waited out the same way. That is
 * {@link #health()}.
 */
public class Vitals {
    private final GameUI gui;
    private final Wait wait;
    private final Inv inv;
    private final Act act;

    public Vitals(GameUI gui, Wait wait, Inv inv, Act act) {
        this.gui = gui; this.wait = wait; this.inv = inv; this.act = act;
    }

    /** A meter as the client holds it, 0..1, or -1 if it is not there. */
    public double meter(String name) {
        try {
            IMeter.Meter m = gui.getmeter(name, 0);
            return (m == null) ? -1 : m.a;
        } catch (RuntimeException e) {
            return -1;
        }
    }

    public double energy()  { return meter("nrj"); }
    public double stamina() { return meter("stam"); }

    /** Energy on the game's own scale, so the number here and the number on
     *  screen are the same number. */
    public double energyShown() { return energy() * 10_000; }

    /** Health as a fraction of maximum: how much is gone, whatever took it. */
    public double health() {
        double[] h = hp();
        return (h == null || h[2] <= 0) ? -1 : h[0] / h[2];
    }

    public double maxHealth() {
        double[] h = hp();
        return (h == null) ? -1 : h[2];
    }

    /** Current, hard and maximum health, or null before the tooltip arrives. */
    public static double[] hp() {
        try {
            String tip = IMeter.healthTip();
            if (tip == null) return null;
            int colon = tip.indexOf(':');
            String body = (colon < 0) ? tip : tip.substring(colon + 1);
            String[] parts = body.replaceAll("\\([^)]*\\)", "").trim().split("/");
            if (parts.length < 3) return null;
            // Sparring adds a fourth figure; maximum stays last either way.
            return new double[]{Double.parseDouble(parts[0].trim()),
                                Double.parseDouble(parts[1].trim()),
                                Double.parseDouble(parts[parts.length - 1].trim())};
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Health as the bar shows it, e.g. "154/286". */
    public static String healthShown() {
        double[] h = hp();
        return (h == null) ? "?" : String.format("%.0f/%.0f", h[0], h[2]);
    }

    /**
     * Eat until energy reaches a level, and say what the numbers were.
     *
     * Up to full rather than up to the line, when asked: stopping the moment it
     * is safe again means eating one, working a minute, and eating again, and
     * each interruption costs more than the food does.
     *
     * Eating raises a flower menu, and raising it is not the same as answering
     * it — the version of this that only sent {@code iact} opened a menu nobody
     * chose from and then timed out waiting for energy that was never coming.
     *
     * @return true if any was eaten.
     */
    public boolean eatTo(String foodName, String option, double target)
            throws InterruptedException {
        boolean any = false;
        for (int bite = 0; bite < 20; bite++) {
            if (energy() >= target) break;
            WItem food = inv.first(foodName);
            if (food == null) break;
            double was = energy();
            if (!act.pick(food, option)) break;
            if (!wait.until(() -> energy() > was, 4_000)) break;
            any = true;
        }
        return any;
    }
}
