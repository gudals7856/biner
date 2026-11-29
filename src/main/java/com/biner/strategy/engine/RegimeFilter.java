package com.biner.strategy.engine;

import com.biner.common.config.TradingProperties;
import com.biner.market.domain.Candle;
import com.biner.market.repository.CandleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 장기 추세(시장 국면) 필터입니다.
 * 매매 시간봉과 별개로, 상위 시간봉(기본 일봉)의 '마감된' 캔들만 사용해 종가 > SMA(N) 인지 판단합니다.
 * 하락장에서는 롱 진입을 아예 막는 것이 목적입니다.
 *
 * - 미래 데이터 누수 방지: 판단 시점(asOf) 이전에 마감된 캔들만 사용합니다.
 *   (일봉이면 오늘 일봉은 아직 안 끝났으므로, 어제까지의 일봉으로 판단)
 * - 데이터가 부족하면 진입을 막습니다(false). 모르면 안 들어가는 쪽이 안전합니다.
 * - 판단 결과는 상위 봉 하나가 마감될 때까지 바뀌지 않으므로 그 동안 캐시합니다.
 *
 * 주의: 실거래에서는 DB의 상위 시간봉 캔들(candles 테이블, timeframe=regime-timeframe)이
 * 최신 상태로 채워져 있어야 합니다. 비어 있으면 이 필터는 진입을 계속 막습니다.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class RegimeFilter {

    private static final Map<String, Duration> TIMEFRAMES = Map.of(
            "1h", Duration.ofHours(1), "4h", Duration.ofHours(4), "1d", Duration.ofDays(1));

    private final CandleRepository candleRepository;
    private final TradingProperties tradingProperties;

    private record CachedDecision(Instant validUntil, boolean bullish) {}

    private final Map<String, CachedDecision> cache = new ConcurrentHashMap<>();
    private volatile boolean warnedMissingData = false;

    /**
     * @param symbol 매매 심볼. 백테스트 심볼(예: BTCUSDT_BACKTEST)이면 원래 심볼의 캔들을 사용합니다.
     * @param asOf   판단 시점 (보통 방금 마감된 매매 봉의 마감 시각)
     * @return 상승 국면이면 true (필터가 꺼져 있으면 항상 true)
     */
    public boolean isBullish(String symbol, Instant asOf) {
        TradingProperties.Strategy props = tradingProperties.getStrategy();
        if (!props.isRegimeFilterEnabled()) {
            return true;
        }
        String baseSymbol = symbol.replace("_BACKTEST", "");
        CachedDecision cached = cache.get(baseSymbol);
        if (cached != null && asOf.isBefore(cached.validUntil())) {
            return cached.bullish();
        }

        Duration barLength = TIMEFRAMES.get(props.getRegimeTimeframe());
        if (barLength == null) {
            throw new IllegalStateException("지원하지 않는 regime-timeframe: " + props.getRegimeTimeframe() + " (1h, 4h, 1d)");
        }
        int period = props.getRegimeSmaPeriod();

        // 마감된 봉만: closeTime <= asOf. 넉넉히 period + 10개 범위를 조회합니다.
        Instant from = asOf.minus(barLength.multipliedBy(period + 10L));
        List<Candle> closed = candleRepository
                .findBySymbolAndTimeframeAndOpenTimeBetween(baseSymbol, props.getRegimeTimeframe(), from, asOf)
                .stream()
                .filter(c -> !c.getCloseTime().isAfter(asOf))
                .toList();

        boolean bullish;
        if (closed.size() < period) {
            if (!warnedMissingData) {
                log.warn("장기 추세 필터: {} {} 캔들이 {}개뿐이라 SMA{}를 계산할 수 없습니다. 데이터가 채워질 때까지 진입을 막습니다. (asOf={})",
                        baseSymbol, props.getRegimeTimeframe(), closed.size(), period, asOf);
                warnedMissingData = true;
            }
            bullish = false;
        } else {
            List<Candle> window = closed.subList(closed.size() - period, closed.size());
            BigDecimal sum = window.stream().map(Candle::getClose).reduce(BigDecimal.ZERO, BigDecimal::add);
            BigDecimal sma = sum.divide(BigDecimal.valueOf(period), 8, RoundingMode.HALF_UP);
            BigDecimal lastClose = window.get(window.size() - 1).getClose();
            bullish = lastClose.compareTo(sma) > 0;
            log.debug("장기 추세 필터 [{}]: {} 종가 {} vs SMA{} {} → {}",
                    baseSymbol, props.getRegimeTimeframe(), lastClose, period, sma, bullish ? "상승 국면" : "하락 국면");
        }

        // 다음 상위 봉이 마감될 때까지 결과가 같으므로 캐시합니다.
        Instant validUntil = nextBoundary(asOf, barLength);
        cache.put(baseSymbol, new CachedDecision(validUntil, bullish));
        return bullish;
    }

    /** asOf 다음의 상위 봉 경계(UTC 기준). 경계 시각 '포함' 이후부터 새로 판단합니다. */
    private static Instant nextBoundary(Instant asOf, Duration barLength) {
        long len = barLength.toMillis();
        long epoch = asOf.truncatedTo(ChronoUnit.MILLIS).toEpochMilli();
        return Instant.ofEpochMilli((epoch / len + 1) * len);
    }
}
