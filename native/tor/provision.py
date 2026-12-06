"""Install the pinned Android native toolchain in the project's tool directory."""
import fcntl
import hashlib
from pathlib import Path
import shutil
import subprocess
import tarfile
import tempfile
import tomllib

from build import ABIS, NDK, RUST, SOURCE

HOST = "x86_64-unknown-linux-gnu"
MANIFEST_SHA256 = "5b7037aed7436905b9c8ebc5af92554df9e045408a294a8f08f216ff7687d273"


def download(url, expected, dest):
    if dest.exists() and sha256(dest) == expected:
        return
    with tempfile.NamedTemporaryFile(dir=dest.parent, delete=False) as tmp:
        path = Path(tmp.name)
    try:
        subprocess.run(["curl", "--fail", "--location", "--proto", "=https",
                        "--proto-redir", "=https", "--retry", "2", "--output", path, url], check=True)
        if sha256(path) != expected:
            raise SystemExit(f"Checksum mismatch for {dest.name}")
        path.replace(dest)
    finally:
        path.unlink(missing_ok=True)


def sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def install_rust(tools):
    prefix = tools / "rust" / RUST
    if (prefix / "bin/rustc").is_file():
        return
    downloads = tools / "rust/downloads"
    downloads.mkdir(parents=True, exist_ok=True)
    manifest = downloads / f"channel-rust-{RUST}.toml"
    download(f"https://static.rust-lang.org/dist/{manifest.name}", MANIFEST_SHA256, manifest)
    packages = tomllib.loads(manifest.read_text())["pkg"]
    components = [("rustc", HOST), ("cargo", HOST), ("rust-std", HOST)]
    components.extend(("rust-std", target) for target, _ in ABIS.values())
    with tempfile.TemporaryDirectory(dir=prefix.parent) as tmp:
        work = Path(tmp)
        stage = work / "toolchain"
        for name, target in components:
            release = packages[name]["target"][target]
            url = release["xz_url"]
            archive = downloads / url.rsplit("/", 1)[1]
            download(url, release["xz_hash"], archive)
            with tarfile.open(archive, "r:xz") as tar:
                tar.extractall(work, filter="data")
            src = work / archive.name.removesuffix(".tar.xz")
            subprocess.run([src / "install.sh", f"--prefix={stage}", "--disable-ldconfig"], check=True)
            shutil.rmtree(src)
        stage.rename(prefix)


def main():
    tools = SOURCE.parents[1] / ".toolchains"
    tools.mkdir(exist_ok=True)
    with (tools / "tor-setup.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        ndk = tools / "android-sdk/ndk" / NDK
        if not (ndk / "source.properties").is_file():
            subprocess.run(["sdkmanager", f"--sdk_root={tools / 'android-sdk'}",
                            "--install", f"ndk;{NDK}"], check=True)
        install_rust(tools)


if __name__ == "__main__":
    main()
