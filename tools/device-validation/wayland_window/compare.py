#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Paired application-source and audited window receipts. Never subtract clock epochs."""
import argparse
import json
from pathlib import Path
import re
import statistics
import zlib

if __package__:
    from . import verify as v
else:
    import verify as v


def bind(folder, android, reference=None, keep=()):
    trace = v.frames((json.loads(line) for line in (folder/"guest.jsonl").read_bytes().splitlines()), paired=True)
    receipts = (folder/("submitted.txt" if android else "received.txt")).read_text().splitlines()
    times = (folder/"timings.txt").read_text().splitlines()
    v.require(len(receipts) == len(times) == len(trace) and
              (reference is None or len(reference) == len(trace)), "incomplete receipt set")
    audit = {f"frame-{f['input']['gen']}.z" for f in trace if f["mode"] == "audit"}
    v.require({p.name for p in folder.glob("frame-*.z")} == audit, "wrong persisted set")
    base, epoch, last, seen, previous = None, 0, 0, set(), 0
    audited_pixels = set()
    pending = {11: set(range(140)), 12: set(range(140))}
    for index, (frame, line, sample) in enumerate(zip(trace, receipts, times), 1):
        i, c, s = frame["input"], frame["commit"], frame["sent"]
        direct = frame["mode"] == "direct"
        src = frame["source" if direct else "readback"]
        fields = line.split()
        v.require(len(fields) == (17 if android else 10) and fields[:6] == [
            i["session"], str(i["seq"]), str(index), i["op"], str(s["top"]), str(s["rows"])]
            and fields[7] == s["wire"] and s["wire"] not in seen, "wrong frame binding")
        seen.add(s["wire"])
        v.require(previous <= v.integer(i["start"]) <= i["ns"] <= v.integer(s["rendered"]) <= c["ns"]
                  and src["ns"] <= v.integer(s["ready"]) <= s["ns"]
                  and v.integer(i["cursor"], 0) <= i["chars"] and v.integer(s["first"], 0) <= i["chars"]
                  and 1 <= v.integer(c["damaged"]) <= v.integer(c["copied"]) <= 140, "guest measurements")
        previous = s["ns"]
        sent, received = map(int, fields[8:10])
        marks = list(map(int, sample.split()))
        v.require(len(marks) == (4 if android else 2) and marks[0] == index
                  and last < sent < received <= marks[1], "receiver timeline")
        h = frame["host"] = dict(row=line, sent=sent, received=received, decoded=marks[1])
        last = h["decoded"]
        if android:
            submit, x, y, angle, fds, pss, ticket = map(int, fields[10:])
            v.require(last <= marks[2] < submit and (marks[3] == 0 if direct else marks[3] > 0)
                      and min(x, y) >= 0 and min(fds, pss) > 0 and angle in (0, 90, 180, 270)
                      and (ticket > epoch if i["seq"] == 1 else ticket == epoch), "Android timeline")
            last, epoch = submit + marks[3], ticket
            h.update(submit=submit, x=x, y=y, rotation=angle, fds=fds, pss=pss,
                     uploaded=marks[2], fileNs=marks[3])
        if i["seq"] == 1:
            base = None
            v.require(c["damaged"] == 140, "incomplete reconnection")
        if direct:
            tiles = src["tiles"]
            v.require(len(tiles) == c["damaged"], "inconsistent damage")
            for dirty in pending.values():
                dirty.update(tiles)
            v.require(len(pending[c["buffer"]]) == c["copied"], "missing buffer repair")
            pending[c["buffer"]].clear()
            if reference is None:
                v.require(fields[6] == "-", "unexpected full-frame work")
            else:
                other = reference[index-1]
                v.require(fields[6] == other["readback"]["rgb"] and all(
                    i[k] == other["input"][k] for k in ("gen", "op", "seq", "chars", "document", "zoom", "cursor")),
                    "reassembled application image differs")
        else:
            # Audit receipts record only the count of changed tiles.
            pending = {11: set(range(140)), 12: set(range(140))}
            pending[c["buffer"]].clear()
            v.require(frame["callback"]["ns"] <= v.integer(src["captureStart"])
                      <= v.integer(src["captured"]) <= src["ns"], "readback clock")
            path = folder/f"frame-{index}.z"
            v.require(path.stat().st_size == s["size"], "audit payload size")
            data = path.read_bytes()
            v.require(len(data) == s["size"] and v.sha(data) == s["wire"], "damaged audit file")
            base = v.decode(base, s["top"], s["rows"], data)
            v.require(v.sha(base) == fields[6] == src["rgb"] and fields[6] not in audited_pixels, "audit pixels")
            audited_pixels.add(fields[6])
            if index in keep:
                frame["rgb"] = base
    return trace


def run_stats(run, android):
    v.require(len(run) == 48 and len({f["input"]["session"] for f in run}) == 1
              and all(f["input"]["op"] == "type" for f in run), "incomplete burst")
    mode = run[0]["mode"]

    def ms(fn):
        return v.timing(fn(f) for f in run)

    def guest(f):
        return f["sent"]["ready"] - f["input"]["start"]

    def exchange(f):
        return f["host"]["received"] - f["host"]["sent"]

    result = dict(mode=mode, first=run[0]["input"]["gen"], last=run[-1]["input"]["gen"],
                  bytes=sum(f["sent"]["size"] for f in run),
                  damagedTiles=sum(f["commit"]["damaged"] for f in run),
                  copiedTiles=sum(f["commit"]["copied"] for f in run),
                  render=ms(lambda f: f["sent"]["rendered"] - f["input"]["start"]),
                  shmCommit=ms(lambda f: f["commit"]["ns"] - f["sent"]["rendered"]),
                  callbackWait=ms(lambda f: f["callback"]["ns"] - f["commit"]["ns"]),
                  commitToWireReady=ms(lambda f: f["sent"]["ready"] - f["commit"]["ns"]),
                  guestWriteAndLog=ms(lambda f: f["sent"]["ns"] - f["sent"]["ready"]),
                  commitToRelease=ms(lambda f: f["release"]["ns"] - f["commit"]["ns"]),
                  requestToReceived=ms(exchange), exchangeResidual=ms(lambda f: exchange(f) - guest(f)),
                  decode=ms(lambda f: f["host"]["decoded"] - f["host"]["received"]),
                  requestToDecoded=ms(lambda f: f["host"]["decoded"] - f["host"]["sent"]))
    if mode == "audit":
        result["grim"] = ms(lambda f: f["readback"]["captured"] - f["readback"]["captureStart"])
    if android:
        result.update(upload=ms(lambda f: f["host"]["uploaded"] - f["host"]["decoded"]),
                      uiCommit=ms(lambda f: f["host"]["submit"] - f["host"]["uploaded"]),
                      decodeToSubmit=ms(lambda f: f["host"]["submit"] - f["host"]["decoded"]),
                      requestToSubmit=ms(lambda f: f["host"]["submit"] - f["host"]["sent"]),
                      afterSubmitFile=ms(lambda f: f["host"]["fileNs"]),
                      submitIntervals=v.timing(b["host"]["submit"] - a["host"]["submit"]
                                               for a, b in zip(run, run[1:])),
                      pssKiB=resource(run, "pss"), fds=resource(run, "fds"))
    return result


def resource(trace, key):
    values = [(f["host"] if key != "guest" else f.get("source", f.get("readback")))["fds" if key == "guest" else key]
              for f in trace]
    return dict(first=values[0], minimum=min(values), maximum=max(values), last=values[-1],
                last12Median=statistics.median(values[-12:]))


def summary(trace, runs, android=False):
    return dict(generations=len(trace), callbacks=sum("callback" in f for f in trace),
                releases=sum("release" in f for f in trace), connections=sum(f["input"]["seq"] == 1 for f in trace),
                audited=sum("readback" in f for f in trace), applicationSource=sum("source" in f for f in trace),
                guestFds=resource(trace, "guest"), continuousMs=[run_stats(run, android) for run in runs])


def desktop(audit, direct, check):
    baseline = bind(audit, False)
    data = {}
    for name, folder, trace in (("audit", audit, baseline), ("direct", direct, bind(direct, False)),
                                ("check", check, bind(check, False, baseline))):
        v.require((folder/"decoder.log").read_bytes() == b"ready\nexit_ack\n", "decoder exit")
        v.require(all(f["mode"] == ("audit" if name == "audit" else "direct") for f in trace), "mixed mode")
        v.check_documents(trace, (folder/"oe-qa-notes.txt").read_bytes(), False)
        v.require(len(trace) == 66 and [f["input"]["gen"] for f in trace if f["input"]["seq"] == 1]
                  == [1, 55, 62], "desktop sessions")
        data[name] = summary(trace, [] if name == "check" else [trace[6:54]])
    return dict(platform="Linux JVM", submitted=False, comparedFrames=len(baseline), **data)


def android_plan(trace):
    seed = "n"
    expected = [("focus", ""), ("type", seed), ("save", seed), ("type", "nb"), ("open", seed), ("zoom", seed)]
    runs = []
    for mode in ("audit", "direct"):
        if mode == "direct":
            expected.append(("focus", seed))
        for _ in range(2):
            runs.append(trace[len(expected):len(expected)+48])
            text = seed
            for index in range(48):
                text += chr(ord("a")+index % 26)
                expected.append(("type", text))
            expected.append(("open", seed))
    saved = seed + "中文"
    pasted = saved + "中文"
    long_note = pasted + "".join("\n"+str(n) for n in range(1, 13))
    expected.extend([("type", saved), ("save", saved), ("type", saved+"b"), ("open", saved),
                     ("copy", saved), ("paste", pasted), ("point", pasted), ("end", pasted),
                     ("type", long_note), ("wheel-up", long_note), ("wheel-down", long_note),
                     ("open", saved), ("focus", saved), ("focus", saved)])
    rotate = len(expected)
    expected.extend([("zoom", saved), ("zoom", saved), ("open", saved)])
    index, zoom, first = 0, False, 0
    for frame in trace:
        i = frame["input"]
        mode = "audit" if index < 104 else "direct"
        if index >= rotate and i["op"] == "refresh":
            op, text = "refresh", saved
        else:
            v.require(index < len(expected), "extra event")
            op, text = expected[index]
            index += 1
        if op == "zoom":
            zoom = not zoom
        v.require(frame["mode"] == mode and i["op"] == op and i["zoom"] is zoom and i["chars"] == len(text)
                  and i["document"] == v.sha(text.encode()) and i["cursor"] == (0 if op == "point" else len(text))
                  and (i["seq"] == 1) == (op == "focus"), f"input at {i['gen']}")
        offset = frame["sent"]["first"]
        if op.startswith("wheel-"):
            v.require(offset == first + (-3 if op == "wheel-up" else 3), "scroll did not move")
        first = offset
    v.require(index == len(expected), "missing action")
    return runs


def replay_frames(folder, trace):
    """First verify the offline renderer against every actual compositor capture."""
    samples = json.loads((folder/"cairo.json").read_bytes())["frames"]
    v.require(len(samples) == len(trace), "incomplete replay")
    for sample, frame in zip(samples, trace):
        i = frame["input"]
        v.require(v.integer(sample["gen"]) == i["gen"] and sample["doc"] == i["document"]
                  and v.integer(sample["cursor"], 0) == i["cursor"]
                  and v.integer(sample["first"], 0) == frame["sent"]["first"]
                  and re.fullmatch("[a-f0-9]{64}", sample["rgb"]), "wrong offline input")
        if "readback" in frame:
            v.require(sample["rgb"] == frame["readback"]["rgb"], "different audit renderer")
    return samples


def android(folder, replay=None):
    manifest = json.loads((folder/"screens.json").read_bytes())
    v.require(len(manifest) == 16, "screenshot count")
    keep = {int(item["row"].split()[2]) for item in manifest}
    trace = bind(folder, True, keep=keep)
    runs = android_plan(trace)
    note = (folder/"oe-qa-notes.txt").read_bytes()
    v.require(note == "n中文".encode(), "saved note")
    activity = (folder/"activity.log").read_text(encoding="utf8")
    v.check_exit((folder/"console.txt").read_text(encoding="utf8"), activity)
    # The bounded Android log buffer can roll over during rotation. Use the
    # snapshot taken immediately after the synthetic input, bound to its save.
    composition = (folder/"composition.log").read_text(encoding="utf8")
    v.require(composition.count("synthetic_composition=true") == 1
              and "synthetic_composition=false" not in composition + activity
              and "submitted " + trace[204]["host"]["row"] in composition, "composition")
    bg = json.loads((folder/"background.json").read_bytes())
    v.require(bg["launcher"] is True and bg["after"] == 215 and trace[215]["input"]["op"] == "focus", "background")
    samples = replay_frames(replay, trace) if replay is not None else None
    screens = {}
    last = 0
    for item in manifest:
        name, gen = item["label"], int(item["row"].split()[2])
        v.require(re.fullmatch("[a-z0-9]+", name) and name not in screens and last < gen <= len(trace),
                  "invalid screenshot")
        last = gen
        f = trace[gen-1]
        h = f["host"]
        image = (folder/(name+".png")).read_bytes()
        v.require(item["row"] == h["row"] and item["rotation"] == h["rotation"]
                  and v.sha(image) == item["sha256"], "screenshot binding")
        screens[name] = dict(gen=gen, mode=f["mode"], op=f["input"]["op"], rotation=h["rotation"])
        rgb = f.get("rgb")
        if samples is not None:
            path = replay/(name+".rgbz")
            v.require(path.stat().st_size <= v.PITCH*v.HEIGHT+4096, "unbounded replay")
            rgb = v.decode(None, 0, v.HEIGHT, path.read_bytes())
            v.require(v.sha(rgb) == samples[gen-1]["rgb"], "wrong replay image")
        screens[name].update(v.screen(image, h, rgb))
    expected = dict(initial=1, saved=3, reopened=5, audit1=54, audit2=103, direct=105,
                    direct1=153, direct2=202, chinese=205, recovered=207, wheel=214,
                    foreground=216, reconnect=217)
    v.require(set(screens) == set(expected) | {"angle90", "angle270", "final"}
              and len({s["sampled"] for s in screens.values()}) == len(screens)
              and all(screens[k]["gen"] == n and screens[k]["rotation"] == 0 for k, n in expected.items()),
              "missing checkpoint")
    v.require(217 < screens["angle90"]["gen"] < screens["angle270"]["gen"] < screens["final"]["gen"]
              == len(trace), "order of rotation checkpoints")
    for name, angle in (("angle90", 90), ("angle270", 270), ("final", 0)):
        v.require(screens[name]["rotation"] == angle and screens[name]["op"] == ("open" if not angle else "zoom"),
                  "wrong rotation")
    def matches(mode):
        return all(item["iccMismatch"] == 0 for item in screens.values() if item["mode"] == mode)
    return dict(platform="Android", submitted=True, physicalLatencyMeasured=False, screens=screens,
                auditICC=matches("audit"), sampledDirectICC=matches("direct") if samples is not None else None,
                directCompositorReadback=False, pssKiB=resource(trace, "pss"), fds=resource(trace, "fds"),
                **summary(trace, runs, True))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--desktop", type=Path, nargs=3, metavar=("AUDIT", "DIRECT", "CHECK"))
    group.add_argument("--android", type=Path)
    parser.add_argument("--replay", type=Path, help="independent Cairo reconstruction for Android screenshots")
    args = parser.parse_args()
    if args.replay and not args.android:
        parser.error("--replay requires --android")
    try:
        report = desktop(*args.desktop) if args.desktop else android(args.android, args.replay)
    except (KeyError, TypeError, ValueError, OSError, IndexError, zlib.error) as exc:
        print(json.dumps(dict(incomplete=True, reason=str(exc))))
        raise SystemExit(2)
    print(json.dumps(report, indent=2))
    raise SystemExit(int(not report.get("auditICC", True) or report.get("sampledDirectICC") is False))
