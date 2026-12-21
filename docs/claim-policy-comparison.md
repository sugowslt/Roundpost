# 웹훅 선점량과 수신처 순서를 따로 바꿔 본 결과

[기존 실험](recipient-isolation.md)은 일괄 선점과 단건 순환 선점을 비교했습니다. B가 빨라진 이유를 구분하려고 같은 JAR에서 한 번에 가져오는 건수만 줄인 경우를 추가했습니다. 이 실험의 일괄 선점은 과거 버전 전체를 재현한 것이 아닙니다.

- 일괄: 준비된 작업을 시간순으로 최대 20건 선점한 뒤 차례로 전송합니다.
- 단건: 같은 순서로 전송 직전에 한 건만 선점합니다.
- 단건 순환: 한 건을 보낸 뒤에는 해당 워커가 직전에 고른 구독의 다음 구독부터 찾습니다. 첫 선점은 시간순입니다.

워커 4개에 JVM당 HTTP 전송 1개, DB 풀 4개, 폴링 1초, 선점 기한 30초, 요청 제한 5초를 적용했습니다. A에 80건을 동시성 8로 넣고, 시작 1.25초 뒤부터 B에 100ms 간격으로 40건을 넣었습니다. A만 즉시 응답과 400ms 지연으로 나눴습니다. 각 회차마다 먼저 실행할 방식을 바꾸고 두 조건의 실행 순서를 뒤집었습니다. 방식·회차별로 새 스키마와 JVM을 쓰고 즉시 응답 1회로 준비한 뒤 5회분을 집계했습니다.

B의 대기는 API의 `acceptedAt`부터 로컬 수신기가 첫 요청을 받은 시각까지입니다. 송신 시작 시각의 근삿값이며 응답 시간은 포함하지 않습니다. 전체 p95는 회차별 p95의 평균이 아니라 조건별 200건을 합쳐 구했습니다. 선점 쿼리에는 빈 조회도 포함하며, 분모는 A와 B의 전송 성공 건수입니다.

| A 응답 | 선점 | B p95(ms) | 회차별 p95 중앙값(최소~최대), ms | A 성공 | B 성공 | 선점 쿼리 | 성공 건당 쿼리 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 즉시 | 일괄 | 824 | 698 (407~924) | 400/400 | 200/200 | 111 | 0.185 |
| 즉시 | 단건 | 928 | 928 (658~954) | 400/400 | 200/200 | 680 | 1.133 |
| 즉시 | 단건 순환 | 886 | 733 (639~949) | 400/400 | 200/200 | 695 | 1.158 |
| 400ms | 일괄 | 8409 | 8409 (7879~8570) | 400/400 | 200/200 | 39 | 0.065 |
| 400ms | 단건 | 8438 | 8438 (8061~8481) | 400/400 | 200/200 | 619 | 1.032 |
| 400ms | 단건 순환 | 1308 | 1294 (1242~1417) | 400/400 | 200/200 | 620 | 1.033 |

본측정 30회에서 3,600건이 모두 성공했습니다. 첫 요청 관측 누락, 중복 시도, 선점 실패, 투입 시각 위반은 없었습니다. 준비 실행 15회 중 2회는 B 투입이 50ms 넘게 늦었습니다. 준비 실행은 결과와 관계없이 모두 집계에서 제외했습니다.

A가 느릴 때 단건 선점만으로는 B의 대기가 줄지 않았습니다. 순환 방식을 적용하자 B의 p95가 단건보다 7.130초 줄었습니다. 두 방식의 쿼리 수는 619회와 620회로 비슷했지만, 일괄 선점은 39회면 충분했습니다. A가 즉시 응답할 때는 오히려 일괄 방식의 p95가 가장 짧았습니다. 두 구독이 모두 밀리는 상황이나 더 많은 수신처에서도 같은 차이가 날지는 확인하지 않았습니다.

## 쿼리 한 번의 비용

[실행계획 스크립트](../demo/explain-claim.mjs)는 [실제 SQL](../src/main/kotlin/com/sugowslt/roundpost/delivery/DeliveryQueue.kt)에 값을 넣고 PostgreSQL 17에서 `EXPLAIN (ANALYZE, BUFFERS)`를 실행합니다. 인덱스를 복사한 임시 테이블에 즉시 전송 가능한 A 80건과 B 40건을 만들고 매번 롤백했습니다. 방식별로 한 번 예열한 뒤 순서를 바꿔 9회 측정했습니다.

| 선점 | 반환 행 | 실행 시간 중앙값(최소~최대), ms | 중앙값 실행의 local hit 블록 |
| --- | ---: | ---: | ---: |
| 일괄 | 20 | 0.362 (0.345~0.463) | 251 |
| 단건 | 1 | 0.251 (0.213~0.509) | 21 |
| 단건 순환 | 1 | 0.219 (0.205~0.248) | 19 |

일괄과 단건은 후보를 찾을 때 전송 테이블 120행을 순차 조회했습니다. 순환은 직전 구독이 A일 때 구독 ID·시각·ID 인덱스로 B 한 건을 찾았습니다. 이후 조인에는 여전히 순차 조회가 있었습니다. 블록 수는 디스크 읽기 횟수가 아닙니다. 한 세션에서 JDBC 왕복과 워커 간 잠금 경합을 제외한 값이므로 전송 처리량으로 환산할 수 없습니다.

## 재현 방법

Java 17, Node.js 22 이상, Python 3, Docker가 필요합니다. 아래는 PowerShell 예시입니다. 기존 DB와 같은 포트나 컨테이너 이름을 쓰고 있다면 먼저 해당 환경을 확인하세요. 측정에는 기존 데이터가 없는 전용 PostgreSQL만 사용합니다. 임시 DB는 종료하면 사라지므로 실행계획을 먼저 확인하세요.

```powershell
git worktree add --detach ../roundpost-claim-lab HEAD
Set-Location ../roundpost-claim-lab
git apply --check demo/claim-policies.patch
git apply demo/claim-policies.patch
.\gradlew.bat bootJar --no-daemon --max-workers=2
node --test demo/recipient-isolation-results.test.mjs
$jar = "build/libs/roundpost-0.0.1-SNAPSHOT.jar"
node demo/run-recipient-isolation.mjs --multi-worker --policy-jar $jar --plan-only
# 로컬에 postgres:17-alpine 이미지가 있을 때 실행
docker run --name roundpost-claim-check --rm -d --pull=never --tmpfs /var/lib/postgresql/data:rw,size=1g -e POSTGRES_USER=hook_relay -e POSTGRES_PASSWORD=hook_relay -e POSTGRES_DB=hook_relay -p 127.0.0.1:15432:5432 postgres:17-alpine
docker exec roundpost-claim-check pg_isready -U hook_relay -d hook_relay
# DB가 준비된 뒤 실행
node demo/run-recipient-isolation.mjs --multi-worker --policy-jar $jar --database-container roundpost-claim-check
# 첫 출력의 runDirectory 아래 trials.jsonl에서 schema 값을 하나 복사
$schema = Read-Host "schema"
node demo/explain-claim.mjs --schema $schema
docker stop roundpost-claim-check
```

`trials.jsonl`에는 계획, 준비 실행(round 0), 본측정, 마지막 비교표가 차례로 남습니다. 계획한 B 요청의 발송 시작이 50ms 넘게 늦거나 A 투입이 B 시작 시각을 넘기면 해당 회차를 표시합니다. 집계에서 임의로 빼지 않습니다. `invalidRounds`뿐 아니라 성공·실패·미완료 건수와 `firstAttemptSamples`도 확인하세요. CI는 패치 적용 가능 여부, 실행계획 스크립트 문법, 실험 설정과 집계 로직을 확인합니다. 시간 측정은 CI에서 하지 않습니다.
