#!/usr/bin/env bash
# fetch_binance_history.py 가 만든 CSV를 TimescaleDB에 적재합니다. 이미 있는 행은 건너뜁니다.
# 사용법: scripts/load_history_csv.sh candles experiments/data/btc_spot_1d.csv
#        scripts/load_history_csv.sh funding experiments/data/btc_funding.csv
set -euo pipefail
kind="$1"; csv_path="$2"
container="${DB_CONTAINER:-biner-timescaledb}"
name="$(basename "$csv_path")"

docker cp "$csv_path" "$container:/tmp/$name"
if [ "$kind" = "candles" ]; then
  sql="CREATE TEMP TABLE stage (LIKE candles);
\\copy stage (open_time,symbol,timeframe,close_time,open_price,high_price,low_price,close_price,volume) FROM '/tmp/$name' CSV
INSERT INTO candles SELECT * FROM stage ON CONFLICT DO NOTHING;"
elif [ "$kind" = "funding" ]; then
  sql="CREATE TEMP TABLE stage (LIKE funding_rates);
\\copy stage (funding_time,symbol,funding_rate,mark_price) FROM '/tmp/$name' CSV
INSERT INTO funding_rates SELECT * FROM stage ON CONFLICT DO NOTHING;"
else
  echo "kind 는 candles 또는 funding" >&2; exit 1
fi
echo "$sql" | docker exec -i "$container" psql -U biner -d trading_db -v ON_ERROR_STOP=1
docker exec "$container" rm -f "/tmp/$name"
