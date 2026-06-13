package com.example.agency;

/**
 * 외부기관 호출 응답 DTO.
 *
 * <p>PoC 이므로 상태/메시지 정도만 담는다.
 */
public class AgencyResponse {

    private final String status;
    private final String message;

    public AgencyResponse(String status, String message) {
        this.status = status;
        this.message = message;
    }

    public static AgencyResponse ok(String message) {
        return new AgencyResponse("OK", message);
    }

    public String getStatus() {
        return status;
    }

    public String getMessage() {
        return message;
    }

    @Override
    public String toString() {
        return "AgencyResponse{status='" + status + "', message='" + message + "'}";
    }
}
