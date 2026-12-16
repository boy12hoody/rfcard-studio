#!/usr/bin/env python3
"""Pull single partitions out of a remote A/B OTA zip with HTTP range requests, so the modem partition (about
350 MiB) comes without the whole package (about 10 GB). Full OTAs only (REPLACE, REPLACE_BZ, REPLACE_XZ, ZSTD, ZERO).

usage: remote_payload.py URL list
       remote_payload.py URL extract PART [PART...] -o OUTDIR

The headers are the ones the OPLUS CDN wants on its downloadCheck links (as fishing-agents/oplus-ota sends them).
"""
import bz2
import lzma
import struct
import sys
import urllib.request
from pathlib import Path

HEADERS = {"userId": "oplus-ota|16002018", "User-Agent": "okhttp/3.12.12"}


class Remote:
    def __init__(self, url):
        req = urllib.request.Request(url, headers=HEADERS | {"Range": "bytes=0-0"})
        with urllib.request.urlopen(req, timeout=60) as r:
            self.url = r.geturl()
            self.size = int(r.headers["Content-Range"].split("/")[1])

    def read(self, off, n):
        req = urllib.request.Request(self.url, headers=HEADERS | {"Range": f"bytes={off}-{off + n - 1}"})
        with urllib.request.urlopen(req, timeout=300) as r:
            data = r.read()
        assert len(data) == n, (off, n, len(data))
        return data


def zip_entries(rem):
    tail = rem.read(rem.size - 65557, 65557)
    i = tail.rfind(b"PK\x05\x06")
    cd_n, cd_size, cd_off = struct.unpack_from("<HII", tail, i + 10)
    if cd_off == 0xFFFFFFFF or cd_n == 0xFFFF:
        j = tail.rfind(b"PK\x06\x07")
        (z64_off,) = struct.unpack_from("<Q", tail, j + 8)
        z = rem.read(z64_off, 56)
        cd_n, cd_size, cd_off = struct.unpack_from("<QQQ", z, 32)
    cd = rem.read(cd_off, cd_size)
    p, out = 0, {}
    while p < len(cd) and cd[p:p + 4] == b"PK\x01\x02":
        method = struct.unpack_from("<H", cd, p + 10)[0]
        csize, usize = struct.unpack_from("<II", cd, p + 20)
        nlen, elen, clen = struct.unpack_from("<HHH", cd, p + 28)
        (loff,) = struct.unpack_from("<I", cd, p + 42)
        name = cd[p + 46:p + 46 + nlen].decode()
        extra = cd[p + 46 + nlen:p + 46 + nlen + elen]
        q = 0
        while q < len(extra):
            hid, hl = struct.unpack_from("<HH", extra, q)
            if hid == 1:
                vals, r = [], q + 4
                for cur in (usize, csize, loff):
                    if cur == 0xFFFFFFFF:
                        vals.append(struct.unpack_from("<Q", extra, r)[0])
                        r += 8
                    else:
                        vals.append(cur)
                usize, csize, loff = vals
            q += 4 + hl
        out[name] = (method, csize, usize, loff)
        p += 46 + nlen + elen + clen
    return out


def data_offset(rem, loff):
    h = rem.read(loff, 30)
    nlen, elen = struct.unpack_from("<HH", h, 26)
    return loff + 30 + nlen + elen


def varint(b, p):
    v = s = 0
    while True:
        c = b[p]
        p += 1
        v |= (c & 0x7F) << s
        s += 7
        if c < 0x80:
            return v, p


def fields(b):
    p, out = 0, []
    while p < len(b):
        k, p = varint(b, p)
        f, t = k >> 3, k & 7
        if t == 0:
            v, p = varint(b, p)
        elif t == 2:
            n, p = varint(b, p)
            v, p = b[p:p + n], p + n
        elif t == 1:
            v, p = b[p:p + 8], p + 8
        elif t == 5:
            v, p = b[p:p + 4], p + 4
        else:
            raise ValueError(t)
        out.append((f, v))
    return out


def manifest(rem, base):
    h = rem.read(base, 24)
    assert h[:4] == b"CrAU", h[:4]
    ver, msize = struct.unpack_from(">QQ", h, 4)
    (sigsize,) = struct.unpack_from(">I", h, 20)
    m = rem.read(base + 24, msize)
    block = 4096
    parts = {}
    for f, v in fields(m):
        if f == 3:
            block = v
        elif f == 13:
            name, ops, size = None, [], 0
            for g, w in fields(v):
                if g == 1:
                    name = w.decode()
                elif g == 7:
                    size = dict(fields(w)).get(1, 0)
                elif g == 8:
                    op = {"type": 0, "off": 0, "len": 0, "dst": []}
                    for k, x in fields(w):
                        if k == 1:
                            op["type"] = x
                        elif k == 2:
                            op["off"] = x
                        elif k == 3:
                            op["len"] = x
                        elif k == 6:
                            e = dict(fields(x))
                            op["dst"].append((e.get(1, 0), e.get(2, 0)))
                    ops.append(op)
            parts[name] = (size, ops)
    return block, base + 24 + msize + sigsize, parts


def extract(rem, block, blob, size, ops, path):
    with open(path, "wb") as f:
        f.truncate(size)
        for op in ops:
            t = op["type"]
            if t == 6:  # ZERO
                continue
            data = rem.read(blob + op["off"], op["len"])
            if t == 0:
                pass
            elif t == 1:
                data = bz2.decompress(data)
            elif t == 8:
                data = lzma.decompress(data)
            elif t == 14:
                import zstandard  # only for ZSTD operations: pip install zstandard
                data = zstandard.ZstdDecompressor().decompressobj().decompress(data)
            else:
                raise ValueError(f"op type {t} not handled (not a full OTA?)")
            p = 0
            for start, n in op["dst"]:
                f.seek(start * block)
                f.write(data[p:p + n * block])
                p += n * block


def main():
    url, cmd = sys.argv[1], sys.argv[2]
    rem = Remote(url)
    ents = zip_entries(rem)
    method, csize, usize, loff = ents["payload.bin"]
    assert method == 0, "payload.bin must be stored"
    block, blob, parts = manifest(rem, data_offset(rem, loff))
    if cmd == "list":
        for n, (size, ops) in parts.items():
            print(f"{n:28s} {size / 2**20:10.1f} MiB  ops={len(ops)} types={sorted({o['type'] for o in ops})}")
        return
    out = Path(sys.argv[sys.argv.index("-o") + 1])
    out.mkdir(parents=True, exist_ok=True)
    for name in sys.argv[3:sys.argv.index("-o")]:
        size, ops = parts[name]
        extract(rem, block, blob, size, ops, out / f"{name}.img")
        print(f"{name}: {size} bytes -> {out / (name + '.img')}")


if __name__ == "__main__":
    main()
