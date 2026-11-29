package com.biner.spot.domain;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;

/**
 * 추세추종 판단 규칙: 마지막 (마감된) 종가가 최근 period 개 종가의 단순이동평균보다 크면 상승 추세.
 * 백테스트(StrategyEngine 의 trend 모드, ta4j SMA)와 같은 계산입니다.
 */
public final class TrendRule {

    private TrendRule() {
    }

    /**
     * @param closesOldestFirst 마감된 종가 목록 (오래된 것부터)
     * @param period            SMA 기간
     * @throws IllegalArgumentException 종가가 period 개보다 적을 때
     */
    public static boolean isAboveSma(List<BigDecimal> closesOldestFirst, int period) {
        if (period <= 0 || closesOldestFirst.size() < period) {
            throw new IllegalArgumentException("SMA" + period + " 계산에 종가가 부족합니다: " + closesOldestFirst.size() + "개");
        }
        return closesOldestFirst.get(closesOldestFirst.size() - 1).compareTo(sma(closesOldestFirst, period)) > 0;
    }

    public static BigDecimal sma(List<BigDecimal> closesOldestFirst, int period) {
        List<BigDecimal> window = closesOldestFirst.subList(closesOldestFirst.size() - period, closesOldestFirst.size());
        BigDecimal sum = window.stream().reduce(BigDecimal.ZERO, BigDecimal::add);
        return sum.divide(BigDecimal.valueOf(period), MathContext.DECIMAL64);
    }
}
