# 기관 외부호출 제어 상태 모니터링 (Kafka + ELK)

```
Java 앱(KafkaDemoMain) ──레벨 전이 이벤트──▶ Kafka(apiexternal-state)
        ▲                                          │
   호출 제어 로직                                   ▼
                                   Logstash ──▶ Elasticsearch ──▶ Kibana
```

상태가 **바뀔 때마다** 1건의 이벤트가 Kafka로 흐르고, Logstash가 ES에 **(pod, 기관)별 현재 상태 1건**으로 upsert합니다. Kibana에서 현재 SLOW/BLOCKED 기관을 준실시간으로 봅니다.

---

## 1. 인프라 기동

```bash
cd infra
docker compose up -d
```

기동 확인 (모두 떠야 함: zookeeper, kafka, elasticsearch, logstash, kibana):

```bash
docker compose ps
curl -s http://localhost:9200/_cluster/health | grep status   # ES 헬스
```

> ES가 안 뜨면 Docker Desktop 메모리를 4GB 이상으로 올리세요. (ES 512m + Logstash 256m + Kibana)

## 2. 라이브 트래픽 생성 (별도 터미널, 프로젝트 모듈에서)

```bash
cd apiexternal-traffic-control-poc
mvn -q compile exec:java
```

4개 기관에 트래픽이 흐릅니다:
- `AGENCY_A` → 계속 NORMAL
- `AGENCY_B` → 계속 SLOW(300ms) → SLOW/BLOCKED 오실레이션
- `AGENCY_C` → 계속 ERROR(타임아웃) → BLOCKED 오실레이션
- `AGENCY_D` → ~15초 주기로 장애↔정상 (NORMAL→BLOCKED→SLOW→NORMAL 회복 사이클)

콘솔에 `[ApiExternal] level changed: ...` 와 `[ApiExternalEvent] key=... payload=...` 가 찍히면 Kafka로 가고 있는 겁니다. Ctrl+C로 종료.

## 3. Kibana에서 보기  →  http://localhost:5601

1. **Stack Management → Data Views → Create data view**
   - Name/Index pattern: `apiexternal-state`
   - Timestamp field: `@timestamp`
2. **Discover** 로 이동, 좌측에서 data view `apiexternal-state` 선택
3. 현재 제어 중인 기관만 보려면 검색창(KQL)에:
   ```
   toLevel : ("SLOW" or "BLOCKED")
   ```
4. 컬럼 추가: `orgCode`, `toLevel`, `podId`, `@timestamp`

ES에는 (pod, 기관)당 문서가 **1개**라, 이 화면이 곧 "지금 이 순간 각 기관의 상태"입니다. 상태가 바뀌면 해당 문서가 갱신됩니다. (자동 새로고침: 우상단 시간범위 옆 새로고침 주기를 5s로)

### Kibana 없이 ES로 바로 확인

```bash
# 현재 SLOW/BLOCKED 인 기관 목록
curl -s 'http://localhost:9200/apiexternal-state/_search?pretty' \
  -H 'Content-Type: application/json' -d '{
    "query": { "terms": { "toLevel.keyword": ["SLOW","BLOCKED"] } },
    "sort":  [ { "@timestamp": "desc" } ]
  }'
```

## 4. 정리

```bash
cd infra
docker compose down -v     # -v: ES 데이터/볼륨까지 삭제
```

---

## 참고

- **이력 전체를 쌓고 싶다면**: `logstash/pipeline/apiexternal.conf` 에서 `document_id => "%{podId}_%{orgCode}"` 줄을 지우면 전이 이벤트마다 새 문서가 쌓입니다(현재 상태판 대신 전이 타임라인).
- **운영 적용**: 데모는 `KafkaDemoMain` 이 자체 Producer를 만들지만, 운영에서는 공용 `KafkaProducer` 를 `KafkaProducerEventPublisher(producer, topic)` 로 주입하고, `ApiExternalGuards.LISTENER` 를 `KafkaApiExternalEventListener` 로 교체하세요. 호출 제어 핵심 클래스는 변경 없습니다.
- **보안**: 이 compose는 ES 보안 비활성·평문 Kafka로, 로컬 데모 전용입니다. 운영망에 그대로 쓰지 마세요.
