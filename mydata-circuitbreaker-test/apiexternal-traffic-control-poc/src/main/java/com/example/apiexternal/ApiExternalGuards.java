package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] ★ 앱 전역 단일 인스턴스(싱글톤) 보관소 ★
//   → ApiExternalTrafficController 는 기관별 상태(윈도우)를 내부 states 맵에 "누적"한다.
//     따라서 거래마다 new 하면 매번 빈 맵으로 시작해 total 이 1 에서 안 늘고 영원히 NORMAL 이 된다.
//   → 이 보관소를 통해 "앱 생명주기 내내 살아있는 하나의 인스턴스"를 공유해야 누적이 동작한다.
//   → 중첩/내부 클래스를 쓰지 않는다(프레임워크 제약). static 필드 초기화만으로 싱글톤을 만든다.
// =============================================================================

/**
 * 외부호출 제어 객체(컨트롤러/가드/리스너)의 앱 전역 싱글톤 보관소.
 *
 * <p><b>사용법(거래 코드):</b></p>
 * <pre>
 *   ApiExternalCallGuard guard = ApiExternalGuards.guard();
 *   ApiExternalResponse resp = guard.execute(orgCode, new Callable&lt;ApiExternalResponse&gt;() {
 *       public ApiExternalResponse call() throws Exception { return realCall(...); }
 *   });
 * </pre>
 *
 * <p><b>thread-safety:</b> 아래 {@code static final} 필드들은 이 클래스가 처음 사용될 때
 * JVM 의 클래스 초기화 규칙에 의해 <b>단 한 번, 단일 스레드로</b> 초기화된다(다른 스레드는
 * 초기화 완료까지 블록된 뒤 happens-before 로 결과를 본다). 그래서 중첩 클래스(holder 관용구)나
 * {@code synchronized} 없이도 안전한 싱글톤이 된다.</p>
 *
 * <p><b>초기화 순서:</b> static 필드는 선언된 텍스트 순서대로 초기화된다.
 * LISTENER → POLICY → CONTROLLER(POLICY·LISTENER 사용) → GUARD(CONTROLLER·LISTENER 사용)
 * 순이라 의존 관계가 항상 먼저 채워진다. 순서를 바꾸지 말 것.</p>
 *
 * <p><b>정책 정의의 단일 지점:</b> 이 앱이 어떤 정책으로 도는지는 {@link #POLICY} 한 곳에서만
 * 정해진다. 정책을 바꾸려면 여기만 고치면 된다.</p>
 */
public final class ApiExternalGuards {

    // ★ 리스너는 컨트롤러(레벨 전이 이벤트)와 가드(거부 이벤트)가 "같은 인스턴스"를 공유해야
    //   거부 카운터/전이 로그가 한곳에 일관되게 모인다. 절대 따로 new 하지 말 것.
    private static final ApiExternalEventListener LISTENER =
            new LoggingApiExternalEventListener();

    // ★ 적용 정책. 운영/테스트에 맞게 이 한 줄만 바꾼다.
    //   - 운영 기본값:        ApiExternalCallPolicy.defaults()
    //   - 다른 값이 필요하면:  new ApiExternalCallPolicy(new SlidingWindowConfig(...), ...)
    private static final ApiExternalCallPolicy POLICY =
            ApiExternalCallPolicy.defaults();

    // ★ 상태가 누적되는 핵심 객체. 이 인스턴스 하나가 유지되는 것이 누적의 전부.
    private static final ApiExternalTrafficController CONTROLLER =
            new ApiExternalTrafficController(POLICY, LISTENER);

    // 가드는 가변 상태가 없어 공유/매번생성 모두 무방하나, 같은 곳에서 들고 있는 편이 깔끔하다.
    //   ※ enforceMode: 운영 첫 도입은 false(관측 모드)로 시작해 임계치를 1~2주 검증한 뒤
    //     true(실제 차단)로 전환할 것을 권장. 지금은 차단 동작 확인을 위해 true.
    private static final ApiExternalCallGuard GUARD =
            new ApiExternalCallGuard(
                    CONTROLLER,
                    new DefaultApiExternalFailureClassifier(),
                    true,
                    LISTENER);

    /** 인스턴스화 금지(정적 진입점만 제공). */
    private ApiExternalGuards() {
    }

    /** 공유 가드(거래 코드가 직접 쓰는 진입점). */
    public static ApiExternalCallGuard guard() {
        return GUARD;
    }

    /** 공유 컨트롤러(상태 조회/관측이 필요할 때). */
    public static ApiExternalTrafficController controller() {
        return CONTROLLER;
    }
}
