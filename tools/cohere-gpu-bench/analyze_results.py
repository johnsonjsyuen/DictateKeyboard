#!/usr/bin/env python3
"""Analyze raw OPPO Find N6 benchmark logs, compute paired statistics & WER, and generate latency plots."""
import argparse
import json
import math
import random
import statistics
from collections import defaultdict
from pathlib import Path


def percentile(vals: list[float], p: float) -> float:
    if not vals:
        return 0.0
    s = sorted(vals)
    k = (len(s) - 1) * p
    f = math.floor(k)
    c = math.ceil(k)
    if f == c:
        return s[int(k)]
    return s[f] * (c - k) + s[c] * (k - f)


def paired_bootstrap_ci(diffs: list[float], iters: int = 5000, seed: int = 42) -> tuple[float, float]:
    if len(diffs) < 2:
        m = diffs[0] if diffs else 0.0
        return m, m
    rng = random.Random(seed)
    n = len(diffs)
    meds = []
    for _ in range(iters):
        sample = [diffs[rng.randrange(n)] for _ in range(n)]
        meds.append(statistics.median(sample))
    meds.sort()
    return meds[int(0.025 * iters)], meds[int(0.975 * iters)]


def load_jsonl(path: Path) -> list[dict]:
    if not path.exists():
        return []
    return [json.loads(line) for line in path.read_text().splitlines() if line.strip()]


def summarize_sweep(rows: list[dict]) -> dict:
    timed = [r for r in rows if not r.get("is_warmup") and r.get("ok")]
    modes = sorted({r["mode"] for r in timed})
    buckets = sorted({r["bucket_s"] for r in timed})

    by_mb = defaultdict(list)
    by_pair = defaultdict(dict)  # (pass_idx, clip_id) -> {mode: row}
    for r in timed:
        by_mb[(r["mode"], r["bucket_s"])].append(r)
        by_pair[(r["pass_idx"], r["clip_id"])][r["mode"]] = r

    summary = {"modes": modes, "buckets": buckets, "by_mode_bucket": {}, "paired_vs_cpu7": {}, "wer": {}}

    for mode in modes:
        m_rows = [r for r in timed if r["mode"] == mode]
        tot_err = sum(r.get("word_errors", 0) for r in m_rows)
        tot_ref = sum(r.get("ref_words", 0) for r in m_rows)
        summary["wer"][mode] = {
            "n_rows": len(m_rows),
            "word_errors": tot_err,
            "ref_words": tot_ref,
            "wer_pct": round(100.0 * tot_err / max(tot_ref, 1), 3),
        }
        for b in buckets:
            rs = by_mb[(mode, b)]
            if not rs:
                continue
            walls = [r["wall_ms"] for r in rs]
            encs = [r["enc_ms"] for r in rs]
            decs = [r["dec_ms"] for r in rs]
            mels = [r["mel_ms"] for r in rs]
            summary["by_mode_bucket"][f"{mode}:{b}"] = {
                "n": len(rs),
                "audio_s_mean": round(statistics.mean(r["audio_s"] for r in rs), 2),
                "wall_median_ms": round(statistics.median(walls), 1),
                "wall_mean_ms": round(statistics.mean(walls), 1),
                "wall_p90_ms": round(percentile(walls, 0.90), 1),
                "wall_max_ms": round(max(walls), 1),
                "mel_median_ms": round(statistics.median(mels), 1),
                "enc_median_ms": round(statistics.median(encs), 1),
                "dec_median_ms": round(statistics.median(decs), 1),
                "tok_mean": round(statistics.mean(r["n_tokens"] for r in rs), 1),
                "vk_compiles": sum(r.get("vk_compile_count", 0) for r in rs),
                "vk_compile_ms": round(sum(r.get("vk_compile_ms", 0.0) for r in rs), 1),
                "gpu_mm_min": min(r.get("enc_gpu_matmuls", 0) for r in rs),
                "enc_splits_max": max(r.get("enc_splits", 0) for r in rs),
                "rss_hwm_mib": round(max(r.get("vm_hwm_kb", 0) for r in rs) / 1024.0, 1),
            }

    # Paired differences vs cpu7
    for mode in modes:
        if mode == "cpu7":
            continue
        for b in buckets:
            abs_diffs = []
            pct_diffs = []
            enc_diffs = []
            dec_diffs = []
            text_diffs = 0
            pairs = 0
            for (pidx, cid), mdict in by_pair.items():
                if "cpu7" in mdict and mode in mdict and mdict["cpu7"]["bucket_s"] == b:
                    c = mdict["cpu7"]
                    g = mdict[mode]
                    pairs += 1
                    abs_diffs.append(g["wall_ms"] - c["wall_ms"])
                    pct_diffs.append(100.0 * (g["wall_ms"] - c["wall_ms"]) / max(c["wall_ms"], 1e-6))
                    enc_diffs.append(g["enc_ms"] - c["enc_ms"])
                    dec_diffs.append(g["dec_ms"] - c["dec_ms"])
                    if g.get("text", "").strip() != c.get("text", "").strip():
                        text_diffs += 1
            if pairs:
                lo, hi = paired_bootstrap_ci(pct_diffs)
                summary["paired_vs_cpu7"][f"{mode}:{b}"] = {
                    "n_pairs": pairs,
                    "median_diff_ms": round(statistics.median(abs_diffs), 1),
                    "median_pct_change": round(statistics.median(pct_diffs), 2),
                    "ci95_pct_lo": round(lo, 2),
                    "ci95_pct_hi": round(hi, 2),
                    "enc_median_diff_ms": round(statistics.median(enc_diffs), 1),
                    "dec_median_diff_ms": round(statistics.median(dec_diffs), 1),
                    "text_mismatches": text_diffs,
                }
    return summary


def write_svg_plot(summary: dict, out_svg: Path) -> None:
    buckets = summary["buckets"]
    modes = summary["modes"]
    colors = {
        "cpu7": "#1f77b4",
        "vk_hybrid": "#d62728",
        "vk_full": "#ff7f0e",
        "opencl_hybrid": "#2ca02c",
    }
    labels = {
        "cpu7": "CPU 7 pooled (baseline)",
        "vk_hybrid": "Vulkan enc + CPU 7 dec",
        "vk_full": "Vulkan full",
        "opencl_hybrid": "OpenCL enc + CPU 7 dec",
    }

    W, H = 860, 480
    pad_l, pad_r, pad_t, pad_b = 76, 30, 46, 64
    pw, ph = W - pad_l - pad_r, H - pad_t - pad_b

    all_y = [
        v["wall_median_ms"]
        for v in summary["by_mode_bucket"].values()
    ]
    max_y = max(all_y) * 1.12 if all_y else 5000.0
    max_x = max(buckets) if buckets else 28

    def sx(x):
        return pad_l + (x / max_x) * pw

    def sy(y):
        return pad_t + ph - (y / max_y) * ph

    lines = [
        f'<svg xmlns="http://www.w3.org/2000/svg" width="{W}" height="{H}" viewBox="0 0 {W} {H}" style="background:#ffffff;font-family:system-ui,-apple-system,sans-serif">',
        f'<text x="{W/2}" y="26" text-anchor="middle" font-size="16" font-weight="600" fill="#111">OPPO Find N6 (CPH2765) — Cohere Transcribe 2 Q4_K Warm Median Latency vs Audio Duration</text>',
    ]
    # Grid
    n_ticks = 6
    for i in range(n_ticks + 1):
        yv = max_y * i / n_ticks
        yy = sy(yv)
        lines.append(f'<line x1="{pad_l}" y1="{yy:.1f}" x2="{W-pad_r}" y2="{yy:.1f}" stroke="#e5e7eb" stroke-width="1"/>')
        lines.append(f'<text x="{pad_l-8}" y="{yy+4:.1f}" text-anchor="end" font-size="11" fill="#4b5563">{yv:.0f}</text>')
    for b in buckets:
        xx = sx(b)
        lines.append(f'<line x1="{xx:.1f}" y1="{pad_t}" x2="{xx:.1f}" y2="{pad_t+ph}" stroke="#f3f4f6" stroke-width="1"/>')
        lines.append(f'<text x="{xx:.1f}" y="{pad_t+ph+20}" text-anchor="middle" font-size="11" fill="#4b5563">{b}s</text>')
    # Axes
    lines.append(f'<line x1="{pad_l}" y1="{pad_t}" x2="{pad_l}" y2="{pad_t+ph}" stroke="#374151" stroke-width="1.5"/>')
    lines.append(f'<line x1="{pad_l}" y1="{pad_t+ph}" x2="{W-pad_r}" y2="{pad_t+ph}" stroke="#374151" stroke-width="1.5"/>')
    lines.append(f'<text x="{pad_l + pw/2}" y="{H-14}" text-anchor="middle" font-size="12" fill="#111">Audio segment duration (seconds)</text>')
    lines.append(f'<text x="18" y="{pad_t + ph/2}" text-anchor="middle" font-size="12" fill="#111" transform="rotate(-90 18 {pad_t + ph/2})">Median warm total latency (ms)</text>')

    for mode in modes:
        pts = []
        for b in buckets:
            entry = summary["by_mode_bucket"].get(f"{mode}:{b}")
            if not entry:
                continue
            pts.append((sx(b), sy(entry["wall_median_ms"]), entry["wall_median_ms"], b))
        if not pts:
            continue
        col = colors.get(mode, "#666")
        d = " ".join(f"{'M' if i == 0 else 'L'}{x:.1f},{y:.1f}" for i, (x, y, _, _) in enumerate(pts))
        lines.append(f'<path d="{d}" fill="none" stroke="{col}" stroke-width="2.5"/>')
        for x, y, val, b in pts:
            lines.append(f'<circle cx="{x:.1f}" cy="{y:.1f}" r="4" fill="{col}" stroke="#fff" stroke-width="1.2"/>')
            lines.append(f'<text x="{x:.1f}" y="{y-8:.1f}" text-anchor="middle" font-size="10" fill="{col}">{val:.0f}</text>')

    # Legend
    lx, ly = pad_l + 16, pad_t + 16
    for i, mode in enumerate(modes):
        col = colors.get(mode, "#666")
        lbl = labels.get(mode, mode)
        yy = ly + i * 20
        lines.append(f'<line x1="{lx}" y1="{yy}" x2="{lx+20}" y2="{yy}" stroke="{col}" stroke-width="3"/>')
        lines.append(f'<text x="{lx+26}" y="{yy+4}" font-size="12" fill="#111">{lbl}</text>')

    lines.append("</svg>")
    out_svg.write_text("\n".join(lines) + "\n")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--results-dir", required=True)
    args = ap.parse_args()
    rdir = Path(args.results_dir)
    sweep_rows = load_jsonl(rdir / "sweep.jsonl")
    summary = summarize_sweep(sweep_rows)
    (rdir / "summary.json").write_text(json.dumps(summary, indent=2) + "\n")
    write_svg_plot(summary, rdir / "latency_vs_duration.svg")

    print("\n=== SWEEP MEDIAN LATENCY (ms) BY MODE & DURATION ===")
    hdr = f"{'Bucket':>6s} | " + " | ".join(f"{m:>18s}" for m in summary["modes"])
    print(hdr)
    print("-" * len(hdr))
    for b in summary["buckets"]:
        cols = []
        for m in summary["modes"]:
            e = summary["by_mode_bucket"].get(f"{m}:{b}")
            if e:
                cols.append(f"{e['wall_median_ms']:6.0f} ({e['enc_median_ms']:4.0f}+{e['dec_median_ms']:3.0f})")
            else:
                cols.append(f"{'-':>18s}")
        print(f"{b:5d}s | " + " | ".join(cols))

    print("\n=== PAIRED DIFFERENCES VS CPU7 (negative = faster than CPU7) ===")
    for m in summary["modes"]:
        if m == "cpu7":
            continue
        print(f"\nMode: {m}")
        for b in summary["buckets"]:
            p = summary["paired_vs_cpu7"].get(f"{m}:{b}")
            if not p:
                continue
            print(
                f"  {b:2d}s (n={p['n_pairs']}): diff={p['median_diff_ms']:+7.1f} ms "
                f"({p['median_pct_change']:+6.2f}%, 95% CI [{p['ci95_pct_lo']:+6.2f}%, {p['ci95_pct_hi']:+6.2f}%]) "
                f"enc={p['enc_median_diff_ms']:+6.1f}ms dec={p['dec_median_diff_ms']:+6.1f}ms text_diff={p['text_mismatches']}"
            )
    print("\n=== WER SUMMARY ===")
    for m, w in summary["wer"].items():
        print(f"  {m:14s}: WER={w['wer_pct']:.3f}% ({w['word_errors']}/{w['ref_words']} words, n={w['n_rows']})")


if __name__ == "__main__":
    main()
