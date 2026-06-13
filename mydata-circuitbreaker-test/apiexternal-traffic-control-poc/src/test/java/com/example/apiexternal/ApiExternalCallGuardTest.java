package com.example.apiexternal;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

// =============================================================================
// [테스트 코드 / TEST]  ← 운영 코드의 동작을 검증한다(운영에 포함되지 않음).
//   → 운영 반영 전 필수 항목 3가지 검증: JUnit 4, Java 1.8.
//     (1) 실패 분류: 업무 오류는 실패로 집계되지 않는다(억울한 차단 방지)
//     (2) 관측 모드: 거부 판정을 기록만 하고 실제 호출은 통과시킨다
//     (3) 관측성: 레벨 전이 이벤트 통지 + 거부 카운터
// =============================================================================

/**
 * 가드의 운영 필수 기능(분류기/관측 모드/이벤트) 테스트.
 */
public class ApiExternalCallGuardTest {

    /** 테스트용 정책(빠른 임계치, 차단은 길게 유지). */
    private static ApiExternalCallPolicy fastPolicy() {
        return new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L),
                new RateThreshold(0.30, 0.30),
                new RateThreshold(0.50, 0.50),
                new ThrottleAction(30, 30000L)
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

    // ── 테스트 C1: 업무 오류(RuntimeException)는 실패로 집계되지 않는다 ──────────
    @Test
    public void testC1_businessErrorIsNotCountedAsFailure() throws Exception {
        // 준비: 기본 가드(기본 분류기 = 통신 예외만 실패). BUSINESS_ERROR 시나리오.
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("BIZ", FakeExternalAgencyClient.Scenario.BUSINESS_ERROR);

        // 실행: 업무 오류가 40번 연속 발생해도(기관은 살아서 응답하는 상황),
        for (int i = 0; i < 40; i++) {
            try {
                guard.execute("BIZ", callTo(client, "BIZ"));
            } catch (RuntimeException expected) {
                // 업무 예외는 호출부로 그대로 전파된다(가드가 삼키지 않음).
            }
        }

        // 검증: 실패로 집계되지 않아 NORMAL 유지 + 실패 0건 + 호출은 전부 수행됨.
        assertEquals("업무 오류만으로는 차단되면 안 된다",
                ApiExternalLevel.NORMAL, controller.getLevel("BIZ"));
        assertEquals("업무 오류는 실패로 집계되면 안 된다",
                0, controller.getSnapshot("BIZ").getFailureCount());
        assertEquals("호출 자체는 전부 수행되어야 한다", 40, client.getCallCount("BIZ"));
    }

    // ── 테스트 C2: 기관 장애(타임아웃)는 실패로 집계되어 차단까지 간다 ─────────────
    @Test
    public void testC2_agencyTimeoutIsCountedAsFailure() throws Exception {
        // 준비: ERROR(타임아웃) 시나리오.
        ApiExternalTrafficController controller = new ApiExternalTrafficController(fastPolicy());
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("DEAD", FakeExternalAgencyClient.Scenario.ERROR);

        // 실행: 타임아웃이 쌓이면,
        for (int i = 0; i < 40; i++) {
            try {
                guard.execute("DEAD", callTo(client, "DEAD"));
            } catch (Exception ignore) {
                // 거부/타임아웃 모두 정상 흐름.
            }
        }

        // 검증: 기관 장애로 분류되어 BLOCKED 까지 가야 한다.
        assertEquals("타임아웃 누적은 차단으로 이어져야 한다",
                ApiExternalLevel.BLOCKED, controller.getLevel("DEAD"));
    }

    // ── 테스트 C3: 관측 모드 — 거부 판정을 기록만 하고 호출은 통과시킨다 ───────────
    @Test
    public void testC3_observeModeRecordsButDoesNotReject() throws Exception {
        // 준비: 공유 리스너 1개를 컨트롤러/가드에 함께 주입. enforceMode=false(관측 모드).
        LoggingApiExternalEventListener events = new LoggingApiExternalEventListener();
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(fastPolicy(), events);
        ApiExternalCallGuard guard = new ApiExternalCallGuard(
                controller, new DefaultApiExternalFailureClassifier(), false, events);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("DEAD", FakeExternalAgencyClient.Scenario.ERROR);

        // 실행: 타임아웃을 쌓아 BLOCKED 판정까지 가게 한다(관측 모드라도 판정은 동일하게 동작).
        for (int i = 0; i < 10; i++) {
            try {
                guard.execute("DEAD", callTo(client, "DEAD"));
            } catch (Exception ignore) {
            }
        }
        assertEquals("관측 모드에서도 판정 자체는 동작해야 한다",
                ApiExternalLevel.BLOCKED, controller.getLevel("DEAD"));

        // 실행: BLOCKED 인데도 추가 호출이 "실제로 수행"되어야 한다(거부 미적용).
        int callsBefore = client.getCallCount("DEAD");
        int rejectedExceptions = 0;
        for (int i = 0; i < 10; i++) {
            try {
                guard.execute("DEAD", callTo(client, "DEAD"));
            } catch (ApiExternalCallRejectedException e) {
                rejectedExceptions++; // 관측 모드에서는 절대 나오면 안 됨.
            } catch (Exception ignore) {
                // 실제 호출이 수행되어 타임아웃이 난 것 → 관측 모드의 기대 동작.
            }
        }

        // 검증 1: 거부 예외는 한 번도 발생하지 않는다.
        assertEquals("관측 모드에서는 거부 예외가 발생하면 안 된다", 0, rejectedExceptions);
        // 검증 2: 실제 호출이 그대로 수행된다(차단 미적용).
        assertEquals("관측 모드에서는 BLOCKED 라도 실제 호출이 수행되어야 한다",
                callsBefore + 10, client.getCallCount("DEAD"));
        // 검증 3: 대신 "거부했을" 사실은 카운터에 쌓인다(임계치 검증용 데이터).
        assertTrue("관측 모드의 가상 거부가 카운터에 집계되어야 한다",
                events.getRejectedCount("DEAD") >= 10);
    }

    // ── 테스트 C4: 레벨 전이 이벤트 통지 + 적용 모드의 거부 카운터 ─────────────────
    @Test
    public void testC4_levelChangeEventsAndRejectionCounter() throws Exception {
        // 준비: 전이를 캡처하는 리스너(익명 클래스). 거부 카운트도 함께 센다.
        final List<String> transitions = new ArrayList<String>();   // "from->to" 기록.
        final long[] rejectedCount = new long[1];                   // 거부 통지 횟수.
        ApiExternalEventListener capturing = new ApiExternalEventListener() {
            @Override
            public void onLevelChanged(String orgCode, ApiExternalLevel from,
                                       ApiExternalLevel to, MetricsSnapshot snapshot) {
                // 전이는 state lock 안에서 단일 스레드로 통지되므로 이 테스트에선 단순 add 로 충분.
                transitions.add(from + "->" + to);
            }
            @Override
            public void onCallRejected(String orgCode, ApiExternalLevel level, boolean enforced) {
                rejectedCount[0]++;
            }
        };

        // 같은 리스너를 컨트롤러/가드에 공유 주입. enforceMode=true(거부 적용).
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(fastPolicy(), capturing);
        ApiExternalCallGuard guard = new ApiExternalCallGuard(
                controller, new DefaultApiExternalFailureClassifier(), true, capturing);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("DEAD", FakeExternalAgencyClient.Scenario.ERROR);

        // 실행: 타임아웃 누적 → BLOCKED → 이후 호출은 거부.
        for (int i = 0; i < 20; i++) {
            try {
                guard.execute("DEAD", callTo(client, "DEAD"));
            } catch (Exception ignore) {
            }
        }

        // 검증 1: NORMAL→BLOCKED 전이가 정확히 통지되어야 한다
        //  (실패 5건 연속 = 실패율 100% 라 SLOW 를 거치지 않고 바로 BLOCKED).
        assertTrue("NORMAL->BLOCKED 전이 이벤트가 통지되어야 한다: " + transitions,
                transitions.contains("NORMAL->BLOCKED"));
        // 검증 2: 차단 이후의 호출 거부가 카운터에 쌓여야 한다.
        assertTrue("거부 이벤트가 집계되어야 한다", rejectedCount[0] > 0);
        // 검증 3: 실제 호출수 = 차단 전에 수행된 횟수뿐이어야 한다(거부 적용 확인).
        assertTrue("차단 후에는 실제 호출이 늘면 안 된다",
                client.getCallCount("DEAD") < 20);
    }

    // ── 테스트 C5: 리스너가 예외를 던져도 호출 제어는 깨지지 않는다 ────────────────
    @Test
    public void testC5_misbehavingListenerDoesNotBreakCallControl() throws Exception {
        // 준비: 모든 통지에서 예외를 던지는 "버그 있는" 리스너.
        //  운영에서 리스너는 BXM 로깅/알람 구현으로 교체되는 외부 주입 코드라,
        //  그쪽 버그가 호출 제어(차단 판정/거부/기록)를 깨면 안 된다.
        ApiExternalEventListener broken = new ApiExternalEventListener() {
            @Override
            public void onLevelChanged(String orgCode, ApiExternalLevel from,
                                       ApiExternalLevel to, MetricsSnapshot snapshot) {
                throw new RuntimeException("listener bug on level change");
            }
            @Override
            public void onCallRejected(String orgCode, ApiExternalLevel level, boolean enforced) {
                throw new RuntimeException("listener bug on rejection");
            }
        };

        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(fastPolicy(), broken);
        ApiExternalCallGuard guard = new ApiExternalCallGuard(
                controller, new DefaultApiExternalFailureClassifier(), true, broken);
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(0L);
        client.setScenario("DEAD", FakeExternalAgencyClient.Scenario.ERROR);

        // 실행: 타임아웃을 쌓는다. 리스너가 전이 통지마다 던져도,
        for (int i = 0; i < 10; i++) {
            try {
                guard.execute("DEAD", callTo(client, "DEAD"));
            } catch (java.net.SocketTimeoutException expectedAgencyFailure) {
                // 기관 타임아웃은 그대로 전파되는 게 정상. 리스너 예외로 바꿔치기되면 안 됨.
            } catch (ApiExternalCallRejectedException expectedRejection) {
                // 차단 후 거부도 정상.
            }
            // ↑ 그 외 예외(리스너의 RuntimeException 등)가 새어 나오면 이 테스트는 실패한다.
        }

        // 검증 1: 전이 자체는 정상 수행되어 BLOCKED 가 되어야 한다(부분 전이 금지).
        assertEquals("리스너 예외에도 상태 전이는 완결되어야 한다",
                ApiExternalLevel.BLOCKED, controller.getLevel("DEAD"));

        // 검증 2: 차단 만료 시각도 설정되어 있어야 한다(전이가 반쪽으로 끝나지 않았음).
        assertTrue("blockedUntil 이 설정되어야 한다",
                controller.getBlockedUntilMillis("DEAD") > System.currentTimeMillis());

        // 검증 3: 차단 중 거부도 "리스너 예외가 아니라" 정규 거부 예외로 나가야 한다.
        try {
            guard.execute("DEAD", callTo(client, "DEAD"));
            org.junit.Assert.fail("BLOCKED 상태에서는 거부 예외가 나야 한다");
        } catch (ApiExternalCallRejectedException expected) {
            // 기대대로: 리스너가 던져도 정규 거부 흐름이 유지된다.
        }
    }
}
