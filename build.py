"""Builds Burrow for every system into the dist folder: python build.py [version number]

Needs Go, and for Android also the Android SDK and a Java compiler. Set GO, ANDROID_HOME or JAVA_HOME if they are elsewhere.
android/burrow.keystore is made the first time. Keep it: phones only accept updates signed with the same one.
"""
import os, pathlib, secrets, shutil, subprocess, sys, zipfile

here = pathlib.Path(__file__).resolve().parent
home = pathlib.Path.home()
dist, work = here / "dist", here / "dist" / "work"
go = os.environ.get("GO") or shutil.which("go") or str(home / "sdk/go1.27.5/go/bin/go.exe")
sdk = pathlib.Path(os.environ.get("ANDROID_HOME") or home / "AppData/Local/Android/Sdk")
java = pathlib.Path(os.environ.get("JAVA_HOME") or "C:/Program Files/Android/Android Studio/jbr")
version = int(sys.argv[1]) if len(sys.argv) > 1 else 1


def run(*words, **env):
    flags = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}
    subprocess.run([str(w) for w in words], check=True, cwd=here, env={**os.environ, **env}, **flags)


def build(system, chip, out, extra=""):
    run(go, "build", "-trimpath", "-ldflags", "-s -w" + extra, "-o", out, ".", GOOS=system, GOARCH=chip, CGO_ENABLED="0", GOTOOLCHAIN="local")
    print("built", out.name)


def apk():
    tools = sorted((sdk / "build-tools").iterdir())[-1]
    jar = sorted((sdk / "platforms").iterdir())[-1] / "android.jar"
    exe, bat = (".exe", ".bat") if os.name == "nt" else ("", "")
    javac, code = java / "bin" / ("javac" + exe), here / "android"
    os.environ["JAVA_HOME"] = str(java)
    run(tools / ("aapt2" + exe), "compile", "--dir", code / "res", "-o", work / "res.zip")
    run(tools / ("aapt2" + exe), "link", "-I", jar, "--manifest", code / "AndroidManifest.xml", "--java", work / "gen",
        "--version-code", version, "--version-name", f"1.{version}", "-o", work / "raw.apk", work / "res.zip")
    sources = [*(code / "src").rglob("*.java"), *(work / "gen").rglob("*.java")]
    run(javac, "-nowarn", "-source", "11", "-target", "11", "-encoding", "utf-8", "-classpath", jar, "-d", work / "classes", *sources)
    run(tools / ("d8" + bat), "--release", "--min-api", "29", "--lib", jar, "--output", work, *(work / "classes").rglob("*.class"))
    build("android", "arm64", work / "libburrow.so")
    with zipfile.ZipFile(work / "raw.apk", "a", zipfile.ZIP_DEFLATED) as z:
        z.write(work / "classes.dex", "classes.dex")
        z.write(work / "libburrow.so", "lib/arm64-v8a/libburrow.so")
    run(tools / ("zipalign" + exe), "-f", "-p", "4", work / "raw.apk", work / "aligned.apk")
    store, secret = code / "burrow.keystore", code / "burrow.keystore.password"
    if not store.exists():
        secret.write_text(secrets.token_urlsafe(24))
        run(java / "bin" / ("keytool" + exe), "-genkeypair", "-keystore", store, "-storepass:file", secret, "-alias", "burrow",
            "-keyalg", "EC", "-groupname", "secp256r1", "-validity", "20000", "-dname", "CN=SnadWorm Burrow")
    run(tools / ("apksigner" + bat), "sign", "--ks", store, "--ks-pass", f"file:{secret}", "--out", dist / "burrow.apk", work / "aligned.apk")
    (dist / "burrow.apk.idsig").unlink(missing_ok=True)
    print("built burrow.apk")


shutil.rmtree(work, ignore_errors=True)
for folder in (work / "gen", work / "classes"):
    folder.mkdir(parents=True)
build("windows", "amd64", dist / "burrow.exe", " -H windowsgui")
build("linux", "amd64", dist / "burrow-linux")
build("linux", "arm64", dist / "burrow-linux-arm64")
build("darwin", "arm64", dist / "burrow-mac")
build("darwin", "amd64", dist / "burrow-mac-intel")
apk()
shutil.rmtree(work)
