# Argos 테스트 설계

| 항목 | 내용 |
|---|---|
| 문서 번호 | 18 |
| 문서 버전 | 0.1 (초안) |
| 작성일 | 2026-10-23 |
| 상태 | 설계 검토 중 |
| 만족시키는 요구 | D-01~D-26, N-01~N-30, SEC 자동 검증 항목 전부, 03 문서 2·3·4장 전부, S-01~S-18(수락), O-Q02·O-Q03·O-S05, P-1~P-6 |
| 의존 문서 | 01 제품 기획 v0.3, 02 아키텍처 v0.2, 03 완성 기준 v0.2, 05 벤치마크 v0.2, 06 보안 요구 v0.1, 10 에이전트, 11 프로토콜, 12 서버, 13 저장소, 15 UI, 19 저장소·빌드·릴리스 |
| 이 문서에 의존하는 문서 | 04 작업 지시서(WO 수락 기준의 테스트 ID), 19 저장소·빌드·릴리스(태스크·러너·아티팩트), 03 완성 기준(증빙 방법) |

## 1. 목적과 범위

이 문서는 03 문서의 모든 완성 기준이 **어떤 테스트가 어떻게 증명하는지**를 정한다. Claude Code가 WO를 받았을 때 테스트를 새로 발명하지 않고, 여기 정의된 하네스·픽스처·ID 규약 위에서 테스트를 추가하기만 하면 되는 수준을 목표로 한다. 외부 기여 PR도 같은 하네스로 검증된다(O-Q02).

범위: 테스트 계층·주기·환경, ID 규약, 샘플 앱, 에이전트 하네스, 호환성 매트릭스, 오버헤드 벤치, 서버 부하 생성기, 저장소 PoC 하네스, 정확성·카오스·장시간·보안·E2E 테스트, 사람 수락 체크리스트, 테스트 데이터·플레이키·커버리지, 요구 ↔ 테스트 대응표.

범위 밖: 각 모듈 내부의 단위 테스트 케이스 목록(해당 설계 문서와 WO가 정한다), CI 워크플로 YAML(19 문서).

## 2. 테스트 계층 모델

### 2.1 계층과 실행 주기

| 계층 | 대상 | 도구 | Gradle/pnpm 태스크 | 실행 주기 | 환경 | 시간 예산 |
|---|---|---|---|---|---|---|
| 단위 | Advice 로직, SQL 정규화, 큐·상한, 설정 파서, 전파, 마스킹, 지문, 알림 상태 머신, 소스 선택 규칙 | JUnit 5, AssertJ, Vitest | `test`, `pnpm test` | 매 커밋(PR) | GitHub-hosted | ≤ 5분 |
| 변환 검증 | 변환 클래스 베이스라인, `onError`·`ClassCircularityError` 0, ASM 검증, Unsafe 참조, ArchUnit Advice 규칙, SPDX·셰이딩·SBOM 존재 | ByteBuddy Listener, ASM, ArchUnit, `check-shading.sh` | `verifyAgentJar`(agent-dist), `archTest` | 매 커밋 | GitHub-hosted | ≤ 4분 |
| 통합(경량) | 에이전트 ↔ 가짜 수집 서버, 샘플 앱 1종(shop-boot3 × JDK 17), 서버 ↔ Testcontainers ClickHouse·PostgreSQL, 마이그레이션 두 경로, 정합 D-03·D-12·D-13, 알림 상태 전이 | JUnit 5, Testcontainers, agent-testing 하네스 | `integrationTest` | 매 커밋 | GitHub-hosted | ≤ 12분 |
| 계약 | OpenAPI 스펙 린트·호환 diff·`x-argos-role` 누락, 권한 매트릭스 생성 테스트, WS 프레임 스키마, 웹훅 페이로드 스키마, 설정 키 스냅샷 | Spectral, openapi-diff, JUnit 5 | `contractTest` | 매 커밋 | GitHub-hosted | ≤ 3분 |
| 보안(빠른) | 토큰 수명주기, 세션·CSRF·WS, 하드 캡, 마스킹, 상한 5종, SSRF, 헤더·CSP, PII 시드 grep(PR `security-light`는 `-Psecurity.pii.requests=2000`, nightly·릴리스 게이트는 기본 1만 요청 = N-10c 문언, ADR-0010 C-250 (2)) | JUnit 5, Testcontainers, Playwright 훅 | `securityTest` | 매 커밋 | GitHub-hosted | ≤ 8분 |
| E2E | 화면별 핵심 시나리오, 05 §2 필수 요소, XSS 전역 훅, CSP 0, 딥링크 5항, 실시간 재접속 | Playwright | `pnpm e2e` | 매 커밋(샤딩 4) | GitHub-hosted | ≤ 10분 |
| 매트릭스 | 유효 조합표 × 가상 스레드 on/off, JDK 25 deny, JDBC 9종, 독립 Tomcat 재배포 50회, 공존 | 컨테이너, agent-testing | `matrixTest` | nightly(main·release push, 수동 트리거), `needs-matrix` PR은 신뢰 브랜치로 가져와 실행 | **사내 self-hosted만** | ≤ 4시간 |
| 성능 | 7.3 오버헤드 프로토콜, 서버 5,000 TPS 1시간, 저장소 리플레이 | k6, 가짜 에이전트, jcmd, NMT | `benchTest`, `serverLoadTest`, `storageBench` | 주 1회 + 릴리스 전 + 핵심 경로 PR(수동) | 사내 self-hosted(부하기 분리) | ≤ 3시간(벤치) / ≤ 2시간(서버) / ≤ 6시간(저장소 전체 규모) |
| 장시간 | 72시간 soak | 하네스 + 수집 스크립트 | `soakTest` | 릴리스 전(Gate 1·2) | 사내 self-hosted | 72시간 |
| 카오스 | 서버 중단·지연·손실·5xx·디스크 풀·DNS·TLS·instance_id 재부여·ClickHouse 다운 | toxiproxy, docker | `chaosTest` | 릴리스 전 + 수집 경로 변경 PR(수동) | 사내 self-hosted | ≤ 3시간 |
| 보안(릴리스) | ZAP 인증 활성 스캔 + API 스캔, SBOM 전체 재스캔, 침투 체크리스트(사람) | ZAP, Trivy/Grype | `zapScan`(스크립트) | 릴리스 전(Gate 1.5·2) | 사내 self-hosted | ≤ 2시간 + 사람 |
| 수락 | S-01~S-18 체크리스트 | 사람 + 데모 프로파일 | - | WO REVIEW·Gate | 사람 | WO당 ≤ 15분 |
| 운영 중 | 야간 정합 검사(D-14), 자기 메트릭 알림 | 서버 ops 역할 | - | 매일 | 운영 서버 | - |

### 2.2 Gradle 태스크 분리 (DSN-18-02)

| 태스크 | 소스 세트 | 포함 | 제외 조건 |
|---|---|---|---|
| `test` | `src/test` | 단위 | 네트워크·컨테이너 금지. 1초 넘는 테스트는 `@Tag("slow")`로 `integrationTest`로 이동 |
| `integrationTest` | `src/integrationTest` | Testcontainers, 가짜 수집 서버, 샘플 앱 1종 | `@Tag("integration")` |
| `contractTest` | `src/contractTest`(server) | OpenAPI·스키마·권한 매트릭스 생성 | |
| `securityTest` | `src/securityTest`(server·agent-testing·ui e2e 태그 `@security`) | SEC 자동 항목 | PII 시드는 매 커밋(PR `security-light`) 2,000 요청, nightly·릴리스 전은 1만 요청(C-250 (2)) |
| `matrixTest` | `agent-testing/src/matrixTest` | `-Pmatrix.combo=<id>` 또는 전체 | self-hosted 라벨이 없으면 skip + 경고 |
| `benchTest`, `serverLoadTest`, `storageBench`, `soakTest`, `chaosTest` | `test/*` 별도 Gradle 서브프로젝트 | 스크립트 + Java 러너 | `-Pbench.machine-profile` 필수 |
| `verifyAgentJar` | agent-dist | 셰이딩·Unsafe·SPDX·SBOM·버전 매니페스트·major 52 | `shadowJar` 뒤 자동 |
| `archTest` | 각 모듈 | ArchUnit 규칙 | `check`에 포함 |

`./gradlew check`는 `test`, `archTest`, `contractTest`, `verifyAgentJar`를 포함한다. `integrationTest`·`securityTest`는 CI가 별도 잡으로 병렬 실행한다.

### 2.3 실행 환경과 격리 (O-S05)

| 환경 | 실행 대상 | 트리거 | 제약 |
|---|---|---|---|
| GitHub-hosted(ubuntu-latest, 4코어) | 매 커밋 계층 전부 | PR(포크 포함), push | Docker 가능. 사내 자원·비밀값 접근 없음 |
| 사내 self-hosted `argos-matrix`(16코어/64GB) | 매트릭스, 카오스, ZAP | main·release push, `workflow_dispatch` | 포크 PR 금지. `pull_request_target` 미사용 |
| 사내 self-hosted `argos-bench-app`(8코어/16GB, 격리) + `argos-bench-load`(부하기) | 오버헤드 벤치, soak | 주간 cron, 수동 | 두 머신 같은 L2, governor performance 고정 |
| 사내 self-hosted `argos-storage`(8코어/16GB/1TB NVMe) | 저장소 PoC 전체 규모, 서버 부하 | 수동 | ClickHouse 전용 |
| 사내 DB 호스트 | Oracle·Tibero·Altibase·CUBRID·DB2 | 매트릭스에서 환경변수로 연결 | 미설정 시 해당 조합 skip + "미검증" |

### 2.4 시간 예산 합계

PR 게이트 전체 ≤ 25분(병렬 잡 중 가장 긴 것 기준). nightly ≤ 4시간. 주간 성능 ≤ 6시간. 릴리스 전 게이트는 soak 72시간을 포함해 4일 안에 끝나도록 병렬 배치한다(19 문서).

## 3. 테스트 ID 규약 (DSN-18-01)

| 접두 | 영역 | 예 |
|---|---|---|
| `T-AG-nnn` | 에이전트 단위·통합(계측·코어·전송) | T-AG-031 JDBC 중첩 제거 |
| `T-SV-nnn` | 서버 단위·통합(수집·알림·명령·관리) | T-SV-010 WAL 선기록 후 ack |
| `T-ST-nnn` | 저장소(스키마·롤업·마이그레이션·PoC) | T-ST-014 백분위 값 오차 |
| `T-API-nnn` | API 계약 | T-API-003 소스 선택 규칙 |
| `T-UI-nnn` | UI 단위·컴포넌트 | T-UI-021 XLog 좌표 변환 |
| `T-E2E-nnn` | Playwright | T-E2E-040 딥링크 로그인 복귀 |
| `T-ACC-nn` | 정확성, D-nn과 번호 일치 | T-ACC-13 중복 0·누락 0 |
| `T-NFR-nn` | 비기능, N-nn과 번호 일치(N-10a~d는 T-NFR-10a~d) | T-NFR-01 상대 CPU |
| `T-SEC-nn` | 보안, SEC-nn과 번호 일치 | T-SEC-23 하드 캡 |
| `T-MX-nnn` | 매트릭스 조합 | T-MX-017 boot3×JDK21×VT |
| `T-CH-nnn` | 카오스 | T-CH-004 디스크 풀 |
| `T-SOAK-nnn` | 장시간 | T-SOAK-001 72h 힙 기울기 |
| `T-BLD-nnn` | 빌드·패키징 검증 | T-BLD-002 셰이딩 클래스 목록 |
| `T-ACPT-nn` | 사람 수락, S-nn과 번호 일치 | T-ACPT-07 에이전트 도입 |

규칙: 테스트 메서드·spec 이름에 ID를 접두한다(`@DisplayName("T-AG-031 …")`, `test('T-E2E-040 …')`). 요구 ID는 JUnit `@Tag("req:D-24")`, Playwright `test.info().annotations`로 붙인다. CI는 태그에서 요구 ↔ 테스트 대응표(16장)를 생성해 `build/reports/traceability.md`로 남기고, 16장과 diff가 나면 실패한다. 삭제된 ID는 재사용하지 않는다.

## 4. 샘플 앱 세트 (`sample-apps/`)

### 4.1 목록 (DSN-18-03)

| 앱 | 스택 | JDK | 용도 |
|---|---|---|---|
| `shop-boot2` | Spring Boot 2.7, Framework 5.3, javax Servlet 4.0, Tomcat 9, JPA(Hibernate 5), HikariCP, RestTemplate, Apache HC4, OkHttp 3 | 8(빌드), 8·11·17·21 실행 | 레거시 조합 |
| `shop-boot3` | Boot 3.x, Framework 6.x, jakarta 6, Tomcat 10.1, JPA(Hibernate 6), HikariCP, RestTemplate, WebClient(Reactor Netty), Apache HC5, OkHttp 4, Java 11 HttpClient | 17(빌드), 17·21·25 실행 | 기준 앱. 매 커밋 통합·벤치·E2E 데이터 |
| `shop-boot4` | Boot 4.x, Framework 7.x, jakarta 6.1, Tomcat 11 | 21(빌드), 17·21·25 실행 | 최신 조합 |
| `shop-heavy` | shop-boot3 + Spring Cloud·Hibernate 전 모듈·Jackson 모듈·QueryDSL 등 의존성 200 jar 이상, 클래스 3만 이상 | 17 | N-04·N-27 기동 비용 |
| `shop-batch` | Boot 3.x + `@Scheduled` 3종(고정·cron·오래 걸리는 작업) + Quartz Job 2종 + Spring Batch Job(Tasklet Step 1, Chunk Step 1, 청크 5,000) + 공유 DataSource | 17·21 | F-A24, D-20, S-09 |
| `shop-war-javax` | 같은 코드의 WAR, 독립 Tomcat 9 | 8·11·17·21 | 재배포 누수, 컨텍스트 경로 접두(F-A36) |
| `shop-war-jakarta` | WAR, 독립 Tomcat 10.1/11 | 17·21·25 | 동일. 멀티 웹앱(2개 배포) |
| `ext-stub` | 외부 호출 대상 스텁(HTTP): 정상·지연(ms 파라미터)·타임아웃(응답 없음)·연결 거부·5xx·리다이렉트 | 17 | 외부 호출 분류, SSRF 테스트 대상 |

세 shop 앱은 **같은 엔드포인트 카탈로그**를 구현한다(공유 모듈 `sample-apps/common`). 설정은 환경변수로: `SAMPLE_DB=h2|postgres|mysql|…`(Testcontainers JDBC URL 주입), `SAMPLE_VT=true`(Boot 3.2+ `spring.threads.virtual.enabled`), `SAMPLE_ROUTING_DS=true`(AbstractRoutingDataSource + TransactionAwareDataSourceProxy + 드라이버 래퍼 중첩), `SAMPLE_POOL=hikari|tomcat|dbcp2`.

### 4.2 공통 엔드포인트 카탈로그

| 경로 | 동작 | 검증 목적 |
|---|---|---|
| `GET /api/orders/{id}` | SQL 1건(PreparedStatement) + 응답 | 기본 트랜잭션, 서비스 이름 패턴 |
| `GET /api/orders?page=` | SQL 3건, fetch 100행 | sql_count, fetch_ms·rows |
| `GET /api/orders/{id}/items` | N+1(SQL 1 + 20) | 반복 step 접기, S-03 |
| `GET /api/pay/{id}` | ext-stub 호출 1회(클라이언트 종류는 `?client=hurl|hc4|hc5|okhttp|jdk11|webclient|resttemplate`, 앱이 지원하는 목록은 `/api/runtime`의 `clients`) | HTTP step, 전파 헤더(나가는 `traceparent`의 parent-id = 호출자 트랜잭션 자신의 span id, 외부 호출 step은 span이 아님, ADR-0010 C-223 (2)), F-A33 |
| `GET /api/pay/{id}?timeout=1` / `?refuse=1` / `?status=500` / `?redirect=1` | 외부 호출 실패 3종 + 리다이렉트 | 원인 기준 분류(C-223 (3)): 연결·응답을 가리지 않고 시간 초과는 TIMEOUT, 거부·도달 불가는 CONNECT_FAIL, 5xx는 HTTP_5XX. 리다이렉트는 실패 아님 |
| `GET /api/slow?ms=300` | `Thread.sleep` 또는 SQL `pg_sleep` | 느림 임계, 자동 스택 캡처 |
| `GET /api/error-500` | 미처리 `IllegalStateException("order 42 not found for kim@example.test")` | D-21, 에러 그룹, 메시지 마스킹 |
| `GET /api/send-error` | `response.sendError(503)` | D-21 |
| `GET /api/forward` | `RequestDispatcher.forward("/api/orders/1")` | D-04 FORWARD |
| `GET /api/not-found-x` | 404(핸들러 없음) | 폴백 서비스 이름, `/error` 미생성 |
| `GET /api/async/deferred` | `DeferredResult` 200ms | Servlet async 수명 |
| `GET /api/async/callable` | `Callable` | 동일 |
| `GET /api/async/executor` | `@Async` + `CompletableFuture.supplyAsync` + 병렬 스트림 + `ScheduledThreadPoolExecutor` | F-A07 전파, 허용목록, remove()·cancel() 보존 |
| `GET /api/sse` | SseEmitter 3이벤트 후 종료 | F-A34 첫 flush 종료 |
| `GET /api/stream` | `StreamingResponseBody` 3줄(줄마다 flush, 20ms 간격, 쓰기는 MVC async 실행기) | 스트리밍 응답 수명(ADR-0010 C-162 (3)·C-256 (2)) |
| `GET /api/any`, `POST /api/any` | 메서드 조건 없는 `@RequestMapping`(응답에 메서드 이름) | 메서드별 서비스 이름(C-162 (3)·C-256 (2)) |
| `GET /api/jsp-forward` (WAR 앱만) | `RequestDispatcher.forward` → WAR의 JSP(Jasper 첫 요청 컴파일) | D-04 FORWARD 실제 JSP(T-AG-012j, C-162 (2)·C-256 (2)). jar 앱은 skip |
| `GET /ws/echo` | WebSocket 업그레이드 | F-A34 101 종료 |
| `GET /api/pool/exhaust?hold=5000` | 커넥션 maxPoolSize+1개를 5초 점유 | DBC 대기 step, S-10, 풀 메트릭 |
| `POST /api/tx/commit` / `rollback` | 트랜잭션 커밋·롤백 | COMMIT/ROLLBACK step |
| `GET /api/stmt?q=` | `Statement.executeQuery`(리터럴 인라인) | 정규화·PII 미전송(SEC-35) |
| `GET /api/batch-insert` | `addBatch`×50 + `executeBatch` | 배치 step |
| `GET /api/user?id=` + 헤더 `X-User-Id` | 세션 속성·헤더 user id | SEC-32 모드 |
| `GET /actuator/health`, `/favicon.ico`, `/static/app.js` | 노이즈 | F-A23 제외 |
| `OPTIONS /api/orders` | preflight | 제외 |
| `GET /api/threads/dump-me` | 현재 스레드 10초 블로킹 | 스레드 덤프·단일 스택 매칭 |
| `GET /api/mdc-log` | 로그 1줄 출력(`?clear`·`?async`) | F-A20 MDC 주입. Log4j 2는 garbage-free 컨텍스트 맵에서 판정(기본 맵은 frozen이라 상관 키가 들어가지 않음, ADR-0010 C-237 (1)). `mdc:<key>` user_id는 이벤트 생성 시점에 읽기 전용으로 읽고 없으면 `reason="mdc_absent"`(C-237 (4)) |
| `GET /api/version` | 버전 태그 노출 | F-A21 |
| `GET /seed/*` | 4.3 PII·XSS 시드 | 보안 |
| (shop-batch) `POST /batch/run/{job}` | Job을 HTTP 요청 스레드에서 끝까지 실행 | 10 §6.8대로 그 HTTP 트랜잭션의 METHOD step(BATCH 아님, ADR-0010 C-237 (2)) |
| (shop-batch) `POST /batch/run/{job}?detached=true` + `GET /batch/executions/{id|last}?awaitMs=` | 앱이 만든 평범한 `Thread`에서 Job 실행(202 즉시 응답) | kind=BATCH(C-237 (2)) |

### 4.3 PII·XSS 시드 엔드포인트 (DSN-18-09)

모든 시드 값은 **센티널 부분 문자열 `ARGOS_SEED`**를 포함해 저장소 전체를 한 번의 `LIKE '%ARGOS_SEED%'`로 훑을 수 있게 한다.

| 시드 | 값 | 심는 위치(엔드포인트) |
|---|---|---|
| 이메일 | `ARGOS_SEED.kim@example.test` | 쿼리스트링 `?email=`, 바인드 파라미터, Statement 리터럴, 예외 메시지, 헤더 `X-Contact` |
| 휴대전화 | `010-ARGOS_SEED-0001`(패턴 테스트용 별도 `010-9999-0001`도) | 쿼리스트링·바인드는 `010-ARGOS_SEED-0001`, 예외 메시지는 실제 모양의 고정 센티널 `010-9999-0001`(ADR-0010 C-250 (1)) |
| 주민번호 형태 | `990101-1ARGOS_SEED` + 패턴용 `990101-1234567` | 바인드, Statement 리터럴 |
| 카드번호 형태 | `4111-1111-ARGOS_SEED` + `4111111111111111` | 바인드는 `4111-1111-ARGOS_SEED`, 예외 메시지는 Luhn 유효 고정 센티널 `4111111111111111`(C-250 (1)) |
| 사용자 식별자 | `user-ARGOS_SEED-42` | 헤더 `X-User-Id`, 세션 속성 |
| IP | 요청 소켓 + `X-Forwarded-For: 203.0.113.ARGOS_SEED`(스푸핑) | XFF 헤더 |
| 비밀값 | 환경변수 `DB_PASSWORD=ARGOS_SEED_pw`, `AWS_SECRET_ACCESS_KEY=ARGOS_SEEDAKIA…`, `ARGOS_TOKEN`, `JAVA_TOOL_OPTIONS=-Dsecret=ARGOS_SEED` | 앱 프로세스 환경(환경 덤프 테스트) |
| 토큰 형태 | `eyJhbGciOi.ARGOS_SEED.sig`, `AKIAARGOSSEED0000001` | 환경변수 값, 헤더 |
| 한글·이스케이프 리터럴 | `'홍길동ARGOS_SEED'`, `'O''Brien ARGOS_SEED'`, `$$ARGOS_SEED$$` | Statement 리터럴(정규화 PII 케이스) |
| XSS | `<img src=x onerror="window.__xss=1">`, `"><svg/onload=window.__xss=1>`, `javascript:window.__xss=1`, `<script>window.__xss=1</script>` | 서비스 경로 세그먼트(`/seed/xss/<payload>`), 쿼리스트링(whitelist 모드), 헤더 값, user id, SQL 리터럴·바인드, 예외 메시지, 스레드 이름(커스텀 실행기), 외부 호출 경로(ext-stub), 배치 작업명 |
| CSV 수식 | `=HYPERLINK("http://x","ARGOS_SEED")`, `+cmd|' /C calc'!A0`, `-1+1`, `@SUM(1)` | 서비스 이름, SQL 리터럴, user id |

예외 메시지의 휴대전화·카드 시드(ADR-0010 C-250 (1)): 06 SEC-36·02 분류표대로 예외 메시지는 정규식 마스킹(이메일·국내 휴대전화·주민번호·Luhn 카드·IPv4)만 하므로, `ARGOS_SEED`가 든 값은 휴대전화·카드 모양이 아니라 일반 문자열이 되어 마스커를 시험하지 못한다. 그래서 예외 메시지에는 실제 모양의 고정 센티널(`010-9999-0001`, Luhn 유효 `4111111111111111`)을 쓰고, 쿼리스트링·바인드의 `ARGOS_SEED` 시드는 그대로 둔다(통째로 제거·마스킹되는 위치). 누출 검사 목록(`Seeds.LEAK_SENTINELS`)은 `ARGOS_SEED`·`ARGOSSEED`(ADR-0004 C-44)와 숫자 센티널 `010-9999-0001`·`990101-1234567`·`4111111111111111`이다.

시드 트래픽 생성기 `test/seed/seed-traffic.sh`가 모든 시드 엔드포인트를 N회 호출한다. 보안 테스트는 이후 ClickHouse·PostgreSQL·에이전트 로그·서버 로그·알림 Mock 수신함·CSV 출력에서 누출 검사 목록의 값이 어느 위치에서든 0건임을 단언한다(단, `masked`·`off` 기본 설정에서. `full`·`plain`을 켠 테스트는 반대로 존재를 단언). 같은 실행의 양성 대조로, 시드 앱의 `error_groups.message_pattern`에 휴대전화·카드 예외 시드가 마스킹 표지(`<phone>`·`<card>`)와 함께 실제로 있음을 단언한다(시드가 도착했고 마스킹됐다는 증거, T-NFR-10c).

### 4.4 구성과 패키징

- 각 앱은 fat jar와 Dockerfile(`eclipse-temurin:<jdk>-jre`)을 가진다. 매트릭스는 `JDK_IMAGE` 빌드 인자로 JDK를 바꾼다.
- `SAMPLE_VT=true`면 Boot 3.2+에서 가상 스레드 실행기를 켜고, 앱이 `/api/runtime`에 `virtualThreads: true`를 노출한다.
- `SAMPLE_ROUTING_DS=true`면 `AbstractRoutingDataSource → TransactionAwareDataSourceProxy → HikariDataSource → 드라이버`의 4단 래퍼. JDBC 중첩 제거(D-24)의 핵심 픽스처.
- `SAMPLE_CUSTOM_EXECUTOR=true`면 `ThreadPoolExecutor` 서브클래스에 스레드 이름 `seed-ARGOS_SEED-%d`를 붙여 스레드 이름 시드를 만든다.
- 모든 앱은 `-Dsample.fixed-clock=2026-01-15T00:00:00Z`로 비즈니스 시각을 고정할 수 있다(E2E 데이터 결정성). 에이전트 타임스탬프는 고정하지 않는다(D-02 테스트는 실제 시계 오프셋 주입으로).
- 라이선스: 샘플 앱 의존성(MySQL Connector/J 등)은 배포물이 아니므로 허용 목록 밖이어도 `docs/licenses/dev-only.md`에 기록한다(O-L03).

## 5. 에이전트 테스트 하네스 (`agent-testing`)

### 5.1 모듈 구조

```
agent/agent-testing/
  src/main/java/io/argos/agent/testing/
    launcher/   AppLauncher, RunningApp, Jdk, SampleApp, JvmOptions
    collector/  FakeCollector(gRPC AgentService 구현), FaultInjector, Collected
    export/     FileExporterReader(JSONL), NoopExporter 설정 헬퍼
    assertion/  CollectedAssert, TransactionAssert, StepAssert, MetricAssert
    baseline/   TransformBaseline(record·diff)
    leak/       LeakProbe(jcmd 히스토그램 파서, Tomcat 재배포 드라이버)
    log/        AgentLogAssert(허용목록 fixture, stdout 캡처)
    jvm/        JcmdClient, NmtParser, ThreadCounter, UnsafeScanner(javap)
  src/integrationTest/   매 커밋 통합(T-AG-*)
  src/matrixTest/        매트릭스(T-MX-*)
  baselines/transformed-classes/<app>-<jdk>[-vt].txt
  fixtures/log-allowlist/agent-info.txt
```

### 5.2 AppLauncher (DSN-18-04)

```java
public interface AppLauncher {
  static AppLauncher of(SampleApp app, Jdk jdk);          // SampleApp.SHOP_BOOT3, Jdk.J21
  AppLauncher withAgent(Path agentJar, Map<String, String> argosConfig);  // argos-agent.yml 생성
  AppLauncher withoutAgent();                             // off 기준선
  AppLauncher withJvmOptions(String... opts);             // -XX:+BytecodeVerificationLocal 등
  AppLauncher withEnv(String key, String value);
  AppLauncher virtualThreads(boolean on);
  AppLauncher collector(FakeCollector collector);         // null이면 FileExporter
  AppLauncher container(boolean inDocker, String cpus, String memory);
  RunningApp start(Duration readyTimeout);                // "Started" 로그 + 포트 바인딩 대기
}

public interface RunningApp extends AutoCloseable {
  int port(); long pid(); Path workDir(); Path agentLogDir();
  HttpResult call(String method, String path, Map<String, String> headers);
  void load(int rps, Duration d, String... paths);        // 소형 부하(통합용)
  Collected collected();                                  // FakeCollector 또는 JSONL
  JcmdClient jcmd();                                      // GC.run, GC.class_histogram, Thread.print, VM.native_memory
  SelfDiagnostics selfDiagnostics();                      // 에이전트 자가 진단 명령 결과(10 문서 요구)
  Duration startupTime();                                 // JVM 시작 → 포트 바인딩
  void kill9(); void gracefulStop();
}
```

구현: `ProcessBuilder`로 `java -javaagent:… -jar …`. Docker 모드는 Testcontainers `GenericContainer`로 같은 인터페이스. JDK는 `~/.argos-test/jdks/<id>` 또는 컨테이너 이미지 `ghcr.io/<org>/argos-ci-jdk:<ver>`.

### 5.3 FakeCollector

- gRPC `AgentService` 전체를 구현하고 모든 배치를 `(instance, seq, 수신 시각, 바디)`로 기록한다. 11 문서의 proto 스텁 아티팩트에 의존한다.
- `FaultInjector`: `latency(Duration)`, `failNext(int n, Status s)`, `hang()`(응답 안 함), `rejectAuth()`, `closeStream()`, `serverRestart(newInstanceId)`, `serverRestart()`(세션만 잊고 instance id·중복 제거 창은 유지, ADR-0010 C-159 (2)), `tlsCertificate(wrongHostCert)`, `plaintextOnly()`.
- `ConfigPush(key, value)`·`Command(type)`를 보내고 `ConfigApplyResult`·`CommandResult`를 받는 API.
- 수신 상한 검사·쿼터는 **하지 않는다**(서버의 책임). 에이전트가 보낸 그대로를 기록해 "보낸 수"의 기준값이 된다.

### 5.4 익스포터 SPI와 no-op

에이전트는 테스트 전용 익스포터를 바꿔 끼울 수 있어야 한다(10 문서 요구): `-Dargos.test.exporter=file:<dir>` (JSONL), `noop`(인코딩까지 하고 버림), 기본 `grpc`. 릴리스 빌드에서는 `argos.test.*` 프로퍼티가 무시된다. 오버헤드 벤치는 `noop`(계측 비용)과 `grpc`(전송 비용)를 분리 측정한다(P-2, Gate 0).

### 5.5 단언 DSL

```java
assertThat(app.collected())
    .transactions().hasSize(1)
    .first()
      .hasKind(HTTP).hasService("GET /api/orders/{id}").hasStatus(500).isError()
      .hasEnv("test").hasVersion("1.2.3")
      .cpuTimeMs().isMissing()               // 가상 스레드: 0이 아니라 결측(D-23)
      .steps().ofType(SQL).hasSize(1)        // D-24
      .steps().ofType(DBC).first().elapsedMs().isGreaterThan(0)
      .noStepFromThread(startsWith("argos-"));  // 재진입(F-A15)
assertThat(app.collected()).stats().sql().count("SELECT … WHERE id = ?").isEqualTo(1000);  // D-12
assertThat(app.collected()).metrics().gauge("jdbc_pool_active", "pool", "HikariPool-1").exists();
assertThat(app.collected()).dictionary().serviceCount().isLessThanOrEqualTo(10_000);
```

결측은 proto의 optional 필드 부재로 표현되며 DSL은 `isMissing()`과 `isZero()`를 구분한다.

### 5.6 변환 클래스 베이스라인 (DSN-18-05)

- 에이전트 디버그 플래그 `-Dargos.debug.transform-log=<file>`(10 문서 요구)로 변환된 `(클래스로더 종류, 클래스명, 모듈)` 목록을 기록한다.
- `TransformBaseline.record(app, jdk, vt)`가 `baselines/transformed-classes/<app>-<jdk>[-vt].txt`에 정렬 저장. `diff()`는 **추가된 클래스가 있으면 실패**, 삭제는 경고. 베이스라인 갱신은 PR에서 파일을 바꾸고 리뷰어가 승인한다(허용목록 밖 Executor 매칭, 생성 클래스 매칭을 조기 발견).
- 같은 로그에서 `onError`·`ClassCircularityError` 카운트 0을 단언한다(T-AG-005).

### 5.7 fail-safe 주입

에이전트 테스트 훅 `-Dargos.test.faults=<spec>`(10 문서 요구). spec 예: `advice-throw:servlet.enter`, `advice-throw:jdbc.exit`, `transform-error:httpclient-okhttp`, `helper-nocdef:spring-webmvc`. 테스트: 주입 후 샘플 앱 요청이 정상 응답(2xx), 해당 모듈 에러 카운터 증가, 임계(10) 초과 시 모듈 `disabled=true`가 자가 진단에 보이고 WARN 1회, 다른 모듈은 정상 수집(T-AG-040~045). `instrumentation.exclude-classes=com.example.Foo`가 변환 로그에서 해당 클래스 부재로 확인(T-AG-046).

### 5.8 재진입 검증

FakeCollector를 `latency(200ms)`로 두고 1,000 요청 후, `collected()`에 스레드 이름이 `argos-`로 시작하는 트랜잭션·step이 0건, `sql_outside_tx_total`·`orphan_steps_total` 카운터가 에이전트 자신의 송신에 의해 증가하지 않음(T-AG-050). 에이전트의 셰이딩된 Netty·스케줄러 클래스가 변환 로그에 없음(베이스라인).

### 5.9 누수 검사 (`LeakProbe`)

| 검사 | 방법 | 판정 |
|---|---|---|
| ThreadLocal 잔존 | 1만 요청 후 `jcmd GC.run`×2 → 자가 진단 `threadlocal_contexts_live`(10 문서 요구: 활성 스레드 순회 카운트) | 0 |
| 활성 트랜잭션 레지스트리 | 자가 진단 `active_registry_size` | 0 |
| 약참조 맵 | 자가 진단 `weakmap_size`(TraceContext·Scope 값 저장소 항목 수, GC 후)와 `weakmap_entries`(Connection·Statement·Thread 등 장수 키 캐시 포함 전체 항목 수, SqlState·FetchState·DbInfo 항목은 여기에만 잡힘, ADR-0010 C-121 (2)·C-185 (3)) | `weakmap_size` 0, `weakmap_entries`는 두 부하 묶음 사이 비증가 |
| 힙 상주 | `GC.class_histogram`에서 `io.argos.` 인스턴스 바이트 합 | ≤ 64MB(N-02) |
| WAR 재배포 | Tomcat manager `deploy`/`undeploy` 50회 → `GC.run`×2 → 히스토그램 `ParallelWebappClassLoader` 인스턴스 수 | 사이클 전 수 = 후 수(앱 자체가 로더를 남기면 무에이전트 실행 대비, ADR-0010 C-256 (2), T-AG-053w). Tomcat 로그에 "ThreadLocal" 누수 경고 0. 'SEVERE 0'은 에이전트 언급 0(줄·스택) + 무에이전트 실행 대비 추가 SEVERE·누수 0으로 판정한다(샘플 앱 자체 SEVERE는 기준선, ADR-0010 C-162 (1)) |
| 네이티브 | `-XX:NativeMemoryTracking=summary` 기동 → 부하 전 baseline → 10분 후 diff | `Internal+Other` ≤ 16MB, `Thread` 증가 ≤ 6 |

### 5.10 JVM 옵션·정적 검사

- 모든 통합·매트릭스 테스트는 `-XX:+BytecodeVerificationLocal`을 켠다(코어 클래스 변환 검증). JDK 25 조합은 `--sun-misc-unsafe-memory-access=deny`.
- `UnsafeScanner`: `javap -c -p`로 jar 안 모든 클래스의 `sun/misc/Unsafe` 참조를 찾아 허용 목록(`fixtures/unsafe-allowlist.txt`, C-74 증명을 갖춘 셰이딩 Netty 항목만, ADR-0010 C-145 (2)) 밖 0건(T-BLD-004).
- `AgentLogAssert`: 정상 시나리오 로그를 `fixtures/log-allowlist/agent-info.txt`(정규식 줄)와 대조. ERROR 0, 허용목록 밖 WARN 0, stdout/stderr 캡처 0바이트(T-AG-060). PII 시드 센티널 0건(T-SEC-26). 토큰 원문 0건(T-SEC-06).
- ArchUnit(`archTest`, agent-instrumentation): Advice 클래스(`@Advice.OnMethodEnter/Exit`가 있는 클래스)에 람다·`invokedynamic`·`synchronized`·`Thread.sleep`·`BlockingQueue.put/take`·`Class.forName`·`Method.invoke`·`new Throwable()` 금지, `skipOn`·`readOnly=false` 속성 금지, `MethodDelegation` 참조 금지, `java.*` 필드 타입 외 앱 타입 보관 금지(T-AG-001~004).

## 6. 호환성 매트릭스 러너 (`matrixTest`)

### 6.1 조합표

`test/matrix/matrix.yaml`이 유일한 정의다. 02 문서 §9 유효 조합표를 그대로 코드화하고 ID를 부여한다.

| ID 범위 | 축 | 값 |
|---|---|---|
| T-MX-001~012 | shop-boot2 × JDK 8·11·17·21(○), 25(△ 기대 실패 허용 아님 → "미검증" 표기로 실행만) | |
| T-MX-020~031 | shop-boot3 × JDK 17·21·25 × VT off/on | JDK 25는 deny 플래그 |
| T-MX-040~051 | shop-boot4 × JDK 17·21·25 × VT off/on | |
| T-MX-060~063 | shop-heavy × JDK 17·21·25 | 기동 시간 기록(N-27) |
| T-MX-070~075 | shop-batch × JDK 17·21·25 | kind=BATCH 분리 집계 |
| T-MX-080~087 | shop-war-javax × Tomcat 9 × JDK 8·11·17·21 | 재배포 50회 포함 |
| T-MX-090~095 | shop-war-jakarta × Tomcat 10.1·11 × JDK 17·21·25 | 멀티 웹앱 접두 |
| T-MX-100~108 | JDBC 9종 × shop-boot3/JDK 21 × 풀 3종(HikariCP·Tomcat JDBC·DBCP2) 중 Hikari 전부 + 나머지 풀은 PostgreSQL만 | |
| T-MX-110~113 | 공존: JaCoCo 앞/뒤, OTel javaagent 앞/뒤 | 기동·수집 정상, `traceparent` 보존 |
| T-MX-114 | 공존: shop-boot3 devtools 변형(`restartedMain`) × JDK 21 | 기동·수집 정상(ADR-0010 C-258 (4)) |
| T-MX-120~121 | 라우팅 DataSource·중첩 래퍼(boot2·boot3) | D-24 |
| T-MX-130~134 | 톰캣 외 서블릿 컨테이너(`SAMPLE_CONTAINER`): boot2 Jetty 9.4 × JDK 8·Undertow 2.2 × JDK 11, boot3 Jetty 12 ee10·Undertow 2.3 × JDK 21, boot4 Jetty 12.1 × JDK 21 | Undertow 2행은 미검증 행(△). C-127·C-240 (10) |
| T-MX-140~145 | 전송 변형: AdoptOpenJDK 8u242·8u252, JDK 8u261+ TLS 1.3, 컨테이너 모드, Linux 전송(POSIX 토큰 파일·C-75·T-NFR-26a), cgroup v2 한도 | 옛 JRE 경로는 러너 속성. C-235 (12)·C-250 (8) |
| T-MX-150~154 | 계측 모듈 경계 버전: httpclient-jdk11 × JDK 17·25, WAR 커스텀 메서드(Tomcat 11, 미검증 행), 커스텀 메서드 × JDK 11·17 | httpclient-apache4 하한 좌표 `4.5`는 모듈 시험(`testLowerBound`). C-240 (10)·C-237 (11) |

행 ID는 위 범위 안에서 `matrix.yaml`이 매긴다(63행). 3장의 예 T-MX-017(boot3 × JDK 21 × VT)은 T-MX-022의 별칭이다(ADR-0010 C-256 (2)). T-MX-114·130~154의 세부는 부록 A.1.

각 조합은 같은 **스모크 시퀀스**를 돌린다: 기동(N-04 기록) → 카탈로그 25개 엔드포인트 각 20회 → 외부 호출 3종 → 비동기 4종 → 제외 노이즈 100회 → 단언(트랜잭션 수 = 기대값, `/error` 서비스 0, SQL step 1:1, 제외 카운터 = 100, 변환 베이스라인 일치, 로그 허용목록, 결측 규칙) → 스레드 덤프 명령(VT 포함 확인) → 종료(AgentBye 수신).

### 6.2 실행 설계 (DSN-18-11)

- Gradle `matrixTest -Pmatrix.combo=T-MX-021` 단건, `-Pmatrix.group=boot3` 그룹, 선택이 없으면 러너 라벨(`ARGOS_RUNNER_LABELS=argos-matrix`)이 있을 때 전체, 없으면 SKIPPED + 경고 1줄.
- 실행 단위는 행 하나 = Gradle 태스크 `:agent:agent-testing:matrixTest-<ID>`이고, 샘플 앱·ext-stub·FakeCollector는 호스트 프로세스로 띄운다(AppLauncher, JDK는 Gradle 툴체인). Docker는 DB 컨테이너가 필요한 JDBC 행과 컨테이너 모드 행에만 쓴다(ADR-0010 C-256 (2)). WAR 행의 Tomcat은 행의 `tomcat` 값(`argos.test.matrix.tomcat`)이 시험의 `tomcat(key)`·기본값보다 우선한다. 조합은 순차 실행이며 nightly는 그룹별 잡(max-parallel 4)으로 나눈다.
- 결과: JUnit XML + `build/matrix/<combo>.json`(기동 시간, 변환 클래스 수, 트랜잭션 수, 실패 사유). 머지 스크립트가 `docs/compatibility-matrix.md`를 생성한다(검증 ○ / 실패 ✗ / 미검증 △ / 커뮤니티 검증 ◎(이슈 `kind/compat-report` 링크)).
- 실패는 "예상된 실패"로 처리하지 않는다. 미검증 조합(△)은 실행하되 결과를 게이트에 쓰지 않고 표에만 적는다.

### 6.3 JDBC 매트릭스

| DB | 소스 | 비고 |
|---|---|---|
| MySQL 8.4 | Testcontainers `mysql:8.4`(다이제스트 고정) | Connector/J 8·9 두 버전 |
| MariaDB 11.4 | `mariadb:11.4`(다이제스트 고정) | |
| PostgreSQL 16 | `postgres:16`(서버와 같은 다이제스트 고정 이미지) | 달러 쿼팅·배열 리터럴 정규화 케이스 |
| MS SQL 2022 | `mcr.microsoft.com/mssql/server:2022-latest`(다이제스트 고정) | `@p1` 마커 |
| Oracle | `gvenzl/oracle-free`(컨테이너, 다이제스트 고정, FUTC라 `docs/licenses/dev-only.md` 행) + 사내 Oracle 19c(`ARGOS_TEST_ORACLE_URL`) | PL/SQL 블록·`{call}`·`:1` 마커, `OraclePreparedStatementWrapper` 중첩 |
| Tibero, Altibase, CUBRID, DB2 | 사내 호스트 `ARGOS_TEST_<DB>_URL/USER/PASSWORD`, 드라이버 jar 폴더 `ARGOS_TEST_JDBC_DRIVER_DIR`(저장소 밖, 러너 로컬, 앱에는 `SAMPLE_JDBC_DRIVER_DIR`) | 미설정 시 `@EnabledIfEnvironmentVariable` skip → 표에 △ |

각 DB에서: SQL 1회 = step 1개(D-24), `getConnection` DBC step, 정규화 결과 동일 해시(D-22), JDBC URL 파서가 벤더·호스트·DB명을 올바르게 추출, 바인드 파라미터 `masked` 기본에서 시드 0건.

실행 단계(ADR-0010 C-149): (1) PR 기본 `integrationTest`에는 DB 컨테이너 매트릭스를 넣지 않는다. 샘플 앱의 기본 DB 경로(H2)로 실제 JDBC 드라이버 1종이 기본에서 돈다. (2) DB 컨테이너(MySQL·MariaDB·PostgreSQL·MS SQL)는 명시 플래그 `-Pagent.jdbc.containers=true`(또는 `postgres,mysql`처럼 목록)의 nightly·수동 실행이다. 한 번에 1개, 무작위 비밀번호. (3) Oracle 컨테이너는 별도 플래그 `-Pagent.jdbc.oracle=true`다. (4) 사내 Oracle 19c·Tibero·Altibase·CUBRID·DB2는 사람 확인 항목이다(값이 없으면 사유와 함께 skip).

### 6.4 공존 테스트

JaCoCo·OTel javaagent·`spring-boot-devtools`와 `-javaagent` 순서 앞·뒤로 기동. 판정: 기동 성공, 트랜잭션 수 동일, 변환 베이스라인(공존 전용 파일) 일치, 앱이 보낸 `traceparent`(OTel 생성)가 Argos HTTP step에 그대로 기록되고 덮어쓰이지 않음(F-A32).

## 7. 오버헤드 벤치 하네스 (`benchTest`) (DSN-18-07)

01 문서 7.3 프로토콜의 자동화다. `test/bench/`에 둔다.

### 7.1 환경 기록

`bench-env.sh`가 보고서 머리에 기록: 앱 머신 CPU 모델·코어·메모리, governor(`performance` 아니면 중단), THP, 커널, OS 이미지 해시, JDK 빌드(`java -version`), 에이전트 jar SHA-256, `argos-agent.yml` 해시, 샘플 앱 커밋, k6 버전, 부하기 머신 정보, 두 머신 간 ping RTT.

### 7.2 k6 시나리오 (`bench.js`)

```javascript
export const options = {
  scenarios: { mix: { executor: 'constant-arrival-rate', rate: 1000, timeUnit: '1s',
                      duration: '13m', preAllocatedVUs: 300, maxVUs: 600 } },
  summaryTrendStats: ['p(50)', 'p(95)', 'p(99)', 'p(99.9)', 'max'],
};
// 가중치: orders/{id} 40%, orders?page 20% (DB 60%), pay 20% (외부 1회), items N+1 10%, slow 300ms 5%, error-500 5%
```

HDR 원시 데이터는 `--out json`으로 저장하고, 러너가 요청별 지연을 재집계해 p50·p95·p99·p99.9와 95% 신뢰구간(부트스트랩 1,000회)을 계산한다. 처음 3분은 폐기한다.

### 7.3 교대 절차

`bench-run.sh --app shop-boot3 --jdk 21 --rounds 3 --exporter noop|grpc` → off, on, off, on, off, on 순으로 6회. 각 회차 사이 앱 재기동 + 워밍업 3분. off 3회 CPU 변동계수가 2%를 넘으면 결과를 `INVALID`로 표시하고 종료(측정 잡음 임계는 18.1 미결).

### 7.4 측정

| 항목 | 방법 | 산출 |
|---|---|---|
| 프로세스 CPU | 측정 구간 시작·끝 `/proc/<pid>/stat` utime+stime(틱 → 초), 컨테이너면 cgroup v2 `cpu.stat usage_usec` | 상대 오버헤드 = (on − off) / off, 피크는 10초 창 중 최대 1분 평균 |
| 에이전트 스레드 CPU | 자가 진단 `agent_threads_cpu_seconds_total` 차분 | 호스트 전체 대비 % |
| 지연 | k6 원시 → HDR 재집계 | p99 차이와 신뢰구간. 구간이 0을 포함하면 "차이 없음" |
| 힙 상주 | 측정 후 `jcmd GC.run`×2 → `GC.class_histogram` `io.argos.` 합 | ≤ 64MB |
| 메타스페이스 | `jcmd VM.metaspace` on−off | ≤ 32MB |
| 네이티브·스레드 | NMT summary diff, `/proc/<pid>/status Threads` | `Internal+Other` ≤ 16MB, 스레드 차 ≤ 6, 직접 메모리는 NMT `Other` 증가 ≤ 8MB로 판정(N-26). 자가 진단 `direct_memory_bytes`는 앱을 포함한 JVM 전체 풀이라 보고만 한다(ADR-0010 C-252 (4)) |
| 기동 | JVM 시작(프로세스 생성 시각) → 포트 바인딩, 10회 중앙값, 기본·heavy, `-Xshare:off`와 기본 CDS 둘 다 | +2초 / heavy +10% |
| premain | 에이전트 로그 배너의 `premain_ms` | ≤ 500ms(N-30) |

### 7.5 변형 실행

`--profile default|worst`(프로파일 정책 정상 10% vs 100%), `--container --cpus=2 --memory=4g`(N-29), `--vt`(N-28, Boot 3.2+), `--exporter noop|grpc`(계측 비용 vs 전송 비용), `--reference otel`(같은 하네스로 OpenTelemetry javaagent + OTLP 블랙홀 수신기, 참조점으로만 보고).

### 7.6 보고서 템플릿 (`docs/bench/<YYYY-MM-DD>-<commit7>.md`)

1. 환경(7.1) 2. 실행 매개변수 3. 회차별 원시 표(CPU 초, 요청 수, 오류 수, p50/95/99/99.9) 4. 통계(상대 CPU 평균·피크, p99 차이와 신뢰구간) 5. 메모리·스레드·기동 표 6. 판정(N-01~N-04·N-26~N-30 각각 PASS/FAIL/INVALID) 7. 그래프(CPU 시계열, 지연 CDF) 8. 재현 명령. 수치 없는 PASS는 러너가 생성하지 않는다.

### 7.7 회귀 판정

FAIL: N-xx 목표 초과. WARN: 직전 승인 보고서 대비 상대 CPU +1.5%p 또는 p99 차이 +0.3ms 이상 악화. 주간 실행 결과는 `docs/bench/latest.md`로 가리키고 CI가 추세 그래프(`trend.md`·`trend.svg`)를 갱신한다. `latest.md`는 심볼릭 링크가 아니라 헤드라인 수치와 원 보고서 링크를 담은 포인터 Markdown이다(Windows·GitHub 웹 호환, ADR-0010 C-252 (2)). 잡음 조건은 18장 미결 3을 따른다.

## 8. 서버 부하 생성기 (`serverLoadTest`)

`test/load/fake-agents`(Java, 11 문서 proto 스텁 사용). 실제 에이전트 코드가 아니라 프로토콜 수준에서 서버를 때린다.

| 매개변수 | 기본 | 설명 |
|---|---|---|
| `--instances` | 50 | 가짜 인스턴스 수(앱 10개에 분배, env prod/stg) |
| `--tps` | 5,000 | 전체 트랜잭션/초(Zipf 서비스 100종, 로그정규 응답시간, 에러 1%) |
| `--steps-per-tx`, `--profile-rate` | 15, 0.12 | 프로파일 50,000 row/s |
| `--stats-rows` | 10,000/s | sql_stat·ext_stat 10초 창 |
| `--metrics` | 100/인스턴스/5초 | |
| `--duration` | 1h | N-06 |
| `--late-arrival`, `--duplicate`, `--clock-skew` | 0.5%, 0.1%, ±2s(2개 +60s) | D-13·D-15 |
| `--attack` | 없음 | `gzip-bomb`(1MB → 1GB), `batch-overflow`(5,001건), `dict-flood`(랜덤 서비스 10만), `instance-flood`(시간당 1,000), `unauth-flood`(IP당 분당 100 Hello 실패) |

측정: 서버 `/actuator/prometheus`에서 `argos_ingest_lag_seconds`(p99 ≤ 5초), `argos_collector_rejected_total{reason}`, 서버 RSS·힙, ClickHouse `system.parts` 활성 수(파티션당 < 300), `DelayedInserts` 0, 동시에 가상 사용자 10명이 대시보드·XLog·Top N API를 5초마다 호출해 p95 ≤ 2초(Q17). 공격 시나리오는 서버 메모리 상한 유지와 다른 인스턴스 적재 지연 ≤ 5초를 단언(N-10d). 끝나면 **보낸 수 = count(xlog) = Σ service_stat_1m.count**(D-13, 기준값은 생성기 카운터).

## 9. 저장소 PoC 하네스 (`storageBench`, P-4) (DSN-18-12)

`test/storage/`에 Java 생성기·러너(ClickHouse Java client 공유).

- **생성기 분포**: 앱 10, 인스턴스 50, 서비스 100(Zipf s=1.1), SQL 2,000(Zipf), 외부 호스트 30, 버전 3(15일째 전환), 에러율 1%·에러 그룹 50, 응답시간 로그정규(σ=1.0, 중앙값 80ms) + 1% 이상치(2~30초), user_id 30% 채움(해시 모드), remote_ip 1만 종(Zipf, masked), 인스턴스별 시계 오차 ±2초(2개 +60초), 늦은 도착 0.5%(1~30분), 중복 재전송 0.1%(같은 dedup 토큰), 자정 경계 포함, kind BATCH 2%.
- **규모**(30일): xlog 13억, profile_step 5.4억(7일), metric 12억(14일), sql_stat_raw 1.2억, ext_stat_raw 0.2억. `-Pscale=0.01`이면 1/100(CI).
- **모드**: `bulk`(용량·압축 측정, 대량 insert) / `replay`(실제 라이터 경로: 2초 배치, dedup 토큰, 목표 TPS로 1시간 이상 → parts·적재 지연·동시 질의).
- **쿼리·검증 Q1~Q20**: `test/storage/queries/Qnn.sql`(파라미터 치환). 콜드 = OS 캐시 drop(`echo 3 > /proc/sys/vm/drop_caches`, 러너 전용 호스트) + `SYSTEM DROP MARK CACHE` 후 1회, 웜 = 3회 중앙값. 기준은 03 문서 Gate 0 저장소 행과 13 문서 PoC 절.
- **보고서** `docs/poc/clickhouse-benchmark.md`: 환경, 적재 속도, 테이블별 압축률(`system.parts` 압축 전/후 바이트), 행당 바이트 B_x·B_p·B_m·B_s, 쿼리별 시간, parts 추이, 메모리 피크, 결정 사항(A-9·A-10·A-11·코덱·bloom).
- CI(1/100): 생성·적재·Q12·Q13·Q15·Q16 정합 0 단언만(T-ST-030~033). 전체 규모는 사내 `argos-storage`에서 수동.

## 10. 정확성 테스트 (T-ACC-nn, D-nn과 1:1)

| ID | 규칙 | 테스트 설계(입력 → 기대 → 방법) |
|---|---|---|
| T-ACC-01 | 단조 시계 | 요청 처리 중 테스트 훅으로 시스템 시각을 +1시간 변경 → elapsed_ms는 실제 경과(±5ms) → 가짜 서버 수신값 |
| T-ACC-02 | 시계 차이 측정 | FakeCollector가 응답 타임스탬프에 +3초 오프셋 → `ServerHello`·heartbeat 오프셋 이동 중앙값 ≈ 3초, 인스턴스 WARN(1초 이상) → 서버 통합 |
| T-ACC-03 | 점 수 = 통계 = TPS 적분 | 합성 1시간 적재(늦은 도착·중복 포함) → 분 경계 범위에서 `count(xlog)` = `Σ service_stat_1m.count` = `Σ app_stat_1m.count` = 대시보드 버킷 합(오차 0), 미정렬 범위는 양 끝 원본 보정 → Testcontainers + API |
| T-ACC-04 | 1요청 1트랜잭션 | 예외·404·sendError·forward·async dispatch 5종 각 100회 → 트랜잭션 정확히 100, `/error` 0 → agent-testing |
| T-ACC-05 | 호출자 ≥ 피호출자 | boot3 → boot3 2-hop 100회 → HTTP step elapsed ≥ 피호출 트랜잭션 elapsed, 트레이스 API가 둘 다 반환. 1.0에서는 **조용한 머신 정확도 시험**으로 분류하고 공유 머신 결과는 참고값으로 둔다(측정점 차이: 피호출은 응답 flush 뒤 필터 종료, 호출자는 헤더 수신 시점이라 인공 부하에서 어긋날 수 있음, 홉 누락은 실패). 단언은 바꾸지 않으며 측정점 정렬은 1.x 백로그(ADR-0010 C-236 (1)) |
| T-ACC-06 | 드롭 가시화 | FakeCollector `hang()` 2분 → 에이전트 드롭 카운터 > 0, 복구 후 `argos_agent_dropped_total` 수신, 수집 상태 API에 노출 |
| T-ACC-07 | 미수집 사유 구분 | 샘플링 미수집 트랜잭션과 프로파일 배치 드롭 트랜잭션 → 상세 API `profile.state`가 `sampled_out` / `lost`(수집된 것은 `captured`, 14 §4.6, ADR-0010 C-154) |
| T-ACC-08 | 사전 키 안정 | 같은 정규화 SQL을 다른 인스턴스·재기동 후 → 같은 `sql_id`; 사전 upsert 중복 없음 |
| T-ACC-09 | 메트릭 결측 | 에이전트 60초 정지(SIGSTOP) → 해당 버킷 null(0 아님) → 메트릭 API |
| T-ACC-10 | 에러 판정 | 4xx 100회 → error=0, 5xx·예외 → error=1 |
| T-ACC-11 | tx_id 유일·시간 접두 | 1,000만 건 생성(멀티스레드) 충돌 0; `tx_id >> 23` 복원 시각 = start_ts(±1ms); 두 인스턴스 동시 생성 충돌 0 |
| T-ACC-12 | 전수 통계 | 프로파일 정상 샘플 0%로 1만 요청 → `Σ xlog.sql_count` = `Σ sql_stat_1m.count` = 실제 SQL 실행 수(앱 측 카운터) |
| T-ACC-13 | 중복 0·누락 0 | 가짜 에이전트 보낸 수 기준: (a) 같은 seq 재전송 100회 (b) 서버 `kill -9` 후 재기동·WAL 복구 (c) ClickHouse 30분 중단 후 복구 (d) MV 1개 실패 주입 후 재시도 → 원본·모든 롤업 행 수 = 보낸 수 |
| T-ACC-14 | 롤업 결정적·재구축 | 하루치 적재 → `rollup rebuild --date` → 재구축 전후 바이트 동일(`cityHash64` 집계); 야간 정합 검사에 불일치 주입(수동 DELETE) → 탐지·재구축 로그 |
| T-ACC-15 | 타임스탬프 가드 | ts = now+10s / now−8d / now−90s 배치 → clamp / 거부 카운트 / 저장만·실시간 미발행; 실시간 TPS가 ts 버킷 기준 |
| T-ACC-16 | 메트릭 종류 | counter 리셋 주입(재기동) → 1m increase 보정값, gauge avg·max·min, `sample_count`; 시리즈 501번째 드롭 + 카운트 |
| T-ACC-17 | Apdex T 기록 | T 500→1000 변경 → 이전 분 불변, 이후 분 새 T, 재구축 소급 옵션, API 마커 |
| T-ACC-17b | Apdex T 변경 이벤트 | 앱·서비스 T 변경 → `apdex_t_change` 이벤트 1건(이전·새 값·서비스), 스탬프 즉시 재적재; 변경 없음 → 이벤트 0; 1,001번째 오버라이드 거부 → 단위 |
| T-ACC-18 | 수집 중단 음영 | 세션 끊김 5분 → 수집 상태 API `gaps[]`에 구간, 대시보드 API 응답에 `gaps` 포함(0과 구분) |
| T-ACC-19 | 제외 카운터 | 노이즈 100회 → 트랜잭션 0, `argos_agent_ignored_total{reason}` = 100(ADR-0010 C-165 (1)), 수집 상태 "제외 100" |
| T-ACC-20 | kind 분리 | shop-batch Job 분리 실행(`POST /batch/run/{job}?detached=true`, 4.2) + HTTP 1,000 → HTTP 통계·Apdex·TPS에 배치 미포함, BATCH 통계 별도, 컨텍스트 없는 SQL은 `sql_outside_tx_total` |
| T-ACC-21 | 최종 상태 코드 | 예외 탈출 시 status<400 → 저장 500; ERROR 디스패치 후 503 → 503 |
| T-ACC-22 | SQL 정규화 50케이스 | 입력·기대 정규화문·해시 고정 fixture(`normalization-cases.yaml`), PII 시드 리터럴 0건, 실패 주입 시 `<unparsed>` |
| T-ACC-23 | 측정 불가 → 결측 | VT 모드 → `cpu_time_ms`·`alloc_bytes` 필드 부재(0 아님), 상세 API `null` |
| T-ACC-24 | JDBC 1:1 | 라우팅 DS 4단 래퍼 + 9 DB → SQL step 1, `sql_count` 1 |
| T-ACC-25 | GC pause/cycle | `-XX:+UseZGC`(세대형)·Shenandoah·G1·Parallel·Serial 기동 → MXBean 이름 매핑표대로 라벨, `jvm_gc_pause_seconds_total`에 Cycles 미포함 |
| T-ACC-26 | 요청 비소비 | Mock `HttpServletRequest`(Mockito spy) 통과 → `getParameter*`·`getReader`·`getInputStream`·`getSession(true)` 호출 0, `getSession(false)`만 |

매 커밋 `integrationTest`에는 T-ACC-01~26 중 경량 버전(1/1000 데이터)이 들어가고, 전체 규모는 `storageBench`·`serverLoadTest`에서 반복한다.

## 11. 카오스·장시간

### 11.1 카오스 (`chaosTest`) (DSN-18-08)

구성: 샘플 앱(shop-boot3, 에이전트) ↔ **toxiproxy** ↔ 실제 서버 ↔ ClickHouse·PostgreSQL(Compose). 부하는 k6 200 TPS 지속. 판정 공통: 앱 p99 변화가 벤치 신뢰구간 안, 에이전트 로그 ERROR 0, 복구 후 60초 내 인스턴스 UP·수집 재개, 드롭·중단 구간이 수집 상태에 표시.

| ID | 시나리오 | 방법 | 추가 판정 |
|---|---|---|---|
| T-CH-001 | 서버 중단 1시간 | `docker stop argos-server` | 큐 120초분 초과 드롭 카운트 정확, 재접속 시도 간격 ≤ 36초(백오프 상한 30초 + ±20% 지터, ADR-0010 C-259 (2)) |
| T-CH-002 | 지연 500ms | toxiproxy latency | in-flight 상한 유지, 힙 증가 ≤ 큐 상한 |
| T-CH-003 | 손실 10% | toxiproxy `limit_data`/timeout | 재전송 중복 0(D-13) |
| T-CH-004 | 서버 5xx·`RESOURCE_EXHAUSTED` | 서버 테스트 플래그 | 드롭(쿼터) 구분 표시 |
| T-CH-005 | 에이전트 로그 디스크 풀 | 로그 디렉터리 tmpfs 1MB | stderr 폴백 분당 ≤ 10줄, 앱 영향 0 |
| T-CH-006 | DNS 실패 | 서버 호스트명 해석 실패(`/etc/hosts` 제거) | premain 비블로킹, 재시도 |
| T-CH-007 | TLS 호스트명 불일치 | 잘못된 인증서 | 접속 실패·WARN, `insecure-skip-verify`면 접속 + 매 접속 WARN |
| T-CH-008 | instance_id 재부여 | 서버 DB 초기화 후 재기동 | 새 id로 세션, 이전 데이터 "알 수 없는 인스턴스" 표시 |
| T-CH-009 | ClickHouse 30분 중단 | `docker pause clickhouse` | WAL 누적(상한 10GiB 미만), 복구 후 재적재, D-13 |
| T-CH-010 | PostgreSQL 중단 5분 | `docker pause postgres` | 수집 지속(사전 미해결 카운트), UI 로그인 실패 메시지, 복구 후 사전 해결 |
| T-CH-011 | 서버 디스크 90% | 디스크 채우기 | 비상 보존 단축 실행·표시·알림, 95% WAL만 |

### 11.2 장시간 (`soakTest`)

72시간. 구성: shop-boot3(에이전트, 500 TPS k6 상시) + shop-batch(배치 매시간) + 실제 서버 + ClickHouse + PostgreSQL. `-XX:NativeMemoryTracking=summary`. 아래 표 전체의 판정 ID는 T-SOAK-001이다(부록 A.4).

| 측정 | 간격 | 판정 |
|---|---|---|
| 에이전트 힙 상주(GC.run 후 `io.argos.` 히스토그램 + 자가 진단 버퍼 바이트(큐·사전·통계 창)를 함께 기준으로, 앱 전체 live heap은 참고, ADR-0010 C-259 (5)) | 1시간 | 72점 선형회귀 기울기 ≤ 0(허용 +50KB/h), 최대 ≤ 64MB |
| NMT `Internal+Other+Thread` | 1시간 | 증가 ≤ 16MB, 스레드 수 평탄(±0) |
| FD 수(`/proc/<pid>/fd`) | 10분 | 평탄(±5) |
| 서버 RSS·힙·오프힙, WAL 미적재 백로그·크기 | 10분 | 상한 내. WAL은 미적재 백로그(쓰기 위치 − 적재 확인 위치) 평상시 < 100MB로 판정하고, 크기는 `argos.wal.segment-bytes`(12 §3.4, 기본 256MiB) + 100MB 이하를 보조 조건으로 둔다(C-259 (4)) |
| ClickHouse 활성 parts(파티션당), merges, 디스크 | 10분 | parts < 300, 디스크 증가율 = N-19 공식 ±30% |
| 야간 정합 검사 결과 | 매일 | 불일치 0 |
| 알림 오탐 | 전 기간 | 템플릿 규칙 발화 0(정상 부하) |
| 앱 p99 | 1시간 | 첫 6시간 대비 악화 ≤ 신뢰구간 |

## 12. 보안 테스트 스위트 (`securityTest`)

| ID | SEC | 설계 |
|---|---|---|
| T-SEC-01·02 | 앱 단위 토큰·해시 보관 | 다른 앱 Hello → `PERMISSION_DENIED`; 발급 후 PostgreSQL `agent_tokens`에 원문 부재(정규식 `argos_[A-Za-z0-9_-]{40,}` 0건), 로그 0건 |
| T-SEC-03~05 | 만료·회전·폐기·레이트 리밋 | 만료 토큰 거부; 회전 유예 중 두 토큰 동시 세션; 폐기 → 활성 세션 5초 내 종료(FakeAgent가 `UNAUTHENTICATED` 수신) → 재접속 거부; 분당 61번째 세션 `RESOURCE_EXHAUSTED`, IP 인증 실패 21회 → 10분 차단 |
| T-SEC-06 | 토큰 보관·마스킹 | 평문 yml → WARN 1회; `token-file` 0600; 진단 번들·자가 진단 출력 grep `argos_****`만 |
| T-SEC-07·08 | TLS | testssl.sh 스크립트: TLS 1.1·CBC·RSA 키교환 거부; 호스트명 불일치 접속 실패; `allow-plaintext` 없이 평문 거부 |
| T-SEC-09 | 인증서 만료 메트릭·리로드 | 7일 남은 인증서 → 메트릭·알림; 파일 교체 → 새 인증서 핸드셰이크 |
| T-SEC-11~15 | 수집 상한·하드닝 | 가짜 에이전트 공격 5종(8장) → 거부 코드·카운터, 서버 RSS 증가 ≤ 200MB, 다른 인스턴스 적재 지연 ≤ 5초; 리플렉션 RPC 실패; 미인증 `SendTransactions` 거부 |
| T-SEC-20 | 환경 덤프 마스킹 | 시드 환경변수 → 덤프 결과 원문 0건, `****(len=N)`; 패턴 단위 30케이스 |
| T-SEC-21·50 | 명령 권한·객체 권한 | 역할 3 × 명령 8 매트릭스(C-279 (5) 진단 명령 포함); 타인 명령 결과 403; id UUIDv4 형식 |
| T-SEC-22·24 | 명령 결과 암호화·수명 | DB 직접 조회 평문 부재; TTL 60초 지난 명령 미실행; 연속 덤프 쿨다운 거부 |
| T-SEC-23 | 하드 캡 | 불허 키 푸시 → `rejected_keys`, 로컬 값 불변, 감사 로그; 허용 키 적용 |
| T-SEC-25 | 금지 접두사 | `java.*` 패턴 설정 → 무시 + WARN; 매칭 501개 패턴 비활성 |
| T-SEC-26 | 로그 PII | INFO 1만 요청 후 에이전트 로그 센티널 0건 |
| T-SEC-30 | 분류표 갱신 | 스키마(proto·DDL) 필드 목록과 02 문서 분류표 필드 목록 diff 테스트(새 필드 누락 시 실패) |
| T-SEC-31·32·34 | IP·user_id·쿼리스트링 모드 | 각 모드 저장값 단언; `masked` IP /24 검색; 기본에서 `?phone=` 저장 URL 부재 |
| T-SEC-33 | 삭제 API | user_id·IP 기준 삭제 → 조회 0건, 뮤테이션 상태 API, 감사 로그 |
| T-SEC-35·36 | 정규화 실패 안전·메시지 마스킹 | T-ACC-22 공유; 메시지 패턴 5종 마스킹, 지문 안정성(마스킹된 값이 달라도 같은 그룹) |
| T-SEC-37·38 | XFF·전파 헤더 | trusted-proxies 미설정 시 소켓 IP; `exclude-hosts` 호스트에 헤더 부재, 기본 `tracestate` Argos 엔트리 미주입 |
| T-SEC-39 | 템플릿 변수 | 금지 변수 참조 저장 거부, 변수 집합 스냅샷 |
| T-SEC-3A | 바인드 모드 | masked/partial/full 저장값, full 열람 권한·감사 |
| T-SEC-40~44 | 세션 | Playwright: `document.cookie`·localStorage 토큰 부재, Set-Cookie 플래그; 액세스 만료 401; 리프레시 재사용 → 전체 무효화; 로그아웃·역할 강등 즉시 반영; CSRF 토큰 없는 POST 403, 교차 Origin 403, 세션 id 재발급; WS 무인증 close 4401, 교차 Origin 거부, 로그아웃 후 1초 내 종료 |
| T-SEC-44c | 실서버 WS 세션 폐기(E2E) | 페이지 밖에서 세션을 폐기(API 로그아웃)하면 서버가 1초 안에 소켓을 끝내고(reauth 또는 close 4401) 페이지는 `/login?next=<현재 경로>`로 이동, 재접속 없음 |
| T-SEC-44d | WS 폐기 종료 경로 | 폐기된 세션(가족 중 어느 행이든)은 reauth 뒤 1초 안에 close 4401, 종료 요청 시 구독 종료·대기 프레임 폐기, 막힌 송신이 있어도 강제 종료(900ms)로 4401 지연 없음, 프레임은 한 번에 하나의 송신 작업이 순서대로 보냄 |
| T-SEC-45·46 | 헤더·CSP | 모든 응답 헤더 단언; E2E 전 실행 중 CSP 위반 리포트 0(`securitypolicyviolation` 수집) |
| T-SEC-47·48 | 부트스트랩·비밀번호 | 토큰 없이 마법사 403, 재사용 403, 관리자 존재 시 404; 11자 거부·12자 허용, 잠금·누진, bcrypt cost 12 |
| T-SEC-49 | 권한 매트릭스 생성 | OpenAPI 스펙 파싱 → 엔드포인트 × 역할 3 → 기대(2xx/403) 자동 생성 실행; `x-argos-role` 누락 엔드포인트 린트 실패 |
| T-SEC-51~54 | 채널 | 16 §8.1 금지 대역 URL 저장 거부 422 `webhook_destination_blocked`(14를 따름, ADR-0010 C-226 (3)), 해석한 IP 고정, 리다이렉트 미추종(ext-stub), 연결 3초·전체 5초, allow-cidrs 통과, 응답 본문 비노출; 채널 비밀값 DB 평문 부재·GET 마스킹·키 교체; 웹훅 서명 검증; 평문 SMTP 기본 거부 |
| T-SEC-55·56 | Actuator·레이트 리밋 | `/actuator/env` 404, prometheus 무인증 401; 429 + `Retry-After` |
| T-SEC-60~64 | UI 렌더링 | ESLint 규칙 테스트; 컴포넌트 테스트에 XSS 페이로드 → 텍스트 렌더; E2E 전역 훅(13장); CSV 셀 접두; 변조 URL 복원 |
| T-SEC-70~77 | 공급망 | SBOM 생성·컴포넌트 수 > 0·jar 내 존재·Trivy sbom Critical·High 0(예외 파일 대조); gitleaks 0; 2회 빌드 jar 해시 일치; `.env` 생성·0600, 금지 비밀번호 기동 실패; 노출 포트 = {8080, 9100}; 조회 계정 DDL 실패; `argos-deps.txt` 형식 |
| T-SEC-80~83 | 감사 | 이벤트 카탈로그 스냅샷(각 이벤트 발생 → 행 단언); 스키마 필드; DELETE/UPDATE API 부재 린트; 조회 계정 삭제 실패; syslog 포맷 |
| T-SEC-93 | 스위트 분리 실행 | `./gradlew securityTest`가 위 전부를 포함하고 CI 잡 이름 `security` |

PII 시드 grep(N-10c, DSN-18-09): 시드 트래픽 1만 요청 후 (a) ClickHouse `system.columns`에서 `type LIKE '%String%'`인 모든 컬럼에 대해 `SELECT count() FROM t WHERE col LIKE '%ARGOS_SEED%'` 자동 생성 실행, (b) PostgreSQL `pg_dump --data-only | grep -c ARGOS_SEED`, (c) 서버·에이전트 로그, (d) 알림 Mock 수신함, (e) 모든 CSV 내보내기 결과 → 전부 0.

ZAP(릴리스 전): `zaproxy/zap-stable` 컨테이너, 인증 컨텍스트(로그인 폼 + 쿠키 세션), OpenAPI 스펙 import로 API 스캔, 활성 스캔 정책 기본, 결과 Critical·High 0, Medium은 `docs/security/scan-<version>.md`에 사유. gRPC는 ZAP 대상 밖이며 T-SEC-11~15와 11 문서의 프로토버프 변이 퍼징(1.x)으로 보완.

## 13. E2E (Playwright) (DSN-18-10)

- 구조: `ui/e2e/specs/<screen>.spec.ts`(화면별), `ui/e2e/required/<screen>.yaml`(05 §2 필수 요소를 항목 ID·셀렉터·검증 방법으로 코드화 → 데이터 주도 테스트 `T-E2E-<screen>-<n>`), `ui/e2e/fixtures/`(auth, seedData, clock, ws).
- 픽스처: `auth`(API 로그인 → 쿠키, 역할별 3계정), `seedData`(저장소 생성기 1/1000 + 시드 트래픽 결과를 전역 셋업에서 1회 적재. 고정 날짜 대신 생성기 기준일(오늘 UTC)에 앵커를 두고 절대 범위는 매니페스트 `ui/e2e/.stack/seed-manifest.json`으로 테스트에 넘긴다. xlog 보존 30일 밖으로 밀려나지 않게 하려는 것, ADR-0010 C-170), `clock`(브라우저 `Date` 고정은 하지 않음. URL 절대 범위로 결정성 확보), `ws`(`page.routeWebSocket`으로 `/ws`를 가로챈다. 기본 `wsMode: 'stub'`은 14 §5 스텁이 응답하고 끊김·재접속·`reauth`는 스텁 제어(`drop()`·`close(code)`·`pause(ms)`·`reauth()`)로 만든다(ADR-0010 C-167 (3)). `test.use({ wsMode: 'server' })`인 spec만 실제 `/ws`로 프레임 단위 중계하며, 양방향 모두 클라이언트 프레임은 14 §5.2로, 서버 프레임은 UI 파서로 검사한다. `ui/e2e/README.md` WebSocket 절).
- 공통 훅: `page.addInitScript`로 `securitypolicyviolation` 이벤트 수집 배열과 `window.__xss` 감시. 모든 테스트 `afterEach`에서 `__xss === undefined`, CSP 위반 0 단언(T-SEC-62·46). 콘솔 에러 0.
- 필수 테스트 그룹: 로그인·전체 현황 기본 화면, 딥링크 5항(비로그인 복귀, 알림 링크 고정 범위·실시간 아님, 대상 필터, 마커, 1주 뒤 동일 데이터), 시간 범위 전역 상태(차트 드래그 → URL 변경 → 다른 화면 유지), 표 값 클릭 필터 칩, XLog 드래그 → 요약 → 목록 → 상세 → SQL 통계 이동(S-01 자동 부분), 트랜잭션 상세 필수 요소 전수, 액티브·인스턴스·스레드 덤프, 알림 규칙 편집·미리보기·템플릿, 알림 이력·ACK, 관리 화면(토큰 1회 표시·설정 변경 diff·되돌리기·킬 스위치 확인), 실시간 끊김 배지·재접속·로그아웃 시 WS 종료, i18n en/ko 전환(하드코딩 문자열 0은 린트), 키보드 조작(시간 이동·목록·상세), 1366×768 가로 스크롤 없음(모든 화면 `scrollWidth <= clientWidth`).
- 스크린샷 비교: 로딩·빈 상태·에러 상태 3종 × 화면, 핵심 화면 6종, 1366×768, 임계 0.1%, 폰트는 번들하지 않고 다이제스트 고정 Linux Playwright 이미지(`e2e:docker`)의 `system-ui` 스택으로 결정성을 얻는다(ADR-0010 C-169 (1)).
- 성능: XLog 10만 점 렌더 프레임 측정은 E2E가 아니라 `ui/perf/xlog-frame.spec.ts`(Chrome tracing, 16ms 이하, T-NFR-14), Lighthouse 초기 로드 2초.
- 샤딩 4, 재시도 0(15장), 트레이스·비디오는 실패 시만.

## 14. 사람 수락 체크리스트 (T-ACPT-nn ↔ S-nn)

각 체크리스트는 데모 프로파일(`docker compose --profile demo up`) 또는 WO 지정 환경에서 15분 안에 끝난다. 자동화된 부분은 E2E ID를 적고 사람은 "눈으로 확인" 항목만 수행한다.

| ID | 사람이 확인하는 것 | 자동화된 부분 |
|---|---|---|
| T-ACPT-01 | 알림 → 대시보드 → XLog 드래그 → 요약에서 공통 서비스 → 상세 SQL 비중 → SQL 통계까지 화면 전환 5회 이내, 10분 이내 | T-E2E xlog→detail→sql 경로 |
| T-ACPT-02 | 액티브 화면에서 8초 이상 요청 선택 → 스레드 스택 30초 내 표시, 상태별 그룹·트랜잭션 매칭 | T-SV 명령 왕복 |
| T-ACPT-03 | SQL Top N(1일) 1초 내, N+1 접힌 요약, 전수 수치(배치 제외) | T-ACC-12, T-NFR-07 |
| T-ACPT-04 | 배포 마커·버전별 p95 비교 표 | T-E2E service-version |
| T-ACPT-05 | 2-hop 트레이스 트리, 네트워크·대기 표시, 인스턴스 대시보드 점프 | T-ACC-05, T-E2E trace |
| T-ACPT-06 | 7일 힙 추세 1초, ZGC에서 GC 시간 알림 비발화 | T-ACC-25, T-E2E-instance-24(7일 범위는 14 §3대로 `metric_1m` + 끝 raw, `source=mixed`. `metric_1h`가 아니다, ADR-0010 C-234 (4)) |
| T-ACPT-07 | `--check` 표·종료 코드, 등록·토큰, 1대 적용, 비교 표 차이(CPU 3%p·p99 1ms), 자가 진단 0, 10분 | T-MX 스모크, T-NFR-01·03 |
| T-ACPT-08 | 서버 중단 중 앱 영향 없음(체감·p99), 복구 1분, 음영·유실 수 표시 | T-CH-001, T-ACC-18 |
| T-ACPT-09 | 배치 트랜잭션 구분 표시, HTTP 통계 비영향 | T-ACC-20 |
| T-ACPT-10 | 커넥션 대기 N초 + SQL M초 분리, 풀 알림 30초 내 | T-AG DBC, T-NFR-23 |
| T-ACPT-11 | 호스트별 타임아웃 통계, 액티브 "외부 호출 중" | T-AG 실패 분류 |
| T-ACPT-12 | user id 검색 3초, 로그 열기 링크, 미수집 모드 안내 | T-NFR-24, T-E2E search |
| T-ACPT-13 | 신규 에러 그룹 대표 스택 3클릭, 버전 분포 | T-E2E errors |
| T-ACPT-14 | 이상치 인스턴스 강조 30초, XLog 색 기준 전환 | T-E2E instances |
| T-ACPT-15 | 저트래픽 비발화, ACK 후 재알림 중지·복구 알림, 딥링크 복귀 | T-SV 상태 머신, T-E2E deeplink |
| T-ACPT-16 | 30개 앱 스크롤 없이, 밤사이 이력 한 목록 | T-E2E overview 1366 |
| T-ACPT-17 | 롤링 재기동 4대 알림 0, 마커 자동 | T-SV AgentBye·유예 |
| T-ACPT-18 | 설정 변경 사유·diff·결과 10초·되돌리기, 불허 키 거부, 감사 | T-SEC-23, T-NFR-25 |

## 15. 테스트 데이터·플레이키·커버리지·아티팩트

- **결정성**: 모든 생성기 시드 고정(기본 42), id는 시드에서 유도, 시간 범위는 절대값. 테스트는 `Instant.now()` 대신 주입 가능한 `Clock`을 쓴다(에이전트는 예외: `nanoTime` 측정은 범위 단언).
- **데이터 세트**: `tiny`(단위·CI E2E, 1/1000), `ci`(통합, 1/100), `full`(사내 전체 규모). 생성기 하나(`test/storage/generator`)가 모두 만든다.
- **플레이키 정책(DSN-18-13)**: 자동 재시도 금지. 3회 이상 간헐 실패한 테스트는 `@Tag("quarantine")`로 격리하고 이슈(`kind/bug`, `area/test`)와 소유자를 기록, 7일 안에 수정 또는 삭제. 격리 테스트는 결과를 보고하되 게이트에 쓰지 않는다. 격리 목록이 10개를 넘으면 릴리스 금지.
- **커버리지(DSN-18-14)**: JaCoCo·c8. 핵심 경로(agent-bootstrap, agent-core 전송·컨텍스트·자기 보호, 서버 collector·auth·command·마스킹·정규화) 라인 85%·브랜치 70%, 그 외 라인 70%. 수치는 게이트가 아니라 리뷰 지표. 계측 모듈은 통합 테스트 커버리지로 측정(에이전트 jar에 JaCoCo를 붙인 샘플 앱 실행).
- **아티팩트·보존**: JUnit XML, Playwright 트레이스(실패분), 매트릭스 `compat-report.json`·생성된 `docs/compatibility-matrix.md`, 벤치 보고서(`docs/bench/`, 저장소 커밋), soak·카오스 보고서(`docs/bench/`), SBOM 스캔 결과, 추적성 보고서(`traceability.md`). CI 아티팩트 90일, 저장소 커밋 보고서는 영구.
- **테스트 전용 설정 네임스페이스**: `argos.test.*`(에이전트), `argos.testing.*`(서버)는 릴리스 빌드에서 무시되며 그 사실을 T-BLD-010이 검증한다.

## 16. 요구 ↔ 테스트 대응표

### 16.1 정확성·비기능

| 요구 | 테스트 | 요구 | 테스트 |
|---|---|---|---|
| D-01~D-26 | T-ACC-01~26(10장) | N-01 | T-NFR-01 벤치 상대 CPU |
| N-02 | T-NFR-02 벤치 힙 + T-SOAK-001 기울기 | N-03 | T-NFR-03 벤치 p99 신뢰구간 |
| N-04 | T-NFR-04 기동(기본·heavy·CDS) | N-05 | T-NFR-05 카오스 보고서 판정 행 ← T-CH-001~003(ADR-0010 C-258 (4)) |
| N-06 | T-NFR-06 서버 부하 1시간 | N-07 | T-NFR-07 Q1·Q3·Q5·Q7·Q8(30일 데이터) |
| N-08 | T-ST-040 TTL·보존 변경 리허설 | N-09 | (설계 확인, 테스트 없음) |
| N-10a | ASVS 체크리스트 ↔ T-SEC 매핑 리뷰 | N-10b | T-SEC-70·71 + ZAP + `securityTest` 전부 |
| N-10c | T-NFR-10c PII 시드 grep(C-258 (4)) | N-10d | T-SEC-11~15 공격 5종 |
| N-11 | T-ACPT 설치(비참여자) | N-12 | T-NFR-12 에어갭 설치 |
| N-13 | T-MX 전부 | N-14 | T-NFR-14 XLog 프레임, Lighthouse |
| N-15 | T-SV-020 수집 지연(수신 → WS 1초, → 조회 5초) | N-16 | T-NFR-16 데모 60초(스크립트 측정) + 비참여자 2인 |
| N-17 | T-NFR-17 에어갭 패킷 캡처 egress 0 | N-18 | T-SOAK OOM 0 + ClickHouse 설정 단언 |
| N-19 | T-ST-050 B_* 실측 vs 공식 ±30% | N-20 | T-ACPT 백업·복구 리허설 |
| N-21 | T-ST-051 ClickHouse 이전 LTS → 현재 업그레이드 | N-22 | T-ST-052 마이그레이션 두 경로·10분·MV 4단계 |
| N-23 | T-SV-030 알림 지연 30초 | N-24 | T-NFR-24 ID 검색 응답 |
| N-25 | T-SV-031 설정·킬 스위치 10초(가짜 에이전트 50) | N-26 | T-NFR-26 메타스페이스·직접 메모리·스레드 |
| N-27 | T-AG-005 베이스라인 + T-NFR-04 heavy | N-28 | T-NFR-28 VT 반복 |
| N-29 | T-NFR-29 컨테이너 반복 | N-30 | T-NFR-30 premain 배너 |

### 16.2 보안

SEC-01~93 중 "자동" 검증 항목은 12장 T-SEC-nn과 1:1. "수동"(SEC-10 가이드, SEC-30 표 존재, SEC-76 권한 표, SEC-84 리허설, SEC-90~92 문서)은 Gate 체크리스트 항목으로 03 문서가 판정한다.

### 16.3 03 문서 DoD 불릿 ↔ 테스트

| 03 항목 | 테스트 |
|---|---|
| 2장 정적 분석 0 | `check`(Spotless·Error Prone·ESLint·tsc·ArchUnit T-AG-001~004) |
| 2장 분류표 갱신 | T-SEC-30 |
| 2장 입력 상한 | T-SEC-11, 각 모듈 단위 |
| 2장 외부 호출 없음 | T-NFR-17 + 정적(네트워크 클래스 참조 허용 목록, T-BLD-011) |
| 2장 SPDX·차용 코드 | Spotless 헤더 검사, `NOTICE` 린트 T-BLD-012 |
| 2장 셰이딩·SBOM | T-BLD-001~006(`verifyAgentJar`) |
| 3.1 전부 | T-AG-001~060, T-MX, T-NFR-01~04·26~30, T-SEC-06·20·23·25·26 |
| 3.2 전부 | T-SV, T-ST, T-API, T-ACC-03·12·13 |
| 3.3 전부 | T-UI, T-E2E, T-SEC-40·60~62 |
| 3.4 전부 | T-ACPT 설치, T-NFR-16·17, T-SEC-47·74·75, T-ST-052(업그레이드), T-CH-009(WAL 복구) |
| 3.5 전부 | 12장 |
| Gate 0 | P-1 T-AG+T-MX 축소, P-2 T-NFR-01~04(noop), P-3 전송 비교 보고서(벤치 하네스 `--exporter` 3종), P-4 T-ST Q1~Q20, P-5 T-NFR-14, P-6 T-AG-070 JPMS |
| Gate 1 | 16.1·16.2 M 항목 + T-SOAK + T-CH + T-ACPT M 범위 + 매트릭스 지정 조합 |
| Gate 1.5 | + T-NFR-16·17, T-SEC-70~73 릴리스 파이프라인, ZAP |
| Gate 2 | 전부 + 침투 체크리스트(사람) + 보안 릴리스 모의 훈련 기록 |

## 17. 설계 결정

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-18-01 | 테스트 ID 접두 체계와 요구 태그, CI가 추적성 보고서 생성·diff | 문서만 | 요구 ↔ 테스트 누락을 기계가 잡는다 | 03 전부 |
| DSN-18-02 | 소스 세트·태스크 분리, PR 게이트 ≤ 25분 | 단일 `test` | 느린 테스트가 PR을 막지 않고, 외부 기여 PR이 사내 자원 없이 돈다 | O-Q02 |
| DSN-18-03 | 샘플 앱 7종 + ext-stub이 유일한 에이전트 통합 픽스처. Mock 서블릿 환경 금지(D-26 단위 제외) | Mock 컨테이너 | 실제 Tomcat·Spring 디스패치 동작이 검증 대상 | F-A28, D-04 |
| DSN-18-04 | 에이전트 테스트는 FakeCollector(인프로세스 gRPC)와 대조, 서버 테스트는 가짜 에이전트와 대조. "보낸 수"가 기준값 | 양쪽 실제 | 책임 분리, 결정성 | D-13 |
| DSN-18-05 | 변환 클래스 베이스라인 파일을 저장소에 커밋, 추가 시 실패 | 로그만 | 허용목록 밖 변환을 PR에서 잡는다 | F-A07, N-27 |
| DSN-18-06 | 정확성 테스트는 D-nn과 번호 1:1, 경량판은 매 커밋 | 선택적 | 규칙 하나당 테스트 하나를 보장 | D-01~26 |
| DSN-18-07 | 벤치는 open model·A-B-A-B-A-B·신뢰구간, 변동계수 2% 초과 시 INVALID | 단일 실행 | 1ms·5% 수준 차이를 잡음과 구분 | N-01~04 |
| DSN-18-08 | 카오스는 toxiproxy + docker 조작 | 수동 | 재현 가능·CI 실행 가능 | N-05 |
| DSN-18-09 | PII·XSS 시드는 센티널 `ARGOS_SEED` 포함, 저장소 전 컬럼 LIKE 스캔 | 필드별 단언 | 새 필드가 생겨도 유출을 잡는다 | N-10c, SEC-62 |
| DSN-18-10 | E2E 필수 요소는 YAML 데이터 주도, 05 §2 항목 ID와 1:1 | spec에 하드코딩 | 05 문서 변경이 테스트 변경을 강제 | 03 3.3 |
| DSN-18-11 | 매트릭스·벤치·카오스·soak은 사내 self-hosted 신뢰 브랜치 전용, 포크 PR은 GitHub-hosted만 | 공용 러너 | O-S05 격리 | O-S05 |
| DSN-18-12 | 저장소 생성기·러너는 Java(ClickHouse 클라이언트 공유), 스케일 파라미터로 CI·전체 겸용 | Python | 툴체인 단일화, 라이터 경로 재사용 | P-4 |
| DSN-18-13 | 자동 재시도 금지, 격리 7일, 격리 10개 초과 시 릴리스 금지 | 재시도 3회 | 플레이키가 정확성 신뢰를 갉아먹지 않게 | 03 1장 |
| DSN-18-14 | 커버리지는 리뷰 지표(핵심 85/70, 기타 70), 게이트 아님 | 게이트 | 숫자 맞추기용 테스트 방지 | - |
| DSN-18-15 | 테스트 전용 설정 `argos.test.*`는 릴리스 빌드에서 무시되고 그 사실을 테스트 | 항상 활성 | 운영 JVM에 테스트 훅 노출 금지 | SEC |

## 18. 미결·가정

| # | 항목 | 가정·처리 |
|---|---|---|
| 1 | 상용 DB(Oracle 사내·Tibero·Altibase·CUBRID·DB2) 확보 | 미확보 시 △ 표기. `gvenzl/oracle-free`로 Oracle 기본 검증은 가능하다고 가정(착수 시 이미지 라이선스·가용성 확인) |
| 2 | 벤치 머신 2대(앱·부하기, 같은 L2, governor 고정) | 사내 제공 전제. 가상 머신이면 CPU 핀닝·전용 호스트 필요 |
| 3 | 측정 잡음 임계(off CV 2%, p99 신뢰구간) | off CPU CV ≤ 2%는 상수로 유지하고, 상대 CPU 95% 신뢰구간 반폭 ≤ 1.5pp를 회귀 비교(7.7 WARN)의 보조 유효 조건으로 둔다(근거: 3회차·CV 2%의 MDE 4.57pp로는 WARN 1.5pp를 검출 못 함). 첫 유효 전용 장비 실행 전까지는 보고만 하고, 그 실행의 `bench.sh noise` 결과로 최종 보정한 뒤 강제한다(ADR-0010 C-252 (1)) |
| 4 | k6(AGPL)·toxiproxy(MIT)·ZAP(Apache-2.0)·testssl.sh(GPL) | 모두 개발 도구 전용, 배포물 미포함. `docs/licenses/dev-only.md` 기록 |
| 5 | `-XX:+BytecodeVerificationLocal`이 JDK 25에서 유지 | 착수 시 `-XX:+PrintFlagsFinal` 확인 |
| 6 | 가상 스레드 CPU·alloc이 -1(예외 아님) | JDK 21·25 실측 후 DSL `isMissing()` 구현 조정 |
| 7 | `GC.class_histogram`의 `io.argos.` 합계가 힙 상주의 충분한 근사 | 셰이딩 패키지(`io.argos.agent.shaded.`) 포함. 바이트 배열 등 공유 객체는 자가 진단 `direct_memory_bytes`·큐 바이트로 보완 |
| 8 | Boot 2.7 × JDK 25 | 미검증(△)으로 실행만 |
| 9 | 매트릭스 전체 2시간·nightly 4시간 예산 | 병렬도 4 기준. 러너 사양에 따라 조정 |
| 10 | Tomcat manager API로 WAR 재배포 50회 | 매트릭스 컨테이너에 manager 앱 활성 |
| 11 | ZAP의 WebSocket 커버리지 | 제한적. WS는 T-SEC-44 자체 테스트가 주 |
| 12 | 에어갭 패킷 캡처 방법 | 격리 네트워크 네임스페이스에서 `tcpdump` 외부 목적지 0건. 17 문서와 조율 |

## 19. 다른 설계 문서에 요구하는 것

| 대상 문서 | 요구 | 이유 |
|---|---|---|
| 10 에이전트 | 테스트 전용 프로퍼티 네임스페이스 `argos.test.*`(릴리스 빌드 무시): `exporter=file:<dir>|noop|grpc`, `faults=<spec>`(advice-throw·transform-error·helper-nocdef), `debug.transform-log=<file>`(변환 클래스·onError·ClassCircularityError 기록), `selfdiag-file=<file>`(개발 빌드에서만 자가 진단 스냅샷을 그 파일에 씀, WO-17 뒤에는 하네스가 `SELF_DIAG` 명령 경로도 씀, ADR-0010 C-95) | 5.4·5.6·5.7·5.9 |
| 10 에이전트 | 자가 진단 결과에 `threadlocal_contexts_live`, `active_registry_size`, `weakmap_size`·`weakmap_entries`(C-121 (2)), `agent_threads_cpu_seconds_total`, `direct_memory_bytes`, `premain_ms`, 모듈별 `disabled`·에러 카운트, 드롭·제외·orphan 카운터 | 5.9, 7.4, T-ACC |
| 10 에이전트 | 10 §11 '에이전트 자기' 메트릭에 다음을 등록: `argos_agent_scope_chain_cut_total`(한 스레드 미종료 activate 64개에서 체인 절단)·`argos_agent_sql_outside_tx_total`·`argos_agent_transactions_leaked_total`·`argos_agent_transactions_unanchored_total`·`argos_agent_service_dictionary_overflow_total`·`argos_agent_profile_dropped_total`(ADR-0010 C-122), 전송·로그 자기 카운터 `argos_agent_batches_sent_total{kind}`·`argos_agent_batch_retries_total{kind}`·`argos_agent_batches_dropped_total{kind}`·`argos_agent_server_dropped_items_total{kind}`·`argos_agent_session_established_total`·`argos_agent_session_rejected_total`·`argos_agent_session_messages_dropped_total`·`argos_agent_dictionary_entries_sent_total`·`argos_agent_transport_up`·`argos_agent_clock_offset_ms`·`argos_agent_log_dropped_total`·`argos_agent_library_log_suppressed_total`(WO-11), `argos_agent_user_id_skipped_total{reason}`(C-165 (3)·C-237 (4)), `argos_agent_registry_overflow_total{registry}`·`argos_agent_registry_getter_errors_total{registry}`(C-185 (4)) | 5.8·5.9·10장 |
| 10 에이전트 | 에이전트 스레드 이름 접두 `argos-` 고정, `ArgosThread` 서브클래스 | 5.8 |
| 10 에이전트 | 결측 값은 proto optional 부재로 표현(0 금지) | DSL `isMissing()` |
| 11 프로토콜 | proto 스텁을 별도 Gradle 아티팩트(`argos-proto`)로 발행해 FakeCollector·가짜 에이전트가 의존 | 5.3, 8장 |
| 11 프로토콜 | 시계 오프셋 측정 필드(`sent_at`·`received_at`)와 `batch_seq`가 테스트에서 주입 가능 | T-ACC-02·13 |
| 12 서버 | 테스트 전용 설정 `argos.testing.*`: 상한·쿼터 축소값, 실패 주입(5xx·RESOURCE_EXHAUSTED·MV 실패), WAL 경로 오버라이드, 야간 정합 검사 즉시 실행 API | 8장, T-ACC-13·14, T-CH-004 |
| 12 서버 | 수집 상태 API에 `gaps[]`, 드롭 사유별 카운터, 늦은 도착·시계 보정 수 | T-ACC-06·15·18 |
| 12 서버 | 알림 채널 Mock(웹훅 수신기·SMTP 수신기)을 테스트 프로파일에 포함 | T-SV-030, PII 수신함 |
| 13 저장소 | DDL·롤업 SELECT 파일 경로를 생성기가 읽어 스키마를 단일 소스로 | 9장 |
| 13 저장소 | Q1~Q20 쿼리 파일과 기준값을 13 문서가 소유하고 18은 러너만 | 9장 |
| 14 API | 응답에 `source`, `shown/total`, `profile_status`, `gaps` 필드 | T-API, T-ACC |
| 15 UI | `data-testid` 규약(05 §2 항목 ID 기반), i18n 키로 텍스트 단언, 앱이 `window.__xss`를 정의하지 않음, dev 빌드 CSP `report-uri` 로컬 엔드포인트, `?kiosk` 등 URL 상태 스키마 공개 | 13장 |
| 17 배포·운영 | Compose `test` 프로파일(toxiproxy·ext-stub·채널 Mock 포함), 에어갭 테스트용 격리 네트워크 절차, 설치 스크립트가 노출 포트·`.env` 권한을 테스트 가능하게 | 11장, T-NFR-12·17, T-SEC-74·75 |
| 19 빌드·릴리스 | 2.2 태스크·소스 세트 정의, CI 잡 분리와 self-hosted 라벨(`argos-matrix`·`argos-bench-*`·`argos-storage`), 포크 PR 격리, 아티팩트 보존 90일, 추적성 보고서 생성 단계, 2회 빌드 해시 비교, `verifyAgentJar`를 `shadowJar` finalizer로 | 2장, 15장 |
| 03 완성 기준 | Gate 표의 각 행에 이 문서의 테스트 ID를 증빙으로 추가(PM 반영) | 16.3 |
| 04 작업 지시서 | WO 수락 기준을 테스트 ID로 적고, WO-01(샘플 앱)·WO-18(매트릭스·벤치)에 4·6·7장을 입력으로 | 전체 |

## 부록 A. 테스트 카탈로그 (ID 예약)

WO 수락 기준은 아래 ID를 인용한다. 번호는 예약이며 구현 시 세부 케이스는 `T-AG-031a`처럼 접미사로 늘린다. 카탈로그 ID가 대문자로 끝나면(`T-SEC-3A`) 접미는 소문자 한 글자를 더 붙이고(`T-SEC-3Aa`), 번호 부분의 문법은 `[0-9]+[A-Z]?[a-z]?`이며 소문자 접미를 떼어 카탈로그 ID를 찾는다(ADR-0010 C-182). 10·12·13·14·15 문서가 자기 영역의 ID를 추가·세분할 수 있고, 이 부록은 PM이 통합 시 갱신한다.

카탈로그 규칙(WO-53, `./gradlew checkTraceability`, test/README.md 6장): 시험 소스·결과·`test/traceability/evidence.yaml`에 쓰인 테스트 ID는 모두 이 문서 표의 첫 열에 있어야 한다(R1). 첫 열은 ID 하나, `~` 범위(`T-ST-001~020`, 시작 번호의 자릿수 유지), `·` 목록(`T-SEC-01·02`), 접미 문자 범위·목록(`T-SV-010a~v`, `T-AG-052a~k·p~s`), 화면 이름이 있는 E2E ID(`T-E2E-stats-1~10`), 쉼표 목록(`T-NFR-01~04, 26~30`)으로 쓰고, ID 뒤 괄호(`T-NFR-30 (부착 시험)`)는 같은 ID의 변형 표기다. 접미 ID(ADR-0010 C-122·C-182)는 자기 행이 있어야 한다. **분할 표시**: 내용 열이 `(분할)`로 시작하는 행은 그 접미 ID들이 카탈로그 ID 하나를 나눠 덮는다는 뜻이다. 그 행의 접미 ID가 마지막 결과에서 모두 PASSED이면 카탈로그 ID를 전체(full (split))로, 하나라도 아니면 부분으로 센다. `(분할)`이 없는 접미 ID는 언제나 부분 검사다. 셸 스위트(run-all.sh 4종·`deploy/test/verify-release.test.sh`)의 결과는 WO-53부터 TAP 파일로 traceabilityReport가 읽는다. `composeSmoke`·`demoSmoke` 안의 검사는 여전히 보고서 밖(사람 확인 기록)이다.

### A.1 에이전트 (T-AG)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-001 | Advice 클래스에 람다·invokedynamic 없음(ArchUnit) | 변환 검증 | F-A15 |
| T-AG-002 | Advice에 `skipOn`·`readOnly=false`·`MethodDelegation` 참조 없음 | 변환 검증 | F-A15 |
| T-AG-003 | Advice에 `synchronized`·블로킹·리플렉션·`new Throwable()` 없음 | 변환 검증 | F-A15, N-01 |
| T-AG-004 | `TraceContext`·step 빌더 필드 타입이 bootstrap·primitive·String만 | 변환 검증 | F-A36 |
| T-AG-005 | 변환 클래스 목록 = 베이스라인, `onError`·`ClassCircularityError` 0 | 변환 검증 | N-27 |
| T-AG-005a | (WO-15, ADR-0010 C-232 (2)) executor 모듈 설치기가 그 모듈의 허용목록 JDK 클래스만 변환하고 변환 오류 0(`JdkInternalsWitnessTest`). 실앱 베이스라인(T-AG-005)은 허용목록 밖 Executor·생성 클래스(`$$Lambda`·CGLIB·프록시) 없음으로 읽고, 실행 측 앱 Runnable/Callable 구현체 추가는 정상 | 변환 검증 | N-27, F-A07 |
| T-AG-006 | `-XX:+BytecodeVerificationLocal`로 샘플 앱 기동·요청 정상 | 통합 | F-A15 |
| T-AG-010 | 요청 1건 → 트랜잭션 1건, 서비스 이름 `GET /api/orders/{id}` | 통합 | F-A01·A02 |
| T-AG-011 | 디스패치 5종(예외·404·sendError·forward·async) 각 1트랜잭션, `/error` 0, 최종 상태 | 통합 | F-A28, D-04, D-21 |
| T-AG-012 | 제외 규칙 기본값 100회 → 트랜잭션 0, 카운터 100 | 통합 | F-A23, D-19 |
| T-AG-013 | 폴백 서비스 이름 정규화(`/api/x/12345` → `/api/x/{*}`), 사전 10,001번째 → `_other_` | 통합 | F-A29 |
| T-AG-014 | 쿼리스트링 기본 제거·whitelist·full 모드 | 통합 | SEC-34 |
| T-AG-015 | 멀티 웹앱 컨텍스트 경로 접두 | 매트릭스 | F-A36 |
| T-AG-016 | SSE 첫 flush 종료·streaming 플래그, WS 101 종료, max-duration 강제 종료 | 통합 | F-A34 |
| T-AG-017 | 헤더 화이트리스트·user id 모드(off/plain/hashed)·IP 모드 3종·XFF trusted-proxies | 통합 | SEC-31·32·37 |
| T-AG-020 | Spring MVC `bestMatchingPattern` 읽기, Spring 없는 앱 `HttpServletMapping` 폴백 | 통합 | F-A02 |
| T-AG-030 | JDBC: prepareStatement SQL 캡처, execute exec_ms, fetch_ms·rows 분리 | 통합 | F-A03 |
| T-AG-031 | 래퍼 4단 중첩에서 SQL step 1개, `sql_count` 1 | 매트릭스 | D-24 |
| T-AG-032 | `getConnection` DBC step(풀 이름), COMMIT·ROLLBACK step, 배치 step | 통합 | F-A03 |
| T-AG-033 | 바인드 파라미터 masked/partial/full, 타입 화이트리스트, LOB 비접근, 256자·64개 | 통합 | F-A04, SEC-3A |
| T-AG-034 | 정규화 50케이스(`normalization-cases.yaml`), `<unparsed>` | 단위 | D-22, SEC-35 |
| T-AG-035 | JDBC URL 파서 9벤더(Tibero·Altibase·CUBRID 포함) | 단위 | F-A03 |
| T-AG-036 | 트랜잭션 밖 SQL은 미기록 + `sql_outside_tx_total` | 통합 | D-20 |
| T-AG-040 | Advice 예외 주입 → 앱 2xx, 에러 카운터 증가 | 통합 | F-A15 |
| T-AG-041 | transform 오류 11회 → 모듈 disabled, WARN 1회, 타 모듈 정상 | 통합 | F-A15 |
| T-AG-042 | `exclude-classes` 글롭 → 변환 로그에 부재 | 통합 | F-A15 |
| T-AG-043 | 킬 스위치 1단(`argos.enabled=false`) 즉시 return, 2단(`agent.disabled`) 미설치 | 통합 | F-A15 |
| T-AG-044 | 초기화 예외 주입 → 앱 정상 기동, 로그만 | 통합 | F-A15 |
| T-AG-045 | 로그 디렉터리 읽기 전용 → stderr 폴백 분당 ≤ 10줄 | 통합 | F-A15 |
| T-AG-046 | retransform 상한(클래스 50·분당 1회) | 통합 | F-A15 |
| T-AG-050 | 재진입: `argos-` 스레드 기원 step 0, 셰이딩 클래스 미변환 | 통합 | F-A15 |
| T-AG-051 | Executor 허용목록 밖 미변환, `remove()`·`cancel()` 보존, 병렬 스트림·`ThreadPerTaskExecutor` 전파 | 통합 | F-A07 |
| T-AG-052 | CompletableFuture·@Async 하위 step이 부모에 결합, 풀 스레드 재사용 오염 0 | 통합 | F-A07 |
| T-AG-053 | 컨텍스트 누수 4종(5.9) | 통합·매트릭스 | N-02 |
| T-AG-054 | 가상 스레드: 트랜잭션 수 동일, CPU·alloc 결측, 이름 사전 ≤ 1,000, 덤프에 VT 포함 | 매트릭스 | F-A30, D-23 |
| T-AG-051a~n | (WO-15, ADR-0010 C-232 (1)(8)) a: 허용목록 Executor·JDK 작업 클래스만 규칙별 매칭, 밖(앱·Netty·Reactor·JDK 래퍼)은 미매칭, `execute`·풀 훅만(`remove` 아님), Spring 풀 하위 클래스는 훅 재정의한 것만 / b~d: JDK 허용목록(8~25 이름)이 무시 목록을 통과, 다른 `java.util.concurrent`·FJ 내부는 계속 무시 / e: TPE·STPE `execute`·`submit`·`schedule`·`invokeAll` 전파 / f: 래핑 없음, `remove(task)`·`ScheduledFuture.cancel()/remove()` 보존 / g: ForkJoinPool `execute`·`submit`·`invoke`·`fork` / h: commonPool 병렬 스트림 전 원소(작업자 포함) / i: `ThreadPerTaskExecutor`(JDK 21+, 가상·플랫폼) / j: 허용목록 밖 Executor는 일반 작업 미전파 / k: Netty·Reactor·컨테이너·JDK 내부 작업 클래스에 컨텍스트 없음 / l: U-12 내부 증인(TaskRunner·doExec·fork·어댑터) / m: (실앱 스위트) `remove()`·`cancel()` 응답이 에이전트 유무와 같음 / n: (실앱) `newVirtualThreadPerTaskExecutor` 분기가 트랜잭션에 결합 | 단위·통합 | F-A07 |
| T-AG-052a~k·p~s | (WO-15, C-232 (1)(8)) a: `*Async` 8종이 기본·허용목록·밖 Executor에서 호출자 트랜잭션에 결합, `async.step=true`면 스테이지마다 ASYNC step / b: 동기 `thenApply`는 완료 스레드에서 등록 표지 없이, 트랜잭션 밖은 미부착·끝난 트랜잭션 미활성 / c: 풀 스레드 재사용 1,000회 교대 오염 0 / d: 작업 1만 개 실행 뒤 저장소 잔여 0 / e: TPE 훅(람다 작업) 실패 경로·ASYNC step·끝난 트랜잭션 미활성 / f: U-12 CompletableFuture 내부 증인 / g·h: (실앱, boot2@8·boot3@17/21/25·boot4@21) executor·supplyAsync·@Async SQL이 요청 트랜잭션 step, `async.step=true`면 ASYNC step 아래 / i: 요청 작업을 돌린 풀 스레드의 무관 작업은 step 0, `sql_outside_tx_total` 정확히 증가 / j: VT `SimpleAsyncTaskExecutor`의 @Async 결합 / k: `sql_count`·`sql_time`·`dbc_wait` 동시 갱신 유실 0(8스레드) / p: 작업 클래스 필드 `argos$ctx`·`ContextCarrier`(구버전 class 파일 포함) / q: 실행되지 않은 JDK 작업 1만 개가 GC 뒤 폴백 맵에 0 / r: 폴백 맵·주입 작업이 웹앱 로더를 붙잡지 않음 / s: 필드 주입 제외(bootstrap·Serializable·record·enum·인터페이스·named module·retransform)와 약참조 맵 폴백 | 단위·통합 | F-A07, N-02 |
| T-AG-054m~q | (WO-15, C-232 (8), 실앱 SAMPLE_VT, boot3@21/25·boot4@21) m: 같은 배치의 트랜잭션 수 = 플랫폼 실행 / n: `cpu_time_ms`·`alloc_bytes` 부재(0 아님)·`virtual_thread`·flag 비트 1(T-ACC-23n과 같은 시험) / o: U-16 Tomcat 가상 요청 스레드 `tomcat-handler-<n>` 정규화 / p: 2,000요청 뒤 스레드 이름 사전 ≤ 1,000 / q: 실행 중 요청의 액티브 스냅숏에 가상 스레드 | 통합 | F-A30, D-23 |
| T-AG-054r | (WO-17, ADR-0010 C-235 (5)) 덤프 항목의 가상 스레드: JDK 21·25 실앱의 THREAD_DUMP에 가상 스레드 요청이 `virtual=true`와 실행 중 `tx_id`로 들어가고 THREAD_STACK(tx_id)이 같은 스레드·스택(`ThreadDumpVirtualTest`). JDK 8·11·17은 가상 스레드 출처 unavailable(10 U-2) | 통합 | F-A30, F-A12 |
| T-ACC-23m·23n | (WO-15, C-232 (8), 에이전트 측) m: 플랫폼 스레드에서는 CPU·할당을 잼(대조) / n: 가상 스레드에서는 `cpu_time_ms`·`alloc_bytes` 필드 부재·VT 플래그(`AsyncPropagationTest`) | 통합 | D-23 |
| T-AG-055 | WebClient `block()` 지점 전파, WebFlux 앱 메트릭만 | 통합 | F-A33 |
| T-AG-056 | HTTP 클라이언트 6종 step·헤더 주입, 실패 분류 3종(원인 기준: 연결·응답을 가리지 않고 시간 초과는 TIMEOUT, 거부·도달 불가는 CONNECT_FAIL, 5xx는 HTTP_5XX, ADR-0010 C-223 (3)) | 통합 | F-A05 |
| T-AG-057 | 기존 `traceparent` 보존, `tracestate` 벤더 엔트리, `exclude-hosts`. 나가는 `traceparent`의 parent-id는 호출자 트랜잭션 자신의 span id(외부 호출 step은 span이 아님, ADR-0010 C-223 (2)) | 통합 | F-A32, SEC-38 |
| T-AG-056a~d | (WO-14 세분, ADR-0010 C-223 (9)) a: 실패 분류(원인 기준, 원인 체인 8단계, 순환·던지는 `getCause()` 안전, Netty `ConnectTimeoutException`도 TIMEOUT C-223 (3)) / b: HOST 사전 원문 `scheme://host:port`(C-142)·step detail(쿼리·프래그먼트·`;` 매개변수 제거, 4KiB 절단) / c: HTTP step(이름·대상 = HOST id, 상태·실패, 리프 step, 외부 호출 합계 동시성 정확) / d: 배치의 WO-14 필드(`incoming_trace`·부모 span·`caller_app_id`·`ext_count`/`ext_time_ms`). 모듈 단위 시험은 접미사 `m` | 단위 | F-A05, C-142 |
| T-AG-057a~d | (WO-14 세분, C-223 (9)) a: `traceparent` 파싱·생성(55자, 입력 256자 상한, 나가는 parent-id = 트랜잭션 span id, C-223 (2))·보존한 앱 `traceparent`를 step detail에 덧붙임 / b: `tracestate` 검사(512자·32멤버 초과는 통째로 버림)·`argos` 엔트리 형식·`caller_app_id` / c: 들어온·나가는 전파(앱 `traceparent` 보존, `argos-state.hosts`일 때만 `argos` 엔트리, 첫 ServerHello 전 엔트리 없음) / d: 서블릿 들어온 헤더(`traceparent` 없으면 `tracestate` 안 읽음, 여러 줄 513자·32줄 상한). 모듈 단위 시험은 접미사 `m` | 단위 | F-A32, SEC-38 |
| T-AG-056m | (WO-16, ADR-0010 C-224 (1)·C-229 (2), 클라이언트 모듈 단위) OkHttp 3.14.9·4.12.0 `callTimeout`: 취소된 호출 + `Call.timeout()` 설정 + 경과 ≥ timeout − min(20ms, timeout/2)이면 TIMEOUT, 앱이 받는 예외는 바꾸지 않음(`OkHttpCallTimeoutTest`). 다른 클라이언트 모듈의 단위 시험도 이 접미사를 쓴다 | 단위 | F-A05 |
| T-SEC-38 | (에이전트 측 보안, WO-14) 실제 샘플 앱·ext-stub에서 클라이언트별 `exclude-hosts` 호스트에 두 헤더 부재, 기본 설정에서 `tracestate` `argos` 엔트리 미주입(`PropagationHeadersTest`) | 통합 | SEC-38 |
| T-SEC-38a | (WO-14 세분) 호스트 글롭(`*`·`?` 대소문자 무시, 정확 호스트·IP·IPv6·끝 점, 글롭 256개·256자 상한, 역추적 없는 선형 매칭)·기본값(글롭 없음 = 매칭 없음, `argos` 엔트리 없음)·`argos-state.hosts` 밖으로 들어온 `argos` 엔트리 미전달. 모듈 단위 시험은 `T-SEC-38m` | 단위 | SEC-38 |
| T-AG-058 | `@Scheduled`·Quartz·Spring Batch Step → kind=BATCH, 청크 요약 | 통합 | F-A24 |
| T-AG-060 | 로그 허용목록: ERROR 0, 허용 외 WARN 0, stdout/stderr 0바이트 | 통합 | F-A35 |
| T-AG-061 | 전수 통계 10초 창 집계가 실제 실행 수와 일치 | 통합 | F-A22, D-12 |
| T-AG-062 | JVM·풀·Tomcat 메트릭이 JMX off에서 수집, GC 이름 매핑표 전부 | 통합·매트릭스 | F-A09·A10, D-25 |
| T-AG-063 | cgroup v1·v2 한도 기준 사용률, `container_*` 지표 | 매트릭스(컨테이너) | F-A11 |
| T-AG-064 | 느린 스택 캡처 상한 10·깊이 64·일괄 getThreadInfo·비용 보고 | 통합 | F-A19 |
| T-AG-065 | MDC 주입 4프레임워크, 앱 `MDC.clear()` 무영향. Log4j 2는 garbage-free 맵에서 충족(기본 맵은 1.0 제약, ADR-0010 C-237 (1)) | 통합 | F-A20 |
| T-AG-066 | 버전 태그(설정·매니페스트), env 태그 필수 | 통합 | F-A21·A25 |
| T-AG-067 | AgentBye 후 1초 플러시, 서버 수신 | 통합 | F-A26 |
| T-AG-068 | `--check` 표·종료 코드(연결·TLS·토큰·시계·JDK) (WO-19: 릴리스 jar `CheckCliTest` 정상 0·토큰 거부 1·신뢰 못 하는 CA 1·시계 2초 WARN 0·연결 실패 1·사용법 2, `--json`·`--classpath shop-boot3.jar`, 8u242는 JRE 경로가 있을 때만) | 통합 | F-A27 |
| T-AG-069 | 하드 캡: 불허 키 거부·허용 키 적용 | 통합 | SEC-23 |
| T-AG-070 | JDK 17·21·25 `HttpURLConnection`·`ThreadPoolExecutor`·`CompletableFuture` 계측 `IllegalAccessError` 0 | 매트릭스 | F-A31 |
| T-AG-071 | 전송: in-flight ≤ 4, `isReady` 백프레셔, 큐 초과 드롭·카운터, `batch_seq` 단조, 8u252 TLS | 통합 | DSN-02-11 |
| T-AG-072 | 환경 덤프 마스킹 30케이스 + 시드 0건 | 통합 | SEC-20 |
| T-AG-073 | (WO-11, ADR-0010 C-147) 11 §16 프로토콜 계약 스위트 `ProtocolContractTest`: 계약 벡터(`contract/argos-v1-vectors.json`)로 스크립트 에이전트 대 FakeCollector(세션 순서·seq·중복 제거·ack·시계·상태 코드·트레일러). 시험 소스는 아직 ID 태그 없이 `req:DSN-11-01·02` | 통합 | DSN-11-01, DSN-11-02 |
| T-AG-053a | (쌍 15 마무리, ADR-0010 C-240 (6)) 모든 `ContextStore`가 약한 맵 항목 예산 하나를 나눠 쓴다(기본 100,000 = 측정값 74 B/항목으로 약 7.06 MiB, 10 §14 기타 12 MB 안): 예산을 넘는 새 키는 어느 저장소에서든 버리고 저장소·예산 양쪽에 셈, 저장소별 상한 유지, 값 교체는 새 단위를 쓰지 않고 제거·정리는 단위를 돌려준다(`ContextStoreTest`) | 단위 | N-02 |
| T-AG-059a~d | (WO-19, ADR-0010 C-222 (1)·C-237 (6)) a: 예외로 끝난 트랜잭션에 최상위 ERROR step 하나(CLASS 이름, 요약 모드에서는 없음, `getStackTrace` 실패에도 트랜잭션 종료, `ErrorStepTest`) / b: ERROR step 프레임은 `capture.stack-depth` 앞쪽, 30개 상한(`ErrorFrameAssemblerTest`) / c: `error_top_frame_id` = 첫 앱 프레임(줄 번호 없는 FRAME id, 전체 스택 탐색, 에이전트 자신 제외, 패키지 접두는 세그먼트 단위, 원격 `instrumentation.app-packages` 즉시 적용, `TopFrameTest`·`AppPackagesPushTest`) / d: Throwable 없는 에러 상태(sendError 500·에러 클래스 문자열)는 ERROR step 없이 에러 표시, 실앱(`ErrorStackE2eTest` boot3@21·boot2@8) | 단위·통합 | F-A06, F-U07 |
| T-AG-064a~g | (WO-19, ADR-0010 C-240) a: 사이클당 트랜잭션 ≤ 10, 트랜잭션당 표본 ≤ 5, 간격(`transaction.slow-stack.interval-ms`) 뒤에만 새 표본 / b: 플랫폼 스레드는 사이클당 일괄 `getThreadInfo(long[], depth)` 1회 / c: 깊이 64(`transaction.slow-stack.depth`), STACK step은 요약하지 않음 / d: 가상 스레드는 배치 밖에서 `Thread.getStackTrace`로 하나씩(`SlowStackVirtualThreadTest` JDK 21·25) / e: 사이클 비용 → `argos_agent_stack_capture_seconds_total`, 원격 `enabled=false` 다음 틱 정지·비용 초과 자동 비활성(`SlowStackWatcherTest`, 실앱 `SlowStackE2eTest` boot3@21 SAMPLE_VT) / f: 에이전트 스레드 CPU가 1분 창에서 호스트의 1% 초과 → `normal-rate` 절반·`SELF_CPU_HIGH` 1회·WARN, 5분 평온 뒤 복귀, 서버 스로틀과 낮은 쪽 우선(`OverheadMonitorTest`) / g: (쌍 15 마무리, C-240 (3)) 개발 빌드 전용 키 `argos.test.overhead-monitor=off`는 OverheadMonitor를 argos-watch 작업에서 뺀다, 릴리스 빌드는 모든 출처에서 T-BLD-010 WARN과 함께 버린다(`ConfigLoaderTest`·`OverheadMonitorTest`), 하네스는 `normal-rate=1.0` 전제 실행에만 켠다(`HarnessPartsTest`) | 단위·통합 | F-A19, N-01, DSN-18-15 |
| T-AG-066a~d | (WO-19) a: 매니페스트 `Implementation-Version` → `app.version`(Hello·모든 레코드) / b: 설정한 `app.version`이 매니페스트보다 우선 / c: `app.env` 없으면 `default`와 WARN 1줄 / d: env가 Hello와 모든 레코드에(`AppVersionTest`·`AppTagsTest`, 실앱 `[wo19-tags]`) | 단위·통합 | F-A21, F-A25 |
| T-AG-068a | (WO-19, 10 §13.3) `--check` 판정 단위: 설정(주소·토큰 없음 FAIL), DNS·TCP 실패 FAIL, TLS 실패 분류(호스트 이름·신뢰·만료·TLS 아님)와 만료 30일 WARN, 토큰 형식, Hello 거부 사유·조언·승인 대기 FAIL·시계 WARN, JDK 판정(01 §8), `--classpath` 호환표, `--json` 객체 하나, 종료 코드 0·1·2, `--version` 한 줄, 출력 ASCII, 토큰 마스크 `argos_****`(C-94, `CheckCommandTest`) | 단위 | F-A27 |
| T-AG-068b | (WO-29, ADR-0010 C-240 (1)·C-244 (2)) `--check`의 Hello는 `check_only`(=26): 서버가 세션 없이 수락(instance 0)하면 PASS이고 등록·승인 대기·세션을 남기지 않음, 옛 수집기(필드 모름)는 종전처럼 판정, `<instance|host>-check` 인스턴스 행 없음(`CheckCommandTest`·`OptionalPresenceTest`·`CheckCliTest`) | 단위·통합 | F-A27 |
| T-AG-005b | (쌍 20 마무리, ADR-0010 C-256 (1)) 다른 에이전트가 클래스 파일 없이 부트스트랩에 정의한 타입(OTel `VirtualFieldAccessor$...`)을 구현한 클래스: 에이전트 빌더 풀(`BootstrapTypeFallbackPool`)이 이미 정의된 부트스트랩 클래스로 해석해 안전 계층 매처 일치·advice·컨텍스트 필드 변환이 되고 `onError` 0, 앱 로더 클래스·없는 이름은 해석하지 않음(앱 로더에서 로드 없음). 대조: `PoolStrategy.Default.FAST`+`REDEFINE_FROZEN`은 같은 클래스에서 `NoSuchTypeException`(`ForeignAgentTypesTest`, 클래스 파일을 숨긴 로더로 재현) | 변환 검증 | N-27, F-A32 |
| T-AG-005c | (쌍 20 마무리, ADR-0010 C-256 (1)) 이미 로드된 클래스의 재변환은 받은 클래스 파일의 헤더(상위 클래스·인터페이스·제네릭 시그니처)를 그대로 쓴다(`TypeStrategy.DECORATE`): 리플렉션이 보이지 않는 인터페이스(OTel이 정의 시 추가하고 `Class.getInterfaces()`에서 숨김)도 유지. 대조: `REDEFINE_FROZEN`은 리플렉션 기준 헤더를 써서 그 인터페이스를 뺐고 JVM이 premain 재변환 배치 전체를 거부("attempted to change superclass or interfaces")(`ForeignAgentTypesTest`) | 변환 검증 | N-27, F-A32 |
| T-AG-010s | (WO-50, ADR-0010 C-164 (1)) 매트릭스 행마다 `spring.web.resources.add-mappings=true`에서 `/**` 리소스 핸들러의 404는 서비스 하나 `GET /**`(`ServiceNameBoundaryTest`) | 매트릭스 | F-A02 |
| T-AG-010e | (WO-50, ADR-0010 C-164 (2)) 매트릭스 행마다 직접 요청한 `GET /error`는 자기 경로 이름(`ServiceNameBoundaryTest`) | 매트릭스 | F-A02 |
| T-AG-012j | (WO-50, ADR-0010 C-162 (2)) WAR 행의 실제 JSP forward(`GET /api/jsp-forward`): 트랜잭션 1건, 서비스 이름은 원 요청, forward 대상 JSP가 별도 트랜잭션을 만들지 않음(D-04, `JspForwardTest`) | 매트릭스 | F-A01, D-04 |
| T-AG-016c | (WO-50, ADR-0010 C-127) Jetty 9.4·Jetty 12 ee10/ee11·Undertow의 응답·스트림·라이터 클래스에도 같은 flush 훅, 이웃 패키지·래퍼는 불일치(`ServletModuleTest`). (ADR-0010 C-256 (5)의 등록 목록에는 T-AG-016b로 적혔으나 시험 소스의 ID는 T-AG-016c다. max-duration 단위 시험 `MaxDurationEnforcerTest`는 T-AG-016b를 쓰므로 예전 ID 충돌은 해소됨) | 단위 | F-A34 |
| T-AG-053w | (WO-50, 18 §5.9, ADR-0010 C-256 (2)) WAR 재배포 50회(Tomcat manager HTTP, 실행마다 무작위 비밀번호): 사이클 전 웹앱 로더 수 = 후 수(앱이 남기면 무에이전트 실행 대비), SEVERE·ThreadLocal 경고의 에이전트 언급 0(`WarRedeployTest`, `TomcatManagerHttpTest`) | 매트릭스 | N-02 |
| T-MX-110a~e | (WO-50, 18 §6.4) 공존 세부: a JaCoCo 앞, b JaCoCo 뒤, c OTel javaagent 2.32.0 앞, d OTel 뒤, e devtools(재시작 켬). 각각 Argos 단독 실행과 같은 요청에서 기동·트랜잭션 수 동일, 에이전트 ERROR 0, `IllegalAccessError`·advice 오류 0, 공존 베이스라인(`<app>-<jdk>-coexist-<kind>.txt`), 나가는 호출의 W3C `traceparent` 1개(OTel이면 OTel 값, Argos HTTP step이 그 값을 기록, F-A32)(`CoexistenceTest`) | 매트릭스 | F-A32, N-27 |
| T-MX-114 | (WO-50) shop-boot3 devtools 변형(`shop-boot3-devtools.jar`, `-Dspring.devtools.restart.enabled=true`) × JDK 21 공존 행(T-MX-110e) | 매트릭스 | N-27 |
| T-MX-130~134 | (WO-50, ADR-0010 C-127·C-240 (10)) 톰캣 외 서블릿 컨테이너(`SAMPLE_CONTAINER`): 130 shop-boot2 Jetty 9.4 × JDK 8(서블릿 3.1 경계), 131 shop-boot2 Undertow 2.2 × JDK 11(미검증 행), 132 shop-boot3 Jetty 12 ee10 × JDK 21, 133 shop-boot3 Undertow 2.3 × JDK 21(미검증 행), 134 shop-boot4 Jetty 12.1 × JDK 21. 스모크·스트리밍 세트 | 매트릭스 | F-A01, F-A34 |
| T-MX-140~145 | (WO-50, ADR-0010 C-235 (12)·C-250 (8)) 전송 변형: 140 AdoptOpenJDK 8u242(TLS 1.3 백포트 전)·141 8u252(첫 ALPN 8, 경로는 러너 속성), 142 JDK 8u261+ TLS 1.3(T-SEC-08d), 143 컨테이너 모드 shop-boot3, 144 Linux 전송 변형(POSIX 토큰 파일·C-75·T-NFR-26a), 145 cgroup v2 한도(T-AG-063) | 매트릭스 | F-A35, SEC-08 |
| T-MX-150~154 | (WO-50, ADR-0010 C-240 (10)·C-237 (11)) 계측 모듈 경계 버전: 150·151 httpclient-jdk11 × JDK 17·25(`HttpClientStepsTest`), 152 WAR의 커스텀 메서드(Tomcat 11, 미검증 행), 153·154 커스텀 메서드 × JDK 11·17(`CustomMethodStepsTest`). httpclient-apache4 하한은 Maven의 첫 4.5 좌표 `4.5`(ADR-0010 C-256 (2)), 모듈 시험 `testLowerBound`(`check`) | 매트릭스 | F-A05, F-A14 |

### A.2 서버 (T-SV)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-001 | 빈 DB 기동·마이그레이션 멱등(2회) | 통합 | N-22 |
| T-SV-002 | 이전 버전 스키마 + 1/100 데이터에서 마이그레이션, 각 ≤ 10분 | 통합(nightly) | N-22 |
| T-SV-010 | WAL 선기록 후 ack, `kill -9` 복구 재적재 | 통합 | D-13 |
| T-SV-011 | dedup 토큰으로 재삽입 100회 → 원본·롤업 불변 | 통합 | D-13 |
| T-SV-012 | 수신 상한 5종 거부 코드·카운터 | 보안 | SEC-11 |
| T-SV-013 | 인스턴스 쿼터 드롭 구분 표시 | 보안 | SEC-12 |
| T-SV-014 | 사전 폭증·인스턴스 등록 상한 | 보안 | SEC-13·14 |
| T-SV-015 | 타임스탬프 가드·늦은 도착 실시간 미발행 | 통합 | D-15 |
| T-SV-015b | 실시간 버스가 수신보다 60초 넘게 오래된 점을 발행하지 않음(`argos_realtime_dropped_total{reason=late}`) | 단위 | D-15 |
| T-SV-016 | 에러 그룹 지문(마스킹 후) 계산·`error_group_id` 기록 | 단위·통합 | F-S19 |
| T-SV-016e | 에러 그룹 대표 스택: 첫 ERROR step의 프레임을 다시 마스킹(이메일·IPv4)·줄바꿈 제거해 `sample_stack`에 한 번 기록, 늦게 온 프레임 사전은 채워질 때 기록, 실행당 100그룹 상한, CH·PG 읽기 실패 카운트 | 단위·통합 | F-S19 |
| T-SV-017 | Apdex T 행 기록, T 변경 이후 적용 | 통합 | D-17 |
| T-SV-017b | 서비스 Apdex T 오버라이드: 해당 서비스에만 적용(id 부호 없는 비교), 앱당 1,000개·T 1~65535 상한, `xlog.apdex_t_ms`는 수신 시점 스냅숏의 오버라이드 또는 앱 T | 단위 | D-17, F-S16 |
| T-SV-017c | WAL 페이로드: 오버라이드 없으면 형식 1과 바이트 동일, 있으면 형식 2, 빈 항목·1,000개 초과·중복 id·잘린 목록은 거부 | 단위 | D-17, C-129 |
| T-SV-018 | 전수 통계 적재·1m·1h 롤업 | 통합 | F-S21 |
| T-SV-019 | 야간 정합 검사 탐지·재구축, `rollup rebuild` 바이트 동일 | 통합 | D-14, F-S22 |
| T-SV-020 | 수집 지연: 수신 → WS 1초, → 조회 5초 | 통합 | N-15 |
| T-SV-020d | 실시간 버스 xlog 100ms 묶음: 한 번 비우면 앱당 한 묶음(도착 순), 발행한 점을 100ms 라운드 안에 push | 단위 | N-15 |
| T-SV-020e | 실서버 WS(E2E `wsMode: 'server'`): 에이전트를 붙인 shop-boot3 요청이 XLog 실시간 화면에 실제 xlog push로 표시되고(저장 행과 tx id 일치), 인스턴스 상태가 REST·counter 토픽에서 UP | E2E | N-15 |
| T-SV-020f | counter push의 JVM 값(C-212 (1)): 5초 창의 `heap_used`(인스턴스 합)·`gc_pause_ms`(증가 합)·`cpu`(평균), 표본 없으면 null, 닫힌 초·5초 넘게 앞선 표본과 상한 밖 표본은 제외하고 `argos_realtime_dropped_total{reason=metric}`으로 셈(C-220 (9)), 실시간 경로만 발행 | 단위 | F-S03, D-23 |
| T-SV-020g | FakeAgent MetricBatch → 실서버 counter push: heap·GC·CPU 값이 보낸 값과 같고 null 아님, 90초 늦은 표본은 push 안 함 | 통합 | F-S03, D-23 |
| T-SV-020h | (WO-25, ADR-0010 C-226 (13)) `alert` 토픽은 제어 프레임: 같은 구독에 전이 2건이 모두 남고(최신 병합 없음) 발행 순서·`t`·`topic=alert`가 맞으며, app·env 필터와 서버 자기 알림(app null)은 필터 없는 구독에만, 작은 outbox 예산에서도 잘리지 않음(`RealtimeBusTest`) | 단위 | F-S06 |
| T-SV-020i | (WO-25, C-226 (13)) overview 행의 `firing`이 알림 엔진 보고(`updateFiring`)에서 온다: 보고 전 null, 보고 뒤 `{critical, warn}`(항목 없는 앱 0/0, 입력 맵 복사), 빈 보고면 모두 0/0(`RealtimeBusTest`) | 단위 | C-212, F-U17 |
| T-SV-021 | 실시간 버스 느린 구독자 최신 우선 드롭 | 통합 | F-S03 |
| T-SV-021a | 느린 구독자는 가장 오래된 xlog push부터 잃고 notice `backpressure`와 드롭 카운터를 받음 | 단위 | F-S03 |
| T-SV-021b | 같은 토픽의 빠른 구독자는 모든 점을 받음(드롭 0) | 단위 | F-S03 |
| T-SV-021c | counter·active·overview는 느린 구독자에게 최신 push만 유지 | 단위 | F-S03 |
| T-SV-021d | `publishXlog`는 블로킹하지 않음: 막힌 구독자는 버스 스레드만 지연, 큐 가득은 드롭·카운트 | 단위 | F-S03 |
| T-SV-021e | 제어 프레임과 최신 우선 push는 드롭하지 않고 xlog push부터 버림 | 단위 | F-S03 |
| T-SV-022 | 인스턴스 상태 UP/STALE/DOWN/WARN/BUSY 전이·이벤트(BUSY·수치 12·20·15·60초는 C-320, 기대값 갱신 목록 T-SV-399). 전체 현황·앱 목록의 `status`(최악 상태 DOWN > STALE > BUSY > WARN > UP)·`instances_up`(UP + WARN)과 `GET /apps/{id}/active`의 `per_instance.state`가 상태 머신을 따름(WO-31, C-216 (3)·C-218 (2)(4)) | 단위·통합 | F-S28, F-U17 |
| T-SV-023 | AgentBye 후 5분 내 재접속 시 다운 알림 없음, 기동 유예 3분 | 통합 | F-S25, S-17 |
| T-SV-030 | 알림: 조건 충족 → 전송 요청 ≤ 30초 | 통합 | N-23 |
| T-SV-031 | 설정 푸시·킬 스위치 50 인스턴스 ≤ 10초, 결과 집계 | 통합 | N-25 |
| T-SV-032 | 상태 머신(지속·복구 임계·NO_DATA·최소 표본·2단계·재알림·ACK) | 단위 | F-S17·S25·S26 |
| T-SV-033 | 템플릿 14종 생성·"권장 규칙 적용"·차이 표시 | 통합 | F-S24 |
| T-SV-034 | 채널 전송 실패 재시도 3회·다른 채널 자기 알림 | 통합 | F-S27 |
| T-SV-035 | 웹훅 목적지 검증·서명·SMTP STARTTLS | 보안 | SEC-51~54 |
| T-SV-036 | 알림 지표 확장 전부 계산 가능 | 단위 | F-S31 |
| T-SV-040 | 토큰 발급(1회)·해시·만료·회전·폐기 즉시 종료 | 보안 | SEC-01~05 |
| T-SV-041 | 명령 TTL·동시 1건·권한 분리·결과 암호화·UUID | 보안 | SEC-21~24 |
| T-SV-042 | 설정 변경 통제: 사유 필수·diff·인스턴스별 결과·되돌리기·drift | 통합 | F-S29 |
| T-SV-043 | 앱 등록 정책(auto-register off → 승인 대기) | 통합 | F-S30 |
| T-SV-040a~j | (WO-26, ADR-0010 C-231 (1)(2)(12)) a: 발급 `argos_` + base64url 43자, 저장은 SHA-256만 / b: `expires_in_days` 1~3650(밖 400), 없는 앱 404 / c: 앱당 활성 5개, 6번째 409 `token_limit`(감사 rejected) / d: 회전은 이전 수명 승계, 이전 토큰 GRACE 7일 / e: 폐기 REVOKED·사유·폐기자, 캐시 제거 뒤 세션 종료 / f: `revokeAllForApp` / g: 만료 잡(주입 시계) / h: 목록 최신순·API 상태·라이브 세션, 해시·원문 없음 / i: 오프라인 서비스(`argos-admin`) / j: `argos-admin token create`(C-173 (4) 개정: 서버가 원문 생성, 옵션 기본·범위·종료 코드 2) | 단위 | SEC-01~05 |
| T-SV-041a~h | (WO-26, C-231 (3)) a: 요청이 UUIDv4로 큐잉되어 인스턴스 세션으로 전송 / b: 라이브 세션 없음 409 `instance_offline`(감사), 없는 인스턴스 404 / c: 인스턴스당 동시 1건(두 번째 409 `invalid_state`) / d: 인스턴스당 분당 10건(11번째 429·Retry-After) / e: 세션 종료 시 QUEUED·SENT 만료 `session_ended` / f: 청크 순서 조립 뒤 암호화 저장 / g: 1MiB 상한(잘림 표시) / h: 보낸 인스턴스의 결과만 인정 | 단위 | SEC-21~24 |
| T-SV-041i·041j | (WO-37, C-234 (9)) i: `GET /commands/{id}`·`GET /instances/{id}/commands`가 `requested_by` 옆에 `requested_by_name`(users 파생, 삭제 사용자는 `deleted-<id>`, untrusted)을 싣는다(`CommandRoutingIT`·`CommandDtosTest`) / j: 개발 전용 피더(`--commands`)가 명령 5종에 실제 에이전트 형태(ENV_DUMP text/plain 구획, SELF_DIAG `effective_config` 맵·`modules` 사유, C-234 (1))로 실서버를 거쳐 답하고 결과는 암호화 저장(`ActiveFeedIT`) | 통합 | F-U08, SEC-21, SEC-22 |
| T-SV-042a~k | (WO-26, C-231 (4)) a: docs/agent-config.md 서버 측 스키마(타입·범위·열거·목록) / b: 16 §5.5 허용 글롭(`*`·`**`) / c: 대상 `remote_config_allow` 사전 검증(일부 거부는 인스턴스별 목록, 모두 거부는 422 `remote_key_not_allowed`, 키별 detail) / d: 사유 필수(1KiB)·스키마 오류 한 번에 400 / e: diff·되돌리기 값 / f: 적용은 대상마다 허용 키만 push(T-SEC-23a와 같은 시험) / g: ServerHello.config가 허용 키의 서버 보관 값 / h: 관리자 전용 / i: drift(다수 해시와 다름·not_allowed·rejected) / j: 비밀 같은 값 마스킹 / k: 서버 키 스키마 = docs/agent-config.md 전 키 | 단위 | F-S29, SEC-23 |
| T-SV-043a·043b | (WO-26, C-155 (3)·C-231 (8)) a: 승인 대기 목록·승인(앱·토큰 1회, no-store, 그 토큰으로 세션)·거부(204 뒤 404)·다른 앱 이름 409 `already_exists` / b: 토큰 한도에 걸린 승인은 반영된 채 409 `invalid_state`, details `approval: applied`·`token: not_issued`·`app_id: token_limit`(`ApprovalQueueIT`) | 통합 | F-S30 |
| T-SV-050a~e | (WO-26 ID 예약, `AppsAdminIT`, C-153·C-207 (3)·C-220 (1)·C-231 (5)(6)) a: `POST /apps` 기본값·감사·중복 409·오류 400·operator 403 / b: `PATCH /apps/{appId}` 그룹·정책·`app_packages`·Apdex T와 이벤트 마커 / c: 서비스 Apdex 오버라이드 PUT/DELETE / d: 인스턴스 보관(operator, 접속 중 409)·삭제(admin, 보관된 것만) / e: `DELETE /apps/{appId}?confirm=<name>` 202, 토큰 폐기·세션 5초 안 종료·재접속 거부·규칙 삭제·이름 재사용(soft delete) | 통합 | F-S30, C-153 |
| T-SV-051a~e | (WO-26 ID 예약, `EventsWriteIT`, C-153·02 C-12·C-155) a: 운영자 세션의 배포 마커(app_id 또는 앱·env, CSRF 필수)·viewer 403 / b: 앱 에이전트 토큰 Bearer로 홈 앱에 쓰기(CSRF 없음), 감사 행위자는 토큰 접두만 / c: 토큰은 홈 앱만(403), 형식 오류·없는·폐기 토큰 401 / d: 앱당 분당 60건(61번째 429) / e: `DELETE /events/{eventId}` admin·`deploy`·`custom`만(자동 이벤트 409) | 통합 | F-S18, C-153 |
| T-SV-052a~c | (WO-26 ID 예약, `SelfSessionsIT`, C-136 (3)) a: `GET /auth/sessions` 본인 라이브 세션·현재 표시·UUIDv4·토큰 없음, 다른 본인 세션 DELETE 즉시 종료 / b: 남의 세션 404(살아 있음)·형식 오류 400·현재 세션 종료 = 로그아웃 / c: `DELETE /admin/users/{id}` 204·세션 종료·목록과 로그인 제외·이름 해제(soft delete), 자기 계정 409·operator 403 | 통합 | SEC-42, C-136 |
| T-SEC-21a·22a·23a | (WO-26, 서버 측 세분) 21a: 역할 분리(operator는 thread_dump·thread_stack·self_diagnosis만, reload_config·env_dump는 admin) / 22a: 마스터 키 없으면 저장·전송 전에 409 `secret_unavailable` / 23a: 허용 목록 밖 키는 push·ServerHello.config에 없음(T-SV-042f와 같은 시험, 에이전트 측은 WO-17) | 단위·보안 | SEC-21~23 |
| T-SEC-24a~d | (WO-26, C-231 (3)) a: TTL 안에 보내지 못한 명령은 `expired/ttl`, 전달 안 됨 / b: 인자(thread_stack은 thread_id·tx_id 중 하나, 숫자·256B) / c: 보낸 뒤 120초 결과 없으면 `expired/timeout`, 늦은 결과 무시 / d: 에이전트 COOLDOWN·REJECTED → `failed/cooldown`·`failed/rejected` | 단위 | SEC-24 |
| T-SEC-24e | (WO-17, C-235 (5)) 에이전트 측: 명령별 쿨다운(THREAD_DUMP 설정값, THREAD_STACK·SELF_DIAGNOSTICS 1초, ENV_DUMP·CONFIG_RELOAD 60초, 쿨다운 중 COOLDOWN·핸들러 미실행)과 닫힌 목록(모르는 type·미설정·핸들러 없는 type은 즉시 REJECTED, 페이로드 없음)(`CommandDispatcherTest`) | 단위 | SEC-24 |
| T-SEC-50a | (WO-26 세분, ADR-0010 C-137) 명령 결과는 요청자 본인·관리자만(그 밖 403 `not_owner`), 경로 id는 UUIDv4만(그 밖 400, 값 미반사), 소유자 없는 객체는 관리자만, `AppAccessPolicy`는 1.0에서 모든 앱 허용(주체 없음은 거부) | 단위·보안 | SEC-50 |
| T-SV-044 | 감사 이벤트 카탈로그 스냅샷·불변·syslog | 보안 | SEC-80~82 |
| T-SV-045 | 개인정보 삭제 API·뮤테이션 상태 | 보안 | F-S32 |
| T-SV-046 | 저장소 상태 지표·디스크 90% 비상 보존 단축 | 통합·카오스 | F-S23 |
| T-SV-047 | 자기 메트릭 Prometheus 노출·인증 | 통합 | F-S20, SEC-55 |
| T-SV-048 | 설정 토큰 부트스트랩·비밀번호 정책·잠금 | 보안 | SEC-47·48 |
| T-SV-049 | 금지 DB 비밀번호 기동 거부 | 보안 | SEC-74 |
| T-SV-044a~f | (WO-28, ADR-0010 C-238 (5)) a: 감사 카탈로그 74개 스냅샷(`AuditCatalogTest`, 커밋본 `audit-catalog.txt`) / b: 한 기록이 `audit_logs`와 JSONL 파일에 같은 ts·열 이름으로(`AuditSinksIT`) / c: syslog UDP·TCP(옥텟 카운팅) RFC 5424, SD-ID `argos@32473`, MSGID = 이벤트 / d: PG가 받지 못하면(잠금 5초 초과) 로그인은 성공하고 폴백 파일·다른 싱크에 남으며 `argos_audit_write_failures_total` 증가 / e: `GET /admin/audit` 대상·행위 필터, 최신순, 키셋 커서(다른 필터의 커서 거부, `AuditApiIT`) / f: 에이전트 감사 3종(`AGENT_SESSION_REJECTED`·주소당 분당 상한 `AGENT_AUTH_FAILED`·`AGENT_AUTH_BLOCKED`), gRPC 응답이 감사 저장을 기다리지 않음(`AgentAuditIT`) | 통합·보안 | SEC-80~82 |
| T-SV-045a~d | (WO-28, 13 §9) a: user_id 조건은 plain 값과 앱별 HMAC hashed 값, 값은 텍스트로 나타나지 않음(`DeletionQueriesTest`) / b: 뮤테이션은 하루 `DELETE IN PARTITION ID`, profile_step은 같은 조건의 xlog 트랜잭션(xlog보다 먼저) / c: 모든 앱의 plain·hashed 트랜잭션과 step 삭제, 롤업 유지, 작업 queued → running → done(`PrivacyDeletionIT`, 실제 CH·PG) / d: IP 삭제는 전체 주소 행과 그 /24의 masked 행, 경고 `ip_masked_scope` | 단위·통합 | F-S32, SEC-33 |
| T-SV-046a~e | (WO-28, 13 §8, C-238 (1)(6)) a: 저장소 상태 잡 게이지 = 읽은 system 테이블(`StorageHealthIT`) / b~d: 비상 보존(`argos.testing.disk-usage-file`로 사용률 주입) 0.9부터 13 §8 순서로 하루 파티션씩 DROP·0.85 멈춤·0.96 삽입 정지(WAL 유지)·0.92 재개 뒤 전량 적재, 오늘 파티션은 DROP 안 함(`EmergencyRetentionIT`) / e: 결정적 거부 3회 블록은 0600 dead-letter 파일, 행은 `argos_collector_dropped_total{reason="dead_letter"}`(`DeadLetterIT`) | 통합·카오스 | F-S22·S23 |
| T-SV-047a~c | (WO-28, 12 §9.4, C-238 (13)) a: 8081 `/actuator/prometheus` 베어러 토큰으로 12 §9.4 이름 전수와 WO-28 이름(`argos_server_tls_cert_expiry_seconds{listener="grpc"}`, `argos_self_metrics_write_failures_total`, `argos_ch_memory_tracking_bytes`) / b: 토큰 없음·틀림 401, HTTP 포트에 없음 404 / c: 서버 미터를 metric app_id 0(instance 0, env '')에 5초 격자로 기록, `/server/health`·수집 건강이 값을 돌려줌(`SelfMetricsIT`) | 통합 | F-S20, SEC-55 |
| T-SV-053a~o | (WO-28, 17 §4.4, `argos-admin` 서브커맨드별 `--json`·종료 코드·감사) a~c: `secrets rekey`(모든 비밀 열 재암호화)·별칭 `master-key rotate --new-key-file`·모르는 키 행 유지 exit 1·키 없음·인자 오류 exit 2(`AdminCliSecretsIT`) / d~f: `retention show|apply`(PG settings 우선, MODIFY TTL·보존 밖 DROP, RETENTION_CHANGED by argos-admin, 종료 코드, `RetentionApplyIT`) / g~o: `migrate`(멱등)·`config effective|check`·`cleanup instances|dictionary|commands`·`token issue|rotate|revoke`·`setup-token regenerate`·`tls reload`·`bundle`·`version`(감사 없음, C-238 (10)) (`AdminCliOpsIT`) | 통합 | DSN-17-14 |
| T-SV-019a~d | (WO-28 이월, ADR-0010 C-220 (3)) a: `argos.ops.reconcile.enabled`(기본 true, false면 야간 정합 미예약, `ReconcileJobScheduleTest`) / b: `rollup rebuild` 실행마다 ROLLUP_REBUILT(성공·busy·usage) / c: 정합 검사 CONSISTENCY_CHECKED(cron은 system, 명령은 argos-admin, 결과별) / d: `apdex reapply` APDEX_REAPPLIED(범위·재기록 행 수) | 단위·통합 | D-14, F-S22 |
| T-SV-023a | (WO-28, ADR-0010 C-236 (2), 12 §4.2) 보관된 인스턴스의 instance_down 알림은 다음 정리에서 RESOLVED `target_gone`, 보관 전에는 FIRING 유지(`AlertInstanceStateIT`) | 통합 | F-S25 |
| T-SV-040k | (WO-28, C-231 (9)) 토큰 발급·회전 응답에 `collector_address` = `argos.collector.public-address`(설정 마법사 첫 앱 스니펫이 사용), 토큰 목록에는 없음(`SelfMetricsIT`) | 통합 | F-S30 |
| T-SV-043c | (WO-28, C-231 (7)) 홈 앱 등록 정책이 `argos.agent.auto-register.<env>`보다 우선, NULL이면 환경 기본(`RegistrationPolicyIT`) | 통합 | F-S30 |
| T-SEC-06g·06h | (WO-28, 17 §4.4) g: 풀어 낸 진단 번들 어느 항목에도 심은 비밀값(에이전트 토큰·DB 비밀번호·마스터 키·웹훅 URL·메트릭 토큰·설정 토큰) 없음, 토큰은 `argos_****`만, 문서화한 구획(`DiagnosticBundleSecurityTest`, 0600은 POSIX만) / h: 마스킹 규칙·로그 기간 절단(`BundleMaskingTest`·`TarGzWriterTest`) | 보안·단위 | SEC-06 |
| T-SEC-09a~d | (WO-28, 16 §3.1, C-238 (9)) a: 만료 7일 인증서 → `argos_server_tls_cert_expiry_seconds{listener="grpc"}`·서버 규칙 인증서 만료 FIRING / b: 파일 교체 → 재기동 없이 새 인증서(일련번호), 기존 세션 유지, TLS_RELOADED(system, watch) / c: 암호화 PKCS#8 키 + `key-password-file`, 비밀번호는 로그에 없음 / d: `POST /admin/tls/reload` 관리자 전용·TLS_RELOADED(사용자, api), `reload.watch=false`(`CertReloadSecurityTest`) | 보안 | SEC-09 |
| T-SEC-22b·52c·52d | (WO-28, 16 §8.2, C-226 (2)·C-238 (2)) 52c: 마스터 키 없음·형식 오류·그룹/타인 읽기(0644) → KEYS 단계 기동 거부(한 줄, 키·파일 내용 없음, 0644는 POSIX만, `permissive`는 WARN) / 52d·22b: `secrets rekey` 뒤 PG에 평문 비밀값 0, 모든 봉투가 새 kid, 새 키만 둔 서버가 서명 시험 전송·명령 결과 열람·user_id 솔트 유지(`MasterKeySecurityTest`) | 보안 | SEC-22, SEC-52 |
| T-SEC-32b | (WO-28, C-125 (2)·C-152) Hello에 앱의 32바이트 솔트(세션마다 같고 앱마다 다름), hashed 행을 plain id로 트랜잭션·전역 검색, 다른 앱 솔트로는 못 찾음(`UserIdSaltIT`) | 통합 | SEC-32 |
| T-SEC-33a~d | (WO-28) a: user_id 삭제(=T-SV-045c) / b: 감사(requested·completed)·작업 행·서버 로그에 SHA-256만, 값 없음 / c: viewer·operator 403, 30일 넘는 범위·대상 2개·호스트 이름 거부 / d: 관리자당 시간당 5건, 6번째 429 + Retry-After, 작업 없음(C-136 (2), `PrivacyDeletionIT`) | 통합·보안 | SEC-33 |
| T-SEC-52a | (WO-25 세분, WO-28 이름 정리) PG에 평문 URL·수신자·SMTP 비밀번호·서명 키 없음, 봉투는 마스터 키(회전의 이전 키 포함)로 복호화(`AlertChannelSecurityTest`) | 보안 | SEC-52 |
| T-SEC-80b~d | (WO-28, C-238 (5)(8)) b: 채널 생성·수정·시험 전송·서명 키 회전·삭제 감사(행위자 관리자, URL·키 없음, `ChannelAuditSecurityTest`) / c: 카탈로그 모든 이벤트가 IT·보안 시험에서 `audit_logs` 행으로 단언되거나 사유와 함께 예외(쌍 14 마무리로 예외 0, `AuditCatalogCoverageTest`), CUSTOM_METHOD_CHANGED는 custom-methods 원격 변경의 결과 때 success(적용)·rejected(`rejected_by_agent`, 에이전트 거부) 한 행(`ConfigChangeIT`) / d: 서버 기본 IP 모드 변경 PRIVACY_SETTING_CHANGED 한 행, 잘못된 모드 400·viewer 403(`PrivacyDeletionIT`) | 보안·통합 | SEC-80 |
| T-SEC-82p·82q | (WO-28, C-116) p: `argos_audit`는 90일 안 감사 파티션 DROP 불가(42501), `argos_app`은 감사 함수 실행 불가 / q: 일일 잡이 감사(365일)·알림 이력 보존 밖 월 파티션을 감사 계정으로 DROP, 현재 월 유지, 두 달 앞 생성(`AuditPartitionJobIT`) | 통합·보안 | SEC-82 |
| T-SV-022a | (WO-39, ADR-0010 C-218 (3)) WS overview 상태가 REST 기준: 기동 뒤 한 번도 연결하지 않은 인스턴스는 WS push와 `GET /overview`·`GET /apps`에서 같이 DOWN(2/3), 보관한 인스턴스(세션 있는 STALE·추적 안 된 것)는 어디에도 세지 않음(`OverviewStateIT`) | 통합 | F-U17 |
| T-SEC-33e | (쌍 15 마무리, ADR-0010 C-241 (3)) 삭제 대상은 요청 본문으로만 간다: `POST /admin/privacy/deletions`의 URL에 대상 값 없음, 서버 액세스 로그(이 클래스에서 켠 Tomcat 요청 줄)에 user_id·주소 없음, 옛 쿼리스트링 형태 `DELETE /admin/privacy/subjects`는 404이고 작업을 만들지 않음, 쿼리 매개변수는 읽지 않음(`PrivacyDeletionIT`) | 통합 | SEC-33 |
| T-SEC-47 (UI) | (WO-39) 관리자가 있으면 설정 마법사가 닫히고, 없거나 쓴 설정 토큰은 토큰 안내와 함께 거부(`auth.spec`) | E2E | SEC-47 |
| T-SV-014d | (WO-29, ADR-0010 C-238 (14)·C-244 (4)) 사전 정리 잡 `argos.ops.dictionary-cleanup.cron`(기본 `0 30 3 * * *`)·`.enabled`: `last_seen` 90일 초과 행만 10,000행 단위로 삭제(91일·90일 + 1µs 삭제, 89일·정확히 90일 유지), 한 번에 하나, 실패는 로그 후 다음 실행, 잘못된 cron은 기동 거부(`DictionaryCleanupJobTest`·`DictionaryCleanupJobIT`) | 단위·통합 | SEC-13 |
| T-SV-014e | (WO-29, C-244 (4)) 정리로 지운 키는 사전 캐시에서도 빠지고, 에이전트가 다시 쓰면 `DictionaryRequest`로 복구, 앱별 상한 합계 재적재(`DictionaryResolverForgetTest`·`DictionaryCleanupJobTest`·`DictionaryCleanupJobIT`) | 단위·통합 | SEC-13 |
| T-SV-014f | (WO-29) 오래된 사전 행 100,000개를 10,000행 배치로 삭제한 소요(`[wo29-dict-cleanup]`, 참고값, `DictionaryCleanupJobIT`)와 부하 시험 사전 폭주 공격 행(`AttackPhase`) | 통합·부하 | SEC-13 |
| T-SV-022b | (WO-29, ADR-0010 C-240 (1)·C-244 (2), 11 §4.2·§5) `AgentHello.check_only` Hello: 검사 1~5와 토큰별 Hello 레이트만, instance_id 0·세션 id 없음·스트림 정상 종료, 등록·승인 대기 행·세션 상한·상태·이벤트·알림 없음, 미등록 앱 + 자동 등록이면 app_id 0, 자동 등록 꺼짐이면 `APP_NOT_REGISTERED`, 살아 있는 세션은 그대로(`HelloServiceTest`·`CheckOnlySessionTest`·`CheckOnlyHelloIT`, 11 §16 벡터 session #5 `ContractVectorsIT`) | 단위·통합 | F-A27 |
| T-SV-023b | (WO-29, ADR-0010 C-240 (1)·C-244 (3)) 인스턴스 이벤트 `type='start'`: 새 에이전트 프로세스마다 1건(`detail.agent_version`, 앱·env·인스턴스, 서버 시각), 같은 프로세스의 재접속·서버 재기동 뒤 재접속은 0건(agent_epoch LRU 10,000 + `instances.started_at` ≠ `process_start_ms`, PG를 못 읽으면 남기지 않음), `start` 행은 수집 중단 구간을 열지 않는다(DOWN 뒤 `start` 행은 그 구간을 DOWN에서 닫는다, ADR-0011 C-345 (4), T-SV-841)(`AgentStartTest`·`HelloServiceTest`·`AgentStartEventIT`·`OutagesTest`) | 단위·통합 | F-A26, S-17 |
| T-SEC-05b | (WO-43, ADR-0010 C-238 (14)·C-247) `argos-admin token revoke`(서버 캐시·세션에 접근하지 않는 별도 프로세스)로 폐기한 토큰의 살아 있는 에이전트 세션이 5초 안에 UNAUTHENTICATED로 끊기고 재접속도 거부, 활성·만료 전·회전 유예 토큰은 그대로(`TokenRevocationWatcherTest`, `AgentTokenSecurityTest` `commandLineRevocation`) | 단위·보안 | SEC-04·05, C-238 |
| T-SEC-52e | (WO-43, ADR-0010 C-247 (1)) 다른 마스터 키로 restore: `secrets verify`가 모든 저장 비밀값 실패를 보고(`SecretsVerifyCommandTest`·`SecretsVerifyIT`: 스테이징 DB 읽기, 회전 중 이전 키, 키 파일 없음·형식 오류 종료 1), `restore.sh --master-key <다른 유효 키>`는 어떤 docker 호출보다 먼저 manifest kid 비교로 종료 1, PG 상태·감사 행·서버 컨테이너·기동 시각·키 파일 불변, 스테이징 잔여 없음(`backup-cases.sh`, `backup-roundtrip.sh` `[wo43-wrongkey]`). 셸 부분은 traceabilityReport 밖이라 결과 줄이 수동 증거 | 단위·통합·셸(수동 증거) | SEC-52, SEC-84, DSN-17-14 |
| T-SEC-84a~d | (WO-43, ADR-0010 C-247 (6)(9)) a: 호출자 umask 022에서도 백업 세트 디렉터리 0700·파일 0600, 세트는 `pg.dump`(또는 `.age`·`.gpg`)와 `manifest.json`만, `--dir` 디렉터리도 0700 / b: 보존 7일(`--keep-days`): 넘은 세트 삭제·젊은 세트 유지, 유지되는 CH 증분이 기대는 세트는 남김 / c: age 우선·GPG 대안(호스트에 있을 때만, 없으면 종료 2), 암호화 세트와 `/tmp`에 평문 덤프 없음, 복원 때 복호화, 모르는 GPG 키면 docker 호출·세트 없음 / d: 진단 묶음 `argos-diag-compose-*.tar.gz` 0600(`backup-cases.sh`·`diag-cases.sh`, `deploy/compose/test/run-all.sh`의 Ubuntu·Alpine·PostgreSQL 컨테이너). 셸 스위트, traceabilityReport 밖, 수동 증거. Linux Docker Engine 실호스트 모드는 사람 확인 | 셸(수동 증거) | SEC-84 |
| T-SEC-06i | (WO-43, 17 §4.4) `argos-compose.sh diag`(`diag-bundle.sh`): 서버 진단 묶음 + compose 상태·이미지·마스킹한 `.env`·DB 로그 1000줄을 0600 파일 하나로, `docker compose config`·서버 컨테이너 로그(설정 토큰)는 읽지 않음, 풀어 낸 묶음(바깥·안쪽) grep에 심은 값(`.env` 센티널·로그 센티널·`secrets/*` 전부·`tls/` 내용) 0, `argos_` 토큰 0(`diag-cases.sh`, 실설치 `compose-smoke.sh` `diag_check`). 셸 스위트, traceabilityReport 밖, 수동 증거 | 셸(수동 증거) | SEC-06 |
| T-SEC-74a | (WO-43, ADR-0010 C-172 (1)) `argos-env-init.sh --self-signed-tls <host>`(평가 전용, 기본값 아님): SAN = 주어진 호스트, `tls/` 0700·`server.key` 0600(암호화 없는 PKCS#8, 인증서와 짝, 출력에 없음)·`server.crt` 0644, 평가 전용 WARN, 재실행은 기존 인증서·키 불변, `--force`만 교체, `-addext` 없는 OpenSSL·openssl 없음은 종료 2·아무것도 쓰지 않음(`env-init-cases.sh`), 실설치 에이전트 TLS 접속(`compose-smoke.sh` wizard). 셸 스위트, traceabilityReport 밖, 수동 증거 | 셸(수동 증거) | SEC-74 |
| T-SEC-73 (스크립트) | (WO-43) 운영 스크립트(`backup.sh`·`restore.sh`·`diag-bundle.sh`·`argos-compose.sh`)의 출력과 그 실행의 컨테이너 로그에 비밀값(DB 비밀번호·마스터 키·토큰) 0(`backup-cases.sh`, `backup-roundtrip.sh` 마지막 검사), 소스·문서 gitleaks 0. 셸 스위트, traceabilityReport 밖, 수동 증거 | 셸(수동 증거) | SEC-73 |
| T-SEC-71b | (WO-47, ADR-0010 C-253 (2)) Dependabot·저장소 보안 설정: `.github/dependabot.yml`이 gradle·npm·github-actions·docker 4개 생태계, 월간 묶음 버전 갱신(cooldown), 생태계별 보안 갱신 그룹·라벨(`dependabot-config.test.sh`), `branch-protection.sh` 드라이런이 Dependabot 경고·보안 갱신·secret scanning·push protection·기본 토큰 읽기 전용을 켬(`branch-protection.test.sh`, 가짜 `gh`, GitHub 호출 0). 셸 스위트, traceabilityReport 밖, 수동 증거. 실제 Dependabot PR과 적용은 사람 확인 | 셸(수동 증거) | SEC-71, O-S04 |
| T-SEC-71c | (WO-47, ADR-0010 C-253 (2)(3)) 주간 재스캔 `sbom-rescan.yml` 구조: 트리거는 schedule·workflow_dispatch만, GitHub-hosted만, 최상위 권한 읽기 전용, `check-sbom.sh --require agent,server,ui --review-dates fail`(실제 Trivy), 서버·데모 앱·데모 부하 이미지 빌드와 `trivy-scan.sh --image`, 최신 비초안 릴리스의 SBOM 자산 재스캔, report 잡은 main의 재스캔 실패에서만(`if: failure() && github.ref == 'refs/heads/main'`, 기능 브랜치 수동 실행은 실행 결과만) checkout 없이 `issues: write`로 열린 `kind/security` 이슈에 댓글 또는 새 이슈. 변이 사본 검출(`.github/scripts/test/supply-chain-workflows.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거. 첫 실제 실행은 사람 확인 | 셸(수동 증거) | SEC-71 |
| T-SEC-71d | (WO-47, ADR-0010 C-253 (2)) PR 서버 이미지 스캔: `pr.yml` sbom-scan 잡이 SBOM 게이트 뒤 `:server:jibDockerBuild`와 무조건 `trivy-scan.sh --image argos-server:<버전> .trivyignore`(수정 가능 Critical·High, 예외 목록 밖)(`supply-chain-workflows.test.sh`), 이미지 모드 스캐너 계약(`test/release/trivy-scan.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거 | 셸(수동 증거) | SEC-71 |
| T-SEC-73a | (WO-47, ADR-0010 C-253 (2)) 의존성 검증 강제: sha256이 맞는 의존성은 해석, 다른 체크섬·변조 POM·메타데이터에 없는 의존성은 빌드 실패(`DependencyVerificationFunctionalTest`, build-logic 테스트), `check-dependency-verification.sh`가 verify-metadata 꺼짐·sha256 없는 항목·lenient/off·스크립트·워크플로의 `--write-verification-metadata`·`--frozen-lockfile` 없는 `pnpm install`을 거부(`dependency-verification.test.sh`, 위반 픽스처, 셸 부분은 traceabilityReport 밖, 수동 증거) | 단위 + 셸(수동 증거) | SEC-73 |
| T-SEC-73b | (WO-47, ADR-0010 C-253 (2)) gitleaks 주간 전체 이력: `secrets-scan.yml`의 schedule·workflow_dispatch는 범위 없는 `run-gitleaks.sh git`(fetch-depth 0, 전체 이력), PR은 커밋 범위와 체크아웃한 트리(`run-gitleaks.sh dir`)를 스캔(`supply-chain-workflows.test.sh`, 변이 사본). 셸 스위트, traceabilityReport 밖, 수동 증거. 첫 주간 실행은 사람 확인 | 셸(수동 증거) | SEC-73, O-S04 |
| T-ACC-13 (b) Compose | (WO-43, ADR-0010 C-247) Compose 설치에서 실제 에이전트 요청이 도는 중 서버 `docker kill -s KILL` → `argos-compose.sh up`, 그리고 `argos-compose.sh down`(볼륨 유지) → `up`: 응답한 요청 수 = 새 `count(xlog)` = `uniqExact(tx_id)`(중복 0·누락 0), 중단부터 healthy까지 시간 기록(`backup-roundtrip.sh` `[wo43-kill]`·`[wo43-downup]`, `:deploy:backupRoundTrip`). 셸 스위트, traceabilityReport 밖, 수동 증거. 서버 수준 (b)는 `KillRecoveryE2eIT`·`DurabilityIT`(T-SV-010) | 셸·종단(수동 증거) | D-13 |
| T-SEC-07c | (WO-46, ST-07-1, 16 §3.2) testssl.sh(다이제스트 고정 컨테이너, GPL dev-only)가 수집기 gRPC TLS 포트를 스캔: SSLv2·SSLv3·TLS 1.0·1.1 미제공, TLS 1.2·1.3 제공, 제공 스위트는 전부 AEAD(AES-GCM·ChaCha20-Poly1305)·전방 비밀성(CBC·RSA 키 교환 없음), 결과 `server/build/reports/security/testssl-collector.json`(`TestsslSecurityTest`). Linux Docker Engine 경로는 사람 확인 | 보안 | SEC-07 |
| T-SEC-51f·51g | (WO-46, 16 §8.1, T-SEC-51b 보강) f: 루프백으로 풀리는 호스트명(`localhost`·`localhost.`·대문자), inet_aton 형태(8진·16진·짧은 `127.1`·32비트 정수), `[::]`, IPv4 매핑·호환 형태, NAT64·6to4에 실은 메타데이터 주소·루프백을 웹훅·Slack 목적지로 저장하면 422 `webhook_destination_blocked`, 응답에 URL 미반사 / g: 허용 목적지의 301·303·307·308 `Location`(사설·메타데이터·다른 루프백 수신기)은 전달 안 됨(`error=redirect`), 리다이렉트 대상 요청 0, 응답 본문 비노출(`SsrfVectorsSecurityTest`) | 보안 | SEC-51 |
| T-SEC-47 (fresh) | (WO-46, ADR-0010 C-192 (1)) 신규 설치 스택(관리자 없음, 실서버, 라우팅 없음)의 설정 마법사: 빈 토큰은 요청 전 거부, 틀린 토큰은 토큰 안내와 403, 토큰 없는 API 403, 11자 비밀번호는 단계·서버(422)가 거부하고 토큰을 쓰지 않음, 완료 뒤 쓴 토큰 403·다른 설정 요청 404·`/setup` 닫힌 화면·새 관리자 `/login` 로그인(`ui/e2e/specs/fresh/setup-wizard.spec.ts`, `pnpm -C ui e2e:fresh`, CI e2e 샤드 1 docker-fresh). Playwright, traceabilityReport 밖, 수동 증거(WO-53) | E2E(수동 증거) | SEC-47, SEC-48, SEC-31 |
| T-SEC-91a | (WO-46, ST-91-1, 16 §1.4, ADR-0010 C-250 (3)) 에이전트 명령·원격 설정 코드(`io.argos.agent.core.command`·`config`)가 서버 메시지를 코드로 바꾸지 못함: 상수가 아닌 이름의 `Class.forName`·`getMethod`, 클래스 로딩, 메서드 핸들 조회, 스크립트 엔진, 프로세스 실행, 멤버 열거를 위반 픽스처에서 잡고, 소스에 쓴 상수 이름(THREAD_DUMP의 HotSpotDiagnosticMXBean)은 허용(`RemoteControlRulesTest`, `AgentArchitectureTest`에도 포함) | archTest | SEC-91 |
| T-SEC-93a·70a·71a | (WO-46, ADR-0010 C-246 (4)·C-250 (5)) `check-workflows.sh` W7: 93a `pr.yml`에 build-java가 아닌 잡이 `./gradlew securityTest`를 run 스크립트로 실행(주석·단계 이름·한 프로젝트만은 불인정), build-java는 securityTest 미실행 / 70a `sbom-scan` 잡 존재와 `--require agent,server,ui` / 71a `check-sbom.sh --scanner "bash test/release/trivy-scan.sh"`(Trivy 없는 형식 검사만은 거부), 변이 사본은 실패(`.github/scripts/test/check-workflows.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거 | 셸(수동 증거) | SEC-93, SEC-70, SEC-71 |
| T-SEC-08d | (WO-50, ADR-0010 C-250 (8)) JDK 8u261+ 에이전트가 TLS 수집기와 TLSv1.3을 협상하고 배치를 전달, 세션 줄에 협상 프로토콜(`Tls13Jdk8Test`, T-MX-142) | 매트릭스 | SEC-08 |
| T-SV-014g | (쌍 20 마무리, ADR-0010 C-255 (5)) 야간 에러 그룹 정리 잡 설정: `argos.ops.error-group-cleanup.cron` 기본 `0 45 3 * * *`(정합 03:00·사전 정리 03:30 뒤), `.enabled` 기본 true, false·잘못된 cron이면 미예약, 잘못된 cron은 기동 거부(config-validation), 경계는 정확히 90일 전(같으면 유지), 실패 뒤 다음 실행 정상, 동시 실행 1개(`ErrorGroupCleanupJobTest`) | 단위 | F-S19 |
| T-SV-014h | (쌍 20 마무리, ADR-0010 C-255 (5)) 실제 PostgreSQL 16: `last_seen` 91일·90일+1µs 전 그룹 삭제, 89일·정확히 90일 전 유지, 재실행 삭제 0, 25,000행을 10,000행 배치로 삭제(`[c255-error-group-cleanup]`, 참고값)(`ErrorGroupCleanupJobIT`) | 통합 | F-S19 |
| T-SV-014i | (쌍 20 마무리, ADR-0010 C-255 (5)) 정리 전에 다시 발생한 그룹(수집 upsert가 `last_seen` 갱신)은 유지, 삭제 뒤 다시 발생한 그룹은 같은 upsert로 새 발생만으로 재삽입(최초 발생·횟수·대표 스택 새로, 스택 채움 후보), 삭제된 그룹은 API 카탈로그(`CatalogRepository.errorGroups`)에서 빠짐(`ErrorGroupCleanupJobIT`) | 통합 | F-S19 |

### A.3 저장소·API·UI·빌드·NFR (T-ST / T-API / T-UI / T-BLD / T-NFR)

| ID | 내용 | 요구 |
|---|---|---|
| T-ST-001~020 | Q1~Q20(13 문서 소유 기준값) | N-07, Gate 0 |
| T-ST-030~033 | 1/100 CI: 생성·적재·Q12·Q13·Q15·Q16 정합 0 | D-03·12·13 |
| T-ST-040 | (WO-28, ADR-0010 C-99: WO-20 러너는 생성 시 `{retention.*}` 렌더링만) TTL 동작·보존 변경 리허설(연장 MODIFY TTL, 단축 DROP PARTITION) | N-08 |
| T-ST-041 | 코덱·압축률 테이블별 기준 | N-19 |
| T-ST-042 | 백분위 상태 병합 값 오차(1m·1h·1d). 적재 데이터 p99는 버킷별로 꼬리 표본(n × 0.01) 100 미만이면 순위 오차 ≤ 0.5pp, 이상이면 값 오차 ≤ 5%, 값 판정 버킷 0개면 실패(C-219). ci 프로파일은 모든 버킷을 순위 오차 ≤ 0.5pp로 판정하고 값 오차는 기록만(C-221) | A-11 |
| T-ST-050 | 행당 바이트 실측 vs 공식 ±30% | N-19 |
| T-ST-051 | ClickHouse 이전 LTS → 현재 업그레이드, 롤업 읽기 정상 | N-21 |
| T-ST-052 | 마이그레이션 두 경로·MV 4단계 교체 | N-22 |
| T-ST-053 | `argos_reader` 쿼리 상한·`system.query_log` 검증: user = argos_reader, SETTINGS 절의 상한, 조회 문마다 `query_id = <요청 id>-<n>`(내부 probe는 `internal-` 접두)로 API 요청과 상관(`log_comment`는 쓰지 않음, ADR-0010 C-174) | 03 3.2 |
| T-ST-054 | 삭제 뮤테이션 소요(일 파티션) | SEC-33 |
| T-ST-040a~f | (WO-28, C-112·C-238 (3)(12)) a: 보존 대상 테이블 → 보존 키(sql/ext_stat_raw는 stat, metric은 metric), 스테이징 제외 / b: 마지막 행이 오늘 시작(UTC) 전에 만료된 파티션만 보존 밖, 오늘은 제외 / c: API 값이 설정 파일보다 우선, 필드별 단축 감지, 범위 밖 거부(`RetentionPlannerTest`) / d: 기동 시 stat ≠ metric TTL 적용, RETENTION_CHANGED(system) / e: 연장은 MODIFY TTL, part 재작성 0 / f: 단축은 confirm 없으면 400, 있으면 TTL 변경 + 보존 밖 파티션 DROP(분당 10개 상한, `RetentionApplyIT`) | N-08 |
| T-ST-040g | (WO-39, ADR-0010 C-238 (3)) `PUT /admin/settings/retention` 뒤 재기동 없이 조회 경계가 바뀐다(xlog 30 → 3일: 5일 전 범위가 경계 밖), 모든 계열의 원본·롤업 보존이 유효값, 읽을 수 없는 저장값은 마지막 값 유지(`RetentionQueryBoundaryIT`·`QuerySourcesTest`) | N-08 |
| T-API-001 | OpenAPI 린트·`x-argos-role` 전수 | SEC-49 |
| T-API-002 | 호환 diff가 breaking 탐지(필드 제거·타입 변경) | O-R03 |
| T-API-003 | 소스 선택 규칙·`source` 응답·마지막 2분 원본 | 02 §6.3 |
| T-API-004 | 범위 상한·행 제한·타임아웃·에러 본문 표준 | 03 3.2 |
| T-API-005 | ID 단건 조회(ts 복원), trace 24h 기본 | D-11 |
| T-API-005b | (쌍 15 마무리, ADR-0010 C-223 (1)(2)) trace 호출자: 들어온 traceparent의 parent span id가 trace 안 트랜잭션의 span_id면 그것이 호출자(Argos tracestate의 호출 앱과 같을 때), 없을 때만 시간 덮기. 같은 밀리초에 시작한 호출자와 첫 피호출자가 다음 피호출자를 함께 덮어도 각 피호출자가 자기 호출자·호출 step을 얻는다(`TraceServiceTest`, 실스택 시드 timeout hop trace) | D-11, F-U10 |
| T-API-006 | XLog 10만 점 초과 결정적 샘플링 `shown/total` | A-5 |
| T-API-007 | WS 프레임 스키마·구독 상한·인증 | SEC-44 |
| T-API-007a | WS 클라이언트 프레임(14 §5.2) 파싱: subscribe·unsubscribe·ping, 잘못된 프레임은 `invalid_params`(유효한 id는 유지, 보낸 값은 되돌리지 않음) | SEC-44 |
| T-API-007b | 구독: ack(id·topic·since) 뒤 push, 구독 20개 상한(21번째 `limit_exceeded`, 연결 유지), 연결당 구독 레이트 리밋(용량 20·초당 1), `topic_unknown`, admin 토픽 권한·역할 강등 시 해당 구독만 종료, ping → pong | SEC-44 |
| T-API-007c | 연결 상한: 메시지 4,096 UTF-8 바이트 처리·4,097바이트 close 4413, 60초 무수신 close 4408(59초 유지), 사용자당 5연결(6번째 4429), 서버 종료 시 1012 | SEC-44 |
| T-API-007d | 서버 프레임 벡터 고정본 = 서버가 쓰는 프레임(모든 종류), 생성 결과 결정적 | SEC-44 |
| T-API-008 | 웹훅 페이로드 `schema_version`·템플릿 변수 집합 | SEC-39, O-R03 |
| T-API-009 | 설정 키 스냅샷(에이전트·서버) | O-R03 |
| T-API-010 | 권한 매트릭스 생성 실행 | SEC-49 |
| T-API-011a | (WO-36, ADR-0010 C-222 (3)·(9)) sql·external 통계 `sort=p95_ms`가 행의 버킷 p95(C-14) 순서(내림·오름), 생성기 데이터에서도 내림차순(`StatsScreenParamsIT`, 실제 CH·PG) | F-U05·U06, 14 §4.8 |
| T-API-011b | (WO-36, C-222 (3)·(9)) errors/groups `compare_prev`: `delta.count` = (현재 − 직전) / 직전, 직전 0이면 null, 생성기 데이터에서 직접 계산한 값과 일치 | F-U07, 14 §4.8 |
| T-API-011c | (쌍 9 마무리, ADR-0010 C-222 (7)) `external/{hostId}` 시계열에 버킷별 `timeouts`·`connect_failures`(덮인 빈 버킷 0), 다른 통계 시계열에는 없음(`StatsScreenParamsIT`, 실제 CH·PG). 14 §4.8 정정(비파괴 가산) | F-U05, 14 §4.8 |
| T-API-011d | (쌍 14 마무리, ADR-0010 C-237 (8), D-20) `services/stats`에서 BATCH 트랜잭션은 Apdex에 넣지 않는다: BATCH만 있는 서비스는 `kind=BATCH`·`ALL`에서 `apdex` null, HTTP·BATCH가 섞인 서비스는 HTTP 건수로만 계산, HTTP 결과 불변, `sort=apdex`에서 null 행은 마지막, CSV apdex 칸 비움(`StatsScreenParamsIT`, 실제 CH·PG). UI는 null을 '—'(`ServicesPage.test`) | D-20, F-U05, 14 §4.8 |
| T-API-012a | (WO-38, ADR-0010 C-227 (3)·C-228 (2)(7)) 알림 응답 추가 필드: 실제 엔진의 모든 이벤트에 `reason`(닫힌 목록, V009 이전 행 null), events·`/overview/alerts`·대시보드 `firing[]`의 `rule` {id, name, metric, unit}, 규칙 이력 `changed_by_name`, `AlertRuleRef.metric`·`unit` 열거값 = `AlertMetric`(`AlertsApiIT`, `AlertSchemaEnumsTest`) | F-S17, F-S26 |
| T-API-013a~c | (WO-39, ADR-0010 C-241 (1)) a: `GET /about`(버전·커밋 = `X-Argos-Server-Version`, 프로토콜, `agent_versions[{version,count}]`, 가동 시간)·`GET /about/licenses`(server·ui·agent 구획, 생성 목록 없으면 `available=false`·`reason=not_generated`, 형식 오류 `unreadable`, 5,000개 넘으면 `truncated`, 네트워크 없음) / b: `GET /apps`·`/apps/{id}`의 `tokens_active`(활성 + 회전 유예, `AppsAdminIT`) / c: 액티브 경과 색 기본 임계 `argos.ui.active-thresholds-ms`(기본 1000·3000·8000, 잘못된 값은 기본값), REST에만 `default_thresholds_ms`(`ActiveThresholdsTest`) | O-R12, O-L04, F-U04 |
| T-API-015a~e | (C-266, F-U15) 사용자 정의 대시보드 `/dashboards`(14 §4.18). a: 실제 PG(`CustomDashboardsIT`) 생성 201(소유자·비공개·revision 1·보낸 정의 그대로·UUIDv4·no-store)·조회·목록 수정 최신순(정의 없음)·교체(revision 2)·복제(호출자 소유 비공개 사본)·삭제 204 뒤 404 / b: 비공개는 소유자만(다른 조회자·운영자·관리자 404), 공유는 모든 역할이 읽고 복제, 수정·삭제는 소유자와 관리자만(그 밖 403 `not_owner`), 미인증 401, CSRF 헤더 없는 쓰기 403 / c: 정의 검증(`DashboardDefinitionsTest` + API): 12칸 격자(x 0~11, w 2~12, x + w ≤ 12, h 1~4, y 0~199), 닫힌 종류·필드·시리즈·정렬, 모르는 필드 거부(모든 단계), 참조(`$apps`·`$instance`·양의 id), 임계 순서, 위젯 51개 `limit_exceeded`, 256 KiB 초과 `payload_too_large`, 제목·설명·공유 값 / d: 같은 revision을 읽은 두 편집자 중 먼저 저장한 쪽만 반영, 늦은 쪽 409 `invalid_state`(revision: conflict)이고 행 불변 / e: 사용자당 100개(101번째 생성·복제 409, 하나 지우면 다시 가능) | F-U15, SEC-49, SEC-50, 14 §4.18 |
| T-API-016a~d | (C-266, F-U11) 애플리케이션 맵 API `GET /apps/{appId}/map`·`GET /map`. a: 저장소 없는 조립(`MapGraphTest`): 중심에서 양방향 홉·`depth − 1` 홉 앱의 DB·외부 노드, 같은 쌍에서 `client` 간선이 `trace` 간선보다 우선, 노드 200개 상한(중심 우선·`calls` 순·잘린 노드 간선 제외), 호스트 해석 규칙(인스턴스 이름 `host:port`, 인스턴스 호스트 + 포트, 같은 환경 앱 이름, 기본 포트, 모호·미지 호스트는 외부), 트레이스 구간(범위 마지막 1시간·원본 보존 안), `depth` 1·2 / b: 실제 CH·PG(`MapIT`): 깊이 1·2의 노드·간선·수치, 기본 설정(`caller_app_id` 0)의 span id 조인과 `caller_app_id` 간선, 다른 트레이스의 같은 span id와 고아 피호출은 간선 아님, 인스턴스 이름·앱 이름으로 해석된 호스트의 `client` 간선(타임아웃·`time_share`), 호출 없는 앱 / c: 환경 맵(호출 없는 앱 포함, 다른 환경 앱은 후보 아님), `kind` 필터, 요청당 ClickHouse 문 4개(`argos_reader`, 행 단위 Java 처리 없음) / d: 노드 상한(앱 1 + DB 205 → 200, `meta.truncated`, `nodes_total` 206, 중심 유지), `depth` 3·역순 범위 400, 없는 앱 404 | F-U11, 14 §4.8 |
| T-API-017a~c | (C-266, F-U07) 에러 이슈 상태·회귀(14 §4.8). a: 규칙(`ErrorIssueRulesTest`, 저장소 없음): 버전 순서(`VersionOrder`: 숫자 버전·알려진 한정자·빌드 메타데이터 무시·미지 한정자 순서 없음, 그 밖은 사전 `first_seen` 순), 회귀 = 해결 + 변경 뒤 발생(같은 시각은 아님, 정리된 그룹은 아님), 해결 버전이 있으면 그 버전 이상만 회귀·옛 버전은 아님·버전 없음·순서 불명은 시간만으로 회귀, 무시·열림은 회귀 없음, 상태 필터(기본 = 무시 제외, open은 회귀 포함, regressed 단독, resolved는 회귀 제외, all, 모르는 값 거부)와 남길·뺄 그룹 목록 / b: 실제 PG·CH(`ErrorIssueStatusIT`): 목록·상세의 `status`·`regressed`·`issue`, 시간 회귀·해결 버전 회귀(같은 버전)·옛 버전 비회귀·무시 유지, `status` 필터가 ClickHouse 문을 좁힘(`limit`·`truncated` 유지, `new_only` 조합), 잘못된 값 400 `filter_invalid`, 상세 이력 최신순(사용자·메모·버전), CSV `status`·`regressed` 열, 다시 해결하면 회귀 끝, 그룹당 이력 100개(상세 50개) / c: `PUT .../status` 운영자·관리자 성공·조회자 403, 필드별 400(status required·invalid, resolved_in_version not_allowed·too_long·control_character, note too_long·control_character), 미지 그룹·앱 404, 거부된 호출은 행을 쓰지 않음(단위 + IT) | F-U07, SEC-49, 14 §4.8 |
| T-API-018a·b | (C-270, F-U02) XLog 요약 백분위(14 §4.5). a: 수준 계산(`XlogPercentileLevelTest`, 저장소 없음): `quantileExact`의 `floor(level·n)` 색인이 최근접 순위 `ceil(p·n) − 1`(정수 연산 기준값)과 n = 1~100,000·정확 상한 경계에서 같다, p50·p95 / b: 실제 ClickHouse(`XlogIT`): 요약의 `p50_ms`·`p95_ms` = 같은 영역의 정렬 배열에서 독립으로 읽은 최근접 순위 값, `percentiles_estimated` false, 빈 영역은 count 0·null | F-U02, 14 §4.5 |
| T-UI-001 | XLog 좌표·선택 영역 계산·결정적 샘플 표시 | F-U02 |
| T-UI-002 | 시간 범위 상태 리듀서(드래그·프리셋·이동·실시간 해제) | 05 §2.0 |
| T-UI-003 | URL ↔ 상태 직렬화·스키마 검증·1KB 상한 | F-U14, SEC-64 |
| T-UI-004 | 표 공통(정렬·열 필터·값 클릭 필터·CSV 접두) | F-U16, SEC-63 |
| T-UI-004c | (2026-12-10 PM 수정) 표 공통 비제어 열 보임: 첫 렌더 뒤에 생긴 열(요약이 알려 준 열 등)은 `defaultHidden`이 아니면 보이고, 사용자가 고른 열 보임은 그때 있던 열에 대해 유지(전에는 첫 렌더의 열만 보여 나중 열이 숨었다, DBM 목록 역할 열 결함의 공통 원인) | F-U16 |
| T-UI-005 | 수집 데이터 렌더 컴포넌트 XSS 페이로드 → 텍스트 | SEC-61 |
| T-UI-006 | 하드코딩 문자열 린트, en 키 누락 0, ko 용어표 적용 | F-U13 |
| T-UI-007 | 결측 표시(`—`/"측정 불가")가 0과 구분 | D-23 |
| T-UI-008 | 상태 모델 색 매핑, 알림 상태 라벨(ko) | F-S28, 부록 B |
| T-UI-030~032 | (C-266, F-U11) 애플리케이션 맵 화면. 030: 계층형 배치(`layout.test.ts`: 호출자 왼쪽 → 피호출자 오른쪽 최장 경로 층, 입력 순서와 무관한 결정적 위치, 순환·자기 호출·미지 노드, 겹침 0, 간선 없는 노드는 아래 격자, 무게중심 정렬), 에러율 단계(1%·5%)·굵기(분당 호출 제곱근)·곡선, 뷰어 위치 저장(`argos.ui.mapPositions`, 맵별·최근 20개·깨진 값 무시) / 031: 화면(`MapPage.test.tsx`): 요청(범위·종류·`depth=2`), 응답의 노드·간선 전부(상태 테두리·알약, TPS·p95·에러율, DB·외부 노드, 에러 단계 색, 트레이스 점선, 중심), 노드 패널(수치·범위를 잇는 대시보드·서비스·SQL·외부 호출 링크)·간선 패널(호출 수치·출처·링크), 키보드(Tab·Enter·Escape, Shift+방향키 이동과 저장, 배치 되돌리기), 노드 상한·트레이스 구간 안내, 환경 맵, 수집 이름 텍스트 렌더(T-UI-005) / 032: 스켈레톤·빈 상태(다음 행동·범위 넓히기)·호출 없는 단독 앱·오류(요청 ID·재시도) | F-U11, SEC-61, 15 §13.1 |
| T-UI-033·034 | (C-266, F-U15) 사용자 정의 대시보드 화면. 033: 배치 모델(`layout.test.ts`: 격자 안으로 고정, 옮긴·키운 위젯이 덮는 위젯은 아래로 연쇄 밀림·겹침 0, 첫 빈자리, 방향키·Shift+방향키·Delete 대응)과 편집기(`CustomDashboardPage.test.tsx`: 키보드 이동·크기와 aria-live 안내, Delete 삭제, 패널에서 위젯 추가, 읽은 revision으로 저장, 충돌 409에서 편집 유지·다시 불러오기, 저장 안 한 변경의 이탈 확인, 읽기 전용·없음 상태) / 034: 정의 코덱(`definition.test.ts`: 서버 규칙과 같은 엄격 파싱·직렬화 왕복·변수 해석·템플릿 3종 유효)·위젯 데이터 규칙(`widgets.test.ts`: 숫자 임계 상태, 알림 앱 필터, 여러 앱 통계 병합, 버킷 정렬, 풀별 선)·목록(`CustomDashboardsPage.test.tsx`: 내 것·공유 구분, 템플릿 생성, 확인 뒤 삭제, 소유 상한 안내)과 수집·입력 문자열 텍스트 렌더(T-UI-005) | F-U15, SEC-61, 15 §13.1 |
| T-UI-040~042 | (C-266) 040 기간 비교 화면(F-U12): 모델(`model.test.ts`: 프리셋별 비교 범위·배포 전 1시간·직접 지정 검증, 길이가 다른 기간의 환산, 최근 배포, 두 목록 병합과 p95 절대 차이 순 서비스, SQL·호스트 시간 변화 상위 10, 에러 그룹 신규·소멸, 경과 기준 겹친 시계열)과 화면(`ComparePage.test.tsx`: 기존 API를 기간마다 한 번씩 기준·비교 범위로 호출, 지표·증감·서비스 순서·SQL·외부·에러 카드, 범례의 비교 기간 이름, 지난주 전환과 URL, 배포 없음·빈 상태의 다음 행동, 카드별 오류·재시도, 직접 지정 URL·환산 안내, 수집 이름 텍스트 렌더(T-UI-005)) / 041 두 스레드 덤프 비교(F-U08, 15 §9.8): 모델(`dumpDiff.test.ts`: 상태별 수 변화, 같은 스택 강조 규칙(BLOCKED·같은 트랜잭션·RUNNABLE, 쉬는 대기는 건수만), id + 이름 동일성, 새로 생긴·사라진 스레드, 락 보유·대기 변화와 계속되는 경합 먼저, 잘림)와 탭(`DumpsTab.test.tsx`: 두 덤프 시각 순 비교, 열람 가능한 덤프 둘 미만이면 비활성 + 사유, 두 덤프 수집 문자열 텍스트 렌더) / 042 에러 이슈 상태 화면(F-U07, `issue/IssueStatus.test.tsx`): 기본 필터 `status=open`과 URL, 상태 알약·회귀 배지, 조회자 동작 없음, 해결 대화상자(버전·메모 본문, CSRF 헤더, 목록 재조회, 행 열림 없음), Esc 닫기·열림으로 두기 본문, 403 문구, 상세 이슈 카드·이력 최신순, 메모·버전·사용자 이름 텍스트 렌더(T-UI-005) | F-U12, F-U08, F-U07, SEC-61, 15 §13.1 |
| T-UI-050~053 | (C-265, F-U05·U06) 서비스 허브와 SQL "지금 실행 중". 050: 허브 모델(`hubModel.test.ts`): 에러율·Apdex 신호 단계, 서비스 행(버전 없는 행)·초당 요청, 시간 구성(나머지 = 1 − SQL − 외부, 비율이 없으면 결측, 겹치면 막대 축소), 버전 배포 순서·마지막 버전 변화·머리 버전, 히스토그램(칸 폭, 정확한 p50·p95·1초 이상·칸별 실패, 표본 추출 가중 N = ⌈total/limit⌉, 점 없음·잘림), SQL 행 결합(대상 DB·실행당 평균·행 수, 없으면 결측), DB·호스트 의존성(유일할 때만 시간 비중, 문제 배지), 탐색 링크의 XLog URL 스키마(`f.service`·`f.elapsed_ms.gte`·시간·종류)·액티브 `f.state=SQL` 링크, 대표 트랜잭션 검색 본문 / 051: 허브 화면(`ServiceDetailPage.test.tsx`): 부가 요청(서비스 행 Top 500·`compare_prev`, 원본 구간의 SQL 목록·XLog 점, 탭을 열기 전 검색 0), 위치 표시·알약·주 버튼, 핵심 신호 값·변화·배포 점선, 시간 구성·버전 비교 변화, 분포(칸·p50·p95·1초 이상 링크, 표본 "≈"·안내, 대체 표), SQL 탭·의존성(맵 링크, DB `f.db` 링크), 대표 트랜잭션 3검색·상세 링크, 부가 요청 실패는 그 카드만 '—'·안내, 카드 모양 스켈레톤 / 052: 실행 중 SQL 묶기(`runningSql.test.ts`: 상태 SQL만, 문장별 건수·최장 경과·인스턴스, 락 대기 의심 경계 3건·3초 포함) / 053: SQL 목록 카드(`SqlPage.test.tsx`: REST `kind=ALL` 스냅샷 → Top N 위 카드·락 배지와 툴팁 문구, `active` push 교체·빈 상태, 행 → `/apps/:appId/active?f.state=SQL`, 실패는 카드만) | F-U05, F-U06, 15 §13.1 |
| T-UI-070~073 | (C-265 (2)(3), F-U02) 트랜잭션 탐색과 트랜잭션 상세 재설계(15 §9.4 재설계 배치, §9.13). 070: 탐색 모델(`explore/model/explore.test.ts`): 선택 없는 범위·선택 경계의 요약 요청과 패싯 자기 필드 제외, 응답시간 긴 순 상위 1,000행에서 최근접 순위 p50·p95가 정확할 때만(아니면 결측), 에러 수(요약 그룹이 전체를 덮고 건수가 같을 때·에러 조건·전체 목록), 행 구성 막대(응답시간으로 자름)와 시간 가중 평균, 인스턴스별·에러별 묶기(큰 그룹 먼저, 에러 없음 끝, 이름 없는 클래스는 조건 없음), 조건 토글·20개 상한·응답시간 범위·셀 포함/제외, 패싯(상태·서비스·인스턴스·HTTP·에러 클래스, 비중·체크), 칩 이름, 탐색 링크(XLog 선택·서비스 허브 "느린 요청 탐색"·SQL, 2KB 안), 보기 저장(`argos.ui.exploreViews`, 사용자 ID·원격 IP 조건 미저장, 같은 이름 교체, 30개 상한, 깨진 값은 없음) / 071: 탐색 화면(`ExplorePage.test.tsx`): 플레이스홀더가 아닌 화면, 검색·요약 요청 = URL 질문, 칩 이름, 요약 수치·패싯·행 구성 막대, 결측 p95와 사유, 패싯·조건 추가 폼 → URL, 묶기 순서로 상세 열기(`back`·`ts`, 이전·다음 = 보인 순서), 서버 CSV, 24시간 초과 범위 미요청, 보기 저장, 수집 이름 텍스트 렌더(T-UI-005) / 072: 상세 재설계(`TransactionPage.redesign.test.tsx`·`model/criticalPath.test.ts`·`data/listContext.test.ts`): 상태 알약·mono 제목·주 버튼 1개·트레이스 없음 사유, 사실 7칸·인스턴스 링크, 시간 구성(SQL·외부·커넥션 대기·코드 = 응답시간), 임계 경로(UI 계산, 병렬 자식 포함, 점 이벤트·SUMMARY 제외)와 토글, 접힌 반복 `× N`·N+1 배지(같은 SQL 10회 이상)·접힌 반복 패널(합계·회당 평균·최대·바인드 모드·SQL 통계·탐색 링크), 선택 없음 안내, 더 보기 메뉴의 ID 복사, 탐색에서 연 상세의 돌아가기·이전·다음 / 073: XLog 선택 요약의 "탐색에서 열기"(`SelectionSummaryPanel.test.tsx`: 같은 `sel`·`f=`·종류) | F-U02, SEC-40, SEC-60 |
| T-E2E-090~099 | 전체 현황(WO-31): 1366×768 30개 앱 무스크롤, 환경·그룹 필터, 타일/표 전환(앱 12개 이하면 타일 기본, 선택은 localStorage, ADR-0010 C-264), 키오스크, 앱별 이름·10개 항목 = API 응답(결측은 결측), 정렬·이상 앱 상단 고정, FIRING 패널, 서버 상태 패널, 행 클릭 시 범위 유지, 실서버 WS 갱신 | F-U16·U17, T-ACPT-16 |
| T-E2E-090a~d | 전체 현황 시각 기준 이미지(e2e:docker): 로딩(2초 뒤 안내 'Still loading…', C-218 (4))·앱 없는 환경·오류(요청 ID·재시도)·정상 | F-U16, 05 §2.0-8 |
| T-E2E-stats-1~10 | 통계 화면(WO-36, ADR-0010 C-222 (9)): `required/stats.yaml`의 05 §2.5 체크리스트(2.5-1 표 공통 4종·2.5-2 서비스 상세·2.5-3 SQL 상세·2.5-4 외부 호출 호스트별 timeout·connect fail·2.5-5 에러 분석). 8(맵 외부 노드 링크)은 owner WO-70(F-U11), 10(대표 스택 앱 프레임 굵게)은 owner WO-26, 둘 다 컴포넌트·fixme까지 | F-U05~U07, 05 §2.5 |
| T-E2E-stats-20~28 | 20~23: STATISTICS 메뉴 4종이 실화면(= API, 1366×768 가로 스크롤 없음, axe Critical 0, 증거 스크린샷) / 24: 키보드 목록 → 상세 → 뒤로(범위 유지) / 25~27: T-ACPT-03(SQL 1일 Top N, 배치 제외)·T-ACPT-11(호스트별 timeout·connect fail = API)·T-ACPT-01 마지막 구간의 자동 부분 / 28: 시드 XSS 서비스 이름이 텍스트 | F-U05~U07, SEC-61 |
| T-E2E-stats-30~36 | 통계 시각 기준 이미지(e2e:docker): 로딩·빈 범위(다음 행동)·API 상한 초과 오류(요청 ID)·4종 목록 정상 | F-U16, 05 §2.0-8 |
| T-E2E-stats-37~39 | fixme(owner 명시): 37 에이전트가 분류한 TIMEOUT·CONNECT_FAIL의 외부 통계(owner WO-16, C-223 (7)), 38 대표 스택 앱 프레임 굵게(owner WO-26), 39 외부 호출 → 맵 외부 노드 링크(owner WO-70, F-U11) | F-U05~U07, F-U11 |
| T-E2E-service-version-1·2 | T-ACPT-04: 서비스 상세의 버전별 p95(= `by_version`)와 배포 마커(= `GET /events`), 목록의 버전 분리 | F-U05 |
| T-E2E-errors-1~4 | T-ACPT-13: 1 대시보드·메뉴·new 필터에서 3클릭 안에 신규 그룹 대표 스택 / 2 new 목록 = `new_only=true`, 버전·인스턴스 분포 = API / 3 최근 10건 = `recent_tx`, 상세 링크 / 4 실데이터 대표 스택이 비어 있지 않음(fixme, owner WO-19, C-222 (1)) | F-U07 |
| T-E2E-active-1~12 | 액티브 트랜잭션(WO-35, ADR-0010 C-225 (8)): `required/active.yaml`의 05 §2.6 체크리스트(필수). 인스턴스 막대·경과 4구간(= 마지막 push·REST), 경과 색 임계 설정, 막대 클릭 `f.instance`, 9개 열(수집 안 함 표시), 경과 정렬·5초 갱신·서버 시계 'N초 전', 일시 정지·재개, 상태·서비스·종류 필터, 스택·스레드 덤프(명령 API 전까지 사유와 함께 비활성, WO-26·WO-17), 최근 완료 링크, 규칙 링크, 갱신 멈춤 배지 | F-U04, 05 §2.6 |
| T-E2E-active-20~31 | 20~23: 실서버(개발 전용 FakeAgent 피더 `:server:activeFeedJar`, C-225 (1)) 화면 값 = 실제 push·REST, 5초 갱신·'N초 전' ≤ 11초(C-225 (6)), 일시 정지, 필터 → URL / 24·25: 스텁 갱신 멈춤·재연결, WARN·STALE 배지·잘림 안내 / 26: 사용자 임계 2/5/10초(localStorage, C-225 (3)) / 27: 8초 이상 행의 스택·스레드 덤프 버튼이 운영자에게 활성, 조회자에게 권한 사유와 함께 비활성(WO-37로 명령이 생겨 문구 변경, C-234 (9))·최근 완료 XLog 링크 / 28: 수집 문자열 XSS → 텍스트 / 29: 1366×768 가로 스크롤 없음·axe Critical 0 / 30: T-ACPT-02 선택한 8초 이상 요청의 스레드 스택 30초 안·상태별·트랜잭션 연결, 덤프는 덤프 탭으로(fixme 해제, WO-37 명령 피더, C-234 (9)) / 31: fixme 실제 에이전트 스냅숏(owner WO-16) | F-U04, SEC-61, T-ACPT-02 |
| T-E2E-active-31a·31b | (WO-16, ADR-0010 C-225 (1)·C-229 (9)) 실제 에이전트의 액티브 스냅숏: a 단위(`ActiveSnapshotterTest`·`PreparedBatchDictionaryTest`) 경과 내림차순·최대 500개·고정 크기 힙·상태(IN_SQL sql_id·IN_DBC_WAIT·IN_HTTP·IN_ASYNC)·캡처 모드 적용된 user_id·remote_ip·SQL 문 사전 선전송·`max_active_items` / b 통합(`ActiveSnapshotE2eTest`) 샘플 앱의 느린 요청이 IN_SQL과 sql_id 사전과 함께 5초 안에 보고됨 | F-A10, F-U08 |
| T-E2E-active-40~43 | 액티브 시각 기준 이미지(e2e:docker): 로딩·연결된 인스턴스 없음·오류(요청 ID)·정상(고정 스텁 스냅숏, 느린 행 선택) | F-U16, 05 §2.0-8 |
| T-E2E-instance-1~6 | 인스턴스 상세(WO-37, ADR-0010 C-234 (9)): `required/instance.yaml`의 05 §2.7-1~6 체크리스트(필수). 헤더 = API, 패널 = 메트릭 API, 환경 탭(유효 설정·원격 허용 키·모듈 상태·공개 자가 진단 요약), 키보드로 명령·덤프 탭, 링크 4개 | F-U08, F-U16 |
| T-E2E-instance-20~28 | 20: 실제 에이전트 인스턴스 헤더 = `GET /instances/{id}`·범위 이벤트, 목록 = `GET /apps/{id}/instances` / 21: 패널 = 메트릭 API, 커서 하나, 드래그 → 전역 범위 / 22a: 조회자에게 환경 덤프·유효 설정·자가 진단 원문·명령·덤프가 아닌 이유 / 22b: 운영자: 서버 유효 설정과 자가 진단(값·출처) 병합, 모듈 상태·사유, 자가 진단 원문은 '최근 자가 진단 보기'를 누를 때만 읽음(C-234 (3)) / 22c: 관리자: 에이전트가 가린 환경 덤프(구획 텍스트, `****(len=N)`), 원문 비밀 0, 긴 유닉스 경로는 가리지 않음(C-235 (3)(c)) / 23: 링크 4개(범위·종류 유지) / 24: T-ACPT-06 자동 부분(7일 heap = 롤업 + 끝 raw, `source=mixed`, C-234 (4)) / 25: T-ACPT-07 자동 부분(공개 요약 = 자체 시리즈, 드롭 0) / 26: T-ACPT-14 자동 부분(비교의 이상 인스턴스 → 상세) / 27: 1366×768 가로 스크롤 없음·axe Critical 0 / 28: 환경 덤프의 ARGOS_SEED XSS 문자열 = 텍스트, 딥링크 복원 | F-U08, SEC-20, SEC-21, SEC-61, T-ACPT-06·07·14 |
| T-E2E-instance-40~43 | 인스턴스 상세 시각 기준 이미지(e2e:docker): 로딩·알 수 없는 인스턴스(다음 행동)·오류(요청 ID)·정상 | F-U16, 05 §2.0 |
| T-E2E-dumps-1·2 | 명령·덤프(WO-37): `required/dumps.yaml`의 05 §2.7-4(명령 이력 = API, 역할별 버튼)·§2.7-5(덤프 뷰어) 체크리스트(필수) | F-U08, F-A12 |
| T-E2E-dumps-20~30 | 20: 명령 탭 스레드 덤프 왕복(queued → done, 이력 행, 뷰어 = 결과) / 21: 역할별 버튼(조회자 0·운영자 3·관리자 5)과 서버 403 일치 / 22: 같은 스택 ×N·데드락·락·가상 스레드·검색·트랜잭션 링크 = 결과 / 23: .txt 다운로드 = `?format=text`, 파일 이름은 인스턴스 id·시각만 / 24: 잘림 안내, 최근 20개 / 25: 관리자 환경 덤프(가린 값 그대로, 원문 비밀 0), 운영자는 못 읽음 / 26: 자가 진단 모듈(사유)·유효 설정·출처 = 결과, 환경 탭은 누를 때만 원문을 읽음(C-234 (3)) / 27: 스텁 답(오프라인·429 Retry-After·TTL 만료·잘림) / 28: 덤프 수집 문자열 XSS → 텍스트 / 29: 1366×768 가로 스크롤 없음·axe Critical 0 / 30: 실제 에이전트(shop-boot3, JDK 21, 가상 스레드) 덤프 왕복 | F-U08, F-A12, SEC-20, SEC-21, SEC-61 |
| T-E2E-dumps-40·41 | 덤프 뷰어 시각 기준 이미지(e2e:docker): 정상·잘림 | F-U16, 05 §2.0 |
| T-E2E-dumps-50 | (C-266, 스텁 답, e2e:docker에서도 실행) 두 덤프 비교: 시각 순 앞·뒤, 상태별 합계 변화 = 두 결과, 같은 스택 강조 수 > 0, 새로 생긴·사라진 스레드 1개씩, 1366×768 가로 스크롤 없음·axe Critical 0 | F-U08, 05 §2.7-5 |
| T-E2E-alerts-1~3 | 알림(WO-25, C-226 (13)): 1 앱 대시보드 'Firing alerts' 패널 = 알림 엔진 firing 응답(시드의 실제 FIRING 포함), 행 → `/alerts?app=<id>&alert=<event id>` / 2 전체 현황에 시드의 실제 FIRING이 나열되고 앱 알림 셀에 셈, 행 → `/alerts?state=firing&alert=<event id>` / 3 기본 템플릿 추천 규칙이 주 앱에 적용(GET /alerts/rules, 활성) | F-S06, F-S24, 05 §2.3-5·§2.10-4 |
| T-E2E-alerts-4~12 | 알림 화면(WO-38, ADR-0010 C-228 (7)), 실스택 직렬: 4 오류율 템플릿에서 만든 규칙(변경 필드 표시)의 7일 미리보기 = API 재질의, 저장·목록 / 5 저장한 규칙이 발화해 고정 패널·목록에 FIRING(API와 같음), 메모와 함께 ACK → ACKED(사용자·메모), 배지 감소 / 6 행에서 대상 일시 중지 → GET /alerts/mutes에 나열, 해제 / 7 채널: 웹훅 목적지 검증(10.0.0.1·169.254.169.254 → 422), URL 마스킹만, 가짜 수신기로 테스트 전송과 상태, 이메일 `o***@도메인`, Slack, 서명 키 회전 1회 표시 / 8 이력 10열·필터 = 서버 매개변수와 같은 질문의 응답·7·30일 통계·전 앱 보기 / 9 전체 현황의 ACKED 행 → ACKED 이력과 그 알림(C-226 (8)) / 10 1366에서 규칙 이름 잘림 없음·대시보드 값/임계치 단위 / 11 비로그인 알림 링크가 로그인 뒤 복귀, 이력 딥 링크가 대시보드를 발화 ±15분 절대 범위로 / 12 실시간 이력이 서버 `alert` push로 고정 패널 갱신 | F-S17, F-S24~27, 05 §2.4·§2.9 |
| T-E2E-alerts-20~25 | 알림 시각 기준 이미지(e2e:docker): 20 이력 로딩 / 21 이벤트 없는 범위(다음 행동 안내) / 22 오류(요청 ID·재시도) / 23 고정 알림·채널 상태·10열 이력 / 24 오류율 템플릿 규칙 편집기와 미리보기 / 25 마스킹된 대상과 상태의 채널 목록 | F-U16, 05 §2.0 |
| T-E2E-alerts-30~40 | `required/alerts.yaml`의 05 §2.4-1~5·§2.9-1~6 체크리스트(필수): 편집기 전 필드·허용 변수만, 7일 미리보기(500ms 디바운스) = API, 템플릿 생성·변경 표시, 복제·비활성≠삭제·이력 = API, 채널 목적지 검증·마스킹·테스트 전송, FIRING·ACKED 고정·채널 상태, 10열 = /alerts/events, 필터 = 서버 매개변수, 행 동작, 7·30일 통계 = /alerts/stats, 전체 현황 → 전 앱 이력 | F-S17, F-S24~27, 05 §2.4·§2.9 |
| T-E2E-057·058 | (WO-26, C-136 (3)·C-153) 057: 설정 마법사 첫 앱 단계가 앱을 등록하고 에이전트 토큰을 1회 표시(다시 볼 수 없음) / 058: `/account`가 본인 세션을 현재 표시와 함께 나열하고 다른 세션을 즉시 종료(실서버) | F-S30, SEC-42 |
| T-E2E-059 | (WO-46, ADR-0010 C-192 (1)) 신규 설치 실서버에서 설정 마법사 끝까지: 설정 토큰 → 관리자(12자) → IP 수집 단계(ST-31-3: masked 기본 선택, 선택 저장) → 첫 앱과 에이전트 토큰 1회 표시(no-store, 페이지가 보관 안 함) → 완료(`ui/e2e/specs/fresh/setup-wizard.spec.ts`, `pnpm -C ui e2e:fresh`, T-SEC-47 (fresh)와 같은 시험). Playwright, traceabilityReport 밖, 수동 증거(WO-53) | F-S30, SEC-47, SEC-31 |
| T-E2E-async-1~3 | (WO-15, ADR-0010 C-232 (6)(8), 실서버 shop-boot3 + 에이전트) 1: executor·CompletableFuture·@Async SQL이 요청 트랜잭션 상세에 step으로(타임라인·요약 = API) / 2: 호출 트리가 각 비동기 분기의 SQL 행을 API대로 / 3: 가상 스레드(SAMPLE_VT, JDK 21) 요청의 CPU·할당 'Not measurable'·VT 배지(JVM 없는 e2e:docker에서는 skip) | F-A07, F-A30, D-23 |
| T-E2E-admin-1~13 | 관리 화면(WO-39, ADR-0010 C-241): `required/admin.yaml`의 05 §2.11-1~10(앱 8열·인스턴스 9열·승인 대기·토큰·설정 변경·킬 스위치·설치 안내·수집 상태 순위·개인정보·라이선스)과 15 §9.10-1~3(사용자·감사·about) 체크리스트(필수) | F-S29, F-S30, 05 §2.11 |
| T-E2E-admin-20~29 | 20: T-ACPT-07 자동 부분(새 앱·설치 안내·토큰 1회 표시로 실제 에이전트 부착) / 21: T-ACPT-18 자동 부분(원격 허용 키 변경·사유·diff = 미리보기·적용·이력·되돌리기, 로컬 키 잠금·422) / 22: 킬 스위치(취소 시 요청 0, 켜면 WARN kill_switch) / 23: 승인 대기(같은 앱 이름의 새 env, 승인 시 토큰 1회) / 24: 토큰 회전 7일 유예·폐기 경고·세션 종료 / 25: 사용자 생성·첫 비밀번호 변경 강제·역할 메뉴·세션 종료 / 26: 감사 행 = `GET /admin/audit`, CSV / 27: 개인정보 4모드 = API, 삭제 요청 done(대상은 본문에만, C-241 (3)) / 28: 수집 상태 순위 = API, 대시보드 '제외 N' 링크(C-211 (2)) / 29: about·licenses = API | F-S29, F-S30, SEC-33, T-ACPT-07·18 |
| T-E2E-admin-40~43 | 관리 화면 시각 기준 이미지(e2e:docker): 앱 목록·설정 diff 대화상자·1회 표시 토큰(값 가림)·서버가 요청을 거부할 때(4xx, 요청 ID)의 앱 목록 | F-U16, 05 §2.0 |
| T-E2E-search-1~8 | 전역 검색(WO-39): 1 tx id 한 건이면 바로 상세 / 2 trace id → trace 화면 / 3 T-ACPT-12 `user:<id>` 범위 결과 = `GET /search` / 4 24시간 넘는 request id 검색은 보내지 않고 범위 축소 안내 / 5 텍스트 검색의 서비스·SQL·인스턴스 = API / 6 결과 없음과 다음 행동 / 7 user id를 수집하지 않는 인스턴스 안내 / 8 Ctrl+K·Enter → `/search?q=`, 뒤로 | F-U15, T-ACPT-12 |
| T-E2E-search-30~33 | `required/search.yaml`의 15 §9.12-1~4 체크리스트(필수): 입력 해석 표시, tx id 한 건 즉시 이동, 텍스트 결과 = API, user·request id는 24시간 이내 | F-U15 |
| T-E2E-roles-1~3 | (WO-39) 조회자·운영자·관리자: 측면 메뉴 = 16 §7.10 표(하드코딩 기대표), 숨긴 화면 URL 거부, 상위 쓰기 403, 쓰기 버튼이 역할을 따름(`roles.spec`) | SEC-42, 16 §7.10 |
| T-E2E-dashboard-5 | (WO-39, ADR-0010 C-217 (2)) `required/dashboard.yaml` 5번째 항목(05 §2.3-3): 인스턴스 타일의 STALE(노랑)·WARN(주황 테두리)이 API 상태와 같음 | F-U03, 05 §2.3 |
| T-E2E-map-1~4 | (C-266, F-U11, 실스택 `map.spec.ts`) 1: 시드 두 앱 트레이스의 루트 앱 맵(트레이스 시각 ±30분)의 노드·간선 = 같은 질문의 `GET /apps/{appId}/map`, 트레이스의 다른 앱이 노드 / 2: 노드 클릭 패널 수치 = API, 범위를 잇는 대시보드 링크, Tab·Enter·Escape / 3: 환경 맵 = `GET /map?env=` / 4: 1366×768 가로 스크롤 없음·axe Critical 0 | F-U11 |
| T-E2E-compare-1~3 | (C-266, F-U12, 실스택 `compare.spec.ts`) 1: 생성기 범위 뒤 절반을 앞 절반과 비교(직접 지정 URL): 지표 두 값 = 각 기간 대시보드 API, 서비스 행 = 두 기간 서비스 API의 합집합, SQL 시간 변화 = 두 SQL API(상위 10, 환산), 신규 에러 그룹 수 = 두 에러 그룹 API / 2: "배포 전 1시간" = 주 앱의 기준 끝 이하 최근 시드 배포 이벤트 전 1시간 / 3: 1366×768 가로 스크롤 없음·axe Critical 0, 증거 스크린샷 | F-U12, 15 §9.16 |
| T-E2E-errors-issue-1~3 | (C-266, F-U07, 실스택 `error-issues.spec.ts`) 1: 운영자가 목록에서 시드 그룹을 버전·메모와 함께 해결 → 기본 목록(열림)에서 빠짐, `status=resolved` API·화면 필터에 있음, 상세 이슈 카드·이력에 메모가 텍스트로, 다시 열기(시드 원상 복구) / 2: 조회자는 상태만 보고 동작 없음, 조회자 `PUT` 403 / 3: 상태 필터·열·대화상자가 있는 1366×768 가로 스크롤 없음·axe Critical 0 | F-U07, SEC-49, SEC-61 |
| T-E2E-explore-1~5 | (C-265 (2), F-U02, 실스택 `explore.spec.ts`) 1: 시드 트랜잭션 창의 목록·건수·행 구성 막대 = 같은 질문의 검색 API / 2: 패싯 = 같은 범위의 XLog 요약 API, 인스턴스 체크 → `f.instance`·칩 / 3: 행 → 상세(`back` = 탐색, "트랜잭션 탐색으로 돌아가기", 이전 = 목록 순서) / 4: XLog 선택 요약의 "탐색에서 열기"가 같은 `sel`로 열림 / 5: 1366×768 가로 스크롤 없음·axe Critical 0 | F-U02, F-U16 |
| T-BLD-001 | major version 52 전수 | 03 3.1 |
| T-BLD-002 | jar 클래스는 `io.argos.`·`io.argos.agent.shaded.`만 | 03 3.1 |
| T-BLD-003 | `META-INF` LICENSE·NOTICE·THIRD-PARTY-NOTICES·argos-deps.txt·sbom 존재·형식 | O-L04, SEC-77 |
| T-BLD-004 | Unsafe 참조 허용 목록 밖 0 | F-A35 |
| T-BLD-005 | 셰이딩 후 프로퍼티 문자열(`io.netty.noUnsafe` 등) relocate 확인 | F-A35 |
| T-BLD-006 | jar 크기 ≤ 15MB, 임시 파일 0(기동 중 `/tmp` 감시) | Gate 0 P-3 |
| T-BLD-007 | SPDX 헤더 전수, 라이선스 허용 목록 | O-L03·L07 |
| T-BLD-008 | SBOM 컴포넌트 수 > 0, 스캔 Critical·High 0 또는 예외 파일 대조 | SEC-70·71 |
| T-BLD-009 | 2회 빌드 jar 해시 일치 | SEC-73 |
| T-BLD-010 | 릴리스 빌드에서 `argos.test.*`·`argos.testing.*` 무시 | DSN-18-15 |
| T-BLD-011 | 에이전트 네트워크 클래스 참조 허용 목록(gRPC 채널만) | N-17 |
| T-BLD-012 | `NOTICE` 차용 코드 출처 린트(헤더 ↔ NOTICE 대조) | O-L05 |
| T-BLD-017 | (WO-19, ADR-0010 C-240 (8)) 계측 모듈 README 린트: 필수 절·지원 범위·시험 클래스 이름이 실제로 있음(위반 픽스처 13, `ModuleReadmeLintTest`) | O-R03 |
| T-BLD-003a | (WO-44, ADR-0010 C-246) 서버 boot jar `verifyServerJar`: LICENSE(Apache-2.0)·NOTICE(Argos) 필수, `argos-deps.txt` = BOOT-INF/lib의 제3자 jar 전부(라이선스 포함)·THIRD-PARTY-NOTICES 완전, CycloneDX SBOM에 컴포넌트와 묶인 모듈 전부, About 목록(server.json = argos-deps, agent.json 비어 있지 않음, ui.json은 UI를 묶을 때만), `build-info.properties`(버전·커밋·프로토콜)(`ServerJarChecksTest`) | O-L04, SEC-70, C-153 |
| T-BLD-003b | (WO-44) 이미지 고지: LICENSE·NOTICE 항상, 라이브러리가 있는 이미지는 `argos-deps.txt`와 완전한 THIRD-PARTY-NOTICES(`checkDemoImageFiles`, `ServerJarChecksTest`) | O-L04 |
| T-BLD-003c | (WO-44) About 목록 형식: `argos-deps.txt`에서 만든 정렬·중복 없는 `[{name, version, license}]`와 역파싱(`ServerJarChecksTest`), UI 번들 목록(`check-licenses.mjs --about-json`·`--sbom`, 매니페스트 없으면 종료 1, `check-licenses.test.mjs`, Vitest라 결과는 traceabilityReport에 없음) | O-L04, C-153 |
| T-BLD-008a | (WO-44, ADR-0010 C-246 (1)(4)) `test/release/check-sbom.sh`: CycloneDX 형식·컴포넌트 수 > 0, 가짜 스캐너의 Critical·High는 실패, `cve-exceptions.md` 예외(형식·만료) 대조(`check-sbom.test.sh`, 네트워크·Docker 없음). 셸 스위트, traceabilityReport 밖, 수동 증거. 실제 Trivy 스캔은 `--scanner "bash test/release/trivy-scan.sh"` | SEC-70·71 |
| T-BLD-008b | (WO-47, ADR-0010 C-253 (2)) 예외 재검토일: `check-sbom.sh --review-dates fail`은 재검토일이 지난 `cve-exceptions.md` 행이 있으면 실패(그 행 이름), 오늘과 같은 날은 지나지 않음, 기본 warn 모드는 지난 행마다 WARN 1줄·종료 0, `--today`로 기준일 고정(`test/release/check-sbom.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거. 주간 재스캔(T-SEC-71c)이 fail 모드로 실행 | SEC-71 |
| T-BLD-009a | (WO-44, ADR-0010 C-246 (6)) 재현성 비교 도구 `compareReleaseOutputs`: 같으면 IDENTICAL과 파일별 SHA-256, 다르면 원인 분류(엔트리 시각·순서·내용·저장 방식, boot jar 안 jar, Vite 해시 이름, 이미지 tar 레이어 mtime·모드·소유자, SBOM 메타데이터, zip64)(`CompareArchivesTest`). 2회 빌드 실측은 T-BLD-009(`test/release/verify-reproducible.sh run --images`) | SEC-73, O-R08 |
| T-BLD-018 | (WO-44, ADR-0010 C-246 (5)) `deploy/verify-release.sh [--offline] [--key] [--fingerprint] [--repo] [<version>] <dir>`와 `scripts/release-sign.sh`: 시험 시점에 만든 버리는 키로 서명한 픽스처 릴리스가 통과, 바이트 변조·빠진 jar·다른 지문은 종료 1, cosign·gh는 스텁(네트워크 0)(`deploy/test/verify-release.test.sh`), 실제 빌드 산출물 서명 리허설(`release-signing-rehearsal.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거 | SEC-72, O-R06 |
| T-BLD-019 | (WO-44) `scripts/release-notes.sh`: CHANGELOG 절 추출·업그레이드 노트·검증 명령·자산 목록·알려진 한계(0.x 게이트 미실행 항목, C-246 (2)), `--check` 실패 경우(`release-notes.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거 | O-R10 |
| T-BLD-020 | (WO-44, ADR-0010 C-246 (2)(3)(4)) `release.yml` 구조: 태그 푸시만 트리거, 잡 순서(검사 → 두 러너 빌드·비교 → SBOM 스캔 → images → sign → 초안 pre-release), 자리표시자 키 거부, 이미지 집합과 태그(X.Y.Z·X.Y, latest 없음), 서명 비밀은 sign 잡(environment release)에만, 변이 사본은 실패(`release-workflow.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거. 일반 정책은 `check-workflows.sh`·actionlint | O-R11, SEC-72 |
| T-BLD-021 | (WO-44) `java -jar argos-server.jar --version`: 단독 `--version`만 버전 요청, 한 줄에 버전·커밋·프로토콜(빌드 시각은 있을 때만), 새 JVM에서 종료 0·서버 미기동(`ServerVersionFlagTest`) | O-R12 |
| T-BLD-022 | (WO-44, ADR-0010 C-171) 릴리스 이미지 3종(서버·데모 앱·데모 부하): 한 베이스를 다이제스트로 고정·라벨에 명시, 릴리스 플랫폼 linux/amd64 + linux/arm64(로컬 기본 amd64)(`ReleaseImagesTest`), Jib tar 아키텍처 검사(`check-image-arch.sh`·`check-image-arch.test.sh`, 셸 부분은 traceabilityReport 밖, 수동 증거) | C-171, O-R05 |
| T-BLD-023 | (WO-44) 릴리스 자산: X.Y.Z의 계약 이름 5개와 소스 태스크, `-Pargos.release.parts` 기본 all·부분 집합 고정 순서·모르는/중복 part 거부, `SHA256SUMS`(바이트 순 이름·공백 2개·LF, `sha256sum -c` 통과), 빠진 입력은 만들 태스크와 함께 실패·출력 불변(`ReleaseAssetsTest`) | SEC-72, O-R05 |
| T-BLD-024 | (WO-45, ADR-0010 C-249 (1)(2)) `.github/scripts/branch-protection.sh`: 가짜 `gh`로 `--dry-run` 출력·JSON 본문, 생성(POST)·갱신(PUT), ruleset 내용(필수 검사·승인 수·코드 오너 리뷰·선형 이력·bypass 없음), `--approvals 0`(코드 오너 리뷰도 꺼짐), `--include-e2e`·`--include-sbom-scan`, 잘못된 인자 종료 2, 필수 검사 = pull_request 워크플로의 실제 잡 이름(매트릭스 전개)이고 나머지 잡은 사유와 함께 제외(`.github/scripts/test/branch-protection.test.sh`, GitHub 호출 0). 셸 스위트, traceabilityReport 밖, 수동 증거. 실제 적용은 사람 확인 | O-Q01, O-Q02 |
| T-BLD-025 | (WO-45, ADR-0010 C-249 (5)) `.github/CODEOWNERS`·`.github/labeler.yml` 일관성: CODEOWNERS 문법·경로 존재·19 §6.8 핵심 경로와 공급망 경로의 명시 규칙(마지막 일치 규칙 우선), labeler는 changed-files 매처만(`max-files-changed` 없음), needs-matrix 글롭 = CODEOWNERS 'Core paths' 블록, 표본 경로의 라벨 기대값, 위반 픽스처 검출(`.github/scripts/test/repo-config.test.sh`). 셸 스위트, traceabilityReport 밖, 수동 증거 | O-Q03, O-G09 |
| T-BLD-026 | (WO-45, ADR-0010 C-249 (3)) 프로젝트 파일 린트: 19 §8 파일 세트 존재·비어 있지 않음, 이슈·Discussion 폼 키(보안은 PVR로), 제목 계약(CONTRIBUTING·SECURITY·GOVERNANCE·ROADMAP·RELEASING·CODE_OF_CONDUCT·compatibility·dev-setup 1~9절·docs/README 영어 요약), 필수 문구, 코드의 `<FILE>.md#<anchor>` 참조, 개인정보(예시 도메인 밖 이메일·전화번호) 0, 사업 요소 0, 상대 링크(`.github/scripts/test/project-files.test.sh`, 위반 픽스처). 셸 스위트, traceabilityReport 밖, 수동 증거 | O-G01~G06, O-S01, O-R11, SEC-90 |
| T-BLD-027 | (WO-47, ADR-0010 C-253 (2)(6)) 러너 격리: `check-workflows.sh` W1(`pull_request_target` 금지)·W2(비신뢰 트리거 워크플로에 self-hosted 없음)·W8(self-hosted 잡은 schedule·workflow_dispatch·main/release/** push·v* 태그 push만, 잡 수준 신뢰 ref 가드, checkout `persist-credentials: false`·`ref:`/`repository:` 없음, 비밀은 `environment: trusted`, 쓰기 권한 없음)(`check-workflows.test.sh`), `--simulate`로 포크 PR·기능 브랜치 push·기능 브랜치 수동 실행에서 self-hosted 잡 0(저장소·픽스처·변이 사본, `runner-isolation.test.sh`). self-hosted 라벨 목록 `.github/actionlint.yaml`은 W8이 다스리는 라벨만(C-253 (7)). 셸 스위트, traceabilityReport 밖, 수동 증거. 러너 그룹·포크 PR 승인 설정은 사람 확인 | O-S05, SEC-73 |
| T-BLD-028 | (WO-47, ADR-0010 C-253 (2)(4)) CodeQL 구조: `codeql.yml`이 java-kotlin·javascript-typescript, pull_request + push(main, release/**) + 주간 schedule, `security-events: write`는 analyze 잡에만, 설정 파일은 security-extended이고 paths-ignore는 실재하는 픽스처·시드·생성 디렉터리만(`supply-chain-workflows.test.sh`, 변이 사본). 셸 스위트, traceabilityReport 밖, 수동 증거. 결과 분류는 사람 확인 | O-S04, O-Q02 |
| T-BLD-015a~i | (WO-51, ADR-0010 C-252) 오버헤드 벤치 하네스(`:test:bench:check`): a 회귀 판정(WARN 경계 +1.5pp·+0.3ms 자체는 WARN, N-xx 한도 FAIL이 WARN·OK·비교 불가보다 우선, 다른 머신·exporter·인코딩·JSONL 시대 기준은 비교 불가, shop-boot3 JDBC 드라이버가 다르면 C-186 (2) 각주, `RegressionTest`) / b `--baseline auto` = 같은 구성의 최신 approved 보고서(`RegressionTest`) / c latest.md 포인터(헤드라인 수치 + 링크, C-252 (2))·추세(최신 구성만, WO-02 시대·다른 구성 제외, 빈 디렉터리는 점 없음)·보고서의 C-145 (4)·인코딩·C-186 (2) 기록(`TrendTest`·`ReportTest`) / d 잡음 보정 `bench.sh noise`: 알려진 입력의 CV·MDE·WARN 단계 수치, off 실행 2회 미만은 수치 없음, INVALID 입력은 참고만, 2% 상수 유지, 커밋된 WO-02 세트 main-9 off CV 4.39%(`NoiseCalibrationTest`, C-252 (1)) / e Gate 1 보고서(T-NFR-01~04·26~30 9행, 수치 없이 PASS 없음, INVALID 환경 전파, 여러 보고서 중 유효 FAIL 우선)와 grpc 세트는 전송 비용 절(판정 없음, N-01 미결정)(`Gate1ReportTest`·`BenchReportTest`) / f 에이전트 자가 진단 파일(형식 1 스냅샷의 CPU 창 증분·직접 메모리·premain, NOT_AVAILABLE·음수·없음은 0이 아니라 없음, 개발 빌드 에이전트 변형만, 다음 쓰기 대기, C-252 (4) 직접 메모리는 보고만)(`SelfDiagFileTest`·`StartupReportTest`) / g OpenTelemetry 참조: 127.0.0.1 OTLP 블랙홀(경로별 집계), `--otel-agent auto`는 받아 둔 SHA-256 확인 jar만(실행 시 다운로드 없음), `fetch-otel-agent.sh`와 같은 버전·SHA(`OtlpBlackHoleTest`) / h 부하기 소켓 오류는 FAIL이 아니라 INVALID(H-2, C-252 (3)), raw 재집계 > k6 로그 > unknown, 실패 표본 상한, off 실행 2회 미만 사유(`K6RawTest`·`LoadValidityTest`) / i `bench.yml` 구조: schedule·workflow_dispatch만, self-hosted `argos-bench-app` 읽기 전용, 쓰기는 GitHub-hosted publish 잡만, 입력은 env로만, SHA 고정, 기본 세트 main·startup·noop(C-252 (6))(`BenchWorkflowTest`). 유효 수치는 전용 장비(사람 확인) | DSN-18-07 |
| T-NFR-01~04, 26~30 | 7장 벤치 하네스 판정 | N-01~04, N-26~30 |
| T-NFR-30 (부착 시험) | (WO-19, ADR-0010 C-240 (7)) `PremainTimeAttachTest`: premain ≤ 500ms·배너 1줄·stdout 0(JDK 8·21), 공유 머신은 최대 3회 중 최솟값의 참고 판정, N-30 판정은 WO-51 전용 장비 | N-30 |
| T-NFR-06 | 8장 1시간 부하 | N-06 |
| T-NFR-06a | (WO-29) `serverLoadTest` 러너 자체: 옵션·프로필(smoke는 N-06 비율 1,000 TPS 5분, full은 N-06)·판정(full 외 프로필은 시간·자원 판정 INVALID, 불변식은 항상)·보고서·단계·Prometheus/jcmd/docker 파서·생성기 수학(tx_id 재추첨 충돌 0)(`VerdictsTest`·`LoadOptionsTest`·`GeneratorMathTest`·`ReportWriterTest`·`PhasesTest`·`ProbeParsersTest`·`PrometheusParsingTest`, `test/load/fake-agents` check) | N-06, D-13 |
| T-NFR-07·24 | 30일 데이터 조회 응답(Q1·Q3·Q5·Q7·Q8, ID 검색) | N-07, N-24 |
| T-NFR-12·17 | 에어갭 설치·egress 0 | N-12, N-17 |
| T-NFR-14 | XLog 프레임 ≤ 16ms, Lighthouse 초기 로드 ≤ 2초 | N-14 |
| T-NFR-16 | 데모 60초(스크립트) + 비참여자 5분 | N-16 |
| T-NFR-16a~e | (WO-41, ADR-0010 C-243) a: 데모 모드(`ARGOS_DEMO_MODE`)와 `argos.bootstrap.apps-file` 앱·토큰 등록(멱등, 잘못된 파일은 기동 거부)·평문 gRPC 기본값과 기동 WARN(`DemoModeDefaultsTest`·`BootstrapAppsFileTest`·`AppBootstrapPhaseTest`·`TokenRegisterTest`·`DemoBootstrapIT`) / b: 부하 생성기 `MIX=demo` 비율(`MixTest`) / c: UI 데모 배너(셸·로그인·설정, en·ko, 정상 설치에는 없음, `DemoBanner.test.tsx`) / d: Compose 데모 오버레이·env-init `--demo`·이미지 정적 시험, 운영 파일에 데모·평문·permissive 없음(`compose-files.test.sh`·`env-init-cases.sh`·`argos-compose-cases.sh`·`DemoImageTest`, `DemoBootstrapIT` 비데모 평문 거부) / e: 데모 앱(`DemoAppIT`)과 데모 종단 스모크 `demo-smoke.sh`(`:deploy:demoSmoke`, 첫 XLog 점 60초 판정은 조용한 머신 `-Pdemo.smoke.enforce=true`) | N-16, SEC-74·75 |
| T-NFR-18 | ClickHouse 설정 단언 + soak OOM 0 | N-18 |
| T-NFR-18a | (WO-29) ClickHouse 설정 규칙(서버 메모리 한도·마크/비압축 캐시·리더 한도를 컨테이너 한도에 대조, `deploy/clickhouse` 설정 위반 0)과 OOM 발견·미검사 시 태스크 실패(`ClickHouseSettingsRuleTest`·`VerdictsTest`) | N-18 |
| T-NFR-11a | (WO-43, ADR-0010 C-247 (2)) `argos-compose.sh upgrade --image … [--yes]`·`--rollback`: 사전 조건 미충족·다운그레이드·메이저 건너뛰기 종료 2(아무것도 안 바꿈), 백업 실패 종료 1(서버 그대로), 서버를 멈추거나 교체한 뒤 실패 종료 8, 성공 시 `backup.sh --label pre-upgrade-…`·`.env` 이미지 한 줄 교체(0600 유지)·`up -d --wait server`·어제(UTC) consistency check·`upgrade-state.json`(0600), rollback은 그 세트로 restore·이전 이미지(`argos-compose-cases.sh`), 재라벨 로컬 이미지 실스택 upgrade·rollback(`backup-roundtrip.sh` `[wo43-upgrade]`). 셸 스위트, traceabilityReport 밖, 수동 증거. 이전 마이너 실데이터는 사람 확인 | N-11, O-R02 |
| T-NFR-20a~c | (WO-43, ADR-0010 C-247 (1)(3)(7)) a: `backup.sh --clickhouse` → 변경 → `restore.sh --clickhouse`로 PG 상태·CH 건수가 백업 시점과 같고 백업 뒤 만든 앱·토큰은 거부, 기존 에이전트 재접속(`[wo43-roundtrip]`) / b: CH보다 오래된 PG만 복원: '시점 불일치' WARN, 종료 0, 서버 healthy·5xx 0, 백업 뒤 발급 토큰 거부, apps·instances 시퀀스를 CH 1h 롤업 최대 id 뒤로 옮겨 새 앱 id가 더 큼(`[wo43-pitr]`, `backup-cases.sh` 시퀀스 보정 논리) / c: CH 백업 대상이 CH 데이터와 같은 디스크면 종료 1·아무것도 안 씀(외부 디렉터리 `ARGOS_CH_BACKUP_DIR`만)(`[wo43-chsame]`, `backup-cases.sh`·`compose-files.test.sh`). `:deploy:backupRoundTrip`(`backup-roundtrip.sh`)·`deploy/compose/test/run-all.sh`, 셸 스위트, traceabilityReport 밖, 수동 증거. 비참여자 1시간 복구 리허설은 Gate 2 사람 확인 | N-20, SEC-84 |
| T-NFR-10c | (WO-46, ADR-0010 C-250 (1)(2)) PII 시드 grep: 기본 설정의 실제 에이전트(shop-boot3)로 `seed-traffic.sh --set pii` 시드를 보낸 뒤(nightly·릴리스 게이트 1만 요청, PR security-light `-Psecurity.pii.requests=2000`) 누출 센티널 목록 `Seeds.LEAK_SENTINELS`(`ARGOS_SEED`·`ARGOSSEED`와 예외 메시지 시드의 실제 모양 값 `010-9999-0001`·`990101-1234567`·Luhn 유효 `4111111111111111`)이 ClickHouse 문자열 열 전부·PG `pg_dump --data-only`·서버/에이전트 로그·알림 수신함(웹훅·SMTP)·OpenAPI의 모든 CSV 내보내기에서 0, 마스킹 양성 대조(같은 시드의 `error_groups.message_pattern`에 `<phone>`·`<card>`), 검사 비공허 대조(user-id plain 앱에서 `xlog.user_id` > 0, 삭제 API 뒤 0)(`PiiSeedGrepSecurityTest`·`SentinelScansSecurityTest`, 보고서 `server/build/reports/security/pii-seed-grep.md`) | N-10c, SEC-26, SEC-33 |
| T-BLD-029 | (WO-50, ADR-0010 C-256) 호환성 매트릭스 러너·표: `matrix.yaml` 카탈로그 검증(ID 형식·그룹·스위트·필수 시험·요구 조건, `MatrixCatalogTest`), 판정 규칙(실행 안 함·미검증 행·요구 미충족·필수 시험 미통과·skip은 △, 실행해 필수 시험이 모두 통과해야 ○, 실패는 ✗), Gradle 시험 필터 패턴, JUnit XML ↔ `build/matrix/<ID>.json`, 요구 조건(env·Gradle 속성·OS), `community-reports.yaml` 형식(◎), 생성 문서 골든 출력, nightly.yml이 그룹마다 matrixTest를 돌리고 보고서를 만든다(`MatrixReportTest`) | 01 §8 호환성 매트릭스 |
| T-BLD-030 | (WO-42, ADR-0010 C-255 (8)) 읽기 전용 운영 보고 `deploy/compose/ops-report.sh`: 셸 시험 `deploy/compose/test/ops-report.test.sh`(Ubuntu·Alpine 고정 컨테이너, `container/ops-report-cases.sh`: 정상일·정합 불일치일·실행 기록 없음·체크리스트 임계값·PostgreSQL·Prometheus·df 실패 종료 1과 FAILED 구획·사용법 종료 2, 출력에 secrets 값·앱·호스트 이름·토큰·주소 0, 쓰는 docker 호출 0, 이름·호스트 열을 고르지 않는 읽기 전용 SQL)와 `:deploy:composeSmoke`의 `ops_report_check`(실스택: 종료 0, 제목, `argos_backup`으로 실제 스키마 읽기, 서버 컨테이너 안 메트릭 토큰 스크레이프, 연결된 에이전트를 UP 또는 WARN으로 셈, 비밀·토큰·앱 이름·IPv4 0). 셸·스모크 증거라 traceabilityReport 밖(사람 확인 기록) | 01 §9.5 도그푸딩, Gate 1 |

### A.4 카탈로그 동기화 (WO-53)

2026-11-26 `checkTraceability`가 찾은 미등록 ID(시험 소스·결과에 쓰였으나 위 표에 없던 것)를 등록한다. 내용 열은 시험 이름의 요약(괄호 안은 대표 시험 클래스·spec), 계층은 그 시험이 도는 태스크, 요구 열은 그 시험들의 `req:` 태그 중 빈도순 상위 5개다(Playwright·Vitest는 파일 단위 annotations). `(분할)`은 접미 ID가 둘 이상이고, 기본 ID를 직접 단 시험이 없고, 같은 기본 ID의 다른 접미 행이 없는 경우에만 붙였다(PM 검토 대상). 매트릭스 제안 ID T-MX-114·T-MX-130~154는 A.1에 이미 등록되어 있다(§6.1 본문 표 이동은 PM 정정 몫).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-ACC-02a | (WO-53 동기화) a: collector clock +3 s: the collector's offset median from t1, prev_t1 and prev_t4 is about… (`ClockTransportTest`) | 통합 | D-02 |
| T-ACC-03a | (WO-53 동기화) a: raw edges + minute rollup per minute bucket = the raw rows (generator data, unaligned ran… (`QueryExecutorIT`·`QueryInfrastructureIT`·`SourceSelectorTest`) | 통합·단위 | D-03, DSN-14-04, DSN-14-06, DSN-14-13, SEC-76 |
| T-ACC-06a | (WO-53 동기화) a: hang() longer than buffer.max-age-seconds: the drop counter rises (self-diagnostics), and… (`DropVisibilityTransportTest`) | 통합 | D-06 |
| T-ACC-13a | (WO-53 동기화) a: a written seq is ACK_DUPLICATE with last_seq, nothing written again (`AgentServiceImplTest`) | 단위 | D-13, DSN-12-01 |
| T-ACC-15a~c | (WO-53 동기화) a: ts = now + 10 s is clamped to the receive time and counted record_clamp / b: ts = now - 8 days is rejected per record; 7 days exactly is kept / c: ts = now - 90 s is stored unchanged with late = 1; 60 s exactly is not late (`TimestampGuardTest`) | 단위 | D-15 |
| T-ACC-18a·b | (WO-53 동기화) a: a DOWN after the AgentBye grace (agent_bye) is a planned stop, not an outage; a lost sess… / b: state transition events become outages of the dashboard and the collection health (`OutagesTest`·`TimeseriesStatsIT`·`XlogIT`) | 단위·통합 | D-03, D-18, DSN-14-06, F-U02 |
| T-ACC-21a | (WO-53 동기화) a: escaped exception is 500 (jakarta) (`ServletHelperTest`) | 단위 | D-21, F-A28, SEC-36 |
| T-ACC-22a | (WO-53 동기화) a: D-22: the same SQL has the same normalized text and sql_id on every database and app of t… (`JdbcStepsTest`) | 통합 | D-22, D-24, F-A03, SEC-3A, SEC-35 |
| T-ACC-23a | (WO-53 동기화) a: cpu_time_us and alloc_bytes: absent and 0 stay distinct after a round trip (`OptionalPresenceTest`) | 단위 | D-23 |
| T-AG-001a~d | (분할) (WO-53 동기화) a: U-8: ArchUnit cannot see a lambda; the ASM reader finds invokedynamic / b: accepts static-only advice classes / c: accepts *Advice names / d: accepts advice without format, streams or try-with-resources (`AdviceRulesTest`·`AgentArchitectureTest`) | 변환 검증 | F-A15, F-A35, F-A36 |
| T-AG-002a~d | (분할) (WO-53 동기화) a: accepts advice without skipOn, repeatOn or inline = false / b: accepts advice with suppress = Throwable.class / c: accepts @Advice.FieldSetterHandle with an allow-list entry / d: accepts Advice.to(..) and Advice annotations with Assigner.Typing.DYNAMIC (`AdviceRulesTest`·`AgentArchitectureTest`) | 변환 검증 | F-A15, F-A35, F-A36 |
| T-AG-003a~g | (분할) (WO-53 동기화) a: C-24 accepts exit advice that starts with a null check of i… / b: accepts advice without synchronization / c: accepts non-blocking advice / d: accepts advice without reflection / e: accepts advice that creates no Throwable / f: A-7 accepts exit-only advice on constructors (also through… / g: A-7 rejects onThrowable on constructor exit advice (ByteBud… (`AdviceRulesTest`·`AgentArchitectureTest`·`AgentCodeRulesTest`) | 변환 검증 | F-A15, F-A35, F-A36, N-01 |
| T-AG-004a | (WO-53 동기화) a: A-9 accepts bootstrap types, boxed primitives, long[] and WeakReference values (`AgentCodeRulesTest`) | 변환 검증 | F-A36 |
| T-AG-005d | (WO-52, ADR-0010 C-257 (2)·C-259 (9)) d: JVM이 거부한 premain 재변환은 WARN 1줄(클래스 수·클래스 이름·예외, 분당 1회)로 남는다, 조용히 계측이 빠지지 않는다 (`RetransformFailureListenerTest`) | 단위 | F-A32, N-27 |
| T-AG-011a | (WO-53 동기화) a: C-48 ERROR dispatch after the end (jakarta) (`ServletHelperTest`) | 단위 | D-04, D-21, F-A28, F-A36 |
| T-AG-012a | (WO-53 동기화) a: 10 §7.2 order: method > path > extension > user agent; the first matching rule names the… (`HttpRulesTest`·`ServletHelperTest`) | 단위 | D-19, F-A23, F-A28 |
| T-AG-013a~c | (WO-53 동기화) a: candidates that are not a concrete path stay: Controller#method, servlet mapping patterns… / b: a lowered instrumentation.service-dictionary-max: normalized names share one entry, new o… / c: no query string in the service name of [{0}] (`ServiceNameResolverTest`) | 단위 | F-A29, SEC-34 |
| T-AG-014a | (WO-53 동기화) a: query string off, whitelist, full (jakarta) (`ServletCaptureTest`·`CaptureBoundsTest`·`HttpCaptureTest`) | 단위 | F-A01, SEC-34 |
| T-AG-015a | (WO-53 동기화) a: jakarta: a non-root context path prefixes pattern and handler-method names (`SpringWebMvcHelperTest`) | 단위 | D-26, F-A02, F-A36 |
| T-AG-016a·b | (WO-53 동기화) a: ended non-async request: ERROR dispatch unanchored (jakarta) / b: max-duration after another thread's end: no timed_out, no leaked flag, no leaked_total; e… (`AsyncEndTest`·`ServletHelperTest`·`ServletModuleTest`) | 단위 | D-04, D-21, F-A15, F-A28, F-A34 |
| T-AG-017a | (WO-53 동기화) a: WO-12 fields: dispatch_count, streaming, timed_out, whitelisted headers (<= 10, values 1… (`BatchAssemblerTest`·`ServletCaptureTest`·`HttpCaptureTest`) | 단위 | F-A01, SEC-30, SEC-31, SEC-32, SEC-37 |
| T-AG-020a~d | (WO-53 동기화) a: async servlet named by its mapping, whatever ends it (jakarta) / b: FORWARD keeps the fixed name of the forwarding handler (jakarta) / c: a pattern that appears during handle fixes the name at the exit (jakarta) / d: jakarta: the /error pattern of the ERROR dispatch never names the service; the F-A29 fall… (`AsyncEndTest`·`ServletHelperTest`·`SpringWebMvcHelperTest`) | 단위 | D-04, D-26, F-A02, F-A29, F-A34 |
| T-AG-030a | (WO-53 동기화) a: WO-13 SQL step encoding: elapsed_us = exec + fetch, fetch_us = fetch, rows from the fetch… (`BatchAssemblerTest`·`JdbcAdviceTest`) | 단위 | DSN-02-11, F-A03 |
| T-AG-031a | (WO-53 동기화) a: five data source layers and three connection layers: one DBC step named after the nested… (`JdbcAdviceTest`) | 단위 | D-24, F-A03 |
| T-AG-032a~e | (WO-53 동기화) a: WO-13 batch step: Tracer.stepBatch fills ProfileStep.batch_… / b: DBC errors, ROLLBACK and failing COMMIT steps, executeBatch… / c: h2 shop-boot3@21: one DBC step named by the pool through th… / d: shop-boot3@21 h2 default (hikari): one DBC step named Hikar… / e: a lazy proxy connection (routing over a transaction-aware p… (`BatchAssemblerTest`·`StepBufferTest`·`JdbcAdviceTest`) | 단위·통합·매트릭스 | D-22, D-24, DSN-10-12, F-A03, F-A10 |
| T-AG-033a~c | (WO-53 동기화) a: SqlState keeps bind values bounded: indexes 1..64, 256 characters per value, 4,096 togeth… / b: sqlParam renders through the capture modes of the tracer and never throws / c: a value is masked whole and cut after masking: a phone, RRN or card number at characters… (`JdbcStateTest`·`SqlIdsTest`·`JdbcAdviceTest`) | 단위 | D-22, F-A03, F-A04, SEC-3A, SEC-35 |
| T-AG-035a·b | (WO-53 동기화) a: h2 shop-boot3@21: DB_TARGET is vendor://host:port/db without the account / b: fail closed: an unterminated quoted Oracle or Tibero password, an unquoted '(' before the… (`JdbcStepsTest`·`JdbcUrlParserTest`) | 통합·매트릭스·단위 | D-22, D-24, F-A03, SEC-3A, SEC-35 |
| T-AG-036a | (WO-53 동기화) a: outside a transaction: no step, no state, one orphan count and one sql_outside_tx_total p… (`JdbcAdviceTest`) | 단위 | D-20, F-A03 |
| T-AG-055m | (WO-53 동기화) m: subscribed on a thread without a transaction (the WebFlux case): no step, no header (`ReactorNettyAdviceTest`·`HttpClientReactorNettyModuleTest`) | 단위 | F-A05, F-A06, F-A32, F-A33, SEC-38 |
| T-AG-057m | (WO-53 동기화) m: an application's own traceparent is sent unchanged and kept in the step detail (`Apache4AdviceTest`·`Apache5AdviceTest`·`HttpUrlConnectionAdviceTest`) | 단위 | F-A05, F-A06, F-A32, F-A33, SEC-38 |
| T-AG-059 | (WO-53 동기화) `ErrorStackE2eTest` 클래스 표시 이름(shop-boot3@21 실앱 묶음). 개별 검사는 T-AG-059a~d | 통합 | F-A08 |
| T-AG-062a~h | (WO-53 동기화) a: Tracer: registerPool and poolNameId give the DBC step a POO… / b: InstanceUpdate (10 §10.4): names in registration order and… / c: WO-13 Tomcat registry through the session API (10 §10.4, 11… / d: HikariPool constructor exit registers the pool by its name… / e: AbstractEndpoint.start() exit registers the started connect… / f: pool and Tomcat registries without JMX: getter values by na… / g: shop-boot3@21 h2 SAMPLE_POOL=hikari SAMPLE_SECOND_POOL=true… / h: weak references: a collected pool disappears from the snaps… (`PoolRegistryTest`·`TomcatRegistryTest`·`SessionClientTest`) | 단위·통합·매트릭스 | DSN-10-12, F-A03, F-A09, F-A10, F-A36 |
| T-AG-071a·b | (WO-53 동기화) a: 11 §6, §10: four batches split by RESOURCE_EXHAUSTED at once never put more than sender.m… / b: a server that stops reading: isReady false, messages wait in the bounded list, none is lo… (`SenderTest`·`SessionClientTest`·`SessionFlowControlIntegrationTest`) | 단위·통합 | DSN-02-11, DSN-10-10 |
| T-API-001a~c | (WO-53 동기화) a: POST /api/v1/admin/users documents username, roles, must_change_password and password; no… / b: Envelope.of (authentication, setup, users) writes the one meta: request_id, generated_at,… / c: every time-series and statistics endpoint answers its envelope on real data (`PermissionMatrixContractTest`·`QueryInfrastructureIT`·`ArgosQueryExtensionsTest`) | 계약·통합·단위 | DSN-12-11, DSN-14-04, DSN-14-10, SEC-49, SEC-60 |
| T-API-002a | (WO-53 동기화) a: request body schemas of the committed document keep only their explicit required properti… (`OpenApiContractTest`·`ArgosRecordSchemaConverterTest`·`ArgosRequestSchemaCustomizerTest`) | 계약·단위 | DSN-14-10, O-R03, SEC-49 |
| T-API-003a·b | (WO-53 동기화) a: raw edges + minute rollup per minute bucket = the raw rows (generator data, unaligned ran… / b: X-Argos-Debug-Source 1h on the instance family reads the whole aligned range from the hou… (`QueryExecutorIT`·`QueryInfrastructureIT`·`SourceSelectorTest`) | 통합·단위 | D-03, D-06, DSN-14-04, DSN-14-06, SEC-76 |
| T-API-004a~e | (WO-53 동기화) a: a defect answers 500 internal, a missing parameter never ru… / b: names[]: 1 to 50 names of at most 256 bytes, duplicates rem… / c: a query stopped by a ClickHouse limit is 504 query_timeout… / d: a query stopped by a ClickHouse limit is 504 query_timeout… / e: exclude_instance: absent or empty is no exclusion, duplicat… (`QueryExecutorIT`·`SourceSelectorTest`·`CursorCodecTest`) | 통합·단위 | D-03, DSN-14-03, DSN-14-06, DSN-14-15, SEC-56 |
| T-API-005c | (WO-53 동기화) c: auto: a transaction id (18 digits in 2026) is a transaction (restored lookup), 32 hex a t… (`GlobalSearchIT`) | 통합 | D-11, F-U14, N-24 |
| T-API-006b | (WO-53 동기화) b: total = 2 x limit with every other point sampled: the errors at the end of the range are… (`XlogIT`) | 통합 | DSN-14-04, F-U02 |
| T-API-008a·b | (WO-53 동기화) a: the webhook payload is schema_version 1 with the snapshot's fields and only the allowed t… / b: a test send has the same shape with kind test and no items (`ChannelMessageTest`) | 단위 | O-R03, SEC-39 |
| T-API-010b | (WO-53 동기화) b: the six CSV handlers outside the spec refuse an anonymous request: 401 unauthenticated wi… (`CsvExportSecurityTest`) | 보안 | SEC-49, SEC-63 |
| T-BLD-004a | (WO-53 동기화) a: JDK 21: connect (TLS), send, reconnect, shutdown with Unsafe off; every loaded Unsafe-ref… (`UnsafeProofTransportTest`) | 통합 | F-A35 |
| T-BLD-011a | (WO-53 동기화) a: run time: with http(s).proxyHost, socksProxyHost and java.net.useSystemProxies set in the… (`ConnectionTransportTest`) | 통합 | DSN-02-11, DSN-02-22, N-17, SEC-06 |
| T-BLD-013·014 | (WO-53 동기화) 013: a check that drops test, archTest, contractTest or verifyAgentJar of its project fails / 014: traceabilityReport writes the requirement table and its JSON twin from sources and results (`CheckCompositionTest`·`TestLayersFunctionalTest`·`TraceabilityScannerTest`) | 단위 | DSN-18-01, DSN-18-02, O-Q02, O-S05 |
| T-BLD-014a~j | (WO-53) 추적성 보고서·카탈로그 검사: a ID 문법(화면 이름 E2E ID·변형 표기) / b Playwright JSON 결과와 시험별 `req` annotations / c Vitest JUnit XML(파일·제목 대조) / d 셸 소스 ID·머리 주석 `# test-ids:`·`# req:`와 TAP 결과 / e 매트릭스 행(N-13)과 `build/matrix` 결과 / f 카탈로그 파서(18 표 첫 열·부록 A 요구 열·`(분할)`·§16.1·01 D/N·06 SEC 단계와 검증) / g `checkTraceability` R1~R4 실패 메시지·경고·결과 없는 체크아웃 통과(TestKit 포함) / h `gate1Report`(approved:true 전용 장비 보고서만 C-252 (5), N-07·N-24 C-180 두 조건, CI 행 N-15·23·25, 사람 항목) / i 셸 결과 TAP 변환(`shell-results.test.sh`) / j pr.yml `traceability` 잡 구조(`traceability-workflow.test.sh`) | 단위·셸 | DSN-18-01, DSN-18-07 |
| T-BLD-016 | (WO-53 동기화) 016: checkFlywayNames fails with every violation of the directory (`FlywayNamesTest`) | 단위 | N-22 |
| T-E2E-040~056 | (WO-53 동기화) 040: a deep link opened without a session returns… / 041: deep link 2: an absolute range opens with li… / 042: deep link 3: f. filters show as chips; remov… / 043: the viewer signs in on /login and lands on t… / 044: a wrong password and an unknown user get the… / 045: sign-out ends the session on the server (API… / 046: account changes the password with X-Argos-CS… / 047: every preset sets a relative range; live sta… / 048: previous, next, zoom in, zoom out and now: b… / 049: switching the application and the screen kee… / 050: the stale badge appears after 10 s without f… / 051: a dropped connection is reconnected with bac… / 052: while the server is silent (pause) the badge… / 053: switching to ko shows the appendix B labels… / 054: routes of each role / 055: visual: the sign-in page / 056: axe: the sign-in page has no critical violat… (`auth.spec.ts`·`deeplink.spec.ts`·`timerange.spec.ts`) | E2E | F-U14, F-U16, SEC-02, SEC-41, SEC-44 |
| T-E2E-040a | (WO-53 동기화) a: next accepts same-origin paths only (no open redirect) (`auth.spec.ts`) | E2E | F-U14, SEC-02, SEC-41, SEC-42, SEC-43 |
| T-E2E-048a | (WO-53 동기화) a: an absolute range typed in the picker is applied in the browser time zone and turns live… (`timerange.spec.ts`) | E2E | F-U14, F-U16 |
| T-E2E-053a | (WO-53 동기화) a: a ko browser gets the ko sign-in page (browser language picks the default, O-A05) (`i18n.spec.ts`) | E2E | F-U13 |
| T-E2E-055a~d | (WO-53 동기화) a: visual: the shell with the application map screen(C-266 이후 맵은 실화면, 그림 영역은 가림, 기준 이미지 `shell-map.png`) / b: visual: the empty state (unknown application) / c: visual: the error state (400 answer of the server) / d: visual: the loading state with the slow-query hint (`screenshots.spec.ts`) | E2E | F-U16 |
| T-E2E-056a~d | (WO-53 동기화) a: axe: the setup page has no critical violation / b: axe: the account page has no critical violation / c: axe: the shell (en, ko, menus open) has no critical violation / d: axe: the overview (application selector without a value, empty search) has no critical or… (`a11y.spec.ts`) | E2E | F-U16 |
| T-E2E-070~073 | (WO-53 동기화) 070: drag -> sel -> summary equals the API -> list by elapsed descending, top 1,000 -> Enter -… / 071: a summary row filters the scatter and the list (f= chip), the selection stays / 072: keyboard selection: focus the plot, Home, Enter -> sel; summary and list equal the API, a… / 073: collected strings render as text: the XSS seed service name in the legend, chip, tooltip,… (`xlog.spec.ts`) | E2E | F-U02 |
| T-E2E-075 | (WO-53 동기화) 075: 1366x768: the XLog screen with a selection, summary and list scrolls only vertically (`xlog.spec.ts`) | E2E | F-U02 |
| T-E2E-075b | (WO-53 동기화) b: 1366x768: the transaction list box shows every default column without a sideways scroll i… (`xlog.spec.ts`) | E2E | F-U02 |
| T-E2E-076a~d | (WO-53 동기화) a: visual: the XLog screen while its points load / b: visual: the XLog screen of a window without points / c: visual: the XLog screen for a range over the points API limit (48 h): shorter ranges offe… / d: visual: the XLog screen with a selection, its summary and list (`xlog.spec.ts`) | E2E | F-U02 |
| T-E2E-077~089 | (WO-53 동기화) 077: accessibility: no critical axe-core violatio… / 078: a drag while live freezes the 5-minute windo… / 079: a range over 24 hours (48 h link): nothing a… / 080: visual: the dashboard while its data loads / 081: visual: the dashboard of a range without tra… / 082: visual: the dashboard for a range over the A… / 083: visual: the ready dashboard of the seeded ra… / 084: the dashboard of the seeded range: tiles wit… / 085: deep link 4 on the dashboard: markers = GET… / 086: deep link 5 on the dashboard: the same absol… / 087: 1366x768: the ready dashboard scrolls only v… / 088: accessibility: no critical axe-core violatio… / 089: collected strings on the dashboard are text:… (`xlog.spec.ts`·`dashboard.spec.ts`) | E2E | F-U01, F-U02 |
| T-E2E-common-5 | (WO-53 동기화) 05 §2.0-3 공통 항목 5: URL 상태 쓰기가 렌더 전에 일어남. Vitest `useUrlState.test.tsx`(T-UI-002)가 같은 항목을 인용 | 컴포넌트 | F-U14, SEC-64 |
| T-E2E-instance-22a~c | (분할) (WO-53 동기화) a: a viewer sees why the environment dump, the effective configuration, the self diagnosis r… / b: an operator sees the effective configuration of the server merged with the self diagnosis… / c: an administrator sees the environment dump as the agent masked it (****(len=N)), never th… (`instance.spec.ts`) | E2E | F-U08 |
| T-E2E-trace-6~18 | (WO-53 동기화) 6: the trace opens from the transaction detail… / 7: keyboard: arrows move, collapse and expand t… / 8: 1366x768 without a horizontal scroll; axe fi… / 9: searched range: basis and ts hint shown; 7 d… / 10: trace strings of the XSS seed that carry a p… / 11: a "not collected yet" node offers Query agai… / 12: a three-hop trace from the agent with extern… / 13: a LOST profile in a trace shows the D-07 los… / 14: visual: the trace view (normal) / 15: visual: the trace view while loading / 16: visual: a trace not in the searched range (e… / 17: visual: the error state of the trace view / 18: the empty (not in the searched range) and er… (`trace.spec.ts`) | E2E | D-05, F-A05, F-A06, F-U02, F-U03 |
| T-E2E-transaction-11~31 | (WO-53 동기화) 11: Enter on a manifest transaction in the XLog… / 12: tabs switch by keyboard and click and write… / 13: SQL statistics, error group, host statistics… / 14: previous and next follow the order of the li… / 15: an unknown transaction id with a ts hint sho… / 16: a BATCH transaction shows its kind and a tim… / 17: the XSS seed transaction: every detail field… / 18: every tab fits 1366x768 without a horizontal… / 19: the timeline and the call tree work by keybo… / 20: visual: the loading state of the detail / 21: visual: the error state of the detail (400 a… / 22: visual: the detail of the captured transacti… / 23: a profile the server reports as lost shows t… / 24: an outgoing call of each failure class / 25: full-mode parameters masked for a viewer wit… / 26: application frames in bold (owner: WO-26 app… / 27: visual: the not-found state of the detail (e… / 28: the error state of the detail (400 answer of… / 29: the largest captured profile of the seed (su… / 30: a BATCH transaction of the seed folds its ch… / 31: a tampered detail link (tab=<script>, compar… (`transaction.spec.ts`) | E2E | D-07, D-11, D-20, DSN-15-11, DSN-15-12 |
| T-E2E-xlog-1~4 | (WO-53 동기화) 1: dragging over the whole plot selects every point: summary and list match / 2: dragging over a time band: summary, top 1,000 list and service filter / 3: a narrow band under 1,000 points lists every selected point / 4: the hover tooltip stays inside the plot next to the bottom and right edges (`xlog-poc.spec.ts`) | E2E | F-U02 |
| T-CH-020a~o | (WO-52, ADR-0010 C-259 (9)) 카오스 러너 단위 시험(Docker 없음): a 옵션(프로필·부하 속도·시나리오 ID·netem 이미지 고정, 결함 길이) / b 부하기 진행 줄·요약 JSON 파서 / c 복구 판정(제거 뒤 60초 안 두 신호) / d 파서 / e T-CH-001 큐 드롭 기준·에이전트 카운터 합·증분 / f T-CH-002 in-flight 상한 / g INVALID 규칙(전용 장비 full만 판정)·시나리오 판정 / h results.json·보고서·수집 상태·에이전트 로그 / i toxiproxy 요청 본문·이미지 다이제스트·netem 변형 / j T-CH-004 실패 주입 파일 단계(UNAVAILABLE·INTERNAL·RESOURCE_EXHAUSTED·QUOTA) / k T-CH-005 stderr 폴백 줄 판정(에이전트 줄만, 첫 줄부터 1분 창) / l T-CH-006·007 hosts 파일(기본 항목, 이름 추가·제거, JVM 옵션) / m T-CH-008 XLog API 인스턴스(사전 이름 없는 점은 unknown) / n T-CH-007 WARN 분류(TLS 연결 실패, skip-verify WARN 문구) / o toxiproxy enable/disable 본문, 시나리오 순서와 범위 밖 ID (`ChaosOptionsTest`·`ParsersTest`·`VerdictRulesTest`·`ScenarioPartsTest`) | 단위 | N-05 |
| T-CH-008a | (쌍 21 마무리, ADR-0010 C-259 (1)) 서버 기동 단계 `id-sequence-guard`(LISTENERS 맨 앞: 마이그레이션·WAL 재적재 뒤, 앱 부트스트랩·gRPC 리스너 전): ClickHouse 1h 롤업(`app_stat_1h`·`metric_1h`·`sql_stat_1h`·`ext_stat_1h`·`instance_stat_1h`)의 최대 app·instance id를 reader 계정으로 읽고 `apps_id_seq`·`instances_id_seq`의 다음 값이 그 이하면 owner 계정으로 setval(시퀀스마다 INFO 1줄). 빈 PostgreSQL + 예전 ClickHouse 행 → 새 id는 CH 최대보다 큼, 재실행·이미 앞선 시퀀스·빈 ClickHouse는 이동 없음, ClickHouse 읽기 실패는 WARN 후 기동 계속, 실제 서버 기동의 단계 순서(`IdSequenceGuardIT`, 실제 PostgreSQL·ClickHouse) / 단계 위치·응답 파싱(`IdSequenceGuardPhaseTest`) | 통합·단위 | N-05 |
| T-CH-004a | (WO-52, WO-53 동기화) 수집기 실패 주입 훅 `argos.testing.ingest-fault-file`(18 §19 12행): UNAVAILABLE·INTERNAL·RESOURCE_EXHAUSTED(retry-after) 거부, 릴리스 빌드는 무시 (`IngestFaultHookIT`) | 통합 | N-05, D-06 |
| T-CH-004b | (WO-52, WO-53 동기화) 실패 주입 파일 단위: 모드·비율·빈 값·오류, 초당 1회 읽기, 오류 모드와 `argos-retry-after-ms`, QUOTA 레코드 제거 계수, 개발 빌드 전용 키 (`IngestFaultInjectorTest`) | 단위 | N-05 |
| T-NFR-05 | (WO-52, ADR-0010 C-259 (9)) 카오스 보고서의 N-05 판정 행: T-CH-001~003의 p99(소음 범위 안)·에이전트 ERROR 0·드롭 계수 행을 모은 "수집 서버 장애 시 앱 영향 0"(`ChaosReportTest`). 18 §16.1은 N-05를 T-CH-001~003으로 잰다 | 단위 | N-05 |
| T-NFR-02a | (WO-53 동기화) a: a full queue of long messages stops at 1 MiB, not at 4,096 x 8,192 chars (`LogPipelineBytesTest`) | 단위 | N-02 |
| T-NFR-18b | (WO-52, ADR-0010 C-259 (9)) soak 불변식은 모든 실행에서 PASS/FAIL: OOM 발견(서버·앱·에이전트·ClickHouse·컨테이너·커널 로그), 야간 정합 불일치, ClickHouse 메모리 설정 위반은 INVALID 실행에서도 FAIL, 확인 못 함도 FAIL (`SoakVerdictsTest`·`OomEvidenceTest`) | 단위 | N-02, N-18 |
| T-NFR-26a | (WO-53 동기화) a: Linux (container mode): argos- threads <= 6, direct_memory_bytes <= 8 MiB with 1 MiB batc… (`ResourceBudgetTransportTest`) | 통합 | DSN-10-11, N-26 |
| T-NFR-30a | (WO-53 동기화) a: argos-command starts with the first message, not when the dispatcher is built; results co… (`CommandDispatcherTest`·`PremainBudgetAttachTest`·`PremainClassBudgetTest`) | 단위·통합 | F-A12, N-30, SEC-24 |
| T-SEC-01a | (WO-53 동기화) a: the ID matcher of the security suite catalogue finds whole IDs only (`SecuritySuiteCatalogSecurityTest`) | 보안 | SEC-93 |
| T-SEC-02a | (WO-53 동기화) a: no token in the server log, meters, replies or agent_tokens; the log names the prefix only (`CollectorServerIT`·`CollectorAuthTest`) | 통합·단위 | DSN-12-15, SEC-01, SEC-02, SEC-05 |
| T-SEC-3Aa | (WO-53 동기화, ADR-0010 C-182) a: h2 shop-boot3@21: masked default, no ARGOS_SEED after the SQL seed endpoints in what the… (`JdbcStepsTest`) | 통합·매트릭스 | D-22, D-24, F-A03, SEC-3A, SEC-35 |
| T-SEC-05a | (WO-53 동기화) a: 11 §5 check 6: sessions per token and new sessions per token and minute are RATE_LIMITED,… (`HelloServiceTest`) | 단위 | F-S01, SEC-01, SEC-05 |
| T-SEC-06a~f | (WO-53 동기화) a: withValues (remote push, reload): a token in an integer key… / b: request logging at TRACE with details: Bearer tokens of 808… / c: the token travels only as authorization: Bearer metadata, a… / d: Bearer values of any format and argos_ runs of any length a… / e: many PEM begin lines, with or without end lines, are masked… / f: the text of a logged throwable (message and causes) is mask… (`AgentConfigTest`·`ConfigHashTest`·`ConfigLoaderTest`) | 단위·통합 | DSN-02-11, F-A35, SEC-06, SEC-55 |
| T-SEC-07a·b | (WO-53 동기화) a: plaintext allowed: batches flow, one WARN per connect, AgentHello.plaintext true / b: a JDK client limited to CBC suites fails the handshake; a default JDK client connects (`TlsTransportTest`·`CollectorTlsSecurityTest`) | 통합·보안 | SEC-07, SEC-08 |
| T-SEC-08a~c | (WO-53 동기화) a: skip-verify and plaintext connect again and again without failing / b: server.tls.ca-file: a file without a certificate or a missing one fails / c: a CA the agent does not trust fails the same way: chain verification stays on (`SessionClientTest`·`TransportPartsTest`·`TlsTransportTest`) | 단위·통합 | DSN-02-11, SEC-07, SEC-08 |
| T-SEC-15a | (WO-53 동기화) a: SEC-15 16 §4.6: a client pinging every 10 s without calls gets GOAWAY ENHANCE_YOUR_CALM t… (`CollectorListenerHardeningIT`) | 통합 | SEC-15 |
| T-SEC-26a·b | (WO-53 동기화) a: LOG-01 accepts constants, numbers, enums, files, class names and throwables, and leaves D… / b: shop-boot2 on JDK 8 privacy defaults: seed requests (PII, tokens, XSS, CSV) leave no ARGO… (`AgentCodeRulesTest`·`SeedLogTest`) | 변환 검증·매트릭스·통합 | SEC-26, SEC-32 |
| T-SEC-31a | (WO-53 동기화) a: remote IP masked, full, off (jakarta) (`ServletCaptureTest`·`HttpCaptureTest`) | 단위 | F-A01, SEC-31 |
| T-SEC-32a | (WO-53 동기화) a: user id off, plain, hashed (jakarta) (`ServletCaptureTest`·`CaptureBoundsTest`·`HttpCaptureTest`) | 단위 | F-A01, SEC-32 |
| T-SEC-34a | (WO-53 동기화) a: query string off, whitelist, full (jakarta) (`ServletCaptureTest`·`CaptureBoundsTest`·`HttpCaptureTest`) | 단위 | F-A01, SEC-34 |
| T-SEC-35a~f | (WO-53 동기화) a: SQL Server [...] keeps any character as identifier (quotes… / b: SQL Server money constants ($1234.56, $98000, $.5) are numb… / c: comments: MySQL '--' only before ASCII whitespace or contro… / d: the cache is keyed by length, dialect and two hashes, not b… / e: SQL Server and CUBRID: a "..." whose content is not identif… / f: PostgreSQL: a quote after an odd run of backslashes in a pl… (`SqlNormalizerTest`·`SqlIdsTest`) | 단위 | D-22, SEC-35 |
| T-SEC-37a | (WO-53 동기화) a: X-Forwarded-For and trusted proxies (jakarta) (`ServletCaptureTest`·`CaptureBoundsTest`·`ForwardedForTest`) | 단위 | F-A01, SEC-37 |
| T-SEC-38m | (WO-53 동기화) m: argos tracestate entry only for a host of propagation.argos-state.hosts (`Apache4AdviceTest`·`Apache5AdviceTest`·`HttpUrlConnectionAdviceTest`) | 단위 | F-A05, F-A06, F-A32, F-A33, SEC-38 |
| T-SEC-40a | (WO-53 동기화) a: argos.security.cookie.secure=false drops Secure, nothing else (`SessionCookiesTest`·`JwtKeyTest`) | 단위 | SEC-40 |
| T-SEC-41a·b | (WO-53 동기화) a: two tabs with an expired access cookie share one refresh (no reuse revocation) / b: a failed refresh sends the user to /login with the current URL as next (`auth.spec.ts`·`AccessTokenServiceTest`·`transport.test.ts`) | E2E·단위·컴포넌트 | F-U14, SEC-02, SEC-40, SEC-41, SEC-43 |
| T-SEC-42a~c | (WO-53 동기화) a: User-Agent is cut at 256 characters (C-117), without control characters; an odd client ad… / b: kiosk approval: viewers only, valid CIDRs required, stored normalised / c: session rows are deleted 7 days after they ended (C-117); live rows stay (`SessionIssuerTest`·`RoleAuthorizationInterceptorTest`·`AdminUsersIT`) | 단위·통합·보안 | F-S05, SEC-41, SEC-42, SEC-49 |
| T-SEC-43a | (WO-53 동기화) a: "/api/v1/auth/login": Origin check only, no token needed (`CsrfFilterTest`) | 단위 | SEC-43 |
| T-SEC-44a·b | (WO-53 동기화) a: the reauth frame (ADR-0010 C-167 (2)) -> /login?next with the current URL; no new connect… / b: XLog live: close 4401 -> /login?next with the XLog URL; no new connection and no points r… (`realtime.spec.ts`·`xlog.spec.ts`) | E2E | F-U02, F-U16, SEC-44 |
| T-SEC-46a | (WO-53 동기화) a: a report endpoint takes POST only, rejects what is not a report, and 60 reports a minute… (`CspSecurityTest`·`CspReportControllerTest`·`IndexHtmlControllerTest`) | 보안·단위 | SEC-46 |
| T-SEC-47a | (WO-53 동기화) a: ARGOS_ADMIN_USERNAME, ARGOS_ADMIN_PASSWORD_FILE, ARGOS_JWT_KEY and ARGOS_JWT_KEY_FILE bin… (`AuthEnvironmentNamesTest`·`SetupTokenFileTest`·`SetupTokenLogLineTest`) | 단위 | SEC-47 |
| T-SEC-48a~e | (WO-53 동기화) a: ten failures lock an unknown name for 15, then 30, then 60… / b: negative fixtures: a generated or careless toString() viola… / c: nine failures, a server restart, the tenth: 423 for a known… / d: a locked name is refused without a write, known or not: xmi… / e: the tenth failure writes exactly one ACCOUNT_LOCKED audit r… (`UnknownNameLockoutSecurityTest`·`PasswordPolicySlowIT`·`PasswordPolicyTest`) | 보안·통합·단위·변환 검증 | SEC-48 |
| T-SEC-49a~c | (WO-53 동기화) a: a framework handler without a role (springdoc's default OpenAPI path) serves no document… / b: administrators only: anonymous 401, viewer and operator 403 on every operation / c: the real server wires each filter at its FilterOrder position and RoleMatrix knows every… (`ErrorBodyIT`·`RoleAuthorizationInterceptorTest`·`AdminUsersIT`) | 통합·단위·보안 | DSN-12-11, F-S05, SEC-49, SEC-56, SEC-63 |
| T-SEC-51a~e | (WO-53 동기화) a: "https:///nohost" is refused: "invalid_url" / b: http is refused by default, accepted only with allow-http a… / c: argos.alert.webhook.allow-cidrs lets a closed network's ran… / d: a 302 is not followed: one request, failure redirect, the L… / e: a test send to a destination that redirects is not followed… (`DestinationValidatorTest`·`AlertChannelSecurityTest`·`PinnedHttpClientTest`) | 단위·보안 | SEC-51, SEC-52, SEC-53, SEC-54 |
| T-SEC-52b | (WO-53 동기화) b: an allowed destination is saved; the target is masked, the signing key is shown once; a t… (`AlertChannelSecurityTest`) | 보안 | SEC-51, SEC-52, SEC-53, SEC-54 |
| T-SEC-53a~c | (WO-53 동기화) a: X-Argos-Signature is t=<unix>,v1=<hex HMAC-SHA256(key, t.body)> (known vector) / b: after a rotation both keys sign for the grace (two v1 values); the new key is shown once / c: the receiver example accepts within 5 minutes and refuses an older or newer t, a changed… (`WebhookSignatureTest`·`AlertChannelSecurityTest`) | 단위·보안 | SEC-51, SEC-52, SEC-53, SEC-54 |
| T-SEC-54a~c | (WO-53 동기화) a: a server without STARTTLS is refused by default: no AUTH, no message, failure starttls_un… / b: argos.alert.smtp.insecure=true warns at every start / c: the e-mail channel sends over STARTTLS with AUTH; a recipient outside allowed-recipient-d… (`SmtpClientTest`·`ChannelSendersTest`·`AlertChannelSecurityTest`) | 단위·보안 | SEC-51, SEC-52, SEC-53, SEC-54 |
| T-SEC-56a~c | (WO-53 동기화) a: 400 invalid_request (malformed JSON, bad parameter), 401, 404, 405 and 409 share the Erro… / b: a 30-day trace is a heavy request; the default window and the detail are not / c: a CSV export takes a heavy-bucket token (the 11th of a minute is 429 with Retry-After); t… (`ErrorBodyIT`·`ApiExceptionHandlerTest`·`ErrorBodyTest`) | 통합·단위·보안 | SEC-49, SEC-56, SEC-63 |
| T-SEC-60a | (WO-53 동기화) a: the envelope of a mixed plan; collected strings cleaned, not escaped; no-store (`QueryInfrastructureIT`·`UntrustedStringsTest`) | 통합·단위 | DSN-14-04, DSN-14-13, SEC-60 |
| T-SEC-63a·b | (WO-53 동기화) a: UTF-8 with BOM, CRLF line ends, line breaks inside a value become \n / b: control characters of collected text (U+0001, ESC in a plain user id and a service name)… (`CsvWriterTest`·`CsvExportSecurityTest`) | 단위·보안 | DSN-14-12, DSN-14-13, SEC-60, SEC-63 |
| T-SEC-64a | (WO-53 동기화) a: a query over 8 KB reached inside the app is ignored as a whole: defaults and the notice (`deeplink.spec.ts`) | E2E | F-U14, F-U16, SEC-64 |
| T-SEC-80a | (WO-53 동기화) a: a failed audit insert is counted in argos_audit_write_failures_total and never thrown (`AuditIT`·`DefaultAuditServiceTest`) | 통합·단위 | SEC-80, SEC-82 |
| T-SOAK-001 | (WO-53 동기화, 18 §3·§11.2·§16.1의 ID) 72시간 soak: 에이전트 힙 기울기 ≤ 0·최대 64MB, NMT 증가 ≤ 16MB, FD·스레드 평탄, OOM 0, 야간 정합 불일치 0, 알림 오탐 0(WO-52 `soakTest`, 전용 장비 1회 판정) | soak | N-02, N-18, N-19 |
| T-SOAK-001a | (WO-52, ADR-0010 C-259 (4)(5)(9)) soak 러너 단위 시험(Docker 없음): 옵션·구간 축척, 파서(알림 이벤트는 FIRING 행만, 부하의 의도된 5% error_rate는 예상 발화), 회귀 기울기·평탄·N-19 공식, INVALID 규칙(72시간·500 TPS·전용 장비만 판정), 판정: 에이전트 힙은 `io.argos.` 히스토그램 + 에이전트 버퍼 추정(`argos_agent_heap_bytes_estimated`, 앱 live heap은 참고), WAL은 미적재 백로그(쓰기 위치 − 적재 확인 위치) < 100 MB와 크기 ≤ segment-bytes + 100 MB 보조 조건, 보고서·results.json (`SoakVerdictsTest`·`WalBacklogTest`·`SoakReportTest`·`ParsersTest`·`SeriesMathTest`·`SoakOptionsTest`) | 단위 | N-02, N-18, N-19, D-13 |
| T-ST-053a·b | (WO-53 동기화) a: every statement runs as argos_reader with the SETTINGS limits in the SQL, the request id… / b: every family runs as argos_reader on real data (`QueryExecutorIT`·`ReaderQueryTest`·`ReaderProfileProbeIT`) | 통합·단위 | D-03, DSN-14-04, DSN-14-06, SEC-49, SEC-76 |
| T-SV-001a·b | (WO-53 동기화) a: readiness: no listener and not ready while the migrations are held, UP afterwards / b: readiness is UP while ClickHouse answers, DOWN (503, no details) while it is paused, UP a… (`RuntimeManagementIT`·`ClickHouseReadinessIT`) | 통합 | DSN-12-15, F-S20, SEC-55 |
| T-SV-010a~v | (WO-53 동기화) a: 1,000 batches acked, the ingest process kill… / b: after a clean restart nothing is loaded twic… / c: the server runs WAL recovery in WAL_RECOVERY… / d: graceful stop in the 12 §3.9 order (SessionC… / e: above argos.wal.max-bytes data records fail… / f: appends before the start fail without an ack… / g: the WAL identity survives a restart; an empt… / h: the tail reader returns durable records in W… / i: GC deletes only a prefix of closed segments… / j: a record has the 12 §3.4 layout with ts_corr… / k: a torn tail is cut at the first invalid reco… / l: concurrent appends share group fsyncs and ea… / m: segments rotate at argos.wal.segment-bytes;… / n: the ack is sent only after the WAL append re… / o: 11 §10 a data append whose fsync outlasts th… / p: 11 §10 an fsync slower than the append wait… / q: 11 §10 a slow record that is then not writte… / r: an fsync stuck past 1 s answers UNAVAILABLE… / s: 11 §10 while a group fsync is stuck past the… / t: 11 §10 a batch the WAL refuses as busy (fsyn… / u: a batch of the largest argos.collector.max-m… / v: argos.collector.max-message-bytes is at most… (`DurabilityIT`·`IngestWiringIT`·`ShutdownE2eIT`) | 통합·단위 | D-13, DSN-12-01, DSN-12-02, DSN-12-15, SEC-11 |
| T-SV-011a~d | (WO-53 동기화) a: intent fsynced before the insert, the same token on every retry, then commit / b: blocks are contiguous in WAL order; markers advance coverage without inserts / c: a full queue makes enqueue return false at once (the rows stay in the WAL) / d: recovery re-sends an intent's block with the recorded token and commits it (`ClickHouseBatchWriterTest`) | 단위 | D-13 |
| T-SV-013a | (WO-53 동기화) a: a slow record that is then not written gives its tokens back when it settles; a slow reco… (`AgentServiceImplTest`·`QuotaTrimmerTest`·`InstanceQuotasTest`) | 단위 | D-06, D-13, DSN-12-01, DSN-12-04, SEC-12 |
| T-SV-014a~c | (WO-53 동기화) a: beyond 10 new entries per instance-hour (scaled cap) rows get <overflow> / b: the per-app total cap (scaled) maps new entries of every instance to <overflow> / c: entries already stored do not use up the cap when an agent sends them again (`DictionaryResolverTest`) | 단위 | DSN-12-05, SEC-13 |
| T-SV-015a | (WO-53 동기화) a: +10 s clamped and counted, -8 d rejected per record, -90 s late = 1 and not a point (`RecordDecoderTest`) | 단위 | D-13 |
| T-SV-016a~d | (WO-53 동기화) a: fixed vector: xxh3_64(class 8B BE, pattern UTF-8, frame 8B BE) / b: the server masks again before the pattern (SEC-36 double safety) / c: messages differing only in numbers, quoted values or ids share a group / d: no error -> 0; the pattern is cut at 256 characters (`ErrorGroupFingerprinterTest`) | 단위 | F-S19, SEC-36 |
| T-SV-020a~c | (WO-53 동기화) a: receive -> argos_reader query: every one of 20 batches visible within 5 s / b: (server part) 200 transactions over gRPC: receive -> visible to argos_reader, p99 <= 5 s… / c: (server part, 03 §3.2 load) 1,000 TPS for 5 minutes from 10 instances (profiles 0.12, sta… (`IngestLatencyIT`·`TransactionsE2eIT`·`IngestLagLoadIT`) | 통합 | D-13, N-15 |
| T-SV-030a | (WO-53 동기화) a: a burst becomes one notification of at most 20 items plus 'and N more', with every event… (`GrouperTest`) | 단위 | F-S17, N-23 |
| T-SV-034a~c | (WO-53 동기화) a: a failing delivery is retried 3 times after the configured waits, then its rows are faile… / b: the third consecutive failed delivery makes the channel failing and publishes ChannelHeal… / c: a self alert goes to every enabled channel except the failing one, one row per alert even… (`NotifierTest`) | 단위 | F-S27 |
| T-SV-035a~e | (분할) (WO-53 동기화) a: the pinned HTTPS client verifies the chain and the original… / b: a certificate that does not name the destination's host fai… / c: a certificate of an untrusted CA fails (tls_failed) / d: SMTP upgrades with STARTTLS, verifies the certificate and i… / e: SMTP with an unverifiable certificate or host name fails be… (`ChannelTlsSecurityTest`) | 보안 | SEC-51, SEC-54 |
| T-SV-048a | (WO-53 동기화) a: a disabled user can be enabled again; a password reset needs a valid password (`AdminUsersIT`) | 통합 | F-S05, SEC-49 |

### A.5 ID 없던 셸 시험 (쌍 21 마무리, ADR-0010 C-258 (8))

WO-53 추적성 보고서에서 결과는 있으나 시험 ID가 하나도 없던 셸 스위트 11개(파일 기준, `argos-lock`은 `.github` 래퍼와 본체 2개 파일이 한 스위트)에 ID를 준다. 스크립트 머리 주석 `# test-ids:`로 단다(단언·출력 불변). 모두 `REQUIRE_DOCKER=1 bash .github/scripts/test/run-all.sh`가 돌린다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-BLD-031 | `check-changelog.sh`: 버리는 git 저장소에서 CHANGELOG 갱신 규칙(`.github/scripts/test/check-changelog.test.sh`) | 셸 | O-R10 |
| T-BLD-032 | `check-dco.sh`: 서명 없는·불일치 커밋 거부, 올바른 Signed-off-by 수락, 자체 내용이 있는 병합 검사, Dependabot 예외는 Dependabot 커밋만(`check-dco.test.sh`) | 셸 | O-L06 |
| T-BLD-033 | `check-file-modes.sh`: core.filemode=false에서 `git add`로 100644가 된 gradlew·스크립트 거부, `--chmod=+x` 수락(`check-file-modes.test.sh`) | 셸 | O-Q02 |
| T-BLD-034 | `check-openapi-diff.sh`: 고정 oasdiff 컨테이너로 두 스펙 비교, 스펙 없음 사례(`check-openapi-diff.test.sh`) | 셸 | O-R03 |
| T-BLD-035 | `check-proto.sh`: 실제 argos.v1 proto 사본에 buf lint·breaking(고정 컨테이너), 사용법 사례(`check-proto.test.sh`) | 셸 | O-R02, O-R03 |
| T-BLD-036 | `create-labels.sh --dry-run`: 라벨 집합 = 19 §8·O-G09, labeler.yml·이슈 템플릿·dependabot.yml이 쓰는 라벨을 모두 만듦, GitHub 호출 0(`create-labels.test.sh`) | 셸 | O-G09 |
| T-BLD-037 | `.gitleaks.toml`·`run-gitleaks.sh`: 실행 시 만든 Argos 토큰·GitHub 토큰 탐지, 메트릭 이름·마스킹 토큰·E2E 스택 상태(C-187) 미탐지(`gitleaks-config.test.sh`) | 셸 | SEC-73, O-S04 |
| T-BLD-038 | `scripts/check-release-key.sh`(19 §7.3): 저장소 상태(자리표시 키, 사본 일치)와 시험 때 만든 키의 고정 저장소(`scripts/test/check-release-key.test.sh`) | 셸 | SEC-72, O-R06 |
| T-BLD-039 | `scripts/release-compose.sh`(19 §7.2 7단계, C-171 (1)): 실제 `deploy/`의 Compose 릴리스 자산이 이미지 3개를 다이제스트로 고정, 배치 유지, 저장소 불변, 재현 가능(`scripts/test/release-compose.test.sh`) | 셸 | O-R05 |
| T-BLD-040 | 작업 트리 공유 락 `test/lock/argos-lock.sh`(ADR-0010 C-235 (8)): owner 파일, run·acquire·release, 낡은 락 규칙(같은 호스트·같은 PID 종류의 죽은 PID만), 남의 락 불삭제, 상한 대기와 수동 삭제 안내, 중첩 토큰, `ui/e2e/stack/lock.ts`와 같은 owner 형식(`test/lock/argos-lock.test.sh`, `.github/scripts/test/argos-lock.test.sh` 래퍼) | 셸 | ADR-0010 C-235 (8) |

### A.6 설치 간소화 (ADR-0010 C-272, C-273)

첫 사내 설치(2026-12-03)에서 나온 한 명령 설치·설치 번들·프록시 기동 수정·에이전트 내려받기와 설치 스크립트의 시험이다. 셸 시험은 `bash deploy/compose/test/run-all.sh`(고정 Linux 컨테이너, `bundle.test.sh`는 호스트)가 돌린다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-BLD-041a~e | (분할) (C-272 (1)) a: `argos-compose.sh up` 뒤 `docker compose config --services`의 모든 서비스가 실행 중(healthcheck가 있으면 healthy)이면 `up`은 한 번만 / b: 가짜 docker가 재현한 `Created` 프록시(첫 사내 설치, Compose 5.8.1)는 `up -d --wait --wait-timeout <같은 값> proxy`로 다시 시작되고 `up` 성공 / c: 두 번째에도 안 뜨는 프록시·컨테이너 없음·healthy 아님·서비스 목록 실패는 종료 1과 서비스·상태·`logs` 명령(`argos-compose-cases.sh`) / d: `smoke.sh`는 `ARGOS_PROXY=true`인데 프록시가 `created`·없음·443 미게시면 실패 / e: `smoke.sh --only proxy`가 443 HTTPS로 `/api/v1/setup/status` 200, 응답 없으면 실패, 프록시가 꺼져 있으면 요청 0(`smoke-cases.sh`) | 셸 | N-11, SEC-75 |
| T-BLD-042 | (C-272) `deploy/compose/argos-install.sh`: 사용법·사전 조건 오류 종료 2·무변경, 시험 PKI(와일드카드 리프·중간 CA, PKCS#1·SEC1 키)로 이름(RFC 6125 와일드카드 라벨 하나)·키 짝·CA 먼저·암호화 키·만료 30일 경고·체인 누락 경고·순서 경고, `tls/server.*`(전체 체인 0644, PKCS#8 0600 uid 10001, `tls/` 0700)·`tls/proxy.*`(같은 인증서, 키 0600 root), env-init 프록시 설정과 `.env`(`ARGOS_PROXY=true`·`ARGOS_HTTP_BIND=127.0.0.1`·https 공개 URL·`ARGOS_TZ_DISPLAY`, 0600 유지), `up`·`smoke.sh`, 재실행 멱등(비밀값·`tls/`·`.env` 불변, 볼륨 삭제 없음), 다른 인증서는 `--force`만(`*.bak-<시각>` 0600), 기존 설치에 프록시를 켜면 `down`(볼륨 유지) 뒤 `up`, 자체 서명 평가, 이미지 아카이브 적재·설치된 호스트의 다른 이미지는 `upgrade --image` 안내, `up`·smoke·프록시 실패 종료 1, 출력에 비밀값·개인 키 0(`install.test.sh`·`container/install-cases.sh`) | 셸 | N-11, SEC-74, SEC-75 |
| T-BLD-043 | (C-272) 설치 번들: `offline-bundle.sh bundle`이 `argos-<버전>.tar.gz` = `argos-<버전>/`(맨 위 `argos-install.sh` = 커밋본, gzip 서버 이미지, 에이전트 tarball, 커밋된 `deploy/`, `README`, 모든 파일의 `SHA256SUMS`), 로컬 상태(.env·secrets·tls) 없음, 로컬 변경 경고·미포함, 기존 아카이브·에이전트 tarball 없음·로컬에 없는 이미지·커밋 안 된 설치기 종료 2(`bundle.test.sh`, 버리는 git 저장소·가짜 docker); 번들 맨 위 설치기는 `SHA256SUMS` 불일치면 새 설치 종료 1·무변경, 맞으면 `deploy/compose`에 설치하고 번들 이미지를 적재(`install-cases.sh`) | 셸 | N-11 |
| T-BLD-044 | (C-273) 에이전트 설치기 `deploy/agent/install.sh`(Ubuntu runuser·Alpine su, 가짜 java): 토큰은 인자 거부·표준 입력·`--token-file`, 새 설치 배치(디렉터리 0750·logs 0700·yml 0640 2칸 들여쓰기·token 0600·jar 0644, 앱 계정 소유, 상위 디렉터리 0755), 앱 계정으로 `--check`, `-javaagent` 줄과 Jenkinsfile·Tomcat·systemd 안내, 재실행 무변경, 기존 yml 보존, 0644 토큰 교정, `versions/<버전>/` 링크 전환·실행 중 JVM이 연 jar 불변(같은 inode·내용)·`--status`의 구버전 JVM·최근 3개 유지와 사용 중 버전 보존·`--rollback`·같은 버전 다른 jar는 `<버전>-<sha>`·손으로 둔 jar를 rename으로 이동, check FAIL 종료 1(파일은 설치)(`agent-install.test.sh`·`container/agent-install-cases.sh`) | 셸 | SEC-06, F-A27, O-R02 |
| T-SV-054a~h | (분할) (C-273) 에이전트 내려받기: a·b `GET /downloads/argos-agent.tar.gz`·`.jar`의 형식·이름(attachment)·길이·SHA-256 ETag·`no-cache`·버전 헤더, tarball 안 jar를 바이트 그대로 / c `If-None-Match` 304·HEAD 본문 없음 / d tarball 없음·jar 없음·깨진 파일 404 `not_found` / e 동시 상한 초과 429 `Retry-After`(`AgentDownloadControllerTest`) / f 실제 서버·무세션: tarball에 서버 버전 jar(Implementation-Version 동일)·install.sh 0755 버전 기입·yml 예시·README, 보안 헤더, 쿠키 없음 / g jar = tarball 안 jar, 304, HEAD / h `/downloads` 아래 다른 경로 404(UI 페이지 아님)·인코딩된 상위 경로 거부·다른 메서드 거부·API는 여전히 401(`AgentDownloadIT`) | 단위·통합 | F-A27, O-R02, SEC-49 |

### A.7 리포트 (F-S12, ADR-0010 C-275)

일간·주간 리포트(12 §5.7, 14 §4.19, 15 §9.17)의 시험이다. 서버 단위는 `./gradlew :server:test --tests 'io.argos.server.report.*'`, 실제 PostgreSQL·ClickHouse는 `:server:integrationTest --tests 'io.argos.server.api.reports.ReportsIT'`(server-it 락, 약 1분), UI는 `pnpm -C ui exec vitest run src/features/reports`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-061a~h | (분할) a: 기간·발송 시각·추이 버킷(`ReportPeriodsTest`): UTC·Asia/Seoul·Asia/Kolkata(+05:30)·Asia/Kathmandu(+05:45)의 일간 경계, America/New_York 서머타임 날 23·25시간(버킷 24·26 경계)과 그 주(7일 + 1시간, 지역 자정 경계), 주간 = 월~일, 마지막 완료 기간, 일간 08:00·주간 요일의 최근·다음 발송과 보고 기간(일요일 발송은 그 전 주), 추이를 읽는 간격(서울 1시간·콜카타 30분·카트만두 15분)과 버킷 배정 / b: 변화 규칙(`ReportFormatTest`, 15 §13.1): 단위 앞 공백 없음·묶음, 표시 정밀도로 반올림한 뒤 부호·화살표(+0.04 %는 0 %·중립), 10배 이상 ×N, 비율 차이 %p(0.004pp는 0pp), 요청 30건 미만 회색·화살표 없음, 기준 없음 `—` / c: 보내는 메시지(`ReportMessagesTest`): HTML 메일이 수집 문자열(script·img onerror·속성 끊기)을 이스케이프된 텍스트로만 담고 `<script`·`<img`·`<style`·`<link`·`<iframe`·실제 `src="`·`onerror="`·`url(`·`@import` 없음, 링크(`href`)는 리포트 주소 하나, 공개 URL이 없으면 주소 0개, 수집 문자열 120자 절단·제어 문자 치환, 제목·텍스트 본문(변화·이전 값·신규 표시·알림·배포 시각은 리포트 시간대), Slack 이스케이프·링크, 웹훅 `{schema_version:1, report:{id, kind, app, env, period, kpis}, link}` / d: 발송 판단(`ReportSchedulerTest`): 점유 전 기간은 발송, 점유된 기간은 다시 안 보냄, 재기동 뒤 발송 시각 + 23시간 59분은 보내고 24시간 1분은 건너뜀, 빌드 실패 뒤 10분 안 재시도 없음 / e: 스냅숏 JSON(`ReportBodyJsonTest`): snake_case·`schema_version`·ISO 시각 왕복 동일, 512 KiB 초과면 요청 적은 앱 행부터 잘라 `apps_truncated` / f: 메일 형식(`SmtpAlternativeMessageTest`): `multipart/alternative` 텍스트 → HTML, 둘 다 UTF-8 base64, 전송 바이트는 ASCII, 마지막 점 하나 / g: 실제 PG·CH·HTTPS 웹훅·STARTTLS SMTP(`ReportsIT`): 운영자 예약(웹훅 + 이메일) → 발송 시각 전 틱 0건, 뒤 틱 1건, 다음 틱 0건(기간당 1회), 웹훅 서명 `t=`·본문 리포트 id·링크, 메일 multipart·TLS·HTML에 `<script`·`<img` 없음·수집 서비스 이름은 이스케이프, `report_deliveries` 2행 `sent`, 예약 `last_delivery.sent = 2`, 리포트 `schedule_id`·발송 2행, 조회자 삭제 403, 운영자 끄기(다음 발송 없음)·삭제 204 뒤 리포트는 남음 / h: 야간 정리(`ReportsIT`): 366일 전 리포트 삭제, 새 리포트 유지, 잡이 예약됨 | 단위·통합 | F-S12, O-P01, SEC-54, SEC-60 |
| T-API-020a~c | (C-275) `/reports`(`ReportsIT`, 실제 PG·CH, 표시 시간대 Asia/Seoul). a: 조회자 `POST /reports` 일간 → 201: 그 지역 날의 00:00:10·12:00:30·23:59:30 거래만(다음 날 00:00:10과 전날 23:59:30은 밖) 요청 55·에러 1·직전 기간 4, p95·Apdex 숫자, 수집 중단 30분, 지역 시간 버킷 24개(0시 10·12시 40·23시 5, 합 = KPI), 서비스 상위는 요청 30건 이상만(수집 이름 그대로), 알림 경고 1·심각 1·직전 1·평균 확인 600초·복구 1,800초·열린 알림 1·상위 규칙 2회, 배포 1(버전·제목), `no-store`, `GET /reports/{id}` 본문 = 생성 응답 본문, 목록 앱·종류 필터 / b: 검증·역할: 알 수 없는 필드 `unknown_field`, 종류 없음·`monthly` 400, 오늘 `day: not_complete`, 90일 전 `day: too_old`, 앱 + env 400, 없는 앱 404, 형식 틀린 id 400·없는 id 404, 조회자는 예약 목록 200·생성 403, 운영자 잘못된 예약(이름·`25:00`·요일 9) 400 detail / c: 모든 애플리케이션 주간(env prod): `scope.app_id` null, p95·Apdex null, `1d` 추이, 첫날 월요일, 앱 행에 두 앱, KPI 요청 = 앱 행 합 | 통합 | F-S12, SEC-49 |
| T-UI-081 | (C-275) 리포트 뷰 모델(`features/reports/model.test.ts`): 앱 하나 지표 5개·모든 애플리케이션 3개, 변화(상대·에러율 절대 차이·기준 없음·30건 표본 근거), 추이 라벨은 리포트 시간대(서울·콜카타 시, 주간 "Mon 23"), 요청 없는 버킷의 비율·평균 null, 기간 날짜·시각 표기, 마지막 발송 상태 5종, 예약 편집기 검사(이름·120자·HH:mm·채널 1~10)와 보낼 값(env는 모든 애플리케이션만) | 단위 | F-S12 |
| T-UI-082 | (C-275) 리포트 보기(`ReportPage.test.tsx`, API 스텁): 제목·기간·시간대, 변화 ×12·+0.14pp·+16%·비교 데이터 없음, 수집 중단 30m, 추이 막대·대체 표, XSS 시드 이름이 텍스트로만(주입 요소 0·`__xss` 없음), 신규·회귀 배지, 알림·배포(리포트 시간대 11:00), 통계 링크에 기간, "PDF로 저장" = `window.print()` 1회, 모든 애플리케이션은 앱 행·p95·Apdex 없음, 404 안내 | 컴포넌트 | F-S12, SEC-61 |
| T-UI-083 | (C-275) 리포트 목록·예약(`ReportsPage.test.tsx`): 목록 2행(예약 이름은 텍스트), 종류 필터가 서버 `kind`로, "리포트 만들기"가 `{kind, day}`를 보내고 새 리포트로 이동, 끝나지 않은 기간 안내, 조회자는 예약 읽기 전용(새 예약 없음·스위치 비활성·마지막 발송 "보냄"), 운영자는 편집기 검사 뒤 채널과 함께 예약 생성(보낸 본문) | 컴포넌트 | F-S12, SEC-49 |

### A.8 알림 라벨 라우팅·억제 (ADR-0010 C-274)

라벨·통지 정책·억제 규칙(12 §5.8, 14 §4.13 `/alerts/routing/*`, 15 §9.9)의 시험이다. 서버 단위는 `./gradlew :server:test --tests 'io.argos.server.alert.*'`, 실제 PostgreSQL·ClickHouse는 `:server:integrationTest --tests 'io.argos.server.api.alerts.RoutingApiIT' --tests 'io.argos.server.alert.RoutingNotifyIT'`(server-it 락, 합계 약 4분), UI는 `pnpm -C ui vitest run src/features/alerts/routing src/features/alerts/rules/RoutingPreview.test.tsx`. Playwright 종단(`T-E2E-routing-*`)은 예약만 하고 아직 없다(시각 기준·종단은 다음 묶음).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-060a~j | (분할) a: glob(`GlobPatternTest`): `*`·`?`만, 값 전체 일치, 점·괄호는 글자 그대로(정규식 아님), 코드 포인트 단위, 1~64자, `*a*a*…*b`·`*?a?a…*b*`를 10만 자 값에 40번 = 선형 시간(3초 미만) / b: 조건과 라우팅(`RoutingConfigTest`): `=`·`!=`·`in`·`glob`, 없는 라벨은 `!=`도 거짓(서버 자기 알림에 `app` 없음), 빈 조건은 전부 일치, 규칙 채널 먼저·정책 순서·처음 일치에서 멈춤·`continue`, 같은 채널은 처음 출처 한 번, 꺼진 정책 건너뜀, 정책 없으면 규칙 채널 그대로, `group_by` 기본 app·env·severity / c: 정책·억제 JSON(`RoutingCodecTest`): 정규형 왕복, 조건 ≤ 8·`in` 값 ≤ 20·채널 ≤ 10·`group_by` ≤ 10·glob ≤ 64·키 문법·재알림 0s 또는 ≥ 5m·모르는 필드·`value`/`values` 혼용 거부를 필드별 상세로, 응답 필드는 무시, 억제 원인·대상 1~8, 순서 변경 중복·잘못된 id, 미리보기 라벨 ≤ 20 / d: 규칙 라벨(`RoutingCodecTest`): ≤ 10, 키 문법, 내장 이름 `reserved_key`, 값 1~64자·제어 문자, 정렬 저장·왕복, `withEnabled` 유지, 없으면 `{}` / e: 억제 판정(`RoutingConfigTest`): 같은 app·env·instance만, 다른 인스턴스·인스턴스 없는 앱 알림·꺼진 규칙·자기 자신은 아님, 둘 다 없는 라벨은 같음 / f: 템플릿 `labels.<key>`(`LabelVariablesTest`): 허용, `{{labels.}}`·대문자·두 단계 점·`{{app.name}}` 거부, 평문 치환(값 안 `{{…}}` 재평가 없음) / g: 정책 묶음(`PolicyGroupingTest`): `group_by=team`이면 두 앱·두 심각도가 한 창, 공통 env·높은 심각도·앱 없음 제목, 통지가 정책 id를 가짐, 규칙 채널 통지는 정책 없음 / h: 웹훅 `alert.labels`(공통)·`items[].labels`, `schema_version` 1, 라벨은 `variables`에 없음(`PolicyGroupingTest`, 스냅숏 `ChannelMessageTest` T-API-008a 갱신) / i: 엔진 시간 축(`InhibitionTimingTest`, 저장소 스텁): 원인 FIRING·ACKED 동안 대상 통지 보류·상태 FIRING 유지·`alert_events.inhibited_by` = 원인 발화, 원인 비활성 뒤 첫 평가에서 규칙 채널·정책 채널로 FIRING 한 번(이벤트 id = 대상 발화), 그 뒤 없음, 통지된 발화의 RESOLVED는 보냄, 보류 중 해제된 대상은 RESOLVED도 보내지 않고 행에 `inhibited_by` / j: 종단(`RoutingNotifyIT`, 실제 서버·PG·CH·HTTPS 웹훅·가변 시계): 원인 규칙(`layer=db`) 발화 → 25초 뒤 대상 규칙(`team=payments`, 채널은 정책에서만) 발화가 보류(전송 0, 행 `inhibited_by`), 미리보기가 원인을 알림, 원인 비활성 → 다음 평가에서 정책 웹훅 1회(`alert.labels.team`, 항목 이벤트 id), `notification_deliveries.policy_id` = 정책, 이벤트 API `inhibited_by.rule_name`·`deliveries[].policy_id`, 정책 재알림 5m가 규칙 30m 대신 RENOTIFY | 단위·통합 | F-S17, F-S25, F-S27, SEC-39 |
| T-API-019a~c | (분할) 실제 PG(`RoutingApiIT`). a: 정책 CRUD: 운영자 201(맨 뒤 위치)·교체(version 2, 위치 유지)·순서 변경·삭제(위치 당김, 없는 정책 404), 저장된 집합이 아닌 순서 409 `not_current`, 조회자 쓰기 403(생성·교체·삭제·순서), `alert_policy_history` 행(created·created·updated·reordered·deleted), 이력 API 최신순·변경자 이름, 감사 행 없음, `limit` 500은 400 / b: 검사와 한도: 없는 채널 `channel_not_found`, 조건 9개 `too_many`, 정규식 연산자 거부, 101번째 정책 400 `limit_exceeded`(`policies`/`max_100`), 51번째 억제 규칙 `max_50`, 정책이 쓰는 채널 삭제 409 `referenced_by_policy` / c: 억제 규칙 CRUD(조회자 403), 규칙 라벨 저장·응답, 내장 이름 라벨 400 `reserved_key`, 미리보기: 저장 전 규칙의 심각도마다 내장 라벨(app·app_group·env·rule·target_type)+자체 라벨, 일치 정책(`continue`로 둘), 채널 출처(규칙·정책, 같은 채널 한 번), 대상으로 삼는 억제 규칙, 활성 원인 없음, 라벨 집합만의 미리보기, 빈 요청·잘못된 키 400, 조회자도 미리보기 | 통합 | F-S17, SEC-49 |
| T-UI-080a~d | (분할) a: 모델(`features/alerts/routing/routingModel.test.ts`): 정책 폼 ↔ 요청 왕복(`in` 값 쉼표, 빈 행·기본 묶음·규칙 재알림은 보내지 않음), 서버와 같은 검사(이름·키·glob 64자·`in` 20개·조건 8개·삭제된 채널·`group_by`·재알림), 억제 원인·대상 필수, 서버 상세 → 필드(`values` → 값 칸), 권장 억제 규칙과 존재 판정, 위·아래 이동, 규칙 라벨 검사·요청·행 / b: 라우팅 화면(`AlertRoutingPage.test.tsx`, API 스텁): 정책 목록(순서·조건 칩·채널 이름·삭제된 채널·계속·기본 묶음·재알림·N/100), 아래로 = 모든 id의 순서 변경 요청 1회, 편집기 검사 뒤 보낸 본문, 확인 뒤 삭제, 조회자 읽기 전용, XSS 시드 이름·조건 값이 텍스트로만, 권장 억제 규칙 한 번에 추가(보낸 본문) 뒤 버튼 비활성, 조회자 억제 탭에 버튼 없음 / c: 규칙 편집기(`rules/RoutingPreview.test.tsx`): 유효한 규칙만 디바운스 뒤 미리보기 요청(라벨 포함), 심각도별 정책·채널 이름과 출처·지금 보류·억제 규칙, 수집·입력 이름 텍스트, 규칙 라벨 검사·서버 상세·`labels.<key>` 템플릿 허용 / d: 이력 전송 결과 열의 "보류: <원인 규칙>"(원인 이벤트 id 속성, "통지 없음" 대신), 보류 없는 전이는 그대로 | 단위·컴포넌트 | F-S17, SEC-39, SEC-61 |

### A.9 앱 단위 권한 (ADR-0010 C-276)

사용자별 애플리케이션 범위(12 §7.3, 14 §4.14, 15 §9.10·§11, 16 §7.3·§7.11)의 시험이다. 서버 단위는 `./gradlew :server:test --tests '*AppAccessPolicyTest' --tests '*TraceRedactionTest' --tests '*MapRedactionTest' --tests '*SearchControllerTest'`, OpenAPI 스윕은 `:server:contractTest --tests '*AppScopeSweepContractTest'`(server-it 락, 결과 `server/build/reports/security/app-scope-sweep.md`), 실제 PostgreSQL·ClickHouse와 실제 로그인 세션은 `:server:integrationTest --tests 'io.argos.server.auth.AppAccessIT'`(server-it 락, 약 1.5분), UI는 `pnpm -C ui exec vitest run src/features/admin/users src/state/permissions.test.ts src/routes/shell.test.tsx src/features/trace/TracePage.test.tsx`다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-062a | (C-276) `AppAccessPolicy`(`AppAccessPolicyTest`): `all`은 모든 앱, principal 없음은 401, `listed`는 부여한 앱만(다른 앱·0·음수·int 범위 밖은 거절, `check`는 404 `not_found`), 그룹 부여는 그 그룹의 앱과 나중에 든 앱(`groupsChanged` 즉시, 그룹 이름은 대소문자 구분), 빠진 앱은 다시 숨김, 부여 없는 `listed`는 아무것도 못 봄, `requireAll`은 403 `forbidden` `app_access: all_required`, 관리자는 저장값과 상관없이 `all`, 범위 값의 정렬·불변·`all`의 빈 부여 | 단위 | SEC-50 |
| T-SV-062b | (C-276) 트레이스 가림(`TraceRedactionTest`): 숨김 앱 트랜잭션은 시간(ts·elapsed·부모·caller_step)만 남기고 `restricted: true`·`app_id`·`instance_id` 0·이름·서비스·버전 null, 그 트랜잭션의 외부 호출은 host·path null, 임계 경로 유지, 루트 앱이 숨김이면 404, 모두 보이면 그대로 | 단위 | SEC-50 |
| T-SV-062c | (C-276) 사용자 관리 API(`AppAccessIT`): `PATCH /admin/users/{id}`의 `app_access`(listed·앱·그룹) → 응답·목록·`/auth/me`, 그 사용자의 이전 세션 401 `session_revoked`(사유 `role_changed`), 감사 `APP_ACCESS_CHANGED` before/after, `all`로 되돌림, 관리자에게 `listed`는 400 `app_access.scope admin_all`(만들기도), `listed` 사용자를 관리자로 올리면 `all`, 없는 앱 id·`all`+부여·모르는 범위·65자 그룹은 400, `listed`로 만들기 | 통합 | SEC-50, SEC-80, F-S05 |
| T-SV-062d | (C-276) 맵 가림(`MapRedactionTest`): 숨김 앱 노드는 빠지고 보이는 앱과의 간선은 이름 없는 `restricted` 노드로(방향마다 하나, 호출 수 합), 숨김 앱끼리의 간선과 숨김 앱만 부르는 DB 노드는 빠짐, 숨김 앱과의 간선이 없으면 `restricted` 노드 없음, `all`은 그대로 | 단위 | SEC-50 |
| T-SV-062e | (C-276) 검색(`SearchControllerTest`): 앱 지정 없이 찾은 트랜잭션의 앱이 숨김이면 결과 없음, 트레이스는 루트 앱이 보일 때만 결과이고 건수는 볼 수 있는 앱의 트랜잭션 수, 숨김 루트는 결과 없음 | 단위 | SEC-50 |
| T-SV-062f | (C-276) `listed` 조회자(`AppAccessIT`): 앱 목록·전체 현황·전역 맵·검색(인스턴스)에 부여한 앱만, 그 앱의 상세·인스턴스·통계 200, 숨김 앱은 대시보드·XLog·액티브·통계 4종·에러·이벤트·앱 맵·수집 상태·인스턴스 비교·인스턴스·지표 이름·알림 이력·규칙·통계·리포트·검색·트랜잭션 `app` 힌트에서 404 `not_found`(존재하지 않는 앱과 같은 메시지), 통지 정책·억제·모든 애플리케이션 리포트는 403 `all_required` | 통합 | SEC-50, SEC-49 |
| T-SV-062g | (C-276) 그룹 부여(`AppAccessIT`): 그룹의 앱은 보이고, 관리자가 다른 앱을 그 그룹에 넣으면 곧바로 보이며(목록 포함), 그룹에서 빼면 다시 404 | 통합 | SEC-50 |
| T-SV-062h | (C-276) `listed` 운영자(`AppAccessIT`): 자기 앱 규칙 만들기 201, 숨김 앱 규칙 404, 서버 규칙 403, 숨김 앱 규칙의 조회·비활성·삭제 404와 목록에서 빠짐(서버 자기 규칙도), 대상 없는 음소거 403·숨김 앱 음소거 404·자기 앱 201, 숨김 인스턴스의 명령 요청·목록·유효 설정 404, 모든 애플리케이션 리포트 예약 403 | 통합 | SEC-50, SEC-49 |
| T-SV-062i | (C-276) WebSocket(`AppAccessIT`): `listed` 조회자의 숨김 앱 `xlog` 구독은 모르는 앱과 같은 `error invalid_params`, 자기 앱 `counter`는 `ack`, `overview` push 행은 자기 앱만, 관리자의 범위 변경 뒤 `reauth`와 4401(3초 안) | 통합 | SEC-50, SEC-44 |
| T-SEC-49d | (C-276) OpenAPI 스윕(`AppScopeSweepContractTest`): `{appId}`·`{instanceId}` 경로 또는 `app` 질의 매개변수를 가진 모든 operation을 부여 없는 `listed` 사용자(operation의 역할)로 불러 404 `not_found`와 그 요청 중 `AppAccessPolicy`가 그 앱을 거절했음을 단언(관리자 operation은 관리자가 늘 `all`이라 부르지 않음, 목록은 보고서), 새 엔드포인트가 검사를 빠뜨리면 실패 | 계약 | SEC-49, SEC-50 |
| T-UI-084 | (C-276) 사용자 관리 화면(`AdminUsersAccess.test.tsx`): "접근" 열(모든 애플리케이션 / 앱 N개, 그룹 M개), 행 메뉴 "애플리케이션 접근" → 지정(앱·그룹 체크, 아무것도 없으면 안내) → 확인 → `PATCH {app_access: {scope: listed, apps, groups}}`, 모든 애플리케이션으로 되돌림, 관리자 행은 비활성, 만들기에서 `listed`(그룹)·관리자는 `app_access` 없이, 앱·그룹 이름은 텍스트 | 컴포넌트 | SEC-50, SEC-61 |
| T-UI-085 | (C-276) 앱 범위 UI(`permissions.test.ts`·`shell.test.tsx`): `/auth/me`의 `app_access`를 저장(없거나 모르는 값은 `all`, 만료 때 지움), `alerts.routing.view`·`reports.all-apps`·`alerts.rules.server`는 `all` 범위만, `listed` 운영자의 메뉴에 라우팅 없음·URL은 403 상태(요청 없음), 계정 메뉴 "Applications: N assigned"·"Applications: all", 볼 앱이 없는 `listed` 사용자의 전체 현황 빈 상태 문구 | 단위·컴포넌트 | SEC-50 |
| T-UI-086 | (C-276) 트레이스 제한 스팬(`TracePage.test.tsx`): `restricted` 트랜잭션은 "Restricted application" 라벨(앱·서비스 링크 없음), 보이는 루트는 이름·대시보드 링크 유지, Enter로 상세에 가지 않음 | 컴포넌트 | SEC-50 |
| T-AG-082a~i | (C-279 (5)(6)) 진단 명령·프로파일링 세션 에이전트 단위. a: HEAP_HISTOGRAM이 JDK 8·9+(모듈 열) `GC.class_histogram`을 순위·객체·바이트·합계 JSON으로, 상위 100만(나머지는 셈), 이 JVM의 실제 히스토그램 또는 `unsupported`(`DiagnosticCommandsTest`) / b: GC_RUN 전후 힙·해제·GC 횟수, `-XX:+DisableExplicitGC`면 `unsupported`이고 GC 없음 / c: LOADED_CLASSES 전체 수·접두 필터·정렬·배열 제외·5,000 상한(`truncated`)·잘못된 접두 실패·Instrumentation 없음 `unsupported` / d: 실행 불가 JVM은 `REJECTED unsupported: …`이고 쿨다운 시작 안 함, 쿨다운 600·600·5초, 핸들러 설치 / e: 프로파일링 푸시가 세션을 시작(두 키 적용, 정책 = 커스텀 + 세션 항목, 재변환 수), 오버레이·설정 해시·유효 값 불변(`ProfilingSessionTest`) / f: TTL이 서버 없이 디스패처 타이머로 끝남(1분 안에도 되돌림 재변환), 정책 복원, `PROFILING_ENDED "<id> ttl"` / g: 빈 목록 조기 중지는 1분 안에도 거부 없음, 1분 안 두 번째 시작은 `LIMIT_EXCEEDED`, 기본 TTL 600초 / h: allow 없음 `NOT_ALLOWED`, 금지 접두 `FORBIDDEN_PATTERN`, 접미사·51개·TTL 59/1801·TTL 단독 `INVALID_VALUE`, 두 키 함께 거부, 재변환 0 / i: `ServerHello.config`의 세션 키는 `NOT_ALLOWED`, 실행 중 세션은 Hello 뒤에도 유지 | 단위 | F-A17, F-A18, SEC-24, SEC-25 |
| T-AG-082k~m | (C-279 (7)) 구간 최대 단위(`IntervalPeaksTest`). k: `PeakGauge` 주기 최대·다음 주기는 진행 중 수에서 시작·0 아래로 내려가지 않음 / l: `TracerImpl`이 HTTP 트랜잭션만 begin~단일 end로 세고(BATCH 제외, 두 번째 end 무시) 동시 8건 → 최대 8 / m: 등록 풀(데이터 소스 경유) 획득 때 읽은 사용 중 수가 반환 뒤 표본(0)보다 큰 주기 최대(`jdbc_pool_active_max{pool}` 2·`jdbc_pool_active` 0), 다른 객체 무시, 다음 주기 0, HTTP 트랜잭션 뒤에만 `argos_http_inflight_max` | 단위 | F-A10, C-277 (5) |
| T-AG-082n~p | (C-279) 에이전트 통합(shop-boot3 + 릴리스 에이전트 jar + FakeCollector). n: 진단 명령 왕복(`CommandRoundTripTest`): HEAP_HISTOGRAM이 실행 중 JVM의 상위 클래스(≤ 100, 합계 바이트) 뒤 10분 안 COOLDOWN, GC_RUN 전후 힙, LOADED_CLASSES `prefix=io.argos.sample.`는 그 아래 이름만(전체 > 일치), 예약 번호 6~9와 미지 번호는 그대로 REJECTED(0·6·9·99, 진단 명령은 10~12) / o: 프로파일링 세션(`ProfilingSessionE2eTest`): allow에 `instrumentation.profiling.*`, `SAMPLE_DRIVER_WRAPPER` 래퍼 메서드(샘플 앱 패키지 `io.argos.`는 금지 접두) 60초 세션 푸시 적용(재변환 > 0, 설정 해시 불변) → 다음 요청에 그 메서드의 METHOD 구간 → 59초 이후 에이전트가 스스로 되돌리고 `PROFILING_ENDED … ttl` → 이후 요청에 구간 없음, 자가 진단 `profiling_sessions_ended` 1 / p: 구간 최대(`MetricsE2eTest`): `jdbc_pool_active_max{pool}`가 같은 풀의 표본 이상·풀 크기 이하이고 요청 중 1 이상, `argos_http_inflight_max` 1 이상 | 통합 | F-A17, F-A18, F-A10 |
| T-SV-065a~c·h | (C-279 (5)(6)) 진단 명령·프로파일링 서버 단위. h: 프로파일링 메서드 검사(`ProfilingServiceTest`): 공백 제거·중복 제거, 빈 목록 `required`, 접미사·`#` 없음·공백은 400 `invalid_format`(항목 위치), 금지 접두 8종 400 `forbidden_pattern`, 51개 400 `too_many`, 에이전트가 읽는 YAML 흐름 목록. 이하 `DiagnosticCommandRouterTest`. a: `loaded_classes`의 선택 `prefix`(문자·숫자·`_ $ .`, ≤ 256), 다른 인자·잘못된 접두 400, 다른 진단 명령은 인자 없음 / b: `heap_histogram`·`gc_run` 서버 쿨다운 10분(에이전트가 시작한 명령 기준, 429 `rate_limited`·`details.type=cooldown`·`Retry-After`·`COMMAND_REJECTED cooldown`, `cooldowns()` 시각), 에이전트 거부는 쿨다운 없음, 다른 명령은 막지 않음 / c: `unsupported` 사유의 REJECTED → `failed`(`unsupported`), 다른 거부는 `rejected` | 단위 | F-A17, SEC-24 |
| T-SV-065d~g | (C-279 (6)) 프로파일링 세션 실서버(`ProfilingSessionIT`, 실제 PG V020·CH·gRPC TLS·가짜 에이전트·가변 시계). d: 시작 = `ConfigPush`(change id = 세션 id, 두 키, TTL 초) → `active`(`ends_at` = 시작 + TTL, 재변환 수), 목록, 조기 중지(새 change id, `methods=[]`) → `stopped`, 감사 `CUSTOM_METHOD_CHANGED` 2행 / e: 운영자 403, 금지 접두·접미사 400, 51개 400, 31분 400, 푸시 0; allow 없는 에이전트 409 `profiling_not_allowed`; 에이전트 거부 → `failed`(`limit_exceeded`, `rejected`) / f: 실행 중 두 번째 시작 409 `profiling_running`, 서버 시계로 `expired`(`ended_at` ≈ `ends_at`, `ttl`), `PROFILING_ENDED` → `agent_reverted_at`, 그 뒤 새 세션 시작 / g: 요약이 세션 창의 그 인스턴스 METHOD 단계를 메서드별로(호출 수 = `repeat_count` 합, 총·평균·최대(접힌 단계는 평균)·트랜잭션 수·가장 느린 단계 tx), 다른 인스턴스·창 밖 제외 | 통합 | F-A18, SEC-25 |
| T-SEC-21f·22c | (C-279 (5)) 21f: 진단 명령 역할 행렬 — `heap_histogram`·`gc_run` 관리자만(운영자·조회자 403, `COMMAND_REJECTED forbidden`), `loaded_classes` 운영자 이상, 각자 `CommandType`으로 전송(`DiagnosticCommandRouterTest`), 실제 로그인 세션 3역할 × 8명령(`CommandSecurityTest`) / 22c: 힙 히스토그램 결과 봉투에 클래스 이름 평문 없음, 관리자만 열람 | 단위·보안 | SEC-21, SEC-22 |
| T-UI-089a~d | (C-279) UI. a: 진단 결과 파서(`diagnostics.test.ts`): 히스토그램 행·합계·모듈·음수는 결측·원문 대체, 클래스 목록 접두·절단·필터(대소문자 무시), GC 전후, 접두 검사 / b: 명령 탭(`DiagnosticCommands.test.tsx`): 관리자에게 힙 히스토그램·GC 실행·로드된 클래스 버튼, 운영자는 로드된 클래스만, 힙 히스토그램 확인 창의 경고, 쿨다운 동안 버튼 비활성과 "다시 실행 가능" 시각, 로드된 클래스 접두 인자 전송, 결과 표(클래스 이름 텍스트)·클래스 필터·GC 보기 / c: 프로파일링 탭(`ProfilingTab.test.tsx`): 항목 검사(형식·금지 접두·50개), 관리자 시작 요청 본문, 실행 중 남은 시간·중지, 운영자 조회 전용, 요약 표와 예시 트랜잭션 링크, 메서드 이름 텍스트 / d: 패널(`panels.test.ts`): Tomcat 스레드 패널의 `argos_http_inflight_max`와 풀 패널의 `jdbc_pool_active_max` 선, 풀 크기 20배 비교에 구간 최대 포함 | 단위·컴포넌트 | F-A17, F-A18, SEC-61 |
| T-AG-081a~d | (C-279 A (1)) Redis 모듈 단위(테스트용 RESP 서버, 실제 tracer). a: Lettuce 동기 SET·GET이 외부 호출(HTTP) step 2개(이름·대상 `redis://127.0.0.1:<port>`, detail = 명령 이름, 값 없음, `ext_count` 2), 비동기 API는 I/O 스레드에서 닫힘(`LettuceAdviceTest`) / b: `redis.capture-key` 기본 꺼짐, 켜면 첫 키 이름만(`SET user:42`, 값 없음) / c: 오류 응답 OTHER, 동기 호출 시간 초과 TIMEOUT(Lettuce 예외 그대로), 트랜잭션 밖 기록 없음, 매처·연산 문자열(`RedisLettuceModuleTest`) / d: Jedis SET·GET step 2개, 파이프라인 명령마다 step, 오류 응답 OTHER·읽기 시간 초과 TIMEOUT, 트랜잭션 밖 없음, Jedis 3·4+ 규칙 중 정확히 하나(`JedisAdviceTest`·`RedisJedisModuleTest`). Lettuce 6.1.10·7.5.2, Jedis 3.8.0·7.4.1 | 단위 | F-A16 |
| T-AG-081e~f | (C-279 A (2)(3)) Kafka 모듈 단위(`KafkaAdviceTest`·`KafkaModuleTest`, kafka-clients 3.1.2·4.2.2, Spring Kafka 2.8.11·4.1.2). e: 송신이 `kafka://<첫 bootstrap>` MESSAGE step(detail = 토픽), 레코드에 트랜잭션의 traceparent, 메타데이터 시간 초과는 TIMEOUT(앱 예외 그대로), `propagation.exclude-hosts`는 헤더 없음, 앱 traceparent 보존(연산에 덧붙임), 트랜잭션 밖 헤더·기록 없음, bootstrap 주소 파서 / f: 레코드 리스너 호출 = MESSAGE 트랜잭션 `kafka:<topic>`(fix, status 0, traceparent 채택), `@KafkaListener` 어댑터 모양·위임 사슬은 하나, 배치 리스너는 배치 하나(첫 레코드 traceparent), 리스너 예외는 오류 표시·그대로 전달, 다른 트랜잭션 안에서는 기록 없음 | 단위 | F-A16, F-A24 |
| T-AG-081g | (C-279 A (3)) JMS 모듈 단위(`JavaxListenerTest` Spring JMS 5.3.31, `JakartaListenerTest` 6.2.19·7.0.10, `JmsModuleTest`): `MessageListener.onMessage` = MESSAGE 트랜잭션 `jms:<queue>`(fix, status 0, traceparent 속성 채택), `@JmsListener` 어댑터(`onMessage(message, session)`과 위임하는 `onMessage(message)`)는 하나 `jms:<topic>`, 리스너 예외 오류 표시·그대로, 다른 트랜잭션 안 기록 없음, 목적지 없음 `jms:unknown` | 단위 | F-A16, F-A24 |
| T-AG-081h | (C-279 A (4)) Micrometer 읽기 단위(`MicrometerRegistryTest`, core, Micrometer 1.9.17): Counter·FunctionCounter·Gauge·TimeGauge·Timer(count·sum·max)·DistributionSummary가 `app_` 시리즈(OpenMetrics 종류·이름·기본 단위), 태그는 라벨, 개인정보 태그 키 제외(`user.email`·`client_ip`·`sessionId`·`api.token`·`userId`, `description`·`pipeline`은 유지), 태그 값 64자, 에이전트 계열(`jvm.`·`process.`·`system.`·`tomcat.`·`hikaricp.`·`jdbc.`·`http.server.`·`disk.`)과 클라이언트·executor·로그 이벤트 계열(`kafka.`·`spring.kafka.`·`lettuce.`·`spring.data.redis.`·`jedis.`·`rabbitmq.`·`mongodb.driver.`·`executor.`·`logback.`·`log4j2.`, C-279 (9)) 제외, 이름에 그 단어만 든 업무 미터(`shop.kafka.sent`)는 유지, 상한(자리 유지·`argos_agent_registry_overflow_total{registry="micrometer"}`·0이면 없음), composite 미등록·중복 한 번, 수집기의 `metrics.micrometer.enabled`·`max-series` | 단위 | F-A16, F-A09 |
| T-AG-081i | (C-279 A (4)) Micrometer 모듈 단위(`MicrometerAdviceTest`·`MicrometerModuleTest`, 1.9.17·1.17.2): `MeterRegistry` 생성자 advice가 레지스트리를 등록하고 미터가 `app_` 시리즈(카운터·게이지·타이머·요약, `jvm.*` 제외), composite 미등록, 모듈 비활성이면 등록 없음 | 단위 | F-A16 |
| T-AG-081j | (C-279 A) 메시징 종단(`messaging.MessagingE2eTest`, shop-messaging + 릴리스 에이전트 + TLS FakeCollector, Valkey·apache/kafka 컨테이너 다이제스트 고정, 앱 안 Artemis, `-Pagent.e2e=shop-messaging@21`): Spring Data Redis(Lettuce)·Jedis 명령이 `redis://host:port` 외부 호출 step(detail SET·GET, 값 없음)·외부 호출 통계, KafkaTemplate 송신 MESSAGE step(detail 토픽)과 `@KafkaListener` MESSAGE 트랜잭션 `kafka:orders`가 같은 트레이스(소비 쪽 `parent_span_id` = 송신 트랜잭션 span), 배치 리스너 = 배치당 트랜잭션 하나, `@JmsListener`·plain `MessageListener` = `jms:orders.queue`·`jms:audit.queue`, 앱 미터가 `app_` 시리즈(`user.email` 태그 없음, 100자 태그 값 64자, `app_jvm_*` 없음, Spring Boot가 묶는 Kafka·Lettuce·executor·Logback 미터 없음, 기본 상한 200에서 `argos_agent_registry_overflow_total{registry="micrometer"}` 0, C-279 (9)) | 통합 | F-A16, F-A24 |
| T-SV-064a | (C-279 A) 적재 사전 종류(`DictKindsTest`): `MESSAGE_STEP`(Kafka 송신)의 이름·대상은 `HTTP_CALL`(Redis 명령·HTTP 요청)처럼 HOST 사전(해석·상한·사전 요청이 호스트와 같음), METHOD·SQL 단계는 그대로 | 단위 | F-A16 |
| T-UI-088 | (C-279 (9)) step 종류 배지 라벨(`features/transaction/model/stepLabel.test.ts`): 외부 호출(HTTP) step의 호스트가 `redis://`(`rediss://`)면 "Redis", MESSAGE step의 호스트가 `kafka://`면 "Kafka", 그 밖 MESSAGE는 "Message", 웹 호스트·호스트 없음·다른 종류는 step 종류 그대로(색 톤은 종류), 트레이스 외부 노드 배지는 호스트로 Redis·Kafka·External, 피호출 서비스가 `kafka:<topic>`인 호출 행은 "Kafka message to". 배지를 쓰는 곳(트랜잭션 타임라인·트리·외부 호출 표·step 패널·요약 step, 트레이스 외부·호출 행)이 같은 함수를 쓴다 | 단위 | F-A16, F-A24 |

### A.10 로그 수집 (F-S13, ADR-0010 C-280)

로그 수집·표준 출력 캡처·로그 구성 요소·로그 API·로그 화면(10 §6.9.1~6.9.3, 12 §3.10, 13 §3.6, 14 §4.20, 15 §9.18)의 시험이다. 에이전트 단위는 `./gradlew :agent:agent-core:test --tests '*LogCollectorTest' --tests '*LogMaskerTest' :agent:agent-instrumentation:logging:test :agent:agent-instrumentation:console:check`, 종단은 `./gradlew :agent:agent-testing:integrationTest --tests '*LogCollection*'`, 서버 단위는 `./gradlew :server:test --tests '*LogMaskingTest' --tests '*LogIngestServiceTest' --tests '*LogsServiceTest' --tests '*DeletionQueriesTest'`, 서버 통합은 `./gradlew :server:integrationTest --tests '*LogsIngestIT'`, UI는 `pnpm -C ui test src/features/logs`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-080a~c | (C-280 (4)) 에이전트 로그 마스킹(`LogMaskerTest`). a: 내장 규칙(이메일·휴대전화·주민번호·카드 Luhn·Bearer·JWT·`argos_` 토큰·비밀 키 `key=value`·JSON), b: 일반 텍스트 유지·멱등·null 안전·64 KiB 적대 입력 선형, c: IPv4는 `capture.remote-ip`, `logs.mask-keys`는 패턴이 아닌 키 이름 | 단위 | F-S13, SEC-30 |
| T-AG-080d~h | (C-280 (2)(3)) 수집기(`LogCollectorTest`). d: 기본 꺼짐·`logs.level`(DEBUG·TRACE 거부)·`logs.exclude-loggers`, e: `logs.max-per-second` + 버스트 1,000·거부 카운트, f: 앱 스레드는 참조만·링 가득 참 드롭 카운트, g: 에이전트 스레드 마스킹·tx·trace·span id·메시지 8 KiB·스택 64프레임·원인 3개·`truncated`, h: 배치 ≤ 1,000줄·로그 큐 가득 참이면 줄 수만큼 카운트 | 단위 | F-S13, D-13 |
| T-AG-080i~k | (C-280 (1)) 로깅 모듈(`LogCaptureTest`, Logback·Log4j 2·Log4j 1, 실제 tracer): i: 트랜잭션 안 WARN 줄 수집·밖은 id 없음, j: 게이트 밖 줄 없음, k: `logs.mdc-keys` 값 | 단위 | F-S13 |
| T-AG-080l | (C-280) 종단(`logging.LogCollectionTest`, shop 앱 + 릴리스 에이전트 + TLS FakeCollector): `/api/mdc-log` 줄이 마스킹된 `LogBatch` 레코드(메시지·로거·레벨·tx_id·trace_id·MDC `<email>`), 기본값이면 `SendLogs` 호출 0. Spring 없는 픽스처(Log4j 2·Log4j 1·reload4j, JDK 21)의 `/log` 줄이 그 로거·tx_id로 1번(콘솔 어펜더 중복 없음, T-AG-080q 겸함) | 통합 | F-S13 |
| T-AG-080m | (C-280 (11)) 표준 출력(`ConsoleCaptureTest`, JDK 8·17·21·25): 원래 스트림의 `println`이 `System.out` INFO 줄 1개(tx_id, 앱 출력 불변), `print` 줄 조립·`\r\n`, 다른 `PrintStream`·`logs.capture-stdout: false`·레벨 미달은 0 | 단위 | F-S13 |
| T-AG-080n | (C-280 (11)) 줄 버퍼 상한 8 KiB(20,000바이트 줄은 8 KiB 조각) | 단위 | F-S13 |
| T-AG-080o | (C-280 (11)) 스택 줄: `printStackTrace` 프레임·원인 줄은 이어짐 표시(`ConsoleCaptureTest`), 에이전트 스레드가 100 ms 안의 같은 스레드 줄을 결합·64프레임·원인 3개·스택 줄은 토큰 없음·다른 스레드는 결합 안 함(`LogCollectorTest`) | 단위 | F-S13 |
| T-AG-080p | (C-280 (11)) 중복 없음: 프레임워크 어펜더가 쓰는 동안 캡처 안 함(`ConsoleCaptureTest.appender`), Logback·Log4j 2 스트림 어펜더의 콘솔 쓰기를 다시 수집하지 않음(`LogCaptureTest.noDuplicateConsoleLine`) | 단위 | F-S13 |
| T-AG-080r | (C-280 (11) 정정) 종단(`logging.LogCollectionTest`): 기동 때 `logs.capture-stdout` 꺼짐이면 `System.out` 줄 수집 0(모듈 미설치), 원격 `logs.capture-stdout=true` → 적용·재변환 1클래스(`java.io.PrintStream`) → 그 뒤 `System.out` 줄이 tx_id와 함께 수집. premain 클래스 예산(T-NFR-30a)은 기본 설정에서 console 클래스 0 | 통합 | F-S13, N-30 |
| T-AG-080q | (C-280 (11)) 종단(`logging.LogCollectionTest`): `/api/mdc-log?console=true`의 `System.out`(INFO, `<email>`)·`System.err`(WARN) 줄과 `printStackTrace()` 한 레코드(스택 결합, `exception_class`), 모두 그 요청의 tx_id, Spring Boot 콘솔 어펜더가 쓴 프레임워크 줄은 1번만 | 통합 | F-S13 |
| T-SV-063a | (C-280 (4)) 서버 2차 마스킹(`LogMaskingTest`): 에이전트와 같은 내장 규칙, IPv4는 세션 IP 모드, 두 번 마스킹해도 같음 | 단위 | F-S13, SEC-30 |
| T-SV-063b~e | (C-280 (6)(10)) 로그 구성 요소(`LogIngestServiceTest`). b: 인스턴스(2배 용량)·앱 쿼터, c: 큐 가득 참 드롭 카운트, d: 라이터가 마스킹한 블록을 블록 토큰과 insert, e: 실패 insert는 같은 토큰으로 재시도해 한 번만 기록 | 단위 | F-S13, D-13 |
| T-SV-063f | (C-280 (9)) 개인정보 삭제 조건(`DeletionQueriesTest`): 토큰 하나인 user_id는 `hasToken`, 그 밖은 `position`, MDC 값, IP는 원문·마스킹 형태 | 단위 | SEC-33 |
| T-SV-063g | (C-280) 실서버(`LogsIngestIT`, 실제 PG·CH·gRPC TLS·FakeAgent): `SendLogs` → `logs` 행(서버 재마스킹), 검색(토큰·부분 문자열·레벨·로거)·막대·로거·트레이스 로그 API 값 = 보낸 줄, 다른 앱 범위 404 | 통합 | F-S13 |
| T-API-022a | (C-280 (7)) 로그 API 요청 규칙(`LogsServiceTest`): 검색어 ClickHouse 토큰 ≤ 8·구두점 분리, 레벨·방식·막대 간격 | 단위 | F-S13 |
| T-UI-087 | (C-280 (7)(10)) 로그 화면(`LogsPage.test.tsx`): URL 범위로 묻고 행·건수·레벨 막대, 필터 = API 필터, 행 상세(메시지·스택·MDC·트랜잭션 링크), 커서 다음 페이지, 빈 상태, 수집 텍스트는 텍스트로(XSS 시드 무력), 트랜잭션 로그 탭 | 단위 | F-S13, SEC-62 |

### A.11 gRPC 계측 (F-A37, ADR-0010 C-281 (3))

grpc 모듈(10 §6.16)과 agent-dist의 재배치 복원(`restoreAppLibraryReferences`·`checkAppLibraryReferences`)의 시험. 모듈 단위는 `:agent:agent-instrumentation:grpc:check`(`test` grpc-java 1.36.0 in-process, `testLatest` 1.85.1 in-process와 Netty, 둘 다 JDK 8), 종단은 `-Pagent.e2e=shop-grpc@21 --tests 'io.argos.agent.testing.grpc.*'`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-084a | (C-281 (3)) 클라이언트 단위(`GrpcClientTest`): 트랜잭션 안 blocking·future·async 단항 호출이 각각 외부 호출 step 하나(이름 `grpc://<authority>`, detail `demo.Greeter/SayHello`, 상태 200, `ext_count`), async는 gRPC 스레드에서 닫혀도 호출한 트랜잭션에, 서버가 받은 traceparent = 트랜잭션 trace·span. 트랜잭션 밖 호출은 step·헤더 없음(서버 트랜잭션은 새 트레이스), 빌더 하나로 채널 두 개를 만들어도 인터셉터 하나 | 단위 | F-A37 |
| T-AG-084b | (C-281 (3)) 클라이언트 실패 분류(`GrpcClientTest`): DEADLINE_EXCEEDED → TIMEOUT·504·detail에 코드, NOT_FOUND → OTHER·404, 연결 실패 아닌 UNAVAILABLE(in-process 이름 없음) → OTHER·503, 앱이 받는 상태는 그대로 | 단위 | F-A37 |
| T-AG-084c | (C-281 (3), C-142) 전파 규칙(`GrpcClientTest`): `propagation.exclude-hosts`면 헤더 없음(step은 기록), 앱의 traceparent 보존·연산에 덧붙임, `propagation.argos-state.hosts`면 `tracestate` `argos=` 엔트리 | 단위 | F-A37, F-A32 |
| T-AG-084d | (C-281 (3)) 스트리밍 클라이언트(`GrpcClientTest`): 서버 스트리밍 5개·클라이언트 스트리밍 3개가 각 step 하나, 스트림 끝에 닫히고 detail에 `(sent n, received m)` | 단위 | F-A37 |
| T-AG-084e | (C-281 (3)) 서버 트랜잭션 단위(`GrpcServerTest`): 호출 하나 = `kind=HTTP`, 서비스 이름 `GRPC /demo.Greeter/SayHello`(fix), 메서드 `GRPC`, 경로 `/demo.Greeter/SayHello`, 상태 200, 호출자 traceparent 채택(parent span = 호출 트랜잭션 span), 서버 스레드의 서비스 메서드에서 현재 트랜잭션. 서버·클라이언트 스트리밍은 각각 시작~종료 트랜잭션 하나 | 단위 | F-A37 |
| T-AG-084f | (C-281 (3)) 서버 상태 대응(`GrpcServerTest`, 표 전체는 T-AG-084g): NOT_FOUND 404·RESOURCE_EXHAUSTED 429는 상태만(오류 아님·에러 클래스·ERROR step 없음), UNAVAILABLE 503은 오류 + 에러 클래스 `grpc.<CODE>`·메시지 = description, 서비스 메서드 예외 → 500 `grpc.UNKNOWN`·예외 메시지·ERROR step, 실행 중 기한이 지나면 504 `grpc.DEADLINE_EXCEEDED`(메서드가 뒤에 OK로 닫아도) | 단위 | F-A37 |
| T-AG-084g | (C-281 (3)) 상태 표 단위(`GrpcStatusTest`): gRPC 코드 17개 전부의 HTTP 상태, 서버 오류·에러 클래스는 500 이상 6개(UNKNOWN·DEADLINE_EXCEEDED·UNIMPLEMENTED·INTERNAL·UNAVAILABLE·DATA_LOSS)만, 모르는 코드 500, authority 파서(host:port·[v6]:port·host·사용자 정보), 닫힌 step detail 형식 | 단위 | F-A37 |
| T-AG-084h | (C-281 (3)) 모듈 단위(`GrpcModuleTest`): id `grpc`·모듈 id 25·helper 7개 순서, witness, `ManagedChannelImplBuilder`·`ServerImplBuilder`의 `build()`만 일치(인터셉터 목록 필드가 없는 전달 빌더·in-process 빌더 불일치) | 단위 | F-A37 |
| T-AG-084i | (C-281 (3)) Netty 전송(`GrpcNettyTest`, `testLatest`만): loopback Netty에서 step 이름 `grpc://127.0.0.1:<port>`, 서버 트랜잭션이 호출 트랜잭션의 자식, 클라이언트 주소 기록. 거부된 연결(UNAVAILABLE + ConnectException) → CONNECT_FAIL·503 | 단위 | F-A37 |
| T-AG-084j | (C-281 (3)) 제외 규칙(`GrpcServerTest`): `instrumentation.ignore-paths`의 `/demo.Greeter/Say*`에 맞는 서버 호출은 트랜잭션 없음 | 단위 | F-A37, F-A23 |
| T-AG-084k | (C-281 (3)) 종단(`grpc.GrpcE2eTest`, shop-grpc 두 JVM + 릴리스 에이전트 + JVM마다 TLS FakeCollector, grpc-java 1.85.1·Netty 4.2, `-Pagent.e2e=shop-grpc@21`): A의 blocking·future·async 호출이 A의 외부 호출 step·통계 `grpc://127.0.0.1:<port>`, B의 `GRPC /demo.Greeter/SayHello` 트랜잭션이 같은 트레이스(parent span = A span, `incoming_trace`), 서버 스트리밍 5개는 step 하나(`(sent 1, received 5)`)·B 트랜잭션 하나, DEADLINE_EXCEEDED는 A TIMEOUT·504·B 504 `grpc.DEADLINE_EXCEEDED`, 거부된 연결은 CONNECT_FAIL step·통계, B에서 NOT_FOUND는 404·오류 아님, INTERNAL은 500 `grpc.INTERNAL` | 통합 | F-A37 |
| T-AG-084l | (C-281 (3)) 에이전트 자신의 gRPC 비계측(`grpc.GrpcE2eTest`): 두 JVM의 변환 목록에서 grpc 모듈 변환은 `io.grpc.internal.ManagedChannelImplBuilder`·`ServerImplBuilder`뿐, `io.argos.agent.shaded.` 클래스 변환 0, 수집기 세션의 트랜잭션·step 0 | 통합 | F-A37, F-A35 |
| T-AG-084m | (C-281 (3), C-23) 재배치 복원(`AppLibraryReferencesTest`, build-logic): 상수 풀 Utf8 재작성(길이 변경, 클래스 파일 유효), `io.grpc` 내부 이름·디스크립터·문자열만 복원(다른 셰이딩 패키지·비슷한 이름 그대로), `restoreAppLibraryReferences`가 모듈 클래스만 쓰고 `checkAppLibraryReferences`가 재배치 참조·복원 누락·모듈 없음을 거부. archTest B-4 예외는 `appLibraries`에 적힌 모듈만(`AgentBoundaryRulesTest`), 운영 레이아웃은 `grpc → io.grpc`뿐(`AgentArchitectureTest`). agent-dist `verifyAgentJar`의 `checkAppLibraryReferences`가 실제 jar 검사 | 단위 | F-A37, F-A31 |
| T-UI-091 | (C-281 (3)) gRPC 라벨(`features/transaction/model/stepLabel.test.ts`): 외부 호출 step의 호스트가 `grpc://`면 배지 "gRPC"(다른 종류·호스트 이름에 단어만 있으면 그대로), 트레이스 외부 노드 `grpc://` "gRPC", 피호출 서비스 `GRPC /…`인 호출 행 "gRPC call to"(대소문자 다른 이름·`GET /grpc/…`는 HTTP 호출) | 단위 | F-A37 |

### A.12 MongoDB·RabbitMQ 계측 (F-A37, ADR-0010 C-281 (1), (2))

mongodb·rabbitmq 모듈(10 §6.15)의 시험. 모듈 단위는 `:agent:agent-instrumentation:{mongodb,rabbitmq}:test`(하한, JDK 8)·`testModern`(상한, JDK 17), 종단은 `:agent:agent-testing:integrationTest -Pagent.e2e=shop-messaging@21 --tests '*MongoE2e*' --tests '*RabbitE2e*'`(다이제스트 고정 컨테이너, 한 번에 하나).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-083a~f | (C-281 (1)) MongoDB 모듈 단위(`MongoAdviceTest`·`MongoModuleTest`, 시험용 wire 프로토콜 서버 `FakeMongoServer`(OP_MSG·OP_QUERY), 동기 드라이버 4.0.6(`test`, JDK 8)·5.8.1(`testModern`, JDK 17), 실제 tracer). a: insert·find·ping이 `mongodb://127.0.0.1:<port>` 외부 호출(HTTP) step 3개, 연산 `insert orders`·`find orders`·`ping`, ext_count 3 / b: 문서·필터 값(센티널)이 step detail·사전 텍스트에 없음 / c: 서버 오류 응답 OTHER, 소켓 읽기 시간 초과 TIMEOUT, 닫힌 포트는 시간 초과된 서버 대기마다 `(server selection)` 실패 step(4.0.6 1개, 5.8.1 1~2개, 첫 시드 호스트, CONNECT_FAIL), 드라이버 예외는 앱에 그대로 / d: 두 번 `build()`·복사한 설정도 에이전트 리스너 하나, 앱 자신의 리스너는 유지되고 모든 명령을 받음 / e: 트랜잭션 밖·모듈 원격 끄기면 기록 없음 / f: 식별·helper·witness(4.0+ `internal.connection.Cluster`)·매처(빌더 `build()`와 `commandListeners` 필드, `BaseCluster`·`SingleServerCluster`의 `selectServer` 하나, 인터페이스 제외)·연산 텍스트(제어 문자·255자) | 단위 | F-A37 |
| T-AG-083g~l | (C-281 (2)) RabbitMQ 모듈 단위(`RabbitAdviceTest`·`RabbitModuleTest`, Spring AMQP 2.4.17·amqp-client 5.14.3(`test`, JDK 8)·4.1.2·5.31.0(`testModern`, JDK 17), 브로커 없음: 시험 채널(JDK 프록시)·거부 포트, 실제 tracer). g: `convertAndSend`가 `amqp://broker.internal:5671` MESSAGE step(연산 `(default)/shop.orders`·`shop.events/audit`, 이름 없는 송신은 템플릿 기본 exchange·routing key), 메시지에 트랜잭션의 traceparent, 트랜잭션 밖은 기록·헤더 없음 / h: `propagation.exclude-hosts`는 헤더 없음, 앱 traceparent 보존 + 연산에 덧붙임 / i: 연결이 거부된 송신은 연결 팩토리 호스트의 실패 step 하나(CONNECT_FAIL), `AmqpConnectException`은 앱에 그대로 / j: `MessageListener`·`ChannelAwareMessageListener` 호출 = MESSAGE 트랜잭션 `rabbitmq:<queue>`(fix, status 0, traceparent 채택), 위임 사슬은 하나, 예외는 error + 그대로, 다른 트랜잭션 안은 추가 없음 / k: 배치 리스너는 배치 하나(첫 메시지의 큐·traceparent) / l: 식별·witness·매처(`doSend`·`send` 각 하나, 어댑터의 `onMessage`·`onMessageBatch`, `RabbitTemplate`·인터페이스 제외)·연산·호스트 텍스트(역조회 없음)·연결 실패 판정 | 단위 | F-A37 |
| T-AG-083m~n | (C-281 (1)) MongoDB 종단(`messaging.MongoE2eTest`, shop-messaging + 릴리스 에이전트 + TLS FakeCollector, `mongo:8.0.17` 컨테이너 다이제스트 고정·512 MiB, Spring Data MongoDB·드라이버 5.5.2, `-Pagent.e2e=shop-messaging@21`). m: `/api/mongo/orders`의 insert·count·find가 `mongodb://host:port` step(`insert orders`·`aggregate orders`·`find orders`)과 외부 호출 통계 / n: 문서·필터 값 센티널 `ARGOS_SEED_MONGO_c281`이 수집기가 받은 바이트·사전·세션 메시지·에이전트 로그에 0 | 통합 | F-A37 |
| T-AG-083o~q | (C-281 (2)) RabbitMQ 종단(`messaging.RabbitE2eTest`, `rabbitmq:4.1.7-alpine` 컨테이너 다이제스트 고정·512 MiB, Spring AMQP 3.2.12, `-Pagent.e2e=shop-messaging@21`). o: `RabbitTemplate` 송신 MESSAGE step `(default)/shop.orders` → `@RabbitListener` 트랜잭션 `rabbitmq:shop.orders`가 같은 트레이스·부모 span = 송신 트랜잭션, 외부 호출 통계 / p: direct exchange `shop.events`·routing key `audit` → 일반 `MessageListener`의 `rabbitmq:shop.audit`가 같은 트레이스 / q: 배치 리스너 호출 수 = `rabbitmq:shop.orders.batch` 트랜잭션 수, 5건 수신 | 통합 | F-A37 |
| T-UI-090 | (C-281) step 배지·트레이스 라벨(`features/transaction/model/stepLabel.test.ts`): 외부 호출(HTTP) step의 `mongodb://`(`mongodb+srv://`) 호스트는 "MongoDB", MESSAGE step의 `amqp://`(`amqps://`) 호스트는 "RabbitMQ", 다른 종류·이름만 든 호스트는 종류 그대로, 트레이스 외부 노드 MongoDB·RabbitMQ, 피호출 서비스 `rabbitmq:<queue>`는 "RabbitMQ message to" | 단위 | F-A37 |

### A.13 GC 이벤트·JVM 비정상 종료 로그 (F-A38, ADR-0010 C-282 (1), (2))

GC 이벤트(10 §11.2, 11 §4.3, 12 §3.5, 13 §3.7, 14 §4.10, 15 §9.8)와 비정상 종료 로그(10 §12.3, 11 §4.2, 12 §4.5, 13 §12, 16 §8.3)의 시험이다. 에이전트 단위는 `./gradlew :agent:agent-core:test --tests '*GcEventsTest*' --tests '*CrashLogTest*'`, 종단은 `./gradlew :agent:agent-testing:integrationTest --tests '*PostmortemE2eTest*'`(기본 shop-boot3@21, 크래시 검색 60초 대기 포함 약 2분), 서버는 `./gradlew :server:test --tests '*PostmortemLimitsTest*' --tests '*JvmCrashesProviderTest*'`와 `./gradlew :server:integrationTest --tests 'io.argos.server.crash.*'`, UI는 `corepack pnpm vitest run src/features/instances/metrics/GcEventsPanel.test.tsx src/features/instances/crashes/CrashesTab.test.tsx`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-085a | (C-282 (1)) 실행 중인 JDK의 `System.gc()` → JMX 알림 → `GcEvent` 하나(`GcEventsTest`): D-25 라벨이 `GcNameMapper`와 같음, 원인 `System.gc()`, 시작 시각, 힙 전후, 힙 풀 1~4개(전 used 내림차순, 합 ≤ 힙 전) | 단위 | F-A38, D-25 |
| T-AG-085b | (C-282 (1)) 알림 → 이벤트 대응: 힙 합계는 힙 풀만(Metaspace 제외), 상위 4개 풀, major = action의 major 또는 `gc_type=old`, cycle 빈은 pause 아님 | 단위 | F-A38, D-25 |
| T-AG-085c | (C-282 (1)) 알림 큐 상한 512: 넘치면 버리고 셈(막지 않음), 꺼지면 큐를 비우고 보내지 않음 | 단위 | F-A38, D-13 |
| T-AG-085d | (C-282 (1)) 분당 120개 상한(`GcEventSelector`): major·1초 이상 정지가 먼저, 나머지는 긴 것부터 분의 남은 몫 ÷ 남은 수집 횟수, 분 초반 폭주 뒤에도 30초의 major 통과, 분 합계 ≤ 120, 새 분은 다시 시작 | 단위 | F-A38, D-13 |
| T-AG-085e | (C-282 (1)) 상한을 넘은 이벤트가 `argos_agent_gc_events_dropped_total`에 더해짐 | 단위 | F-A38, D-13 |
| T-AG-085f | (C-282 (1)) `MetricCollector`: 첫 수집에 리스너 설치, 그 주기 이벤트가 `MetricBatch.gc_events`로, 드롭 카운터 시리즈, `metrics.gc-events.enabled=false`면 설치·전송 없음 | 단위 | F-A38 |
| T-AG-085g | (C-282 (2)) JDK 17 hs_err 허용 구획(`CrashLogTest`): 머리·Command Line·Host·Time·현재 스레드·Native/Java frames·siginfo·Heap·VM Arguments·OS·CPU·Memory·vm_info만, 레지스터·스택 상단·명령어·환경 변수·동적 라이브러리·이벤트 로그·스레드 목록·전역 플래그·시그널·meminfo·cpuinfo의 센티널 0, VM 인수·java_command·대시 없는 `key=value`의 비밀 키 마스킹, 충돌 시각 | 단위 | F-A38, SEC-20 |
| T-AG-085h | (C-282 (2)) JDK 8(Windows) hs_err: 같은 허용·마스킹, 영역 없는 `time:`은 JVM 시간대 | 단위 | F-A38, SEC-20 |
| T-AG-085i | (C-282 (2)) 상한: 본문 256 KiB(`truncated`), 줄 4,096자, 모르는 구획 버림, 읽을 수 없는 시각은 0 | 단위 | F-A38 |
| T-AG-085j | (C-282 (2)) 검색: 작업 디렉터리·tmpdir·`-XX:ErrorFile`(%p)·설정 경로, 현재 pid 제외, 7일 초과 제외, 심볼릭 링크 제외(만들 수 있는 OS), 최신 5개, 크기·수정 시각·pid, 원본 유지 | 단위 | F-A38 |
| T-AG-085k | (C-282 (2)) 작업: 시작 60초 뒤 한 번 검색(꺼져 있으면 기다림), 세션이 있을 때 한 번씩 전송, 30분 뒤 포기 | 단위 | F-A38 |
| T-AG-085l | (C-282 (1), (2)) 종단(`metric.PostmortemE2eTest`, shop 앱 + 릴리스 에이전트 + TLS FakeCollector): `GC_RUN` 뒤 `System.gc()` 원인 `GcEvent`, 작업 디렉터리에 미리 둔 hs_err가 약 60초 뒤 `CrashReport` 한 번(허용 구획만, 센티널 0, 원본 유지) | 통합 | F-A38, SEC-20 |
| T-SV-068a | (C-282 (1)) 수신 상한(`PostmortemLimitsTest`): `gc_events` 1,000·풀 4·이름 64 B·원인 128 B | 단위 | F-A38, SEC-11 |
| T-SV-068b | (C-282 (2)) `CrashReport` 상한: 본문 256 KiB·요약 1 KiB·이름 256 B, 디렉터리가 든 이름은 형식 오류 | 단위 | F-A38, SEC-11 |
| T-SV-068c | (C-282 (1)) 실서버(`crash.PostmortemIT`, 실제 PG·CH·gRPC TLS·FakeAgent): `MetricBatch.gc_events` → `gc_events` → `GET /instances/{id}/gc-events` 필드·최신순·회수량·풀·요약 합계·`min_ms`, 7일 넘는 범위 400 | 통합 | F-A38 |
| T-SV-068d | (C-282 (2)) 실서버: `CrashReport` → `crash_reports` 한 행(재전송은 같은 행), PG 텍스트·봉투에 센티널 0(봉투 암호화), `events` `crash`가 충돌 시각에, `jvm_crashes` 수 | 통합 | F-A38, SEC-22 |
| T-SV-068e | (C-282 (2)) 보존: 수신 후 90일 지난 보고 삭제 | 통합 | F-A38 |
| T-SV-068f | (C-282 (2)) 알림 지표 `jvm_crashes`(`JvmCrashesProviderTest`): 앱·인스턴스 창 수, 0은 값, 실패는 no data, 10초 캐시. 템플릿 `jvm_crash`는 manual(`DefaultTemplatesTest`, 권장 적용에서 빠짐: `AlertTemplatesIT`) | 단위 | F-A38, F-S24 |
| T-API-024a | (C-282 (2)) 권한(`crash.PostmortemIT`): 목록 viewer, 본문 viewer 403·운영자 200(복호화)·`SENSITIVE_VIEW` `crash_report` 감사, 없는 id 404. 앱 범위는 `AppScopeSweepContractTest`가 새 경로 3개를 자동 포함 | 통합 | F-A38, SEC-21 |
| T-UI-092a | (C-282 (1)) GC 표식(`GcEventsPanel.test.tsx`): major·1초 이상 정지만, 긴 정지는 위험 색, 최대 200개 긴 것부터 | 단위 | F-A38 |
| T-UI-092b | (C-282 (1)) GC 이벤트 표: 요약 줄, 행, 1초 이상 정지 강조·배지, 수집된 원인은 텍스트, '긴 정지만' 스위치 | 단위 | F-A38, SEC-61 |
| T-UI-092c | (C-282 (2)) 비정상 종료 탭(`CrashesTab.test.tsx`): viewer는 목록만(본문 요청 0), 운영자는 본문 CodeBlock(수집된 `<script>`는 텍스트), 다른 보고 선택, 빈 상태 | 단위 | F-A38, SEC-61 |
| T-UI-092d | (C-282 (2)) 크래시 이벤트는 그 인스턴스의 위험 색 차트 표식(`instanceMarkers`) | 단위 | F-A38 |

### A.14 힙 덤프 (F-A39, ADR-0010 C-282 (3), SEC-94)

`HEAP_DUMP` 명령·`UploadArtifact`·암호화 저장·내려받기의 시험. 에이전트 단위는 `:agent:agent-core:test --tests '*HeapDumpCommandTest*' --tests '*RemoteConfigContractTest*'`, 전송 통합은 `:agent:agent-core:integrationTest --tests '*ArtifactUploadIntegrationTest*'`, 종단은 `:agent:agent-testing:integrationTest --tests '*HeapDumpE2eTest*'`(shop-boot3, JDK 21, 약 2분), 서버는 `:server:integrationTest --tests '*HeapDumpIT'`·`:server:securityTest --tests '*HeapDumpSecurityTest'`, UI는 `HeapDumpPanel.test.tsx`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-086a | (C-282 (3)) 기본 꺼짐(`HeapDumpCommandTest`): `diagnostics.heap-dump.enabled` 기본 false, 명령은 `REJECTED disabled: … diagnostics.heap-dump.enabled …`, 두 번 연속 거부(쿨다운 시작 안 함), 덤프·업로드 0 | 단위 | F-A39, SEC-94 |
| T-AG-086b | (C-282 (3)) 원격으로 켤 수 없음(`RemoteConfigContractTest`): 다섯 키 모두 기본 allow 밖·Remote `-`, 로컬 allow가 `**`·`diagnostics.**`·`diagnostics.heap-dump.*`여도 `immutable`(`argos.` 접두 포함), 없는 하위 키도 불변 | 단위 | SEC-94, SEC-23 |
| T-AG-086c | (C-282 (3)) 거부(`HeapDumpCommandTest`): HotSpot 아님 `unsupported`, 여유 공간 < 사용 힙 × 1.5 `insufficient_space`(슬롯 해제), 전송 없음 `unsupported`, 덤프 0 | 단위 | F-A39 |
| T-AG-086e | (C-282 (3)) 스트리머(`HeapDumpCommandTest`): gzip `ArtifactData` ≤ 1 MiB·진행 오프셋·SHA-256·gunzip 원문 일치, 8 MiB/s 상한 페이싱(가상 시계), 흐름 제어가 멈추면 끝없이 기다리지 않음 | 단위 | F-A39 |
| T-AG-086g | (C-282 (3)) 작업(`HeapDumpCommandTest`): 즉시 `OK dumping`, `argos-artifact` 스레드, 0700 디렉터리의 `argos-heap-<id>.hprof`, 헤더·데이터·`COMPLETE` 트레일러, 확인 뒤 로컬 파일 삭제, `keep-local`은 남기고 경로 보고, 서버 거부·덤프 실패는 삭제(`FAILED` 트레일러), `max-bytes` 초과는 `TOO_LARGE`·경로·파일 유지 | 단위 | F-A39, SEC-94 |
| T-AG-086h | (C-282 (3)) 에이전트 쿨다운 1,800초, 핸들러 설치 | 단위 | F-A39, SEC-24 |
| T-AG-086i | (C-282 (3)) 실제 HotSpot 덤프(`HeapDumpCommandTest`, 테스트 JVM): 올린 gzip을 풀면 `JAVA PROFILE 1.0.2`, 로컬 파일 없음 | 단위 | F-A39 |
| T-AG-086j | (C-282 (3)) 종단(`command.HeapDumpE2eTest`, shop-boot3 `-Xmx256m` + 릴리스 에이전트 + TLS FakeCollector, 로컬 설정으로 켬, 2 MiB/s): `OK dumping` → 유효한 gzip HPROF(헤더·앱 힙의 센티널), 메시지 ≤ 1 MiB, 속도 상한, 업로드 중 트랜잭션 배치 계속 도착, 로컬 파일 삭제 | 통합 | F-A39 |
| T-AG-086k | (C-282 (3)) 전송(`ArtifactUploadIntegrationTest`, 실제 grpc-netty): 24 MiB 비압축 데이터를 8 MiB/s로 올리는 동안 같은 연결의 트랜잭션 배치가 모두 1초 안에 응답, 서버가 전부 받음·세션 메타데이터 | 통합 | F-A39 |
| T-SV-069a | (C-282 (3)) 왕복(`HeapDumpIT`, 실제 PG·gRPC TLS·FakeAgent): 관리자 요청 → `dumping` → 업로드 → `available`, 저장 파일에 센티널·HPROF·gzip 매직 없음, 크기 = 세그먼트 암호문 크기, `key_enc`는 `v1:` 봉투, 0700·0600, 내려받기 = 올린 바이트(센티널은 gunzip 뒤에만)·`application/gzip`·attachment·no-store, 감사 REQUESTED·DOWNLOADED·DELETED, 삭제 뒤 파일·키 없음·409 | 통합 | F-A39, SEC-94 |
| T-SV-069b | (C-282 (3)) 업로드 거부(`HeapDumpIT`): 대기 명령 없음·다른 인스턴스의 명령·같은 명령 두 번은 `FAILED_PRECONDITION`, 1 MiB 넘는 메시지·트레일러 SHA-256 불일치는 `INVALID_ARGUMENT`·`invalid_upload`, 디스크에 남는 것 없음 | 통합 | SEC-94 |
| T-SV-069c | (C-282 (3)) 저장 상한(`HeapDumpIT`, 상한 4 MiB): 넘는 업로드 `RESOURCE_EXHAUSTED`·`storage_full`, 상한에 닿으면 요청 409 `storage_full`, 삭제하면 다시 202 | 통합 | F-A39 |
| T-SV-069d | (C-282 (3)) 보존(`HeapDumpIT`, 시계 이동): 7일 뒤 `expired`(파일·키 삭제), 업로드 없는 요청 15분 뒤 `no_upload`, `TOO_LARGE` 트레일러는 `too_large`와 에이전트 경로 | 통합 | F-A39, SEC-94 |
| T-SV-069e | (C-282 (3)) 에이전트 거부(`HeapDumpIT`): `REJECTED disabled: …` → 명령 `disabled`·힙 덤프 `failed disabled`, 쿨다운 없음 | 통합 | F-A39 |
| T-SEC-94a | (C-282 (3)) 요청 권한(`HeapDumpSecurityTest`, 실제 로그인 세션): viewer·operator 403·미전달·COMMAND_REJECTED forbidden, 관리자 202·HEAP_DUMP_REQUESTED | 보안 | SEC-94, SEC-21 |
| T-SEC-94b | (C-282 (3)) 업로드는 그 인스턴스 세션만: 다른 앱 토큰의 세션 `FAILED_PRECONDITION`, 남의 세션 id `PERMISSION_DENIED`, 토큰 없음 `UNAUTHENTICATED`, 자기 세션은 저장되고 파일에 센티널 0 | 보안 | SEC-94, SEC-01 |
| T-SEC-94c | (C-282 (3)) API 권한: viewer·operator는 목록·조회·내려받기·삭제 403, 관리자 200·no-store·nosniff·attachment·HEAP_DUMP_DOWNLOADED, 없는 id 404, UUIDv4 아님 400 | 보안 | SEC-94 |
| T-SEC-94d | (C-282 (3)) 키 교체: `SecretsRekeyService`가 `heap_dumps.key_enc`를 새 kid로 다시 감싸고(파일 불변) 새 키만 가진 서버가 같은 바이트를 내려줌 | 보안 | SEC-94, SEC-52 |
| T-SV-069f | (C-282 (3)) 세그먼트 암호화(`SegmentedAeadTest`): 0·1바이트·세그먼트 경계·여러 세그먼트 왕복, 크기 = 헤더 + 평문 + 세그먼트당 태그, 파일에 평문(센티널) 없음, 바이트 변경·세그먼트 제거·순서 바꿈·잘라냄·다른 산출물 id·다른 키는 인증 실패 | 단위 | SEC-94 |
| T-API-025a~c | (C-282 (3)) API 표현(`HeapDumpApiTest`): a 진행률은 uploading일 때만 0~1로 자름, b `heap_dump`는 관리자·서버 쿨다운 30분·CommandType 13, c 내려받기 파일 이름은 인스턴스 이름을 `[A-Za-z0-9._-]` ≤ 64자로 줄임(경로·따옴표·마크업 없음) | 단위 | F-A39, SEC-94 |
| T-UI-093 | (C-282 (3)) 힙 덤프 패널 묶음(`HeapDumpPanel.test.tsx`, 아래 a~f) | 컴포넌트 | F-A39 |
| T-UI-094a | (C-283 (3)·(4)) 글자·줄 높이·밀도 토큰(`styles/tokens.test.ts`, 표 머리 12px 폭 추정 `components/DataTable.test.tsx`): 크기 토큰 최소 12px·본문 14px·오름차순, 줄 높이 px 단계 ≥ 1.4·비율 본문 ≥ 1.5·한글 ≥ 1.5·표 ≥ 1.4, 행 높이(32/24/20)가 그 글자를 1.4로 담음, 캔버스 글꼴 `canvasFont` 12px, `src/**/*.css` 전수에 12px 미만 `font-size` 0, Ant Design 테마 본문 14·작게 13·컨트롤 32px | 단위 | F-U16 |
| T-UI-094b | (C-283 (3)) 잘린 값 전체 보기(`components/TruncationPeek.test.tsx`): 잘린 SafeText에 마우스를 400ms 올리거나 그것 하나를 담은 링크에 키보드 초점 → 전체 값 카드(이름 "Full value", 고정폭 유지)와 복사, 맞는 글자·`peek={false}`는 열지 않음, Esc·페이지 스크롤로 닫힘(카드 안 스크롤은 유지), XSS 페이로드는 카드에서도 텍스트, 수집 값에 `title` 속성 없음(`SafeComponents.test.tsx`) | 컴포넌트 | F-U16, SEC-61 |
| T-UI-095a | (C-283 (3), 가독성 감사 X-01) 인스턴스 이름의 구별 꼬리 유지(`components/InstanceName.test.tsx`): `utils/instanceName` 분할(쿠버네티스 파드 이름·`host:port`는 마지막 조각(숫자가 있거나 5자인 조각만, `api` 같은 낱말은 이름의 일부) + 포트, IPv4는 마지막 옥텟, 점 있는 DNS 이름은 앞부분이 구별되므로 포트만), 앞 + 꼬리 = 이름, 앞부분이 잘리면 TruncationPeek가 전체 이름, 꼬리 없는 이름·null은 SafeText, XSS 페이로드는 텍스트, `title` 없음 | 컴포넌트 | F-U16, SEC-60 |
| T-UI-095b | (C-283 (3), X-02) 차트 묶음당 이벤트 표식 범례 한 번(`charts/TimeSeriesChart.test.tsx`): `markerLegend="none"`인 차트는 표식만 그리고 범례 항목 없음, `ChartMarkerLegend`는 범위 안 종류마다 1개(개수 포함, 이름 "Events in these charts"), 범위 안 표식이 없으면 그리지 않음 | 컴포넌트 | F-U16 |
| T-UI-095c | (C-283 (3), A-04·S-01) 알림 요약 행(`components/AlertSummaryRow.test.tsx`): 상태·규칙 이름·시각이 머리(좁은 행은 규칙 이름이 자기 줄, 440px 이상은 한 줄: 컨테이너 쿼리), 앱·대상·값은 아래 줄 전체 폭, 시각은 그 줄에 없음 | 컴포넌트 | F-U09 |
| T-UI-095d | (C-283, A-03) 대시보드 머리 상태 = 전체 현황 상태(`features/dashboard/DashboardPage.test.tsx`): `GET /apps/{id}/instances`의 보관 안 된 인스턴스 최악 상태와 UP·WARN 대수(GET /overview 규칙), 목록 실패면 대시보드 인스턴스로 대체, 정상이 아닌 인스턴스가 있으면 "인스턴스 N/M 정상"이 버튼이고 누르면 첫 DOWN·STALE 인스턴스 타일에 초점 | 컴포넌트 | F-U01, F-U16 |
| T-UI-095e | (C-283 (3), X-04) 표 셀의 값과 증감(`components/ValueWithDelta.test.tsx`): 증감은 값 뒤 고정 64px 칸(`DELTA_SLOT_PX`), 증감 없는 행도 같은 칸이라 값이 오른쪽 정렬로 맞음 | 컴포넌트 | F-U16 |
| T-UI-095f | (C-283, X-07) 트레이스 화면의 주 동작(`features/trace/TracePage.test.tsx`): 주 버튼 1개(로그 열기), JSON 내보내기·다시 조회는 "더 보기" 메뉴, 트레이스 ID 바로 뒤 복사 버튼(이름 "Copy trace ID", 결과는 live 영역) | 컴포넌트 | F-U16 |
| T-UI-095g | (C-283, A-11) XLog 로그 축 제안(`features/xlog/logAxisHint.test.ts`): 점 200개 이상이고 가장 느린 점 ≥ 중앙값 × 100이면 제안, 좁은 분포·적은 점은 제안 없음, 링 버퍼가 돈 뒤에도 논리 순서로 읽음 | 단위 | F-U02 |
| T-UI-095h | (C-283 (3)·(4), A-01·A-02) 전체 현황 타일과 표(`features/overview/OverviewPage.test.tsx`): 타일 첫 줄에 상태 알약과 가장 심각한 발생 중 알림 배지 1개(두 개수는 `data-*`·보조 기술 글), 이름은 자기 줄(배지 없음), "N대 정상 아님"은 일부만 정상일 때만, 값은 숫자 + 작은 단위; 표 상태는 약어("Not resp.")와 보조 기술용 전체 이름, 배포 칸은 짧은 시각 먼저 | 컴포넌트 | F-U16 |
| T-UI-096a | (C-283, 가독성 감사 S-06·X-02) 통계 목록의 앱 추이 접기(`features/stats/services/ServicesPage.test.tsx`): 기본은 머리만(차트 없음, `aria-expanded=false`) → "Show charts"로 펼침·접기, 선택은 `argos.ui.statsTrend`(open/closed)에 남음, 펼치면 세 차트의 이벤트 표식 범례가 차트 위 한 곳에만(종류마다 1개), 대시보드 요청은 머리 지표와 공유해 1번 | 컴포넌트 | F-U05, F-U16 |
| T-UI-096b | (C-283 (3), S-01·S-09) 알림 이력 활성 알림(`features/alerts/history/AlertHistoryPage.test.tsx`, `model.test.ts`): 행은 공용 알림 행(규칙 이름 전체가 자기 텍스트, 행은 알림 위치 딥링크), Acknowledge는 링크 밖 자기 칸, 값 없는 규칙은 값 칸 없음(대시 아님), 앱 전체 규칙은 대상 없음; 채널 상태는 실패 채널 먼저(연속 실패 많은 순), 상대 시각 + 정확한 시각(UTC 오프셋) 툴팁, 실패 없는 채널은 "last failure" 없음 | 컴포넌트·단위 | F-U10 |
| T-UI-096c | (C-283, S-04·S-05, 기능 UX) 로그 화면(`features/logs/LogsPage.test.tsx`): 레벨 토글은 `aria-pressed`와 범위의 줄 수(천 단위 구분), 누르면 URL `levels=`(마지막 레벨은 끌 수 없음), 검색어는 제출 시 URL `q=`, 필터 지우기는 URL 키와 입력 모두 비움; 필터가 든 링크(`levels`·`q`·`match`·`logger`)는 그 조건으로 요청하고 폼을 채움, 시간대 줄; 막대 클릭은 그 버킷(최소 1분)으로 절대 범위, "Lines per 2m" | 컴포넌트 | F-S13 |
| T-UI-096d | (C-283, 기능 UX) 에러 그룹 → 로그(`features/stats/errors/ErrorDetailPage.test.tsx`): "Error logs" 링크가 같은 범위의 `/apps/:id/logs?levels=ERROR&q=<단순 클래스 이름>`, 예외 클래스 복사 버튼 | 컴포넌트 | F-U07, F-S13 |
| T-UI-096e | (C-283, S-12) 검색 빈 결과의 다음 행동(`features/search/SearchPage.test.tsx`): 텍스트 검색이 비면 "사용자 ID로 찾기"·"요청 ID로 찾기" 버튼, 누르면 URL `type=user` | 컴포넌트 | F-U14 |
| T-UI-096f | (C-283, X-07) 알림 규칙 편집 주 동작(`features/alerts/rules/AlertRuleEditorPage.test.tsx`): 머리의 주 버튼은 저장 하나, 저장된 규칙은 켜기/끄기만 보이고 복제·템플릿·삭제는 "⋯" 메뉴(삭제는 확인 뒤) | 컴포넌트 | F-U09 |
| T-UI-096g | (C-283 (3), S-08) 리포트 단위(`features/reports/model.test.ts`): 수집 중단은 분·시간("14m", "1h 5m"), 없음은 "0m"(응답 시간 형식 "0ms" 아님), 일간 추이 눈금은 단위 있는 시각("00:00", "12:00") | 단위 | F-S12 |
| T-UI-096h | (C-283 (4), X-09) 알림 이력 상태 전이 표 폭(`features/alerts/history/eventColumns.test.ts`): 하루 안 범위에서 DataTable 열 트랙 최소 폭(고정 폭·머리 최소 폭·시각 열 시간대 포함) + 표 가장자리 32px ≤ 1366 카드 1,132px(en·ko), 필수 10항목 9열 + 동작 열 유지 | 단위 | F-U10 |
| T-UI-096i | (C-283, X-06) 통계·알림·리포트 시각 열 머리의 시간대(`features/reports/ReportsPage.test.tsx`, `features/stats/errors/ErrorsPage.test.tsx`, `features/alerts/channels/AlertChannelsPage.test.tsx`, `features/alerts/history/AlertHistoryPage.test.tsx` T-UI-004): 절대 시각 열(리포트 생성, 예약 다음 전송, 알림 이력 시각)은 머리에 시간대, 상대 시각 열(에러 최근·최초 발생, 채널 최근 성공)과 예약의 보내는 시각(예약 자체 시간대)은 없음, 채널 상대 시각의 툴팁은 UTC 오프셋이 붙은 정확한 시각 | 컴포넌트 | F-U16 |
| T-UI-097a | (C-283, 가독성 감사 X-06) 짧은 시간대 표기(`utils/format.test.ts`): 브라우저 시간대의 UTC 오프셋을 `UTC+9`·`UTC+5:30`·`UTC−3:30`·`UTC−5`·`UTC`로(분이 0이면 생략, 음수는 유니코드 마이너스) | 단위 | F-U13 |
| T-UI-097b | (C-283, X-06) 시각 열 머리의 시간대(`components/DataTable.test.tsx`): `kind: 'datetime'` 열과 `timeZone: true` 열의 머리가 "Time UTC+9"(머리 글자 말줄임 밖, 잘리지 않음), 숫자 열에는 없음, 셀은 시간대 없는 표 시각 그대로, 머리 최소 폭이 시간대 글자를 셈 | 컴포넌트 | F-U16 |
| T-UI-097c | (C-283, X-06) 시간 범위 선택기의 시간대(`components/controls.test.tsx`): 상대 범위는 단추에 시각이 없어 시간대도 없고, 펼침 맨 위에 해석된 범위와 시간대("11-14 09:45:00 – 10:00:00 UTC+9"), 절대 범위는 단추의 시각 뒤에 `UTC+9` | 컴포넌트 | F-U13 |
| T-UI-097d | (C-283 (3), X-08) 선택 상자의 `title`(`components/selects.test.tsx`): 상단 바 앱·환경 선택과 공용 `Select`(문자열 라벨 포함)가 닫힘·열림 어느 때도 앱·환경·호스트 이름을 `title` 속성에 넣지 않음(옵션 `title`은 빈 값, 환경 묶음은 `title` 없음), 이름은 텍스트로 보임; T-UI-005 XSS 시험도 같은 규칙으로 | 컴포넌트 | F-U14, SEC-61 |
| T-UI-097e | (C-283, O-02) 감사 작업 이름 번역(`features/admin/audit/labels.test.ts`): 서버 커밋본 카탈로그(`audit-catalog.txt` [catalog])의 모든 이벤트에 en·ko 라벨이 있고 코드 그대로가 아님(APP_ACCESS_CHANGED 추가) | 단위 | SEC-80 |
| T-UI-097f | (C-283, O-03) 왼쪽 메뉴 묶음 접기(`routes/shell.test.tsx`): 첫 묶음 외 모든 묶음이 접힘 단추, 기본은 알림·관리만 접힘, 지금 화면의 묶음은 항상 펼침(그 화면에서 접은 것은 경로가 바뀔 때까지), 다른 묶음의 선택은 `argos.ui.sidebar.groups`에 남음, 긴 이름은 짧은 메뉴 라벨(`shell:menuLabel.*`) | 컴포넌트 | F-U14 |
| T-UI-097g | (C-283, O-01) 인스턴스 머리(`features/instances/header/InstanceHeader.test.tsx`): 상태 옆 알약(구버전·시간 오차·유실·비활성 모듈, 용어집 용어), 주의가 필요한 사실 값 표시(`instance-header__item--warn`), "마지막 비정상 종료"(상대 시각, 누르면 비정상 종료 탭, 없으면 "없음") | 컴포넌트 | F-U08 |
| T-UI-097h | (C-283, O-04) 인스턴스 지표 범례 값(`features/instances/metrics/panels.test.ts`): 모든 패널 정의가 `legendValues`, 한도 없는 패널도 선마다 마지막 값과 팔레트 색, 힙·네트워크(초당 값) 범례 값 | 단위 | F-U08 |
| T-UI-097i | (C-283, O-06) 명령 묶음(`features/instances/commands/CommandsTab.test.tsx`): 관리자는 "JVM 조회"(스레드 덤프·단일 스택·자가 진단·로드된 클래스·환경 덤프)와 "JVM 변경·부하"(설정 다시 읽기·힙 히스토그램·GC 실행) 두 묶음(이름·결과 설명), 운영자는 조회 묶음만 | 컴포넌트 | F-U05, SEC-21 |
| T-UI-097j | (C-283, O-05) 설치 마법사 단계 표시(`features/auth/auth.test.tsx`): 단계마다 done·current·todo, 지난 단계는 보조 기술용 "(done)", 현재 단계 `aria-current="step"` | 컴포넌트 | F-U14, SEC-47 |
| T-UI-097k | (C-283, 기능 UX) 인스턴스 상태 띠(`features/instances/metrics/health.test.ts`): 힙 마지막 값/최대(85%·95% 주의·위험), GC 정지는 GC 이벤트 요약(1초 이상 정지 있으면 주의) 없으면 정지 카운터 합, 스레드 live/peak, 프로세스 CPU(80%·95%), 가장 바쁜 풀(대기 먼저, 다음 사용률; 대기+90%면 위험), 보고 안 된 값은 null(D-23) | 단위 | F-U08, D-23 |
| T-UI-093a~f | (C-282 (3)) 힙 덤프 패널(`HeapDumpPanel.test.tsx`): a 관리자만(운영자는 패널·목록 호출 없음) / b 확인 창의 멈춤·크기·비밀 경고 뒤 `heap_dump` 요청 / c 진행률·내려받기 링크·`disabled` 사유와 켜는 방법 / d 너무 큰 덤프의 경로는 텍스트만(title·HTML 없음) / e 삭제 확인 뒤 DELETE, 쿨다운 동안 버튼 비활성 / f 저장 공간 가득 참 | 컴포넌트 | F-A39, SEC-94, SEC-61 |
| T-SV-070a | (C-284 (1)·(7)) 조직 관리(`TeamsIT`, 실제 PG·CH·로그인 세션): 생성 201(설명 공백 정리), 대소문자만 다른 이름 409 `already_exists`, 빈·65자 이름·257자 설명 400, 이름 변경·설명 지우기, 상세의 구성원(`app_scope`)·담당 서비스(앱·그룹), 목록의 구성원·서비스 수, 잘못된 구성원 id·없는 사용자·없는 앱·65자 그룹 400, 없는 조직 404, 운영자 403, 감사 `TEAM_CREATED`·`TEAM_UPDATED`·`TEAM_MEMBERS_CHANGED`·`TEAM_APPS_CHANGED`·`TEAM_DELETED` before/after | 통합 | SEC-95, SEC-80, F-S05 |
| T-SV-070b | (C-284 (2)) 조직을 통한 범위(`TeamsIT`): 부여 없는 `listed` 조회자는 앱 404 → 담당 앱이 있는 조직에 넣으면 이전 세션 401 `session_revoked`, 새 로그인에서 담당 앱 200·다른 앱 404·앱 목록·`/auth/me`에 담당 앱, 관리 목록은 개인 부여 없음 + `team_ids`; 담당 서비스 추가·탈퇴·조직 삭제마다 세션 폐기(`role_changed`)와 새 범위 | 통합 | SEC-95, SEC-50 |
| T-SV-070c | (C-284 (2)) 그룹 담당과 불필요한 폐기 없음(`TeamsIT`): 그룹 담당은 나중에 그 그룹에 든 앱도 포함, `all` 구성원과 이미 개인 부여로 가진 앱을 담당으로 받은 구성원은 세션 유지 | 통합 | SEC-95 |
| T-SV-070d | (C-284 (2)·(6)) `AppAccessPolicy.canUserSeeApp`(`TeamsIT`): `all`·관리자 true, `listed`는 개인 부여 또는 조직 담당(그룹은 호출 시점), 탈퇴 즉시 false, 비활성·삭제·모르는 사용자 false | 통합 | SEC-95, SEC-96 |
| T-SV-070e | (C-284 (3)) 조직 필터(`TeamsIT`): `GET /teams`(`mine`·구성원 수·볼 수 있는 `app_ids`만, 외부 `listed` 사용자에게는 빈 목록), `team=<id>\|mine`이 `/apps`·`/overview`·`/overview/alerts`·`/alerts/events`·`/reports`를 그 조직 앱으로 좁힘(교집합, 조직 없는 `mine`은 빈 결과), 모르는 조직·잘못된 값 400 `filter_invalid` | 통합 | SEC-95 |
| T-SV-070f | (C-284 (1)·(4)) 사용자 이메일과 조직(`TeamsIT`): 만들기·수정의 `email`·`team_ids`(형식 오류·잘못된·없는 조직 400), 빈 값으로 지우기, `USER_EMAIL_CHANGED`는 `email_set`만(감사 어디에도 주소 없음), `/account/email` 조회·현재 비밀번호 틀림 422·없음 400·형식 오류 400·성공 200(세션 유지)·비우기, 실패도 감사, 사용자 삭제는 소속 행 삭제 | 통합 | SEC-95, SEC-80 |
| T-SV-070g | (C-284 (3)) 조직 대시보드(`TeamsIT`): `team`에 `team_ids` 없음·없는 조직·`shared`에 `team_ids` 400, 지정 조직 구성원·관리자 200·목록에 보임, 그 밖 404, 탈퇴 뒤 404, 소유자는 계속 200 | 통합 | SEC-95 |
| T-SV-070h | (C-284 (2)) WS(`TeamsIT`): `listed` 구성원이 조직을 떠나면 `reauth` 뒤 4401(3초 안) | 통합 | SEC-95, SEC-44 |
| T-SV-070i | (C-284 (1)·(3)·(4)) 입력 규칙(`auth/teams/TeamRulesTest`): 조직 이름 1~64자·제어 문자 거부, 설명 ≤ 256·빈 값은 없음, 담당 서비스(양수 앱 id·1~64자 그룹·중복 제거·≤ 200), 필터 값(`mine`·UUID·나머지 400 `filter_invalid`), 이메일 형식(254자·로컬 64자, 오류에 값 없음), 필터 교집합(넓히지 않음), `canUserSeeApp` 실패 시 닫힘 | 단위 | SEC-95 |
| T-SEC-95a | (C-284) 조직 범위 적용(`TeamsIT`): 담당 서비스는 구성원의 범위만 넓힘(외부인은 앱·인스턴스·대시보드 API 404), 다른 조직 필터로 범위 확대 불가(빈 결과), 외부인에게 담당 앱 id 0, 탈퇴 즉시 HTTP 401·`canUserSeeApp` false | 통합 | SEC-95 |
| T-API-026a | (C-284) 조직 API 계약(`PermissionMatrixContractTest`): `/admin/teams*` admin, `GET /teams`·`/account/email` viewer, 전체 현황·전체 현황 알림·앱 목록·알림 이력·리포트 목록의 `team` 매개변수, 관리 사용자 응답의 `email`·`team_ids`, 사용자 만들기 본문 필드 집합(T-API-001a 갱신), 대시보드 `team_ids`·`visibility` `team` | 계약 | SEC-49, SEC-95 |
| T-UI-098a | (C-284) 조직 화면(`features/admin/teams/AdminTeamsPage.test.tsx`): 이름 검사·필터, 목록의 구성원·서비스 수, URL의 조직·탭(구성원·담당 서비스·알림), 만들기 뒤 선택, 구성원 전체 집합 PUT, 담당 서비스 PUT(전체/지정 선택 없음), 이름 변경·삭제 확인(세션 종료 안내), 이름들을 텍스트로(SEC-60) | 단위 | SEC-95, SEC-60 |
| T-UI-098b | (C-284 (3)) 조직 필터 상태(`state/teamFilter.test.ts`): 구성원 기본 "내 조직"·아니면 "모든 조직", 유효한 저장 선택 유지·없어진 조직과 조직 없는 "내 조직"은 기본값, 고른 조직의 앱 집합, `argos.ui.teamFilter` 저장 | 단위 | SEC-95 |
| T-UI-098c | (C-284 (1)·(4)) 사용자 화면의 조직·이메일(`features/admin/users/AdminUsersTeams.test.tsx`): "조직" 열(이름순), 조직 교체 PATCH `team_ids`, 이메일 형식 검사·비우기 PATCH, 만들기 본문의 `email`·`team_ids` | 단위 | SEC-95 |
| T-UI-098d | (C-284 (3)·(4)) 내 계정의 조직·이메일(`features/auth/accountEmail.test.tsx`): 속한 조직만, 저장된 주소 채움, 형식·비밀번호 없음은 호출 전 오류, 틀린 비밀번호 제자리 오류, 성공 문구·비밀번호 칸 비움, 빈 주소 지움 | 단위 | SEC-95 |
| T-UI-098e | (C-284 (3)) 전체 현황의 조직 필터(`features/overview/teamFilter.test.tsx`): 구성원은 `team=mine`으로만 조회·상단 바 조직 선택 표시·앱 선택 목록이 조직 앱만, 저장된 "모든 조직"은 `team` 없음, 조직이 없으면 선택 없음·`team` 없음 | 단위 | SEC-95 |
| T-UI-098f | (C-284 (7)) 통지 정책이 지목한 조직 삭제(`features/admin/teams/AdminTeamsPage.test.tsx`): 409 `invalid_state`(detail `team: in_use`)이면 확인 대화상자가 열린 채 번역된 안내(먼저 알림 라우팅에서 정책 대상에서 빼라)를 보이고 일반 오류는 보이지 않음. 사용자 삭제도 같은 안내(`admin-user-in-use`) | 단위 | SEC-95 |
| T-SV-071a | (C-284 (5)) 최종 대상(`alert/routing/PeopleRoutingTest`): 규칙 채널 ∪ 정책(채널·조직의 채널·구성원·사용자) ∪ 담당 조직(채널·구성원) ∪ 개인 구독, 같은 채널·사용자는 첫 출처로 한 번(출처 rule·policy·team) | 단위 | F-S27, SEC-96 |
| T-SV-071b | (C-284 (5)) 조직 설정의 거름(`PeopleRoutingTest`): 최소 심각도(심각만이면 경고 제외)·복구 통지 끔(RESOLVED 제외)·구성원 이메일 끔(채널만), 정책이 지목한 조직도 같은 설정 | 단위 | F-S27 |
| T-SV-071c | (C-284 (6)) 개인 구독 일치(`PeopleRoutingTest`): 앱·그룹·내 조직의 서비스, 구독마다 최소 심각도·복구 포함, 그룹이 바뀌면 불일치, 서버 자기 알림은 담당 조직·구독 없음 | 단위 | F-S27 |
| T-SV-071d | (C-284 (5)) 정책 대상(`PeopleRoutingTest`): 불일치 정책은 아무것도 더하지 않음, `continue`면 다음 정책 사용자 추가, 없는 조직은 건너뜀, `hasPolicy` | 단위 | F-S27 |
| T-SV-071e | (C-284 (6)) 주소당 상한(`alert/channel/AddressRateLimiterTest`·`PersonalMailTest`): 시간당 60통 슬라이딩(대소문자·공백 무시), 거부는 한도를 쓰지 않음, 넘으면 `rate_limited` 카운터와 가상 채널 `channel_failure` 자기 알림 1회, 1시간 상한이 없으면 해제 | 단위 | F-S27, SEC-96 |
| T-SV-071f | (C-284 (5)~(7)) 실제 알림의 팬아웃(`alert/channel/TeamNotifyIT`, 실제 PG·CH·FakeAgent·FakeSmtpServer·HTTPS 웹훅): 규칙·조직이 함께 쓰는 채널 웹훅 1회, 정책 사용자·담당 조직 구성원·구독자에게 주소마다 메일 1통(같은 주소 둘은 1통, 수신자 하나), 접근 없음·이메일 없음·비활성은 없음, 미리보기의 조직·사람 출처, `notification_deliveries`의 `target_kind`·`target_id`·`recipient_user_id`·`policy_id`, 이력 API `target_kind` | 통합 | F-S27, SEC-96 |
| T-SV-071g | (C-284 (6)) 발송 시점 재확인(`TeamNotifyIT`): 조직에서 빠진 구성원(조직으로 받음 `not_member`, 자기로 받음 `no_access`)은 메일 없음, 개인 부여 뒤 다시 받음, 비활성 사용자 없음 | 통합 | SEC-96 |
| T-SV-071h | (C-284 (6)) 상한 종단(`TeamNotifyIT`): 한 주소로 61통 → 60통 발송·1통 `rate_limited`, `channel_failure` 자기 알림 FIRING 1건(대상 이름 "Personal e-mail (rate limit)") | 통합 | F-S27, SEC-96 |
| T-SV-071i | (C-284 (6)) SMTP 없음(`TeamNotifyIT`, 실제 PG 저장소로 만든 SMTP 없는 발송기): 메일 0·전달 행 0·`smtp_not_configured` 카운터 = 사용자 수 | 통합 | F-S27 |
| T-SV-071j | (C-284 (6)) 발송 시점 확인 단위(`PersonalMailTest`): 비활성·모름·주소 없음·구성원 아님·접근 없음·같은 주소·허용 도메인 밖 건너뜀(사유별 카운터), 메일 `toString`에 주소 없음, 서버 자기 알림은 관리자·`all`만, SMTP 없으면 전원 건너뜀 | 단위 | SEC-96 |
| T-API-027a | (C-284 (5)) 정책 spec의 `teams`(≤ 10)·`users`(≤ 20)(`RoutingCodecTest`): 중복 제거·정규 JSON 왕복·`too_many`·`invalid_team_id`, 이전 spec은 빈 목록 | 단위 | F-S17, SEC-96 |
| T-API-027b | (C-284 (5)~(7)) 조직 통지·내 알림 API(`TeamNotifyIT`): GET 기본값·구성원·이메일 수·SMTP, 관리자만(운영자 403), 없는 조직 404, 없는 채널·잘못된 심각도 400, 없는 필드는 유지, 바뀔 때만 `TEAM_NOTIFICATION_CHANGED`(before/after, 주소 없음), 조직이 쓰는 채널 삭제 409; 볼 수 없는 앱 400 `not_found`·51개 400·중복 400, `accessible`, `USER_SUBSCRIPTIONS_CHANGED` 행 | 통합 | F-S27, SEC-96, SEC-80 |
| T-API-027c | (C-284 (7)) 참조 삭제(`TeamNotifyIT`): 정책이 지목한 조직·사용자 삭제는 409 `invalid_state`(`in_use`, 메시지에 정책 이름), 사용자 삭제는 구독을 지움 | 통합 | F-S27 |
| T-SEC-96a | (C-284 (6)·(7)) 주소 비노출(`TeamNotifyIT`): 시험 동안의 서버 로그·`audit_logs` before/after·사유·대상 이름·`notification_deliveries` 전 열·이력·미리보기 응답에 심은 주소와 도메인 0건 | 통합 | SEC-96 |
| T-UI-099a | (C-284 (5)) 조직 알림 탭(`features/admin/teams/TeamNotificationsTab.test.tsx`): 저장된 설정·구성원 이메일 힌트·아무도 받지 않음 안내, 채널·구성원 이메일·복구 통지를 PUT 한 번에, SMTP 없음 경고, 없어진 채널 오류, 채널 이름 텍스트(SEC-60) | 단위 | F-S27, SEC-96 |
| T-UI-099b | (C-284 (6)) 내 알림(`features/auth/MyNotifications.test.tsx`): 저장된 구독·접근 잃은 항목 표시, SMTP 없음·주소 없음 안내, "내 조직의 서비스" 추가·삭제·전체 PUT, 미완성 항목 저장 막힘, 그룹 이름 텍스트 | 단위 | F-S27, SEC-96 |
| T-UI-099c | (C-284 (5)·(6)) 라우팅 미리보기의 조직·사람(`features/alerts/rules/RoutingPreview.test.tsx`): 조직 채널 출처, 조직(담당·구성원 이메일 수)·사람(정책·조직·구독)·외 N명, 주소 없음, 없으면 안내 | 단위 | F-S17, SEC-96 |
| T-UI-099d | (C-284 (5)) 정책 편집의 조직·사람 대상(`features/alerts/routing/AlertRoutingPage.test.tsx`·`routingModel.test.ts`): 표의 대상 열에 조직·사람 이름, 없어진 조직 칩·주소 없음 표시, 칩 제거·검색 선택으로 추가 후 PUT `teams`·`users`, 한도(10·20)와 서버 사유 매핑 | 단위 | F-S17 |
| T-UI-099e | (C-284 (7)) 이력의 전송 대상(`RoutingPreview.test.tsx` 안 `eventColumns`): 채널·조직 채널("조직 <이름>")·구성원 메일·사람 메일·"나에게 이메일", 주소 없음 | 단위 | F-S27, SEC-96 |

### A.15 SLO와 오류 예산 (ADR-0010 C-285 (9))

SLO 모델·계산·알림 지표·API·화면의 시험. 단위는 `:server:test --tests 'io.argos.server.slo.*'`, 통합은 `:server:integrationTest --tests 'io.argos.server.slo.SloIT'`(실제 PG·CH, 알려진 오류 패턴을 `xlog`로 넣어 롤업 MV가 채우게 하고 `MutableClock`으로 시간을 옮김), UI는 `features/slos/*.test.ts(x)`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-100 | (C-285 (9)) 계산(`slo/SloMathTest`·`SloEvaluatorTest`): SLI·허용 나쁨·남은 예산(1,000건 99.9% → 0건 100%·1건 0%·3건 −200%), 요청 없음 = null·`no_data`(100%가 아님), 소진 속도(1.44% → 14.4)·최대 소진 속도(99.9% 1,000·90% 10·93.5% 15.38), 상태 경계(0 이하 소진·25% 미만 또는 1시간 > 1 위험), 다중 창 값 = min(긴, 짧은)·조용한 짧은 창 0, 목표 90~99.99·소수 둘째 자리, 창 경계(끝 = 다음 분 시작, SLO 창 = N일 전 정시, 소진 창은 끝에서 거꾸로), SLI 종류별 good(가용성·apdex_t·apdex_4t), 한 묶음 문장 2개와 바인딩(분·시 경계), 서비스 SLO는 자기 행, 행 없는 SLO는 데이터 없음, 요청 때 계산·실패 시 이전 스냅샷 유지 | 단위 | C-285 |
| T-SV-101 | (C-285 (9)) 요청 본문(`SloRequestsTest`): 정상 본문(이름 정리·64비트 서비스 키·목표 둘째 자리·조직), 필드마다 detail(모르는 필드·이름 길이·제어 문자·앱 id·서비스 0·지연 임계 필수/금지·목표 범위·창), JSON 객체 아님 | 단위 | C-285 |
| T-SV-102 | (C-285 (9)) 알림 지표·규칙 검사(`SloEvaluatorTest`·`SloRequestsTest`): `slo_burn_rate` = 1h/5분·6h/30분·24h/2시간 중 작은 값, 표본 = 긴 창 요청, 24시간 요청 없음 no data, 30분 창·모르는 SLO·5분 넘은 값 unavailable, `slo_budget_remaining` = 창 남은 예산. SLO 상세의 빠름·느림 규칙이 규칙 코덱을 통과(대상 `slo`·id·창·임계). 대상 검사: 다른 앱·없는 SLO `slo_not_found`, 최대 소진 속도 초과 `above_max_burn_rate`, 0 이하 `out_of_range`, 지원하지 않는 창 `unsupported_for_slo`, 예산 임계 −1~1 | 단위 | C-285, F-S31 |
| T-SV-103 | (C-285 (9)) 실서버 계산(`slo/SloIT`): 알려진 패턴(150분 전 1,000건 중 에러 10·느림 100, 40분 전 400건 중 70, 2분 전 100건 중 20, 다른 서비스 500건, 배치 50건)에서 서비스 SLO 1,500건·나쁨 100·SLI·예산 −466.7%·`exhausted`·소진 5분 20·30분 20·1시간 18·6시간·24시간 6.67, 앱 SLO 2,000건(배치 제외)·6시간 5, 지연 SLI(apdex_t)는 느린 100건·5분 0·Apdex T 500, 시간 차트 합 = 창 합·첫 점 예산 100%·마지막 점 = 남은 예산 | 통합 | C-285 |
| T-SV-104 | (C-285 (9)) 소진 속도 알림(`SloIT`): `POST /slos/{id}/alert-rules`가 빠름·느림 2개(다시 부르면 `exists`), 상세 `rules` 2개, 엔진 평가로 빠름 critical·느림 warn FIRING, 시계 35분 뒤 짧은 창이 조용해져 둘 다 RESOLVED, 목표 92% SLO는 빠름 `threshold_above_max_burn_rate`, 규칙 API에서 최대 소진 속도 초과 임계 400 `above_max_burn_rate`·30분 창 `unsupported_for_slo` | 통합 | C-285, F-S06 |
| T-SV-105 | (C-285 (9)) API·상한·감사(`SloIT`·`SloServiceTest`): 생성(서비스 이름·최대 소진 속도·곧바로 계산한 상태), env·서비스·조직 참조 400, 이름 중복(대소문자 무시) 409, 조회자 403, 숨김 앱 404, `SLO_CREATED` 행, PUT(목표 변경 `SLO_CHANGED` before 99.00/after 99.50, 앱 변경 `immutable`), 앱당 50개 뒤 400 `limit_exceeded` `too_many_for_app`, 전체 500 `too_many`(잠금 안에서, 삽입 없음), 삭제 = 연결 규칙 soft 삭제·`SLO_DELETED`·`RULE_DELETED`(`slo_deleted`) | 통합·단위 | C-285, SEC-80 |
| T-SV-106 | (C-285 (9)) 앱 범위·조직 필터(`SloIT`·`SloServiceTest`): `listed`(부여 없음) 목록 빈 값, `app` 필터·상세·차트·삭제 404, 다른 앱을 부여하면 그 앱의 SLO만, `team=<id>`는 그 조직이 담당하는 SLO, 모르는 조직 400 `filter_invalid`, `state` 필터 | 통합·단위 | C-285, SEC-50 |
| T-SV-107 | (C-285 (9)) API 계약(`PermissionMatrixContractTest`·`AppScopeSweepContractTest`): `GET /slos`·`/slos/{sloId}`·`/series` viewer, `POST`·`PUT`·`DELETE /slos*`·`POST /slos/{sloId}/alert-rules` operator, `x-argos-audit`(`SLO_*`·`RULE_*`), `x-argos-limits`(목록 500행·차트 30d 721행·10초), `team` 매개변수, `GET /slos?app=`가 숨김 앱 404(스윕 포함), 규칙 대상 열거에 `slo`·단위 열거에 `factor` | 계약 | C-285, SEC-49 |
| T-UI-120 | (C-285 (9)) SLO 목록·모델(`features/slos/SlosPage.test.tsx`·`model.test.ts`): 상태 배지·SLI(99.9% 이상 셋째 자리, 버림)·목표·예산(음수)·소진 1시간 ×·담당 조직, 수집 이름은 텍스트(XSS 시드), 앱·상태 필터가 서버로, 조회자에게 "새 SLO" 없음, 운영자 편집기 검사 뒤 보낸 본문과 상세 이동, 모델(개수·형식·소진 수준·폼 검사·차트 계열·예산 분) | 단위·컴포넌트 | C-285, SEC-61 |
| T-UI-121 | (C-285 (9)) SLO 상세(`features/slos/SloPage.test.tsx`): 타일·정의(지연 임계·Apdex T·예산 분)·설명 텍스트, 소진 속도 표 수준, 차트와 창 범위 배포 표식 요청(`type=deploy`), 연결 규칙 링크, 운영자 "소진 속도 알림 만들기"(만든·건너뛴 규칙 안내)·확인 뒤 삭제와 목록 이동, 없는 SLO·잘못된 id의 없음 상태 | 컴포넌트 | C-285 |
| T-UI-123 | (C-285 (9)) 대시보드 SLO 줄(`features/slos/SloSummaryLine.test.tsx`): 앱의 SLO를 상태별로 세고(0 생략) `/slos?app=<id>` 링크, 없으면 "SLO 없음"과 링크 | 컴포넌트 | C-285 |
| T-UI-124 | (C-285 (9)) 규칙 편집기 SLO 선택(`features/slos/SloPicker.test.tsx`): 앱의 SLO 목록·고른 SLO의 최대 소진 속도 도움말, 예산 지표 도움말, 없으면 만들기 링크, 대상 `slo`는 SLO 하나 필수·`target.ids`로 전송 | 컴포넌트·단위 | C-285 |

### A.16 장애 건 (ADR-0010 C-285 (8))

장애 모델·타임라인·무엇이 바뀌었나·통지·사후 분석·API·화면의 시험. 단위는 `:server:test --tests 'io.argos.server.incident.*'`, 통합은 `:server:integrationTest --tests 'io.argos.server.incident.IncidentsIT'`(실제 PG·CH, 실제 로그인 세션, HTTPS 가짜 웹훅 수신기, 알림 엔진 훅은 `IncidentAlertListener` 빈을 직접 호출), UI는 `features/incidents/*.test.ts(x)`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-090a~e | (C-285 (8)) 고정 규칙(`incident/IncidentRulesTest`): 심각도 4개와 뜻·알림 기본값(critical SEV2, warn SEV3), 상태 전이(active ↔ stable, → resolved, resolved → active는 해결 + 7일 경계 포함·지나면 `reopen_window_passed`, resolved → stable `not_allowed`), 보는 범위(앱 하나라도·앱 없는 장애는 `all`), 타임라인 창 [시작 − 30분, 해결(지금) + 10분]·변경 창 60분, 텍스트 상한(제목 200 한 줄·영향 2,000·본문 20,000·노트 4,000, 줄바꿈 보존·제어 문자 거부), 시작 30일·노트 24시간 소급, 상한 상수 | 단위 | C-285, SEC-50 |
| T-SV-091a~d | (C-285 (8)) 타임라인 병합(`IncidentTimelineTest`): 원천 6종 시각순·종류·세부, `listed`에게 숨긴 앱의 알림·이벤트·명령·증거와 서버 알림·숨긴 앱 알림 연결 행 제외, 서버 이벤트 유지, 앱 변경 행의 숨긴 id 제거, 지휘자 이름, 노트 줄바꿈, 5,000개 상한·깨진 detail | 단위 | C-285, SEC-50 |
| T-SV-092a~c | (C-285 (8)) 무엇이 바뀌었나(`IncidentChangesTest`): 배포(버전·행위자)·설정·킬 스위치·에이전트 재시작·인스턴스 DOWN·보존 비상 정리·디스크 알림을 가까운 순·시작 전 초로, 증상 알림(에러율·응답 시간)·서버 시작/중지·에이전트 중지·DOWN 아닌 상태·크래시·시작 뒤 변경 제외, 200개 상한 | 단위 | C-285 |
| T-SV-093a~c | (C-285 (8)) 사후 분석(`PostmortemWriterTest`): 초안 구획(요약·영향·고객 영향·타임라인·원인·변경·연결 알림·조치 항목)과 이벤트 제목 비포함, Markdown 필드 표·본문 또는 초안·`<`·`>` 이스케이프, 타임라인 100줄 상한, 기간 표기 | 단위 | C-285, SEC-39 |
| T-SV-094a~c | (C-285 (8)) 통지 대상과 문구(`IncidentNotifierTest`): 고른 채널 먼저·담당 조직(앱·그룹) 채널 한 번씩·다른 앱 조직 제외·구성원 메일 조직별, 조직 최소 심각도 critical은 SEV1·SEV2만·복구 통지 끔은 해결 제외, 제목(선언·심각도·안정·해결·재개)과 본문(장애 필드만) | 단위 | C-285, SEC-39, SEC-96 |
| T-SV-095a~f | (C-285 (8)) 서비스(`IncidentServiceTest`, 저장소 모의): 선언 규칙의 critical 발생이 가장 최근 진행 중 장애에 붙고 중복 선언 없음, 없으면 자동 선언(auto·SEV2·규칙 이름·지휘자 없음·system 감사·통지), 새 발생은 진행 중 장애 모두에 자동 연결·승격·서버 알림·다른 상태 무시, 100건이면 자동 선언 생략(감사·통지 없음), 알림에서 선언 기본값, 숨긴 앱 404·앱 없는 장애 403·100건 400·심각도 필수, 지휘자 조건, 재개 기한·`not_allowed`·`conflict` 409와 감사·통지, 숨긴 장애 404·숨긴 앱 개수·노트 상한, 목록 필터(`listed`·조직 필터의 앱 없는 장애 제외)·커서 | 단위 | C-285, SEC-50, SEC-80 |
| T-SV-096a | (C-285 (8)) API 계약(`PermissionMatrixContractTest`·`AppScopeSweepContractTest`·`OpenApiContractTest`): 읽기 viewer·선언·수정·노트·연결 operator·삭제 admin, 감사 표시(INCIDENT_DECLARED·UPDATED·DELETED), 목록의 `team`·`app` 등 매개변수, 내려받기 `text/markdown`(린트 규칙 7 예외), `GET /incidents?app=`의 숨김 앱 404 스윕 | 계약 | C-285, SEC-49, SEC-50 |
| T-SV-097a~e | (C-285 (8)) 실서버(`incident/IncidentsIT`): 선언 201·감사 행·고른 채널과 담당 조직 채널 웹훅(장애 필드만)·통지 결과 행, 숨긴 앱 장애 404·목록 제외·`app` 404·앱 없는 장애 `all`만·숨긴 앱 개수·역할, 안정·심각도 통지·해결·`not_allowed`·재개·7일 뒤 409·노트(소급 한도·작성자 규칙·감사 길이만·감사에 본문 없음), 직접 연결(중복 무변화)·엔진 훅 자동 연결·중복 선언 없음·다른 앱 자동 선언(system 감사)·연결 해제·병합 타임라인·무엇이 바뀌었나(가까운 순·증상·다른 앱·창 밖 제외), 초안·Markdown 내려받기 헤더·통계·셸 배지 수·조직 필터·관리자 삭제 | 통합 | C-285, SEC-50, SEC-80, SEC-39 |
| T-UI-110 | (C-285 (8)) 화면 모델(`features/incidents/model.test.ts`): 상태 버튼과 재개 기한, 지속 시간, 알림 기본 심각도, 종류 필터·개수, 초안 덧붙임, 코드 포인트 상한, `datetime-local` 변환 | 단위 | C-285 |
| T-UI-111 | (C-285 (8)) 목록(`IncidentsPage.test.tsx`): 심각도별 30·90일·평균 해결 시간·진행 중, 제목 텍스트 렌더(HTML 아님)·숨긴 앱 개수·지정 안 됨·앱 없음, 상태 필터 전송, 선언 버튼은 운영자만, ko | 컴포넌트 | C-285, SEC-60 |
| T-UI-112 | (C-285 (8)) 상세(`IncidentPage.test.tsx`): 상태·심각도·지휘자 PATCH, 뷰어 조절 없음, 재개 기한 안내·409 문구, 타임라인 종류 필터·노트 텍스트(스크립트 문자열 그대로)·자기 노트만 삭제, 노트 추가, 연결 알림 해제, 변경 가까운 순, 초안 덧붙임·저장·내려받기 링크, 없음 상태 | 컴포넌트 | C-285, SEC-60 |
| T-UI-113 | (C-285 (8)) 선언(`DeclareIncidentButton.test.tsx`): 뷰어에게 없음, 알림에서 제목·SEV2·앱·뜻, 채널·심각도 바꿔 전송(`alert_event_id` 포함) 뒤 그 장애로 이동, 100건 문구, 빈 제목 | 컴포넌트 | C-285, SEC-60 |
| T-UI-114 | (C-285 (8)) 셸 배지(`IncidentsBadge.test.tsx`): active 빨강·stable만 주황·접근성 이름·`/incidents` 링크·조직 필터 없음, 0건·404 숨김 | 컴포넌트 | C-285, SEC-50 |

### A.17 알림 대비: 점검 시간·에스컬레이션·ACK·설정 점검·증거 수집 (ADR-0010 C-285 (2)~(7))

점검 시간·통지 보류·에스컬레이션·재통지 상한·ACK 취소·만료·일괄 처리·알림 설정 점검·발생 순간 증거·멈춘 요청 지표의 시험. 단위는 `:server:test --tests 'io.argos.server.alert.*'`(엔진은 `MutableClock`과 메모리 저장소), 통합은 `:server:integrationTest --tests 'io.argos.server.alert.PreparednessIT'`(실제 PG·CH, `FakeWebhookReceiver`, `FakeAgent` 명령 왕복), UI는 `features/alerts/**/*.test.ts(x)`. 예전 "음소거 중 평가 정지"를 단언하던 시험(`GatesTest`·`InhibitionTimingTest`)은 새 규칙(평가는 계속, 통지만 보류)으로 바뀌었다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-080a~c | (C-285 (2)) 보류와 해제(`alert/engine/PreparednessEngineTest`): 점검 시간 안 발화는 FIRING 행에 `maintenance_id`를 남기고 통지 없음, 끝나면 "점검 뒤에도 발화 중" 한 번(다시 없음), 시작·끝 이벤트 한 번씩, 그 뒤 RESOLVED는 통지. 점검 안에서 시작·복구한 발화는 아무것도 보내지 않음(RESOLVED 행에도 `maintenance_id`), 점검 전에 통지한 발화의 복구는 점검 안에서도 통지. 점검 안에서 ACK한 발화는 끝 통지 없음 | 단위 | C-285, F-S26 |
| T-SV-080d | (C-285 (2)) 일정 계산(`alert/maintenance/MaintenanceScheduleTest`): 1회 [시작, 끝), 매주 일요일 23:00 2시간(Asia/Seoul)이 월요일 00:30을 덮고 01:00은 아님(자정 넘김)·다음 회차, 서머타임 시작일 02:30(Europe/Berlin)은 03:30 시작·실제 길이, `until` 마지막 날 시작 회차는 자정 넘어서도 진행·그 뒤 종료, 매주 회차 지금 종료(`skip_until`)는 그 회차만 | 단위 | C-285 |
| T-SV-080e | (C-285 (2)) 범위(`MaintenanceCoverageTest`): 앱·그룹의 앱·조직 담당 앱과 그룹, 다른 앱 제외, env·인스턴스·규칙 목록은 비어 있지 않으면 모두 맞아야 함, `all_apps`는 모든 앱과 서버 자체 규칙(앱 범위는 서버 규칙을 덮지 않음), 범위가 푸는 앱 목록 | 단위 | C-285 |
| T-SV-080f | (C-285 (2)·(4)) 통지 표지 제목(`alert/channel/ChannelMessageNoticeTest`): "STILL FIRING AFTER MAINTENANCE"·"ACK EXPIRED" | 단위 | C-285 |
| T-SV-080g | (C-285 (2)) 실서버(`alert/PreparednessIT`): 점검 시간이 발화를 보류(FIRING 행 `maintenance_id`·배달 0·활성 목록 `held_by_maintenance`), 지금 종료 뒤 웹훅 한 번(`after_maintenance`·`ack_link`), `events` type `maintenance` start·end, `MAINTENANCE_CREATED`·`CHANGED`·`DELETED` 감사, 1회 음소거가 `origin = mute` 창(`/alerts/mutes` 응답 모양 그대로, 삭제 204) | 통합 | C-285, F-S26, SEC-80 |
| T-SV-081a | (C-285 (3)) 에스컬레이션 시점(`PreparednessEngineTest`): 단계 지연 뒤 그 단계 채널로 단계 번호와 함께, ACK가 멈추고 ACK 취소가 시계를 다시 시작 | 단위 | C-285 |
| T-SV-081b | (C-285 (3)) 에스컬레이션 통지(`ChannelMessageNoticeTest`): 제목 "ESCALATION 2", 웹훅 `items[].notice` escalation·`alert.escalation_step` 2·`ack_link`, 메일·Slack의 확인 링크 | 단위 | C-285, SEC-39 |
| T-SV-081c | (C-285 (3)) 단계 검사(`alert/routing/EscalationStepTest`): `after_minutes` 5~1,440 오름차순, `include_warn` 기본 false, 정책 3·조직 2단계, 채널 10·조직 10·사용자 20, 저장 JSON 왕복, 정책 spec의 `escalation`·`renotify_max`(0~100) | 단위 | C-285 |
| T-SV-081d | (C-285 (3)·(4)) 실서버(`PreparednessIT`): 단계 지연 뒤 그 채널로 배달(`alert.escalation_step`, `notification_deliveries.escalation_step`), ACK 취소(`RULE_UNACKED`)와 만료가 FIRING으로(reason `unacked`·`ack_expired`), ACKED 아닌 알림의 ACK 취소 409, 일괄 ACK 항목별 결과(`acked`·`not_found`) | 통합 | C-285, SEC-80 |
| T-SV-082a~b | (C-285 (3)·(4)) 재통지 상한과 ACK 만료(`PreparednessEngineTest`): `renotify_max`가 재통지를 끝내고 각 통지에 반복 번호, 만료 있는 ACK는 만료 때 FIRING(reason `ack_expired`)과 "ACK 만료" 통지 | 단위 | C-285 |
| T-SV-082c | (C-285 (3)) 반복 표기(`ChannelMessageNoticeTest`): "repeat #3"·`items[].repeat` 3, RESOLVED에는 `ack_link` 없음, 보통 통지에는 notice·repeat·escalation_step 없음 | 단위 | C-285 |
| T-SV-083a | (C-285 (6)·(8)) 증거 요청과 전이 리스너(`PreparednessEngineTest`): critical 발화가 한 번만 증거 요청(단위의 인스턴스), 점검 안이면 요청에 그 표시, 리스너는 저장된 전이를 `declare_incident`와 함께 받음 | 단위 | C-285 |
| T-SV-083b | (C-285 (6)) 대상과 상한(`alert/capture/CapturePlanTest`): 인스턴스 규칙은 그 인스턴스(없으면 없음), 앱 규칙은 액티브가 많은 UP 인스턴스 3개, 서버 전체 10분 20건 창·거부된 명령은 자리 반환, 명령 경로 거부의 건너뜀 사유(cooldown·rate_limited·in_flight·instance_offline·secret_unavailable·error) | 단위 | C-285 |
| T-SV-083c | (C-285 (3)·(6)·(8)) 규칙 옵션(`EscalationStepTest`): `renotify_max` 0~100, `on_fire_capture` none·thread_dump·thread_dump_and_histogram(서버 규칙 불가), `declare_incident` off·on_critical, 기본값과 정규 JSON | 단위 | C-285 |
| T-SV-083d | (C-285 (5)·(6)) 실서버(`PreparednessIT`): `on_fire_capture` thread_dump인 critical 인스턴스 알림이 행위자 system으로 스레드 덤프를 한 번 요청(`commands.requested_by` NULL, `alert_event_captures`), `GET /alerts/events/{id}/captures`, 설정 점검의 `app_no_rules` | 통합 | C-285, SEC-97 |
| T-SV-084a | (C-285 (7)) 멈춘 요청 템플릿(`DefaultTemplatesTest`·`AlertApiInputTest`·`AlertTemplatesIT`): 템플릿 16종, `stuck_request`(`active_longest_ms`, warn 30초·critical 60초·1분, critical에 thread_dump), 권장 규칙 적용 11개 | 단위·통합 | C-285, F-S24 |
| T-SV-085a | (C-285 (5)) 설정 점검(`alert/health/AlertHealthServiceTest`): 받는 곳 없는 규칙·1시간 데이터 없는 규칙·24시간 넘게 ACK 없는 FIRING·실패·성공 없음·안 쓰는 채널·아무에게도 안 가는 조직·SMTP 없는 메일 대상·7일 넘는 점검 시간·규칙 없는 앱·빈 에스컬레이션 단계, 심각도 순, 전역 대상 표시 | 단위 | C-285 |
| T-SV-085d | (C-285 (5)) 가장 긴 연속 점검(`MaintenanceScheduleTest`): 1회 창의 길이, 매일 24시간 매주 창은 끝나지 않음, 짧은 매주 회차는 그 길이 | 단위 | C-285 |
| T-SEC-97a | (C-285 (6), SEC-97) 시스템 명령 열람(`admin/command/CommandRouterTest`): `requested_by` NULL인 시스템 명령 결과는 그 앱을 보는 운영자 이상만, 조회자 403 | 단위 | SEC-97 |
| T-UI-100a~b | (C-285 (3)) 통지 링크(`features/alerts/history/PreparednessHistory.test.tsx`): `action=ack`가 그 알림의 ACK 대화 상자를 한 번 열고 고른 만료(`expires_in_hours` 4)를 보낸 뒤 URL에서 빠짐, 조회자는 대화 상자·일괄 버튼 없음 | 컴포넌트 | C-285 |
| T-UI-101a~c | (C-285 (4)) 활성 알림 목록(`PreparednessHistory.test.tsx`): "발화 지속" 필터(1시간), 일괄 ACK가 고른 id를 보내고 항목별 결과, ACKED 행의 만료 시각과 ACK 취소, 점검 보류 행의 점검 이름(텍스트, XSS 시드) | 컴포넌트 | C-285, SEC-60 |
| T-UI-102a | (C-285 (6)) 증거 대화 상자(`PreparednessHistory.test.tsx`): 수집 목록, 명령이 있는 행만 덤프 뷰어 링크, 건너뜀 사유 | 컴포넌트 | C-285 |
| T-UI-103a | (C-285 (5)) 설정 점검 탭(`PreparednessHistory.test.tsx`): 심각도 순 항목과 고치기 링크 이동 | 컴포넌트 | C-285 |
| T-UI-104a | (C-285 (2)) 점검 화면 모델(`features/alerts/maintenance/maintenanceModel.test.ts`): 새 폼(다음 5분부터 2시간), 서버 상한과 같은 검사(이름·사유·범위·인스턴스 숫자·목록 50·끝 > 시작·30일·과거·매주 요일·HH:mm·5분~24시간), 요청 본문(1회 UTC, 매주 요일 달력 순, 모든 앱이면 앱 목록 비움), 저장된 창 → 폼, 구획 정렬 | 단위 | C-285 |
| T-UI-104b | (C-285 (2)) 점검 화면(`AlertMaintenancePage.test.tsx`): 활성·매주·지난 구획, 이름·사유 텍스트(XSS 시드), 운영자의 모든 앱 1회 창 생성 본문, 범위 없는 창은 보내지 않음, 지금 종료·확인 뒤 삭제, 조회자는 새 창·행 동작 없음 | 컴포넌트 | C-285, SEC-60 |
| T-UI-105a | (C-285 (3)) 에스컬레이션 단계(`features/alerts/common/escalation.test.ts`): 오름차순 5~1,440분, 필드별 오류(범위·오름차순·단계 수·대상 수), 새 단계는 마지막 + 15분(최대 1,440), 저장 단계 왕복 | 단위 | C-285 |
| T-UI-106a | (C-285 (3)·(6)·(7)·(8)) 규칙 옵션(`features/alerts/rules/ruleOptions.test.ts`): 기본값(0·none·off), 재통지 상한 0~100, 서버 규칙 증거 불가, 요청과 저장 규칙 왕복, `active_longest_ms` 지표(ms, 앱·인스턴스) | 단위 | C-285 |

### A.18 범용 메트릭 저장소 (ADR-0011 C-290·C-291·C-295 (2))

범용 메트릭 저장소(쓰기·상한·조회·읽기 어댑터·API)와 메트릭 탐색·메트릭 쿼리 위젯의 시험. 단위는 `:server:test --tests 'io.argos.server.metricstore.*'`, 통합은 `:server:integrationTest --tests 'io.argos.server.metricstore.MetricStoreIT'`(실제 PG·CH·엔터티 카탈로그), UI는 `features/metrics`·`custom-dashboards/MetricQueryWidget.test.tsx`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-110a | (C-295 (1)) DB 정체성(`entity/DbTargetsTest`): `db_target` → `vendor://host:port`(업체 별칭 mariadb → mysql, 기본 포트, 대소문자·끝 점, 논리 DB 제외), Oracle 서비스 이름(대문자)·TNS 별칭, 루프백 → 에이전트 호스트(모르면 없음), 네 업체 밖·내장 DB·잘못된 포트·자격증명 같은 문자·과대 텍스트 거부, 저장 정체성 왕복 | 단위 | C-288, F-S05 |
| T-SV-110b | (C-295 (1)) 호스트 정체성·태그 규칙(`DbTargetsTest`): 소문자·끝 점·`unknown`·이상 문자, 루프백 판정, 생산자 태그 키·값·예약 키·32개 상한과 사유별 계수 | 단위 | C-288 |
| T-SV-111a | (C-295 (1)) Hello 등록(`entity/EntityCatalogTest`): service·instance·host와 instance_of·runs_on, 계산 태그(env·service·instance·host·version·team), `matching`; 같은 Hello 반복은 5분 간격 전까지 쓰기 없음, 출처별 태그·예약 키 무시, 잘못된 출처·정체성 거부 | 단위 | C-288 |
| T-SV-111b | (C-295 (1)) 호스트 이동·재조정(`EntityCatalogTest`): 다른 호스트로 옮긴 인스턴스는 새 runs_on만(옛 관계 삭제), backfill이 행의 마지막 확인 시각으로 등록, 지운 앱(`#deleted-` 이름 변경)의 service·instance 삭제와 같은 이름 재등록은 새 엔터티 | 단위 | C-288 |
| T-SV-112a | (C-289) 가시성(`EntityCatalogTest`): listed 사용자는 자기 앱의 service·instance, 그 호스트, 자기 서비스가 쓰는 DB·조직 배정 DB·`member_of` 한 단계만, all·관리자는 전부, 목록·관계 필터; 조직 여럿의 `team` 태그·변경 반영 | 단위 | C-289, SEC-50 |
| T-SV-113a | (C-301) 별칭(`EntityCatalogTest`·`EntityAliasService`): 두 호스트 이름의 같은 DB가 별칭으로 합쳐짐(관계·조직 배정 이동, 이후 db_target은 같은 엔터티, 제거 뒤 다시 따로), Aurora 클러스터·리더 엔드포인트 별칭 → 클러스터 엔터티(새 엔터티 없음, `member_of`), 거절 사유(대상 없음·잘못된 키·등록된 엔터티·출처·20개 상한) | 단위 | C-288, C-301 |
| T-SV-114a | (C-295 (1)) 상한·write-behind(`EntityCatalogTest`): 엔터티 50,000 초과·앱당 DB 200 초과는 버리고 계수, 모르는 엔터티의 관계 드롭; 거절된 배치는 다음 flush에 쓰이고 삭제·재생성 순서 유지 | 단위 | C-288 |
| T-SV-115a | (C-295 (1)) 90일 정리(`EntityCatalogTest`): 90일 경계, 미갱신 host·database·aging 관계 삭제, service·instance·최근·운영자 손댄 엔터티(통합·조직 배정·별칭·admin) 유지 | 단위 | C-288 |
| T-SV-116 | (C-295 (1)) 실서버(`entity/EntityCatalogIT`): FakeAgent Hello·`db_target`(루프백 포함) → 엔터티·관계·V028 행, 같은 인스턴스가 다른 호스트로 재접속하면 runs_on 교체, 목록 커서·kind/q, 잘못된 입력 400·없는 id 404 | 통합 | C-288, F-S05 |
| T-SV-117 | (C-289) 실서버 가시성·조직 배정(`EntityCatalogIT`): listed 뷰어는 자기 앱의 엔터티와 그 DB만(숨긴 DB 404, 목록·관계에서 빠짐), 조직 배정 뒤 그 DB를 봄(`team` 태그·`team=mine`·`tag=team:`), 감사 TEAM_ENTITIES_CHANGED, DB 아닌 엔터티·없는 id 400, 뷰어 PUT 403 | 통합 | C-289, SEC-50, SEC-80 |
| T-SV-118 | (C-301) 실서버 별칭·운영자 태그(`EntityCatalogIT`): 두 호스트 이름으로 발견된 DB를 별칭으로 합침(관계 이동, PG 행, 감사 ENTITY_ALIAS_ADDED), 이후 같은 주소의 db_target은 새 엔터티 없음, 제거(ENTITY_ALIAS_REMOVED)·없는 별칭 404, 루프백·자기 주소 400; 태그 예약 키·잘못된 키 400, 저장·필터·감사 ENTITY_TAGS_CHANGED | 통합 | C-301, SEC-80 |
| T-SV-119 | (C-295 (1)) 실서버 backfill·정리(`EntityCatalogIT`): V028 이전에 있던 앱·인스턴스·`db_target` 행이 재조정에서 행의 마지막 확인 시각으로 등록, 91일 전 host 엔터티가 정리로 메모리·PG에서 삭제 | 통합 | C-288 |
| T-UI-130a | (C-295 (1)) 앱 대시보드 관계 패널(`features/entities/RelatedPanel.test.tsx`): 쓰는 DB(데이터베이스 영역 링크·모니터링 상태·클러스터·별칭·소속 클러스터), 호스트별 인스턴스 수, 빈 목록 안내, 카탈로그에 없음(404 포함), 오류 재시도, 잘린 관계 안내, 다른 형태의 응답은 오류, 수집 이름 텍스트(XSS 시드) | 컴포넌트 | C-295, SEC-60 |
| T-UI-130b | (C-295 (1)) 인스턴스 화면 관계 패널(`RelatedPanel.test.tsx`): 자기 호스트와 앱이 쓰는 DB(앱 관계를 한 번 더 읽음) | 컴포넌트 | C-295 |
| T-UI-131a | (C-295 (1)) 관계 도우미(`RelatedPanel.test.tsx`): DB 중복 제거·호스트 묶음·인스턴스의 서비스 | 단위 | C-295 |
| T-UI-132a | (C-289) 조직 관리의 데이터베이스 탭(`features/admin/teams/TeamDatabasesTab.test.tsx`): 배정 목록·모니터링 상태·빈 상태·오류(편집 비활성), 이름 텍스트(XSS 시드) | 컴포넌트 | C-289, SEC-60 |
| T-UI-132b | (C-289) DB 배정 대화 상자(`TeamDatabasesTab.test.tsx`): 카탈로그 검색·선택·전체 집합 PUT 1회·저장 안내, 서버 거절(`not_database`)을 대화 상자에 표시하고 선택 유지 | 컴포넌트 | C-289 |
| T-SV-120 | (C-295 (2)) 쓰기 쪽 검사와 상한 묶음(아래 a~e) | 단위 | C-290 |
| T-SV-120a | (C-295 (2)) 카디널리티 상한(`metricstore/SeriesRegistryTest`): 엔터티당·이름당·전체 상한을 넘는 새 시리즈는 사유(`cap_entity`·`cap_name`·`cap_total`)로 거절, 이미 활성인 시리즈는 상한에서도 통과, 수는 활성 시리즈 | 단위 | C-290 |
| T-SV-120b | (C-295 (2)) 이름의 종류(`SeriesRegistryTest`): 첫 점이 종류를 정하고 다른 종류는 `kind_conflict`, 모르는 엔터티 `unknown_entity`, 이름 상한 `name_limit`, 사전 행 대기열과 실패 시 되돌림 | 단위 | C-290 |
| T-SV-120c | (C-295 (2)) 활성 창(`SeriesRegistryTest`): 24시간 점이 없던 시리즈는 상한 계산에서 빠지고 다음 점에 다시 세며, 기동 때 저장된 활성 시리즈를 센다 | 단위 | C-290 |
| T-SV-120d | (C-295 (2)) `last_seen` 저장(`SeriesRegistryTest`): 간격마다 새 활동이 있을 때 한 번 | 단위 | C-290 |
| T-SV-120e | (C-295 (2)) 점 검사·시리즈 id(`metricstore/PointValidationTest`): 이름·라벨(예약 키·길이·제어 문자·개수)·단위·값·시각·엔터티 0, 라벨 순서와 무관한 id·값 구분 | 단위 | C-290 |
| T-SV-121 | (C-295 (2)) 쓰기 → 조회(`metricstore/MetricStoreIT`): `MetricSink`로 쓴 점이 `POST /metrics/query`로 쓴 값에서 계산한 값과 같다 | 통합 | C-290 |
| T-SV-122 | (C-295 (2)) 롤업(`MetricStoreIT`): 완결된 두 시간을 원본·1m·1h(ADMIN 강제 소스)에서 읽은 값이 같고, `argos-admin rollup rebuild --table metric_point_1m`(1h 캐스케이드 포함)의 digest가 전후 같다(argMax 상태 포함, D-14) | 통합 | C-290, D-14 |
| T-SV-123 | (C-295 (2)) counter·gauge(`MetricStoreIT`): gauge avg/avg·max/sum·last/max·min/count, counter sum/sum(시간당 증가량 합), counter의 max는 그 쿼리만 오류(`gauge_only`) | 통합 | C-290 |
| T-SV-124 | (C-295 (2)) 필터·그룹(`MetricStoreIT`): 예약 태그(`db_vendor`·`db_instance`)·라벨(`database`) 필터, 예약 태그·라벨 group-by, 마지막 값 순위, 맞는 시리즈 없음 | 통합 | C-290 |
| T-SV-125 | (C-291) 읽기 어댑터(`MetricStoreIT`): 에이전트 힙 gauge와 GC counter가 같은 인스턴스·범위·스텝에서 `GET /instances/{id}/metrics`와 같은 값(원본·1m·1h 강제) | 통합 | C-291 |
| T-SV-126 | (C-289) 권한(`MetricStoreIT`): 앱 B만 볼 수 있는 사용자는 B 인스턴스의 시리즈만이고 자기 서비스가 쓰지 않는 DB의 시리즈는 못 본다, 관리자와 전체 앱 범위는 전부 | 통합 | C-289, C-290 |
| T-SV-127 | (C-295 (2)) 요청 상한(`MetricStoreIT`): 11개 쿼리·잘못된 간격·범위는 요청 400, 이름·필터 키 오류는 그 쿼리의 `error`, 익명 401 | 통합 | C-290 |
| T-SV-127a | (C-295 (2)) 쿼리 상한(`metricstore/MetricQueryPlannerTest`): 필터 키 20·값 32·group-by 4·키 형식·count/last 위치·이름 형식·counter 집계, 필드와 이유 | 단위 | C-290 |
| T-SV-127b | (C-295 (2)) 소스와 자동 간격(`MetricQueryPlannerTest`): 6시간까지 원본·7일까지 1m·그 위 1h, 자동 간격 300스텝 이하 | 단위 | C-290 |
| T-SV-127c | (C-295 (2)) 범위·간격 오류(`MetricQueryPlannerTest`): to ≤ from, 366일 초과, 범위 전체가 보존 밖, 목록 밖 간격, 소스보다 잘게, 720스텝이면 결과 시리즈 263개 | 단위 | C-290 |
| T-SV-128 | (C-295 (2)) 저장소 쓰기 경로 묶음(아래 a~h) | 단위·통합 | C-290 |
| T-SV-128a | (C-295 (2)) 쓰기 결과(`metricstore/MetricStoreTest`): accepted·invalid·capped 수, 사유별 드롭 카운터, 이름별 최근 드롭 기록 | 단위 | C-290 |
| T-SV-128b | (C-295 (2)) 엔터티 상한(`MetricStoreTest`): 2,000을 넘는 새 시리즈 `cap_entity`, 드롭이 엔터티 기록에 보이고 기존 시리즈는 계속 받는다 | 단위 | C-290 |
| T-SV-128c | (C-291) 이름 충돌(`MetricStoreTest`): 에이전트 메트릭 이름 `apm_name`, 다른 종류 `kind_conflict` | 단위 | C-290 |
| T-SV-128d | (C-295 (2)) 같은 토큰 재시도(`MetricStoreTest`): 실패한 insert는 같은 `insert_deduplication_token`으로 다시 보내 블록이 한 번만 쓰이고 사전이 먼저 쓰인다 | 단위 | C-290 |
| T-SV-128e | (C-295 (2)) 사전 장애(`MetricStoreTest`): 첫 쓰기 때 PG가 안 되면 점은 `store_unavailable`로 버리고 생산자에게 예외가 없다 | 단위 | C-290 |
| T-SV-128f | (C-295 (2)) 사전 쓰기 재시도(`MetricStoreTest`): 실패한 사전 행은 다음 회차에 다시 | 단위 | C-290 |
| T-SV-128g | (C-295 (2)) 저장 실패(`MetricStoreTest`): 10회 실패한 블록은 `write_failed`로 버리고 화면 기록에 보인다 | 단위 | C-290 |
| T-SV-128h | (C-295 (2)) 상한이 보인다(`MetricStoreIT`): 엔터티당 2,000을 넘는 새 시리즈 드롭이 조회 `warnings`·이름 목록 `dropped_points_24h`·자기 메트릭에 보인다 | 통합 | C-290 |
| T-SV-129 | (C-295 (2)) 선택기 목록(`MetricStoreIT`): 이름·시리즈 수·태그 키·태그 값이 볼 수 있는 엔터티만 센다 | 통합 | C-289, C-290 |
| T-SV-129d | (C-295 (2)) 메트릭 쿼리 위젯 정의(`customdashboard/DashboardDefinitionsTest`): 쿼리 1~4·이름·필터·집계·group-by·표시 규칙, 필드마다 detail | 단위 | C-290 |
| T-UI-135 | (C-295 (2)) 메트릭 쿼리 모델 묶음(아래 a~c) | 단위 | C-290 |
| T-UI-135a | (C-295 (2)) 쿼리 모델(`features/metrics/model.test.ts`): API 상한 사전 검사, 요청 항목, 필터 값 추가·삭제 상한 | 단위 | C-290 |
| T-UI-135b | (C-295 (2)) URL 형식(`model.test.ts`): `mq` 왕복, 잘못되거나 긴 값은 null(빈 탐색) | 단위 | C-290 |
| T-UI-135c | (C-295 (2)) 범례·선(`model.test.ts`): null 스텝을 0으로 세지 않는 범례 값, 그룹 이름, 공유 격자 정렬·쿼리 글자·20개 상한, 드롭 사유 문구 | 단위 | C-290 |
| T-UI-136 | (C-295 (2)) 메트릭 탐색 화면 묶음(아래 a~g) | 컴포넌트 | C-290 |
| T-UI-136a | (C-295 (2)) 탐색 빈 상태(`features/metrics/MetricsExplorerPage.test.tsx`): 쿼리가 없으면 묻지 않고 시작 안내 | 컴포넌트 | C-290 |
| T-UI-136b | (C-295 (2)) URL 쿼리(`MetricsExplorerPage.test.tsx`): URL 범위·쿼리를 그대로 묻고 차트와 범례 표 | 컴포넌트 | C-290 |
| T-UI-136c | (C-295 (2)) 메트릭 고르기(`MetricsExplorerPage.test.tsx`): 고르면 실행하고 URL에 쓰며, 빈 둘째 쿼리는 보내지 않음 | 컴포넌트 | C-290 |
| T-UI-136d | (C-295 (2)) 요청 오류(`MetricsExplorerPage.test.tsx`): 오류 상태와 다시 시도 | 컴포넌트 | C-290 |
| T-UI-136e | (C-295 (2)) 부분 결과(`MetricsExplorerPage.test.tsx`): 쿼리 하나의 오류·그룹 잘림·저장소 드롭 알림 | 컴포넌트 | C-290 |
| T-UI-136f | (C-295 (2)) 시리즈 없음·잘못된 URL(`MetricsExplorerPage.test.tsx`) | 컴포넌트 | C-290 |
| T-UI-136g | (C-295 (2)) XSS 시드(`MetricsExplorerPage.test.tsx`): 그룹 값은 텍스트로 | 컴포넌트 | C-290, SEC-61 |
| T-UI-137 | (C-295 (2)) 메트릭 쿼리 위젯 묶음(아래 a~c) | 단위·컴포넌트 | C-290 |
| T-UI-137a | (C-295 (2)) 위젯 정의(`features/custom-dashboards/MetricQueryWidget.test.tsx`): 서버 규칙과 같은 엄격 파싱과 직렬화 | 단위 | C-290 |
| T-UI-137b | (C-295 (2)) 위젯 패널(`MetricQueryWidget.test.tsx`): 메트릭 없는 새 위젯은 추가 불가, 저장 형식은 기본값 생략 | 단위 | C-290 |
| T-UI-137c | (C-295 (2)) 위젯 표시(`MetricQueryWidget.test.tsx`): 대시보드 범위로 쿼리를 묻고 오류·드롭을 위젯 안에, XSS 시드 무해 | 컴포넌트 | C-290, SEC-61 |

### A.19 통합 모니터링 내비게이션: 영역 메뉴·엔터티 선택·데이터베이스 영역 (ADR-0011 C-293·C-295 (5))

영역 메뉴(15 §3.3), 상단 바의 영역별 엔터티 선택(15 §3.2), 데이터베이스 목록·요약(15 §9.22)의 시험. 모두 Vitest(`pnpm -C ui test`, HTTP 경계는 `test/apiStub.ts`), 역할별 메뉴의 E2E 기대표는 `ui/e2e/specs/roles.spec.ts`(T-E2E-roles-1~3, 영역 순서 포함), XSS 순회 계획은 `ui/e2e/fixtures/xssSeed.ts`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-150 | (C-295 (5)) 역할별 영역 메뉴(`routes/areas.test.tsx`): docs/16 §7.10·15 §3.3에서 쓴 기대표(레지스트리에서 읽지 않음)와 영역·항목·순서가 같음(조회자·운영자·관리자, `listed` 조회자는 라우팅 없음), 인프라는 화면이 영역을 달아도 숨김, 항목 하나인 영역은 머리 없이 링크 하나·둘 이상은 `section aria-labelledby` + `h2`, 마지막 영역 표시 하나, 새 항목(`/databases`·`/metrics`·`/admin/integrations`, 짧은 이름 "DB monitoring") | 단위·컴포넌트 | C-293, SEC-49 |
| T-UI-151 | (C-295 (5)) 라우트별 영역과 엔터티 선택(`routes/areas.test.tsx`): 메뉴·상세 화면의 영역, 영역 없는 화면은 내 계정·검색·버전·라이선스 넷, 앱 라우트는 로그 화면만 APM 밖, `entitySelectorOf`: APM 화면·앱 라우트 앱, 데이터베이스 DB, 그 밖 없음, 찾을 수 없는 화면은 `/apps/:appId` 아래에서만 앱 | 단위 | C-293 |
| T-UI-152 | (C-295 (5)) 상단 바 엔터티 선택(`routes/areas.test.tsx`): 전체 현황·알림·관리·대시보드는 선택 없음(환경·시간 유지, 묶음 이름 "Environment", 엔터티 요청 0), APM·로그는 앱 선택, 데이터베이스는 DB 선택("All databases", 고르면 `/databases/:id` + 전역 키, 이름 표시·강조, "All"로 목록), 200개 넘으면 서버 검색과 "처음 200개" 줄, 조직 목록 뒤 `team=` 전송 | 컴포넌트 | C-293 |
| T-UI-153 | (C-295 (5)) 데이터베이스 목록(`features/databases/DatabasesPage.test.tsx`): 로딩(`aria-busy`), 빈 목록(조회자: 생기는 방법만, 관리자: 등록 다음 단계 → `/admin/integrations`), 조직 필터 때문에 빔(+ 모든 조직), 오류 + 다시 시도, 데이터(이름순, 종류·주소·모니터링 배지·클러스터 알약·사용 서비스 2개 + "+N more"·앱 대시보드 링크·보고 없음·셀 단위 실패·요약 줄), 관리자 행 설정 링크, 종류·모니터링 필터와 필터 지우기, 서버 검색(300ms 뒤 한 번, 행 유지, 결과 없음은 검색 상자 유지), 1,000행 상한과 안내, 관계 조회는 처음 25행만, 연결 점검 읽기 실패 경고와 "Monitored", 점 없는 모니터링 DB "No recent check", 모니터링 없으면 점검 요청 0, XSS 시드는 텍스트·`title` 없음 | 컴포넌트 | C-293, SEC-60 |
| T-UI-154 | (C-295 (5)) 데이터베이스 하나(`features/databases/DatabasePage.test.tsx`): 발견된 DB의 식별(주소·식별 키·경로·조직·별칭·소속 클러스터 링크)·태그·사용 서비스(현재 앱 이름 링크·이름만)·호스트·클러스터, 조회자는 켜는 법 안내만, 관리자는 등록 버튼, 모니터링 DB는 그 주소 하나의 마지막 점검(필터 `db_instance`), 15분 점검 없음·읽기 실패 문구, 클러스터 구성원 링크, 찾을 수 없음(404·다른 종류·형식 틀린 id는 요청 없이) + 목록으로, 오류 + 다시 시도, 관계 읽기 실패는 그 카드만, XSS 시드 | 컴포넌트 | C-293, SEC-60 |
| T-UI-155 | (C-295 (5)) 메뉴의 키보드·화면 낭독기(`routes/areas.test.tsx`): ↑/↓/Home/End 이동(접힌 영역 항목 건너뜀), →로 펼침·←로 접기, 항목에서 ←는 영역 머리, 항목 하나인 영역은 그대로, 지금 항목 `aria-current="page"`·지금 영역 머리의 "(current area)", 접은 메뉴는 접기 단추 없음·모든 항목 보임 | 컴포넌트 | C-293 |
| T-UI-156 | (C-295 (5)) 앱 없는 라우트의 앱 화면(`routes/areas.test.tsx`): 볼 수 있는 최근 앱(없어진 앱 건너뜀)의 같은 화면으로 연결(전역 키 유지)과 "Opens <앱> <환경>", 쓸 수 있는 최근 앱이 없으면 흐린 항목과 "전체 현황에서 애플리케이션을 고르세요", `fallbackApp` 순서 | 컴포넌트·단위 | C-293 |
| T-UI-157 | (C-295 (5)) 1366×768(`routes/areas.test.tsx`): 역할마다 기본 접힘에서 관리 머리까지의 메뉴 높이 ≤ 676px(두 줄·한 줄 안내 포함, shell.css 치수), 상단 바의 엔터티 선택은 언제나 하나 | 단위·컴포넌트 | C-293, F-U16 |
| T-UI-158 | (C-295 (5)) 데이터베이스 호출(`api/databases.test.ts`): 엔터티 API 경로·`kind`·`limit` 200 상한·`q` 128자·`team`·커서, 64비트 id 문자열(숫자 id·필수 필드 빠짐·봉투 없음은 `invalid_response`), 서버 오류 통과, 하나 조회(다른 종류·404·400 `entityId invalid`·형식 틀린 id는 찾을 수 없음), `monitored`·`sources`로 모니터링 판정, 관계(엔터티에서 본 방향, `truncated`, 서비스 중복 제거), `argos_integration_status` 조회 본문(15분, `item=connection`, `last`·`max`, `db_instance`, 주소 하나 필터, CSRF)과 마지막 값 해석(0~3, 그 밖 unknown, 점 없음), 쿼리 오류, 병합(`none`·미조회), 종류 별칭·식별 키 분리 | 단위 | C-293, SEC-60 |
| T-UI-159 | (C-295 (5)) DB 선택 컴포넌트(`components/DatabaseSelect.test.tsx`): "All databases" 먼저·이름순·고른 DB 유지(중복 없음), 선택·"All" 콜백, 이름·주소 로컬 검색과 서버 검색 위임, "처음 200개" 줄, XSS 시드 텍스트·`title` 없음 | 컴포넌트 | C-293, SEC-60 |

### A.20 범용 메트릭 모니터 (ADR-0011 C-292·C-295 (3))

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-130 | (C-295 (3)) 규칙 JSON(`alert/rule/RuleCodecMetricQueryTest`·`templates/DefaultTemplatesTest`): `metric_query` 규칙의 쿼리(이름·필터 키 순·시간·공간 집계·group-by 순서), 기본값(창 5분·min_samples 0·avg·avg), 정규 JSON 왕복과 다른 지표 규칙의 정규 JSON 불변(`query` 없음), 대상 `metric`만(앱·env·ids·인스턴스 단위·증거 수집 400), 창 1분~24시간, 쿼리 검사 전부(필수·객체·모르는 필드·이름 형식·필터 ≤ 20 키·값 1~32개·256자·제어 문자·시간 count·공간 last 불가·group-by ≤ 4·중복·내장 라벨 6종), 라벨 키 = group-by 키 400, `db_status` 템플릿(서버 범위 수동, last·max·`db_instance`, ≥ 1 경고·≥ 2 위험, 3도 위험) | 단위 | C-292, F-S06 |
| T-SV-131 | (C-295 (3)) 평가의 순수 부분(`alert/metric/MetricQueriesTest`): 한 평가의 쿼리(창 = 지금 이전 window, 단계 자동), 그룹 값 = 단계를 시간 집계로 다시 모은 값(avg·min·max·sum·last·count, 값 없음 null), 결과 순서·group-by 순서, 단위 키(`query`·`group:` 16진 16자, 순서 무관·값 경계 충돌 없음·≤ 64자), 표시 텍스트 ≤ 256자, 단위별 값 형식 | 단위 | C-292 |
| T-SV-132 | (C-295 (3)) 그룹별 단위(`alert/engine/MetricQueryEngineTest`): 상태 2인 그룹만 critical FIRING, 이벤트 `target_kind` metric·그룹 텍스트·`group_values`, 통지 라벨에 그룹 값·`metric` metric_query·`target_type` metric, 변수 `metric` = 질의한 메트릭·`group`, 그룹 라벨에 맞는 정책이 라우팅, 전이 리스너가 장애 선언 표시를 받음, 상태 행 `group_values`, 규칙 상태 ok·그룹 2·알림 1·단위, 활성 알림의 그룹 | 단위 | C-292, C-274 |
| T-SV-133 | (C-295 (3)) 60초 주기(`MetricQueryEngineTest`): 주기 안 두 번째 평가는 쿼리 없음, 60초 뒤 다시, principal 없이 호출, 창 5분 | 단위 | C-292 |
| T-SV-133a | (C-295 (3)) 미리보기(`alert/MetricQueryRulesTest`): 요청 사용자의 principal로 쿼리 한 번, 버킷 ≥ days × 1440 / 300분, 그룹별 발화(그룹 포함)·값 큰 순 그룹·그룹 수·단위, 거부된 쿼리 400 `query`/`invalid_query`, 저장소 실패·없음 503 | 단위 | C-292, F-S06 |
| T-SV-134 | (C-295 (3)) 사라진 그룹(`MetricQueryEngineTest`): `no_data: warn`이면 그 그룹만 NO_DATA(사유 no_data)·복귀 시 data_returned, `ignore`면 FIRING 유지·다른 그룹이 보고하는 동안 24시간 뒤 RESOLVED(target_gone, 통지)·메모리와 `alert_states`에서 삭제, OK 그룹은 바로 삭제, 쿼리가 시리즈를 하나도 주지 않으면 만료 없음·상태 no_series | 단위 | C-292 |
| T-SV-135 | (C-295 (3)) 저장소 오류(`MetricQueryEngineTest`): 발화 뒤 예외는 어떤 단위도 바꾸지 않음(FIRING 유지·RESOLVED 없음), 상태 error/query_failed(예외 메시지 미노출)·마지막 성공 < 마지막 시도, 거부된 쿼리 invalid_query(저장소 문구), 복구 뒤 정상 해소·상태 ok, 저장소 없음 store_unavailable·단위 0 | 단위 | C-292 |
| T-SV-136 | (C-295 (3)) 그룹 상한·없는 메트릭(`MetricQueryEngineTest`): 600그룹(truncated)이면 앞 500개만 평가·상태 group_limit·결과 밖 FIRING 단위를 사라짐으로 다루지 않음(25시간 뒤에도 유지), 없는 메트릭은 상태 no_series·단위·이벤트 없음 | 단위 | C-292 |
| T-SV-137 | (C-295 (3)) 규칙 상한(`MetricQueryEngineTest`): 활성 규칙 201개면 생성 순 200개만 쿼리, 201번째는 rule_limit | 단위 | C-292 |
| T-SV-137a | (C-295 (3)) API 상한·복제(`MetricQueryRulesTest`): 201번째 생성 400 `limit_exceeded`(`metric`/`max_metric_query_rules`)·저장 없음, 변경은 자기를 세지 않음, 복제 400 `metric_query_rule` | 단위 | C-292 |
| T-SV-138 | (C-295 (3)) 점검 중 나타난 그룹(`MetricQueryEngineTest`): 규칙을 덮는 모든 앱 창 안에서 새 그룹이 FIRING(이벤트 `maintenance_id`, 통지 없음), 창이 끝나면 "점검 뒤에도 발화 중" 한 번(그룹 라벨 포함) | 단위 | C-292, C-285 |
| T-SV-139 | (C-295 (3)) 깜빡임·재기동·쿼리 변경(`MetricQueryEngineTest`): for 2분에서 1분마다 오가는 값은 발화 없음, 유지되면 한 번 발화, 좋은 1분 뒤 다시 나쁘면 유지·좋은 2분이면 해소; 재기동 뒤 `alert_states.group_values`로 복원한 그룹의 RESOLVED가 그룹 라벨을 가짐; group-by가 바뀌면 활성 그룹 RESOLVED(rule_disabled)·삭제, 필터만 바뀌면 유지 | 단위 | C-292, F-S17 |
| T-SV-139a | (C-295 (3)) 실서버(`alert/MetricQueryAlertIT`): 실제 PostgreSQL·ClickHouse 위 서버에서 DATABASE 엔터티 2개와 `argos_integration_status` 점을 `MetricSink`로 쓰고 `db_status` 규칙을 규칙 서비스로 만든 뒤 평가: 상태 2인 DB만 FIRING(이벤트·상태 행 `group_values`, 이벤트 목록 읽기 경로의 그룹, 활성 알림의 그룹, `target_kind` metric), 규칙 상태 ok·그룹 2·알림 1, 건강한 DB 전이 없음, 값을 0으로 쓰면 RESOLVED, 미리보기 그룹 2 | 통합 | C-292 |
| T-UI-140 | (C-295 (3)) 규칙 편집기(`features/alerts/rules/MetricQueryEditor.test.tsx`): 메트릭 쿼리를 고르면 대상 칸 대신 쿼리 칸(창 5분·최소 표본 비활성), 저장 본문(대상 metric·앱 없음·쿼리·min_samples 없음) | 컴포넌트 | C-292, F-U09 |
| T-UI-140a~c | (C-295 (3)) 폼 모델(`rules/metricQueryForm.test.ts`): 빈 쿼리·저장된 규칙의 쿼리·요청 본문, 서버와 같은 검사(이름·창·필터 키·값·중복·상한·group-by 상한·내장·중복·라벨 충돌·증거 불가), 서버 상세 `query.*` → 칸, 템플릿 차이의 query(필터 순서 무관) | 단위 | C-292 |
| T-UI-141 | (C-295 (3)) 추천(`MetricQueryEditor.test.tsx`): 메트릭 이름·필터 키·값·group-by 키 추천이 메트릭 목록 API에서(XSS 시드는 텍스트), 메트릭 정보(시리즈 수), Enter로 목록 밖 값, 형식이 틀린 키는 안 넣음, 목록 API 실패 시 안내와 입력 유지 | 컴포넌트 | C-292, SEC-61 |
| T-UI-142 | (C-295 (3)) 미리보기(`MetricQueryEditor.test.tsx`): 그룹 수·잘림 안내·발화 항목의 그룹 텍스트, 요청 규칙의 metric_query·대상 metric | 컴포넌트 | C-292 |
| T-UI-143 | (C-295 (3)) 이력(`features/alerts/history/metricGroup.test.tsx`): 앱 칸 "Metric query", 대상 `data-target-type` metric과 그룹 값 쌍(순서·XSS 시드 텍스트), 그룹 값 없으면 대상 이름, 빈 그룹은 렌더 없음 | 컴포넌트 | C-292, SEC-61 |
| T-UI-144 | (C-295 (3)) 평가 상태(`MetricQueryEditor.test.tsx`): 저장된 규칙의 상태 알림(오류 색·그룹·알림 수·쿼리 ms·서버 문장 텍스트), 규칙 목록의 메트릭 쿼리 묶음(앱 묶음 뒤)·질의한 메트릭·"<키>별"·상태 알약 | 컴포넌트 | C-292, F-U09 |

### A.21 서버 내장 통합 실행기와 DB 모니터링 대상 (ADR-0011 C-287·C-295 (4), SEC-100)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-140a~i | (C-295 (4)) 대상 필드 검증(`integrations/TargetRulesTest`): a 호스트(DNS 이름·IPv4·IPv6·괄호, 끝 점·대소문자, DNS 조회 없음, URL 구조 문자·미지정·멀티캐스트·브로드캐스트·존 거부) / b 포트 기본값·Oracle 서비스 필수/금지·초기 DB·계정·비밀번호(제어 문자·256자, 빈 값 거부) / c TLS 모드(업체별: require는 Oracle 불가, native_encryption은 Oracle만, CA 번들은 verify_full만, 약해짐 판정) / d variant(Aurora는 PostgreSQL·MySQL만, RDS는 Oracle 포함), AWS 필드는 AWS만, 클러스터는 리전 필요, 엔드포인트는 클러스터 필요, 클러스터 정체성·엔터티 id·별칭 키 / e 경고(클러스터·리더·사용자 지정 엔드포인트, 자체 운영인데 RDS 호스트) / f 드라이버 선택(auto·shipped·jar 이름, 경로 거부) / g CA 번들(인증서만·개인 키 거부·1~500개·1 MiB·정규화, 번들 변경은 목적지 변경) / h 같은 목적지 판정(업체·호스트·포트·서비스·계정·TLS) / i 오류의 필드·코드 | 단위 | C-295, SEC-100 |
| T-SV-141a~e | (C-295 (4)) 연결 계획(`integrations/jdbc/ConnectionPlanTest`): 업체별 URL·드라이버 속성, 비밀번호는 URL·설정 사본에 없음, PostgreSQL verify-full + JVM 신뢰 저장소·GSS 끔·읽기 전용, SQL Server 속성 주소·SQL 인증·ApplicationIntent 없음, MySQL VERIFY_IDENTITY·LOCAL INFILE·역직렬화·다중 문장·공개 키 조회 끔, Oracle TCPS + DN 일치·네이티브 암호화 REQUIRED(SHA1 포함), CA 번들 = 드라이버별 유일한 신뢰 저장소(PEM·PKCS#12, POSIX 0700·0600, 정리) | 단위 | C-295, SEC-100 |
| T-SV-142a~d | (C-295 (4)) 실패 분류(`jdbc/FailureClassifierTest`): a 업체 SQL 상태·오류 코드(인증·잠금·DB·서비스·연결 수·TLS 요구·드라이버 불일치 ORA-28040·MySQL 1251) / b 예외 사슬(호스트 없음·거부·시간 초과·인증서 검증·TLS, 메시지에만 원인이 있는 SQL Server, 순환 사슬) / c 상세는 한 줄 300자에 비밀번호(평문·URL 인코딩·`password=` 꼴) 없음 / d 쿼리 실패는 연결이 끊긴 경우만 연결을 닫음 | 단위 | C-295, SEC-100 |
| T-SV-143a~e | (C-295 (4)) 드라이버(`jdbc/DriverRegistryTest`, 시험 시 컴파일한 대역 드라이버): a 폴더 없음 = 포함된 PostgreSQL·SQL Server만, 지원 서버 버전 / b 업체마다 여러 버전, 서버 버전에 따른 자동 선택(Connector/J 8.0은 5.6·5.7, 9.x는 8.0+), 버전 모름 = 최신, 명시 선택·없는 선택, SHA-256, 무시한 jar(MariaDB·드라이버 아님), 격리 클래스로더(부모 플랫폼, 서버 클래스 안 보임) / c Oracle ojdbc8 19.x와 ojdbc11 23.x, orai18n은 같은 주 버전에만, jar가 바뀌면 세대 증가 / d POSIX 그룹·타인 쓰기 가능 jar는 driver_insecure / e 지원 표 | 단위 | C-295, SEC-100 |
| T-SV-144a~i | (C-295 (4)) 실행기 핵심(`runner/IntegrationRunnerTest`, 가짜 대상·세션·카탈로그·싱크): a 연결 재사용·항목 실행마다 `argos_integration_status` 점 하나(값·`item`·엔터티·GAUGE·단위 1)·상태·서버 버전 기억·DATABASE 엔터티 태그 / b 실패: 이유·힌트, 백오프 5초에서 두 배·최대 5분(10% 퍼짐), 성공하면 초기화 / c 비밀번호 복호화 불가 = 접속 시도 없음, 꺼진 대상은 실행 안 함 / d 바뀐 대상은 바로 다시 연결, 지운 대상은 연결 닫음·상태 없음 / e Aurora 클러스터 엔터티·member_of·엔드포인트 별칭, 엔드포인트 변경·삭제 때 별칭 제거 / f 거부된 세션 설정 경고, 서버 버전에 없는 설정은 사실만, 서버 버전을 지원하지 않는 드라이버 경고 / g 항목 중 연결이 끊기면 닫고 5초 뒤 재시도 / h 주기는 운영자 값, 최소 아래로 안 감, connection 항목은 못 끔 / i 동시에 최대 8개 대상 | 단위 | C-295 |
| T-SV-145a~d | (C-295 (4)) 연결 시험(`runner/ConnectionTesterTest`): a 단계·서버 버전·드라이버 지원·세션 닫음 / b 드라이버 없음은 드라이버 단계 실패, 로그인 거부는 접속 단계 실패(이유·힌트·상세) / c 클러스터 엔드포인트·거부된 설정·지원 밖 서버 버전 경고 / d connection 항목의 버전 해석(PostgreSQL 9.6·10+, SQL Server 11, Oracle 11.2, MySQL 5.6)·지원 하한·Oracle 문장에 X$·V$ 없음 | 단위 | C-295 |
| T-SV-146a~e | (C-295 (4)) 실 DB 연결 시험(`integrations/IntegrationConnectIT`, Testcontainers PostgreSQL 16·SQL Server 2022 다이제스트 고정, 무작위 비밀번호): a PostgreSQL 비슈퍼유저 성공·버전 16·포함 드라이버 지원·읽기 전용·문장/잠금 타임아웃·프로그램 이름 / b 틀린 비밀번호 auth_failed·닫힌 포트 connect_refused·없는 호스트 dns_failed·TLS 없는 서버에 verify_full tls_unsupported / c SQL Server TLS(검증 없음) 성공·버전 16·잠금 타임아웃·프로그램 이름 / d SQL Server 자체 서명 인증서에 verify_full tls_verification_failed·틀린 비밀번호 / e MySQL·Oracle jar 없음 driver_missing. 결과 어디에도 비밀번호 없음 | 통합 | C-295, SEC-100 |
| T-SV-147a~g | (C-295 (4)) 관리 API 종단(`integrations/IntegrationsApiIT`, 실제 서버·PG·CH, 감시 대상은 시험 PG의 비슈퍼유저 계정): a 검증 400(필드·코드) / b 생성 201·`password_set`만·PG 봉투·감사·실행기 연결 상태 ok·서버 버전·드라이버 / c 이름 변경은 비밀번호 유지, 호스트 변경·약한 TLS는 재입력 400, 강한 TLS 허용, 이름·인스턴스 중복 409, 감사 `password_changed` / d 시험: 같은 목적지는 저장된 비밀번호, 틀린 비밀번호 auth_failed(본문에 없음), 다른 호스트 400 / e 드라이버(포함 PostgreSQL·SQL Server, 사용 대상, 깨진 MySQL jar의 SHA-256)·항목 카탈로그 / f 목록·삭제 204·404·감사 / g `/databases/{entityId}/monitoring`: 관리자 ok·항목 상태(비밀 없음), 볼 수 없는 조회자 404, 비DB 404, 형식 오류 400 | 통합 | C-295, C-289, SEC-100 |
| T-SV-149a~c | (C-295 (4)) 코드 규칙(`integrations/IntegrationRulesTest`, 위반 픽스처 포함): a 이식 경계(핵심은 JDK·SLF4J·JSpecify·entity.api·metricstore.api만, Spring·다른 서버 패키지 없음) / b `FixedSql.of`는 정적 초기화에서만 / c 문장 생성·실행은 `TargetConnection`에서만 | 아키텍처 | C-295, SEC-100 |
| T-SEC-100a~d | (SEC-100) 실제 로그인 세션(`security/integrations/IntegrationTargetSecurityTest`): a 조회자·운영자 403(엔드포인트 9개)·익명 401 / b 마스터 키 없음 409 `secret_unavailable` / c 응답·PG 행·감사·서버 로그에 시드 비밀번호 0, 열은 `v1:` 봉투 / d 다른 목적지로의 시험·변경은 비밀번호 없이 접속 전 400(가로챌 포트에 연결 0) | 보안 | SEC-100 |
| T-UI-145a~e | (C-295 (4)) 목록·드라이버(`features/admin/integrations/AdminIntegrationsPage.test.tsx`): a 이름·엔진·variant·주소·서비스·암호화·상태와 이유(번역)·개수, 드라이버 패널 / b 목록 오류에도 드라이버 패널 동작 / c 수집·운영자 텍스트는 텍스트로(XSS 시드) / d 요청 본문(빈 선택 필드·자체 운영의 AWS 필드·유지 비밀번호 제외, 시험은 이름·항목 없음과 `target_id`) / e 빈 목록 안내·드라이버 실패는 패널 안 | 컴포넌트·단위 | C-295, SEC-60 |
| T-UI-146a~d | (C-295 (4), SEC-100) 등록 폼: a 업체별 칸(Oracle 서비스·네이티브 암호화, Aurora는 Oracle 불가, AWS 칸, 폴더 드라이버 선택, 약한 암호화 경고) / b 연결 시험 본문과 단계·서버 버전·드라이버 지원·경고 / c 서버 필드 오류 표시, 닫은 뒤 DOM에 비밀번호 없음 / d 수정은 저장된 비밀번호 유지, 목적지가 바뀌면 저장이 비밀번호를 기다림, 보낸 본문에 비밀번호·CA 번들 없음 | 컴포넌트 | C-295, SEC-100 |
| T-UI-147a~b | (C-295 (4)) 상세·삭제: a 항목별 상태·이유·힌트·사실·DB 메시지(텍스트), Escape로 닫기 / b 이름을 다시 입력해야 DELETE | 컴포넌트 | C-295 |

### A.22 DBM 코어 (ADR-0011 C-306)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-150a~f | (C-306, C-297) 쿼리 서명(`dbm/text/SqlSignaturesTest`): a 표(엔진별 원문·바인드 표기 `$1`·`:1`·`:name`·`@P0`·SQL Server 선언 머리·주석·IN 목록 → 같은 서명·같은 텍스트, 리터럴 없음) / b 다른 쿼리·대소문자·`@@`·`::type`은 다름 / c 유틸리티 문장 PASSWORD 리터럴 마스킹 / d `<unparsed>`(원문 없음, 키별 서명)·16,384자 절단·첫 키워드 / e 부호 없는 10진 왕복 / f 에이전트 정규화문 재서명 = DB 서명(APM 연결 전제) | 단위 | C-306 |
| T-SV-151a~f | (C-306) 증가분 엔진(`dbm/DeltaEngineTest`): a 첫 폴링 기준선·증가분 / b 재생성(호출 수 감소·entrySince 변화) = 현재 값 / c 재설정 시각 변화·15분 초과 간격·시계 역행 = 기준선 / d 새 행(entrySince 뒤·잘리지 않은 두 폴링)은 전체, 아니면 기준선 / e 엔진 열 증가분·present 비트(`bit()`)·오류 비트 63·감소·NaN 음수 없음 / f 30분 미관측 정리·20,000 상한(untracked)·clear | 단위 | C-306 |
| T-SV-152 | (C-306) 상위 200 + 기타(`dbm/TopQueriesTest`): 총 시간 상위 200 서명의 행 유지, 나머지·서명 0은 기타 행, 호출·시간·엔진 열 합 보존 | 단위 | C-306 |
| T-SV-153a~c | (C-306) 계획(`dbm/text/PlanDocumentsTest`): a PostgreSQL Filter·Index Cond 리터럴 마스킹, 노드 표(부모·깊이·인덱스·대상·비용) / b 계획 서명은 리터럴·비용·행 추정에 불변, 구조에 민감, 엔진 해시 우선 / c MySQL attached_condition·Oracle 조건절·SQL Server 값 마스킹, 읽지 못한 문서는 버림 | 단위 | C-306 |
| T-SV-154a~c | (C-306) 운영 식별자·XML(`dbm/text/IdentifiersAndXmlTest`): a 클라이언트 주소 off·masked·full(포트 제거) / b 비밀 이름 설정 `****`·제어 문자 제거·길이 상한 / c 데드락 보고서 마스킹(inputbuf·frame 리터럴, 엔티티 확장 없음, 주석 제거), 닫히지 않은 문서는 버림 | 단위 | C-306 |
| T-SV-156a~b | (C-306) 활성 세션 분석(`dbm/ActivityAnalysisTest`): a 차단 사슬의 근원 차단자·차단 수·최장 차단·최장 쿼리·트랜잭션 열린 채 대기·대기 묶음별 활성 세션(대기 없음 = CPU), 배경 프로세스 제외 / b 대기 순환의 근원(가장 작은 id), 1,000세션 초과 시 차단자 먼저·잘림 표시 | 단위 | C-306 |
| T-SV-157a~g | (C-306) DBM 코어(`dbm/DbmCoreTest`, 쓰기기 미기동): a 첫 폴링 기준선·서명·DB·사용자별 행·잘못된 행·중복 버림 계수·`needsText` / b 넘침 행·텍스트 없는 행 → 기타 / c `wantsPlan` 쿼리당 시간 60·잘린 텍스트 거부·계획당 샘플 15·문서 10분 1회 / d 계획 비용 변화 카운터(첫 계획 기준선, 2배 이상 새 계획 1회) / e 활성 세션 행·`db_*` 메트릭·데드락 id 중복 제거·`forget` / f `dbm_query_stat` 엔진 열 순서 = `QueryStatColumn`, 문서 테이블 큐 상한 / g 누락 인덱스 제안(이름 정리·키 열 없음·음수 사용 버림 계수·영향 100 상한·200개 상한) | 단위 | C-306 |
| T-SV-158 | (C-306) DB 알림 템플릿 7종(`alert/templates/DefaultTemplatesTest`): 수동 적용·서버 범위 메트릭 쿼리 규칙·`db_instance`별 최대·21 §7 임계값 | 단위 | C-306 |
| T-SV-159a~c | (C-306) 조회 계산(`api/databases/DbmQueriesTest`): a 차단 트리(근원부터 재귀, 중복·순환 1회) / b 인덱스 권장(미사용·접두 중복·유일 인덱스와 같은 열, 유일·기본 키 제외) / c 최적화기 누락 인덱스 제안 → `missing_index` 권장(엔진 순서, 등호·부등호·포함 열, 개선 척도 = 비용 × 영향 × 사용, 100,000 이상 warning) | 단위 | C-306 |
| T-SV-160 | (C-306) 통계 종단(`dbm/DbmCoreIT`, 실제 서버·CH·PG): 싱크 두 폴링 → 증가분 행 → 상위 쿼리·쿼리 상세(시리즈·사용자별)·개요 값 = 넣은 값, 6시간 초과 범위는 1m 롤업에서 같은 합, 텍스트 마스킹·PG 1회 저장, 정렬, 없는 쿼리 404 | 통합 | C-306 |
| T-SV-161 | (C-306) 상위 200 + 기타 종단: 230 쿼리 → 200행 + 기타(서명 "0", 마지막), 합 보존 | 통합 | C-306 |
| T-SV-162 | (C-306) 활성 세션 종단: 스냅숏 수·세션(마스킹 텍스트·주소, 프로그램 이름 → 앱)·차단 트리·차단 요약·대기·스냅숏 목록·쿼리 샘플 일치, `db_blocked_sessions` 기록 | 통합 | C-306 |
| T-SV-163 | (C-306) 계획 종단: `wantsPlan` 60·샘플 15행·문서 1개(ReplacingMergeTree), 계획 보기(마스킹 문서·노드)·쿼리 상세의 계획 목록 | 통합 | C-306 |
| T-SV-164 | (C-306) 설정·인덱스 종단: 첫 스냅숏 이력 없음·변경 이력·비밀 설정 `****`·기본값과 다른 설정, 미사용·중복 인덱스 권장, 최적화기 누락 인덱스 제안 → `missing_index`(열·개선 척도) | 통합 | C-306 |
| T-SV-165 | (C-306) 데드락 종단: 같은 보고서 2번 → 1건, 참여자 SQL 마스킹·서명, 단건의 마스킹 보고서, 없는 id 404 | 통합 | C-306 |
| T-SV-166 | (C-306) APM 연결 종단: USES 관계가 있는 앱의 SQL 사전 문장 → 같은 서명의 쿼리로 연결(관계 없는 앱은 없음), `/apps/{appId}/sql/dbm-links`·호출 서비스·쿼리 상세 services | 통합 | C-306 |
| T-SV-167 | (C-306) 정리·보존: 90일 미사용 텍스트·400일 지난 설정 이력·7일 미확인 연결 삭제(정리 잡), 원본 테이블 TTL 15·30일 | 통합 | C-306 |
| T-SV-168a~f | (C-306) PostgreSQL 종단(`dbm/DbmPostgresEndToEndIT`, PostgreSQL 17 컨테이너 + 실제 서버·CH·PG): a API의 설치 SQL을 슈퍼유저로 실행, API로 대상 등록 → 실행기의 `pg_*` 항목 ok / b 앱의 준비문이 상위 쿼리 행(`$1` → `?`, DB·사용자별 분해) / c 계획 항목의 추정 계획이 쿼리 상세·계획 보기(노드 표)에 / d 행 잠금 사슬 → 활성 세션 스냅숏의 차단 1·근원 차단자 트리·차단 요약·대기 `lock` / e 설정(기본값과 다른 `track_io_timing`)·개요 시리즈·DB 목록 열, 복제 역할 `primary`(첫 읽기는 기준선이라 `role_changed_at` null, C-323) / f 작업량 리터럴의 센티널이 API 응답·CH dbm String 열·PG dbm 행·서버 로그에 0, 감시 비밀번호 0 | 통합 | C-306, SEC-30 |
| T-SEC-101 | (C-306, 21 §6) 저장소: 싱크에 넣은 PII 센티널(SQL 리터럴·계획 필터·데드락 문장과 보고서·인덱스 식·비밀 설정)이 CH dbm 테이블의 모든 String 열과 PG dbm 행에 0 | 통합 | C-306, SEC-30 |
| T-SEC-102 | (C-306) API: 이 시험이 읽은 DBM API 응답 전부에 센티널 0 | 통합 | C-306, SEC-30 |
| T-SEC-103 | (C-306) 로그: 그 실행의 서버 로그에 센티널 0 | 통합 | C-306, SEC-30 |
| T-SEC-104 | (C-306) 운영 식별자: 저장된 클라이언트 주소 = IP 수집 모드(기본 마스킹), 비밀 설정은 `****`만 | 통합 | C-306, SEC-30 |

### A.23 DBM PostgreSQL 수집기 (ADR-0011 C-306)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-190a~e | 수집기 공용 도구(`integrations/collectors/CollectorHelpersTest`): a 카운터 증가분(첫 값은 기준선, 감소는 새 기준선·음수 없음, 시리즈 상한·오래된 기준선 정리) / b 1% 비용 예산(5분 창 3초, 초과 비율만큼 주기 늘림·최대 8배·창 밖 만료·계측 세션) / c EXPLAIN 토큰 버킷(초당 1·폭발 5) / d 메트릭 점(이름·라벨 쌍·값 자르기·비유한 값 버림) / e 대상 상태(LRU·유휴 정리·상한) | 단위 | C-306 |
| T-SV-191 | 대기 묶음 표(`collectors/postgres/PostgresCollectorUnitTest`): 대기 없음·Aurora CPU = CPU, Lock·BufferPin·LWLock = LOCK, IO·WAL·커밋(XactSync 포함) 분류, 9.6 LWLockNamed/Tranche, 모르는 값 = OTHER | 단위 | C-306 |
| T-SV-192 | EXPLAIN 사전 검사(자바 쪽): 평범한 SELECT/WITH/VALUES 하나(FOR UPDATE 허용), DML·INTO·다중 문장·미종결·32,768자 초과·16 미만의 `$n` 거부, 리터럴·주석·달러 인용 안의 키워드는 무시 | 단위 | C-306, SEC-100 |
| T-SV-193a~c | 설치 SQL: a 자체 운영 17(역할 제한·`pg_monitor`·`ALTER SYSTEM track_activity_query_size`·확장·`argos_explain` 소유 함수·PUBLIC 실행 회수·비밀번호 자리표시) / b RDS·Aurora(마스터 사용자, 파라미터 그룹 안내, 소유권 이전용 일시 GRANT·REVOKE, ALTER SYSTEM 없음, Aurora 인스턴스 엔드포인트 안내) / c 9.6(SECURITY DEFINER 함수)·13(스키마별 GRANT)·버전 모름(최신 기준 안내)·인용이 필요한 계정 이름 | 단위 | C-306 |
| T-SV-194a~b | 가리기: a 설정 값(이름이 비밀인 설정 전체, conninfo·명령의 `password=`·`*_key=` 값) / b 문장 텍스트의 `PASSWORD '<리터럴>'`(E'', 겹친 따옴표)·연결 문자열 `password=` 값은 `****`, 자리표시(`$1`·`?`)는 그대로 | 단위 | C-306, SEC-100 |
| T-SV-195a~b | a 항목 목록(6개 `pg_*`, PostgreSQL 전용, 주기·하한, 카탈로그 등록) / b 이유 코드마다 영어 힌트와 en·ko 번역 키 | 단위 | C-306 |
| T-SV-196 | 실서버(`collectors/postgres/PostgresCollectorIT`, 공식 이미지 다이제스트 고정, 기본 9.6·17·18, `-Pdbm.pg.versions=all`이면 9.6·12·14·16·17·18, 한 번에 컨테이너 1개, 무작위 비밀번호): 설치 SQL을 슈퍼유저로 실행 → 비슈퍼유저·역할 기본값(읽기 전용·5초·100ms·30초)·연결 5개·EXPLAIN 함수 소유자·PUBLIC 실행 없음, 미적재 상태에서 쿼리 지표 불가(`pg_stat_statements_not_loaded` + 고칠 SQL)·활동·계획 축소(`pg_query_size_small`) | 통합 | C-306 |
| T-SV-197 | 작은 `track_activity_query_size`: 긴 실행 문장 잘림(텍스트 ≤ 1023바이트·`texts_cut`), 계획은 잘린 텍스트 건너뜀, 설치 SQL의 ALTER SYSTEM이 설정에 `pending_restart` | 통합 | C-306 |
| T-SV-198 | 대상 재시작(사전 적재): 이전 세션 오류는 끊긴 연결(실행기 재연결 분류, 비밀번호 없음), 새 세션에서 전 항목 사용 가능, 카운터 음수 없음·가동 시간 재시작 | 통합 | C-306 |
| T-SV-199 | 쿼리 지표 = `pg_stat_statements`: 두 사용자의 같은 문장 = 같은 queryid 두 행, 호출·시간·행·블록 값 일치, 정규화 텍스트(리터럴·센티널 없음), 많은 행·느린 문장, `statsResetAt`(14+)·`entrySince`(17+), 텍스트는 한 번만 읽음, 유틸리티 문장의 비밀번호 가림 | 통합 | C-306 |
| T-SV-200 | 활동: 세 세션 잠금 사슬(`blockedBy`·Lock 대기·대기자 먼저), 트랜잭션 중 유휴 차단자, 잠자는 문장(14+ `sourceId` = 그 쿼리 행), 시각 = `pg_stat_activity` + 측정한 시계 차, 활동 게이지 | 통합 | C-306 |
| T-SV-201 | 계획: 실행 중 문장 계획 비용 = 슈퍼유저 EXPLAIN, CREATE INDEX + ANALYZE 뒤 Seq Scan → 인덱스, 실행당 최대 5개, 16+ 정규화 텍스트(`$1`, GENERIC_PLAN)와 쿼리 행 `sourceId` | 통합 | C-306 |
| T-SV-202 | 설정·인덱스 = `pg_settings`·`pg_index`: 인스턴스 값 일치, `primary_conninfo` 비밀번호 가림(12+), 기본 키·표현식 인덱스·INCLUDE 인덱스(11+ 키 열만)·스캔·크기, 사용자 테이블 통계 = `pg_stat_user_tables`(살아 있는 행·크기, C-323 순차 스캔 권장의 입력) | 통합 | C-306, C-323, SEC-100 |
| T-SV-203 | 메트릭 = 서버 뷰: 데드락 1건(`db_deadlocks`·DB별), `max_connections`·`db_connections_*`, 잡힌 잠금 모드, 물리 슬롯, 죽은·산 행, WAL 파일(10+), 가동 시간, DB 크기, 실패 그룹 없음·카운터 음수 없음 | 통합 | C-306 |
| T-SV-204 | 수집 중 권한 회수: 숨은 행·세션, 경고 + GRANT 힌트, 오류 아님(10+ `pg_monitor`, 9.6 함수 EXECUTE, EXPLAIN 함수 EXECUTE), 다시 GRANT하면 전 항목 사용 가능 | 통합 | C-306 |
| T-SV-205 | `pg_stat_statements_reset()`: 다음 폴링의 새 `statsResetAt`(14+)·행 감소, 카운터 음수 없음 | 통합 | C-306 |
| T-SV-206 | 확장 없음: 쿼리 지표 경고(`CREATE EXTENSION` 힌트)·검사 불가, 다른 항목은 계속, 설치 단계 재실행 뒤 사용 가능 | 통합 | C-306 |
| T-SV-207 | 큰 `pg_stat_statements`(약 1만 행): 한 폴링이 항목 예산(5초) 안, 텍스트 폴링당 1,000개(나머지 연기), 계속 축출되면 6회 뒤 `pg_stat_statements_evicting` 경고(14+ dealloc, 14 미만 가득 찬 뷰). `[c306-pg-large]` 줄에 행 수·소요 | 통합 | C-306 |
| T-SV-208a~b | 관리형(`collectors/postgres/PostgresManagedIT`, `ARGOS_TEST_AURORA_PG_*`·`ARGOS_TEST_RDS_PG_*`가 없으면 사유와 skip, 사람 확인): a Aurora 감지·전 항목 오류 없음·writer/reader·WAL 디렉터리 안 읽음 / b RDS 감지·힌트가 마스터 사용자 기준 | 통합 | C-306 |
| T-SEC-105 | 모니터링 계정은 쓸 수 없다: 실행기 세션이 DML·DDL·시퀀스·통계 재설정·세션 취소/종료를 거부(25006·42501), 맨 접속도 역할 기본값으로 읽기 전용, 읽기 전용을 꺼도 앱 표 쓰기 권한 없음(15+는 public 스키마 CREATE도 없음), 데이터 변화 없음 | 통합 | C-306, SEC-100 |
| T-SEC-106 | EXPLAIN 함수는 평범한 쿼리만 계획: DML·데이터 변경 CTE·SELECT INTO·두 번째 문장(따옴표·주석·E 문자열 뒤 포함), 사용자 함수(`public.upper` 가리기 포함)·연산자·사용자 함수 뷰·행 보안·사용자 캐스트·`standard_conforming_strings` 꺼짐을 실행 없이 거부(메시지에 문장·센티널 없음), 슈퍼유저 소유·PUBLIC 실행 함수는 수집기가 부르지 않음 | 통합 | C-306, SEC-100 |
| T-SEC-107 | 결과·능력·오류에 비밀번호·원문 SQL 없음: 센티널 문장 실행·거부 중에도 전 항목 결과·힌트·던진 오류에 센티널·비밀번호 0, 싱크 값에 비밀번호 0, 패키지에 로거·콘솔 출력 없음 | 통합 | C-306, SEC-100 |

### A.24 DBM MySQL 수집기 (ADR-0011 C-306)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-220 | 버전(`collectors/mysql/MysqlCollectorUnitTest`): MySQL·MariaDB(`5.5.5-` 접두 포함)·Aurora `VERSION()` 해석, 비교, 8.0 기능은 MySQL 8+만, `SHOW REPLICA STATUS`는 8.0.22·MariaDB 10.5.1부터, 설정 문자열(major.minor = 그 줄의 최신 패치, 10+ = MariaDB, 모름 = 8.4) | 단위 | C-306 |
| T-SV-221 | 대기 묶음 표: 대기 없음 = CPU, InnoDB 행 잠금·메타데이터·표 잠금·뮤텍스·rw-lock = LOCK(redo·binlog·커밋 순서 synch는 COMMIT_LOG), redo·binlog 파일 = COMMIT_LOG, 다른 파일·표 I/O = IO, 소켓 = NETWORK, sleep·계기 꺼짐 = OTHER, Aurora 대기, 이벤트 없을 때 스레드 상태 | 단위 | C-306 |
| T-SV-223a~c | 설치 SQL: a 자체 운영 8.4(연결 3개 계정, PROCESS·REPLICATION CLIENT·`performance_schema.*` SELECT만, 소비자, 무작위 비밀번호로 잠근 EXPLAIN 소유자, 라우터·스키마별 프로시저, 스키마별 REFERENCES, my.cnf·caching_sha2 안내, 단계별 목적·실행자·`requiredFor`, 비밀번호는 자리표시만) / b 버전별(5.7 쓸 수 없는 해시 + MDL 계기, 5.6 `GRANT USAGE ... MAX_USER_CONNECTIONS`·ACCOUNT LOCK 없음·`max_execution_time` 없음 안내, MariaDB `BINLOG MONITOR`·`REPLICA MONITOR`·unix_socket 잠금 계정, 모름 = 8.4, `<schema>` 자리표시) / c RDS·Aurora(마스터 사용자, EXPLAIN 소유자 없음, 소비자 유지 이벤트, 파라미터 그룹·클러스터 파라미터 그룹·인스턴스 엔드포인트 안내) | 단위 | C-306 |
| T-SV-224a~b | a 항목 목록(6개 `mysql_*`, MySQL 전용, 주기·하한, 카탈로그 등록, 기본 켜짐·선택) / b 이유 코드마다 영어 힌트와 en·ko 번역 키 | 단위 | C-306 |
| T-SV-225 | 문장 텍스트: 온전한 샘플 문장 > digest 텍스트(digest 길이에서 `...`로 끝나면 잘림) > 잘린 샘플, 16,384자 상한, 행 키 `schema:digest` | 단위 | C-306 |
| T-SV-226 | 설정: `init_connect`·`init_file`·`init_replica`, 끝이 비밀번호 단어인 이름, secret·token·credential이 든 이름은 값 없이(비밀번호 정책 변수는 그대로), 지속 값은 실행 값과 다를 때만 재시작 대기(ON = 1, OFF = 0) | 단위 | C-306, SEC-100 |
| T-SV-227 | 수집 중 오류: 표·열·권한·DB·루틴 거부 = `privilege_missing`(계정 포함 힌트), 없는 표·열 = `mysql_performance_schema_off`, 프로시저 삭제 = `mysql_explain_procedure_missing`, 타임아웃 = `query_timeout`, 그 밖은 실행기로, 상세는 코드·SQLSTATE만(서버 메시지·센티널 없음) | 단위 | C-306, SEC-100 |
| T-SV-228 | 힌트: `'user'@'host'` 인용, 소비자 고칠 SQL + my.cnf 줄(자체 운영) 또는 재부팅 안내(AWS), REPLICATION CLIENT 또는 MariaDB 감시 권한, digest 표 크기, 텍스트 길이, REFERENCES | 단위 | C-306 |
| T-SV-229 | 비밀번호 리터럴 `'****'`: `IDENTIFIED BY`·`WITH plugin BY|AS`·`BY PASSWORD`·`PASSWORD()`·`SET PASSWORD [FOR]`·`MASTER_PASSWORD`·`SOURCE_PASSWORD`·`PASSWORD =`, 큰따옴표·이스케이프·미종결, 없는 문장은 그대로, 쿼리 지표 텍스트에 적용 | 단위 | C-306, SEC-100 |
| T-SV-230a~c | 실서버(`collectors/mysql/MysqlCollectorIT`, 공식 이미지 다이제스트 고정, 기본 8.4·5.7, `-Pdbm.mysql.versions=all`이면 5.6·5.7·8.0·8.4·9.x·MariaDB 11.4, 한 번에 컨테이너 1개, 무작위 비밀번호, Connector/J는 개발 전용 드라이버 디렉터리): a 설치 SQL을 root로 mysql 클라이언트에서 실행(DELIMITER·프로시저) 오류 없음 / b 1단계 연결기 세션: 서버 버전에 맞는 드라이버(5.x = 8.0.33, 8.0+ = 9.7.0)·읽기 전용 트랜잭션·항목별 능력(계획만 `mysql_text_length_short` 저하, `[mysql-cap]` 줄) / c MariaDB: 전 항목 검사·수집에 CRITICAL·예외 없음, 되는 것을 `[mysql-cap]`로, 메트릭은 모든 묶음을 읽고(OK) 데드락 1건 = `db_deadlocks` 1(`Innodb_deadlocks`)·`mysql_innodb_history_list_length` | 통합 | C-306 |
| T-SV-231 | 쿼리 지표 = digest 표: 호출·시간·행(보낸 + 바뀐)·오류·엔진 열(읽은 행·인덱스 없음·전체 스캔·잠금 시간·정렬·CPU 8.0+)·FIRST_SEEN, 샘플 문장(8.0+) 또는 digest 텍스트, `statsResetAt` = 기동 시각, 느린 문장·실패 문장·큰 결과, 두 번째 폴링은 `LAST_SEEN` 창의 누적값 | 통합 | C-306 |
| T-SV-232 | 활동: 느린 문장(OTHER·텍스트·시작 시각), 트랜잭션 연 채 유휴(IDLE_IN_TRANSACTION·트랜잭션 시작), 행 잠금 사슬 D → C → B(LOCK·`blockedBy`), 5.7+ 메타데이터 잠금 대기(LOCK·`blockedBy` 소유자), 사실 blocked·idle_in_transaction, 5.6은 `NESTING_EVENT_LEVEL` 없는 문장으로 | 통합 | C-306 |
| T-SV-233 | 계획: 원하는 문장의 JSON 계획(형식 1: 9.x도 절차가 `explain_json_format_version = 1`로, 5.7+ 비용, `sourceId` = digest 행), 인덱스 추가 뒤 ALL → ref(새 인덱스), 대상 데이터 불변 | 통합 | C-306 |
| T-SV-234 | 메트릭: `db_connections_used`(Threads_connected)·`db_connections_max`·`db_connection_usage`·버퍼 풀 사용률·읽기 전용·가동 시간, 카운터는 두 번째 폴링부터 증가분, 데드락 1건 = `db_deadlocks` 1(5.6·5.7은 `lock_deadlocks`가 놓쳐도 최근 데드락 시각으로)·`mysql_innodb_deadlocks` = 서버 카운터 증가분, 행 잠금 대기, `mysql_commands{command=select}`, 복제본 아님 | 통합 | C-306 |
| T-SV-235 | 설정 = SHOW GLOBAL VARIABLES(max_connections·버퍼 풀), 센티널을 넣은 `init_connect`는 값 없이, 8.0+ `SET PERSIST`의 출처 persisted·`SET PERSIST_ONLY back_log`의 재시작 대기 | 통합 | C-306, SEC-100 |
| T-SV-236 | 인덱스: 기본 키·유일·보조 인덱스의 열·유일·기본, 스캔 = `table_io_waits_summary_by_index_usage`, 크기(`innodb_index_stats`), 시스템 스키마 없음 | 통합 | C-306 |
| T-SV-237 | digest 표 가득 참(`performance_schema_digests_size=500`): `mysql_digest_table_full` 경고(크기 힌트)·`truncated`·NULL digest 행 = `overflow`, `Performance_schema_digest_lost`, `mysql_digest_overflow_calls` 증가분 | 통합 | C-306 |
| T-SV-238 | digest 표 TRUNCATE: overflow 없음·잘림 없음, 행 호출이 처음부터·새 FIRST_SEEN, 같은 서버 기동 시각 | 통합 | C-306 |
| T-SV-239 | 수집 중 권한 회수: PROCESS → 활동·메트릭 `mysql_process_missing` 저하(GRANT 힌트), `performance_schema` SELECT → `privilege_missing` 경고(코드·SQLSTATE 상세, 예외 없음)·다음 실행은 능력 불가, 다시 GRANT하면 시간 점검을 기다리지 않고 복구 | 통합 | C-306 |
| T-SV-240 | 5.6·5.7 데드락(`collectors/mysql/MysqlCollectorUnitTest`): `SHOW ENGINE INNODB STATUS`에서 최근 데드락 시각 줄만 읽음(5.6·5.7 모양, 없으면 빈 값, 문장 센티널 없음), 폴링마다 `lock_deadlocks` 증가분 또는 그것이 0이고 시각 줄이 바뀌면 1, 첫 폴링은 기준만·아무것도 못 읽은 폴링은 점 없음, 카운터 초기화는 증가 아님, 5.6·MariaDB 10.5 미만 세션 문장은 `NESTING_EVENT_LEVEL` 없이 | 단위 | C-306 |
| T-SEC-108 | 모니터링 계정은 쓸 수 없다: DML·DDL·DB·프로시저 생성, 앱 행·`mysql.user` 읽기, 소비자 변경, digest 표 TRUNCATE, SET GLOBAL, 사용자 생성, GRANT, 저장 함수 실행, 남의 세션 KILL이 거부(1044·1142·1227·1370·1095), 연결 4번째는 1226, EXPLAIN 소유자는 로그인 불가, 대상 데이터·설정 불변 | 통합 | C-306, SEC-100 |
| T-SEC-109a~b | a 수집기 패키지에 로거·콘솔 출력·`getMessage()` 없음(`collectors/mysql/MysqlCollectorUnitTest`) / b 결과·능력·메트릭 점·DBM 싱크 값에 모니터링·root 비밀번호 0(관리자가 `ALTER USER ... IDENTIFIED BY` 실행 뒤에도), 센티널은 문장 텍스트 밖(결과·메트릭·설정·인덱스)에 0(`collectors/mysql/MysqlCollectorIT`) | 단위·통합 | C-306, SEC-100 |
| T-SEC-110a~c | a 자바 사전 검사: SELECT 하나(괄호·앞 주석 허용)만, DML·DDL·CALL·WITH·SET·다중 문장·INTO(OUTFILE·변수)·본문 주석·버전 주석·NUL·부작용 함수·16,384자 초과 거부 / b 프로시저 SQL이 같은 검사·저장 함수·뷰 거부·메타데이터 잠금 1초·EXPLAIN 앞 JSON 형식 1 요청(오류 1193·1243은 건너뜀, MariaDB 절차는 없음)을 담고 라우터는 INVOKER, 스키마 프로시저는 잠긴 소유자(AWS는 CURRENT_USER)(`collectors/mysql/MysqlCollectorUnitTest`) / c 실서버 프로시저: DML·다중 문장·INTO·SLEEP·GET_LOCK·저장 함수(백틱·공백·대소문자·한정 이름)·함수 쓰는 뷰·뷰·주석·CTE·직접 CALL·준비 안 된 스키마·스키마 이름 주입 거부, 함수가 한 번도 안 돌고 데이터 불변, 정의자의 뷰 EXPLAIN이 함수를 돌리는지 `[mysql-sec]`로 기록(`collectors/mysql/MysqlCollectorIT`) | 단위·통합 | C-306, SEC-100 |

### A.25 DBM SQL Server·Oracle 수집기 (ADR-0011 C-306)

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-250a~c | SQL Server 공용 규칙(`collectors/sqlserver/SqlServerCollectorUnitTest`): a 대기 묶음(실행 중·SOS_SCHEDULER_YIELD·병렬 = CPU, `LCK_M_*` = LOCK, PAGEIOLATCH·IO_COMPLETION = IO, WRITELOG = COMMIT_LOG, ASYNC_NETWORK_IO = NETWORK, 무해한 대기 제외) / b 행 키(쿼리 해시 hex:계획 핸들 FNV-64:오프셋)·차단자 목록(음수·자기 자신 제외) / c 조회 범위(직전 폴링 간격의 2배, 5분~6시간) | 단위 | C-306 |
| T-SV-251 | 데드락 보고서: 같은 시각·문서의 행 = 보고서 하나, 희생자·참여자(세션·DB·로그인·프로그램·대기 자원·잠금 모드·입력 버퍼), id `xe:<µs>:<프로세스 id 해시>`가 다시 읽어도 같음, 큰 문서(1 MiB 초과)는 문서 없이, 시각 없는 행은 버림, XE 시각 문자열 | 단위 | C-306 |
| T-SV-252 | 설정·인덱스·계획 도움 함수: 사용 중 값, 설정 값이 다르면 `pending_reconfigure`(동적)·`pending_restart`(정적), 문서화된 기본값·단위, 누락 인덱스 사실 문자열, 버퍼 캐시 적중률, Showplan 루트 비용·행 추정 | 단위 | C-306 |
| T-SV-253a~c | a 버전별 설치 SQL(2022·2025 `VIEW SERVER PERFORMANCE STATE`, 2014~2019 `VIEW SERVER STATE`, 2012는 DB마다 `CREATE USER`·`CONNECT ANY DATABASE` 없음, RDS 마스터 사용자, 모르는 버전은 최신 + 안내, 비밀번호 자리표시) / b 항목 목록(7개 `sqlserver_*`, SQL Server 전용, 주기·하한, 카탈로그 등록) / c 두 엔진 이유 코드마다 영어 힌트와 en·ko 번역 키 | 단위 | C-306 |
| T-SV-254a~b | Oracle 공용 규칙(`collectors/oracle/OracleCollectorUnitTest`): a 대기 묶음(log file·LGWR = COMMIT_LOG, resmgr:cpu = CPU, enq: TX·TM = LOCK, User I/O·System I/O = IO, SQL*Net = NETWORK, 유휴 클래스 = OTHER) / b 세션 상태(ACTIVE, INACTIVE + 트랜잭션 = 트랜잭션 중 유휴)·`SID,SERIAL#`·차단자·`sql_id:plan_hash[:con_id]`·조회 범위 | 단위 | C-306 |
| T-SV-255a~c | a 메트릭 도움 함수(Data Guard 지연 `+DD HH:MI:SS[.f]` → 초, `UNLIMITED` 한도, 버퍼 캐시 적중률) / b 계획 JSON(`V$SQL_PLAN` 행 → 대문자 열 키 객체 배열, 숫자·문자열 이스케이프, null 생략, 비용·행 추정은 첫 값 있는 줄) / c 설정(사용 중 값, 출처 default·alter_system·parameter_file, 기본값, 정적 파라미터의 SPFILE 값이 다르면 재시작 대기) | 단위 | C-306 |
| T-SV-256a | Oracle 설치 SQL(19·11.2·23 `C##` 공통 사용자·PDB 목록 6단계·RDS `rdsadmin_util.grant_sys_object`·모르는 버전·잘못된 이름 거부, 실행 주체 `SYS AS SYSDBA`·RDS 마스터 사용자): 프로파일(세션 5·호출당 CPU 30초·논리 읽기 1천만·로그인 실패 10), `CREATE SESSION`, 허용 뷰마다 GRANT, 11g는 `V$CONTAINERS` 없음·`RESOURCE_LIMIT` 안내, 공통 사용자 `CONTAINER = ALL`·`CONTAINER_DATA` | 단위 | C-306, C-298 |
| T-SV-257a~b | a 버전 번호(점 표기의 첫째·둘째 수)·GRANT 이름(`V$x` → `V_$x`) / b 항목 목록(6개 `oracle_*`, Oracle 전용, 주기·하한, 카탈로그 등록) | 단위 | C-306 |
| T-SV-260 | 실서버(`collectors/sqlserver/SqlServerCollectorIT`, Microsoft 이미지 다이제스트 고정, 기본 2022, `-Pdbm.mssql.versions=all`이면 2017·2019·2022·2025, 한 번에 컨테이너 1개(3 GiB 상한), 무작위 비밀번호): sa로 설치 SQL 실행 → 로그인 권한 = 정확히 CONNECT SQL·서버 상태(2022+ 성능 상태)·VIEW ANY DEFINITION·CONNECT ANY DATABASE, 서버 역할 없음, msdb는 CONNECT·`backupset` SELECT만, 앱 DB 사용자 없음, `argos_deadlocks` 세션 시작, 전 항목 사용 가능, 프로브(버전·권한·데드락 원천) | 통합 | C-306, SEC-100 |
| T-SV-261 | 쿼리 지표 = `dm_exec_query_stats`: 느린 문장 호출 3·시간 ≥ 클라이언트 측정의 30%·논리 읽기·메모리 승인·스필(2017+), 5만 행 문장 행 수, 저장 프로시저 행(스키마·DB·호출 3)과 그 안 문장의 모듈 `dbo.usp_…`, 재설정 시각 = 인스턴스 시작, `DBCC FREEPROCCACHE` 뒤 같은 문장의 새 `entrySince`·호출 1 | 통합 | C-306 |
| T-SV-262 | 활동: 세 세션 잠금 사슬(A 트랜잭션 중 유휴·트랜잭션 시작, B UPDATE·C SELECT는 ACTIVE·LOCK·`LCK_M_*`, B 차단자 = A, C 차단자 ⊆ {A, B}), 실행 중 문장 텍스트, 모니터링 세션 제외, `blocked` ≥ 2 | 통합 | C-306 |
| T-SV-263 | 계획: 캐시된 Showplan XML·루트 비용·행 추정·`query_plan_hash`, `CREATE INDEX` 뒤 같은 문장의 새 계획 해시(새 인덱스 사용) | 통합 | C-306 |
| T-SV-264 | 데드락: 두 세션 교착(1205 한 번) → `argos_deadlocks` 링 버퍼에서 150초 안 보고서(참여자 2·희생자 1·세션 id = 두 세션·DB·로그인·잠금 모드·대기 자원·입력 버퍼·문서), 다시 읽어도 중복 없음 | 통합 | C-306 |
| T-SV-265 | 메트릭 = 서버 값: `db_connections_max` = `@@MAX_CONNECTIONS`, CPU 수, `db_connection_usage` 0~1, DB 상태, 데드락 뒤 `db_deadlocks` ≥ 1, 카운터(배치 요청) 증가분 | 통합 | C-306 |
| T-SV-266 | 설정·인덱스 = `sys.configurations`·카탈로그: `sp_configure` 뒤 RECONFIGURE 전 `pending_reconfigure`·후 새 값, `max server memory (MB)` 값·단위, DB 옵션, 인덱스 열·크기·사용 수·기본 키, 누락 인덱스 제안(`customer_id`) 사실 | 통합 | C-306 |
| T-SV-267 | 수집 중 서버 상태 권한 회수: 이전 능력으로 실행하면 분류된 실패(`privilege_missing`, 예외 없음), 다음 점검에서 쿼리·활동·계획·데드락 사용 불가·메트릭·인덱스 부분(`sqlserver_server_state_missing` + GRANT 힌트, 사용 수 없음), 설정은 계속, 다시 GRANT하면 복구 | 통합 | C-306, SEC-100 |
| T-SV-268 | 외부 SQL Server(`collectors/DbmExternalTargetsIT`, 2012~2016·RDS, `ARGOS_TEST_MSSQL_URL`·`_USER`·`_PASSWORD`가 없으면 사유와 skip, 사람 확인): 기존 모니터링 로그인으로 전 항목 점검·수집 2회, 실패 없음, 비밀번호 0, `[c306-mssql-external]` 줄 | 통합 | C-306 |
| T-SV-270 | 실서버(`collectors/oracle/OracleCollectorIT`, gvenzl 이미지 다이제스트 고정, 기본 Free 23ai, `-Pdbm.oracle.versions=all`이면 23ai·XE 21·XE 18·XE 11, 한 번에 컨테이너 1개(4 GiB 상한), ojdbc11은 드라이버 디렉터리(개발 전용)): `SYS AS SYSDBA`로 설치 SQL 실행(단계의 connectAs도 SYS, DBA는 SYS 뷰 GRANT가 ORA-01031) → GRANT 집합 = 허용 뷰 집합(각 이름이 허용 목록 검사 통과), 시스템 권한은 CREATE SESSION뿐, 역할 없음, 프로파일 한도, 전 항목 사용 가능, 프로브(버전·컨테이너·블록 크기·과한 권한 없음) | 통합 | C-306, C-298, SEC-100 |
| T-SV-271 | 쿼리 지표 = `V$SQLSTATS`: 느린 문장 호출 3·시간·CPU·버퍼 읽기·대기 클래스별 시간·파싱 호출·물리 읽기 바이트, 5만 행 문장 행 수·fetch 수, `sourceId` 형식·컨테이너 이름(12c+), 재설정 시각 = 인스턴스 시작, 공유 풀 비운 뒤 호출 1부터 | 통합 | C-306 |
| T-SV-272 | 설정·인덱스: `ALTER SYSTEM` 값·출처 `alter_system`, `db_block_size`·`processes`·`cursor_sharing` = `V$PARAMETER`(기본값 12.2+), 앱 스키마 인덱스(키 열·유일·기본 키·리프 블록 크기, 사용 수 없음, SYS·SYSTEM 제외) | 통합 | C-306 |
| T-SV-273 | 계획: `V$SQL_PLAN` 행 JSON·비용·행 추정(루트 줄에 없으면 첫 값 있는 줄)·계획 해시, `CREATE INDEX` 뒤 같은 문장의 새 계획 해시와 새 인덱스 | 통합 | C-306, C-298 |
| T-SV-274 | 활동: 행 잠금 사슬 A ← B ← D(A 트랜잭션 중 유휴·시작 시각, B·D ACTIVE·LOCK·`enq: TX`, 차단자 `SID,SERIAL#`), 실행 중 문장 텍스트·통계 키, 컨테이너 이름, 모니터링 세션 제외 | 통합 | C-306 |
| T-SV-275 | 메트릭 = DB 값: `db_connections_max` = `V$RESOURCE_LIMIT` sessions 한도(PDB는 그 뷰가 0행이라 `SESSIONS` 파라미터, `oracle_sessions_limit`), `db_connection_usage` 0~1, 교착(ORA-00060 한 번) 뒤 `db_deadlocks` ≥ 1, Oracle 데드락 보고서는 없음 | 통합 | C-306 |
| T-SV-276 | 수집 중 뷰 권한 회수: 이전 능력으로 실행하면 분류된 실패(`privilege_missing`), 다음 점검에서 활동 사용 불가(`oracle_view_access_missing`, 힌트에 `V$SESSION`), 메트릭 세션 묶음 건너뜀, `DBA_INDEXES` 없으면 `ALL_*`로 줄임(`oracle_index_scope_limited`, 앱 표 인덱스 안 보임), 다시 GRANT하면 복구 | 통합 | C-306, SEC-100 |
| T-SV-278 | 외부 Oracle(`collectors/DbmExternalTargetsIT`, 19c·RDS for Oracle, `ARGOS_TEST_ORACLE_URL`·`_USER`·`_PASSWORD`가 없으면 사유와 skip, 사람 확인): 기존 모니터링 계정으로 전 항목 점검·수집 2회, 실패 없음, 비밀번호 0, `[c306-oracle-external]` 줄 | 통합 | C-306 |
| T-SEC-111 | 모니터링 계정은 쓸 수 없다(SQL Server·Oracle 실서버): 실행기 세션의 INSERT·UPDATE·DELETE·앱 표 SELECT·DDL·`DBCC`·`ALTER SYSTEM`·msdb 작업·라이선스 팩 뷰가 권한 오류(SQL Server 229·262·297·300·2571 등, Oracle ORA-00942·01031), 데이터 불변, Oracle 세션 권한 = CREATE SESSION·역할 없음 | 통합 | C-306, C-298, SEC-100 |
| T-SEC-112a~c | Oracle 뷰 허용 목록(archTest `collectors/oracle/OracleViewAllowListTest`): a `OracleSql` 전 문장(30개 넘음)과 연결 항목 문장이 허용 뷰만 읽고 라이선스 팩 객체 0, 허용 목록 자체에 금지 접두 없음 / b 음성 텍스트 21종(AWR·ASH·SQL Monitor·메트릭 뷰·`DBMS_*`·`X$`·허용 밖 `V$`·`DBA_`·리터럴·주석 안 금지 이름) 전부 잡음 / c 패키지의 `FixedSql`은 `OracleSql` 상수뿐(ArchUnit, 위반 픽스처가 실제로 잡힘) | 아키텍처 | C-298, SEC-100 |
| T-SEC-113 | 결과·로그에 비밀번호·원문 SQL 없음(두 엔진 실서버): 모니터링·앱·관리자 비밀번호가 항목 결과·실패·DBM 기록·메트릭·서버 로그에 0(Oracle 공유 풀의 `CREATE USER … IDENTIFIED BY`를 읽어도), 센티널 문장은 코어로 넘긴 텍스트에만 | 통합 | C-306, SEC-100 |
| T-SEC-113a~b | 수집기의 비밀번호 가리기: a SQL Server `PASSWORD`·`OLD_PASSWORD`·`SECRET = N'…'`(겹친 따옴표·잘린 리터럴) → `'****'` / b Oracle `IDENTIFIED BY …`·`REPLACE …` → `****`, 평범한 문장·`CREATE OR REPLACE`는 그대로 | 단위 | C-306, SEC-100 |
| T-SEC-114a~b | 설치 SQL 최소 권한: a SQL Server 서버·DB 역할 없음, 객체 GRANT는 `msdb.dbo.backupset` SELECT뿐, CONTROL·ALTER·IMPERSONATE·sysadmin 없음 / b Oracle GRANT 집합 ⊆ 허용 뷰 ∧ ⊇ 각 항목의 필요 뷰(11.2~23 × 자체 운영·RDS × 로컬·공통 사용자), 카탈로그 역할·ANY 권한·DBMS 패키지·라이선스 팩 없음 | 단위 | C-306, C-298, SEC-100 |

### A.26 데이터베이스 영역 화면 (ADR-0011 C-306)

데이터베이스 모니터링 2단계 화면(21 §8, 15 §9.22.1)의 시험. Vitest(`pnpm -C ui test`, HTTP 경계는 `test/apiStub.ts`, 응답은 생성 타입(`DbmWire`, `docs/api/openapi.yaml`)으로 타입을 맞춘 `features/databases/testing/dbmFixtures.ts`), E2E는 `ui/e2e/specs/dbm.spec.ts`(T-E2E-dbm-1~6)와 필수 요소 `ui/e2e/required/dbm.yaml`(T-E2E-dbm-30~53, C-323부터 실행, A.33). E2E 스택 시드 (f)(`ui/e2e/stack/seed/dbmTarget.ts`)가 감시 대상을 만든다: 스택 PostgreSQL과 같은 다이제스트 고정 이미지의 대상 컨테이너(`shared_preload_libraries=pg_stat_statements`, 스택 라벨·접두·네트워크, 게시 포트 없음, 메모리 192MiB, 슈퍼유저 비밀번호는 실행마다 무작위로 0600 env 파일에만), 관리 API `GET /admin/integrations/install-sql`이 낸 설치 SQL을 슈퍼유저로 실행해 읽기 전용 감시 계정(무작위 비밀번호, psql 표준 입력과 등록 본문으로만)을 만들고 `POST /admin/integrations/targets`로 컨테이너 이름 주소로 등록, 부하는 pgbench(준비된 문장 2개, 초당 10건)와 `lock_demo` 행 잠금 보유 세션 1개 + 대기 세션 1개. 수집 항목이 ok가 되고 가장 바쁜 문장·활동 스냅숏이 보일 때까지 기다린 뒤 매니페스트 `dbm`에 적고, 못 만들면 missing_optional `dbm_target`(사유)으로 남기며 dbm.spec.ts는 그 사유로 실패한다(skip 없음).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-dbm-1 | (C-306) 대기 묶음 부하(`features/databases/dbm/model.test.ts`): 엔진 대기 이름 → 묶음 8개, 단계별 누적·빈 단계는 0이 아니라 틈, 요약(평균·최대), 축 눈금 | 단위 | C-306 |
| T-UI-dbm-2 | (C-306) 잠금 사슬: 근원 차단자·깊이·순환(데드락)·스냅숏 밖 차단자·상한과 생략 수, 펼침 상태 평탄화 | 단위 | C-306 |
| T-UI-dbm-3 | (C-306) 실행 계획 4형식(PG·MySQL v1/v2 JSON, SQL Server showplan XML, Oracle 행): 트리·범주·대상·인덱스·자기 비용·비중·가장 비싼 노드, 읽을 수 없는 문서는 null, SQL Server XML은 DOM 없이(`xmlLite.ts`: 엔티티·접두사·CDATA·DOCTYPE 내부 부분집합 거부·깊이·요소 상한) | 단위 | C-306, SEC-60 |
| T-UI-dbm-4 | (C-306) 쿼리 지표 행: 엔진별 열(PG·MySQL·SQL Server·Oracle)·단위·"기타" 행 | 단위 | C-306 |
| T-UI-dbm-5 | (C-306) 설정: 기본값과 다름·재시작 대기·최근 변경·검색 | 단위 | C-306 |
| T-UI-dbm-6 | (C-306) 수집 상태·설치 SQL: 상태 → 능력(가능·축소·불가), 항목 순서, 항목의 고칠 단계, `<password>` 자리, 보고된 버전 → 스크립트 버전(`16.4` → 16, `8.0.36` → 8.0, Oracle 19.x → 19c) | 단위 | C-306 |
| T-UI-dbm-7 | (C-306) 활성 세션: 상태 이름·개수·대기 묶음, 필터(차단자는 남김)·정렬 | 단위 | C-306 |
| T-UI-dbm-8 | (C-306) 목록 열·필터 계산: 대기 묶음 합산·총합만 있으면 "기타"·연결 사용률(직접 값 또는 사용/최대)·태그 선택지 200개·태그 판정·호출 앱 | 단위 | C-306 |
| T-UI-dbm-9 | (C-306) "지금" 갱신 줄(`dbm/components.test.tsx`): 갱신 전·10초마다 갱신(시각)·3주기 넘으면 오래됨·실패면 끊김 상태, `role=status` | 컴포넌트 | C-306 |
| T-UI-dbm-10 | (C-306) 부하 차트: 키보드 한 정지점(`role=slider`, valuemin·max·now), ←/→/Home/End, Enter로 단계 선택, 범례·숨은 표, 스냅숏 없음 문구 | 컴포넌트 | C-306, F-U16 |
| T-UI-dbm-11 | (C-306) 잠금 사슬 트리: `role=tree`·`aria-level`, 근원 차단자 표시, 차단 안 된 세션 제외, 페이지가 있는 서명만 쿼리 링크, 트리 키보드(↓·Enter 선택·← 접기), XSS 시드 텍스트·`title` 없음 | 컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-12 | (C-306) 계획 트리 보기: 가장 비싼 노드·노드 수·노드 선택 시 속성 표(조건 문자열은 텍스트) | 컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-13 | (C-306) 설치 SQL 패널: 비밀번호 안내, 단계(이유·실행 계정·대상 DB·켜는 항목), `<password>` 안내, 메모, 전체 복사, 호스팅·버전 선택, 비밀번호 입력 칸 없음, 항목의 고칠 SQL만, 스크립트 없음 문구 | 컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-14 | (C-306) DB 하나 탭(`dbm/DatabaseDbmView.test.tsx`, 앱 전체): PostgreSQL 탭 10개 순서(데드락·권장 없음)·사실 줄 버전·축소 항목 수 → 수집 상태 탭, 개요 차트 4개·수치·1단계 요약 카드, URL `tab=`·화살표 이동 | 컴포넌트 | C-306 |
| T-UI-dbm-15 | (C-306) 서버가 주지 않는 읽기(404)는 "제공하지 않음", 실패(500)는 다시 시도(요청 다시) | 컴포넌트 | C-306 |
| T-UI-dbm-16 | (C-306) 쿼리 탭 → 쿼리 상세(문장·APM SQL 링크·계획 목록·표본 링크 `ts=`·돌아가기 `tab=queries`), "기타" 행 링크 없음, 형식 틀린 서명은 요청 없이 찾을 수 없음, 표본 상세(스냅숏 `at`·차단한 세션·쿼리 링크), XSS 시드 | 컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-17 | (C-306) 활성 세션 탭: "지금"은 `at` 없이 읽고 갱신 줄 정상, 차단이 있으면 잠금 사슬 먼저, 과거(`at=`)는 그 시각을 읽고 갱신 줄 없음 | 컴포넌트 | C-306 |
| T-UI-dbm-18 | (C-306) 수집 상태 탭: 관리자는 축소 항목·고칠 SQL(그 항목 단계만)·설치 SQL 카드(보고 버전 16.4 → `version=16`, 호스팅 self_hosted), 조회자는 "관리자에게 요청"·설치 SQL 요청 0 | 컴포넌트 | C-306 |
| T-UI-dbm-19 | (C-306) API 형식이 다른 응답은 빈 화면이 아니라 오류 상태 | 컴포넌트 | C-306 |
| T-UI-dbm-20 | (C-306) 목록 모니터링 열(`features/databases/DatabasesPage.dbm.test.tsx`): 모니터링 행만 요약 1회(`entity_ids`, 15분), 연결 사용률·80% 경고·부하 막대, 모니터링 안 하는 행 없음, 요약 실패 경고, 404는 1단계 목록 그대로 | 컴포넌트 | C-306 |
| T-UI-dbm-21 | (C-306) 목록 필터: URL `tag=key=value`, `caller=<appId>`(관계를 읽은 행 안에서) | 컴포넌트 | C-306 |
| T-UI-dbm-22 | (C-306) APM 연결(`dbm/apmLinks.test.tsx`): SQL 통계 목록이 행의 `sql_ids`로 `dbm-links` 1회, 아는 문장만 링크(서명 0·다른 문장 무시), 링크가 없거나 읽기가 없으면 열 없음 | 컴포넌트 | C-306 |
| T-UI-dbm-23 | (C-306) 관리 등록 폼의 "데이터베이스 준비" 단계(접힘이면 요청 0, 폼의 엔진·호스팅으로 설치 SQL, 비밀번호 칸 없음)와 상세 서랍의 축소 항목 고칠 SQL(그 항목 단계만, 보고 버전 → 16)(`AdminIntegrationsPage.test.tsx`) | 컴포넌트 | C-306, SEC-100 |
| T-UI-dbm-24 | (C-306) 생성 타입 읽기·변환(`ui/src/api/dbm.test.ts`, `dbm/adapters.test.ts`): 요약·APM 링크는 쉼표 목록 1개·ISO 시각, 시각 → epoch ms, 쿼리 목록 200개 상한·정렬, 활성 세션 `at`, 읽기별 최대 범위(표본·스냅숏 24시간, 차단·대기·프로시저 15일, 데드락 30일, 설정 이력 400일)를 넘으면 가장 최근 부분을 읽고 그 시작을 알림, 설치 SQL `version`은 서버 형식, 형식이 다른 응답은 `invalid_response`, 빈 문자열은 보고 안 함·대기 묶음 `none`은 대기 없음(활성이면 CPU), Oracle `sid,serial` 표본 id, MySQL 엔진 열, 서버가 쓴 문자열은 전부 Untrusted | 단위 | C-306, SEC-60 |
| T-UI-dbm-25 | (C-306) 권장 8종(`dbm/adapters.test.ts`, `dbm/DatabaseDbmView.test.tsx`): 심각도 → 종류 순서 → 응답 순, 근거 키별 형식(횟수·초·ms·배율·%·바이트, 이름은 텍스트, 빈 값 생략), 종류 필터·개수, 대상·쿼리 링크·안내 문구 | 단위·컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-26 | (C-306) SQL Server 모듈 통계(프로시저·함수·트리거, `sort=total_time_ms:desc`)와 Oracle `sid,serial` 표본 상세(대기 없음 + 활성 → CPU, 호출 앱 링크) | 컴포넌트 | C-306 |
| T-UI-dbm-27 | (C-306) 계획 문서를 읽지 못하면 서버 노드 행으로 트리(뿌리·순서·비용·세부, 고아·부모 순환은 뿌리 아래, 행 손실 0), 둘 다 없으면 계획 없음 | 단위·컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-28 | (C-306) 설치 SQL 버전 선택지는 서버 형식 `major[.minor]`, 표시는 운영자가 아는 이름(SQL Server 2012~2025, Oracle 11g~23ai), 보고 버전·연도·릴리스 이름 → 선택지(`16.0` → 16, `2019` → 15, `19.21.0.0.0` → 19, `9.6.24` → 9.6), 맞는 것이 없으면 null | 단위 | C-306 |
| T-UI-dbm-29 | (C-306) 차단(`range=30d` → 15일 요청·알림, 활성 근원 차단자 표시)·대기(CPU 이벤트 이름 없음 → 묶음 이름)·데드락(희생자·프로세스, 보고서 본문은 텍스트)·호출 앱(관계만 있는 행) 탭 | 컴포넌트 | C-306, SEC-60 |
| T-UI-dbm-30 | (C-306) XSS 순회 계획(`ui/e2e/fixtures/xssSeed.test.ts`): DB 탭 목록이 화면의 `DATABASE_TABS`와 같고 쿼리·표본 라우트 경로 채움 | 단위 | C-306, SEC-60 |
| T-E2E-dbm-1 | (C-306) 실서버: 목록의 모니터링 행 연결 사용률·부하 막대 = 요약 API | E2E | C-306 |
| T-E2E-dbm-2 | (C-306) 모니터링 DB가 탭으로 열리고 개요 차트·수치 | E2E | C-306 |
| T-E2E-dbm-3 | (C-306) 쿼리 API의 가장 바쁜 문장 → 쿼리 상세 같은 문장·계획 | E2E | C-306, SEC-60 |
| T-E2E-dbm-4 | (C-306) 활성 세션 "지금" 갱신 줄·과거 스냅숏 유지 | E2E | C-306 |
| T-E2E-dbm-5 | (C-306) 관리자 수집 상태 탭 설치 SQL·비밀번호 안내, 조회자는 없음 | E2E | C-306 |
| T-E2E-dbm-6 | (C-306) 1366×768 모든 탭 가로 스크롤 없음 | E2E | C-306, F-U16 |
| T-E2E-dbm-30~53 | (C-306, C-323) 필수 요소 `required/dbm.yaml`(21 §8 (1)~(5) 24항목). C-306을 실행 소유자로 올려(C-323, A.33) 22항목이 스택의 감시 대상에서 실행되고, 스택이 못 만드는 2항목(클러스터 장애 조치, SQL Server 교착 그래프)은 소유 C-323 → `test.fixme` + 컴포넌트 근거(A.33) | E2E | C-306, C-323 |

### A.27 네트워크 장비 모니터링 (ADR-0011 C-307 초안, SEC-120~124, `docs/24`)

예약 범위: T-SV-300~359(NDM-CORE 300~339, NDM-TRAP 340~349, NDM-PROFILES 350~359), T-SEC-115~120, T-UI-ndm-*, T-E2E-ndm-*. 아래 행은 설계 초안이며 시험 클래스 이름은 제안이다(갈래가 바꾸면 이 표도 고친다). 루프백 가짜 에이전트·snmpsim 게시 포트를 쓰는 시험은 개발 빌드 전용 키 `argos.testing.ndm-allow-loopback=true`를 쓴다(`docs/24` 16.1). 사내 장비·사내 주소에 연결하는 시험은 두지 않는다. 녹화는 자체 합성 데이터뿐이다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-300a~f | (C-307) SNMP 세션 어댑터(`ndm/snmp4j/SnmpSessionAdapterTest`, JVM 안 `FakeSnmpAgent`): a GET·GETNEXT·GETBULK 값 형식 변환(정수·Counter32/64·Gauge32·TimeTicks·OctetString·IpAddress·OID·noSuchObject·noSuchInstance·endOfMibView) / b walk 종료(범위 밖·endOfMibView·OID 비증가 루프 차단·limit) / c `tooBig` 배치 절반·장비별 기억·24시간 뒤 한 단계 복구 / d 재시도 수(데이터 2·도달성 1·무응답 장비 0, 도달성의 OID 2개 GET은 GET 배치 축소 없이 그 재시도만) / e 장비당 미해결 PDU 1·초당 20 요청 / f 요청 id 불일치·잘못된 PDU 무시 | 단위 | C-307 |
| T-SV-301a~e | (C-307) v3 USM(`ndm/snmp4j/UsmSessionTest`, `FakeSnmpAgent` v3): a 엔진 ID 발견·저장 / b 같은 사용자 이름·다른 비밀번호 장비 둘 / c `notInTimeWindow` 재동기 1회 / d engineBoots 증가 → 기준선 재설정 신호, 엔진 ID 바뀜 → `engine_id_changed` / e 사유 코드 `usm_unknown_user`·`usm_wrong_digest`·`usm_decryption_error`·`usm_not_in_time_window`·`usm_unsupported_security_level` | 단위 | C-307 |
| T-SV-302a~m | (C-307) v3 상호운용(`ndm/SnmpsimInteropIT`, 자체 snmpsim 이미지, 베이스 다이제스트 고정): a~f 인증 `md5`·`sha1`·`sha224`·`sha256`·`sha384`·`sha512`(암호 `aes128`) / g `des` / h `aes128` / i `aes192-blumenthal` ↔ AES192BLMT / j `aes256-blumenthal` ↔ AES256BLMT / k `aes192-cisco` ↔ AES192 / l `aes256-cisco` ↔ AES256 / m 키 확장을 엇갈리게 고르면 `usm_decryption_error` + 다른 확장 이름 제안(저장값 불변) | 통합 | C-307, SEC-120 |
| T-SV-303a~i | (C-307) 실행기(`ndm/runner/SnmpRunnerTest`, 가짜 세션·시계): a 장비 위상 분산·저장 ts = 주기 격자·같은 칸 두 번이면 나중 값 / b 항목 예산(주기 절반·≤ 30초) 초과 → WARNING `poll_budget_exceeded`·테이블 순서 회전·3회 연속 힌트 / c 도달성 2회 실패 → 다른 항목 멈춤·도달성만 재시도 0 / d 회복 때 인벤토리 먼저 / e 백오프 5초 → 5분·지터 / f 대상 60초 재적재(추가·삭제·변경) / g `argos_integration_status{item}`(엔터티 network_device, 값 0~3) / h 운영자 주기: 허용 값·최소 주기 이상만, 아니면 기본값 / i 인벤토리 항목은 점을 쓰지 않음·도달성 항목의 MIB OID | 단위 | C-307 |
| T-SV-304a~c | (C-307) 자원 상한(`ndm/runner/SnmpRunnerResourceTest`): a 워커 상한(기본 32·최대 128, 설정 검사가 0·129 거부)·장비당 대기 1건·큐 거부 뒤 회복 / b 장비당 상태 ≤ 64 KiB(인터페이스 100 장비 50대, 같은 JVM에서 전체 GC 뒤 클래스 히스토그램 증가분. 기준 히스토그램은 파일로 빼고 가짜 전송·스텁이 기록한 요청은 비운 뒤 잰다. `[t-sv-304b]`에 클래스별 증가 출력) / c 폴링 1회 varbind 10,000(하드 50,000, 인터페이스 항목은 하드) 초과 → WARNING `poll_varbind_cap`·감시 인터페이스 1,024 우선순위 잘림·잘린 인벤토리는 저장된 인터페이스·주소·하드웨어 유지(세션 어댑터 몫은 `ndm/snmp4j/SnmpSessionAdapterTest`) | 단위 | C-307 |
| T-SV-305a~e | (C-307, SEC-120) 자격 증명(`ndm/credentials/CredentialRulesTest`): a 범위 밖 주소 → `credential_out_of_scope`·보내지 않음 / b 범위 넓힘은 비밀 재입력 없으면 400 / c 자동 선택 `priority` 순 ≤ 5개·맞은 것 기억 / d 프로토콜 미지정·noAuthNoPriv 422, 3DES·확장 없는 `aes192`·`aes256` 거부, MD5·SHA-1·DES·authNoPriv 경고 / e 원 비밀번호는 현지화 뒤 참조 없음 | 단위 | C-307, SEC-120 |
| T-SV-306a~d | (C-307) 연결 시험(`ndm/NetworkAdminApiIT`, c는 `ndm/SnmpsimInteropIT` T-SV-302m): a 단계(주소·범위·엔진 발견·시스템 GET·프로필·표본 OID)별 결과·사유·응답 시간·누락 OID 수 / b 사용자당 분당 10회 / c 키 확장 대체 제안 / d 감사 `NDM_DEVICE_TESTED` | 통합 | C-307 |
| T-SV-307a~e | (C-307, SEC-122) 주소 규칙(`ndm/device/AddressRulesTest`): a IP 리터럴만(호스트 이름 거부, DNS 조회 없음) / b 루프백·링크 로컬·미지정·멀티캐스트·브로드캐스트 거부, 개발 키로만 루프백 허용 / c IPv6 RFC 5952 표기·identity `snmp://<namespace>/<주소>[:포트]` / d (namespace, 주소, 포트) 고유 / e 자격 증명 범위 CIDR 해석·포함·덮음 | 단위 | C-307, SEC-122 |
| T-SV-308a~i | (C-307) 대역폭 규칙(`ndm/metrics/InterfaceRatesTest`, `docs/24` 6.3 규칙 1~8): a 64비트 우선·32비트 대체와 `counter_bits=32` / b 32비트 한 번 넘침 보정은 `속도/8 × 경과 < 2^32`일 때만 / c 64비트 감소 버림 / d sysUpTime 감소·engineBoots 증가·ifCounterDiscontinuityTime·속도 변경·식별 기준 재대응이면 회차 버림 / e 첫 표본 기준선만 / f 속도 우선순위(사용자 → ifHighSpeed × 10^6 → ifSpeed → 모름) / g 110% 이하 100으로 자름·계수, 초과 버림·`speed_mismatch` / h 분모 = 단조 수신 시각 차 / i 방향별 오류·폐기 백분율, 카운터 없으면 값 없음 | 단위 | C-307 |
| T-SV-309a~b | (C-307) sysUpTime 497일 넘침(engineBoots 불변 = 넘침) 대 재부팅, ifLastChange 넘침 | 단위 | C-307 |
| T-SV-310a~v | (C-307) 인터페이스 상태 표(`ndm/metrics/InterfaceStateTest`): a~u `docs/24` 6.4 표 21칸(admin up·down·testing × oper 7종)을 칸마다 하나씩 / v `snmp_if_status` 값 0~5 | 단위 | C-307 |
| T-SV-311a~d | (C-307) 링크 이벤트(`ndm/metrics/LinkEventsTest`): a `snmp_if_link_down`은 `ever_up`일 때만 / b 상태 같고 ifLastChange 바뀜 = 플랩 2 / c 속도 저하(이더넷 ifType·oper up·기대 속도 또는 30일 최대 미만) / d linkDown 트랩 → 즉시 `snmp_if_state`, 장비당 10초 1회 | 단위 | C-307 |
| T-SV-312a~d | (C-307) 인터페이스 선택·식별(`ndm/items/InterfaceSelectionTest`): a 기본 제외(ifType 24·`Null*`·`lo`)·한 번도 up 아님 + admin down은 엔터티 없음 / b 운영자 규칙 포함·제외·덮어쓰기 / c 식별 기준 ifName → ifDescr → `idx:`, ifIndex 재번호에도 같은 엔터티 / d 색인별 GET 대 열 walk 전환(25%·100개) | 단위 | C-307 |
| T-SV-313a~c | (C-307) 중요 인터페이스·지표 묶음(a `ndm/metrics/LinkEventsTest`, b·c `ndm/runner/InterfaceGroupsTest`): a 자동 판정(Argos 장비가 LLDP·CDP 이웃·LAG·WAN 형식·IP 주소) / b 운영자 덮어쓰기(양쪽 방향, 재인벤토리에도 유지, 상한 잘림 우선순위·`interface_critical` 태그가 따름) / c 묶음 core 11·extended 8 시리즈, extended 끄면 8개 안 씀, 인터페이스별 묶음이 장비 기본보다 우선 | 단위 | C-307 |
| T-SV-314a~d | (C-307) 인터페이스 종단(`ndm/InterfacesIT`, `FakeSnmpAgent` + 실제 PG·ClickHouse): a 녹화 재생(`test/ndm/recordings/if-mib.snmprec`, 카운터를 고정 속도로 올림) → `metric_point` 시리즈 19종·값(bps·pps·사용률·속도)·ts 격자 / b PG 인벤토리 행(마스킹된 ifAlias, API도 마스킹) / c 32비트 넘침·재부팅(`counter_reset`, 이벤트)·ifIndex 재번호(같은 엔터티·시리즈) 저장 결과 / d 15초 주기 장비와 60초 장비 혼합 | 통합 | C-307 |
| T-SV-315a~b | (C-307, PD-3) 엔터티 규모: a 카탈로그가 요청자에게 보이는 엔터티 id를 직접 낸다(팀 배정 장비 1대·인터페이스 24개를 다른 엔터티 25,001개 사이에서, 관리자·`all` 조회자는 필터 없음, `entity/EntityCatalogTest`) / b 메트릭 선택기(이름·라벨 키·값)가 카탈로그 용량 150,000까지의 엔터티를 본다(관리자는 엔터티 필터 없음, 팀 조회자는 카탈로그의 자기 엔터티로, 20,000번째 뒤 엔터티의 시리즈도 셈, `metricstore/MetricCatalogScaleTest`) | 단위 | C-307 |
| T-SV-316a~f | (C-307) 프로필 적재(`ndm/profile/ProfileLoaderTest`): a 스키마·숫자 OID·이름 규칙·정규식 ≤ 256자 / b `extends` 깊이 ≤ 4·순환 거부 / c 파일 ≤ 1 MiB·≤ 500개·지표 ≤ 500 / d 잘못된 파일만 건너뜀·오류 노출 / e 사용자 디렉터리가 같은 이름 내장을 덮음 / f 다시 읽기·감사 `NDM_PROFILE_RELOADED` | 단위 | C-307 |
| T-SV-317a~e | (C-307) 매칭(`ndm/profile/ProfileMatcherTest`): a 고정 우선 / b 최장 고정 접두 / c `sys_descr_contains` 우선 / d 사용자 > 내장, 사용자끼리 동률은 이름순 + WARN / e 없으면 `generic`, sysObjectID 변경 때 재선택 | 단위 | C-307 |
| T-SV-318a~i | (C-307) 평가(`ndm/profile/ProfileEvaluatorTest`): a scalar / b table·column / c 라벨 `index`·같은 색인 `column` / d `lookup`(`index_from`) / e `extract`(입력 ≤ 1 KiB) / f `scale`·`status_map` / g `transform` `entity_sensor`·`percent_of` / h `value_map`(`default`)·누락 OID 보고·중복 시리즈 버림 / i 메타데이터 `oid`·`extract`·상수 | 단위 | C-307 |
| T-SV-319a~c | (C-307) 하드웨어 상태 정규화: a 0 ok·1 warning·2 critical·3 unknown / b 전에 있던 부품이 없음 → 1 / c 처음부터 없는 부품은 시리즈 없음 | 단위 | C-307 |
| T-SV-320a~b | (C-307) 벤더 표: a sysObjectID PEN → 벤더 이름(국내 벤더 포함) / b 모르는 PEN은 `unknown` + 숫자 | 단위 | C-307 |
| T-SV-321a~d | (C-307) 인벤토리 즉시 실행(`docs/24` 5.8, `ndm/runner/InventoryTriggerTest`): a sysUpTime 감소(engineBoots 없는 v2c)·engineBoots 증가(sysUpTime이 늘어도), engineBoots가 그대로면 sysUpTime 감소는 32비트 순환 / b ifNumber·ifTableLastChange / c entLastChangeTime / d sysObjectID 변경 → 프로필 재선택 | 단위 | C-307 |
| T-SV-322a~d | (C-307) 장비 지표: a CPU·메모리 `percent_of` / b 센서 단위·배율 / c `snmp_bgp_peer_down`(admin start·전에 established) / d `snmp_trap_count` 장비당 `trap` 값 200 상한 → `other` | 단위 | C-307 |
| T-SV-323a~f | (C-307 PD-5, NDM-TEAMS 갈래) 장비 ↔ 팀 배정(`ndm/NetworkDeviceTeamsIT`, 실제 서버·PG·CH, 응답 없는 루프백 주소): a 생성·수정의 `teams`(팀 UUID, 생략 = 그대로, 빈 목록 = 모두 해제), 응답·설정의 `teams`(id·name), 팀 구성원은 재적재 없이 즉시 보고 다른 팀은 404, 목록 `?team=` 필터, 주소·포트가 바뀌어 새 엔터티가 되면 팀이 따라감(이전 엔터티 행 0) / b 형식 오류 `teams: invalid`·없는 팀 `not_found`·17개 `max_16`은 400 `invalid_request`, 아무것도 저장하지 않음 / c 감사 `NDM_DEVICE_CREATED`·`UPDATED`·`DELETED`의 before·after에 팀 id 목록, 장비 삭제 → 그 행 0 / d 팀 화면 `PUT /admin/teams/{id}/entities`는 데이터베이스 행만 교체(장비 행·가시성 유지), `GET …/entities`는 데이터베이스만, 장비 id는 여전히 `not_database` / e CSV 선택 열 `teams`(팀 이름 `a;b`, 대소문자 무시): 없는 팀은 dry run에서도 그 줄 `team_not_found`, 가져오기는 나머지 줄에 배정 / f 카탈로그(`entity/EntityCatalogTest`, 단위): 팀의 데이터베이스 교체가 장비 배정을 지우지 않음, 장비 팀 교체는 그 장비 행만, 인터페이스가 장비를 따름, 뷰의 `team` 태그 즉시 반영 | 통합·단위 | C-307 |
| T-SV-324a~e | (C-307) 엔터티(`ndm/NdmEntitiesTest`): a `NETWORK_DEVICE`·`NETWORK_INTERFACE` / b 관계 `interface_of`·`connected_to`·`depends_on` / c 감시 인터페이스만 엔터티 / d 태그 `device`·`device_namespace`·`device_vendor`·`device_type`·`interface`·`interface_critical` / e identity 문자열 | 단위 | C-307 |
| T-SV-325a~c | (C-307) 시리즈 상한(`ndm/NdmSeriesCapIT`, 장비당 상한 2,000을 운영자 프로필 센서 2,100행으로 실제 도달): a 상한 도달 시 새 시리즈 버림(PG·ClickHouse 시리즈 = 2,000, 다음 회차도 같음) / b `argos_ndm_dropped_total{reason=series_cap}` / c 그 장비 수집 상태 WARNING `series_cap` | 통합 | C-307 |
| T-SV-326a~d | (C-307) PG V034~V036(`MigrationStartupIT` 확장, V037은 TRAP의 T-SV-346): a 테이블·고유 제약 / b 비밀 열은 봉투만(평문 열 없음) / c `ndm_dependencies`(V035) 순환·깊이 거부 / d 멱등 재실행 | 통합 | C-307 |
| T-SV-327a~d | (C-307) CH V010 `ndm_event`(`ndm/NetworkApiIT`·`ndm/NdmEventWriterTest`): a 상태 변화마다 한 행(재부팅 1회 = 1행) / b TTL 90일 / c 정렬 키 (장비, 시각)·이벤트 API가 그 테이블을 최신순으로 읽음 / d 기록기: 테이블 머리 한 블록·실패한 삽입은 같은 중복 제거 토큰으로 재시도·큐 가득 참 드롭 계수(단위) | 통합·단위 | C-307 |
| T-SV-328a~j | (C-307) 조회 API(`ndm/NetworkApiIT`, 실제 서버·PG·CH): a `/network/summary` / b `/network/devices` 필터·정렬·커서·`limit` ≤ 200 / c 인터페이스 / d 하드웨어 / e 이웃 / f 이벤트 / g `/monitoring` 항목별 상태·사유·힌트 / h 가용률 = 1 − `snmp_device_down` 1분 롤업 평균 / i 인터페이스 `rates`(카운터 두 번 뒤, 4분 신선도)·정렬 utilization·traffic·errors·잘못된 정렬 400, 인터페이스 가용률, events `interface` 필터 / j 요약 `traps_1h`: 트랩 수신 꺼짐 null, 켜면 지난 1시간 `ndm_trap` `repeat_count` 합(묶음 요약 행은 반복 수, 1시간 밖 제외)·미매칭은 관리자만·`all` 조회자는 미매칭 제외·장비 없는 조회자 0, 다시 끄면 null | 통합 | C-307 |
| T-SV-328k | (C-307, 2026-12-10 PM 수정) 장비·인터페이스 가용률 조회의 step은 자동(메트릭 저장소가 고름)이거나 지원 값이다(24시간·7일·30일). 창 길이(7일·30일)를 step으로 넘겨 조회가 실패하고 7일·30일 값이 늘 비던 결함의 회귀 시험(`api/network/NetworkAvailabilityQueryTest`) | 단위 | C-307 |
| T-SV-329a~f | (C-307) 관리 API(`ndm/NetworkAdminApiIT`, 팀 배정은 T-SV-323): a 장비 CRUD / b CSV `dry_run`·500행 상한 / c 자격 증명 쓰기 전용 / d 인터페이스 덮어쓰기 / e 의존 관계 순환 거부 / f 감사 `NDM_*` | 통합 | C-307 |
| T-SV-330a~b | (C-307) OpenAPI(`api/openapi/NetworkApiContractTest`, 실행 중 웹 계층의 문서): a 장비가 보고한 문자열(sysName·sysDescr·ifName·ifDescr·ifAlias·하드웨어·LLDP/CDP·`facts`, 연결 시험·탐색 결과의 sysName·sysDescr) `x-argos-untrusted`, 네트워크 목록 GET 전부 `x-argos-limits.rows_max`(장비·인터페이스 200, 하드웨어 2,000, 이웃 2,048, 이벤트 500·90d) / b 조회 viewer·관리 admin, 관리 쓰기마다 감사 이벤트(docs/14 표), 네트워크 연산만의 권한 매트릭스(익명·역할마다 허용은 핸들러 도달, 거부는 그 전 401·403, `server/build/reports/permission-matrix-network.md`) | 계약 | C-307 |
| T-SV-331a~d | (C-307) 도달성·ping(`ndm/items/ReachabilityTest`): a `snmp_device_down` 판정 표 / b `snmp_device_snmp_unresponsive` 2회 연속 / c `ping.method=auto`: ICMP 불가면 UNKNOWN `icmp_unavailable` / d TCP 방식 RST = 도달, 운영자 포트만 | 단위 | C-307 |
| T-SV-332a~e | (C-307, SEC-122) 발견 대역 규칙(`ndm/discovery/DiscoveryRangeRulesTest`): a 접두 ≥ /20 / b 전체 ≤ 65,536·대역 ≤ 50 / c 공인 대역은 명시 플래그 / d 제외 목록 ≤ 1,000 / e 네트워크·브로드캐스트 주소 제외 | 단위 | C-307, SEC-122 |
| T-SV-333a~d | (C-307) 발견 실행(`ndm/discovery/DiscoveryRunnerTest`, 가짜 시계·세션): a pps 실측 ≤ 설정 × 1.1 / b 동시 실행 1 / c 자격 증명 ≤ 5개 순서 / d 중복(엔진 ID, v2c는 sysName + 일련번호) | 단위 | C-307 |
| T-SV-334a~c | (C-307) 발견 수명(a·c `ndm/discovery/DiscoveryRunnerTest`, b `ndm/discovery/DiscoveryLifecycleIT` 실제 PostgreSQL): a 3회 못 찾음 → 사라짐 / b 7일 무응답 비활성·90일 삭제·고정·수동 제외, 다시 답하면 폴링 재개(운영자가 끈 장비는 그대로) / c `auto_monitor` | 단위·통합 | C-307 |
| T-SV-335a~b | (C-307) 발견 종단(`ndm/discovery/DiscoveryIT`, 루프백 가짜 에이전트 여러 개 + 개발 키): a 찾은 장비 등록·감시 시작 / b 실행·결과 API와 감사 | 통합 | C-307 |
| T-SV-336a~d | (C-307) 알림 템플릿: a 템플릿 17종이 규칙으로 만들어짐(`NetworkAdminApiIT`: 권장 규칙 API 적용 → 서버 범위 규칙 16개 + 트랩 키 지정 1개, 재적용 `exists`) / b 조건·회복 임계(히스테리시스, 단위 `alert/templates/NetworkTemplatesTest`: 회복 값이 가장 낮은 발화 임계의 건강한 쪽) / c 링크 다운·플랩 기본 범위 `interface_critical:true`(단위 같은 클래스) / d 처음 등록 때 권장 규칙 안내(`GET /admin/network/recommended-rules`의 `show_hint`: 장비 0이면 false, 장비 등록 뒤 true, 적용 뒤 false) | 통합·단위 | C-307 |
| T-SV-337a~e | (C-307) 기본 억제: a 장비 다운 → 같은 `device` NDM 알림 `inhibited_by` / b 링크 다운 → 같은 `interface` 사용률·오류·폐기·속도 저하 / c SNMP 무응답 → 같은 `device` 건강·인터페이스 / d V036의 기본 규칙 4행(고정 id, 토폴로지 1행 포함)이 라우팅 코덱으로 그대로 읽힘(단위 `NdmInhibitionTest`: V036 JSON을 엔진과 같은 코덱으로 읽어 판정) / e 기본 규칙이 이름 붙인 `ndm` 값이 전부 템플릿 라벨 | 단위 | C-307 |
| T-SV-338a~c | (C-307, PD-4) 토폴로지 억제(고정 id 규칙 `6e646d00-…-0004` + 관리자 의존 관계, 원천 `ndm=device_down` → 대상 `device_down`·`snmp_unresponsive`): a `depends_on` 상위 다운 → 하위 장비 다운·SNMP 무응답 억제, 무관·상위 방향·관계 없음은 억제 안 함 / b 전이 깊이 ≤ 8(9단계는 아님), 순환은 유한 / c 상위 알림 비활성 또는 관계 삭제 뒤 억제 없음(보류 알림은 엔진이 다음 평가에 해제, C-274 (3)) | 단위 | C-307 |
| T-SV-339a~b | (C-307) 다운 시간과 자기 메트릭(`ndm/NdmDeviceDownIT`, 실제 PG·ClickHouse, 서버 시계 = 실시간 + 늘어나는 오프셋): a 장비 다운 → 권장 규칙 `ndm_device_down` FIRING 시간(가짜 시계, 목표 약 2분, 장비 상태 down이 먼저, 75초 이상·210초 이하 = 2분 + 규칙 주기 60초 + 도달성 2주기) / b 관리 포트 `/actuator/prometheus`의 `argos_ndm_*` 이름·라벨 값 = 12 §9.4 목록(양방향) + 다운 장비 값 | 통합 | C-307 |
| T-SV-340a~d | (C-307) 트랩 리스너(`ndm/trap/TrapListenerTest`, 실제 UDP 루프백·`Snmp4jTrapReceiverFactory`): a 기본 꺼짐(포트 안 엶) / b 설정 켜면 `argos.ndm.trap-port`(시험은 임시 포트)에 바인드하고 트랩 수용, 끄면 즉시 닫음(같은 포트 재바인드 가능), 저장된 켜짐 설정이면 기동 때 엶 / c v1·v2c·v3 수신 / d 처리 큐 10,000 초과 → `queue_full`, 그 inform에는 응답 안 함 | 단위 | C-307 |
| T-SV-341a~f | (C-307, SEC-123) 트랩 인증(`ndm/snmp4j/trap/TrapAuthTest`, 실제 UDP 루프백, 송신은 testFixtures `FakeTrapSender`): a 커뮤니티 + 출발지 범위 / b 모르는 커뮤니티·사용자 응답 없음 / c v3 트랩: 보낸 엔진 ID로 현지화·캐시 10,000 / d v3 noAuthNoPriv 거부, authNoPriv 경고 / e inform: Argos 엔진 ID 현지화·인증된 송신자에게만 응답 / f 결과 카운터 `argos_ndm_traps_total{result}` | 단위 | C-307, SEC-123 |
| T-SV-342a~c | (C-307) v1 변환(RFC 3584): a 일반 트랩 0~5 → `snmpTraps.1~6` / b 기업 고유 → `<enterprise>.0.<specific>`(a·b `ndm/trap/TrapProcessorTest`) / c 실제 v1 PDU의 agent-addr·enterprise·time-stamp 보존(`TrapListenerTest`) | 단위 | C-307 |
| T-SV-343a~f | (C-307) 장비 매칭(`ndm/trap/TrapMatcherTest`, `DeviceDirectory` 가짜): a 엔진 ID / b v1 agent-addr / c `snmpTrapAddress.0` / d 출발지 = 관리 주소·IP-MIB 주소 / e 출발지가 게이트웨이면 `source_rewritten`·d 단계 건너뜀(게이트웨이 판정 단위) / f 미매칭 `device_entity_id = 0`·상한·상위 출발지 목록 | 단위 | C-307 |
| T-SV-344a~d | (C-307) 중복 묶음(`ndm/trap/TrapProcessorTest`): a 60초 안 같은 (장비·OID·varbind 해시) / b 첫 건 즉시 저장 / c 창 끝 한 행 `repeat_count`·`dedup_summary` / d 해시에서 sysUpTime 등 변하는 값 제외 | 단위 | C-307 |
| T-SV-345a~d | (C-307) 트랩 정의(`ndm/trap/TrapDefinitionsTest`): a 내장 정의 적재 / b 운영자 디렉터리 / c 심각도·무시 덮어쓰기 / d `sensitive` → `****`, 정의 없는 OID는 숫자 그대로 | 단위 | C-307, SEC-124 |
| T-SV-346a~c | (C-307) 트랩 저장(`ndm/TrapStoreIT`, 실제 ClickHouse·PostgreSQL): a CH V009 `ndm_trap` 열·순서 = `Table.NDM_TRAP`·파티션·정렬 키·TTL 30일, 전 필드 한 행을 `argos_writer`로 넣어 되읽기, PG V037 `ndm_trap_overrides` CHECK(숫자 OID·심각도·심각도 또는 무시)·저장소 교체 / b ClickHouse 컨테이너 일시 정지 중 행이 메모리에서 기다리고 재개 뒤 같은 블록 토큰으로 한 번만 적재(중복 0) / c 50,000행 초과분과 60초 넘게 기다린 행은 버리고 `store_failed` 계수, 복구 뒤 새 행 적재 | 통합 | C-307 |
| T-SV-347a~c | (C-307) 트랩 연결(`ndm/trap/TrapProcessorTest`): a `snmp_trap_count{trap,severity}`, 장비당 트랩 라벨 200개 넘으면 `other` / b coldStart·warmStart → `reboot` 이벤트·인벤토리 재수집, entConfigChange → 설정 변경 재수집 / c linkDown·linkUp → 즉시 상태 수집 | 단위 | C-307 |
| T-SV-348a~e | (C-307) 트랩 API·종단(`ndm/TrapApiIT`, 실제 서버·PG·CH, 루프백 장비, 실행마다 무작위 커뮤니티·v3 비밀번호): a 설정 API로 켠 리스너에 `FakeTrapSender` v1·v2c·v3 트랩과 v2c inform(응답) → 저장·매칭(agent-addr·출발지·미매칭)·목록 필터(장비·심각도·OID 접두·이름·매칭)·최신순 limit·커서·잘못된 매개변수 400 / b 상세: v1 필드·uptime·자격 증명 id·varbind 표, ifAlias `****`·이메일 `<email>`, 비밀 0 / c 가시성(장비 따름, 미매칭은 관리자만: 조회자 `unmatched`·`match=unmatched` 403·상세 404, listed 조회자 0건), 관리 API 403, 미매칭 상위 출발지, 덮어쓰기(심각도·무시), 보존 기간 → CH TTL, `NDM_TRAP_SETTINGS_CHANGED` 감사(비밀 0) / d 시험 이미지(`test/ndm/snmpsim`) 컨테이너의 net-snmp `snmptrap` v2c·`snmpinform` v3(`-e` Argos 엔진 ID) → `host.docker.internal`, `snmpTrapAddress.0` 매칭·inform 응답·저장 / e 끄면 포트 즉시 닫힘 | 통합 | C-307, SEC-124 |
| T-SV-349a~b | (C-307, 트랩 포트 PM 결정 PD-1 채택 시) Compose 오버레이(`deploy/compose/test`): a `compose.snmp-traps.yaml` 게시 포트 162/udp → 9162 / b `smoke.sh` 포트 집합은 오버레이가 켜졌을 때만 UDP 포트 허용 | 셸 | C-307 |
| T-SV-350a~c | (C-307) 내장 프로필 정적 검사(`ndm/profile/BuiltinProfilesTest`): a 31개(표준 12 + 벤더 19) 전부 적재 오류 0·파일 이름 = 프로필 이름·폴더에 다른 파일 없음 / b 내장끼리 매칭 동률 0·같은 패턴 공유 0·벤더 프로필은 매칭·벤더·유형·`base` 상속, 추상 프로필은 매칭 없음 / c 지표마다 `source`(`MIB::object`)·https `ref`, 이름 = 6.6 표·표준 MIB 추가·`snmp_<vendor>_`, 접미 = 단위, `_status`는 `status_map`(ok 포함), 한 파일 안 덮어쓰기 키 중복 0; 벤더 표(`ndm/vendors.yaml`) 오류 0·벤더 프로필 PEN·국내 벤더 포함 | 단위 | C-307 |
| T-SV-351a~b | (C-307) 출처 규칙(`ndm/profile/ProfileSourcesTest`): a 저장소(빌드 출력·의존성 제외)에 MIB 모듈 원문(줄 머리 `<모듈> DEFINITIONS ::= BEGIN`)·`.mib`·`.my` 파일 없음 / b 프로필·트랩 정의 파일 머리에 SPDX·`# Sources:`·숫자 OID 표기, 녹화 파일(`.snmprec`·`.snmpwalk` 등)은 `test/ndm/recordings`에만 | 단위 | C-307 |
| T-SV-352 | (C-307) 프로필 적합성(`ndm/profile/ProfileConformanceTest`, 내장 31개 매개변수 시험): 합성 녹화(시드 307, step 0·1)를 `MapSnmpSession`으로 엔진(`ProfileEvaluator`)에 재생 → 지표 정의마다 값(죽은 OID 0, 중복 시리즈 0, 잘림 없음), 상태 지표 = 0(ok), 퍼센트 0~100, counter ≥ 0, 라벨 비지 않음, 메타데이터 키 전부, 자기 장비 sysObjectID·sysDescr로 그 프로필이 선택됨(경고 없음) | 단위 | C-307 |
| T-SV-353a~d | (C-307) 합성 녹화 생성기(`ndm/recording/SyntheticRecordingsTest`, testFixtures `SyntheticRecordings`): a 같은 시드 = 같은 출력, 다른 시드 = 다른 값 / b `STEADY` 카운터·sysUpTime 증가, `COUNTER32_WRAP` ifInOctets 넘침 = ifHCInOctets 증가분, `REBOOT` sysUpTime 감소·engineBoots +1·카운터 재시작, `RENUMBER` 같은 이름·ifIndex +100·ifTableLastChange 변경, `LINK_DOWN` 포트 2 oper down·카운터 정지·ifLastChange 변경 / c 녹화 머리·폴더 README에 SPDX·자체 생성 표기 / d `test/ndm/recordings`(내장 프로필마다 1개) = 생성기 출력(다르면 `server/build/ndm-recordings`에 새 파일) | 단위 | C-307 |
| T-SV-354a~c | (C-307) 내장 트랩 정의 정적 검사(`ndm/trap/BuiltinTrapDefinitionsTest`, 형식은 24 8.5 제안): a 적재 오류 0(모르는 키·숫자 OID·https `ref`·심각도·묶음 = 파일 이름)·24 8.5 표준 트랩 존재, 트랩 엔진 파서(`TrapCatalog.builtin()`)도 오류 0이고 정의 수·이름·심각도·묶음·varbind 이름과 `sensitive`(인스턴스 접미 붙인 OID로 조회)가 같음 / b 내장 전체에서 OID 중복 0 / c 개인정보 가능 varbind(별칭·사용자·연락처·위치·메시지 본문, ifAlias 등 OID)에 `sensitive: true`, 트랩 안 varbind OID 중복 0 | 단위 | C-307 |
| T-SV-355a~b | (C-307) snmpsim 시험 이미지(`test/ndm/snmpsim/image.test.sh`, `--image <태그>`면 컨테이너까지): a 베이스 다이제스트 고정·요구 패키지 버전·SHA-256 고정·`pip --require-hashes`·휠만·ADD/curl 없음·COPY는 요구 파일·시작 스크립트·`recordings/*.snmprec`만·BuildKit 전용 문법(COPY --chmod 등) 없음(Testcontainers 고전 빌더)·비밀 ENV 없음; 컨테이너 uid 10001·이미지 안 녹화 전부 자체 생성 표기·`snmptrap`·`snmpinform` 있음·로그에 비밀번호 없음 / b v3 사용자 12조합 + authNoPriv 정의, 컨테이너가 v2c(녹화별 커뮤니티)와 13명 전부에 net-snmp 클라이언트로 응답, 암호 사용자는 SHA-1이라 키 확장이 실제로 쓰여 Cisco AES-192·256 사용자는 Blumenthal로, Blumenthal AES-256 사용자는 Cisco 확장으로는 무응답, 틀린 비밀번호 무응답 | 셸 | C-307 |
| T-SV-356a~e | (C-307) 벤더 프로필 종단(`ndm/ProfilesSnmpsimIT`, 실제 서버·PG·CH + 자체 snmpsim 이미지, SNMPv3 SHA-256/AES-128 실행마다 무작위 비밀번호, 컨텍스트 이름 = 녹화): a 스위치 `cisco-ios` / b 방화벽 `fortinet-fortigate` / c 로드 밸런서 `f5-bigip` / d UPS `apc-ups` / e 서버 BMC `dell-idrac` — 장비마다 sysObjectID로 그 프로필 선택·벤더·유형, 메타데이터(OS 버전·모델·일련번호) = 녹화, 인터페이스 수, 프로필 지표가 메트릭 카탈로그에 그 장비 이름으로 존재, `snmp_health` 항목 ok, 시뮬레이터 로그에 비밀번호 없음 | 통합 | C-307 |
| T-SEC-115a~e | (SEC-120) 실제 로그인 세션(`security/ndm/NdmCredentialSecurityTest`): a 조회자·운영자 403·익명 401 / b 마스터 키 없음(봉투의 키가 적재되지 않음·다른 행의 봉투) → 연결 시험 409 `secret_unavailable`, 수집 CRITICAL `secret_unavailable`, 패킷 0 / c 응답·감사·PG 행·서버 로그·진단 번들에 시드 비밀 0, 열은 봉투 / d 범위 밖 주소로 패킷 0(가로챌 UDP 포트 수신 0) / e `secrets rekey` 뒤 복호화·`secrets verify`에 NDM 열 | 보안 | SEC-120 |
| T-SEC-116a~c | (SEC-121) 읽기 전용(`ndm/NdmReadOnlyRulesTest`, ArchUnit + 위반 픽스처): a `PDU.SET`·`Snmp.set` 참조 0 / b `org.snmp4j` import는 어댑터 패키지만 / c 가짜 에이전트가 받은 PDU 형식 전수에 SET 0 | 아키텍처 | SEC-121 |
| T-SEC-117a~d | (SEC-122) 네트워크 범위(`security/ndm/NdmNetworkScopeSecurityTest`): a 금지 주소 400 `invalid_request`(`address_blocked_*`·`not_an_ip_literal`, docs/14 4.27): 장비 생성·수정·CSV·연결 시험·발견 대역, 그 뒤 루프백 포트 수신 0 / b 발견 대역 상한 / c 발견 pps 실측(pps = 초당 탐침, 탐침 = 주소 하나에 보내는 요청 묶음: sysObjectID·sysName·sysDescr GET 1 + v2c 응답이면 중복 규칙의 ENTITY-MIB 일련번호 GETBULK 1. 탐침 첫 요청으로 잰 속도 ≤ pps × 1.1, 1초 창 ≤ ⌊pps × 1.1⌋, 제외·네트워크·브로드캐스트·대역 밖 수신 0) / d 감사 행(장비·자격 증명·대역·실행·트랩 설정) | 보안 | SEC-122 |
| T-SEC-118a~c | (SEC-124 (1)) 개인정보 시드(`security/ndm/NdmPrivacySecurityTest`): a sysContact 센티널이 저장·API·로그에 없음(기본 off) / b sysLocation·ifAlias·LLDP 설명 마스킹 / c varbind 센티널 마스킹·`sensitive` `****` | 보안 | SEC-124 |
| T-SEC-119a~f | (SEC-123) 트랩 남용(`security/ndm/TrapAbuseSecurityTest`, 실제 UDP 루프백, 출발지 127.0.0.1·127.0.0.3): a 한 출발지 3,000건 폭주 → `rate_limited`, 다른 출발지 트랩 저장 ≤ 5초 / b 16 KiB 초과·60,000바이트 데이터그램·varbind 129개 → `too_big`(128개는 수용) / c 위조 커뮤니티 inform·v1 트랩 400건 → `unknown_community`, 응답 패킷 0 / d 무작위 엔진 ID v3 트랩 600건: 수용 ≤ 50 + 50/s·경과, 나머지 `auth_failed`, 응답 패킷 0 / e inform 응답 크기 ≤ 요청 / f 2만 건 수용 중 처리 큐 ≤ 10,000·힙 증가 < 256 MiB | 보안 | SEC-123 |
| T-SEC-120a~c | (SEC-124 (2)(3)) 표시·가시성: a 장비 문자열(sysName·sysDescr·ifAlias·LLDP·varbind) XSS 시드 → 네트워크 화면 전부 텍스트·주입 요소 0 / b 팀 가시성 매트릭스(관리자·`all`·배정 팀·비배정) / c 미매칭 트랩은 관리자만. b·c 서버 몫은 실제 로그인 세션(`security/ndm/NdmVisibilitySecurityTest`: 장비 A의 팀 배정은 관리 API `PUT /admin/network/devices/{id}`의 `teams`로 하고 재적재 없이 바로 보임(NDM-TEAMS 갈래), 목록·상세·하위 조회·카탈로그 엔터티·트랩·요약, 숨은 장비는 모르는 id와 같은 404). a의 E2E 몫은 `network.spec.ts` "T-SEC-120a (E2E)"(XSS 녹화 장비의 목록·장비 머리·인터페이스 탭(`monitored=all`)·이웃 탭·인터페이스 화면, 응답이 시드 문자열을 실어 오는지 먼저 확인)·T-E2E-ndm-14(varbind)·`required/ndm.yaml` 2.12-13, c의 E2E 몫은 T-E2E-ndm-15·2.12-9 | E2E·보안 | SEC-124 |
| T-UI-ndm-1~6 | (C-307) 장비 목록(`features/network/NetworkListPage.test.tsx`): 요약 타일, 표 열, 필터·정렬, 상태 표시, 수집 문자열 텍스트 렌더, 빈 상태 | 컴포넌트 | C-307 |
| T-UI-ndm-10~17 | (C-307) 장비 상세 탭: 개요·인터페이스·하드웨어·이웃·이벤트·메트릭·설정·수집 상태(사유·힌트 번역) | 컴포넌트 | C-307 |
| T-UI-ndm-20~24 | (C-307) 인터페이스 상세·트랩 목록·트랩 상세(varbind 표)·프로필 화면·가용률 표시 | 컴포넌트 | C-307 |
| T-UI-ndm-30~36 | (C-307, SEC-120) 관리: 장비 등록 폼(v3 프로토콜 12종·경고), CSV 미리보기, 자격 증명 쓰기 전용(닫은 뒤 DOM에 비밀 0), 범위 입력, 발견 확인 대화상자(주소 수·예상 시간), 트랩 설정(엔진 ID 복사), 의존 관계 | 컴포넌트 | C-307, SEC-120 |
| T-UI-ndm-37 | (C-307 PD-5) 장비 폼의 팀(`features/network/admin/AdminNetworkPage.test.tsx`): 현재 팀 체크·변경 → PUT 본문 `teams` 전체 목록, 새 장비는 빈 목록, 장비당 16개 상한(나머지 비활성·안내), 9개 이상이면 검색, 팀 이름 텍스트 렌더, CSV 머리 줄에 `teams` 열과 안내 | 컴포넌트 | C-307 |
| T-UI-ndm-38 | (C-307 PD-5) 장비 설정 탭의 팀(`features/network/DevicePage.test.tsx`, 관리자): 이름 표시·없으면 "팀 없음", 체크 변경 시에만 저장 활성, 저장 = 주소 + 팀 전체 목록 PUT, 저장 뒤 새 값·안내, 거부(400 `teams: not_found`)는 오류 표시·선택 유지, XSS 팀 이름 텍스트 | 컴포넌트 | C-307 |
| T-UI-ndm-39 | (C-307 PD-5) 팀 관리 화면의 장비 수·목록 링크(`features/admin/teams/TeamNetworkDevices.test.tsx`, 읽기 전용): 수 = `GET /network/devices?team=<이름>&limit=1`의 `meta.total`, 링크 `/network?team=<이름 인코딩>`, 0대면 링크 없음, 읽기 실패 안내, 배정 컨트롤 없음, XSS 팀 이름 텍스트. 목록 몫(`NetworkListPage.test.tsx`): URL `team`이 상단 팀 필터 대신 요청의 `team` | 컴포넌트 | C-307 |
| T-E2E-ndm-1~10 | (C-307) 실서버 스택 + snmpsim 장비 3대(`ui/e2e/specs/network.spec.ts`, 시드 (g) `ui/e2e/stack/seed/ndmDevices.ts`: 스택 네트워크의 사설 주소라 루프백 키 불필요, cisco-ios SNMPv3(실행마다 무작위 암호, env 파일만)·fortinet-fortigate SNMPv2c·XSS 녹화 장비, 관리 API로 자격 증명·장비 등록 후 첫 폴링 대기). 1 목록 타일·행(순서·상태·이름·주소·인터페이스)·down 필터 = API, 2 장비 머리·개요 탭(차트 = 지표 응답, 바쁜 인터페이스·최근 이벤트), 3 인터페이스 탭(관리자는 행마다 예상 속도 편집), 4 인터페이스 화면·장비로 돌아가기, 5 하드웨어 트리, 6 LLDP 이웃, 7 이벤트·지표 탐색기, 8 수집 상태(ping auto의 icmp_unavailable 안내, 조회자는 설정 탭 없음, 관리자는 자격 증명 이름), 9 사용 중 프로필, 10 1366×768 모든 화면·탭 가로 스크롤 없음·axe Critical 0 | E2E | C-307 |
| T-E2E-ndm-11~15 | (C-307) 트랩: 트랩 수신을 켜고(개인정보 모드 plain) 방화벽 컨테이너 안에서 `snmptrap`(외부망 없음): coldStart·같은 linkDown 3건·XSS varbind 엔터프라이즈 트랩, 장비 아닌 단명 컨테이너에서 coldStart 1건(미매칭). 11 목록 = API·OID 검색, 12 linkDown 1행 + 60초 창 끝 `dedup_summary` 1행 ×2, 13 coldStart → 장비 reboot 이벤트·장비 트랩 링크(device 필터) = API, 14 varbind 표 = 트랩 상세 API(XSS 값은 텍스트), 15 미매칭은 관리자만(토글 = API, 조회자 `unmatched=true` 403·기본 목록에 없음) | E2E | C-307, SEC-124 |
| T-E2E-ndm-16~18 | (C-307) 알림(직렬, Docker CLI 필요라 e2e:docker 안은 사유와 skip): 권장 규칙 ndm_device_down·ndm_snmp_unresponsive 적용 → XSS 장비 컨테이너 `docker pause` → 16 device_down FIRING·장비 down(화면 = API), 17 같은 장비 snmp_unresponsive FIRING이 device_down에 억제(`inhibited_by`, V036 규칙 1. 장비가 응답하지 않으면 인터페이스 지표도 끊기므로 억제 확인 대상은 "SNMP 응답 없음"), 18 `docker unpause` → RESOLVED·장비 up. 권장 규칙은 남긴다(삭제한 템플릿은 다시 만들지 않으므로 재사용 스택에서 지우면 다음 실행이 실패) | E2E | C-307 |
| T-E2E-ndm-30~33 | (C-307) 시각 기준 이미지(e2e:docker 전용): 목록·장비 상세·트랩·관리 | E2E | C-307 |
| T-E2E-ndm-40~52 | (C-307) 필수 요소 `required/ndm.yaml`(05 §2.12 제안 13항목): 스택이 장비를 시드하므로 C-307을 실행 소유자(`RUNNING_OWNERS`)로 두고 항목마다 경로 + `required/ndmChecks.ts` 검사 1개(화면 = 페이지가 받은 응답 = 같은 질문의 API). 2.12-7·2.12-11은 관리자 | E2E | C-307, SEC-120, SEC-122, SEC-124 |

### A.28 JENNIFER 수준 P0 (ADR 초안 C-308~C-321, SEC-125~129)

예약 범위: T-AG-100~129, T-SV-360~399(JDBC·채널·설정·액티브 360~385, 생존 판정 386~399), T-SEC-121~130, T-UI-360~399, T-API-360~369, T-E2E-jdbc-issues-*·alert-sound-*·notify-channels-*·active-detail-*·instance-liveness-*. 설계는 10 §20, 11 DSN-11-12, 12 §4.2·§5.14, 14 DSN-14-21, 15 §6.4·§9.6·§9.9a, 16 §8.6~8.9. 아래 행은 설계 초안이며 시험 클래스 이름은 제안이다(갈래가 바꾸면 이 표도 고친다).

생존 판정(C-320, 사용자 승인 2026-12-08)은 기존 시험의 기대값을 바꾼다: T-SV-022·022a·023, `OutageIT`, `ClockSkewIT`, T-SV-020e, T-E2E-dashboard-5, 에이전트 `ConnectionTransportTest`. 수치가 바뀐 설계를 따르는 갱신이며 단언을 빼거나 느슨하게 하는 변경이 아니다. 목록은 T-SV-399.

**에이전트: JDBC 자원 추적(C-309~C-312)**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-100a~f | (C-309) `CONNECTION_NOT_CLOSED`(`jdbc/ConnTrackTest`, 실제 H2 + Hikari): a 트랜잭션 종료 때 열린 대여 → step 1개·flags 비트 / b 정상 반납 0 / c 다른 스레드로 넘긴 커넥션 제외 / d 지연 핸들(C-184 (3))은 실제 획득만 / e 라우팅·위임 프록시가 안쪽 커넥션을 중첩 close → 오탐 0(DSN-10-21) / f close 예외도 닫힘 | 단위 | F-A03, C-309 |
| T-AG-101a~d | (C-309) `STATEMENT_NOT_CLOSED`·`RESULTSET_NOT_CLOSED`: a 이번 대여의 열린 Statement 수 / b Statement를 닫으면 ResultSet은 세지 않음 / c 다른 커넥션 Statement 무관 / d 풀이 반납 때 대신 닫아도 기록(U-21) | 단위 | F-A03, C-309 |
| T-AG-102a~h | (C-311) `COMMIT_MISSING`: a autocommit=false + 쓰기 + 반납 → 1 / b 읽기만 → 0 / c commit·rollback 뒤 → 0 / d `setAutoCommit(true)`는 커밋 / e 풀 기본 autocommit=false(getter 1회, U-22) / f XA·JTA 접두 6종·`XAConnection` 제외 / g `ignore-pools` / h `commit-missing.enabled=false` | 단위 | F-A03, C-311 |
| T-AG-103a~c | (C-311) 쓰기 SQL 분류: a 키워드 표(INSERT~DDL·`{call`) / b `SELECT … FOR UPDATE`·`FOR SHARE` 쓰기 / c `<unparsed>`는 쓰기, sqlId 캐시 1바이트 | 단위 | C-311 |
| T-AG-104a~c | (C-309) `FETCH_EXCESS`: a 임계 도달 표시·마감 때 기록 / b 실행당 1건 / c 임계 설정 범위(100~10,000,000) | 단위 | F-A03, C-309 |
| T-AG-105a~d | (C-309) `CONNECTION_HELD_LONG`(가짜 시계·`argos-watch` 틱): a 임계 넘은 대여 표시, step은 앱 스레드가 반납·종료 때(DSN-10-23) / b 대여당 1회 / c 트랜잭션 밖 대여 → `JDBC_LEAK_SUSPECTED` 분당 1건·수 합산 / d 버려져 GC된 커넥션 → 칸 비움·`where=gc` | 단위 | F-A03, C-309 |
| T-AG-106a~c | (C-312) 상한: a 등록부 1,024칸 가득 → `argos_agent_jdbc_track_overflow_total`만 / b 트랜잭션당 `ConnTrack` 8개·Statement sqlId 슬롯 8개 넘으면 수만 / c 트랜잭션당 `JDBC_ISSUE` step 8개 넘으면 flags·카운터만 | 단위 | C-312 |
| T-AG-107a~e | (C-312) 획득 스택: a `off` / b `on-leak`: 문제 뒤 그 풀 다음 1,000건 / c `sampled` 100건당 1 / d 건너뛸 프레임 접두·위 30개·FRAME 사전 id / e 초당 10건 상한, 1분 비용 > 앱 CPU 0.5% → 10분 끔·자가 진단·WARN 1줄 | 단위 | C-312 |
| T-AG-108a~b | (C-310) 기능 협상: a `ServerHello.features`에 `jdbc_issue_step` 없음 → step 0(flags 필드는 보냄) / b 있음 → step | 단위 | C-310, DSN-11-12 |
| T-AG-109a~c | (C-310) 메트릭: a `jdbc_resource_issues_total{kind,pool}` delta / b `jdbc_connections_held_long{pool}` gauge / c 풀 16개 넘으면 `_other_` | 단위 | C-310 |
| T-AG-110a~c | (C-312) 킬 스위치·원격 설정: a `jdbc.leak.enabled=false` → 자원 추적 0, 기존 SQL·DBC step 불변 / b 원격 push로 켜고 끔(재변환 없음) / c 새 키가 `remote-config.allow` 기본값에 있음 | 단위 | C-312 |
| T-AG-111 | (C-312) 비용 실측(`jdbc/ConnTrackCostTest`, 참고값, 전용 장비에서만 판정): 대여 ≤ 150ns·반납 ≤ 100ns·Statement ≤ 20ns·틱 ≤ 20µs | 측정 | C-312, N-01 |
| T-AG-112a~f | (C-309) 풀 모듈 시험(`jdbc` 모듈 check, Hikari·Tomcat·DBCP2 각각, JDK 8·17): a~c 종류별 판정 / d 풀 기본 autocommit getter / e 풀이 반납 때 Statement를 닫는 동작(U-21) / f `[jp0-jdbc]` 결과 줄 | 모듈 | F-A03, C-309 |
| T-AG-113a~c | (C-309, 오탐) 정상 경로 무오탐(하네스, shop-boot2@8·shop-boot3@21): a Spring `@Transactional`·JPA·JdbcTemplate 1만 요청 → 자원 문제 0 / b 배치(shop-batch) 정상 실행 0 / c 라우팅 데이터소스(`SAMPLE_ROUTING_DS`)·위임 래퍼(`SAMPLE_DRIVER_WRAPPER`) 0 | 통합 | C-309 |
| T-AG-114a~f | (C-309) 자원 문제 종단(하네스 + FakeCollector, 샘플 앱 스위치 `/api/jdbc-fault?kind=`): a~f 종류 6개마다 step·flags·메트릭·(트랜잭션 밖) 이벤트, 앱 응답·예외 불변 | 통합 | F-A03, C-309 |
| T-AG-115a~b | (C-309) 계측 경계: a 변환 베이스라인·premain 클래스 예산 재녹화 diff를 PR에 / b 새 Advice가 ADV-01~04·A-1~A-9(`ConnTrack` bootstrap 값 타입, 트랜잭션 참조 없음) 규칙 통과(archTest) | 아키텍처 | C-309 |

**에이전트: 액티브 상세(C-319)**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-116a~d | (C-319) 스냅샷 필드(`active/ActiveDetailTest`): a `step_elapsed_ms`·`step_target_id`·`step_rows`·`sql_count` / b `IN_FETCH` 진입(ResultSet 반환)·이탈(ResultSet close·다음 execute·Statement close) / c 쓰기 순서 공개(volatile 쓰기 앞) / d 질의당 volatile 쓰기 1회 증가만 | 단위 | F-U04, C-319 |
| T-AG-117a~d | (C-319) `step_detail`: a `active.detail-min-ms` 미만 비움 / b HTTP는 쿼리 버림 + `url_path` 마스킹, ≤ 512B / c SQL 바인드는 `capture.sql-parameters` ≠ masked일 때만 / d masked면 비움 | 단위 | C-319, SEC-128 |
| T-AG-118 | (C-319, U-23) `StepBuffer` 동시성(`trace/StepBufferSnapshotTest`, 작성 스레드 1 + 읽기 스레드, 성장 반복): 근사 사본이 앞부분을 잃지 않음·찢긴 step 0 | 단위 | C-319 |
| T-AG-119a~d | (C-319) `ACTIVE_PROFILE` 명령: a 끝난 트랜잭션 `FAILED not_active` / b 없는 id `not_found` / c 진행 중 step `running = true` / d 요약 모드 `summarized = true`·집계 맵 비접근 | 단위 | C-319 |
| T-AG-120a~c | (C-319) 액티브 상세 종단(하네스, shop-boot3@21 `/api/slow?sql=…`·`/api/slow-ext`): a 실행 중 SQL 스냅샷 경과·대상·행 수 / b 실행 중 외부 호출 "METHOD /path"(쿼리 없음) / c 부분 프로파일 왕복 | 통합 | F-U04, C-319 |

**에이전트: 생존 신호(C-320, 사용자 승인 2026-12-08)**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-121a~b | (C-320) 주기: a `heartbeat_interval_s` 5 따름 / b 이전 서버 30 그대로 | 단위 | F-S28, C-320 |
| T-AG-122a~d | (C-320) GC 증거: a `gc_pause_max_ms`·`gc_pause_total_ms`(pause만, D-25) / b `heap_after_gc_permille` / c `metrics.gc-events.enabled=false`여도 리스너 동작, 이벤트 전송은 없음 / d 알림 정보 없는 JVM은 0(U-24) | 단위 | F-S28, C-320 |
| T-AG-123a~b | (C-320) `stall_max_ms`: a 틱 (실제 − 예정) 최댓값 / b heartbeat마다 초기화 | 단위 | C-320 |
| T-AG-124a~c | (C-320) 즉시 heartbeat: a GC 정지 ≥ 1,000ms·틱 지연 ≥ 2,000ms → `early = true` / b 초당 1회 상한 / c 큐잉만(호출 스레드 대기 0) | 단위 | C-320 |
| T-AG-125a~d | (C-320) 빠른 재접속(`ConnectionTransportTest` 확장, FakeCollector): a 뜻밖 끊김 0.5·1·2·4·8초(±20%) / b 8초 10분 뒤 30초 상한 / c `REPLACED`·토큰 거부·`SERVER_SHUTDOWN{retry_after}`은 이전 규칙 / d `LIVENESS_TIMEOUT`도 빠른 스케줄 | 통합 | F-S28, C-320 |
| T-AG-126a~b | (C-320) 정지 종단(하네스, Linux 전용, 그 밖 사유와 skip): a 앱 JVM `SIGSTOP` 15초 → `SIGCONT` 뒤 첫 heartbeat `early`·`stall_max_ms` ≥ 15,000 / b 큰 힙 + Serial GC로 긴 정지 → `gc_pause_max_ms` | 통합 | C-320 |
| T-AG-127 | (C-312·C-319·C-320) 설정 키 스냅숏 `agent-config-keys.txt`(T-API-009 에이전트 몫)에 10 §20.4 키 8개·`remote` 표시, `docs/agent-config.md` 행 | 계약 | C-312 |

**서버: JDBC·채널·사용자 설정·액티브(C-310~C-319)**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-360a~d | (C-310) JDBC 적재(`ingest/JdbcIssueIngestIT`, FakeAgent + 실제 PG·ClickHouse): a `ServerHello.features`에 `jdbc_issue_step` / b flags → `xlog.jdbc_issues` / c `JDBC_ISSUE` step → `profile_step.type = 12` 필드 왕복 / d `JDBC_LEAK_SUSPECTED` → `events`·실시간 `event` | 통합 | F-A03, C-310 |
| T-SV-361a~c | (C-310) 알림 지표: a `jdbc_connection_leaks` = not_closed + held_long 창 합 / b `jdbc_statement_leaks` = statement + resultset / c 인스턴스·앱 단위 | 단위 | C-310 |
| T-SV-362a~d | (C-310·C-320) 템플릿(`AlertTemplatesIT` 확장): a 새 5종(JDBC 4·`instance_busy`) 정의 / b 새 앱만 권장 규칙 생성, 기존 앱은 '새 템플릿' / c `jdbc_connection_leak`·`jdbc_commit_missing`의 `on_fire_capture: thread_dump` / d 기본 템플릿 수 단언을 새 수로(설계 변경 갱신) | 통합 | F-S24, C-310 |
| T-SV-363a~d | (C-310) 조회(`api/jdbc/JdbcIssuesApiIT`): a `GET /apps/{id}/jdbc-issues` 종류·SQL·풀·서비스 묶음 / b 필터 `jdbc_issue`(XLog·검색) / c 트랜잭션 상세 `JDBC_ISSUE` step 이름·획득 스택 프레임 풀이 / d 보존 밖 `retention_exceeded` | 통합 | C-310 |
| T-SV-364 | (C-310) XLog push 점 `jdbc_issues`(0이면 없음) | 통합 | C-310 |
| T-SV-365a~d | (C-315) Teams(`alert/channel/TeamsChannelTest` + 루프백 수신기): a Adaptive Card 1.4 봉투 형식 / b FactSet·항목 ≤ 10줄·`Action.OpenUrl` / c 28KB 넘으면 항목 줄임 / d 200·202 성공, 그 밖 실패 | 단위 | F-S06, C-315 |
| T-SV-366a~e | (C-315) Telegram: a `sendMessage` JSON·`parse_mode` 없음 / b `"ok":true` 판정 / c 429 `retry_after` ≤ 30초 대기·넘으면 실패 / d 경고 `disable_notification` / e `api_base` 변경(목적지 검증 대상) | 단위 | F-S06, C-315 |
| T-SV-367a~g | (C-317) SNMP trap(`alert/channel/SnmpTrapChannelIT`, 루프백 SNMP4J 수신기, 시험 픽스처): a v2c trap varbind 표 / b v3 authPriv SHA-256·AES-128 / c inform 응답·error-status 기록 / d 엔진 ID = `settings ndm.engine_id` / e `snmp.engine_boots`가 첫 송신 전에 저장·기동마다 증가 / f 채널 클래스에 `org.snmp4j` import 없음(어댑터만, 24 §2.4) / g 수신 포트를 열지 않음 | 통합 | F-S06, C-317 |
| T-SV-368a~f | (C-318) 본문 템플릿 웹훅: a JSON·form·text 렌더 / b `per_item` ≤ 20 / c `success_match` / d `sign` → `X-Argos-Signature` / e 헤더 ≤ 10·값 ≤ 1KiB / f 렌더 ≤ 16KiB | 단위 | F-S06, C-318 |
| T-SV-369a~c | (C-315) 재시도 공통: a 408·429·5xx·연결 실패·타임아웃만 재시도 1s·5s·30s / b 그 밖 4xx 즉시 실패 / c 연속 3회 `failing` → 다른 채널 self 알림(T-SV-034 경로) | 통합 | C-315 |
| T-SV-370a~d | (C-315·C-316) 채널 API(`api/alerts/ChannelsApiIT` 확장): a 4종 생성·수정·마스킹 GET / b 422 detail 코드(형식·약한 SNMP·변수 든 URL) / c 시험 전송 견본 값 / d 모르는 종류(`script` 포함) 422 | 통합 | C-315 |
| T-SV-371a~b | (C-318) `POST /alerts/channels/template-preview`: a 렌더 결과만, 보내지 않음(수신기 요청 0) / b 관리자 전용 | 통합 | C-318 |
| T-SV-372a~b | (C-316) 허용 대역 키: a `argos.alert.allow-cidrs`가 4종·기존 웹훅에 적용 / b 이전 키 별칭·WARN 1줄 | 단위 | C-316 |
| T-SV-373 | (C-315) `secrets rekey`·`verify`가 새 채널 비밀 필드를 포함(`AdminCliSecretsIT` 확장) | 통합 | C-315, SEC-125 |
| T-SV-374a~d | (C-313) 사용자 설정(`api/auth/PreferencesApiIT`): a GET 기본값 / b PUT 알려진 키·범위·≤ 4KiB, 그 밖 400 / c 사용자 삭제 시 함께 삭제 / d 다른 사용자 설정 접근 경로 없음 | 통합 | C-313 |
| T-SV-375a~c | (C-319) 액티브 중계(`realtime/ActiveDetailIT`): a WS `active` push·목록 REST에 SQL `step_detail` 없음 / b 단건 `GET /apps/{id}/active/{txId}` 포함 / c 이름 사전 풀이 | 통합 | F-U04, C-319 |
| T-SV-376 | (C-317) `docs/snmp/ARGOS-ALERT-MIB.txt`의 OID·varbind = 코드 상수(base OID 기본값 포함) | 단위 | C-317 |
| T-SV-377a~d | (C-319) `ACTIVE_PROFILE`(`admin/CommandRoutingIT` 확장): a 운영자 이상 / b 쿨다운·동시 1건 / c 결과 봉투 암호화·30일·`approximate`·`running` / d `not_active`·`not_found` 표시 | 통합 | C-319, SEC-128 |
| T-SV-378a~b | (C-310·C-315·C-319) OpenAPI: a 새 경로·필드 생성본 = 커밋본, `step_detail`·JDBC 이름에 `x-argos-untrusted` / b 목록 `x-argos-limits` | 계약 | DSN-14-21 |
| T-SV-379a~c | (C-310·C-313·C-320) 마이그레이션(`MigrationStartupIT` 확장): a PG `user_preferences`·`instances.status_cause`·`status` 값 BUSY / b CH `xlog.jdbc_issues`·`profile_step` Enum8 12 / c 멱등 재실행·이전 행 기본값 | 통합 | C-310 |
| T-SV-380 | (C-315) 4종 종단 지연(`AlertDeliveryLatencyIT` 확장): 조건 충족 → 루프백 수신기 4종 수신 ≤ 30초, `[jp0-channels]` 줄 | 통합 | F-S06, C-315, N-23 |
| T-SV-381 | (C-313·C-314) WS `alert` push가 REST와 같은 이름으로 `from_state`·`held_by_maintenance`·`inhibited_by`를 싣는다(`alert/engine/AlertPushEventTest`, WS 프레임 벡터 갱신) | 단위 | C-313 |
| T-SV-382~385 | 예약(구현 갈래가 필요 시 쓰고 이 표에 행 추가) | - | - |

**서버: 생존 판정(C-320·C-321, 사용자 승인 2026-12-08)**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-386a~j | (C-320) 상태 기계 표(`session/InstanceStateMachineTest`, 가짜 시계): a 스트림 종료 즉시 STALE `stream_closed` / b 종료 15초 → DOWN / c 공백 12초 STALE `heartbeat_missed` / d 공백 20초 DOWN / e 증거 있으면 12초 BUSY / f BUSY 60초 → DOWN `busy_timeout` / g BUSY 중 스트림 종료 → STALE / h 회복 → UP·`recovered_after_ms`·`confirmed_cause` / i WARN 겹침 / j 1초 평가 틱 | 단위 | F-S28, C-320 |
| T-SV-387a~f | (C-320) 바쁨 증거 E1~E5 각각 + 10분 창 만료 뒤 증거 없음 | 단위 | C-320 |
| T-SV-388a~c | (C-320) Bye: a Bye 뒤 5분 안 STALE·DOWN 없음 / b 5분 뒤 DOWN `agent_bye` / c 유예 안 재접속 이벤트만 | 단위 | F-S28, S-17 |
| T-SV-389a~c | (C-320) 서버 기동 유예: a 60초 동안 저장 상태 유지·판정 없음 / b 재접속 없으면 DOWN `no_reconnect_after_restart`(STALE 거치지 않음) / c 유예 안 재접속 UP | 단위 | C-320 |
| T-SV-390a~c | (C-320) 설정 검증(`ConfigValidation` 단위): a 기본값 통과 / b 규칙 5개 각각 위반 → 기동 거부 / c `stale-after` 별칭 | 단위 | C-320 |
| T-SV-391a~d | (C-320) `LIVENESS_TIMEOUT`·흔들림: a 공백 DOWN → `SessionClose{LIVENESS_TIMEOUT}`·세션 취소 / b 10분 5구간 → WARN `liveness_flap` 10분 / c 상태 이벤트 시간당 30건 상한·`argos_session_state_events_suppressed_total` / d idle 타임아웃 90초 고정 | 단위 | C-320 |
| T-SV-392a~e | (C-320) 상태 종단(`session/InstanceStateIT` 갱신, FakeAgent + `MutableClock` + 실제 PG): a 12·20·15·60초 경로 / b 이벤트 detail `cause` / c `instances.status_cause` / d 1분 저장 주기 / e 5초 heartbeat | 통합 | F-S28, C-320 |
| T-SV-393a~d | (C-321) 수집 중단·정지 구간(`session/OutageIT` 갱신): a 10초 미만 의심은 구간 없음 / b STALE·DOWN 포함 ≥ 10초 → `outages[]` `session_lost` / c BUSY만 → `pauses[]` / d `agent_bye`·`server_down` 불변 | 통합 | D-18, C-321 |
| T-SV-394a~e | (C-321) 알림(`alert/AlertInstanceStateIT` 갱신): a 스트림 종료 15초 → `instance_down` FIRING / b `for: 30s` 규칙은 20초 끊김에 FIRING 없음 / c `instance_busy` FIRING·RESOLVED / d STALE 알림 0 / e Bye 5분 무알림·워밍업 불변 | 통합 | F-S06, C-321 |
| T-SV-395a~b | (C-321) 전체 현황·목록(`session/OverviewStateIT` 갱신): a 최악 순서 DOWN > STALE > BUSY > WARN > UP / b BUSY는 `instances_up`에 넣지 않음 | 통합 | C-321 |
| T-SV-396a~c | (C-320) 부하 시험 재기동 장면(`serverLoadTest` 추가 단계): a 5,000 인스턴스 heartbeat 초당 1,000건 PG 쓰기 0 / b 서버 재기동 뒤 재접속 몰림이 8초 상한 + 지터로 퍼짐·IP당 Hello 상한(T-SEC-15) 안 / c 기동 유예 안 DOWN 0 | 측정 | C-320, N-06 |
| T-SV-397a~b | (C-320) 시계 차(`session/ClockSkewIT` 갱신): a 5초 heartbeat 표본 5개 창 판정 / b WARN 흔들림 없음 | 통합 | C-320 |
| T-SV-398a~b | (C-320) 생존 판정 종단(실제 에이전트 + 실서버, `-Pagent.e2e`): a 앱 JVM 강제 종료 → 15초 안 DOWN / b `SIGSTOP` 15초(Linux) → BUSY 또는 STALE → 회복 UP·`confirmed_cause` | 통합 | F-S28, C-320 |
| T-SV-399 | (C-320) 바뀌는 기존 기대값 목록 = 구현 갈래 지시서 표(InstanceStateMachineTest, T-SV-022·022a·023, OutageIT, ClockSkewIT, ConfigValidation 단위, T-SV-020e·시드 `outage.ts`, T-E2E-dashboard-5, ConnectionTransportTest). 리뷰가 단언 수 감소 0을 확인 | 리뷰 | C-320 |

**보안(SEC-125~129)**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SEC-121a~c | (SEC-125) 새 채널 비밀값(`security/alert/NewChannelSecretsSecurityTest`): a PG 덤프에 심은 URL·봇 토큰·커뮤니티·v3 암호·비밀 헤더 평문 0 / b GET 마스킹 / c rekey 뒤 복호화·이전 키 제거 | 보안 | SEC-125 |
| T-SEC-122a~b | (SEC-125) 서버 로그·예외·`notification_deliveries`·진단 번들에 위 비밀값 0(Telegram 경로 토큰 포함, 실패·재시도 경로 포함) | 보안 | SEC-125 |
| T-SEC-123a~d | (SEC-126) 목적지 검증: a 4종 × 금지 대역 10종 422 / b 저장·수정·시험·실제 전송 4지점 / c 리다이렉트 미추종 / d URL·헤더 변수 거부 | 보안 | SEC-126 |
| T-SEC-124a~c | (SEC-126) SNMP: a MD5·DES·noAuthNoPriv 거부 / b v2c·SHA-1·authNoPriv 경고와 저장 / c 서버 UDP 수신 소켓 없음(채널 때문에 여는 포트 0) | 보안 | SEC-126 |
| T-SEC-125a~d | (SEC-127) 본문 템플릿: a 형식별 이스케이프 벡터(JSON 따옴표·역슬래시·제어 문자, form 퍼센트, text 제어 문자) / b 문법 밖(`{{#if}}` 등) 422 / c 악성 견본 값 렌더 검사 / d 16KiB 초과 422 | 보안 | SEC-127 |
| T-SEC-126a~c | (SEC-128) 액티브 바인드: a 시드 센티널 바인드가 WS·목록·서버 로그에 0 / b 단건 REST 권한별(`full`은 `pii.view`만, 그 밖 `step_detail_restricted`) / c 열람 감사 `SENSITIVE_VIEW active_binds` | 보안 | SEC-128 |
| T-SEC-127a~c | (SEC-128) 부분 프로파일: a 조회자 403 / b `command_results` 평문 0 / c 열람 감사 | 보안 | SEC-128 |
| T-SEC-128 | (SEC-128) JDBC 자원 문제 데이터(step·이벤트·메트릭·API)에 바인드·원문 SQL 센티널 0 | 보안 | SEC-128 |
| T-SEC-129a~d | (SEC-129) 브라우저(Playwright): a 알림 중 외부 요청 0·서비스 워커 등록 0 / b 규칙 이름 XSS 시드가 데스크톱 알림·`aria-live`에 텍스트로 / c 볼 수 없는 앱 알림 소리·통지 0 / d 브라우저 저장소에 알림 내용 없음 | 보안 | SEC-129 |
| T-SEC-130 | (SEC-129) 생존 판정 중 서버의 앱 호스트 방향 연결 0(서버 프로세스 아웃바운드 연결 감시, 인스턴스 DOWN·BUSY 경로 포함) | 보안 | SEC-129, N-17 |

**UI·API·E2E**

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-360~364 | (C-313) 소리(`features/alerts/sound/*.test.ts`, 가짜 `AudioContext`): 360 사건별 소리 표 / 361 조건(심각도·점검·억제·범위) / 362 반복 `repeat_s`·ACK 멈춤 / 363 자동 재생 차단 알약·`resume()` / 364 기기 음소거 `argos.ui.alertMute` | 컴포넌트 | F-S06, C-313 |
| T-UI-365~367 | (C-313) 탭 하나만 울림: 365 Web Locks 지도자 / 366 `BroadcastChannel` 나눔 / 367 둘 다 없을 때 `event_id` 30초 표식 | 컴포넌트 | C-313 |
| T-UI-368~371 | (C-313) 데스크톱 알림: 368 권한 요청은 사용자 클릭에서만 / 369 제목·본문 ≤ 200자·`tag`·심각 `requireInteraction` / 370 클릭 딥링크 / 371 텍스트만(SafeText 규칙) | 컴포넌트 | C-313, SEC-129 |
| T-UI-372~373 | (C-313) 내 계정 설정 카드: 372 폼·검증·저장 / 373 권한 상태 표시(허용·차단·미정) | 컴포넌트 | C-313 |
| T-UI-374~375 | (C-314) 상황판: 374 소리 배지 3상태 / 375 확인 안 된 심각 반복 | 컴포넌트 | F-U21, C-314 |
| T-UI-376~380 | (C-315~C-318) 채널 폼: 376 Teams / 377 Telegram(토큰 재입력·표시 안 함) / 378 SNMP(엔진 ID 복사·v2c 경고·약한 알고리즘 비활성) / 379 템플릿 웹훅(변수 삽입·미리보기 텍스트 표시) / 380 저장 뒤 DOM에 비밀 0 | 컴포넌트 | C-315, SEC-125 |
| T-UI-381~384 | (C-310) JDBC: 381 SQL 통계 `tab=jdbc-issues` 표 / 382 트랜잭션 상세 경고 알약·`JDBC_ISSUE` 행·획득 스택 / 383 XLog 필터 칩 `jdbc_issue` / 384 빈 상태·`retention_exceeded` | 컴포넌트 | C-310 |
| T-UI-385~388 | (C-319) 액티브: 385 세그먼트 `view=all\|sql\|http` / 386 실행 중 SQL 열(경과·대상·행 수·바인드는 단건 응답만) / 387 `step_detail_restricted` 표시 / 388 부분 프로파일 열기·`approximate`·`running` 표시 | 컴포넌트 | F-U04, C-319 |
| T-UI-389~392 | (C-321) 상태 표시: 389 `StatusBadge` STALE '다운 의심'·BUSY '바쁨'·툴팁 원인 / 390 모르는 값 '알 수 없음' / 391 최악 순서·UP 수 / 392 차트 `pauses[]` 빗금 띠 ≠ `outages[]` | 컴포넌트 | F-S28, C-321 |
| T-UI-393 | (C-314) 상단 바 스피커 단추: 사용자 소리가 켜졌을 때만 보이고 `aria-pressed`로 음소거 상태, 자동 재생 차단이면 알약(`alerts/sound/AlertSoundController.test.tsx`) | 컴포넌트 | C-314 |
| T-UI-394~399 | 예약 | - | - |
| T-API-360~363 | (DSN-14-21) 가산 계약: 360 인스턴스 `state` BUSY·`state_cause`·`state_since`·`liveness` / 361 `collection-health` `pauses[]` / 362 `/auth/me/preferences` / 363 채널 종류 4개 설정 스키마 | 계약 | DSN-14-21 |
| T-API-364~366 | (DSN-14-21) 364 `/apps/{id}/jdbc-issues` / 365 단건 액티브·목록 가산 필드 / 366 명령 `active_profile` 결과 형식 | 계약 | DSN-14-21 |
| T-API-367~369 | 예약 | - | - |
| T-E2E-jdbc-issues-1~4 | (C-310) 실서버 스택 + 실제 에이전트(shop-boot3 `/api/jdbc-fault`): 자원 문제 탭 = API, 트랜잭션 상세 step, XLog 필터, 1366×768 | E2E | F-A03, C-310 |
| T-E2E-alert-sound-1~5 | (C-313·C-314) 실서버 알림 → 소리 호출(가짜 `AudioContext` 주입)·데스크톱 알림(권한 허용 컨텍스트)·탭 2개 중 1개만·상황판 반복·외부 요청 0 | E2E | C-313, SEC-129 |
| T-E2E-notify-channels-1~4 | (C-315) 채널 화면 4종 생성·시험 전송 → 루프백 가짜 수신기(`e2e/fixtures/fakeReceivers.ts` 확장, SNMP는 Node `dgram` 수신만) 수신·마스킹 표시 | E2E | C-315 |
| T-E2E-active-detail-1~3 | (C-319) 액티브 세그먼트·실행 중 SQL·부분 프로파일(실제 에이전트, 호스트 JVM 시험은 e2e:docker 안 skip) | E2E | F-U04, C-319 |
| T-E2E-instance-liveness-1~4 | (C-321) 1 실제 에이전트 강제 종료 → '다운 의심' 즉시·DOWN ≤ 20초 / 2 시드 프록시 정지 → 12초 안 '다운 의심' / 3 BUSY 스텁 WS 표시·빗금 띠 / 4 T-E2E-dashboard-5 갱신 라벨 | E2E | F-S28, C-321 |
| T-E2E-ops-visual-30~33 | 시각 기준 이미지(e2e:docker 전용): 채널 폼·자원 문제 탭·액티브 세그먼트·상태 배지 | E2E | C-308 |

### A.29 토폴로지 지도·전산실 뷰 서버 (ADR-0011 C-322, SEC-131~133, `docs/25`)

예약 범위: T-SV-400~419, T-SEC-131~133. 마이그레이션 T-SV-400, 그래프 단위 T-SV-401, 토폴로지 통합 T-SV-402~405, 전산실 규칙 단위 T-SV-406·407, 전산실 통합 T-SV-408~414·417, 위젯 T-SV-415, 상태 규칙 단위 T-SV-416, API 계약 T-SV-418. 화면 시험 T-UI-400~429·E2E는 VIEWS-UI 갈래.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-400 | (C-322) V040(`ops/migration/MigrationStartupIT`, 실제 PG): 표 6개·인덱스, 사이트 삭제가 전산실·랙·구조물·항목으로 이어짐, 이름 대소문자 무시 유일, 같은 랙·면·U 시작 유일, 엔터티 삭제 트리거가 항목을 남기고 `deleted_entity_id`·라벨(마지막 이름)을 채움, argos_app 권한 | 통합 | C-322 |
| T-SV-401a~j | (C-322) 그래프 조립(`ndm/topology/TopologyGraphTest`): a 양쪽 관측 합치기(both_sides, 링크 하나·멤버 하나, 안정된 id) / b 같은 장비 쌍의 인터페이스 쌍 여럿 = 링크 하나·멤버 여럿 / c 상태 우선순위 down > high_util > ok > unknown(감시하는 끝만) / d 미등록 이웃(include_unmanaged일 때만, 섀시 id당 노드 하나) / e 볼 수 없는 장비는 노드·링크가 아니고 `hidden_devices`로만 / f 풀리지 않은 원격 포트(MAC 포트 id)를 상대 장비의 관측에 합침 / g 신선도(모든 관측자의 이웃 표가 낡았을 때만 stale) / h 의존 관계(그려진 두 장비 사이, 물리 링크가 없을 때만) / i 상한(장비 500개 이름순·미등록 100개, `truncated`) / j 범위 밖 장비·자기 자신의 이웃 행은 그리지 않음 | 단위 | C-322 |
| T-SV-402a | (C-322) 그래프 종단(`ndm/TopologyFacilityIT`, 실제 서버·PG·CH·루프백 가짜 SNMP 에이전트 2대 + 무응답 장비 1대): `ndm_neighbors` 행(LLDP 양쪽·CDP 한쪽·2시간 지난 미등록 이웃)과 관리자 의존 관계 → 노드 4·링크 2(멤버 2, one_side, ok, 속도)·미등록 노드 이름·주소·섀시·unknown·stale·의존 관계 1, 15초 캐시·무효화 뒤 같은 id | 통합 | C-322 |
| T-SV-402b | (C-322) 범위 필터(`ndm/TopologyFacilityIT`): device·namespace·type, include_unmanaged·include_dependencies 끄기, 임계값 반영, 잘못된 매개변수 400(`util_threshold: out_of_range`·장비 id·종류) | 통합 | C-322 |
| T-SV-403a | (C-322) 실제 카운터의 high_util(`ndm/TopologyFacilityIT`): 1 Mbit/s 업링크의 ifHCInOctets를 초당 120,000바이트로 움직임 → 멤버·링크 high_util·사용률 80~100%, 링크 상세의 끝별 in_bps·사용률, 임계값 99면 ok | 통합 | C-322 |
| T-SV-403b | (C-322) 실제 상태의 down(`ndm/TopologyFacilityIT`): 한쪽 ifOperStatus down → 링크 down·`members_down` 1(down이 high_util보다 우선) | 통합 | C-322 |
| T-SV-404 | (C-322) 링크 상세(`ndm/TopologyFacilityIT`): 모르는 링크 404, 형식 오류 400, 미등록 끝의 광고 포트·monitored false·stale | 통합 | C-322 |
| T-SV-405 | (C-322) 저장 지도(`ndm/TopologyFacilityIT`): 생성·목록·단건·지도 그래프와 배치, 읽은 version으로 교체, 낡은 version 409 `version_conflict`(`version: stale`), 대소문자만 다른 이름 409 `already_exists`(`name: taken`), 잘못된 배치 400, 삭제·삭제 뒤 404, 감사 `TOPOLOGY_MAP_CHANGED` 3행 | 통합 | C-322 |
| T-SV-406a~d | (C-322) 상면 규칙(`facility/FacilityRulesTest`): a 격자 칸 겹침(변이 닿는 것은 겹침 아님)·격자 안 / b 랙 U 충돌(같은 면, full은 양면)·랙 안 / c 최악 상태(빈 랙은 없음) / d 가져온 랙의 첫 빈 칸(행 순서, 랙·구조물 피함) | 단위 | C-322 |
| T-SV-407a~e | (C-322) 랙 규칙(`facility/FacilityRulesTest`): (CSV) a 머리글 대소문자·순서 무관, 따옴표 안 쉼표·겹따옴표 / b 모르는·중복·필수 누락 열 거부 / c 닫히지 않은 따옴표 거부, 행 상한 / d 1,024자 넘는 필드는 1,025자로 잘라 행 규칙이 거부 / e 열 9개(`docs/25` 3.4) | 단위 | C-322 |
| T-SV-408a | (C-322) 사이트·전산실·랙·구조물(`ndm/TopologyFacilityIT`): 생성, 대소문자 무시 유일, 격자 상한, 랙·구조물 겹침 금지(`x: overlap`)·격자 밖(`outside_grid`), 격자 축소 검증, version 필수·409, 상위 id 변경 불가(`immutable`) | 통합 | C-322 |
| T-SV-408b | (C-322) 랙 항목(`ndm/TopologyFacilityIT`): 엔터티 또는 라벨, 면별 U 범위(full은 양면), 랙 안(`outside_rack`), 모르는 엔터티 `entity_not_found`, 항목 아래로 랙 높이 축소 거부 | 통합 | C-322 |
| T-SV-409 | (C-322) 상한(`ndm/TopologyFacilityIT`): 랙당 항목 120(`limit_exceeded`, `items_per_rack: too_many`), 사이트 삭제가 아래 전부를 지움 | 통합 | C-322 |
| T-SV-410 | (C-322) 종류별 상태·지표(`ndm/TopologyFacilityIT`): 장비 상태 = 장비 API 상태·활성 알림, 인터페이스 수·온도 없음 null / 호스트 CPU·메모리·가장 찬 디스크(메트릭 저장소), 인스턴스 없으면 unknown / DB 활성·차단 세션, 수집 대상 없음 `not_monitored` / 원천 없는 지표 null / 랙·전산실·사이트 최악 상태와 개수 | 통합 | C-322 |
| T-SV-411 | (C-322) 엔터티 삭제(`ndm/TopologyFacilityIT`): 항목이 `deleted` 대상으로 남고 마지막 이름이 라벨, 랙 개수 `deleted`, 상태에서 빠짐 | 통합 | C-322 |
| T-SV-412 | (C-322) `locate`(`ndm/TopologyFacilityIT`): 사이트·전산실·랙·U·면, 모르는 엔터티 404, 형식 오류 400, 토폴로지 노드의 첫 위치 | 통합 | C-322 |
| T-SV-413 | (C-322) CSV 가져오기(`ndm/TopologyFacilityIT`): dry run 줄별 결과(만들기·갱신·`duplicate_row`·`outside_rack`·`invalid_face`·`entity_not_found`·`label_required`·`overlap`)와 쓰기 0, 적용이 사이트·전산실·랙을 만들고 같은 랙·면·U 항목을 갱신, 모르는 열 400, 2,000행 초과 `limit_exceeded`, 감사 `FACILITY_IMPORTED` 2행(dry_run·applied) | 통합 | C-322 |
| T-SV-414 | (C-322) 상태 격자(`ndm/TopologyFacilityIT`): 종류별 보이는 엔터티 전부·랙 항목과 같은 상태·문제 먼저·개수·이름 정렬, 팀·namespace 필터, type·namespace는 장비만(`not_applicable`), 모르는 종류 400 | 통합 | C-322 |
| T-SV-415a~e | (C-322) 대시보드 뷰 위젯 정의(`customdashboard/DashboardViewWidgetsTest`): a 위젯 4종이 옵션·높이 8·지도·전산실·랙 id와 함께 통과 / b 최소 크기(토폴로지 6×4·전산실 4×3·랙 3×4·격자 3×2)·최대 높이 8 / c 토폴로지·전산실 옵션(지도 UUID 또는 all, 불리언) / d 랙 옵션(서로 다른 랙 1~4개, 면 front·rear·both) / e 상태 격자 옵션(kind 필수, type·namespace는 장비만 `not_for_source`) | 단위 | C-322 |
| T-SV-415f | (C-322) 위젯 4종이 있는 대시보드 저장, 지도·전산실·랙이 없어도 저장(`ndm/TopologyFacilityIT`) | 통합 | C-322 |
| T-SV-416a~d | (C-322) 엔터티 상태 규칙(`api/facility/EntityStatusRulesTest`): a 장비(down = down, unresponsive = warning, up + 활성 알림 = warning) / b 호스트(인스턴스 없음 unknown, 전부 DOWN이면 down, UP 아닌 것이 있으면 warning) / c DB(연결 불가·critical 대상 down, warning 대상 warning) / d 상태 격자 필터(필터 사이 AND·안 OR, 팀 이름 대소문자 무시) | 단위 | C-322 |
| T-SV-417 | (C-322) 엔터티 병합(`ndm/TopologyFacilityIT`): 관리자 별칭으로 발견 DB가 다른 DB에 병합되면 랙 항목이 살아남는 엔터티를 따라감(`deleted` 아님) | 통합 | C-322 |
| T-SV-418a | (C-322) 뷰 API 계약(`api/openapi/TopologyFacilityApiContractTest`, contractTest): 스키마 17종의 사용자·장비 문자열 `x-argos-untrusted`, 목록 `x-argos-limits` 행 상한(지도 100·사이트 50·locate 50·상태 격자 500·가져오기 2,000) | 계약 | C-322, SEC-131 |
| T-SV-418b | (C-322) 뷰 API 권한 매트릭스: 28개 연산의 역할(읽기 viewer·쓰기 operator)과 감사 이벤트, 16 §7.10 매트릭스(익명·역할별 허용·거부가 핸들러 전에), 보고서 `server/build/reports/permission-matrix-views.md`. NDM 계약 T-SV-330b는 저장 지도 쓰기의 operator를 받아들이도록 기대값을 넓힘 | 계약 | C-322, SEC-133 |
| T-SV-419 | 예약 | - | - |
| T-SEC-131a | (SEC-131) 마크업 시드 LLDP 이름·사이트 이름이 JSON 문자열로 바이트 그대로, 새 스키마 11종의 문자열 필드에 `x-argos-untrusted`(`security/views/TopologyFacilitySecurityTest`) | 보안 | SEC-131 |
| T-SEC-131b | (SEC-131) 이름·라벨·메모·지도 이름의 제어 문자 400 `control_character`(메모는 줄바꿈 허용) | 보안 | SEC-131 |
| T-SEC-132a | (SEC-132) 팀이 다른 두 운영자: 지도에서 상대 장비 제외·`hidden_devices` 1·링크 상세 404, 저장 지도의 그래프·단건·목록에서 상대 장비 id 제외, 운영자의 교체 뒤에도 상대 장비 범위·좌표 유지, 응답에 시드 센티널 0 | 보안 | SEC-132 |
| T-SEC-132b | (SEC-132) 랙의 `hidden` 블록(엔터티·라벨·메모·상태·지표 없음, U만)·개수 `hidden`, `locate` 404, 바꾸기·지우기 404, 실장 `entity_not_found`(모르는 id와 같은 답) | 보안 | SEC-132 |
| T-SEC-132c | (SEC-132) CSV 가져오기의 숨은 장비(이름·id) `entity_not_found`·숨은 항목 자리 `hidden_item`, 상태 격자는 보이는 장비만 | 보안 | SEC-132 |
| T-SEC-133a | (SEC-133) VIEWER 읽기 200·쓰기 19개 403, 아무것도 바뀌지 않음 | 보안 | SEC-133 |
| T-SEC-133b | (SEC-133) 감사: `TOPOLOGY_MAP_CHANGED`·`FACILITY_CHANGED`(대상 종류·created/updated/deleted·바뀐 필드만)·`FACILITY_IMPORTED`(dry_run·개수)의 행위자·대상·요청 id, 거부된 쓰기는 행 없음 | 보안 | SEC-133 |
| T-SEC-133c | (SEC-133) 서버 상한: 이름·메모 길이, 배치 600개·좌표 0~10,000, 가져오기 2,000행, 본문 1MB(`payload_too_large`) | 보안 | SEC-133 |

### A.30 토폴로지 지도·전산실 뷰 화면 (ADR-0011 C-322, SEC-131·133 UI 몫, `docs/25`)

예약 범위: T-UI-400~429, T-E2E-topo-1~4, T-E2E-topology-40~46, T-E2E-facility-1~4, T-E2E-facility-40~47. 모델 단위 T-UI-400~409, 부품 T-UI-410~422, 응답 변환 T-UI-423·424, 화면(라우트·API 스텁) T-UI-425~428, 등록 T-UI-429. E2E는 실제 스택(시드 SNMP 장비 3대: 서로 LLDP로 보는 라우터·방화벽, XSS 문자열 장비)에서 화면 = 페이지가 받은 응답 = 같은 질문의 API를 비교하고, 만든 사이트·지도·대시보드는 끝에 지운다. 체크리스트(`docs/05` §2.13·§2.14)는 `ui/e2e/required/topology.yaml`·`facility.yaml`(T-E2E-topology-40~·T-E2E-facility-40~), 나머지는 `ui/e2e/specs/topology.spec.ts`·`facility.spec.ts`. 시각 기준 이미지는 이번에 두지 않는다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-400 | (C-322) 링크 상태와 모양(색 클래스·점선·가운데 기호·속도별 굵기, 색만으로 전하지 않음), 평행 링크 묶음(그린 선 하나·멤버 수·최악 상태·속도 합), 자동 배치의 층(유형 순서·의존 깊이·순환 끊기)(`topology/model/graph.test.ts`) | 단위 | C-322 |
| T-UI-401 | (C-322) "문제만"(다운·무응답·알림·임계값 초과와 그런 링크의 양 끝), 이름·주소 찾기(가장 맞는 것 먼저), 범례 개수 | 단위 | C-322 |
| T-UI-402 | (C-322) 자동 배치: 입력 순서와 무관한 같은 그림, 위에서 아래로 층, 자리 겹침 없음, 무게중심 정렬, 넓은 층 줄바꿈, 200노드 초과는 네임스페이스 블록(`topology/model/layout.test.ts`) | 단위 | C-322 |
| T-UI-403 | (C-322) 수동 좌표: 저장 좌표 격자 맞춤·우선, 새 장비는 저장 좌표와 겹치지 않는 자동 자리 + "새로" 표시, 저장 배치 상한 600·형식 오류 무시, 맞춤·초점 보기 | 단위 | C-322 |
| T-UI-404 | (C-322) 상면도 편집 검사: 전산실 안·겹침 금지(이동·키보드·1×2 랙 돌리기), 새 랙의 첫 빈 칸, 항목에서 랙 상태(down > warning > unknown > ok, 빈 랙 회색), 앞면 표시, 칸 크기(`facility/model/floor.test.ts`) | 단위 | C-322 |
| T-UI-405 | (C-322) U 번호 두 방향(bottom_up·top_down)과 같은 U에 그리기, 앞·뒤·전체 깊이 항목, 점유(`facility/model/rack.test.ts`) | 단위 | C-322 |
| T-UI-406 | (C-322) 랙 편집 검사: 랙 안(U1~최상단), 크기 1~20, 같은 면 겹침 금지(full은 양면), U·화살표 이동(번호 방향과 무관하게 위는 위), 새 항목의 빈 시작 U, 항목 이름(엔터티·라벨·삭제됨·숨김, SEC-132) | 단위 | C-322 |
| T-UI-407 | (C-322) 포트 패널: ifIndex 순서(홀수 위 줄·짝수 아래 줄), up·down·관리 down·미감시를 색 + 기호로, 96칸 상한과 "+n"(`facility/model/ports.test.ts`) | 단위 | C-322 |
| T-UI-408 | (C-322) 상태 격자: 문제 먼저(down·warning·unknown·ok·disabled, 다음 이름) 또는 이름순, 상태별 개수, 500칸 상한과 넘친 수, 장비·DB·호스트 상태를 한 어휘로(`custom-dashboards/tv.test.ts`) | 단위 | C-322 |
| T-UI-409 | (C-322) TV 모드: `ids`(유효·중복 없음·≤ 20)·`interval`(30~600초, 기본 60) 순환, 갱신 두 번 연속 실패면 끊김 띠, 3초 움직임 없으면 커서 숨김 | 단위 | C-322 |
| T-UI-410 | (C-322, SEC-131) 토폴로지 캔버스: 유형별 노드 모양·상태 클래스·기호, 묶음 선·"×n", 알림 수·"새로", 이름은 SVG 텍스트로만, 노드·링크는 키보드 버튼(Enter = 패널), 확대·이동·맞춤, 편집 중 끌기·Shift + 화살표(`topology/TopologyCanvas.test.tsx`) | 컴포넌트 | C-322, SEC-131 |
| T-UI-411 | (C-322, SEC-131) 상면도: 랙마다 상태 클래스·기호·다운·경고 배지, 구조물 라벨, 이름은 텍스트로만, Enter = 랙 선택, 편집 중 화살표 이동·R 돌리기·밖이나 겹치는 이동 거부(`facility/FacilityViews.test.tsx`) | 컴포넌트 | C-322, SEC-131 |
| T-UI-412 | (C-322, SEC-131·132) 랙 실장도: U 두 방향, 전체 깊이 항목 두 열·뒷면 항목 뒷열만, 핵심 지표(임계 초과 표시), 숨김 항목은 이름·지표 없이 "숨김", 삭제 항목은 마지막 이름과 "삭제됨", 화살표로 U 이동 | 컴포넌트 | C-322 |
| T-UI-413 | (C-322) 포트 패널: 감시 포트의 인터페이스 링크, 상태를 클래스·기호·접근 이름으로, 인터페이스 이름은 텍스트로만 | 컴포넌트 | C-322 |
| T-UI-414 | (C-322) TV 모드 화면(API 스텁): `?tv=1` 읽기 전용 위젯·제목 텍스트·시계·마지막 갱신·같은 대시보드로 나가기, 두 번 실패 끊김 띠와 회복, 커서 숨김, `/dashboards/tv` 순환(`custom-dashboards/TvBoard.test.tsx`) | 컴포넌트 | C-322 |
| T-UI-415 | (C-322) 뷰 위젯 4종 정의: 서버 규칙과 같은 옵션·최소 크기·최대 높이 8, 직렬화(`custom-dashboards/definition.test.ts`·`layout.test.ts`) | 단위 | C-322 |
| T-UI-416 | (C-322, SEC-131) 상태 격자 보드: 상태별 개수(기호·글자), 순서대로 엔터티 링크(글자에 상태), 알림 수, "+n", 빈 안내, 이름은 텍스트로만(`custom-dashboards/widgets/StatusGridBoard.test.tsx`) | 컴포넌트 | C-322 |
| T-UI-417 | (C-322) 토폴로지 화면 본체: 찾기(가장 맞는 것으로 이동·Enter 열기·다음·없음), 문제만(편집 중 꺼짐), 개수·마지막 갱신·"갱신 안 됨" 띠, 숨김·잘림 안내, 빈 상태, 저장 지도 편집(조회자·전체 지도 없음, 초안 끌기·자동으로 되돌리기·version 저장·저장됨·충돌과 다시 읽기·실패), ko 누락 키 없음(`topology/TopologyView.test.tsx`) | 컴포넌트 | C-322 |
| T-UI-418 | (C-322, SEC-131) 옆 패널: 장비(상태 기호·글자·주소·벤더·알림·위치와 전산실·랙 링크·링크 목록·장비 화면), 미등록 이웃(관리자에게만 등록 바로가기), 링크(멤버마다 양 끝·인터페이스 링크·속도·트래픽·사용률·오류·down 수·한쪽 관측·감시하는 끝의 1시간 차트), 읽는 중·실패, 이름은 텍스트로만 | 컴포넌트 | C-322, SEC-131 |
| T-UI-419 | (C-322) 노드·묶음을 말로(유형·상태·알림·평행·down 멤버·한쪽 관측·오래됨, 한쪽 관측은 모든 멤버가 그럴 때만)와 범례(상태마다 기호·선과 지도 위 개수) | 컴포넌트 | C-322 |
| T-UI-420 | (C-322, SEC-131) 사이트 나무(전산실 상태 기호·글자·랙 수·다운·경고 수·현재 전산실·링크)와 항목 패널(제목·상태·U·면·지표·메모·장비 화면)(`facility/FacilityParts.test.tsx`) | 컴포넌트 | C-322, SEC-131 |
| T-UI-421 | (C-322) 전산실 폼: 서버 전 검사(필수·정수 범위·길이·제어 문자), 서버 필드 거부(이름 중복 `taken`·겹침·격자 밖·랙 밖·폼에 없는 필드도 한 줄), 버전 충돌과 다시 읽기·실패, 묻고 나서 지우기, 장착할 장비 찾기(결과 이름은 텍스트로만) | 컴포넌트 | C-322 |
| T-UI-422 | (C-322) CSV 가져오기: 먼저 확인(dry run) 개수·줄별 결과와 사유, 할 일이 있는 확인 뒤에만 적용, 1MB 넘는 파일 거부, 요청 실패, 모든 거부 사유를 말로(모르는 것도), 409 `version_conflict`·필드 거부의 결과 변환 | 컴포넌트 | C-322 |
| T-UI-423 | (C-322) 토폴로지 응답 변환: 노드(종류·상태·위치·이웃 수집 시각)·링크(끝·상태·한쪽 관측·멤버·down 수)·지도 참조·임계값·링크 상세(`topology/model/wire.test.ts`) | 단위 | C-322 |
| T-UI-424 | (C-322) 전산실 응답 변환: 랙 앞면 방향·상면도(랙·구조물·버전)·지표 → 핵심 수치·랙 항목(대상 entity·label·hidden·deleted)(`facility/model/wire.test.ts`) | 단위 | C-322 |
| T-UI-425 | (C-322, SEC-131·133) 토폴로지 라우트(API 스텁): 조회자 개수·편집 없음, `?node=`·`?link=` 패널과 링크 상세, 배치 저장 PUT(이름·설명·범위·version 유지, 배치 키), `version_conflict` 안내, 없는·형식 오류 지도, 새 지도 POST 본문, 설정의 범위 표시·묻고 지우기(DELETE `?version=`), 이름 중복, 이름은 텍스트로만(`topology/TopologyPage.test.tsx`) | 컴포넌트 | C-322 |
| T-UI-426 | (C-322, SEC-131) 전산실 라우트(API 스텁): 사이트 나무와 가장 나쁜 전산실 미리보기(조회자 편집 없음), 새 사이트 POST 본문(빈 값 없음), 묻고 사이트 지우기(`?version=`), 전산실 이름·개수·상태·`?rack=` 옆 패널, 키보드 랙 이동 PUT(번호 방향·메모 유지, 랙 version), 충돌 안내, 묻고 전산실 지우기 후 개요로, 랙 화면(항목 패널·장착 POST 본문·묻고 항목 빼기), 없는 전산실·형식 오류 랙, 이름은 텍스트로만(`facility/FacilityPages.test.tsx`) | 컴포넌트 | C-322, SEC-131 |
| T-UI-427 | (C-322) 뷰 위젯(API 스텁): 토폴로지(전체·문제만·지도 id로 묻기·지운 지도 "삭제됨"), 상면도(지운 전산실 "삭제됨"), 랙 여러 개(지운 랙만 "삭제됨"), 상태 격자(종류·필터·정렬을 질문에, 종류 이름), 위젯 패널의 지도·전산실("사이트 / 전산실")·랙 고르기(전산실별, 중복 없음, 최대 4, 이름으로 빼기)(`custom-dashboards/widgets/ViewWidgets.test.tsx`) | 컴포넌트 | C-322 |
| T-UI-428 | (C-322) 장비 화면 헤더의 위치 줄(사이트/전산실/랙·U 범위·랙 화면 링크, 없으면 "랙에 없음", 읽기 실패면 표시 없음)과 "지도에서 보기"(`network/DevicePage.test.tsx`), 미등록 이웃 등록 바로가기 `?register=` 주소 미리 채우기·닫으면 주소에서 지움·잘못된 값 무시(`network/admin/AdminNetworkPage.test.tsx`) | 컴포넌트 | C-322 |
| T-UI-429 | (C-322, SEC-133) 등록: 라우트 5개의 경로·소유·viewer 권한·메뉴 밖·지연 로드와 텍스트 묶음, 대시보드·TV의 topology 묶음, 지도·전산실 바꾸기 = operator, 감사 이벤트 3종·대상 종류 6종의 en·ko 말, topology 텍스트 en·ko 키 같음(`topology/registration.test.ts`) | 단위 | C-322 |
| T-E2E-topo-1 | (C-322) 운영자가 폼으로 저장 지도(이름으로 찾은 장비 2대, 미등록 이웃 끔)를 만들고 그 지도로 옮겨 가며, 그림 = 그 지도의 응답, 저장된 범위 = API, 묻고 지우면 404(`ui/e2e/specs/topology.spec.ts`) | E2E | C-322 |
| T-E2E-topo-2 | (SEC-133 UI 몫) 조회자: 전체·저장 지도 어디에도 편집·새 지도·설정 없음, 서버도 쓰기 403 | E2E | SEC-133 |
| T-E2E-topo-3 | (SEC-131 UI 몫) XSS 장비와 그 LLDP 이웃 이름이 지도·옆 패널·찾기에서 텍스트로만(주입 요소·실행 0) | E2E | SEC-131 |
| T-E2E-topo-4 | (C-322) 옆 패널을 연 지도의 axe 치명 위반·대비 0, 밝은·어두운 테마 | E2E | C-322 |
| T-E2E-topology-40~46 | (C-322) `docs/05` §2.13 항목 1~7(`ui/e2e/required/topology.yaml`, 확인 `required/viewsChecks.ts`): 그림 = 받은 응답 = 같은 질문의 API·라우터–방화벽 묶음 멤버 2, 키보드로 장비·링크 패널과 링크 상세 = API, 찾기·문제만이 URL에, 저장 지도 범위만, 운영자 키보드 이동·version 저장·충돌 안내, 장비 헤더 위치·지도에서 보기, 1366×768·ko·어두운 테마·XSS 장비 | E2E | C-322, SEC-131 |
| T-E2E-facility-1 | (SEC-133 UI 몫) 조회자: 개요·전산실·랙에 추가·가져오기·편집·설정 없음, 키보드로 항목이 움직이지 않음, 서버도 쓰기 403(`ui/e2e/specs/facility.spec.ts`) | E2E | SEC-133 |
| T-E2E-facility-2 | (SEC-131 UI 몫) 사이트·전산실·랙·항목의 이름·라벨·메모가 마크업 시드여도 개요·전산실·랙·랙 위젯에서 텍스트로만 | E2E | SEC-131 |
| T-E2E-facility-3 | (C-322) 랙을 옆에 연 전산실과 랙 화면의 axe 치명 위반·대비 0, 밝은·어두운 테마 | E2E | C-322 |
| T-E2E-facility-4 | (C-322) 운영자가 설정에서 랙과 사이트를 묻고 나서만 지우고(묻는 동안 그대로), API에서 사라짐 | E2E | C-322 |
| T-E2E-facility-40~47 | (C-322) `docs/05` §2.14 항목 1~8(`ui/e2e/required/facility.yaml`): 나무 = 사이트 응답·미리보기, 상면도 = 전산실 응답·옆 실장도, 실장도 = 랙 응답·항목 패널·포트, 운영자가 화면으로 사이트·전산실·랙을 만들고 장비를 찾아 장착(상태 = API), CSV 확인(쓰기 0)·적용, 위젯 4종 = API·지운 랙 "삭제됨", TV 모드(셸 없음·시계·갱신)·`/dashboards/tv`, 1366×768·ko·어두운 테마 | E2E | C-322 |

### A.31 DBM v1 빈 곳 (ADR-0011 C-323)

예약 범위: T-SV-420~449, T-SV-169, T-SOAK-002. 서버 코어·API·템플릿 T-SV-420~429, 수집기 T-SV-430~439(438·439 미사용), APM 연결 T-SV-169·T-SV-440(441~444 미사용, 예약 해제), 화면용 조회 API T-SV-445~449, DBM soak T-SOAK-002a~e.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-420 | (C-323) DB 알림 템플릿 6종 + 계획 비용 변화 버전 2(`alert/templates/DefaultTemplatesTest`): 복제 중단(MySQL I/O·SQL 스레드, PG WAL 수신, SQL Server 데이터 이동·복제본 연결)·SQL Server DB 상태·가용성 그룹·활동(Datadog SQL Server 권장 모니터 6종)·역할 변경·새 고영향 권장 사항의 부분마다 수동·서버 범위·no_data 무시·임계값·시간/공간 집계·묶음, 부분 전수. 템플릿 수 35 + NDM(`AlertApiInputTest`) | 단위 | C-323 |
| T-SV-421 | (C-323) 부분이 여럿인 서버 템플릿(`alert/AlertTemplatesIT`, 실제 PG): 부분마다 규칙 1개(쿼리 메트릭으로 구분, 이전에는 첫 부분만 만들어짐), 다시 적용하면 `exists`, 서버 템플릿 상태 created | 통합 | C-323 |
| T-SV-422 | (C-323) 계획 비용 변화 시리즈(`dbm/DbmCoreTest`): 비율 점의 `query_signature`·`database`(그 쿼리 통계의 DB)·`db_entity`, 다음 1시간의 통계 폴링은 0, 그 뒤 없음. T-SV-157d는 옛 카운터와 비율 점을 함께 단언 | 단위 | C-323 |
| T-SV-423 | (C-323) 복제 역할(`dbm/DbmCoreTest`): 첫 역할 기준선(0), 바뀌면 새 역할로 `db_role_changes` 1, 다음 0, standby·secondary = replica, 모르는 역할 무시 | 단위 | C-323 |
| T-SV-424 | (C-323) DB 알림 링크(`alert/template/DeepLinksDatabaseTest`): `db_entity` 묶음 → DB 화면, `query_signature`도 → 쿼리 화면, ±15분·`alert=`, 부호 없는 10진이 아니면 링크 없음 | 단위 | C-323 |
| T-SV-425 | (C-323) 역할 이름 정규화(`integrations/spi/dbm/DbRolesTest`): primary·master·source / standby·replica·secondary·slave·Oracle STANDBY 3종 / writer·reader·mixed / 그 밖 null | 단위 | C-323 |
| T-SV-426 | (C-323) PostgreSQL 순차 스캔 누락 인덱스(`api/databases/SeqScanIndexesTest`): 1만 행 이상·추정 행 10% 이하인 Filter Seq Scan → `missing_index`(source `seq_scan`), 등호 열 먼저, 테이블·열 조합별 쿼리 묶음, 10만 행·순차 비율 0.5 이상 warning, 작은 테이블·비선택적 필터·필터 없는 스캔·인덱스 스캔 없음. Filter 열 추출(형 변환·괄호·별칭·LIKE·IN·IS) | 단위 | C-323 |
| T-SV-427 | (C-323) 권장 사항 모니터(`api/databases/DbmRecommendationMonitorTest`): 종류·심각도별 개수, 사라진 조합 0 한 번, 새 warning·critical 수(첫 실행 기준선, info 제외), 종류마다 매 실행, 권장 사항 정체 | 단위 | C-323 |
| T-SV-428 | (C-323) V041 종단(`dbm/DbmCoreIT`, 실제 서버·CH·PG): 역할 기준선이 `dbm_roles`에서 이어져 재기동(코어 forget) 뒤 장애 조치 = 구성원별 `role_change` 이벤트(클러스터), `db_role_changes` 1, `/dbm/events`·`/dbm/cluster`·`/dbm/summary`의 역할·클러스터 / 계획 기준선 `dbm_plan_baselines` → 재기동 뒤 5배 계획 = `plan_cost_change` 이벤트(서명·두 계획·비용·비율), 태그 비율 점, 이벤트 API / `dbm_table_stats` + Filter Seq Scan 계획 → 권장 사항 `seq_scan`, 모니터 실행 → `db_recommendations`·`db_recommendations_new` | 통합 | C-323 |
| T-SV-429 | (C-323) DB 권장 규칙(`dbm/DbmCoreIT`): 관리자 목록(db_* 템플릿, 계획 비용 변화·새 권장 사항은 recommended=false)·적용(부분마다 규칙, 복제 중단 5개)·재적용 0, 조회자 403 | 통합 | C-323 |
| T-SV-430a | (C-323) SQL Server 가용성·복제 시리즈(`integrations/collectors/sqlserver/SqlServerCollectorUnitTest`): 그룹별 AG 동기화 건강 `sqlserver_ao_ag_sync_health{ag}`(dm_hadr_availability_group_states), 복제본별 주 복제본 표지 `sqlserver_ao_is_primary_replica{ag,replica}`, `sqlserver_database_sync_with_backup`은 게시·병합 게시·배포 DB만, `Failed Auto-Params/sec`(SQL Statistics 카운터), 로컬 복제본의 `db_role`(primary·secondary·resolving·mixed, 로컬 복제본 없으면 사실 없음) | 단위 | C-321, C-323 |
| T-SV-430b | (C-323) 단독 SQL Server(`SqlServerCollectorIT`, SQL Server 2022): `sqlserver_ao_*`·`db_role`·`sync_with_backup` 없음, DB 상태·차단 프로세스 그대로, `sqlserver_failed_auto_param_attempts` 증가 ≥ 0이고 단순 매개변수화가 거절한 문장 7종에 대한 서버 자체 증가 이상 | 통합 | C-321, C-323 |
| T-SV-431a | (C-323) SQL Server 누락 인덱스 행 → DBM 코어 제안(`SqlServerCollectorUnitTest`): `[db].[schema].[table]`에서 DB·스키마·표, 대괄호 목록에서 등호·부등호·포함 열(`]]`는 `]`), seeks·scans·비용·영향, 표나 키 열이 없는 행 제외, 사실 문장 불변 | 단위 | C-306, C-323 |
| T-SV-431b | (C-323) 누락 인덱스 종단(`SqlServerCollectorIT`): `dbo.orders(amount)` 인덱스가 필요한 조회 → 스냅숏 제안(DB shop·dbo·orders·등호 amount·포함 status·seeks·비용·영향 0~100), 모든 제안이 표·키 열을 가짐, 개선 척도(비용 × 영향 × 사용) 큰 순 → 권장 사항 `missing_index`(`detail.source = optimizer`) | 통합 | C-306, C-323 |
| T-SV-432a~d | (C-323) 엔진별 `db_role` 사실: a MySQL(`MysqlCollectorUnitTest`) Aurora `REPLICA_HOST_STATUS` 자기 행(`@@aurora_server_id`)이 `MASTER_SESSION_ID`면 writer, 아니면 reader / b Oracle(`OracleCollectorUnitTest`) `V$DATABASE.DATABASE_ROLE` 소문자·밑줄(PRIMARY·PHYSICAL/SNAPSHOT/LOGICAL STANDBY·FAR SYNC), 모르면 없음 / c MySQL 8.4·5.7(`MysqlCollectorIT`) 복제본 상태 행 없는 서버 primary / d Oracle 23ai(`OracleCollectorIT`) primary | 단위·통합 | C-321, C-323 |
| T-SV-433a~c | (C-323) MySQL JSON 계획 형식 2(8.3+, 9.x 기본): a(`dbm/text/PlanDocumentsTest`, 8.4 실캡처) 연산·조건·쿼리 문장의 리터럴 마스킹, 리터럴·비용·추정 행이 달라도 같은 서명·접근 경로가 바뀌면 다른 서명, 중첩 조인 노드 표(연산·표·인덱스·행·비용), `query_plan` 감싸개 유무 / b(`MysqlCollectorUnitTest`) 추정치: 형식 1 `query_cost`(행 없음), 형식 2 루트의 `estimated_total_cost`·`estimated_rows`(중첩 입력 무시), 못 읽는 문서는 없음 / c(`MysqlCollectorIT`, 8.4) 서버의 형식 2 문서 마스킹·노드, 형식 1 단계 없는 절차 + 전역 `explain_json_format_version = 2`에서 수집기 계획 표본의 비용·행·노드 | 단위·통합 | C-306, C-323 |
| T-SV-434a·b | (C-323) Oracle 인덱스 사용 추적(팩 아님, `ALTER INDEX … MONITORING USAGE` 안 씀): a(`OracleCollectorUnitTest`) `DBA_INDEX_USAGE`·`V$INDEX_USAGE_INFO` 허용 목록·12.2부터 GRANT(SYSDBA·RDS, 11.2·12.1 없음), 사용 행 없는 인덱스는 추적 켜짐 + 가동 7일 이상 + 목록 미절단일 때만 0 아니면 모름 / b(`OracleCollectorIT`, 23ai) 추적 횟수·상태 사실, 사용 행 있는 인덱스의 횟수, 젊은 인스턴스는 모름(거짓 미사용 권장 없음), 11g는 `oracle_index_usage_unavailable`, 계정은 인덱스를 바꾸지 않음 | 단위·통합 | C-298, C-306, C-323 |
| T-SV-435 | (C-323) MySQL 대상 다운·회복(`MysqlCollectorIT`, 8.4·5.7, 공용 단언 `collectors/DbmRestart`): 옛 세션은 끊긴 연결 또는 시간 초과 뒤 무효 세션(실행기가 어느 쪽이든 재연결), 다운 중 접속은 연결 단계 실패(백오프), 비밀번호 없음, 기동 뒤 소비자가 다시 켜지면(설치 SQL 이벤트, 그 전엔 `mysql_consumer_disabled`) 항목 상태가 이전과 같음, 음수 증가·중복 시리즈 없음, uptime 재시작, digest당 1행 | 통합 | C-295, C-306, C-323 |
| T-SV-436 | (C-323) SQL Server 2022 다운·회복(`SqlServerCollectorIT`): T-SV-435와 같은 판정, 기동 뒤 모든 항목 사용 가능, 쿼리 지표는 문장당 1행 | 통합 | C-295, C-306, C-323 |
| T-SV-437 | (C-323) Oracle 23ai 다운·회복(`OracleCollectorIT`): T-SV-435와 같은 판정, 모든 항목 사용 가능, `db_role` 유지 | 통합 | C-295, C-306, C-323 |
| T-SV-169 | (C-306, C-323) APM ↔ DBM 연결률(`dbm/DbmApmLinkIT`, 실제 서버·CH·PG + PostgreSQL 17 대상 + 실제 에이전트를 단 shop-boot3 2개): 두 앱의 요청 묶음과 연결 잡 뒤 `db_target`이 그 DB인 에이전트 문장의 90% 이상이 그 DB의 쿼리 서명에 연결, `[c306-link-rate] rate= linked= total= causes=`(원인은 not_in_db_stats·unparsed·truncated·normalization_mismatch·other 이름과 수만) | 통합 | C-306, C-323 |
| T-SV-169a | (C-323) 연결률 사슬 전제(`DbmApmLinkIT`): API로 등록한 대상(설치 SQL은 superuser)이 앱 시작 전 `pg_query_metrics` ok, 두 앱 접속, 에이전트가 보는 주소를 별칭으로 병합하면 두 서비스가 같은 대상 | 통합 | C-306 |
| T-SV-440 | (C-323, T-SV-166 보강) 두 앱 한 쿼리(`DbmApmLinkIT`): 두 앱이 부르는 문장은 서명 하나, 쿼리 상세 services에 두 앱(각자 sql_id), `/dbm/services`에 둘 다(관계만 아님·queries·calls > 0), 앱마다 `dbm-links`가 같은 서명 | 통합 | C-306 |
| T-SV-445a·b | (C-323) 쿼리 묶음: a(`api/databases/DbmExploreParamsTest`) `group_by` none·없음은 평평한 목록, 서로 다른 키 최대 3개(database·user), 400 `filter_invalid` detail unsupported_value·duplicate_key·too_many_keys / b(`dbm/DbmExploreIT`, 실제 CH·PG) 묶은 평평한 목록은 쿼리·묶음당 1행, `dbm/query-groups`의 합계·서로 다른 쿼리 수·share·top(per_group)·more·기타 묶음(마지막)·정렬·limit·`meta.truncated`, 나쁜 값 400 | 단위·통합 | C-306, C-323 |
| T-SV-446a·b | (C-323) 샘플 탐색(`dbm/samples`): a(`DbmExploreParamsTest`) wait_group·state 닫힌 목록, top·top_by·sort 검증, 시계열 step(최대 120칸, 10초 배수, 10초 이상) / b(`DbmExploreIT`) 두 스냅숏의 total, 경과 p50·p75·p90·p99 정확값, 패싯 7종(client 마스킹), top, 필터, series 합 = total | 단위·통합 | C-306, C-323 |
| T-SV-447 | (C-323) 호출 서비스 가산(`DbmExploreIT`): 연결된 앱의 DB 쪽 calls/s, 앱 요청/초·오류율·평균 지연, 기간 안 최신 배포, 관계만 있는 앱은 APM 값 null | 통합 | C-306, C-323 |
| T-SV-448 | (C-323) 교착 그래프 종단(`DbmExploreIT`): SQL Server `xml_deadlock_report` → 단건 상세의 `graph`(목록은 null), MySQL 텍스트 보고서는 null, 응답에 센티널 원문 0 | 통합 | C-306, C-323 |
| T-SV-449a~d | (C-323) 교착 그래프 해석(`api/databases/DeadlockGraphsTest`): a 2 프로세스 그래프(희생자·생존자·자원의 소유·대기·waiter → 자원 → owner 간선) / b 잘린 보고서·깨진 문서·다른 엔진 문서는 예외 없이 null / c XXE(외부·매개변수 엔터티·엔터티 확장이 있는 DOCTYPE)는 null, 외부 접근 없음 / d 상한 프로세스 32·자원 64·간선 256과 `truncated` | 단위 | C-306, C-323 |
| T-SOAK-002a~e | (C-306, C-323) DBM soak(`soakTest -Psoak.dbm=postgres,mysql`, `test/soak` `DbmSoak`·`DbmVerdicts`): a(매 실행 불변식) 대상마다 API 등록·수집·표본·통계 행 / b 감시 계정 세션 ≤ 계정 상한(PG 5·MySQL 3)이고 마지막 1/3 최대 ≤ 처음 1/3 최대 / c 서버 `io.argos.server.dbm.`·`integrations.` 히스토그램 기울기 ≤ +50 KB/h / d 감시 문장 시간 ≤ 벽시계 1%(한 코어 CPU 몫의 상한 근사). b~d는 전용 장비 24시간 이상만 PASS/FAIL, 그 밖은 값과 함께 INVALID. e(`DbmVerdictsTest`, 단위) 옵션 파싱·유효 실행 PASS·누수 FAIL·짧은 실행 INVALID | soak·단위 | N-18, C-306, C-323 |

### A.32 DBM CloudWatch: Aurora·RDS 호스트 지표·RDS 이벤트 (`docs/21` §5.4, SEC-100)

예약 범위: T-SV-450~469, T-UI-450. 자동 시험은 실제 AWS를 부르지 않는다(testFixtures `io.argos.server.testing.aws.FakeAwsServer`: SigV4 서명을 검증하는 127.0.0.1 가짜, CloudWatch RPC v2 CBOR·RDS/STS Query, 결함 주입).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-450a~d | (`integrations/aws/AwsRulesTest`) a 액세스 키 id는 AKIA만(임시 ASIA 거부)·비밀 40자·오류에 비밀 없음 / b 역할 ARN은 리전 파티션, external id는 역할과만, auth·간격 60~3600 / c 인스턴스 식별자는 RDS 인스턴스 엔드포인트에서, 클러스터·프록시 엔드포인트면 직접 입력 / d DSN-02-22 대상 리전 엔드포인트만(aws·aws-cn·aws-us-gov), isolated 파티션 거부 | 단위 | SEC-100 |
| T-SV-451a·b | (`AwsFailureTest`) AWS 오류 코드 → 이유 코드(스로틀·만료·시계·인증·거부·AssumeRole·없음·기타), 상세 한 줄 200자·키 id 가림, 이유마다 영어 힌트와 상태 | 단위 | SEC-100 |
| T-SV-452 | (`CloudWatchPollerTest`) 지표 계획: RDS PostgreSQL은 저장 공간·복제 지연·PG 지표, Aurora는 로컬 저장 공간·ms 복제 지연, db.t*는 크레딧, 클래스 메모리 | 단위 | C-301 |
| T-SV-453a·b | (`CloudWatchPollerTest`) 창의 분마다 지표당 게이지 1점(배율, 여유 저장 공간·메모리 %·용량 게이지, `db_entity` 라벨)과 사실 / 늦게 온 분은 다음 주기에, 같은 분은 두 번 쓰지 않음, 재기동 뒤 저장된 마지막 점이 채우기 한계 | 단위 | C-301 |
| T-SV-454a·b | (`CloudWatchPollerTest`) RDS 이벤트는 엔터티마다 한 번 저장 + 분류 카운터, 다시 읽어도 중복 없음 / Aurora 클러스터 담당이 클러스터 볼륨 지표·writer 사실, 다른 구성원은 인스턴스 지표만 | 단위 | C-301 |
| T-SV-455 | (`CloudWatchPollerTest`) DescribeDBInstances·DescribeEvents 거부는 경고이고 지표는 계속, 데이터 없음 경고, 인스턴스 없음·GetMetricData 실패는 실패 | 단위 | C-301 |
| T-SV-456a·b | (`CloudWatchRunnerTest`) 정상 주기: 점 쓰기, 항목 `cloudwatch` ok·사실, `argos_integration_status{item=cloudwatch}` 0, 자기 리전 접근 / 실패: 위험·이유·힌트·게이지 2, 간격과 백오프 중 긴 쪽 뒤 재시도, 클라이언트 다시 열기, 회복, 비밀 없으면 `secret_unavailable` | 단위 | C-301, SEC-100 |
| T-SV-457 | (`CloudWatchRunnerTest`) 비용 상한: 대상·서버 하루 지표 상한을 넘으면 다음 UTC 날까지 요청 없이 `aws_cost_limit` 경고 | 단위 | C-301 |
| T-SV-458 | (`CloudWatchRunnerTest`) Aurora 클러스터마다 클러스터 지표 담당 하나, 멈춘 설정은 폴링·건강 없음 | 단위 | C-301 |
| T-SV-459a·b | (`CloudWatchTesterTest`) 접속 시험 4단계 ok(계정·ARN, 인스턴스 사실, CPU 15분, 이벤트) / 자격 증명 실패면 나머지 SKIPPED, 이벤트 거부·데이터 없음 경고, 인스턴스 없음 실패 | 단위 | C-301 |
| T-SV-460a·b | (`testing/aws/FakeAwsCodecTest`) 가짜의 SigV4 서명 키(AWS 문서 예시 벡터)·Authorization 해석 / CBOR RFC 8949 벡터·무한 길이·왕복·태그 1 시각 | 단위 | C-301 |
| T-SV-461 | (`integrations/embedded/aws/SdkAwsGatewayIT`, 실제 SDK 대 가짜) 호출자 신원·DescribeDBInstances·DescribeDBClusters(Query XML)·GetMetricData(RPC v2 CBOR, 페이지)·DescribeEvents, 요청마다 대상 리전·서비스의 SigV4, 비밀은 전송 안 함 | 통합 | C-301, SEC-100 |
| T-SV-461r | (`RealAwsAccountIT`, 사람 확인) `ARGOS_TEST_AWS_REGION`·`_DB_INSTANCE`·`_ACCESS_KEY_ID`·`_SECRET_ACCESS_KEY`(또는 `_AUTH=instance_role`, 선택 `_ROLE_ARN`·`_EXTERNAL_ID`·`_PROXY`)가 있을 때만 실제 계정에 접속 시험 4단계 ok·warning, 없으면 사유와 skip | 통합(사람) | C-301 |
| T-SV-462 | (`SdkAwsGatewayIT`) 스로틀은 SDK 재시도(시도 3회) 뒤 `aws_throttled`, 거부·무효 키·틀린 비밀·5xx·닫힌 포트가 각 이유로(작업·AWS 코드만) | 통합 | C-301 |
| T-SV-463 | (`SdkAwsGatewayIT`) external id가 있는 AssumeRole: 세션 자격 증명(세션 토큰 전송)으로 CloudWatch·RDS 서명, 틀린 external id `aws_assume_role_failed`, 만료 세션 `aws_credentials_expired` 뒤 새 클라이언트 | 통합 | C-301, SEC-100 |
| T-SV-464 | (`CloudWatchCollectionIT`, 실제 서버·PG·CH + 가짜, `argos.testing.aws-endpoint`) CloudWatch 대상 생성 201(`secret_set`·가린 키 id, `secret_enc` `v1:` 봉투), 1분 안에 `aws_rds_*`가 DB 엔터티의 범용 메트릭(중복 0), 항목 `cloudwatch` ok·사실, DB 접속은 실패해도 CloudWatch는 계속 | 통합 | C-301, SEC-100 |
| T-SV-465 | (`CloudWatchCollectionIT`) RDS 이벤트 → `/dbm/events?type=aws_event`(category·message) 한 번 | 통합 | C-301 |
| T-SV-466a~c | (`CloudWatchCollectionIT`) a 검증 400(자체 운영·리전 없음·비밀 없음·키 id 형식·인스턴스 못 정함) / b `POST /targets/test-cloudwatch` ok 4단계·계정, 틀린 비밀 `aws_auth_failed`·힌트, 감사 / c 같은 키 id면 저장 비밀 유지·새 키 id는 `required_for_key_change`, GetMetricData 거부 → 위험 `aws_access_denied`·힌트에 권한 이름, 제거 → 행·항목 없음. 끝에 로그·감사·가짜 요청에 비밀 0 | 통합 | C-301, SEC-100 |
| T-SV-467a~c | (`api/databases/ManagedRecommendationsTest`) `disk_queue_depth` 1시간 평균 ≥ 5 warning·≥ 20 critical(10분 이상) / `low_storage` 여유 < 20% warning·< 10% critical, 자동 조정 여유면 한 단계 낮춤 / CloudWatch 수치 없는 DB는 없음 | 단위 | C-306 |
| T-SV-468a·b | (`alert/templates/AwsTemplatesTest`) `db_aws_resources` CPU 80/90%·여유 메모리 10/5%·여유 저장 공간 20/10%(15분, `db_instance`·`db_entity`) / `db_aws_events` failover·failure·low_storage 10분 > 0 위험. 템플릿 수 37 + NDM(`AlertApiInputTest`), 키 목록(`DefaultTemplatesTest`) | 단위 | C-306 |
| T-SV-469a·b | (archTest `integrations/aws/AwsSdkRulesTest`) SDK는 `integrations.embedded.aws`에만, 클라이언트 메서드는 읽기 호출(GetMetricData·Describe 3종·GetCallerIdentity)만 / 위반 픽스처(어댑터 밖 SDK, `RdsClient.rebootDBInstance`)가 잡힘 | 아키텍처 | SEC-100, DSN-02-22 |
| T-UI-450a~d | (`ui/src/features/admin/integrations/AdminIntegrationsPage.test.tsx`) a 새 RDS 대상 폼의 CloudWatch 묶음(방식 선택·비밀 type=password·IAM 정책·접속 시험 단계·사실·이유) / b 수정: 저장 비밀 유지(키 id 안 보냄), 새 키 id면 비밀 없이 저장 막음, 끄면 `remove` / c 요청 본문(빈 값 안 보냄, 자체 운영엔 없음) / d 관리형 DB 권장 사항 근거 키의 표시 종류(`features/databases/dbm/adapters.test.ts`) | 컴포넌트·단위 | C-301, SEC-100 |
| T-SEC-100e~h | (`security/integrations/CloudWatchCredentialSecurityTest`, 실제 로그인 세션) e 조회자·운영자 403·익명 401(test-cloudwatch, AWS 요청 0) / f 비밀 키 쓰기 전용: 응답(키 id는 가린 형태만)·`integration_cloudwatch` 열·감사·서버 로그·AWS 요청에 시드 0, 열은 `v1:` 봉투 / g 다른 대상 행으로 복사한 봉투는 열리지 않음 → 409 `secret_unavailable`, 서명 0 / h 저장 비밀은 자기 키 id로만: 다른 키 id + 비밀 없음 → 400 `required_for_key_change`, AWS 요청 0 | 보안 | SEC-100 |

### A.33 DBM 화면 빈 곳과 E2E 실행 전환 (ADR-0011 C-323, `docs/21` §8·§9)

예약 범위: T-UI-430~449(쓴 것 430~445), T-E2E-dbm-7~29(쓴 것 7~14), 필수 요소 T-E2E-dbm-30~53. Vitest의 HTTP 경계는 `test/apiStub.ts`, 응답은 생성 타입(`DbmWire`)으로 맞춘 `features/databases/testing/dbmC323Fixtures.ts`(클러스터·역할 변경·이벤트·쿼리 묶음·샘플 탐색·호출 서비스·교착 그래프). E2E는 스택 시드 (f)의 PostgreSQL 대상(A.26)에서 화면 = 페이지가 받은 응답 = 같은 질문의 API(`ui/e2e/required/dbmChecks.ts`). 시드가 못 만드는 것(SQL Server 교착 그래프, 클러스터 장애 조치·역할 변경, 발화한 DB 알림)은 사유와 함께 컴포넌트 시험으로 증명한다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-430 | (`features/databases/dbm/c323.test.ts`) 목록 클러스터 묶음 `nestClusters`: 닫힘은 클러스터 한 행(구성원 숨김), 열면 구성원이 바로 아래(깊이 1·부모 id), 정렬은 최상위끼리·구성원끼리, 값 없는 행은 끝 | 단위 | C-323 |
| T-UI-431 | (`c323.test.ts`) 역할 개수(writer·reader 등, 모름 제외)·쓰기 역할 판정·구성원 순서(쓰기 먼저)·최근 역할 변경(24시간, 자기 또는 클러스터) | 단위 | C-323 |
| T-UI-432 | (`c323.test.ts`) 교착 그래프 배치 `layoutDeadlock`: 프로세스·자원 노드 위치, 간선 순서(대기 프로세스 → 자원, 자원 → 소유 프로세스, 잠금 모드), 중복 간선 제거, 모르는 노드 간선 버림, 순환 프로세스 | 단위 | C-323, SEC-60 |
| T-UI-433 | (`c323.test.ts`) 권장 사항 근거: 순차 스캔 키(살아 있는 행·추정 행·순차 스캔 수·읽은 행·인덱스 스캔·순차 비율은 백분율·쿼리 서명 목록), 출처(`optimizer`·`seq_scan`·`cloudwatch`), 있는 종류만(`presentKinds`, 모르는 새 종류 포함) | 단위 | C-323 |
| T-UI-434 | (`c323.test.ts`) 묶음 키 URL 값 해석(최대 3개·중복·모르는 키), 이벤트 종류 필터(최신 먼저), 샘플 필터 유무 | 단위 | C-323 |
| T-UI-435 | (`dbm/DatabaseC323.test.tsx`, 앱 전체 + API 스텁) DB 목록: 클러스터 한 행 + 역할 개수(`1 writer · 1 reader`), 펼치면 구성원 행(깊이 1·부모)과 각자 역할 배지, 다시 접힘 | 컴포넌트 | C-323 |
| T-UI-436 | (`DatabaseC323.test.tsx`) DB 머리: 역할·클러스터 링크·구성원(쓰기 먼저, 현재 인스턴스 표시)·최근 역할 변경 → 이벤트 탭 `etype=role_change`. 클러스터 없는 인스턴스는 역할만. XSS 클러스터 이름은 텍스트 | 컴포넌트 | C-323, SEC-60 |
| T-UI-437 | (`DatabaseC323.test.tsx`) 이벤트 탭: 계획 비용 변화(이전 → 새 비용·×비율, 새 계획의 쿼리 링크 `plan=`)·역할 변경(다른 구성원 링크)·클라우드 이벤트(범주·메시지 텍스트), 종류 필터는 URL에 두고 다시 묻지 않음 | 컴포넌트 | C-323, SEC-60 |
| T-UI-438 | (`DatabaseC323.test.tsx`) 상위 쿼리 묶음: `group=database,user` → `query-groups`(group_by·sort), 묶음 합계·쿼리 수·기타 묶음(펼침 없음), 펼친 상위 문장 링크, "모든 쿼리" → 목록이 database·user로 걸러지고 칩·지우기 | 컴포넌트 | C-323, SEC-60 |
| T-UI-439 | (`DatabaseC323.test.tsx`) SQL Server 저장 프로시저 보기는 묶음과 함께 남고, 프로시저 보기에서는 태그 묶음이 비켜남 | 컴포넌트 | C-323 |
| T-UI-440 | (`DatabaseC323.test.tsx`) 호출 서비스: 요청/초·오류율(5% 이상 경고)·지연·초당 호출·최근 배포(버전, 서비스 화면 링크 `/apps/{id}/stats/services`), 모르는 APM 값은 0이 아니라 줄표, 배포 없음 문구 | 컴포넌트 | C-323, SEC-60 |
| T-UI-441 | (`DatabaseC323.test.tsx`) 샘플 탐색: 패싯 7종·개수, 패싯 클릭 → URL `wait=` + 요청 `wait_group`, 목록(최신 먼저, 샘플 페이지 링크 `ts=`), 시간별 막대·범례, 백분위(p90), 상위 값(`top`·`top_by`, 값 클릭 → 필터) | 컴포넌트 | C-323, SEC-60 |
| T-UI-442 | (`DatabaseC323.test.tsx`) SQL Server 교착 그래프: 프로세스(희생자 표시)·자원 노드, 대기·소유 간선, 수집 문자열은 SVG `<text>`의 텍스트 노드(foreignObject 0), 프로세스·자원 표(순환 표시·쿼리 링크) | 컴포넌트 | C-323, SEC-60 |
| T-UI-443 | (`DatabaseC323.test.tsx`) 권장 사항 탭은 0건이어도 있고 "없음 + 마지막 계산 시각", 순차 스캔 누락 인덱스의 출처·근거(백분율)·쿼리 링크, 새 종류(`disk_queue_depth`, CloudWatch 출처)와 종류 필터 | 컴포넌트 | C-323 |
| T-UI-444 | (`DatabaseC323.test.tsx`) DB 알림 링크(`alert=`)로 연 쿼리 화면: 알림에서 왔다는 줄과 `/alerts?alert=` 링크 | 컴포넌트 | C-323 |
| T-UI-445 | (`api/dbmC323.test.ts`) 조회 래퍼: `group_by`(서로 다른 키 최대 3개), `query-groups` 매개변수·top, 샘플 탐색(24시간 상한·필터·top·ms 시각, 패싯 없는 응답은 `invalid_response`), 클러스터·이벤트(90일 상한·ms 시각), 호출 서비스 최근 배포 시각 | 단위 | C-323 |
| T-UI-446 | (`DatabaseC323.test.tsx`) 클러스터 없는 단일 인스턴스: 표를 먼저 그린 뒤 요약이 역할(`primary`)을 알려도 역할 열이 나타난다(나중에 생긴 열은 사용자가 숨기지 않았으면 보임) | 컴포넌트 | C-323 |
| T-UI-447 | (`DatabaseC323.test.tsx`) 지표 탭: 엔진 지표 묶음이 6개를 넘으면 버튼 줄이 아니라 검색되는 목록 하나(1366 폭에서 가로 스크롤 없음) | 컴포넌트 | C-323 |
| T-E2E-dbm-7 | (실서버, `specs/dbm.spec.ts`) 차단 요약의 근원 차단자 = 페이지가 받은 `/dbm/blocking`, 시드의 잠금 보유 세션이 같은 질문의 API에도 근원 차단자 | E2E | C-306, C-323 |
| T-E2E-dbm-8 | 계획 탭이 목록의 문장으로 열리고 그 상세 응답의 계획 목록·첫 계획 트리 | E2E | C-306, C-323 |
| T-E2E-dbm-9 | 호출 서비스 탭 = `/dbm/services` 응답(시드 대상은 APM 앱이 없어 빈 응답 → 없음 문구, APM 열은 T-UI-440) | E2E | C-306, C-323 |
| T-E2E-dbm-10 | 설정 탭: 기본값과 다른 설정 행 수 = 응답, 시드의 `deadlock_timeout=200ms`가 다름 표시와 값, 같은 질문의 API 값 | E2E | C-306, C-323 |
| T-E2E-dbm-11 | 권장 사항 탭: 0건이어도 탭·계산 시각, 항목 수·종류 = 응답, 같은 질문의 종류 집합 | E2E | C-306, C-323 |
| T-E2E-dbm-12 | 샘플 탐색: 대기 묶음 패싯 = 응답, 대기 세션의 `lock` 클릭 → URL `wait=lock`·응답 샘플이 모두 lock, 시간별·백분위 보기, 첫 샘플 → 같은 세션의 샘플 페이지 | E2E | C-306, C-323, SEC-60 |
| T-E2E-dbm-13 | APM SQL 통계의 쿼리 화면 링크 = `/apps/{id}/sql/dbm-links` 응답(시드 앱 문장은 DBM이 모르므로 0개, 있으면 그 서명만) | E2E | C-306, C-323 |
| T-E2E-dbm-14 | 서버 DeepLinks 형식의 DB 알림 링크(`from`·`to`·`alert=`)로 연 쿼리 화면에 알림 줄·`/alerts?alert=` 링크. 스택은 DB 알림 규칙을 만들지 않으므로 발화는 서버 T-SV-424·T-SV-421과 T-UI-444 | E2E | C-306, C-323 |
| T-E2E-dbm-30~53 | `required/dbm.yaml` 24항목(A.26 행 갱신): 목록 행·필터·역할 열, 탭·머리 역할·클러스터, 개요, 쿼리·묶음, 잠금 사슬, 차단·계획·설정, 수집 상태, 샘플 탐색, 호출 서비스, 권장 사항, 이벤트, 쿼리 화면, APM 링크, 알림 링크, 샘플 페이지, "지금" 갱신, 설치 SQL(관리자), 1366×768(목록 + 모든 탭). 8.2-8(장애 조치)·8.2-12(교착 그래프)는 소유 C-323 → `test.fixme`(T-UI-436·437·442) | E2E | C-306, C-323, SEC-60, F-U16 |

### A.34 DESIGN-KR 시각 언어 v2 (ADR-0011 C-324, `docs/15` §13.2)

예약 범위: T-UI-460~489(쓴 것 460~489, 2차는 471~489). 시각 회귀 기준 이미지는 이 절에 없다(PM이 `e2e:docker --update-snapshots`로 따로 만든다).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-460 | (`ui/src/styles/visualLanguage.test.ts`) 두 테마에서 바탕(`--color-canvas`)과 카드(`--color-bg`)가 구별(> 1.05:1)·경계 헤어라인 > 1.1:1, 이웃한 계열 1~7의 색상각 ≥ 30°, 주색 = 계열 1 색상, 어두운 테마의 바탕·카드·떠 있는 층·경계가 남색(색상각 200~235°, 파랑 > 빨강), 밝은 테마 크롬 잉크도 같은 남색. 글자 4.5:1·비텍스트 3:1·층 순서는 `styles/tokens.test.ts`가 두 테마 모두 | 단위 | F-U16 |
| T-UI-461 | (`styles/tokens.test.ts`) 글꼴 스택: CSS `--font-sans` = `fontFamilies.sans`(Ant Design), 맨 앞 `Pretendard Variable`, 끝 `sans-serif`, 한글 글꼴(Apple SD Gothic Neo·Noto Sans KR·Malgun Gothic)은 `Segoe UI` 뒤·`system-ui` 앞, 한국어 자간 토큰(-0.01em·-0.02em)과 `:lang(ko) body`의 자간, `@font-face`·`url(`·원격 주소 0(C-169). 화면 제목 20px·KPI 26px | 단위 | F-U16, O-P03 |
| T-UI-462 | (`visualLanguage.test.ts`) 패널 머리 띠: `.card__header`·`.dashboard-panel__head`·`.dashboard-charts__title`가 `min-height: var(--panel-head-h)`(44px)·아래 1px `--color-border`·좌우 `--panel-pad-x`, 촘촘한 카드·위젯 머리 40px, 제목은 모두 `--fs-title` | 단위 | F-U16 |
| T-UI-463 | (`components/surfaces.test.tsx`) `PageHeader inlineDescription`: 제목 줄 한 줄 설명(`page-header--inline-description`), 글자 설명은 전체가 DOM과 `title`에, 노드 설명은 자기 툴팁, 기본 머리는 그대로 | 컴포넌트 | F-U16 |
| T-UI-464 | (`charts/chartModel.test.ts`) `verticalFill`: 그림 상자 위→아래 그라데이션(위 알파 → 아래 알파), 그라데이션 없는 컨텍스트는 평균 알파 한 색 | 단위 | F-U16 |
| T-UI-465 | (`chartModel.test.ts`) `lineFillApplies`: 실선 1~2개만 채움, 점선(한도·기준선)은 세지 않음, 막대·영역은 자기 채움, 실선 3개 이상·없음은 채우지 않음 | 단위 | F-U16 |
| T-UI-466 | (`features/dashboard/tiles/DashboardTiles.test.tsx`) KPI 추이 `trendPaths().area`: 값이 이어진 구간마다 아래 끝까지 닫힌 모양(빈 분은 빈칸, D-09), 기준선은 채우지 않음, 점 하나는 채움 없음, 모든 칸에 채움이 선보다 먼저 그려짐 | 컴포넌트 | F-U01 |
| T-UI-467 | (`state/theme.test.ts`) 벽 화면(키오스크·TV): 선택이 "시스템"이면 어둡게, 고른 밝게·어둡게는 그대로, 저장 값 불변, 끝나면 원래대로(두 번 끝내도 다른 화면에 영향 없음) | 단위 | F-U16, F-U21 |
| T-UI-468 | (`visualLanguage.test.ts`) 리포트 인쇄 블록의 색 = 밝은 토큰(`colorTokens`), 바탕만 종이 흰색, 카드 경계 = `--color-border` | 단위 | F-U16 |
| T-UI-469 | (`visualLanguage.test.ts`) 사용자 대시보드 위젯 본문 높이 = 행 높이 − (머리 40 + 간격 8 + 아래 여백 12 + 경계 2) | 단위 | F-U16 |
| T-UI-470 | (`visualLanguage.test.ts`) TV·TV 레이아웃 바탕 `--color-canvas`, 대시보드 SLO 줄은 36px 띠 패널(경계·흰 바탕) | 단위 | F-U16 |
| T-UI-471 | (`ui/src/styles/visualLanguageScreens.test.ts`, 2차) 대시보드 머리 두 줄: `.dashboard-header.page-header`의 줄 간격 0, `::after`가 `flex: 0 0 100%`·`order: 1`(줄 나눔), 설명 `order: 2`, 컨트롤 `order: 3` | 단위 | F-U16 |
| T-UI-472 | (`features/dashboard/DashboardPage.test.tsx`) 차트 묶음의 첫 행이 구역 막대(`.dashboard-charts__head`): 이벤트 범례가 그 안에, 묶음 이름 글자("Time series")는 `aria-hidden`(묶음의 접근 이름과 중복 방지) | 컴포넌트 | F-U01 |
| T-UI-473 | (`visualLanguageScreens.test.ts`) 좌측 메뉴 현재 항목: 바탕 `--color-ink-active`, inset 그림자 없음, `::before` 3px·반경 `0 2px 2px 0`·`--color-ink-accent`, 링크 `position: relative`, `forced-colors`에서 `Highlight` | 단위 | F-U16 |
| T-UI-474 | (`visualLanguageScreens.test.ts`) XLog 선택 요약·목록 머리: 40px 띠, 아래 헤어라인, 음수 바깥 여백 = `.xlog-page__panel` 안쪽 여백, 좌우 안쪽 여백 같음, 제목 15px 700 | 단위 | F-U16 |
| T-UI-475 | (`visualLanguageScreens.test.ts`) 트랜잭션 비교 카드·단계 옆 패널 머리 띠(같은 규칙), 옆 패널 띠는 `sticky`·`top: 0`·흰 바탕 | 단위 | F-U16 |
| T-UI-476 | (`visualLanguageScreens.test.ts`) 트레이스 노드 패널 머리 띠 | 단위 | F-U16 |
| T-UI-477 | (`visualLanguageScreens.test.ts`) 인스턴스 메트릭 패널 제목·GC 이벤트 머리·환경 구역 제목 띠 | 단위 | F-U16 |
| T-UI-478 | (`visualLanguageScreens.test.ts`) 인스턴스 명령 패널: 카드 반경·그림자, 제목 15px, 제목·머리 띠 | 단위 | F-U16 |
| T-UI-479 | (`visualLanguageScreens.test.ts`) 서비스 허브 카드의 첫 머리·첫 제목 띠 | 단위 | F-U16 |
| T-UI-480 | (`visualLanguageScreens.test.ts`) 알림 규칙 편집기 구역·미리보기: 흰 바탕·카드 반경·그림자(회색 상자 아님), 첫 제목 띠 | 단위 | F-U16 |
| T-UI-481 | (`visualLanguageScreens.test.ts`) 관리 패널의 첫 자식 제목 띠, 표 카드 자체 도구줄 높이 `--panel-head-h`(필터 줄 안에 넣은 표 도구는 32px 그대로) | 단위 | F-U16 |
| T-UI-482 | (`visualLanguageScreens.test.ts`) 서비스 맵 옆 패널 머리 띠, `sticky`·흰 바탕 | 단위 | F-U16 |
| T-UI-483 | (`visualLanguageScreens.test.ts`) 핵심 수치 라벨 13px 600: 액티브·통계 머리·통계 상세·비교·리포트·네트워크 요약·SLO 타일·인시던트 통계·데이터베이스 핵심 수치·인스턴스 요약 타일 | 단위 | F-U16 |
| T-UI-484 | (`visualLanguageScreens.test.ts`) 네트워크 요약 타일·SLO 타일·데이터베이스 핵심 수치가 카드(반경·그림자), 값 700(네트워크 26px, SLO·데이터베이스 20px), 눌린 타일은 파랑 밑줄 + 카드 그림자, 인시던트 통계·인스턴스 요약 타일 값 20px 700 | 단위 | F-U16 |
| T-UI-485 | (`visualLanguageScreens.test.ts`) 로그 화면: 필터·레벨 줄·막대·줄 목록이 카드(흰 바탕·경계·반경·그림자), 레벨 줄 40px, 화면 밖 로그 탭의 목록은 윗선만(그대로) | 단위 | F-U16 |
| T-UI-486 | (`visualLanguageScreens.test.ts`) 메트릭 탐색기 쿼리 편집기·차트 카드: 카드 그림자, 안쪽 여백 12px 16px | 단위 | F-U16 |
| T-UI-487 | (`visualLanguageScreens.test.ts`) 머리와 패널 사이 한 줄 막대는 띠 패널: 알림 이력·규칙 목록 필터(44px)·비교 기간(36px)·인스턴스 메트릭 탭 옵션(40px)·데이터베이스 머리 사실 줄(40px)·데이터베이스 탭의 필터 줄(44px)이 흰 바탕·경계·카드 반경·그림자·좌우 16px | 단위 | F-U16 |
| T-UI-488 | (`visualLanguageScreens.test.ts`) 화면 바탕에 바로 놓인 빈·오류·로딩 상태(화면 뿌리의 자식)는 카드(흰 바탕·경계·카드 반경·그림자, 로딩은 좌우 16px), 기본 상태 규칙은 테두리 없음(카드 안 상태는 그대로), 빈 대시보드는 카드, 스레드 덤프 탭의 목록·본문 카드와 목록 제목·뷰어 요약 줄·비교 제목 띠, 비정상 종료 탭 구역 카드와 띠, 데이터베이스 권고·인스턴스별 수집 상태(사실 줄이 띠)·샘플 패싯 카드 | 단위 | F-U16 |
| T-UI-489 | (`visualLanguageScreens.test.ts`) 로그인·설정 마법사 카드의 브랜드 머리는 카드 가장자리까지 닿는 띠(음수 여백 = 카드 안쪽 여백 32px, 아래 헤어라인, 바닥글 윗선과 짝), 선택이 없을 때 XLog 요약 제목이 40px 띠 | 단위 | F-U16 |

### A.35 네트워크 영역 (ADR-0011 C-325·C-327, SEC-135, `docs/26` 1장·3장)

예약 범위: T-SV-500~514, T-UI-520~534, T-SEC-135a~c(영향 범위·미배치·찾기 T-SEC-135i·u·s는 토폴로지·전산실 갈래), T-E2E-netarea-1~6, T-E2E-network-area-1~8. 서버 통합은 실제 PG·CH와 루프백 가짜 SNMP 에이전트(`NetworkAreaIT`), 상태 이벤트·트랩·롤업은 수집기가 쓰는 형태로 CH에 직접 쓴다. E2E는 시드 SNMP 장비 3대(라우터·방화벽·XSS 문자열 장비)에서 화면 = 페이지가 받은 응답 = 같은 질문의 API를 비교한다(`ui/e2e/specs/network-area.spec.ts`, 필수 요소 `ui/e2e/required/network-area.yaml`, 확인 `required/networkAreaChecks.ts`).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-500 | (`NetworkFleetRulesTest`) 인터페이스 문제 순위: down(0) → 사용률 ≥ 90 % → 오류 ≥ 5 % → 사용률 ≥ 80 % → 오류 ≥ 0.1 % → 나머지 | 단위 | C-327 |
| T-SV-501 | (`NetworkFleetRulesTest`) 인터페이스 빠른 필터 down·critical·util(≥ 80 %)·errors(오류·폐기 ≥ 0.1 %)·speed(기대 속도 미만)·flapping(24시간 변경 ≥ 4)의 판정, 여러 개는 모두 만족 | 단위 | C-327 |
| T-SV-502 | (`NetworkFleetRulesTest`) 상태 이벤트 심각도: device_down·중요 인터페이스 down = critical, SNMP 무응답·재부팅·속도 변경·엔진 id 변경·사라짐·그 밖 down = warning, 나머지 info | 단위 | C-327 |
| T-SV-503 | (`NetworkFleetRulesTest`) 이벤트 막대 단계: 1·5·15·30분, 1·3·6·12시간, 1일 중 칸 ≤ 360인 가장 작은 것, 최대 하루 | 단위 | C-327 |
| T-SV-504 | (`NetworkFleetRulesTest`) 용량 예측: 데이터 14일 미만 insufficient_data, 빈 날 건너뜀, 기울기 ≤ 0 not_rising, 80 %·90 % 도달일(첫날 + ⌈x⌉), 이미 넘었으면 오늘, 365일 넘으면 beyond_horizon | 단위 | C-327 |
| T-SV-505 | (`NetworkAreaIT`) 개요: 타일 = 요약과 같은 질문(장비·down·무응답·중요 링크·수집 오류), 응답 없는 장비가 문제 장비·문제 지도에, `listed` 팀 없는 viewer는 0, 모르는 팀 필터는 비어 있음 | 통합 | C-327, SEC-135 |
| T-SV-506 | (`NetworkAreaIT`) 모든 장비 인터페이스: 행 = 장비별 감시 인터페이스, 문제 먼저, `device`·`filter`·`q`가 좁힘, 잘못된 filter·sort 400, 숨긴 장비 404 | 통합 | C-327, SEC-135 |
| T-SV-506a | (`NetworkAreaIT`) 장비 목록 행마다 `open_alerts`·`location`, `sort=alerts`·`location` 허용 | 통합 | C-327 |
| T-SV-507 | (`NetworkAreaIT`) 합친 이벤트: 상태 이벤트·트랩이 최신 먼저, 페이지 사이 반복 없음, severity·kind·device 필터, 미매칭 트랩은 관리자만, 30일 넘는 범위·limit 1,001·잘못된 커서 400 | 통합 | C-327, SEC-135 |
| T-SV-508 | (`NetworkAreaIT`) 이벤트 개수: 칸 합 = 출처별 합계 = 목록 줄 수, 장비별 합(미매칭 = 장비 없는 행) = 줄 수 | 통합 | C-327 |
| T-SV-509 | (`NetworkAreaIT`) 순위: 응답 시간 순위에 응답하는 스위치(값 ≤ 원본 최댓값), 트래픽 순위, 모르는 메트릭·limit 51·31일 넘는 범위 400, 장비 못 보는 사용자는 빈 순위 | 통합 | C-327, SEC-135 |
| T-SV-510 | (`NetworkAreaIT`) 용량 예측: 시간 롤업에 하루 1포인트씩 오르는 20일(큰 방향) → 80 %·90 % 도달일, 기울기 1, 마지막 p95, 일별 30칸 | 통합 | C-327 |
| T-SV-511 | (`NetworkAreaIT`) 장비 맥락: 최근 변경 = 7일 상태 이벤트, LLDP 이웃 1(관리 밖), 위치·열린 알림 없음, 숨긴·없는 장비 404 | 통합 | C-327, SEC-135 |
| T-SV-512 | (`UserPreferencesTest`) 저장한 장비 목록 보기: 다듬기·앞 `?` 제거·목록 전체 교체, too_many·not_an_array·not_an_object·unknown_field·이름 invalid(빈·41자·제어 문자)·duplicate·질의 invalid(301자·숫자), 10개가 4KiB 안, 저장된 잘못된 목록은 빈 목록으로 읽음 | 단위 | C-327 |
| T-SV-513 | (`NetworkAreaIT`) 저장한 보기가 선호 설정에 저장·그대로 읽힘(앞 `?` 제거), 11개 400이고 저장된 목록 불변 | 통합 | C-327 |
| T-SV-514 | (`NetworkAreaIT`) 모든 앱 일간 리포트의 `network`: 장비 수, 기간 안 장비 down 수와 가장 많이 down된 장비, 가장 바쁜 링크(원본 최댓값, 장비 이름), 가용률 0~1 | 통합 | C-327 |
| T-SV-514a | (`ReportMessagesTest`) 메일 본문(텍스트·HTML)의 네트워크 절: 장비·중요 링크 수치, 가용률 낮은 장비·가장 바쁜 링크·가장 많이 down된 장비, 이름은 HTML에서 이스케이프, 절 없는 리포트는 없음 | 단위 | C-327, SEC-60 |
| T-SEC-135a | (`NetworkFleetVisibilitySecurityTest`) 개요 타일·문제 목록·지도, 모든 장비 인터페이스, 장비 맥락: 관리자·`all` viewer는 전부, 팀 장비만 보는 operator는 자기 팀 장비만, 팀 밖 viewer는 0이고 숨긴 장비는 이름·개수에 없고 `device`·맥락은 404 | 보안 | SEC-135 |
| T-SEC-135b | (`NetworkFleetVisibilitySecurityTest`) 합친 이벤트와 개수: 숨긴 장비의 상태 이벤트·트랩이 줄·막대·장비별 개수에 없음, 미매칭 트랩은 관리자만, 개수 = 줄 수 | 보안 | SEC-135 |
| T-SEC-135c | (`NetworkFleetVisibilitySecurityTest`) 순위 11종·용량 예측: 숨긴 장비·그 인터페이스가 행에 없음 | 보안 | SEC-135 |
| T-UI-520 | (`routes/shell.test.tsx`) 다른 영역 머리를 누르면 그 영역이 열리고 그 영역 화면에서도 열린 채, 현재 영역만 열림·다른 하나는 잠시 열림·저장 없음 | 컴포넌트 | C-325 |
| T-UI-521 | (`shell.test.tsx`) `areaOpen`·`toggleArea`·`foldsOn`: 현재 영역 열림, 다른 하나 잠시, 영역이 바뀌면 닫힘 | 단위 | C-325 |
| T-UI-522 | (`routes/areas.test.tsx`) 1366×768: 현재 영역만 열고 나머지 접은 메뉴가 역할마다 스크롤 없이 들어감(APM 두 줄 안내 포함) | 단위·컴포넌트 | C-325 |
| T-UI-523 | (`features/network/NetworkArea.test.tsx`) 네트워크 개요: 타일 = API 수, 필터된 목록 링크, 문제 장비(위치)·중요 링크 down, 문제 없으면 "정상" + 마지막 확인, 트랩 꺼짐은 대시 + 안내, 수집 문자열은 텍스트 | 컴포넌트 | C-327, SEC-131 |
| T-UI-524 | (`NetworkArea.test.tsx`) 장비 목록 묶기(사이트별 표·상태별 개수 글자, 사이트 없음은 끝), 저장한 보기 저장(목록 전체 PUT, 소리 설정 안 보냄) | 컴포넌트 | C-327 |
| T-UI-525 | (`NetworkArea.test.tsx`) 모든 장비 인터페이스: 장비 열·속도 저하·중요 표시, 빠른 필터가 요청과 URL에 | 컴포넌트 | C-327, SEC-131 |
| T-UI-526 | (`NetworkArea.test.tsx`) 이벤트: 목록과 개수가 같은 필터(kind·severity 이상), 막대 범례 = 개수, 트랩을 열면 옆 패널(URL), 닫으면 빠짐 | 컴포넌트 | C-327, SEC-131 |
| T-UI-527 | (`NetworkArea.test.tsx`) 성능: 메트릭마다 순위 요청 11개, 값 = 응답, 용량 탭 예측 날짜 | 컴포넌트 | C-327 |
| T-UI-528 | (`NetworkArea.test.tsx`) 장비 맥락 띠: 열린 알림·최근 변경·위치(전산실 링크)·이웃 상태별 수와 연결 탭 링크 | 컴포넌트 | C-327, SEC-131 |
| T-UI-529 | (`NetworkArea.test.tsx`) 연결 탭: 옛 `tab=neighbors`가 연결 탭으로, 영향 범위(장비·관리 밖·숨김 수), 수동 링크, 이웃 표 | 컴포넌트 | C-327 |
| T-UI-530 | (`NetworkArea.test.tsx`) 장비 이벤트 탭: 전체 = 그 장비의 합친 이벤트, `evsource=state`는 상태 이벤트 표 | 컴포넌트 | C-327 |
| T-UI-531 | (`NetworkArea.test.tsx`) 포트 탭: 장비의 모든 인터페이스(`monitored=all`, 200개)를 포트 패널에 | 컴포넌트 | C-327 |
| T-UI-532 | (`NetworkArea.test.tsx`) 옛 주소: `/network?<목록 키>` → `/network/devices?…`, `/network/traps?…` → 이벤트 화면 트랩 보기 | 컴포넌트 | C-327 |
| T-UI-533 | (`NetworkArea.test.tsx`) 리포트 네트워크 절: 모든 앱 리포트의 수치·목록(이름은 텍스트), 앱 리포트는 절 없음 | 컴포넌트 | C-327, SEC-131 |
| T-UI-534 | (`NetworkArea.test.tsx`) 네트워크 영역 메뉴 7개(개요·장비·인터페이스·토폴로지·이벤트·전산실·성능), 현재 화면 표시 | 컴포넌트 | C-325, C-327 |
| T-E2E-netarea-1 | (`specs/network-area.spec.ts`) 개요 타일 = 페이지가 받은 개요 응답(15초 갱신의 마지막), 장비 수 = 요약 같은 질문, 문제 장비 행 수 | E2E | C-327, SEC-135 |
| T-E2E-netarea-2 | 종류별 묶음 = 장비 응답 전체, 모든 장비 인터페이스 = 응답 순서·같은 질문, 시드 장비 첫 인터페이스 포함, `device` 필터 | E2E | C-327, SEC-135 |
| T-E2E-netarea-3 | 합친 이벤트 = 응답 순서, 막대 단계·칸 합 = 개수 응답, 같은 질문, 트랩 출처 = 시드 트랩 | E2E | C-327, SEC-135 |
| T-E2E-netarea-4 | 응답 시간 순위 = 응답 순서 | E2E | C-327, SEC-135 |
| T-E2E-netarea-5 | 라우터 맥락 띠 = 맥락 응답(변경 수·이웃 합), 연결 탭이 그 장비의 영향 범위를 물음 | E2E | C-327 |
| T-E2E-netarea-6 | 옛 주소 3종이 새 화면으로, 1366×768 메뉴 7개 스크롤 없음·현재 표시·화면 가로 스크롤 없음, 메뉴로 각 화면 | E2E | C-325, C-327 |
| T-E2E-network-area-1~8 | (C-327) 필수 요소 `required/network-area.yaml`(docs/26 3장 8항목): C-327을 실행 소유자로 두고 항목마다 경로 + `networkAreaChecks.ts` 검사 1개. YAML 검증은 `required/networkAreaYaml.test.ts` | E2E | C-327, SEC-135 |

### A.36 데이터베이스 영역 현황·실시간 세션·쿼리 (ADR-0011 C-326, SEC-134, `docs/26` 2.1.1~2.1.3·2.2·2.3·2.4)

예약 범위(DB-FLEET 갈래): T-SV-470~484(사용 470~477), T-UI-490~504, T-SEC-134a~d(c·d는 DB-ANALYSIS 읽기, 같은 클래스), T-E2E-dbarea-1~4, 필수 요소 `required/dbm-area.yaml`의 DB-FLEET 행(T-E2E-dbm-area-1~9). 서버 통합은 실제 PG·CH, 가시성은 실제 로그인 세션.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-470 | (`DbmFleetIT`) 상태 띠: 감시 DB 상태별 수(발화 알림의 critical·warning, ok), 미감시 수, 지금 가장 긴 차단과 그 DB, 24시간 변경(역할·설정), 엔진·앱·id 필터가 좁힘, 잘못된 필터 400 | 통합 | C-326 |
| T-SV-471 | (`DbmFleetIT`) 모든 DB 실시간 세션: DB마다 스냅숏·세션·경과 구간별 활성 세션(기본·지정 경계)·잠금 대기·가장 긴 문장·idle 트랜잭션, 근원 차단자와 막은 세션, 30초 넘는 문장, idle 트랜잭션, 15일 넘는 `at`·잘못된 값 400 | 통합 | C-326 |
| T-SV-472 | (`DbmFleetIT`) 부하 상위 DB: 평균 활성 세션 순위와 칸별 값·알림 구간, 대기 묶음별 합, 미감시 DB는 순위 밖 | 통합 | C-326 |
| T-SV-473 | (`DbmFleetIT`) 여러 DB 쿼리: 서명당 한 행(돈 DB 목록·합계·범위 대비 점유율), limit 밖 "기타" 행, `split=db`면 서명·DB당 한 행, 논리 DB·사용자·서명·문장 필터, 정렬, `group=db` 묶음, 잘못된 split·group 400 | 통합 | C-326 |
| T-SV-474 | (`DbmFleetIT`) 여러 DB 샘플: 범위 안 모든 DB 행(최신·경과순), 합계와 경과 백분위, 이름 붙은 db 패싯 포함 패싯, 패싯 필터, 24시간 넘는 범위·limit 200 초과 400 | 통합 | C-326 |
| T-SV-475 | (`DbmFleetIT`) 한 DB 계획 변경: 범위 안 계획이 바뀐 쿼리의 바뀐 시각·전후 계획과 비용·비율, 계획 최신순, 변경 없는 범위는 빈 목록, 모르는 DB 404, 30일 넘는 범위 400 | 통합 | C-326 |
| T-SV-476 | (`DbmFleetIT`) 한 DB 알림 구간: 발화·해소 구간, 범위가 지금까지면 끝 없는 발화 중 구간, 아니면 범위 끝에서 자름, 범위 전에 발화한 구간은 범위 시작부터, 다른 DB 알림은 없음 | 통합 | C-326 |
| T-SV-477 | (`DbmFleetIT`) DB 목록 영역 열: 상태와 최고 알림 심각도, 발화 알림과 가장 심한 것의 이벤트, 지금 가장 긴 문장·차단, 24개 부하 추세 점, 미감시 DB는 빈 열 | 통합 | C-326 |
| T-SEC-134a | (`DbmFleetVisibilitySecurityTest`) 여러 DB 상태·실시간 세션·쿼리·샘플: 주체마다 볼 수 있는 시드 DB만, 숨긴 DB는 행·개수·차단자·합계·패싯·"기타" 행 어디에도 없음(실제 로그인 세션) | 보안 | SEC-134 |
| T-SEC-134b | (`DbmFleetVisibilitySecurityTest`) 숨긴 DB를 지목하면 모르는 DB와 같음: `db=<숨김>` 여러 DB 읽기는 빈 답, 그 DB의 계획 변경·알림 구간은 모르는 id와 같은 본문의 404, 목록 요약에서 빠짐 | 보안 | SEC-134 |
| T-SEC-134c | (`DbmFleetVisibilitySecurityTest`) 변경·이벤트·하루 요약·비교·권장·계획 변경 읽기의 범위·수 = 볼 수 있는 DB만(DB-ANALYSIS 읽기) | 보안 | SEC-134 |
| T-SEC-134d | (`DbmFleetVisibilitySecurityTest`) 숨긴 DB의 DB별 새 읽기 6종은 모르는 id와 같은 404(DB-ANALYSIS 읽기) | 보안 | SEC-134 |
| T-UI-490 | (`area/area.test.ts`) 옛 DB 탭 주소 activity·blocking·deadlocks·plans가 바꾼 탭(세션·잠금 지금·이력·데드락 구획, 계획 변경)으로 | 단위 | C-326 |
| T-UI-491 | (`area.test.ts`) 실시간 세션: 경과 구간 경계·폭, 스냅숏 현재·늦음·없음, 머리 합계 | 단위 | C-326 |
| T-UI-492 | (`area.test.ts`) 계획 변경 판정: 1.5배 느리면 나빠짐, 1.5배 빠르면 좋아짐, 그 밖 같음 | 단위 | C-326 |
| T-UI-493 | (`area.test.ts`) DB 목록 기본 정렬: critical·warning·수집 실패·ok·요약 없음·미감시, 다음 부하와 이름 | 단위 | C-326 |
| T-UI-494 | (`area.test.ts`) 이전 기간 선: 앞선 범위, 반 칸 안 가장 가까운 칸 맞춤, 쌓은 합계 | 단위 | C-326 |
| T-UI-495 | (`area.test.ts`) 알림 띠 구간: 범위로 자름, 열린 구간은 지금까지, 범위 밖은 null | 단위 | C-326 |
| T-UI-496 | (`area.test.ts`) 목록 부하 스파크라인: 빠진 점은 선을 끊음, 열 최대값으로 비례 | 단위 | C-326 |
| T-UI-497 | (`area.test.ts`) 영역 범위: 엔진·태그·팀·호출 앱·클러스터·DB가 API 매개변수로 | 단위 | C-326 |
| T-UI-498 | (`area.test.ts`) 쿼리·샘플 화면: URL 정렬·묶음 키, 한 DB에서 돈 행만 그 DB로 링크("기타" 행은 링크 없음), 샘플 필터와 패싯 링크 | 단위 | C-326 |
| T-UI-499 | (`area/areaScreens.test.tsx`) 모든 DB 실시간 세션: 경과 구간, 근원 차단자와 트랜잭션 나이, 요청 시 잠금 사슬 | 컴포넌트 | C-326, SEC-134 |
| T-UI-500 | (`areaScreens.test.tsx`) DB 현황: 상태가 목록을 거름, 변경 수가 이벤트 화면을 엶 | 컴포넌트 | C-326 |
| T-UI-501 | (`areaScreens.test.tsx`) 쿼리 화면 샘플 보기: 합계, 모든 DB 행, DB 패싯이 읽기를 좁힘 | 컴포넌트 | C-326, SEC-134 |
| T-UI-502 | (`areaScreens.test.tsx`) DB 개요: `cmp=day`가 하루 앞 같은 범위를 읽어 그림, 알림 띠가 구간을 보임 | 컴포넌트 | C-326 |
| T-UI-503 | (`stats/sql/SqlPage.test.tsx`) APM SQL 잠금 대기 표지: 앱이 부르는 감시 DB의 실시간 세션을 엶, 아니면 "잠금 미수집" 툴팁 | 컴포넌트 | C-326 |
| T-UI-504 | (`area.test.ts`) 전체 현황 DB 줄은 가장 나쁜 상태로 거른 현황으로, 영역 메뉴는 현황·실시간 세션·쿼리가 먼저 | 단위 | C-326 |
| T-E2E-dbarea-1 | (`specs/dbm-area.spec.ts`) 상태 띠·변경 띠·전체 현황 DB 줄 = 상태 응답 | E2E | C-326, SEC-134 |
| T-E2E-dbarea-2 | 실시간 세션에서 시드 잠금 보유자가 live 응답의 근원 차단자 | E2E | C-326 |
| T-E2E-dbarea-3 | 옛 탭 주소가 새 탭으로, 모든 DB 쿼리 = 쿼리 응답 | E2E | C-326 |
| T-E2E-dbarea-4 | 1366×768에서 현황·실시간 세션·쿼리 가로 스크롤 없음, 영역 메뉴로 각 화면 | E2E | C-326 |
| T-E2E-dbm-area-1~9 | (C-326) 필수 요소 `required/dbm-area.yaml` DB-FLEET 행 9개(2.1-1~2.1-6·2.2-1·2.3-1·2.4-1): 항목마다 경로 + `dbmAreaChecks.ts` 검사 1개. YAML 검증은 `required/dbmAreaYaml.test.ts` | E2E | C-326 |

### A.37 데이터베이스 영역 분석 (ADR-0011 C-326, SEC-134, `docs/26` 2.1.4~2.1.6·2.2~2.4·2.6)

예약 범위(DB-ANALYSIS 갈래): T-SV-485~499, T-UI-505~519, T-E2E-dbanalysis-1~4, 필수 요소 `required/dbm-area.yaml`의 C-326 DB-ANALYSIS 행(T-E2E-dbm-area-10~18). 가시성 T-SEC-134c·d는 DB-FLEET의 `DbmFleetVisibilitySecurityTest` 안 메서드(SEC-134 행은 DB 영역 절). 서버 통합은 실제 PG(V043)·CH(`DbmAnalysisIT`), 세션 스냅숏·문장 통계·계획 표본은 수집기가 쓰는 형태로 CH에 직접 쓰고, 액티브 연결은 FakeAgent 트랜잭션. E2E는 시드 PostgreSQL 대상(pgbench 부하 + 끝나지 않는 트랜잭션의 행 잠금 1개가 세션 1개를 막음)에서 화면 = 페이지가 받은 응답 = 같은 질문의 API(`ui/e2e/specs/dbm-analysis.spec.ts`, 확인 `required/dbmAnalysisChecks.ts`).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-485 | (`DbmAnalysisIT`) 권장 저장소(V043): 새 항목은 처음·마지막 발견과 함께 저장, 다음 실행은 마지막 발견만 옮김, 더 이상 안 나오면 그 실행에 해소, 다시 나오면 새 처음 발견으로 다시 열림, 옛 실행은 마지막 발견을 되돌리지 않음, 4 KiB 넘는 근거는 수치만 + truncated, 평가 표지는 최신 평가·열린 수 | 통합 | C-326 |
| T-SV-486 | (`DbmAnalysisIT`) 야간 정리: 해소 90일 넘은 행 삭제, 열린 행·최근 해소 행 유지, 90일 동안 평가되지 않은 DB의 열린 행 삭제, 행 없는 낡은 평가 표지 삭제, 두 번째 실행은 0건, 스케줄 기본값 | 통합 | C-326 |
| T-SV-487 | (`DbmAnalysisIT`) 모니터가 찾은 것을 저장: 순차 스캔 누락 인덱스가 열린 행, DB 권장 API가 저장된 first_seen·last_seen·state=open과 함께, 사라진 행은 state=resolved·all에 resolved_at과 함께, 모르는 state 400, 진단 번들은 개수만 | 통합 | C-326 |
| T-SV-488 | (`DbmAnalysisIT`) 영역 권장: 범위 DB의 저장 행, 열린 것 먼저·장애 관련 종류 먼저·심각도순, open_by_kind·평가/미평가 DB 수, kind·severity·state 필터, 모르는 kind 400 | 통합 | C-326, SEC-134 |
| T-SV-489 | (`DbmAnalysisIT`) 변경·이벤트: 역할 전환·RDS failover·설정 변경·데드락·수집 상태 변화·호출 앱 배포·DB 알림 발화·해소가 한 목록(최신순)에 심각도와 함께, type·severity 필터, 밀도 띠 합 = total, 행 상한에도 total 유지, 30일 초과·모르는 type 400 | 통합 | C-326, SEC-134 |
| T-SV-490 | (`DbmAnalysisIT`) 하루 요약과 최다 차단 스냅숏: 시간별 대기 묶음 평균 활성 세션·막힌 세션·DB 시간·호출, 피크, 스냅숏 없는 시간 null, 분의 most-blocked는 막힌 세션 최다 스냅숏, 25시간 초과 400 | 통합 | C-326 |
| T-SV-491 | (`DbmAnalysisIT`) 기간 비교: DB별 두 기간 부하·DB 시간, 두 기간 상위 쿼리의 순위·호출·시간·평균과 변화(up·new·gone 등)·비율, 호출 앱, 쿼리 탭용 이전 기간 API가 같은 수 | 통합 | C-326 |
| T-SV-492 | (`DbmAnalysisIT`) 계획 변경 이력: 바뀐 시각·두 계획 서명·두 비용·전후 24시간 통계(호출·평균·비율), 변경 없는 범위는 빈 목록 | 통합 | C-326 |
| T-SV-493 | (`DbmAnalysisIT`) 쿼리의 블로킹 이력과 세션 주변: 막힌 쿼리의 대기 표본·최장 대기·막은 쪽 쿼리, 막은 쿼리의 최다 대기 세션·막은 쿼리, 세션의 ±1분 행·루트까지 막은 사슬·그 세션을 기다리는 세션과 깊이 | 통합 | C-326 |
| T-SV-494 | (`DbmAnalysisIT`) 호출 앱 JDBC 풀: DB에 연결된 앱의 풀마다 보고 인스턴스·평균/최대 활성·최대·최대 사용률·대기 스레드·대기(1m 롤업)와 JDBC 이슈 수 | 통합 | C-326 |
| T-SV-495 | (`DbmAnalysisIT`) 실행 중 SQL 트랜잭션의 DB 세션: FakeAgent 트랜잭션 SQL이 감시 DB에 연결되면 최신 스냅숏에서 같은 문장 또는 앱 이름 세션(가장 잘 맞는 것 먼저), 메서드 실행 중 not_sql, 연결 없는 SQL no_database, 모르는 트랜잭션 404 | 통합 | C-326 |
| T-SV-496 | (`DbmAnalysisIT`) 인시던트 타임라인 DB 행: 앱 인시던트에 그 앱이 부르는 DB의 역할 전환·설정 변경·데드락과 DB 알림 전이가 type database로(제목 = DB 이름, detail.entity_id), 부르지 않는 DB는 없음 | 통합 | C-326 |
| T-SV-497 | (`DbmAnalysisUnitTest`) 대상 키 = 식별 문자열 SHA-256 앞 32자리 16진(수집 문자열을 키로 저장하지 않음), 4 KiB 이하 근거는 그대로, 넘으면 수치·불리언·짧은 문자열만 + truncated, 4 KiB를 넘지 않음 | 단위 | C-326 |
| T-SV-498 | (`DbmAnalysisUnitTest`) 이벤트 밀도 칸 = 분 단위 정수, 최대 720칸, 클라우드 이벤트 심각도(failover·failure critical, 저장 부족·가용성·복구 warning, 그 밖 info), 범위 밖 상태 코드 unknown | 단위 | C-326 |
| T-SV-498b | (`DbmAnalysisUnitTest`) 기간 비교 쿼리 변화: new·gone·순위 up/down(순위 차)·상위 진입 up·이탈 down·same, 비율 = 지금/이전(이전 0이면 없음) | 단위 | C-326 |
| T-SV-499 | (`DbmAnalysisUnitTest`) 정리 기준 = 실행 시각 − 90일(더 오래된 것 삭제, 기준과 같은 것 유지), cron 기본 `0 20 4 * * *`·enabled true, 잘못된 cron은 키 이름과 함께 기동 거부 | 단위 | C-326 |
| T-UI-505 | (`planCompare.test.ts`) 두 계획 노드 정렬: 같은 계획은 전부 same·추정 변화 없음·총 비율 1, 한쪽이 없으면 전부 added/removed | 단위 | C-326 |
| T-UI-506 | (`planCompare.test.ts`) 같은 테이블의 테이블 스캔 → 인덱스 스캔은 changed 한 행, 자식은 연산·테이블·인덱스로 먼저 맞추고 나머지는 순서대로 | 단위 | C-326 |
| T-UI-507 | (`planCompare.test.ts`) 비용·행 추정 2배 이상 이동 표시, 총 비율 = 후/전, 차이만 보기는 경로와 함께 | 단위 | C-326 |
| T-UI-508 | (`analysisModel.test.ts`) 비교 기간(1주·1일 전·고른 시작, 같은 길이), 시간별 묶음 합·스냅숏 없는 시간 빈칸·피크, 비율 방향(1.2 이상 up)·부호 백분율 | 단위 | C-326 |
| T-UI-509 | (`analysisModel.test.ts`) 이전 기간 열(비중 변화 %p·평균 지연 비율·new), 최다 차단 분 순서(같으면 최신)·빈 분 제외, 기본 계획 쌍(최신과 그 직전) | 단위 | C-326 |
| T-UI-510 | (`analysisScreens.test.tsx`) 변경·이벤트 화면: URL type이 읽기에 전달, 밀도 칸이 목록을 좁힘, 행마다 제자리로 링크, 수집 문자열은 텍스트 | 단위 | C-326 |
| T-UI-511 | (`analysisScreens.test.tsx`) 권장 화면: 저장 행의 처음·마지막 발견, 상태 필터가 읽기에 전달 | 단위 | C-326 |
| T-UI-512 | (`analysisScreens.test.tsx`) 하루 요약: 시간마다 막대 하나·피크 표시, 시간을 고르면 상위 쿼리와 최다 차단 스냅숏 | 단위 | C-326 |
| T-UI-513 | (`analysisScreens.test.tsx`) 기간 비교: 기본 1주 전, 변화를 말로(색만 아님) | 단위 | C-326 |
| T-UI-514 | (`analysisScreens.test.tsx`) 계획 변경: 변경 쿼리마다 전후 수치, 계획 나란히 보기 | 단위 | C-326 |
| T-UI-515 | (`detailScreens.test.tsx`) DB 상세 권장 탭: 열린 항목의 처음·마지막 발견, 해소 항목은 요청 시(state 읽기) | 단위 | C-326 |
| T-UI-516 | (`detailScreens.test.tsx`) 호출 서비스 탭: 앱의 풀마다 사용률·활성·대기·JDBC 이슈 수 | 단위 | C-326 |
| T-UI-517 | (`detailScreens.test.tsx`) 세션 이력의 최다 차단 분: 막힌 세션 많은 분 먼저, 고르면 그 분의 최다 차단 스냅숏, 열기는 그 시점 세션 보기 | 단위 | C-326 |
| T-UI-518 | (`detailScreens.test.tsx`) 쿼리 탭 이전 기간 열(비중 %p·new), 쿼리 상세의 계획 나란히·블로킹 이력(상대편 역할·에피소드) | 단위 | C-326 |
| T-UI-519 | (`ActiveDbSessions.test.tsx`) 액티브 IN_SQL → DB 세션(맞은 세션 → 샘플, DB → 스냅숏 시점 세션 탭, 숨긴·모르는 DB는 링크 없이 사유), 인시던트 타임라인 DB 행의 링크·문구, 수집 문자열은 텍스트 | 단위 | C-326 |
| T-E2E-dbanalysis-1 | 변경·이벤트 = 영역 events 응답(행·밀도), type이 서버 필터, 권장 = 저장 권장 응답(열린 종류 수·평가 범위) | E2E | C-326 |
| T-E2E-dbanalysis-2 | 하루 요약 = day 응답(시간 합·피크·피크 시간 상위 쿼리), 비교 = 1주 전 기준 compare 응답, 계획 변경 = plan-changes 응답 | E2E | C-326 |
| T-E2E-dbanalysis-3 | DB 하나: 시드 막힘의 분 목록 = blocking 응답, 분 → 최다 차단 스냅숏 → 그 시점 세션 보기, 권장 open·all, 바쁜 문장의 블로킹 이력 | E2E | C-326 |
| T-E2E-dbanalysis-4 | 1366×768에서 세 화면 가로 스크롤 없음, 영역 메뉴로 각 화면 | E2E | C-326 |
| T-E2E-dbm-area-10~18 | (C-326) 필수 요소 `required/dbm-area.yaml` DB-ANALYSIS 행 9개(2.1-7~2.1-12·2.2-2·2.2-3·2.3-2): 항목마다 경로 + `dbmAnalysisChecks.ts` 검사 1개 | E2E | C-326 |

### A.38 토폴로지 도구·전산실 편집기 v2 (ADR-0011 C-327 3.3·3.4, C-328, SEC-135 일부·SEC-136, `docs/26` 3.3·3.4·4장)

예약 범위(TOPO-FACILITY 갈래): T-SV-515~529(516 미사용), T-UI-535~549, T-SEC-136a~h, 네트워크 영역 가시성 중 영향 범위·미배치·찾기 T-SEC-135i·u·s, T-E2E-facility-v2-1~4, T-E2E-topo-v2-1~3, 필수 요소 `required/topology.yaml` 2.13-8·2.13-9(C-327, T-E2E-topology-47·48)와 `required/facility.yaml` 2.14-9·2.14-10(T-E2E-facility-48·49). 서버 통합은 실제 PG·CH.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-515 | (`TopologyImpactTest`) 영향 범위 계산: 뿌리(의존 상위·코어·자기)·근거, 영향·비관리 이웃·숨김 수, 결정적, 5,000대 상한 | 단위 | C-327 |
| T-SV-515a~h | (분할) (`TopologyImpactTest`) 의존 없으면 링크 최다 코어(a), 업링크 많은 코어(b), 이중 경로 장비 유지(c), 뿌리 자신 down = 연결 부분 전체(self, d), 관리자 의존의 최상위가 뿌리(e), 비관리 이웃은 영향 노드이지만 뿌리 아님·지도 범위 코어(f), 입력 순서 무관(g), 5,000대·20,000 링크 ≤ 1초(h) | 단위 | C-327 |
| T-SV-517 | (`TopologyGraphManualLinkTest`) 수동 링크가 그래프에 들어가는 규칙 | 단위 | C-327 |
| T-SV-517a~e | (분할) (`TopologyGraphManualLinkTest`) 관측 없는 두 장비의 수동 링크는 자기 링크(a), 같은 연결 LLDP 관측이 이김(observed, b), 다른 인터페이스 수동 링크는 링크의 구성원 하나 더(c), 수동 구성원 상태는 그 인터페이스에서(d), 볼 수 없는 장비로의 수동 링크는 그리지 않고 숨긴 장비 수만(e) | 단위 | C-327, SEC-135 |
| T-SV-517s | (`TopologyFacilityV2IT`) 같은 연결의 LLDP 관측이 이김: 수동 링크는 observed, 그래프 링크는 관측 링크(lldp)이고 수동 링크 수는 셈 | 통합 | C-327 |
| T-SV-518 | (`TopologyFacilityV2IT`) 수동 링크: 운영자가 두 인터페이스 사이 링크 추가(201, 이름과 감시 인터페이스 엔터티를 가진 양 끝, 인터페이스에서 온 상태, 쌍의 link_id), 전체·장비별 목록, 읽은 버전으로 설명 교체(낡은 버전 409), 삭제, 그래프의 manual 링크, 쓰기마다 대상 `manual_link`의 `TOPOLOGY_MAP_CHANGED` 1건, viewer는 못 씀 | 통합 | C-327, SEC-136 |
| T-SV-519 | (`TopologyFacilityV2IT`) 수동 링크 검증: 같은 장비·모르는 장비·모르는 인터페이스·128자 초과나 제어 문자 설명·양방향 중복(409 `already_exists`)·버전 없음 거부, 아무것도 저장 안 됨 | 통합 | C-327, SEC-136 |
| T-SV-520 | (`TopologyFacilityV2IT`) 영향 범위 API: 코어 A(링크 최다), B down이면 D·E와 E 뒤 전화기(근거 path)와 그 사이 링크(그래프 id), A down은 자기 뿌리(self)로 전부, 말단은 없음, 모르는 장비 404·빠진 매개변수 400 | 통합 | C-327, SEC-135 |
| T-SV-521 | (`TopologyFacilityV2IT`) 지도 주석: 영역 상자·글 상자·하위 지도 노드가 지도와 함께 저장되고 그대로 읽힘, 그린 지도(GET ?map=)에 장비로 계산한 하위 지도 상태, 50개 초과·잘못된 색·모르는 지도·긴 글 거부, 지운 대상 지도는 deleted | 통합 | C-327, SEC-136 |
| T-SV-522 | (`TopologyFacilityV2IT`) 전산실 템플릿 한 번 저장: 4열 × 10랙(앞면 번갈아)·냉·온 통로·벽·냉방기·UPS, 먼저 dry run은 저장 없음, 저장은 46개를 한 트랜잭션으로 만들고 ref별 id와 다시 읽은 전산실을 답함, 전산실의 `FACILITY_CHANGED` 1건(수 포함) | 통합 | C-328, SEC-136 |
| T-SV-523 | (`TopologyFacilityV2IT`) 두 세션: 읽은 뒤 다른 세션이 바꾸거나 지운 것이 있으면 저장 전체가 409 `version_conflict`, 낡은 작업마다 세부 하나(`version: stale`·`id: gone`·`room.version: stale`, 현재 값 없음), 낡은 저장은 아무것도 저장 안 됨 | 통합 | C-328 |
| T-SV-524 | (`TopologyFacilityV2IT`) 작업 순서가 아니라 최종 배치: 한 저장에서 두 랙의 자리·이름 맞바꾸기(update는 안 보낸 필드 유지), 겹침·격자 밖 칸·쓰인 이름(대소문자 무시)·예약 이름·항목보다 낮은 랙·객체를 자르는 격자는 그 작업이나 전산실에서 거부 | 통합 | C-328 |
| T-SV-525 | (`TopologyFacilityV2IT`) 랙 일괄: 엔터티 장비와 라벨 패치 패널을 한 번에 저장, 읽은 버전으로 옮기기·내리기, 같은 면 겹침(full 항목은 양면)·랙 밖·모르는 엔터티·200개 초과·낡은 버전은 거부하고 저장 없음, 랙의 `FACILITY_CHANGED` 1건 | 통합 | C-328, SEC-136 |
| T-SV-526 | (`TopologyFacilityV2IT`) 미배치 엔터티: 어느 랙에도 없는 볼 수 있는 장착 가능 엔터티, 종류·글 필터, 이름순 한 쪽 200개와 정확히 이어지는 커서, 잘못된 종류·커서 거부 | 통합 | C-328, SEC-135 |
| T-SV-527 | (`TopologyFacilityV2IT`) 상면 찾기: 장착된 엔터티 이름으로 랙과 U, 항목 라벨과 랙 이름도 찾음, `q` 필수·64자 이하 | 통합 | C-328, SEC-135 |
| T-SV-528 | (`TopologyFacilityV2IT`) 구조물 종류 `wall`과 큰 구조물: 단건 쓰기의 벽, 60 × 40 전산실 전체를 덮는 60 × 40 구조물(일괄), 격자 상한보다 넓으면 `out_of_range` | 통합 | C-328 |
| T-SV-529 | (`TopologyFacilityApiContractTest`) OpenAPI: 영향 범위·수동 링크·지도 주석·전산실 일괄·미배치·찾기 operation의 x-argos-untrusted·상한·권한(읽기 viewer, 쓰기 operator)·감사 이벤트, 16 §7.10 권한 행렬 | 계약 | C-327, C-328, SEC-136 |
| T-SEC-135i | (`TopologyFacilityEditSecurityTest`) 영향 범위: 팀 1 운영자는 볼 수 있는 영향 장비와 링크만, 숨은 장비는 `hidden_affected` 수로만 | 보안 | SEC-135 |
| T-SEC-135u | (`TopologyFacilityEditSecurityTest`) 미배치 엔터티: 팀 1 운영자는 볼 수 있는 미장착 장비만 | 보안 | SEC-135 |
| T-SEC-135s | (`TopologyFacilityEditSecurityTest`) 상면 찾기: 숨은 장비 이름과 그 항목 라벨로는 아무것도 찾지 못함 | 보안 | SEC-135 |
| T-SEC-136a | (`TopologyFacilityEditSecurityTest`) 역할: viewer는 수동 링크·영향 범위·미배치·찾기를 읽고 쓰기는 403, operator·admin은 씀 | 보안 | SEC-136 |
| T-SEC-136b | (`TopologyFacilityEditSecurityTest`) 서버 상한: 전산실 501 작업·랙 201 작업·종류별 51 주석 거부 | 보안 | SEC-136 |
| T-SEC-136c | (`TopologyFacilityEditSecurityTest`) 쓰기마다 감사(행위자 = 운영자): 수동 링크 생성·수정·삭제, 일괄 저장 1행, dry run도 | 보안 | SEC-136 |
| T-SEC-136d | (`TopologyFacilityEditSecurityTest`) 숨은 엔터티: 볼 수 없는 장비로의 수동 링크, 숨은 엔터티 장착은 `entity_not_found`(존재를 알리지 않음), 숨은 항목은 `gone` | 보안 | SEC-136 |
| T-SEC-136e | (`TopologyFacilityEditSecurityTest`) 운영자 입력은 데이터: 링크 설명·영역 이름·글 상자의 마크업이 그대로 저장·응답(실행 없음) | 보안 | SEC-136, SEC-131 |
| T-SEC-136f | (`TopologyFacilityEditSecurityTest`) 수동 링크 5,000개 상한은 서버가: 5,000개 저장 상태에서 다음 생성 거부 | 보안 | SEC-136 |
| T-SEC-136g | (`facility/FacilityEditor.test.tsx`) 랙 이름·메모·구조물 라벨·전산실 메모·붙여넣은 배치·미배치 장비·찾기 결과의 마크업은 텍스트로 | 컴포넌트 | SEC-136, SEC-131 |
| T-SEC-136h | (`topology/TopologyTools.test.tsx`) 영역 이름·글 상자·링크 설명의 마크업은 어디서나 텍스트로 | 컴포넌트 | SEC-136, SEC-131 |
| T-UI-535 | (`facility/model/naming.test.ts`) 랙 이름 규칙과 랙 열 도구 | 단위 | C-328 |
| T-UI-535a~b | (분할) (`naming.test.ts`) 랙 이름 접두·열·번호·자리수와 다음 번호(a), 랙 열 도구의 대수·방향·앞면·깊이·겹침 미리보기(b) | 단위 | C-328 |
| T-UI-536 | (`facility/model/template.test.ts`) 전산실 템플릿: 열 × 랙, 냉·온 통로와 앞면 방향, 벽 쪽 설비, 방 크기 60 × 40까지 | 단위 | C-328 |
| T-UI-537 | (`facility/model/batch.test.ts`) 초안 → 일괄 요청 | 단위 | C-328 |
| T-UI-537a~b | (분할) (`batch.test.ts`) 전산실 일괄(생성·수정·삭제와 버전, 방 패치, ≤ 500)(a), 랙 일괄(≤ 200)(b) | 단위 | C-328 |
| T-UI-538 | (`facility/model/conflict.test.ts`) 충돌 차이와 다시 적용: 객체별 내 것 대 지금 저장된 것, 양쪽 변경 표시, 내 변경을 새 버전 위에 | 단위 | C-328 |
| T-UI-539 | (`facility/model/layoutCsv.test.ts`) 배치 CSV: 머리 줄·탭 붙여넣기·내보내기 왕복·병합·교체·수식처럼 보이는 칸 앞 아포스트로피·2,000행 | 단위 | C-328 |
| T-UI-540 | (`facility/model/history.test.ts`) 편집 이력과 그리기 상한 | 단위 | C-328 |
| T-UI-540a~b | (분할) (`history.test.ts`) 실행 취소·다시 실행 100단계(a), 구조물 1~60 × 1~40·랙 1~2 그리기·크기 손잡이 상한(b) | 단위 | C-328 |
| T-UI-541 | (`facility/FacilityEditor.test.tsx`) 키보드로 상면 편집 | 컴포넌트 | C-328 |
| T-UI-541a~b | (분할) (`FacilityEditor.test.tsx`) 선택·1·5칸 이동·회전·실행 취소·다시 실행·다음 이름 복제·지우기·도구 키(a), 키보드로 그린 10칸 통로가 일괄 1회의 생성 하나·3칸 랙 거부(b) | 컴포넌트 | C-328 |
| T-UI-542 | (`FacilityEditor.test.tsx`) 이탈·충돌·거부 | 컴포넌트 | C-328 |
| T-UI-542a~c | (분할) (`FacilityEditor.test.tsx`) 저장 안 한 변경으로 떠나면 화면 안에서 묻기(머물기·저장 후 떠나기·버리고 떠나기)(a), 낡은 저장은 내 것 대 저장된 것·"내 변경 다시 적용"(b), 서버가 거부한 작업을 그 객체에 사유와 표시(c) | 컴포넌트 | C-328 |
| T-UI-543 | (`FacilityEditor.test.tsx`) 랙 세션과 찾기 | 컴포넌트 | C-328 |
| T-UI-543a~c | (분할) (`FacilityEditor.test.tsx`) 미배치 장비 쪽·종류 필터·키보드 배치·랙 일괄 1회(a), 장비 유형 첫 빈 U에 추가·U에 놓기·거부 사유·R·Delete(b), 찾기 결과가 위치를 말하고 랙·항목을 가리켜 전산실을 엶(c) | 컴포넌트 | C-328 |
| T-UI-544 | 영향 범위 모델과 지도 표시 | 단위·컴포넌트 | C-327 |
| T-UI-544a~f | (분할) (`topology/model/impact.test.ts` a~d, `TopologyTools.test.tsx` e·f) 강조 = 영향 노드와 지도 위 링크 묶음(a), 목록은 최악 상태 먼저·이름순·숨김은 수만(b), 모르는 근거·음수 안전·뿌리 없음 null(c), down·무응답 장비만 저절로 보임(d), down 장비는 고리·후광·흐림·범례 바로(e), 다른 장비는 요청 시·숨기면 지움(f) | 단위·컴포넌트 | C-327, SEC-135 |
| T-UI-545 | 수동 링크 모델과 화면 | 단위·컴포넌트 | C-327 |
| T-UI-545a~k | (분할) (`impact.test.ts` a~d, `TopologyTools.test.tsx` e~k) 두 다른 장비·설명 ≤ 128(a), 요청은 준 인터페이스·설명과 읽은 버전(b), 쌍 키·관측·수정 초안(c), 서버 거부 문장(d), 두 장비·인터페이스·설명 고르기 POST 1회(e), 128자 초과는 보내기 전 거부·Esc(f), 일점쇄선·패널 목록·읽은 버전으로 수정(g), 지우기 전 묻기·읽은 버전(h), 관측이 이긴 링크는 실선·observed(i), 거부 문장·버전 충돌 다시 읽기(j), 중복 거부·viewer는 못 그림(k) | 단위·컴포넌트 | C-327, SEC-136 |
| T-UI-546 | 지도 주석 모델과 화면 | 단위·컴포넌트 | C-327 |
| T-UI-546a~j | (분할) (`topology/model/annotations.test.ts` a~h, `TopologyTools.test.tsx` i·j) 영역 이름 1~64·제어 문자 없음(a), 글 1~256·줄바꿈·탭 허용(b), 주석 없는 옛 응답·모르는 색(c), 좌표 0~10,000·다듬기·비면 null(d), 새 id 유일·서버 형식(e), 문제 목록·50 초과(f), 글 최대 8줄·말줄임(g), 하위 지도 상태와 기호(h), 영역·글·하위 지도 그림(i), 하위 지도 열기·지운 지도는 링크 아님(j) | 단위·컴포넌트 | C-327, SEC-131 |
| T-UI-547 | 지도 편집기 선택·함께 옮기기 | 단위·컴포넌트 | C-327 |
| T-UI-547a~k | (분할) (`topology/model/editor.test.ts` a~h, `TopologyTools.test.tsx` i~k) 클릭·Shift·Ctrl 선택(a), 범위 선택(b), 끌기 미리보기·놓으면 격자·한 단계(c), Esc 되돌림·제자리 끌기 기록 없음(d), 묶음 이동 0~10,000 안(e), 키보드 한 격자씩(f), 모서리 크기 조절 격자·한 단계(g), 키 종류(h), 영역·글 추가와 패널 편집(i), Shift+Enter·Shift+화살표(j), Ctrl+A·Delete는 주석만(k) | 단위·컴포넌트 | C-327 |
| T-UI-548 | 지도 편집기 실행 취소·다시 실행 | 단위·컴포넌트 | C-327 |
| T-UI-548a~g | (분할) (`editor.test.ts` a~e, `TopologyTools.test.tsx` f·g) 50단계 이상 되돌림·다시(a), 최근 100단계 유지(b), 되돌린 뒤 새 변경은 다시 실행 버림(c), 한 칸 입력 = 한 단계(d), 되돌림·지우기 뒤 남은 선택만(e), Ctrl+Z·Ctrl+Y·Ctrl+Shift+Z와 단계 수 버튼(f), 입력 칸의 Ctrl+Z는 칸에 맡김(g) | 단위·컴포넌트 | C-327 |
| T-UI-549 | 지도 저장과 이탈 | 컴포넌트 | C-327 |
| T-UI-549a~h | (분할) (`TopologyTools.test.tsx` a~d, `TopologyEditorPage.test.tsx` e~h) 저장 1회에 배치·주석·버전, 편집기 닫힘(a), 문제가 저장을 막고 항목·칸 선택(b), 하위 지도 노드의 다른 지도 고르기·거부된 저장(c), 다른 지도 없으면 하위 지도 불가와 이유(d), PUT 1회·나머지 지도 유지(e), 버전 충돌은 다시 읽기 제안·거부된 부분(f), 저장 안 한 변경으로 떠나면 화면 안에서 묻기(g), 변경 없으면 묻지 않음(h) | 컴포넌트 | C-327 |
| T-E2E-topo-v2-1 | (`specs/topology-v2.spec.ts`) 지도와 패널의 영향 범위 = 영향 응답 = API | E2E | C-327, SEC-135 |
| T-E2E-topo-v2-2 | 지도에 그린 수동 링크 = 토폴로지·수동 링크 응답, 묻고 지움 | E2E | C-327, SEC-136 |
| T-E2E-topo-v2-3 | 영역·글·하위 지도를 한 번 저장하고 다시 읽음 = 지도 API, 하위 지도 상태·열기 | E2E | C-327 |
| T-E2E-topology-47·48 | (C-327) 필수 요소 `required/topology.yaml` 2.13-8(영향 범위 = 응답, 색만 아님)·2.13-9(키보드 편집·Ctrl+Z·Ctrl+Y·화면 안 이탈 확인), 검사 `required/topologyV2Checks.ts` | E2E | C-327 |
| T-E2E-facility-v2-1 | (`specs/facility-v2.spec.ts`) 4 × 10 템플릿을 일괄 1회로 저장, 상면도 = 응답 = API(`[c328-editor-actions]` 조작 수) | E2E | C-328 |
| T-E2E-facility-v2-2 | 두 세션이 한 전산실을 고침: 나중 저장은 비교를 보이고 다시 적용하면 두 변경 모두 | E2E | C-328 |
| T-E2E-facility-v2-3 | 10칸 끌어 그린 통로 = 일괄 1회의 생성 하나, 그린 자리 | E2E | C-328 |
| T-E2E-facility-v2-4 | CSV로 내보낸 배치를 빈 전산실에 가져와 확인·불러오기·한 번 저장, 배치 같음 | E2E | C-328 |
| T-E2E-facility-48·49 | (C-322 화면, C-328 편집 세션) 필수 요소 `required/facility.yaml` 2.14-9(템플릿 저장 1회 = 응답 = API)·2.14-10(화면 안 이탈 확인·충돌 비교·다시 적용), 검사 `required/facilityV2Checks.ts` | E2E | C-328 |

### A.39 통합 동기화 (2026-12-10, ADR-0011 C-325~C-328 통합)

`checkTraceability`가 찾은 미등록 ID(이번 갈래 전부터 시험 소스·로컬 결과에 쓰였으나 위 표에 없던 것)를 등록한다. 필수 요소 YAML의 ID는 엔진(`required/engine.ts`)이 파일 안 순번으로 붙인다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-114 | (C-309) 자원 문제 종단의 조합별 동적 시험 이름(`T-AG-114 <앱@JDK>`, `JdbcResourceIssuesTest`): 항목은 위 T-AG-114a~f | 통합 | F-A03, C-309 |
| T-E2E-overview-1~12 | (WO-31·WO-25·WO-28) 필수 요소 `required/overview.yaml` 12항목(05 §2.10-1~2.10-6): 항목마다 경로 + 검사 1개 | E2E | F-U17 |
| T-E2E-dashboard-1~4 | (WO-32·WO-22) 필수 요소 `required/dashboard.yaml` 1~4번째 항목(05 §2.3-1, 2.3-2 두 항목, 2.3-3): 항목마다 경로 + 검사 1개(5번째는 위 T-E2E-dashboard-5) | E2E | F-U01 |
| T-E2E-dashboard-6~11 | (WO-32·WO-25·WO-22) 필수 요소 `required/dashboard.yaml` 6~11번째 항목(05 §2.3-4, 2.3-5 두 항목(알림 패널 포함), 2.3-6, 2.3-7 두 항목) | E2E | F-U01 |

### A.40 1초 액티브 요약·정상 프로파일 전수, 에이전트 몫 (ADR-0011 C-329 (5)·C-330)

설계는 10 §9.2 3단계·§11·§13·§15, 11 §4.2 `ServerHello.features`·§4.4 `ActiveTransactionSnapshot` 6·7. 서버·화면 몫은 각 갈래의 블록에 있다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-AG-130a~c | (C-329 (5)·C-330) 설정 키(`LiveConsoleConfigKeysTest`, `ConfigPushApplierTest`): a `active.summary-interval-ms` public int 0 또는 [1000, 5000], 기본 1000, 원격 Y·기본 `remote-config.allow`, 0·1000·5000 수용, 999·5001·음수·문자는 WARN + 기본값 / b `sampling.profile.normal-max-per-second` [0, 10000] 기본 50(`sampling.**`), `sampling.profile.normal-rate` 기본 1.0, 키 스냅숏(T-API-009)·`docs/agent-config.md` 행 / c 원격 push로 두 키가 실행 중 적용, 999는 거부 | 단위·계약 | C-329, C-330, T-API-009 |
| T-AG-131a~b | (C-329 (5)) `argos-metrics` 요약 주기(`MetricsThreadTest`): a 매초 1개, 전체 스냅샷이 나가는 틱은 건너뜀, 같은 초 추가 틱은 없음 / b 0 = 끔, 2000 = 2초 격자, 원격 변경은 다음 틱부터 | 단위 | C-329 |
| T-AG-132a~b | (C-329 (5)) 기능 협상: a 게이트를 매 틱 다시 읽음(켜짐·꺼짐 전환), 세션이 없으면 요약 없음(`MetricsThreadTest`) / b `active_summary`는 수립된 세션이 자기 `ServerHello`로 알린 동안만: 첫 hello 전·세션 손실 뒤·새 세션의 기능 기록 전·기능 없는 서버 재접속 뒤 false(`SessionClientTest`) | 단위 | C-329 |
| T-AG-133a~c | (C-329 (5)) 요약 내용: a `summary_only`, 항목·문자열 없음, `total_active` = 전부, `elapsed_ms` 내림차순(nanoTime 차), 끝난 트랜잭션 제외 / b 637개 진행 중 → 가장 오래된 500개·`truncated`·`total_active` 637, 이어 만든 전체 스냅샷은 그대로(`ActiveSummaryTest`) / c 세션 `Limits.max_active_items`가 `elapsed_ms`도 자르고 사전 선전송 없음(`PreparedBatchDictionaryTest`) | 단위 | C-329 |
| T-AG-134a~b | (C-329 (5)) 전송: a 단일 슬롯 `active` 큐에서 요약은 안 보낸 전체 스냅샷을 밀어내지 않고 전체 스냅샷은 요약을 밀어냄(`ActiveSummaryTest`) / b 보낼 때 현재 세션의 기능을 다시 확인(이전 세션에서 만든 요약이 기능 없는 서버로 가지 않음), 실패한 요약은 재전송 없이 슬롯만 해제·드롭 미계수, 전체 스냅샷은 재시도 유지(`SenderTest`) | 단위 | C-329 |
| T-AG-135a~e | (C-330) 초당 상한(`SamplerTest`, `NormalProfileCapTracerTest`): a 상한에 닿은 뒤 그 초의 정상은 NONE, 다음 초에 다시 셈, 에러·느림은 우회하고 세지 않음, 벽시계가 뒤로 가면 새 초 / b 0 = 상한 없음, `withMaxNormalRate` 파생 샘플러와 카운터 공유 / c 8스레드 4,000건 동시 종료에도 정확히 50 / d 실제 tracer: 상한에 닿은 초에도 에러·느림·`JDBC_ISSUE` 강제 프로파일은 전송 / e (C-330 (6)) `argos_agent_profiles_capped_total`은 상한이 프로파일 없이 남긴 정상만 셈(에러·느림·비율로 빠진 것·상한에 걸렸어도 `JDBC_ISSUE`로 보낸 것 제외), 자가 진단 `counters`·JSON에 같은 값, 메트릭 이름 스냅숏(`metric-names.txt`) | 단위 | C-330, DSN-10-08 |
| T-AG-136a~b | (C-330) 기본값: a `Sampler.defaults()`·설정 기본 = 1.0·50, 한 초 200건 중 50건 전송(`SamplerTest`) / b 오버헤드 모니터가 기본 1.0을 0.5로 낮추고 상한 50은 유지, 조용한 5분 뒤 1.0(`OverheadMonitorTest`) | 단위 | C-330, N-01 |
| T-AG-137 | (C-330) 하네스: `normal-rate=1.0`을 명시한 스위트는 `normal-max-per-second=0`(직접 정하면 그 값), 기본·릴리스 실행은 에이전트 상한 그대로(`HarnessPartsTest`) | 단위 | C-330 |
| T-AG-138 | (C-329 (5)) 종단(하네스, shop-boot3@21, `active.ActiveSummaryE2eTest`, 약 40초): `active_summary`를 알리는 FakeCollector에 10초 창 요약 6~10개(전체 스냅샷 틱 제외, 약 1초 간격, 항목 0, 14초 요청의 경과 증가), 기능을 뺀 뒤 재접속하면 새 세션의 요약 0·전체 스냅샷은 계속. 결과 줄 `[c329-summary]` | 통합 | C-329, F-U04 |
| T-AG-139 | (C-329 (5)·C-330) 요약 1회 비용 참고값(진행 중 500·5,000건, `[c329-summary-cost]`, 공유 머신 INVALID, 자릿수 회귀만 단언, `ActiveSummaryTest`). 정상 프로파일 전수의 N-01·N-03 오버헤드는 전용 벤치 장비에서(사람 확인) | 단위 | C-329, C-330 |

### A.41 실시간 콘솔·XLog 깊이·메뉴 표시, 서버 몫 (ADR-0011 C-329 (4)·(5)·C-330·C-331 (2)(3)(6)·C-332 (1), SEC-137~139)

설계는 12 §3.2·§3.7, 13 §14, 14 §2.5·§4.5·§4.6·§4.29·§4.30·§5.3, 16 §7.10·§11.1. 에이전트 몫은 A.40, 화면 몫은 각 UI 갈래의 블록에 있다. 통합 시험은 `realtime.LiveConsoleIT`(실제 PostgreSQL·ClickHouse·TLS gRPC FakeAgent·실제 `/ws`, 약 1.5분), 보안 시험은 `security.live.LiveConsoleSecurityTest`(약 40초).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-530 | (C-329 (4)) 1초 창은 끝 + 1,500ms에 건수·경과 합·에러와 함께 닫힘, 한 번에 10초까지 따라잡음, 5초 `counter` 창은 그대로(끝 + 2,000ms)(`PulseTest`) | 단위 | C-329 |
| T-SV-531 | (C-329 (4)) 펄스가 닫힌 초에 늦게 온 행은 펄스에서 빠지고 따로 세며 5초 창에는 들어감(`PulseTest`) | 단위 | C-329, D-15 |
| T-SV-532 | (C-329 (4)) 앱별 600초 링, 경과 시간 목록은 최신 10초 창만, 여러 앱 창의 병합 순서와 `from` 경계(`PulseTest`) | 단위 | C-329 |
| T-SV-533 | (C-329 (4)) 닫힌 초마다 푸시 1개, 구독의 앱 순서, 인스턴스 순서·평균·액티브 합, 경과 시간 내림차순 ≤ 200·`active_truncated`, 15초 지난 요약은 null, 푸시 시점 가시성 필터(`PulseTest`) | 단위 | C-329, SEC-137 |
| T-SV-534 | (C-329 (5)) 요약은 액티브 화면의 전체 스냅샷을 바꾸지 않고 펄스 액티브에만 쓰임(`PulseTest`) | 단위 | C-329 |
| T-SV-535 | (C-329 (4)) 대기 펄스는 구독당 30개(오래된 것부터 버림), 연결 예산 초과 시 `xlog` 다음으로 버림, 구독 해제 시 정리(`PulseTest`) | 단위 | C-329 |
| T-SV-536 | (C-331 (2)) WS `xlog` `fields`(배열 또는 쉼표 문자열, ≤ 6), 모르는 이름·7개 이상 `invalid_params`(`XlogDepthTest`) | 단위 | C-331 |
| T-SV-537 | (C-331 (2)) 푸시는 요청한 깊이 열만 `tx_id`와 같은 순서로, 측정 안 된 `cpu_time_ms` −1(`XlogDepthTest`) | 단위 | C-331 |
| T-SV-538 | (C-329 (4)) `pulse` 구독 파라미터: 서로 다른 양의 앱 id 1~12개, 0개·13개·0 이하 `invalid_params`(`XlogDepthTest`) | 단위 | C-329 |
| T-SV-539 | (C-329 (5)) 요약의 `elapsed_ms` 500개 통과·501개 거부(`max-active-items`), 초당 1건 요약은 쿼터 없이 받음(`LimitsCheckerTest`) | 단위 | C-329, SEC-12 |
| T-SV-540 | (C-329 (4)(5)) `ServerHello.features`에 `active_summary`, 실제 `/ws` `pulse`가 연속된 `window_end`로 약 1초 간격 푸시, 건수 합 = 보낸 트랜잭션, 인스턴스 액티브 = 요약(`LiveConsoleIT`) | 통합 | C-329 |
| T-SV-541 | (C-329 (5)) 요약은 저장되지 않음: `series.active` 게이지 행은 전체 스냅샷만, REST `/active` 항목 없음, 요약 뒤 게이지 행 증가 없음(`LiveConsoleIT`) | 통합 | C-329 |
| T-SV-542 | (C-329 (4)) `GET /live/pulse` = 푸시와 같은 건수, 오래된 순, `meta.since`, `seconds`, 13개 앱·`seconds` 0/601 400, 모르는 앱 404(`LiveConsoleIT`) | 통합 | C-329 |
| T-SV-543 | (C-331 (2)) 실제 `/ws` `xlog` 구독의 `fields` 푸시 열(`LiveConsoleIT`) | 통합 | C-331 |
| T-SV-547 | (C-329 (5)·C-330) 서버 설정 변경 스키마의 에이전트 키 두 개: `active.summary-interval-ms` 0 또는 1000~5000, `sampling.profile.normal-max-per-second` 0~10000, 그 밖 거부(`ConfigChangeServiceTest`, 문서 순서는 `AgentKeySchemaDocTest`) | 단위 | C-329, C-330, SEC-23 |
| T-API-370 | (C-331 (2)) `fields` 파싱: 쉼표·반복·대소문자 무시, 모르는 이름 400 `fields` `unsupported_value`(`XlogDepthTest`) | 단위 | C-331 |
| T-API-371 | (C-331 (2)) `GET /xlog?fields=` 요청 열만 `tx_id` 순서로(SQL·외부·CPU·DBC 대기·건수, 가상 스레드 CPU −1)(`LiveConsoleIT`) | 통합 | C-331 |
| T-API-372 | (C-331 (3)) `GET /xlog/groups` service·instance·status·error·trace 묶음, 건수 내림차순, `y`·`y_min`·`y_max` 사각형, `limit`·`truncated`, 음수 `y_min` 400(`LiveConsoleIT`) | 통합 | C-331 |
| T-API-373 | (C-331 (3)) user·ip 묶음은 수집하는 인스턴스가 있을 때만(없으면 400 `group_by` `not_collected`), plain 사용자·full 주소 키(`LiveConsoleIT`) | 통합 | C-331, SEC-138 |
| T-API-374 | (C-332 (1)) `GET /ui/menu`(기본 빈 목록·고정 베타 목록), `PUT /admin/ui/menu` 저장·감사 `UI_MENU_CHANGED`·OPERATOR 403, 숨길 수 없는 id·형식·101개·필드 없음 400과 거부 뒤 값 불변(`LiveConsoleIT`) | 통합 | C-332, SEC-139 |
| T-API-375 | (C-331 (6)) `YRange` 검증: 기본 `elapsed_ms` 0~2^32−1, 6열 대소문자 무시, 모르는 `y` 400 `unsupported_value`, 음수·너무 큰 경계 400 `out_of_range`, `y_max < y_min` 400 `below_y_min`(`YRangeFilterTest`) | 단위 | C-331 |
| T-API-376 | (C-331 (6)) `POST /xlog/summary`의 `y`·`y_min`·`y_max`: 건수·서비스·상태·에러 묶음·p50/p95가 사각형 안 트랜잭션만, CPU 기본 하한 0이 가상 스레드 행 제외, 400 3종(`LiveConsoleIT`) | 통합 | C-331 |
| T-API-377 | (C-331 (6)) `POST /transactions/search` 필터 `y`·`y_min`·`y_max`: 목록·`meta.total`이 사각형 안만, 경과 정렬 유지, CPU −1 제외, 400 2종(`LiveConsoleIT`) | 통합 | C-331 |
| T-SV-548 | (C-331 (6)) 검색 계획: `y` 매개변수 기본값(무제한), 준 때만 적용 필터 이름 `y`, 사각형이 다르면 커서 범위가 다름(대소문자만 다르면 같음)(`YRangeFilterTest`) | 단위 | C-331 |
| T-SEC-137a~b | (SEC-137) 앱 A로 제한된 VIEWER: B만·A와 B·없는 id의 `pulse` 구독 `forbidden`, A 구독 푸시에 B 없음 / `GET /live/pulse`·`GET /xlog/groups`의 B 404, A 200(`LiveConsoleSecurityTest`) | 보안 | SEC-137 |
| T-SEC-138a~b | (SEC-138) 한 앱의 full·masked·off 인스턴스: user 키 = plain 값과 저장된 해시만, ip 키 = full 주소만(마스킹 주소·빈 user_id 없음) / 수집 인스턴스 없는 앱 400 `not_collected`(`LiveConsoleSecurityTest`) | 보안 | SEC-138 |
| T-SEC-139a~b | (SEC-139) VIEWER·OPERATOR·CSRF 없는 ADMIN의 `PUT /admin/ui/menu` 403·감사 행 없음, ADMIN 변경은 행위자·after가 있는 감사 행 / 숨긴 `xlog`·`active` 화면의 API가 VIEWER에게 200(`LiveConsoleSecurityTest`) | 보안 | SEC-139 |

### A.42 XLog y값 관점·드래그 모드·그룹 탭·라이브 다중 앱 패널, 화면 몫 (ADR-0011 C-331, C-329 (2))

설계는 15 §9.3 "y값 관점·드래그 모드·그룹 탭·라이브 다중 앱"과 §7, 14 §4.5 `fields`·`/xlog/groups`. 서버 몫은 A.41. 단위는 Vitest(`ui/src/xlog`, `ui/src/features/xlog`), E2E는 `e2e/specs/xlog-analysis.spec.ts`(스택).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-570 | (C-331 (1)(2)) 관점 7개와 API 이름(`elapsed`→`elapsed_ms`)·개수 관점 판별, 버퍼 추가 열: 처음 쓸 때만 `Int32Array`(−1로 채움), 보낸 열 복사·없는 값·`null`은 −1, 링 슬롯 재사용 때 이전 값·앱 번호가 남지 않음, 선택 사본(`extract`)이 추가 열과 `source`를 복사(`perspective.test.ts`) | 단위 | F-U02, C-331 |
| T-UI-571 | (C-331 (1)) 개수 관점의 축: 선형·로그 모두 정수 눈금만, 자동 상한은 그 열 기준(최소 10), 컨테이너 `data-y-unit=count`·개수 라벨(`perspective.test.ts`, `engine.test.ts`) | 단위 | F-U02, C-331 |
| T-UI-572 | (C-331 (1)) −1 점: 그리지 않음(사각형 수), `onNotMeasured` 개수(응답시간은 0), 범위 안 측정 안 된 점 수, 0부터의 사각형 질의·선택 요약·히트 인덱스에서 빠짐(`perspective.test.ts`, `engine.test.ts`) | 단위 | F-U02, C-331 |
| T-UI-573 | (C-331 (1)) 히트 테스트·사각형 질의·선택 요약이 고른 관점의 값을 씀(SQL 시간 위치에서 점을 찾고 응답시간 위치에서는 못 찾음, 평균은 관점 값)(`perspective.test.ts`) | 단위 | F-U02, C-331 |
| T-UI-574 | (C-331 (4)) 시간 확대: 확대 모드 드래그는 `onZoom`(선택 아님), 키보드 띠도 확대, 클릭은 상세. 스택: 폭 1초 이상 정수 ms, 뒤로·처음으로가 역순 복원, 프리셋은 프리셋(+실시간)으로·절대는 경계로 복원, 최대 20(오래된 것 버림), 범위가 다른 방법으로 바뀌면 더 쓰지 않음, 드래그 모드 기본 select·토글(`engine.test.ts`, `zoomStack.test.ts`) | 단위 | F-U02, C-331 |
| T-UI-575 | (C-331 (3)(5)) 그룹 탭: 요청 = 선택의 시간 띠·XLog 필터·응답시간 `min_ms`/`max_ms`(다른 관점은 `y`·`y_min`·`y_max`, 열린 상한은 안 보냄, 선택 없으면 요청 없음), 표 = 서버 순서·건수·에러·평균·최대·합, 개수 관점은 개수 단위, 행 클릭 = 같은 필드 `eq` 교체(IP `remote_ip`, 에러 `error_class`), 잘림 문구, 400 `group_by`/`not_collected` = 정보 안내(오류 아님, 재요청 없음), 그 밖 오류 = 재시도 있는 오류, 빈 결과, 키·이름 XSS 페이로드가 텍스트, 탭 화살표·Home 키(`XLogGroupsPanel.test.tsx`) | 단위 | F-U02, C-331, SEC-138, SEC-60 |
| T-UI-576 | (C-331) URL: `y` 관점 7개(기본은 안 씀), 모르는 `y`·`scale`·`group`은 기본 + 경고, 옛 `y=log\|lin`은 응답시간 + `scale`(정규형 `scale=log`, `scale`이 우선), `group` 탭 7개(`xlogUrl.test.ts`, `urlState.test.ts` 왕복). 바뀐 기대(설계 변경): `urlState.test.ts` 정규형 왕복이 `y=sql_time_ms&scale=log&group=service`를, `listContext.test.ts`의 `y=log`가 `scale` 로그를 기대 | 단위 | F-U02, C-331 |
| T-UI-577 | (C-329 (2)) 라이브 다중 앱: 앱 중복 제거·최대 12, 컨트롤러 둘이 버퍼 하나를 서로 지우지 않고 채우며 점마다 앱 번호(`source`), 공유 사전, push도 앱 번호, 선택의 앱별 점 수(관점 −1 제외), `liveAnalysisHref`(절대 범위·실시간 끔·`sel`·`y`), 패널이 앱마다 `xlog` 구독 1개와 점 요청 1개(같은 `fields`), 합친 점 수, 앱 색 범례 = 앱 이름 텍스트(`LiveXLogPanel.test.tsx`) | 단위 | F-U02, C-329, SEC-60 |
| T-UI-578 | (C-331 (1)(4)) 도구 줄: 관점 선택·드래그 모드 세그먼트, 확대 뒤 `뒤로`·`처음으로(N단계)`(영·한), 단축키 `m`은 XLog 화면에서만 모드 전환(다른 화면은 무시), 단축키 도움말 표에 `xlogDragMode`(`dragModeShortcut.test.tsx`, `shortcuts.test.ts`. 바뀐 기대: 도움말 표에 행 추가) | 단위 | F-U02, F-U14, C-331 |
| T-UI-579 | (C-331 (2)(6)) 요청: 점 API·`xlog` 토픽에 관점 열만 `fields`(응답시간은 없음, 요청 키가 다름), 점 응답·push의 추가 배열 읽기(−1·`null` = 없음, 길이가 다른 push는 전체 거부), 응답시간 아닌 관점의 선택은 검색 필터·서버 요약 본문에 `y`·`y_min`·`y_max`(시간 띠는 `from`/`to`, `f=` 응답시간 필터는 `min_ms`/`max_ms` 유지, 뒤집힌 사각형은 요청 없음)(`xlogUrl.test.ts`) | 단위 | F-U02, C-331 |
| T-E2E-xlog-30 | (C-331 (1)(2)(6), 스택) SQL 시간 관점: URL `y=sql_time_ms`, 점 요청 `fields=sql_time_ms`, 캔버스 `data-y-field`, "측정 안 됨" 수 = 같은 창 점 API의 −1·`null` 수, 점 수 불변, 드래그 → 검색 요청 필터 `y`·`y_min`·`y_max` = `sel`(`min_ms` 없음)·목록 행 수 = 같은 본문의 검색 API, 응답시간으로 돌리면 `y` 없음 | E2E | F-U02, C-331 |
| T-E2E-xlog-31 | (C-331 (3)(5), 스택) 드래그 → 서비스 탭: URL `group=service`, 행(키·건수) = 같은 질문의 `GET /xlog/groups`, 첫 행 클릭 → `f.service` = 그 키, 트랜잭션 탭, `sel` 유지 | E2E | F-U02, C-331, SEC-138 |
| T-E2E-xlog-32 | (C-331 (4), 스택) `m` → 확대 모드, 가운데 절반 드래그 → 좁은 절대 범위·`sel` 없음, `뒤로` → 원래 범위·확대 버튼 사라짐, 영역 선택으로 돌리면 드래그가 다시 `sel` | E2E | F-U02, C-331 |

### A.43 실시간 관제 화면·메뉴 표시, 화면 몫 (ADR-0011 C-329 (1)(2)(3)·C-332 UI, SEC-139 UI 몫)

설계는 15 §9.24(실시간 관제), §3.1(`/` → `/live`), §3.3(메뉴 표시 설정·Beta 배지·관리 카드), §3.4(상황판 목록). 서버 몫은 A.41, 실시간 XLog 패널은 A.42(T-UI-577). 단위는 Vitest(`ui/src/features/live`, `ui/src/routes`, `ui/src/state/liveUrlState.test.ts`, `ui/src/features/admin/config/MenuVisibilityCard.test.tsx`), E2E는 `e2e/specs/live.spec.ts`(스택). 바뀐 기대(설계 변경 C-329 (1)): `router.test.tsx`·`shell.test.tsx` T-SEC-64·`auth.test.tsx` T-SEC-41의 시작 화면 `/overview` → `/live`, `shell.test.tsx`·`areas.test.tsx` T-UI-150·155·520의 "전체 현황 영역은 항목 하나라 머리 없음"(이제 머리 있는 묶음, 첫 포커스는 그 머리), 상황판 지원 목록에 `live`, `routes.ts`·XSS 순회 계획에 `/live`, `roles.spec.ts` 메뉴 표에 `live`, `auth.spec.ts` T-E2E-043·040a와 `required/overview.yaml` 2.10-1의 시작 화면, `timerange.spec.ts`는 APM 화면에서 전체 현황 영역 머리를 먼저 펼침.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-550 | (C-329 (4)) 펄스 링: 초마다 창 하나·시간순, 같은 초는 새 사본, 최신 600초, REST 채움과 그 뒤 푸시 합치기(중복 초 없음), 푸시·REST 창 검사(배열 상한, 깨진 창은 통째로 버림, `active` null 수용)(`pulseModel.test.ts`) | 단위 | C-329 |
| T-UI-551 | (C-329 (4)) 빠진 초·앱 행 없는 초는 틈(null), 푸시가 멈추면 오른쪽 끝이 브라우저 시계로 진행(1초 여유)(`pulseModel.test.ts`) | 단위 | C-329 |
| T-UI-552 | (C-329 (2)) 선 4개: 앱별(고른 순서) 또는 합계 하나, 합계는 고른 앱만·평균은 건수 가중·건수 0이면 틈, `active` null은 틈이고 합에서 빠짐(`pulseModel.test.ts`) | 단위 | C-329 |
| T-UI-553 | (C-329 (2)) 이퀄라이저: 경과 시간마다 뷰어 임계 구간, 목록 밖 실행 중은 첫 구간, `active_truncated` + 최단 ≥ 첫 임계면 추정(`~`), `active`보다 긴 목록은 `active`만, `active` null은 모름(구간 없음), 최신 창에서 앱 순서·인스턴스 순서 막대(`pulseModel.test.ts`) | 단위 | C-329 |
| T-UI-554 | (C-329 (2)(4)) 30초 평균(그 인스턴스가 있는 창만, null 제외), 눈금 5 단위(최소 5), 상태 순서(나쁜 것 먼저), 새 창 없이 10초 넘으면 지연 배지(`pulseModel.test.ts`) | 단위 | C-329 |
| T-UI-555 | (C-329 (1)) URL `apps`: 순서 유지·중복 제거·양의 정수, 형식 오류·13개 이상·키 반복은 유효 id만 남기고 복원 안내, 쓰기 왕복(`liveUrlState.test.ts`) | 단위 | C-329, F-U14 |
| T-UI-556 | (C-329 (1)) 기본 선택: 볼 수 있는 앱을 최근 TPS(같으면 이름) 순 앞 12개와 잘림 표시, 고른 순서 유지·볼 수 없는 id 제외와 보고(`liveUrlState.test.ts`) | 단위 | C-329, SEC-137 |
| T-UI-557 | (C-329 (1)(2)(4)) 화면 전체(라우터·URL·전송, HTTP 스텁·가짜 소켓): `GET /live/pulse?app=3&app=1&seconds=600` 채움, `pulse` 구독 `{apps:[3,1]}`, 인스턴스마다 막대·구간·30초 평균선, 실시간 XLog `data-apps` = 고른 앱 전부, 푸시가 막대를 바꾸고 틀린 푸시는 무시, 앱별·합계 선과 점 색이 URL(`lines`·`color`), `apps` 키의 볼 수 없는 앱 안내(`LivePage.test.tsx`) | 단위 | C-329 |
| T-UI-558 | (C-329 (3)) 테마 선호 "시스템"이면 열려 있는 동안 `data-theme=dark`, 다른 화면에서 밝음으로, 고른 밝음은 그대로(`LivePage.test.tsx`) | 단위 | C-329, C-324 |
| T-UI-559 | (C-329 (3)) `?kiosk=1`이면 셸(메뉴) 없이 같은 격자(`LivePage.test.tsx`) | 단위 | C-329, F-U21 |
| T-UI-560 | (C-329 (2)) 빈 상태 카드와 다음 행동: 앱 없음(관리자 "등록" → `/admin/apps`, 조회자는 요청 안내·단추 없음), 에이전트 없음(설치 안내)(`LivePage.test.tsx`) | 단위 | C-329 |
| T-UI-561 | (C-329 (2)) 막대 → 그 인스턴스 실행 중 드로어(`role=dialog`, `GET /apps/:id/active` 결과를 인스턴스로 거른 행, 경과 내림차순), Esc로 닫고 막대로 포커스 복귀(`LivePage.test.tsx`) | 단위 | C-329 |
| T-UI-562 | (C-332 (1)(2)) 메뉴 규칙: 전체 현황·관리 영역과 실시간 관제·전체 현황·관리 화면은 숨기지 않음, 숨긴 화면·숨긴 영역의 화면 전부 제외, 설정을 읽기 전에는 아무것도 숨기지 않음, Beta = 레지스트리(네트워크·SLO) ∪ 서버 목록, 관리 카드용 영역·화면 목록(고정 표시), 저장 본문은 숨길 수 있는 이름만 정렬·중복 제거(`menuVisibility.test.ts`) | 단위 | C-332, SEC-139 |
| T-UI-563 | (C-332 (1)(2)) 앱 전체: 숨긴 영역·화면이 좌측 메뉴에서 빠지고 고정 항목은 남음, `GET /ui/menu`는 세션에 한 번, 읽기 실패면 전체 메뉴, Beta 배지(레지스트리·서버 목록)(`menuHiding.test.tsx`) | 단위 | C-332, SEC-139 |
| T-UI-564 | (C-329, SEC-60) 앱·인스턴스 이름의 XSS 페이로드가 상태 띠·막대에 텍스트로만, 주입 요소 0·실행 0(`LivePage.test.tsx`) | 단위 | C-329, SEC-60 |
| T-UI-565 | (C-332 (1)) 관리 카드: 현재 설정으로 체크, 숨긴 영역의 화면은 비활성 + 안내, 고정 영역·화면은 체크된 채 비활성 + "Always shown", 바꾼 것 없으면 저장 비활성, 저장 = `PUT /admin/ui/menu` 본문(정렬, 숨길 수 있는 것만) 뒤 메뉴 다시 읽기(`MenuVisibilityCard.test.tsx`) | 단위 | C-332, SEC-139 |
| T-UI-566 | (C-332 (1), SEC-139) 메뉴에서 숨긴 화면도 주소로 열리고(금지 아님) 제목 위 안내 한 줄, 보이는 화면에는 없음(`menuHiding.test.tsx`) | 단위 | C-332, SEC-139 |
| T-UI-567 | (C-329 (1)) 전체 현황 영역의 첫 항목이 실시간 관제(전체 현황 앞), 상황판 지원(`menuVisibility.test.ts`, `menuHiding.test.tsx`) | 단위 | C-329 |
| T-UI-568 | (C-329 (1)) `/` → `/live`(전역 쿼리 키 유지), 로그아웃 상태는 `/login?next=%2Flive`(`router.test.tsx`) | 단위 | C-329, F-U14 |
| T-UI-569 | (C-332 (1)) 관리 카드 거부: 이름별 상세는 그 상자 옆, 서버의 목록 단위 400(`hidden_screens` `not_hideable` 등)은 버튼 아래 문장(코드 원문 없음), 상세 대응 규칙(인덱스·이름·나머지), 그 밖 실패는 오류 상자이고 고친 내용 유지(`MenuVisibilityCard.test.tsx`) | 단위 | C-332 |
| T-E2E-live-1 | (C-329 (1)(2), 스택) `/` → `/live`, 1366×768 페이지 스크롤 없음, 채움 요청의 앱 = 전체 현황 응답의 TPS 순 앞 12 = `pulse` 구독 = 상태 띠 = 실시간 XLog 앱, 선 4개 | E2E | F-U17, C-329 |
| T-E2E-live-2 | (C-329 (2)(4), 스택·WS 스텁) 푸시한 창의 막대 구간(9.5·4·2·0.2초 → 1,1,1,1)과 건수, 10초 넘게 푸시가 없으면 지연 배지 | E2E | C-329 |
| T-E2E-live-3 | (C-329 (4), 스택·실서버 WS) 실제 `pulse` 푸시가 UI 파서를 통과하고 `window_end`가 1초 이상씩 나아감, 고른 앱만 | E2E | C-329, SEC-137 |
| T-E2E-live-4 | (C-329 (2), 스택) 막대 → 드로어(`role=dialog`, 인스턴스, 액티브 화면 링크), Esc → 닫힘·막대 포커스 | E2E | C-329 |
| T-E2E-live-5 | (C-329 (3), 스택) 1920×1080 `?kiosk=1`: 벽 배치, 상단 바·메뉴 없음, 페이지 스크롤 없음 | E2E | C-329, F-U21 |
| T-E2E-live-6 | (C-329 (3), 스택) 컨텍스트 밝음 + 선호 "시스템": `/live`는 `data-theme=dark`, `/overview`는 밝음 | E2E | C-329 |
| T-E2E-live-7 | (C-332, 스택) 관리자 API로 `logs` 영역·`alerts` 화면 숨김(숨길 수 없는 `live`는 400) → 메뉴에서 빠짐, `/alerts`는 안내와 함께 열림, 네트워크 Beta 배지, 끝나면 원래 설정 | E2E | C-332, SEC-139 |
| T-E2E-live-8 | (C-329 (1), 스택) `apps` 키의 앱 = 채움 요청 = 구독(순서 유지), `lines=total`이 다시 읽어도 유지 | E2E | C-329, F-U14 |

### A.44 호스트 에이전트·OTLP 수신·nginx (ADR-0011 C-336·C-339·C-341, SEC-142·143, `docs/27` 2.2·2.3·3.3)

설계는 `docs/27` 3.3(호스트 에이전트 = 업스트림 otelcol-contrib 0.166.0 + Argos 설정·`deploy/host-agent/install.sh`, 수집 포트 OTLP `MetricsService/Export`, 호스트 토큰, 서버 계산 `host_agent_up`·`nginx_up`). 통합 시험 `hostagent.HostAgentIntakeIT`(실제 PostgreSQL·ClickHouse·TLS 수집 포트, 시험 시계)와 `hostagent.HostAgentCollectorE2eIT`(다이제스트 고정 otelcol-contrib 컨테이너, 실시간 75초 판정, `@Tag("slow")`)는 `./gradlew :server:integrationTest --tests 'io.argos.server.hostagent.*'`, 셸 시험은 `bash deploy/compose/test/host-agent-install.test.sh`(Docker, `run-all.sh` 포함).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-671 | CPU: 상태별 누적 초의 차이로 `host_cpu_utilization`(100 − idle)·`host_cpu_state_percent`, 첫 보고는 점 없음(`HostMetricsConverterTest`) | 단위 | C-336 |
| T-SV-672 | 부하·메모리·스왑: `host_load_5m_per_cpu` = load_5m / 논리 CPU, `host_memory_utilization` = (limit − available) / limit × 100, 스왑 비율, limit 없는 보고(`HostMetricsConverterTest`) | 단위 | C-336 |
| T-SV-673 | 파일시스템(`mountpoint`·`fs_device`·`fstype` 라벨, 크기 = used + free + reserved, inode 비율)·디스크(`disk_device`, 바이트·횟수·busy %)·네트워크(`net_interface`, lo 제외, 오류·드롭 `direction`) 카운터 증가량, 리셋·순서 뒤바뀐 점·미래 시각·모르는 지표는 점 없음, `device`·`interface` 라벨 없음(`HostMetricsConverterTest`) | 단위 | C-336 |
| T-SV-674 | 감시 프로세스: 이름별 개수·CPU %·RSS 합, 보고에 없는 감시 이름은 35초 뒤 0, 명령줄·인자·소유자·pid·실행 경로 센티널이 어떤 점·라벨에도 없음(`HostMetricsConverterTest`) | 단위 | C-336, SEC-143 |
| T-SV-675 | nginx: 연결 게이지 4종, 요청·accepted·handled 증가량, `nginx_connections_dropped` = accepted 증가 − handled 증가, 형식이 틀린 `argos.nginx` 라벨 무시(`HostMetricsConverterTest`) | 단위 | C-336 |
| T-SV-676a~d | (분할) 설정 생성기: 클래스패스 템플릿 = `deploy/host-agent/config.yaml.tmpl` / `deploy/host-agent/test/cases.tsv`의 사례마다 Java 렌더 = 골든 파일(= `install.sh --print-config`) / 템플릿 규칙(`#@IF`·`#@IFNOT`·`#@EACH`·변수 우선순위·모르는 이름 유지·끝 빈 줄) / 옵션 검증(서버·env·CA 경로·TLS 이름·프로세스 이름과 정규식, `$$`·`${` 금지, 프로세스 ≤ 50, nginx ≤ 8·루프백 http만·같은 host:port 중복 거부, 오류 문구에 값 없음)(`HostAgentConfigRendererTest`) | 단위 | C-336 |
| T-SV-677a~e | (분할) 템플릿: `host_down`(avg < 1, critical, 1m·1m, 장애 선언) / 자원 템플릿 7종의 지표·임계값·group-by / `host_process_missing`(max < 1, host·process) / `nginx_down`·`nginx_dropped_connections` / V049 억제 규칙의 대상 목록 + V051이 더한 `nginx_5xx_rate` = HostTemplates 키(host_down 제외) + ec2 5종, `equal` host(`HostTemplatesTest`, C-340으로 V051 포함) | 단위 | C-336 |
| T-SV-678a~c | (분할) 별칭 해석: EC2 통합이 먼저 만든 엔터티(사설 DNS 이름, `ec2:<id>` 별칭)가 있으면 이름이 다른 호스트 에이전트 보고는 합쳐지지 않고 자기 호스트 이름 엔터티에 태그 `ec2_instance_id`, 별칭 없음, EC2 엔터티는 이름(Name 태그)·별칭 유지, Hello는 호스트 이름 엔터티에 `runs_on`(C-339 (2)로 바뀜) / 호스트 에이전트가 먼저면 EC2 별칭이 호스트 이름 엔터티로, Hello도 같음, env는 에이전트 `--env` / Java 에이전트가 먼저면 같은 엔터티를 다시 씀(`HostAliasTest`) | 단위 | C-336 |
| T-SV-679a~b | (분할) 호스트 토큰 형식(`argos_h_` + 43자, 앱 토큰 형식 아님, 16자 표시 접두사, 그 밖 마스킹) / `authorization: Bearer` 파싱(`HostTokensTest`) | 단위 | C-336, SEC-142 |
| T-SV-685a~c | (분할) 실서버 OTLP 수신: 엔터티·시리즈·CPU 값·호스트 목록 행(up·env·출처·os 태그 = 배포판 이름·버전 `Rocky Linux 9.4`, uname·코드명 없음, C-341 (5)) / 상세(CPU 수·메모리·파일시스템·프로세스), 모르는 id 404·잘못된 id 400 / `ec2:<host.id>` 별칭과 cloud 태그, 태그 필터(`HostAgentIntakeIT`) | 통합 | C-336 |
| T-SV-687a~b | (분할) 호스트당 요청 속도(10초 창 50) 초과분은 부분 성공(`rejected_data_points`)으로 거부, 같은 토큰의 다른 호스트는 정상 / 토큰당 새 호스트 분당 60(61번째 거부, 시험 시계 61초씩), 토큰당 호스트 1,000 다음 호스트의 점은 부분 성공으로 거부, 퇴역으로 빈 자리에 새 호스트, 가득 찬 토큰으로 퇴역 호스트 복귀 거부(C-339 (3), `HostAgentIntakeIT`) | 통합 | C-336, C-339, SEC-142 |
| T-SV-688a~b | (분할) 관리 API: 토큰 발급(원문 1회·no-store·접두사)·목록·폐기, 호스트 에이전트 목록(버전·os·up·nginx), 설정 생성기(install 명령·토큰 없음·원격 nginx URL 400), OPERATOR 403 / 퇴역 → `host_agent_up` 더 쓰지 않음·상태 retired, 다른 토큰의 보고는 거부되고 retired 유지, 묶인 토큰으로 다시 보고하면 active(C-339 (2), `HostAgentIntakeIT`) | 통합 | C-336, C-339 |
| T-SV-689a | (분할) `host_agent_up` 1 → 보고 없이 60초 지나면 0(시험 시계 + 틱), `nginx_up` 점 있는 끝점 1·설정됐는데 점 없는 끝점 첫 수집 뒤 0(`HostAgentIntakeIT`) | 통합 | C-336 |
| T-SV-690a | (분할) 다이제스트 고정 otelcol-contrib 0.166.0이 서버 생성 설정으로 TLS·호스트 토큰 보고 → 호스트 에이전트 목록 up·버전, `host_*` 시리즈·감시 프로세스, 컨테이너 정지 후 `host_agent_up` 0이 75초 안(실시간, `[c336-e2e]` 줄)(`HostAgentCollectorE2eIT`) | 통합 | C-336 |
| T-SV-695 | `install.sh`: 골든 설정 = `--print-config`(Rocky 9 bash·gawk, Ubuntu dash·mawk, Alpine BusyBox), 옵션 오류 종료 2(원격·https nginx, `$$`·`${`, 줄바꿈 값, 51개 프로세스, 9개 nginx), 고정 SHA-256 아닌 패키지 거부, root 아님 거부, 앱 토큰 거부, 시험 대역(systemctl·rpm·otelcol-contrib)으로 설치: 토큰 0600 환경 파일·출력에 없음, 설정 0640, 유닛(MemoryMax·Restart·사용자·`--process` 때만 능력), 재실행 같은 설정, 검증 실패 설치 실패, tar.gz 경로, `--uninstall` 전부 제거(`deploy/compose/test/host-agent-install.test.sh`) | 셸 | C-336, SEC-142, SEC-143 |
| T-SV-700 | (C-339 (1)) 폐기한 호스트 토큰으로 한 연결에서 4개 파이프라인 × 10회 보고 → 40회 모두 `UNAUTHENTICATED`(`RESOURCE_EXHAUSTED` 없음), OTLP·Java 주소 차단 없음, 같은 gRPC 연결의 Java FakeAgent 적재·새 세션 수락, 그 토큰의 `AGENT_AUTH_FAILED` 감사 1행(원문 없음)(`HostAgentTrustIT`) | 통합 | C-339, SEC-142 |
| T-SV-701 | (C-339 (1)) 모르는 호스트 토큰 20회 → 그 주소 OTLP 차단(21번째부터·유효 토큰도 `RESOURCE_EXHAUSTED`), Java 제한기는 차단 아님, 같은 연결 Java 세션 적재·새 세션 수락, `block-minutes` 뒤 OTLP 다시 수락(`HostAgentTrustIT`) | 통합 | C-339, SEC-142 |
| T-SV-702 | 폐기·만료 토큰 실패 100회는 주소를 막지 않음, 모르는 토큰 20회는 OTLP 계수기에서 차단·감사 이벤트 20·차단 1, 다른 주소 무관, 10분 뒤 풀림(`HostAuthFailuresTest`) | 단위 | C-339, SEC-142 |
| T-SV-703 | 수신 감사 시간당 1행: 토큰별 `AGENT_AUTH_FAILED`, 호스트·제시 토큰별 `HOST_AGENT_BINDING_REFUSED`, 59분 안 재발 없음·60분 뒤 다시(`HostAuthFailuresTest`) | 단위 | C-339 |
| T-SV-704 | (C-339 (2)) 토큰 A에 묶인 호스트를 토큰 B로 3회 보고 → 부분 성공 거부(`host_bound_to_other_token`), `HOST_AGENT_BINDING_REFUSED` 1행(행위자 B 접두사, 묶인 토큰 id, 원문 없음), 목록의 `token_id`·`bound_at`(`HostAgentIntakeIT`) | 통합 | C-339, SEC-142 |
| T-SV-705 | (C-339 (2)) 다시 묶기 API: OPERATOR 403, 모르는 호스트 404, 형식 오류 400, 없는 토큰 400 `not_found`, 폐기 토큰 400 `not_active`, 풀기 → 다음 토큰 B 보고가 묶음·A 거부, 토큰 지정 묶기 → A 수락·B 거부, `HOST_AGENT_REBOUND` 2행(`unbound`·접두사), 감사에 토큰 원문 없음(`HostAgentIntakeIT`) | 통합 | C-339, SEC-142 |
| T-SV-706 | 추적기: 첫 토큰에 묶임·다른 토큰 거부(다른 이름으로 풀린 같은 엔터티도), 쓰기는 호출자가 아니라 쓰기 스레드(`flush`)에서 배치, 묶인 토큰·시각 저장, 팀 리스너 1회, 퇴역 호스트는 묶인 토큰으로만 복귀(`HostAgentTrackerBindingTest`) | 단위 | C-339 |
| T-SV-707 | 추적기 토큰 상한: 분당 새 호스트(토큰별), 토큰당 active 호스트, 퇴역이 자리를 비움, 가득 찬 토큰으로 퇴역 복귀 거부·묶음을 푼 다른 토큰 호스트의 보고 거부(`HostAgentTrackerBindingTest`) | 단위 | C-339 |
| T-SV-708 | 다른 호스트가 가진 EC2 인스턴스 id를 보고한 호스트는 병합되지 않고 자기 엔터티·`ec2_instance_id`, 첫 호스트는 별칭·`aws_instance_id` 유지(`HostAliasTest`) | 단위 | C-339 |
| T-SV-709 | 추적기 다시 묶기: 풀기 → 다음 토큰이 묶고 팀 리스너, 토큰 지정 → 바로 묶음, 즉시 저장(`bind`)·`HOST_AGENT_REBOUND`, 모르는 호스트 빈 결과(`HostAgentTrackerBindingTest`) | 단위 | C-339 |
| T-SV-710 | 토큰별 점 예산: 1분치 용량, 초당 비율로 채움, 토큰별, 오래 쉬어도 1분치까지, 시계가 뒤로 가면 채움 없음(`HostIntakeLimitsTest`) | 단위 | C-339 |
| T-SV-711 | 라벨 값 128자 초과 점·한 보고의 파일시스템·디스크·인터페이스 65번째 값부터의 점은 버리고 따로 셈(같은 값의 다른 지표는 새 값 아님)(`HostIntakeLimitsTest`) | 단위 | C-339 |
| T-SV-712 | 메트릭 저장 출처 몫: `host_`·`nginx_`는 전체의 절반까지(`cap_origin`)·호스트당 상한(`cap_origin_entity`), 호스트 엔터티의 다른 출처 시리즈는 세지 않음, DB 출처는 나머지 절반, 출처 이름(`MetricOrigins`)(`SeriesRegistryTest`) | 단위 | C-339 |
| T-SV-713 | (C-339 (3)) 실서버, 저장 전체 상한 4,000(개발 키 `argos.testing.metric-series-total`): 한 토큰의 호스트 300대(분당 60, 시험 시계)가 호스트 에이전트 시리즈 ≤ 2,000, `cap_origin` 드롭 > 0, `cap_total` 0, DB·Kafka 시리즈 100개 모두 수락(`HostAgentLimitsIT`) | 통합 | C-339, SEC-142 |
| T-SV-714 | `os` 태그: `<PRETTY_NAME> (<uname -a>)`에서 uname·코드명을 뺀 배포판 이름·버전(Rocky·Ubuntu·Amazon Linux·Debian), uname뿐이면 커널 이름·릴리스(호스트 이름 없음), 없으면 `os.type`, 128자(`HostIntakeLimitsTest`) | 단위 | C-341 |
| T-SV-715 | 추적기 쓰기 실패 → 다음 `flush`에 다시, 팀 리스너는 묶음이 저장된 뒤에만(`HostAgentTrackerBindingTest`) | 단위 | C-339 |
| T-SV-716 | 기본 상한: 호스트 에이전트 몫 = 전체 × 0.5, 호스트당 500, 시험 전체 상한도 같은 비율(`SeriesRegistryTest`) | 단위 | C-339 |
| T-SV-717 | (C-339 (5)) 호스트 토큰 기본 만료 365일, `no_expiry` 무기한, 둘 다 400 `conflict`, 0·3651일 400, 만료 게이지 `argos_agent_token_expiry_seconds{token_prefix}`에 호스트 토큰(`HostAgentIntakeIT`) | 통합 | C-339, SEC-142 |
| T-SV-720 | (C-341 (1)) 팀을 고른 호스트 토큰: 목록에 팀, 발급 감사에 팀, 없는 팀 400 `not_found`, 그 토큰에 묶인 호스트가 팀을 받음(`team_entities`), 팀원 `/hosts/:id` 200·외부인 404, `host_down` 템플릿 규칙의 장애가 라우팅 정책 없이 그 팀(`incident_teams`)·그 호스트, 팀원 장애 열람(`HostAgentTrustIT`) | 통합 | C-341, C-337 |
| T-SV-721 | (C-341 (1)) 팀 엔터티 API `kind=host`: 목록·교체(팀원이 그 호스트를 봄), DB id는 `not_host`, 호스트 id를 DB 목록에 `not_database`, 모르는 kind 400, DB 목록 교체가 호스트를 지우지 않음, 감사 `TEAM_ENTITIES_CHANGED`(kind), OPERATOR 403(`HostAgentTrustIT`) | 통합 | C-341 |
| T-SV-722 | (C-339 (5)) `install.sh --process`는 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH` 경고 1줄, `--process` 없으면 경고 없음(`deploy/compose/test/host-agent-install.test.sh`) | 셸 | C-339, SEC-143 |
| T-SEC-142a~c | (분할) (SEC-142) 실서버 TLS 수집 포트: 토큰 없음·앱 토큰·모르는·형식 오류 호스트 토큰 `UNAUTHENTICATED`, 아무것도 저장 안 함 / 토큰 목록에 원문·해시 없음, 폐기 후 5초 안 거부, 감사 `HOST_TOKEN_ISSUED`·`HOST_TOKEN_REVOKED` / 20,001점·압축 해제 4 MiB 초과(gzip 폭탄) 요청 `RESOURCE_EXHAUSTED`, 그 뒤 다른 요청 정상(`HostAgentIntakeIT`) | 통합 | SEC-142 |
| T-SEC-143a | (분할) (SEC-143) 명령줄·인자·소유자·실행 경로에 시드 센티널을 넣은 보고 뒤 PG 전 테이블·CH 문자열 열·서버 로그에 센티널 0(`HostAgentIntakeIT`) | 통합 | SEC-143 |

### A.44a 호스트 로그 (ADR-0011 C-340, C-341 (5), SEC-142·143, `docs/27` 3.3.9.7·3.3.10, `docs/23` 8장)

설치 옵션·설정(셸·골든), 서버 OTLP 로그 수신·변환·nginx 파싱·로그 기반 지표·템플릿, 조회 API 범위, 실서버 통합(`HostLogsIT`: 실제 PostgreSQL·ClickHouse, 가짜 호스트 에이전트 = OTLP/gRPC TLS 클라이언트). 실제 otelcol 컨테이너 종단(서버 중단 중 유실 0)은 아직 없다(메모리).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-750 | 로그 옵션: `--log <glob>[=<source>]`마다 `file_log` 수신기(디스크 오프셋, Java 스택 멀티라인 `recombine`(FIX2: `preserve_leading_whitespaces`, 수신기 `multiline` 없음, `--log` 수신기마다 하나, nginx 수신기에는 없음), source), nginx 접근·오류·저널 수신기, 로그 전용 내보내기(디스크 큐 1 GiB, 재시도 무기한), 검증(절대 경로, `/proc`·`/sys`·`/dev`·`/run`·에이전트 디렉터리 금지, 예약 source, `--log` ≤ 20·nginx ≤ 8·유닛 ≤ 50, 중복 거부, 오류 문구에 값 없음)(`HostAgentConfigRendererTest`) | 단위 | C-340 |
| T-SV-751 | (C-341 (5)) 템플릿이 0.166.0 이름(`host_metrics`·`resource_detection`·`file_log`)을 쓰고 파일시스템 수집이 읽기 전용 이미지(`iso9660`·`udf`·`squashfs`·`erofs`·`cramfs`)를 건너뜀(`HostAgentConfigRendererTest`) | 단위 | C-341 |
| T-SV-752 | `install.sh` 로그 옵션: 렌더 = 골든(`logs`·`journal`), 검증 오류(종료 2)와 문구, 파일 합 500 상한, 맞는 파일 없음 WARN, `CAP_DAC_READ_SEARCH` 경고 1줄·0700 상태 디렉터리·`systemd-journal` 보조 그룹, `--uninstall`이 상태 디렉터리 삭제(Rocky·Alpine 컨테이너, `deploy/compose/test/host-agent-install.test.sh`) | 셸 | C-340, SEC-143 |
| T-SV-753 | nginx 확장 접근 줄: 메서드·경로·상태·상태 등급·바이트·리퍼러·UA·요청·업스트림 시간·업스트림 주소·상태·요청 길이·XFF, 시각 = `$time_local`, 5xx ERROR(`NginxLogParsersTest`) | 단위 | C-340 |
| T-SV-753a | combined·패키지 `main`(XFF)·끝이 맨 `$request_time`인 형식을 읽고 다른 줄은 접근 줄 아님(`NginxLogParsersTest`) | 단위 | C-340 |
| T-SV-753b | 길고 악의적인 줄은 거부하거나 선형 시간(16 KiB, 역추적 없음)(`NginxLogParsersTest`) | 단위 | C-340 |
| T-SV-754 | 접근 줄 개인정보: masked면 클라이언트·XFF·업스트림 주소 마지막 옥텟 0(IPv6 48비트만), off면 `<ip>`, remote user와 질의 값은 메시지·속성 어디에도 없음(`NginxLogParsersTest`) | 단위 | C-340, SEC-143 |
| T-SV-754a | 주소 마스킹이 포트·괄호를 지키고 IPv4 매핑 IPv6를 읽고 이름은 그대로, 질의 값 마스킹·키 유지·조각 버림(`NginxLogParsersTest`) | 단위 | C-340, SEC-143 |
| T-SV-755 | nginx 오류 줄: 심각도 → 수준, 업스트림 실패 원인, 클라이언트(IP 모드)·server·요청 경로·업스트림(질의 값 없음)(`NginxLogParsersTest`) | 단위 | C-340 |
| T-SV-756 | 파일 항목: source·파일 경로 유지, 여러 줄 Java 스택은 한 줄(첫 줄 메시지·나머지 스택·예외 클래스·ERROR), 수준은 severity → 수준 낱말 → INFO, 시각은 레코드 → 관측 시각(`HostLogConverterTest`) | 단위 | C-340 |
| T-SV-756a | 빈 레코드는 줄 아님, 메시지 8 KiB·스택 16 KiB 자르기(truncated), trace·span id 유지(`HostLogConverterTest`) | 단위 | C-340 |
| T-SV-878 | 수집기가 합친 Java 항목(FIX2): logback(`Suppressed:`·`... 2 more`·`Caused by:`·`common frames omitted`)·log4j2(`~[shop.jar:?]`)·메시지 없는 `java.lang.StackOverflowError`·Spring Boot·`Exception in thread "x" ...` → 첫 줄 메시지·나머지 스택·예외 클래스(접두어 없는 `java.lang.Exception`·`java.lang.Error`도)·수준(WARN 줄은 WARN, 수준 낱말 없는 줄 + 스택은 ERROR), 산문 줄 "java.lang.Exception thrown somewhere"는 클래스·스택 없음(`HostLogConverterTest`) | 단위 | C-340 |
| T-SV-757 | (SEC-143) 저널 항목은 `MESSAGE`·`PRIORITY`·`SYSLOG_IDENTIFIER`·`_SYSTEMD_UNIT`만 읽음(PRIORITY 0~3 ERROR·4 WARN, logger = 식별자), 명령줄·사용자·pid 등은 버림(`HostLogConverterTest`) | 단위 | C-340, SEC-143 |
| T-SV-758 | nginx 레코드는 파싱한 줄(못 읽으면 원문 줄)이 되고 로그 지표에 들어감(`HostLogConverterTest`) | 단위 | C-340 |
| T-SV-759 | 호스트·줄 시각 10초 칸마다 `nginx_http_requests{status_class}`(counter, 단위 1)·`nginx_request_time{stat=avg,p95,max}`(gauge ms)·`nginx_http_5xx_percent`, 칸은 시작 15초 뒤에 쓰고 나머지는 멈출 때(`NginxLogMetricsTest`) | 단위 | C-340 |
| T-SV-759a | 23시간보다 오래되거나 1분보다 미래인 줄은 세지 않음, 다시 온 칸은 다시 열림, 열린 칸 최대 2만·넘친 것은 셈(`NginxLogMetricsTest`) | 단위 | C-340 |
| T-SV-759b | 5xx 비율 게이지는 응답 10건 이상인 칸만 씀, 그보다 한가한 칸도 요청 카운터·시간은 씀(`NginxLogMetricsTest`) | 단위 | C-340 |
| T-SV-760 | 개인정보 삭제의 logs 조건이 호스트 줄 속성까지: user_id는 속성 값 전체, 주소는 `network.client.ip`를 주소로 비교(IPv6 줄인 표기 포함)·속성 값 안 부분 문자열, 원문·마스킹 형태(`DeletionQueriesTest`, 실제 ClickHouse 행 수 `HostLogsIT`) | 단위·통합 | C-340, SEC-33 |
| T-SV-761 | `nginx_5xx_rate`: 호스트별 `nginx_http_5xx_percent` 5분 평균 ≥ 5%가 5분, warning만, 장애 없음(`HostTemplatesTest`) | 단위 | C-340 |
| T-SV-762 | 호스트 줄은 엔터티·source·file·속성(값 마스킹)과 함께 쓰이고 앱 할당량을 쓰지 않으며 `hasRoom`이 큐 여유를 알려 줌(`LogIngestServiceTest`) | 단위 | C-340 |
| T-SV-763 | 로그 예산: 줄·바이트 1분치, 초당 비율로 채움, 전부 아니면 전무, 키별, 거부된 요청이 가져간 것은 돌려줌, 영원히 안 맞는 요청 판정(`HostLogIntakeTest`) | 단위 | C-340, SEC-142 |
| T-SV-764 | 예산·큐 거부는 `RESOURCE_EXHAUSTED` + `RetryInfo`(수집기가 재시도·디스크 큐 유지), 너무 큰 요청은 `RetryInfo` 없음(`HostLogIntakeTest`) | 단위 | C-340, SEC-142 |
| T-SV-765 | `/logs` 범위: `app_id`·`host_entity_id` 필터가 없으면 보는 앱·호스트 전부, 있으면 그중 보는 것만(보지 않는 값은 아무것도 고르지 않음), 전부 보는 사용자는 좁히지 않음(`LogsServiceTest`) | 단위 | C-340 |
| T-SV-765a | source 이름 검증(소문자, 32자, 20개)(`LogsServiceTest`) | 단위 | C-340 |
| T-SV-766 | 실서버: 호스트 토큰 OTLP 로그(파일 + 스택, nginx 접근·오류, 저널) → `logs` 행(엔터티·source·file·속성, `app_id` 0)·`/logs` 검색·필터(source·file·q)·히스토그램·패싯·CSV에 호스트 이름, nginx 접근 줄 → 호스트의 `nginx_http_requests`·`nginx_request_time`, 10초 10줄(503 1건)인 둘째 호스트만 `nginx_http_5xx_percent` 10(`HostLogsIT`) | 통합 | C-340 |
| T-SV-767 | (SEC-143) 시드 센티널(이메일·비밀번호·Bearer·카드·remote user·질의·리퍼러 질의·저널 `_CMDLINE`·클라이언트 주소)이 호스트 줄 CH 행과 API 응답에 0(`HostLogsIT`) | 통합 | C-340, SEC-143 |
| T-SV-768 | 가시성: 토큰 팀원은 호스트 줄을 보고 Java 줄은 못 봄, 팀 밖 viewer는 호스트를 이름으로 골라도 0·패싯에 호스트 없음, 관리자는 둘 다, 앱 경로는 앱 범위 그대로(`host_entity_id` 필터 400)(`HostLogsIT`) | 통합 | C-340 |
| T-SV-769 | 상한: 레코드 10,001·버스트보다 큰 요청은 재시도 정보 없는 `RESOURCE_EXHAUSTED`, 호스트 예산 초과는 `RetryInfo` 5초·그 요청 저장 0, 토큰 없음 `UNAUTHENTICATED`, 다른 토큰에 묶인 호스트·`host.name` 없는 리소스는 partial success, 이유별 `argos_collector_rejected_total`(`HostLogsIT`) | 통합 | C-340, SEC-142 |

### A.44b 원격 수집 설정, 서버 몫 (ADR-0011 C-342·C-343 (5)·C-344 (2)·C-345 (1), SEC-145, `docs/27` 3.3.11)

HA-SETTINGS 갈래(2026-12-14). 단위(프로필 옵션 파서·정규형·거부 목록·기본 정책 경고, 설정 본문·ETag·If-None-Match·상태 보고·동기화 상태·정책 요약·버전 비교, 설치 명령의 `--ec2`·원격 모드, 로그 원천 결합, CSRF 면제 범위)와 실서버 통합(`HostAgentSettingsIT`: 실제 PostgreSQL·ClickHouse, `HostAgentIntakeIT.OffsetClock`으로 10초 창을 건너뜀, 호스트 끝점은 쿠키 없는 JDK `HttpClient`, OTLP는 TLS 가짜 호스트 에이전트). 호스트 쪽 동기화 스크립트·로컬 정책(셸)은 HA-AGENT 갈래, 실제 otelcol 종단은 사람 확인. 바뀐 기대: T-SV-676c는 "목록 안에서 항목 값 먼저, 전역 나중"을 단언했으나 이제 전역 먼저(항목 값이 자리표시자로 읽히지 않음, install.sh awk와 같음). 생성기 `telemetry_port`(T-SV-785~788)는 WRAP 갈래(2026-12-15)가 더했다. T-SV-789는 LOCAL-VIEW-2 실제 종단(2026-12-15)에서 찾은 상태 보고 해석 차이를 고치며 더했다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-770 | 원격 옵션 11종이 모두 받아들여지고 install.sh `ha_option_lines`의 정규형이 된다: 고정 순서, `--process name=^name$`, `--log glob=file`, 앞 0 없는 숫자, `--top-processes 0` 빠짐, CRLF·앞뒤 공백·빈 줄 무시, 두 번 정규화해도 같음, 수집 선택(`Collection`) 값(`HostSettingsOptionsTest`) | 단위 | C-342 (1) |
| T-SV-771 | 설치 옵션 17종(`--server`·`--token-file`·…·`--settings-file`)은 `option_not_remote`, 모르는 옵션 `option_unknown`, 주석 `comment_not_kept`, 옵션 아닌 줄·탭 `line_invalid`, 플래그 값 `value_not_allowed`, 값 없음 `value_required`, 문제마다 줄 번호(`HostSettingsOptionsTest`) | 단위 | C-342 (1), SEC-145 |
| T-SV-772 | 값 규칙: top-processes 0~50, http-check 이름·URL(http/https, 사용자 정보·`$`·따옴표 없음, ≤ 512, 포트 ≤ 65535)·이름 중복 `duplicate`·21개 `too_many`, statsd 1024~65535, env 반복 `option_repeated`, 프로세스·nginx URL·로그 경로·예약 원천 오류 코드(`HostSettingsOptionsTest`) | 단위 | C-342 (1), C-343 (1)~(3) |
| T-SV-773 | 300줄·줄 1,024바이트·64 KiB 상한, 고정 거부 목록(`/etc/shadow*`·`/etc/gshadow*`·`/root`·`.ssh`·`wtmp`·`btmp`·에이전트 자기 디렉터리·`*.key`·`*.p12`·`*.pem`)은 `log_path_denied`, `/proc`·`/run`은 렌더러 규칙 `*_invalid`, 기본 정책 밖은 경고(`log_root_not_default` 2행·`log_name_not_default` 3행)만, glob 마지막 부분은 글자 그대로 비교(`HostSettingsOptionsTest`) | 단위 | C-342 (4), SEC-145 |
| T-SV-774 | 설정된 로그 원천(`--log` 원천·nginx 접근·오류·저널 유닛)과 glob 일치(doublestar `*`·`**`·`?`·`[...]`, `+` 글자 그대로)(`HostSettingsOptionsTest`) | 단위 | C-343 (5) |
| T-SV-775 | 설정 본문 = 머리 3줄 + 정규형 줄, ETag `"<id>-<version>"`, If-None-Match는 같은 태그·W/·목록·`*`가 맞고 다른 버전·따옴표 없는 값은 아님, 본문 줄 ≤ 1,024바이트·탭·CR·NUL 없음(`HostSettingsContractTest`) | 단위 | C-342 (3) |
| T-SV-776 | 상태 보고 파서: 호스트 정규화, version 0~9자리, state 3종, 거부 사유 500자로 자름·없으면 "no reason given"·applied면 버림, 모르는 키 무시, 필드 오류는 400 그 필드(body 없음·8 KiB 초과·50줄 초과·제어 문자, host, version, state, agent, mode, policy 500자 초과)(`HostSettingsContractTest`) | 단위 | C-342 (3) |
| T-SV-777 | 동기화 상태: 보고 없음 never, 유효 프로필·버전 적용 applied, 그 버전 거부 rejected, 이전 버전 거부·다른 프로필 같은 번호는 pending(`HostSettingsContractTest`) | 단위 | C-342 (3) |
| T-SV-789 | 거부 보고의 `version`은 호스트가 계속 돌리는 버전(`argos-host-agent-sync`, 0 = 적용 없음)이고, 서버는 거부를 마지막으로 제공한(200) 프로필·버전에 기록한다: 제공 3·적용 2·보고 `version 2 state rejected` → 거부 3 → 표시 rejected, 설치 기본으로 내려간 `version 0`도 제공 버전, 보고가 제공 버전을 직접 말해도 같음, 제공 기록이 없으면 보고의 프로필·버전(`HostSettingsContractTest`) | 단위 | C-342 (3) |
| T-SV-778 | 정책 요약 → 맵(목록 값 이어 붙임, 쓰레기 무시), 수집기 버전 비교: 고정 버전과 같음 false, 더 낮음 true(`-rc` 무시), 더 높음 false, 모르는 형식·null은 null(`HostSettingsContractTest`) | 단위 | C-342 (3), C-344 (2) |
| T-SV-779 | 설치 명령의 `--ec2`: 고르면 on, 끄면 off, 선택 없을 때만 auto(`HostAgentCommandTest`) | 단위 | C-345 (1) |
| T-SV-780 | 로컬 모드 설치 명령은 새 수집 옵션까지 담고(셸이 읽을 값은 따옴표), 원격 모드는 `--api-url`·`--allow-log-root`·`--allow-log-pattern`·`--deny-remote`만(수집 옵션·`--env` 없음), `api_url` + 로컬은 `--remote-settings off`, 토큰 없음(`HostAgentCommandTest`) | 단위 | C-342 (2) |
| T-SV-781 | 프로필 렌더: `argos.settings.version` = 버전, `argos.settings.mode` = remote, HTTP 검사 URL·statsd 포트, 남은 자리표시자 없음, 로컬 옵션은 mode local(`HostAgentCommandTest`) | 단위 | C-342 (3), C-343 |
| T-SV-782 | 로그 원천 결합: 원천마다 glob·원천이 맞는 파일, receiving·silent·not_seen, 줄 수 합·마지막 줄, 같은 파일이라도 원천이 다르면 따로, 어느 원천에도 맞지 않는 파일은 unconfigured, 원격 설정 없으면 전부 unconfigured(`HostLogSourcesJoinTest`) | 단위 | C-343 (5) |
| T-SV-783 | 원격 로그 경로의 `[ ]`(`--log`·`--nginx-access-log`·`--nginx-error-log`, `*[access_log]*`·`app[0-9].log`·`x]y.log`)는 `log_path_brackets`, 문구에 `[ ]`·remote settings, 경고 없음, 고정 거부 목록이 먼저, 줄마다 따로 보고, `?`·`*`는 그대로 허용, 로컬 설치 옵션(렌더러 `logFile`·`logPath`)은 `[ ]` 유지(`HostSettingsOptionsTest`) | 단위 | C-342 (4), SEC-145 |
| T-SV-784 | 서버 원격 경로 규칙 = `deploy/host-agent/lib.sh`: 파일에서 읽은 `HA_DEFAULT_LOG_ROOTS`·`HA_DEFAULT_LOG_PATTERNS` = 서버 기본값, `ha_denied_path` 패턴 줄과 대괄호 거부 줄이 있고 각 패턴의 예가 서버 거부 목록에 걸림, 기본 정책 수락·디렉터리 밖·로그 같지 않은 이름(`/var/log` 바로 아래 확장자 없는 파일 포함) 판정이 `ha_policy_path`와 같음(`HostSettingsOptionsTest`) | 단위 | C-342 (4) |
| T-SV-785 | 설정 생성기 `telemetry_port` 규칙 = lib.sh `ha_check_telemetry_port`: 4~5자리(앞 0 허용, `08888` = 8888), 1024~65535, 4317·4318 거부, 1023·65536·`008888`·부호·공백·16진·빈 값·문자 거부(option `telemetry_port`, 문구에 값 없음), 렌더 검사도 같음, lib.sh 파일에서 읽은 `HA_DEFAULT_TELEMETRY_PORT=8888`·`ha_check_port`·`4317 \| 4318` 줄이 서버 값과 같음(`HostAgentConfigRendererTest`) | 단위 | C-342 (2) |
| T-SV-786 | 텔레메트리 포트 렌더 = 셸 렌더러: 골든 `telemetry`(cases.tsv `--telemetry-port 18888`, `install.sh --print-config` 출력)와 바이트 동일, 포트 없는 같은 옵션과 다른 줄은 자기 스크레이프 대상·텔레메트리 리더 `port` 두 줄뿐, 8888을 주든 안 주든 골든 `minimal`과 같음(`HostAgentConfigRendererTest`) | 단위 | C-342 (2) |
| T-SV-787 | 설치 명령: 8888이 아닌 포트는 로컬·원격 모두 `--package` 바로 앞 `--telemetry-port N` 한 번(원격은 정책 플래그 뒤, 프로필의 수집 옵션 없음), 8888·없음이면 플래그 없음, 원격 프로필 렌더도 그 포트(8888 없음)(`HostAgentCommandTest`) | 단위 | C-342 (2) |
| T-SV-788 | 실서버: 생성기 `telemetry_port=18888`(로컬)·`09888`(원격, 프로필·`deny_remote`) → 200, 명령 끝 `--telemetry-port N --package`, 설정 `127.0.0.1:N`·`port: N`(8888 없음), `8888`·없음은 두 모드 모두 플래그 없음·8888, 1023·4317·4318·65536·-1은 두 모드 모두 400 `telemetry_port:invalid`, 숫자 아님 400 `telemetry_port:invalid_format`(`HostAgentSettingsIT`) | 통합 | C-342 (2) |
| T-SV-790 | CSRF 면제는 Bearer가 있는 `POST /api/v1/host-agent/settings/status` 한 경로: 헤더 없음·Basic·PUT·GET 경로·끝 `/`·관리 PUT은 면제 아님(`CsrfFilterTest`) | 단위 | SEC-145 |
| T-SV-791 | 실서버: Default 기본 제공(`--top-processes 20`, 고정 id), 만들기 version 1·정규형 lines, 나쁜 옵션 400 `options[2]:option_not_remote`·`options[3]:top_processes_invalid`·`options[4]:log_path_denied`·`options[5]:log_path_brackets`(message에 2행 문구), 기본 정책 밖 경로는 저장 응답 `warnings`, 이름 중복(대소문자 무시) 409, 설명만 바꾸면 버전 그대로·옵션 바꾸면 +1, 낡은 version 409 `version:stale`, Default 삭제 409 `profile:built_in`, operator 403, 미리보기 경고·원격 렌더·본문, 감사 `HOST_AGENT_PROFILE_CHANGED`(`HostAgentSettingsIT`) | 통합 | C-342 (1), SEC-145 |
| T-SV-792 | 실서버: 호스트 토큰 없음·형식만 맞는 모르는 토큰 401, host 없음 400, 200 `text/plain`·`no-store`·`Set-Cookie` 없음·ETag·Default 본문(호스트 이름 정규화), 10초 안 같은 호스트 429 `Retry-After: 10`, 창 뒤 같은 ETag 304 빈 본문, 폐기한 토큰 401(`HostAgentSettingsIT`) | 통합 | C-342 (3), SEC-145 |
| T-SV-793 | 실서버: 유효 프로필 = 호스트 지정 → 토큰 기본 → Default(ETag 바뀜), 사용 중 프로필 삭제 409 `profile:in_use`·풀면 204, 지정 해제(null) 뒤 토큰 기본, 다른 토큰에 묶인 호스트 403 `bound_to_other_token`, `default_profile_id`로 발급한 토큰은 곧바로 그 프로필·토큰 목록에 표시, 지정 감사 `HOST_AGENT_PROFILE_ASSIGNED`(`HostAgentSettingsIT`) | 통합 | C-342 (1), C-339 |
| T-SV-794 | 실서버: 상태 보고(쿠키·CSRF 없는 Bearer) 204·Bearer 없으면 CSRF 403·호스트 토큰 아닌 Bearer 401, 호스트 목록 `agent_version`·`agent_outdated`·`settings`(프로필·출처 token·원하는/적용 버전·applied·mode·정책 맵), 상세 `expected_version`, 프로필 새 버전은 pending, 거부 두 번(창 사이) → rejected·적용 버전 유지·사유·PG `host_agent_sync`·감사 1행(결과 rejected, after에 버전·사유), 감사에 토큰 원문 없음(`HostAgentSettingsIT`) | 통합 | C-342 (3), C-344 (2), SEC-145 |
| T-SV-795 | 실서버: `observeReported`(형식이 틀린 값은 버림)와 `flushReported` 뒤 호스트 목록 `settings.reported_version`·`reported_mode`(`HostAgentSettingsIT`) | 통합 | C-342 (3) |
| T-SV-796 | 실서버: OTLP 로그(원천 `shop`·`legacy`) 뒤 `GET /hosts/{id}/log-sources` = 적용 버전 2, `shop/log` receiving(1시간 줄 2·파일), nginx 접근·저널 not_seen, `legacy` unconfigured(`HostAgentSettingsIT`) | 통합 | C-343 (5) |
| T-SV-797 | 실서버: 설정 생성기 원격 모드(`api_url`·`profile_id`·`allow_log_root`·`deny_remote`·`ec2=false`) → `mode` remote·명령에 `--api-url`·정책 플래그·`--ec2 off`, 수집 옵션 없음, 설정에 프로필 버전·remote, 원격 모드 + `process` 400 `process:not_in_remote_mode`, plaintext 없는 http `api_url` 400, 로컬 모드 그대로(`HostAgentSettingsIT`) | 통합 | C-342 (2), C-345 (1) |

### A.44c 원격 수집 설정·새 파이프라인, 호스트 몫 (ADR-0011 C-342·C-343 렌더링·C-344, SEC-142·143·145, `docs/27` 3.3.13)

HA-AGENT 갈래(2026-12-14). 셸 시험은 다이제스트 고정 이미지 안에서 시험 대역(systemctl·rpm·otelcol-contrib·수집기 프로세스)과 시험 안의 가짜 설정 서버(`deploy/compose/test/container/fake-settings-server.py`, Python 2·3)로 돈다. 실행: `REQUIRE_DOCKER=1 bash deploy/compose/test/host-agent-install.test.sh`(설치 7종 + 렌더 Alpine + 동기화 4종, 이 노트북 약 5분, 이미지를 처음 받으면 약 12분)와 `REQUIRE_DOCKER=1 bash deploy/compose/test/host-agent-collector.test.sh`(실제 otelcol-contrib 0.166.0, 약 1.5분). 서버 렌더러 동일성은 T-SV-676a·b(템플릿 바이트 동일, `cases.tsv` 골든).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-860 | `--api-url` 설치: 정책 파일(root 0644)·`install.conf`·원격 설정 위치(`/var/lib/argos-host-agent/config.yaml`, 에이전트 0640)·동기화 서비스·타이머(사용자·EnvironmentFile·하드닝·60초)·설치 직후 시작, 수집 옵션과 함께 주면 종료 2와 안내, root로 동기화 실행 거부, HTTPS: 설치 CA로 검증·다른 CA 실패·시스템 신뢰로 재시도(Rocky 9), 로컬 모드 재설치가 동기화 유닛을 지움, `--uninstall` 전부 제거 | 셸(컨테이너) | C-342 (2)(3), SEC-145 |
| T-SV-861 | 가져오기·적용: 요청 경로·`host`·`User-Agent`·Bearer(가짜 서버가 확인, 명령줄·출력에 토큰 없음), 200 → 렌더·validate·원자 교체·`SIGHUP`(같은 pid)·새 인스턴스 확인, 상태 보고 줄(host·version·state applied·agent·sync·mode·policy·os), 304는 보고 없음, 1시간 뒤 `unchanged` | 셸(컨테이너) | C-342 (3) |
| T-SV-862 | 거부는 지금 설정을 지킨다: 고정 거부 경로(`/etc/shadow`), 설치 옵션(`--server`·`--token-file`), 모르는 옵션, 정책 밖 경로(`/opt/app/conf/*`·`/etc/app/a.log`), 사용자 정보 URL, `$`가 든 값, 형식 줄 없음, CR, 버전 없음, validate 거부 → `rejected` + 사유(500자), 같은 버전은 시간당 1번 다시 보고 | 셸(컨테이너) | C-342 (4), SEC-145 |
| T-SV-863 | validate는 통과했지만 수집기가 시작하지 못하는 설정 → 이전 설정 복원·수집기 다시 살아남·`rejected`("rolled back") | 셸(컨테이너) | C-342 (3) |
| T-SV-864 | 정책이 좁아지면(304여도) 설치 기본(버전 0)으로 내려가 `rejected`, 넓어지면 그 버전으로 복귀; 429 `Retry-After` 지킴, 403·401 사유, 오류 백오프 60초 → 두 배, 성공하면 지움, 실행 중 잠금, 서버 없음 | 셸(컨테이너) | C-342 (3)(4) |
| T-SV-865 | Amazon Linux 2(systemd 219) 호환 유닛: `MemoryLimit`, `StateDirectory`·`AmbientCapabilities`·`RandomizedDelaySec` 없음, 능력 0, 상태 디렉터리를 스크립트가 만듦, WARN 1줄, 정책 요약 `caps=none`; 동기화 왕복이 Python 2 가짜 서버와 같은 흐름으로 통과 | 셸(컨테이너) | C-344 (3) |
| T-SV-866 | 원격 본문(`test/settings/*.txt`)을 `--print-config --settings-file`로 렌더 = 골든(`remote-empty`·`remote-full`), 렌더 셸 3종(bash·gawk, dash·mawk, BusyBox) | 셸(컨테이너) | C-342 (1), C-343 |
| T-SV-867 | 새 수집 옵션(`--top-processes`·`--http-check`·`--custom-metrics-otlp`·`--custom-metrics-statsd`) 값 규칙과 오류 문구, 본문 형식 규칙(머리줄·버전·탭·NUL·1,024바이트·300줄), 설치 옵션 18종 원격 거부, 기본 정책의 허용·거부 경로(브래킷 표현 `[...]` 거부 포함), `--allow-log-root`·`--allow-log-pattern`이 넓힘, `--deny-remote` 기능 5종 | 셸(컨테이너) | C-342 (4), C-343 |
| T-SV-868 | 원격 모드 유닛 능력은 정책대로(logs → `CAP_DAC_READ_SEARCH`, process → `CAP_SYS_PTRACE` 더함, journald → 그룹, deny면 뺌), 준 능력마다 WARN 1줄, curl 없는 호스트는 원격 설치 거부 | 셸(컨테이너) | C-342 (4), SEC-142 |
| T-SV-869 | `--upgrade --package`: 토큰·정책·`install.conf`·적용한 원격 설정을 그대로 두고 바이너리·`lib.sh`·템플릿·동기화 스크립트를 바꿈, 로컬 설치는 저장한 옵션으로 다시 렌더, 설치 기록 없으면 종료 2 | 셸(컨테이너) | C-344 (1) |
| T-SV-870 | 골든 9개(`telemetry` 포함) 전부 실제 otelcol-contrib 0.166.0 `validate` 종료 0·출력 0줄(사용 중단 경고 없음) | 셸(실제 수집기) | C-343, C-341 (5) |
| T-SV-871 | 원격 본문으로 렌더한 설정이 실제로 돌며 싱크 수집기로 보낸 것: 모든 리소스에 `argos.settings.version`·`mode`, 검사 점마다 `argos.check`(up·down), `http.url`·`error.message`·검사 URL 어디에도 없음, 실패 검사의 `httpcheck.error`, top은 실행 파일 이름·CPU·메모리만(pid·명령줄·소유자·경로 없음)·`argos.top.limit`, self는 `otelcol_` 이름만(가동 시간·대기열), 호스트 지표엔 `argos.pipeline` 없음, statsd·OTLP 사용자 지표 도착·보낸 쪽 `host.name` 대체, 로그 줄 도착·`.ssh` 아래 줄 0(`**` 글로브가 닿아도) | 셸(실제 수집기) | C-343, SEC-143 |
| T-SV-872 | 다음 버전을 원자 교체하고 `SIGHUP` → 같은 프로세스(재시작 0·시작 시각 같음)가 새 설정으로 보냄(env v2, 사라진 검사 없음), 수집기 로그에 토큰 없음 | 셸(실제 수집기) | C-342 (3) |
| T-SV-873 | `--telemetry-port`(PM 후속): 렌더에 리더 `port`와 자기 스크레이프 대상이 그 값, 앞 0 제거, 80·1023·65536·4317·4318·문자·빈 값 종료 2, `--upgrade`와 함께 종료 2, 원격 본문의 `--telemetry-port`는 "never by the Argos server"로 거부, 원격 설정 렌더도 호스트 값 유지. `ha_config_ports`가 골든에서 텔레메트리·OTLP·StatsD를 읽음, ss 출력 읽기(127.0.0.1·0.0.0.0·`*`·`[::ffff:127.0.0.1]`·`%lo`, 다른 주소·`::1` 제외, `pid=`와 iproute2 4.0 이전 형식) | 셸(설치, Alpine 포함) | 27 3.3.13 (3)·(11) |
| T-SV-874 | 설치의 포트 검사: 127.0.0.1:8888을 다른 프로세스가 쥐면 종료 1·포트와 `--telemetry-port`를 말함·아무것도 설치 안 됨, `--telemetry-port 18888`로 설치(정책 `telemetry_port 18888`), 수집기(MainPID)가 쥔 자기 포트는 재설치·`--upgrade` 통과, 같은 포트를 다른 프로세스가 쥐면 종료 1·설치 그대로, 127.0.0.2:8888은 충돌 아님, 0.0.0.0의 StatsD UDP·OTLP 4317 충돌은 그 옵션을 말함, `[::]:8888`(Python 있는 이미지), ss 경로(다른 pid → 종료 1, MainPID → 통과, 프로세스 없는 4317 → 종료 1). 실제 소켓, ss 없는 이미지라 `/proc/net` 경로 | 셸(설치 7종) | 27 3.3.13 (11) |
| T-SV-875 | 동기화의 포트 검사: StatsD 포트를 다른 프로세스가 쥐면 `rejected`(사유에 `18125/udp`·옵션), 지금 설정 유지·재적재 없음, 다음 실행은 If-None-Match 없이 다시 받고 같은 사유는 1시간 안에 다시 보고 안 함, 포트가 비면 적용·수집기가 그 포트를 엶, 수집기 자기 포트를 유지하는 새 버전은 적용, 0.0.0.0:4318 OTLP 충돌, 정책 `telemetry_port 18888`을 다른 프로세스가 쥐면 거부(사유에 `--telemetry-port`) → 비면 수집기가 18888로 옮김(8888 안 들음), 정책 `telemetry_port 4317`은 닫힌 쪽(종료 1), ss 경로(프로세스 없는 소켓은 지금 설정이 들을 때만 수집기 것, ss가 다른 pid를 보이면 지금 설정이 들어도 충돌). 가짜 수집기 `fake-collector.py`가 설정대로 포트를 실제로 염 | 셸(동기화 4종) | 27 3.3.13 (6)·(11) |
| T-SV-876 | 실제 수집기: 같은 네트워크 네임스페이스에서 다른 프로세스(nc)가 127.0.0.1:8888을 쥐면 기본 설정의 otelcol-contrib 0.166.0은 0이 아닌 코드로 끝나고 로그에 `127.0.0.1:8888`·"address already in use", `--telemetry-port 18888`로 렌더한 원격 설정은 돌며 `metrics/self`가 18888에서 자기 메트릭을 보냄(T-SV-871 검사), nc는 끝까지 8888을 쥠 | 셸(실제 수집기) | 27 3.3.13 (11) |
| T-SV-877 | (FIX2 2026-12-15) 실제 otelcol-contrib 0.166.0에서 Java 스택이 한 항목: 설치 뒤 쓴 `--log` 파일 6개(`multiline_cases.py`)의 항목 목록이 기대와 정확히 같음. logback(`Suppressed:`·`... 2 more`·`Caused by:`·`... 5 common frames omitted`, `%rEx` 근본 원인 먼저와 `Wrapped by:`), log4j2(`~[shop.jar:?]`·`... 1 more`·메시지 없는 머리줄·`StackOverflowError`), Spring Boot(스택 앞뒤 빈 줄은 빠짐), `Exception in thread "worker-1" ...`, 파일 끝의 스택(5초 플러시), 보통 줄 11개는 줄마다 한 항목(`ERROR:`·`com.example.shop.Shop - ...`·`Caused trouble`·`WARNING:`·콜론만 있는 이름·산문 속 `java.lang.Exception`), 탭 유지, source `app`. nginx 접근 로그는 앞 공백·예외 모양 줄도 줄마다(`nginx`). 옛 `line_start_pattern`으로 되돌리면 4건 실패(음성 대조, 보고서 기록)(`host-agent-collector.test.sh`) | 셸(실제 수집기) | C-340, 27 3.3.10 (2) |

### A.45 Kafka 통합: 자체 운영 Kafka와 MSK (ADR-0011 C-335, SEC-140·141, `docs/27` 2.2·2.3·3.2)

설계는 `docs/27` 3.2(서버 내장 Admin API 수집, `kafka_clusters` PG V048, `KAFKA_PASSWORD`, 클러스터·브로커·컨슈머 그룹 엔터티, 템플릿 `kafka_*` 10종, 조회 `/api/v1/kafka/*`·관리 `/api/v1/admin/kafka-clusters`). 단위 시험은 가짜 Admin API(`KafkaFakes`) 위에서, 통합 시험 `integrations.embedded.kafka.KafkaCollectionIT`는 실제 PostgreSQL·ClickHouse와 실제 단일 노드 브로커(`apache/kafka:3.9.1` 다이제스트 고정, PLAINTEXT)를 쓰고 시험 시계로 실행기를 직접 돈다(약 2~3분). 생산·소비는 시험 코드만 한다(서버는 레코드 클라이언트가 없다). SASL_SSL SCRAM 브로커 종단은 1.0 밖(JAAS·설정은 단위 시험, 비밀번호 평문 0은 닫힌 포트 대상 종단).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-610 | 건강한 클러스터: `kafka_cluster_up` 1, 브로커 3/기대 3, 컨트롤러 있음, 브로커마다 `kafka_broker_up` 1, 오프라인·복제 부족 0, 상태 ok, 부른 Admin 호출은 조회뿐. 가짜 지표 저장소는 실제 저장소가 버릴 점(이름·라벨 키·단위 규칙)을 시험 실패로 만든다(`KafkaPollerTest`) | 단위 | C-335, SEC-140 |
| T-SV-611 | 메타데이터에서 빠진 브로커는 24시간 기대 브로커로 남아 `kafka_broker_up` 0·브로커 2/기대 3, 24시간 뒤 잊음, 운영자 고정값 우선(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-612 | 컨트롤러 없음, 리더 없는 파티션(offline)·복제 부족·`min.insync.replicas` 미만을 클러스터·토픽별로 셈(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-613 | 토픽 유입: 첫 수집은 기준점(점 없음), 이후 끝 오프셋 증가 합이 `kafka_topic_messages_in` counter, 초당 유입은 스냅숏(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-614 | 그룹·토픽별 지연(합·파티션 최대)과 추정 시간 지연(2분 전 끝 오프셋에 도달 → 약 120초), 소비량 counter, 멤버 수(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-615 | 멤버가 있고 지연이 있는데 committed가 정체 창(300초) 동안 그대로면 `kafka_consumer_stalled` 1, 오프셋이 움직이면 0, 따라잡은 그룹은 정체 아님(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-616 | 멤버 없는(Empty) 그룹에 지연이 있으면 `kafka_consumer_inactive_with_lag` 1·멤버 0이고 정체로는 세지 않음(알림 하나), 지연이 없어지면 0(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-617 | 흐름 감시: 감시 토픽만 `kafka_topic_idle_seconds`, 첫 관측부터 셈, 허용 정지 초에 `kafka_topic_inflow_stopped` 1, 레코드가 들어오면 둘 다 0(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-618a | 그룹·설정 권한 없음은 warning(클러스터 지표는 씀), 클러스터를 기술할 수 없으면 실패, 포함·제외 정규식이 그룹·토픽을 고름(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-618b | 등록이 클러스터 정체성(`kafka-reg:<등록 uuid>`, MSK면 ARN)이고 이름 = 등록 이름, 알게 된 cluster.id는 별칭 `kafka:<id>`, 같은 주소에 다른 cluster.id가 답하면 엔터티는 그대로·브로커·오프셋·흐름 기억을 버리고 새 별칭, 다른 등록이 가진 별칭은 옮기지 않음(`KafkaPollerTest`) | 단위 | C-335 |
| T-SV-619a~c | 추정 시간 지연: 두 끝 오프셋 사이 보간·따라잡음 0·표본 없음 null, 링보다 오래된 위치는 가장 오래된 표본의 나이를 하한으로, 링 60점·같은 끝 오프셋은 시각만 갱신·끝 오프셋이 줄면(토픽 재생성) 비움(`OffsetHistoryTest`) | 단위 | C-335 |
| T-SV-620a~c | 등록 검증: bootstrap `host:port`·중복 제거·IPv6 괄호·10개 상한, SASL 규칙(AWS_MSK_IAM은 SASL_SSL만·사용자·비밀번호 없음, SCRAM은 사용자 필요, 역할 ARN은 AWS_MSK_IAM만), TLS 전용 설정·MSK ARN·주기·정체 창·기대 브로커·정규식·흐름 감시 토픽(`KafkaRulesTest`) | 단위 | C-335 |
| T-SV-621a~d | 실행기: 닿지 않는 MSK 클러스터는 ARN 엔터티에 `kafka_cluster_up` 0·`argos_integration_status{item=kafka}` 2·클라이언트 닫음·주기 전 재시도 없음, 등록 때(`refresh(id)`) 자체 운영 클러스터의 엔터티 `kafka-reg:<등록 uuid>`를 만들고 저장, 한 번도 닿지 않아도 실패한 주기마다 그 엔터티에 `kafka_cluster_up` 0 → 닿으면 같은 엔터티에 1·별칭 `kafka:<cluster.id>`·스냅숏·학습 저장, 비밀번호를 열 수 없으면 연결 전에 멈춤·PLAINTEXT 연결에 비밀번호 없음, 꺼진 클러스터는 수집 안 함·지운 클러스터는 다음 재읽기에서 빠지고 지운 등록은 더 0을 쓰지 않음(`KafkaRunnerTest`) | 단위 | C-335 |
| T-SV-622a~d | 클라이언트 설정: PLAINTEXT 키, SCRAM JAAS가 따옴표·역슬래시·세미콜론을 Kafka 파서로 되읽어 같은 값, PEM 신뢰 저장소·호스트 이름 검증 끔, AWS_MSK_IAM 모듈·콜백(기본 체인, 역할 ARN·세션 이름·STS 리전), 오류 → 사유(TLS·인증·AWS 자격 증명·권한·첫 호출 시간 초과 = 닿지 않음·이후 시간 초과), 상세는 클래스 이름만(`ClientKafkaAdminFactoryTest`) | 단위 | C-335, SEC-141 |
| T-SV-623a~c | 템플릿: 클러스터(닿지 않음·컨트롤러 없음·오프라인·min ISR 미만은 critical + 장애 선언, 복제 부족은 warning), 컨슈머(지연 300/900·정체·멤버 없이 지연·유입 멈춤 = `kafka_topic_inflow_stopped` max ≥ 1, 1m·0), V048 억제 규칙의 대상 = 나머지 Kafka 템플릿 + `msk_cluster_not_active` 밖 MSK 템플릿, `kafka_cluster` 같음(`KafkaTemplatesTest`) | 단위 | C-335 |
| T-SV-624a~b | 연결 시험: 단계 connect·topics·offsets·groups·configs가 ok와 사실(cluster id·브로커·토픽·그룹 수), 닿지 않으면 connect 실패·힌트·나머지 건너뜀, 그룹 권한 없음은 warning(`KafkaTesterTest`) | 단위 | C-335 |
| T-SV-625a~b | (`KafkaCollectionIT`) 관리 API: 검증 400(필드), VIEWER 403, PLAINTEXT 클러스터 생성 201·감사 `KAFKA_CLUSTER_CREATED`·이름 중복 409, 저장 전 시험과 저장된 시험이 실제 브로커에 닿고 감사 `KAFKA_CLUSTER_TESTED` | 통합 | C-335 |
| T-SV-626 | (`KafkaCollectionIT`) 실제 브로커: billing은 멤버를 둔 채 commit을 멈춰 60초 창 뒤 정체, audit는 일부만 commit하고 떠나 멤버 없이 지연, 감시 토픽 orders는 60초 유입 없음 → 목록·상세·그룹 조회 API와 metric_point(`kafka_consumer_stalled`·`kafka_consumer_inactive_with_lag`·`kafka_topic_idle_seconds`·`kafka_topic_inflow_stopped`·`kafka_cluster_up` 1)가 같은 사실, 클러스터 엔터티 = `kafka-reg:<등록 uuid>`이고 별칭 `kafka:<cluster.id>`가 그것으로 풀림, 다른 클러스터의 그룹·모르는 id 404, 형식 오류 400 | 통합 | C-335, SEC-140 |
| T-SV-627 | (`KafkaCollectionIT`) `kafka_consumer_no_members` 템플릿 규칙이 실제 메트릭 저장소 위에서 audit 그룹에 FIRING(critical) | 통합 | C-335, C-292 |
| T-SV-628 | (`KafkaCollectionIT`) 브로커 컨테이너 정지 → 다음 수집이 `kafka_cluster_up` 0, 상태 critical `kafka_unreachable`(또는 `kafka_timeout`)·힌트, 목록 state down, `kafka_cluster_unreachable` 템플릿 규칙 FIRING | 통합 | C-335, C-337 |
| T-SV-629 | (`KafkaCollectionIT`) SCRAM 비밀번호 쓰기 전용: 응답은 `password_set`만, `password_enc`는 봉투, 시험·수집 실패에도 응답·감사 행·서버 로그에 센티널 0, bootstrap 변경은 비밀번호 다시 요구(400), 이름만 바꾸면 유지하고 감사 `KAFKA_CLUSTER_UPDATED`는 바뀐 필드와 `password_changed` false만, 삭제 204·감사 `KAFKA_CLUSTER_DELETED` | 통합 | C-335, SEC-141 |
| T-SV-630a~b | (`KafkaClientRulesTest`, ArchUnit) `org.apache.kafka`·`software.amazon.msk`는 `integrations.embedded.kafka.client`에만, Consumer·Producer·Streams 참조 없음, Admin 호출은 조회 목록만; 위반 픽스처(밖에서 Admin, `alterConsumerGroupOffsets`·`deleteRecords`, `KafkaConsumer.poll`)가 실제로 잡힘 | 아키텍처 | SEC-140 |
| T-SV-631 | (`KafkaCollectionIT`) AWS 통합만 찾은 MSK 클러스터(Admin API 등록 없음): 목록에 출처 cloudwatch·상태·컨트롤러·파티션·토픽·지연이 `aws_msk_*` 지표에서, 상세에 브로커 CPU·그룹 지연, 그룹 조회에 토픽별 지연, VIEWER도 봄 | 통합 | C-335, C-334 |
| T-SV-632 | (`KafkaCollectionIT`) 팀 가시성: 닫힌 포트의 등록(팀 A 배정)은 수집 전에도 생성 응답에 엔터티 `kafka-reg:<등록 uuid>`가 있음, 팀 B만 속한 listed 사용자는 목록에 행 없음·상세 404(이름 노출 없음), 팀 A 구성원은 목록·상세 200 | 통합 | C-335, C-333 |
| T-SV-633 | (`KafkaCollectionIT`) 한 번도 응답하지 않는 클러스터(닫힌 포트): 첫 수집이 등록 엔터티에 `kafka_cluster_up` 0(1은 없음), 상태 critical, `kafka_cluster_unreachable` 템플릿 규칙이 `kafka_cluster=closed-kafka`로 FIRING(critical), 등록을 지운 뒤 수집해도 그 엔터티에 점이 더 생기지 않음 | 통합 | C-335, C-337 |

### A.46 앱 없는 알림의 장애 연결과 AWS 계정 연결(EC2·MSK) (ADR-0011 C-337·C-334, SEC-141·144, `docs/27` 2.1~2.3·3.1·3.4)

설계는 `docs/27` 3.4(앱 없는 FIRING도 장애 규칙: 엔진이 보낸 채널·팀과 영향 엔터티를 `AlertTransition`에 실어 `incident_teams`·`incident_entities`(PG V046)에 남김, 팀 구성원에게만 보임)와 3.1(`aws_accounts` PG V047, `AWS_ACCOUNT_SECRET_KEY`, 계정×리전 실행기, EC2·MSK 엔터티와 `aws_ec2_*`·`aws_msk_*` 지표, 월 CloudWatch 비용 추정·상한, 템플릿 `ec2_*`·`msk_*` 14종, 조회 `/api/v1/aws/*`). AWS 시험은 SigV4를 검증하는 프로세스 안 가짜 엔드포인트(`FakeAwsServer`, EC2 Query XML·MSK REST JSON·CloudWatch CBOR·STS)만 부른다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-600 | 앱 없는 선언 규칙의 critical FIRING이 장애 1건 선언(auto·SEV2·`<규칙>: <그룹>`·앱 없음), 실제로 보낸 채널·팀, 감사(system)·알림(`ApplessIncidentServiceTest`). 실서버: 첫 호스트의 상태 검사 FIRING → 팀 채널·팀·호스트 영향 엔터티(`ApplessIncidentIT`) | 단위·통합 | C-337 |
| T-SV-601 | 같은 규칙의 다른 그룹 FIRING은 열린 장애에 붙고 팀·엔터티를 더함, 두 번째 장애 없음(`ApplessIncidentServiceTest`, `ApplessIncidentIT`) | 단위·통합 | C-337 |
| T-SV-602 | Argos 자기 규칙(`argos_*`), 열린 장애 없는 warn, 유지보수로 보류된 FIRING, 그 밖 상태는 선언 안 함, 열린 장애가 있는 격상은 다시 붙이지 않음(`ApplessIncidentServiceTest`, `ApplessIncidentIT`) | 단위·통합 | C-337 |
| T-SV-603 | (SEC-144) 앱 없는 장애: 팀 구성원은 목록·`team=mine`·상세·타임라인·알림을 봄, 팀 밖 listed 사용자는 404·목록에 없음, 모든 앱 사용자·관리자는 봄(`ApplessIncidentServiceTest`, `ApplessIncidentIT`) | 단위·통합 | C-337, SEC-144 |
| T-SV-604 | 앱 없는 장애 알림은 고른 채널, 그다음 장애 팀의 채널과 구성원(앱 확인 없음), 팀 최소 심각도·해결 알림 설정을 따르고 다른 팀은 받지 않음(`IncidentNotifierTeamsTest`, `ApplessIncidentIT`) | 단위·통합 | C-337 |
| T-SV-605 | 앱의 critical FIRING은 여전히 그 앱의 장애를 팀 없이 선언(`ApplessIncidentIT`) | 통합 | C-337 |
| T-SV-606 | 장애 상세가 팀과 영향 호스트를 줌(보이는 엔터티만)(`ApplessIncidentIT`) | 통합 | C-337, SEC-144 |
| T-SV-607 | 앱 없는 `metric_query` 단위: 그룹이 가리키는 엔터티를 맡은 팀이 소유 팀처럼 FIRING을 받고(그 팀 채널), 전이에 보낸 채널·팀·그룹·엔터티 id·자기 규칙 표지가 실림(`MetricQueryEngineTest`) | 단위 | C-337 |
| T-SV-608 | 억제로 보류된 FIRING은 억제한 FIRING이 붙은 열린 장애에 합류하고 선언하지 않음(`ApplessIncidentServiceTest`) | 단위 | C-337 |
| T-SV-609 | 제목 `<규칙 이름>: k=v, k=v`, 그룹 없으면 규칙 이름만, 128자 이하·제어 문자 없음(`ApplessIncidentServiceTest`) | 단위 | C-337 |
| T-SV-640 | 계정 검증: 리전 1~10·중복·한 파티션, 서비스 ec2·msk, 태그 필터 ≤ 10·`aws:` 키 거부, 주기 60~3600, 상한 1~10000(기본 50), 키 id·비밀 키·역할 ARN 파티션, 거부된 호출의 힌트가 IAM 동작을 이름(`AwsAccountRulesTest`) | 단위 | C-334, SEC-141 |
| T-SV-641 | 월 추정 = 폴당 메트릭(EC2 7·t 계열 +1, MSK 클러스터 4·브로커 12·지연 쌍 3) × 30일 폴 수 × USD 0.01/1,000, 센트 반올림(`AwsAccountRulesTest`) | 단위 | C-334 |
| T-SV-642 | EC2 발견: 태그 필터의 인스턴스만, 호스트 엔터티 이름 = Name 태그, 정체성 = 사설 DNS(소문자·끝 점 없음), 별칭 `ec2:<id>`, 클라우드 태그·매핑 env, 별칭으로 이미 있는 호스트(자바 에이전트)는 그 정체성 유지, 팀 태그는 처음 볼 때만 배정(`AwsAccountRunnerTest`) | 단위 | C-334 |
| T-SV-643 | 상태 검사: impaired 1·ok 0·initializing 값 없음, 요약 `aws_ec2_status_check_failed`는 하나라도 impaired면 1, 완료·취소된 예정 이벤트는 세지 않음(`AwsAccountRunnerTest`) | 단위 | C-334 |
| T-SV-644 | 종료된 인스턴스는 처음 본 뒤 24시간 `aws_ec2_running` 0, 그 뒤 `ec2_state=archived`로 보관하고 더 쓰지 않음, 중지는 0(`AwsAccountRunnerTest`, 시험 시계). 실서버: 종료 인스턴스가 목록에 terminated(`AwsAccountsApiIT`) | 단위·통합 | C-334 |
| T-SV-645 | MSK: 클러스터 정체성 = ARN·이름 = 클러스터 이름, 브로커 `<arn>/<id>`(이름 = id) member_of 클러스터, `aws_msk_cluster_active` ACTIVE 1·그 밖 0, Serverless는 세기만(`AwsAccountRunnerTest`) | 단위 | C-334 |
| T-SV-646 | 컨슈머 지연: ListMetrics로 그룹×토픽 발견, 그룹 `<arn>/<group>` member_of 클러스터, 지연 지표 3종(`topic` 라벨, 시간 지연 s)(`AwsAccountRunnerTest`) | 단위 | C-334 |
| T-SV-647 | CloudWatch: `docs/27` 2.2 이름·단위, Sum ÷ 주기, CPU 크레딧은 t 계열만, 흐름 감시 클러스터 유입 = 브로커 합, 같은 시각 점은 한 번만(`AwsAccountRunnerTest`) | 단위 | C-334 |
| T-SV-648 | 거부된 호출: 항목마다 사유·IAM 동작, 다른 서비스는 계속, 자격 증명 실패는 모든 항목이 `sts:GetCallerIdentity`, 다음 폴에서 회복(`AwsAccountRunnerTest`). 실서버 연결 시험: 거부된 `DescribeInstanceStatus`는 ec2만 critical·`aws_access_denied`·동작 이름(`AwsAccountsApiIT`) | 단위·통합 | C-334 |
| T-SV-649 | 비용 상한: 실행 중 추정이 상한을 넘으면 CloudWatch 요청을 상한이 사는 수로 줄이고(30대 × 7 → 11개, 늘어나도 11개), 비용 상태 `cost_limited`(추정·상한·제외 수)·`aws_cost_limit` 경고, 상태 검사는 계속, 상한을 올리면 해제(`AwsAccountRunnerTest`). 저장: 찾은 인벤토리의 추정 > 상한이면 422 `cost_limit`, 바뀐 것 없음(`AwsAccountsApiIT`) | 단위·통합 | C-334 |
| T-SV-649b | 실행 중 상한(실서버): 가짜 엔드포인트에서 발견이 상한을 넘게 늘어도(46 → 67 → 137개) `GetMetricData` 요청마다 57개·요청 메트릭 계수는 57의 배수, 계정 API `cost`가 `cost_limited`(추정·요청분·상한·제외 수·제외 대상 3), `cloudwatch` 항목 `aws_cost_limit`, ec2·msk는 ok, `argos_aws_cost_limited{account}` 1, WARN에 계정 id(비밀값 없음), 비용을 올리지 않는 저장 수락, 상한 상향 뒤 `ok`·게이지 0, 삭제 뒤 게이지 없음(`AwsAccountsApiIT`) | 통합 | C-334 |
| T-SV-657 | 줄이는 순서: 장애 선언 템플릿 계열(활성 컨트롤러·오프라인 파티션·min ISR 미달·감시 클러스터 유입) → 다른 템플릿 계열(키 순) → 나머지, 감시 클러스터 유입 합계는 모든 브로커를 요청할 때만(`AwsAccountRunnerTest`). 상한이 사는 최대 지표 수: 그 수의 월 비용 ≤ 상한 < 하나 더(`AwsAccountRulesTest`) | 단위 | C-334 |
| T-SV-658 | 발견 전 과금 없음: 목록 호출이 실패한 연결은 CloudWatch를 부르지 않고(`pending`), 실행기 인벤토리는 같은 리전·서비스·필터일 때만 저장 추정에 쓴다(`AwsAccountRunnerTest`). 새 연결 저장: 시험과 같은 발견을 요청 안에서 돌려 상한 초과면 422 `cost_limit`·저장 없음, 발견 실패면 저장·`pending`·`GetMetricData` 0(`AwsAccountsApiIT`) | 단위·통합 | C-334 |
| T-SV-650 | (SEC-141) 비밀 키는 쓰기 전용: 응답은 `secret_set`·`****` 키 id, `secret_enc`는 `v1:` 봉투, 응답·감사 행·서버 로그·가짜 엔드포인트가 받은 요청에 비밀·키 id 0, 비밀 없이 저장하면 저장값 유지(`AwsAccountsApiIT`) | 통합 | C-334, SEC-141 |
| T-SV-651a~c | 실제 SDK 클라이언트 대 가짜 엔드포인트: EC2 태그 필터·`IncludeAllInstances`·검사·이벤트 / MSK `ListClustersV2`·ARN 경로 `ListNodes`·ListMetrics 차원·GetMetricData 차원별 값, 서비스별 SigV4 / 거부 3종 `aws_access_denied`·모르는 키 `aws_auth_failed`, 비밀 없음(`SdkAwsAccountGatewayIT`) | 통합 | C-334, SEC-141 |
| T-SV-652 | (ArchUnit, SEC-141 AWS 갈래) `SdkAwsAccountGateway`의 SDK 호출이 읽기 전용 허용 목록뿐, 쓰기 호출(`terminateInstances`·`deleteCluster`·`putMetricData`) 위반 픽스처를 잡음(`AwsSdkRulesTest`) | 정적 | C-334, SEC-141 |
| T-SV-653a~d | 관리 API: 검증 400(필드·코드)·VIEWER 403 / 연결 시험(계정·단계·발견 수·추정, 틀린 비밀 sts `aws_auth_failed`, 감사) / 생성 201·이름 중복 409·목록·상세 / 삭제 204·행 삭제·실행기 중지·감사(`AwsAccountsApiIT`) | 통합 | C-334 |
| T-SV-654a~b | 실서버 수집: prod 인스턴스만, 호스트 엔터티·별칭·클라우드 태그, impaired 1·CPU 42, MSK 클러스터·브로커·그룹 member_of·주제별 시간 지연 420, 항목 ok, 요청 계수 / 가시성: 팀 태그로 배정된 web-1만 팀 구성원에게, 팀 없는 사용자는 목록 0·상세·MSK 404(`AwsAccountsApiIT`) | 통합 | C-334, C-289 |
| T-SV-655 | 자기 지표 `argos_aws_cloudwatch_metrics_requested_total` = 요청한 메트릭 수(`AwsAccountRunnerTest`, `AwsAccountsApiIT`) | 단위·통합 | C-334 |
| T-SV-656a~b | 템플릿 `ec2_*`·`msk_*` 14종: 수동·서버 범위·`docs/27` 2.2 시리즈·`infra` 라벨, 장애 선언 6종(★)만, 유입 정지는 `flow_watch` 클러스터만 / V047 억제(`msk_cluster_not_active` → 같은 `kafka_cluster`의 다른 MSK·Kafka 템플릿)(`AwsInfraTemplatesTest`) | 단위 | C-334 |
| T-SV-659 | 장애 흐름 종단: `ec2_status_check_failed` 템플릿 규칙이 impaired 인스턴스에 FIRING → EC2 팀 태그로 배정된 팀과 호스트가 붙은 앱 없는 장애(`AwsAccountsApiIT`) | 통합 | C-334, C-337 |

### A.47 호스트·Kafka·AWS 계정 화면과 장애 영향 엔터티, 화면 몫 (ADR-0011 C-333~C-337, SEC-141·142·144 UI 몫, `docs/27` 4장)

설계는 `docs/27` 4장(인프라 영역의 호스트 목록·상세, Kafka 클러스터 목록·상세·컨슈머 그룹, 관리 > 통합의 AWS 계정·Kafka 클러스터·호스트 에이전트 탭, 장애의 영향 엔터티, 템플릿 묶음)과 15 §3.3(영역 메뉴). 서버 몫은 A.44~A.46. 단위는 Vitest(`ui/src/features/hosts`, `ui/src/features/kafka`, `ui/src/features/admin/integrations/InfraIntegrationTabs.test.tsx`, `ui/src/features/incidents/AffectedEntities.test.tsx`, `ui/src/features/alerts/rules/TemplateDrawer.test.tsx`, 픽스처 `ui/src/features/infra/testing/fixtures.ts`), E2E는 `e2e/specs/infra.spec.ts`(스택, 외부망 없음: Kafka는 서버 자신의 닫힌 포트, AWS는 스택 서버의 `argos.testing.aws-endpoint` = 닫힌 루프백 포트). 바뀐 기대(설계 변경 C-333·C-336): `areas.test.tsx` T-UI-150의 인프라 영역 화면 목록과 조회자 메뉴에 `hosts`·`kafka`, `shell.test.tsx` 아이콘 목록, `routes.ts`·XSS 순회 계획(`/admin/integrations` 탭 4개, 새 라우트 5개), `roles.spec.ts` 조회자 메뉴 표, `required/networkAreaChecks.ts` 메뉴 맞춤 목록(`INFRA_AREA_MENU`), 장애 픽스처에 `teams`·`affected_entities`.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-600 | (C-336) 호스트 목록: 상태·출처(에이전트·EC2)·CPU·메모리·디스크·열린 알림, 문제 먼저(상태 순위 내림차순)(`HostsPage.test.tsx`) | 단위 | C-336, C-334 |
| T-UI-601 | (C-336) 검색·출처·태그·환경 필터가 서버 질의와 URL로, 정렬도 URL(`HostsPage.test.tsx`) | 단위 | C-336, F-U14 |
| T-UI-602 | (C-336) URL의 팀이 그 팀 호스트만 남김(`HostsPage.test.tsx`) | 단위 | C-336, C-289 |
| T-UI-603 | (C-336) 호스트 없음: 관리자는 호스트 에이전트 탭 설치 링크, 조회자는 설명만·설치 행동 없음(`HostsPage.test.tsx`) | 단위 | C-336 |
| T-UI-604 | (C-336) 필터 결과 없음은 설치 전 빈 상태와 다른 문구(`HostsPage.test.tsx`) | 단위 | C-336 |
| T-UI-605 | (SEC-60) 수집된 호스트 이름·태그·환경의 XSS 페이로드가 텍스트, 주입 요소 0(`HostsPage.test.tsx`) | 단위 | C-336, SEC-60 |
| T-UI-606 | (C-336) 호스트 상세: 머리·사실, 파일시스템(가득 찬 것 먼저), 실행 안 되는 감시 프로세스, nginx, Java 인스턴스 링크(`HostsPage.test.tsx`) | 단위 | C-336 |
| T-UI-607 | (C-336) 차트가 이 호스트의 호스트 에이전트 시리즈를 질의(`name`·`host` 필터)(`HostsPage.test.tsx`) | 단위 | C-336 |
| T-UI-608 | (C-334) EC2 호스트: 인스턴스 사실, impaired 상태 검사, 예정 이벤트(`HostsPage.test.tsx`) | 단위 | C-334 |
| T-UI-609 | (C-336, SEC-60) 모르는 호스트는 찾을 수 없음, 상세의 수집 이름이 텍스트(`HostsPage.test.tsx`) | 단위 | C-336, SEC-60 |
| T-UI-610 | (C-335) Kafka 클러스터 목록: 닿지 않는 클러스터가 사유와 함께 먼저, 그다음 문제, 열린 알림 수(`KafkaPages.test.tsx`) | 단위 | C-335 |
| T-UI-611 | (C-335) 상태 필터·검색이 URL에 남음(`KafkaPages.test.tsx`) | 단위 | C-335, F-U14 |
| T-UI-612 | (C-335) 클러스터 없음: 관리자는 등록·AWS 링크, 조회자는 설명만·등록 행동 없음(`KafkaPages.test.tsx`) | 단위 | C-335 |
| T-UI-613 | (SEC-60) 수집된 클러스터 이름·환경이 텍스트(`KafkaPages.test.tsx`) | 단위 | C-335, SEC-60 |
| T-UI-614 | (C-335) 클러스터 상세: 닿지 않는 사유, 사실, 열린 알림(`KafkaPages.test.tsx`) | 단위 | C-335 |
| T-UI-615 | (C-335) 브로커(다운 1대, 호스트로 링크), 유입이 멈춘 토픽, 그룹 → 그룹 화면(`KafkaPages.test.tsx`) | 단위 | C-335 |
| T-UI-616 | (C-334) MSK 클러스터: MSK 사실과 CloudWatch 시리즈 질의(`KafkaPages.test.tsx`) | 단위 | C-334, C-335 |
| T-UI-617 | (C-335, SEC-60) 모르는 클러스터는 찾을 수 없음, 브로커·토픽·그룹 이름이 텍스트(`KafkaPages.test.tsx`) | 단위 | C-335, SEC-60 |
| T-UI-618 | (C-335) 컨슈머 그룹: 토픽별 지연(멈춘 토픽 먼저), 사실, 지연 차트(`KafkaPages.test.tsx`) | 단위 | C-335 |
| T-UI-619 | (C-335, SEC-60) 형식이 틀린·모르는 그룹은 찾을 수 없음, 이름이 텍스트(`KafkaPages.test.tsx`) | 단위 | C-335, SEC-60 |
| T-UI-620 | (C-333) 관리 > 통합 탭: 종류가 URL `tab`에 남고 고른 패널만 그림(`InfraIntegrationTabs.test.tsx`) | 단위 | C-333, F-U14 |
| T-UI-621 | (C-334) AWS 계정 목록: 상태·발견 수·상한 안 비용, 리전 상태가 IAM 동작을 이름(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334 |
| T-UI-622 | (C-334) 실행 중 상한: `cost_limited`는 원한 것과 뺀 것을, `pending`은 아직 측정 안 됨을 말함(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334 |
| T-UI-623 | (C-334) 양식 검사는 요청 전, 가짜 키 연결 시험은 번역된 사유와 상세(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334 |
| T-UI-624 | (C-334) 추정이 CloudWatch 주기를 따라 상한과 비교, 422 `cost_limit`은 얼마나 넘는지(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334 |
| T-UI-625 | (SEC-141) 수정은 저장된 비밀 유지: 보이지 않고, 비워 두면 보내지 않으며, 저장된 연결은 그대로 시험(`/{id}/test`)(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334, SEC-141 |
| T-UI-626 | (C-334) 삭제는 계정을 이름하고 먼저 묻는다(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334 |
| T-UI-627 | (C-334) 빈 목록이 AWS 연결을 설명하고 추가를 제안(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334 |
| T-UI-628 | (SEC-60) AWS 탭의 수집 이름·태그·시험 상세가 텍스트(`InfraIntegrationTabs.test.tsx`) | 단위 | C-334, SEC-60 |
| T-UI-629 | (C-335) Kafka 클러스터 탭 목록: 상태, 닿지 않는 클러스터는 사유(`InfraIntegrationTabs.test.tsx`) | 단위 | C-335 |
| T-UI-630 | (C-335) 양식이 bootstrap 서버·SASL 사용자·IAM은 SASL_SSL에서만을 요청 전에 검사(`InfraIntegrationTabs.test.tsx`) | 단위 | C-335 |
| T-UI-631 | (C-335) 연결 시험이 실패한 단계와 번역된 사유를 이름(`InfraIntegrationTabs.test.tsx`) | 단위 | C-335 |
| T-UI-632 | (C-335, SEC-141) 감시 토픽·팀이 요청에, 저장된 비밀번호는 다시 보내지 않음(`InfraIntegrationTabs.test.tsx`) | 단위 | C-335, SEC-141 |
| T-UI-633 | (SEC-60) Kafka 탭의 이름·서버·시험 상세가 텍스트(`InfraIntegrationTabs.test.tsx`) | 단위 | C-335, SEC-60 |
| T-UI-634 | (SEC-142) 호스트 토큰은 발급 때 한 번만, 닫은 뒤 DOM·스토리지·URL에 없음(`InfraIntegrationTabs.test.tsx`) | 단위 | C-336, SEC-142 |
| T-UI-635 | (C-336) 토큰 폐기는 먼저 묻고 서버 호출(`InfraIntegrationTabs.test.tsx`) | 단위 | C-336, SEC-142 |
| T-UI-636 | (C-336) 에이전트로 보고하는 호스트 목록(다운 먼저), 확인 뒤 퇴역(`InfraIntegrationTabs.test.tsx`) | 단위 | C-336 |
| T-UI-637 | (C-336) 퇴역한 호스트를 다시 활성(`InfraIntegrationTabs.test.tsx`) | 단위 | C-336 |
| T-UI-638 | (C-336) 설치 명령·설정은 고른 옵션의 서버 응답, nginx 주소는 요청 전에 화면이 검사(서버 규칙 `HostAgentConfigRenderer.NGINX_URL`과 같은 판정: http·루프백 호스트·선택 포트·경로 문자, 최대 8), 평문 전송은 경고·TLS 옵션 제외(`InfraIntegrationTabs.test.tsx`) | 단위 | C-336 |
| T-UI-639 | (SEC-60) 호스트 에이전트 탭의 호스트 이름·버전·OS가 텍스트(`InfraIntegrationTabs.test.tsx`) | 단위 | C-336, SEC-60 |
| T-UI-640 | (C-337) 장애 상세 "영향": 엔터티마다 그 화면 링크(호스트·클러스터·관계로 찾은 클러스터의 그룹·브로커 → 클러스터·장비·DB), 팀 이름(`AffectedEntities.test.tsx`) | 단위 | C-337, SEC-144 |
| T-UI-641 | (C-337, SEC-60) 클러스터를 모르는 구성원은 Kafka 목록으로, 모르는 종류는 링크 없음, 이름은 텍스트, 팀·엔터티가 없으면 절 없음(`AffectedEntities.test.tsx`) | 단위 | C-337, SEC-60 |
| T-UI-642 | (C-337) 앱 없는 알림·자동 장애는 목록에서 인프라 표지(`AffectedEntities.test.tsx`) | 단위 | C-337 |
| T-UI-643 | (C-337) 앱이 있는 알림 장애는 앱 이름 유지(`AffectedEntities.test.tsx`) | 단위 | C-337 |
| T-UI-644 | (C-333) 템플릿 키 접두사 → 묶음(`db_` 데이터베이스, `host_`·`nginx_` 호스트, `ec2_`, `kafka_`, `msk_`, `ndm_` 네트워크), 나머지는 애플리케이션(`TemplateDrawer.test.tsx`) | 단위 | C-333 |
| T-UI-645 | (C-333) 템플릿 서랍이 묶음마다 제목 있는 절, Kafka 템플릿이 양식을 채움(`TemplateDrawer.test.tsx`) | 단위 | C-333 |
| T-E2E-infra-1 | (C-335·C-336, 스택) 호스트·Kafka 목록이 비었으면 빈 상태, 관리자의 빈 상태 링크가 통합의 호스트 에이전트·Kafka 탭으로 | E2E | C-335, C-336 |
| T-E2E-infra-2 | (C-335, 스택) 닿지 않는 주소(`127.0.0.1:9`)의 Kafka 클러스터: 연결 시험이 사유(unreachable·timeout)와 실패 단계, 저장 뒤 탭 목록·`/kafka` 목록·클러스터 화면에 같은 종류의 사유(등록 때 엔터티 생성), 삭제하면 둘 다에서 사라짐 | E2E | C-335 |
| T-E2E-infra-3 | (C-334·SEC-141, 스택) 가짜 키 AWS 연결 시험이 서버의 실패 사유(번역문, 코드 원문 아님), 저장 없음, 닫은 뒤 비밀이 페이지에 없음 | E2E | C-334, SEC-141 |
| T-E2E-infra-4 | (C-336·SEC-142, 스택) 호스트 토큰은 한 번만: 닫은 뒤·새로 고침 뒤 페이지·스토리지에 없음, 목록 API는 접두사만, 폐기하면 revoked | E2E | C-336, SEC-142 |
| T-E2E-infra-5 | (C-336, 스택) 설치 명령·설정 = 같은 옵션의 `GET /admin/host-agents/config` | E2E | C-336 |
| T-E2E-infra-6 | (C-336, 스택) 조회자는 통합 화면 금지·`/hosts`에 설치 링크 없음 | E2E | C-336 |
| T-E2E-infra-7 | (C-342, 스택, HA-UI) 수집 프로파일 카드에 기본 제공 Default 1행, 설치 안내 원격 모드의 명령·설정 = 같은 `api_url`·`server`·`allow_log_root`의 `GET /admin/host-agents/config`, 방화벽 안내에 API 포트 항목 | E2E | C-342 |

### A.49 보안 점검·서비스 점검 후속: 채널 목적지·번들·에이전트 내려받기·앱 없는 장애 알림·Kafka (ADR-0011 C-339 (4)(6)(7)(8)·C-341 (2)(3)(4), SEC-72·125·144)

설계는 16 §8.6(목적지에 묶인 비밀값), 12 §5.8(새 채널), 17 §6.2(에이전트 내려받기), `docs/install/agent.md` 2장·5장, `docs/install/compose.md` 2장(오프라인 번들), `docs/27` 2.3(`kafka_consumer_lag`)·3.4.4(앱 없는 장애 가시성), 14 §4.13·§4.14. A.48은 같은 회차의 호스트 갈래 몫이다. 바뀐 기대(설계 변경 C-339 (4)): `ChannelSettingsTest.changeKeepsSecrets`는 "포트만 바꾸면 v3 암호 유지"를 단언했으나 이제 SNMP 호스트·포트가 바뀌면 `secret_required`(T-SV-731).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-730 | Telegram `api_base`가 바뀌는 수정에 봇 토큰이 없으면 422 `secret: secret_required`, 같은 목적지(대소문자·끝 `/`·기본 포트 차이)는 토큰 유지, 토큰을 다시 넣으면 수락(`ChannelSettingsTest`) | 단위 | C-339, SEC-125 |
| T-SV-731 | SNMP: PDU·base OID만 바꾸면 커뮤니티·암호 유지, 호스트(대소문자 무시)·포트가 바뀌면 v2c `community`, v3 `auth_passphrase`·(암호가 있던) `priv_passphrase` `secret_required`, 다시 넣으면 수락, 버전 전환은 기존 `required` 규칙(`ChannelSettingsTest`) | 단위 | C-339, SEC-125 |
| T-SV-732 | 템플릿 웹훅 URL이 바뀌면 저장된 '비밀' 헤더 값은 버림: 헤더를 다시 보내지 않거나 비밀 헤더 값이 비면 `headers: secret_required:<이름>`, 값을 넣으면 수락, URL이 같으면 유지(`ChannelSettingsTest`) | 단위 | C-339, SEC-125 |
| T-SV-733 | 목적지 비교: 스킴·호스트 대소문자, 기본 포트(80·443), 경로 끝 `/`는 같은 목적지, 경로·쿼리·사용자 정보·포트가 다르면 다른 목적지, 해석 불가·null은 다름(`ChannelSettingsTest`) | 단위 | C-339 |
| T-SV-734 | 실서버: Telegram `api_base`를 다른 수신기로 바꾸는 PUT은 토큰 없이 422·새 토큰으로 200·시험 전송이 새 수신기의 새 토큰 경로로만 감(옛 수신기 요청 0), 템플릿 웹훅을 다른 URL로 옮기면 비밀 헤더 다시 입력 요구·입력 후 새 수신기가 새 값을 받음, SNMP 포트 변경은 `auth_passphrase` 요구·PDU만 변경은 수락·응답에 암호 없음(`ChannelsApiIT`) | 통합 | C-339, SEC-125 |
| T-SV-740 | 오프라인 번들: 설치된 호스트에서 번들 파일 하나가 `SHA256SUMS`와 다르면 종료 1·그 파일 이름·`.env` 그대로·load/up 없음, 빠진 파일도 종료 1, 되돌린 뒤(`compose.override.yaml` 없이)는 통과(`deploy/compose/test/install.test.sh`, 컨테이너) | 셸 | C-339, SEC-72 |
| T-SV-741 | 공개 SHA-256: `AgentDownloads.published()`의 버전·tarball·jar SHA-256 = 내려주는 파일의 SHA-256·ETag, jar 없는 묶음·자원 없음은 비어 있음(`AgentDownloadControllerTest`), `/about`의 `agent_download` JSON(`LicenseCatalogTest`) | 단위 | C-339, SEC-72 |
| T-SV-742 | 실서버: viewer의 `GET /about` `agent_download` = `/downloads/argos-agent.tar.gz`·`.jar`를 실제로 받아 계산한 SHA-256, 버전 = 서버 버전(`AgentDownloadIT`) | 통합 | C-339, SEC-72 |
| T-SV-743 | `deploy/agent/install.sh --jar-sha256`: 64자리 16진수가 아니면 종료 2, install 외 모드와 함께면 종료 2, 다른 jar는 종료 1·아무것도 바꾸지 않음(설치 디렉터리·설정·토큰 없음), 맞으면 설치·대문자 입력 허용(`deploy/compose/test/agent-install.test.sh`, Debian·Alpine 컨테이너) | 셸 | C-339, SEC-72 |
| T-SV-744 | (SEC-144) 팀의 앱 없는 장애에 붙은 알림: 팀 operator(앱 범위 listed)는 `/overview/alerts`(`team=mine` 포함)·`/alerts/events`·자동 증거에서 보고 ACK 200, 팀 viewer는 보지만 ACK 403, 팀 밖 operator는 목록에 없음·ACK·증거 404·일괄 ACK `not_found`, 관리자는 봄(`ApplessIncidentIT`) | 통합 | C-339, SEC-144 |
| T-SV-745 | `kafka_consumer_lag` 템플릿 = 시간 집계 last·공간 max·창 1분·지속 5분, 마지막 폴에서 풀린 지연은 세지 않고(옛 5분 max는 셈) 남은 지연은 임계 이상(`KafkaTemplatesTest`) | 단위 | C-341 |
| T-SV-746 | 앱 없는 알림 제목은 `- server` 대신 대상(그룹 값을 group-by 순서로 ` / `, env·`db_entity` 제외, 120자·제어 문자 없음): 하나면 그 이름, 여럿이면 최대 3개 + "and N more", Argos 자기 알림은 `server`, 앱 알림은 그대로, 묶음 창에서도 같음(`GrouperTest`) | 단위 | C-341 |
| T-SV-747 | 실서버: 등록 Kafka 클러스터의 브로커가 멈추면 목록 `brokers_up` null, 상세 `brokers[].up` null(알 수 없음)·`last_seen`은 멈추기 전 값(`KafkaCollectionIT` T-SV-628 안) | 통합 | C-341 |
| T-SV-747a | 브로커를 모르는 때 = 마지막 실행이 마지막 성공보다 뒤이거나 성공한 적 없음, 성공했지만 문제를 찾은 폴(critical)·대기(pending)는 아님(`KafkaQueriesUnreachableTest`) | 단위 | C-341 |
| T-UI-650 | 채널 수정 폼: Telegram `api_base`를 입력하면 다시 입력 안내·토큰 전까지 저장 불가·PUT 본문에 토큰과 `api_base`, SNMP는 PDU만 바꾸면 안내 없음·포트를 바꾸면 안내와 두 암호 전까지 저장 불가, 템플릿 웹훅 대상을 바꾸면 안내·비밀 헤더 자리표시 '유지' 없음·값 전까지 저장 불가(`NewChannelForms.test.tsx`) | 단위 | C-339, SEC-125 |
| T-UI-651 | 서버의 422 `secret_required`는 그 필드 아래 "다시 입력" 오류로 보인다(`NewChannelForms.test.tsx`) | 단위 | C-339 |
| T-UI-652 | 설치 명령: 서버가 밝힌 SHA-256이 있으면 `wget` 뒤 `echo '<sha>  argos-agent.tar.gz' \| sha256sum -c -`, `install.sh … --jar-sha256 <sha>`, 업그레이드도 같음, 64자리 16진수가 아니면 넣지 않음, `http:` 출처는 평문으로 판정(`javaagent.test.ts`) | 단위 | C-339, SEC-72 |
| T-UI-653 | 설치 안내 화면: `/about` `agent_download`가 있으면 확인 줄과 `--jar-sha256`, 평문 HTTP 경고, 없으면 "확인 값을 모름" 안내와 확인 줄 없음(`AdminAppsPage.test.tsx`) | 단위 | C-339, SEC-72 |
| T-UI-654 | Kafka 클러스터가 응답하지 않으면(상태 down·`up` null) 브로커 상태 "Unknown"·안내 문구·`data-up=unknown`, "Online" 없음(`KafkaPages.test.tsx`) | 단위 | C-341 |

### A.50 전체 로그 화면·호스트 화면 로그 링크·호스트 에이전트 관리(로그 옵션·조직·만료·다시 묶기)·조직의 호스트 (ADR-0011 C-339 (3)·C-340·C-341 (1), SEC-60, `docs/27` 3.3.9.2·3.3.9.4·3.3.10, 15 §9.10·§9.18)

LOGS-UI 갈래(2026-12-14). 서버 API는 같은 회차 LOGS-HOST·SEC-HOST 갈래의 것을 그대로 쓴다. 바뀐 기대(C-339 (3) "무기한은 명시 선택"): T-UI-634의 두 번째 경우는 "만료 일수를 비우면 `no_expiry: true`"였으나 이제 "만료 없음" 체크박스를 켜야 `no_expiry: true`이고, 일수를 비우면 오류로 요청하지 않는다(T-UI-670).

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-660 | 전체 로그 `/logs`: 전역 `POST /logs/search`·`/histogram`과 같은 범위의 `GET /logs/facets`만 부르고 앱 경로는 부르지 않음, 행마다 원천 칩(번역 이름)과 어디서(호스트 줄 = 호스트 이름, Java 줄 = 앱 이름), 인스턴스 선택 대신 원천·호스트·파일 입력, CSV는 전역 `POST /logs/export`에 같은 필터(`GlobalLogsPage.test.tsx`) | 단위 | C-340 |
| T-UI-661 | 원천·호스트 선택지는 패싯(번역 이름·줄 수, `--log` 이름은 수집 글자이되 test id에 넣지 않음), 고르면 URL `source`·`host`와 요청 `source[]`·`host_entity_id[]`, 파일 접두는 검색 버튼으로 `file`(공백 제거), 필터 지우기는 셋 다 지움, `truncated` 안내, 서버가 거부할 URL 값(대문자·꺾쇠 원천, 숫자 아닌 호스트, 255자 넘는 파일)은 떨어짐(`GlobalLogsPage.test.tsx`) | 단위 | C-340 |
| T-UI-662 | `?host=<id>` 깊은 링크는 `host_entity_id`로 묻고 호스트 선택에 패싯 이름, 패싯에 없으면 `GET /hosts/{id}` 이름. 링크 도우미: 호스트 링크는 범위 유지·`host`, 앱 로그 링크는 줄 시각 ±5분 절대 범위(`GlobalLogsPage.test.tsx`) | 단위 | C-340 |
| T-UI-663 | 호스트 줄 상세: 원천, 파일, 호스트 링크(`/hosts/:id`, 눌러 이동), 속성 키·값 목록이 고정 순서(`http.method`·`http.path`·`http.status`·`nginx.request_time`·`nginx.upstream_*`·`network.client.ip`·`http.user_agent` 다음 나머지 이름순), 스레드·인스턴스·트랜잭션 없음. 전역 화면의 Java 줄은 원천·호스트·속성 없이 스레드와 "애플리케이션 로그 열기"(±5분)(`GlobalLogsPage.test.tsx`) | 단위 | C-340 |
| T-UI-664 | (SEC-60) 호스트 이름·파일 경로·원천 이름·속성 키와 값·패싯 선택지의 XSS 시드가 텍스트로 보이고 주입 요소·속성·실행 0(`GlobalLogsPage.test.tsx`) | 단위 | C-340, SEC-60 |
| T-UI-665 | 앱 로그 `/apps/3/logs`는 앱 경로만 부르고(전역 검색·패싯 0) 인스턴스 선택은 있고 원천·호스트·출처 열은 없음, "전체 로그" 링크가 범위·레벨·검색어를 실어 `/logs`를 열고 그 조건으로 전역 검색(`GlobalLogsPage.test.tsx`) | 단위 | C-340 |
| T-UI-666 | 요청 조립: 전역 요청은 `source`·`host_entity_id`·`file`(공백 제거, 빈 값 없음), 앱 요청은 `host_entity_id`를 보내지 않음(서버 400 회피)(`GlobalLogsPage.test.tsx`) | 단위 | C-340 |
| T-UI-667 | 쓸 수 있는 최근 앱이 없으면 메뉴 "로그"가 흐리지 않고 `/logs`(범위 유지)를 열고 그 화면에서 현재 항목, 최근 앱이 있어도 `/logs`에서는 `/logs`, `menuTarget` 규칙(다른 화면은 바뀌지 않음)(`globalLogsMenu.test.tsx`, 최근 앱 경로는 T-UI-156 그대로) | 단위 | C-340 |
| T-UI-668 | 호스트 하나 머리의 "로그 보기" = `/logs?from=…&host=<id>`, 누르면 전체 로그가 그 호스트로 검색(`HostsPage.test.tsx`) | 단위 | C-340 |
| T-UI-669 | 호스트 토큰 발급에 조직 체크 목록: 고른 조직이 본문 `teams`, 만료 기본 365일, 20개를 고르면 나머지 비활성(`InfraIntegrationTabs.test.tsx`) | 단위 | C-341, C-339 |
| T-UI-670 | 만료 일수를 비우면 오류·요청 0, "만료 없음"을 켜야 `no_expiry: true`(일수 비활성·경고), 일수를 넣으면 `expires_in_days`(`InfraIntegrationTabs.test.tsx`, T-UI-634 두 번째 경우를 이 규칙으로 바꿈) | 단위 | C-339 |
| T-UI-671 | 토큰 표: 조직 이름·묶인 호스트 수·만료("만료 없음" 또는 시각)(`InfraIntegrationTabs.test.tsx`) | 단위 | C-339, C-341 |
| T-UI-672 | 호스트 표의 묶인 토큰(이름·접두, 없으면 "묶이지 않음"), 행 메뉴 "다시 묶기" 확인 대화 상자가 결과를 말하고(풀기/묶기 문구), 취소는 요청 0, 확인은 `{}`(풀기) 또는 고른 다른 활성 토큰 `{token_id}`(지금 토큰·폐기 토큰은 선택지에 없음)(`InfraIntegrationTabs.test.tsx`) | 단위 | C-339, SEC-142 |
| T-UI-673 | 설치 안내의 로그 입력이 설정 요청 `log`(줄마다)·`nginx_access_log`·`nginx_error_log`·`journald=true`·`journald_unit`로 가고, 안내에 `CAP_DAC_READ_SEARCH`(파일이 있을 때만)·`systemd-journal`·디스크 큐(`/var/lib/argos-host-agent`), 저널을 끄면 유닛도 보내지 않음(`InfraIntegrationTabs.test.tsx`) | 단위 | C-340 |
| T-UI-674 | 로그 입력의 서버 규칙(예약 원천·금지 디렉터리·`//`·`..`·첫 디렉터리 와일드카드·255자·목록 사이 같은 경로·유닛 형식·개수)을 브라우저가 먼저 검사해 그 칸 오류·요청 0, 고친 뒤에는 정착한 값만 보냄(거부된 값이 한 번도 나가지 않음), 서버 400의 `log` 필드는 그 칸 오류(`InfraIntegrationTabs.test.tsx`) | 단위 | C-340 |
| T-UI-675 | 조직 관리 "호스트" 탭: 탭 순서, `GET ?kind=host`만, 호스트 링크·`/hosts?team=<이름>` 링크, 검색 → `PUT ?kind=host` 전체 집합 1회, 거절(`not_host`·`too_many`)은 대화 상자 안 이유·선택 유지, 빈 상태(`TeamHostsTab.test.tsx`) | 단위 | C-341 |
| T-UI-676 | (SEC-60) 조직 호스트 탭·선택기의 호스트 이름·환경, 토큰 발급의 조직 이름·토큰 표의 조직·토큰 이름, 다시 묶기 대화 상자의 호스트·토큰 이름이 텍스트(`TeamHostsTab.test.tsx`, `InfraIntegrationTabs.test.tsx`) | 단위 | C-341, SEC-60 |

### A.51 로컬 점검 후속: 차트 스텝·Kafka 그룹 상태 칸·죽은 인스턴스의 수집 중단·꺼진 장비의 이웃·호스트 로그 필터 (ADR-0011 C-345 (2)~(6), 12 §3.11·§4.2, 14 collection-health·`/metrics/query`·`/logs/*`, `docs/25` 2.1, `docs/27` 3.3.10·Kafka 화면)

FIX 갈래(2026-12-14). 바뀐 기대(C-345 (4) "수집 중단은 끝없이 이어지지 않는다"): 단위 `OutagesTest`의 `clipping`(열린 구간은 STALE로 연다), `instanceStartRowsIgnored` → `instanceStartRows`(DOWN 뒤 `start` 행이 오면 구간은 DOWN에서 끝난다, T-SV-023b와 함께), `agentByeIsNoOutage`(앞선 `session_lost` 구간이 DOWN에서 끝남), `busyPeriods`(STALE..DOWN 구간이 DOWN에서 끝남)와 통합 `OutageIT`의 `sessionLost`·`byeIsNoOutage`(새 에이전트가 다시 붙어도 구간은 STALE..DOWN)를 이 규칙으로 바꿨다. 같은 프로세스가 DOWN 뒤 돌아오는 구간(T-ACC-18a·XlogIT·ReportsIT의 DOWN..UP 시드)은 그대로 재접속까지다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-840 | Bye 없이 죽은 인스턴스(STALE → DOWN, 다시 오지 않음)의 구간은 STALE..DOWN이고, 범위 끝까지 열려 있지 않다. DOWN 뒤 범위만 보면 구간 없음(`OutagesTest`) | 단위 | C-345 (4), D-18 |
| T-SV-841 | DOWN 뒤 같은 프로세스(UP 사이에 `start` 행 없음)는 재접속까지, 새 프로세스(`start` 행)는 DOWN까지. 범위 끝에 열린 구간은 범위 뒤 첫 상태·`start` 행이 정한다(같은 프로세스면 범위 끝, 새 프로세스·없음이면 DOWN). `start` 행만으로는 구간이 없다(`OutagesTest`) | 단위 | C-345 (4) |
| T-SV-842 | 보관 표지는 구간을 보관 시각에서(DOWN이 먼저면 DOWN에서), 삭제 표지는 마지막 상태 행에서 닫는다. 바쁨(BUSY) 구간도 같다(`OutagesTest`) | 단위 | C-345 (4), C-320 |
| T-SV-843 | 실제 서버(MutableClock): FakeAgent가 Bye 없이 끊긴 뒤 DOWN까지 시계를 옮기면 화면이 쓰는 `GET /apps/{id}/xlog`의 `meta.outages`와 collection-health의 `outages`가 STALE..DOWN, 새 FakeAgent(새 epoch, `start` 2행)가 붙어도 그대로, DOWN 앞에서 자른 범위는 범위 끝까지(`DeadInstanceOutageIT`, `OutageIT.sessionLost`) | 통합 | C-345 (4), D-18 |
| T-SV-844 | 같은 FakeAgent(같은 epoch)가 DOWN 뒤 다시 붙으면 구간은 STALE..재접속(`start` 1행)(`DeadInstanceOutageIT`) | 통합 | C-345 (4) |
| T-SV-845 | STALE 12초 뒤 보관(`POST /instances/{id}/archive` 204, 상태 전이 없음)하면 구간은 STALE..`archived_at`, 삭제(`DELETE /instances/{id}` 204) 뒤에는 XLog·collection-health 구간 없음(`DeadInstanceOutageIT`) | 통합 | C-345 (4) |
| T-SV-846 | 수집을 끈 장비(`PUT /admin/network/devices/{id}` `enabled: false`)는 노드로 남고 그 장비가 본 LLDP 링크·미등록 이웃(`lobby-phone`)은 지도에 없으며 `neighbors_stale`은 false, 켜진 장비 사이 링크는 그대로, 다시 켜면 링크가 돌아온다(`TopologyFacilityIT`) | 통합 | C-345 (5) |
| T-SV-847 | 로그 범위: 호스트 필터는 보는 호스트에서 도는 인스턴스(runs_on) 중 보는 앱의 인스턴스 id를 더하고(보지 않는 앱·보지 않는 호스트·필터 없음은 빈 집합, 관리자는 전부), 커서 다이제스트에 들어간다(`LogsServiceTest`) | 단위 | C-345 (6), C-340 |
| T-SV-848 | 실제 서버: Hello `host`가 `logs-host-1`인 FakeAgent의 Java 줄이 `POST /logs/search`·`/histogram`·`/export`의 `host_entity_id` 필터에 호스트 줄과 함께 나오고(다른 호스트에서 도는 앱의 줄은 아님), 히스토그램 합 = 검색 행 수, 그 앱을 보지 않는 조직 구성원은 호스트 줄만, 바깥 사용자는 0(`HostLogsIT`) | 통합 | C-345 (6), C-340, C-289 |
| T-SV-849 | 자동 스텝은 시리즈의 수집 간격 아래로 내려가지 않는다: 원본 5분·1시간 범위에서 15초 간격 → 30초, 30초 → 30초, 45초 → 1분, 간격 모름·10초 → 10초, 6시간은 300버킷 상한대로 5분, 명시 스텝은 그대로(`MetricQueryPlannerTest`). T-SV-849a 잰 간격 = 간격 90번째 백분위, 간격 3개 미만·0 이하는 모름, 최대 1일 | 단위 | C-345 (2) |
| T-SV-849a | 측정한 수집 간격: 간격 3개 이상의 90번째 백분위 간격, 그보다 적거나 0 이하면 없음, 최대 하루(`MetricQueryPlannerTest`) | 단위 | C-345 |
| T-SV-850 | 실제 서버: 15초 간격 `host_memory_utilization`과 30초 간격 `host_http_check_up` 5분 범위를 스텝 없이 `POST /metrics/query`하면 둘 다 `step_seconds` 30·10칸·빈 칸 0, 명시 `10s`는 그대로 10초(30칸, 빈 칸 있음)(`MetricStoreIT`) | 통합 | C-345 (2), D-09 |
| T-UI-710 | Kafka 클러스터의 소비 그룹 표: 상태 칸에는 상태 문자열만(한 줄, 문제 표시 없음), 문제는 따로 "진행" 칸(멈춤·멤버 없이 지연은 빨강, 소비 중은 흐림, 모름은 대시)(`KafkaPages.test.tsx`) | 단위 | C-345 (3) |

### A.52 호스트 에이전트 상위 프로세스·HTTP 검사·사용자 지표·자기 상태, 서버 몫 (ADR-0011 C-342 표지·C-343 (1)~(4), SEC-143, `docs/27` 3.3.12)

HA-DATA 갈래(2026-12-14). 지표 이름은 실제 otelcol-contrib 0.166.0 바이너리(리포 시험이 고정한 이미지 다이제스트)를 작은 설정으로 돌려 파일 내보내기로 받은 것이다. 시험 픽스처 `HostPipelineRequests`(testFixtures)가 그 모양(속성·종류·시간성)을 그대로 만든다. 단위 시험은 `:server:test`, 실서버 시험은 `HostAgentPipelinesIT`(`:server:integrationTest --tests '*HostAgentPipelinesIT'`, 실제 PG·CH + OTLP TLS 수신). 번호 T-SV-817~819·828~839는 쓰지 않았다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-800 | `argos.pipeline` 없음·`host`는 호스트 지표, `top`·`check`·`custom`·`self`는 각 파이프라인, 그 밖은 모름. 설정 표지는 `0`·`[1-9][0-9]{0,9}`(≤ 2^31−1)와 `remote`·`local`만, 틀리면 없음(`HostPipelinesTest`) | 단위 | C-342, C-343 |
| T-SV-801 | 호스트의 리소스를 파이프라인으로 나눔: `top` 리소스는 호스트 변환에 가지 않고, 호스트 속성(env 등)은 `custom` 리소스에서 읽지 않으며, `custom`만 담은 요청은 따로 셈(`HostPipelinesTest`) | 단위 | C-343 |
| T-SV-802 | (SEC-143) 프로세스 이름 = `process.executable.name`, 없으면 `process.command` 첫 낱말의 기본 이름, 제어 문자 제거·128자(서로게이트를 자르지 않음). pid·명령줄·경로·소유자 값이 어떤 행에도 없음(`TopProcessesTest`) | 단위 | C-343 (1) |
| T-SV-803 | 같은 이름을 합침(수, 상태별 CPU 합 × 100, RSS 합), CPU 상위 n과 메모리 상위 n의 합집합, `argos.top.limit`(기본 20·최대 50), 한 요청의 두 스크레이프는 시각별로 따로, CPU 값이 없으면 NaN(`TopProcessesTest`) | 단위 | C-343 (1) |
| T-SV-804 | `httpcheck.status`의 상태 분류 점에서 `host_http_check_up`(100~399면 1)·`host_http_check_status`(응답 분류의 코드, 연결 오류 0)·`httpcheck.duration`에서 `host_http_check_duration_ms`, `httpcheck.error`(URL을 담은 메시지)는 읽지 않음(`HttpChecksTest`) | 단위 | C-343 (2) |
| T-SV-805 | `argos.check`가 없거나 이름 규칙 밖인 점은 버리고 셈, 21번째 검사부터 버림, `http_check.*` 이름도 받음(`HttpChecksTest`) | 단위 | C-343 (2) |
| T-SV-806 | 이름 `custom_<정리>`(115자), 라벨 키 정리(숫자 시작 `_`, 예약 엔터티 태그·`service_name`은 `tag_<키>`), `service.name` → `service_name`, 라벨 10개·값 128자 초과 점은 사유별로 버림(`CustomMetricsTest`) | 단위 | C-343 (3) |
| T-SV-807 | gauge → gauge, delta sum → counter, 누적 단조 sum → 증가량 counter(첫 값 기준만, 감소·새 시작은 다시 기준), 누적 비단조 → gauge, 히스토그램·지수 히스토그램 → `_count`·`_sum`(+ max가 있으면 `_max`), summary는 `host_custom_unsupported`(`CustomMetricsTest`) | 단위 | C-343 (3) |
| T-SV-808 | 0.166.0 내부 텔레메트리: `otelcol_exporter_queue_size`·`_capacity` → `host_agent_queue_size`·`_capacity`·`_percent{exporter,signal}`, `otelcol_process_memory_rss` → `host_agent_memory_bytes`, `otelcol_process_uptime` → `host_agent_uptime_seconds`, 다른 이름(`otelcol_exporter_sent_*`·`up`·`scrape_*`)은 무시, `_total`·단위 접미사 변형도 받음(`SelfTelemetryTest`) | 단위 | C-343 (4) |
| T-SV-809 | `otelcol_exporter_send_failed_*`·`otelcol_receiver_refused_*` → 신호별 `host_agent_send_failed`·`host_agent_refused` counter: 누적값의 증가량을 내보내기·주소·오류 종류에 걸쳐 합함, 첫 보고는 기준만(`SelfTelemetryTest`) | 단위 | C-343 (4) |
| T-SV-810 | 템플릿 `http_check_down`: `host_http_check_up` 1분 최댓값 < 1이 1분, critical, 장애 선언, group-by host·check(`HostTemplatesTest`) | 단위 | C-343 (2) |
| T-SV-811 | 템플릿 `host_agent_log_queue_filling`(`host_agent_queue_percent{signal=logs}` 1분 최솟값 > 50이 10분, warning)과 `host_agent_send_failing`(`host_agent_send_failed` 5분 합 > 0, warning), 둘 다 장애 없음(`HostTemplatesTest`) | 단위 | C-343 (4) |
| T-SV-812 | V053이 기본 호스트 다운 억제의 대상 값에 세 템플릿을 더함(V049·V051 값 유지, 다시 돌려도 중복 없음)(`HostTemplatesTest`, 실서버는 T-SV-827) | 단위 | C-343 |
| T-SV-813 | `HostProcessWriter`: 행이 `host_processes` 열 순서의 RowBinary 블록 하나로 가고, 실패하면 같은 블록을 다시 보내고, 큐가 차면 거절 수를 돌려줌(`HostProcessWriterTest`) | 단위 | C-343 (1) |
| T-SV-814 | `custom_` 시리즈는 호스트 에이전트 몫(전체의 절반)에 세지만 호스트당 몫은 따로(`cap_custom_entity`), 서로 다른 이름 상한(`custom_name_limit`), 24시간 만료가 세 계수를 함께 줄임(`CustomSeriesCapTest`) | 단위 | C-343 (3) |
| T-SV-815 | 받아들인 보고의 설정 표지가 기록 스레드의 flush에서 한 번만 리스너로 감, 같은 값은 다시 보내지 않음, 리스너가 실패하면 다음 flush에서 다시(`HostAgentTrackerSettingsTest`) | 단위 | C-342 |
| T-SV-816 | 검사 보기: up은 마지막 값, since는 현재 상태가 시작된 분(창 시작부터 값이 있고 같으면 창 시작·`since_window_start`, 새 검사는 T-SV-879), 3분 동안 값이 없으면 stale, 값이 하나도 없으면 up·since null(`HostAgentDataControllerTest`) | 단위 | C-343 (2) |
| T-SV-879 | (FIX2) 새 검사의 since: 창 중간에 처음 값이 온 up·down 검사는 그 첫 분(`since_window_start` false, 중간 빈 분 무시), 변화가 있으면 마지막 변화의 분, 창 시작 뒤 3분까지 빈 앞쪽은 창 전체(창 시작·true), 4분이면 첫 값(`HostAgentDataControllerTest`) | 단위 | C-343 (2) |
| T-SV-820 | 실서버: `top` 리소스(pid·명령줄·소유자·경로 포함) → `host_processes` 행(이름·수·CPU·RSS), `GET /hosts/{id}/processes` cpu·memory 정렬, 오래된 `at`은 `snapshot_at` null, `sort=pid` 400, 다른 호스트 404, `host_process_*` 시리즈 없음(`HostAgentPipelinesIT`) | 통합 | C-343 (1) |
| T-SV-821 | 실서버: `check` 리소스 → 세 지표, 잘못된 이름 점은 부분 성공 거절, `GET /hosts/{id}/checks` 두 검사(`HostAgentPipelinesIT`) | 통합 | C-343 (2) |
| T-SV-880 | (FIX2) 실서버: 방금 보낸 두 검사(up·down)의 `since`가 그 점의 분(12시간 창 시작 아님), `since_window_start` false, API 경로·저장소 경로 둘 다(`HostAgentPipelinesIT`) | 통합 | C-343 (2) |
| T-SV-881 | 살아 있는 시리즈의 저장된 `last_seen` 지연이 조회 여유(65분)보다 작다: 1분마다 확인하고 1시간 앞서면 쓰며, 쓰기 실패는 다음 확인에 다시(`SeriesRegistryTest`) | 단위 | C-345 |
| T-SV-822 | 실서버: `custom` 리소스 → `custom_jobs_queue_depth{queue,service_name}`, summary는 거절 1, 호스트당 상한(시험 10)을 넘는 시리즈는 버림, `POST /metrics/query`로 조회(`HostAgentPipelinesIT`) | 통합 | C-343 (3) |
| T-SV-823 | 실서버: `self` 리소스 → 대기열 % 50, `host_agent_send_failed{signal=metrics}` 15, 가동 시간, `GET /hosts/{id}/agent-health`(`HostAgentPipelinesIT`) | 통합 | C-343 (4) |
| T-SV-824 | 실서버: 내보내기의 설정 표지가 `host_agent_sync.reported_version`·`reported_mode`에 쓰이고, 바뀌면(local·0) 바뀐 값으로(`HostAgentPipelinesIT`) | 통합 | C-342 |
| T-SV-825 | 실서버: 모르는 `argos.pipeline` 리소스는 부분 성공 거절, 그것만 보낸 호스트는 엔터티가 생기지 않음(`HostAgentPipelinesIT`) | 통합 | C-343 |
| T-SV-826 | (SEC-143) 실서버: 프로세스 센티널(명령줄·소유자·경로)과 검사 URL이 PG `argos` 스키마 모든 테이블의 행 텍스트·CH 모든 String 열·서버 로그(토큰 포함) 어디에도 없음(`HostAgentPipelinesIT`) | 통합 | C-343, SEC-143 |
| T-SV-827 | 실서버: V053 뒤 기본 억제 규칙 대상에 `http_check_down`·`host_agent_log_queue_filling`·`host_agent_send_failing`(`HostAgentPipelinesIT`) | 통합 | C-343 |

### A.53 호스트 에이전트 원격 설정·데이터 화면: 프로파일·할당·토큰 기본값·원격 설치 안내, 호스트 목록·호스트 화면 (ADR-0011 C-342·C-343·C-344·C-345 (1), SEC-60·SEC-142, `docs/27` 3.3.11~3.3.13·§4, 15 §9.10)

HA-UI 갈래(2026-12-14). 서버 API는 같은 회차 HA-SETTINGS·HA-DATA·HA-LOGS 갈래의 것을 그대로 쓴다(생성 타입 `schema.ts`). 시험 파일은 `ui/src/features/admin/integrations/HostAgentProfiles.test.tsx`(T-UI-677~697)와 `ui/src/features/hosts/HostAgentSections.test.tsx`(T-UI-698~709). 서버 응답은 스텁(`installApiStub`)이고 서버 규칙(옵션 문제·경고, 저장 400 `options[<줄>]`, 409 `version_conflict`·`already_exists`·`invalid_state`/`in_use`, 원격 설정 생성기의 `api_url`·`allow_log_root`·`allow_log_pattern` 규칙)은 서버 시험이 본다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-677 | 옵션 빌더: 입력 칸 → 서버 정규화 순서의 옵션 줄(`--env`, `--top-processes`, `--process`, `--nginx-status-url`, `--log`, `--nginx-access-log`, `--nginx-error-log`, `--journald[=유닛]`, `--http-check`, `--custom-metrics-otlp`, `--custom-metrics-statsd`), 줄마다 어느 칸에서 왔는지 기억, 빈 입력은 빈 텍스트(`profileOptions`) | 단위 | C-342 |
| T-UI-678 | 저장된 줄 → 입력 칸(`--process 이름=^이름$`은 이름만, `--log 경로=file`은 경로만), 모르는 줄은 "그 밖의 옵션 줄"에 그대로, 다시 만들어도 같은 옵션(`profileOptions`) | 단위 | C-342 |
| T-UI-679 | 서버 문제·경고(줄 번호)가 그 줄의 칸으로, 줄 0·범위 밖은 전체 알림으로, 저장 400의 `options[<줄>]` 상세는 미리 보기 문구가 있으면 그 문구로(`profileOptions`) | 단위 | C-342 |
| T-UI-680 | 프로파일 표: 기본 제공 Default가 첫 줄·"기본 제공"·"by Argos", 버전 `vN`·설명·바꾼 사람, Default는 삭제 메뉴 없음 | 단위 | C-342 |
| T-UI-681 | 새 프로파일: 입력 칸 → 정착한 텍스트 한 번에 미리 보기 요청(키 입력마다가 아님), 옵션 줄·호스트가 만들 설정 표시, 저장 본문 `{name, description, options}`, "버전 1로 저장" | 단위 | C-342 |
| T-UI-682 | 서버가 찾은 문제가 그 줄의 칸에 `줄 N: 문구`(data-line·data-code)로, 다른 칸에는 없음, 문제 수 알림과 저장 비활성, 고치면 사라지고 저장 가능 | 단위 | C-342 |
| T-UI-683 | 경고(`log_root_not_default`)는 칸에 표시하되 저장을 막지 않음, 저장 뒤 알림에 저장 시점 `warnings`를 줄과 함께 다시 나열 | 단위 | C-342 |
| T-UI-684 | 편집: 저장된 줄이 칸으로(환경·프로세스·로그·저널 유닛), 메타 줄(버전·바꾼 사람·쓰는 호스트·토큰 수), 저장 본문에 연 시점 `version` | 단위 | C-342 |
| T-UI-685 | 그 사이 다른 사람이 바꾸면 409 `version_conflict` → 충돌 알림·저장 비활성, "다시 불러오기"가 새 버전·내용·바꾼 사람을 보여 주고 그 버전으로 저장 | 단위 | C-342 |
| T-UI-686 | 저장 400 `options[2]`(duplicate)가 그 줄의 칸에, 409 `already_exists`는 이름 칸에 "이미 있는 이름" | 단위 | C-342 |
| T-UI-687 | 삭제는 확인 뒤에만 요청, 409 `in_use`는 대화 상자 안에 이유, 다시 확인하면 삭제·대화 상자 닫힘 | 단위 | C-342 |
| T-UI-688 | 프로파일 행 "호스트에 할당": 호스트 목록(지금 프로파일·출처·상태), 거르기·"보이는 것 선택"·선택 수, 한 요청 `{entity_ids, profile_id}`, "N개 바뀜 / 전체" | 단위 | C-342 |
| T-UI-689 | 보고 호스트 카드의 "프로파일 할당": "자기 프로파일 없음"이면 `profile_id` 없이 보내 할당 해제, 선택 지우기는 제출 비활성 | 단위 | C-342 |
| T-UI-690 | 토큰 발급에 기본 프로파일(`default_profile_id`), 기본 제공 Default를 고르면 보내지 않음, 발급 토큰이 저장소·URL에 없음 | 단위 | C-342, SEC-142 |
| T-UI-691 | 토큰 표의 기본 프로파일 칸, 행 메뉴 "기본 프로파일…" 확인 대화 상자(영향 문구), Default를 고르면 `PUT …/default-profile` 본문 `{}` | 단위 | C-342 |
| T-UI-692 | 보고 호스트 표의 설정 칸(적용 vN·거부 vN, 거부는 힌트에 이유), 고정 버전보다 오래된 에이전트에 "Outdated" | 단위 | C-342, C-345 (1) |
| T-UI-693 | 설치 안내 "원격 설정": Argos 주소 없이는 요청 0·안내, 주소·허용 로그 루트·패턴·거부 기능·프로파일이 설정 요청 `api_url`·`allow_log_root`·`allow_log_pattern`·`deny_remote`·`profile_id`로(수집 옵션은 보내지 않음), 명령과 프로파일 설정 표시, 로컬로 돌아가면 기존 입력 그대로 | 단위 | C-342 |
| T-UI-694 | 서버 규칙과 같은 클라이언트 검사(`api_url` 형식·http는 평문만, 로그 루트 금지 경로, 와일드카드뿐인 패턴)로 요청 전에 칸에 표시, 서버가 그래도 거부한 값은 그 칸에 | 단위 | C-342 |
| T-UI-695 | `--telemetry-port`: 1024~65535(4317·4318 제외) 아니면 칸 오류·요청 안 함·명령 없음, 맞으면 두 모드 모두 설정 요청 매개변수 `telemetry_port`, 명령·설정은 서버 응답 그대로(브라우저가 플래그를 더 넣지 않음, 한 번), 서버 400 `telemetry_port`는 그 칸 오류(페이지 오류 아님)(WRAP 2026-12-15에 바뀐 기대) | 단위 | C-345 (1) |
| T-UI-696 | 방화벽 안내(수집기 포트, 원격 모드에서만 API 포트 항목), `--upgrade` 한 줄 명령, 지원 OS 표(Amazon Linux 2 행 `caps=none` 제약) | 단위 | C-342, C-345 (1) |
| T-UI-697 | 프로파일 이름·설명·바꾼 사람·미리 보기 줄과 설정·보고 호스트의 이름·버전·프로파일·거부 이유·할당 목록이 텍스트로(주입 요소 0, 스크립트 실행 0) | 단위 | SEC-60 |
| T-UI-698 | 호스트 목록 설정 칸(적용 vN, 거부 vN + 힌트에 호스트의 이유)과 에이전트 버전 칸의 "Outdated" | 단위 | C-342, C-345 (1) |
| T-UI-699 | 호스트 에이전트가 없는 호스트는 설정 상태·Outdated 표시 없음 | 단위 | C-342 |
| T-UI-700 | 호스트 화면 설정 카드: 프로파일·출처(토큰 기본값)·대기 상태·원하는 버전 대 적용 버전·데이터의 버전·모드·마지막 동기화·로컬 정책 항목, 에이전트 버전 Outdated(머리 사실에도) | 단위 | C-342, C-345 (1) |
| T-UI-701 | 거부 버전의 이유 문단, 적용 0은 "없음", `caps=none`이면 권한 없음 경고(Amazon Linux 2) / 한 번도 동기화하지 않은 호스트의 설명·정책 미보고·출처 Default | 단위 | C-342 |
| T-UI-702 | 에이전트 자기 상태: 메모리·가동 시간, 신호별 송신 포기 수(0이 아니면 표시), 대기열 표의 80% 이상 채움 경고 / 5분간 자기 지표가 없으면 경고·값 대시 | 단위 | C-343 (4) |
| T-UI-702a | (FIX2) 대기열 양의 단위: 로그 대기열(바이트 단위 큐)은 `922MiB / 1GiB`처럼 바이트 형식, 원래 바이트 수 없음, 지표 대기열(요청 수)은 `1 / 100`, 메모리 `120MiB`; 행은 `data-signal`로 찾음 | 단위 | C-343 (4) |
| T-UI-703 | 상위 프로세스: 이름별 행(CPU 순), 첫 요청 `sort=cpu`·`at` 없음, "메모리"를 누르면 `sort=memory`, 스크레이프 시각 표시 | 단위 | C-343 (1) |
| T-UI-704 | 시각 선택: 8일 안이면 그 시각 `at`으로 요청, 8일보다 이전은 오류·요청 0, "지금"이 `at` 없이 되돌림, 스냅숏 없음·빈 목록 문구 | 단위 | C-343 (1) |
| T-UI-705 | HTTP 검사 표: 정상·실패 상태, 상태 0은 "응답 없음", 창 전체 같은 상태는 "12시간 넘게", stale은 "결과 없음" | 단위 | C-343 (2) |
| T-UI-706 | 로그 원천 표: 설정 대 수신(옵션 이름·상태·줄 수), 조용한 설정 원천(silent·not_seen) 강조(data-quiet)와 개수 경고, 설정되지 않은 수신 원천은 강조·개수 밖, 파일 수와 힌트의 파일 이름, 잘림 안내 | 단위 | C-344 |
| T-UI-707 | 호스트 에이전트가 없는 호스트에는 다섯 카드가 없고 네 API 요청도 0 | 단위 | C-342 |
| T-UI-708 | 호스트 에이전트 호스트는 프로세스 다음에 설정·자기 상태·상위 프로세스·HTTP 검사·로그 원천 순, "로그 보기" 링크 유지 | 단위 | C-342, C-340 |
| T-UI-709 | 설정(프로파일·이유·동기화 스크립트·정책 키와 값)·자기 상태(내보내기·신호)·프로세스 이름·검사 이름·로그 원천(이름·경로·옵션·상태·파일)·에이전트 버전이 텍스트로(주입 요소 0, 스크립트 실행 0) | 단위 | SEC-60 |

### A.54 명령 한 줄 설치: 등록 코드, 서버 몫 (ADR-0011 C-346, SEC-147, `docs/27` 3.3.14)

EN-SERVER 갈래(2026-12-16). PG V054(`enrollment_codes`·`enrollment_uses`), 관리 API `/api/v1/admin/enrollment-codes`, 교환 `POST /api/v1/enroll`, 서버가 주는 설치 파일(`/install/host.sh`·`/install/java.sh`·`/downloads/argos-host-agent.tar.gz`·`/downloads/host-agent/<파일>`). 통합 시험은 `server/src/integrationTest/java/io/argos/server/enrollment/EnrollmentIT.java`(실제 PostgreSQL·ClickHouse, 마스터 키 있는 서버, 시험 시계), 보안 시험은 `server/src/securityTest/java/io/argos/server/security/enrollment/EnrollmentSecurityTest.java`, 단위 시험은 `EnrollmentCodesTest`·`InstallFilesControllerTest`·`CsrfFilterTest`·`SecretFieldTest`와 build-logic `HostAgentBundleTest`. 부트스트랩 스크립트 자체(T-SV-930~949)는 EN-INSTALL 갈래의 것이다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-900 | V054: 두 테이블과 권한(argos_app DML, argos_backup SELECT), 코드는 SHA-256과 12자 접두사만(평문 열 없음), 종류 제약(호스트 코드에 앱 불가)(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-901 | 코드 형식 `argos_e_` + base32 32자(160비트, 알파벳 전부 사용, 2,000개 중복 0), 형식 검사, 표시 접두사 12자, 형식이 틀린 값은 접두사도 `argos_e_****`(`EnrollmentCodesTest`) | 단위 | C-346, SEC-147 |
| T-SV-902 | 만들기: 관리자만(운영자 403), 기본 50회·24시간, 이름·사용 수·만료·팀(없음·21개)·프로필·종류·`api_url`(http는 평문 수집기만, 셸 문자 거부)·호스트 코드의 `app_id`·`run_as_user`는 400과 그 칸, 201에 코드 한 번과 두 설치 명령, PG에는 해시만(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-903 | 설치 명령: host.sh·java.sh에 `--url`·`--code`, Java는 `--user`, 사설 CA 변형은 `curl --cacert /path/to/argos-ca.pem`과 `--ca-file`, URL 끝 `/` 제거·검사, root·이상한 사용자 이름 거부(`EnrollmentCodesTest`) | 단위 | C-346 |
| T-SV-904 | 활성 코드 100개 상한: 101번째는 409 `invalid_state`(detail `enrollment_codes: active_limit`)(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-905 | 목록: 최신 순, `?kind=` 거르기(그 밖의 값 400), 상태 active·exhausted·revoked·expired, 코드 원문 없음, 운영자 403(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-906 | 취소: 200과 상태 revoked, 이후 교환은 401 `revoked`, 이미 발급한 호스트 토큰은 그대로 유효, 감사 `ENROLLMENT_CODE_REVOKED`(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-907 | 호스트 코드로 두 호스트 이름 교환 → 서로 다른 호스트 토큰(이름 `<코드 이름>/<호스트>`, 코드의 팀·기본 프로필), 각 토큰의 OTLP 지표 수락과 그 토큰으로 호스트 묶기, 응답 필드(수집 주소·TLS·묶음 SHA-256·수집기 버전·패키지 파일·SHA-256·서버 보유 여부)(`EnrollmentIT`) | 통합 | C-346, C-339 |
| T-SV-908 | 이미 다른 토큰에 묶인 호스트 이름: 새 토큰과 `bound_to_other_token: true`, 그 토큰의 보고는 거절(자동 다시 묶기 없음), 사용 기록 결과 `bound_to_other_token`(`EnrollmentIT`) | 통합 | C-346, C-339 |
| T-SV-909 | 거부: 모르는·형식이 틀린 코드 401 `unknown`, 소진 401 `exhausted`, Java 코드를 호스트 부트스트랩이 쓰면 400 `enroll_kind_mismatch`(사용 수 그대로)(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-910 | Java 코드: 만들 때 앱 토큰 1개(앱 활성 수 +1), 활성 동안 마스터 키 봉투(`v1:`), 교환마다 같은 토큰·앱·환경·에이전트 tarball·jar SHA-256·버전, 소진되면 봉투를 곧바로 지움, 토큰은 계속 유효(`EnrollmentIT`) | 통합 | C-346, SEC-147 |
| T-SV-911 | 앱 활성 토큰 5개면 Java 코드 409 `token_limit`, 없는 앱 400, Java 코드에 팀 400(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-912 | 만료된 Java 코드: 다음 읽기(목록)에서 봉투를 지움, 교환 401 `expired`(`EnrollmentIT`) | 통합 | C-346, SEC-147 |
| T-SV-913 | 실패 카운터: 주소별 1분에 10번 거부되면 10분 차단(그 주소는 맞는 코드도 429와 `Retry-After`), 다른 주소·1분에 흩어진 거부는 차단 없음, 10분 뒤 풀림(`EnrollmentCodesTest`, `EnrollmentIT`) | 단위·통합 | C-346, SEC-147 |
| T-SV-914 | 감사: `ENROLLMENT_CODE_CREATED`·`ENROLLMENT_USED`(교환마다)·`ENROLLMENT_REFUSED`(주소·사유별 1시간 1행, 차단은 `blocked`)(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-915 | 교환 응답: 한 줄 JSON, 값에 따옴표·역슬래시·공백·줄바꿈 없음, `Cache-Control: no-store`, `Set-Cookie` 없음, CSRF 토큰·세션 없이(교차 사이트 요청도) 동작(`EnrollmentIT`) | 통합 | C-346, SEC-147 |
| T-SV-916 | 설치 스크립트: `/install/host.sh`·`/install/java.sh`가 빌드가 넣은 부트스트랩(text/plain, ETag·304, no-cache, HEAD 본문 없음), 빌드에 없으면 404, 실서버에서 로그인 없이 받음, 다른 경로는 404이고 UI 페이지가 아님(`InstallFilesControllerTest`, `EnrollmentIT`) | 단위·통합 | C-346 |
| T-SV-917 | 호스트 에이전트 묶음: `argos-host-agent/` 아래 5개, 실행 파일 0755·나머지 0644, 소유자 0·이름 없음, 시각은 SOURCE_DATE_EPOCH(없으면 1980-02-01), 같은 입력이면 같은 바이트; 서버가 받은 묶음의 SHA-256 = 교환 응답 = `GET /api/v1/about` `host_agent_download`(`HostAgentBundleTest`, `InstallFilesControllerTest`, `EnrollmentIT`) | 단위·통합 | C-346 |
| T-SV-918 | 고정 패키지 목록: 빌드가 `deploy/host-agent/install.sh`의 `COLLECTOR_VERSION`과 `SHA256_<ARCH>_<FORMAT>` 4개에서 뽑음(없거나 두 번이면 빌드 실패), 서버의 목록 해석은 다른 줄이 있으면 무효(`HostAgentBundleTest`, `InstallFilesControllerTest`) | 단위 | C-346 |
| T-SV-919 | `/downloads/host-agent/<파일>`: 고정 이름이고 내용 SHA-256이 고정값일 때만 제공, 모르는 이름·다른 내용·없는 파일·디렉터리 미설정은 404, 바뀐 파일은 다시 해시(`InstallFilesControllerTest`) | 단위 | C-346, SEC-147 |
| T-SV-920 | 끝난 지 90일 지난 코드는 사용 기록과 함께 삭제, 그 전에는 남김(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-921 | CSRF: `POST /api/v1/enroll`만 면제(쿠키·헤더 없이, 교차 사이트도), 다른 메서드·철자·하위 경로·관리 API는 검사(`CsrfFilterTest`) | 단위 | C-346, SEC-147 |
| T-SV-922 | 마스터 키 회전·검증: `enrollment_codes.app_token_enc`(AAD `enrollment_codes:app_token_enc:<코드 id>`)가 `secrets rekey`·`verify` 대상(`SecretFieldTest`, `AdminCliSecretsIT`) | 단위·통합 | C-346, SEC-147 |
| T-SV-925 | 사용 기록: 최신 순, 호스트 이름·결과·CPU·엔터티 id(부호 없는 문자열), 최근 200개(`EnrollmentIT`) | 통합 | C-346 |
| T-SV-926 | 교환 본문 검사: `host_name`(호스트 코드 필수, a-z 0-9 . _ -)·`arch`(amd64·arm64)·`package`(rpm·tar.gz)·`os` 형식이 틀리면 400 `invalid_request`, 실패 카운터와 사용 수에 세지 않음(`EnrollmentIT`) | 통합 | C-346 |
| T-SEC-147a | 실서버: 코드·호스트 토큰·앱 토큰이 `pg_dump`(데이터 전체)·감사 행 어디에도 평문으로 없음(표시 접두사만)(`EnrollmentSecurityTest`) | 보안 | SEC-147 |
| T-SEC-147b | 실서버: 위 코드·토큰이 서버 로그에 없음(`EnrollmentSecurityTest`) | 보안 | SEC-147 |
| T-SEC-147c | 교환은 세션을 쓰지 않음(Set-Cookie 없음, no-store, nosniff, 세션 쿠키가 있어도 코드가 아니면 401), 관리 API는 로그인 없이 401·운영자·뷰어 403·CSRF 없거나 교차 사이트면 403, 실제 관리자 로그인 세션은 CSRF 토큰과 함께 201·없이 403(`EnrollmentSecurityTest`) | 보안 | SEC-147 |
| T-SEC-147d | 한 주소의 거부 10번 → 맞는 코드도 429 `rate_limited`·`Retry-After`, 거부 감사는 주소·사유별 1행이고 코드 원문 없음(`EnrollmentSecurityTest`) | 보안 | SEC-147 |
| T-SEC-147e | 설치 파일 엔드포인트는 네 경로만: 경로 탈출(`..`, 인코딩된 `/`), 대소문자·접미사 변형, 디렉터리에 있지만 고정 목록에 없거나 내용이 다른 파일, 쓰기 메서드는 400·403·404·405이고 다른 파일·UI 페이지를 주지 않음(`EnrollmentSecurityTest`) | 보안 | SEC-147 |
| T-SEC-147f | Java 코드의 앱 토큰 봉투는 그 코드에 묶임: 다른 Java 코드 행에 복사하면 열리지 않아 그 교환은 409 `secret_unavailable`, 토큰 없음, 사용 수 0, 원래 코드는 200. 호스트 코드 행에는 비밀값 없음(마스터 키 없는 서버는 기동하지 않음, T-SEC-52)(`EnrollmentSecurityTest`) | 보안 | SEC-147 |

### A.55 명령 한 줄 설치: 부트스트랩 스크립트와 번들 패키지, 설치 몫 (ADR-0011 C-346, SEC-147, `docs/27` 3.3.14 5~7)

EN-INSTALL 갈래(2026-12-16). 부트스트랩은 `deploy/host-agent/enroll.sh`(서버가 `/install/host.sh`로 줌)와 `deploy/agent/enroll.sh`(`/install/java.sh`). 셸 시험은 다이제스트 고정 이미지 안에서 시험 대역(systemctl·rpm·otelcol-contrib·useradd, 없는 이미지는 Python tarfile tar)과 시험 안의 가짜 Argos 서버(`deploy/compose/test/container/fake-argos-server.py`, Python 2·3: 파일·ETag·429·교환 응답을 제어 디렉터리로 정함, 요청 기록)로 돌고, Python 없는 이미지는 같은 제어 디렉터리를 읽는 curl 대역(`fake-argos-curl.sh`)을 쓴다. 실행: `REQUIRE_DOCKER=1 bash deploy/compose/test/host-agent-enroll.test.sh`(호스트 7종: Rocky 9(TLS, 전체)·Ubuntu 22.04(전체)·Rocky 8·AL2023·AL2·Ubuntu 24.04·Debian 12, Java 2종: Rocky 9(TLS)·Debian 12, 한 번에 컨테이너 1개, 591건). 번들 쪽은 `bundle.test.sh`(T-SV-945·948)·`install.test.sh`(T-SV-946)·`compose-files.test.sh`(T-SV-947), 모두 `deploy/compose/test/run-all.sh`에 포함. 서버 쪽 교환·파일 엔드포인트는 A.54.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-930 | host.sh 사용법: `--help` 종료 0, `--url` 필수, `http://`는 `--plaintext` 없이 종료 2, 쿼리·사용자 정보 있는 주소·형식이 틀린 코드(출력에 원문 없음)·`--code`와 `--code-file` 함께·코드 없음·수집 옵션(`--journald` 포함, 수집 프로필을 안내)·install.sh가 정하는 옵션(`--server`·`--token-file`·`--upgrade`)·모르는 옵션·PEM 아닌 CA는 종료 2, 사용 오류는 요청 0·설치 0; 코드는 `--code-file`·`ARGOS_ENROLL_CODE`로도 | 셸(컨테이너) | C-346 |
| T-SV-931 | 전제 조건: curl·systemctl·tar 없음, root 아님은 종료 1과 빠진 것(sudo 명령, 코드 반복 없음), 요청 0·설치 0 | 셸(컨테이너) | C-346 |
| T-SV-932 | 새 설치(호스트 7종): `curl …/install/host.sh \| sh -s -- --url --code`, 묶음을 먼저 받고 교환 1번(`kind host`·호스트 이름(소문자)·OS·아키텍처·패키지 형식), 패키지는 서버에서(`/downloads/host-agent/<파일>`), 모든 요청의 `User-Agent: argos-enroll/1`, 토큰은 호스트 토큰 root 0600, `install.conf` 원격 모드(수집기·Argos 주소), 동기화 타이머 시작, 임시 디렉터리 지움, 결과 줄(호스트·수집기·`/hosts`) | 셸(컨테이너) | C-346 |
| T-SV-933 | 패키지 대체: `package_on_server false`면 서버에 묻지 않고 `install.sh --download`(고정 릴리스 주소의 고정 SHA 패키지, HTTPS 경로 포함), 서버 404면 `--download`, 업그레이드도 같음, 429는 `Retry-After`를 지켜 다시 묻고 기다림을 알림 | 셸(컨테이너) | C-346 |
| T-SV-934 | SHA 불일치는 아무것도 바꾸기 전에 멈춤: 교환이 말한 것과 다른 묶음, 고정값과 다른 서버 패키지(종료 1, SHA-256을 말함, 설치·패키지 내려받기 0), 업그레이드에서 ETag와 다른 묶음·고정값과 다른 패키지(설치 그대로) | 셸(컨테이너) | C-346, SEC-147 |
| T-SV-935 | 교환 거부: 코드 `unknown`·`expired`·`exhausted`·`revoked`(401) 각각 종료 1과 사유, Java 코드(400 `enroll_kind_mismatch` → java.sh 안내), 429(기다릴 시간), 409 `secret_unavailable`, 그 밖의 상태(상태 표시), 서버 무응답, 모두 설치 0·임시 디렉터리 지움 | 셸(컨테이너) | C-346 |
| T-SV-936 | 응답은 데이터: 명령 치환·역따옴표가 든 토큰·주소, 짧은 토큰, 앱 토큰, `kind java`, `collector_tls yes`, 공백 든 서버 이름, 다른 아키텍처 패키지, 명령이 든 SHA, `package_on_server 1`, `bound maybe`, 두 번 나온 필드, 스크립트가 고정하지 않은 수집기 버전, JSON 아닌 응답은 종료 1이고 설치·실행 0(`/tmp/pwned` 없음); `argos-host-agent/` 밖 항목이 든 묶음 거부 | 셸(컨테이너) | C-346, SEC-147 |
| T-SV-937 | 업그레이드(호스트 7종): 설치된 호스트에서 같은 명령 → 교환 없이(코드 쓰지 않음을 알림, 코드 없이도) `install.sh --upgrade`, 토큰·정책 그대로, 에이전트 다시 시작, 임시 디렉터리 지움, 정책 옵션은 종료 2(정책 유지), ETag 없는 서버는 고정 패키지 SHA만 확인 | 셸(컨테이너) | C-346, C-344 (1) |
| T-SV-938 | 사설 CA(Rocky 9 TLS): 모든 요청이 `--proto =https --tlsv1.2`·리디렉션 따라가지 않음, `--ca-file`이 curl과 수집기(`install.conf` `ca_file`)에 쓰임, 없으면 "--ca-file" 안내·요청 0, 다른 CA는 두 신뢰 출처를 말하고 설치 0, 시스템 신뢰(update-ca-trust)면 `--ca-file` 없이 설치·CA 파일 없음 | 셸(컨테이너) | C-346, SEC-147 |
| T-SV-939 | 수집기 TLS: `collector_tls false`면 WARN과 `install.sh --plaintext`, 서버 이름 → `--server-name`, `collector_tls false`와 `--ca-file`은 충돌(종료 1), TLS 수집기와 `http://` 주소는 거부·설치 0 | 셸(컨테이너) | C-346 |
| T-SV-940 | `bound_to_other_token true`: 설치하고 WARN에 다시 묶는 방법(호스트 화면) | 셸(컨테이너) | C-346, C-339 |
| T-SV-941 | 통과 옵션: `--allow-log-root`·`--allow-log-pattern`·`--deny-remote`·`--telemetry-port`·`--ec2`가 install.sh로 가서 정책 파일에 남음, 값이 틀리면(`--deny-remote` 모르는 기능, `--telemetry-port 4317`, `--allow-log-root /`, `--ec2 maybe`) 요청 전에 종료 2 | 셸(컨테이너) | C-346, C-342 (4) |
| T-SV-942 | Java 새 설치(Rocky 9 TLS·Debian 12): `curl …/install/java.sh \| sh -s -- --url --code --user`, 묶음 먼저·교환 1번(`kind java`, 패키지 없음), `argos-agent.yml`(수집기·앱·환경·CA), 앱 토큰 0600 그 사용자 소유, 서버 버전 jar 활성, 사전 점검을 앱 사용자로(`--skip-check`면 안 함), `-javaagent` 줄과 넣을 곳(Tomcat setenv.sh·systemd `JAVA_TOOL_OPTIONS`·Jenkins·java -jar), 시작 파일 변경 0(setenv.sh·유닛 SHA 같음), 임시 경로 출력 없음, 서버 이름이 주소와 다르면 WARN | 셸(컨테이너) | C-346 |
| T-SV-943 | Java 업그레이드: 설치된 디렉터리에서 같은 명령 → 교환 없이 새 버전 활성·이전 버전 보존, 토큰·`argos-agent.yml` 그대로, `-javaagent` 줄 다시, 시작 파일 변경 0, ETag와 다른 묶음은 종료 1·그대로 | 셸(컨테이너) | C-346 |
| T-SV-944 | Java 거부: `--user` 없음·root·없는 사용자, `--app`·`--token`, `http://`, 형식 틀린 코드, root 아님(종료 2, 요청 0·설치 0), 호스트 코드(host.sh 안내), 만료, 틀린 응답(종류·호스트 토큰·명령 든 앱·공백 든 환경·명령 든 주소·`tls 1`·슬래시 든 버전), `collector_tls false`(수동 설치 안내), 묶음 SHA 불일치, 버전의 jar 없음은 설치 0 | 셸(컨테이너) | C-346, SEC-147 |
| T-SV-945 | `offline-bundle.sh bundle`: `host-agent/`에 install.sh가 고정한 패키지 4개(릴리스 주소에서 `--proto =https --tlsv1.2`로 받거나 `--host-agent-packages DIR`에서 복사), SHA256SUMS·README에 포함, 고정값과 다른 패키지 종료 1·빠진 패키지 종료 2(묶음 없음), `--no-host-agent-packages`면 없음 | 셸(호스트) | C-346 |
| T-SV-946 | `argos-install.sh`(번들): 패키지 4개를 `deploy/compose/downloads/host-agent`(root, 디렉터리 0755·파일 0644)에 두고 알림, 패키지 아닌 파일은 두지 않음, 다음 실행에서 다른 수집기 버전 파일 지움 | 셸(컨테이너) | C-346 |
| T-SV-947 | `compose.yaml`: `./downloads/host-agent`를 `/opt/argos/downloads/host-agent`에 읽기 전용(없으면 빈 디렉터리로 만듦)·`ARGOS_DOWNLOADS_HOST_AGENT_DIR`, `.gitignore`의 `downloads/`; 프록시 예시는 `/install/`·`/downloads/`를 `location /`로, 교환을 `/api/`로 서버에 넘김 | 셸(compose config) | C-346 |
| T-SV-948 | `offline-bundle.sh save`: `host-agent/`에 고정 패키지(SHA256SUMS 포함), 다른 패키지 종료 1; `load`(root, containerd 이미지 저장소 대역)가 `deploy/compose/downloads/host-agent`에 root 0644로 둠 | 셸(호스트·컨테이너) | C-346 |
| T-SV-949 | 누출 0: host.sh·java.sh의 모든 출력(성공·실패·업그레이드)에 등록 코드·호스트 토큰·앱 토큰 원문 없음(`argos_e_****`·`argos_h_****`·`argos_****`로만), 코드가 curl 명령줄에 없음(교환 본문은 파일) | 셸(컨테이너) | C-346, SEC-147 |

### A.56 CloudWatch 수집 깊이: 공통 창·상세 모니터링·EC2 추가 지표·CloudWatch 에이전트·추가 지표(`aws_resource`)·태그 가져오기·엔드포인트 덮어쓰기·수집 상태 지표·외부 ID, 서버 몫 (ADR-0011 C-347, SEC-141, `docs/27` 3.1.8)

AWS-CW 갈래(2026-12-16). PG V055(`aws_resource` 종류, 외부 ID CHECK 제거·UUID 채움, 호스트 다운 억제에 `ec2_disk_full`·`ec2_memory_high`), 공통 창 `io.argos.server.integrations.aws.CloudWatchWindow`, 저장된 마지막 점 포트 `metricstore.api.MetricLastPoints`, API `GET /api/v1/admin/aws-accounts/presets`·`GET /api/v1/aws/resources`·`/{entityId}`. 단위 시험은 `CloudWatchWindowTest`·`AwsCloudWatchDepthTest`(시험 시계·가짜 게이트웨이·가짜 `MetricLastPoints`)·`AwsCloudWatchRulesTest`·`AwsAccountSettingsJsonTest`, 통합 시험은 `server/src/integrationTest/java/io/argos/server/integrations/embedded/aws/AwsCloudWatchDepthIT.java`(실제 PostgreSQL·ClickHouse, AWS 호출은 모두 시험 안 가짜 엔드포인트 `FakeAwsServer`(`argos.testing.aws-endpoint`))와 `SdkAwsAccountGatewayIT`(실제 AWS SDK 대 가짜), 보안 시험은 `server/src/securityTest/java/io/argos/server/security/integrations/AwsAccountDepthSecurityTest.java`. 실제 AWS 계정 시험(`RealAwsAccountIT`)은 사람 확인. UI 몫(T-UI-740~759)은 UI 갈래.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-SV-950a | 창 시작 = 현재 분 − 범위 − 정착 − 10분, 5분 경계로 내림, 실패한 폴 뒤에는 마지막 성공 끝 − 정착 − 10분까지, 언제나 3시간까지(`CloudWatchWindowTest`) | 단위 | C-347 |
| T-SV-950b | 완성된 점(기간 끝 + 정착 ≤ 지금)만, 시리즈의 마지막으로 쓴 시각 뒤만 한 번 씀, 덜 된 기간은 다음 폴이 씀(`CloudWatchWindowTest`) | 단위 | C-347 |
| T-SV-950c | 재기동: 저장된 최신 점(씨앗)은 다시 쓰지 않음, 첫 창은 그중 가장 오래된 것까지(3시간까지), RDS 바닥, 정착 시간은 계정 설정(`CloudWatchWindowTest`) | 단위 | C-347 |
| T-SV-951 | 상세 모니터링: 완성된 1분 점을 마지막 점 뒤부터 한 번씩(Sum ÷ 60초), 정착 전 기간은 다음 폴에 전체 값으로(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-952 | 재기동 메우기: 첫 폴이 시리즈별 저장된 최신 점(3시간 10분 안)을 읽어 가장 오래된 것까지 거슬러 그 뒤만 씀(빈 구간 채움, 저장된 점 중복 0)(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-953 | 기간 auto: `Monitoring.State=enabled` 인스턴스 60초, 아니면 300초, 60·300 고정, 크레딧 지표는 늘 300초(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-954 | EC2 추가: 패킷 in·out /s(Sum ÷ 기간), EBS IO·byte 잔량(Minimum), t 계열 크레딧 사용(Sum)·잉여 잔량(Maximum), 인스턴스당 11개 + t 계열 3개(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-955 | CloudWatch 에이전트: 네임스페이스의 4개 이름을 15분마다 ListMetrics(최근 활성), `InstanceId`의 호스트에, 디스크는 `path`별 16개(device·fstype 버림), Average·디스크 Maximum, `InstanceId` 없는 에이전트는 `cwagent_no_instance_id`, 빈 네임스페이스는 끔(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-957a | 추가 지표: 항목마다 ListMetrics(최근 활성), 차원 이름이 항목과 정확히 같은 시리즈, `aws_resource`(이름 = 자원 차원 값, 연결의 팀), `InstanceId`는 EC2 호스트, 나머지 차원은 라벨, `aws_cw_<namespace>_<metric>`, 비용 상한에서 먼저 줄임(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-957b | 상한: 항목당 500·계정당 5,000(이름 순 앞부분), `extra_metrics_capped` 경고이고 수집은 됨(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-958a | 태그 가져오기: 인스턴스 태그가 호스트에(키 정규화, 엔터티 태그 32개), `aws:`·제외 glob은 안 들어감, 지운 태그는 빠짐, env·team·name 대응 유지, 끄면 대응 태그만(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-959a | 엔드포인트 덮어쓰기가 서비스별로 게이트웨이에 감, 리전 항목이 "모든 리전" 항목보다 우선, 없으면 없음(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-960 | `aws_collection_ok`: 매분 항목별로 계정·리전 `aws_resource`(`aws:<계정>:<리전>`, 별칭 `aws-conn:<연결>:<리전>`)에, 라벨 `item`·`connection`, 됨 1·실패·점 없음·상한으로 요청 0이면 0, 첫 시도 전에는 없음(`AwsCloudWatchDepthTest`) | 단위 | C-347 |
| T-SV-961 | 태그 규칙: `aws:` 키·제외 glob(`*`·`?`, 대소문자 무시)·예약·실행기 자신의 키 제외, 키 순 50개, 키 128·값 256자, 엔터티 태그 정규화와 남은 자리(`AwsCloudWatchRulesTest`) | 단위 | C-347 |
| T-SV-962 | 추가 지표 항목 검사: 50개, namespace·metric·stat 필수, 차원 10개, 자원 차원은 차원 중 하나, `per_second`는 Sum만, 기간 60·300, `name`은 `aws_cw_`만, 저장 이름 유일, 미리 설정 6종 모두 유효(`AwsCloudWatchRulesTest`) | 단위 | C-347 |
| T-SV-963 | 발견: 계정 인스턴스의 에이전트 시리즈만, 인스턴스당 차원이 가장 적은 것, 경로 16개(경로 순), `InstanceId` 없는 에이전트 셈, 추가 지표는 차원 이름 일치(차원 없는 항목은 모두)·고정 값·라벨·500개(`AwsCloudWatchRulesTest`) | 단위 | C-347 |
| T-SV-964 | 엔드포인트 덮어쓰기 규칙: https, 그 서비스의 AWS 이름(리전·FIPS·이중 스택·VPC 인터페이스·중국)만, 포트 443, 경로·질의·사용자 정보 없음, 쓸 때 다시 검사, 서명 리전은 연결의 리전, 시험 엔드포인트 우선(`AwsCloudWatchRulesTest`) | 단위 | C-347, SEC-141 |
| T-SV-965 | 깊이 설정 검사: 기간 auto/60/300, 정착 1~15분, 에이전트 네임스페이스(기본 CWAgent, 빈 값은 끔), 제외 키 50개, 서비스·리전별 엔드포인트 한 번, 팀 20개 고유 UUID, 외부 ID 형식(`AwsCloudWatchRulesTest`) | 단위 | C-347 |
| T-SV-966 | 설정 JSON 왕복, C-347 이전 설정은 기본값(auto·3분·CWAgent·태그 가져오기 켬), 감사 필드는 깊이 설정과 외부 ID 유무만(비밀 키·외부 ID 값 없음), 리전별 엔드포인트(`AwsAccountSettingsJsonTest`) | 단위 | C-347, SEC-141 |
| T-SV-967 | API: 만들기가 모든 깊이 설정과 추가 지표의 저장 이름, 서버가 만든 외부 ID(UUID)를 답함, 미리 설정 6종(ALB·NLB·NAT·EBS·SQS·Lambda, 뷰어 403), `regenerate_external_id`는 새 UUID, 직접 입력은 보관, 외부 ID 없는 저장은 기존 값 유지, 감사 행에 외부 ID 값·비밀 없음(`AwsCloudWatchDepthIT`) | 통합 | C-347 |
| T-SV-968 | 저장 검사: 다른 호스트·http·경로 있는 엔드포인트, 모르는 통계·`aws_cw_` 밖 이름의 추가 지표, 범위 밖 정착 시간, 모르는 기간, 없는 팀은 400과 필드·코드, 저장값 그대로(`AwsCloudWatchDepthIT`) | 통합 | C-347 |
| T-SV-969 | 수집 종단: 상세 모니터링 인스턴스는 1분 점(다른 것은 5분), 패킷 /s는 점의 기간으로 나눔, 에이전트 메모리·경로별 디스크가 호스트에, EC2 태그 가져오기(`aws:`·제외 키 없음), 같은 시리즈·시각 중복 0, 항목 모두 ok, 에이전트·추가 시리즈 수(`AwsCloudWatchDepthIT`) | 통합 | C-347 |
| T-SV-970 | 추가 지표의 `aws_resource`: 식별 키·이름·태그(`aws_account`·`cloud_region`·`aws_namespace`), 요청 수 /s, 대상 그룹 라벨, `/api/v1/aws/resources` 목록(계정·리전·네임스페이스·열린 알림)·상세(시리즈별 최신 점)를 연결의 팀과 관리자가 봄, 호스트 id는 404, 팀 없는 사용자는 목록에 없고 404(`AwsCloudWatchDepthIT`) | 통합 | C-347, SEC-141 |
| T-SV-971 | `aws_collection_ok`가 ec2·cloudwatch·cwagent·extra_metrics 모두 1, 수집 엔터티 이름 `<연결 이름> / <리전>`, GetMetricData 거부 뒤 다음 분에 cloudwatch 0(ec2는 1, 사유 `aws_access_denied`)(`AwsCloudWatchDepthIT`) | 통합 | C-347 |
| T-SV-972 | 에이전트 끔(빈 네임스페이스): 에이전트 검색·`cwagent` 항목 없음, 태그 가져오기 끔: 가져온 태그가 다음 발견에서 빠지고 env 대응은 유지(`AwsCloudWatchDepthIT`) | 통합 | C-347 |
| T-SV-973 | 실제 SDK: DescribeInstances의 `Monitoring.State`, 이름만 준 차원 필터(아무 값)와 `RecentlyActive=PT3H`의 ListMetrics, 시험 엔드포인트가 없으면 허용 밖 덮어쓰기는 클라이언트를 열 때 `aws_configuration`(요청 0), 허용된 VPC 인터페이스 이름은 열림(`SdkAwsAccountGatewayIT`) | 통합 | C-347, SEC-141 |
| T-SEC-141a | 엔드포인트 덮어쓰기 SSRF 변형(루프백·링크 로컬·IP 표기·다른 도메인·닮은 접미사·사용자 정보·누구나 만드는 AWS 호스트 `execute-api`·`elb`·다른 서비스 이름·http·`file:`·다른 포트·경로)은 저장과 연결 시험 모두 400, 저장 0·AWS 요청 0·감사 0(`AwsAccountDepthSecurityTest`) | 보안 | SEC-141, C-347 |
| T-SEC-141b | 비밀 키는 깊이 설정과 함께여도 쓰기 전용: 만들기·읽기·목록·미리 설정·시험·외부 ID 다시 만들기 응답에 비밀 키·전체 키 id 없음, PG 열 어디에도(설정 열 포함) 평문 없음, 감사 행에 비밀 키·외부 ID 값 없음, 서버 로그·AWS 요청에 비밀 없음(`AwsAccountDepthSecurityTest`) | 보안 | SEC-141, C-347 |
| T-SEC-141c | 추가 지표 `aws_resource`는 연결의 팀으로만 보임: 팀원은 목록·상세(`/api/v1/aws/resources`·`/api/v1/entities`), 팀 없는 사용자는 목록에 없고 상세 404(모르는 엔터티와 같음), 팀 없는 연결의 자원은 관리자만(`AwsAccountDepthSecurityTest`) | 보안 | SEC-141, C-347 |

### A.57 명령 한 줄 설치: "호스트 추가"·"명령 한 줄로 설치" 화면 (ADR-0011 C-346, SEC-147 UI 몫, `docs/27` 3.3.14 8·12, 15 §9.10)

EN-UI 갈래(2026-12-16). 관리 > 통합 > 호스트 에이전트의 "호스트 추가" 카드·서랍과 등록 코드 표(`ui/src/features/admin/integrations/HostEnrollment.tsx`), 애플리케이션 설치 안내의 "명령 한 줄로 설치"(`ui/src/features/admin/enrollment/JavaOneCommand.tsx`), 공통 부품(`EnrollmentParts.tsx`: 한 번 보이는 명령·복사·사설 CA 변형·실시간 계수·사용 기록·취소 확인·거부 문장), API 모듈 `ui/src/api/admin/enrollment.ts`. 단위 시험은 `HostEnrollment.test.tsx`(T-UI-711~721, 전체 앱을 `/admin/integrations?tab=hosts`로)·`JavaOneCommand.test.tsx`(T-UI-722~732, 관리 화면 하네스 `/admin/apps?app=1`), 둘 다 API 스텁. 스택 시험 T-E2E-infra-8은 `ui/e2e/specs/infra.spec.ts`. 733~739는 비웠다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-711 | 호스트 에이전트 탭 맨 위에 "호스트 추가" 카드와 주 버튼, 그 아래 호스트 토큰 카드(`id=infra-host-tokens-card`), 기존 설치 안내는 "수동 설치"로 유지, 코드가 없으면 빈 상태 문장(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-712 | 양식 기본값(호스트 수 50·만료 24시간·Argos 주소 = 페이지 origin), 이름·1~1000·1~168·주소 형식 오류는 칸 아래 문장과 `aria-invalid`, 숫자 칸에 글자 입력 불가, 틀리면 요청 0(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-713 | 만들기 본문 `{kind:host, name(앞뒤 공백 제거), teams, max_uses, expires_in_hours, api_url: window.location.origin}`(기본 프로필이면 `profile_id` 없음), 한 번만 보인다는 경고와 서버의 `install_command`, 사설 CA 변형은 닫힌 `<details>` 안(`HostEnrollment.test.tsx`) | 단위 | C-346, SEC-147 |
| T-UI-714 | 명령 복사: 클립보드에 `install_command` 그대로, 명령이 나타나면 복사 버튼에 초점, 복사 뒤에도 초점 유지, 결과는 `role=status`로 한 번 읽힘, 사설 CA 복사는 `install_command_private_ca`(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-715 | 서랍을 닫으면(완료·Esc) 코드가 DOM(텍스트·속성·입력값)에서 사라짐, localStorage·sessionStorage·URL에는 열린 동안에도 없음, 다시 열면 양식부터, 닫은 뒤 초점은 "호스트 추가" 버튼, 표에는 접두사만(`HostEnrollment.test.tsx`) | 단위 | C-346, SEC-147 |
| T-UI-716 | 실시간 계수: 처음 "0 of 50"과 대기 문장(`aria-live=polite`), 폴링으로 코드 목록·사용 기록이 바뀌면 다시 그리기 없이 "2 of 50", 사용 행마다 호스트 화면 링크(`/hosts/<entity_id>`)·주소·OS·CPU·보고 여부(호스트 에이전트 목록의 `up`), 보고 중 호스트 수(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-717 | XSS 페이로드가 든 코드 이름·만든 사람·호스트 이름·OS·주소는 글자로만(주입 요소 0, 실행 0)(`HostEnrollment.test.tsx`) | 단위 | C-346, SEC-147 |
| T-UI-718 | 등록 코드 표: 두 종류(호스트·Java, Java는 앱·환경), 접두사, 사용/최대, 만료, 상태 4종 문장(활성·만료됨·모두 사용·취소됨), 만든 사람, 취소 동작은 활성 코드에만(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-719 | 사용 수 버튼(`aria-expanded`·`aria-controls`, 접근 가능한 이름에 사용 수)이 표 아래에 그 코드의 마지막 사용 시각과 사용 기록을 펼치고 닫음(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-720 | 취소 확인: 이미 발급한 토큰은 유효하다는 문장과 호스트 토큰 안내, 취소 단추는 요청 0, "호스트 토큰 보기"는 대화 상자를 닫고 토큰 카드로 스크롤(요청 0), 확인하면 `DELETE` 1번·목록 다시 요청(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-721 | 서버 거부를 문장으로: 409 `invalid_state`+`active_limit`(활성 100개), 409 `secret_unavailable`(마스터 키), 403, 400 `invalid_request`의 `teams`·`api_url`은 그 칸 아래, 거부되면 명령 없음(`HostEnrollment.test.tsx`) | 단위 | C-346 |
| T-UI-722 | 앱 설치 안내 맨 위에 "명령 한 줄로 설치"(권장 표시), 그 아래 기존 수동 단계 유지("Manual install, step by step"), 환경 기본값 = 앱 환경, 50·24·페이지 origin, 실행 사용자 설명, 만들기 전에 새 앱 토큰이 활성 토큰 5개에 든다는 안내(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-723 | 실행 사용자 필수(빈 값·root는 칸 아래 문장·`aria-invalid`), 환경 형식(`[A-Za-z0-9._-]{1,32}`), 틀리면 요청 0(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-724 | 만들기 본문 `{kind:java, name:"<앱> <환경>", app_id, env, run_as_user, max_uses, expires_in_hours, api_url: origin}`, 한 번만 경고·`--user` 든 명령·`-javaagent` 안내, 새 앱 토큰이 발급됐다는 문장과 앱 토큰 화면 링크, 계수 "0 of 50", 사설 CA는 닫힌 채(`JavaOneCommand.test.tsx`) | 단위 | C-346, SEC-147 |
| T-UI-725 | 409 `token_limit`: 앱에 활성 토큰이 이미 5개라는 문장과 `/admin/tokens?app=<id>` 링크, 명령·코드 없음(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-726 | 완료·Esc(안내 닫기)로 코드가 DOM에서 사라짐, 스토리지·URL에는 없음, 완료 뒤 양식으로(`JavaOneCommand.test.tsx`) | 단위 | C-346, SEC-147 |
| T-UI-727 | Java 코드 실시간 계수(폴링으로 "1 of 50"), 사용 기록의 호스트 이름·OS(XSS 페이로드)는 글자로, Java 코드는 호스트 링크·보고 칸 없음(`JavaOneCommand.test.tsx`) | 단위 | C-346, SEC-147 |
| T-UI-728 | 그 앱의 활성 Java 코드만 목록(다른 앱·취소된 코드 제외, "2 of 50 uses"), 취소 확인에 앱 토큰은 유효하다는 문장과 앱 토큰 링크, 확인하면 `DELETE` 1번(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-729 | 설치 스크립트가 받지 않는 앱 이름(공백 등)은 수동 설치를 가리키는 안내와 비활성 만들기, 요청 0(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-730 | 운영자: 절은 보이되 비활성(입력·만들기 비활성, 관리자만이라는 문장), 활성 코드 목록·코드 요청 0(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-731 | ko 카탈로그로 절 제목·실행 사용자·만들기 버튼이 한국어(`JavaOneCommand.test.tsx`) | 단위 | C-346 |
| T-UI-732 | `enrollRefusal`: 401·403·404·409 `token_limit`(토큰 링크)·`secret_unavailable`·`invalid_state`+`active_limit`·400/422 칸(`run_as_user`, `app_id`+`name_not_installable`)·칸 없는 400 → 문장 키, 429·5xx·네트워크는 공용 오류 상태, 주소·실행 사용자·환경·앱 이름 검사가 서버 규칙과 같음(`JavaOneCommand.test.tsx`) | 단위 | C-346, SEC-147 |
| T-E2E-infra-8 | (C-346·SEC-147, 스택) UI "호스트 추가"로 코드 만들기(주소 = 페이지 origin) → 복사한 명령에서 코드를 꺼내 쿠키·CSRF 없이 `POST /api/v1/enroll`(호스트처럼, 200·no-store·호스트 토큰) → 서랍의 계수(`data-used` 0 → 1, "1 of 2")와 사용 행(결과 issued)이 새로 고침 없이 바뀜, 목록 API에 코드 원문 없음, 닫은 뒤·새로 고침 뒤 페이지·스토리지에 코드 없음, 표 "1 / 2", 끝에 코드 취소·발급된 호스트 토큰 폐기 | E2E | C-346, SEC-147 |

### A.58 CloudWatch 수집 깊이: AWS 계정 양식·계정 상태·EC2 호스트의 CloudWatch 차트·"AWS 리소스" 화면, UI 몫 (ADR-0011 C-347, SEC-141·SEC-60 UI 몫, `docs/27` 3.1.8 10, 15 §9.25)

AWS-CW-UI 갈래(2026-12-16). 관리 > 통합 > AWS 계정 양식의 깊이 절(`ui/src/features/admin/integrations/AwsDepthSections.tsx`: 수집·CloudWatch 에이전트·추가 지표·태그·팀·엔드포인트·교차 계정 역할)과 계정 상태 서랍(`AwsAccountsTab.tsx`), 호스트 화면의 CloudWatch 차트(`ui/src/features/hosts/CloudWatchCharts.tsx`), 인프라 > AWS 리소스 목록·상세(`ui/src/features/aws/AwsResourcesPage.tsx`·`AwsResourcePage.tsx`), API 모듈 `ui/src/api/admin/awsAccounts.ts`(검사 규칙은 서버 `AwsRules`·`AwsExtraMetrics`와 같게)·`ui/src/api/awsResources.ts`. 단위 시험은 `AwsAccountDepth.test.tsx`(T-UI-740~749·755 일부·758·759, 전체 앱을 `/admin/integrations?tab=aws`로)·`ui/src/features/hosts/HostCloudWatch.test.tsx`(T-UI-750·751)·`ui/src/features/aws/AwsResourcesPages.test.tsx`(T-UI-752~757), 모두 API 스텁. 스택 시험은 경로 목록(`ui/e2e/specs/routes.ts`의 `/aws/resources`·`/aws/resources/:entityId`)과 XSS 순회 계획(`ui/e2e/fixtures/xssSeed.ts`)에 넣었고, 스택이 AWS 계정을 시드하지 않으므로 빈 상태·찾을 수 없음 상태만 돈다.

| ID | 내용 | 계층 | 요구 |
|---|---|---|---|
| T-UI-740 | 새 연결의 깊이 설정이 요청 본문으로: `period`(60)·`settle_minutes`(5)·`cwagent_namespace`·추가 지표 항목(차원 맵·`resource_dimension`·`per_second`·`period` 정수·`name`)·`import_tags`·`exclude_tag_keys`(줄마다, 앞뒤 공백 제거)·`teams`·`endpoints`(서비스·리전·URL)·`external_id`, 빈 외부 ID는 보내지 않음(서버가 만듦), 기본값 auto·3·CWAgent, 새 연결에는 다시 만들기 단추 없음(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-741 | 저장된 연결의 깊이 설정이 양식에 그대로(차원 `Name=value` 줄, 저장 이름은 이름 칸의 자리 표시자) 들어오고 저장하면 바꾸지 않은 값이 그대로 PUT 본문으로, `regenerate_external_id` 없음(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-742 | 미리 설정(`GET /admin/aws-accounts/presets`)이 지표마다 항목을 더함(네임스페이스·자원 차원·통계·차원), 같은 것을 또 고르면 저장 이름이 겹치는 항목은 빠지고 몇 개 빠졌는지 문장, "n of 50" 계수, 50개면 추가·미리 설정 단추 비활성, 비용 상한에서는 추가 지표부터 줄인다는 문장(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-743 | 항목 검사가 서버 규칙과 같고 요청 전에: 네임스페이스 형식, 통계(Average·Sum·Minimum·Maximum·SampleCount·p50~p99.9), `Name=value` 줄, `aws_cw_` 이름, `per_second`는 Sum만, 자원 차원은 차원 중 하나, 저장 이름이 겹치면 뒤 항목, 정착 1~15, 에이전트 네임스페이스 형식, 칸마다 그 아래 문장, 틀리면 요청 0(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-744 | 엔드포인트 덮어쓰기: 규칙 문장, http → https 필요, 다른 호스트, 443 밖 포트, 경로, 연결에 없는 리전은 URL·리전 칸 아래 문장과 요청 0, 브라우저가 받은 URL을 서버가 400 `endpoints[0].url`·`host_not_allowed`로 거부하면 같은 칸 아래 그 문장(`AwsAccountDepth.test.tsx`) | 단위 | C-347, SEC-141 |
| T-UI-745 | 서버 400 상세가 깊이 칸이면 코드별 문장(`extra_metrics[0].resource_dimension`·`not_in_dimensions`, `teams`·`not_found`), 다른 칸·모르는 코드는 공용 문장(`depthServerKey`)(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-746 | 외부 ID 복사(클립보드에 값 그대로), 다시 만들기는 확인 대화 상자(영향·저장 안 한 변경은 양식에 남는다는 경고), 취소는 요청 0, 확인하면 저장된 값 그대로 + `regenerate_external_id: true`(외부 ID 없음)로 PUT 1번, 응답의 새 ID가 칸에, 저장 안 한 다른 편집은 양식에 남음(`AwsAccountDepth.test.tsx`) | 단위 | C-347, SEC-141 |
| T-UI-747 | CloudFormation 템플릿(`sts:ExternalId`)·배포 명령에 입력한 외부 ID, 비었거나 서버가 거부할 ID는 명령에 넣지 않고 `<external ID>`(저장 시 칸 아래 문장, 요청 0), 설치 안내 위치(`docs/install/compose.md` 16장) 문장(`AwsAccountDepth.test.tsx`) | 단위 | C-347, SEC-141 |
| T-UI-748 | 기간 auto·60·300마다 설명 문장, CloudWatch 주기에 따른 폴 비용 문장, 에이전트 네임스페이스가 비면 "꺼짐" 문장, 태그 가져오기를 끄면 제외 목록 비활성(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-749 | 계정 상태 서랍: 항목마다 마지막 성공(없으면 "아직 성공 없음")·확인 시각, 사유 `cwagent_no_instance_id`·`extra_metrics_capped`·`aws_cost_limit`(계정에서는 월 비용 상한 문장)·IAM 권한 힌트, 리전별 발견 수(에이전트·추가 시리즈·폴당 지표), 추가 항목별 찾은·읽은 수와 상한 표시, 양식의 항목별 시리즈 수·발견 수·월 비용(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
| T-UI-750 | 호스트 에이전트 없는 EC2 호스트: CloudWatch 절이 주 차트(출처 문장에 인스턴스 기간 60/300초와 몇 분 늦음), 묶음 CPU·네트워크, EBS, t 계열 크레딧, 에이전트 메모리·스왑·경로별 디스크·inode(점 있는 것만, 없으면 설치 안내 문장), 요청마다 10개 이하·`host` 필터, 경로별 차원 `group_by: [path]`, 경로 값은 글자로(`HostCloudWatch.test.tsx`) | 단위 | C-347, SEC-60 |
| T-UI-751 | 호스트 에이전트 호스트: 에이전트 차트가 먼저, CloudWatch 절은 아래에 닫힌 채(보조 제목·설명), 열기 전 `aws_ec2_*` 요청 0, 열면 요청과 `aria-expanded`, t 계열이면 크레딧 묶음, 기간·t 계열 판정(`HostCloudWatch.test.tsx`) | 단위 | C-347 |
| T-UI-752 | AWS 리소스 목록: 이름(상세 링크)·네임스페이스·자원 차원(식별 키에서)·계정·리전·태그·상태(열린 알림·1시간 안 보임·정상)·마지막 확인, 열린 알림 먼저, 연결의 수집 엔터티는 표시, 검색은 서버 `q`(URL에도), 네임스페이스·계정 필터는 URL에서 목록을 좁힘, 서버가 자른 목록은 안내, 뷰어에게 계정 설정 링크 없음(`AwsResourcesPages.test.tsx`) | 단위 | C-347 |
| T-UI-753 | AWS 리소스 상세: 사실(네임스페이스·자원 차원·계정·리전·식별 키·마지막 확인)·태그·열린 알림(알림 딥 링크)·출처 문장, 지표 이름마다 차트 하나(`aws_resource` 필터, 시리즈마다 다른 라벨로 `group_by`), 최신 값 표, 관리자만 계정 설정 링크(`AwsResourcesPages.test.tsx`) | 단위 | C-347, SEC-141 |
| T-UI-754 | 모르는·숨은 리소스는 찾을 수 없음(404), 빈 목록은 추가 지표를 넣는 방법(관리자는 AWS 계정 탭으로 가는 단추, 뷰어는 관리자가 한다는 문장)(`AwsResourcesPages.test.tsx`) | 단위 | C-347 |
| T-UI-755 | XSS 페이로드가 든 리소스 이름·태그 키와 값·차원·라벨·알림 규칙 이름과 그룹, 계정 양식의 네임스페이스·차원 이름과 값·제외 glob·외부 ID·저장 이름·팀 이름·상태 상세는 글자로만(주입 요소 0, 실행 0)(`AwsResourcesPages.test.tsx`·`AwsAccountDepth.test.tsx`) | 단위 | C-347, SEC-60, SEC-141 |
| T-UI-756 | 사이드 메뉴 인프라 영역의 "AWS 리소스"는 보이는 리소스가 하나라도 있을 때만(`screens.ts` `menuWhen`, 목록 API로 확인), 없으면 메뉴에 없고 경로는 열림(빈 상태)(`AwsResourcesPages.test.tsx`) | 단위 | C-347 |
| T-UI-757 | 경로 등록(`aws/resources` 메뉴·인프라·베타·보기 권한, 상세는 메뉴 밖), `awsResourcePath`·`affectedEntityPath('aws_resource')`, 식별 키의 자원 차원, 상태 판정, 차트 묶음(이름 순, 다른 라벨 4개까지, 40개 상한)(`AwsResourcesPages.test.tsx`) | 단위 | C-347 |
| T-UI-758 | 브라우저 규칙이 서버와 같음: 엔드포인트 호스트(VPC 인터페이스·FIPS·중국·전역 STS 허용, http·다른 서비스·사용자 정보·포트·질의·조각·공백 거부), 통계 패턴, 저장 이름 파생(`AWS/` 제거, 128자), 미리 설정 합치기(중복·50개 넘침 제외), `depthProblems`가 서버 필드 이름으로(`AwsAccountDepth.test.tsx`) | 단위 | C-347, SEC-141 |
| T-UI-759 | 알림 템플릿 `aws_collection_failing`은 "AWS 계정" 묶음(`aws_` 접두사, 템플릿 서랍)(`AwsAccountDepth.test.tsx`) | 단위 | C-347 |
