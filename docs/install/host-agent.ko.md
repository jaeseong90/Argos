<!-- SPDX-License-Identifier: Apache-2.0 -->

# 호스트 에이전트 설치 (Rocky·RHEL·Amazon Linux·Ubuntu·Debian·EC2)

호스트 에이전트는 Linux 호스트의 CPU·메모리·스왑·부하·파일시스템·디스크·네트워크·TCP 연결·가동 시간, 감시 프로세스, 선택한 상위 프로세스·HTTP 검사·사용자 지표·로그·시스템 저널·로컬 nginx를 Argos 서버로 보낸다. `--api-url`로 한 번 설치하면 그 뒤로는 무엇을 모을지 호스트가 아니라 Argos(관리 > 통합 > 호스트 에이전트의 수집 프로필)에서 바꾼다(9장). 호스트 보고가 끊기거나 디스크가 차거나 감시 프로세스가 사라지면 호스트 알림 템플릿(`host_down`·`host_disk_full`·`host_process_missing` 등)이 알리고 장애를 열 수 있다. 설계는 `docs/27` 3.3, 영어 안내는 `deploy/host-agent/README.md`.

에이전트는 업스트림 **OpenTelemetry Collector contrib 0.166.0**(Apache-2.0)을 그대로 쓰고, Argos가 설정·설치 스크립트·서버 수신을 준다. `install.sh`는 패키지의 SHA-256을 스크립트에 고정한 값과 비교한다.

지원(x86_64·aarch64, systemd):

| 시스템 | 패키지 | 비고 |
|---|---|---|
| Rocky Linux·RHEL·AlmaLinux 8·9 | `.rpm`(또는 `.tar.gz`) | |
| Amazon Linux 2023 | `.rpm` | |
| Ubuntu 22.04·24.04, Debian 12 | `.tar.gz` | 원격 설정은 `curl` 필요(`apt-get install curl`) |
| Amazon Linux 2 | `.rpm` | systemd 219: 능력 없는 호환 유닛(9.4) |

다른 배포판은 경고 후 진행한다.

## 명령 한 줄로 설치 (권장, ADR-0011 C-346)

토큰·패키지·스크립트를 손으로 옮기지 않고 관리 화면에서 복사한 명령 한 줄로 설치한다. 오래 쓰는 호스트 토큰은 명령·셸 기록·`ps`·출력 어디에도 나오지 않는다.

1. 관리자가 관리 > 통합 > 호스트 에이전트 > **호스트 추가**에서 이름·팀·수집 프로필·호스트 수(기본 50)·만료(기본 24시간)를 정하면 **등록 코드**(`argos_e_...`)가 든 명령이 한 번 보인다.
2. 호스트에서 root 권한으로 실행한다.

```sh
curl -fsSL https://argos.example.com/install/host.sh | sudo sh -s -- --url https://argos.example.com --code argos_e_...
```

사설 CA면 스크립트를 받을 때와 설치에 같은 CA를 준다(화면의 "사설 CA" 변형).

```sh
curl -fsSL --cacert /root/argos-ca.pem https://argos.example.com/install/host.sh \
  | sudo sh -s -- --url https://argos.example.com --code argos_e_... --ca-file /root/argos-ca.pem
```

스크립트(`deploy/host-agent/enroll.sh`, 서버가 `/install/host.sh`로 줌)가 하는 일:

1. root·`curl`·`tar`·`gzip`·`systemctl`·`sha256sum`(또는 openssl)·CPU(amd64·arm64)를 확인한다. 없으면 종료 1이고 코드는 쓰이지 않는다.
2. Argos에서 스크립트 묶음(`/downloads/argos-host-agent.tar.gz`)을 0700 임시 디렉터리에 받는다.
3. 코드를 이 호스트 전용 호스트 토큰으로 바꾼다(`POST /api/v1/enroll`, 호스트 이름·OS·CPU·패키지 형식을 보냄). 받은 값은 셸로 실행하지 않고 필드마다 형식을 검사한다.
4. 묶음의 SHA-256을 서버가 말한 값과, 수집기 패키지(Argos가 가진 것, 없으면 GitHub 릴리스)를 `install.sh`의 고정 SHA-256과 비교한다. 다르면 **아무것도 바꾸기 전에** 종료 1.
5. 토큰을 0600 임시 파일에 두고 원격 모드로 `install.sh --server … --token-file … --api-url … --package …`(사설 CA면 `--ca-file`, 수집기가 평문이면 `--plaintext`)를 실행한 뒤 임시 디렉터리를 지운다.
6. 1분 안에 인프라 > 호스트에 나타나고 코드의 수집 프로필이 적용된다. 출력의 코드·토큰은 `argos_e_****`·`argos_h_****`로 가린다.

- **이미 설치된 호스트**에서 같은 명령을 실행하면 코드를 쓰지 않고 `install.sh --upgrade`로 업그레이드한다(토큰·정책·원격 설정 유지, 9.3). 코드 없이 `--url`만 줘도 된다.
- **로컬 정책** 옵션 `--allow-log-root`·`--allow-log-pattern`·`--deny-remote`·`--telemetry-port`·`--ec2`는 `install.sh`로 넘어간다(9.2, 새 설치에만). 수집 옵션(`--log`·`--process` 등)은 거부한다: 무엇을 모을지는 수집 프로필이 정한다.
- 코드를 명령줄에 두기 싫으면 `--code-file <파일>`(root만 읽는 파일) 또는 환경 변수 `ARGOS_ENROLL_CODE`.
- 호스트 이름이 이미 다른 토큰에 묶여 있으면 설치는 되지만 보고는 거절된다. 출력의 WARN대로 관리자가 호스트 화면에서 새 토큰으로 다시 묶는다(6장).
- 패키지는 Argos가 준다: 설치 번들(`argos-install.sh`)이 `deploy/compose/downloads/host-agent/`에 고정 패키지 4종을 둔다. 번들 없이 Compose로 설치했다면 그 디렉터리에 같은 이름의 4개 파일을 두거나(SHA-256이 다르면 서버가 주지 않음) 호스트가 GitHub에 닿게 한다.
- 수집기 TLS가 꺼진 평가 서버는 WARN 후 `--plaintext`로 설치한다. Argos 주소 자체가 `http://`면 `--plaintext`를 줘야 한다(코드와 토큰이 암호화되지 않고 간다, 평가 전용).
- 종료 코드: 0 완료, 1 단계 실패(메시지가 말함, 아무것도 바꾸기 전이면 코드도 쓰이지 않음), 2 사용법 오류(무변경), 그 밖은 `install.sh`의 종료 코드. `install.sh`가 실패하면 그 호스트용으로 발급된 토큰은 쓰이지 않은 채 남는다(관리 화면에서 폐기, 같은 명령을 다시 실행하면 새 토큰).

아래 1~2장은 토큰과 패키지를 손으로 다루는 설치다(로컬 모드, 자동화 도구, 코드를 쓸 수 없을 때).

## 1. 준비

1. **수집기 주소**: 호스트에서 닿는 `<Argos 서버>:9100`.
2. **CA 인증서**: 수집기 인증서가 시스템 신뢰 목록에 없으면 그 CA(Compose를 `--self-signed-tls`로 설치했다면 `deploy/compose/tls/server.crt`).
3. **호스트 토큰**: 관리자가 발급한다(`POST /api/v1/admin/host-agents/tokens`, 호스트 에이전트 관리). `argos_h_`로 시작하고 발급 때 한 번만 보인다. 앱 에이전트 토큰(`argos_...`)은 거부된다.
   - **팀·환경마다 토큰을 따로 발급한다.** 신뢰 경계는 토큰이다: 토큰을 가진 호스트는 같은 토큰의 다른 호스트 이름으로도 보고할 수 있다. 다른 토큰에 묶인 호스트는 흉내 낼 수 없다(아래 6).
   - 발급할 때 팀(`teams`, 최대 20)을 고르면 그 토큰으로 보고하는 호스트가 그 팀에 들어가 팀원이 호스트를 보고, 호스트 다운 장애가 그 팀으로 간다. 설치 스크립트에는 팀 옵션이 없다(토큰이 팀을 정한다).
   - 만료는 기본 365일(`expires_in_days` 1~3650, 무기한은 `"no_expiry": true`로만). 만료가 다가오면 토큰 만료 게이지와 `cert_token_expiry` 템플릿으로 알 수 있다.
   - 토큰 하나에 호스트 1,000대, 새 호스트는 분당 60대까지, 데이터 포인트는 토큰당 초당 20,000(서버 `argos.host-agent.*`).
4. **패키지**: `otelcol-contrib_0.166.0_linux_amd64.rpm`(또는 `_arm64.rpm`, 같은 릴리스의 `.tar.gz`). 사내 번들·폐쇄망은 파일을 호스트에 복사해 `--package`로 준다. 인터넷이 되면 `--download`(curl, github.com 접근 필요).
5. **스크립트**: `deploy/host-agent` 디렉터리 전체(`install.sh`·`lib.sh`·`argos-host-agent-sync`·`config.yaml.tmpl`)를 호스트에 복사한다.
6. **원격 설정(권장)**: 사용자가 여는 Argos 주소(`https://argos.example.com`)가 호스트에서 닿아야 하고 `curl`이 있어야 한다.

## 2. 설치

root로, 토큰은 root만 읽는 파일에 둔다.

```sh
install -m 0600 /dev/null /root/argos-host-token
vi /root/argos-host-token            # argos_h_... 붙여 넣기
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --ca-file /root/argos-ca.pem --api-url https://argos.example.com \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

1분 안에 인프라 > 호스트에 나타나고, 지정된 수집 프로필(토큰의 기본 프로필, 없으면 `Default`)이 적용된다. 더 모으려면(프로세스·로그·검사) Argos에서 프로필을 고친다. 호스트는 1분 안에 적용한다(9장).

`--api-url` 없이 설치하면 **로컬 모드**다: 수집 옵션을 `install.sh`에 주고 바꿀 때도 호스트에서 다시 실행한다.

```sh
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --ca-file /root/argos-ca.pem --env prod \
  --process java --process 'pg=^(postgres|postmaster)$' \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

서버의 설정 생성기 `GET /api/v1/admin/host-agents/config`가 두 모드의 설치 명령과 설정을 만들어 준다(토큰은 들어 있지 않다).

스크립트가 하는 일:

1. 옵션·토큰 형식·패키지 SHA-256을 검사하고 아니면 거부한다(종료 2 사용법 오류, 1 실패).
2. RPM은 `rpm -U` 뒤 패키지 자체의 `otelcol-contrib.service`를 끈다. tar.gz는 `/opt/argos-host-agent/bin`에 푼다.
3. 시스템 사용자 `argos-host-agent`를 만든다.
4. 토큰은 `/etc/argos-host-agent/token`(0600, root)에 systemd `EnvironmentFile` 형식으로 쓴다. 토큰은 화면·명령줄·설정 파일 어디에도 나오지 않는다. CA는 `/etc/argos-host-agent/ca.pem`. 설치 정보 `install.conf`와 로컬 정책 `policy`(둘 다 root:root 0644)를 쓰고, `lib.sh`·템플릿·`argos-host-agent-sync`를 `/opt/argos-host-agent`(root 소유, 에이전트가 고칠 수 없음)에 둔다.
5. 설정을 쓰고 `otelcol-contrib validate`로 확인한다: 로컬 모드는 `/etc/argos-host-agent/config.yaml`(0640, root:argos-host-agent), 원격 모드는 `/var/lib/argos-host-agent/config.yaml`(0640, 에이전트 소유: 동기화가 바꾸므로).
6. `/etc/systemd/system/argos-host-agent.service`(`MemoryMax=256M`, `Restart=always`, `NoNewPrivileges`, `ProtectSystem=full`)를 설치하고 시작한다. 원격 모드는 `argos-host-agent-sync.service`·`.timer`(1분마다, 설치 직후 한 번)도.

옵션을 바꿔 다시 실행하면 설정을 다시 쓰고 재시작한다. 바꾸지 않고 설정만 보려면(root·토큰 불필요):

```sh
sh install.sh --print-config --server argos.example.com:9100 --process java
# 원격 설정 본문이 만드는 설정(동기화가 렌더하는 것과 같음):
sh install.sh --print-config --server argos.example.com:9100 --api-url https://argos.example.com \
  --settings-file profile.txt
```

## 3. 옵션

| 옵션 | 뜻 |
|---|---|
| `--server <host:port>` | 수집기 주소(필수) |
| `--token-file <파일>` | 호스트 토큰 파일(설치 때 필수) |
| `--ca-file <pem>` | 수집기 인증서의 CA. 기본은 시스템 신뢰 목록 |
| `--server-name <이름>` | 주소와 다른 TLS 이름을 검증할 때 |
| `--plaintext` | TLS 없음. 평가·데모 서버 전용. `http://` `--api-url`도 허용 |
| `--api-url <url>` | 원격 설정 켜기: Argos 주소(`https://host[:port][/path]`, 사용자 정보·질의 없음). 그러면 수집 옵션은 여기서 거부되고 수집 프로필에서 온다 |
| `--remote-settings on\|off` | `off`면 `--api-url`이 있어도 로컬 모드 |
| `--allow-log-root <dir>` | 원격 설정이 이 디렉터리 아래 로그도 읽게 한다(반복). 기본 `/var/log /opt /srv /data /app /apps /home` |
| `--allow-log-pattern <glob>` | 원격 설정이 이런 이름의 파일도 읽게 한다(반복, 예 `'*.json'`). 기본 `*.log *.out *.err *.txt *_log *access_log* catalina.*`와 `/var/log` 바로 아래 확장자 없는 파일. 와일드카드만인 패턴은 거부 |
| `--deny-remote <기능>` | 원격 설정이 `logs`·`journald`·`process`·`http_check`·`custom_metrics`를 켜지 못하게 한다(반복). 그 기능의 능력도 유닛에서 뺀다 |
| `--telemetry-port <포트>` | 에이전트가 자기 지표를 내는 `127.0.0.1` 포트(1024~65535, 4317·4318 제외). 기본 8888. 호스트에서 8888을 다른 프로그램이 쓰면 다른 포트를 준다. 로컬 정책에 기록하며 원격 설정으로는 바꿀 수 없다(4.1 포트) |
| `--env <env>` | 이 호스트의 환경(`prod` 등). 앱 인스턴스가 없는 호스트는 이 값을 env로 보인다 |
| `--process <이름>[=<정규식>]` | 감시 프로세스. 이름만 주면 실행 파일 이름이 정확히 같은 것, 정규식은 실행 파일 이름에 대한 RE2(1~256자, `$$`·`${` 금지). 같은 이름은 합산. 최대 50. **주의**: 다른 사용자 프로세스를 읽으려고 서비스에 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`를 준다. 이 두 능력이면 에이전트가 이 호스트의 모든 프로세스 메모리와 모든 파일을 읽을 수 있으므로 프로세스 개수가 꼭 필요할 때만 쓴다(설치 때 WARN 1줄) |
| `--nginx-status-url <url>` | 로컬 nginx `stub_status`: `http://127.0.0.1[:port]/path`·`http://localhost[:port]/path`·`http://[::1][:port]/path`만. 최대 8, host:port마다 하나. 기본 꺼짐 |
| `--log <glob>[=<source>]` | 이 로그 파일의 줄을 보낸다. 절대 경로, 디렉터리 안 `*`·`?`·`[...]`, 디렉터리 `**`. `<source>`는 로그 화면의 원천 이름(소문자·숫자·`_`·`.`·`-`, 32자, 기본 `file`, `java`·`nginx`·`nginx_error`·`journald`는 예약). 옵션 최대 20, 맞는 파일 합 500. `/proc`·`/sys`·`/dev`·`/run`과 에이전트 자기 디렉터리 아래는 거부. 8장 |
| `--nginx-access-log <경로>` | nginx 접근 로그(combined, 8.2의 필드를 더할 수 있음). 최대 8 |
| `--nginx-error-log <경로>` | nginx 오류 로그. 최대 8 |
| `--journald[=<unit>,...]` | 시스템 저널(info 이상): 전체 또는 준 유닛만(최대 50) |
| `--top-processes <n>` | 30초마다 모든 프로세스의 CPU·메모리를 실행 파일 이름으로, 서버가 CPU·메모리 상위 `<n>`을 둔다(0~50, 0은 끔). 명령줄·사용자·pid 없음 |
| `--http-check <이름>=<url>` | `<url>`(`http`·`https`, 사용자 정보·따옴표·공백·`$` 없음, 512자)을 30초마다(제한 10초) 요청해 검사 `<이름>`(소문자·숫자·`_`·`.`·`-`, 32자)으로 up·상태·시간을 보낸다. URL 자체는 보내지 않는다. 최대 20 |
| `--custom-metrics-otlp` | `127.0.0.1:4317`(gRPC)·`127.0.0.1:4318`(HTTP)에서 OTLP 사용자 지표를 받는다 |
| `--custom-metrics-statsd <port>` | UDP `127.0.0.1:<port>`(1024~65535)에서 DogStatsD 사용자 지표를 받는다 |
| `--ec2 auto\|on\|off` | EC2 감지기(IMDSv2로 인스턴스 id·리전·영역·유형). 기본 `auto`(EC2면 켬) |
| `--package <파일>` | 이 머신의 otelcol-contrib 0.166.0 `.rpm`·`.tar.gz` |
| `--download` | 고정 패키지를 GitHub에서 받기 |
| `--upgrade` | `--package`·`--download`와 함께: 수집기·`lib.sh`·템플릿·동기화 스크립트를 바꾸고 토큰·정책·설정은 둔다(9.3) |
| `--print-config` | 설정만 출력. `--api-url`과 `--settings-file <파일>`을 주면 그 원격 설정 본문의 설정 |
| `--uninstall` | 서비스·타이머·설정·토큰·정책·상태 디렉터리(로그 오프셋·큐·원격 설정)·사용자·스크립트가 설치한 패키지 제거 |

## 4. 수집 내용과 개인정보

- 15초마다 CPU(상태별)·부하·메모리·스왑·실제 파일시스템(tmpfs·overlay·proc 등과 `/dev`·`/proc`·`/sys`·`/run`·`/snap`·컨테이너 저장소 아래 마운트 제외)·디스크·네트워크(`lo` 제외) 카운터·TCP 연결 상태·프로세스 상태별 개수·가동 시간. 지표 이름은 `host_*`·`nginx_*`(`docs/27` 2.2).
- 감시 프로세스는 준 이름으로 개수·CPU·RSS 합만 보낸다. **명령줄·인자·소유자·pid·실행 경로는 수집하지 않는다**(수집기 설정에서 끄고, 들어와도 서버가 버린다, SEC-143). 감시하지 않는 프로세스는 개수에만 들어간다.
- 다른 사용자 프로세스의 실행 파일을 읽으려고 `--process`가 하나라도 있을 때만(원격 모드는 정책이 `process`를 막지 않으면) 서비스에 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`를 준다. 파일 로그 옵션은 `CAP_DAC_READ_SEARCH`만(8장). 둘 다 없으면 능력 없음. `--top-processes`는 능력이 필요 없다(이름·CPU·메모리는 누구나 읽음).
- 상위 프로세스: 실행 파일 이름(못 읽으면 명령의 기본 이름)·CPU·RSS만. pid·명령줄·소유자·경로는 수집기가 보내기 전에 지운다.
- HTTP 검사: 검사마다 수신기 하나, 점마다 검사 이름(`argos.check`), 수집기가 URL(`http.url`)과 URL을 되풀이하는 오류 문구를 지운다. 템플릿 `http_check_down`이 2분 실패를 알린다.
- 사용자 지표: 호스트의 앱이 루프백으로만 보낸다(다른 주소에서는 받지 않음). 보낸 쪽은 호스트·Argos 속성을 정할 수 없다(`host.*`·`os.*`·`cloud.*`·`argos.*`를 지우고 에이전트 것을 붙임). 서버는 `custom_<이름>`으로 둔다(호스트당 1,000 시리즈). 같은 호스트에 Datadog Agent가 아직 돌면 StatsD 포트를 8125가 아닌 것으로.
- 사용자 지표 이름·태그 키는 소문자로, `a-z`·`0-9`·`_` 밖의 글자는 `_`로 바뀐다. Argos가 호스트에 직접 붙이는 엔터티 태그 키(`env`·`team`·`service`·`instance`·`host`·`version` 등)는 `tag_<키>`로 남는다: `#env:prod`는 `tag_env="prod"`(호스트의 `env`는 `--env` 값). 셸에서 시험하려면 bash `/dev/udp`(모든 배포판)나 대기 1초 이상의 netcat(RHEL·Rocky의 nmap-ncat은 `-w0`을 거부)을 쓴다:
  ```sh
  echo 'orders.created:1|c|#shop:web' > /dev/udp/127.0.0.1/18125
  echo 'orders.queue_depth:7|g|#shop:web' | nc -u -w1 127.0.0.1 18125
  ```
  약 30초 안에(15초 집계 뒤 다음 전송) `custom_orders_created{shop="web"}`·`custom_orders_queue_depth{shop="web"}`로 보인다.
- 에이전트 자기 상태: 수집기 자기 지표(대기열·실패·거부·메모리·가동 시간)를 30초마다 `127.0.0.1:8888`(또는 `--telemetry-port`)에서 읽어 `host_agent_*`로 보낸다(템플릿 `host_agent_log_queue_filling`·`host_agent_send_failing`).

### 4.1 포트

수집기는 루프백 주소에서만 듣는다: 자기 지표 TCP 8888(또는 `--telemetry-port`), 사용자 지표를 켜면 TCP 4317·4318(`--custom-metrics-otlp`)과 `--custom-metrics-statsd`의 UDP 포트. 다른 프로세스가 그중 하나를 `127.0.0.1`이나 모든 주소에서 이미 듣고 있으면 수집기는 시작하자마자 끝나고 systemd가 5초마다 다시 띄운다. 그래서 `install.sh`는 아무것도 바꾸기 전에 이 포트를 확인하고(`ss`, 없으면 `/proc/net/tcp`·`/proc/net/udp`) 포트와 할 일을 말하며 멈춘다.

```text
ERROR: port 8888/tcp on 127.0.0.1 is in use by another process; the agent serves its own metrics there: choose a free port with install.sh --telemetry-port <1024 to 65535>
```

이전 설치의 수집기가 자기 포트를 쥐고 있는 것은 충돌이 아니다. 원격 설정도 적용 전에 같은 방법으로 확인한다: 다른 프로세스가 StatsD·OTLP 포트를 쥐고 있으면 그 사유로 `rejected`, 지금 설정은 그대로이고 동기화가 1분마다 다시 확인하므로 포트가 비면 프로필이 적용된다.
- 모든 리소스에 `argos.settings.version`(적용한 프로필 버전, 로컬 모드 0)·`argos.settings.mode`(`remote`·`local`)가 붙어 Argos가 호스트가 어떤 설정으로 도는지 보인다.
- 호스트 이름·마운트 경로·인터페이스 이름·감시 프로세스 이름·nginx host:port는 업무 이름일 수 있다(마스킹 안 함, `docs/02` 데이터 분류표).

## 5. nginx

호스트의 루프백 주소에 stub_status를 연다.

```nginx
server {
    listen 127.0.0.1:8080;
    location = /nginx_status { stub_status; allow 127.0.0.1; deny all; }
}
```

`--nginx-status-url http://127.0.0.1:8080/nginx_status`를 더하면 활성·읽기·쓰기·대기 연결, 요청·accepted·handled가 들어오고, 서버가 버려진 연결(`nginx_connections_dropped`)과 `nginx_up`을 계산한다. 템플릿 `nginx_down`(critical, 장애 선언 가능)·`nginx_dropped_connections`(warning). 원격 nginx·HTTPS 상태 페이지는 지원하지 않는다. 접근·오류 로그는 8.2.

## 6. 생존 판정과 퇴역

- 서버는 보고한 적 있는 호스트마다 15초마다 `host_agent_up`을 쓴다: 마지막 보고 후 60초 이내 1, 아니면 0. `host_down` 템플릿이 약 3분 안에 알리고, 발화 중에는 같은 호스트의 다른 host·nginx·EC2 알림을 억제한다.
- 영구히 내린 서버는 퇴역시키기 전까지 다운으로 남는다. `PUT /api/v1/admin/host-agents/{entityId}`에 `{"state": "retired"}`. 퇴역한 호스트가 그 호스트의 토큰으로 다시 보고하면 active로 돌아온다.
- 묶기: 호스트(호스트 이름)는 처음 받아들인 보고의 토큰에 묶인다. 다른 토큰으로 같은 호스트 이름을 보고하면 그 점은 거부되고(수집기 로그의 `partial success`, 사유 `host_bound_to_other_token`) 감사에 `HOST_AGENT_BINDING_REFUSED`가 남는다. 호스트를 다른 토큰으로 옮기려면 관리자가 `POST /api/v1/admin/host-agents/{entityId}/rebind`에 `{"token_id": "<새 토큰 id>"}`(바로 묶음) 또는 빈 본문(묶음을 풀어 다음에 받아들인 보고의 토큰에 묶임)을 보낸다.
- EC2: 호스트 에이전트가 먼저 보고하면 AWS 계정 통합이 같은 인스턴스를 별칭 `ec2:<instance-id>`로 그 호스트에 붙인다. AWS 계정 통합이 먼저 등록한 인스턴스(사설 DNS 이름)와 호스트 이름이 다르면 합치지 않는다: 호스트는 자기 이름의 엔터티에 태그 `ec2_instance_id`를 달고, 서버 로그에 WARN 1줄이 남는다. 한 화면으로 보려면 관리자가 별칭으로 합친다.

## 7. 운영

```sh
systemctl status argos-host-agent
journalctl -u argos-host-agent -n 100
systemctl status argos-host-agent-sync.timer          # 원격 설정
journalctl -u argos-host-agent-sync -n 50
sh install.sh --uninstall
```

토큰 교체: (1) 새 토큰을 발급한다(같은 팀). (2) 호스트마다 `POST /api/v1/admin/host-agents/{entityId}/rebind`에 `{"token_id": "<새 토큰 id>"}`로 새 토큰에 묶는다. (3) 호스트의 토큰 파일에 새 토큰을 쓰고 설치를 다시 실행(또는 `/etc/argos-host-agent/token`의 `ARGOS_HOST_TOKEN=` 값을 바꾸고 `systemctl restart argos-host-agent`)한다. (2)와 (3) 사이의 보고는 거부되고 수집기는 다시 보내지 않으므로 그 몇십 초의 점이 빈다. (4) 옛 토큰을 폐기한다. 폐기한 토큰은 5초 안에 거부된다. 폐기한 토큰으로 계속 보고하는 호스트가 있어도 같은 주소의 Java 에이전트는 막히지 않는다(토큰당 시간당 감사 1행만 남는다).

문제 확인:

| 증상 | 확인 |
|---|---|
| 호스트가 안 보임 | `journalctl -u argos-host-agent`에 `Unauthenticated`(토큰 틀림·폐기·앱 토큰), `x509`(CA·`--server-name`), 연결 거부(주소·방화벽 9100) |
| 일부 지표만 빠짐 | 서버 로그·수집기 로그의 `partial success`(호스트당 요청 속도, 다른 토큰에 묶인 호스트, 토큰당 새 호스트 분당 60·호스트 1,000·점 초과, 128자 넘는 라벨 값, 파일시스템·디스크·인터페이스 64개 초과, 호스트당 시리즈 500)와 서버 메트릭 `argos_collector_rejected_total{reason}` |
| 감시 프로세스가 0 | 실행 파일 이름 확인(`ps -o comm= -p <pid>`), 정규식, `--process`로 설치했는지(능력) |
| 설치가 `port ... is in use by another process`로 멈춤 | `ss -ltnup`로 그 포트를 쓰는 프로세스 확인. 8888이면 `--telemetry-port <빈 포트>`로 다시 설치, StatsD면 다른 포트, OTLP 4317·4318이면 그 프로세스를 멈추거나 `--custom-metrics-otlp`를 뺀다(4.1) |
| 프로필이 적용되지 않음(`rejected`·`pending`) | 호스트 화면의 사유(`port ... is in use`는 4.1), `journalctl -u argos-host-agent-sync`(`not under a log directory allowed by the local policy`·`does not look like a log`·`turned off on this host by the local policy`는 로컬 정책, `refused the host token`·`bound to another host token`·`asked to wait`는 서버 응답, `did not answer`는 주소·프록시·CA) |

## 8. 로그 (ADR-0011 C-340)

`--log`·`--nginx-access-log`·`--nginx-error-log`·`--journald`를 주면 로그 줄이 Argos로 간다. 로그 화면에 Java 에이전트 줄과 함께 호스트·원천·파일이 붙어 보이고, 그 호스트를 볼 수 있는 사람(호스트의 팀 또는 모든 호스트를 보는 사람)만 본다.

```sh
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm \
  --log '/opt/shop/logs/*.log=shop' --log '/var/log/app/**/*.log' \
  --nginx-access-log /var/log/nginx/access.log --nginx-error-log /var/log/nginx/error.log \
  --journald=nginx.service,sshd.service
```

### 8.1 동작

- 설치 뒤에 쓰인 줄만 보낸다. 회전된 파일은 끝까지 읽고, 압축 파일(`.gz`·`.bz2`·`.xz`·`.zst`·`.zip`)은 건너뛴다.
- `--log` 파일에서 공백이나 `Caused by:`·`Wrapped by:`로 시작하는 줄과 예외 머리줄(`java.lang.IllegalStateException: order 7 failed`·`java.lang.StackOverflowError` 등)은 앞 항목에 붙는다. 그래서 Java 스택 트레이스(logback·log4j2·Spring Boot·`Exception in thread "main" ...`·`Suppressed:`·`... 5 more`)는 한 항목(첫 줄 = 메시지, 나머지 = 스택)이다. 빈 줄은 빠진다. 항목은 다음 항목이 시작될 때나 첫 줄 뒤 5초에 보낸다(파일 끝의 스택은 5초 기다림, 그보다 느리게 쓰인 스택은 나뉠 수 있음). nginx 로그와 저널은 줄마다 한 항목. 한 항목은 최대 64 KiB(nginx 16 KiB).
- 수준은 ERROR·WARN·INFO 셋: `level=`·`"level":` 필드 → 줄의 낱말(`ERROR`·`SEVERE`·`FATAL`·`WARN` 등) → 없으면 INFO(스택이 따라오면 ERROR).
- 저널은 `MESSAGE`·`PRIORITY`·`SYSLOG_IDENTIFIER`·`_SYSTEMD_UNIT`만 보낸다. 명령줄·실행 경로·pid·uid는 호스트를 떠나지 않는다. 서비스는 `systemd-journal` 그룹으로 저널을 읽는다.
- **마스킹**: 서버가 Java 에이전트 로그와 같은 규칙(비밀 `key=value` 값, `Bearer` 토큰, Argos 토큰, 이메일, 카드 번호, 휴대전화·주민등록번호, JWT)으로 가리고 IPv4 주소는 서버 기본 IP 모드(개인정보 설정)를 따른다.
- **주의**: 다른 사용자 소유 로그를 읽으려고 서비스에 `CAP_DAC_READ_SEARCH`를 준다. 이 능력이면 에이전트가 이 호스트의 모든 파일을 읽을 수 있다. 준 경로만 읽고 자기 토큰·상태 디렉터리·`/etc/shadow`·`/etc/gshadow`는 읽지 않는다. 설치 때 WARN 1줄.
- **Argos 서버가 멈춰 있을 때**: 파일 오프셋과 최대 1 GiB 전송 큐를 `/var/lib/argos-host-agent`(0700)에 두므로 그 사이의 줄은 서버가 돌아오면 보낸다. 큐가 차면 에이전트는 읽기를 멈추고(버리지 않는다) logrotate가 아직 읽지 않은 파일을 지울 때만 잃는다. 예상하는 가장 긴 서버 중단을 덮을 만큼 회전 파일을 남기고, 호스트에 1 GiB 여유를 둔다.
- 서버의 토큰별·호스트별 초당 줄·바이트 상한(`argos.host-agent.log-*`)을 넘으면 에이전트가 기다렸다 다시 보낸다. 한 요청이 상한 자체보다 크지 않으면 버려지지 않는다.

### 8.2 nginx 로그

접근 로그는 `combined` 형식으로 읽는다. `log_format` 끝에 아래 필드를 더하면 업스트림 주소·상태·시간이 채워진다.

```nginx
log_format argos '$remote_addr - $remote_user [$time_local] "$request" '
                 '$status $body_bytes_sent "$http_referer" "$http_user_agent" '
                 '"$http_x_forwarded_for" rt=$request_time ua="$upstream_addr" '
                 'us="$upstream_status" urt="$upstream_response_time" '
                 'uct="$upstream_connect_time" uht="$upstream_header_time" rl=$request_length';
access_log /var/log/nginx/access.log argos;
```

- 접근 줄마다 로그 항목 하나(5xx ERROR, 4xx WARN, 그 밖 INFO): 메서드, 질의를 뺀 경로, 상태, 클라이언트 주소(IP 모드), User-Agent, 시간. remote user와 질의 값은 저장하지 않는다.
- 호스트마다 줄을 세어 지표를 만든다: `nginx_http_requests`(`status_class`별), `nginx_request_time`(`stat` avg·p95·max, ms), `nginx_http_5xx_percent`(10초에 응답 10건 이상일 때만, 한가한 호스트의 1건 실패가 100%로 읽히지 않게). 템플릿 `nginx_5xx_rate`는 한 호스트 응답의 5% 이상이 5분 동안 5xx면 경고한다(warning만, 장애를 열지 않음. 호스트 다운 중에는 쉰다).
- 오류 로그는 심각도(`error` 이상 ERROR, `warn` WARN)와 업스트림 실패 원인(`connection_refused`·`timed_out`·`no_live_upstreams` 등)을 남긴다.

## 9. 원격 설정 (ADR-0011 C-342~C-344)

### 9.1 동작

`--api-url`로 설치하면 타이머 `argos-host-agent-sync.timer`가 1분마다(부팅 30초 뒤, 설치 직후) 에이전트 사용자로(root 아님) `argos-host-agent-sync`를 실행한다.

1. `GET <api-url>/api/v1/host-agent/settings?host=<호스트 이름>`을 호스트 토큰과 마지막 ETag로 요청한다. 바뀐 것이 없으면 `304`, 할 일 없음.
2. 새 프로필 버전이면 `install.sh`와 같은 코드(`lib.sh`)로 옵션 줄을 읽고(실행하는 것은 없다) 로컬 정책으로 검사하고, 설치된 템플릿으로 렌더해 다른 프로세스가 쥔 포트가 없는지(4.1)와 `otelcol-contrib validate`로 확인한 뒤 원자적으로 바꾼다.
3. 수집기는 `SIGHUP`으로 다시 읽는다. 30초 안에 자기 지표를 다시 내고 그대로 돌지 않으면 이전 설정으로 되돌린다.
4. `POST <api-url>/api/v1/host-agent/settings/status`로 `applied` 또는 `rejected`와 사유(Argos 호스트 화면에 보임), 1시간마다 `unchanged`를 보고한다.

서버가 `429`면 `Retry-After`만큼 기다리고, 오류면 60초부터 두 배씩 최대 1시간 기다린다. 토큰은 `curl`의 표준 입력으로만 넘기고 출력하지 않는다. `--ca-file`의 CA를 먼저, 다음에 시스템 신뢰를 쓴다. 프록시는 `systemctl edit argos-host-agent-sync.service`에 `Environment=https_proxy=http://proxy:3128`. 바로 확인하려면 `systemctl start argos-host-agent-sync.service`.

### 9.2 로컬 정책

`/etc/argos-host-agent/policy`(root:root 0644)가 원격 설정이 할 수 있는 범위를 정한다.

```text
remote_settings on
logs on
journald on
process on
http_check on
custom_metrics on
telemetry_port 8888
log_root /var/log
...
log_pattern *.log
...
```

- 원격 로그 경로는 `log_root` 아래여야 하고, 파일 이름이 `log_pattern`에 맞거나 `/var/log` 바로 아래의 확장자 없는 파일(`messages`·`secure` 등)이어야 한다. 원격 경로는 `*`·`?`·`**`만 쓸 수 있고 `[...]`은 거부한다.
- 정책과 상관없이 늘 거부: `/etc/shadow*`·`/etc/gshadow*`·`/root`·모든 `.ssh` 디렉터리·`*.pem`·`*.key`·`*.p12`·`*.jks`·`*.keystore`·`/var/log/btmp`·`wtmp`·`lastlog`·`faillog`·`/proc`·`/sys`·`/dev`·`/run`·에이전트 자기 디렉터리. 수집기 설정도 이 경로를 제외하므로 와일드카드가 닿아도 읽지 않는다(로컬 모드도 같음).
- 원격 설정은 수집 주소·토큰·CA·TLS·내보내기·정책 자체를 바꿀 수 없다. 프로필에 그런 옵션이 있으면 프로필 전체를 거부한다.
- `install.sh --allow-log-root`·`--allow-log-pattern`·`--deny-remote`·`--telemetry-port`가 정책을 쓴다(root가 직접 고쳐도 된다). 다음 확인(1분 안)이 새 정책으로 다시 렌더하고, 지금 프로필이 더는 허락되지 않으면 설치 기본(버전 0)으로 내려가 사유를 보고한다.
- 설치 때 정책이 허락할 수 있는 능력을 유닛에 준다: 로그 `CAP_DAC_READ_SEARCH`, 프로세스 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`, 저널 `systemd-journal` 그룹. `--deny-remote`로 막은 기능의 능력은 주지 않는다. 준 것마다 경고 1줄.
- 남는 위험: 수집기는 심볼릭 링크를 따른다. 허용 디렉터리 안의 링크가 밖의 파일을 가리키면 그 파일도 읽힌다(그 디렉터리에 쓸 수 있는 사용자를 믿어야 한다).

### 9.3 업그레이드

Argos 서버는 호스트를 업그레이드하지 않는다. 호스트 목록에서 고정 버전보다 오래된 수집기를 표시한다. 새 `deploy/host-agent` 디렉터리와 패키지를 호스트에 복사하고:

```sh
sh install.sh --upgrade --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

명령 한 줄 설치를 쓴다면 같은 명령(`curl -fsSL https://<Argos>/install/host.sh | sudo sh -s -- --url https://<Argos>`, 코드 불필요)이 Argos 서버 버전의 스크립트와 패키지로 이 업그레이드를 한다.

토큰·정책(텔레메트리 포트 포함)·설치 정보는 그대로다. 로컬 모드는 저장한 옵션(`/etc/argos-host-agent/options`)으로 다시 렌더하고, 원격 모드는 지금 설정을 두고 다음 확인이 새 템플릿으로 다시 렌더한다.

### 9.4 Amazon Linux 2

Amazon Linux 2는 systemd 219라 ambient 능력과 `StateDirectory`가 없다. 스크립트는 호환 유닛(`MemoryLimit=256M`, 능력 없음)을 설치하고 `/var/lib/argos-host-agent`를 직접 만든다. 다른 사용자의 로그 파일과 다른 사용자 프로세스의 실행 파일은 읽지 못한다(프로세스 이름·CPU·메모리는 됨). 스크립트가 경고하고 설정 상태에 `caps=none`이 보인다. 그런 로그를 모으려면 `argos-host-agent` 사용자가 읽을 수 있게 한다(읽기 권한 있는 그룹 등).

### 9.5 호스트의 파일

| 경로 | 소유·권한 | 용도 |
|---|---|---|
| `/etc/argos-host-agent/token` | root 0600 | `ARGOS_HOST_TOKEN=...`, systemd만 읽음 |
| `/etc/argos-host-agent/install.conf` | root 0644 | 모드·수집 주소·API 주소·CA·바이너리·유닛 종류 |
| `/etc/argos-host-agent/policy` | root 0644 | 로컬 정책 |
| `/etc/argos-host-agent/options` | root 0644 | 로컬 모드 수집 옵션(`--upgrade`용) |
| `/etc/argos-host-agent/config.yaml` | root:argos-host-agent 0640 | 로컬 모드 설정 |
| `/var/lib/argos-host-agent/config.yaml` | argos-host-agent 0640 | 원격 모드 설정(동기화가 씀) |
| `/var/lib/argos-host-agent/sync/` | argos-host-agent 0700 | ETag·적용 버전·이전 설정·백오프 |
| `/opt/argos-host-agent/` | root 0755 | `lib.sh`·템플릿·`bin/argos-host-agent-sync`(`.tar.gz`면 `bin/otelcol-contrib`도) |
