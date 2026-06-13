package com.example.agency;

/**
 * 외부기관 호출 클라이언트 추상화.
 *
 * <p>실제 운영에서는 BXM 의 외부기관 호출 컴포넌트(예: bxmAgencyClient)가 이 역할을 한다.
 * PoC 에서는 FakeExternalAgencyClient 가 이 인터페이스를 구현해 지연/성공/실패를 시뮬레이션한다.
 *
 * <p>핵심: AgencyCallGuard 는 이 인터페이스(또는 임의의 {@code Callable})만 알면 되고,
 * Resilience4j 에 대한 의존성은 전혀 갖지 않는다. 보호 로직은 모두 Guard 안으로 모은다.
 */
public interface AgencyClient {

    AgencyResponse call(AgencyRequest request) throws Exception;
}
