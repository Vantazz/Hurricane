package haven.checks;

import haven.automated.bot.CaveMemory;

import java.io.*;
import java.nio.file.*;

/**
 * The cave memory file, and what happens when its meaning changes.
 *
 * This exists because it went wrong once, in the worst way a persisted format
 * can: version 1 stored a zero against the eight tiles it cleared, version 2
 * stores it against the tile that opened. Same word, opposite meaning. Read
 * back under the new rule, every old record cleared its own eight neighbours
 * and the safe area bloomed one tile outward in every direction on restart --
 * on a bot whose entire job is not digging into tiles that are not safe.
 */
public class MemoryCheck extends Check {
    public String name() { return "Cave memory file"; }

    private File tmp() throws IOException {
        File f = File.createTempFile("minememory-check", ".txt");
        f.deleteOnExit();
        return f;
    }

    private static void write(File f, String... lines) throws IOException {
        try (PrintWriter w = new PrintWriter(new FileWriter(f))) {
            for (String l : lines) w.println(l);
        }
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()));
    }

    public void run() throws Exception {
        section("a version-1 file keeps the marks and drops the rest");
        File old = tmp();
        // No "# v" line at all: that is what version 1 looked like.
        write(old,
              "# What the mining bot has learned.",
              "mark 1234 5 6 0",
              "mark 1234 7 8 0",
              "zero 1234 9 9 0",      // the kind whose meaning changed
              "bomb 1234 3 3 0",
              "dust 1234 4 4 2");
        CaveMemory m = new CaveMemory(old);
        eq("marks survive", m.count(CaveMemory.MARK), 2);
        eq("old zero records are gone", m.count("zero"), 0);
        eq("nothing was read as the new opened kind", m.count(CaveMemory.ZERO), 0);
        eq("bombs dropped too -- they were derived from those zeros", m.count(CaveMemory.BOMB), 0);
        eq("dust readings dropped", m.count(CaveMemory.DUST), 0);
        yes("and it rewrote itself with a version", read(old).contains("# v" + CaveMemory.VERSION));

        section("a current file is loaded intact");
        File cur = tmp();
        write(cur,
              "# v" + CaveMemory.VERSION,
              "mark 99 1 1 0",
              CaveMemory.ZERO + " 99 2 2 0",
              CaveMemory.BOMB + " 99 3 3 0",
              CaveMemory.DUST + " 99 4 4 3");
        CaveMemory m2 = new CaveMemory(cur);
        eq("marks", m2.count(CaveMemory.MARK), 1);
        eq("opened records", m2.count(CaveMemory.ZERO), 1);
        eq("bombs", m2.count(CaveMemory.BOMB), 1);
        eq("dust", m2.count(CaveMemory.DUST), 1);

        section("forgetting the learned half keeps the marks");
        m2.clearLearned();
        eq("marks kept", m2.count(CaveMemory.MARK), 1);
        eq("opened gone", m2.count(CaveMemory.ZERO), 0);
        eq("bombs gone", m2.count(CaveMemory.BOMB), 0);
        eq("dust gone", m2.count(CaveMemory.DUST), 0);
        CaveMemory reread = new CaveMemory(cur);
        eq("and that survived the round trip to disk", reread.count(CaveMemory.MARK), 1);
        eq("...with the learned half still gone", reread.count(CaveMemory.ZERO), 0);

        section("an unreadable file is not a crash");
        File junk = tmp();
        write(junk, "# v" + CaveMemory.VERSION, "garbage", "mark notanumber 1 0", "mark 5 1 2 0");
        CaveMemory m3 = new CaveMemory(junk);
        eq("the good line still loaded", m3.count(CaveMemory.MARK), 1);
    }
}
