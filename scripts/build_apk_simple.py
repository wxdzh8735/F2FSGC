#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Build two APKs: release (real F2FS) and demo (simulated data)."""
import os, sys, subprocess, shutil, zipfile

PRJ  = r"C:\Users\wxd1z\WorkBuddy\Claw\F2FSGC"
SDK  = r"C:\Users\wxd1z\AppData\Local\Android\Sdk"
BT   = os.path.join(SDK, r"build-tools\36.0.0")
BUILD = os.path.join(PRJ, "build_simple")
APP  = os.path.join(PRJ, r"app\src\main")

AAPT2 = os.path.join(BT, "aapt2.exe").replace("\\", "/")
JAVAC = "javac"
D8     = os.path.join(BT, "d8.bat")
APKSIGNER = os.path.join(BT, "apksigner.bat")
ANDROID_JAR = os.path.join(SDK, r"platforms\android-34\android.jar")

BUILDCONFIG = os.path.join(APP, r"java\com\example\f2fsgc\BuildConfig.java")

print("Using android.jar:", ANDROID_JAR)

def run(cmd, label=""):
    print(f"\n>>> {label or cmd[0]}")
    print("CMD:", " ".join(cmd[:4]), "...")
    # Capture stderr to file for reliable output
    err_file = os.path.join(PRJ, "build_stderr.tmp")
    try:
        with open(err_file, "wb") as ef:
            r = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=ef)
        if r.stdout.strip():
            for l in r.stdout.strip().splitlines()[:10]: print("  ", l[:120])
        with open(err_file, "r", encoding="gbk", errors="replace") as ef:
            err_content = ef.read().strip()
        if err_content:
            for l in err_content.splitlines()[:20]:
                try: print("  ERR:", l[:200])
                except: print("  ERR: (encoding error)")
    finally:
        if os.path.exists(err_file):
            os.remove(err_file)
    if r.returncode != 0:
        print(f"  >>> FAILED (exit={r.returncode})")
        sys.exit(1)
    print("  OK")

def set_demo(enabled):
    with open(BUILDCONFIG, "r", encoding="utf-8") as f:
        content = f.read()
    if enabled:
        content = content.replace('IS_DEMO = false', 'IS_DEMO = true')
    else:
        content = content.replace('IS_DEMO = true', 'IS_DEMO = false')
    with open(BUILDCONFIG, "w", encoding="utf-8") as f:
        f.write(content)
    print(f"  BuildConfig.IS_DEMO = {enabled}")

def build_apk(name, out_name):
    print(f"\n{'='*50}")
    print(f"  BUILDING {name}")
    print(f"{'='*50}")

    # Step0: dirs
    for d in ["res", "gen", "classes", "dex", "apk"]:
        p = os.path.join(BUILD, d)
        if os.path.exists(p): shutil.rmtree(p)
        os.makedirs(p, exist_ok=True)

    # Step1: aapt2 compile
    print("\n========== STEP 1: aapt2 compile ==========")
    run([AAPT2, "compile", "--dir", os.path.join(APP, "res"),
          "-o", os.path.join(BUILD, r"res\compiled.flata")], "aapt2 compile")

    # Step2: aapt2 link
    print("\n========== STEP 2: aapt2 link ==========")
    run([AAPT2, "link",
          "-o", os.path.join(BUILD, "resources.ap_"),
          "--manifest", os.path.join(APP, "AndroidManifest.xml"),
          "-I", ANDROID_JAR,
          "--java", os.path.join(BUILD, "gen"),
          "--target-sdk-version", "33",
          "--version-code", "20",
          "--version-name", "10.0",
          os.path.join(BUILD, r"res\compiled.flata"),
          "--auto-add-overlay"], "aapt2 link")

    rjava = os.path.join(BUILD, r"gen\com\example\f2fsgc\R.java")
    if not os.path.exists(rjava):
        print("ERROR: R.java not generated!"); sys.exit(1)
    print("R.java:", rjava)

    # Step3: javac
    print("\n========== STEP 3: javac ==========")
    cp = ANDROID_JAR
    out_dir = os.path.join(BUILD, "classes")
    os.makedirs(out_dir, exist_ok=True)
    srcs = [
        os.path.join(APP, r"java\com\example\f2fsgc\BuildConfig.java"),
        os.path.join(APP, r"java\com\example\f2fsgc\F2fsHelper.java"),
        os.path.join(APP, r"java\com\example\f2fsgc\MainActivity.java"),
        os.path.join(APP, r"java\com\example\f2fsgc\ChartView.java"),
        os.path.join(APP, r"java\com\example\f2fsgc\GcBlockGridView.java"),
        rjava,
    ]
    print("Sources:", [os.path.basename(s) for s in srcs])
    run([JAVAC, "-source", "11", "-target", "11", "-encoding", "UTF-8",
          "-d", out_dir, "-cp", cp] + srcs, "javac")
    print("  javac OK")

    # Step4: d8
    print("\n========== STEP 4: d8 ==========")
    dex_dir = os.path.join(BUILD, "dex")
    os.makedirs(dex_dir, exist_ok=True)
    class_files = []
    for root, dirs, files in os.walk(out_dir):
        for f in files:
            if f.endswith(".class"):
                class_files.append(os.path.join(root, f))
    print(f"  {len(class_files)} class files")
    run([D8, "--min-api", "30", "--output", dex_dir] + class_files +
          ["--lib", ANDROID_JAR], "d8")
    print("  d8 OK")

    # Step5: package
    print("\n========== STEP 5: package ==========")
    apk_base = os.path.join(BUILD, r"apk\base.apk")
    shutil.copy2(os.path.join(BUILD, "resources.ap_"), apk_base)
    with zipfile.ZipFile(apk_base, "a") as z:
        for f in os.listdir(dex_dir):
            fp = os.path.join(dex_dir, f)
            z.write(fp, arcname=f)
    print("  packaged:", apk_base)

    # Step6: sign
    print("\n========== STEP 6: sign ==========")
    keystore = os.path.join(PRJ, "debug.keystore")
    if not os.path.exists(keystore):
        print("  Generating debug.keystore...")
        run(["keytool.exe", "-genkeypair", "-v",
              "-keystore", keystore, "-alias", "debug",
              "-keyalg", "RSA", "-keysize", "2048", "-validity", "10000",
              "-storepass", "android", "-keypass", "android",
              "-dname", "CN=Debug,O=Example,C=US"], "keytool")
    out_apk = os.path.join(PRJ, out_name)
    if os.path.exists(out_apk): os.remove(out_apk)
    run([APKSIGNER, "sign",
          "--ks", keystore,
          "--ks-pass", "pass:android",
          "--out", out_apk,
          apk_base], "apksigner")

    size = os.path.getsize(out_apk)
    print(f"\n  APK: {out_apk}")
    print(f"  Size: {size/1024:.1f} KB")
    return out_apk

# Save original BuildConfig
with open(BUILDCONFIG, "r", encoding="utf-8") as f:
    ORIGINAL_BUILDCONFIG = f.read()

# Build release (IS_DEMO = false)
set_demo(False)
apk_release = build_apk("RELEASE", "F2FSGC-release.apk")

# Build demo (IS_DEMO = true)
set_demo(True)
apk_demo = build_apk("DEMO", "F2FSGC-demo.apk")

# Restore original BuildConfig
with open(BUILDCONFIG, "w", encoding="utf-8") as f:
    f.write(ORIGINAL_BUILDCONFIG)
print("\n  Restored original BuildConfig.java")

print(f"\n{'='*50}")
print("  BOTH APKs BUILT SUCCESSFULLY!")
print(f"{'='*50}")
print(f"  Release: {apk_release}")
print(f"  Demo:    {apk_demo}")
