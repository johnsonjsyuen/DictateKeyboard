#!/usr/bin/env python3
"""Run clean warmed mixed-session switching + 60s/120s segmented dictation trials on OPPO Find N6."""
import argparse
import json
import os
import statistics
import struct
import subprocess
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TOOLS = Path(__file__).resolve().parent
MANIFEST_PATH = TOOLS / "fixtures_manifest.json"
OUT_DIR = ROOT / "build" / "cohere-gpu-bench" / "results"
FIX_DIR = ROOT / "build" / "cohere-gpu-bench" / "fixtures"
DEVICE_DIR = "/data/local/tmp/cohere-gpu-bench"
SERIAL = os.environ.get("ADB_SERIAL", "")
RATE = 16000

from run_phone_experiments import read_device_telemetry, run_bench_session, word_errors


def segment_by_pauses(pcm_bytes: bytes, min_silence_s: float = 0.25, max_seg_s: float = 28.0) -> list[tuple[int, int]]:
    """Mirror Silero VAD pause splitting (minSilence=0.25s, maxSpeech=28s) on constructed pause recordings."""
    n = len(pcm_bytes) // 4
    samples = struct.unpack(f"<{n}f", pcm_bytes)
    win = 512  # 32ms VAD window
    min_sil_wins = int(round(min_silence_s * RATE / win))
    max_samp = int(round(max_seg_s * RATE))

    # Detect non-silent windows
    speech_wins = []
    for i in range(0, n, win):
        chunk = samples[i : i + win]
        energy = max((abs(x) for x in chunk), default=0.0)
        speech_wins.append(energy > 1e-4)

    segs = []
    in_speech = False
    seg_start = 0
    sil_run = 0
    for wi, is_sp in enumerate(speech_wins):
        if is_sp:
            if not in_speech:
                in_speech = True
                seg_start = wi * win
            sil_run = 0
        else:
            if in_speech:
                sil_run += 1
                if sil_run >= min_sil_wins:
                    seg_end = min(n, (wi - sil_run + 1) * win)
                    segs.append((seg_start, seg_end))
                    in_speech = False
                    sil_run = 0
    if in_speech:
        segs.append((seg_start, n))

    # Enforce hard max_seg_s cap just like LocalTranscriptionProvider
    capped = []
    for a, b in segs:
        cur = a
        while cur < b:
            end = min(b, cur + max_samp)
            capped.append((cur, end))
            cur = end
    return capped


def main():
    global SERIAL
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=SERIAL, help="ADB device serial (or set ADB_SERIAL)")
    args = ap.parse_args()
    if not args.serial:
        raise SystemExit("Pass --serial <adb-serial> or set ADB_SERIAL")
    SERIAL = args.serial
    manifest = json.loads(MANIFEST_PATH.read_text())
    OUT_DIR.mkdir(parents=True, exist_ok=True)

    # 1. Prepare exact segments of long_60s and long_120s and push them to phone
    seg_dir = FIX_DIR / "long_segs"
    seg_dir.mkdir(parents=True, exist_ok=True)
    long_segments = {}
    for item in manifest["long"]:
        raw = (FIX_DIR / item["filename"]).read_bytes()
        spans = segment_by_pauses(raw)
        seg_list = []
        for idx, (a, b) in enumerate(spans, 1):
            sid = f"{item['id']}_seg{idx:02d}"
            seg_bytes = raw[a * 4 : b * 4]
            (seg_dir / f"{sid}.f32").write_bytes(seg_bytes)
            seg_list.append({
                "seg_id": sid,
                "start_s": round(a / RATE, 3),
                "end_s": round(b / RATE, 3),
                "duration_s": round((b - a) / RATE, 3),
                "samples": b - a,
                "filename": f"long_segs/{sid}.f32",
            })
        long_segments[item["id"]] = {"meta": item, "segments": seg_list}
        print(f"{item['id']} ({item['duration_s']}s) -> {len(seg_list)} segments: {[s['duration_s'] for s in seg_list]}")

    # Push segments to phone
    subprocess.run(
        f"tar -C '{seg_dir}' -cf - . | gzip -1 | adb -s {SERIAL} shell 'mkdir -p {DEVICE_DIR}/clips/long_segs && gunzip -c | tar -C {DEVICE_DIR}/clips/long_segs -xf -'",
        shell=True,
        check=True,
    )

    ocl_env = {"LD_LIBRARY_PATH": "/system/lib64:/vendor/lib64", "TMPDIR": f"{DEVICE_DIR}/cache_ocl"}
    vk_env = {"GGML_VK_DISABLE_INTEGER_DOT_PRODUCT": "1"}

    # 2. Benchmark segmented 60s and 120s across cpu7, opencl_hybrid, vk_hybrid_nommq (2 passes: forward + reverse!)
    long_rows = []
    warm_clip = manifest["sweep"][1]["filename"]
    warm_long = manifest["sweep"][18]["filename"]

    for pass_idx in (1, 2):
        modes = ["cpu7", "opencl_hybrid", "vk_hybrid_nommq"] if pass_idx == 1 else ["vk_hybrid_nommq", "opencl_hybrid", "cpu7"]
        for mode in modes:
            bin_name = "cohere_opencl_bench" if mode == "opencl_hybrid" else "cohere_gpu_bench"
            native_mode = "vk_hybrid" if mode == "vk_hybrid_nommq" else mode
            env = ocl_env if mode == "opencl_hybrid" else (vk_env if mode == "vk_hybrid_nommq" else {})
            cmds = [
                f"LOAD main {native_mode} 7",
                f"DECODE main WARM_S {DEVICE_DIR}/clips/{warm_clip}",
                f"DECODE main WARM_L {DEVICE_DIR}/clips/{warm_long}",
            ]
            for lid in ("long_60s", "long_120s"):
                for seg in long_segments[lid]["segments"]:
                    cmds.append(f"DECODE main {seg['seg_id']} {DEVICE_DIR}/clips/{seg['filename']}")
            cmds.append("UNLOAD main")

            t0 = read_device_telemetry(SERIAL)
            events, _ = run_bench_session(SERIAL, bin_name, cmds, env_vars=env, timeout=600)
            t1 = read_device_telemetry(SERIAL)

            for lid in ("long_60s", "long_120s"):
                seg_evs = [e for e in events if e.get("event") == "decode" and e.get("clip_id", "").startswith(lid + "_")]
                tot_wall = sum(e["wall_ms"] for e in seg_evs)
                tot_enc = sum(e["enc_ms"] for e in seg_evs)
                tot_dec = sum(e["dec_ms"] for e in seg_evs)
                joined = " ".join(e["text"].strip() for e in seg_evs if e.get("text", "").strip())
                errs, ref_w = word_errors(long_segments[lid]["meta"]["ref"], joined)
                print(
                    f"  [long pass={pass_idx}] {lid:9s} mode={mode:16s} segs={len(seg_evs)} "
                    f"total={tot_wall:7.1f}ms (enc={tot_enc:7.1f} dec={tot_dec:6.1f}) "
                    f"WER={100*errs/max(ref_w,1):.2f}% ({errs}/{ref_w}) temp={t0.get('battery_temp_c')}->{t1.get('battery_temp_c')}C"
                )
                for e in seg_evs:
                    e.update({"phase": "long", "pass_idx": pass_idx, "recording_id": lid, "mode": mode, "temp_before": t0.get("battery_temp_c"), "temp_after": t1.get("battery_temp_c")})
                    long_rows.append(e)
            time.sleep(8)

    (OUT_DIR / "long_segmented.jsonl").write_text("\n".join(json.dumps(r) for r in long_rows) + "\n")

    # 3. Clean warmed mixed-session switching repeat (with 1 excluded warmup clip to avoid cold-cgroup spin stall!)
    print("\n=== CLEAN WARMED MIXED WORKLOAD (10 alternating short/long clips, 2s-28s) ===")
    by_b = {}
    for c in manifest["sweep"]:
        by_b.setdefault(c["bucket_s"], []).append(c)
    session = [
        by_b[2][0], by_b[5][0], by_b[20][0], by_b[2][1], by_b[28][0],
        by_b[5][1], by_b[25][0], by_b[10][0], by_b[28][1], by_b[2][2],
    ]
    mixed_clean_rows = []

    def run_strat(name: str, bin_name: str, env: dict, cmds: list[str]):
        t0 = read_device_telemetry(SERIAL)
        events, _ = run_bench_session(SERIAL, bin_name, cmds, env_vars=env, timeout=400)
        t1 = read_device_telemetry(SERIAL)
        timed_decs = [e for e in events if e.get("event") == "decode" and not e["clip_id"].startswith("WARM_")]
        loads = [e for e in events if e.get("event") == "load"]
        dec_ms = sum(e["wall_ms"] for e in timed_decs)
        load_ms = sum(e["wall_ms"] for e in loads)
        hwm = max((e.get("vm_hwm_kb", 0) for e in events), default=0)
        print(
            f"  [{name:26s}] dec_10clips={dec_ms:7.1f}ms  loads={load_ms:7.1f}ms  total={dec_ms+load_ms:8.1f}ms  "
            f"hwm={hwm//1024:4d}MiB temp={t0.get('battery_temp_c')}->{t1.get('battery_temp_c')}C"
        )
        for e in events:
            e["strategy"] = name
            e["temp_before"] = t0.get("battery_temp_c")
            e["temp_after"] = t1.get("battery_temp_c")
            mixed_clean_rows.append(e)
        time.sleep(6)

    # Always CPU7
    run_strat(
        "always_cpu7",
        "cohere_opencl_bench",
        ocl_env,
        ["LOAD cpu cpu7 7", f"DECODE cpu WARM_0 {DEVICE_DIR}/clips/{warm_clip}"]
        + [f"DECODE cpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}" for c in session]
        + ["UNLOAD cpu"],
    )
    # Always OpenCL hybrid (1 resident context)
    run_strat(
        "always_opencl_hybrid",
        "cohere_opencl_bench",
        ocl_env,
        ["LOAD gpu opencl_hybrid 7", f"DECODE gpu WARM_0 {DEVICE_DIR}/clips/{warm_clip}"]
        + [f"DECODE gpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}" for c in session]
        + ["UNLOAD gpu"],
    )
    # Dual resident (cpu7 for <4s, opencl_hybrid for >=4s)
    cmds_dual = [
        "LOAD cpu cpu7 7",
        f"DECODE cpu WARM_C {DEVICE_DIR}/clips/{warm_clip}",
        "LOAD gpu opencl_hybrid 7",
        f"DECODE gpu WARM_G {DEVICE_DIR}/clips/{warm_clip}",
    ]
    for c in session:
        slot = "gpu" if c["duration_s"] >= 4.0 else "cpu"
        cmds_dual.append(f"DECODE {slot} {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
    cmds_dual += ["UNLOAD gpu", "UNLOAD cpu"]
    run_strat("dual_resident_4s", "cohere_opencl_bench", ocl_env, cmds_dual)

    # Single-slot eviction/reload (4s threshold)
    cmds_rel = []
    cur = None
    for c in session:
        want = "opencl_hybrid" if c["duration_s"] >= 4.0 else "cpu7"
        if cur != want:
            if cur is not None:
                cmds_rel.append("UNLOAD s")
            cmds_rel.append(f"LOAD s {want} 7")
            cmds_rel.append(f"DECODE s WARM_{want} {DEVICE_DIR}/clips/{warm_clip}")
            cur = want
        cmds_rel.append(f"DECODE s {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
    cmds_rel.append("UNLOAD s")
    run_strat("single_slot_reload_4s", "cohere_opencl_bench", ocl_env, cmds_rel)

    (OUT_DIR / "mixed_clean.jsonl").write_text("\n".join(json.dumps(r) for r in mixed_clean_rows) + "\n")


if __name__ == "__main__":
    main()
