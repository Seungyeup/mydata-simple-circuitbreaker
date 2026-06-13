package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 정책 값 객체(value object)
//   → "지연율/실패율 한 쌍"을 묶은 불변 객체. SLOW 전환용/BLOCK 전환용으로 재사용한다.
//     (예: slowTrigger = RateThreshold(0.30, 0.30), blockTrigger = RateThreshold(0.50, 0.50))
// =============================================================================

/**
 * 전환 임계 비율 한 쌍(불변). 지연율과 실패율을 함께 담는다.
 *
 * <p>둘 중 하나라도 임계치 이상이면 해당 전환이 일어난다(OR 조건은 사용처에서 판단).</p>
 */
public final class RateThreshold {

    // 지연율 임계 (0.0 ~ 1.0).
    public final double slowRate;
    // 실패율 임계 (0.0 ~ 1.0).
    public final double failureRate;

    /**
     * @param slowRate    지연율 임계(0.0~1.0)
     * @param failureRate 실패율 임계(0.0~1.0)
     */
    public RateThreshold(double slowRate, double failureRate) {
        this.slowRate = slowRate;
        this.failureRate = failureRate;
    }
}
