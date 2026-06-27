# Circuit Breaker 핵심 로직 인수인계 문서

> 대상: 이 코드를 처음 맡는 주니어 개발자
> 목적: **(1) 이 circuit breaker가 코드 레벨에서 정확히 어떻게 동작하는지**, **(2) 기존 방식 대비 무엇을 왜 개선했는지**를 핵심 로직 위주로 이해시키는 것
> 범위: `apiexternal-traffic-control-poc` 의 운영 코드(PRODUCTION) 중 "판단/제어 알고리즘" 부분
>
> 개념 전반과 코드 분류표는 같은 폴더의 `README.md` / `CIRCUIT_BREAKER_HANDOFF.md` 를 참고하고, 이 문서는 **실제 메서드 안에서 무슨 일이 일어나는지**를 코드 인용과 함께 파고든다.

---

## 0. 한 줄 요약

> **기관별로 최근 호출 결과(성공/실패/지연)를 JVM 로컬 메모리 슬라이딩 윈도우에 누적해 `NORMAL → SLOW → BLOCKED` 상태를 판단하고, 상태가 나쁜 기관으로 가는 "새 호출"을 확률적으로 줄이거나 전면 차단해서, 한 기관의 장애가 thread pool 전체를 무너뜨리는 것을 막는 장치.**

이름은 circuit breaker지만 실제 성격은 **기관별 신규 트래픽 제어기(traffic governor)** 에 가깝다. "에러 나면 막는다"가 아니라, "최근 품질 지표를 보고 상태를 바꾸고, 그 상태에 따라 유입을 조절한다"가 정확하다.

---

## 1. 왜 필요한가 — 막으려는 사고 시나리오

외부기관이 느려지면(예: 응답 2초), 그 기관을 호출한 thread는 응답이 올 때까지 붙잡혀 있다.

```
느린 기관 A 호출 → thread 1개가 2초간 점유
요청이 계속 들어옴 → thread pool이 A 응답 대기로 가득 참
→ 멀쩡한 기관 B, C 호출까지 빈 thread가 없어 대기
→ 기관 A 하나의 장애가 "전체 서비스 지연"으로 번짐 (장애 전파)
```

이 코드의 철학은 하나다.

> **이미 아픈 기관이면, 더 때리지 말고 빨리 실패(fast-fail)시켜서 thread를 즉시 돌려주자.**

단, 한 가지는 분명히 알아야 한다(8절에서 다시 다룸): **이 코드는 "이미 나간 호출"은 구하지 못한다.** 그건 HTTP/BXM 레벨 timeout의 몫이고, 이 코드는 "애초에 아픈 기관으로 새 호출이 덜 나가게" 하는 역할이다. 둘은 보완 관계다.

---

## 2. 핵심 파일 5개 — 읽는 순서

| 순서 | 파일 | 한 줄 역할 | 이 문서 절 |
|---|---|---|---|
| 1 | `ApiExternalCallGuard.java` | 호출부가 직접 쓰는 wrapper. **lock 구간과 IO 구간을 분리**하는 곳 | 3절 |
| 2 | `ApiExternalTrafficController.java` | 기관코드 → 상태객체 매핑(진입점/캐시) | 6절 |
| 3 | `ApiExternalHealthState.java` | **동기화의 심장부.** 허용 판단(`allowCall`)과 상태 전이(`evaluate`) | 4·5절 |
| 4 | `SlidingWindowMetrics.java` | 최근 N건만 기억하는 ring buffer | 7절 |
| 5 | `ApiExternalCallPolicy.java` | 임계치/시간값 정책(불변) | 부록 A |

이 순서대로 "호출 흐름 → 상태 저장 → 상태 판단 → 통계 계산 → 정책값"을 따라가면 자연스럽다.

---

## 3. 핵심 로직 ① — 호출 1건의 생애 (`ApiExternalCallGuard.execute`)

이 클래스의 존재 이유는 단 하나다.

> **lock을 잡는 구간(허용 판단 / 결과 기록)과 lock이 없는 구간(실제 HTTP 호출)을 시간적으로 완전히 분리한다.**

`execute()` 전체 흐름 (`ApiExternalCallGuard.java:81`):

```java
public <T> T execute(String orgCode, Callable<T> actualCall) throws Exception {

    // --- 1) 호출 직전 허용 여부 확인 (여기서 lock 을 "잠깐" 잡았다 즉시 푼다) ---
    if (!controller.allowCall(orgCode)) {
        ApiExternalLevel levelAtRejection = controller.getLevel(orgCode);
        try {
            listener.onCallRejected(orgCode, levelAtRejection, enforceMode);
        } catch (RuntimeException listenerBug) {
            // 리스너 버그가 호출 제어를 깨면 안 됨 → 격리
            System.err.println("[ApiExternal] event listener threw on rejection (ignored): " + listenerBug);
        }
        if (enforceMode) {
            throw new ApiExternalCallRejectedException(orgCode, levelAtRejection); // fast-fail
        }
        // 관측 모드: "거부했을 것"만 기록하고 호출은 그대로 진행
    }

    // --- 2) 실제 외부 호출 (★★ 이 구간에는 어떤 lock 도 잡혀 있지 않다 ★★) ---
    long start = System.nanoTime();
    try {
        T result = actualCall.call();
        controller.recordSuccess(orgCode, elapsedMillisSince(start)); // 3a) 성공 기록
        return result;
    } catch (Exception e) {
        long elapsedMillis = elapsedMillisSince(start);
        if (classifier.isAgencyFailure(e)) {
            controller.recordFailure(orgCode, elapsedMillis); // 3b) 기관 장애 → 실패 기록
        } else {
            controller.recordSuccess(orgCode, elapsedMillis); // 업무 오류 → 성공 취급
        }
        throw e; // 예외는 호출부로 그대로 전파(삼키지 않음)
    }
}
```

### 3-1. 절대 깨면 안 되는 규칙: "IO 중에는 lock을 잡지 않는다"

위 코드를 시간순으로 보면:

```
[1] allowCall(orgCode)        → state lock 잠깐 잡았다 푼다 (수 마이크로초)
[2] actualCall.call()         → lock 없음. 2초가 걸려도 lock 점유 0
[3] recordSuccess/Failure(..) → state lock 잠깐 잡았다 푼다 (수 마이크로초)
```

만약 [2]를 lock 안에서 했다면:
- 기관 응답이 2초 걸리는 동안 그 기관의 lock도 2초 점유되고
- 같은 기관으로 들어온 다른 thread들이 줄줄이 lock 대기에 빠지고
- **외부기관 장애가 그대로 내부 lock 병목으로 전이된다.**

→ 이 분리가 이 프로젝트 전체에서 **가장 중요한 단 하나의 불변조건**이다. (9절 참고)

### 3-2. 경과시간은 왜 `System.nanoTime()` 인가

`System.currentTimeMillis()`(벽시계)는 NTP 보정·서머타임 등으로 **뒤로 갈 수 있어** 경과시간이 음수가 될 수 있다. `nanoTime()`은 경과시간 전용 단조 증가 시계라 음수가 안 난다. → "걸린 시간 측정"에는 항상 `nanoTime`, "현재 시각/만료 시각 비교"에는 `currentTimeMillis`. 둘을 섞지 않는다.

### 3-3. 성공/실패 기록의 미묘한 점 — "느린 실패"도 시간을 잰다

`catch` 블록에서도 `elapsedMillis`를 먼저 계산한다(`:116`). 업무 오류(`else` 분기)라 성공으로 기록하더라도, **걸린 시간 자체는 그대로 집계**된다. 즉 "응답은 정상인데 매번 느린 기관"도 slow로 잡혀 SLOW 전이의 근거가 된다. 실패/성공 분류와 지연 측정은 독립적이다.

### 3-4. `enforceMode` — 관측 모드 (안전한 점진 도입)

- `enforceMode = true` : 거부 판정 시 실제로 `ApiExternalCallRejectedException`을 던진다(차단 적용).
- `enforceMode = false` : 거부"했을" 사실만 리스너에 기록하고 **호출은 그대로 통과**시킨다.

운영 반영 권장 절차(`ApiExternalCallGuard.java:51` 주석):
> 처음에는 `enforceMode=false`(관측 모드)로 배포해 "이 임계치였으면 언제 어떤 기관이 거부됐을지"를 카운터/로그로 1~2주 검증한 뒤 `true`로 전환한다.

→ 임계치가 과민/둔감한지 **실데이터로 검증한 뒤** 차단을 켤 수 있다. 처음부터 차단을 켜는 위험을 없앤 장치다.

---

## 4. 핵심 로직 ② — 허용 판단 (`ApiExternalHealthState.allowCall`)

"지금 이 호출을 보내도 되는가?"를 판단하는 곳. 외부 IO가 없어 항상 짧게 끝난다. 전체 코드 (`ApiExternalHealthState.java:73`):

```java
synchronized boolean allowCall() {
    long now = System.currentTimeMillis();

    // [A] BLOCKED 처리
    if (level == ApiExternalLevel.BLOCKED) {
        if (now >= blockedUntilMillis) {
            // 차단 만료 → NORMAL이 아니라 SLOW로 "한 단계만" 완화 (점진 회복)
            changeLevel(ApiExternalLevel.SLOW, policy.slowAllowRatePercent,
                    metrics.snapshot(now, policy.entryMaxAgeMillis));
            metrics.reset(); // 차단 이전의 나쁜 기록 제거 → 즉시 재차단 방지
        } else {
            return false; // 아직 차단 중 → 거부
        }
    }

    // [B] stale SLOW 자동 해제 (저빈도 기관 박제 방지)
    if (level == ApiExternalLevel.SLOW && policy.entryMaxAgeMillis > 0L) {
        long latest = metrics.latestRecordTimeMillis();
        if (latest >= 0L && now - latest > policy.entryMaxAgeMillis) {
            changeLevel(ApiExternalLevel.NORMAL, 100, metrics.snapshot(now, policy.entryMaxAgeMillis));
            metrics.reset();
        }
    }

    // [C] NORMAL → 무조건 허용
    if (level == ApiExternalLevel.NORMAL) {
        return true;
    }

    // [D] SLOW → 확률적 샘플링 허용
    return ThreadLocalRandom.current().nextInt(100) < allowRatePercent;
}
```

상태별로 4개 분기를 순서대로 본다.

### 4-1. `[C]` NORMAL — 100% 허용

가장 단순. 그냥 `true`.

### 4-2. `[D]` SLOW — 확률 기반 샘플링 허용

```java
return ThreadLocalRandom.current().nextInt(100) < allowRatePercent;
```

`allowRatePercent`가 30이면 `0~99` 난수가 30보다 작을 확률 = **30%만 통과**, 나머지 70%는 거부.

왜 큐/토큰버킷이 아니라 확률인가:
- **별도 스레드·큐·타이머 없이** 트래픽을 줄일 수 있다 (BXM 환경에서 스레드 모델 추가는 부담).
- lock 안에서 O(1)로 즉시 판정 가능 → lock 점유 시간이 극히 짧다.
- `ThreadLocalRandom`은 thread마다 독립 난수라 **동시성 경합/동기화 비용이 0**이다. (`Math.random()`이나 공유 `Random`은 내부 동기화가 있어 경합 지점이 됨.)

> 주의: 확률 방식이라 "정확히 30%"가 아니라 "기댓값 30%"다. 호출량이 적으면 편차가 크다. 정밀 비율 제어가 목적이 아니라 "유입을 대략 줄인다"가 목적임을 이해할 것.

### 4-3. `[A]` BLOCKED — 시간 기반 차단, 그리고 점진 회복

- `blockedUntilMillis` 전까지는 **무조건 `false`** (전면 차단, fast-fail).
- 차단 시간이 지나면 **NORMAL로 바로 풀지 않고 SLOW로 한 단계만 완화**한다.

이 "바로 NORMAL 금지"가 핵심이다 (`:81` 주석):
> 막 회복 중인 기관에 100% 트래픽을 다시 쏟으면 즉시 또 무너진다.

그래서 SLOW(예: 30%)로 일부만 흘려보내며 상태를 다시 관찰한다. Resilience4j의 `HALF_OPEN`(시험 호출 단계)에 해당하는 개념을, 별도 상태 없이 **"BLOCKED 만료 → SLOW probation"** 으로 단순하게 구현한 것.

그리고 완화 직후 `metrics.reset()`을 호출한다(`:88`). 이유:
> 차단 이전 윈도우에는 "전부 실패/지연" 기록이 남아 있다. 비우지 않으면 완화 직후 첫 기록 때 `evaluate()`가 그 옛 기록까지 합산해 **즉시 다시 BLOCKED**로 떨어진다. 윈도우를 비워 "새 출발"시켜야 회복 기회가 생긴다.

> ⚠️ 순서 주의: 전이 통지(`changeLevel`)를 `reset()` **전에** 한다. 이벤트에 "그 시점의 윈도우 스냅샷"(왜 차단됐었는지 근거)을 실어 보내야 하기 때문. reset 후에 통지하면 근거가 빈 윈도우(0건)로 찍힌다.

### 4-4. `[B]` stale SLOW 자동 해제 — 저빈도 기관 박제 방지

호출이 아주 뜸한 영세 기관에서 생기는 함정:
- 한참 전에 SLOW가 됐는데, 그 뒤로 호출이 거의 없다.
- 새 기록이 안 들어오니 `evaluate()`가 호출될 일도 없고, **과거 기록만으로 SLOW가 영구 박제**된다.

해결: 윈도우의 "가장 최근 기록"조차 수명(`entryMaxAgeMillis`)을 넘겼다면, 판단 근거가 전부 만료된 것이므로 NORMAL로 되돌리고 윈도우를 비운다.

> 왜 "가장 최근 기록 하나"만 보면 충분한가: ring buffer에서 가장 최근 기록이 이미 만료됐다면 나머지는 전부 그보다 더 오래된 것이므로 당연히 만료다. 그래서 `latestRecordTimeMillis()` 하나만 확인하면 전체 박제 여부를 알 수 있다.

> 왜 `latest >= 0L` 가드가 필요한가: 기록이 0건이면 `-1`이 반환된다. **`[A]`에서 BLOCKED 만료 직후 SLOW로 완화하며 `reset()`을 막 했다면 기록이 0건** → `latest == -1` → 이 분기를 안 탄다. 덕분에 4-3의 점진 회복(probation) 동작이 이 분기에 의해 즉시 무효화되지 않고 보존된다. (이 미묘한 상호작용이 `ApiExternalEntryMaxAgeTest`로 검증된다.)

---

## 5. 핵심 로직 ③ — 상태 전이 엔진 (`evaluate`)

`recordSuccess()` / `recordFailure()`는 둘 다 (1) 윈도우에 기록하고 (2) `evaluate(now)`를 호출한다. 진짜 상태 전이는 `evaluate()`에서 일어난다 (`ApiExternalHealthState.java:157`):

```java
private void evaluate(long now) {
    // [1] 차단 시간 중이면 레벨 건드리지 않음 (BLOCKED→SLOW는 시간 기준이며 allowCall이 담당)
    if (level == ApiExternalLevel.BLOCKED && now < blockedUntilMillis) {
        return;
    }

    // [2] 윈도우를 한 번에 계산한 일관된 스냅샷 (수명 만료 기록은 집계 제외)
    MetricsSnapshot snap = metrics.snapshot(now, policy.entryMaxAgeMillis);

    // [3] 표본 부족 가드: 최소 호출수 미달이면 성급히 판단하지 않음
    if (snap.getTotalCount() < policy.minimumCallCount) {
        if (level != ApiExternalLevel.BLOCKED) {
            changeLevel(ApiExternalLevel.NORMAL, 100, snap); // 데이터 부족 = 일단 정상 취급
        }
        return;
    }

    double slowRate = snap.getSlowRate();
    double failureRate = snap.getFailureRate();

    // [4] 차단 판정 (지연율 또는 실패율이 BLOCK 임계 이상)
    if (slowRate >= policy.slowRateToBlockThreshold
            || failureRate >= policy.failureRateToBlockThreshold) {
        blockedUntilMillis = now + policy.blockDurationMillis; // 만료 시각 먼저 확정
        changeLevel(ApiExternalLevel.BLOCKED, 0, snap);

    // [5] 부분허용 판정 (SLOW 임계 이상)
    } else if (slowRate >= policy.slowRateToSlowThreshold
            || failureRate >= policy.failureRateToSlowThreshold) {
        changeLevel(ApiExternalLevel.SLOW, policy.slowAllowRatePercent, snap);

    // [6] 정상 판정
    } else {
        changeLevel(ApiExternalLevel.NORMAL, 100, snap);
    }
}
```

### 판정 순서가 곧 우선순위다

1. **BLOCKED 기간 중이면 즉시 return** — 차단 중에는 기록이 들어와도 레벨을 안 바꾼다. BLOCKED 탈출은 오직 시간 만료(`allowCall`의 `[A]`)로만 일어난다. 이게 "30초 차단"을 보장하는 핵심.
2. **표본 부족(`< minimumCallCount`) → 판단 보류** — 호출 2~3건으로 "실패율 50%!"라고 차단하면 과민하다. 기본값 5건은 모여야 판단을 시작한다. 단, 이미 BLOCKED면 건드리지 않는다(차단 시간 보장).
3. **BLOCK 임계(50%) 우선 → SLOW 임계(30%) → NORMAL** — 위에서부터 검사하므로 더 나쁜 상태가 우선. 지연율과 실패율은 **OR**로 묶여 있다(둘 중 하나만 임계 넘어도 전이).

### `blockedUntilMillis`를 `changeLevel`보다 먼저 세팅하는 이유

`changeLevel`이 리스너에 전이 이벤트를 쏠 때, 그 시점에 "언제까지 차단인지"까지 일관되게 보이도록 만료 시각을 먼저 확정한다(`:185`). 순서가 바뀌면 이벤트에 차단 만료 시각이 0으로 나갈 수 있다.

### 상태 전이 다이어그램

```
                 slow/fail율 ≥ 50%
   ┌──────────────────────────────────────────┐
   │                                           ▼
NORMAL ──(≥30%)──▶ SLOW ──(≥50%)──▶ BLOCKED
   ▲                │  ▲                  │
   │   (지표 회복)   │  │   차단시간 만료    │
   └────────────────┘  └──────(SLOW로 완화 + 윈도우 reset)
   ▲                                          
   └── stale SLOW 자동 해제 (최근 기록도 수명 초과 시)
```

핵심: **BLOCKED는 절대 NORMAL로 직행하지 않는다.** 반드시 SLOW를 거친다.

---

## 6. 상태 보관과 진입점 (`ApiExternalTrafficController`)

```java
private final ConcurrentHashMap<String, ApiExternalHealthState> states = ...;

private ApiExternalHealthState stateOf(final String orgCode) {
    return states.computeIfAbsent(orgCode, code ->
        new ApiExternalHealthState(code, policy, listener));
}
```
(실제 코드는 Java 8 람다 미사용 정책 때문에 익명 `Function`으로 작성됨 — `ApiExternalTrafficController.java:68`)

- `ConcurrentHashMap`은 **"기관코드 → 상태객체" 매핑 관리에만** 쓴다. 동기화 자체는 여기서 안 하고 값 객체(`ApiExternalHealthState`)에 위임한다.
- `computeIfAbsent`는 atomic해서, 같은 기관코드로 여러 thread가 동시에 들어와도 **상태 객체가 딱 1개만** 생성된다(중복 생성으로 기록이 둘로 갈리는 사고 방지).
- `allowCall` / `recordSuccess` / `recordFailure`는 전부 `stateOf(...)`로 객체를 찾아 위임만 한다. 컨트롤러 메서드는 외부 IO가 없어 전부 짧게 끝난다.

---

## 7. 핵심 로직 ④ — 슬라이딩 윈도우 (`SlidingWindowMetrics` + `MetricsSnapshot`)

### 7-1. count-based ring buffer

"최근 몇 초"가 아니라 **"최근 N건"** 기준. 배열 3개(`success[]`, `slow[]`, `recordedAt[]`)를 원형 버퍼로 쓴다.

```java
void record(boolean callSuccess, boolean callSlow, long nowMillis) {
    success[writeIndex] = callSuccess;
    slow[writeIndex] = callSlow;
    recordedAt[writeIndex] = nowMillis;
    writeIndex = (writeIndex + 1) % capacity; // 끝에 닿으면 0으로 (가장 오래된 칸 덮어쓰기)
    if (count < capacity) count++;
}
```

`% capacity`로 인덱스를 돌려 항상 최근 N건만 유지한다. 별도 자료구조(LinkedList 등) 없이 고정 배열만 쓰므로 메모리·GC 부담이 없다.

### 7-2. `MetricsSnapshot` — 왜 "한 번에 묶어서" 반환하나 (동시성 핵심)

만약 `totalCount()`, `failureRate()`, `slowRate()`를 따로따로 getter로 노출하면:
```
thread A: total 읽음(=10) → [그 사이 thread B가 기록 갱신] → failureCount 읽음(=11)
→ "전체 10건인데 실패 11건"이라는 모순된 값을 읽을 수 있다.
```
그래서 `snapshot()`이 **lock 안에서 세 값을 한 번에 계산**해 불변 객체 하나로 반환한다(`MetricsSnapshot.java:36`). 비율도 생성자에서 미리 계산해 굳혀 둔다(0 나누기는 0으로 처리). 한 번 만들어지면 안 바뀌므로 호출부가 안심하고 쓴다.

### 7-3. `entryMaxAgeMillis` — 오래된 기록 무효화 (개선 포인트)

순수 count-based 윈도우의 약점:
- 저빈도 기관이 한참 전에 4~5건 실패 → 그 뒤 호출 거의 없음
- 다음 호출 1건만 들어와도 **과거 실패가 합산돼 과잉 차단**

해결: `snapshot()` 계산 시 `now - recordedAt[i] > maxAge`인 기록은 **집계에서 통째로 제외**한다 (`SlidingWindowMetrics.java:112`).

```java
for (int i = 0; i < count; i++) {
    if (maxAgeMillis > 0L && nowMillis - recordedAt[i] > maxAgeMillis) {
        continue; // 너무 오래된 기록은 없는 셈
    }
    validCount++;
    if (!success[i]) failureCount++;
    if (slow[i]) slowCount++;
}
```

제외된 기록은 `totalCount`에도 안 들어가므로, 유효 표본이 `minimumCallCount` 미만으로 떨어지면 `evaluate()`의 표본 부족 가드(`[3]`)에 걸려 **자연스럽게 "판단 보류 = 정상 취급"** 으로 빠진다. 즉 "최근 N건"이면서 동시에 "너무 오래된 건 무시"가 둘 다 적용된다.

### 7-4. `SlidingWindowMetrics`에 `synchronized`가 하나도 없는 이유

이 클래스는 **반드시 `ApiExternalHealthState`의 synchronized 메서드 안에서만 호출된다는 약속** 위에서 동작한다. 그래서 자체 동기화를 안 해 단순하고 빠르다. 누군가 lock 밖에서 직접 쓰면 `writeIndex`/`count`가 깨지므로, 클래스를 `public`이 아닌 **package-private**으로 막아 외부 직접 사용을 원천 차단했다. → **수정 시 이 클래스를 lock 밖에서 만지면 안 된다.**

---

## 8. 동시성 설계 — 기관별 lock 격리

설계 의도는 "기관별 독립성"이다.

- **전역 lock이 없다.** 동기화 단위는 `ApiExternalHealthState` 객체 1개 = 기관 1개.
- 그래서 lock 경합은 **같은 기관코드끼리만** 생긴다. 서로 다른 기관 = 서로 다른 객체 = 서로 다른 monitor → 경합 없음.
- `AGENCY_A`가 장애로 시끄러워도 `AGENCY_B`의 판단은 별개 lock에서 돌아간다. (`ApiExternalTrafficControllerTest.test7_perAgencyIsolation`으로 검증)

동기화 경계를 표로 정리하면:

| 구간 | lock 상태 | 근거 |
|---|---|---|
| `allowCall()` 판정 | 해당 기관 lock 잠깐 점유 | `synchronized` 메서드, IO 없음 |
| **실제 외부 호출** | **lock 없음** | `execute()`에서 lock 구간 밖에 배치 |
| `recordSuccess/Failure()` | 해당 기관 lock 잠깐 점유 | `synchronized` 메서드, IO 없음 |
| 리스너 `onLevelChanged()` | **state lock 안에서 호출됨** | → 구현이 짧아야 함 (9-5절) |

---

## 9. 절대 깨면 안 되는 불변조건 (수정 전 필독)

| # | 불변조건 | 깨뜨리면 |
|---|---|---|
| 1 | **실제 외부 호출은 lock 안에서 하지 않는다** | 외부 장애가 내부 lock 병목으로 전이 → thread pile-up |
| 2 | `SlidingWindowMetrics`는 `ApiExternalHealthState` lock 밖에서 만지지 않는다 | `writeIndex`/`count` race로 통계 깨짐 |
| 3 | `ApiExternalTrafficController`를 거래마다 `new` 하지 않는다 (싱글톤 공유) | 윈도우가 매번 비어 영원히 임계치 도달 못함 → CB가 사실상 죽음 |
| 4 | 업무 예외를 기관 장애로 분류하지 않는다 | 멀쩡한 기관이 억울하게 차단됨 |
| 5 | 리스너 구현(특히 `onLevelChanged`)에서 느린 IO를 하지 않는다 | state lock 안 호출 → 그 기관 판정 전체가 멈춤 |

### 9-3에 대한 부연 — `ApiExternalGuards`

상태는 "누적"되어야 의미가 있다. 그래서 앱 생명주기 동안 단 하나의 guard/controller를 공유하도록 `ApiExternalGuards`(싱글톤 보관소)를 둔다. **거래마다 컨트롤러를 새로 만들면 윈도우 카운트가 항상 1부터 시작해 임계치에 영원히 도달하지 못한다 = circuit breaker가 죽는다.**

### 9-4에 대한 부연 — 실패 분류 (`DefaultApiExternalFailureClassifier`)

기관 장애로 보는 것은 **통신 계층 예외만**:
`SocketTimeoutException` / `ConnectException` / `IOException` / `TimeoutException`.

반대로 인증 만료·잘못된 요청·업무 검증 오류 같은 비즈니스 예외는 **"기관이 살아서 응답한 것"** 이므로 실패로 세지 않는다(성공으로 기록). 이 분리가 없으면 업무 오류가 많은 기관을 "죽은 기관"으로 오판해 차단한다.

> 실제 BXM 적용 시 이 분류기를 **반드시 BXM 클라이언트의 예외 체계(HTTP 5xx 매핑, 표준 에러코드 등)에 맞게 교체**해야 한다. 이 분류가 정확해야 차단 판정이 정확하다. — 운영 반영 시 가장 먼저 손봐야 할 1순위.

### 9-5에 대한 부연 — 리스너 격리

`changeLevel()`과 `execute()` 모두 리스너 호출을 `try/catch (RuntimeException)`로 감싼다. 이벤트 로깅/알람 구현이 버그로 예외를 던져도:
- 상태 전이는 끝까지 완료되고
- 호출 거부 로직도 유지된다

즉 **"모니터링 실패가 보호 로직 실패로 번지지 않는다."** (`Error`는 JVM 수준 문제라 삼키지 않고 전파.) `ApiExternalCallGuardTest.testC5_misbehavingListenerDoesNotBreakCallControl`로 검증.

---

## 10. 무엇을 왜 개선했는가

### 10-0. 출발점이 된 실제 사건 — Kafka producer의 lock 대기 (`history/asis.txt` → `tobe.txt`)

이 circuit breaker의 핵심 원칙("IO 중에는 lock을 잡지 마라")이 어디서 왔는지 보여주는 실사례가 `history/` 에 있다.

**As-Is (`asis.txt`)** — `MydKafkaProducer`:
- `static` 공유 `KafkaProducer` 싱글톤 1개를 계속 재사용
- `MAX_BLOCK_MS` **기본값(60초)** 사용 → Kafka 브로커가 응답 못하면 `send()`/메타데이터 조회가 **최대 60초 블록**
- producer를 close하지 않음

**To-Be (`tobe.txt`)** — 개선:
- `MAX_BLOCK_MS = 1000` (1초)로 단축 — 주석:
  > "재기동 간 유실 발생하더라도 ApiExternal 확인 시 **Lock 대기 해소**를 우선시 함. (default 60s)"
- 호출마다 producer 생성 후 `finally`에서 `close()`

교훈: **블로킹 IO가 길게 잡히면 그걸 기다리는 thread들이 줄줄이 묶인다.** Kafka라는 특정 사례에서 얻은 이 교훈을, 이 circuit breaker는 **"외부기관 호출을 lock 밖으로 빼고, 아픈 기관은 fast-fail"** 이라는 일반 원칙으로 끌어올린 것이다.

### 10-1. 라이브러리 의존형 → 운영 제약 친화형

이전 PoC(`resilience4j-agency-poc`)는 Resilience4j의 `CircuitBreaker` + `Bulkhead` + `Retry` 조합이었다. 현재 버전은 **외부 라이브러리 없이 JVM 로컬 메모리만으로** 필요한 로직만 직접 구현한다.

이유: 실제 BXM 환경에서는 프레임워크 내부 thread pool을 건드리기 어렵고, 별도 스레드 모델 도입이 부담스럽고, Spring/Resilience4j/Redis/DB 의존 없이 붙여야 한다. → "좋은 일반해"보다 **"우리 운영환경에 실제로 붙일 수 있는 해법"**.

### 10-2. 복잡한 CB/Bulkhead/Retry → 추적 가능한 4단계

Resilience4j는 Bulkhead 거절 / CircuitBreaker OPEN / Retry / HALF_OPEN이 섞여 흐름 추적이 복잡하다. 현재 버전은 목적을 "느리거나 실패하는 기관의 신규 유입만 줄이자"로 좁혀 **허용 판단 → 실제 호출 → 결과 기록 → 상태 재평가**의 4단계로 단순화했다. 장애 대응 시 추적 포인트가 명확하다.

### 10-3 ~ 10-7. 직접 구현하며 추가한 운영 안전장치

| 개선 | 코드 위치 | 검증 테스트 |
|---|---|---|
| **업무 오류 / 기관 장애 분리** | `DefaultApiExternalFailureClassifier` | `testC1_businessErrorIsNotCountedAsFailure` |
| **관측 모드(`enforceMode`)로 안전한 점진 도입** | `ApiExternalCallGuard` | — |
| **저빈도 기관 박제 방지(`entryMaxAgeMillis`)** | `SlidingWindowMetrics.snapshot` / `allowCall [B]` | `ApiExternalEntryMaxAgeTest` |
| **BLOCKED → SLOW probation (즉시 NORMAL 금지)** | `allowCall [A]` | `ApiExternalTrafficControllerTest` |
| **운영 관측성(이벤트 분리)** | `ApiExternalEventListener` / `Logging`·`Kafka` 구현 | — |
| **리스너 버그 격리** | `changeLevel` / `execute`의 try/catch | `testC5_misbehavingListenerDoesNotBreakCallControl` |

한 문장 요약:
> Resilience4j 개념 검증 수준의 circuit breaker를, BXM 운영 제약에 맞게 직접 구현하면서 **lock/IO 분리, 실패 분류, 관측 모드, low-traffic 보정, 점진 회복, 이벤트 관측성, 기관별 동시성 격리**까지 포함한 실전형 구조로 다듬은 것.

---

## 11. 이 구조가 못 하는 것 (한계)

1. **이미 나간 호출은 못 구한다.** `actualCall.call()` 안으로 들어간 thread는 회수 불가 → HTTP/BXM 레벨 timeout이 반드시 별도로 필요하다. (timeout = 나간 호출을 끝내게 함 / 이 로직 = 새 호출이 덜 나가게 함)
2. **멀티 JVM 상태를 동기화하지 않는다.** 상태는 각 JVM 로컬 메모리라, 같은 기관이라도 pod마다 `BLOCKED`/`NORMAL`이 다를 수 있다. 전사 공통 강제 차단이 필요하면 중앙 저장소(Redis/DB) 연동을 추가해야 한다.

---

## 부록 A. 기본 정책값 (`ApiExternalCallPolicy.defaults()`)

| 항목 | 필드 | 기본값 | 의미 |
|---|---|---|---|
| 윈도우 크기 | `windowSize` | 20 | 최근 20건을 본다 |
| 최소 호출수 | `minimumCallCount` | 5 | 5건 미만이면 판단 보류 |
| 지연 기준 | `slowThresholdMillis` | 2000ms | 2초 이상이면 slow |
| 기록 수명 | `entryMaxAgeMillis` | 60000ms | 60초 지난 기록은 집계 제외 (0 이하면 제한 없음) |
| SLOW 전환 | `slowRateToSlowThreshold` / `failureRateToSlowThreshold` | 0.30 / 0.30 | 지연율 **또는** 실패율 30% |
| BLOCK 전환 | `slowRateToBlockThreshold` / `failureRateToBlockThreshold` | 0.50 / 0.50 | 지연율 **또는** 실패율 50% |
| SLOW 허용율 | `slowAllowRatePercent` | 30 | SLOW일 때 30%만 통과 |
| 차단 시간 | `blockDurationMillis` | 30000ms | 30초 차단 후 SLOW로 완화 |

> 정책값은 의미 단위 4개 객체(`SlidingWindowConfig` / `RateThreshold` ×2 / `ThrottleAction`)로 묶어 생성자에 전달하고, 내부에서 플랫 필드로 펼쳐 보관한다(BXM의 생성자 파라미터 ≤5 제약 + 사용처 코드 무수정을 동시에 만족하기 위함).

## 부록 B. 장애 분석 체크리스트

**기관이 계속 차단되는 것 같을 때**
1. `getLevel(orgCode)`로 현재 레벨 확인
2. `getSnapshot(orgCode)`로 `failureRate`/`slowRate` 확인
3. `DefaultApiExternalFailureClassifier` 분류 기준이 맞는지 (업무 오류를 실패로 세고 있지 않은지)
4. `entryMaxAgeMillis`가 너무 길어 오래된 기록이 남는지

**차단이 안 걸리는 것 같을 때**
1. 컨트롤러를 싱글톤으로 쓰는지 (`ApiExternalGuards`) — 거래마다 new 하면 윈도우가 안 쌓임
2. `minimumCallCount`가 너무 큰지
3. slow/failure threshold가 너무 느슨한지
4. 실제 통신 실패가 업무 예외로 잘못 분류되는지

**기관이 너무 오래 SLOW에 머무는 것 같을 때**
1. `entryMaxAgeMillis` 설정 확인 (stale SLOW 자동 해제가 동작하는지)
2. 호출량이 매우 적은 기관인지
3. `allowCall()`의 `[B]` 분기 조건이 맞는지

## 부록 C. 코드 읽는 추천 순서

1. `ApiExternalCallGuard.execute()` — 호출 1건의 전체 흐름과 lock/IO 분리 (3절)
2. `ApiExternalHealthState.allowCall()` — 상태별 허용 판단 (4절)
3. `ApiExternalHealthState.evaluate()` — 상태 전이 엔진 (5절)
4. `SlidingWindowMetrics` + `MetricsSnapshot` — 통계 계산과 불변성 (7절)
5. `ApiExternalCallGuardTest`, `ApiExternalEntryMaxAgeTest` — 의도를 테스트로 재확인
