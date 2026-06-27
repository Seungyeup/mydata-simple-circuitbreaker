# Circuit Breaker 인수인계 문서

## 1. 문서 목적

이 문서는 `apiexternal-traffic-control-poc` 안의 circuit breaker 성격의 외부기관 호출 제어 로직을 주니어 개발자에게 인수인계하기 위한 문서다.

설명 대상은 "외부기관 호출을 언제 허용하고, 언제 줄이고, 언제 막는지"에 대한 핵심 로직이며, 특히 아래 두 가지를 이해시키는 데 목적이 있다.

1. **이 로직이 실제로 어떻게 동작하는지**
2. **기존 방식 대비 무엇을 왜 개선했는지**

---

## 2. 먼저 한 줄로 요약

이 구조는 **기관별 최근 호출 결과를 JVM 로컬 메모리에 누적해 상태를 판단하고, 상태가 나빠진 기관으로 가는 새 호출을 빠르게 줄이거나 차단해서 thread pool 전체가 같이 무너지는 것을 막는 장치**다.

즉, 이 코드는 단순히 "에러가 나면 막는다"가 아니라:

- 최근 호출들을 슬라이딩 윈도우로 모으고
- 실패율/지연율을 계산하고
- `NORMAL → SLOW → BLOCKED` 로 상태를 바꾸고
- 다음 호출부터는 그 상태를 기준으로 허용/부분허용/차단을 수행한다.

---

## 3. 어떤 파일이 핵심인가

주니어가 처음 읽을 때는 아래 순서로 보면 된다.

### 3-1. 제일 먼저 읽을 파일

| 파일 | 역할 |
|---|---|
| `src/main/java/com/example/apiexternal/ApiExternalCallGuard.java` | 호출부가 실제로 사용하는 진입점 |
| `src/main/java/com/example/apiexternal/ApiExternalTrafficController.java` | 기관코드별 상태 객체를 관리하는 정문 |
| `src/main/java/com/example/apiexternal/ApiExternalHealthState.java` | 상태 판단과 상태 전이의 핵심 |
| `src/main/java/com/example/apiexternal/SlidingWindowMetrics.java` | 최근 N건 기록 저장소(ring buffer) |
| `src/main/java/com/example/apiexternal/ApiExternalCallPolicy.java` | 임계치/시간값 정책 |

### 3-2. 운영성 때문에 중요한 파일

| 파일 | 역할 |
|---|---|
| `DefaultApiExternalFailureClassifier.java` | 어떤 예외를 "기관 장애"로 볼지 결정 |
| `ApiExternalEventListener.java` | 상태 전이/거부 이벤트 외부 통지 인터페이스 |
| `LoggingApiExternalEventListener.java` | 기본 로그/카운터 구현 |
| `KafkaApiExternalEventListener.java` | 상태 전이를 Kafka로 보내는 확장 |
| `ApiExternalGuards.java` | 앱 전체에서 하나의 guard/controller를 공유하게 하는 싱글톤 보관소 |

### 3-3. 이해 검증용 테스트

| 파일 | 확인 포인트 |
|---|---|
| `ApiExternalTrafficControllerTest.java` | 상태 전이, 차단, 기관별 격리 |
| `ApiExternalTrafficControllerConcurrencyTest.java` | 동시성 안전성 |
| `ApiExternalCallGuardTest.java` | 실패 분류, 관측 모드, 이벤트 격리 |
| `ApiExternalEntryMaxAgeTest.java` | 오래된 기록 무효화(entry max age) |

---

## 4. 이 코드가 해결하려는 문제

외부기관이 느려지거나 실패율이 올라가면, 애플리케이션은 그 기관 응답을 기다리느라 thread를 오래 붙잡게 된다.

문제는 이게 특정 기관 하나에서 끝나지 않는다는 점이다.

- 느린 기관 A 때문에 thread pool이 소진되고
- 그 결과 정상 기관 B, C 호출도 대기하게 되고
- 결국 한 기관 장애가 전체 서비스 지연으로 번진다.

이 코드는 그 상황을 막기 위해 **문제가 있는 기관에 새 호출을 계속 보내지 않도록 제어**한다.

핵심 철학은 간단하다.

> 이미 아픈 기관이라면, 더 때리지 말고 빨리 실패시키자.

---

## 5. 한 번의 호출이 실제로 어떻게 흐르는가

실제 흐름은 `ApiExternalCallGuard.execute()` 안에 거의 다 들어 있다.

### 5-1. 전체 흐름

1. 호출 직전에 `controller.allowCall(orgCode)` 로 허용 여부를 본다.
2. 허용되면 실제 외부 호출 `actualCall.call()` 을 수행한다.
3. 호출이 끝나면 성공/실패와 소요시간을 기록한다.
4. 기록된 결과를 바탕으로 상태를 다시 계산한다.

이걸 그림처럼 보면 아래와 같다.

```text
[호출부]
   ↓
ApiExternalCallGuard.execute(orgCode, actualCall)
   ├─ 1) allowCall(orgCode)
   │     └─ 현재 상태가 NORMAL/SLOW/BLOCKED 중 무엇인지 보고 허용 여부 결정
   ├─ 2) actualCall.call()
   │     └─ 실제 외부기관 호출
   └─ 3) recordSuccess / recordFailure
         └─ 최근 N건 윈도우 갱신 후 상태 재평가
```

### 5-2. 가장 중요한 설계 원칙

이 구조에서 절대 깨지면 안 되는 원칙은 하나다.

> **실제 외부 호출 중에는 lock을 잡지 않는다.**

이 원칙 때문에 `ApiExternalCallGuard.execute()` 는 아래처럼 설계돼 있다.

- 허용 판단 시 lock 잠깐 획득
- 실제 IO 호출 시 lock 없음
- 결과 기록 시 lock 잠깐 획득

즉 lock과 네트워크 IO를 시간적으로 분리했다.

이게 중요한 이유는, 만약 lock을 잡은 상태로 외부 호출을 해버리면:

- 기관 응답이 2초 걸릴 때 lock도 2초 점유되고
- 같은 기관으로 들어온 다른 요청들이 줄줄이 lock 대기하게 되고
- 결국 외부기관 장애가 내부 lock 병목으로 번지기 때문이다.

이 프로젝트의 핵심 개선 포인트 중 하나가 바로 이 부분이다.

---

## 6. 상태는 어떻게 관리되는가

기관별 상태는 `ApiExternalHealthState` 가 하나씩 가진다.

### 6-1. 상태 종류

`ApiExternalLevel` 은 3단계다.

| 상태 | 의미 | 동작 |
|---|---|---|
| `NORMAL` | 정상 | 100% 허용 |
| `SLOW` | 위험 신호 감지 | 일부만 허용 |
| `BLOCKED` | 장애 수준 | 전면 차단 |

### 6-2. 상태 전이 기준

기본 정책(`ApiExternalCallPolicy.defaults()`) 기준:

- 최근 20건을 본다
- 최소 5건은 쌓여야 판단한다
- 2초 이상 걸리면 slow call로 본다
- 지연율 또는 실패율이 30% 이상이면 `SLOW`
- 지연율 또는 실패율이 50% 이상이면 `BLOCKED`
- `SLOW` 에서는 30%만 통과
- `BLOCKED` 는 30초 유지

### 6-3. 상태 전이 흐름

```text
NORMAL
  └─ (slowRate 또는 failureRate >= 30%) → SLOW

SLOW
  ├─ (slowRate 또는 failureRate >= 50%) → BLOCKED
  └─ (지표 회복) → NORMAL

BLOCKED
  └─ (차단 시간 만료) → 바로 NORMAL이 아니라 SLOW로 완화
```

여기서 **BLOCKED 만료 후 바로 NORMAL로 풀지 않고 SLOW로 내리는 것**이 중요하다.

이유는 간단하다.

- 막 회복된 기관에 100% 트래픽을 바로 넣으면
- 다시 바로 망가질 가능성이 높기 때문이다.

그래서 일단 `SLOW` 로 완화해서 일부만 흘려보내며 상태를 다시 본다.

---

## 7. 상태 판단의 핵심 로직

핵심 메서드는 `ApiExternalHealthState` 안에 있다.

### 7-1. `allowCall()`

이 메서드는 "지금 이 호출을 보내도 되는가"를 판단한다.

동작은 상태별로 다르다.

#### `NORMAL`
- 항상 허용

#### `SLOW`
- `allowRatePercent` 확률로만 허용
- 기본값이면 30%만 통과
- 구현은 `ThreadLocalRandom.current().nextInt(100) < allowRatePercent`

즉 `SLOW` 는 queueing이 아니라 **확률 기반 샘플링 허용**이다.

이 방식을 쓴 이유는 단순하다.

- 구현이 단순하고
- lock 안에서 빠르게 판단 가능하고
- 별도 스레드/큐/토큰버킷 없이도 트래픽을 줄일 수 있기 때문이다.

#### `BLOCKED`
- `blockedUntilMillis` 전까지는 무조건 거부
- 시간이 지나면 `SLOW` 로 완화하고 다시 일부 허용

### 7-2. `recordSuccess()` / `recordFailure()`

실제 호출 후 결과를 기록한다.

- 성공이면 `recordSuccess(elapsedMillis)`
- 실패면 `recordFailure(elapsedMillis)`

둘 다 공통으로 하는 일은 같다.

1. 이번 호출이 slow였는지 계산
2. 슬라이딩 윈도우에 결과 기록
3. `evaluate()` 호출

### 7-3. `evaluate()`

여기가 진짜 상태 전이 엔진이다.

순서는 아래와 같다.

1. 아직 BLOCKED 기간이면 그대로 유지
2. 현재 윈도우 스냅샷 계산
3. 최소 호출 수보다 적으면 판단 보류
4. slowRate / failureRate 계산
5. 임계치에 따라 `NORMAL`, `SLOW`, `BLOCKED` 중 하나로 전환

의사코드로 보면:

```java
if (blocked 기간 안) return;

snapshot = metrics.snapshot(...);

if (snapshot.total < minimumCallCount) {
    NORMAL 유지;
    return;
}

if (slowRate >= blockThreshold || failureRate >= blockThreshold) {
    BLOCKED;
} else if (slowRate >= slowThreshold || failureRate >= slowThreshold) {
    SLOW;
} else {
    NORMAL;
}
```

---

## 8. 슬라이딩 윈도우는 왜 이렇게 만들었는가

`SlidingWindowMetrics` 는 최근 N건만 저장하는 ring buffer다.

각 호출마다 저장하는 값은 3개다.

- 성공 여부
- slow 여부
- 기록 시각

### 8-1. 왜 count-based window 인가

이 프로젝트는 최근 "시간"이 아니라 최근 "호출 건수"를 기준으로 판단한다.

예를 들어 최근 20건 중:

- 실패 10건이면 실패율 50%
- 지연 8건이면 지연율 40%

처럼 계산한다.

장점은 구현이 단순하고, 기관별로 호출량 편차가 있어도 최근 체감 품질을 직관적으로 보기에 좋다는 점이다.

### 8-2. 왜 `MetricsSnapshot` 으로 묶어서 반환하는가

이건 동시성 때문에 중요하다.

만약 아래처럼 값을 따로 읽으면:

```java
totalCount()
failureRate()
slowRate()
```

그 사이에 다른 thread가 기록을 바꾸면서 값이 서로 안 맞을 수 있다.

그래서 lock 안에서 한 번에 계산해 `MetricsSnapshot` 이라는 불변 객체로 묶어 반환한다.

즉:

- 계산 시점은 한 번
- 결과는 불변
- 호출자는 모순 없는 한 세트를 받는다

---

## 9. 동시성 설계는 어떻게 되어 있는가

이 코드는 "기관별 독립성"을 강하게 의식해서 설계됐다.

### 9-1. 기관별 상태 분리

`ApiExternalTrafficController` 는 내부에

```java
ConcurrentHashMap<String, ApiExternalHealthState>
```

를 가진다.

즉 기관코드마다 상태 객체가 따로 있다.

### 9-2. 락 범위

- 전역 lock 없음
- 기관 1개당 `ApiExternalHealthState` 1개
- `synchronized` 도 그 객체 단위로만 걸림

결과적으로:

- `AGENCY_A` 가 문제여도
- `AGENCY_B` 상태 판단은 별개 lock에서 돌아간다

이 특성은 `ApiExternalTrafficControllerTest.test7_perAgencyIsolation()` 에서 검증된다.

### 9-3. 왜 `SlidingWindowMetrics` 자체는 synchronized가 없는가

이 클래스는 반드시 `ApiExternalHealthState` lock 안에서만 접근된다는 전제 위에 있다.

즉 하위 자료구조까지 각각 lock을 거는 대신,
상위 상태 객체 하나로 동기화 경계를 통일했다.

이게 코드도 단순하고 성능상도 유리하다.

---

## 10. 이 구현에서 특히 개선된 부분

이 저장소에는 이전 PoC인 `resilience4j-agency-poc` 와 현재 운영 지향 버전인 `apiexternal-traffic-control-poc` 가 같이 있다.

실제로는 **Resilience4j 기반 개념 검증을 운영 제약에 맞는 직접 구현으로 다듬은 것**에 가깝다.

아래가 핵심 개선점이다.

### 10-1. 라이브러리 의존형에서 운영 제약 친화형으로 개선

이전 PoC(`resilience4j-agency-poc`)는:

- Resilience4j `CircuitBreaker`
- `Bulkhead`
- `Retry`

를 조합하는 형태였다.

현재 버전(`apiexternal-traffic-control-poc`)은:

- 외부 라이브러리 없이
- JVM 로컬 메모리만으로
- 필요한 로직만 직접 구현한다.

이렇게 바뀐 이유는 README에도 적혀 있듯이, 실제 BXM 환경에서:

- 프레임워크 내부 thread pool을 건드리기 어렵고
- 별도 스레드 모델 도입이 부담스럽고
- Spring/Resilience4j/Redis/DB 의존 없이도 붙여야 하기 때문이다.

즉 "좋은 일반해"보다 **"우리 운영환경에 실제로 붙일 수 있는 해법"** 으로 개선된 것이다.

### 10-2. 복잡한 CB/Bulkhead/Retry 조합에서, 필요한 제어만 남긴 단순 구조로 개선

Resilience4j 버전은 기능이 풍부하지만, 실제로 junior가 추적해야 할 흐름은 더 복잡하다.

- Bulkhead 거절
- CircuitBreaker OPEN
- Retry 재시도
- HALF_OPEN 시험 호출

등 여러 개념이 동시에 섞여 있다.

현재 버전은 목적을 명확히 좁혔다.

> "기관별로 느리거나 실패하는 곳의 신규 유입만 줄이자"

그래서 핵심 흐름이:

- 허용 판단
- 실제 호출
- 결과 기록
- 상태 재평가

이 4단계로 단순해졌다.

운영 장애 대응 시에도 추적 포인트가 명확하다.

### 10-3. 업무 오류와 기관 장애를 분리하도록 개선

이 부분은 실무적으로 매우 중요하다.

`DefaultApiExternalFailureClassifier` 가 들어오면서:

- `SocketTimeoutException`
- `ConnectException`
- `IOException`
- `TimeoutException`

같은 **통신 계층 실패만 기관 장애로 본다.**

반대로:

- 인증 만료
- 잘못된 요청
- 업무 검증 오류

같은 비즈니스 예외는 기관이 살아서 응답한 상황으로 보고 실패로 세지 않는다.

왜 중요하냐면, 이 분리가 없으면 업무 오류가 많은 기관을 "죽은 기관"으로 오판해 차단하게 된다.

이건 `ApiExternalCallGuardTest.testC1_businessErrorIsNotCountedAsFailure()` 에서 검증된다.

### 10-4. 바로 차단하지 않고 관측 모드로 먼저 검증할 수 있게 개선

`ApiExternalCallGuard` 에는 `enforceMode` 가 있다.

- `true`: 실제 거부
- `false`: 거부했을 상황을 기록만 하고 실제 호출은 통과

이건 운영 반영에 매우 큰 장점이다.

처음부터 차단을 켜면 임계치가 잘못됐을 때 사고가 날 수 있다.
그래서 먼저 관측 모드로 배포해:

- 어떤 기관이 언제 차단됐을지
- 거부 카운트가 얼마나 쌓이는지
- 임계치가 과민한지 둔감한지

를 실데이터로 검증한 뒤 실제 차단을 켤 수 있다.

즉 "바로 적용"이 아니라 **안전한 점진 도입 전략**까지 포함해 개선된 것이다.

### 10-5. 오래된 장애 기록이 영세 기관을 영구 오염시키지 않도록 개선

이건 현재 버전의 중요한 고도화 포인트다.

`SlidingWindowConfig.entryMaxAgeMillis` 와 관련 테스트(`ApiExternalEntryMaxAgeTest`)가 그 증거다.

문제 상황은 이렇다.

- 호출이 아주 적은 기관이 있다
- 한참 전에 4~5건 실패했다
- 그 뒤 호출이 거의 없다

순수 count-based 윈도우만 쓰면 오래된 실패 기록이 계속 남아 있어서,
다음 호출 1건만 들어와도 과거 실패가 합산돼 과잉 차단될 수 있다.

이를 해결하려고 현재 구현은:

- 기록마다 timestamp를 남기고
- 너무 오래된 기록은 snapshot 계산에서 제외한다

즉 "최근 N건"이면서 동시에 **너무 오래된 건은 없는 셈**으로 처리한다.

이 덕분에 low traffic 기관이 과거 장애 이력 때문에 오래 박제되는 문제가 줄었다.

### 10-6. BLOCKED 해제 시 즉시 NORMAL 복귀가 아니라 SLOW probation으로 개선

이전 Resilience4j 개념에서는 OPEN 후 HALF_OPEN 같은 복구 개념이 있었고,
현재 직접 구현에서는 이를 더 단순하고 통제 가능한 방식으로 바꿨다.

현재 방식은:

- BLOCKED 만료
- 바로 NORMAL 복귀 아님
- 먼저 SLOW 로 완화
- 윈도우 reset 후 일부 트래픽만 허용

즉 "회복 확인 단계"를 직접 구현한 셈이다.

이 설계의 장점은 junior가 읽기 쉽고, 운영자가 동작을 예측하기 쉽다는 점이다.

### 10-7. 운영 관측성을 별도 설계 요소로 끌어올린 점이 개선

현재 버전은 단순히 차단만 하지 않고,
"상태가 왜 바뀌었는지"와 "얼마나 거부됐는지"를 볼 수 있게 설계되어 있다.

- `ApiExternalEventListener` 로 상태 전이 이벤트 분리
- `LoggingApiExternalEventListener` 로 거부 카운트 누적
- `KafkaApiExternalEventListener` 로 Kafka → Elasticsearch 연동 가능
- `ApiExternalStateEvent` 에 근거 스냅샷까지 포함

즉 운영자가 나중에 보기 좋은 구조다.

특히 `BLOCKED` 전이를 외부 이벤트로 내보낼 수 있게 한 것은,
장애를 "코드 내부 판단"에만 묻어두지 않고 **운영 알람/대시보드와 연결 가능한 구조**로 바꿨다는 의미가 있다.

### 10-8. 리스너 버그가 호출 제어를 깨지 않도록 격리한 점이 개선

`ApiExternalHealthState.changeLevel()` 과 `ApiExternalCallGuard.execute()` 를 보면,
리스너 호출이 `try/catch` 로 감싸져 있다.

이건 사소해 보여도 운영에서는 중요하다.

이벤트 로깅/알람 쪽 구현이 버그로 예외를 던져도:

- 상태 전이는 끝까지 완료돼야 하고
- 호출 거부 로직도 유지돼야 한다

즉 **모니터링 실패가 보호 로직 실패로 번지지 않게** 설계되어 있다.

이 부분 역시 `ApiExternalCallGuardTest.testC5_misbehavingListenerDoesNotBreakCallControl()` 로 검증된다.

### 10-9. 앱 전체 싱글톤 보관소를 둬서 누적 상태가 끊기지 않게 개선

`ApiExternalGuards` 가 존재하는 이유는 매우 실무적이다.

이 로직은 최근 호출을 누적해야 의미가 있다.

만약 거래마다 `ApiExternalTrafficController` 를 새로 만들면:

- 상태 맵이 매번 비고
- 윈도우 카운트가 항상 1부터 시작하고
- 영원히 임계치에 도달하지 않는다

즉 circuit breaker가 사실상 죽는다.

그래서 앱 생명주기 동안 공유되는 하나의 guard/controller를 보관하는 구조가 따로 들어갔다.

---

## 11. 주니어가 특히 조심해서 봐야 할 불변조건

아래는 수정 시 절대 깨면 안 되는 규칙이다.

### 11-1. 실제 외부 호출은 lock 안에서 실행하면 안 된다

`actualCall.call()` 은 반드시 `allowCall()` 과 `record*()` 사이에 있어야 한다.

### 11-2. `SlidingWindowMetrics` 는 lock 밖에서 직접 만지면 안 된다

이 클래스는 자체 동기화가 없다. 반드시 `ApiExternalHealthState` 안에서만 접근해야 한다.

### 11-3. `ApiExternalTrafficController` 를 거래마다 new 하면 안 된다

상태 누적형 구조라 싱글톤 공유가 전제다.

### 11-4. 업무 예외를 무조건 failure로 세면 안 된다

예외 분류기 정책이 잘못되면 멀쩡한 기관이 차단된다.

### 11-5. 이벤트 리스너에서 느린 IO를 하면 안 된다

특히 `onLevelChanged()` 는 state lock 안에서 호출된다.
여기서 HTTP, DB, block 되는 Kafka 호출을 하면 해당 기관 판단이 멈춘다.

---

## 12. 장애 분석할 때 어디를 보면 되는가

### 기관이 계속 차단되는 것 같을 때

1. `ApiExternalTrafficController.getLevel(orgCode)` 확인
2. `getSnapshot(orgCode)` 로 failureRate / slowRate 확인
3. `DefaultApiExternalFailureClassifier` 기준이 맞는지 확인
4. `entryMaxAgeMillis` 가 너무 길어 오래된 기록이 남는지 확인

### 차단이 안 걸리는 것 같을 때

1. `ApiExternalGuards` 처럼 싱글톤으로 쓰는지 확인
2. `minimumCallCount` 가 너무 큰지 확인
3. slowThreshold / failure threshold 가 너무 느슨한지 확인
4. 업무 예외가 아니라 실제 통신 실패로 분류되는지 확인

### 기관이 너무 오래 SLOW 에 머무는 것 같을 때

1. `entryMaxAgeMillis` 설정 확인
2. 호출량이 매우 적은 기관인지 확인
3. `allowCall()` 에서 stale SLOW 자동 해제 조건이 맞는지 확인

---

## 13. 이 구조가 못 해주는 것

이 로직이 강력하긴 하지만 못 하는 것도 분명하다.

### 13-1. 이미 나간 호출은 구하지 못한다

한 번 `actualCall.call()` 안으로 들어간 thread는 이 코드가 회수하지 못한다.
그래서 HTTP client/BXM 레벨 timeout은 반드시 별도로 필요하다.

즉 역할 분담은 이렇다.

- **timeout**: 이미 나간 호출을 언젠가 끝내게 함
- **이 로직**: 애초에 아픈 기관으로 새 호출이 덜 나가게 함

### 13-2. 멀티 JVM 상태를 자동 동기화하지 않는다

상태는 각 JVM 로컬 메모리다.
인스턴스가 여러 대면 같은 기관이라도 어떤 pod는 `BLOCKED`, 어떤 pod는 `NORMAL` 일 수 있다.

현재 구조는 로컬 보호를 우선하는 방식이고,
전사 공통 강제 차단이 필요하면 중앙 저장소(Redis/DB 등) 연동을 추가해야 한다.

---

## 14. 코드 읽는 추천 순서

주니어 온보딩 기준 추천 순서는 아래다.

1. `ApiExternalCallGuard.execute()` 를 끝까지 읽는다
2. `ApiExternalTrafficController` 로 내려가 기관 상태 조회 흐름을 본다
3. `ApiExternalHealthState.allowCall()` / `evaluate()` 를 읽는다
4. `SlidingWindowMetrics` 와 `MetricsSnapshot` 으로 통계 계산 방식을 본다
5. `ApiExternalCallGuardTest`, `ApiExternalEntryMaxAgeTest` 로 의도를 검증한다

이 순서로 보면 "호출 흐름 → 상태 판단 → 통계 계산 → 운영 보강" 순으로 자연스럽게 이해된다.

---

## 15. 최종 정리

이 circuit breaker는 이름만 breaker가 아니라, 실제로는 **기관별 호출 제어기**에 가깝다.

핵심은 세 가지다.

1. **최근 호출 결과를 기관별로 누적해 상태를 판단한다**
2. **상태가 나쁜 기관에는 새 호출을 줄이거나 막는다**
3. **그 과정에서 lock, 동시성, 운영 관측성, 점진 도입까지 고려했다**

특히 개선 포인트를 한 문장으로 다시 정리하면 이렇다.

> Resilience4j 개념 검증 수준의 circuit breaker를, BXM 운영 제약에 맞게 직접 구현하면서 **lock/IO 분리, 실패 분류, 관측 모드, low-traffic 보정, 이벤트 관측성, 기관별 동시성 격리**까지 포함한 실전형 구조로 개선한 것이다.

주니어가 이 코드를 볼 때는 "상태 전이 알고리즘"만 보지 말고,
왜 이 코드가 **운영환경에서 안전하게 굴러가도록 설계됐는지**까지 같이 이해하는 것이 중요하다.
