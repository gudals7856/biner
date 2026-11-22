package com.biner.order.event;

/**
 * 사용자 데이터 스트림(체결 알림) 웹소켓이 연결(또는 재연결)되었을 때 발행됩니다.
 * 연결이 끊긴 동안 놓친 체결이 있을 수 있으므로, 이 이벤트를 받으면 거래소와 DB 포지션을 대조합니다.
 */
public record UserDataStreamConnectedEvent() {
}
