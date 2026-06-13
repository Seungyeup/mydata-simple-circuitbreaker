package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 전송 계층 SPI(seam)
//   → "이벤트 1건을 실제로 어디론가 보낸다"의 추상화. 이 PoC 는 Kafka client 의존성이 없으므로,
//     실제 운영에서는 이 인터페이스를 KafkaProducer 로 구현해 끼운다.
//   → ★ 이 메서드는 백그라운드 디스패처 스레드에서만 호출된다(호출 제어 lock 밖). 그래서
//     여기서는 블록(네트워크 전송)해도 된다 — 호출 판정에 영향을 주지 않는다.
// =============================================================================

/**
 * 상태 이벤트 전송 SPI. 구현체가 실제 전송 매체(Kafka/HTTP/파일 등)를 담당한다.
 *
 * <p><b>구현 예(운영, 그쪽 앱에서):</b></p>
 * <pre>
 * public final class KafkaProducerEventPublisher implements ApiExternalEventPublisher {
 *     private final org.apache.kafka.clients.producer.KafkaProducer&lt;String,String&gt; producer;
 *     private final String topic;
 *     // ...생성자에서 producer/topic 주입...
 *     public void publish(String key, String json) {
 *         producer.send(new ProducerRecord&lt;&gt;(topic, key, json)); // 비동기 send
 *     }
 *     public void close() { producer.flush(); producer.close(); }
 * }
 * </pre>
 */
public interface ApiExternalEventPublisher {

    /**
     * 이벤트 1건을 전송한다. 디스패처 스레드에서 호출되므로 블로킹 전송이 허용된다.
     * 예외를 던지면 디스패처가 잡아서 로깅하고 계속 진행한다(디스패처는 죽지 않는다).
     *
     * @param key     파티셔닝/순서 보장용 key (기관코드)
     * @param json    전송 페이로드(ES 색인용 JSON 1줄)
     * @throws Exception 전송 실패 시
     */
    void publish(String key, String json) throws Exception;

    /** 종료 시 자원 정리(flush/close). 기본은 아무것도 안 함. */
    void close();
}
