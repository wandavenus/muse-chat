#!/usr/bin/env python3
"""Manual Android build (no Gradle): aapt2 + kotlinc + d8 + zipalign + apksigner.

Usage: build_manual.py
Paths default to this repo + ~/workspace/tools/android-sdk and can be overridden:
  APP_DIR, ANDROID_SDK, BUILD_TOOLS_VERSION, PLATFORM, KOTLINC,
  LIBS_DIR (default <repo>/libs, populated by tools/resolve_deps.py),
  KEYSTORE, KS_ALIAS, KS_PASS (env var name holding the password;
  unset = debug keystore with the standard debug password),
  VERSION_CODE, VERSION_NAME, APK_OUT.
"""
import glob
import os
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
import zipfile

HOME = os.path.expanduser("~")
APP = os.environ.get(
    "APP_DIR", os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
SDK = os.environ.get("ANDROID_SDK", os.path.join(HOME, "workspace", "tools", "android-sdk"))
BT = os.path.join(SDK, "build-tools", os.environ.get("BUILD_TOOLS_VERSION", "36.0.0"))
AAPT2 = os.path.join(BT, "aapt2")
D8 = os.path.join(BT, "d8")
ZIPALIGN = os.path.join(BT, "zipalign")
APKSIGNER = os.path.join(BT, "apksigner")
ANDROID_JAR = os.path.join(
    SDK, "platforms", os.environ.get("PLATFORM", "android-35"), "android.jar")
KOTLINC = os.environ.get(
    "KOTLINC", os.path.join(HOME, "workspace", "tools", "kotlinc", "bin", "kotlinc"))
KOTLIN_STDLIB = os.path.join(
    os.path.dirname(os.path.dirname(KOTLINC)), "lib", "kotlin-stdlib.jar")
LIBS = os.environ.get("LIBS_DIR", os.path.join(APP, "libs"))

BUILD = os.path.join(APP, "build", "manual")
AAR_DIR = os.path.join(BUILD, "aar")
COMPILED = os.path.join(BUILD, "compiled")
GEN = os.path.join(BUILD, "gen")
CLASSES = os.path.join(BUILD, "classes")
DEX = os.path.join(BUILD, "dex")
SRC = os.path.join(APP, "app", "src", "main")
KEYSTORE = os.environ.get("KEYSTORE", os.path.join(BUILD, "debug.keystore"))


def run(cmd, **kw):
    print("+", " ".join(str(c) for c in cmd))
    r = subprocess.run(cmd, **kw)
    if r.returncode != 0:
        raise SystemExit(f"FAILED ({r.returncode}): {' '.join(str(c) for c in cmd)}")
    return r


def manifest_package(path):
    tree = ET.parse(path)
    return tree.getroot().get("package")


def main():
    for d in (AAR_DIR, COMPILED, GEN, CLASSES, DEX):
        os.makedirs(d, exist_ok=True)

    # 1. Unpack AARs; collect package names + classes.jars.
    lib_packages = []
    lib_jars = []
    flat_zips = []
    for aar in sorted(glob.glob(os.path.join(LIBS, "*.aar"))):
        name = os.path.basename(aar)[:-4]
        out = os.path.join(AAR_DIR, name)
        if not os.path.exists(os.path.join(out, "classes.jar")):
            with zipfile.ZipFile(aar) as z:
                z.extractall(out)
        pkg = manifest_package(os.path.join(out, "AndroidManifest.xml"))
        lib_packages.append(pkg)
        lib_jars.append(os.path.join(out, "classes.jar"))
        res = os.path.join(out, "res")
        if os.path.isdir(res) and os.listdir(res):
            flat = os.path.join(COMPILED, name + ".zip")
            if not os.path.exists(flat):
                run([AAPT2, "compile", "--dir", res, "-o", flat])
            flat_zips.append(flat)
    print(f"libraries: {len(lib_packages)} packages, {len(flat_zips)} with resources")

    # Extra jars (non-AAR) for compile + dex, except the kotlin-stdlib family
    # (kotlinc's bundled 1.9.24 stdlib is used instead).
    extra_jars = []
    for jar in sorted(glob.glob(os.path.join(LIBS, "*.jar"))):
        base = os.path.basename(jar)
        if "kotlin-stdlib" in base:
            continue
        extra_jars.append(jar)
    print(f"extra jars: {len(extra_jars)}")

    # 2. Compile the app's own resources.
    app_flat = os.path.join(COMPILED, "app.zip")
    run([AAPT2, "compile", "--dir", os.path.join(SRC, "res"), "-o", app_flat])

    # 3. Link: produces the APK skeleton + R.java for every package.
    unsigned_apk = os.path.join(BUILD, "app-unsigned.apk")
    link = [AAPT2, "link", "-o", unsigned_apk,
            "-I", ANDROID_JAR,
            "--manifest", os.path.join(SRC, "AndroidManifest.xml"),
            "--java", GEN,
            "--min-sdk-version", "28",
            "--target-sdk-version", "34",
            "--version-code", os.environ.get("VERSION_CODE", "1"),
            "--version-name", os.environ.get("VERSION_NAME", "1.0"),
            "--auto-add-overlay",
            "-R", app_flat]
    for f in flat_zips:
        link += ["-R", f]
    for pkg in lib_packages:
        link += ["--extra-packages", pkg]
    run(link)

    # 4. Compile generated R.java.
    r_java = glob.glob(os.path.join(GEN, "**", "R.java"), recursive=True)
    print(f"R.java files: {len(r_java)}")
    cp = ":".join([ANDROID_JAR] + lib_jars + extra_jars)
    run(["javac", "--release", "17", "-cp", cp, "-d", CLASSES] + r_java)

    # 5. Compile Kotlin sources (R classes on the classpath).
    kt_files = glob.glob(os.path.join(SRC, "java", "**", "*.kt"), recursive=True)
    run([KOTLINC, "-jvm-target", "17", "-cp", cp + ":" + CLASSES,
         "-d", CLASSES] + kt_files)

    # 6. Dex everything (program classes + libraries + bundled stdlib).
    # R8 8.2.2-dev NPEs on MethodParameters attributes with unnamed
    # parameters (appcompat); strip them first (idempotent).
    run(["python3", os.path.join(APP, "tools", "strip_methodparams.py"),
         CLASSES] + lib_jars + extra_jars)
    # This d8 build rejects a bare directory of .class files as program
    # input, so jar the program classes first.
    program_jar = os.path.join(BUILD, "program.jar")
    if os.path.exists(program_jar):
        os.remove(program_jar)
    run(["jar", "cf", program_jar, "-C", CLASSES, "."])
    dex_inputs = [program_jar] + lib_jars + extra_jars + [KOTLIN_STDLIB]
    run([D8, "--lib", ANDROID_JAR, "--min-api", "28", "--release",
         "--output", DEX] + dex_inputs)

    # 7. Add dex files to the APK.
    dex_files = sorted(glob.glob(os.path.join(DEX, "classes*.dex")))
    print(f"dex files: {[os.path.basename(f) for f in dex_files]}")
    with zipfile.ZipFile(unsigned_apk, "a", zipfile.ZIP_DEFLATED) as z:
        for dex in dex_files:
            z.write(dex, os.path.basename(dex))

    # 8. Align + sign with a debug keystore.
    aligned_apk = os.path.join(BUILD, "app-aligned.apk")
    out_apk = os.environ.get("APK_OUT", os.path.join(APP, "app-debug.apk"))
    run([ZIPALIGN, "-f", "4", unsigned_apk, aligned_apk])
    alias = os.environ.get("KS_ALIAS", "androiddebugkey")
    ks_pass_env = os.environ.get("KS_PASS")  # name of env var holding password
    if not os.path.exists(KEYSTORE):
        if ks_pass_env:
            raise SystemExit(f"KEYSTORE {KEYSTORE} does not exist; create it first")
        run(["keytool", "-genkeypair", "-keystore", KEYSTORE,
             "-alias", alias, "-storepass", "android",
             "-keypass", "android", "-keyalg", "RSA", "-keysize", "2048",
             "-validity", "10000",
             "-dname", "CN=Android Debug,O=Android,C=US"])
    ks_pass = f"env:{ks_pass_env}" if ks_pass_env else "pass:android"
    run([APKSIGNER, "sign", "--ks", KEYSTORE, "--ks-key-alias", alias,
         "--ks-pass", ks_pass, "--key-pass", ks_pass,
         "--out", out_apk, aligned_apk])
    run([APKSIGNER, "verify", "--verbose", out_apk])
    print("APK:", out_apk)


if __name__ == "__main__":
    main()
