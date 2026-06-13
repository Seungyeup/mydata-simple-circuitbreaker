package com.example.agency;

/**
 * "외부기관을 실제로 호출하기도 전에" 보호 로직이 호출을 빠르게 거절했을 때 던지는 예외.
 *
 * <p>구체적으로는 다음 두 경우를 비즈니스 코드 입장에서 하나로 묶기 위한 래퍼 예외다.
 * <ul>
 *   <li>CircuitBreaker 가 OPEN 상태라 호출이 차단된 경우(CallNotPermittedException)</li>
 *   <li>Bulkhead 의 동시 호출 한도를 초과해 거절된 경우(BulkheadFullException)</li>
 * </ul>
 *
 * <p>이렇게 별도 예외로 구분해 두면, 호출부에서 "기관 장애로 인한 빠른 실패"와
 * "기관이 실제로 응답한 업무 오류"를 다르게 처리할 수 있다.
 */
public class AgencyCallRejectedException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final String agencyCode;

    public AgencyCallRejectedException(String agencyCode, String message, Throwable cause) {
        super(message, cause);
        this.agencyCode = agencyCode;
    }

    public String getAgencyCode() {
        return agencyCode;
    }
}
