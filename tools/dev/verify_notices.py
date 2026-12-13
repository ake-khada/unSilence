"""Verify the bundled offline catalogue against release inputs without fetching metadata."""
import hashlib
import json
import os
from pathlib import Path
import runpy
import subprocess
import sys


ROOT = Path(__file__).resolve().parents[2]
CATALOGUE = ROOT / "app/src/main/assets/notices/third-party.json"
NATIVE = ROOT / "native/tor"
EXTRAS = {"cargo", "platform", "native", "font", "data"}


def native_pins(coordinates):
    crates = sorted(c for c in coordinates if c.startswith("cargo:"))
    pins = {
        name: hashlib.sha256((NATIVE / name).read_bytes()).hexdigest()
        for name in ("Cargo.lock", "Cargo.toml", "libraries.sha256.json")
    }
    pins["crates"] = hashlib.sha256("\n".join(crates).encode()).hexdigest()
    return pins


def review_native(catalogue):
    """Recheck target-specific dependencies after updating the native build."""
    config = runpy.run_path(str(NATIVE / "build.py"))
    tools = ROOT / ".toolchains"
    rust = tools / "rust" / config["RUST"] / "bin"
    env = dict(os.environ, RUSTC=str(rust / "rustc"), CARGO_HOME=str(tools / "cargo"))
    crates = set()
    for target, _ in config["ABIS"].values():
        tree = subprocess.check_output(
            [rust / "cargo", "tree", "--locked", "--offline", "--target", target,
             "--edges", "normal,no-proc-macro", "--format", "{p}", "--prefix", "none"],
            cwd=NATIVE, env=env, text=True,
        )
        for line in tree.splitlines()[1:]:
            name, version, *_ = line.split()
            crates.add(f"cargo:{name}:{version.removeprefix('v')}")
    indexed = {e["id"] for e in catalogue["libraries"] if e["id"].startswith("cargo:")}
    if crates != indexed:
        raise ValueError(f"Missing crates {sorted(crates - indexed)}, stale crates {sorted(indexed - crates)}")
    print(json.dumps(native_pins(crates), sort_keys=True))


def verify(catalogue, modules):
    texts = catalogue["texts"]
    indexed = set()
    for entry in catalogue["libraries"]:
        name = entry["id"]
        if name in indexed or len(name.split(":")) != 3:
            raise ValueError(f"Invalid or duplicate library: {name}")
        indexed.add(name)
        if not entry["licence"].strip() or not entry["source"].startswith("https://"):
            raise ValueError(f"Missing licence or source for {name}")
        if not entry["notices"] or any(not texts.get(key, "").strip() for key in entry["notices"]):
            raise ValueError(f"Missing notice text for {name}")

    missing = modules - indexed
    if missing:
        raise ValueError("Missing release notices for " + ", ".join(sorted(missing)))
    if catalogue["native"] != native_pins(indexed):
        raise ValueError("Native inputs or crate list changed. Review third-party notices.")
    return {name for name in indexed - modules if name.split(":")[0] not in EXTRAS}


if __name__ == "__main__":
    try:
        data = json.loads(CATALOGUE.read_text(encoding="utf-8"))
        if sys.argv[1:] == ["--review-native"]:
            review_native(data)
            sys.exit(0)
        stale = verify(data, set(sys.argv[1:]))
    except (ValueError, KeyError) as error:
        sys.exit(f"Release notices: {error}")
    if stale:
        print("Review stale release notices: " + ", ".join(sorted(stale)), file=sys.stderr)
    print(f"Checked {len(data['libraries'])} offline library entries.")
