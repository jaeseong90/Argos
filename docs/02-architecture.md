# Argos 시스템 아키텍처

| 항목 | 내용 |
|---|---|
| 문서 버전 | 0.3 |
| 작성일 | 2026-10-23 |
| 상태 | 설계 기준선. 상세 설계 10~19 문서 v0.1 완료. 12장 미결(A-)은 Phase 0 PoC로 확정, 13장은 설계 문서 간 정합 결정 |
| 반영 리뷰 | JVM 에이전트, 데이터·저장소, 보안·개인정보, 운영자·UX, 오픈소스(2026-10-22) |
| 관련 문서 | [01 제품 기획](01-product-plan.md), [03 완성 기준](03-definition-of-done.md), [05 벤치마크](05-benchmark.md), [06 보안 요구](06-security-requirements.md), 설계 10~19 |

## 0. 이 문서의 역할

이 문서는 **구성 요소, 경계, 데이터 흐름, 전역 설계 결정**을 정한다. 각 구성 요소의 상세 설계(클래스·인터페이스·스키마·API·화면)는 10번대 설계 문서가 맡는다. 문서 간 충돌이 생기면 이 문서 → 해당 설계 문서 순으로 우선한다. 이 문서를 바꾸는 결정은 ADR(`docs/adr/`)로 남긴다.

| 번호 | 설계 문서 | 범위 |
|---|---|---|
| 10 | 에이전트 설계 | 모듈·클래스로더·계측 프레임워크·컨텍스트·버퍼·전송·설정·명령·자기 보호 |
| 11 | 프로토콜 설계 | proto 정의, 세션·배치·사전·명령 메시지, 멱등성, 버전 협상 |
| 12 | 서버 설계 | 수집 파이프라인(WAL·중복 제거), 세션 레지스트리, 실시간 버스, 알림 엔진, 명령 라우팅, 메타데이터 |
| 13 | 저장소 설계 | ClickHouse DDL·롤업·TTL·코덱, PostgreSQL 스키마, 마이그레이션 러너, 용량 |
| 14 | API 설계 | REST(OpenAPI)·WebSocket 프레임, 소스 선택 규칙, 권한 표기, 에러 규약 |
| 15 | UI 설계 | 정보 구조, 화면 사양, 컴포넌트, URL 상태, 실시간, XLog 캔버스, i18n |
| 16 | 보안 설계 | 위협 모델, 토큰·세션·권한 구현, 마스킹·분류 구현, 공급망 |
| 17 | 배포·운영 설계 | Compose·tar·에어갭 패키지, 설정 관리, 업그레이드, 백업, 자기 모니터링, 런북 |
| 18 | 테스트 설계 | 테스트 계층, 매트릭스·벤치·장시간·카오스·정확성·보안·E2E 하네스 |
| 19 | 저장소·빌드·릴리스 설계 | 모노레포, Gradle·pnpm, CI 파이프라인·러너 격리, 릴리스·서명·SBOM, 기여 흐름 |

## 1. 전체 구성

```
┌──────────────── 계측 대상 애플리케이션 서버 ─────────────────┐
│  JVM (Tomcat / Spring Boot, 플랫폼 또는 가상 스레드)          │
│   └─ argos-agent.jar  (-javaagent, 단일 jar)                  │
│        ├─ 계측(ByteBuddy Advice)  ├─ 전수 통계 집계           │
│        ├─ bounded 큐·배치         ├─ gRPC 클라이언트(TLS)      │
└───────────────────────────┬──────────────────────────────────┘
                            │ gRPC :9100  배치 unary(트랜잭션·프로파일·메트릭·통계·액티브)
                            │           + 세션 양방향 스트림(Hello·heartbeat·사전·설정·명령)
┌───────────────────────────▼──────────────────────────────────┐
│  argos-server (Spring Boot, 단일 JVM, 역할 프로파일 all)       │
│   collector ─ 상한 검사 ─ WAL 기록 ─ ack ─┬─ 실시간 버스 ─ WebSocket ─┐  │
│                                          └─ 배치 라이터(dedup 토큰) │  │
│   web ─ REST /api/v1 (OpenAPI) ─ 조회(원본/1m/1h 자동 선택) ───┼──┼──┐│
│   alert ─ 규칙 평가(10초) ─ 상태 머신 ─ 채널(목적지 검증·서명) │  │  ││
│   admin ─ 토큰·세션·RBAC·감사 ─ 명령 라우팅 ─ 설정 변경 통제    │  │  ││
│   ops ─ 야간 정합 검사·롤업 재구축 ─ 자기 메트릭 /actuator/prometheus │
└──────────────────────────────────────────┼──┼──┼──────────────┘
        ┌─────────────────────────────────┘  │  │
┌───────▼─────────┐   ┌──────────────────────▼┐ │   ┌─────────────┐
│   ClickHouse    │   │      PostgreSQL       │ │   │  React UI   │
│ xlog, profile,  │   │ 사용자·세션, 앱·인스턴스│ │   │ :8080 (쿠키 │
│ metric, stat,   │   │ 토큰(해시), 사전(원문) │ └──▶│  세션, WS)  │
│ 1m/1h 롤업      │   │ 규칙·채널(암호화)·이력│     │             │
│ (argos_writer/  │   │ 명령·결과(암호화)     │     └─────────────┘
│  argos_reader)  │   │ 이벤트, 감사, 마이그레이션 이력│
└─────────────────┘   └───────────────────────┘
```

런타임 구성 요소는 넷이다. 에이전트, 서버(1 JVM), ClickHouse, PostgreSQL. 1.0에서는 이 넷 외의 런타임 의존성(Redis, Kafka 등)을 두지 않는다. 외부로 노출되는 포트는 UI/API(8080)와 gRPC(9100)뿐이다.

## 2. 설계 원칙

1. **에이전트는 절대 앱을 해치지 않는다.** 앱 스레드를 블로킹하지 않고, 예외·반환값을 바꾸지 않고, 객체 동일성을 깨지 않고(Runnable 래핑 금지), 상한 없는 메모리를 쓰지 않는다. 서버가 없어도 앱은 그대로 돈다. 에이전트 자신의 스레드·클래스는 계측 대상이 아니다.
2. **XLog는 100%, 상세는 조건부, 통계는 전수.** 트랜잭션 점은 전수 기록하고, 프로파일(step)은 에러·느림·샘플만 전송하며, SQL·외부 호출 통계는 에이전트가 전 트랜잭션에서 집계해 따로 보낸다(D-12).
3. **숫자는 서로 일치한다.** 수집 경로는 중복 0·누락 0(WAL + 중복 제거 토큰, D-13), 롤업은 원본의 결정적 함수(D-14), 1요청 = 1트랜잭션(D-04), 1 SQL 실행 = 1 step(D-24). 불일치는 야간 정합 검사가 잡아 재구축한다.
4. **프라이버시 기본값.** 개인정보 가능 필드는 설정 없이는 수집되지 않거나 마스킹된다(5장 분류표). 수집 범위를 넓히는 설정은 원격으로 바꿀 수 없다(SEC-23).
5. **단일 노드로 시작, 수평 확장 가능.** 1.0은 all-in-one. 역할 분리·ClickHouse 복제·샤딩은 테이블·DB 이름을 설정값으로 두어 1.x에서 바꿀 수 있게 한다.
6. **표준 호환.** W3C Trace Context(기존 `traceparent` 보존), OpenMetrics 명명, OpenAPI, Prometheus 노출. 내부 모델은 OTLP를 받아들일 수 있게 둔다(2.0).
7. **AI가 구현한다는 전제.** 모듈 경계와 인터페이스를 명시해 작업 지시서 하나가 모듈 하나에 대응하도록 한다. 모든 모듈은 독립 테스트가 가능해야 한다. 금지 규칙(Advice 작성 규칙, HTML 조립 금지, Mock DB 금지)은 린트·ArchUnit으로 기계 검사한다.

## 3. 전역 설계 결정

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-02-01 | 에이전트는 **ByteBuddy Advice 인라인**만 사용. `MethodDelegation`·`skipOn` 금지. `readOnly=false`(인자·반환 교체)는 **허용 목록 파일에 등록된 관찰 데이터 부가 목적**(전파 헤더 추가, MDC 맵 부가)에만 허용하고 ArchUnit이 검사한다. 앱의 의미·예외·반환값을 바꾸는 용도는 금지 | 전면 금지 | 클래스로더 경계 문제 최소화, 앱 동작 변경 불가능 보장. jdk11 HttpClient·Logback MDC는 인자 부가 없이는 계측 불가(DSN-10-04) | F-A15, N-01 |
| DSN-02-02 | **단일 jar bootstrap**: jar 루트에 `agent-bootstrap` 클래스, 나머지는 `inst/*.classdata`로 숨기고 격리 `AgentClassLoader`가 로드. 임시 파일 0 | 중첩 jar 추출 | 읽기 전용 FS·`noexec` tmp에서 기동, 보안팀 거부감 제거 | F-A31 |
| DSN-02-03 | JDK 클래스 계측 시 `Instrumentation.redefineModule`로 bootstrap unnamed 모듈 read edge 추가. `Add-Opens` 매니페스트 미사용 | 매니페스트 속성 | 매니페스트 속성은 에이전트 jar에서 무효. JDK 9+ `IllegalAccessError` 방지 | F-A31 |
| DSN-02-04 | 요청 앵커는 `ServletRequest` 속성, ThreadLocal은 캐시. `DispatcherType.REQUEST`에서만 트랜잭션 시작 | ThreadLocal만 | Spring Boot `/error` 디스패치 이중 트랜잭션 방지 | F-A28, D-04, D-21 |
| DSN-02-05 | Executor는 **허용목록**만 계측, 컨텍스트는 Runnable에 필드 주입(약참조 맵 폴백), 래핑 금지 | 인터페이스 전체 매칭 + 래핑 | `remove()`·`ScheduledFuture`·Netty 타입 검사 보존, 변환 대상 최소화 | F-A07, 원칙 1 |
| DSN-02-06 | JDBC는 `java.sql` 인터페이스 서브타입 매칭 + 클래스 계층별 CallDepth로 최외곽만 기록. `getConnection` 대기·`commit/rollback`도 step | 드라이버별 계측 | 드라이버 무관, 래퍼 중첩 제거 | F-A03, D-24 |
| DSN-02-07 | 풀·Tomcat 메트릭은 생성자·`start()` Advice로 인스턴스를 약참조 레지스트리에 등록하고 getter 호출. JMX는 보조 | JMX 우선 | Spring Boot는 HikariCP·Tomcat MBean이 기본 off | F-A10 |
| DSN-02-08 | SQL·외부 호출 통계는 에이전트가 10초 창으로 전수 집계해 `SendStats`로 전송. 서버는 `sql_stat_raw`·`ext_stat_raw`에서 롤업 | 프로파일에서 집계 | 프로파일은 표본이고 편향된다(느림·에러는 전부, 정상은 인스턴스당 초당 상한 안에서만 남고 상한은 트래픽에 따라 실제 비율을 바꾼다. ADR-0011 C-330: 정상 비율 기본 1.0·인스턴스당 초당 50개)라 프로파일로 낸 통계는 틀린다 | F-A22, F-S21, D-12 |
| DSN-02-09 | `tx_id` = 41비트 ms ‖ 12비트 노드 ‖ 11비트 시퀀스(Snowflake형, 랜덤 금지). `trace_id` Argos 생성분은 상위 4B에 Unix 초 | 32비트 초 + 32비트 랜덤 | 전역 유일, id만으로 파티션 범위 계산(ts 힌트 불필요), 충돌 0 | D-11, A-6 해소 |
| DSN-02-10 | 사전 키(service·sql·name·error_group·host·frame)는 xxh3_64 내용 해시. 원문은 PostgreSQL `dictionary`에 비동기 upsert | 서버 발급 순번, 32비트 해시 | 적재 경로가 사전 왕복에 묶이지 않음, 충돌 확률 무시 가능 | D-08 |
| DSN-02-11 | 전송은 **배치 단위 unary RPC**(100ms 또는 500건, deadline 5초, in-flight ≤ 4) + 세션 양방향 스트림. 중복 제거 키는 `(instance_id, agent_epoch, 배치 종류, seq)`이며 `seq`는 종류별 단조 증가, `agent_epoch`는 기동 시 난수(DSN-11-02) | 클라이언트 스트리밍 + 단일 Ack | 배치별 ack·재전송, 재기동 후 seq 리셋 구분, gRPC 내부 버퍼 무제한 증가 방지 | N-02, N-05, D-13 |
| DSN-02-12 | 서버는 수신 배치를 **WAL에 기록 후 ack**(fsync 직후 ack, 적재는 비동기). 블록 경계는 WAL 자체의 INTENT/COMMIT 레코드로 기록하고(DSN-12-02), ClickHouse insert마다 `insert_deduplication_token = argos:{table}:{block_id}`(block_id = COMMIT 레코드 위치, DSN-13-07)를 붙여 MV까지 중복 제거. 중복 제거 윈도는 메모리 + WAL 복원 | 메모리 `batch_seq` 윈도만, 별도 인덱스 파일 | 재시작·스풀 재적재·MV 부분 실패에서도 원본·롤업 비대칭 중복 0 | D-13 |
| DSN-02-13 | 롤업 SELECT 정의는 MV와 재구축 CLI가 같은 파일을 읽는다. 1h는 1m에서 캐스케이드. 야간 정합 검사가 전날 D-03·D-12를 검증하고 불일치 날을 재구축 | MV만 | 롤업을 결정적·재구축 가능하게 | D-14, F-S22 |
| DSN-02-14 | 앱 식별은 (name, env) 쌍. `env`는 모든 ClickHouse 테이블에 LowCardinality 컬럼, 모든 목록·규칙·전체 현황의 필터 | 라벨만 | 같은 앱 이름이 환경마다 존재. 나중에 넣으면 전부 고쳐야 함 | F-A25, A-8 |
| DSN-02-15 | 트랜잭션 `kind`(HTTP/BATCH/MESSAGE). 통계·Apdex·TPS는 기본 HTTP만, 종류별 분리 집계 | 배치 미지원 | 배치가 HTTP 통계를 오염시키지 않으면서 배치도 추적 | F-A24, D-20 |
| DSN-02-16 | 에이전트 토큰은 앱 단위, 서버는 SHA-256 해시만 보관, 폐기 즉시 세션 종료 | 전역 토큰, 평문 | 06 문서 A | SEC-01~06 |
| DSN-02-17 | 원격 변경 가능 설정은 에이전트 로컬 `remote-config.allow`가 정한다(하드 캡). 민감 수집 키는 기본 불허. 환경 덤프는 에이전트 측 마스킹 | 서버가 전권 | 서버·운영자 계정 침해가 전 앱 데이터 유출로 번지지 않게 | SEC-20~25 |
| DSN-02-18 | UI 인증은 httpOnly·Secure·SameSite=Strict 쿠키 + 서버 측 세션 레코드(즉시 무효화) + CSRF 토큰. WebSocket은 핸드셰이크 쿠키·Origin 검사 | Authorization 헤더 + localStorage | XSS 한 번으로 세션 탈취되지 않게, 역할 변경 즉시 반영 | SEC-40~44 |
| DSN-02-19 | 서버 역할 프로파일 `all` 단일 노드만 1.0 공식 지원. 역할 분리·다중 collector는 1.x | 1.0 HA | 구성 요소 최소화. 설계에 자리만 둔다 | F-S09(C), N-09 |
| DSN-02-20 | 메트릭 이름은 OpenMetrics 스타일(`snake_case`, 단위 접미사, 라벨). 서버 자기 메트릭도 같은 규약으로 `/actuator/prometheus` | 자체 규약 | 기존 Prometheus와 상호운용 | F-S20, D-16 |
| DSN-02-21 | 사용자 문서·UI 원본·로그는 영어, ko는 i18n. 기획·설계 문서는 한국어 | 한국어 원본 | 오픈소스 공개·외부 피드백 | O-A04·A05 |
| DSN-02-22 | 외부 네트워크 호출은 운영자가 설정한 대상(수집 서버, 알림 채널, SMTP)에만. 사용 통계·업데이트 확인 없음 | opt-out 텔레메트리 | 폐쇄망·공공·금융 전제, 오픈소스 신뢰 | O-P01, N-17 |

## 4. 구성 요소와 책임

### 4.1 에이전트 (`argos-agent.jar`, Java 8 타겟)

| 모듈 | 책임 | 설계 문서 |
|---|---|---|
| `agent-bootstrap` | bootstrap 클래스로더에 주입되는 최소 API: `TraceContextHolder`, `Tracer`·`CallDepth`·`ArgosThread`, 킬 스위치 플래그, 필드 주입 폴백용 약참조 맵. 의존성 0 | 10 |
| `agent-core` | 트랜잭션·프로파일 빌더(kind, step 트리, 상한), 전수 통계 집계기, bounded 큐·배치·전송, 설정 로더(파일/환경변수/서버 푸시 + `remote-config.allow`), 사전 캐시, 명령 처리(마스킹), 메트릭 수집기(JVM·풀·Tomcat·cgroup), 느린 스택 감시, 자기 보호·자가 진단, `--check` | 10, 11 |
| `agent-instrumentation/*` | 모듈 하나 = 패키지 하나: servlet, spring-webmvc, jdbc, pool, httpclient-{jdk,apache4,apache5,okhttp,jdk11,reactornetty}, executor, servlet-async, scheduler(@Scheduled·Quartz·Spring Batch), logging(MDC·로그 수집, ADR-0010 C-280), console(표준 출력 캡처, C-280 (11)), custom. 각각 TypeMatcher + Advice + helper + witness | 10 |
| `agent-dist` | 단일 jar 패키징(`inst/*.classdata`), 셰이딩(`io.argos.agent.shaded.*`), 매니페스트(`Premain-Class`, `Agent-Class`, `Can-Retransform-Classes`), NOTICE·SBOM·버전 매니페스트 동봉, `check-shading.sh` | 19 |
| `agent-testing` | 샘플 앱 기동·요청·수집 결과 단언 하네스, 변환 목록 베이스라인, fail-safe 주입, 매트릭스 러너 | 18 |

핵심 규칙(상세는 10 문서): 요청 경계(F-A28), 서비스 이름 폴백·상한(F-A29), 제외 규칙(F-A23), JDBC 최외곽·DBC step(F-A03), Executor 허용목록·필드 주입(F-A07), 가상 스레드(F-A30), WebClient 범위(F-A33), 스트리밍 수명(F-A34), 외부 추적 공존(F-A32), 자기 보호·변환 안전·킬 스위치 2단(F-A15), 전송 상한(스레드 ≤ 6, 직접 메모리 ≤ 8MB, NIO·JDK TLS·Unsafe 미사용, F-A35).

### 4.2 서버 (`argos-server`, Java 21 Spring Boot, 단일 JVM)

| 역할 | 책임 | 설계 문서 |
|---|---|---|
| collector | gRPC 수신(상한·쿼터 검사 → WAL → ack), 세션 레지스트리(인스턴스 상태 모델 UP/STALE/BUSY/DOWN/WARN, STALE 화면 이름 '다운 의심', BUSY는 2026-12-08 가산 C-320), 사전 해석, 시계 차이 측정, 타임스탬프 가드, 실시간 버스 publish, 배치 라이터(dedup 토큰, 명시 컬럼), 에러 그룹 지문 계산, 전수 통계 적재 | 12 |
| web | REST `/api/v1`(OpenAPI, `x-argos-role`), 소스 자동 선택(≤6h 원본 / ≤7d 1m / 그 이상 1h, 마지막 2분은 원본), WebSocket 멀티플렉스, 쿠키 세션·CSRF, 레이트 리밋 | 12, 14 |
| alert | 규칙 모델(평가 창·지속·최소 표본·단위·no-data·기동 유예·2단계·복구·재알림·그룹핑·음소거·ACK), 10초 평가, 상태 머신, 채널(목적지 검증·서명·재시도·실패 자기 알림), 기본 템플릿 | 12 |
| admin | 앱·인스턴스·승인 대기·토큰(해시·회전·폐기)·사용자·역할·권한 매트릭스·감사 로그·설정 변경 통제(사유·diff·결과·되돌리기)·킬 스위치·명령 라우팅(TTL·동시 1건·권한 분리)·개인정보 삭제 API | 12, 16 |
| ops | 야간 정합 검사·롤업 재구축 CLI, 저장소 상태 패널·디스크 비상 보존 단축, 자기 메트릭(Prometheus), 마이그레이션 러너(PostgreSQL Flyway + ClickHouse 자체), 설정 토큰 부트스트랩 | 12, 13, 17 |

### 4.3 저장소

| 저장소 | 내용 | 접근 |
|---|---|---|
| ClickHouse DB `argos` | `xlog`, `profile_step`, `metric`, `sql_stat_raw`·`ext_stat_raw`(10초 창, 15구간 히스토그램 `buckets` 포함), 롤업 `app_stat_1m/1h`, `service_stat_1m/1h`, `instance_stat_1m/1h`(1h는 WO-27, ADR-0010 C-212 (1)), `sql_stat_1m/1h`, `ext_stat_1m/1h`, `error_stat_1m`, `metric_1m/1h`, GC 이벤트 `gc_events`(V005, ADR-0010 C-282 (1)), 범용 메트릭 `metric_point`와 롤업 `metric_point_1m/1h`(V006, ADR-0011 C-290). 서버 자기 메트릭은 `metric`에 `app_id = 0`으로도 기록 | `argos_writer`(INSERT), `argos_reader`(readonly, 쿼리 상한), `argos_migrator`(DDL). timezone UTC. 상세는 13 문서 |
| PostgreSQL 스키마 `argos` | `users`(역할은 `role` 열, 애플리케이션 범위는 `app_scope` 열), `user_sessions`, `user_permissions`(pii.view 등), `user_app_grants`(앱 단위 권한의 앱·앱 그룹 부여, C-276), `incidents`·`incident_apps`·`incident_channels`·`incident_alerts`·`incident_timeline`(장애 건, C-285 (8)), `login_failures_unknown`, `apps`(+`app_config` 서버 보관 설정), `instances`, `pending_registrations`(승인 대기), `agent_tokens`(해시), `dictionary`(원문, kind, hash64, norm_version), `error_groups`(+`error_issue_status`·`error_issue_history` 이슈 상태, C-266), `alert_rules`(+`alert_rule_history`, `alert_states`), `alert_events`(월 파티션, PK `(id, ts)`), `mutes`, `notification_channels`(암호화), `notification_deliveries`(일반 테이블, 365일 일 단위 DELETE, `alert_event_id`는 FK 없는 논리 참조), `team_notification_settings`·`team_notification_channels`·`user_alert_subscriptions`(조직 통지 설정·개인 알림 구독, C-284 (5)·(6)), `webhook_signing_keys`, `commands`, `command_results`(암호화), `profiling_sessions`(프로파일링 세션, C-279), `crash_reports`(JVM 비정상 종료 로그, 본문은 봉투 암호화, ADR-0010 C-282 (2)), `heap_dumps`(힙 덤프 기록과 마스터 키로 감싼 파일 키, 파일은 `argos.artifacts.dir`, C-282 (3)), `events`(배포·자동 이벤트), `config_changes`·`config_change_results`, `privacy_jobs`, `reconcile_results`, `service_apdex_overrides`, `reports`·`report_schedules`·`report_deliveries`(리포트 스냅숏·예약·발송, C-275), `audit_logs`(앱 역할은 INSERT·SELECT만), `settings`, `ch_schema_history` | 계정 분리: `argos_app`(런타임)·`argos_audit`(감사 파티션 보존)·`argos_backup`(읽기 전용 덤프)·소유자(Flyway, 기동 중에만), 기준 SQL `deploy/postgres/roles.sql`(C-11, ADR-0010 C-97). Flyway `db/pg`. 표 이름·키는 ADR-0010 C-111. 상세는 13·16 문서 |
| 서버 로컬 디스크 | WAL(`data/wal`, 상한 10GiB), 설정 토큰, 마스터 키 | 0600/0700 |

### 4.4 UI (`ui/`, React + TypeScript)

전체 현황(기본 화면) → 앱 대시보드 → XLog → 트랜잭션 상세 → 트레이스. 액티브 트랜잭션, 서비스·SQL·외부 호출·에러 통계, 인스턴스 상세·스레드 덤프, 알림(규칙·채널·이력), 관리(앱·인스턴스·토큰·설정 변경·사용자·감사·개인정보·라이선스). 전역 상태(앱·환경·시간 범위·종류·필터)는 URL에 있다. 수집 데이터는 텍스트 노드로만 렌더한다. 상세는 15 문서, 화면별 필수 요소는 05 문서 2장.

## 5. 데이터 모델 요약과 데이터 분류표

### 5.1 핵심 엔터티

| 엔터티 | 키 | 핵심 필드 | 저장 |
|---|---|---|---|
| Application | `app_id`(서버 발급) | name, env, group, 등록 정책, Apdex T | PostgreSQL |
| Instance | `instance_id` | app_id, name(설정 → `host:port` → `host:pid`), host, pid, JVM, OS, cgroup, 에이전트 버전, 버전 태그, 가상 스레드 모드, IP 수집 모드, 상태, 설정 해시, 시계 차이 | PostgreSQL + 메모리 |
| Transaction(xlog) | `(app_id, ts, tx_id)` | env, instance_id, kind, trace_id/span/parent, caller_app_id, service_id, version_id, http_method/status, elapsed_ms, error, error_class_id, error_group_id, apdex_t_ms, remote_ip(모드), user_id(모드), sql_count/time, ext_count/time, cpu_time_ms(결측 가능), alloc_bytes(결측 가능), thread_name_id, profile_captured, sql_ids(A-10) | ClickHouse 30일 |
| Profile step | `(app_id, tx_id, seq)` | parent_seq, type(SQL/DBC/COMMIT/ROLLBACK/HTTP/METHOD/ASYNC/ERROR/STACK/MESSAGE), start_offset_ms, elapsed_ms, name_id, target_id, rows, status, error, detail(≤4KB, 마스킹), stack(frame id 배열) | ClickHouse 7일 |
| Stat(10초 창) | `(app_id, sql_id, db_id, ts)` / `(app_id, host_id, ts)` | count, error_count, sum_ms, max_ms, fetch_rows | ClickHouse 14일 → 1m 90일 → 1h 1년 |
| Metric | `(app_id, instance_id, name, ts)` | value, 종류(gauge/counter)는 레지스트리 | ClickHouse 14일 → 1m/1h |
| Dictionary | `(app_id, kind, hash64)` | text(≤64KB, truncated 플래그), norm_version, first/last_seen | PostgreSQL |
| Event | id | app_id, env, ts, type(deploy/start/stop/config/state), title, detail, version | PostgreSQL |

### 5.2 데이터 분류표 (SEC-30)

새 필드를 추가하는 모든 변경은 이 표를 갱신해야 한다(03 공통 DoD). "개인정보 가능" 필드의 기본값은 수집 안 함 또는 마스킹이다.

| 필드 | 분류 | 기본 수집 | 마스킹·모드 | 보존 | 삭제 경로 |
|---|---|---|---|---|---|
| 서비스 이름(URL 패턴) | 내부 | 수집 | 쿼리스트링 제외, 숫자·UUID 세그먼트 정규화, 사전 상한(개수 10,000, 추정 바이트 4MiB·개수 상한에 비례, ADR-0010 C-120) | 사전 90일 미참조 정리 | 사전 관리자 삭제 |
| URL(원 경로) | 개인정보 가능 | 경로만 | `capture.query-string: off`(기본)/whitelist/full, 길이 2KB | xlog 30일 | 삭제 API(tx 범위) |
| HTTP 헤더 | 개인정보 가능 | 수집 안 함 | 화이트리스트에 있는 이름만(소문자, 최대 10개, 이름 128B), 값 1KiB, 값 없는 헤더는 보내지 않음, 원격 설정 불가 | xlog 30일 | 삭제 API |
| remote_ip | 개인정보 가능 | 설치 시 선택 강제 | `full`/`masked`(권장 기본)/`off`, trusted-proxies가 있을 때만 XFF(마지막 32줄, 오른쪽 2,048자를 항목 경계로 절단, 오른쪽 32홉까지) | xlog 30일 | 삭제 API(IP 기준) |
| user_id | 개인정보 가능 | 수집 안 함 | `off`(기본)/`plain`/`hashed`(base64url(HMAC-SHA256(앱 솔트, 정규화 id)) 앞 16자, 솔트가 없으면 보내지 않음, ADR-0010 C-163). 정규화: ISO 제어문자 제거, 128자 절단, trim, UTF-8 | xlog 30일 | 삭제 API(user_id 기준) |
| SQL 정규화문 | 내부 | 수집 | 리터럴 → `?`, 실패 시 원문 미전송(`<unparsed>`) | 사전 | 사전 관리자 삭제 |
| SQL 바인드 파라미터 | 개인정보 가능 | 수집 안 함(`masked` 기본: 값·타입·길이 모두 보내지 않음, ADR-0010 C-181) | `masked`(기본)/`partial`(`capture.sql-parameters.whitelist-columns` ≤256개의 `<column> = ?` 위치만 Masker 뒤 값, 나머지 위치는 `[String(11)]`처럼 타입·길이)/`full`(전 값 Masker 뒤, 서버는 WO-71 전까지 저장 안 함 C-148, 관리자 열람·감사). detail 형식 `1='<email>', 2=[String(13)], 3=42, 4=NULL`, JDK 값 타입만 렌더(byte[]는 길이, 그 밖의 객체는 타입명, toString 금지, LOB·스트림 안 읽음), 값 256자·위치 64·실행당 4,096자·배치는 첫 세트, 실행 뒤 폐기 | profile 7일 | 삭제 API |
| 예외 메시지 | 개인정보 가능 | 수집(마스킹 후) | 1KB 상한, 정규식 마스킹(이메일·전화·주민번호·카드(Luhn 검사)·IP), 사용자 패턴 평가가 실패하면 메시지 전체 `<masked>`(fail closed) | xlog·profile | 삭제 API |
| 스택 트레이스 | 내부 | 수집 | 프레임 사전 id, 깊이 30/64. 출처 둘(WO-19, ADR-0010 C-240 (11)): ERROR step은 예외로 끝난 트랜잭션의 `getStackTrace` 사본 앞 `capture.stack-depth`개(최대 30)와 첫 앱 프레임 `error_top_frame_id`(줄 번호 없음), STACK step은 1초 넘게 실행 중인 요청의 느린 스택 표본(`transaction.slow-stack.*`, 깊이 64, 트랜잭션당 최대 5개, 사이클당 10개) | profile 7일, 대표 스택은 error_groups | - |
| 스레드 덤프 본문 | 개인정보 가능(비밀값 가능) | 명령 시만 | 서버 마스터 키 봉투 암호화 저장, 운영자 이상 열람(감사) | 30일 | 자동 만료 |
| 바인드 파라미터 `full` 값 | 개인정보 가능 | `full` 모드일 때만 | ClickHouse에도 봉투 암호화 컬럼(`*_enc`)으로 저장, `pii.view` 권한자만 복호화 열람(감사). 권한 없는 요청은 403이 아니라 `masked_by_role`로 강등 반환 | profile 7일 | 삭제 API |
| user_id 해시 솔트 | 비밀값 | 앱 생성 시 | 앱별 솔트를 PostgreSQL에 암호화 저장, ServerHello로 에이전트에 전달 | 앱 수명 | 앱 삭제 |
| 환경변수·시스템 프로퍼티 덤프 | 비밀값 | 명령 시만(관리자) | 에이전트 측 키·값 패턴 마스킹(끄기 불가), 암호화 저장, 열람 감사 | 30일 | 자동 만료 |
| 에이전트 토큰 | 비밀값 | - | 서버 해시만, 발급 시 1회 표시, 로그·번들 마스킹 | - | 폐기 |
| 알림 채널 URL·SMTP 비밀번호 | 비밀값 | - | 마스터 키 AES-256-GCM, UI 마스킹 | - | 삭제 |
| 사용자 비밀번호 | 비밀값 | - | bcrypt cost 12 | - | - |
| 감사 로그 | 내부(개인정보 가능: 행위자·열람 대상) | 수집 | 비밀값 마스킹 | 1년(설정) | API 삭제 불가, 만료 삭제 |
| 메트릭 | 내부 | 수집 | 시리즈 상한 | 14일/90일/1년 | - |
| 인스턴스 메타(호스트·PID·JVM) | 내부 | 수집 | - | 인스턴스 보관 정책 | 인스턴스 삭제 |
| 스레드 이름(`thread_name_id` 사전) | 내부(앱이 이름에 사용자 값을 넣으면 개인정보 가능) | 수집 | 앞 256자에서 UUID·8자 이상 16진·`-` 뒤 숫자 제거, 에이전트당 1,000 이름(넘으면 `_other_`). 원래 이름은 개발 빌드 JSONL 테스트 익스포터에만 | 사전 90일 미참조 정리 | 사전 관리자 삭제 |
| 트랜잭션 CPU 시간·할당 바이트 | 내부 | 측정할 수 있을 때만(가상 스레드·다른 스레드 종료·미지원이면 결측, D-23) | - | xlog 30일 | 삭제 API(tx 범위) |
| 트랜잭션 flags(가상 스레드·leaked·summarized, C-69)·`profile_captured` | 내부 | 수집 | - | xlog 30일 | 삭제 API(tx 범위) |
| step `repeat_count`·`truncated`·`total_steps` | 내부 | 수집 | - | profile 7일 | 삭제 API |
| 에이전트 유효 설정·`config_hash`(값·출처) | 내부 | 수집(기동 로그, Hello) | 비밀 키는 `argos_****`, 해시에서 토큰 제외 | 인스턴스 보관 정책 | 인스턴스 삭제 |
| 에이전트 로그·기동 실패 stderr 한 줄(C-78) | 내부 | 로컬 파일 | INFO 이하에 수집 데이터 0(SEC-26), 토큰 `argos_****`, 인용 값은 마스킹 뒤 64자 절단, 디렉터리 0700 | 로컬 롤링 | 운영자 삭제 |
| 에이전트 자가 진단 스냅숏 파일(C-95) | 내부 | 개발 빌드에서 테스트 키를 줄 때만 | 에이전트 자체 지표·이름만 | 덮어씀 | 파일 삭제 |
| Argos 사용자 세션 IP(`user_sessions.ip`) | 개인정보 가능(보안 기록) | 로그인·리프레시 때 | 전체 주소, `default-ip-mode` 미적용, 관리자·본인만 열람(ADR-0010 C-117) | 세션 만료·폐기 뒤 7일 | 세션 폐기·사용자 삭제·만료 정리 |
| Argos 사용자 세션 UA(`user_sessions.user_agent`) | 개인정보 가능(낮음) | 수집 | 256자 절단, HTML 렌더 금지 | 세션과 같음 | 세션과 같음 |
| 리프레시 토큰 해시(`user_sessions.refresh_hash`) | 비밀값 파생 | 발급 때 | SHA-256 hex만 저장, 원문 미저장, 로그·번들 제외 | 세션 수명 | 세션 폐기·사용자 삭제 |
| 감사 로그 IP·UA(`audit_logs.ip`·`user_agent`) | 개인정보 가능(보안 기록) | 감사 이벤트 때 | 전체 주소(C-117), UA 256자, before/after는 `AuditMasking` 뒤 저장 | 감사 로그와 같음 | 파티션 DROP(만료) |
| 설정 토큰(32B base64url) | 비밀값 | 활성 ADMIN이 없을 때 기동 시 생성(ADR-0010 C-134) | 메모리·`conf/setup-token` 0600, 로그 1줄(DSN-16-12), 번들 제외 | 30분 또는 관리자 생성 즉시 | 파일 삭제·메모리 폐기 |
| JWT 서명 키(Ed25519) | 비밀값 | 설치 시 생성 | `conf/jwt.key` 0600 또는 환경변수, 로그·번들 제외, kid 회전 | 교체까지 | 키 교체 |
| DB 계정 비밀번호(PG owner·app·audit·backup, CH writer·reader·migrator) | 비밀값 | 설치기 생성 | 파일 0600·psql 변수, CH는 SHA-256만, 로그·유효 설정 마스킹 | 교체까지 | 교체 |
| `ch_schema_history.error` | 내부 | 마이그레이션 실패 때 | 한 줄 2,000자 | 영구 | - |
| `users.kiosk_ip_allowlist`, `pending_registrations.host` | 내부 | 설정·등록 때 | - | 행과 같음 | 행 삭제 |
| xlog `dispatch_count`(C-17, WO-12) | 내부 | 수집 | REQUEST 1, 다른 디스패치마다 +1 | xlog 30일 | 삭제 API(tx 범위) |
| xlog flags `streaming`·`timed_out`(C-17·C-69, F-A34) | 내부 | 수집 | - | xlog 30일 | 삭제 API(tx 범위) |
| 액세스 JWT(`argos_at` 쿠키) | 비밀값 파생 | 로그인·리프레시 때 | 저장 안 함(서명 검증), HttpOnly 쿠키로만, 로그 마스킹 | 토큰 수명(16 §7.1) | 만료 |
| CSRF 토큰 | 비밀값 파생 | 요청 때 | 저장 안 함(더블 서브밋 쿠키), 로그 마스킹 | 쿠키 수명 | - |
| 세션 내부 열(`user_sessions.family_id`·`rotated_at`·`rotated_from`·`revoked_reason`·`idle_expires_at`·`absolute_expires_at`) | 내부(보안 기록) | 발급·회전·폐기 때 | - | 세션과 같음 | 세션과 같음 |
| 로그인 실패 기록(`login_failures_unknown`, `users.failed_logins`·`lockout_level`) | 내부(미존재 이름은 SHA-256 가명) | 로그인 실패 때 | 미존재 이름 원문 미저장, `argos_app` DML·`argos_backup` SELECT | `login_failures_unknown` 상한 10만 행(오래된 실패부터 삭제) | users는 성공 로그인·관리자 해제·비밀번호 변경/재설정 때 초기화, 미존재 이름은 축출만 |
| 사용자 권한(`user_permissions`) | 내부(관리자 부여 기록) | 부여 때 | 부여자·시각 기록 | 사용자와 같음 | 사용자 삭제 시 CASCADE |
| 사용자 애플리케이션 범위(`users.app_scope`, `user_app_grants`: 앱 id·앱 그룹 이름, PG V019, ADR-0010 C-276) | 내부(관리자 부여 기록, 그룹 이름은 운영자 입력) | 범위·부여 변경 때 | 부여자·시각 기록, 변경은 감사 `APP_ACCESS_CHANGED`(before/after), 그룹 이름은 `x-argos-untrusted`·HTML 렌더 금지, 개인정보 없음 | 사용자와 같음(사용자당 ≤ 500건) | 사용자 삭제(soft delete) 때 부여 행 삭제, `all`로 바꾸면 전부 삭제 |
| 사용자 이메일(`users.email`, 선택, ≤ 254자, PG V023, ADR-0010 C-284 (4)) | **개인정보 가능** | 관리자 설정 또는 본인 변경(현재 비밀번호 확인) 때 | 형식 검사만(확인 메일 없음), 관리자·본인만 조회(관리 API·`/account/email`), 서버 로그·감사 before/after·통지 이력에 값 없음(감사는 `email_set` 여부만, `USER_EMAIL_CHANGED`), `x-argos-untrusted`·HTML 렌더 금지, 알림 메일 발송에만 사용 | 사용자와 같음 | 사용자 삭제(soft delete) 때 NULL, 본인·관리자가 비우면 NULL |
| 조직(`teams`: 이름 1~64자·설명 ≤ 256자, `team_members`: 사용자 id, `team_apps`: 앱 id·앱 그룹 이름, PG V023, C-284 (1)~(2)) | 내부(관리자 입력, 이름·설명·그룹 이름은 운영자 입력) | 조직·구성원·담당 서비스 변경 때 | 추가자·시각 기록, 변경은 감사 `TEAM_CREATED`·`TEAM_UPDATED`·`TEAM_DELETED`·`TEAM_MEMBERS_CHANGED`·`TEAM_APPS_CHANGED`(before/after), 이름·설명·그룹 이름은 `x-argos-untrusted`·HTML 렌더 금지, 개인정보 없음 | 조직이 있는 동안(조직 ≤ 200, 조직당 구성원 ≤ 500·담당 ≤ 200, 사용자당 조직 ≤ 20) | 조직 삭제 때 CASCADE, 사용자 삭제(soft delete) 때 소속 행 삭제 |
| 엔터티 카탈로그(PG `entities`: 종류·정체성 키·이름·환경·앱/인스턴스 id·처음/마지막 시각, `entity_sources`: 출처·시각, `entity_tags`: 출처별 키·값, `entity_relations`: 관계·출처·시각, `entity_aliases`: 다른 정체성 키·출처·만든 사람, `team_entities`: 조직·엔터티, V028, ADR-0011 C-288·C-295 (1)·C-301) | 운영 식별자(앱·인스턴스 이름, 에이전트가 보낸 호스트 이름, JDBC 대상의 DB 호스트·포트·Oracle 서비스 이름. 계정·비밀번호·URL 매개변수는 에이전트가 이미 버린 `db_target`에서 읽으므로 없음) + 운영자 입력(태그·별칭·배정) | 에이전트 Hello·`db_target` 사전 항목·통합 대상 등록 때(설정 없이 항상) | 개인정보 없음. 이름·주소·태그·별칭은 `x-argos-untrusted`·평문 렌더(HTML·`title` 속성 금지), 가시성 C-289(16 §7.11), 운영자 태그·별칭·조직 배정 변경은 감사 `ENTITY_TAGS_CHANGED`·`ENTITY_ALIAS_ADDED`·`ENTITY_ALIAS_REMOVED`·`TEAM_ENTITIES_CHANGED` | host·database와 agent·discovery 관계는 90일 미갱신 시 정리(운영자 태그·배정·별칭·admin·integration 출처가 있으면 유지), service·instance는 앱·인스턴스 행을 따름(엔터티 ≤ 50,000·관계 ≤ 200,000) | 엔터티 삭제 때 출처·태그·관계·별칭·배정 CASCADE, 조직 삭제 때 배정 CASCADE |
| 대시보드 조직 공유(`dashboard_teams`: 대시보드 id·조직 id, `dashboards.visibility` `team`, PG V023, C-284 (3)) | 내부 | 공개 범위 저장 때 | - | 대시보드와 같음(대시보드당 조직 ≤ 10) | 대시보드·조직 삭제 때 CASCADE |
| 조직 통지 설정(`team_notification_settings`: 구성원 이메일·최소 심각도·복구 통지, `team_notification_channels`: 채널 id ≤ 10, PG V024, ADR-0010 C-284 (5)) | 내부(관리자 설정) | 설정 때 | 채널 id·플래그만, 주소 없음. 변경은 감사 `TEAM_NOTIFICATION_CHANGED`(before/after) | 조직과 같음 | 조직 삭제 때 함께 삭제(CASCADE) |
| 개인 알림 구독(`user_alert_subscriptions`: 대상 `app`·`group`·`my_teams`, 앱 id·앱 그룹 이름, 최소 심각도, 복구 포함, PG V024, C-284 (6)) | 내부(사용자 선택, 그룹 이름은 사용자 입력) | 사용자가 "내 알림"에서 정할 때 | 주소 없음(메일 주소는 `users.email`만, 발송 때 읽어 SMTP에만 넘기고 로그·감사·전달 기록에 남기지 않음, SEC-96). 변경은 감사 `USER_SUBSCRIPTIONS_CHANGED`(before/after), 그룹 이름은 `x-argos-untrusted` | 사용자와 같음(사용자당 ≤ 50) | 사용자 삭제(soft delete) 때 삭제 |
| `settings.default_ip_mode` | 내부 | 설치·설정 때 | - | 영구 | 설정 변경 |
| 레이트 리밋 버킷 키(IP·세션 id·사용자 id) | 내부 | 요청 때 | 메모리만, 상한 있음 | 전체 리필 시간의 2배 | 자동 폐기 |
| CSP 위반 리포트 | 내부 | 브라우저 보고 때 | 저장 안 함, 로그에 directive·차단 origin·disposition만 | 로그 보존 | - |
| DB 커넥션 풀 이름(`DictionaryKind.POOL` 사전, DBC step `name_id`) | 내부 | 수집(WO-13부터) | 사전 상한 | 사전 90일 미참조 정리 | 사전 관리자 삭제 |
| 사용자 정의 대시보드 제목·설명(`dashboards.title`·`description`, C-266) | 내부(사용자 입력, 개인정보 기대 안 함) | 사용자가 저장할 때 | 제목 120자·설명 500자, 제어 문자 거부, 텍스트로만 렌더(16 §9) | 사용자가 삭제할 때까지 | 소유자·관리자 삭제(DELETE /dashboards/{id}), 사용자 행 삭제 시 CASCADE |
| 사용자 정의 대시보드 정의(`dashboards.definition`: 배치·위젯·앱/인스턴스 id·지표 이름·메모 텍스트, C-266) | 내부(사용자 입력) | 사용자가 저장할 때 | 서버 검증(닫힌 필드·종류, ≤ 256 KiB, 위젯 ≤ 50, 메모 2,000자), 텍스트로만 렌더 | 대시보드와 같음 | 대시보드와 같음 |
| 사용자 정의 대시보드 소유·편집자(`dashboards.owner_id`·`updated_by`) | 내부 | 저장할 때 | 응답에는 사용자 이름(표시 이름)만 | 대시보드와 같음 | 대시보드와 같음 |
| 에러 이슈 상태 메모(`error_issue_status.note`·`error_issue_history.note`, C-266) | 내부(사용자 입력, 개인정보 기대 안 함. 운영자가 사람 이름 등을 적을 수 있으므로 화면 안내 없이 텍스트로만 다룸) | 운영자·관리자가 상태를 정할 때 | 500자, 줄바꿈·탭 외 제어 문자 거부, 텍스트로만 렌더(16 §9), 응답 `x-argos-untrusted` | 현재 상태 1행은 다음 변경까지, 이력은 그룹당 최근 100개 | 다음 상태 변경이 현재 메모를 바꾼다. 이력 개별 삭제 API 없음(그룹당 100개 상한으로 밀려남) |
| 에러 이슈 상태·해결 버전·변경자(`error_issue_status.status`·`resolved_in_version`·`changed_by`·`changed_at`, 이력 같은 열) | 내부 | 상태를 정할 때 | 버전 128자·제어 문자 거부, 응답에는 변경자 표시 이름만(익명화된 사용자는 익명 이름) | 메모와 같음 | 메모와 같음 |
| 알림 규칙 라벨(`alert_rules.spec.labels`, C-274) | 내부(운영자 입력, 개인정보 기대 안 함) | 규칙을 저장할 때 | 키 ≤ 10·`[a-z_][a-z0-9_]{0,31}`·내장 이름 예약, 값 1~64자·제어 문자 거부, 텍스트로만 렌더. 웹훅 `alert.labels`·`items[].labels`와 템플릿 `labels.<key>`로 채널에 나감 | 규칙과 같음(이력 `alert_rule_history`) | 규칙과 같음 |
| 통지 정책·억제 규칙(`notification_policies`·`inhibition_rules`: 이름·라벨 조건 값·채널 id·묶음·재알림, C-274) | 내부(운영자 입력) | 저장할 때 | 이름 128자, 조건 값 ≤ 256자(glob ≤ 64)·제어 문자 거부, 텍스트로만 렌더. 조건 값은 라벨(앱·인스턴스 이름 등)과 비교만 하고 수집 원문을 담지 않음 | 영구(사람이 삭제) | 삭제 API |
| 라우팅 변경 이력(`alert_policy_history`: 객체 종류·id·이름·버전·동작·변경 뒤 spec·변경자, C-274) | 내부 | 변경할 때 | 응답에는 변경자 표시 이름만, 감사 이벤트 아님 | 영구 | - |
| 억제·정책 참조(`alert_events.inhibited_by`, `alert_states.inhibited_by`·`firing_notified`, `notification_deliveries.policy_id`, C-274) | 내부(서버 생성 id·플래그) | 전이·전송 때 | - | 부모 행과 같음(이벤트 365일·전송 365일) | 부모 행과 같음 |
| 리포트 스냅숏(`reports.body`, C-275: 앱 이름·env, 서비스 이름, 정규화 SQL, 예외 클래스·마스킹된 메시지 패턴, 외부 호스트 이름, 배포 버전·제목, 알림 규칙 이름과 집계 수치) | 내부(수집 데이터 파생. 사용자 ID·원격 IP·바인드 값·URL 원문·헤더는 넣지 않음) | 리포트를 만들 때(예약·즉시) | 이름 512바이트·SQL 2 KiB·메시지 1 KiB로 자르고 제어 문자 치환, 본문 ≤ 512 KiB, 응답 `x-argos-untrusted`·화면은 SafeText만, 메일 HTML은 전부 이스케이프·수집 문자열 120자·이미지·외부 참조 없음(O-P01) | `argos.retention.reports` 365일(야간 정리) | 보존 만료. 개인정보 삭제 API 대상 아님(개인 식별 필드 없음) |
| 리포트 예약(`report_schedules`: 이름·대상·종류·발송 시각·요일·채널 id·사용 여부·마지막 실행, C-275) | 내부(사용자 입력, 개인정보 기대 안 함) | 운영자·관리자가 저장할 때 | 이름 120자·제어 문자 거부, 텍스트로만 렌더 | 삭제할 때까지 | 운영자·관리자 삭제(리포트는 남음) |
| 리포트 발송 기록(`report_deliveries`: 채널 id·상태·시도 수·HTTP 상태/SMTP 응답 코드·오류 코드) | 내부 | 예약 발송 때 | 응답 본문·수신자·URL은 저장 안 함 | 리포트와 같음(CASCADE) | 리포트와 같음 |
| SLO(`slos`: 이름 1~100자·설명 ≤ 1,000자, 앱 id·서비스 키·env, SLI 종류·지연 임계(`apdex_t`·`apdex_4t`), 목표·창, 담당 조직 id, 만든·바꾼 사용자 id, PG V027, ADR-0010 C-285 (9)) | 내부(운영자 입력, 개인정보 기대 안 함) | 운영자·관리자가 저장할 때 | 이름·설명은 제어 문자 거부(설명은 줄바꿈만 허용), 텍스트로만 렌더(16 §9), 수집 데이터 원문을 넣지 않음(SEC-39). 계산 결과(SLI·예산·소진 속도)는 저장하지 않고 서버 메모리 스냅샷과 응답에만(1분마다 롤업에서 다시 계산). 변경은 감사 `SLO_CREATED`·`SLO_CHANGED`·`SLO_DELETED`(before/after) | 삭제할 때까지(전체 ≤ 500, 앱당 ≤ 50) | 운영자·관리자 삭제(연결 알림 규칙 soft 삭제), 앱 삭제 때 CASCADE, 조직 삭제 때 담당 조직 NULL |
| 장애(`incidents`: 번호·제목 1~200자, 심각도·상태·출처, 지휘자·선언자·수정자 사용자 id, 시작·안정·해결 시각, 영향 ≤ 2,000자, 고객 영향 시작·끝, 요약·원인·사후 분석 각 ≤ 20,000자; `incident_apps`: 앱 id ≤ 20; `incident_channels`: 채널 id ≤ 10; `incident_alerts`: 알림 이벤트 id·시각·규칙 id·앱 id·자동 여부·연결 사용자 id ≤ 500; `incident_timeline`: 노트(≤ 1,000개, 각 ≤ 4,000자, 작성자 id)와 자동 행(상태·심각도·지휘자·앱·알림 연결·통지 결과의 id·열거 값·건수 `detail`), PG V026, ADR-0010 C-285 (8)) | 내부(운영자 입력. 노트·영향·사후 분석은 사용자가 쓴 자유 문자열이라 개인정보를 쓸 수 있음) | 운영자가 선언·수정·노트를 쓸 때, 서버가 자동 선언·연결·통지 결과를 남길 때 | 제목은 한 줄, 텍스트는 제어 문자 거부(줄바꿈·탭만 허용), 텍스트로만 렌더(HTML 아님, 16 §9). 서버는 수집 데이터 원문(SQL·파라미터·user_id·IP·예외 메시지·스택·이벤트 상세·명령 결과)을 장애·노트·사후 분석 초안·통지에 넣지 않는다(SEC-39). 감사에는 텍스트 길이만. 타임라인의 알림 전이·이벤트·명령·증거는 복사하지 않고 원래 표에서 읽기 전용으로 합친다 | 관리자가 삭제할 때까지(진행 중 ≤ 100건, 해결 뒤 7일 안 재개) | 관리자 삭제(노트·연결 함께). 사용자 삭제는 사용자 id를 남기고 이름은 익명화된 사용자 행을 따른다 |
| DB 대상(`DictionaryKind.DB_TARGET`, SQL·COMMIT·ROLLBACK·DBC step `target_id`, WO-13) | 내부 | 수집 | `<vendor>://<host>:<port>/<db>`, 계정·비밀번호·매개변수 제거, 첫 호스트만, 안전하게 못 읽으면 벤더만. H2는 `h2:mem:<name>`, 파일 DB는 마지막 경로 조각 | 사전 90일 미참조 정리(상한 C-120 비례) | 사전 관리자 삭제 |
| Tomcat 커넥터 이름(`InstanceUpdate.connectors`, 메트릭 라벨 `connector`, WO-13) | 내부 | 수집 | 프로토콜·포트 꼴 운영 식별자 | 인스턴스 메타데이터와 같음 | 인스턴스 삭제 |
| 인스턴스 이름 기본값 `host:port`(`app.instance` 미설정 시 rename, WO-13) | 내부 | 수집 | 호스트명·포트만 | 인스턴스 메타데이터와 같음 | 인스턴스 삭제 |
| SQL step 부가 필드(SQL_TEXT truncated 플래그, `TransactionRecord.dbc_wait_ms`, ProfileStep `batch_size`·`fetch_us`·`rows`, WO-13) | 내부 | 수집 | 수치·플래그만 | xlog 30일, profile 7일 | 삭제 API(tx 범위) |
| SQL·외부 호출 전수 통계(`SqlStat`·`ExtStat`: count·error·sum·max·`buckets[15]`·`sum_exec/fetch`) | 내부 | 수집(WO-16부터) | - | `sql_stat_raw`·`ext_stat_raw` 원본 14일, 롤업 정책 | - |
| 평문 접속 선언(`AgentHello.plaintext`) | 내부 | 수집 | - | 인스턴스 보관 정책 | 인스턴스 삭제 |
| 프로파일 트랜잭션 종류(`TransactionProfile.kind`, C-138) | 내부 | 수집 | - | profile 7일 | 삭제 API |
| 요청 ID(`request_id`, `capture.request-id-header`, C-124) | 내부(헤더 값에 사용자 값이 들어가면 개인정보 가능) | 수집 안 함(설정한 경우만) | 헤더 1개, 값 128B 절단, 원격 설정 불가(10 §12 기본 불허) | xlog 30일 | 삭제 API(tx 범위) |
| ClickHouse `system.query_log` 조회 문(바인딩된 검색 값 `user_id`·`request_id`·`trace_id` 포함, WO-23) | 개인정보 가능 | 기록(ClickHouse 기본 동작) | 조회 API로 노출하지 않는다. `argos_reader`와 운영자의 DB 직접 접근만. hashed 모드의 user_id는 해시 값만 남는다 | 7일(config.d TTL) | TTL 만료. 개인정보 삭제 요청 안내에 '조회 기록은 7일 안에 자연 삭제'를 적는다(WO-28 문서) |
| 브라우저 localStorage UI 선호 키 `argos.ui.{live,sidebar,lang,refreshAt,recentApps,cols}`(WO-30) | 내부(UI 선호, 개인정보·비밀값 아님) | 수집 안 함(서버로 보내지 않음) | `refreshAt`은 탭 간 single-flight용 epoch ms(토큰 아님), `recentApps`는 앱 id ≤ 5, `cols`는 표 50·열 64 상한 | 브라우저 | 브라우저 저장소 삭제 |
| `pending_registrations.home_app_id`(WO-22, V004) | 내부(내부 앱 id, 개인정보 아님) | 등록 대기 때 | - | 행과 같음 | 행 삭제, 기준 앱 삭제 시 CASCADE |
| 액티브 게이지 `argos_active_transactions`(ClickHouse `metric`·`metric_1m`·`metric_1h`, WO-22, C-178 (1)) | 내부 | 수집(액티브 스냅숏마다) | 개수만, 트랜잭션 내용 없음 | 메트릭과 같음(14일/90일/1년) | - |
| 인스턴스 1시간 롤업 `instance_stat_1h`(ClickHouse V003, WO-27, C-212 (1)) | 내부(집계, 개인정보 없음) | 수집(`instance_stat_1m` 캐스케이드) | 인스턴스·종류별 건수·합계·상태(DD 백분위 상태)만, 트랜잭션 내용 없음 | 1h 롤업과 같음(365일) | 파티션 만료 |
| 정합 검사 결과 `reconcile_results`(PG V005, WO-27, 12 §9.1) | 내부(운영 메타데이터, 개인정보 없음) | 야간 정합·재구축 때 | `app_id`·테이블 이름·불일치 분 수·재구축 결과·digest(`detail` JSON)만 | 영구(깨끗한 날은 요약 1행) | - |
| 서비스 Apdex T 오버라이드 `service_apdex_overrides`(PG V006, WO-27, D-17) | 내부(설정, 개인정보 없음) | 설정 변경 때 | `app_id`·`service_id`·`apdex_t_ms`·`updated_at`·`updated_by`(사용자 UUID, 외래 키 없음)만, 앱당 1,000행 상한 | 행과 같음 | 행 삭제, 앱 삭제 시 CASCADE |
| 들어온 W3C `tracestate`(WO-14, ADR-0010 C-223 (9)) | 내부(다른 벤더 엔트리에 상대 시스템 값이 있을 수 있음) | 메모리 전달만(저장 안 함) | W3C 키·값 규칙 검사, 512자·32멤버를 넘거나 규칙을 어기면 통째로 버림, `argos` 엔트리는 `propagation.argos-state.hosts` 대상으로 나갈 때만 붙임 | 트랜잭션 수명(메모리) | - |
| `TransactionRecord.caller_app_id`(WO-14, C-223 (9)) | 내부(신뢰하지 않는 값, 서비스 맵·트레이스 연결용) | 수집(들어온 `tracestate`의 `argos` 엔트리가 있을 때만, 없으면 0) | 앱 id(u32)만 | xlog 30일 | 삭제 API(tx 범위) |
| HTTP 외부 호출 step detail `METHOD host[:port]/경로`(WO-14, C-223 (9)) | 개인정보 가능(경로 세그먼트에 식별자가 섞일 수 있음) | 수집 | 쿼리스트링·프래그먼트·`;` 경로 매개변수 제거, userinfo 제거, 제어문자 `?`, 4KiB(4,096자) 절단. 앱이 직접 넣어 보존한 `traceparent`가 있으면 ` traceparent=<값>`을 덧붙임 | profile 7일 | 삭제 API |
| HOST 사전 원문 `scheme://host:port`(`DictionaryKind.HOST`, HTTP step `target_id`, ADR-0010 C-142, WO-14) | 내부 | 수집 | scheme·host 소문자, 기본 포트도 적음, IPv6 대괄호, userinfo·경로·쿼리 없음 | 사전 90일 미참조 정리(상한 C-120 비례) | 사전 관리자 삭제 |
| 외부 호출 실패 분류 `ProfileStep.failure`(WO-14, F-A05, C-223 (3)·(9)) | 내부 | 수집 | `NONE`·`TIMEOUT`·`CONNECT_FAIL`·`HTTP_5XX`·`OTHER` 열거값만(원인 기준, 예외 내용 없음) | profile 7일 | 삭제 API |
| 알림 단위 상태 `alert_states`(PG V007, WO-25, ADR-0010 C-226 (13)) | 내부(운영 상태). `target_name`은 인스턴스 이름·서비스 이름·호스트 원문(사전과 같은 분류), `acked_by`는 사용자 UUID, `ack_note`는 사용자가 쓴 자유 문자열(개인정보를 쓸 수 있음) | 평가·전이 때(규칙×단위 1행) | 수집 원문(SQL·예외·URL 원문·user_id) 없음. `ack_note` 512자, HTML 렌더 금지 | 규칙·단위가 있는 동안(RESOLVED·OK도 행 유지) | 규칙 삭제·단위 정리 시 행 삭제 |
| 알림 음소거 `mutes`(PG V007, WO-25, C-226 (13); V025에서 `maintenance_windows`의 `origin = mute` 행으로 옮기고 표 삭제, ADR-0010 C-285 (2)) | 아래 점검 시간 행과 같음 | - | - | - | - |
| 점검 시간 `maintenance_windows`(PG V025, ADR-0010 C-285 (2)): 이름 1~100자·사유 ≤ 512자, 출처(`maintenance`·`mute`), 범위(모든 앱 여부·앱 id·앱 그룹 이름·조직 id·env·인스턴스 id·규칙 id, 각 ≤ 50), 일정(1회 시작·끝 또는 매주 요일 비트·시작 시각·길이 5~1,440분·반복 끝 날짜), 지금 종료 시각·회차 건너뜀·시작/끝 이벤트 기록 표시, 만든·바꾼 사용자 id, 버전 | 내부(운영자 입력). 이름·사유는 사용자가 쓴 자유 문자열(개인정보를 쓸 수 있음, 개인정보 기대 안 함) | 운영자 생성·수정 때, 이력 행의 1회 음소거 때 | 이름·사유는 텍스트로만 렌더(SafeText, 16 §9), 수집 데이터 원문을 넣지 않음(SEC-39), 통지 본문에 사유를 넣지 않음. 전체 200개, 1회 최대 30일 | 끝난 창은 30일 뒤 정리(엔진 1시간마다) | 운영자 삭제(API), 앱 삭제 때 그 앱만 덮는 창 삭제·넓은 창에서 앱 id 제거 |
| 점검 이벤트 `events` type `maintenance`(PG `events`, C-285 (2)) | 내부 | 점검 회차 시작·끝 때 범위의 앱마다(≤ 500앱) | 제목 = 점검 이름, detail = `{"phase":"start|end","window_id":...}`만 | `events`와 같음 | `events`와 같음 |
| 알림 그룹 값 `alert_states.group_values`·`alert_events.group_values`(PG V031, ADR-0011 C-295 (3)) | 운영 식별자(범용 메트릭의 엔터티 태그·시리즈 라벨: DB 인스턴스 주소, 서비스·호스트·환경 이름, 운영자 태그). 개인정보 아님. `target_name`에 같은 값의 표시 텍스트 `key=value, …`(≤ 256자) | `metric_query` 규칙 단위의 전이 때(그 밖의 단위는 NULL) | JSON 객체, 키 ≤ 4, 값 ≤ 256자, 4 KiB 검사 제약. 화면은 텍스트로만(HTML·`title` 속성 금지), 통지 라벨로 전달 | 부모 행과 같음(이벤트 365일, 상태는 단위가 있는 동안) | 부모 행과 같음. 24시간 보고 없는 그룹·쿼리 변경 시 단위 행 삭제 |
| 알림 대비 상태 열(`alert_states.maintenance_id`·`ack_expires_at`·`escalation_base_at`·`escalation_sent`·`renotify_count`·`captured`, `alert_events.maintenance_id`·`ack_expires_at`, `notification_deliveries.escalation_step` 1~3, PG V025, C-285 (2)~(6)) | 내부(서버 생성 id·시각·단계 키·카운터·플래그) | 전이·통지 때 | 수집 원문 없음. `escalation_sent`는 `p:<정책 id>:<n>`·`t:<조직 id>:<n>` 꼴 키만 | 부모 행과 같음 | 부모 행과 같음 |
| 에스컬레이션·재통지 상한 설정(`notification_policies.spec`의 `escalation`(≤ 3단계)·`renotify_max`, `team_notification_settings.escalation` JSONB(≤ 2단계), 규칙 spec의 `renotify_max`·`on_fire_capture`·`declare_incident`, C-285 (3)·(6)·(8)) | 내부(운영자 설정: 분·채널·조직·사용자 id·열거값) | 저장 때 | 단계마다 지연 5~1,440분·채널 10·조직 10·사용자 20, 메일 주소 없음(사용자 id만) | 정책·조직·규칙과 같음 | 정책·조직·규칙 삭제와 같음 |
| 발생 순간 증거 `alert_event_captures`(PG V025, C-285 (6)): 이벤트 id·시각·규칙 id·앱 id·인스턴스 id·인스턴스 이름·종류(`thread_dump`·`heap_histogram`)·명령 id 또는 건너뜀 사유(닫힌 목록) | 내부. `instance_name`은 인스턴스 이름 원문(사전과 같은 분류) | critical 발화의 자동 수집 때(발화당 인스턴스 ≤ 3, 이벤트당 행 ≤ 50) | 덤프·히스토그램 본문은 저장하지 않고 명령 결과(`command_results`, 16 §8 봉투 암호화)를 가리킨다. 응답의 인스턴스 이름은 untrusted | 30일(1시간마다 정리) | 시간 정리. 결과 본문은 명령 결과 보존을 따른다 |
| 시스템 명령(`commands.requested_by` NULL, PG V025, C-285 (6), SEC-97) | 내부(서버 생성) | 알림 엔진의 자동 수집 때(서버 전체 10분 20건) | 행위자 `system`(감사 `COMMAND_REQUESTED`의 행위자 system). 결과는 그 앱을 보는 운영자 이상만 열람 | 명령과 같음 | 명령과 같음 |
| 알림 설정 점검 결과(`GET /alerts/health`, 응답 전용, C-285 (5)) | 내부(규칙·채널·조직·점검 이름은 운영자 입력) | 저장 안 함(요청마다 계산) | 이름은 untrusted, 전역 대상(채널·조직·SMTP·라우팅)은 모든 앱 범위 사용자에게만 | 저장 안 함 | - |
| 알림 규칙 soft delete `alert_rules.deleted_at`(PG V007, WO-25) | 내부 | 규칙 삭제 때 | - | 영구(`alert_events`가 참조) | - |
| 웹훅 서명 키 `webhook_signing_keys`(PG V008, WO-25, 16 §8.4, C-226 (13)) | 비밀값 | 웹훅 채널 생성·회전 때 | `key_enc` 봉투 암호문(AES-256-GCM, 마스터 키, AAD에 채널·키 id), `key_id`는 화면에 보이지 않음, 로그·번들 제외. 유효 키 최대 2개(회전 뒤 7일 유예) | 회전 뒤 7일(`retire_after`), 현재 키는 채널 수명 | 일일 정리, 채널 삭제 시 즉시 삭제 |
| 알림 채널 상태 열 `notification_channels.status`·`consecutive_failures`·`last_success_at`·`last_failure_at`·`deleted_at`(PG V008, WO-25) | 내부(운영 상태) | 전달 결과·삭제 때 | - | 행과 같음(삭제된 채널은 비밀값을 지운 행만 남김) | soft delete(`config_enc` 비움·서명 키 삭제) |
| 이메일 채널 수신자 주소(`notification_channels.config_enc` 안, WO-25, C-226 (5)·(13)) | 개인정보 가능 | 관리자 입력 때 | 평문 저장 안 함: `config_enc` 봉투 암호화(마스터 키), 화면·`config_masked`는 `o***@example.com` 꼴 마스킹, 채널당 20개 | 채널 수명 | 채널 삭제(soft delete 때 `config_enc` 비움) |
| 알림 전달 기록 `notification_deliveries`(PG V001·V008·V024, WO-25, F-S27, C-226 (13), C-284 (7)) | 내부 | 알림 이벤트×대상(채널, 또는 사용자 메일)마다 | `attempt`·`status`(pending·sent·failed·dropped)·마지막 `http_status`·`error`는 오류 코드만, 응답 본문·URL·수신자 없음. 대상은 `target_kind`(channel·team·user)·`target_id`(채널·조직·사용자 id)·`recipient_user_id`(메일의 사용자 id)로만 남기고 메일 주소는 남기지 않는다(SEC-96) | 365일 | 일일 정리 |
| 알림 전이 사유 `alert_events.reason`(PG V009, WO-38, ADR-0010 C-227 (3)·C-228 (2)(7)) | 내부(운영 코드, 개인정보 없음) | 상태 전이 때. `alert` push에도 같은 값 | 닫힌 목록 `condition`·`cleared`·`escalated`·`acked`·`resolved`·`target_gone`·`rule_disabled`·`rule_deleted`·`no_data`·`data_returned`, V025부터 `unacked`·`ack_expired`(C-285 (4))만(검사 제약), V009 이전 행은 null | 365일(`alert_events`와 같음) | 일일 정리 |
| 알림 규칙 이력 표시 이름 `changed_by_name`(응답 전용, WO-38, C-228 (7)) | 내부(사용자 이름, untrusted 표시) | 저장 안 함(조회 때 `users`에서 파생) | `x-argos-untrusted`, HTML 렌더 금지, 삭제된 사용자는 null | 저장 안 함 | - |
| 알림 규칙 요약 `AlertRuleRef.metric`·`unit`(응답 전용, events·`/overview/alerts`·대시보드 `firing[]`, WO-38, C-228 (7)) | 내부(규칙 정의에서 파생) | 저장 안 함 | F-S31 메트릭 닫힌 목록·단위 열거값만 | 저장 안 함 | - |
| 메트릭 라벨 `mount`(`system_disk_*_bytes`, WO-16, ADR-0010 C-229 (9)) | 내부(경로에 사용자 이름이 들어갈 수 있음) | 수집(Linux 로컬 파일 시스템, 최대 16개) | `/home/<name>`·`/Users/<name>`·`C:\Users\<name>` 세그먼트를 에이전트가 `~`로 바꿔 보냄, 같은 라벨은 첫 마운트만 | 메트릭과 같음(14일/90일/1년) | - |
| 메트릭 라벨 `iface`·`pool`·memory pool·buffer 이름·표 밖 GC 원문 이름(WO-16, C-229 (9)) | 내부(운영 식별자: 네트워크 인터페이스·풀·JVM 메모리 영역·GC 이름) | 수집 | 레지스트리·시리즈 상한(`metrics.max-series` 500), 표 밖 GC는 원문 이름 그대로(앱 설정 값) | 메트릭과 같음(14일/90일/1년) | - |
| 인스턴스 메타 `cgroup`(`AgentHello.cgroup` `v1`·`v2`·`none`, WO-16, C-229 (9)) | 내부 | 수집 | 열거값만 | 인스턴스 보관 정책 | 인스턴스 삭제 |
| 액티브 스냅숏 항목(`ActiveSnapshot`: 서비스·경과·상태·SQL 정규화문·`user_id`·`remote_ip` 등, WO-16, C-225 (1)·C-229 (9)) | 개인정보 가능(`user_id`·`remote_ip`) | 수집(5초마다) | `user_id`·`remote_ip`는 `TransactionRecord`와 같은 캡처 모드를 적용한 값(위 user_id·remote_ip 행), SQL은 `sql_id`(정규화문 사전)만 | 서버 메모리에 인스턴스당 최신 1개만, 세션 종료 시 폐기(저장 안 함) | 세션 종료 |
| 에이전트 토큰 폐기 기록 `agent_tokens.revoked_by`·`revoke_reason`(PG V010, WO-26, ADR-0010 C-231 (1)) | 내부. `revoked_by`는 사용자 UUID, `revoke_reason`은 관리자가 쓴 자유 문자열(개인정보를 쓸 수 있음) | 관리자 폐기 때(서버·명령줄 폐기는 `revoked_by` null) | `revoke_reason` 512자, 감사 로그에는 길이만, HTML 렌더 금지. 사용자 삭제 시 `revoked_by` null(ON DELETE SET NULL) | 토큰 행과 같음 | 토큰 행 삭제 |
| 원격 명령 부가 열 `commands.args`·`sent_at`·`error_code`(PG V011, WO-26, C-231 (3)) | 내부 | 명령 요청·전송·종료 때 | `args`는 THREAD_STACK의 `thread_id`·`tx_id`(숫자만, 8항목·값 256B), 비밀값·수집 원문 없음. `error_code`는 닫힌 목록(`rejected`·`cooldown`·`agent_failed`·`agent_expired`·`ttl`·`timeout`·`session_ended`·`invalid_result`, 검사 제약), 에이전트 문자열 아님 | 30일(`argos.retention.command-results`), 인스턴스당 최신 100건 | 일일 정리, 인스턴스 삭제 시 삭제 |
| 명령 결과 형식 `command_results.content_type`(PG V011, WO-26) | 내부 | 결과 수신 때 | `text/plain`·`application/json`만. 본문은 기존 `body_enc`(봉투 암호화, SEC-22) | 명령 결과와 같음(30일) | 명령 행 삭제 시 CASCADE |
| 진단 명령 결과(HEAP_HISTOGRAM: 상위 100 클래스 이름·모듈·객체 수·바이트·합계, GC_RUN: 전후 힙 바이트·소요·GC 횟수, LOADED_CLASSES: 클래스 수·패키지 접두·클래스 이름 ≤ 5,000, ADR-0010 C-279 (5)) | 내부(코드 식별자, 수집 데이터 없음) | 명령 시만(힙 히스토그램·GC 실행 관리자, 로드된 클래스 운영자 이상) | 1 MiB 상한, `command_results.body_enc` 봉투 암호화(SEC-22), 열람은 요청자·관리자(관리자 명령 결과는 관리자만, SEC-50), 열람 때 `COMMAND_RESULT_VIEWED` 감사 | 30일 | 자동 만료, 명령 행 삭제 시 CASCADE |
| 프로파일링 세션 `profiling_sessions`(PG V020: 메서드 패턴 `<클래스 glob>#<메서드 glob>` ≤ 50·TTL·상태·요청자·중지자 사용자 id·시각·재변환 클래스 수·거부 코드, C-279 (6)) | 내부(코드 식별자, 개인정보 없음) | 관리자가 세션을 시작할 때만 | 금지 접두(JDK·javax·jakarta·에이전트·ByteBuddy)는 저장 전에 거부(SEC-25). 시작·중지·종료는 `CUSTOM_METHOD_CHANGED` 감사 | 끝난 뒤 명령 결과 보존과 같음(30일) | 보존 정리, 인스턴스 삭제 시 CASCADE |
| 힙 덤프 파일(`HEAP_DUMP`, ADR-0010 C-282 (3), F-A39): 앱 JVM 힙의 살아 있는 객체 전체(HPROF, gzip). 서버 `argos.artifacts.dir`의 `<command_id>.argos-artifact`, PG `heap_dumps`(V022: 인스턴스·앱·요청자·상태·오류 코드·크기·sha256·감싼 데이터 키·에이전트 경로·시각) | **비밀값 + 개인정보 확정**(메모리의 비밀번호·토큰·세션·개인정보를 마스킹 없이 담음) | **수집 안 함**: 에이전트 로컬 `diagnostics.heap-dump.enabled: false`가 기본이고 원격으로 켤 수 없다. 켠 에이전트에서 관리자가 명령할 때만 | 에이전트: 임시 파일 0700 디렉터리·0600, 올린 뒤 삭제(`keep-local` 기본 false), 너무 크면 올리지 않음. 서버: 파일마다 무작위 256비트 키로 AES-256-GCM 세그먼트 암호화(평문은 디스크에 닿지 않음), 키는 마스터 키 봉투 `heap_dumps.key_enc`(SEC-52, `secrets rekey`가 다시 감쌈), 0700·0600. 관리자 + 앱 범위만 내려받기(no-store·attachment), 요청·내려받기·삭제 감사(SEC-94) | 파일 7일(`argos.retention.heap-dumps-days`, 1~30), 전체 10 GiB 상한. `heap_dumps` 행(파일·키 없이)은 명령 결과와 같은 30일 | 보존 만료(파일·키 삭제), 관리자 삭제. 개인정보 삭제 API는 힙 덤프 안을 찾지 않는다(7일 보관으로 한정, 백업 세트에는 PG 행만 들고 파일은 없음) |
| 구간 최대 메트릭 `argos_http_inflight_max`(처리 중 HTTP 트랜잭션의 5초 구간 최대)·`jdbc_pool_active_max{pool}`(풀별 사용 중 커넥션의 구간 최대, DBC 획득 때 읽은 값과 표본의 최대), C-279 (7) | 내부(수치, 풀 이름은 기존 `jdbc_pool_*`와 같음) | 수집(5초 격자) | 없음 | 메트릭과 같음(14일/90일/1년) | - |
| 자가 진단 명령 결과(SELF_DIAGNOSTICS JSON: 에이전트 버전·JVM·유효 설정 키·값·출처·원격 허용 목록·수집 모드·큐·사전·에이전트 스레드·모듈 이름·상태·사유, WO-17·WO-37, ADR-0010 C-234 (1)(9)) | 내부(수집 데이터 없음, SEC-26) | 명령 시만(운영자 이상) | 토큰과 비밀 같은 키의 값은 `argos_****`, 값 안의 토큰 꼴 문자열 마스킹, 256 KiB 상한. `command_results.body_enc` 봉투 암호화(SEC-22), 열람은 요청자·관리자만(SEC-50), 열람 때 `COMMAND_RESULT_VIEWED` 감사. 환경 탭은 사용자가 '최근 자가 진단 보기'를 누를 때만 읽는다(C-234 (3)) | 30일 | 자동 만료, 명령 행 삭제 시 CASCADE |
| 브라우저가 저장하는 스레드 덤프 `.txt`(덤프 뷰어 다운로드, WO-37) | 스레드 덤프 본문과 같음(개인정보 가능) | 사용자가 다운로드할 때만 | 서버 저장 아님(비고): 이미 열람·감사된 결과를 브라우저가 텍스트로 만들어 사용자 PC에 저장. 서버 전송·외부 호출 없음 | 사용자 PC | 사용자가 삭제 |
| 명령 요청자 표시 이름 `requested_by_name`(응답 전용, 명령 목록·상세, WO-37, C-234 (9)) | 내부(사용자 이름, untrusted 표시) | 저장 안 함(조회 때 `users`에서 파생, 비고) | `x-argos-untrusted`, HTML 렌더 금지, 삭제된 사용자는 `deleted-<id>` | 저장 안 함 | - |
| 설정 변경 `config_changes.reason`·`before`·`after`와 새 열 `kind`·`status`·`target_all`·`preview`·`applied_at`·`applied_by`(PG V001·V011, WO-26, F-S29, C-231 (4)) | 내부. `reason`은 관리자가 쓴 자유 문자열(개인정보를 쓸 수 있음), `applied_by`는 사용자 UUID | 미리보기·적용·되돌리기 때 | `reason` 1KiB(제어문자 거부), HTML 렌더 금지. `before`·`after`·`preview`는 에이전트 설정 키·값(원격 허용 키만, 비밀 키는 원격 대상이 아님, 16 §5.5), `kind`·`status`는 닫힌 목록(검사 제약) | 영구(변경 이력) | 앱 행이 남는 동안 유지(앱은 soft delete) |
| 앱 서버 보관 설정 `app_config`(PG V011, WO-26, 12 §6.2) | 내부(설정, 개인정보 없음) | 설정 변경 적용 때 | 키 128자·값 1,024자, 에이전트 문자열 형식, 비밀 키 없음(원격 허용 목록 밖), 화면에서 비밀 같은 값은 `****`, `updated_by`는 사용자 UUID | 행과 같음 | 되돌리기·키 제거 시 행 삭제, 앱 행 삭제 시 CASCADE |
| 설정 변경 결과 열 `config_change_results.applied_keys`·`rejected`·`effective_config_hash`·`duration_ms`·`pushed_at`(PG V011, WO-26, SEC-23) | 내부 | 푸시·적용 결과 때 | 키 이름과 거부 코드만(`rejected`는 `[{key, code, by}]`, 에이전트 `RejectCode` 또는 서버 `not_allowed`), 값 없음, `status`는 닫힌 목록(검사 제약) | 설정 변경과 같음 | 변경 행 삭제 시 CASCADE |
| 앱 코드 패키지 `apps.app_packages`(PG V012, WO-26, C-207 (3)) | 내부(관리자 설정, 개인정보 없음) | 앱 수정(PATCH) 때 | 50개·각 255자, `java.`·`javax.`·`jdk.`·`sun.`·`io.argos.` 거부. UI가 스택 프레임 강조에만 사용 | 앱 행과 같음 | 앱 수정 |
| 앱 soft delete `apps.deleted_at`(PG V012, WO-26, C-231 (5)) | 내부 | 앱 삭제 때 | 저장 이름 뒤 `#deleted-<id>`, 토큰 폐기·세션 종료, 수집 데이터는 TTL까지 둠 | 영구(인스턴스·토큰·알림 규칙이 참조) | - |
| 사용자 soft delete `users.deleted_at`(PG V012, WO-26, C-231 (5), C-136 (3)) | 내부(사용자 이름은 익명화) | 사용자 삭제 때 | 같은 문장에서 `username`을 `deleted-<id>`로, 비밀번호 해시를 무작위 비밀값의 해시로 바꾸고 비활성·키오스크 승인·추가 권한 제거·세션 폐기. 감사 로그의 옛 이름은 유지 | 영구(토큰·명령 기록이 참조) | - |
| 토큰으로 쓴 이벤트 `events`(type `deploy`·`custom`, `created_by` null, WO-26, 02 C-12, C-153) | 내부 | 앱 에이전트 토큰 Bearer로 `POST /events` 때(홈 앱만) | 행위자는 감사 로그에 토큰 접두만(원문·해시 없음), 앱당 분당 60건 | 영구(배포 마커) | 관리자 삭제(API, `deploy`·`custom`만) |
| 이벤트 본문 `events.detail.text`(WO-26, 14 §4.12) | 내부. 사용자·배포 도구가 쓴 자유 문자열(개인정보를 쓸 수 있음) | 이벤트 작성 때 | UTF-8 2KB, `{"text": ...}`로 저장, `x-argos-untrusted`, HTML 렌더 금지 | 이벤트 행과 같음 | 관리자 삭제(API, `deploy`·`custom`만) |
| 앱 user_id 솔트 열 `apps.user_id_salt_enc`(PG V013, WO-28, ADR-0010 C-125 (2)·C-152) | 비밀값 | 처음 필요할 때 서버가 생성(에이전트 Hello·hashed 검색·삭제) | 32바이트 솔트를 봉투 암호화(마스터 키, AAD `apps:user_id_salt_enc:<id>`), 화면·API·로그·번들에 없음, `ServerHello.user_id_salt`로 TLS에서만 전달, `argos-admin secrets rekey`로 재암호화 | 앱 수명 | 앱 삭제 |
| 개인정보 삭제 작업 `privacy_jobs`(PG V014 새 열 `started_at`·`rows_affected`·`tables`·`warnings`, `subject_hash`·`subject_kind`, WO-28, 13 §9) | 내부(대상은 가명) | 삭제 요청 때 | 대상 원문 저장 안 함: 정규화 값의 SHA-256 hex(`subject_hash`, 검사 제약)만, `subject_kind`는 `user_id`·`ip`, `tables`는 테이블·파티션·뮤테이션 id·완료 여부만, `warnings`·`error`는 짧은 코드(ClickHouse 오류 코드까지, 뮤테이션 문장 없음) | 영구(삭제 이력) | - |
| 감사 외부 싱크 출력(`argos.audit.sinks` `file:` JSONL, `syslog://`·`syslog+tcp://`·`syslog+tls://` RFC 5424, WO-28, 16 §11) | 감사 로그와 같음(개인정보 가능: 행위자·IP·열람 대상) | 운영자가 싱크를 설정한 경우만 | `audit_logs` 행과 같은 내용(before/after는 `AuditMasking` 뒤), JSONL 파일 0600·100 MiB×10 롤링, syslog SD-ID `argos@32473`(문서용 PEN, C-238 (7)), 비차단 큐 | JSONL은 롤링 10개, syslog는 수신 측 정책 | 운영자 파일 삭제·수신 측 정책 |
| 감사 폴백 파일 `argos.audit.fallback-file`(WO-28) | 감사 로그와 같음 | PostgreSQL 기록이 실패할 때만 | JSONL, 0600, `audit_logs` 행과 같은 내용 | 운영자가 PG로 옮기거나 지울 때까지(자동 삭제 없음) | 운영자 삭제 |
| 감사 열람 대상 `audit_logs.subject_user_id`·`subject_tx_id`(V001 열의 실값, WO-28, SEC-81) | 개인정보 가능(누구의 데이터를 열람했는지) | 개인정보 열람 감사 때(검색·상세·민감 열람) | user_id는 검색 필터와 같이 정규화(제어문자 제거, 128자), hashed 모드면 해시 값, tx_id는 부호 있는 64비트로 저장 | 감사 로그와 같음 | 파티션 DROP(만료), API 삭제 불가 |
| 에이전트 감사 이벤트 클라이언트 IP(`AGENT_AUTH_FAILED`·`AGENT_AUTH_BLOCKED`·`AGENT_SESSION_REJECTED`의 `audit_logs.ip`, WO-28, C-158 (1)·C-238 (15)) | 개인정보 가능(보안 기록) | 에이전트 인증 실패·차단·세션 거부 때(주소당 분당 상한) | 전체 주소, 마스킹 없음(C-117 보안 기록 근거, `default-ip-mode` 미적용), 토큰 원문·해시 없음(접두만) | 감사 로그와 같음 | 파티션 DROP(만료) |
| dead-letter 블록 파일(`argos.writer.dead-letter.dir`, WO-28, C-158 (3)·C-238 (15)) | 개인정보 가능(수집 원본 행) | ClickHouse가 결정적 코드로 3회 거부한 블록만 | 삽입 본문 그대로(`RowBinaryWithNamesAndTypes`), POSIX 디렉터리 0700·파일 0600(Windows는 상위 디렉터리 권한), 영역 상한 1 GiB(넘는 블록은 버리고 `argos_collector_dropped_total{reason="dead_letter"}`), 파일 이름에 시각·테이블·코드·WAL 범위만, 내용은 로그에 없음 | 자동 삭제 없음(운영자가 재적재 후 삭제) | 운영자 파일 삭제 |
| 진단 번들 `argos-diag-<host>-<ts>.tar.gz`(`argos-admin bundle`, WO-28, 17 §4.4) | 내부(운영 정보, 로그에 수집 데이터가 남아 있을 수 있음) | 운영자가 명령을 실행할 때만 | 0600, 토큰·비밀번호·마스터 키·채널 URL·메트릭 토큰 마스킹(T-SEC-06g), 서버 로그·유효 설정·버전·상태 요약 | 운영자가 지울 때까지 | 운영자 파일 삭제 |
| PG 설정 키 `settings.retention`·`settings.storage_ttl_last_run_at`(WO-28, C-238 (3)) | 내부(운영 설정, 개인정보 없음) | 보존 변경(API·CLI)·TTL 실행 관찰 때 | 테이블별 보존 일수(설정 파일보다 우선), 마지막 TTL 실행 시각만 | 영구 | 설정 변경 |
| 이벤트 `events` type `retention_emergency`(WO-28, 13 §8) | 내부 | 비상 보존 DROP 때 | detail은 테이블·파티션·바이트·디스크 사용률·소요 ms만 | 이벤트 행과 같음 | - |
| 인스턴스 이벤트 `events` type `start`(WO-29, ADR-0010 C-240 (1)·C-244 (3)) | 내부(운영 메타데이터, 개인정보 없음) | 새 에이전트 프로세스의 첫 Hello 때 1건(agent_epoch LRU 10,000 + `instances.started_at` ≠ `process_start_ms`, PG를 못 읽으면 남기지 않음, `check_only` Hello는 남기지 않음) | `detail.agent_version`, 앱·env·인스턴스 id, 서버 시각만(호스트·사용자·설정 값 없음) | 이벤트 행과 같음 | - |
| 서버 자기 메트릭 시리즈(ClickHouse `metric` app_id 0·instance 0·env '', WO-28, 12 §9.4) | 내부 | 수집(5초 격자) | 서버 미터 이름·태그(이유·테이블·리스너 등 닫힌 목록)만, 수집 데이터 없음. `argos_ch_memory_tracking_bytes`(C-238 (13)) 포함 | 메트릭과 같음(14일/90일/1년) | - |
| TLS 리로드 요청·결과 파일 `<data>/tls/reload.request`·`reload.result`(`argos-admin tls reload`, WO-28, 16 §3.1) | 내부 | CLI 요청 때 | 요청 시각·결과 코드·인증서 만료 시각만, 키·비밀번호 없음 | 다음 요청이 덮어씀 | 파일 삭제 |
| 토큰 발급 응답 `collector_address`(응답 전용, WO-28, C-231 (9)) | 내부(설치 주소) | 저장 안 함(`argos.collector.public-address` 설정 값) | 설정한 공용 수집 주소만, 토큰과 함께 1회 표시되는 설치 스니펫에 사용 | 저장 안 함 | - |
| 감사 detail 새 키(WO-28·쌍 14 마무리): `_kill_switch`·`_not_allowed_by_instance`(CONFIG_PUSH·KILL_SWITCH), `_outcome`(CUSTOM_METHOD_CHANGED: 개수·인스턴스별 상태·거부 코드, C-238 (8)), `subject_kind`·`subject_sha256`·`app_id`·`from`·`to`(PRIVACY_DELETE_*), 테이블·파티션·바이트·사용률(RETENTION_EMERGENCY_DROP), 서브커맨드·옵션 이름·결과(ADMIN_COMMAND_EXECUTED), digest·키 수(ROLLUP_REBUILT·CONSISTENCY_CHECKED·APDEX_REAPPLIED) | 감사 로그와 같음 | 해당 감사 이벤트 때 | 대상 원문 없음(삭제 대상은 SHA-256만), 설정 값은 `AuditMasking`·`ConfigValueMasking` 뒤, 비밀값 없음 | 감사 로그와 같음 | 파티션 DROP(만료) |
| 로그 상관 MDC 키 `argos.trace_id`·`argos.tx_id`(앱 로그 이벤트, WO-18, 10 §6.9, 공개 계약) | 내부(식별자) | 수집 아님: 트랜잭션 안에서 만든 앱 로그 이벤트에 에이전트가 넣음(Logback·Log4j 1.2·reload4j, Log4j 2는 garbage-free 맵만, C-237 (1)) | 이벤트 자신의 MDC 사본에만, 앱 스레드 MDC 불변, 값은 hex 식별자만 | 앱 로그 보존 정책(앱 소관) | 앱 로그 정책 |
| user_id 출처 `capture.user-id.source=mdc:<key>`(WO-18, C-125 (3)·C-237 (4)) | 개인정보 가능 | 수집 안 함(설정한 경우만, 원격 설정 불가) | 트랜잭션의 로그 이벤트 MDC에서 첫 값을 읽기만 함, 기존 user_id 필드와 같은 `plain`·`hashed` 규칙(위 user_id 행), 없으면 기록 안 함 + `argos_agent_user_id_skipped_total{reason="mdc_absent"}` | xlog 30일(user_id와 같음) | 삭제 API(user_id 기준) |
| 배치 트랜잭션 kind `BATCH`와 서비스 이름(`BATCH <class>#<method>`·`BATCH <group>.<name>`(Quartz job key)·`BATCH <job>.<step>`(Spring Batch), custom `as-transaction`의 `BATCH <Class#method>`, WO-18, 10 §6.8) | 내부(앱 코드·잡 설정 이름) | 수집 | 프록시 접미 제거(`$$` 앞 절단, C-237 (7)), 서비스 사전 상한(C-120), BATCH 서비스는 Apdex 없음(D-20, C-237 (8)) | xlog 30일, 사전 90일 미참조 정리 | 사전 관리자 삭제·삭제 API(tx 범위) |
| 앱 패키지 추정 `instrumentation.app-packages`(자가 진단 `extras.app_packages`·`app_packages_source`, 유효 설정, WO-18, C-237 (6)) | 내부(앱 패키지 이름) | 수집(자가 진단·유효 설정, gRPC 전송만) | `Start-Class`·`Main-Class`·명령줄 주 클래스에서 상위 2단계 패키지만, JDK·에이전트·런처 패키지 제외 | 자가 진단 결과(30일)·인스턴스 보관 정책 | 자동 만료·인스턴스 삭제 |
| 백업 세트 PostgreSQL 덤프 `pg.dump`(`.age`·`.gpg`)(`argos-compose.sh backup`·`backup.sh`, `ARGOS_BACKUP_DIR`, WO-43, 17 §4.4·§10, ADR-0010 C-247) | 개인정보 가능 + 비밀값(암호문): `argos` 스키마 전체 사본(감사 로그의 IP·사용자 이름·열람 대상, 사용자 이름·비밀번호 해시, 사전의 SQL 정규화문·URL, 봉투 암호화된 비밀값(채널·서명 키·명령 결과·솔트), 토큰 해시·접두) | 운영자가 백업을 실행할 때(문서화한 호스트 cron)만 | 세트 디렉터리 0700·파일 0600(T-SEC-84a), 호스트에 age(우선)·GPG가 있고 수신자를 주면 암호화하고 평문 덤프를 남기지 않음(T-SEC-84c). 비밀값은 마스터 키 봉투 그대로라 마스터 키 없이는 복호화 불가, 마스터 키는 세트에 넣지 않음(별도 보관). 스크립트 출력·로그에 비밀값 없음(T-SEC-73) | 기본 7일(`--keep-days`), CH 증분 체인이 기대는 세트는 더 남아 최대 약 2주(C-247 (6)) | 보존 정리·운영자 삭제. 개인정보 삭제 작업은 백업 사본에 미치지 않음(보존 기간 뒤 사라짐, 백업에 개인정보가 있음은 `docs/ops/backup-restore.md`에 명시) |
| 백업 세트 `manifest.json`(WO-43, C-247 (1)) | 내부(운영 메타데이터, 개인정보 없음) | 백업마다 | 서버 이미지 이름·id·다이제스트·버전, Flyway 버전, 마스터 키 kid·이전 kid(키 아님), 암호화 도구와 `encryption_recipient`(age 공개 수신자 또는 GPG 키 id), 파일 SHA-256·크기, CH 백업 이름·체인. 0600. restore가 docker 호출 전에 kid를 비교 | 세트와 같음 | 세트와 같음 |
| ClickHouse 백업(`backup.sh --clickhouse`, `BACKUP DATABASE argos TO Disk('backups', …)`, 외부 마운트 `ARGOS_CH_BACKUP_DIR`, WO-43, 13 §10, C-247 (3)(4)) | 개인정보 가능: 수집 텔레메트리 전체 사본(xlog·profile_step·통계·메트릭, user_id·IP는 수집 때 적용한 모드 그대로) | 운영자가 `--clickhouse`를 줄 때만(선택, 증분) | CH 데이터와 같은 디스크면 거부(T-NFR-20c), 백업 디스크는 `backups.allowed_disk`로 한정, 디렉터리 권한은 운영자 마운트(문서화). 스크립트 암호화 대상 아님(운영자가 대상 저장소에서 암호화) | 세트 보존과 같음(증분 체인 보호) | 보존 정리·운영자 삭제. 개인정보 삭제 뮤테이션은 백업에 미치지 않음 |
| Compose 진단 묶음 `argos-diag-compose-*.tar.gz`(`argos-compose.sh diag`·`diag-bundle.sh`, WO-43, 17 §4.4) | 내부(운영 정보, DB 로그에 SQL·사용자 이름이 남을 수 있음) | 운영자가 명령을 실행할 때만 | 0600(T-SEC-84d). 서버 진단 번들(위 행, 마스킹) + compose 상태·이미지·compose 파일 이름·SHA-256, 비밀 키 값을 `****`로 바꾼 `.env`, ClickHouse·PostgreSQL 컨테이너 로그 마지막 1000줄(같은 마스킹), 디스크 사용량. `secrets/`·`tls/` 내용·`docker compose config`·서버 컨테이너 로그(설정 토큰)는 넣지 않음, 심은 비밀값 grep 0(T-SEC-06i) | 운영자가 지울 때까지 | 운영자 삭제 |
| Redis 외부 호출 step(`redis-lettuce`·`redis-jedis`, F-A16, ADR-0010 C-279 A (1)): HOST `redis://host:port`, detail = 명령 이름 | 내부(키를 켜면 개인정보 가능: 키에 사용자 id·이메일이 섞일 수 있음) | 수집. 키는 `redis.capture-key=true`(로컬 전용, 기본 false)일 때만 첫 키 이름, 값은 어떤 경우에도 수집 안 함 | 명령 이름은 안전 문자 32자, 키는 제어문자 `?`·128자 절단, 4KiB step detail 상한 | profile 7일, 외부 호출 통계는 통계와 같음 | 삭제 API(tx 범위), 사전 관리자 삭제 |
| Kafka 송신 step(`kafka`, C-279 A (2)): HOST `kafka://<첫 bootstrap host:port>`, detail = 토픽 이름(앱이 넣은 `traceparent`를 보존하면 덧붙임) | 내부(업무 정보, 개인정보 아님) | 수집 | 토픽 249자(Kafka 상한), 레코드 키·값·헤더 값은 읽지 않음(전파 헤더만 씀) | profile 7일, 외부 호출 통계는 통계와 같음 | 삭제 API(tx 범위) |
| 메시지 트랜잭션 서비스 이름 `kafka:<topic>`·`jms:<destination>`(`kind=MESSAGE`, C-279 A (3)) | 내부(업무 정보) | 수집(리스너 호출마다, 배치 리스너는 배치 하나) | 토픽 249자·목적지 200자, 메시지 본문·헤더 값·JMS 속성 값은 읽지 않음(`traceparent`·`tracestate`만 채택) | xlog 30일, 사전 90일 미참조 정리 | 삭제 API(tx 범위) |
| MongoDB 외부 호출 step(`mongodb`, F-A37, ADR-0010 C-281 (1)): HOST `mongodb://host:port`(명령이 간 서버, 서버 선택 실패는 첫 시드 또는 SRV 이름), detail = `<명령> <컬렉션>`(컬렉션 없는 명령은 이름만, 서버 선택 실패는 `(server selection)`) | 내부(스키마 정보, 개인정보 아님) | 수집 | 명령 이름 64자·컬렉션 255자, 제어 문자는 `?`. 명령 문서에서 명령 키(`getMore`는 `collection`)의 문자열 값만 읽고 필터·문서·값·업데이트·인증·사용자 관리 명령 본문은 읽지 않음(드라이버가 민감 명령은 빈 문서로 줌) | profile 7일, 외부 호출 통계는 통계와 같음 | 삭제 API(tx 범위) |
| RabbitMQ 송신 step(`rabbitmq`, C-281 (2)): HOST `amqp://host:port`(채널 연결의 브로커, 연결을 못 연 송신은 연결 팩토리의 호스트), detail = `<exchange>/<routing key>`(빈 exchange는 `(default)`, 앱이 넣은 `traceparent`를 보존하면 덧붙임) | 내부(업무 정보, 개인정보 아님) | 수집 | exchange·routing key 각 255자, 제어 문자는 `?`. 메시지 본문·헤더 값은 읽지 않음(전파 헤더만 씀) | profile 7일, 외부 호출 통계는 통계와 같음 | 삭제 API(tx 범위) |
| 메시지 트랜잭션 서비스 이름 `rabbitmq:<queue>`(`kind=MESSAGE`, Spring AMQP 리스너, C-281 (2)) | 내부(업무 정보) | 수집(리스너 호출마다, 배치 리스너는 배치 하나) | 큐 255자(소비한 큐, 없으면 `rabbitmq:unknown`), 메시지 본문·헤더 값은 읽지 않음(`traceparent`·`tracestate`만 채택) | xlog 30일, 사전 90일 미참조 정리 | 삭제 API(tx 범위) |
| gRPC 외부 호출 step(`grpc`, F-A37, ADR-0010 C-281 (3)): HOST `grpc://<authority>`(채널 또는 `CallOptions`의 authority, 포트 없으면 생략), detail = 전체 메서드 이름 `pkg.Service/Method`(앱이 넣은 `traceparent`를 보존하면 덧붙임, OK 외 상태 코드, 스트리밍은 `(sent n, received m)`) | 내부(서비스 정보, 개인정보 아님) | 수집 | 메서드 이름 512자, 메시지와 메타데이터 값은 읽지 않음(전파 메타데이터만 씀) | profile 7일, 외부 호출 통계는 통계와 같음 | 삭제 API(tx 범위) |
| gRPC 서버 트랜잭션(`grpc`, `kind=HTTP`, 메서드 `GRPC`, C-281 (3)): 경로·서비스 이름 `GRPC /pkg.Service/Method`, 상태(gRPC 코드의 HTTP 대응), 500 이상일 때만 에러 클래스 `grpc.<CODE>`·에러 메시지 = status description, 클라이언트 주소 | 내부(서비스 정보). 에러 메시지·주소는 HTTP 트랜잭션과 같은 분류(개인정보 가능) | 수집(호출마다, 제외 규칙 적용) | 메서드 이름 512자, 메시지 본문·메타데이터 값은 읽지 않음(`traceparent`·`tracestate`만 채택, `user-agent`는 제외 규칙 판정에만), 에러 메시지는 예외 메시지와 같은 마스킹·상한, 주소는 `capture.remote-ip` | xlog 30일, 사전 90일 미참조 정리 | 삭제 API(tx 범위) |
| Micrometer 시리즈 `app_*`와 그 라벨(앱 미터 이름·태그, `micrometer`, C-279 A (4)) | 내부(앱이 정한 이름·태그, 개인정보 가능 태그는 버림) | 수집(5초, `metrics.micrometer.enabled` 기본 켜짐) | 태그 키에 `user`·`email`·`session`·`token`·`password`·`secret`·`cookie`·`phone`이 들어가거나 단어 `ip`가 있으면 그 태그를 버림, 태그 값 64자 절단, `metrics.micrometer.max-series` 200(전체 500 안), 에이전트가 이미 재는 계열(`jvm.`·`process.`·`system.`·`tomcat.`·`hikaricp.`·`jdbc.`·`http.server.`·`disk.`, 클라이언트 `kafka.`·`spring.kafka.`·`lettuce.`·`spring.data.redis.`·`jedis.`·`rabbitmq.`·`mongodb.driver.`, `executor.`, `logback.`·`log4j2.`, C-279 (9)) 제외 | 메트릭과 같음(14일/90일/1년) | - |
| 애플리케이션 로그 줄(`logs.message`·`stack`·`exception_class`, ADR-0010 C-280): Logback·Log4j 2·Log4j 1.2/reload4j 이벤트의 포맷된 메시지와 예외 | 개인정보 가능(앱이 무엇을 로그에 쓰는지 모름) | **수집 안 함**(`logs.enabled: false`). 켜도 `logs.level` 기본 WARN(INFO까지, DEBUG·TRACE 불가) | 에이전트가 보내기 전 내장 규칙 마스킹(이메일·한국 휴대전화·주민등록번호·카드(Luhn)·Bearer·JWT·`argos_` 토큰·비밀 키 이름의 `key=value`·JSON 값 + `logs.mask-keys`, IPv4는 `capture.remote-ip`), 서버가 같은 규칙으로 다시 마스킹. 사용자 정규식 없음. 메시지 8 KiB, 스택 64프레임·원인 3개·16 KiB. 화면은 텍스트로만 렌더 | `argos.retention.logs` 7일(1~90) | 개인정보 삭제 API(user_id·IP 토큰이 든 줄과 그 트랜잭션의 줄), 보존 만료 |
| 표준 출력 줄(로거 `System.out`·`System.err`, C-280 (11)) | 개인정보 가능 | **수집 안 함**(`logs.capture-stdout: false`, `logs.enabled`와 별도). `System.out`은 INFO라 `logs.level: INFO`일 때만 | 로그 줄과 같은 마스킹·상한·속도 제한. 에이전트 기동 때의 원래 스트림만, 프레임워크 콘솔 어펜더 출력은 중복 수집 안 함 | 로그 줄과 같음 | 로그 줄과 같음 |
| 로그 줄의 로거·스레드 이름(`logs.logger`·`thread`, ClickHouse LowCardinality 사전) | 내부 | 로그 수집을 켤 때 | 로거 256 B·스레드 128 B 절단, `logs.exclude-loggers` 접두는 수집 안 함 | 로그 줄과 같음 | 로그 줄과 같음 |
| 로그 줄의 MDC 값(`logs.mdc`, C-280) | 개인정보 가능 | 수집 안 함(`logs.mdc-keys` 빈 목록, 원격 변경 기본 불허) | 허용 목록의 키만(≤ 16쌍), 값은 로그 마스킹 | 로그 줄과 같음 | 로그 줄과 같음 |
| GC 이벤트(`gc_events`: 시각·소요·수집기·`gc`/`gc_type`·pause·major·action·원인·힙 전후·힙 영역 상위 4개의 이름과 전후, ADR-0010 C-282 (1)) | 내부(JVM이 정한 상수, 앱 데이터 없음) | 수집(`metrics.gc-events.enabled: true`) | 문자열 64 B(원인 128 B) 절단, 인스턴스당 분당 120개 상한(나머지는 `argos_agent_gc_events_dropped_total`) | 원본 메트릭과 같음(`argos.retention.metric-raw`, 기본 14일) | 보존 만료, 비상 보존(메트릭 묶음) |
| JVM 비정상 종료 로그 본문(`crash_reports.body_enc`, hs_err의 허용 구획: 요약 머리·충돌 스레드와 네이티브·Java 프레임·VM Arguments와 java_command·힙 요약·시스템 요약, C-282 (2)) | 개인정보 가능(명령줄 인수·경로·호스트 이름·스레드 이름) | 수집(`diagnostics.crash-log.enabled: true`), 허용 구획만 | 레지스터·스택 상단·명령어·메모리 맵·환경 변수·동적 라이브러리·이벤트 로그·스레드 목록 구획은 보내지 않음(허용 목록 방식). 남는 줄은 에이전트가 SEC-20 환경 덤프 규칙(키 규칙·JWT·URL 자격 증명·`password=`·AWS 키·긴 base64/hex)으로 마스킹, 파일당 256 KiB. 서버는 gzip 후 봉투 암호화(16 §8.3, `SecretField.CRASH_REPORT`), 본문은 운영자 이상만 복호화해 보고 `SENSITIVE_VIEW` 감사 | 90일(수신 기준, 매일 정리) | 보존 만료, 앱·인스턴스 삭제 |
| JVM 비정상 종료 로그 메타(`crash_reports`의 파일 이름·크기·수정 시각·충돌 시각·pid·요약 첫 줄, 이벤트 `crash`의 detail) | 내부(요약 첫 줄은 에이전트가 마스킹한 오류 종류·신호·주소) | 본문과 같음 | 파일 이름만(디렉터리 없음), 요약 1 KiB | 본문과 같음(이벤트는 events 보존) | 본문과 같음 |
| 범용 메트릭 점(CH `metric_point`·`metric_point_1m/1h`: 엔터티 id·이름·시리즈 id·시각·값, V006, ADR-0011 C-290) | 내부(서버 내부 생산자의 수치) | 생산자가 쓸 때(통합 실행기 등, 에이전트 메트릭은 `metric` 그대로) | 값은 유한 수만, 시각 `now − 24h`~`now + 5분`, 카디널리티 상한(엔터티당 2,000·이름당 50,000·전체 200,000 활성 시리즈, 넘으면 버리고 센다) | 원본 메트릭과 같음(`argos.retention.metric` 14일, 1m 90일, 1h 365일) | 보존 만료, 비상 보존(메트릭 묶음) |
| 범용 메트릭 시리즈 사전(PG `metric_names`: 이름·종류·단위, `metric_series`: 시리즈 id·엔터티 id·엔터티 종류·이름·라벨·처음/마지막 시각, V029, ADR-0011 C-290) | 내부(라벨은 수집된 개체 이름: 논리 DB·테이블·대기 종류 등, 개인정보를 넣지 않는 것이 생산자 규칙) | 생산자가 새 시리즈를 쓸 때 | 라벨 키 `[a-z_][a-z0-9_]{0,31}`(예약 태그 키 금지), 값 1~256자·제어 문자 거부, 라벨 ≤ 16개. 화면·API는 텍스트로만(`x-argos-untrusted`, 16 §9). 조회는 엔터티를 볼 수 있을 때만(C-289) | 마지막 점 + 1h 롤업 보존(365일) + 1일 | 저장소 라이터의 일일 정리 |
| DB 모니터링 대상 설정(PG `integration_targets`: 업체·variant·이름·호스트·포트·Oracle 서비스·초기 DB·계정 이름·TLS 모드·드라이버 선택·AWS 리전·클러스터 식별자·클러스터/리더 엔드포인트·수집 항목·사용 여부·엔터티 id·정체성 키·마지막 서버 버전, V030, ADR-0011 C-295 (4)) | 운영 식별자 + 운영자 입력(계정 이름은 모니터링 전용 계정) | 관리자가 등록할 때 | 관리자만 조회·변경(SEC-100), 이름·호스트·계정은 `x-argos-untrusted`·평문 렌더, 감사 `INTEGRATION_TARGET_*`(비밀번호 제외) | 대상 삭제까지 | 관리자 삭제(행 DELETE) |
| DB 모니터링 계정 비밀번호(`integration_targets.password_enc`) | **비밀값** | 관리자가 입력할 때 | 쓰기 전용(API 응답은 `password_set`만), 마스터 키 봉투(`SecretField.INTEGRATION_PASSWORD`, AAD = 대상 id, `secrets rekey`·`verify` 대상), 로그·감사·오류 메시지·진단 번들에 평문 0(드라이버 메시지는 비밀번호를 지운 뒤 300자), 입력된 대상(업체·호스트·포트·서비스·계정·CA 번들, TLS 같거나 강함)에만 보냄 | 대상 삭제까지 | 대상 삭제와 함께 |
| DB 모니터링 CA 번들(`integration_targets.ca_bundle`, PEM 인증서만) | 공개(인증서) | 관리자가 올릴 때(검증하는 TLS에서만) | 인증서 블록만(개인 키 거부), ≤ 1 MiB·≤ 500개, 응답은 개수·SHA-256·가장 이른 만료·주체 3개만. 드라이버용 파일은 `argos.integrations.work-dir/trust`(0700·0600), 대상 삭제·교체 때 지움 | 대상 삭제까지 | 대상 삭제·번들 제거 |
| DB CloudWatch 수집 설정(PG `integration_cloudwatch`: 대상당 1행, 사용 여부·방식(`access_key`·`instance_role`)·IAM 액세스 키 id·역할 ARN·external id·RDS 인스턴스 식별자·간격·마지막 점 시각·만든/고친 사람, V042, `docs/21` §5.4) | 운영 식별자 + 운영자 입력(키 id·역할 ARN·계정 id는 AWS 식별자) | 관리자가 대상에 CloudWatch를 켤 때 | 관리자만 조회·변경(SEC-100 (7)), 응답·감사의 키 id는 끝 4자만, external id(AWS 기준 비밀 아님)는 관리자 응답에만 보이고 감사에는 `external_id_set`만, 역할 ARN·external id는 `x-argos-untrusted`, 감사 `INTEGRATION_TARGET_*` | 대상 삭제·CloudWatch 끄기까지 | 대상 삭제(CASCADE)·`remove` |
| AWS 비밀 액세스 키(`integration_cloudwatch.secret_enc`) | **비밀값** | 관리자가 입력할 때(`access_key` 방식) | 쓰기 전용(응답은 `secret_set`만), 마스터 키 봉투(`SecretField.INTEGRATION_AWS_SECRET`, AAD = 대상 id, `secrets rekey`·`verify` 대상), 로그·감사·오류·시험 결과·진단 번들에 0, 같은 키 id로만 서명(SigV4, 네트워크로 나가지 않음) | 대상 삭제·방식 변경·키 교체까지 | 대상 삭제·`instance_role`·`self_hosted`로 바꿀 때 |
| AWS/RDS 지표(범용 메트릭 `aws_rds_*`, DB 엔터티, 라벨 `db_entity`·이벤트 `category`) | 내부(운영 지표) | CloudWatch 수집 1분마다 | 범용 메트릭과 같음 | 범용 메트릭 보존 | 범용 메트릭 정리 |
| DB 연결 상태(실행기 메모리의 항목별 상태·이유 코드·드라이버가 돌려준 메시지, 메트릭 `argos_integration_status`) | 내부(DB 메시지에는 DB 계정 이름·호스트가 들어갈 수 있음) | 수집(대상마다 확인 주기) | 메시지는 비밀번호·`password=` 꼴을 지우고 한 줄 300자, 관리자 API에서만 보임(`/databases/{id}/monitoring`은 상태·이유 코드만) | 상태는 메모리(재기동 때 비움), 메트릭은 범용 메트릭 보존 | 대상 삭제 |
| DBM 쿼리 통계(CH `dbm_query_stat`·`_1m`·`_1h`: 엔터티·쿼리 서명·DB 이름·DB 사용자·창 증가분(호출·시간·행·오류·엔진 열 48종)·present 비트, `dbm_procedure_stat`: SQL Server 모듈 이름·종류·증가분, V007, ADR-0011 C-306) | 내부 + 운영 식별자(DB·DB 사용자·스키마·모듈 이름) | 통계 항목을 켠 대상의 폴링마다 | 창마다 서명 상위 200 + 기타 행(서명 0), 이름은 제어 문자 제거·256자 | 원본 15일, 1m 90일, 1h 400일(`retention.rollup-*`) | TTL, 대상 삭제 뒤 TTL로 소멸 |
| DBM 쿼리 텍스트(PG `dbm_query_text`: 엔터티·서명·마스킹 정규화 텍스트·잘림·첫 키워드·모듈·처음/마지막 시각, V032) | 내부(리터럴 마스킹된 SQL. 원문·바인드 값은 저장하지 않음) | 새 서명을 처음 볼 때 | 공유 정규화기로 리터럴 → `?`, 읽지 못하면 `<unparsed>`(원문 없음), 16,384자 절단·표시, 바인드 표기 통일(21 §2), `x-argos-untrusted` | 마지막 사용 + 90일(정리 잡 6시간마다) | 정리 잡, 대상 삭제 뒤 90일 |
| DBM 활성 세션 샘플(CH `dbm_activity`: 스냅숏 표시 행·세션 id·DB·DB 사용자·프로그램 이름·클라이언트 주소·상태·대기 묶음·대기 이벤트·서명·경과 시간·차단자 목록·차단 수, V007) | 운영 식별자(DB 사용자·프로그램·클라이언트 주소·세션 id. 클라이언트 주소는 개인정보 가능) | 활성 세션 항목을 켠 대상의 스냅숏마다 | 클라이언트 주소는 앱 IP 수집 모드(기본 masked: IPv4 마지막 옥텟·IPv6 하위 80비트 0, 포트 제거, off면 저장 안 함), 쿼리 텍스트는 서명만(텍스트는 `dbm_query_text`), 스냅숏 ≤ 1,000세션, 화면은 텍스트로만(`title` 금지) | 15일 | TTL |
| DBM 실행 계획(CH `dbm_plan`: 마스킹 문서·형식·엔진 계획 해시·비용·행 추정, `dbm_plan_sample`: 관측 시각·비용, V007) | 내부(리터럴 마스킹된 계획) | `wantsPlan`이 허락한 쿼리(쿼리당 시간 60, 계획당 샘플 시간 15) | PG `Filter`·`Index Cond`, MySQL `attached_condition`, Oracle 조건절, SQL Server `ParameterCompiledValue` 등 리터럴 → `?`, 읽지 못한 문서는 버림, 512 KiB 상한 | 30일 | TTL |
| DBM 데드락(CH `dbm_deadlock`: id·시각·희생 세션·참여자별 세션·DB·사용자·프로그램·대기 자원·잠금 모드·문장 서명, 마스킹 보고서, V007) | 운영 식별자 + 내부(마스킹 SQL) | SQL Server 데드락 항목 | 보고서 XML은 문장 리터럴 마스킹(엔티티 확장 없음), 64 KiB 절단, id 중복 제거 | 30일 | TTL |
| DBM 서버 설정(PG `dbm_settings`: 이름·값·단위·기본값·출처·재시작 대기·값 변경 시각, `dbm_settings_history`: 이전·새 값·시각, V032) | 운영 설정(이름이 비밀을 뜻하는 설정은 값 `****`) | 설정 항목 스냅숏마다 | 비밀 이름(password·secret·token·passphrase·`*_key` 등)은 값을 저장하지 않음, 값 4,096자 | 현재 값은 대상이 있는 동안, 이력 400일 | 정리 잡, 대상 삭제 |
| DBM 인덱스(PG `dbm_indexes`: DB·스키마·테이블·인덱스 이름·열·유일·기본 키·스캔 수·크기, V032. Oracle 스캔 수는 12.2+ 인덱스 사용 추적 `DBA_INDEX_USAGE`의 누적 횟수, 근거가 모자라면 null, C-323) | 운영 식별자(스키마 이름) | 인덱스 항목 스냅숏마다 | 식 열은 리터럴 마스킹, 열 ≤ 64·512자 | 마지막 스냅숏만 | 다음 스냅숏이 교체 |
| DBM 누락 인덱스 제안(PG `dbm_missing_indexes`: DB·스키마·테이블·등호·부등호·포함 열 이름·탐색·스캔 수·평균 비용·예상 영향, V033) | 운영 식별자(스키마·테이블·열 이름) | 인덱스 항목 스냅숏마다(SQL Server 최적화기 `sys.dm_db_missing_index_*`) | 이름만(식·리터럴 없음), 제어 문자 제거·256자, 열 ≤ 64, 엔터티당 200개 | 마지막 스냅숏만 | 다음 스냅숏이 교체 |
| DBM APM 연결(PG `dbm_apm_links`: 앱·에이전트 SQL 사전 id·DB 엔터티·쿼리 서명·마지막 확인, V032) | 내부 | 5분마다 연결 잡(앱의 서비스가 그 DB를 USES할 때만) | 텍스트 없음(id만) | 7일 미확인 시 정리 | 정리 잡 |
| DBM 이벤트(PG `dbm_events`: 엔터티·클러스터 엔터티·시각·종류(`role_change`·`plan_cost_change`·`aws_event`)·이전/새 역할·쿼리 서명·새/이전 계획 서명·비용·이전 비용·비율·DB 이름, V041, ADR-0011 C-323. V042: RDS 이벤트의 분류 `aws_category`(32자)·메시지 `aws_message`(512자)·원천 `aws_source`, `docs/21` §5.4) | 내부 + 운영 식별자(DB 이름) + 외부 텍스트(RDS 이벤트 메시지: AWS가 쓴 문장, 인스턴스·스냅숏 이름이 들어갈 수 있음) | 역할이 바뀔 때(메트릭 항목의 `db_role`), 쿼리의 새 계획이 가장 싼 계획의 2배 이상일 때, CloudWatch 수집이 RDS 이벤트를 읽을 때 | 역할·계획 이벤트는 텍스트 없음(서명·역할 이름·비용만), DB 이름은 제어 문자 제거·256자. RDS 이벤트 메시지는 제어 문자 제거·512자, `x-argos-untrusted`·텍스트로만 렌더 | 90일 | 정리 잡(6시간마다, 배치 삭제) |
| DBM 복제 역할(PG `dbm_roles`: 엔터티·역할(primary·replica·writer·reader·mixed)·바뀐 시각·마지막 확인, V041, C-323)과 엔터티 태그 `db_role` | 내부 | 메트릭 항목 실행마다(PG 쓰기는 바뀔 때·시작 뒤 첫 확인·1시간마다) | 고정 역할 이름 5종만 | 마지막 확인 + 90일 | 정리 잡 |
| DBM 계획 비용 기준선(PG `dbm_plan_baselines`: 엔터티·쿼리 서명·가장 싼 계획 서명과 비용·아는 계획 서명 ≤ 32, V041, C-323) | 내부 | 계획 샘플마다(쓰기는 바뀔 때·하루 1회) | 서명·비용만 | 마지막 확인 + 30일 | 정리 잡 |
| DBM 권장 사항 저장(PG `dbm_recommendations`: 엔터티·종류·대상 키(식별 문자열의 SHA-256 앞 32자리 16진, 원문은 저장 안 함)·심각도·DB·스키마·테이블·인덱스 이름·쿼리 서명·근거(`detail` JSON)·처음/마지막 발견·해소 시각, `dbm_recommendation_runs`: 엔터티별 마지막 평가 시각, V043, ADR-0011 C-326, `docs/26` §2.6) | 운영 식별자(DB·스키마·테이블·인덱스 이름) + 내부(서명·수치) | 권장 사항 감시 5분마다(같은 항목은 마지막 발견만 갱신, 사라지면 해소 시각) | SQL 문장·세션 텍스트는 저장하지 않음(쿼리는 서명만, 화면은 문장 통계에서 다시 읽음), 이름은 제어 문자 제거·256자, `detail`은 4 KiB 넘으면 숫자·불리언·256자 이하 문자열만 남기고 `truncated`, 진단 번들은 종류·심각도·상태별 건수만 | 열린 항목은 다시 해당하지 않을 때까지(90일 동안 평가되지 않은 DB의 열린 항목은 삭제), 해소된 항목 90일 | 야간 정리 잡(`argos.ops.dbm-recommendation-cleanup.cron`, 기본 04:20, 5,000행 배치) |
| DBM 테이블 통계(PG `dbm_table_stats`: DB·스키마·테이블 이름·살아 있는 행·순차 스캔 수·순차 읽은 행·인덱스 스캔 수·크기, V041, C-323) | 운영 식별자(스키마·테이블 이름) | 인덱스 항목 스냅숏마다(PostgreSQL `pg_stat_user_tables`, 크기 순 5,000개) | 이름만, 제어 문자 제거·256자, 엔터티당 20,000행 | 마지막 스냅숏만 | 다음 스냅숏이 교체 |
| DBM 알림 지표(범용 메트릭 `db_role_changes{db_entity,role}`·`db_plan_cost_change_ratio{query_signature,database,db_entity}`·`db_recommendations{kind,severity,db_entity}`·`db_recommendations_new{kind,db_entity}`, SQL Server `sqlserver_ao_ag_sync_health{ag}`·`sqlserver_ao_is_primary_replica{ag,replica}`·`sqlserver_database_sync_with_backup{db}`·`sqlserver_failed_auto_param_attempts`, C-323) | 내부 + 운영 식별자(DB·AG·복제본 이름) | 메트릭 항목·계획 샘플·권장 사항 모니터(5분)마다 | 라벨은 서명(부호 없는 10진)·고정 이름·엔터티 id, 이름은 256자 | 메트릭 보존 | TTL |
| DBM 파생 메트릭(`db_active_sessions{wait_group}`·`db_blocked_sessions`·`db_blocking_duration_max_seconds`·`db_longest_query_seconds`·`db_idle_in_transaction_max_seconds`·`db_plan_cost_regressions`, 범용 메트릭) | 내부(수치) | 활성 세션 스냅숏·계획 비용 변화 때 | - | 범용 메트릭과 같음 | TTL |
| PostgreSQL DBM 엔진 메트릭과 항목 사실(ADR-0011 C-306: `postgresql_*` 범용 메트릭(라벨: DB 이름 `database`·스키마 `schema`·테이블 `table`·잠금 모드 `lock_mode`·`granted`·대기 서버 `application_name`·복제 슬롯 `slot_name`·`slot_type`·Aurora 인스턴스 `server_id`), 공통 `db_connections_used`·`db_connections_max`·`db_connection_usage`·`db_deadlocks`·`db_replication_lag_seconds`, 항목 결과 사실: 행·텍스트 수(읽음·연기·늦음·잘림)·숨은 행·숨은 세션 수, 확장 버전·`pg_stat_statements.max`, 세션·차단 수·시계 차, 계획 후보·거부 이유 코드·EXPLAIN 오류 SQLSTATE, 실패한 메트릭 묶음, Aurora 역할 `db_role`) | 내부(수치·개체 이름) | 수집(10초~1시간, 항목 주기) | 라벨 값은 범용 메트릭 상한, 사실 ≤ 16개·256자(오류는 SQLSTATE·이유 코드만, 서버 메시지 없음). 문장 텍스트(쿼리·세션·계획 대상)의 `PASSWORD '<리터럴>'`·연결 문자열 `password=` 값은 수집기가 먼저 `****`로 바꾸고 나머지 리터럴은 코어 마스킹. 이름이 비밀인 설정과 conninfo(`primary_conninfo` 등)의 `password=` 값은 가린다 | 범용 메트릭과 같음(사실은 실행기 메모리의 마지막 결과) | TTL(사실은 대상 삭제·재기동 때) |
| SQL Server·Oracle DBM 엔진 메트릭과 항목 사실(ADR-0011 C-306: `sqlserver_*`·`oracle_*` 범용 메트릭(라벨: DB·파일 종류·대기 묶음·대기 클래스·가용성 그룹·복제본·테이블스페이스 이름), 항목 결과 사실: SQL Server 누락 인덱스 제안 상위 8개(테이블·같음/부등 비교/포함 열·탐색 수·개선 추정)·데드락 원천, Oracle 필요 이상 역할·권한 이름, 복제 역할 `db_role`(4종, C-323), Oracle 인덱스 사용 추적 상태 `index_usage`·`index_usage_collection`·`index_usage_rows`(C-323)) | 내부(수치·개체 이름) | 수집(15초~1시간, 항목 주기) | 라벨 값은 범용 메트릭 상한, 사실 ≤ 16개·256자. 문장 텍스트(쿼리·세션·계획·데드락 입력 버퍼)의 비밀번호 리터럴은 수집기가 먼저 `****`로 바꾼다(SQL Server `PASSWORD`·`OLD_PASSWORD`·`SECRET = '...'`, Oracle `IDENTIFIED BY ...`·`REPLACE ...`), 나머지 리터럴은 코어 마스킹 | 범용 메트릭과 같음(사실은 실행기 메모리의 마지막 결과) | TTL(사실은 대상 삭제·재기동 때) |
| MySQL DBM 엔진 메트릭과 항목 사실(ADR-0011 C-306: `mysql_*` 범용 메트릭(라벨: 명령 종류 `command`·InnoDB 행 작업 `operation`·복제 채널 이름 `channel`), 공통 `db_connections_used`·`db_connections_max`·`db_connection_usage`·`db_deadlocks`·`db_replication_lag_seconds`, 항목 결과 사실: 행·텍스트 수·조회 창·텍스트 원천, 세션·차단 수, 계획 후보·거부·EXPLAIN 오류 코드, 실패한 메트릭 묶음, 설정 수·값 숨김 수·재시작 대기 수, 인덱스 수) | 내부(수치·채널 이름) | 수집(10초~1시간, 항목 주기) | 라벨 값은 범용 메트릭 상한, 사실 ≤ 16개·256자(오류는 코드만, 서버 메시지 없음). 문장 텍스트(쿼리 샘플·digest·세션·계획 대상)의 비밀번호 리터럴은 수집기가 먼저 `'****'`로 바꾼다(`IDENTIFIED BY`·`PASSWORD()`·`SET PASSWORD`·`MASTER_PASSWORD`·`SOURCE_PASSWORD`·`PASSWORD =`), 나머지 리터럴은 코어 마스킹. `init_connect`·`init_file`·`init_replica`·비밀 같은 이름의 설정은 값 없이 넘긴다. 5.6·5.7 데드락 수를 위해 읽는 `SHOW ENGINE INNODB STATUS`는 최근 데드락 시각 줄만 대상 상태(메모리)에 두고 나머지(트랜잭션 문장)는 바로 버린다 | 범용 메트릭과 같음(사실은 실행기 메모리의 마지막 결과) | TTL(사실은 대상 삭제·재기동 때) |
| SNMP 자격 증명 비밀값(PG `ndm_credentials.community_enc`·`auth_key_enc`·`priv_key_enc`, V034, ADR-0011 C-307 초안, `docs/24` 3.3) | **비밀값** | 관리자가 입력할 때 | 쓰기 전용(응답은 `set: true`만), 마스터 키 봉투(`SecretField` 용도 `NDM_COMMUNITY`·`NDM_AUTH_KEY`·`NDM_PRIV_KEY`, `secrets rekey`·`verify` 대상), 로그·감사·오류 본문·진단 번들에 평문 0, `scope_cidrs` 밖 주소로 보내지 않음(SEC-120) | 삭제할 때까지 | 관리자 삭제(장비가 쓰는 중이면 409) |
| SNMP 자격 증명 메타(`ndm_credentials`: 이름·버전·용도(poll·trap)·v3 사용자 이름·인증/암호 프로토콜·컨텍스트·`scope_cidrs`·우선순위, V034) | 운영 식별자(v3 사용자 이름은 장비 계정 이름) | 관리자가 입력할 때 | 관리자만 조회·변경, 범위를 넓히면 비밀값 재입력 | 삭제할 때까지 | 관리자 삭제 |
| 네트워크 장비 등록 정보(`ndm_devices`: namespace·IP 주소·포트·표시 이름·자격 증명 참조·프로필 고정·주기·출처·발견 범위·핑 방식과 TCP 포트·인터페이스 규칙·운영자 태그, V034. 팀 배정은 기존 `team_entities`(장비 엔터티), ADR-0011 C-307 결정) | 운영 식별자(인프라 주소) | 관리자 등록·CSV·발견 때 | 루프백·링크 로컬·멀티캐스트·브로드캐스트 주소 거부(SEC-122) | 장비 삭제까지(발견 장비는 무응답 7일 비활성, 90일 삭제, 고정 제외) | 관리자 삭제 → 엔터티 보관 규칙 |
| 장비 식별 정보(sysName·sysDescr·sysObjectID·벤더·모델·OS 버전·일련번호·엔진 ID·engineBoots, `ndm_devices`) | 내부(장비가 보낸 문자열, untrusted) | 수집(인벤토리 1시간) | 텍스트로만 렌더(`x-argos-untrusted`), 정규식 입력 ≤ 1 KiB | 장비 삭제까지 | 장비 삭제 |
| 장비 담당자 `sysContact` | **개인정보 가능**(담당자 이름·전화·이메일) | **수집 안 함**(기본 `off`) | `off`·`masked`(Masker)·`plain`, `off`로 바꾸면 다음 인벤토리 수집에서 저장값 삭제(SEC-124) | 장비 삭제까지 | 모드 `off`·장비 삭제 |
| 장비 위치 `sysLocation` | 개인정보 가능(사람 이름·주소) | 수집 | 기본 `masked`(Masker), `plain`·`off` 선택 | 장비 삭제까지 | 모드 `off`·장비 삭제 |
| 인터페이스 별칭 `ifAlias`, LLDP·CDP 원격 포트 설명(`ndm_interfaces.if_alias`, `ndm_neighbors.remote_port_desc`, V035) | 개인정보 가능(고객명·회선 번호·사람 이름) | 수집 | 기본 `masked`, `plain` 선택. 텍스트로만 렌더 | 장비 삭제까지(이웃은 마지막 확인 30일) | 장비 삭제 |
| 인터페이스·하드웨어·이웃 인벤토리(`ndm_interfaces`: ifIndex·ifName·ifDescr·ifType·MAC·속도·상태·`ever_up`·중요 표시, `ndm_hardware`: entPhysical 이름·모델·일련번호·펌웨어, `ndm_neighbors`: 원격 chassis id·sysName·포트 id·관리 주소, V035) | 내부(장비·포트 식별자) | 수집(인벤토리 1시간, 이웃 15분) | 장비당 하드웨어 ≤ 2,000행, 감시 인터페이스 ≤ 1,024 | 장비 삭제까지 | 장비 삭제 |
| 장비·인터페이스 메트릭(`snmp_*`, CH `metric_point`, 엔터티 `network_device`·`network_interface`) | 내부(수치, 라벨은 부품·피어·방향 이름) | 수집(15~300초) | 범용 메트릭 상한(엔터티당·이름당·전체) | 범용 메트릭 보존(14일·90일·365일) | 엔터티 삭제 규칙 |
| SNMP 트랩(CH `ndm_trap`, V009: 행 id(UUIDv7)·수신 시각·장비 엔터티·namespace·UDP 출발지 IP·버전·자격 증명 id·트랩 OID·정의 이름·MIB·심각도·v1 enterprise·generic·specific·agent-addr·v3 엔진 ID·매칭 방법·플래그·반복 수·sysUpTime·varbind OID·이름·형식·값(평행 배열 4개), ADR-0011 C-307) | **개인정보 가능**(varbind에 사용자 이름·IP·자유 문자열) | 트랩 수신을 켰을 때만(기본 꺼짐), 인증된 송신자만 | varbind 값 기본 `masked`(Masker, `ndm.privacy`의 `trap_varbinds`, `off` 불가), 정의의 `sensitive` 항목은 `****`, 값 ≤ 1 KiB·합계 ≤ 16 KiB·varbind ≤ 128, 텍스트로만 렌더(`x-argos-untrusted`), 미매칭 트랩은 관리자만, 비밀값(커뮤니티·v3 키)은 저장·로그 0(SEC-120·123·124) | 30일(7~90일 설정, `MODIFY TTL`) | TTL, 비상 보존(1군). 개인정보 삭제 API의 IP 삭제를 이 테이블까지 넓히는 것은 후속(docs/24 18장 AS-7, NDM-TRAP 미구현) |
| 네트워크 상태 이벤트(CH `ndm_event` V010: 시각·장비 엔터티·인터페이스 엔터티(0 = 장비)·종류(장비 다운·회복·SNMP 무응답·재부팅·인터페이스 상태·속도 변경·프로필 변경·인벤토리 변경·엔진 ID 변경·발견·사라짐)·이전·이후 상태·상세. 서버 자체 기록기(WAL 없음, 큐 50,000·가득 차면 드롭 계수), 서버 메모리에도 장비당 최근 500·전체 200,000 보관) | 내부 | 상태가 바뀔 때 | 상세 ≤ 1 KiB, 수집 문자열 없음(상태 이름·짧은 영어 설명만) | 90일(고정) | TTL, 장비 삭제 때 메모리만 비움 |
| 발견 대역·실행·결과(`ndm_discovery_ranges`(CIDR·제외·pps·UDP 포트·주기·자격 증명 순서)·`runs`·`results`, V036) | 운영 식별자 | 관리자 설정·실행 때 | IPv4 접두 ≥ /20·전체 ≤ 65,536 주소·공인 대역은 명시 플래그, 변경·실행 감사(SEC-122) | 결과 90일, 대역은 삭제까지 | 관리자 삭제·TTL |
| 트랩 덮어쓰기·장비 의존 관계(`ndm_trap_overrides` V037: 숫자 OID·심각도·무시·변경자·시각, ≤ 2,000행, `ndm_dependencies` V035)와 Argos SNMP 엔진 ID(`settings` `ndm.engine_id`)·트랩 수신 설정(`settings` `ndm.trap`: 켜기·보존 일수) | 내부 | 관리자 설정 때(엔진 ID는 설치 때 생성) | 엔진 ID는 비밀 아님(트랩 송신 장비 설정에 쓰임), 덮어쓰기·설정 변경은 감사 `NDM_TRAP_SETTINGS_CHANGED` | 삭제까지 | 관리자 삭제 |
| JDBC 자원 문제(JENNIFER P0, C-310): `xlog.jdbc_issues`(비트), `profile_step` type `JDBC_ISSUE`(종류·개수·보유 시간·sql_id·풀·DB 대상·획득 스택 FRAME id), 메트릭 `jdbc_resource_issues_total{kind,pool}`·`jdbc_connections_held_long{pool}`, 에이전트 이벤트 `JDBC_LEAK_SUSPECTED`(풀 이름·초·수) | 내부(수치·코드 위치·풀 이름) | 수집(`jdbc.leak.enabled` 기본 on, 획득 스택은 `on-leak` 기본) | 바인드·원문 SQL 없음, step `detail` 비움(SEC-128) | xlog·profile_step·metric 보존 규칙 그대로 | TTL |
| 액티브 스냅샷 세부(C-319): 단계 경과·DB 대상·HOST·읽은 행 수·SQL 수, `step_detail`(HTTP "METHOD /path", SQL 바인드) | 내부. 바인드는 **개인정보 가능** | 경과·대상·행 수는 수집. 바인드는 `capture.sql-parameters` ≠ masked이고 단계 경과 ≥ 1초일 때만 | 경로는 xlog `url_path`와 같은 마스킹·쿼리 없음, 바인드는 모드 적용 뒤 값 ≤ 16개·512B. 서버는 WS·목록에서 바인드를 빼고 단건 REST만(`full`은 `pii.view` + 감사) | 저장 안 함(메모리 최신 스냅샷만) | - |
| 부분 프로파일 명령 결과(`ACTIVE_PROFILE`, C-319) | 트랜잭션 상세와 같음(바인드는 개인정보 가능) | 운영자 요청 때 | 봉투 암호화(`command_results.body_enc`), 바인드 `pii.view` 규칙 | 30일(`argos.retention.command-results`) | 기존 명령 결과 정리 |
| heartbeat 생존 증거(C-320): `gc_pause_max_ms`·`gc_pause_total_ms`·`heap_after_gc_permille`·`stall_max_ms`, `instances.status_cause`, 상태 이벤트 detail `cause`·`recovered_after_ms`·`confirmed_cause` | 내부(JVM 통계) | 수집(항상) | - | heartbeat 값은 메모리(10분 창), 상태·이벤트는 기존 보존 | 인스턴스 삭제 |
| 새 채널 설정(C-315~C-318): Teams URL·Telegram 봇 토큰·SNMP v2c 커뮤니티·v3 암호·본문 템플릿 웹훅 URL과 '비밀' 헤더 값(★), Telegram chat id·SNMP 호스트·사용자 이름·base OID·본문 템플릿·비밀 아닌 헤더 | ★ **비밀**, 그 밖 운영 설정 | 관리자 입력 | ★는 `notification_channels.config_enc` 봉투 암호화·마스킹 반환(SEC-125), 로그·전송 기록 금지. 본문 템플릿·비밀 아닌 헤더는 평문(운영자가 비밀을 넣지 않도록 화면 안내) | 채널 삭제까지 | 관리자 삭제 |
| SNMP 엔진 부트 횟수(`settings` `snmp.engine_boots`, C-317) | 내부 | 서버 기동 때 | 비밀 아님 | 영구 | - |
| 사용자 알림 소리·데스크톱 알림 설정(`user_preferences.prefs`, C-313) | 내부(사용자 선호) | 사용자 입력 | 알려진 키만, ≤ 4KiB, 비밀 없음 | 사용자 삭제까지 | 사용자 삭제 시 함께 |
| 네트워크 장비 목록의 저장한 보기(`user_preferences.prefs`의 `network_device_views`, C-327) | 내부(사용자 선호) | 사용자 입력(보기 이름·목록 질의 문자열) | ≤ 10개, 이름 1~40자(제어 문자 없음)·질의 ≤ 300자, 같은 4KiB 안, 화면은 텍스트로만 표시 | 사용자 삭제까지 | 사용자 삭제 시 함께 |
| 저장된 토폴로지 지도(`topology_maps` V040: 이름·설명·범위(팀·namespace·장비 종류·태그·장비 엔터티 id·미등록 이웃·의존 관계·사용률 임계값 JSON)·배치 모드·노드 좌표 JSON·버전·작성자·변경자·시각, ADR-0011 C-322, `docs/25` 2.4) | 내부(운영자 입력 문자열, 개인정보 아님) | 운영자 저장 때 | 이름 ≤ 64·설명 ≤ 256자, 제어 문자 거부, `x-argos-untrusted`로 텍스트 렌더, 볼 수 없는 장비 id는 응답에서 빼고 개수만(SEC-131·132), 쓰기 감사 `TOPOLOGY_MAP_CHANGED` | 삭제까지(≤ 100개) | 운영자 삭제 |
| 전산실 배치(`facility_sites`·`facility_rooms`·`facility_racks`·`facility_structures`·`facility_rack_items` V040: 이름·설명·메모·격자 크기·좌표·방향·U 높이·번호 방향·구조물 종류·라벨, 항목의 U 위치·면·종류·엔터티 id·삭제된 엔터티 id·라벨·메모, 버전·변경자·시각, ADR-0011 C-322, `docs/25` 3장) | 내부(운영자 입력 문자열, 개인정보 아님. 메모에 사람 이름을 적지 않도록 화면 안내) | 운영자 입력·CSV 가져오기 때 | 이름·라벨 ≤ 32~64자, 메모 ≤ 256자, 제어 문자 거부, `x-argos-untrusted`로 텍스트 렌더, 볼 수 없는 엔터티의 항목은 `hidden` 블록(라벨·메모 없음, SEC-132), 엔터티가 지워지면 항목은 남고 `deleted`(마지막 이름은 라벨로), 쓰기 감사 `FACILITY_CHANGED`·`FACILITY_IMPORTED` | 삭제까지(사이트 ≤ 50·전산실 ≤ 200·랙 ≤ 2,000·항목 ≤ 20,000) | 운영자 삭제(사이트 삭제는 아래 전부 함께) |
| 수동 토폴로지 링크(`topology_manual_links` V044: 두 장비 UUID·인터페이스 기준 키와 이름 사본·설명·버전·작성자·변경자·시각, ADR-0011 C-327, `docs/26` 3.3) | 내부(운영자 입력 문자열, 개인정보 아님) | 운영자 저장 때 | 설명 ≤ 128자, 제어 문자 거부, `x-argos-untrusted`로 텍스트 렌더, 한쪽 끝이 볼 수 없는 장비면 응답에서 빼고 개수만(SEC-135·136), 쓰기 감사 `TOPOLOGY_MAP_CHANGED`(대상 `manual_link`) | 삭제까지(≤ 5,000) | 운영자 삭제, 장비 삭제 때 함께 |
| 토폴로지 지도 주석(`topology_maps.annotations` V044 JSON: 영역 상자 이름·색·좌표, 글 상자 글·좌표, 하위 지도 노드의 대상 지도 id, 사용률 라벨 표시, ADR-0011 C-327) | 내부(운영자 입력 문자열, 개인정보 아님) | 지도 저장 때 | 종류마다 ≤ 50, 이름 ≤ 64·글 ≤ 256자, 저장 ≤ 64 KiB, 제어 문자 거부(글은 줄바꿈·탭 허용), `x-argos-untrusted`로 텍스트 렌더 | 지도 삭제까지 | 지도 삭제 |
| 호스트 에이전트 지표(`host_*`·`nginx_*` 시리즈, ADR-0011 C-336, `docs/27` 2.2·3.3): 호스트 이름(`host.name` 정규화 = host 엔터티), 라벨 값 파일시스템 마운트 경로·장치 이름·종류, 디스크 장치 이름, 네트워크 인터페이스 이름, 감시 프로세스 이름(운영자가 준 이름), nginx 상태 페이지 `host:port`, 리소스 태그 os(배포판 이름·버전, C-341 (5))·cloud_region·availability_zone·instance_type·aws_instance_id(별칭이 다른 엔터티 것이면 대신 ec2_instance_id, C-339 (2))와 별칭 `ec2:<host.id>`(비어 있을 때만) | 내부(인프라 이름, 업무 이름일 수 있음, 마스킹 안 함) | 호스트 에이전트를 설치한 호스트만(15초) | 프로세스 명령줄·인자·소유자·pid·실행 경로는 수집기 설정에서 끄고 서버 변환에서도 버림(SEC-143), 감시 목록 밖 프로세스 이름은 저장 안 함(개수 합계만), nginx는 루프백 상태 페이지만(접근·오류 로그는 아래 호스트 로그 행, C-340), 시리즈 상한 엔터티당 2,000·호스트당 `host_`·`nginx_` 500·호스트 에이전트 전체 몫 = 메트릭 저장 상한의 절반, 라벨 값 128자, 한 보고의 파일시스템·디스크·인터페이스 각 64(C-339 (3)) | 메트릭과 같음 | 호스트 퇴역(`PUT /admin/host-agents/{id}` retired) 뒤 메트릭 보존 만료, 엔터티 관리 삭제 |
| 호스트 로그 줄(CH `logs`, V011 `entity_id`·`source`·`file`·`attributes`, ADR-0011 C-340, `docs/27` 3.3.10): `--log` 파일의 줄(메시지·여러 줄 스택·예외 클래스), nginx 접근·오류 줄(다시 쓴 메시지), 저널 `MESSAGE`, 원천 이름(`source`, 운영자가 준 이름 또는 `file`·`nginx`·`nginx_error`·`journald`), 파일 경로(255자), 호스트 엔터티 | 개인정보 가능(앱·시스템이 무엇을 로그에 쓰는지 모름) | **수집 안 함**(설치 옵션 `--log`·`--nginx-access-log`·`--nginx-error-log`·`--journald`를 준 호스트만, 설치 뒤 새 줄만) | 서버가 C-280 규칙으로 마스킹(비밀 키 값·Bearer·`argos_` 토큰·이메일·한국 휴대전화·주민등록번호·카드·JWT, IPv4는 서버 기본 IP 모드), 메시지 8 KiB·스택 16 KiB, 수집기 항목 64 KiB(nginx 16 KiB). 수집기는 에이전트 토큰·상태 디렉터리·`/etc/shadow*`·압축 파일을 읽지 않음. 저널은 네 필드만(명령줄·실행 경로·pid·uid는 호스트에서 버림, SEC-143). 화면·API는 텍스트로만, 호스트 엔터티 가시성(팀) | Java 로그 줄과 같음(`argos.retention.logs`) | 개인정보 삭제 API(메시지·속성 값의 user_id·주소, 원문·마스킹 형태), 보존 만료 |
| 호스트 로그 속성(`logs.attributes`, C-340): nginx 접근 줄의 `http.method`·`http.path`(질의 없음)·`http.status`·`http.status_class`·`http.bytes_sent`·`http.referer`(질의 없음)·`http.user_agent`·`http.request_length`·`nginx.request_time`·`nginx.upstream_*`(주소·상태·시간)·`network.client.ip`·`http.x_forwarded_for`, 오류 줄의 `log.severity`·`nginx.upstream_failure`·`nginx.upstream`·`nginx.server`·`http.host`, 저널의 `journald.unit`·`syslog.identifier`·`syslog.priority` | 개인정보 가능(클라이언트 주소·User-Agent·요청 경로) | 호스트 로그 줄과 같음 | nginx remote user·질의 값·리퍼러 질의·URL 사용자 정보는 저장 안 함(remote user는 메시지에서 `****`), 클라이언트·XFF·업스트림 주소는 서버 기본 IP 모드(masked: IPv4 마지막 옥텟 0·IPv6 앞 48비트, off: `<ip>`), 값 1,024자·제어 문자 치환·32개, 값도 C-280 마스킹 | 호스트 로그 줄과 같음 | 호스트 로그 줄과 같음 |
| 호스트 로그 기반 nginx 지표(`nginx_http_requests{status_class}`·`nginx_request_time{stat}`·`nginx_http_5xx_percent`, C-340) | 내부(집계 수치) | 호스트 로그의 nginx 접근 줄이 있을 때 | 라벨은 `status_class`(1xx~5xx)·`stat`(avg·p95·max)만, 경로·주소·UA 라벨 없음 | 범용 메트릭 보존 | 범용 메트릭 정리 |
| 호스트 에이전트 등록(PG `host_agents` V049: 엔터티 id·호스트 이름·묶인 토큰 id(V050부터 "마지막 토큰"이 아니라 묶인 토큰, NULL = 묶음 풀림)·묶은 시각 `bound_at`(V050)·처음·마지막 보고·수집기 버전·os(배포판 이름·버전)·상태 active/retired·퇴역 시각·nginx 끝점 라벨과 마지막 점 시각)과 호스트 토큰(`host_tokens` V049: SHA-256 해시·16자 접두사·이름·만료(기본 365일)·폐기·사유·마지막 사용 시각·발급자), 토큰의 팀(`host_token_teams` V050: 토큰 id·팀 id, 묶인 호스트가 받는 팀, C-341 (1)) | 내부. 토큰은 **비밀값**(해시만 저장) | 관리자 발급 때·보고 때 | 토큰 원문은 발급 응답 1회(no-store), 로그·감사·진단 번들에 평문 0, 발급·폐기·퇴역 감사(SEC-142) | 등록은 퇴역·엔터티 삭제까지, 토큰은 폐기·만료 뒤에도 감사 대조용 행 유지 | 관리자 폐기·퇴역 |
| 호스트 에이전트 수집 프로필과 동기화(PG V052, ADR-0011 C-342, `docs/27` 3.3.11): 프로필(`host_agent_profiles`: id·이름·설명·정규형 옵션 줄(감시 프로세스 이름·정규식, 로그 경로 glob·원천 이름, nginx 상태 URL(루프백만), 저널 유닛, HTTP 검사 이름·URL, env, 상위 프로세스 수, 사용자 지표 수신기)·버전·기본 제공 여부·만든·고친 사람(사용자 id)과 시각), 버전별 옵션 원문(`host_agent_profile_versions`), 호스트 지정(`host_agent_profile_hosts`: 호스트 엔터티 → 프로필·지정자·시각), 토큰 기본 프로필(`host_tokens.default_profile_id`), 호스트별 동기화 상태(`host_agent_sync`: 엔터티 id·호스트 이름·토큰 id·제공·적용·거부한 프로필과 버전·상태·호스트가 보낸 거부 사유(≤ 500자)·마지막 확인/보고 시각·수집기와 동기화 스크립트 버전·로컬 정책 요약(허용 디렉터리·기능 켜짐, ≤ 500자)·os(≤ 128자)·mode·보낸 데이터의 설정 버전·mode) | 내부(운영 설정). HTTP 검사 URL은 운영자 입력(내부 주소일 수 있음, 사용자 정보 금지), 거부 사유는 호스트가 보낸 신뢰할 수 없는 문자열 | 관리자가 프로필을 만들고 고칠 때·호스트 동기화(60초)와 상태 보고 때 | 프로필·지정은 관리자만 조회·변경(감사 `HOST_AGENT_PROFILE_CHANGED`·`HOST_AGENT_PROFILE_ASSIGNED`), 호스트 목록·상세는 호스트 가시성, 호스트 끝점은 호스트 토큰 Bearer만(SEC-145), 거부 사유는 UI에서 텍스트로만·감사 `HOST_AGENT_SETTINGS_REJECTED`(호스트·버전당 시간당 1행), 토큰·비밀값을 담을 수 없음(설치 옵션 거부) | 프로필은 삭제까지(≤ 500), 버전 원문은 프로필 삭제까지(CASCADE), 동기화 행은 정리 잡 없음(토큰당 행 상한 2×`max-hosts-per-token`에 닿으면 `host_agents` 행 없이 30일 넘은 행을 지움) | 관리자 삭제(사용 중이면 409) |
| 호스트 상위 프로세스(CH V012 `host_processes`, ADR-0011 C-343 (1), `docs/27` 3.3.12.2): 스크레이프 시각(초)·호스트 엔터티 id·실행 파일 이름(`process.executable.name`, 없으면 `process.command` 첫 낱말의 기본 이름, ≤ 128자)·같은 이름 프로세스 수·CPU %(한 코어 기준)·RSS 바이트 | 내부(프로세스 이름은 인프라 이름, 업무 이름일 수 있음, 마스킹 안 함) | 상위 프로세스를 켠 호스트(`--top-processes` 1~50, Default 프로필 20)만, 30초마다 CPU 상위 n과 메모리 상위 n의 합집합 | **pid·부모 pid·명령줄·인자·실행 경로·소유자는 서버가 읽지도 저장하지도 않음**(SEC-143, 시드 센티널 grep 0), 조회는 호스트 가시성(`GET /hosts/{id}/processes`), 행 수 스크레이프당 ≤ 100 | 8일(TTL, `ttl_only_drop_parts`), 비상 보존 첫 묶음(13 §8) | 호스트 엔터티 삭제 뒤 TTL |
| 호스트 HTTP 검사 지표(`host_http_check_up`·`_status`·`_duration_ms`, C-343 (2), `docs/27` 3.3.12.3): 라벨 `check` = 운영자가 준 검사 이름(`[a-z0-9][a-z0-9_.-]{0,31}`), 값 up 1/0·상태 코드·소요 ms | 내부(운영 설정 이름) | `--http-check`를 준 호스트만(30초, 호스트당 20개) | **검사 URL은 저장하지 않음**: 에이전트가 `http.url`을 지우고 서버는 `httpcheck.error`(메시지에 URL이 있음)를 읽지 않음. URL 자체는 프로필 옵션 행(위 V052 행)에만 | 범용 메트릭 보존 | 범용 메트릭 정리 |
| 호스트 사용자 지표(`custom_<이름>`, C-343 (3), `docs/27` 3.3.12.4): 호스트의 앱이 127.0.0.1 OTLP·StatsD로 보낸 지표 이름(정리한 것)·데이터 포인트 속성(키 정리, ≤ 10개, 값 ≤ 128자)·리소스 `service.name`(`service_name` 라벨)·값 | **앱이 정한 내용**(속성 값에 개인정보·식별자를 넣을 수 있음: 운영자 책임, 문서 경고) | `--custom-metrics-otlp`·`--custom-metrics-statsd`를 켠 호스트만 | 서버가 다른 리소스 속성(pid·명령줄 등)은 읽지 않음, 호스트당 활성 1,000 시리즈(`argos.host-agent.max-custom-series-per-host`)·이름 2,000·호스트 에이전트 몫 안, 라벨 10개·값 128자 초과 점은 버림, 개인정보 삭제 API 대상 아님(라벨 값 검색 불가: 넣지 말 것) | 범용 메트릭 보존 | 범용 메트릭 정리 |
| 호스트 에이전트 자기 상태 지표(`host_agent_queue_size`·`_capacity`·`_percent`·`host_agent_send_failed`·`host_agent_refused`·`host_agent_memory_bytes`·`host_agent_uptime_seconds`, C-343 (4), `docs/27` 3.3.12.5): 라벨 `exporter`(수집기 내보내기 이름)·`signal`(metrics·logs·traces) | 내부(운영 수치) | 호스트 에이전트마다 30초 | 수집기 텔레메트리의 `server.address`·`server.port`·`error.type`·`receiver`는 저장 안 함(증가량 계산에만) | 범용 메트릭 보존 | 범용 메트릭 정리 |
| 호스트 보낸 데이터의 설정 표지(`argos.settings.version`·`argos.settings.mode`, C-342, `docs/27` 3.3.12.6) | 내부 | 모든 OTLP 내보내기(지표·로그)의 리소스 | 형식이 틀리면 버림, 바뀐 것만 `host_agent_sync.reported_*`(위 V052 행)에 | V052 행과 같음 | V052 행과 같음 |
| 호스트 에이전트의 호스트 쪽 파일(ADR-0011 C-342, `docs/27` 3.3.13): `/etc/argos-host-agent/install.conf`(모드·수집 주소·API 주소·CA 경로·TLS 이름·평문 여부·EC2·바이너리·수집기 버전·패키지 형식·설정 경로·유닛 종류)·`policy`(원격 설정 켜짐·기능 스위치·로그 디렉터리·이름 패턴)·로컬 모드 `options`(설치 때 준 수집 옵션), 원격 모드 `/var/lib/argos-host-agent/config.yaml`과 `sync/`(마지막 ETag·적용 버전·렌더 id·이전 설정·백오프·마지막 상태와 사유·EC2 인스턴스 id 캐시) | 내부(운영 설정). 토큰은 여기 없음(토큰 파일 0600만) | 설치·동기화(60초) 때 호스트에만 | `install.conf`·`policy`·`options` root 0644(비밀값 없음), 원격 설정 에이전트 0640, `sync/` 0700. 서버로 가는 것은 상태 보고 줄(호스트 이름·적용 버전·상태·사유·수집기·동기화 버전·mode·정책 요약·os, 위 V052 행)뿐 | 제거(`install.sh --uninstall`)까지 | `--uninstall`이 전부 지움 |
| 명령 한 줄 설치의 등록 코드와 사용 기록(PG V054, ADR-0011 C-346, `docs/27` 3.3.14): `enrollment_codes`(종류·이름·코드 SHA-256·12자 접두사·팀·기본 프로필·앱·환경·Java 코드가 발급한 앱 토큰 id와 그 토큰의 마스터 키 봉투·최대/현재 사용 수·만든 이·만든/만료/취소 시각·취소한 이), `enrollment_uses`(시각·**호스트가 보고한 호스트 이름**·**교환한 클라이언트 주소**·os·CPU·결과·발급한 호스트 토큰 id·엔터티 id) | 내부. 코드와 앱 토큰은 **비밀값**(코드는 해시만, 앱 토큰은 봉투로 코드가 활성인 동안만). 호스트 이름·주소는 운영 정보(개인정보 아님, 개인 PC 이름일 수 있음) | 관리자가 코드를 만들 때·부트스트랩이 교환할 때(성공한 교환만 사용 기록, 거부는 감사에만) | 코드 원문은 만들기 응답 1회(no-store)와 그 화면의 명령뿐, 로그·감사·사용 기록·목록에는 접두사만. 관리·사용 기록 조회는 관리자만. 교환 응답의 토큰은 그 호출자에게만(no-store, 쿠키 없음). 감사 `ENROLLMENT_CODE_CREATED`·`ENROLLMENT_CODE_REVOKED`·`ENROLLMENT_USED`·`ENROLLMENT_REFUSED`(주소·사유당 1시간 1행). 봉투는 `secrets rekey`·`verify` 대상(SEC-147) | 코드는 끝난(만료·소진·취소) 뒤 90일, 사용 기록은 코드와 함께(CASCADE). 봉투는 끝나면 1분 안에 지움 | 관리자 취소(발급한 토큰은 그대로, 토큰 폐기는 따로) |
| 호스트 에이전트 전송 중 표지(C-343): 리소스 `argos.pipeline`(`top`·`check`·`custom`·`self`, 없으면 호스트 지표)·`argos.top.limit`(1~50), 점 속성 `argos.check`(검사 이름) | 내부 | 해당 파이프라인을 켠 호스트만 | 서버가 경로 고르기·상위 n 고르기에만 쓰고 `argos.check`만 라벨 `check`로 저장(위 HTTP 검사 행). 수집기가 보내기 전에 `http.url`·`error.message`(URL을 담음)와 프로세스 pid·명령줄·소유자·경로를 지우고, 사용자 지표 리소스의 `host.*`·`os.*`·`cloud.*`·`argos.*`를 지운다 | 저장 안 함(`check` 라벨은 범용 메트릭 보존) | 해당 없음 |
| Kafka 클러스터 등록(PG `kafka_clusters` V048: 이름·env·bootstrap 서버·보안 방식·SASL 방식·SASL 사용자 이름·CA PEM·호스트 이름 검증·MSK 클러스터 ARN·IAM 역할 ARN·주기·그룹/토픽 포함·제외 정규식·흐름 감시 토픽(이름·정규식·허용 정지 초)·정체 창·기대 브로커 수·사용 여부·클러스터 엔터티 id·Kafka cluster.id·지난 24시간에 본 브로커 id와 마지막 본 시각·만든/고친 사람과 시각, 팀 배정 `kafka_cluster_teams`, ADR-0011 C-335, `docs/27` 3.2) | 운영 식별자 + 운영자 입력(사용자 이름·ARN은 계정 식별자) | 관리자가 등록할 때(수집은 등록한 클러스터만) | 관리자만 조회·변경, 감사 행은 바뀐 필드만(비밀번호는 `password_set`·`password_changed`만) | 삭제까지 | 관리 API 삭제(팀 배정 CASCADE, 엔터티와 지표는 범용 규칙) |
| Kafka SASL 비밀번호(`kafka_clusters.password_enc`) | **비밀값** | SCRAM·PLAIN일 때 관리자가 입력 | 쓰기 전용(응답은 `password_set`만), 마스터 키 봉투(`SecretField.KAFKA_PASSWORD`, AAD = 클러스터 id, `secrets rekey`·`verify` 대상), 로그·감사·오류·시험 결과·진단 번들에 0, 수집 중에는 Kafka 클라이언트의 JAAS 설정(메모리, Kafka 비밀번호 형식)에만 | 삭제·방식 변경·교체까지 | 삭제, SASL이 아닌 방식·AWS_MSK_IAM으로 바꿀 때 NULL |
| Kafka 지표(`kafka_*` 시리즈, 클러스터·브로커·컨슈머 그룹 엔터티, 라벨 `topic`, `docs/27` 2.2): 토픽 이름·컨슈머 그룹 id·브로커 호스트 이름(엔터티 이름·사실)·오프셋에서 계산한 수(지연·유입·정체·멤버 수). 레코드 키·값·헤더·오프셋 메타데이터 문자열·클라이언트 id·멤버 호스트는 읽지도 저장하지도 않음(SEC-140) | 내부(운영 지표, 토픽·그룹 이름은 업무 이름일 수 있음) | 등록한 클러스터마다 주기(기본 30초) | 마스킹 없음(관리자가 포함·제외 정규식으로 뺄 수 있음), 엔터티 가시성은 클러스터 배정 팀 | 범용 메트릭 보존 | 범용 메트릭 정리, 포함·제외 정규식 |
| AWS 계정 연결(PG `aws_accounts` V047: 이름·사용 여부·방식(`access_key`·`instance_role`)·IAM 액세스 키 id·역할 ARN·external id·설정 JSON(리전·서비스·EC2 태그 필터·env/팀/이름 태그 키·흐름 감시 MSK 클러스터 이름·주기·월 비용 상한, C-347부터 기간·정착 분·CloudWatch 에이전트 네임스페이스·추가 지표 항목(네임스페이스·지표·통계·차원 조건·자원 차원·이름)·태그 가져오기 여부·제외 태그 키 glob·서비스·리전별 엔드포인트 덮어쓰기 URL·연결 자원의 팀 id)·만든/고친 사람과 시각, ADR-0011 C-334·C-347, `docs/27` 3.1·3.1.8) | 운영 식별자 + 운영자 입력(키 id·역할 ARN·계정 id는 AWS 식별자, 엔드포인트 URL은 그 서비스의 AWS 이름만(VPC 엔드포인트 id 포함)) | 관리자가 등록할 때 | 관리자만 조회·변경, 응답·감사의 키 id는 끝 4자만, external id(C-347부터 만들 때 서버가 UUID로 만들고 다시 만들 수 있음, AWS 기준 비밀 아님)는 관리자 응답에만(감사에는 `external_id_set`·`external_id_changed`만), 엔드포인트 덮어쓰기는 저장·사용 때 SEC-141 규칙 검사, 쓰기·시험 감사 `AWS_ACCOUNT_*` | 삭제까지(≤ 50) | 관리자 삭제 |
| AWS 계정 비밀 액세스 키(`aws_accounts.secret_enc`) | **비밀값** | `access_key` 방식에서 관리자가 입력 | 쓰기 전용(응답은 `secret_set`만), 마스터 키 봉투(`SecretField.AWS_ACCOUNT_SECRET_KEY`, AAD = 계정 id, `secrets rekey`·`verify` 대상), 로그·감사·오류·시험 결과·진단 번들에 0, SigV4 서명에만(네트워크로 나가지 않음) | 삭제·방식 변경·교체까지 | 삭제, `instance_role`로 바꿀 때 NULL |
| EC2 인스턴스 사실과 호스트 엔터티(ADR-0011 C-334, `docs/27` 2.1·3.1): 인스턴스 id·상태·유형·가용 영역·사설 DNS 이름(= 호스트 정체성)·시작 시각·상태 검사 3종·예정 이벤트(코드·시작 시각·AWS 설명), 엔터티 태그 `cloud_provider`·`cloud_region`·`aws_instance_id`·`aws_account`·`instance_type`·`availability_zone`·`ec2_state`, 별칭 `ec2:<id>`, 계정이 매핑한 태그 값(env·팀·이름 태그 키의 값). C-347부터 계정의 `import_tags`(기본 켬)면 가져온 EC2 태그(`aws:` 키·제외 glob·예약 키 빼고 최대 50개, 키 128·값 256자)를 인스턴스 사실에, 정규화한 키(값 128자, 이 출처 합 32개)를 호스트 엔터티 태그에 둠. 끄면 매핑 태그 밖은 필터 비교에만 쓰고 저장하지 않음 | 내부(인프라 이름, Name 태그·DNS 이름·가져온 태그 값은 업무 이름일 수 있음, 마스킹 안 함. 비밀을 태그에 두는 계정은 `exclude_tag_keys`로 뺌) | 등록한 계정×리전마다 상태 주기(기본 60초) | 인스턴스 사실은 서버 메모리(재기동 뒤 한 주기 안에 다시 채움), 엔터티는 C-289 가시성(앱 또는 배정 팀) | 엔터티는 카탈로그 규칙, 종료 24시간 뒤 `ec2_state=archived` | 계정 삭제 뒤 카탈로그 정리 |
| AWS EC2·MSK 지표(`aws_ec2_*`·`aws_msk_*` 시리즈, `docs/27` 2.2): 호스트·MSK 클러스터·브로커·컨슈머 그룹 엔터티, MSK 클러스터 ARN·이름(엔터티 정체성·이름), 브로커 id, 컨슈머 그룹 id와 토픽 이름(라벨 `topic`, CloudWatch 차원에서 읽음). C-347부터 CloudWatch 에이전트 메모리·스왑·디스크(라벨 `path` = 마운트 경로) | 내부(운영 지표, 토픽·그룹 이름·마운트 경로는 업무 이름일 수 있음) | 상태 주기(60초)·CloudWatch 주기(기본 300초) | 마스킹 없음, 월 CloudWatch 비용 상한, 엔터티 가시성은 배정 팀(브로커·그룹은 클러스터를 따름) | 범용 메트릭 보존 | 범용 메트릭 정리 |
| AWS 추가 지표와 자원 엔터티(ADR-0011 C-347, `docs/27` 2.1·2.2·3.1.8): `aws_cw_<namespace>_<metric>` 시리즈, `aws_resource` 엔터티(정체성 `aws:<AWS 계정>:<리전>:<namespace>:<자원 차원>=<값>`, 이름 = 차원 값(로드 밸런서·큐·함수·NAT·볼륨 이름 등), 태그 `aws_account`·`cloud_region`·`aws_namespace`), 자원 차원 밖 CloudWatch 차원 값(라벨, 값 128자), 계정·리전 수집 엔터티(`<연결 이름> / <리전>`)와 `aws_collection_ok{item, connection}` | 내부(운영 지표, 자원 이름·차원 값은 업무 이름일 수 있음, 마스킹 안 함) | 관리자가 추가 지표 항목을 둔 계정의 CloudWatch 주기, 수집 상태는 1분마다 | 항목당 500·계정당 5,000 시리즈, 월 CloudWatch 비용 상한(추가 지표를 먼저 줄임), 엔터티 가시성은 연결의 `teams`(없으면 관리자·모든 엔터티를 보는 사람만, SEC-141) | 범용 메트릭 보존, 엔터티는 카탈로그 규칙 | 범용 메트릭 정리 |
| 앱 없는 장애의 팀·영향 엔터티(PG `incident_teams`·`incident_entities` V046: 장애 id·팀 id, 엔터티 id·종류·이름 사본·순서·붙은 시각, ADR-0011 C-337, `docs/27` 3.4) | 내부(운영 식별자) | 앱 없는 알림이 장애를 선언하거나 붙을 때 | 장애를 볼 수 있는 사람만(SEC-144), 영향 엔터티는 C-289 가시성으로 거름 | 장애 보존과 같음 | 장애 삭제·팀 삭제 때 함께 |

## 6. 데이터 흐름

### 6.1 수집

```
앱 요청 ─▶ Advice(요청 경계·제외 규칙) ─▶ Transaction 빌더(step 트리, 상한) ─▶ 종료 시 샘플링 결정
   ├─▶ XLog 레코드 ─▶ 트랜잭션 큐(시간 기반 120초분, 메모리 상한)
   ├─▶ 프로파일(에러·느림 100% + 정상 N%) ─▶ 프로파일 큐
   └─▶ 전수 통계 집계기(sql_id·db_id / host_id, 10초 창) ─▶ 통계 큐
메트릭 수집기(5초) ─▶ 메트릭 큐          액티브 스냅샷(5초) ─▶ 액티브 큐
송신 스레드(argos-sender) ─▶ 배치(100ms/500건) ─▶ unary RPC(in-flight ≤ 4, deadline 5초) ─▶ ack(last_seq)
                                                      실패·상한 ─▶ 드롭 + 카운터(D-06)
서버 collector ─▶ 상한·쿼터·토큰 검사 ─▶ WAL append(그룹 fsync) ─▶ ack
   ─▶ 디코드·사전 해석·타임스탬프 가드·에러 그룹 지문·Apdex T 기록
   ├─▶ 실시간 버스(60초 이상 늦은 행 제외) ─▶ WebSocket 구독자(백프레셔: 최신 우선 드롭)
   └─▶ 배치 라이터(테이블별, 2초/50,000행, dedup 토큰 = WAL 위치) ─▶ ClickHouse ─▶ MV 1m ─▶ MV 1h
야간 ops ─▶ 전날 D-03·D-12 정합 검사 ─▶ 불일치 날 재구축(같은 SELECT) ─▶ 수집 상태 패널
```

### 6.2 제어

```
에이전트 ─ Session 스트림 ─▶ AgentHello(버전·JVM·호스트·app·env·설정 해시·remote-config.allow·IP 모드)
서버 ─▶ ServerHello(app_id·instance_id·시계 오프셋·적용 설정) 또는 거부(버전·토큰·미등록·상한)
heartbeat 5초(2026-12-08 변경, 이전 30초, C-320) ↔ 시계 재측정·GC 증거, 상태 모델 UP/STALE(다운 의심)/BUSY/DOWN(스트림 종료 즉시 의심, 20초 안 DOWN)
서버 ─▶ ConfigPush(키·값·change_id) ─▶ 에이전트: allow 검사 ─▶ 적용 또는 거부 ─▶ ConfigApplyResult(rejected_keys)
서버 ─▶ Command(id UUID, type, TTL) ─▶ 에이전트: 권한은 서버가, 마스킹·쿨다운은 에이전트가 ─▶ CommandResult(암호화 저장)
에이전트 ─▶ InstanceUpdate(포트 확정·가상 스레드 감지·버전 변경), AgentBye(정상 종료)
```

### 6.3 조회

```
UI(URL 상태) ─▶ REST /api/v1 (쿠키 세션, CSRF, 역할) ─▶ 소스 선택(원본/1m/1h, 마지막 2분 원본)
   ─▶ ClickHouse(argos_reader, 쿼리 상한) + PostgreSQL(사전·메타) ─▶ 응답(source 표기, 제한·샘플링 표기)
UI ─▶ WebSocket /ws(핸드셰이크 쿠키·Origin) ─▶ 구독 {xlog|counter|active, app, env} ─▶ 100ms 묶음 푸시
```

## 7. 횡단 규칙

| 영역 | 규칙 |
|---|---|
| 시간 | 저장 UTC, 표시 브라우저 로컬. 응답시간은 `nanoTime` 차분(µs → ms). 타임스탬프는 에이전트 시계 + 서버 측 오프셋 기록. 가드 `now+5s`/`now-7d` |
| 식별자 | `tx_id` Snowflake형(`ts = tx_id >> 23`), `trace_id` 16B, 사전 키 xxh3_64, 리소스 id UUIDv4, 앱은 (name, env) |
| step 타입 열거 | `SQL=1, DBC=2, COMMIT=3, ROLLBACK=4, HTTP=5, METHOD=6, ASYNC=7, ERROR=8, STACK=9, MESSAGE=10, SUMMARY=11`. proto·ClickHouse `Enum8`·에이전트 상수가 같은 번호를 쓴다 |
| 결측 표현 | proto는 `optional` 필드 부재, ClickHouse 저장은 센티널 `-1`(정수)·`NULL`(문자열), REST 응답은 `null` + `measured: false`. 0과 결측을 섞지 않는다(D-23) |
| 수집 중단 구간 | 필드명은 `outages[]`(시작·끝·사유). `gaps`는 쓰지 않는다 |
| 응답 봉투 | `source(raw|1m|1h|mixed)`, `truncated`, `shown/total`, `sampling`, `retention_exceeded`, `outages`. snake_case |
| 포트 | 8080 UI/API, 9100 gRPC(둘만 외부 노출), 8081 관리(`management.server.port`, 127.0.0.1 바인딩, 베어러 인증) |
| 테스트 ID | 18 문서의 `T-<영역>-nnn` 체계가 유일. 다른 문서의 보조 ID(예: `ST-xx`)는 별칭 |
| 상한 | 모든 큐·캐시·사전·문자열·배치·스택에 상한. 초과는 거부 또는 드롭 + 카운터. 상한값은 설정 레퍼런스에 표로 |
| 설정 | 에이전트 `argos-agent.yml` → `-Dargos.*` → `ARGOS_*` 순 오버라이드, 서버 Spring `argos.*`. 알 수 없는 키는 WARN. 유효 설정과 출처를 조회 가능 |
| 메트릭 이름 | OpenMetrics: `jvm_memory_used_bytes{area="heap"}`, `jvm_gc_pause_seconds_total{gc="g1"}`(pause 계열은 `{gc}`만, 10 §11·ADR-0010 C-229 (4)), `tomcat_threads_busy{connector="http-nio-8080"}`, `jdbc_pool_active{pool="HikariPool-1"}`, `argos_agent_dropped_total{queue}`, `argos_ingest_lag_seconds` |
| 로그 | 에이전트: 자체 로거, 파일 롤링(10MB×5), stdout 0, INFO 이하 PII 없음. 서버: 구조화 JSON, 요청 id, 비밀값 마스킹 |
| 에러 응답 | 4xx 표준 본문(code, message, details), 5xx + 요청 id, 스택·경로·SQL 미노출 |
| 권한 | 관리자/운영자/조회자, OpenAPI `x-argos-role`, 객체 수준은 명령 결과(요청자·관리자) |
| 공개 계약 | 설정 키, API 스키마(추가만), WS 프레임, 메트릭 이름, 웹훅 페이로드(schema_version), CLI, 디렉터리, MDC 키(`argos.trace_id`, `argos.tx_id`), `tracestate` 키 `argos`. 변경은 폐기 절차(O-R03) |

## 8. 배포 토폴로지

| 규모 | 구성 | 대상 |
|---|---|---|
| S (1.0 기본) | VM 1대(8코어/16GB/500GB SSD): argos-server(all, 관리 포트 8081은 127.0.0.1) + ClickHouse(7.5GiB) + PostgreSQL(1.5GiB). 메모리 예산표는 17 문서 | 인스턴스 ~50, ~500 TPS 지속(5,000 TPS는 1시간 상한. 2,000 TPS 지속은 보존 단축 또는 1TB) |
| demo | Compose `--profile demo`: 위 + 샘플 앱(에이전트 부착) + 부하 생성기. 60초 내 XLog | 평가 |
| M (1.x) | collector × 2 + web × 1 + ClickHouse 복제 2 + Keeper + PostgreSQL | 인스턴스 ~300 |
| L (1.x) | ClickHouse 샤드 클러스터 | 그 이상 |

설치 방식: Docker Compose(amd64·arm64), `tar.gz` + systemd, 에어갭 번들(이미지·체크섬·GPG 서명·공개키 지문), Helm(1.x). 설치 시 자격증명 랜덤 생성, DB 포트 비노출, 설정 토큰 부트스트랩. 디렉터리 `/opt/argos/{bin,conf,lib,logs,data}`.

## 9. 테스트 전략 개요

| 계층 | 내용 | 실행 |
|---|---|---|
| 단위 | Advice 로직, SQL 정규화(50케이스, PII 시드), 큐·상한, 설정 파서, 컨텍스트 전파, 마스킹 패턴, 지문 | 매 커밋 |
| 변환 검증 | ASM `CheckClassAdapter`, 변환 클래스 목록 베이스라인 diff, `onError`·`ClassCircularityError` 0, `-XX:+BytecodeVerificationLocal`, ArchUnit Advice 규칙, Unsafe 참조 검사 | 매 커밋 |
| 통합(경량) | Testcontainers ClickHouse·PostgreSQL 적재·조회·정합·마이그레이션, 가짜 gRPC 서버/에이전트 | 매 커밋 |
| 매트릭스 | 유효 조합표(아래) × 가상 스레드 on/off, JDK 25는 `--sun-misc-unsafe-memory-access=deny`, JDBC 9종(Testcontainers + 사내 상용 DB), 독립 Tomcat WAR 재배포 50회, 공존(JaCoCo·OTel·devtools) | nightly(신뢰 브랜치, 사내 러너) |
| 성능 | 01 문서 7.3 프로토콜(계측 on/off, no-op 익스포터, 컨테이너, 가상 스레드), 서버 5,000 TPS 1시간, 저장소 리플레이 | 주 1회 + 릴리스 전 |
| 장시간 | 72시간: 힙 기울기, NMT, FD·스레드, parts | 릴리스 전 |
| 카오스 | 서버 중단 1시간·지연·손실·5xx·디스크 풀·DNS·인증서 불일치·instance_id 재부여·ClickHouse 30분 중단 | 릴리스 전 |
| 정확성 | D-01~D-26 각각 자동 테스트, 야간 정합 검사 | 매 커밋 + 운영 |
| 보안 | `securityTest` 스위트(권한 매트릭스·상한·레이트 리밋·SSRF·XSS 시드·토큰·하드 캡·PII 시드), SBOM 스캔, gitleaks, 인증 상태 ZAP | 매 커밋 / 릴리스 전 |
| E2E | Playwright 화면별 핵심 시나리오, 05 문서 2장 필수 요소, XSS 전역 훅, CSP 위반 0 | 매 커밋 |

유효 조합표(샘플 앱 × JDK)

| 샘플 앱 | JDK 8 | JDK 11 | JDK 17 | JDK 21 | JDK 25 | 비고 |
|---|---|---|---|---|---|---|
| shop-boot2 (Boot 2.7, javax, Tomcat 9) | ○ | ○ | ○ | ○ | △ 미검증 표기 | |
| shop-boot3 (Boot 3.x, jakarta, Tomcat 10.1) | – | – | ○ | ○ | ○ | 3.2+ 가상 스레드 on/off |
| shop-boot4 (Boot 4.x, jakarta, Tomcat 11) | – | – | ○ | ○ | ○ | 가상 스레드 on/off |
| shop-heavy (boot3 + 의존성 200 jar, 클래스 3만) | – | – | ○ | ○ | ○ | 기동 지연 측정 |
| 독립 Tomcat 9 + WAR(javax) | ○ | ○ | ○ | ○ | – | 재배포 누수 |
| 독립 Tomcat 10.1/11 + WAR(jakarta) | – | – | ○ | ○ | ○ | |
| shop-batch (Spring Batch·@Scheduled·Quartz) | – | – | ○ | ○ | ○ | kind=BATCH |

## 10. OpenTelemetry Java Agent 참고 지침

Apache-2.0이므로 참고·차용할 수 있으나 원 저작권 헤더·`NOTICE` 유지가 조건이다(O-L05).

| 가져와도 되는 것 | Argos 적용 |
|---|---|
| `AgentClassLoader`, 단일 jar `.classdata`, `ExposeAgentBootstrapListener`(read edge) | DSN-02-02·03 |
| `HelperInjector`, `VirtualField`(필드 주입 + 약참조 폴백), `CallDepth` | 10 문서 계측 프레임워크 |
| `GlobalIgnoredTypesConfigurer` 제외 목록, `ExecutorMatchers` 허용목록 | `AgentBuilder.ignore()`, DSN-02-05 |
| 서블릿 디스패치 요청 속성 앵커 | DSN-02-04 |
| `SqlStatementSanitizer`(+ `IN` 축약 추가), `JdbcConnectionUrlParser`(+ Tibero·Altibase·CUBRID) | D-22 |
| HTTP 클라이언트별 계측 함정 처리 | httpclient-* 모듈 |
| "실제 앱 기동 → 요청 → 단언" 테스트 패턴 | agent-testing |

가져오면 안 되는 것: `Instrumenter`/`Extractor` 추상화와 `InstrumentationModule` SPI(모듈 12개에 과잉), muzzle(빌드 복잡도 — 대신 SkyWalking식 witness 검사), OTel SDK·`Context`·semantic conventions 의존(서비스 이름 규약만 채택), `indy` Advice 모드, Groovy/Spock 테스트. 참고 가능 프로젝트: OpenTelemetry Java, Pinpoint, Scouter, SkyWalking, Elastic APM Java, dd-trace-java(모두 Apache-2.0). 피할 것: Byteman(LGPL), JaCoCo(EPL) 포함, Jennifer(비공개, 화면 개념만).

## 11. Phase 0 PoC 검증 항목

| # | 검증 | 통과 기준 | 결과 기록 |
|---|---|---|---|
| P-1 | 단일 jar bootstrap·격리 CL·read edge 구조로 Servlet·Spring MVC·JDBC 계측 | JDK 8/17/21 × Boot 2.7/3.x 기동·수집, 임시 파일 0, 변환 목록 베이스라인 | `docs/poc/agent-poc.md` |
| P-2 | 오버헤드(01 문서 7.3 프로토콜) | no-op 익스포터 상대 CPU ≤ 5%, p99 ≤ max(1ms, 5%), 기동 +2초(heavy 포함), `--cpus=2` 병기 | `docs/poc/agent-overhead.md` |
| P-3 | 전송 스택 비교: grpc-netty(NIO·JDK TLS) vs grpc-okhttp vs 자체 HTTP/1.1+protobuf | jar 크기·클래스 수·메타스페이스·기동·직접 메모리·스레드·8u252 TLS·JDK 25 deny 표. 채택 기준 jar ≤ 15MB, 기동 ≤ 2초, 스레드 ≤ 6, 직접 메모리 ≤ 8MB, Unsafe 경고 0 | `docs/poc/agent-poc.md` |
| P-4 | ClickHouse 목표 규모 벌크 + 리플레이, 쿼리·검증 20종 | Q1~Q11 기준, 압축률 xlog ≥ 3·profile ≥ 5·metric ≥ 8, Q12·13·15·16 정합 0, Q17 동시 부하, Q18~20 기록. 백분위 함수·코덱·bloom·sql_ids 결정 | `docs/poc/clickhouse-benchmark.md` |
| P-5 | XLog 캔버스 10만 점 | 16ms/프레임, 드래그 선택·요약 | `docs/poc/xlog-ui.md` |
| P-6 | JDK 클래스 계측 + JPMS | JDK 17·21·25에서 `HttpURLConnection`·`ThreadPoolExecutor`·`CompletableFuture` 계측 `IllegalAccessError` 0 | `docs/poc/agent-poc.md` |

## 12. 아키텍처 미결 사항

| # | 질문 | 추천 | 확정 시점 |
|---|---|---|---|
| A-1 | 전송 스택 | gRPC over grpc-netty(NIO·JDK TLS·Unsafe off), Netty 4.1 | 확정(ADR-0005, ADR-0009 C-72·C-73, provisional) |
| A-2 | 역할 분리 시 내부 버스 | gRPC fan-out(의존성 추가 없음) | 1.x 착수 |
| A-3 | 프로파일 step을 메모리에 기록 후 종료 시 결정하는 방식의 메모리 비용 | step 상한 1,000 + detail 지연 생성 + 큐 시간 기반(120초분) | Phase 0 (P-2) |
| A-4 | SQL 원문 보관 | PostgreSQL `dictionary`(64KB 상한, 90일 미참조 정리) | 확정 |
| A-5 | XLog 10만 점 초과 샘플링 | `error OR slow OR cityHash64(tx_id) % N = 0` 결정적 샘플 | 확정 |
| A-6 | 트랜잭션 상세 조회의 ts | `tx_id`에서 복원, URL ts는 힌트 | 확정(DSN-02-09) |
| A-7 | 멀티테넌시 예약 | 컬럼 대신 ClickHouse DB 이름·테이블 접두를 설정값으로 | 확정 |
| A-8 | 환경 태그 | (name, env) → app_id, env는 모든 테이블 LowCardinality 컬럼 | 확정(DSN-02-14) |
| A-9 | 1.0부터 ReplicatedMergeTree + 내장 Keeper 여부 | 1.0은 MergeTree. 전환 절차(`convert_to_replicated`)는 17 문서 런북에 | 확정(ADR-0006 결정 2, provisional) |
| A-10 | `xlog.sql_ids` 배열(SQL 포함 검색·관련 트랜잭션 30일) 채택 여부 | 채택(최대 64개) | 확정(ADR-0006 결정 3, provisional) |
| A-11 | 백분위 함수(tDigest / BFloat16 / DD) | 트랜잭션 롤업 `quantilesDD(0.01, 0.5, 0.95, 0.99)`. 코덱(ZSTD(1))·bloom(fpp 0.01, G4, `idx_user` G1)도 함께 확정 | 확정(ADR-0007 C-53~C-56, provisional) |
| A-12 | 에이전트 큐 크기 단위 | 건수·시간(120초분)·바이트 삼중 상한(DSN-10-09), 디스크 스풀은 1.x | 확정 |
| A-13 | 1초 카운터(Jennifer 수준 실시간) | 1.0은 5초. 1.x에서 에이전트 부하 측정 후 | 1.x |
| A-14 | `protobuf-javalite` 채택(에이전트 jar 크기) | 불채택. 에이전트도 protobuf-java(JDK 24+ `Unsafe` 경고·deny 실패) | 확정(ADR-0005, ADR-0009 C-72, provisional) |
| A-15 | 알림 평가용 백분위(HdrHistogram 메모리 윈도)와 롤업 백분위(A-11)의 값 차이 허용 | 허용. "알림 p95는 메모리 윈도 기준"을 문서에 명시 | 확정 |

## 13. 설계 문서 간 정합 결정 (PM, 2026-10-23)

10~19 문서는 병렬로 작성되어 세부가 어긋난 곳이 있다. 아래 결정이 우선하며, 각 문서는 다음 개정에서 이에 맞춘다. 구현자는 문서가 다르면 이 표를 따른다.

| # | 어긋남 | 결정 | 반영할 문서 |
|---|---|---|---|
| C-1 | step 타입 번호(10: DBC=2…, 11: DBC=8 추가) | §7 표의 열거(`SQL=1 … SUMMARY=11`) | 11 proto enum, 13 `Enum8` |
| C-2 | 중복 제거 토큰(12: WAL 위치, 13: 블록 매니페스트 `block_id`) | DSN-02-12: WAL INTENT/COMMIT 레코드가 블록 경계, 토큰 `argos:{table}:{block_id}`(block_id = COMMIT 레코드 위치) | 12·13 문구 통일 |
| C-3 | 중복 제거 키(02 초안: instance+seq, 11: +agent_epoch+종류) | DSN-02-11: `(instance_id, agent_epoch, 종류, seq)` | 12 윈도 키 |
| C-4 | 결측 표현(10: -1, 11·18: optional 부재, 13: 센티널, 14: null) | §7 "결측 표현" 행 | 10 레코드 빌더(proto optional 부재로 송신) |
| C-5 | 수집 중단 필드명(14: `outages`, 15·18: `gaps`) | `outages` | 15, 18 |
| C-6 | 응답 봉투 필드(13: `rawRetentionExceeded`) | `retention_exceeded`(14 기준) | 13 |
| C-7 | 관리 포트(12: 9101, 17: 8081) | 8081, 127.0.0.1, 베어러 인증 | 12 |
| C-8 | 인스턴스 상태 수치(01 초안: STALE 30초, 12: 60초/180초) | STALE = heartbeat 60초 미수신(2회 누락), DOWN = 180초 또는 Bye 후 5분(DSN-12-08). 01 F-S28 갱신 완료. → 2026-12-08 변경(사용자 승인, ADR 초안 C-320): heartbeat 5초, 스트림 종료 즉시 STALE(화면 '다운 의심'), heartbeat 공백 12초 STALE·20초 DOWN, 종료 뒤 15초 DOWN, GC 증거가 있으면 BUSY(최대 60초 뒤 DOWN), Bye 뒤 5분 유지, 서버 기동 유예 60초. 이전 값(60초/180초)은 폐기 | 12 §4.2, 14·15 표시 문구, 01 F-S28 |
| C-9 | `readOnly=false` 금지(02 초안) vs 허용 목록(10) | DSN-02-01 완화 반영 완료 | — |
| C-10 | 테스트 ID(16: `ST-xx`, 18: `T-SEC-xx`) | 18의 `T-` 체계. 16의 `ST-xx`는 별칭 | 16 대응표 주석 |
| C-11 | DB 계정(13: CH 3종, 16: 6종) | CH `argos_writer/reader/migrator` + PG `argos_app/argos_audit/argos_backup`(마이그레이션은 PG 소유자 계정) = 6종 | 13 PG 절 |
| C-12 | `POST /events` 인증(14: 에이전트 토큰 Bearer 허용 여부를 16에 질의) | 허용. 앱 범위 에이전트 토큰으로 배포 마커만 생성 가능, 감사 기록. 전용 이벤트 토큰은 1.x | 16 권한 매트릭스 |
| C-13 | 바인드 파라미터 `full` 권한 없는 요청(03 vs 강등) | `masked_by_role` 강등 반환(14 제안 채택). 분류표 갱신 완료 | 15·16 |
| C-14 | SQL·외부 호출 백분위(13: 15구간 버킷 추정) vs 트랜잭션 백분위(tDigest 등, A-11) | 이원화 채택. UI는 버킷 추정값에 `estimated` 표기 | 14·15 |
| C-15 | 메트릭 counter 리셋 보정 주체(13: 에이전트가 `delta` 계산) | 에이전트가 `kind`·`delta`를 실어 보낸다(DSN-13-04) | 10·11 |
| C-16 | 사전 kind 추가(10: FRAME·METRIC·ERROR_GROUP, 11: DB_TARGET·APP_VERSION) | 전부 채택: `SERVICE, SQL, CLASS, METHOD, THREAD, HOST, FRAME, METRIC, ERROR_GROUP, DB_TARGET, APP_VERSION` | 11 enum, 13 PG enum |
| C-17 | xlog 추가 컬럼 요구(11·12: dbc_wait_ms, request_id, dispatch_count, streaming, timed_out, incoming_trace, app_version_id, late, flags) | 채택. 13 DDL에 추가 | 13 |
| C-18 | 샘플 앱 세트(18: shop-heavy·shop-batch·ext-stub 추가) | 채택. 04 WO-01 범위 확대 | 04 |
| C-19 | 세션 스트림 idle 타임아웃(11: heartbeat 3회 90초) | 채택. 상태 모델과 별개(연결 종료 후 STALE/DOWN은 12 규칙). → 2026-12-08 변경(C-320): heartbeat가 5초로 줄어도 idle 타임아웃은 주기와 분리한 90초 고정(18회 누락). 생존 판정은 12 §4.2 규칙이 맡는다 | 11 §15, 12 |
| C-20 | 알림 백분위 소스(12: HdrHistogram 메모리 윈도) | A-15로 확정 | 14 응답 표기 |
