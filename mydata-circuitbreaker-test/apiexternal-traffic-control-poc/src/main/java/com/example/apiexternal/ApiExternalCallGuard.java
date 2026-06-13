package com.example.apiexternal;

import java.util.concurrent.Callable;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] ★ 실제 BXM 적용 시 호출부가 직접 쓰는 클래스 ★
//   → 외부기관 호출을 한 겹 감싸는 wrapper.
//   → "lock 잡는 구간(허용판단/기록)" 과 "lock 없는 구간(실제 HTTP 호출)" 을
//     시간적으로 분리하는 것이 이 클래스의 존재 이유.
// =============================================================================

/**
 * 실제 외부기관 호출부를 감싸는 wrapper.
 *
 * <p>BXM 내부(thread pool / HTTP client)를 건드리지 않고, 호출 "직전/직후"만 감싸 제어한다.</p>
 *
 * <p><b>가장 중요한 규칙:</b> {@code actualCall.call()} 실행 중에는
 * {@link ApiExternalHealthState} 의 lock 이 절대 잡혀 있으면 안 된다.
 * 아래 execute 흐름을 보면 lock 구간과 IO 구간이 완전히 분리되어 있다:
 * allowCall() 이 반환되는 순간 lock 은 이미 풀려 있고, 그 다음에 IO 를 한다.
 * 기록도 IO 가 끝난 뒤 별도로 lock 을 잠깐 잡았다 푼다.</p>
 */
public class ApiExternalCallGuard {

    // 상태 조회/기록을 위임할 컨트롤러.
    private final ApiExternalTrafficController controller;

    // 예외를 "기관 장애 / 업무 오류"로 분류하는 분류기.
    //  ★ 운영 필수: 업무 오류(인증 만료 등)를 실패로 세면 멀쩡한 기관이 차단된다.
    private final ApiExternalFailureClassifier classifier;

    // true = 거부를 실제로 적용(예외 발생). false = 관측 모드(거부 "되었을" 사실만
    //  리스너에 기록하고 호출은 그대로 진행) — 운영 반영 초기 임계치 검증용.
    private final boolean enforceMode;

    // 거부 이벤트(실제 거부/관측 모드의 가상 거부)를 알리는 리스너.
    private final ApiExternalEventListener listener;

    /**
     * 기본 생성자: 기본 분류기(통신 예외만 실패) + 차단 적용(enforce) + 기본(로깅/카운터) 리스너.
     * @param controller 기관 상태를 관리하는 컨트롤러(보통 앱 전체에서 싱글톤)
     */
    public ApiExternalCallGuard(ApiExternalTrafficController controller) {
        this(controller, new DefaultApiExternalFailureClassifier(), true,
                new LoggingApiExternalEventListener());
    }

    /**
     * 운영 적용 형태의 생성자: 분류기/모드/리스너를 직접 지정한다.
     *
     * <p><b>운영 반영 절차 권장:</b> 처음에는 {@code enforceMode=false}(관측 모드)로 배포해
     * "이 임계치였으면 언제 어떤 기관이 거부됐을지"를 리스너 카운터/로그로 1~2주 검증한 뒤,
     * {@code enforceMode=true} 로 전환한다.</p>
     *
     * @param controller  기관 상태를 관리하는 컨트롤러
     * @param classifier  예외 분류기(실제 BXM 클라이언트의 예외 체계에 맞춘 구현)
     * @param enforceMode true = 거부 적용, false = 관측 모드(기록만 하고 통과)
     * @param listener    거부 이벤트 리스너(컨트롤러와 같은 인스턴스 공유 권장)
     */
    public ApiExternalCallGuard(ApiExternalTrafficController controller,
                                ApiExternalFailureClassifier classifier,
                                boolean enforceMode,
                                ApiExternalEventListener listener) {
        this.controller = controller;
        this.classifier = classifier;
        this.enforceMode = enforceMode;
        this.listener = listener;
    }

    /**
     * 외부기관 호출을 "호출 제어와 함께" 실행한다.
     *
     * @param orgCode 기관코드
     * @param actualCall 실제 외부기관 호출(BXM client 호출 등)을 담은 Callable
     * @param <T>        호출 결과 타입
     * @return actualCall 의 결과
     * @throws ApiExternalCallRejectedException 차단되어 거부된 경우(실제 호출 수행 안 함).
     *                                          관측 모드에서는 발생하지 않는다.
     * @throws Exception                   actualCall 이 던진 예외를 그대로 전파
     */
    public <T> T execute(String orgCode, Callable<T> actualCall) throws Exception {

        // --- 1) 호출 직전 허용 여부 확인 (여기서 lock 을 "잠깐" 잡았다 즉시 푼다) ---
        if (!controller.allowCall(orgCode)) {
            // 거부 판정 → 우선 리스너에 알린다(거부 카운터/모니터링).
            //  ★ 리스너는 외부 주입 코드 → 버그로 예외를 던져도 호출 제어가 깨지면 안 되므로 격리.
            //    (특히 관측 모드에서 리스너 예외가 새면 "차단 없이 검증"이라는 취지가 무너진다.)
            ApiExternalLevel levelAtRejection = controller.getLevel(orgCode);
            try {
                listener.onCallRejected(orgCode, levelAtRejection, enforceMode);
            } catch (RuntimeException listenerBug) {
                System.err.println("[ApiExternal] event listener threw on rejection (ignored): "
                        + listenerBug);
            }
            if (enforceMode) {
                // 거부 적용: 실제 외부기관 호출을 하지 않고 빠르게 실패(fast fail).
                //  현재 레벨을 함께 담아 던진다(호출부가 우회 처리에 참고).
                throw new ApiExternalCallRejectedException(orgCode, levelAtRejection);
            }
            // 관측 모드: "거부했을 것"이라는 사실만 위에서 기록하고, 호출은 그대로 진행한다.
            //  → 차단 없이 실데이터로 임계치를 검증할 수 있다.
        }

        // --- 2) 실제 외부기관 호출 (★★ 이 구간에는 어떤 lock 도 잡혀 있지 않다 ★★) ---
        //  nanoTime: 경과시간 측정 전용 시계(절대시각 아님, 음수 안 됨, 단조 증가).
        long start = System.nanoTime();
        try {
            // 진짜 외부 호출. 느려도(예: 2초) 이 시간 동안 lock 점유는 0 이다.
            T result = actualCall.call();
            // --- 3a) 성공 기록 (IO 가 끝난 뒤 lock 을 "잠깐" 잡았다 푼다) ---
            controller.recordSuccess(orgCode, elapsedMillisSince(start));
            return result;
        } catch (Exception e) {
            // --- 3b) 예외 분류 후 기록 ---
            //  걸린 시간은 분류와 무관하게 측정(업무 오류라도 느렸으면 slow 로 집계되어야 한다).
            long elapsedMillis = elapsedMillisSince(start);
            if (classifier.isAgencyFailure(e)) {
                // 기관 장애 신호(타임아웃/연결오류 등) → 실패로 기록 → 상태 재평가.
                controller.recordFailure(orgCode, elapsedMillis);
            } else {
                // 업무 오류(기관은 살아서 응답함) → 성공으로 기록(억울한 차단 방지).
                controller.recordSuccess(orgCode, elapsedMillis);
            }
            // 예외 자체는 호출부로 그대로 전파한다(여기서 삼키지 않는다).
            throw e;
        }
    }

    /** start(nanoTime) 이후 경과 시간을 ms 로 환산. */
    private static long elapsedMillisSince(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }
}
