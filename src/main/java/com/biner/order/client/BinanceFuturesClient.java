package com.biner.order.client;

import com.biner.order.client.dto.AccountBalanceResponse;
import com.biner.order.client.dto.ExchangePosition;
import com.biner.order.client.dto.OrderRequest;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.resilience4j.circuitbreaker.annotation.CircuitBreaker;
import io.github.resilience4j.ratelimiter.annotation.RateLimiter;
import io.github.resilience4j.retry.annotation.Retry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientResponseException;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.Consumer;

/**
 * 바이낸스 선물 거래소 API와 직접 통신하는 클라이언트입니다.
 *
 * 주문 전송({@link #sendOrder})에는 의도적으로 @Retry를 걸지 않습니다.
 * 타임아웃 뒤 재전송하면 이미 체결된 주문이 중복될 수 있기 때문입니다.
 * 재시도는 OrderExecutionService가 clientOrderId로 체결 여부를 먼저 확인한 뒤에만 수행합니다.
 */
@Slf4j
@Component
public class BinanceFuturesClient {

    /** 바이낸스 에러 코드: 주문이 존재하지 않음 */
    private static final int ORDER_DOES_NOT_EXIST = -2013;
    private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);

    private final WebClient webClient;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient wsHttpClient = HttpClient.newHttpClient();

    @Value("${binance.api.key:dummy}")
    private String apiKey;

    @Value("${binance.api.secret:dummy}")
    private String apiSecret;

    @Value("${binance.api.url:https://testnet.binancefuture.com}")
    private String baseUrl;

    @Value("${binance.ws.user-stream-url:wss://stream.binancefuture.com/ws}")
    private String userStreamUrl;

    public BinanceFuturesClient(WebClient.Builder webClientBuilder) {
        this.webClient = webClientBuilder.build();
    }

    /**
     * 특정 심볼의 레버리지 배율을 설정합니다. (같은 값으로 여러 번 호출해도 결과가 같으므로 재시도 허용)
     */
    @RateLimiter(name = "binanceApi")
    @CircuitBreaker(name = "binanceApi")
    @Retry(name = "binanceApi")
    public String setLeverage(String symbol, int leverage) {
        String query = sign(String.format("symbol=%s&leverage=%d&timestamp=%d", symbol, leverage, now()));
        log.info("레버리지 설정 요청: {} {}x", symbol, leverage);

        return webClient.post()
                .uri(baseUrl + "/fapi/v1/leverage?" + query)
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(String.class)
                .block(HTTP_TIMEOUT);
    }

    /**
     * 바이낸스 계좌의 자산 정보를 조회합니다.
     */
    @RateLimiter(name = "binanceApi")
    @CircuitBreaker(name = "binanceApi")
    @Retry(name = "binanceApi")
    public AccountBalanceResponse getAccountBalance() {
        String query = sign("timestamp=" + now());
        log.debug("바이낸스 계좌 정보 조회 요청...");

        return webClient.get()
                .uri(baseUrl + "/fapi/v2/account?" + query)
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(AccountBalanceResponse.class)
                .block(HTTP_TIMEOUT);
    }

    /**
     * 주문을 한 번만 전송합니다. 재시도와 fallback이 없으므로 실패하면 예외가 그대로 전달됩니다.
     * 호출하는 쪽은 실패 시 {@link #findOrder}로 실제 접수 여부를 확인해야 합니다.
     */
    @RateLimiter(name = "binanceApi")
    @CircuitBreaker(name = "binanceApi")
    public String sendOrder(OrderRequest request) {
        StringBuilder q = new StringBuilder()
                .append("symbol=").append(request.symbol())
                .append("&side=").append(request.side())
                .append("&type=").append(request.type())
                .append("&newClientOrderId=").append(request.clientOrderId());

        if (request.closePosition()) {
            q.append("&closePosition=true");
        } else {
            q.append("&quantity=").append(request.quantity().toPlainString());
            if (request.reduceOnly()) {
                q.append("&reduceOnly=true");
            }
        }
        if (request.stopPrice() != null) {
            q.append("&stopPrice=").append(request.stopPrice().toPlainString());
        }
        q.append("&timestamp=").append(now());

        log.info("바이낸스로 주문 전송: {}", q);

        return webClient.post()
                .uri(baseUrl + "/fapi/v1/order?" + sign(q.toString()))
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(String.class)
                .block(HTTP_TIMEOUT);
    }

    /**
     * clientOrderId로 주문을 조회합니다.
     * @return 주문이 존재하면 응답 JSON, 거래소에 없는 주문이면 Optional.empty()
     * @throws RuntimeException 조회 자체가 실패한 경우 (접수 여부를 알 수 없음)
     */
    @RateLimiter(name = "binanceApi")
    @Retry(name = "binanceApi")
    public Optional<String> findOrder(String symbol, String clientOrderId) {
        String query = sign(String.format("symbol=%s&origClientOrderId=%s&timestamp=%d", symbol, clientOrderId, now()));
        try {
            String body = webClient.get()
                    .uri(baseUrl + "/fapi/v1/order?" + query)
                    .header("X-MBX-APIKEY", apiKey)
                    .retrieve()
                    .bodyToMono(String.class)
                    .block(HTTP_TIMEOUT);
            return Optional.ofNullable(body);
        } catch (WebClientResponseException e) {
            if (binanceErrorCode(e) == ORDER_DOES_NOT_EXIST) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * 심볼의 모든 미체결 주문을 취소합니다. (반복 호출해도 안전하므로 재시도 허용)
     */
    @RateLimiter(name = "binanceApi")
    @CircuitBreaker(name = "binanceApi", fallbackMethod = "cancelFallback")
    @Retry(name = "binanceApi")
    public String cancelAllOpenOrders(String symbol) {
        String query = sign(String.format("symbol=%s&timestamp=%d", symbol, now()));
        log.info("심볼에 대한 모든 대기 주문 취소: {}", symbol);

        return webClient.delete()
                .uri(baseUrl + "/fapi/v1/allOpenOrders?" + query)
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(String.class)
                .block(HTTP_TIMEOUT);
    }

    /**
     * 거래소에 실제로 열려 있는 포지션을 조회합니다. (one-way 모드 기준)
     */
    @RateLimiter(name = "binanceApi")
    @CircuitBreaker(name = "binanceApi")
    @Retry(name = "binanceApi")
    public ExchangePosition getPosition(String symbol) {
        String query = sign(String.format("symbol=%s&timestamp=%d", symbol, now()));
        String body = webClient.get()
                .uri(baseUrl + "/fapi/v2/positionRisk?" + query)
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(String.class)
                .block(HTTP_TIMEOUT);
        try {
            for (JsonNode node : objectMapper.readTree(body)) {
                if (symbol.equals(node.get("symbol").asText())) {
                    return new ExchangePosition(
                            symbol,
                            new BigDecimal(node.get("positionAmt").asText()),
                            new BigDecimal(node.get("entryPrice").asText()));
                }
            }
            return new ExchangePosition(symbol, BigDecimal.ZERO, BigDecimal.ZERO);
        } catch (Exception e) {
            throw new IllegalStateException("포지션 조회 응답 파싱 실패: " + body, e);
        }
    }

    /**
     * 사용자 데이터 스트림용 Listen Key를 발급받습니다. 이미 유효한 키가 있으면 같은 키가 반환됩니다.
     */
    @RateLimiter(name = "binanceApi")
    @CircuitBreaker(name = "binanceApi")
    @Retry(name = "binanceApi")
    public String getListenKey() {
        log.info("Listen Key 발급 요청...");
        String response = webClient.post()
                .uri(baseUrl + "/fapi/v1/listenKey")
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(String.class)
                .block(HTTP_TIMEOUT);
        try {
            return objectMapper.readTree(response).get("listenKey").asText();
        } catch (Exception e) {
            throw new IllegalStateException("Listen Key 파싱 실패", e);
        }
    }

    /**
     * Listen Key의 유효기간(60분)을 연장합니다. 30분마다 호출해야 합니다.
     */
    @RateLimiter(name = "binanceApi")
    @Retry(name = "binanceApi")
    public void keepAliveListenKey() {
        webClient.put()
                .uri(baseUrl + "/fapi/v1/listenKey")
                .header("X-MBX-APIKEY", apiKey)
                .retrieve()
                .bodyToMono(String.class)
                .block(HTTP_TIMEOUT);
        log.debug("Listen Key 유효기간을 연장했습니다.");
    }

    /**
     * 사용자 데이터 스트림 웹소켓을 엽니다.
     *
     * @param listenKey       발급받은 Listen Key
     * @param messageConsumer 완성된 메시지(JSON 문자열)를 처리할 콜백
     * @param closed          연결이 끊기면 완료(정상 종료) 또는 예외 완료(오류)되는 Future.
     *                        호출하는 쪽은 이 Future를 기다렸다가 재연결해야 합니다.
     * @return 열린 웹소켓 (직접 닫을 때 사용)
     */
    public WebSocket openUserDataStream(String listenKey, Consumer<String> messageConsumer, CompletableFuture<Void> closed) {
        String webSocketUrl = userStreamUrl + "/" + listenKey;
        log.info("사용자 데이터 웹소켓에 연결합니다: {}/****", userStreamUrl);

        return wsHttpClient.newWebSocketBuilder()
                .buildAsync(URI.create(webSocketUrl), new WebSocket.Listener() {
                    private final StringBuilder buffer = new StringBuilder();

                    @Override
                    public void onOpen(WebSocket webSocket) {
                        log.info("사용자 데이터 웹소켓 연결 성공");
                        webSocket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
                        // 메시지가 여러 조각으로 나뉘어 올 수 있으므로 마지막 조각까지 모은 뒤 처리합니다.
                        buffer.append(data);
                        if (last) {
                            String message = buffer.toString();
                            buffer.setLength(0);
                            messageConsumer.accept(message);
                        }
                        webSocket.request(1);
                        return null;
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
                        log.warn("사용자 데이터 웹소켓 종료. 상태코드: {}, 원인: {}", statusCode, reason);
                        closed.complete(null);
                        return null;
                    }

                    @Override
                    public void onError(WebSocket webSocket, Throwable error) {
                        log.error("사용자 데이터 웹소켓 오류", error);
                        closed.completeExceptionally(error);
                    }
                })
                .join();
    }

    public String cancelFallback(String symbol, Throwable t) {
        log.error("주문 취소 Fallback 발동. 심볼={}. 원인: {}", symbol, t.getMessage());
        return "FALLBACK_TRIGGERED";
    }

    /**
     * 바이낸스 에러 응답 본문({"code":-2013,"msg":"..."})에서 에러 코드를 꺼냅니다. 없으면 0.
     */
    public int binanceErrorCode(WebClientResponseException e) {
        try {
            JsonNode node = objectMapper.readTree(e.getResponseBodyAsString());
            return node.has("code") ? node.get("code").asInt() : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    private long now() {
        return Instant.now().toEpochMilli();
    }

    private String sign(String query) {
        return query + "&signature=" + hmacSha256(query, apiSecret);
    }

    private String hmacSha256(String data, String key) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] bytes = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            StringBuilder hash = new StringBuilder();
            for (byte b : bytes) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hash.append('0');
                hash.append(hex);
            }
            return hash.toString();
        } catch (Exception e) {
            throw new IllegalStateException("메시지 서명 불가", e);
        }
    }
}
