"""Build the four Android Arti libraries from pinned sources and verify cached bytes."""
import argparse
import fcntl
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

RUST = "1.100.1"
NDK = "28.2.13676358"
ABIS = {
    "arm64-v8a": ("aarch64-linux-android", "aarch64-linux-android"),
    "armeabi-v7a": ("armv7-linux-androideabi", "armv7a-linux-androideabi"),
    "x86": ("i686-linux-android", "i686-linux-android"),
    "x86_64": ("x86_64-linux-android", "x86_64-linux-android"),
}
LIBRARY = "libunsilence_tor.so"
SOURCE = Path(__file__).resolve().parent


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def native_input_id():
    files = [SOURCE / name for name in ("Cargo.toml", "Cargo.lock", "build.py", "libraries.sha256.json")]
    files.extend(sorted((SOURCE / "src").rglob("*.rs")))
    inputs = {str(path.relative_to(SOURCE)): digest(path) for path in files}
    return hashlib.sha256(json.dumps(inputs, sort_keys=True).encode()).hexdigest()


def verified(bundle, expected):
    try:
        return all(digest(bundle / "jniLibs" / abi / LIBRARY) == expected[abi] for abi in ABIS)
    except OSError:
        return False


def build(args, bundle, expected):
    rust_bin = args.rust.resolve() / "bin"
    cargo_home = args.cargo_home.resolve()
    target_dir = args.cache.resolve() / "cargo-target"
    ndk = args.ndk.resolve()
    compiler = ndk / "toolchains/llvm/prebuilt/linux-x86_64/bin"
    version = subprocess.check_output([rust_bin / "rustc", "--version"], text=True).split()
    if version[1] != RUST or f"Pkg.Revision = {NDK}" not in (ndk / "source.properties").read_text().splitlines():
        raise SystemExit(f"Expected Rust {RUST} and Android NDK {NDK}")
    env = dict(os.environ, PATH=str(rust_bin) + os.pathsep + os.environ["PATH"],
               CARGO_HOME=str(cargo_home), CARGO_TARGET_DIR=str(target_dir),
               RUSTC=str(rust_bin / "rustc"), CARGO_BUILD_JOBS="6")
    # Keep host paths out of string tables and panic locations.
    mappings = ((SOURCE, "/src"), (cargo_home, "/cargo"), (target_dir, "/target"), (ndk, "/ndk"))
    rust_flags = [f"--remap-path-prefix={src}={dest}" for src, dest in mappings]
    env["CARGO_ENCODED_RUSTFLAGS"] = "\x1f".join([*rust_flags, "-C", "link-arg=-Wl,-z,max-page-size=16384"])
    with tempfile.TemporaryDirectory(dir=args.cache) as work_dir:
        work = Path(work_dir)
        hashes = {}
        for abi, (target, cc) in ABIS.items():
            tag = target.replace("-", "_")
            linker = compiler / (cc + "26-clang")
            env["CC_" + tag] = str(linker)
            env["CXX_" + tag] = str(compiler / (cc + "26-clang++"))
            env["AR_" + tag] = str(compiler / "llvm-ar")
            env["CFLAGS_" + tag] = " ".join(f"-ffile-prefix-map={src}={dest}" for src, dest in mappings)
            env["CARGO_TARGET_" + tag.upper() + "_LINKER"] = str(linker)
            command = [rust_bin / "cargo", "build", "--release", "--locked", "--target", target]
            if args.offline:
                command.append("--offline")
            subprocess.run(command, env=env, cwd=SOURCE, check=True)
            out = work / "jniLibs" / abi / LIBRARY
            out.parent.mkdir(parents=True)
            shutil.copyfile(target_dir / target / "release" / LIBRARY, out)
            hashes[abi] = digest(out)
        (work / "sha256.json").write_text(json.dumps(hashes, sort_keys=True, indent=2) + "\n")
        if hashes != expected:
            raise SystemExit("Native outputs differ from the pinned fingerprints:\n" + json.dumps(hashes, indent=2))
        if bundle.exists():
            # Only replace our content-addressed entry, under the exclusive lock.
            shutil.rmtree(bundle)
        work.rename(bundle)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    tool_dir = SOURCE.parents[1] / ".toolchains"
    parser.add_argument("--rust", type=Path, default=tool_dir / "rust" / RUST)
    parser.add_argument("--ndk", type=Path, default=tool_dir / "android-sdk/ndk" / NDK)
    parser.add_argument("--cargo-home", type=Path, default=tool_dir / "cargo")
    parser.add_argument("--cache", type=Path, default=tool_dir / "tor-native")
    parser.add_argument("--stage", type=Path, help="Copy verified libraries into an Android build directory")
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    args.cache = args.cache.resolve()
    args.cache.mkdir(parents=True, exist_ok=True)
    expected = json.loads((SOURCE / "libraries.sha256.json").read_text())
    if set(expected) != set(ABIS):
        raise SystemExit("Expected one native fingerprint per supported ABI")
    bundle = args.cache / native_input_id()
    with (args.cache / "build.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        if not verified(bundle, expected):
            build(args, bundle, expected)
        if args.stage:
            for abi in ABIS:
                source = bundle / "jniLibs" / abi / LIBRARY
                dest = args.stage / abi / LIBRARY
                if dest.exists() and digest(dest) == expected[abi]:
                    continue
                dest.parent.mkdir(parents=True, exist_ok=True)
                with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as temp:
                    tmp = Path(temp.name)
                try:
                    shutil.copyfile(source, tmp)
                    tmp.replace(dest)
                finally:
                    tmp.unlink(missing_ok=True)
    print(bundle / "jniLibs")


if __name__ == "__main__":
    main()
