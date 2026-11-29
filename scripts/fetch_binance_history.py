#!/usr/bin/env python3
"""
바이낸스 공개 API에서 과거 데이터를 받아 CSV로 저장합니다. (API 키 불필요)

사용법
  # 캔들: market = spot(현물) / futures(USDⓈ-M 선물)
  python3 scripts/fetch_binance_history.py klines --market spot --symbol BTCUSDT --interval 1d \
      --start 2017-08-01 --end 2026-11-23 --out experiments/data/btc_spot_1d.csv
  # 펀딩비 (선물만)
  python3 scripts/fetch_binance_history.py funding --symbol BTCUSDT \
      --start 2019-09-01 --end 2026-11-23 --out experiments/data/btc_funding.csv

CSV 형식
  klines : open_time, symbol, timeframe, close_time, open, high, low, close, volume  (candles 테이블과 같은 순서)
  funding: funding_time, symbol, funding_rate, mark_price                           (funding_rates 테이블과 같은 순서)

DB 적재는 scripts/load_history_csv.sh 를 사용하세요.
"""
import argparse
import csv
import json
import time
import urllib.request
from datetime import datetime, timezone

INTERVAL_MS = {"1m": 60_000, "5m": 300_000, "1h": 3_600_000, "4h": 14_400_000, "1d": 86_400_000}
KLINE_URL = {
    "spot": ("https://api.binance.com/api/v3/klines", 1000),
    "futures": ("https://fapi.binance.com/fapi/v1/klines", 1500),
}
FUNDING_URL = "https://fapi.binance.com/fapi/v1/fundingRate"


def to_ms(day):
    return int(datetime.fromisoformat(day).replace(tzinfo=timezone.utc).timestamp() * 1000)


def iso(ms):
    return datetime.fromtimestamp(ms / 1000, timezone.utc).isoformat()


def get(url, retries=5):
    for attempt in range(retries):
        try:
            req = urllib.request.Request(url, headers={"User-Agent": "history-fetch"})
            return json.load(urllib.request.urlopen(req, timeout=30))
        except Exception as e:  # 네트워크 일시 오류·레이트 리밋 대비
            if attempt == retries - 1:
                raise
            wait = 2 ** attempt
            print(f"요청 실패({e}), {wait}초 후 재시도")
            time.sleep(wait)


def fetch_klines(market, symbol, interval, start, end, symbol_label):
    url, limit = KLINE_URL[market]
    step = INTERVAL_MS[interval]
    since, until = to_ms(start), to_ms(end)
    rows = []
    while since < until:
        data = get(f"{url}?symbol={symbol}&interval={interval}&startTime={since}&endTime={until - 1}&limit={limit}")
        if not data:
            break
        for k in data:
            # 아직 마감되지 않은 봉은 제외합니다.
            if k[0] + step > int(time.time() * 1000):
                continue
            rows.append([iso(k[0]), symbol_label, interval, iso(k[0] + step), k[1], k[2], k[3], k[4], k[5]])
        since = data[-1][0] + step
        time.sleep(0.2)
    return rows


def fetch_funding(symbol, start, end):
    since, until = to_ms(start), to_ms(end)
    rows = []
    while since < until:
        data = get(f"{FUNDING_URL}?symbol={symbol}&startTime={since}&endTime={until - 1}&limit=1000")
        if not data:
            break
        for f in data:
            rows.append([iso(f["fundingTime"]), symbol, f["fundingRate"], f.get("markPrice") or None])
        since = data[-1]["fundingTime"] + 1
        time.sleep(0.2)
    return rows


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("kind", choices=["klines", "funding"])
    ap.add_argument("--market", choices=["spot", "futures"], default="futures")
    ap.add_argument("--symbol", default="BTCUSDT")
    ap.add_argument("--symbol-label", default=None,
                    help="DB에 저장할 심볼 이름. 기본: 선물은 그대로, 현물은 <심볼>_SPOT")
    ap.add_argument("--interval", default="1d")
    ap.add_argument("--start", required=True)
    ap.add_argument("--end", required=True)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()

    if a.kind == "klines":
        label = a.symbol_label or (a.symbol + "_SPOT" if a.market == "spot" else a.symbol)
        rows = fetch_klines(a.market, a.symbol, a.interval, a.start, a.end, label)
    else:
        rows = fetch_funding(a.symbol, a.start, a.end)

    with open(a.out, "w", newline="") as f:
        csv.writer(f).writerows(rows)
    if rows:
        print(f"{a.kind} {len(rows)}개 저장: {rows[0][0]} ~ {rows[-1][0]} → {a.out}")
    else:
        print("받은 데이터가 없습니다.")


if __name__ == "__main__":
    main()
