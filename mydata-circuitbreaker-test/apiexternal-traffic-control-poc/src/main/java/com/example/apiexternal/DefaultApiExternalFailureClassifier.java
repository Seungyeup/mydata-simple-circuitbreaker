package com.example.apiexternal;

import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.util.concurrent.TimeoutException;

// =============================================================================
// [실제 운영 코드 / PRODUCTION]
//   → 기본 실패 분류기: "통신 계층 예외만" 기관 장애로 본다(보수적 기본값).
//   → 업무 예외(인증 만료, 잘못된 요청 등)는 기관이 살아서 응답한 것이므로
//     실패로 세지 않는다 → 멀쩡한 기관의 억울한 차단을 막는다.
// =============================================================================

/**
 * 기본 실패 분류기.
 *
 * <p>다음 예외(및 그 하위 타입)를 기관 장애로 분류한다:</p>
 * <ul>
 *   <li>{@link SocketTimeoutException} — 응답 지연/무응답 (가장 전형적인 기관 장애)</li>
 *   <li>{@link ConnectException} — 연결 거부/불가</li>
 *   <li>{@link IOException} — 그 외 통신 계층 오류 전반</li>
 *   <li>{@link TimeoutException} — future/비동기 타임아웃</li>
 * </ul>
 *
 * <p>그 외(RuntimeException 으로 표현되는 업무 오류 등)는 전부 "기관 정상"으로 본다.
 * 실제 운영에서는 BXM 클라이언트의 예외 체계(HTTP 5xx 매핑, 표준 에러코드 등)에 맞춰
 * 이 클래스를 교체/확장해야 한다 — 이 분류가 정확해야 차단 판정이 정확하다.</p>
 */
public class DefaultApiExternalFailureClassifier implements ApiExternalFailureClassifier {

    @Override
    public boolean isAgencyFailure(Exception e) {
        // 통신 계층 예외만 기관 장애로 본다.
        //  SocketTimeoutException / ConnectException 은 IOException 의 하위 타입이라
        //  사실 IOException 검사 하나로 충분하지만, 의도를 드러내기 위해 명시해 둔다.
        if (e instanceof SocketTimeoutException) {
            return true;
        }
        if (e instanceof ConnectException) {
            return true;
        }
        if (e instanceof IOException) {
            return true;
        }
        if (e instanceof TimeoutException) {
            return true;
        }
        // 그 외는 업무 오류로 간주 → 실패로 세지 않는다.
        return false;
    }
}
