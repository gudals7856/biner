-- 바이낸스 선물 펀딩비 기록 (8시간마다 정산). 백테스트에서 롱/숏 보유 비용을 계산할 때 사용합니다.
-- funding_rate 가 양수면 롱이 숏에게 (포지션 명목가 x funding_rate) 를 냅니다.
CREATE TABLE IF NOT EXISTS funding_rates (
    funding_time TIMESTAMPTZ   NOT NULL,
    symbol       VARCHAR(20)   NOT NULL,
    funding_rate NUMERIC(20, 10) NOT NULL,
    mark_price   NUMERIC(20, 8),
    PRIMARY KEY (symbol, funding_time)
);

COMMENT ON TABLE funding_rates IS '바이낸스 USDⓈ-M 선물 펀딩비 기록';
