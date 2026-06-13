package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → 슬라이딩 윈도우를 "한 시점에 한 번에" 계산한 결과를 담는 불변(immutable) 값 객체.
//   → 왜 불변이고 왜 한 번에 묶어서 주는지가 thread-safety 의 핵심 포인트 중 하나.
// =============================================================================

/**
 * 슬라이딩 윈도우의 한 시점 스냅샷(불변 객체).
 *
 * <p><b>thread-safety 포인트:</b>
 * 만약 totalCount / failureRate / slowRate 를 각각 따로 getter 로 노출하면,
 * 호출부가 "total 읽고 → failureRate 읽고 → slowRate 읽는" 사이에
 * 다른 thread 가 윈도우를 바꿔버려 <b>서로 모순된 값</b>을 읽을 수 있다.
 * (예: total 은 10인데 그 사이 갱신돼서 failureCount 는 11이 되는 식)
 * 그래서 {@link SlidingWindowMetrics#snapshot()} 가 lock 안에서 세 값을 "한 번에" 계산해
 * 이 불변 객체 하나로 묶어서 반환한다. 일단 만들어지면 값이 바뀌지 않으므로 안전하다.</p>
 */
public final class MetricsSnapshot {

    // 윈도우에 들어있는 총 건수(최대 windowSize). final 이라 생성 후 불변.
    private final int totalCount;
    // 그중 실패한 건수.
    private final int failureCount;
    // 그중 느렸던(slow) 건수.
    private final int slowCount;
    // 실패율 = failureCount / totalCount (0.0 ~ 1.0). 생성자에서 미리 계산해 둔다.
    private final double failureRate;
    // 지연율 = slowCount / totalCount (0.0 ~ 1.0). 생성자에서 미리 계산해 둔다.
    private final double slowRate;

    /**
     * 세 카운트를 받아 비율까지 즉시 계산해 굳혀 둔다(생성 후 변경 불가).
     */
    public MetricsSnapshot(int totalCount, int failureCount, int slowCount) {
        // 전달받은 총 건수를 그대로 보관.
        this.totalCount = totalCount;
        // 전달받은 실패 건수를 그대로 보관.
        this.failureCount = failureCount;
        // 전달받은 지연 건수를 그대로 보관.
        this.slowCount = slowCount;
        // 0으로 나누기(ArithmeticException) 방지: 건수가 0이면 비율도 0으로 둔다.
        this.failureRate = totalCount == 0 ? 0.0 : (double) failureCount / (double) totalCount;
        // 마찬가지로 0건이면 0, 아니면 slow 비율 계산.
        this.slowRate = totalCount == 0 ? 0.0 : (double) slowCount / (double) totalCount;
    }

    /** 윈도우에 들어있는 총 건수. */
    public int getTotalCount() {
        return totalCount;
    }

    /** 실패 건수. */
    public int getFailureCount() {
        return failureCount;
    }

    /** 지연(slow) 건수. */
    public int getSlowCount() {
        return slowCount;
    }

    /** 실패율 (0.0 ~ 1.0). */
    public double getFailureRate() {
        return failureRate;
    }

    /** 지연율 (0.0 ~ 1.0). */
    public double getSlowRate() {
        return slowRate;
    }

    /** 로그 출력용 문자열. (비율은 소수점 2자리로 보기 좋게) */
    @Override
    public String toString() {
        return "MetricsSnapshot{total=" + totalCount
                + ", fail=" + failureCount
                + ", slow=" + slowCount
                + ", failureRate=" + String.format("%.2f", failureRate)
                + ", slowRate=" + String.format("%.2f", slowRate)
                + '}';
    }
}
