package com.example.apiexternal;

import java.util.concurrent.ConcurrentHashMap;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] ★ 진입점(facade) ★
//   → "기관코드 → 상태객체" 매핑을 ConcurrentHashMap 으로 들고 있는 캐시이자,
//     allowCall / recordSuccess / recordFailure 를 외부에 노출하는 정문(門).
//   → 실제 동기화는 여기서 안 하고, 값(ApiExternalHealthState)에게 위임한다.
// =============================================================================

/**
 * 기관코드별 JVM 로컬 상태 캐시 + 호출 제어 진입점.
 *
 * <p><b>thread-safety 핵심 설계:</b></p>
 * <ul>
 *   <li>{@link ConcurrentHashMap} 은 "기관코드 → 상태객체" 매핑 관리에만 쓴다(lock-free 조회).</li>
 *   <li>상태 판단/변경의 동기화는 전적으로 {@link ApiExternalHealthState} 객체 단위 monitor 가 담당.</li>
 *   <li>전역 synchronized 없음. 같은 기관코드끼리만 lock 경합이 생긴다.</li>
 *   <li>이 컨트롤러의 메서드는 외부 IO 를 하지 않으므로 전부 "짧게" 끝난다.</li>
 * </ul>
 */
public class ApiExternalTrafficController {

    // 이 컨트롤러가 사용하는 정책값(불변). 정책은 별도 최상위 클래스 ApiExternalCallPolicy 로 분리됨.
    private final ApiExternalCallPolicy policy;

    // 레벨 전이를 외부(로그/알람/메트릭)로 알리는 리스너. 상태객체 생성 시 함께 주입한다.
    private final ApiExternalEventListener listener;

    // 기관코드 → 상태객체 매핑. 값(ApiExternalHealthState)이 스스로 동기화를 책임진다.
    //  ConcurrentHashMap 이라 조회/삽입이 lock-free 에 가깝다(전역 락 없음).
    private final ConcurrentHashMap<String, ApiExternalHealthState> states =
            new ConcurrentHashMap<String, ApiExternalHealthState>();

    /** 초기 정책값으로 생성. */
    public ApiExternalTrafficController() {
        // defaults() 정책으로 위임 생성.
        this(ApiExternalCallPolicy.defaults());
    }

    /** 정책값을 직접 지정해 생성(테스트/데모용). 리스너는 기본(로깅/카운터) 구현 사용. */
    public ApiExternalTrafficController(ApiExternalCallPolicy policy) {
        this(policy, new LoggingApiExternalEventListener());
    }

    /**
     * 정책값과 리스너를 모두 지정해 생성(운영 적용 형태).
     *
     * @param policy   판단 기준 정책값
     * @param listener 레벨 전이 통지 리스너. ★ state lock 안에서 호출되므로 짧게 끝나는 구현이어야 한다.
     */
    public ApiExternalTrafficController(ApiExternalCallPolicy policy,
                                        ApiExternalEventListener listener) {
        this.policy = policy;
        this.listener = listener;
    }

    /**
     * 기관 상태 객체를 얻는다. 없으면 그 자리에서 새로 만든다.
     *
     * <p>computeIfAbsent: "키가 없을 때만" 람다(여기선 익명 Function)를 실행해 값을 만든다.
     * 이 동작이 atomic 이라, 여러 thread 가 같은 기관코드로 동시에 들어와도
     * 상태 객체는 <b>딱 1개만</b> 생성된다(중복 생성으로 기록이 둘로 갈리는 일 방지).
     * 람다 대신 익명 클래스를 쓴 것은 Lombok/람다 미사용 정책 때문(Java 1.8 에서 정상 동작).</p>
     */
    private ApiExternalHealthState stateOf(final String orgCode) {
        return states.computeIfAbsent(orgCode, new java.util.function.Function<String, ApiExternalHealthState>() {
            @Override
            public ApiExternalHealthState apply(String code) {
                // 이 기관의 상태 객체를 정책/리스너와 함께 새로 만든다.
                return new ApiExternalHealthState(code, policy, listener);
            }
        });
    }

    /** 호출 직전 허용 여부 확인. 상태객체에 위임하며 짧게 끝난다. */
    public boolean allowCall(String orgCode) {
        return stateOf(orgCode).allowCall();
    }

    /** 호출 성공 기록. 상태객체에 위임하며 짧게 끝난다. */
    public void recordSuccess(String orgCode, long elapsedMillis) {
        stateOf(orgCode).recordSuccess(elapsedMillis);
    }

    /** 호출 실패 기록. 상태객체에 위임하며 짧게 끝난다. */
    public void recordFailure(String orgCode, long elapsedMillis) {
        stateOf(orgCode).recordFailure(elapsedMillis);
    }

    // ----- 조회/관측용 (로그·테스트에서 현재 상태를 들여다볼 때) -----

    /** 현재 레벨 조회. */
    public ApiExternalLevel getLevel(String orgCode) {
        return stateOf(orgCode).getLevel();
    }

    /** 현재 허용율(%) 조회. */
    public int getAllowRatePercent(String orgCode) {
        return stateOf(orgCode).getAllowRatePercent();
    }

    /** 차단 만료 시각(ms) 조회. */
    public long getBlockedUntilMillis(String orgCode) {
        return stateOf(orgCode).getBlockedUntilMillis();
    }

    /** 현재 윈도우 스냅샷 조회. */
    public MetricsSnapshot getSnapshot(String orgCode) {
        return stateOf(orgCode).getSnapshot();
    }

    /** 적용 중인 정책 조회. */
    public ApiExternalCallPolicy getPolicy() {
        return policy;
    }
}
