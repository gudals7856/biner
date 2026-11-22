package com.biner.strategy.indicator.bollinger;

import com.biner.market.event.CandleClosedEvent;
import org.ta4j.core.BarSeries;
import org.ta4j.core.indicators.SMAIndicator;
import org.ta4j.core.indicators.bollinger.BollingerBandsLowerIndicator;
import org.ta4j.core.indicators.bollinger.BollingerBandsMiddleIndicator;
import org.ta4j.core.indicators.helpers.ClosePriceIndicator;
import org.ta4j.core.indicators.statistics.StandardDeviationIndicator;
import org.ta4j.core.num.Num;

import java.math.BigDecimal;

/**
 * 전용 구현이 없는 시간봉(1h, 4h 등)에서 쓰는 볼린저 밴드 하단 터치 전략입니다.
 * 기간과 표준편차 승수는 설정값(trading.bollinger)을 따릅니다.
 */
public class ConfiguredBollingerStrategy implements BollingerTouchStrategy {

  private final String interval;
  private final BollingerBandsLowerIndicator bbLower;

  public ConfiguredBollingerStrategy(BarSeries series, String interval, int barCount, double deviationMultiplier) {
    this.interval = interval;
    ClosePriceIndicator closePrice = new ClosePriceIndicator(series);
    BollingerBandsMiddleIndicator bbMiddle = new BollingerBandsMiddleIndicator(new SMAIndicator(closePrice, barCount));
    StandardDeviationIndicator sd = new StandardDeviationIndicator(closePrice, barCount);
    this.bbLower = new BollingerBandsLowerIndicator(bbMiddle, sd, series.numOf(deviationMultiplier));
  }

  @Override
  public boolean isTouched(BarSeries series, CandleClosedEvent currentCandle) {
    Num lowerBandNum = bbLower.getValue(series.getEndIndex());
    BigDecimal lowerBandValue = new BigDecimal(lowerBandNum.toString());
    return currentCandle.close().compareTo(lowerBandValue) <= 0 || currentCandle.low().compareTo(lowerBandValue) <= 0;
  }

  @Override
  public String getSupportedInterval() {
    return interval;
  }
}
