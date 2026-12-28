#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Review only synthetic client receipts, never connect to a device."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import struct

MIB = 1 << 20
SMALL = {"small", "cancel", "revoke", "space", "disconnect", "retry"}


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def expected(size):
    digest = hashlib.sha256()
    block = bytearray(range(256)) * 256
    for index in range(size // len(block)):
        struct.pack_into(">Q", block, 0, index)
        digest.update(block)
    return digest.hexdigest()


def review(data):
    mode = data["mode"]
    require(mode in SMALL | {"large"}, "unexpected trial")
    size = (128 if mode == "small" else 1024 if mode == "large" else 4) * MIB
    require(data["size"] == size and data["ok"] is True and data["released"] is True
            and data["originalIntact"] is True, "failed, unreleased or changed original")
    require(data["availableBefore"] >= size + 2048 * MIB and data["availableAfter"] > 0, "space")
    require(data["clientPeakKiB"] >= data["clientStartKiB"] > 0 and
            data["providerPeakKiB"] > 0 and data["providerStartKiB"] > 0, "PSS")
    result = {"mode": mode, "length": data["length"], "clientPeakKiB": data["clientPeakKiB"],
              "providerPeakKiB": data["providerPeakKiB"]}
    if mode in {"cancel", "revoke", "space"}:
        require(data["length"] == data["writeBytes"] == MIB and data["readBytes"] == -1, "unexpected partial")
        require(data["injected"] == {"cancel": "", "revoke": "revoked", "space": "ENOSPC"}[mode]
                and data["receipt"] == ("保存空间不足" if mode == "space" else "保存未完成"), "fault attribution")
    elif mode == "disconnect":
        require(data["length"] == data["writeBytes"] == size and data["readBytes"] == MIB and
                data["injected"] == "read-pipe" and data["receipt"] == "已写入，未能核验", "read interruption")
    else:
        require(data["length"] == size and data["receipt"] == "已保存并核验" and
                data["renamed"] is True and data["injected"] == "", "unconfirmed save")
        for side in ("write", "read", "reopen"):
            require(data[side + "Bytes"] == size and data[side + "Ns"] > 0, "short or untimed stream")
            if side != "reopen":
                require(data[side + "Samples"] >= size // (8 * MIB) + 2, "missing progress")
            result[side + "MiBs"] = round(size / MIB * 1e9 / data[side + "Ns"], 3)
        require(data["expected"] == data["observed"] == expected(size), "synthetic digest mismatch")
        result["sha256"] = data["observed"]
    return result


def batch(folder, name, modes):
    require(re.fullmatch(r"[a-f0-9-]{36}", name), "batch ID")
    files = sorted(folder.glob(name + "-*.json"))
    records = [json.loads(path.read_text("utf-8-sig")) for path in files]
    require(len(files) == len(modes) and {r["mode"] for r in records} == modes, "trial coverage")
    require(all(r["batch"] == name and path.name == name + "-" + r["mode"] + ".json"
                for path, r in zip(files, records)), "mixed batches")
    return [review(r) for r in records]


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--small", required=True)
    parser.add_argument("--large")
    args = parser.parse_args()
    reports = batch(args.folder, args.small, SMALL)
    if args.large:
        reports.extend(batch(args.folder, args.large, {"large"}))
    print(json.dumps(reports, indent=2))
