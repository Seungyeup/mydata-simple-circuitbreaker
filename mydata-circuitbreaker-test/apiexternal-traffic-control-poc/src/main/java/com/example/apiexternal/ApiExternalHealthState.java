package com.example.apiexternal;

import java.util.concurrent.ThreadLocalRandom;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] ★ 동기화(thread-safety)의 심장부 ★
//   → 기관 1개의 상태(레벨/허용율/차단만료시각/윈도우)를 모두 담고,
//     "이 객체 단위 synchronized" 로 상태 판단/변경을 원자적으로 처리한다.
//   → 기관마다 이 객체가 1개씩 생기므로, lock 경합도 "같은 기관끼리"만 생긴다.
// =============================================================================

/**
 * 기관 하나의 상태를 담당하는 객체.
 *
 * <p><b>thread-safety 핵심 설계 4가지:</b></p>
 * <ol>
 *   <li>상태 판단/변경/윈도우 접근은 전부 <b>이 객체 단위</b>의 {@code synchronized} 안에서만 한다.</li>
 *   <li>lock 단위가 "기관 1개당 객체 1개"이므로 <b>같은 기관코드</b>끼리만 lock 경합이 생긴다.
 *       서로 다른 기관 = 서로 다른 객체 = 서로 다른 monitor → 경합 없음.</li>
 *   <li>전역 lock 은 어디에도 없다.</li>
 *   <li>가장 중요: 외부기관 실제 호출(HTTP)은 절대 이 객체 lock 안에서 하지 않는다.
 *       그래서 이 클래스의 메서드들은 sleep/IO 없이 전부 "짧게" 끝난다.</li>
 * </ol>
 */
final class ApiExternalHealthState {

    // 이 상태 객체가 담당하는 기관코드(로그/식별용).
    private final String orgCode;
    // 임계치/윈도우크기/차단시간 등 판단 기준값 묶음. 생성 시 주입받아 고정.
    private final ApiExternalCallPolicy policy;
    // 최근 N건의 성공/지연 기록. 반드시 이 객체 lock 안에서만 접근한다.
    private final SlidingWindowMetrics metrics;
    // 레벨 전이를 외부(로그/알람/메트릭)로 알리는 리스너.
    //  ★ 이 객체 lock 안에서 호출되므로 구현은 반드시 짧게 끝나야 한다(IO 금지).
    private final ApiExternalEventListener listener;

    // ↓↓↓ 아래 3개 가변 상태는 "전부 synchronized 메서드 안에서만" 읽고 쓴다. ↓↓↓

    // 현재 레벨. 시작은 정상(NORMAL).
    private ApiExternalLevel level = ApiExternalLevel.NORMAL;
    // 현재 허용율(%). NORMAL=100, SLOW=정책값(예 30), BLOCKED=0.
    private int allowRatePercent = 100;
    // BLOCKED 가 풀리는 시각(epoch millis). 이 시각 전까지는 차단 유지.
    private long blockedUntilMillis = 0L;

    /**
     * @param orgCode  담당 기관코드
     * @param policy   판단 기준 정책값
     * @param listener 레벨 전이 통지 리스너(짧게 끝나는 구현이어야 함)
     */
    ApiExternalHealthState(String orgCode, ApiExternalCallPolicy policy,
                           ApiExternalEventListener listener) {
        // 담당 기관코드 저장.
        this.orgCode = orgCode;
        // 정책값 저장.
        this.policy = policy;
        // 정책의 windowSize 크기로 슬라이딩 윈도우 생성.
        this.metrics = new SlidingWindowMetrics(policy.windowSize);
        // 전이 통지 리스너 저장.
        this.listener = listener;
    }

    /**
     * 호출을 허용할지 판단한다. 외부 IO 가 없어 "짧게" 끝난다.
     * synchronized: 이 기관 객체의 lock 을 잡고 들어온다(다른 기관과는 무관).
     *
     * <ul>
     *   <li>NORMAL  : 항상 true</li>
     *   <li>SLOW    : allowRatePercent 확률로만 true</li>
     *   <li>BLOCKED : false. 단 blockedUntilMillis 가 지났으면 먼저 SLOW 로 완화 후 일부 허용</li>
     * </ul>
     */
    synchronized boolean allowCall() {
        // 현재 시각을 한 번만 읽어 둔다(아래에서 차단 만료 비교에 사용).
        long now = System.currentTimeMillis();

        // [BLOCKED 처리] 차단 중이라면:
        if (level == ApiExternalLevel.BLOCKED) {
            // 차단 시간이 다 지났는지 확인.
            if (now >= blockedUntilMillis) {
                // 만료됨 → NORMAL 로 "바로" 풀지 않고 SLOW 로 한 단계만 완화한다.
                //  (이유: 막 회복 중인 기관에 100% 트래픽을 다시 쏟으면 즉시 또 무너진다.)
                //  전이 통지는 reset 전에 해서 "그 시점 윈도우"를 근거로 남긴다.
                changeLevel(ApiExternalLevel.SLOW, policy.slowAllowRatePercent,
                        metrics.snapshot(now, policy.entryMaxAgeMillis));
                // 차단 이전의 나쁜 기록(전부 실패/지연)이 남아 있으면 다음 record 때 즉시 재차단되므로,
                //  윈도우를 깨끗이 비워 "새 출발" 시킨다.
                metrics.reset();
            } else {
                // 아직 차단 시간 중 → 호출 거부.
                return false;
            }
        }

        // [SLOW 방치 해제] SLOW 인데 윈도우의 "가장 최근 기록"조차 수명(maxAge)을 넘겼다면,
        //  과거 기록만으로 SLOW 가 박제된 상태다(호출이 뜸한 영세 기관에서 발생).
        //  근거가 전부 만료됐으므로 NORMAL 로 되돌리고 윈도우를 비워 새 출발 시킨다.
        //  주의: BLOCKED 만료 직후의 SLOW(위에서 reset 직후)는 기록이 0건이라 latest == -1 →
        //  이 분기를 타지 않으므로, "점진 회복(probation)" 동작은 그대로 보존된다.
        if (level == ApiExternalLevel.SLOW && policy.entryMaxAgeMillis > 0L) {
            long latest = metrics.latestRecordTimeMillis();
            if (latest >= 0L && now - latest > policy.entryMaxAgeMillis) {
                // 전이 통지(근거: 전부 만료된 윈도우 = 유효 0건) 후 윈도우를 비운다.
                changeLevel(ApiExternalLevel.NORMAL, 100,
                        metrics.snapshot(now, policy.entryMaxAgeMillis));
                metrics.reset();
            }
        }

        // [NORMAL 처리] 정상이면 무조건 허용.
        if (level == ApiExternalLevel.NORMAL) {
            return true;
        }

        // [SLOW 처리] 여기까지 왔으면 SLOW 상태다.
        //  0~99 난수가 allowRatePercent 보다 작으면 허용 → 확률적으로 allowRatePercent% 만 통과.
        //  ThreadLocalRandom: thread 마다 독립 난수라 동시성 환경에서도 경합/동기화 비용이 없다.
        return ThreadLocalRandom.current().nextInt(100) < allowRatePercent;
    }

    /**
     * 호출 성공을 기록하고 상태를 재평가한다. 짧게 끝난다.
     * @param elapsedMillis 이번 호출에 걸린 시간(ms)
     */
    synchronized void recordSuccess(long elapsedMillis) {
        // 현재 시각을 한 번만 읽어 기록과 재평가에 같은 값을 쓴다.
        long now = System.currentTimeMillis();
        // 걸린 시간이 slow 임계치 이상이면 "성공했지만 느림"으로 표시.
        boolean slow = elapsedMillis >= policy.slowThresholdMillis;
        // 윈도우에 (성공=true, slow여부, 기록시각) 기록.
        metrics.record(true, slow, now);
        // 기록이 바뀌었으니 레벨을 다시 계산.
        evaluate(now);
    }

    /**
     * 호출 실패를 기록하고 상태를 재평가한다. 짧게 끝난다.
     * @param elapsedMillis 실패까지 걸린 시간(ms)
     */
    synchronized void recordFailure(long elapsedMillis) {
        // 현재 시각을 한 번만 읽어 기록과 재평가에 같은 값을 쓴다.
        long now = System.currentTimeMillis();
        // 실패 호출도 느렸는지 함께 표시(타임아웃성 실패 구분에 유용).
        boolean slow = elapsedMillis >= policy.slowThresholdMillis;
        // 윈도우에 (성공=false, slow여부, 기록시각) 기록.
        metrics.record(false, slow, now);
        // 레벨 재계산.
        evaluate(now);
    }

    /**
     * 슬라이딩 윈도우 스냅샷을 보고 레벨(NORMAL/SLOW/BLOCKED)을 다시 정한다.
     * (private: 반드시 위 synchronized 메서드들 안에서만 호출되므로 이미 lock 안이다.)
     *
     * @param now 현재 시각(ms)
     */
    private void evaluate(long now) {
        // 차단 시간 중이면 레벨을 건드리지 않고 그대로 BLOCKED 유지.
        //  (BLOCKED → SLOW 완화는 시간 기준이며 allowCall 이 담당한다.)
        if (level == ApiExternalLevel.BLOCKED && now < blockedUntilMillis) {
            return;
        }

        // 현재 윈도우를 한 번에 계산한 스냅샷을 얻는다(일관된 값).
        //  수명(maxAge)을 넘긴 기록은 여기서 집계 제외된다 → 영세 기관은 오래된 기록이
        //  빠지면서 유효 표본이 minimumCallCount 미달로 떨어져 자연스럽게 판단 보류가 된다.
        MetricsSnapshot snap = metrics.snapshot(now, policy.entryMaxAgeMillis);

        // [표본 부족 가드] 최소 호출수보다 적으면 성급히 판단하지 않는다.
        if (snap.getTotalCount() < policy.minimumCallCount) {
            // 단, 차단 중이 아니라면 정상으로 둔다(데이터 부족 = 일단 정상 취급).
            if (level != ApiExternalLevel.BLOCKED) {
                changeLevel(ApiExternalLevel.NORMAL, 100, snap);
            }
            return;
        }

        // 판단에 쓸 두 비율을 꺼낸다.
        double slowRate = snap.getSlowRate();       // 지연율
        double failureRate = snap.getFailureRate(); // 실패율

        // [차단 판정] 지연율 또는 실패율이 BLOCK 임계치(예 50%) 이상이면 차단.
        if (slowRate >= policy.slowRateToBlockThreshold
                || failureRate >= policy.failureRateToBlockThreshold) {
            // 지금부터 blockDuration 동안 차단되도록 만료 시각을 먼저 정한다
            //  (changeLevel 의 전이 통지 시점에 차단 만료 시각까지 일관되게 보이도록 순서 고정).
            blockedUntilMillis = now + policy.blockDurationMillis;
            // 레벨을 BLOCKED 로, 허용율 0% (전면 차단).
            changeLevel(ApiExternalLevel.BLOCKED, 0, snap);

        // [부분허용 판정] 차단까진 아니지만 SLOW 임계치(예 30%) 이상이면 일부만 허용.
        } else if (slowRate >= policy.slowRateToSlowThreshold
                || failureRate >= policy.failureRateToSlowThreshold) {
            // 레벨을 SLOW 로, 허용율을 SLOW 정책값(예 30%)으로.
            changeLevel(ApiExternalLevel.SLOW, policy.slowAllowRatePercent, snap);

        // [정상 판정] 두 비율 모두 낮으면 정상.
        } else {
            // 레벨을 NORMAL 로, 100% 허용.
            changeLevel(ApiExternalLevel.NORMAL, 100, snap);
        }
    }

    /**
     * 레벨/허용율을 변경하고, "실제로 레벨이 바뀐 경우에만" 리스너에 전이를 알린다.
     * (private: 반드시 synchronized 메서드들 안에서만 호출되므로 이미 lock 안이다.
     *  따라서 리스너 구현은 짧게 끝나야 한다 — {@link ApiExternalEventListener} 주석 참고.)
     *
     * <p><b>★ 순서/격리가 중요:</b> 상태를 먼저 바꾸고, 통지는 try/catch 로 격리한다.
     * 리스너는 운영에서 교체되는 "외부 주입 코드"라 버그로 예외를 던질 수 있는데,
     * 보호 없이 호출하면 (1) 레벨이 통지만 되고 실제로는 안 바뀌는 부분 전이,
     * (2) 호출 경로 전체가 리스너 예외로 깨지는 사고가 난다.
     * 로깅/알람이 실패해도 호출 제어는 절대 깨지면 안 된다.</p>
     *
     * @param newLevel     새 레벨
     * @param newAllowRate 새 허용율(%)
     * @param snap         전이 판단 근거가 된 윈도우 스냅샷(이벤트에 실어 보냄)
     */
    private void changeLevel(ApiExternalLevel newLevel, int newAllowRate, MetricsSnapshot snap) {
        // 이전 레벨을 보관해 두고(통지용), 상태부터 원자적으로 바꾼다.
        ApiExternalLevel oldLevel = level;
        level = newLevel;
        allowRatePercent = newAllowRate;
        // 같은 레벨로의 재설정은 이벤트가 아니다(허용율만 조용히 갱신).
        if (oldLevel != newLevel) {
            try {
                listener.onLevelChanged(orgCode, oldLevel, newLevel, snap);
            } catch (RuntimeException listenerBug) {
                // 리스너 버그가 호출 제어를 깨면 안 된다 → 격리하고 stderr 로만 알린다.
                //  (Error 는 JVM 수준 문제이므로 삼키지 않고 그대로 전파되게 둔다.)
                System.err.println("[ApiExternal] event listener threw on level change (ignored): "
                        + listenerBug);
            }
        }
    }

    // ----- 조회용 메서드 (전부 lock 안에서 읽어 "그 순간 일관된 값"을 반환) -----

    /** 현재 레벨. */
    synchronized ApiExternalLevel getLevel() {
        return level;
    }

    /** 현재 허용율(%). */
    synchronized int getAllowRatePercent() {
        return allowRatePercent;
    }

    /** 차단 만료 시각(ms). */
    synchronized long getBlockedUntilMillis() {
        return blockedUntilMillis;
    }

    /** 현재 윈도우 스냅샷(불변). 판정과 같은 기준(수명 필터 적용)으로 집계해 반환한다. */
    synchronized MetricsSnapshot getSnapshot() {
        return metrics.snapshot(System.currentTimeMillis(), policy.entryMaxAgeMillis);
    }

    /** 담당 기관코드. (불변 값이라 동기화 불필요) */
    String getOrgCode() {
        return orgCode;
    }
}
