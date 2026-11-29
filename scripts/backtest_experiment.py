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
    ("검증 2024", "2024-01-01T00:00:00Z", "2024-12-31T23:59:59Z"),
    ("학습 2025", "2025-01-01T00:00:00Z", "2025-12-31T23:59:59Z"),
    ("검증 2026", "2026-01-01T00:00:00Z", "9999-12-31T23:59:59Z"),
]

# 비용 수준: (이름, 체결 1회당 수수료, 체결 1회당 슬리피지). --costs 로 바꿀 수 있습니다.
DEFAULT_COSTS = [("현재 가정(시장가)", "0.0004", "0.0005")]

# 진입 방식: (이름, 주문 방식, 지정가 오프셋, 유효 봉 수). --entries 로 바꿀 수 있습니다.
DEFAULT_ENTRIES = [("시장가", "market", "0", "0")]

# 장기 추세 필터: (이름, 시간봉, SMA 기간). 시간봉이 off 면 필터를 끕니다. --regimes 로 바꿀 수 있습니다.
DEFAULT_REGIMES = [("필터없음", "off", "0")]

RESULT_RE = re.compile(r"RESULT\|(-?[\d.]+)\|(-?[\d.]+)\|(-?[\d.]+)\|(\d+)\|(-?[\d.]+)\|(-?[\d.]+)")
FLAT_RE = re.compile(r"FLATBARS\|(\d+)")
ENTRIES_RE = re.compile(r"ENTRIES\|(\d+)\|(\d+)\|(\d+)")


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
    entries = ENTRIES_RE.search(text)
    roi, mdd, wr, trades, fees, gross = m.groups()
    return {"roi": float(roi), "mdd": float(mdd), "win_rate": float(wr), "trades": int(trades),
            "fees": float(fees), "gross": float(gross), "flat_bars": int(flat.group(1)) if flat else 0,
            # 진입 주문 수 (지정가면 미체결 포함). 없으면 거래 수로 대신합니다.
            "entry_orders": int(entries.group(1)) if entries else int(trades),
            "limit_filled": int(entries.group(2)) if entries else 0}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--seeds", type=int, default=10)
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--costs", default=None,
                    help='비용 수준 목록. 예: "시장가:0.0004:0.0005,지정가:0.0002:0,비용0:0:0"')
    ap.add_argument("--timeframes", default=",".join(TIMEFRAMES))
    ap.add_argument("--entries", default=None,
                    help='진입 방식 목록 (이름:방식:오프셋:유효봉수). 예: "시장가:market:0:0,지정가0.1%%:limit:0.001:3"')
    ap.add_argument("--periods", default=None,
                    help='돌릴 기간 이름 목록. 예: "학습 2025" (검증 기간은 마지막에 한 번만 보세요)')
    ap.add_argument("--regimes", default=None,
                    help='장기 추세 필터 목록 (이름:시간봉:SMA기간). 예: "필터없음:off:0,일봉SMA50:1d:50"')
    opts = ap.parse_args()
    periods = PERIODS if not opts.periods else [p for p in PERIODS if p[0] in opts.periods.split(",")]
    costs = DEFAULT_COSTS if not opts.costs else [tuple(c.split(":")) for c in opts.costs.split(",")]
    entries = DEFAULT_ENTRIES if not opts.entries else [tuple(e.split(":")) for e in opts.entries.split(",")]
    regimes = DEFAULT_REGIMES if not opts.regimes else [tuple(r.split(":")) for r in opts.regimes.split(",")]
    timeframes = opts.timeframes.split(",")
    os.makedirs(os.path.join(opts.out, "logs"), exist_ok=True)

    cells = [(tf, ec, p, c, e, r) for tf in timeframes for ec in EXIT_CONFIGS for p in periods
             for c in costs for e in entries for r in regimes]

    def cell_key(tf, ec, p, c, e, r):
        return f"{tf}_{ec[0]}_{p[1][:4]}_{c[1]}_{c[2]}_{e[1]}_{e[2]}_{e[3]}_{r[1]}_{r[2]}"

    def cost_args(c, e, r):
        args = {"backtest.fee-rate": c[1], "backtest.slippage-rate": c[2], "backtest.entry-order-type": e[1]}
        if e[1] == "limit":
            args.update({"backtest.limit-offset": e[2], "backtest.limit-expiry-bars": e[3]})
        if r[1] == "off":
            args["trading.strategy.regime-filter-enabled"] = "false"
        else:
            args.update({"trading.strategy.regime-filter-enabled": "true",
                         "trading.strategy.regime-timeframe": r[1], "trading.strategy.regime-sma-period": r[2]})
        return args

    # 1단계: 지표 전략
    def run_strategy(cell):
        tf, ec, p, c, e, r = cell
        extra = dict(ec[2], **cost_args(c, e, r), **{"trading.strategy.entry-mode": "indicator"})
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
        # 진입 '주문' 빈도를 맞춥니다. 지정가면 미체결도 무작위 쪽에서 똑같이 생기므로 공정한 비교가 됩니다.
        prob = s["entry_orders"] / s["flat_bars"]
        for seed in range(1, opts.seeds + 1):  # --seeds 0 이면 기준선 생략
            jobs.append((cell, seed, prob))

    def run_random(job):
        (tf, ec, p, c, e, r), seed, prob = job
        extra = dict(ec[2], **cost_args(c, e, r), **{"trading.strategy.entry-mode": "random",
                               "trading.strategy.random-entry-probability": f"{prob:.8f}",
                               "trading.strategy.random-seed": str(seed)})
        log = os.path.join(opts.out, "logs", f"{cell_key(tf, ec, p, c, e, r)}_random{seed}.log")
        return cell_key(tf, ec, p, c, e, r), run_backtest(opts.jar, log, tf, p[1], p[2], extra)

    print(f"2단계: 무작위 기준선 {len(jobs)}회 실행")
    randoms = {}
    with ThreadPoolExecutor(opts.workers) as pool:
        for key, r in pool.map(run_random, jobs):
            randoms.setdefault(key, []).append(r)

    # 결과 정리
    rows = []
    for tf, ec, p, c, e, r in cells:
        key = cell_key(tf, ec, p, c, e, r)
        s = strategy[key]
        rs = randoms.get(key, [])
        rois = [r["roi"] for r in rs]
        gross_per_trade = [r["gross"] / r["trades"] for r in rs if r["trades"]]
        rows.append({
            "timeframe": tf, "exit": f"{ec[0]}. {ec[1]}", "period": p[0], "cost": c[0], "entry": e[0], "regime": r[0],
            "strategy_fill_rate": (100.0 * s["limit_filled"] / s["entry_orders"]) if e[1] == "limit" and s["entry_orders"] else float("nan"),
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

    lines = ["| 시간봉 | 청산 | 기간 | 비용 | 진입 | 추세필터 | 체결률 | 전략 수익률 | 무작위 평균 (최소~최대) | 무작위 대비 | 거래 (전략/무작위) | 거래당 손익 (전략/무작위) |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(
            f"| {r['timeframe']} | {r['exit']} | {r['period']} | {r['cost']} | {r['entry']} | {r['regime']} "
            f"| {'-' if r['strategy_fill_rate'] != r['strategy_fill_rate'] else format(r['strategy_fill_rate'], '.0f') + '%'} "
            f"| {r['strategy_roi']:+.2f}% "
            f"| {r['random_roi_mean']:+.2f}% ({r['random_roi_min']:+.1f} ~ {r['random_roi_max']:+.1f}) "
            f"| {r['beats_random_pct']:.0f}% 이김 | {r['strategy_trades']} / {r['random_trades_mean']:.0f} "
            f"| ${r['strategy_gross_per_trade']:+.2f} / ${r['random_gross_per_trade']:+.2f} |")
    table = "\n".join(lines)
    open(os.path.join(opts.out, "summary.md"), "w", encoding="utf-8").write(table + "\n")
    print(table)


if __name__ == "__main__":
    main()
