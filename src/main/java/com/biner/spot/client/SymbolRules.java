package com.biner.spot.client;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 거래소의 심볼 주문 규칙 (exchangeInfo 의 LOT_SIZE / NOTIONAL 필터).
 *
 * @param stepSize    수량 단위 (예: 0.00001)
 * @param minQty      최소 수량
 * @param minNotional 최소 주문 금액 (USDT)
 */
public record SymbolRules(BigDecimal stepSize, BigDecimal minQty, BigDecimal minNotional) {

    /** 수량을 stepSize 단위로 내림합니다. (올림하면 잔고보다 많이 팔려다 거절됨) */
    public BigDecimal floorQuantity(BigDecimal quantity) {
        if (stepSize.signum() <= 0) {
            return quantity;
        }
        return quantity.divide(stepSize, 0, RoundingMode.DOWN).multiply(stepSize).stripTrailingZeros();
    }

    public boolean isTradable(BigDecimal quantity, BigDecimal price) {
        return quantity.compareTo(minQty) >= 0 && quantity.multiply(price).compareTo(minNotional) >= 0;
    }
}
