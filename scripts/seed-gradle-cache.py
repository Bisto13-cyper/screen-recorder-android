#!/usr/bin/env python3
"""Seed a local Maven repository so Gradle can build fully offline.

Why: on some machines (including the dev VM this project was built on) Java
processes cannot open outbound network connections, so Gradle cannot download
the Android Gradle Plugin / Kotlin / Compose dependencies itself, while curl
can. This script resolves the dependency graph itself — POMs *and* Gradle
Module Metadata (.module) variants — downloads every artifact with curl, and
lays them out as a plain Maven repository:

    ~/.cache/screen-recorder-maven/<group path>/<artifact>/<version>/...

settings.gradle.kts automatically adds that directory as the first repository
when it exists, so afterwards:

    ./gradlew --offline assembleDebug

works with no Java network access. On a normal machine you do not need this
script at all; Gradle will use google()/mavenCentral() directly.

Usage:
    python3 scripts/seed-gradle-cache.py [--repo DIR] [group:artifact:version ...]

Extra coordinates passed on the command line are seeded in addition to the
built-in roots (handy when Gradle reports a missing artifact: seed it, retry).
Re-running is incremental: files already present are not re-downloaded.
"""

import argparse
import json
import os
import re
import subprocess
import sys
import threading
import xml.etree.ElementTree as ET
from concurrent.futures import ThreadPoolExecutor

REPOS = [
    "https://dl.google.com/dl/android/maven2",
    "https://repo.maven.apache.org/maven2",
    "https://plugins.gradle.org/m2",
]

# Root coordinates: plugins (via their plugin-marker artifacts) + app deps.
# Keep in sync with gradle/libs.versions.toml.
ROOTS = [
    # Gradle plugins
    "com.android.application:com.android.application.gradle.plugin:8.6.1",
    "org.jetbrains.kotlin.android:org.jetbrains.kotlin.android.gradle.plugin:2.0.20",
    "org.jetbrains.kotlin.plugin.compose:org.jetbrains.kotlin.plugin.compose.gradle.plugin:2.0.20",
    # App dependencies
    "androidx.core:core-ktx:1.13.1",
    "androidx.activity:activity-compose:1.9.2",
    "androidx.lifecycle:lifecycle-runtime-ktx:2.8.4",
    "androidx.lifecycle:lifecycle-service:2.8.4",
    "androidx.compose:compose-bom:2024.09.03",
    "androidx.compose.ui:ui:1.7.3",
    "androidx.compose.ui:ui-graphics:1.7.3",
    "androidx.compose.ui:ui-tooling-preview:1.7.3",
    "androidx.compose.material3:material3:1.3.0",
    "androidx.compose.foundation:foundation:1.7.3",
    "androidx.compose.runtime:runtime:1.7.3",
    # BOM-aligned transitive versions Gradle selects for material3
    "androidx.compose.material:material-icons-core:1.7.3",
    "androidx.compose.material:material-ripple:1.7.3",
    # Unit tests
    "junit:junit:4.13.2",
    # Resolved by AGP/KGP at build time (not declared in the build scripts)
    "org.jetbrains.kotlin:kotlin-compose-compiler-plugin-embeddable:2.0.20",
    "org.jetbrains.kotlin:kotlin-compiler-embeddable:2.0.20",
    "org.jetbrains.kotlin:kotlin-stdlib:2.0.20",
    "org.jetbrains.kotlin:kotlin-build-tools-impl:2.0.20",
    "org.jetbrains.kotlin:kotlin-build-tools-api:2.0.20",
    # AGP resolves aapt2 (host classifier) at resource-compile time
    "com.android.tools.build:aapt2:8.6.1-11315950:linux",
    "com.android.tools.lint:lint-gradle:31.6.1",
]

NS = {"m": "http://maven.apache.org/POM/4.0.0"}
_lock = threading.Lock()
_downloaded = 0
_failed = []


def log(msg):
    with _lock:
        print(msg, flush=True)


class Seeder:
    def __init__(self, repo_dir):
        self.repo = repo_dir
        self.seen = set()          # (g, a, v) fully processed
        self.pom_cache = {}        # (g, a, v) -> parsed pom dict or None
        self.module_repo = {}      # (g, a, v) -> repo base url that had it

    # ---------- downloading ----------
    def fetch(self, g, a, v, filename):
        """Download filename for g:a:v into the local repo. Returns path or None."""
        rel = f"{g.replace('.', '/')}/{a}/{v}/{filename}"
        dest = os.path.join(self.repo, rel)
        if os.path.exists(dest) and os.path.getsize(dest) > 0:
            return dest
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        # Try the repo that served this module before, then likely repos.
        bases = []
        known = self.module_repo.get((g, a, v))
        if known:
            bases.append(known)
        if g.startswith(("androidx.", "com.android", "com.google")):
            order = [REPOS[0], REPOS[1], REPOS[2]]
        elif a.endswith(".gradle.plugin"):
            order = [REPOS[2], REPOS[1], REPOS[0]]
        else:
            order = [REPOS[1], REPOS[0], REPOS[2]]
        bases += [b for b in order if b not in bases]
        for base in bases:
            url = f"{base}/{rel}"
            tmp = dest + ".part"
            r = subprocess.run(
                ["curl", "-sfL", "--retry", "2", "--max-time", "120",
                 "-o", tmp, url],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if r.returncode == 0 and os.path.exists(tmp) and os.path.getsize(tmp) > 0:
                os.replace(tmp, dest)
                self.module_repo[(g, a, v)] = base
                global _downloaded
                with _lock:
                    _downloaded += 1
                return dest
            if os.path.exists(tmp):
                os.remove(tmp)
        return None

    # ---------- POM parsing ----------
    def pom(self, g, a, v):
        key = (g, a, v)
        if key in self.pom_cache:
            return self.pom_cache[key]
        path = self.fetch(g, a, v, f"{a}-{v}.pom")
        if not path:
            self.pom_cache[key] = None
            return None
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError:
            self.pom_cache[key] = None
            return None

        def text(el, tag):
            child = el.find(f"m:{tag}", NS) if el is not None else None
            return child.text.strip() if child is not None and child.text else None

        props = {}
        props_el = root.find("m:properties", NS)
        if props_el is not None:
            for child in props_el:
                tag = child.tag.split("}")[-1]
                if child.text:
                    props[tag] = child.text.strip()
        props.setdefault("project.groupId", g)
        props.setdefault("pom.groupId", g)
        props.setdefault("project.artifactId", a)
        props.setdefault("project.version", v)
        props.setdefault("pom.version", v)

        parent = None
        parent_el = root.find("m:parent", NS)
        if parent_el is not None:
            parent = (text(parent_el, "groupId"), text(parent_el, "artifactId"),
                      text(parent_el, "version"))

        def deps_of(container_tag):
            out = []
            container = root.find(f"m:{container_tag}", NS)
            if container is None:
                return out
            for dep in container.findall("m:dependency", NS):
                excl = []
                excl_el = dep.find("m:exclusions", NS)
                if excl_el is not None:
                    for e in excl_el.findall("m:exclusion", NS):
                        excl.append((text(e, "groupId"), text(e, "artifactId")))
                out.append({
                    "g": text(dep, "groupId"), "a": text(dep, "artifactId"),
                    "v": text(dep, "version"), "scope": text(dep, "scope") or "compile",
                    "type": text(dep, "type") or "jar",
                    "classifier": text(dep, "classifier"),
                    "optional": (text(dep, "optional") or "false") == "true",
                    "exclusions": excl,
                })
            return out

        parsed = {
            "packaging": text(root, "packaging") or "jar",
            "parent": parent,
            "props": props,
            "dep_mgmt": deps_of("dependencyManagement"),
            "deps": deps_of("dependencies"),
        }
        self.pom_cache[key] = parsed
        return parsed

    def resolve_props(self, value, props, depth=0):
        if value is None or depth > 10:
            return value
        def repl(m):
            return props.get(m.group(1), m.group(0))
        new = re.sub(r"\$\{([^}]+)\}", repl, value)
        if new != value and "${" in new:
            return self.resolve_props(new, props, depth + 1)
        return new

    def effective_pom(self, g, a, v, depth=0):
        """Merge parent POM properties + dependencyManagement (incl. BOM imports)."""
        pom = self.pom(g, a, v)
        if pom is None or depth > 12:
            return pom
        props = dict(pom["props"])
        mgmt = {}
        if pom["parent"] and all(pom["parent"]):
            pg, pa, pv = [self.resolve_props(x, props) for x in pom["parent"]]
            parent = self.effective_pom(pg, pa, pv, depth + 1)
            if parent:
                for k, val in parent["props"].items():
                    props.setdefault(k, val)
                mgmt.update(parent["mgmt"])
        # BOM imports inside dependencyManagement
        for dep in pom["dep_mgmt"]:
            if dep["scope"] == "import" and dep["type"] == "pom":
                bg = self.resolve_props(dep["g"], props)
                ba = self.resolve_props(dep["a"], props)
                bv = self.resolve_props(dep["v"], props)
                if bg and ba and bv and "${" not in bv:
                    # Gradle needs the BOM POM file itself in the repo.
                    self.fetch(bg, ba, bv, f"{ba}-{bv}.pom")
                    bom = self.effective_pom(bg, ba, bv, depth + 1)
                    if bom:
                        for (mg, ma), mv in bom["mgmt"].items():
                            mgmt.setdefault((mg, ma), mv)
        for dep in pom["dep_mgmt"]:
            if dep["scope"] == "import":
                continue
            dg = self.resolve_props(dep["g"], props)
            da = self.resolve_props(dep["a"], props)
            dv = self.resolve_props(dep["v"], props)
            if dg and da and dv:
                mgmt[(dg, da)] = dv
        return {"packaging": pom["packaging"], "props": props,
                "mgmt": mgmt, "deps": pom["deps"]}

    # ---------- module metadata ----------
    def module_metadata(self, g, a, v):
        path = self.fetch(g, a, v, f"{a}-{v}.module")
        if not path:
            return None
        try:
            with open(path, encoding="utf-8") as fh:
                return json.load(fh)
        except (ValueError, OSError):
            return None

    # ---------- main resolution ----------
    # Lint/sample/benchmark companion artifacts are never needed to build.
    SKIP_SUFFIXES = ("-lint", "-samples", "-benchmark", "-truth", "-test")

    def seed(self, g, a, v, exclusions=frozenset(), depth=0):
        if not g or not a or not v or "${" in v or v.startswith("[") or v.endswith("+"):
            return
        if a.endswith(self.SKIP_SUFFIXES) and depth > 0:
            return
        if (g, a) in exclusions:
            return
        key = (g, a, v)
        with _lock:
            if key in self.seen:
                return
            self.seen.add(key)
        if depth > 40:
            return

        eff = self.effective_pom(g, a, v)
        if eff is None:
            log(f"!! no POM for {g}:{a}:{v}")
            with _lock:
                _failed.append(f"{g}:{a}:{v}")
            return
        props, mgmt = eff["props"], eff["mgmt"]

        # Artifact file from POM packaging.
        packaging = eff["packaging"]
        if packaging in ("jar", "aar", "bundle"):
            ext = "jar" if packaging == "bundle" else packaging
            if not self.fetch(g, a, v, f"{a}-{v}.{ext}"):
                # KMP umbrella modules may have no jar; the .module redirect
                # is what Gradle uses. Only warn.
                log(f"   (no {ext} file for {g}:{a}:{v}; relying on .module)")

        # Gradle Module Metadata: seed every variant's deps + artifact files.
        # (dependencyConstraints are NOT seeded: they only influence version
        # selection, and seeding them pulls in every historical version.)
        meta = self.module_metadata(g, a, v)
        if meta:
            for variant in meta.get("variants", []):
                for f in variant.get("files", []):
                    name = f.get("name")
                    if name and not name.endswith(
                            ("-sources.jar", "-javadoc.jar", "-samples.jar")):
                        self.fetch(g, a, v, name)
                for dep in variant.get("dependencies", []):
                    dg, da = dep.get("group"), dep.get("module")
                    dv = (dep.get("version") or {}).get("requires") or \
                         (dep.get("version") or {}).get("strictly")
                    if dg and da and dv:
                        self.seed(dg, da, dv, exclusions, depth + 1)

        # POM dependencies.
        for dep in eff["deps"]:
            # 'provided' included: Gradle still resolves some of them for
            # plugin classpaths / annotation processing.
            if dep["scope"] in ("test", "system") or dep["optional"]:
                continue
            dg = self.resolve_props(dep["g"], props)
            da = self.resolve_props(dep["a"], props)
            dv = self.resolve_props(dep["v"], props) if dep["v"] else mgmt.get((dg, da))
            if not dg or not da or not dv:
                continue
            child_excl = exclusions | frozenset(
                (self.resolve_props(eg, props), self.resolve_props(ea, props))
                for eg, ea in dep["exclusions"])
            if dep["type"] == "pom":
                self.seed(dg, da, dv, child_excl, depth + 1)
                continue
            self.seed(dg, da, dv, child_excl, depth + 1)
            if dep["classifier"]:
                ext = dep["type"] if dep["type"] in ("jar", "aar") else "jar"
                self.fetch(dg, da, dv, f"{da}-{dv}-{dep['classifier']}.{ext}")


def main():
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--repo", default=os.path.expanduser(
        "~/.cache/screen-recorder-maven"),
        help="local Maven repo directory (default: ~/.cache/screen-recorder-maven)")
    ap.add_argument("--only", action="store_true",
                    help="seed only the given coordinates, skip built-in roots")
    ap.add_argument("coords", nargs="*", help="extra group:artifact:version to seed")
    args = ap.parse_args()

    os.makedirs(args.repo, exist_ok=True)
    seeder = Seeder(args.repo)
    roots = args.coords if args.only else ROOTS + args.coords
    print(f"Seeding {len(roots)} roots into {args.repo} ...")
    # Roots in parallel; each resolution tree is mostly sequential I/O.
    def run(coord):
        parts = coord.split(":")
        if len(parts) == 3:
            seeder.seed(*parts)
        elif len(parts) == 4:  # g:a:v:classifier
            g, a, v, classifier = parts
            seeder.seed(g, a, v)
            seeder.fetch(g, a, v, f"{a}-{v}-{classifier}.jar")
        else:
            log(f"!! bad coordinate: {coord}")
    with ThreadPoolExecutor(max_workers=6) as pool:
        list(pool.map(run, roots))

    total = sum(len(files) for _, _, files in os.walk(args.repo))
    size_mb = sum(os.path.getsize(os.path.join(d, f))
                  for d, _, files in os.walk(args.repo) for f in files) / 1e6
    print(f"Done: {len(seeder.seen)} modules, {total} files, {size_mb:.0f} MB "
          f"({_downloaded} downloaded this run).")
    if _failed:
        print("Modules with no POM found (may be optional/KMP redirects):")
        for f in sorted(set(_failed)):
            print(f"  - {f}")
    print("Now build offline:  ./gradlew --offline assembleDebug")


if __name__ == "__main__":
    main()
