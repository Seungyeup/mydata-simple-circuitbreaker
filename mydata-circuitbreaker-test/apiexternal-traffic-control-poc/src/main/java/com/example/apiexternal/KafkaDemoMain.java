package com.example.apiexternal;

import java.util.concurrent.Callable;

// =============================================================================
// [데모 코드 / DEMO]  ← 운영에는 들어가지 않는다!
//   → 여러 기관에 지속적으로 트래픽을 흘려 상태 전이(NORMAL/SLOW/BLOCKED)를 만들고,
//     그 전이를 Kafka 로 쏜다 → Logstash → Elasticsearch → Kibana 에서 실시간 관측.
//   → 실행: (infra 먼저 띄운 뒤)  mvn -q compile exec:java
//     Ctrl+C 로 종료. 종료 시 디스패처/Producer 를 깔끔히 닫는다.
// =============================================================================

/**
 * Kafka 연동 라이브 데모.
 *
 * <p>4개 기관에 서로 다른 시나리오를 주어, 정상/지연/장애/회복이 시간에 따라 섞여 나타나게 한다.
 * AGENCY_D 는 일정 주기로 정상↔장애를 오가며 NORMAL→BLOCKED→SLOW→NORMAL 회복 사이클을 보여준다.</p>
 */
public class KafkaDemoMain {

    // Kafka 접속 정보(infra/docker-compose 기준 호스트에서 접속).
    private static final String BOOTSTRAP = "localhost:9092";
    private static final String TOPIC = "apiexternal-state";

    public static void main(String[] args) throws Exception {

        // --- 데모용 정책: 전이를 빨리 보기 위해 임계 시간/건수를 짧게, maxAge 는 끔(저volume 대비) ---
        ApiExternalCallPolicy policy = new ApiExternalCallPolicy(
                new SlidingWindowConfig(
                        20,     // windowSize
                        5,      // minimumCallCount
                        200L,   // slowThresholdMillis (목업 SLOW sleep 300ms 보다 작게)
                        0L),    // entryMaxAgeMillis: 0 = 비활성(데모에서 표본 굶주림 방지)
                new RateThreshold(0.30, 0.30),   // SLOW 전환
                new RateThreshold(0.50, 0.50),   // BLOCK 전환
                new ThrottleAction(30, 5000L));  // SLOW 30% 허용, 차단 5초(오실레이션 관찰용)

        // --- Kafka publisher → 리스너(기존 로그 리스너를 감쌈) → 컨트롤러/가드 ---
        final KafkaProducerEventPublisher publisher =
                new KafkaProducerEventPublisher(BOOTSTRAP, TOPIC);
        final KafkaApiExternalEventListener listener =
                new KafkaApiExternalEventListener(
                        new LoggingApiExternalEventListener(), // 콘솔 로그/거부 카운팅 유지
                        publisher,
                        "demo-pod");                           // podId 고정(데모)
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(policy, listener);
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);

        // --- 목업 외부기관 클라이언트(SLOW=300ms sleep) ---
        final FakeExternalAgencyClient client = new FakeExternalAgencyClient(300L);
        client.setScenario("AGENCY_A", FakeExternalAgencyClient.Scenario.NORMAL); // 계속 정상
        client.setScenario("AGENCY_B", FakeExternalAgencyClient.Scenario.SLOW);   // 계속 느림
        client.setScenario("AGENCY_C", FakeExternalAgencyClient.Scenario.ERROR);  // 계속 장애(타임아웃)
        client.setScenario("AGENCY_D", FakeExternalAgencyClient.Scenario.NORMAL); // 주기적으로 장애↔정상

        // 종료 훅: 디스패처/Producer 정리(남은 이벤트 flush).
        Runtime.getRuntime().addShutdownHook(new Thread(new Runnable() {
            @Override
            public void run() {
                System.out.println("\n[KafkaDemo] 종료 중... Producer 정리(flush/close)");
                publisher.close();
            }
        }));

        String[] agencies = {"AGENCY_A", "AGENCY_B", "AGENCY_C", "AGENCY_D"};
        System.out.println("[KafkaDemo] 시작. Kafka=" + BOOTSTRAP + " topic=" + TOPIC
                + " — Ctrl+C 로 종료. Kibana: http://localhost:5601");

        long iteration = 0;
        // 무한 루프: 매 회 각 기관에 1건씩 호출 → 상태 전이가 Kafka 로 흘러간다.
        while (true) {
            iteration++;

            // AGENCY_D 시나리오를 ~15초 주기로 토글(정상 ↔ 장애)해 회복 사이클을 보여준다.
            //  (한 번에 5건씩 빠르게 도니 iteration 300 ≈ 15초 가정)
            if (iteration % 300 == 0) {
                boolean toError = ((iteration / 300) % 2) == 1;
                client.setScenario("AGENCY_D", toError
                        ? FakeExternalAgencyClient.Scenario.ERROR
                        : FakeExternalAgencyClient.Scenario.NORMAL);
                System.out.println("[KafkaDemo] AGENCY_D -> "
                        + (toError ? "ERROR(장애 주입)" : "NORMAL(회복)"));
            }

            for (int i = 0; i < agencies.length; i++) {
                fireOnce(guard, client, agencies[i]);
            }

            // 너무 빠르지 않게 살짝 쉰다(초당 ~5라운드).
            Thread.sleep(50L);
        }
    }

    /** 한 기관에 1건 호출(거부/실패는 정상 흐름이라 조용히 흡수). */
    private static void fireOnce(ApiExternalCallGuard guard,
                                 final FakeExternalAgencyClient client,
                                 final String orgCode) {
        try {
            guard.execute(orgCode, new Callable<ApiExternalResponse>() {
                @Override
                public ApiExternalResponse call() throws Exception {
                    return client.call(new ApiExternalRequest(orgCode, "ping"));
                }
            });
        } catch (ApiExternalCallRejectedException rejected) {
            // 차단/확률거부 — 정상 흐름.
        } catch (Exception agencyFailure) {
            // 목업 타임아웃 등 — 정상 흐름(실패로 집계됨).
        }
    }
}
