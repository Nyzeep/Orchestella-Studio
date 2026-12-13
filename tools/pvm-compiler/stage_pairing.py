"""PVM-09: deterministic, public build pairing. Not an authentication mechanism."""
import argparse
import hashlib
import json
from pathlib import Path

import assemble_payload_libs as compiler


def pair(staging: Path, payload: Path, identity: str, output: Path) -> bool:
    """Only write into the generated assets directory, never into staging."""
    if any(output.resolve().is_relative_to(root.resolve()) for root in (staging, payload)):
        raise compiler.fail("generated assets must be separate from the staged inputs")
    output.mkdir(parents=True, exist_ok=True)
    marker = output / "accel_token"
    # A successful previous generation must not survive a switch to a fixture.
    marker.unlink(missing_ok=True)
    if (staging / "assets" / marker.name).exists():
        raise compiler.fail("unexpected external pairing asset; regenerate clean compiler staging")
    manifest = staging / compiler.MANIFEST_RELATIVE
    declared = json.loads(manifest.read_bytes())
    # CI's size-only extension deliberately has an empty library list. Neither it
    # nor an explicitly FAKE engine is ever eligible for production dispatch.
    if declared.get("engine") != compiler.ENGINE_CLANG or not declared.get("libs"):
        return False
    info = compiler.verify_manifest(staging)
    if not identity.strip() or info["target_triple"] != "aarch64-unknown-linux-android":
        raise compiler.fail("incompatible build or compiler identity")
    entry = payload / "arm64-v8a" / info["payload_binary"]
    libs = [staging / "arm64-v8a" / name for name in compiler.REQUIRED_COMPILER_SOS]
    for file in [entry, *libs]:
        if file.is_symlink() or not file.is_file():
            raise compiler.fail("missing or indirect compiler input")
        # The generator's current stubs export the two entry names; older
        # fixtures used the explicit PVM04 marker.
        image = file.read_bytes()
        if any(name in image for name in (
                compiler.PLACEHOLDER_SYMBOL.encode("ascii"), b"pvm_llvm_stub_entry", b"pvm_clang_stub_entry")):
            return False
        del image
        if not compiler.verify_so(file)["load_aligns"]:
            raise compiler.fail("compiler input has no loadable segments")
    compiler.check_payload_engine(entry, info["engine"])
    if "libc.so" not in compiler.elf_needed_libraries(libs[0]):
        raise compiler.fail("LLVM engine is not an Android compiler library")
    if "libLLVM.so" not in compiler.elf_needed_libraries(libs[1]):
        raise compiler.fail("clang compiler is not linked to the staged LLVM engine")
    # Bind to variant, package, version, source revision, manifest (pinned .so
    # digests) and the separate compiler entrypoint. Never print marker bytes.
    digest = hashlib.sha256(b"Orchestella:AXP1:pairing:v1\0")
    digest.update(identity.encode("utf-8") + b"\0")
    for source in (manifest, entry):
        digest.update(bytes.fromhex(compiler.sha256_file(source)))
    marker.write_bytes(digest.hexdigest()[:32].encode("ascii"))
    return True


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--compiler", type=Path, required=True)
    parser.add_argument("--payload", type=Path, required=True)
    parser.add_argument("--identity", required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    generated = pair(args.compiler, args.payload, args.identity, args.output)
    print("PVM_PAIRING_STAGED" if generated else "PVM_PAIRING_OMITTED")
