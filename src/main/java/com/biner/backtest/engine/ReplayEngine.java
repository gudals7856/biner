package com.biner.backtest.engine;

import com.biner.market.domain.Candle;
import com.biner.market.event.CandleClosedEvent;
import com.biner.market.repository.CandleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;

/**
 * 과거의 시장 데이터(Candle)를 불러와서, 마치 현재 실시간으로 발생하는 것처럼
 * 이벤트를 차례대로 발생시켜주는 백테스트(모의 투자) 엔진 클래스입니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ReplayEngine {

    private final CandleRepository candleRepository;
    private final ApplicationEventPublisher eventPublisher;

    /**
     * 지정된 기간의 과거 데이터를 사용하여 백테스트를 실행합니다.
     *
     * @param symbol    백테스트할 코인 심볼 (예: "BTCUSDT")
     * @param timeframe 백테스트할 시간봉 (예: "1m", "5m")
     * @param start     백테스트 시작 시간
     * @param end       백테스트 종료 시간
     */
    public void runBacktest(String symbol, String timeframe, Instant start, Instant end) {
        runBacktest(symbol, timeframe, start, start, end, () -> {});
    }

    /**
     * 워밍업 구간을 포함해 리플레이합니다.
     * warmupStart ~ start 구간의 캔들은 지표 계산용으로만 흘려보내고, start 에 도달하는 순간 onStart 를 호출합니다.
     * (onStart 에서 모의 계좌를 초기화하면, 워밍업 중의 거래는 결과에 포함되지 않습니다)
     */
    public void runBacktest(String symbol, String timeframe, Instant warmupStart, Instant start, Instant end, Runnable onStart) {
        String backtestSymbol = symbol + "_BACKTEST";
        log.info("{} ({}) 코인의 백테스트 시작. 기간: {} ~ {} (워밍업 시작: {})", backtestSymbol, timeframe, start, end, warmupStart);

        // 1. 지정된 기간 동안의 캔들 데이터를 DB에서 가져옵니다.
        List<Candle> historicalCandles = candleRepository.findBySymbolAndTimeframeAndOpenTimeBetween(symbol, timeframe, warmupStart, end);
        log.info("백테스트를 위해 {} 개의 캔들 데이터를 불러왔습니다.", historicalCandles.size());

        // 2. 불러온 캔들 데이터를 하나씩 순회하며 이벤트를 발행합니다.
        boolean started = false;
        for (Candle candle : historicalCandles) {
            if (!started && !candle.getOpenTime().isBefore(start)) {
                onStart.run();
                started = true;
            }
            CandleClosedEvent event = new CandleClosedEvent(
                backtestSymbol, // 백테스트용 심볼을 사용
                candle.getOpenTime(),
                candle.getCloseTime(),
                candle.getOpen(),
                candle.getHigh(),
                candle.getLow(),
                candle.getClose(),
                candle.getVolume(),
                candle.getTimeframe()
            );
            
            // 3. 이벤트를 발행하여 StrategyEngine이 수신하도록 합니다.
            eventPublisher.publishEvent(event);
        }
        
        log.info("{} 코인의 백테스트 리플레이가 모두 완료되었습니다.", backtestSymbol);
    }
}