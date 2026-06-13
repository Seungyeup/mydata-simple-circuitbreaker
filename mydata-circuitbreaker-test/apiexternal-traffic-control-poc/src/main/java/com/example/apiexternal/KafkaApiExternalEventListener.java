package com.example.apiexternal;

import java.net.InetAddress;
import java.util.concurrent.atomic.AtomicLong;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] ★ 레벨 전이 → Kafka 전송 리스너 ★
//   → onLevelChanged(상태 변경)를 받아 이벤트로 만들어 publisher 로 바로 보낸다.
//   → ★ 앱이 직접 스레드를 만들지 않는다(BXM 제약). 비동기 전송은 KafkaProducer 의
//     '내부 Sender 스레드'(라이브러리 소유)가 담당한다.
//   → ★★ 전제: publisher.publish() 가 non-blocking 이어야 한다 ★★
//     onLevelChanged 는 state lock 안에서 호출되므로, 여기서 블록되면 그 기관 호출 판정이 멈춘다.
//     KafkaProducerEventPublisher 는 max.block.ms=0 으로 이 전제를 보장한다(블록 대신 즉시 예외).
//   → 거부(onCallRejected)는 고빈도라 Kafka 로 쏘지 않는다 — 위임 리스너로만 전달(카운팅용).
// =============================================================================

/**
 * 기관 레벨 전이를 Kafka(또는 임의 publisher)로 전송하는 이벤트 리스너.
 *
 * <p>구성: {@code 이 리스너} → {@link ApiExternalEventPublisher publisher(non-blocking 전송)}
 * → Kafka(내부 Sender 스레드가 실제 송신) → Logstash → Elasticsearch.</p>
 *
 * <p>기존 리스너(예: {@link LoggingApiExternalEventListener})를 {@code delegate} 로 감싸,
 * 로그/거부카운터는 그대로 유지하면서 Kafka 전송만 더한다(데코레이터).</p>
 *
 * <p><b>왜 큐/디스패처 스레드가 없나:</b> 앱이 별도 스레드를 만들 수 없는 프레임워크(BXM)에 맞춰,
 * 전송의 비동기성은 KafkaProducer 내부 스레드에 맡기고, 호출부(이 리스너)는 절대 블록하지 않도록
 * publisher 를 non-blocking(max.block.ms=0)으로 구성하는 방식을 택했다.</p>
 */
public final class KafkaApiExternalEventListener implements ApiExternalEventListener {

    // 기존 동작(로그/거부 카운팅)을 그대로 이어받을 위임 리스너(null 가능).
    private final ApiExternalEventListener delegate;
    // 실제 전송 구현. ★ non-blocking 이어야 한다(주석 참고).
    private final ApiExternalEventPublisher publisher;
    // 이 인스턴스(pod) 식별자. 멀티 인스턴스 구분용으로 이벤트에 실린다.
    private final String podId;
    // 전송 실패/거절로 드롭한 이벤트 누적(모니터링용). 0 이 아니면 Kafka 상태/설정 점검 신호.
    private final AtomicLong droppedEvents = new AtomicLong(0L);

    /**
     * @param delegate  기존 리스너(로그/거부 카운팅). null 이면 위임 생략.
     * @param publisher 실제 전송 구현(★ non-blocking 이어야 함 — KafkaProducerEventPublisher 권장)
     * @param podId     인스턴스 식별자(null/빈값이면 hostname 으로 자동 결정)
     */
    public KafkaApiExternalEventListener(ApiExternalEventListener delegate,
                                         ApiExternalEventPublisher publisher,
                                         String podId) {
        this.delegate = delegate;
        this.publisher = publisher;
        this.podId = (podId == null || podId.length() == 0) ? resolvePodId() : podId;
    }

    /**
     * 레벨 전이 발생 시 호출(★ state lock 안). 위임 처리 후, 이벤트를 만들어 즉시 전송한다.
     * publisher 가 non-blocking 이므로 lock 점유는 "JSON 생성 + 버퍼 append" 수준의 µs 로 끝난다.
     * (전이는 저빈도 이벤트라 매 요청 핫패스에는 영향이 없다.)
     */
    @Override
    public void onLevelChanged(String orgCode, ApiExternalLevel from, ApiExternalLevel to,
                               MetricsSnapshot snapshot) {
        // 1) 기존 동작(로그 등) 유지.
        if (delegate != null) {
            delegate.onLevelChanged(orgCode, from, to, snapshot);
        }
        // 2) 이벤트 생성 + 즉시 전송(non-blocking). 시각은 여기서 한 번 찍는다.
        ApiExternalStateEvent event = new ApiExternalStateEvent(
                podId, orgCode, from, to, snapshot, System.currentTimeMillis());
        try {
            publisher.publish(event.getOrgCode(), event.toJson());
        } catch (Exception e) {
            // 전송 실패(메타데이터 미준비/버퍼풀/브로커 장애 등)는 드롭하고 카운트만.
            //  ★ 절대 다시 던지지 않는다 — 호출 제어가 모니터링 때문에 깨지면 안 된다.
            //  (changeLevel 도 한 번 더 감싸 두지만, 여기서 끝내는 게 의도가 명확하다.)
            droppedEvents.incrementAndGet();
        }
    }

    /** 거부 이벤트는 Kafka 로 안 보낸다(고빈도). 위임 리스너로만 전달(거부 카운팅 유지). */
    @Override
    public void onCallRejected(String orgCode, ApiExternalLevel level, boolean enforced) {
        if (delegate != null) {
            delegate.onCallRejected(orgCode, level, enforced);
        }
    }

    /** 드롭된 이벤트 누적(모니터링용). 0 이 아니면 큐 없는 구조상 전송 실패가 났다는 신호. */
    public long getDroppedEvents() {
        return droppedEvents.get();
    }

    /** podId 미지정 시 hostname 으로 결정. 실패하면 "unknown". */
    private static String resolvePodId() {
        // 컨테이너 환경은 보통 HOSTNAME 환경변수에 pod 이름이 들어온다.
        String fromEnv = System.getenv("HOSTNAME");
        if (fromEnv != null && fromEnv.length() > 0) {
            return fromEnv;
        }
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
