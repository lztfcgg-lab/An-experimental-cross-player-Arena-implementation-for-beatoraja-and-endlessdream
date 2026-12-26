"""Compile in a temporary directory and run offline tests."""
import argparse
import hashlib
import os
from pathlib import Path
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parent
HOSTS = {
    "legacy": ("8", "fa8fb06126da0b6cb10944a5ba870b9c7bb5eaab344a92378c3602afc312058c"),
    "modern": ("17", "fed36629102384b12d8a6f4680b2ad4310f8f66f050327ebac4c14c067a134bd"),
}


def verify(mode, jar, direct):
    release, digest = HOSTS[mode]
    if hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
        raise SystemExit(f"Unexpected {mode} host digest")
    tests = ["RoomTest"]
    if mode == "modern":
        tests.append("ChannelTest")
    sources = [str(p) for folder in ("shared", mode)
               for p in sorted((ROOT / folder / "arena").glob("*.java"))]
    sources.extend(str(ROOT / "tests" / "arena" / (test + ".java")) for test in tests)
    if direct:
        sources.extend(str(p) for p in sorted((ROOT / "direct" / "arena").glob("*.java")))
    with tempfile.TemporaryDirectory() as out:
        print(mode, flush=True)
        subprocess.run(["javac", "--release", release, "-Xlint:-options", "-encoding",
                        "UTF-8", "-cp", str(jar), "-d", out, *sources], check=True)
        for test in tests:
            subprocess.run(["java", "-cp", out + os.pathsep + str(jar), "arena." + test], check=True)


        if direct:
            import sys
            sys.path.insert(0, str(ROOT / "direct"))
            from demo import run
            run(out + os.pathsep + str(jar.resolve()))


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for name in HOSTS:
        parser.add_argument("--" + name, type=Path)
    parser.add_argument("--direct", action="store_true")
    options = vars(parser.parse_args())
    direct = options.pop("direct")
    if not any(options.values()):
        parser.error("Provide --legacy or --modern")
    for name, path in options.items():
        if path:
            verify(name, path, direct)
