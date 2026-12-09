# Argos 데이터베이스 모니터링(DBM) 설계

상태: **초안 v0.1 (PM, 2026-12-07)**. 상위 구조는 `docs/20-integrated-monitoring-architecture.md`, 결정은 `docs/adr/0011-integrated-monitoring.md`(C-296~C-302). 조사 원본(출처 링크 포함)은 PM 작업 기록 `dbm-research-datadog.md`(Datadog DBM 기능 목록)와 `dbm-research-collection.md`(DB별 수집 방법·권한·안전 규칙)이며, 이 문서는 그 결론을 Argos 결정으로 옮긴 것이다.

## 0. 범위와 기준

- 대상: **PostgreSQL, MySQL, SQL Server, Oracle**. 자체 운영과 클라우드 관리형(AWS Aurora PostgreSQL, RDS for PostgreSQL·Oracle 등, 5.4)을 함께 다룬다. 에이전트 없이 통합 실행기(C-287, C-295 (4))가 DB마다 읽기 전용 모니터링 계정으로 JDBC 접속해 DB 자신의 통계를 읽는다.
- 기준(C-294): Datadog DBM의 같은 기능만큼 자세하고 안정적이어야 한다. 1장 패리티 표의 "v1" 항목을 다 채워야 출시한다.
- 지원 버전(C-300): **Datadog 지원 범위 이상을 정식 지원**한다. 운영 현장에는 구버전과 신버전이 함께 있다.
  - PostgreSQL 9.6–18 (AWS Aurora PostgreSQL·RDS 포함)
  - MySQL 5.6–9.x
  - SQL Server 2012–2025
  - Oracle 11g–23ai (RDS for Oracle 포함)
  - "최선 노력" 구분은 두지 않는다. 버전마다 되는 항목과 안 되는 항목은 버전별 능력 표(5.5)로 정하고, 그대로 수집 상태 화면과 문서에 보이며 시험한다.
- 하지 않는 것(v1):
  - AI 기능(Bits 류)
  - 스키마 클론 워크벤치
  - SQL 주석으로 트레이스 문맥을 DB에 넣는 전파(앱 SQL 변경, 4.3)
  - Oracle 라이선스 팩(ASH·AWR·SQL Monitor) 사용
  - 원문 SQL 수집

## 1. Datadog 패리티 표

| Datadog 기능 | Argos v1 | 비고 |
|---|---|---|
| DB 목록(엔진·조직·태그 필터, 부하·지연·처리량·차단 비율 정렬, 대기 이벤트별 활성 연결) | **v1** | 데이터베이스 영역 첫 화면. Aurora·RDS 클러스터 묶음 포함(5.4), 자체 운영 복제 토폴로지 묶음은 v1.x |
| 호스트 상세: 상위 쿼리 | **v1** | 4종 모두. SQL Server 저장 프로시저 묶음 포함 |
| 호스트 상세: 메트릭 탭(시스템 상태·쿼리 활동·차단 묶음) | **v1** | 4종 모두(Datadog은 PG·SQL Server만) |
| 호스트 상세: 활성 연결(실시간, 잠금 사슬, 세션 id, 호출 서비스) | **v1** | 4종 |
| 차단 요약(차단 시간·차단 실행 수·대기 쿼리 수 그래프, 근원 차단자 표, 지금 활성 표시) | **v1** | 4종 |
| 데드락(SQL Server: 희생자·생존자, 그래프 링크) | **v1** | SQL Server는 system_health XE에서 읽기, 다른 엔진은 데드락 수 메트릭 |
| 호출 서비스(서비스별 요청률·쿼리 수·최근 배포) | **v1** | 에이전트 `db_target` 관계 + SQL 통계로. Datadog보다 정확(앱 쪽 전수 통계 보유) |
| 설정(서버 파라미터) | **v1** | 4종(Oracle 포함), 기본값과 다른 값 표시 + 변경 이력 |
| 쿼리 지표 목록(상위 200 + 기타, 요청 수·평균 지연·총 시간·시간 비율, 엔진별 열, 태그 3개까지 그룹, 서명 필터) | **v1** | |
| 쿼리 상세(정규화 SQL, 이 쿼리 대 나머지, 호스트별 분석, 계획 여러 개·상대 비용, 이 계획의 샘플) | **v1** | |
| 샘플 탐색(활성 스냅숏·계획, 패싯, 목록·시계열·상위·표·백분위, 샘플 상세, 노드별 비용) | **v1(DB 상세 안)** / v1.x(전 DB 통합 탐색) | |
| 대기 이벤트 묶음(CPU·IO·Lock·Commit 등)별 쿼리 시간 비율, DB 부하(평균 활성 세션) | **v1** | 스냅숏에서 계산(3.4) |
| 권장 사항 9종 | **v1: 장기 실행(>30초)·고영향 차단자·많은 행·누락 인덱스·미사용 인덱스·쿼리 회귀**, 관리형 DB는 디스크 큐 깊이·저장 공간 부족(CloudWatch 연결 시) / v1.x: 필터 속 함수 | |
| 스키마 카탈로그 | v1.x | 권장 사항의 "기존 인덱스" 표시는 v1에서 인덱스 목록만 수집 |
| SQL Server AlwaysOn 보기 | v1.x | 사용 요구를 확인한 뒤. 메트릭(`ao.*`)은 v1 |
| APM 연결: 스팬·SQL 통계 → DB 쿼리 지표·계획·대기, DB → 호출 서비스 | **v1** | 문장 수준 연결(같은 서명, 4장). 트레이스 수준 연결은 하지 않음 |
| DBM 모니터(대기 쿼리·장기 실행·계획 비용 변화·권장 사항) | **v1** | 범용 메트릭 모니터(C-292) + 파생 메트릭(3.4)과 이벤트 규칙 |
| 엔진별 권장 메트릭 모니터 | **v1 템플릿** | 7장 |
| 수집 상태(정상·경고·오류, 원인) | **v1** | 항목별 능력 기록 + 고치는 SQL(5.2). Datadog보다 자세히 |
| 원문 SQL 수집(선택) | 하지 않음 | 개인정보 원칙(SEC-35). 마스킹한 텍스트만 |

## 2. 데이터 모델

| 데이터 | 저장 | 키 | 주기 | 보존 |
|---|---|---|---|---|
| 쿼리 지표(창별 증가분) | CH `dbm_query_stat` + 1m·1h 롤업 | `(entity_id, query_signature, database, user, ts)` | PG·MySQL 10초, SQL Server·Oracle 60초 | 원본 15일, 1m 90일, 1h 400일 |
| 쿼리 텍스트(마스킹한 정규화 SQL) | PG `dbm_query_text` | `(entity_id, query_signature)` | 새 서명일 때만 | 마지막 사용 + 90일 |
| 활성 세션 스냅숏(샘플) | CH `dbm_activity` | `(entity_id, ts, session_id)` | 10초(하한 5초) | 15일 |
| 실행 계획 | CH `dbm_plan`(ReplacingMergeTree) | `(entity_id, query_signature, plan_signature)` | 쿼리당 시간 60회, 계획당 시간 15회 상한 | 30일 |
| DB 상태 메트릭 | 범용 메트릭(C-290) `postgresql_*`·`mysql_*`·`sqlserver_*`·`oracle_*`, 관리형은 `aws_rds_*`(CloudWatch) | 시리즈 | 15초(하한 10초), CloudWatch 60초 | 메트릭 보존 |
| 파생 메트릭(부하·차단·최장 실행) | 범용 메트릭 `db_*` | 시리즈 | 스냅숏마다 | 메트릭 보존 |
| 서버 설정과 변경 이력 | PG `dbm_settings`·`dbm_settings_history` | `(entity_id, name)` | 600초 | 이력 400일 |
| 인덱스 목록(권장 사항용) | PG `dbm_indexes` | `(entity_id, database, schema, table, index)` | 3600초 | 현재 상태만 |
| SQL Server 데드락 보고서 | CH `dbm_deadlock`(마스킹한 XML 요약) | `(entity_id, ts, id)` | 600초 | 30일 |

- **쿼리 서명** `query_signature` = `xxh3_64(정규화 텍스트)`. 정규화 텍스트는 에이전트와 **같은 SQL 정규화기**(D-22, `SqlNormalizer`)에 서명 정규화를 더한 결과다.
  - 바인드 표기 `$1`·`:1`·`@P0`·`:name`을 `?`로 통일한다.
  - SQL Server의 파라미터 선언 머리 `(@P0 nvarchar(4000))`를 뗀다.
  - 대소문자는 그대로 둔다.
  - DB 고유 id(PG `queryid`, MySQL digest, SQL Server `query_hash`, Oracle `SQL_ID`)는 버전·아키텍처마다 달라지므로 대상 안에서 계산을 이어 붙이는 데만 쓰고 서명으로 쓰지 않는다.
- 정규화기 공유: `SqlNormalizer`를 에이전트 코어에서 공유 모듈(Java 8 타겟, 의존성 없음)로 옮겨 에이전트(셰이딩)와 서버·수집기가 같은 코드를 쓴다(C-297).
- **상위 200 + 기타**: 창마다 총 시간 기준 상위 200 서명만 자기 행을 갖고, 나머지는 서명 0("기타 쿼리") 행으로 합친다. 버리지 않는다.
- 엔진별 열: 공통 열과 엔진별 열은 다음과 같다. 엔진에 없는 열은 NULL이다.

  | 묶음 | 열 |
  |---|---|
  | 공통 | calls, total_time_ms, rows, errors |
  | 블록·IO | shared_blks_hit/read, temp_blks, blk_read/write_ms |
  | 잠금·정렬 | lock_time_ms, no_index_used, tmp_disk_tables, sort_rows |
  | 실행 자원 | worker_time_ms, logical/physical_reads, logical_writes, memory_grant_kb, spills |
  | Oracle | buffer_gets, disk_reads, cpu_time_ms, elapsed_time_ms, fetches |

## 3. 수집 (엔진별 원천과 규칙)

### 3.1 원천

| 항목 | PostgreSQL | MySQL | SQL Server | Oracle |
|---|---|---|---|---|
| 쿼리 지표 | `pg_stat_statements`(열은 런타임에 확인, 13·17 이름 변경, `showtext=false`로 읽고 새 항목만 텍스트) | `performance_schema.events_statements_summary_by_digest`(합계는 부호 없는 64비트 → BigDecimal, 가득 차면 NULL "기타" 행 보고) | `sys.dm_exec_query_stats` + `sys.dm_exec_sql_text`(계획 캐시 기준, Query Store 미사용) | `V$SQLSTATS`(`DELTA_*` 열 무시: AWR 스냅숏 기준) |
| 활성 세션 | `pg_stat_activity`(+ 14+ `query_id`), 잠금 대기 세션에만 `pg_blocking_pids()` | `performance_schema.threads` + `events_statements_current` + `events_waits_current`, 대기 있을 때만 `data_locks`(8.0) / `innodb_lock_waits`(5.6·5.7) | `sys.dm_exec_requests`·`sessions`·`os_waiting_tasks` | `V$SESSION`(blocking_session·event·wait_class·sql_id) 표본 조사. **ASH 미사용** |
| 실행 계획 | 비슈퍼유저 소유 SECURITY DEFINER 함수로 일반 `EXPLAIN (FORMAT JSON)`(16+는 `GENERIC_PLAN`로 정규화 텍스트 직접). SELECT 꼴만, 사용자 함수 포함 문장 제외 | `EXPLAIN FORMAT=JSON`(리터럴 있는 샘플 텍스트 필요: `events_statements_history`), SELECT만 | `sys.dm_exec_text_query_plan`(캐시 계획, 실행 없음), `query_plan_hash` | `V$SQL_PLAN`(실행 없음), `PLAN_HASH_VALUE` |
| 상태 메트릭 | 연결 대 최대, 커밋·롤백, 캐시 적중, 복제 지연·슬롯(Aurora는 `aurora_replica_status()`), 잠금·데드락, 임시, 크기·bloat, vacuum·xid 나이 | 연결, 질의율, 버퍼 풀, 복제 상태·지연, 행 잠금·데드락, history list | 배치 요청, 트랜잭션, 버퍼·PLE, 잠금 대기·차단 프로세스·데드락, AG 상태, DB 상태·백업 동기 | 세션 대 한도, 커밋, 캐시 적중, Data Guard 지연, 대기 시간 비율, 테이블스페이스 |
| 설정 | `pg_settings` | `performance_schema.global_variables`(5.6은 `information_schema.global_variables`) | `sys.configurations` | `V$PARAMETER` |

PG·MySQL은 계획 해시가 없으므로 정규화한 계획 JSON(비용·행 수 제외, 노드 종류·대상·인덱스 이름)의 xxh3로 `plan_signature`를 만든다.

### 3.2 증가분 계산

- 항목마다 이전 값과 비교해 증가분을 낸다.
- 항목 재생성 감지:
  - PG 17 `stats_since`
  - MySQL `FIRST_SEEN`
  - SQL Server `creation_time`·`plan_generation_num`
  - Oracle 실행 수 감소
- 재생성을 감지하면 그 창은 0이 아니라 "재시작"으로 처리한다(음수 증가분을 내지 않는다).
- 인스턴스 전체 초기화(재기동·`pg_stat_statements_reset`)는 기준만 바꾸고 그 창을 버린다.
- 서버 재기동 뒤 첫 수집은 기준선만 잡는다.

### 3.3 안전 규칙 (대상을 해치지 않음, 원칙 5)

- 대상당 연결 1개, autocommit + read-only. 트랜잭션을 열어 두지 않는다(PG vacuum·MySQL purge를 막음).
- 서버 쪽 타임아웃은 **모니터링 계정 자체에** 건다. 설치 SQL이 이것을 만들고, 수집기가 잊어도 적용된다.

  | 엔진 | 계정에 거는 제한 |
  |---|---|
  | PostgreSQL | `statement_timeout` 5초, `lock_timeout` 100ms, `idle_in_transaction_session_timeout` |
  | MySQL | 계정 변수가 없어 계정에는 `MAX_USER_CONNECTIONS 3`만. `max_execution_time`(5.7.8+)·`lock_wait_timeout`·`innodb_lock_wait_timeout`·읽기 전용 트랜잭션은 실행기가 세션마다 건다(C-306 MySQL 갈래 정정) |
  | SQL Server | `SET LOCK_TIMEOUT`, `READ UNCOMMITTED`(카탈로그 조인), `MAXDOP 1`, `DEADLOCK_PRIORITY LOW` |
  | Oracle | 프로파일 `CPU_PER_CALL`·`LOGICAL_READS_PER_CALL`·`SESSIONS_PER_USER` |

  여기에 JDBC 쿼리 타임아웃과 행·텍스트 상한을 더한다.
- EXPLAIN은 메타데이터 잠금을 잡으므로 짧은 잠금 타임아웃과 대상당 초당 1회 상한을 둔다.
- 비용 예산: 대상 DB CPU의 1% 미만이 목표다. 수집기는 자기 쿼리 시간을 재고, 예산을 넘으면 주기를 늘리고 상태를 경고로 바꾼다.
- 실행하는 SQL은 코드에 고정된 문장만 쓴다. Oracle은 **뷰 허용 목록**(V$SESSION·V$SQLSTATS·V$SQL·V$SQL_PLAN·V$SYSSTAT·V$SYSTEM_EVENT·V$PARAMETER 등) 밖의 객체를 참조하지 않는다. 라이선스 팩 객체는 ArchUnit·문장 검사로 막는다(C-298).

### 3.4 파생 메트릭

활성 세션 스냅숏에서 계산해 범용 메트릭으로 쓴다(알림·DB 목록 정렬에 사용).

| 메트릭 | 뜻 |
|---|---|
| `db_active_sessions{wait_group}` | DB 부하 = 평균 활성 세션 |
| `db_blocked_sessions` | 차단된 세션 수 |
| `db_blocking_duration_max_seconds` | 가장 긴 차단 시간 |
| `db_longest_query_seconds` | 가장 오래 실행 중인 쿼리 |
| `db_idle_in_transaction_max_seconds` | 트랜잭션을 연 채 쉬는 최장 시간 |

대기 묶음(CPU·IO·Lock·Commit/Log·Network·Other)은 엔진별 대기 이벤트를 고정 표로 대응한다(Aurora 대기 이벤트 `IO:XactSync` 등 포함).

## 4. APM과의 연결

1. **문장 수준(v1):** 서버가 에이전트 SQL 사전의 텍스트에 같은 서명 정규화를 적용해 SQL 사전 id ↔ `query_signature` 대응을 만든다. 대응은 앱의 `db_target`이 그 DB 엔터티(별칭 포함, 5.4)와 같을 때만 쓴다.
   - 에이전트 쪽 변경은 없다.
   - 연결률은 시험한다: 샘플 앱 작업량 기준으로 에이전트가 본 문장의 90% 이상이 DB 쪽 서명과 맞아야 한다. 안 맞는 원인은 보고서에 남긴다.
2. **화면 이동:**
   - SQL 통계·트랜잭션 상세의 SQL 단계 → DB 쿼리 상세(지연·계획·대기)
   - DB 상세 → 호출 서비스 → 그 서비스의 SQL 통계
   - 활성 세션의 `program`/`application_name`이 앱 인스턴스와 맞으면 서비스 이름을 함께 보인다
3. 트레이스 수준 연결(SQL 주석 전파)은 앱 SQL 텍스트를 바꾸고(계획 캐시·SPM 영향), 서비스 이름을 DB에 노출하므로 v1에서 하지 않는다(C-299).

## 5. 설치·권한·능력 점검

### 5.1 설치 SQL과 고칠 SQL

- 관리 화면이 엔진별·변형별 설치 SQL을 보여 주고 복사하게 한다. DBA가 실행한다.
- 엔진별로 만드는 것:

  | 엔진 | 설치 SQL이 하는 일 |
  |---|---|
  | PostgreSQL | `pg_monitor` 역할(9.6은 개별 권한), `pg_stat_statements` 확장, `track_activity_query_size`, EXPLAIN 함수(비슈퍼유저 소유, PUBLIC 실행 회수, `search_path` 고정). Aurora·RDS는 `rds_superuser` 기준(5.4) |
  | MySQL | `PROCESS`, `REPLICATION CLIENT`, `performance_schema` SELECT, statement·wait 소비자, digest 길이 |
  | SQL Server | `VIEW SERVER STATE`(2022: `VIEW SERVER PERFORMANCE STATE` 또는 `##MS_ServerPerformanceStateReader##`), `VIEW ANY DEFINITION` |
  | Oracle | 명시적 `V_$` 뷰 SELECT. `SELECT_CATALOG_ROLE`은 라이선스 뷰까지 열리므로 쓰지 않는다. RDS for Oracle은 `rdsadmin.rdsadmin_util.grant_sys_object`(5.4) |

- 고칠 SQL: 각 문장 옆에 필요한 이유를 적고, 계정 제한(3.3)을 함께 둔다.

### 5.2 능력 기록

- 대상 등록·연결 때와 매시간 항목별로 능력을 기록한다. 상태는 사용 가능 / 축소 / 불가이고, 이유와 고칠 SQL이 함께 남는다.
- 실패로 끝내지 않고 되는 항목만 수집한다.
- 다음 둘은 오류 없이 결과가 비므로 반드시 명시적으로 검사한다:
  - SQL Server에 `VIEW SERVER STATE`가 없으면 자기 세션만 보인다.
  - PostgreSQL에 `pg_read_all_stats`가 없으면 `<insufficient privilege>`가 나온다.

### 5.3 드라이버

- PostgreSQL·SQL Server 드라이버는 배포물에 넣는다.
- MySQL Connector/J와 Oracle ojdbc(+ 한글 문자셋용 `orai18n.jar`)는 운영자가 드라이버 폴더에 둔다(라이선스, C-295 (4)).
- 드라이버는 jar마다 격리 클래스로더로 읽고, `DriverManager`가 아니라 `Driver`를 직접 호출한다.
- 구버전과 신버전이 섞이므로 드라이버 폴더에 업체별로 여러 버전을 둘 수 있다.
  - 예: Oracle 11g·12c용 ojdbc8 19.x와 19c 이상용 ojdbc11 23.x, MySQL 5.6·5.7용 Connector/J 8.0.x와 8.0 이상용 9.x.
  - 대상마다 서버 버전을 지원하는 가장 새 jar를 기본으로 고르고, 대상별로 바꿀 수 있다.
  - 내장 mssql-jdbc가 SQL Server 2012·2014를 지원하지 않으면 운영자 jar로 바꿀 수 있다.

### 5.4 AWS Aurora·RDS (C-301)

대상에 `variant`(self_hosted | aws_rds | aws_aurora)를 둔다.

- **접속:** 인스턴스 엔드포인트로 접속한다(지표는 인스턴스마다 다르다). 클러스터·리더 엔드포인트(`.cluster-`·`.cluster-ro-`)로 등록하면 경고한다.
- **클러스터 모델:** 클러스터 식별자·클러스터 엔드포인트·리더 엔드포인트를 함께 등록하면 다음을 만든다. 그래서 앱의 `db_target`(대개 클러스터 엔드포인트)이 클러스터로 이어진다.
  - 클러스터 DB 엔터티
  - 인스턴스의 `member_of` 관계
  - 엔드포인트 별칭(`EntityAliases`)
- **장애 조치:** writer가 바뀌면 인스턴스 역할 태그(`db_role` writer/reader)가 바뀌고 이벤트로 남는다.
- **Aurora·RDS PostgreSQL:**
  - 슈퍼유저가 없으므로 설치 SQL은 `rds_superuser` 기준으로 쓴다. 파라미터 그룹의 `shared_preload_libraries`에 `pg_stat_statements`를 넣고 `track_activity_query_size`를 정한다. EXPLAIN 함수 소유자는 별도 비슈퍼유저 역할이다.
  - Aurora 전용 정보로 `aurora_replica_status()`(복제 지연·역할)를 읽고, Aurora 대기 이벤트(`IO:XactSync` 등)를 대기 묶음 표에 더한다.
  - 물리 복제 지연(`pg_stat_replication`)은 Aurora에서 뜻이 다르므로 쓰지 않는다.
- **RDS for Oracle:**
  - SYSDBA가 없다. 설치 SQL은 `X$` 테이블 위 뷰를 만들지 않고, 필요한 `V_$` 뷰마다 `rdsadmin.rdsadmin_util.grant_sys_object`로 SELECT 권한을 준다. 뷰 허용 목록(C-298)은 그대로다.
  - 라이선스 포함(대개 SE2)이나 BYOL이어도 팩 객체를 쓰지 않는 설계가 그대로 맞는다. AWS Performance Insights는 쓰지 않는다.
  - 클러스터 엔드포인트가 없다. Multi-AZ 장애 조치 뒤에도 인스턴스 엔드포인트가 같으므로 엔터티는 그대로이고, 장애 조치는 CloudWatch 이벤트와 연결 끊김으로 남는다. 읽기 복제본은 각자 별도 대상이다.
  - TLS는 SSL 옵션(기본 포트 2484, RDS CA를 신뢰 저장소로) 또는 Oracle 네이티브 네트워크 암호화다. 대상 TLS 모드에 둘 다 둔다.
  - 계정 제한 프로파일(`CPU_PER_CALL` 등)은 RDS에서도 만들 수 있다.
- **CloudWatch 수집(선택):** 호스트 지표(CPU·메모리·디스크 큐·저장 공간·IOPS)는 SQL로 읽을 수 없다.
  - 운영자가 대상에 AWS 리전과 읽기 전용 자격증명(IAM 키, 마스터 키 봉투 암호화)을 등록하면 `AWS/RDS` 지표를 범용 메트릭으로 1분마다 읽는다.
  - 운영자가 등록한 계정·리전만 호출한다(DSN-02-22). AWS SDK는 Apache-2.0(허용 목록)이다.
  - 이것이 있으면 관리형 DB 권장 사항 2종(디스크 큐 깊이·저장 공간 부족)도 켠다.
- **TLS:** RDS CA 번들을 대상에 올려 검증한다.

### 5.5 버전별 능력 표

요약이다. 전체 표는 구현 때 엔진별 README와 수집 상태 화면에 둔다.

| 항목 | PostgreSQL | MySQL | SQL Server | Oracle |
|---|---|---|---|---|
| 쿼리 지표 | 9.6+ (열 이름 13·17 변경, 런타임 확인) | 5.6+ (5.6·5.7은 백분위 없음, 8.0.3 미만은 샘플 텍스트 없음) | 2012+ | 11g+ |
| 활성 세션·차단 | 9.6+ (`query_id` 연결 14+) | 5.6+ (`data_locks` 8.0+, 5.6·5.7은 `innodb_lock_waits`) | 2012+ | 11g+ |
| 실행 계획 | 9.6+ (정규화 텍스트 직접 계획 `GENERIC_PLAN` 16+, 그 전은 샘플 텍스트 필요) | 5.6+ (JSON 계획, 샘플 텍스트 필요) | 2012+ (캐시 계획) | 11g+ (`V$SQL_PLAN`) |
| 서버 쪽 타임아웃 | 전 버전 | `max_execution_time` 5.7.8+ (5.6은 JDBC 타임아웃만) | 전 버전 | 프로파일, 전 버전 |
| 성능 상태 권한 | `pg_monitor` 10+ (9.6은 개별 권한) | 전 버전 | 2022는 `VIEW SERVER PERFORMANCE STATE` | 명시적 `V_$` |

PostgreSQL 세부(C-306, 전체 표·메트릭 대응표는 `server/src/main/java/io/argos/server/integrations/collectors/postgres/README.md`):

| 능력 | 9.6 | 10·11 | 12 | 13 | 14·15 | 16 | 17·18 |
|---|---|---|---|---|---|---|---|
| 모든 세션·문장 보기 | 설치 SQL의 SECURITY DEFINER 함수(`argos.pg_stat_activity()`, `argos.pg_stat_statements(boolean)`) | `pg_monitor` | = | = | = | = | = |
| 쿼리 지표 열 | `total_time`·블록·I/O 시간 | = | = | `total_exec_time`·WAL·계획 | + 최상위만·`pg_stat_statements_info`(재설정 시각·축출) | = | + `stats_since`(항목 시작) |
| 축출 감지 | 뷰가 `pg_stat_statements.max`의 95% 이상 6회 | = | = | = | `dealloc` 증가 6회 | = | = |
| 세션 ↔ 쿼리 연결(`sourceId`) | 없음 | 없음 | 없음 | 없음 | `query_id` | = | = |
| 계획 | 실행 중 문장(리터럴 포함)만 | = | = | = | = | + 정규화 텍스트 `GENERIC_PLAN` | = |
| EXPLAIN 역할의 표 읽기 | 스키마별 `GRANT SELECT` | = | = | = | `pg_read_all_data` | = | = |
| 체크포인트 지표 | `pg_stat_bgwriter` | = | = | = | = | = | `pg_stat_checkpointer`(17+) |
| WAL 지표 | LSN 위치(`pg_xlog_*`) | LSN 위치·WAL 파일 수 | = | = | `pg_stat_wal` | = | = |
| 슈퍼유저 전용 설정 보기 | 안 됨 | `pg_read_all_settings` | = | = | = | = | = |

- 항목: `pg_query_metrics`(10초)·`pg_activity`(10초, 하한 5초)·`pg_plans`(30초)·`pg_metrics`(15초, 하한 10초)·`pg_settings`(10분)·`pg_indexes`(1시간). 권한·설정이 모자라면 실패가 아니라 경고 + 이유 코드 + 고칠 SQL이다(`pg_stat_statements_missing`·`_not_loaded`·`_not_in_path`·`_untrusted`·`_evicting`, `pg_monitor_missing`, `pg_query_size_small`, `pg_explain_function_missing`·`_unsafe`).
- 대상 보호: 실행기 연결 하나(읽기 전용·문장 5초·잠금 100ms, 계정 역할 기본값으로도 같은 제한), 고정 SQL, 행·텍스트 상한, 대상 시간의 1%(5분에 3초)를 넘으면 주기를 최대 8배까지 늘리고 `collection_throttled`.
- EXPLAIN 함수(`argos.explain_statement(text)`, 소유자 `argos_explain` = 로그인 불가·읽기만): 렉서 수준으로 읽어 문장 둘 이상, 평범한 SELECT/WITH/VALUES가 아닌 것, `INSERT`·`UPDATE`·`DELETE`·`MERGE`·`INTO`, `pg_catalog` 밖 비확장 함수·연산자 이름, 그런 함수를 쓰는 뷰·행 보안 표, 사용자 정의 캐스트, `standard_conforming_strings` 꺼짐을 거부한다(`SQLSTATE P0001`, `argos: refused (<이유>)`, 문장은 메시지에 없음). 수집기는 슈퍼유저 소유·SECURITY DEFINER 아님·`search_path` 미고정·PUBLIC 실행 가능 함수를 부르지 않는다.
- 시험: 공식 이미지 9.6·12·14·16·17·18(다이제스트 고정, 기본 실행은 9.6·17·18, `-Pdbm.pg.versions=all`), Aurora·RDS는 `ARGOS_TEST_AURORA_PG_*`·`ARGOS_TEST_RDS_PG_*`(사람 확인).

SQL Server 세부(C-306, 전체 표는 `server/src/main/java/io/argos/server/integrations/collectors/sqlserver/README.md`):

| 능력 | 2012 | 2014 | 2016 | 2017·2019 | 2022·2025 |
|---|---|---|---|---|---|
| 서버 상태 권한 | `VIEW SERVER STATE` | = | = | = | `VIEW SERVER PERFORMANCE STATE`(이전 권한도 인정) |
| 모든 DB 접속 | DB마다 `CREATE USER` | `CONNECT ANY DATABASE` | = | = | = |
| 메모리 승인 열 | SP3 | SP2 | 있음 | = | = |
| 스필 열 | 없음 | 없음 | SP2 | 있음 | = |
| 가용성 그룹 지연 | 큐·속도 | = | + `secondary_lag_seconds` | = | = |
| 데드락 원천 | `argos_deadlocks`(설치 SQL 선택 단계) → `system_health` 링 버퍼 → 이벤트 파일 | = | = | = | = |

- 항목: `sqlserver_query_metrics`(60초, 하한 30초, 계획 캐시 `dm_exec_query_stats`, Query Store 안 씀)·`sqlserver_activity`(10초, 하한 5초)·`sqlserver_plans`(60초, 캐시 Showplan XML, 컴파일·실행 없음)·`sqlserver_deadlocks`(10분, `xml_deadlock_report`, 서버 XQuery가 분해)·`sqlserver_metrics`(15초)·`sqlserver_settings`(10분)·`sqlserver_indexes`(1시간, 누락 인덱스 제안은 사실 상위 8개).
- 열은 버전 번호가 아니라 카탈로그로 런타임 확인한다. 권한이 모자라면 경고 + 이유 코드 + 고칠 SQL(`sqlserver_server_state_missing`·`sqlserver_definition_missing`·`sqlserver_xe_session_missing`). 권한 없는 로그인에게 SQL Server는 오류 없이 자기 세션만 보여 주므로 프로브가 권한을 명시적으로 확인한다.
- 시험: Microsoft 이미지 2017·2019·2022·2025(다이제스트 고정, 기본 2022, `-Pdbm.mssql.versions=all`), 2012~2016·RDS는 `ARGOS_TEST_MSSQL_*`(사람 확인).

Oracle 세부(C-306, 전체 표는 `server/src/main/java/io/argos/server/integrations/collectors/oracle/README.md`):

| 능력 | 11.2 | 12.1 | 12.2 | 18·19 | 21·23ai |
|---|---|---|---|---|---|
| 컨테이너(`CON_ID`·`V$CONTAINERS`) | 없음 | 있음 | = | = | = |
| 파라미터 기본값(`DEFAULT_VALUE`) | 없음 | 없음 | 있음 | = | = |
| 공통 사용자 `C##`(루트에서 모든 PDB, `CONTAINER_DATA = ALL`) | 없음 | 있음 | = | = | = |
| 프로파일 제한 적용 | `RESOURCE_LIMIT = TRUE` 필요 | 기본 켜짐 | = | = | = |

- 항목: `oracle_query_metrics`(60초, `V$SQLSTATS`, 대기 클래스별 시간·파싱·IO 바이트 포함)·`oracle_activity`(10초, 자체 `V$SESSION` 표본, ASH 아님, 세션 id `SID,SERIAL#`)·`oracle_plans`(60초, `V$SQL_PLAN` 행 JSON, EXPLAIN 없음)·`oracle_metrics`(15초, 기본 뷰만, 메트릭 뷰·AWR 없음)·`oracle_settings`(10분)·`oracle_indexes`(1시간, `DBA_*` 없으면 `ALL_*`로 줄여 `oracle_index_scope_limited`, 사용 횟수 없음).
- 뷰 허용 목록(`OracleViews`, C-298): `V$` 16개·`DBA_` 5개·공개 뷰만, 하나씩 GRANT. 자체 운영 설치 SQL은 `SYS AS SYSDBA`로 실행한다(DBA의 `GRANT ANY OBJECT PRIVILEGE`는 SYS 객체에 닿지 않아 ORA-01031, 실서버 시험에서 확인). RDS는 `rdsadmin_util.grant_sys_object`. ASH·AWR(`DBA_HIST_*`)·SQL Monitor·메트릭 뷰·`DBMS_*`·`SELECT_CATALOG_ROLE` 금지. archTest(T-SEC-112a~c)가 `OracleSql`의 문장 전수를 허용 목록과 대조하고, 패키지의 다른 클래스가 Oracle SQL을 만들지 못하게 한다.
- Oracle 데드락은 추적 파일에만 남으므로 보고서 없이 `db_deadlocks`(`enqueue deadlocks`)만 센다.
- 시험: gvenzl 이미지 Free 23ai·XE 21·XE 18·XE 11(다이제스트 고정, 기본 23ai, `-Pdbm.oracle.versions=all`, ojdbc11은 개발 전용 드라이버 디렉터리), 19c·RDS는 `ARGOS_TEST_ORACLE_*`(사람 확인).
- 두 엔진 모두 문장 텍스트의 비밀번호(SQL Server `PASSWORD = '...'`·`SECRET`, Oracle `IDENTIFIED BY`)를 수집기에서 `****`로 바꾼 뒤 코어에 넘긴다(코어 마스킹 전 2차 방어).


MySQL 세부(C-306, 전체 표·메트릭 목록은 `server/src/main/java/io/argos/server/integrations/collectors/mysql/README.md`):

| 능력 | 5.6 | 5.7 | 8.0 | 8.4 LTS | 9.x | MariaDB 11.4(범위 밖) |
|---|---|---|---|---|---|---|
| 드라이버(Connector/J, 배포 안 함) | 8.0.x | 8.0.x | 9.x | = | = | 9.x |
| 계정 제한 | `GRANT USAGE ... WITH MAX_USER_CONNECTIONS 3` | `CREATE USER ... WITH MAX_USER_CONNECTIONS 3` | = (`caching_sha2_password`: TLS 필요) | = | = | = (`BINLOG MONITOR`·`REPLICA MONITOR`) |
| 세션 제한(실행기) | JDBC 타임아웃·잠금 타임아웃·읽기 전용 | + `max_execution_time` | = | = | = | `max_execution_time` 없음 |
| 쿼리 지표 텍스트 | 정규화 digest 텍스트 | = | 리터럴 있는 샘플 문장(8.0.3+), CPU 시간(8.0.28+) | = | = | digest 텍스트 |
| 행 잠금 차단자 | `INNODB_LOCK_WAITS` | = | `data_lock_waits` | = | = | `INNODB_LOCK_WAITS` |
| 메타데이터 잠금 차단자 | 없음 | 설치 SQL이 계기를 켬 | 기본 켜짐 | = | = | 5.7과 같음 |
| 활성 세션 | threads·현재 문장·대기(중첩 수준 없음, 스레드당 1행) | + 저장 프로그램의 바깥 문장 | + 실행 중 문장의 digest | = | = | 5.7과 같음 |
| 계획 | JSON(비용 없음), 세션별 최근 문장 | + `query_cost` | + 샘플 문장 계획 | = | = (절차가 JSON 형식 1을 요청, 9.x 기본은 2) | MariaDB JSON(모양 다름) |
| 데드락(`db_deadlocks`) | `lock_deadlocks` + `SHOW ENGINE INNODB STATUS`의 최근 데드락 시각 | = | `lock_deadlocks` | = | = | `Innodb_deadlocks` 상태 변수 |
| 설정 출처·재시작 대기 | 없음 | 없음 | `variables_info`·`persisted_variables` | = | = | 없음 |
| 복제 상태 | `SHOW SLAVE STATUS` | = | `SHOW REPLICA STATUS`(8.0.22+) | = | = | `SHOW REPLICA STATUS`(10.5.1+) |

- 항목: `mysql_query_metrics`(10초, digest 표, 첫 폴링은 전체·이후는 `LAST_SEEN`이 지난 폴링 뒤인 행만, DB 시계 기준 15초 여유)·`mysql_activity`(10초, 하한 5초)·`mysql_plans`(1분, 하한 30초)·`mysql_metrics`(15초, 하한 10초)·`mysql_settings`(10분)·`mysql_indexes`(1시간, 하한 5분). 권한·설정이 모자라면 경고 + 이유 코드 + 고칠 SQL(`mysql_performance_schema_off`·`mysql_consumer_disabled`·`mysql_process_missing`·`mysql_explain_procedure_missing`·`mysql_text_length_short`·`mysql_metadata_hidden`·`mysql_digest_table_full`). PROCESS가 없으면 MySQL은 오류 없이 남의 트랜잭션·잠금·InnoDB 지표를 숨기므로 프로브가 권한을 확인한다.
- digest 표가 가득 차면(NULL digest 행) 경고 `mysql_digest_table_full` + `truncated` + 그 행을 `QueryStatPoll.overflow`로 넘긴다(코어가 "기타" 행에 합침). `statsResetAt`은 서버 기동 시각(Argos 시계 − `Uptime`), `TRUNCATE`는 `FIRST_SEEN`이 새로워져 코어가 행 재생성으로 본다.
- EXPLAIN: 설치 SQL의 라우터 `argos.explain_statement(schema, statement)`(SQL SECURITY INVOKER) → 스키마별 `explain_statement`(DEFINER = 잠긴 `argos_explain`, 그 스키마 SELECT·SHOW VIEW만, RDS·Aurora는 마스터 사용자). SELECT 하나만, 세미콜론·주석(버전 주석 포함)·`INTO`·부작용 내장 함수·저장 함수·뷰(뷰는 정의자 권한으로 돌고 상수 조회 계획 때 함수가 평가될 수 있다)·16,384자 초과를 거부하고 메타데이터 잠금 1초로 계획만 만든다. `EXPLAIN FOR CONNECTION`은 쓰지 않는다(남의 연결은 PROCESS가 있어도 거부, 5.6은 문법 없음).
  - 뷰 거부의 실측 근거: 함수를 부르는 뷰를 정의자가 `EXPLAIN`하면 5.6·5.7·MariaDB 11.4에서 함수가 실제로 실행됐다(8.0·8.4·9.x는 실행 안 됨, `MysqlCollectorIT` `[mysql-sec]`).
  - MySQL 9.x의 `EXPLAIN FORMAT=JSON` 기본은 형식 2(`json_schema_version` 2.0, `query_block`·`cost_info` 없음)라 계획 화면이 읽지 못한다. 스키마 절차가 EXPLAIN 앞에서 `explain_json_format_version = 1`(8.3+)을 준비문으로 요청하고, 변수가 없는 서버(5.6~8.2)는 그 단계를 건너뛴다(오류 1193·1243 처리기). 그래서 8.0용으로 만든 절차도 9.x 업그레이드 뒤 형식 1을 낸다. MariaDB 절차에는 넣지 않는다.
- 데드락: 5.6·5.7의 `INNODB_METRICS` `lock_deadlocks`는 순환을 닫은(희생된) 트랜잭션 쪽 데드락을 세지 않는다(흔한 경우, 시험에서 확인). 그래서 5.6·5.7은 폴링마다 `lock_deadlocks` 증가분과, 그것이 0이어도 `SHOW ENGINE INNODB STATUS`의 "LATEST DETECTED DEADLOCK" 시각 줄이 바뀌었으면 1 중 큰 값을 Argos가 누적해 `db_deadlocks`로 낸다(한 폴링 안에 놓친 데드락이 여럿이면 1로 센다: 하한). 출력에서는 시각 줄만 읽고 나머지(트랜잭션의 문장)는 바로 버린다. MariaDB는 `INNODB_METRICS`에 `STATUS` 열이 없으므로 `Innodb_deadlocks`·`Innodb_history_list_length` 상태 변수를 쓴다(잠금 타임아웃 카운터는 없음). `mysql_innodb_deadlocks`는 서버 카운터 그대로다.
- 문장 텍스트의 비밀번호 리터럴(`IDENTIFIED BY`·`PASSWORD()`·`SET PASSWORD`·`MASTER_PASSWORD`·`SOURCE_PASSWORD`)은 수집기에서 `'****'`로 바꾼다(5.6·5.7·MariaDB는 P_S가 다시 쓰지 않을 수 있다). 비밀 같은 설정 변수는 값 없이 넘긴다.
- 시험: 공식 이미지 5.6·5.7·8.0·8.4·9.x와 MariaDB 11.4(다이제스트 고정, 기본 실행은 8.4·5.7, `-Pdbm.mysql.versions=all`), Connector/J는 개발 전용 드라이버 디렉터리. RDS·Aurora는 사람 확인.

시험 계획:
- 컨테이너로 띄울 수 있는 버전은 통합 시험으로 확인한다.
  - PostgreSQL 9.6·12·14·16·17·18
  - MySQL 5.6·5.7·8.0·8.4·9.x, MariaDB 11.4
  - SQL Server 2017·2019·2022·2025
  - Oracle XE 11g·18c·21c·Free 23ai
- 컨테이너가 없는 버전(SQL Server 2012~2016, Windows 전용)과 관리형 DB(Aurora·RDS)는 `ARGOS_TEST_<DB>_*` 환경변수로 실서버에서 확인한다. 사람이 확인하고, 결과는 공개 저장소가 아니라 운영 기록에 남긴다.

## 6. 개인정보

- 저장하는 SQL은 마스킹한 정규화 텍스트뿐이다. 샘플의 원문·바인드 값은 저장하지 않는다(`V$SQL_BIND_CAPTURE`, 엿본 바인드 읽기 금지).
- 실행 계획 안의 리터럴도 마스킹한다(SQL Server `ParameterCompiledValue`, Oracle 조건절, PG `Filter` 문자열). 데드락 보고서도 마스킹한 요약만 남긴다.
- 활성 세션의 DB 사용자 이름·클라이언트 주소·프로그램 이름은 02 분류표에 "운영 식별자"로 등록한다.
  - 클라이언트 주소는 앱 IP 수집 모드(F-S, 마스킹 기본)를 따른다.
  - 화면에는 텍스트로만 렌더하고 `title` 속성에 넣지 않는다.
- 쿼리 텍스트가 잘려 마스킹을 확신할 수 없으면 계획을 구하지 않고 "잘림"으로 표시한다(Datadog과 같다).

## 7. 알림 템플릿 (C-292의 범용 메트릭 모니터)

| 템플릿 | 조건(기본값) |
|---|---|
| 연결 한도 근접 | `*_connections_used / max` 15분 평균 > 0.9(경고 0.8) |
| 복제 지연 | 엔진별 지연 > 60초 5분 지속 |
| 복제 중단 | MySQL replica not running, PG WAL 수신 끊김 |
| 대기 쿼리 | `db_blocked_sessions` > 0 2분 지속(경고), > 10(위험) |
| 장기 실행 쿼리 | `db_longest_query_seconds` > 30초 |
| 트랜잭션 열린 채 대기 | `db_idle_in_transaction_max_seconds` > 300초 |
| 데드락 | 데드락 수 증가 > 0 |
| SQL Server DB 상태·AG | Datadog 6종과 같은 내용 |
| 관리형 DB 자원 | CloudWatch CPU > 90%·여유 메모리·저장 공간 부족 |
| 수집 상태 | `argos_integration_status` ≥ 2 |
| 계획 비용 변화 | 같은 쿼리 새 `plan_signature`의 비용이 이전 대비 2배 이상(이벤트 규칙) |

## 8. 화면 (데이터베이스 영역, C-293)

1. **DB 목록:** 엔진·상태·이름·주소, DB 부하(활성 세션), 평균 지연, 처리량, 차단 세션 비율, 연결 사용률, 수집 상태, 호출 서비스 수. 필터는 엔진·조직·태그·호출 서비스이고, 정렬과 대기 묶음 미니 막대를 둔다. 클러스터는 묶어서 펼친다.
2. **DB 상세:** 머리(이름·엔진·버전·주소·상태·태그·관계·클러스터 소속과 역할)와 다음 탭으로 구성한다.
   - 개요: 부하(대기 묶음 누적)·연결·처리량·지연 차트(관리형은 CloudWatch CPU·메모리 포함)
   - 상위 쿼리(SQL Server 저장 프로시저 묶음)
   - 활성 세션(잠금 사슬 트리, 세션 id, 지금 실행 중인 문장·대기·경과)
   - 차단 요약
   - 대기 이벤트
   - 메트릭(엔진별 묶음)
   - 계획
   - 데드락(SQL Server)
   - 호출 서비스
   - 설정(기본값과 다른 값·변경 이력)
   - 권장 사항
   - 수집 상태(항목별 능력·고칠 SQL)
3. **쿼리 상세:** 정규화 SQL, 이 쿼리 대 나머지, 지표 차트(호출·지연·행·엔진별), 계획 목록(계획별 비용·샘플 수·처음과 마지막 관측, 노드 표·트리), 이 쿼리의 샘플(대기·경과·사용자), 이 쿼리를 부르는 서비스(APM 연결).
4. **샘플 상세:** 소스·호스트·클라이언트, 이 샘플을 표시한 실행·지연 차트, 계획(비용·노드 표).
5. 시간 범위는 전역 시간이다. 활성 세션 탭은 "지금"(10초 갱신)과 과거 시점(스냅숏 선택)을 오간다.

## 9. 시험과 완료 조건 (C-294)

- 실제 DB 컨테이너 통합 시험을 쓴다(Testcontainers, 이미지 다이제스트 고정, mock 금지).
  - 5.5의 컨테이너 버전 목록. Oracle은 4 GiB라 nightly·수동
  - 컨테이너가 없는 버전과 관리형 DB는 `ARGOS_TEST_<DB>_*`로 실서버에서 사람이 확인한다
  - 테스트 전용 드라이버는 dev-only로 기록한다
  - 메모리 때문에 DB 컨테이너는 한 번에 하나(`db-it` 락)만 띄운다
- 작업량 생성기로 다음을 만들어 화면·API 값이 DB 자체 값과 같은지 단언한다:
  - 느린 쿼리
  - 잠금 차단과 사슬
  - 데드락
  - 트랜잭션 열린 채 대기
  - 계획 변경(인덱스 추가·삭제)
  - 대량 행
  - 같은 쿼리를 부르는 서비스 2개
- 안정성 시험:
  - 대상 다운·복구(백오프·상태)
  - 권한 회수 중 수집(축소 모드)
  - `pg_stat_statements_reset`·MySQL digest 가득 참·SQL Server 계획 캐시 비움
  - 24시간 soak(메모리·연결 누수 0, 대상 CPU 1% 미만 실측)
- APM 연결률 90% 이상(4장), 개인정보 시드(PII 센티널이 저장소·API·로그에 0, T-NFR-10c 확장).
- 패리티 표 v1 항목마다 e2e 1건 이상을 둔다(PostgreSQL 컨테이너를 e2e 스택에 추가).

## 10. 구현 단계 (2단계 레인 계획)

| 레인 | 범위 |
|---|---|
| DBM-CORE | 공유 정규화기 모듈 이전(에이전트 셰이딩·검사 포함), 서명 정규화와 APM 대응, 증가분 엔진, 저장 테이블(CH V007~, PG V032~)과 롤업, 계획 저장·서명, 파생 메트릭, DBM 조회 API, 알림 템플릿, CloudWatch 수집 |
| DBM-PG-MYSQL | 두 엔진 수집기(SPI 구현), 설치 SQL·능력 점검(Aurora·RDS 변형 포함), 계획 수집, 통합 시험 |
| DBM-MSSQL-ORACLE | 두 엔진 수집기, SQL Server 데드락 XE 읽기, Oracle 뷰 허용 목록 검사(RDS for Oracle 포함), 통합 시험 |
| DBM-UI | 8장 화면, APM 화면의 DB 연결, 설치 SQL 화면 |

1단계 레인(엔터티·범용 메트릭·통합 실행기)이 끝나 SPI와 `MetricSink`가 들어온 뒤 시작한다.
