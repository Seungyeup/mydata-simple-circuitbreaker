package com.example.apiexternal;

import org.junit.Test;

import java.util.concurrent.Callable;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

// =============================================================================
// [테스트 코드 / TEST]  ← 운영 코드의 동작을 검증한다(운영에 포함되지 않음).
//   → 단일 thread 동작/상태전이 검증. JUnit 4, Java 1.8.
//   → 운영 코드(Controller/Guard/State) + 목업(FakeExternalAgencyClient)을 조합해 테스트한다.
//   → 빠른 검증을 위해 시간 임계치를 짧게 잡은 정책(fastPolicy)을 쓴다.
// =============================================================================

/**
 * 단위/상태전이 테스트(테스트 1~5, 7).
 */
public class ApiExternalTrafficControllerTest {

    /**
     * 테스트용 정책: 임계 시간이 짧고(빠른 검증), 차단은 길게 유지(테스트 도중 안 풀리게).
     */
    private static ApiExternalCallPolicy fastPolicy() {
        return new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L), // slowThresholdMillis 30ms — 테스트를 빠르게
                new RateThreshold(0.30, 0.30),        // SLOW 전환 임계
                new RateThreshold(0.50, 0.50),        // BLOCK 전환 임계
                new ThrottleAction(30, 30000L)        // SLOW 허용율 30%, 차단 30초(테스트 중 만료 안 되게 길게)
        );
    }

    /** 매번 같은 형태의 "실제 호출 Callable" 을 만들어 주는 헬퍼. */
    private Callable<ApiExternalResponse> callTo(final FakeExternalAgencyClient client, final String code) {
        return new Callable<ApiExternalResponse>() {
            @Override
            public ApiExternalResponse call() throws Exception {
                return client.call(new ApiExternalRequest(code, "x"));
            }
        };
    }

    // ── 테스트 1: 정상 기관은 BLOCKED 가 되지 않는다 ──────────────────────────
    @Test
    public void test1_normalAgencyNeverBlocked() throws Exception {
        // 준비: 컨트롤러/가드/목업(빠른 성공 시나리오).
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L); // sleep 0 = 항상 빠름
        client.setScenario("NORMAL", FakeExternalAgencyClient.Scenario.NORMAL);

        // 실행: 50번 호출. 전부 빠른 성공이어야 한다.
        for (int i = 0; i < 50; i++) {
            ApiExternalResponse r = guard.execute("NORMAL", callTo(client, "NORMAL"));
            assertNotNull(r); // 매번 정상 응답.
        }

        // 검증: 레벨은 끝까지 NORMAL, 실제 호출은 50번 모두 수행.
        assertEquals(ApiExternalLevel.NORMAL, controller.getLevel("NORMAL"));
        assertEquals(50, client.getCallCount("NORMAL"));
    }

    // ── 테스트 2: slow call 누적 → BLOCKED ───────────────────────────────────
    @Test
    public void test2_slowCallsLeadToBlocked() throws Exception {
        // 준비: SLOW 시나리오(60ms sleep). slowThreshold(30ms)보다 크므로 매 호출이 slow.
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(60L);
        client.setScenario("SLOW", FakeExternalAgencyClient.Scenario.SLOW);

        // 실행: 반복 호출. 처음 5건이 모두 slow → slowRate 100% → BLOCKED.
        //  이후엔 거부(ApiExternalCallRejectedException)될 수 있는데, 그건 정상 흐름이라 무시.
        for (int i = 0; i < 40; i++) {
            try {
                guard.execute("SLOW", callTo(client, "SLOW"));
            } catch (ApiExternalCallRejectedException ignore) {
                // SLOW/BLOCKED 로 거부되는 것은 정상.
            }
        }

        // 검증: 결국 BLOCKED, 그리고 slowRate 가 차단 임계(50%) 이상.
        assertEquals("slowRate 누적으로 BLOCKED 가 되어야 한다",
                ApiExternalLevel.BLOCKED, controller.getLevel("SLOW"));
        assertTrue(controller.getSnapshot("SLOW").getSlowRate() >= 0.50);
    }

    // ── 테스트 3: failure 누적 → BLOCKED ─────────────────────────────────────
    @Test
    public void test3_failuresLeadToBlocked() throws Exception {
        // 준비: ERROR 시나리오(항상 예외). 빠르게 실패가 쌓인다.
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("ERROR", FakeExternalAgencyClient.Scenario.ERROR);

        // 실행: 반복 호출. 실제 호출이 일어난 건 모두 실패 → failureRate 상승 → BLOCKED.
        for (int i = 0; i < 40; i++) {
            try {
                guard.execute("ERROR", callTo(client, "ERROR"));
            } catch (ApiExternalCallRejectedException ignore) {
                // 거부는 정상.
            } catch (Exception ignore) {
                // 목업이 던지는 시뮬레이션 기관장애(타임아웃)도 정상.
            }
        }

        // 검증: BLOCKED, failureRate 가 차단 임계(50%) 이상.
        assertEquals("failureRate 누적으로 BLOCKED 가 되어야 한다",
                ApiExternalLevel.BLOCKED, controller.getLevel("ERROR"));
        assertTrue(controller.getSnapshot("ERROR").getFailureRate() >= 0.50);
    }

    // ── 테스트 4: BLOCKED 면 실제 외부 호출이 수행되지 않는다 ──────────────────
    @Test
    public void test4_blockedDoesNotCallExternal() throws Exception {
        // 준비: ERROR 시나리오로 먼저 BLOCKED 를 만든다.
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("ERROR", FakeExternalAgencyClient.Scenario.ERROR);

        // BLOCKED 로 만들기.
        for (int i = 0; i < 40; i++) {
            try {
                guard.execute("ERROR", callTo(client, "ERROR"));
            } catch (Exception ignore) {
                // 거부/시뮬레이션 기관장애(타임아웃) 모두 정상 흐름.
            }
        }
        assertEquals(ApiExternalLevel.BLOCKED, controller.getLevel("ERROR")); // 차단 확인.

        // 차단 시점의 실제 호출수를 기록.
        int countBefore = client.getCallCount("ERROR");

        // 실행: BLOCKED 상태에서 한 번 더 호출 → 거부되어야 하고, 실제 호출수는 안 늘어야 한다.
        boolean rejected = false;
        try {
            guard.execute("ERROR", callTo(client, "ERROR"));
        } catch (ApiExternalCallRejectedException e) {
            rejected = true; // 가드가 막았다.
        }

        // 검증: 거부 발생 + 목업 call() 까지 가지 않아 호출수 그대로.
        assertTrue("BLOCKED 면 ApiExternalCallRejectedException 이 나야 한다", rejected);
        assertEquals("BLOCKED 면 실제 외부 호출수가 늘면 안 된다",
                countBefore, client.getCallCount("ERROR"));
    }

    // ── 테스트 5: BLOCKED 만료 후 SLOW 로 완화 ───────────────────────────────
    @Test
    public void test5_blockedExpiresToSlow() throws Exception {
        // 준비: 차단시간을 짧게(300ms) 잡은 별도 정책.
        ApiExternalCallPolicy shortBlock = new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L),
                new RateThreshold(0.30, 0.30),
                new RateThreshold(0.50, 0.50),
                new ThrottleAction(30, 300L)); // 차단 300ms — 만료 완화 검증용
        ApiExternalTrafficController controller = new ApiExternalTrafficController(shortBlock);
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("ERROR", FakeExternalAgencyClient.Scenario.ERROR);

        // BLOCKED 로 만든다.
        for (int i = 0; i < 10; i++) {
            try {
                guard.execute("ERROR", callTo(client, "ERROR"));
            } catch (Exception ignore) {
                // 거부/시뮬레이션 기관장애(타임아웃) 모두 정상 흐름.
            }
        }
        assertEquals(ApiExternalLevel.BLOCKED, controller.getLevel("ERROR"));

        // 차단시간이 지나도록 대기.
        Thread.sleep(shortBlock.blockDurationMillis + 100L);

        // 실행: 만료 후 allowCall 호출이 BLOCKED → SLOW 완화를 트리거한다.
        controller.allowCall("ERROR");

        // 검증: NORMAL 이 아니라 SLOW 로 완화되어야 한다(점진적 회복).
        assertEquals("BLOCKED 만료 후에는 SLOW 로 완화되어야 한다(바로 NORMAL 아님)",
                ApiExternalLevel.SLOW, controller.getLevel("ERROR"));
    }

    // ── 테스트 7: 기관별 lock 분리(A 가 막혀도 B 는 정상) ──────────────────────
    @Test
    public void test7_perAgencyIsolation() throws Exception {
        // 준비: A=ERROR(곧 BLOCKED), B=NORMAL.
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("AGENCY_A", FakeExternalAgencyClient.Scenario.ERROR);
        client.setScenario("AGENCY_B", FakeExternalAgencyClient.Scenario.NORMAL);

        // A 를 BLOCKED 로 만든다.
        for (int i = 0; i < 40; i++) {
            try {
                guard.execute("AGENCY_A", callTo(client, "AGENCY_A"));
            } catch (Exception ignore) {
                // 거부/시뮬레이션 기관장애(타임아웃) 모두 정상 흐름.
            }
        }
        assertEquals(ApiExternalLevel.BLOCKED, controller.getLevel("AGENCY_A"));

        // 실행/검증: A 가 BLOCKED 여도 B 는 20번 모두 정상 호출되어야 한다(전역 락이 아님).
        int bCallsBefore = client.getCallCount("AGENCY_B");
        for (int i = 0; i < 20; i++) {
            ApiExternalResponse r = guard.execute("AGENCY_B", callTo(client, "AGENCY_B"));
            assertNotNull(r);
        }
        assertEquals(ApiExternalLevel.NORMAL, controller.getLevel("AGENCY_B"));
        assertEquals("B 는 A 의 차단과 무관하게 모두 호출되어야 한다",
                bCallsBefore + 20, client.getCallCount("AGENCY_B"));

        // A 는 여전히 차단되어 실제 호출이 늘지 않는다.
        int aCallsBefore = client.getCallCount("AGENCY_A");
        try {
            guard.execute("AGENCY_A", callTo(client, "AGENCY_A"));
            fail("A 는 BLOCKED 라 거부되어야 한다"); // 여기 도달하면 실패.
        } catch (ApiExternalCallRejectedException expected) {
            // 기대대로 거부됨.
        }
        assertEquals(aCallsBefore, client.getCallCount("AGENCY_A"));
        // A 와 B 의 레벨이 서로 다름 = 기관별로 독립 판단됨을 확인.
        assertNotEquals(controller.getLevel("AGENCY_A"), controller.getLevel("AGENCY_B"));
    }
}
