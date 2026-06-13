package com.example.apiexternal;

import org.junit.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

// =============================================================================
// [테스트 코드 / TEST]  ← 운영 코드의 동작을 검증한다(운영에 포함되지 않음).
//   → 레벨 전이 → (비동기) publisher 전송 흐름 검증. JUnit 4, Java 1.8.
//   → 실제 Kafka 없이, 캡처용 publisher(익명 — 테스트에서는 익명 클래스 허용)로 검증한다.
// =============================================================================

/**
 * KafkaApiExternalEventListener 전송 흐름 테스트.
 */
public class KafkaApiExternalEventListenerTest {

    private static ApiExternalCallPolicy fastPolicy() {
        return new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L),
                new RateThreshold(0.30, 0.30),
                new RateThreshold(0.50, 0.50),
                new ThrottleAction(30, 30000L));
    }

    // ── 테스트 K1: 레벨 전이가 비동기로 publisher 까지 전달된다 ────────────────────
    @Test
    public void testK1_levelChangeIsPublishedAsync() throws Exception {
        // 캡처 publisher: 받은 (key, json)을 모으고, 첫 도착 시 latch 를 내린다.
        final List<String> payloads = new CopyOnWriteArrayList<String>();
        final List<String> keys = new CopyOnWriteArrayList<String>();
        final CountDownLatch arrived = new CountDownLatch(1);
        ApiExternalEventPublisher capturing = new ApiExternalEventPublisher() {
            @Override
            public void publish(String key, String json) {
                keys.add(key);
                payloads.add(json);
                arrived.countDown();
            }
            @Override
            public void close() {
            }
        };

        // delegate=null(로그 생략), podId 고정. (큐/스레드 없음 — publisher 가 동기 호출됨)
        KafkaApiExternalEventListener listener =
                new KafkaApiExternalEventListener(null, capturing, "test-pod-1");
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(fastPolicy(), listener);

        // 실패 5건 → NORMAL -> BLOCKED 전이 1회 발생.
        for (int i = 0; i < 5; i++) {
            controller.recordFailure("ORG_A", 0L);
        }
        assertEquals(ApiExternalLevel.BLOCKED, controller.getLevel("ORG_A"));

        // publisher 가 동기 호출되므로 전이 시점에 이미 도착해 있다(여유롭게 대기만 둔다).
        assertTrue("전이 이벤트가 publisher 까지 전달되어야 한다",
                arrived.await(3, TimeUnit.SECONDS));

        // key 는 기관코드, payload 는 toLevel=BLOCKED 를 담아야 한다.
        assertEquals("ORG_A", keys.get(0));
        String json = payloads.get(0);
        assertTrue("payload 에 orgCode 포함: " + json, json.contains("\"orgCode\":\"ORG_A\""));
        assertTrue("payload 에 toLevel=BLOCKED 포함: " + json,
                json.contains("\"toLevel\":\"BLOCKED\""));
        assertTrue("payload 에 podId 포함: " + json, json.contains("\"podId\":\"test-pod-1\""));
        assertTrue("payload 에 @timestamp 포함: " + json, json.contains("\"@timestamp\":\""));
    }

    // ── 테스트 K2: 거부는 Kafka 로 전송되지 않는다(위임만) ─────────────────────────
    @Test
    public void testK2_rejectionIsNotPublished() throws Exception {
        // publisher 호출 횟수를 센다.
        final AtomicLong publishCount = new AtomicLong(0L);
        ApiExternalEventPublisher counting = new ApiExternalEventPublisher() {
            @Override
            public void publish(String key, String json) {
                publishCount.incrementAndGet();
            }
            @Override
            public void close() {
            }
        };
        // delegate 의 거부 콜백이 호출되는지도 함께 확인.
        final AtomicLong delegateRejections = new AtomicLong(0L);
        ApiExternalEventListener delegate = new ApiExternalEventListener() {
            @Override
            public void onLevelChanged(String orgCode, ApiExternalLevel from,
                                       ApiExternalLevel to, MetricsSnapshot snapshot) {
            }
            @Override
            public void onCallRejected(String orgCode, ApiExternalLevel level, boolean enforced) {
                delegateRejections.incrementAndGet();
            }
        };

        KafkaApiExternalEventListener listener =
                new KafkaApiExternalEventListener(delegate, counting, "test-pod-2");
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(fastPolicy(), listener);

        // BLOCKED 로 만든 뒤,
        for (int i = 0; i < 5; i++) {
            controller.recordFailure("ORG_B", 0L);
        }
        // 거부를 여러 번 직접 통지(가드가 하던 것과 동일).
        for (int i = 0; i < 10; i++) {
            listener.onCallRejected("ORG_B", ApiExternalLevel.BLOCKED, true);
        }

        // 전이 이벤트는 1건(NORMAL->BLOCKED)뿐, 거부 10건은 전송에 포함되면 안 된다.
        assertEquals("전이 1건만 전송되고 거부는 전송되지 않아야 한다",
                1L, publishCount.get());
        // 거부는 delegate 로는 전달돼야 한다(카운팅 유지).
        assertEquals("거부는 위임 리스너로 전달되어야 한다", 10L, delegateRejections.get());
    }
}
