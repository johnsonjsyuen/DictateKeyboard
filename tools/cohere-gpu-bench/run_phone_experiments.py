#!/usr/bin/env python3
"""Reproducible OPPO Find N6 on-device benchmark orchestrator for Cohere Transcribe 2."""
import argparse
import csv
import json
import os
import re
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
TOOLS = Path(__file__).resolve().parent
MANIFEST_PATH = TOOLS / "fixtures_manifest.json"
OUT_ROOT = ROOT / "build" / "cohere-gpu-bench" / "results"
DEVICE_DIR = "/data/local/tmp/cohere-gpu-bench"
MODEL_ON_PHONE = f"{DEVICE_DIR}/model.gguf"

# Map benchmark mode label -> (binary_name, native_mode, extra_env)
MODE_SPECS = {
    "cpu7": ("cohere_gpu_bench", "cpu7", {}),
    "vk_hybrid_default": ("cohere_gpu_bench", "vk_hybrid", {}),
    "vk_hybrid_nommq": ("cohere_gpu_bench", "vk_hybrid", {"GGML_VK_DISABLE_INTEGER_DOT_PRODUCT": "1"}),
    "vk_full_nommq": ("cohere_gpu_bench", "vk_full", {"GGML_VK_DISABLE_INTEGER_DOT_PRODUCT": "1"}),
    "opencl_hybrid": ("cohere_opencl_bench", "opencl_hybrid", {"LD_LIBRARY_PATH": "/system/lib64:/vendor/lib64"}),
}


def adb_cmd(serial: str, *args: str, input_text: str | None = None, timeout: int = 600) -> str:
    cmd = ["adb", "-s", serial, *args]
    res = subprocess.run(cmd, input=input_text, capture_output=True, text=True, timeout=timeout)
    if res.returncode != 0:
        raise RuntimeError(f"adb failed ({res.returncode}): {' '.join(cmd)}\nSTDERR:\n{res.stderr}\nSTDOUT:\n{res.stdout[:500]}")
    return res.stdout


def read_device_telemetry(serial: str) -> dict:
    out = adb_cmd(
        serial,
        "shell",
        "dumpsys battery | grep -E 'powered|level|temperature|status|charge counter|current'; echo '---'; "
        "dumpsys thermalservice | grep -E 'Thermal Status|mName=(battery|CPU0|CPU4|GPU0|GPU6|ibat|skin|xo-therm)' | head -n 20; echo '---'; "
        "cat /sys/class/kgsl/kgsl-3d0/gpuclk /sys/class/kgsl/kgsl-3d0/gpubusy 2>/dev/null || true",
        timeout=20,
    )
    info = {"ts_utc": datetime.now(timezone.utc).isoformat()}
    for line in out.splitlines():
        line = line.strip()
        if line.startswith("level:"):
            info["battery_pct"] = int(line.split(":")[1].strip())
        elif line.startswith("temperature:"):
            info["battery_temp_c"] = int(line.split(":")[1].strip()) / 10.0
        elif "Charge counter:" in line:
            try:
                info["charge_counter_uah"] = int(line.split(":")[1].strip())
            except ValueError:
                pass
        elif "AC powered:" in line:
            info["ac_powered"] = line.split(":")[1].strip() == "true"
        elif "USB powered:" in line:
            info["usb_powered"] = line.split(":")[1].strip() == "true"
        elif line.startswith("Thermal Status:"):
            info["thermal_status"] = int(line.split(":")[1].strip())
        elif "mName=" in line and "mValue=" in line:
            m_val = re.search(r"mValue=([-0-9.]+)", line)
            m_name = re.search(r"mName=([^,}]+)", line)
            if m_val and m_name:
                info[f"temp_{m_name.group(1)}"] = float(m_val.group(1))
    return info


def run_bench_session(
    serial: str,
    binary_name: str,
    commands: list[str],
    env_vars: dict[str, str] | None = None,
    timeout: int = 900,
) -> tuple[list[dict], str]:
    env_parts = []
    if env_vars:
        for k, v in env_vars.items():
            env_parts.append(f"{k}={v}")
    env_prefix = " ".join(env_parts)
    shell_cmd = f"{env_prefix} {DEVICE_DIR}/bin/{binary_name} {MODEL_ON_PHONE}".strip()
    script = "\n".join(commands + ["QUIT"]) + "\n"
    res = subprocess.run(
        ["adb", "-s", serial, "shell", shell_cmd],
        input=script,
        capture_output=True,
        text=True,
        timeout=timeout,
    )
    events = []
    for line in res.stdout.splitlines():
        line = line.strip()
        if line.startswith("{") and line.endswith("}"):
            try:
                events.append(json.loads(line))
            except json.JSONDecodeError:
                pass
    if res.returncode != 0 and not events:
        raise RuntimeError(f"Benchmark binary exited {res.returncode}\nSTDERR:\n{res.stderr}\nSTDOUT:\n{res.stdout[:500]}")
    return events, res.stderr


def load_manifest() -> dict:
    return json.loads(MANIFEST_PATH.read_text())


def normalize_words(text: str) -> list[str]:
    text = text.lower()
    text = re.sub(r"[^a-z0-9'\s]+", " ", text)
    return [w for w in text.split() if w]


def word_errors(ref: str, hyp: str) -> tuple[int, int]:
    r = normalize_words(ref)
    h = normalize_words(hyp)
    n, m = len(r), len(h)
    dp = list(range(m + 1))
    for i in range(1, n + 1):
        prev = dp[0]
        dp[0] = i
        for j in range(1, m + 1):
            cur = dp[j]
            cost = 0 if r[i - 1] == h[j - 1] else 1
            dp[j] = min(dp[j] + 1, dp[j - 1] + 1, prev + cost)
            prev = cur
    return dp[m], n


def phase_startup(serial: str, manifest: dict, out_dir: Path) -> None:
    print("\n=== PHASE: STARTUP & SHADER/KERNEL COMPILATION SEPARATION ===")
    c10 = manifest["sweep"][6]   # ~10s
    c02 = manifest["sweep"][0]   # ~2s
    c20 = manifest["sweep"][12]  # ~20s
    c28 = manifest["sweep"][18]  # ~27.5s

    seq = [
        ("r1_10s_first", c10),
        ("r2_10s_same", c10),
        ("r3_10s_same", c10),
        ("r4_02s_newshape", c02),
        ("r5_02s_same", c02),
        ("r6_20s_newshape", c20),
        ("r7_20s_same", c20),
        ("r8_28s_newshape", c28),
        ("r9_28s_same", c28),
    ]
    rows = []

    def run_one(tag: str, mode_key: str, cache_dir: str, clear_cache: bool):
        bin_name, native_mode, base_env = MODE_SPECS[mode_key]
        if clear_cache:
            adb_cmd(serial, "shell", f"rm -rf {cache_dir} && mkdir -p {cache_dir}")
        else:
            adb_cmd(serial, "shell", f"mkdir -p {cache_dir}")
        env = dict(base_env)
        env["XDG_CACHE_HOME"] = cache_dir
        env["TMPDIR"] = cache_dir
        cmds = [f"LOAD main {native_mode} 7"] + [
            f"DECODE main {lbl} {DEVICE_DIR}/clips/{clip['filename']}" for lbl, clip in seq
        ] + ["UNLOAD main"]
        t0 = read_device_telemetry(serial)
        events, _ = run_bench_session(serial, bin_name, cmds, env_vars=env, timeout=450)
        t1 = read_device_telemetry(serial)
        print(f"\n  --- startup: {tag} ({mode_key}) ---")
        for ev in events:
            ev["startup_case"] = tag
            ev["mode"] = mode_key
            ev["thermal_before"] = t0
            ev["thermal_after"] = t1
            rows.append(ev)
            if ev.get("event") == "load":
                print(
                    f"    LOAD wall={ev['wall_ms']:7.1f}ms (be={ev['backend_init_ms']:.1f}, wt={ev['weights_load_ms']:.1f}) "
                    f"vk_comp={ev['vk_compile_count']}/{ev['vk_compile_ms']:.1f}ms rss={ev['vm_rss_kb']//1024}MiB"
                )
            elif ev.get("event") == "decode":
                print(
                    f"    {ev['clip_id']:17s} wall={ev['wall_ms']:7.1f}ms enc={ev['enc_ms']:7.1f} dec={ev['dec_ms']:5.1f} "
                    f"vk_comp={ev['vk_compile_count']:2d}/{ev['vk_compile_ms']:6.1f}ms wait={ev['vk_wait_count']}/{ev['vk_wait_ms']:.1f}ms "
                    f"names={ev['vk_compiled_names'][:70]}"
                )
        time.sleep(6)

    # CPU7 baseline fresh process
    run_one("cpu7_fresh_proc", "cpu7", f"{DEVICE_DIR}/cache_cpu", clear_cache=False)
    # Vulkan hybrid (non-MMQ): cold cache -> warm cache fresh proc
    run_one("vk_hybrid_nommq_cold_cache", "vk_hybrid_nommq", f"{DEVICE_DIR}/cache_vk_nommq", clear_cache=True)
    run_one("vk_hybrid_nommq_warm_cache", "vk_hybrid_nommq", f"{DEVICE_DIR}/cache_vk_nommq", clear_cache=False)
    # Vulkan full (non-MMQ): cold cache -> warm cache fresh proc
    run_one("vk_full_nommq_cold_cache", "vk_full_nommq", f"{DEVICE_DIR}/cache_vk_full", clear_cache=True)
    run_one("vk_full_nommq_warm_cache", "vk_full_nommq", f"{DEVICE_DIR}/cache_vk_full", clear_cache=False)
    # OpenCL hybrid: cold cache -> warm cache fresh proc
    run_one("opencl_hybrid_cold_cache", "opencl_hybrid", f"{DEVICE_DIR}/cache_ocl", clear_cache=True)
    run_one("opencl_hybrid_warm_cache", "opencl_hybrid", f"{DEVICE_DIR}/cache_ocl", clear_cache=False)

    (out_dir / "startup.jsonl").write_text("\n".join(json.dumps(r) for r in rows) + "\n")


def phase_sweep(serial: str, manifest: dict, out_dir: Path, modes: list[str], passes: int = 2, tag: str = "sweep", subset_one_per_bucket: bool = False) -> None:
    clips = manifest["sweep"]
    if subset_one_per_bucket:
        seen = set()
        clips = [c for c in clips if not (c["bucket_s"] in seen or seen.add(c["bucket_s"]))]
    print(f"\n=== PHASE: {tag.upper()} ({len(clips)} clips x {modes} x {passes} passes) ===")

    # Warm one clip per duration bucket before timed measurements
    buckets_seen = set()
    warmups = []
    for c in clips:
        if c["bucket_s"] not in buckets_seen:
            buckets_seen.add(c["bucket_s"])
            warmups.append(c)

    ref_by_id = {c["id"]: c for c in clips}
    rows = []

    for pass_idx in range(1, passes + 1):
        reverse = (pass_idx % 2 == 0)
        mode_order = list(reversed(modes)) if reverse else list(modes)
        clip_order = list(reversed(clips)) if reverse else list(clips)
        print(f"\n--- Pass {pass_idx}/{passes} (reverse={reverse}) order={mode_order} ---")

        for mode_key in mode_order:
            bin_name, native_mode, base_env = MODE_SPECS[mode_key]
            env = dict(base_env)
            # Keep OpenCL warm cache in a consistent persistent dir
            if mode_key == "opencl_hybrid":
                env["TMPDIR"] = f"{DEVICE_DIR}/cache_ocl"
            t_before = read_device_telemetry(serial)
            cmds = [f"LOAD main {native_mode} 7"]
            for w in warmups:
                cmds.append(f"DECODE main WARM_{w['id']} {DEVICE_DIR}/clips/{w['filename']}")
            for c in clip_order:
                cmds.append(f"DECODE main {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
            cmds.append("UNLOAD main")
            events, _ = run_bench_session(serial, bin_name, cmds, env_vars=env, timeout=900)
            t_after = read_device_telemetry(serial)

            load_ev = next((e for e in events if e.get("event") == "load"), {})
            dec_evs = [e for e in events if e.get("event") == "decode" and not e.get("clip_id", "").startswith("WARM_")]
            warm_evs = [e for e in events if e.get("event") == "decode" and e.get("clip_id", "").startswith("WARM_")]

            for ev in warm_evs + dec_evs:
                is_warm = ev["clip_id"].startswith("WARM_")
                cid = ev["clip_id"][5:] if is_warm else ev["clip_id"]
                meta = ref_by_id[cid]
                errs, ref_w = word_errors(meta["ref"], ev.get("text", ""))
                row = {
                    "phase": tag,
                    "pass_idx": pass_idx,
                    "reverse": reverse,
                    "is_warmup": is_warm,
                    "mode": mode_key,
                    "clip_id": cid,
                    "bucket_s": meta["bucket_s"],
                    "audio_s": meta["duration_s"],
                    "wps": meta["wps"],
                    "split": meta["split"],
                    "ok": ev.get("ok", False),
                    "wall_ms": ev.get("wall_ms", 0.0),
                    "mel_ms": ev.get("mel_ms", 0.0),
                    "enc_ms": ev.get("enc_ms", 0.0),
                    "enc_alloc_ms": ev.get("enc_alloc_ms", 0.0),
                    "enc_run_ms": ev.get("enc_run_ms", 0.0),
                    "enc_sync_ms": ev.get("enc_sync_ms", 0.0),
                    "enc_readback_ms": ev.get("enc_readback_ms", 0.0),
                    "dec_ms": ev.get("dec_ms", 0.0),
                    "dec_cross_ms": ev.get("dec_cross_ms", 0.0),
                    "dec_sync_ms": ev.get("dec_sync_ms", 0.0),
                    "step_count": ev.get("step_count", 0),
                    "step_run_ms": ev.get("step_run_ms", 0.0),
                    "n_tokens": ev.get("n_tokens", 0),
                    "t_enc": ev.get("t_enc", 0),
                    "enc_gpu_matmuls": ev.get("enc_gpu_matmuls", 0),
                    "enc_total_matmuls": ev.get("enc_total_matmuls", 0),
                    "enc_splits": ev.get("enc_splits", 0),
                    "enc_cpu_ops": ev.get("enc_cpu_ops", ""),
                    "dec_pool_attached": ev.get("dec_pool_attached", 0),
                    "dec_pool_threads": ev.get("dec_pool_threads", 0),
                    "vk_compile_count": ev.get("vk_compile_count", 0),
                    "vk_compile_ms": ev.get("vk_compile_ms", 0.0),
                    "vk_wait_count": ev.get("vk_wait_count", 0),
                    "vk_wait_ms": ev.get("vk_wait_ms", 0.0),
                    "vm_rss_kb": ev.get("vm_rss_kb", 0),
                    "vm_hwm_kb": ev.get("vm_hwm_kb", 0),
                    "load_wall_ms": load_ev.get("wall_ms", 0.0),
                    "bat_before": t_before.get("battery_pct"),
                    "bat_after": t_after.get("battery_pct"),
                    "charge_uah_before": t_before.get("charge_counter_uah"),
                    "charge_uah_after": t_after.get("charge_counter_uah"),
                    "temp_bat_before": t_before.get("battery_temp_c"),
                    "temp_bat_after": t_after.get("battery_temp_c"),
                    "temp_cpu4_before": t_before.get("temp_CPU4"),
                    "temp_cpu4_after": t_after.get("temp_CPU4"),
                    "temp_gpu0_before": t_before.get("temp_GPU0"),
                    "temp_gpu0_after": t_after.get("temp_GPU0"),
                    "thermal_status_before": t_before.get("thermal_status"),
                    "thermal_status_after": t_after.get("thermal_status"),
                    "word_errors": errs,
                    "ref_words": ref_w,
                    "text": ev.get("text", ""),
                }
                rows.append(row)

            by_b = {}
            for r in rows:
                if r["pass_idx"] == pass_idx and r["mode"] == mode_key and not r["is_warmup"]:
                    by_b.setdefault(r["bucket_s"], []).append(r["wall_ms"])
            summary = " ".join(f"{b}s:{sum(v)/len(v):.0f}" for b, v in sorted(by_b.items()))
            print(
                f"  pass={pass_idx} mode={mode_key:17s} temp_bat={t_before.get('battery_temp_c')}->{t_after.get('battery_temp_c')}C "
                f"load={load_ev.get('wall_ms',0):.0f}ms | mean_ms: {summary}"
            )
            time.sleep(10)

    (out_dir / f"{tag}.jsonl").write_text("\n".join(json.dumps(r) for r in rows) + "\n")
    if rows:
        fieldnames = list(rows[0].keys())
        with (out_dir / f"{tag}.csv").open("w", newline="") as f:
            w = csv.DictWriter(f, fieldnames=fieldnames)
            w.writeheader()
            w.writerows(rows)


def phase_mixed(serial: str, manifest: dict, out_dir: Path, threshold_s: float = 5.0) -> None:
    print(f"\n=== PHASE: MIXED WORKLOAD & SWITCHING (threshold={threshold_s}s) ===")
    by_b = {}
    for c in manifest["sweep"]:
        by_b.setdefault(c["bucket_s"], []).append(c)
    session = [
        by_b[2][0], by_b[5][0], by_b[20][0], by_b[2][1], by_b[28][0],
        by_b[5][1], by_b[25][0], by_b[10][0], by_b[28][1], by_b[2][2],
    ]
    rows = []

    def record_strategy(name: str, bin_name: str, env_vars: dict[str, str], cmds: list[str]):
        t0 = read_device_telemetry(serial)
        events, _ = run_bench_session(serial, bin_name, cmds, env_vars=env_vars, timeout=600)
        t1 = read_device_telemetry(serial)
        total_wall = sum(e.get("wall_ms", 0.0) for e in events if e.get("event") in ("load", "decode", "unload"))
        dec_wall = sum(e.get("wall_ms", 0.0) for e in events if e.get("event") == "decode")
        load_wall = sum(e.get("wall_ms", 0.0) for e in events if e.get("event") == "load")
        peak_hwm = max((e.get("vm_hwm_kb", 0) for e in events), default=0)
        print(
            f"  [{name:28s}] total={total_wall:8.1f}ms (load={load_wall:7.1f}ms, dec={dec_wall:7.1f}ms) "
            f"peak_hwm={peak_hwm//1024:4d}MiB temp={t0.get('battery_temp_c')}->{t1.get('battery_temp_c')}C"
        )
        for ev in events:
            ev["strategy"] = name
            ev["thermal_before"] = t0
            ev["thermal_after"] = t1
            rows.append(ev)
        time.sleep(8)

    ocl_env = {"LD_LIBRARY_PATH": "/system/lib64:/vendor/lib64", "TMPDIR": f"{DEVICE_DIR}/cache_ocl"}
    vk_env = {"GGML_VK_DISABLE_INTEGER_DOT_PRODUCT": "1"}

    # A: Always CPU7 (in opencl binary so same binary can also switch to opencl_hybrid!)
    record_strategy(
        "always_cpu7",
        "cohere_opencl_bench",
        ocl_env,
        ["LOAD cpu cpu7 7"] + [f"DECODE cpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}" for c in session] + ["UNLOAD cpu"],
    )
    # B: Always opencl_hybrid (1 context resident!)
    record_strategy(
        "always_opencl_hybrid",
        "cohere_opencl_bench",
        ocl_env,
        ["LOAD gpu opencl_hybrid 7"] + [f"DECODE gpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}" for c in session] + ["UNLOAD gpu"],
    )
    # C: Single-slot reload (cpu7 <-> opencl_hybrid)
    cmds_c = []
    cur = None
    for c in session:
        want = "opencl_hybrid" if c["duration_s"] >= threshold_s else "cpu7"
        if cur != want:
            if cur is not None:
                cmds_c.append("UNLOAD single")
            cmds_c.append(f"LOAD single {want} 7")
            cur = want
        cmds_c.append(f"DECODE single {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
    cmds_c.append("UNLOAD single")
    record_strategy(f"ocl_single_slot_reload_{int(threshold_s)}s", "cohere_opencl_bench", ocl_env, cmds_c)

    # D: Dual-slot resident (cpu7 + opencl_hybrid)
    cmds_d = ["LOAD cpu cpu7 7"]
    gpu_loaded = False
    for c in session:
        if c["duration_s"] >= threshold_s:
            if not gpu_loaded:
                cmds_d.append("LOAD gpu opencl_hybrid 7")
                gpu_loaded = True
            cmds_d.append(f"DECODE gpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
        else:
            cmds_d.append(f"DECODE cpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
    cmds_d += ["UNLOAD gpu", "UNLOAD cpu"]
    record_strategy(f"ocl_dual_slot_resident_{int(threshold_s)}s", "cohere_opencl_bench", ocl_env, cmds_d)

    # E: Always vk_hybrid_nommq (1 context)
    record_strategy(
        "always_vk_hybrid_nommq",
        "cohere_gpu_bench",
        vk_env,
        ["LOAD gpu vk_hybrid 7"] + [f"DECODE gpu {c['id']} {DEVICE_DIR}/clips/{c['filename']}" for c in session] + ["UNLOAD gpu"],
    )

    (out_dir / "mixed.jsonl").write_text("\n".join(json.dumps(r) for r in rows) + "\n")


def phase_holdout(serial: str, manifest: dict, out_dir: Path, modes: list[str]) -> None:
    print(f"\n=== PHASE: HOLDOUT VALIDATION ({len(manifest['holdout'])} clips x {modes}) ===")
    clips = manifest["holdout"]
    ref_by_id = {c["id"]: c for c in clips}
    warmups = [manifest["sweep"][0], manifest["sweep"][6], manifest["sweep"][18]]
    rows = []
    for pass_idx in (1, 2):
        reverse = (pass_idx == 2)
        mode_order = list(reversed(modes)) if reverse else list(modes)
        clip_order = list(reversed(clips)) if reverse else list(clips)
        for mode_key in mode_order:
            bin_name, native_mode, base_env = MODE_SPECS[mode_key]
            env = dict(base_env)
            if mode_key == "opencl_hybrid":
                env["TMPDIR"] = f"{DEVICE_DIR}/cache_ocl"
            t0 = read_device_telemetry(serial)
            cmds = [f"LOAD main {native_mode} 7"]
            for w in warmups:
                cmds.append(f"DECODE main WARM_{w['id']} {DEVICE_DIR}/clips/{w['filename']}")
            for c in clip_order:
                cmds.append(f"DECODE main {c['id']} {DEVICE_DIR}/clips/{c['filename']}")
            cmds.append("UNLOAD main")
            events, _ = run_bench_session(serial, bin_name, cmds, env_vars=env, timeout=600)
            t1 = read_device_telemetry(serial)
            for ev in events:
                if ev.get("event") != "decode" or ev["clip_id"].startswith("WARM_"):
                    continue
                meta = ref_by_id[ev["clip_id"]]
                errs, ref_w = word_errors(meta["ref"], ev.get("text", ""))
                ev.update({
                    "phase": "holdout",
                    "pass_idx": pass_idx,
                    "mode": mode_key,
                    "bucket_s": meta["bucket_s"],
                    "audio_s": meta["duration_s"],
                    "word_errors": errs,
                    "ref_words": ref_w,
                    "temp_bat_before": t0.get("battery_temp_c"),
                    "temp_bat_after": t1.get("battery_temp_c"),
                })
                rows.append(ev)
            print(f"  holdout pass={pass_idx} mode={mode_key:17s} done temp={t0.get('battery_temp_c')}->{t1.get('battery_temp_c')}C")
            time.sleep(8)
    (out_dir / "holdout.jsonl").write_text("\n".join(json.dumps(r) for r in rows) + "\n")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default="100.109.5.123:41029")
    ap.add_argument("--phase", required=True, choices=["startup", "sweep", "sweep_mmq", "mixed", "holdout"])
    ap.add_argument("--modes", default="cpu7,opencl_hybrid,vk_hybrid_nommq,vk_full_nommq")
    ap.add_argument("--passes", type=int, default=2)
    ap.add_argument("--threshold", type=float, default=5.0)
    ap.add_argument("--out-dir", default=str(OUT_ROOT))
    args = ap.parse_args()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    manifest = load_manifest()
    modes = [m.strip() for m in args.modes.split(",") if m.strip()]

    if args.phase == "startup":
        phase_startup(args.serial, manifest, out_dir)
    elif args.phase == "sweep":
        phase_sweep(args.serial, manifest, out_dir, modes, args.passes, tag="sweep")
    elif args.phase == "sweep_mmq":
        phase_sweep(args.serial, manifest, out_dir, ["cpu7", "vk_hybrid_default", "vk_hybrid_nommq"], 1, tag="sweep_mmq", subset_one_per_bucket=True)
    elif args.phase == "mixed":
        phase_mixed(args.serial, manifest, out_dir, args.threshold)
    elif args.phase == "holdout":
        phase_holdout(args.serial, manifest, out_dir, modes)


if __name__ == "__main__":
    main()
