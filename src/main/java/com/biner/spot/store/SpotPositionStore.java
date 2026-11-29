package com.biner.spot.store;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Optional;

/**
 * 봇이 직접 산 현물 수량과, 보냈지만 결과를 아직 확정하지 못한 주문(pending)을 저장합니다.
 * 봇은 여기 기록된 수량만 팔기 때문에, 계좌에 원래 있던 코인은 건드리지 않습니다.
 */
public interface SpotPositionStore {

    /**
     * @param quantity              봇이 보유 중인 수량 (0이면 무포지션)
     * @param entryPrice            평균 매수가 (무포지션이면 0)
     * @param pendingClientOrderId  주문 전에 기록하는 '보낼 예정' 주문 ID (없으면 null)
     * @param pendingSide           BUY / SELL (없으면 null)
     */
    record State(String symbol, BigDecimal quantity, BigDecimal entryPrice,
                 String pendingClientOrderId, String pendingSide, Instant updatedAt) {

        public static State flat(String symbol) {
            return new State(symbol, BigDecimal.ZERO, BigDecimal.ZERO, null, null, Instant.now());
        }

        public boolean holding() {
            return quantity.signum() > 0;
        }

        public boolean hasPending() {
            return pendingClientOrderId != null;
        }

        public State withPending(String clientOrderId, String side) {
            return new State(symbol, quantity, entryPrice, clientOrderId, side, Instant.now());
        }

        public State withPosition(BigDecimal newQuantity, BigDecimal newEntryPrice) {
            return new State(symbol, newQuantity, newEntryPrice, null, null, Instant.now());
        }
    }

    Optional<State> find(String symbol);

    void save(State state);
}
