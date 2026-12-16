# Argos 배포·운영 설계

| 항목 | 내용 |
|---|---|
| 문서 번호 | 17 |
| 문서 버전 | 0.1 (초안) |
| 작성일 | 2026-10-23 |
| 상태 | 설계 검토 중 |
| 만족시키는 요구 | N-11, N-12, N-16, N-17, N-18, N-19, N-20, N-21, N-22, F-S20, F-S23, S-07, S-08, O-A01, O-A06, O-A08, O-P01, O-R04, O-R12, SEC-07, SEC-09, SEC-26, SEC-47, SEC-52, SEC-55, SEC-74, SEC-75, SEC-76, SEC-84 |
| 의존 문서 | 02 아키텍처(§4.3·§8·DSN-02-19·22), 13 저장소(ClickHouse 설정·마이그레이션 러너), 12 서버(설정 트리·설정 토큰·자기 메트릭), 16 보안(마스터 키·TLS), 19 빌드·릴리스(아티팩트·서명) |
| 이 문서에 의존하는 문서 | 18 테스트(설치·업그레이드·에어갭 테스트), 04 작업 지시서, 사용자 문서(설치 가이드·운영 매뉴얼·런북) |

## 1. 범위와 설계 결정

이 문서는 Argos를 **설치하고, 설정하고, 올리고, 지키고, 고치는** 방법을 정한다. 설치 패키지의 내용물, 설정 체계, 자원 예산, 업그레이드·보존·백업 절차, 자기 모니터링, 런북이 범위다. 서버 내부 동작(12), 스키마·ClickHouse 서버 설정 값(13), 보안 구현(16), 빌드 산출물 생성(19)은 각 문서가 맡고 여기서는 **배치 위치와 운영 절차**만 정한다.

| ID | 결정 | 대안 | 선택 이유 | 영향 요구 |
|---|---|---|---|---|
| DSN-17-01 | 공식 설치 형태는 **Docker Compose**와 **tar + systemd** 둘. 에어갭 번들은 두 형태의 오프라인 변형이다 | Compose만 / Helm 우선 | 폐쇄망 VM이 주 환경. 컨테이너 금지 조직이 있다. Helm은 1.x | N-11, N-12 |
| DSN-17-02 | tar 설치의 ClickHouse·PostgreSQL은 **OS 패키지**(공식 저장소, 에어갭은 번들 동봉 deb/rpm)로 설치하고 `install.sh`가 설정·바인딩·계정을 만든다. 운영자가 기존 DB를 쓰는 **외부 DB 모드**를 지원한다 | 번들 바이너리 직접 실행 | 보안 패치·서비스 관리를 OS 관행에 맡긴다. 단일 바이너리 번들은 업그레이드·권한 관리가 어렵다 | N-21, SEC-76 |
| DSN-17-03 | 모든 자격증명(PostgreSQL·ClickHouse 사용자, 마스터 키, 초기 관리자 비밀번호 파일)은 **설치 시 CSPRNG 생성**해 `.env`(Compose) 또는 `conf/secrets.env`(tar)에 0600으로 쓴다. 저장소·이미지에 기본값 리터럴 없음 | 기본 비밀번호 + 변경 안내 | SEC-74 | SEC-74 |
| DSN-17-04 | 호스트에 노출되는 포트는 **8080(UI/API)과 9100(gRPC)뿐**. ClickHouse(8123·9000)·PostgreSQL(5432)은 Compose 내부 네트워크 또는 `127.0.0.1`에만 바인딩 | DB 포트 노출 + 비밀번호 | SEC-75. 노출 포트 집합을 스모크 테스트가 단언한다 | SEC-75 |
| DSN-17-05 | 서버 설정은 Spring `application.yml`의 `argos.*` 트리 하나로 통일하고, 모든 키에 `ARGOS_*` 환경변수 매핑과 `_FILE` 접미사(비밀값 파일 참조)를 둔다 | 다중 설정 파일 | Compose·systemd·Helm에서 같은 키를 쓴다. 비밀값은 파일로만 | O-R03, SEC-52 |
| DSN-17-06 | 초기 관리자 생성은 **1회용 설정 토큰**(`conf/setup-token`, 0600, 30분)으로 보호하고, 무인 설치는 `ARGOS_ADMIN_PASSWORD_FILE`로 한다. 토큰·비밀번호를 환경변수 평문으로 받지 않는다 | 선착순 마법사 / 환경변수 비밀번호 | SEC-47 | SEC-47 |
| DSN-17-07 | S 토폴로지(16GB) 메모리 예산은 OS 2 / PostgreSQL 1.5 / argos-server 5(-Xmx4g + 오프힙 1) / ClickHouse 7.5GiB. 설치 스크립트가 RAM에 비례해 산출한다(§7) | 각 구성 요소 기본값 | ClickHouse 기본은 RAM 90%라 단일 노드에서 OOM-kill. N-18 | N-18 |
| DSN-17-08 | 업그레이드는 **서버 먼저**, 마이그레이션은 서버 기동 시 자동(PostgreSQL Flyway → ClickHouse 러너 → 앱 기동). 계획 정지 10분 이내. 롤백은 직전 마이너까지, 데이터 롤백은 하지 않는다(전진 전용 스키마) | 수동 마이그레이션 | N-11, N-22, O-R04 | N-22 |
| DSN-17-09 | 백업은 **PostgreSQL 필수(일 1회 덤프, 7일)**, ClickHouse는 **선택**(외부 대상 증분). 기본 설치는 ClickHouse 백업을 켜지 않고 "재구축 가능한 텔레메트리"로 문서화한다 | 전체 백업 필수 | 같은 디스크에 전체 백업을 둘 수 없다(용량). N-20 | N-20, SEC-84 |
| DSN-17-10 | 디스크 임계 동작은 서버가 수행한다: 80% 경고, 90% 비상 보존 단축(오래된 `profile_step` → `xlog` 파티션 DROP), 95% WAL만 기록. 운영 절차는 이 동작을 전제로 쓴다 | 운영자 수동 | 야간 디스크 풀로 수집이 멈추는 것을 막는다. F-S23 | F-S23 |
| DSN-17-11 | 에어갭 반입 검증은 **GPG 분리 서명 + SHA-256**으로 한다. cosign keyless는 온라인 환경 보조 수단. 공개키 지문은 번들·문서·저장소 세 곳에 게시한다 | cosign만 | 폐쇄망에서 Sigstore 인프라에 닿을 수 없다. O-R06·SEC-72 | SEC-72 |
| DSN-17-12 | 에이전트 설치는 "jar 1개 + yml 1개 + `-javaagent` 1줄"을 유지하고, 토큰은 `server.token-file`로 배포하는 것을 기본 패턴으로 문서화한다 | 환경변수 토큰 | 파일 권한으로 보호, 진단 번들 마스킹과 일관. SEC-06 | O-A08 |
| DSN-17-13 | 서버 자기 메트릭은 `/actuator/prometheus`를 **별도 관리 포트(기본 8081, 127.0.0.1 바인딩)**로 노출하고, 원격 스크랩은 베어러 토큰 + IP 허용 목록으로 연다. `health`는 상세 숨김 | 8080 공용 | SEC-55 | SEC-55 |
| DSN-17-14 | 운영 작업(보존 변경, 정리, 재구축·정합 검사·소급, 토큰·비밀값·TLS)은 `argos-admin` CLI(서버 jar의 서브커맨드)로 수행하고 읽기 전용(`version`·`retention show`)을 뺀 모두 감사 로그에 남긴다. 백업·복원은 스크립트(`backup.sh`·`restore.sh`, §4.4)가 수행하고 전용 감사 이벤트를 두지 않는다. 그 감사 근거는 스크립트가 부르는 `argos-admin secrets verify`의 `ADMIN_COMMAND_EXECUTED`(purpose=backup|restore)와 `migrate`·`consistency check` 행이다(복원 검증 행은 이름 교체가 성공할 때만 라이브에 남는다) | DB 직접 조작 | 절차를 코드로 고정, 감사 가능 | F-S22, SEC-80 |

## 2. 설치 형태 개요

### 2.1 비교

| 형태 | 대상 | 포함 | 외부 요구 | 설치 시간 목표 |
|---|---|---|---|---|
| Docker Compose | 평가, 소규모 운영, Docker 허용 조직 | argos-server 이미지, ClickHouse·PostgreSQL 공식 이미지(다이제스트 고정), `.env` 생성 스크립트 | Docker 24+, Compose v2 | 10분(N-11 30분 이내), 데모 프로파일 5분(N-16) |
| tar + systemd | 컨테이너 금지 조직, 베어메탈·VM 운영 | `argos-server.jar`, `bin/*.sh`, systemd 유닛, 설정 템플릿, ClickHouse·PostgreSQL 설정 조각 | JDK 21, ClickHouse·PostgreSQL OS 패키지(온라인) 또는 외부 DB | 30분 |
| 에어갭 번들 | 폐쇄망 | 위 두 형태 + 이미지 tar + DB deb/rpm + 체크섬·서명·공개키 지문 + 오프라인 문서 | USB·내부 저장소 반입 | 30분 + 반입 검증 |
| 데모 프로파일 | 첫 5분 | Compose + 데모 오버레이 `compose.demo.yaml`(샘플 앱 2개(에이전트 부착)·데모 DB·부하 생성기) | Docker(데모 메모리 최소 7,396MiB) | 60초 내 XLog 점 |

### 2.2 공통 구성도(S 토폴로지)

```
 운영자 브라우저 ──443(리버스 프록시, 권장)──▶ :8080 argos-server ◀──9100(TLS)── 계측 대상 JVM들
                                                   │  :8081 관리(127.0.0.1, Prometheus 스크랩)
                                                   ├── PostgreSQL :5432 (내부 네트워크 / 127.0.0.1)
                                                   └── ClickHouse  :8123/:9000 (내부 네트워크 / 127.0.0.1)
 디스크: data/wal(≤10GiB), data/artifacts(힙 덤프, ≤10GiB, 쓸 때만), ClickHouse 데이터(보존 공식), PostgreSQL, 로그, 백업(외부 대상 권장)
```

### 2.3 배포 산출물과 경로

| 산출물 | 생성(19 문서) | 설치 위치 |
|---|---|---|
| `argos-server-X.Y.Z.jar`(부트 jar) | `:server:bootJar` | tar: `/opt/argos/lib/`, 이미지: `/app/argos-server.jar` |
| `ghcr.io/<org>/argos-server:X.Y.Z` | jib multi-arch | Compose |
| `ghcr.io/<org>/argos-demo-app:X.Y.Z`, `argos-demo-load:X.Y.Z` | sample-apps jib | Compose 데모 오버레이(`compose.demo.yaml`, demo 프로필) |
| `argos-agent-X.Y.Z.jar` | `:agent:agent-dist` | 계측 대상 서버 임의 경로(권장 `/opt/argos-agent/`) |
| `argos-agent-X.Y.Z.tar.gz`(jar + `install.sh`·`argos-agent.yml.example`·`README`, `deploy/agent/`) | `:agent:agent-dist:agentTarball` | 서버 부트 jar·이미지 안(`argos/downloads/`), 서버가 `/downloads/argos-agent.tar.gz`로 무인증 제공(§6.2, ADR-0010 C-273) |
| `argos-X.Y.Z.tar.gz`(설치 번들: `argos-install.sh`·서버 이미지 tar.gz·에이전트 tarball·`deploy/`·`SHA256SUMS`) | `deploy/compose/offline-bundle.sh bundle` | 인터넷 있는 Argos 호스트(§3.11, ADR-0010 C-272) |
| `argos-server-X.Y.Z.tar.gz` | `:deploy:tarDist` | `/opt/argos/` |
| `argos-airgap-X.Y.Z-<arch>.tar` | `:deploy:airgapBundle` | 반입 후 임시 디렉터리 |

## 3. Docker Compose 설계

### 3.1 파일 목록 (`deploy/compose/`)

| 파일 | 내용 |
|---|---|
| `compose.yaml` | 기본 서비스 3개(server, clickhouse, postgres). 데모 서비스는 넣지 않는다. 서버 이미지는 `ARGOS_SERVER_IMAGE`(기본은 로컬 `jibDockerBuild` 태그, 릴리스 다이제스트 고정은 WO-44), ClickHouse·PostgreSQL 참조는 `deploy/clickhouse/image.properties`·`deploy/postgres/image.properties`의 사본(ADR-0010 C-171 (1)) |
| `compose.demo.yaml` | 데모 오버레이(§3.9): 서버 데모 모드·부트스트랩 앱 파일, 프로필 `demo`의 demo-db·sample-app-a·sample-app-b·load-generator. `argos-env-init.sh --demo`가 `.env`에 `COMPOSE_FILE`(이 파일 포함)·`COMPOSE_PROFILES=demo`를 써서 일반 `docker compose` 명령이 데모를 쓴다. 운영 설치에는 넣지 않는다 |
| `compose.unattended.yaml` | 무인 설치 오버레이(`ARGOS_ADMIN_PASSWORD_FILE`·`ARGOS_IP_MODE` 필수). `.env`의 `ARGOS_UNATTENDED=true`일 때 `argos-compose.sh`가 더한다 |
| `compose.mgmt.yaml` | 관리 포트 `127.0.0.1:8081` 게시 오버레이. `ARGOS_MGMT_EXPOSE=true`일 때만 더한다(§3.3, C-114) |
| `compose.chbackup.yaml` | ClickHouse 백업 대상 디렉터리(`ARGOS_CH_BACKUP_DIR`, 다른 디스크) 마운트 오버레이(§10, WO-43) |
| `compose.proxy.yaml` | 선택 오버레이: nginx 리버스 프록시(443, 사용자 인증서 `tls/proxy.*`, `ARGOS_PROXY=true`). 자동 인증서(ACME)는 인터넷이 필요해 이 버전에 없다 |
| `.env.example` | 모든 변수 이름과 설명, **값은 비움** |
| `argos-install.sh` | 한 명령 설치(§3.11, ADR-0010 C-272): 사전 조건·번들 체크섬·인증서 검사와 배치(`tls/server.*`·`tls/proxy.*`)·이미지 적재·env-init·`.env` 프록시 설정·up·smoke·다음 단계 안내. 재실행 안전 |
| `argos-env-init.sh` | `.env`·`secrets/` 생성(§3.7) |
| `argos-compose.sh` | `up`·`down`·`status`·`logs`·`token create`(C-173·C-199)·`files`·`backup`·`restore`·`diag`·`upgrade` 래퍼(권한·사전 검사 포함, 오버레이는 `.env` 스위치로 고름). `up`은 `up -d --wait` 뒤 활성 compose 파일의 모든 서비스가 실행 중(healthcheck가 있으면 healthy)인지 확인하고, 만들기만 되고 시작되지 않은 서비스(Compose 5.8에서 본 프록시)는 이름으로 한 번 더 시작한 뒤 그래도 아니면 종료 코드 1(ADR-0010 C-272 (1)). `backup`·`restore`·`diag`는 같은 디렉터리의 `backup.sh`·`restore.sh`·`diag-bundle.sh`를 부른다(WO-43). 미지 명령은 종료 코드 2 |
| `config/server/application-compose.yaml` | 컨테이너 전용 서버 설정 오버레이(호스트명·경로) |
| `../clickhouse/config.d/argos.xml`, `../clickhouse/users.d/argos.xml` | 13 문서가 정의한 서버·사용자 설정(`deploy/clickhouse/`, 복사하지 않고 **단일 파일**로 읽기 전용 마운트. 디렉터리째 마운트하면 이미지의 `docker_related_config.xml`이 가려져 127.0.0.1에만 리슨한다). RAM 값과 비밀번호 해시는 `from_env` 변수로 받는다: 메모리는 `.env`, 해시는 `secrets/clickhouse.env`(`env_file`, ADR-0010 C-171 (2)·C-195 (2)) |
| `config/postgres/argos-entrypoint.sh`, `config/postgres/init/10-argos-roles.sh` | entrypoint 래퍼가 비밀번호 파일과 `deploy/postgres/roles.sql`을 컨테이너 안 tmpfs에 준비하고, 첫 초기화의 init 셸이 부트스트랩 슈퍼유저 `postgres`로 소유자 `argos`·`argos_app`·`argos_audit`·`argos_backup`을 만든다(C-11, ADR-0010 C-171 (3)·C-195 (1)) |
| `config/clickhouse/backups.xml`, `config/proxy/nginx.conf` | 백업 디스크 선언(`compose.chbackup.yaml`), 프록시 설정(`compose.proxy.yaml`) |
| `config/demo/argos-agent.yml`, `config/demo/bootstrap-apps.yaml` | 데모 에이전트 설정(토큰 파일 참조), 데모 앱 2개의 부트스트랩 파일(`argos.bootstrap.apps-file`) |
| `smoke.sh` | 설치 후 검증: 포트 집합, `.env` 권한, health, 설정 토큰 접근 제어. `ARGOS_PROXY=true`면 프록시 컨테이너 실행·443 게시·443 HTTPS로 서버 도달(C-272 (1)) |
| `backup.sh`, `restore.sh`, `diag-bundle.sh`, `ops-report.sh`, `offline-bundle.sh` | 백업·복구(§10, WO-43), 진단 번들, 읽기 전용 일일 점검(WO-42), 설치 번들(`bundle`, §3.11)과 인터넷 없는 호스트용 이미지 번들(`save`·`load`) |

설치 가이드는 `docs/install/compose.md`(영어 원본)와 `docs/install/compose.ko.md`다(ADR-0010 C-171 (6)).

### 3.2 `compose.yaml` 스케치

구현이 정본이다(ADR-0010 C-171·C-195). 아래는 줄인 스케치이고 전체는 `deploy/compose/compose.yaml`·`compose.demo.yaml`이다.

```yaml
name: argos
services:
  server:
    image: ${ARGOS_SERVER_IMAGE:-argos-server:<버전>}   # 로컬 jibDockerBuild 태그. 릴리스는 다이제스트 고정(WO-44)
    restart: unless-stopped
    depends_on:
      postgres:    { condition: service_healthy }
      clickhouse:  { condition: service_healthy }
    ports:                                     # 호스트 쪽 게시 주소(C-113). 서버는 컨테이너 안 모든 인터페이스에서 듣는다
      - "${ARGOS_HTTP_BIND:-0.0.0.0}:8080:8080"
      - "${ARGOS_GRPC_BIND:-0.0.0.0}:9100:9100"
      # 8081(관리)은 compose.mgmt.yaml(ARGOS_MGMT_EXPOSE=true)일 때만 127.0.0.1:8081로 게시(C-114)
    environment:
      SPRING_CONFIG_ADDITIONAL_LOCATION: file:/conf/server/application-compose.yaml
      MANAGEMENT_SERVER_ADDRESS: 0.0.0.0       # 컨테이너 안. 베어러 토큰은 계속 필수
      ARGOS_WEB_PUBLIC_URL: ${ARGOS_WEB_PUBLIC_URL:-}          # env-init --public-url(C-197 (1))
      ARGOS_PG_URL: jdbc:postgresql://postgres:5432/argos
      ARGOS_PG_USER: argos_app                 # 런타임. Flyway는 소유자 argos(C-11)
      ARGOS_PG_PASSWORD_FILE: /run/secrets/pg_app_password
      ARGOS_PG_OWNER_USER: argos
      ARGOS_PG_OWNER_PASSWORD_FILE: /run/secrets/pg_owner_password
      ARGOS_CH_URL: http://clickhouse:8123
      ARGOS_CH_WRITER_PASSWORD_FILE: /run/secrets/ch_writer_password
      ARGOS_CH_READER_PASSWORD_FILE: /run/secrets/ch_reader_password
      ARGOS_CH_MIGRATOR_PASSWORD_FILE: /run/secrets/ch_migrator_password
      ARGOS_MASTER_KEY_FILE: /run/secrets/master_key
      ARGOS_METRICS_TOKEN_FILE: /run/secrets/metrics_token
      ARGOS_METRICS_ALLOW_CIDRS: ${ARGOS_METRICS_ALLOW_CIDRS:-127.0.0.1/32,::1/128,172.16.0.0/12,192.168.0.0/16}
      ARGOS_TLS_CERT_FILE: /conf/tls/server.crt # 없으면 기동 거부(평문은 데모 모드만)
      ARGOS_TLS_KEY_FILE: /conf/tls/server.key
      ARGOS_RETENTION_XLOG_DAYS: ${ARGOS_RETENTION_XLOG_DAYS:-30}   # 나머지 ARGOS_RETENTION_*도 같은 꼴
      ARGOS_SECURITY_COOKIE_SECURE: ${ARGOS_SECURITY_COOKIE_SECURE:-true}
      JAVA_TOOL_OPTIONS: ${ARGOS_SERVER_JAVA_OPTS:--Xms4096m -Xmx4096m}   # 힙만. 나머지 JVM 옵션은 이미지(§7.2)
      # 무인 설치의 ARGOS_ADMIN_PASSWORD_FILE·ARGOS_IP_MODE는 compose.unattended.yaml
    volumes:
      - argos-data:/data            # WAL, setup-token, JWT 키, 임시 파일(이미지에서 10001:10001 0700)
      - argos-logs:/logs
      - ./config/server:/conf/server:ro
      - ./tls/server.crt:/conf/tls/server.crt:ro   # 인증서·키 단일 파일만(CA 키는 들이지 않음, C-195 (3))
      - ./tls/server.key:/conf/tls/server.key:ro
    secrets: [pg_owner_password, pg_app_password, pg_audit_password, ch_writer_password, ch_reader_password, ch_migrator_password, master_key, metrics_token]
    read_only: true                            # C-195 (3)
    tmpfs: ["/tmp:size=16m,mode=0700,uid=10001,gid=10001"]
    cap_drop: [ALL]
    security_opt: ["no-new-privileges:true"]
    healthcheck:
      test: ["CMD", "wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8081/actuator/health"]
      interval: 10s
      timeout: 3s
      retries: 12
      start_period: ${ARGOS_START_PERIOD:-60s}
    networks: [front, back]
    mem_limit: ${ARGOS_SERVER_MEM:-5120m}      # env-init 산출(§7.3)

  clickhouse:
    image: clickhouse/clickhouse-server:<pinned LTS>@sha256:<digest>   # deploy/clickhouse/image.properties 사본
    restart: unless-stopped
    ulimits: { nofile: { soft: 262144, hard: 262144 } }
    environment:
      CLICKHOUSE_SKIP_USER_SETUP: "1"          # default 사용자 없음, users.d의 argos_writer·argos_reader·argos_migrator만
      ARGOS_CH_MAX_SERVER_MEMORY_USAGE: ${ARGOS_CH_MAX_SERVER_MEMORY_USAGE:-<바이트>}   # 0.9 × ARGOS_CH_MEM(C-198)
      ARGOS_CH_WRITER_MAX_MEMORY_USAGE: ${ARGOS_CH_WRITER_MAX_MEMORY_USAGE:-<바이트>}
      ARGOS_CH_READER_MAX_MEMORY_USAGE: ${ARGOS_CH_READER_MAX_MEMORY_USAGE:-<바이트>}
    env_file:
      - { path: ./secrets/clickhouse.env, required: false }   # ARGOS_CH_*_PASSWORD_SHA256(해시만, .env에는 없음, C-171 (2))
    volumes:
      - clickhouse-data:/var/lib/clickhouse
      - ../clickhouse/config.d/argos.xml:/etc/clickhouse-server/config.d/argos.xml:ro   # 단일 파일(C-195 (2))
      - ../clickhouse/users.d/argos.xml:/etc/clickhouse-server/users.d/argos.xml:ro
    healthcheck:
      test: ["CMD", "wget", "-q", "-O", "/dev/null", "http://127.0.0.1:8123/ping"]
      interval: 10s
      timeout: 3s
      retries: 12
      start_period: 30s
    networks: [back]                           # 호스트 포트 없음
    mem_limit: ${ARGOS_CH_MEM:-8152m}

  postgres:
    image: postgres:<pinned 16.x>@sha256:<digest>   # deploy/postgres/image.properties 사본
    restart: unless-stopped
    entrypoint: ["/bin/sh", "/argos/config/argos-entrypoint.sh"]   # 비밀번호·roles.sql을 tmpfs에 준비 → docker-entrypoint.sh(C-195 (1))
    command: ["postgres", "-c", "shared_buffers=${ARGOS_PG_SHARED_BUFFERS:-491MB}", "-c", "effective_cache_size=${ARGOS_PG_EFFECTIVE_CACHE_SIZE:-982MB}", "-c", "work_mem=16MB", "-c", "max_connections=100"]
    environment:
      POSTGRES_USER: postgres                  # 부트스트랩 슈퍼유저. init 셸이 소유자 argos와 argos_app·argos_audit·argos_backup을 만든다
      POSTGRES_DB: argos
      POSTGRES_PASSWORD_FILE: /run/secrets/pg_superuser_password
    volumes:
      - postgres-data:/var/lib/postgresql/data
      - ./config/postgres:/argos/config:ro      # argos-entrypoint.sh, init/10-argos-roles.sh
      - ../postgres/roles.sql:/argos/roles.sql:ro
    tmpfs: ["/run/argos-init:size=64k,mode=0700"]
    secrets: [pg_superuser_password, pg_owner_password, pg_app_password, pg_audit_password, pg_backup_password]
    healthcheck:
      test: ["CMD", "pg_isready", "-q", "-h", "127.0.0.1", "-U", "postgres", "-d", "argos"]
      interval: 10s
      timeout: 3s
      retries: 12
      start_period: 30s
    networks: [back]                           # 호스트 포트 없음
    mem_limit: ${ARGOS_PG_MEM:-1473m}

  # ---- demo 프로필: compose.yaml이 아니라 오버레이 compose.demo.yaml에 있다(§3.9) ----
  demo-db:                                     # 데모 앱 전용 PostgreSQL(Argos PostgreSQL과 분리)
    profiles: [demo]
    image: postgres:<pinned 16.x>@sha256:<digest>
    environment: { POSTGRES_USER: demo, POSTGRES_DB: demo, POSTGRES_PASSWORD_FILE: /run/secrets/demo_db_password }
    secrets: [demo_db_password]
    networks: [back]
    mem_limit: 256m
  sample-app-a:
    profiles: [demo]
    image: ${ARGOS_DEMO_APP_IMAGE:-argos-demo-app:<버전>}
    environment:
      ARGOS_CONFIG: /conf/demo/argos-agent.yml
      ARGOS_APP_NAME: order-api
      ARGOS_APP_ENV: demo
      ARGOS_SERVER_ADDRESS: server:9100
      ARGOS_SERVER_TLS: "false"                # 데모 전용. 서버는 ARGOS_DEMO_MODE에서만 allow-plaintext
      ARGOS_SERVER_TOKEN_FILE: /run/secrets/demo_order_api_token   # 10 §15 규칙의 이름(C-119 (5))
      DEMO_ROLE: order
      PEER_URL: http://sample-app-b:8080       # 분산 호출(S-05)
    depends_on: { server: { condition: service_healthy }, demo-db: { condition: service_healthy } }
    secrets: [demo_order_api_token, demo_db_password]
    networks: [back]
    mem_limit: 512m
  sample-app-b:                                # 같은 이미지, DEMO_ROLE=payment, ARGOS_APP_NAME=payment-api,
    profiles: [demo]                           # ARGOS_SERVER_TOKEN_FILE=/run/secrets/demo_payment_api_token
    image: ${ARGOS_DEMO_APP_IMAGE:-argos-demo-app:<버전>}
    networks: [back]
  load-generator:
    profiles: [demo]
    image: ${ARGOS_DEMO_LOAD_IMAGE:-argos-demo-load:<버전>}
    environment: { TARGET_URL: http://sample-app-a:8080, RATE: "50", MIX: demo }   # 느림·에러·N+1·분산·배치 포함
    depends_on: { sample-app-a: { condition: service_healthy }, sample-app-b: { condition: service_healthy } }
    networks: [back]

secrets:                                       # 모두 ./secrets/<이름> 파일(0600)
  pg_superuser_password: { file: ./secrets/pg_superuser_password }
  pg_owner_password:     { file: ./secrets/pg_owner_password }
  pg_app_password:       { file: ./secrets/pg_app_password }
  pg_audit_password:     { file: ./secrets/pg_audit_password }
  pg_backup_password:    { file: ./secrets/pg_backup_password }
  ch_writer_password:    { file: ./secrets/ch_writer_password }
  ch_reader_password:    { file: ./secrets/ch_reader_password }
  ch_migrator_password:  { file: ./secrets/ch_migrator_password }
  master_key:            { file: ./secrets/master_key }
  metrics_token:         { file: ./secrets/metrics_token }
  # admin_password는 compose.unattended.yaml, demo_*는 compose.demo.yaml

volumes: { argos-data: {}, argos-logs: {}, clickhouse-data: {}, postgres-data: {} }
networks:
  front: {}
  back:  { internal: true }                   # 외부 egress 차단(알림 채널은 server가 front로 나간다)
```

규칙

- `server`만 `front`·`back` 양쪽, DB·데모 앱은 `back`(internal)만. 알림 채널(SMTP·Slack·웹훅)은 `server`가 `front`로 나간다.
- 데모 프로파일의 에이전트 토큰은 `argos-env-init.sh --demo`가 앱마다 하나씩(`secrets/demo_order_api_token`·`demo_payment_api_token`) 생성하고, 서버가 기동마다 부트스트랩 앱 파일(`argos.bootstrap.apps-file`, YAML `apps[].name/env/token-file`, 멱등)로 `demo` 환경 앱 2개와 함께 등록한다.
- 데모 모드(`ARGOS_DEMO_MODE=true`)에서만 `collector.allow-plaintext=true`이며 UI 상단에 데모 배너를 표시한다. 운영 설치 스크립트는 이 변수를 쓰지 않는다.

### 3.3 네트워크·포트 정책

| 포트 | 서비스 | 노출 | 바인드 변수 | 비고 |
|---|---|---|---|---|
| 8080 | UI/API | 호스트 | `ARGOS_HTTP_BIND`(기본 0.0.0.0) | 리버스 프록시 뒤면 127.0.0.1 권장(`ARGOS_PROXY=true`면 필수) |
| 9100 | gRPC(TLS) | 호스트 | `ARGOS_GRPC_BIND` | 에이전트 접속 |
| 8081 | 관리(health·prometheus·info) | 기본 비노출 | `ARGOS_MGMT_EXPOSE=true`면 `compose.mgmt.yaml`이 `127.0.0.1:8081`로만 게시 | 서버는 컨테이너 안 `0.0.0.0:8081`에서 듣는다(`MANAGEMENT_SERVER_ADDRESS`). 스크랩은 베어러 토큰(`secrets/metrics_token`) 필수이고 클라이언트는 `ARGOS_METRICS_ALLOW_CIDRS`(기본 루프백 + Docker 브리지 대역) 안이어야 한다. Prometheus 사이드카(`front`) 또는 호스트 스크랩(ADR-0010 C-114·C-115 (b)) |
| 8123, 9000 | ClickHouse | 비노출 | - | `back` 내부만 |
| 5432 | PostgreSQL | 비노출 | - | `back` 내부만 |

`ARGOS_HTTP_BIND`·`ARGOS_GRPC_BIND`는 Compose의 **호스트 쪽 게시 주소**(`ports:` 보간)이고 서버는 읽지 않는다. 컨테이너 안 리슨 주소는 정식 키(`server.address`, `argos.collector.bind`, 기본 모든 인터페이스)다(ADR-0010 C-113). 비컨테이너 설치의 관리 포트는 127.0.0.1 그대로다.

`smoke.sh`는 `docker compose ps --format json`과 `ss -ltn`으로 호스트 리슨 포트 집합이 `{8080, 9100}`(관리 노출 시 `+ 127.0.0.1:8081`)과 같음을 단언한다(SEC-75).

### 3.4 볼륨

| 볼륨 | 내용 | 백업 | 권한 |
|---|---|---|---|
| `argos-data` | `wal/`(≤10GiB), `artifacts/`(암호화한 힙 덤프, ≤ `argos.artifacts.max-total-bytes` 10GiB, 7일, C-282 (3)), `setup-token`, JWT 서명 키, `tmp/`, `spool/`(1.x) | WAL은 백업 대상 아님(재접속 시 에이전트가 재전송). `artifacts/`도 백업 대상 아님(7일 진단 파일, 데이터 키는 PG `heap_dumps.key_enc`에 있어 PG 백업만으로는 파일을 되살리지 못한다) | 0700, uid 10001(argos) |
| `argos-logs` | 서버 로그 JSON Lines, 로테이션 100MB×10 | 선택 | 0700 |
| `clickhouse-data` | 데이터·메타 | 선택(§10) | 컨테이너 기본 |
| `postgres-data` | 메타데이터 | **필수**(§10) | 컨테이너 기본 |
| `./secrets/` | 비밀값 파일 | 운영자 보관(복구에 필요, 특히 `master_key`) | 디렉터리 0700, 파일 0600 |
| `./tls/` | 서버 인증서·키·CA. 컨테이너에는 `server.crt`·`server.key` 단일 파일만 `/conf/tls`로 들어간다(C-195 (3)) | 운영자 보관 | 0600 |

### 3.5 healthcheck·기동 순서

`postgres`·`clickhouse` healthy → `server` 기동(마이그레이션 → 리스너) → `server` healthy(start_period 60초, 마이그레이션 긴 경우 `ARGOS_START_PERIOD`로 연장) → demo 앱 → load-generator. 서버 `/actuator/health`는 상세 숨김(`show-details: never`)이며 liveness/readiness 그룹을 분리한다(readiness는 기동 순서(마이그레이션·WAL 복구) 완료, PG 런타임 풀 응답(`db`), ClickHouse reader `SELECT 1` 2초 안 응답(`clickhouse`), WAL → ClickHouse 적재 디스패처가 실패로 멈추지 않음(`ingest`, 12 §3.9, ADR-0010 C-159 (4)). liveness는 DB와 무관하다).

### 3.6 이미지 고정·multi-arch

- 모든 이미지 참조는 `태그@sha256:다이제스트`. 릴리스 워크플로(19 문서)가 `compose.yaml`의 다이제스트를 갱신해 릴리스 자산에 포함한다.
- `argos-server`·데모 이미지는 `linux/amd64`·`linux/arm64` 매니페스트 리스트. ClickHouse·PostgreSQL 공식 이미지도 양쪽 지원(다이제스트는 매니페스트 리스트 다이제스트).
- 베이스 이미지: 서버는 Eclipse Temurin 21 JRE(distroless 계열은 진단 도구 부재로 1.0 제외), 비루트 uid 10001.

### 3.7 `.env`·비밀값 생성 스크립트 (`argos-env-init.sh`)

| 단계 | 동작 | 실패 시 |
|---|---|---|
| 1 | 사전 검사: Docker Engine 24+(rootful. rootless Docker와 SELinux `:z` 재라벨은 0.x 미지원, ADR-0010 C-196 (2)), Compose v2.24+, `openssl` 또는 `/dev/urandom`, SHA-256 도구, 디스크 여유(권장 100GB, 최소 20GB), RAM. Linux Docker Engine에서는 root(sudo)로 실행한다(비밀값 파일을 uid 10001 0600으로 넘김) | 종료 코드 2, 부족 항목 출력 |
| 2 | RAM 측정 → `ARGOS_SERVER_MEM`·`ARGOS_CH_MEM`·`ARGOS_PG_MEM`·`ARGOS_SERVER_JAVA_OPTS`(힙만)·ClickHouse 메모리 바이트·PostgreSQL `shared_buffers` 산출(§7.3) | 하한으로도 0.9 × RAM을 넘으면 종료 코드 2 |
| 3 | `secrets/` 0700 생성, 파일마다 0600. `pg_superuser_password`·`pg_owner_password`·`pg_app_password`·`pg_audit_password`·`pg_backup_password`·`ch_writer_password`·`ch_reader_password`·`ch_migrator_password`·`metrics_token`: 32바이트 CSPRNG base64url. `master_key`: 32바이트 hex(AES-256). `admin_password`: `--unattended`일 때만 24자 생성, 아니면 생성하지 않음(설정 토큰 마법사). `--demo`일 때 `demo_order_api_token`·`demo_payment_api_token`(`argos_` + 32바이트 base64url)·`demo_db_password`(ADR-0010 C-195 (3)) | 기존 파일이 있으면 덮어쓰지 않음(`--force` 필요, 이 프로젝트의 Docker 볼륨이 있으면 `--force`도 거부) |
| 4 | ClickHouse `users.d/argos.xml`의 `from_env`용 해시 파일 하나 `secrets/clickhouse.env`(0600, `ARGOS_CH_{WRITER,READER,MIGRATOR}_PASSWORD_SHA256`) 생성. 매번 다시 쓴다(ADR-0010 C-171 (2)·C-195 (2)) | - |
| 5 | `.env` 생성(0600): 서버 이미지, 바인드, 공개 URL(`--public-url` → `ARGOS_WEB_PUBLIC_URL`, §6.4), 메모리, 오버레이 스위치(`ARGOS_UNATTENDED`·`ARGOS_MGMT_EXPOSE` 등), 데모 플래그. 비밀값은 `.env`에 쓰지 않는다(파일 참조만) | - |
| 6 | 금지 목록 검사: 생성·입력된 비밀번호가 `changeme`·`password`·`argos`·`admin`·`postgres`·`clickhouse`·`123456`·`qwerty`·`default`(17과 서버 목록의 합집합, 대소문자·앞뒤 공백 무시)이거나 **12자 미만**이면 거부(서버 CredentialPolicy·`roles.sql`과 같은 길이, 서버도 기동 시 같은 검사, SEC-74, ADR-0010 C-196 (1)). 단계 3 전에 검사한다 | 종료 코드 3 |
| 7 | 요약 출력: 다음 명령(`./argos-compose.sh up`), 설정 토큰 확인 방법(서버 데이터 디렉터리의 setup-token 파일, 설치 가이드), 보관해야 할 파일(`secrets/`, `tls/`). 평문 http 공개 URL의 호스트가 localhost·127.0.0.1이 아니면 Secure 쿠키 때문에 다른 컴퓨터에서 로그인이 안 된다는 경고와 선택지를 출력한다(ADR-0010 C-197 (2)) | - |

### 3.8 환경변수 목록

| 변수 | 기본 | 설명 |
|---|---|---|
| `ARGOS_VERSION` | 릴리스 버전 | 설치 버전(서버 이미지 태그) |
| `ARGOS_SERVER_IMAGE` | 로컬 `argos-server:<버전>` | 서버 이미지 참조(릴리스는 `태그@sha256`, C-171 (1)) |
| `ARGOS_HTTP_BIND`, `ARGOS_GRPC_BIND` | `0.0.0.0` | Compose 호스트 쪽 게시 주소. 서버는 읽지 않는다(C-113) |
| `ARGOS_MGMT_EXPOSE` | `false` | `true`면 `compose.mgmt.yaml`로 `127.0.0.1:8081` 게시(C-114) |
| `ARGOS_WEB_PUBLIC_URL` | `http://<호스트명>:8080` | 브라우저 주소. 딥링크·쿠키·CSRF Origin 검사(env-init `--public-url`, C-197 (1)) |
| `ARGOS_SERVER_MEM`, `ARGOS_CH_MEM`, `ARGOS_PG_MEM` | 산출 | 컨테이너 메모리 상한 |
| `ARGOS_SERVER_JAVA_OPTS` | `-Xms4096m -Xmx4096m`(산출) | `JAVA_TOOL_OPTIONS`로 넘기는 힙. 나머지 JVM 옵션은 이미지에 있다(§7.2) |
| `ARGOS_DEMO_MODE` | `false` | 데모 배너·평문 gRPC 기본값. `argos-env-init.sh --demo`만 `true`로 쓴다. 데모 앱 등록은 `ARGOS_BOOTSTRAP_APPS_FILE`(§3.9) |
| `ARGOS_START_PERIOD` | `60s` | 서버 healthcheck 유예 |
| `ARGOS_LOG_LEVEL` | `INFO` | 서버 로그 레벨 |
| `ARGOS_TZ_DISPLAY` | `UTC` | 알림 메시지 표시 시간대(저장은 항상 UTC) |
| `ARGOS_RETENTION_*` | 13 문서 기본 | `XLOG_DAYS=30`, `PROFILE_DAYS=7`, `RAW_STAT_DAYS=14`, `METRIC_DAYS=14`, `ROLLUP_1M_DAYS=90`, `ROLLUP_1H_DAYS=365`, `LOGS_DAYS=7`(1~90, C-280) |
| `ARGOS_IP_MODE` | 설정 토큰 마법사에서 선택 | 무인 설치 시 `masked|full|off` 필수(SEC-31) |
| `ARGOS_BOOTSTRAP_APPS_FILE` | 없음 | 무인 설치 시 사전 등록할 앱·토큰 파일(12 문서 형식) |

### 3.9 데모 프로파일

- 데모는 `compose.yaml`의 프로필이 아니라 오버레이 `compose.demo.yaml`이다. `argos-env-init.sh --demo`(무인 설치 + IP `masked` + 게시 주소 기본 `127.0.0.1`)가 `.env`에 `ARGOS_DEMO_MODE=true`·`COMPOSE_FILE`(`compose.yaml:compose.unattended.yaml:compose.demo.yaml`)·`COMPOSE_PROFILES=demo`를 쓰고, 데모 앱 토큰 2개와 데모 DB 비밀번호를 `secrets/`(0600)에 만든다. 데모 앱은 Argos PostgreSQL이 아닌 별도 `demo-db`(PostgreSQL)를 쓴다. 메모리 계획은 데모 서비스 예약 1,536MiB를 먼저 빼고(최소 7,396MiB), healthcheck 간격 3초는 데모 오버레이에서만 쓴다.
- `docker compose --profile demo up -d` → 이미지 다운로드 제외 60초 내 XLog에 점이 흐른다(N-16). 부하 생성기는 50 TPS 기본, 믹스는 정상 70% / 느림(300ms~3초) 10% / 에러(5xx·예외) 5% / N+1(SQL 20개) 5% / 분산 호출(order → payment) 10%, 그리고 샘플 앱의 `@Scheduled` 배치가 2분마다 실행된다(S-01·S-03·S-05·S-09 재현).
- 샘플 앱 이미지는 `sample-apps/shop-boot3` + 에이전트 jar 동봉(`-javaagent:/opt/argos-agent/argos-agent.jar`). 데모 에이전트 설정은 `capture.sql-parameters: masked`, IP `masked` 등 **운영 기본값과 동일**해 데모가 곧 기본 설정 시연이 된다.
- 서버는 데모 모드에서 평문 gRPC 기본값만 공급하고(운영 Compose에는 평문이 없음을 시험으로 보장) 기동마다 WARN을 남긴다. `demo` 환경의 앱 2개와 토큰은 부트스트랩 앱 파일로, 권장 알림 규칙과 함께 등록된다. UI는 공개 `/setup/status`의 `demo_mode`로 "DEMO MODE: plaintext gRPC enabled, sample traffic" 배너를 띄운다(셸 main 첫 요소 sticky, 로그인·설정 화면 상단, 키오스크 제외. 15 §3).
- 데모 종료: `docker compose --profile demo down -v`.

### 3.10 리버스 프록시(443) 가이드 개요

`compose.proxy.yaml`은 nginx 예시 하나를 제공한다(운영자 인증서, Caddy 자동 인증서는 인터넷 전제라 넣지 않음, §16 #7). 요구: TLS 종단, `X-Forwarded-Proto` 전달(쿠키 `Secure` 판단), WebSocket 업그레이드 통과(`/ws`), 요청 본문 상한 10MB, 타임아웃 65초 이상(WS keepalive), 보안 헤더는 서버가 붙이므로 프록시는 중복 추가하지 않는다. gRPC(9100)는 프록시를 거치지 않고 서버가 직접 TLS 종단한다(HTTP/2 프록시 설정 오류를 피한다).

### 3.11 한 명령 설치(`argos-install.sh`)와 설치 번들 (ADR-0010 C-272)

첫 사내 설치(2026-12-03, Rocky Linux 10.3·Docker 29.10·Compose 5.8)에서 운영자가 인증서 변환·권한·`.env` 수정·프록시 기동 확인을 손으로 했고, `up` 뒤 프록시가 `Created`로 남았는데 smoke가 통과했다. 이를 한 명령과 하나의 아카이브로 줄인다.

- 번들: `offline-bundle.sh bundle`이 `argos-<버전>.tar.gz` 하나를 만든다. 풀면 `argos-<버전>/` 아래 `argos-install.sh`(맨 위), `argos-server-image.tar.gz`(`docker save` + gzip), `argos-agent-<버전>.tar.gz`, `host-agent/`(호스트 에이전트 수집기 패키지 4종: HEAD의 `deploy/host-agent/install.sh`가 고정한 otelcol-contrib rpm·tar.gz × amd64·arm64, 빌드 머신이 받거나 `--host-agent-packages DIR`에서 복사하고 고정 SHA-256과 다르면 종료 1, `--no-host-agent-packages`면 뺌. ADR-0011 C-346), `deploy/`(HEAD의 `git archive`, 로컬 변경은 경고), `README`, `SHA256SUMS`. `argos-install.sh`는 ③ 다음에 패키지를 `deploy/compose/downloads/host-agent/`(root, 0755·0644)에 두고, `compose.yaml`이 그곳을 서버의 `/opt/argos/downloads/host-agent`에 읽기 전용으로 붙여(`ARGOS_DOWNLOADS_HOST_AGENT_DIR`, 없으면 빈 디렉터리) 명령 한 줄 호스트 설치가 GitHub 없이 패키지를 받는다(`save`·`load`도 같음). ClickHouse·PostgreSQL·nginx 이미지는 넣지 않는다(인터넷 있는 호스트가 Docker Hub에서 받음, 인터넷 없는 호스트는 기존 `save`·`load`). GNU tar면 소유자를 0으로 저장한다(root가 풀 때 빌드 사용자 uid가 남지 않게).
- 흐름: `tar xzf argos-<v>.tar.gz && cd argos-<v> && sudo ./argos-install.sh --domain <이름> --cert <전체 체인> --key <키> [--chain <중간 CA>] [--tz Asia/Seoul] [--image-tar <파일>]`, 평가용 `--self-signed-tls`. 단계: ① 사전 조건(root·Docker 24+·Compose 2.24+·openssl·curl, 번들이면 `sha256sum -c`: 불일치는 새 설치든 설치된 호스트든 종료 1·무변경(ADR-0011 C-339 (6), 이전에는 설치된 호스트에서 경고만). `.env`·`compose.override.yaml`은 `SHA256SUMS` 밖이라 로컬 설정은 거기 둔다. 아카이브 자체는 빌드가 출력한 SHA-256과 먼저 비교한다) ② 인증서 검사(아무것도 쓰기 전): SAN이 도메인을 덮음(와일드카드는 RFC 6125대로 라벨 하나), 키·인증서 공개키 일치, 첫 인증서가 CA가 아님(단일 자체 서명은 예외), 만료면 종료 2·30일 안이면 경고, 인증서 하나뿐이면 Java 에이전트용 중간 CA 경고, 체인 순서 경고, 암호화된 키는 종료 2, PEM 키(PKCS#1·SEC1·PKCS#8)는 PKCS#8로 변환, 기존 `tls/` 파일과 다르면 `--force` 없이 종료 2(있으면 `*.bak-<시각>` 보관) ③ 이미지 적재(`--image-tar` 또는 스크립트 옆 `argos-server-image.tar.gz`. 설치된 호스트에서 `.env`와 다른 이미지면 바꾸지 않고 `argos-compose.sh upgrade --image`를 안내) ④ `argos-env-init.sh --public-url https://<도메인> --http-bind 127.0.0.1`(기존 `.env`·비밀값 유지), `.env`의 `ARGOS_WEB_PUBLIC_URL`·`ARGOS_HTTP_BIND=127.0.0.1`·`ARGOS_PROXY=true`·`ARGOS_TZ_DISPLAY`를 제자리 갱신 ⑤ `tls/server.crt`(체인)·`tls/server.key`(PKCS#8 0600 uid 10001)·`tls/proxy.crt`·`tls/proxy.key`(0600 root, nginx 마스터가 읽음), 같은 인증서 ⑥ 기존 설치에 프록시를 처음 켜면 `down`(볼륨 유지) 뒤(§3.10의 front 고정 서브넷 재생성) `argos-compose.sh up` ⑦ `smoke.sh` → 다음 단계 출력(설정 URL, 설정 토큰을 보는 명령, `token create`, 에이전트 `wget`·`install.sh` 명령). 비밀값은 출력하지 않는다.
- 종료 코드: 0 설치 완료(smoke 통과), 1 단계 실패(고친 뒤 같은 명령 재실행), 2 사용법·사전 조건(무변경). 재실행은 멱등: 비밀값·`tls/`·`.env` 불변, 데이터 삭제 없음, 스택을 다시 올린다. 옵션 없이 재실행하면 `.env`의 https 공개 URL에서 도메인을 읽는다.
- 저장소에서는 `deploy/compose/argos-install.sh`로도 같게 쓴다(스크립트 디렉터리가 곧 설치 디렉터리).

### 3.12 호스트 에이전트 설치 (ADR-0011 C-336, docs/27 §3.3)

- 대상: Rocky·RHEL·Alma 8·9, Amazon Linux 2023(EC2 포함, rpm), Ubuntu 22.04·24.04·Debian 12(tar.gz), Amazon Linux 2(systemd 219: 능력 없는 호환 유닛, C-344 (3)). 서버 호스트가 아니라 감시 대상 호스트마다 설치한다.
- 구성: 업스트림 OpenTelemetry Collector contrib(고정 버전·SHA-256) + Argos 설정 + systemd 유닛 `argos-host-agent.service`(`MemoryMax=256M`). 파일·옵션·종료 코드는 `deploy/host-agent/README.md`, 운영자 문서는 `docs/install/host-agent.ko.md`.
- 토큰 운영(ADR-0011 C-339·C-341 (1)): **신뢰 경계는 토큰**이다. 같은 토큰을 가진 호스트는 그 토큰의 다른 호스트 이름으로 보고할 수 있으므로 팀·환경마다 토큰을 따로 발급하고, 발급할 때 팀을 고르면 그 토큰의 호스트가 팀을 받아 호스트 다운 장애가 그 팀으로 간다. 호스트는 처음 보고한 토큰에 묶인다. 토큰 교체는 새 토큰 발급 → 관리 API로 호스트를 새 토큰에 다시 묶기(`POST /api/v1/admin/host-agents/{entityId}/rebind`) → 호스트에 새 토큰 설치 → 옛 토큰 폐기(사이의 짧은 보고 거부는 정상). 만료 기본 365일, 무기한은 명시 선택, 만료는 기존 토큰 만료 게이지·템플릿 `cert_token_expiry`로 알린다. `--process`는 유닛에 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`를 주므로(다른 프로세스 메모리·모든 파일 읽기 가능) 설치 스크립트가 경고 1줄을 내고, 필요할 때만 쓴다.
- 흐름: 관리 화면에서 호스트 토큰(`argos_h_`, 한 번만 표시)을 발급 → 호스트에서 `sudo sh install.sh --server <argos>:9100 --token-file <f> [--ca-file <pem>] [--process <이름>]... [--nginx-status-url http://127.0.0.1:<port>/<path>] [--log <glob>[=<source>]]... [--nginx-access-log <path>]... [--nginx-error-log <path>]... [--journald[=<unit>,...]] --package <rpm|tar.gz>`(폐쇄망·사내 번들 기본) 또는 `--download`(고정 URL·해시만) → 서버 호스트 화면에 보고가 뜬다. 제거 `--uninstall`(상태 디렉터리도 지움).
- 로그(ADR-0011 C-340, docs/27 §3.3.10): 로그 옵션은 설치 뒤 새 줄만 보낸다. 오프셋과 디스크 전송 큐(최대 1 GiB)는 `/var/lib/argos-host-agent`(systemd `StateDirectory`, 0700)라 Argos 서버가 멈춰도 그 사이 줄은 큐에 쌓였다가 재개 뒤 보내진다. 큐가 차면 수집기가 파일 읽기를 멈추므로(버리지 않음), 그 사이 logrotate가 아직 읽지 않은 파일을 지우면 그만큼 잃는다(오래 멈출 서버라면 logrotate 보관 수를 늘린다). 파일 옵션은 유닛에 `CAP_DAC_READ_SEARCH`(모든 파일 읽기 가능, 설치 스크립트 경고 1줄), `--journald`는 `systemd-journal` 보조 그룹을 준다. 호스트 디스크는 큐 1 GiB를 더 잡는다. nginx는 `log_format`에 `rt=$request_time ua="$upstream_addr" us="$upstream_status" urt="$upstream_response_time"`를 더하면 업스트림 속성과 지연 지표가 채워진다(`deploy/host-agent/README.md`).
- **한 번 설치하고 서버에서 바꾼다**(ADR-0011 C-342, docs/27 §3.3.11·§3.3.13): `--api-url https://<argos>`를 주면 원격 모드. 호스트에는 수집 옵션 없이 설치하고, 무엇을 모을지는 관리 > 통합 > 호스트 에이전트의 수집 프로필(호스트 지정 → 토큰 기본 → Default)에서 고친다. 타이머 `argos-host-agent-sync.timer`(60초)가 에이전트 사용자로 프로필을 가져와 검사·렌더·`validate`·교체·`SIGHUP`·상태 확인을 하고 결과(`applied`·`rejected`와 사유)를 서버에 보고한다. 호스트 root가 정하는 로컬 정책(`/etc/argos-host-agent/policy`, `--allow-log-root`·`--allow-log-pattern`·`--deny-remote`)이 서버가 켤 수 있는 범위를 막는다. 운영 확인: `systemctl status argos-host-agent-sync.timer`, `journalctl -u argos-host-agent-sync`, 즉시 확인 `systemctl start argos-host-agent-sync.service`. 프록시는 `systemctl edit argos-host-agent-sync.service`의 `Environment=https_proxy=...`. 수집기 자기 지표 포트는 127.0.0.1:8888(상태 확인과 `self` 파이프라인), 호스트에서 이미 쓰이면 `--telemetry-port <port>`(설치 전용, 정책 `telemetry_port`). `install.sh`는 그 포트와 켠 사용자 지표 포트(4317·4318·StatsD)를 다른 프로세스가 듣고 있으면 아무것도 바꾸기 전에 포트와 할 일을 말하고 멈추고, 동기화는 그런 프로필을 적용 전에 거부하고 1분마다 다시 확인한다(docs/27 §3.3.13 (11)).
- **업그레이드**(C-344 (1)): 서버는 호스트를 업그레이드하지 않는다. 호스트 목록의 "outdated" 표시를 보고 새 `deploy/host-agent` 디렉터리와 패키지를 반입해 `sudo sh install.sh --upgrade --package <f>`(토큰·정책·설치 정보·설정 유지). 원격 모드는 다음 동기화가 새 템플릿으로 다시 렌더한다.
- 사내 번들(`offline-bundle.sh`)에 호스트 에이전트 패키지를 넣는 것은 다음 번들 작업에서 정한다(지금은 `--package`로 따로 반입).

## 4. tar + systemd 설치

### 4.1 레이아웃

```
/opt/argos/
  bin/      argos-server.sh  argos-admin  install.sh  upgrade.sh  backup.sh  restore.sh  diag-bundle.sh  verify-release.sh  env-init.sh
  conf/     application.yml  secrets.env(0600)  setup-token(0600, 생성 시)  master.key(0600)  tls/{server.crt,server.key,ca.crt}
            clickhouse/{config.d,users.d}  postgres/argos.conf.d  argos-server.service
  lib/      argos-server-X.Y.Z.jar  (심볼릭 링크 argos-server.jar → 현재 버전)
  logs/     server/  (JSON Lines, 로테이션 100MB×10)   admin/
  data/     wal/  spool/  setup-token
  licenses/ LICENSE  NOTICE  THIRD-PARTY-NOTICES  argos-deps.txt  sbom/
  releases/ X.Y.Z/ (이전 버전 jar·conf 백업, 롤백용 2세대 보관)
```

소유자 `argos:argos`(시스템 계정, 로그인 불가). `conf/`·`data/` 0700, 비밀값 파일 0600. 로그는 `logs/` 외에 `journald`로도 나간다(systemd `StandardOutput=journal`).

### 4.2 systemd 유닛

```ini
# /etc/systemd/system/argos-server.service
[Unit]
Description=Argos APM server
After=network-online.target postgresql.service clickhouse-server.service
Wants=network-online.target
Requires=postgresql.service clickhouse-server.service     # 외부 DB 모드에서는 install.sh가 이 줄을 제거

[Service]
Type=simple
User=argos
Group=argos
EnvironmentFile=/opt/argos/conf/secrets.env
Environment=ARGOS_HOME=/opt/argos
ExecStartPre=/opt/argos/bin/argos-server.sh preflight       # 포트·권한·디스크·DB 연결 검사(§4.3 단계 9)
ExecStart=/opt/argos/bin/argos-server.sh run
ExecStop=/bin/kill -TERM $MAINPID
TimeoutStopSec=90                                            # WAL 플러시·세션 종료 통지
Restart=on-failure
RestartSec=5
LimitNOFILE=65536
NoNewPrivileges=true
ProtectSystem=strict
ReadWritePaths=/opt/argos/data /opt/argos/logs
PrivateTmp=true

[Install]
WantedBy=multi-user.target
```

`argos-server.sh`는 `conf/application.yml`과 `secrets.env`를 읽고 JVM 옵션(§7.2)을 조립해 `java -jar lib/argos-server.jar`를 실행한다. `--version`, `preflight`, `run`, `admin <subcommand>` 서브커맨드.

### 4.3 `install.sh` 단계

| # | 단계 | 동작 | 실패 시 |
|---|---|---|---|
| 1 | 사전 요구 | root 또는 sudo, OS(RHEL·Rocky 8+/Ubuntu 20.04+), JDK 21(`java -version`), 디스크(권장 500GB, 최소 50GB), RAM(권장 16GB, 최소 8GB), 포트 8080·9100 미사용, `systemctl` | 종료 2, 부족 항목 표 출력. `--skip-checks`로 경고만 |
| 2 | 모드 선택 | `--mode bundled`(기본: ClickHouse·PostgreSQL을 OS 패키지로 설치) / `--mode external`(기존 DB 주소·계정 입력) / `--mode airgap`(번들 디렉터리에서 deb/rpm 설치) | - |
| 3 | 계정·디렉터리 | `argos` 시스템 계정, §4.1 레이아웃, 권한 | - |
| 4 | DB 설치(bundled·airgap) | ClickHouse: 공식 저장소 또는 번들 deb/rpm → `config.d/argos.xml`(13 문서, `listen_host` 127.0.0.1, RAM 산출값 치환)·`users.d/argos.xml`(default 비활성, `argos_writer`·`argos_reader`) 배치 → 서비스 enable. PostgreSQL 15/16: 저장소 또는 번들 → `listen_addresses='127.0.0.1'`, `shared_buffers`·`work_mem` → 서비스 enable → DB `argos`·사용자 `argos`(마이그레이션용)·`argos_app`(런타임, DDL 불가, SEC-76) 생성 | 종료 4, 수행한 단계 기록 |
| 5 | 비밀값 | `env-init.sh`(§3.7와 동일 로직)가 `conf/secrets.env`·`conf/master.key`·ClickHouse 비밀번호 적용 | 기존 파일 보존 |
| 6 | 설정 | `conf/application.yml` 템플릿 렌더(DB URL·바인드·보존·TLS 경로·IP 모드). TLS 인증서가 없으면 자체 서명 1년짜리를 생성하되 **경고**와 함께 교체 절차 안내(에이전트는 `ca-file`로 신뢰) | - |
| 7 | 서비스 설치 | 유닛 복사, `daemon-reload`, `enable` | - |
| 8 | 마이그레이션 | `argos-admin migrate`(PostgreSQL Flyway → ClickHouse 러너). 소요 시간 출력 | 종료 5, 로그 경로 |
| 9 | preflight·기동 | `argos-server.sh preflight`(DB 연결, 포트, 권한, 디스크, 금지 비밀번호) → `systemctl start argos-server` → health 대기(최대 120초) | 종료 6, `journalctl -u argos-server` 안내 |
| 10 | 부트스트랩 | 무인(`--admin-password-file`, `--ip-mode`)이면 관리자 생성·IP 모드 저장. 아니면 `conf/setup-token` 경로와 "30분 내 http://<host>:8080/setup 에서 입력" 안내 | - |
| 11 | 검증·요약 | `smoke`(포트 집합 `{8080, 9100}` + 127.0.0.1 DB 포트, 파일 권한, health), 보관할 파일(`conf/secrets.env`, `conf/master.key`, `conf/tls/`), 다음 단계(에이전트 설치 안내 URL) | 종료 7 |

### 4.4 운영 스크립트 사양

Compose 설치는 같은 사양을 `deploy/compose/`의 `backup.sh`·`restore.sh`·`diag-bundle.sh`와 `argos-compose.sh backup|restore|diag|upgrade`로 구현한다(POSIX sh, 절차 `docs/ops/backup-restore.md`). tar 설치의 `bin/` 스크립트와, Compose 경로에 없는 upgrade ⑧단계(설정 템플릿 diff)·`diag --include-config`는 WO-76(tar + systemd)에서 만든다.

| 스크립트 | 입력 | 동작 | 출력·종료 코드 |
|---|---|---|---|
| `upgrade.sh <tar.gz>` (Compose: `argos-compose.sh upgrade --image <ref> [--yes]`, `upgrade --rollback`) | 새 릴리스 tar(Compose는 이미지 참조), `--yes` | ① `verify-release.sh`(tar) ② 호환 범위 검사(현재 X.Y → 새 X'.Y': 지원 중 마이너에서만, 다운그레이드·메이저 건너뛰기 거부) ③ 접속 에이전트 버전 분포 조회 → 새 서버 호환 범위 밖 에이전트 수 경고 ④ PostgreSQL 덤프(백업 §10, `--label pre-upgrade-<from>-<to>`) ⑤ `releases/<old>/`에 jar·conf 보관(Compose는 `upgrade-state.json`과 `.env`의 `ARGOS_SERVER_IMAGE`) ⑥ `systemctl stop` ⑦ jar 교체·링크 ⑧ 설정 템플릿 diff 표시(새 키 추가만 자동, 변경은 수동. tar만) ⑨ `migrate` ⑩ `start` + health ⑪ 어제(UTC) `consistency check`(오늘은 진행 중인 날이라 판정 불가) ⑫ 실패 시 롤백 안내 | 단계별 로그, 소요 시간(목표 10분). 0 성공(이미 같은 버전 포함), 2 다운그레이드·메이저 건너뛰기·사전 조건 미충족(무변경), 1 백업 실패(무변경), 8 서버를 멈추거나 교체한 뒤 실패(롤백 필요) |
| `backup.sh [--clickhouse]` | 대상 디렉터리(Compose `ARGOS_BACKUP_DIR`, 기본 `./backups`, 0700. tar `/var/backups/argos`. 외부 마운트 권장), `--encrypt age:<recipient>|gpg:<key id>`, `--keep-days N`, `--label L`, `--json` | PostgreSQL `pg_dump -Fc --schema=argos`(`argos_backup`) + `manifest.json`(서버 이미지·버전, Flyway 버전, 마스터 키 kid, 파일별 SHA-256, CH 백업 이름)을 세트 디렉터리 `argos-backup-<UTC>[-L]`(0700, 파일 0600)에 → 선택 암호화(`age` 우선, GPG 대안. 호스트에 이미 설치된 도구만 쓰고 내려받지 않으며, 없으면 종료 2. 평문 사본을 남기지 않음) → 보존 기간(기본 7일, `ARGOS_BACKUP_KEEP_DAYS`) 초과 세트 삭제. 남은 CH 증분 백업이 기대는 세트는 지우지 않아 세트가 최대 약 2주 남을 수 있다. `--clickhouse`면 13 문서의 `BACKUP ... TO Disk('backups')` 증분을 `ARGOS_CH_BACKUP_DIR`(`compose.chbackup.yaml`, 다른 디스크의 외부 마운트 디렉터리만)로. 같은 디스크면 거부. 일정은 문서화한 호스트 cron(cron 컨테이너 없음) | 세트 경로·크기·체크섬. 0 완료, 1 실패(새 세트를 남기지 않음, 같은 디스크 대상 포함), 2 사전 조건·사용법 오류 |
| `restore.sh <세트 디렉터리>` | 세트 디렉터리, `--clickhouse`, `--master-key <file>`(세트에 맞는 키가 `secrets/master_key`가 아닐 때, 이전 키는 `master_key.pre-restore-<time>` 0600으로 보관), `--decrypt-identity <file>`(age), `--yes` | ① manifest·파일별 SHA-256·복호화·마스터 키 kid를 manifest와 사전 비교(어떤 docker 호출보다 먼저. 하나라도 틀리면 무변경) ② 서버 정지 ③ 스테이징 DB `argos_restore`에 복원 ④ `argos-admin secrets verify`로 저장된 비밀값 복호화 확인 ⑤ 원자적 이름 교체(이 전까지 라이브 DB 불변. 틀린 키면 상태·감사 행·서버·키 파일 불변, 스테이징 잔여 없음) ⑥ (선택) ClickHouse `DROP` + `RESTORE` ⑦ ID 시퀀스 보정: CH 1h 롤업의 최대 app/instance id를 `argos_reader`로 읽어 시퀀스가 그 id를 다시 줄 때만 `setval`(읽기 실패는 WARN. 원본 보존이 1h 롤업 보존보다 길면 원본에만 있는 id는 고려되지 않는다, 기본값에서는 해당 없음. 서버도 기동 때 같은 규칙으로 확인) ⑧ `migrate`(복원본이 구버전이면 전진) ⑨ 기동 ⑩ 백업 이후 날의 정합 검사(경고만) | 0 복원(시점 불일치는 WARN), 1 실패(메시지가 무엇이 바뀌었는지 말함), 2 사전 조건·사용법 오류(무변경) |
| `diag-bundle.sh` (Compose: `argos-compose.sh diag [--since 24h] [--out dir]`) | `--since 24h`, `--include-config`(tar, WO-76) | 서버 로그(기간), `journalctl`, `application.yml`(비밀값 참조만), 유효 설정 덤프(`argos-admin config effective`, 비밀값 마스킹), 버전·`/actuator/info`, 자기 메트릭 스냅샷, `system.parts`·디스크·메모리, 접속 에이전트 요약, 마이그레이션 이력. Compose는 서버 컨테이너의 `argos-admin bundle` + `compose ps`·이미지 다이제스트·마스킹한 `.env`·CH/PG 로그. **토큰·비밀번호·마스터 키·채널 URL은 `****`로 마스킹**(SEC-06·26) | `argos-diag-<host>-<ts>.tar.gz`(Compose `argos-diag-compose-<host>-<UTC>.tar.gz`, 0600) |
| `verify-release.sh [--offline] [--key <asc>] [--fingerprint <FPR>] [--repo <owner/name>] [<version>] <dir>` | 릴리스 자산 디렉터리, 공개키(기본 `<dir>/ARGOS-RELEASE-KEY.asc`, 없으면 저장소 `keys/ARGOS-RELEASE-KEY.asc`), 기대 지문(기본은 스크립트 상수 = `keys/ARGOS-RELEASE-KEY.fingerprint`·`SECURITY.md`. 조직 키가 생기기 전에는 자리표시라 `--fingerprint` 필수) | `SHA256SUMS` 검증 → 임시 GNUPGHOME에 공개키 가져와 지문 대조 → `SHA256SUMS.asc`·각 `<asset>.asc` GPG 서명 검증 → (온라인, `--offline`이 아닐 때) `cosign verify-blob`(`<asset>.sigstore.json` 번들)·이미지 `cosign verify`·`gh attestation verify`, 도구가 없으면 SKIPPED → 결과 표 | 0(전부 통과, SKIPPED·WARN 허용)/1(검사 실패)/2(사용법) |
| `argos-admin` | 서브커맨드 | `migrate`, `config effective [--changed]|check`, `retention show|apply`, `rollup rebuild --date [--table]`, `consistency check --date [--rebuild]`, `apdex reapply --app [--service] --from --to`, `cleanup instances|dictionary|commands`, `token create`(= `issue`)`|revoke|rotate`, `setup-token regenerate`, `secrets rekey`(정식 명령. `master-key rotate --new-key-file`은 별칭)`|verify`, `tls reload`, `bundle`, `version`(전체 사용법 `docs/ops/admin-cli.md`). 읽기 전용인 `version`·`retention show`를 뺀 모두 감사 로그(전용 이벤트가 없으면 `ADMIN_COMMAND_EXECUTED`, 재구축·정합·소급은 `ROLLUP_REBUILT`·`CONSISTENCY_CHECKED`·`APDEX_REAPPLIED`) | 표 출력, JSON(`--json`). 0 성공, 1 실패, 2 인자 오류, 4 한도(활성 토큰 5개) |

## 5. 에어갭 번들

### 5.1 내용물 (`argos-airgap-X.Y.Z-<amd64|arm64>.tar`)

| 경로 | 내용 |
|---|---|
| `images/*.tar` | `docker save`한 argos-server·demo-app·demo-load·clickhouse·postgres 이미지(다이제스트 포함) + `load-images.sh` |
| `compose/` | §3 파일 전체(이미지 참조는 로컬 로드 후 그대로 유효) |
| `tar/argos-server-X.Y.Z.tar.gz` | §4 설치 패키지 |
| `packages/<distro>/` | ClickHouse·PostgreSQL deb/rpm(지원 배포판별), 의존 패키지 목록 |
| `agent/argos-agent-X.Y.Z.jar`, `agent/argos-agent.yml.example` | 에이전트 |
| `docs/` | 설치·운영·에이전트 설정·호환성·런북·CHANGELOG·업그레이드 가이드(HTML·Markdown 오프라인) |
| `SHA256SUMS`, `SHA256SUMS.asc`, `ARGOS-RELEASE-KEY.asc`, `KEY-FINGERPRINT.txt` | 체크섬·GPG 분리 서명·공개키·지문 |
| `sbom/` | CycloneDX SBOM(서버·에이전트·UI) |
| `verify-release.sh` | §4.4 |

### 5.2 반입 검증 절차

1. 반입 PC(인터넷 가능)에서 번들 다운로드 → `verify-release.sh`로 체크섬·GPG 검증. 공개키 지문을 저장소 `SECURITY.md`·문서 사이트·릴리스 노트의 지문과 **육안 대조**(세 곳이 일치해야 한다).
2. 매체(USB·내부 저장소)로 반입 → 폐쇄망 서버에서 다시 `verify-release.sh`(공개키는 번들에 동봉, 지문은 1단계에서 확인한 값과 대조).
3. `load-images.sh`(Compose) 또는 `install.sh --mode airgap --bundle <dir>`(tar).
4. 설치 후 `smoke.sh`.

### 5.3 egress 0 자동 검증 (N-17, O-P01)

테스트 VM(18 문서)에서 수행한다.

- 네트워크: 기본 라우트 없음 + nftables `counter`로 아웃바운드 패킷 집계. 허용 목록은 테스트용 SMTP·웹훅 수신기(같은 네트워크)뿐.
- 절차: 설치 → 데모 트래픽 1시간 → 알림 1회 발화(허용된 웹훅으로) → UI 전 화면 순회(Playwright) → `tcpdump -i any -nn not (dst net <내부 대역>)` 캡처 파일과 nftables 카운터 확인.
- 판정: 허용 목록 외 목적지 패킷 0. UI 번들의 외부 리소스 요청 0(브라우저 네트워크 로그). DNS 질의 0(허용 목록 호스트는 `/etc/hosts`).

## 6. 설정 관리

### 6.1 서버 설정 트리 (`application.yml` `argos.*`)

키 체계의 기준은 **12 §10 설정 레퍼런스 트리**다(서버 `ArgosProperties`, ADR-0010 C-96). 12에 없던 키(PostgreSQL 소유자 계정, ClickHouse migrator 계정, 테이블 접두 등)도 같은 트리에 있다. 0.x에는 호환 약속이 없고 키 스냅샷(T-API-009, `:server:contractTest`의 `ConfigKeySnapshotTest`·`ConfigEnvAliasSnapshotTest`)으로 고정한다. 여기서는 최상위 구조와 운영 관점 규칙만 정한다.

| 최상위 키 | 내용 | 환경변수 |
|---|---|---|
| `server.port`·`server.address`, `management.server.port` | HTTP 8080·리슨 주소(Spring 키), 관리 포트 8081(C-7) | Spring 규칙 |
| `argos.server` | 표시 시간대(`timezone`, 기본 UTC, C-115 (a)) | `ARGOS_TZ_DISPLAY` |
| `argos.collector` | gRPC 포트 9100·리슨 주소(`bind`)·TLS 인증서·키·리로드, `allow-plaintext`, 상한·쿼터(SEC-11~15)·세션·인증 실패 차단 | `ARGOS_TLS_CERT_FILE`·`ARGOS_TLS_KEY_FILE` 등 |
| `argos.wal`, `argos.writer` | WAL 경로·상한, ClickHouse 기록기 배치·dead letter | Spring 규칙 |
| `argos.clickhouse` | URL, DB 이름, writer·reader·migrator 자격증명(파일 참조), 테이블 접두(A-7) | `ARGOS_CH_*` |
| `argos.postgres` | URL, 런타임(`argos_app`)·소유자(`owner`) 자격증명, 풀 | `ARGOS_PG_*` |
| `argos.master-key-file`, `argos.jwt-key-file`, `argos.admin-*` | 마스터 키, JWT 서명 키, 무인 설치 관리자 | `ARGOS_MASTER_KEY_FILE`·`ARGOS_ADMIN_PASSWORD_FILE` 등 |
| `argos.web`, `argos.auth`, `argos.security`, `argos.ratelimit` | 공개 URL·CSP, 세션 수명·비밀번호 정책·잠금, 마스터 키 권한 검사·쿠키 Secure·키오스크, 레이트 리밋 | `ARGOS_WEB_PUBLIC_URL`·`ARGOS_SECURITY_COOKIE_SECURE` 등 |
| `argos.metrics` | 관리 포트 인증(베어러 토큰 파일·IP 허용 목록, bearer만, C-115 (c)) | `ARGOS_METRICS_TOKEN_FILE`·`ARGOS_METRICS_ALLOW_CIDRS` |
| `argos.alert` | 평가 주기, 채널 기본값(SMTP, 웹훅 allow-cidrs·allow-http), 권장 규칙 | Spring 규칙 |
| `argos.agent`, `argos.instance`, `argos.commands` | 자동 등록 정책(환경별), 인스턴스 보관, 명령 TTL·상한 | Spring 규칙 |
| `argos.host-agent` | 호스트 에이전트 OTLP 수신의 토큰별 상한(ADR-0011 C-339 (3), docs/27 3.3.9): `points-per-second`(토큰당 초당 점, 기본 20,000, 1분치 버킷), `new-hosts-per-minute`(60), `max-hosts-per-token`(1,000), `max-series-per-host`(호스트당 `host_`·`nginx_` 활성 시리즈, 500), `max-custom-series-per-host`(호스트당 로컬 사용자 지표 `custom_` 활성 시리즈, 1,000, 0~1,500, C-343 (3)). 호스트 로그(C-340, docs/27 3.3.10, 1분치 버킷): `log-lines-per-second`(토큰당 초당 줄, 20,000), `log-bytes-per-second`(토큰당 초당 바이트, 20MB), `log-lines-per-host-per-second`(5,000), `log-bytes-per-host-per-second`(5MB) | Spring 규칙 |
| `argos.retention` | xlog·profile·stat·metric·1m·1h 일수, PG `command-results`·`audit`·`alert-events`·`reports`(리포트 스냅숏 365일, C-275), ClickHouse `logs`(7일, C-280) | `ARGOS_RETENTION_*` |
| `argos.privacy` | IP 모드 기본(마법사가 저장), 삭제 API | `ARGOS_IP_MODE` |
| `argos.ops` | 디스크 임계(80/90/95), 정리 스케줄(사전·에러 그룹·리포트 `report-cleanup.cron`·`.enabled`), 정합 검사 시각 | Spring 규칙 |
| `argos.audit` | 감사 싱크, 폴백 파일 | Spring 규칙 |
| `argos.ui` | 로그 링크 템플릿, 기본 언어, 액티브 임계 | Spring 규칙 |
| `argos.demo`, `argos.bootstrap` | 데모 모드, 부트스트랩 앱 파일 | `ARGOS_DEMO_MODE`·`ARGOS_BOOTSTRAP_APPS_FILE` |
| `argos.testing` | 개발 빌드 전용 시험 키(릴리스 빌드 무시). 예: `metric-series-total`(범용 메트릭 저장 전체 활성 시리즈 상한을 줄임, 출처 몫도 같은 비율, C-339 (3)) | - |

규칙

- 환경변수 매핑은 Spring 관대한 바인딩(`argos.clickhouse.url` ↔ `ARGOS_CLICKHOUSE_URL`)을 쓰되, Compose·문서에서는 §3.8의 **짧은 별칭**(`ARGOS_CH_URL` 등)을 쓴다. 별칭은 서버의 환경변수 별칭 표(`EnvironmentAliases`)가 정식 키로 매핑하고(둘 다 공개 계약), Compose 전용 변수(`ARGOS_HTTP_BIND`·`ARGOS_GRPC_BIND`·`ARGOS_*_MEM` 등)는 서버가 읽지 않는다(C-96·C-113).
- 비밀값 키는 반드시 `*_FILE`(파일 경로) 또는 `${file:/path}` 참조를 지원하며, 평문 값이 설정에 있으면 기동 시 WARN(운영 설치에서는 `install.sh`가 절대 평문을 쓰지 않는다).
- 알 수 없는 `argos.*` 키는 WARN이지 실패가 아니다(O-R03). `argos-admin config check`가 키 유효성·폐기 키·값 범위를 검사해 표로 출력한다.
- 유효 설정과 출처는 `argos-admin config effective`와 UI 관리 화면에서 조회한다(비밀값 마스킹).

### 6.2 에이전트 설정 배포 패턴

```yaml
# /opt/argos-agent/argos-agent.yml  (권한 0640, 소유자 앱 실행 계정)
server:
  address: argos.internal:9100
  tls:
    ca-file: /opt/argos-agent/argos-ca.crt      # 자체 CA 또는 사내 CA
  token-file: /opt/argos-agent/token            # 0600. 토큰 원문은 관리 화면에서 1회 표시
app:
  name: order-api
  env: prod
  # version: 생략하면 매니페스트 Implementation-Version. 배포 파이프라인은 환경변수 ARGOS_APP_VERSION으로 준다
  #          (자리표시자는 server.token: ${ARGOS_TOKEN}만 지원, ADR-0010 C-119 (4))
remote-config:
  allow: [sampling.**, instrumentation.disabled, instrumentation.ignore-paths, log.level, enabled]   # 16 §5.5 glob(C-118 (1))
log:
  dir: /opt/argos-agent/logs                    # 0700, 10MB×5
```

- JVM 옵션 1줄: `-javaagent:/opt/argos-agent/argos-agent.jar=config=/opt/argos-agent/argos-agent.yml`. 문서는 Spring Boot `bootRun`, Dockerfile(`COPY argos-agent.jar`, `JAVA_TOOL_OPTIONS`), Tomcat `setenv.sh`, systemd `Environment=` 네 가지 스니펫을 제공한다(O-A08).
- 키 이름과 형식의 기준은 10 §15·`docs/agent-config.md`다(ADR-0010 C-119). 토큰 파일 환경변수는 `ARGOS_SERVER_TOKEN_FILE`(별칭 없음), 로컬 출처 우선순위는 env > 시스템 속성 > 파일, 원격 푸시는 `remote-config.allow`에 든 키에 한해 로컬 값을 이긴다(키를 고정하려면 allow에서 뺀다, C-118 (2)(3)).
- 배포 전 `java -jar argos-agent.jar --check --config argos-agent.yml`(F-A27). 변경 통제 절차는 01 문서 9.5.
- 다수 서버 배포는 조직의 형상 관리 도구(Ansible 등) 몫이며, Argos는 설정 파일·토큰 파일 두 개와 권한만 요구한다. Kubernetes init-container 패턴은 1.x.
- 내려받기·설치·업그레이드(ADR-0010 C-273): 서버가 자기 빌드의 에이전트를 로그인 없이 제공한다. `/downloads/argos-agent.tar.gz`(`argos-agent/` 아래 `argos-agent-<버전>.jar`·`install.sh`·`argos-agent.yml.example`·`README`, `application/gzip`)와 `/downloads/argos-agent.jar`(같은 jar, `application/java-archive`). tarball은 `:agent:agent-dist:agentTarball`이 만들고 서버 `bootJar`·이미지·통합 시험 클래스패스에 `argos/downloads/`로 들어가므로 에이전트 버전 = 서버 버전이다(클래스만으로 띄운 서버는 404 `not_found`). 응답은 `Content-Disposition: attachment`, 길이, SHA-256 `ETag`(`If-None-Match` 304), `Cache-Control: no-cache`(같은 URL이 서버 업그레이드 뒤 새 버전), `X-Argos-Agent-Version`, 동시 8건 초과는 429 `rate_limited`(`Retry-After`). `/downloads` 아래 다른 경로는 404(UI 라우트 아님). **내려받은 파일은 확인한다**(ADR-0011 C-339 (7)): 서버는 두 파일의 SHA-256을 `GET /about`의 `agent_download`(`version`·`tarball_sha256`·`jar_sha256`, 로그인 필요)로 밝히고, 관리 > 애플리케이션의 설치 안내가 그 값을 넣은 명령(`wget` → `echo '<tarball SHA-256>  argos-agent.tar.gz' | sha256sum -c -` → `tar xzf` → `install.sh … --jar-sha256 <jar SHA-256>`)을 만든다. `install.sh --jar-sha256`은 jar의 SHA-256이 다르면 아무것도 바꾸지 않고 종료 1. 문서·설치 출력에 평문 HTTP(`http://<서버>:8080`) 내려받기 안내는 없고, UI가 평문 HTTP로 열렸으면 설치 안내가 경고한다(로그인 없는 내려받기 경로는 HTTPS 프록시 뒤에서만).
- `install.sh`(POSIX sh, Linux, root): `sudo ./argos-agent/install.sh --app <앱> --user <앱 실행 계정> --server <호스트>:9100 [--env prod] [--dir /opt/argos-agent] [--ca-file <PEM>] [--token-file <파일>]`. 토큰은 숨김 프롬프트나 표준 입력(인자로는 받지 않음)으로 받아 `token` 0600·앱 계정 소유로 쓴다. 디렉터리 0750·`logs/` 0700·`argos-agent.yml` 0640(없을 때만, 2칸 들여쓰기), 앱 계정으로 `java -jar argos-agent.jar --check` 실행·표시, `-javaagent` 한 줄과 Jenkinsfile·`java -jar`·Tomcat `setenv.sh`·systemd 위치를 출력. 종료 코드 0·1(단계 실패 또는 check FAIL, 파일은 설치됨)·2(무변경).
- 명령 한 줄 설치(ADR-0011 C-346, `docs/27` 3.3.14): 관리 화면이 만든 등록 코드로 `curl -fsSL https://<Argos>/install/java.sh | sudo sh -s -- --url https://<Argos> --code <코드> --user <앱 실행 계정>`(호스트 에이전트는 `/install/host.sh`, `--user` 없음). 부트스트랩(`deploy/agent/enroll.sh`·`deploy/host-agent/enroll.sh`)이 코드를 토큰으로 바꾸고 tarball SHA-256을 확인한 뒤 위 `install.sh`를 부른다. 코드는 짧게 살고(기본 24시간·50회), 토큰은 명령·셸 기록·출력에 나오지 않는다. 설치된 디렉터리·호스트에서 같은 명령은 코드를 쓰지 않는 업그레이드. 번들 설치는 수집기 패키지를 `deploy/compose/downloads/host-agent`에 두어 서버가 준다(§3.11·`docs/install/compose.md`). 가이드 `docs/install/agent.md` "One-command installation", `deploy/host-agent/README.md`.
- 업그레이드 배치: jar는 `<dir>/versions/<버전>/argos-agent.jar`, `<dir>/argos-agent.jar`는 그쪽 심볼릭 링크이고 새 링크의 rename으로 원자적으로 바꾼다. 실행 중 JVM이 연 jar는 덮어쓰거나 지우지 않는다(제자리 덮어쓰기는 JVM을 죽일 수 있다). 새 tarball로 옵션 없이 재실행하면 yml·토큰을 두고 업그레이드, 최근 3개와 실행 중 JVM이 쓰는 버전을 남긴다(같은 버전의 다른 jar는 `<버전>-<sha256 앞 8자>`). `--rollback`은 활성 버전 직전에 설치한 버전으로, `--status`는 활성·설치 버전과 `/proc`로 찾은 실행 중 JVM(`-javaagent:<dir>/`이 명령줄이나 `JAVA_TOOL_OPTIONS`에 있고 연 jar의 버전)을 보여 준다. 새 버전은 앱을 다음에 재기동할 때 적용된다. 손으로 둔 일반 파일 jar는 첫 실행이 rename으로 `versions/` 아래로 옮긴다. 가이드 `docs/install/agent.md`.

### 6.3 설정 변경 적용 경로

| 변경 대상 | 적용 방법 | 감사 |
|---|---|---|
| 서버 일반 설정(`application.yml`) | 파일 수정 → `argos-admin config check` → `systemctl restart`(또는 `docker compose up -d`). 계획 정지 1분 | 기동 로그에 설정 해시 |
| 보존(`argos.retention.*`) | 파일 수정 → 재기동 시 러너가 `ALTER TABLE ... MODIFY TTL`(연장, 재물질화 없음) 또는 단축 안내(다음 TTL 주기). 또는 `argos-admin retention apply`로 무중단 적용 | 감사 로그 `retention.changed`(전후값) |
| TLS 인증서 교체 | 파일 교체 → 자동 감지(파일 변경 감시) 또는 `argos-admin tls reload`. 재기동 없음(SEC-09) | `tls.reloaded` |
| 마스터 키 교체 | 정식 명령 `argos-admin secrets rekey [--new-key <file>]`(별칭 `master-key rotate --new-key-file`). 문서화한 절차: 새 키를 `argos.master-key-file`, 이전 키를 `argos.security.master-key.previous-file`로 두고 재기동 → `secrets rekey`(채널 비밀값·서명 키·명령 결과·앱 user_id 솔트 재암호화) → 이전 키 설정 제거 → 재기동 | `MASTER_KEY_ROTATED`(키 id·행 수만) |
| 에이전트 동적 설정 | UI 관리 화면(사유·diff·결과·되돌리기, F-S29). 에이전트 `remote-config.allow` 밖 키는 거부 | `agent-config.pushed` |
| 에이전트 정적 설정 | 앱 소유자가 yml 수정 + 재기동(또는 `설정 리로드` 명령으로 허용 키만) | 인스턴스 설정 해시 변경 이벤트 |

### 6.4 설정 토큰 부트스트랩 운영 절차 (SEC-47)

1. 서버 최초 기동 시 관리자가 없으면 32바이트 토큰을 생성해 **서버 로그 1줄**과 `data/setup-token`(0600)에 기록한다. TTL 30분(만료 시 재기동 또는 `argos-admin setup-token regenerate`).
2. 운영자가 `http://<host>:8080/setup`에 토큰 입력 → 관리자 계정(비밀번호 정책 SEC-48) → **IP 수집 모드 선택(필수, 기본 선택 `masked`)** → 완료. 토큰 즉시 무효, 파일 삭제. 공개 URL(딥링크·쿠키·CSRF Origin)은 마법사 단계가 아니라 설치 때 `argos-env-init.sh --public-url`이 쓰는 `.env`의 `ARGOS_WEB_PUBLIC_URL`로 정한다(바꾸면 재기동). 마법사 문구는 설정 토큰 위치를 '서버 데이터 디렉터리의 setup-token 파일(설치 가이드 참고)'로 안내하고 설치 방식에 묶인 명령은 넣지 않는다(ADR-0010 C-197 (1)(4)).
3. 무인 설치: `ARGOS_ADMIN_PASSWORD_FILE` + `ARGOS_IP_MODE`(+ 선택 `ARGOS_BOOTSTRAP_APPS_FILE`). 설정 토큰은 생성되지 않고 마법사는 404.
4. 관리자가 존재하면 `/setup`은 404. 관리자 비밀번호 분실 시 `argos-admin user reset-password <name>`(로컬 셸 권한 = 관리 권한, 감사 로그).

## 7. 자원 예산·용량

### 7.1 S 토폴로지(16GB) 메모리 예산

이 표는 16GB 목표 장비의 설계 예산이며 서버 부하 시험 full 프로필(`serverLoadTest`, 18 §8)과 조회 API 벤치 enforce가 이 값(ClickHouse 7.5GiB·PostgreSQL 1.5GiB·`-Xmx4g`)으로 컨테이너를 띄운다. Compose 설치는 이 표가 아니라 §7.3 규칙으로 호스트 메모리를 나눈다(`argos-env-init.sh`: 컨테이너 상한 합 ≤ 0.9 × RAM, ClickHouse 자체 상한 = 0.9 × 컨테이너, 16GB 호스트에서 ClickHouse 컨테이너 약 7.96GiB·상한 약 7.16GiB, C-198). 두 수치가 다른 것은 의도다.

| 구성 요소 | 예산 | 설정 |
|---|---|---|
| OS·페이지 캐시 | 2 GiB | - |
| PostgreSQL | 1.5 GiB | `shared_buffers=512MB`, `work_mem=16MB`, `max_connections=100`, `effective_cache_size=1GB` |
| argos-server | 5 GiB | `-Xms4g -Xmx4g`, `MaxDirectMemorySize=512m`, 메타스페이스·스레드·Netty 약 0.5GiB 여유 |
| ClickHouse | 7.5 GiB | `max_server_memory_usage=8053063680`, `mark_cache_size=512MiB`, `uncompressed_cache_size=0`, 쿼리 프로파일 상한(13 문서) |

### 7.2 서버 JVM 옵션(기본)

```
# 서버 이미지 entrypoint의 플래그(build-logic ServerImage.JVM_FLAGS)
-XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:MaxDirectMemorySize=512m -XX:+ExitOnOutOfMemoryError
-Dfile.encoding=UTF-8 -Duser.timezone=UTC -Djava.io.tmpdir=/data/tmp -Duser.home=/data
# 힙은 설치 스크립트가 RAM으로 산출해(§7.3) JAVA_TOOL_OPTIONS로 넘긴다
-Xms{heap} -Xmx{heap}
```

힙 덤프(`HeapDumpOnOutOfMemoryError`)·GC 로그 파일(`-Xlog:gc*:file=…`)·`java.security.egd`는 이미지 기본값에 넣지 않는다. 힙 덤프에는 비밀값과 수집 데이터가 들어 있고 힙만큼 크며, `-Xlog` 파일은 디렉터리가 없으면 JVM이 기동하지 않는다. 운영자가 `JAVA_TOOL_OPTIONS`로 더할 수 있고 설치 가이드는 힙 덤프의 민감성을 경고한다(ADR-0010 C-195 (5)).

### 7.3 RAM 비율 산출(설치 스크립트)

| 항목 | 식 | 하한 | 상한 |
|---|---|---|---|
| ClickHouse 컨테이너 상한 | RAM × 0.47 / 0.9(약 0.52 × RAM) | 3 GiB | 72,818 MiB |
| ClickHouse `max_server_memory_usage` | ClickHouse 컨테이너 상한 × 0.9(컨테이너 안 여유) | | 64 GiB(그 이상은 수동) |
| 서버 힙 | RAM × 0.25 | 2 GiB | 16 GiB |
| 서버 컨테이너 상한 | 힙 + 1 GiB | | |
| PostgreSQL `shared_buffers` | RAM × 0.03 | 256 MB | 4 GB |
| PostgreSQL 컨테이너 상한 | `shared_buffers` × 3 | 1 GiB | |
| 검사 | 컨테이너 상한으로 센다: 서버 컨테이너 + PostgreSQL 컨테이너 + ClickHouse 컨테이너 ≤ RAM × 0.9. 넘으면 ClickHouse 컨테이너부터 줄인다(하한 3 GiB). 하한으로도 넘으면 지원 최소 사양 안내와 함께 실패한다(종료 코드 2, ADR-0010 C-198) | | |

예: RAM 16GB는 서버 4+1 / PostgreSQL 1.44 / ClickHouse 컨테이너 7.96 GiB(`max_server_memory_usage` 7.17 GiB)로 합계가 정확히 0.9 × RAM이다. RAM 8GB(8,192MiB)는 서버 2+1 / PostgreSQL 1 / ClickHouse 컨테이너 3.2 GiB(`max_server_memory_usage` 2.9 GiB)이며 설치 스크립트가 "평가용 구성, 운영은 16GB 권장"을 경고한다. Docker가 8 GB 호스트를 7.5~7.9 GiB로 보이는 경우를 위해 7,168MiB부터는 최소 사양 단계로 ClickHouse 컨테이너를 2.5 GiB까지, 그다음 서버 힙을 1.5 GiB까지 줄이고 경고하며, 7,168MiB 미만은 거부한다(ADR-0010 C-201 (1)). 데모 프로파일은 데모 서비스 1,536MiB를 먼저 뺀다(§3.9).

### 7.4 디스크 권장과 용량 공식 (N-19)

일 증가량(압축 후) = TPS × 86,400 × B_x + TPS × 캡처율 × step 수 × 86,400 × B_p + 인스턴스 × 시리즈 × 17,280 × B_m + 인스턴스 × 활성 SQL/창 × 8,640 × B_s. B_*는 Phase 0 PoC 실측으로 확정하고(기대 B_x 70B, B_p 25B, B_m 4B, B_s 20B), 운영 매뉴얼의 표는 실측값으로 갱신한다. 아래는 기대값·캡처율 12%·step 15·시리즈 150/인스턴스·활성 SQL 50/창 가정의 예시다.

| 규모 | 인스턴스 | xlog/일 | profile/일 | metric/일 | stat/일 | 보존 누적(30/7/14/14일 + 롤업) | 권장 디스크 |
|---|---|---|---|---|---|---|---|
| 500 TPS | 50 | 3.0 GB | 1.9 GB | 0.5 GB | 0.4 GB | 약 140 GB | 500 GB SSD |
| 2,000 TPS | 150 | 12 GB | 7.8 GB | 1.5 GB | 1.3 GB | 약 500 GB | 1 TB SSD |
| 5,000 TPS | 300 | 30 GB | 19 GB | 3.1 GB | 2.6 GB | 약 1.2 TB | 2 TB SSD, M 토폴로지 권장 |

추가 여유: WAL 10GiB, `keep_free_space_bytes` 10GiB, PostgreSQL 10GB, 로그 2GB, 백업은 **외부 대상**. `argos-admin capacity estimate --tps --instances --days`가 같은 공식으로 계산해 준다.

### 7.5 CPU·커널·파일

| 항목 | 권장 |
|---|---|
| CPU | S: 8코어(ClickHouse 4·서버 3·PG 1 배분은 OS 스케줄링에 맡기되 ClickHouse `max_threads=4`) |
| 파일 디스크립터 | argos 65,536, clickhouse 262,144 |
| 커널 | `vm.swappiness=1`, THP `madvise`(ClickHouse 권고), `net.core.somaxconn=4096` |
| 시계 | chrony/NTP 필수. 서버 시계가 틀리면 모든 에이전트가 WARN(D-02) |
| 파일시스템 | ext4/xfs, ClickHouse 데이터는 별도 볼륨 권장 |

## 8. 업그레이드

### 8.1 원칙

- 서버 `X.Y`는 에이전트 `X.(Y-2)`~`X.Y`를 수용한다(O-R02). **서버를 먼저** 올리고 에이전트는 앱 재기동 일정에 맞춰 순차 교체한다(앱 호스트마다 새 서버의 `/downloads/argos-agent.tar.gz`와 `install.sh` 재실행, 적용은 다음 재기동, §6.2·C-273). 에이전트가 서버보다 새 버전이면 서버가 거부하고 관리 화면에 이유를 표시한다.
- 스키마는 전진 전용. 지원 중인 모든 이전 마이너에서 현재로 올릴 수 있다(한 번에). 메이저 건너뛰기는 거부한다.
- 업그레이드 전 PostgreSQL 덤프는 필수(스크립트가 자동 수행).

### 8.2 절차(계획 정지 10분 목표)

| 시각 | 단계 | 비고 |
|---|---|---|
| T-1일 | 릴리스 노트·업그레이드 가이드(`docs/upgrade/X.Y.md`) 확인, `verify-release.sh`, 호환 범위 밖 에이전트 수 확인(관리 화면 "에이전트 버전 분포") | |
| T-10분 | 알림 일시 중지(점검, 서버 자기 규칙 포함) | 수집 중단 구간은 D-18로 표시된다 |
| T+0 | `upgrade.sh`(Compose: `argos-compose.sh upgrade`) 시작: 백업 → 정지 → 교체 → 마이그레이션 → 기동 | 에이전트는 큐(120초분)에 쌓고 재접속 백오프 |
| T+5 | health 통과, 스크립트가 어제(UTC) 날짜로 `argos-admin consistency check --date <어제>` 실행(오늘은 진행 중인 날이라 판정 불가), 관리 화면에서 세션 수 복귀 확인 | 종료 코드: 0 성공, 2 다운그레이드·메이저 건너뛰기·사전 조건 미충족(무변경), 1 백업 실패(무변경), 8 서버를 멈추거나 교체한 뒤 실패(§8.4 롤백) |
| T+10 | 알림 재개, 완료 기록 | 10분 초과 시 마이그레이션 소요가 원인이면 N-22 위반으로 기록 |

### 8.3 마이그레이션 실행 순서

1. PostgreSQL: Flyway `V<n>__*.sql`(`argos` 마이그레이션 계정). 트랜잭션 단위.
2. ClickHouse: 13 문서의 자체 러너. 이력은 PostgreSQL `ch_schema_history`(버전·체크섬·소요). 스크립트는 멱등(`IF NOT EXISTS`, `ADD COLUMN IF NOT EXISTS`). MV 교체는 4단계(새 이름 생성 → 백필 → 읽기 전환 → 구 MV 삭제)를 러너가 수행하며 백필은 서버 기동 후 백그라운드로 이어진다(기동을 막지 않는다).
3. 서버 리스너 기동. readiness는 1·2 완료 후.

### 8.4 롤백

- 대상: 직전 마이너까지. `upgrade.sh --rollback`(Compose: `argos-compose.sh upgrade --rollback`, 업그레이드 전 백업을 `restore.sh`로 복원)은 `releases/<old>/`의 jar·conf를 복원하고 PostgreSQL을 **업그레이드 직전 덤프로 복원**한다(그 사이 수집된 메타데이터는 유실, 감사 로그에 기록). ClickHouse 스키마는 되돌리지 않는다(추가 컬럼·테이블은 구버전이 무시).
- 롤백 전 조건: 새 버전이 추가한 MV로의 읽기 전환이 끝났다면 구버전은 구 MV를 그대로 읽으므로 안전. 러너는 "읽기 전환 후 구 MV 삭제"를 **다음 마이너**에서 하도록 지연해 롤백 창을 보장한다.

### 8.5 베타 → GA 경로

`1.0.0-beta.1` → `beta.N` → `rc.1` → `1.0.0`은 모두 마이너 내 패치로 취급해 `upgrade.sh`가 그대로 동작한다. 0.x → 1.0.0은 메이저 전환이지만 0.x 마지막 마이너에서의 마이그레이션 경로를 제공한다(O-R01).

### 8.6 ClickHouse·PostgreSQL 버전 (N-21)

- 번들·Compose에 ClickHouse **정확 버전**을 고정한다(착수 시점 LTS). 지원 범위는 그 LTS와 다음 LTS. 업그레이드는 한 LTS 단위로, `docs/ops/clickhouse-upgrade.md`의 체크(설정 기본값 변경, 집계 상태 호환, `system.parts` 정상, 롤업 읽기 테스트) 후 수행. 외부 DB 모드에서는 지원 범위 밖 버전이면 서버가 WARN.
- PostgreSQL 15·16 지원. 메이저 업그레이드는 `pg_dump`/복원 또는 `pg_upgrade`, 운영 매뉴얼에 절차.

## 9. 보존·디스크·정리 운영

### 9.1 보존 변경

| 변경 | 절차 | 반영 |
|---|---|---|
| 연장 | `argos.retention.*` 수정 → `argos-admin retention apply`(무중단) 또는 재기동 → `MODIFY TTL ... SETTINGS materialize_ttl_after_modify=0` | 즉시(기존 데이터는 새 TTL로 자연 만료) |
| 단축 | 같은 절차 → 러너가 `MODIFY TTL` + 초과 파티션 `DROP PARTITION` 반복(I/O 급증 방지로 분당 N개) | 다음 TTL 주기(기본 4시간) 안 |
| 검증 | `argos-admin retention show`: 테이블별 TTL·가장 오래된 파티션·예상 디스크 | 감사 로그 |

### 9.2 디스크 임계 동작(서버 자동, F-S23)

기준은 가장 찬 ClickHouse 디스크의 사용률이고, 저장소 상태 잡(`argos.ops.storage-health-interval`, 1분)이 판정한다. DROP 순서·대상의 정본은 13 §8이다.

| 사용률 | 동작 | 표시 |
|---|---|---|
| 80% | 경고 로그와 경고 알림(기본 자기 규칙 "서버 디스크") | 전체 현황 "수집 서버" 패널 디스크 사용률 |
| 90% | **비상 보존 단축**: 원본 테이블의 가장 오래된 일 파티션을 `logs`·`profile_step`(C-280: `logs`는 첫 묶음) → `metric`·`sql_stat_raw`·`ext_stat_raw` → `xlog` 순으로 한 번에 하나씩(분당 `argos.ops.emergency.drops-per-minute`, 기본 1) 85% 아래가 될 때까지 DROP. 오늘(UTC) 파티션과 롤업은 지우지 않는다. DROP마다 `events(type='retention_emergency')`, 감사 `RETENTION_EMERGENCY_DROP`, `argos_retention_emergency_drops_total{table}`. 심각 알림 | 서버 로그 1줄/파티션, 이벤트 |
| 95% | ClickHouse insert 중단, WAL만 기록(상한 10GiB). WAL 초과분은 서버 드롭으로 카운트. 93% 아래에서 insert 재개(재개 시 WAL 자동 재적재). 심각 알림 | 수집 중단 음영(D-18) |
| 복구 | 디스크 확보 후 WAL 재적재 → 정합 검사(야간 잡 또는 수동) | |

- DROP 뒤에도 ClickHouse `old_parts_lifetime`(480초) 동안 디스크가 바로 줄지 않아 추가 DROP이 날 수 있다. 1.0은 이 동작을 운영 문서(`docs/ops`)에 적는 것으로 대응하고, 예상 회수량을 보고 DROP을 멈추는 판정은 1.x다.
- 1.0에는 저장소 상태 화면이 없다. 상태(디스크, parts, 비상 보존 단축 여부, dead-letter 등)는 `GET /api/v1/admin/storage/health`(operator)와 자기 메트릭으로 본다. 저장소 상태 패널은 Phase 2 계획에서 WO를 배정한다.

운영자 조치 순서: 디스크 추가 또는 보존 단축(§9.1) → `argos-admin retention show`로 확인 → 사용률이 85% 아래로 내려가 비상 보존 단축이 멈췄는지 서버 로그·`/admin/storage/health`로 확인.

### 9.3 정리 작업 스케줄(서버 내장, `argos.ops.*`)

| 작업 | 기본 시각 | 내용 |
|---|---|---|
| 정합 검사·재구축 | 매일 03:00(서버 시각, `argos.ops.reconcile.cron` 기본 `0 0 3 * * *`, `.enabled` 기본 true) | 전날(UTC) D-03·원본 대 1m·1m 대 1h 검사(D-12는 기록만), 불일치 날 재구축 후 재검사. 결과는 PG `reconcile_results`와 게이지 `argos_reconcile_mismatch_minutes{app}`(첫 검사의 불일치 분 수). 수동 실행 `argos-admin consistency check --date` |
| 인스턴스 보관·정리 | 매일 03:00 | 7일 미접속 → 보관(숨김), 30일 → 삭제(SEC-14) |
| 사전 정리 | 매일 03:30(`argos.ops.dictionary-cleanup.cron` 기본 `0 30 3 * * *`, `.enabled` 기본 true) | `last_seen` 90일 초과 사전 항목 삭제(SEC-13). `last_seen`은 `DictionaryEntries` 수신 때만 갱신되므로 90일 넘게 도는 에이전트의 사용 중 항목이 지워질 수 있고, 다음 `DictionaryRequest`로 복구된다. CLI `cleanup dictionary`는 실행 중 서버·다른 노드의 캐시를 비우지 못한다(둘 다 `docs/ops`에 명시) |
| 에러 그룹 정리 | 매일 03:45(`argos.ops.error-group-cleanup.cron` 기본 `0 45 3 * * *`, `.enabled` 기본 true) | `last_seen` 90일 넘게 발생하지 않은 `error_groups` 삭제. 이후 재발생하면 새 그룹으로 다시 만든다 |
| 명령 결과 만료 | 매일 04:00 | 30일 초과 `command_results` 삭제(SEC-22) |
| 리포트 정리 | 매일 04:10(`argos.ops.report-cleanup.cron` 기본 `0 10 4 * * *`, `.enabled` 기본 true) | `argos.retention.reports`(기본 365일)보다 오래 전에 만든 `reports` 삭제, 발송 기록 `report_deliveries`는 CASCADE(C-275) |
| DBM 권장 사항 정리 | 매일 04:20(`argos.ops.dbm-recommendation-cleanup.cron` 기본 `0 20 4 * * *`, `.enabled` 기본 true) | 해소된 지 90일 넘은 `dbm_recommendations`와 90일 동안 평가되지 않은 DB(감시 해제·삭제)의 열린 행을 5,000행씩 삭제, 남은 행 없는 평가 표지(`dbm_recommendation_runs`) 삭제(ADR-0011 C-326, `docs/26` §2.6) |
| 리포트 예약 발송 | 매분(정각 + 5초, 설정 키 없음) | 활성 예약의 발송 시각이 지난 기간을 기간당 한 번 만들어 보낸다. 서버가 꺼져 놓친 발송은 발송 시각 뒤 24시간 안에 다시 켜지면 한 번 보내고, 더 늦으면 그 기간은 건너뛴다(12 §5.7) |
| 감사 로그 만료 | 매일 04:30 | 보존(기본 1년) 초과 삭제, 별도 계정(SEC-82) |
| 알림 이력 정리 | 매일 05:00 | 1년 초과 `alert_events` 삭제 |
| 토큰·인증서 만료 점검 | 매시 | 30일·7일 전 알림(SEC-03·09) |
| PostgreSQL 백업 | 매일 01:00(서버 내장이 아님: tar는 systemd timer, Compose는 문서화한 호스트 cron으로 `argos-compose.sh backup`. cron 컨테이너 없음) | §10 |

## 10. 백업·복구 (N-20, SEC-84)

| 항목 | PostgreSQL(필수) | ClickHouse(선택) |
|---|---|---|
| 내용 | 사용자·세션, 앱·인스턴스, 토큰 해시, 사전 원문, 에러 그룹, 규칙·채널(암호문), 명령·결과(암호문), 이벤트, 감사, 마이그레이션 이력 | 트랜잭션·프로파일·메트릭·통계·롤업 |
| 방법 | `pg_dump -Fc --schema=argos`(`argos_backup` 계정) + `manifest.json`, 세트 디렉터리 0700·파일 0600, 선택 `age`(우선)/GPG 암호화(호스트에 이미 있는 도구만) | `BACKUP DATABASE argos TO Disk('backups', '<ts>') SETTINGS base_backup = ...`(증분), 대상은 외부 마운트 디렉터리(`ARGOS_CH_BACKUP_DIR`, Compose `compose.chbackup.yaml`, `backups.allowed_disk`)만. 같은 디스크면 스크립트가 거부. S3 호환 대상은 1.x |
| 위치·주기·보관 | `ARGOS_BACKUP_DIR`(Compose 기본 `./backups`, 다른 디스크 권장), 문서화한 호스트 cron으로 일 1회(cron 컨테이너 없음), 7일(`ARGOS_BACKUP_KEEP_DAYS`) | 같은 세트에 포함, 일 1회, 7일. 남은 증분이 기대는 세트는 지우지 않아 최대 약 2주 남을 수 있다 |
| RPO / RTO | 24시간 / 30분 | 24시간 / 데이터 크기 의존 |
| 함께 보관해야 하는 것 | `conf/master.key`(없으면 채널 비밀값·명령 결과 복호화 불가), `conf/secrets.env`, `conf/tls/` | - |
| 복구 리허설 | Gate 2 전 1회, 이후 분기 1회. `restore.sh`로 비참여자가 1시간 안에 | 포함 |
| 시점 불일치 | PG가 CH보다 오래되면 백업 뒤 만든 앱·인스턴스의 CH 행은 어느 앱에도 속하지 않는 id로 남고(에이전트는 새 id로 등록), 백업 뒤 발급한 토큰은 다시 발급해야 한다. `restore.sh`와 서버 기동이 CH 1h 롤업의 최대 app/instance id로 PG 시퀀스를 올려(필요할 때만 `setval`) 새 앱·인스턴스가 그 id를 재사용하지 않게 한다. 원본 보존이 1h 롤업 보존보다 길면 원본에만 있는 id는 고려되지 않는다(기본값에서는 해당 없음). 사전 키는 내용 해시라 에이전트 재접속 시 자가 복구. CH가 더 오래되면 조회 공백만 생긴다 | |

운영 매뉴얼에 "백업에는 개인정보 가능 필드(IP·user_id·SQL 원문·명령 결과)가 포함된다"를 명시한다.

백업·복원 전용 감사 이벤트는 두지 않는다(감사 카탈로그 닫힌 목록 유지). 백업·복원의 감사 근거는 `argos-admin secrets verify`의 `ADMIN_COMMAND_EXECUTED`(purpose=backup|restore)와 `migrate`·`consistency check` 행이며, 복원 검증 행은 이름 교체가 성공할 때만 라이브 DB에 남는다.

## 11. 자기 모니터링·로그

### 11.1 메트릭 노출

- `/actuator/prometheus`(와 `/actuator/info`)는 관리 포트 8081에서만, 로컬 스크랩(127.0.0.1)도 포함해 항상 `argos.metrics.token-file`(Compose `secrets/metrics_token`)의 베어러 토큰(`Authorization: Bearer`)과 `argos.metrics.allow-cidrs` 안의 클라이언트를 요구한다. `/actuator/health`는 상세 숨김, `env`·`heapdump`·`threaddump`·`loggers` 비활성(SEC-55). 로컬 무인증 스크랩은 두지 않는다(ADR-0010 C-115 (b)). 컨테이너 설치에서 서버는 컨테이너 안 `0.0.0.0:8081`에서 듣고 호스트에는 `ARGOS_MGMT_EXPOSE=true`일 때만 `127.0.0.1:8081`로 게시하며, 비컨테이너 설치는 127.0.0.1에서 듣는다(§3.3, C-114).
- Prometheus 연동 예시(`prometheus.yml` job `argos-server`, `bearer_token_file`)와 Grafana 대시보드 JSON(서버 자기 상태)을 `deploy/monitoring/`에 제공한다.
- 핵심 자기 메트릭(12 §9.4 정의, 이름은 구현 기준): `argos_ingest_lag_seconds`, `argos_collector_rejected_total{reason}`, `argos_collector_dropped_total{reason}`(`quota`·`wal_full`·`dead_letter`), `argos_wal_bytes`, `argos_sessions_active`, `argos_instances{state}`(UP·WARN·STALE·DOWN), `argos_ch_parts_active{table}`, `argos_ch_delayed_inserts_total`, `argos_server_disk_usage_ratio{mount}`, `argos_notification_failures_total{channel}`, `argos_server_tls_cert_expiry_seconds`, `argos_agent_token_expiry_seconds`, `argos_reconcile_mismatch_minutes{app}`, `argos_commands_finished_total{type,status}`·`argos_commands_refused_total{type,reason}`, `argos_config_pushes_total{kind}`.
- `argos_ingest_lag_seconds`는 percentile histogram이라 `/actuator/prometheus`에 quantile 시리즈가 없다. 외부 계약은 버킷(`_bucket`)이며 백분위는 PromQL로 계산한다(노드 간 합산 가능). 예: `histogram_quantile(0.99, sum by (le) (rate(argos_ingest_lag_seconds_bucket[5m])))`. 서버 내부 p99(전체 현황 패널·알림)는 Timer를 직접 읽는다.

### 11.2 기본 자기 알림 규칙(설치 시 생성, 01 문서 부록 A)

서버 디스크(80/90), 적재 지연(30초), 채널 실패, 인증서·토큰 만료(30/7일), parts 폭증(파티션당 300/1,000), WAL 사용률 80%, 정합 불일치 발생. 채널은 설치 마법사에서 지정한 관리자 이메일(없으면 UI 배지만).

### 11.3 로그

| 로그 | 위치 | 형식·보존 |
|---|---|---|
| 서버 | `logs/server/argos-server.log`(+ journald) | JSON Lines, 요청 id, 비밀값 마스킹, 100MB×10 |
| 서버 GC | `logs/server/gc.log` | 20MB×5 |
| 감사 | PostgreSQL `audit_logs` + 선택 `logs/audit/*.jsonl`·syslog | 1년(SEC-82) |
| 관리 CLI | `logs/admin/` | 명령·결과 |
| 에이전트 | 앱 서버 `argos-agent/logs/`(0700) | 10MB×5, INFO 이하 PII 없음(SEC-26) |

## 12. 운영 런북 (`docs/ops/runbook.md` 목차와 핵심 항목)

| 증상 | 가능 원인 | 확인 | 조치 |
|---|---|---|---|
| 적재 지연 상승(`argos_ingest_lag_seconds` p99 > 5초, 버킷에서 `histogram_quantile`로 계산) | ClickHouse merge 지연, DelayedInserts, 디스크 느림, 쿼리 과부하 | 전체 현황 "수집 서버" 패널, 저장소 상태 API `GET /api/v1/admin/storage/health`(parts·merges, 1.0은 화면 없음), `argos_ch_query_p99_seconds`, 디스크 I/O | 무거운 조회 중단, `max_concurrent_queries` 확인, parts 폭증이면 §9.1 보존 단축·디스크 확장. 에이전트 쿼터(SEC-12) 조정 |
| parts 폭증(파티션당 300 초과) | 늦은 도착 데이터로 과거 파티션 다수 생성, insert 주기 과소, 머지 스레드 부족 | `system.parts` 파티션별(또는 `/admin/storage/health`), 대시보드 수집 품질 "늦은 도착" 수 | 시계 차이 큰 인스턴스 확인(D-15 가드), 13 문서 `background_pool_size`, 일시적으로 `OPTIMIZE TABLE ... PARTITION` |
| 디스크 풀 | 보존 과다, 비상 단축으로 더 지울 것 없음, WAL 누적 | `argos_server_disk_usage_ratio{mount}`, `argos-admin retention show`, `/admin/storage/health`(비상 보존 단축 여부) | §9.2. 디스크 추가 또는 보존 단축. WAL은 ClickHouse 복구 후 자동 재적재 |
| 에이전트 접속 거부 | 토큰 폐기·만료, 앱 미등록(승인 대기), 버전 호환 범위 밖, TLS 호스트명 불일치, 평문 접속 | 서버 로그 `UNAUTHENTICATED/PERMISSION_DENIED/FAILED_PRECONDITION` 사유, 관리 화면 승인 대기·버전 분포, 에이전트 로그 | `--check`로 재현. 토큰 재발급, 앱 승인, 에이전트 버전 교체, `ca-file`·SAN 확인 |
| 시계 차이 경고(인스턴스 상태 WARN) | 앱 서버 NTP 미동작 | 인스턴스 상세 시계 차이 값(1초 이상이면 WARN). WARN은 UP이면서 경고 사유(시계 차이, 최근 5분 드롭, 최저 수용 에이전트 버전, 꺼진 모듈, 킬 스위치, 설정 drift, 컨텍스트 누수)가 하나 이상인 상태이며 `argos_instances{state="WARN"}`로도 센다 | 앱 서버 chrony 수정. 서버 시계가 틀리면 전 인스턴스 WARN이므로 서버 먼저 |
| WAL 복구 | 서버 비정상 종료, ClickHouse 장기 중단 | 기동 로그 `WAL recovery scan finished in <n> ms: <n> segments, ...`(잘린 꼬리는 `WAL segment <n> cut at offset ...`), `argos_wal_bytes` | 자동(에이전트 포트를 열기 전에 재적재, ClickHouse 필요). 재적재 후 `consistency check` 결과 확인. 1.0은 손상 세그먼트 격리(`data/wal/corrupt/`)를 구현하지 않는다(비영속 꼬리만 자르고 손실 레코드를 로그로 알림). 격리는 Phase 2 계획에서 WO 배정 |
| 알림 채널 실패 | SMTP 다운, 웹훅 URL 폐기, 목적지 검증 거부, TLS | 알림 이력 "전송 실패만", `argos_notification_failures_total` | 채널 테스트 전송(같은 검증), URL·인증서 교체. 채널 실패 자기 알림은 다른 채널로 간다 |
| 세션 폭주·거부 | 자동 스케일 재기동 반복, 토큰 공유, 공격 | `argos_sessions_active`, `argos_collector_rejected_total{reason}`, `argos_ratelimit_rejections_total` | 인스턴스 등록 상한·레이트 리밋(SEC-05·14) 확인, 문제 토큰 폐기 |
| 인증서 만료 임박·만료 | 갱신 누락 | `argos_server_tls_cert_expiry_seconds`, 에이전트 로그 핸드셰이크 실패 | 파일 교체 → 자동 리로드 또는 `argos-admin tls reload`. 만료 후에는 모든 에이전트 수집 중단이므로 심각 알림 7일 전 |
| 마스터 키 분실 | 백업 누락 | 기동 거부(키 없음·형식 오류·권한), 채널 테스트·명령 결과 `secret_unavailable`, `argos-admin secrets verify` | 따로 보관한 키 사본 복원(키 id는 백업 manifest). 키 없이 저장 비밀값을 되살리거나 키를 재설정하는 명령(`master-key reset`)은 없다. 사본이 없으면 새 키를 쓰는 대신 저장 비밀값 전부를 잃는다(채널 설정·서명 키 **재입력**, 이전 명령 결과 열람 불가, 앱 user_id 솔트 소실). 키가 있을 때의 교체는 `argos-admin secrets rekey`(§6.3) |
| 설정 토큰 분실·만료 | 30분 경과 | `/setup` 403 | `argos-admin setup-token regenerate`(관리자 없을 때만) |
| 서버 OOM·재시작 | 힙 부족, ClickHouse 메모리 초과 | `dmesg`, 힙 덤프, `MemoryTracking` | §7 예산 재산출, 쿼리 상한 확인 |
| 야간 정합 불일치 | 중복·누락, MV 실패 | `argos_reconcile_mismatch_minutes{app}`, PG `reconcile_results`, `ops-report.sh` "Nightly consistency check" 구획 | 자동 재구축 결과 확인. 반복되면 WAL·dedup 토큰 로그 조사(버그 보고) |

## 13. 1.x 자리

- **Helm 차트**(`deploy/helm/argos/`): 서버 Deployment(역할 프로파일 값), ClickHouse·PostgreSQL은 서브차트 또는 외부(권장 외부 운영자 관리), Secret 생성 Job(§3.7 로직), NetworkPolicy(DB 내부만), Ingress(443, WS), ServiceMonitor(관리 포트). 에이전트 init-container 패턴(jar 복사) 문서.
- **역할 분리**: `argos.server.roles=collector|web|alert|ops` 프로파일, collector 다중 노드는 L4 뒤, 명령 라우팅은 세션 보유 노드로(12 문서 A-2 버스). 1.0은 `all`만 공식.
- **ClickHouse 복제 전환**: MergeTree → ReplicatedMergeTree(13 문서 A-9 절차: 신규 테이블 + `ATTACH PARTITION FROM` 또는 버전별 변환 플래그), Keeper 3노드. 테이블·DB 이름이 설정값이라 조회 계층 변경 없음.
- **디스크 스풀**(에이전트, A-12), **mTLS**(SEC-10), 보존 UI.

## 14. 테스트 포인트 (03 문서 3.4·4장 대응)

| 03 항목 | 검증 방법 | 자동/수동 |
|---|---|---|
| 비참여자 설치 30분 | 깨끗한 VM(RHEL 9·Ubuntu 22.04) × Compose·tar, 가이드만으로, 시간 기록 | 수동(Gate 1·2) |
| 데모 60초(N-16) | `docker compose --profile demo up` → UI XLog 첫 점까지 시간을 Playwright가 측정 | 자동(nightly) |
| 설치 직후 상태 | `smoke.sh`: 노출 포트 `{8080, 9100}`, `.env`/`secrets` 권한 0600, 금지 비밀번호 기동 거부, `/setup` 토큰 없이 403, `/actuator/env` 404 | 자동 |
| 업그레이드 | "지원 중인 이전 마이너 데이터(1/100) → 현재" 자동 테스트, 소요 시간 기록, 롤백 스크립트 복원 검증 | 자동(릴리스 전) |
| WAL 복구 | `kill -9` → 재기동 → 보낸 행 수 = count(xlog) | 자동(18 문서 카오스) |
| 에어갭 egress 0(N-17) | §5.3 절차, 패킷 캡처 0 | 자동(릴리스 전) |
| 릴리스 검증 | `verify-release.sh` 통과, 변조 파일 실패 | 자동 |
| 진단 번들 마스킹 | 번들 산출물 grep: 토큰·비밀번호·마스터 키 0건 | 자동 |
| 백업·복구 | `backup.sh` → `restore.sh` 라운드트립, 산출물 권한 0600, 같은 디스크 CH 백업 거부 | 자동 + 리허설 수동(Gate 2) |
| 디스크 임계 동작 | 테스트 컨테이너에서 디스크 채움 → 90% DROP·95% WAL 전환·복구 재적재 | 자동(18 문서) |
| 자원 산출 | RAM 8/16/32GB 입력에 대한 `env-init.sh` 출력 스냅샷 | 자동 |

## 15. 요구 ID 대응표

| 요구 | 이 문서의 대응 |
|---|---|
| N-11 설치 30분·업그레이드 10분 | §3·§4 설치 단계, §8.2 절차 |
| N-12 폐쇄망 | §5 에어갭 번들, DSN-17-11 |
| N-16 빠른 시작 | §3.9 데모 프로파일 |
| N-17 egress 0 | §5.3, Compose `back` internal 네트워크 |
| N-18 자원 상한 | §7.1·7.3 |
| N-19 용량 산정 | §7.4 공식·표·`capacity estimate` |
| N-20 백업·복구 | §10 |
| N-21 저장소 버전 | §8.6 |
| N-22 마이그레이션 | §8.3·8.4 |
| F-S20 자기 메트릭 | §11.1 |
| F-S23 저장소 상태·디스크 비상 | §9.2 |
| S-07 에이전트 도입 | §6.2 패턴, `--check` |
| S-08 수집 서버 장애 | WAL·큐·재접속 전제, §12 |
| O-A01·A06·A08 | §3.9, §3.6, §6.2 스니펫 |
| O-P01 | §5.3, 네트워크 정책 |
| O-R04 | §8.3 전진 전용 |
| O-R12 | `argos-server.sh --version`, `/actuator/info` |
| SEC-07·09 | §6.1 `argos.tls`, §6.3 리로드 |
| SEC-26 | §11.3 에이전트 로그 권한 |
| SEC-47 | §6.4, DSN-17-06 |
| SEC-52 | 마스터 키 파일·교체 절차 |
| SEC-55 | DSN-17-13 |
| SEC-74·75·76 | DSN-17-03·04, §4.3 계정 분리 |
| SEC-84 | §10 |

## 16. 미결·가정

| # | 항목 | 가정 | 확인 시점 |
|---|---|---|---|
| 1 | ClickHouse 고정 버전 | 착수 시점 LTS | WO-03(13 문서) |
| 2 | ClickHouse 공식 이미지의 `CLICKHOUSE_SKIP_USER_SETUP`·users.d 파일 참조 방식(`password_sha256_hex` 파일 포함 가능 여부) | 확정(WO-40): `users.d/argos.xml`은 `from_env`로 해시를 받고, 해시는 `secrets/clickhouse.env`(`env_file`) 하나다. `config.d`·`users.d`는 단일 파일로 마운트한다(디렉터리째 마운트하면 이미지의 `docker_related_config.xml`이 가려져 127.0.0.1에만 리슨, ADR-0010 C-195 (2)) | 확정 |
| 3 | 서버 베이스 이미지 | Eclipse Temurin 21 JRE(Ubuntu 기반), 비루트 | WO-00/40 |
| 4 | tar 설치의 PostgreSQL 버전 | 16(PGDG), 15도 지원 | WO-76(tar + systemd) |
| 5 | 에어갭 번들의 DB 패키지 동봉 범위 | RHEL/Rocky 8·9, Ubuntu 20.04·22.04·24.04의 deb/rpm. 번들 크기 약 1GB/arch | Gate 1.5 |
| 6 | Compose `internal` 네트워크에서 서버의 알림 아웃바운드 | `front` 네트워크로 나간다. 데모 앱은 egress 없음 | WO-40 |
| 7 | 리버스 프록시 예시 | 이 버전은 nginx 예시 하나(`compose.proxy.yaml`, 사용자 인증서, `docker compose config` 검증까지). Caddy 자동 인증서는 온라인 전제라 넣지 않았다 | Gate 1.5 |
| 8 | 백업 암호화 도구 | `age` 우선(단일 바이너리), GPG 대안. 둘 다 호스트에 이미 설치된 것만 쓰고 내려받지 않으며, 없으면 `backup.sh`가 종료 2(WO-43) | 확정 |
| 9 | 메모리 비율(0.47/0.25/0.03) | 16GB 경험값. 예산은 컨테이너 상한으로 센다(§7.3, ADR-0010 C-198). WO-27 부하 테스트 RSS 실측 후 조정 | Gate 1 |
| 10 | 비상 보존 단축의 DROP 단위·속도 | 1일 파티션, 85%까지, 분당 1개 | WO-23/28 |
| 11 | 관리 포트 8081 분리와 Spring Actuator `management.server.port` | 가능 | WO-20 |
| 12 | 설치 스크립트 언어 | POSIX sh + 최소 의존(`openssl`, `curl`, `tar`, `systemctl`). Windows 서버 설치는 비범위 | WO-40 |

## 17. 다른 설계 문서에 요구하는 것

| 대상 문서 | 요구 | 이유 |
|---|---|---|
| 12 서버 | `argos.*` 설정 트리 전체 목록·기본값·`*_FILE` 지원·짧은 별칭 매핑 표, `argos-admin` 서브커맨드 구현, 설정 토큰·무인 부트스트랩(`ARGOS_ADMIN_PASSWORD_FILE`, `ARGOS_IP_MODE`, `ARGOS_BOOTSTRAP_APPS_FILE` 형식), 관리 포트 8081 분리와 인증, readiness(마이그레이션 완료) 그룹, 디스크 임계 동작(§9.2) 구현, 정리 스케줄(§9.3), TLS 파일 변경 감시 리로드, 자기 메트릭 이름(§11.1) | 운영 절차가 전제하는 서버 기능 |
| 13 저장소 | `config.d/argos.xml`·`users.d/argos.xml` 완성본(RAM 치환 변수 `{{CH_MAX_MEMORY}}` 등), ClickHouse 러너 사양(`ch_schema_history`, MV 4단계, 구 MV 삭제 지연), `MODIFY TTL`·`DROP PARTITION` 절차, 증분 백업 명령, 복제 전환 절차(A-9), 용량 B_* 실측 보고 형식 | 설치 스크립트가 배치·치환하고 운영 절차가 호출 |
| 16 보안 | 마스터 키 포맷·교체(재암호화) 절차, 관리 포트 베어러 토큰 발급, TLS 암호군 설정 키, GPG 공개키 게시 위치·지문 대조 절차, 진단 번들 마스킹 패턴 | SEC 구현과 운영 절차 일치 |
| 19 빌드·릴리스 | `:deploy:tarDist`·`:deploy:airgapBundle` 태스크, `compose.yaml` 다이제스트 자동 갱신, 데모 이미지 2종 빌드, `SHA256SUMS`·`.asc`·공개키·지문 파일 생성, `verify-release.sh` 동봉 | 산출물 생성 |
| 18 테스트 | §14의 자동 테스트(smoke, 데모 60초 측정, 업그레이드 경로, WAL 복구, egress 0, 디스크 임계, 백업 라운드트립, env-init 스냅샷) 하네스 | 검증 자동화 |
| 10 에이전트 | `--check` 출력 형식·종료 코드, `server.token-file`·`tls.ca-file` 키, 로그 디렉터리 권한 0700 생성, 기동 배너 1줄 | 에이전트 설치 문서와 일치 |
| 02 아키텍처 | §8 S 토폴로지에 "관리 포트 8081(127.0.0.1)" 추가, 노출 포트 집합 문구에 반영 | 포트 정책 일치 |
