package com.nxdump.core;

import java.io.EOFException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * NUP (NX Package Format v1, {@code .nup}): unencrypted Switch / Switch 2 dumps, base, updates and DLC in one file,
 * each file stored raw or as one zstd frame (see the format's SPEC.md). No keys are needed. Reading follows the
 * spec's reader rules: the superblock is checked, the TOC's SHA-256 before anything in it is used, every offset
 * against the file, unknown codecs / kinds / flags refused. Each file's SHA-256 is checked as it's read
 * ({@link #open(FileRef)}).
 */
public final class Nup {
    public static final int KIND_BASE = 0, KIND_UPDATE = 1, KIND_ADDON = 2;
    public static final int FLAG_STANDALONE_UPDATE = 1;
    private static final int HEADER = 0x80, PKG = 0x40, DIR = 0x18, FILE = 0x50, NO_DIR = -1;
    private static final int TOC_MAGIC = 'T' | 'O' << 8 | 'C' << 16 | 1 << 24;
    private static final long TOC_LIMIT = 1L << 29;

    public final String fileName;
    private final Source src;
    private final long fileSize, blobOffset;
    private final int dirCount;
    private final long[] dirs;       // per dir: name_off, name_len, first_child, child_count (4 longs)
    private final int[] children;
    private final byte[] pool, toc;
    private final int filesAt;       // the file records' offset in toc
    private final int fileCount;
    public final List<Package> packages;

    public static boolean looksLike(Source s) throws IOException {
        if (s.size() < HEADER) return false;
        byte[] m = s.read(0, 4);
        return m[0] == 'N' && m[1] == 'U' && m[2] == 'P';
    }

    public static Nup open(Source src, String fileName) throws IOException {
        return new Nup(src, fileName);
    }

    private Nup(Source src, String fileName) throws IOException {
        this.src = src;
        this.fileName = fileName;
        if (src.size() < HEADER) throw bad("too small to be a NUP file");
        byte[] h = src.read(0, HEADER);
        if (h[0] != 'N' || h[1] != 'U' || h[2] != 'P') throw bad("not a NUP file");
        if (h[3] != 1) throw bad("NUP version " + (h[3] & 0xFF) + " isn't supported (only 1)");
        int headerSize = Bin.le16(h, 4);
        long tocOffset = Bin.le64(h, 8), tocSize = Bin.le64(h, 0x10);
        blobOffset = Bin.le64(h, 0x38);
        fileSize = Bin.le64(h, 0x40);
        int packageCount = Bin.le32(h, 0x48), flags = Bin.le32(h, 0x4C);
        if (headerSize < HEADER) throw bad("header too small");
        if (flags != 0) throw bad("unknown container flags " + Integer.toHexString(flags));
        if (fileSize != src.size()) throw bad("the file is " + src.size() + " bytes, its header says " + fileSize + " (cut short?)");
        if (tocOffset != headerSize || tocSize < 0x30 || tocSize > TOC_LIMIT || tocOffset + tocSize > fileSize)
            throw bad("table of contents out of bounds");
        if ((blobOffset & 15) != 0 || blobOffset < tocOffset + tocSize || blobOffset > fileSize)
            throw bad("data region out of bounds");
        if (packageCount < 1) throw bad("no packages");
        toc = src.read(tocOffset, (int) tocSize);
        if (!Arrays.equals(sha256(toc, 0, toc.length), Arrays.copyOfRange(h, 0x18, 0x38)))
            throw bad("table of contents is damaged (SHA-256 mismatch)");

        if (Bin.le32(toc, 0) != TOC_MAGIC) throw bad("bad table of contents");
        if (Bin.le32(toc, 4) != packageCount) throw bad("package count mismatch");
        long dc = Bin.le64(toc, 8), fc = Bin.le64(toc, 0x10), poolOff = Bin.le64(toc, 0x18), poolSize = Bin.le64(toc, 0x20);
        long need = 0x30 + (long) packageCount * PKG + dc * DIR + fc * FILE;
        if (dc < 1 || fc < 0 || need > toc.length) throw bad("table of contents too short");
        if (poolOff < need || poolOff + poolSize > toc.length) throw bad("string pool out of bounds");
        if ((poolOff - need) % 4 != 0) throw bad("children array misaligned");
        dirCount = (int) dc;
        fileCount = (int) fc;
        pool = Arrays.copyOfRange(toc, (int) poolOff, (int) (poolOff + poolSize));

        int p = 0x30;
        List<Package> pk = new ArrayList<>();
        for (int i = 0; i < packageCount; i++, p += PKG) pk.add(new Package(i, toc, p));
        dirs = new long[dirCount * 4];
        for (int i = 0; i < dirCount; i++, p += DIR) {
            dirs[i * 4] = Bin.le32(toc, p) & 0xFFFFFFFFL;
            dirs[i * 4 + 1] = Bin.le32(toc, p + 4) & 0xFFFFFFFFL;
            dirs[i * 4 + 2] = Bin.le32(toc, p + 8) & 0xFFFFFFFFL;
            dirs[i * 4 + 3] = Bin.le32(toc, p + 12) & 0xFFFFFFFFL;
        }
        filesAt = p;
        p += fileCount * FILE;
        int slots = (int) ((poolOff - p) / 4);
        children = new int[slots];
        for (int i = 0; i < slots; i++) children[i] = Bin.le32(toc, p + i * 4);

        // bounds (SPEC 6.1)
        long used = 0;
        for (int i = 0; i < dirCount; i++) {
            if (dirs[i * 4 + 2] + dirs[i * 4 + 3] > slots) throw bad("directory children out of bounds");
            if (dirs[i * 4] + dirs[i * 4 + 1] > pool.length) throw bad("name out of bounds");
            used += dirs[i * 4 + 3];
        }
        if (used != slots) throw bad("children array doesn't match the directories");
        for (int c : children)
            if ((c & 0xFFFFFFFFL) >= (long) dirCount + fileCount) throw bad("child out of bounds");
        for (int i = 0; i < fileCount; i++) {
            int r = filesAt + i * FILE;
            long size = Bin.le64(toc, r + 8), off = Bin.le64(toc, r + 0x10), esz = Bin.le64(toc, r + 0x18);
            int codec = toc[r + 0x40] & 0xFF;
            if ((Bin.le32(toc, r) & 0xFFFFFFFFL) + (Bin.le32(toc, r + 4) & 0xFFFFFFFFL) > pool.length) throw bad("name out of bounds");
            if (codec > 1) throw bad("file stored with an unknown codec (" + codec + ")");
            if (size < 0 || esz < 0) throw bad("file size out of range");
            if (size == 0) continue;
            if (off < blobOffset || off + esz > fileSize || (off & 15) != 0) throw bad("file data out of bounds");
            if (codec == 0 && esz != size) throw bad("raw file's stored size doesn't match");
        }
        boolean hasBase = false;
        for (Package x : pk) {
            if (x.kind > 4) throw bad("package of an unknown kind (" + x.kind + ")");
            if ((x.flags & ~FLAG_STANDALONE_UPDATE) != 0) throw bad("unknown package flags");
            if (x.rootDir < 0 || x.rootDir >= dirCount) throw bad("package root out of bounds");
            if (x.exefsDir != NO_DIR && (x.exefsDir < 0 || x.exefsDir >= dirCount)) throw bad("ExeFS out of bounds");
            if (x.romfsDir != NO_DIR && (x.romfsDir < 0 || x.romfsDir >= dirCount)) throw bad("RomFS out of bounds");
            if (x.metaSize != 0 && (x.metaOffset < 0 || x.metaOffset + x.metaSize > fileSize)) throw bad("metadata out of bounds");
            hasBase |= x.kind == KIND_BASE;
        }
        packages = Collections.unmodifiableList(pk);
    }

    private NxException bad(String why) { return new NxException(fileName + ": " + why); }

    /**
     * How the file numbers its metadata types. SPEC.md numbers them from 1 (NPDM 1 ... localized icons 10); the
     * reference packer (tools/nup, format.py's TVL enum) writes them from 0 (NPDM 0 ... localized icons 9). Which one a
     * file uses is told by what's in its records, over all its packages: a type 0, an image where the 0-based icon goes,
     * a version string where its display version goes, a 32-byte binary build ID at 6, NACP-sized data at 1; or the
     * same evidence for the spec's numbering. 1 when it's the reference packer's (types read as type + 1), 0 otherwise.
     */
    private int shift = -1;

    private synchronized int shift() throws IOException {
        if (shift >= 0) return shift;
        int zero = 0, one = 0;
        for (Package p : packages) {
            byte[] b = p.rawMeta();
            int q = 0;
            while (q + 8 <= b.length) {
                int type = Bin.le16(b, q);
                long size = Bin.le32(b, q + 4) & 0xFFFFFFFFL;
                if (q + 8 + size > b.length) break;
                int at = q + 8, n = (int) size;
                boolean image = n >= 4 && ((b[at] & 0xFF) == 0xFF && (b[at + 1] & 0xFF) == 0xD8
                        || (b[at] & 0xFF) == 0x89 && b[at + 1] == 'P' && b[at + 2] == 'N' && b[at + 3] == 'G');
                boolean meta = n >= 4 && b[at] == 'M' && b[at + 1] == 'E' && b[at + 2] == 'T' && b[at + 3] == 'A';
                boolean version = n > 0 && n <= 32 && versionText(b, at, n);
                boolean binary32 = n == 32 && !printable(b, at, n);
                if (type == 0) zero += 4;
                if (meta) { if (type == 0) zero += 2; else if (type == 1) one += 2; }
                if (image) { if (type == 2 || type == 9) zero += 2; else if (type == 3 || type == 10) one += 2; }
                if (version) { if (type == 3) zero++; else if (type == 4) one++; }
                if (binary32) { if (type == 6) zero++; else if (type == 7) one++; }
                if (n == 0x4000) { if (type == 1) zero++; else if (type == 2) one++; }
                if (type == 10) one++;
                q += 8 + n;
            }
        }
        shift = zero > one ? 1 : 0;
        return shift;
    }

    private static boolean versionText(byte[] b, int at, int n) {
        boolean digit = false;
        for (int i = at; i < at + n; i++) {
            char c = (char) (b[i] & 0xFF);
            if (c >= '0' && c <= '9') digit = true;
            else if (c != '.' && c != '-' && c != 'v' && c != ' ') return false;
        }
        return digit;
    }

    private static boolean printable(byte[] b, int at, int n) {
        for (int i = at; i < at + n; i++) if ((b[i] & 0xFF) < 0x20 && b[i] != '\n' && b[i] != '\t') return false;
        return true;
    }

    // ---- packages and metadata ---------------------------------------------------------------------------------------

    public final class Package {
        public final int index, kind, flags;
        public final long titleId, version;
        final int rootDir, exefsDir, romfsDir;
        final long metaOffset, metaSize;
        private Meta meta;

        Package(int index, byte[] t, int p) {
            this.index = index;
            titleId = Bin.le64(t, p);
            rootDir = Bin.le32(t, p + 8);
            exefsDir = Bin.le32(t, p + 0xC);
            romfsDir = Bin.le32(t, p + 0x10);
            version = Bin.le32(t, p + 0x14) & 0xFFFFFFFFL;
            kind = t[p + 0x18] & 0xFF;
            flags = t[p + 0x19] & 0xFF;
            metaOffset = Bin.le64(t, p + 0x20);
            metaSize = Bin.le32(t, p + 0x28) & 0xFFFFFFFFL;
        }

        public Nup nup() { return Nup.this; }

        public boolean hasExeFs() { return exefsDir != NO_DIR; }

        public boolean hasRomFs() { return romfsDir != NO_DIR; }

        /** The package's meta block (empty when it has none). */
        public Meta meta() throws IOException {
            if (meta == null) meta = metaSize == 0 || metaSize > (64 << 20) ? new Meta() : Meta.parse(rawMeta(), shift());
            return meta;
        }

        byte[] rawMeta() throws IOException {
            return metaSize == 0 || metaSize > (64 << 20) ? new byte[0] : src.read(metaOffset, (int) metaSize);
        }

        /** ExeFS files, paths relative to exefs/. */
        public List<FileRef> exefs() throws IOException { return exefsDir == NO_DIR ? Collections.<FileRef>emptyList() : list(exefsDir); }

        /** RomFS files, paths relative to romfs/. */
        public List<FileRef> romfs() throws IOException { return romfsDir == NO_DIR ? Collections.<FileRef>emptyList() : list(romfsDir); }

        public String versionString() {
            return (version >>> 16) + "." + ((version >>> 8) & 0xFF) + "." + (version & 0xFF);
        }
    }

    /** The metadata a package can carry (SPEC section 5). */
    public static final class Meta {
        public byte[] npdm, nacp, icon, buildId;
        public String name, displayVersion, publisher;
        public final Map<String, String> names = new LinkedHashMap<>();
        public final Map<String, byte[]> icons = new LinkedHashMap<>();

        static Meta parse(byte[] b, int shift) {
            Meta m = new Meta();
            int p = 0;
            while (p + 8 <= b.length) {
                int type = Bin.le16(b, p) + shift;
                long size = Bin.le32(b, p + 4) & 0xFFFFFFFFL;
                if (p + 8 + size > b.length) break;
                byte[] v = Arrays.copyOfRange(b, p + 8, p + 8 + (int) size);
                switch (type) {
                    case 1: m.npdm = v; break;
                    case 2: m.nacp = v; break;
                    case 3: m.icon = v; break;
                    case 4: m.displayVersion = utf8(v); break;
                    case 5: m.name = utf8(v); break;
                    case 6: m.publisher = utf8(v); break;
                    case 7: m.buildId = v; break;
                    case 9: localized(v, m.names, null); break;
                    case 10: localized(v, null, m.icons); break;
                    default: break;  // unknown types are skipped
                }
                p += 8 + (int) size;
            }
            return m;
        }

        private static void localized(byte[] v, Map<String, String> names, Map<String, byte[]> icons) {
            int p = 0;
            while (p + 1 <= v.length) {
                int ll = v[p] & 0xFF;
                if (p + 1 + ll + 4 > v.length) return;
                String lang = new String(v, p + 1, ll, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
                long dl = Bin.le32(v, p + 1 + ll) & 0xFFFFFFFFL;
                int d = p + 1 + ll + 4;
                if (d + dl > v.length) return;
                if (!lang.isEmpty()) {
                    if (names != null) names.putIfAbsent(lang, new String(v, d, (int) dl, StandardCharsets.UTF_8));
                    else icons.putIfAbsent(lang, Arrays.copyOfRange(v, d, d + (int) dl));
                }
                p = d + (int) dl;
            }
        }

        /** The title in English if it has one, else the default, else any; from the NACP last. */
        public String bestName() {
            String n = pick(names, null);
            if (n == null || n.isEmpty()) n = name;
            if ((n == null || n.isEmpty()) && !names.isEmpty()) n = names.values().iterator().next();
            if ((n == null || n.isEmpty()) && nacp != null) n = com.nxdump.core.Meta.nacpName(nacp);
            return n == null ? "" : n.trim();
        }

        public byte[] bestIcon() {
            if (icon != null && icon.length > 0) return icon;
            byte[] i = pick(icons, null);
            if (i == null && !icons.isEmpty()) i = icons.values().iterator().next();
            return i;
        }

        public String bestVersion() {
            if (displayVersion != null && !displayVersion.isEmpty()) return displayVersion.trim();
            return nacp != null ? com.nxdump.core.Meta.nacpVersion(nacp) : "";
        }

        private static <T> T pick(Map<String, T> m, T none) {
            for (String k : new String[] {"en-us", "en", "en-gb"}) if (m.containsKey(k)) return m.get(k);
            for (Map.Entry<String, T> e : m.entrySet()) if (e.getKey().startsWith("en")) return e.getValue();
            return none;
        }

        public boolean isEmpty() {
            return npdm == null && nacp == null && icon == null && name == null && displayVersion == null
                    && publisher == null && names.isEmpty() && icons.isEmpty();
        }
    }

    // ---- files -------------------------------------------------------------------------------------------------------

    public static final class FileRef {
        public final String path;
        public final long size, offset, stored;
        public final int codec;
        final byte[] sha256;

        FileRef(String path, long size, long offset, long stored, int codec, byte[] sha256) {
            this.path = path; this.size = size; this.offset = offset; this.stored = stored; this.codec = codec; this.sha256 = sha256;
        }
    }

    private String name(long off, long len) { return new String(pool, (int) off, (int) len, StandardCharsets.UTF_8); }

    /** Every file under a directory, depth first, paths relative to it ('/'-separated). */
    List<FileRef> list(int dir) throws IOException {
        List<FileRef> out = new ArrayList<>();
        walk(dir, "", out, 0);
        return out;
    }

    private void walk(int dir, String prefix, List<FileRef> out, int depth) throws IOException {
        if (depth > 64) throw bad("directories nested too deep");
        int first = (int) dirs[dir * 4 + 2], count = (int) dirs[dir * 4 + 3];
        for (int i = 0; i < count; i++) {
            long node = children[first + i] & 0xFFFFFFFFL;
            if (node < dirCount) {
                int d = (int) node;
                String n = name(dirs[d * 4], dirs[d * 4 + 1]);
                if (!safe(n)) throw bad("unsafe name \"" + n + "\"");
                walk(d, prefix + n + "/", out, depth + 1);
            } else {
                int r = filesAt + (int) (node - dirCount) * FILE;
                String n = name(Bin.le32(toc, r) & 0xFFFFFFFFL, Bin.le32(toc, r + 4) & 0xFFFFFFFFL);
                if (!safe(n)) throw bad("unsafe name \"" + n + "\"");
                if (n.endsWith(".listing")) continue;  // a dump tool's artifact (SPEC 6.3)
                out.add(new FileRef(prefix + n, Bin.le64(toc, r + 8), Bin.le64(toc, r + 0x10), Bin.le64(toc, r + 0x18),
                        toc[r + 0x40] & 0xFF, Arrays.copyOfRange(toc, r + 0x20, r + 0x40)));
            }
        }
    }

    /** Names are labels, never paths (SPEC 6.1): no separators, no "." / "..". */
    private static boolean safe(String n) {
        return !n.isEmpty() && !n.equals(".") && !n.equals("..") && n.indexOf('/') < 0 && n.indexOf('\\') < 0 && n.indexOf(0) < 0;
    }

    /**
     * The file's contents as a Source of its (decompressed) size. Meant to be read from the start to the end in order
     * (as extraction does): its SHA-256 is checked on the way and a mismatch throws when the end is reached. Reading
     * backwards starts the decoding over.
     */
    public Source open(FileRef f) { return new FileSource(f); }

    private final class FileSource implements Source {
        private final FileRef f;
        private Zstd z;
        private long at;  // next byte the decoder / hash is at
        private MessageDigest md;

        FileSource(FileRef f) { this.f = f; }

        @Override public long size() { return f.size; }

        private void restart() {
            at = 0;
            z = f.codec == 1 ? new Zstd(src, f.offset, f.stored) : null;
            md = digest();
        }

        @Override
        public synchronized void read(long pos, byte[] b, int off, int len) throws IOException {
            if (pos < 0 || len < 0 || pos + len > f.size) throw new EOFException("Read past end of " + f.path);
            if (len == 0) return;
            if (md == null || pos < at) restart();
            if (pos > at) {  // (not used by extraction) decode / hash what's skipped
                byte[] tmp = new byte[(int) Math.min(pos - at, 1 << 16)];
                while (at < pos) {
                    int n = (int) Math.min(pos - at, tmp.length);
                    fill(tmp, 0, n);
                }
            }
            fill(b, off, len);
        }

        private void fill(byte[] b, int off, int len) throws IOException {
            if (z == null) src.read(f.offset + at, b, off, len);
            else {
                int got = 0;
                try {
                    while (got < len) {
                        int r = z.read(b, off + got, len - got);
                        if (r < 0) throw new NxException("decompresses shorter than its size");
                        got += r;
                    }
                } catch (NxException e) {
                    throw new NxException(fileName + ": " + f.path + " is damaged (" + e.getMessage() + ")");
                }
            }
            md.update(b, off, len);
            at += len;
            if (at == f.size) {
                if (z != null && z.read(new byte[1], 0, 1) >= 0)
                    throw new NxException(fileName + ": " + f.path + " decompresses longer than its size");
                if (!MessageDigest.isEqual(md.digest(), f.sha256))
                    throw new NxException(fileName + ": " + f.path + " is damaged (SHA-256 mismatch)");
                md = null;  // checked; reading it again starts over
            }
        }
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static byte[] sha256(byte[] b, int off, int len) {
        MessageDigest md = digest();
        md.update(b, off, len);
        return md.digest();
    }

    private static String utf8(byte[] v) { return new String(v, StandardCharsets.UTF_8); }
}
