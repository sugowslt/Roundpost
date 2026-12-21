# 느린 수신처가 정상 수신처의 전달에 주는 영향 측정

이 실험은 정상 수신처 B의 이벤트 접수부터 첫 HTTP 요청 도착까지 걸린 시간을 측정합니다. 같은 Worker 한 개에서 A의 응답이 즉시 돌아오는 경우와 400ms 지연되는 경우를 비교합니다. 각 회차에서 A 12건과 B 6건을 끝까지 확인합니다.

변경 후 Worker는 HTTP를 보내기 직전에 한 건만 선점하고, 작업이 준비된 구독을 돌아가며 처리합니다. `roundpost.worker.batch-size`는 한 폴링에서 처리할 최대 건수입니다.

## 전후 비교

1. 변경 전과 변경 후 소스에서 각각 `bootJar`를 빌드합니다. 변경 전 기준 커밋은 `ba440544`입니다. 각 JAR를 다른 경로에 보관합니다.
2. 저장소 루트에서 실험 전용 PostgreSQL을 시작합니다. 실험 스크립트가 사용하는 DB 이름과 계정은 Compose 설정에서 읽고 컨테이너와 볼륨은 매번 새로 만듭니다. 명령 예시는 PowerShell과 Docker Compose v2 기준입니다.

   ```powershell
   $db = (docker compose -f compose.yaml config --format json | ConvertFrom-Json).services.postgres.environment
   $name = "roundpost-isolation-$([guid]::NewGuid().ToString('N').Substring(0,8))"
   docker run -d --name $name -p 127.0.0.1:15432:5432 `
       -e "POSTGRES_DB=$($db.POSTGRES_DB)" -e "POSTGRES_USER=$($db.POSTGRES_USER)" -e "POSTGRES_PASSWORD=$($db.POSTGRES_PASSWORD)" `
       --mount "type=volume,source=$name-data,target=/var/lib/postgresql/data" postgres:17-alpine
   docker exec $name pg_isready -U $db.POSTGRES_USER -d $db.POSTGRES_DB
   ```

3. `pg_isready`가 연결을 받을 수 있다고 표시하면 저장소 루트에서 아래 명령을 실행합니다. 먼저 `$baselineJar`와 `$candidateJar`에 1단계에서 보관한 JAR 경로를 지정합니다. Java 17과 Node.js, Python이 필요합니다. 앱과 수신기는 각각 루프백 포트 18220, 18221, 18222를 사용합니다.

   ```powershell
   node demo/run-recipient-isolation.mjs --baseline $baselineJar --candidate $candidateJar `
       --database-container $name --output $env:TEMP | Tee-Object isolation-results.jsonl
   ```

4. 결과에서 `round: 0`인 예열을 제외합니다. `condition`별 `bP95Ms` 다섯 값의 중앙값과 범위를 비교합니다. 이 값은 API 응답의 `acceptedAt`과 로컬 수신기가 기록한 요청 도착 시각의 차이입니다. 회차당 B가 6건이라 최근접 순위 방식의 p95는 그 회차의 최댓값입니다. `aCompleted`, `bCompleted`, `errors`로 양쪽 작업 결과를 확인합니다. `claimQueries`는 해당 회차에 관찰된 선점 쿼리 호출 수입니다.

5. 강제 종료 후 복구를 검증하려면 아래 명령을 실행합니다. 전달을 받은 수신기를 유지한 채 Worker를 강제 종료하고 재시작합니다. 같은 전달 ID가 다시 도착하고, lease 만료 뒤에 완료 이력 한 건이 기록되는지 확인합니다.

   ```powershell
   node demo/run-recipient-isolation.mjs --baseline $baselineJar --candidate $candidateJar --crash-only `
       --database-container $name --output $env:TEMP
   docker stop $name
   ```

## 2·4워커 전후 비교

단일 워커 비교와 같은 실행 파일을 사용합니다. 기준은 `ba44054422beefe441c162a3fe2d01842e7727a1`, 수신처 격리 구현은 `c3639866c3d379fb23b3a6fa4e4551376174a876`입니다. 두 커밋을 `git archive`로 별도 디렉터리에 풀고 `bootJar`를 빌드하면 현재 체크아웃에서 실행 중인 작업을 보존할 수 있습니다.

실험 조건은 아래 명령에서 확인합니다. 기본 실행은 2·4워커 각각에서 두 버전과 A 정상·400ms 지연을 조합한 8개 조건을 비교합니다. 각 조건을 5회 측정하므로 조건당 B 예정 표본은 200건입니다. 각 버전 블록에서 별도 PostgreSQL 스키마를 만들고, A 정상 조건으로 한 차례 예열합니다. 홀수 회차와 짝수 회차에서 버전, 워커 수, A 조건 순서를 교대합니다.

```powershell
node demo/run-recipient-isolation.mjs --multi-worker --plan-only
```

각 회차는 동일한 API 인스턴스에서 A 80건을 최대 8개 요청씩 접수합니다. B 40건은 A 접수 시작 1,250ms 뒤부터 100ms 간격으로 순서대로 요청합니다. A 접수가 첫 B 예정 시각을 넘기거나 B 제출이 예정 시각보다 50ms 넘게 늦으면 JSONL에 표시합니다. 워커는 JVM당 HTTP 전송을 한 번에 1개 수행합니다. JVM마다 최대 힙 512MiB, 가용 프로세서 2개, DB 연결 4개를 설정합니다. 같은 워커 수에서 선점 한도 20개, 폴링 간격 1초, HTTP 타임아웃 5초, lease 30초를 공유합니다.

위 2단계처럼 루프백 15432에 전용 PostgreSQL을 시작합니다. 준비된 로컬 이미지를 사용할 때 `docker run`에 `--pull=never`를 지정합니다. 이 모드는 기존 수신기 포트 18221·18222와 앱 포트 18220·18223·18224·18225를 사용합니다. 두 JAR와 전용 컨테이너 이름을 지정한 뒤 저장소 루트에서 실행합니다.

```powershell
node demo/run-recipient-isolation.mjs --multi-worker --baseline $baselineJar --candidate $candidateJar `
    --database-container $name --output $outputDir | Tee-Object $resultFile
```

- B p95는 API의 `acceptedAt`에서 로컬 B 수신기의 첫 요청 도착까지의 밀리초입니다. 수신 로그를 첫 HTTP 시도의 대용으로 사용합니다. DB와 수신기 시도 건수가 일치하고 전달 ID가 맞는 요청만 분모에 포함합니다. 같은 전달의 재시도는 p95에 한 번만 반영합니다. `b.accepted`, `b.firstAttemptSamples`, `bPlanned`에서 실제 접수, 지연 표본, 예정 표본 수를 각각 확인합니다.
- 마지막 접수 건까지 DB의 종료 상태를 추적합니다. 마지막 제출부터 최대 180초까지 조회합니다. 미도착, 실패·데드레터, 미완료, 중복 시도, 성공 완료를 수신처별로 기록합니다. 수집이 불완전한 조건도 비교 결과에 남습니다. 회차가 빠지거나 제출 조건을 충족하지 못하면 종료 코드 `2`를 반환합니다.
- `claimQueriesPerSucceededDelivery`는 측정 구간에 모든 워커가 기록한 선점 쿼리 수를 A와 B의 성공 완료 건수 합으로 나눈 값입니다. 빈 조회와 실패한 조회도 분자에 포함합니다. `bP95Ms`는 조건의 표본을 합한 최근접 순위 p95입니다. `bRoundP95Ms`는 회차별 p95의 중앙값과 범위를 기록합니다. 마지막 JSON 행의 `multi-worker-comparison`에서 8개 조건을 비교합니다.

```powershell
$matrix = (Get-Content -LiteralPath $resultFile | ForEach-Object { ConvertFrom-Json -InputObject $_ } |
    Where-Object type -eq 'multi-worker-comparison').comparison
$matrix | Format-Table workers, artifact, condition, observedRounds, bPlanned, `
    @{ Label='B samples'; Expression={$_.b.firstAttemptSamples} }, bP95Ms, claimQueriesPerSucceededDelivery
```

같은 수신기로 종료 복구를 검증하려면 `--multi-worker --crash-only`를 함께 지정합니다. 각 버전의 2·4워커 환경에서 첫 요청을 보낸 JVM을 종료합니다. 살아 있는 워커가 lease 만료 후 같은 전달 ID를 다시 보내고 DB에 성공 이력 한 건을 남기는지 확인합니다. 측정과 종료 복구가 끝나면 이 실험용 컨테이너만 `docker stop $name`으로 정지합니다.

### 2·4워커 실측 결과

2026-12-11에 Windows 호스트와 전용 PostgreSQL 17에서 측정했습니다. 8개 조건을 각각 5회 실행했습니다. 조건마다 B의 최초 HTTP 시도를 200건 모두 관측했습니다. 아래 p95는 API의 접수 시각부터 수신기의 최초 도착 시각까지입니다. 수신기 도착 시각을 최초 발신 시각의 대용으로 썼으며, 재시도는 p95에 중복 반영하지 않았습니다.

| 워커 | 구현 | A 응답 지연 | B p95 (ms) | 선점 쿼리 (합계) | 전체 성공 건당 선점 쿼리 |
| ---: | --- | --- | ---: | ---: | ---: |
| 2 | 기준 | 빠름 | 1,556 | 56 | 0.093 |
| 2 | 기준 | 400ms | 17,714 | 30 | 0.050 |
| 2 | 격리 | 빠름 | 941 | 632 | 1.053 |
| 2 | 격리 | 400ms | 5,363 | 600 | 1.000 |
| 4 | 기준 | 빠름 | 818 | 109 | 0.182 |
| 4 | 기준 | 400ms | 8,486 | 47 | 0.078 |
| 4 | 격리 | 빠름 | 897 | 696 | 1.160 |
| 4 | 격리 | 400ms | 1,369 | 620 | 1.033 |

조건마다 B는 접수 기준 200/200건, 예정 기준 200/200건 성공했습니다. A와 B를 합치면 조건마다 두 기준 모두 600/600건, 전체 4,800/4,800건 성공했습니다. 누락, 실패, 재시도, 중복 시도, 실패한 선점 쿼리는 모두 0건이었습니다.

A가 400ms 지연됐을 때 B p95는 2워커에서 17.714초 → 5.363초, 4워커에서 8.486초 → 1.369초로 줄었습니다. 반대로 A가 빠른 4워커 조건에서는 818ms → 897ms로 늘었습니다. 지연 조건에서도 선점 쿼리는 늘었으므로, 이 결과는 빠른 전달처의 대기 시간을 줄이는 대신 DB 선점 비용이 증가한 것으로 읽어야 합니다.

워커 종료 검증은 실측과 따로 실행했습니다. 첫 HTTP 요청의 응답을 보류한 상태에서 해당 JVM을 종료하고, 남은 워커를 lease 만료 전에 띄웠습니다. 2·4워커의 기준·격리 4개 조합에서 모두 lease 만료 후 같은 전달 ID를 회수했습니다. 수신기에는 최초 미완료 요청과 재전송이 각각 한 번 도착했고, DB에는 성공 이력이 한 건만 기록됐습니다.
