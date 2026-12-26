#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Read-only comparison of a stalled guest wait and its owning host submits."""
import argparse
import json
from pathlib import Path
import re


def records(text, prefix):
    for line in text.splitlines():
        if line.startswith(prefix):
            fields = re.findall(r"(?:^|\s)([a-z0-9_]+)=(\S+)", line[len(prefix):])
            if len(dict(fields)) != len(fields):
                raise ValueError("duplicate receipt field")
            yield dict(fields)


def unique(rows):
    first = next(rows, None)
    if first is None or any(row != first for row in rows):
        raise ValueError("missing or conflicting receipt")
    return first


def check_run(guest, host, run_id):
    if not run_id or not re.fullmatch(r"[A-Za-z0-9._-]{1,48}", run_id):
        raise ValueError("invalid run")
    for text, marker in ((guest, "[session-meta] "), (host, "[host-meta] ")):
        if unique(records(text, marker))["run_id"] != run_id:
            raise ValueError("different run")


def device_id(row):
    device = row.get("dev")
    if device is not None and not re.fullmatch(r"[1-9]\d{0,19}@g[1-9]\d{0,9}", device):
        raise ValueError("invalid device generation")
    return device


def compare_frames(guest, host, run_id):
    """Associate submit receipts within one run. Ordering alone is not a GPU fence."""
    check_run(guest, host, run_id)
    host_rows = {}
    for row in records(host, "[uml-vk-host] render_submit "):
        host_rows.setdefault((device_id(row), row["seq"]), []).append(row)
    matched = conflicts = 0
    pending, frames, commits = [], [], {}
    seen = set()
    for raw in guest.splitlines():
        line = raw.removeprefix("Niri ")
        commit = next(records(line, "[uml-vk] presenter_commit "), None)
        if commit is not None:
            if commit["seq"] in commits:
                raise ValueError("duplicate presenter commit")
            commits[commit["seq"]] = commit
            continue
        diag = next(records(line, "[uml-vk] presenter_diag "), None)
        if diag is not None:
            frames.append(dict(diag=diag, preceding_submits=pending))
            pending = []
            continue
        for row in records(line, "[uml-vk] render_submit "):
            key = (device_id(row), row["seq"])
            candidates = host_rows.get(key, [])
            if key[0] is None:
                # Historical R17 had no device generation. Preserve the old
                # ambiguity, even when a later candidate looks plausible.
                candidates = [item for item in candidates if all(
                    item[k] == row[k] for k in ("sem", "sig", "cmds", "vr"))]
            found = candidates[0] if len(candidates) == 1 else {}
            count = int(row["cmds"])
            if (key in seen or not found or row["vr"] != "0" or found["skipped"] != "0"
                    or any(found[k] != row[k] for k in ("sem", "sig", "cmds", "vr"))
                    or not 0 <= count <= 2
                    or any(not re.fullmatch(r"[1-9]\d*@r[1-9]\d*", found.get(f"cb{i}", ""))
                           for i in range(count))
                    or (int(found["draw"]) and not re.fullmatch(r"[1-9]\d*@g[1-9]\d*", found["first_att"]))):
                conflicts += 1
            else:
                matched += 1
                pending.append(found)
            seen.add(key)
    for frame in frames:
        diag = frame["diag"]
        commit = commits.pop(diag["seq"], None)
        # This is a match to the Winit submission, not proof of display or
        # of which command buffer supplied a particular pixel.
        frame["commit"] = commit
        frame["commit_match"] = bool(commit and commit["hash"] == diag["hash"]
                                     and commit["width"] == diag["w"] and commit["height"] == diag["h"])
        frame["devices"] = sorted({s["dev"] for s in frame["preceding_submits"] if "dev" in s})
    return dict(run_id=run_id, matched=matched, conflicts=conflicts, frames=frames,
                trailing_submits=pending, stop=True)


def compare_wait(guest, host, run_id):
    """A timeout is always a stop condition, even when attribution fails."""
    result = dict(status="unverified", run_id=run_id, stop=True, observations_ms=[])
    try:
        check_run(guest, host, run_id)
        if re.search(r"VK_ERROR_DEVICE_LOST|\b(?:vr|result)=-4\b", guest + "\n" + host):
            raise ValueError("device lost")
        guest = re.sub(r"^Niri ", "", guest, flags=re.M)
        wait = unique(records(guest, "[uml-vk] timeline "))
        device = device_id(wait)
        result.update(device=device)

        def scoped(text, prefix):
            for row in records(text, prefix):
                identity = device_id(row)
                if (identity is None) != (device is None):
                    raise ValueError("mixed device trace formats")
                if identity == device:
                    yield row

        def rows(kind):
            return scoped(host, "[uml-vk-host] " + kind + " ")

        pair = unique(rows("timeline_pair"))
        sem = int(pair["sem"])
        target, current = int(pair["target"]), int(pair["current"])
        if sem <= 0 or not 0 <= current < target:
            raise ValueError("invalid wait")
        timeouts = list(rows("timeline_timeout"))
        for row in [wait, *timeouts]:
            if ((device and "sem" not in row) or row["count"] != "1" or int(row.get("sem", sem)) != sem
                    or (int(row["target"]), int(row["current"])) != (target, current)):
                raise ValueError("progress or different target")
        times = [int(row["waited_ms"]) for row in timeouts]
        result.update(observations_ms=times, target=target, current=current, semaphore=sem)
        if len(times) < 2 or times[0] <= 0 or times != sorted(set(times)):
            raise ValueError("need independent observations")
        last, pending = int(pair["last_completed_seq"]), int(pair["first_incomplete_seq"])
        if not 0 < last < pending:
            raise ValueError("invalid order")

        def receipt(seq):
            def by_seq(kind):
                return (r for r in rows(kind) if int(r["seq"]) == seq)

            def indexed(kind):
                entries = {}
                for r in by_seq(kind):
                    idx = int(r["idx"])
                    if entries.setdefault(idx, r) != r:
                        raise ValueError("conflicting " + kind)
                if sorted(entries) != list(range(len(entries))):
                    raise ValueError("missing " + kind)
                return [entries[k] for k in sorted(entries)]

            submit = unique(by_seq("submit"))
            detail = unique(r for r in scoped(guest, "[uml-vk] qdetail ") if int(r["seq"]) == seq)
            if (submit["ssem"] != f"{sem}:1" or submit["vr"] != "0" or detail["tl"] != "1"
                    or detail["same"] != "1" or int(submit["q"]) <= 0
                    or any(submit[k] != detail[k] for k in ("kind", "wait", "sig", "cmds", "vr"))):
                raise ValueError("ambiguous semaphore or guest/host disagreement")
            cbs, batches = indexed("submit_cb"), indexed("submit_batch")
            if not cbs or len(cbs) != int(submit["cmds"]) or any(int(b["id"]) <= 0 for b in cbs):
                raise ValueError("missing command buffer")
            # R15 has no per-batch or recording receipts. Preserve that gap
            # explicitly. A truncated new trace cannot masquerade as R15.
            if device and any(int(b["recording"]) <= 0 for b in cbs):
                raise ValueError("missing command recording")
            if not batches and (device or any("recording" in b for b in cbs)):
                raise ValueError("missing batch receipts")
            if batches:
                if (len(batches) != int(submit["batches"]) or sum(int(b["sc"]) for b in batches) != 1
                        or any(b["sc"] not in ("0", "1") for b in batches)
                        or sum(int(b["cc"]) for b in batches) != len(cbs)):
                    raise ValueError("incomplete batch coverage")
                if not any(b["sc"] == "1" and b["ssem"] == f"{sem}:" + submit["sig"] for b in batches):
                    raise ValueError("mismatched batch signal")
                base = 0
                for batch in batches:
                    count = int(batch["cc"])
                    if count < 0 or count > 2 or any(
                            batch[f"cb{k}"] != cbs[base + k]["id"] for k in range(count)):
                        raise ValueError("mismatched batch commands")
                    base += count
            sig = unique(by_seq("submit_sig"))
            attachment, gen = map(int, sig["att0"].split("@g"))
            if attachment <= 0 or gen <= 0 or sig["skipped"] != "0":
                raise ValueError("missing attachment or incomplete draw")
            barriers = indexed("submit_bar")
            bound = any(b["res"] == f"{attachment & 0xffffffff}@g{gen}" and b["kind"] == "2"
                        for b in barriers)
            return dict(seq=seq, queue=submit["q"], signal=int(submit["sig"]), batches=batches or None,
                        cb=[dict(id=int(b["id"]), recording=int(b.get("recording", 0)) or None) for b in cbs],
                        attachment=attachment, generation=gen, attachment_barrier_match=bound,
                        descriptor_version=int(sig["desc_v"]), descriptor_digest=sig["desc_h"],
                        render_pass={k: sig[k] for k in ("rp_fmt", "fb", "load", "store", "lay", "rp_id", "fb_id")},
                        draws=[{k: d[k] for k in ("pipe", "vs", "fs", "blend")} for d in indexed("submit_draw")])

        before, after = receipt(last), receipt(pending)
        if before["signal"] != current or not current < after["signal"] <= target:
            raise ValueError("wait boundary does not match submits")
        if before["queue"] != after["queue"]:
            raise ValueError("different queues")
        result.update(status="stalled", last_complete=before, first_pending=after,
                      changes=[k for k in before if before[k] != after[k]],
                      consecutive=pending == last + 1,
                      unchanged_draws=bool(before["draws"]) and before["draws"] == after["draws"])
    except (ValueError, KeyError, IndexError) as exc:
        result.update(reason=str(exc))
    return result


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("run_id")
    parser.add_argument("guest", type=Path)
    parser.add_argument("host", type=Path)
    parser.add_argument("--frames", action="store_true")
    args = parser.parse_args()
    compare = compare_frames if args.frames else compare_wait
    print(json.dumps(compare(args.guest.read_text(encoding="utf-8"), args.host.read_text(encoding="utf-8"),
                             args.run_id), indent=2))
    # An analysis result must never authorize continuing a failed hardware sequence.
    raise SystemExit(2)
