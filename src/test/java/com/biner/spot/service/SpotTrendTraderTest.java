package com.biner.spot.service;

import com.biner.notification.service.NotificationService;
import com.biner.spot.client.BinanceSpotClient;
import com.biner.spot.client.BinanceSpotClient.DailyClose;
import com.biner.spot.client.SpotOrder;
import com.biner.spot.client.SymbolRules;
import com.biner.spot.config.SpotTrendProperties;
import com.biner.spot.store.SpotPositionStore;
import com.biner.spot.store.SpotPositionStore.State;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SpotTrendTraderTest {

    private static final String SYMBOL = "BTCUSDT";
    private static final LocalDate LAST_DAY = LocalDate.of(2026, 11, 22);
    private static final String BUY_ID = "trend-BTCUSDT-20261122-BUY";
    private static final String SELL_ID = "trend-BTCUSDT-20261122-SELL";
    private static final SymbolRules RULES = new SymbolRules(new BigDecimal("0.00001"), new BigDecimal("0.00001"), new BigDecimal("5"));

    private BinanceSpotClient client;
    private FakeStore store;
    private SpotTrendProperties props;
    private SpotTrendTrader trader;

    /** 저장 이력을 남기는 메모리 저장소 */
    static class FakeStore implements SpotPositionStore {
        final Map<String, State> data = new HashMap<>();
        final List<State> history = new ArrayList<>();

        @Override
        public Optional<State> find(String symbol) {
            return Optional.ofNullable(data.get(symbol));
        }

        @Override
        public void save(State state) {
            data.put(state.symbol(), state);
            history.add(state);
        }

        State current() {
            return data.get(SYMBOL);
        }
    }

    @BeforeEach
    void setUp() {
        client = mock(BinanceSpotClient.class);
        store = new FakeStore();
        props = new SpotTrendProperties();
        props.setDryRun(false);
        trader = new SpotTrendTrader(client, store, props, mock(NotificationService.class));
        when(client.getSymbolRules(SYMBOL)).thenReturn(RULES);
    }

    /** 100개 일봉. rising=true 면 마지막 종가가 SMA 위, false 면 아래 */
    private void givenCloses(boolean rising) {
        List<DailyClose> closes = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            double price = rising ? 50000 + i * 100 : 60000 - i * 100;
            closes.add(new DailyClose(LAST_DAY.minusDays(99 - i), BigDecimal.valueOf(price)));
        }
        when(client.getClosedDailyCloses(SYMBOL, 100)).thenReturn(closes);
    }

    private static SpotOrder filled(String id, String qty, String quote, String baseCommission) {
        return new SpotOrder(id, "FILLED", new BigDecimal(qty), new BigDecimal(quote),
                baseCommission == null ? null : new BigDecimal(baseCommission));
    }

    private static WebClientResponseException http(int status, String body) {
        return WebClientResponseException.create(status, "err", null, body.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
    }

    @Test
    void 상승추세_무포지션이면_가용USDT의_50퍼센트를_시장가_매수하고_주문전에_pending을_기록한다() {
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000.019"));
        when(client.sendMarketOrder(eq(SYMBOL), eq("BUY"), any(), isNull(), eq(BUY_ID))).thenAnswer(inv -> {
            // 주문을 보내는 시점에 이미 pending 이 저장돼 있어야 합니다.
            assertThat(store.current().pendingClientOrderId()).isEqualTo(BUY_ID);
            assertThat(store.current().pendingSide()).isEqualTo("BUY");
            return filled(BUY_ID, "0.00900000", "500.00", "0.000009");
        });

        trader.run();

        verify(client).sendMarketOrder(SYMBOL, "BUY", new BigDecimal("500.00"), null, BUY_ID);
        State s = store.current();
        assertThat(s.hasPending()).isFalse();
        assertThat(s.quantity()).isEqualByComparingTo("0.008991"); // 체결 0.009 - BTC 수수료 0.000009
        assertThat(s.entryPrice()).isGreaterThan(BigDecimal.ZERO);
    }

    @Test
    void dry_run이면_주문을_보내지_않는다() {
        props.setDryRun(true);
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));

        trader.run();

        verify(client, never()).sendMarketOrder(anyString(), anyString(), any(), any(), anyString());
        assertThat(store.history).isEmpty();
    }

    @Test
    void 이미_보유중이고_상승추세면_아무것도_하지_않는다() {
        givenCloses(true);
        store.save(State.flat(SYMBOL).withPosition(new BigDecimal("0.01"), new BigDecimal("50000")));

        trader.run();

        verify(client, never()).sendMarketOrder(anyString(), anyString(), any(), any(), anyString());
    }

    @Test
    void 하락추세_보유중이면_기록된_수량과_가용잔고_중_작은_쪽을_stepSize로_내림해_매도한다() {
        givenCloses(false);
        store.save(State.flat(SYMBOL).withPosition(new BigDecimal("0.0089912"), new BigDecimal("55000")));
        when(client.getFreeBalance("BTC")).thenReturn(new BigDecimal("0.5")); // 사용자가 원래 갖고 있던 BTC 포함
        when(client.sendMarketOrder(eq(SYMBOL), eq("SELL"), isNull(), any(), eq(SELL_ID)))
                .thenReturn(filled(SELL_ID, "0.00899", "450.00", null));

        trader.run();

        verify(client).sendMarketOrder(SYMBOL, "SELL", null, new BigDecimal("0.00899"), SELL_ID);
        assertThat(store.current().quantity()).isEqualByComparingTo("0.0000012");
        assertThat(store.current().hasPending()).isFalse();
    }

    @Test
    void 결과를_모르는_실패면_주문을_조회하고_거래소에_있으면_다시_보내지_않는다() {
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));
        when(client.sendMarketOrder(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("timeout"));
        when(client.findOrder(SYMBOL, BUY_ID)).thenReturn(Optional.of(filled(BUY_ID, "0.009", "500", null)));

        trader.run();

        verify(client, times(1)).sendMarketOrder(any(), any(), any(), any(), any());
        assertThat(store.current().quantity()).isEqualByComparingTo("0.008991"); // 수수료 내역이 없으면 0.1% 보수적 추정
    }

    @Test
    void 결과를_모르는_실패후_거래소에_주문이_없으면_한번만_다시_보낸다() {
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));
        when(client.sendMarketOrder(any(), any(), any(), any(), any()))
                .thenThrow(new RuntimeException("timeout"))
                .thenReturn(filled(BUY_ID, "0.009", "500", "0"));
        when(client.findOrder(SYMBOL, BUY_ID)).thenReturn(Optional.empty());

        trader.run();

        verify(client, times(2)).sendMarketOrder(any(), any(), any(), any(), any());
        assertThat(store.current().quantity()).isEqualByComparingTo("0.009"); // BNB로 수수료를 냈으면 BTC 차감 없음
    }

    @Test
    void 두번째_전송도_결과를_모르면_예외를_내고_pending을_남겨둔다() {
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));
        when(client.sendMarketOrder(any(), any(), any(), any(), any())).thenThrow(new RuntimeException("timeout"));
        when(client.findOrder(SYMBOL, BUY_ID)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> trader.run()).isInstanceOf(IllegalStateException.class);

        verify(client, times(2)).sendMarketOrder(any(), any(), any(), any(), any());
        assertThat(store.current().pendingClientOrderId()).isEqualTo(BUY_ID);
    }

    @Test
    void 거래소가_거절하면_다시_보내지_않고_pending을_지운다() {
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));
        when(client.sendMarketOrder(any(), any(), any(), any(), any()))
                .thenThrow(http(400, "{\"code\":-2010,\"msg\":\"Account has insufficient balance\"}"));

        trader.run();

        verify(client, times(1)).sendMarketOrder(any(), any(), any(), any(), any());
        verify(client, never()).findOrder(any(), any());
        assertThat(store.current().hasPending()).isFalse();
        assertThat(store.current().holding()).isFalse();
    }

    @Test
    void 지난_실행의_pending_주문이_체결돼_있으면_반영하고_같은_날_다시_사지_않는다() {
        givenCloses(true);
        store.save(State.flat(SYMBOL).withPending(BUY_ID, "BUY"));
        when(client.findOrder(SYMBOL, BUY_ID)).thenReturn(Optional.of(filled(BUY_ID, "0.009", "500", null)));

        trader.run();

        verify(client, never()).sendMarketOrder(any(), any(), any(), any(), any());
        assertThat(store.current().holding()).isTrue();
        assertThat(store.current().hasPending()).isFalse();
    }

    @Test
    void 지난_실행의_pending_주문이_거래소에_없으면_기록만_지우고_정상_판단한다() {
        givenCloses(true);
        store.save(State.flat(SYMBOL).withPending(BUY_ID, "BUY"));
        when(client.findOrder(SYMBOL, BUY_ID)).thenReturn(Optional.empty());
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));
        when(client.sendMarketOrder(any(), any(), any(), any(), any())).thenReturn(filled(BUY_ID, "0.009", "500", "0"));

        trader.run();

        verify(client, times(1)).sendMarketOrder(SYMBOL, "BUY", new BigDecimal("500.00"), null, BUY_ID);
        assertThat(store.current().holding()).isTrue();
    }

    @Test
    void 테스트용_강제_판단은_운영_주소에서_시작을_거부한다() {
        props.setTestForceTrend("bullish");
        props.getApi().setUrl("https://api.binance.com");

        assertThatThrownBy(() -> trader.validateTestOptions()).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 테스트용_강제_판단은_testnet에서_SMA_대신_쓰인다() {
        props.setTestForceTrend("bullish");
        trader.validateTestOptions(); // 기본 주소는 testnet 이므로 통과
        givenCloses(false); // 실제 판단은 하락
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("1000"));
        when(client.sendMarketOrder(any(), any(), any(), any(), any())).thenReturn(filled(BUY_ID, "0.009", "500", "0"));

        trader.run();

        verify(client).sendMarketOrder(SYMBOL, "BUY", new BigDecimal("500.00"), null, BUY_ID);
    }

    @Test
    void 금액이_최소주문금액보다_작으면_주문하지_않는다() {
        givenCloses(true);
        when(client.getFreeBalance("USDT")).thenReturn(new BigDecimal("8")); // 50% = 4 < 5

        trader.run();

        verify(client, never()).sendMarketOrder(any(), any(), any(), any(), any());
    }
}
