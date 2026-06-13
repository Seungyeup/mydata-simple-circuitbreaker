# resilience4j-agency-poc

외부기관(Agency) 호출부를 **Resilience4j 로 감싸서**(decorator/programmatic 방식)
CircuitBreaker / Bulkhead / Retry 보호 로직을 개념검증(PoC)하는 프로젝트입니다.

- Java **1.8** 호환
- **Spring Boot / 어노테이션 미사용** (`@CircuitBreaker`, `@Retry` 등 사용 안 함)
- Resilience4j **1.7.1** (Java 8 에서 컴파일/실행 가능한 마지막 라인. 2.x 는 Java 17 필요)
- Maven 기반, 실제 외부기관 호출 없음 (`FakeExternalAgencyClient` 로 시뮬레이션)

---

## 1. 이 PoC 가 해결하려는 문제

사내 프레임워크(BXM)는 내부 thread pool 과 HTTP client 를 깊게 커스터마이징하기 어렵습니다.
그래서 "프레임워크 내부를 손대는" 방식 대신, **외부기관 호출부만 얇게 감싸는 래퍼**로
다음을 달성할 수 있는지 검증합니다.

1. 기관별 CircuitBreaker — 특정 기관이 계속 실패/지연하면 회로를 열어 호출을 차단
2. 기관별 SemaphoreBulkhead — 기관별 동시 호출 수를 제한해 한 기관 장애가 자원을 잠식하지 못하게 격리
3. 기관별 Retry — 일시적 실패에 대한 제한적(낮은 횟수) 재시도
4. slow call / exception 기반 실패 판단
5. CircuitBreaker 상태 변화 로그 출력
6. 기관 장애 시 **실제 외부기관 호출을 막고 빠르게 실패**
7. **BXM 내부 thread pool 을 직접 제어하지 않는 구조**

---

## 2. BXM 내부 thread pool 을 건드리지 않고도 적용 가능한 이유

핵심은 **SemaphoreBulkhead** 를 쓴다는 점입니다.

- `ThreadPoolBulkhead` 는 호출을 **별도 thread pool 로 옮겨서** 실행합니다.
  → BXM 의 thread 모델을 대체/간섭하게 되어 우리 제약과 충돌합니다.
- `SemaphoreBulkhead` 는 **호출이 일어나는 그 thread(=BXM 이 준 thread)** 에서
  세마포어 카운트만 확인합니다. 새 thread 를 만들지 않습니다.
  → BXM thread pool 은 그대로 두고, "동시에 외부기관으로 나가는 호출 수"만 제한합니다.

CircuitBreaker / Retry 역시 호출부를 `Callable` 로 감싸 같은 thread 에서 동작합니다.
즉 이 PoC 는 **BXM 호출부 한 줄을 `agencyCallGuard.execute(...)` 로 바꾸는 것** 외에
프레임워크 내부를 전혀 건드리지 않습니다.

---

## 3. CircuitBreaker / Bulkhead / Retry / Timeout 의 역할 차이

| 구분 | 막는 문제 | 동작 |
|------|-----------|------|
| **CircuitBreaker** | 이미 망가진 기관을 계속 두드리는 것 | 실패율/슬로우콜율이 임계치를 넘으면 회로를 **OPEN** 해 호출 자체를 차단(빠른 실패). 일정 시간 후 HALF_OPEN 으로 시험 호출 |
| **Bulkhead** | 한 기관의 느린 호출이 thread/자원을 모두 점유하는 것 | 기관별 **동시 호출 수**를 제한. 초과분은 짧게 대기 후 거절 |
| **Retry** | 아주 일시적인(순간적) 실패 | 실패 시 **제한적 횟수**만 재시도. 과하면 장애를 키우므로 낮게 유지 |
| **Timeout** | 응답이 영원히 안 오는 것 | 일정 시간 내 응답이 없으면 호출을 끊음 |

### 데코레이터 적용 순서

```
Retry ( CircuitBreaker ( Bulkhead ( 실제호출 ) ) )
```

- Bulkhead 가 가장 안쪽: 실제 호출 직전 동시성 제한
- CircuitBreaker 가 그 바깥: OPEN 이면 Bulkhead 슬롯을 잡기 전에 즉시 차단
- Retry 가 가장 바깥: 재시도할 때마다 CB/Bulkhead 를 다시 거치므로, 그 사이 회로가 열리면 재시도도 즉시 차단됨

자세한 설명은 `AgencyCallGuard.execute(...)` 의 주석을 참고하세요.

---

## 4. ⚠️ Timeout 에 대한 중요한 한계

이 PoC 에서 `slowCallDurationThreshold` 는 **"느린 호출을 통계로 집계해 회로를 여는 기준"** 일 뿐,
**실제 HTTP 호출을 중단(timeout)시키지 않습니다.**

- 즉 한 호출이 30초 걸린다면, 이 PoC 는 그 호출을 **30초 동안 그대로 기다린 뒤** "느렸다"고 집계합니다.
  (`Resilience4j TimeLimiter` 는 별도 thread + Future 취소가 필요해, BXM thread 를 건드리지 않는다는
  본 PoC 제약과 맞지 않으므로 사용하지 않았습니다.)
- **실제 운영에서는 반드시** BXM 또는 HTTP client 레벨의
  **connect timeout / read timeout** 을 별도로 설정해야 합니다.
  Resilience4j 의 slow call 집계는 그 timeout 을 **대체하지 못합니다.**

요약: **"호출을 끊는 것"은 HTTP client 의 timeout 책임, "끊긴/느린 호출 통계로 회로를 여는 것"은 CircuitBreaker 책임** 입니다. 둘 다 필요합니다.

---

## 5. 멀티 JVM 환경의 한계와 확장 방향

이 PoC 의 CircuitBreaker 상태는 **각 JVM 의 로컬 메모리**에 있습니다.

- WAS/인스턴스를 여러 대 운영하면, 인스턴스마다 회로 상태가 **독립적**입니다.
  A 인스턴스에서 회로가 OPEN 돼도 B 인스턴스는 여전히 CLOSED 라 기관을 계속 호출할 수 있습니다.
- 따라서 "전체 차단"이 완전히 동기화되지는 않습니다.

**확장 방향(운영 시 검토):**

- 중앙 **forced-open 플래그**(특정 기관을 전사적으로 강제 차단)를 **Redis/DB** 에 두고,
  각 인스턴스의 Guard 가 호출 직전 그 플래그를 확인 → 로컬 회로와 별개로 즉시 차단.
- 또는 각 인스턴스의 실패율을 중앙 집계(메트릭 수집)해, 임계 초과 시 운영 도구가
  중앙 forced-open 플래그를 켜는 방식.
- 로컬 CircuitBreaker(빠른 자동 반응) + 중앙 forced-open(전사 강제 차단)을 **함께** 쓰는 것이 현실적입니다.

---

## 6. 프로젝트 구조

```
resilience4j-agency-poc/
 ├─ pom.xml
 ├─ README.md
 └─ src/
    ├─ main/java/com/example/agency/
    │  ├─ AgencyCallGuard.java              # 보호 로직(Resilience4j 의존성을 여기로 모음)
    │  ├─ AgencyClient.java                 # 외부기관 호출 추상화
    │  ├─ FakeExternalAgencyClient.java     # 지연/성공/실패 시뮬레이션
    │  ├─ AgencyRequest.java
    │  ├─ AgencyResponse.java
    │  ├─ AgencyCallRejectedException.java  # CB OPEN / Bulkhead full → 빠른 실패 래퍼 예외
    │  └─ DemoMain.java
    └─ test/java/com/example/agency/
       └─ AgencyCallGuardTest.java
```

### 주요 설정값 (`AgencyCallGuard`)

- CircuitBreaker: COUNT_BASED / window 10 / min 5 / failureRate 50% / slowCallRate 50% /
  slowCallDuration 1000ms / waitInOpen 5s / halfOpenCalls 2
- Bulkhead(Semaphore): maxConcurrentCalls 3 / maxWaitDuration 100ms
- Retry: maxAttempts 2 / waitDuration 200ms / CB·Bulkhead 거절은 재시도 제외

---

## 7. 실행 방법

### 빌드 / 테스트

```bash
mvn test
```

검증 항목(`AgencyCallGuardTest`):
- 반복 실패 시 CircuitBreaker OPEN
- OPEN 상태에서 실제 FakeExternalAgencyClient 호출이 수행되지 않음
- Bulkhead 동시 호출 한도(3) 초과 시 빠르게 거절
- slow call 누적으로 CircuitBreaker OPEN

### 데모 실행

```bash
mvn -q exec:java
# 또는
mvn -q exec:java -Dexec.mainClass=com.example.agency.DemoMain
```

`DemoMain` 은 다음을 순서대로 보여줍니다(로그의 `[CB] 상태 변화` 확인).
1. NORMAL 호출 성공
2. ERROR 반복 호출 → CircuitBreaker OPEN
3. OPEN 상태에서 빠른 차단(실제 호출 발생 X)
4. 5초 대기 후 HALF_OPEN → 성공 → CLOSED 복귀
5. SLOW 호출 누적 → slowCallRate 초과로 OPEN

> 데모는 OPEN 유지(5초) 대기와 slow 호출(1.5초×다수)이 있어 20초 내외 걸립니다.

---

## 8. 실제 BXM 외부기관 호출부에 적용하는 예시

비즈니스 코드는 Resilience4j 를 전혀 몰라도 됩니다. 호출부를 `Callable` 로 감싸
`agencyCallGuard.execute(...)` 에 넘기기만 하면 됩니다.

```java
// agencyCallGuard 는 애플리케이션에서 기관 공통으로 1개 인스턴스를 공유(싱글톤)하면 됩니다.
AgencyResponse response = agencyCallGuard.execute(
    "AGENCY_A",
    new Callable<AgencyResponse>() {
        @Override
        public AgencyResponse call() throws Exception {
            // 여기에 실제 BXM 외부기관 호출을 넣는다.
            return bxmAgencyClient.callAgencyA(request);
        }
    }
);
```

예외 처리 가이드:

```java
try {
    AgencyResponse response = agencyCallGuard.execute("AGENCY_A",
        () -> bxmAgencyClient.callAgencyA(request));   // Java 8 람다도 가능
    // 정상 처리
} catch (AgencyCallRejectedException rejected) {
    // CircuitBreaker OPEN 또는 Bulkhead 한도 초과로 "호출 전" 빠르게 거절된 경우.
    // → 대체 응답/안내, 폴백 처리 등
} catch (Exception e) {
    // 기관이 실제로 응답한 업무 오류 / 호출 실패(재시도 후에도 실패)
}
```

> 운영 반영 시 체크리스트
> - HTTP client 의 connect/read timeout 을 **반드시 별도 설정** (4장 참고)
> - 기관별 임계치 튜닝(트래픽/SLA 에 맞게)
> - 멀티 JVM 이면 중앙 forced-open 공유 검토 (5장 참고)
