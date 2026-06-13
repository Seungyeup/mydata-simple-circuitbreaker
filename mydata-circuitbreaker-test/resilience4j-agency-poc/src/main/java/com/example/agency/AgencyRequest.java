package com.example.agency;

/**
 * 외부기관 호출 요청 DTO.
 *
 * <p>PoC 이므로 최소 필드만 둔다. {@code agencyCode} 는 어떤 기관을 호출하는지를 식별하며,
 * FakeExternalAgencyClient 에서는 이 코드로 시뮬레이션 시나리오(NORMAL/SLOW/ERROR/RANDOM)를 결정한다.
 * 실제 BXM 적용 시에는 이 자리에 실제 전문/파라미터가 들어가면 된다.
 */
public class AgencyRequest {

    private final String agencyCode;
    private final String payload;

    public AgencyRequest(String agencyCode, String payload) {
        this.agencyCode = agencyCode;
        this.payload = payload;
    }

    public String getAgencyCode() {
        return agencyCode;
    }

    public String getPayload() {
        return payload;
    }

    @Override
    public String toString() {
        return "AgencyRequest{agencyCode='" + agencyCode + "', payload='" + payload + "'}";
    }
}
