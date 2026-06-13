package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 기본 publisher 구현(Kafka 없이 동작 확인용)
//   → 실제 Kafka client 가 붙기 전까지, 또는 로컬/테스트에서 이벤트 흐름을 눈으로 보려고 쓴다.
//   → 운영에서는 KafkaProducer 구현(ApiExternalEventPublisher 주석의 예시)으로 교체한다.
// =============================================================================

/**
 * 이벤트를 표준출력으로 찍기만 하는 기본 publisher. (전송 매체 미연동 상태의 자리표시자)
 */
public final class LoggingEventPublisher implements ApiExternalEventPublisher {

    @Override
    public void publish(String key, String json) {
        // 디스패처 스레드에서 호출됨(호출 제어 lock 밖) — 여기서는 블록/IO 무방.
        System.out.println("[ApiExternalEvent] key=" + key + " payload=" + json);
    }

    @Override
    public void close() {
        // 정리할 자원 없음.
    }
}
