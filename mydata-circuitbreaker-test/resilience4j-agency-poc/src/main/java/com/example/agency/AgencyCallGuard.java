package com.example.agency;

import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.retry.Retry;
import io.github.resilience4j.retry.RetryConfig;

/**
 * 외부기관 호출부를 감싸는 "보호 래퍼".
 *
 * <h2>설계 의도</h2>
 * <ul>
 *   <li>비즈니스 코드는 Resilience4j 를 전혀 모르고, {@link #execute(String, Callable)} 만 호출한다.
 *       (Resilience4j 의존성은 모두 이 클래스 안에 모은다.)</li>
 *   <li>BXM 내부 thread pool 이나 HTTP client 를 직접 건드리지 않는다. 호출부를 데코레이터로 감쌀 뿐이다.</li>
 *   <li>기관(agencyCode)별로 CircuitBreaker / Bulkhead / Retry 인스턴스를 따로 관리한다.
 *       한 기관의 장애가 다른 기관 호출을 막지 않도록 격리(bulkhead)한다.</li>
 * </ul>
 *
 * <h2>왜 SemaphoreBulkhead 인가</h2>
 * ThreadPoolBulkhead 는 호출을 별도 thread pool 에서 실행한다. 하지만 우리는 BXM 의 thread 모델을
 * 그대로 두고 "현재 thread" 에서 동시 호출 수만 제한하고 싶으므로, 세마포어 기반 Bulkhead 를 쓴다.
 * (BXM thread pool 을 직접 제어/대체하지 않는다.)
 */
public class AgencyCallGuard {

    private static final Logger log = LoggerFactory.getLogger(AgencyCallGuard.class);

    // 기관별 인스턴스 저장소. 요구사항대로 ConcurrentHashMap 기반.
    private final ConcurrentHashMap<String, CircuitBreaker> circuitBreakers = new ConcurrentHashMap<String, CircuitBreaker>();
    private final ConcurrentHashMap<String, Bulkhead> bulkheads = new ConcurrentHashMap<String, Bulkhead>();
    private final ConcurrentHashMap<String, Retry> retries = new ConcurrentHashMap<String, Retry>();

    // 모든 기관이 공유하는 기본 설정. (필요하면 기관별로 다른 config 를 주도록 확장 가능)
    private final CircuitBreakerConfig circuitBreakerConfig;
    private final BulkheadConfig bulkheadConfig;
    private final RetryConfig retryConfig;

    public AgencyCallGuard() {
        this.circuitBreakerConfig = defaultCircuitBreakerConfig();
        this.bulkheadConfig = defaultBulkheadConfig();
        this.retryConfig = defaultRetryConfig();
    }

    // ------------------------------------------------------------------
    // 설정
    // ------------------------------------------------------------------

    private CircuitBreakerConfig defaultCircuitBreakerConfig() {
        return CircuitBreakerConfig.custom()
                // 최근 N 건(횟수 기준)으로 실패율을 계산한다.
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(10)
                // 통계가 의미 있어지는 최소 호출 수. 이 수 미만이면 OPEN 판정하지 않는다.
                .minimumNumberOfCalls(5)
                // 실패율 임계치(%). 초과 시 OPEN.
                .failureRateThreshold(50)
                // 느린 호출 비율 임계치(%). 초과 시 OPEN.
                .slowCallRateThreshold(50)
                // 이 시간을 넘기면 "느린 호출"로 집계한다.
                .slowCallDurationThreshold(Duration.ofMillis(1000))
                // OPEN 유지 시간. 이 시간이 지나면 HALF_OPEN 으로 전환된다.
                .waitDurationInOpenState(Duration.ofSeconds(5))
                // HALF_OPEN 에서 시험 삼아 허용하는 호출 수.
                .permittedNumberOfCallsInHalfOpenState(2)
                // 예외는 기본적으로 실패로 집계한다.
                // (단, 아래 두 예외는 "기관 자체의 실패"가 아니므로 실패 통계에서 제외한다.)
                .ignoreExceptions(CallNotPermittedException.class, BulkheadFullException.class)
                .build();
    }

    private BulkheadConfig defaultBulkheadConfig() {
        return BulkheadConfig.custom()
                // 기관별 동시 호출 한도.
                .maxConcurrentCalls(3)
                // 슬롯이 빌 때까지 최대 대기 시간. 초과 시 BulkheadFullException 으로 빠르게 거절.
                .maxWaitDuration(Duration.ofMillis(100))
                .build();
    }

    private RetryConfig defaultRetryConfig() {
        return RetryConfig.custom()
                // 무분별한 재시도는 외부기관 장애를 키운다. 총 2회(최초 1 + 재시도 1)로 낮게 유지.
                .maxAttempts(2)
                .waitDuration(Duration.ofMillis(200))
                // CircuitBreaker OPEN 거절(CallNotPermitted)이나 Bulkhead 거절(BulkheadFull)은
                // 재시도해봤자 의미가 없고 부하만 키우므로 재시도 대상에서 제외한다.
                .ignoreExceptions(CallNotPermittedException.class, BulkheadFullException.class)
                .build();
    }

    // ------------------------------------------------------------------
    // 기관별 인스턴스 lazy 생성
    // ------------------------------------------------------------------

    private CircuitBreaker getCircuitBreaker(final String agencyCode) {
        return circuitBreakers.computeIfAbsent(agencyCode, code -> {
            CircuitBreaker cb = CircuitBreaker.of(code, circuitBreakerConfig);
            // 상태 변화(CLOSED <-> OPEN <-> HALF_OPEN)를 로그로 남긴다.
            cb.getEventPublisher()
                    .onStateTransition(event -> log.info("[CB][{}] 상태 변화: {} -> {}",
                            code,
                            event.getStateTransition().getFromState(),
                            event.getStateTransition().getToState()))
                    .onCallNotPermitted(event -> log.warn("[CB][{}] OPEN 상태 - 호출 차단(빠른 실패)", code))
                    .onSlowCallRateExceeded(event -> log.warn("[CB][{}] slowCallRate 초과: {}%", code, event.getSlowCallRate()))
                    .onFailureRateExceeded(event -> log.warn("[CB][{}] failureRate 초과: {}%", code, event.getFailureRate()));
            return cb;
        });
    }

    private Bulkhead getBulkhead(final String agencyCode) {
        return bulkheads.computeIfAbsent(agencyCode, code -> Bulkhead.of(code, bulkheadConfig));
    }

    private Retry getRetry(final String agencyCode) {
        return retries.computeIfAbsent(agencyCode, code -> Retry.of(code, retryConfig));
    }

    // ------------------------------------------------------------------
    // 핵심 진입점
    // ------------------------------------------------------------------

    /**
     * 외부기관 호출을 보호 로직으로 감싸 실행한다.
     *
     * <h3>데코레이터 적용 순서 (중요)</h3>
     * 안쪽부터 바깥쪽으로 다음과 같이 감싼다.
     * <pre>
     *   Retry ( CircuitBreaker ( Bulkhead ( 실제호출 ) ) )
     * </pre>
     * <ul>
     *   <li><b>Bulkhead 가 가장 안쪽</b>: 실제 호출 직전에 동시 호출 수를 제한한다.
     *       동시성 한도는 "실제로 호출이 나가는 지점" 기준으로 거는 것이 맞다.</li>
     *   <li><b>CircuitBreaker 가 그 바깥</b>: 회로가 OPEN 이면 Bulkhead 슬롯을 잡기도 전에 즉시 차단한다.</li>
     *   <li><b>Retry 가 가장 바깥</b>: 한 번의 시도(=CB+Bulkhead 통과 후 호출)가 실패하면 재시도한다.
     *       Retry 를 바깥에 두면, 재시도할 때마다 CircuitBreaker 와 Bulkhead 를 다시 거친다.
     *       즉 회로가 그 사이 OPEN 되면 재시도가 곧바로 차단되어 장애 확산을 막는다.</li>
     * </ul>
     * Resilience4j 공식 권장 순서이기도 하다.
     *
     * @param agencyCode 기관 식별자 (CB/Bulkhead/Retry 인스턴스 키)
     * @param actualCall 실제 외부기관 호출 로직 (BXM 호출부를 여기에 넣는다)
     * @param <T>        응답 타입
     * @return 호출 결과
     * @throws AgencyCallRejectedException CB OPEN 또는 Bulkhead 한도 초과로 "호출 전에" 거절된 경우
     * @throws Exception                   실제 호출이 던진 예외(재시도 후에도 실패한 경우)
     */
    public <T> T execute(String agencyCode, Callable<T> actualCall) throws Exception {
        CircuitBreaker circuitBreaker = getCircuitBreaker(agencyCode);
        Bulkhead bulkhead = getBulkhead(agencyCode);
        Retry retry = getRetry(agencyCode);

        // 안쪽 -> 바깥쪽 순으로 데코레이트. (static decorate 메서드만 사용해 resilience4j-all 의존 불필요)
        Callable<T> guarded = Bulkhead.decorateCallable(bulkhead, actualCall);
        guarded = CircuitBreaker.decorateCallable(circuitBreaker, guarded);
        guarded = Retry.decorateCallable(retry, guarded);

        long start = System.nanoTime();
        try {
            T result = guarded.call();
            long tookMs = elapsedMs(start);
            log.info("[CALL][{}] 성공 - 소요 {}ms", agencyCode, tookMs);
            return result;
        } catch (CallNotPermittedException e) {
            // CircuitBreaker 가 OPEN 이라 실제 호출이 막힌 경우 -> 빠른 실패
            long tookMs = elapsedMs(start);
            log.warn("[CALL][{}] 거절(CircuitBreaker OPEN) - 소요 {}ms", agencyCode, tookMs);
            throw new AgencyCallRejectedException(agencyCode,
                    "CircuitBreaker OPEN 으로 호출이 차단되었습니다: " + agencyCode, e);
        } catch (BulkheadFullException e) {
            // 동시 호출 한도 초과로 거절된 경우 -> 빠른 실패
            long tookMs = elapsedMs(start);
            log.warn("[CALL][{}] 거절(Bulkhead full) - 소요 {}ms", agencyCode, tookMs);
            throw new AgencyCallRejectedException(agencyCode,
                    "Bulkhead 동시 호출 한도 초과로 거절되었습니다: " + agencyCode, e);
        } catch (Exception e) {
            // 실제 호출이 (재시도 후에도) 실패한 경우
            long tookMs = elapsedMs(start);
            log.warn("[CALL][{}] 실패 - 소요 {}ms - {}", agencyCode, tookMs, e.toString());
            throw e;
        }
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    // ------------------------------------------------------------------
    // 상태 조회용 (데모/테스트 편의)
    // ------------------------------------------------------------------

    /** 해당 기관 CircuitBreaker 의 현재 상태를 반환한다(없으면 CLOSED 로 간주해 인스턴스 생성). */
    public CircuitBreaker.State getState(String agencyCode) {
        return getCircuitBreaker(agencyCode).getState();
    }

    /** 테스트/데모에서 회로를 강제로 리셋(CLOSED, 통계 초기화)할 때 사용. */
    public void reset(String agencyCode) {
        getCircuitBreaker(agencyCode).reset();
    }
}
