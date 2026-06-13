package com.example.apiexternal;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 기본 리스너 구현
//   → 레벨 전이: 한 줄 로그(전이는 드물어서 동기 출력도 부담 없음).
//   → 호출 거부: 매 건 로그는 고TPS 에서 스팸이므로 "기관별 카운터"만 증가시킨다.
//     카운터는 모니터링/테스트에서 getRejectedCount 로 읽는다.
//   → 실제 운영에서는 System.out 대신 BXM 로깅/메트릭 체계로 교체한다.
// =============================================================================

/**
 * 기본 이벤트 리스너: 레벨 전이는 로그, 거부는 기관별 카운터.
 *
 * <p>thread-safety: 카운터는 ConcurrentHashMap + AtomicLong 조합
 * (FakeExternalAgencyClient 의 호출 카운터와 같은 패턴). 레벨 전이 로그는
 * state lock 안에서 호출되지만, 전이는 드문 이벤트라 println 수준은 허용 범위다.</p>
 */
public class LoggingApiExternalEventListener implements ApiExternalEventListener {

    // 기관코드 → 거부 누적 횟수. 거부는 고빈도일 수 있어 로그 대신 카운터로만 집계.
    private final ConcurrentHashMap<String, AtomicLong> rejectedCounts =
            new ConcurrentHashMap<String, AtomicLong>();

    @Override
    public void onLevelChanged(String orgCode, ApiExternalLevel from, ApiExternalLevel to,
                               MetricsSnapshot snapshot) {
        // 레벨 전이는 운영자가 반드시 봐야 하는 이벤트 → 근거 스냅샷과 함께 한 줄 로그.
        //  (BLOCKED 전환은 "외부기관 장애 감지"이므로 운영에서는 알람으로도 연결할 것.)
        System.out.println("[ApiExternal] level changed: agency=" + orgCode
                + " " + from + " -> " + to
                + " basis=" + snapshot);
    }

    @Override
    public void onCallRejected(String orgCode, ApiExternalLevel level, boolean enforced) {
        // 거부는 카운터만 증가(매 건 로그 금지 — 고TPS 에서 로그 스팸 방지).
        counterOf(orgCode).incrementAndGet();
    }

    /** 해당 기관의 거부 누적 횟수(관측 모드의 "거부했을" 횟수 포함). 모니터링/테스트용. */
    public long getRejectedCount(String orgCode) {
        AtomicLong c = rejectedCounts.get(orgCode);
        return c == null ? 0L : c.get();
    }

    /** 기관별 카운터를 얻는다. 없으면 만들되 동시 생성 경합은 putIfAbsent 로 1개만 채택. */
    private AtomicLong counterOf(String orgCode) {
        AtomicLong counter = rejectedCounts.get(orgCode);
        if (counter == null) {
            counter = new AtomicLong(0L);
            AtomicLong existing = rejectedCounts.putIfAbsent(orgCode, counter);
            if (existing != null) {
                counter = existing;
            }
        }
        return counter;
    }
}
