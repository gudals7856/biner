package com.biner.order.service;

import com.biner.common.config.TradingProperties;
import com.biner.notification.service.NotificationService;
import com.biner.order.client.BinanceFuturesClient;
import com.biner.order.client.dto.ExchangePosition;
import com.biner.order.domain.Position;
import com.biner.order.event.PositionChangedEvent;
import com.biner.order.event.UserDataStreamConnectedEvent;
import com.biner.order.repository.PositionRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;

/**
 * 사용자 데이터 스트림이 (재)연결될 때마다 거래소의 실제 포지션과 DB 포지션을 대조해 맞춥니다.
 * 연결이 끊긴 동안 손절·익절이 체결됐거나, 체결 알림을 놓친 경우를 복구합니다.
 * 기준은 항상 거래소입니다.
 */
@Slf4j
@Service
@Profile("!backtest & !dataloader & !spot") // spot 프로필(현물 추세추종)에서는 선물 봇을 띄우지 않습니다
@RequiredArgsConstructor
public class PositionReconciliationService {

    private final BinanceFuturesClient binanceClient;
    private final PositionRepository positionRepository;
    private final TradingProperties tradingProperties;
    private final ApplicationEventPublisher eventPublisher;
    private final NotificationService notificationService;

    @EventListener
    @Transactional
    public void reconcile(UserDataStreamConnectedEvent event) {
        String symbol = tradingProperties.getGeneral().getSymbol();
        ExchangePosition exchange = binanceClient.getPosition(symbol);
        Optional<Position> dbOpt = positionRepository.findBySymbolAndStatus(symbol, Position.PositionStatus.OPEN);

        log.info("포지션 대조 시작. 거래소: {}, DB: {}", exchange, dbOpt.orElse(null));

        // 1. 거래소에는 포지션이 없는데 DB에는 열려 있음 → 끊긴 사이 청산됨
        if (exchange.isFlat()) {
            dbOpt.ifPresent(db -> {
                db.close();
                positionRepository.save(db);
                binanceClient.cancelAllOpenOrders(symbol);
                log.warn("거래소에 포지션이 없어 DB 포지션을 청산 처리했습니다: {}", db);
                notificationService.sendAlert("포지션 대조: 거래소에서 이미 청산된 포지션을 DB에 반영했습니다. " + symbol);
            });
            return;
        }

        Position.PositionSide exchangeSide = exchange.positionAmt().signum() > 0
                ? Position.PositionSide.LONG : Position.PositionSide.SHORT;
        var exchangeAmount = exchange.positionAmt().abs();

        // 2. 방향이 다르면 DB 포지션을 닫고 거래소 기준으로 새로 만듭니다.
        if (dbOpt.isPresent() && dbOpt.get().getSide() != exchangeSide) {
            Position stale = dbOpt.get();
            stale.close();
            positionRepository.save(stale);
            log.warn("DB와 거래소의 포지션 방향이 달라 DB 포지션을 닫았습니다: {}", stale);
            dbOpt = Optional.empty();
        }

        Position synced;
        if (dbOpt.isEmpty()) {
            // 3. 거래소에만 포지션이 있음 → DB에 생성
            synced = Position.builder()
                    .symbol(symbol)
                    .side(exchangeSide)
                    .entryPrice(exchange.entryPrice())
                    .amount(exchangeAmount)
                    .leverage(tradingProperties.getGeneral().getLeverage())
                    .dcaCount(1)
                    .build();
            log.warn("DB에 없는 거래소 포지션을 DB에 생성했습니다: {}", synced);
            notificationService.sendAlert("포지션 대조: DB에 없던 거래소 포지션을 등록했습니다. " + symbol + " " + exchangeAmount);
        } else {
            // 4. 둘 다 있음 → 수량·평단을 거래소 값으로 맞춤
            synced = dbOpt.get();
            if (synced.getAmount().compareTo(exchangeAmount) != 0
                    || synced.getEntryPrice().compareTo(exchange.entryPrice()) != 0) {
                log.warn("DB 포지션 수량/평단이 거래소와 달라 맞춥니다. DB={}, 거래소={}", synced, exchange);
            }
            synced.syncFromExchange(exchange.entryPrice(), exchangeAmount);
        }

        Position saved = positionRepository.save(synced);
        // 보호 주문이 빠져 있을 수 있으므로 현재 평단 기준으로 다시 겁니다.
        eventPublisher.publishEvent(new PositionChangedEvent(saved));
    }
}
