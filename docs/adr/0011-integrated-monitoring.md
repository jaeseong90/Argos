# ADR-0011: APM에서 통합 모니터링으로

- 상태: 제안(PM, 2026-12-07).
- 설계: `docs/20-integrated-monitoring-architecture.md`, DBM은 `docs/21-database-monitoring.md`.
- 결정 번호는 ADR-0010의 C-285 다음부터 잇는다.

## 맥락

Argos는 Java APM으로 설계됐다(01 비범위: 인프라 전면·ELK·PromQL). Datadog 수준의 모니터링을 Argos로 대신하려면 앱 밖(DB 서버·호스트·URL)을 보고, 그것들을 앱과 한 화면·한 알림 엔진으로 엮어야 한다. 주 대상은 Java 서비스와 그 DB(MySQL·PostgreSQL·SQL Server·Oracle)이고, DB는 자체 운영과 클라우드 관리형(AWS Aurora·RDS), 구버전과 신버전이 섞인 환경을 전제한다. 지금 구조는 모든 데이터가 `app_id` 키에 묶여 있어 그대로는 넓힐 수 없다(20 문서 0장).

## 결정

| ID | 결정 | 대안 | 이유 |
|---|---|---|---|
| C-286 | 제품 목표를 "Java APM"에서 "**Java 서비스 중심 통합 모니터링**"으로 바꾼다. 1차 범위는 APM + DB 4종 모니터링 + 호스트 + 외형 감시 + 알림·장애·SLO. Java 외 런타임 계측은 계속 비범위. 01의 비범위 문구(인프라 전면)와 02 §1 구성도를 20 문서에 맞춰 고친다 | APM 유지 후 1.0 뒤 확장 | Datadog을 대신하려면 앱 밖의 원인(DB·호스트)을 같은 도구에서 봐야 한다 |
| C-287 | 에이전트 없는 대상의 수집은 **통합 실행기**가 맡는다. 서버 내장으로 먼저 돌리고, 같은 코드를 독립 수집기로 대상 가까이(VPC마다 등)에서도 돌릴 수 있게 만든다 | 앱 JVM 에이전트에서 DB 조회 | 런타임 구성 요소를 늘리지 않고 시작. 앱 JVM에서 모니터링 쿼리를 돌리면 앱 자격증명·부하·인스턴스 수만큼 중복 문제 |
| C-288 | **엔터티 카탈로그**(service·instance·host·database, 나중 check)와 통합 태그(예약 키 env·team·service·instance·host·db_instance·db_vendor·version)를 PostgreSQL에 둔다. `entity_id`는 `kind + identity_key` 내용 해시. 기존 apps·instances는 유지하고 엔터티와 1:1 연결. 컨테이너 오케스트레이션(Kubernetes) 엔터티는 1차 범위 밖 | 앱 테이블 확장, 태그 없는 종류별 테이블 | 수집 경로마다 같은 대상 = 같은 id, 필터·권한·알림 범위를 한 방식으로 |
| C-289 | DB 엔터티를 볼 수 있는 사람: 관리자, 그 DB를 쓰는 서비스를 볼 수 있는 사용자, DB에 붙은 조직의 구성원 | 관리자만, 모두 | 장애 때 앱 담당자가 자기 앱의 DB를 바로 봐야 한다. 앱 접근 범위(C-276)를 넓히지 않음 |
| C-290 | **범용 메트릭 저장**: 시리즈 사전(PG `metric_series`) + 값(CH `metric_point`, 1m/1h 롤업), 엔터티·통합별 카디널리티 상한(넘치면 버리고 알림). 기존 `metric` 테이블은 읽기 어댑터로 노출 | 기존 `metric` 테이블에 열 추가, Prometheus 호환 TSDB 도입 | 태그 기반 선택·그룹이 필요, 런타임 구성 요소 추가 없음, 기존 정합 유지 |
| C-291 | 기존 APM 메트릭의 쓰기 이전(이중 기록 → 정합 → 전환)은 1단계에서 하지 않는다 | 1단계에서 이전 | 위험 대비 이득이 작다. 읽기 어댑터로 조회·알림 통합은 된다 |
| C-292 | 알림 엔진은 하나로 유지하고 대상에 **범용 메트릭 모니터**(이름 + 태그 필터 + 집계 + group-by)와 **상태 체크 모니터**를 더한다. 라우팅·점검 시간·에스컬레이션·장애 연결(C-274·C-284·C-285)을 그대로 공유 | 영역별 별도 알림 | 운영자가 배울 알림 모델은 하나 |
| C-293 | UI는 영역 단위 메뉴(전체 현황·APM·데이터베이스·인프라·로그·알림·대시보드·관리)와 전역 범위(환경·조직·시간)로 바꾸고, 영역 안의 엔터티 선택(APM은 앱, 데이터베이스는 DB 인스턴스)을 상단 바 같은 자리에 둔다 | 앱 중심 유지 | 엔터티 관계를 따라 영역을 건너는 동선이 통합 모니터링의 핵심 |
| C-294 | 새 영역은 **Datadog 패리티 표**(필드·화면·드릴다운·한계·장애 시 동작)를 설계 문서에 먼저 쓰고, 표를 다 채우는 단위로 출시한다. 안정성 시험(장시간·대상 장애·권한 부족·대용량)을 완료 조건에 넣는다 | 기능 단위 점진 출시 | 대체 여부는 기능 유무가 아니라 깊이와 안정성으로 판단된다 |

## 결과

- 01·02·12·13·14·15·06·18 문서 갱신, 04에 새 WO 묶음(1단계 기반, 2단계 DBM) 추가가 필요하다.
- 2026-12-06의 "APM 마무리 → 기능 동결" 순서는 이 ADR로 대체한다. 이미 끝난 검증 부채 정리와 테스트베드 반영은 그대로 유효하다.

## C-295: 1단계(기반) 구현 세부 (PM, 2026-12-07)

1단계를 다섯 레인으로 나눠 같은 작업 트리에서 동시에 구현한다. 레인 사이 계약은 PM이 먼저 넣은 `io.argos.server.entity.api`·`io.argos.server.metricstore.api`(레코드·인터페이스만)이다. 레인은 계약을 바꾸지 않고, 바꿔야 하면 보고서에 제안한다.

(1) **ENTITY 레인** (`io.argos.server.entity`, PG V028, 시험 ID T-SV-110~119·T-UI-130~134): 엔터티·태그(출처별)·관계·별칭(`entity_aliases`, C-301) 저장과 DB 엔터티의 조직 배정(`team_entities`). 정체성 키는 service `app:<app_id>`, instance `instance:<instance_id>`, host 에이전트 호스트 이름(소문자, 끝 점 제거), database `DatabaseIdentity.key`. 에이전트 Hello에서 service·instance·host와 관계(`instance_of`·`runs_on`), `db_target` 사전 항목에서 database(출처 `discovery`, 모니터링 안 됨)와 `uses`(별칭을 먼저 `resolve`), 기동 시 기존 apps·instances·db_target을 한 번 메운다. 예약 태그 계산(`team`은 `team_apps`·`team_entities`의 현재 값), 관리자 운영자 태그(엔터티당 ≤ 32)와 DB 조직 배정·별칭 관리(감사). API `GET /api/v1/entities`(kind·q·`tag=key:value` 반복·커서·limit ≤ 200), `/{id}`, `/{id}/relations`; 엔터티 id는 부호 없는 10진 문자열. `EntityAccess`는 C-289. 90일 동안 보이지 않은 discovery·agent 출처 엔터티 정리(관리자·통합 출처는 유지). UI: 앱 대시보드·인스턴스 화면의 "관계" 패널(쓰는 DB·호스트·클러스터 소속)과 조직 관리 화면의 DB 배정.

(2) **METRICS 레인** (`io.argos.server.metricstore`, PG V029 `metric_series`, CH V006 `metric_point` + 1m·1h 롤업, 시험 ID T-SV-120~129·T-UI-135~139): `MetricSink`(검증, 카디널리티 상한 엔터티당 2,000·이름당 50,000, 넘으면 버리고 자기 메트릭과 경고 화면, 1~5초 버퍼 후 ClickHouse. 서버 내부 수집분이라 WAL은 쓰지 않고 버퍼 몫의 유실 가능성을 12 문서에 명시), `argos_writer`에 새 테이블 INSERT 권한(`users.d` 변경 → 업그레이드 시 ClickHouse 재시작, 업그레이드 노트), `MetricQueryService`(원본·1m·1h 자동 선택, 집계·그룹, 예약 태그 필터는 `EntityRegistry.matching`, 권한은 `EntityAccess`), 기존 `metric` 읽기 어댑터(C-291), API `POST /api/v1/metrics/query`(요청당 쿼리 ≤ 10)·`GET /api/v1/metrics/names`·`/tag-keys`·`/tag-values`. UI: 사용자 대시보드의 "메트릭 쿼리" 위젯과 메트릭 탐색 화면(`/metrics`). 보존은 기존 메트릭 설정(원본 14일·1m 90일·1h 1년)을 따른다.

(3) **MONITOR 레인** (`io.argos.server.alert`, 필요하면 PG V031, 시험 ID T-SV-130~139·T-UI-140~144): 규칙 지표 `metric_query`(쿼리 = 이름·필터·시간·공간 집계·group-by, + 기존 조건·창·지속·no-data·복구), group-by 값 조합마다 알림 단위, 그룹 값은 라우팅 라벨, 평가 60초, `MetricQueryService`를 principal 없이 호출. 상한: 규칙당 그룹 ≤ 500, `metric_query` 규칙 ≤ 200. 상태 체크 템플릿(`argos_integration_status` 0 정상·1 경고·2 위험·3 알 수 없음, 엔터티 = DB, `db_instance`로 그룹). UI: 규칙 편집기의 메트릭 선택·필터·집계·group-by·미리보기 차트, 이력의 그룹 값.

(4) **INTEGRATION 레인** (`io.argos.server.integrations`, PG V030, 시험 ID T-SV-140~149·T-UI-145~149, 보안 요구 SEC-100): 모니터링 대상(`integration_targets`: 업체·변형(self_hosted·aws_rds·aws_aurora)·이름·호스트·포트·Oracle 서비스·초기 DB·계정·비밀번호(SecretField 봉투 암호화, 쓰기 전용)·TLS 모드(검증 기본, CA 번들 업로드)·클러스터 식별자·엔드포인트·리전·드라이버 선택·수집 항목 토글·사용·엔터티 id), 등록·수정·삭제·연결 시험은 관리자만(감사). 실행기: 대상당 연결 1개 재사용, 실패 시 5초→5분 지수 백오프, 대상 안 순차·전체 동시 8개, 업체별 문장·잠금 타임아웃을 연결 때 설정, 항목별 상태(정상·경고·오류, 이유 코드, 고치는 법), DATABASE 엔터티 갱신(출처 `integration`, 태그 `db_vendor`·`db_instance`, 클러스터면 `member_of`와 엔드포인트 별칭)과 `argos_integration_status`를 `MetricSink`로. 드라이버: 허용 목록 라이선스 드라이버만 배포물에(PostgreSQL BSD-2, mssql-jdbc MIT), MySQL·Oracle은 운영자가 `argos.integrations.driver-dir`(기본 `/data/drivers`)에 둔 jar(업체별 여러 버전, 대상별 선택)를 격리 클래스로더로. 실행기 코어와 SPI(`io.argos.server.integrations.spi`)는 Spring·서버 내부 의존 없이 만들어(ArchUnit) 독립 수집기로 옮길 수 있게 한다(C-287). 1단계 수집 항목은 업체 공통 연결 시험(접속·버전 조회). UI: 관리 > 데이터베이스 모니터링(목록·등록 폼·연결 시험 결과·드라이버 상태).

(5) **NAV 레인** (UI, 시험 ID T-UI-150~159): C-293의 영역 메뉴(전체 현황·APM·데이터베이스·로그·알림·대시보드·관리, 인프라는 3단계 전까지 숨김), 상단 바의 영역별 엔터티 선택(APM은 앱, 데이터베이스는 DB 인스턴스(엔터티 API), 그 밖은 없음). 기존 화면 경로는 바꾸지 않는다(링크·e2e 보존). 새 경로 `/databases`(DB 목록: 자동 발견 + 등록 대상, 모니터링 상태)와 `/databases/:entityId`(2단계 전에는 요약과 "모니터링 등록" 안내). 15 문서 3장과 역할별 메뉴 기대표(e2e) 갱신.

(6) **공통**: 새 요구 ID는 06·18 문서와 추적 카탈로그에. 화면 비교 기준 이미지·전체 Vitest·Playwright·통합 시험은 PM 통합 때. 레인별 결정은 보고서로 받아 C-295 (7)에 적는다. 저장소 문서·코드·CHANGELOG에는 특정 조직의 운영 정보(주소·도메인·조직 이름·앱 이름·운영 환경 사실)를 쓰지 않는다.

(7) **레인 결정 기록 (PM 통합, 2026-12-07)** — 각 레인 보고서의 C-295 밖 결정을 그대로 채택한다.
- ENTITY: apps·instances에 entity_id 열을 두지 않음(키 계산), 메모리 카탈로그 + 1초 지연 쓰기, service·instance는 앱·인스턴스 행을 따름(90일 정리는 호스트·DB·관계만, 관리자·통합·조직 배정·별칭·태그가 있으면 유지), 루프백 db_target은 인스턴스 호스트로, 예약 태그는 항상 카탈로그가 계산(생산자 값은 버리고 셈, db_instance = host:port[/SERVICE]), all 범위는 전부 보고 클러스터 구성원은 클러스터 조직을 상속, 별칭은 관리자·통합 엔터티를 병합하지 않음, 상한 엔터티 5만·관계 20만·앱당 DB 200·조직당 200·별칭 20·태그 32, 엔터티 목록에 used_by_count와 사용 서비스 3개.
- METRICS: metric_point ORDER BY (entity_id, name, series_id, ts), delta 열 없음, 롤업은 count·sum·min·max·argMax 마지막 값, PG metric_names + metric_series, 상한은 최근 24시간 활성 시리즈 기준 + 이름 1만 + 버퍼 20만점, PG 장애 중에는 store_unavailable로 버림, 이름마다 원천 하나(저장소 대 APM 어댑터, 싱크는 에이전트 이름 거부), 카운터는 시간 집계 sum·avg만, 쿼리 상한 엔터티·시리즈 5,000·결과 값 19만·단계 300, 쿼리별 오류와 요청 400 구분. PM 통합에서 야간 정합 검사에 metric_point 1m·1h를 넣음(불일치는 app_id 0으로 보고).
- MONITOR: 대상 종류 metric(all 범위 전용), 단위 키 query 또는 group:<xxh3>, V031 group_values JSONB, 질의 스레드 2개·3분 시간 제한, 창 재집계, 그룹별 no_data와 24시간 target_gone, 그룹 500·단위 1,000·규칙 200 상한, 질의 오류는 단위를 바꾸지 않음, 메트릭·group-by가 바뀌면 그룹 해제, 그룹 키 env·service·instance·host는 기본 라벨로, 템플릿 변수 group, db_status 템플릿(알 수 없음 = 위험, no_data 무시).
- INTEGRATION: 이식 가능한 코어(FixedSql, 문장 생성은 TargetConnection만, ArchUnit), jar마다 URLClassLoader + DriverSupport 자동 선택과 비호환 드라이버 폴백, SQL Server 2012·2014는 내장 드라이버로 미검증 표시(10.2·11.2 운영자 jar 권장), TLS 모드 verify_full·require·native_encryption·disable + PEM CA 번들, 식별·TLS가 바뀌면 비밀번호 재입력, 상한 대상 200·연결 시험 동시 2개 90초·드라이버 jar 32개 64MiB·백오프 5초~5분 지터, 상태는 메모리, 엔터티 태그 db_variant·aws_region·db_cluster, 클러스터 키 <vendor>://aws-cluster/<region>/<id>, 추가 엔드포인트 /admin/integrations/items·/databases/{id}/monitoring, mssql-jdbc 13.4(MIT) 배포.
- NAV: 한 화면 영역은 제목 없이 링크 하나, 앱 없는 경로에서 APM 항목은 최근 앱을 열고 안내 한 줄, 로그는 앱 선택 유지, DB 화면에서 환경·시간·종류는 사유와 함께 비활성, 사용 서비스는 앞 25행만 관계 조회(이후 used_by 필드로 대체 가능), UI 권한 integrations.manage(관리자), 접힘 상태 키 argos.ui.sidebar.groups(영역 id).
- 계약 제안(다음 단계에서 판단): 태그 다중 값 또는 teams 필드, EntityRegistry.release·replaceRelations, DatabaseIdentity.clusterKey, SQL Server 이름 있는 인스턴스 정체성, Xxh3를 ingest 밖으로(이식성), MetricQueryResult에 warnings.

## C-296~C-302: 데이터베이스 모니터링과 배치 (PM, 2026-12-07, 설계 `docs/21-database-monitoring.md`, `docs/20-integrated-monitoring-architecture.md` 12장)

| ID | 결정 | 대안 | 이유 |
|---|---|---|---|
| C-296 | DBM v1 범위는 21 문서 1장 패리티 표의 "v1" 항목 전부(DB 목록, 상세 탭 12종, 쿼리 지표·상세·계획 여러 개, 샘플, 차단·데드락, 대기 묶음·부하, 권장 사항 6종, 설정과 변경 이력, 호출 서비스, 수집 상태, 알림 템플릿). 원문 SQL 수집·SQL 주석 전파·AI 기능은 하지 않는다 | 쿼리 지표만 먼저 | 장애 때 필요한 것은 "지금 누가 무엇을 막고 있나"와 "어떤 쿼리가 언제부터 느려졌나"를 함께 보는 것 |
| C-297 | 쿼리 서명은 에이전트와 같은 `SqlNormalizer` + 서명 정규화(바인드 표기 통일, SQL Server 파라미터 선언 제거)의 xxh3_64. 정규화기를 공유 모듈(Java 8, 무의존)로 옮긴다. DB 고유 id는 대상 안 연속성에만 쓴다 | DB 고유 id(queryid·digest·query_hash·SQL_ID)를 서명으로 | 고유 id는 버전·아키텍처마다 달라 APM과 맞물리지 않는다. 같은 정규화기여야 문장 수준 연결이 된다 |
| C-298 | Oracle은 라이선스 팩(Diagnostics·Tuning) 객체를 쓰지 않는다: V$SESSION 표본으로 자체 활동 이력, `V$SQLSTATS`의 `DELTA_*` 무시, 명시적 `V_$` 권한(`SELECT_CATALOG_ROLE` 금지), 뷰 허용 목록을 코드 검사로 강제 | ASH·AWR 선택 사용 | SE2는 팩을 살 수 없고, 사용자 조직의 라이선스 위반 위험을 제품이 만들지 않는다 |
| C-299 | 트레이스 수준 연결(SQL 주석으로 서비스·trace 문맥 전파)은 v1에서 하지 않는다. 문장 수준 연결과 세션의 program/application_name으로 서비스를 보인다 | 주석 주입 전파 | 앱 SQL 텍스트 변경은 계획 캐시·SPM·감사에 영향을 주고, 서비스 이름이 DB 사용자에게 보인다. JDBC prepared statement에서는 주석 전파도 대부분 서비스 수준으로 떨어진다 |
| C-300 | DBM 지원 버전은 Datadog 범위 이상을 정식 지원(PostgreSQL 9.6–18, MySQL 5.6–9.x, SQL Server 2012–2025, Oracle 11g–23ai). "최선 노력" 구분 대신 버전별 능력 표를 화면·문서·시험에 둔다. 드라이버 폴더는 업체별 여러 버전, 대상별 선택 | 최신 버전만 정식 지원 | 운영 현장에는 구버전과 신버전이 함께 있다. 대체 대상이 지원하는 버전을 빼면 대체가 아니다 |
| C-301 | AWS Aurora·RDS를 대상 변형으로 지원: 인스턴스 엔드포인트 접속, 클러스터 엔터티 + `member_of` 관계 + 엔드포인트 별칭(`EntityAliases`), 슈퍼유저·SYSDBA 없는 설치 SQL(RDS for Oracle은 `rdsadmin.rdsadmin_util.grant_sys_object`), Aurora 전용 함수·대기 이벤트, 선택적 CloudWatch 수집(운영자 등록 리전·자격증명, AWS SDK Apache-2.0)과 RDS 전용 권장 사항 | 자체 운영 DB만 | 관리형 DB는 호스트 지표가 CloudWatch에만 있어, 없으면 장애 때 CPU·메모리·디스크를 볼 수 없다. 앱은 클러스터 엔드포인트로 붙으므로 별칭 없이는 APM과 이어지지 않는다 |
| C-302 | 클라우드 VM(AWS EC2)마다 도는 상용 에이전트를 대신할 수 있게 대체 범위에 **호스트 에이전트**(호스트 지표·프로세스·EC2 메타데이터 태그·로그 파일)와 대상 근처에서 도는 통합 실행을 넣고, 인프라 단계를 DBM과 겹쳐 당긴다. 호스트 에이전트 기술은 OTel Collector 기반 Argos 배포판(호스트마다) + Java 수집기(DB 통합)를 기울기로 두고 PoC로 확정한다 | 서버 내장 수집만, 호스트는 나중 | 서비스가 여러 VPC·계정의 VM에 흩어진 환경에서는 서버 한 곳에서 모든 대상에 닿는다는 보장이 없고, 호스트 지표가 없으면 앱 장애의 원인을 가를 수 없다 |
| C-303 | 1차 대체의 깊이 우선순위는 **APM·DBM·로그 관리**와 그 밑의 호스트 지표다. APM과 로그도 DBM처럼 Datadog 패리티 표를 먼저 만든다. 로그는 JVM 안 수집(C-280)을 INFO 수준의 양과 검색·패싯·실시간 tail·패턴·로그 기반 메트릭·알림·보존 등급까지 넓히고, 파일 로그(nginx·Tomcat 접근 로그)와 AWS ALB 접근 로그(S3)를 받는다. 프런트 계층(nginx, AWS ALB → Tomcat)은 지표(nginx 상태, ALB CloudWatch)와 로그를 인프라 단계에서 함께 본다 | 외형 감시·스크레이프를 먼저 | 장애 때 가장 많이 쓰는 것이 트레이스·DB·로그이고, 프런트 계층의 502·504와 백엔드 지연을 가르지 못하면 원인 분류가 늦어진다 |
| C-304 | APM은 Datadog APM(Java) 패리티 점검 결과(`docs/22-apm-parity.md`)로 메운다. 2a(DBM과 병행): 에러 알림·작업 흐름, 혼합 전파(Datadog 헤더·B3·baggage·X-Ray), 메모리·스레드 건강 지표, 트레이스 일관 표본, 플레임 그래프·span 집중, 서비스 담당·링크, AWS SDK·JAX-RS·JMS 송신·Kafka 소비 루프 계측. 2b: 연속 프로파일러(JFR 우선, 별도 설계 ADR), 문제 배포 감지, 임의 속성 검색, OTel API 브리지, 수집·보존 제어, 나머지 계측 모듈. 이미 앞선 항목(전수 30일, 실행 중 요청, 요청 시점 JVM 진단 등)은 회귀 시험으로 지킨다 | 프로파일러부터 | 2a는 장애 가치가 높고 작아 짧게 메울 수 있다. 혼합 전파는 기존 에이전트와 병행하는 동안 트레이스가 끊기지 않게 하는 이행 조건이다 |
| C-305 | 로그 관리는 `docs/23-log-management.md`의 패리티 표 v1을 채운다: 고정 필드 + 태그 + 속성 맵, 표준 속성 이름, 파일 수집(서버 확인 뒤 오프셋, **디스크 스풀로 장애 중 유실 0**), 원천별 기본 파이프라인(nginx 업스트림 시간·Tomcat 요청 시간·ALB 36필드와 `X-Amzn-Trace-Id` 연결까지), 운영자 파이프라인, 마스킹, 제외·표본, 인덱스·보존 등급(3·7·15·30일 + 연장 최대 400일)·할당량, 검색 문법(메트릭·APM과 공통)·패싯·Live Tail·패턴·트랜잭션·분석·맥락, 로그 기반 메트릭(범용 메트릭 저장)과 로그 모니터(범용 메트릭 모니터), 내보내기. 프런트 지표는 nginx `stub_status` + 접근 로그 기반 메트릭, ALB CloudWatch + 접근 로그, ALB 엔터티 `load_balancer`. 아카이브(S3)·재수화는 v1.x | Datadog 파서 수준에서 멈춤 | 장애 때 프런트(502·504)와 백엔드를 가르는 데 업스트림 시간·ALB 시간 분해가 필요하고, 상용 에이전트의 디스크 버퍼 부재로 생기는 장애 중 유실을 넘어서면 대체 근거가 된다 |
