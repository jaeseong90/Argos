# Argos API 설계

| 항목 | 내용 |
|---|---|
| 문서 번호 | 14 |
| 문서 버전 | 0.1 (초안) |
| 작성일 | 2026-10-23 |
| 상태 | 설계 검토 중 |
| 만족시키는 요구 | F-S04, F-S05, F-S07, F-S08, F-S10, F-S18, F-S20, F-S22, F-S23, F-S26, F-S29, F-S30, F-S32, F-U01~F-U21(데이터 공급), D-03, D-06, D-07, D-18, D-20, N-07, N-24, N-25, O-R03, SEC-21, SEC-33, SEC-39~50, SEC-55, SEC-56, SEC-60, SEC-63, SEC-64 |
| 의존 문서 | 02 아키텍처(DSN-02-14·15·18·20, §4.3 테이블 목록, §7 횡단 규칙), 05 벤치마크 2장, 06 보안 요구 |
| 이 문서에 의존하는 문서 | 12 서버(구현), 13 저장소(인덱스·쿼리), 15 UI(라우트·클라이언트), 16 보안(세부), 18 테스트(계약 테스트) |

## 1. 범위와 원칙

이 문서는 서버가 브라우저(UI)와 운영 자동화(배포 파이프라인)에 제공하는 **REST API와 WebSocket 프로토콜**을 정한다. 에이전트↔서버 gRPC는 11 문서다.

| 원칙 | 의미 |
|---|---|
| UI가 쓰는 API가 곧 공개 API | 비공개 엔드포인트는 없다. UI는 생성된 클라이언트만 쓴다 |
| 추가만 허용 | `/api/v1` 응답 스키마는 필드 추가만 가능. 제거·의미 변경은 `/api/v2`(O-R03) |
| 모든 응답에 출처와 제한을 적는다 | `source`, `truncated`, `shown/total`, `sampling`을 봉투에 넣어 UI가 숨기지 않고 표시한다(D-06·D-07) |
| 앱 범위 조회는 `app` 필수, ID 단건·전체 현황·전 앱 알림은 예외 | DSN-14-07 |
| 수집 데이터는 신뢰할 수 없는 입력 | API는 이스케이프하지 않고 그대로 반환하며 스키마에 `x-argos-untrusted`로 표기, 렌더 측이 텍스트 노드로만 그린다(SEC-60) |
| 측정 가능한 상한 | 모든 목록·범위·문자열에 상한이 있고 초과는 400 또는 `truncated`로 표기 |

## 2. API 규약

### 2.1 기본 경로·버전 (DSN-14-01)

- 기본 경로 `/api/v1`. 모든 경로는 `/api/v1/...`이며 아래 표에서는 접두를 생략한다.
- 1.0 전(0.x)에는 호환성 약속이 없다. 1.0부터 `/api/v1`은 **필드 추가만** 허용한다. 필드 제거·타입 변경·의미 변경·필수 파라미터 추가는 breaking이며 `/api/v2`를 신설하고 `/api/v1`을 최소 2마이너 유지한다.
- 폐기 예정 엔드포인트는 응답 헤더 `Deprecation: true`, `Sunset: <RFC 1123 날짜>`, `Link: <문서 URL>; rel="deprecation"`을 붙인다.
- 서버 버전은 모든 응답에 `X-Argos-Server-Version: X.Y.Z` 헤더로 노출한다.

### 2.2 인증·CSRF (DSN-14-02, SEC-40~44)

| 항목 | 규칙 |
|---|---|
| 세션 | `argos_at`(액세스 15분), `argos_rt`(리프레시, 8시간 비활동·24시간 절대) 쿠키. 둘 다 `HttpOnly; Secure; SameSite=Strict`. `argos_at`은 `Path=/`(WebSocket `/ws`도 받아야 한다, C-107), `argos_rt`는 `Path=/api/v1/auth/refresh`·`Max-Age=86400`(C-106 (3)). `Secure`는 TLS 종단이 서버 앞에 있어도 유지(리버스 프록시 가이드) |
| CSRF | 더블 서브밋: `GET /auth/csrf`가 `argos_csrf` 쿠키(HttpOnly 아님, SameSite=Strict)를 내리고, 상태 변경 요청(POST·PUT·PATCH·DELETE)은 `X-Argos-CSRF` 헤더에 같은 값을 보낸다. 서버는 쿠키·헤더 일치 + `Origin`(또는 `Sec-Fetch-Site: same-origin`) 검사. 불일치는 403 `csrf_invalid` |
| 로그인 | `POST /auth/login` 성공 시 세션 식별자 재발급(세션 고정 방지). 실패 10회 → 423 `account_locked`(15분, 누진) |
| 리프레시 | `POST /auth/refresh`는 `argos_rt`를 회전한다. 구 리프레시 재사용 감지 → 그 사용자 모든 세션 폐기 + 401 `session_revoked` |
| 즉시 무효화 | 서버 측 `user_sessions` 레코드를 매 요청 확인(캐시 5초, 세션 폐기 이벤트가 그 캐시 항목을 즉시 비운다, C-106 (4)). 로그아웃·비밀번호 변경·역할 변경·강제 종료 시 다음 요청부터 401 |
| 토큰 인증(예외) | `POST /events`(배포 마커)만 `Authorization: Bearer argos_...`(앱 단위 에이전트 토큰)를 대안으로 허용한다. 토큰의 앱과 요청 `app`이 다르면 403. 그 외 모든 엔드포인트는 쿠키 세션만 |
| Actuator | `/actuator/health` 무인증(상세 숨김), `/actuator/prometheus`는 관리 포트에서 전용 베어러 토큰(`argos.metrics.token-file` 또는 `ARGOS_METRICS_TOKEN`) + IP 허용 목록(`argos.metrics.allow-cidrs`), 나머지 비활성(SEC-55) |

### 2.3 공통 쿼리 파라미터 (DSN-14-03)

| 파라미터 | 타입 | 기본 | 의미 |
|---|---|---|---|
| `app` | int(app_id) | 앱 범위 엔드포인트는 필수(경로 `/apps/{appId}`로도 표현) | 앱. 사용자의 앱 범위(C-276) 밖이면 404 `not_found`. 앱을 지정하지 않은 목록·전역 화면은 서버가 볼 수 있는 앱만 남긴다(개수·합계도) |
| `env` | string | 전체 | 환경 필터. 전체 현황·전 앱 알림에서 사용 |
| `from`, `to` | ISO-8601 UTC(ms 허용) | 필수(범위 엔드포인트) | 반개구간 `[from, to)`. `to`가 `from`보다 작거나 범위 상한 초과면 400 `range_invalid` |
| `kind` | `HTTP` \| `BATCH` \| `MESSAGE` \| `ALL` | `HTTP` | 트랜잭션 종류(D-20) |
| `instance` | int[] | 전체 | 인스턴스 필터(반복 가능) |
| `step` | duration(`10s`, `1m`, `5m`, `1h`) | 자동 | 시계열 버킷. 자동이면 버킷 수 ≤ 720이 되게 서버가 고른다 |
| `limit` | int | 엔드포인트별 | 상한을 넘으면 400 `limit_exceeded` |
| `cursor` | opaque string | 없음 | 키셋 페이지네이션. 응답 `meta.next_cursor` |
| `sort` | `field:asc|desc` | 엔드포인트별 | 허용 필드 밖은 400 |
| `format` | `json` \| `csv` | `json` | CSV는 `x-argos-csv: true`인 엔드포인트만 |
| `tz` | IANA | 없음 | CSV 시각 표기용. JSON은 항상 UTC |

### 2.4 시간 표현

- 요청·응답 모두 ISO-8601 UTC(`2026-10-23T01:02:03.456Z`). 서버는 KST 등 지역 시간을 받지 않는다.
- 시계열 버킷의 `ts`는 버킷 시작. 분 롤업은 분 시작, 시간 롤업은 시 시작.
- 트랜잭션 `ts`는 시작 시각, `elapsed_ms`는 정수 ms. 응답시간 µs 내부 값은 노출하지 않는다.

### 2.5 응답 봉투 (DSN-14-04)

```json
{
  "data": { },
  "meta": {
    "request_id": "01J...",
    "generated_at": "2026-10-23T01:02:03.456Z",
    "from": "2026-10-23T00:00:00Z", "to": "2026-10-23T01:00:00Z",
    "source": "raw",
    "truncated": false,
    "shown": 100000, "total": 143210,
    "sampling": { "applied": true, "rule": "error OR slow OR cityHash64(tx_id) % 2 = 0" },
    "next_cursor": null,
    "retention_exceeded": false
  }
}
```

| 필드 | 규칙 |
|---|---|
| `source` | `raw` \| `1m` \| `1h` \| `mixed`(원본+롤업 병합). 시계열·통계 엔드포인트 필수 |
| `truncated` | 행 제한에 걸려 잘렸으면 true. UI는 "더 좁은 범위" 안내 |
| `shown/total` | XLog·검색에서 표시 수와 전체 수. `total`은 `count()` 선조회 값 |
| `sampling` | XLog 10만 점 초과 서버 샘플링(A-5) 적용 여부와 규칙 문자열 |
| `retention_exceeded` | 범위 일부가 원본 보존(30일) 밖이면 true. UI "원본 보존 기간 경과" 표시(D-03) |
| `since` | 메모리 이력을 주는 응답의 첫 데이터 시각(ISO-8601 UTC). 지금은 `GET /live/pulse`(4.29)만 싣고, 서버가 첫 창을 닫기 전에는 없다. 서버 기동 뒤 그 시각보다 이른 이력은 없다는 뜻이다(가산, ADR-0011 C-329 (4)) |
| 목록 응답 | `data`는 배열, `meta.next_cursor`로 이어 받는다 |

### 2.6 에러 스키마·상태 코드 (DSN-14-05)

```json
{ "error": { "code": "range_invalid", "message": "to must be after from", "details": [ { "field": "to", "reason": "before_from" } ], "request_id": "01J..." } }
```

| 상태 | 사용 | 대표 코드 |
|---|---|---|
| 400 | 파라미터 검증 실패 | `range_invalid`, `limit_exceeded`, `filter_invalid`, `unsupported_sort`, `payload_too_large`, `enroll_kind_mismatch`(등록 코드 종류가 부트스트랩과 다름, C-346) |
| 401 | 미인증·세션 만료·폐기 | `unauthenticated`, `session_expired`, `session_revoked`, `enroll_code_invalid`(`POST /enroll`의 코드: detail `code` unknown·expired·exhausted·revoked, C-346) |
| 403 | 권한 부족·CSRF·객체 소유 | `forbidden`(앱 범위 `listed` 사용자가 앱 없는 전역 객체를 다루면 detail `app_access: all_required`, C-276), `csrf_invalid`, `not_owner`, `pii_view_required` |
| 404 | 없음 | `not_found`(존재 여부를 권한으로 숨겨야 하면 403 대신 404. 앱 단위 권한(C-276)으로 볼 수 없는 앱과 그 앱의 인스턴스·트랜잭션·규칙·이벤트·리포트도 존재하지 않는 것과 같은 404) |
| 409 | 상태 충돌 | `already_exists`, `invalid_state`(예: 이미 ACK), `instance_offline`(명령 대상에 세션 없음), `secret_unavailable`(마스터 키 없음·암호기 없음, C-226·C-231 (3)), `token_limit`(앱의 활성 에이전트 토큰 5개, Java 등록 코드, C-346), `version_conflict`(낙관적 잠금: 요청의 `version`이 읽은 뒤 바뀜, detail `version: stale`. 다시 읽고 고쳐 보낸다. 토폴로지 지도·전산실 객체, ADR-0011 C-322) |
| 422 | 의미 검증 실패 | `webhook_destination_blocked`, `password_policy`, `template_variable_forbidden`, `remote_key_not_allowed`, `cost_limit`(AWS 계정 연결의 월 CloudWatch 추정이 상한 초과, C-334) |
| 423 | 계정 잠금 | `account_locked` |
| 429 | 레이트 리밋 | `rate_limited` + `Retry-After` |
| 500 | 서버 오류 | `internal`(메시지 고정, 상세 없음) |
| 503 | 저장소 불가·시작 중 | `storage_unavailable`, `starting` |
| 504 | 쿼리 타임아웃 | `query_timeout`(UI "범위를 좁히세요") |

에러 본문에 스택·내부 경로·SQL·호스트명을 넣지 않는다. 모든 에러는 `request_id`를 포함하고 서버 로그와 대조된다. ClickHouse 조회 문은 `query_id = <request_id>-<n>`(내부 probe는 `internal-` 접두)으로 API 요청과 상관하며 `system.query_log`에서 찾는다. `log_comment`는 쓰지 않는다(C-174).

### 2.7 레이트 리밋 (DSN-14-14, SEC-56)

| 버킷 | 한도 | 키 |
|---|---|---|
| 로그인·리프레시·설정 토큰 | 분당 20 | IP |
| 일반 API | 초당 50 | 사용자 |
| 무거운 조회(HEAVY, 14 §2.7 ∪ 16 §7.13, ADR-0010 C-176 (2)): 전역 검색 `GET /search`(ID 조회·텍스트 검색), 트랜잭션 검색 `POST /apps/{appId}/transactions/search`(JSON·CSV), 단건 내보내기 `GET /transactions/{txId}/export`, CSV 내보내기(`format=csv`의 서비스·SQL·외부 호출·에러 그룹 통계와 인스턴스 비교, `GET /admin/audit/export`), 트레이스 `window=30d`, 알림 규칙 미리보기 `POST /alerts/rules/preview`, 채널 테스트 전송 `POST /alerts/channels/{id}/test` | 분당 10 | 사용자 |
| 개인정보 삭제 API(`POST /admin/privacy/deletions`) | 시간당 5 | 사용자(16 §7.13, HEAVY와 별도 버킷) |
| 명령 요청 | 분당 10, 인스턴스당 동시 1건 | 인스턴스(SEC-24). 사용자 구분 없음(인스턴스당 동시 1건이 더 엄격, C-231 (3)) |
| WebSocket 구독 | 토큰 버킷 용량 20, 초당 1 보충(`subscribe`만 차감, `unsubscribe`·`ping`은 차감 없음) | 연결(C-213 (3)) |

응답 헤더 `X-RateLimit-Limit`, `X-RateLimit-Remaining`, 초과 시 429 + `Retry-After`(초).

### 2.8 OpenAPI 확장 (DSN-14-10)

| 확장 | 값 | 의미 |
|---|---|---|
| `x-argos-role` | `public` \| `viewer` \| `operator` \| `admin` | 최소 역할. 상위 역할 포함. **모든 operation 필수**(린트) |
| `x-argos-audit` | 16 §11.1 카탈로그 이벤트 이름(예: `TOKEN_ISSUED`), 여러 개면 쉼표로 결합, 감사하지 않는 상태 변경 operation은 `none` | 감사 로그 이벤트 카탈로그(SEC-80)와 1:1(C-106 (7), C-132 (3)). 상태 변경·민감 열람 operation 필수 |
| `x-argos-pii` | `view` | 바인드 파라미터 `full`·환경 덤프 등 추가 권한 `pii.view` 필요 |
| `x-argos-untrusted` | true(스키마 속성) | 수집 유래 문자열. 클라이언트는 텍스트로만 렌더 |
| `x-argos-csv` | true | `format=csv` 지원 |
| `x-argos-limits` | `{ range_max, rows_max, timeout_s }` | 엔드포인트 상한. UI 안내문 생성에 사용 |
| `x-argos-source` | 테이블 목록 | 조회 소스(문서화 목적) |

### 2.9 호환성 diff 린트

- 스펙은 코드에서 생성해 `docs/api/openapi.yaml`로 커밋한다(8장, C-28·C-151·C-193 (1)).
- CI: `oasdiff breaking <main> <PR>`이 breaking을 보고하면 PR에 `breaking-change` 라벨이 없을 때 실패. 라벨이 있으면 CHANGELOG `Changed`·업그레이드 가이드 항목 존재를 확인한다.
- 린트 규칙은 Spectral이 아니라 `check`에 들어가는 JUnit 계약 테스트(`:server:contractTest`)로 구현한다(Java만 빌드할 때도 돈다, 0.x에 Spectral 미도입, C-151): `x-argos-role` 누락 실패, 상태 변경 operation의 `x-argos-audit` 누락 실패(값은 카탈로그 이름의 쉼표 결합 또는 `none`), 2xx 응답 스키마 누락 실패, `operationId`는 `<resource>_<verb>`(예: `transactions_search`), 수집 유래 문자열 속성의 `x-argos-untrusted` 누락 실패, 64비트 키 속성·파라미터가 `type: string`·`pattern: '^[0-9]{1,20}$'`이 아니면 실패(C-175 (2)). 2xx 응답 콘텐츠는 `application/json`·`text/csv`만이고, 예외는 명시 목록의 바이너리 내려받기뿐이다: `GET /heap-dumps/{commandId}/download`의 `application/gzip`(C-282 (3), `OpenApiLint.BINARY_DOWNLOADS`).
- `/admin/audit`에 DELETE·PUT·PATCH operation이 있으면 실패(SEC-82).

### 2.10 신뢰할 수 없는 문자열 (DSN-14-13)

수집 유래 문자열(서비스 이름, URL, SQL, 파라미터, 예외, 스택, 헤더, user_id, 인스턴스·호스트·스레드 이름, 사전 문자열, 명령 결과 본문)은 **API에서 이스케이프하지 않는다**(이중 이스케이프 방지). 대신 ① 스키마에 `x-argos-untrusted: true`, ② 길이 상한(이름류 2KB, SQL 64KB, 명령 결과 1MB)을 적용하고 초과는 `…[truncated]` 접미 + `truncated: true`, ③ 제어 문자(U+0000~U+001F, 탭·개행 제외)는 U+FFFD로 치환한다. 렌더 규칙은 15 문서·SEC-60.

## 3. 소스 선택·시간 범위 규칙 (DSN-14-06)

| 범위 길이 | 소스 | 비고 |
|---|---|---|
| ≤ 6시간 | 원본(`xlog`, `metric`, `*_stat_raw`) | 버킷 10초~1분 |
| ≤ 7일 | `*_1m` | 버킷 1분~1시간 |
| > 7일 | `*_1h` | 버킷 1시간~1일. 최대 1년 |

- **마지막 2분은 항상 원본**에서 계산해 롤업과 병합한다(늦은 도착 보정). 병합 응답은 `source: mixed`.
- **분 경계(D-03)**: 롤업을 쓰는 요청에서 `from`·`to`가 분 경계가 아니면 양 끝의 부분 분을 원본에서 계산해 더한다. 원본이 보존 밖이면 그 부분은 롤업 분 전체로 대체하고 `retention_exceeded: true`.
- 실시간 UI는 자동 갱신 시 최근 5분을 다시 조회한다(D-03). API는 `from`을 5분 전으로 잡은 요청을 캐시하지 않는다.
- 소스 선택은 `source` 파라미터로 강제할 수 없다(일관성). 단, 테스트·정합 검사용으로 `admin` 역할만 `X-Argos-Debug-Source` 헤더를 쓸 수 있다(값 `raw`\|`1m`\|`1h`, 다른 역할은 무시). 강제한 수준은 범위 전체를 그 수준에서 읽고, 범위가 그 수준 경계에 맞지 않으면 400 `range_invalid`(`not_aligned`), 보존 규칙은 적용하지 않는다. 인스턴스 축 조회(대시보드 `instance[]`·`exclude_instance[]`)는 `instance_stat_1m/1h`를 쓴다(C-212 (1)). 시간 롤업이 없는 계열(`error_stat_1m`)은 7일을 넘어도 `*_1m`에 머문다.
- 범위 상한·행 제한·타임아웃은 4장 각 표의 "제한" 열. ClickHouse 쿼리는 `argos_reader`로 `max_execution_time=10`, `max_rows_to_read`, `max_result_rows`를 전달한다. 초과는 504 `query_timeout` 또는 `truncated`.

캐시: 모든 API 응답은 소스와 무관하게 `Cache-Control: no-store`다(SEC-45, 롤업 응답 캐시 예외 없음, C-106 (9)). 예외는 UI 정적 자산뿐이다: 해시 파일명 `/assets/**`는 `Cache-Control: public, max-age=31536000, immutable`, nonce를 주입하는 `index.html`은 `no-store`(C-190).

## 4. 엔드포인트

표 열: 메서드·경로 | 역할 | 주요 파라미터 | 응답 요지 | 소스 | 제한. 역할은 최소 역할. `(A)`는 `x-argos-audit` 대상.

### 4.1 인증·부트스트랩

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /setup/status` | public | - | `{ needs_setup, server_version, demo_mode }` | 관리자 존재 시 `needs_setup: false`. `demo_mode`는 데모 모드(`argos.demo.enabled`, Compose 데모 프로파일) 여부로, UI가 로그인 전 화면부터 데모 배너를 띄운다(C-243 (2)(4)) |
| `POST /setup/admin` (A) | public + 설정 토큰 | `{ setup_token, username, password, ip_mode: full\|masked\|off }`(토큰은 본문 또는 `X-Argos-Setup-Token` 헤더) | 201 `{ user }` + 로그인 세션 | 토큰 30분·1회. 토큰 없음·틀림·만료·재사용은 모두 403 `forbidden`(관리자를 만든 토큰의 재사용은 관리자 존재 판정보다 먼저 403), 그 밖에 관리자 존재 시 404(C-106 (1)). SEC-47·SEC-31 |
| `GET /auth/csrf` | public | - | `{ csrf_token }` + `argos_csrf` 쿠키 | |
| `POST /auth/login` (A) | public | `{ username, password }` | `{ user, roles, must_change_password, session_expires_at }` + 쿠키 | 423 잠금, 분당 20/IP |
| `POST /auth/refresh` | public(쿠키) | - | `{ session_expires_at }` + 쿠키 회전 | 재사용 감지 → 401 `session_revoked` |
| `POST /auth/logout` (A) | viewer | - | 204 + 쿠키 삭제 | 세션 레코드 폐기, WS 1초 내 종료 |
| `GET /auth/me` | viewer | - | `{ user, roles, permissions: ["pii.view"?], session_expires_at, kiosk_allowed, app_access: { scope: all\|listed, apps: int[], groups: string[] } }` | `app_access`는 자기 앱 범위(C-276, 계정 메뉴 표시용). 그룹 이름은 `x-argos-untrusted` |
| `PUT /auth/password` (A) | viewer | `{ current, new }` | 204 | SEC-48 정책, 성공 시 다른 세션 폐기 |
| `GET /auth/me/preferences` | viewer | - | `{ alert_sound: { enabled, min_severity: warn\|critical, repeat_s: 0\|30\|60\|300, volume: 0~100, resolved_chime }, desktop_notify: { enabled, min_severity }, alert_scope: all_visible\|my_teams, network_device_views: [{ name, query }], updated_at }`(저장 안 했으면 기본값: 소리 꺼짐·데스크톱 꺼짐·`critical`·반복 60초·볼륨 70·`all_visible`·보기 없음) | JENNIFER P0(C-313). 12 §5.14.3. `network_device_views`는 네트워크 장비 목록의 저장한 보기(C-327, §4.27) |
| `PUT /auth/me/preferences` (A: `none`) | viewer | 위 객체 일부(없는 키는 그대로, `network_device_views`는 목록 전체 교체) | 200 위 객체 | 모르는 키 400 `<key>: unknown_field`, 범위 밖 400, 보기 11개 이상 `too_many`·이름 중복 `duplicate`·이름 1~40자(제어 문자 없음)·질의 ≤ 300자(앞 `?`는 뗌) 아니면 `invalid`. 본문 ≤ 4KiB. 키오스크 세션도 자기 사용자 설정을 쓴다 |

### 4.2 전체 현황 (F-U17)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /overview` | viewer | `env`, `group`, `kind`, `team?`(조직 id\|`mine`, C-284 (3)) | `data.apps[]`: `{ app_id, name, env, group, status(UP\|WARN\|BUSY\|STALE\|DOWN 최악 기준: DOWN > STALE > BUSY > WARN > UP. BUSY는 C-320 가산, `instances.up`은 UP·WARN만 센다), instances: {up,total}, tps, p95_ms, error_rate, active, batch_running, firing: {critical, warn}, last_deploy: {ts, version}, sparkline: {ts[], tps[], p95[], err[]}(1시간·60점) }`, `data.alerts_firing_total`, `data.server: { ingest_lag_s, disk_usage_ratio, channel_failures_24h, sessions, cert_expiry_days }` | `app_stat_1m`(최근 1h), 세션 레지스트리, 알림 상태, 자기 메트릭 | 앱 500개. 5초 캐시 |
| `GET /overview/alerts` | viewer | `env`, `severity`, `state`, `team?`(조직 id\|`mine`, C-284 (3)) | 전 앱 FIRING·ACKED 목록(4.13 이벤트 스키마) | PostgreSQL | 1,000행. `team`이 있으면 그 조직 앱의 알림만(서버 자기 알림 제외). 모든 앱을 보지 않는 사용자에게는 자기 팀(또는 `team`)의 앱 없는 장애에 붙은 앱 없는 알림도 준다(ADR-0011 C-339 (8)) |

### 4.3 앱·인스턴스

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /apps` | viewer | `env`, `group`, `q`, `team?`(조직 id\|`mine`, C-284 (3)) | `[{ app_id, name, env, group, instances_total, instances_up, registration_policy, recommended_rules_applied, last_seen_at, apdex_t_ms, tokens_active }]` | 500. `tokens_active`는 쓸 수 있는 토큰 수(active + 유예 중 rotating, 개수만, C-241 (1)) |
| `POST /apps` (A) | admin | `{ name, env, group?, apdex_t_ms?=500, registration_policy?: auto\|approval }` | 201 | (name, env) 중복 409 |
| `GET /apps/{appId}` | viewer | - | 앱 + 설정 요약 | |
| `PATCH /apps/{appId}` (A) | admin | `{ group?, apdex_t_ms?, registration_policy?, app_packages?[] }` | 200 | Apdex T 변경은 이후부터(D-17), 이벤트 마커 생성 |
| `DELETE /apps/{appId}` (A) | admin | `?confirm=<name>` | 202 `{ app_id, tokens_revoked, sessions_closed, rules_deleted }` | 토큰 폐기·세션 5초 내 종료·규칙 삭제·인스턴스 보관·데이터는 TTL. 이름 확인 필수. soft delete(`apps.deleted_at`, 이름 뒤 `#deleted-<id>`로 같은 이름 재등록 가능, 감사 로그의 옛 이름 유지, C-231 (5)) |
| `PUT /apps/{appId}/services/{serviceId}/apdex` (A) · `DELETE` (A) | admin | `{ apdex_t_ms }`(1~65535) | 200 | 서비스 Apdex T 오버라이드(D-17). 이후 수신분부터, 이벤트 마커 생성, 과거는 `argos-admin apdex reapply`. 앱당 1,000개 초과 409 `invalid_state`. DELETE는 앱 T로 복귀(C-220 (1)·C-231 (6)) |
| `GET /apps/{appId}/instances` | viewer | `state`, `archived=false` | `[{ instance_id, name, host, pid, state, agent_version, compat: ok\|old\|unsupported, config_hash, config_drift, last_heartbeat_at, clock_skew_ms, drops_24h, modules_disabled[], ip_mode, virtual_threads, cgroup, started_at, version, state_cause?, state_since?, liveness? }]`. `state` = `UP\|WARN\|BUSY\|STALE\|DOWN`(STALE의 화면 이름은 '다운 의심', BUSY는 가산). 가산(C-320): `state_cause`(`stream_closed\|heartbeat_missed\|gc_pressure\|stall\|command\|busy_timeout\|no_reconnect_after_restart\|agent_bye`, UP·WARN이면 없음), `state_since`(현재 상태 진입 시각), `liveness: { gc_pause_max_ms_10m, heap_after_gc_pct, stall_max_ms_10m, heartbeat_interval_s }`(모르면 null) | 1,000 |
| `GET /instances/{instanceId}` | viewer | - | 인스턴스 메타 전체(05 문서 2.7 상단 항목) | |
| `POST /instances/{instanceId}/archive` (A) | operator | - | 204 | |
| `DELETE /instances/{instanceId}` (A) | admin | - | 204 | 보관 상태만 삭제 가능 |
| `GET /instances/{instanceId}/effective-config` | operator | - | `[{ key, value(마스킹), source: file\|env\|server, remote_allowed }]` | 토큰·비밀값은 `****` |

### 4.4 대시보드 (F-U01, F-U19, F-U20)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /apps/{appId}/dashboard` | viewer | `from`, `to`, `kind`, `step?`, `baseline?: 1d\|7d`, `instance[]`, `exclude_instance[]`(≤ 100, `instance`와 같은 id면 400) | `data.tiles: { tps, avg_ms, p95_ms, p99_ms, error_rate, active, count, delta: {basis: prev\|7d, tps, avg_ms, p95_ms, p99_ms, error_rate, active} }`, `data.series: { ts[], count[], tps[], avg_ms[], p95_ms[], p99_ms[], error_rate[], active[], heap_used[], heap_max[], gc_pause_ms[], cpu[], system_cpu[], tomcat_busy_ratio[], pool_usage_ratio: {pool: []}, ext_time_ms[], ext_errors[] }`, `data.baseline?: 같은 구조(offset 적용)`, `data.instances[]`(타일), `data.firing[]`, `data.collection: { agent_drops, server_drops, server_drops_quota, ingest_lag_s, clock_skew_instances, excluded, late, batch_running }`, `data.events[]`(4.12 스키마), `data.outages[]: [{from, to, reason}]`(D-18) | `app_stat_*`(`instance[]`·`exclude_instance[]`가 있으면 `instance_stat_1m/1h`), `metric*`, 세션·알림·이벤트 | 범위 ≤ 1년, 버킷 ≤ 720. 증감: tps·avg_ms·p95_ms·p99_ms는 비교 구간 같은 타일 대비 상대값, error_rate는 절대 차, active는 비교 구간 `series.active` 평균 대비 상대값. `series.cpu`·`system_cpu`는 버킷별 인스턴스 평균의 평균(C-212 (1)·C-220 (5)). `series.active`는 서버가 액티브 스냅샷마다 기록하는 인스턴스별 게이지 `argos_active_transactions`(metric 경로)의 버킷 평균을 인스턴스 합한 값이고, 스냅샷 없는 버킷은 null(C-178 (1)) |
| `GET /apps/{appId}/instances/compare` | viewer | `from`, `to`, `kind` | `[{ instance_id, name, state, tps, p95_ms, error_rate, active, heap_ratio, cpu, pool_usage_ratio, uptime_s, outlier: { p95, error_rate, cpu } }]`. `outlier`는 leave-one-out 2σ: 인스턴스 i마다 나머지 인스턴스 값의 평균 μ₋ᵢ와 표본 표준편차 σ₋ᵢ를 구해, 값이 있는 인스턴스가 3개 이상이고 abs(xᵢ − μ₋ᵢ) > 2 × max(σ₋ᵢ, 0.05 × abs(μ₋ᵢ))이면 true, 값이 있는 인스턴스가 2개 이하면 항상 false, 값이 없으면 null(C-177) | `instance_stat_1m/1h`(C-212 (1)), `metric*` | |

### 4.5 XLog (F-U02)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /apps/{appId}/xlog` | viewer | `from`, `to`, `kind`, `service[]`, `instance[]`, `error?`, `min_ms?`, `max_ms?`, `limit≤100000`, `color_by?: status\|instance\|service`, `fields?`(쉼표 목록 또는 반복, ≤ 6: `sql_time_ms`·`ext_time_ms`·`cpu_time_ms`·`dbc_wait_ms`·`sql_count`·`ext_count`, 대소문자 무시, 모르는 이름은 400 `unsupported_value`, ADR-0011 C-331 (2)) | **컬럼형 JSON**: `data: { tx_id: string[](u64 문자열), ts: number[](epoch ms), elapsed_ms: number[], status: number[](0 정상 1 지연 2 에러), instance_id: number[], service_id: string[](u64 문자열), kind: number[] }` + `fields`로 고른 열만 같은 이름의 `number[]`(`tx_id`와 같은 순서, `cpu_time_ms`는 µs를 ms로 내림, 측정 안 됨(가상 스레드 등) −1), `data.dictionary: { service: {id: name}, instance: {id: name} }`, `meta.shown/total/sampling`, `meta.slow_threshold_ms`, `meta.outages[]` | `xlog` | 범위 ≤ 24h. 10만 점 초과 시 A-5 샘플링(결정적). 응답 gzip. 2초(N-07) |
| `POST /apps/{appId}/xlog/summary` | viewer | `{ from, to, min_ms, max_ms, kind, service[], instance[], error?, jdbc_issue?, y?, y_min?, y_max? }`(드래그 영역. `y`·`y_min`·`y_max`는 `GET .../xlog/groups`와 같은 뜻·검증으로 `elapsed_ms`가 아닌 관점의 사각형을 건다: `y` 기본 `elapsed_ms` 또는 `fields`의 6열, `y_min` 기본 0이라 측정 안 된 CPU −1은 빠지고 음수는 400 `y_min` `out_of_range`, 모르는 `y`는 400 `invalid_request` `y` `unsupported_value`, `y_max < y_min`은 400 `filter_invalid` `below_y_min`. `min_ms`·`max_ms`는 계속 `elapsed_ms`를 묶는다. ADR-0011 C-331 (6)) | `{ count, by_service: [{service_id, name, count, avg_ms, max_ms, errors}](상위 10), by_instance[], by_error_class[], by_status[], p50_ms, p95_ms, percentiles_estimated }`. `p50_ms`·`p95_ms`는 영역의 `elapsed_ms` 최근접 순위(정렬한 값의 `ceil(p·n)`번째, 건수 0이면 null), 200만 건 초과는 t-digest 추정으로 `percentiles_estimated: true`(ADR-0010 C-270) | `xlog` | 범위 ≤ 24h, 1초 |
| `GET /apps/{appId}/xlog/groups` | viewer | `from`, `to`, `group_by: service\|instance\|user\|ip\|trace\|error\|status`(필수), `kind`, `service[]`, `instance[]`, `error?`, `jdbc_issue?`, `min_ms?`, `max_ms?`, `y?`(기본 `elapsed_ms`, 또는 `fields`의 6열), `y_min?`(기본 0: 측정 안 된 CPU −1은 빠진다), `y_max?`, `limit?`(1~200, 기본 50) | `{ groups: [{ key(untrusted), label?(서비스·인스턴스·예외 클래스 이름, untrusted), count, errors, avg_ms, max_ms, sum_ms }](count 내림차순), total(묶음 수), truncated }`. `key`: service·error는 부호 없는 10진 키(클래스 없는 실패는 `"0"`, error는 실패 트랜잭션만), instance는 id, user는 저장된 값 그대로(plain 또는 에이전트 해시), ip는 IPv4 점 표기(IP 모드 full인 행만), trace는 소문자 16진(trace 없는 행 제외), status는 HTTP 상태(BATCH 0 성공·1 실패) | `xlog` + PG `dictionary`·`instances` | XLog 드래그 영역의 묶음 보기(ADR-0011 C-331 (3)). 범위 ≤ 24h, 10초. user·ip는 그 앱에 user_id 모드 plain·hashed(ip는 full) 인스턴스가 있을 때만, 아니면 400 `group_by` `not_collected`(SEC-138). `meta.truncated` = `truncated` |

부호 없는 64비트 키(`tx_id`와 xxh3_64 사전 키 `service_id`·`sql_id`·`host_id`·`db_id`·에러 그룹 키 등)는 REST·WS·CSV·URL 모두 부호 없는 10진 문자열이다(OpenAPI `type: string`, `pattern: '^[0-9]{1,20}$'`). 2^53 안쪽 정수 키(`app_id`·`instance_id` 등)는 number다. UI는 64비트 키를 불투명 문자열로 다루고 `Number()`로 바꾸지 않는다(C-175 (1)).

`format=binary`(application/x-argos-xlog, 32바이트 고정 레코드)는 1.x 예약. 1.0은 컬럼형 JSON + gzip으로 N-07을 만족한다(PoC P-5에서 10만 점 전송·파싱 시간 측정).

### 4.6 트랜잭션 검색·상세 (F-U02, F-U14)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `POST /apps/{appId}/transactions/search` | viewer | `{ from, to, kind, filters: { service_id[], instance_id[], http_status[], error?, error_class_id[], error_group_id?, min_ms, max_ms, remote_ip?(모드 masked면 /24), user_id?, request_id?, sql_id?(SQL 포함, A-10), version_id[], has_profile?, trace_id?, jdbc_issue?, y?, y_min?, y_max? }, sort: elapsed_ms:desc\|ts:desc, cursor, limit≤1000 }`(`y`·`y_min`·`y_max`는 4.5 `xlog/summary`·`xlog/groups`와 같은 사각형·검증이라 다른 관점의 드래그가 목록과 `meta.total`도 좁힌다. 정렬은 그대로, 커서 범위에 포함. ADR-0011 C-331 (6)) | `[{ tx_id, ts, service, elapsed_ms, http_status, error_class, instance, sql_count, sql_time_ms, ext_count, ext_time_ms, user_id?, has_profile, kind, version }]` | `xlog`(+ bloom `tx_id`·`trace_id`·`sql_ids`) | 범위 ≤ 24h. `user_id`·`request_id` 검색은 1시간 3초(N-24). 텍스트 필터 각 1KB |
| `GET /transactions/{txId}` | viewer | `ts?`(힌트) | 상세(아래 스키마) | `xlog` 1행(ts는 `tx_id >> 23`으로 복원) + `profile_step` + 사전 | 0.5초. 없으면 404 |
| `GET /transactions/{txId}/baseline` | viewer | - | `{ service_p50_ms, service_p95_ms, percentile_of_this, sample_normal_tx_id }` | `service_stat_1m`(±30분), `xlog` | 같은 서비스·같은 인스턴스 우선 |
| `GET /transactions/{txId}/export` (A: `EXPORT_CSV`(detail `format=json`)·`SENSITIVE_VIEW`) | viewer | - | 상세 JSON 파일(`Content-Disposition`) | | 분당 10. 감사 이름은 16 §11.1 카탈로그(C-176 (1)) |

트랜잭션 상세 스키마(요지)

```json
{
  "tx_id": "7312...", "trace_id": "4bf9...", "span_id": "a1..", "parent_span_id": null,
  "app": {"app_id": 3, "name": "order-api", "env": "prod"}, "instance": {"instance_id": 12, "name": "web-01:8080"},
  "kind": "HTTP", "service": "GET /api/orders/{id}", "url": "/api/orders/123", "http_method": "GET", "http_status": 500,
  "ts": "2026-10-23T01:02:03.456Z", "elapsed_ms": 1832, "error": true, "error_class": "java.sql.SQLTimeoutException",
  "error_group_id": "9f3...", "version": "1.4.2", "thread": "http-nio-8080-exec-7",
  "cpu_time_ms": 12, "alloc_bytes": 4194304, "measured": {"cpu": true, "alloc": true},
  "sql": {"count": 23, "time_ms": 1650, "wait_ms": 1200}, "ext": {"count": 1, "time_ms": 90},
  "remote_ip": "10.0.1.0", "ip_mode": "masked", "user_id": null, "user_id_mode": "off",
  "headers": {"X-Request-Id": "..."}, "caller": {"app_id": 1, "service": "POST /checkout", "instance_id": 4},
  "profile": {"state": "captured|sampled_out|lost", "steps": [
    {"seq": 1, "parent_seq": 0, "type": "DBC", "start_offset_ms": 3, "elapsed_ms": 1200, "name": "HikariPool-1", "status": 0},
    {"seq": 2, "parent_seq": 0, "type": "SQL", "start_offset_ms": 1203, "elapsed_ms": 410, "exec_ms": 400, "fetch_ms": 10, "rows": 1,
     "sql_id": "c1..", "sql": "SELECT ... WHERE id = ?", "target": "mysql://db1/shop", "params": "[Long]", "params_mode": "masked", "status": 0, "repeat": 1},
    {"seq": 9, "parent_seq": 0, "type": "STACK", "start_offset_ms": 1000, "frames": ["com.shop.OrderService.load(OrderService.java:88)", "..."]}
  ], "self_time_ms": 120, "self_time_ratio": 0.07, "step_truncated": false},
  "flags": {"streaming": false, "timeout": false},
  "links": {"trace": "/traces/4bf9...?ts=...", "logs": "https://kibana/...?q=trace_id:4bf9..."}
}
```

- `params`는 모드에 따라 `masked`(타입만) / `partial` / `full`(응답에 `x-argos-pii`, 요청자가 `pii.view` 없으면 `masked`로 강등하고 `params_mode: "masked_by_role"`). `full` 열람은 감사 `SENSITIVE_VIEW`(C-106 (7)).
- `measured.cpu/alloc=false`면 UI는 "측정 불가"(D-23).
- 연속 반복 step은 서버가 접지 않는다. UI가 `sql_id`·`parent_seq` 동일 연속 구간을 접는다(15 문서).

### 4.7 트레이스 (F-U03)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /traces/{traceId}` | viewer | `ts?`(힌트), `window?: 1h\|24h\|7d\|30d`(기본 24h, 힌트 있으면 ±1h) | `{ trace_id, root_tx_id, nodes: [{ tx_id, app, env, service, instance, ts, elapsed_ms, status, error, version, parent_tx_id, caller_step: {elapsed_ms, network_wait_ms}, profile_state, restricted }], external_nodes: [{ host, path_pattern, elapsed_ms, status, caller_tx_id }], missing: [{ parent_tx_id, reason: not_instrumented\|not_yet_collected }], critical_path: tx_id[] }` | `xlog`(bloom `trace_id`, 상위 4B 시각 힌트) + `profile_step`(HTTP step) | 트랜잭션 ≤ 500, 30일은 "무거운 조회" 버킷. 앱 단위 권한(C-276): 루트 트랜잭션의 앱을 볼 수 없으면 404 `not_found`, 다른 숨김 앱의 트랜잭션은 시간(ts·elapsed_ms·status·error·부모·caller_step)만 남기고 `restricted: true`·`app_id`·`instance_id` 0·이름 null, 그 트랜잭션의 외부 호출은 host·path null(폭포 그림의 시간은 그대로) |

호출자 판정(`parent_tx_id`): 수신 트레이스 컨텍스트의 `parent_span_id`와 같은 `span_id`를 가진 트랜잭션을 먼저 쓰고(`caller_app_id`가 있으면 그 앱의 트랜잭션만), 그런 트랜잭션이 없고 `caller_app_id`가 있을 때만 호출자 앱 트랜잭션 중 시작 시각을 덮는(시간 겹침) 것을 고른다. 둘 다 없으면 `missing[]`(C-242 (2)).

### 4.8 통계 (F-U05~F-U07, F-U11)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /apps/{appId}/services/stats` | viewer | `from`, `to`, `kind`, `sort(count\|error_rate\|avg_ms\|p95_ms\|p99_ms\|max_ms\|apdex\|sum_ms)`, `limit≤500`, `split_version?`, `compare_prev?` | `[{ service_id, service, version?, count, errors, error_rate, avg_ms, p50_ms, p95_ms, p99_ms, max_ms, apdex, sum_ms, sql_time_ratio, ext_time_ratio, delta?: {count, p95_ms, error_rate} }]` | `service_stat_1m/1h` | 1초 |
| `GET /apps/{appId}/services/{serviceId}` | viewer | `from`, `to`, `kind`, `step?` | `{ service, series: {ts[], count[], p95_ms[], p99_ms[], error_rate[]}, by_version[], by_instance[], top_sql[](10), top_external[](10), top_error_groups[](10) }` | 롤업 + `sql_stat_*`(서비스 축은 13 문서 요청) | |
| `GET /apps/{appId}/sql/stats` | viewer | `from`, `to`, `kind`, `db_id?`, `sort(sum_ms\|count\|avg_ms\|max_ms\|errors\|p95_ms)`, `limit≤500`, `compare_prev?` | `[{ sql_id, sql_normalized(2KB), db: {db_id, vendor, host, name}, count, errors, sum_ms, avg_ms, max_ms, p50_ms, p95_ms, p99_ms, fetch_rows, delta? }]`. 백분위는 버킷 추정(`estimated: true`, C-14), `sort=p95_ms`는 응답의 추정 p95 순(C-222 (3)) | `sql_stat_1m/1h`(전수, D-12) | 1초 |
| `GET /apps/{appId}/sql/{sqlId}` | viewer | `from`, `to` | `{ sql_normalized, sql_text(64KB, truncated), norm_version, series, by_db[], by_service[](count·share), by_instance[], wait_ms_total, related_tx: {note: "profiled only", items[]} }`. `wait_ms_total`은 측정하지 않는다(SQL 문에 연결 대기를 귀속하는 경로 없음, 1.x 백로그): 항상 null(C-178 (2)) | `sql_stat_*`, 사전, `xlog.sql_ids`(A-10) | |
| `GET /apps/{appId}/jdbc-issues` | viewer | `from`, `to`(≤ 7일), `kind?`(쉼표 목록 `connection_not_closed\|statement_not_closed\|resultset_not_closed\|commit_missing\|fetch_excess\|connection_held_long`), `instance[]?`, `group_by?: kind\|sql\|pool\|service`(기본 `kind`), `limit≤200` | `{ totals: { <kind>: count }, groups: [{ kind, sql_id?, sql_normalized?(2KB, untrusted), pool?(untrusted), service_id?, service?(untrusted), db?(untrusted), count, transactions, first_ts, last_ts, max_held_ms?, max_rows?, example_tx_id, example_ts, has_stack }], held_long_now: [{ instance_id, pool, count }], outside_tx: [{ ts, instance_id, pool, held_s, count }] }` | `profile_step`(type=JDBC_ISSUE, 표본) + `xlog.jdbc_issues`(전수 트랜잭션 수) + `metric`(`jdbc_connections_held_long` 최신) + `events`(에이전트 이벤트 `jdbc_leak_suspected`) | JENNIFER P0(C-310). `transactions`는 전수(xlog), `count`·SQL 묶음은 프로파일 표본 기준이며 `meta.sampled: true`로 알린다. 4.5 XLog·4.6 검색의 필터 `jdbc_issue?: true\|<kind>`(가산)로 해당 트랜잭션만 |
| `GET /apps/{appId}/external/stats` | viewer | `from`, `to`, `sort(sum_ms\|count\|errors\|timeouts\|avg_ms\|max_ms\|p95_ms)`, `limit≤500`, `compare_prev?` | `[{ host_id, host, path_pattern?, count, p50_ms, p95_ms, errors, timeouts, connect_failures, delta? }]`. `sort=p95_ms`는 추정 p95 순(C-222 (3)). 경로는 저장하지 않아 통계 키는 호스트이고 `path_pattern`은 항상 null(C-178 (3)·C-223 (5)) | `ext_stat_1m/1h` | |
| `GET /apps/{appId}/external/{hostId}` | viewer | `from`, `to` | `{ host, series: {ts[], count[], errors[], timeouts[], connect_failures[], …}(버킷별 timeouts·connect_failures, C-222 (7)), by_service[], related_tx[] }` | | |
| `GET /apps/{appId}/errors/groups` | viewer | `from`, `to`, `kind`, `new_only?`, `status?`(쉼표 목록 `open`(회귀 포함)·`regressed`·`resolved`(회귀 아님)·`ignored`·`all`, 없으면 무시 제외 전부, 모르는 값 400 `filter_invalid`, C-266), `sort(count\|first_seen\|last_seen)`, `limit≤500`, `compare_prev?` | `[{ group_id, error_class, message_pattern(1KB, 마스킹됨), top_frame, count, first_seen, last_seen, is_new, services[](상위 5), versions[], delta?: {count(직전 구간 0이면 null), p95_ms: null, error_rate: null}, status(읽을 때의 상태 open\|resolved\|ignored, 회귀면 open), regressed, issue: {stored_status, resolved_in_version, note, changed_by_name, changed_at}\|null }]`(C-222 (3)). `status` 필터는 ClickHouse 문 자체를 좁힌다(남길 그룹 또는 뺄 그룹 목록, `limit`·`truncated` 의미 유지). CSV는 `status`·`regressed` 열을 끝에 더한다 | `error_stat_1m` + PG `error_groups`·`error_issue_status` | |
| `GET /apps/{appId}/errors/groups/{groupId}` | viewer | `from`, `to` | `{ ...group(status·regressed·issue 포함), sample_stack[](앱 프레임 표시), series, by_version[], by_instance[], by_service[], recent_tx[](10), history[](상태 변경 최신순 50개: status, resolved_in_version, note, changed_by_name, changed_at) }` | + `xlog.error_group_id`, PG `error_issue_history` | |
| `PUT /apps/{appId}/errors/groups/{groupId}/status` (A: `none`) | operator | `{ status: open\|resolved\|ignored, resolved_in_version?(resolved만, 1~128자, 제어 문자 거부), note?(≤500자, 줄바꿈·탭 허용) }` | `{ group_id, status, regressed: false, issue }` | PG `error_issue_status`(현재)·`error_issue_history`(변경마다 1행, 그룹당 최근 100개 유지) | 필드별 400 `invalid_request`(`status` required·invalid, `resolved_in_version` not_allowed·too_long·control_character, `note` too_long·control_character), 앱이나 그 앱의 `error_groups`에 없는 그룹 404. 조회자 403(C-266) |
| `GET /apps/{appId}/map` | viewer | `from`, `to`, `kind`, `depth?: 1\|2`(기본 1) | `data: { center_app_id, depth, env, nodes[], edges[], nodes_total, range_minutes, trace_window: {from, to}\|null }`. 노드 `{ id(app:<app_id>\|db:<db_id>\|ext:<host_id>\|restricted), type: app\|db\|external\|restricted, app_id?, name, env?, status?(UP\|WARN\|STALE\|DOWN), db_id?, vendor?, host_id?, hosts[](이 앱으로 해석된 외부 호출 호스트, ≤ 5), instrumented, calls, calls_per_min, tps?, p95_ms, error_rate, timeout_rate?, sql_time_ms?, estimated }`, 간선 `{ from, to, basis: client\|trace, calls, calls_per_min, avg_ms, p95_ms, error_rate, timeout_rate?, time_share?, estimated }`(형이 다른 필드는 null). 그 앱 기준 `depth` 홉(양방향)의 앱과 `depth − 1` 홉 앱의 DB·외부 호스트, 그 사이 간선 전부. 후보 앱은 중심 앱의 환경. 앱 단위 권한(C-276): 볼 수 없는 앱은 노드가 빠지고, 볼 수 있는 노드와 그 앱 사이 간선은 이름·수치 없는 노드 `restricted` 하나로 가는 간선(방향마다 하나, 호출 수 합, 나머지 수치 null)이 되며, 숨김 앱끼리의 간선과 숨김 앱만 부르는 DB·호스트는 빠진다 | `xlog`·`app_stat_1m/1h`(앱 노드), `sql_stat_raw/1m/1h`(앱→DB), `ext_stat_raw/1m/1h`(앱→외부), `xlog`(앱→앱, 트레이스), PG `apps`·`instances`·`dictionary` | 범위 ≤ 1년, 노드 ≤ 200(`meta.truncated`, `nodes_total`), 집계 행 ≤ 10,000, 10초. S(F-U11, C-266) |
| `GET /map` | viewer | `env?`(없으면 전 환경), `from`, `to`, `kind` | 위와 같은 구조(`center_app_id`·`depth` null). 환경의 모든 앱(트래픽 없는 앱 포함)과 그 DB·외부 호스트·호출 | 위와 같음 | 위와 같음 |

에러 이슈 상태(15 §9.7, C-266): 상태가 저장된 적 없는 그룹은 열림이다. **회귀**는 저장하지 않고 읽을 때마다 계산한다(서버는 읽기에서 쓰지 않는다). 저장된 상태가 `resolved`이고 그룹이 상태를 정한 뒤 다시 발생했으면(`error_groups.last_seen > changed_at`) `regressed: true`, `status: open`이며, 사용자가 새 상태를 정할 때까지 저장된 상태(`issue.stored_status = resolved`)와 이력은 그대로다. `resolved_in_version`이 있으면 변경 뒤 발생의 버전(`error_stat_1m`의 그룹·버전별 `max(last_ts) > changed_at`, 그런 그룹만 앱당 ClickHouse 문 1개)이 해결 버전과 같거나 뒤일 때만 회귀다. 버전 순서는 ① 같은 문자열 ② 숫자 버전(`v` 선택, 점으로 나눈 숫자 1~6개 + 한정자: 숫자가 다르면 숫자 순, 같으면 알려진 한정자 alpha < beta < milestone < rc < snapshot < 릴리스(없음·final·ga·release) < sp와 끝 번호, `+` 뒤 빌드 메타데이터는 무시) ③ 그 밖은 앱이 두 버전을 처음 본 시각(PG `dictionary` kind `app_version`의 `first_seen`, 배포 순)으로 정하고, 정할 수 없으면(버전 미보고, 미지 문자열, 같은 시각) **시간만으로** 판정해 회귀로 본다(고친 줄 알았던 문제를 숨기지 않는 쪽). `ignored`는 다시 발생해도 무시 그대로다. 앱의 저장 상태는 최근 변경 순 10,000행까지 읽는다(사람이 그룹마다 정하는 값이라 상한에 닿지 않는다). 상태 변경은 수집·알림·접근을 바꾸지 않아 감사하지 않는다(`x-argos-audit: none`, 16 §11.1 닫힌 목록, 변경 기록은 `error_issue_history`). 시각은 서버 시계(`changed_at`)와 에이전트 시계(`last_seen`)를 비교하므로 에이전트 시계가 늦으면 상태를 정한 직후 몇 초의 발생은 회귀로 세지 않을 수 있다.

애플리케이션 맵(15 §9.15, C-266)의 수치 출처: 앱 노드는 범위의 앱 통계(14 §3 소스 규칙, 백분위는 DD 병합). 앱→DB·앱→외부 간선은 호출한 앱의 전수 SQL·외부 호출 통계(`basis: client`, 백분위는 버킷 추정 C-14, `time_share` = 호출 시간 ÷ 호출한 앱의 트랜잭션 시간 합). 앱→앱 간선은 원본 `xlog`의 분산 트레이스 부모·자식 관계(`basis: trace`): 피호출 트랜잭션이 `caller_app_id`(Argos tracestate, `propagation.argos-state.hosts`일 때만)로 호출 앱을 밝히면 그 값을, 아니면(기본 설정) 수신 `parent_span_id`와 같은 `span_id`를 가진 같은 트레이스의 트랜잭션 앱을 호출 앱으로 센다(4.7 호출자 판정과 같은 규칙). 이 조인은 ClickHouse에서 쌍마다 집계하며(호출 수·에러·평균·DD 백분위는 피호출 트랜잭션 기준, `kind`는 피호출 트랜잭션에 적용), 롤업에 호출 앱 차원이 없어 범위의 마지막 1시간 이내 원본 구간(`trace_window`, 원본 보존 안)만 읽는다. `calls_per_min`은 간선마다 자기 구간(통계는 `range_minutes`, 트레이스는 `trace_window`)으로 나눈다. 외부 호출 호스트(`scheme://host:port`)는 하나의 앱만 가리킬 때 그 앱 노드가 된다: 보관되지 않은 인스턴스 이름이 `host:port`, 인스턴스의 보고 호스트 이름 = `host`이고 이름이 `:port`로 끝남, 같은 환경의 앱 이름 = `host` 순(포트가 없으면 http 80·https 443). 그 호출은 `client` 간선이 되고 같은 쌍의 `trace` 간선보다 우선한다(범위 전체·전수·타임아웃 포함). 로드 밸런서·별칭·루프백 주소는 외부 노드로 남는다(앱→앱 트레이스 간선은 따로 보인다). 노드 200개 상한은 중심 앱 다음 `calls` 큰 순, 잘린 노드로 가는 간선은 뺀다. 한 요청은 ClickHouse 문 4개(트레이스 간선·외부 호출·SQL·앱 노드)로 끝난다.

### 4.9 액티브 트랜잭션 (F-U04)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /apps/{appId}/active` | viewer | `instance[]`, `kind`, `state?`, `min_elapsed_ms?` | `{ snapshot_at, per_instance: [{instance_id, count, max_elapsed_ms, buckets: [n<1s, n1_3s, n3_8s, n8s+]}], items: [{ instance_id, tx_id, service, elapsed_ms, state: SQL\|HTTP\|DBC\|METHOD\|ASYNC(11 IN_ASYNC, 화면 'Async wait', C-225 (5))\|FETCH(가산, C-319), state_detail(sql 요약·호스트·DB 대상(가능하면 풀 이름), C-225 (2)), thread, user_id?, remote_ip?, kind, started_at, step_elapsed_ms?, step_target?(DB 대상 또는 호스트, untrusted), step_rows?, http_detail?("METHOD /path", untrusted), sql_count? }], default_thresholds_ms: [1000, 3000, 8000] }`. `default_thresholds_ms`는 운영자 공용 경과 색 임계(`argos.ui.active-thresholds-ms`, C-241 (1)). `step_*`·`http_detail`·`sql_count`는 가산(JENNIFER P0, C-319), 에이전트가 보내지 않으면 없다. SQL 바인드 값은 여기에 없다(아래 단건) | 메모리(5초 스냅샷) | 2,000행. WS `active` 토픽과 동일 스키마(단 `default_thresholds_ms`는 REST 전용, push에는 없음) |
| `GET /apps/{appId}/active/{txId}` (바인드가 `full`이면 A: `SENSITIVE_VIEW` type `active_binds`) | viewer | `instance`(필수) | 위 `items[]` 한 행 + `sql_text?`(정규화 SQL 64KB, untrusted) + `binds?`(문자열 ≤ 16, untrusted) + `params_mode: masked\|partial\|full\|masked_by_role` + `step_detail_restricted` | 메모리(최신 스냅샷) | 스냅샷에 없으면 404. `full` 바인드는 `pii.view`가 없으면 빼고 `masked_by_role`(4.6 상세와 같은 규칙, C-319) |
| (C-326, docs/26 §2.4) `GET /apps/{appId}/active/{txId}/db-sessions` | viewer | `instance`(필수) | `DbmActiveDbSessions { status ok·not_sql·no_database·not_monitored·no_snapshot·no_match, entity_id, entity_name, engine, signature, snapshot_ts, sessions[DbmMatchedSession { match both·signature·application, session(Sample) }](≤ 20) }` | DB = 단계의 DB_TARGET 또는 SQL의 DBM 연결. 볼 수 없는 DB는 `no_database`(없는 것과 같음). 스냅숏은 60초 이내 |

### 4.10 인스턴스 메트릭·명령 (F-U08, F-A12)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /instances/{instanceId}/metrics` | viewer | `names[]`(≤50), `from`, `to`, `step?` | `{ series: [{ name, labels, kind: gauge\|counter, unit, ts[], value[](null 결측) }] }` | `metric`/`metric_1m`/`metric_1h` | 시리즈 50, 포인트 2,000/시리즈 |
| `GET /instances/{instanceId}/metrics/names` | viewer | - | 이름·라벨·종류·단위 목록 | 레지스트리 | |
| `POST /instances/{instanceId}/commands` (A: `COMMAND_REQUESTED`·`COMMAND_REJECTED`) | operator / admin | `{ type: thread_dump\|thread_stack\|self_diagnosis\|loaded_classes\|reload_config\|env_dump\|heap_histogram\|gc_run\|heap_dump\|active_profile, args?: { thread_id?, tx_id?, prefix? } }`(`active_profile`은 가산, 운영자, `tx_id` 필수이고 그 인스턴스 최신 액티브 스냅샷에 있어야 한다. 없으면 409 `invalid_state` detail `not_active`. 결과 `GET /commands/{id}/result`는 `{ tx_id, captured_at, elapsed_ms, approximate: true, total_steps, summarized, truncated, steps: [4.6 상세 step + running] }`, 바인드는 4.6과 같은 `pii.view` 규칙, C-319) | 202 `{ command_id(UUID), status: queued, ttl_s: 60 }` | PG `commands` → 세션 스트림 | `env_dump`·`reload_config`·`heap_histogram`·`gc_run`은 admin(SEC-21, C-279 (5)). `loaded_classes`의 `prefix`는 `[A-Za-z0-9_$.]{0,256}`. `heap_histogram`·`gc_run`은 인스턴스당 10분 쿨다운(429 `rate_limited`, `details.type=cooldown`, `Retry-After`). 분당 10/인스턴스(초과 429). 세션이 없으면 409 `instance_offline`, 그 인스턴스의 다른 명령이 진행 중이면 409 `invalid_state`, 마스터 키(암호기)가 없으면 409 `secret_unavailable`(결과는 암호화 저장, C-231 (3)) |
| `GET /commands/{commandId}` | 요청자 또는 admin | - | `{ command_id, type, instance_id, requested_by, requested_at, status: queued\|sent\|done\|failed\|expired, duration_ms, result_size, error? }` | | 타인 조회 403(SEC-50). 종료 규칙(C-231 (3)): queued 60초 → `expired`(error `ttl`), sent 120초 → `expired`(`timeout`), 세션 종료 → `expired`(`session_ended`), 에이전트 REJECTED·COOLDOWN → `failed`(`rejected`·`cooldown`), 사유가 `unsupported`인 REJECTED(이 JVM에서 실행 불가) → `failed`(`unsupported`, C-279 (5)) |
| `GET /commands/{commandId}/result` (A: `COMMAND_RESULT_VIEWED`·`SENSITIVE_VIEW`) | 요청자 또는 admin | `format?: json\|text` | 스레드 덤프 파싱 결과 `{ threads: [{ id, name, state, virtual, locks_held[], waiting_on, frames[], tx_id? }], deadlocks[], truncated }` 또는 원문(`format=text`, JSON 봉투 안의 텍스트) | PG(복호화) | `env_dump` 결과는 마스킹된 상태로만 존재(SEC-20). 결과 보존은 `argos.retention.command-results`(12 §10, 기본 30일, C-231 (3)) |
| `GET /instances/{instanceId}/commands` | operator | `limit≤100` | 명령 이력 | | |
| `GET /instances/{instanceId}/commands/cooldowns` | operator | - | `{ cooldowns: { heap_histogram?: ISO-8601, gc_run?: ISO-8601, heap_dump?: ISO-8601 } }`(다시 요청 가능한 시각, 없으면 지금) | PG `commands` | C-279 (5), C-282 (3) |
| `GET /instances/{instanceId}/heap-dumps` | admin(+ 앱 범위) | `limit≤100`(기본 20) | `{ items: [HeapDump], used_bytes, max_total_bytes, retention_days }`. `HeapDump` = `{ command_id, app_id, instance_id, instance_name, requested_by, requested_by_name, status: requested\|dumping\|uploading\|available\|too_large\|failed\|deleted\|expired, error_code?, source_bytes?, received_source_bytes?, progress?(uploading만 0~1), stored_bytes?, sha256?, agent_path?, requested_at, upload_started_at?, completed_at?, expires_at?, deleted_at? }`(이름·경로는 `x-argos-untrusted`) | PG `heap_dumps` | C-282 (3), SEC-94 |
| `GET /heap-dumps/{commandId}` | admin(+ 앱 범위) | - | `HeapDump` | PG | 없는 id 404, UUIDv4 아님 400 |
| `GET /heap-dumps/{commandId}/download` (A: `HEAP_DUMP_DOWNLOADED`) | admin(+ 앱 범위) | - | 200 `application/gzip`, `Content-Disposition: attachment; filename="heapdump-<instance>-<yyyyMMdd-HHmmss>Z.hprof.gz"`, `Cache-Control: no-store`, `X-Content-Type-Options: nosniff`, 본문 = 복호화한 `.hprof.gz` | PG + `argos.artifacts.dir` | HEAVY 레이트, `available`이 아니면 409 `invalid_state`, 키 없음 409 `secret_unavailable` |
| `DELETE /heap-dumps/{commandId}` (A: `HEAP_DUMP_DELETED`) | admin(+ 앱 범위) | - | 삭제된 `HeapDump`(`status: deleted`) | PG + 파일 | `available`·`too_large`·`failed`만, 그 밖 409 `invalid_state` |
| `POST /instances/{instanceId}/profiling-sessions` (A: `CUSTOM_METHOD_CHANGED`) | admin | `{ methods: [<클래스 glob>#<메서드 glob>](1~50, 접미사 없음), ttl_minutes?: 1~30(기본 10) }` | 202 프로파일링 세션 `{ session_id, app_id, instance_id, methods[], ttl_s, status: starting\|active\|stopping\|stopped\|expired\|failed, requested_by, requested_by_name(untrusted), requested_at, started_at?, ends_at?, ended_at?, remaining_s?, end_reason?: ttl\|stopped\|rejected\|no_result, reject_code?, retransformed_classes?, agent_reverted_at? }` | PG `profiling_sessions` → 세션 스트림 `ConfigPush` | F-A18, C-279 (6). 금지 접두 400 `forbidden_pattern`, 세션 없음 409 `instance_offline`, 에이전트 allow 불허 409 `invalid_state`(`profiling_not_allowed`), 진행 중 세션 409(`profiling_running`) |
| `GET /instances/{instanceId}/profiling-sessions` | operator | `limit≤50`(기본 20) | 세션 목록(최신순) | PG | |
| `GET /profiling-sessions/{sessionId}` | operator | - | 세션 | PG | 인스턴스의 앱 범위 검사(C-276) |
| `POST /profiling-sessions/{sessionId}/stop` (A: `CUSTOM_METHOD_CHANGED`) | admin | - | 세션(`stopping`) | PG → `ConfigPush{methods: []}` | `active`가 아니면 409 `invalid_state` |
| `GET /profiling-sessions/{sessionId}/summary` | operator | - | `{ session, from?, to?, methods: [{ method_id, method(untrusted), calls, total_ms, avg_ms, max_ms, transactions, example_tx_id, example_ts? }] }` | `profile_step` + PG `dictionary` | 세션 창 안에 시작한 프로파일 수집 트랜잭션의 METHOD 단계(표본), 총 시간 순 ≤ 200 |
| `GET /instances/{instanceId}/gc-events` | viewer(+ 앱 범위) | `from`, `to`(≤ 7일), `min_ms?`(0~3,600,000, 기본 0), `limit?`(1~2,000, 기본 500) | `{ summary: { events, long_pauses, max_pause_ms, pause_ms, reclaimed_bytes }, events: [{ ts, duration_ms, collector, gc, gc_type, pause, major, action, cause, heap_before_bytes, heap_after_bytes, reclaimed_bytes, pools: [{ name, before_bytes, after_bytes }], gc_id }] }`(최신순, 문자열은 `x-argos-untrusted`, 범위에 더 있으면 `meta.truncated`) | ClickHouse `gc_events` | F-A38, C-282 (1). `summary`는 범위 전체 합계 |
| `GET /instances/{instanceId}/crashes` | viewer(+ 앱 범위) | - | `[{ crash_id, instance_id, ts(충돌 시각), file_name, file_size, file_modified_at, pid(0 = 모름), summary(마스킹된 첫 오류 줄), body_size, truncated, received_at }]`(충돌 시각 최신순 ≤ 100, 이름·요약은 `x-argos-untrusted`) | PG `crash_reports` | F-A38, C-282 (2). 본문 없음 |
| `GET /instances/{instanceId}/crashes/{crashId}` (A: `SENSITIVE_VIEW` type `crash_report`) | operator(+ 앱 범위) | - | `{ report: CrashReport, body }`(허용 구획 텍스트, `x-argos-untrusted`) | PG `crash_reports`(복호화) | 다른 인스턴스의 id는 404, 키가 없으면 409 `secret_unavailable` |

### 4.11 전역 검색 (F-U14)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 | 제한 |
|---|---|---|---|---|---|
| `GET /search` | viewer | `q`(≤1KB), `type?: auto\|tx\|trace\|user\|request\|service\|sql\|instance`, `app?`, `env?`, `from?`, `to?` | `{ matches: [{ type, label, target: {route, params} , score }] }`. `auto`: 숫자 15~20자리이고 C-121 epoch 기준으로 복원한 시각이 타당하면(미래가 아님) → tx(2026년 tx_id는 18자리), 32 hex → trace, 그 외 텍스트(C-175 (3)). `type=tx`는 부호 없는 64비트 10진이면 받는다 | ID 조회(M): `xlog` bloom / 텍스트(S): PG `dictionary` `pg_trgm` | `user`·`request`는 `from/to` 필수(1시간 3초, N-24). 텍스트는 분당 10 |

### 4.12 이벤트 (F-S18)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `POST /events` (A: `EVENT_CREATED`) | operator 또는 **앱 토큰 Bearer** | `{ app(또는 app_id), env, type: deploy\|custom, title(256), version?, detail?(2KB), ts?(기본 now) }` | 201 `{ event_id }` | 토큰 인증 시 토큰의 앱만. 분당 60/앱 |
| `GET /apps/{appId}/events` | viewer | `from`, `to`, `type[]` | `[{ event_id, ts, type: deploy\|start\|stop\|config\|state\|apdex\|crash\|custom, title, version, detail, instance_id?, actor? }]` | 1,000행. 자동 이벤트(기동·종료·설정 변경·상태 전이, JVM 비정상 종료 보고 `crash`(충돌 시각, C-282 (2)))는 서버가 생성 |
| `DELETE /events/{eventId}` (A) | admin | - | 204 | `custom`·`deploy`만 |

### 4.13 알림 (F-S06·S17·S24~S27·S31, F-U09)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /alerts/rules` | viewer | `app?`, `env?`, `enabled?` | 규칙 목록(아래 규칙 스키마, `metric_query` 규칙은 `evaluation` 포함) | 1,000 |
| `POST /alerts/rules` (A) | operator | 규칙 | 201 | 템플릿 변수 검증(SEC-39) → 422 `template_variable_forbidden`. `metric_query` 규칙은 `all` 범위만(아니면 403), 201번째는 400 `limit_exceeded`(`metric`/`max_metric_query_rules`, ADR-0011 C-295 (3)) |
| `GET /alerts/rules/{ruleId}` | viewer | - | 규칙 + 변경 이력 요약 `history: [{ version, changed_at, changed_by, changed_by_name(untrusted, 서버·삭제 사용자는 null) }]` | C-228 (2) |
| `PUT /alerts/rules/{ruleId}` (A) | operator | 규칙 | 200 | 채널 URL 변경 불가(채널 선택만) |
| `DELETE /alerts/rules/{ruleId}` (A) | operator | - | 204 | |
| `POST /alerts/rules/{ruleId}/enable` · `/disable` (A) | operator | - | 204 | |
| `POST /alerts/rules/{ruleId}/clone` (A) | operator | `{ app, env }` | 201 | 서버·`metric_query` 규칙은 400(`rule_id`/`server_rule`·`metric_query_rule`) |
| `POST /alerts/rules/preview` | operator | `{ rule(저장 전 가능), days: 7 }` | `{ firings: [{ts_start, ts_end, peak_value, group\|null}], count, max_duration_s, series: {ts[], value[]}, groups\|null: [{group, value[], firings}], group_count\|null, groups_truncated\|null, unit\|null }` | 무거운 조회 버킷. 현재 데이터(1분 롤업)로 규칙을 평가해 발화 단위만 돌려준다. 알림 상태·통지는 만들지 않는다(C-226 (7)). `metric_query` 규칙은 범용 메트릭 쿼리 한 번(요청 사용자 권한, 버킷 ≥ `days × 1440 / 300`분): 모든 그룹의 발화(≤ 1,000)와 마지막 값 상위 20개 그룹의 값, 저장소가 거부한 쿼리는 400 `query`/`invalid_query`(ADR-0011 C-295 (3)) |
| `GET /alerts/templates` | viewer | - | 템플릿 17종(부록 A 14종 + 멈춘 요청(C-285 (7)) + JVM 크래시 + 데이터베이스 상태(`db_status`, 서버 범위 `metric_query`, ADR-0011 C-295 (3))) `{ key, name, defaults, applies_when }` | 수동(`manual`) 서버 범위 템플릿은 일괄 적용에서 `server_scope`로 빠지고 규칙 편집기에서만 만든다 |
| `POST /alerts/templates/apply` (A) | operator | `{ app, env, keys[]?(기본 전부) }` | `{ created: [rule_id], skipped: [{key, reason}] }` | 앱 등록 시 UI가 호출 |
| `GET /alerts/channels` | viewer | - | `[{ channel_id, type: email\|slack\|webhook\|teams\|telegram\|snmp_trap\|webhook_template, name, target_masked, last_success_at, last_failure_at, consecutive_failures, signing_enabled, settings? }]`. `settings`는 비밀이 아닌 설정(가산, C-315): telegram `{chat_id, api_base_host, silent_warn}`, snmp_trap `{host, port, version, pdu, security_level?, auth_protocol?, priv_protocol?, user?, base_oid, local_engine_id}`, webhook_template `{method, content_type, per_item, header_names[], body_template, success_match?}` | URL·토큰·커뮤니티·암호는 항상 마스킹(SEC-52, SEC-125) |
| `POST /alerts/channels` (A) | admin | `{ type, name, target(URL·수신자), secret?, allow_http? }`. 가산 종류(C-315~C-318, 12 §5.14.2): teams `{ target(URL) }`, telegram `{ secret(bot_token), chat_id, api_base? }`, snmp_trap `{ host, port?, version, pdu?, community?(v2c), user?, auth_protocol?, auth_passphrase?, priv_protocol?, priv_passphrase?, security_level?, context_name?, base_oid? }`, webhook_template `{ target(URL), method?, content_type, headers?: [{name, value, secret?}], body_template, per_item?, success_match?, sign? }` | 201 | 목적지 검증 실패 → 422 `webhook_destination_blocked`(SEC-51, 새 종류도 같은 코드). 필드별 422 `invalid_request`: `body_template: invalid_json\|variable_outside_string\|unknown_variable:<name>\|too_long`, `headers: forbidden_name:<name>\|too_many`, `auth_protocol: not_allowed`(MD5), `priv_protocol: not_allowed`(DES), `security_level: not_allowed`(noAuthNoPriv), `base_oid: invalid`, `chat_id: invalid` |
| `PUT /alerts/channels/{id}` (A) | admin | 재입력 필드만 | 200 | 목적지(Telegram `api_base`, 템플릿 웹훅 URL, SNMP 호스트·포트)가 바뀌면 그 비밀값(봇 토큰, '비밀' 헤더 값, 커뮤니티·암호)도 함께 보내야 한다. 없으면 422 `invalid_request` `details`의 그 필드 `secret_required`(헤더는 `secret_required:<이름>`)(ADR-0011 C-339 (4), 16 §8.6) |
| `POST /alerts/channels/template-preview` | admin | `{ content_type: json\|form\|text, body_template, per_item? }` | `{ rendered, content_type, bytes }`(견본 값으로 렌더, 보내지 않음) | 저장과 같은 검사(422 필드별), 무거운 조회 버킷(분당 10). 가산 C-318 |
| `DELETE /alerts/channels/{id}` (A) | admin | - | 204 | 규칙이나 통지 정책이 참조 중이면 409(`channel`/`referenced_by_rule`·`referenced_by_policy`) |
| `POST /alerts/channels/{id}/test` (A) | admin | - | `{ delivered, status_code, duration_ms }` | 같은 목적지 검증. 응답 본문 비노출 |
| `GET /alerts/events` | viewer | `from`, `to`, `app?`, `env?`, `severity?`, `state?`, `rule?`, `delivery?: failed`, `cursor`, `limit≤500`, `team?`(조직 id\|`mine`, C-284 (3)) | `[{ event_id, ts, app, env, target: {type, id, name}, rule: {id, name, metric, unit}, severity, from_state?, state: PENDING\|FIRING\|ACKED\|RESOLVED\|NO_DATA, reason?: condition\|cleared\|escalated\|acked\|resolved\|target_gone\|rule_disabled\|rule_deleted\|no_data\|data_returned, value, threshold, duration_s, deliveries: [{channel_id, status, attempts, last_error_code}], acked_by?, acked_at?, note?, deeplink }]` | 전 앱은 `/overview/alerts`. `reason`은 전이 사유(닫힌 목록, `alert_events.reason` V009, 그 이전 행은 null, C-227 (3)·C-228 (2)). `rule` {id, name, metric, unit}은 이벤트·`/overview/alerts`·대시보드 `firing[]`·WS `alert` push 공통(C-228 (2)·C-230 (5)). 가산(C-274): `inhibited_by: {event_id, rule_id, rule_name}\|null`(억제가 이 전이의 통지를 보류했으면 원인 발화), `deliveries[].policy_id`(정책 채널이면 그 정책, 규칙 채널이면 null). 가산(C-284 (7)): `deliveries[].target_kind: channel\|team\|user`·`target_id`(채널·조직·사용자)·`recipient_user_id`(사람에게 간 메일만), 사람에게 간 메일은 `channel_id`가 null. 주소는 어디에도 없다(SEC-96). 모든 앱을 보지 않는 사용자에게는 자기 팀의 앱 없는 장애에 붙은 앱 없는 이벤트도 준다(ADR-0011 C-339 (8)) |
| `POST /alerts/events/{eventId}/ack` (A) | operator | `{ note?(512자, UTF-8 1KB 이내), expires_in_hours?: 1\|4\|8\|24 }` | 200 `{event_id, state: ACKED, acked_by, acked_at, note, expires_at\|null}` | FIRING만 → 409. 메모는 `alert_events.ack_note` VARCHAR(512)(C-226 (7)). 만료가 오면 아직 발생 중이면 FIRING(사유 `ack_expired`) + 'ACK 만료' 통지(C-285 (4)). 볼 수 없는 알림은 404. 앱 없는 알림은 모든 앱 범위이거나, 그 알림이 붙은 앱 없는 장애가 사용자의 팀에 배정됐을 때 볼 수 있다(ADR-0011 C-339 (8), 일괄 ACK·`unack`·`captures`도 같다) |
| `POST /alerts/events/{eventId}/unack` (A) | operator | - | 200 `{event_id, state: FIRING}` | ACKED만 → 409 `invalid_state`(`state`/`not_acked`). 사유 `unacked`, 통지 없음, 재통지·에스컬레이션 시계 재시작. 감사 `RULE_UNACKED`(C-285 (4)) |
| `POST /alerts/events/bulk-ack` (A) | operator | `{ event_ids(1~100), note?, expires_in_hours? }` | 200 `{ items: [{event_id, result: acked\|not_found\|not_firing, mute_id: null}] }` 요청 순서 | 101개는 400 `limit_exceeded`. 볼 수 없는 앱은 `not_found`. 항목마다 감사 `RULE_ACKED`(`bulk: true`) |
| `POST /alerts/events/bulk-mute` (A) | operator | `{ event_ids(1~100), to, from?(기본 지금), reason? }` | 200 `{ items: [{event_id, result: muted\|duplicate\|not_found\|limit_exceeded, mute_id}] }` | 항목의 (규칙, 앱, env, 인스턴스)마다 1회 음소거(점검 창 origin `mute`), 같은 대상은 `duplicate`(앞 항목의 `mute_id`). 감사 `MUTE_CREATED` |
| `GET /alerts/events/{eventId}/captures` | viewer | - | `[{ capture_id, kind: thread_dump\|heap_histogram, instance_id, instance_name(untrusted), command_id\|null, command_status\|null, skip_reason\|null, created_at }]` | 그 발화의 자동 증거(C-285 (6)). 결과 본문은 `GET /commands/{commandId}/result`(운영자 이상 + 앱 범위, 히스토그램은 관리자, SEC-97). 볼 수 없는 앱은 404 |
| `GET /alerts/mutes` · `POST /alerts/mutes` (A) · `DELETE /alerts/mutes/{id}` (A) | operator | `{ target: {app?, env?, instance?, rule?}, from, to, reason }` | | 최대 30일. 모양은 그대로이고 저장은 origin `mute`인 1회 점검 창이다: 평가를 멈추지 않고 통지만 보류(C-285 (2)). 대상에 앱이 없으면 인스턴스·규칙의 앱, 그것도 없으면 모든 앱(`all` 범위만). 점검 창 200개 한도 → 400 `limit_exceeded` |
| `GET /alerts/maintenance` | viewer | `status?: active\|upcoming\|recurring\|past` | `[{ id, name, reason, origin: maintenance\|mute, scope: {all_apps, app_ids, app_groups, team_ids, envs, instance_ids, rule_ids}, schedule: {kind: once\|weekly, starts_at, ends_at, days: [mon..sun], start_time, duration_minutes, until, time_zone}, status, current\|null, next\|null, last\|null, ended_early_at, created_by, created_at, updated_at, version }]` | ≤ 200(C-285 (2)). `listed` 사용자는 범위의 앱(현재 풀이)이 모두 보이는 창만, `all_apps` 창은 안 보임. 지난 창은 30일 보관 |
| `GET /alerts/maintenance/{windowId}` | viewer | - | 창 | 안 보이면 404 |
| `POST /alerts/maintenance` (A) · `PUT /alerts/maintenance/{windowId}` (A) | operator | `{ name(1~100), reason?(≤ 512), scope: {all_apps?, app_ids?, app_groups?, team_ids?, envs?, instance_ids?, rule_ids?}(목록 ≤ 50, 앱 범위 하나 이상), schedule: {kind, starts_at?, ends_at?, days?, start_time?(HH:mm, 서버 표시 시간대), duration_minutes?(5~1,440), until?}, version?(PUT) }` | 201 · 200 창 | 400 필드별(`scope`/`empty`, `schedule.ends_at`/`longer_than_30_days`·`in_the_past` 등), `all_apps`는 `all` 범위만(403), 범위 앱이 안 보이면 404, 201번째 400 `limit_exceeded`, 버전 불일치 409. 감사 `MAINTENANCE_CREATED`·`MAINTENANCE_CHANGED` |
| `POST /alerts/maintenance/{windowId}/end` (A) | operator | - | 200 창 | 활성 창만(아니면 409 `state`/`not_active`). 1회는 지금 종료, 주간은 진행 중 발생만 건너뜀. 감사 `MAINTENANCE_CHANGED` |
| `DELETE /alerts/maintenance/{windowId}` (A) | operator | - | 204 | 활성 창은 삭제와 함께 끝(종료 이벤트). 감사 `MAINTENANCE_DELETED` |
| `GET /alerts/health` | viewer | - | `{ findings: [{ kind, severity: critical\|warn\|info, target_type, target_id, target_name(untrusted), app_id, link }], critical, warn, info }` | 장애 때 알림이 가지 않을 설정(C-285 (5)): `rule_no_recipients`·`rule_no_data`·`alert_unacked`·`channel_failing`·`channel_never_succeeded`·`channel_unused`·`team_no_recipients`·`team_members_without_email`·`smtp_missing`·`maintenance_long`·`app_no_rules`·`escalation_step_empty`. 전역 객체는 `all` 범위만, 나머지는 볼 수 있는 앱만. ≤ 500 |
| `GET /alerts/stats` | viewer | `days: 7\|30`, `app?` | `[{ rule_id, name, firings, avg_duration_s, avg_time_to_ack_s, avg_time_to_resolve_s }]` | 노이즈 규칙 식별용 |
| `GET /alerts/routing/policies` | viewer | - | `[{ policy_id, position, name, enabled, matchers: [{label, op: =\|!=\|in\|glob, value?, values?}], channels[], teams[], users[], continue, group_by\|null, renotify_interval\|null, renotify_max, escalation: [{after_minutes, include_warn, channels[], teams[], users[]}], version, created_at, updated_at, updated_by_name }]` 평가 순서 | ≤ 100. 라벨 라우팅(C-274, 12 §5.8). 이름·조건 라벨·값은 untrusted |
| `POST /alerts/routing/policies` (A) | operator | `{ name, enabled?, matchers?(≤ 8, AND, 없으면 모든 통지), channels?(≤ 10), teams?(≤ 10, 조직 id: 그 조직의 통지 설정대로, C-284 (5)), users?(≤ 20, 사용자 id: 이메일), continue?(기본 false), group_by?(≤ 10, 없으면 app·env·severity), renotify_interval?(0s 또는 ≥ 5m, 없으면 규칙 값), renotify_max?(0~100, 0 무제한, C-285 (3)), escalation?(≤ 3단계: after_minutes 5~1,440 증가, include_warn?, channels ≤ 10, teams ≤ 10, users ≤ 20) }` | 201, 맨 뒤에 추가 | 400 `invalid_request` 필드별 상세(`matchers[1].values`/`too_many`, `channels`/`channel_not_found`, `teams`/`team_not_found`, `users`/`user_not_found` 등), 101번째는 400 `limit_exceeded`(`policies`/`max_100`). `in` 값 ≤ 20·각 1~256자, `glob` 1~64자(`*`·`?`만, 정규식 없음) |
| `PUT /alerts/routing/policies/{policyId}` (A) · `DELETE …/{policyId}` (A) | operator | 정책 전체 | 200 · 204 | 순서는 유지, 삭제하면 뒤 정책이 한 칸씩 앞으로 |
| `PUT /alerts/routing/policies/order` (A) | operator | `{ policy_ids: [모든 정책 id를 한 번씩, 새 순서] }` | 200 정책 목록 | 저장된 정책 집합과 다르면 409 `invalid_state`(`policy_ids`/`not_current`), 중복 400 |
| `GET /alerts/routing/inhibitions` | viewer | - | `[{ inhibition_id, name, enabled, source: [matcher], target: [matcher], equal: [label], version, created_at, updated_at, updated_by_name }]` | ≤ 50 |
| `POST /alerts/routing/inhibitions` (A) · `PUT …/{inhibitionId}` (A) · `DELETE …/{inhibitionId}` (A) | operator | `{ name, enabled?, source(1~8), target(1~8), equal?(≤ 10) }` | 201 · 200 · 204 | 51번째는 400 `limit_exceeded`(`inhibitions`/`max_50`) |
| `GET /alerts/routing/recipients` | viewer(`all` 범위) | - | `{ teams: [{team_id, name, members, channels[], member_email}], users: [{id, name, has_email}] }`(사용자 ≤ 2,000, 넘으면 `truncated`) | 정책 편집기의 조직·사람 선택용(C-284 (5)). 주소는 돌려주지 않고 있는지만 |
| `GET /alerts/routing/history` | viewer | `limit?`(1~200, 기본 50) | `[{ id, object_kind: policy\|inhibition\|policy_order, object_id, name, version, action: created\|updated\|deleted\|reordered, changed_by_name, changed_at }]` 최신순 | `alert_policy_history`. 감사 이벤트는 없다(C-274 (6)) |
| `POST /alerts/routing/preview` | viewer | `{ rule?(저장 전 규칙, POST /alerts/rules와 같이 검증), labels?(≤ 20, 규칙 라벨에 더하거나 대신) }` | `{ results: [{ severity, labels, matched_policies: [{policy_id, name, position, continue}], channels: [{channel_id, source: rule\|policy\|team, policy_id, team_id}], inhibition_rules: [{inhibition_id, name}], inhibited_by: {event_id, rule_id, rule_name, inhibition_id, inhibition_name}\|null, teams: [{team_id, name, source: policy\|owner, policy_id, channels[], member_email, members}], users: [{id, name, source: policy\|team\|subscription, policy_id, team_id}], users_omitted }] }` | 규칙이면 조건의 심각도마다 1건. 조직·사람(C-284 (5)·(6)): 일치 정책의 대상, 규칙 앱을 담당하는 조직(설정의 최소 심각도로 거름), 개인 구독, 사람은 한 번씩 ≤ 100명(나머지는 `users_omitted`), 주소 없음. 발송 때 접근 권한을 다시 확인한다. `instance`·`service`·`host`는 단위마다 달라 `labels`로만. 저장·전송 없음(`x-argos-audit: none`) |

규칙 스키마(JSON, 02 §4.2·운영자 리뷰 YAML 모델과 동일 필드)

```json
{
  "rule_id": "uuid", "name": "p95 지연", "enabled": true, "template_key": "p95_latency",
  "target": {"app_id": 3, "env": "prod", "type": "app|instance|service|ext_host|server|slo|metric", "ids": []},
  "kind": "HTTP", "metric": "response_time_p95",
  "window": "1m", "for": "5m", "evaluation_unit": "app",
  "condition": {"operator": ">=", "warn": 3000, "critical": 10000},
  "recover": {"threshold": 2000, "for": "2m"},
  "min_samples": 20, "no_data": "ignore", "warmup_grace": "3m",
  "active_time": [{"days": ["Mon","Tue","Wed","Thu","Fri"], "from": "00:00", "to": "24:00"}],
  "mute_schedules": [{"cron": "0 2 * * *", "duration": "2h", "reason": "daily batch"}],
  "channels": {"warn": ["ch-slack-ops"], "critical": ["ch-slack-ops", "ch-webhook-sms"]},
  "renotify_interval": "30m", "runbook_url": "https://wiki/runbook/p95",
  "message_template": "{{app}}/{{env}} {{service}} p95 {{value}}ms >= {{threshold}}ms for {{duration}} {{link}}",
  "labels": {"team": "payments"},
  "renotify_max": 0, "on_fire_capture": "none", "declare_incident": "off"
}
```

C-285 규칙 옵션: `renotify_max` 0(무제한)~100(재통지 상한, 통지에 '반복 n회째'), `on_fire_capture` none\|thread_dump\|thread_dump_and_histogram(critical FIRING 진입 때 에피소드당 1회 서버가 행위자 `system`으로 명령, 서버·SLO 규칙은 400 `on_fire_capture`/`not_for_target`), `declare_incident` off\|on_critical(장애 선언, 장애 레인이 처리). 응답에 항상 있다.

`metric`은 F-S31 지표 이름 문자열이다(oasdiff 호환을 위해 열거형이 아니라 string, C-228 (2)). `AlertRuleRef.metric`·`unit`(ms\|seconds\|days\|ratio\|score\|count\|per_second\|per_minute\|state\|factor\|number)은 표시 전용이다. `number`는 `metric_query`의 단위(질의한 메트릭의 단위를 따르는 숫자)다.

범용 메트릭 규칙(ADR-0011 C-292, C-295 (3), 12 §5.13): `metric: "metric_query"`, `target: {"type": "metric", "app_id": null, "env": null, "ids": []}`(앱·환경·ids는 400 `not_for_target`), 그리고

```json
"query": {"name": "argos_integration_status", "filters": {"db_vendor": ["postgresql"]},
          "time_aggregation": "last", "space_aggregation": "max", "group_by": ["db_instance"]}
```

`name` `^[a-z_][a-z0-9_]{0,127}$`(필수), `filters` 키 ≤ 20(`^[a-z_][a-z0-9_]{0,31}$`)·값 1~32개(1~256자, 제어 문자 없음, 예약 키는 엔터티 태그), `time_aggregation` avg(기본)\|min\|max\|sum\|last, `space_aggregation` avg(기본)\|min\|max\|sum\|count, `group_by` ≤ 4(중복·내장 라벨 `app`·`app_group`·`severity`·`rule`·`metric`·`target_type` 불가). 창 1분~24시간(기본 5분), `evaluation_unit: instance`·`on_fire_capture`는 400. 오류 상세: `query`/`required`\|`invalid`\|`not_for_metric`, `query.<field>`/`unknown_field`, `query.name`/`invalid`, `query.filters`/`too_many`, `query.filters.<key>`/`invalid_key`\|`invalid_value`, `query.time_aggregation`·`query.space_aggregation`/`invalid`, `query.group_by`/`too_many`\|`invalid_key`\|`duplicate`\|`reserved_label`, `labels.<key>`/`conflicts_with_group_by`. 응답의 규칙에는 읽기 전용 `evaluation: {state: pending|ok|no_series|group_limit|rule_limit|error, error_code|null: store_unavailable|invalid_query|query_failed|query_timeout|overloaded|rule_limit, message|null, groups, alerting, last_evaluated_at|null, last_attempt_at|null, duration_ms|null, unit|null}`(비활성 규칙·첫 평가 전은 null)이 붙고, 입력에서는 무시한다.

허용 템플릿 변수: `app`, `env`, `instance`, `service`, `host`, `metric`, `value`, `threshold`, `severity`, `duration`, `started_at`, `link`, `runbook`, `rule`, `ack_link`(ACK 대화상자 링크, C-285 (3)), `group`(`metric_query` 알림의 그룹 `key=value, …`, ADR-0011 C-295 (3); 그 알림의 `metric`은 질의한 메트릭 이름), 그리고 `labels.<key>`(통지의 라벨, C-274; `metric_query` 알림은 그룹 키도 라벨). 그 외 참조는 422.

그룹 가산(ADR-0011 C-295 (3)): `GET /alerts/events` 항목과 `AlertEventItem`(대시보드 `firing[]`·`/overview/alerts`)에 `group: {key: value}|null`(`metric_query` 단위의 그룹 값, 규칙의 group_by 순서, untrusted 텍스트), `target.type`에 `metric`(`target.name` = 그룹 텍스트, `id` null), `reason` `target_gone`은 24시간 보고 없는 그룹의 종료에도 쓴다. WS `alert` 푸시는 바꾸지 않는다(`target.type: metric`, `target.name` = 그룹 텍스트).

이벤트·활성 알림 가산(C-285): `GET /alerts/events` 항목에 `held_by_maintenance: {id, name}\|null`(점검 창이 이 전이의 통지를 보류함), `ack_expires_at`(ACKED 행), `reason`에 `unacked`·`ack_expired`, `deliveries[].escalation_step`(1~3\|null). `/overview/alerts`·대시보드 `firing[]` 항목(AlertEventItem)에 `ack_expires_at`·`held_by_maintenance`. 이벤트 API(14 §4.12) 형식에 `maintenance`(detail `{phase: start\|end, window_id, origin}`). 조직 통지 설정(14 §4.14 `PUT /admin/teams/{teamId}/notifications`)에 `escalation`(≤ 2단계, 없으면 유지, `[]`는 삭제). 웹훅 본문 가산: `items[].notice`·`items[].repeat`·`alert.escalation_step`·`ack_link`(12 §5.5).

`labels`(C-274 (1)): 규칙 자체 라벨, ≤ 10개, 키 `^[a-z_][a-z0-9_]{0,31}$`, 내장 라벨 이름(`app`·`env`·`app_group`·`severity`·`rule`·`metric`·`target_type`·`instance`·`service`·`host`)은 400 `labels.<key>`/`reserved_key`, 값 1~64자. 응답은 키 순서로 항상 객체(없으면 `{}`). 웹훅 본문은 `alert.labels`(모든 항목에 공통인 라벨)와 `items[].labels`를 더한다(`schema_version` 1 유지).

### 4.14 관리

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /admin/pending-registrations` | admin | `env?` | `[{ id, name, env, host, first_attempt_at, last_attempt_at, attempts }]` | F-S30 |
| `POST /admin/pending-registrations/{id}/approve` (A) | admin | `{ group?, apdex_t_ms? }` | 201 `{ app, token(1회) }` | 앱 토큰 한도(활성 5개)에 걸리면 승인은 반영된 채 409 `invalid_state`("approved, but no token was issued", details `approval: applied`·`token: not_issued`)(C-231 (8)·C-233 (2)) |
| `POST /admin/pending-registrations/{id}/reject` (A) | admin | - | 204 | |
| `GET /admin/apps/{appId}/tokens` | admin | - | `[{ token_id, prefix(14자: argos_ + 8), created_by, created_at, expires_at, grace_until, revoked_at, last_used_at, state: active\|rotating\|revoked\|expired, instances_using }]` | 원문 없음(SEC-02). 토큰에 이름 없음(C-231 (1)) |
| `POST /admin/apps/{appId}/tokens` (A: `TOKEN_ISSUED`) | admin | `{ expires_in_days?: 365 }` | 201 `{ token_id, token: "argos_..." }` **1회만** | 앱당 활성 5개(rotating 포함) → 409 |
| `POST /admin/tokens/{tokenId}/rotate` (A) | admin | `{ grace_days?: 7 }` | 201 새 토큰 1회 + 구 토큰 `rotating`(만료 시각) | SEC-04. 새 토큰은 이전 토큰의 만료를 이어받는다. 활성 5개면 회전도 409(C-231 (1)) |
| `POST /admin/tokens/{tokenId}/revoke` (A) | admin | `{ reason }` | 204 | 활성 세션 5초 내 종료. 이미 폐기된 토큰 재폐기 409. 만료 잡이 닫는 세션의 종료 사유도 `TOKEN_REVOKED_CLOSE`(프로토콜에 만료 사유 없음, C-231 (1)) |
| `GET /admin/apps/{appId}/config` | admin | - | `{ remote_allowed_keys[](교집합·인스턴스별 차이), current: {key: value}, drift: [{instance_id, key, value}] }` | F-S29 |
| `POST /admin/apps/{appId}/config/changes` (A) | admin | `{ reason(필수, 1KB), changes: {key: value}, targets: {all: true} \| {instance_ids[]} }` | 201 `{ change_id, preview: {diff: [{key, before, after}], rejected_keys_by_instance: [{instance_id, keys[]}]} , status: previewed }` | 하드 캡 밖 키는 미리보기에서 경고, 적용 시 거부로 기록(SEC-23). 오류 코드(C-231 (4)·C-233 (1)): 어느 대상의 `remote-config.allow`에도 없는 키는 422 `remote_key_not_allowed`(키별·대상별 details), 일부 대상만 허용하는 키는 `rejected_keys_by_instance`에 적고 그 대상에는 푸시하지 않음. 원격 변경 자체가 불가한 키(`server.*`·`remote-config.*`·`app.*` 등)·알 수 없는 키·값 오류는 한 400 `invalid_request` 응답에 모은다 |
| `POST /admin/config/changes/{changeId}/apply` (A) | admin | - | 202 `{ status: applying }` | N-25 10초 내 결과 |
| `GET /admin/config/changes/{changeId}` | admin | - | `{ ...change, results: [{ instance_id, status: applied\|rejected\|offline\|pending, rejected_keys[], applied_at }] }` | WS `admin` 토픽으로도 푸시 |
| `POST /admin/config/changes/{changeId}/revert` (A) | admin | `{ reason }` | 201 새 change(이전값) | 한 번의 동작 |
| `GET /admin/apps/{appId}/config/changes` | admin | `cursor`, `limit≤100` | 변경 이력 | |
| `POST /admin/apps/{appId}/kill-switch` (A) | admin | `{ enabled: bool, instance_ids?[], reason }` | 202 | 설정 변경(`argos.enabled`)의 특수 경로. 결과는 config change와 동일 |
| `GET /admin/users` · `POST /admin/users` (A, 조직 지정 시 `TEAM_MEMBERS_CHANGED`) | admin | `{ username, email?, roles[], must_change_password: true, app_access?: { scope, apps?: int[], groups?: string[] }, team_ids?: uuid[] }` | 사용자 행에 `app_access: { scope: all\|listed, apps, groups }`(개인 부여만), `email`(없으면 null), `team_ids`(소속 조직, 이름순) | 초기 비밀번호는 응답 1회 또는 초기화 링크. `app_access` 없으면 `all`(C-276). `email`은 선택·≤ 254자·형식 검사만(400 `email: invalid`, C-284 (4)), `team_ids` ≤ 20(없는 조직 400 `team_ids: not_found`, 가득 찬 조직 400 `limit_exceeded` `team_ids: team_full`) |
| `PATCH /admin/users/{id}` (A: 범위 변경은 `APP_ACCESS_CHANGED`, 이메일은 `USER_EMAIL_CHANGED`, 조직은 `TEAM_MEMBERS_CHANGED`) | admin | `{ roles?, enabled?, permissions?: ["pii.view"], kiosk_session?: {allowed, ip_cidrs[]}, app_access?: { scope: all\|listed, apps?: int[], groups?: string[] }, email?: string(빈 문자열은 지움), team_ids?: uuid[](전체 교체) }` | 200 | 역할·앱 범위 변경 시 세션 폐기(사유 `role_changed`). 앱 범위(C-276): `listed`는 부여한 앱 id와 앱 그룹 이름(1~64자, 그룹은 나중에 든 앱도 포함, 아직 앱이 없는 그룹도 허용)만, 합계 ≤ 500(400 `limit_exceeded`). 관리자에게 `listed`는 400 `invalid_request`(`app_access.scope: admin_all`), `listed` 사용자를 관리자로 올리면 `all`이 된다. 없는 앱 id는 400(`app_access.apps: not_found`), `all`에 부여 목록을 주면 400(`not_allowed_with_all`) |
| `POST /admin/users/{id}/sessions/revoke` (A) · `/password/reset` (A) · `/unlock` (A) | admin | | 204 | |
| `DELETE /admin/users/{id}` (A: `USER_DELETED`) | admin | - | 204 | 행을 익명화·비활성화하고 세션을 폐기한다(자기 자신·마지막 관리자 409). 통지 정책이 그 사용자를 지목하면 409 `invalid_state`(detail `user: in_use`, 메시지에 정책 이름 ≤ 10개), 삭제되면 개인 알림 구독도 지운다(C-284 (7)) |
| `GET /admin/teams` · `POST /admin/teams` (A: `TEAM_CREATED`) | admin | `{ name(1~64자, 대소문자 무시 유일), description?(≤ 256자) }` | 목록 `[{ id, name, description, member_count, service_count, created_at, updated_at }]`(이름순, ≤ 200), 생성은 201 상세 | 조직 ≤ 200(400 `limit_exceeded` `teams: too_many`), 같은 이름 409 `already_exists`(C-284 (1)) |
| `GET /admin/teams/{teamId}` · `PATCH /admin/teams/{teamId}` (A: `TEAM_UPDATED`) · `DELETE /admin/teams/{teamId}` (A: `TEAM_DELETED`) | admin | PATCH `{ name?, description?(빈 문자열은 지움) }` | 상세 `{ team: 목록 행, members: [{ id, username, roles[], enabled, app_scope }], services: { apps: int[], groups: string[] } }`, 삭제 204 | 삭제는 소속·담당 서비스·대시보드 공유를 함께 지우고, 범위가 줄어든 `listed` 구성원의 세션을 폐기(`role_changed`). 통지 정책이 참조하면 409 `invalid_state`(detail `team: in_use`, 메시지에 정책 이름 ≤ 10개, C-284 (7)) |
| `PUT /admin/teams/{teamId}/members` (A: `TEAM_MEMBERS_CHANGED`) | admin | `{ user_ids: uuid[] }`(전체 집합, ≤ 500) | 200 상세 | 없는 사용자 400 `user_ids: not_found`, 이미 조직 20개인 사용자 400 `limit_exceeded` `user_ids: too_many_teams`. 결과 범위(개인 부여 ∪ 조직 담당 서비스)가 달라진 구성원만 세션 폐기(`role_changed`, WS `reauth`), `all`·관리자는 그대로 |
| `PUT /admin/teams/{teamId}/apps` (A: `TEAM_APPS_CHANGED`) | admin | `{ apps?: int[], groups?: string[] }`(사용자 부여와 같은 두 종류, 합계 ≤ 200) | 200 상세 | 없는 앱 400 `apps: not_found`, 그룹 이름 1~64자(앱 없는 그룹 허용, 나중에 든 앱 포함). 결과 범위가 달라진 구성원만 세션 폐기 |
| `GET /teams` | viewer | - | `[{ id, name, description, member_count, mine, app_ids: int[] }]`(이름순, ≤ 200) | 조직 필터·내 조직용(C-284 (3)). `app_ids`는 담당 서비스 중 호출자가 볼 수 있는 앱만(그룹은 지금 기준으로 풂) |
| `GET /admin/teams/{teamId}/notifications` · `PUT …` (A: `TEAM_NOTIFICATION_CHANGED`) | admin | PUT `{ channels?(채널 id ≤ 10), member_email?(기본 false), min_severity?: warn\|critical(기본 warn), include_resolved?(기본 true) }`(없는 필드는 그대로) | `{ team_id, team_name, channels[], member_email, min_severity, include_resolved, updated_at, updated_by_name, members, members_with_email, smtp_configured }` | 조직 통지 설정(C-284 (5), 12 §5.9). 없는 조직 404, 400 `channels`/`too_many`·`invalid_channel_id`·`channel_not_found`, `min_severity`/`invalid`. 바뀐 것이 있을 때만 감사(before/after, 주소 없음). 조직이 쓰는 채널 삭제는 409 `invalid_state`(`channel`/`referenced_by_team`) |
| `GET /account/notifications` · `PUT /account/notifications` (A: `USER_SUBSCRIPTIONS_CHANGED`) | viewer(본인) | PUT `{ subscriptions: [{ kind: app\|group\|my_teams, app_id?, app_group?, min_severity?(기본 warn), include_resolved?(기본 true) }] }`(전체 목록, ≤ 50) | `{ subscriptions: [{kind, app_id, app_group, min_severity, include_resolved, accessible}], smtp_configured, has_email, team_ids[] }` | 내 알림(C-284 (6)). 51개 이상 400 `limit_exceeded`, 볼 수 없는 앱·없는 앱은 400 `subscriptions[i].app_id: not_found`(그룹은 볼 수 있는 앱이 하나도 없으면 `app_group: not_found`), 같은 대상 두 번 `duplicate`. 이미 있던 항목은 접근을 잃어도 그대로 둘 수 있고(`accessible: false`, 보내지 않음) 발송 때마다 다시 확인 |
| `GET /account/email` · `PUT /account/email` (A: `USER_EMAIL_CHANGED`, 실패도) | viewer | PUT `{ current(현재 비밀번호), email?(없거나 빈 문자열이면 지움) }` | `{ email \| null }` | 현재 비밀번호가 틀리면 422 `password_policy`(`current: incorrect`, 로그인 실패처럼 잠금 계산, 잠기면 423), 형식 오류 400 `email: invalid`. 세션은 끝나지 않는다(C-284 (4)) |
| `GET /admin/audit` | admin | `from`, `to`, `actor?`, `action?`, `target_type?`, `target_id?`, `cursor`, `limit≤500` | `[{ ts, actor: {type: user\|system\|agent, id, name}, ip, user_agent, action, target: {type, id, name}, result, before?, after?, request_id, pii_subject? }]` | 읽기 전용(SEC-82). PUT·PATCH·DELETE 없음 |
| `GET /admin/audit/export` (A: `AUDIT_LOG_EXPORTED`) | admin | 같은 필터, `format=csv` | CSV | 분당 10 |
| `POST /admin/privacy/deletions` (A: `PRIVACY_DELETE_REQUESTED`) | admin | 본문 `{ user_id \| ip(정확히 하나), from, to(필수, ≤ 30일), app_id? }` | 202 `{ job_id, status, subject_kind, from, to, app_id, rollups_excluded, notices }` | SEC-33. 대상 값은 요청 본문으로만 받는다(URL·쿼리스트링 금지: 액세스 로그 노출 방지). `DELETE /admin/privacy/subjects`는 제거(1.0 전, 하위 호환 없음, C-241 (3)·C-242 (1)). 롤업 제외 명시. 사용자당 시간당 5회 |
| `GET /admin/privacy/jobs/{jobId}` | admin | - | `{ status: queued\|running\|done\|failed, tables: [{name, mutation_id, done}], rows_affected }` | |
| `GET /admin/settings/retention` · `PUT` (A) | admin | `{ xlog_days, profile_days, stat_raw_days, metric_raw_days, rollup_1m_days, rollup_1h_days, logs_days }`(`logs_days` 1~90, C-280) | | 적용은 다음 TTL 주기 + 러너(N-08). 단축은 확인 필드 |
| `GET /admin/settings/privacy` · `PUT` (A) | admin | `{ default_ip_mode, mask_patterns[], query_string_mode, trusted_proxies[] }` | | 서버 기본값. 에이전트 로컬 설정이 우선(하드 캡) |
| `GET /admin/storage/health` | operator | - | `{ disk: {used_ratio, free_bytes}, parts: [{table, partition, active}], merges, delayed_inserts, rejected_inserts, oldest_unmerged_part_age_s, ttl_last_run_at, dictionary_unresolved, wal: {bytes, segments}, emergency_retention_active, dead_letter: {blocks, bytes} }` | F-S23. dead-letter 경보는 자기 메트릭 `argos_collector_dropped_total{reason=dead_letter}`(C-238 (6)) |
| `GET /about/licenses` | viewer | - | `{ server, ui, agent }` 각 섹션 `{ available, reason?: not_generated\|unreadable, truncated, components: [{name, version, license}] }` | O-L04. 빌드의 목록 파일(`META-INF/argos/licenses/<part>.json`)만 읽고 네트워크 없음. 섹션당 5,000개 상한(C-241 (1)) |
| `GET /about` | viewer | - | `{ version, commit, protocol_version, agent_versions: [{version, count}](많은 순, ≤ 1,000, version null = 보고 없음), uptime_s, support_policy_url, agent_download: { version, tarball_sha256, jar_sha256 }\|null, host_agent_download: { tarball_sha256, otelcol_version }\|null }` | O-R12. C-241 (1). `host_agent_download`(ADR-0011 C-346)는 `/downloads/argos-host-agent.tar.gz`(호스트 에이전트 스크립트 묶음)의 SHA-256과 `install.sh`가 고정한 수집기 버전, 빌드에 없으면 null. `agent_download`(ADR-0011 C-339 (7))는 `/downloads/argos-agent.tar.gz`·`.jar`(로그인 없이 내려주는 같은 버전의 에이전트)의 SHA-256(소문자 16진 64자), 서버 jar에 에이전트 묶음이 없으면 null. 설치 안내가 `sha256sum -c`와 `install.sh --jar-sha256`에 쓴다 |

### 4.15 수집 상태 (F-S10)

| 메서드·경로 | 역할 | 파라미터 | 응답 | 소스 |
|---|---|---|---|---|
| `GET /apps/{appId}/collection-health` | viewer | `from`, `to` | `{ agent_drops: {ts[], value[]}, server_drops: {...}, server_drops_quota: {...}, excluded: {ts[], value[], by_reason}, ingest_lag_s: {...}, late_rows, clock_skew: [{instance_id, skew_ms}], outages: [{from, to, reason: server_down\|session_lost\|queue_overflow}](인스턴스의 `session_lost` 구간은 첫 DOWN·보관·삭제에서 끝난다. DOWN 뒤 같은 에이전트 프로세스가 돌아오면 재접속까지, 12 §4.2, ADR-0011 C-345 (4)), pauses: [{instance_id, from, to, cause: gc_pressure\|stall\|command, max_pause_ms?}](가산, C-320: 바쁨(BUSY)만으로 된 구간. 수집 중단이 아니라 앱 정지이므로 `outages`와 따로. `outages[]`를 내는 다른 응답의 `meta`에도 같은 `pauses[]`를 가산), per_instance: [{instance_id, drops, excluded, skew_ms, lag_s}] }` | 자기 메트릭(ClickHouse `metric` 테이블의 `argos_*` 시리즈) + 세션 이벤트 |
| `GET /server/health` | viewer | - | 전체 현황용 요약(4.2 `server`와 동일) | |

### 4.16 Actuator

| 경로 | 인증 | 내용 |
|---|---|---|
| `GET /actuator/health` | 없음 | `{ status }`만(`show-details: never`) |
| `GET /actuator/info` | 관리 포트(8081, 127.0.0.1), `/actuator/prometheus`와 같은 베어러 메트릭 토큰(`argos.metrics.token` 또는 `argos.metrics.token-file`) + IP 허용 목록(`argos.metrics.allow-cidrs`). 허용 목록 밖 403, 토큰 없음·불일치 401(`ManagementAccessFilter`) | `{ version, commit, protocol }`만(기본 contributor 끔) |
| `GET /actuator/prometheus` | 관리 포트(`management.server.port`), 전용 베어러(`argos.metrics.token-file` 또는 `ARGOS_METRICS_TOKEN`) + IP 허용 목록(`argos.metrics.allow-cidrs`) | OpenMetrics. 02 §7 명명 규약 |
| 그 외 | 비활성(404) | env·heapdump·threaddump·loggers |

### 4.17 CSV 내보내기 (DSN-14-12, SEC-63)

- `x-argos-csv: true`인 목록 엔드포인트(트랜잭션 검색, 서비스·SQL·외부·에러 통계, 인스턴스 비교, 알림 이력, 감사 로그)에 `format=csv`.
- 응답 `text/csv; charset=utf-8`, UTF-8 BOM, `Content-Disposition: attachment; filename="argos-<resource>-<from>-<to>.csv"`.
- 모든 셀을 큰따옴표로 감싸고, 값이 `=`, `+`, `-`, `@`, 탭, CR로 시작하면 `'`를 접두한다. 개행은 `\n`으로 치환.
- 행 상한 10,000(초과 시 400 `limit_exceeded`, UI 안내). 시각은 `tz` 파라미터가 있으면 그 시간대 + 오프셋 표기, 없으면 UTC.
- 감사 이벤트 `EXPORT_CSV`(화면·필터·행 수, C-106 (7))를 남긴다(SEC-80). 분당 10/사용자.

### 4.18 사용자 정의 대시보드 (F-U15, C-266)

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /dashboards` | viewer | - | `[{ dashboard_id, title, description, visibility: private\|shared\|team, team_ids[], owner_id, owner_name, can_edit, revision, widget_count, created_at, updated_at, updated_by_name }]` 수정 최신순 | 내 것 + 공유된 것 + 내 조직에 공유된 것(관리자는 조직 공유 전부, C-284 (3))만(남의 비공개는 관리자에게도 안 보임), 500행(`meta.truncated`). 정의는 싣지 않음. 소스 PG `dashboards`·`dashboard_teams` |
| `POST /dashboards` (A: `none`) | viewer | `{ title(1~120), description?(≤500, 줄바꿈 허용), visibility?: private(기본)\|shared\|team, team_ids?(team이면 1~10개 필수, 아니면 비우거나 생략), definition }` | 201 대시보드(아래 `GET` 구조) | 소유자 = 호출자. 사용자당 100개(넘으면 409 `invalid_state`, detail `dashboards: too_many`) |
| `GET /dashboards/{dashboardId}` | viewer | - | `{ ...목록 행, definition_version, definition }` | id는 UUIDv4(형식 오류 400 `invalid_request` detail `invalid_format`). 없거나 남의 비공개면 404 `not_found`(관리자 포함, 존재를 숨김). `team` 대시보드는 지정 조직 구성원·소유자·관리자만, 그 밖은 404. `team_ids` 검사: `team`에 없음 400 `team_ids: required`, 다른 공개 범위에 있음 400 `not_allowed`, 없는 조직 400 `not_found`, 10개 초과 400 `limit_exceeded` |
| `PUT /dashboards/{dashboardId}` (A: `none`) | viewer(객체: 소유자·admin) | `{ title, description?, visibility, team_ids?, definition, revision }` 전체 교체 | 200 대시보드(`revision` + 1) | 소유자도 관리자도 아니면 403 `not_owner`. 읽은 뒤 다른 저장이 먼저면 409 `invalid_state`(detail `revision: conflict`)이고 아무것도 바꾸지 않는다(낙관적 동시성) |
| `DELETE /dashboards/{dashboardId}` (A: `none`) | viewer(객체: 소유자·admin) | - | 204 | 403 `not_owner`, 404 |
| `POST /dashboards/{dashboardId}/duplicate` (A: `none`) | viewer | `{ title? }`(본문 생략 가능, 없으면 원본 제목) | 201 사본(호출자 소유, 비공개, revision 1) | 읽을 수 있는 대시보드만(404). 사용자당 100개 |

정의(`definition`, 15 §9.14) 형식 1: `{ version: 1, variables: { apps: [app_id](≤20, 중복 없음), env: string|null, instance: instance_id|null }, widgets: [{ id([A-Za-z0-9_-]{1,32}, 유일), type, title(≤120), x(0~11), y(0~199), w(2~12, x + w ≤ 12), h(1~4, 4.28의 뷰 위젯 4종은 1~8), options }] }`. 위젯 ≤ 50(넘으면 400 `limit_exceeded`), 압축 UTF-8 JSON ≤ 256 KiB(넘으면 400 `payload_too_large`; 요청 본문 상한도 256 KB, 7.2). `options`는 종류마다 닫힌 필드 집합이며 모르는 필드·종류·값은 필드별 detail의 400 `invalid_request`(경로 표기 `definition.widgets[2].options.series`):

| 종류 | `options` |
|---|---|
| `timeseries` | `{ source: app, app, series: [](1~4, 4.4 `data.series` 이름: tps·count·avg_ms·p95_ms·p99_ms·error_rate·active·cpu·system_cpu·heap_used·heap_max·gc_pause_ms·tomcat_busy_ratio·pool_usage_ratio·ext_time_ms·ext_errors), instance? }` 또는 `{ source: instance, instance, metrics: [](1~8, 4.10 이름 목록의 시리즈 이름, ≤256자) }` |
| `number` | `{ app, metric(4.4 `data.tiles`: tps·count·avg_ms·p95_ms·p99_ms·error_rate·active), warn?, critical?, direction?: above(기본)\|below }`(나쁜 방향으로 warn이 critical보다 먼저) |
| `toplist` | `{ app, stats: services\|sql\|external, sort(4.8 그 목록의 정렬 필드), limit(1~20) }` |
| `table` | `{ app, stats: services\|sql\|external\|errors, sort, limit(1~50) }` |
| `xlog`·`active` | `{ app }`(앱 하나, `$apps`면 첫 앱) |
| `alerts` | `{ app?: …\|null }`(null = 모든 앱, 환경 변수를 필터로) |
| `note` | `{ text(≤2,000, 일반 텍스트) }` |

`app`은 앱 id 또는 변수 `$apps`, `instance`는 인스턴스 id 또는 `$instance`다. 위젯 데이터는 기존 조회 API(4.4·4.5·4.8·4.9·4.10·4.13 `/overview/alerts`)를 그대로 부르며 자유 쿼리 언어는 없다(01 §6.4). 앱·인스턴스 id의 존재는 검사하지 않는다(삭제된 앱의 위젯은 데이터 없음으로 보인다). 정의의 모든 문자열과 `title`·`description`·`owner_name`은 사용자 입력이므로 클라이언트는 텍스트로만 렌더한다(`x-argos-untrusted`, 16 §9). 대시보드는 수집·알림·접근을 바꾸지 않는 보기라 변경은 감사하지 않는다(`x-argos-audit: none`, 16 §11.1 닫힌 목록, C-238 (5)).

### 4.19 리포트 (F-S12, C-275)

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /reports` | viewer | `app?`(그 앱의 리포트), `all_apps?`(true = 모든 애플리케이션 리포트만), `kind?: daily\|weekly`, `from?`·`to?`(기간 시작이 [from, to)), `limit?`(1~200, 기본 50), `cursor?`, `team?`(조직 id\|`mine`: 앱·`all_apps` 없이 그 조직 앱의 리포트만, C-284 (3)) | `[{ report_id, kind, app_id\|null, app_name, env, period_from, period_to, timezone, first_day, last_day, created_at, created_by_name(예약이면 null), schedule_id, schedule_name }]` 생성 최신순, `meta.next_cursor` | 본문(스냅숏)은 싣지 않음. 커서는 키셋 `(created_at, id)`(2.3). 볼 수 없는 앱의 리포트는 목록에서 빠짐(AppAccessPolicy). 소스 PG `reports` |
| `POST /reports` (A: `none`) | viewer | `{ app_id?, env?(app_id 없을 때만, ≤ 32자), kind: daily\|weekly, day?(yyyy-MM-dd, 표시 시간대의 그 날 또는 그 주의 아무 날) }` | 201 `{ summary, body, deliveries: [] }` | 무거운 버킷(분당 10건, 2.7). 기간이 끝나지 않았으면 400 `invalid_request`(detail `day: not_complete`), 시작이 62일보다 오래면 `day: too_old`, 알 수 없는 필드는 `<field>: unknown_field`, 없는 앱 404. `day`가 없으면 마지막으로 끝난 기간(어제·지난주). 스냅숏을 저장하고 돌려준다 |
| `GET /reports/{reportId}` | viewer | - | `{ summary, body, deliveries: [{ delivery_id, report_id, channel_id, channel_name, channel_type, status: pending\|sent\|failed\|dropped, attempt, status_code, error, created_at, updated_at, period_from, period_to }] }` | 저장된 스냅숏 그대로(다시 계산하지 않음). id는 UUIDv4, 없으면 404 |
| `GET /reports/schedules` | viewer | - | `[{ schedule_id, name, app_id\|null, app_name, app_deleted, env, kind, send_time(HH:mm), weekday(1=월~7), timezone, channels: [{ channel_id, name, type, available }], enabled, next_send_at, last_run_at, last_status: ok\|build_failed\|null, last_report_id, last_delivery: { <status>: count }, updated_at, updated_by_name }]` 이름순 | 최대 50. `last_delivery`는 마지막 리포트의 발송 상태별 수 |
| `POST /reports/schedules` (A: `none`) | operator | `{ name(1~120), app_id?, env?, kind, send_time?(기본 08:00), weekday?(기본 1), channel_ids: [UUID](1~10, 기존 알림 채널), enabled?(기본 true) }` | 201 예약 | 50개면 409 `invalid_state`(detail `schedules: too_many`). 필드마다 400 detail(`name: required\|too_long\|control_characters`, `send_time: invalid_value`, `weekday: out_of_range`, `channel_ids: required\|too_many\|duplicate\|invalid_value\|not_found`, `app_id: not_found`, `env: not_allowed_with_app`). 저장 시 최근 발송 기간을 보낸 것으로 표시해 다음 발송 시각부터 보낸다 |
| `GET /reports/schedules/{scheduleId}` | viewer | - | 예약 1개 | 404 |
| `PUT /reports/schedules/{scheduleId}` (A: `none`) | operator | 생성과 같은 본문(전체 교체) | 200 예약 | 바꿔도 지난 기간을 곧바로 보내지 않음 |
| `DELETE /reports/schedules/{scheduleId}` (A: `none`) | operator | - | 204 | 만든 리포트는 남는다(`schedule_id` NULL) |
| `GET /reports/schedules/{scheduleId}/deliveries` | viewer | - | 발송 행 최신 100개 | |

스냅숏(`body`, 형식 1, `ReportBody`): `{ schema_version: 1, kind, scope: { app_id\|null, app_name, env }, period·previous: { from, to, timezone, first_day, last_day }, transaction_kind: "HTTP", kpis: { requests·errors: { current, previous }(정수), error_rate·p95_ms·apdex·outage_minutes: { current, previous }(null 가능) }, trend: { bucket: 1h\|1d, buckets: [{ from, to, requests, errors, error_rate, avg_ms }] }, apps: [{ app_id, app_name, env, requests: {current, previous}, errors, error_rate, p95_ms, outage_minutes, alerts }], top_services: [{ service_id, service, requests, errors, error_rate, sum_ms, avg_ms, p95_ms, apdex }], top_sql: [{ sql_id, sql_normalized, sql_truncated, db_name, count, errors, sum_ms, avg_ms, p95_ms }], top_errors: [{ group_id, error_class, message_pattern, count, is_new, regressed, first_seen, last_seen }], top_hosts: [{ host_id, host, count, errors, timeouts, connect_failures, sum_ms, avg_ms, p95_ms }], alerts: { critical, warn, previous_total, top_rules: [{ rule_id, name, firings }], avg_time_to_ack_s, avg_time_to_resolve_s, open }, deploys: [{ ts, app_id, app_name, version, title }], notes: { retention_exceeded, apps_truncated, services_truncated, trend_unavailable } }`. 값은 원값(비율 0.0123 = 1.23 %, ms, 분)이고 변화·반올림·색은 보여 주는 쪽이 15 §13.1 규칙으로 계산한다. 모든 애플리케이션 리포트는 `p95_ms`·`apdex`가 null(앱 사이에 합칠 수 없음)이고 `apps`에 앱별 요약 행(요청 많은 순, ≤ 500)이 있으며 상위 목록은 비어 있다. 앱 하나는 `apps`가 비어 있다. 상위 목록은 각 ≤ 5: 서비스는 총 시간 순·요청 30건 이상, SQL은 총 시간 순, 에러 그룹은 건수 순(무시 상태 제외, 신규·회귀 표시), 외부 호스트는 에러 있는 호스트 먼저(에러 → 시간) 다음 시간 순. 수집 문자열(`app_name`·`env`·`service`·`sql_normalized`·`db_name`·`error_class`·`message_pattern`·`host`·`version`·`title`·규칙 `name`)은 `x-argos-untrusted`. 사용자 ID·IP·바인드 값은 넣지 않는다. 기간·발송·정리 규칙은 12 §5.7. 감사 이벤트 없음(`x-argos-audit: none`, 16 §11.1 닫힌 목록): 리포트와 예약은 수집·알림·접근을 바꾸지 않는다.

### 4.20 로그 (F-S13, ADR-0010 C-280 (7))

뷰어 이상, 앱 범위(C-276 `AppAccessPolicy.check`: 숨김 앱은 404). 원천 ClickHouse `logs`(13 §3.6) + 인스턴스 이름(PG). 범위 ≤ 24시간, 쿼리 타임아웃 10초.

| 메서드·경로 | 본문·질의 | 응답 |
|---|---|---|
| `POST /apps/{appId}/logs/search` | `{ from, to, filters?: { env, instance_id[], level[](ERROR·WARN·INFO), logger(접두), q, match: token(기본)·substring, tx_id, trace_id, source[]?(≤ 20, C-340), file?(접두, C-340) }, cursor?, limit?(기본 100, ≤ 500) }` | `{ data[{ ts, app_id, env, instance_id, instance, level, logger, thread, message, tx_id, trace_id, exception_class, stack, truncated, mdc{}, source, host_entity_id, host, file, attributes{} }], meta{ shown, total, next_cursor, range, source } }`, 최신순 키셋 페이지(커서는 요청 값의 SHA-256 범위에 묶임) |
| `POST /apps/{appId}/logs/histogram` | 같은 `from`·`to`·`filters` | `{ step_seconds, buckets[{ ts, error, warn, info }] }`, 버킷 약 60개(10·30초·1·5·10·15·30분·1시간에서 고름, 빈 버킷은 생략) |
| `GET /apps/{appId}/logs/loggers` | `from`, `to`, `env?` | `{ loggers[{ logger, count }] }` 상위 200 |
| `GET /traces/{traceId}/logs` | 범위(트레이스 화면이 보내는 시각 창, ≤ 24시간) | 트레이스의 줄 ≤ 1,000(보이는 앱의 줄만) |
| `POST /apps/{appId}/logs/export` (A: `EXPORT_CSV`) | 검색과 같은 본문 | CSV(4.17, 행 ≤ `CsvExport.MAX_ROWS`, 레이트 버킷 HEAVY), 열에 `source`·`host`·`file` |
| `POST /logs/search` (C-340) | 앱 검색 본문 + `filters.app_id[]?`·`host_entity_id[]?`(부호 없는 10진 문자열) | 앱 검색과 같은 행. 보는 앱의 줄과 보는 호스트의 줄(앱 0)을 함께, 필터가 있으면 그중 보는 것만(보지 않는 값은 아무것도 고르지 않음). `host_entity_id`는 그 호스트의 줄과 함께 그 호스트에서 도는 인스턴스(엔터티 관계 `runs_on`, 호스트당 최대 100개)의 Java 줄도 고른다(ADR-0011 C-345 (6)). 그 인스턴스의 앱을 볼 때만이고, `app_id` 필터와 함께 주면 둘 중 하나에 맞는 줄 |
| `POST /logs/histogram`·`POST /logs/export`(A: `EXPORT_CSV`, 대상 앱 0) (C-340) | 같은 본문 | 앱 경로와 같은 응답 |
| `GET /logs/facets` (C-340) | `from`, `to` | `{ sources[{ value, count }], hosts[{ entity_id, name, count }], files[{ value, count }], truncated }` 각 상위 200(보는 범위 안) |

- 검색어: `match=token`은 공백·구두점으로 나눈 단어(≤ 8개)마다 `hasTokenOrNull(message, w)`(대소문자 구분, 인덱스 사용), `substring`은 `positionCaseInsensitiveUTF8(message, q) > 0`(인덱스 없이 범위 안을 읽는다).
- 화면의 10초 자동 새로고침이 검색·막대를 다시 부르므로 검색은 레이트 버킷 HEAVY가 아니다(조회 타임아웃·범위·행 상한으로 제한). 내보내기만 HEAVY.
- 메시지·스택·MDC·로거·스레드는 수집 텍스트다(`x-argos-untrusted`, UI는 텍스트로만 렌더). C-340의 `source`·`host`·`file`·`attributes` 값도 같다.
- 호스트 로그(ADR-0011 C-340, docs/27 3.3.10): Java 줄은 `source = java`, `host_entity_id`·`host`·`file`은 null, `attributes`는 빈 맵. 호스트 줄은 `app_id = 0`·`instance_id = 0`이고 호스트 엔터티 가시성(C-289, 팀)을 따른다. 앱 경로는 `app_id`·`host_entity_id` 필터를 400 `filter_invalid`(`not_applicable`)로 거부한다. 커서는 범위·원천·파일까지 묶는다.
- 보존: `GET/PUT /admin/settings/retention`에 `logs_days`(1~90) 추가.

### 4.21 SLO (ADR-0010 C-285 (9))

뷰어 읽기, 운영자 쓰기. 앱 범위(C-276 `AppAccessPolicy`: 볼 수 없는 앱의 SLO와 `app` 질의는 404, 목록에서 빠짐). 상태 값은 서버가 1분마다 `app_stat_1m/1h`·`service_stat_1m/1h`로 계산한 것이다(12 §5.10). 비율은 0..1(`budget_remaining`은 초과 시 음수), 목표는 퍼센트, 소진 속도는 배수. 요청이 필요한 값은 요청이 없으면 null(데이터 없음).

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /slos` | viewer | `app?`, `team?`(조직 id\|`mine`: 그 조직이 담당 조직인 SLO와 그 조직 담당 서비스의 SLO, C-284 (3)), `state?: healthy\|at_risk\|exhausted\|no_data` | `[Slo]` 소진 → 위험 → 정상 → 데이터 없음, 앱·이름순. `Slo` = `{ id(정수), name, description, app_id, app_name, app_env, service_id\|null(문자열 키), service_name, env, sli_type: availability\|latency, latency_threshold: apdex_t\|apdex_4t\|null, target_percent, window_days, team_id, team_name, max_burn_rate, status: { state, sli, total, good, bad, allowed_bad, budget_remaining, burn_rates: { 5m, 30m, 1h, 6h, 24h }, window_from, window_to, evaluated_at\|null }, created_at, updated_at }` | `x-argos-limits` rows 500, timeout 10초. `meta.truncated`. 모르는 조직 400 `filter_invalid`(`team: not_found`) |
| `POST /slos` (A: `SLO_CREATED`) | operator | `{ name(1~100, 한 줄), description?(≤ 1,000), app_id, service_id?(문자열 키), env?(앱의 env), sli_type, latency_threshold?(latency면 필수, availability면 금지), target_percent(90~99.99, 소수 둘째 자리), window_days: 7\|28\|30, team_id? }` | 201 `Slo`(곧바로 계산한 상태 포함) | 필드마다 400 detail(`unknown_field`, `name: length\|invalid`, `target_percent: out_of_range`, `window_days: unsupported_value`, `latency_threshold: required\|not_for_availability`, `env: not_the_app_env`, `service_id: not_found`, `team_id: not_found`, `app_id: not_found`), 상한 400 `limit_exceeded`(`slos: too_many` 500, `too_many_for_app` 50), 이름 중복 409 `already_exists`(`name: taken`), 볼 수 없는 앱 404 |
| `GET /slos/{sloId}` | viewer | - | `{ slo: Slo, rules: [{ id, name, metric: slo_burn_rate\|slo_budget_remaining, enabled, window, operator, warn, critical }], apdex_t_ms }`(지연 SLI면 지금 적용 중인 Apdex T) | rows 1, timeout 10초. 없거나 숨김 앱이면 404 |
| `GET /slos/{sloId}/series` | viewer | - | `{ from, to, step_seconds: 3600, points: [{ ts, total, bad, sli, budget_remaining }] }`(SLO 창의 시간마다, 오래된 순, 예산은 창 시작부터 누적한 나쁨을 창 전체 허용 나쁨으로 나눔) | `x-argos-limits` range 30d, rows 721, timeout 10초 |
| `PUT /slos/{sloId}` (A: `SLO_CHANGED`) | operator | 생성과 같은 본문(전체 교체) | 200 `Slo` | 앱은 바꿀 수 없다(400 `app_id: immutable`). 연결된 소진 속도 규칙 임계가 새 최대 소진 속도를 넘으면 400 `target_percent: rule_threshold_above_max_burn_rate` |
| `DELETE /slos/{sloId}` (A: `SLO_DELETED`, `RULE_DELETED`) | operator | - | 204 | 연결된 알림 규칙도 soft 삭제(알림 이력은 남음) |
| `POST /slos/{sloId}/alert-rules` (A: `RULE_CREATED`) | operator | - | 201 `{ created: [{ kind: fast\|slow, rule_id, name }], skipped: [{ kind, reason: exists\|threshold_above_max_burn_rate }] }` | 빠름(`slo_burn_rate` 1h, critical > 14.4)·느림(6h, warn > 6)을 규칙 API와 같은 검증·이력으로 만든다. 채널 없음 |

알림 규칙(4.13)의 `target.type`에 `slo`(`ids` = SLO id 하나), 지표에 `slo_burn_rate`(단위 `factor`)·`slo_budget_remaining`(단위 `ratio`)이 더해진다. `AlertRuleRef.unit`·`AlertTarget.type` 열거에도 `factor`·`slo`가 더해진다.

### 4.22 장애 (ADR-0010 C-285 (8))

뷰어 읽기, 운영자 선언·수정·노트·알림 연결, 관리자 삭제. 보는 범위: 연결 앱 중 하나라도 볼 수 있으면 보이고, 앱 없는 장애는 `all` 범위만. 그 밖은 404 `not_found`(C-276, 없는 장애와 같다). 보이는 장애의 숨긴 앱은 `restricted_apps` 개수로만 나오고, 숨긴 앱의 알림·이벤트·명령·증거는 응답에 없다. 운영자 텍스트(제목·영향·노트·요약·원인·사후 분석)는 평문(줄바꿈 보존, HTML 아님)이다. `Incident` = `{ incident_id, number, name: "INC-<n>", title, severity: SEV1|SEV2|SEV3|SEV4, status: active|stable|resolved, commander_id|null, commander_name|null, declared_by|null, declared_by_name|null, source: manual|alert|auto, source_event_id|null, started_at, stable_at|null, resolved_at|null, reopen_until|null(해결 + 7일), impact|null, customer_impact_start|null, customer_impact_end|null, summary|null, root_cause|null, postmortem|null, apps: [{ app_id, name, env, deleted }], restricted_apps, channels: [{ channel_id, name }], alert_count, note_count, created_at, updated_at, updated_by_name|null }`. 목록 행 `IncidentSummary`는 텍스트·채널을 뺀 같은 필드.

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /incidents` | viewer | `status?`(쉼표 목록 `active,stable,resolved,open`: open = active+stable), `severity?`, `app?`(그 앱이 연결된 장애, 숨김 앱이면 404), `team?`(조직 id\|`mine`, C-284 (3): 조직 담당 앱이 연결된 장애, 앱 없는 장애 제외), `from?`·`to?`(시작 시각), `alert_event?`(그 알림이 연결된 장애), `cursor?`, `limit?`(기본 50, ≤ 200) | `[IncidentSummary]` 시작 최신순, `meta.next_cursor` | rows 200, timeout 10초 |
| `GET /incidents/stats` | viewer | `team?` | `{ severities: [{ severity, last_30d, last_90d }], resolved_30d, mttr_30d_s\|null, resolved_90d, mttr_90d_s\|null, active, stable }`(최근 N일에 시작한 장애, 평균 해결 시간 = 해결된 건의 시작 → 해결 평균 초) | range 90d, timeout 10초 |
| `GET /incidents/open-count` | viewer | - | `{ active, stable }`(볼 수 있는 진행 중 장애, 조직 필터 없음: 셸 상단 배지) | |
| `GET /incidents/commanders` | operator | - | `[{ id, name }]` 활성 운영자·관리자 이름순 ≤ 2,000 | 지휘자는 장애를 볼 수 있어야 한다(저장 때 검사) |
| `POST /incidents` (A: `INCIDENT_DECLARED`) | operator | `{ title?(1~200), severity?, app_ids?(≤ 20), commander_id?(기본 호출자), started_at?(기본 알림 시각 또는 지금, 30일 전까지, 미래 불가), impact?(≤ 2,000), customer_impact_start?, customer_impact_end?, channel_ids?(≤ 10), alert_event_id? }`. `alert_event_id`가 있으면 그 알림을 연결하고 제목(규칙 이름)·심각도(critical SEV2, warn SEV3)·앱·시작의 기본값이 된다. 없으면 `title`·`severity` 필수 | 201 `Incident` | 볼 수 없는 앱·알림은 404, 앱 없는 장애를 `listed`가 선언하면 403 `forbidden`(`app_access: all_required`), 진행 중 100건이면 400 `limit_exceeded`(`incidents: too_many_open`), 지휘자 400 `commander_id: not_found\|inactive\|role_too_low\|no_access`. 선언은 고른 채널과 담당 조직에 통지(12 §5.11) |
| `GET /incidents/{incidentId}` | viewer | - | `Incident` | rows 1 |
| `PATCH /incidents/{incidentId}` (A: `INCIDENT_UPDATED`) | operator | `{ title?, severity?, status?, commander_id?, started_at?, impact?, customer_impact_start?, customer_impact_end?, summary?(≤ 20,000), root_cause?, postmortem?, app_ids?, channel_ids? }`. 없는 필드는 그대로, 빈 문자열은 선택 텍스트·시각을 비운다. `app_ids`는 볼 수 있는 앱 부분을 바꾸고 숨긴 앱은 남는다 | 200 `Incident` | 상태: active ↔ stable, → resolved, resolved → active(7일 안) 그 밖 409 `invalid_state`(`status: not_allowed`·`reopen_window_passed`·`conflict`), 재개 시 100건 상한. 상태·심각도 변경은 통지 |
| `DELETE /incidents/{incidentId}` (A: `INCIDENT_DELETED`) | admin | - | 204 | 노트·연결 함께 삭제 |
| `GET /incidents/{incidentId}/timeline` | viewer | - | `[IncidentTimelineEntry]` 시각순: `{ entry_id, ts, type: note\|incident\|alert\|event\|command\|evidence\|database(C-326: 인시던트의 알림·앱이 닿는 DB의 역할 전환·계획 비용 변화·클라우드 이벤트·설정 변경·데드락·DB 알림, `kind` = 그 종류, `title` = DB 이름, `detail.entity_id`), kind, text\|null(노트), author_id, actor, app_id, app_name, instance_id, instance_name, rule_id, rule_name, severity, from_state, to_state, event_id, command_id, status(명령), title·version(이벤트), detail: {문자열 맵} }`. `meta.from`·`to` = 읽기 전용 원천의 창 [시작 − 30분, 해결(또는 지금) + 10분] | rows 5,000(`meta.truncated`), timeout 10초. 명령은 종류·행위자·상태만(결과 본문 없음) |
| `POST /incidents/{incidentId}/notes` (A: `INCIDENT_UPDATED`) | operator | `{ text(1~4,000), ts?(기본 지금, 시작 24시간 전까지 소급, 미래 불가) }` | 201 `IncidentTimelineEntry` | 1,000개면 400 `limit_exceeded`(`notes: too_many`) |
| `DELETE /incidents/{incidentId}/notes/{noteId}` (A: `INCIDENT_UPDATED`) | operator | - | 204 | 작성자·관리자만(403 `not_owner`) |
| `GET /incidents/{incidentId}/alerts` | viewer | - | `[IncidentLinkedAlert]` `{ event_id, event_ts, rule_id, rule_name, app_id, app_name, env, target_kind, target_name, instance_id, severity, auto, attached_at, attached_by_name, current_state, current_ts }`(같은 규칙·대상의 마지막 전이 상태) | rows 500 |
| `POST /incidents/{incidentId}/alerts` (A: `INCIDENT_UPDATED`) | operator | `{ event_id }` | 204(이미 연결이면 변화 없음) | 볼 수 없는 알림 404, 500개면 400 `alerts: too_many` |
| `DELETE /incidents/{incidentId}/alerts/{eventId}` (A: `INCIDENT_UPDATED`) | operator | - | 204 | 연결 안 됐거나 볼 수 없으면 404 |
| `GET /incidents/{incidentId}/changes` | viewer | - | `[IncidentChange]` `{ change_id, ts, kind: deploy\|config\|kill_switch\|agent_restart\|instance_down\|retention_emergency\|disk, app_id, app_name, instance_id, instance_name, version, actor, rule_id, rule_name, seconds_before }` 가까운 순. `meta.from`·`to` = 시작 전 60분 | range 1h, rows 200. 증상(응답 시간·에러) 없음 |
| `GET /incidents/{incidentId}/postmortem/draft` | viewer | - | `{ text }`(평문, Markdown 제목) | 수집 텍스트 없음(SEC-39) |
| `GET /incidents/{incidentId}/postmortem.md` | viewer | - | `text/markdown` 첨부 `INC-<n>-postmortem.md`, `Cache-Control: no-store`(`<`·`>` 이스케이프) | OpenAPI 린트 규칙 7의 내려받기 예외(`BINARY_DOWNLOADS`) |

웹훅 본문(16 §8.4)은 `alert.kind`에 `incident`가 더해진다(장애 통지: `items` 빈 배열, `alert.labels` = `incident`·`incident_severity`·`incident_status`, schema_version 1 가산).

### 4.23 엔터티 카탈로그 (ADR-0011 C-288·C-289·C-295 (1)·C-301)

엔터티(서비스·인스턴스·호스트·데이터베이스)와 관계를 읽는다. 엔터티 id는 `xxh3_64(kind + ":" + identity_key)`의 부호 없는 10진 문자열(`^[0-9]{1,20}$`, C-175)이다. 보는 범위는 C-289(16 §7.11): `all` 범위(관리자 포함)는 전부, `listed` 사용자는 볼 수 있는 앱의 서비스·인스턴스, 그 인스턴스의 호스트, 볼 수 있는 서비스가 쓰거나(`uses`) 자기 조직에 배정된 데이터베이스(클러스터 소속 `member_of` 한 단계 포함)만 본다. 볼 수 없는 엔터티는 없는 엔터티와 같은 404 `not_found`이고 목록·관계에서는 말없이 빠진다. 서버 메모리 카탈로그만 읽는다(`x-argos-source: memory:entity_catalog`). 이름·주소·태그·별칭은 수집·운영자 텍스트(`x-argos-untrusted`, 평문 렌더).

`Entity` = `{ id, kind: service|instance|host|database(그 밖의 종류는 OpenAPI enum: network_device·aws_resource(C-347, 연결의 `teams`로만 보임) 등), name, identity_key(service app:<app_id>, instance instance:<instance_id>, host 정규화 호스트 이름, database vendor://host:port[/SERVICE]), env|null, tags: {키: 값}(계산 예약 키 env·team·service·instance·host·db_instance·db_vendor·version + 수집·운영자 태그, 조직 여럿은 이름순 ", " 연결), teams: [{ id, name }], app_id|null, instance_id|null, sources: [agent|discovery|integration|admin], monitored(integration 출처), aliases: [{ identity_key, source: admin|integration }], member_of: [{ id, name }](DB 인스턴스의 클러스터), member_count(클러스터의 멤버 수), used_by_count(DB: 그 DB를 쓰는 서비스 중 호출자가 볼 수 있는 수, 다른 종류 0), used_by: [{ id, kind: service, name, env, app_id }](그중 이름순 처음 3개, 데이터베이스 목록이 행마다 관계를 따로 읽지 않게), first_seen, last_seen }`. `EntityDetail` = `Entity` 필드 + `operator_tags: {키: 값}`, `assigned_teams: [{ id, name }]`.

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /entities` | viewer | `kind?`, `q?`(이름·정체성 부분 일치, 대소문자 무시, ≤ 128자), `tag=key:value` 반복(≤ 10, 키마다 모두 만족·한 키의 값들은 OR, `key:`는 키 존재, `team:<이름>`은 조직 중 하나), `team?`(조직 id\|`mine`), `app_id?`, `instance_id?`, `cursor?`, `limit?`(기본 50, ≤ 200) | `[Entity]` (kind, 이름, id) 순, `meta.next_cursor`·`truncated` | rows 200. 잘못된 kind·tag·team은 400 `filter_invalid` |
| `GET /entities/{entityId}` | viewer | - | `EntityDetail` | 잘못된 id 400 `invalid_request`(`entityId/invalid`) |
| `GET /entities/{entityId}/relations` | viewer | - | `[EntityRelation]` `{ relation: instance_of\|runs_on\|uses\|hosted_on\|calls\|member_of, direction: out\|in(out: 이 엔터티가 출발점), entity: Entity, source, first_seen, last_seen }`. 관계·상대마다 한 행(가장 최근 출처), 관계·이름순 | rows 1,000(`meta.truncated`) |
| `PUT /admin/entities/{entityId}/tags` (A: `ENTITY_TAGS_CHANGED`) | admin | `{ tags: {키: 값} }` 전체 집합(≤ 32, 키 `^[a-z_][a-z0-9_]{0,31}$`, 값 1~128자) | 200 `EntityDetail` | 예약 키 400 `invalid_request`(`tags/reserved_key`), `tags/invalid_key\|invalid_value`, 33개 이상 400 `limit_exceeded`(`tags/too_many`) |
| `POST /admin/entities/{entityId}/aliases` (A: `ENTITY_ALIAS_ADDED`) | admin | `{ alias: "vendor://host:port[/SERVICE]" }`(DB 엔터티만, 루프백 거부) | 200 `EntityDetail` | 그 주소로 이미 발견된 DB는 이 엔터티로 합쳐진다(관계·조직 배정 이동). `alias/invalid\|not_database\|same_as_identity` 400, 21개째 400 `limit_exceeded`(`alias/too_many`), 다른 엔터티의 별칭 409 `already_exists`(`alias/taken`), 운영자·통합 등록 DB가 그 주소면 409 `invalid_state`(`alias/curated_entity`) |
| `DELETE /admin/entities/{entityId}/aliases` (A: `ENTITY_ALIAS_REMOVED`) | admin | `alias` 쿼리 | 200 `EntityDetail` | 없는 별칭 404, 통합 대상의 별칭 409 `invalid_state`(`alias/owned_by_integration`) |
| `GET /admin/teams/{teamId}/entities` | admin | `kind?`(`database` 기본·`host`, C-341 (1)) | `[Entity]` 조직에 배정된 그 종류의 엔터티, 이름순(네트워크 장비 배정은 빠짐: 장비 쪽에서 배정, C-307 PD-5) | rows 200, 그 밖의 kind 400 `kind/invalid` |
| `PUT /admin/teams/{teamId}/entities` (A: `TEAM_ENTITIES_CHANGED`, before·after에 `kind`) | admin | `kind?`(`database` 기본·`host`), `{ entity_ids: [id] }` 전체 집합(≤ 200, 그 종류의 엔터티만) | 200 `[Entity]` | 그 조직의 **그 종류 행만** 교체한다(다른 종류·장비 배정 `team_entities` 행은 그대로, NDM-TEAMS 갈래). 없는 조직 404, `entity_ids/invalid\|not_found\|not_database\|not_host` 400, `kind/invalid` 400, 201개 이상 400 `limit_exceeded`(`entity_ids/too_many`). 호스트 토큰의 팀(4.32)이 묶인 호스트에 더하는 행도 같은 테이블이다 |

### 4.24 범용 메트릭 (ADR-0011 C-290·C-291·C-295 (2))

범용 메트릭 저장소(12 §3.11)와 읽기 어댑터(에이전트 메트릭)를 같은 모델로 읽는다. 대시보드 "메트릭 쿼리" 위젯·메트릭 탐색 화면(15 §9.21)·알림 엔진(`MetricQueryService`, principal 없이)이 같은 엔진을 쓴다. 모든 시리즈는 그 엔터티를 볼 수 있을 때만 읽는다(`EntityAccess`, C-289): 저장소 시리즈는 그 엔터티, 어댑터 시리즈는 인스턴스 엔터티(앱 범위 C-276). 쓰기 API는 없다(서버 내부 생산자만 `MetricSink`).

필터·group-by 키: 예약 키(`env`·`team`·`service`·`instance`·`host`·`db_instance`·`db_vendor`·`version`)는 엔터티의 현재 태그, 그 밖의 키는 시리즈 라벨(예: DBM의 논리 DB `database`). 어댑터 시리즈의 라벨은 저장 이름의 `{...}` 부분이다(`jvm_memory_used_bytes{area="heap"}` → 이름 `jvm_memory_used_bytes`, 라벨 `area=heap`).

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `POST /metrics/query` (A: 없음, 읽기) | viewer | `MetricQueryRequest { from, to(≤ 366일), step?(10s·30s·1m·5m·15m·30m·1h·3h·6h·12h·1d, 없으면 자동 ≤ 300스텝. 저장소 이름의 자동 step은 시리즈의 수집 간격(원본 점 간격의 90번째 백분위, 범위 끝 최대 6시간·시리즈 50개로 잼, 5분 기억) 아래로 내려가지 않는다: 15초 호스트 점은 30초 버킷, ADR-0011 C-345 (2)), queries: [MetricQueryItem { id?(^[A-Za-z0-9_-]{1,32}$, 없으면 순번), name, filters?: {키: [값]}(키 ≤ 20, 값 1~32개·각 1~256자), time_aggregation?(avg 기본·sum·min·max·last), space_aggregation?(avg 기본·sum·min·max·count), group_by?: [키](≤ 4) }](1~10) }` | `MetricQueryResponse { results: [MetricQueryResult { id, name, kind: gauge\|counter\|null(맞는 시리즈 없음), unit, source: raw\|1m\|1h, step_seconds, timestamps, series: [{ group: {키: 값}("" = 그 태그·라벨 없음), values: [값\|null] }](마지막 값 내림차순), truncated, series_read, warnings: [{ code: series_dropped, reason, points, last_at }](최근 24시간 저장소가 버린 점), error: { code, message, field, reason }\|null }] }`. meta: `source`(raw\|1m\|1h\|mixed, 첫 결과의 계획)·`range`·`retention_exceeded`·`truncated` | 소스 선택은 14 §3과 같다(ADMIN의 `X-Argos-Debug-Source` 포함). 시간 집계 뒤 공간 집계. counter는 sum·avg만(`time_aggregation/gauge_only`), `count`는 공간 전용·`last`는 시간 전용. 쿼리별 오류는 그 결과의 `error`로(다른 쿼리는 실행): `name/invalid`, `filters/invalid_key\|too_many_keys\|too_many_entities\|too_many_series`(엔터티·시리즈 > 5,000), `filters.<키>/empty\|too_many_values\|invalid_value`, `group_by/too_many\|duplicate\|invalid_key`, `*_aggregation/unsupported\|unsupported_value`. 요청 전체 400: 본문 없음, 쿼리 0개(`queries/missing`)·11개 이상(`queries/too_many`, `limit_exceeded`), id 중복·형식, `from`/`to`(`range_invalid`: `to/before_from\|too_long`, `from/outside_retention` = 범위 전체가 1h 보존 밖), `step/unsupported_value\|finer_than_source\|too_many_buckets`. 결과 그룹 ≤ 500(그룹 × 스텝 ≤ 190,000), 타임아웃 10초, 503·504는 14 §2.6 |
| `GET /metrics/names` | viewer | `prefix?`(`^[a-z0-9_]{0,128}$`), `entity_kind?`(service\|instance\|host\|database), `limit?`(1~1,000, 기본 200) | `[MetricCatalogName { name, kind, unit, entity_kind, series_count(볼 수 있는 시리즈), dropped_points_24h }]` 이름순, meta.truncated | 어댑터 이름은 `entity_kind = instance`(최근 24시간 `metric_1h`, 5분 캐시) |
| `GET /metrics/tag-keys` | viewer | `name` | `[MetricTagKey { key, reserved }]`: 볼 수 있는 엔터티에 있는 예약 키 먼저, 그다음 라벨 키(각각 이름순) | ≤ 1,000. 볼 수 있는 시리즈가 없으면 `[]` |
| `GET /metrics/tag-values` | viewer | `name`, `key`, `prefix?`(≤ 128자), `limit?`(1~1,000, 기본 200) | `[문자열]` 값순, meta.truncated | 예약 키는 볼 수 있는 엔터티의 태그 값, 라벨은 시리즈 라벨 값 |

이름·라벨 키·값·그룹 값은 수집된 문자열이다(`x-argos-untrusted`, 화면은 텍스트로만). 권한 매트릭스: 네 경로 모두 viewer 이상, 익명 401(T-API-010 자동 생성 행).

### 4.25 DB 모니터링 대상 (ADR-0011 C-295 (4), SEC-100)

서버 내장 통합 실행기(12 §6.5)의 대상 관리. `/api/v1/admin/integrations/*`는 관리자 전용(관리자는 언제나 `all` 범위), 변경과 시험은 감사. 비밀번호는 쓰기 전용(응답은 `password_set`만). 이름·호스트·계정·드라이버 파일 이름·인증서 주체·DB 메시지는 `x-argos-untrusted`.

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /admin/integrations/targets` | admin | | `[TargetView]` 이름순(상태 요약 `status`: state pending·connected·backoff·disabled·runner_disabled, overall ok·warning·critical·unknown, reason, hint, 시각, 연속 실패), meta.truncated | 200개 |
| `POST /admin/integrations/targets` (A: `INTEGRATION_TARGET_CREATED`) | admin | `TargetRequest { vendor, variant?(self_hosted·aws_rds·aws_aurora), name, host, port?, oracle_service?, database?, username, password, tls_mode?(verify_full 기본·require·native_encryption·disable), ca_bundle?(PEM), driver?(auto·shipped·jar 이름), aws_region?, cluster_identifier?, cluster_endpoint?, reader_endpoint?, items?{id: {enabled, interval_seconds}}, enabled?, cloudwatch?{ enabled?, auth access_key·instance_role, access_key_id?(AKIA…), secret_access_key?(쓰기 전용, 40자), role_arn?, external_id?, instance_identifier?, interval_seconds?(60~3600), remove? } }`(cloudwatch는 aws_rds·aws_aurora + aws_region만, `docs/21` §5.4) | 201 `TargetView`(+ `cloudwatch { enabled, auth, access_key_id(끝 4자만), secret_set, role_arn, external_id, instance_identifier, interval_seconds, updated_at }`, `warnings`: cluster_endpoint_host·aws_host_self_hosted, `entity_id`·`cluster_entity_id` 부호 없는 10진, `driver_in_use`·`driver_support`, `ca_bundle` 요약) | 400 `invalid_request`(details: 필드·코드), 409 `already_exists`(name `duplicate`·host `duplicate_instance`), 409 `secret_unavailable`, 400 `limit_exceeded`(200) |
| `GET /admin/integrations/targets/{id}` | admin | id UUIDv4 | `TargetView` | 404 |
| `PUT /admin/integrations/targets/{id}` (A: `INTEGRATION_TARGET_UPDATED`) | admin | `TargetRequest`(전체 교체, `password` 없으면 유지, `ca_bundle` 없으면 유지·빈 문자열이면 제거) | `TargetView` | 목적지(업체·호스트·포트·서비스·계정·CA 번들)가 바뀌거나 TLS가 약해지면 `password` 필수(400 `password`/`required_for_destination_change`). `cloudwatch.access_key_id`가 없거나 같으면 저장된 비밀 유지, 바뀌면 `cloudwatch.secret_access_key` 필수(400 `required_for_key_change`), `cloudwatch` 없음 = 그대로, `remove: true` 또는 `self_hosted`로 바꾸면 설정·비밀 삭제. 400 `cloudwatch`/`not_applicable`, `aws_region`/`required`·`partition_unsupported`, `cloudwatch.instance_identifier`/`required`(호스트가 RDS 인스턴스 엔드포인트가 아닐 때) |
| `DELETE /admin/integrations/targets/{id}` (A: `INTEGRATION_TARGET_DELETED`) | admin | | 204 | 암호화 비밀번호와 함께 삭제 |
| `POST /admin/integrations/targets/test` (A: `INTEGRATION_TARGET_TESTED`) | admin | `TestRequest`(TargetRequest의 접속 필드 + `target_id?`: 같은 목적지면 저장된 비밀번호) | `TestResultView { status ok·warning·failed, reason, hint, detail(DB 메시지, 비밀번호 제거·300자), duration_ms, steps[driver·connect·version], server_version, server_version_text, driver, driver_version, driver_support supported·unverified·unsupported·unknown, unsupported_settings, refused_settings, warnings }` | HEAVY 레이트 리밋, 동시 2(초과 429 `rate_limited` `test`/`busy`), 90초 |
| `POST /admin/integrations/targets/test-cloudwatch` (A: `INTEGRATION_TARGET_TESTED`, 대상 `cloudwatch:<region>/<instance>`) | admin | `CloudWatchTestRequest { vendor, variant, host, aws_region, cloudwatch, target_id? }`(`target_id`가 있고 비밀이 없으면 같은 키 id일 때만 저장된 비밀) | `CloudWatchTestResultView { status ok·warning·failed, reason(aws_*·secret_unavailable), hint, duration_ms, steps[{ step credentials·instance·metrics·events, status ok·warning·failed·skipped, reason, detail(서비스 HTTP 상태 오류 코드, 키 id 가림), duration_ms }], facts{ account, principal(ARN), instance_class, engine, instance_status, multi_az, cluster, cpu_points_15m } }` | HEAVY 레이트 리밋, 동시 2(초과 429 `test`/`busy`), 60초. 비밀은 응답·감사·로그에 없음. 마스터 키 없음·봉투가 열리지 않으면 409 `secret_unavailable` |
| `GET /admin/integrations/targets/{id}/health` | admin | | `HealthView { status, server_version(_text), driver_in_use, driver_version, driver_support, items[{ item, status, reason, hint, detail, facts, last_run_at, last_ok_at, duration_ms, next_run_at }] }`(CloudWatch를 켠 대상은 항목 `cloudwatch`, 사실 instance_class·engine·metrics_today·metrics_per_poll 등) | 메모리(재기동 뒤 pending) |
| `GET /admin/integrations/drivers` | admin | | `DriversView { directory, directory_state ok·missing·not_directory·unreadable·insecure_permissions, scanned_at, vendors[{ vendor, shipped, candidates[{ id, source shipped·directory, driver_class, version, supported_servers, jar{file, size_bytes, sha256, version}, helpers, usable, reason, used_by[{target_id, name}] }] }], ignored[{ file, note }] }` | 폴더를 즉시 다시 읽음, HEAVY |
| `GET /admin/integrations/items` | admin | | `[ItemCatalogView { id, vendors, default_interval_seconds, minimum_interval_seconds, enabled_by_default, optional }]` | 1단계: `connection`(60초, 최소 15초, 끌 수 없음) |
| `GET /databases/{entityId}/monitoring` | viewer | entityId 부호 없는 10진 | `MonitoringView { entity_id, monitored, overall, reason, last_check_at, instances[{ entity_id, name, vendor, variant, role instance·cluster_member, enabled, state, overall, reason, last_check_at, next_check_at, server_version, items[{ item, status, reason, last_run_at, last_ok_at }] }] }` | 엔터티 가시성(C-289): 숨김·없음·DB 아님 404, 형식 오류 400. 계정·주소·드라이버·DB 메시지 없음 |

권한 매트릭스: admin 경로는 viewer·operator 403, 익명 401(T-API-010 자동 생성, T-SEC-100a). 이유 코드는 닫힌 목록(`Reasons`, UI는 `integrations:reason.<code>` 번역, 없으면 `hint`).

### 4.26 DB 모니터링 조회 (DBM, ADR-0011 C-306, docs/21 §8)

DBM 코어(12 §6.5, 21 §2)가 저장한 값을 읽는다. 전부 viewer 이상이고, DB 엔터티를 볼 수 있어야 한다(`EntityAccess`, C-289: 숨김·없음·DB 아님 404, 형식 오류 400 — 4.25의 `/databases/{entityId}/monitoring`과 같은 규칙). `entityId`·`signature`·`plan_signature`·`sql_id`는 부호 없는 10진 문자열. 시간 범위는 `from`·`to`(ISO-8601 UTC, 필수)와 `step?`(14 §3 소스 선택: 원본 15일, 1m 90일, 1h 400일; 활성 세션 계열은 원본 15일만). 응답은 `{data, meta}`(meta에 source·range·truncated·retention_exceeded). SQL 텍스트·DB 사용자·프로그램·클라이언트 주소·대기 이벤트·세션 id·계획·데드락 보고서·설정 값·인덱스 이름은 수집된 문자열이다(`x-argos-untrusted`, 화면은 텍스트로만, `title` 속성 금지). SQL·계획·데드락 보고서는 코어가 마스킹한 것만 있다(원문·바인드 값 없음, 21 §6).

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /databases/dbm/summary` | viewer | `entity_ids`(쉼표, ≤ 200), from, to | `[Summary { entity_id, load(평균 활성 세션), load_by_wait_group{cpu,io,lock,commit_log,network,other}, avg_latency_ms, calls_per_second, blocked_ratio(0~1), connections_used, connections_max, connection_usage, collection_status ok·warning·critical·unknown, calling_services }]` | 볼 수 없는 id는 빠진다(404 아님). 부하·차단은 범위의 마지막 6시간 이내(원본), 연결은 `to` 전 15분의 마지막 값(`db_connections_*` 범용 메트릭) |
| (가산, ADR-0011 C-326, docs/26 §2.1.1) `GET /databases/dbm/summary` | viewer | (같음) | `Summary`에 끝 필드 가산: `status`(critical·warning·ok·collection_failed), `alert_severity`(warn·critical\|null), `alerts_firing`, `alert_event_id`, `longest_running_seconds`·`longest_blocking_seconds`(지금, 60초 안 최신 점), `replication_lag_seconds`(복제본 중 최대, 15분 안), `load_trend[24]`(범위를 24칸으로 나눈 평균 활성 세션, 칸에 표본 없으면 null) | 상태 = 발화·확인 알림(그룹 `db_entity`)의 최고 심각도, 없으면 수집 중단 → collection_failed, 축소 수집 → warning, 그 밖 ok. 목록 기본 정렬(화면): 상태 → 부하 → 이름, 감시 안 함은 끝 |
| `GET /databases/dbm/fleet/status` | viewer | 범위 필터(아래 공통): `engine`(postgresql·mysql·sqlserver·oracle·other), `tag`(`키:값`, 반복 ≤ 10), `team`(팀 id·`mine`), `caller`(앱 id), `cluster`(클러스터 엔터티), `db`(엔터티 id 쉼표, ≤ 500) | `DbmFleetStatus { monitored, statuses{critical,warning,ok,collection_failed}, unmonitored, truncated, longest_blocking_seconds, longest_blocking_entity_id, longest_blocking_name, changes{from,to,role_changes,plan_cost_changes,setting_changes,deadlocks,cloud_events} }` | 영역 현황 상태 띠·최근 변경 띠(docs/26 §2.1.1). 범위 = 볼 수 있는(C-289) 감시 중 DB(통합 출처) 중 필터에 맞는 것 ≤ 500(이름순, 넘으면 `truncated`), `unmonitored` = 범위 안 볼 수 있는 미감시 DB 수. 볼 수 없는 DB는 어떤 수에도 없다(SEC-134). 변경 = 최근 24시간(`dbm_events` 유형별·설정 이력·`db_deadlocks` 합) |
| `GET /databases/dbm/fleet/load` | viewer | from, to(≤ 366일), `step?`, 범위 필터 | `DbmFleetLoad { buckets, step_seconds, databases[DbmFleetLoadSeries { entity_id, name, engine, load, peak, values[], alert_bands[DbmAlertBand] }](≤ 10, 평균 부하순), load_by_wait_group{그룹: [값]}(그 DB들의 합), ranked }` | 부하 = `db_active_sessions` 평균(원본·1m·1h 계획). 알림 띠 = 범위 안 발화·확인 구간 |
| `GET /databases/dbm/fleet/live` | viewer | `at?`(기본 지금, ≤ 15일 전), `thresholds?`(ms 3개 오름차순, 기본 `argos.ui.active-thresholds-ms`), 범위 필터 | `DbmFleetLive { at, thresholds_ms, default_thresholds_ms, databases[DbmLiveDatabase { entity_id, name, engine, snapshot_at, gap_seconds, sessions, active, buckets[4], lock_waits, longest_running_seconds, longest_wait_seconds, idle_in_transaction, idle_in_transaction_seconds, truncated }], root_blockers[DbmLiveSession](≤ 100), long_running[](30초 이상, ≤ 50), idle_in_transaction[](≤ 50), long_running_seconds }` | DB마다 `at` 이전 60초 안의 최신 스냅숏. `DbmLiveSession { entity_id, entity_name, snapshot_at, session_id, database, user, application, client, state, wait_group, signature, text, statement_seconds, transaction_seconds, blocked, longest_wait_seconds, waiting }`(문자열은 마스킹 원문 그대로, `x-argos-untrusted`). 잘못된 thresholds 400 `thresholds: invalid`, 15일 넘음 400 `at: too_old` |
| `GET /databases/dbm/fleet/queries` | viewer | from, to(≤ 366일), `sort?`(total_time_ms 기본·calls·avg_ms·rows·errors, `:asc\|:desc`), `limit?`(1~200, 기본 100), `database?`, `user?`, `sig?`, `q?`(본문 부분 일치), `split?`(`db`: 시그니처·DB마다 한 행), `group?`(engine·db·database·user 중 ≤ 3, 쉼표), 범위 필터 | `DbmFleetQueries { rows[DbmFleetQuery { signature, other, text, text_truncated, entity_id, entity_name, engine, database, user, databases, first_entity_id, calls, calls_per_second, total_time_ms, avg_ms, rows, errors, share }], groups[DbmFleetQueryGroup { key{}, entity_name, calls, total_time_ms, share, queries[](≤ 5), more }](≤ 50), total_time_ms, calls, signatures, databases }` | limit을 넘는 나머지는 `other` 행 하나(시그니처 0). `share` = 범위 전체 시간 대비. `truncated` = 범위 잘림 또는 limit 초과 |
| `GET /databases/dbm/fleet/samples` | viewer | from, to(≤ 24시간), `wait_group?`, `state?`, `user?`, `database?`, `application?`, `client?`, `signature?`, `sort?`(ts 기본·elapsed), `limit?`(≤ 200, 기본 50), 범위 필터 | `DbmFleetSamples { samples[DbmFleetSample { entity_id, entity_name, sample(Sample) }], total, databases, elapsed(백분위), facets{ db·wait_group·state·user·database·application·client·signature: [DbmFleetFacetValue { value, count, label }](≤ 20) } }` | 쿼리 화면의 샘플 보기(docs/26 §2.1.3). `db` 패싯의 `label` = DB 이름(볼 수 있는 DB만) |
| (C-326, docs/26 §2.1.4) `GET /databases/dbm/fleet/events` | viewer | from, to(≤ 30일), `type?`(role_change·plan_cost_change·aws_event·setting_change·deadlock·collection_status·deploy·alert, 쉼표), `severity?`(critical·warning·info, 쉼표), `limit?`(≤ 1,000, 기본 1,000), 범위 필터 | `DbmFleetEvents { items[DbmFleetEvent { id, ts, type, severity, entity_id, entity_name, engine, from_state, to_state, signature, plan_signature, previous_plan_signature, cost_ratio, setting, old_value, new_value, category, text, deadlock_id, app_id, app_name, version, rule_id, rule_name }](최신순), step_s, density[DbmFleetEventBucket { ts, total, critical, warning, info }](≤ 720, 분 단위), total, databases, scope_truncated }` | 원천: `dbm_events`·설정 이력·`db_deadlocks`·수집 상태 변화·호출 앱 배포(범위 안 첫 DB에 붙임)·DB 알림 전이. 심각도: 역할 전환·데드락·failover critical 등(`docs/26` §2.1.4). 원천마다 5,000행에서 자르고 `meta.truncated` |
| (C-326, §2.1.6) `GET /databases/dbm/fleet/recommendations` | viewer | `kind?`, `severity?`, `state?`(open 기본·resolved·all), `limit?`(≤ 1,000), 범위 필터 | `DbmFleetRecommendations { items[DbmFleetRecommendation { entity_id, entity_name, engine, kind, severity, state, database, schema, table, index, signature, text, detail{}, first_seen, last_seen, resolved_at, incident_related }], open_by_kind{}, evaluated, unevaluated, databases, scope_truncated }` | 저장 결과만 읽는다(PG V043). `text`는 문장 통계에서 다시 읽은 마스킹 문장. `incident_related` = 그 DB가 열린 인시던트에 걸림 |
| (C-326, §2.1.5) `GET /databases/dbm/fleet/analysis/day` | viewer | from, to(≤ 25시간), 범위 필터 | `DbmDaySummary { hours[], databases[DbmFleetDatabase](≤ 10, 평균 부하순), series[DbmDayDatabase { entity_id, load{그룹: [시간별]}, blocked[], db_time_ms[], calls[] }], peak{entity_id, ts, load}\|null, activity_retention_exceeded, scope_truncated }` | 부하·막힘은 세션 스냅숏(15일), DB 시간·호출은 문장 통계 1m·1h |
| (C-326, §2.1.5) `GET /databases/dbm/fleet/analysis/compare` | viewer | from, to, `base_from`, `base_to`(두 기간 각각 ≤ 7일, 길이가 같아야 함 → 아니면 400 `base_to: length_mismatch`), 범위 필터 | `DbmPeriodCompare { base_from, base_to, databases[], load[DbmLoadChange], queries[DbmQueryChange { entity_id, signature, text, current, base(Period { rank, calls, total_time_ms, avg_ms, rows }), change new·gone·up·down·same, rank_delta, total_time_ratio, avg_ratio, calls_ratio }], apps[DbmAppChange], activity_retention_exceeded, scope_truncated }` | 쿼리는 DB마다 두 기간 각각 상위 50의 합집합 |
| (C-326, §2.1.5) `GET /databases/dbm/fleet/analysis/plan-changes` | viewer | from, to(≤ 30일), `limit?`(≤ 500), 범위 필터 | `DbmFleetPlanChanges { items[DbmFleetPlanChange { entity_id, entity_name, engine, signature, text, changed_at, plan_signature, previous_plan_signature, before, after(DbmFleetPlanSide { calls, avg_ms, rows, cost, estimated_rows }), avg_ratio, cost_ratio }], databases, scope_truncated }` | 쿼리마다 범위 안 마지막 계획 변경(7일 전부터 본 계획 표본 기준), 전후 ±24시간 통계 |
| `GET /databases/{entityId}/dbm/plan-changes` | viewer | from, to(≤ 30일) | `[DbmPlanChange { signature, text, changed_at, before_plan, after_plan(DbmPlanChangePlan { plan_signature, first_seen, last_seen, samples, cost, estimated_rows }), plans[](최신순 ≤ 10), cost_ratio, before_avg_ms, after_avg_ms, before_calls, after_calls, latency_ratio, window_seconds, event_id }]`(≤ 100, 바뀐 시각 최신순) | 계획 변경 탭(docs/26 §2.2). 범위 안에서 새 계획이 처음 보인 쿼리만. 전후 지연 = 바뀐 시각 앞뒤 같은 길이 `window_seconds`(범위 길이와 바뀐 시각부터 범위 끝까지 중 짧은 것, ≤ 24시간) |
| `GET /databases/{entityId}/dbm/alert-bands` | viewer | from, to(≤ 366일) | `[DbmAlertBand { from, to(아직 발화 중이고 범위가 지금까지면 null, 아니면 범위 끝), severity warn·critical, rule_id }]` 오래된 순 | DB 개요 알림 띠. 그룹 값 `db_entity`가 이 DB인 알림의 FIRING·ACKED 구간(범위 시작 전 30일의 마지막 전이로 시작 상태) |
| `GET /databases/{entityId}/dbm/overview` | viewer | from, to, step? | `Overview { buckets, step_seconds, load_by_wait_group{그룹: [값]}, blocked_sessions[], calls_per_second[], avg_latency_ms[], rows_per_second[], errors_per_second[], connections_used[], connections_max[], totals{calls, total_time_ms, rows, errors, avg_ms, calls_per_second}, stats_truncated }` | 720버킷. `stats_truncated` = 마지막 통계 폴링이 수집기 행 상한에 걸림 |
| `GET /databases/{entityId}/dbm/queries` | viewer | from, to, `sort?`(total_time_ms 기본·calls·avg_ms·rows·errors, `:asc\|:desc`), `limit?`(1~200, 기본 50), `database?`, `user?`, `search?`(텍스트 부분 일치, 맞는 쿼리 ≤ 1,000), `procedure?`(모듈 이름), `group_by?`(none·database·user) | `[QueryRow { signature, text, truncated, command, procedure, database?, user?, calls, total_time_ms, avg_ms, rows, errors(엔진이 안 주면 null), share(범위 총 시간 비중), columns{엔진 열: 값}(엔진이 준 열만), services(연결된 앱 수), other }]`, 맨 끝에 기타 행(`signature` "0", `other` true) | meta.truncated = 상한보다 많은 그룹. 기타 행 = 창마다 상위 200 밖 + 텍스트 없는 행 + 수집기 넘침 |
| `GET /databases/{entityId}/dbm/queries/{signature}` | viewer | from, to, step? | `QueryDetail { signature, text, truncated, command, procedure, first_seen, last_seen, totals(QueryRow), buckets, step_seconds, series{calls, avg_ms, rows, total_time_ms, errors, share(이 쿼리 대 DB 전체), columns{}}, breakdown[{database, user, calls, total_time_ms, avg_ms}](≤ 50), plans[{plan_signature, format, total_cost, estimated_rows, samples, first_seen, last_seen, relative_cost}](≤ 50), services[{app_id, app_name, sql_id}](볼 수 있는 앱만) }` | 텍스트도 통계도 없으면 404 |
| `GET /databases/{entityId}/dbm/queries/{signature}/samples` | viewer | from, to(≤ 24시간), limit?(≤ 200, 기본 50) | `[Sample { ts, session_id, database, user, application, client_addr, state active·idle_in_transaction·idle·other, background, wait_group, wait_event, signature, text, truncated, statement_elapsed_ms, transaction_elapsed_ms, state_elapsed_ms, blocked_by[], blocking_count, root_blocker, matched_app?{app_id, app_name} }]` 최신순 | 클라이언트 주소는 IP 수집 모드(기본 마스킹) |
| `GET /databases/{entityId}/dbm/plans/{planSignature}` | viewer | `signature?`(같은 계획을 쓰는 쿼리 중 하나로 좁힘) | `Plan { plan_signature, signature, format postgresql_json·mysql_json·sqlserver_xml·oracle_rows_json, plan(마스킹 문서), total_cost, estimated_rows, last_seen, nodes[{id, parent_id, depth, operation, object, index, estimated_rows, total_cost, detail}] }` | 30일, 없으면 404 |
| `GET /databases/{entityId}/dbm/activity` | viewer | `at?`(기본 지금, 그 시각 이전 15분 안의 최신 스냅숏) | `Activity { snapshot{ts, sessions, active, blocked, idle_in_transaction, truncated}\|null, sessions[Sample](≤ 1,001, 차단자·대기자 먼저), blocking_tree[{session_id, children[]}] }` | 세션의 `matched_app`은 프로그램 이름이 앱 이름과 같을 때(볼 수 있는 앱만) |
| `GET /databases/{entityId}/dbm/activity/snapshots` | viewer | from, to(≤ 24시간), limit?(≤ 1,000) | `[Snapshot]` 오래된 순 | 과거 시점 선택용 |
| `GET /databases/{entityId}/dbm/blocking` | viewer | from, to(≤ 15일), step? | `Blocking { buckets, step_seconds, blocked_sessions[], blocking_duration_max_seconds[], root_blockers[{session_id, user, application, signature, text, samples, max_blocked, max_duration_seconds, first_seen, last_seen, active}](≤ 50), waiting_queries[{signature, text, samples, max_wait_seconds}](≤ 50), blocking_seconds, blocked_executions }` | meta.source raw |
| `GET /databases/{entityId}/dbm/waits` | viewer | from, to(≤ 15일), step? | `Waits { buckets, step_seconds, groups[{wait_group, load, series[]}], events[{wait_group, wait_event, load}](≤ 50), queries[{signature, text, load, by_group{}}](≤ 50) }` | load = 평균 활성 세션 |
| `GET /databases/{entityId}/dbm/settings` | viewer | `changed?`(true면 기본값과 다른 것만) | `[Setting { name, value(비밀 이름이면 ****), unit, default_value, source, pending_restart, changed_from_default, value_changed_at }]` | ≤ 5,000 |
| `GET /databases/{entityId}/dbm/settings/history` | viewer | from, to(≤ 400일), limit?(≤ 1,000, 기본 200) | `[SettingChange { name, old_value, new_value, changed_at }]` 최신순 | 첫 스냅숏은 이력 없음 |
| `GET /databases/{entityId}/dbm/deadlocks` | viewer | from, to(≤ 30일), limit?(≤ 200, 기본 50) | `[Deadlock { deadlock_id, ts, victim_session, processes[{session_id, victim, database, user, application, wait_resource, lock_mode, signature, text}] }]` 최신순 | SQL Server(다른 엔진은 빈 목록) |
| `GET /databases/{entityId}/dbm/deadlocks/{deadlockId}` | viewer | | `Deadlock` + `report`(마스킹 XML, 64 KiB에서 자름), `report_truncated` | 30일, 없으면 404 |
| `GET /databases/{entityId}/dbm/recommendations` | viewer | | `[Recommendation { kind long_running·high_impact_blocker·many_rows·missing_index·unused_index·duplicate_index·temp_spill·query_regression·disk_queue_depth·low_storage, severity info·warning·critical, database, schema, table, index, signature, text, detail{} }]` | 최근 24시간(회귀는 그 앞 7일 대비), 인덱스는 마지막 스냅숏, ≤ 500. `missing_index`는 문장 통계(인덱스 없이 실행)와 SQL Server 최적화기 제안(`dbm_missing_indexes`, `detail.source = optimizer`, `equality_columns`·`inequality_columns`·`included_columns`·`seeks`·`scans`·`avg_total_user_cost`·`avg_user_impact`·`improvement_measure`) 두 가지. `disk_queue_depth`·`low_storage`는 CloudWatch 수집 중인 RDS·Aurora만(`detail.source = cloudwatch`, 최근 1시간 `metric_point`, `docs/21` §5.6). `detail`의 이름 값은 수집 문자열(`x-argos-untrusted`) |
| (가산, C-326, docs/26 §2.2·§2.6) `GET /databases/{entityId}/dbm/recommendations` | viewer | `state?`(open 기본·resolved·all) | `Recommendation`에 끝 필드 가산: `first_seen`·`last_seen`(저장 결과, 아직 저장 전이면 null)·`state`(open·resolved)·`resolved_at` | 지금 계산한 목록에 저장된 처음·마지막 발견을 붙인다. resolved·all이면 저장된 해소 항목(90일)을 더한다 |
| `GET /databases/{entityId}/dbm/services` | viewer | from, to | `[CallingService { app_id, app_name, queries, calls, relation_only }]` 호출 수 내림차순 | 볼 수 있는 앱만. `relation_only` = 에이전트 `db_target` 관계만 있고 연결된 문장이 없음 |
| (C-326, §2.2) `GET /databases/{entityId}/dbm/services/jdbc` | viewer | from, to(≤ 90일) | `[DbmCallingJdbc { app_id, app_name, pools[DbmJdbcPool { pool, instances, active_avg, active_max, idle_avg, max, usage_max, waiting_max, wait_count, wait_seconds }], issues{from, to, total, by_kind{}}\|null }]` | 호출 앱의 모든 풀(앱 범위 C-276 밖 앱은 빠짐), JDBC 이슈는 최근 7일 |
| (C-326, §2.2) `GET /databases/{entityId}/dbm/activity/most-blocked` | viewer | from, to(≤ 1일) | `DbmMostBlocked { snapshot(Snapshot)\|null, retention_exceeded }` | 범위 안에서 막힌 세션이 가장 많은 스냅숏(같으면 최신) |
| (C-326, §2.2) `GET /databases/{entityId}/dbm/queries/previous` | viewer | from, to(≤ 366일), `signature`(쉼표, ≤ 200) | `DbmPreviousPeriod { from, to, total_time_ms, calls, queries[DbmPreviousQuery { signature, calls, total_time_ms, avg_ms, rows }] }` | 바로 앞 같은 길이 기간 |
| (C-326, §2.3) `GET /databases/{entityId}/dbm/queries/{signature}/blocking` | viewer | from, to(≤ 15일) | `DbmQueryBlocking { blocked, blocking(DbmBlockingSide { samples, minutes, max_ms, max_blocked, last_seen }), counterparts[DbmBlockingCounterpart { role blocker·blocked, signature, text, samples, last_seen }](≤ 50), episodes[DbmBlockingEpisode { ts, role, session_id, other_sessions[], other_signatures[], blocking_count, wait_event, wait_ms }](≤ 200), retention_exceeded }` | 세션 스냅숏에서 이 쿼리가 기다린 때·막은 때 |
| (C-326, §2.3) `GET /databases/{entityId}/dbm/sessions/{sessionId}/around` | viewer | `at` | `DbmSessionAround { session_id, at, snapshot_ts, samples[Sample](±1분 같은 세션), blockers[Sample](사슬 위쪽), blocked[DbmBlockedSession { session, depth }], retention_exceeded }` | 세션 id는 수집 문자열(untrusted) |
| `GET /databases/{entityId}/dbm/procedures` | viewer | from, to(≤ 15일), `sort?`(total_time_ms·calls·avg_ms), limit?(≤ 200) | `[Procedure { database, schema, name, type, calls, total_time_ms, avg_ms, columns{} }]` | SQL Server 모듈 |
| `GET /apps/{appId}/sql/dbm-links` | viewer | `sql_ids`(쉼표, ≤ 200) | `[SqlLink { sql_id, entity_id, signature }]` | 앱 범위(C-276) 먼저 검사(숨김 404), 볼 수 없는 DB는 빠진다. SQL 통계·트랜잭션 SQL 단계 → `/databases/{entity_id}/queries/{signature}` 링크 |
| `GET /admin/integrations/install-sql` | admin | `vendor`(postgresql·mysql·sqlserver·oracle), `variant?`(self_hosted 기본·aws_rds·aws_aurora), `version?`(major[.minor]), `username?`(기본 argos_monitor, `[A-Za-z_][A-Za-z0-9_$]{0,62}`), `databases?`(쉼표, ≤ 50, `[A-Za-z0-9_][A-Za-z0-9_$-]{0,62}`) | `InstallSql { vendor, variant, steps[{purpose, sql, connect_as, database, required_for[]}], notes[] }` | 비밀번호는 자리표시 `<password>`. Argos는 실행하지 않는다(보여 주기만). 공급자 없는 업체 404 |

권한 매트릭스: 조회 경로는 viewer 이상·익명 401, install-sql은 admin(viewer·operator 403). 저장소를 읽는 조회는 `x-argos-limits`(범위·행·10초)와 `x-argos-source`(`dbm_query_stat`·`_1m`·`_1h`·`dbm_activity`·`dbm_plan`·`dbm_plan_sample`·`dbm_deadlock`·`dbm_procedure_stat`·`metric_point`, `postgres:dbm_*`)를 단다. 수집 상태 탭은 4.25의 `/databases/{entityId}/monitoring`(항목별 상태·이유)과 install-sql(고칠 SQL)을 함께 쓴다(별도 API 없음).

### 4.27 네트워크 장비 모니터링 (NDM, ADR-0011 C-307, docs/24 §11)

SNMP 장비·인터페이스 조회는 viewer 이상이고 장비를 볼 수 있어야 한다(C-307 (13) PD-5: 관리자·앱 범위 `all`·장비에 배정된 팀(`team_entities`). 인터페이스·하드웨어·이웃·이벤트는 장비를 따른다. 숨김·없음 404, 형식 오류 400). `entityId`는 부호 없는 10진 문자열, 장비 관리 id는 UUIDv4. 장비가 보고한 문자열(sysName·sysDescr·ifName·ifDescr·ifAlias·하드웨어·LLDP/CDP 값·`facts`)은 `x-argos-untrusted`. 목록은 서버 메모리에서 계산한다(장비 ≤ `argos.ndm.max-devices`): `limit` 1~200(기본 50), `cursor` = 직전 응답 `meta.next_cursor`(불투명), `meta.counts`에 보인 행·전체 행. 상태 `unknown`·`up`·`unresponsive`(SNMP만 무응답)·`down`·`disabled`.

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /network/summary` | viewer | | `NetworkSummary { devices_total, devices_by_state{}, down_devices[DeviceRef](≤ 50), critical_links_down, collection_errors, traps_1h }` | `critical_links_down` = 감시·중요·한 번 up이었던 인터페이스 중 지금 down(docs/24 6.5). `collection_errors` = 항목이 critical인 장비 수. `traps_1h` = 요청 시각 기준 지난 1시간 `[now−1h, now)`에 받은 트랩 수: `ndm_trap` 행의 `repeat_count` 합(바로 저장한 첫 건 행은 1, 60초 묶음 요약 행(`dedup_summary`)은 묶인 반복 수라 받은 알림 수와 같다. 무시 덮어쓰기·남용 방어로 저장하지 않은 트랩은 세지 않는다, `sql/ndm/traps_count.sql`). 요청자가 볼 수 있는 장비의 트랩만 세고 미매칭 트랩(`device_entity_id = 0`)은 관리자에게만 더한다. 볼 장비가 없는 비관리자는 0. 트랩 수신이 꺼져 있으면(`ndm.trap` enabled = false) 0이 아니라 null(꺼짐 ≠ 0건), ClickHouse를 읽지 못해도 null(WARN 1줄) |
| `GET /network/devices` | viewer | `q`(이름·주소·sysName 부분 일치), `namespace`, `vendor`, `type`, `state`, `team`, `tag`(키 또는 `키:값`), `sort`(name 기본·state·address·cpu·memory·response·uptime·last_poll), limit, cursor | `[DeviceRow { entity_id, device_id, name, address, port, namespace, state, vendor, model, type, profile, os_version, sys_name, cpu_percent, memory_percent, uptime_seconds, response_ms, interfaces_up, interfaces_total, interfaces_monitored, last_poll_at, teams[], collection(가장 나쁜 항목 상태) }]` | 수치는 실행기 메모리의 마지막 값(재기동 직후 null) |
| `GET /network/devices/{entityId}` | viewer | | `DeviceDetail { device(DeviceRow), sys_descr, sys_object_id, sys_contact(개인정보 모드, 기본 null), sys_location(기본 마스킹), serial, engine_id, counter_bits, profile_version, profile_pinned, state_since, last_inventory_at, source manual·csv·discovery, enabled, availability{h24, d7, d30} }` | 가용률 = 1 − `snmp_device_down` 평균(0~1, 데이터 없으면 null). 범용 메트릭 저장소는 예약 태그로만 고르므로 `device_namespace`+`device`(표시 이름)로 질의한다: 같은 namespace에 같은 이름 장비가 둘이면 값이 섞인다 |
| `GET /network/devices/{entityId}/interfaces` | viewer | `monitored`(true 기본·false·all), `state`(up·degraded·down·off·absent·unknown), `critical`, `sort`(index 기본·name·status·utilization·traffic·errors, 수치 정렬은 in·out 중 큰 값 내림차순·값 없음 마지막), limit, cursor | `[Interface { entity_id(감시만), if_index, basis, name, if_name, if_descr, if_alias, if_type, mac, status, admin_status, oper_status, ever_up, speed_bps, custom_speed_in, custom_speed_out, expected_speed, max_speed_30d, counter_bits, monitored, monitor_override, filter_reason, critical, critical_auto, critical_override, metric_groups, last_change_ticks, last_seen, rates(감시만·null 가능) { at, in_bps, out_bps, in_utilization_percent, out_utilization_percent, in_pps, out_pps, in_error_percent, out_error_percent, in_discard_percent, out_discard_percent } }]` | `status`는 6.4 표(실행기 최근 상태 폴링 값 우선). `filter_reason`: software_loopback·null_name·never_up_admin_down·rule·cap·override. `rates`는 실행기 메모리의 마지막 `snmp_interfaces` 계산(docs/24 6.2·6.3)이고 4분보다 오래됐거나 재기동 직후면 null, 각 값도 계산 불가면 null |
| `GET /network/devices/{entityId}/hardware` | viewer | | `[Hardware { index, parent_index, class chassis·backplane·container·power_supply·fan·sensor·module·port·stack·cpu·other, name, descr, model, serial, firmware, software, hardware_rev, fru }]` | ≤ 2,000. 트리는 `parent_index`(0 = 루트) |
| `GET /network/devices/{entityId}/neighbors` | viewer | | `[Neighbor { protocol lldp·cdp, local_if_index, local_interface, remote_chassis_id, remote_port_id, remote_sys_name, remote_port_desc(ifAlias 모드), remote_mgmt_address, matched_device(DeviceRef\|null), last_seen }]` | ≤ 2,048. `matched_device`는 볼 수 있는 장비일 때만 |
| `GET /network/devices/{entityId}/events` | viewer | from, to(ISO-8601, 기본 최근 24시간, ≤ 90일), limit(1~500, 기본 200), `interface`(인터페이스 entity id, 그 인터페이스 이벤트만) | `[Event { ts, type device_down·device_up·snmp_unresponsive·reboot·if_state·speed_change·profile_changed·inventory_changed·engine_id_changed·discovered·missing, interface_entity_id, from, to, detail }]` 최신순 | 1단계 저장은 서버 메모리(장비당 500, 재기동 때 비움). CH `ndm_event`(90일)로 바뀌어도 응답은 같다 |
| `GET /network/devices/{entityId}/monitoring` | viewer | | `Monitoring { entity_id, state, overall, runner_enabled, items[{ item, enabled, interval_seconds, status, reason, hint, last_run_at, last_success_at, duration_ms, requests, varbinds, get_batch, max_repetitions, budget_exceeded_in_a_row, facts{} }] }` | 사유 코드는 docs/24 3.6. `budget_exceeded_in_a_row` ≥ 3이면 hint가 "주기 늘리기" |
| `GET /network/interfaces/{entityId}` | viewer | | `InterfaceDetail { interface(Interface), device(DeviceRef), availability{h24, d7, d30} }` | 감시 인터페이스만 엔터티가 있다. 가용률 = 1 − `snmp_if_link_down` 평균(`device_namespace`·`device`·`interface` 태그, 데이터 없으면 null) |
| `GET /network/profiles` | viewer | | `Profiles { profiles[{ name, profile_version, origin builtin·user, overrides_builtin, devices, chain[], vendor, type, metrics, sys_object_ids[], description }], problems[{ origin, file, profile, errors[] }], builtin_conflicts[] }` | |
| `GET /admin/network/devices` · `GET /admin/network/devices/{id}` | admin | | `[DeviceSettings]` · `DeviceSettings { device_id, entity_id, identity_key, namespace, address, port, name, credential_id, credential_learnt, profile_pin, items{id: {enabled, interval_seconds}}, ping{method auto·tcp·off, tcp_ports[]}, interface_rules{include_types, exclude_types, include_name, exclude_name, include_alias, exclude_alias, extended}, tags{}, enabled, pinned, teams[{id, name}], source, state, created_at, updated_at }` | `teams`는 장비가 배정된 팀(이름순, PD-5: 그 팀 구성원이 장비를 본다) |
| `POST /admin/network/devices` (A: `NDM_DEVICE_CREATED`) · `PUT /admin/network/devices/{id}` (A: `NDM_DEVICE_UPDATED`) | admin | `DeviceRequest { address(IP 리터럴), port?, namespace?, name?, credential_id?, profile_pin?, items?, ping?, interface_rules?, tags?, enabled?, pinned?, teams?[팀 UUID](≤ 16) }` | 201·200 `DeviceSettings` | `teams` 생략 = 그대로, 빈 목록 = 모두 해제. 행은 `team_entities`(장비 엔터티 ↔ 팀)이고 카탈로그 가시성에 즉시 반영, 감사 before·after에 팀 id 목록. 주소·포트가 바뀌어 새 엔터티가 되면 팀이 따라간다. 400 `invalid_request`(details: `address not_an_ip_literal`·`address_blocked_<loopback·reserved·multicast·broadcast>`, `credential_id credential_out_of_scope`, `items.<id> interval`, `ping.tcp_ports required`, `profile unknown`, `teams invalid·not_found·max_16` 등), 409 `already_exists`(같은 namespace·주소·포트), 400 `limit_exceeded`(장비 상한). 주기는 10(도달성·ping만)·15·20·30·60·120·300·900·3600초 |
| `DELETE /admin/network/devices/{id}` (A: `NDM_DEVICE_DELETED`) | admin | | 204 | 인벤토리와 팀 배정 행 함께 삭제 |
| `POST /admin/network/devices/import` (A: `NDM_DEVICE_IMPORTED`) | admin | `ImportRequest { csv, dry_run? }`(머리글 address,port,namespace,name,credential(이름 또는 id),profile,tags(`k=v;k=v`),teams(선택, 팀 이름 `a;b`, 대소문자 무시, ≤ 16)) | `ImportResult { dry_run, rows, created, refused{행 번호: 사유 코드} }` | 데이터 행 ≤ 500(`limit_exceeded`), 본문 ≤ 512 KiB. 없는 팀 이름은 dry run에서도 그 줄 `team_not_found`, 17개 이상 `too_many_teams` |
| `POST /admin/network/devices/test` (A: `NDM_DEVICE_TESTED`) | admin | `TestRequest { address, port?, credential_id?, profile_pin?, device_id? }` | `TestResult { ok, steps[{step address·scope·engine·system·profile·sample, ok, reason, millis}], sys_name, sys_descr, sys_object_id, profile, missing_oids, suggestion, credential_id }` | 저장 안 함. 사용자당 분당 10회(429). `suggestion` = 다른 AES 키 확장 이름(docs/24 3.2). 시도할 자격 증명을 하나도 복호화하지 못하면(봉투 키 없음·다른 행 봉투·형식 오류) 감사 후 409 `secret_unavailable`(details `secret`, 패킷 0, docs/24 3.3) |
| `GET/PUT /admin/network/devices/{id}/dependencies` (PUT A: `NDM_DEPENDENCY_CHANGED`) | admin | PUT `{ parents[device_id](≤ 8) }` | `Dependencies { parents[DeviceRef] }` | 순환·깊이 > 8 거부(400 `parents cycle_or_depth`). 토폴로지 억제(PD-4)가 이 관계를 쓴다 |
| `PUT /admin/network/interfaces/{entityId}` (A: `NDM_INTERFACE_OVERRIDE`) | admin | `{ monitor?, speed_in?, speed_out?, expected_speed?, critical?, metric_groups? core·core,extended }`(null은 덮어쓰기 해제) | `Interface` | 다음 인벤토리에서 반영 |
| `POST /admin/network/profiles/reload` (A: `NDM_PROFILE_RELOADED`) | admin | | `Profiles` | 장비는 다음 인벤토리 때 새 프로필 선택 |
| `GET /admin/network/credentials` · `GET /admin/network/credentials/{id}` | admin | | `[Credential]` · `Credential { id, name, version v2c·v3, usage[poll·trap], user, auth_protocol, priv_protocol, security_level auth_no_priv·auth_priv, context_name, scope[], priority, community_set, auth_passphrase_set, priv_passphrase_set, warnings[v2c_plaintext·weak_auth·weak_privacy·v3_no_privacy], devices, created_at, updated_at }` | 비밀값은 어느 응답에도 없다(SEC-120) |
| `POST /admin/network/credentials` (A: `NDM_CREDENTIAL_CREATED`) · `PUT /admin/network/credentials/{id}` (A: `NDM_CREDENTIAL_UPDATED`) | admin | `CredentialRequest { name, version, usage?, community(쓰기 전용), user, auth_protocol, auth_passphrase(쓰기 전용, 8~128자), priv_protocol?, priv_passphrase(쓰기 전용), context_name?, scope[CIDR](1~32), priority? }` | 201·200 `Credential` | 프로토콜 이름은 docs/24 3.2(`aes192`·`aes256`·3DES 없음), 비우면 거부(noAuthNoPriv 미지원). PUT에서 빠진 비밀은 유지, 범위를 넓히면 비밀 재입력 필요(400 `scope secret_required_for_wider_scope`). 409 `secret_unavailable`(마스터 키 없음), 409 `already_exists`(이름), 400 `limit_exceeded`(200개) |
| `DELETE /admin/network/credentials/{id}` (A: `NDM_CREDENTIAL_DELETED`) | admin | | 204 | 고정한 장비가 있으면 409 `invalid_state` |

| `GET /admin/network/discovery/ranges` · `GET /admin/network/discovery/ranges/{id}` | admin | | `[DiscoveryRange]` · `DiscoveryRange { id, name, cidrs[], excludes[], public_ranges, pps, port, interval_hours, credential_ids[], auto_monitor, namespace, enabled, addresses, estimated_seconds, last_run_at, next_run_at }` | 범위 묶음 ≤ 50 |
| `POST /admin/network/discovery/ranges` (A: `NDM_DISCOVERY_RANGE_CREATED`) · `PUT …/ranges/{id}` (A: `NDM_DISCOVERY_RANGE_UPDATED`) | admin | `RangeRequest { name, cidrs[](IPv4, 각 /20 이하, ≤ 50, 합 ≤ 65,536), excludes?[](≤ 1,000), public_ranges?, pps?(1~500, 기본 50), port?(1~65535, 기본 161, 찾은 장비에도 그 포트), interval_hours?(1~8760, null = 수동만), credential_ids?[](≤ 5, 순서대로), auto_monitor?(기본 true), namespace?, enabled? }` | 201·200 `DiscoveryRange` | 400 `invalid_request`(필드·사유: 금지 대역 루프백·링크 로컬·멀티캐스트 등, 사설 밖은 `public_ranges` 필요). 루프백은 개발 빌드 키 `argos.testing.ndm-allow-loopback=true`일 때만(시험) |
| `DELETE /admin/network/discovery/ranges/{id}` (A: `NDM_DISCOVERY_RANGE_DELETED`) | admin | | 204 | 찾은 장비는 남는다 |
| `POST /admin/network/discovery/ranges/{id}/run` (A: `NDM_DISCOVERY_RUN`, 시작·끝 2행) | admin | | 202 `DiscoveryRun { id, range_id, trigger manual·schedule, status running·done·failed·cancelled, addresses, probed, found, new_devices, missing, reason, started_at, finished_at }` | 한 번에 1개(409 `invalid_state`) |
| `GET /admin/network/discovery/ranges/{id}/runs` · `GET /admin/network/discovery/runs/{runId}/results` | admin | limit(실행 1~50 기본 20, 결과 1~1,000 기본 1,000) | `[DiscoveryRun]` · `[DiscoveryResult { address, outcome new·known·duplicate·missing, sys_object_id, sys_name, sys_descr, engine_id, credential_id, device_id, seen_at }]` | 결과 90일 |
| `GET /admin/network/recommended-rules` | admin | | `NetworkRecommendedRules { devices, missing, show_hint, templates[{ key, name, created, recommended }] }` | 네트워크 템플릿 17종(`ndm_*`, docs/24 10장)의 서버 범위 규칙 생성 여부. `recommended` = 일괄 적용 대상(트랩 템플릿 제외), `show_hint` = 장비 ≥ 1이고 권장 중 없는 것 ≥ 1 |
| `POST /admin/network/recommended-rules/apply` (A: `RULE_CREATED`, 만든 규칙마다) | admin | `{ keys?[] }`(없으면 권장 전부) | `{ created[rule id], skipped[{ key, reason exists·unknown_template }] }` | 이미 있는(또는 만들었다 지운) 템플릿은 건너뛴다(멱등). `ndm_*` 밖 키는 `unknown_template` |

| `GET /network/traps` | viewer | from, to(ISO-8601, 기본 최근 24시간, ≤ 90일), `device`(장비 entity id), `severity` info·warning·critical, `q`(≤ 600자: 숫자 OID면 접두사, 아니면 정의 이름 부분 일치), `match` engine_id·agent_addr·trap_address·source·unmatched, `unmatched`(true면 미매칭만), limit(1~500, 기본 100), cursor | `[NetworkTrap { id(UUIDv7), ts, device_entity_id(미매칭 null), device(DeviceRef\|null), namespace, source, version v1·v2c·v3, trap_oid, trap_name, trap_mib, severity, match_method, flags[source_rewritten·dedup_summary·truncated·auth_no_priv·inform], repeat_count, engine_id, varbind_count }]` 최신순, `next_cursor` | CH `ndm_trap`(docs/24 9.3). 보이는 장비의 트랩만. 미매칭(`unmatched=true`·`match=unmatched`)은 admin만(그 밖 403 `forbidden`, details `unmatched admin_only`), admin 목록에는 미매칭도 섞인다. 400 `filter_invalid`(severity·match·q), `range_invalid`(from > to·90일 초과), `limit_exceeded` |
| `GET /network/traps/{id}` | viewer | | `NetworkTrapDetail { trap(NetworkTrap), credential_id, v1{ enterprise, generic, specific, agent_addr }\|null, uptime_ticks, description, reference, varbinds[{ oid, name, type, value }] }` | id가 UUIDv7이 아니면 400 `invalid_request`, 없거나 장비를 못 보면(미매칭은 admin만) 404. 값은 저장 때 이미 마스킹됨(민감 varbind `****`) |
| `GET /admin/network/traps/settings` · `PUT …/settings` (A: `NDM_TRAP_SETTINGS_CHANGED`, 대상 `setting` `ndm.trap`) | admin | PUT `NetworkTrapSettingsRequest { enabled?, retention_days?(7~90), privacy?{ sys_contact? off·masked·plain, sys_location?, if_alias? masked·plain, trap_varbinds? masked·plain } }`(빠진 필드 유지) | `NetworkTrapSettings { enabled, retention_days, privacy{4종}, listening, bind, port, bound_port, error bind_failed·engine_unavailable\|null, engine_id(hex, v3 inform용), last_hour_total, last_hour_rewritten, queue_depth, store_waiting, store_failing, results{결과별 수}, definitions, definition_errors[], warnings[retention_not_applied] }` | 켜기·끄기는 재기동 없이 소켓을 열고 닫는다. 보존은 `MODIFY TTL`(실패하면 저장은 하고 경고). 개인정보 모드는 `settings` 키 `ndm.privacy`(장비 문자열과 공유). 감사 before/after는 enabled·retention_days·privacy_* |
| `GET /admin/network/traps/overrides` · `PUT …/overrides` (A: `NDM_TRAP_SETTINGS_CHANGED`, 대상 `setting` `ndm.trap_overrides`) | admin | PUT `NetworkTrapOverridesRequest { overrides[{ trap_oid(숫자 OID ≤ 600자), severity?, ignored? }] }`(전체 교체) | `[NetworkTrapOverride { trap_oid, severity, ignored, definition{ name, mib, severity, group }\|null, updated_by, updated_at }]` | ≤ 2,000행(400 `limit_exceeded`), 400 `invalid_request`(details `overrides[i].trap_oid required·not_a_numeric_oid·duplicate`, `.severity invalid`, `overrides[i] severity_or_ignored_required`). 다음 트랩부터. 감사는 행 수와 앞 100행(`oid=severity[,ignored]`) |
| `GET /admin/network/traps/unmatched-sources` | admin | limit(1~100, 기본 20) | `[NetworkTrapUnmatchedSource { source, count, last_seen, last_trap_oid, rewritten }]` 수 내림차순 | 서버 메모리(출발지 ≤ 1,000, 재기동 때 비움) |


네트워크 영역 화면(ADR-0011 C-325·C-327, docs/26 3장). 모두 viewer 이상, 볼 수 있는 장비만(PD-5, SEC-135): 숨긴 장비는 행·개수·막대·순위·예측 어디에도 없고, 숨긴 장비를 `device`로 주면 404 `not_found`(존재를 드러내지 않음). 미매칭 트랩(장비 없음)은 관리자에게만 있고 `device`·`site`·`room`·`team`을 주면 빠진다. 위 장비 목록 `GET /network/devices`는 행마다 `open_alerts`(열린 알림 수)·`alert_severity`(warn·critical·null)·`location`(`NetworkLocation { site_id, site, room_id, room, rack_id, rack, u_start, u_size }`\|null, 전산실 배치)을 더하고 `sort`에 `alerts`·`location`을 더한다.

| 메서드·경로 | 역할 | 파라미터 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /network/overview` | viewer | `team`(≤ 20) | `NetworkOverview { as_of, last_check(가장 최근 폴링\|null), tiles{ devices, down, unresponsive, warning, critical_links_down, traps_1h(수신 꺼짐 null), open_alerts, collection_errors }, problem_devices[{ device, since, location, open_alerts }](down 먼저·≤ 50), critical_links_down[{ device, interface_entity_id, name, if_alias, since }](≤ 50), open_alerts[NetworkOpenAlert](critical 먼저·≤ 50), hot_interfaces[{ device, interface_entity_id, name, if_alias, critical, level, utilization_percent, error_percent, discard_percent }](≤ 10), hot_devices[{ device, level, cpu_percent, memory_percent, hardware[] }](≤ 10), recent_events[NetworkFleetEvent](지난 1시간·≤ 20), map_devices[entity id], map_devices_total }` | 15초 갱신. warning = up 장비 중 CPU·메모리 ≥ 80 %, 하드웨어 경고, 인터페이스 사용률 ≥ 80 %·오류·폐기 ≥ 0.1 % 중 하나. 수치는 서버 메모리 상태(마지막 폴링) |
| `GET /network/interfaces` | viewer | `q`(인터페이스 이름·별칭·설명·장비 이름 부분 일치), `device`, `filter`(down·critical·util·errors·speed·flapping, 여러 개 = 모두 만족), `team`, `sort`(problem 기본·utilization·errors·traffic·changes·name·device) | `[NetworkFleetInterface { entity_id, device(DeviceRef), if_index, name, if_alias, status, critical, rank, speed_bps, expected_speed, speed_degraded, in_bps, out_bps, in_utilization, out_utilization, error_percent, discard_percent, changes_24h, last_change }]` | 감시 인터페이스만, ≤ 2,000행(넘으면 `meta.truncated`). rank 0이 가장 나쁨(down·중요 → down → 오류 → 사용률 → 속도 저하 → 정상). flapping = 24시간 상태 변경 ≥ 4 |
| `GET /network/events` | viewer | from, to(ISO-8601, 기본 최근 24시간, ≤ 30일), `kind`(state·trap·alert, 여러 개), `severity`(critical·warning·info, 여러 개, 화면은 "이상"으로 펼쳐 보냄), `device`(≤ 50), `site`, `room`, `critical`(true면 critical과 중요 인터페이스 이벤트만), `team`, limit(1~1,000, 기본 200), cursor | `[NetworkFleetEvent { key, ts, kind, severity, type, device(DeviceRef\|null), interface_entity_id, interface, from, to, detail, trap_id, trap_name, trap_oid, repeat_count, source, alert_event_id, rule_name }]` 최신 먼저 | 상태 이벤트(CH `ndm_event`)·트랩(`ndm_trap`, 수신 꺼짐이면 없음)·네트워크 알림(PG `alert_events`의 장비·인터페이스 대상)을 한 줄로 합친다. 심각도: device_down과 중요 인터페이스 down은 critical, SNMP 무응답·재부팅·속도 변경·엔진 id 변경·사라짐·그 밖 down은 warning, 나머지 info. 커서는 세 출처의 위치를 함께 담는다(같은 시각도 반복·누락 없음). `device`에 없거나 볼 수 없는 장비가 있으면 404(개수 API도 같다, SEC-135) |
| `GET /network/events/stats` | viewer | 위와 같은 필터(limit·cursor 없음) | `NetworkEventStats { step_seconds, buckets[{ ts, state, trap, alert, critical }], devices[{ device(\|null = 미매칭), state, trap, alert, total }](합계 내림차순), state, trap, alert, traps_enabled }` | 단계는 60·300·1,800·10,800·86,400초 중 칸 ≤ 360인 가장 작은 것. 개수 = 같은 필터의 목록 줄 수(트랩 반복 요약은 한 줄) |
| `GET /network/performance/top` | viewer | `metric`(if_util_max·if_util_avg·if_errors·if_discards·if_traffic·dev_cpu·dev_memory·dev_temperature·dev_response·dev_availability·dev_traps, 필수), from, to(≤ 31일), limit(1~50, 기본 10), `team` | `NetworkTop { metric, unit, source, rows[{ rank, device, interface_entity_id, interface, value, avg, max }] }` | 메트릭 질의와 같은 원본·롤업 선택(`source`). 인터페이스 순위는 감시 인터페이스만, 가용률은 낮은 순, 트랩은 수(CH `ndm_trap`) |
| `GET /network/performance/capacity` | viewer | limit(1~500, 기본 200), `team` | `NetworkCapacity { from, to, interfaces, with_forecast, rows[{ device, interface_entity_id, interface, if_alias, days, last_p95, slope, r_squared, date_80, date_90, status forecast·insufficient_data·not_rising·beyond_horizon, daily[30](null = 데이터 없음) }] }` | 지난 30일(오늘 제외) 일별 p95(시간 평균 사용률, 큰 방향)의 최소제곱 직선. 데이터 14일 미만은 예측 없음, 기울기 ≤ 0은 not_rising, 365일 넘으면 beyond_horizon, 이미 넘었으면 오늘. 감시 인터페이스 ≤ 5,000개 |
| `GET /network/devices/{entityId}/context` | viewer | | `NetworkDeviceContext { since, open_alerts[NetworkOpenAlert], location(\|null), recent_changes[Event](7일·≤ 10), neighbors{ total, by_state{}, unmanaged } }` | 장비 개요의 맥락 띠. 숨긴 장비 404 |

저장한 장비 목록 보기는 `/auth/me/preferences`의 `network_device_views`(§4.1, ≤ 10개 `{ name 1~40자, query ≤ 300자 }`, 전체 교체)에 둔다. 리포트 본문(§4.19)의 `network`는 모든 앱 리포트에만 있다(`ReportNetwork { devices, device_availability, critical_links, critical_link_availability, device_downs, lowest_availability[], most_downs[], top_utilization[] }`, 각 ≤ 10, 앱 리포트·장비 없음·ClickHouse 없음이면 null).

권한 매트릭스: `/network/*`은 viewer 이상·익명 401, `/admin/network/*`은 admin(viewer·operator 403). 트랩 목록·상세도 같고, 미매칭 트랩(장비 없음)은 admin만 본다(viewer·operator의 `unmatched=true`·`match=unmatched`는 403, 미매칭 행의 상세는 404).

### 4.28 토폴로지 지도·전산실 뷰 (ADR-0011 C-322, docs/25, SEC-131~133)

읽기는 viewer 이상, 쓰기는 operator 이상(viewer 403). 가시성은 4.27과 같다(관리자·앱 범위 `all`·장비에 배정된 팀): 볼 수 없는 장비는 지도에서 빠지고 개수(`hidden_devices`)만 주며, 랙에서는 `target: hidden` 블록(U 위치만, 엔터티·라벨·메모·상태·지표 null)이다. 사용자 문자열(이름·설명·라벨·메모)과 장비가 보고한 문자열(이웃 이름·포트)은 `x-argos-untrusted`, 이름·라벨의 제어 문자는 400 `control_character`(메모·설명은 줄바꿈·탭 허용). 모든 쓰기 객체는 `version`(1부터, 바뀔 때마다 1 증가)을 갖고, PUT 본문과 DELETE `?version=`에 읽은 값을 보내야 한다(없으면 400 `version: required`, 다르면 409 `version_conflict` `version: stale`). 엔터티 id는 부호 없는 10진 문자열, 지도·사이트·전산실·랙·구조물·항목 id는 UUIDv4. 상태 이름: 엔터티 `down`·`warning`·`unknown`·`ok`(랙·전산실·사이트는 더해 `empty`), 링크 `down`·`high_util`·`ok`·`unknown`. 감사: 지도·수동 링크 `TOPOLOGY_MAP_CHANGED`(대상 `topology_map`·`manual_link`), 전산실 객체 `FACILITY_CHANGED`(대상 `facility_site`·`facility_room`·`facility_rack`·`facility_structure`·`facility_rack_item`, 사유 created·updated·deleted, before·after는 바뀐 필드만), 가져오기 `FACILITY_IMPORTED`(대상 `setting`/`facility.import`, 사유 dry_run·applied, after에 개수).

| 경로 | 권한 | 요청 | 응답 | 비고 |
|---|---|---|---|---|
| `GET /network/topology` | viewer | `map`(저장 지도 id) 또는 `team`·`namespace`·`type`·`tag`(키 또는 `키:값`)·`device`(엔터티 id) 반복, `include_unmanaged`·`include_dependencies`(기본 true), `util_threshold`(50~99, 기본 80) | `NetworkTopology { nodes[TopologyNode { id, kind device·unmanaged, entity_id, name, address, namespace, device_type, vendor, state, open_alerts, teams[], location(TopologyLocation\|null: 첫 랙 위치), neighbors_collected_at, neighbors_stale, chassis_id }], links[TopologyLink { id(16진 16자), a·b TopologyLinkEnd { node, interface, if_index, interface_entity_id }, status, observed both_sides·one_side, stale, members, members_down, speed_bps, utilization_percent, protocols[] }], dependencies[{ from, to }], hidden_devices, truncated, as_of, util_threshold, map(TopologyMapRef\|null: id, name, layout_mode, layout, version) }` | 장비 ≤ 500(이름순)·미등록 ≤ 100·링크 ≤ 2,000에서 자르고 `truncated`. 가시성 집합·범위별 15초 캐시. 링크 id·미등록 노드 id(`u:` + 섀시 해시)는 안정적이다. 사용률은 실행기의 마지막 `snmp_interfaces` 계산(4분 넘으면 없음), 속도는 ifHighSpeed. 잘못된 매개변수 400(`util_threshold out_of_range`, `device invalid_id`·`too_many`, `type unknown_type`, 그 밖 `invalid_value`·`too_many`), 모르는 지도 404 |
| `GET /network/topology/links/{linkId}` | viewer | `map`?, `util_threshold`? | `TopologyLinkDetail { id, a, b(TopologyNode), status, util_threshold, members[TopologyLinkMember { id, a·b TopologyLinkEndDetail { node, node_name, interface, if_index, interface_entity_id, monitored, status, admin_status, oper_status, speed_bps, in_bps, out_bps, in_utilization_percent, out_utilization_percent, in_error_percent, out_error_percent, rates_at }, status, observed, stale, protocols[], last_seen }] }` | 한쪽이라도 볼 수 없는 링크·모르는 링크 404, 형식 오류 400 |
| `GET /network/topology/maps` | viewer | | `[TopologyMapSummary { id, name, description, scope(TopologyScope), layout_mode, positions, hidden_devices, version, updated_at, updated_by }]` 이름순 | ≤ 100. 볼 수 없는 장비 id는 `scope.devices`에서 빼고 `hidden_devices`로만 센다 |
| `GET /network/topology/maps/{mapId}` | viewer | | `TopologyMapDetail { id, name, description, scope, layout_mode, layout{노드 id: [x, y]}, hidden_devices, version, created_at, updated_at, updated_by }` | 볼 수 없는 장비는 범위·배치에서 빠진다. 모르는 지도 404 |
| `POST /network/topology/maps` · `PUT /network/topology/maps/{mapId}` (A: `TOPOLOGY_MAP_CHANGED`) | operator | `TopologyMapRequest { name(1~64자, 대소문자 무시 유일), description?(≤ 256자), scope?{ teams, namespaces, device_types, tags, devices(≤ 500), include_unmanaged, include_dependencies, util_threshold }, layout_mode? auto·manual, layout?{노드 id: [x, y]}(≤ 600, 정수 0~10,000), version(PUT 필수) }` | 201·200 `TopologyMapDetail` | 400 `invalid_request`(필드마다 detail: `name length·control_character`, `layout invalid_node_id`, `layout.<id> invalid_position`, `scope.devices invalid_id`, `scope.device_types unknown_type` 등), 409 `already_exists`(`name: taken`), 409 `version_conflict`, 400 `limit_exceeded`(`maps: too_many` 100, `layout: too_many` 600). PUT은 요청자가 볼 수 없는 장비의 범위·좌표를 그대로 둔다(SEC-132) |
| `DELETE /network/topology/maps/{mapId}?version=` (A: `TOPOLOGY_MAP_CHANGED`) | operator | | 204 | 409 `version_conflict`, 404. 그 지도를 쓰는 위젯은 "삭제됨"을 보인다 |
| (가산, ADR-0011 C-327) 지도 주석 | operator | `TopologyMapRequest`에 `annotations?{ areas[TopologyAreaBox { id([A-Za-z0-9_-]{1,32}, 종류 안 유일), x, y(0~10,000), w, h(1~10,000), name(1~64자), color blue·green·orange·red·purple·gray }], notes[TopologyTextNote { id, x, y, text(1~256자, 줄바꿈·탭 허용) }], submaps[TopologySubmapNode { id, x, y, map_id }], utilization_labels(불리언) }` | `TopologyMapDetail.annotations`(같은 모양), 지도를 그릴 때의 `TopologyMapRef`(`GET /network/topology?map=`의 `map`)에 `annotations` + `submaps[TopologySubmapStatus { id, map_id, name, status down·warning·ok·unknown·deleted, devices, down, warning }]`(대상 지도 범위의 볼 수 있는 장비로 계산, 목록 `TopologyMapSummary`에는 넣지 않음: 지도 100개마다 범위를 다시 풀지 않으려고) | 종류마다 ≤ 50(400 `limit_exceeded` `annotations.areas: too_many`), 저장 JSON ≤ 64 KiB(`topology_maps.annotations` V044). 모르는 대상 지도 400 `annotations.submaps[i].map_id: not_found`, 대상 지도가 지워지면 `deleted`. 이름·글은 `x-argos-untrusted` |
| `GET /network/topology/impact?device=&map=` | viewer | `device`(NETWORK_DEVICE 엔터티 id, 필수), `map`?(저장 지도: 그 범위 안에서 핵심 장비를 고른다) | `TopologyImpact { device, state, root?{ id, name }, root_basis dependency·core·self·none, affected[TopologyImpactNode { id, kind device·unmanaged, name, state, reason dependency·path }], affected_devices, affected_unmanaged, hidden_affected, links[링크 id], truncated, as_of }` | "이 장비가 멈추면": 뿌리(연결 요소의 의존 최상위, 없으면 링크 수 최대 장비)에서 그 장비를 빼면 닿지 않는 노드 ∪ 의존 하위(8단계). 링크 = LLDP·CDP + 수동 링크, 전 장비 ≤ 5,000(이름순)·15초 캐시. affected ≤ 2,000(상태 나쁜 순 → 이름). 볼 수 없는 장비와 그것만 보고한 미등록 이웃은 `hidden_affected` 개수만(SEC-135). 없거나 볼 수 없는 장비 404, `device` 없음 400 `device: required` |
| `GET /network/topology/manual-links?device=` | viewer | `device`?(그 장비가 한쪽 끝인 것만) | `TopologyManualLinks { links[TopologyManualLink { id, a·b TopologyManualLinkEnd { device, device_name, interface, if_index, interface_entity_id, interface_status }, description, status down·high_util·ok·unknown, observed, link_id, version, created_at, created_by, updated_at, updated_by }], hidden_links }` | ≤ 5,000. 상태는 고른 인터페이스로(임계 80, 감시 안 하거나 없으면 unknown). `observed`: 두 장비 어느 쪽의 LLDP·CDP 행이 같은 연결(고른 인터페이스가 있으면 그 인터페이스)을 보고하면 true이고 지도에는 관측 링크로 그린다. 한쪽 끝이라도 볼 수 없으면 빼고 `hidden_links`로만 센다. 없거나 숨은 `device` 404 |
| `POST /network/topology/manual-links` · `PUT …/manual-links/{linkId}` · `DELETE …?version=` (A: `TOPOLOGY_MAP_CHANGED`, 대상 `manual_link`) | operator | `TopologyManualLinkRequest { a_device, a_if_index?, b_device, b_if_index?, description?(≤ 128자), version(PUT 필수) }` | 201·200 `TopologyManualLink`, 204 | 400 `a_device|b_device: entity_not_found`(없음·숨김·장비 아님 같은 답, SEC-136), `b_device: same_device`, `a_if_index|b_if_index: interface_not_found`, `description: length|control_character`; 409 `already_exists`(`a_device: duplicate`: 같은 두 장비·같은 인터페이스, 방향 무관); 409 `version_conflict`; 400 `limit_exceeded`(`manual_links: too_many`, 5,000). 저장은 장비 UUID(장비 삭제 시 함께 삭제)와 인터페이스 기준 키·이름 사본(`topology_manual_links` V044) |
| `GET /facility/sites` | viewer | | `[FacilitySite { id, name, description, version, updated_at, rooms[FacilityRoomSummary { id, name, grid_cols, grid_rows, racks, status, counts(FacilityCounts { down, warning, unknown, ok, hidden, deleted }), version }] }]` 이름순 | 사이트 ≤ 50, 전산실 ≤ 200 |
| `GET /facility/rooms/{roomId}` | viewer | | `FacilityRoom { id, site_id, site_name, name, grid_cols, grid_rows, notes, version, status, counts, racks[FacilityRackCell { id, name, x, y, w, h, facing N·E·S·W, u_height, status, counts, items, version, numbering, notes(C-328 가산) }], structures[FacilityStructure { id, kind aisle·wall·door·ups·cooling·pillar·pdu·other, label, x, y, w, h, version }], as_of }` | 상태는 랙 항목 엔터티의 최악(빈 랙 `empty`, 숨김·삭제 항목은 상태에서 빠지고 개수만) |
| `GET /facility/racks/{rackId}` | viewer | | `FacilityRack { id, room_id, room_name, site_id, site_name, name, u_height, numbering bottom_up·top_down, x, y, w, h, facing, notes, version, status, counts, items[FacilityRackItem { id, u_start, u_size, face front·rear·full, kind device·patch_panel·blank·pdu·other, target entity·label·hidden·deleted, entity(FacilityEntity { id, kind network_device·host·database, name, address, device_type, state }\|null), label, notes, status, metrics(FacilityMetrics\|null), version }], as_of }` | `metrics`(최근 10분): 장비 cpu_percent·memory_percent·temperature_max_c·interfaces_up·interfaces_total·open_alerts(실행기), 호스트 cpu_percent·memory_percent·disk_max_percent·instances(메트릭 저장소·인스턴스 상태), DB collection_status·active_sessions·blocked_sessions(수집 대상·메트릭 저장소). 원천이 없는 값은 null. `deleted`는 엔터티가 지워진 항목(라벨 = 마지막 이름) |
| `GET /facility/locate?entity=` | viewer | 엔터티 id | `[FacilityLocation { site_id, site, room_id, room, rack_id, rack, item_id, u_start, u_size, face }]`(≤ 50) | 실장 안 됨 = 빈 목록, 모르는·볼 수 없는 엔터티 404, 형식 오류 400 |
| `POST /facility/sites` · `PUT /facility/sites/{siteId}` · `DELETE …?version=` (A: `FACILITY_CHANGED`) | operator | `{ name(1~64자, 대소문자 무시 유일), description?(≤ 256), version(PUT) }` | 201·200 `FacilitySite` · 204 | 삭제는 아래 전산실·랙·구조물·항목 전부. 409 `already_exists`(`name: taken`), `version_conflict`, 400 `limit_exceeded`(`sites: too_many`) |
| `POST /facility/rooms` · `PUT /facility/rooms/{roomId}` · `DELETE …?version=` (A) | operator | `{ site_id(생성만, 바꾸면 `immutable`), name(1~64, 사이트 안 유일), grid_cols(4~60), grid_rows(4~40), notes?(≤ 256), version(PUT) }` | 201·200 `FacilityRoom` · 204 | 격자를 줄여 랙·구조물이 밖에 남으면 400 `grid_cols`/`grid_rows: outside_grid` |
| `POST /facility/racks` · `PUT /facility/racks/{rackId}` · `DELETE …?version=` (A) | operator | `{ room_id(생성만), name(1~32, 전산실 안 유일), u_height?(1~60, 기본 42), numbering?, x, y, w?(1~2), h?(1~2), facing?(기본 N), notes?, version(PUT) }` | 201·200 `FacilityRack` · 204 | 랙·구조물과 겹침 400 `x: overlap`, 격자 밖 `x: outside_grid`, 항목 아래로 높이를 줄이면 `u_height: outside_rack`, `racks: too_many`(2,000) |
| `POST /facility/structures` · `PUT /facility/structures/{structureId}` · `DELETE …?version=` (A) | operator | `{ room_id(생성만), kind(aisle·wall·door·ups·cooling·pillar·pdu·other, wall은 V044), label?(≤ 32), x, y, w(1~60), h(1~40), version(PUT) }` | 201·200 `FacilityStructure` · 204 | 랙·다른 구조물과 겹침 금지(`x: overlap`) |
| `POST /facility/items` · `PUT /facility/items/{itemId}` · `DELETE …?version=` (A) | operator | `FacilityItemRequest { rack_id(생성만), u_start(1~), u_size?(1~20, 기본 1), face?(기본 front), kind?(엔터티 있으면 종류에서, 없으면 other), entity_id?, label?(≤ 64, 엔터티 없으면 필수), notes?(≤ 256), version(PUT) }` | 201·200 `FacilityRackItem` · 204 | 같은 면 U 겹침 400 `u_start: overlap`(full은 양면), 랙 밖 `outside_rack`, 모르는·볼 수 없는 엔터티 `entity_id: entity_not_found`, 라벨 없음 `label: required`, 랙당 120개 400 `limit_exceeded`(`items_per_rack: too_many`), 전체 20,000. 숨은 항목의 PUT·DELETE는 404 |
| `POST /facility/import` (A: `FACILITY_IMPORTED`) | operator | `FacilityImportRequest { csv, dry_run?(기본 false: 적용) }`, 머리글 `site,room,rack,u_start,u_size,face,entity,label,kind`(대소문자·순서 무관, `site,room,rack,u_start` 필수, entity는 id 또는 이름) | `FacilityImportResult { dry_run, rows, created, updated, failed, sites_created, rooms_created, racks_created, results[FacilityImportRow { line, action create·update·error, reason, item_id }] }` | 데이터 행 ≤ 2,000(`limit_exceeded`), 본문 ≤ 1MB. 없는 사이트·전산실·랙은 만든다(랙은 첫 빈 칸). 같은 랙·면·U 시작의 항목은 갱신. 줄 사유: `entity_not_found`(볼 수 없는 엔터티 포함)·`entity_ambiguous`·`overlap`·`outside_rack`·`invalid_u_start`·`invalid_u_size`·`invalid_face`·`invalid_kind`·`invalid_label`·`label_required`·`invalid_name`·`room_full`·`duplicate_row`·`limit_exceeded`·`hidden_item`·`extra_columns`. 새 전산실은 20×10, 새 랙은 42U. 모르는 열은 파일 거부(400 `csv: unknown_column:<이름>`). 적용은 한 트랜잭션 |
| `POST /facility/rooms/{roomId}/batch` (A: `FACILITY_CHANGED` 1행, 대상 `facility_room`, 사유 batch·batch_dry_run, after에 개수) | operator | `FacilityRoomBatchRequest { room?FacilityRoomPatch { name, grid_cols, grid_rows, notes?, version }, ops[FacilityRoomBatchOp { op create·update·delete, target rack·structure, id·version(update·delete), ref?([A-Za-z0-9_-]{1,32}, create), 랙 필드 name·u_height·numbering·x·y·w·h·facing·notes, 구조물 필드 kind·label·x·y·w(1~60)·h(1~40) }](≤ 500), dry_run? }` | `FacilityRoomBatchResult { dry_run, counts{ created, updated, deleted }, created[FacilityBatchCreated { op, ref, target, id }], room(FacilityRoom, dry run이면 null) }` | 편집 세션 저장(docs/26 4.2, C-328). 한 트랜잭션, 전부 아니면 무. update는 보낸 필드만 바꾸고 나머지는 현재 값(빈 문자열은 메모·라벨 지움). 순서: (1) 작업마다 형식 400 `ops[i].<필드>`, (2) 잠금 아래 버전: 하나라도 낡으면 409 `version_conflict` 작업마다 detail(`ops[i].version: stale`, `ops[i].id: gone`, `room.version: stale`, 현재 값은 싣지 않는다: 오류 본문은 필드·사유만, DSN-14-05 → 화면이 다시 읽어 차이를 보인다), (3) 최종 배치 검사(작업 순서 무관: 자리 바꾸기·이름 바꾸기 허용) 400 `ops[i].x: outside_grid|overlap`, `ops[i].name: taken|invalid`(`~`로 시작 불가), `ops[i].u_height: outside_rack`, `room.grid_cols|grid_rows: outside_grid`, 상한 `racks|structures: too_many`, 사이트 안 전산실 이름 409 `room.name: taken`. 거부된 저장은 감사 행 없음 |
| `POST /facility/racks/{rackId}/batch` (A: `FACILITY_CHANGED` 1행, 대상 `facility_rack`) | operator | `FacilityRackBatchRequest { ops[FacilityRackBatchOp { op, id·version(update·delete), ref?, u_start, u_size, face, kind, entity_id(빈 문자열 = 엔터티 떼기), label, notes }](≤ 200), dry_run? }` | `FacilityRackBatchResult { dry_run, counts, created, rack(FacilityRack, dry run이면 null) }` | 방 일괄과 같은 규칙. 볼 수 없는 엔터티 400 `ops[i].entity_id: entity_not_found`(모르는 id와 같은 답), 숨은 항목의 update·delete는 모르는 id처럼 409 `ops[i].id: gone`, 숨은 항목도 U를 차지한다(`ops[i].u_start: overlap|outside_rack`). 랙당 120·전체 20,000(`items_per_rack|items: too_many`) |
| `GET /facility/unplaced?kind=&q=&cursor=` | viewer | `kind`? network_device·host·database, `q`?(이름·주소 부분 일치, 대소문자 무시) | `[FacilityUnplacedEntity { entity(FacilityEntityRef), status }]` 이름순, ≤ 200 + `meta.next_cursor` | 볼 수 있는 실장 가능 엔터티 중 어느 랙에도 없는 것(SEC-135). 잘못된 kind 400 `kind: invalid`, 잘못된 커서 400 `filter_invalid` |
| `GET /facility/search?q=` | viewer | `q`(1~64자, 필수) | `[FacilitySearchHit { match entity·label·rack, entity?, label?, site_id, site, room_id, room, rack_id, rack, item_id?, u_start?, u_size?, face? }]` ≤ 50 | 장착된 볼 수 있는 엔터티의 이름·주소, 항목 라벨(엔터티가 숨은 항목은 제외), 랙 이름. 화면은 평면도의 랙과 입면도의 U를 강조한다(docs/26 3.1.6) |
| `GET /status-grid` | viewer | `kind`(필수: network_device·host·database), `team`·`tag` 반복, `namespace`·`type`(장비만, 그 밖은 400 `not_applicable`), `sort` problems_first(기본)·name | `StatusGrid { kind, total, counts{down, warning, unknown, ok}, tiles[StatusGridTile { entity_id, kind, name, status, open_alerts }](≤ 500), more, as_of }` | 상태 규칙은 랙 항목과 같다. 보이는 엔터티만. 대시보드 `status_grid` 위젯이 쓴다 |

대시보드 위젯 4종(사용자 정의 대시보드 정의, `docs/25` 4장): `network_topology { map(UUID\|"all"), labels? always·auto(기본)·never, problems_only?(불리언) }` 최소 6×4, `facility_room { room(UUID) }` 최소 4×3, `facility_rack { racks[UUID](1~4, 서로 다름), face? front·rear·both }` 최소 3×4, `status_grid { kind, team?[], namespace?[](장비만), type?[](장비만), tag?[], sort? problems_first·name }`(필터 값 목록 상한) 최소 3×2. 높이는 이 네 위젯만 8행까지(다른 위젯 4). 참조한 지도·전산실·랙이 없어도 저장된다(위젯이 "삭제됨" 표시). 위반은 400 `invalid_request`(`definition.widgets[i].options.<키>`: `required`·`invalid_id`·`not_a_boolean`·`too_many`·`duplicate`·`not_for_source`·`invalid_value`, 크기 `out_of_range`).

### 4.29 실시간 콘솔 펄스 (ADR-0011 C-329 (4), SEC-137)

| 메서드·경로 | 역할 | 요청 | 응답 | 비고 |
|---|---|---|---|---|
| `GET /live/pulse` | viewer | `app`(반복 또는 쉼표 목록, 1~12개, 필수, 양의 정수, 중복은 한 번), `seconds?`(1~600, 기본 600) | `[LivePulse]` 오래된 창부터: `LivePulse { window_end(ISO-8601, 1초 창의 끝), apps: [LivePulseApp] }`. `LivePulseApp { app_id, count, tps, avg_ms\|null, error_count, active\|null, instances: [LivePulseInstance] }`, `LivePulseInstance { instance_id, count, avg_ms\|null, error_count, active\|null, active_elapsed_ms: number[](내림차순 ≤ 200), active_truncated, active_at\|null, state(UP\|WARN\|BUSY\|STALE\|DOWN) }`. `meta.since` = 서버가 닫은 첫 창의 끝(없으면 생략), `meta.shown`·`total` = 창 수 | 서버 메모리의 앱별 600초 링(12 §3.7). 창은 초 끝 + 1.5초에 닫히고 그 뒤 도착한 행은 들어가지 않는다(D-15). `count`는 모든 종류(HTTP·BATCH·MESSAGE)의 끝난 트랜잭션, `tps` = `count`(1초 창), `avg_ms`는 건수 0이면 null, 앱 `active` = 인스턴스 `active` 합(모두 null이면 null). 인스턴스 `active`는 15초 안의 최신 요약(C-329 (5))과 전체 스냅샷 중 새 것, 경과 시간 목록은 최신 10초 창만 싣고 그보다 오래된 창은 `[]`(`active_truncated` = active > 0). 요청 앱마다 같은 순서로 행 하나(트랜잭션이 없어도 0 행). 앱 접근(C-276): 볼 수 없는 앱이나 모르는 앱이 하나라도 있으면 404. 오류: `app` 없음 400 `invalid_request`(`app: missing`), 0 이하 `invalid_value`, 13개 이상 400 `limit_exceeded`(`app: too_many_values`), `seconds` 범위 밖 400(`seconds: out_of_range`). rows 600 |

### 4.30 메뉴 표시 설정 (ADR-0011 C-332 (1), SEC-139)

| 메서드·경로 | 역할 | 요청 | 응답 | 비고 |
|---|---|---|---|---|
| `GET /ui/menu` | viewer | - | `UiMenu { hidden_areas: string[], hidden_screens: string[], beta_screens: string[] }` | 관리자가 숨긴 영역·화면 id와 서버가 정한 베타 화면 목록(고정, 15 화면 id: 네트워크 화면들·SLO). 저장 행이 없거나 읽을 수 없으면 빈 목록(읽을 수 없는 행은 WARN 1줄). 소스 PG `settings` 키 `ui.menu` |
| `PUT /admin/ui/menu` (A: `UI_MENU_CHANGED`) | admin | `UiMenuUpdateRequest { hidden_areas: string[], hidden_screens: string[] }`(둘 다 필수, 전체 교체, 빈 배열 = 모두 표시) | `UiMenu`(저장 뒤 값) | id `^[a-z][a-z0-9-]{0,63}$`(아니면 400 `invalid_value`), 목록마다 ≤ 100(400 `limit_exceeded` `too_many_values`), 중복은 한 번. 숨길 수 없는 id는 400 `not_hideable`: 영역 `overview`·`admin`, 화면 `live`·`overview`·`admin`·`admin-*`. 모르는 id는 받는다(다른 버전 UI의 화면). 숨김은 표시만 바꾸고 권한이 아니다: 숨긴 화면의 라우트·API는 그대로 열린다(SEC-139). 감사는 before/after 목록, 대상 `setting`(`ui.menu`) |

### 4.31 Kafka 통합 (ADR-0011 C-335, SEC-140·141, docs/27 3.2·4장)

관리(`/admin/kafka-clusters`)는 관리자 전용, 쓰기와 시험은 감사(`KAFKA_CLUSTER_CREATED`·`UPDATED`·`DELETED`·`TESTED`, 비밀번호 없음). 비밀번호는 쓰기 전용(응답은 `password_set`만). 조회(`/kafka/*`)는 viewer 이상이고 엔터티 가시성(C-289)을 따른다: 클러스터는 배정 팀, 브로커·그룹은 클러스터를 따른다. 숨김·없음은 모두 404. 이름·주소·토픽·그룹 이름은 `x-argos-untrusted`.

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /admin/kafka-clusters` | admin | | `[ClusterView]` 이름순(`health { state pending·ok·warning·critical·unknown·disabled, reason, hint, detail(클래스 이름만), facts, last_run_at, last_ok_at, duration_ms, next_run_at }`, `entity_id`, `kafka_cluster_id`) | ≤ 50 |
| `POST /admin/kafka-clusters` | admin | `ClusterRequest { name, env?, bootstrap_servers[](host:port ≤ 10), security_protocol(plaintext·ssl·sasl_plaintext·sasl_ssl), sasl_mechanism?(scram_sha_512·scram_sha_256·plain·aws_msk_iam), username?, password?, ca_bundle?, tls_verify_hostname?, msk_cluster_arn?, aws_role_arn?(aws_msk_iam만), interval_seconds?(15~300, 30), group_include?·group_exclude?·topic_include?·topic_exclude?(정규식 ≤ 256), watched_topics?[{ topic 또는 regex, max_idle_seconds?(기본 600) }], stall_window_seconds?(60 이상, 300), expected_brokers?, enabled?, team_ids?[] }` | 201 `ClusterView`(`entity_id`는 등록 때 만든 클러스터 엔터티: MSK ARN 또는 `kafka-reg:<id>`, docs/27 2.1) | 400 필드·코드, 409 이름 중복, 비밀번호는 SCRAM·PLAIN만(아니면 `not_applicable`) |
| `GET /admin/kafka-clusters/{id}` | admin | id UUIDv4 | `ClusterView` | 404 |
| `PUT /admin/kafka-clusters/{id}` | admin | `ClusterRequest`(전체 교체, `password` 없으면 같은 목적지일 때만 유지) | `ClusterView` | 목적지가 바뀌면 400 `password` `required_for_destination_change`. bootstrap·ARN이 바뀌면 학습한 cluster.id·브로커를 버림 |
| `DELETE /admin/kafka-clusters/{id}` | admin | | 204 | 수집과 `kafka_cluster_up` 쓰기가 바로 멈춤, 엔터티·지표는 범용 규칙으로 남음 |
| `POST /admin/kafka-clusters/test`, `POST /admin/kafka-clusters/{id}/test` | admin | 접속 설정(저장된 클러스터는 본문 없이도, 비밀번호 없으면 같은 목적지일 때 저장값) | `TestResult { status ok·warning·failed, reason, hint, duration_ms, steps[{ step connect·topics·offsets·groups·configs, status ok·warning·failed·skipped, reason, detail, duration_ms }], facts }` | heavy 레이트 리밋, 읽기 호출만 |
| `GET /kafka/clusters` | viewer | | `ClusterList { clusters[ClusterRow { entity_id, name, env, sources[](admin_client·cloudwatch), state up·down·unknown·pending·disabled, reason, hint, msk_cluster_arn, kafka_cluster_id, brokers_up, brokers_expected, controller_present, partitions_offline·under_replicated·under_min_isr, topics, topics_inflow_stopped, consumer_groups, groups_stalled, groups_inactive_with_lag, max_lag_seconds, last_poll_at }], truncated }` | 보이는 `kafka_cluster` 엔터티 이름순 ≤ 500. Admin API 등록 클러스터는 마지막 수집, AWS 통합만 찾은 MSK 클러스터는 최근 15분 `aws_msk_*` 지표 |
| `GET /kafka/clusters/{entityId}` | viewer | 엔터티 id(부호 없는 10진) | `ClusterDetail { cluster, controller_id, brokers[], topics[], groups[], limit_exceeded, snapshot_at }`(브로커: id·호스트·포트·rack·up·마지막 본 시각·`runs_on` host 엔터티·MSK CPU·디스크, 토픽: 파티션 상태·초당 유입·감시·정지 초, 그룹: 상태·멤버·지연·시간 지연·정체·멤버 없이 지연) | 토픽은 Admin API 출처만. 형식 오류 400, 숨김·없음 404. 등록 클러스터의 마지막 폴이 실패한 동안(상태 down) 브로커 `up`과 목록의 `brokers_up`은 null(알 수 없음), `last_seen`은 메타데이터에 마지막으로 있던 시각(ADR-0011 C-341 (4)) |
| `GET /kafka/clusters/{entityId}/groups/{groupEntityId}` | viewer | | `GroupDetail { group, cluster_entity_id, cluster_name, sources, topics[{ topic, partitions, lag, lag_max, lag_seconds, lag_seconds_lower_bound, stalled }], snapshot_at }` | 그룹이 그 클러스터의 member_of가 아니면 404 |

### 4.32 호스트 에이전트와 호스트 (ADR-0011 C-336, SEC-142·143, docs/27 3.3·4장)

관리(`/admin/host-agents*`)는 관리자 전용이고 토큰 발급·폐기, 호스트 퇴역·다시 묶기는 감사(`HOST_TOKEN_ISSUED`·`HOST_TOKEN_REVOKED`·`HOST_AGENT_RETIRED`·`HOST_AGENT_REBOUND`, 토큰 원문 없음). 수신 쪽 감사는 `AGENT_AUTH_FAILED`(폐기·만료 토큰, 토큰당 시간당 1행)·`HOST_AGENT_BINDING_REFUSED`(다른 토큰에 묶인 호스트, 시간당 1행)(ADR-0011 C-339, docs/27 3.3.9). 조회(`/hosts*`)는 viewer 이상이고 엔터티 가시성(C-289)을 따른다(숨김·없음 모두 404). 호스트 이름·태그·마운트 경로·프로세스 이름·nginx 라벨·에이전트 버전·os는 `x-argos-untrusted`. 에이전트의 보고 자체는 REST가 아니라 수집 포트의 OTLP `MetricsService/Export`(호스트 토큰, docs/27 3.3.2)와 로그 `LogsService/Export`(C-340, docs/27 3.3.10). 호스트 로그 조회는 4.20의 전역 `/logs/*`.

원격 수집 설정(ADR-0011 C-342, SEC-145, docs/27 3.3.11): 수집 프로필 관리(`/admin/host-agents/profiles*`·`profile-assignments`·`tokens/{id}/default-profile`)는 관리자 전용이고 감사(`HOST_AGENT_PROFILE_CHANGED`·`HOST_AGENT_PROFILE_ASSIGNED`). 호스트 동기화 스크립트의 두 끝점(`/host-agent/settings*`)은 세션이 아니라 **호스트 토큰 Bearer**로만 인증하고(역할 매트릭스에는 `public`, 처리기가 먼저 401), 쿠키를 읽거나 쓰지 않으며 `Cache-Control: no-store`, CSRF 면제는 Bearer가 있는 상태 보고 한 경로(16 7.6). 호스트의 거부는 감사 `HOST_AGENT_SETTINGS_REJECTED`(호스트·버전당 시간당 1행). 설정 본문은 `text/plain`(POSIX sh가 줄 단위로 읽음, 린트 규칙 7의 예외 `BINARY_DOWNLOADS`).

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /admin/host-agents/tokens` | admin | | `[HostTokenView { token_id, name, prefix(16자), state active·revoked·expired, created_by, created_at, expires_at, revoked_at, last_used_at, teams[{ id, name }], hosts(묶인 active 호스트 수), default_profile_id(null = Default, C-342) }]` | 원문·해시 없음 |
| `POST /admin/host-agents/tokens` (A: `HOST_TOKEN_ISSUED`, 기본 프로필이 있으면 `HOST_AGENT_PROFILE_ASSIGNED`도) | admin | `IssueHostTokenRequest { name(1~64자), expires_in_days?(1~3650, 기본 365), no_expiry?(true면 무기한, C-339 (5)), teams?([팀 id UUIDv4] ≤ 20, 묶이는 호스트가 받는 팀, C-341 (1)), default_profile_id?(UUIDv4, 이 토큰 호스트의 기본 수집 프로필, C-342) }` | 201 `IssuedHostTokenResponse { token_id, token(1회), prefix, name, expires_at, collector_address }`, `Cache-Control: no-store` | 400 필드(`expires_in_days/conflict`: 둘 다 줌, `teams/invalid\|too_many\|not_found`, `default_profile_id/invalid\|not_found`) |
| `DELETE /admin/host-agents/tokens/{tokenId}` | admin | `reason?`(≤ 512자), id UUIDv4 | 204 | 404, 폐기 후 5초 안 수신 거부 |
| `GET /admin/host-agents` | admin | | `[HostAgentRow { entity_id, host, state active·retired, up, first_report, last_report, agent_version, agent_outdated(서버가 고정한 수집기 버전보다 낮으면 true, 형식을 모르면 null, C-344 (2)), os(배포판 이름·버전), token_id(묶인 토큰, null = 풀림), bound_at, retired_at, nginx[{ endpoint, last_seen }], settings(HostSettingsFacts 또는 null) }]` 호스트 이름순 | |
| `PUT /admin/host-agents/{entityId}` | admin | `HostAgentStateRequest { state: active·retired }` | `HostAgentRow` | 400 상태·id, 404 보고한 적 없는 호스트. retired면 `host_agent_up`·`nginx_up`을 더 쓰지 않음, 묶인 토큰으로 다시 보고하면 active |
| `POST /admin/host-agents/{entityId}/rebind` (A: `HOST_AGENT_REBOUND`) | admin | `HostAgentRebindRequest { token_id? }`(본문 없음·`{}` 가능) | `HostAgentRow` | token_id 없음: 묶음을 풀어 다음에 받아들인 보고의 토큰에 묶임. 있음: 그 토큰에 바로 묶음(묶인 토큰의 팀을 더함). 400 `token_id/invalid\|not_found\|not_active`·id, 404 보고한 적 없는 호스트. 토큰 지정 묶기는 관리자 결정이라 토큰당 호스트 상한을 보지 않는다(풀린 호스트가 다음 보고로 묶일 때는 상한을 본다). 토큰 교체 절차는 docs/27 3.3.9.2 |
| `GET /admin/host-agents/config` | admin | `server?`(기본 `argos.collector.public-address`), `env?`, `process?`(반복, `name` 또는 `name=regex`), `nginx_status_url?`(반복), `log?`(반복, `<glob>[=<source>]`, C-340), `nginx_access_log?`·`nginx_error_log?`(반복), `journald?`, `journald_unit?`(반복), `top_processes?`(0~50), `http_check?`(반복 ≤ 20, `<name>=<url>`), `custom_metrics_otlp?`, `custom_metrics_statsd?`(1024~65535), `ca_file?`, `server_name?`, `ec2?`(true `--ec2 on`, false `--ec2 off`, 없음 `--ec2 auto`, C-345 (1)), `plaintext?`, `api_url?`(원격 설정, https, http는 plaintext일 때만), `remote_settings?`(false면 `--remote-settings off`), `allow_log_root?`·`allow_log_pattern?`·`deny_remote?`(반복, 로컬 정책 플래그), `profile_id?`(원격 모드의 프로필, 기본 Default), `telemetry_port?`(두 모드, install.sh `--telemetry-port`: 1024~65535, 4317·4318 제외, 기본 8888) | `HostAgentConfigView { config(YAML, 토큰 없음), file_name, collector_version, install_command, mode local·remote }` | 400 `detail`의 키 = 틀린 옵션(server·env·process·nginx_status_url·log·nginx_access_log·nginx_error_log·journald·ca_file·server_name·top_processes·http_check·custom_metrics_statsd·api_url·allow_log_root·allow_log_pattern·deny_remote·profile_id·telemetry_port, 숫자가 아닌 `telemetry_port`는 `invalid_format`). `telemetry_port`가 8888이 아니면 두 모드 모두 명령의 `--package` 바로 앞에 `--telemetry-port N`이 오고 설정은 그 포트(자기 스크레이프 대상·텔레메트리 리더 `port`)로 렌더한다. 원격 모드(`api_url`이 있고 `remote_settings`가 false가 아님)는 수집 매개변수가 오면 400 `<매개변수>: not_in_remote_mode`, 설치 명령에 수집 옵션 없음, 설정은 프로필을 그 버전·`remote`로 렌더. `install.sh --print-config`와 같은 템플릿 |
| `GET /admin/host-agents/profiles` | admin | | `[ProfileResponse { id, name, description, options(정규형 줄, LF 끝), lines[], version, built_in, updated_by, updated_at, hosts(지정된 호스트 수), tokens(기본으로 쓰는 토큰 수), warnings[](기본 로컬 정책 호스트가 거부할 로그 경로: `{ line, option, code: log_root_not_default\|log_name_not_default, message }`) }]` Default 먼저, 이름순, ≤ 500 | 이름·설명·옵션은 운영자 입력 |
| `GET /admin/host-agents/profiles/{profileId}` | admin | id UUIDv4 | `ProfileResponse` | 400 id, 404 |
| `POST /admin/host-agents/profiles` (A: `HOST_AGENT_PROFILE_CHANGED`) | admin | `CreateProfileRequest { name(1~64자, 제어 문자 없음), description?(≤ 512자), options?(install.sh 문법 줄) }` | 201 `ProfileResponse`(version 1) | 400 `name/required\|invalid`, `description/invalid`, `options[<줄>]/<코드>`(message는 "The options are invalid: line <줄>: <첫 문제의 고정 문구>", 최대 50: `option_not_remote`·`option_unknown`·`comment_not_kept`·`value_required`·`value_not_allowed`·`<옵션>_invalid`·`option_repeated`·`duplicate`·`too_many`·`log_path_denied`·`log_path_brackets`(원격 로그 경로의 `[ ]`)·`line_too_long`·`line_invalid`·`too_many_lines`·`too_large`), 400 `limit_exceeded`(500개), 409 `already_exists`(이름, 대소문자 무시) |
| `PUT /admin/host-agents/profiles/{profileId}` (A: `HOST_AGENT_PROFILE_CHANGED`) | admin | `UpdateProfileRequest { version?, name?, description?, options? }`(없는 필드는 그대로) | `ProfileResponse` | 옵션 정규형이 바뀔 때만 version +1. 409 `version_conflict`(`version/stale`), 그 밖 POST와 같은 400·409. Default도 고칠 수 있다 |
| `DELETE /admin/host-agents/profiles/{profileId}` (A: `HOST_AGENT_PROFILE_CHANGED`) | admin | id UUIDv4 | 204 | 409 `invalid_state`(`profile/built_in`: Default, `profile/in_use`: 호스트 지정·토큰 기본, 메시지에 호스트·토큰 수), 404 |
| `POST /admin/host-agents/profiles/preview` (감사 없음, 저장 없음) | admin | `PreviewRequest { options?, profile_id? }`(options가 없으면 그 프로필의 저장된 옵션·버전) | `PreviewResponse { valid, lines[], problems[OptionProblem { line, option, code, message }], warnings[OptionProblem](기본 로컬 정책 밖의 로그 경로: `log_root_not_default`·`log_name_not_default`), config(원격 모드 렌더 결과 또는 null), version, collector_version, settings_body(호스트가 받을 본문 또는 null) }` | 읽을 수 있는 요청이면 항상 200 |
| `PUT /admin/host-agents/profile-assignments` (A: `HOST_AGENT_PROFILE_ASSIGNED`) | admin | `AssignRequest { entity_ids[](1~1000, host 엔터티), profile_id(UUIDv4 또는 null = 지정 해제) }` | `AssignResponse { hosts, changed }` | 400 `entity_ids/required\|invalid\|too_many\|not_host`, `profile_id/invalid\|not_found` |
| `PUT /admin/host-agents/tokens/{tokenId}/default-profile` (A: `HOST_AGENT_PROFILE_ASSIGNED`) | admin | `TokenDefaultRequest { profile_id(UUIDv4 또는 null = Default) }` | `TokenDefaultResponse { token_id, default_profile_id }` | 404 토큰, 400 `profile_id/invalid\|not_found` |
| `POST /admin/enrollment-codes` (A: `ENROLLMENT_CODE_CREATED`, Java 코드면 `TOKEN_ISSUED`도) | admin | `EnrollmentCodeCreateRequest { kind: host\|java, name(1~64자), teams?([UUIDv4] ≤ 20, 호스트만), profile_id?(UUIDv4, 호스트만), app_id?(Java 필수, 이름이 `[A-Za-z0-9._-]{1,64}`), env?(Java, 기본 앱의 환경), max_uses?(1~1000, 기본 50), expires_in_hours?(1~168, 기본 24), api_url(`https://host[:port][/path]`, 수집기가 평문일 때만 http, 셸 문자 거부), run_as_user?(Java만, 소문자 사용자 이름, root 금지) }` | 201 `EnrollmentCodeCreated { enrollment(EnrollmentCodeView), code(1회), install_command, install_command_private_ca }`, `Cache-Control: no-store` | ADR-0011 C-346, SEC-147, docs/27 3.3.14. 명령은 `curl -fsSL <url>/install/<host\|java>.sh \| sudo sh -s -- --url <url> --code <code>`(Java는 ` --user <u>`), 사설 CA 변형은 `curl -fsSL --cacert /path/to/argos-ca.pem …`과 ` --ca-file /path/to/argos-ca.pem`. 400 필드(`kind`·`name`·`max_uses`·`expires_in_hours`·`api_url`(required\|invalid)·`run_as_user`·`teams`(invalid\|too_many\|not_found)·`profile_id`·`app_id`(required\|not_found\|not_allowed\|name_not_installable)·`env`), 활성 100개 409 `invalid_state`(`enrollment_codes: active_limit`), 앱 활성 토큰 5개 409 `token_limit`, 마스터 키 없으면 Java 409 `secret_unavailable`(방어 코드: 마스터 키 없는 서버는 기동하지 않음, C-226 (2)) |
| `GET /admin/enrollment-codes` | admin | `kind?`(host\|java) | `[EnrollmentCodeView { id, kind, name(untrusted), code_prefix(12자), state active\|expired\|exhausted\|revoked, max_uses, uses, created_at, expires_at, revoked_at, created_by_name, teams[], profile_id, app_id, app, env, app_token_id }]` 최신 순 ≤ 500 | 코드 원문·해시 없음. 읽기 전에 끝난 코드의 봉투를 지운다 |
| `GET /admin/enrollment-codes/{codeId}/uses` | admin | id UUIDv4 | `[EnrollmentUseView { used_at, host_name(untrusted), address, os, arch, result issued\|bound_to_other_token, host_token_id, entity_id(부호 없는 10진 문자열) }]` 최신 ≤ 200 | 404 코드. 성공한 교환만(거부는 감사) |
| `DELETE /admin/enrollment-codes/{codeId}` (A: `ENROLLMENT_CODE_REVOKED`) | admin | id UUIDv4 | 200 `EnrollmentCodeView`(`state: revoked`) | 404. 봉투를 곧바로 지움. 이미 발급한 토큰은 그대로(토큰 폐기는 따로) |
| `POST /enroll` (A: `ENROLLMENT_USED`·`ENROLLMENT_REFUSED`, 호스트면 `HOST_TOKEN_ISSUED`·기본 프로필이 있으면 `HOST_AGENT_PROFILE_ASSIGNED`) | public(코드) | `EnrollRequest { code, kind: host\|java, host_name?(호스트 필수, `[a-z0-9][a-z0-9._-]{0,252}` 소문자화), os?(`[a-z0-9._-]{1,32}`), arch?(amd64\|arm64, 호스트 필수), package?(rpm\|tar.gz, 호스트 필수) }` | 200 `EnrollResponse` 평평한 값(따옴표·역슬래시·공백 없음). 호스트: `kind, token(새 argos_h_, 이름 <코드 이름>/<호스트>, 코드의 팀·기본 프로필, 365일), collector_address(host:port), collector_tls, collector_server_name(""), bound_to_other_token, host_agent_tarball_sha256, otelcol_version, package_file, package_sha256, package_on_server`. Java: `kind, token(코드의 앱 토큰), app, env, collector_address, collector_tls, collector_server_name, agent_tarball_sha256, agent_jar_sha256, agent_version` | 쿠키 없음·CSRF 면제(16 7.6)·`no-store`. 401 `enroll_code_invalid`(detail `code`: unknown\|expired\|exhausted\|revoked), 400 `enroll_kind_mismatch`(detail `kind: mismatch`), 400 `invalid_request`(본문 형식, 실패로 세지 않음), 429 `rate_limited` + `Retry-After`(주소당 거부 분당 10 → 10분), 409 `secret_unavailable`(Java 봉투가 열리지 않음, 사용 수 그대로), 404 서버 빌드에 내려받을 파일이 없음(사용 수 그대로) |
| `GET /host-agent/settings` | 호스트 토큰(Bearer `argos_h_…`) | `host`(host.name), `instance_id?`(`i-[0-9a-f]{8,32}`, 검사만), 헤더 `If-None-Match?` | 200 `text/plain; charset=utf-8`: `# argos-host-settings 1`, `# profile <이름>`, `# version <n>`, 옵션 줄(정규형). `ETag: "<profile id>-<version>"`, `Cache-Control: no-store`, `Set-Cookie` 없음. 304 ETag 일치 | 400 `host`·`instance_id`, 401 없음·형식 오류·모르는·폐기·만료 토큰, 403 `host/bound_to_other_token`, 429 `Retry-After`(호스트당 10초 1회 → 10, 토큰당 초당 100 → 1, 주소당 인증 실패 분당 20 → 60, 새 호스트·토큰당 행 상한 → 60·3600), 503 저장소 |
| `POST /host-agent/settings/status` (A: 거부 때 `HOST_AGENT_SETTINGS_REJECTED`, 호스트·버전당 시간당 1행) | 호스트 토큰(Bearer) | `text/plain` 줄 `key value`: `host`, `version`(0 = 없음), `state` applied·rejected·unchanged, `reason?`(rejected, 500자로 자름), `agent?`, `sync?`, `mode?` local·remote, `policy?`(≤ 500자, `k=v,…`), `os?`(128자로 자름). 모르는 키 무시, ≤ 8 KiB·≤ 50줄 | 204, `Cache-Control: no-store` | 400 필드(`body/required\|too_large\|too_many_lines\|control_character`, `host`·`version`·`state`·`agent`·`sync`·`mode`·`policy/too_long`), 그 밖 GET과 같음. CSRF 검사 없음(Bearer가 있을 때만; Bearer 없는 POST는 다른 POST처럼 CSRF 403, 호스트 토큰이 아닌 Bearer는 401) |
| `GET /hosts` | viewer | `q?`(이름·별칭 부분 일치), `tag?`(`key:value`, 반복 ≤ 20), `source?`(host_agent·ec2·java_agent), `sort?`(name·status·cpu·memory·disk·load), `limit?`(1~500, 기본 200) | `HostList { hosts[HostRow { entity_id, name, env, status up·down·retired·unknown, sources[], cpu_utilization, memory_utilization, disk_max_utilization, load_5m_per_cpu, tags, last_report, last_seen, agent_version, agent_outdated, settings(HostSettingsFacts { profile_id, profile_name, profile_source host·token·default, desired_version, applied_version, sync_state never·pending·applied·rejected, reason, last_sync, last_status, sync_version, mode, policy{}, reported_version, reported_mode } 또는 null) }], truncated }` | 최신값은 최근 5분의 마지막 값. `settings`는 호스트 에이전트 호스트만(C-342) |
| `GET /hosts/{entityId}` | viewer | 엔터티 id(부호 없는 10진) | `HostDetail { host(HostRow), aliases[], agent(보고 사실(`agent_outdated`, `expected_version` = 서버가 고정한 수집기 버전, `settings` 포함) 또는 null), cpu_count, memory_total_bytes, swap_utilization, uptime_seconds, filesystems[{ mountpoint, fs_device, fstype, utilization, inodes_utilization, size_bytes }], processes[{ process, count, cpu_percent, memory_rss_bytes }], nginx[], instances[{ entity_id, name, app_id, instance_id }] }` | 400 id, 404 숨김·없음·host 아닌 엔터티 |
| `GET /hosts/{entityId}/log-sources` | viewer | 엔터티 id | `LogSources { entity_id, mode, settings_version(적용 버전, 0 = 없음), sources[LogSource { source, pattern, option log·nginx_access_log·nginx_error_log·journald·unconfigured, state receiving·silent·not_seen, last_line, lines_1h, lines_24h, files[{ file, last_line, lines_1h, lines_24h }] }], truncated }` | CH `logs` 24시간, 파일 ≤ 500(`x-argos-limits`), 원천은 호스트가 적용한 버전의 옵션(C-343 (5)), 400 id, 404 숨김·없음 |
| `GET /hosts/{entityId}/processes` (C-343 (1), docs/27 3.3.12.7, 원천 `host_processes`, 범위 ≤ 2분, 행 ≤ 100, 10초) | viewer(호스트 가시성) | 엔터티 id, `at?`(ISO-8601, 기본 지금: `at` 이하 2분 안의 가장 새 스크레이프), `sort?`(`cpu` 기본·`memory`) | `HostProcesses { entity_id, at, snapshot_at(없으면 null), sort, processes[HostProcess { name(신뢰할 수 없음), processes, cpu_percent(null 가능, 한 코어 기준 %), rss_bytes }] }`. pid·명령줄·소유자는 없다 | 400 `entityId/invalid`·`sort/invalid`·`at/invalid_format`(UTC `…Z`), 404 호스트 아님·볼 수 없음 |
| `GET /hosts/{entityId}/checks` (C-343 (2), 원천 범용 메트릭, 12시간 창 1분, 검사 ≤ 20) | viewer(호스트 가시성) | 엔터티 id | `HostHttpChecks { entity_id, checks[HostHttpCheck { name(신뢰할 수 없음), up(true·false·null), status(마지막 상태 코드, 0 = 응답 없음, null), duration_ms(null 가능), last_at, since(현재 상태가 시작된 분: 마지막 변화, 없으면 검사의 첫 값), since_window_start(창 시작부터 값이 있고 바뀐 적 없음), stale(3분 동안 값 없음) }] }`, 이름순. 검사 URL은 없다 | 400 `entityId/invalid`, 404 |
| `GET /hosts/{entityId}/agent-health` (C-343 (4), 원천 범용 메트릭, 1시간) | viewer(호스트 가시성) | 엔터티 id | `HostAgentHealth { entity_id, reporting(5분 안에 자기 상태가 옴), queues[HostAgentQueue { exporter(신뢰할 수 없음), signal, size, capacity, percent }], send_failed_1h{signal → 개수}, refused_1h{signal → 개수}, memory_bytes, uptime_seconds }` | 400 `entityId/invalid`, 404 |

명령 한 줄 설치가 로그인 없이 받는 파일(ADR-0011 C-346, SEC-147, `/api` 밖이라 OpenAPI에 없음, GET·HEAD만, 보안 헤더, SPA 대체에 먹히지 않음): `/install/host.sh`·`/install/java.sh`(빌드가 넣은 부트스트랩, `text/plain; charset=UTF-8`, `Cache-Control: no-cache`, ETag `"sha256-<hex>"`·304), `/downloads/argos-host-agent.tar.gz`(`application/gzip`, 재현 가능한 묶음, SHA-256은 교환 응답·`/about`), `/downloads/host-agent/<파일>`(`argos.downloads.host-agent-dir`에 있고 이름·SHA-256이 고정 목록과 같을 때만, `application/x-rpm`·`application/gzip`). 그 밖은 404 `not_found`, 동시 전송 8개를 넘으면 429 `rate_limited`(`Retry-After: 10`).

### 4.33 AWS 계정 연결 (ADR-0011 C-334, SEC-141, docs/27 3.1·4장)

관리(`/admin/aws-accounts`)는 관리자 전용, 쓰기와 시험은 감사(`AWS_ACCOUNT_CREATED`·`UPDATED`·`DELETED`·`TESTED`, 액세스 키 id는 끝 4자만, 비밀 키·external id 없음). 비밀 액세스 키는 쓰기 전용(응답은 `secret_set`과 가린 키 id `****XXXX`만). 조회(`/aws/*`)는 viewer 이상이고 엔터티 가시성(C-289)을 따른다: EC2 호스트는 앱 또는 배정 팀(EC2 팀 태그가 처음 본 호스트에 배정), MSK 클러스터는 배정 팀. 숨김·없음은 모두 404. 계정 이름·태그 값·DNS 이름·ARN은 `x-argos-untrusted`.

| 메서드·경로 | 역할 | 파라미터·본문 | 응답 | 제한·비고 |
|---|---|---|---|---|
| `GET /admin/aws-accounts` | admin | | `[AccountView]` 이름순(`estimate_usd`, `cost { status pending·ok·cost_limited, estimate_usd, requested_usd, limit_usd, metrics_per_poll, requested_per_poll, dropped_per_poll, dropped_targets, checked_at }`(docs/27 3.1.5: 실행기가 발견마다 상한에 비춰 줄인 CloudWatch 요청), `inventory { instances, burstable, clusters, brokers, consumer_lag_pairs, cwagent_series, extra_series, metrics_per_poll }`, `region_status[{ region, aws_account, serverless_clusters, inventory, items[{ item ec2·msk·cloudwatch·cwagent·extra_metrics, status pending·ok·warning·critical, reason, hint, detail, permission(실패한 IAM 동작), last_ok_at, checked_at }], extra_metrics[{ index(항목 번호), found(ListMetrics가 찾은 맞는 시리즈), polled(≤ 500) }] }]`. C-347 설정 필드: `period`, `settle_minutes`, `cwagent_namespace`(빈 값 = 끔), `extra_metrics[{ namespace, metric, stat, dimensions, resource_dimension, per_second, period, name(준 이름 또는 null), stored_name }]`, `import_tags`, `exclude_tag_keys[]`, `endpoints[{ service, region(null = 모든 리전), url }]`, `teams[]`(팀 id), `external_id`(만들 때 UUID)) | ≤ 50 |
| `POST /admin/aws-accounts` | admin | `AccountRequest { name(1~64, 대소문자 무시 고유), enabled?, auth(access_key·instance_role), access_key_id?(AKIA…), secret_access_key?(40자, 쓰기 전용), role_arn?, external_id?, regions[](1~10, 한 파티션), services[](ec2·msk), ec2_tag_filters?{키: 값}(≤ 10, `aws:` 키 거부), env_tag?, team_tag?, name_tag?, flow_watch_clusters?[](≤ 50), status_interval_seconds?(60~3600, 60), cloudwatch_interval_seconds?(60~3600, 300), monthly_cost_limit_usd?(1~10000, 50), period?(auto·60·300, auto), settle_minutes?(1~15, 3), cwagent_namespace?(≤ 255, CWAgent, 빈 값 = 끔), extra_metrics?[{ namespace, metric, stat(Average·Sum·Minimum·Maximum·SampleCount·p50~p99.9), dimensions?{이름: 값 또는 *}(≤ 10), resource_dimension?(dimensions 중 하나), per_second?(Sum만), period?(60·300, 300), name?(`aws_cw_`로 시작) }](≤ 50), import_tags?(true), exclude_tag_keys?[](glob ≤ 50), endpoints?[{ service monitoring·ec2·sts·kafka, region?(연결의 리전 중 하나), url(https, 그 서비스의 AWS 엔드포인트 이름만, 443, 경로 없음, SEC-141) }], teams?[](팀 id ≤ 20), regenerate_external_id?(PUT만) }`(C-347, docs/27 3.1.8) | 201 `AccountView` | 400 필드·코드(C-347: `endpoints[i].url` `https_required`·`host_not_allowed`·`port_not_allowed`·`path_not_allowed`·`invalid`, `extra_metrics[i].<필드>`, `settle_minutes` `out_of_range`, `period`, `teams` `not_found`), 409 `already_exists`(이름), 422 `cost_limit`(월 추정 > 상한, detail `cloudwatch_interval_seconds`). 켜진 연결은 시험과 같은 발견을 요청 안에서 돌려 추정(리전당 클러스터 200개까지), 발견이 실패하면 저장하고 `cost.status` = `pending`(과금 호출 없음) |
| `GET /admin/aws-accounts/{id}` | admin | id UUIDv4 | `AccountView` | 404 |
| `PUT /admin/aws-accounts/{id}` | admin | `AccountRequest`(전체 교체, `secret_access_key` 없으면 저장값 유지, 키 id가 바뀌면 필수, `external_id` 없으면 저장값 유지, `regenerate_external_id: true`면 새 UUID) | `AccountView` | 422 `cost_limit`: 실행기가 같은 리전·서비스·필터로 찾은 인벤토리로 추정, 모르는 부분이 있으면 POST처럼 발견. 추정을 올리지도 상한을 내리지도 않는 저장은 받는다. 저장하면 즉시 다시 수집 |
| `DELETE /admin/aws-accounts/{id}` | admin | | 204 | 봉투 삭제, 엔터티·지표는 범용 규칙으로 남음 |
| `GET /admin/aws-accounts/presets` | admin | | `[AwsExtraMetricPreset { key alb·nlb·nat_gateway·ebs·sqs·lambda, name, namespace, resource_dimension, metrics[{ metric, stat, dimensions }] }]`(C-347, 추가 지표 미리 설정) | 고정 6개 |
| `POST /admin/aws-accounts/test`, `POST /admin/aws-accounts/{id}/test` | admin | `TestRequest`(접속·리전·서비스·태그 필터·주기·상한, C-347 `period`·`cwagent_namespace`·`extra_metrics`·`endpoints`, 저장된 계정은 `account_id`로 비밀 키 생략 가능) | `TestResult { ok, aws_account, steps[{ region, item sts·ec2·msk·cwagent·extra_metrics, status, reason, hint, detail, permission, found{ instances, running, clusters, serverless_unsupported, brokers, consumer_lag_pairs, series(cwagent·extra_metrics), without_instance_id(cwagent), found(extra_metrics, 상한 전) } }], inventory, estimate_usd, monthly_cost_limit_usd }` | heavy 레이트 리밋, 동시 2, 클러스터 10개까지, 읽기 호출만 |
| `GET /aws/ec2/instances` | viewer | `account?`(UUIDv4), `region?`, `state?` | `[Ec2InstanceView { entity_id, account_id, region, instance_id, name, state(…·terminated·archived), instance_type, availability_zone, private_dns_name, launch_time, status_checks{ system, instance, ebs }, scheduled_events[{ code, not_before, description }], tags(C-347: 태그 가져오기가 켜지면 가져온 태그 ≤ 50, 끄면 계정이 매핑한 태그만), seen_at, period_seconds(60·300, C-347) }]` 이름순 | ≤ 5,000, 보이는 것만 |
| `GET /aws/ec2/instances/{entityId}` | viewer | 호스트 엔터티 id(부호 없는 10진) | `Ec2InstanceView` | 404(인스턴스 아님·숨김) |
| `GET /aws/resources` | viewer | `aws_account?`(12자리), `region?`, `namespace?`, `q?`(이름·정체성 일부) | `[AwsResourceView { entity_id, name, identity_key, aws_account, region, namespace(수집 엔터티는 null), tags, open_alerts, last_seen }]` 이름순(C-347 `aws_resource` 엔터티: 추가 지표 자원·네임스페이스·계정×리전 수집 엔터티) | ≤ 500, 보이는 것만(연결의 `teams`) |
| `GET /aws/resources/{entityId}` | viewer | `aws_resource` 엔터티 id | `AwsResourceDetailView { resource(AwsResourceView), metrics[{ name, labels, value, ts }](최근 3시간 시리즈별 최신 점, 이름순, ≤ 1,000), alerts[{ event_id, rule_id, rule_name, severity, state, value, since, group }] }` | 404(`aws_resource` 아님·숨김) |
| `GET /aws/msk/clusters/{entityId}` | viewer | 클러스터 엔터티 id | `MskClusterView { entity_id, account_id, region, arn, name, cluster_type, state, kafka_version, broker_instance_type, broker_count, storage_gib, broker_ids[], consumer_groups, flow_watched, seen_at }` | 404(MSK 아님·숨김) |

## 5. WebSocket 프로토콜 (DSN-14-09, F-S03, SEC-44)

### 5.1 연결

- 경로 `wss://<host>/ws`(UI는 페이지 프로토콜을 따르므로 평문 http 설치에서는 `ws://`). 핸드셰이크에서 `argos_at` 쿠키 세션을 검증하고 `Origin`이 서버 공개 URL(`argos.web.public-url`, 12 §10, C-96)의 origin과 일치해야 한다. 실패는 HTTP 401/403으로 핸드셰이크 거부.
- 연결당 구독 ≤ 20, 수신 메시지 ≤ 4KB, 사용자당 연결 ≤ 5. 초과는 `error` 프레임 후 유지 또는 close.
- 세션 폐기(로그아웃·역할 변경·만료) 시 서버가 1초 내 close `4401`(unauthenticated). 역할 강등으로 구독 권한을 잃으면 해당 구독만 `error` + 해지.
- 액세스 토큰 만료 전 UI는 `/auth/refresh`를 호출한다. WS 자체는 재인증하지 않으며, 세션 레코드가 유효한 동안 유지된다.

### 5.2 프레임

클라이언트 → 서버

```json
{"op": "subscribe",   "id": "s1", "topic": "xlog",    "params": {"app": 3, "env": "prod", "kind": "HTTP", "service": [], "instance": []}}
{"op": "subscribe",   "id": "s2", "topic": "counter", "params": {"app": 3}}
{"op": "subscribe",   "id": "s3", "topic": "active",  "params": {"app": 3}}
{"op": "subscribe",   "id": "s4", "topic": "alert",   "params": {"env": "prod"}}
{"op": "subscribe",   "id": "s5", "topic": "overview","params": {"env": "prod"}}
{"op": "subscribe",   "id": "s6", "topic": "admin",   "params": {"change_id": "..."}}
{"op": "subscribe",   "id": "s7", "topic": "pulse",   "params": {"apps": [3, 4]}}
{"op": "subscribe",   "id": "s8", "topic": "xlog",    "params": {"app": 3, "fields": ["sql_time_ms", "cpu_time_ms"]}}
{"op": "unsubscribe", "id": "s1"}
{"op": "ping", "t": 1729645323456}
```

서버 → 클라이언트

```json
{"op": "ack",   "id": "s1", "topic": "xlog", "since": "2026-10-23T01:02:03.456Z"}
{"op": "push",  "id": "s1", "topic": "xlog", "t": "2026-10-23T01:02:03.500Z",
 "data": {"tx_id": ["..."], "ts": [..], "elapsed_ms": [..], "status": [..], "instance_id": [..], "service_id": [..], "kind": [..]},
 "dict": {"service": {"17": "GET /api/orders/{id}"}}, "dropped": 0}
{"op": "push",  "id": "s2", "topic": "counter", "t": "...", "data": {"tps": 412.4, "avg_ms": 83, "p95_ms": 410, "p99_ms": 1200, "error_rate": 0.012, "active": 37, "heap_used": .., "gc_pause_ms": .., "cpu": .., "per_instance": [{"instance_id": 12, "active": 9, "state": "UP"}]}}
{"op": "push",  "id": "s3", "topic": "active",  "t": "...", "data": { "snapshot_at": "...", "per_instance": [..], "items": [..] }}
{"op": "push",  "id": "s4", "topic": "alert",   "t": "...", "data": { "event": { ...4.13 알림 이벤트 스키마(reason, rule {id, name, metric, unit} 포함) } }}
{"op": "push",  "id": "s5", "topic": "overview","t": "...", "data": { "apps": [ { "app_id": 3, "status": "WARN", "tps": .., "p95_ms": .., "error_rate": .., "active": .., "firing": {..} } ] }}
{"op": "push",  "id": "s6", "topic": "admin",   "t": "...", "data": { "change_id": "...", "instance_id": 12, "status": "applied" }}
{"op": "push",  "id": "s7", "topic": "pulse",   "t": "...", "data": { "window_end": "...", "apps": [ { "app_id": 3, "count": 41, "tps": 41, "avg_ms": 83.5, "error_count": 1, "active": 3, "instances": [ { "instance_id": 12, "count": 41, "avg_ms": 83.5, "error_count": 1, "active": 3, "active_elapsed_ms": [2400, 900, 15], "active_truncated": false, "active_at": "...", "state": "UP" } ] } ] }}
{"op": "error", "id": "s9", "code": "forbidden|limit_exceeded|invalid_params|topic_unknown", "message": "..."}
{"op": "pong",  "t": 1729645323456, "server_t": "2026-10-23T01:02:03.700Z"}
{"op": "notice", "code": "backpressure", "topic": "xlog", "dropped": 1250}
{"op": "reauth"}
```

- `counter`의 `heap_used`(인스턴스 평균 힙 사용의 합, 바이트)·`gc_pause_ms`(GC 정지 증가분 합, ms)·`cpu`(인스턴스 평균 `process_cpu_usage_ratio`의 평균)는 마지막으로 닫힌 5초 창(`ts` 기준)의 JVM 값이며 4.4 `series`와 같은 정의다. 창에 실시간으로 도착한 표본이 없으면 null(늦은 행·WAL 복구분은 push하지 않음, D-15). `kind`와 무관하다(C-212 (1)).
- `reauth`는 서버 → 클라이언트 프레임이다. 업그레이드 뒤 세션이 만료·폐기되면 서버가 보내고 close `4401`로 닫는다. 클라이언트가 보낸 `reauth`는 `invalid_params`로 답한다(C-213 (1)(2)).

### 5.3 토픽 규칙

| 토픽 | 주기 | 내용 | 역할 |
|---|---|---|---|
| `xlog` | 100ms 묶음 | 종료 트랜잭션 점(컬럼형, 4.5와 동일 필드). 도착이 `ts + 60s`를 넘는 행은 제외(D-15). `params.fields`(4.5의 6열, ≤ 6, 모르는 이름·7개 이상은 `invalid_params`)를 주면 그 열을 같은 이름의 배열로 더 싣는다(C-331 (2)) | viewer |
| `counter` | 5초 | 앱 카운터(대시보드 타일·시계열 마지막 점·인스턴스별 액티브·상태) | viewer |
| `active` | 5초 | 액티브 스냅샷(4.9와 동일) | viewer |
| `alert` | 즉시 | 알림 상태 전이·전송 결과. 모든 전이에 이력과 같은 `reason`을 싣고, `rule`은 REST와 같은 {id, name, metric, unit}(C-228 (2)·C-230 (5)) | viewer |
| `overview` | 5초 | 추적 앱 전체 행(latest-only, 행 수는 추적 앱 수로 묶임, C-213 (3)) | viewer |
| `pulse` | 1초 | `params.apps`(1~12개)의 1초 창(4.29의 `LivePulse` 1개, 구독의 앱 순서, 푸시 시점에 보이는 앱만). 초 끝 + 1.5초에 닫고 늦은 행은 빠진다. 보이지 않는 앱이 하나라도 있으면 구독 전체 `forbidden`(범위가 제한된 세션에는 모르는 id도 같다, 모든 앱을 보는 세션의 모르는 id는 `invalid_params`), 앱 0개·13개 이상·0 이하는 `invalid_params`(ADR-0011 C-329 (4), SEC-137) | viewer |
| `admin` | 즉시 | 설정 변경 적용 결과, 킬 스위치 결과, 명령 상태 전이(`command_id`) | admin 전용. 운영자는 명령 상태를 `GET /commands/{commandId}`로 폴링한다(C-231 (3)) |

- 백프레셔: 구독자 송신 버퍼가 1MB를 넘으면 가장 오래된 `xlog` 묶음부터 버리고 `notice backpressure`로 드롭 수를 알린다. `counter`·`active`는 최신 1건만 유지. `pulse`는 매초 창이 따로 의미가 있어 latest-only가 아니다: 구독당 대기 30개를 넘으면 그 구독의 가장 오래된 창을 버리고, 1MB를 넘으면 `xlog` 다음으로 오래된 `pulse`부터 버린다(빠진 초는 `GET /live/pulse`로 보충).
- 서버 측 시간 `t`는 묶음 생성 시각. 클라이언트는 `ping/pong`으로 왕복 지연을 측정해 "N초 전 기준" 표시에 쓴다.
- 재접속: 클라이언트는 지수 백오프(1s→30s)로 재접속하고, 마지막 수신 `t`부터 현재까지를 REST(`/xlog`, `/dashboard`)로 보충한다(2.0 공통 규칙). 서버는 재전송하지 않는다.
- 하트비트: 클라이언트 `ping` 30초, 서버는 60초 무응답 시 close `4408`.
- close 코드: `4401` 세션 폐기(업그레이드 뒤 세션이 만료·폐기되면 서버 → 클라이언트 `{"op": "reauth"}` 프레임 뒤 close), `4408` 타임아웃, `4413` 수신 메시지 4KB 초과, `4429` 연결 수 초과, `1003` 바이너리 메시지, `1011` 송신 실패, `1012` 서버 재시작. 핸드셰이크 실패는 WS close 코드가 아니라 HTTP 401(세션 없음·위조)·403(교차 Origin)이다(C-213 (1)).

## 6. 딥링크 URL 상태 ↔ API 매핑 (DSN-14-17, F-U14, SEC-64)

전역 쿼리 키(모든 라우트 공통)

| 키 | 값 | API 파라미터 | 비고 |
|---|---|---|---|
| `app` | app_id | `app` / `{appId}` | |
| `env` | string | `env` | 전체 현황·알림 |
| `from`, `to` | ISO-8601 UTC 또는 상대(`now-1h`) | `from`, `to` | 상대값은 UI가 절대값으로 변환. 알림 딥링크는 절대값 |
| `live` | `1` | - | 실시간 모드. 알림 딥링크에는 없음 |
| `kind` | `HTTP\|BATCH\|MESSAGE\|ALL` | `kind` | 기본 HTTP. URL에는 대문자로 쓰고 읽을 때는 대소문자를 무시한다(C-166) |
| `f.<field>` | 값 또는 `!값`(제외) | 각 엔드포인트 필터 | 예: `f.service=17`, `f.status=!200`, `f.user=abc`. 자유 텍스트 필터 1KB. 같은 필드의 값 여러 개는 그중 하나. `!`·`\`로 시작하는 값은 앞에 `\`를 붙인다 |
| `f.<field>.<op>` | 값(`op`는 `gt`·`gte`·`lt`·`lte`·`contains`) | 각 엔드포인트 필터 | 열 범위·텍스트 필터(C-189 (1)). 서버가 만드는 딥링크(WO-25)도 쓸 수 있다. 같음·제외는 항상 `f.<field>`(`값`·`!값`) |
| `sel` | `ms:<min>-<max>,ts:<from>-<to>` | XLog 요약·검색 | 드래그 선택 |
| `tab` | 문자열 | - | 상세 화면 탭 |
| `baseline` | `1d\|7d` | `baseline` | |
| `kiosk` | `1` | - | 상황판 모드 |

라우트별 매핑(구현 정본 `ui/src/routes/screens.ts`·`routeTree.tsx`, 키는 `ui/src/state/urlState.ts` 라우트 스키마. 15 §3.1과 같다)

| 라우트 | 추가 키 | 호출 API |
|---|---|---|
| `/overview` | `group` | `GET /overview`, WS `overview`·`alert` |
| `/apps/:appId/dashboard` | `baseline`(`none`·`1d`·`7d`), `tileRef`(`prev`·`7d`), `f.instance` | `GET /dashboard`, `/instances/compare`, WS `counter` |
| `/apps/:appId/xlog` | `sel`, `color`, `y`(`lin`·`log`), `f.*` | `GET /xlog`, `POST /xlog/summary`, `POST /transactions/search`, WS `xlog` |
| `/apps/:appId/transactions/:txId`(정본). `/tx/:txId`는 딥링크 별칭으로, 앱을 조회해 앱 범위 경로로 바꾼다(C-166) | `ts`, `tab`, `compare=<txId>`, `back`(목록 복귀 경로, C-206 (1)) | `GET /transactions/{txId}`, `/baseline` |
| `/traces/:traceId` | `ts`, `window` | `GET /traces/{traceId}` |
| `/apps/:appId/active` | `f.instance`, `f.state` | `GET /active`, WS `active` |
| `/apps/:appId/stats/services[/:serviceId]` | 목록 `sort`, `limit`, `split=1`(버전별), 상세 `tab`(`sql`·`external`·`errors`) | `GET /services/stats`, `/services/{id}` |
| `/apps/:appId/stats/sql[/:sqlId]`, `/stats/external[/:hostId]`, `/stats/errors[/:groupId]` | 목록 `sort`, `limit`, 에러 목록 `new=1` | 4.8 |
| `/apps/:appId/instances[/:instanceId]` | 상세 `tab`(`metrics`·`env`·`commands`·`dumps`), `cmd`(명령 id), `q`(덤프 검색), `baseline=1` | `GET /apps/{appId}/instances`, `/instances/{id}`, `/metrics`, `/commands` |
| `/apps/:appId/map`, `/map` | 공통 키만(깊이 1·2, 선택, 확대는 화면 상태, 옮긴 노드 위치는 뷰어 `localStorage` `argos.ui.mapPositions`) | `GET /apps/{appId}/map`, `GET /map?env=` |
| `/dashboards`, `/dashboards/:dashboardId` | 공통 키만(`time`·`live`·`kind`). 변수(앱·환경·인스턴스)는 화면 상태(편집 중 저장하면 정의의 기본값), 편집 모드는 URL에 남지 않음 | `GET /dashboards`, `/dashboards/{id}`(4.18), 위젯마다 4.4·4.5·4.8·4.9·4.10·`/overview/alerts` |
| `/alerts` | `state`, `severity`, `failedOnly`, `app`, `rule`, `tab`(`history`·`stats`), `days`(`7`·`30`) | `GET /alerts/events`, `/overview/alerts`, `/alerts/stats`, WS `alert` |
| `/alerts/rules`, `/alerts/rules/new`, `/alerts/rules/:ruleId`, `/alerts/channels` | 규칙 목록 `app`, `enabled`, 편집기 `app`, `template` | 4.13 |
| `/admin/apps`·`pending`·`instances`·`tokens`·`config`·`users`·`audit`·`privacy` | 리소스별(`app`, `q`, `tab`, `archived`, `change`, `job`, 감사 필터) | 4.14 |
| `/admin/licenses`, `/admin/about` | - | `GET /about/licenses`, `/about` |
| `/search` | `q`, `type` | `GET /search` |
| `/account` | - | `GET /auth/me`, `/auth/sessions` |

- URL 길이 상한 2KB, 개별 필터 값 1KB. UI는 복원 시 스키마 검증(15 문서, zod) 후 실패한 키만 기본값으로 바꾸고 안내한다.
- 알림 딥링크 생성 규약(서버가 메시지에 넣는 URL): `<public-url>/apps/{appId}/dashboard?env=&from=<발화-15m>&to=<발화+15m>&f.<target>=…&alert=<eventId>`. `alert` 키가 있으면 UI는 그 이벤트 마커를 강조하고 실시간을 끈다(05 문서 2.0 딥링크 기준 2~4).

## 7. 보안 처리

### 7.1 역할 매트릭스 (DSN-14-11, SEC-49)

| 엔드포인트 그룹 | viewer | operator | admin |
|---|---|---|---|
| 조회(전체 현황·대시보드·XLog·검색·상세·트레이스·통계·액티브·메트릭·이벤트 조회·알림 조회·수집 상태·about·licenses) | ○ | ○ | ○ |
| 바인드 파라미터 `full` 열람 | - | - | ○ + `pii.view`(관리자별 부여, `user_permissions`, 기본 미부여, C-106 (6)) |
| CSV 내보내기 | ○(감사) | ○(감사) | ○(감사) |
| 명령: 스레드 덤프·단일 스레드 스택·자가 진단 | - | ○ | ○ |
| 명령: 로드된 클래스(C-279 (5)) | - | ○ | ○ |
| 명령: 실행 중 트랜잭션 부분 프로파일(`active_profile`, C-319) | - | ○ | ○ |
| 액티브 단건의 `full` 바인드 열람(C-319) | - | - | ○ + `pii.view` |
| 자기 알림 소리·데스크톱 통지 설정(`/auth/me/preferences`, C-313) | ○ | ○ | ○ |
| 명령: 환경 덤프·설정 리로드·힙 히스토그램·GC 실행 | - | - | ○ |
| 프로파일링 세션 조회·요약(C-279 (6)) | - | ○ | ○ |
| 프로파일링 세션 시작·중지(바이트코드 변경) | - | - | ○ |
| 명령 결과 조회 | 요청자 | 요청자 | ○ |
| 이벤트 생성(배포 마커) | - | ○ (또는 앱 토큰) | ○ |
| 알림 규칙 CRUD·미리보기·템플릿 적용·ACK·음소거 | - | ○ | ○ |
| 에러 이슈 상태 변경(열림·해결·무시, `PUT /apps/{appId}/errors/groups/{groupId}/status`, C-266) | - | ○ | ○ |
| 알림 채널 생성·URL 변경·테스트 전송 | - | - | ○ |
| 인스턴스 보관 | - | ○ | ○ |
| 유효 설정 조회 | - | ○ | ○ |
| 저장소 상태 | - | ○ | ○ |
| 앱 생성·수정·삭제, 승인 대기, 토큰, 설정 변경·되돌리기, 킬 스위치 | - | - | ○ |
| 사용자·역할·세션·감사 로그·개인정보 삭제·보존·개인정보 설정 | - | - | ○ |
| 사용자 정의 대시보드 목록·조회·생성·복제(4.18) | ○ | ○ | ○ |
| 사용자 정의 대시보드 수정·삭제(4.18) | 소유자 | 소유자 | ○(읽을 수 있는 것: 자기 것·공유된 것) |
| 리포트 목록·조회·즉시 생성(분당 10건)·예약과 발송 기록 조회(4.19, C-275) | ○ | ○ | ○ |
| 리포트 예약 생성·수정·삭제(4.19) | - | ○ | ○ |
| 로그 검색·막대·로거·트레이스 로그(4.20, C-280) | ○ | ○ | ○ |
| 로그 CSV 내보내기(4.20) | ○(감사) | ○(감사) | ○(감사) |
| SLO 목록·조회·차트(4.21, C-285 (9)) | ○ | ○ | ○ |
| SLO 생성·수정·삭제·소진 속도 알림 만들기(4.21, 그 앱을 볼 수 있어야 함) | - | ○ | ○ |
| 설정 토큰 부트스트랩 | public(토큰) | | |

- 권한 매트릭스 테스트는 OpenAPI `x-argos-role`에서 생성한다(3역할 × 전 operation, 허용은 2xx/4xx 비403, 거부는 403). 원천은 springdoc 런타임 스펙과 커밋된 `docs/api/openapi.yaml` 둘 다다(C-110). 역할 표기 없는 operation은 린트 실패(SEC-49).
- 객체 수준: 명령·명령 결과는 `requested_by == me OR admin`. 알림 ACK는 operator 이상 누구나. 세션 리소스는 본인 또는 admin. 사용자 정의 대시보드는 비공개면 소유자만 읽고(그 밖은 관리자도 404), 공유면 모두 읽으며, 수정·삭제는 소유자 또는 admin(그 밖은 403 `not_owner`, 4.18).

### 7.2 입력 상한

| 입력 | 상한 |
|---|---|
| URL 길이 | 8KB(서버), 딥링크 2KB(UI) |
| JSON 본문 | 256KB(검색 필터·규칙), 1MB(없음 — 업로드 API 없음) |
| 문자열 필터 | 1KB |
| 배열 파라미터 | 100개(`instance[]`, `service[]`), 50개(`names[]`) |
| `limit` | 엔드포인트별(4장) |
| 시간 범위 | 원본 조회 24h, 시계열 1년, 삭제 API 30일 |
| 규칙 이름·채널 이름 | 128자, 메시지 템플릿 2KB, 사유 1KB |
| 사용자 정의 대시보드 | 제목 120자, 설명 500자, 정의 256 KiB(압축 JSON)·위젯 50개, 사용자당 100개(4.18) |
| 리포트 | 스냅숏 512 KiB, 즉시 생성 분당 10건(무거운 버킷)·기간 시작 62일 이내, 목록 페이지 200행, 예약 50개·채널 10개·이름 120자, 발송 기록 100행(4.19) |
| 에러 이슈 상태 | 메모 500자, 해결 버전 128자, 그룹당 이력 100개(4.8) |

초과는 400 `payload_too_large` 또는 `limit_exceeded`. 서버는 `maxHttpRequestHeaderSize` 16KB, 본문 1MB로 Tomcat 커넥터를 제한한다.

### 7.3 민감 필드 노출

| 필드 | 노출 규칙 |
|---|---|
| 바인드 파라미터 | 저장 모드(`masked`/`partial`/`full`) 그대로 반환하되 `full`은 `pii.view`가 없으면 `masked`로 강등. `full` 반환 시 감사 `SENSITIVE_VIEW`(tx_id, 사용자, C-106 (7)) |
| 환경 덤프 결과 | 에이전트 측 마스킹된 내용만 존재. admin만. 열람 감사 |
| 스레드 덤프 결과 | operator 이상, 요청자·admin. 열람 감사 |
| 토큰 | 생성·회전 응답에만 1회 |
| 채널 URL·비밀값 | 항상 마스킹(`https://hooks.slack.com/****`) |
| 유효 설정의 토큰·비밀값 | `****` |
| user_id·remote_ip | 저장 모드 그대로. 응답에 `user_id_mode`·`ip_mode` 동봉 |
| 감사 로그 `before/after` | 비밀값 마스킹된 상태로 저장되어 그대로 반환 |

### 7.4 보안 헤더

모든 API 응답: `Cache-Control: no-store`(예외 없음, 3장, C-106 (9)), `X-Content-Type-Options: nosniff`, `Content-Type: application/json; charset=utf-8`. 정적 UI 응답은 SEC-45·46의 헤더·CSP(16 문서).

## 8. OpenAPI 산출 규약

| 항목 | 규칙 |
|---|---|
| 생성 | springdoc-openapi로 컨트롤러 애너테이션에서 생성. 확장 필드는 역할 `@RequiresRole`(실행 시 권한 검사와 같은 답)과 커스텀 애너테이션(`@ArgosAudit`, `@ArgosPii`, `@ArgosCsv`, `@ArgosLimits`, `@ArgosSource`)을 `OperationCustomizer`가 주입 |
| 커밋 | `./gradlew :server:generateOpenApi` → `docs/api/openapi.yaml`(생성본, 손 편집 금지, C-28). `:server:contractTest`가 생성본과 커밋본 diff가 0인지 확인 |
| 클라이언트 | `pnpm -C ui gen:api` → `openapi-typescript`로 타입만 `ui/src/api/generated/schema.ts`에 생성(수정 금지, `check:api`가 재생성 diff 0 검사). fetch 래퍼(`openapi-fetch` 위에 `credentials: include`, `X-Argos-CSRF` 자동 주입, 401 시 refresh 1회 재시도, 봉투 언래핑)는 `ui/src/api`의 손코드(C-193 (1)) |
| 린트 | JUnit 계약 테스트(`:server:contractTest`, `check` 포함, 2.9, Spectral 없음, C-151) + `oasdiff breaking` |
| 문서 | 문서 사이트에 Redoc 렌더(1.0). `/api/v1/openapi.yaml`은 viewer 세션으로 제공 |
| 예시 | 각 operation에 `examples` 1개 이상(아래 샘플이 원본). 슬라이스 수락 기준이 아니라 권고이며, examples와 그 린트 규칙은 WO-61(API 레퍼런스)이 Gate 1.5 전에 넣는다(C-176 (3)) |

예시 1: 로그인

```http
POST /api/v1/auth/login
X-Argos-CSRF: 7f3c...
{"username": "ops", "password": "••••••••••••"}

200 OK
Set-Cookie: argos_at=...; HttpOnly; Secure; SameSite=Strict; Path=/; Max-Age=900
Set-Cookie: argos_rt=...; HttpOnly; Secure; SameSite=Strict; Path=/api/v1/auth/refresh; Max-Age=86400
{"data": {"user": {"id": "u1", "username": "ops", "roles": ["operator"], "permissions": []}, "must_change_password": false, "session_expires_at": "2026-10-23T09:02:03Z"}, "meta": {"request_id": "01J..."}}
```

예시 2: 대시보드(롤업 + 마지막 2분 원본)

```http
GET /api/v1/apps/3/dashboard?from=2026-10-22T00:00:00Z&to=2026-10-23T00:00:00Z&kind=HTTP&baseline=7d

200 OK
{"data": {"tiles": {"tps": 412.4, "avg_ms": 83, "p95_ms": 410, "p99_ms": 1210, "error_rate": 0.012, "active": 37,
          "delta": {"basis": "7d", "tps": 0.04, "p95_ms": -0.11, "error_rate": 0.002}},
         "series": {"ts": ["2026-10-22T00:00:00Z", "..."], "tps": [..], "p95_ms": [..], "p99_ms": [..], "error_rate": [..], "active": [..],
                    "heap_used": [..], "gc_pause_ms": [..], "cpu": [..], "tomcat_busy_ratio": [..], "pool_usage_ratio": {"HikariPool-1": [..]}},
         "baseline": {"ts": [..], "p95_ms": [..]}, "instances": [..], "firing": [..],
         "collection": {"agent_drops": 0, "server_drops": 0, "server_drops_quota": 0, "ingest_lag_s": 1.2, "clock_skew_instances": 0, "excluded": 86400, "late": 3, "batch_running": 1},
         "events": [{"event_id": "e1", "ts": "2026-10-22T14:00:00Z", "type": "deploy", "title": "v1.4.2", "version": "1.4.2"}],
         "outages": []},
 "meta": {"request_id": "01J...", "from": "...", "to": "...", "source": "mixed", "truncated": false, "retention_exceeded": false}}
```

예시 3: XLog 컬럼형

```http
GET /api/v1/apps/3/xlog?from=2026-10-23T00:50:00Z&to=2026-10-23T01:00:00Z&kind=HTTP&limit=100000
Accept-Encoding: gzip

200 OK
{"data": {"tx_id": ["7312000000000001", "..."], "ts": [1761180600123, ...], "elapsed_ms": [83, ...], "status": [0, 1, 2, ...], "instance_id": [12, ...], "service_id": ["17", ...], "kind": [1, ...],
          "dictionary": {"service": {"17": "GET /api/orders/{id}"}, "instance": {"12": "web-01:8080"}}},
 "meta": {"shown": 100000, "total": 143210, "sampling": {"applied": true, "rule": "error OR slow OR cityHash64(tx_id) % 2 = 0"}, "slow_threshold_ms": 1000, "outages": [], "source": "raw"}}
```

예시 4: 에러

```http
POST /api/v1/alerts/channels
{"type": "webhook", "name": "ops", "target": "http://169.254.169.254/latest/meta-data"}

422 Unprocessable Entity
{"error": {"code": "webhook_destination_blocked", "message": "Destination resolves to a blocked address range", "details": [{"field": "target", "reason": "link_local"}], "request_id": "01J..."}}
```

예시 5: 명령 요청·결과

```http
POST /api/v1/instances/12/commands
{"type": "thread_dump"}
202 Accepted
{"data": {"command_id": "a3f1...-uuid", "status": "queued", "ttl_s": 60}}

GET /api/v1/commands/a3f1...-uuid
200 OK
{"data": {"command_id": "a3f1...", "type": "thread_dump", "instance_id": 12, "requested_by": "u1", "requested_at": "...", "status": "done", "duration_ms": 420, "result_size": 184320}}
```

## 9. 테스트 포인트 (03 문서 3.2·3.5 대응)

| 테스트 | 내용 | 03 항목 |
|---|---|---|
| 계약 테스트 | 모든 operation의 응답이 스펙 스키마와 일치(생성본 기준). 봉투 필수 필드(`source`·`truncated`) | 3.2 OpenAPI |
| 권한 매트릭스 | `x-argos-role`에서 생성한 3역할 × 전 operation 테스트, 역할 표기 누락 린트 | 3.5 SEC-49 |
| 객체 수준 권한 | 타인 명령 결과 403, UUID 형식 | 3.5 |
| 소스 선택 | 범위 길이별 `source` 값, 마지막 2분 병합, 분 경계 미정렬 시 대시보드 적분 = XLog 점 수(D-03) | 3.2 |
| 상한 | `limit`·범위·문자열·배열 초과 400, `truncated` 표기, CSV 10,000행 | 3.5 입력 상한 |
| 에러 본문 | 스택·경로·SQL 미노출 스냅샷, `request_id` 존재 | 3.2 |
| 세션 | 쿠키 플래그, 리프레시 회전·재사용 감지, 로그아웃·역할 변경 후 401/403, CSRF 누락 403, Origin 불일치 403 | 3.5 SEC-40~43 |
| WebSocket | 무인증 핸드셰이크 거부, Origin 불일치, 로그아웃 후 1초 내 close 4401, 구독 20 초과 `error`, 백프레셔 `notice`, 재접속 보충 | 3.5 SEC-44, 3.3 실시간 |
| 설정 토큰 | 토큰 없이 403, 재사용 403, 관리자 존재 시 404 | 3.5 SEC-47 |
| 레이트 리밋 | 각 버킷 초과 429 + `Retry-After` | 3.5 SEC-56 |
| 민감 필드 | `pii.view` 없는 `full` 요청이 `masked_by_role`로 강등, 열람 감사 기록 | 3.5 |
| 템플릿 변수 | 금지 변수 422 | 3.5 SEC-39 |
| 웹훅 목적지 | 금지 대역 422, 테스트 전송 동일 | 3.5 SEC-51 |
| CSV | 수식 주입 접두, BOM, 감사 이벤트 | 3.5 SEC-63 |
| 감사 | 상태 변경 operation마다 `x-argos-audit` 이벤트 기록(카탈로그 스냅샷), `/admin/audit` 쓰기 operation 부재 린트 | 3.5 SEC-80·82 |
| 호환성 | `oasdiff breaking` CI, 설정 키 스냅샷 | 2 공통 DoD |
| 성능 | N-07(대시보드 1초·XLog 2초·상세 0.5초·Top N 1초), N-24(ID 검색), 30일 적재 상태 | 3.2 부하 |
| 딥링크 | 변조 URL 복원, 길이 상한, 알림 딥링크 5항 | 3.3 |

## 10. 요구 ID 대응표

| 요구 | 이 문서의 대응 |
|---|---|
| F-S04 | 4장 전체, 3장 소스 선택, 2.8 `x-argos-role` |
| F-S05 | 4.1 인증, 2.2 |
| F-S07 | 4.10 명령, 4.14 토큰·설정 변경 |
| F-S08 | 2.8 `x-argos-audit`, 4.14 `/admin/audit`(읽기 전용) |
| F-S10 | 4.15 수집 상태, 4.4 `collection` |
| F-S12 | 4.19 리포트(C-275) |
| F-S18 | 4.12 이벤트, 토큰 Bearer 예외 |
| F-S20 | 4.16 Actuator |
| F-S22·S23 | 4.14 `/admin/storage/health` |
| F-S26 | 4.13 ACK |
| F-S29 | 4.14 설정 변경 4단계(요청·미리보기·적용·되돌리기), WS `admin` |
| F-S30 | 4.14 승인 대기 |
| F-S32 | 4.14 삭제 API 비동기 job |
| F-U01~U21 | 4.2~4.15의 각 응답 스키마가 05 문서 2장 필수 요소를 공급 |
| D-03 | 3장 분 경계·마지막 2분·`retention_exceeded` |
| D-06·D-07·D-18 | 봉투 `sampling`·`truncated`, 상세 `profile.state`, `outages[]` |
| D-20 | `kind` 기본 HTTP |
| N-07·N-24 | 4장 제한 열, 9장 성능 테스트 |
| N-25 | 4.14 설정 변경 결과, WS `admin` |
| O-R03 | 2.1 버전 정책, 2.9 diff 린트 |
| SEC-21·50 | 4.10 명령 권한·객체 수준 |
| SEC-33 | 4.14 삭제 API |
| SEC-39 | 4.13 템플릿 변수 |
| SEC-40~48 | 2.2, 4.1 |
| SEC-49 | 7.1, 2.8 |
| SEC-55·56 | 4.16, 2.7 |
| SEC-60 | 2.10 |
| SEC-63·64 | 4.17, 6장 |

## 11. 설계 결정

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-14-01 | `/api/v1` 추가만 허용, breaking은 `/api/v2` 병행 + `Deprecation`/`Sunset` 헤더 | 버전 헤더 협상 | 공개 계약을 URL로 명확히(O-R03) | O-R03 |
| DSN-14-02 | 쿠키 세션 + 더블 서브밋 CSRF + Origin 검사. 배포 마커만 앱 토큰 Bearer 예외 | Authorization 헤더 전면 | XSS 내성(SEC-40), 배포 파이프라인 자동화 요구 | SEC-40~43, F-S18 |
| DSN-14-03 | 공통 파라미터 집합과 키셋 커서 페이지네이션 | 오프셋 | ClickHouse 대량 정렬 비용, 일관된 UI | F-U16 |
| DSN-14-04 | 봉투에 `source`·`truncated`·`shown/total`·`sampling`·`retention_exceeded` 필수 | 헤더 | UI가 숨기지 않고 표시(D-06·D-07) | D-03·06·07 |
| DSN-14-05 | 에러 `{code, message, details[], request_id}`, 코드 열거형 고정 | RFC 9457 | 단순성, 클라이언트 분기 용이 | 02 §7 |
| DSN-14-06 | 소스 자동 선택(≤6h raw / ≤7d 1m / >7d 1h), 마지막 2분 원본 병합, 분 경계 부분 분 원본 계산, `source` 강제 불가 | 클라이언트 선택 | D-03 일관성, 쿼리 비용 통제 | D-03, N-07 |
| DSN-14-07 | ID 단건(`tx_id`·`trace_id`)·전체 현황·전 앱 알림은 `app` 불필요. `tx_id`는 시각 복원, `trace_id`는 시간 힌트 기본 24h | 모두 `app` 필수 | DSN-02-09, 운영자 리뷰 OP-40 | F-U14, N-24 |
| DSN-14-08 | XLog는 컬럼형 JSON + gzip, 사전 동봉. 바이너리는 1.x 예약 | 행 배열 JSON, protobuf | 10만 점 전송·파싱 비용 최소, 추가 의존성 없음 | N-07, N-14 |
| DSN-14-09 | WebSocket 자체 JSON 프레임(STOMP 미사용), 토픽 6종, 100ms 묶음, 백프레셔 드롭 + `notice`, 세션 폐기 시 close 4401, 재접속은 REST 보충 | STOMP, SSE | 의존성 최소, 멀티플렉스·백프레셔 제어 | F-S03, SEC-44 |
| DSN-14-10 | OpenAPI 확장 `x-argos-role`·`x-argos-audit`·`x-argos-pii`·`x-argos-untrusted`·`x-argos-csv`·`x-argos-limits`, 린트로 강제 | 문서화만 | 권한 매트릭스·감사 테스트를 스펙에서 생성 | SEC-49, SEC-80 |
| DSN-14-11 | 3역할 매트릭스. 민감 작업(채널 URL·환경 덤프·토큰·설정 변경·킬 스위치·개인정보)은 admin, `pii.view`는 admin 중 부여 | 운영자 확대 | 06 문서 SEC-49, 미결 19 | SEC-49 |
| DSN-14-12 | CSV: 전 셀 따옴표, 위험 접두 `'`, BOM, 10,000행, 감사 | 그대로 출력 | SEC-63 | SEC-63 |
| DSN-14-13 | 수집 유래 문자열은 이스케이프 없이 반환 + `x-argos-untrusted` + 길이 상한 + 제어 문자 치환 | 서버 측 HTML 이스케이프 | 이중 이스케이프 방지, 렌더 책임 명확 | SEC-60 |
| DSN-14-14 | 레이트 리밋 버킷 5종(로그인 IP·일반 사용자·무거운 조회·명령·WS) | 단일 한도 | SEC-56·SEC-24 | SEC-56 |
| DSN-14-15 | 시간 범위 상한: 원본 조회 24h, 시계열 1년(버킷 ≤ 720), 트레이스 30일은 무거운 버킷, 삭제 30일 | 무제한 | 쿼리 비용·메모리 상한(N-18) | N-07, N-18 |
| DSN-14-16 | 바인드 파라미터 `full`은 `pii.view` 없으면 `masked_by_role` 강등(403 아님), 열람 감사 | 403 | 화면 깨짐 없이 안전 기본값 | SEC-3A |
| DSN-14-17 | 딥링크 쿼리 키 규약(`app`·`env`·`from`·`to`·`live`·`kind`·`f.<field>`·`sel`·`tab`·`alert`), 2KB 상한, 알림 딥링크는 절대 시각·실시간 off | 해시 라우트 상태 | 공유·브라우저 이력·알림 품질(05 문서 2.0) | F-U14, SEC-64 |
| DSN-14-18 | 명령은 비동기(202 + UUID), 결과는 폴링 또는 WS `admin`, TTL 60초, 결과 조회는 요청자·admin | 동기 대기 | 에이전트 응답 지연·세션 끊김 대응, SEC-21·24·50 | F-A12, SEC-21 |
| DSN-14-19 | 설정 변경은 요청(미리보기 diff·거부 키) → 적용 → 인스턴스별 결과 → 되돌리기(새 변경)의 4단계 리소스 | 즉시 PUT | 변경 통제(F-S29), 하드 캡 거부 가시화 | F-S29, SEC-23, N-25 |
| DSN-14-20 | 개인정보 삭제는 비동기 job, 기간 ≤ 30일 필수, 롤업 제외 명시 | 동기 삭제 | ClickHouse 뮤테이션 비용 | SEC-33 |
| DSN-14-21 | (JENNIFER P0, 2026-12-08) 가산만: 인스턴스 상태 값 `BUSY`·`state_cause`·`liveness`·`pauses[]`(C-320, 사용자 승인), `GET /apps/{appId}/jdbc-issues`·필터 `jdbc_issue`(C-310), 채널 종류 4개(C-315~C-318), `GET·PUT /auth/me/preferences`(C-313), 액티브 가산 필드·단건 `GET /apps/{appId}/active/{txId}`·명령 `active_profile`(C-319). `STALE` 값 이름은 그대로 두고 화면 이름만 '다운 의심' | `STALE`→`SUSPECT` 개명 | v1 계약 유지(DSN-14-01). 상태 enum 값 추가는 클라이언트가 모르는 값을 '알 수 없음'으로 보이는 규칙(15)으로 흡수 | F-S28, F-U04, F-S06 |

## 12. 미결·가정

| # | 항목 | 가정·처리 |
|---|---|---|
| 1 | 인스턴스 비교 표(4.4)의 인스턴스 축 통계 | 13 문서에 `instance_stat_1m`(또는 `service_stat_1m`에 `instance_id` 차원) 요청. 없으면 원본 `xlog` 집계로 6시간 이하만 지원 |
| 2 | 서비스 상세의 "그 서비스의 SQL Top N" | `sql_stat_raw`에 `service_id` 차원이 없으면 `xlog.sql_ids`(A-10) 또는 프로파일 기반(표본 표시)으로 대체. 13 문서에 `service_id` 차원 추가 비용 검토 요청 |
| 3 | XLog 바이너리 포맷 | 1.x 예약. PoC P-5에서 컬럼형 JSON+gzip의 10만 점 전송·파싱 시간이 N-07을 만족하는지 측정 |
| 4 | `GET /traces/{traceId}` 30일 조회 비용 | bloom 파라미터는 WO-03 Q6 결과에 따른다. 기본 24h 유지 |
| 5 | 상대 시간(`now-1h`) 파싱 | UI에서만 처리. 서버는 절대 시각만 받는다 |
| 6 | WebSocket 프록시 환경 | `Origin` 비교 대상 `argos.web.public-url`(C-96) 설정 필수. 설치 가이드에 리버스 프록시 WS 업그레이드 설정 포함(17 문서) |
| 7 | 배포 마커 API의 앱 토큰 인증 | 에이전트 토큰 재사용은 범위 최소화를 위해 `POST /events`로 한정. 16 문서가 별도 "이벤트 전용 토큰"이 낫다고 판단하면 변경 |
| 8 | 상황판(kiosk) 긴 세션 | `/auth/me`의 `kiosk_allowed`로 UI가 자동 갱신 모드 허용 여부를 안다. 세션 수명 연장 메커니즘은 16 문서 |
| 9 | OpenAPI 생성 도구 | springdoc-openapi 가정. Spring Boot 버전 확정 후 호환 버전 확인(착수 시 확인) |
| 10 | `oasdiff`·Spectral 버전 | 닫힘(ADR-0010 C-151): Spectral은 쓰지 않고 2.9 린트는 JUnit 계약 테스트 `:server:contractTest`(`check` 포함)로 구현했다. `oasdiff`는 유지: `tufin/oasdiff:v1.33.0`(다이제스트 고정, `.github/scripts/check-openapi-diff.sh`, `oasdiff breaking --fail-on ERR`) |

## 13. 다른 설계 문서에 요구하는 것

| 대상 문서 | 요구 | 이유 |
|---|---|---|
| 12 서버 | 4장 전 엔드포인트 구현, 3장 소스 선택기(`SourceSelector`)와 분 경계 병합기, 봉투 직렬화기, 에러 핸들러(`request_id`), 레이트 리밋 필터(5버킷), WS 허브(토픽 6종·백프레셔·close 코드), 명령 비동기 상태 머신, 설정 변경 4단계 상태 머신, 삭제 job 러너, 감사 인터셉터(`x-argos-audit`) | 이 문서는 계약만 정한다 |
| 13 저장소 | `instance_stat_1m`(또는 인스턴스 차원), 서비스 축 SQL 통계 가능 여부, `xlog` bloom(`tx_id`·`trace_id`·`sql_ids`·`user_id`·`request_id`) 파라미터, `metric` 이름·라벨·종류 레지스트리 테이블, 자기 메트릭(`argos_*`)의 저장 위치, 수집 중단 구간 산출용 세션 이벤트 저장, `ext_stat_raw`에 `path_pattern` 포함 여부 | 4.4·4.8·4.15 응답 |
| 15 UI | 6장 쿼리 키 규약과 zod 스키마, 생성 클라이언트(`ui/src/api/generated`) 사용 강제, 연속 반복 step 접기, `measured=false`·`profile.state`·`sampling`·`truncated`·`retention_exceeded`·`outages` 표시, WS 재접속 보충 절차, `masked_by_role` 표시 | 봉투 의미를 화면에 그대로 |
| 16 보안 | 쿠키 속성·세션 레코드·리프레시 회전 구현, CSRF 필터, Origin 검사, 설정 토큰 생성·만료, `pii.view` 권한 모델, 배포 마커 토큰 인증 범위 검토, Actuator 인증 설정, 레이트 리밋 저장소(인메모리 vs PG), kiosk 세션 정책 | 2.2·7장의 구현 |
| 18 테스트 | 9장 테스트 포인트 전부. 특히 스펙 생성 기반 권한 매트릭스 테스트 생성기, 계약 테스트 하네스, WS 테스트 클라이언트, N-07·N-24 측정 스크립트 | 03 문서 3.2·3.5 |
| 11 프로토콜 | 명령 타입 열거(`thread_dump`·`thread_stack`·`self_diagnosis`·`reload_config`·`env_dump`)와 결과 포맷(스레드 덤프 JSON 구조)이 4.10 응답과 일치, `ConfigApplyResult.rejected_keys`, `InstanceUpdate` 필드가 4.3 인스턴스 메타와 일치 | 서버가 변환 없이 전달 |
| 17 배포·운영 | `argos.web.public-url`, Actuator 인증·IP 허용 목록, 리버스 프록시(443·WS 업그레이드) 가이드, CSV `tz` 기본값 설정 | 운영 설정 |
| 02 아키텍처(PM) | 변경 요청 없음. 단, 02 §4.3 PostgreSQL 목록에 `pending_registrations`, `privacy_jobs`, `mutes`, `user_permissions` 추가를 13 문서가 반영하도록 PM이 조정 | 4.14 리소스 |
