# Argos 보안·개인정보 요구사항

| 항목 | 내용 |
|---|---|
| 문서 버전 | 0.1 |
| 작성일 | 2026-10-22 |
| 상태 | 기획 확정. 설계 16 문서(보안 설계)가 구현 방식을 정한다 |
| 목표 수준 | OWASP ASVS 4.0 Level 2 (V2·V3·V4·V5·V7·V9·V14는 100% 또는 승인된 예외) |
| 관련 문서 | [01 제품 기획](01-product-plan.md) 7.4·9.3, [03 완성 기준](03-definition-of-done.md) 3.5, [02 아키텍처](02-architecture.md) |

## 0. 읽는 법

각 요구는 **요구 / 기본값·수치 / 검증 방법 / 단계**를 가진다. "자동"은 CI 테스트, "수동"은 03 문서 5장 절차. 단계는 **M** = Gate 1(MVP) 전, **G2** = Gate 2 전, **1.x** = 이후. 기본값은 "설정 없이 안전"이어야 하며, 안전을 끄는 설정은 명시 플래그와 경고가 함께 있어야 한다.

신뢰 경계는 넷이다. (a) 계측 대상 앱 JVM 안의 에이전트, (b) 에이전트↔서버 gRPC, (c) 서버↔브라우저·알림 채널, (d) 서버↔ClickHouse·PostgreSQL·백업. 공격자 모델은 "앱 서버 로컬 계정 탈취자", "같은 망의 중간자", "조회자 권한의 내부자", "운영자 계정 탈취자", "서버 호스트 침해자", "공급망 오염자"다. 위협 모델 전문은 `docs/security/threat-model.md`(SEC-91)에 둔다.

## 1. 위협 모델 요약

| 자산 | 위협 | 대응 요구 |
|---|---|---|
| 에이전트 토큰 | 탈취·재사용(yml 평문, 프로세스 환경, 진단 번들, 백업) | SEC-01~06 |
| 에이전트↔서버 채널 | 중간자, 다운그레이드, 자체 CA 운영 실패, 인증서 만료로 수집 중단 | SEC-07~10 |
| 수집 경로 가용성 | 악성·오작동 에이전트의 과다 전송, gzip 폭탄, 사전 폭증, 인스턴스 등록 폭증 | SEC-11~15 |
| 앱 JVM의 비밀값 | 환경·시스템 프로퍼티 덤프가 비밀값 노출 | SEC-20~22 |
| 계측 범위 제어권 | 동적 설정으로 민감 수집 원격 활성화, 임의 메서드 계측 | SEC-23~25 |
| 수집 데이터 속 개인정보 | SQL 바인드 값, URL 쿼리스트링, 헤더, user_id, remote_ip, 예외 메시지, 정규화 실패 SQL 원문 | SEC-30~3A |
| UI 세션 | JWT 탈취(XSS), CSRF, 세션 고정, 로그아웃 후 재사용, WebSocket 무인증 구독 | SEC-40~46 |
| 관리자 권한 | 초기 관리자 선착순 생성, 비밀번호 추측, 운영자의 권한 상승 | SEC-47~50 |
| 알림 채널 | 웹훅 URL로 SSRF·내부망 스캔, 비밀값 유출, 알림 본문의 개인정보 | SEC-39, 51~54 |
| 브라우저 렌더링 | 수집 데이터의 XSS·HTML 주입, CSV 수식 주입, 딥링크 파라미터 주입 | SEC-60~64 |
| 공급망·배포 | 셰이딩 jar의 숨은 CVE, 변조된 릴리스, 기본 자격증명, 불필요 포트 | SEC-70~77 |
| 감사 추적 | 부인, 내부자 데이터 열람 추적 불가 | SEC-80~83 |
| 저장소·백업 | DB 직접 접근, 백업 파일 유출 | SEC-74~76, 84 |

## 2. 요구사항

### A. 에이전트 토큰과 세션

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-01 | 에이전트 토큰은 **앱 단위**로만 발급한다. 전역 토큰 개념을 제거한다. 토큰은 서버에서 32바이트 CSPRNG로 생성하고 `argos_` 접두사 + base64url로 표시한다 | 토큰 1개 = 홈 앱 1개와 그 홈 앱에서 자동 등록된 env 변형 앱(홈 앱당 8개 미만, 16 §2.1·ADR-0010 C-155). 앱당 활성 토큰 최대 5개 | 자동: 다른 앱 이름으로 Hello 시 `PERMISSION_DENIED`. 접두사·길이 단위 테스트 | M |
| SEC-02 | 서버는 토큰 원문을 저장하지 않는다. `agent_tokens`에는 SHA-256 해시, 앞 8자(식별용), 발급자, 발급·만료·마지막 사용 시각, 상태만 둔다. 원문은 발급 응답에 1회만 포함한다 | | 자동: 발급 후 DB에 원문 부재, 재조회 API에 원문 없음. 정적: 토큰 로그 출력 금지 린트 | M |
| SEC-03 | 토큰에 만료일을 둘 수 있고(기본 무기한, 권장 1년), 만료 30일 전부터 관리 화면 경고와 알림 규칙(`agent_token_expiring`)을 제공한다 | UI 발급 폼 기본 365일 | 자동: 만료 토큰 접속 거부, 경고 메트릭 | G2 |
| SEC-04 | **회전**: 새 토큰 발급 후 구 토큰에 유예 기간을 두어 두 토큰이 동시에 유효하다. **폐기**: 폐기 즉시 그 토큰의 모든 세션을 `UNAUTHENTICATED`로 종료하고 재접속을 거부한다 | 유예 기본 7일 | 자동: 폐기 → 활성 세션 5초 내 종료 → 재접속 거부. 회전 중 두 토큰 동시 접속 성공 | M |
| SEC-05 | 토큰별 **접속 상한·레이트 리밋**: 동시 세션 수, 분당 신규 세션 수, 미인증 Hello 실패 수(IP 기준) 제한. 초과 시 `RESOURCE_EXHAUSTED` + 메트릭 + 감사 로그 | 토큰당 동시 세션 100, 분당 신규 60, IP당 인증 실패 분당 20 → 10분 차단 | 자동: 가짜 에이전트로 한도 초과 재현 | G2 |
| SEC-06 | 에이전트 토큰 보관: `server.token`, `server.token-file`(0600 권장), `ARGOS_TOKEN` 세 방식. yml 평문이면 기동 시 WARN 1회. 에이전트 로그·자가 진단·진단 번들·설정 해시 입력에서 토큰은 항상 `argos_****`로 마스킹 | | 자동: 평문 설정 WARN 단언, 번들 출력 grep 0건 | M |

### B. 전송 보안

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-07 | TLS 최소 1.2, 암호군은 AEAD만(TLS 1.3 전부, TLS 1.2는 ECDHE+AES-GCM·ChaCha20). 서버 설정에 허용 암호군 목록을 명시하고 문서화한다. Java 8 에이전트는 런타임이 지원하는 범위(8u261+ TLS 1.3) | `tls.min-version: 1.2`, 1.3 우선 | 자동: testssl.sh CI 스크립트로 CBC·RSA 키교환·1.1 이하 거부 확인 | M |
| SEC-08 | 에이전트는 서버 인증서 체인과 **호스트명을 항상 검증**한다. 자체 CA는 `server.tls.ca-file`. 검증 비활성은 `server.tls.insecure-skip-verify: true`를 명시했을 때만 가능하고 매 접속 WARN. `server.tls: false`(평문)는 WARN + 서버 설정 `collector.allow-plaintext: true`가 함께 있어야 접속된다 | `tls: true`, `insecure-skip-verify: false`, `allow-plaintext: false` | 자동: 호스트명 불일치 → 실패, skip-verify WARN, 평문은 서버 플래그 없으면 거부 | M |
| SEC-09 | 서버는 자기 인증서 만료일을 메트릭(`argos_server_tls_cert_expiry_seconds`)으로 노출하고 기본 알림 규칙(30일 경고, 7일 심각)을 설치 시 생성한다. 인증서 파일 교체 시 재기동 없이 리로드 | | 자동: 만료 임박 인증서 → 메트릭·알림. 리로드 후 새 인증서로 핸드셰이크 | G2 |
| SEC-10 | mTLS(에이전트 클라이언트 인증서)는 1.x 옵션으로 설계에 자리를 둔다. 1.0은 토큰 + 서버 TLS. 자체 CA 운영 가이드(CA 키 보관, 발급·갱신, 폐쇄망 배포) 포함 | | 수동: 가이드만 보고 비참여자가 자체 CA로 설치 | 1.x(설계)·G2(가이드) |

### C. 수집 경로 서비스 거부 방지

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-11 | 서버 gRPC 수신 상한: 압축 해제 **후** 메시지 크기, 배치당 항목 수, 항목당 문자열 길이를 제한한다. 초과는 디코드 전에 `RESOURCE_EXHAUSTED`로 거부하고 `argos_collector_rejected_total{reason}`로 센다 | 메시지 4MB(해제 후), 트랜잭션 배치 5,000건, 프로파일 배치 50,000 step, step detail 4KB, 문자열 필드 2KB, 스택 프레임 30, 스레드 덤프 1MB | 자동: gzip 폭탄(1MB → 1GB) 메모리 증가 없이 거부, 배치 초과 거부 | M |
| SEC-12 | 인스턴스별 **처리량 쿼터**: 초당 트랜잭션·step·메트릭 행 상한. 초과분은 서버가 드롭하고 수집 상태 패널에 "서버 드롭(쿼터)"로 구분 표시 | 인스턴스당 트랜잭션 2,000/s, step 20,000/s, 메트릭 1,000/5s | 자동: 과다 전송 → 드롭 카운터, 다른 인스턴스 적재 지연 영향 없음 | G2 |
| SEC-13 | **사전 폭증 방지**: 인스턴스당 사전 신규 항목 수(시간당), 항목 길이, 앱당 총 항목 수 상한. 초과 시 `<overflow>` id로 매핑하고 경고. 미참조 N일 항목 정리 | 시간당 신규 10,000/인스턴스, 항목 8KB, 앱당 100만, 미참조 90일 정리 | 자동: 랜덤 서비스 이름 10만 개 → 상한 적용, PostgreSQL 행 수 상한 | G2 |
| SEC-14 | **인스턴스 등록 상한**: 앱당 인스턴스 수와 시간당 신규 수 제한. 미접속 인스턴스 N일 후 자동 정리 | 앱당 1,000, 시간당 신규 100, 30일 미접속 정리 | 자동 | G2 |
| SEC-15 | gRPC 서버 하드닝: 리플렉션 비활성, keepalive 최소 간격 강제(`permitKeepAliveTime` 1분), 최대 동시 스트림, 핸드셰이크 타임아웃 10초, 미인증 연결은 Hello 외 모든 RPC 거부 | | 자동: 리플렉션 실패, 미인증 `SendTransactions` 거부 | M |

### D. 원격 명령과 동적 설정

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-20 | 환경변수·시스템 프로퍼티 덤프는 **에이전트 측에서** 키 패턴 마스킹 후 전송한다. 기본 키 패턴(대소문자 무시): `(?i)(pass|pwd|secret|token|key|credential|auth|cert|private|session|cookie|salt|argos)`. 값 패턴도 마스킹: JWT 형태, `AKIA[0-9A-Z]{16}`, 32자 이상 base64/hex 연속. 사용자 추가 패턴 `commands.env-dump.mask-patterns`. 마스킹 끄기 불가 | 값은 `****(len=N)` | 자동: `DB_PASSWORD`, `ARGOS_TOKEN`, `AWS_SECRET_ACCESS_KEY`, `JAVA_TOOL_OPTIONS=-Dsecret=` 설정 후 덤프 → 원문 0건. 패턴 단위 테스트 30케이스 | M |
| SEC-21 | 명령 **권한 분리**: 스레드 덤프·단일 스레드 스택·자가 진단 = 운영자 이상, 환경 덤프·설정 리로드·동적 설정 변경·킬 스위치 = 관리자. 명령 결과 조회는 요청자 본인 또는 관리자. 명령 id는 UUIDv4 | | 자동: 역할 × 명령 매트릭스(3 × 5), 타인 명령 결과 403 | M |
| SEC-22 | 명령 결과(`command_results`) 보존 기간을 두고 만료 시 삭제. 스레드 덤프·환경 덤프 본문은 서버 마스터 키로 암호화 저장(SEC-52 키 체계) | 보존 30일 | 자동: TTL 작업, DB 직접 조회 시 평문 부재 | G2 |
| SEC-23 | **원격 변경 하드 캡**: 에이전트 yml `remote-config.allow` 목록에 있는 키만 서버 푸시로 변경할 수 있다. 목록에 없는 키의 푸시는 거부하고 `ConfigApplyResult{rejected_keys}`로 응답하며 에이전트 WARN·서버 감사 로그에 남는다. `capture.sql-parameters`, `capture.http-headers`, `capture.user-id`, `capture.query-string`, `capture.remote-ip`, `instrumentation.custom-methods`는 **기본 불허** | 기본 allow(10 §15 `remote-config.allow` 기본값): `sampling.**`, `instrumentation.disabled`, `instrumentation.ignore-*`, `log.level`, `enabled`(= `argos.enabled`), `transaction.slow-stack.*`, `capture.error-message-max-length`, `capture.stack-depth`, `instrumentation.app-packages`, `async.step`, `active.snapshot-interval-seconds`, `metrics.interval-seconds`, `transaction.max-duration-ms`, `logs.enabled`·`logs.level`·`logs.exclude-loggers`·`logs.max-per-second`·`logs.mask-keys`·`logs.capture-stdout`(ADR-0010 C-280: 로그 수집은 기본 꺼짐이고 켜도 에이전트·서버 마스킹이 항상 적용되며, `logs.mask-keys`는 원격으로 추가만 된다. `logs.mdc-keys`는 기본 불허). `capture.error-message-max-length`(최대 65,536)는 이미 기록하는 에러 데이터의 크기만 바꾸며 마스킹은 그대로다. 운영자는 로컬 allow 목록으로 좁힐 수 있다. `instrumentation.exclude-classes`는 기본 목록 밖 | 자동: 불허 키 푸시 → 거부 + 로컬 값 불변. 허용 키 → 적용 | M |
| SEC-24 | 명령 수명주기: 명령 TTL(만료 후 미전달), 인스턴스당 동시 실행 1건, 분당 상한, 에이전트 측 스레드 덤프 쿨다운. 요청·결과·거부 모두 감사 로그 | TTL 60초, 분당 10건/인스턴스, 덤프 쿨다운 5초 | 자동: 만료 명령 미실행, 연속 덤프 거부 | G2 |
| SEC-25 | 커스텀 메서드 계측 패턴에 **금지 접두사**를 에이전트에 고정한다: `java.`, `javax.`, `jakarta.`, `jdk.`, `sun.`, `com.sun.`, `io.argos.`. 설정 파일·원격 어느 경로로도 우회 불가. 패턴당 매칭 클래스 상한(기본 500) 초과 시 패턴 비활성 + 경고 | | 자동: 금지 패턴 무시 + WARN, 상한 초과 | M |
| SEC-26 | 에이전트 로그는 INFO 이하에서 수집 데이터(SQL·파라미터·헤더·URL 쿼리·user_id)를 출력하지 않는다. DEBUG는 문서에 "개인정보 포함 가능"을 명시. 로그·스풀 디렉터리는 생성 시 소유자 전용(0700), 롤링 상한 | 로그 10MB × 5 | 자동: INFO 1만 요청 후 PII 시드 grep 0건 | M |
| SEC-94 | **힙 덤프**(ADR-0010 C-282 (3), F-A39): 메모리 전체(비밀번호·토큰·개인정보)라 마스킹할 수 없으므로 (1) 명령 `HEAP_DUMP`는 **관리자 전용**(+ 앱 범위), 실행 전 경고, 인스턴스당 30분 쿨다운(서버·에이전트), (2) 에이전트 로컬 설정 `diagnostics.heap-dump.enabled` **기본 꺼짐**이고 `diagnostics.heap-dump.*`는 **원격으로 바꿀 수 없다**(16 §5.5 1단계 불변 접두와 같은 하드 캡: 로컬 `remote-config.allow`가 이름을 줘도 `immutable`, 서버도 푸시 전 거부), 꺼져 있으면 `REJECTED`(`disabled`), (3) 에이전트 임시 파일은 0700 디렉터리·0600 파일, 올린 뒤 삭제, (4) 업로드는 인증된 그 인스턴스 세션의 대기 중 명령 하나에만(명령 id당 1회, 청크·전체·스트림 시간 상한), (5) 서버 **저장 시 암호화**: 파일마다 무작위 256비트 키로 AES-256-GCM 세그먼트 암호화, 키는 마스터 키 봉투(`heap_dumps.key_enc`, `secrets rekey`·`verify` 대상), 디렉터리 0700·파일 0600, (6) 보관 7일(`argos.retention.heap-dumps-days`)·전체 상한 10 GiB, (7) 내려받기는 관리자 + 앱 범위, `Cache-Control: no-store`·`Content-Disposition: attachment`, (8) 감사 `HEAP_DUMP_REQUESTED`·`HEAP_DUMP_DOWNLOADED`·`HEAP_DUMP_DELETED` | 기본 꺼짐, 보관 7일, 전체 10 GiB, 쿨다운 30분 | 자동: 역할 매트릭스(viewer·operator 403, admin 200), 원격 푸시로 켜기 불가(`immutable`), 다른 토큰·다른 인스턴스·대기 명령 없는 업로드 거부, 저장 파일에 센티널 0·내려받아 gunzip하면 센티널 있음, no-store·attachment, 키 교체 뒤 새 키만으로 내려받기, 감사 행(T-SEC-94a~d, T-AG-086b, T-SV-069a~e) | M |

### E. 수집 데이터의 개인정보

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-30 | **데이터 분류표**(02 문서 데이터 모델 절): 수집 필드마다 분류(공개 / 내부 / 개인정보 가능 / 비밀값), 기본 수집 여부, 마스킹 방식, 보존 기간, 삭제 경로. "개인정보 가능" 필드: `remote_ip`, `user_id`, URL(쿼리스트링), HTTP 헤더, SQL 바인드 파라미터, 예외 메시지, 스레드 덤프·환경 덤프 본문, 사전의 SQL 원문·서비스 이름 | | 수동: 표 존재, 모든 필드 분류. 자동: 새 필드 추가 시 분류표 갱신(03 공통 DoD) | M |
| SEC-31 | `remote_ip` 수집 모드: `full` / `masked`(IPv4 마지막 옥텟·IPv6 하위 80비트 0) / `off`. 에이전트 설정이며 서버는 모드를 인스턴스 메타에 기록해 "IP 마스킹됨"을 표시. 기본값은 미결 18이되 **설치 마법사가 선택을 강제** | 마법사 기본 선택 `masked` 권장 | 자동: 세 모드 저장값, `masked`에서 /24 단위 검색 | M |
| SEC-32 | `user_id` 수집 모드: `off`(기본) / `plain` / `hashed`(앱별 솔트 HMAC-SHA256 앞 16자). 헤더 외에 세션 속성·MDC 키 지정 허용. 길이 128 | 기본 `off` | 자동: 모드별 저장값, 해시 모드 동일 id → 동일 해시 | M |
| SEC-33 | **삭제 요청 대응**: 관리자 API `POST /admin/privacy/deletions`(대상 `user_id` 또는 `ip`와 `from`·`to`는 **요청 본문으로만** 받는다. URL·쿼리스트링에 대상 값을 두지 않아 서버·프록시 액세스 로그에 남지 않게 한다)로 xlog·profile_step 행을 ClickHouse 비동기 뮤테이션으로 삭제하고 작업 상태를 조회. 롤업은 집계값이라 제외(문서 명시). IP 기준도 같은 API. 감사 로그 | | 자동: 삭제 후 조회 0건, 뮤테이션 상태 API | G2 |
| SEC-34 | URL 수집 시 **쿼리스트링 기본 제거**. `capture.query-string: off | whitelist | full`. 서비스 이름에는 어떤 모드에서도 쿼리스트링을 넣지 않는다. 경로 길이 2KB | 기본 `off` | 자동: `/api?phone=010` → 저장 URL에 `phone` 부재 | M |
| SEC-35 | SQL 정규화는 **실패 시 안전**: 예외·타임아웃(1ms 예산)·미지원 구문이면 원문을 전송하지 않고 `<unparsed>`로 집계. 정규화 50케이스에 PII 시드 포함: 한글 리터럴, 이스케이프 따옴표, 주석 안 리터럴, `IN (1,2,3)`, 16진·과학 표기, 달러 쿼팅, MERGE·CTE·배열 리터럴. Statement(비바인드) SQL도 같은 규칙 | | 자동: 50케이스 리터럴 0건, 실패 주입 시 원문 미전송 | M |
| SEC-36 | 예외 메시지: 길이 상한(1KB), 전송 전 정규식 마스킹(기본 세트: 이메일, 국내 휴대전화, `\d{6}-\d{7}`, 카드번호 13~19자리, IPv4). 에러 지문은 마스킹 후 메시지로 계산. 사용자 추가 패턴 `capture.mask-patterns`(SQL 파라미터 마스킹과 공유) | 기본 세트 on | 자동: 패턴 단위 테스트, 지문 안정성 | G2 |
| SEC-37 | `X-Forwarded-For`는 `capture.trusted-proxies`(CIDR)가 설정됐을 때만 사용하고, 오른쪽에서부터 신뢰 프록시를 제거한 뒤 마지막 비신뢰 홉을 택한다. 미설정 시 소켓 주소 | 미설정 | 자동: 스푸핑 XFF → 소켓 IP 저장 | G2 |
| SEC-38 | `tracestate` Argos 엔트리는 `propagation.argos-state.hosts`(글롭 허용 목록)에 맞는 호스트에만, `traceparent`는 모든 호출에 주입하되 `propagation.exclude-hosts`로 제외 가능. 문서에 "외부 제3자 API 호출 시 전파 헤더가 나간다" 명시 | 기본: Argos 엔트리 미주입 | 자동: 허용 외 호스트 헤더 부재 | G2 |
| SEC-39 | 알림 템플릿 변수는 집계값·이름·임계치·시각·딥링크만(앱·인스턴스·서비스 이름, 메트릭 값, 임계치, 기간, URL, 런북). SQL 원문·파라미터·user_id·IP·예외 메시지·스택은 제공하지 않는다 | | 자동: 변수 집합 스냅샷, 금지 변수 참조 시 저장 거부 | M |
| SEC-3A | 바인드 파라미터(F-A04) 마스킹: 기본 **전체 마스킹**(`masked`: 값·타입·길이 모두 전송 안 함. 타입·길이 `[String(11)]`는 `partial`의 화이트리스트 밖 위치에만, ADR-0010 C-181). `capture.sql-parameters`: `masked`·`partial`·`full`. `partial`은 컬럼 화이트리스트 + SEC-36 정규식. `full`은 관리자 전용 조회 권한(`pii.view`)이 있어야 UI 표시, 열람은 감사 로그 | 기본 `masked` | 자동: 세 모드 저장값·화면 노출·감사 로그 | G2 |

### F. 서버·UI 인증과 세션

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-40 | 액세스 토큰은 **httpOnly·Secure·SameSite=Strict 쿠키**로만 전달. JavaScript가 읽을 수 있는 저장소에 토큰을 두지 않는다. 생성 클라이언트는 Authorization 헤더 방식을 쓰지 않는다 | 쿠키 `argos_at`, `argos_rt` | 자동: Playwright에서 `document.cookie`·localStorage 토큰 부재, Set-Cookie 플래그 | M |
| SEC-41 | 수명: 액세스 15분, 리프레시 8시간 비활동·24시간 절대(설정). 리프레시 **회전**, 재사용 탐지 시 해당 사용자 세션 전부 무효화 | | 자동: 만료 401, 회전 후 구 리프레시 재사용 → 전체 무효화 | M |
| SEC-42 | 서버 측 세션 레코드(`user_sessions`)를 두고 리프레시마다 확인. 로그아웃, 비밀번호 변경, 역할 변경, 관리자 강제 종료, 계정 비활성화는 즉시 모든 세션 폐기. 사용자당 동시 세션 상한. 상황판 모드(F-U21)의 긴 세션은 관리자가 승인한 조회자 계정 + IP 허용 목록 + 감사 로그에 한해 허용 | 동시 세션 5 | 자동: 역할 강등 후 다음 요청 403, 로그아웃 후 401 | M |
| SEC-43 | CSRF: 상태 변경 요청은 더블 서브밋 토큰 또는 커스텀 헤더 필수 + `Origin`/`Sec-Fetch-Site` 검사. 로그인 성공 시 세션 식별자 재발급 | | 자동: CSRF 토큰 없는 POST 403, 교차 Origin 403, 로그인 전후 세션 id 상이 | M |
| SEC-44 | WebSocket: 핸드셰이크에서 쿠키 세션 검증 + `Origin` 일치. 구독마다 권한 검사. 세션 폐기 시 WS 1초 내 종료. 연결당 구독 수·메시지 크기 상한, 미인증은 close(4401) | 구독 20개, 수신 4KB | 자동: 무인증 close 코드, 교차 Origin 거부, 로그아웃 후 WS 종료 | M |
| SEC-45 | 보안 헤더(값 명시): `Strict-Transport-Security: max-age=31536000; includeSubDomains`(TLS 시), `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY` + CSP `frame-ancestors 'none'`, `Referrer-Policy: strict-origin-when-cross-origin`, `Permissions-Policy`(카메라·마이크·지오 비허용), API 응답 `Cache-Control: no-store` | | 자동: 모든 응답 헤더 단언, ZAP 헤더 경고 0 | G2 |
| SEC-46 | CSP: 정책 값은 16 §9.9가 정본이다(`default-src 'self'`, `script-src`는 요청별 nonce + `'strict-dynamic'`, `style-src`는 nonce 1차·컴포넌트 라이브러리 제약 시 `'unsafe-inline'` 폴백(사유 문서화), `object-src 'none'`, `base-uri 'self'`, `form-action 'self'`, `frame-ancestors 'none'` 등). `report-uri`·`report-to`로 위반 기록, E2E 전체 실행 중 위반 0 | | 자동: E2E 중 CSP 위반 0건 | G2 |
| SEC-47 | **초기 관리자 부트스트랩**: 관리자가 없을 때만 설치 마법사를 연다. 기동 시 1회용 설정 토큰(32바이트)을 로그와 `conf/setup-token`(0600)에 기록, 마법사는 이 토큰 입력 후만 진행. 30분 또는 관리자 생성 즉시 무효. `ARGOS_ADMIN_PASSWORD_FILE`로 무인 설치 | | 자동: 토큰 없이 403, 재사용 403, 관리자 존재 시 404 | M |
| SEC-48 | 비밀번호: 최소 12자, 최대 128자, 금지 목록(흔한 비밀번호 1만 + 사용자명 포함 금지), 복잡도 규칙 강제 없음(NIST 800-63B). bcrypt cost 12(또는 Argon2id). 실패 10회 15분 잠금, 누진(30분·60분), 관리자 해제. 최초 로그인 강제 변경. 비밀번호·토큰 로그 출력 금지(정적 린트) | | 자동: 경계 테스트, 잠금·누진, 해시 cost | M |
| SEC-49 | **권한 매트릭스**를 문서로 고정하고 테스트로 재현한다. 관리자 전용: 사용자·역할, 토큰 발급·회전·폐기, 앱 삭제, 알림 채널 URL·비밀값 변경, 환경 덤프, 동적 설정 변경, 킬 스위치, 바인드 파라미터 `full` 열람(`pii.view`), 감사 로그 조회, 개인정보 삭제 API, 보존·개인정보 설정. 운영자: 조회 + 스레드 덤프·자가 진단 + 알림 규칙·음소거·ACK + 채널 선택(URL 변경 불가). 조회자: 조회만, CSV 내보내기는 감사 로그 | | 자동: OpenAPI `x-argos-role` 확장 필드에서 엔드포인트 × 역할 매트릭스 테스트 생성, 누락 시 린트 실패 | M |
| SEC-50 | 객체 수준 권한: 명령 결과는 요청자·관리자만. 식별자형 리소스(명령·세션·토큰·채널)는 UUIDv4. 앱 범위 조회는 `app_id` 필수이며 앱 단위 권한(사용자별 애플리케이션 범위, ADR-0010 C-276)은 같은 지점(`AppAccessPolicy`)에서 걸러 볼 수 없는 앱을 404로 답한다 | | 자동: 타인 명령 결과 403, UUID 형식, 앱 범위 스윕(T-SEC-49d: `{appId}`·`app`·`{instanceId}` operation 전부 404) | M |
| SEC-55 | Actuator: `/actuator/health`는 상세 숨김으로 무인증 허용, `/actuator/prometheus`는 베이직 인증 또는 전용 베어러 토큰 + IP 허용 목록. env·heapdump·threaddump·loggers 비활성 | | 자동: `/actuator/env` 404, prometheus 무인증 401 | M |
| SEC-56 | API 레이트 리밋: 로그인 IP당 분당 20, 사용자당 일반 API 초당 50, 검색·CSV 분당 10. 초과 429 + `Retry-After`. 에러 응답은 스택·내부 경로·SQL 미포함 | | 자동: 429 테스트, 에러 본문 스냅샷 | G2 |

### G. 알림 채널

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-51 | 웹훅·Slack URL은 **목적지 검증** 후에만 저장·전송: `https` 필수(`http`는 `alert.webhook.allow-http: true`일 때만), DNS 해석 결과가 루프백·사설(RFC1918)·링크로컬·멀티캐스트·메타데이터(169.254.169.254)·서버 자신이면 거부. 폐쇄망용 `alert.webhook.allow-cidrs` 예외. 리다이렉트 미추종, 해석한 IP로만 연결(DNS 리바인딩 방지), 응답 본문 미저장·미표시, 타임아웃 5초. "테스트 전송"도 같은 검증 | | 자동: 금지 대역 URL 400, 리다이렉트 미추종, 허용 CIDR 통과, 응답 본문 비노출 | M |
| SEC-52 | 채널 비밀값(웹훅 URL 전체, SMTP 비밀번호, 서명 키)은 서버 **마스터 키**(`ARGOS_MASTER_KEY` 또는 `conf/master.key` 0600, 설치 시 생성)로 AES-256-GCM 암호화 저장. API·UI는 마스킹 반환, 재입력으로만 변경. 마스터 키 교체(재암호화 명령) 문서화 | | 자동: DB 평문 부재, GET 마스킹, 키 교체 후 복호화 | M |
| SEC-53 | 아웃바운드 웹훅은 HMAC-SHA256 서명 헤더(`X-Argos-Signature: t=…,v1=…`)와 타임스탬프를 붙인다. 채널마다 서명 키 생성·회전 | | 자동: 서명 검증 단위 테스트 | G2 |
| SEC-54 | SMTP는 STARTTLS 기본, 인증서 검증 on, 끄기는 명시 플래그 + WARN. 수신자 도메인 허용 목록(선택) | | 자동: 평문 SMTP 기본 거부 | G2 |

### H. UI 렌더링: 수집 데이터는 모두 신뢰할 수 없는 입력

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-60 | 신뢰할 수 없는 입력 목록을 UI 코드 규약에 고정: 서비스 이름, URL, SQL 정규화문·원문·파라미터, 예외 클래스·메시지·스택, 스레드 덤프·환경 덤프 본문, HTTP 헤더 값, user_id, 인스턴스·호스트·스레드 이름, 앱 이름, 알림 규칙·채널 이름, 사용자 이름, 외부 호출 호스트·경로, 사전 문자열 전부. 텍스트 노드로만 렌더 | | 정적: `react/no-danger` error, `dangerouslySetInnerHTML`·`innerHTML`·`eval`·`new Function` 금지 린트. 예외는 파일 allowlist + 사유 | M |
| SEC-61 | SQL 하이라이트·스택 포맷·툴팁은 React 요소로만 구현, HTML 문자열 조립 금지. 서드파티 하이라이터 출력 이스케이프를 테스트로 고정. `href`는 `http:`·`https:`·내부 경로만 | | 자동: XSS 페이로드 입력 → 텍스트 렌더 단언 | M |
| SEC-62 | **XSS 시드 E2E**: 샘플 앱에 서비스 경로·SQL 리터럴·예외 메시지·헤더·user_id·스레드 이름에 XSS 페이로드를 심은 엔드포인트를 두고, 매 E2E 실행에서 모든 화면을 순회하며 `window.__xss` 미설정을 단언. 스레드 덤프·환경 덤프 뷰어 포함 | | 자동: Playwright 전역 훅 | M |
| SEC-63 | CSV 내보내기: 셀 값이 `=`, `+`, `-`, `@`, 탭, CR로 시작하면 `'` 접두 + 모든 셀 따옴표. UTF-8 BOM. 내보내기는 감사 로그 | | 자동: 수식 주입 시드 → 접두 확인 | G2 |
| SEC-64 | 딥링크 URL 상태의 자유 텍스트 필터(검색어, user_id, IP)는 길이 1KB 상한, 복원 시 스키마 검증 후에만 상태로 사용. 실패는 기본값 복원 + 안내 | | 자동: 변조 URL 복원 | G2 |

### I. 공급망·빌드·배포

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-70 | **SBOM**: 에이전트·서버·UI 각각 CycloneDX 1.5 JSON. 에이전트는 셰이딩 **전** 의존성 그래프 기준, `argos-agent.jar`의 `META-INF/sbom/`에 동봉 + 릴리스 자산. 취약점 스캔은 SBOM 입력(Trivy sbom 또는 Grype) | | 자동: SBOM 생성·컴포넌트 수 > 0, jar 내 존재, 스캔 Critical·High 0 | M |
| SEC-71 | **의존성 스캔 CI**: 커밋마다 SBOM 스캔 + 이미지 스캔, 주 1회 전체 재스캔. Critical·High 0이 머지 조건. 패치 불가 CVE는 `docs/security/cve-exceptions.md`에 사유·완화·재검토일, 사람이 승인. 자동 업데이트 PR(Dependabot) | | 자동: CI 게이트. 수동: 예외 문서 리뷰 | M |
| SEC-72 | **릴리스 서명·체크섬**: 모든 릴리스 자산에 SHA-256 체크섬과 서명(GPG 분리 서명 — 폐쇄망 검증용 공개키 게시 — 와 cosign keyless 병행). 이미지는 cosign 서명 + 다이제스트 고정. 설치 가이드에 검증 명령. 에어갭 번들에 체크섬·서명·공개키 지문 동봉 | | 자동: 릴리스 워크플로 서명 생성, `deploy/verify-release.sh` 통과. 수동: 에어갭 설치 시 검증 | G2 |
| SEC-73 | **빌드 재현성·위생**: Gradle 재현 가능 아카이브, 버전 카탈로그 고정 + 의존성 검증 메타데이터, pnpm frozen-lockfile, CI 베이스 이미지·Actions 다이제스트 고정, 비밀 스캔(gitleaks) 커밋마다. 같은 커밋 2회 빌드 jar 해시 일치 | | 자동: 2회 빌드 해시 비교, gitleaks 0, 검증 메타데이터 불일치 시 실패 | G2 |
| SEC-74 | **기본 자격증명 금지**: Compose·설치 스크립트는 ClickHouse·PostgreSQL·마스터 키·초기 관리자 비밀번호를 CSPRNG로 생성해 `.env`(0600)에 쓴다. 저장소에 실제 비밀번호 리터럴 없음. 서버는 DB 비밀번호가 비어 있거나 금지 목록(`changeme`·`argos`·`password` 등)이면 기동 거부. ClickHouse `default` 사용자 비활성, 전용 사용자 최소 권한 | | 자동: `.env` 생성·권한, 금지 비밀번호 기동 실패, 비밀 스캔 | M |
| SEC-75 | **포트 최소화**: Compose에서 ClickHouse(8123·9000)·PostgreSQL(5432)은 호스트에 바인딩하지 않는다. 외부 노출은 UI/API(8080, 리버스 프록시 443 가이드)와 gRPC(9100)뿐. 바인드 주소 설정 가능. tar 설치는 DB를 `127.0.0.1`에만 리슨 | | 자동: 기동 후 노출 포트 집합 = {8080, 9100} | M |
| SEC-76 | DB 접근: 서버→ClickHouse·PostgreSQL 전용 계정·최소 권한(DDL은 마이그레이션 시만, 가능하면 별도 계정), 원격 연결 TLS 옵션 문서화. 설정 파일의 DB 비밀번호는 환경변수·파일 참조 지원 | | 수동: 권한 표. 자동: 조회 계정 DDL 실패 | G2 |
| SEC-77 | 셰이딩 jar는 **버전 매니페스트**(`META-INF/argos-deps.txt`: 라이브러리·버전·라이선스)를 포함해 운영자가 jar만으로 포함 버전을 알 수 있게 한다. 고지 문서와 같은 소스에서 생성 | | 자동: check-shading.sh 파일 존재·형식 | M |

### J. 감사 로그

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-80 | 감사 이벤트 범위(최소): 로그인 성공·실패·잠금·로그아웃, 비밀번호 변경·초기화, 사용자·역할 생성·변경·삭제, 토큰 발급·회전·폐기, 앱 생성·삭제, 알림 규칙·채널 생성·변경·삭제·테스트 전송, 명령 요청·결과 열람, 동적 설정 푸시(키·전후값), 킬 스위치, 보존·개인정보 설정 변경, 삭제 API 실행, **민감 데이터 열람**(바인드 파라미터 `full`, 환경 덤프, 스레드 덤프), CSV 내보내기(화면·필터·행 수), 감사 로그 조회·내보내기 자체 | | 자동: 이벤트 카탈로그 스냅샷 테스트 | M(인증·토큰·명령·설정)·G2(열람·내보내기) |
| SEC-81 | 레코드 필드: 시각(UTC), 행위자(사용자 또는 `system`·토큰 접두), 출처 IP·UA, 행위, 대상(타입·id·이름), 결과(성공·실패·사유), 변경 전후(비밀값 마스킹), 요청 id. 개인정보 열람은 대상 user_id·tx_id 포함 | | 자동: 스키마 테스트 | M |
| SEC-82 | **무결성·보존**: 감사 로그는 애플리케이션 API로 수정·삭제 불가(DB 계정도 INSERT·SELECT만, 만료 삭제는 별도 작업). 보존 기본 1년(설정, 미결 20). syslog·파일(JSON Lines) 동시 출력 옵션 | 365일 | 자동: DELETE·UPDATE API 부재(스펙 린트), 조회 계정 삭제 실패, syslog 포맷 | G2 |
| SEC-83 | 감사 로그 화면·API는 관리자 전용, 필터(기간·행위자·행위·대상), CSV 내보내기(기록됨) | | 자동: 역할 매트릭스 | G2 |
| SEC-84 | 백업 산출물은 0600·전용 디렉터리, 암호화 옵션(`age` 또는 GPG), 보존 7일 기본. 백업에 개인정보·명령 결과·채널 비밀값(암호문)이 포함됨을 운영 매뉴얼에 명시. 복구 리허설에 마스터 키 복구 포함 | | 수동: 백업·복구 절차 비참여자 수행. 자동: 산출물 권한 | G2 |

### K. 보안 프로세스·문서

| ID | 요구 | 검증 | 단계 |
|---|---|---|---|
| SEC-90 | `SECURITY.md`: 지원 버전, 접수 창구(GitHub Private Vulnerability Reporting + 보안 이메일), 접수 확인 3영업일·초기 평가 10영업일·조정 공개 90일, 권고 발행 위치(GHSA·릴리스 노트 Security), 범위·비범위 | 수동: Gate 1.5 체크 | G2(초안은 Gate 1.5) |
| SEC-91 | **위협 모델 문서** `docs/security/threat-model.md`: 신뢰 경계 다이어그램, 자산·위협·대응 표(1장을 출발점으로), 수용한 잔여 위험, 에이전트 원격 명령 폐쇄 목록과 "임의 코드 실행 불가" 보증. 아키텍처 변경 시 함께 갱신 | 수동: Gate 1 초안, Gate 2 확정 | M(초안)·G2 |
| SEC-92 | **ASVS 4.0 Level 2** 목표를 명시하고 `docs/security/asvs-checklist.md`에 장별 충족·미충족·해당 없음과 연결 테스트 id. Gate 2는 V2·V3·V4·V5·V7·V9·V14 100% 또는 승인 예외 | 수동: 체크리스트 리뷰 | G2 |
| SEC-93 | 보안 테스트 스위트를 CI에서 분리 실행(`./gradlew securityTest`): 권한 매트릭스, 입력 상한, 레이트 리밋, SSRF, XSS 시드, 토큰 수명주기, 하드 캡, 환경 덤프 마스킹, PII 시드. 릴리스 전 ZAP **인증 상태 활성 스캔**(로그인 컨텍스트 + OpenAPI API 스캔) Critical·High 0, Medium 사유 문서화. gRPC 경로는 자체 스위트로 보완 | 자동 + 수동 | G2 |

## 3. 사실 확인·결정 필요 항목

| # | 항목 | 현재 전제 | 처리 |
|---|---|---|---|
| 1 | 개인정보보호법상 IP·user_id의 지위 | "개인정보로 다뤄질 수 있다"는 보수적 전제 | 기본 IP 모드는 미결 18. 개인정보처리시스템 해당 시 접속기록 보관 기간은 미결 20(법률 자문) |
| 2 | Java 8 TLS 1.3 | 8u261+ 지원 | 호환성 매트릭스 JDK 8 하한(8u252)에서 1.3은 선택, 1.2 AEAD 필수 |
| 3 | grpc-java `maxInboundMessageSize`의 압축 해제 기준 | 해제 후 크기에 적용 | 설계 11·12 문서에서 gzip 폭탄 테스트로 실측 |
| 4 | Ant Design과 CSP `style-src 'unsafe-inline'` | 타협안 채택, 사유 문서화 | 미결 7 평가 항목 |
| 5 | CycloneDX 플러그인과 셰이딩 | 셰이딩 전 "포함 가능성 전부"의 보수적 SBOM | 채택 |
| 6 | ClickHouse 삭제 뮤테이션 비용 | 일 파티션이라 감당 가능 | WO-03 PoC에서 소요 측정 |
| 7 | 역할 3종 안의 권한 분리 | 민감 작업 = 관리자(미결 19 추천 채택) | 1.x 세분 권한까지 유지 |
| 8 | cosign keyless와 폐쇄망 | keyless는 온라인 검증만 가능 | GPG 분리 서명 병행(SEC-72) |
| 9 | ZAP의 gRPC 커버리지 | 미지원 | SEC-93 자체 스위트, 퍼징은 1.x |
