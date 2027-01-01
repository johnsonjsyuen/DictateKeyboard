#!/usr/bin/env python3
"""Build a deterministic, hashed 16 kHz mono float32 English fixture manifest from LibriSpeech PCMs."""
import hashlib
import json
import os
import struct
from pathlib import Path

WORK = Path(__file__).resolve().parent
LAB = Path(os.environ.get("COHERE_LAB_DIR", str(WORK.parents[1] / "build" / "cohere-lab")))
OUT_DIR = WORK.parents[1] / "build" / "cohere-gpu-bench" / "fixtures"
MANIFEST_PATH = WORK / "fixtures_manifest.json"
RATE = 16000


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def load_all_clips():
    clips = {}
    for name in ["holdout-clean.jsonl", "holdout-other.jsonl", "screen-clean.jsonl", "screen-other.jsonl"]:
        p = LAB / name
        if not p.exists():
            continue
        for line in p.open():
            r = json.loads(line)
            pcm_path = LAB / r["path"]
            if not pcm_path.exists():
                continue
            dur = r["samples"] / float(RATE)
            words = len(r["ref"].split())
            r["dur_s"] = dur
            r["wps"] = words / max(dur, 0.1)
            r["abs_pcm"] = str(pcm_path)
            r["source_manifest"] = name
            clips[r["id"]] = r
    return clips


def write_f32(path: Path, data: bytes) -> tuple[int, str]:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data)
    return len(data) // 4, sha256_bytes(data)


def write_wav_16k(path: Path, f32_bytes: bytes) -> None:
    """Write 16-bit PCM WAV (matching Android recording decode input)."""
    n = len(f32_bytes) // 4
    floats = struct.unpack(f"<{n}f", f32_bytes)
    pcm16 = bytearray(n * 2)
    for i, x in enumerate(floats):
        v = max(-1.0, min(1.0, x))
        struct.pack_into("<h", pcm16, i * 2, int(round(v * 32767.0)))
    data_size = len(pcm16)
    header = struct.pack(
        "<4sI4s4sIHHIIHH4sI",
        b"RIFF", 36 + data_size, b"WAVE",
        b"fmt ", 16, 1, 1, RATE, RATE * 2, 2, 16,
        b"data", data_size,
    )
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(header + pcm16)


def pick_diverse(cands, count, used_ids, used_speakers):
    """Pick clips close to target with varied speech rates (slow/med/fast) and distinct speakers."""
    pool = [c for c in cands if c["id"] not in used_ids]
    # Prefer unseen speakers first
    fresh = [c for c in pool if c["speaker"] not in used_speakers]
    if len(fresh) >= count:
        pool = fresh
    pool = pool[: max(count * 3, 7)]
    if len(pool) <= count:
        chosen = pool
    else:
        by_wps = sorted(pool, key=lambda c: c["wps"])
        idxs = [0, len(by_wps) // 2, len(by_wps) - 1] if count == 3 else [0, len(by_wps) - 1]
        chosen = []
        seen_spk = set()
        for idx in idxs:
            for off in range(len(by_wps)):
                cand = by_wps[(idx + off) % len(by_wps)]
                if cand["id"] not in {x["id"] for x in chosen} and (cand["speaker"] not in seen_spk or len(by_wps) <= count):
                    chosen.append(cand)
                    seen_spk.add(cand["speaker"])
                    break
    for c in chosen:
        used_ids.add(c["id"])
        used_speakers.add(c["speaker"])
    return chosen


def concat_clips(parts, pause_s_list):
    chunks = []
    refs = []
    for i, c in enumerate(parts):
        chunks.append(Path(c["abs_pcm"]).read_bytes())
        refs.append(c["ref"].strip())
        if i < len(pause_s_list) and pause_s_list[i] > 0:
            n_sil = int(round(pause_s_list[i] * RATE))
            chunks.append(b"\x00" * (n_sil * 4))
    return b"".join(chunks), " ".join(refs)


def main():
    OUT_DIR.mkdir(parents=True, exist_ok=True)
    clips = load_all_clips()
    all_list = sorted(clips.values(), key=lambda c: c["id"])

    used_ids = set()
    used_speakers = set()

    def register_single(entry_id, bucket_s, group, c):
        raw = Path(c["abs_pcm"]).read_bytes()
        f32_path = OUT_DIR / f"{entry_id}.f32"
        samples, digest = write_f32(f32_path, raw)
        return {
            "id": entry_id,
            "group": group,
            "bucket_s": bucket_s,
            "source_ids": [c["id"]],
            "speaker": c["speaker"],
            "split": c["split"],
            "samples": samples,
            "duration_s": round(samples / float(RATE), 3),
            "wps": round(len(c["ref"].split()) / (samples / float(RATE)), 2),
            "ref": c["ref"],
            "sha256": digest,
            "filename": f"{entry_id}.f32",
        }

    def make_28s_joined(entry_id, group):
        # Find two utterances from the same speaker whose sum + 0.35s pause is ~27.8-28.0s
        by_spk = {}
        for c in all_list:
            if c["id"] in used_ids:
                continue
            by_spk.setdefault(c["speaker"], []).append(c)
        best = None
        for spk, lst in sorted(by_spk.items()):
            if spk in used_speakers and len(by_spk) > 20:
                continue
            lst = sorted(lst, key=lambda x: x["dur_s"])
            for i in range(len(lst)):
                for j in range(i + 1, len(lst)):
                    tot = lst[i]["dur_s"] + lst[j]["dur_s"] + 0.35
                    if 27.6 <= tot <= 28.05:
                        err = abs(tot - 27.9)
                        if best is None or err < best[0]:
                            best = (err, lst[i], lst[j])
        assert best is not None, "Could not construct 28s joined clip"
        _, a, b = best
        used_ids.update([a["id"], b["id"]])
        used_speakers.add(a["speaker"])
        raw, ref = concat_clips([a, b], [0.35])
        f32_path = OUT_DIR / f"{entry_id}.f32"
        samples, digest = write_f32(f32_path, raw)
        return {
            "id": entry_id,
            "group": group,
            "bucket_s": 28,
            "source_ids": [a["id"], b["id"]],
            "speaker": a["speaker"],
            "split": a["split"],
            "samples": samples,
            "duration_s": round(samples / float(RATE), 3),
            "wps": round(len(ref.split()) / (samples / float(RATE)), 2),
            "ref": ref,
            "sha256": digest,
            "filename": f"{entry_id}.f32",
            "note": "concatenated same-speaker utterances with 0.35s pause",
        }

    manifest = {"sample_rate": RATE, "sweep": [], "holdout": [], "long": []}

    # Sweep: 3 clips per bucket [2, 5, 10, 15, 20, 25, 28]
    for b in [2, 5, 10, 15, 20, 25]:
        cands = sorted(all_list, key=lambda c: (abs(c["dur_s"] - b), c["id"]))
        chosen = pick_diverse(cands, 3, used_ids, used_speakers)
        for idx, c in enumerate(chosen, 1):
            manifest["sweep"].append(register_single(f"sw_{b:02d}s_{idx}", b, "sweep", c))

    # 28s sweep bucket: 2 real >=27s LibriSpeech clips + 1 same-speaker 27.9s joined clip
    cands28 = [c for c in sorted(all_list, key=lambda c: (-c["dur_s"], c["id"])) if c["dur_s"] >= 27.0 and c["id"] not in used_ids]
    for idx, c in enumerate(cands28[:2], 1):
        used_ids.add(c["id"])
        used_speakers.add(c["speaker"])
        manifest["sweep"].append(register_single(f"sw_28s_{idx}", 28, "sweep", c))
    manifest["sweep"].append(make_28s_joined("sw_28s_3", "sweep"))

    # Holdout: 2 clips per bucket from disjoint speakers
    for b in [2, 5, 10, 15, 20, 25]:
        cands = sorted(all_list, key=lambda c: (abs(c["dur_s"] - b), c["id"]))
        chosen = pick_diverse(cands, 2, used_ids, used_speakers)
        for idx, c in enumerate(chosen, 1):
            manifest["holdout"].append(register_single(f"ho_{b:02d}s_{idx}", b, "holdout", c))
    manifest["holdout"].append(make_28s_joined("ho_28s_1", "holdout"))
    manifest["holdout"].append(make_28s_joined("ho_28s_2", "holdout"))

    # Long 60s recording (natural pauses 0.6s-1.0s between clips -> VAD segments of ~5-18s)
    long60_parts = []
    long60_pauses = []
    target_durs_60 = [6.0, 14.0, 4.0, 18.0, 12.0, 3.0]
    pauses_60 = [0.7, 0.9, 0.6, 0.8, 0.7]
    for td in target_durs_60:
        cand = min((c for c in all_list if c["id"] not in used_ids), key=lambda c: (abs(c["dur_s"] - td), c["id"]))
        used_ids.add(cand["id"])
        long60_parts.append(cand)
    raw60, ref60 = concat_clips(long60_parts, pauses_60)
    s60, h60 = write_f32(OUT_DIR / "long_60s.f32", raw60)
    write_wav_16k(OUT_DIR / "long_60s.wav", raw60)
    manifest["long"].append({
        "id": "long_60s",
        "group": "long",
        "target_s": 60,
        "source_ids": [c["id"] for c in long60_parts],
        "pauses_s": pauses_60,
        "samples": s60,
        "duration_s": round(s60 / float(RATE), 3),
        "ref": ref60,
        "sha256": h60,
        "filename": "long_60s.f32",
        "wav_filename": "long_60s.wav",
    })

    # Long 120s recording (mix of continuous fast stretch + pauses -> tests short & max-length VAD segments)
    long120_parts = []
    target_durs_120 = [5.0, 15.0, 15.0, 3.0, 22.0, 10.0, 16.0, 14.0, 8.0, 7.0]
    pauses_120 = [0.8, 0.12, 0.9, 0.7, 0.8, 0.10, 0.9, 0.6, 0.7]  # 0.10-0.12s micro-pauses stay below 0.25s VAD minSilence!
    for td in target_durs_120:
        cand = min((c for c in all_list if c["id"] not in used_ids), key=lambda c: (abs(c["dur_s"] - td), c["id"]))
        used_ids.add(cand["id"])
        long120_parts.append(cand)
    raw120, ref120 = concat_clips(long120_parts, pauses_120)
    s120, h120 = write_f32(OUT_DIR / "long_120s.f32", raw120)
    write_wav_16k(OUT_DIR / "long_120s.wav", raw120)
    manifest["long"].append({
        "id": "long_120s",
        "group": "long",
        "target_s": 120,
        "source_ids": [c["id"] for c in long120_parts],
        "pauses_s": pauses_120,
        "samples": s120,
        "duration_s": round(s120 / float(RATE), 3),
        "ref": ref120,
        "sha256": h120,
        "filename": "long_120s.f32",
        "wav_filename": "long_120s.wav",
    })

    MANIFEST_PATH.write_text(json.dumps(manifest, indent=2) + "\n")
    print(f"Wrote {MANIFEST_PATH} and {len(manifest['sweep'])} sweep + {len(manifest['holdout'])} holdout + {len(manifest['long'])} long fixtures.")
    for grp in ["sweep", "holdout", "long"]:
        print(f"--- {grp} ---")
        for item in manifest[grp]:
            print(f"  {item['id']:12s} dur={item['duration_s']:6.2f}s  wps={item.get('wps', 0):4.2f}  split={item.get('split','mix'):5s}  src={item['source_ids']}")


if __name__ == "__main__":
    main()
