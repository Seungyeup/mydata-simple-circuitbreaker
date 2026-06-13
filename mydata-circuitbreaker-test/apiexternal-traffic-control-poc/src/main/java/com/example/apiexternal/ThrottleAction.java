package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 정책 값 객체(value object)
//   → 임계치를 넘었을 때 "어떻게 조일지"를 담은 불변 객체(허용율/차단시간).
// =============================================================================

/**
 * 제한 동작 설정(불변). SLOW 일 때 얼마나 통과시킬지, BLOCKED 를 얼마나 유지할지.
 */
public final class ThrottleAction {

    // SLOW 상태에서 허용할 비율(%). 0~100.
    public final int slowAllowRatePercent;
    // BLOCKED 유지 시간(ms). 이 시간이 지나면 완화 대상이 된다.
    public final long blockDurationMillis;

    /**
     * @param slowAllowRatePercent SLOW 일 때 허용율(%, 예: 30)
     * @param blockDurationMillis  차단 유지 시간(ms, 예: 30000)
     */
    public ThrottleAction(int slowAllowRatePercent, long blockDurationMillis) {
        this.slowAllowRatePercent = slowAllowRatePercent;
        this.blockDurationMillis = blockDurationMillis;
    }
}
