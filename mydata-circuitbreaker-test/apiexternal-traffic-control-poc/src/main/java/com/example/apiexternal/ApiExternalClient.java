package com.example.apiexternal;

// =============================================================================
// [실제 운영 코드 / PRODUCTION] — 추상화 인터페이스
//   → "외부기관을 호출한다"는 행위의 계약(interface)만 정의.
//   → 실제 운영에서는 BXM 기관 호출 클라이언트가 이 인터페이스를 구현(또는 이 자리를 대신)한다.
//   → 이번 PoC 에서는 FakeExternalAgencyClient(목업)가 구현한다.
// =============================================================================

/**
 * 외부기관 호출 클라이언트 추상화.
 */
public interface ApiExternalClient {

    /**
     * 외부기관을 호출한다. 느리거나(지연) 실패(예외)할 수 있다.
     *
     * @param request 요청
     * @return 응답
     * @throws Exception 호출 실패 시
     */
    ApiExternalResponse call(ApiExternalRequest request) throws Exception;
}
