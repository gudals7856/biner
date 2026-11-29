package com.biner.order.service;

import com.biner.order.client.BinanceFuturesClient;
import com.biner.order.domain.Position;
import com.biner.order.event.OrderFilledEvent;
import com.biner.order.event.UserDataStreamConnectedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.net.http.WebSocket;
import java.util.concurrent.CompletableFuture;

/**
 * 바이낸스 사용자 데이터 웹소켓 스트림을 구독하고,
 * 실시간 주문 체결 정보를 시스템 내부 이벤트로 발행하는 '귀' 역할의 서비스입니다.
 *
 * - 연결은 하나만 유지하고, 끊길 때까지 기다린 뒤 재연결합니다.
 * - Listen Key는 30분마다 연장합니다. (60분 동안 연장하지 않으면 만료)
 * - 연결될 때마다 UserDataStreamConnectedEvent를 발행해, 끊긴 사이 놓친 체결을 대조하게 합니다.
 */
@Slf4j
@Service
@Profile("!backtest & !dataloader & !spot") // spot 프로필(현물 추세추종)에서는 선물 봇을 띄우지 않습니다
@RequiredArgsConstructor
public class BinanceUserDataStreamListener {

    private static final long INITIAL_RECONNECT_DELAY_MS = 1000;
    private static final long MAX_RECONNECT_DELAY_MS = 60000;

    private final BinanceFuturesClient binanceClient;
    private final ApplicationEventPublisher eventPublisher;
    private final ObjectMapper objectMapper = new ObjectMapper();

    private volatile WebSocket currentSocket;
    private volatile CompletableFuture<Void> currentClosed;
    private volatile boolean running = true;
    private Thread worker;

    /**
     * 애플리케이션이 완전히 뜬 뒤(다른 빈들이 이벤트를 받을 준비가 된 뒤) 리스닝을 시작합니다.
     */
    @EventListener(ApplicationReadyEvent.class)
    public void startListening() {
        worker = new Thread(this::listenLoop, "user-data-stream");
        worker.setDaemon(true);
        worker.start();
    }

    @PreDestroy
    public void stop() {
        running = false;
        disconnect();
        if (worker != null) {
            worker.interrupt();
        }
    }

    private void listenLoop() {
        long reconnectDelay = INITIAL_RECONNECT_DELAY_MS;
        while (running && !Thread.currentThread().isInterrupted()) {
            try {
                log.info("바이낸스 사용자 데이터 스트림 리스너를 시작합니다...");
                String listenKey = binanceClient.getListenKey();

                CompletableFuture<Void> closed = new CompletableFuture<>();
                currentClosed = closed;
                currentSocket = binanceClient.openUserDataStream(listenKey, this::handleWebSocketMessage, closed);
                reconnectDelay = INITIAL_RECONNECT_DELAY_MS;

                // 연결 직후, 끊겨 있던 동안 놓친 체결이 있는지 거래소와 DB를 대조합니다.
                try {
                    eventPublisher.publishEvent(new UserDataStreamConnectedEvent());
                } catch (Exception e) {
                    log.error("포지션 대조 중 오류가 발생했습니다. 스트림 수신은 계속합니다.", e);
                }

                // 연결이 끊길 때까지 대기합니다. (정상 종료면 바로 재연결, 오류면 예외로 빠져서 백오프)
                closed.join();
                log.warn("사용자 데이터 스트림 연결이 종료되어 재연결합니다.");
            } catch (Exception e) {
                if (!running) {
                    break;
                }
                log.error("사용자 데이터 스트림 오류. {}ms 후 재연결합니다.", reconnectDelay, e);
                try {
                    Thread.sleep(reconnectDelay);
                    reconnectDelay = Math.min(reconnectDelay * 2, MAX_RECONNECT_DELAY_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            } finally {
                currentSocket = null;
                currentClosed = null;
            }
        }
        log.info("사용자 데이터 스트림 리스너를 종료합니다.");
    }

    /**
     * Listen Key 유효기간 연장. 실패해도 다음 주기에 다시 시도하며,
     * 끝내 만료되면 거래소가 listenKeyExpired를 보내고 재연결 흐름으로 넘어갑니다.
     */
    @Scheduled(fixedDelay = 30 * 60 * 1000, initialDelay = 30 * 60 * 1000)
    public void keepAliveListenKey() {
        try {
            binanceClient.keepAliveListenKey();
        } catch (Exception e) {
            log.error("Listen Key 연장 실패", e);
        }
    }

    /**
     * 현재 연결을 강제로 끊고, 대기 중인 재연결 루프를 깨웁니다.
     * (abort()는 리스너 콜백 호출을 보장하지 않으므로 Future를 직접 완료합니다.)
     */
    private void disconnect() {
        WebSocket socket = currentSocket;
        if (socket != null) {
            socket.abort();
        }
        CompletableFuture<Void> closed = currentClosed;
        if (closed != null) {
            closed.complete(null);
        }
    }

    private void handleWebSocketMessage(String message) {
        try {
            log.debug("웹소켓 메시지 수신: {}", message);
            JsonNode rootNode = objectMapper.readTree(message);
            String eventType = rootNode.path("e").asText();

            if ("listenKeyExpired".equals(eventType)) {
                log.warn("Listen Key가 만료되었습니다. 연결을 닫고 새 키로 재연결합니다.");
                disconnect();
                return;
            }

            if (!"ORDER_TRADE_UPDATE".equals(eventType)) {
                return;
            }

            JsonNode orderNode = rootNode.get("o");
            if (!"FILLED".equals(orderNode.get("X").asText())) {
                return;
            }

            String symbol = orderNode.get("s").asText();
            String sideStr = orderNode.get("S").asText();
            BigDecimal filledQty = new BigDecimal(orderNode.get("z").asText());
            BigDecimal avgPrice = new BigDecimal(orderNode.get("ap").asText());

            if (filledQty.compareTo(BigDecimal.ZERO) > 0) {
                Position.PositionSide side = "BUY".equalsIgnoreCase(sideStr) ? Position.PositionSide.LONG : Position.PositionSide.SHORT;
                OrderFilledEvent filledEvent = new OrderFilledEvent(symbol, side, filledQty, avgPrice);
                log.info("주문 체결(FILLED) 감지. 시스템 이벤트를 발행합니다: {}", filledEvent);
                eventPublisher.publishEvent(filledEvent);
            }
        } catch (Exception e) {
            log.error("웹소켓 메시지 처리 중 오류 발생: {}", message, e);
        }
    }
}
