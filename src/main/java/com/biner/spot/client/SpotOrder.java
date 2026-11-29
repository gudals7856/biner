package com.biner.spot.client;

import java.math.BigDecimal;

/**
 * 거래소에서 확인한 현물 주문 상태.
 *
 * @param clientOrderId    우리가 붙인 주문 ID
 * @param status           NEW, PARTIALLY_FILLED, FILLED, CANCELED, REJECTED, EXPIRED ...
 * @param executedQty      체결 수량 (기초자산, 예: BTC)
 * @param cumulativeQuote  체결 금액 합계 (예: USDT)
 * @param baseCommission   기초자산으로 낸 수수료 합계. 알 수 없으면 null (주문 조회 응답에는 체결 내역이 없음)
 */
public record SpotOrder(String clientOrderId, String status, BigDecimal executedQty,
                        BigDecimal cumulativeQuote, BigDecimal baseCommission) {

    public boolean isFinal() {
        return switch (status) {
            case "FILLED", "CANCELED", "REJECTED", "EXPIRED", "EXPIRED_IN_MATCH" -> true;
            default -> false;
        };
    }

    public BigDecimal averagePrice() {
        return executedQty.signum() == 0 ? BigDecimal.ZERO
                : cumulativeQuote.divide(executedQty, java.math.MathContext.DECIMAL64);
    }
}
