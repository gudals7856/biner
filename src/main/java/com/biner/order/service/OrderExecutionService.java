package com.biner.order.service;

import com.biner.common.config.TradingProperties;
import com.biner.notification.service.NotificationService;
import com.biner.order.client.BinanceFuturesClient;
import com.biner.order.client.dto.OrderRequest;
import com.biner.order.domain.Position;
import com.biner.order.event.PlaceOrderEvent;
import com.biner.order.event.PositionChangedEvent;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;

/**
 * PositionService로부터 받은 주문 명령을 실제 거래소 API로 전송하는 '손과 발' 역할의 서비스입니다.
 *
 * 중복 주문 방지 규칙:
 * - 거래소가 4xx로 거절한 주문은 다시 보내지 않습니다. (거절이 확정된 상태)
 * - 타임아웃·5xx 등 결과를 알 수 없는 실패는 clientOrderId로 주문을 조회해서,
 *   거래소에 없을 때만 같은 clientOrderId로 다시 보냅니다.
 * - 조회조차 실패하면 상태를 알 수 없으므로 재전송하지 않고 알림만 보냅니다.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderExecutionService {

    private static final int MAX_ATTEMPTS = 3;
    private static final long RETRY_WAIT_MS = 1000;

    private final BinanceFuturesClient binanceClient;
    private final TradingProperties tradingProperties;
    private final NotificationService notificationService;

    /**
     * 시장가 주문 실행 이벤트를 받아 바이낸스에 전송합니다.
     * 체결 결과는 BinanceUserDataStreamListener가 받아서 처리합니다.
     */
    @EventListener
    public void executeOrder(PlaceOrderEvent event) {
        log.info("주문 실행 명령 수신: {}", event);
        OrderRequest request = new OrderRequest(
                event.symbol(), event.side(), "MARKET", event.quantity(), null,
                event.reduceOnly(), false, event.clientOrderId());
        submit(request);
    }

    /**
     * 포지션이 새로 생기거나 바뀌면(물타기, 재동기화) 손절/익절 보호 주문을 다시 겁니다.
     *
     * 두 주문 모두 closePosition=true 로 등록합니다. 이렇게 하면
     * - 한쪽이 체결돼 포지션이 0이 된 뒤 남은 쪽이 트리거돼도 반대 포지션이 새로 열리지 않고,
     * - 물타기로 수량이 바뀌어도 항상 전체 수량을 청산합니다.
     * 남은 주문은 포지션 청산 시 PositionService가 취소합니다.
     */
    @EventListener
    public void setupOcoOrders(PositionChangedEvent event) {
        Position position = event.position();
        log.info("손절/익절 주문 설정 명령 수신. 포지션: {}", position);

        // 기존 보호 주문을 먼저 지워서, 이전 평단 기준의 주문이 남지 않게 합니다.
        String cancelResponse = binanceClient.cancelAllOpenOrders(position.getSymbol());
        log.info("기존 보호 주문 취소 결과: {}", cancelResponse);

        boolean isLong = position.getSide() == Position.PositionSide.LONG;
        String oppositeSide = isLong ? "SELL" : "BUY";
        BigDecimal stopLoss = tradingProperties.getRiskManagement().getStopLossPercent();
        BigDecimal takeProfit = tradingProperties.getRiskManagement().getTakeProfitPercent();
        int priceScale = tradingProperties.getGeneral().getPriceScale();

        BigDecimal stopFactor = isLong ? BigDecimal.ONE.subtract(stopLoss) : BigDecimal.ONE.add(stopLoss);
        BigDecimal stopPrice = position.getEntryPrice().multiply(stopFactor).setScale(priceScale, RoundingMode.HALF_UP);

        BigDecimal tpFactor = isLong ? BigDecimal.ONE.add(takeProfit) : BigDecimal.ONE.subtract(takeProfit);
        BigDecimal takeProfitPrice = position.getEntryPrice().multiply(tpFactor).setScale(priceScale, RoundingMode.HALF_UP);

        boolean stopPlaced = submit(new OrderRequest(position.getSymbol(), oppositeSide, "STOP_MARKET",
                null, stopPrice, false, true, PlaceOrderEvent.newClientOrderId()));
        log.info("손절(STOP_MARKET) 설정가 {}: {}", stopPrice, stopPlaced ? "접수됨" : "실패");

        boolean tpPlaced = submit(new OrderRequest(position.getSymbol(), oppositeSide, "TAKE_PROFIT_MARKET",
                null, takeProfitPrice, false, true, PlaceOrderEvent.newClientOrderId()));
        log.info("익절(TAKE_PROFIT_MARKET) 설정가 {}: {}", takeProfitPrice, tpPlaced ? "접수됨" : "실패");

        if (!stopPlaced) {
            notificationService.sendAlert(String.format(
                    "손절 주문 등록 실패. 포지션이 보호되지 않은 상태입니다. 심볼=%s, 평단=%s, 손절가=%s",
                    position.getSymbol(), position.getEntryPrice(), stopPrice));
        }
    }

    /**
     * 중복 주문 없이 주문을 전송합니다.
     * @return 거래소에 주문이 접수된 것이 확인되면 true
     */
    private boolean submit(OrderRequest request) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                String response = binanceClient.sendOrder(request);
                log.info("바이낸스 주문 응답 ({}번째 시도): {}", attempt, response);
                return true;
            } catch (WebClientResponseException e) {
                if (e.getStatusCode().is4xxClientError()) {
                    // 잔고 부족, 잘못된 가격 등 거래소가 명확히 거절한 경우 → 재전송하지 않음
                    log.error("주문이 거래소에서 거절되었습니다. code={}, body={}, 요청={}",
                            binanceClient.binanceErrorCode(e), e.getResponseBodyAsString(), request);
                    notificationService.sendAlert("주문 거절: " + e.getResponseBodyAsString() + " / " + request);
                    return false;
                }
                log.warn("주문 결과를 알 수 없습니다 (HTTP {}). 접수 여부를 확인합니다. 요청={}", e.getStatusCode(), request);
            } catch (CallNotPermittedException e) {
                // 서킷이 열려 있어 요청 자체가 나가지 않은 경우
                log.error("서킷 브레이커가 열려 있어 주문을 보내지 못했습니다. 요청={}", request);
                notificationService.sendAlert("서킷 브레이커 열림으로 주문 미전송: " + request);
                return false;
            } catch (Exception e) {
                log.warn("주문 전송 중 오류 (결과 불명). 접수 여부를 확인합니다. 요청={}", request, e);
            }

            sleepQuietly();

            Optional<String> existing;
            try {
                existing = binanceClient.findOrder(request.symbol(), request.clientOrderId());
            } catch (Exception e) {
                log.error("주문 접수 여부 확인 실패. 중복 위험이 있어 재전송하지 않습니다. 요청={}", request, e);
                notificationService.sendAlert("주문 상태 확인 불가 (수동 확인 필요): " + request);
                return false;
            }
            if (existing.isPresent()) {
                log.info("주문이 이미 거래소에 접수되어 있습니다. 재전송하지 않습니다: {}", existing.get());
                return true;
            }
            log.info("거래소에 주문이 없음을 확인했습니다. 같은 clientOrderId로 다시 보냅니다.");
        }

        log.error("주문 전송이 {}회 모두 실패했습니다. 요청={}", MAX_ATTEMPTS, request);
        notificationService.sendAlert("주문 전송 " + MAX_ATTEMPTS + "회 실패: " + request);
        return false;
    }

    private void sleepQuietly() {
        try {
            Thread.sleep(RETRY_WAIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
