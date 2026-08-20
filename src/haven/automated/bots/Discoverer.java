package haven.automated.bots;

import haven.Coord;
import haven.Coord2d;
import haven.GameUI;
import haven.Gob;
import haven.GobIconCategoryList.GobCategory;
import haven.Inventory;
import haven.MCache;
import haven.Utils;
import haven.WItem;
import haven.automated.bot.Act;
import haven.automated.bot.Bot;
import haven.automated.bot.Felling;
import haven.automated.bot.Gobs;
import haven.automated.bot.Icons;
import haven.automated.bot.Inv;
import haven.automated.bot.Live;
import haven.automated.bot.Progress;
import haven.automated.bot.Wait;
import haven.automated.world.Anchor;

import java.awt.Color;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Meets one of everything, does everything it can to it, and throws the results
 * away.
 *
 * The game pays learning points for the first sight of an item, so the valuable
 * act is the <em>first</em> raspberry, the first pine bough, the first oak
 * block — and the second of each is worth nothing at all. That inverts what
 * every other bot in this tree is for. A chopper wants many logs from one kind
 * of tree; this wants one of each from many, and having got it, wants the pack
 * empty again so the next first thing has somewhere to go.
 *
 * <h2>The checklist is the map icons</h2>
 *
 * "One of every kind" needs a definition of every kind, and the client already
 * has one: the list the Map Icons settings window is built from, which knows
 * every tree, bush and forageable it has been told about and what each is
 * called. So the ledger is keyed on icon resources ({@link Icons}), progress can
 * honestly be reported as a fraction of a real total, and nothing here carries a
 * hand-written list of species to fall out of date.
 *
 * <h2>The menu is the question, not the answer</h2>
 *
 * What a thing offers is not knowable in advance: it varies with the season,
 * with the tools being carried, and with which of forty kinds of bush this one
 * turned out to be. A bot that guesses a petal name reads silence when the guess
 * is wrong, and silence is indistinguishable from a menu that never came up. So
 * every menu is opened and <em>read</em> ({@link Act.Menu}), the options are
 * written down as facts about that kind, and they are worked through one per
 * visit — which also means the ledger records what was actually offered rather
 * than what somebody expected.
 *
 * One option per visit, not all of them in a row, because most of them change
 * the thing: a picked bush has no berries left, a chopped tree is not there any
 * more. Re-deciding from what is actually in front of us is what lets the job be
 * stopped, restarted, or interrupted by a boar without losing its place.
 *
 * <h2>Felling is deferred, and standing still is the whole of it</h2>
 *
 * The option that fells a tree is taken last, after everything else that tree
 * offers, since afterwards there is no tree to offer it. On a <em>bush</em> the
 * same petal is skipped entirely — it destroys the bush and hands back nothing
 * that picking it had not already given, so it is a swing of the axe for no
 * discovery. Between the chop and
 * the timber landing this issues no movement whatever — see {@link Felling}. The
 * logs it produces are then targets in their own right, keyed on their own
 * resource, so turning one into a block and a board needs no bookkeeping about
 * which tree it came from: the log states what it is.
 *
 * <h2>Efficiency is a direction, not a distance</h2>
 *
 * Walking to the nearest unchecked thing is the wrong rule as soon as the
 * nearest forty things are all oaks. What is worth walking towards is unchecked
 * <em>kinds</em>, so each kind is represented by its closest instance only, and
 * the bearing with the most weight behind it wins. Forty oaks count once.
 */
public class Discoverer extends Bot {

    // ── The dials, all of them readable in the panel ─────────────────────────

    /** Which of the icon catalogue's categories are worth visiting. */
    public final Set<GobCategory> categories =
        EnumSet.of(GobCategory.TREE, GobCategory.BUSHES, GobCategory.HERBS);

    /**
     * The petal that fells a tree, taken after everything else it offers.
     *
     * A guess, and exposed because a mismatch here is silent — the menu simply
     * closes. The panel prints every menu this has read, so correcting it is a
     * glance rather than a run.
     */
    public static String chopOption = "Chop";

    /**
     * Whether the felling petal is worth taking on a <em>bush</em>.
     *
     * It is not. Chopping a bush destroys it and hands back nothing that has not
     * already been had off the same bush by picking it, so it is a swing of the
     * axe, a wait, and a walk to the next one, for no discovery — and it removes
     * the bush that a later season's option would have come from. On a tree the
     * same petal is the whole point, because the log is where the block and the
     * board come from; on a bush there is no log.
     *
     * A field rather than a hard rule, because "hands back nothing" is a claim
     * about the game rather than about this code, and the day it stops being
     * true this should be one tick rather than one rebuild.
     */
    public static boolean chopBushes = false;

    /**
     * Petals never taken.
     *
     * "Every option once" is the job, but a couple of them are not discoveries
     * and one of them is a crime. Kept short and kept public: adding to it is
     * how a surprise gets handled without a rebuild.
     */
    public static final Set<String> avoid = new LinkedHashSet<>(Arrays.asList(
        "Steal", "Invite", "Memorize", "Rename", "Destroy",
        // Neither of these is a discovery. Branches and bark come off every
        // tree in the game, endlessly, and the item is the same item whichever
        // tree it came off — so taking them earns nothing and costs a swing and
        // a walk on every kind met. Listing what a tree DOES offer is hopeless
        // (Chop, Take bough, Pick cone, Pick fruits, Pick berries, and whatever
        // the season adds), so what is written down is what to leave alone.
        "Take branch", "Take bark"));

    /**
     * How many more of a TREE kind to glance at before striking it off.
     *
     * A menu is a snapshot of one moment, and one tree is not its species. An
     * oak bearing nothing today stands next to one that is, so settling the kind
     * on a single reading misses exactly the discovery this job exists for.
     *
     * <b>Trees only.</b> A bush or a forageable offers what it offers — take the
     * one thing that is not the felling petal and it is done. See needsRecheck.
     *
     * <b>And the looks cost nothing.</b> They are not visits: the tree is
     * chopped and left behind as soon as its own options are taken. A
     * right-click raises a menu from wherever the character happens to be
     * standing, so glancing at two more of the same kind already in view is a
     * couple of messages and no movement. See peekOthers.
     */
    public static int recheckTimes = 2;

    /** Stamina to keep above; chopping drains it and a dry character stops
     *  making progress without ever saying so. */
    public double drinkBelow = 0.55;
    /** Below this stamina, felling is not worth attempting. */
    public double minStamina = 0.25;
    /** Energy below this is worth eating about, if there is anything to eat. */
    public double eatBelow = 0.25;
    public double eatTo = 0.60;
    /**
     * What to eat, by item name. Empty means "do not go looking".
     *
     * Deliberately not guessed. Food is fetched from the shared Food mark, and a
     * bot that decides on its own what counts as food eats the seeds.
     */
    public String food = "";

    /** Anything nearer than this is dealt with before walking anywhere, since
     *  picking up what is underfoot costs nothing. */
    public double closeTiles = 10;
    /** How far along a bearing an exploring step walks. */
    public double exploreTiles = 45;
    /** How many kinds' worth of failure before giving up on a kind entirely. */
    public int maxFails = 6;
    /** How long the axe may be idle mid-chop before the tree is given up on.
     *  Longer than the gap between swings, far shorter than the whole timeout. */
    private static final long CHOP_IDLE_MS = 6_000;

    /** How long a felling may take — a big tree with a poor axe is slow. */
    public long chopMs = 180_000;
    /** How long an ordinary option may take to finish. */
    public long actMs = 30_000;
    /**
     * How long to give a menu to come up.
     *
     * This was 2s, on the reasoning that most things answer instantly and the
     * shorter wait keeps the run brisk. That traded the only evidence this bot
     * works from for a little speed, and lost: a menu that arrived a moment
     * late was read as no menu at all, so the kind was struck off and the
     * character walked away mid-answer — looking exactly like a bot that never
     * waits.
     *
     * A slow reply is the normal case at range and under load. Waiting costs
     * seconds; not waiting costs the discovery and writes the wrong thing to the
     * ledger, which then survives the restart.
     */
    public int menuMs = 5_000;

    /** How much longer to watch for a menu that missed its wait, so it cannot
     *  arrive on an empty screen and jam the walk that follows. */
    public int lateMenuMs = 1_500;


    /** How the sector weighting decays with distance, in tiles. Bigger means a
     *  far cluster still pulls; smaller means go to what is close. */
    public double falloffTiles = 25;
    /** Bearings the world is cut into when choosing a direction. */
    public static final int SECTORS = 16;

    // ── What the bot can see, for the panel ──────────────────────────────────

    /** The last menu read, verbatim. The single most useful line here: every
     *  petal name in this job is otherwise a guess. */
    public volatile String lastMenu = "(none yet)";
    /** What it was read from. */
    public volatile String lastMenuOn = "";
    /** What is being aimed at right now. */
    public volatile String target = "";
    /** The bearing chosen, and what was behind the choice. */
    public volatile String heading = "";
    /** Items dropped, options taken, kinds finished. */
    public volatile int dropped = 0, taken = 0, finished = 0;

    /** Item resources that were in the pack when the run began, and are
     *  therefore the player's rather than litter. */
    public final Set<String> keep = new LinkedHashSet<>();

    // ── State ────────────────────────────────────────────────────────────────

    private static final String STORE = "discoverer.txt";

    /**
     * One ledger for the session, shared by the bot and the watcher.
     *
     * Static because the checklist is not the bot's — it is the character's.
     * Things get discovered whether or not a bot is running, and a second copy
     * loaded per bot instance would mean the watcher's observations and the
     * bot's work overwriting each other in the same file.
     */
    private static final Ledger LEDGER = new Ledger();

    /**
     * Loaded on first USE, never from a static initialiser.
     *
     * The path comes from {@code haven.Client.gameDir}, and dataRoot() falls
     * back to {@code user.dir} when that is still null. A static block runs the
     * moment anything touches this class — and the watcher hooks in MapView and
     * FlowerMenu touch it during login, before gameDir is set. So the ledger was
     * read from, and then written to, whatever directory the process happened to
     * start in: saved faithfully every time and gone on the next restart, which
     * is why a session's work came back as 0.
     *
     * Deferring to first use puts it after the client has configured itself, and
     * the load says where it read from so this can never be a mystery again.
     */
    private static volatile boolean loaded = false;

    private static synchronized void ensureLoaded() {
        if (loaded) return;
        loaded = true;
        LEDGER.load();
    }

    private final Ledger ledger = LEDGER;
    private final Set<Long> failed = new HashSet<>();
    private final Progress progress = new Progress();
    private int sector = -1;
    private boolean autoSelectWas = false;
    private boolean saidNoFood = false;
    /** So a topped-out stamina bar is one line, not one per round. */
    private boolean saidThirsty = false;

    public Discoverer(GameUI gui) {
        super(gui, "Discoverer");
    }

    // ── The ledger ───────────────────────────────────────────────────────────

    /**
     * What has been met and what was done to it.
     *
     * Written to disk because the thing it records is permanent: an item
     * discovered stays discovered, so a ledger that resets with the client would
     * send the character back round the whole wood to earn nothing. Keyed on the
     * icon resource for anything with an icon and on the gob resource for
     * anything without — a log has no icon and needs none, since its own
     * resource already says which tree it came off.
     */
    public static final class Entry {
        public final String id;
        public String label = "";
        public String cat = "";
        /** Every petal this kind has ever offered. */
        public final Set<String> seen = new LinkedHashSet<>();
        /** Every petal that has been taken once. */
        public final Set<String> done = new LinkedHashSet<>();
        /** The right-click did the thing with no menu at all — there is nothing
         *  more this kind can be asked. */
        public boolean direct = false;
        /** Times it could not be reached or would not answer. */
        public int fails = 0;
        /** Consecutive looks that offered nothing new. Any surprise resets it. */
        public int rechecks = 0;
        /** A tree of this kind has actually been seen to come down. */
        public boolean felled = false;
        /**
         * Which INSTANCES have already been looked at and offered nothing.
         *
         * Not persisted: gob ids do not survive a session, and this is only
         * about spending the re-checks somewhere useful within one run.
         */
        public final Set<Long> checked = new HashSet<>();
        public boolean gaveUp = false;

        Entry(String id) { this.id = id; }
    }

    public static final class Ledger {
        private final Map<String, Entry> byId = new LinkedHashMap<>();

        public synchronized Entry get(String id) {
            return byId.computeIfAbsent(id, Entry::new);
        }

        public synchronized Entry peek(String id) { return byId.get(id); }

        public synchronized List<Entry> all() { return new ArrayList<>(byId.values()); }

        public synchronized int size() { return byId.size(); }

        /** Kinds with nothing left to try. */
        public synchronized int done() {
            int n = 0;
            for (Entry e : byId.values()) if (settled(e)) n++;
            return n;
        }

        /**
         * Chop was recorded as done by runs that never felled anything.
         *
         * Until the felling contract was fixed, a tree abandoned because an
         * animal came near — or one whose axe simply stopped — was written down
         * as chopped. That kind then had no log, no boards and no blocks, and
         * was never revisited, which is the most expensive thing that can be
         * wrong in this ledger.
         *
         * Nothing can tell a real felling from a false one after the fact, so
         * any tree kind not carrying the marker an actual fell writes has its
         * chop un-ticked. One tree per species, once.
         */
        private void repairChops() {
            int fixed = 0, kept = 0, restored = 0;
            for (Entry e : byId.values()) {
                if (!"tree".equals(e.cat) || e.felled) continue;
                // Evidence beats suspicion, and the evidence is already here.
                //
                // A tree that really came down left a LOG, and a log that was
                // worked has its own entry in this same ledger. So a species
                // with its log recorded was genuinely felled, whatever the
                // missing marker suggests — the marker is simply newer than the
                // run that did the work.
                //
                // The first version of this un-ticked every tree kind without a
                // marker, which was all of them, and threw away ten species'
                // worth of real progress to catch the few that were false.
                if (sawLogOf(e)) {
                    // Proven felled — and PUT BACK if an earlier, blunter
                    // version of this repair already took it away. That pass
                    // un-ticked every tree kind for want of a marker that did
                    // not exist yet, discarding ten species that had plainly
                    // been felled: their logs are recorded three lines further
                    // down the same file.
                    e.felled = true;
                    if (e.done.add(chopOption)) restored++;
                    // And it counts as settled again.
                    //
                    // The re-check requirement is newer than this work. Leaving
                    // the count at zero means a species that has been felled,
                    // logged, boarded and blocked still reads as unfinished —
                    // which is why the tree tally stayed at 0 after the restore.
                    if (e.rechecks < recheckTimes) e.rechecks = recheckTimes;
                    kept++;
                    continue;
                }
                if (e.done.remove(chopOption)) { e.rechecks = 0; fixed++; }
            }
            if (fixed > 0 || kept > 0) {
                System.err.println("Discoverer: " + kept + " tree kind(s) proven "
                                   + "felled by their logs (" + restored
                                   + " restored); un-ticked Chop on " + fixed
                                   + " never seen to fall.");
                save();
            }
        }

        /** Is this tree species' log recorded as having been worked? */
        private boolean sawLogOf(Entry tree) {
            String species = Icons.shortName(tree.id);
            if (species == null || species.isEmpty()) return false;
            String want = species.toLowerCase() + "log";
            for (Entry x : byId.values()) {
                if (!"log".equals(x.cat)) continue;
                String n = Icons.shortName(x.id);
                if (n != null && n.toLowerCase().equals(want)) return true;
            }
            return false;
        }

        public synchronized void load() {
            File f = Anchor.dataFile(STORE);
            System.err.println("Discoverer: ledger is " + f.getAbsolutePath()
                               + (f.isFile() ? "" : " (does not exist yet)"));
            if (!f.isFile()) return;
            try (BufferedReader r = new BufferedReader(new FileReader(f))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String[] p = line.split("\t", -1);
                    if (p.length >= 2 && "item".equals(p[0])) {
                        haveSeenItems.add(p[1]);
                        continue;
                    }
                    if (p.length < 6) continue;
                    Entry e = get(p[0]);
                    e.cat = p[1];
                    e.direct = p[2].contains("d");
                    e.felled = p[2].contains("c");
                    e.label = p[3];
                    split(p[4], e.seen);
                    split(p[5], e.done);
                    if (p.length > 6) {
                        try {
                            e.rechecks = Integer.parseInt(p[6].trim());
                        } catch (NumberFormatException ignored) {
                        }
                    }
                }
            } catch (Exception e) {
                System.err.println("Discoverer: couldn't read the ledger: " + e);
            }
            repairChops();
        }

        public synchronized void save() {
            try (PrintWriter w = new PrintWriter(Anchor.dataFile(STORE))) {
                for (Entry e : byId.values()) {
                    // Deliberately NOT gaveUp.
                    //
                    // Having given up is a fact about this patch of ground —
                    // six of them stood across a river — and not about the
                    // world. Written down it would follow the character
                    // everywhere, so the one kind that happens to grow on an
                    // island is never attempted again anywhere. It costs a few
                    // wasted walks to re-learn and it cannot go permanently
                    // wrong, which is the right way round.
                    w.println(e.id + "\t" + e.cat + "\t"
                              + (e.direct ? "d" : "-") + (e.felled ? "c" : "-") + "\t"
                              + e.label + "\t" + join(e.seen) + "\t" + join(e.done)
                              + "\t" + e.rechecks);
                }
                // The items actually gained, which is what the points were for.
                for (String item : haveSeenItems) w.println("item\t" + item);
            } catch (Exception e) {
                System.err.println("Discoverer: couldn't write the ledger: " + e);
            }
        }

        public synchronized void forget() {
            byId.clear();
            save();
        }

        private void split(String s, Set<String> into) {
            if (s == null || s.isEmpty()) return;
            for (String x : s.split("\\|")) if (!x.isEmpty()) into.add(x);
        }

        private String join(Collection<String> c) { return String.join("|", c); }
    }

    public Ledger ledger() { return ledger; }

    // ── Watching the player ──────────────────────────────────────────────────

    /**
     * The checklist belongs to the character, not to the bot.
     *
     * A berry picked by hand is discovered exactly as thoroughly as one picked
     * by the bot, and a run that afterwards walks across the map to pick the
     * same berry has wasted the trip. So the same two things the bot records —
     * what a kind offered, and what was taken from it — are recorded whenever
     * the PLAYER does them, with nothing running.
     *
     * Two signals, and neither exists on its own. The click says which object;
     * the menu says what it offered and what was chosen. They arrive separately
     * and moments apart, so the click is remembered just long enough for the
     * answer to catch up with it.
     */
    private static volatile String clickedId = null, clickedCat = null, clickedLabel = null;
    private static volatile long clickedAt = 0;
    /** Longer and an unrelated menu would be filed against a stale object. */
    private static final long CLICK_WINDOW_MS = 3_000;

    /**
     * Nothing here may block, and nothing here may throw.
     *
     * Both hooks are called from the UI thread — one from the map's click
     * handler, one from FlowerMenu.choose. Anything slow on that thread is a
     * frozen client, and anything thrown from it takes the frame down. The
     * first version read the whole icon-settings map for a label and, on the
     * menu side, loaded and rewrote the ledger from disk. Either is enough to
     * hang the game on a right-click.
     *
     * So the hooks now do the least possible — read a couple of fields — and
     * hand the rest to a worker. A discovery recorded a few milliseconds late
     * costs nothing; a client that stops does.
     */
    private static final java.util.concurrent.BlockingQueue<Runnable> WORK =
        new java.util.concurrent.LinkedBlockingQueue<>(256);
    private static Thread worker = null;

    private static synchronized void later(Runnable r) {
        if (worker == null) {
            worker = new Thread(() -> {
                while (true) {
                    try {
                        WORK.take().run();
                    } catch (InterruptedException e) {
                        return;
                    } catch (Throwable t) {
                        // A watcher must never be able to stop itself.
                    }
                }
            }, "Discoverer watcher");
            worker.setDaemon(true);
            worker.start();
        }
        WORK.offer(r);                                  // dropped if swamped
    }

    /** Called when a gob is right-clicked, by anybody. */
    public static void noteClick(GameUI gui, Gob g) {
        try {
            if (gui == null || g == null) return;
            String icon = Icons.resOf(g);
            String rn = Gobs.name(g);
            String id = null;
            if (icon != null && WATCHED.contains(GobCategory.categorize(icon))) id = icon;
            else if (Felling.isLog(rn)) id = rn;
            if (id == null) { clickedId = null; return; }
            clickedId = id;
            clickedAt = System.currentTimeMillis();
            // The label walks the icon settings — thousands of rows — so it is
            // not done on the click. Cheap fallback now, corrected later.
            clickedLabel = Icons.shortName(id);
            clickedCat = catOf(g, id);
            final String fid = id;
            later(() -> {
                String l = Felling.isLog(fid) ? Icons.shortName(fid)
                                              : Icons.labelOf(gui, fid);
                if (l != null) clickedLabel = l;
            });
        } catch (RuntimeException e) {
            clickedId = null;
        }
    }

    /** Called when a flower menu is answered, by anybody. */
    public static void noteChoice(String[] options, String chosen) {
        // Never our own. The bot records what it did through afterAction, with
        // the gob it actually acted on; crediting it again here would attach it
        // to whatever the PLAYER last clicked, which is a different kind.
        if (Act.ownAnswer()) return;
        String id = clickedId;
        if (id == null || System.currentTimeMillis() - clickedAt > CLICK_WINDOW_MS) return;
        // One click accounts for one menu. Without this a single right-click
        // keeps claiming every menu answered in the next few seconds.
        clickedId = null;
        final String[] opts = (options == null) ? new String[0] : options.clone();
        final String took = chosen, cat = clickedCat, label = clickedLabel;
        later(() -> record(id, cat, label, opts, took));
    }

    /** Off the UI thread: the load, the merge and the save all live here. */
    private static void record(String id, String cat, String label,
                               String[] options, String chosen) {
        ensureLoaded();
        synchronized (LEDGER) {
            Entry e = LEDGER.get(id);
            if (e.cat.isEmpty()) e.cat = (cat == null) ? "other" : cat;
            if (e.label.isEmpty() && label != null) e.label = label;
            boolean änd = false;
            if (options != null) {
                for (String o : options) if (o != null) änd |= e.seen.add(o);
            }
            if (chosen != null) änd |= e.done.add(chosen);
            // Somebody found something this kind had not offered before, so the
            // evidence that it is finished is out of date.
            if (änd) e.rechecks = 0;
            if (änd) saveLater();
        }
    }

    /**
     * Write the ledger without making anybody wait for the disk.
     *
     * This is reached from {@code FlowerMenu.choose}, which runs on the UI
     * thread when the player answers a menu — and a file write on that thread
     * stops the client. On the bot's thread it is no better: it would sit
     * between choosing a petal and getting on with the job.
     *
     * A daemon of its own, and only one in flight, since the point is to
     * persist eventually rather than promptly.
     */
    private static volatile boolean saving = false;

    private static void saveLater() {
        if (saving) return;
        saving = true;
        Thread t = new Thread(() -> {
            try {
                LEDGER.save();
            } finally {
                saving = false;
            }
        }, "Discoverer ledger");
        t.setDaemon(true);
        t.start();
    }

    /** The categories the watcher bothers with; the bot's own set is per-run. */
    private static final Set<GobCategory> WATCHED =
        EnumSet.of(GobCategory.TREE, GobCategory.BUSHES, GobCategory.HERBS);

    /** Static twin of categoryOf, for the watcher. */
    private static String catOf(Gob g, String id) {
        if (Felling.isLog(id)) return "log";
        String rn = Gobs.name(g);
        if (rn != null) {
            if (rn.contains("/bushes/")) return "bush";
            if (Felling.isTree(rn)) return "tree";
        }
        switch (GobCategory.categorize(id)) {
            case TREE:   return "tree";
            case BUSHES: return "bush";
            case HERBS:  return "forageable";
            default:     return "other";
        }
    }

    /** Is there anything left to try on this kind? */
    public static boolean settled(Entry e) {
        if (e == null) return false;
        if (e.gaveUp || e.direct) return true;
        if (e.seen.isEmpty()) return false;             // never met it
        if (!left(e).isEmpty()) return false;
        // Nothing left to take is not the same as nothing left to find — but
        // only for the kinds where that is actually true. See needsRecheck.
        return !needsRecheck(e) || e.rechecks >= recheckTimes;
    }

    /**
     * Is a second and third opinion worth having about this kind?
     *
     * Only for trees. A tree is a big thing that carries different things at
     * different times — a cone, a samara, fruit — and two oaks side by side can
     * genuinely differ, so one reading is thin evidence.
     *
     * A bush or a forageable is not like that. It offers what it offers; take
     * the one thing that is not the felling petal and there is nothing further
     * to learn from staring at its neighbours. Glancing at them anyway is two
     * wasted messages per kind and a slower run for no discoveries.
     */
    private static boolean needsRecheck(Entry e) {
        return e != null && "tree".equals(e.cat);
    }

    /** The petals this kind has offered and not yet had taken. */
    public static List<String> left(Entry e) {
        List<String> out = new ArrayList<>();
        if (e == null) return out;
        for (String o : e.seen) {
            if (e.done.contains(o)) continue;
            if (avoided(o, e.cat)) continue;
            out.add(o);
        }
        return out;
    }

    /**
     * Is this petal one we never take?
     *
     * The category matters, and only for one case: the same word means
     * something worth doing on a tree and nothing at all on a bush. Asked here
     * rather than at the point of choosing, so that {@link #left} agrees — a
     * petal skipped when choosing but still counted as outstanding is a kind
     * that can never settle, and the target chooser walks back to it for ever.
     */
    private static boolean avoided(String option, String cat) {
        if (!chopBushes && "bush".equals(cat) && option.equalsIgnoreCase(chopOption))
            return true;
        for (String a : avoid) if (a.equalsIgnoreCase(option)) return true;
        return false;
    }

    // ── Identity ─────────────────────────────────────────────────────────────

    /**
     * What kind of thing this is, in the ledger's terms, or null if it is not
     * this job's business.
     *
     * Two sources and they do not overlap. Anything the map draws an icon for is
     * identified by that icon, which is what lines it up with the catalogue.
     * A log has no icon and is identified by its own resource — which is the
     * better identity anyway, since what a log can be turned into is a property
     * of the log rather than of the tree it fell off.
     */
    private String identity(Gob g) {
        String icon = Icons.resOf(g);
        if (icon != null && categories.contains(GobCategory.categorize(icon))) return icon;
        String rn = Gobs.name(g);
        if (Felling.isLog(rn)) return rn;
        return null;
    }

    /**
     * What kind of thing this is — asking the OBJECT before asking its icon.
     *
     * The icon says "bush" only when it is filed under {@code mm/bushes/}, and
     * plenty of bushes are not: their icon sits under the herbs or the leftover
     * category, so this answered "forageable" or "other" for them. Everything
     * downstream then behaved accordingly — and the one thing that hangs off
     * this answer is the rule that stops the felling petal being taken on a
     * bush. Which is why bushes were being chopped with the guard sitting right
     * there, working, and never consulted.
     *
     * The gob's own resource is the direct evidence and it is in our hand:
     * {@code gfx/terobjs/bushes/...} is a bush whatever the map draws over it.
     * The icon is still the fallback, and still what the CHECKLIST is keyed on
     * — this decides only what may be done to the thing.
     */
    private String categoryOf(Gob g, String id) {
        if (Felling.isLog(id)) return "log";
        String rn = Gobs.name(g);
        if (rn != null) {
            if (rn.contains("/bushes/")) return "bush";
            if (Felling.isTree(rn)) return "tree";
        }
        switch (GobCategory.categorize(id)) {
            case TREE:   return "tree";
            case BUSHES: return "bush";
            case HERBS:  return "forageable";
            default:     return "other";
        }
    }

    private String labelOf(Gob g, String id) {
        if (Felling.isLog(id)) return Icons.shortName(id);
        String l = Icons.labelOf(gui, id);
        return (l == null) ? Icons.shortName(id) : l;
    }

    // ── The run ──────────────────────────────────────────────────────────────

    public void run() {
        trace("run()");
        rig();
        ensureLoaded();
        seedKeep();

        // Nothing else gets to answer a menu while this is running.
        //
        // The player's own auto-select fires the instant a menu is added, before
        // anything has read it — which for a bot whose entire method is reading
        // menus turns every interaction into "an option was taken and we cannot
        // say which". The live flag only; the stored preference is untouched and
        // comes back on the way out.
        autoSelectWas = Act.autoSelect();
        Act.autoSelect(false);

        say("starting — " + ledger.done() + " of " + ledger.size()
            + " kinds settled, " + catalogueLine() + ".", Color.WHITE);

        try {
            while (!stopping() && !Thread.interrupted()) {
                check();
                if (safe.fleeIfNeeded()) continue;

                // Hands and pack first. Anything else works around a state that
                // is going to spoil the next interaction anyway.
                if (act.armed() && !Act.holdingLoad(gui)) Act.clearCursor(gui);
                // And never carry a flower menu into the next round.
                //
                // An open menu grabs the mouse and the keyboard, so every click
                // the walker issues afterwards is swallowed and the character
                // stands still while the route is replanned around somebody who
                // never left — the same stall an armed cursor causes, from a
                // different direction. Cancelling at the point one is RAISED is
                // not enough: any path that leaves the visit early, an
                // interrupt mid-glance, a menu the server put up by itself, all
                // leave one hanging with nothing to close it. Here it is closed
                // once per round whatever left it open.
                if (act.menu() != null) {
                    trace("a flower menu was left open — closing it");
                    act.clearMenu();
                }
                if (litter() > 0) { dropLitter(); continue; }

                if (!upkeep()) break;

                Gob t = nextTarget();
                if (t != null) {
                    visit(t);
                    ledger.save();
                    if (!progress.saw(shape())) {
                        fail("nothing has changed for " + progress.idleRounds()
                             + " rounds — " + stuckOn());
                        break;
                    }
                    continue;
                }

                // Nothing unchecked anywhere in sight. Whatever is left is
                // ground nobody has looked at.
                if (!explore()) {
                    say("nothing unchecked left within reach — " + ledger.done()
                        + " of " + ledger.size() + " kinds settled, " + taken
                        + " options taken, " + dropped + " items dropped.",
                        Color.GREEN);
                    break;
                }
            }
        } catch (InterruptedException e) {
            status("Stopped.");
        } catch (Throwable t) {
            gui.error("Discoverer: " + t);
            t.printStackTrace();
        } finally {
            Act.autoSelect(autoSelectWas);
            act.clearMenu();
            ledger.save();
        }
        say("stopped — " + taken + " options taken, " + finished
            + " kinds finished, " + dropped + " items dropped.", Color.WHITE);
    }

    /** Everything that would change if a round had achieved anything. */
    private String shape() {
        Coord t = Gobs.hereTile(gui);
        return ledger.done() + "/" + ledger.size() + ":" + taken + ":" + dropped
            + ":" + ((t == null) ? "?" : (t.x / 8) + "," + (t.y / 8));
    }

    private String stuckOn() {
        return "target " + target + ", last menu on " + lastMenuOn
            + " was [" + lastMenu + "]";
    }

    public String catalogueLine() {
        int trees = Icons.count(gui, GobCategory.TREE);
        int bushes = Icons.count(gui, GobCategory.BUSHES);
        int herbs = Icons.count(gui, GobCategory.HERBS);
        return "the icon list knows " + trees + " trees, " + bushes
            + " bushes, " + herbs + " forageables";
    }

    // ── Upkeep ───────────────────────────────────────────────────────────────

    /**
     * Where the work was, before an errand took us away from it.
     *
     * An anchor rather than a coordinate, because the errand routinely crosses
     * a level and no coordinate survives that.
     */
    private Anchor workSpot = null;

    /** Mark where we are standing, so the errand can be walked back from. */
    private Anchor markHere() {
        try {
            Coord t = Gobs.hereTile(gui);
            return (t == null) ? null : Anchor.of(gui, "work", t, t.add(1, 1));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Go back to where the work was.
     *
     * The water is down a cave and the trees are not. Nothing sent the
     * character back up: the errand ended wherever it ended, the target search
     * found no trees — correctly, there are none underground — and the explorer
     * set off along a bearing looking for forest in a tunnel.
     *
     * The bot knows perfectly well where it was standing a minute ago. Being
     * somewhere else is a fact about the errand, not a new place to work from.
     */
    private void backToWork(Anchor from) throws InterruptedException {
        if (from == null) return;
        haven.Area here = from.tiles(gui);
        if (here != null) {
            Coord2d c = from.centre(gui), me = here();
            if (me != null && c != null
                && me.dist(c) < RETURN_TILES * MCache.tilesz.x) return;
        }
        status("Back to where I was working...");
        note = "returning";
        if (!goTo(from) && from.tiles(gui) == null)
            warn("couldn't get back to where I was working — carrying on from here.");
    }

    /** Near enough to the old spot not to bother walking back. */
    private static final double RETURN_TILES = 20;

    /** @return false to end the run. */
    private boolean upkeep() throws InterruptedException {
        // Remembered before anything can carry us off. Only replaced while we
        // are somewhere worth coming back to — an errand's own destination is
        // not.
        if (vitals.stamina() >= drinkBelow) workSpot = markHere();
        Anchor was = workSpot;
        if (!drinkIfNeeded(drinkBelow)) {
            // Failing to top up is not failing to work.
            //
            // Stopping the whole run on this was wrong, and it stopped the bot
            // dead with 42% stamina and full waterskins — plenty to chop with.
            // "Could not reach the drinkBelow target" covers everything from an
            // unreachable well to simply being unable to drink any more, and
            // most of those are fine to carry on through.
            //
            // The floor is the thing that actually matters, and it is the
            // original rule: below minStamina nothing gets done, so say so and
            // stop. Above it, warn once and work.
            if (vitals.stamina() < minStamina) {
                fail(String.format("stamina is %.0f%% and I can't get it up — "
                                   + "check the Water mark and what I'm carrying.",
                                   vitals.stamina() * 100));
                return false;
            }
            if (!saidThirsty) {
                saidThirsty = true;
                warn(String.format("couldn't get stamina above %.0f%% (it is "
                                   + "%.0f%%) — carrying on anyway.",
                                   drinkBelow * 100, vitals.stamina() * 100));
            }
        } else {
            saidThirsty = false;
        }
        eatIfAble();
        // Whatever the errands did with us, the job is where it was.
        backToWork(was);
        return true;
    }

    /**
     * Eat, if there is anything to eat and anyone has said what.
     *
     * Best-effort on purpose. Energy is not what stops this job — a hungry
     * character still forages — so a missing Food mark is worth one line and not
     * worth ending a run over. It says so once rather than every round.
     */
    private void eatIfAble() throws InterruptedException {
        double nrj = vitals.energy();
        if (nrj < 0 || nrj >= eatBelow) return;
        if (food == null || food.trim().isEmpty()) {
            if (!saidNoFood) {
                saidNoFood = true;
                warn(String.format("energy is %.0f%% and no food is configured — "
                                   + "name one in the panel to have it eaten.",
                                   nrj * 10_000));
            }
            return;
        }
        note = "eating";
        if (vitals.eatTo(food, eatOption, eatTo)) return;
        if (!eatFromStores(food, eatTo) && !saidNoFood) {
            saidNoFood = true;
            warn("couldn't get any " + food + " — is a Food area marked?");
        }
    }

    // ── Keeping the pack empty ───────────────────────────────────────────────

    /**
     * Whatever is already carried is the player's, not litter.
     *
     * The job drops everything it picks up, and "everything" has to exclude the
     * axe, the waterskins and the day's lunch. Nothing here can tell one from
     * the other by looking, and a guessed list of tools is a list that is wrong
     * the first time somebody carries something unusual. What it can tell is
     * <em>when</em>: anything in the pack before the first interaction was not
     * picked up by this bot. That is exact, needs no list, and is printed in the
     * panel so it can be checked at a glance.
     */
    private void seedKeep() {
        keep.clear();
        Inventory bag = gui.maininv;
        if (bag == null) return;
        try {
            for (WItem w : bag.getAllItems()) {
                String res = Inv.resOf(w);
                if (res != null) keep.add(res);
            }
        } catch (RuntimeException e) {
        }
        trace("seedKeep -> keeping " + keep.size() + " kinds: " + keep);
    }

    /**
     * Every item ever actually seen, by name.
     *
     * The points are paid for the first sight of an ITEM, and an item is not an
     * option. The same "Pick berries" on two kinds of bush gives two different
     * berries; two kinds of tree can hand back the same board. What an option
     * yields is only knowable by taking it once — so this is the record of what
     * was really gained, as against what was merely attempted.
     *
     * Written to the ledger, so a restart does not send the character out for a
     * second raspberry.
     */
    public static final Set<String> haveSeenItems = new LinkedHashSet<>();

    /** Note everything carried as seen, before it is thrown away. */
    private void noteItems() {
        Inventory bag = gui.maininv;
        if (bag == null) return;
        try {
            boolean fresh = false;
            for (WItem w : bag.getAllItems()) {
                String n = Inv.nameOf(w);
                if (n == null) continue;
                String res = Inv.resOf(w);
                if (res != null && keep.contains(res)) continue;
                if (haveSeenItems.add(n)) {
                    fresh = true;
                    tell("first " + n + " — that is the point of all this.");
                }
            }
            if (fresh) ledger.save();
        } catch (RuntimeException e) {
        }
    }

    /** How many things in the pack are ours to throw away. */
    public int litter() {
        Inventory bag = gui.maininv;
        if (bag == null) return 0;
        int n = 0;
        try {
            for (WItem w : bag.getAllItems()) {
                String res = Inv.resOf(w);
                if (res != null && !keep.contains(res)) n++;
            }
        } catch (RuntimeException e) {
        }
        return n;
    }

    /**
     * Throw away everything this job produced.
     *
     * One at a time and each one confirmed gone, because sending N drops and
     * checking the total once cannot tell "still in flight" from "never
     * happened" — and a pack that quietly stays full stops the next discovery
     * from having anywhere to land.
     */
    /**
     * Drop until the pack stops getting smaller.
     *
     * One pass is not enough: a stack is one widget and drops one at a time, so
     * a sweep over a snapshot leaves the rest of the stack behind and the pack
     * looks like it refused to empty. Counting is the test — while the number
     * keeps falling there is more to do, and when it stops falling there is
     * nothing further this can achieve.
     */
    public void dropAll() throws InterruptedException {
        for (int pass = 0; pass < 12; pass++) {
            int before = packCount();
            dropLitter();
            if (packCount() >= before) return;
        }
    }

    public void dropLitter() throws InterruptedException {
        Inventory bag = gui.maininv;
        if (bag == null) return;
        // What it was, before it stops existing. The drop is housekeeping; this
        // line is the job.
        noteItems();
        note = "dropping";
        List<WItem> items;
        try {
            items = new ArrayList<>(bag.getAllItems());
        } catch (RuntimeException e) {
            return;
        }
        for (WItem w : items) {
            check();
            String res = Inv.resOf(w);
            if (res == null || keep.contains(res)) continue;
            String name = Inv.nameOf(w);
            final WItem it = w;
            w.item.wdgmsg("drop", Coord.z);
            if (wait.until(() -> !has(bag, it), 2_000)) {
                dropped++;
                trace("dropped " + name + " (" + res + ")");
            } else {
                warn("couldn't drop " + name + " — is item-dropping blocked here?");
                return;
            }
        }
    }

    private static boolean has(Inventory bag, WItem w) {
        try {
            return bag.getAllItems().contains(w);
        } catch (RuntimeException e) {
            return false;
        }
    }

    // ── Choosing where to go ─────────────────────────────────────────────────

    /**
     * Every unsettled kind in sight, represented by its nearest instance.
     *
     * One per kind, and that is the whole point. Forty oaks in one direction is
     * one tick on the checklist, and a bot that scores directions by counting
     * objects walks into the middle of them every time. What is worth walking
     * towards is unchecked <em>kinds</em>.
     */
    private Map<String, Gob> reps() {
        Map<String, Gob> out = new LinkedHashMap<>();
        Coord2d me = here();
        if (me == null) return out;
        for (Gob g : Utils.getAllGobs(gui)) {
            if (failed.contains(g.id)) continue;
            if (g.rc == null) continue;
            String id = identity(g);
            if (id == null) continue;
            Entry e = ledger.peek(id);
            if (e != null && settled(e)) continue;
            // Nothing left to DO, only left to look at? Then it is not worth a
            // walk. The re-checks are glances taken from wherever we already
            // are (peekOthers); treating a kind that merely needs looking at as
            // a destination is what had the bot trekking from tree to tree
            // reading menus and taking nothing.
            if (e != null && left(e).isEmpty()) continue;
            Gob prev = out.get(id);
            if (prev == null || better(e, g, prev, me)) out.put(id, g);
        }
        return out;
    }

    /**
     * Is {@code g} a better instance of this kind to visit than {@code prev}?
     *
     * Nearest, except while the kind is being re-checked — then an instance
     * that has not been looked at yet beats one that has, however much further
     * away it is.
     *
     * This is the whole value of the re-checks. Reading the same tree's menu
     * three times in ten seconds returns the same three lines; the run is over
     * in an hour and a half, so nothing about the world will have changed in
     * between. What genuinely differs on that timescale is one tree against
     * another of the same species — one bearing fruit and its neighbour bare.
     * So the second and third looks are spent on a second and third TREE, which
     * is the only way the count can catch anything.
     */
    private boolean better(Entry e, Gob g, Gob prev, Coord2d me) {
        return g.rc.dist(me) < prev.rc.dist(me);
    }

    /**
     * The next thing to walk to.
     *
     * Anything close enough to be free is taken first — a bearing is an argument
     * about where to spend a walk, and something ten tiles away costs no walk
     * worth arguing over. Otherwise the surroundings are cut into bearings, each
     * unchecked kind adds its weight to the one it lies in, and the heaviest
     * wins; within it, the nearest.
     */
    private Gob nextTarget() {
        Coord2d me = here();
        Map<String, Gob> reps = reps();
        if (me == null || reps.isEmpty()) { target = ""; heading = ""; return null; }

        Gob near = null;
        double nearD = closeTiles * MCache.tilesz.x;
        for (Gob g : reps.values()) {
            double d = g.rc.dist(me);
            if (d < nearD) { nearD = d; near = g; }
        }
        if (near != null) {
            heading = "underfoot";
            return describe(near);
        }

        double[] score = new double[SECTORS];
        for (Gob g : reps.values()) {
            double tiles = g.rc.dist(me) / MCache.tilesz.x;
            score[sectorOf(me, g.rc)] += weight(g) / (1 + (tiles / falloffTiles));
        }
        // A hair of preference for the way we are already going, so two
        // near-equal bearings cannot swap the target back and forth every round.
        if (sector >= 0) score[sector] *= 1.15;

        int best = 0;
        for (int i = 1; i < SECTORS; i++) if (score[i] > score[best]) best = i;
        sector = best;

        Gob pick = null;
        double bestD = Double.MAX_VALUE;
        int inSector = 0;
        for (Gob g : reps.values()) {
            if (sectorOf(me, g.rc) != best) continue;
            inSector++;
            double d = g.rc.dist(me);
            if (d < bestD) { bestD = d; pick = g; }
        }
        if (pick == null) {                             // stickiness emptied it
            sector = -1;
            for (Gob g : reps.values()) {
                double d = g.rc.dist(me);
                if (d < bestD) { bestD = d; pick = g; }
            }
        }
        heading = String.format("%.0f°, %d of %d unchecked kinds that way "
                                + "(weight %.2f)", bearing(best), inSector,
                                reps.size(), score[best]);
        return describe(pick);
    }

    private Gob describe(Gob g) {
        if (g == null) { target = ""; return null; }
        String id = identity(g);
        Coord2d me = here();
        target = labelOf(g, id)
            + ((me == null) ? "" : String.format(" (%.0f tiles)",
                                                 g.rc.dist(me) / MCache.tilesz.x));
        return g;
    }

    /** A kind nobody has ever touched is worth more than one with a petal
     *  left over, because the first is where the unseen items are. */
    private double weight(Gob g) {
        Entry e = ledger.peek(identity(g));
        return (e == null || e.seen.isEmpty()) ? 2.0 : 1.0;
    }

    private int sectorOf(Coord2d from, Coord2d to) {
        double a = Math.atan2(to.y - from.y, to.x - from.x);
        int s = (int) Math.floor(((a + (2 * Math.PI)) % (2 * Math.PI))
                                 / (2 * Math.PI / SECTORS));
        return Math.max(0, Math.min(SECTORS - 1, s));
    }

    private static double bearing(int sector) {
        return (sector + 0.5) * (360.0 / SECTORS);
    }

    /**
     * Go and look at ground nobody has looked at.
     *
     * Only reached when nothing unchecked is loaded at all, so there is no
     * evidence to steer by and the honest thing is to keep going the way we were
     * and see what streams in. A walk that will not go rotates the bearing
     * rather than reporting failure — a cliff is a fact about one direction.
     *
     * @return false when every bearing has been refused, which is a real answer:
     *         somewhere enclosed, or nowhere left to go.
     */
    private boolean explore() throws InterruptedException {
        Coord2d me = here();
        if (me == null) return false;
        note = "exploring";
        if (sector < 0) sector = (int) (Math.random() * SECTORS);
        for (int i = 0; i < SECTORS; i++) {
            check();
            int s = (sector + i) % SECTORS;
            double ang = Math.toRadians(bearing(s));
            final Coord2d to = me.add(Coord2d.sc(ang, exploreTiles * MCache.tilesz.x));
            heading = String.format("exploring %.0f°", bearing(s));
            status(String.format("Nothing unchecked in sight — looking %.0f°"
                                 + " for more.", bearing(s)));
            if (walkTo(() -> to, 6)) { sector = s; return true; }
            // Something new may have streamed in on the way, which is the
            // point; stop wandering and go and look at it.
            if (!reps().isEmpty()) { sector = s; return true; }
        }
        return false;
    }

    // ── Doing something to one thing ─────────────────────────────────────────

    /**
     * Take exactly one of the options this thing offers.
     *
     * One, not all of them: most options change the thing — a picked bush has no
     * berries, a felled tree is not there — so the second choice of a batch
     * would be made against a world the first one invalidated. Coming back round
     * the main loop re-reads what is actually in front of us, which is also what
     * makes the job restartable from any state.
     */
    private void visit(Gob g) throws InterruptedException {
        long id = g.id;
        String ident = identity(g);
        if (ident == null) return;
        Entry e = ledger.get(ident);
        e.cat = categoryOf(g, ident);
        e.label = labelOf(g, ident);

        note = "walking to a " + e.label;
        status("Walking to a " + e.label + "...");
        if (!walkBeside(g)) {
            failed.add(id);
            if (++e.fails >= maxFails) {
                e.gaveUp = true;
                warn("giving up on " + e.label + " — " + e.fails
                     + " of them could not be reached.");
            } else {
                warn("couldn't get to a " + e.label + " — trying another.");
            }
            return;
        }
        Gob now = gob(id);
        if (now == null) return;                        // somebody else got it

        note = "reading the menu on a " + e.label;
        // Read before clicking, so "no menu" can be told from "nothing at all".
        int before = packCount();
        Act.Menu m = act.open(now, menuMs);
        if (m == null) {
            // It may still be coming. Do not walk away and leave it to land on
            // an empty screen and jam the next walk.
            Act.clearMenuSoon(gui, lateMenuMs);
            lastMenuOn = e.label;
            // No menu covers two opposite outcomes and they must not be
            // conflated.
            //
            // Plenty of things here are simply TAKEN by the right-click — a
            // mushroom does not offer a menu, it just goes in the pack — and
            // for those, no menu is the evidence that the discovery happened.
            // But a click the server ignored looks exactly the same from here,
            // and treating that as a discovery marks the whole kind settled
            // for ever on the strength of nothing having occurred.
            //
            // What separates them is whether anything CHANGED: the thing is
            // gone, or the pack is heavier, or something is running. One of
            // those is a pick; none of them is a click that went nowhere.
            boolean happened = (gob(id) == null) || (packCount() != before)
                || Wait.busy(gui);
            if (!happened) {
                lastMenu = "(no menu, and nothing happened)";
                failed.add(id);
                if (++e.fails >= maxFails) {
                    e.gaveUp = true;
                    warn("giving up on " + e.label + " — right-clicking " + e.fails
                         + " of them raised no menu and did nothing.");
                } else {
                    warn("right-clicking a " + e.label + " did nothing at all — "
                         + "out of reach, or is it interactable? " + whyStuck());
                }
                return;
            }
            lastMenu = "(no menu — the click did it)";
            e.direct = true;
            taken++;
            trace("visit(" + e.label + "): no menu; the right-click was the action");
            settle(id, false);
            afterAction(e, "(click)");
            return;
        }

        lastMenuOn = e.label;
        lastMenu = m.toString();
        boolean isNew = e.seen.addAll(m.options);
        if (isNew) {
            // A surprise. Whatever we thought we knew about this kind was
            // incomplete, so the looking starts over.
            e.rechecks = 0;
            trace("visit(" + e.label + "): offers [" + lastMenu + "]");
        }

        // Say WHY, every time, not only when the menu is new.
        //
        // "Chop on an Elm" with no explanation is unfalsifiable from outside:
        // it looks identical whether the other options were genuinely already
        // taken, or were wrongly written down as taken by something else. The
        // decision is three facts and they are all to hand, so print them.
        String want = nextOption(e, m);
        trace("choose(" + e.label + "/" + e.cat + "): menu=" + m
              + " done=" + e.done + " avoided="
              + avoidedOf(m, e) + " -> " + want);
        if (want == null) {
            m.cancel();
            e.checked.add(id);
            // Everything this one offers is taken. For a tree, glance at a few
            // more before striking the KIND off — from here, without walking.
            // Anything else is already finished and needs no second opinion.
            if (!settled(e)) peekOthers(e, id);
            if (settled(e)) {
                finished++;
                tell("finished " + e.label + " — " + e.done.size()
                     + " options taken after " + e.rechecks + " re-checks ("
                     + ledger.done() + "/" + ledger.size() + " kinds settled).");
                return;
            }
            // This one has nothing left to offer, but the kind still does.
            //
            // What is left over was seen on a different instance, in another
            // season or with another tool in hand, and it is not on this menu.
            // Without saying so the target chooser picks this same object again
            // next round, reads the same menu, finds nothing to take, and does
            // that for ever — a hang with no error and no movement. So this
            // INSTANCE is struck off and the kind is left open, which is the
            // honest description of what was learned.
            failed.add(id);
            if (++e.fails >= maxFails) {
                e.gaveUp = true;
                warn("leaving " + e.label + " for now — " + left(e)
                     + " never came up on one. Another season, or another tool?");
            } else {
                trace("visit(" + e.label + "): nothing new on this one; still "
                      + "want " + left(e));
            }
            return;
        }

        boolean felling = "tree".equals(e.cat) && want.equalsIgnoreCase(chopOption);
        Coord2d where = now.rc;

        // Written down before the wait, not after.
        //
        // "Once" is the job. An option that fails — no axe for it, wrong season,
        // the server simply declining — must not be tried again next round, or
        // the bot spends the day on one bush. The attempt is the thing being
        // recorded; whether it produced anything is what the pack says
        // afterwards.
        // Counted, not named.
        //
        // The whole rule is arithmetic: however many things are in the pack
        // now, one more means the option worked. Nothing here needs to know
        // what an item is called.
        packBefore = packCount();
        taken++;
        note = want + " on a " + e.label;
        status(want + " on a " + e.label + "...");

        if (felling) stopMoving();
        if (!m.choose(want)) {
            warn("no \"" + want + "\" on the " + e.label + " after all — menu was ["
                 + lastMenu + "]");
            m.cancel();
            return;
        }

        if (felling) {
            // Not felled. Whatever the reason, Chop is NOT done — the tree is
            // still there and its log has never existed.
            if (!fell(id, where, e)) {
                // Nothing happened at all, so nothing was tried.
                //
                // "Once" has to mean once ATTEMPTED, or a petal the server
                // silently declines is retried until somebody notices. But a
                // chop that never even started is not an attempt — it is a
                // missing axe — and recording it as done would settle every
                // tree in the game on the strength of one forgotten tool. This
                // is the one failure with unambiguous evidence: the tree is
                // still standing and the character never swung.
                e.done.remove(want);
                taken--;
                failed.add(id);
                if (++e.fails >= maxFails) {
                    e.gaveUp = true;
                    warn("giving up on felling " + e.label + " for now — "
                         + e.fails + " attempts did nothing.");
                }
                return;
            }
        } else {
            settle(id, false);
        }

        afterAction(e, want);
    }

    /** How far off an instance may be and still be worth a look. */
    public double peekTiles = 30;

    /**
     * Read a few more of this kind's menus without going to them.
     *
     * Striking a kind off after one tree is what misses the oak that happens to
     * be bearing. Walking to two more oaks to find out would cost more than the
     * discovery is worth — but the looking does not need a walk. A right-click
     * raises the menu from wherever the character is standing, so the extra
     * evidence is a couple of messages and no movement at all.
     *
     * Anything new resets the count and goes back on the list to be taken, so a
     * kind that turns out to have more to offer is worked rather than merely
     * noted.
     */
    private void peekOthers(Entry e, long skipId) throws InterruptedException {
        Coord2d me = here();
        if (me == null) return;
        List<Gob> others = new ArrayList<>();
        for (Gob g : Utils.getAllGobs(gui)) {
            if (g.id == skipId || g.rc == null) continue;
            if (e.checked.contains(g.id)) continue;
            if (!e.id.equals(identity(g))) continue;
            if (g.rc.dist(me) > peekTiles * MCache.tilesz.x) continue;
            others.add(g);
        }
        Gobs.byDistance(others, me);
        for (Gob g : others) {
            if (e.rechecks >= recheckTimes) return;
            check();
            note = "glancing at another " + e.label;
            Act.Menu m = act.open(g, menuMs);
            e.checked.add(g.id);
            if (m == null) {
                Act.clearMenuSoon(gui, lateMenuMs);
                // No menu is not evidence about the KIND — at this range it is
                // far more likely to be about the reply, or about this one
                // being out of reach. Counting it as a look that found nothing
                // spends a re-check on having learned nothing at all.
                trace("peek(" + e.label + "): no menu came up — not counting it");
                continue;
            }
            lastMenuOn = e.label + " (glance)";
            lastMenu = m.toString();
            if (e.seen.addAll(m.options)) {
                // Something this kind had not offered before. Worth working.
                e.rechecks = 0;
                tell(e.label + " had more on offer than the last one: [" + lastMenu + "]");
            } else {
                e.rechecks++;
            }
            m.cancel();
        }
    }

    /** Which of this menu's options are being skipped, and it should be
     *  obvious from the list whether that is right. */
    private static String avoidedOf(Act.Menu m, Entry e) {
        List<String> out = new ArrayList<>();
        for (String o : m.options) if (avoided(o, e.cat)) out.add(o);
        return out.toString();
    }

    /** How many things were in the pack before the current option was taken. */
    private int packBefore = 0;

    /** Which option to take next, with the destructive one held back. */
    private String nextOption(Entry e, Act.Menu m) {
        String defer = null;
        for (String o : m.options) {
            if (e.done.contains(o) || avoided(o, e.cat)) continue;
            if (o.equalsIgnoreCase(chopOption)) { defer = o; continue; }
            return o;
        }
        return defer;
    }

    /**
     * Fell it, and then do nothing at all until the timber has landed.
     *
     * The one place where standing still is the entire correct behaviour. See
     * {@link Felling}.
     *
     * @return true only if the tree actually CAME DOWN.
     *
     * Attempted is the wrong contract and it cost a whole kind. The caller marks
     * the option done on a true, so "abandoned because a boar turned up" and
     * "the axe stopped with the tree still standing" were both being recorded as
     * a completed felling — leaving a poplar upright with Chop ticked off, and
     * therefore no log, no boards and no blocks for that species, ever. The tree
     * being gone is the only evidence that the felling happened.
     */
    private boolean fell(long id, Coord2d where, Entry e) throws InterruptedException {
        if (vitals.stamina() < minStamina) {
            warn(String.format("stamina is %.0f%% — the chop probably will not "
                               + "finish.", vitals.stamina() * 100));
        }
        note = "felling a " + e.label;
        long by = System.currentTimeMillis() + chopMs;
        boolean everWorked = false;
        long idleSince = 0;
        int resumes = 0;
        while (System.currentTimeMillis() < by) {
            check();
            if (gob(id) == null) break;
            if (Wait.busy(gui)) {
                everWorked = true;
                idleSince = 0;
            } else if (everWorked) {
                // It was chopping and now it is not, with the tree still up.
                //
                // The axe stops for reasons this loop cannot see — stamina
                // gone, a knock, the swing simply ending — and none of them
                // make the tree fall. Without noticing, the loop spun out the
                // whole three-minute timeout announcing that it was chopping a
                // pine, which is the stall: a status line describing something
                // that stopped happening minutes ago.
                //
                // Given a moment's grace, because the meter blinks between
                // swings and a gap is not the same as a stop.
                if (idleSince == 0) {
                    idleSince = System.currentTimeMillis();
                } else if (System.currentTimeMillis() - idleSince > CHOP_IDLE_MS) {
                    // Stopped, not finished. Start it again.
                    //
                    // Plenty interrupts a chop without ending the job: the
                    // client's own auto-drink fires when stamina dips, a swing
                    // is cut short, something jostles the character. Treating
                    // the pause as a verdict abandoned trees at 85% with
                    // stamina at 79% — all the work spent and nothing to show,
                    // and the kind left unfinished so it would be walked to and
                    // abandoned again.
                    //
                    // An action is finished when the tree is down. Until then,
                    // if the axe is idle and there is stamina for it, swing
                    // again.
                    idleSince = 0;
                    if (vitals.stamina() < minStamina) {
                        warn(String.format("out of stamina at %.0f%% with the %s "
                                           + "still standing — leaving it.",
                                           vitals.stamina() * 100, e.label));
                        return false;
                    }
                    if (++resumes > CHOP_RESUMES) {
                        warn("the " + e.label + " would not come down after "
                             + CHOP_RESUMES + " restarts — leaving it.");
                        return false;
                    }
                    status("The chop stopped — starting it again (" + resumes
                           + "/" + CHOP_RESUMES + ").");
                    if (!reissue(id, chopOption)) {
                        warn("couldn't restart the chop on the " + e.label + ".");
                        return false;
                    }
                }
            }
            if (safe.threatened()) {
                warn("something's coming — leaving this tree.");
                return false;                           // still standing
            }
            if (vitals.stamina() < minStamina && !everWorked) break;
            Thread.sleep(250);
        }
        if (gob(id) != null) {
            if (!everWorked) {
                warn("nothing happened when chopping a " + e.label
                     + " — is an axe equipped, and is \"" + chopOption
                     + "\" the right petal? The menu was [" + lastMenu + "]");
                return false;
            }
            warn("gave up waiting for a " + e.label + " to come down.");
            return false;
        }
        int logs = Felling.awaitTimber(this, where);
        e.felled = true;                                // seen with our own eyes
        tell("felled a " + e.label + " — " + logs + " logs on the ground.");
        return true;
    }

    /**
     * Let whatever was started finish.
     *
     * Watched rather than slept through, and watched for three different endings
     * because an option can produce any of them: something arrives in the pack,
     * a progress bar comes up and runs down, or the thing itself disappears. The
     * first thing to happen ends the wait.
     */
    private void settle(long id, boolean slow) throws InterruptedException {
        int before = packCount();
        long invMark = Live.invMark();
        long cap = System.currentTimeMillis() + (slow ? chopMs : actMs);
        boolean everBusy = false;
        long idleSince = 0;
        long startedIdle = System.currentTimeMillis();
        while (System.currentTimeMillis() < cap) {
            check();
            // Got one. That is the whole prize — stop before it makes twenty.
            //
            // The inventory says so itself now, which catches the case a count
            // cannot: an item that merges into a stack changes no widget count
            // at all, so polling packCount alone sat there while the action
            // kept running.
            if (Live.invMark() != invMark || packCount() != before
                || gob(id) == null) {
                for (int i = 0; i < 4 && Wait.busy(gui); i++) {
                    stopAction();
                    if (wait.until(() -> !Wait.busy(gui), 400)) break;
                }
                return;
            }
            if (Wait.busy(gui)) {
                everBusy = true;
                idleSince = 0;
            } else if (everBusy) {
                // It ran and it finished, and nothing arrived.
                //
                // A petal can be offered and still yield nothing — fruit out of
                // season, a bush already picked. Waiting on the pack alone then
                // waits the entire timeout for something that was never coming,
                // which from outside is the bot standing at a tree doing
                // nothing for half a minute.
                if (idleSince == 0) idleSince = System.currentTimeMillis();
                else if (System.currentTimeMillis() - idleSince > SETTLE_IDLE_MS) {
                    trace("settle: the action finished and produced nothing");
                    return;
                }
            } else if (System.currentTimeMillis() - startedIdle > NEVER_STARTED_MS) {
                // It never started at all. The petal was taken and the server
                // did nothing with it — out of range, wrong tool, or simply
                // refused. Another twenty-eight seconds will not change that.
                trace("settle: nothing ever started after the choice");
                return;
            }
            Thread.sleep(100);
        }
        trace("settle: gave up waiting after the full timeout");
    }

    /** How many times a stalled chop is restarted before giving up on the
     *  tree. Generous: every restart is cheaper than losing the work. */
    private static final int CHOP_RESUMES = 8;

    /**
     * Raise the menu again and take the same option.
     *
     * For resuming something the world interrupted. The gob is re-read rather
     * than remembered, because a tree that has come down in the meantime is the
     * happy answer and must not be clicked.
     */
    private boolean reissue(long id, String option) throws InterruptedException {
        Gob g = gob(id);
        if (g == null) return true;                     // already gone: done
        Act.Menu m = act.open(g, menuMs);
        if (m == null) return false;
        if (!m.choose(option)) { m.cancel(); return false; }
        return true;
    }

    /** Idle this long after working means the action is over. Longer than the
     *  blink between repeats, far shorter than the whole timeout. */
    private static final long SETTLE_IDLE_MS = 1_200;
    /** And this long without ever starting means it never will. */
    private static final long NEVER_STARTED_MS = 3_000;

    /**
     * Cancel whatever the character is doing.
     *
     * The escape key, addressed to the map, which is exactly what the client
     * sends when a player presses it — known rather than guessed, and the same
     * message TreeChopper uses to stop a walk.
     */
    private void stopAction() {
        try {
            gui.map.wdgmsg("gk", 27);
        } catch (RuntimeException ignored) {
        }
    }

    /** Empty the pack again, and say what the option was worth. */
    private void afterAction(Entry e, String option) throws InterruptedException {
        // Unconditionally, and only after giving the item time to arrive.
        //
        // This used to read the pack once and skip the drop if it looked empty.
        // The item lands a moment after the action stops, so that reading was
        // routinely taken too early: nothing to drop, walk off, and the pack
        // fills up over the next few kinds. dropLitter costs nothing when there
        // is genuinely nothing, so there is no reason to guard it at all.
        int got = Math.max(0, packCount() - packBefore);
        if (got > 0)
            trace("\"" + option + "\" on a " + e.label + " produced " + got
                  + " item(s) — dropping them");
        dropAll();
        // Done. It was attempted, whatever came of it — the count said so.
        if (option != null && !option.startsWith("(")) e.done.add(option);
        if (settled(e)) {
            finished++;
            tell("finished " + e.label + " — " + e.done.size() + " options taken ("
                 + ledger.done() + "/" + ledger.size() + " kinds settled).");
        }
    }

    private int packCount() {
        Inventory bag = gui.maininv;
        if (bag == null) return 0;
        try {
            return bag.getAllItems().size();
        } catch (RuntimeException ex) {
            return 0;
        }
    }

    private Gob gob(long id) {
        try {
            return gui.ui.sess.glob.oc.getgob(id);
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ── Single steps, for settling the guesses without a walk in the woods ───

    /** Read the nearest interesting thing's menu and say what is on it. */
    public void stepReadMenu() throws InterruptedException {
        rig();
        // Saved here rather than read from the run's copy: a step can be taken
        // without ever having started a run, and the run's copy is false until
        // then — so restoring from it would quietly switch the player's own
        // auto-select off and leave it off.
        boolean was = Act.autoSelect();
        Act.autoSelect(false);
        try {
            Coord2d me = here();
            Gob best = null;
            double bestD = Double.MAX_VALUE;
            for (Gob g : Utils.getAllGobs(gui)) {
                if (identity(g) == null || g.rc == null || me == null) continue;
                double d = g.rc.dist(me);
                if (d < bestD) { bestD = d; best = g; }
            }
            if (best == null) { warn("nothing of interest in sight."); return; }
            String ident = identity(best);
            if (!walkBeside(best)) { warn("couldn't get to it."); return; }
            Act.Menu m = act.open(best, menuMs);
            lastMenuOn = labelOf(best, ident);
            if (m == null) {
                lastMenu = "(no menu — the click did it)";
                tell(lastMenuOn + ": no menu came up; the click is the action.");
                return;
            }
            lastMenu = m.toString();
            m.cancel();
            tell(lastMenuOn + " offers [" + lastMenu + "]");
        } finally {
            Act.autoSelect(was);
        }
    }

    /** Empty the pack of everything that was not in it at startup. */
    public void stepDrop() throws InterruptedException {
        rig();
        if (keep.isEmpty()) seedKeep();
        int had = litter();
        dropLitter();
        tell("dropped " + had + " item(s); " + litter() + " left.");
    }

    /** Say what the pack is currently protecting. */
    public void stepKeep() {
        rig();
        seedKeep();
        tell("keeping " + keep.size() + " kind(s): " + keep);
    }

    // ── For the panel ────────────────────────────────────────────────────────

    public String progressLine() {
        return ledger.done() + " of " + ledger.size() + " kinds settled";
    }

    /** How the checklist stands against the catalogue, per category. */
    public String tally() {
        int[] have = new int[3], all = new int[3];
        all[0] = Icons.count(gui, GobCategory.TREE);
        all[1] = Icons.count(gui, GobCategory.BUSHES);
        all[2] = Icons.count(gui, GobCategory.HERBS);
        for (Entry e : ledger.all()) {
            if (!settled(e)) continue;
            if ("tree".equals(e.cat)) have[0]++;
            else if ("bush".equals(e.cat)) have[1]++;
            else if ("forageable".equals(e.cat)) have[2]++;
        }
        return "trees " + have[0] + "/" + all[0] + "   bushes " + have[1] + "/"
            + all[1] + "   forage " + have[2] + "/" + all[2];
    }

    public String logsLine() {
        int n = 0, done = 0;
        for (Entry e : ledger.all()) {
            if (!"log".equals(e.cat)) continue;
            n++;
            if (settled(e)) done++;
        }
        return "logs worked: " + done + "/" + n;
    }
}
