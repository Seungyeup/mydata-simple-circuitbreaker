package com.example.apiexternal;

import org.junit.Test;

import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

// =============================================================================
// [테스트 코드 / TEST]  ← 동시성(thread-safety) 검증(운영에 포함되지 않음).
//   → 여러 thread 가 "같은 기관코드"에 동시에 execute 를 두드려도
//     자료구조가 깨지지 않고 안전하게 끝나는지 확인(테스트 6).
// =============================================================================

/**
 * 동시성 테스트(테스트 6). JUnit 4, Java 1.8.
 *
 * <p>검증 목표:</p>
 * <ul>
 *   <li>예상치 못한 예외 없이 끝난다(거부/시뮬레이션 실패는 정상 흐름).</li>
 *   <li>SlidingWindowMetrics 의 index/count 가 깨지지 않는다(스냅샷 카운트가 항상 유효 범위).</li>
 *   <li>currentLevel 이 절대 null 이 되지 않는다.</li>
 * </ul>
 */
public class ApiExternalTrafficControllerConcurrencyTest {

    /** 동시성 테스트용 정책(빠른 임계치). */
    private static ApiExternalCallPolicy fastPolicy() {
        return new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L),
                new RateThreshold(0.30, 0.30),
                new RateThreshold(0.50, 0.50),
                new ThrottleAction(30, 1000L));
    }

    @Test
    public void test6_concurrentSameAgencyIsSafe() throws Exception {
        // 준비: 컨트롤러/가드/목업(RANDOM 시나리오 — 성공/지연/실패가 섞임).
        final ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        final ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        final FakeExternalAgencyClient client = new FakeExternalAgencyClient(5L); // 지연도 5ms로 짧게
        client.setScenario("HOT", FakeExternalAgencyClient.Scenario.RANDOM);

        // 동시 부하 설정: 16 스레드 × 각 200회 = 같은 기관("HOT")에 3200회 동시 호출.
        final int threads = 16;
        final int callsPerThread = 200;
        final ExecutorService pool = Executors.newFixedThreadPool(threads);
        // ready: 모든 워커가 준비됐는지 / start: 동시에 출발 신호 / done: 모두 끝났는지.
        final CountDownLatch ready = new CountDownLatch(threads);
        final CountDownLatch start = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(threads);

        // 워커들이 발견한 "예상치 못한" 문제(첫 1건)를 담아둘 곳.
        //  ApiExternalCallRejected / 시뮬레이션 RuntimeException 은 정상이라 여기 담지 않는다.
        final AtomicReference<Throwable> unexpected = new AtomicReference<Throwable>(null);

        // 워커 16개 등록.
        for (int t = 0; t < threads; t++) {
            pool.submit(new Runnable() {
                @Override
                public void run() {
                    ready.countDown(); // "나 준비됐다" 신호.
                    try {
                        start.await(); // 출발 신호 대기 → 최대한 동시에 시작해 경합을 극대화.
                        for (int i = 0; i < callsPerThread; i++) {
                            try {
                                // 같은 기관 "HOT" 에 동시 호출.
                                guard.execute("HOT", new Callable<ApiExternalResponse>() {
                                    @Override
                                    public ApiExternalResponse call() throws Exception {
                                        return client.call(new ApiExternalRequest("HOT", "x"));
                                    }
                                });
                            } catch (ApiExternalCallRejectedException ok) {
                                // 거부는 정상 흐름.
                            } catch (Exception simulatedFailure) {
                                // RANDOM 시나리오의 시뮬레이션 기관장애(타임아웃)도 정상 흐름.
                            }

                            // 매 호출마다 상태를 관측해 자료구조가 깨졌는지 즉시 검사.
                            //  (1) 레벨은 절대 null 이면 안 된다.
                            ApiExternalLevel level = controller.getLevel("HOT");
                            if (level == null) {
                                unexpected.compareAndSet(null,
                                        new IllegalStateException("level became null"));
                            }
                            //  (2) 윈도우 총건수는 항상 [0, windowSize(20)] 범위여야 한다(배열/카운트 손상 검출).
                            MetricsSnapshot snap = controller.getSnapshot("HOT");
                            int total = snap.getTotalCount();
                            if (total < 0 || total > 20) {
                                unexpected.compareAndSet(null,
                                        new IllegalStateException("window total out of range: " + total));
                            }
                            //  (3) 실패수/지연수는 총건수를 넘을 수 없다.
                            if (snap.getFailureCount() > total || snap.getSlowCount() > total) {
                                unexpected.compareAndSet(null,
                                        new IllegalStateException("counts exceed total"));
                            }
                        }
                    } catch (Throwable th) {
                        // 그 외 모든 예상치 못한 예외 기록.
                        unexpected.compareAndSet(null, th);
                    } finally {
                        done.countDown(); // "나 끝났다" 신호.
                    }
                }
            });
        }

        // 모든 워커가 준비될 때까지 대기.
        assertTrue("워커 준비 실패", ready.await(5, TimeUnit.SECONDS));
        // 동시 출발.
        start.countDown();
        // 모두 끝날 때까지 대기(시간 초과 시 실패).
        assertTrue("동시성 테스트 시간 초과", done.await(60, TimeUnit.SECONDS));
        pool.shutdownNow();

        // 검증: 예상치 못한 문제가 하나도 없어야 한다.
        assertNull("예상치 못한 예외/상태손상 발생: " + unexpected.get(), unexpected.get());
        // 최종 레벨도 null 이 아니어야 한다.
        assertNotNull("최종 level 이 null 이면 안 된다", controller.getLevel("HOT"));

        // 최종 스냅샷도 모든 값이 유효 범위여야 한다.
        MetricsSnapshot finalSnap = controller.getSnapshot("HOT");
        assertTrue(finalSnap.getTotalCount() >= 0 && finalSnap.getTotalCount() <= 20);
        assertTrue(finalSnap.getFailureRate() >= 0.0 && finalSnap.getFailureRate() <= 1.0);
        assertTrue(finalSnap.getSlowRate() >= 0.0 && finalSnap.getSlowRate() <= 1.0);
    }
}
