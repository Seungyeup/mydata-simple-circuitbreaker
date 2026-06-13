package com.example.apiexternal;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;

// =============================================================================
// [목업 코드 / MOCK]  ← 실제 운영에는 들어가지 않는다!
//   → 외부기관을 흉내내는 가짜 클라이언트(빠른성공/지연/에러/랜덤).
//   → 실제 운영에서는 이 자리를 "BXM 기관 호출 클라이언트"가 대신한다.
//   → 테스트가 "실제 호출이 몇 번 일어났는지" 셀 수 있도록 call count 를 제공한다.
// =============================================================================

/**
 * 외부기관 호출을 흉내내는 가짜 클라이언트(목업).
 *
 * <pre>
 * NORMAL         : 빠르게 성공
 * SLOW           : slowSleepMillis 만큼 sleep 후 성공 (기본 2500ms)
 * ERROR          : SocketTimeoutException 발생 (기관 장애 — 분류기가 실패로 집계)
 * BUSINESS_ERROR : RuntimeException 발생 (업무 오류 — 기관은 정상, 실패로 집계 안 됨)
 * RANDOM         : 성공/지연/기관장애 랜덤
 * </pre>
 */
public class FakeExternalAgencyClient implements ApiExternalClient {

    /** 기관별로 어떤 식으로 응답할지 결정하는 시나리오. */
    public enum Scenario {
        NORMAL,          // 빠른 성공
        SLOW,            // 느린 성공
        ERROR,           // 기관 장애(타임아웃) — 실패로 집계되는 쪽
        BUSINESS_ERROR,  // 업무 오류(기관 정상) — 실패로 집계되면 안 되는 쪽
        RANDOM           // 성공/지연/기관장애를 랜덤하게
    }

    // 기관코드 → 시나리오. 동시 접근 대비 ConcurrentHashMap.
    private final ConcurrentHashMap<String, Scenario> scenarios = new ConcurrentHashMap<String, Scenario>();
    // 기관코드 → 실제 호출 횟수. AtomicInteger 로 thread-safe 카운팅.
    private final ConcurrentHashMap<String, AtomicInteger> callCounts = new ConcurrentHashMap<String, AtomicInteger>();

    // SLOW/RANDOM 시 sleep 시간. 데모는 기본 2500ms, 테스트는 짧게 줘서 빠르게 검증.
    private final long slowSleepMillis;

    /** 기본 생성자: SLOW sleep 2500ms. */
    public FakeExternalAgencyClient() {
        this(2500L);
    }

    /** @param slowSleepMillis SLOW/RANDOM 시 sleep 할 시간(ms). */
    public FakeExternalAgencyClient(long slowSleepMillis) {
        this.slowSleepMillis = slowSleepMillis;
    }

    /** 기관코드별 시나리오 등록. */
    public void setScenario(String orgCode, Scenario scenario) {
        scenarios.put(orgCode, scenario);
    }

    /** 해당 기관에 대해 실제로 수행된 호출 횟수. (테스트 검증용) */
    public int getCallCount(String orgCode) {
        // 아직 한 번도 호출 안 됐으면 null → 0 으로 취급.
        AtomicInteger c = callCounts.get(orgCode);
        return c == null ? 0 : c.get();
    }

    /**
     * 외부기관 호출 흉내. 시나리오에 따라 빠른성공/지연/에러를 낸다.
     *
     * <p>여기 진입했다는 것은 "가드가 호출을 허용했다"는 뜻이다.
     * BLOCKED 라면 가드가 막아 이 메서드까지 절대 오면 안 된다(테스트 4가 이를 검증).</p>
     */
    @Override
    public ApiExternalResponse call(ApiExternalRequest request) throws Exception {
        // 요청에서 기관코드 꺼내기.
        String orgCode = request.getOrgCode();

        // 실제 호출이 "수행"되었음을 카운트(맨 먼저 세어, 어떤 분기로 가든 누락 없게).
        countCall(orgCode);

        // 이 기관의 시나리오 조회(미등록이면 기본 NORMAL).
        Scenario scenario = scenarios.get(orgCode);
        if (scenario == null) {
            scenario = Scenario.NORMAL;
        }

        // 시나리오별 동작.
        switch (scenario) {
            case NORMAL:
                // 즉시 성공 응답.
                return new ApiExternalResponse(orgCode, "OK");

            case SLOW:
                // slowSleepMillis 만큼 자고(=느린 응답 흉내) 성공.
                sleep(slowSleepMillis);
                return new ApiExternalResponse(orgCode, "OK(slow)");

            case ERROR:
                // 외부기관 장애 흉내. 실제 기관 장애의 전형인 "타임아웃"으로 시뮬레이션한다
                //  (DefaultApiExternalFailureClassifier 가 실패로 분류하는 타입).
                throw new java.net.SocketTimeoutException(
                        "Simulated external timeout for agency=" + orgCode);

            case BUSINESS_ERROR:
                // 업무 오류 흉내(기관은 살아서 "거절" 응답을 준 상황).
                //  분류기가 실패로 집계하면 안 되는 타입(RuntimeException).
                throw new RuntimeException("Simulated business error for agency=" + orgCode);

            case RANDOM:
            default:
                // 0/1/2 주사위로 빠른성공/지연성공/기관장애 중 하나.
                int dice = ThreadLocalRandom.current().nextInt(3);
                if (dice == 0) {
                    return new ApiExternalResponse(orgCode, "OK(random-fast)");
                } else if (dice == 1) {
                    sleep(slowSleepMillis);
                    return new ApiExternalResponse(orgCode, "OK(random-slow)");
                } else {
                    throw new java.net.SocketTimeoutException(
                            "Simulated random timeout for agency=" + orgCode);
                }
        }
    }

    /**
     * 기관별 호출 횟수를 1 늘린다(thread-safe).
     * ConcurrentHashMap + AtomicInteger 조합으로, 카운터 객체는 기관당 1개만 생기고
     * 그 안의 증가는 원자적(incrementAndGet)으로 처리된다.
     */
    private void countCall(String orgCode) {
        // 기존 카운터 조회.
        AtomicInteger counter = callCounts.get(orgCode);
        if (counter == null) {
            // 없으면 새로 만들어 넣되, putIfAbsent 로 "동시에 둘이 만들면 먼저 들어간 것" 을 채택.
            counter = new AtomicInteger(0);
            AtomicInteger existing = callCounts.putIfAbsent(orgCode, counter);
            if (existing != null) {
                // 다른 thread 가 먼저 넣었으면 그걸 쓴다(내 것은 버린다).
                counter = existing;
            }
        }
        // 원자적으로 +1.
        counter.incrementAndGet();
    }

    /** 지정 시간만큼 sleep. 인터럽트가 오면 깔끔히 플래그를 복원하고 빠져나온다. */
    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            // 인터럽트 상태를 다시 세팅(좋은 시민 규칙). 여기선 그대로 종료.
            Thread.currentThread().interrupt();
        }
    }
}
