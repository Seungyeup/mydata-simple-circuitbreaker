package com.example.apiexternal;

import java.time.Instant;
import java.util.Locale;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → 기관 레벨 전이(NORMAL/SLOW/BLOCKED)를 외부(Kafka→Elasticsearch)로 보낼 때
//     실어 나르는 불변 이벤트. "언제, 어느 pod 의, 어느 기관이, 무엇에서 무엇으로,
//     그 시점 근거(스냅샷)는 무엇이었는지"를 한 건에 담는다.
// =============================================================================

/**
 * 기관 상태 전이 이벤트(불변).
 *
 * <p>레벨이 <b>바뀔 때만</b> 1건 생성된다. ES 에서는 (podId, orgCode) 별 "가장 최근 이벤트"의
 * {@code toLevel} 이 곧 현재 상태이므로, 이 이벤트 스트림만으로 준실시간 현재 상태판을 만든다.</p>
 *
 * <p>멀티 인스턴스 주의: 상태는 pod(JVM) 로컬이라 같은 기관이 pod 마다 다른 레벨일 수 있다.
 * 그래서 {@link #podId} 를 함께 실어, 대시보드가 (podId, orgCode) 단위로 보거나
 * "한 pod 라도 BLOCKED 면 경고" 같은 집계를 할 수 있게 한다.</p>
 */
public final class ApiExternalStateEvent {

    // 어느 pod/인스턴스에서 난 전이인지(멀티 인스턴스 식별).
    private final String podId;
    // 대상 기관코드.
    private final String orgCode;
    // 전이 전 레벨.
    private final ApiExternalLevel fromLevel;
    // 전이 후 레벨(=이 시점의 현재 상태).
    private final ApiExternalLevel toLevel;
    // 전이 판단 근거가 된 윈도우 스냅샷 값들(불변 복사).
    private final int total;
    private final int fail;
    private final int slow;
    private final double failureRate;
    private final double slowRate;
    // 전이 발생 시각(epoch millis). ES @timestamp 로도 변환해 둔다.
    private final long epochMillis;

    /**
     * @param podId    인스턴스 식별자
     * @param orgCode  기관코드
     * @param from     전이 전 레벨
     * @param to       전이 후 레벨
     * @param snapshot 근거 스냅샷
     * @param epochMillis 전이 시각(ms)
     */
    public ApiExternalStateEvent(String podId, String orgCode,
                                 ApiExternalLevel from, ApiExternalLevel to,
                                 MetricsSnapshot snapshot, long epochMillis) {
        this.podId = podId;
        this.orgCode = orgCode;
        this.fromLevel = from;
        this.toLevel = to;
        // 스냅샷은 불변이지만, 이벤트 자체로 자족하도록 값만 펼쳐 복사해 둔다.
        this.total = snapshot.getTotalCount();
        this.fail = snapshot.getFailureCount();
        this.slow = snapshot.getSlowCount();
        this.failureRate = snapshot.getFailureRate();
        this.slowRate = snapshot.getSlowRate();
        this.epochMillis = epochMillis;
    }

    /** Kafka 메시지 key 로 쓸 값(=기관코드). 같은 기관 이벤트의 파티션/순서 보장용. */
    public String getOrgCode() {
        return orgCode;
    }

    /** 전이 후 레벨(현재 상태). */
    public ApiExternalLevel getToLevel() {
        return toLevel;
    }

    /**
     * ES 색인에 바로 넣기 좋은 1줄 JSON 으로 직렬화한다(외부 라이브러리 없이 수기 생성).
     *
     * <p>{@code @timestamp} 는 ISO-8601(UTC) 문자열로 넣어 Kibana 시간축에 바로 붙는다.
     * 레벨/문자열은 따옴표·역슬래시만 이스케이프한다(기관코드에 특수문자가 없더라도 방어).</p>
     */
    public String toJson() {
        StringBuilder sb = new StringBuilder(256);
        sb.append('{');
        appendStr(sb, "@timestamp", Instant.ofEpochMilli(epochMillis).toString()); sb.append(',');
        appendNum(sb, "epochMillis", Long.toString(epochMillis));                  sb.append(',');
        appendStr(sb, "podId", podId);                                             sb.append(',');
        appendStr(sb, "orgCode", orgCode);                                         sb.append(',');
        appendStr(sb, "fromLevel", fromLevel == null ? "null" : fromLevel.name()); sb.append(',');
        appendStr(sb, "toLevel", toLevel == null ? "null" : toLevel.name());       sb.append(',');
        appendNum(sb, "total", Integer.toString(total));                           sb.append(',');
        appendNum(sb, "fail", Integer.toString(fail));                             sb.append(',');
        appendNum(sb, "slow", Integer.toString(slow));                             sb.append(',');
        appendNum(sb, "failureRate", fmt(failureRate));                            sb.append(',');
        appendNum(sb, "slowRate", fmt(slowRate));
        sb.append('}');
        return sb.toString();
    }

    /** "key":"value" (문자열 값, 이스케이프 적용). */
    private static void appendStr(StringBuilder sb, String key, String value) {
        sb.append('"').append(key).append("\":\"").append(escape(value)).append('"');
    }

    /** "key":value (숫자 등 비문자열 리터럴). */
    private static void appendNum(StringBuilder sb, String key, String rawValue) {
        sb.append('"').append(key).append("\":").append(rawValue);
    }

    /** 비율을 소수점 4자리 고정으로(로케일 무관 — 소수점은 항상 '.'). */
    private static String fmt(double rate) {
        return String.format(Locale.ROOT, "%.4f", rate);
    }

    /** JSON 문자열 값 이스케이프(따옴표/역슬래시/제어문자 최소 처리). */
    private static String escape(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c == '\n') {
                out.append("\\n");
            } else if (c == '\r') {
                out.append("\\r");
            } else if (c == '\t') {
                out.append("\\t");
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    @Override
    public String toString() {
        return toJson();
    }
}
