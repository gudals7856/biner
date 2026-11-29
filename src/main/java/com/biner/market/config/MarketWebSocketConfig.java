package com.biner.market.config;

import com.biner.common.config.TradingProperties;
import com.biner.market.websocket.BinanceKlineWebSocketHandler;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.web.socket.client.WebSocketConnectionManager;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;

/**
 * 바이낸스 실시간 시세(Kline/Candlestick) 데이터 수신을 위한 WebSocket 연결을 설정하는 클래스입니다.
 * 실시간 매매 모드에서만 동작합니다. (backtest, dataloader 프로필에서는 연결하지 않음)
 */
@Configuration
@Profile("!backtest & !dataloader & !spot") // spot 프로필(현물 추세추종)에서는 선물 봇을 띄우지 않습니다
@RequiredArgsConstructor
public class MarketWebSocketConfig {

    private static final Logger log = LoggerFactory.getLogger(MarketWebSocketConfig.class);

    // application.properties 또는 실행 인자(--binance.kline.interval=5m)로 주입받습니다. 기본값은 "1m"입니다.
    @Value("${binance.kline.interval:1m}")
    private String klineInterval;

    // 선물 시세 웹소켓 주소. 주문을 보내는 시장(testnet/운영)과 같은 곳이어야 지표와 체결가가 일치합니다.
    @Value("${binance.ws.market-stream-url:wss://stream.binancefuture.com/ws}")
    private String marketStreamUrl;

    private final TradingProperties tradingProperties;

    // WebSocket 서버로부터 메시지를 수신하고 처리할 핸들러
    private final BinanceKlineWebSocketHandler klineWebSocketHandler;

    /**
     * 의존성 주입이 완료된 후, klineWebSocketHandler에 설정된 시간봉(interval) 값을 전달합니다.
     */
    @PostConstruct
    public void init() {
        klineWebSocketHandler.setKlineInterval(klineInterval);
    }

    /**
     * Spring Boot 애플리케이션이 준비 완료되면(@EventListener(ApplicationReadyEvent.class))
     * 바이낸스 WebSocket 서버에 연결을 시작합니다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void connectToBinanceWebSocket() {
        try {
            String symbol = tradingProperties.getGeneral().getSymbol().toLowerCase();
            String streamName = String.format("%s@kline_%s", symbol, klineInterval);
            String webSocketUrl = marketStreamUrl + "/" + streamName;

            log.info("실시간 모드: 바이낸스 WebSocket 연결을 시작합니다. URL: {}", webSocketUrl);

            StandardWebSocketClient client = new StandardWebSocketClient();

            // WebSocket 연결을 관리하는 매니저를 생성합니다.
            // 이 매니저는 연결이 끊어졌을 때 자동으로 재연결을 시도하는 등 연결 생명주기를 관리해줍니다.
            WebSocketConnectionManager connectionManager = new WebSocketConnectionManager(
                    client,
                    klineWebSocketHandler,
                    webSocketUrl
            );

            // 애플리케이션 시작 시 자동으로 연결을 시작하도록 설정합니다.
            connectionManager.setAutoStartup(true);
            connectionManager.start();

            log.info("WebSocket 연결 관리자가 성공적으로 시작되었습니다. 구독 대상: {}", streamName);
        } catch (Exception e) {
            log.error("WebSocket 연결 관리자 시작 실패", e);
        }
    }
}
