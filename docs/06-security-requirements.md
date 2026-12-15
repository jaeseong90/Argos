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
| SEC-39 | 알림 템플릿 변수는 집계값·이름·임계치·시각·딥링크만(앱·인스턴스·서비스 이름, 메트릭 값, 임계치, 기간, URL, 런북, 메트릭 쿼리 알림의 그룹 `group` = 엔터티 태그·시리즈 라벨인 운영 식별자, ADR-0011 C-295 (3)). SQL 원문·파라미터·user_id·IP·예외 메시지·스택은 제공하지 않는다 | | 자동: 변수 집합 스냅샷, 금지 변수 참조 시 저장 거부 | M |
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
| SEC-95 | **조직(팀) 범위 적용**(ADR-0010 C-284 (1)~(4)): (1) `listed` 범위 사용자가 볼 수 있는 앱 = 개인 부여 ∪ 속한 조직들의 담당 서비스(앱 id·앱 그룹, 그룹은 나중에 든 앱 포함)이고 판정은 계속 `AppAccessPolicy` 한 지점(404·목록 필터·WS 거르기, SEC-50). `all` 범위·관리자는 조직과 무관하게 전부. (2) 구성원·담당 서비스 변경과 조직 삭제는 결과 범위가 달라지는 구성원의 세션을 즉시 폐기(`role_changed`, WS `reauth` 뒤 4401), 범위가 그대로인 구성원은 유지. (3) 조직 필터(`team=<id>\|mine`)는 보이는 앱과의 교집합만 남기고 범위를 넓히지 않으며, 조직 목록(`GET /teams`)은 호출자가 볼 수 있는 담당 앱만 보인다. (4) `canUserSeeApp(userId, appId)`는 세션이 아니라 현재 DB 상태로 답한다(비활성·삭제 사용자 false, 캐시 없음). (5) 조직·구성원·담당 서비스 관리는 관리자만, 감사 `TEAM_*`(before/after). (6) 사용자 이메일(`users.email`)은 관리자·본인만 조회, 본인 변경은 현재 비밀번호 확인(틀리면 로그인 실패처럼 잠금 계산), 로그·감사에는 설정 여부(`email_set`)만 | 조직 ≤ 200, 조직당 구성원 ≤ 500·담당 서비스 ≤ 200, 사용자당 조직 ≤ 20 | 자동: 구성원만 담당 앱 200·나머지 404, 다른 조직 필터로 범위 확대 불가, 외부인에게 담당 앱 id 0, 탈퇴 즉시 HTTP 401·`canUserSeeApp` false(T-SEC-95a, T-SV-070a~i, T-API-026a, T-UI-098a~e) | M |
| SEC-55 | Actuator: `/actuator/health`는 상세 숨김으로 무인증 허용, `/actuator/prometheus`는 베이직 인증 또는 전용 베어러 토큰 + IP 허용 목록. env·heapdump·threaddump·loggers 비활성 | | 자동: `/actuator/env` 404, prometheus 무인증 401 | M |
| SEC-56 | API 레이트 리밋: 로그인 IP당 분당 20, 사용자당 일반 API 초당 50, 검색·CSV 분당 10. 초과 429 + `Retry-After`. 에러 응답은 스택·내부 경로·SQL 미포함 | | 자동: 429 테스트, 에러 본문 스냅샷 | G2 |

### G. 알림 채널

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-51 | 웹훅·Slack URL은 **목적지 검증** 후에만 저장·전송: `https` 필수(`http`는 `alert.webhook.allow-http: true`일 때만), DNS 해석 결과가 루프백·사설(RFC1918)·링크로컬·멀티캐스트·메타데이터(169.254.169.254)·서버 자신이면 거부. 폐쇄망용 `alert.webhook.allow-cidrs` 예외. 리다이렉트 미추종, 해석한 IP로만 연결(DNS 리바인딩 방지), 응답 본문 미저장·미표시, 타임아웃 5초. "테스트 전송"도 같은 검증 | | 자동: 금지 대역 URL 400, 리다이렉트 미추종, 허용 CIDR 통과, 응답 본문 비노출 | M |
| SEC-52 | 채널 비밀값(웹훅 URL 전체, SMTP 비밀번호, 서명 키)은 서버 **마스터 키**(`ARGOS_MASTER_KEY` 또는 `conf/master.key` 0600, 설치 시 생성)로 AES-256-GCM 암호화 저장. API·UI는 마스킹 반환, 재입력으로만 변경. 마스터 키 교체(재암호화 명령) 문서화 | | 자동: DB 평문 부재, GET 마스킹, 키 교체 후 복호화 | M |
| SEC-53 | 아웃바운드 웹훅은 HMAC-SHA256 서명 헤더(`X-Argos-Signature: t=…,v1=…`)와 타임스탬프를 붙인다. 채널마다 서명 키 생성·회전 | | 자동: 서명 검증 단위 테스트 | G2 |
| SEC-54 | SMTP는 STARTTLS 기본, 인증서 검증 on, 끄기는 명시 플래그 + WARN. 수신자 도메인 허용 목록(선택) | | 자동: 평문 SMTP 기본 거부 | G2 |
| SEC-96 | **조직·개인 알림 수신자**(ADR-0010 C-284 (5)~(7)): (1) 사람에게 가는 알림 메일은 발송 시점마다 수신자가 그 앱을 볼 수 있는지 `AppAccessPolicy.canUserSeeApp`으로 다시 확인하고(권한·구성원·조직 담당 서비스가 줄면 다음 통지부터 끊김, 서버 자기 알림은 관리자·`all` 범위만), 비활성·삭제·이메일 없는 사용자와 조직을 떠난 구성원은 건너뛴다. (2) 개인 구독은 볼 수 있는 앱만 저장한다(볼 수 없는 앱은 없는 앱과 같은 400). (3) 수신 주소는 `users.email`에서 발송 때 읽어 SMTP에만 넘기고 서버 로그·감사 before/after·`notification_deliveries`·API 응답(관리자·본인 외)에 남기지 않는다(대상은 종류와 id만). (4) 주소당 시간당 60통 상한(넘으면 버리고 카운터, 자기 알림 1회), 한 메일에 수신자 하나 | 상한 60/시간/주소 | 자동: 구성원 해제 → 메일 없음, 비활성·이메일 없음 건너뜀, 서버 로그·감사·전달 기록에 시드 주소 0건, 상한(T-SEC-96a, T-SV-071g·071h·071j) | M |
| SEC-97 | **알림 자동 증거와 점검 시간**(ADR-0010 C-285 (2), (6)): (1) 알림이 critical이 될 때 서버가 보내는 스레드 덤프·힙 히스토그램은 기존 명령 경로(SEC-21·SEC-24)로만 가고 행위자 `system`(`commands.requested_by` NULL)으로 감사되며, 인스턴스당 동시 1·분당 10·쿨다운에 더해 서버 전체 10분당 20건 상한을 지킨다. 힙 덤프는 자동 대상이 아니다(SEC-94). (2) 그 결과는 운영자 이상이면서 그 인스턴스의 앱을 볼 수 있는 사용자만 읽고(요청자가 없으므로 '본인 요청분' 규칙의 예외), 관리자 명령(힙 히스토그램)의 결과는 관리자만 읽는다. 열람은 COMMAND_RESULT_VIEWED로 감사. (3) 점검 시간은 평가·기록을 멈추지 않고 통지만 보류하며(감사 MAINTENANCE_*), `all_apps` 창은 모든 애플리케이션 범위만 만들고 보며, 범위의 앱을 모두 볼 수 있어야 만든다. 사유·이름은 운영자 텍스트이고 수집 원문을 넣지 않는다(SEC-39) | 자동 수집 10분당 20건, 앱 규칙당 인스턴스 ≤ 3, 점검 ≤ 200 | 자동: 시스템 명령 requested_by NULL·인스턴스 한도 유지·요청하지 않은 운영자 열람 허용·조회자 403·히스토그램 관리자 전용, 실서버 자동 덤프 1회·명령 행(T-SEC-97a, T-SV-083d) | M |

### G2. 데이터베이스 모니터링 대상 (ADR-0011 C-295 (4))

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-100 | **DB 모니터링 대상의 자격증명과 접속 범위**(서버 내장 통합 실행기, ADR-0011 C-287·C-295 (4)): (1) 비밀번호는 쓰기 전용(API 응답은 `password_set`만)이고 마스터 키 봉투(`integration_targets.password_enc`, `SecretField.INTEGRATION_PASSWORD`, AAD = 대상 id)로만 저장하며, 로그·감사 before/after·오류 응답·진단 번들·연결 시험 결과에 평문이 없다. 드라이버가 돌려준 메시지는 비밀번호(평문·URL 인코딩)와 `password=` 꼴을 지운 뒤 한 줄 300자로만 관리자에게 보인다. 비밀번호는 드라이버 속성으로만 넘기고 JDBC URL에 넣지 않는다. 마스터 키가 없으면 저장·조회가 409 `secret_unavailable`. (2) 접속은 관리자가 등록한 대상만(등록 = 허용 목록, 웹훅 SEC-51과 별개): 등록·변경·삭제·연결 시험은 관리자만(감사 `INTEGRATION_TARGET_*`), 연결 시험은 HEAVY 레이트 리밋·동시 2건·90초. 저장된 비밀번호는 그것을 입력한 대상(업체·호스트·포트·Oracle 서비스·계정·CA 번들이 같고 TLS가 같거나 강함)에만 보내며, 대상을 바꾸는 변경·시험은 비밀번호 재입력 없이는 접속 전에 400 `required_for_destination_change`. 주소는 DNS 이름·IP 리터럴만(검증 때 DNS 조회 없음, 미지정·멀티캐스트·브로드캐스트 거부). 주변 자격증명(`.pgpass`·Kerberos·통합 인증)을 쓰지 않도록 빈 비밀번호를 받지 않고 GSS·통합 인증을 끈다. (3) 대상에서 실행하는 SQL은 코드에 고정된 문장(`FixedSql`, 정적 초기화에서만 생성)뿐이고 문장을 만드는 곳은 `TargetConnection` 하나다(ArchUnit). 연결은 읽기 전용·autocommit, 문장 5초·잠금 타임아웃, 행 상한. 슈퍼유저·SYSDBA·X$ 테이블을 가정하지 않는다. (4) TLS는 `verify_full`(체인 + 호스트 이름) 기본, 업로드한 CA 번들(인증서만, 개인 키 거부)은 그것만 신뢰한다. `require`(검증 없음)·Oracle `native_encryption`(서버 암호화, 신원 미검증)·`disable`은 명시 선택이고 화면에 경고. (5) 운영자 드라이버 폴더의 jar는 일반 파일만·벤더별 격리 클래스로더(부모 = 플랫폼 로더)·POSIX에서 그룹/타인 쓰기 가능한 jar·폴더는 읽지 않고, 관리자에게 파일 이름·버전·SHA-256을 보인다. MySQL Connector/J의 LOCAL INFILE·역직렬화·다중 문장·공개 키 조회는 끈다. (6) `GET /databases/{entityId}/monitoring`은 엔터티 가시성(C-289)을 따르고(숨김·비DB는 404) 상태·이유 코드만 보인다(계정·드라이버·DB 메시지 없음). (7) CloudWatch 수집(`docs/21` §5.4)의 AWS 자격 증명도 같은 규칙이다: 비밀 액세스 키는 쓰기 전용(응답은 `secret_set`, 키 id는 끝 4자만)이고 마스터 키 봉투(`integration_cloudwatch.secret_enc`, `SecretField.INTEGRATION_AWS_SECRET`, AAD = 대상 id)로만 저장하며 로그·감사·오류 응답·접속 시험 결과·진단 번들에 없다(AWS 오류는 서비스·HTTP 상태·오류 코드만, 키 id 가림). 저장된 비밀은 그것과 함께 입력한 키 id로만 서명하고 키 id를 바꾸면 재입력(`required_for_key_change`). SigV4 서명에만 쓰여 네트워크로 나가지 않는다. 인스턴스 프로파일·컨테이너 자격 증명은 운영자가 대상에서 고를 때만 쓰고 환경 변수·`~/.aws` 파일의 자격 증명은 읽지 않는다. 호출은 대상 리전의 AWS 엔드포인트만(임의 엔드포인트 필드 없음, DSN-02-22)이고 서버 코드가 부르는 AWS 작업은 읽기 5종(`GetMetricData`·`DescribeDBInstances`·`DescribeDBClusters`·`DescribeEvents`·`GetCallerIdentity`, + 역할을 주면 `AssumeRole`)뿐이다(ArchUnit) | 대상 ≤ 200, 비밀번호 ≤ 256자, CA 번들 ≤ 1 MiB·500개, 시험 동시 2·90초, 드라이버 jar ≤ 32개·64 MiB, AWS 비밀 40자·CloudWatch 시험 동시 2·60초 | 자동: 조회자·운영자 403·익명 401, 마스터 키 없음 409, 응답·감사·PG 행·서버 로그에 시드 비밀번호 0, 다른 목적지로의 시험·변경은 접속 전 거부(가로챌 포트에 연결 0)(T-SEC-100a~d), 고정 SQL·문장 생성 위치·이식 경계 ArchUnit(T-SV-149a~c), 분류기의 비밀번호 제거·URL에 비밀번호 없음(T-SV-141, T-SV-142c), 실 DB 연결 시험 결과에 비밀번호 없음(T-SV-146), 비밀번호 재입력 규칙(T-SV-147c·d), AWS 비밀 키 역할·쓰기 전용·행 묶음·키 id 묶음(T-SEC-100e~h)·SDK 경계와 읽기 호출만(T-SV-469a·b)·가짜 AWS 대 종단에서 비밀 0(T-SV-464·466) | M |

### G3. 네트워크 장비 모니터링(SNMP) (ADR-0011 C-307, `docs/24`)

SEC-120~124는 구현 갈래의 시험으로 Gate 1 단계(M)이고 `test/security/sec-gate1.tsv`에 행이 있다(PD-12).

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-120 | **SNMP 자격 증명**: (1) v2c 커뮤니티·v3 인증·암호 비밀번호는 쓰기 전용(응답은 `set: true`만)이고 마스터 키 봉투(`ndm_credentials`의 `SecretField` 용도 `NDM_COMMUNITY`·`NDM_AUTH_KEY`·`NDM_PRIV_KEY`, AAD = `ndm_credentials:<열>:<id>`)로만 저장하며 `secrets rekey`·`verify` 대상이다. 로그·감사 before/after·오류 본문·연결 시험 결과·진단 번들에 평문 0. SNMP4J 내부 로그는 WARN 이상만, OctetString 값·키 꼴 문자열을 지운다. (2) 자격 증명마다 `scope_cidrs`(필수)가 있고, 장비 주소가 그 밖이면 보내지 않는다(`credential_out_of_scope`). 범위를 넓히려면 비밀값 재입력. (3) v3 원 비밀번호는 복호화 직후 현지화 키로 바꾸고 버린다. noAuthNoPriv 거부, 프로토콜 미지정 거부, MD5·SHA-1·DES·authNoPriv는 화면 경고. 마스터 키가 없으면 409 `secret_unavailable` | 자격 증명 ≤ 200, 범위 ≤ 32개, 비밀 ≤ 256자, 자동 시도 ≤ 5개 | 자동: 조회자·운영자 403, 응답·감사·PG 덤프·서버 로그·진단 번들에 시드 비밀 0, 범위 밖 주소로 패킷 0(가로챌 UDP 포트 수신 0), rekey 뒤 복호화(T-SEC-115a~e) | M |
| SEC-121 | **읽기 전용 SNMP**: (1) 폴링·발견·연결 시험은 GET·GETNEXT·GETBULK와 v3 엔진 발견만 보낸다. SET PDU를 만드는 코드 경로가 없다(`PDU.SET`·`Snmp.set` 참조 0, ArchUnit). (2) `org.snmp4j`는 어댑터 패키지 하나에서만 import한다. (3) 요청 OID는 프로필·트랩 정의에서만 나오고, 임의 OID walk API·화면이 없다. (4) 기본 수집은 라우팅·ARP·MAC 테이블을 읽지 않는다. 장비당 미해결 PDU 1개·초당 20 요청 | 폴링 1회 varbind ≤ 10,000(하드 50,000), GETBULK ≤ 25 | 자동: ArchUnit(SET·import 경계), 가짜 에이전트가 받은 PDU 형식 전수에 SET 0, 요청률 상한(T-SEC-116a~c) | M |
| SEC-122 | **네트워크 범위**: (1) SNMP·ICMP·TCP 탐침은 등록 장비 주소와 관리자 발견 대역에만 보낸다(운영자 설정 대상 외 호출 금지). 주소는 IP 리터럴만, 루프백·링크 로컬·미지정·멀티캐스트·브로드캐스트와 대역의 네트워크·브로드캐스트 주소 거부. 역방향 DNS 조회 없음. (2) 발견은 기본 꺼짐, IPv4 접두 ≥ /20·전체 ≤ 65,536 주소·대역 ≤ 50, 공인 대역은 명시 플래그, 속도 기본 50 pps(최대 500)·동시 실행 1. (3) 장비·자격 증명·발견 대역·실행·트랩 설정·프로필 다시 읽기·인터페이스 덮어쓰기는 관리자만, 감사 `NDM_*`. 연결 시험은 사용자당 분당 10회 | 발견 제외 목록 ≤ 1,000, CSV ≤ 500행 | 자동: 금지 주소 400(`invalid_request`, `address_blocked_*`·`not_an_ip_literal`), 대역 상한, 실측 탐침률(주소당 요청 묶음, pps) ≤ 설정 × 1.1, 범위 밖 주소 수신 0, 감사 행(T-SEC-117a~d) | M |
| SEC-123 | **트랩 리스너 남용 방어**: (1) 기본 꺼짐, 컨테이너 UDP 9162(호스트 게시는 선택 오버레이). (2) 출발지·크기 검사는 SNMP 디코드 전에 한다: 출발지별 초당 20(버스트 200), 전역 초당 1,000(버스트 5,000), 패킷 ≤ 16 KiB, varbind ≤ 128·값 ≤ 1 KiB, 큐 10,000. (3) 모르는 커뮤니티·사용자는 응답 없이 버리고, v3 noAuthNoPriv는 거부한다. 처음 보는 엔진 ID의 키 현지화는 전역 초당 50·캐시 10,000. (4) inform 응답은 인증된 송신자에게만, 레이트 리밋 안에서, 요청보다 크지 않게. (5) 결과별 카운터, 미매칭 출발지는 관리자만 | 출발지 추적 ≤ 10,000, CH 장애 버퍼 60초·50,000건 | 자동: 폭주·대형 패킷·위조 커뮤니티·무작위 엔진 ID 공격 중 힙 상한 안·다른 장비 트랩 처리 ≤ 5초, 무응답 확인, inform 증폭 없음(T-SEC-119a~f) | M |
| SEC-124 | **NDM 데이터의 개인정보·표시·가시성**: (1) sysContact 기본 수집 안 함, sysLocation·ifAlias·LLDP 원격 포트 설명·트랩 varbind는 기본 마스킹(Masker), 트랩 정의의 `sensitive` 값은 `****`, 저장 전에 처리. (2) 장비가 보낸 문자열(sysName·sysDescr·ifAlias·이웃·varbind)은 `x-argos-untrusted`, 텍스트로만 렌더, `title` 속성 금지(H 절). (3) 네트워크 장비는 관리자·앱 범위 `all`·배정 팀 구성원만 보고, 인터페이스·트랩·이벤트는 장비를 따르며, 미매칭 트랩은 관리자만 본다 | — | 자동: 시드 센티널(sysContact·ifAlias·varbind)이 저장·API·로그에 없음(T-SEC-118a~c), 장비 문자열 XSS 시드 전 화면 순회·팀 가시성 매트릭스(T-SEC-120a~c) | M |

### G4. JENNIFER 수준 P0: 새 통지 채널·브라우저 알림·JDBC·액티브 상세 (ADR 초안 C-308~C-321, 2026-12-08)

구현 갈래가 시험을 넣어 다섯 요구 모두 Gate 1 단계(M)로 올렸고 `test/security/sec-gate1.tsv`에 행이 있다(보안 카탈로그 시험 T-SEC-93이 06의 Gate 1 행과 tsv를 대조하므로 함께 바꾼다, ADR-0011 C-308~C-321 갈래 결정).

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-125 | **새 채널 비밀값**(Teams·Telegram·SNMP trap·본문 템플릿 웹훅): (1) Teams·템플릿 웹훅 URL 전체, Telegram 봇 토큰, SNMP v2c 커뮤니티·v3 두 암호, 템플릿 웹훅의 '비밀' 헤더 값은 SEC-52와 같은 마스터 키 봉투(`notification_channels.config_enc`)로만 저장하고 API·화면은 마스킹 값만 준다. (2) 토큰이 URL 경로에 들어가는 Telegram 요청 URL은 로그·예외·전송 기록에 쓰지 않는다. (3) `secrets rekey`·`verify` 대상. (4) **목적지가 바뀌면 저장된 비밀값을 버린다**(ADR-0011 C-339 (4)): Telegram `api_base`, 템플릿 웹훅 URL(스킴·호스트·포트·경로·쿼리 중 하나라도), SNMP 대상 호스트·포트가 바뀌는 수정은 그 비밀값(봇 토큰, '비밀' 헤더 값, v2c 커뮤니티·v3 암호)을 요청에 다시 실어야 하고, 없으면 422 `invalid_request`(그 필드 `secret_required`, 헤더는 `secret_required:<이름>`). 탈취한 관리자 세션이 저장된 비밀값을 다른 서버로 보내지 못한다. URL 자체가 비밀인 Slack·Teams·일반 웹훅은 URL을 다시 넣어야 바뀌고, 서명 키는 전송되지 않으므로 유지 | 마스킹 `****` | 자동: PG 덤프·서버 로그·전송 기록·API 응답에 심은 비밀값 0(T-SEC-121·122), 목적지 변경 규칙(T-SV-730~733 `ChannelSettingsTest`, T-SV-734 `ChannelsApiIT` 실제 전송 대상), 화면의 다시 입력 안내(T-UI-650·651) | M |
| SEC-126 | **새 채널 목적지 검증**: (1) HTTP 종류는 SEC-51과 같은 검증을 저장·수정·시험·실제 전송 네 시점에, SNMP는 UDP 목적지에 같은 IP 규칙을 적용한다. 허용 대역은 공통 키 `argos.alert.allow-cidrs`(이전 웹훅 키는 별칭). (2) 목적지·헤더에 변수를 넣을 수 없다. (3) SNMP v3 기본 authPriv·SHA-256·AES-128, MD5·DES·noAuthNoPriv 거부, v2c·SHA-1은 경고와 함께 허용. (4) 서버는 SNMP를 보내기만 한다(이 채널 때문에 수신 포트를 열지 않는다) | 기본 거부 대역 유지 | 자동: 4종 × 금지 대역·리다이렉트·4지점(T-SEC-123), v3 거부·경고(T-SEC-124) | M |
| SEC-127 | **본문 템플릿**: (1) 문법은 `{{이름}}`·`{{이름\|N}}`뿐(로직 없음), 변수는 SEC-39 목록 + 정해진 추가 변수. (2) 값은 형식별로 이스케이프(JSON 문자열·form 퍼센트 인코딩·text 제어 문자 제거), JSON은 변수가 문자열 리터럴 안에만. (3) 저장 때 악성 견본 값으로 렌더해 형식·크기(≤ 16KiB)를 검사 | 8KiB 템플릿 | 자동: 이스케이프 벡터·주입 시도 422(T-SEC-125) | M |
| SEC-128 | **JDBC 자원 문제·액티브 상세의 개인정보**: (1) JDBC 자원 문제 데이터는 종류·개수·시간·sql_id·풀·DB 대상·획득 스택 프레임만, 바인드·원문 SQL 없음. (2) 액티브 스냅샷의 바인드는 `capture.sql-parameters` ≠ masked일 때만 실리고, 서버는 저장하지 않으며 WS·목록에서 빼고 단건 REST에서만 준다(`full`은 `pii.view` + 열람 감사). (3) 부분 프로파일은 운영자 이상 명령이고 결과는 봉투 암호화·30일·열람 감사 | 바인드 기본 masked | 자동: 시드 센티널 바인드가 WS·목록·로그에 0, 권한별 응답, 감사 행(T-SEC-126~128) | M |
| SEC-129 | **브라우저 알림·소리와 생존 판정**: (1) 데스크톱 알림은 텍스트만, 서비스 워커·push 구독·외부 push 중계·외부 오디오 에셋 없음, 사용자 앱 범위 밖 알림 없음. (2) 사용자 설정에 비밀 없음, 브라우저 저장소에 알림 내용 없음. (3) 인스턴스 생존 판정은 에이전트 세션 신호만 쓰고 서버가 앱 호스트로 탐침하지 않는다 | - | 자동: 네트워크 요청 감시 E2E(외부 0), 알림 본문 XSS 시드 텍스트 표시(T-SEC-129), 생존 판정 코드에 앱 호스트로 가는 연결·탐침 경로 없음(ArchUnit, T-SEC-130. 런타임 아웃바운드 연결 감시는 사람 확인) | M |

### G5. 토폴로지 지도·전산실 뷰 (ADR-0011 C-322, `docs/25`)

`docs/25` 6장의 세 요구다. VIEWS-SERVER 갈래가 서버 시험을 넣어 Gate 1 단계(M)로 두고 `test/security/sec-gate1.tsv`에 행이 있다. 화면 렌더링(SVG 텍스트 노드·XSS 시드 순회)은 VIEWS-UI 갈래가 같은 행에 시험 ID를 더한다.

| ID | 요구 | 기본값·수치 | 검증 | 단계 |
|---|---|---|---|---|
| SEC-131 | **사용자·장비 문자열은 데이터**: 지도·사이트·전산실·랙·구조물·항목의 이름·설명·라벨·메모와 LLDP·CDP 원격 이름·주소는 API가 받은 그대로 JSON 문자열로 주고 OpenAPI에 `x-argos-untrusted`를 단다. 화면은 텍스트로만 렌더한다(SVG는 `<text>`의 텍스트 노드, `innerHTML`·`dangerouslySetInnerHTML` 금지, H 절). 이름·라벨의 제어 문자는 저장 전에 거부(메모·설명은 줄바꿈·탭만 허용) | 이름 ≤ 64자(랙 32자), 라벨 ≤ 64자(구조물 32자), 메모·설명 ≤ 256자 | 자동: 마크업 시드 이름·LLDP 이름이 바이트 그대로, 스키마 표지, 제어 문자 400 `control_character`(T-SEC-131a·b). 화면 렌더링은 VIEWS-UI 시험 | M |
| SEC-132 | **가시성**(SEC-124 (3)을 따른다): 볼 수 없는 장비는 지도에서 빠지고 `hidden_devices` 개수만 준다(그 장비와의 링크도 빠지고 링크 상세는 404). 저장된 지도의 범위·배치에서도 그 장비 id를 빼고 개수만 주며, 그 사용자가 지도를 바꿔도 그 장비 항목은 남는다. 랙에서는 `hidden` 블록(U 위치만, 엔터티·라벨·메모·상태·지표 없음)이고 바꾸기·지우기는 모르는 id처럼 404, `locate`도 404다. 실장·CSV 가져오기는 볼 수 없는 엔터티를 `entity_not_found`로, 숨은 항목 자리의 갱신을 `hidden_item`으로 답한다. 상태 격자·위젯도 보이는 엔터티만 센다 | — | 자동: 팀이 다른 두 운영자, 시드 센티널이 상대의 지도·랙·격자·가져오기 응답에 0(T-SEC-132a~c) | M |
| SEC-133 | **권한·감사·상한**: 읽기는 VIEWER 이상, 쓰기는 OPERATOR·ADMIN(VIEWER 403). 모든 쓰기는 `TOPOLOGY_MAP_CHANGED`·`FACILITY_CHANGED`(대상 종류별, 바뀐 필드만 before/after)·`FACILITY_IMPORTED`(dry run 포함, 개수)로 감사하고, 거부된 쓰기는 행을 남기지 않는다. 상한과 검증은 서버가 강제하고 이미지 업로드 면은 없다 | 지도 ≤ 100·배치 ≤ 600·좌표 0~10,000, 사이트 ≤ 50·전산실 ≤ 200·랙 ≤ 2,000·항목 ≤ 20,000·랙당 120, CSV ≤ 2,000행·본문 1MB | 자동: VIEWER 쓰기 19개 403, 감사 행의 행위자·대상·바뀐 필드, 상한 400(T-SEC-133a~c) | M |
| SEC-134 | **DB 영역 여러 DB 조회의 가시성**(C-289를 따른다, ADR-0011 C-326, docs/26 2.5): 영역 현황(상태 띠·최근 변경·부하 상위)·실시간 세션(DB별 요약·근원 차단자·장기 실행·유휴 트랜잭션)·쿼리(평면·DB별·묶음, 합계·점유율·"기타" 행)·샘플(행·패싯·백분위)·DB 목록 영역 열, 그리고 변경·이벤트·하루 요약·기간 비교·권장은 DB 목록과 같은 가시성을 따른다. 볼 수 없는 DB는 행·개수·상태 띠·순위·합계·"기타" 행·패싯 어디에도 반영하지 않고, 필터로 지목해도 모르는 id와 같은 답(빈 결과)이다. 한 DB 조회(계획 변경·알림 띠·한 DB 분석 가산)는 숨김·없음 모두 404로 같다. 대상 DB 이름·SQL·사용자·앱·클라이언트 문자열은 받은 그대로 JSON 문자열(`x-argos-untrusted`)이고 화면은 텍스트로만 렌더한다(H 절) | 범위 ≤ 감시 DB 500개(이름순, `truncated`) | 자동: 관리자·모든 앱·팀 멤버·팀 없는 사용자 4주체의 실제 로그인 세션, 숨은 DB 센티널(이름·SQL·사용자·세션)이 응답에 0, 행·개수·합계가 보이는 DB만, 숨은 DB 지목 = 모르는 id(T-SEC-134a~d). 화면의 텍스트 렌더는 Vitest(T-UI-499·501) | M |
| SEC-135 | **네트워크 여러 장비 조회의 가시성**(SEC-124 (3)·PD-5를 따른다, ADR-0011 C-327, docs/26 3.1·3.2·3.3): 네트워크 현황(타일·문제 목록·문제 지도), 모든 장비의 인터페이스, 이벤트 흐름과 분당 개수·장비별 개수, 성능 순위·용량 예측, 장비 맥락, 영향 범위·미배치 패널·찾기는 호출자가 볼 수 있는 장비만 센다. 볼 수 없는 장비는 행·개수·순위·막대 어디에도 반영하지 않고, 필터로 이름을 대면 모르는 id와 같은 404다. 영향 범위의 숨은 노드는 개수(`hidden_affected`)만 준다. 출처 모를 트랩은 관리자에게만 | 이벤트 ≤ 1,000행·30일, 순위 ≤ 50행·31일, 인터페이스 ≤ 2,000행, 용량 예측 ≤ 500행 | 자동: 실제 로그인 세션 4주체(관리자·전체 앱·배정 팀·미배정 팀) × 루프백 스위치 3대, 현황·인터페이스·맥락·이벤트·개수·순위 11종·용량 예측 응답에 숨은 장비 이름·id 0, 숨은 장비 필터 404, 개수 = 보이는 줄(T-SEC-135a~c), 영향 범위·미배치·찾기(T-SEC-135i·u·s) | M |
| SEC-136 | **편집 도구 권한·상한·감사**(ADR-0011 C-327·C-328, docs/26 3.3·3.4·4장): 수동 링크·지도 주석·전산실 일괄 저장 API는 OPERATOR·ADMIN만 쓴다(VIEWER 403). 상한·검증은 서버가 강제하고 쓰기마다 감사 1행(일괄 저장은 저장 1번에 1행, 거부된 쓰기는 행 없음). 운영자 입력 텍스트(링크 설명·영역 이름·메모·라벨)는 받은 그대로 JSON 문자열(`x-argos-untrusted`)이고 화면은 텍스트로만 렌더한다(SEC-131). 숨은 엔터티를 가리키는 작업은 모르는 id와 같은 답(`entity_not_found`, 숨은 항목 바꾸기·지우기는 `gone`), 한쪽 끝이 숨은 수동 링크는 개수(`hidden_links`)만 | 방 일괄 작업 ≤ 500, 랙 일괄 ≤ 200, 수동 링크 ≤ 5,000·설명 ≤ 128자, 주석 종류마다 ≤ 50·메모 ≤ 256자·저장 64 KiB, 배치 CSV ≤ 2,000행(화면에서 읽어 초안에 넣고 저장은 일괄 API 상한을 따른다) | 자동: VIEWER 쓰기 6개 403·감사 행 없음, 상한 400, 행위자·대상(`manual_link`·`topology_map`·`facility_room`·`facility_rack`)·개수의 감사 행, 숨은 엔터티·항목이 모르는 id와 같은 오류 본문, 마크업 텍스트 바이트 그대로(T-SEC-136a~f). 화면의 텍스트 렌더는 Vitest | M |
| SEC-137 | **실시간 콘솔의 앱 범위**(ADR-0011 C-329 (4), SEC-124를 따른다): WebSocket `pulse` 구독은 앱 1~12개를 받고, 그중 하나라도 세션이 볼 수 없는 앱이면 구독 전체를 `forbidden`으로 거부한다(범위가 제한된 세션에는 모르는 id도 같은 답이라 있는 앱과 없는 앱을 구분할 수 없다. 모든 앱을 보는 세션의 모르는 id는 `invalid_params`). 구독 뒤 보이는 범위가 바뀌면 다음 푸시부터 그 앱을 뺀다. `GET /live/pulse`는 볼 수 없거나 모르는 앱이 하나라도 있으면 404, `GET /xlog/groups`도 앱 접근 규칙(404)을 따른다. VIEWER 이상, 이름 없이 id만 준다 | 앱 ≤ 12, 이력 ≤ 600초 | 자동: 앱 A로 제한된 VIEWER의 실제 로그인 세션, B만·A와 B·없는 id 구독 `forbidden`, B의 REST 404, A의 구독·REST 정상, 푸시에 B 없음(T-SEC-137a·b) | G2 |
| SEC-138 | **묶음 보기는 수집된 값만**(ADR-0011 C-331 (3), SEC-31·SEC-3A를 따른다): `GET /xlog/groups`의 `group_by=user`는 user_id 모드가 plain·hashed인 인스턴스가 있을 때만, `group_by=ip`는 IP 모드가 full인 인스턴스가 있을 때만 받고, 아니면 400 `group_by` `not_collected`. 묶는 행도 그 모드로 저장된 행뿐이라 마스킹된 주소·빈 user_id는 묶음 키가 되지 않고, hashed 값은 저장된 해시 그대로다(서버가 원문을 만들거나 되돌리지 않는다). 키는 받은 그대로 JSON 문자열(`x-argos-untrusted`) | 묶음 ≤ 200, 범위 ≤ 24시간, 10초 시간 제한 | 자동: 한 앱에 full·masked·off 인스턴스 3개, user 키 = plain 값과 해시 값, ip 키 = full 주소만, 수집 인스턴스 없는 앱 400 `not_collected`(T-SEC-138a·b) | G2 |
| SEC-139 | **메뉴 숨김은 표시일 뿐 권한이 아니다**(ADR-0011 C-332 (1)): `PUT /admin/ui/menu`는 ADMIN만(VIEWER·OPERATOR 403, CSRF 필요), 바꿀 때마다 `UI_MENU_CHANGED`(before/after) 감사, 거부된 요청은 행을 남기지 않는다. 숨긴 영역·화면의 API와 라우트는 그대로 열리고 권한은 역할·앱 범위로만 정한다. 전체 현황·관리 영역과 실시간 콘솔·전체 현황·관리 화면은 숨길 수 없다(관리자가 스스로 돌아갈 길을 잃지 않게) | id `^[a-z][a-z0-9-]{0,63}$`, 목록마다 ≤ 100 | 자동: VIEWER·OPERATOR·CSRF 없는 ADMIN 403과 감사 행 없음, ADMIN 변경의 감사 행(행위자·after), 숨긴 화면의 API 200(T-SEC-139a·b), 숨길 수 없는 이름 400(T-API-374) | G2 |
| SEC-140 | **Kafka 수집은 읽기만**(ADR-0011 C-335, docs/27 3.2): 서버의 Kafka 클라이언트는 `io.argos.server.integrations.embedded.kafka.client` 한 패키지에만 있고 Admin API의 조회(`describeCluster`·`listTopics`·`describeTopics`·`listOffsets`·`listGroups`·`listConsumerGroupOffsets`·`describeConsumerGroups`·`describeConfigs`)만 부른다. 레코드를 읽거나 쓰는 클라이언트(Consumer·Producer·ShareConsumer·Streams)를 만들거나 참조하지 않고, 오프셋·레코드·그룹·토픽·설정을 바꾸는 호출(`alterConsumerGroupOffsets`·`deleteRecords`·`deleteConsumerGroups` 등)을 쓰지 않는다. 연결 대상은 관리자가 등록한 bootstrap 서버(와 그 클러스터가 알려 주는 브로커)뿐 | 클러스터 ≤ 50, 토픽 2,000·그룹 500·파티션 50,000, 요청 10초, 클러스터당 동시 1 | 자동: ArchUnit 경계·레코드 클라이언트 없음·조회 호출만과 위반 픽스처(T-SV-630a·b), 가짜 Admin 단위 시험의 호출 목록(T-SV-610), 실제 브로커 종단에서 서버는 소비·생산하지 않고 시험만 함(T-SV-626) | G2 |
| SEC-141 | **AWS·Kafka 비밀의 평문 0**(ADR-0011 C-334·C-335): AWS 계정 비밀 키(`AWS_ACCOUNT_SECRET_KEY`)와 Kafka SASL 비밀번호(`KAFKA_PASSWORD`)는 `SecretField` 봉투(AAD = 테이블·열·행 id)로만 저장하고 API는 쓰기 전용(응답은 `password_set`·마스킹), 로그·진단 번들·감사 행·오류 상세에 평문이 없다. 목적지(bootstrap 서버·ARN)를 바꾸면 비밀을 다시 받는다. Kafka 클라이언트 로거는 WARN이고 JAAS 값은 Kafka 비밀번호 형식. AWS 호출은 docs/27 3.1.2의 읽기 전용 목록만(ArchUnit, AWS 갈래) | 비밀번호 ≤ 256자, 제어 문자 거부 | 자동(Kafka 몫): 응답·`password_enc` 열·감사 행·서버 로그에 센티널 0, 목적지 변경 시 400 `password`(T-SV-629), JAAS 인용·오류 상세가 클래스 이름만(T-SV-622b·d), `secrets rekey`·`verify`가 `KAFKA_PASSWORD`를 포함(AdminCliSecretsIT). AWS 몫: 응답·`aws_accounts.secret_enc` 열(`v1:` 봉투)·감사 행(키 id·external id·비밀 없음)·서버 로그·가짜 AWS 엔드포인트가 받은 요청에 비밀 0(T-SV-650, AwsAccountsApiIT·SdkAwsAccountGatewayIT), SDK 호출이 읽기 전용 목록(`describeInstances`·`describeInstanceStatus`·`listClustersV2`·`describeClusterV2`·`listNodes`·`listMetrics`·`getMetricData`·`getCallerIdentity`·`assumeRole`)뿐이고 쓰기 호출 위반 픽스처를 잡음(T-SV-652), `secrets rekey`·`verify`가 `AWS_ACCOUNT_SECRET_KEY`를 포함(AdminCliSecretsIT, SecretFieldTest) | G2 |
| SEC-142 | **호스트 에이전트 OTLP 수신의 인증·상한**(ADR-0011 C-336, docs/27 3.3.2): 수집 포트의 OTLP `MetricsService/Export`는 호스트 토큰(`argos_h_` + 43자, SHA-256 해시와 접두사만 저장, 관리자 발급, 만료·폐기는 앱 토큰과 같은 규칙, 폐기 ≤ 5초 반영)으로만 받는다. 토큰 없음·형식 오류·모르는 토큰·폐기·만료·앱 토큰은 모두 `UNAUTHENTICATED`와 같은 설명 문구(사유 코드는 앱 토큰과 같은 방식으로 트레일러에, 토큰 원문·접두사 없음). 크기(압축 해제 전후)와 요청당 데이터 포인트 수는 변환 전에 검사해 `RESOURCE_EXHAUSTED`, 호스트별 속도와 토큰당 호스트 수를 넘는 리소스의 점은 저장하지 않고 OTLP 부분 성공(`rejected_data_points`)으로 답한다(수집기가 재시도하지 않음). 토큰 원문은 발급 응답 1회만(no-store), 로그·감사·진단 번들에 없다. 발급·폐기·호스트 퇴역은 감사(`HOST_TOKEN_ISSUED`·`HOST_TOKEN_REVOKED`·`HOST_AGENT_RETIRED`). **C-339 보강**: (1) 인증 실패는 Java 수집기와 다른 OTLP 전용 주소 계수기에 센다. 알려진 토큰(폐기·만료)의 실패는 주소에 세지 않고 토큰마다 시간당 감사 `AGENT_AUTH_FAILED` 1행, 주소 차단 없음(토큰 교체·폐기가 같은 주소 뒤 Java 에이전트를 끊지 않는다). (2) 호스트는 처음 받아들인 보고의 토큰에 묶인다. 다른 토큰의 보고는 부분 성공 거부(`host_bound_to_other_token`, 감사 `HOST_AGENT_BINDING_REFUSED` 시간당 1행), 퇴역 호스트는 묶인 토큰으로만 돌아오고, 관리자 다시 묶기는 `HOST_AGENT_REBOUND`. 다른 엔터티가 가진 `ec2:<id>` 별칭으로 병합하지 않는다. 신뢰 경계는 토큰(팀·환경마다 토큰). (3) 토큰별 상한과 범용 메트릭 저장의 출처별 몫으로 한 호스트 탈취가 다른 팀의 수집·저장 공간을 밀어내지 못한다. (4) 호스트 토큰 기본 만료 365일, 무기한은 명시 선택, 만료 게이지에 포함. **C-340 보강**: OTLP `LogsService/Export`(호스트 로그)도 같은 인증·묶기·토큰당 호스트 상한을 쓰고, 요청 전체를 변환 전에 검사한다: 레코드 수와 한 버킷보다 큰 요청은 재시도 정보 없는 `RESOURCE_EXHAUSTED`(수집기가 버림), 토큰·호스트별 초당 줄·바이트 예산, 호스트당 요청 속도, 서버 로그 큐 여유는 `RESOURCE_EXHAUSTED` + `RetryInfo`(전부 아니면 전무, 수집기 디스크 큐에 남음). 로그는 호스트를 살아 있다고 표시하지 않는다(지표만) | 압축 해제 후 요청 ≤ `argos.collector.max-message-bytes`(4 MiB), 요청당 데이터 포인트 ≤ 20,000, 호스트당 10초 창 ≤ 50요청(초당 5 평균), 토큰당 호스트 ≤ 1,000, 토큰 이름 ≤ 64자. C-339: 토큰당 새 호스트 ≤ 60/분, 토큰당 점 ≤ `argos.host-agent.points-per-second`(20,000, 1분치 버킷), 라벨 값 ≤ 128자, 한 보고의 파일시스템·디스크·인터페이스 각 ≤ 64, 호스트당 `host_`·`nginx_` 시리즈 ≤ 500, 호스트 에이전트 시리즈 ≤ 메트릭 저장 전체 상한의 절반, 토큰 팀 ≤ 20, 만료 1~3650일. C-340: 요청당 로그 레코드 ≤ 10,000, 토큰당 초당 ≤ `argos.host-agent.log-lines-per-second`(20,000)줄·`log-bytes-per-second`(20 MB), 호스트당 초당 ≤ `log-lines-per-host-per-second`(5,000)줄·`log-bytes-per-host-per-second`(5 MB)(1분치 버킷), 호스트당 10초 창 ≤ 200요청 | 자동: 실서버 TLS 수집 포트에 토큰 없음·잘못된 형식·모르는·앱 토큰 거부와 저장 0(T-SEC-142a), 폐기 후 5초 안 거부·감사 행·목록에 원문과 해시 없음(T-SEC-142b), 20,001점·압축 해제 4 MiB 초과(gzip 폭탄) 요청 거부와 그 뒤 정상 수신(T-SEC-142c), 속도·토큰당 새 호스트·호스트 상한(T-SV-687a·b), 폐기 토큰 40회 보고에도 주소 차단 없음·같은 연결의 Java 에이전트 적재(T-SV-700), 모르는 토큰은 OTLP만 차단(T-SV-701), 묶기·다시 묶기·감사(T-SV-688b·704·705), 출처 몫(T-SV-713), 만료 기본값·게이지(T-SV-717), 단위(T-SV-702·703·706·707·710·711·712), 호스트 로그 상한·재시도 구분·이유별 계수(T-SV-769, 단위 T-SV-763·764) | G2 |
| SEC-143 | **프로세스 상세는 저장·로그하지 않는다**(ADR-0011 C-336, docs/27 3.3.3): 호스트 에이전트가 보내는 `process.command_line`·`process.command_args`·`process.owner`·`process.pid`·`process.executable.path`는 변환에서 버리고, 감시 목록 이름(운영자가 준 이름, 실행 파일 이름 정규식으로 합침)만 `process` 라벨이 된다. 감시 목록 밖 프로세스는 개수 합계(`host_processes`)에만 들어간다. 설치 스크립트가 만드는 설정은 명령줄 속성을 수집기에서부터 끈다. `--process`가 유닛에 주는 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`는 설치 출력(WARN 1줄)과 설치 문서에 경고한다(C-339 (5)). **C-340 보강(호스트 로그)**: 저널은 수집기에서 `MESSAGE`·`PRIORITY`·`SYSLOG_IDENTIFIER`·`_SYSTEMD_UNIT`만 남기고(명령줄·실행 경로·pid·uid는 호스트를 떠나지 않음) 서버도 그 넷만 읽는다. 호스트 로그 줄의 메시지·스택·속성 값은 C-280 서버 마스킹(비밀 키 값·Bearer·argos 토큰·이메일·카드·주민번호·전화·JWT, IPv4는 IP 모드)을 거친다. nginx 접근 줄의 remote user·질의 값·리퍼러 질의는 저장하지 않고, 클라이언트·XFF·업스트림 주소는 IP 모드(IPv6 마스킹은 앞 48비트). 파일 로그 옵션은 `CAP_DAC_READ_SEARCH`를 주므로 설치 출력(WARN 1줄)과 문서에 경고하고, 에이전트 토큰·상태 디렉터리·`/etc/shadow*`·`/etc/gshadow*`·`/proc`·`/sys`·`/dev`·`/run`은 읽지 않는다. 호스트 로그는 호스트 엔터티를 보는 사람에게만 보이고(팀), 개인정보 삭제는 속성 값까지 지운다. **C-343 보강(상위 프로세스·HTTP 검사)**: 상위 프로세스는 실행 파일 이름과 수치(수·CPU·RSS)만 `host_processes`(8일)에 두고 pid·부모 pid·명령줄·실행 경로·소유자는 서버가 읽지 않는다. HTTP 검사 URL은 저장하지 않는다: 에이전트가 `http.url`을 지우고 서버는 URL을 담은 `httpcheck.error` 메시지를 읽지 않는다 | 감시 프로세스 ≤ 50, 이름 ≤ 64자, 정규식 ≤ 256자(`$$`·`${` 금지) | 자동: 시드 센티널을 명령줄·인자·소유자·실행 경로에 넣은 OTLP 보고 뒤 PG 전 테이블·CH 문자열 열·서버 로그 grep 0(T-SEC-143a), 변환 단위 시험(T-SV-674), 능력 경고 줄(T-SV-722, 셸). C-340: 시드 센티널(이메일·비밀번호·Bearer·카드·remote user·질의·저널 `_CMDLINE`·클라이언트 주소)을 넣은 호스트 로그 뒤 CH 행·API 응답 0(T-SV-767), 저널 필드(T-SV-757), nginx 개인정보(T-SV-754·754a), 가시성(T-SV-768), 삭제 조건(T-SV-760), 로그 옵션 능력 경고·제외 경로(T-SV-750·752). C-343: 프로세스·검사 URL 센티널 뒤 PG 전 테이블·CH String 열·서버 로그 0(T-SV-826), 프로세스 이름 변환(T-SV-802), 검사 변환(T-SV-804) | G2 |
| SEC-145 | **원격 수집 설정 끝점은 호스트 토큰만, 설정은 수집 옵션만**(ADR-0011 C-342, docs/27 3.3.11): `GET /api/v1/host-agent/settings`·`POST /api/v1/host-agent/settings/status`는 호스트 토큰 Bearer로만 받고 세션 쿠키를 읽거나 쓰지 않는다(`Cache-Control: no-store`, `Set-Cookie` 없음). CSRF 면제는 Bearer 헤더가 있는 `POST .../settings/status` 한 경로뿐(16 7.6). 묶기·상한은 OTLP 수신(SEC-142, C-339)과 같다: 다른 토큰에 묶인 호스트 403·감사, 폐기·만료 토큰 401. 프로필은 원격 옵션 11종만 담는다: 서버 주소·토큰·CA·TLS·패키지·로컬 정책 같은 설치 옵션과 고정 거부 경로(비밀·커널·에이전트 자기 파일)와 로그 경로의 대괄호 식(`*[access_log]*`처럼 이름 검사는 통과하지만 거의 모든 파일에 맞는다)은 저장 전에 거부하고, 호스트는 자기 로컬 정책으로 다시 거른다(서버 계정이 탈취돼도 호스트의 전송 대상·권한·정책을 바꿀 수 없다). 프로필 변경·지정·호스트의 거부는 감사(거부는 호스트·버전당 시간당 1행). | 호스트·끝점당 10초 1회, 토큰당 초당 100, 주소당 인증 실패 분당 20, 새 호스트 토큰당 분당 60, 프로필 ≤ 64 KiB·300줄, 상태 보고 ≤ 8 KiB | 자동: 거부 옵션·경로(T-SV-771·773·783), CSRF 면제 범위(T-SV-790), 401·403·429·304·no-store·쿠키 없음·감사(T-SV-792~794, HostAgentSettingsIT) | G2 |
| SEC-146 | **호스트는 원격 설정을 실행하지 않고 자기 정책 안에서만 적용한다**(ADR-0011 C-342, docs/27 3.3.13, 16 5.9): 동기화 스크립트(`argos-host-agent-sync`)와 `install.sh`는 같은 라이브러리로 본문을 문자열로만 읽는다(`eval`·명령 치환·글로브 펼침 없음). 설치 옵션이 든 본문은 전체 거부, 로그 경로는 로컬 정책(root 소유 `/etc/argos-host-agent/policy`: 기능 스위치·로그 디렉터리·이름 패턴)과 고정 거부 목록, 원격 경로의 `[...]` 금지, 수집기 `exclude`로 거른다. `validate`·원자 교체·`SIGHUP` 뒤 상태 확인이 실패하면 이전 설정으로 돌린다. 토큰은 표준 입력으로만 curl에 넘기고 명령줄·로그·상태 파일에 두지 않는다. 동기화는 에이전트 사용자·능력 0으로 돈다. | 본문 ≤ 64 KiB·300줄·줄 1,024바이트, 로그 파일 ≤ 500, 백오프 60초~1시간, `Retry-After` 지킴 | 자동: 거부·정책·롤백·토큰 0(T-SV-860~864, T-SV-867·868, 컨테이너), 실제 수집기의 `.ssh` 제외·URL 제거(T-SV-871) | G2 |
| SEC-144 | **앱 없는 장애는 관련된 사람에게만**(ADR-0011 C-337, docs/27 3.4.4): 앱 없는 알림(`metric_query`·앱 없는 서버 규칙)이 선언하거나 붙은 장애는 모든 앱을 보는 사용자(관리자 포함)와 장애의 팀(알림을 받은 팀과 영향 엔터티를 맡은 팀) 구성원에게만 보인다. 그 밖의 사용자에게는 목록·`team=mine`·상세·타임라인·알림 목록 어디에도 없고 상세는 모르는 id와 같은 404다. 영향 엔터티 목록도 그 사용자가 볼 수 있는 엔터티만 준다(C-289). 그 장애에 붙은 앱 없는 알림은 그 팀 구성원이 진행 중 알림(`/overview/alerts`)·알림 이력(`/alerts/events`)·자동 증거에서 보고, operator 이상은 확인(ACK)한다(ADR-0011 C-339 (8)). 장애에 붙지 않은 앱 없는 알림·묵음 생성은 여전히 모든 앱 범위만 | — | 자동: 팀 구성원·팀 없는 사용자(앱 범위 listed)·관리자의 실제 로그인 세션, 구성원은 목록·상세·타임라인·알림을 보고 팀 없는 사용자는 404·목록에 없음(T-SV-603, ApplessIncidentIT), 영향 엔터티의 가시성 필터(T-SV-606), 팀·엔터티가 붙는 단위 시험(T-SV-600~602·608·609), 팀 operator의 ACK·viewer 403·팀 밖 404(T-SV-744, ApplessIncidentIT) | G2 |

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
| SEC-72 | **릴리스 서명·체크섬**: 모든 릴리스 자산에 SHA-256 체크섬과 서명(GPG 분리 서명 — 폐쇄망 검증용 공개키 게시 — 와 cosign keyless 병행). 이미지는 cosign 서명 + 다이제스트 고정. 설치 가이드에 검증 명령. 에어갭 번들에 체크섬·서명·공개키 지문 동봉. 오프라인 번들의 `argos-install.sh`는 `SHA256SUMS` 불일치면 새 호스트든 설치된 호스트든 아무것도 바꾸기 전에 종료 1(ADR-0011 C-339 (6)). 에이전트 jar 내려받기 안내는 HTTPS만, 서버가 밝힌 SHA-256(`GET /about`의 `agent_download`)으로 `sha256sum -c`와 `install.sh --jar-sha256`(불일치 종료 1, 무변경)으로 확인하고, UI 설치 안내는 평문 HTTP로 열렸으면 경고(C-339 (7)) | | 자동: 릴리스 워크플로 서명 생성, `deploy/verify-release.sh` 통과, 번들 변조 종료 1(T-SV-740 `install.test.sh`), 공개 SHA-256 = 내려받은 파일(T-SV-741·742), `--jar-sha256` 불일치 거부(T-SV-743 `agent-install.test.sh`), 설치 명령의 확인 줄(T-UI-652·653). 수동: 에어갭 설치 시 검증 | G2 |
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
