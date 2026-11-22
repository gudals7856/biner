package com.biner.order.client.dto;

import java.math.BigDecimal;

/**
 * 거래소(positionRisk)에서 조회한 실제 포지션 정보. one-way 모드 기준입니다.
 *
 * @param symbol      심볼
 * @param positionAmt 포지션 수량. 롱이면 양수, 숏이면 음수, 없으면 0
 * @param entryPrice  평균 진입가
 */
public record ExchangePosition(
        String symbol,
        BigDecimal positionAmt,
        BigDecimal entryPrice
) {
    public boolean isFlat() {
        return positionAmt.signum() == 0;
    }
}
