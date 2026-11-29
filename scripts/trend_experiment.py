#!/usr/bin/env python3
"""
일봉 추세추종(종가 > SMA(N)이면 보유) 실험: SMA 기간 x 시장(현물/선물) x 기간을 돌리고 단순 보유와 비교합니다.

기간 (미리 정한 규칙)
  학습: 2018-04-01 ~ 2020-12-31  → 여기서만 N과 시장을 고릅니다.
  검증: 2021-01-01 ~ 2023-12-31  → 고른 설정으로 한 번만 판정합니다.
  참고: 2024-01-01 ~           → 이미 본 기간이라 판정에 쓰지 않습니다.
  가격은 모든 기간에서 바이낸스 현물 일봉(BTCUSDT_SPOT)을 씁니다. (선물은 2019-09부터만 있음)

사용법
  ./gradlew bootJar
  python3 scripts/trend_experiment.py --jar build/libs/biner-0.0.1-SNAPSHOT.jar --out experiments/trend_train --periods 학습
"""
import argparse
import csv
import os
import re
import subprocess
from concurrent.futures import ThreadPoolExecutor

PERIODS = [
    ("학습", "2018-04-01T00:00:00Z", "2020-12-31T23:59:59Z"),
    ("검증", "2021-01-01T00:00:00Z", "2023-12-31T23:59:59Z"),
    ("참고", "2024-01-01T00:00:00Z", "9999-12-31T23:59:59Z"),
]
SMA_PERIODS = [20, 50, 100, 150, 200]
# (이름, backtest.market, 체결 1회당 수수료, 슬리피지)
MARKETS = [
    ("현물", "spot", "0.001", "0.0005"),      # 현물 VIP0 테이커 0.1%
    ("선물", "futures", "0.0005", "0.0005"),  # 선물 VIP0 테이커 0.05% + 펀딩비
]

PATTERNS = {
    "result": re.compile(r"RESULT\|(-?[\d.]+)\|(-?[\d.]+)\|(-?[\d.]+)\|(\d+)\|(-?[\d.]+)\|(-?[\d.]+)"),
    "funding": re.compile(r"FUNDING\|(-?[\d.]+)"),
    "buyhold": re.compile(r"BUYHOLD\|(-?[\d.]+)\|(-?[\d.]+)"),
}


def run(jar, log_path, start, end, sma, market, pct):
    args = ["java", "-Xmx512m", "-jar", jar,
            "--spring.main.web-application-type=none", "--spring.profiles.active=backtest",
            "--backtest.symbol=BTCUSDT_SPOT", "--backtest.timeframe=1d",
            f"--backtest.start-time={start}", f"--backtest.end-time={end}",
            "--backtest.warmup-days=230",
            f"--backtest.market={market[1]}", f"--backtest.fee-rate={market[2]}", f"--backtest.slippage-rate={market[3]}",
            "--trading.strategy.strategy-type=trend", f"--trading.strategy.trend-sma-period={sma}",
            f"--trading.strategy.trend-entry-percent={pct}",
            "--logging.level.root=WARN", "--logging.level.com.biner=WARN"]
    with open(log_path, "w", encoding="utf-8") as f:
        subprocess.run(args, stdout=f, stderr=subprocess.STDOUT, check=False)
    text = open(log_path, encoding="utf-8").read()
    m = {k: p.search(text) for k, p in PATTERNS.items()}
    if not m["result"]:
        raise RuntimeError(f"결과를 찾지 못했습니다: {log_path}")
    roi, mdd, wr, trades, fees, gross = m["result"].groups()
    return {"roi": float(roi), "mdd": float(mdd), "win_rate": float(wr), "trades": int(trades), "fees": float(fees),
            "funding": float(m["funding"].group(1)), "bh_roi": float(m["buyhold"].group(1)),
            "bh_mdd": float(m["buyhold"].group(2))}


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--jar", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--periods", default="학습", help='예: "학습" 또는 "검증,참고"')
    ap.add_argument("--smas", default=",".join(map(str, SMA_PERIODS)))
    ap.add_argument("--markets", default="현물,선물")
    ap.add_argument("--workers", type=int, default=6)
    ap.add_argument("--entry-pcts", default="1.0", help='투입 비중 목록 (잔고 대비). 예: "0.3,0.5,0.7,1.0"')
    o = ap.parse_args()
    periods = [p for p in PERIODS if p[0] in o.periods.split(",")]
    smas = [int(s) for s in o.smas.split(",")]
    markets = [m for m in MARKETS if m[0] in o.markets.split(",")]
    os.makedirs(os.path.join(o.out, "logs"), exist_ok=True)

    pcts = o.entry_pcts.split(",")
    cells = [(p, s, m, x) for p in periods for m in markets for s in smas for x in pcts]

    def job(cell):
        p, s, m, x = cell
        log = os.path.join(o.out, "logs", f"{p[0]}_{m[1]}_sma{s}_pct{x}.log")
        return cell, run(o.jar, log, p[1], p[2], s, m, x)

    with ThreadPoolExecutor(o.workers) as pool:
        results = list(pool.map(job, cells))

    rows = []
    for (p, s, m, x), r in results:
        # 위험 대비 수익: 수익률 / MDD (단순 보유도 같은 방식)
        rows.append({"period": p[0], "market": m[0], "sma": s, "pct": float(x), **r,
                     "roi_per_mdd": r["roi"] / r["mdd"] if r["mdd"] else float("nan"),
                     "bh_roi_per_mdd": r["bh_roi"] / r["bh_mdd"] if r["bh_mdd"] else float("nan")})
    with open(os.path.join(o.out, "summary.csv"), "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()))
        w.writeheader()
        w.writerows(rows)

    lines = ["| 기간 | 시장 | SMA | 비중 | 수익률 | MDD | 수익/MDD | 거래 | 수수료 | 펀딩비 | 단순보유 수익률 | 단순보유 MDD | 단순보유 수익/MDD |",
             "|---|---|---|---|---|---|---|---|---|---|---|---|---|"]
    for r in rows:
        lines.append(f"| {r['period']} | {r['market']} | {r['sma']} | {r['pct']:.0%} | {r['roi']:+.1f}% | {r['mdd']:.1f}% | {r['roi_per_mdd']:.2f} "
                     f"| {r['trades']} | ${r['fees']:,.0f} | ${r['funding']:,.0f} | {r['bh_roi']:+.1f}% | {r['bh_mdd']:.1f}% "
                     f"| {r['bh_roi_per_mdd']:.2f} |")
    table = "\n".join(lines)
    open(os.path.join(o.out, "summary.md"), "w", encoding="utf-8").write(table + "\n")
    print(table)


if __name__ == "__main__":
    main()
