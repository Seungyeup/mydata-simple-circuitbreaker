package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → "차단되어 실제 호출을 안 했다"는 사실을 호출부에 알리는 전용 예외.
//   → 진짜 외부 호출 실패(RuntimeException 등)와 구분하기 위해 별도 타입으로 둔다.
// =============================================================================

/**
 * 기관 상태가 BLOCKED(또는 SLOW 에서 확률적으로 거부)여서
 * 실제 외부기관 호출을 하지 않고 빠르게 실패시킬 때 던지는 예외.
 *
 * <p>RuntimeException 을 상속(=unchecked)해 호출부가 try/catch 를 강제당하지 않게 한다.
 * 필요할 때만 잡아서 "대체 응답/우회 처리"를 하면 된다.</p>
 */
public class ApiExternalCallRejectedException extends RuntimeException {

    // 직렬화 버전 ID(직렬화 경고 방지용 관례).
    private static final long serialVersionUID = 1L;

    // 거부된 기관코드.
    private final String orgCode;
    // 거부 당시의 레벨(보통 BLOCKED, 또는 SLOW 에서 확률 탈락).
    private final ApiExternalLevel level;

    /**
     * @param orgCode 거부된 기관코드
     * @param level      거부 당시 레벨
     */
    public ApiExternalCallRejectedException(String orgCode, ApiExternalLevel level) {
        // 사람이 읽을 메시지 구성.
        super("Call rejected for agency=" + orgCode + ", level=" + level);
        // 기관코드 보관.
        this.orgCode = orgCode;
        // 레벨 보관.
        this.level = level;
    }

    /** 거부된 기관코드. */
    public String getOrgCode() {
        return orgCode;
    }

    /** 거부 당시 레벨. */
    public ApiExternalLevel getLevel() {
        return level;
    }
}
