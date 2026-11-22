#!/usr/bin/env python3
"""
전략 검증 실험: 지표 전략을 '무작위 진입 기준선'과 비교하고, 학습/검증 기간을 나눠서 평가합니다.

동작
  1단계: (시간봉 x 청산설정 x 기간)마다 지표 전략을 한 번씩 돌립니다.
  2단계: 같은 조건에서 진입만 무작위로 바꿔 시드 N개로 돌립니다.
         진입 확률은 1단계의 '거래 수 / 무포지션 봉 수'로 맞춰서, 거래 빈도를 비슷하게 합니다.
  결과: 전략이 무작위 진입보다 나은지(몇 %의 무작위 실행을 이겼는지) 표로 출력합니다.

사용법
  ./gradlew bootJar
  python3 scripts/backtest_experiment.py --jar build/libs/biner-0.0.1-SNAPSHOT.jar --out experiments/run1

사전 조건: TimescaleDB가 떠 있고 candles 테이블에 해당 시간봉 데이터가 있어야 합니다.
"""
import argparse
import csv
import os
import re
import statistics
import subprocess
from concurrent.futures import ThreadPoolExecutor

TIMEFRAMES = ["5m", "1h", "4h"]

# 청산 설정: (id, 설명, 추가 인자)
EXIT_CONFIGS = [
    ("A", "기준: BB익절 켬, 손절2/익절4", {
        "trading.strategy.bollinger-take-profit-enabled": "true",
        "trading.risk-management.stop-loss-percent": "0.02",
        "trading.risk-management.take-profit-percent": "0.04"}),
    ("B", "BB익절 끔, 손절2/익절4", {
        "trading.strategy.bollinger-take-profit-enabled": "false",
        "trading.risk-management.stop-loss-percent": "0.02",
        "trading.risk-management.take-profit-percent": "0.04"}),
    ("E", "BB익절 끔, 손절1.5/익절3", {
        "trading.strategy.bollinger-take-profit-enabled": "false",
        "trading.risk-management.stop-loss-percent": "0.015",
        "trading.risk-management.take-profit-percent": "0.03"}),
]

PERIODS = [
    ("학습 2025", "2025-01-01T00:00:00Z", "2025-12-31T23:59:59Z"),
    ("검증 2026", "2026-01-01T00:00:00Z", "9999-12-31T23:59:59Z"),
]

RESULT_RE = re.compile(r"RESULT\|(-?[\d.]+)\|(-?[\d.]+)\|(-?[\d.]+)\|(\d+)\|(-?[\d.]+)\|(-?[\d.]+)")
FLAT_RE = re.compile(r"FLATBARS\|(\d+)")


def run_backtest(jar, log_path, timeframe, start, end, extra):
    args = ["java", "-Xmx768m", "-jar", jar,
            "--spring.main.web-application-type=none",
            "--spring.profiles.active=backtest",
            "--backtest.symbol=BTCUSDT",
            f"--backtest.timeframe={timeframe}",
            f"--backtest.start-time={start}",
            f"--backtest.end-time={end}",
            "--logging.level.root=WARN",
            "--logging.level.com.biner=WARN"]
    args += [f"--{k}={v}" for k, v in extra.items()]
    with open(log_path, "w", encoding="utf-8") as f:
        subprocess.run(args, stdout=f, stderr=subprocess.STDOUT, check=False)
    text = open(log_path, encoding="utf-8").read()
    m = RESULT_RE.search(text)
    if not m:
        raise RuntimeError(f"결과를 찾지 못했습니다: {log_path}")
    flat = FLAT_RE.search(text)
    roi, mdd, wr, trades, fees, gross = m.groups()
    return {"roi": float(roi), "mdd": float(mdd), "win_rate": float(wr), "trades": int(trades),
            "fees": float(fees), "gross": float(gross), "flat_bars": int(flat.group(1)) if flat else 0}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--seeds", type=int, default=10)
    ap.add_argument("--workers", type=int, default=6)
    opts = ap.parse_args()
    os.makedirs(os.path.join(opts.out, "logs"), exist_ok=True)

    cells = [(tf, ec, p) for tf in TIMEFRAMES for ec in EXIT_CONFIGS for p in PERIODS]

    def cell_key(tf, ec, p):
        return f"{tf}_{ec[0]}_{p[1][:4]}"

    # 1단계: 지표 전략
    def run_strategy(cell):
        tf, ec, p = cell
        extra = dict(ec[2], **{"trading.strategy.entry-mode": "indicator"})
        log = os.path.join(opts.out, "logs", cell_key(*cell) + "_strategy.log")
        return cell, run_backtest(opts.jar, log, tf, p[1], p[2], extra)

    print(f"1단계: 지표 전략 {len(cells)}회 실행")
    with ThreadPoolExecutor(opts.workers) as pool:
        strategy = {cell_key(*c): r for c, r in pool.map(run_strategy, cells)}

    # 2단계: 무작위 기준선 (거래 빈도를 전략과 맞춤)
    jobs = []
    for cell in cells:
        s = strategy[cell_key(*cell)]
        if s["trades"] == 0 or s["flat_bars"] == 0:
            continue
        prob = s["trades"] / s["flat_bars"]
        for seed in range(1, opts.seeds + 1):
            jobs.append((cell, seed, prob))

    def run_random(job):
        (tf, ec, p), seed, prob = job
        extra = dict(ec[2], **{"trading.strategy.entry-mode": "random",
                               "trading.strategy.random-entry-probability": f"{prob:.8f}",
                               "trading.strategy.random-seed": str(seed)})
        log = os.path.join(opts.out, "logs", f"{cell_key(tf, ec, p)}_random{seed}.log")
        return cell_key(tf, ec, p), run_backtest(opts.jar, log, tf, p[1], p[2], extra)

    print(f"2단계: 무작위 기준선 {len(jobs)}회 실행")
    randoms = {}
    with ThreadPoolExecutor(opts.workers) as pool:
        for key, r in pool.map(run_random, jobs):
            randoms.setdefault(key, []).append(r)

    # 결과 정리
    rows = []
    for tf, ec, p in cells:
        key = cell_key(tf, ec, p)
        s = strategy[key]
        rs = randoms.get(key, [])
        rois = [r["roi"] for r in rs]
        gross_per_trade = [r["gross"] / r["trades"] for r in rs if r["trades"]]
        rows.append({
            "timeframe": tf, "exit": f"{ec[0]}. {ec[1]}", "period": p[0],
            "strategy_roi": s["roi"], "strategy_mdd": s["mdd"], "strategy_win_rate": s["win_rate"],
            "strategy_trades": s["trades"], "strategy_fees": s["fees"],
            "strategy_gross_per_trade": s["gross"] / s["trades"] if s["trades"] else 0.0,
            "random_roi_mean": statistics.mean(rois) if rois else float("nan"),
            "random_roi_min": min(rois) if rois else float("nan"),
            "random_roi_max": max(rois) if rois else float("nan"),
            "random_trades_mean": statistics.mean(r["trades"] for r in rs) if rs else 0,
            "random_gross_per_trade": statistics.mean(gross_per_trade) if gross_per_trade else float("nan"),
            "beats_random_pct": (100.0 * sum(1 for x in rois if s["roi"] > x) / len(rois)) if rois else float("nan"),
        })

    with open(os.path.join(opts.out, "summary.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)

    lines = ["| 시간봉 | 청산 | 기간 | 전략 수익률 | 무작위 평균 (최소~최대) | 무작위 대비 | 거래 (전략/무작위) | 거래당 손익 (전략/무작위) |",
             "|---|---|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(
            f"| {r['timeframe']} | {r['exit']} | {r['period']} | {r['strategy_roi']:+.2f}% "
            f"| {r['random_roi_mean']:+.2f}% ({r['random_roi_min']:+.1f} ~ {r['random_roi_max']:+.1f}) "
            f"| {r['beats_random_pct']:.0f}% 이김 | {r['strategy_trades']} / {r['random_trades_mean']:.0f} "
            f"| ${r['strategy_gross_per_trade']:+.2f} / ${r['random_gross_per_trade']:+.2f} |")
    table = "\n".join(lines)
    open(os.path.join(opts.out, "summary.md"), "w", encoding="utf-8").write(table + "\n")
    print(table)


if __name__ == "__main__":
    main()
