#!/usr/bin/env python3
"""Writes test NUP files (SPEC.md v1) and what extracting them must give, for NupTest.java.

Files are stored raw, and as zstd frames when libzstd is installed (ctypes; levels 1, 3, 19, with and without the
content size), so the Java zstd decoder is checked against the reference library. Two copies of the game: metadata
types numbered as SPEC.md says (from 1) and as the reference packer writes them (from 0).
"""
import ctypes, ctypes.util, hashlib, os, random, struct, sys

out = sys.argv[1]
random.seed(11)
lib = ctypes.util.find_library('zstd')
z = ctypes.CDLL(lib) if lib else None
if z:
    z.ZSTD_compressBound.restype = ctypes.c_size_t
    z.ZSTD_compressBound.argtypes = [ctypes.c_size_t]
    z.ZSTD_createCCtx.restype = ctypes.c_void_p
    z.ZSTD_CCtx_setParameter.argtypes = [ctypes.c_void_p, ctypes.c_int, ctypes.c_int]
    z.ZSTD_compress2.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_size_t, ctypes.c_char_p, ctypes.c_size_t]
    z.ZSTD_compress2.restype = ctypes.c_size_t
    z.ZSTD_freeCCtx.argtypes = [ctypes.c_void_p]

def zstd(data, level, size=True):
    c = z.ZSTD_createCCtx()
    z.ZSTD_CCtx_setParameter(c, 100, level)
    z.ZSTD_CCtx_setParameter(c, 200, 1 if size else 0)
    cap = z.ZSTD_compressBound(len(data)); b = ctypes.create_string_buffer(cap)
    n = z.ZSTD_compress2(c, b, cap, data, len(data)); z.ZSTD_freeCCtx(c)
    return b.raw[:n]

WORDS = ['alpha', 'beta', 'gamma', 'delta', 'kappa', 'omega', 'zeta', 'sigma']
def text(n): return ' '.join(random.choice(WORDS) for _ in range(n // 5 + 1)).encode()[:n]
def mix(n):
    b = bytearray()
    while len(b) < n:
        k = random.randint(1, 4000); r = random.random()
        b += os.urandom(k) if r < .3 else bytes([random.randint(0, 255)]) * k if r < .5 else \
            b[-random.randint(1, len(b)):][:k] if r < .8 and b else text(k)
    return bytes(b[:n])

def tlvs(items, shift):
    return b''.join(struct.pack('<HHI', t - shift, 0, len(v)) + v for t, v in items)

def write(path, packages, shift):
    """packages: (title_id, version, kind, flags, {'exefs': {path: data}, 'romfs': {...}}, meta items)"""
    dirs, files, children, pool, blobs = [], [], [], bytearray(), []
    def s(name):
        b = name.encode(); o = len(pool); pool.extend(b); return o, len(b)
    def build_dir(name, tree):  # tree: {name: bytes | dict}; returns dir index; children laid out contiguously
        idx = len(dirs); dirs.append(None)
        kids = sorted(tree.items(), key=lambda kv: kv[0].encode())
        ids = []
        for n, v in kids:
            if isinstance(v, dict): ids.append(('d', build_dir(n, v)))
            else:
                files.append((n, v)); ids.append(('f', len(files) - 1))
        dirs[idx] = (name, ids)
        return idx
    recs = []
    for tid, ver, kind, flags, trees, meta in packages:
        root = {}
        for top, t in trees.items():
            node = root.setdefault(top, {})
            for p, data in t.items():
                parts = p.split('/'); cur = node
                for d in parts[:-1]: cur = cur.setdefault(d, {})
                cur[parts[-1]] = data
        before = len(dirs)
        r = build_dir('', root)
        ex = rf = 0xFFFFFFFF
        for d in range(before, len(dirs)):
            if dirs[d][0] == 'exefs' and ex == 0xFFFFFFFF and d in [i for t, i in dirs[r][1] if t == 'd']: ex = d
            if dirs[d][0] == 'romfs' and rf == 0xFFFFFFFF and d in [i for t, i in dirs[r][1] if t == 'd']: rf = d
        recs.append([tid, r, ex, rf, ver, kind, flags, tlvs(meta, shift)])
    nd, nf = len(dirs), len(files)
    slot = 0; drecs = []
    for name, ids in dirs:
        o, l = s(name); drecs.append((o, l, slot, len(ids))); slot += len(ids)
        children.extend(i if t == 'd' else nd + i for t, i in ids)
    names = [s(n) for n, _ in files]
    head = 0x30 + len(recs) * 0x40 + nd * 0x18 + nf * 0x50 + len(children) * 4
    toc_size = head + len(pool)
    blob = (0x80 + toc_size + 15) & ~15
    # blobs: extents (16-aligned), dedup by sha, then the meta blocks
    data = bytearray(); ext = []; seen = {}
    for i, (n, d) in enumerate(files):
        h = hashlib.sha256(d).digest()
        if not d: ext.append((0, 0, 0, h)); continue
        if h in seen: ext.append(seen[h]); continue
        payload, codec = d, 0
        if z:
            c = zstd(d, [1, 3, 19][i % 3], size=(i % 4 != 3))
            if len(c) < len(d): payload, codec = c, 1
        while len(data) % 16: data.append(0)
        e = (blob + len(data), len(payload), codec, h); data += payload; ext.append(e); seen[h] = e
    for r in recs:
        m = r[7]
        if m:
            off = blob + len(data); data += m; r[7] = (off, len(m))
        else: r[7] = (0, 0)
    toc = bytearray(struct.pack('<4sIQQQQQ', b'TOC\x01', len(recs), nd, nf, head, len(pool), 0))
    for tid, root, ex, rf, ver, kind, flags, (mo, ms) in recs:
        toc += struct.pack('<QIIIIBBHIQI20x', tid, root, ex, rf, ver, kind, flags, 0, 0, mo, ms)
    for d in drecs: toc += struct.pack('<IIIIQ', *d, 0)
    for (o, l), (off, esz, codec, h), (n, d) in zip(names, ext, files):
        toc += struct.pack('<IIQQQ32sBBH12x', o, l, len(d), off, esz, h, codec, 0, 0)
    for c in children: toc += struct.pack('<I', c)
    toc += pool
    assert len(toc) == toc_size
    uuid = hashlib.sha256(b''.join(struct.pack('<QIB', r[0], r[4], r[5]) for r in recs)).digest()[:16]
    total = blob + len(data)
    sb = struct.pack('<4sHHQQ32sQQII16s32x', b'NUP\x01', 0x80, 1, 0x80, toc_size, hashlib.sha256(toc).digest(), blob,
                     total, len(recs), 0, uuid)
    with open(path, 'wb') as f:
        f.write(sb); f.write(toc); f.write(b'\0' * (blob - 0x80 - toc_size)); f.write(data)

def save(root, files):
    for p, d in files.items():
        q = os.path.join(out, root, p); os.makedirs(os.path.dirname(q), exist_ok=True)
        open(q, 'wb').write(d)

TID, DLC1, DLC2 = 0x040074A01BF12000, 0x040074A01BF13001, 0x040074A01BF13002
base_ex = {'main': b'NSO0' + bytes(0x3C) + os.urandom(32) + mix(150000), 'main.npdm': b'META' + bytes(60), 'rtld': os.urandom(9000)}
shared = text(12000)
base_rom = {'data/a.bin': text(250000), 'data/deep/x/y/z.txt': text(777), 'big.bin': mix(3_000_000), 'rand.bin': os.urandom(70000),
            'empty.dat': b'', 'same1.bin': shared, 'same2.bin': shared, 'ünï ファイル.txt': 'héllo'.encode(), 'x.listing': b'junk'}
upd_ex = {'main': b'NSO0' + bytes(0x3C) + os.urandom(32) + mix(160000), 'main.npdm': b'META' + bytes(60)}
upd_rom = {'data/a.bin': text(260000), 'new.bin': mix(50000)}
dlc1a, dlc1b, dlc2 = {'d1.bin': text(40000)}, {'sub/d2.bin': os.urandom(3000)}, {'o.bin': text(100)}
meta = [(1, base_ex['main.npdm']), (3, b'\xff\xd8\xff\xe0icon'), (4, b'1.0.1'), (5, 'Test Game'.encode()), (6, b'Acme'),
        (7, os.urandom(32)), (9, bytes([2]) + b'ja' + struct.pack('<I', 9) + 'テスト'.encode())]
pk = [(TID, 0, 0, 0, {'exefs': base_ex, 'romfs': base_rom}, meta),
      (TID, 0x10000, 1, 0, {'exefs': upd_ex, 'romfs': upd_rom}, [(7, os.urandom(32))]),
      (DLC1, 0, 2, 0, {'romfs': dlc1a}, []), (DLC1, 0, 2, 0, {'romfs': dlc1b}, []), (DLC2, 0, 2, 0, {'romfs': dlc2}, [])]
write(os.path.join(out, 'game.nup'), pk, 0)
write(os.path.join(out, 'game_ref.nup'), pk, 1)
write(os.path.join(out, 'update_only.nup'), [(TID, 0x10000, 1, 1, {'exefs': upd_ex, 'romfs': upd_rom}, [])], 0)
nolist = {k: v for k, v in base_rom.items() if not k.endswith('.listing')}
merged_rom = dict(nolist); merged_rom.update(upd_rom)
save('exp_nup_base', {**{'exefs/' + k: v for k, v in base_ex.items()}, **{'romfs/' + k: v for k, v in nolist.items()}})
save('exp_nup_merged', {**{'exefs/' + k: v for k, v in upd_ex.items()}, **{'romfs/' + k: v for k, v in merged_rom.items()}})
save('exp_nup_dlc', {'dlc/%016X/romfs/d1.bin' % DLC1: dlc1a['d1.bin'], 'dlc/%016X/romfs_2/sub/d2.bin' % DLC1: dlc1b['sub/d2.bin'],
                     'dlc/%016X/romfs/o.bin' % DLC2: dlc2['o.bin']})
print('NUP test files written' + ('' if z else ' (raw only: no libzstd)'))
