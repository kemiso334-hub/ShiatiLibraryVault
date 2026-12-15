#!/usr/bin/env python3
"""توليد أجزاء .fvault للمكتبة المشتركة من مجلد كتبي:
لكل مؤلف: ملفات PDF مجمعة في أجزاء صحيحة <= PART_MAX بايت،
الاسم: <Author>__partNN.fvault — الصيغة مطابقة تماماً لـ VaultWriter.java.
"""
import hashlib
import os
import struct
import sys
import time

ROOT = "/sdcard/Download/كتبي"
OUT = os.path.expanduser("~/tmp/shiati-parts")
PART_MAX = 950_000_000  # رفع GitHub من شبكة جوال: أجزاء أصغر = مهلة أطول بلا انقطاع
CHUNK = 1024 * 1024


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while True:
            b = f.read(CHUNK)
            if not b:
                break
            h.update(b)
    return h.digest()


def write_string(out, overall, s):
    b = s.encode("utf-8")
    hdr = struct.pack(">i", len(b))
    out.write(hdr)
    out.write(b)
    overall.update(hdr)
    overall.update(b)


def write_part(files, out_path):
    """files: [(fullpath, relpath_posix, size, mtime_ms)]"""
    folders = sorted({os.path.dirname(r) for _, r, _, _ in files if os.path.dirname(r)})
    total = sum(s for _, _, s, _ in files)
    header32 = struct.pack(
        ">4s i q i i q", b"FVLT", 1, int(time.time() * 1000), len(folders), len(files), total
    )
    assert len(header32) == 32
    header = header32 + hashlib.sha256(header32).digest()
    overall = hashlib.sha256()
    with open(out_path, "wb") as out:
        out.write(header)
        overall.update(header)
        for folder in folders:
            write_string(out, overall, folder)
        for full, rel, size, mtime in files:
            digest = sha256_file(full)
            write_string(out, overall, rel)
            meta = struct.pack(">q", size) + digest + struct.pack(">q", mtime)
            out.write(meta)
            overall.update(meta)
            with open(full, "rb") as f:
                while True:
                    b = f.read(CHUNK)
                    if not b:
                        break
                    out.write(b)
                    overall.update(b)
            print(f"  wrote {rel} ({size})", flush=True)
        out.write(b"FVEND" + overall.digest())
    return os.path.getsize(out_path)


def main():
    os.makedirs(OUT, exist_ok=True)
    authors = []
    for name in sorted(os.listdir(ROOT)):
        full = os.path.join(ROOT, name)
        if not os.path.isdir(full):
            continue
        if "-Release-" in name or name == "مفتاح مشروعي":
            continue
        authors.append(name)

    summary = []
    for author in authors:
        adir = os.path.join(ROOT, author)
        pdfs = []
        for base, _dirs, fnames in os.walk(adir):
            for fn in fnames:
                if fn.lower().endswith(".pdf"):
                    full = os.path.join(base, fn)
                    rel_from_author = os.path.relpath(full, adir).replace(os.sep, "/")
                    rel = f"{author}/{rel_from_author}"
                    st = os.stat(full)
                    pdfs.append((full, rel, st.st_size, int(st.st_mtime * 1000)))
        pdfs.sort(key=lambda x: x[1])
        if not pdfs:
            print(f"[{author}] no pdfs, skip")
            continue
        # حزم في أجزاء <= PART_MAX
        parts, cur, cur_bytes = [], [], 0
        for item in pdfs:
            if cur and cur_bytes + item[2] > PART_MAX:
                parts.append(cur)
                cur, cur_bytes = [], 0
            cur.append(item)
            cur_bytes += item[2]
        if cur:
            parts.append(cur)
        for idx, part in enumerate(parts, 1):
            out_name = f"{author}__part{idx:02d}.fvault"
            out_path = os.path.join(OUT, out_name)
            if os.path.exists(out_path) and os.path.getsize(out_path) > 0:
                print(f"[{out_name}] exists ({os.path.getsize(out_path)}), skip")
                summary.append((out_name, os.path.getsize(out_path), len(part)))
                continue
            print(f"[{out_name}] {len(part)} files, {sum(s for _,_,s,_ in part)} bytes ...", flush=True)
            sz = write_part(part, out_path)
            summary.append((out_name, sz, len(part)))
            print(f"[{out_name}] done size={sz}", flush=True)

    print("\n=== SUMMARY ===")
    for name, sz, n in summary:
        print(f"{name}\t{sz}\t{n}")
    print("TOTAL_PARTS", len(summary), "TOTAL_BYTES", sum(s for _, s, _ in summary))


if __name__ == "__main__":
    main()
