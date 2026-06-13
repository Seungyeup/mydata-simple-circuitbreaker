package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → 호출 제어 정책값 묶음(불변). 원래 ApiExternalTrafficController 의 중첩 클래스였으나,
//     프레임워크(BXM) 특성상 중첩 클래스를 쓰지 않도록 최상위 클래스로 분리했다.
//   → 생성자 파라미터 수 제약(≤5)을 지키기 위해, 값들을 의미 단위 3개 객체로 묶어 받는다:
//       SlidingWindowConfig / RateThreshold(×2) / ThrottleAction  → 생성자 인자 4개.
//   → 단, 내부에서는 그 값들을 "플랫 필드"로 펼쳐 보관한다. 그래야 사용처
//     (ApiExternalHealthState 의 policy.windowSize / policy.slowRateToSlowThreshold 등)
//     코드를 바꾸지 않아도 된다.
// =============================================================================

/**
 * 호출 제어 정책값 묶음(불변).
 *
 * <p>모든 임계치/시간값을 한곳에 모아 둔 설정 객체. 한 번 만들면 값이 안 바뀐다(final).
 * 운영 초기값은 {@link #defaults()}, 테스트/데모는 빠른 검증을 위해 값을 직접 지정한다.</p>
 *
 * <pre>
 * new ApiExternalCallPolicy(
 *     new SlidingWindowConfig(20, 5, 2000, 60000),
 *     new RateThreshold(0.30, 0.30),   // SLOW 전환 임계(지연율, 실패율)
 *     new RateThreshold(0.50, 0.50),   // BLOCK 전환 임계(지연율, 실패율)
 *     new ThrottleAction(30, 30000));  // SLOW 허용율(%), 차단시간(ms)
 * </pre>
 */
public final class ApiExternalCallPolicy {

    // ----- 아래는 그룹 객체에서 펼쳐 보관하는 플랫 필드(사용처 호환을 위해 그대로 유지) -----

    // 슬라이딩 윈도우 크기(최근 몇 건을 볼지).
    public final int windowSize;
    // 판단을 시작하기 위한 최소 호출수(이보다 적으면 표본 부족으로 판단 보류).
    public final int minimumCallCount;
    // 이 시간(ms) 이상 걸리면 "느림(slow)"으로 본다.
    public final long slowThresholdMillis;
    // 기록 1건의 최대 수명(ms). 이보다 오래된 기록은 판정에서 제외. 0 이하 = 제한 없음.
    public final long entryMaxAgeMillis;
    // 지연율이 이 값 이상이면 SLOW 로 (0.0~1.0).
    public final double slowRateToSlowThreshold;
    // 실패율이 이 값 이상이면 SLOW 로 (0.0~1.0).
    public final double failureRateToSlowThreshold;
    // 지연율이 이 값 이상이면 BLOCKED 로 (0.0~1.0).
    public final double slowRateToBlockThreshold;
    // 실패율이 이 값 이상이면 BLOCKED 로 (0.0~1.0).
    public final double failureRateToBlockThreshold;
    // SLOW 상태에서 허용할 비율(%).
    public final int slowAllowRatePercent;
    // BLOCKED 유지 시간(ms). 이 시간이 지나면 완화 대상이 된다.
    public final long blockDurationMillis;

    /**
     * 의미 단위 3종(윈도우/임계/동작)을 묶어 받는 생성자. (인자 4개 — ≤5 제약 충족)
     *
     * @param window       윈도우/판정 기준(windowSize, minimumCallCount, slowThresholdMillis)
     * @param slowTrigger  SLOW 전환 임계(지연율, 실패율)
     * @param blockTrigger BLOCK 전환 임계(지연율, 실패율)
     * @param action       제한 동작(SLOW 허용율, 차단시간)
     */
    public ApiExternalCallPolicy(SlidingWindowConfig window,
                                 RateThreshold slowTrigger,
                                 RateThreshold blockTrigger,
                                 ThrottleAction action) {
        // 윈도우 설정을 플랫 필드로 펼친다.
        this.windowSize = window.windowSize;
        this.minimumCallCount = window.minimumCallCount;
        this.slowThresholdMillis = window.slowThresholdMillis;
        this.entryMaxAgeMillis = window.entryMaxAgeMillis;
        // SLOW 전환 임계.
        this.slowRateToSlowThreshold = slowTrigger.slowRate;
        this.failureRateToSlowThreshold = slowTrigger.failureRate;
        // BLOCK 전환 임계.
        this.slowRateToBlockThreshold = blockTrigger.slowRate;
        this.failureRateToBlockThreshold = blockTrigger.failureRate;
        // 제한 동작.
        this.slowAllowRatePercent = action.slowAllowRatePercent;
        this.blockDurationMillis = action.blockDurationMillis;
    }

    /** 요구사항에 정의된 초기 정책값. */
    public static ApiExternalCallPolicy defaults() {
        return new ApiExternalCallPolicy(
                new SlidingWindowConfig(
                        20,      // windowSize: 최근 20건
                        5,       // minimumCallCount: 5건 모이기 전엔 판단 보류
                        2000L,   // slowThresholdMillis: 2초 이상이면 느림
                        60000L), // entryMaxAgeMillis: 60초 지난 기록은 판정에서 제외(영세 기관 박제 방지)
                new RateThreshold(
                        0.30,    // slowRateToSlowThreshold: 지연율 30%면 SLOW
                        0.30),   // failureRateToSlowThreshold: 실패율 30%면 SLOW
                new RateThreshold(
                        0.50,    // slowRateToBlockThreshold: 지연율 50%면 BLOCKED
                        0.50),   // failureRateToBlockThreshold: 실패율 50%면 BLOCKED
                new ThrottleAction(
                        30,      // slowAllowRatePercent: SLOW 일 때 30%만 통과
                        30000L)  // blockDurationMillis: 30초간 차단
        );
    }
}
