package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 도메인 모델 (PoC 용 단순 버전)
//   → 외부기관 응답 데이터. 실제 운영에서는 BXM 의 응답 타입이 이 역할을 한다.
// =============================================================================

/**
 * 외부기관 응답 모델(데모/테스트용 단순 버전).
 */
public class ApiExternalResponse {

    // 응답을 준 기관코드.
    private final String orgCode;
    // 응답 결과(여기선 단순 문자열, 예: "OK").
    private final String result;

    /**
     * @param orgCode 기관코드
     * @param result     응답 결과
     */
    public ApiExternalResponse(String orgCode, String result) {
        this.orgCode = orgCode;
        this.result = result;
    }

    /** 기관코드. */
    public String getOrgCode() {
        return orgCode;
    }

    /** 응답 결과. */
    public String getResult() {
        return result;
    }

    @Override
    public String toString() {
        return "ApiExternalResponse{orgCode='" + orgCode + "', result='" + result + "'}";
    }
}
