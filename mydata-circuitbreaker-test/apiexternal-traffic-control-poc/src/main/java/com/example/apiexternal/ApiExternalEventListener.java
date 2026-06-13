package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → 호출 제어의 "운영 이벤트"(레벨 전이/호출 거부)를 외부로 알리는 리스너.
//   → 운영 반영 전 필수 항목: 레벨이 조용히 바뀌고 거부가 조용히 일어나면
//     "특정 기관 데이터만 안 들어와요" CS 가 먼저 도착하고 원인 추적이 늦어진다.
// =============================================================================

/**
 * 호출 제어 이벤트 리스너.
 *
 * <p><b>★ 구현 시 가장 중요한 제약:</b> {@link #onLevelChanged} 는
 * {@link ApiExternalHealthState} 의 lock 을 잡은 채로 호출된다.
 * 따라서 구현은 반드시 "짧게" 끝나야 한다 — 동기 IO/HTTP/DB 금지,
 * 비동기 로깅(큐 적재) 또는 카운터 증가 수준만 허용.
 * 여기서 느린 작업을 하면 그 기관의 모든 호출 판정이 막힌다.</p>
 *
 * <p>기본 구현은 {@link LoggingApiExternalEventListener}.
 * 실제 운영에서는 BXM 로깅/모니터링 체계에 맞춰 교체한다.
 * (BLOCKED 전환 이벤트는 "외부기관 장애 감지" 알람으로 연결할 것.)</p>
 */
public interface ApiExternalEventListener {

    /**
     * 기관 레벨이 바뀌는 순간 호출된다(같은 레벨 재설정 시에는 호출 안 됨).
     * lock 안에서 호출되므로 구현은 짧게 끝나야 한다.
     *
     * @param orgCode  기관코드
     * @param from     이전 레벨
     * @param to       새 레벨
     * @param snapshot 전이 판단 근거가 된 시점의 윈도우 스냅샷(불변)
     */
    void onLevelChanged(String orgCode, ApiExternalLevel from, ApiExternalLevel to,
                        MetricsSnapshot snapshot);

    /**
     * 가드가 호출을 거부했(거나 관측 모드에서 "거부했을") 때 호출된다.
     * lock 밖(가드)에서 호출되지만, 거부는 고빈도일 수 있으므로 역시 짧게 끝나야 한다
     * (카운터 증가 권장 — 매 건 동기 로그 금지).
     *
     * @param orgCode  기관코드
     * @param level    거부 당시 레벨
     * @param enforced true = 실제로 거부함(예외 발생), false = 관측 모드(기록만 하고 호출은 진행)
     */
    void onCallRejected(String orgCode, ApiExternalLevel level, boolean enforced);
}
