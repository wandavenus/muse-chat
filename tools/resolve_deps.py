#!/usr/bin/env python3
"""Resolve Android library dependencies without Gradle.

Downloads POMs via curl (which works through the egress proxy), walks the
transitive dependency graph (compile scope), and downloads each artifact's
.aar (preferred) or .jar. Output goes to OUT dir as <group>__<artifact>-<version>.aar/.jar
plus a manifest file listing every resolved artifact.

Usage: resolve_deps.py <out-dir> <coord> [<coord> ...]
Coord format: group:artifact:version
"""
import os
import re
import subprocess
import sys
import xml.etree.ElementTree as ET

GOOGLE = "https://dl.google.com/dl/android/maven2"
CENTRAL = "https://repo.maven.apache.org/maven2"
NS = "{http://maven.apache.org/POM/4.0.0}"


def curl(url, out_path):
    r = subprocess.run(
        ["curl", "-fsSL", "--max-time", "120", "-o", out_path, url],
        capture_output=True, text=True)
    if r.returncode != 0:
        raise RuntimeError(f"curl failed for {url}: {r.stderr.strip()[:200]}")


def group_path(group):
    return group.replace(".", "/")


def pom_url(group, artifact, version):
    return f"{GOOGLE}/{group_path(group)}/{artifact}/{version}/{artifact}-{version}.pom"


def art_url(group, artifact, version, ext):
    base = f"{group_path(group)}/{artifact}/{version}/{artifact}-{version}"
    # AndroidX artifacts live on Google Maven; everything else on Central.
    if group.startswith("androidx") or group.startswith("com.google.android.material"):
        return f"{GOOGLE}/{base}.{ext}"
    return f"{CENTRAL}/{base}.{ext}"


def fetch_pom(group, artifact, version, cache_dir):
    name = f"{group}__{artifact}-{version}.pom"
    path = os.path.join(cache_dir, name)
    if os.path.exists(path):
        return path
    try:
        curl(pom_url(group, artifact, version), path)
    except RuntimeError:
        curl(f"{CENTRAL}/{group_path(group)}/{artifact}/{version}/{artifact}-{version}.pom", path)
    return path


def parse_pom(path):
    tree = ET.parse(path)
    root = tree.getroot()
    props = {}
    for p in root.findall(f"{NS}properties/*"):
        props[p.tag.replace(NS, "")] = (p.text or "").strip()
    parent = root.find(f"{NS}parent")
    parent_props = {}
    deps = []

    def resolve(text):
        if not text:
            return ""
        def repl(m):
            key = m.group(1)
            return props.get(key, parent_props.get(key, m.group(0)))
        out = text
        for _ in range(5):
            new = re.sub(r"\$\{([^}]+)\}", repl, out)
            if new == out:
                break
            out = new
        # Maven version range like [1.7.0] or [1.0,2.0): use the lower bound.
        out = out.strip()
        if out[:1] in ("[", "("):
            out = out[1:].split(",")[0].strip().rstrip("])")
        return out

    for d in root.findall(f"{NS}dependencies/{NS}dependency"):
        scope = d.findtext(f"{NS}scope") or "compile"
        optional = d.findtext(f"{NS}optional") == "true"
        if scope not in ("compile", "runtime") or optional:
            continue
        g = resolve(d.findtext(f"{NS}groupId"))
        a = resolve(d.findtext(f"{NS}artifactId"))
        v = resolve(d.findtext(f"{NS}version"))
        t = d.findtext(f"{NS}type") or "jar"
        if g and a and v:
            deps.append((g, a, v, t))
    return deps


def ver_key(v):
    parts = []
    for p in re.split(r"[.\-+]", v):
        parts.append((0, int(p), "") if p.isdigit() else (1, 0, p))
    return parts


def main():
    out_dir = sys.argv[1]
    roots = sys.argv[2:]
    os.makedirs(out_dir, exist_ok=True)
    cache = os.path.join(out_dir, ".pomcache")
    os.makedirs(cache, exist_ok=True)

    # Highest-version-wins (like Gradle): track the best version seen per key
    # and re-walk a module when a higher version shows up.
    wanted = {}   # (group, artifact) -> (version, type)
    seen_poms = set()
    queue = []
    for coord in roots:
        g, a, v = coord.split(":")
        queue.append((g, a, v, "aar"))

    while queue:
        g, a, v, t = queue.pop(0)
        key = (g, a)
        cur = wanted.get(key)
        if cur and ver_key(cur[0]) >= ver_key(v):
            continue
        if cur:
            print(f"upgrade {g}:{a} {cur[0]} -> {v}", file=sys.stderr)
        wanted[key] = (v, t)
        pom_id = (g, a, v)
        if pom_id in seen_poms:
            continue
        seen_poms.add(pom_id)
        try:
            pom = fetch_pom(g, a, v, cache)
        except Exception as e:
            print(f"WARN: no POM for {g}:{a}:{v}: {e}", file=sys.stderr)
            continue
        for (dg, da, dv, dt) in parse_pom(pom):
            queue.append((dg, da, dv, dt))

    manifest = []
    for (g, a), (v, t) in sorted(wanted.items()):
        ext = "aar" if t == "aar" else "jar"
        fname = None
        fpath = None
        tried = []
        for try_ext in (ext, "jar" if ext == "aar" else "aar"):
            cand = f"{g}__{a}-{v}.{try_ext}"
            cpath = os.path.join(out_dir, cand)
            if os.path.exists(cpath):
                fname, fpath, ext = cand, cpath, try_ext
                break
            try:
                curl(art_url(g, a, v, try_ext), cpath)
                fname, fpath, ext = cand, cpath, try_ext
                break
            except RuntimeError as e:
                tried.append(str(e))
                if os.path.exists(cpath):
                    os.remove(cpath)
        if fname is None:
            raise RuntimeError(f"no artifact for {g}:{a}:{v}: {tried[-1]}")
        manifest.append(f"{g}:{a}:{v}:{ext}")
        print(f"resolved {g}:{a}:{v} ({ext})")

    with open(os.path.join(out_dir, "resolved.txt"), "w") as f:
        f.write("\n".join(manifest) + "\n")
    print(f"TOTAL {len(manifest)} artifacts")


if __name__ == "__main__":
    main()
