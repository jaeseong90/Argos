# Docker Compose로 Argos APM 설치

이 가이드는 Docker Compose로 Linux 호스트 한 대에 Argos APM 서버를 설치합니다. Argos 서버,
ClickHouse, PostgreSQL을 기본 비밀번호 없이, 네트워크에 포트 두 개만 열어 설치합니다. Argos를 처음
보는 운영자를 위해 썼습니다. 처음부터 끝까지 순서대로 따라 하세요. 다운로드와 이미지 빌드를 빼면 첫
설치는 약 30분이 걸립니다([시간 예산](#13-시간-예산과-테스터-체크리스트)).

[English](compose.md)

샘플 애플리케이션과 생성 트래픽으로 Argos를 한 대에서 체험만 하려면 데모 프로파일을 쓰세요
([14장](#14-데모-프로파일)). 인증서가 필요 없고 약 5분이면 됩니다.

텔레메트리: 없음. Argos는 사용 통계를 보내지 않고 업데이트를 확인하지 않습니다. 서버는 운영자가 설정한
대상, 곧 데이터베이스 두 개와 나중에 설정하는 알림 채널에만 연결합니다.

## 빠른 설치

설치 번들 `argos-<version>.tar.gz`(서버 이미지, `deploy/`, 에이전트, `argos-install.sh`. 만드는 방법은
[3장](#3-파일과-서버-이미지-준비))와 사용자가 열 이름의 인증서(예: 회사 와일드카드 인증서)가 있으면:

```sh
tar xzf argos-<version>.tar.gz && cd argos-<version>
sudo ./argos-install.sh --domain argos.example.com --cert fullchain.pem --key privkey.pem --tz Asia/Seoul
```

`argos-install.sh`는 4·5·8장의 단계를 한 번에 실행하고, 문제가 있으면 무엇을 하라는 메시지와 함께
첫 문제에서 멈춥니다.

1. 사전 조건([2장](#2-시작하기-전에): root, Docker Engine 24+, Compose v2.24+, `openssl`, `curl`)과
   번들의 `SHA256SUMS`를 검사합니다.
2. 인증서를 검사합니다. `--domain`을 이름으로 가져야 하고(와일드카드 `*.example.com`은 라벨 하나만
   덮습니다), 키가 인증서와 짝이어야 하고, 만료되지 않아야 하며(30일 안이면 경고), 첫 인증서가 CA가
   아니어야 하고, 중간 CA 인증서가 있어야 합니다(서버 인증서 하나뿐이면 경고. Java 에이전트에는 필요하니
   `--chain <file>`로 더하세요). PEM 키(PKCS#1, SEC1, PKCS#8, 암호화하지 않은 것)는 PKCS#8로 바꿉니다.
3. 서버 이미지를 적재합니다(스크립트 옆의 `argos-server-image.tar.gz` 또는 `--image-tar`). 번들의
   호스트 에이전트 수집기 패키지(`host-agent/`)는 `deploy/compose/downloads/host-agent/`에 두어 서버가
   [명령 한 줄 호스트 설치](host-agent.ko.md#명령-한-줄로-설치-권장-adr-0011-c-346)에 줍니다.
4. 공개 URL `https://<domain>`, `8080`은 `127.0.0.1`로 `argos-env-init.sh`를 실행하고 `.env`에
   `ARGOS_PROXY=true`와 `ARGOS_TZ_DISPLAY`(`--tz`)를 씁니다.
5. 인증서를 에이전트 gRPC 포트용(`tls/server.crt` 체인 포함, `tls/server.key` `0600` uid `10001`)과
   443 HTTPS 프록시용(`tls/proxy.crt`, `tls/proxy.key` `0600`)으로 놓습니다.
6. `argos-compose.sh up`으로 스택을 시작합니다(프록시를 포함한 모든 서비스가 실행 중이어야 합니다).
7. `smoke.sh`를 실행하고 다음 단계(설정 URL, 설정 토큰을 보는 명령, 에이전트 내려받기·설치 명령)를
   출력합니다.

설치된 호스트에서 다시 실행하면 `.env`, 모든 비밀값, 모든 데이터를 그대로 두고 스택을 다시 올립니다.
옵션 없이 실행하면 `.env`의 설정을 씁니다. 다른 인증서는 `--force`가 있을 때만 `tls/`의 파일을
바꿉니다(이전 파일은 `*.bak-<time>`으로 남김). 인증서 없이 평가하려면 `--cert`, `--key` 대신
`--self-signed-tls`를 쓰세요(브라우저가 경고하고, 에이전트는 `tls/server.crt` 사본이 필요합니다).
`sudo ./argos-install.sh --help`가 모든 옵션을 보여 줍니다. 종료 코드: `0` 설치 완료, `1` 단계 실패(고친
뒤 같은 명령을 다시 실행), `2` 사용법 오류나 사전 조건 부족(아무것도 바꾸지 않음).

번들의 파일이 `SHA256SUMS`와 맞지 않으면 새 호스트든 설치된 호스트든 아무것도 바꾸기 전에 종료 코드
`1`로 멈춥니다. 번들을 만들 때의 파일이 아니라는 뜻이므로 번들을 새로 복사해 그 파일을 되돌리세요. 로컬
설정은 `SHA256SUMS`가 다루지 않는 `.env`와 `compose.override.yaml`에 둡니다.

ClickHouse, PostgreSQL, nginx 이미지는 첫 기동 때 Docker Hub에서 내려받습니다. 인터넷이 없는 호스트는
[3장](#인터넷이-없는-호스트)을 보세요. 그다음 애플리케이션을 연결합니다:
[에이전트 설치](agent.md)(Argos 서버에서 내려받기, `install.sh`, 업그레이드, 영어). 이 가이드의 나머지는
같은 설치를 단계별로 설명합니다.

## 1. 설치되는 것

### 서비스, 포트, 볼륨

| 서비스 | 이미지 | 네트워크 | 호스트 포트 |
|---|---|---|---|
| `server` | `argos-server`, 이 버전에서는 소스로 빌드([3장](#3-파일과-서버-이미지-준비)) | `front`, `back` | `8080`(UI와 REST API), `9100`(에이전트 gRPC, TLS) |
| `clickhouse` | `clickhouse/clickhouse-server` 26.8 LTS, 다이제스트 고정 | `back` | 없음 |
| `postgres` | `postgres` 16, 다이제스트 고정 | `back` | 없음 |

- 호스트에 게시되는 포트는 `8080`과 `9100`뿐입니다([8장](#8-리버스-프록시443-https)의 선택 리버스
  프록시를 쓰면 `443`이 더해집니다). ClickHouse(`8123`, `9000`)와 PostgreSQL(`5432`)은 `back` 네트워크
  안에서만 닿습니다.
- `back` 네트워크는 internal입니다. 데이터베이스에는 호스트 밖으로 나가는 경로가 없습니다. 서버만
  `front`에도 연결되며, 게시 포트와 운영자가 설정한 알림 채널로 가는 연결이 이 네트워크를 지납니다.
- 관리 포트 `8081`(health, Prometheus 메트릭)은 게시하지 않습니다. 호스트의 `127.0.0.1`에만 게시할 수
  있습니다([7.2절](#72-관리-포트)).
- 서버는 uid/gid `10001`로 실행되며 root로 실행되지 않고, 루트 파일 시스템은 읽기 전용입니다.

| 볼륨 | 마운트 위치 | 내용 |
|---|---|---|
| `argos-data` | 서버 `/data` | 선행 기록 로그(`wal/`, 최대 10 GiB), 설정 토큰, 세션 서명 키 |
| `argos-logs` | 서버 `/logs` | 서버 로그 파일(JSON Lines, 100 MB x 10) |
| `clickhouse-data` | ClickHouse 데이터 디렉터리 | 모니터링 데이터(트랜잭션, 프로파일, 메트릭, 통계) |
| `postgres-data` | PostgreSQL 데이터 디렉터리 | 설정 데이터: 사용자, 앱, 에이전트 토큰, 감사 로그 |

Compose 프로젝트 이름이 `argos`(`.env`의 `COMPOSE_PROJECT_NAME`으로 바꿈)이므로 Docker는 볼륨을
`argos_argos-data` 같은 이름으로 보여 줍니다.

호스트의 `deploy/compose/`에 있는 파일:

| 경로 | 내용 |
|---|---|
| `.env` | 비밀값이 없는 설정(이미지, 공개 URL, 바인드 주소, 메모리, 보존 기간), 모드 `0600` |
| `secrets/` | 생성된 비밀번호와 키, 디렉터리 `0700`, 파일 `0600` |
| `tls/` | gRPC 인증서와 키([4장](#4-grpc-인증서-준비)) |
| `compose.override.yaml` | 선택: 운영자 자신의 Compose 변경. 있으면 `argos-compose.sh`가 더합니다 |

### 단일 노드, 복제 없음

이 설치는 단일 노드입니다. 함께 설치되는 ClickHouse는 서버 한 대에서 테이블을 일반(비복제) MergeTree
테이블로 두며, 장애 조치가 없습니다. 호스트나 디스크를 잃으면 모니터링 데이터도 잃습니다. 먼저
백업할 부분은 PostgreSQL의 설정 데이터입니다. 복제 구성의 ClickHouse로 전환하는 방법은 이 가이드에서
다루지 않습니다.

## 2. 시작하기 전에

### 호스트

- x86-64(amd64) Linux. 이 버전은 amd64용 서버 이미지만 제공합니다. 기준 시스템은 Ubuntu 22.04와
  RHEL 9입니다.
- Docker Engine 24 이상(rootful, rootless Docker는 지원하지 않음), Compose 플러그인 v2.24 이상,
  `openssl`, `curl`(`smoke.sh`가 씁니다):

  ```sh
  docker version --format '{{.Server.Version}}'
  docker compose version
  openssl version
  curl --version
  ```

  사용자가 `docker` 그룹에 없다면 두 `docker` 명령 앞에 `sudo`를 붙이세요.

- `sudo`를 통한 root 권한. 비밀값 파일은 서버 컨테이너의 사용자인 uid `10001`의 소유이므로 설치
  스크립트는 root로 실행합니다.
- 시간 동기화(chrony 또는 NTP). 에이전트는 자기 시계를 서버 시계와 비교합니다.
- Windows나 macOS의 Docker Desktop은 지원하는 운영 구성이 아닙니다. NTFS 같은 비POSIX 파일
  시스템에서는 `0600` 같은 파일 모드를 강제할 수 없습니다.

### CPU, 메모리, 디스크

| 자원 | 평가용 | 운영(노드 1대) |
|---|---|---|
| CPU | 코어가 적어도 부하가 낮으면 동작 | 8코어 |
| 메모리 | 8 GB: 평가 전용, `argos-env-init.sh`가 경고. 8 GB 호스트는 Docker에 약 7.5~7.9 GiB로 보입니다. 7168 MiB부터는 상한을 낮춘 최소 사양 구간을 쓰고([7.1절](#71-메모리)), 7168 MiB 미만은 거부합니다 | 16 GB 이상 |
| 디스크 여유 공간 | 최소 20 GB(`argos-env-init.sh`가 그보다 적으면 거부) | 100 GB 이상, 아래 표로 산정, SSD |

`argos-env-init.sh`가 호스트 메모리를 세 컨테이너에 나눕니다([7.1절](#71-메모리)).

기본 보존 기간(트랜잭션 30일, 프로파일 7일, 통계와 메트릭 14일, 1분 집계 90일, 1시간 집계 365일)에서의
디스크 산정 예상치:

| 부하 | 인스턴스 | 보존 기간이 찬 뒤 저장량 | 권장 디스크 |
|---|---|---|---|
| 초당 트랜잭션 500 | 50 | 약 140 GB | 500 GB SSD |
| 초당 트랜잭션 2,000 | 150 | 약 500 GB | 1 TB SSD |
| 초당 트랜잭션 5,000 | 300 | 약 1.2 TB | 2 TB SSD, 노드 여러 대 검토(이 버전에는 없음) |

선행 기록 로그(10 GiB), ClickHouse가 남겨 두는 여유 공간(10 GiB), PostgreSQL(10 GB), 로그(2 GB)로 약
32 GB를 더하세요. 백업은 다른 장비에 두세요. 파일 시스템은 ext4나 xfs를 쓰세요.

### 네트워크

| 방향 | 포트 | 출발지 또는 목적지 |
|---|---|---|
| 인바운드 | `8080/tcp` | Argos 사용자의 브라우저, 또는 리버스 프록시만([8장](#8-리버스-프록시443-https)) |
| 인바운드 | `9100/tcp` | 모니터링 대상 Java 애플리케이션(에이전트) |
| 인바운드, 선택 | `443/tcp` | 브라우저, [8장](#8-리버스-프록시443-https)의 리버스 프록시를 쓸 때 |
| 아웃바운드, 설치 때만 | `443/tcp` | ClickHouse와 PostgreSQL 이미지를 내려받을 Docker Hub |
| 아웃바운드, 선택 | 설정한 대로 | 운영자의 알림 채널(메일 서버, 웹훅) |

실행 중에는 그 밖에 아무것도 필요하지 않습니다. 텔레메트리: 없음.

## 3. 파일과 서버 이미지 준비

미리 빌드되고 다이제스트가 고정된 서버 이미지를 담은 릴리스 패키지는 아직 발행되지 않았습니다. 그때까지는
서버 이미지를 소스로 빌드합니다.

릴리스를 내려받았다면 먼저 검증하세요: [릴리스 검증](verify-release.md)을 보세요.

1. 소스를 받습니다. 공개 저장소는 아직 없습니다. 메인테이너가 알려 준 위치나 git 번들을 쓰고, 그
   디렉터리로 이동하세요.

   ```sh
   git clone https://github.com/argos-apm/argos.git
   cd argos
   ```

   umask가 엄격한 호스트(보안 가이드가 권하는 `027`이나 `077`)에서는 컨테이너가 읽는 설정 파일을
   컨테이너가 읽지 못하게 되고, `argos-compose.sh up`이 기동을 거부합니다. 체크아웃 전에 `umask 022`를
   실행하거나, 나중에 파일 권한을 고치세요([11장](#11-문제-해결)).

2. JDK 21, Node.js 24.x(24.14.0 이상, Corepack 포함), Docker가 있는 장비에서 서버 이미지를 빌드합니다.
   [docs/dev-setup.md](../dev-setup.md) 1절에 이 도구들이 있습니다. Gradle이나 pnpm을 전역으로 설치할
   필요는 없습니다. 빌드가 이미지를 로컬 Docker 데몬에 넣으므로, 빌드하는 사용자는 Docker를 쓸 수
   있어야 합니다(`docker` 그룹 구성원). `./gradlew`를 `sudo`로 실행하지 마세요. 아래의 `docker image ls`,
   `docker save`, `docker load`도 마찬가지입니다. `docker` 그룹이 아니면 그 앞에 `sudo`를 붙이세요.
   저장소 루트에서:

   ```sh
   ./gradlew :server:jibDockerBuild
   ```

   빌드는 웹 UI를 포함하며, 이미지 `argos-server:<version>`(예: `argos-server:0.0.0-SNAPSHOT`)을 로컬
   Docker 데몬에 넣습니다. 확인하세요.

   ```sh
   docker image ls argos-server
   ```

3. 다른 장비에서 이미지를 빌드했다면 Argos 호스트로 복사합니다.

   ```sh
   docker save argos-server:0.0.0-SNAPSHOT | gzip > argos-server.tar.gz   # on the build machine
   docker load -i argos-server.tar.gz                                     # on the Argos host
   ```

4. 이후 명령은 모두 Argos 호스트에 있는 소스 트리의 `deploy/compose/`에서 실행합니다.

   ```sh
   cd deploy/compose
   ```

ClickHouse와 PostgreSQL 이미지는 `deploy/clickhouse/image.properties`, `deploy/postgres/image.properties`와
같은 태그와 다이제스트로 참조합니다. Docker가 첫 기동 때 내려받습니다.

### 설치 번들

[빠른 설치](#빠른-설치)용 아카이브 하나를 빌드 장비에서 만듭니다.
`./gradlew :server:jibDockerBuild :agent:agent-dist:agentTarball` 뒤에:

```sh
deploy/compose/offline-bundle.sh bundle
```

`build/bundle/argos-<version>.tar.gz`(약 250MB, 호스트 에이전트 수집기 패키지 4개를 더하면 수백 MB 더)를
쓰고 SHA-256을 출력합니다. 풀면 `argos-<version>/` 아래에 `argos-install.sh`, `argos-server-image.tar.gz`(`docker save`, gzip),
`argos-agent-<version>.tar.gz`, `host-agent/`(`deploy/host-agent/install.sh`가 고정한 OpenTelemetry
Collector contrib 패키지 4개: amd64·arm64의 rpm·tar.gz), 커밋된 `deploy/` 트리(빠진 `deploy/` 아래 로컬 변경은 경고로 알림),
`README`, `SHA256SUMS`가 있고, `argos-install.sh`는 무엇이든 바꾸기 전에 `SHA256SUMS`를 검사합니다.
Argos 호스트로 복사하고(예: `scp`), 풀기 전에 아카이브의 SHA-256(`sha256sum argos-<version>.tar.gz`)을
빌드가 출력한 값과 비교하세요. 아카이브 안의 `SHA256SUMS`는 파일끼리 맞는다는 것만 보여 줍니다. ClickHouse, PostgreSQL, nginx 이미지는 들어 있지 않습니다.
호스트가 Docker Hub에서 내려받습니다.

빌드 장비는 수집기 패키지를 `deploy/host-agent/install.sh`가 가리키는 GitHub 릴리스에서 HTTPS로 받고,
고정 SHA-256과 다른 것이 있으면 멈춥니다(종료 코드 `1`). 빌드 장비에 인터넷이 없으면 네 파일이 든
디렉터리를 `--host-agent-packages <dir>`로 줍니다(빠진 파일은 종료 코드 `2`). `--no-host-agent-packages`면
넣지 않습니다(호스트가 명령 한 줄 설치 때 GitHub에서 받음). `argos-install.sh`는 패키지를
`deploy/compose/downloads/host-agent/`(root, 파일 `0644`)에 두고, `compose.yaml`이 그곳을 서버에 읽기
전용으로 붙입니다(`ARGOS_DOWNLOADS_HOST_AGENT_DIR`). 서버는 고정 이름·고정 SHA-256인 파일만 줍니다.
디렉터리가 없어도 스택은 전처럼 시작합니다(패키지 요청에는 `404`). 번들 없이 설치했다면 네 파일을 그
디렉터리에 손으로 복사해도 됩니다.

### 인터넷이 없는 호스트

`deploy/compose/offline-bundle.sh`로 모든 것을 파일로 옮깁니다. 빌드 장비(Docker, 인터넷 접근, git
체크아웃, `./gradlew :server:jibDockerBuild :agent:agent-dist:agentJar` 실행 뒤)에서:

```sh
deploy/compose/offline-bundle.sh save
```

`build/offline-bundle/argos-offline-<version>/`에 서버 이미지, 다이제스트로 고정된 ClickHouse·
PostgreSQL·nginx 이미지(linux/amd64), `deploy.tar`(커밋된 `deploy/` 디렉터리), 에이전트 jar,
호스트 에이전트 수집기 패키지(`host-agent/`, 옵션은 `bundle`과 같음), `SHA256SUMS`를 씁니다(수집기 패키지 없이 약 650 MB). 디렉터리 전체를 Argos 호스트로 복사한 뒤 그곳에서 실행합니다.

```sh
sudo ./offline-bundle.sh load            # /opt/argos에 풀기, 바꾸려면 --dest <dir>
cd /opt/argos/deploy/compose
```

`load`는 수집기 패키지도 `deploy/compose/downloads/host-agent/`에 둡니다.

`load`는 체크섬을 검사하고, 이미지를 불러오고, 고정된 참조가 모두 pull 없이 풀리는지 확인합니다.
containerd 이미지 저장소를 쓰는 Docker Engine이 필요합니다(Docker Engine 29 신규 설치의 기본값,
`docker info -f '{{.DriverStatus}}'`에 `io.containerd.snapshotter`가 보임). 기존(classic) 이미지
저장소에서는 고정 다이제스트가 `docker load` 뒤에 남지 않으므로, 아무것도 불러오기 전에 멈추고 전환
방법을 출력합니다. 그다음 `/opt/argos/deploy/compose`에서 4장부터 진행하세요.

## 4. gRPC 인증서 준비

에이전트는 TLS로 포트 `9100`에 접속하고, 호스트 이름을 포함해 서버 인증서를 검증합니다. 서버는
인증서와 키가 없으면 기동하지 않고, `argos-compose.sh up`도 두 파일을 검사합니다. 첫 기동 전에 놓으세요.

| 파일 | 내용 | 모드와 소유자 |
|---|---|---|
| `tls/server.crt` | 서버 인증서와 그 뒤에 이어지는 중간 CA 인증서(PEM) | `0644` |
| `tls/server.key` | 개인 키, 암호화하지 않은 PKCS#8 PEM(첫 줄이 대시 사이의 `BEGIN PRIVATE KEY`) | `0600`, uid `10001` 소유 |

인증서의 주체 대체 이름(SAN)에는 에이전트가 쓰는 주소를 모두 넣어야 합니다. DNS 이름(예:
`argos.example.com`)과, 에이전트가 IP 주소로 접속한다면 그 IP 주소입니다.

### 방법 A: 조직의 인증서

인증 기관에 위 이름을 넣은 서버 인증서를 요청하고 파일을 복사하세요.

```sh
mkdir -p tls && chmod 0700 tls
cp /path/to/argos.example.com.crt tls/server.crt
cp /path/to/argos.example.com.key tls/server.key
```

키의 첫 줄이 대시 사이의 `BEGIN PRIVATE KEY`가 아니면 다음 명령으로 PKCS#8로 변환하세요. 예를 들어
`BEGIN RSA PRIVATE KEY`(PKCS#1) 키나 `BEGIN EC PRIVATE KEY`(SEC1) 키입니다. EC 키 앞에
`BEGIN EC PARAMETERS` 블록이 있어도 같은 명령으로 됩니다.

```sh
openssl pkcs8 -topk8 -nocrypt -in /path/to/argos.example.com.key -out tls/server.key
```

첫 줄이 `BEGIN ENCRYPTED PRIVATE KEY`이면 대신 키의 암호를 풉니다. `openssl`이 암호를 묻습니다.

```sh
openssl pkcs8 -in /path/to/argos.example.com.key -out tls/server.key
```

그다음 결과의 첫 줄을 확인하세요.

```sh
head -n 1 tls/server.key
```

`-----BEGIN PRIVATE KEY-----`가 출력되어야 합니다.

에이전트의 JVM이 그 CA를 이미 신뢰하지 않는다면, 에이전트에는 이 인증서를 발급한 CA 인증서(체인)가
필요합니다.

### 방법 B: 자체 CA로 만든 평가용 인증서

평가할 때는 작은 자체 CA와 그 CA가 서명한 서버 인증서를 만듭니다. 두 변수를 에이전트가 쓸 이름과
주소로 바꾼 뒤 명령을 그대로 실행하세요.

```sh
CERT_DNS=argos.example.com
CERT_IP=192.0.2.10
mkdir -p tls && chmod 0700 tls
openssl req -x509 -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -sha256 -days 1095 -nodes \
  -subj "/CN=Argos evaluation CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -keyout tls/ca.key -out tls/ca.crt
openssl req -newkey ec -pkeyopt ec_paramgen_curve:prime256v1 -sha256 -nodes -subj "/CN=$CERT_DNS" \
  -keyout tls/server.key -out tls/server.csr
printf 'subjectAltName=DNS:%s,IP:%s\nextendedKeyUsage=serverAuth\nkeyUsage=critical,digitalSignature\n' \
  "$CERT_DNS" "$CERT_IP" > tls/server.ext
openssl x509 -req -sha256 -days 365 -in tls/server.csr \
  -CA tls/ca.crt -CAkey tls/ca.key -CAcreateserial \
  -extfile tls/server.ext -out tls/server.crt
openssl verify -CAfile tls/ca.crt tls/server.crt
rm -f tls/server.csr tls/server.ext tls/ca.srl
```

마지막 `openssl verify`가 `tls/server.crt: OK`를 출력합니다. 만들어지는 파일:

- `tls/ca.crt`: CA 인증서. 모든 에이전트 호스트에 복사합니다(`server.tls.ca-file`,
  [9장](#9-첫-에이전트-연결)).
- `tls/ca.key`: CA 키. 서버에서 안전한 곳으로 옮기세요. 다음 서버 인증서를 발급할 때만 필요하며,
  서버는 이 파일을 읽지 않습니다.
- `tls/server.crt`, `tls/server.key`: 서버 인증서(1년 유효)와 키.

### 방법 C: 짧은 평가용 자체 서명 인증서

테스트 호스트에서 빨리 평가해 보려면 [1단계](#1단계-설정과-비밀값-생성)에서 `argos-env-init.sh`가 자체
서명 인증서를 만들게 할 수 있습니다. 에이전트가 쓸 이름과 IP 주소를 모두 쉼표로 구분해
`--self-signed-tls`에 주세요.

```sh
sudo ./argos-env-init.sh --public-url http://localhost:8080 --self-signed-tls argos.example.com,192.0.2.10
```

`tls/server.crt`(`0644`, 365일 유효, 이름은 subject alternative name으로: 이름은 `DNS:`, IPv4·IPv6
주소는 `IP:`)와 `tls/server.key`(`0600`, Linux Docker Engine에서는 소유자 uid `10001`)를 쓰고, 평가 전용
인증서라는 경고를 출력합니다. `openssl` 1.1.1 이상이 필요하고(없으면 종료 코드 2), 기존
`tls/server.crt`나 `tls/server.key`는 바꾸지 않습니다(종료 코드 2). 새로 만들려면 먼저 지우세요. 이
옵션 없이는 만들지 않습니다.

각 에이전트는 바로 이 인증서를 신뢰해야 합니다. `tls/server.crt`를 에이전트 호스트에 복사하고
`server.tls.ca-file`에 지정하세요([9장](#9-첫-에이전트-연결)). 뒤에 CA가 없으므로 인증서를 새로 만들면
새 파일을 모든 에이전트에 다시 복사해야 합니다. 운영 환경에는 쓰지 말고 [방법 A](#방법-a-조직의-인증서)나
[방법 B](#방법-b-자체-ca로-만든-평가용-인증서)처럼 자체 CA를 쓰세요.

### 키를 서버에 넘기기

어느 방법이든 모드를 정하고 키를 서버의 사용자인 uid `10001`에게 넘기세요.

```sh
chmod 0644 tls/server.crt
chmod 0600 tls/server.key
sudo chown 10001:10001 tls/server.key
```

### 운영 환경의 인증서

CA를 2단으로 운영하세요. 키가 서버에 닿지 않는 오프라인 루트 CA(약 10년)와, 1년짜리 서버 인증서에
서명하는 발급용 중간 CA(약 3년)입니다. 에이전트는 중간 CA와 루트 CA 인증서를 PEM 파일 하나로
`server.tls.ca-file`에 받습니다. 폐기 확인(CRL, OCSP)은 하지 않습니다. 키가 유출되면 CA를 바꾸고 새
`server.tls.ca-file`을 에이전트에 배포하세요.

서버 인증서는 만료 전에 갱신합니다. 새 키도 처음 키처럼 암호화하지 않은 PKCS#8이어야 합니다(확인과
변환은 [방법 A](#방법-a-조직의-인증서)에 있습니다). `compose restart`는 `argos-compose.sh up`처럼 파일을
검사하지 않습니다. 그러니 다시 시작하기 전에 파일을 바꾸고 키를 다시 서버에 넘기세요. 이전 키는 uid
`10001` 소유이고 바꾼 파일은 root 소유일 수 있으므로 명령에 `sudo`를 씁니다.

```sh
sudo cp /path/to/new-server.crt tls/server.crt
sudo cp /path/to/new-server.key tls/server.key
sudo chmod 0644 tls/server.crt
sudo chmod 0600 tls/server.key
sudo chown 10001:10001 tls/server.key
```

다시 시작하기 전에 파일을 확인하세요.

```sh
ls -ln tls/
openssl x509 -noout -ext subjectAltName -enddate -in tls/server.crt
```

`ls -ln`에서 `server.key`는 `-rw-------`이고 소유자와 그룹이 `10001 10001`이어야 하며, `server.crt`는
`-rw-r--r--`이어야 합니다. `openssl x509`는 새 인증서의 이름과 새 만료일(`notAfter`)을 출력합니다. 그다음
서버를 다시 시작하고, 다시 healthy가 되는지(1분 정도 걸릴 수 있음)와 로그의 마지막 `gRPC collector` 줄이
`(TLS 1.2+, JDK provider)`를 포함하는지 확인하세요.

```sh
sudo ./argos-compose.sh compose restart server
sudo ./argos-compose.sh status
sudo ./argos-compose.sh logs --no-color server | grep "gRPC collector" | tail -n 1
```

서버가 기동하지 않으면 로그에 인증서나 키 파일과 문제가 나옵니다([문제 해결](#11-문제-해결)).

에이전트에서 인증서 검사를 끄지 마세요(`server.tls.insecure-skip-verify`). 수집기를 평문으로 운영하지도
마세요. 에이전트 토큰과 수집한 데이터 전체가 읽을 수 있는 상태로 네트워크를 지나갑니다.

## 5. 단계별 설치

### UI 주소 정하기

UI의 세션 쿠키는 `Secure`입니다. 브라우저는 평문 HTTP로는 `localhost`에만 이 쿠키를 보냅니다. 그래서
다른 컴퓨터에서 `http://<host>:8080`으로는 로그인할 수 없습니다. 사용자가 UI를 어떻게 열지 지금
정하세요. 그 주소가 1단계에서 주는 **공개 URL**입니다.

| 브라우저 위치 | 브라우저 주소이자 공개 URL |
|---|---|
| Argos 호스트 자체 | `http://localhost:8080` |
| 작업용 컴퓨터, SSH 터널 경유: `ssh -N -L 8080:127.0.0.1:8080 <user>@<host>` | `http://localhost:8080` |
| 어디서나, HTTPS 리버스 프록시 경유([8장](#8-리버스-프록시443-https)) | `https://argos.example.com` |

공개 URL은 브라우저 주소 표시줄의 주소(스킴, 호스트, 포트)와 정확히 같아야 합니다. 서버는 다른
출처에서 온 변경 요청과 WebSocket을 거부하고, 링크에 이 URL을 씁니다.

`.env`에 `ARGOS_SECURITY_COOKIE_SECURE=false`를 두면 서버가 세션 쿠키를 평문 HTTP로 어느 호스트에나
보냅니다. 신뢰할 수 있는 네트워크에서 잠깐 평가할 때만 쓰세요. 이때 세션 쿠키는 읽을 수 있는 상태로
네트워크를 지나가고, 서버는 기동할 때마다 경고를 기록합니다.

### 1단계: 설정과 비밀값 생성

```sh
sudo ./argos-env-init.sh --public-url http://localhost:8080
```

위 표에서 정한 공개 URL을 쓰세요. `--public-url`이 없으면 스크립트는 `http://<host name>:8080`을
쓰는데, 이 주소는 `ARGOS_SECURITY_COOKIE_SECURE=false`와 함께일 때만 브라우저에서 동작합니다.

공개 URL이 평문 `http://`이고 호스트가 `localhost`, `127.0.0.1`, `[::1]`이 아니면, 스크립트는 다른
컴퓨터에서 로그인이 실패한다는 경고를 위 표의 선택지와 `ARGOS_SECURITY_COOKIE_SECURE=false`와 함께
출력합니다. 오류가 아니라 경고이므로 종료 코드는 0입니다. `.env`의 `ARGOS_WEB_PUBLIC_URL`(또는 경고가
말하는 다른 설정)을 바꾸고 `sudo ./argos-compose.sh up`을 다시 실행하세요. 그래도 그런 주소로 로그인하면
로그인 화면이 브라우저가 세션 쿠키를 저장하지 않았다고 알려 줍니다.

이 스크립트는 다음을 합니다.

1. 사전 조건(Docker 24 이상, Compose v2.24 이상, `openssl`, 디스크 여유 공간 20 GB 이상, Docker에 보이는
   메모리 7168 MiB 이상, 즉 최소 사양 8 GB([7.1절](#71-메모리)), Linux Docker Engine에서는 root)을
   검사하고, 빠진 것이 있으면 그 목록과 함께 종료 코드 2로 멈춥니다.
2. Docker가 보고하는 메모리로 컨테이너 메모리 상한과 서버 힙을 계산합니다([7.1절](#71-메모리)).
3. `secrets/`(모드 `0700`)를 만들고 비밀번호나 키마다 파일 하나(모드 `0600`, uid `10001` 소유)를
   씁니다. 각각 암호학적으로 안전한 난수 생성기로 만듭니다. PostgreSQL 계정, ClickHouse 계정 세 개,
   마스터 키, 메트릭 토큰입니다.
4. ClickHouse 비밀번호의 SHA-256 해시를 `secrets/clickhouse.env`(`0600`)에 씁니다. ClickHouse는 비밀번호
   대신 이 해시를 읽습니다.
5. 비밀값 없이 설정만 `.env`(`0600`)에 씁니다.
6. 무엇이든 해시하기 전에, 비어 있거나 12자보다 짧거나 `changeme`, `password`, `argos`, `admin`,
   `postgres`, `clickhouse`, `123456`, `qwerty`, `default` 중 하나인 비밀값을 거부합니다(종료 코드 3.
   `secrets/`에 직접 놓은 파일에 해당합니다).
7. 메모리 계획과 다음 명령을 출력하고, 해당하면 위의 공개 URL 경고도 출력합니다.

기존 파일은 그대로 둡니다. `--force`를 주면 `.env`와 모든 비밀값을 바꿉니다([10장](#10-중지-재시작-제거)의
경고를 보세요). 비밀값은 출력하지 않습니다. 모든 옵션은 `--help`에 있습니다.

지금 `secrets/`(무엇보다 `secrets/master_key`)와 `tls/`를 이 호스트 밖에 백업하세요. 이 파일들이 없으면
데이터 볼륨을 다시 쓸 수 없습니다.

### 2단계: 스택 시작

```sh
sudo ./argos-compose.sh up
```

`up`은 `.env`, `secrets/`, `tls/`(존재, 모드, 소유자)와 서버 이미지가 있는지 검사한 뒤 PostgreSQL과
ClickHouse를 시작하고, 둘 다 healthy가 될 때까지 기다린 다음 서버를 시작해 healthy가 될 때까지
기다립니다(최대 600초, `--timeout`으로 바꿈). 첫 기동 때 서버가 데이터베이스 스키마를 만들며 1분 정도
걸립니다. 실패하면 [문제 해결](#11-문제-해결)을 보세요.

### 3단계: 상태 확인

```sh
sudo ./argos-compose.sh status
```

세 서비스가 모두 `healthy`로 나옵니다. 서버의 health 검사는 컨테이너 안에서
`http://127.0.0.1:8081/actuator/health`를 호출합니다. 서버 로그:

```sh
sudo ./argos-compose.sh logs server
```

### 4단계: 스모크 테스트 실행

```sh
sudo ./smoke.sh
```

`smoke.sh`는 설치된 상태를 검사하며 아무것도 바꾸지 않습니다. 설치 마법사는 열린 채로 남습니다.
검사하는 것:

- `.env`에 비밀값이 없고 모드가 `0600`이며, `secrets/`가 `0700`이고 그 안의 파일이 `0600`이며 비었거나
  짧거나 기본 비밀번호인 파일이 없는지
- 게시 포트가 정확히 `8080`과 `9100`(관리 포트를 게시했으면 `127.0.0.1:8081`, 리버스 프록시를 쓰면
  `443` 추가)이고 데이터베이스 포트가 게시되지 않았는지
- ClickHouse와 PostgreSQL이 `image.properties`에 고정된 이미지로 실행되는지
- `back` 네트워크가 internal이고 데이터베이스가 그 네트워크에만 연결되었는지
- 서버가 uid `10001`로 실행되고 `/data`에 쓸 수 있으며, 세 서비스가 모두 healthy인지
- 포트 `8080`에서 `/actuator/*`가 `404`인지
- 설치 마법사가 설정 토큰이 없거나 틀린 요청을 거부하는지(`403`), 설치를 마친 뒤라면 `404`로 답하는지

모두 통과하면 `smoke: passed`와 종료 코드 0으로 끝나고, 처음 위반한 항목에서 `smoke: FAIL`과 종료 코드
1로 멈춥니다. `NOT VERIFIABLE` 줄은 이 호스트에서 할 수 없는 검사를 알려 줍니다(예: POSIX 모드가 없는
파일 시스템의 파일 모드).

### 5단계: 첫 관리자 만들기

첫 기동 직후 서버에는 사용자가 없습니다. 서버는 설치 마법사를 보호하는 1회용 **설정 토큰**을 발급합니다.

- 서버 데이터 디렉터리의 `setup-token` 파일, 즉 `argos-data` 볼륨의 `/data/setup-token`(모드 `0600`,
  uid `10001`)과 서버 로그 한 줄에 기록됩니다. 파일에는 항상 현재 토큰이 있으니 파일에서 읽으세요.

  ```sh
  sudo ./argos-compose.sh compose exec server cat /data/setup-token
  ```

  또는 서버 로그에서 그런 줄 중 마지막 줄을 읽습니다(컨테이너 로그에는 이전 기동의 줄도 남아 있습니다).

  ```sh
  sudo ./argos-compose.sh logs --no-color server | grep "Setup token" | tail -n 1
  ```

  이 줄은 JSON입니다. `message` 끝의 콜론 뒤 값(닫는 따옴표 앞까지)이 토큰입니다(일부 생략, 토큰은
  가림).

  ```text
  server-1  | {"ts":"2026-11-15T09:00:12.345Z","level":"WARN","logger":"io.argos.server.auth.setup.SetupTokenBootstrap",...,"message":"Setup token (one use, valid for 30 minutes until 2026-11-15T09:30:12.341Z; same value in /data/setup-token): XXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXXX"}
  ```

- 서버 기동 뒤 30분 동안, 한 번만 유효합니다. 만료되면 서버를 다시 시작해 새 토큰을 받으세요. 재시작하면
  이전 토큰은 무효가 되니 파일에서 새 토큰을 다시 읽으세요.

  ```sh
  sudo ./argos-compose.sh compose restart server
  ```

`<공개 URL>/setup`에서 설치 마법사를 열고 단계를 진행합니다.

1. **설정 토큰**: 토큰을 붙여 넣습니다.
2. **관리자**: 사용자명(1~64자: 영문자, 숫자, `. _ @ + -`)과 비밀번호(12~128자, 흔한 비밀번호와
   사용자명, "argos"가 들어간 비밀번호는 거부됨)를 정합니다. 비밀번호는 두 번 입력합니다.
3. **IP 주소**: 모니터링하는 요청의 클라이언트 IP 주소를 어떻게 저장할지 고릅니다. 반드시 골라야 하며
   **마스킹(권장)**이 미리 선택되어 있습니다. 마스킹은 네트워크 부분만 남깁니다(`203.0.113.0`). **전체
   주소**는 개인정보 처리의 법적 근거가 있어야 하고, **수집 안 함**은 주소를 저장하지 않습니다.
4. **완료**: 관리자가 만들어지고 로그인됩니다. 이 화면은 첫 애플리케이션을 연결하는 방법을 알려 줍니다.
   `argos-compose.sh`의 `token create` 명령으로 에이전트 토큰을 만들고 애플리케이션을 에이전트와 함께
   시작합니다([9장](#9-첫-에이전트-연결)). 애플리케이션은 토큰을 만들면 바로 UI 위쪽의 애플리케이션
   선택기에 나옵니다. 에이전트가 연결됐는지 확인하는 방법은 [9장](#연결-확인)에 있습니다.

그러면 토큰은 무효가 되고 파일은 지워집니다. 이후 마법사는 닫힙니다. 설치 API는 `404`로 답하고
`/setup`은 "설치가 이미 끝났습니다"를 보여 줍니다.

이 버전에서는 유일한 관리자의 비밀번호를 잃으면 `down --volumes`로 제거한 뒤 다시 설치하는 방법뿐이며,
이때 모든 데이터가 지워집니다([10장](#10-중지-재시작-제거)). 비밀번호를 안전하게 보관하세요.

## 6. 무인 설치

스크립트로 설치할 때는 마법사 없이 관리자를 만듭니다. IP 수집 모드는 필수입니다.

```sh
sudo ./argos-env-init.sh --public-url https://argos.example.com --unattended --ip-mode masked
```

| `--ip-mode` | 의미 |
|---|---|
| `masked` | 네트워크 부분만 저장(권장) |
| `full` | 전체 주소 저장(법적 근거 필요) |
| `off` | 클라이언트 주소를 저장하지 않음 |

`--unattended`를 주면 스크립트가 `secrets/admin_password`(무작위 24자)도 만들고, `.env`에
`ARGOS_UNATTENDED=true`, `ARGOS_IP_MODE`, `ARGOS_ADMIN_USERNAME`(기본 `admin`, 또는 `--admin-user`)을
씁니다. 그다음 평소처럼 시작합니다(`sudo ./argos-compose.sh up`, `sudo ./smoke.sh`).
설치 직후 아직 아무도 비밀번호를 바꾸기 전이라면 `sudo ./smoke.sh --check-admin-login`이
`secrets/admin_password`로 로그인해 비밀번호 변경이 필요한지 확인하고 다시 로그아웃합니다. 비밀번호를
바꾼 뒤에는 실패합니다.

서버는 첫 기동 때 관리자를 만듭니다. 설정 토큰은 발급되지 않고 마법사는 `404`로 답합니다. 그
사용자명과 `secrets/admin_password`의 비밀번호로 로그인하세요.

```sh
sudo cat secrets/admin_password
```

UI가 먼저 새 비밀번호를 정하라고 합니다. 그 뒤로 이 파일로는 접근할 수 없으며, 관리자가 있으면 서버는
이 파일을 다시 읽지 않습니다.

비밀번호 파일이 없거나 읽을 수 없거나, 비밀번호가 비밀번호 정책에 맞지 않거나, `ARGOS_IP_MODE`가
없으면 서버는 문제를 밝히는 메시지와 함께 기동을 거부합니다. 그룹이나 다른 사용자가 비밀번호 파일을
읽을 수 있으면 경고를 기록합니다.

이 버전에서는 유일한 관리자의 비밀번호를 잃으면 `down --volumes`로 제거한 뒤 다시 설치하는 방법뿐이며,
이때 모든 데이터가 지워집니다([10장](#10-중지-재시작-제거)). 새 비밀번호를 안전하게 보관하세요.

## 7. 설정

`.env`는 `argos-env-init.sh`가 씁니다. `.env.example`에 모든 변수가 한 줄 설명과 함께 있습니다. 설정을
바꾸려면 `.env`를 (root로) 고치고 `sudo ./argos-compose.sh up`을 다시 실행하세요. 이 용도로
`argos-env-init.sh --force`를 쓰지 마세요. 비밀값까지 바뀝니다.

### 7.1 메모리

| 변수 | 의미 |
|---|---|
| `ARGOS_SERVER_MEM` | 서버 컨테이너의 메모리 상한 |
| `ARGOS_SERVER_JAVA_OPTS` | 서버 JVM의 힙(`-Xms`, `-Xmx`). 나머지 JVM 옵션은 이미지가 더합니다 |
| `ARGOS_CH_MEM` | ClickHouse 컨테이너의 메모리 상한 |
| `ARGOS_CH_MAX_SERVER_MEMORY_USAGE` | ClickHouse 자체 메모리 상한, 바이트(`max_server_memory_usage`) |
| `ARGOS_CH_WRITER_MAX_MEMORY_USAGE`, `ARGOS_CH_READER_MAX_MEMORY_USAGE` | insert 하나와 쿼리 하나의 메모리 상한, 바이트 |
| `ARGOS_PG_MEM` | PostgreSQL 컨테이너의 메모리 상한 |
| `ARGOS_PG_SHARED_BUFFERS`, `ARGOS_PG_EFFECTIVE_CACHE_SIZE` | PostgreSQL `shared_buffers`와 `effective_cache_size` |

스크립트는 Docker가 보고하는 메모리로 이 값을 계산합니다(`--ram-mb`로 바꿀 수 있음). 예산은 컨테이너
상한으로 셉니다.

| 항목 | 규칙 | 하한 | 상한 |
|---|---|---|---|
| 서버 힙 | 0.25 x RAM | 2 GiB | 16 GiB |
| 서버 컨테이너 | 힙 + 1 GiB | | |
| PostgreSQL `shared_buffers` | 0.03 x RAM | 256 MB | 4 GB |
| PostgreSQL 컨테이너 | 3 x `shared_buffers` | 1 GiB | |
| ClickHouse 컨테이너 | 0.47 x RAM / 0.9(약 0.52 x RAM) | 3 GiB | 72818 MiB |
| ClickHouse 상한(`max_server_memory_usage`) | 0.9 x ClickHouse 컨테이너 | | |
| 서버 컨테이너 + PostgreSQL 컨테이너 + ClickHouse 컨테이너 | 최대 0.9 x RAM, ClickHouse 컨테이너부터 3 GiB까지 줄임 | | |
| 최소 사양 구간(Docker에 보이는 메모리 7168~7964 MiB) | ClickHouse 컨테이너를 2.5 GiB까지, 그다음 서버 힙을 1.5 GiB까지 줄임 | ClickHouse 2.5 GiB, 힙 1.5 GiB | |
| insert 하나 / 쿼리 하나 | ClickHouse 상한의 4/15 / 2/5 | | |

Docker에 보이는 메모리가 7965 MiB 이상이면 이 규칙이 늘 들어맞습니다(서버 3072 + PostgreSQL 1024 +
ClickHouse 3072 MiB = 7168 MiB가 0.9 x RAM 이하). 8 GB 호스트는 Docker에 그보다 적은 약 7.5~7.9 GiB로
보입니다. 7168~7964 MiB에서는 스크립트가 **최소 사양 구간**을 쓰고 경고를 출력합니다. ClickHouse
컨테이너를 2.5 GiB까지 줄이고(상한은 그대로 컨테이너의 0.9배), 그것으로 모자랄 때만 서버 힙을 1.5 GiB까지
줄입니다(서버 컨테이너는 그대로 힙 + 1 GiB). 이런 호스트는 평가나 작은 부하에만 쓰고, 부하가 커지기 전에
메모리를 늘리세요. 7168 MiB 미만이면 스크립트는 종료 코드 2로 멈춥니다.

메모리 크기 다섯 가지에서의 결과(MiB):

| RAM | 서버 컨테이너 / 힙 | ClickHouse 컨테이너 / 상한 | PostgreSQL 컨테이너 / `shared_buffers` | 컨테이너 합계 / 예산 |
|---|---|---|---|---|
| 7168, 최소(구간) | 2867 / 1843 | 2560 / 2304 | 1024 / 256 | 6451 / 6451 |
| 7680, 흔한 8 GB 호스트(구간) | 3072 / 2048 | 2816 / 2534 | 1024 / 256 | 6912 / 6912 |
| 8 GiB (8192) | 3072 / 2048 | 3276 / 2948 | 1024 / 256 | 7372 / 7372 |
| 16 GiB (16384) | 5120 / 4096 | 8152 / 7336 | 1473 / 491 | 14745 / 14745 |
| 32 GiB (32768) | 9216 / 8192 | 17112 / 15400 | 2949 / 983 | 29277 / 29491 |

"16 GB" 호스트는 Docker에 그보다 조금 적은 메모리를 보여 주므로 값이 약간 낮게 나옵니다. 스크립트가
계획을 출력합니다. ClickHouse 자체 상한은 컨테이너 상한의 0.9배이므로, 커널이 컨테이너를 죽이기 전에
ClickHouse가 너무 큰 쿼리를 거부합니다. 16 GB보다 적으면 스크립트가 평가용 구성이라고 경고합니다.
값을 직접 바꿀 때는 이 관계를 지키세요.

서버 힙은 16 GB 호스트에서 4 GiB입니다. 컨테이너는 힙 위로 1 GiB를 남겨 직접 메모리(512 MiB),
메타스페이스, 스레드에 씁니다. 힙이 4 GiB이면 수집기의 메시지 크기 상한
(`argos.collector.max-message-bytes`, 기본 4 MiB)을 16 MiB 이하로 두세요.

### 7.2 관리 포트

서버는 관리 포트 `8081`에서 health 검사와 Prometheus 수집에 답합니다. 기본으로는 이 포트를 게시하지
않습니다. `.env`에

```sh
ARGOS_MGMT_EXPOSE=true
```

를 두면 `sudo ./argos-compose.sh up`이 같은 호스트의 Prometheus나 health 검사를 위해 호스트의
`127.0.0.1:8081`에만 게시합니다. `/actuator/health`는 열려 있고 상세를 보여 주지 않습니다.
`/actuator/prometheus`와 `/actuator/info`에는 `secrets/metrics_token`의 베어러 토큰
(`Authorization: Bearer ...`)과 `ARGOS_METRICS_ALLOW_CIDRS` 안의 클라이언트 주소(기본: 루프백과 Docker
사설 주소 대역)가 필요합니다. `/actuator/env`는 없습니다.

### 7.3 그 밖의 변수

| 변수 | 기본값 | 의미 |
|---|---|---|
| `ARGOS_SERVER_IMAGE` | 로컬 빌드 `argos-server:0.0.0-SNAPSHOT` | 서버 이미지(`--server-image`) |
| `ARGOS_WEB_PUBLIC_URL` | `http://<host name>:8080` | 브라우저에서 쓰는 UI 주소(`--public-url`, [5장](#ui-주소-정하기)) |
| `ARGOS_HTTP_BIND` | `0.0.0.0` | `8080`을 게시할 호스트 주소(`--http-bind`). 같은 호스트의 리버스 프록시 뒤라면 `127.0.0.1` |
| `ARGOS_GRPC_BIND` | `0.0.0.0` | `9100`을 게시할 호스트 주소(`--grpc-bind`) |
| `ARGOS_MGMT_EXPOSE` | `false` | 관리 포트를 `127.0.0.1`에 게시([7.2절](#72-관리-포트)) |
| `ARGOS_SNMP_TRAPS`, `ARGOS_SNMP_TRAP_BIND`, `ARGOS_SNMP_TRAP_PORT` | `false`, `0.0.0.0`, `162` | SNMP 트랩 수신기를 호스트 UDP 포트에 게시([18절](#18-snmp-트랩)) |
| `ARGOS_PROXY`, `ARGOS_PROXY_BIND` | `false`, `0.0.0.0` | `compose.proxy.yaml`의 리버스 프록시 시작, 그 포트 `443`의 호스트 주소([8장](#8-리버스-프록시443-https)) |
| `ARGOS_PROXY_SUBNET`, `ARGOS_PROXY_IP` | `172.16.240.0/24`, `172.16.240.254` | `front` 네트워크의 서브넷과 그 안의 프록시 고정 주소. 서버는 이 주소에서 온 `X-Forwarded-*` 헤더만 받아들입니다([8장](#8-리버스-프록시443-https)) |
| `ARGOS_UNATTENDED`, `ARGOS_IP_MODE`, `ARGOS_ADMIN_USERNAME` | `false` | 무인 설치([6장](#6-무인-설치)) |
| `ARGOS_START_PERIOD` | `60s` | 기동 후 서버 health 검사 실패를 세기 전에 기다리는 시간 |
| `ARGOS_LOG_LEVEL` | `INFO` | 서버 로그 레벨 |
| `ARGOS_TZ_DISPLAY` | `UTC` | 알림 메시지에 쓰는 시간대(데이터는 항상 UTC로 저장) |
| `ARGOS_RETENTION_XLOG_DAYS`, `ARGOS_RETENTION_PROFILE_DAYS`, `ARGOS_RETENTION_RAW_STAT_DAYS`, `ARGOS_RETENTION_METRIC_DAYS`, `ARGOS_RETENTION_ROLLUP_1M_DAYS`, `ARGOS_RETENTION_ROLLUP_1H_DAYS` | 30, 7, 14, 14, 90, 365 | 트랜잭션, 트랜잭션 단계, SQL·외부 호출 통계, 메트릭, 분·시간 롤업의 보존 일수([7.4절](#74-보존-감사-로그-마스터-키)). 관리 API로 정한 값이 이 값보다 우선합니다 |
| `ARGOS_METRICS_ALLOW_CIDRS` | 루프백과 Docker 사설 대역 | 관리 포트에 허용하는 클라이언트 |
| `ARGOS_SECURITY_COOKIE_SECURE` | `true` | `false`는 평문 HTTP로 잠깐 평가할 때만([5장](#ui-주소-정하기)) |

비밀값은 `.env`에 넣지 않습니다. `secrets/`에 두고 파일로 컨테이너에 전달합니다.

### 7.4 보존, 감사 로그, 마스터 키

**보존 변경.** `.env`의 `ARGOS_RETENTION_*` 변수를 고치고 서버를 재기동하거나(`sudo ./argos-compose.sh
compose up -d server`), 관리 API(`PUT /api/v1/admin/settings/retention`)로 값을 정합니다. API로 정한 값은
PostgreSQL에 남아 기동할 때마다 `.env`보다 우선합니다. 보존을 늘리면 즉시 적용되며 데이터를 다시 쓰지 않습니다.
줄이려면 확인(`"confirm": true`)이 필요하고, 서버는 새 보존 밖이 된 날을 백그라운드에서 분당 최대 10개 파티션씩
지우며 감사 로그(`RETENTION_CHANGED`)에 남깁니다. 테이블별 보존, 가장 오래된 날, 크기를 보거나 재기동 없이 설정값을
적용하려면 서버 컨테이너에서 서버 명령줄을 실행합니다.

```
sudo ./argos-compose.sh compose exec -e JAVA_TOOL_OPTIONS= server java -Xmx256m   -cp @/opt/argos/app/jib-classpath-file io.argos.server.ServerApplication admin retention show
```

(`retention apply`는 적용과 삭제를 즉시 합니다. `--json`을 붙이면 기계가 읽는 출력입니다.)

**감사 로그 보존.** 서버는 감사 로그를 `argos.retention.audit`(기본 365일) 동안 보관하며, 90일보다 짧으면 기동을
거부합니다. 매일 서버 시각 04:30에 도는 작업이 별도 PostgreSQL 계정 `argos_audit`(`secrets/pg_audit_password`)로
다음 달 파티션을 만들고 그보다 오래된 달을 통째로 지웁니다. 서버의 런타임 계정은 감사 행을 추가할 수만 있고 바꾸거나
지울 수 없으며, 데이터베이스 자체가 90일이 안 된 감사 행의 삭제를 거부합니다.

**비상 보존 단축.** ClickHouse 디스크가 90% 차면 서버는 가장 오래된 일 파티션을 오래된 데이터부터(트랜잭션 단계,
그다음 메트릭·통계, 그다음 트랜잭션) 1분에 하루 파티션 하나씩 지워 85% 아래로 내립니다. 오늘 데이터와 롤업은
지우지 않습니다. 지울 때마다 감사 로그(`RETENTION_EMERGENCY_DROP`), `retention_emergency` 이벤트,
`argos_retention_emergency_drops_total`에 남습니다. 95%부터는 ClickHouse 쓰기를 멈추고 디스크가 93% 아래로 내려올
때까지 데이터를 WAL에 보관합니다(`argos.wal.max-bytes`까지). 디스크 회수에는 10분 넘게 걸릴 수 있습니다. 그 전에
디스크를 늘리거나 보존을 줄이십시오.

**dead-letter 블록.** ClickHouse가 스키마·타입·파싱 오류로 세 번 거부한 데이터 블록은 `argos-data` 볼륨의
`/data/dead-letter`로 옮겨지고(디렉터리 0700, 파일 0600, 기본 최대 1GiB, `argos.writer.dead-letter.max-bytes`)
서버는 다음 데이터를 계속 적재합니다. 그 행은 서버 드롭으로 셉니다(`argos_collector_dropped_total{reason="dead_letter"}`,
서버 드롭 알림, 수집 상태 패널). `GET /api/v1/admin/storage/health`에 블록 수와 바이트가 나옵니다. 파일에는 수집
데이터가 들어 있고 자동으로 지워지지 않습니다. 서버 로그(블록마다 한 줄, ClickHouse 오류 코드 포함)에서 원인을 찾고,
필요하면 `INSERT INTO argos.<table> FORMAT RowBinaryWithNamesAndTypes`로 다시 적재한 뒤 지우십시오.

**마스터 키.** `secrets/master_key`가 없거나, 32바이트 키(hex 64자 또는 base64)가 아니거나, 그룹·다른 사용자가
읽을 수 있으면(POSIX 파일 시스템) 서버가 기동을 거부합니다. Windows 파일 시스템에서는 권한을 검사할 수 없어 검사를
건너뛰었다는 로그만 남깁니다. 이 키는 PostgreSQL의 알림 채널 설정, 웹훅 서명 키, 명령 결과, 애플리케이션 솔트를
암호화합니다. 백업과 함께, 그러나 다른 곳에 보관하십시오. 키 없는 PostgreSQL 백업은 읽을 수 없습니다. 키 교체 절차는
관리 명령 안내서(`argos-admin secrets rekey`)에 있습니다.

## 8. 리버스 프록시(443 HTTPS)

다른 컴퓨터에서 접속하려면 포트 443에서 HTTPS를 종단하는 리버스 프록시 뒤에 UI를 두세요.
`compose.proxy.yaml`은 스택에 nginx 프록시(이미지 다이제스트 고정, 설정 `config/proxy/nginx.conf`)를
더합니다. 시험은 Compose 설정과 `nginx -t`, 그리고 느린 클라이언트에게 큰 응답을 끝까지 넘기는지와
큰 요청 본문을 전달하는지를 검사합니다. `argos-install.sh`([빠른 설치](#빠른-설치))가 아래 단계를 대신하며, 프록시와 gRPC 포트에 같은
인증서를 씁니다.

`argos-compose.sh up`은 `docker compose up --wait` 뒤에 프록시를 포함한 모든 서비스가 실행 중인지
검사하고, Compose가 만들기만 하고 시작하지 않은 서비스는 한 번 더 시작합니다(Compose 5.8에서 확인:
프록시가 서버 healthcheck를 기다림). `smoke.sh`는 `ARGOS_PROXY=true`인데 프록시가 실행 중이 아니거나
`443`이 게시되지 않으면 실패하고, 443의 HTTPS가 서버까지 닿는지 검사합니다.

1. 사용자가 브라우저에 입력할 이름으로 발급한 프록시 인증서(체인 포함)와 암호화하지 않은 키를 놓습니다.

   | 파일 | 내용 |
   |---|---|
   | `tls/proxy.crt` | 인증서와 중간 CA 인증서(PEM) |
   | `tls/proxy.key` | 개인 키(PEM), 모드 `0600` |

2. `.env`에 다음을 둡니다.

   ```sh
   ARGOS_PROXY=true
   ARGOS_WEB_PUBLIC_URL=https://argos.example.com
   ARGOS_HTTP_BIND=127.0.0.1
   ```

   `ARGOS_PROXY=true`이면 `argos-compose.sh`가 `compose.proxy.yaml`을 더합니다. 이때
   `ARGOS_HTTP_BIND=127.0.0.1`은 필수입니다. 포트 `8080`이 이 호스트에서만 닿아야 어떤 클라이언트도
   프록시를 건너뛰지 못합니다(다른 값이면 `argos-compose.sh up`이 기동을 거부하고 `smoke.sh`가
   실패합니다). `ARGOS_PROXY_BIND`(기본 `0.0.0.0`)는 `443`의 호스트 주소입니다.

3. `sudo ./argos-compose.sh up`을 실행합니다. 이미 실행 중인 설치라면 먼저
   `sudo ./argos-compose.sh down`을 실행하세요(`--volumes` 없이, 데이터는 남습니다). 그래야 `front`
   네트워크가 아래의 고정 서브넷으로 다시 만들어집니다.

이 오버레이는 서버가 프록시의 `X-Forwarded-*` 헤더를 신뢰하게도 합니다. 그래서 클라이언트 주소(레이트
리밋, 감사 로그)와 `https` 스킴을 프록시에서 받습니다.

- 프록시는 `front` 네트워크에서 고정 주소 `ARGOS_PROXY_IP`(기본 `172.16.240.254`)를 쓰며, 이 주소는
  서브넷 `ARGOS_PROXY_SUBNET`(기본 `172.16.240.0/24`) 안에 있습니다. 서버는 이 주소에서 온 헤더만
  받아들입니다. LAN이 이 대역을 쓰면 `.env`에서 두 변수를 비어 있는 대역으로 바꾸세요.
  `argos-compose.sh`가 `ARGOS_PROXY_IP`에서 서버 설정을 만듭니다.
- 프록시는 `X-Forwarded-For`를 자신에게 접속한 클라이언트의 주소로 덮어씁니다. 그래서 클라이언트가
  직접 보낸 값은 남지 않습니다.

다른 프록시를 쓴다면 다음을 지켜야 합니다.

- 포트 `8080`에 닿는 유일한 길이어야 합니다. 프록시가 같은 호스트에 있으면 `ARGOS_HTTP_BIND=127.0.0.1`을
  둡니다. 프록시가 다른 호스트에 있을 때 ufw나 firewalld 같은 호스트 방화벽은 이 포트를 막지 못합니다.
  Docker가 게시한 포트는 방화벽의 INPUT 규칙이 패킷을 보기 전에 컨테이너로 전달되기 때문입니다(Docker
  문서: [Packet filtering and firewalls](https://docs.docker.com/engine/network/packet-filtering-firewalls/)).
  대신 다음 중 하나를 쓰세요.
  - `ARGOS_HTTP_BIND`를 프록시만 닿는 Argos 호스트의 주소로 둡니다. 예를 들어 프록시와 Argos 호스트
    사이 네트워크의 주소입니다(`smoke.sh`가 `8080`이 그 주소에만 게시됐는지 검사합니다).
  - 또는 `DOCKER-USER` 체인([Docker with iptables](https://docs.docker.com/engine/network/firewall-iptables/))이나
    Argos 호스트 앞단의 네트워크 방화벽에서 포트 `8080`을 프록시 주소에만 허용합니다.
- 운영자의 인증서로 TLS를 종단하고 서버의 포트 `8080`으로 전달합니다.
- 서버가 HTTPS임을 알 수 있도록 `X-Forwarded-Proto`를 전달합니다.
- `X-Forwarded-For`를 프록시가 본 클라이언트 주소로 설정합니다. 클라이언트가 보낸 값에 덧붙이지 말고
  덮어씁니다(nginx라면 `proxy_set_header X-Forwarded-For $remote_addr;`).
- `/ws`의 WebSocket 업그레이드를 통과시킵니다(UI 실시간 갱신).
- 요청 본문을 10 MB까지 받고, 유휴 연결을 65초 이상 유지합니다.
- 보안 헤더를 더하지 않습니다. 서버가 붙입니다.

그리고 `compose.override.yaml`에서 서버에 두 설정을 함께 주세요.

```yaml
services:
  server:
    environment:
      SERVER_FORWARD_HEADERS_STRATEGY: native
      # The proxy's address as the server sees it, as a regular expression (dots escaped).
      SERVER_TOMCAT_REMOTEIP_INTERNALPROXIES: '192\.0\.2\.10'
```

`SERVER_TOMCAT_REMOTEIP_INTERNALPROXIES`가 없으면 서버는 모든 사설 주소와 루프백 주소에서 온 이 헤더를
신뢰합니다. 다른 호스트의 프록시는 자기 주소로 보입니다. 같은 호스트에서 `127.0.0.1:8080`으로 접속하는
프록시는 `front` 네트워크의 게이트웨이 주소로 보입니다. Docker가 게시된 포트를 그 주소에서 전달하기
때문입니다(`127.0.0.1:8080`으로 들어오는 다른 로컬 접속도 모두 그 주소에서 옵니다). 이 주소는
`docker network inspect argos_front --format '{{range .IPAM.Config}}{{.Gateway}}{{end}}'`로 확인합니다
(`argos`는 사용하는 `COMPOSE_PROJECT_NAME`으로 바꾸세요). `front`의 서브넷은 Docker가 네트워크를 만들 때
고르므로 `down` 뒤에 게이트웨이가 바뀔 수 있습니다. 주소와 정규식이 계속 맞도록 `compose.override.yaml`에서
서브넷을 고정하세요(`networks:` / `front:` / `ipam:` / `config:` / `- subnet: <대역>`).

gRPC(`9100`)는 프록시를 거치지 않습니다. 에이전트는 서버에 직접 접속하고 서버가 TLS를 직접 종단합니다.

## 9. 첫 에이전트 연결

### 에이전트 토큰 만들기

애플리케이션마다 에이전트 토큰이 필요합니다. 스택이 실행 중일 때 Argos 호스트에서 만드세요(서버가
healthy여야 합니다. 이 명령은 서버 컨테이너 안에서 서버의 토큰 서비스 `argos-admin token create`를
실행합니다).

```sh
sudo ./argos-compose.sh token create --app order-api --env prod
```

| 옵션 | 의미 |
|---|---|
| `--app <name>` | 에이전트가 `app.name`으로 보고하는 애플리케이션 이름(`A-Z a-z 0-9 . _ -` 1~64자). 없으면 만듦 |
| `--env <env>` | `app.env`와 같은 환경(`prod`, `staging` 등, 최대 32자) |
| `--expires-days <N>` | 선택: N일 뒤 토큰 만료(1~3650, 기본 365). 서버 기본 알림 규칙(인증서·토큰 만료)이 만료 전에 경고합니다 |

명령은 토큰을 에이전트 설정 예시와 함께 **한 번만** 출력합니다. Argos는 SHA-256 해시만 보관하므로,
토큰을 저장할 때까지([토큰 저장](#토큰-저장)) 출력을 화면에 남겨 두세요. 애플리케이션 하나에 활성
토큰은 최대 5개이며, 여섯 번째는 종료 코드 4로 거부됩니다. 토큰은 자기 애플리케이션과, 그 에이전트가
등록한 같은 이름의 다른 환경(최대 8개)에만 씁니다. 발급한 토큰은 모두 감사 로그(`TOKEN_ISSUED`)에
기록되며, 거부된 여섯 번째 시도도 기록됩니다(결과 `rejected`, 사유 `token_limit`).

### 에이전트 jar 준비

가장 쉬운 방법은 Argos 서버에서 에이전트를 내려받아, 들어 있는 `install.sh`가 이 장의 나머지(디렉터리,
권한, 설정, 토큰 파일, 사전 점검, 업그레이드)를 하게 하는 것입니다: [에이전트 설치](agent.md)(영어).

```sh
wget https://argos.example.com/downloads/argos-agent.tar.gz
echo '<tarball SHA-256>  argos-agent.tar.gz' | sha256sum -c -
tar xzf argos-agent.tar.gz
sudo ./argos-agent/install.sh --app order-api --env prod --user app --server argos.example.com:9100 --jar-sha256 <jar SHA-256>
```

서버는 `/downloads/argos-agent.tar.gz`와 `/downloads/argos-agent.jar`를 로그인 없이 HTTPS로 제공하며, 늘 서버
자신과 같은 버전의 에이전트입니다. UI의 설치 안내가 서버가 밝힌 SHA-256(`GET /api/v1/about`의
`agent_download`)을 채워 주므로 오는 길에 바뀐 파일은 설치 전에 거부됩니다. 아래는 수동 단계입니다.

[3장](#3-파일과-서버-이미지-준비)의 빌드 장비에서, 저장소 루트에서 에이전트 jar를 빌드합니다. 서버
이미지처럼 이 빌드도 [시간 예산](#13-시간-예산과-테스터-체크리스트)에서 따로 기록합니다.

```sh
./gradlew :agent:agent-dist:agentJar
```

`agent/agent-dist/build/libs/argos-agent-<version>.jar`(예: `argos-agent-0.0.0-SNAPSHOT.jar`)에
만들어집니다. 이 파일과 [4장](#4-grpc-인증서-준비)의 CA 인증서(평가용 CA라면 `tls/ca.crt`)를
애플리케이션 호스트로 복사하세요. 예를 들어 `scp`로 홈 디렉터리에 둡니다. 이후 명령은 그 디렉터리에서
실행합니다.

### 에이전트 디렉터리 준비

애플리케이션 호스트에서 에이전트 파일은 `/opt/argos-agent`에 두며, 애플리케이션을 실행하는 사용자가
소유합니다. 그 사용자는 `/opt`에 디렉터리를 만들 수 없으므로, 디렉터리와 로그 디렉터리를 `sudo`로
만드세요. 두 변수를 애플리케이션을 실행하는 사용자와 그룹으로 바꾸세요.

```sh
APP_USER=app
APP_GROUP=app
sudo install -d -m 0750 -o "$APP_USER" -g "$APP_GROUP" /opt/argos-agent
sudo install -d -m 0700 -o "$APP_USER" -g "$APP_GROUP" /opt/argos-agent/logs
```

에이전트 jar와 CA 인증서를 같은 사용자 소유로 설치합니다.

```sh
sudo install -m 0644 -o "$APP_USER" -g "$APP_GROUP" argos-agent-0.0.0-SNAPSHOT.jar /opt/argos-agent/argos-agent.jar
sudo install -m 0644 -o "$APP_USER" -g "$APP_GROUP" ca.crt /opt/argos-agent/argos-ca.crt
```

### 에이전트 설정

현재 디렉터리의 `argos-agent.yml` 파일에 에이전트 설정을 씁니다. Argos 서버 주소와, 토큰의
애플리케이션 이름과 환경을 넣으세요.

```yaml
server:
  address: argos.example.com:9100
  tls:
    ca-file: /opt/argos-agent/argos-ca.crt
  token-file: /opt/argos-agent/token
app:
  name: order-api
  env: prod
log:
  dir: /opt/argos-agent/logs
```

모드 `0640`, 애플리케이션 실행 사용자 소유로 설치합니다.

```sh
sudo install -m 0640 -o "$APP_USER" -g "$APP_GROUP" argos-agent.yml /opt/argos-agent/argos-agent.yml
```

`server.address`는 서버 인증서에 있는 이름이나 주소여야 합니다. `log.dir`은 에이전트가 로그를 쓰는
디렉터리입니다(없으면 에이전트 jar 옆의 `../logs`, 거기에 쓸 수 없으면 JVM 임시 디렉터리 아래).
에이전트 설정 전체는 [docs/agent-config.md](../agent-config.md)에 있습니다.

### 토큰 저장

애플리케이션 사용자로, 명령줄이나 셸 기록에 토큰을 남기지 않고, 그 사용자만 읽을 수 있는 파일에 토큰을
쓰세요. 명령을 실행하고 `token create` 출력의 토큰을 붙여 넣은 뒤 Enter, Ctrl-D를 누르면 됩니다.

```sh
sudo -u "$APP_USER" sh -c 'umask 077 && cat > /opt/argos-agent/token'
```

그러면 `/opt/argos-agent/token`은 모드 `0600`이고 애플리케이션 사용자의 소유입니다.

### 에이전트를 붙여 애플리케이션 시작

JVM 옵션 하나를 더해 애플리케이션을 시작하세요. Java 8 애플리케이션이 TLS를 쓰려면 8u252 이상이
필요합니다.

```sh
-javaagent:/opt/argos-agent/argos-agent.jar=config=/opt/argos-agent/argos-agent.yml
```

### 연결 확인

1. 에이전트 로그에 서버와의 세션이 기록됩니다.

   ```sh
   sudo grep "collector session established" /opt/argos-agent/logs/argos-agent.log
   ```

2. 애플리케이션에 요청을 몇 번 보냅니다. 그다음 Argos에 로그인한 브라우저에서
   `<공개 URL>/api/v1/apps?q=order-api`(애플리케이션 이름으로 바꿈)를 엽니다. 응답의 애플리케이션에서
   `instances_up`이 `1` 이상이면 서버가 그 에이전트와 살아 있는 세션을 갖고 있다는 뜻입니다.
   애플리케이션 이름이 보이는 것만으로는 아무것도 증명하지 않습니다. `token create`가 에이전트가
   접속하기 전에 애플리케이션을 등록하기 때문입니다(그때 `instances_up`은 `0`). 같은 이유로 UI 위쪽의
   애플리케이션 선택기도 토큰을 만든 때부터 그 애플리케이션을 보여 줍니다. 페이지가 `401`로
   답하면 UI를 열고(로그인을 요구하면 다시 로그인) 페이지를 새로 고치세요. 애플리케이션과 인스턴스를
   보여 주는 UI 화면은 이 버전에 없습니다([12장](#12-이-버전에-없는-기능)).

## 10. 중지, 재시작, 제거

| 작업 | 명령 | 데이터 |
|---|---|---|
| 중지 | `sudo ./argos-compose.sh down` | 볼륨에 남음 |
| 다시 시작 | `sudo ./argos-compose.sh up` | |
| 서버만 다시 시작 | `sudo ./argos-compose.sh compose restart server` | |
| 제거, 데이터 전부 삭제 | `sudo ./argos-compose.sh down --volumes` | **삭제됨**: 모니터링 데이터, 사용자, 앱, 에이전트 토큰, 감사 로그 |
| 백업, 복구 | `sudo ./argos-compose.sh backup`, `sudo ./argos-compose.sh restore <세트>` | [15장](#151-백업과-복구) |
| 업그레이드, 롤백 | `sudo ./argos-compose.sh upgrade --image <이미지>`, `upgrade --rollback` | [15장](#152-업그레이드와-롤백) |
| 지원 요청용 진단 번들 | `sudo ./argos-compose.sh diag` | [15장](#153-진단-번들) |

`down --volumes` 뒤에 그 파일들로 다시 설치하지 않을 거라면 `secrets/`, `tls/`, `.env`도 지우세요.

볼륨을 유지하려는 설치에서는 `argos-env-init.sh --force`를 실행하지 마세요. 새 데이터베이스 비밀번호를
만들어, 볼륨에 저장된 계정과 맞지 않게 됩니다.

## 11. 문제 해결

설치를 마친 뒤 운영 중의 문제(적재 지연, 디스크, 에이전트 거부, 장애)는 [런북](../ops/runbook.md)(영어)을 보세요.

| 증상 | 원인과 해결 |
|---|---|
| `argos-env-init.sh`나 `argos-compose.sh`가 종료 코드 2로 끝남 | 사전 조건이 빠졌거나 옵션이 틀렸습니다. 메시지에 목록이 있습니다(예: Linux Docker Engine에서 root가 아님, Compose가 v2.24보다 오래됨, 디스크 여유 공간이 20 GB 미만, Docker에 보이는 메모리가 7168 MiB 미만([7.1절](#71-메모리)), `tls/server.key` 없음, 모드나 소유자가 틀림) |
| `argos-env-init.sh`가 종료 코드 3으로 끝남 | 비밀값이 비었거나 12자보다 짧거나 금지 목록에 있습니다. 생성된 비밀값은 그렇지 않습니다. `secrets/`에 직접 놓은 파일을 바꾸거나 지우세요 |
| `up`이 `port is already allocated`나 `address already in use`로 실패 | 다른 프로그램이 `8080`이나 `9100`을 씁니다. `sudo ss -ltnp`로 찾아 멈추거나, Argos를 다른 호스트 주소에 게시하세요(`ARGOS_HTTP_BIND`, `ARGOS_GRPC_BIND`) |
| 스택이 healthy가 되지 않음 | `sudo ./argos-compose.sh logs server`(와 `clickhouse`, `postgres`)를 읽으세요. 첫 기동은 스키마를 만듭니다. 디스크가 느리면 `.env`의 `ARGOS_START_PERIOD`를 올리거나(예: `180s`) `up --timeout`에 시간을 더 주세요 |
| umask `027`이나 `077`인 호스트에서 ClickHouse, PostgreSQL 또는 서버가 설정 파일을 읽지 못해 healthy가 되지 않음(`argos-compose.sh up`이 기동을 거부하고 파일을 알려 줌) | 체크아웃 때 컨테이너가 자기 사용자로 읽는 설정 파일에 다른 사용자의 읽기 권한이 빠졌습니다(파일 `0640`, 디렉터리 `0750`). `deploy/compose`에서 `sudo chmod -R a+rX ../clickhouse/config.d ../clickhouse/users.d ../postgres config`를 실행하세요. 이 파일들에는 비밀값이 없습니다 |
| 서버가 기동 중 `tls.cert-file`, `tls.key-file`, 또는 gRPC TLS 인증서에 관한 메시지와 함께 종료 | gRPC 인증서나 키가 없거나 uid `10001`이 읽을 수 없습니다(갱신 뒤라면 [4장](#운영-환경의-인증서)의 `chmod`, `chown` 명령을 다시 실행하세요). 또는 키가 암호화하지 않은 PKCS#8이 아닙니다. `tls/server.key`의 첫 줄이 대시 사이의 `BEGIN PRIVATE KEY`가 아니면 [방법 A](#방법-a-조직의-인증서)처럼 변환하세요 |
| 서버가 비밀번호 때문에 기동을 거부 | 비밀번호 파일이 비었거나 짧거나 금지된 기본값이거나(데이터베이스 계정), 관리자 비밀번호가 비밀번호 정책에 어긋납니다(무인 설치). 파일을 바꾸고 `up`을 다시 실행하세요 |
| 설치 마법사가 토큰이 틀렸거나 만료되었다고 함 | 토큰은 서버 기동 뒤 30분 동안, 한 번만 유효하고, 재시작하면 이전 토큰은 무효가 됩니다. 서버를 다시 시작하고(`sudo ./argos-compose.sh compose restart server`) 파일에서 새 토큰을 읽으세요: `sudo ./argos-compose.sh compose exec server cat /data/setup-token`(로그의 이전 토큰은 더 이상 쓸 수 없습니다) |
| 로그인 화면이나 설치 마법사의 마지막 단계가 브라우저가 세션 쿠키를 저장하지 않았다고 알려 주거나, 로그인하면 로그인 화면으로 돌아감 | 브라우저가 `localhost`가 아닌 호스트에는 평문 HTTP로 `Secure` 세션 쿠키를 저장하지 않거나(`argos-env-init.sh`가 이 공개 URL에 경고했습니다), `ARGOS_WEB_PUBLIC_URL`이 브라우저 주소와 다릅니다. UI를 `http://localhost:8080`(호스트에서 또는 SSH 터널 경유)이나 HTTPS 리버스 프록시로 열고, 그 주소를 `ARGOS_WEB_PUBLIC_URL`에 두세요([5장](#ui-주소-정하기)) |
| ClickHouse가 다시 시작되거나 쿼리가 메모리 오류로 실패 | 부하에 비해 ClickHouse 메모리가 부족합니다. 호스트 메모리를 늘리거나, `ARGOS_CH_MEM`을 `ARGOS_CH_MAX_SERVER_MEMORY_USAGE`, 쿼리별 상한 두 개와 함께 올리세요([7.1절](#71-메모리)) |
| 파일 모드를 검사할 수 없다는 경고 | 파일이 POSIX 모드가 없는 파일 시스템(Windows, NTFS)에 있습니다. 지원하는 운영 구성이 아닙니다. Linux 파일 시스템에 설치하세요 |
| Windows용 Docker Desktop에서 ClickHouse나 서버가 기동하지 않고 로그에 설정·비밀값·인증서 파일의 `Input/output error`(EIO)가 있음 | 파일의 Windows 경로가 약 180자보다 길면 Docker Desktop이 그 파일 하나를 root가 아닌 사용자로 도는 컨테이너(ClickHouse uid `101`, 서버 uid `10001`)에 넘기지 못합니다. 설치 디렉터리를 짧은 경로에 두세요(예: `C:\argos\deploy\compose`). Docker Desktop은 지원하는 운영 구성이 아닙니다([2장](#2-시작하기-전에)) |
| 에이전트가 TLS나 인증서 오류를 기록 | `server.address`가 인증서의 이름에 없거나, `server.tls.ca-file`이 그 인증서에 서명한 CA가 아닙니다 |
| `up`이나 `argos-install.sh`가 `these services do not run: proxy (created none)`이라고 하거나 443이 응답하지 않음 | Compose가 프록시를 만들고 시작하지 않았고, 한 번 더 시작해도 실패했습니다. `sudo ./argos-compose.sh logs proxy`를 읽고(인증서·키를 읽을 수 없음, 443을 다른 프로그램이 씀: `sudo ss -ltnp`) 고친 뒤 `sudo ./argos-compose.sh up`을 다시 실행하세요 |
| `argos-install.sh`가 인증서를 말하며 종료 코드 2 | 인증서가 `--domain`을 이름으로 갖지 않거나(와일드카드는 라벨 하나만), 키가 다른 인증서의 것이거나, 키가 암호화되어 있거나, 첫 인증서가 CA이거나, 만료되었습니다. 아무것도 바꾸지 않았습니다 |
| 브라우저는 받아들이는데 Java 에이전트가 서버 인증서를 거부 | 인증서 파일에 중간 CA 인증서가 없습니다(브라우저는 스스로 받아 오지만 Java는 그렇지 않음). `tls/server.crt`에 전체 체인을 두세요: `sudo ./argos-install.sh --cert <전체 체인> --key <키> --force` 또는 `--chain <중간 CA>` |
| `token create`가 종료 코드 4로 끝남 | 애플리케이션에 이미 활성 에이전트 토큰이 5개 있습니다 |
| 서버가 기동 중 `argos.master-key-file` 메시지를 남기고 끝남 | `secrets/master_key`가 없거나 형식이 틀렸거나 권한이 `0600`이 아닙니다(Linux Docker Engine에서는 소유자 `10001`). 백업에서 키를 복원하십시오. 기존 설치에 새 키를 만들면 저장된 비밀값을 더는 읽을 수 없습니다([7.4절](#74-보존-감사-로그-마스터-키)). Docker Desktop(Windows, macOS, WSL. 지원하는 운영 구성이 아님, [2장](#2-시작하기-전에))에서는 `secrets/`의 파일이 컨테이너 안에서 `0777`로 보입니다. `deploy/compose`에서 컨테이너로 소유자와 권한을 준 뒤(PowerShell에서는 `"${PWD}\secrets:/s"`, Git Bash에서는 `docker` 앞에 `MSYS_NO_PATHCONV=1`과 `"$(pwd -W)/secrets:/s"`) 다시 시작하세요: `docker run --rm --network none --user 0 --entrypoint sh -v "$PWD/secrets:/s" argos-server:0.0.0-SNAPSHOT -c 'chown 10001:10001 /s/* && chmod 0600 /s/*'` |
| `token create`가 server 서비스가 실행 중이 아니거나 healthy가 아니라고 함 | 스택을 시작하고(`sudo ./argos-compose.sh up`) `sudo ./argos-compose.sh status`에서 server가 healthy가 될 때까지 기다리세요. 토큰은 실행 중인 서버가 발급합니다 |
| `upgrade`가 종료 코드 2로 끝남 | 아무것도 바뀌지 않았습니다. 스택이 healthy가 아니거나, 이미지가 없거나 버전 라벨이 없거나, 새 버전이 더 오래되었거나 메이저 버전을 건너뜁니다(메시지에 이유가 있습니다) |
| `upgrade`가 종료 코드 1로 끝남 | 아무것도 바뀌지 않았습니다. 업그레이드 전 백업이 실패했습니다(위의 `backup.sh` 메시지가 원인을 알려 줍니다) |
| `upgrade`가 종료 코드 8로 끝남 | 서버가 새 이미지로 healthy가 되지 않았습니다. `sudo ./argos-compose.sh logs server`를 읽은 뒤 `sudo ./argos-compose.sh upgrade --rollback --yes`로 되돌리세요([15.2절](#152-업그레이드와-롤백)) |

## 12. 이 버전에 없는 기능

다음은 계획되어 있지만 이 버전에는 없습니다.

- 배포된 데모 이미지(로컬에서 빌드하세요, [14장](#14-데모-프로파일))
- systemd를 쓰는 `tar.gz` 아카이브 설치와 에어갭 번들
- 서명된 amd64·arm64 서버 이미지 릴리스
- 관리자 비밀번호를 재설정하는 `argos-admin` 명령

애플리케이션, 에이전트 토큰, 인스턴스, 사용자는 UI의 **관리** 메뉴에서 관리합니다(**애플리케이션**: 설치 안내와
한 번만 보이는 토큰, **에이전트 토큰**: 회전·폐기, **인스턴스 관리**, **사용자**). `argos-compose.sh token create`와
관리 API(`/api/v1/admin/apps/{appId}/tokens`)도 그대로 쓸 수 있습니다. 에이전트가 보낸 데이터는 인스턴스 상세,
XLog 화면, 트랜잭션 상세에서 봅니다([9장](#연결-확인)).

## 13. 시간 예산과 테스터 체크리스트

Argos 작업에 참여하지 않은 사람이 깨끗한 VM에서 이 가이드만 보고 처음 설치할 때의 예산입니다.
다운로드(소스, 빌드 의존성, 이미지)는 세지 않습니다. 소스로 서버 이미지와 에이전트 jar를 빌드하는
시간은 따로 기록합니다. 릴리스된 서버 이미지와 에이전트 jar가 그 단계를 대신하게 됩니다.

| # | 단계 | 장 | 예산 |
|---|---|---|---|
| 1 | 호스트 확인(Docker, Compose, `openssl`, 메모리, 디스크) | [2](#2-시작하기-전에) | 3분 |
| 2 | 파일 받기 | [3](#3-파일과-서버-이미지-준비) | 2분 |
| - | 서버 이미지 빌드(따로 기록) | [3](#3-파일과-서버-이미지-준비) | 세지 않음 |
| 3 | gRPC 인증서 준비 | [4](#4-grpc-인증서-준비) | 4분 |
| 4 | 설정과 비밀값 생성 | [5, 1단계](#1단계-설정과-비밀값-생성) | 2분 |
| 5 | healthy까지 스택 시작 | [5, 2~3단계](#2단계-스택-시작) | 4분 |
| 6 | 스모크 테스트 | [5, 4단계](#4단계-스모크-테스트-실행) | 2분 |
| 7 | 첫 관리자 만들기 | [5, 5단계](#5단계-첫-관리자-만들기) | 3분 |
| - | 에이전트 jar 빌드(따로 기록) | [9](#에이전트-jar-준비) | 세지 않음 |
| 8 | 첫 에이전트 연결: 토큰, 애플리케이션 호스트의 파일, 시작, 확인 | [9](#9-첫-에이전트-연결) | 8분 |
| | **합계(1~8단계)** | | **28분**(한도 30분) |

테스터 체크리스트: 이 표들을 복사해 단계마다 시작 시각과 끝 시각을 적고, 가이드가 불분명하거나 틀린
곳을 모두 적으세요.

| 항목 | 값 |
|---|---|
| 테스터(Argos 작업 참여 여부: 예 / 아니요) | |
| 날짜 | |
| 호스트: OS와 버전, CPU, RAM, 디스크 | |
| `docker version` / `docker compose version` | |
| 이 가이드의 소스 리비전 | |
| 다운로드 시간(소스, 이미지), 세지 않음 | |
| 서버 이미지와 에이전트 jar 빌드 시간, 따로 기록 | |

| # | 단계 | 시작 | 끝 | 분 | 문제, 불분명한 문장 |
|---|---|---|---|---|---|
| 1 | 호스트 확인 | | | | |
| 2 | 파일 받기 | | | | |
| - | 서버 이미지 빌드 | | | | |
| 3 | gRPC 인증서 준비 | | | | |
| 4 | 설정과 비밀값 생성 | | | | |
| 5 | healthy까지 스택 시작 | | | | |
| 6 | 스모크 테스트 | | | | |
| 7 | 첫 관리자 만들기 | | | | |
| - | 에이전트 jar 빌드 | | | | |
| 8 | 첫 에이전트 연결 | | | | |
| | **합계(1~8단계)** | | | | |

결과:

- 1~8단계 합계 30분 이내(예 / 아니요)
- `smoke.sh` 통과(예 / 아니요)
- 에이전트 로그에 `collector session established`가 있음(예 / 아니요)
- 애플리케이션에 요청을 보낸 뒤, 로그인한 브라우저의 `<공개 URL>/api/v1/apps?q=<애플리케이션>`에서
  `instances_up`이 `1` 이상([9장](#연결-확인))(예 / 아니요)

## 14. 데모 프로파일

데모 프로파일은 샘플 애플리케이션 두 개와 생성 트래픽으로 Argos를 한 대에서 실행합니다. 시작하고 1분
뒤면 모든 화면을 데이터와 함께 볼 수 있습니다. 인증서도 에이전트 설정도 필요 없습니다.

**평가 전용입니다.** 데모에서는 에이전트가 (내부 Docker 네트워크 안에서) 평문 gRPC로 데이터를 보내고,
UI에 "DEMO MODE: plaintext gRPC enabled, sample traffic" 배너(한국어 화면에서는 번역)가 보이며, 부하
생성기가 트래픽을 만듭니다. 실제 애플리케이션의 에이전트를 연결하거나 실제 데이터를 두지 마세요. 그런
용도라면 2~9장대로 설치하세요.

### 실행되는 것

| 서비스 | 하는 일 |
|---|---|
| `server`, `clickhouse`, `postgres` | 일반 설치와 같은 Argos를 데모 모드로 실행: 평문 gRPC 허용, 데모 배너, 기동 시 데모 애플리케이션 2개와 에이전트 토큰 등록, 권장 알림 규칙 적용 |
| `demo-db` | 데모 애플리케이션의 데이터베이스(PostgreSQL, Argos의 것이 아님) |
| `sample-app-a`(`order-api`) | 에이전트를 붙인 샘플 애플리케이션: 주문, 느린 요청과 실패 요청, N+1 쿼리, `payment-api`를 호출하는 결제, 2분마다 도는 정산 배치(`@Scheduled`) |
| `sample-app-b`(`payment-api`) | 에이전트를 붙인 두 번째 애플리케이션. 호출 5번 중 약 1번은 일부러 실패해 `order-api`의 에러율 알림이 울립니다 |
| `load-generator` | `order-api`에 초당 50요청: 정상 70 %, 느림(300 ms~3초) 10 %, 에러(500과 `sendError`) 5 %, N+1(SQL 21개) 5 %, `payment-api`를 거치는 결제 10 % |

데모 서비스는 포트를 게시하지 않고 내부 네트워크에만 붙습니다. 호스트 포트는 평소와 같은 `8080`(UI)과
`9100`(gRPC)이며 기본은 `127.0.0.1`에 게시합니다. 에이전트 설정은 운영 기본값(바인드 파라미터 값 없음,
클라이언트 주소 마스킹)이라, 데모가 곧 기본 설치가 수집하는 내용을 보여 줍니다.

### 시작하기 전에

- Docker Engine 24 이상과 Compose 플러그인 v2.24 이상, 또는 Docker Desktop
- Docker에 보이는 메모리 7396 MiB 이상("8 GB" Docker Desktop이면 됩니다. 많을수록 데모가 빠릅니다)과
  여유 디스크 20 GB. `argos-env-init.sh --demo`는 데모 서비스에 1.5 GiB를 떼어 두고 나머지를
  [7.1절](#71-메모리)처럼 나눕니다.
- 이미지가 배포되기 전까지는 이미지를 빌드할 JDK 21과 소스 트리(3장)

### 실행

1. 저장소 루트에서 이미지 세 개를 한 번 빌드합니다(첫 빌드는 빌드 의존성을 내려받느라 몇 분 걸립니다).

   ```sh
   ./gradlew :server:jibDockerBuild :sample-apps:demo-app:jibDockerBuild :sample-apps:load:jibDockerBuild
   ```

2. 데모를 준비합니다. Linux Docker Engine에서는 아래 모든 명령처럼 `sudo`로 실행하세요(비밀값 파일을
   컨테이너 사용자 uid `10001`에게 넘깁니다).

   ```sh
   cd deploy/compose
   ./argos-env-init.sh --demo
   ```

   `--demo`는 일반 설치의 비밀값, 관리자 비밀번호(`secrets/admin_password`), 데모 애플리케이션마다
   에이전트 토큰(`secrets/demo_order_api_token`, `secrets/demo_payment_api_token`), 데모 데이터베이스
   비밀번호(`secrets/demo_db_password`)를 모두 `0600`으로 만듭니다. `.env`에는
   `ARGOS_DEMO_MODE=true`, (`compose.demo.yaml`을 넣은) `COMPOSE_FILE`, `COMPOSE_PROFILES=demo`를 써서
   이 디렉터리의 평범한 `docker compose` 명령이 데모를 쓰게 합니다. `.env`에는 비밀값을 쓰지 않습니다.
   옵션: `--http-bind`·`--grpc-bind`(기본 `127.0.0.1`), `--public-url`(기본 `http://localhost:8080`),
   `--ip-mode`(기본 `masked`).

   **Docker Desktop(Windows, macOS, WSL):** 따로 할 일이 없습니다. 그곳에서는 `secrets/`의 파일이
   컨테이너 안에서 `0777`로 보이는데, 데모 오버레이(`compose.demo.yaml`)가
   `ARGOS_SECURITY_MASTERKEY_PERMISSIVE=true`를 주므로 서버는 마스터 키 파일의 권한 검사를 건너뛰고
   기동마다 경고를 남깁니다(키가 없거나 형식이 틀리면 여전히 멈춥니다). 데모만 이렇게 하며, 운영 설치는
   검사를 유지합니다(문제 해결은 [11장](#11-문제-해결)).

3. 시작합니다.

   ```sh
   docker compose --profile demo up -d
   ```

   (`./argos-compose.sh up`도 같은 일을 하며, 먼저 파일을 검사하고 모든 서비스가 healthy가 될 때까지
   기다립니다.)

4. `http://localhost:8080`을 열고 `admin`과 파일의 비밀번호로 로그인합니다.

   ```sh
   cat secrets/admin_password
   ```

   UI가 먼저 새 비밀번호를 정하라고 합니다. 시작 후 약 1분 안에 `order-api`와 `payment-api`의 XLog
   점이 들어옵니다.

5. 둘러봅니다: `order-api` 대시보드, 느린 점과 에러가 있는 XLog, 결제 트랜잭션과 `payment-api`를
   거치는 트레이스, 트랜잭션 상세의 N+1 트랜잭션(`/api/orders/{id}/items`, SQL 21개), SQL·에러 통계,
   배치 트랜잭션(종류 `BATCH`, 2분마다), 그리고 약 8분 뒤 `order-api` 에러율 알림.

6. 데모와 모든 데이터를 지웁니다.

   ```sh
   docker compose --profile demo down -v
   ```

   처음부터 다시 하려면 `.env`와 `secrets/`도 지우고 2단계부터 하세요.

### 데모 문제 해결

| 증상 | 원인과 해결 |
|---|---|
| `up`이 `argos-server`, `argos-demo-app`, `argos-demo-load`에 `pull access denied`라고 함 | 이미지를 빌드하지 않았습니다: 1단계 |
| `argos-env-init.sh`가 종료 코드 2로 끝나며 메모리를 지목함 | Docker에 보이는 메모리가 7396 MiB 미만입니다. Docker Desktop(Settings, Resources)이나 호스트에 메모리를 더 주세요 |
| `up`이 `port is already allocated`로 실패 | 다른 프로그램이 `127.0.0.1`의 `8080`이나 `9100`을 씁니다. 그 프로그램을 멈추거나 다른 바인드 주소로 데모를 다시 준비하세요 |
| 서버 로그에 마스터 키 파일을 그룹이나 다른 사용자가 읽을 수 있다는 경고(`argos.security.master-key.permissive`)가 있음 | 데모에서는 정상입니다. Docker Desktop에서는 `secrets/`의 파일이 컨테이너 안에서 `0777`로 보이고, 데모 오버레이가 이 검사를 건너뜁니다. 운영 설치는 그렇지 않습니다([11장](#11-문제-해결)) |
| 2분이 지나도 데이터가 없음 | `docker compose --profile demo ps`로 실행되지 않거나 healthy가 아닌 서비스를 찾고, `docker compose --profile demo logs sample-app-a`(또는 `server`)로 이유를 보세요 |

## 15. 백업, 업그레이드, 진단

이 명령들은 `deploy/compose`에서 실행하고, Linux Docker Engine에서는 다른 명령처럼 `sudo`를 붙입니다.

### 15.1 백업과 복구

`sudo ./argos-compose.sh backup`은 같은 옵션으로 `./backup.sh`를 실행합니다. PostgreSQL 데이터베이스(사용자,
애플리케이션, 에이전트 토큰 해시, 알림 규칙, 암호화된 채널 설정과 명령 결과, 감사 로그)는 항상 덤프하고,
`--clickhouse`를 주면 ClickHouse에 수집된 데이터를 외부 디렉터리 `ARGOS_CH_BACKUP_DIR`에 백업합니다(ClickHouse
데이터와 같은 디스크의 디렉터리는 거부합니다). 백업 세트는 `ARGOS_BACKUP_DIR`(기본 `./backups`. 다른 디스크나
다른 머신에 두세요)에 세트마다 디렉터리 하나(모드 `0700`, 파일 `0600`)로 쓰이고, 7일이 지난 세트는 지워집니다.
`--encrypt age:<수신자>`나 `--encrypt gpg:<키 id>`를 주면 호스트에 이미 설치된 `age`나 GnuPG로 덤프를
암호화합니다. 아무것도 내려받지 않습니다.

백업에는 `secrets/`와 `tls/`가 들어 있지 않습니다. `secrets/master_key`는 따로 안전한 곳에 보관하세요. 이 키가
없으면 복원한 백업의 채널 설정과 명령 결과를 읽을 수 없습니다. 백업에는 에이전트가 수집한 개인정보(IP 주소,
사용자 ID, SQL 원문)와 명령 결과가 들어 있으니 설치 자체처럼 보호하세요.

`sudo ./argos-compose.sh restore <백업 세트>`는 `./restore.sh`를 실행합니다. 먼저 마스터 키가 그 백업의
키인지 확인하고, 아니면 아무것도 바꾸지 않고 종료 코드 1로 거부합니다. 그다음 서버를 멈추고 PostgreSQL을
(`--clickhouse`면 ClickHouse도) 복원하고, 서버가 스키마를 앞으로 마이그레이션하게 한 뒤 기동하고 정합 검사를
실행합니다. PostgreSQL 백업이 ClickHouse 데이터보다 오래되었으면 시점 불일치를 경고합니다.

매일 백업하려면 root의 crontab(`sudo crontab -e`)에 다음과 같은 줄을 넣으세요.

```
0 1 * * * cd /opt/argos/deploy/compose && ./argos-compose.sh backup >>/var/log/argos-backup.log 2>&1
```

옵션 전체, 종료 코드, 새 호스트에서의 복원, 복구 리허설은
[docs/ops/backup-restore.md](../ops/backup-restore.md)와
[docs/ops/recovery-rehearsal.md](../ops/recovery-rehearsal.md)에 있습니다.

### 15.2 업그레이드와 롤백

서버를 먼저 올리고, 에이전트는 애플리케이션을 다시 시작할 때 따라 올립니다. 서버 `X.Y`는 에이전트
`X.(Y-2)`부터 `X.Y`까지 받습니다. 계획 정지(최대 약 10분) 동안 알림 발송을 멈춰 두세요. 에이전트는 약 2분
분량의 데이터를 쌓아 두었다가 다시 접속합니다.

1. 새 서버 이미지를 로컬 이미지 저장소에 준비합니다(또는 pull할 수 있는 레지스트리 참조를 줍니다).
2. 실행합니다.

   ```sh
   sudo ./argos-compose.sh upgrade --image argos-server:<새 버전>
   ```

명령은 스택이 healthy인지 확인하고 이미지 라벨 `org.opencontainers.image.version`에서 버전을 읽습니다. 더
오래된 버전과 메이저 버전 건너뛰기는 거부하고(종료 코드 2, 바뀐 것 없음), 이미 그 버전이 실행 중이면 아무것도
하지 않습니다(종료 코드 0). 새 서버가 받지 않을 버전의 에이전트가 접속해 있으면 경고합니다. 확인을 받은 뒤
(또는 `--yes`로):

1. `backup.sh --label pre-upgrade-<이전>-<새>`: PostgreSQL 백업. 실패하면 종료 코드 1로 멈추고 아무것도
   바꾸지 않습니다.
2. `upgrade-state.json`(`0600`: 이전 이미지와 그 id, 백업 세트)을 쓰고 `.env`의 `ARGOS_SERVER_IMAGE`를
   바꿉니다(모드와 소유자는 그대로). 환경변수 `ARGOS_SERVER_IMAGE`가 있으면 `.env`보다 우선하므로 경고합니다.
3. 새 이미지로 서버를 시작하고 healthy가 될 때까지(최대 10분) 기다립니다. 서버는 기동하면서 PostgreSQL과
   ClickHouse 스키마를 마이그레이션합니다.
4. 어제 날짜로 `argos-admin consistency check`를 실행해 결과(보고만)와 소요 시간을 보여 줍니다.

새 서버가 healthy가 되지 않으면 종료 코드 8로 끝납니다. `sudo ./argos-compose.sh logs server`를 읽은 뒤
되돌리세요.

```sh
sudo ./argos-compose.sh upgrade --rollback
```

롤백은 `.env`에 이전 이미지를 다시 쓰고, 업그레이드 전 백업으로 PostgreSQL을 복원하고(`restore.sh`), 서버를
다시 시작합니다. 백업 이후 PostgreSQL에 생긴 변경(사용자, 토큰, 규칙, 감사 행)은 사라지고, ClickHouse 데이터는
남습니다(이전 버전은 새 컬럼을 무시합니다). 롤백은 업그레이드마다 한 번 할 수 있습니다.

| 종료 코드 | 의미 |
|---|---|
| 0 | 업그레이드됨, 롤백됨, 또는 이미 그 버전이 실행 중 |
| 1 | 백업이나 롤백이 실패함. 무엇이 바뀌었는지 메시지에 있음 |
| 2 | 거부했거나 사전 조건이 없음. 바뀐 것 없음 |
| 8 | 서버를 교체했지만 healthy가 되지 않음. 롤백하세요 |

### 15.3 진단 번들

문제를 보고할 때는 진단 번들을 만들고, 보내기 전에 내용을 확인하세요.

```sh
sudo ./argos-compose.sh diag --since 24h --out /tmp
```

`--out`(기본은 현재 디렉터리)에 `argos-diag-compose-<호스트>-<시각>.tar.gz`(모드 `0600`)를 씁니다. 내용:

- 서버 자체의 번들(서버 컨테이너에서, 서버가 실행 중이 아니면 서버 이미지의 새 컨테이너에서 실행한
  `argos-admin bundle`): 기간(`--since`, 1시간~7일)의 서버 로그, 유효 설정, 버전, 마이그레이션, 저장소 상태,
  인스턴스와 토큰 접두사. 비밀값은 서버가 마스킹합니다.
- 서버가 볼 수 없는 것: `docker compose ps`, 이미지와 그 id·다이제스트·라벨, compose 파일 이름과 SHA-256,
  비밀번호·토큰·secret·key·credential을 가리키는 키의 값을 `****`로 바꾼 `.env`, ClickHouse와 PostgreSQL
  컨테이너 로그의 마지막 1000줄, Docker와 Compose 버전, ClickHouse가 보는 디스크 사용량.
- 어느 부분을 수집했는지 알려 주는 `manifest.json`.

토큰(`argos_...`), URL의 사용자 정보, 64자리 16진수 값, `password=` 형태의 값도 마스킹합니다. `secrets/`와
`tls/`의 내용, `docker compose config` 출력(ClickHouse 비밀번호 해시가 드러남), 서버 콘솔(새 설치의 설정 토큰이
보임)은 넣지 않습니다. 내용은 `tar -tzf <파일>`로 확인하세요. 종료 코드: 0 작성(일부를 수집하지 못한 경우 포함),
1 작성 못 함, 2 사용법 오류 또는 Docker 없음.

## 16. 데이터베이스 모니터링 드라이버

Argos는 PostgreSQL·MySQL·SQL Server·Oracle(자체 운영, Amazon RDS·Aurora)을 읽기 전용 모니터링 계정으로 모니터링한다(관리 > 데이터베이스 모니터링). PostgreSQL·SQL Server JDBC 드라이버는 Argos에 들어 있다. MySQL Connector/J와 Oracle ojdbc는 라이선스 때문에 포함하지 않으므로 공급사에서 받아 `compose.yaml` 옆 `drivers/`에 jar를 넣는다. 서버는 이 폴더를 `/data/drivers`에서 읽기 전용으로 본다.

- 여러 버전을 함께 둘 수 있다. 예: `ojdbc8-19.x.jar`(Oracle 11g·12c)와 `ojdbc11-23.x.jar`(19c 이상), Connector/J 8.0(MySQL 5.6·5.7)과 9.x(8.0 이상). 드라이버를 따로 고르지 않은 DB는 서버 버전을 지원하는 가장 새로운 드라이버를 쓴다. SQL Server 2012·2014에는 `mssql-jdbc-11.2.x.jre11.jar`를 더한다.
- DB가 유니코드가 아닌 문자 집합을 쓰면 같은 버전의 `orai18n.jar`를 Oracle 드라이버 옆에 둔다.
- jar는 호스트의 다른 사용자가 바꿀 수 없어야 한다(`chmod 644`, 폴더 `755`). 다른 사용자가 바꿀 수 있는 jar는 읽지 않는다.
- 관리 > 데이터베이스 모니터링의 드라이버 카드가 jar마다 버전과 SHA-256을 보여 주므로 공급사가 공개한 체크섬과 비교한다. 바뀐 내용은 30초 안에 반영되며 재시작은 필요 없다.

### Amazon RDS·Aurora: CloudWatch 지표

관리형 DB의 호스트 수치(CPU·메모리·디스크 대기열·여유 저장 공간·IOPS)는 SQL로 읽을 수 없다. Amazon RDS·Aurora 유형의 대상에서 폼의 "CloudWatch 지표" 부분을 채우면 Argos가 이것을 1분마다 CloudWatch에서 읽고, RDS 이벤트(Multi-AZ 장애 조치 포함)도 함께 읽는다.

1. 읽기 전용 IAM 정책을 만든다(폼에도 같은 문장이 있다).

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "ArgosCloudWatchRead",
         "Effect": "Allow",
         "Action": [
           "cloudwatch:GetMetricData",
           "rds:DescribeDBInstances",
           "rds:DescribeDBClusters",
           "rds:DescribeEvents"
         ],
         "Resource": "*"
       }
     ]
   }
   ```

2. 정책을 IAM 사용자에 붙이고 그 사용자의 액세스 키를 만들거나("IAM 사용자 액세스 키"), Argos가 도는 EC2 인스턴스·ECS 태스크의 역할에 붙인다("서버 자체 역할"). 맡을 역할을 쓰면 정책을 그 역할에 붙이고, 키의 사용자나 인스턴스 역할이 그 역할에 `sts:AssumeRole`을 할 수 있게 한 뒤 역할 ARN과(신뢰 정책이 요구하면) external ID를 넣는다.
3. 호스트가 인스턴스 엔드포인트가 아니면(클러스터·리더·프록시 엔드포인트) RDS 인스턴스 식별자를 넣고, 저장하기 전에 "CloudWatch 접근 시험"을 누른다.

- 비밀 액세스 키는 쓰기 전용이다. 마스터 키로 암호화해 저장하고 다시 보여 주지 않는다. 고칠 때 유지하려면 키 두 칸을 비워 둔다.
- Argos는 대상 리전의 `monitoring`·`rds`·`sts`만 HTTPS(443)로 부른다. 프록시를 거치려면 `.env`의 `ARGOS_SERVER_JAVA_OPTS`에 `-Dargos.integrations.cloudwatch.proxy=http://proxy.example.com:3128`을 더한다(없으면 JVM의 `https.proxyHost`·`https.proxyPort`). 환경 변수 `HTTPS_PROXY`는 쓰지 않는다.
- `GetMetricData`는 지표 수로 과금된다. 인스턴스 하나를 1분마다 읽으면 하루 약 30,000개다. Argos는 DB 하나가 하루 50,000개, 서버 전체가 1,000,000개를 넘으면 멈춘다(`argos.integrations.cloudwatch.max-metrics-per-target-per-day`·`.max-metrics-per-day`). 폼에서 간격을 늘리면 비용이 준다.
- 문제는 DB의 수집 상태에 `cloudwatch` 항목으로 이유와 힌트(예: 빠진 IAM 작업)와 함께 보인다.

### AWS 계정: EC2 인스턴스와 MSK 클러스터

AWS 계정 연결을 만들면 Argos가 고른 리전의 EC2 인스턴스와 프로비저닝된 MSK 클러스터를 찾아 에이전트 없이 지켜본다. EC2 상태 검사와 예정 이벤트는 1분마다(CloudWatch 비용 없음), CPU·네트워크·디스크는 CloudWatch에서 5분마다 읽는다. MSK는 클러스터 상태, 오프라인·복제 부족 파티션, 브로커 디스크·CPU, 그룹·토픽별 컨슈머 지연을 읽는다. 알림 템플릿 `ec2_*`·`msk_*`(알림 > 템플릿)로 알림을 만들면 심각한 것은 그 인스턴스·클러스터를 맡은 팀의 장애를 선언한다.

1. 읽기 전용 IAM 정책을 만든다.

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Sid": "ArgosAwsAccountRead",
         "Effect": "Allow",
         "Action": [
           "ec2:DescribeInstances",
           "ec2:DescribeInstanceStatus",
           "kafka:ListClustersV2",
           "kafka:DescribeClusterV2",
           "kafka:ListNodes",
           "cloudwatch:ListMetrics",
           "cloudwatch:GetMetricData"
         ],
         "Resource": "*"
       }
     ]
   }
   ```

2. IAM 사용자에 붙이고 액세스 키를 만들거나("IAM 사용자의 액세스 키"), Argos가 도는 EC2 인스턴스·ECS 작업의 역할에 붙인다("서버 자체 역할"). 역할을 맡으려면 그 역할에 정책을 붙이고 `sts:AssumeRole`을 허용한 뒤 ARN과 external ID를 넣는다.
3. 관리 > 통합 > AWS 계정(또는 `POST /api/v1/admin/aws-accounts`)에서 연결을 더한다. 리전, 서비스(EC2, MSK), EC2 태그 필터(예: `env=prod`), 값이 호스트의 env·팀·이름이 될 EC2 태그 키, 전체 유입이 멈추면 안 되는 MSK 클러스터를 넣는다. 저장하기 전에 "시험"을 누르면 AWS 계정, 찾은 것, 거부된 호출의 IAM 작업을 보여 준다.

- 비밀 액세스 키는 쓰기 전용이다. 마스터 키로 암호화해 저장하고 다시 보여 주지 않는다.
- 호스트 이름은 `Name` 태그, 정체성은 사설 DNS 이름이고 별칭 `ec2:<인스턴스 id>`를 둔다. 그래서 같은 인스턴스의 자바 에이전트·호스트 에이전트는 같은 호스트로 합쳐진다. 팀 태그는 새 호스트를 그 이름의 Argos 팀에 배정한다(손으로 배정한 팀은 유지).
- 종료된 인스턴스는 24시간 동안 "실행 중 아님"으로 보이고 그 뒤 보관된다.
- `GetMetricData`는 지표 수로 과금된다(1,000개에 USD 0.01). 연결은 월 추정을 보여 주고, 추정이 계정 상한(기본 USD 50)을 넘는 저장은 `cost_limit`으로 거부한다. 새 연결이나 새로 켠 리전·서비스는 이를 확인하려고 저장 중에 발견한다(시험과 같은 호출). 그 발견이 실패하면 저장은 되지만 Argos가 목록을 읽고 상한을 확인하기 전까지 CloudWatch 지표를 요청하지 않는다(`cost.status` `pending`).
- 수집 중에 상한을 넘게 된 연결은 상태 검사는 계속하고 CloudWatch 지표는 상한이 감당하는 만큼만 요청한다. 장애를 여는 알림의 지표(MSK 컨트롤러, 오프라인·min ISR 미달 파티션, 감시 클러스터 유입)가 먼저, 다른 알림 템플릿의 지표가 다음, 나머지가 마지막이며 순서는 고정이다. 연결은 `cost.status` `cost_limited`와 추정·상한·빠진 수를 보여 주고, 서버 로그에 변경마다 경고 1줄, 서버 지표 `argos_aws_cost_limited{account}`가 1이 된다. 전부 수집하려면 상한을 올리거나 태그 필터를 좁힌다. 서버 지표 `argos_aws_cloudwatch_metrics_requested_total`이 요청한 수를 센다.
- Argos는 고른 리전의 `ec2`·`kafka`·`monitoring`·`sts`만 HTTPS로 부르고, 프록시는 위 RDS CloudWatch 지표와 같은 설정을 따른다. MSK Serverless는 지원하지 않는다.
- 문제는 리전·서비스(`ec2`·`msk`·`cloudwatch`)마다 이유, 힌트, 빠진 IAM 작업과 함께 보인다.

#### CloudWatch 깊이: 점, 에이전트 지표, 추가 지표, 태그

- **점은 한 번씩 모두.** 폴마다 마지막으로 쓴 점 뒤의 완성된 CloudWatch 점을 모두 쓴다. 기간은 끝난 뒤 정착 시간(기본 3분, 연결에서 1~15분)이 지나야 쓰므로 늦게 오는 CloudWatch 점이 잘리지 않는다. 서버를 다시 띄우거나 폴이 실패한 뒤에는 다음 폴이 빈 구간을 최대 3시간까지 메운다.
- **기간.** `auto`(기본)는 상세 모니터링이 켜진 인스턴스에서 1분 점을, 나머지에서 5분 점을 읽는다. `60`이나 `300`으로 고정할 수 있다. 기간은 비용을 바꾸지 않고(CloudWatch는 요청한 지표 수로 과금) CloudWatch 주기가 바꾼다.
- **EC2 지표.** CPU·네트워크·디스크에 더해 초당 패킷 수(in·out), EBS IO·바이트 잔량(버스트 Nitro 볼륨), t 계열의 CPU 크레딧 사용량·잉여 잔량을 읽는다. 인스턴스당 11개, t 계열은 3개 더.
- **CloudWatch 에이전트.** 인스턴스에 CloudWatch 에이전트가 있으면 에이전트 네임스페이스(기본 `CWAgent`, 빈 값이면 끔)에서 `mem_used_percent`·`swap_used_percent`·`disk_used_percent`·`disk_inodes_free`(남은 아이노드 수)를 같은 호스트로 읽는다. 디스크는 마운트 경로별(인스턴스당 16개). 에이전트가 지표에 인스턴스 id를 붙여야 한다.

  ```json
  {
    "metrics": {
      "namespace": "CWAgent",
      "append_dimensions": { "InstanceId": "${aws:InstanceId}" },
      "metrics_collected": {
        "mem": { "measurement": ["mem_used_percent"] },
        "swap": { "measurement": ["swap_used_percent"] },
        "disk": { "measurement": ["used_percent", "inodes_free"], "resources": ["*"] }
      }
    }
  }
  ```

  `InstanceId`가 없는 에이전트는 경고 `cwagent_no_instance_id`를 보이고 건너뛴다. 알림 템플릿 `ec2_disk_full`(장애 선언)·`ec2_memory_high`가 이 지표를 쓰고, 호스트가 다운이면 억제된다.
- **추가 지표.** 아무 CloudWatch 네임스페이스·지표·통계를 차원 조건(`이름=값`, 아무 값은 `이름=*`)과 함께 최대 50개 넣는다. 미리 설정이 Application·Network Load Balancer, NAT 게이트웨이, EBS 볼륨, SQS 큐, Lambda 함수의 흔한 항목을 채운다. 시리즈는 `aws_cw_<namespace>_<metric>`(예: `aws_cw_applicationelb_requestcount`)으로, 자원 차원 값(로드 밸런서·큐·함수)으로 이름 지은 새 `aws_resource` 엔터티에 저장된다. `InstanceId` 차원이 있으면 그 EC2 호스트에 저장되고, 나머지 차원은 라벨이 된다. 항목당 500개·연결당 5,000개까지 읽고(`extra_metrics_capped`), 비용 상한에 닿으면 추가 지표를 먼저 뺀다. `aws_resource` 엔터티는 연결의 팀이 보고, 팀이 없으면 관리자만 본다. API는 `GET /api/v1/aws/resources`.
- **태그.** 기본으로 EC2 태그가 모두 호스트 태그가 된다(최대 50개, `aws:` 키는 제외). 키 glob(예: `secret*`, `*-owner-email`)으로 빼거나, 가져오기를 끄면 env·팀·이름 태그만 남는다.
- **VPC 엔드포인트.** VPC 인터페이스 엔드포인트로 AWS에 닿으려면 서비스(`monitoring`·`ec2`·`sts`·`kafka`)마다, 필요하면 리전마다 엔드포인트 URL을 준다. 예: `https://vpce-0a1b2c3d4e5f.monitoring.ap-northeast-2.vpce.amazonaws.com`. 그 서비스의 AWS 엔드포인트 이름만 받는다(https, 포트 443, 경로 없음). 엔드포인트의 사설 DNS가 켜져 있으면 덮어쓰기가 필요 없다.
- **수집 상태.** Argos는 1분마다 연결·리전·항목(`ec2`·`msk`·`cloudwatch`·`cwagent`·`extra_metrics`)별로 `aws_collection_ok`(1 또는 0)를 쓴다. 알림 템플릿 `aws_collection_failing`은 한 항목이 15분 동안 되지 않으면 경고한다. 예: 키 만료, 권한 회수, 비용 상한으로 요청할 것이 없을 때.

#### AWS 계정마다 역할(external ID, CloudFormation, 여러 계정)

Argos는 연결마다 external ID를 보여 준다(연결을 만들 때 만든 무작위 UUID, 연결에서 다시 만들거나 직접 입력할 수 있다). Argos가 맡는 역할의 신뢰 정책에 넣으면 이 연결만 그 역할을 맡을 수 있다.

1. Argos가 쓰는 주체를 확인한다. 액세스 키의 IAM 사용자, 또는 서버가 도는 EC2 인스턴스·ECS 작업의 역할이다. 그 주체가 역할을 맡도록 허용한다. 예:

   ```json
   {
     "Version": "2012-10-17",
     "Statement": [
       {
         "Effect": "Allow",
         "Action": "sts:AssumeRole",
         "Resource": "arn:aws:iam::*:role/ArgosReadOnly"
       }
     ]
   }
   ```

2. 지켜볼 계정마다 이 CloudFormation 템플릿으로 역할을 만든다(AWS 콘솔 > CloudFormation > 스택 생성, 또는 `aws cloudformation deploy --template-file argos-role.yaml --stack-name argos-read-only --capabilities CAPABILITY_NAMED_IAM --parameter-overrides ArgosPrincipalArn=<주체 ARN> ExternalId=<external ID>`).

   ```yaml
   AWSTemplateFormatVersion: "2010-09-09"
   Description: Read-only role for Argos (EC2, MSK and CloudWatch metrics)
   Parameters:
     ArgosPrincipalArn:
       Type: String
       Description: ARN of the IAM user or role the Argos server runs as
     ExternalId:
       Type: String
       Description: The external ID shown on the Argos connection
       MinLength: 2
   Resources:
     ArgosReadOnlyRole:
       Type: AWS::IAM::Role
       Properties:
         RoleName: ArgosReadOnly
         MaxSessionDuration: 3600
         AssumeRolePolicyDocument:
           Version: "2012-10-17"
           Statement:
             - Effect: Allow
               Principal:
                 AWS: !Ref ArgosPrincipalArn
               Action: sts:AssumeRole
               Condition:
                 StringEquals:
                   sts:ExternalId: !Ref ExternalId
         Policies:
           - PolicyName: ArgosAwsAccountRead
             PolicyDocument:
               Version: "2012-10-17"
               Statement:
                 - Effect: Allow
                   Action:
                     - ec2:DescribeInstances
                     - ec2:DescribeInstanceStatus
                     - kafka:ListClustersV2
                     - kafka:DescribeClusterV2
                     - kafka:ListNodes
                     - cloudwatch:ListMetrics
                     - cloudwatch:GetMetricData
                   Resource: "*"
   Outputs:
     RoleArn:
       Value: !GetAtt ArgosReadOnlyRole.Arn
   ```

3. 계정마다 연결을 하나씩 더한다. 스택 출력의 역할 ARN, external ID, 1단계의 접속 방식을 넣고 "시험"을 누르면 역할이 속한 12자리 계정이 보인다.

AWS Organizations의 계정이 많으면 관리 계정에서 같은 템플릿을 StackSet으로 배포한다(서비스 관리 권한, 지켜볼 조직 단위). StackSet은 모든 계정에 `ExternalId` 값 하나를 쓰므로 그 값을 각 연결의 external ID로 직접 입력한다. 연결마다 팀을 주면 그 계정 담당자가 자원을 본다.


## 17. 상황판 화면과 알림 소리

벽면 화면은 지원하는 화면(전체 현황, 대시보드, 액티브 트랜잭션)을 `?kiosk=1`로 연다. 로그인한 계정의 알림 소리 설정(내 계정 > 알림 소리·데스크톱 알림)을 따르며, URL에 `alert_sound=on` 또는 `alert_sound=off`를 붙이면 그 화면만 소리 켜기를 바꾼다. 예: `https://argos.example.com/overview?kiosk=1&alert_sound=on`. 확인 안 한 심각 알림은 누군가 확인할 때까지 계정의 반복 간격마다 다시 울린다.

브라우저는 페이지를 한 번 누르기 전에는 소리를 내지 않는다. 그동안 상황판 배지에 "재생 차단됨, 화면을 한 번 누르세요"가 보이고, 화면 아무 곳이나 한 번 누르면 소리가 켜진다. 아무도 누를 수 없는 화면은 그 프로필의 자동 재생 정책을 풀어서 브라우저를 띄운다. 예: Chromium·Chrome `--autoplay-policy=no-user-gesture-required`(상황판 전용 브라우저 프로필 사용). Argos는 이 정책을 우회하지 않는다. 소리는 브라우저가 직접 만든다. 소리 파일을 읽지 않고 Argos 서버 밖으로 아무것도 요청하지 않으며, Argos 탭이 열려 있지 않으면 울리지 않는다.

## 18. SNMP 트랩

Argos는 폴링하는 네트워크 장비가 보내는 SNMP 트랩과 inform(v1, v2c, v3)을 받아 장비에 붙이고, 반복을 묶고, 30일(7~90일) 보관한다. 수신기는 기본으로 꺼져 있고, 둘 다 켜기 전에는 UDP 포트를 게시하지 않는다.

### 켜기

1. 포트를 게시한다. `.env`에

   ```sh
   ARGOS_SNMP_TRAPS=true
   # 선택: 다른 호스트 포트나 호스트 주소 하나
   # ARGOS_SNMP_TRAP_PORT=162
   # ARGOS_SNMP_TRAP_BIND=0.0.0.0
   ```

   를 넣고 `sudo ./argos-compose.sh up`을 실행한다. `argos-compose.sh`가 `compose.snmp-traps.yaml`을 더해 호스트 UDP `ARGOS_SNMP_TRAP_BIND:ARGOS_SNMP_TRAP_PORT`를 컨테이너 `9162/udp`로 게시한다. `./smoke.sh`는 `ARGOS_SNMP_TRAPS=true`일 때만 이 UDP 포트를 허용한다.
2. 호스트 방화벽에서 장비 대역에서만 이 포트를 연다(예: `ufw allow from 10.20.0.0/16 to any port 162 proto udp`). 인터넷에 열지 않는다.
3. 트랩 자격 증명을 만든다: 관리 > 네트워크 > 자격 증명, 용도 "trap". v1·v2c는 커뮤니티와 장비의 출발지 범위를 넣는다. 모르는 커뮤니티나 범위 밖에서 온 트랩에는 응답하지 않고 세기만 한다. v3는 사용자, 인증 프로토콜과 비밀번호(noAuthNoPriv는 거부), 권장으로 암호 프로토콜과 비밀번호를 넣는다.
4. 수신기를 켠다: 관리 > 네트워크 > SNMP 트랩, "트랩 받기". 같은 화면에 Argos SNMP 엔진 ID, 수신기 상태, 최근 1시간 수, 출발지 주소가 바뀐 트랩의 비율이 보인다.

트랩은 Argos가 폴링하는 장비에만 붙는다. 순서는 폴링 때 얻은 v3 엔진 ID, v1 agent-addr, varbind `snmpTrapAddress.0`, 그다음 UDP 출발지 = 장비 관리 주소 또는 인터페이스 주소다. 어느 장비에도 붙지 않은 트랩은 관리자만 보며, 화면에 가장 많이 보내는 출발지 목록이 나온다.

### 보낸 쪽 주소 보존

출발지 주소로 맞추려면 실제 송신 주소가 필요하다. Docker는 Linux Docker Engine에서 IPv4로 게시한 포트의 송신 주소를 그대로 둔다(기본 bind `0.0.0.0`은 IPv4만 게시). IPv6, Docker Desktop(Windows, macOS), Argos 호스트 자신에서 보낸 경우에는 컨테이너 게이트웨이 주소로 바뀐다. Argos는 그런 트랩에 `source_rewritten` 표시를 하고 엔진 ID, agent-addr, `snmpTrapAddress.0`으로만 맞춘다. 바뀐 주소 비율이 높으면 Linux 호스트에서 IPv4로 게시하거나, 장비가 v3 트랩(엔진 ID로 매칭)을 보내거나 `snmpTrapAddress.0`을 넣도록 설정한다.

### 장비 설정

정확한 명령은 장비마다 다르지만 필요한 값은 같다.

| 설정 | 값 |
|---|---|
| 트랩 수신 호스트 | 장비에서 닿는 Argos 호스트 주소 |
| UDP 포트 | `ARGOS_SNMP_TRAP_PORT`(기본 `162`) |
| 버전과 보안 | 트랩 자격 증명의 커뮤니티로 v2c, 또는 그 사용자·인증·암호(authPriv)로 v3 |
| 알림 형식 | trap, 또는 Argos가 확인할 때까지 장비가 다시 보내야 하면 inform |

v3 트랩은 장비가 권한 엔진이다. Argos는 장비 자신의 엔진 ID로 키를 현지화하므로 따로 설정할 것이 없다. v3 inform은 Argos가 권한 엔진이다. 장비에서 수신기 엔진 ID를 SNMP 트랩 화면에 보이는 엔진 ID로 설정한다(흔히 트랩 호스트나 사용자의 원격 엔진 ID라고 부른다). Argos는 인증한 inform에만, 받은 바이트보다 크지 않게 응답한다.

net-snmp가 있는 Linux 호스트에서 시험할 수 있다(Argos 호스트 자신에서 보내면 출발지가 바뀐다).

```sh
# 인터페이스 2의 v2c linkDown 트랩
snmptrap -v 2c -c '<커뮤니티>' <argos-host>:162 '' 1.3.6.1.6.3.1.1.5.3   1.3.6.1.2.1.2.2.1.1.2 i 2
# Argos 엔진 ID로 v3 inform
snmpinform -v 3 -e <SNMP 트랩 화면의 엔진 ID> -u <사용자> -l authPriv   -a SHA-256 -A '<인증 비밀번호>' -x AES -X '<암호 비밀번호>' <argos-host>:162 ''   1.3.6.1.6.3.1.1.5.1
```

시험 장비는 Argos가 폴링하는 장비여야 한다. 아니면 미매칭으로 보인다.

### 상한과 개인정보

- 디코드 전: 출발지마다 초당 20개(버스트 200), 전체 초당 1,000개(버스트 5,000), 16 KiB를 넘는 데이터그램은 버린다. 디코드 뒤: varbind 128개, 값 1 KiB·합계 16 KiB에서 자른다.
- 같은 장비의 같은 트랩이 같은 varbind로 60초 안에 다시 오면 첫 건은 바로, 나머지는 창 끝에 반복 수를 담은 요약 한 행으로 저장한다.
- varbind 값은 기본으로 저장 전에 마스킹한다(관리 > 네트워크 > SNMP 트랩, 개인정보). 트랩 정의가 민감하다고 표시한 값은 항상 `****`로 저장한다.
- 심각도는 트랩 정의(내장, 그리고 서버 볼륨 `/data/ndm/traps`의 YAML 파일)에서 온다. SNMP 트랩 화면에서 심각도를 바꾸거나 트랩을 무시할 수 있다.
- 관리 포트의 `argos_ndm_traps_total{result}`가 데이터그램을 결과별로 센다(`accepted`, `rate_limited`, `too_big`, `auth_failed`, `unknown_community`, `malformed`, `queue_full`, `store_failed`, `deduplicated`).
