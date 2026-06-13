package com.example.agency;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 실제 외부기관(HTTP) 호출을 대신하는 가짜 클라이언트.
 *
 * <p>실제 네트워크 호출 대신 {@link Thread#sleep(long)} 과 예외로 다음 시나리오를 시뮬레이션한다.
 * <ul>
 *   <li>{@link Scenario#NORMAL} : 약 50ms 후 빠르게 성공</li>
 *   <li>{@link Scenario#SLOW}   : 1500ms 지연 후 성공 (CircuitBreaker 의 slowCallDurationThreshold=1000ms 를 초과)</li>
 *   <li>{@link Scenario#ERROR}  : RuntimeException 발생</li>
 *   <li>{@link Scenario#RANDOM} : 위 세 가지를 랜덤하게 수행</li>
 * </ul>
 *
 * <p>기본 시나리오는 agencyCode 안에 들어있는 키워드(NORMAL/SLOW/ERROR/RANDOM)로 추론한다.
 * 또한 {@link #setScenario(String, Scenario)} 로 런타임에 시나리오를 바꿀 수 있어
 * "장애 → 복구" 같은 흐름(HALF_OPEN → CLOSED 데모)을 재현할 수 있다.
 *
 * <p>테스트에서 "OPEN 상태에서는 실제 호출이 일어나지 않는다"를 검증하기 위해
 * agencyCode 별 실제 호출 횟수를 카운트한다.
 */
public class FakeExternalAgencyClient implements AgencyClient {

    public enum Scenario {
        NORMAL, SLOW, ERROR, RANDOM
    }

    /** RANDOM 시나리오용. Math.random 대신 시드 고정 가능한 java.util.Random 사용. */
    private final java.util.Random random = new java.util.Random(20260601L);

    private final ConcurrentHashMap<String, Scenario> scenarioOverrides = new ConcurrentHashMap<String, Scenario>();
    private final ConcurrentHashMap<String, AtomicInteger> invocationCounts = new ConcurrentHashMap<String, AtomicInteger>();

    /** 런타임에 특정 기관의 시나리오를 바꾼다(복구 시뮬레이션 등). */
    public void setScenario(String agencyCode, Scenario scenario) {
        scenarioOverrides.put(agencyCode, scenario);
    }

    /** 해당 기관에 대해 "실제로" call() 본문까지 진입한 횟수. */
    public int getInvocationCount(String agencyCode) {
        AtomicInteger c = invocationCounts.get(agencyCode);
        return c == null ? 0 : c.get();
    }

    public void resetInvocationCount(String agencyCode) {
        invocationCounts.put(agencyCode, new AtomicInteger(0));
    }

    @Override
    public AgencyResponse call(AgencyRequest request) throws Exception {
        String agencyCode = request.getAgencyCode();
        // 이 카운터 증가가 곧 "외부기관을 실제로 호출했다"는 의미다.
        invocationCounts.computeIfAbsent(agencyCode, k -> new AtomicInteger(0)).incrementAndGet();

        Scenario scenario = resolveScenario(agencyCode);
        switch (scenario) {
            case NORMAL:
                return doNormal(agencyCode);
            case SLOW:
                return doSlow(agencyCode);
            case ERROR:
                return doError(agencyCode);
            case RANDOM:
            default:
                return doRandom(agencyCode);
        }
    }

    private Scenario resolveScenario(String agencyCode) {
        Scenario override = scenarioOverrides.get(agencyCode);
        if (override != null) {
            return override;
        }
        if (agencyCode == null) {
            return Scenario.NORMAL;
        }
        String upper = agencyCode.toUpperCase();
        if (upper.contains("SLOW")) {
            return Scenario.SLOW;
        }
        if (upper.contains("ERROR")) {
            return Scenario.ERROR;
        }
        if (upper.contains("RANDOM")) {
            return Scenario.RANDOM;
        }
        return Scenario.NORMAL;
    }

    private AgencyResponse doNormal(String agencyCode) throws InterruptedException {
        Thread.sleep(50L);
        return AgencyResponse.ok("[" + agencyCode + "] normal success");
    }

    private AgencyResponse doSlow(String agencyCode) throws InterruptedException {
        // slowCallDurationThreshold(1000ms) 를 확실히 초과하도록 1500ms 지연.
        Thread.sleep(1500L);
        return AgencyResponse.ok("[" + agencyCode + "] slow success (1500ms)");
    }

    private AgencyResponse doError(String agencyCode) {
        throw new RuntimeException("[" + agencyCode + "] simulated external agency failure");
    }

    private AgencyResponse doRandom(String agencyCode) throws Exception {
        int r = random.nextInt(3);
        switch (r) {
            case 0:
                return doNormal(agencyCode);
            case 1:
                return doSlow(agencyCode);
            default:
                return doError(agencyCode);
        }
    }
}
