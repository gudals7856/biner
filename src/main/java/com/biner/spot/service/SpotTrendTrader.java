package com.biner.spot.service;

import com.biner.notification.service.NotificationService;
import com.biner.spot.client.BinanceSpotClient;
import com.biner.spot.client.BinanceSpotClient.DailyClose;
import com.biner.spot.client.SpotOrder;
import com.biner.spot.client.SymbolRules;
import com.biner.spot.config.SpotTrendProperties;
import com.biner.spot.domain.TrendRule;
import com.biner.spot.store.SpotPositionStore;
import com.biner.spot.store.SpotPositionStore.State;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.function.Supplier;

/**
 * 현물 일봉 추세추종 봇.
 * 매일 UTC 00:00 일봉이 마감된 직후, 마감된 종가가 SMA(N) 위면 보유하고 아래면 정리합니다.
 *
 * 안전장치
 * - 주문 ID는 '판단한 일봉 날짜 + 방향'으로 고정합니다. 같은 날 여러 번 실행돼도 같은 주문을 가리킵니다.
 * - 주문을 보내기 전에 pending 으로 DB에 먼저 기록합니다. 체결 직후 앱이 죽어도 다음 실행에서 거래소를 조회해 맞춥니다.
 * - 결과를 모르는 실패(타임아웃·5xx)는 주문 조회로 확인하고, 거래소에 없을 때만 한 번 다시 보냅니다. 4xx 거절은 다시 보내지 않습니다.
 * - 봇이 산 수량만 팝니다. 계좌에 원래 있던 코인은 건드리지 않습니다.
 * - dry-run(기본) 에서는 주문을 보내지 않고 판단만 알립니다.
 */
@Slf4j
@Service
@Profile("spot")
@RequiredArgsConstructor
public class SpotTrendTrader {

    static final DateTimeFormatter DAY = DateTimeFormatter.BASIC_ISO_DATE;

    private final BinanceSpotClient client;
    private final SpotPositionStore store;
    private final SpotTrendProperties props;
    private final NotificationService notifier;

    /** 테스트용 강제 판단은 testnet 주문 주소에서만 허용합니다. */
    @jakarta.annotation.PostConstruct
    void validateTestOptions() {
        if (!props.getTestForceTrend().isBlank() && !props.isTestnet()) {
            throw new IllegalStateException("spot-trend.test-force-trend 는 testnet 에서만 쓸 수 있습니다. 현재 주문 주소: "
                    + props.getApi().getUrl());
        }
    }

    /** 시작할 때 한 번 실행해, 꺼져 있던 동안 놓친 판단과 미확정 주문을 처리합니다. */
    @EventListener(ApplicationReadyEvent.class)
    public void onStartup() {
        log.info("현물 추세추종 시작: {} SMA{}, 비중 {}, dry-run={}, API={}",
                props.getSymbol(), props.getSmaPeriod(), props.getAllocation(), props.isDryRun(), props.getApi().getUrl());
        runSafely();
    }

    /** 일봉 마감(UTC 00:00) 30초 뒤 */
    @Scheduled(cron = "30 0 0 * * *", zone = "UTC")
    public void onDailyClose() {
        runSafely();
    }

    void runSafely() {
        try {
            run();
        } catch (Exception e) {
            log.error("현물 추세추종 실행 실패", e);
            notifier.sendErrorNotification("현물 추세추종 실행 실패 (다음 실행 때 다시 시도합니다)", e);
        }
    }

    synchronized void run() {
        String symbol = props.getSymbol();
        State state = store.find(symbol).orElse(State.flat(symbol));

        // 1. 지난번에 보냈지만 결과를 확정하지 못한 주문부터 정리합니다.
        if (state.hasPending()) {
            state = resolvePending(state);
        }

        // 2. 마감된 일봉으로 추세 판단
        List<DailyClose> closes = client.getClosedDailyCloses(symbol, props.getSmaPeriod());
        if (closes.size() < props.getSmaPeriod()) {
            notifier.sendAlert("현물 추세추종: 일봉이 " + closes.size() + "개뿐이라 SMA" + props.getSmaPeriod() + "를 계산할 수 없습니다.");
            return;
        }
        List<BigDecimal> prices = closes.stream().map(DailyClose::close).toList();
        DailyClose last = closes.get(closes.size() - 1);
        BigDecimal sma = TrendRule.sma(prices, props.getSmaPeriod());
        boolean bullish = TrendRule.isAboveSma(prices, props.getSmaPeriod());
        if (!props.getTestForceTrend().isBlank()) {
            validateTestOptions(); // 실행 중 설정이 바뀌었을 경우까지 다시 확인
            bullish = "bullish".equalsIgnoreCase(props.getTestForceTrend());
            log.warn("⚠️ [testnet 테스트] 판단을 강제로 '{}' 로 지정합니다.", bullish ? "상승 추세" : "하락 추세");
        }
        log.info("[{}] 일봉 종가 {} / SMA{} {} → {}", last.day(), last.close(), props.getSmaPeriod(),
                sma.setScale(2, RoundingMode.HALF_UP), bullish ? "상승 추세" : "하락 추세");

        // 3. 행동
        if (bullish && !state.holding()) {
            buy(state, last, sma);
        } else if (!bullish && state.holding()) {
            sell(state, last, sma);
        } else {
            notifier.sendInfo(String.format("📅 [현물 추세추종 %s] %s: 종가 %s / SMA%d %s → %s",
                    last.day(), symbol, last.close().toPlainString(), props.getSmaPeriod(),
                    sma.setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    state.holding() ? "보유 유지 (" + state.quantity().toPlainString() + ")" : "관망"));
        }
    }

    private void buy(State state, DailyClose last, BigDecimal sma) {
        String symbol = props.getSymbol();
        String id = clientOrderId(last.day(), "BUY");
        SymbolRules rules = client.getSymbolRules(symbol);
        BigDecimal freeQuote = client.getFreeBalance(props.getQuoteAsset());
        BigDecimal quote = freeQuote.multiply(props.getAllocation()).setScale(2, RoundingMode.DOWN);

        if (quote.compareTo(rules.minNotional()) < 0) {
            notifier.sendAlert(String.format("현물 추세추종: 매수 신호지만 금액 %s %s 가 최소 주문 금액 %s 보다 작습니다.",
                    quote.toPlainString(), props.getQuoteAsset(), rules.minNotional().toPlainString()));
            return;
        }
        String summary = String.format("%s 매수 %s %s (가용 %s x %s), 종가 %s > SMA%d %s",
                symbol, quote.toPlainString(), props.getQuoteAsset(), freeQuote.toPlainString(),
                props.getAllocation().toPlainString(), last.close().toPlainString(), props.getSmaPeriod(),
                sma.setScale(2, RoundingMode.HALF_UP).toPlainString());
        if (props.isDryRun()) {
            notifier.sendInfo("🧪 [DRY-RUN] " + summary);
            return;
        }

        store.save(state.withPending(id, "BUY"));
        SpotOrder order = execute(id, () -> client.sendMarketOrder(symbol, "BUY", quote, null, id));
        State updated = order == null ? state.withPosition(state.quantity(), state.entryPrice()) : apply(state, "BUY", order);
        store.save(updated);
        if (order != null) {
            notifier.sendInfo(String.format("🟢 [현물 추세추종] %s\n체결: %s %s @ %s (%s)", summary,
                    order.executedQty().toPlainString(), props.getBaseAsset(),
                    order.averagePrice().setScale(2, RoundingMode.HALF_UP).toPlainString(), order.status()));
        }
    }

    private void sell(State state, DailyClose last, BigDecimal sma) {
        String symbol = props.getSymbol();
        String id = clientOrderId(last.day(), "SELL");
        SymbolRules rules = client.getSymbolRules(symbol);
        BigDecimal freeBase = client.getFreeBalance(props.getBaseAsset());
        if (freeBase.compareTo(state.quantity().multiply(new BigDecimal("0.99"))) < 0) {
            notifier.sendAlert(String.format("현물 추세추종: 기록된 보유 수량 %s 보다 가용 %s 잔고 %s 가 적습니다. 가용 수량만 팝니다.",
                    state.quantity().toPlainString(), props.getBaseAsset(), freeBase.toPlainString()));
        }
        BigDecimal quantity = rules.floorQuantity(state.quantity().min(freeBase));
        if (!rules.isTradable(quantity, last.close())) {
            notifier.sendAlert(String.format("현물 추세추종: 매도 신호지만 수량 %s 가 최소 주문 단위보다 작아 팔 수 없습니다. 보유 기록을 비웁니다.",
                    quantity.toPlainString()));
            store.save(state.withPosition(BigDecimal.ZERO, BigDecimal.ZERO));
            return;
        }
        String summary = String.format("%s 매도 %s %s, 종가 %s < SMA%d %s", symbol, quantity.toPlainString(),
                props.getBaseAsset(), last.close().toPlainString(), props.getSmaPeriod(),
                sma.setScale(2, RoundingMode.HALF_UP).toPlainString());
        if (props.isDryRun()) {
            notifier.sendInfo("🧪 [DRY-RUN] " + summary);
            return;
        }

        store.save(state.withPending(id, "SELL"));
        SpotOrder order = execute(id, () -> client.sendMarketOrder(symbol, "SELL", null, quantity, id));
        State updated = order == null ? state.withPosition(state.quantity(), state.entryPrice()) : apply(state, "SELL", order);
        store.save(updated);
        if (order != null) {
            BigDecimal pnl = order.cumulativeQuote().subtract(order.executedQty().multiply(state.entryPrice()));
            notifier.sendInfo(String.format("🔴 [현물 추세추종] %s\n체결: %s @ %s, 손익(수수료 전) %s %s (%s)", summary,
                    order.executedQty().toPlainString(), order.averagePrice().setScale(2, RoundingMode.HALF_UP).toPlainString(),
                    pnl.setScale(2, RoundingMode.HALF_UP).toPlainString(), props.getQuoteAsset(), order.status()));
        }
    }

    /**
     * 주문을 보내고 결과를 돌려줍니다.
     * - 거래소가 거절(4xx): null 반환 (주문 없음 확정)
     * - 결과 모름: 주문 조회 → 있으면 그 결과, 없으면 한 번 더 전송
     * - 그래도 모르면 예외. pending 이 DB에 남아 있으므로 다음 실행에서 조회로 정리됩니다.
     */
    private SpotOrder execute(String id, Supplier<SpotOrder> send) {
        try {
            return send.get();
        } catch (Exception first) {
            if (BinanceSpotClient.isRejectedByExchange(first)) {
                notifier.sendAlert("현물 주문이 거절되었습니다 (" + id + "): " + first.getMessage());
                return null;
            }
            log.warn("주문 결과를 알 수 없습니다 ({}). 거래소에 조회합니다.", id, first);
            var existing = client.findOrder(props.getSymbol(), id);
            if (existing.isPresent()) {
                return existing.get();
            }
            log.info("거래소에 주문이 없음을 확인했습니다. 같은 ID로 한 번 더 보냅니다: {}", id);
            try {
                return send.get();
            } catch (Exception second) {
                if (BinanceSpotClient.isRejectedByExchange(second)) {
                    notifier.sendAlert("현물 주문이 거절되었습니다 (" + id + "): " + second.getMessage());
                    return null;
                }
                throw new IllegalStateException("주문 결과를 확인하지 못했습니다. 다음 실행에서 조회합니다: " + id, second);
            }
        }
    }

    /** DB에 남은 pending 주문을 거래소에서 조회해 상태를 확정합니다. 조회 실패 시 예외(이번 실행 중단). */
    private State resolvePending(State state) {
        String id = state.pendingClientOrderId();
        var order = client.findOrder(props.getSymbol(), id);
        State resolved;
        if (order.isEmpty()) {
            log.info("pending 주문 {} 은 거래소에 없습니다 (전송 전 중단). 기록만 지웁니다.", id);
            resolved = state.withPosition(state.quantity(), state.entryPrice());
        } else if (!order.get().isFinal()) {
            throw new IllegalStateException("pending 주문이 아직 끝나지 않았습니다: " + order.get());
        } else {
            resolved = apply(state, state.pendingSide(), order.get());
            notifier.sendAlert(String.format("현물 추세추종: 확정되지 않았던 주문 %s 를 정리했습니다. 상태 %s, 체결 %s",
                    id, order.get().status(), order.get().executedQty().toPlainString()));
        }
        store.save(resolved);
        return resolved;
    }

    /** 체결 결과를 보유 상태에 반영합니다. (부분 체결 포함) */
    State apply(State state, String side, SpotOrder order) {
        BigDecimal executed = order.executedQty();
        if (executed.signum() == 0) {
            return state.withPosition(state.quantity(), state.entryPrice());
        }
        if ("BUY".equals(side)) {
            BigDecimal commission = order.baseCommission() != null
                    ? order.baseCommission()
                    : executed.multiply(props.getEstimatedFeeRate()); // 체결 내역이 없으면 보수적으로 추정 (덜 팔게 됨)
            BigDecimal received = executed.subtract(commission);
            BigDecimal newQty = state.quantity().add(received);
            BigDecimal cost = state.quantity().multiply(state.entryPrice()).add(order.cumulativeQuote());
            return state.withPosition(newQty, cost.divide(newQty, MathContext.DECIMAL64));
        }
        BigDecimal remaining = state.quantity().subtract(executed).max(BigDecimal.ZERO);
        return state.withPosition(remaining, remaining.signum() == 0 ? BigDecimal.ZERO : state.entryPrice());
    }

    String clientOrderId(LocalDate day, String side) {
        return "trend-" + props.getSymbol() + "-" + day.format(DAY) + "-" + side;
    }
}
