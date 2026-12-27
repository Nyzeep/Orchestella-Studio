"""Offline check of signed Ubuntu and Void inputs before staging isolated UML fixtures.

Use a Linux host with gpgv, the Ubuntu cloudimage keyring and python3-cryptography.
The app pins the verified artifact bytes, not a mutable online checksum service.
"""
import argparse
import base64
import hashlib
import json
import subprocess
import tarfile
from pathlib import Path

HERE = Path(__file__).resolve().parent
VOID_KEY = "add872570b2c0f3db1a676a752b5989fa1fe7ac38ee8991cad70ef6aaedb04d4"
VOID_INDEX = "c7f17b27b0045029154bd4e3b4b2d39cb8d8b6fc1546a899dc9cb6bf35a76683"
VOID_SIG = "c106ddad510d6e1fc2335ec9057910a5e0d46b54c68b5f6aa34ebddb4dc1d944"
CLOUD_KEY = "D2EB44626FDDC30B513D5BB71A5D6C4C7DB87C81"


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def checked_file(path, digest, size=None):
    require(not path.is_symlink() and path.is_file(), f"Invalid file: {path.name}")
    if size is not None:
        require(path.stat().st_size == size, f"Size mismatch: {path.name}")
    sha = hashlib.sha256()
    with path.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            sha.update(chunk)
    require(sha.hexdigest() == digest, f"SHA-256 mismatch: {path.name}")
    return path


def verify_cloud(cache):
    spec = json.loads((HERE / "ubuntu-26.04.1-uml-arm64-rootfs.lock.json").read_text("utf8"))["upstream_cloudimg"]
    name = spec["file_name"]
    require(spec["url"] == "https://cloud-images.ubuntu.com/releases/resolute/release-20261212/" + name,
            "Expected a dated Canonical release")
    index = checked_file(cache / "verification/ubsha", spec["local_sha256sums_sha256"])
    sig = checked_file(cache / "verification/ubsig", spec["local_sha256sums_sig_sha256"])
    proof = subprocess.run(["gpgv", "--status-fd", "1", "--keyring",
                            "/usr/share/keyrings/ubuntu-cloudimage-keyring.gpg", str(sig), str(index)],
                           check=True, capture_output=True, text=True)
    require(any(line.startswith("[GNUPG:] VALIDSIG " + CLOUD_KEY + " ") for line in proof.stdout.splitlines()),
            "Unexpected Canonical signer")
    require(index.read_text("ascii").splitlines().count(spec["sha256"] + " *" + name) == 1,
            "Signed index does not bind the cloudimg")
    checked_file(cache / name, spec["sha256"], spec["size_bytes"])
    return {"name": name, "sha256": spec["sha256"], "signer": CLOUD_KEY, "url": spec["url"]}


def verify_void(cache):
    from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey
    spec = json.loads((HERE / "uml-trials-v1.json").read_text("utf8"))["profiles"]["void"]
    name = "void-aarch64-musl-ROOTFS-20250202.tar.xz"
    require(spec["url"] == "https://repo-default.voidlinux.org/live/20250202/" + name,
            "Expected a dated Void release")
    verification = cache / "verification"
    key = checked_file(verification / "vkey", VOID_KEY).read_bytes().splitlines()
    index = checked_file(verification / "vsha", VOID_INDEX).read_bytes()
    signature = checked_file(verification / "vsig", VOID_SIG).read_bytes().splitlines()
    packet = base64.b64decode(key[1], validate=True)
    sig = base64.b64decode(signature[1], validate=True)
    require(len(packet) == 42 and packet[:2] == b"Ed" and len(sig) == 74 and sig[:2] == b"ED"
            and packet[2:10] == sig[2:10] and len(signature) == 4
            and signature[2].startswith(b"trusted comment: "), "Unexpected minisign envelope")
    pub = Ed25519PublicKey.from_public_bytes(packet[10:])
    pub.verify(sig[10:], hashlib.blake2b(index).digest())
    pub.verify(base64.b64decode(signature[3], validate=True), sig[10:] + signature[2][17:])
    require(index.decode("ascii").splitlines().count(f"SHA256 ({name}) = {spec['sha256']}") == 1,
            "Signed index does not bind the musl ROOTFS")
    source = checked_file(cache / name, spec["sha256"], spec["size"])
    required = {"usr/bin/" + executable for executable in (
        "xbps-query", "xbps-install", "runit", "runit-init", "runsvdir", "sv", "setsid", "chpasswd",
        "usermod", "useradd", "bash", "tar", "visudo", "sudo", "su", "setpriv", "id", "xbps-pkgdb")}
    required |= {"etc/runit/2", "etc/runit/3", "usr/lib/libc.so", "etc/ssl/certs/ca-certificates.crt"}
    keys = 0
    lib_bytes = 0
    links = {}
    repository = None
    with tarfile.open(source, "r|xz") as archive:
        for member in archive:
            path = member.name.removeprefix("./")
            if member.issym():
                links[path] = member.linkname
            if member.isfile() and member.size:
                required.discard(path)
                keys += int(path.startswith("var/db/xbps/keys/") and path.endswith(".plist"))
                if path.startswith("usr/lib/"):
                    lib_bytes += member.size
                if path == "usr/share/xbps.d/00-repository-main.conf":
                    repository = archive.extractfile(member).read().decode("ascii").strip()
    require(not required, f"Missing Void prerequisites: {sorted(required)}")
    require(keys > 0 and repository == "repository=https://repo-default.voidlinux.org/current/aarch64",
            "Unexpected XBPS trust or repository")
    require(links.get("usr/bin/init") == "runit-init" and links.get("sbin") == "usr/bin"
            and links.get("usr/lib64") == "lib" and lib_bytes < 192 * 1024 * 1024, "Unexpected bootstrap layout")
    return {"name": name, "sha256": spec["sha256"], "signer": VOID_KEY, "xbps_keys": keys,
            "repo": repository, "library_bytes": lib_bytes, "url": spec["url"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("cache", type=Path, help="ROOTFS archives alongside verification/{ubsha,ubsig,vkey,vsha,vsig}")
    args = parser.parse_args()
    for verifier in (verify_cloud, verify_void):
        print(json.dumps(verifier(args.cache)), flush=True)
