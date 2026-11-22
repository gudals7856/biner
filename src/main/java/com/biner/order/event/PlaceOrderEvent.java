package com.biner.order.event;

import java.math.BigDecimal;
import java.util.UUID;

/**
 * 시장가 주문을 실행하라는 명령 이벤트입니다.
 *
 * @param symbol        주문할 코인 심볼 (예: "BTCUSDT")
 * @param side          주문 방향 ("BUY" 또는 "SELL")
 * @param quantity      주문 수량
 * @param reduceOnly    true면 포지션 축소 전용 (청산 주문이 반대 포지션을 새로 열지 않도록 함)
 * @param clientOrderId 중복 주문 방지용 ID. 재시도할 때도 같은 값을 씁니다.
 */
public record PlaceOrderEvent(
        String symbol,
        String side,
        BigDecimal quantity,
        boolean reduceOnly,
        String clientOrderId
) {
    public static PlaceOrderEvent marketOpen(String symbol, String side, BigDecimal quantity) {
        return new PlaceOrderEvent(symbol, side, quantity, false, newClientOrderId());
    }

    public static PlaceOrderEvent marketClose(String symbol, String side, BigDecimal quantity) {
        return new PlaceOrderEvent(symbol, side, quantity, true, newClientOrderId());
    }

    /** 바이낸스 규칙(영숫자 등 최대 36자)에 맞는 고유 주문 ID를 만듭니다. */
    public static String newClientOrderId() {
        return "bn" + UUID.randomUUID().toString().replace("-", "");
    }
}
