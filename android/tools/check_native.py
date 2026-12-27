#!/usr/bin/env python3
"""Static checks for the APK's native libraries, run by build.sh before signing.

Catches, on the build machine, what would otherwise only show up as UnsatisfiedLinkError on the phone:
  1. every lib/<abi>/*.so is an ELF file for that ABI, and every library it needs (DT_NEEDED) is either
     bundled in the same folder or a public Android system library;
  2. every C++ runtime symbol a bundled library imports is exported by a bundled library it depends on
     (a missing or too-old libc++_shared.so);
  3. every Java `native` method in the compiled classes has a JNI implementation (Java_... symbol)
     exported by a bundled library.

Usage: check_native.py APK CLASSES_DIR      (plain Python 3, no extra packages)
"""
import os
import struct
import sys
import zipfile

# Libraries an app may link against on any device (developer.android.com/ndk/guides/stable_apis).
SYSTEM_LIBS = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libz.so", "libstdc++.so", "libandroid.so",
    "libjnigraphics.so", "libmediandk.so", "libcamera2ndk.so", "libEGL.so", "libGLESv1_CM.so",
    "libGLESv2.so", "libGLESv3.so", "libvulkan.so", "libOpenSLES.so", "libOpenMAXAL.so", "libaaudio.so",
    "libamidi.so", "libnativewindow.so", "libneuralnetworks.so", "libsync.so", "libbinder_ndk.so",
    "libicu.so",
}
LIBC_CXA = {"__cxa_atexit", "__cxa_finalize", "__cxa_thread_atexit_impl"}   # bionic provides these itself
ABI_MACHINE = {"arm64-v8a": (183, True), "armeabi-v7a": (40, False), "x86_64": (62, True), "x86": (3, False)}

SHT_DYNAMIC, SHT_NOTE, SHT_DYNSYM = 6, 7, 11
DT_NEEDED, DT_SONAME = 1, 14
STB_GLOBAL, STB_WEAK, STB_GNU_UNIQUE = 1, 2, 10
PT_LOAD = 1


def cstr(data, off):
    end = data.index(b"\0", off)
    return data[off:end].decode("utf-8", "replace")


class Elf:
    def __init__(self, data):
        if data[:4] != b"\x7fELF" or data[5] != 1:
            raise ValueError("not a little-endian ELF file")
        self.is64 = data[4] == 2
        if self.is64:
            hdr = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)
        else:
            hdr = struct.unpack_from("<HHIIIIIHHHHHH", data, 16)
        (_, self.machine, _, _, phoff, shoff, _, _, phentsize, phnum, shentsize, shnum, _) = hdr
        self.needed, self.soname, self.exports, self.imports = [], None, set(), {}
        self.ndk, self.load_align = None, []
        sections = []
        for i in range(shnum):
            fmt = "<IIQQQQIIQQ" if self.is64 else "<IIIIIIIIII"
            _, typ, _, _, off, size, link, _, _, entsize = struct.unpack_from(fmt, data, shoff + i * shentsize)
            sections.append((typ, off, size, link, entsize))
        for typ, off, size, link, entsize in sections:
            if typ == SHT_DYNAMIC:
                strtab = sections[link][1]
                fmt = "<qQ" if self.is64 else "<iI"
                for pos in range(off, off + size, struct.calcsize(fmt)):
                    tag, val = struct.unpack_from(fmt, data, pos)
                    if tag == DT_NEEDED:
                        self.needed.append(cstr(data, strtab + val))
                    elif tag == DT_SONAME:
                        self.soname = cstr(data, strtab + val)
            elif typ == SHT_DYNSYM:
                strtab = sections[link][1]
                for pos in range(off + entsize, off + size, entsize):   # entry 0 is the null symbol
                    if self.is64:
                        name, info, other, shndx, _, _ = struct.unpack_from("<IBBHQQ", data, pos)
                    else:
                        name, _, _, info, other, shndx = struct.unpack_from("<IIIBBH", data, pos)
                    if not name:
                        continue
                    sym, bind = cstr(data, strtab + name), info >> 4
                    if shndx == 0:
                        self.imports[sym] = bind == STB_WEAK
                    elif bind in (STB_GLOBAL, STB_WEAK, STB_GNU_UNIQUE) and (other & 3) in (0, 3):
                        self.exports.add(sym)
            elif typ == SHT_NOTE:
                pos = off
                while pos + 12 <= off + size:
                    namesz, descsz, ntype = struct.unpack_from("<III", data, pos)
                    name = data[pos + 12:pos + 12 + namesz].rstrip(b"\0")
                    desc = pos + 12 + ((namesz + 3) & ~3)
                    if name == b"Android" and ntype == 1 and descsz >= 4 + 64:
                        api = struct.unpack_from("<I", data, desc)[0]
                        ver = data[desc + 4:desc + 68].split(b"\0")[0].decode("ascii", "replace")
                        build = data[desc + 68:desc + 132].split(b"\0")[0].decode("ascii", "replace") if descsz >= 132 else ""
                        self.ndk = "NDK %s%s, API %d+" % (ver, " (%s)" % build if build else "", api)
                    pos = desc + ((descsz + 3) & ~3)
        for i in range(phnum):
            if self.is64:
                ptype, _, _, _, _, _, _, align = struct.unpack_from("<IIQQQQQQ", data, phoff + i * phentsize)
            else:
                ptype, _, _, _, _, _, _, align = struct.unpack_from("<IIIIIIII", data, phoff + i * phentsize)
            if ptype == PT_LOAD:
                self.load_align.append(align)


def is_cxx_runtime(sym):
    return (sym.startswith("_Z") or sym.startswith("_Unwind_") or sym in ("__gxx_personality_v0", "__dynamic_cast")
            or (sym.startswith("__cxa_") and sym not in LIBC_CXA))


def jni_mangle(s):
    out = []
    for ch in s:
        if ch == "/":
            out.append("_")
        elif ch == "_":
            out.append("_1")
        elif ch == ";":
            out.append("_2")
        elif ch == "[":
            out.append("_3")
        elif ch.isascii() and ch.isalnum():
            out.append(ch)
        else:
            out.append("_0%04x" % ord(ch))
    return "".join(out)


def native_methods(path):
    """(class, method, descriptor) for every `native` method in one .class file."""
    d = open(path, "rb").read()
    if d[:4] != b"\xca\xfe\xba\xbe":
        return []
    count = struct.unpack_from(">H", d, 8)[0]
    pos, i, utf8, classes = 10, 1, {}, {}
    while i < count:
        tag = d[pos]
        if tag == 1:
            ln = struct.unpack_from(">H", d, pos + 1)[0]
            utf8[i] = d[pos + 3:pos + 3 + ln].decode("utf-8", "replace")
            pos += 3 + ln
        elif tag == 7:
            classes[i] = struct.unpack_from(">H", d, pos + 1)[0]
            pos += 3
        elif tag in (8, 16, 19, 20):
            pos += 3
        elif tag == 15:
            pos += 4
        elif tag in (3, 4, 9, 10, 11, 12, 17, 18):
            pos += 5
        elif tag in (5, 6):
            pos += 9
            i += 1
        else:
            raise ValueError("%s: unknown constant pool tag %d" % (path, tag))
        i += 1
    _, this_class, _, n_if = struct.unpack_from(">HHHH", d, pos)
    pos += 8 + 2 * n_if
    cls = utf8[classes[this_class]]

    def skip_members(pos, collect):
        n = struct.unpack_from(">H", d, pos)[0]
        pos += 2
        found = []
        for _ in range(n):
            acc, ni, di, na = struct.unpack_from(">HHHH", d, pos)
            pos += 8
            for _ in range(na):
                pos += 6 + struct.unpack_from(">I", d, pos + 2)[0]
            if collect and acc & 0x0100:
                found.append((cls, utf8[ni], utf8[di]))
        return pos, found

    pos, _ = skip_members(pos, False)    # fields
    _, natives = skip_members(pos, True)  # methods
    return natives


def main():
    apk, classes_dir = sys.argv[1], sys.argv[2]
    errors = []
    by_abi = {}
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            parts = name.split("/")
            if len(parts) == 3 and parts[0] == "lib" and parts[2].endswith(".so"):
                by_abi.setdefault(parts[1], {})[parts[2]] = z.read(name)
    if not by_abi:
        errors.append("no native libraries in the APK")

    natives = []
    for root, _, files in os.walk(classes_dir):
        for f in files:
            if f.endswith(".class"):
                natives.extend(native_methods(os.path.join(root, f)))

    for abi, libs in sorted(by_abi.items()):
        elves = {}
        for fname, data in sorted(libs.items()):
            try:
                elf = Elf(data)
            except (ValueError, struct.error, IndexError) as e:
                errors.append("lib/%s/%s: unreadable (%s)" % (abi, fname, e))
                continue
            elves[fname] = elf
            want = ABI_MACHINE.get(abi)
            if want and (elf.machine, elf.is64) != want:
                errors.append("lib/%s/%s: built for the wrong CPU (e_machine %d)" % (abi, fname, elf.machine))
            if elf.soname and elf.soname != fname:
                errors.append("lib/%s/%s: SONAME is %s" % (abi, fname, elf.soname))
            align = min(elf.load_align) if elf.load_align else 0
            print("lib/%s/%s: %s; needs %s; %d KB segment alignment" % (
                abi, fname, elf.ndk or "no NDK note", ", ".join(elf.needed) or "nothing", align // 1024))
            for dep in elf.needed:
                if dep not in libs and dep not in SYSTEM_LIBS:
                    errors.append("lib/%s/%s needs %s, which is neither in the APK nor an Android system library"
                                  % (abi, fname, dep))

        for fname, elf in sorted(elves.items()):
            seen, todo, provided = set(), list(elf.needed), set()
            while todo:   # breadth-first over bundled dependencies, like the dynamic linker
                dep = todo.pop(0)
                if dep in seen or dep not in elves:
                    continue
                seen.add(dep)
                provided |= elves[dep].exports
                todo.extend(elves[dep].needed)
            wanted = sorted(s for s, weak in elf.imports.items() if not weak and is_cxx_runtime(s))
            missing = [s for s in wanted if s not in provided and s not in elf.exports]
            if missing:
                errors.append("lib/%s/%s: %d C++ runtime symbols not exported by its bundled dependencies, e.g. %s"
                              % (abi, fname, len(missing), ", ".join(missing[:5])))
            elif wanted:
                print("lib/%s/%s: all %d C++ runtime imports resolved by %s" % (abi, fname, len(wanted), ", ".join(sorted(seen))))

        exported = set()
        for elf in elves.values():
            exported |= elf.exports
        unresolved = []
        for cls, meth, desc in natives:
            short = "Java_" + jni_mangle(cls) + "_" + jni_mangle(meth)
            longname = short + "__" + jni_mangle(desc[1:desc.index(")")])
            if short not in exported and longname not in exported:
                unresolved.append("%s.%s%s" % (cls.replace("/", "."), meth, desc))
        if unresolved:
            errors.append("%s: %d Java native methods have no JNI implementation, e.g. %s"
                          % (abi, len(unresolved), "; ".join(unresolved[:5])))
        else:
            print("%s: all %d Java native methods (%d classes) have JNI implementations"
                  % (abi, len(natives), len({c for c, _, _ in natives})))

    for e in errors:
        print("ERROR: " + e, file=sys.stderr)
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
