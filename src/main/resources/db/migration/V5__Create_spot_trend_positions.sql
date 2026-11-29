-- 현물 일봉 추세추종 봇의 상태. 봇이 직접 산 수량만 기록하고, 이 수량만 팝니다.
-- pending_* 는 주문을 보내기 '전에' 기록하는 의도 로그입니다. 주문 직후 앱이 죽어도 다음 실행에서 이 ID로 거래소를 조회해 상태를 맞춥니다.
CREATE TABLE IF NOT EXISTS spot_trend_positions (
    symbol                  VARCHAR(20)     PRIMARY KEY,
    quantity                NUMERIC(30, 10) NOT NULL DEFAULT 0,
    entry_price             NUMERIC(20, 8)  NOT NULL DEFAULT 0,
    pending_client_order_id VARCHAR(40),
    pending_side            VARCHAR(4),
    updated_at              TIMESTAMPTZ     NOT NULL DEFAULT now()
);
