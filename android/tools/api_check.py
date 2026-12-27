#!/usr/bin/env python3
"""Checks that the compiled app only uses Android/Java APIs that exist on the minimum Android version.

Every reference from the app's classes to a platform class, method or field is resolved against the
android.jar of the minimum API level (through superclasses and interfaces, including the app's own
subclasses of platform classes). References that don't exist there must be listed in the allowlist,
each one reviewed to run only behind a Build.VERSION.SDK_INT check.

Usage: api_check.py CLASSES_DIR MIN_ANDROID_JAR ALLOWLIST      (plain Python 3)
"""
import os
import struct
import sys
import zipfile

PLATFORM = ("android/", "java/", "javax/", "dalvik/", "org/json/", "org/xml/", "org/w3c/")


def parse(data):
    """Class file -> (name, super, interfaces, members, refs)."""
    count = struct.unpack_from(">H", data, 8)[0]
    pos, i = 10, 1
    cp = {}
    while i < count:
        tag = data[pos]
        if tag == 1:
            ln = struct.unpack_from(">H", data, pos + 1)[0]
            cp[i] = ("utf8", data[pos + 3:pos + 3 + ln].decode("utf-8", "replace"))
            pos += 3 + ln
        elif tag == 7:
            cp[i] = ("class", struct.unpack_from(">H", data, pos + 1)[0])
            pos += 3
        elif tag in (9, 10, 11):
            c, nt = struct.unpack_from(">HH", data, pos + 1)
            cp[i] = ({9: "field", 10: "method", 11: "imethod"}[tag], c, nt)
            pos += 5
        elif tag == 12:
            n, d = struct.unpack_from(">HH", data, pos + 1)
            cp[i] = ("nt", n, d)
            pos += 5
        elif tag in (8, 16, 19, 20):
            pos += 3
        elif tag == 15:
            pos += 4
        elif tag in (3, 4, 17, 18):
            pos += 5
        elif tag in (5, 6):
            pos += 9
            i += 1
        else:
            raise ValueError("bad constant pool tag %d" % tag)
        i += 1

    def utf(k):
        return cp[k][1]

    def cls(k):
        return utf(cp[k][1])

    _, this, sup, nif = struct.unpack_from(">HHHH", data, pos)
    pos += 8
    ifaces = [cls(struct.unpack_from(">H", data, pos + 2 * j)[0]) for j in range(nif)]
    pos += 2 * nif
    members = set()
    for _ in range(2):   # fields, then methods
        n = struct.unpack_from(">H", data, pos)[0]
        pos += 2
        for _ in range(n):
            _, ni, di, na = struct.unpack_from(">HHHH", data, pos)
            pos += 8
            members.add((utf(ni), utf(di)))
            for _ in range(na):
                pos += 6 + struct.unpack_from(">I", data, pos + 2)[0]
    refs = []
    for v in cp.values():
        if v[0] in ("field", "method", "imethod"):
            owner = cls(v[1])
            nt = cp[v[2]]
            refs.append((owner, utf(nt[1]), utf(nt[2])))
        elif v[0] == "class":
            refs.append((utf(v[1]), None, None))
    return cls(this), (cls(sup) if sup else None), ifaces, members, refs


def main():
    classes_dir, jar_path, allow_path = sys.argv[1], sys.argv[2], sys.argv[3]
    app = {}
    for root, _, files in os.walk(classes_dir):
        for f in files:
            if f.endswith(".class"):
                with open(os.path.join(root, f), "rb") as fh:
                    info = parse(fh.read())
                app[info[0]] = info
    jar = zipfile.ZipFile(jar_path)
    names = set(jar.namelist())
    platform = {}

    def lookup(name):
        if name in app:
            return app[name]
        if name not in platform:
            path = name + ".class"
            platform[name] = parse(jar.read(path)) if path in names else None
        return platform[name]

    def exists_class(name):
        return name.startswith("[") or lookup(name) is not None

    def has_member(owner, member, desc):
        seen, todo = set(), [owner]
        while todo:
            c = todo.pop()
            if c in seen:
                continue
            seen.add(c)
            info = lookup(c)
            if info is None:
                if not c.startswith(PLATFORM):
                    return True   # outside both sets (shouldn't happen): don't guess
                continue
            if (member, desc) in info[3]:
                return True
            if info[1]:
                todo.append(info[1])
            todo.extend(info[2])
        return False

    allow = set()
    with open(allow_path) as fh:
        for line in fh:
            line = line.split("#", 1)[0].strip()
            if line:
                allow.add(line)
    problems = {}
    for cname, (_, _, _, _, refs) in sorted(app.items()):
        if cname.startswith("org/opencv/"):
            continue   # OpenCV's own Java wrappers target API 21
        for owner, member, desc in refs:
            if owner.startswith("["):
                continue
            if member is None:
                if owner.startswith(PLATFORM) and not exists_class(owner):
                    problems.setdefault(owner, set()).add(cname)
                continue
            if not owner.startswith(PLATFORM) and owner not in app:
                continue
            if member in ("<init>", "<clinit>") and not owner.startswith(PLATFORM):
                continue
            if not has_member(owner, member, desc):
                key = owner + "." + member
                if owner in app and not owner.startswith(PLATFORM):
                    # inherited by one of our classes from a platform class: name the platform member
                    key = owner + "." + member
                problems.setdefault(key, set()).add(cname)
    unexpected = {k: v for k, v in problems.items() if k not in allow}
    stale = sorted(a for a in allow if a not in problems)
    for k in sorted(problems):
        mark = "ok (allowlisted)" if k in allow else "NOT ON THIS ANDROID VERSION"
        print("%s: %s  <- %s" % (mark, k.replace("/", "."), ", ".join(sorted(c.split("/")[-1] for c in problems[k]))))
    for a in stale:
        print("note: allowlist entry no longer needed: " + a)
    if unexpected:
        print("ERROR: %d API references are missing on the minimum Android version. Guard them with "
              "Build.VERSION.SDK_INT and add them to %s, or use an older API." % (len(unexpected), allow_path), file=sys.stderr)
        return 1
    print("API check: %d classes, every platform reference exists on the minimum version or is allowlisted" % len(app))
    return 0


if __name__ == "__main__":
    sys.exit(main())
