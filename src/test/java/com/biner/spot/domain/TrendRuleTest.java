package com.biner.spot.domain;

import org.junit.jupiter.api.Test;
import org.ta4j.core.BaseBarSeries;
import org.ta4j.core.indicators.SMAIndicator;
import org.ta4j.core.indicators.helpers.ClosePriceIndicator;

import java.math.BigDecimal;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TrendRuleTest {

    private static List<BigDecimal> prices(double... values) {
        List<BigDecimal> list = new ArrayList<>();
        for (double v : values) {
            list.add(BigDecimal.valueOf(v));
        }
        return list;
    }

    @Test
    void 마지막_종가가_SMA보다_크면_상승() {
        assertThat(TrendRule.isAboveSma(prices(1, 2, 3, 10), 3)).isTrue(); // SMA3 = 5
    }

    @Test
    void 마지막_종가가_SMA보다_작거나_같으면_상승_아님() {
        assertThat(TrendRule.isAboveSma(prices(10, 9, 8, 1), 3)).isFalse();
        assertThat(TrendRule.isAboveSma(prices(5, 5, 5), 3)).isFalse(); // 같으면 진입하지 않음 (백테스트와 동일)
    }

    @Test
    void 종가가_부족하면_예외() {
        assertThatThrownBy(() -> TrendRule.isAboveSma(prices(1, 2), 3)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void 백테스트의_ta4j_SMA와_같은_값을_낸다() {
        Random random = new Random(7);
        BaseBarSeries series = new BaseBarSeries("t");
        List<BigDecimal> closes = new ArrayList<>();
        ZonedDateTime t = ZonedDateTime.of(2024, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC);
        double price = 40000;
        for (int i = 0; i < 300; i++) {
            price *= 1 + (random.nextDouble() - 0.5) * 0.06;
            BigDecimal close = BigDecimal.valueOf(price).setScale(2, java.math.RoundingMode.HALF_UP);
            closes.add(close);
            t = t.plusDays(1);
            series.addBar(t, close, close, close, close, 1);
            if (closes.size() >= 100) {
                SMAIndicator sma = new SMAIndicator(new ClosePriceIndicator(series), 100);
                boolean ta4j = series.getLastBar().getClosePrice().isGreaterThan(sma.getValue(series.getEndIndex()));
                assertThat(TrendRule.isAboveSma(closes, 100)).as("day %d", i).isEqualTo(ta4j);
            }
        }
    }
}
