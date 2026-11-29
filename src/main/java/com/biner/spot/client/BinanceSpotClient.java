package com.biner.spot.client;

import com.biner.spot.config.SpotTrendProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 바이낸스 현물 API 클라이언트.
 *
 * 주문 전송({@link #sendMarketOrder})에는 재시도를 걸지 않습니다. 타임아웃 뒤 재전송하면 중복 체결될 수 있고,
 * 현물의 newClientOrderId 는 '미체결 주문 사이에서만' 고유하므로 이미 체결된 주문과 같은 ID로 다시 보내면 또 체결됩니다.
 * 결과를 모를 때는 반드시 {@link #findOrder}로 확인한 뒤에만 다시 보내야 합니다.
 */
@Slf4j
@Component
@Profile("spot")
public class BinanceSpotClient {

    private static final int ORDER_DOES_NOT_EXIST = -2013;
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

    private final WebClient webClient;
    private final SpotTrendProperties props;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public BinanceSpotClient(WebClient.Builder builder, SpotTrendProperties props) {
        this.webClient = builder.build();
        this.props = props;
    }

    /** 일봉 종가 하나 */
    public record DailyClose(LocalDate day, BigDecimal close) {}

    /**
     * 최근 '마감된' 일봉 종가를 오래된 것부터 반환합니다. 아직 진행 중인 오늘 봉은 제외합니다.
     */
    @RateLimiter(name = "binanceApi")
    @Retry(name = "binanceApi")
    public List<DailyClose> getClosedDailyCloses(String symbol, int count) {
        String body = webClient.get()
                .uri(props.getMarketDataUrl() + "/api/v3/klines?symbol=" + symbol + "&interval=1d&limit=" + (count + 1))
                .retrieve().bodyToMono(String.class).block(HTTP_TIMEOUT);
        long now = Instant.now().toEpochMilli();
        List<DailyClose> closes = new ArrayList<>();
        for (JsonNode k : readTree(body)) {
            long closeTime = k.get(6).asLong();
            if (closeTime >= now) {
                continue; // 진행 중인 봉
            }
            LocalDate day = Instant.ofEpochMilli(k.get(0).asLong()).atZone(ZoneOffset.UTC).toLocalDate();
            closes.add(new DailyClose(day, new BigDecimal(k.get(4).asText())));
        }
        return closes.size() > count ? closes.subList(closes.size() - count, closes.size()) : closes;
    }

    @RateLimiter(name = "binanceApi")
    @Retry(name = "binanceApi")
    public SymbolRules getSymbolRules(String symbol) {
        String body = webClient.get()
                .uri(props.getApi().getUrl() + "/api/v3/exchangeInfo?symbol=" + symbol)
                .retrieve().bodyToMono(String.class).block(HTTP_TIMEOUT);
        BigDecimal step = BigDecimal.ZERO, minQty = BigDecimal.ZERO, minNotional = BigDecimal.ZERO;
        for (JsonNode f : readTree(body).get("symbols").get(0).get("filters")) {
            switch (f.get("filterType").asText()) {
                case "LOT_SIZE" -> {
                    step = new BigDecimal(f.get("stepSize").asText());
                    minQty = new BigDecimal(f.get("minQty").asText());
                }
                case "NOTIONAL", "MIN_NOTIONAL" -> minNotional = new BigDecimal(f.get("minNotional").asText());
                default -> { }
            }
        }
        return new SymbolRules(step, minQty, minNotional);
    }

    /** 자산의 가용(free) 잔고 */
    @RateLimiter(name = "binanceApi")
    @Retry(name = "binanceApi")
    public BigDecimal getFreeBalance(String asset) {
        String body = webClient.get()
                .uri(props.getApi().getUrl() + "/api/v3/account?" + sign("omitZeroBalances=true&timestamp=" + now()))
                .header("X-MBX-APIKEY", props.getApi().getKey())
                .retrieve().bodyToMono(String.class).block(HTTP_TIMEOUT);
        for (JsonNode b : readTree(body).get("balances")) {
            if (asset.equals(b.get("asset").asText())) {
                return new BigDecimal(b.get("free").asText());
            }
        }
        return BigDecimal.ZERO;
    }

    /**
     * 시장가 주문을 한 번만 보냅니다. (재시도 없음)
     * 매수는 금액(quoteOrderQty), 매도는 수량(quantity)으로 보냅니다.
     */
    @RateLimiter(name = "binanceApi")
    public SpotOrder sendMarketOrder(String symbol, String side, BigDecimal quoteOrderQty, BigDecimal quantity,
                                     String clientOrderId) {
        StringBuilder q = new StringBuilder()
                .append("symbol=").append(symbol)
                .append("&side=").append(side)
                .append("&type=MARKET")
                .append("&newClientOrderId=").append(clientOrderId)
                .append("&newOrderRespType=FULL");
        if (quoteOrderQty != null) {
            q.append("&quoteOrderQty=").append(quoteOrderQty.toPlainString());
        } else {
            q.append("&quantity=").append(quantity.toPlainString());
        }
        q.append("&timestamp=").append(now());
        log.info("현물 주문 전송: {}", q);

        String body = webClient.post()
                .uri(props.getApi().getUrl() + "/api/v3/order?" + sign(q.toString()))
                .header("X-MBX-APIKEY", props.getApi().getKey())
                .retrieve().bodyToMono(String.class).block(HTTP_TIMEOUT);
        return parseOrder(readTree(body), symbol);
    }

    /**
     * clientOrderId 로 주문을 조회합니다.
     * @return 거래소에 없으면 empty
     * @throws RuntimeException 조회 자체가 실패한 경우 (접수 여부를 알 수 없음)
     */
    @RateLimiter(name = "binanceApi")
    @Retry(name = "binanceApi")
    public Optional<SpotOrder> findOrder(String symbol, String clientOrderId) {
        try {
            String body = webClient.get()
                    .uri(props.getApi().getUrl() + "/api/v3/order?"
                            + sign("symbol=" + symbol + "&origClientOrderId=" + clientOrderId + "&timestamp=" + now()))
                    .header("X-MBX-APIKEY", props.getApi().getKey())
                    .retrieve().bodyToMono(String.class).block(HTTP_TIMEOUT);
            return Optional.of(parseOrder(readTree(body), symbol));
        } catch (WebClientResponseException e) {
            if (errorCode(e) == ORDER_DOES_NOT_EXIST) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /** 4xx 응답이면 거래소가 주문을 거절한 것(접수 안 됨)으로 확정할 수 있습니다. */
    public static boolean isRejectedByExchange(Throwable t) {
        return t instanceof WebClientResponseException e && e.getStatusCode().is4xxClientError();
    }

    private SpotOrder parseOrder(JsonNode node, String symbol) {
        String base = symbol.endsWith(props.getQuoteAsset())
                ? symbol.substring(0, symbol.length() - props.getQuoteAsset().length()) : props.getBaseAsset();
        BigDecimal baseCommission = null;
        if (node.has("fills")) {
            baseCommission = BigDecimal.ZERO;
            for (JsonNode fill : node.get("fills")) {
                if (base.equals(fill.get("commissionAsset").asText())) {
                    baseCommission = baseCommission.add(new BigDecimal(fill.get("commission").asText()));
                }
            }
        }
        return new SpotOrder(
                node.get("clientOrderId").asText(),
                node.get("status").asText(),
                new BigDecimal(node.get("executedQty").asText()),
                new BigDecimal(node.get("cummulativeQuoteQty").asText()),
                baseCommission);
    }

    private int errorCode(WebClientResponseException e) {
        try {
            JsonNode node = objectMapper.readTree(e.getResponseBodyAsString());
            return node.has("code") ? node.get("code").asInt() : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body);
        } catch (Exception e) {
            throw new IllegalStateException("응답 파싱 실패: " + body, e);
        }
    }

    private long now() {
        return Instant.now().toEpochMilli();
    }

    private String sign(String query) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(props.getApi().getSecret().getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] bytes = mac.doFinal(query.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : bytes) {
                hex.append(String.format("%02x", b));
            }
            return query + "&signature=" + hex;
        } catch (Exception e) {
            throw new IllegalStateException("메시지 서명 불가", e);
        }
    }
}
