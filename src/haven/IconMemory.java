package haven;

import java.util.*;

/**
 * Which map icons to remember on the map after their object unloads.
 *
 * <h3>Why some icons already persist and most do not</h3>
 *
 * Two entirely different things draw on the map, and only one of them lasts.
 *
 * <ul>
 *   <li>A live {@link GobIcon} is an attribute of a loaded gob. It is drawn
 *       while that gob is in the {@link OCache} and disappears the moment it
 *       unloads. Cave passages are only ever this.</li>
 *   <li>A {@link MapFile.SMarker} is saved in the map file and drawn from the
 *       saved map, so it shows wherever you are. Burrows are these.</li>
 * </ul>
 *
 * Which objects get an SMarker is not the client's decision. Each icon
 * resource carries {@code mm/mark} in its {@code imgc} layer info:
 * {@code 2} means markable and on by default, {@code 1} means markable but
 * off, and anything else -- the default -- means {@link
 * GobIcon.Icon.Markable#UNMARKABLE}. For a markable icon the client puts
 * {@code "m"} in the icon settings it sends up, and the <b>server</b> then
 * sends {@code map-mark}, which becomes the saved SMarker. An unmarkable icon
 * is never offered the choice and the server would never send the message, so
 * no amount of client-side wishing makes a cave passage stick.
 *
 * <h3>What this does instead</h3>
 *
 * Remembers the icons you ask it to, entirely client-side: when a gob carrying
 * a remembered icon is seen, a marker is written into the map file at its
 * position, so it stays after the gob unloads. It costs nothing to be wrong --
 * a marker in the wrong place is a marker you delete -- which is why this can
 * offer every icon rather than only the ones the server blesses.
 */
public class IconMemory {
    /** Icon resource names to remember, as a comma-separated pref. */
    public static final String PREF = "rememberedMapIcons";

    private static Set<String> want = null;

    private static synchronized Set<String> set() {
        if(want == null) {
            want = new HashSet<>();
            String s = Utils.getpref(PREF, "");
            for(String p : s.split(",")) {
                p = p.trim();
                if(!p.isEmpty())
                    want.add(p);
            }
        }
        return(want);
    }

    private static synchronized void save() {
        Utils.setpref(PREF, String.join(",", set()));
    }

    /** Should this icon resource be kept on the map after its object goes? */
    public static synchronized boolean wanted(String resnm) {
        return((resnm != null) && set().contains(resnm));
    }

    public static synchronized void want(String resnm, boolean on) {
        if(resnm == null)
            return;
        if(on)
            set().add(resnm);
        else
            set().remove(resnm);
        save();
    }

    public static synchronized int count() {
        return(set().size());
    }

    public static synchronized void forgetAll() {
        set().clear();
        save();
    }

    /**
     * A stable identity for a remembered marker.
     *
     * SMarkers carry a server-assigned object id. These have no server behind
     * them, so one is derived from the resource and the place instead -- which
     * is also what makes it stable: the same cave mouth seen again derives the
     * same id rather than accumulating a new marker every time it loads. The
     * map file additionally refuses a duplicate at the same resource, segment
     * and tile, so this is belt and braces.
     */
    public static UID idfor(String resnm, long seg, Coord sc) {
        long h = 1125899906842597L;
        for(int i = 0; i < resnm.length(); i++)
            h = (h * 31) + resnm.charAt(i);
        h = (h * 31) + seg;
        h = (h * 31) + sc.x;
        h = (h * 31) + sc.y;
        return(UID.of(h));
    }
}
