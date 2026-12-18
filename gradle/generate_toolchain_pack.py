#!/usr/bin/env python3
import hashlib
import json
import os
import re
import sys
import xml.etree.ElementTree as ET
import zipfile

CACHE = "/opt/gradle/.gradle/caches/modules-2/files-2.1"
ANDROID_JAR = "/opt/android/sdk/platforms/android-36/android.jar"
BUILD_TOOLS_PROPS = "/opt/android/sdk/build-tools/36.0.0/source.properties"

# Keep every asset chunk safely under 12 MB so source ZIP / Git / workspace exporters retain all parts.
MAX_ASSET_BYTES = 10_500_000
MAX_RAW_CHUNK_BYTES = 8_000_000


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def get_files_in_version(g: str, a: str, v: str):
    vdir = os.path.join(CACHE, g, a, v)
    if not os.path.isdir(vdir):
        return []
    out = []
    for r, _, fs in os.walk(vdir):
        for f in fs:
            if f.endswith(("-sources.jar", "-javadoc.jar", ".sha1", ".md5", ".asc")):
                continue
            if f.endswith((".pom", ".module", ".jar", ".aar")):
                out.append(os.path.join(r, f))
    return out


def parse_module_deps(mod_path: str):
    deps, has_redirect = [], False
    try:
        data = json.load(open(mod_path, "r", encoding="utf-8"))
        variants = data.get("variants", [])
        chosen = [
            v for v in variants
            if v.get("attributes", {}).get("org.gradle.category") != "documentation"
            and v.get("attributes", {}).get("org.jetbrains.kotlin.platform.type") == "androidJvm"
            and v.get("attributes", {}).get("org.gradle.usage") in ("java-runtime", "java-api")
        ]
        if not chosen:
            chosen = [
                v for v in variants
                if v.get("attributes", {}).get("org.gradle.category") not in ("documentation", "platform")
                and v.get("attributes", {}).get("org.jetbrains.kotlin.platform.type", "") in ("", "androidJvm", "jvm")
                and v.get("attributes", {}).get("org.gradle.usage") in ("java-runtime", "java-api")
            ]
        if not chosen:
            chosen = [
                v for v in variants
                if v.get("attributes", {}).get("org.gradle.category") == "library"
            ]
        for var in chosen:
            av = var.get("available-at")
            if av and av.get("group") and av.get("module") and av.get("version"):
                has_redirect = True
                deps.append((av["group"], av["module"], av["version"]))
            for d in var.get("dependencies", []):
                dg, dm = d.get("group", ""), d.get("module", "")
                vo = d.get("version", {}) or {}
                dv = vo.get("requires") or vo.get("strictly") or vo.get("prefers") or ""
                if dg and dm:
                    deps.append((dg, dm, dv or None))
    except Exception:
        pass
    return deps, has_redirect


def is_complete_version(g: str, a: str, v: str) -> bool:
    files = get_files_in_version(g, a, v)
    if not files:
        return False
    pom = next((f for f in files if f.endswith(".pom")), None)
    mod = next((f for f in files if f.endswith(".module")), None)
    if not pom and not mod:
        return False
    if any(f.endswith((".jar", ".aar")) for f in files):
        return True
    if pom and "<packaging>pom</packaging>" in open(pom, "r", encoding="utf-8", errors="ignore").read():
        return True
    return bool(mod and parse_module_deps(mod)[1])


def pick_version(g: str, a: str, preferred=None):
    base = os.path.join(CACHE, g, a)
    if not os.path.isdir(base):
        return None
    vers = [
        d for d in os.listdir(base)
        if os.path.isdir(os.path.join(base, d)) and is_complete_version(g, a, d)
    ]
    if not vers:
        return None
    if preferred and preferred in vers:
        return preferred
    vers.sort(
        key=lambda v: [(1, int(p), "") if p.isdigit() else (0, 0, p) for p in re.split(r"[.\-_]", v)],
        reverse=True,
    )
    return vers[0]


def parse_pom_deps(pom_path: str, pg: str, pv: str):
    deps = []
    props = {"project.groupId": pg, "project.version": pv}
    try:
        root = ET.parse(pom_path).getroot()
        ns = root.tag.split("}")[0] + "}" if root.tag.startswith("{") else ""
        p_el = root.find(f"{ns}properties")
        if p_el is not None:
            for c in p_el:
                if c.text:
                    props[c.tag.replace(ns, "")] = c.text.strip()
        sub = lambda s: re.sub(r"\$\{([^}]+)\}", lambda m: props.get(m.group(1), m.group(0)), s) if s else s
        deps_el = root.find(f"{ns}dependencies")
        if deps_el is not None:
            for dep in deps_el.findall(f"{ns}dependency"):
                g = sub((dep.findtext(f"{ns}groupId") or "").strip())
                a = sub((dep.findtext(f"{ns}artifactId") or "").strip())
                v = sub((dep.findtext(f"{ns}version") or "").strip())
                scope = (dep.findtext(f"{ns}scope") or "compile").strip().lower()
                opt = (dep.findtext(f"{ns}optional") or "false").strip().lower()
                if scope in ("compile", "runtime") and opt != "true" and g and a:
                    deps.append((g, a, None if "$" in (v or "") else (v or None)))
    except Exception:
        pass
    return deps


def expand_entry_chunks(arc_name: str, file_path: str):
    size = os.path.getsize(file_path)
    if size <= MAX_RAW_CHUNK_BYTES:
        with open(file_path, "rb") as f:
            yield arc_name, f.read()
        return
    part_idx = 1
    with open(file_path, "rb") as f:
        while True:
            chunk = f.read(MAX_RAW_CHUNK_BYTES)
            if not chunk:
                break
            yield f"{arc_name}.part{part_idx:02d}", chunk
            part_idx += 1


def write_bounded_packs(out_dir: str, prefix: str, entries: list[tuple[str, bytes]], start_index: int) -> int:
    os.makedirs(out_dir, exist_ok=True)
    idx = start_index
    cur_path = None
    cur_zip = None
    cur_raw_estimate = 0

    def open_next():
        nonlocal idx, cur_path, cur_zip, cur_raw_estimate
        if cur_zip is not None:
            cur_zip.close()
        cur_path = os.path.join(out_dir, f"toolchain_pack_{idx:02d}_{prefix}.zip")
        cur_zip = zipfile.ZipFile(cur_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6)
        cur_raw_estimate = 0
        idx += 1

    open_next()
    has_entries = False
    for arc_name, data in entries:
        cur_zip.fp.flush()
        est_next = os.path.getsize(cur_path) + len(data)
        if has_entries and est_next >= MAX_ASSET_BYTES:
            open_next()
            has_entries = False
        cur_zip.writestr(arc_name, data)
        has_entries = True
        cur_raw_estimate += len(data)
        if cur_raw_estimate >= 1_000_000:
            cur_zip.fp.flush()
            cur_raw_estimate = 0
            if os.path.getsize(cur_path) >= MAX_ASSET_BYTES:
                open_next()
                has_entries = False

    if cur_zip is not None:
        cur_zip.close()
        if os.path.getsize(cur_path) < 128:
            os.remove(cur_path)
            idx -= 1

    return idx


def main(out_zip_path: str):
    os.makedirs(os.path.dirname(os.path.abspath(out_zip_path)), exist_ok=True)

    preferred_versions = {
        ("org.jetbrains.kotlin", "kotlin-stdlib"): "2.4.21",
        ("org.jetbrains.kotlin", "kotlin-compose-compiler-plugin-embeddable"): "2.4.21",
        ("org.jetbrains.kotlin", "kotlin-reflect"): "1.6.10",
        ("org.jetbrains.kotlin", "kotlin-parcelize-runtime"): "1.9.22",
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-android"): "1.10.2",
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-core"): "1.10.2",
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-core-jvm"): "1.10.2",
        ("org.jetbrains.kotlinx", "kotlinx-serialization-json"): "1.8.1",
        ("androidx.compose", "compose-bom"): "2024.09.00",
        ("androidx.compose.ui", "ui"): "1.7.0",
        ("androidx.compose.ui", "ui-android"): "1.7.0",
        ("androidx.compose.ui", "ui-geometry"): "1.7.0",
        ("androidx.compose.ui", "ui-geometry-android"): "1.7.0",
        ("androidx.compose.ui", "ui-graphics"): "1.7.0",
        ("androidx.compose.ui", "ui-graphics-android"): "1.7.0",
        ("androidx.compose.ui", "ui-text"): "1.7.0",
        ("androidx.compose.ui", "ui-text-android"): "1.7.0",
        ("androidx.compose.ui", "ui-tooling"): "1.7.0",
        ("androidx.compose.ui", "ui-tooling-android"): "1.7.0",
        ("androidx.compose.ui", "ui-tooling-data"): "1.7.0",
        ("androidx.compose.ui", "ui-tooling-data-android"): "1.7.0",
        ("androidx.compose.ui", "ui-tooling-preview"): "1.7.0",
        ("androidx.compose.ui", "ui-tooling-preview-android"): "1.7.0",
        ("androidx.compose.ui", "ui-unit"): "1.7.0",
        ("androidx.compose.ui", "ui-unit-android"): "1.7.0",
        ("androidx.compose.ui", "ui-util"): "1.7.0",
        ("androidx.compose.ui", "ui-util-android"): "1.7.0",
        ("androidx.compose.foundation", "foundation"): "1.7.0",
        ("androidx.compose.foundation", "foundation-android"): "1.7.0",
        ("androidx.compose.foundation", "foundation-layout"): "1.7.0",
        ("androidx.compose.foundation", "foundation-layout-android"): "1.7.0",
        ("androidx.compose.animation", "animation"): "1.7.0",
        ("androidx.compose.animation", "animation-android"): "1.7.0",
        ("androidx.compose.animation", "animation-core"): "1.7.0",
        ("androidx.compose.animation", "animation-core-android"): "1.7.0",
        ("androidx.compose.runtime", "runtime"): "1.7.0",
        ("androidx.compose.runtime", "runtime-android"): "1.7.0",
        ("androidx.compose.runtime", "runtime-saveable"): "1.7.0",
        ("androidx.compose.runtime", "runtime-saveable-android"): "1.7.0",
        ("androidx.compose.material3", "material3"): "1.3.0",
        ("androidx.compose.material3", "material3-android"): "1.3.0",
        ("androidx.compose.material", "material"): "1.7.0",
        ("androidx.compose.material", "material-android"): "1.7.0",
        ("androidx.compose.material", "material-icons-core"): "1.7.0",
        ("androidx.compose.material", "material-icons-core-android"): "1.7.0",
        ("androidx.compose.material", "material-icons-extended"): "1.7.0",
        ("androidx.compose.material", "material-icons-extended-android"): "1.7.0",
        ("androidx.compose.material", "material-ripple"): "1.7.0",
        ("androidx.compose.material", "material-ripple-android"): "1.7.0",
        ("androidx.appcompat", "appcompat"): "1.6.1",
        ("com.squareup.okhttp3", "okhttp"): "4.12.0",
        ("com.squareup.okio", "okio"): "3.9.1",
        ("com.squareup.okio", "okio-jvm"): "3.9.1",
        ("androidx.core", "core-ktx"): "1.18.0",
    }

    seed_roots = [
        ("org.jetbrains.kotlin", "kotlin-stdlib", "2.4.21"),
        ("org.jetbrains.kotlin", "kotlin-compose-compiler-plugin-embeddable", "2.4.21"),
        ("org.jetbrains.kotlin", "kotlin-reflect", "1.6.10"),
        ("org.jetbrains.kotlin", "kotlin-parcelize-runtime", "1.9.22"),
        ("androidx.core", "core-ktx", "1.18.0"),
        ("androidx.activity", "activity-compose", "1.10.1"),
        ("androidx.appcompat", "appcompat", "1.6.1"),
        ("androidx.lifecycle", "lifecycle-runtime-ktx", "2.8.7"),
        ("androidx.lifecycle", "lifecycle-viewmodel-compose", "2.8.7"),
        ("androidx.lifecycle", "lifecycle-runtime-compose", "2.8.7"),
        ("androidx.navigation", "navigation-compose", "2.8.9"),
        ("androidx.compose", "compose-bom", "2024.09.00"),
        ("androidx.compose.ui", "ui", "1.7.0"),
        ("androidx.compose.ui", "ui-graphics", "1.7.0"),
        ("androidx.compose.ui", "ui-tooling", "1.7.0"),
        ("androidx.compose.ui", "ui-tooling-data", "1.7.0"),
        ("androidx.compose.ui", "ui-tooling-preview", "1.7.0"),
        ("androidx.compose.foundation", "foundation", "1.7.0"),
        ("androidx.compose.foundation", "foundation-layout", "1.7.0"),
        ("androidx.compose.animation", "animation", "1.7.0"),
        ("androidx.compose.runtime", "runtime", "1.7.0"),
        ("androidx.compose.runtime", "runtime-saveable", "1.7.0"),
        ("androidx.compose.material3", "material3", "1.3.0"),
        ("androidx.compose.material", "material", "1.7.0"),
        ("androidx.compose.material", "material-icons-core", "1.7.0"),
        ("androidx.compose.material", "material-ripple", "1.7.0"),
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-android", "1.10.2"),
        ("org.jetbrains.kotlinx", "kotlinx-coroutines-core", "1.10.2"),
        ("org.jetbrains.kotlinx", "kotlinx-serialization-json", "1.8.1"),
        ("androidx.datastore", "datastore-preferences", "1.1.7"),
        ("androidx.room", "room-runtime", "2.7.0"),
        ("androidx.room", "room-ktx", "2.7.0"),
        ("io.coil-kt", "coil-compose", "2.7.0"),
        ("com.squareup.retrofit2", "retrofit", "2.12.0"),
        ("com.squareup.retrofit2", "converter-moshi", "2.12.0"),
        ("com.squareup.moshi", "moshi-kotlin", "1.15.2"),
        ("com.squareup.okhttp3", "okhttp", "4.12.0"),
        ("junit", "junit", "4.13.2"),
    ]

    if os.environ.get("INCLUDE_EXTENDED_ICONS", "0") == "1":
        seed_roots.append(("androidx.compose.material", "material-icons-extended", "1.7.0"))

    selected = {}
    queue = list(seed_roots)
    skip_icons_ext = os.environ.get("INCLUDE_EXTENDED_ICONS", "0") != "1"
    while queue:
        g, a, req_v = queue.pop(0)
        if (g, a) in selected:
            continue
        if skip_icons_ext and a in ("material-icons-extended", "material-icons-extended-android"):
            continue
        ver = pick_version(g, a, preferred=preferred_versions.get((g, a), req_v))
        if not ver:
            continue
        files = get_files_in_version(g, a, ver)
        selected[(g, a)] = (ver, files)
        mod_file = next((f for f in files if f.endswith(".module")), None)
        pom_file = next((f for f in files if f.endswith(".pom")), None)
        trans = parse_module_deps(mod_file)[0] if mod_file else []
        if not trans and pom_file:
            trans = parse_pom_deps(pom_file, g, ver)
        for dg, da, dv in trans:
            if (dg, da) not in selected:
                queue.append((dg, da, dv))

    manifest = {
        "schemaVersion": 1,
        "packVersion": "2026.12.5-embedded",
        "supportedAbis": ["arm64-v8a", "x86_64"],
        "minAndroidApi": 26,
        "components": [
            {
                "id": "android_sdk",
                "name": "Android SDK Platform (android-36)",
                "version": "36",
                "relativePath": "platforms/android-36/android.jar",
                "sha256": sha256_file(ANDROID_JAR),
                "kind": "ANDROID_PLATFORM",
                "requiredEntry": "android/app/Activity.class",
            }
        ],
    }

    if out_zip_path.endswith(".zip"):
        with zipfile.ZipFile(out_zip_path, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            zf.writestr("manifest.json", json.dumps(manifest, indent=2))
            zf.write(ANDROID_JAR, "platforms/android-36/android.jar")
            zf.write(BUILD_TOOLS_PROPS, "build-tools/36.0.0/source.properties")
            for (g, a), (v, files) in sorted(selected.items()):
                rel_dir = f"m2repository/{g.replace('.', '/')}/{a}/{v}"
                for fpath in sorted(files):
                    zf.write(fpath, f"{rel_dir}/{os.path.basename(fpath)}")
        print(f"Generated {out_zip_path} ({os.path.getsize(out_zip_path)/(1024*1024):.2f} MB, {len(selected)} artifacts)")
    else:
        os.makedirs(out_zip_path, exist_ok=True)
        for old in os.listdir(out_zip_path):
            if old.startswith("toolchain_pack") and old.endswith(".zip"):
                os.remove(os.path.join(out_zip_path, old))

        sdk_entries = [
            ("manifest.json", json.dumps(manifest, indent=2).encode("utf-8")),
            ("build-tools/36.0.0/source.properties", open(BUILD_TOOLS_PROPS, "rb").read()),
        ]
        sdk_entries.extend(expand_entry_chunks("platforms/android-36/android.jar", ANDROID_JAR))

        compose_entries = []
        libs_entries = []
        icons_entries = []
        for (g, a), (v, files) in sorted(selected.items()):
            rel_dir = f"m2repository/{g.replace('.', '/')}/{a}/{v}"
            if a in ("material-icons-extended", "material-icons-extended-android"):
                bucket = icons_entries
            elif g.startswith("androidx.compose") or g == "org.jetbrains.kotlin":
                bucket = compose_entries
            else:
                bucket = libs_entries
            for fpath in sorted(files):
                bucket.extend(expand_entry_chunks(f"{rel_dir}/{os.path.basename(fpath)}", fpath))

        next_idx = 1
        next_idx = write_bounded_packs(out_zip_path, "sdk", sdk_entries, next_idx)
        next_idx = write_bounded_packs(out_zip_path, "kotlin_compose", compose_entries, next_idx)
        next_idx = write_bounded_packs(out_zip_path, "androidx_libs", libs_entries, next_idx)
        if icons_entries:
            next_idx = write_bounded_packs(out_zip_path, "compose_icons", icons_entries, next_idx)

        for name in sorted(os.listdir(out_zip_path)):
            if name.startswith("toolchain_pack") and name.endswith(".zip"):
                fp = os.path.join(out_zip_path, name)
                sz_mb = os.path.getsize(fp) / (1024 * 1024)
                print(f"Generated {fp} ({sz_mb:.2f} MB)")
        print(f"Total split artifacts: {len(selected)}")


if __name__ == "__main__":
    main(sys.argv[1])
