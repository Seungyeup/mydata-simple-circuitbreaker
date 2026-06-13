package com.example.apiexternal;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

// =============================================================================
// [테스트 코드 / TEST]  ← 운영 코드의 동작을 검증한다(운영에 포함되지 않음).
//   → 기록 수명(entryMaxAgeMillis) 동작 검증. JUnit 4, Java 1.8.
//   → 호출이 뜸한 "영세 기관" 시나리오: count 윈도우에 박제된 과거 기록이
//     판정을 오염시키지 않는지, 기존 동작(수명 미설정)이 보존되는지 확인한다.
//   → 결정적(deterministic) 검증을 위해 Guard 를 거치지 않고
//     controller.recordSuccess/recordFailure 를 직접 호출한다.
// =============================================================================

/**
 * 기록 수명(entryMaxAgeMillis) 테스트.
 */
public class ApiExternalEntryMaxAgeTest {

    /**
     * 테스트용 정책: 기록 수명만 바꿔가며 검증한다.
     *
     * @param entryMaxAgeMillis 기록 최대 수명(ms). 0 = 제한 없음.
     * @param blockDurationMillis 차단 유지 시간(ms).
     */
    private static ApiExternalCallPolicy policyWithMaxAge(long entryMaxAgeMillis,
                                                          long blockDurationMillis) {
        return new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L, entryMaxAgeMillis),
                new RateThreshold(0.30, 0.30),        // SLOW 전환 임계
                new RateThreshold(0.50, 0.50),        // BLOCK 전환 임계
                new ThrottleAction(30, blockDurationMillis)
        );
    }

    // ── 테스트 A1: 수명 지난 실패 기록은 새 판정의 표본에서 제외된다 ──────────────
    @Test
    public void testA1_staleRecordsAreExcludedFromJudgment() throws Exception {
        // 준비: 수명 150ms. (차단은 길게 잡아 테스트 중 안 풀리게)
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(policyWithMaxAge(150L, 30000L));

        // 실패 4건 기록 → 아직 minimumCallCount(5) 미달이라 NORMAL 유지.
        for (int i = 0; i < 4; i++) {
            controller.recordFailure("TINY", 0L);
        }
        assertEquals(ApiExternalLevel.NORMAL, controller.getLevel("TINY"));

        // 기록 수명(150ms)이 지나도록 대기.
        Thread.sleep(250L);

        // 실행: 실패 1건 추가. 수명 없는 기존 동작이라면 "실패 5건 = 실패율 100%" 로
        //  즉시 BLOCKED 가 됐을 상황. 수명 필터가 있으면 유효 표본은 방금 1건뿐이라
        //  minimumCallCount 미달 → 판단 보류(NORMAL).
        controller.recordFailure("TINY", 0L);

        // 검증: 박제된 과거 실패가 표본으로 합산되지 않아 NORMAL 이어야 한다.
        assertEquals("수명 지난 기록은 판정 표본에서 제외되어야 한다",
                ApiExternalLevel.NORMAL, controller.getLevel("TINY"));
        // 스냅샷도 같은 기준(수명 필터)으로 집계되므로 유효 1건만 보여야 한다.
        assertEquals(1, controller.getSnapshot("TINY").getTotalCount());
    }

    // ── 테스트 A2: 수명 미설정(기존 생성자)이면 기존 동작 그대로 ──────────────────
    @Test
    public void testA2_noMaxAgeKeepsLegacyBehavior() throws Exception {
        // 준비: 3-인자 생성자 = 수명 제한 없음(기존 동작).
        ApiExternalCallPolicy legacy = new ApiExternalCallPolicy(
                new SlidingWindowConfig(20, 5, 30L),  // entryMaxAgeMillis 없음 → 0(비활성)
                new RateThreshold(0.30, 0.30),
                new RateThreshold(0.50, 0.50),
                new ThrottleAction(30, 30000L));
        ApiExternalTrafficController controller = new ApiExternalTrafficController(legacy);

        // 실패 4건 → 시간 경과 → 실패 1건. (A1 과 같은 시나리오)
        for (int i = 0; i < 4; i++) {
            controller.recordFailure("TINY", 0L);
        }
        Thread.sleep(250L);
        controller.recordFailure("TINY", 0L);

        // 검증: 수명이 없으면 5건 전부 표본 → 실패율 100% ≥ 50% → BLOCKED (기존 동작 보존).
        assertEquals("수명 미설정이면 기존 count 기반 동작이 유지되어야 한다",
                ApiExternalLevel.BLOCKED, controller.getLevel("TINY"));
    }

    // ── 테스트 B1: 박제된 SLOW 는 다음 allowCall 에서 NORMAL 로 자동 해제된다 ─────
    @Test
    public void testB1_staleSlowDecaysToNormalOnAllowCall() throws Exception {
        // 준비: 수명 150ms.
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(policyWithMaxAge(150L, 30000L));

        // 실패 2건 + 성공 3건 = 실패율 40% → SLOW (차단 임계 50% 미만).
        controller.recordFailure("TINY", 0L);
        controller.recordFailure("TINY", 0L);
        for (int i = 0; i < 3; i++) {
            controller.recordSuccess("TINY", 0L);
        }
        assertEquals(ApiExternalLevel.SLOW, controller.getLevel("TINY"));

        // 이후 호출이 끊긴 채 수명이 지나간다(영세 기관의 전형적 패턴).
        Thread.sleep(250L);

        // 실행: 다음 호출 시도. 가장 최근 기록조차 수명을 넘겼으므로
        //  "근거 전부 만료" → NORMAL 로 자동 복귀하고 호출도 허용되어야 한다.
        boolean allowed = controller.allowCall("TINY");

        // 검증: SLOW 가 박제되지 않고 NORMAL 로 풀린다.
        assertEquals("근거가 전부 만료된 SLOW 는 NORMAL 로 자동 해제되어야 한다",
                ApiExternalLevel.NORMAL, controller.getLevel("TINY"));
        assertTrue("NORMAL 복귀 후 호출은 허용되어야 한다", allowed);
    }

    // ── 테스트 B2: 기록이 신선한 SLOW 는 allowCall 로 해제되지 않는다 ─────────────
    @Test
    public void testB2_freshSlowIsNotDecayed() throws Exception {
        // 준비: 수명 60초(충분히 길게) — 방금 쌓인 기록은 전부 신선하다.
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(policyWithMaxAge(60000L, 30000L));

        // 실패 2건 + 성공 3건 = 실패율 40% → SLOW.
        controller.recordFailure("BUSY", 0L);
        controller.recordFailure("BUSY", 0L);
        for (int i = 0; i < 3; i++) {
            controller.recordSuccess("BUSY", 0L);
        }
        assertEquals(ApiExternalLevel.SLOW, controller.getLevel("BUSY"));

        // 실행: 곧바로 allowCall 을 여러 번 해도 (기록이 신선하므로) SLOW 가 유지되어야 한다.
        for (int i = 0; i < 20; i++) {
            controller.allowCall("BUSY");
        }

        // 검증: 자동 해제 로직이 신선한 기록까지 지우면 안 된다.
        assertEquals("신선한 기록 기반의 SLOW 는 유지되어야 한다",
                ApiExternalLevel.SLOW, controller.getLevel("BUSY"));
    }

    // ── 테스트 B3: BLOCKED 만료 후의 점진 회복(SLOW probation)은 수명과 무관하게 보존 ──
    @Test
    public void testB3_probationAfterBlockExpiryIsPreserved() throws Exception {
        // 준비: 차단 200ms, 수명 150ms — 차단이 풀릴 때쯤이면 차단 전 기록은 전부 수명 초과.
        ApiExternalTrafficController controller =
                new ApiExternalTrafficController(policyWithMaxAge(150L, 200L));

        // 실패 5건 → 실패율 100% → BLOCKED.
        for (int i = 0; i < 5; i++) {
            controller.recordFailure("TINY", 0L);
        }
        assertEquals(ApiExternalLevel.BLOCKED, controller.getLevel("TINY"));

        // 차단 시간 + 수명이 모두 지나도록 대기.
        Thread.sleep(350L);

        // 실행: 차단 만료 후 첫 allowCall → SLOW 로 완화(점진 회복 시작).
        controller.allowCall("TINY");
        assertEquals("차단 만료 후에는 SLOW 로 완화되어야 한다",
                ApiExternalLevel.SLOW, controller.getLevel("TINY"));

        // 실행: 완화 직후 윈도우는 reset 으로 비어 있다(기록 0건).
        //  "박제 자동 해제"는 기록이 있을 때만 동작하므로, 이 SLOW 를 NORMAL 로
        //  건너뛰게 만들면 안 된다(점진 회복 단계 보존).
        for (int i = 0; i < 20; i++) {
            controller.allowCall("TINY");
        }

        // 검증: 새 기록이 쌓이기 전까지 SLOW(probation) 가 유지된다.
        assertEquals("점진 회복 단계(SLOW)가 수명 로직 때문에 건너뛰어지면 안 된다",
                ApiExternalLevel.SLOW, controller.getLevel("TINY"));
    }
}
