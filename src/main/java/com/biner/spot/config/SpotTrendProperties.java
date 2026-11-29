package com.biner.spot.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;

/**
 * 현물 일봉 추세추종 설정 (spot 프로필에서 사용).
 * 백테스트 검증 설정: 현물, 일봉 SMA100, 투입 비중 50%.
 */
@Component
@ConfigurationProperties(prefix = "spot-trend")
@Getter
@Setter
public class SpotTrendProperties {
    private String symbol = "BTCUSDT";
    private String baseAsset = "BTC";
    private String quoteAsset = "USDT";
    private int smaPeriod = 100;
    /** 진입 시 사용할 비중: 그 시점 USDT 가용 잔고 x allocation */
    private BigDecimal allocation = new BigDecimal("0.5");
    /** true 면 주문을 보내지 않고 판단만 기록·알림합니다. 처음에는 반드시 true 로 운영해 보세요. */
    private boolean dryRun = true;
    /** 수수료를 BNB 로 내지 않을 때 체결 수량에서 빠지는 수수료율 추정치 (거래소 응답에 수수료가 없을 때만 사용) */
    private BigDecimal estimatedFeeRate = new BigDecimal("0.001");

    /**
     * 추세 판단용 일봉을 받을 주소 (공개 API, 키 불필요). 주문을 testnet 으로 보내더라도 판단은 운영 시세로 합니다.
     * testnet 은 데이터가 주기적으로 초기화돼 일봉이 SMA 기간만큼 쌓여 있지 않습니다.
     */
    private String marketDataUrl = "https://api.binance.com";

    /**
     * [testnet 전용 테스트] bullish / bearish 로 지정하면 SMA 판단 결과 대신 이 값을 씁니다. (나머지 주문 흐름은 그대로)
     * 주문 주소(api.url)가 testnet 이 아니면 시작을 거부합니다.
     */
    private String testForceTrend = "";

    public boolean isTestnet() {
        return api.getUrl().contains("testnet.binance.vision");
    }

    private Api api = new Api();

    @Getter
    @Setter
    public static class Api {
        /** testnet: https://testnet.binance.vision / 운영: https://api.binance.com */
        private String url = "https://testnet.binance.vision";
        private String key = "dummy";
        private String secret = "dummy";
    }
}
