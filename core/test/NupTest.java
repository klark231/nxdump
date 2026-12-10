import com.nxdump.core.*;
import java.io.*;
import java.nio.file.*;
import java.util.*;

/** NUP reading and extraction against what gen_nup.py says they must give. */
public class NupTest {
    static Nup open(Path p) throws IOException { return Nup.open(new Source.Bytes(Files.readAllBytes(p)), p.getFileName().toString()); }

    static void dump(Path out, Nup.Package base, Nup.Package upd, List<List<Nup.Package>> dlc, int jobs, boolean game) throws IOException {
        Dumper.Sink sink = rel -> { Path p = out.resolve(rel); Files.createDirectories(p.getParent()); return Files.newOutputStream(p); };
        Dumper.Progress pr = new Dumper.Progress() {
            public void update(String f, long d, long t) {}
            public boolean cancelled() { return false; }
        };
        Dumper.dump(null, null, game ? new Dumper.NupGame(base, upd) : null, Analyzer.appIdOf(base.titleId), game, game, null, dlc, null, sink, pr, jobs);
    }

    public static void main(String[] a) throws Exception {
        Path t = Paths.get(a[0]);
        int jobs = Integer.parseInt(a[1]);
        for (String name : new String[] {"game.nup", "game_ref.nup"}) {
            Nup n = open(t.resolve(name));
            List<Analyzer.Info> info = Analyzer.analyze(n);
            for (Analyzer.Info i : info)
                System.out.printf("%s: kind=%d tid=%016x ver=%d name='%s' dispVer=%s icon=%s err=%s%n", name, i.kind, i.titleId,
                        i.version, i.name, i.displayVersion, i.icon == null ? "-" : i.icon.length, i.error);
            Analyzer.Info b = info.get(0);
            if (!b.name.equals("Test Game") || !b.displayVersion.equals("1.0.1") || b.icon == null)
                throw new AssertionError(name + ": metadata read wrong");
            if (!info.get(1).name.equals("Test Game")) throw new AssertionError(name + ": update should show the game's name");
        }
        Nup n = open(t.resolve("game.nup"));
        Nup.Package base = n.packages.get(0), upd = n.packages.get(1);
        List<Nup.Package> d1 = List.of(n.packages.get(2), n.packages.get(3)), d2 = List.of(n.packages.get(4));
        dump(t.resolve("out_nup_base"), base, null, null, jobs, true);
        Nup u = open(t.resolve("update_only.nup"));  // an update from another (base-less) file
        if (u.packages.get(0).flags != Nup.FLAG_STANDALONE_UPDATE) throw new AssertionError("standalone flag");
        dump(t.resolve("out_nup_merged"), base, u.packages.get(0), null, jobs, true);
        dump(t.resolve("out_nup_dlc"), base, null, List.of(d1, d2), jobs, false);

        // damaged files: the TOC hash, a stored file's hash, a zstd frame
        byte[] good = Files.readAllBytes(t.resolve("game.nup"));
        byte[] toc = good.clone(); toc[0x90] ^= 1;
        expect("damaged TOC", () -> Nup.open(new Source.Bytes(toc), "x.nup"), "SHA-256");
        byte[] cut = Arrays.copyOf(good, good.length - 16);
        expect("cut short", () -> Nup.open(new Source.Bytes(cut), "x.nup"), "cut short");
        for (int k = 0; k < 2; k++) {
            byte[] bad = good.clone();
            Nup g = Nup.open(new Source.Bytes(good), "g.nup");
            Nup.FileRef target = null;
            for (Nup.FileRef f : g.packages.get(0).romfs()) if (f.size > 1000 && (k == 0 ? f.codec == 0 : f.codec == 1)) { target = f; break; }
            if (target == null) { System.out.println("ok: (no " + (k == 0 ? "raw" : "zstd") + " file to damage)"); continue; }
            bad[(int) (target.offset + target.stored / 2)] ^= 0x40;
            Nup nb = Nup.open(new Source.Bytes(bad), "b.nup");
            Path o = Files.createTempDirectory("nupbad");
            expect("damaged " + (k == 0 ? "raw" : "zstd") + " file", () -> dump(o, nb.packages.get(0), null, null, jobs, true), "damaged");
        }
        System.out.println("NUP checks done");
    }

    interface Run { void run() throws Exception; }

    static void expect(String what, Run r, String says) throws Exception {
        try {
            r.run();
        } catch (IOException e) {
            if (!String.valueOf(e.getMessage()).contains(says)) throw new AssertionError(what + ": wrong error " + e);
            System.out.println("ok: " + what + " -> " + e.getMessage());
            return;
        }
        throw new AssertionError(what + ": no error");
    }
}
