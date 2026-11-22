package com.biner.order.client.dto;

import java.math.BigDecimal;

/**
 * 바이낸스 선물 주문 요청 파라미터.
 *
 * @param symbol        심볼 (예: "BTCUSDT")
 * @param side          "BUY" 또는 "SELL"
 * @param type          "MARKET", "STOP_MARKET", "TAKE_PROFIT_MARKET" 등
 * @param quantity      주문 수량. closePosition=true 이면 null
 * @param stopPrice     STOP_MARKET / TAKE_PROFIT_MARKET 의 트리거 가격. 그 외에는 null
 * @param reduceOnly    true면 포지션을 줄이기만 하고 반대 포지션을 새로 열지 않음
 * @param closePosition true면 트리거 시 해당 방향 포지션 전량을 청산 (수량·reduceOnly와 함께 쓸 수 없음)
 * @param clientOrderId 멱등성 확인용 주문 ID. 재시도 시 같은 값을 사용해야 함
 */
public record OrderRequest(
        String symbol,
        String side,
        String type,
        BigDecimal quantity,
        BigDecimal stopPrice,
        boolean reduceOnly,
        boolean closePosition,
        String clientOrderId
) {
}
