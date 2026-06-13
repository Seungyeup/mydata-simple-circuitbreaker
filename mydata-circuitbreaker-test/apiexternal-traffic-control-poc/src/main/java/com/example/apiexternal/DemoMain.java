package com.example.apiexternal;

import java.util.concurrent.Callable;

// =============================================================================
// [데모 코드 / DEMO]  ← 실제 운영에는 들어가지 않는다!
//   → 운영 코드(Guard/Controller/State)가 6개 시나리오에서 어떻게 동작하는지
//     눈으로 보여주는 실행용 main. 목업(FakeExternalAgencyClient)을 함께 쓴다.
// =============================================================================

/**
 * PoC 동작을 순서대로 보여주는 데모.
 *
 * <p>실행:</p>
 * <pre>
 *   mvn -q compile
 *   java -cp target/classes com.example.apiexternal.DemoMain
 * </pre>
 *
 * <p>데모는 흐름을 빨리 보기 위해 정책값을 "짧게" 튜닝했다(slowThreshold/blockDuration 등).
 * 운영 초기 정책값은 {@link ApiExternalCallPolicy#defaults()} 참고.</p>
 */
public class DemoMain {

    public static void main(String[] args) throws Exception {

        // --- 준비물 1: 데모용 정책(흐름을 빨리 보려고 시간 임계치를 작게 잡음) ---
        ApiExternalCallPolicy demoPolicy = new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 200L), // windowSize, minimumCallCount, slowThresholdMillis(데모용 짧게)
                new RateThreshold(0.30, 0.30),         // SLOW 전환 임계(지연율, 실패율)
                new RateThreshold(0.50, 0.50),         // BLOCK 전환 임계(지연율, 실패율)
                new ThrottleAction(30, 3000L)          // SLOW 허용율(%), 차단시간(데모용 3초)
        );

        // --- 준비물 2: 운영 객체들 (실제 BXM 에서 쓰는 것과 동일한 클래스) ---
        ApiExternalTrafficController controller = new ApiExternalTrafficController(demoPolicy); // 상태 캐시 + 진입점
        ApiExternalCallGuard guard = new ApiExternalCallGuard(controller);                      // 호출 wrapper

        // --- 준비물 3: 목업 외부기관 클라이언트 (실제로는 BXM client 자리) ---
        FakeExternalAgencyClient client = new FakeExternalAgencyClient(300L); // SLOW sleep 300ms(>200=느림)

        // 기관별 시나리오 등록.
        client.setScenario("NORMAL_AGENCY", FakeExternalAgencyClient.Scenario.NORMAL); // 항상 빠른 성공
        client.setScenario("SLOW_AGENCY", FakeExternalAgencyClient.Scenario.SLOW);     // 항상 느린 성공
        client.setScenario("ERROR_AGENCY", FakeExternalAgencyClient.Scenario.ERROR);   // 항상 실패

        // === 시나리오 1: 정상 기관은 계속 정상 호출된다 ===
        section("시나리오 1: NORMAL 기관은 계속 정상 호출된다");
        for (int i = 0; i < 8; i++) {
            // 8번 호출 → 모두 빠른 성공 → 레벨은 NORMAL 유지.
            callOnce(controller, guard, client, "NORMAL_AGENCY");
        }

        // === 시나리오 2: 느린 기관을 반복 호출 → slowRate 상승 → SLOW/BLOCKED ===
        section("시나리오 2: SLOW 기관을 반복 호출 -> slowRate 상승 -> SLOW/BLOCKED 로 전환");
        for (int i = 0; i < 12; i++) {
            // 매 호출이 300ms(>200) 라 slow 로 쌓임 → 5건 이후 slowRate 100% → BLOCKED.
            callOnce(controller, guard, client, "SLOW_AGENCY");
        }

        // === 시나리오 3: BLOCKED 면 실제 외부 호출이 안 일어난다 ===
        section("시나리오 3: BLOCKED 상태가 되면 실제 FakeExternalAgencyClient 호출이 수행되지 않는다");
        int beforeBlocked = client.getCallCount("SLOW_AGENCY"); // 차단 후 실제 호출수 기준점.
        for (int i = 0; i < 5; i++) {
            // 이미 BLOCKED 라 가드가 막음 → 목업 call() 까지 가지 않음 → 호출수 그대로.
            callOnce(controller, guard, client, "SLOW_AGENCY");
        }
        int afterBlocked = client.getCallCount("SLOW_AGENCY");
        System.out.println(">> SLOW_AGENCY 실제 호출수: 차단 구간 진입 전=" + beforeBlocked
                + ", 이후=" + afterBlocked
                + " (BLOCKED 라면 거의 증가하지 않아야 함)");

        // === 시나리오 4: 차단시간이 지나면 BLOCKED → SLOW 로 완화 ===
        section("시나리오 4: blockDurationMillis 가 지나면 BLOCKED -> SLOW 로 완화된다");
        System.out.println(">> blockDuration(" + demoPolicy.blockDurationMillis + "ms) 만큼 대기...");
        Thread.sleep(demoPolicy.blockDurationMillis + 200L); // 차단시간이 확실히 지나도록 대기.
        boolean allowedAfterExpiry = controller.allowCall("SLOW_AGENCY"); // 이 호출이 완화를 트리거.
        System.out.println(">> 만료 후 allowCall=" + allowedAfterExpiry
                + ", level=" + controller.getLevel("SLOW_AGENCY")
                + " (BLOCKED 가 아니라 SLOW 여야 함)");

        // === 시나리오 5: SLOW 상태에서는 일부만 통과 ===
        section("시나리오 5: SLOW 상태에서는 요청 일부만 통과한다 (allowRate="
                + controller.getAllowRatePercent("SLOW_AGENCY") + "%)");
        int allowed = 0;   // 통과한 횟수.
        int rejected = 0;  // 거부된 횟수.
        for (int i = 0; i < 30; i++) {
            // callOnce 가 true=통과 / false=거부 를 돌려준다. 확률(30%)에 따라 갈린다.
            if (callOnce(controller, guard, client, "SLOW_AGENCY")) {
                allowed++;
            } else {
                rejected++;
            }
        }
        System.out.println(">> SLOW 구간 30회 중 allowed=" + allowed + ", rejected=" + rejected
                + " (일부만 통과해야 함)");

        // === 시나리오 6: 실패가 쌓이면 failureRate 로 BLOCKED ===
        section("시나리오 6: ERROR 기관을 반복 호출 -> failureRate 기준으로 BLOCKED 가 된다");
        for (int i = 0; i < 12; i++) {
            // 매 호출이 예외 → 실패로 쌓임 → 5건 이후 failureRate 100% → BLOCKED.
            callOnce(controller, guard, client, "ERROR_AGENCY");
        }
        System.out.println(">> ERROR_AGENCY 최종 level=" + controller.getLevel("ERROR_AGENCY"));

        System.out.println("\n=== 데모 종료 ===");
    }

    /**
     * 한 번 호출하고 결과를 로그로 남긴다.
     * @return 허용/실행되었으면 true, 거부(BLOCKED 등)되었으면 false.
     */
    private static boolean callOnce(ApiExternalTrafficController controller,
                                    ApiExternalCallGuard guard,
                                    final FakeExternalAgencyClient client,
                                    final String orgCode) {
        // 이 한 번의 호출에 걸린 시간 측정 시작.
        long start = System.nanoTime();
        // 로그에 찍을 결과 문자열.
        String outcome;
        // 통과 여부 기본값 true.
        boolean allowed = true;
        try {
            // ★ 실제 BXM 적용 형태와 동일: 가드로 감싸고, 실제 호출은 Callable 안에 넣는다. ★
            ApiExternalResponse resp = guard.execute(orgCode, new Callable<ApiExternalResponse>() {
                @Override
                public ApiExternalResponse call() throws Exception {
                    // 이 안이 "진짜 외부 호출" 자리(여기선 목업). lock 없이 실행된다.
                    return client.call(new ApiExternalRequest(orgCode, "ping"));
                }
            });
            // 예외 없이 끝났으면 성공.
            outcome = "ALLOWED/SUCCESS(" + resp.getResult() + ")";
        } catch (ApiExternalCallRejectedException e) {
            // 가드가 막아 실제 호출을 안 한 경우(차단/확률거부).
            outcome = "REJECTED";
            allowed = false;
        } catch (Exception e) {
            // 실제 호출은 했지만 외부기관이 실패한 경우.
            outcome = "ALLOWED/FAILURE(" + e.getMessage() + ")";
        }
        // 현재 상태 스냅샷과 함께 한 줄 로그 출력.
        log(controller, client, orgCode, outcome, start);
        return allowed;
    }

    /** 한 줄짜리 상태 로그 출력(요구된 항목들을 모두 포함). */
    private static void log(ApiExternalTrafficController controller,
                            FakeExternalAgencyClient client,
                            String orgCode,
                            String outcome,
                            long startNanos) {
        // 이 호출에 걸린 시간(ms).
        long elapsed = (System.nanoTime() - startNanos) / 1_000_000L;
        // 현재 윈도우 스냅샷(failureRate/slowRate 포함).
        MetricsSnapshot snap = controller.getSnapshot(orgCode);
        // 정렬된 형태로 출력: 기관코드/결과/경과시간/레벨/실패율/지연율/차단만료시각/실제호출수.
        System.out.printf(
                "agency=%-14s %-30s elapsed=%4dms level=%-7s failRate=%.2f slowRate=%.2f blockedUntil=%d extCalls=%d%n",
                orgCode,
                outcome,
                elapsed,
                controller.getLevel(orgCode),
                snap.getFailureRate(),
                snap.getSlowRate(),
                controller.getBlockedUntilMillis(orgCode),
                client.getCallCount(orgCode));
    }

    /** 시나리오 제목 구분선 출력. */
    private static void section(String title) {
        System.out.println("\n========================================================================");
        System.out.println("# " + title);
        System.out.println("========================================================================");
    }
}
