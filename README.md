# 바이낸스 선물 자동 매매 시스템 (Biner)

## 1. 개요

이 프로젝트는 바이낸스 선물 시장(Binance Futures)에서 USDT 기반 무기한 계약 상품을 자동으로 거래하는 시스템입니다. `Ta4j` 라이브러리를 활용한 다양한 기술적 분석 지표를 기반으로, '추세 추종 + 눌림목 매수' 전략을 사용합니다.

특히, 시스템의 안정성과 리스크 관리에 중점을 두어 다음과 같은 핵심 기능을 구현했습니다.

- **체계적인 분할 매수 (DCA):** 예측이 빗나갔을 때 손실을 최소화하고 탈출 확률을 높입니다.
- **이중 안전망 (전략적 청산 + 하드 스탑):** 유연한 전략적 판단과 기계적인 최후의 안전장치를 모두 갖추었습니다.
- **실시간 상태 동기화:** 웹소켓을 통해 거래소에서 발생하는 모든 체결 정보를 실시간으로 수신하여, 시스템의 상태를 실제 계좌와 완벽하게 일치시킵니다.
- **유연한 설정 관리:** 모든 핵심 전략 파라미터는 `application.yml` 파일을 통해 관리되어, 코드 수정 없이 전략을 튜닝할 수 있습니다.

## 2. 핵심 매매 전략

### 2.1. 신규 포지션 진입 (Entry)

신규 포지션 진입은 **'상승 추세 중 눌림목'**을 포착하는 것을 목표로 합니다.

- **필수 조건: 상승 추세 확인**
  - 일목균형표(Ichimoku Cloud)의 전환선(`Tenkan-sen`)이 기준선(`Kijun-sen`)보다 위에 있어, 단기 추세가 상승 국면임을 먼저 확인합니다.
  - 종가가 장기 이동평균선(기본 SMA200) 위에 있어야 합니다. (`trading.strategy.long-term-sma-filter-enabled`, 기본 켜짐)

- **선택 조건: 점수제 (3개 중 2개 이상 충족)**
  - 위 필수 조건이 만족된 상태에서, 아래 3가지 '눌림목' 또는 '반등 임박' 신호 중 **2개 이상**이 동시에 발생하면 신규 롱(LONG) 포지션에 진입합니다.
    1. **MACD 골든크로스:** 단기 추세가 상승으로 전환되는 신호
    2. **RSI 과매도:** 가격이 단기적으로 과도하게 하락했음을 의미하는 신호 (기본값: 45 이하)
    3. **볼린저 밴드 하단 터치:** 가격이 통계적으로 하단 지지선에 닿았음을 의미하는 신호

### 2.2. 물타기 (Dollar-Cost Averaging - DCA)

> 기본값은 **꺼짐**입니다 (`trading.dca.enabled: false`). 켜야 아래 로직과 2.3.4 본전 탈출이 동작합니다.

첫 진입 후 가격이 예상과 반대로 하락할 경우, 미리 정해진 규칙에 따라 추가 매수를 진행하여 평균 단가를 낮추고 탈출 확률을 높입니다.

- **DCA 실행 조건**
  1. 현재 포지션이 **최대 물타기 횟수(`dca.max-count`)**에 도달하지 않았어야 합니다.
  2. 현재 가격이 포지션의 **평균 단가 대비 특정 비율(`dca.dca-drop-percent`) 이상 하락**해야 합니다.
  3. 위 조건이 충족되었을 때, 신규 진입과 동일하게 **RSI 과매도** 및 **볼린저 밴드 하단 터치** 조건이 동시에 발생하여, 기술적으로도 반등 확률이 높은 안전한 지점이라고 판단될 때만 물타기를 실행합니다.

### 2.3. 포지션 청산 (Exit)

포지션 청산은 크게 **'수익 실현(Take-Profit)'**과 **'손실 제한(Stop-Loss)'** 두 가지 시나리오로 나뉩니다. 특히 손실 제한은 두 단계의 안전망으로 구성됩니다.

#### 2.3.1. 전략적 익절 (Strategic Take-Profit)

- **조건:** 포지션이 **수익 상태**일 때, 켜져 있는 조건 중 하나라도 충족되면 익절 신호를 보냅니다.
  1. **볼린저 밴드 상단 복귀:** 직전 종가가 상단 밖이었다가 현재 종가가 상단 안으로 돌아올 때 (`bollinger-take-profit-enabled`, 기본 켜짐)
  2. **RSI 과매수 이탈:** RSI가 70 이상이었다가 아래로 내려올 때 (`rsi-take-profit-enabled`, 기본 꺼짐)

#### 2.3.2. 전략적 손절 (Strategic Stop-Loss)

- **조건:** 포지션이 **손실 상태**일 때, 켜져 있는 조건 중 하나라도 충족되면 하드 스탑보다 먼저 손절 신호를 보냅니다. 두 조건 모두 기본 **꺼짐**입니다.
  1. **MACD 데드크로스:** 단기 추세가 하락으로 전환되는 신호 (`macd-stop-loss-enabled`)
  2. **기준선 하향 이탈:** 가격이 기준선(`Kijun-sen`) 아래로 마감될 때 (`kijun-stop-loss-enabled`)

#### 2.3.3. 하드 스탑 & 익절 (Hard Stop-Loss & Take-Profit - OCO)

- **역할:** 시스템의 상태나 전략적 판단과 관계없이, 계좌를 보호하는 **최후의 기계적 안전장치**입니다.
- **동작:** 포지션 진입 또는 물타기가 체결되면, `OrderExecutionService`가 기존 보호 주문을 취소하고 새 평단 기준으로 두 주문을 겁니다.
  - **Stop-Loss:** 평균 단가 대비 `-X%` (설정값: `risk-management.stop-loss-percent`) 가격에 `STOP_MARKET` 주문
  - **Take-Profit:** 평균 단가 대비 `+Y%` (설정값: `risk-management.take-profit-percent`) 가격에 `TAKE_PROFIT_MARKET` 주문
- 두 주문 모두 `closePosition=true`로 등록합니다. 바이낸스 선물에는 OCO가 없어 한쪽이 체결돼도 다른 쪽이 남지만, 포지션이 0이면 반대 포지션을 새로 열지 않습니다. 남은 주문은 청산 체결을 받은 `PositionService`가 취소합니다.
- 이 주문들은 거래소 서버에 직접 등록되므로, 우리 시스템이 멈추거나 인터넷이 끊겨도 가격이 도달하면 체결됩니다.

#### 2.3.4. 비상 탈출 (Emergency Exit - 본전 탈출)

- **역할:** '전략이 실패했음'을 인정한 포지션에서 **손실을 최소화하며 탈출**하는 것을 최우선 목표로 하는 가장 중요한 위험 관리 전략입니다.
- **조건:** 물타기를 반복하여 **최대 물타기 횟수(`dca.max-count`)**에 도달한 포지션은 '집중 관리 대상'으로 전환됩니다.
- **동작:** 이 상태의 포지션은 더 이상 일반적인 익절/손절 로직을 따르지 않습니다. 대신, 가격이 반등하여 **자신의 평균 단가(본전) 이상으로 회복되는 순간**, 시스템은 더 큰 수익을 기다리지 않고 즉시 전량 매도하여 포지션을 정리합니다.

### 2.4. 주문 안전장치

- **중복 주문 방지:** 모든 주문에 `newClientOrderId`를 붙입니다. 시장가 주문에는 자동 재시도를 걸지 않고, 결과를 알 수 없는 실패(타임아웃, 5xx)일 때만 해당 ID로 주문을 조회해 거래소에 없을 때만 다시 보냅니다. 거래소가 거절한 주문(4xx)은 다시 보내지 않습니다.
- **청산 주문은 `reduceOnly`:** 전략 청산용 시장가 주문이 반대 포지션을 새로 열지 않습니다.
- **체결 스트림 유지:** Listen Key를 30분마다 연장하고, 연결이 끊기면 지수 백오프로 재연결합니다.
- **재연결 후 포지션 대조:** 재연결할 때마다 거래소 실제 포지션(`positionRisk`)과 DB를 비교해 맞추고 보호 주문을 다시 겁니다.
- **알림:** 진입·물타기·청산 체결, 주문 거절·실패, 포지션 불일치를 텔레그램으로 알립니다.

## 3. 시스템 아키텍처

이벤트 기반 아키텍처를 채택하여 각 서비스의 역할을 명확히 분리하고 안정성을 높였습니다.

- **`StrategyEngine` (두뇌):** 캔들 데이터를 분석하여 매매 신호(`TradeSignal`)를 발행합니다.
- **`PositionService` (매니저):** `TradeSignal`을 받아 주문 수량을 계산하고, 실제 주문을 위한 `PlaceOrderEvent`를 발행합니다. 또한, 체결 완료 후 DB 상태를 최종적으로 업데이트하는 책임을 가집니다.
- **`OrderExecutionService` (손과 발):** `PlaceOrderEvent`를 받아 실제 바이낸스 API를 호출하여 주문을 전송하고, OCO 주문을 설정하는 역할만 수행합니다.
- **`BinanceUserDataStreamListener` (귀):** 바이낸스 웹소켓에 연결하여 내 계정에서 발생하는 모든 주문 체결(내가 낸 주문, OCO 주문 등)을 실시간으로 감지하고, 이를 유일한 '진실의 원천'인 `OrderFilledEvent`로 발행합니다.

``` mermaid
graph TD
    subgraph "우리 시스템 (Application)"
        A["<b style='font-size:16px'>귀 (Ears)</b><br/>BinanceUserDataStreamListener"]
        B["<b style='font-size:16px'>두뇌 (Brain)</b><br/>StrategyEngine"]
        C["<b style='font-size:16px'>매니저 (Manager)</b><br/>PositionService"]
        D["<b style='font-size:16px'>손과 발 (Hands)</b><br/>OrderExecutionService"]
    end
subgraph "외부 (Binance)"
    E[<b style='font-size:16px'>API 서버</b><br/>주문, OCO 설정]
    F[<b style='font-size:16px'>WebSocket 서버</b><br/>실시간 체결 정보]
end

%% 데이터 흐름 정의
G[1. 캔들 데이터 수신] --> B
B -- "2. TradeSignal 발행<br/>(매수/매도/물타기 신호)" --> C
C -- "3. PlaceOrderEvent 발행<br/>(주문 수량 계산 완료)" --> D
D -- "4. REST API 호출<br/>(시장가 주문, OCO 주문 설정)" --> E
F -- "5. 실시간 체결 정보 수신<br/>(ORDER_TRADE_UPDATE)" --> A
A -- "6. OrderFilledEvent 발행<br/>(<b>단일 진실 공급원</b>)" --> C
C -- "7. DB 상태 업데이트 후<br/>PositionChangedEvent 발행" --> D

%% 스타일링
style A fill:#e6f3ff,stroke:#0066cc
style B fill:#e6f3ff,stroke:#0066cc
style C fill:#e6f3ff,stroke:#0066cc
style D fill:#e6f3ff,stroke:#0066cc
style E fill:#fff0e6,stroke:#ff6600
style F fill:#fff0e6,stroke:#ff6600
```
### 매매 전략 상세 흐름도

``` mermaid
graph TD
    A[캔들 마감] --> B{포지션 보유?};
    B -- NO --> C[<b>신규 진입</b>];
    B -- YES --> D[<b>기존 포지션 관리</b>];
    
subgraph "신규 진입 로직"
    C --> C1{"상승 추세인가?<br/>(전환선 >= 기준선)"};
    C1 -- NO --> X[무시];
    C1 -- YES --> C2{"눌림목 점수 >= 2?<br/>(MACD 골든크로스, RSI 과매도, BB 하단 터치)"};
    C2 -- NO --> X;
    C2 -- YES --> C3["✅ <b>신규 매수</b> 신호 발행"];
end

subgraph "기존 포지션 관리"
    D --> D1{"<b style='color:red'>비상 상황인가?</b><br/>(isMaxDcaReached == true)"};
    D1 -- YES --> D2{"<b style='color:green'>본전 탈출 가능한가?</b><br/>(현재가 >= 평단가)"};
    D1 -- NO --> D4{"수익 상태인가?<br/>(현재가 > 평단가)"};
    
    D2 -- YES --> D3["🚨 <b>전량 매도</b> 신호 발행<br/>(본전 탈출)"];
    D2 -- NO --> Y[대기];

    D4 -- YES --> D5{"전략적 익절 조건?<br/>(RSI 과매수 또는 BB 상단 터치)"};
    D4 -- NO --> D7{"전략적 손절 조건?<br/>(MACD 데드크로스 또는 기준선 이탈)"};

    D5 -- YES --> D6["💰 <b>전량 매도</b> 신호 발행<br/>(익절)"];
    D5 -- NO --> Y;
    
    D7 -- YES --> D6;
    D7 -- NO --> D8{"물타기 조건?<br/>(가격 하락 & RSI 과매도 & BB 하단 터치)"};

    D8 -- YES --> D9["💧 <b>추가 매수</b> 신호 발행<br/>(물타기)"];
    D8 -- NO --> Y;
end
```