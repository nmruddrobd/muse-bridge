#!/usr/bin/env python3
"""16 KB page-size check: every native .so in the APK must have
PT_LOAD segments aligned to at least 16384 bytes, and stored
(uncompressed) .so entries must start at a 16 KB offset in the zip.
Exits non-zero listing offenders."""
import struct
import sys
import zipfile

PAGE = 16384


def elf_load_alignments(data):
    if data[:4] != b"\x7fELF":
        return []
    is64 = data[4] == 2
    little = data[5] == 1
    e = "<" if little else ">"
    if is64:
        phoff = struct.unpack_from(e + "Q", data, 32)[0]
        phentsize = struct.unpack_from(e + "H", data, 54)[0]
        phnum = struct.unpack_from(e + "H", data, 56)[0]
    else:
        phoff = struct.unpack_from(e + "I", data, 28)[0]
        phentsize = struct.unpack_from(e + "H", data, 42)[0]
        phnum = struct.unpack_from(e + "H", data, 44)[0]
    aligns = []
    for i in range(phnum):
        off = phoff + i * phentsize
        p_type = struct.unpack_from(e + "I", data, off)[0]
        if p_type != 1:  # PT_LOAD
            continue
        if is64:
            p_align = struct.unpack_from(e + "Q", data, off + 48)[0]
        else:
            p_align = struct.unpack_from(e + "I", data, off + 28)[0]
        aligns.append(p_align)
    return aligns


def main(path):
    bad = []
    with zipfile.ZipFile(path) as z:
        sos = [i for i in z.infolist() if i.filename.endswith(".so")]
        print(f"{path}: {len(sos)} native libraries")
        for info in sos:
            data = z.read(info.filename)
            aligns = elf_load_alignments(data)
            min_align = min(aligns) if aligns else 0
            # Data offset of the entry inside the zip file.
            with open(path, "rb") as f:
                f.seek(info.header_offset)
                header = f.read(30)
            name_len, extra_len = struct.unpack_from("<HH", header, 26)
            data_off = info.header_offset + 30 + name_len + extra_len
            stored = info.compress_type == zipfile.ZIP_STORED
            offset_ok = (not stored) or data_off % PAGE == 0
            ok = min_align >= PAGE and offset_ok
            print(f"  {'OK ' if ok else 'BAD'} {info.filename} "
                  f"align={min_align} stored={stored} offset={data_off}")
            if not ok:
                bad.append(info.filename)
    if bad:
        print("16 KB check FAILED:", ", ".join(bad))
        return 1
    print("16 KB check passed")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1]))
