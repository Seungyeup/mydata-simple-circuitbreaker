package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 도메인 모델 (PoC 용 단순 버전)
//   → 외부기관 요청 데이터. 실제 운영에서는 BXM 의 요청 타입이 이 역할을 한다.
// =============================================================================

/**
 * 외부기관 요청 모델(데모/테스트용 단순 버전).
 */
public class ApiExternalRequest {

    // 어느 기관으로 보내는 요청인지(시나리오 결정에도 쓰임).
    private final String orgCode;
    // 실제 보낼 데이터(여기선 단순 문자열).
    private final String payload;

    /**
     * @param orgCode 기관코드
     * @param payload    요청 데이터
     */
    public ApiExternalRequest(String orgCode, String payload) {
        this.orgCode = orgCode;
        this.payload = payload;
    }

    /** 기관코드. */
    public String getOrgCode() {
        return orgCode;
    }

    /** 요청 데이터. */
    public String getPayload() {
        return payload;
    }

    @Override
    public String toString() {
        return "ApiExternalRequest{orgCode='" + orgCode + "', payload='" + payload + "'}";
    }
}
