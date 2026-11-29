package com.biner.common.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

@Component
@ConfigurationProperties(prefix = "trading")
@Getter
@Setter
public class TradingProperties {

    private RiskManagement riskManagement = new RiskManagement();
    private Ichimoku ichimoku = new Ichimoku();
    private Macd macd = new Macd();
    private Rsi rsi = new Rsi();
    private Bollinger bollinger = new Bollinger();
    private Dca dca = new Dca();
    private General general = new General();
    private Strategy strategy = new Strategy();

    @Getter
    @Setter
    public static class RiskManagement {
        private BigDecimal stopLossPercent = new BigDecimal("0.02");
        private BigDecimal takeProfitPercent = new BigDecimal("0.04");
    }

    @Getter
    @Setter
    public static class Ichimoku {
        private int tenkanSenPeriod = 9;
        private int kijunSenPeriod = 26;
    }

    @Getter
    @Setter
    public static class Macd {
        private int shortBarCount = 12;
        private int longBarCount = 26;
        private int signalLineCount = 9;
    }

    @Getter
    @Setter
    public static class Rsi {
        private int barCount = 14;
        private double oversoldThreshold = 45.0;
        private double overboughtThreshold = 70.0;
    }

    @Getter
    @Setter
    public static class Bollinger {
        private int barCount = 20;
        private double deviationMultiplier = 2.0;
    }

    @Getter
    @Setter
    public static class Dca {
        private boolean enabled = false; // 물타기 사용 여부
        private BigDecimal baseEntryPercent = new BigDecimal("0.20");
        private BigDecimal dcaDropPercent = new BigDecimal("0.015");
        private int maxCount = 4;
    }

    @Getter
    @Setter
    public static class General {
        private int maxBarCount = 200;
        private int leverage = 1; // 레버리지 배율 (기본값 1)
        private String symbol = "BTCUSDT"; // 실시간 매매 대상 심볼
        private int priceScale = 1;    // 가격 소수점 자리수 (BTCUSDT 선물 tickSize 0.1)
        private int quantityScale = 3; // 수량 소수점 자리수 (BTCUSDT 선물 stepSize 0.001)
    }

    /**
     * 전략 조건별 사용 여부. 코드 수정 없이 application.yml에서 켜고 끌 수 있습니다.
     */
    @Getter
    @Setter
    public static class Strategy {
        // 전략 종류: dip(추세 중 눌림목 매수, 기존) / trend(종가 > SMA면 보유, 아래면 청산하는 추세추종)
        // trend 는 아직 백테스트 전용입니다. (실거래 보호 주문의 고정 익절이 추세추종과 맞지 않음)
        private String strategyType = "dip";
        private int trendSmaPeriod = 50;                            // trend: 기준 SMA 기간 (매매 시간봉 기준)
        private BigDecimal trendEntryPercent = new BigDecimal("0.5"); // trend: 진입 시 잔고 대비 증거금 비중
        // 진입 방식: indicator(지표 전략) / random(무작위 진입, 비교 기준선용)
        private String entryMode = "indicator";
        private double randomEntryProbability = 0.01; // random 모드: 무포지션 봉마다 진입할 확률
        private long randomSeed = 42L;                 // random 모드: 재현용 시드
        private int minEntryScore = 2; // 진입 선택조건(골든크로스·RSI과매도·BB하단) 중 최소 충족 개수 (1~3)
        private boolean longTermSmaFilterEnabled = true; // 진입 시 종가 > 장기 SMA 필터
        private int longTermSmaPeriod = 200;
        // 장기 추세(시장 국면) 필터: 상위 시간봉의 마감된 종가 > SMA(N) 일 때만 진입 (RegimeFilter)
        private boolean regimeFilterEnabled = false;
        private String regimeTimeframe = "1d";
        private int regimeSmaPeriod = 200;
        private boolean bollingerTakeProfitEnabled = true; // 익절: BB 상단 밖에서 복귀
        private boolean rsiTakeProfitEnabled = false;      // 익절: RSI 과매수 이탈
        private boolean macdStopLossEnabled = false;       // 손절: MACD 데드크로스
        private boolean kijunStopLossEnabled = false;      // 손절: 기준선 하향 이탈
    }
}