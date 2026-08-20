package haven.automated.bot;

import haven.GameUI;
import haven.Gob;
import haven.GobIcon;
import haven.GobIconCategoryList.GobCategory;
import haven.Loading;
import haven.Resource;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The map-icon catalogue: what kinds of thing exist, and which one this is.
 *
 * <h2>Why the icons and not the resource names</h2>
 *
 * A bot that wants to meet one of every tree has to know what "every tree"
 * means, and there is no list of that in this client — except the one the Map
 * Icons settings window is already built from. That window enumerates every icon
 * the client has ever been told about, carries the human name for each, and
 * sorts them into trees, bushes, herbs and the rest. It is the only complete,
 * maintained answer available locally, and it costs nothing to read.
 *
 * The categorisation itself is not repeated here. {@code GobCategory.categorize}
 * is the one reading of "is this a tree", and it now answers about a bare
 * resource name so that a live gob and a settings row go through the same test —
 * two implementations of one question is two answers waiting to disagree.
 *
 * <h2>Identity is the icon resource, not the gob resource</h2>
 *
 * The thing standing in front of you is {@code gfx/terobjs/trees/oak}; the row
 * in the settings window is {@code gfx/terobjs/mm/trees/oak}. Only the second is
 * comparable against the catalogue, and only the catalogue can say how much of
 * the job is left — so a bot keeping a checklist keys it on the icon.
 *
 * A live gob states which icon it is drawn with ({@link GobIcon}), so the
 * translation is read rather than derived from the two names looking similar.
 * Things with no icon at all — a felled log, for instance — have no identity
 * here, and {@link #resOf} answers null rather than guessing one.
 */
public class Icons {
    private Icons() {}

    /** One row of the catalogue: a kind of thing that exists in the world. */
    public static final class Kind {
        /** The icon resource. The identity, and what a checklist is keyed on. */
        public final String res;
        /** What the settings window calls it — "Oak", "Blueberry Bush". */
        public final String label;
        public final GobCategory cat;

        public Kind(String res, String label, GobCategory cat) {
            this.res = res;
            this.label = label;
            this.cat = cat;
        }

        public String toString() { return label + " (" + res + ")"; }
    }

    /**
     * Every kind the client knows about, in the categories asked for.
     *
     * Deduplicated by resource: an icon that enumerates several sub-icons —
     * different states of the same object — is one kind of thing to a bot that
     * wants to meet one of each.
     *
     * @param want which categories to keep, or null for all of them.
     * @return empty if the icon settings have not loaded yet, which happens for
     *         a few seconds after login and is not the same as "the world has
     *         no trees in it".
     */
    public static List<Kind> catalogue(GameUI gui, Set<GobCategory> want) {
        Map<String, Kind> byres = new LinkedHashMap<>();
        GobIcon.Settings conf = (gui == null) ? null : gui.iconconf;
        if (conf == null) return new ArrayList<>();
        Collection<GobIcon.Setting> rows;
        try {
            rows = new ArrayList<>(conf.settings.values());
        } catch (RuntimeException e) {
            return new ArrayList<>();
        }
        for (GobIcon.Setting s : rows) {
            try {
                if (s == null || s.res == null || s.res.name == null) continue;
                GobCategory cat = GobCategory.categorize(s.res.name);
                if (want != null && !want.contains(cat)) continue;
                if (byres.containsKey(s.res.name)) continue;
                byres.put(s.res.name, new Kind(s.res.name, label(s), cat));
            } catch (Loading l) {
            } catch (RuntimeException e) {
            }
        }
        return new ArrayList<>(byres.values());
    }

    /** How many kinds the catalogue holds in one category. */
    public static int count(GameUI gui, GobCategory cat) {
        int n = 0;
        for (Kind k : catalogue(gui, null)) if (k.cat == cat) n++;
        return n;
    }

    /**
     * The icon resource this gob is drawn with on the map, or null.
     *
     * Null covers three different things and none of them is worth separating
     * here: the object has no icon, the icon resource has not finished loading,
     * or the object is still arriving. All three mean "cannot say yet", and a
     * caller that treats them as "not a tree" simply looks again next pass.
     */
    public static String resOf(Gob g) {
        try {
            GobIcon ic = g.getattr(GobIcon.class);
            if (ic == null || ic.res == null) return null;
            Resource res = ic.res.get();
            return (res == null) ? null : res.name;
        } catch (Loading l) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** What category this gob falls in, or {@code OTHER} when it has no icon. */
    public static GobCategory catOf(Gob g) {
        String res = resOf(g);
        return (res == null) ? GobCategory.OTHER : GobCategory.categorize(res);
    }

    /**
     * The name a person would read for this gob's icon.
     *
     * Best-effort and deliberately so: the tooltip layer is a resource load like
     * any other and is not always there the moment it is wanted. A kind is
     * identified by {@link #resOf}; this is only for saying it out loud.
     */
    public static String labelOf(GameUI gui, Gob g) {
        String res = resOf(g);
        if (res == null) return null;
        return labelOf(gui, res);
    }

    public static String labelOf(GameUI gui, String iconRes) {
        if (iconRes == null) return null;
        GobIcon.Settings conf = (gui == null) ? null : gui.iconconf;
        if (conf != null) {
            try {
                for (GobIcon.Setting s : new ArrayList<>(conf.settings.values())) {
                    if (s != null && s.res != null && iconRes.equals(s.res.name))
                        return label(s);
                }
            } catch (Loading l) {
            } catch (RuntimeException e) {
            }
        }
        return shortName(iconRes);
    }

    private static String label(GobIcon.Setting s) {
        try {
            if (s.icon != null) {
                String n = s.icon.name();
                if (n != null && !n.isEmpty() && !"???".equals(n)) return n;
            }
        } catch (Loading l) {
        } catch (RuntimeException e) {
        }
        return shortName(s.res.name);
    }

    public static String shortName(String res) {
        return (res == null) ? "?" : res.substring(res.lastIndexOf('/') + 1);
    }
}
