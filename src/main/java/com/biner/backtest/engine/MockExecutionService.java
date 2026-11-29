package com.biner.backtest.engine;

import com.biner.common.config.TradingProperties;
import com.biner.market.event.CandleClosedEvent;
import com.biner.order.domain.Position;
import com.biner.strategy.domain.TradeSignal;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;

/**
 * [재작성] 백테스트 시 가상 주문을 처리하고 자산을 관리하는 모의 체결 서비스입니다.
 * 오직 StrategyEngine이 발행하는 TradeSignal에만 반응하며, 스스로 판단하지 않습니다.
 */
@Slf4j
@Service
@Profile("backtest") // 백테스트 프로필에서만 활성화
@Getter
@RequiredArgsConstructor
public class MockExecutionService {

    private final TradingProperties tradingProperties;

    // --- 설정 값 ---
    private final BigDecimal initialBalance = new BigDecimal("10000.00");
    // 체결 1회(진입 또는 청산)당 비용. 지정가(메이커) 가정 등을 실험할 수 있도록 설정으로 뺐습니다.
    @Value("${backtest.fee-rate:0.0004}")
    private BigDecimal feeRate;
    @Value("${backtest.slippage-rate:0.0005}")
    private BigDecimal slippageRate;

    // 신규 진입 주문 방식. market: 신호 봉 종가에 시장가 체결 / limit: 지정가(메이커)로 걸어두고 다음 봉부터 체결 판정
    @Value("${backtest.entry-order-type:market}")
    private String entryOrderType;
    // 지정가 = 신호 봉 종가 x (1 - offset). 예: 0.001 이면 0.1% 아래에 겁니다.
    @Value("${backtest.limit-offset:0.001}")
    private BigDecimal limitOffset;
    // 이 봉 수 안에 체결되지 않으면 주문을 취소합니다.
    @Value("${backtest.limit-expiry-bars:3}")
    private int limitExpiryBars;
    // 지정가(메이커) 체결 수수료. 슬리피지는 없습니다.
    @Value("${backtest.maker-fee-rate:0.0002}")
    private BigDecimal makerFeeRate;

    // --- 상태 변수 ---
    private BigDecimal currentBalance;
    private Position currentPosition;
    private int dcaCount;
    // 체결 대기 중인 지정가 진입 주문 (없으면 null)
    private PendingLimitEntry pendingEntry;

    // --- 지정가 통계 ---
    private int entryOrderCount;   // 받아들인 신규 진입 주문 수 (시장가 포함)
    private int limitFilledCount;
    private int limitExpiredCount;

    // 시장: futures(선물, 펀딩비 차감) / spot(현물, 펀딩비 없음). 수수료는 fee-rate 로 따로 지정합니다.
    @Value("${backtest.market:futures}")
    private String market;
    @Value("${backtest.funding-symbol:BTCUSDT}")
    private String fundingSymbol;
    // 펀딩 기록이 없는 기간(2019-09 이전)에 쓸 8시간당 펀딩비. 바이낸스 기본값 0.01%.
    @Value("${backtest.default-funding-rate:0.0001}")
    private BigDecimal defaultFundingRate;

    private final JdbcTemplate jdbcTemplate;
    private NavigableMap<Instant, BigDecimal> fundingRateCache;
    private BigDecimal totalFunding;
    // 단순 보유 비교용
    private BigDecimal buyHoldFirst;
    private BigDecimal buyHoldLast;
    private BigDecimal buyHoldPeak;
    private BigDecimal buyHoldMaxDrawdown;

    private record PendingLimitEntry(TradeSignal signal, BigDecimal limitPrice, int barsLeft) {}

    // --- 통계 변수 ---
    private int tradeCount;
    private int winCount;
    private BigDecimal totalFees;
    private BigDecimal grossPnl; // 수수료 차감 전 손익 합계 (슬리피지는 포함)
    // 청산 사유별 [횟수, 손익 합계(수수료 제외)]
    private final Map<String, BigDecimal[]> exitStats = new TreeMap<>();
    private BigDecimal peakBalance;
    private BigDecimal maxDrawdown;

    public Optional<Position> getCurrentPosition() {
        return Optional.ofNullable(currentPosition);
    }

    public int getDcaCount() {
        return this.dcaCount;
    }

    public void reset() {
        currentBalance = initialBalance;
        currentPosition = null;
        dcaCount = 0;
        pendingEntry = null;
        entryOrderCount = 0;
        limitFilledCount = 0;
        limitExpiredCount = 0;
        tradeCount = 0;
        winCount = 0;
        totalFees = BigDecimal.ZERO;
        grossPnl = BigDecimal.ZERO;
        exitStats.clear();
        totalFunding = BigDecimal.ZERO;
        buyHoldFirst = null;
        buyHoldLast = null;
        buyHoldPeak = null;
        buyHoldMaxDrawdown = BigDecimal.ZERO;
        peakBalance = initialBalance;
        maxDrawdown = BigDecimal.ZERO;
        log.info("백테스트 상태가 초기화되었습니다. 시작 잔고: ${}", initialBalance);
    }

    /**
     * StrategyEngine이 발행한 매매 신호를 받아 가상 주문을 처리합니다.
     * 실제 운영의 PositionService와 OrderExecutionService의 역할을 흉내 냅니다.
     */
    @EventListener
    public void handleTradeSignal(TradeSignal signal) {
        if (!signal.symbol().contains("BACKTEST")) {
            return; // 백테스트용 신호가 아니면 무시
        }

        // 청산 신호 처리
        if (signal.type() == TradeSignal.SignalType.CLOSE_LONG || signal.type() == TradeSignal.SignalType.CLOSE_SHORT) {
            if (currentPosition != null) {
                log.debug("[가상] OCO 주문 취소 로직을 건너뜁니다 (해당 없음).");
                closePosition(signal.price(), signal.reason());
            }
        }
        // 진입 또는 물타기 신호 처리
        else {
            // 물타기 시나리오
            if (currentPosition != null && currentPosition.getSide().toString().equals(signal.type().toString())) {
                log.debug("[가상] DCA를 위한 OCO 주문 취소 로직을 건너뜁니다 (해당 없음).");
                handleDca(signal);
            }
            // 신규 진입 시나리오 (이미 대기 중인 지정가 주문이 있으면 새 신호는 무시)
            else if (currentPosition == null && pendingEntry == null) {
                entryOrderCount++;
                if (isLimitEntry()) {
                    BigDecimal limitPrice = signal.type() == TradeSignal.SignalType.LONG
                            ? signal.price().multiply(BigDecimal.ONE.subtract(limitOffset))
                            : signal.price().multiply(BigDecimal.ONE.add(limitOffset));
                    pendingEntry = new PendingLimitEntry(signal, limitPrice, limitExpiryBars);
                    log.debug("📝 [가상 지정가 진입 주문] 방향: {}, 지정가: {}, 유효: {}봉", signal.type(), limitPrice, limitExpiryBars);
                } else {
                    openPosition(signal, applySlippage(signal.price(), signal.type()), feeRate);
                }
            }
        }
    }

    /**
     * 대기 중인 지정가 진입 주문의 체결 여부를 판정합니다.
     * StrategyEngine보다 먼저 실행되어야 하므로 가장 높은 우선순위로 등록합니다.
     * 그래야 체결된 봉에서 바로 손절/익절 판정이 이어집니다.
     *
     * 체결 판정은 보수적으로 합니다: 저가가 지정가를 '뚫고' 내려가야(low < 지정가) 체결로 봅니다.
     * 지정가에 딱 닿기만 한 경우는 대기열 뒤에 있어서 체결되지 않았을 수 있기 때문입니다.
     * 시가가 이미 지정가보다 유리하면(갭) 시가에 체결합니다.
     */
    @EventListener
    @Order(Ordered.HIGHEST_PRECEDENCE)
    public void onCandleClosed(CandleClosedEvent candle) {
        if (!candle.symbol().contains("BACKTEST")) {
            return;
        }
        trackBuyAndHold(candle.close());
        // 이 봉 동안 보유한 포지션의 펀딩비 (청산 신호보다 먼저 정산)
        chargeFunding(candle);
        fillPendingEntry(candle);
        // 보유 중 평가손익까지 포함한 자산으로 MDD를 계산합니다. (청산 시점만 보면 보유 중 낙폭이 빠짐)
        updateDrawdown(equityAt(candle.close()));
    }

    private void fillPendingEntry(CandleClosedEvent candle) {
        if (pendingEntry == null) {
            return;
        }
        TradeSignal signal = pendingEntry.signal();
        BigDecimal limitPrice = pendingEntry.limitPrice();
        boolean isLong = signal.type() == TradeSignal.SignalType.LONG;
        boolean filled = isLong ? candle.low().compareTo(limitPrice) < 0 : candle.high().compareTo(limitPrice) > 0;

        if (filled) {
            BigDecimal fillPrice = isLong ? candle.open().min(limitPrice) : candle.open().max(limitPrice);
            pendingEntry = null;
            limitFilledCount++;
            openPosition(signal, fillPrice, makerFeeRate);
            return;
        }

        int barsLeft = pendingEntry.barsLeft() - 1;
        if (barsLeft <= 0) {
            log.debug("⌛ [가상 지정가 주문 만료] 지정가: {} 미체결로 취소", limitPrice);
            pendingEntry = null;
            limitExpiredCount++;
        } else {
            pendingEntry = new PendingLimitEntry(signal, limitPrice, barsLeft);
        }
    }

    /**
     * 선물 보유 비용: 봉 구간 (openTime, closeTime] 안의 펀딩 정산마다 명목가 x 펀딩비를 냅니다(롱 기준, 음수면 받음).
     * 펀딩 기록이 시작되기 전 구간은 default-funding-rate 를 8시간마다 적용합니다.
     */
    private void chargeFunding(CandleClosedEvent candle) {
        if (currentPosition == null || !"futures".equalsIgnoreCase(market)) {
            return;
        }
        NavigableMap<Instant, BigDecimal> rates = fundingRates();
        BigDecimal rateSum = BigDecimal.ZERO;
        for (BigDecimal r : rates.subMap(candle.openTime(), false, candle.closeTime(), true).values()) {
            rateSum = rateSum.add(r);
        }
        // 기록 시작 전 구간: 00/08/16시 UTC 정산을 기본 펀딩비로 채웁니다.
        Instant firstRecord = rates.isEmpty() ? Instant.MAX : rates.firstKey().minus(Duration.ofHours(1));
        long eightHours = Duration.ofHours(8).toMillis();
        for (long t = (candle.openTime().toEpochMilli() / eightHours + 1) * eightHours;
             t <= candle.closeTime().toEpochMilli(); t += eightHours) {
            if (Instant.ofEpochMilli(t).isBefore(firstRecord)) {
                rateSum = rateSum.add(defaultFundingRate);
            }
        }
        if (rateSum.signum() == 0) {
            return;
        }
        BigDecimal notional = currentPosition.getAmount().multiply(candle.close());
        BigDecimal payment = notional.multiply(rateSum);
        if (currentPosition.getSide() == Position.PositionSide.SHORT) {
            payment = payment.negate();
        }
        currentBalance = currentBalance.subtract(payment);
        totalFunding = totalFunding.add(payment);
    }

    private NavigableMap<Instant, BigDecimal> fundingRates() {
        if (fundingRateCache == null) {
            fundingRateCache = new TreeMap<>();
            jdbcTemplate.query("SELECT funding_time, funding_rate FROM funding_rates WHERE symbol = ? ORDER BY funding_time",
                    rs -> { fundingRateCache.put(rs.getTimestamp(1).toInstant(), rs.getBigDecimal(2)); },
                    fundingSymbol);
            log.info("펀딩비 기록 {}개를 불러왔습니다. ({})", fundingRateCache.size(), fundingSymbol);
        }
        return fundingRateCache;
    }

    private BigDecimal equityAt(BigDecimal price) {
        if (currentPosition == null) {
            return currentBalance;
        }
        BigDecimal diff = price.subtract(currentPosition.getEntryPrice());
        if (currentPosition.getSide() == Position.PositionSide.SHORT) {
            diff = diff.negate();
        }
        return currentBalance.add(diff.multiply(currentPosition.getAmount()));
    }

    /** 비교 기준: 평가 기간 첫 봉 종가에 사서 끝까지 들고 있었을 때 (비용 제외) */
    private void trackBuyAndHold(BigDecimal close) {
        if (buyHoldFirst == null) {
            buyHoldFirst = close;
            buyHoldPeak = close;
        }
        buyHoldLast = close;
        if (close.compareTo(buyHoldPeak) > 0) {
            buyHoldPeak = close;
        } else {
            BigDecimal dd = buyHoldPeak.subtract(close).divide(buyHoldPeak, 4, RoundingMode.HALF_UP);
            if (dd.compareTo(buyHoldMaxDrawdown) > 0) {
                buyHoldMaxDrawdown = dd;
            }
        }
    }

    /** 백테스트 종료 시 열린 포지션을 마지막 종가에 시장가로 정리합니다. (안 하면 보유 중 손익이 결과에서 빠짐) */
    public void closeOpenPositionAtEnd() {
        pendingEntry = null;
        if (currentPosition != null && buyHoldLast != null) {
            closePosition(buyHoldLast, "기간 종료 정리");
        }
    }

    private boolean isLimitEntry() {
        return "limit".equalsIgnoreCase(entryOrderType);
    }

    private void openPosition(TradeSignal signal, BigDecimal executionPrice, BigDecimal entryFeeRate) {
        // 증거금 = 잔고 x 비중, 포지션 규모 = 증거금 x 레버리지 (실매매 PositionService와 같은 방식)
        BigDecimal positionValue = currentBalance.multiply(signal.amount()).multiply(leverage());
        BigDecimal fee = positionValue.multiply(entryFeeRate);
        currentBalance = currentBalance.subtract(fee);
        totalFees = totalFees.add(fee);

        Position.PositionSide side = (signal.type() == TradeSignal.SignalType.LONG) ? Position.PositionSide.LONG : Position.PositionSide.SHORT;
        BigDecimal coinAmount = positionValue.divide(executionPrice, 8, RoundingMode.HALF_UP);

        currentPosition = Position.builder()
                .symbol(signal.symbol())
                .side(side)
                .entryPrice(executionPrice)
                .amount(coinAmount)
                .leverage(tradingProperties.getGeneral().getLeverage())
                .dcaCount(1)
                .build();
        dcaCount = 1;
        log.info("🟢 [가상 신규 진입] 방향: {}, 체결가: {}, 수량: {}", side, executionPrice, coinAmount);
    }

    private void handleDca(TradeSignal signal) {
        if (dcaCount >= tradingProperties.getDca().getMaxCount()) {
            return;
        }

        BigDecimal executionPrice = applySlippage(signal.price(), signal.type());
        // [버그 수정] tradingProperties가 아닌, StrategyEngine이 계산해준 signal.amount()를 사용합니다.
        BigDecimal positionValue = currentBalance.multiply(signal.amount()).multiply(leverage());
        BigDecimal fee = positionValue.multiply(feeRate);
        currentBalance = currentBalance.subtract(fee);
        totalFees = totalFees.add(fee);

        BigDecimal addedCoinAmount = positionValue.divide(executionPrice, 8, RoundingMode.HALF_UP);

        BigDecimal oldTotalValue = currentPosition.getEntryPrice().multiply(currentPosition.getAmount());
        BigDecimal newTotalValue = executionPrice.multiply(addedCoinAmount);
        BigDecimal totalAmount = currentPosition.getAmount().add(addedCoinAmount);
        BigDecimal newAvgPrice = oldTotalValue.add(newTotalValue).divide(totalAmount, 8, RoundingMode.HALF_UP);

        dcaCount++;
        currentPosition.updateDca(newAvgPrice, totalAmount, dcaCount, tradingProperties.getDca().getMaxCount());
        log.info("💧 [가상 DCA {}/{}] 물타기 체결. 체결가: {}, 새 평균단가: {}, 총 수량: {}",
                dcaCount, tradingProperties.getDca().getMaxCount(), executionPrice.setScale(2, RoundingMode.HALF_UP), newAvgPrice.setScale(2, RoundingMode.HALF_UP), totalAmount);
    }

    private void closePosition(BigDecimal price, String reason) {
        BigDecimal executionPrice = applySlippage(price, (currentPosition.getSide() == Position.PositionSide.LONG) ? TradeSignal.SignalType.CLOSE_LONG : TradeSignal.SignalType.CLOSE_SHORT);
        BigDecimal entryPrice = currentPosition.getEntryPrice();
        BigDecimal amount = currentPosition.getAmount();

        BigDecimal pnl = (currentPosition.getSide() == Position.PositionSide.LONG)
                ? executionPrice.subtract(entryPrice).multiply(amount)
                : entryPrice.subtract(executionPrice).multiply(amount);

        BigDecimal fee = executionPrice.multiply(amount).multiply(feeRate);
        currentBalance = currentBalance.add(pnl).subtract(fee);
        tradeCount++;
        totalFees = totalFees.add(fee);
        grossPnl = grossPnl.add(pnl);
        BigDecimal[] stat = exitStats.computeIfAbsent(reason, k -> new BigDecimal[]{BigDecimal.ZERO, BigDecimal.ZERO});
        stat[0] = stat[0].add(BigDecimal.ONE);
        stat[1] = stat[1].add(pnl);

        if (pnl.compareTo(BigDecimal.ZERO) > 0) {
            winCount++;
        }

        updateDrawdown(currentBalance);

        log.info("🔴 [가상 포지션 종료 - {}] 청산가: {}, 손익: ${}, 남은 잔고: ${}",
                reason, executionPrice, pnl.setScale(2, RoundingMode.HALF_UP), currentBalance.setScale(2, RoundingMode.HALF_UP));

        currentPosition = null;
        dcaCount = 0;
    }

    private BigDecimal leverage() {
        return BigDecimal.valueOf(tradingProperties.getGeneral().getLeverage());
    }

    private BigDecimal applySlippage(BigDecimal price, TradeSignal.SignalType type) {
        BigDecimal slippageFactor = (type == TradeSignal.SignalType.LONG)
                ? BigDecimal.ONE.add(slippageRate)
                : BigDecimal.ONE.subtract(slippageRate);
        return price.multiply(slippageFactor);
    }

    private void updateDrawdown(BigDecimal equity) {
        if (equity.compareTo(peakBalance) > 0) {
            peakBalance = equity;
        } else {
            BigDecimal drawdown = peakBalance.subtract(equity).divide(peakBalance, 4, RoundingMode.HALF_UP);
            if (drawdown.compareTo(maxDrawdown) > 0) {
                maxDrawdown = drawdown;
            }
        }
    }

    public void printReport() {
        BigDecimal roi = currentBalance.subtract(initialBalance)
                .divide(initialBalance, 4, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"));
        double winRate = tradeCount > 0 ? (double) winCount / tradeCount * 100 : 0.0;

        System.out.println("\n==================================================");
        System.out.println("📊 백테스트 결과 리포트");
        System.out.println("==================================================");
        System.out.println("💰 초기 자본금      : $" + initialBalance);
        System.out.println("⚙️ 레버리지         : " + tradingProperties.getGeneral().getLeverage() + "x");
        System.out.println("⚙️ 수수료/슬리피지   : " + feeRate.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString() + "% / "
                + slippageRate.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString() + "% (시장가 체결 1회당)");
        if (isLimitEntry()) {
            System.out.println("📝 진입 방식        : 지정가 (종가 대비 -" + limitOffset.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString()
                    + "%, " + limitExpiryBars + "봉 유효, 메이커 수수료 " + makerFeeRate.multiply(new BigDecimal("100")).stripTrailingZeros().toPlainString() + "%)");
            double fillRate = entryOrderCount > 0 ? 100.0 * limitFilledCount / entryOrderCount : 0.0;
            System.out.println("📝 지정가 체결률     : " + limitFilledCount + "/" + entryOrderCount + " (" + String.format("%.1f", fillRate) + "%), 만료 " + limitExpiredCount);
        } else {
            System.out.println("📝 진입 방식        : 시장가");
        }
        System.out.println("💵 최종 잔고        : $" + currentBalance.setScale(2, RoundingMode.HALF_UP));
        System.out.println("📈 총 투자수익률(ROI) : " + roi.setScale(2, RoundingMode.HALF_UP) + "%");
        System.out.println("📉 최대 낙폭(MDD)    : " + maxDrawdown.multiply(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP) + "%");
        System.out.println("✅ 승률             : " + String.format("%.2f", winRate) + "%");
        System.out.println("🔄 총 거래 횟수     : " + tradeCount);
        System.out.println("💸 수수료 합계       : $" + totalFees.setScale(2, RoundingMode.HALF_UP));
        System.out.println("--- 청산 사유별 (손익은 수수료 제외) ---");
        // 기계가 읽는 요약: ROI% | MDD% | 승률% | 거래수 | 수수료 | 수수료 전 손익
        System.out.println("RESULT|" + roi.setScale(4, RoundingMode.HALF_UP) + "|"
                + maxDrawdown.multiply(new BigDecimal("100")).setScale(4, RoundingMode.HALF_UP) + "|"
                + String.format("%.4f", winRate) + "|" + tradeCount + "|"
                + totalFees.setScale(4, RoundingMode.HALF_UP) + "|" + grossPnl.setScale(4, RoundingMode.HALF_UP));
        System.out.println("🏦 시장 / 펀딩비 합계 : " + market + " / $" + totalFunding.setScale(2, RoundingMode.HALF_UP));
        BigDecimal buyHoldRoi = buyHoldFirst == null ? BigDecimal.ZERO
                : buyHoldLast.subtract(buyHoldFirst).divide(buyHoldFirst, 6, RoundingMode.HALF_UP).multiply(new BigDecimal("100"));
        System.out.println("📌 단순 보유 (비교)   : " + buyHoldRoi.setScale(2, RoundingMode.HALF_UP) + "%, MDD "
                + buyHoldMaxDrawdown.multiply(new BigDecimal("100")).setScale(2, RoundingMode.HALF_UP) + "%");
        // 기계가 읽는 요약: 펀딩비 합계 / 단순 보유 수익률% | 단순 보유 MDD%
        System.out.println("FUNDING|" + totalFunding.setScale(4, RoundingMode.HALF_UP));
        System.out.println("BUYHOLD|" + buyHoldRoi.setScale(4, RoundingMode.HALF_UP) + "|"
                + buyHoldMaxDrawdown.multiply(new BigDecimal("100")).setScale(4, RoundingMode.HALF_UP));
        // 기계가 읽는 요약: 진입 주문 수 | 지정가 체결 | 지정가 만료
        System.out.println("ENTRIES|" + entryOrderCount + "|" + limitFilledCount + "|" + limitExpiredCount);
        exitStats.forEach((reason, stat) -> System.out.println(
                "EXIT|" + reason + "|" + stat[0].intValue() + "|" + stat[1].setScale(2, RoundingMode.HALF_UP)));
        System.out.println("==================================================\n");
    }
}