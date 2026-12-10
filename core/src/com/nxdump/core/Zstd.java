package com.nxdump.core;

import java.io.EOFException;
import java.io.IOException;

/**
 * A streaming Zstandard decoder (RFC 8878), in plain Java: NUP files keep their contents as zstd frames.
 * Decodes one region of a {@link Source} (one or more frames, skippable frames skipped) block by block, keeping only
 * the frame's window of history, so a file of any size is decoded in a few MB. No dictionaries (NUP never uses them).
 * The frame checksum (XXH64) isn't checked: NUP keeps a SHA-256 of every file, which the reader checks instead.
 */
public final class Zstd {
    private static final int MAGIC = 0xFD2FB528, SKIPPABLE = 0x184D2A50, SKIPPABLE_MASK = 0xFFFFFFF0;
    private static final int BLOCK_MAX = 128 << 10;
    /** Largest window accepted (the format allows up to 3.75 TB; encoders use at most 128 MB without --long). */
    private static final long WINDOW_LIMIT = 1L << 30;

    private final Source src;
    private long inPos;
    private final long inEnd;

    // output: decoded bytes [0, outLen) of which [readPos, outLen) not yet handed out; the history before readPos is
    // kept for matches (up to the window)
    private byte[] out = new byte[0];
    private int outLen, readPos;
    private int window;
    private boolean inFrame, lastBlock, frameChecksum, done;
    private long frameLeft;  // content size still to come when the frame says it (-1: not said)

    // frame state carried between blocks
    private final int[] reps = new int[3];
    private Huffman huf;
    private Fse llTable, ofTable, mlTable;
    private final byte[] block = new byte[BLOCK_MAX + 8];
    private final byte[] literals = new byte[BLOCK_MAX + 8];

    public Zstd(Source src, long offset, long length) {
        this.src = src;
        this.inPos = offset;
        this.inEnd = offset + length;
    }

    /** Reads up to len decoded bytes; -1 at the end of the data. */
    public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        while (readPos == outLen) {
            if (done) return -1;
            next();
        }
        int n = Math.min(len, outLen - readPos);
        System.arraycopy(out, readPos, b, off, n);
        readPos += n;
        return n;
    }

    /** Skips n decoded bytes (decoding them). */
    public void skip(long n) throws IOException {
        byte[] tmp = new byte[(int) Math.min(n, 1 << 16)];
        while (n > 0) {
            int r = read(tmp, 0, (int) Math.min(n, tmp.length));
            if (r < 0) throw new EOFException("zstd data ends early");
            n -= r;
        }
    }

    // ---- frames and blocks ------------------------------------------------------------------------------------------

    private byte[] in(int n) throws IOException {
        if (inPos + n > inEnd) throw new NxException("zstd data is cut short");
        byte[] b = src.read(inPos, n);
        inPos += n;
        return b;
    }

    private void next() throws IOException {
        if (!inFrame) {
            if (inPos >= inEnd) { done = true; return; }
            startFrame();
            return;
        }
        if (lastBlock) {
            if (frameChecksum) in(4);
            if (frameLeft > 0) throw new NxException("zstd frame is shorter than its content size");
            inFrame = false;
            return;
        }
        byte[] h = in(3);
        int hdr = (h[0] & 0xFF) | (h[1] & 0xFF) << 8 | (h[2] & 0xFF) << 16;
        lastBlock = (hdr & 1) != 0;
        int type = (hdr >>> 1) & 3, size = hdr >>> 3;
        int max = Math.min(window, BLOCK_MAX);
        // room for this block: keep the window before the write position, drop the rest (all of it was read)
        if (outLen + max > out.length) {
            int keep = Math.min(window, outLen);
            System.arraycopy(out, outLen - keep, out, 0, keep);
            outLen = keep;
            readPos = keep;
        }
        int start = outLen;
        switch (type) {
            case 0: {  // raw
                if (size > max) throw new NxException("zstd raw block too big");
                if (inPos + size > inEnd) throw new NxException("zstd data is cut short");
                src.read(inPos, out, outLen, size);
                inPos += size;
                outLen += size;
                break;
            }
            case 1: {  // RLE
                if (size > max) throw new NxException("zstd RLE block too big");
                byte v = in(1)[0];
                java.util.Arrays.fill(out, outLen, outLen + size, v);
                outLen += size;
                break;
            }
            case 2: {  // compressed
                if (size > max) throw new NxException("zstd block too big");
                if (inPos + size > inEnd) throw new NxException("zstd data is cut short");
                src.read(inPos, block, 0, size);
                inPos += size;
                compressedBlock(size, max);
                break;
            }
            default:
                throw new NxException("zstd block of a reserved type");
        }
        frameOut += outLen - start;
        if (frameLeft >= 0) {
            frameLeft -= outLen - start;
            if (frameLeft < 0) throw new NxException("zstd frame is longer than its content size");
        }
    }

    private void startFrame() throws IOException {
        int magic = le32(in(4), 0);
        if ((magic & SKIPPABLE_MASK) == SKIPPABLE) {
            long n = le32(in(4), 0) & 0xFFFFFFFFL;
            if (inPos + n > inEnd) throw new NxException("zstd skippable frame is cut short");
            inPos += n;
            return;
        }
        if (magic != MAGIC) throw new NxException("not zstd data");
        int fhd = in(1)[0] & 0xFF;
        int fcsFlag = fhd >>> 6;
        boolean single = (fhd & 0x20) != 0;
        if ((fhd & 0x08) != 0) throw new NxException("zstd frame header uses a reserved bit");
        frameChecksum = (fhd & 0x04) != 0;
        int dictFlag = fhd & 3;
        long win = 0;
        if (!single) {
            int wd = in(1)[0] & 0xFF;
            long base = 1L << (10 + (wd >>> 3));
            win = base + (base >>> 3) * (wd & 7);
        }
        int dictBytes = dictFlag == 0 ? 0 : dictFlag == 1 ? 1 : dictFlag == 2 ? 2 : 4;
        if (dictBytes > 0) {
            long id = 0;
            byte[] d = in(dictBytes);
            for (int i = dictBytes - 1; i >= 0; i--) id = id << 8 | (d[i] & 0xFF);
            if (id != 0) throw new NxException("zstd frame needs a dictionary");
        }
        int fcsBytes = fcsFlag == 0 ? (single ? 1 : 0) : fcsFlag == 1 ? 2 : fcsFlag == 2 ? 4 : 8;
        long fcs = -1;
        if (fcsBytes > 0) {
            byte[] f = in(fcsBytes);
            fcs = 0;
            for (int i = fcsBytes - 1; i >= 0; i--) fcs = fcs << 8 | (f[i] & 0xFF);
            if (fcsBytes == 2) fcs += 256;
            if (fcs < 0) throw new NxException("zstd content size too big");
        }
        if (single) win = fcs;
        if (fcs >= 0 && fcs < win) win = Math.max(fcs, 1);  // (a window bigger than the whole content is never used)
        if (win > WINDOW_LIMIT) throw new NxException("zstd window too big (" + (win >> 20) + " MB)");
        window = (int) Math.max(win, 1);
        int cap = window + 2 * Math.min(window, BLOCK_MAX) + 64;
        if (out.length < cap) {
            byte[] bigger = new byte[cap];
            System.arraycopy(out, 0, bigger, 0, outLen);
            out = bigger;
        }
        // a new frame: no history from the one before (matches never reach back past its start)
        int keep = outLen - readPos;
        System.arraycopy(out, readPos, out, 0, keep);
        outLen = keep;
        readPos = 0;
        frameOut = 0;
        frameLeft = fcs;
        reps[0] = 1;
        reps[1] = 4;
        reps[2] = 8;
        huf = null;
        llTable = ofTable = mlTable = null;
        inFrame = true;
        lastBlock = false;
    }

    private long frameOut;  // bytes this frame has decoded before the current block

    // ---- compressed blocks ------------------------------------------------------------------------------------------

    private void compressedBlock(int size, int max) throws IOException {
        byte[] b = block;
        int p = 0;
        // literals section
        int b0 = b[0] & 0xFF;
        int ltype = b0 & 3, sf = (b0 >>> 2) & 3;
        int regen, comp = 0, hsize;
        if (ltype < 2) {
            if (sf == 0 || sf == 2) { regen = b0 >>> 3; hsize = 1; }
            else if (sf == 1) { regen = (b0 >>> 4) + ((b[1] & 0xFF) << 4); hsize = 2; }
            else { regen = (b0 >>> 4) + ((b[1] & 0xFF) << 4) + ((b[2] & 0xFF) << 12); hsize = 3; }
        } else {
            if (sf <= 1) {
                int v = b0 | (b[1] & 0xFF) << 8 | (b[2] & 0xFF) << 16;
                regen = (v >>> 4) & 0x3FF; comp = (v >>> 14) & 0x3FF; hsize = 3;
            } else if (sf == 2) {
                int v = le32(b, 0);
                regen = (v >>> 4) & 0x3FFF; comp = (v >>> 18) & 0x3FFF; hsize = 4;
            } else {
                long v = (le32(b, 0) & 0xFFFFFFFFL) | (long) (b[4] & 0xFF) << 32;
                regen = (int) ((v >>> 4) & 0x3FFFF); comp = (int) ((v >>> 22) & 0x3FFFF); hsize = 5;
            }
        }
        if (regen > BLOCK_MAX) throw new NxException("zstd literals too long");
        p = hsize;
        switch (ltype) {
            case 0:
                if (p + regen > size) throw new NxException("zstd literals cut short");
                System.arraycopy(b, p, literals, 0, regen);
                p += regen;
                break;
            case 1:
                if (p + 1 > size) throw new NxException("zstd literals cut short");
                java.util.Arrays.fill(literals, 0, regen, b[p]);
                p += 1;
                break;
            default: {
                if (p + comp > size) throw new NxException("zstd literals cut short");
                int q = p, end = p + comp;
                if (ltype == 2) {
                    huf = new Huffman();
                    q = huf.read(b, q, end);
                } else if (huf == null) {
                    throw new NxException("zstd treeless literals without a tree");
                }
                if (sf == 0) huf.decode(b, q, end, literals, 0, regen);
                else huf.decode4(b, q, end, literals, regen);
                p = end;
            }
        }
        // sequences section
        if (p >= size) throw new NxException("zstd sequences section missing");
        int nb = b[p++] & 0xFF;
        int nbSeq;
        if (nb == 0) nbSeq = 0;
        else if (nb < 128) nbSeq = nb;
        else if (nb < 255) nbSeq = ((nb - 128) << 8) + (b[p++] & 0xFF);
        else { nbSeq = (b[p] & 0xFF) + ((b[p + 1] & 0xFF) << 8) + 0x7F00; p += 2; }
        int o = outLen;
        int lit = 0;
        if (nbSeq > 0) {
            int modes = b[p++] & 0xFF;
            if ((modes & 3) != 0) throw new NxException("zstd reserved sequence mode bits");
            int[] pp = {p};
            llTable = table(modes >>> 6, b, pp, size, llTable, LL_DEFAULT, 6, 35, 9);
            ofTable = table((modes >>> 4) & 3, b, pp, size, ofTable, OF_DEFAULT, 5, 31, 8);
            mlTable = table((modes >>> 2) & 3, b, pp, size, mlTable, ML_DEFAULT, 6, 52, 9);
            p = pp[0];
            Bits br = new Bits(b, p, size);
            int ll = br.read(llTable.log), of = br.read(ofTable.log), ml = br.read(mlTable.log);
            int limit = o + max;
            for (int s = 0; s < nbSeq; s++) {
                int ofCode = ofTable.sym[of], llCode = llTable.sym[ll], mlCode = mlTable.sym[ml];
                if (ofCode > 31) throw new NxException("zstd offset code too big");
                long ofv = (1L << ofCode) + br.readLong(ofCode);
                int mlen = ML_BASE[mlCode] + br.read(ML_BITS[mlCode]);
                int llen = LL_BASE[llCode] + br.read(LL_BITS[llCode]);
                int offset;
                if (ofv > 3) {
                    if (ofv - 3 > Integer.MAX_VALUE) throw new NxException("zstd offset too far");
                    offset = (int) (ofv - 3);
                    reps[2] = reps[1]; reps[1] = reps[0]; reps[0] = offset;
                } else {
                    int idx = (int) ofv - 1 + (llen == 0 ? 1 : 0);
                    if (idx == 0) offset = reps[0];
                    else {
                        offset = idx == 3 ? reps[0] - 1 : reps[idx];
                        if (offset == 0) offset = 1;
                        if (idx > 1) reps[2] = reps[1];
                        reps[1] = reps[0];
                        reps[0] = offset;
                    }
                }
                if (s + 1 < nbSeq) {  // states: literal lengths, match lengths, offsets
                    ll = llTable.next(ll, br);
                    ml = mlTable.next(ml, br);
                    of = ofTable.next(of, br);
                }
                // execute: literals, then the match
                if (lit + llen > regen) throw new NxException("zstd sequence takes more literals than there are");
                if (o + llen + mlen > limit) throw new NxException("zstd block decodes too long");
                System.arraycopy(literals, lit, out, o, llen);
                lit += llen;
                o += llen;
                if (offset > frameOut + (o - outLen) || offset > o) throw new NxException("zstd match reaches before the data");
                if (offset > window) throw new NxException("zstd match reaches past the window");
                int from = o - offset;
                if (offset >= mlen) {
                    System.arraycopy(out, from, out, o, mlen);
                } else {
                    for (int k = 0; k < mlen; k++) out[o + k] = out[from + k];
                }
                o += mlen;
            }
            if (!br.done()) throw new NxException("zstd sequences don't use up their bitstream");
        }
        int rest = regen - lit;
        if (o + rest > outLen + max) throw new NxException("zstd block decodes too long");
        System.arraycopy(literals, lit, out, o, rest);
        outLen = o + rest;
    }

    // ---- FSE ---------------------------------------------------------------------------------------------------------

    private static final short[] LL_DEFAULT = {4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1, 2, 2, 2, 2, 2, 2, 2, 2, 2, 3,
            2, 1, 1, 1, 1, 1, -1, -1, -1, -1};
    private static final short[] ML_DEFAULT = {1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1};
    private static final short[] OF_DEFAULT = {1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1,
            -1, -1, -1, -1};
    private static final int[] LL_BASE = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 18, 20, 22, 24, 28, 32,
            40, 48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536};
    private static final int[] LL_BITS = {0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8,
            9, 10, 11, 12, 13, 14, 15, 16};
    private static final int[] ML_BASE = new int[53], ML_BITS = new int[53];

    static {
        for (int i = 0; i < 32; i++) ML_BASE[i] = i + 3;
        int[] base = {35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539};
        int[] bits = {1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16};
        for (int i = 0; i < base.length; i++) { ML_BASE[32 + i] = base[i]; ML_BITS[32 + i] = bits[i]; }
    }

    private static final Fse LL_PRE = Fse.build(LL_DEFAULT, 35, 6), ML_PRE = Fse.build(ML_DEFAULT, 52, 6),
            OF_PRE = Fse.build(OF_DEFAULT, 28, 5);

    private Fse table(int mode, byte[] b, int[] p, int end, Fse previous, short[] def, int defLog, int maxSym, int maxLog)
            throws IOException {
        switch (mode) {
            case 0:
                return def == LL_DEFAULT ? LL_PRE : def == ML_DEFAULT ? ML_PRE : OF_PRE;
            case 1: {
                if (p[0] >= end) throw new NxException("zstd RLE table cut short");
                int s = b[p[0]++] & 0xFF;
                if (s > maxSym) throw new NxException("zstd RLE symbol out of range");
                return Fse.rle(s);
            }
            case 2: {
                short[] norm = new short[maxSym + 1];
                int[] info = new int[2];  // symbols used, table log
                p[0] += Fse.readCounts(b, p[0], end, norm, maxSym, info);
                if (info[1] > maxLog) throw new NxException("zstd table accuracy too high");
                return Fse.build(norm, info[0], info[1]);
            }
            default:
                if (previous == null) throw new NxException("zstd repeats a table that isn't there");
                return previous;
        }
    }

    static final class Fse {
        int log;
        int[] sym, bits, base;

        static Fse rle(int s) {
            Fse f = new Fse();
            f.log = 0;
            f.sym = new int[] {s};
            f.bits = new int[] {0};
            f.base = new int[] {0};
            return f;
        }

        int next(int state, Bits br) { return base[state] + br.read(bits[state]); }

        /** Normalized counts (FSE table description) at b[p..end); returns the bytes used. info = {last symbol, log}. */
        static int readCounts(byte[] b, int p, int end, short[] norm, int maxSym, int[] info) throws IOException {
            long bp = 0;
            int log = (int) peek(b, p, end, bp, 4) + 5;
            bp += 4;
            if (log > 15) throw new NxException("zstd table accuracy too high");
            int remaining = (1 << log) + 1, threshold = 1 << log, nbBits = log + 1, s = 0;
            boolean zero = false;
            while (remaining > 1 && s <= maxSym) {
                if (zero) {
                    int n0 = s;
                    for (;;) {
                        int r = (int) peek(b, p, end, bp, 2);
                        bp += 2;
                        n0 += r;
                        if (r != 3) break;
                    }
                    if (n0 > maxSym) throw new NxException("zstd table has too many symbols");
                    while (s < n0) norm[s++] = 0;
                    if (s > maxSym) break;
                }
                int maxv = (2 * threshold - 1) - remaining;
                int v = (int) peek(b, p, end, bp, nbBits);
                int count;
                if ((v & (threshold - 1)) < maxv) {
                    count = v & (threshold - 1);
                    bp += nbBits - 1;
                } else {
                    count = v & (2 * threshold - 1);
                    if (count >= threshold) count -= maxv;
                    bp += nbBits;
                }
                count--;
                remaining -= count < 0 ? -count : count;
                norm[s++] = (short) count;
                zero = count == 0;
                while (remaining < threshold) { nbBits--; threshold >>= 1; }
            }
            if (remaining != 1) throw new NxException("zstd table counts don't add up");
            if (p + (bp + 7) / 8 > end) throw new NxException("zstd table description cut short");
            info[0] = s - 1;
            info[1] = log;
            return (int) ((bp + 7) / 8);
        }

        /** n bits at bit position bp of b[p..end), forward (bytes past end read as zero). */
        private static long peek(byte[] b, int p, int end, long bp, int n) {
            long v = 0;
            int first = (int) (bp >>> 3), shift = (int) (bp & 7);
            for (int i = 0; i < 4; i++) {
                int at = p + first + i;
                if (at < end) v |= (long) (b[at] & 0xFF) << (8 * i);
            }
            return (v >>> shift) & ((1L << n) - 1);
        }

        static Fse build(short[] norm, int maxSym, int log) {
            int size = 1 << log;
            Fse f = new Fse();
            f.log = log;
            f.sym = new int[size];
            f.bits = new int[size];
            f.base = new int[size];
            int[] next = new int[maxSym + 1];
            int high = size - 1;
            for (int s = 0; s <= maxSym; s++) {
                if (norm[s] == -1) { f.sym[high--] = s; next[s] = 1; }
                else next[s] = Math.max(norm[s], 0);
            }
            int step = (size >>> 1) + (size >>> 3) + 3, mask = size - 1, pos = 0;
            for (int s = 0; s <= maxSym; s++)
                for (int i = 0; i < norm[s]; i++) {
                    f.sym[pos] = s;
                    do pos = (pos + step) & mask; while (pos > high);
                }
            for (int u = 0; u < size; u++) {
                int s = f.sym[u];
                int ns = next[s]++;
                int nb = log - (31 - Integer.numberOfLeadingZeros(ns));
                f.bits[u] = nb;
                f.base[u] = (ns << nb) - size;
            }
            return f;
        }
    }

    // ---- backward bitstream ------------------------------------------------------------------------------------------

    static final class Bits {
        private final byte[] b;
        private final int start, len;
        private long pos;  // bits still to read, counting down

        Bits(byte[] b, int start, int end) throws IOException {
            this.b = b;
            this.start = start;
            this.len = end - start;
            if (len <= 0) throw new NxException("zstd bitstream empty");
            int last = b[end - 1] & 0xFF;
            if (last == 0) throw new NxException("zstd bitstream has no end mark");
            pos = (long) (len - 1) * 8 + (31 - Integer.numberOfLeadingZeros(last));
        }

        private long window(long at, int n) {  // n bits at [at, at + n), at >= 0, n <= 56
            int first = (int) (at >>> 3), shift = (int) (at & 7);
            long v;
            if (first + 8 <= len) {
                int k = start + first;
                v = (b[k] & 0xFFL) | (b[k + 1] & 0xFFL) << 8 | (b[k + 2] & 0xFFL) << 16 | (b[k + 3] & 0xFFL) << 24
                        | (b[k + 4] & 0xFFL) << 32 | (b[k + 5] & 0xFFL) << 40 | (b[k + 6] & 0xFFL) << 48
                        | (b[k + 7] & 0xFFL) << 56;
            } else {
                v = 0;
                for (int i = 0; first + i < len && i < 8; i++) v |= (b[start + first + i] & 0xFFL) << (8 * i);
            }
            return (v >>> shift) & ((1L << n) - 1);
        }

        long peek(int n) {
            if (n == 0) return 0;
            if (pos >= n) return window(pos - n, n);
            if (pos <= 0) return 0;
            return window(0, (int) pos) << (n - pos);
        }

        int read(int n) { return (int) readLong(n); }

        long readLong(int n) {
            if (n == 0) return 0;
            long v = peek(n);
            pos -= n;
            return v;
        }

        void skip(int n) { pos -= n; }

        boolean overflow() { return pos < 0; }

        boolean done() { return pos == 0; }
    }

    // ---- Huffman literals --------------------------------------------------------------------------------------------

    static final class Huffman {
        int log;
        byte[] sym;
        byte[] bits;

        /** The tree description at b[p..end); returns where the streams start. */
        int read(byte[] b, int p, int end) throws IOException {
            if (p >= end) throw new NxException("zstd Huffman tree missing");
            int hb = b[p++] & 0xFF;
            int[] w = new int[256];
            int n;
            if (hb < 128) {  // weights FSE-compressed in hb bytes
                if (p + hb > end) throw new NxException("zstd Huffman tree cut short");
                short[] norm = new short[256];
                int[] info = new int[2];
                int used = Fse.readCounts(b, p, p + hb, norm, 255, info);
                if (info[1] > 6) throw new NxException("zstd Huffman weights table too precise");
                Fse t = Fse.build(norm, info[0], info[1]);
                Bits br = new Bits(b, p + used, p + hb);
                int s1 = br.read(t.log), s2 = br.read(t.log);
                n = 0;
                for (;;) {
                    if (n > 254) throw new NxException("zstd Huffman tree has too many weights");
                    w[n++] = t.sym[s1];
                    s1 = t.next(s1, br);
                    if (br.overflow()) { w[n++] = t.sym[s2]; break; }
                    if (n > 254) throw new NxException("zstd Huffman tree has too many weights");
                    w[n++] = t.sym[s2];
                    s2 = t.next(s2, br);
                    if (br.overflow()) { w[n++] = t.sym[s1]; break; }
                }
                p += hb;
            } else {  // weights 4 bits each
                n = hb - 127;
                int bytes = (n + 1) / 2;
                if (p + bytes > end) throw new NxException("zstd Huffman tree cut short");
                for (int i = 0; i < n; i++) {
                    int v = b[p + i / 2] & 0xFF;
                    w[i] = (i & 1) == 0 ? v >>> 4 : v & 15;
                }
                p += bytes;
            }
            // the last weight is implied: what brings the sum to a power of two
            long sum = 0;
            for (int i = 0; i < n; i++) {
                if (w[i] > 11) throw new NxException("zstd Huffman weight too big");
                if (w[i] > 0) sum += 1L << (w[i] - 1);
            }
            if (sum == 0) throw new NxException("zstd Huffman tree is empty");
            int maxBits = 64 - Long.numberOfLeadingZeros(sum);  // next power of two above sum
            long rest = (1L << maxBits) - sum;
            if (Long.bitCount(rest) != 1) throw new NxException("zstd Huffman weights don't add up");
            w[n++] = 64 - Long.numberOfLeadingZeros(rest);  // log2(rest) + 1
            if (maxBits > 11) throw new NxException("zstd Huffman codes too long");
            log = maxBits;
            int size = 1 << log;
            sym = new byte[size];
            bits = new byte[size];
            int[] rankStart = new int[log + 2];
            int[] count = new int[log + 2];
            for (int i = 0; i < n; i++) count[w[i]]++;
            int at = 0;
            for (int k = 1; k <= log; k++) {
                rankStart[k] = at;
                at += count[k] << (k - 1);
            }
            for (int s = 0; s < n; s++) {
                int k = w[s];
                if (k == 0) continue;
                int length = 1 << (k - 1);
                int from = rankStart[k];
                for (int i = from; i < from + length; i++) {
                    sym[i] = (byte) s;
                    bits[i] = (byte) (log + 1 - k);
                }
                rankStart[k] += length;
            }
            return p;
        }

        void decode(byte[] b, int p, int end, byte[] out, int o, int n) throws IOException {
            Bits br = new Bits(b, p, end);
            for (int i = 0; i < n; i++) {
                int v = (int) br.peek(log);
                out[o + i] = sym[v];
                br.skip(bits[v]);
            }
            if (!br.done()) throw new NxException("zstd literals stream doesn't end where it should");
        }

        void decode4(byte[] b, int p, int end, byte[] out, int n) throws IOException {
            if (p + 6 > end) throw new NxException("zstd literals jump table cut short");
            int s1 = (b[p] & 0xFF) | (b[p + 1] & 0xFF) << 8, s2 = (b[p + 2] & 0xFF) | (b[p + 3] & 0xFF) << 8,
                    s3 = (b[p + 4] & 0xFF) | (b[p + 5] & 0xFF) << 8;
            int a = p + 6, bb = a + s1, c = bb + s2, d = c + s3;
            if (d > end) throw new NxException("zstd literals streams cut short");
            int seg = (n + 3) / 4;
            if (3 * seg > n) throw new NxException("zstd literals too short for four streams");
            decode(b, a, bb, out, 0, seg);
            decode(b, bb, c, out, seg, seg);
            decode(b, c, d, out, 2 * seg, seg);
            decode(b, d, end, out, 3 * seg, n - 3 * seg);
        }
    }

    private static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | (b[o + 1] & 0xFF) << 8 | (b[o + 2] & 0xFF) << 16 | (b[o + 3] & 0xFF) << 24;
    }
}
