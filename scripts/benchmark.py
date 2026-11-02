#!/usr/bin/env python3
"""
LMili 基准测试驱动 —— docs/BENCHMARK_METHODOLOGY.md 的执行器。

职责边界（诚实声明）：
  ✅ 已实现：三变体编排（folia / lmili-serial / lmili-parallel）、服务端生命周期管理、
            控制台指令采样（spark tps / spark tickmonitor）、日志采集与解析、CSV 汇总。
  ⚠️ 需要配套：世界存档与 bot 负载谱由测试机准备（见方法论第二节）；
              MSPT 分位数首选 LMili RuntimeMetrics 经 JMX 导出的数据
              （fun.bm.mili:type=SchedulerMetrics），本脚本解析控制台 spark 响应作为兜底。

用法（完整实验在 16GB+ 的 CI/测试机上执行，不要在 8GB 本机跑）:
    python scripts/benchmark.py --jar folia/folia.jar --variant folia   --scenario S3 --minutes 30
    python scripts/benchmark.py --jar build/libs/lmili-paperclip.jar --variant lmili-serial   --scenario S3 --minutes 30
    python scripts/benchmark.py --jar build/libs/lmili-paperclip.jar --variant lmili-parallel --scenario ALL --minutes 30

输出：result/<variant>/<scenario>/ 下保存 server.log、samples.csv、summary.json
"""

from __future__ import annotations

import argparse
import csv
import json
import re
import shutil
import subprocess
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
RESULT_ROOT = REPO_ROOT / "result"

SCENARIOS = {
    "S1": "空载 10min",
    "S2": "单 region 高密度 15min",
    "S3": "均匀散布 15min",
    "S4": "实体压力 10min",
    "S5": "区块压力 10min",
}

JAVA_FLAGS = [
    "-Xms6G", "-Xmx6G",
    "-XX:+UseG1GC", "-XX:+ParallelRefProcEnabled",
    "-XX:MaxGCPauseMillis=200", "-XX:+UnlockExperimentalVMOptions",
]

# 控制台采样：spark 响应写回 stdout（服务端 log 也会记录）
SAMPLE_COMMANDS = ["spark tps", "spark tickmonitor --threshold 50"]

# 日志解析模式（对齐 LMili 当前真实输出）
RE_TPS = re.compile(r"TPS.*?(\d+\.\d+)", re.IGNORECASE)
RE_MSPT = re.compile(r"MSPT.*?(?:avg|mean)[^\d]*(\d+\.\d+).*?p95[^\d]*(\d+\.\d+).*?p99[^\d]*(\d+\.\d+)", re.IGNORECASE)
RE_SLOW_TICK = re.compile(r"SLOW tick in region #(-?\d+): (\d+)ms \(chunks=(\d+), mode=(\w+)\)")
RE_TIMEOUT = re.compile(r"tick timed out for region #(-?\d+)")
RE_UNIFIED = re.compile(r"\[UnifiedRuntimeHolder\] installed \(workers=(\d+)")


def wait_for_server_done(proc, timeout_s: int) -> bool:
    """阻塞读 stdout，直到 'Done (' 出现（Paper 启动完成标志）。"""
    deadline = time.monotonic() + timeout_s
    assert proc.stdout is not None
    for line in proc.stdout:
        sys.stdout.write(f"  [server] {line}")
        if "Done (" in line:
            return True
        if time.monotonic() > deadline:
            return False
        if proc.poll() is not None:
            return False
    return False


def run_scenario(jar: Path, variant: str, scenario: str, minutes: int, workdir: Path) -> dict:
    """启动一个变体 × 场景，采样 minutes 分钟，返回解析结果。"""
    workdir.mkdir(parents=True, exist_ok=True)
    server_log_path = workdir / "server.log"
    samples_path = workdir / "samples.csv"
    samples: list[dict] = []

    cmd = ["java", *JAVA_FLAGS, "-jar", str(jar), "nogui"]
    print(f"[bench] variant={variant} scenario={scenario} ({minutes}min) -> {workdir}")

    with server_log_path.open("w", encoding="utf-8", errors="replace") as server_log:
        proc = subprocess.Popen(
            cmd, cwd=workdir,
            stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace",
        )
        try:
            if not wait_for_server_done(proc, timeout_s=600):
                print("[bench] 服务器未在 600s 内完成启动，判定失败")
                return {"variant": variant, "scenario": scenario, "status": "startup_failed"}

            # 预热后进入采样窗口
            warmup_s = min(600, minutes * 60 // 6)
            print(f"[bench] 预热 {warmup_s}s ...")
            time.sleep(warmup_s)

            deadline = time.monotonic() + minutes * 60
            sample_interval = 30.0
            next_sample = time.monotonic()
            assert proc.stdin is not None and proc.stdout is not None

            while time.monotonic() < deadline:
                if time.monotonic() >= next_sample:
                    for command in SAMPLE_COMMANDS:
                        proc.stdin.write(command + "\n")
                        proc.stdin.flush()
                    next_sample += sample_interval
                line = proc.stdout.readline()
                if not line:
                    break
                server_log.write(line)
                stamp = datetime.now(timezone.utc).isoformat(timespec="seconds")
                row = {"ts": stamp, "raw": line.strip()[:400]}
                if (m := RE_TPS.search(line)):
                    row["tps"] = float(m.group(1))
                if (m := RE_MSPT.search(line)):
                    row["mspt_avg"], row["mspt_p95"], row["mspt_p99"] = map(float, m.groups())
                if (m := RE_SLOW_TICK.search(line)):
                    row["slow_region"] = int(m.group(1))
                    row["slow_ms"] = int(m.group(2))
                    row["mode"] = m.group(4)
                if RE_TIMEOUT.search(line):
                    row["barrier_timeout"] = 1
                samples.append(row)
                if row.get("tps") or row.get("mspt_p99"):
                    sys.stdout.write(f"  [sample] {json.dumps({k: v for k, v in row.items() if k != 'raw'})}\n")

            proc.stdin.write("stop\n")
            proc.stdin.flush()
            proc.wait(timeout=120)
        finally:
            if proc.poll() is None:
                proc.kill()

    with samples_path.open("w", newline="", encoding="utf-8") as f:
        writer = csv.DictWriter(f, fieldnames=["ts", "tps", "mspt_avg", "mspt_p95", "mspt_p99",
                                               "slow_region", "slow_ms", "mode", "barrier_timeout", "raw"])
        writer.writeheader()
        for row in samples:
            writer.writerow(row)

    def pct(values, p):
        if not values:
            return None
        values = sorted(values)
        idx = min(len(values) - 1, int(len(values) * p / 100))
        return values[idx]

    tps_values = [r["tps"] for r in samples if "tps" in r]
    p99_values = [r["mspt_p99"] for r in samples if "mspt_p99" in r]
    summary = {
        "variant": variant,
        "scenario": scenario,
        "status": "ok",
        "finished_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "sample_count": len(samples),
        "tps_median": sorted(tps_values)[len(tps_values) // 2] if tps_values else None,
        "mspt_p99_median": pct(p99_values, 50),
        "mspt_p99_p95_of_samples": pct(p99_values, 95),
        "slow_tick_events": sum(1 for r in samples if "slow_region" in r),
        "barrier_timeouts": sum(1 for r in samples if "barrier_timeout" in r),
    }
    (workdir / "summary.json").write_text(json.dumps(summary, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[bench] 完成: {json.dumps(summary, ensure_ascii=False)}")
    return summary


def prepare_config(workdir: Path, variant: str) -> None:
    """按变体准备 lmili_config.toml 的模式开关（存在该文件时只改这两项）。"""
    config = workdir / "lmili_config.toml"
    if not config.exists():
        return
    text = config.read_text(encoding="utf-8")
    desired = "serial" if variant == "lmili-serial" else "parallel"
    text = re.sub(r"(chunk-parallel-mode\s*=\s*)\"\w+\"", rf'\1"{desired}"', text)
    if variant == "folia" and "chunk-parallel-mode" not in text:
        pass  # folia 基线不加载 lmili 配置，无需处理
    config.write_text(text, encoding="utf-8")


def main() -> int:
    parser = argparse.ArgumentParser(description="LMili benchmark driver")
    parser.add_argument("--jar", required=True, type=Path, help="服务端 jar（folia 或 lmili paperclip）")
    parser.add_argument("--variant", required=True, choices=["folia", "lmili-serial", "lmili-parallel"])
    parser.add_argument("--scenario", required=True, choices=[*SCENARIOS.keys(), "ALL"])
    parser.add_argument("--minutes", type=int, default=30, help="每场景采样时长（不含预热）")
    parser.add_argument("--world", type=Path, default=None, help="预生成世界目录（复制进 workdir）")
    parser.add_argument("--quick", action="store_true", help="CI 冒烟：每场景 3 分钟")
    args = parser.parse_args()

    if not args.jar.exists():
        print(f"[bench] jar 不存在: {args.jar}")
        return 2

    minutes = 3 if args.quick else args.minutes
    scenarios = list(SCENARIOS.keys()) if args.scenario == "ALL" else [args.scenario]
    results = []

    for scenario in scenarios:
        workdir = RESULT_ROOT / args.variant / scenario
        if workdir.exists():
            shutil.rmtree(workdir)
        workdir.mkdir(parents=True)
        if args.world and args.world.exists():
            shutil.copytree(args.world, workdir / args.world.name)
        prepare_config(workdir, args.variant)
        results.append(run_scenario(args.jar, args.variant, scenario, minutes, workdir))

    RESULT_ROOT.mkdir(exist_ok=True)
    out = RESULT_ROOT / f"summary-{args.variant}-{datetime.now():%Y%m%d-%H%M%S}.json"
    out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"[bench] 汇总: {out}")
    failed = [r for r in results if r.get("status") != "ok"]
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
