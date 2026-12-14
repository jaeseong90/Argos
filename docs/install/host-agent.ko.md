<!-- SPDX-License-Identifier: Apache-2.0 -->

# 호스트 에이전트 설치 (Rocky Linux·Amazon Linux 2023·EC2)

호스트 에이전트는 Linux 호스트의 CPU·메모리·스왑·부하·파일시스템·디스크·네트워크·TCP 연결·가동 시간, 감시 프로세스, 선택한 로컬 nginx를 Argos 서버로 보낸다. 호스트 보고가 끊기거나 디스크가 차거나 감시 프로세스가 사라지면 호스트 알림 템플릿(`host_down`·`host_disk_full`·`host_process_missing` 등)이 알리고 장애를 열 수 있다. 설계는 `docs/27` 3.3, 영어 안내는 `deploy/host-agent/README.md`.

에이전트는 업스트림 **OpenTelemetry Collector contrib 0.166.0**(Apache-2.0)을 그대로 쓰고, Argos가 설정·설치 스크립트·서버 수신을 준다. `install.sh`는 패키지의 SHA-256을 스크립트에 고정한 값과 비교한다.

지원: Rocky Linux 8·9, RHEL 호환 8·9, Amazon Linux 2023(x86_64·aarch64, systemd). 다른 배포판은 경고 후 진행한다.

## 1. 준비

1. **수집기 주소**: 호스트에서 닿는 `<Argos 서버>:9100`.
2. **CA 인증서**: 수집기 인증서가 시스템 신뢰 목록에 없으면 그 CA(Compose를 `--self-signed-tls`로 설치했다면 `deploy/compose/tls/server.crt`).
3. **호스트 토큰**: 관리자가 발급한다(`POST /api/v1/admin/host-agents/tokens`, 호스트 에이전트 관리). `argos_h_`로 시작하고 발급 때 한 번만 보인다. 토큰 하나로 호스트 1,000대까지. 앱 에이전트 토큰(`argos_...`)은 거부된다.
4. **패키지**: `otelcol-contrib_0.166.0_linux_amd64.rpm`(또는 `_arm64.rpm`, 같은 릴리스의 `.tar.gz`). 사내 번들·폐쇄망은 파일을 호스트에 복사해 `--package`로 준다. 인터넷이 되면 `--download`(curl, github.com 접근 필요).

## 2. 설치

root로, 토큰은 root만 읽는 파일에 둔다.

```sh
install -m 0600 /dev/null /root/argos-host-token
vi /root/argos-host-token            # argos_h_... 붙여 넣기
sh install.sh --server argos.example.com:9100 --token-file /root/argos-host-token \
  --ca-file /root/argos-ca.pem --env prod \
  --process java --process 'pg=^(postgres|postmaster)$' \
  --package ./otelcol-contrib_0.166.0_linux_amd64.rpm
```

약 30초 안에 호스트 목록(`GET /api/v1/hosts`)에 나타난다. 서버의 설정 생성기 `GET /api/v1/admin/host-agents/config?server=...&env=...&process=...`가 같은 설정과 설치 명령을 만들어 준다(토큰은 들어 있지 않다).

스크립트가 하는 일:

1. 옵션·토큰 형식·패키지 SHA-256을 검사하고 아니면 거부한다(종료 2 사용법 오류, 1 실패).
2. RPM은 `rpm -U` 뒤 패키지 자체의 `otelcol-contrib.service`를 끈다. tar.gz는 `/opt/argos-host-agent/bin`에 푼다.
3. 시스템 사용자 `argos-host-agent`를 만든다.
4. `/etc/argos-host-agent/config.yaml`(0640, root:argos-host-agent)을 쓰고 `otelcol-contrib validate`로 확인한다. 토큰은 `/etc/argos-host-agent/token`(0600, root)에 systemd `EnvironmentFile` 형식으로 쓴다. 토큰은 화면·명령줄·설정 파일 어디에도 나오지 않는다. CA는 `/etc/argos-host-agent/ca.pem`.
5. `/etc/systemd/system/argos-host-agent.service`(`MemoryMax=256M`, `Restart=always`, `NoNewPrivileges`, `ProtectSystem=full`)를 설치하고 시작한다.

옵션을 바꿔 다시 실행하면 설정을 다시 쓰고 재시작한다. 바꾸지 않고 설정만 보려면(root·토큰 불필요):

```sh
sh install.sh --print-config --server argos.example.com:9100 --process java
```

## 3. 옵션

| 옵션 | 뜻 |
|---|---|
| `--server <host:port>` | 수집기 주소(필수) |
| `--token-file <파일>` | 호스트 토큰 파일(설치 때 필수) |
| `--ca-file <pem>` | 수집기 인증서의 CA. 기본은 시스템 신뢰 목록 |
| `--server-name <이름>` | 주소와 다른 TLS 이름을 검증할 때 |
| `--plaintext` | TLS 없음. 평가·데모 서버 전용 |
| `--env <env>` | 이 호스트의 환경(`prod` 등). 앱 인스턴스가 없는 호스트는 이 값을 env로 보인다 |
| `--process <이름>[=<정규식>]` | 감시 프로세스. 이름만 주면 실행 파일 이름이 정확히 같은 것, 정규식은 실행 파일 이름에 대한 RE2(1~256자, `$$`·`${` 금지). 같은 이름은 합산. 최대 50 |
| `--nginx-status-url <url>` | 로컬 nginx `stub_status`: `http://127.0.0.1[:port]/path`·`http://localhost[:port]/path`·`http://[::1][:port]/path`만. 최대 8, host:port마다 하나. 기본 꺼짐 |
| `--ec2 auto\|on\|off` | EC2 감지기(IMDSv2로 인스턴스 id·리전·영역·유형). 기본 `auto`(EC2면 켬) |
| `--package <파일>` | 이 머신의 otelcol-contrib 0.166.0 `.rpm`·`.tar.gz` |
| `--download` | 고정 패키지를 GitHub에서 받기 |
| `--print-config` | 설정만 출력 |
| `--uninstall` | 서비스·설정·토큰·사용자·스크립트가 설치한 패키지 제거 |

## 4. 수집 내용과 개인정보

- 15초마다 CPU(상태별)·부하·메모리·스왑·실제 파일시스템(tmpfs·overlay·proc 등과 `/dev`·`/proc`·`/sys`·`/run`·`/snap`·컨테이너 저장소 아래 마운트 제외)·디스크·네트워크(`lo` 제외) 카운터·TCP 연결 상태·프로세스 상태별 개수·가동 시간. 지표 이름은 `host_*`·`nginx_*`(`docs/27` 2.2).
- 감시 프로세스는 준 이름으로 개수·CPU·RSS 합만 보낸다. **명령줄·인자·소유자·pid·실행 경로는 수집하지 않는다**(수집기 설정에서 끄고, 들어와도 서버가 버린다, SEC-143). 감시하지 않는 프로세스는 개수에만 들어간다.
- 다른 사용자 프로세스의 실행 파일을 읽으려고 `--process`가 하나라도 있을 때만 서비스에 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`를 준다. 없으면 능력 없음.
- 호스트 이름·마운트 경로·인터페이스 이름·감시 프로세스 이름·nginx host:port는 업무 이름일 수 있다(마스킹 안 함, `docs/02` 데이터 분류표).

## 5. nginx

호스트의 루프백 주소에 stub_status를 연다.

```nginx
server {
    listen 127.0.0.1:8080;
    location = /nginx_status { stub_status; allow 127.0.0.1; deny all; }
}
```

`--nginx-status-url http://127.0.0.1:8080/nginx_status`를 더하면 활성·읽기·쓰기·대기 연결, 요청·accepted·handled가 들어오고, 서버가 버려진 연결(`nginx_connections_dropped`)과 `nginx_up`을 계산한다. 템플릿 `nginx_down`(critical, 장애 선언 가능)·`nginx_dropped_connections`(warning). 원격 nginx·HTTPS 상태 페이지는 지원하지 않고, 접근·오류 로그는 수집하지 않는다.

## 6. 생존 판정과 퇴역

- 서버는 보고한 적 있는 호스트마다 15초마다 `host_agent_up`을 쓴다: 마지막 보고 후 60초 이내 1, 아니면 0. `host_down` 템플릿이 약 3분 안에 알리고, 발화 중에는 같은 호스트의 다른 host·nginx·EC2 알림을 억제한다.
- 영구히 내린 서버는 퇴역시키기 전까지 다운으로 남는다. `PUT /api/v1/admin/host-agents/{entityId}`에 `{"state": "retired"}`. 퇴역한 호스트가 다시 보고하면 active로 돌아온다.
- EC2: AWS 계정 통합과 함께 쓰면 같은 인스턴스는 별칭 `ec2:<instance-id>`로 한 엔터티가 된다(먼저 등록한 쪽의 이름 유지).

## 7. 운영

```sh
systemctl status argos-host-agent
journalctl -u argos-host-agent -n 100
sh install.sh --uninstall
```

토큰 교체: 새 토큰을 발급해 토큰 파일에 쓰고 설치를 다시 실행(또는 `/etc/argos-host-agent/token`의 `ARGOS_HOST_TOKEN=` 값을 바꾸고 `systemctl restart argos-host-agent`)한 뒤 옛 토큰을 폐기한다. 폐기한 토큰은 5초 안에 거부된다.

문제 확인:

| 증상 | 확인 |
|---|---|
| 호스트가 안 보임 | `journalctl -u argos-host-agent`에 `Unauthenticated`(토큰 틀림·폐기·앱 토큰), `x509`(CA·`--server-name`), 연결 거부(주소·방화벽 9100) |
| 일부 지표만 빠짐 | 서버 로그·수집기 로그의 `partial success`(호스트당 요청 속도·토큰당 호스트 1,000 초과) |
| 감시 프로세스가 0 | 실행 파일 이름 확인(`ps -o comm= -p <pid>`), 정규식, `--process`로 설치했는지(능력) |
