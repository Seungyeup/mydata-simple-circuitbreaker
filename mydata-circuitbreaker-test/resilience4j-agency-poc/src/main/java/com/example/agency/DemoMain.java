package com.example.agency;

import java.util.concurrent.Callable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.resilience4j.circuitbreaker.CircuitBreaker;

/**
 * CircuitBreaker / Bulkhead / Retry 동작을 순서대로 눈으로 확인하기 위한 데모.
 *
 * <p>실제 외부기관 호출은 없고, FakeExternalAgencyClient 가 지연/성공/실패를 시뮬레이션한다.
 * 로그(특히 [CB] 상태 변화 로그)를 보면서 회로 상태가 어떻게 바뀌는지 확인하면 된다.
 *
 * <p>실행: {@code mvn -q exec:java}  또는  {@code mvn -q exec:java -Dexec.mainClass=com.example.agency.DemoMain}
 */
public class DemoMain {

    private static final Logger log = LoggerFactory.getLogger(DemoMain.class);

    public static void main(String[] args) throws Exception {
        AgencyCallGuard guard = new AgencyCallGuard();
        FakeExternalAgencyClient client = new FakeExternalAgencyClient();

        scenario1_normalSuccess(guard, client);
        scenario2_errorOpensCircuit(guard, client);
        scenario3_openBlocksFast(guard, client);
        scenario4_halfOpenThenClosed(guard, client);
        scenario5_slowCallsOpenCircuit(guard, client);

        log.info("===== 데모 종료 =====");
    }

    /** 1) NORMAL 기관 호출 성공 케이스 */
    private static void scenario1_normalSuccess(AgencyCallGuard guard, FakeExternalAgencyClient client) throws Exception {
        banner("1) NORMAL 호출 성공");
        AgencyResponse res = guard.execute("AGENCY_NORMAL", callOf(client, "AGENCY_NORMAL"));
        log.info("응답: {}", res);
    }

    /** 2) ERROR 기관 반복 호출 -> failureRateThreshold 초과로 CircuitBreaker OPEN */
    private static void scenario2_errorOpensCircuit(AgencyCallGuard guard, FakeExternalAgencyClient client) {
        banner("2) ERROR 반복 호출로 CircuitBreaker OPEN 유도");
        for (int i = 1; i <= 10; i++) {
            try {
                guard.execute("AGENCY_ERROR", callOf(client, "AGENCY_ERROR"));
            } catch (AgencyCallRejectedException rejected) {
                log.info("  #{} 거절됨: {}", i, rejected.getMessage());
            } catch (Exception e) {
                log.info("  #{} 실패: {}", i, e.toString());
            }
            if (guard.getState("AGENCY_ERROR") == CircuitBreaker.State.OPEN) {
                log.info("  -> CircuitBreaker OPEN 확인 (call #{})", i);
                break;
            }
        }
    }

    /** 3) OPEN 상태에서 호출이 즉시 차단되는지 확인 (실제 호출 발생 X) */
    private static void scenario3_openBlocksFast(AgencyCallGuard guard, FakeExternalAgencyClient client) {
        banner("3) OPEN 상태에서 빠른 차단");
        int before = client.getInvocationCount("AGENCY_ERROR");
        long start = System.nanoTime();
        try {
            guard.execute("AGENCY_ERROR", callOf(client, "AGENCY_ERROR"));
        } catch (AgencyCallRejectedException rejected) {
            long ms = (System.nanoTime() - start) / 1_000_000L;
            log.info("  예상대로 거절됨({}ms): {}", ms, rejected.getMessage());
        } catch (Exception e) {
            log.info("  실패: {}", e.toString());
        }
        int after = client.getInvocationCount("AGENCY_ERROR");
        log.info("  실제 외부기관 호출 횟수 변화: {} -> {} (변화 없으면 호출이 막힌 것)", before, after);
    }

    /** 4) waitDurationInOpenState(5s) 경과 후 HALF_OPEN -> 성공 시 CLOSED 복귀 */
    private static void scenario4_halfOpenThenClosed(AgencyCallGuard guard, FakeExternalAgencyClient client) throws Exception {
        banner("4) 5초 대기 후 HALF_OPEN -> 성공 -> CLOSED");
        log.info("  OPEN 유지(5초) 대기 중...");
        Thread.sleep(5200L);

        // 기관이 복구되었다고 가정하고 시나리오를 NORMAL 로 전환.
        client.setScenario("AGENCY_ERROR", FakeExternalAgencyClient.Scenario.NORMAL);
        log.info("  기관 복구됨(NORMAL 로 전환). HALF_OPEN 에서 시험 호출 시작.");

        // permittedNumberOfCallsInHalfOpenState=2 -> 성공 2건이면 CLOSED 로 전환.
        for (int i = 1; i <= 2; i++) {
            try {
                AgencyResponse res = guard.execute("AGENCY_ERROR", callOf(client, "AGENCY_ERROR"));
                log.info("  HALF_OPEN 시험 호출 #{} 성공: {} (현재 상태 {})", i, res.getStatus(), guard.getState("AGENCY_ERROR"));
            } catch (Exception e) {
                log.info("  HALF_OPEN 시험 호출 #{} 실패: {}", i, e.toString());
            }
        }
        log.info("  최종 상태: {}", guard.getState("AGENCY_ERROR"));
    }

    /** 5) SLOW 호출 누적 -> slowCallRateThreshold 초과로 OPEN */
    private static void scenario5_slowCallsOpenCircuit(AgencyCallGuard guard, FakeExternalAgencyClient client) {
        banner("5) SLOW 호출 누적으로 slowCallRate 초과 -> OPEN");
        for (int i = 1; i <= 10; i++) {
            try {
                guard.execute("AGENCY_SLOW", callOf(client, "AGENCY_SLOW"));
                log.info("  #{} slow 성공 (현재 상태 {})", i, guard.getState("AGENCY_SLOW"));
            } catch (AgencyCallRejectedException rejected) {
                log.info("  #{} 거절됨: {}", i, rejected.getMessage());
            } catch (Exception e) {
                log.info("  #{} 실패: {}", i, e.toString());
            }
            if (guard.getState("AGENCY_SLOW") == CircuitBreaker.State.OPEN) {
                log.info("  -> slow call 누적으로 CircuitBreaker OPEN 확인 (call #{})", i);
                break;
            }
        }
    }

    /** 가짜 클라이언트 호출을 Callable 로 감싼다. 실제 BXM 적용 시 이 자리에 bxmAgencyClient 호출을 넣으면 된다. */
    private static Callable<AgencyResponse> callOf(final FakeExternalAgencyClient client, final String agencyCode) {
        return new Callable<AgencyResponse>() {
            @Override
            public AgencyResponse call() throws Exception {
                return client.call(new AgencyRequest(agencyCode, "demo-payload"));
            }
        };
    }

    private static void banner(String title) {
        log.info("==================================================");
        log.info("{}", title);
        log.info("==================================================");
    }
}
