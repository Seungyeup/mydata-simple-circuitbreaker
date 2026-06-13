package com.example.apiexternal;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;

import java.time.Duration;
import java.util.Properties;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — ApiExternalEventPublisher 의 Kafka 구현
//   → 상태 전이 이벤트(JSON)를 Kafka 토픽으로 보낸다.
//   → ★ 이 publish() 는 디스패처 스레드에서만 호출된다(호출 제어 lock 밖)이므로 블로킹 무방.
//   → key=기관코드 → 같은 기관 이벤트가 같은 파티션 → 다운스트림(ES)에서 "최신=현재 상태" 보장.
// =============================================================================

/**
 * Kafka 로 상태 이벤트를 전송하는 publisher.
 *
 * <p>운영에서는 보통 공용 KafkaProducer 를 주입해 쓰지만, 데모 편의를 위해
 * bootstrap/topic 만으로 자체 producer 를 만드는 생성자도 제공한다.</p>
 */
public final class KafkaProducerEventPublisher implements ApiExternalEventPublisher {

    // 실제 전송 producer.
    private final Producer<String, String> producer;
    // 전송 대상 토픽.
    private final String topic;
    // 이 publisher 가 producer 를 직접 만들었는지(만들었다면 close 시 함께 닫는다).
    private final boolean ownsProducer;

    /**
     * bootstrap/topic 으로 producer 를 직접 만들어 쓰는 생성자(데모/단독 실행용).
     *
     * @param bootstrapServers 예: "localhost:9092"
     * @param topic            예: "apiexternal-state"
     */
    public KafkaProducerEventPublisher(String bootstrapServers, String topic) {
        Properties props = new Properties();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        // 상태 이벤트는 저빈도라 강한 보장보다 단순함 우선: acks=1, 약간의 재시도.
        props.put(ProducerConfig.ACKS_CONFIG, "1");
        props.put(ProducerConfig.RETRIES_CONFIG, 3);
        props.put(ProducerConfig.LINGER_MS_CONFIG, 20);
        // ★★ 핵심: max.block.ms=0 → send() 가 절대 블록하지 않는다 ★★
        //   onLevelChanged(=상태 lock 안)에서 직접 send() 를 불러도 안전한 이유가 이것이다.
        //   메타데이터 미준비/버퍼풀이면 블록 대신 즉시 예외를 던지고(=호출부가 드롭),
        //   실제 네트워크 전송은 Kafka 클라이언트의 '내부 Sender 스레드'가 비동기로 처리한다
        //   (앱이 만든 스레드가 아니므로 BXM 의 스레드 생성 제약과 무관).
        //   참고: 기동 직후 메타데이터가 적재되기 전 첫 1~2건은 드롭될 수 있으나(곧 자가회복),
        //   모니터링 사이드채널이라 호출제어 안전을 위해 감수한다.
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 0);
        this.producer = new KafkaProducer<String, String>(props);
        this.topic = topic;
        this.ownsProducer = true;
    }

    /**
     * 외부에서 만든 공용 producer 를 주입받는 생성자(운영 권장).
     *
     * @param producer 공용 KafkaProducer
     * @param topic    전송 대상 토픽
     */
    public KafkaProducerEventPublisher(Producer<String, String> producer, String topic) {
        this.producer = producer;
        this.topic = topic;
        this.ownsProducer = false;
    }

    @Override
    public void publish(String key, String json) {
        // 비동기 send(내부 버퍼 적재). 결과를 기다리지 않는다 — 실패는 디스패처가 로깅.
        producer.send(new ProducerRecord<String, String>(topic, key, json));
    }

    @Override
    public void close() {
        // 버퍼에 남은 것 전송 후, 자체 생성한 producer 만 닫는다(주입받은 건 소유자가 닫음).
        try {
            producer.flush();
        } finally {
            if (ownsProducer) {
                producer.close(Duration.ofSeconds(5));
            }
        }
    }
}
