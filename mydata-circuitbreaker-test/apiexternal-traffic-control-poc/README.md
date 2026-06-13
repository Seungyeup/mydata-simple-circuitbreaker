# apiexternal-traffic-control-poc

**JVM 로컬 캐시 기반 외부기관별 호출 제어 PoC**
(Java 1.8 / Maven / 외부 라이브러리 의존성 없음 — Spring Boot · Resilience4j · Redis · DB 미사용)

BXM 같은 Spring 계열 사내 프레임워크 환경에서, **프레임워크 내부(thread pool / HTTP client)를 건드리지 않고**
외부기관 호출 직전·직후만 wrapper 로 감싸 "느리거나 실패율이 높은 기관으로 트래픽을 줄이거나 끊는" 구조를 검증한다.

> 📌 이 문서는 **(A) 코드 분류 → (B) 전체 플로우 → (C) 상세 설계** 순서로 읽으면 가장 이해하기 쉽다.
> 각 소스 파일 맨 위에도 `[실제 운영 코드 / 목업 / 데모 / 테스트]` 배너와 한 줄씩 주석을 달아 두었다.

---

# (A) 코드 분류 — 무엇이 "진짜"이고 무엇이 "검증용"인가

모든 파일을 **4가지 역할**로 나눴다. 실제 BXM 에 들어가는 건 ✅**운영 코드뿐**이고,
나머지(🧪목업 · ▶️데모 · 🔬테스트)는 동작을 확인하기 위한 보조 코드다.

### ✅ 실제 운영 코드 (PRODUCTION) — BXM 에 실제로 들어감

| 파일 | 한 줄 역할 |
|---|---|
| `ApiExternalCallGuard.java` | **호출부가 직접 쓰는 wrapper.** 호출 직전 허용판단 → 실제 호출 → 결과기록을 묶는다. |
| `ApiExternalTrafficController.java` | **진입점 + 상태 캐시.** `ConcurrentHashMap<기관코드, 상태객체>`. |
| `ApiExternalCallPolicy.java` | 호출 제어 정책값 묶음(불변). 임계치/시간값. (프레임워크 특성상 중첩 클래스 금지 → 별도 분리) |
| `SlidingWindowConfig.java` / `RateThreshold.java` / `ThrottleAction.java` | 정책 값 객체. 생성자 파라미터 수 제약(≤5)을 지키려 정책 값을 의미 단위로 묶은 불변 객체. |
| `ApiExternalHealthState.java` | **동기화의 심장부.** 기관 1개의 상태를 `synchronized` 로 안전하게 판단/변경. |
| `SlidingWindowMetrics.java` | 최근 N건만 기억하는 ring buffer. (State lock 안에서만 접근) |
| `MetricsSnapshot.java` | total/failureRate/slowRate 를 한 번에 묶은 불변 스냅샷. |
| `ApiExternalLevel.java` | 상태 enum: `NORMAL` / `SLOW` / `BLOCKED`. |
| `ApiExternalCallRejectedException.java` | "차단되어 실제 호출 안 함"을 알리는 예외. |
| `ApiExternalClient.java` | 외부기관 호출 인터페이스(계약). 실제로는 BXM client 가 이 자리. |
| `ApiExternalRequest.java` / `ApiExternalResponse.java` | 요청/응답 도메인 모델(PoC용 단순 버전). |

### 🧪 목업 코드 (MOCK) — 운영 미포함, 외부기관 흉내

| 파일 | 한 줄 역할 |
|---|---|
| `FakeExternalAgencyClient.java` | 외부기관을 흉내내는 가짜 클라이언트(빠른성공/지연/에러/랜덤). **실제로는 BXM 기관 호출 클라이언트가 이 자리를 대신한다.** 테스트가 "실제 호출 횟수"를 셀 수 있도록 call count 제공. |

### ▶️ 데모 코드 (DEMO) — 운영 미포함, 시연용

| 파일 | 한 줄 역할 |
|---|---|
| `DemoMain.java` | 6개 시나리오를 순서대로 실행해 콘솔에 보여주는 `main`. |

### 🔬 테스트 코드 (TEST) — 운영 미포함, 검증용 (`src/test`)

| 파일 | 한 줄 역할 |
|---|---|
| `ApiExternalTrafficControllerTest.java` | 단위/상태전이 테스트 1~5, 7. |
| `ApiExternalTrafficControllerConcurrencyTest.java` | 동시성 테스트 6. |

```
src/main/java/com/example/apiexternal/
 ├─ ✅ ApiExternalCallGuard.java            (운영) 호출부가 쓰는 wrapper
 ├─ ✅ ApiExternalTrafficController.java    (운영) 진입점 + 상태 캐시
 ├─ ✅ ApiExternalCallPolicy.java           (운영) 정책값(중첩 클래스에서 분리)
 ├─ ✅ SlidingWindowConfig.java / RateThreshold.java / ThrottleAction.java (운영) 정책 값 객체(파라미터 그룹화)
 ├─ ✅ ApiExternalHealthState.java          (운영) 기관 1개 상태, synchronized 심장부
 ├─ ✅ SlidingWindowMetrics.java       (운영) ring buffer
 ├─ ✅ MetricsSnapshot.java            (운영) 불변 스냅샷
 ├─ ✅ ApiExternalLevel.java                (운영) NORMAL/SLOW/BLOCKED
 ├─ ✅ ApiExternalCallRejectedException.java(운영) 차단 예외
 ├─ ✅ ApiExternalClient.java               (운영) 외부기관 인터페이스
 ├─ ✅ ApiExternalRequest.java / ApiExternalResponse.java (운영) 도메인 모델
 ├─ 🧪 FakeExternalAgencyClient.java   (목업) 외부기관 흉내 — 실제론 BXM client
 └─ ▶️ DemoMain.java                   (데모) 시나리오 실행 main
src/test/java/com/example/apiexternal/
 ├─ 🔬 ApiExternalTrafficControllerTest.java            (테스트 1~5,7)
 └─ 🔬 ApiExternalTrafficControllerConcurrencyTest.java (테스트 6)
```

---

# (B) 전체 플로우 — 한 번의 호출이 어떻게 흐르는가

호출부가 `guard.execute("AGENCY_A", 실제호출)` 한 번을 호출하면 아래 순서로 흐른다.
**핵심은 ②번(실제 외부 호출)만 lock 밖에서 일어나고, ①·③번만 lock 을 "잠깐" 잡는다는 것.**

```
[호출부]
   │  guard.execute("AGENCY_A", () -> bxmClient.call(req))
   ▼
┌─────────────────────────── ✅ ApiExternalCallGuard.execute ───────────────────────────┐
│                                                                                   │
│  ① 허용 판단        controller.allowCall("AGENCY_A")                              │
│     └▶ Controller ──(ConcurrentHashMap에서 상태객체 조회)──▶ ApiExternalHealthState     │
│            └▶ [synchronized] 현재 레벨 보고 true/false 결정  ← lock 잠깐 잡았다 품  │
│                                                                                   │
│        false 면 → 실제 호출 안 하고 ApiExternalCallRejectedException 던짐 (fast fail)    │
│        true  면 ↓                                                                  │
│                                                                                   │
│  ② 실제 외부 호출   actualCall.call()   ★★ 이 구간엔 lock 전혀 없음 ★★             │
│     └▶ 진짜 HTTP(여기선 🧪FakeExternalAgencyClient). 2초 걸려도 lock 점유 0         │
│                                                                                   │
│  ③ 결과 기록        성공 → controller.recordSuccess(code, 걸린시간)               │
│                     실패 → controller.recordFailure(code, 걸린시간)               │
│     └▶ ApiExternalHealthState [synchronized]                       ← lock 잠깐 잡았다 품 │
│            ├▶ SlidingWindowMetrics.record(성공여부, slow여부)  윈도우에 1건 기록    │
│            └▶ evaluate(): 윈도우 snapshot 보고 레벨 재계산                          │
│                  slowRate/failureRate ≥ 50% → BLOCKED                              │
│                  slowRate/failureRate ≥ 30% → SLOW                                │
│                  그 외                       → NORMAL                              │
└───────────────────────────────────────────────────────────────────────────────┘
   ▼
[호출부] 결과 받음 (또는 거부 예외 처리)
```

**시간선으로 보면 lock 과 IO 가 절대 겹치지 않는다:**

```
시간 →
  [락]allowCall   ……(락 없음)…… actualCall.call() ……(락 없음)……   [락]record
  ▔▔▔▔▔▔▔▔                      ▔▔▔▔▔▔▔▔▔▔▔▔▔▔▔▔▔                  ▔▔▔▔▔▔▔
   ↑잠깐                          ↑여기가 느려도 락은 안 잡힘            ↑잠깐
```

이렇게 하면 "외부기관이 느려서 thread 가 묶이는" 일은 있어도, **그 느림 때문에 lock 이 묶여
같은 기관의 다른 thread 까지 멈추는 일은 없다.** 그리고 BLOCKED 인 기관은 ①에서 바로 잘려
②(실제 호출)로 가지도 않으므로 thread 가 새로 묶이지 않는다.

---

# (C) 상세 설계

## 1. 이 PoC가 해결하려는 문제

외부기관 호출은 우리 통제 밖이다. 어떤 기관이 갑자기 느려지거나(응답 2~30초) 에러를 쏟아내면,
그 기관을 호출하는 async thread 들이 **응답을 기다리며 thread pool 에 묶여 버린다.**

- thread pool 이 느린 한 기관 때문에 고갈된다.
- 그 결과 **멀쩡한 다른 기관 호출까지** 스레드를 못 받아 같이 느려지거나 실패한다.
- 장애가 한 기관 → 전체 서비스로 번진다(연쇄 장애 / cascading failure).

이 PoC는 **"아픈 기관"을 빠르게 식별해서, 그 기관으로 가는 호출을 JVM 메모리 상태만 보고 즉시 줄이거나 끊는다.**
호출을 아예 안 하면 thread 가 묶이지 않으므로, thread pool 이 보호되고 다른 기관은 정상 동작한다.

## 2. 왜 thread pool 을 늘리는 것만으로는 부족한가

thread pool size 를 늘리는 것은 **증상 완화일 뿐 근본 해결이 아니다.**

- 느린 기관이 계속 느리면, 늘린 thread 도 결국 똑같이 묶인다. 한계를 한 단계 뒤로 미룰 뿐이다.
- thread 가 많아질수록 메모리/컨텍스트 스위칭 비용이 커지고, 묶인 thread 가 더 많아져 GC·OOM 위험이 커진다.
- 진짜 문제는 "thread 가 부족한 것"이 아니라 **"응답 없는 기관에 계속 호출을 보내는 것"**이다.
- 호출량 자체를 제어하지 않으면, thread 를 아무리 늘려도 밑 빠진 독에 물 붓기다.

→ 필요한 것은 **"아픈 기관으로 가는 호출 유입을 줄이는 흐름 제어"**다.

## 3. NORMAL / SLOW / BLOCKED 상태

| 상태 | 의미 | 허용 정책 |
|---|---|---|
| `NORMAL` | 정상 | 모든 요청 허용 (`allowRatePercent = 100`) |
| `SLOW` | 최근 지연/실패율이 올라감 | 일부만 허용 (`allowRatePercent = 30%`, 확률 기반) |
| `BLOCKED` | 임계치 초과 | `blockedUntilMillis` 까지 전부 차단(fast fail), 이후 **SLOW 로 완화** |

상태 전이:

```
NORMAL ──(slowRate/failureRate ≥ 30%)──▶ SLOW ──(≥ 50%)──▶ BLOCKED
   ▲                                       ▲                   │
   └────(rate 회복)────────────────────────┘   blockDuration 경과 후
                                                allowCall 시 SLOW 로 완화 ───┘
```

**BLOCKED 만료 시 NORMAL 로 바로 풀지 않고 SLOW 로 완화**하는 이유: 막 회복 중인 기관에
트래픽을 한꺼번에(100%) 다시 쏟으면 곧장 재차단된다. 30%만 흘려보내며 상태를 살핀다(점진적 회복).
또한 완화 시점에 윈도우를 비워, 차단 이전의 나쁜 기록 때문에 즉시 재차단되는 것을 막는다.

### 초기 정책값 (`ApiExternalCallPolicy.defaults()`)

```
windowSize                  = 20      (최근 20건만 본다)
minimumCallCount            = 5       (5건 모이기 전엔 판단 보류)
slowThresholdMillis         = 2000    (2초 이상이면 '느림')
slowRateToSlowThreshold     = 30%     (지연율 30%면 SLOW)
failureRateToSlowThreshold  = 30%     (실패율 30%면 SLOW)
slowRateToBlockThreshold    = 50%     (지연율 50%면 BLOCKED)
failureRateToBlockThreshold = 50%     (실패율 50%면 BLOCKED)
slowAllowRatePercent        = 30      (SLOW 일 때 30%만 통과)
blockDurationMillis         = 30000   (30초간 차단)
```

정책을 직접 만들 때는, 생성자 파라미터 수 제약(≤5)을 위해 값들을 의미 단위 객체로 묶어 넘긴다:

```java
ApiExternalCallPolicy policy = new ApiExternalCallPolicy(
    new SlidingWindowConfig(20, 5, 2000),  // windowSize, minimumCallCount, slowThresholdMillis
    new RateThreshold(0.30, 0.30),         // SLOW 전환 임계 (지연율, 실패율)
    new RateThreshold(0.50, 0.50),         // BLOCK 전환 임계 (지연율, 실패율)
    new ThrottleAction(30, 30000));        // slowAllowRatePercent, blockDurationMillis
// 위와 동일한 기본값은 ApiExternalCallPolicy.defaults() 로도 얻을 수 있다.
```

## 4. Sliding window 기반 slowRate / failureRate 계산

- **count-based** 슬라이딩 윈도우. 최근 `windowSize`(20)건만 ring buffer 로 유지하고 오래된 건은 덮어쓴다.
- 각 건마다 두 가지를 기록한다.
  - `success` : 호출 성공 여부
  - `slow`    : `elapsedMillis >= slowThresholdMillis(2000)` 면 slow
- 비율 계산:
  - `failureRate = 실패건수 / 총건수`
  - `slowRate    = slow건수 / 총건수`
- `minimumCallCount`(5)건 미만이면 표본이 부족하다고 보고 성급히 판단하지 않는다(NORMAL 유지).
- **중요:** `totalCount()`, `failureRate()`, `slowRate()` 를 따로따로 노출하지 않는다.
  세 값을 따로 읽으면 그 사이에 다른 thread 가 윈도우를 바꿔 **서로 모순된 값**을 읽을 수 있다.
  그래서 `snapshot()` 이 lock 안에서 한 번에 계산해 불변 객체 `MetricsSnapshot` 으로 묶어 반환한다.

## 5. Thread-safe 설계

| 요소 | 동기화 방식 | 이유 |
|---|---|---|
| `ConcurrentHashMap<코드, 상태>` | lock-free | 상태 객체 조회/생성만 담당. `computeIfAbsent` 로 기관당 1객체 보장 |
| `ApiExternalHealthState` | **객체 단위 `synchronized`** | 상태 판단/변경/윈도우 접근을 한 객체 monitor 안에서 원자적으로 |
| `SlidingWindowMetrics` | 동기화 안 함 | 항상 `ApiExternalHealthState` lock 안에서만 접근(공유 금지) → 단순/빠름 |
| `FakeExternalAgencyClient` call count | `AtomicInteger` | 실제 호출 횟수 카운팅만 thread-safe |

**핵심: 전역 lock 이 없다.** lock 단위가 "기관 1개당 객체 1개"이므로,
**같은 기관코드끼리만** lock 경합이 생긴다. `AGENCY_A` 가 느려도 `AGENCY_B` 는 다른 monitor 라 영향이 없다(테스트 7).

`allowCall` / `recordSuccess` / `recordFailure` 는 모두 sleep·IO 없이 **짧게** 끝난다.

## 6. 외부기관 호출 중에 lock 을 잡으면 안 되는 이유

만약 `actualCall.call()`(실제 HTTP 호출)을 `ApiExternalHealthState` lock 안에서 실행하면:

- 그 기관 호출이 2초 걸리면 **lock 도 2초 동안 점유**된다.
- 같은 기관에 들어온 다른 thread 들이 그 lock 을 기다리며 줄줄이 묶인다.
- 결국 "느린 기관 때문에 thread 가 묶이는" **원래 문제를 lock 경합 형태로 재현**해 버린다. 자기모순이다.

그래서 `ApiExternalCallGuard.execute` 는 lock 구간과 IO 구간을 시간적으로 완전히 분리한다((B) 시간선 그림 참고).

## 7. 이 구조가 막을 수 있는 것 / 막을 수 없는 것

**막을 수 있는 것**
- 이미 "아프다고 판정된" 기관으로 가는 **신규 호출 유입**을 줄이거나 끊는다.
- 그 기관에 thread 가 새로 묶이는 것을 막아 thread pool 을 보호한다.
- 한 기관 장애가 thread pool 고갈을 통해 다른 기관으로 번지는 연쇄 장애를 완화한다.
- 차단된 기관 호출을 fast fail 시켜 사용자 응답시간을 빠르게 회복시킨다.

**막을 수 없는 것**
- **이미 외부 호출에 들어가 응답을 기다리는 thread 는 구제하지 못한다**(8번 참고).
- 상태가 "아프다"고 판정되기 전, **처음 몇 건의 느린 호출 자체**는 그대로 나간다(윈도우가 채워져야 판단 가능).
- 정확도/표본은 정책값에 의존한다. 너무 민감하면 정상 기관을 막고, 너무 둔하면 늦게 막는다.
- **다른 JVM 인스턴스**의 상태까지는 알지 못한다(9번 참고).

## 8. 이미 호출에 들어간 thread 는 이 구조로 못 구한다 — timeout 이 별도로 필요

이 PoC 는 **호출을 보낼지 말지(유입 제어)**만 결정한다.
일단 `actualCall.call()` 안으로 들어가 외부기관 응답을 기다리기 시작한 thread 는,
이 구조만으로는 깨우거나 회수할 수 없다. **그 thread 가 언제 풀리느냐는 전적으로 HTTP 호출의 timeout 에 달려 있다.**

따라서 이 흐름 제어와 **반드시 함께** 다음이 설정되어 있어야 한다.

- **connect timeout** : 연결 자체가 안 될 때 무한 대기 방지
- **read timeout / socket timeout** : 연결은 됐지만 응답이 안 올 때 무한 대기 방지

즉 BXM / 사용하는 HTTP client 레벨의 connect·read timeout 이 **1차 방어선(thread 회수)**,
이 PoC 의 기관별 호출 제어가 **2차 방어선(애초에 아픈 기관에 안 보냄)**이다. 둘은 보완 관계이지 대체 관계가 아니다.

## 9. 멀티 JVM 환경에서의 한계

상태 캐시는 **각 JVM 의 로컬 메모리**다. 인스턴스가 N대면 상태 판단도 N개가 독립적으로 일어난다.

- 인스턴스마다 본 트래픽이 다르므로, 같은 순간에도 어떤 JVM 은 BLOCKED, 어떤 JVM 은 아직 NORMAL 일 수 있다.
- 전체 클러스터 차원에서 상태가 **완벽히 동기화되지는 않는다.**
- 다만 각 JVM 이 자기가 본 트래픽만으로 판단해도 "느린 기관 보호"라는 목적은 인스턴스별로 달성된다.
  (장애 기관은 보통 모든 인스턴스에서 비슷하게 느리므로, 결국 대부분 인스턴스가 비슷한 판정에 수렴한다.)

## 10. 향후 확장: 중앙 forced block 상태 공유

로컬 판단의 한계를 보완하려면, Redis/DB 기반 **중앙 강제 차단 상태**를 추가로 둘 수 있다.

- 운영자가 "AGENCY_A 강제 차단" 을 Redis 에 기록 → 모든 JVM 이 즉시 동일하게 차단.
- 또는 인스턴스들의 상태를 집계해 "과반이 BLOCKED 면 중앙도 BLOCKED" 같은 합의 로직.
- 이때도 **로컬 판단을 1차, 중앙 상태를 override 2차**로 두면 된다.
  `allowCall` 안에서 "중앙 강제차단이면 무조건 false, 아니면 로컬 판단" 순으로 결합.
- 이 PoC 는 그 결합 지점을 `ApiExternalTrafficController.allowCall` 한 곳으로 좁혀두었으므로,
  나중에 중앙 조회를 끼워 넣기 쉽다(현재는 JVM 로컬만으로 동작).

## 11. 실제 BXM 적용 예시

기존 BXM 기관 호출 코드를 ✅`ApiExternalCallGuard` 로 한 겹 감싸기만 하면 된다. 내부 thread pool/HTTP client 는 그대로 둔다.

```java
// 애플리케이션 기동 시 1회 생성(싱글톤으로 공유)
ApiExternalTrafficController controller = new ApiExternalTrafficController(); // 초기 정책값
ApiExternalCallGuard agencyCallGuard = new ApiExternalCallGuard(controller);

// 기관 호출 지점
try {
    ApiExternalResponse response = agencyCallGuard.execute(
        "AGENCY_A",
        new Callable<ApiExternalResponse>() {
            @Override
            public ApiExternalResponse call() throws Exception {
                // ↓ 기존 BXM 기관 호출을 그대로 넣는다 (PoC 의 🧪FakeExternalAgencyClient 자리)
                return bxmAgencyClient.callAgencyA(request);
            }
        }
    );
    // 정상 처리
} catch (ApiExternalCallRejectedException e) {
    // 기관이 SLOW/BLOCKED 라서 호출 자체를 안 한 경우 → 빠른 대체 응답/우회 처리
    // (예: 캐시된 값 반환, 사용자에게 "일시적으로 처리 지연" 안내 등)
} catch (Exception e) {
    // 실제 외부기관 호출이 수행됐지만 실패한 경우
}
```

> Java 1.8 익명 클래스 예시. (Lombok·람다 미사용 정책을 따름. 람다가 허용되면
> `agencyCallGuard.execute("AGENCY_A", () -> bxmAgencyClient.callAgencyA(request))` 로도 가능.)

---

# 빌드 / 테스트 / 실행

요구: **JDK 1.8**, **Maven**.

```bash
# 🔬 테스트 (7개: 정상/slow차단/failure차단/실호출안함/만료완화/동시성/기관격리)
mvn test

# ▶️ 데모 실행
mvn -q compile
java -cp target/classes com.example.apiexternal.DemoMain
```

데모는 흐름을 빨리 보기 위해 임계 시간을 짧게 튜닝한 정책을 쓴다(운영 초기값은 `ApiExternalCallPolicy.defaults()`).

## 테스트 ↔ 요구사항 매핑

| 테스트 | 검증 내용 |
|---|---|
| `test1_normalAgencyNeverBlocked` | NORMAL 기관은 반복 호출해도 BLOCKED 안 됨 |
| `test2_slowCallsLeadToBlocked` | slowRate 누적 → BLOCKED |
| `test3_failuresLeadToBlocked` | failureRate 누적 → BLOCKED |
| `test4_blockedDoesNotCallExternal` | BLOCKED 면 실제 호출 0건 + 거부 예외 |
| `test5_blockedExpiresToSlow` | 차단 만료 후 BLOCKED → SLOW 완화 |
| `test6_concurrentSameAgencyIsSafe` | 동시성: 예외/배열손상/null 없음 |
| `test7_perAgencyIsolation` | A 가 BLOCKED 여도 B 는 정상(전역 락 아님) |
