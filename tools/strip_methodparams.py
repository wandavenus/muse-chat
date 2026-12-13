#!/usr/bin/env python3
"""Strip MethodParameters attributes from .class files.

R8 8.2.2-dev (build-tools 34.0.0) crashes with an NPE on methods whose
MethodParameters attribute contains an unnamed parameter (name_index = 0),
e.g. the synthetic constructors in appcompat's ActionBarDrawerToggle$1.
Removing the attribute is safe: it only carries parameter names for
debugging/reflection, which dex does not preserve anyway.

Usage: strip_methodparams.py <file-or-dir-or-jar> [...]
- .class files are rewritten in place.
- directories are walked recursively.
- .jar/.aar files are rewritten in place (only .class entries are touched).
"""
import os
import struct
import sys
import zipfile

CP_SIZES = {3: 4, 4: 4, 7: 2, 8: 2, 9: 4, 10: 4, 11: 4, 12: 4, 16: 2, 19: 2, 20: 2}


def read_u2(b, o):
    return struct.unpack_from(">H", b, o)[0]


def strip_class(data):
    if data[:4] != b"\xca\xfe\xba\xbe":
        return data, False
    o = 8  # magic + minor + major
    cp_count = read_u2(data, o)
    o += 2
    utf8 = {}
    i = 1
    while i < cp_count:
        tag = data[o]
        o += 1
        if tag == 1:
            ln = read_u2(data, o)
            o += 2
            utf8[i] = data[o:o + ln].decode("utf-8", "replace")
            o += ln
        elif tag in (5, 6):
            o += 8
            i += 1  # long/double take two slots
        elif tag == 15:
            o += 3
        elif tag in (17, 18):
            o += 4
        elif tag in CP_SIZES:
            o += CP_SIZES[tag]
        else:
            raise ValueError(f"unknown constant pool tag {tag} at index {i}")
        i += 1
    # access_flags, this_class, super_class, interfaces
    o += 6
    if_count = read_u2(data, o)
    o += 2 + 2 * if_count
    # fields (copy verbatim)
    fields_count = read_u2(data, o)
    o += 2
    for _ in range(fields_count):
        o += 6  # access, name, descriptor
        ac = read_u2(data, o)
        o += 2
        for _ in range(ac):
            o += 2 + 4 + struct.unpack_from(">I", data, o + 2)[0]
    # methods: rebuild attribute lists, dropping MethodParameters
    methods_count = read_u2(data, o)
    o += 2
    out = bytearray(data[:o])
    changed = False
    for _ in range(methods_count):
        m_start = o
        o += 6  # access, name, descriptor
        attr_count = read_u2(data, o)
        o += 2
        kept = bytearray()
        kept_count = 0
        for _ in range(attr_count):
            a_start = o
            name_idx = read_u2(data, o)
            a_len = struct.unpack_from(">I", data, o + 2)[0]
            a_end = o + 6 + a_len
            if utf8.get(name_idx) == "MethodParameters":
                changed = True
            else:
                kept += data[a_start:a_end]
                kept_count += 1
            o = a_end
        out += data[m_start:m_start + 6]
        out += struct.pack(">H", kept_count)
        out += kept
    out += data[o:]
    return bytes(out), changed


def process_file(path):
    with open(path, "rb") as f:
        data = f.read()
    new, changed = strip_class(data)
    if changed:
        with open(path, "wb") as f:
            f.write(new)
    return changed


def process_jar(path):
    changed_any = False
    tmp = path + ".tmp"
    with zipfile.ZipFile(path, "r") as zin, \
            zipfile.ZipFile(tmp, "w", zipfile.ZIP_DEFLATED) as zout:
        for item in zin.infolist():
            data = zin.read(item.filename)
            if item.filename.endswith(".class"):
                data, changed = strip_class(data)
                changed_any = changed_any or changed
            zout.writestr(item, data)
    os.replace(tmp, path)
    return changed_any


def main():
    total = 0
    for target in sys.argv[1:]:
        if os.path.isdir(target):
            for root, _dirs, files in os.walk(target):
                for f in files:
                    if f.endswith(".class"):
                        if process_file(os.path.join(root, f)):
                            total += 1
        elif target.endswith((".jar", ".aar")):
            if process_jar(target):
                total += 1
                print(f"stripped {target}")
        elif target.endswith(".class"):
            if process_file(target):
                total += 1
    print(f"stripped MethodParameters from {total} files")


if __name__ == "__main__":
    main()
