# Roundpost

[![CI](https://github.com/sugowslt/Roundpost/actions/workflows/ci.yml/badge.svg)](https://github.com/sugowslt/Roundpost/actions/workflows/ci.yml)
![Kotlin](https://img.shields.io/badge/Kotlin-253249?logo=kotlin&logoColor=B7A1FF)
![Spring Boot](https://img.shields.io/badge/Spring_Boot-253249?logo=springboot&logoColor=90D65B)
![PostgreSQL](https://img.shields.io/badge/PostgreSQL-253249?logo=postgresql&logoColor=8BC3F0)

Roundpost는 이벤트를 한 번 접수하면 구독한 수신처마다 웹훅을 보내는 Kotlin·Spring Boot 서비스입니다. 접수 API가 PostgreSQL에 전송 작업을 저장하고 워커는 전송 직전에 한 건씩 가져옵니다. 이때 구독을 번갈아 선택합니다.

<picture>
  <source media="(max-width: 680px)" srcset="docs/images/overview-mobile.svg">
  <img src="docs/images/overview.svg" alt="워커 4개, A 응답 400ms 지연 시 B 대기시간 p95: 일괄 8.409초, 시간순 단건 8.438초, 단건 순환 1.308초">
</picture>

[B의 지연 원인](#한-건씩만-가져오면-충분할까) · [동작 흐름](#동작-흐름) · [로컬 시연](#로컬-시연) · [API 예시](#api-예시) · [수신처 격리 실험](docs/recipient-isolation.md)

| 상황 | Roundpost의 동작 |
| --- | --- |
| 같은 이벤트가 다시 들어옴 | `Idempotency-Key`를 확인하고 전달 작업을 중복 생성하지 않습니다. |
| 수신처가 늦거나 일시적으로 실패함 | 전송할 작업이 있는 구독을 순환합니다. 일시적인 실패는 재시도 시각을 따로 지정합니다. |
| 전송 중 워커가 종료됨 | 선점 기간이 지나면 다른 워커가 회수합니다. 같은 전달이 두 번 도착할 수 있어 수신처의 중복 처리가 필요합니다. |

> [!NOTE]
> [기존 버전과의 비교](docs/recipient-isolation.md)에서는 로컬 PostgreSQL과 워커 2개·4개로 총 8개 조건을 시험했습니다. 전송 4,800건이 모두 성공했습니다. 워커를 강제로 종료한 별도 복구 실험도 4개 조합에서 통과했습니다.

## 동작 흐름

```mermaid
flowchart TD
    Operator["운영자"] --> Sub["SubscriptionService · 수신 주소 검사"]
    Sub --> Subs[("구독과 이벤트 유형")]
    Sender["발신 서비스"] -->|이벤트와 멱등키| Controller["EventController"]
    Controller --> Intake["EventIntakeService"]
    Subs --> Intake
    Intake -->|한 트랜잭션| Store[("PostgreSQL · 이벤트와 구독별 전송 작업")]
    Store -->|"SKIP LOCKED · 한 건 선점"| Queue["DeliveryQueue"]
    Queue --> Worker["WebhookDeliveryWorker"]
    Worker --> HTTP["서명한 HTTP 요청"]
    HTTP --> Receiver["수신처"]
    Receiver -->|응답| Result["전송 결과 · 재시도 정책"]
    HTTP -->|시간 초과| Result
    Result -->|"선점 토큰 확인 후 기록"| Store
    Worker --> Metrics["전송 지표 · Prometheus"]
    Operator -->|실패 건 재전송| Store

    classDef api fill:#DBEAFE,stroke:#3976C9,color:#153565
    class Sub,Controller,Intake,Worker api
    classDef store fill:#EDE9FE,stroke:#8961CE,color:#452278
    class Subs,Store store
    classDef event fill:#FEF3C7,stroke:#C28B21,color:#703B09
    class Queue,HTTP,Result event
    classDef ok fill:#D1FAE5,stroke:#18966D,color:#064F3B
    class Metrics ok
    classDef edge fill:#F1F5F9,stroke:#8392A6,color:#24364D
    class Operator,Sender,Receiver edge
```

주문 완료 이벤트를 재고 시스템 A와 알림 서비스 B에 전달한다고 가정합니다. [접수 API](src/main/kotlin/com/sugowslt/roundpost/event/EventIntakeService.kt)는 한 번의 요청으로 두 작업을 만듭니다. `202 Accepted`는 접수 성공입니다. 수신처마다 처리 속도와 실패 여부가 다르므로 [워커](src/main/kotlin/com/sugowslt/roundpost/delivery/WebhookDeliveryWorker.kt)가 각각의 결과를 기록합니다.

## 한 건씩만 가져오면 충분할까?

재고 시스템 A만 느리게 했는데 알림 서비스 B의 첫 요청까지 늦어졌습니다. 한 워커가 여러 건을 미리 선점하면 A의 응답을 기다리는 동안 그 뒤의 B 작업을 다른 워커가 가져갈 수 없습니다.

전송 직전에 한 건씩만 가져와도 앞에 A 작업이 몰려 있으면 모든 워커가 A부터 처리합니다. 한 번에 몇 건을 가져오는지와 어느 구독을 먼저 고르는지 중 무엇이 B를 지연시키는지 확인했습니다.

[같은 빌드에서 세 방식](docs/claim-policy-comparison.md)을 비교했습니다. 로컬에서 워커 4개로 매회 A 80건과 B 40건을 넣고 각 조건을 5회 반복했습니다. B의 대기시간은 접수부터 수신기가 첫 HTTP 요청을 받을 때까지입니다. 응답 시간은 제외하고 조건별 200건을 합쳐 p95를 구했습니다.

| 선점 방식 | A 즉시 응답 시 B p95 | A 400ms 지연 시 B p95 | 지연 조건의 선점 쿼리 |
| --- | ---: | ---: | ---: |
| 최대 20건 일괄 | 0.824초 | 8.409초 | 39회 |
| 시간순 한 건 | 0.928초 | 8.438초 | 619회 |
| 구독 순환 한 건 | 0.886초 | 1.308초 | 620회 |

6개 조건에서 각각 A 400건과 B 200건, 총 3,600건을 모두 전송했습니다. A가 느릴 때 시간순 단건은 일괄 선점보다 B의 대기를 줄이지 못했습니다. 구독을 번갈아 선택하자 시간순 단건보다 B의 p95가 7.130초 줄었습니다. 이때 선점 쿼리는 619회에서 620회로 늘었습니다.

일괄 선점은 39회만 조회했고 A가 즉시 응답할 때 B의 p95도 가장 짧았습니다. 여기서는 DB 조회를 줄이는 것보다 한 수신처의 지연이 다른 수신처로 번지는 일을 막는 쪽을 택했습니다. [선점 쿼리](src/main/kotlin/com/sugowslt/roundpost/delivery/DeliveryQueue.kt)는 워커마다 직전에 보낸 구독의 다음 구독부터 찾습니다.

### 워커가 한 개일 때

워커가 하나라면 A의 응답을 기다리는 동안 B에 보낼 수 없습니다. 아래는 두 구독에 보낼 작업이 있을 때 한 워커가 번갈아 전송하는 순서입니다.

```mermaid
sequenceDiagram
    participant Worker as 단일 Worker
    participant Queue as PostgreSQL 큐
    participant A as 느린 수신처 A
    participant B as 정상 수신처 B

    rect rgba(245, 158, 11, 0.13)
        Worker->>Queue: A 작업 1건 선점
        Worker->>A: HTTP 요청
        Note over Queue,B: A의 응답을 기다리는 동안 B 작업이 준비됨
        A-->>Worker: 응답
        Worker->>Queue: A의 시도 결과 기록
    end
    rect rgba(16, 185, 129, 0.13)
        Worker->>Queue: B 작업 1건 선점
        Worker->>B: 첫 HTTP 요청
        B-->>Worker: 응답
        Worker->>Queue: B의 시도 결과 기록
    end
```

## 워커가 결과를 기록하지 못하면

Roundpost는 누락을 피하기 위해 같은 전달 ID로 웹훅을 다시 보낼 수 있습니다(at-least-once). 수신처가 요청을 처리한 직후 워커가 종료되면 DB에는 성공 기록이 남지 않을 수 있습니다. 선점 기한이 끝나면 다른 워커가 전송을 이어받습니다. 이전 워커는 현재 선점 토큰이 없어 결과를 바꿀 수 없습니다. 수신처는 전달 ID로 중복을 구분해야 합니다.

## 재시도와 운영 권한

- 워커는 `FOR UPDATE SKIP LOCKED`로 작업을 선점합니다. 선점 기한(lease)이 지나면 다른 워커가 작업을 회수할 수 있습니다.

- timeout, `408`, `429`, `5xx`는 재시도하고 나머지 `4xx`는 영구 실패로 분류합니다.
- 최대 시도 횟수를 넘긴 작업은 Dead Letter 상태로 옮깁니다.
- `FAILED`와 `DEAD_LETTER`만 수동 재전송할 수 있습니다. 기존 전달 ID·시도 횟수·이력은 유지하고 대기열에 다시 넣습니다.
- 전달 목록·상세 조회와 수동 재전송은 32자 이상의 운영자 Bearer 토큰이 있어야 요청할 수 있습니다.
- 조회 응답에는 payload, endpoint URL, 서명 비밀값을 포함하지 않습니다.

- 웹훅 요청은 HMAC-SHA256으로 서명합니다.
- SSRF를 막기 위해 기본 설정에서는 HTTPS와 공개 주소만 웹훅 수신처로 허용합니다.

## 기술 구성

- Kotlin 2.2.21, Java 17
- Spring Boot 4.0.3, Gradle
- PostgreSQL, Flyway
- Spring MVC, Spring Security, JPA
- Java HttpClient
- Micrometer, Prometheus scrape endpoint
- Docker Compose, Prometheus, Grafana
- Testcontainers
- WireMock
- k6

작업 선점·재시도·복구에 PostgreSQL을 사용합니다. Redis나 Kafka는 사용하지 않습니다.

## 운영 지표

- `roundpost.delivery.claimed`: 워커가 선점한 전달 작업 수
- `roundpost.delivery.claim`: 선점 SQL 실행 횟수와 소요 시간
- `roundpost.delivery.queue.depth`: 마지막으로 조회에 성공한 대기열의 상태별 작업 수
- `roundpost.delivery.queue.snapshot.last.success.timestamp`: 마지막으로 유효한 작업 수를 조회한 시각(Unix 초)
- `roundpost.delivery.queue.snapshot.failures`: 대기열 조회·검증에 실패한 누적 횟수
- `roundpost.delivery.processing`: 결과별 처리 횟수와 소요 시간

작업 대기열은 `claimable`, `scheduled`, `leased`, `stalled` 네 상태로 나눕니다. `claimable`에는 바로 선점할 수 있는 작업과 lease가 만료된 작업이 포함됩니다. `stalled`는 `PROCESSING` 상태인데 lease가 없는 비정상 작업입니다. 5초마다 PostgreSQL을 한 번 조회해 Gauge를 갱신하므로 Prometheus scrape 요청이 DB 쿼리를 직접 실행하지 않습니다.

대기열 조회에 실패해도 마지막 작업 수와 조회 시각은 그대로 남습니다. 첫 조회에 성공하기 전에는 두 값이 모두 0이므로 작업 수만 보고 대기열이 비었다고 판단할 수 없습니다.

아래 PromQL은 최근 15초 안에 조회에 성공한 인스턴스만 골라 상태별 최댓값을 구합니다. 모두 오래된 값이면 0이 아니라 결과가 없습니다. 15초는 로컬 조회 주기(5초)를 기준으로 든 예시이며, 기존 Grafana 그래프에는 이 필터를 적용하지 않았습니다.

```promql
max by (state) (
  roundpost_delivery_queue_depth{job="roundpost"}
  and on (job, instance)
  (roundpost_delivery_queue_snapshot_last_success_timestamp_seconds{job="roundpost"} > time() - 15)
)
```

워커가 전달 요청을 처리하는 동안 Gauge 갱신이 밀리지 않도록 Spring 스케줄러에 스레드 2개를 할당했습니다. Prometheus에는 전체 애플리케이션 대상 중단, lease 없는 처리 작업, 선점 쿼리 실패를 감지하는 경보 규칙을 등록했습니다. 로컬 Compose에는 Alertmanager를 연결하지 않아 경보 상태만 확인할 수 있고 외부 알림은 전송하지 않습니다.

여러 애플리케이션 인스턴스가 같은 DB를 보면 각 인스턴스가 전역 작업 수를 동일하게 노출할 수 있습니다. Grafana의 작업 대기열 그래프는 인스턴스별 값을 더하지 않고 상태별 최댓값을 사용합니다. 처리 결과는 `succeeded`, `retry_scheduled`, `failed`, `dead_letter`, `lease_lost`, `processing_error`로 구분하며 전달 ID, 구독 ID, endpoint URL처럼 계속 늘어날 수 있는 값은 태그에서 제외했습니다.

지표는 `/actuator/metrics`에서 확인할 수 있고 Prometheus scrape 형식은 `/actuator/prometheus`에서 제공합니다. 로컬 Docker Compose 환경에서는 Prometheus가 5초마다 수집하며 Grafana의 `Roundpost Overview` 대시보드에서 작업 대기열, 선점 시간, 전달 결과를 확인할 수 있습니다.

## 로컬 시연

Docker Desktop을 실행한 뒤 PowerShell에서 아래 명령을 사용합니다.

```powershell
.\demo\run-demo.ps1
```

스크립트는 애플리케이션·PostgreSQL·웹훅 수신기·Prometheus·Grafana를 기동하고 구독 등록부터 실제 전달 성공까지 확인합니다. 완료 후 Grafana는 [http://127.0.0.1:3000/d/roundpost-overview](http://127.0.0.1:3000/d/roundpost-overview)에서 볼 수 있습니다.

실패한 전달의 수동 재전송은 별도 스크립트로 확인합니다. 첫 요청을 `400`으로 실패시킨 뒤 재전송 API를 호출하고, 두 번째 요청이 `204`로 끝나는지와 시도 이력 `FAILED,SUCCEEDED`를 검사합니다.

```powershell
.\demo\run-redelivery-demo.ps1
```

스크립트의 기본 운영자 토큰은 Compose 전용 공개 시연값입니다. 다른 값을 시험하려면 Compose의 `ROUNDPOST_OPERATOR_TOKEN`과 스크립트의 `-OperatorToken` 인자를 같은 32자 이상 값으로 바꿉니다.

워커 강제 종료 후 복구는 아래 스크립트로 확인합니다. 첫 요청을 수신기가 보류한 상태에서 애플리케이션만 `SIGKILL`로 종료하고, 재기동한 워커가 lease 만료 후 같은 전달 ID를 다시 보내는지 검사합니다.

```powershell
.\demo\run-crash-recovery-demo.ps1
```

작업 대기열 변화는 수신 응답을 250ms 늦추고 고유 이벤트 100건을 접수하는 스크립트로 확인합니다. PostgreSQL 상태와 Prometheus Gauge를 함께 표본화하고 이벤트·전달·시도 이력 건수가 모두 일치하는지 검사합니다.

```powershell
.\demo\run-backlog-observability-demo.ps1
```

워커의 HTTP 전송 처리량은 실행 주기를 1시간으로 늘린 상태에서 고유 이벤트 500건을 적재한 뒤 기본 배치 크기와 실행 주기로 다시 시작해 3회 측정합니다. 매회 이벤트·전달·시도 이력·수신 요청이 모두 500건인지 확인합니다.

```powershell
.\demo\run-worker-throughput-demo.ps1
```

워커 수에 따른 확장은 대기열 500건·1,000건과 워커 1개·2개·4개 조합을 각각 3회 측정합니다. API 애플리케이션의 워커를 끄고 Compose 프로필의 워커만 확장해 모든 인스턴스가 같은 PostgreSQL 작업 큐를 처리하도록 고정합니다.

```powershell
.\demo\run-worker-scaling-demo.ps1
```

```powershell
docker compose down
```

로컬 시연 환경에서만 HTTP와 사설 웹훅 대상을 명시적으로 허용합니다. 기본 애플리케이션 설정은 HTTPS와 공개 주소만 허용합니다. 세부 실행 방법과 데이터 초기화는 [Docker Compose 로컬 시연](docs/demo.md)에 정리했습니다.

## API 예시

구독을 등록하면 웹훅 요청 검증에 사용할 서명 비밀값이 응답에 포함됩니다.

```bash
curl -X POST http://localhost:8080/api/v1/subscriptions \
  -H "Content-Type: application/json" \
  -d '{
    "name": "order receiver",
    "endpointUrl": "https://hooks.example.com/events",
    "eventTypes": ["order.created", "order.cancelled"]
  }'
```

이벤트 접수 API는 JSON 본문과 멱등키를 받아 대상 구독 수만큼 전달 작업을 만듭니다.

```bash
curl -X POST http://localhost:8080/api/v1/events/order.created \
  -H "Content-Type: application/json" \
  -H "Idempotency-Key: order-20260911-1" \
  -d '{"orderId": 1001}'
```

같은 멱등키와 같은 요청을 다시 보내면 기존 이벤트 ID를 반환하고 `Idempotency-Replayed: true` 헤더를 붙입니다. 같은 키로 다른 이벤트 유형이나 본문을 보내면 `409 Conflict`로 처리합니다.

운영자는 상태별 전달 목록에서 전달 ID를 찾고 상세 응답에서 시도 이력을 확인할 수 있습니다. 목록은 기본 30건, 최대 100건이며 응답의 `nextCursor`로 다음 페이지를 조회합니다.

```bash
curl "http://localhost:8080/api/v1/deliveries?status=DEAD_LETTER&limit=30" \
  -H "Authorization: Bearer $ROUNDPOST_OPERATOR_TOKEN"

curl http://localhost:8080/api/v1/deliveries/{deliveryId} \
  -H "Authorization: Bearer $ROUNDPOST_OPERATOR_TOKEN"
```

실패가 확정된 전달은 전달 ID로 다시 요청할 수 있습니다. 접수된 작업은 `202 Accepted`와 `PENDING` 상태를 반환하고 워커가 비동기로 처리합니다. 이미 대기·처리 중이거나 성공한 전달은 `409 Conflict`, 없는 전달은 `404 Not Found`로 응답합니다.

```bash
curl -X POST http://localhost:8080/api/v1/deliveries/{deliveryId}/redeliveries \
  -H "Authorization: Bearer $ROUNDPOST_OPERATOR_TOKEN"
```

토큰 누락, 잘못된 형식, 불일치는 모두 `401 Unauthorized`로 응답합니다. 기본 설정에는 토큰값이 없으며 `ROUNDPOST_OPERATOR_TOKEN`이 32자보다 짧으면 애플리케이션이 시작되지 않습니다. Compose에 적힌 `local-demo-operator-token-not-secret`은 loopback 시연 전용이므로 다른 환경에서 사용하지 않습니다.

## 검증 현황

[테스트 실행 기록](docs/test-execution-log.md) · [수신처 격리 실험](docs/recipient-isolation.md) · [선점 방식 비교](docs/claim-policy-comparison.md)

아래는 로컬에서 접수 API와 워커 전송을 따로 측정한 결과입니다. 운영 용량이나 경보 임계값을 산정한 실험은 아닙니다.

| 날짜 및 실험 | 조건 | 결과 |
| --- | --- | --- |
| 2026-09-12 [이벤트 접수](docs/load-test.md) | 초당 50건, 60초, 워커 HTTP 전송 제외 | 3,001건 접수, 이벤트마다 전달 작업 1건을 저장해 DB 건수 일치. p50 13.77ms, p95 28.20ms, p99 49.73ms. 오류와 dropped iteration 없음 |
| 2026-09-13 [대기열 적체](docs/backlog-observability.md) | 워커 1개, 수신 응답을 250ms 지연 | 100건을 1.86초 동안 접수해 34.08초 안에 완료. PostgreSQL과 Prometheus의 `claimable` 최댓값 모두 80건 |
| 2026-09-15 [전송 처리량](docs/worker-throughput.md) | 워커 1개, 지연 없는 수신기, 500건씩 3회, 배치 20건, 실행 간격 1초 | 첫 시도 시작부터 마지막 시도 완료까지 평균 28.026초. 평균 17.84건/초, 범위 17.79~17.88건/초. 매회 이벤트·전달·시도·수신 각 500건, 실패 없음 |
| 2026-09-15 [워커 확장](docs/worker-scaling.md) | 대기열 500건과 1,000건, 워커 1개·2개·4개, 조건별 3회 | 워커 4개에서 각각 평균 60.95건/초와 65.12건/초. 1개 대비 3.46배와 3.73배. 선점 실패와 중복 처리 없음 |

## 문서

- [PostgreSQL 작업 큐를 먼저 사용하는 이유](docs/adr/0001-postgresql-delivery-queue.md)
- [Webhook 전달을 at-least-once로 복구하는 이유](docs/adr/0002-at-least-once-delivery.md)
- [전달 운영 API를 Bearer 토큰으로 보호하는 이유](docs/adr/0003-operator-bearer-token.md)
- [전달 조회와 재전송](docs/delivery-operations.md)
- [구현 순서와 완료 기준](docs/roadmap.md)
- [테스트 실행 기록](docs/test-execution-log.md)
- [Docker Compose 로컬 시연](docs/demo.md)

## 참고 기준

- [GitHub Webhook 권장사항](https://docs.github.com/en/webhooks/using-webhooks/best-practices-for-using-webhooks)
- [GitHub REST Webhook delivery API](https://docs.github.com/en/rest/repos/webhooks)
- [OWASP SSRF Prevention Cheat Sheet](https://cheatsheetseries.owasp.org/cheatsheets/Server_Side_Request_Forgery_Prevention_Cheat_Sheet.html)
- [PostgreSQL `SKIP LOCKED`](https://www.postgresql.org/docs/17/sql-select.html)
