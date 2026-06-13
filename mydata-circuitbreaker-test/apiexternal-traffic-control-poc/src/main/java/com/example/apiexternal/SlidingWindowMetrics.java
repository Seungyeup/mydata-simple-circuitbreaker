package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → "최근 N건"만 기억하는 자료구조(ring buffer). 오래된 기록은 자동으로 덮어쓴다.
//   → 이 클래스 자체는 동기화하지 않는다. 항상 ApiExternalHealthState 의 lock 안에서만
//     호출된다는 "약속" 위에서 단순하게 만든다. (package-private 으로 외부 노출 차단)
// =============================================================================

/**
 * count-based sliding window(건수 기반 슬라이딩 윈도우).
 *
 * <p>"최근 몇 초" 같은 시간 기준이 아니라, "최근 N건" 이라는 건수 기준으로 기록을 유지한다.
 * 배열 2개(성공여부, slow여부)를 ring buffer(원형 버퍼)로 쓴다.
 * 가장 오래된 칸을 덮어쓰는 방식이라 항상 최근 N건만 남는다.</p>
 *
 * <p><b>thread-safety 포인트:</b> 이 클래스에는 synchronized 가 하나도 없다.
 * 반드시 {@link ApiExternalHealthState} 의 synchronized 메서드 안에서만 호출되기 때문에
 * 굳이 자체 동기화를 하지 않아 빠르고 단순하다.
 * 만약 누군가 이 객체를 lock 밖에서 공유하면 writeIndex/count 가 깨질 수 있으므로
 * 클래스를 public 이 아닌 package-private 으로 막아 외부 직접 사용을 차단한다.</p>
 */
final class SlidingWindowMetrics {

    // 윈도우 크기(=배열 길이). 최근 이 건수만큼만 기억한다. 생성 후 불변.
    private final int capacity;

    // 각 칸의 "성공 여부"를 저장하는 ring buffer. true = 성공.
    private final boolean[] success;
    // 각 칸의 "느림(slow) 여부"를 저장하는 ring buffer. true = slow.
    private final boolean[] slow;
    // 각 칸의 "기록 시각(epoch millis)"을 저장하는 ring buffer.
    //  snapshot 시 "너무 오래된 기록"을 판정에서 제외하는 데 쓴다(영세 기관 박제 방지).
    private final long[] recordedAt;

    // 다음에 기록할 칸의 위치(0 ~ capacity-1). capacity 에 도달하면 0으로 돌아간다.
    private int writeIndex;
    // 현재 유효하게 채워진 건수(0 ~ capacity). 가득 차면 capacity 에서 더 안 늘어난다.
    private int count;

    /**
     * @param capacity 윈도우 크기(예: 20). 1 이상이어야 한다.
     */
    SlidingWindowMetrics(int capacity) {
        // 방어 코드: 0 이하면 배열을 만들 수 없으므로 즉시 예외.
        if (capacity <= 0) {
            throw new IllegalArgumentException("windowSize must be > 0");
        }
        // 윈도우 크기 저장.
        this.capacity = capacity;
        // 성공여부 배열을 윈도우 크기만큼 생성(기본값 false).
        this.success = new boolean[capacity];
        // slow여부 배열을 윈도우 크기만큼 생성(기본값 false).
        this.slow = new boolean[capacity];
        // 기록시각 배열을 윈도우 크기만큼 생성(기본값 0).
        this.recordedAt = new long[capacity];
        // 첫 기록 위치는 0번 칸.
        this.writeIndex = 0;
        // 아직 아무것도 안 채워졌으므로 0건.
        this.count = 0;
    }

    /**
     * 호출 결과 한 건을 기록한다. 가장 오래된 건은 자동으로 덮어써진다.
     * (반드시 ApiExternalHealthState lock 안에서만 호출되어야 한다.)
     *
     * @param callSuccess 이번 호출이 성공했는지
     * @param callSlow    이번 호출이 느렸는지(slowThreshold 초과)
     * @param nowMillis   기록 시각(epoch millis). 수명(maxAge) 판정의 기준이 된다.
     */
    void record(boolean callSuccess, boolean callSlow, long nowMillis) {
        // 현재 쓸 칸에 성공여부 기록.
        success[writeIndex] = callSuccess;
        // 같은 칸에 slow여부 기록.
        slow[writeIndex] = callSlow;
        // 같은 칸에 기록 시각도 함께 남긴다.
        recordedAt[writeIndex] = nowMillis;
        // 다음 쓸 칸으로 한 칸 전진. 끝(capacity)에 닿으면 % 연산으로 0번 칸으로 되돌아간다(원형).
        writeIndex = (writeIndex + 1) % capacity;
        // 아직 윈도우가 다 안 찼으면 유효 건수를 1 늘린다. 가득 차면 더 늘리지 않는다(덮어쓰기 모드).
        if (count < capacity) {
            count++;
        }
    }

    /**
     * 현재 윈도우 전체를 훑어 총건수/실패수/지연수를 "한 번에" 계산해 불변 스냅샷으로 반환한다.
     * (반드시 ApiExternalHealthState lock 안에서만 호출되어야 한다.)
     *
     * <p>수명(maxAge)이 설정된 경우, {@code nowMillis - maxAgeMillis} 보다 오래된 기록은
     * "없는 셈" 치고 집계에서 제외한다. 호출이 뜸한 영세 기관에서 한참 전의 장애 기록이
     * 윈도우에 박제되어 과잉 차단되는 것을 막기 위함이다. 제외된 기록은 총건수에도 안 들어가므로,
     * 유효 표본이 minimumCallCount 미달이 되면 자연스럽게 "판단 보류(정상 취급)"로 떨어진다.</p>
     *
     * <p>왜 한 번에 계산하는지는 {@link MetricsSnapshot} 클래스 주석 참고.</p>
     *
     * @param nowMillis    현재 시각(epoch millis)
     * @param maxAgeMillis 기록 최대 수명(ms). 0 이하면 수명 제한 없음(전 건 집계 = 기존 동작).
     */
    MetricsSnapshot snapshot(long nowMillis, long maxAgeMillis) {
        // 유효(수명 이내) 건수 누적용.
        int validCount = 0;
        // 실패 건수 누적용.
        int failureCount = 0;
        // 지연 건수 누적용.
        int slowCount = 0;
        // 유효하게 채워진 칸(0 ~ count-1)만 순회한다.
        // (아직 윈도우가 안 찼을 땐 0번부터 순차적으로 채우므로 0~count-1 이 유효 구간이다.
        //  가득 찬 뒤엔 count == capacity 라서 전체 칸이 유효 구간이다.)
        for (int i = 0; i < count; i++) {
            // 수명 제한이 켜져 있고(maxAge > 0) 이 기록이 너무 오래됐으면 집계에서 제외.
            if (maxAgeMillis > 0L && nowMillis - recordedAt[i] > maxAgeMillis) {
                continue;
            }
            // 수명 이내의 기록만 유효 표본으로 센다.
            validCount++;
            // 성공이 아니면(=실패면) 실패 카운트 증가.
            if (!success[i]) {
                failureCount++;
            }
            // slow 였으면 지연 카운트 증가.
            if (slow[i]) {
                slowCount++;
            }
        }
        // 세 값을 묶어 불변 객체로 반환. 이후 값이 바뀌지 않으므로 호출부가 안심하고 쓸 수 있다.
        return new MetricsSnapshot(validCount, failureCount, slowCount);
    }

    /**
     * 가장 최근 기록의 시각(epoch millis)을 반환한다. 기록이 하나도 없으면 -1.
     * (반드시 lock 안에서만 호출)
     *
     * <p>SLOW 상태인 기관이 "윈도우의 모든 기록이 수명을 넘긴 채" 방치됐는지 판정하는 데 쓴다.
     * 가장 최근 기록조차 수명을 넘겼다면 나머지 기록은 전부 그보다 오래된 것이므로,
     * 이 값 하나만 보면 전체 박제 여부를 알 수 있다.</p>
     */
    long latestRecordTimeMillis() {
        // 기록이 없으면 -1 (판정 불가 표시).
        if (count == 0) {
            return -1L;
        }
        // 가장 최근 기록은 writeIndex 바로 앞 칸이다(원형이므로 capacity 를 더해 음수 방지).
        return recordedAt[(writeIndex - 1 + capacity) % capacity];
    }

    /**
     * 윈도우를 깨끗이 비운다. (반드시 lock 안에서만 호출)
     * BLOCKED → SLOW 로 완화할 때, 차단 이전의 나쁜 기록 때문에 즉시 재차단되는 것을 막으려고 쓴다.
     */
    void reset() {
        // 기록 위치를 0번으로 되돌린다.
        writeIndex = 0;
        // 유효 건수를 0으로 되돌린다.
        count = 0;
        // 남아있던 값들도 깔끔히 false/0 으로 초기화(필수는 아니지만 명확성을 위해).
        for (int i = 0; i < capacity; i++) {
            success[i] = false;
            slow[i] = false;
            recordedAt[i] = 0L;
        }
    }
}
