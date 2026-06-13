package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 정책 값 객체(value object)
//   → ApiExternalCallPolicy 의 "윈도우/판정 기준" 묶음. 생성자 파라미터 수(≤5) 제약을
//     지키기 위해 의미 단위로 분리한 불변 객체. (중첩 클래스 금지 → top-level)
// =============================================================================

/**
 * 슬라이딩 윈도우 관련 설정(불변).
 */
public final class SlidingWindowConfig {

    // 슬라이딩 윈도우 크기(최근 몇 건을 볼지).
    public final int windowSize;
    // 판단을 시작하기 위한 최소 호출수(이보다 적으면 표본 부족으로 판단 보류).
    public final int minimumCallCount;
    // 이 시간(ms) 이상 걸리면 "느림(slow)"으로 본다.
    public final long slowThresholdMillis;
    // 기록 1건의 최대 수명(ms). 이보다 오래된 기록은 판정에서 제외한다(없는 셈 친다).
    //  0 이하 = 수명 제한 없음(순수 count 기반 = 기존 동작).
    //  ★ 영세 기관 대응의 핵심: 호출이 뜸한 기관은 count 윈도우가 "수십 분 전" 기록까지
    //    들고 있게 되는데, 수명을 두면 오래된 장애 기록이 박제되어 과잉 차단되는 것을 막는다.
    public final long entryMaxAgeMillis;

    /**
     * 기록 수명 제한 없는 생성자(기존 동작 그대로). 4-인자 생성자로 위임한다.
     *
     * @param windowSize          윈도우 크기(예: 20)
     * @param minimumCallCount    최소 호출수(예: 5)
     * @param slowThresholdMillis slow 판정 기준 시간(ms, 예: 2000)
     */
    public SlidingWindowConfig(int windowSize, int minimumCallCount, long slowThresholdMillis) {
        // 수명 0 = 제한 없음(순수 count 기반).
        this(windowSize, minimumCallCount, slowThresholdMillis, 0L);
    }

    /**
     * @param windowSize          윈도우 크기(예: 200)
     * @param minimumCallCount    최소 호출수(예: 50)
     * @param slowThresholdMillis slow 판정 기준 시간(ms, 예: 2000)
     * @param entryMaxAgeMillis   기록 최대 수명(ms, 예: 60000). 0 이하 = 제한 없음.
     */
    public SlidingWindowConfig(int windowSize, int minimumCallCount, long slowThresholdMillis,
                               long entryMaxAgeMillis) {
        this.windowSize = windowSize;
        this.minimumCallCount = minimumCallCount;
        this.slowThresholdMillis = slowThresholdMillis;
        this.entryMaxAgeMillis = entryMaxAgeMillis;
    }
}
