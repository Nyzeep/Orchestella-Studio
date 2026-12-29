#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Recheck the private notes run. Never join clocks across the UML boundary."""
import argparse
import hashlib
import io
import json
import math
from pathlib import Path
import re
import statistics
import zlib

WIDTH, HEIGHT = 800, 448
PITCH = WIDTH * 3
ACTIONS = {"initial": "focus", "saved": "save", "unsaved": "type", "reopened": "open",
           "zoom": "zoom", "burst": "type", "reloaded": "open", "foreground": "focus",
           "reconnect": "focus", "angle90": "zoom", "angle270": "zoom", "final": "open"}


def require(value, message):
    if not value:
        raise ValueError(message)


def sha(b):
    return hashlib.sha256(b).hexdigest()


def integer(value, minimum=1):
    require(type(value) is int and value >= minimum, "invalid integer")
    return value


def frames(events, paired=False):
    """Validate the ordered event stream before computing any timing statistics."""
    out, outstanding, sessions, callbacks = [], {}, set(), set()
    session = ""
    mode = "audit"
    seq = last = 0
    quit_seen = unmapped = False
    for row in events:
        kind = row["event"]
        require(not unmapped and integer(row["ns"]) >= last, "clock or lifecycle")
        last = row["ns"]
        if kind == "release":
            buf = integer(row["buffer"])
            gen = integer(row["gen"])
            require(outstanding.pop(buf, None) == gen, "wrong buffer release")
            out[gen-1][kind] = row
        elif kind == "unmapped":
            require(quit_seen and not outstanding and integer(row["outstanding"], 0) == 0, "busy on exit")
            unmapped = True
        elif quit_seen:
            raise ValueError("event after quit")
        elif kind == "connected":
            mode = row["mode"] if paired else row.get("mode", "audit")
            require(mode == "audit" or (paired and mode == "direct"), "invalid receiver mode")
            require(not session and re.fullmatch("[0-9a-f]{16}", row["session"]) and row["session"] not in sessions,
                    "duplicate or nested session")
            session = row["session"]
            sessions.add(session)
        elif kind == "disconnected":
            require(seq and integer(row["after"]) == len(out) and "sent" in out[-1], "interrupted frame")
            session, seq = "", 0
        elif kind == "quit":
            require(seq and integer(row["generations"]) == len(out) and "sent" in out[-1], "missing frame")
            quit_seen = True
        elif kind == "input":
            seq += 1
            require(session and row["session"] == session and integer(row["seq"]) == seq
                    and integer(row["gen"]) == len(out)+1 <= 1024
                    and (not out or "sent" in out[-1]) and (seq > 1 or row["op"] == "focus")
                    and type(row["zoom"]) is bool and 0 <= integer(row["chars"], 0) <= 2048
                    and re.fullmatch("[a-f0-9]{64}", row["document"]), "input sequence")
            out.append({kind: row, "mode": mode})
        else:
            require(out and session and integer(row["gen"]) == len(out), "unknown generation")
            current = out[-1]
            require(kind not in current, "duplicate event")
            if kind == "commit":
                buf, callback = integer(row["buffer"]), integer(row["callback"])
                require(buf in (11, 12) and buf not in outstanding, "buffer in use")
                require(callback not in callbacks, "reused callback")
                outstanding[buf] = len(out)
                callbacks.add(callback)
            elif kind == "callback":
                require("commit" in current and integer(row["callback"]) == current["commit"]["callback"],
                        "missing or unrelated callback")
            elif kind == "before_map":
                require(mode == "audit" and len(out) == 1 and "callback" in current
                        and "readback" not in current and current.get("before", 0) < 12, "late background")
                current["before"] = current.get("before", 0) + 1
                continue
            elif kind == "readback":
                require(mode == "audit" and "callback" in current and row["reference"] == row["rgb"] and integer(row["fds"]),
                        "software/compositor mismatch")
            elif kind == "source":
                ids = row["tiles"]
                require(mode == "direct" and "callback" in current and integer(row["fds"])
                        and isinstance(ids, list) and 1 <= len(ids) <= 140
                        and all(integer(i, 0) < 140 for i in ids) and ids == sorted(set(ids))
                        and (seq != 1 or len(ids) == 140), "invalid tile sequence")
            elif kind == "sent" and mode == "direct":
                require("source" in current and integer(row["top"], 0) == 0
                        and integer(row["rows"]) == len(current["source"]["tiles"])
                        and integer(row["size"]) == row["rows"]*7681
                        and re.fullmatch("[0-9a-f]{64}", row["wire"]), "invalid tile record")
            elif kind == "sent":
                require("readback" in current and integer(row["size"]) <= PITCH*HEIGHT+4096
                        and integer(row["top"], 0) + integer(row["rows"]) <= HEIGHT
                        and (seq != 1 or row["rows"] == HEIGHT), "invalid damage")
            else:
                raise ValueError("unknown event")
            current[kind] = row
    require(out and unmapped and not outstanding, "missing final release or unmap")
    return out


def decode(base, top, rows, encoded):
    require(0 <= top < HEIGHT and 1 <= rows <= HEIGHT-top and
            (len(base) == HEIGHT*PITCH if base is not None else rows == HEIGHT), "missing full image")
    z = zlib.decompressobj()
    patch = z.decompress(encoded, rows*PITCH+1)
    require(z.eof and not z.unused_data and not z.unconsumed_tail and len(patch) == rows*PITCH, "invalid zlib")
    return patch if base is None else base[:top*PITCH] + patch + base[(top+rows)*PITCH:]


def receive(folder, trace, android):
    rows = (folder / ("submitted.txt" if android else "received.txt")).read_text().splitlines()
    require(len(rows) == len(trace), "missing receipt")
    base = None
    last = epoch = 0
    observed = set()
    for frame, line in zip(trace, rows):
        fields = line.split()
        require(len(fields) == (17 if android else 10), "invalid receipt")
        i, s = frame["input"], frame["sent"]
        gen = i["gen"]
        require(fields[:8] == [i["session"], str(i["seq"]), str(gen), i["op"], str(s["top"]),
                               str(s["rows"]), frame["readback"]["rgb"], s["wire"]], "unrelated receipt")
        sent, received = map(int, fields[8:10])
        require(last < sent < received, "host clock")
        last = received
        host = dict(sent=sent, received=received, row=line)
        if android:
            submit, x, y, rotation, fds, pss, ticket = map(int, fields[10:])
            require(submit > received and min(x, y) >= 0 and rotation in (0, 90, 180, 270)
                    and min(ticket, fds, pss) > 0 and (ticket > epoch if i["seq"] == 1 else ticket == epoch),
                    "invalid submission")
            last, epoch = submit, ticket
            host.update(submit=submit, x=x, y=y, rotation=rotation, fds=fds, pss=pss)
        if i["seq"] == 1:
            base = None
        wire = folder / f"frame-{gen}.z"
        require(wire.stat().st_size == s["size"], "wrong payload length")
        encoded = wire.read_bytes()
        require(sha(encoded) == s["wire"], "changed bytes in transit")
        base = decode(base, s["top"], s["rows"], encoded)
        require(sha(base) == fields[6] and fields[6] not in observed, "stale pixels")
        observed.add(fields[6])
        frame["host"] = host
        yield base


def screen(data, host, rgb):
    from PIL import Image, ImageCms
    x, y = host["x"], host["y"]
    with Image.open(io.BytesIO(data), formats=["PNG"]) as image:
        require(not image.is_animated and max(image.size) <= 8192 and 0 <= x <= image.width-WIDTH
                and 0 <= y <= image.height-HEIGHT and (image.width > image.height) == (host["rotation"] in (90, 270)),
                "invalid screen extent or rotation")
        area = image.crop((x, y, x+WIDTH, y+HEIGHT))
        require(area.convert("RGBA").getchannel("A").getextrema() == (255, 255), "alpha")
        raw = area.convert("RGB").tobytes()
        profile = image.info.get("icc_profile")
        require(profile, "missing ICC profile")
        native = ImageCms.ImageCmsProfile(io.BytesIO(profile))
        description = ImageCms.getProfileDescription(native).strip()
        require(description in ("Display P3 Gamut with sRGB Transfer", "Display P3", "sRGB IEC61966-2.1", "sRGB"),
                "unknown profile")
        if rgb is None:
            return dict(profile=description, icc=sha(profile), pixels=WIDTH*HEIGHT, sampled=sha(raw),
                        iccMismatch=None)
        expected = ImageCms.profileToProfile(Image.frombytes("RGB", (WIDTH, HEIGHT), rgb),
                                             ImageCms.createProfile("sRGB"), native, renderingIntent=1,
                                             outputMode="RGB").tobytes()
    def differences(b):
        return 0 if b == raw else sum(raw[j:j+3] != b[j:j+3] for j in range(0, len(b), 3))
    return dict(profile=description, icc=sha(profile), source=sha(rgb), sampled=sha(raw), pixels=WIDTH*HEIGHT,
                rawMismatch=differences(rgb), iccMismatch=differences(expected),
                peak=max(abs(a-b) for a, b in zip(raw, expected)) if raw != expected else 0)


def check_exit(console, activity):
    # Strip only the shell prompt and kernel timestamp. Require one ordered
    # sequence, including the specific literal command echoed by the console.
    expected = ["WINDOW_GONE", "EDITOR_EXIT=0", "GUEST_PROCESSES_CLEAR",
                "GUEST_STAGE_RC=0", "reboot: Power down"]
    markers = []
    for line in console.splitlines():
        line = re.sub(r"^(?:#\s+)*(?:\[\s*\d+(?:\.\d+)?\]\s*)?", "", line.strip())
        if line == "echo GUEST_STAGE_RC=$?":
            continue
        if re.search(r"WINDOW_GONE|EDITOR_EXIT|GUEST_PROCESSES_CLEAR|GUEST_STAGE_RC|reboot:", line, re.I):
            markers.append(line)
    require(markers == expected, "incomplete or conflicting exit")
    acks = [line.strip() for line in activity.splitlines()
            if re.search(r"exit_ack|receiver_failed|endpoint_cleanup_failed", line, re.I)]
    require(len(acks) == 1 and re.fullmatch(r"I/NotesWindowQA\(\s*[1-9]\d*\): exit_ack", acks[0]),
            "missing or conflicting Android exit")


def check_documents(trace, note, android, second_burst=False):
    """Reconstruct the test keystrokes independently of frame numbers and the UI.

    Android starts with an empty note in the first run and a restored 'n' in
    the second. Only the second presses F5 twice. WindowLinkTest exercises a
    separate desktop script including a cursor move and a deletion.
    """
    if android:
        seed, keys = ("n", "otes") if second_burst else ("", "n")
        saved = seed + keys
        require(note == saved.encode(), "unexpected Android note")
        plan = [("focus", seed)]
        plan += [("type", seed + keys[:i+1]) for i in range(len(keys))]
        plan += [("save", saved), ("type", saved + "b"), ("open", saved), ("zoom", saved)]
        text = saved
        for _ in range(2 if second_burst else 1):
            for index in range(48):
                text += chr(ord("a") + index % 26)
                plan.append(("type", text))
        plan += [("open", saved), ("focus", saved), ("focus", saved)]
        rotation_start = len(plan)
        plan += [("zoom", saved), ("zoom", saved), ("open", saved)]
    else:
        require(note == b"Linux notes", "unexpected desktop note")
        saved = "Linux"
        plan = [("focus", ""), ("type", saved), ("save", saved),
                ("type", saved + "!"), ("open", saved), ("zoom", saved)]
        plan += [("type", saved + "x"*n) for n in range(1, 49)]
        text = saved + "x"*48
        plan += [("focus", text), ("zoom", text), ("right", text), ("left", text),
                 ("type", text[:-1]+"ax"), ("back", text), ("open", saved),
                 ("focus", saved), ("open", saved), ("type", "Linux notes"),
                 ("save", "Linux notes"), ("open", "Linux notes")]
    step, zoom = 0, False
    for frame in trace:
        item = frame["input"]
        if android and item["op"] == "refresh" and rotation_start <= step < len(plan):
            op, text = "refresh", saved  # configuration refreshes vary between devices
        else:
            require(step < len(plan), "extra editor operation")
            op, text = plan[step]
            step += 1
        if op == "zoom":
            zoom = not zoom
        require(item["op"] == op and item["zoom"] is zoom and item["chars"] == len(text)
                and item["document"] == sha(text.encode()), "wrong document state at generation " + str(item["gen"]))
    require(step == len(plan), "incomplete edit sequence")


def captures(folder, trace):
    evidence = json.loads((folder / "screens.json").read_bytes())
    expected = dict(ACTIONS)
    if any(item["label"] == "burst2" for item in evidence):
        expected["burst2"] = "type"
    require(len(evidence) == len(expected) and {r["label"] for r in evidence} == set(expected), "missing screen")
    selected = {}
    tags = {}
    prev = 0
    for item in evidence:
        name = item["label"]
        gen = int(item["row"].split()[2])
        require(prev < gen <= len(trace), "stale screenshot")
        prev = gen
        angle = {"angle90": 90, "angle270": 270}.get(name, 0)
        entry = trace[gen-1]["input"]
        require(integer(item["rotation"], 0) == angle and entry["op"] == expected[name], "wrong screen action")
        selected[gen] = item
        tags[name] = entry
    saved = tags["saved"]["document"]
    require(saved == sha((folder / "oe-qa-notes.txt").read_bytes()) != sha(b"")
            and tags["unsaved"]["document"] != saved and tags["zoom"]["zoom"] != tags["reopened"]["zoom"]
            and all(tags[k]["document"] == saved for k in ("reopened", "reloaded", "foreground", "reconnect", "final")),
            "document did not survive reload")
    bg = json.loads((folder / "background.json").read_bytes())
    require(bg["launcher"] is True and integer(bg["after"]) == tags["reloaded"]["gen"]
            and len({tags[k]["session"] for k in ("reloaded", "foreground", "reconnect")}) == 3,
            "not a resumed and reconnected session")
    check_exit((folder / "console.txt").read_text(encoding="utf8"),
               (folder / "activity.log").read_text(encoding="utf8"))
    return selected


def timing(ns):
    values = sorted(n / 1e6 for n in ns)
    return dict(count=len(values), p50=round(statistics.median(values), 3),
                p95=round(values[math.ceil(.95*len(values))-1], 3), maximum=round(values[-1], 3))


def statistics_for(run, android):
    def latency(begin, end):
        return timing(f[end]["ns"]-f[begin]["ns"] for f in run)
    def interval(values):
        return timing(b-a for a, b in zip(values, values[1:]))
    stats = dict(first=run[0]["input"]["gen"], last=run[-1]["input"]["gen"], frames=len(run),
                 guestCommitIntervals=interval([f["commit"]["ns"] for f in run]),
                 commitToCallback=latency("commit", "callback"), commitToRelease=latency("commit", "release"),
                 guestInputToCapture=latency("input", "readback"),
                 requestToReceive=timing(f["host"]["received"]-f["host"]["sent"] for f in run))
    if android:
        stats.update(receiveToSubmit=timing(f["host"]["submit"]-f["host"]["received"] for f in run),
                     requestToSubmit=timing(f["host"]["submit"]-f["host"]["sent"] for f in run),
                     submitIntervals=interval([f["host"]["submit"] for f in run]))
    return stats


def verify(folder, android):
    decoder = folder / "decoder.log"
    if not android and decoder.exists():
        require(decoder.read_bytes() == b"ready\nexit_ack\n", "invalid decoder lifecycle")
    trace = frames(json.loads(line) for line in (folder / "guest.jsonl").read_bytes().splitlines())
    selected = captures(folder, trace) if android else {}
    check_documents(trace, (folder / "oe-qa-notes.txt").read_bytes(), android,
                    any(item["label"] == "burst2" for item in selected.values()))
    screens = {}
    for gen, rgb in enumerate(receive(folder, trace, android), 1):
        if gen not in selected:
            continue
        item, host = selected[gen], trace[gen-1]["host"]
        name = item["label"]
        data = (folder / (name + ".png")).read_bytes()
        require(host["row"] == item["row"] and host["rotation"] == item["rotation"] and sha(data) == item["sha256"],
                "screenshot provenance")
        screens[name] = dict(gen=gen, rotation=host["rotation"], **screen(data, host, rgb))
    runs, run = [], []
    for f in trace:
        i = f["input"]
        if i["op"] != "type":
            run = []
            continue
        run.append(f)
        if len(run) == 48:
            runs.append(statistics_for(run, android))
            run = []
    require(runs, "missing 48-frame editing sequence")
    require(len({f["input"]["session"] for f in trace}) >= 3, "missing reconnections")
    if android:
        ends = [gen for gen, item in selected.items() if item["label"].startswith("burst")]
        require([r["last"] for r in runs] == ends, "unbound continuous runs")
    def resources(layer, name):
        values = [f[layer][name] for f in trace]
        return dict(first=values[0], minimum=min(values), maximum=max(values), last=values[-1])
    result = dict(mode="android" if android else "linux-decoder", frames=len(trace), commits=len(trace),
                  callbacks=len(trace), releases=len(trace), preMap=trace[0].get("before", 0),
                  sessions=len({f["input"]["session"] for f in trace}),
                  full=sum(f["sent"]["rows"] == HEIGHT for f in trace),
                  payloadBytes=sum(f["sent"]["size"] for f in trace),
                  guestFds=resources("readback", "fds"), continuousMs=runs, transport=True,
                  softwareMatchesCompositor=True, submitted=android, screens=screens)
    if android:
        result.update(pssKiB=resources("host", "pss"), androidFds=resources("host", "fds"),
                      screenMatches=all(s["iccMismatch"] == 0 for s in screens.values()))
    else:
        # Older offline traces retain the guest quit event but no host stdout.
        result["decoderAckRecorded"] = decoder.exists()
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    parser.add_argument("--android", action="store_true")
    args = parser.parse_args()
    try:
        report = verify(args.folder, args.android)
    except (ValueError, OSError, KeyError, IndexError, TypeError, zlib.error) as e:
        print(json.dumps(dict(incomplete=True, reason=str(e))))
        return 2
    print(json.dumps(report, indent=2))
    return int(args.android and not report["screenMatches"])


if __name__ == "__main__":
    raise SystemExit(main())
