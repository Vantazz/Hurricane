package haven.automated.bot;

import haven.Astronomy;
import haven.GameUI;

/**
 * What time it is, and what the moon is doing.
 *
 * Half the systems in this game are gated on one or both — fish bite
 * differently by hour and by phase, animals wander at night, plants care about
 * the season — so any bot that records an observation and expects to compare it
 * with another one later needs to record when it was made. That is not a
 * fishing concern; it is the concern of everything that samples the world.
 *
 * <h2>It is already in the client, exactly once</h2>
 *
 * The server sends an {@code astro} message and the client keeps the whole of
 * it in {@link Astronomy}, hanging off {@code glob}. Nothing here computes
 * anything: {@code dt} is the fraction of the day elapsed and {@code mp} the
 * fraction of the lunar cycle, and the eight names the calendar tooltip prints
 * come from {@link Astronomy#phase}. Deriving any of it from wall-clock time
 * would be inventing a second, wrong clock.
 *
 * <h2>Buckets, because an exact time never repeats</h2>
 *
 * A sample taken at 13:42 and one taken at 13:47 are the same conditions, and
 * an atlas keyed on the exact figure would have one reading per key and never
 * be able to answer "what does this spot do in the afternoon". So there is a
 * coarse {@link #daypart()} alongside the exact reading, and observations are
 * grouped by it.
 */
public class Almanac {
    private Almanac() {}

    /** The names the calendar itself prints, in order, so a log written here
     *  and a tooltip read on screen agree. */
    public static final String[] PHASES = Astronomy.phase;

    /** How many parts the day is cut into for grouping observations. */
    public static final String[] DAYPARTS = {
        "Night", "Dawn", "Morning", "Midday", "Afternoon", "Dusk",
    };

    public static Astronomy sky(GameUI gui) {
        try {
            return (gui == null || gui.ui == null || gui.ui.sess == null
                    || gui.ui.sess.glob == null) ? null : gui.ui.sess.glob.ast;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Fraction of the day elapsed, 0..1, or -1 before the first astro message. */
    public static double dayFraction(GameUI gui) {
        Astronomy a = sky(gui);
        return (a == null) ? -1 : a.dt;
    }

    /** Fraction of the lunar cycle, 0..1, or -1. */
    public static double moonFraction(GameUI gui) {
        Astronomy a = sky(gui);
        return (a == null) ? -1 : a.mp;
    }

    /** Which of the eight named phases the moon is in, or -1. */
    public static int moonIndex(GameUI gui) {
        Astronomy a = sky(gui);
        if (a == null) return -1;
        return (int) Math.round(a.mp * PHASES.length) % PHASES.length;
    }

    /** The moon phase by name — "Waxing Gibbous" — or "?". */
    public static String moon(GameUI gui) {
        int i = moonIndex(gui);
        return (i < 0) ? "?" : PHASES[i];
    }

    /** The time as the calendar shows it, "13:42", or "?". */
    public static String clock(GameUI gui) {
        Astronomy a = sky(gui);
        return (a == null) ? "?" : String.format("%02d:%02d", a.hh, a.mm);
    }

    public static boolean night(GameUI gui) {
        Astronomy a = sky(gui);
        return a != null && a.night;
    }

    /**
     * The season by name.
     *
     * Through {@code String.valueOf} on purpose: {@code Astronomy.Season} is
     * package-private, so naming its {@code toString} from out here will not
     * compile even though the value itself is perfectly readable. The names
     * still come from the client's own enum rather than from a copy of the list
     * kept here, which is the part that matters.
     */
    public static String season(GameUI gui) {
        Astronomy a = sky(gui);
        try {
            return (a == null) ? "?" : String.valueOf((Object) a.season());
        } catch (RuntimeException e) {
            return "?";
        }
    }

    /**
     * A coarse part of the day, for grouping observations that were taken at
     * different minutes under the same conditions.
     *
     * The boundaries are the client's own: {@code night} is what the server
     * says rather than a guess about hours, and the daylight span is cut into
     * even parts. An exact hour would be a key that never repeats, which makes
     * an atlas that can be written to and never read.
     */
    public static String daypart(GameUI gui) {
        Astronomy a = sky(gui);
        if (a == null) return "?";
        if (a.night) return DAYPARTS[0];
        int h = a.hh;
        if (h < 8) return DAYPARTS[1];          // Dawn
        if (h < 11) return DAYPARTS[2];         // Morning
        if (h < 14) return DAYPARTS[3];         // Midday
        if (h < 18) return DAYPARTS[4];         // Afternoon
        return DAYPARTS[5];                     // Dusk
    }

    /** Everything at once, for a log line or a debug panel. */
    public static String now(GameUI gui) {
        return clock(gui) + " " + daypart(gui) + ", moon " + moon(gui)
            + ", " + season(gui);
    }
}
