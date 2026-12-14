# 호스트·EC2·Kafka·MSK 모니터링과 앱 없는 장애 (사내 Datadog 대체 범위)

상태: **v0.1 (PM, 2026-12-13)**. 결정은 `docs/adr/0011-integrated-monitoring.md` C-333~C-338. 상위 구조는 `docs/20-integrated-monitoring-architecture.md`(엔터티·범용 메트릭·통합 실행기·C-302 호스트 에이전트)이고, 이 문서는 그중 사내 대체에 바로 필요한 네 갈래를 계약 수준으로 정한다.

## 0. 왜 지금인가

- 사내 요구(2026-12-11, 2026-12-13 재확인): 수집 범위에 **AWS EC2**, 일반 리눅스(**Rocky Linux**) 호스트, 자체 운영 **Kafka**, 실시간 데이터를 넘기는 **AWS MSK**를 넣는다.
- 지금 사내에서는 흐름이 끊기면 Datadog이 알림을 보내고 장애(incident)로 표시하며, 담당자가 처리한다. Argos도 같은 흐름을 앱이 아닌 대상에 대해 해야 한다.
- 현재 빈칸(PM 점검 2026-12-11):
  - 장애 자동 선언은 앱 알림만 따른다(`IncidentService.onAlertTransition`이 `appId == null`이면 끝남).
  - CloudWatch 수집은 RDS·Aurora(DB 대상의 선택 항목)뿐이다.
  - 호스트 에이전트는 설계(20 §12, C-302)만 있고 만들지 않았다.
  - Kafka는 Java 클라이언트 쪽 계측(송신·소비 루프)만 있다. 브로커·토픽·컨슈머 그룹 상태는 보지 않는다.
- 원칙: 장애 가치 순서(감지 → 알림 → 장애 등록 → 담당자 → 원인 분류). 기능 수가 아니라 Datadog 해당 기능의 깊이(20 §2.6, C-294).

## 1. Datadog 대응표 (이 문서의 범위)

| Datadog 기능 | Datadog이 하는 것 | Argos v1 (이 문서) | 뒤로 미룸 |
|---|---|---|---|
| AWS 통합: EC2 | 계정·리전 등록(키·역할), 인스턴스 자동 발견·태그, CloudWatch `AWS/EC2` 지표, 상태 검사·예약 이벤트, 중지·종료 인스턴스 숨김 | 3.1: 계정·리전 등록, 발견(태그 필터), `DescribeInstanceStatus`(무료) 1분, CloudWatch 5분, 예약 이벤트, 상태(running 등), 태그 매핑(env·team·이름) | CloudWatch Metric Streams, 상세 모니터링 1분 자동 감지 |
| AWS 통합: MSK | 클러스터·브로커 지표(`AWS/Kafka`), 상태, 컨슈머 지연(MaxOffsetLag·SumOffsetLag·EstimatedMaxTimeLag) | 3.1: 프로비저닝 클러스터 발견, `DescribeClusterV2` 상태, 브로커 지표, 컨슈머 지연 3종, 비용 추정 | MSK Serverless·Connect, 오픈 모니터링(Prometheus) |
| Kafka 통합 + kafka_consumer | 브로커 JMX 지표, 컨슈머 그룹 오프셋 지연(브로커에서 직접), 추정 시간 지연 | 3.2: AdminClient(메타데이터·오프셋만)로 클러스터 도달·브로커·컨트롤러·오프라인/복제 부족 파티션, 토픽 유입 속도·멈춤, 그룹 지연(메시지·추정 초)·정체·멤버 없음. 자체 운영 Kafka와 MSK(도달 가능할 때) 둘 다 | 브로커 JMX(요청 지연·ISR 축소율): 호스트 에이전트 JMX 수신으로 v1.x |
| Datadog Agent(호스트) | CPU·메모리·스왑·디스크·파일시스템·네트워크·부하·프로세스·TCP, 클라우드 메타데이터 태그, "Host not reporting" | 3.3: 호스트마다 OTel Collector(업스트림 contrib, 고정 버전) + Argos 설정·설치 스크립트 → Argos 서버 OTLP 수신, 서버가 계산하는 `host_agent_up`, 감시 프로세스 | Argos 전용 Collector 빌드(ocb), 파일 로그(nginx·Tomcat) 수신, Windows |
| 장애(Incident) | 모니터 알림에서 장애 선언, 담당 팀·응답자, 타임라인 | 3.4: 앱 없는 알림도 같은 규칙(붙이기·선언)으로, 받는 곳 = 그 알림이 실제로 간 채널·팀, 영향 대상(엔터티) 표시 | 장애 대상 엔터티로 권한 좁히기(팀 배정 외) |

## 2. 공통 계약

### 2.1 엔터티 (C-288에 더함)

| 종류 키 | 정체성(identity key) | 만드는 곳 | 관계 |
|---|---|---|---|
| `host` (기존) | 정규화 호스트 이름(`HostNames.normalize`). EC2는 별칭 `ec2:<instance-id>`를 반드시 등록 | Java 에이전트 Hello, 호스트 에이전트(3.3), AWS EC2 발견(3.1) | `runs_on` ← instance·kafka_broker |
| `kafka_cluster` (신규) | MSK: 클러스터 ARN(3.1 발견과 ARN을 적은 3.2 등록이 같다). ARN 없는 자체 운영 등록: `kafka-reg:<등록 uuid>`(영구, PM 변경 2026-12-14). 엔터티는 등록 때 만들어지므로 한 번도 응답하지 않은 클러스터도 `kafka_cluster_up` 0과 도달 불가 알림을 받는다. 클러스터 id를 알게 되면 그 엔터티에 별칭 `kafka:<cluster.id>`를 더하고 등록 엔터티를 계속 쓴다(같은 클러스터를 둘로 등록하면 별칭은 먼저 단 쪽에 남는다). 이름 = 등록 이름. 등록을 지우면 쓰기가 멈춘다(엔터티는 남는다) | 3.1(MSK), 3.2 | `member_of` ← kafka_broker·kafka_consumer_group |
| `kafka_broker` (신규) | `<클러스터 identity>/<broker id>` | 3.1(MSK), 3.2 | `member_of` → kafka_cluster, `runs_on` → host(브로커 호스트 이름이 host 엔터티로 풀릴 때) |
| `kafka_consumer_group` (신규) | `<클러스터 identity>/<group id>` | 3.1(MSK 지연 지표가 있는 그룹), 3.2 | `member_of` → kafka_cluster |

- 같은 대상이 두 경로로 들어와도 엔터티는 하나다: 생산자는 등록 전에 `EntityAliases.resolve`를 먼저 부른다(EC2: `ec2:<id>`, MSK: ARN, 자체 운영 Kafka: `kafka-reg:<등록 uuid>`와 별칭 `kafka:<id>`).
- 예약 태그 키(`MetricTags.RESERVED`)에 `kafka_cluster`·`kafka_broker`·`consumer_group`을 더한다(그 엔터티의 이름). 토픽은 시리즈 라벨 `topic`.
- 엔터티 태그(예약 아님): `cloud_provider`(aws), `cloud_region`, `availability_zone`, `aws_account`, `aws_instance_id`, `instance_type`, `os`(호스트 에이전트), `msk_cluster_arn`, `ec2_state`(EC2 상태, 보관되면 `archived`), `flow_watch`(흐름 감시 MSK 클러스터면 `true`, 템플릿 `msk_inflow_stopped`의 필터).
- 엔터티 이름(표시): EC2는 `Name` 태그 > 호스트 이름 > 인스턴스 id, Kafka 클러스터는 운영자가 붙인 이름 > MSK 클러스터 이름 > cluster.id.

### 2.2 지표 이름 (범용 메트릭 저장, C-290)

접두사는 수집 경로마다 하나: `host_`(호스트 에이전트), `aws_ec2_`·`aws_msk_`(CloudWatch·AWS API), `kafka_`(AdminClient). 백분율은 0~100. 카운터는 `MetricKind.COUNTER`(구간 증가량). 아래 이름은 템플릿·화면이 쓰는 계약이다. 더하는 것은 자유, 바꾸려면 PM.

- 단위 문자열은 범용 메트릭 저장의 규칙 `[A-Za-z0-9_%/.]{1,32}`을 따른다. 어긋나면 그 점은 조용히 버려진다(`INVALID_UNIT`). 개수는 `1`, 초는 `s`, 백분율은 `%`로 쓴다(`{message}` 같은 UCUM 주석 표기는 안 된다).

**호스트(`host` 엔터티, 3.3)**

| 이름 | 종류·단위 | 라벨 | 비고 |
|---|---|---|---|
| `host_agent_up` | gauge 1/0 | — | 서버 계산(3.3.4) |
| `host_cpu_utilization` | gauge % | — | 100 − idle |
| `host_cpu_state_percent` | gauge % | `state`(user·system·iowait·steal·irq·softirq·nice·idle) | |
| `host_cpu_count` | gauge | — | 논리 CPU |
| `host_load_1m`·`host_load_5m`·`host_load_15m` | gauge | — | |
| `host_load_5m_per_cpu` | gauge | — | 서버 계산(load_5m / cpu_count) |
| `host_memory_total_bytes`·`host_memory_used_bytes`·`host_memory_available_bytes` | gauge bytes | — | used = total − available |
| `host_memory_utilization` | gauge % | — | |
| `host_swap_used_bytes`·`host_swap_utilization` | gauge | — | |
| `host_filesystem_size_bytes`·`host_filesystem_used_bytes` | gauge bytes | `mountpoint`·`fs_device`·`fstype` | tmpfs·overlay 등 기본 제외 |
| `host_filesystem_utilization`·`host_filesystem_inodes_utilization` | gauge % | `mountpoint` | |
| `host_disk_read_bytes`·`host_disk_write_bytes`·`host_disk_read_ops`·`host_disk_write_ops` | counter | `disk_device` | |
| `host_disk_busy_percent` | gauge % | `disk_device` | io_time 증가 / 구간 |
| `host_network_receive_bytes`·`host_network_transmit_bytes` | counter bytes | `net_interface` | lo 제외 |
| `host_network_errors`·`host_network_dropped` | counter | `net_interface`·`direction` | |
| `host_tcp_connections` | gauge | `state` | |
| `host_processes` | gauge | `status` | running·sleeping·blocked·zombie |
| `host_process_count` | gauge | `process` | 감시 프로세스(3.3.3)만. 0이면 0을 보낸다 |
| `host_process_cpu_percent`·`host_process_memory_rss_bytes` | gauge | `process` | 같은 이름 프로세스 합 |
| `host_uptime_seconds` | gauge s | — | |

- 라벨 주(PM 확정 2026-12-13): `device`·`interface`는 NDM의 예약 엔터티 태그(`MetricTags.RESERVED`)라 시리즈 라벨이 될 수 없어, 파일시스템 `fs_device`, 디스크 `disk_device`, 네트워크 `net_interface`를 쓴다(템플릿 group-by도 같음).

**nginx(`host` 엔터티, 3.3.7)**: 라벨 `nginx` = 상태 페이지의 `host:port`(예 `127.0.0.1:8080`, 포트 생략은 80)

| 이름 | 종류·단위 | 비고 |
|---|---|---|
| `nginx_up` | gauge 1/0 | 서버 계산(3.3.7), nginx 점을 한 번이라도 보냈거나 설정에 있는 호스트만 |
| `nginx_connections_active`·`_reading`·`_writing`·`_waiting` | gauge | stub_status |
| `nginx_requests`·`nginx_connections_accepted`·`nginx_connections_handled` | counter | 구간 증가량 |
| `nginx_connections_dropped` | counter | 서버 계산: accepted 증가 − handled 증가(음수면 0) |

**EC2(`host` 엔터티, 3.1)**

| 이름 | 출처 | 비고 |
|---|---|---|
| `aws_ec2_running` | DescribeInstances, 1분 | running 1, 그 밖 0 (terminated는 24시간 뒤 보내지 않음) |
| `aws_ec2_status_check_failed`·`_system`·`_instance`·`_ebs` | DescribeInstanceStatus, 1분(무료) | impaired 1, ok 0, initializing·insufficient-data는 값 없음 |
| `aws_ec2_scheduled_events` | DescribeInstanceStatus | 대기 중 예약 이벤트 수(reboot·retirement·maintenance) |
| `aws_ec2_cpu_utilization` | CloudWatch Average 300초 | % |
| `aws_ec2_network_in_bytes`·`_out_bytes` | CloudWatch Sum ÷ 기간 | bytes/s |
| `aws_ec2_ebs_read_bytes`·`_write_bytes`·`_read_ops`·`_write_ops` | CloudWatch Sum ÷ 기간 | /s (Nitro) |
| `aws_ec2_cpu_credit_balance` | CloudWatch Minimum | t 계열만 |

**MSK(`kafka_cluster`·`kafka_broker`·`kafka_consumer_group`, 3.1)**

| 이름 | 엔터티 | 출처 |
|---|---|---|
| `aws_msk_cluster_active` | cluster | DescribeClusterV2 State(ACTIVE 1, 그 밖 0), 1분 |
| `aws_msk_active_controller_count`·`aws_msk_offline_partitions`·`aws_msk_global_partitions`·`aws_msk_global_topics` | cluster | `AWS/Kafka` Cluster Name |
| `aws_msk_messages_in_per_sec` | cluster(브로커 합, 서버 계산)·broker | `MessagesInPerSec` |
| `aws_msk_bytes_in_per_sec`·`aws_msk_bytes_out_per_sec` | broker | |
| `aws_msk_cpu_user_percent`·`aws_msk_cpu_system_percent` | broker | |
| `aws_msk_data_logs_disk_used_percent` | broker | `KafkaDataLogsDiskUsed` |
| `aws_msk_memory_used_bytes`·`aws_msk_memory_free_bytes`·`aws_msk_heap_after_gc_percent` | broker | |
| `aws_msk_under_replicated_partitions`·`aws_msk_under_min_isr_partitions`·`aws_msk_connection_count` | broker | |
| `aws_msk_consumer_max_offset_lag`·`aws_msk_consumer_sum_offset_lag` | consumer_group, 라벨 `topic` | DEFAULT 수준 지표 |
| `aws_msk_consumer_estimated_max_time_lag_seconds` | consumer_group, 라벨 `topic` | |

**Kafka AdminClient(`kafka_*` 엔터티, 3.2)**

| 이름 | 엔터티 | 비고 |
|---|---|---|
| `kafka_cluster_up` | cluster | 메타데이터 호출 성공 1, 실패 0 |
| `kafka_brokers`·`kafka_brokers_expected` | cluster | expected = 지난 24시간에 본 브로커 id 수(운영자 고정값 우선) |
| `kafka_controller_present` | cluster | |
| `kafka_partitions_offline`·`kafka_partitions_under_replicated`·`kafka_partitions_under_min_isr` | cluster | under_min_isr는 토픽 `min.insync.replicas`(1시간마다 읽음) |
| `kafka_topic_messages_in` | cluster, 라벨 `topic` | counter, 끝 오프셋 증가 합 |
| `kafka_topic_idle_seconds` | cluster, 라벨 `topic` | **흐름 감시 토픽만**(3.2.3): 끝 오프셋이 마지막으로 늘어난 뒤 지난 초(화면용) |
| `kafka_topic_inflow_stopped` | cluster, 라벨 `topic` | **흐름 감시 토픽만**: `kafka_topic_idle_seconds` ≥ 그 토픽의 허용 정지 초면 1, 아니면 0. 토픽마다 허용 정지 초가 달라도 템플릿 규칙 하나(≥ 1)로 본다(PM 결정 2026-12-14) |
| `kafka_broker_up` | broker | 기대 브로커 중 메타데이터에 있으면 1 |
| `kafka_consumer_lag` | group, 라벨 `topic` | 파티션별 max(0, end − committed) 합 |
| `kafka_consumer_lag_max` | group, 라벨 `topic` | 파티션 최대 |
| `kafka_consumer_lag_seconds` | group, 라벨 `topic` | 추정 시간 지연(3.2.2) |
| `kafka_consumer_messages_consumed` | group, 라벨 `topic` | counter, committed 증가 |
| `kafka_consumer_stalled` | group, 라벨 `topic` | 지연 > 0인데 committed가 정체 창(기본 5분) 동안 안 늘면 1 |
| `kafka_consumer_group_members` | group | |
| `kafka_consumer_inactive_with_lag` | group | 멤버 0(Empty·Dead)인데 지연 > 0이면 1 |

### 2.3 알림 템플릿 (범용 메트릭 모니터, C-292)

- 모두 `metric_query` 규칙 템플릿이다(`NetworkTemplates`와 같은 방식). 규칙 라벨 `infra=<key>`. 그 영역의 첫 대상이 등록되면 권장 목록에 뜨고, 운영자가 적용한다(자동 생성 안 함, F-S24와 같음).
- 아래 ★ 표시 템플릿은 옵션 `declare_incident = on_critical`이 기본이다(장애가 되는 끊김).
- 억제 기본값(V036 규칙과 같은 방식): `host_down` → 같은 `host`의 다른 host·nginx·ec2 알림(V049), `kafka_cluster_unreachable`·`msk_cluster_not_active` → 같은 `kafka_cluster`의 다른 kafka·msk 알림.

| 키 | 이름(en) | 지표·조건 | group-by | 창·지속 |
|---|---|---|---|---|
| `host_down` ★ | Host not reporting | `host_agent_up` avg < 1 (critical) | host | 1m·1m |
| `host_cpu` | Host CPU high | `host_cpu_utilization` ≥ 90 warn, ≥ 95 critical | host | 5m·10m |
| `host_memory` | Host memory high | `host_memory_utilization` ≥ 90 / 95 | host | 5m·10m |
| `host_disk_full` ★ | Disk almost full | `host_filesystem_utilization` ≥ 85 / 95 | host, mountpoint | 5m·5m |
| `host_inodes` | Inodes almost exhausted | `host_filesystem_inodes_utilization` ≥ 85 / 95 | host, mountpoint | 5m·5m |
| `host_swap` | Swap in use | `host_swap_utilization` ≥ 50 / 80 | host | 5m·10m |
| `host_load` | Load high | `host_load_5m_per_cpu` ≥ 2 / 4 | host | 5m·10m |
| `host_process_missing` ★ | Watched process not running | `host_process_count` < 1 (critical) | host, process | 1m·1m |
| `host_network_errors` | Network errors | `host_network_errors` sum > 0 warn | host, net_interface | 5m·5m |
| `nginx_down` ★ | nginx not responding | `nginx_up` max < 1 (critical) | host, nginx | 1m·1m |
| `nginx_dropped_connections` | nginx dropping connections | `nginx_connections_dropped` sum > 0 warn | host, nginx | 5m·5m |
| `ec2_status_check_failed` ★ | EC2 status check failed | `aws_ec2_status_check_failed` ≥ 1 (critical) | host | 2m·2m |
| `ec2_not_running` | EC2 instance not running | `aws_ec2_running` < 1 (warn) | host | 2m·2m |
| `ec2_scheduled_event` | EC2 scheduled event | `aws_ec2_scheduled_events` ≥ 1 (warn) | host | 5m·0 |
| `ec2_cpu` | EC2 CPU high | `aws_ec2_cpu_utilization` ≥ 90 / 95 | host | 15m·15m |
| `ec2_cpu_credit` | EC2 CPU credits low | `aws_ec2_cpu_credit_balance` ≤ 20 / 5 | host | 15m·15m |
| `kafka_cluster_unreachable` ★ | Kafka cluster unreachable | `kafka_cluster_up` avg < 1 (critical) | kafka_cluster | 2m·2m |
| `kafka_broker_down` ★ | Kafka broker down | `kafka_broker_up` < 1 (critical) | kafka_cluster, kafka_broker | 2m·1m |
| `kafka_no_controller` ★ | Kafka has no controller | `kafka_controller_present` < 1 (critical) | kafka_cluster | 1m·1m |
| `kafka_offline_partitions` ★ | Kafka offline partitions | `kafka_partitions_offline` ≥ 1 (critical) | kafka_cluster | 1m·1m |
| `kafka_under_replicated` | Kafka under-replicated partitions | `kafka_partitions_under_replicated` ≥ 1 (warn) | kafka_cluster | 5m·10m |
| `kafka_under_min_isr` ★ | Kafka partitions under min ISR | `kafka_partitions_under_min_isr` ≥ 1 (critical) | kafka_cluster | 2m·2m |
| `kafka_consumer_lag` | Consumer lag high | `kafka_consumer_lag_seconds` max ≥ 300 / 900 | kafka_cluster, consumer_group, topic | 5m·5m |
| `kafka_consumer_stalled` ★ | Consumer stalled | `kafka_consumer_stalled` max ≥ 1 (critical) | kafka_cluster, consumer_group, topic | 1m·2m |
| `kafka_consumer_no_members` ★ | Consumer group stopped with lag | `kafka_consumer_inactive_with_lag` ≥ 1 (critical) | kafka_cluster, consumer_group | 2m·3m |
| `kafka_topic_inflow_stopped` ★ | Topic inflow stopped | `kafka_topic_inflow_stopped` max ≥ 1 (critical): 감시 토픽이 그 토픽의 허용 정지 초 이상 멈춤 | kafka_cluster, topic | 1m·0 |
| `msk_cluster_not_active` ★ | MSK cluster not active | `aws_msk_cluster_active` < 1 (critical) | kafka_cluster | 2m·2m |
| `msk_no_active_controller` ★ | MSK has no active controller | `aws_msk_active_controller_count` sum < 1 (critical) | kafka_cluster | 5m·5m |
| `msk_offline_partitions` ★ | MSK offline partitions | `aws_msk_offline_partitions` ≥ 1 (critical) | kafka_cluster | 5m·5m |
| `msk_under_replicated` | MSK under-replicated partitions | `aws_msk_under_replicated_partitions` sum ≥ 1 (warn) | kafka_cluster | 10m·10m |
| `msk_under_min_isr` ★ | MSK partitions under min ISR | `aws_msk_under_min_isr_partitions` sum ≥ 1 (critical) | kafka_cluster | 5m·5m |
| `msk_disk_used` | MSK broker disk high | `aws_msk_data_logs_disk_used_percent` ≥ 80 / 90 | kafka_cluster, kafka_broker | 10m·10m |
| `msk_cpu` | MSK broker CPU high | `aws_msk_cpu_user_percent` ≥ 60 / 80 (AWS 권장 60% 이하) | kafka_cluster, kafka_broker | 15m·15m |
| `msk_consumer_lag` | MSK consumer lag high | `aws_msk_consumer_estimated_max_time_lag_seconds` ≥ 300 / 900 | kafka_cluster, consumer_group, topic | 10m·10m |
| `msk_inflow_stopped` ★ | MSK inflow stopped | `aws_msk_messages_in_per_sec` (cluster) ≤ 0 (critical), 흐름 감시 클러스터만(3.1.4) | kafka_cluster | 10m·10m |

## 3. 수집 경로별 설계

### 3.1 AWS 계정 통합: EC2·MSK (C-334)

1. **등록 단위는 AWS 계정 연결**(`aws_accounts`, PG V047): 이름, 인증(`instance_role`(서버의 기본 자격 증명 체인) | `access_key`(키 id + 비밀 키, `SecretField` 새 용도 `AWS_ACCOUNT_SECRET_KEY`) | 앞 둘 + `role_arn`·`external_id`로 STS AssumeRole), 리전 목록(최대 10), 켤 서비스(`ec2`, `msk`), EC2 발견 태그 필터(키=값 목록, 모두 일치), 태그 매핑(`env`·`team`·이름으로 쓸 EC2 태그 키), MSK 흐름 감시 클러스터 이름 목록, 주기(EC2 상태 60초, CloudWatch 300초 기본·60~3600), 켜기/끄기. 기존 DB 대상별 CloudWatch 설정(V042)은 그대로 둔다.
2. **AWS 호출은 읽기 전용 목록만**: `ec2:DescribeInstances`, `ec2:DescribeInstanceStatus`, `kafka:ListClustersV2`, `kafka:DescribeClusterV2`, `kafka:ListNodes`, `cloudwatch:GetMetricData`, `cloudwatch:ListMetrics`, `sts:GetCallerIdentity`, (`sts:AssumeRole`). 설치 안내에 IAM 정책 JSON을 둔다. 다른 호출을 ArchUnit으로 막는다(기존 `io.argos.server.integrations.embedded.aws`만 SDK 사용 규칙을 따른다).
3. **EC2**: 리전마다 발견 1분(DescribeInstances 페이지, 태그 필터). 엔터티는 2.1의 별칭 규칙. 상태 검사·예약 이벤트는 `DescribeInstanceStatus`(IncludeAllInstances) 1분: CloudWatch 비용 없이 장애 신호를 얻는다. CloudWatch는 5분, 인스턴스당 지표 7개 + t 계열만 CPU credit 1개(2.2 EC2 표). terminated 인스턴스는 24시간 뒤 엔터티 상태를 archived로.
4. **MSK**: `ListClustersV2`(PROVISIONED만, Serverless는 "지원 안 함" 표시) → 클러스터·브로커(`ListNodes`) 엔터티. CloudWatch는 클러스터 지표 + 브로커 지표(브로커당 12개) + 컨슈머 지연(`ListMetrics`로 그룹·토픽 쌍을 찾고, 그룹당 토픽 최대 50, 클러스터당 그룹 최대 200). **흐름 감시 클러스터**(설정 목록)는 클러스터 합 `aws_msk_messages_in_per_sec`를 서버가 계산해 쓴다.
5. **비용 가드**: CloudWatch 요청 지표 수 × 주기로 월 비용 추정(USD 0.01 / 1,000 지표, 공개 단가 상수, 화면 표시)을 계산하고, 계정당 상한(기본 월 USD 50 상당)을 넘는 설정은 저장을 거부한다(`cost_limit`). 실제 요청 수는 자기 메트릭 `argos_aws_cloudwatch_metrics_requested_total`. 상한은 저장 때와 실행 중 모두 지킨다.
   - **저장 때**: 켜진 연결의 추정은 실행기가 같은 리전·서비스·EC2 태그 필터로 이미 찾은 인벤토리로 낸다. 실행기가 그 전부를 알지 못하면(새 연결, 새로 켠 리전·서비스, 바뀐 필터) 연결 시험과 같은 발견(STS·EC2·MSK·`ListMetrics`, 리전당 클러스터 200개까지)을 요청 안에서 돌려(설정의 요청 타임아웃) 추정하고, 상한을 넘으면 422 `cost_limit`로 거부한다. 그 발견이 실패하면 저장은 하되 실행기가 자기 발견을 상한에 비춰 보기 전까지 과금되는 호출(CloudWatch `GetMetricData`)을 하지 않는다(비용 상태 `pending`). 추정을 올리지도 상한을 내리지도 않는 저장(이름·태그 키 변경, 범위 축소)은 실행 중 상한을 넘은 연결이라도 받는다(실행기가 줄이므로).
   - **실행 중**: 발견(상태 주기)마다, 그리고 CloudWatch 폴마다 그 계정의 모든 리전이 찾은 것으로 월 추정을 다시 낸다. 상한을 넘으면 무료 호출(`DescribeInstances`·`DescribeInstanceStatus`·`ListClustersV2`·`ListNodes`)은 그대로 두고 CloudWatch 요청만 상한 안에 들도록 줄인다: 폴당 요청 수 = ⌊상한 ÷ (30일 폴 수 × USD 0.00001)⌋. 남기는 순서는 결정적이다. ① 장애를 선언하는 템플릿의 계열(`aws_msk_active_controller_count`·`aws_msk_offline_partitions`·`aws_msk_under_min_isr_partitions`, 흐름 감시 클러스터 브로커의 `aws_msk_messages_in_per_sec`), ② 다른 권장 템플릿의 계열(`aws_ec2_cpu_utilization`·`aws_ec2_cpu_credit_balance`·`aws_msk_under_replicated_partitions`·`aws_msk_data_logs_disk_used_percent`·`aws_msk_cpu_user_percent`·`aws_msk_consumer_estimated_max_time_lag_seconds`), ③ 나머지. 같은 층 안에서는 리전, 대상 키(`ec2/<인스턴스 id>`, `msk/<ARN>`, `msk/<ARN>/b/<브로커 id 6자리>`, `msk/<ARN>/g/<그룹>/<토픽>`) 문자열 순, 대상 안에서는 2.2의 지표 순. 흐름 감시 클러스터의 유입 합계는 그 클러스터의 모든 브로커 유입을 요청할 때만 쓴다(일부 합은 유입 감소로 보이므로). EC2 상태 검사(`aws_ec2_status_check_failed`)·`aws_ec2_running`·`aws_msk_cluster_active`는 무료 호출에서 나오므로 줄지 않는다.
   - **표시**: 계정 API의 `cost`(`status` = `pending`·`ok`·`cost_limited`, 전체 추정 `estimate_usd`, 요청분 추정 `requested_usd`, 상한 `limit_usd`, 폴당 전체·요청·제외 지표 수, 지표를 하나 이상 잃은 대상 수 `dropped_targets`, 계산 시각), 줄이는 동안 `cloudwatch` 항목 `warning`·`aws_cost_limit`(세부에 추정·상한·요청 수), 자기 메트릭 `argos_aws_cost_limited{account}`(1 = 줄이는 중), 줄이기 시작·제외 수 변경·해제마다 WARN 1줄(계정 id·추정·상한·수만, 비밀값 없음).
6. 실패 처리: 기존 `AwsFailure`·`AwsReasons`·백오프를 그대로. 권한 부족은 서비스·리전별 "수집 불가(이유·필요 권한)"로 보인다. 자격 증명·비밀 키는 화면·로그·진단 번들에 평문 0.
7. **구현 메모**(INFRA-AWS, 2026-12-13): (1) 발견과 상태 검사는 같은 상태 주기로 돈다. `DescribeClusterV2`는 허용 목록에만 있고 부르지 않는다(`ListClustersV2`가 상태·버전·브로커 유형·수·스토리지를 준다). (2) 인스턴스·클러스터 사실은 서버 메모리에만 있고 재기동 뒤 한 주기 안에 다시 채운다(목록·상세 API가 그동안 비어 있을 수 있다). (3) 엔터티 모델에 상태가 없어 "archived"는 호스트 태그 `ec2_state=archived` + 지표 중지로 표현한다. (4) EC2 CloudWatch 지표는 2.2의 이름대로 인스턴스당 7개 + t 계열 CPU 크레딧 1개(3항의 9개는 2.2 이름과 맞지 않아 2.2를 따름). (5) EC2 호스트 정체성은 사설 DNS 이름(소문자, 끝 점 없음, 없으면 `ec2:<id>`), `ec2:<id>`로 이미 있는 호스트는 그 정체성을 쓴다. 팀 태그는 처음 본 호스트이고 팀이 없을 때만 배정한다. (6) 비용 가드는 5항(저장 때 발견, 실행 중 줄이기, 2026-12-14 PM 결정). 계정 상한 기본 USD 50, 1~10,000. `ListMetrics` 검색(클러스터마다 15분에 1번)은 무료 API 요청 범위라 추정에 넣지 않는다. (7) 켜기·끄기는 새 설정 키 없이 CloudWatch 수집과 같은 `argos.integrations.enabled`·`argos.integrations.cloudwatch.enabled`, 시험 엔드포인트 `argos.testing.aws-endpoint`도 같이 쓴다. (8) 거부된 호출은 항목마다 실패한 IAM 동작(`permission`)을 주고, 힌트는 그 동작과 이 연결의 정책을 이름 짓는다. 설치 안내의 IAM 정책은 `docs/install/compose.md` 16장 "AWS accounts".

### 3.2 Kafka 통합: 자체 운영 Kafka와 MSK (C-335)

1. **등록**(`kafka_clusters`, PG V048): 이름, env, 팀, bootstrap 서버 목록, 보안(`PLAINTEXT` | `SSL`(CA PEM 선택, 기존 `CaBundle`) | `SASL_SSL`·`SASL_PLAINTEXT` + `SCRAM-SHA-512`·`SCRAM-SHA-256`·`PLAIN`(사용자 이름 + 비밀번호 `SecretField` 새 용도 `KAFKA_PASSWORD`) | `AWS_MSK_IAM`(PM 변경 2026-12-13: AWS 계정 연결을 참조하지 않는다. 서버의 기본 자격 증명 체인(인스턴스 역할·환경 변수·프로필)을 쓰고, 선택 `aws_role_arn`이 있으면 그 역할을 STS AssumeRole(세션 이름 `argos-monitor`, STS 리전 = ARN의 리전)로 맡는다. 역할 ARN은 `kafka_clusters`에 저장, 비밀 없음. SSO 프로필은 쓰지 않는다)), MSK 클러스터 ARN(선택, 있으면 클러스터 엔터티 식별자·AWS 리전), 주기(기본 30초, 15~300), 컨슈머 그룹·토픽 포함/제외 정규식, 흐름 감시 토픽(이름 또는 정규식 + 허용 정지 초, 기본 600), 정체 창(기본 300초), 기대 브로커 수(선택).
2. **클라이언트**: `kafka-clients`(Apache-2.0) **AdminClient만**. `KafkaConsumer`·`KafkaProducer`를 만들지 않는다(레코드 내용을 읽지 않는다, SEC-140, ArchUnit). 주기마다: `describeCluster`(브로커·컨트롤러·cluster.id) → `describeTopics`(파티션 리더·ISR·복제) → `listOffsets(latest)` → `listConsumerGroups` → `listConsumerGroupOffsets`(그룹 단위, 동시 4) → `describeConsumerGroups`(멤버·상태). 요청 타임아웃 10초, 실패는 백오프, 대상당 동시 실행 1. 상한: 토픽 2,000·그룹 500·파티션 50,000(넘으면 "상한 초과"와 함께 앞부분만).
3. **추정 시간 지연**: 파티션마다 (시각, 끝 오프셋) 링 버퍼(최근 60점)를 두고, committed 오프셋이 끝 오프셋이었던 시각을 선형 보간해 `now − 그 시각`(Datadog `estimated_consumer_lag`와 같은 방법). 버퍼보다 오래된 지연은 "버퍼 시작 이전"으로 하한값 표시.
4. **흐름 감시**: 감시 토픽만 `kafka_topic_idle_seconds`와 `kafka_topic_inflow_stopped`를 쓴다(조용한 토픽의 오탐 방지). 템플릿은 토픽마다 다른 허용 정지 초를 반영한 `kafka_topic_inflow_stopped`(≥ 1)를 본다. 서버 재기동 직후에는 첫 관측부터 센다.
   - (구현 결정, C-335) 정체(`kafka_consumer_stalled`)는 멤버가 있는 그룹에서만 센다. 멤버 0인 그룹은 `kafka_consumer_inactive_with_lag`만 1이 되어 한 장애에 알림이 둘 생기지 않는다. 정체 창은 15~300초 주기와 무관하게 마지막 committed 변화 시각부터 센다.
   - (구현 결정) bootstrap 서버나 MSK ARN을 바꾸거나 응답한 cluster.id가 달라지면 끝 오프셋 링·진행·흐름·기대 브로커 기억을 모두 버린다(다른 클러스터의 값을 섞지 않는다). 기대 브로커(24시간에 본 id와 마지막 본 시각)는 `kafka_clusters.seen_brokers`에도 두어 서버 재기동 뒤에도 이어진다. 엔터티는 등록 정체성(2.1)이라 그대로이고, 새 cluster.id의 별칭 `kafka:<id>`가 더해진다.
   - (PM 결정 2026-12-14) 클러스터 엔터티는 등록(생성·수정) 때 팀 배정과 함께 만든다(2.1 정체성). 한 번도 응답하지 않은 클러스터도 실패한 주기마다 `kafka_cluster_up` 0을 쓰므로 `kafka_cluster_unreachable`이 울린다. 등록을 지우면 실행기 슬롯이 사라져 더 쓰지 않는다. 이전 개발 DB에 `kafka:<cluster.id>` 정체성의 엔터티가 있으면 그 엔터티는 남고(별칭 추가는 거부되어 건너뜀) 마이그레이션은 두지 않는다.
   - (구현 결정) `org.apache.kafka`·`software.amazon.msk` 로거는 WARN(`application.yml`): 클라이언트의 설정 덤프·연결 로그가 서버 로그를 채우지 않게 한다. 클라이언트 설정의 `sasl.jaas.config`는 Kafka의 비밀번호 형식이라 어느 수준에서도 값이 찍히지 않는다.
5. 엔터티는 2.1. 브로커 호스트 이름이 host 엔터티로 풀리면 `runs_on`(브로커 호스트의 호스트 에이전트 지표로 이어짐).
6. 의존성: `org.apache.kafka:kafka-clients`(이미 샘플 앱 잠금에 있는 4.2.2), `software.amazon.msk:aws-msk-iam-auth`(Apache-2.0). 비Apache 전이 의존성(zstd-jni BSD 등)은 THIRD-PARTY-NOTICES에.

### 3.3 호스트 에이전트: Rocky Linux·EC2 (C-336)

1. **기술**: C-302의 기울기대로 **OpenTelemetry Collector**. v1은 업스트림 `otelcol-contrib` 공식 릴리스(Apache-2.0, 고정 버전·SHA-256)를 그대로 쓰고, Argos가 설정·설치 스크립트·서버 수신을 제공한다. Argos 전용 빌드(ocb, 필요한 구성요소만)는 v1.x.
   - 쓰는 구성요소: `hostmetrics` 수신기(cpu·load·memory·paging·filesystem·disk·network·processes·process(감시 이름만)·system), `resourcedetection`(system, ec2(IMDSv2)), `memory_limiter`, `batch`, `filter`, `otlp` 내보내기(gzip, TLS, 헤더 `authorization: Bearer <호스트 토큰>`).
2. **서버 수신**: 수집 포트(9100) gRPC에 OTLP `MetricsService/Export`를 더한다. OTLP proto 파일(opentelemetry-proto, Apache-2.0)은 출처 표기와 함께 `server` 안에 들여와 생성한다(외부 생성 jar의 protobuf 버전 문제 회피). 인증은 **호스트 토큰**(앱 토큰과 분리, `argos_h_` 접두, SHA-256 해시만 저장, 만료·폐기는 앱 토큰과 같은 규칙, 관리자 발급). 수신 상한: 압축 해제 후 요청 4 MiB(수집 포트 공통 `argos.collector.max-message-bytes`), 호스트당 초당 요청 5, 데이터 포인트 요청당 20,000, 호스트 토큰당 호스트 1,000.
3. **변환**: OTel 의미 규약 이름 → 2.2 `host_*`. 리소스 속성 `host.name` → host 엔터티(정규화), `host.id`(EC2 인스턴스 id)·`cloud.*` → 별칭·태그. **`process.command_line`·`process.command_args`·`process.owner`·`process.pid`는 저장하지 않는다**(SEC-143): 프로세스는 감시 목록의 이름(실행 파일 이름 정규식)으로만 합쳐 `process` 라벨이 된다. 비율(0~1)은 ×100.
4. **`host_agent_up`**: 호스트 에이전트로 한 번이라도 보고한 호스트(PG `host_agents`, V049: 엔터티, 처음·마지막 보고, 에이전트 버전, os, 상태 `active`·`retired`)마다 서버가 15초마다 계산해 쓴다(마지막 보고 후 60초 이내 1, 아니면 0). 운영자가 `retired`로 바꾸면 더 쓰지 않는다(폐기한 서버가 영원히 다운으로 남지 않게). 그룹이 사라지는 no-data 의존 대신 이 값으로 다운을 판정한다(24시간 뒤 `target_gone` 해제 문제 회피).
5. **설치**: `deploy/host-agent/`
   - `install.sh`(POSIX sh, Rocky 8·9, Amazon Linux 2023): `--server host:9100 --token-file <f> [--ca-file <pem>] [--package <rpm|tar.gz> | --download] [--process <regex>]... [--env <env>] [--uninstall]`. RPM 설치(또는 tar), `/etc/argos-host-agent/config.yaml`(0640), 토큰 `/etc/argos-host-agent/token`(0600, 설정은 `${file:...}`가 아닌 환경 파일로 읽음), systemd 유닛 `argos-host-agent.service`(업스트림 바이너리를 우리 설정으로 실행, `MemoryMax=256M`, 재시작 always). `--download`는 고정 URL·SHA-256만, 기본은 `--package`(사내 번들·폐쇄망).
   - 설정 생성기: 서버 API `GET /api/v1/admin/host-agents/config`(관리자, 토큰 없이 설정 본문만)와 같은 템플릿 파일 `deploy/host-agent/config.yaml.tmpl`.
6. **Java 에이전트와의 관계**: 같은 머신의 Java 에이전트 인스턴스는 기존처럼 `runs_on` host. Java 에이전트 Hello의 host 등록도 별칭을 먼저 푼다(EC2 사용자 지정 호스트 이름 문제).
7. **nginx(같은 호스트 에이전트)**: `install.sh --nginx-status-url <url>`(반복 가능, 최대 8, 기본 없음)과 설정 생성기 같은 옵션이 `nginx` 수신기(stub_status)를 켠다. URL은 `http://127.0.0.1`·`http://localhost`·`http://[::1]`만(원격 nginx·https 거부, 질의 문자열 없음). 지표는 호스트 엔터티의 `nginx_*`(2.2), 라벨 `nginx` = `host:port`. 리소스 속성 `argos.nginx.watch`(설정된 라벨 목록)로 서버가 감시 대상을 알고, `nginx_up`은 `host_agent_up`과 같이 15초마다 쓴다: 마지막 nginx 점 후 60초 이내 1, 아니면 0. 설정됐는데 점을 한 번도 보내지 않은 끝점은 첫 수집 20초 뒤부터 0, 설정에서 빠진 끝점은 잊는다. 호스트 자체가 다운이면 `nginx_up`은 쓰지 않는다(`host_down`이 대표, 억제 규칙). nginx 접근·오류 로그 수집은 범위 밖(제안).
8. **구현 메모(INFRA-HOST, 2026-12-13)**
   - 업스트림 고정: otelcol-contrib **0.166.0**(RPM·tar.gz amd64·arm64 SHA-256은 `install.sh` 상수, 시험 이미지는 다이제스트 고정). 내보내기 유형 이름은 `otlp_grpc`.
   - 수신 상한 실제값: 압축 해제 후 요청 크기는 수집 포트 공통 `argos.collector.max-message-bytes`(기본 4 MiB)를 따른다(PM 확정 2026-12-13: 호스트 지표 배치는 이보다 훨씬 작다). 호스트당 초당 5는 **10초 창 평균(창당 50)**: 한 호스트 에이전트의 파이프라인(시스템·프로세스·nginx 최대 10)이 같은 15초 수집 시각에 몰려 보내므로 1초 창이면 정상 보고가 거부된다.
   - 감시 프로세스: 정규식에 `$$`·`${` 금지(수집기가 환경 변수로 펼침), 1~256자. 다른 사용자 프로세스의 `/proc/<pid>/exe`를 읽으려고 `--process`가 있을 때만 유닛에 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`(ambient·bounding)를 준다. 그 밖에는 능력 0, `NoNewPrivileges`, `ProtectSystem=full`.
   - 호스트 env: 앱 인스턴스가 없는 호스트는 호스트 에이전트가 보낸 env(`--env`)를 쓴다. 인스턴스가 있으면 기존처럼 인스턴스들의 단일 env(EntityCatalog 통합 태그).
   - 별칭: EC2 통합(AWS 갈래)과 호스트 에이전트 중 먼저 온 쪽이 엔터티를 만들고, 나중 쪽은 `ec2:<host.id>` 별칭으로 같은 엔터티를 찾는다. EC2가 먼저 만든 엔터티는 이름(Name 태그)을 유지하고 호스트 이름은 그 엔터티로 풀린다.

### 3.4 앱 없는 알림의 장애 연결 (C-337)

1. **대상**: 앱이 없는 알림 전이(`metric_query` 규칙과 앱 없는 서버 규칙. Argos 자기 규칙 `argos_*`는 제외).
2. **붙이기·선언**: 새 FIRING은 같은 규칙의 알림이 붙어 있는 열린 장애에 붙는다(브로커 3대가 같은 규칙으로 다운 → 장애 1건). 없고 규칙이 `declare_incident = on_critical`이고 critical이면 선언한다(SEV2, source `auto`). 제목은 `규칙 이름: 그룹`(예: `Kafka broker down: kafka_cluster=orders-msk, kafka_broker=2`, 128자 상한).
3. **받는 곳(담당자)**: 엔진이 그 FIRING을 실제로 보낸 채널과 팀(규칙 채널 + 라우팅 정책 + 그룹 엔터티의 `team` 태그 팀)을 `AlertTransition`에 실어 넘기고, 선언된 장애의 채널(`incident_channels`)·팀(`incident_teams`, PG V046)이 된다. 장애 알림(`IncidentNotifier`)은 장애 팀의 알림 설정(C-284 (5))을 앱 소유 팀과 같은 방식으로 쓴다. 영향 엔터티를 맡은 팀(직접 배정 또는 그 위에서 도는 앱의 팀)은 알림 설정이 그 심각도를 받지 않아도 장애 팀에 든다(구현 메모: 장애를 볼 수 있어야 하므로, 팀 최대 20).
4. **보이는 사람**: 앱 없는 장애는 관리자, 모든 앱을 보는 사용자, 그 장애 팀의 구성원.
5. **영향 대상 표시**: 붙은 알림의 그룹 라벨(host·kafka_cluster·consumer_group 등)과 풀린 엔터티 id를 장애 타임라인 행(`alert_attached`·`declared`)과 장애 상세 API `affected_entities`에 둔다(화면은 엔터티 링크).

## 4. API와 화면

| 경로 | 주인 | 내용 |
|---|---|---|
| `GET/POST /api/v1/admin/aws-accounts`, `GET/PUT/DELETE /api/v1/admin/aws-accounts/{id}`, `POST /api/v1/admin/aws-accounts/test`, `POST .../{id}/test` | AWS | 관리자, 비밀 키는 쓰기 전용(마스킹 응답), 비용 추정 포함 |
| `GET /api/v1/aws/ec2/instances?account&region&state`, `GET /api/v1/aws/ec2/instances/{entityId}` | AWS | 인벤토리 사실(유형·AZ·상태·상태 검사·예약 이벤트·태그) |
| `GET /api/v1/aws/msk/clusters/{entityId}` | AWS | MSK 사실(상태·버전·브로커 유형·수·스토리지) |
| `GET/POST /api/v1/admin/kafka-clusters`, `GET/PUT/DELETE .../{id}`, `POST .../test`, `POST .../{id}/test` | KAFKA | 관리자 |
| `GET /api/v1/kafka/clusters`, `GET /api/v1/kafka/clusters/{entityId}`(브로커·토픽(유입·파티션 상태)·그룹 요약), `GET /api/v1/kafka/clusters/{entityId}/groups/{groupEntityId}`(토픽별 지연·정체·멤버) | KAFKA | MSK(CloudWatch만인 클러스터 포함) 목록도 여기. 출처 열 `sources`(admin_client·cloudwatch) |
| `GET /api/v1/hosts`(검색·태그 필터·정렬, 핵심 지표 최신값, 출처 `host_agent`·`ec2`·`java_agent`), `GET /api/v1/hosts/{entityId}`(사실·관계·프로세스·파일시스템) | HOST | |
| `GET/POST /api/v1/admin/host-agents/tokens`, `DELETE .../{id}`, `GET /api/v1/admin/host-agents`(보고 상태·버전), `PUT /api/v1/admin/host-agents/{entityId}`(retire), `GET /api/v1/admin/host-agents/config` | HOST | 관리자 |

- 화면(인프라 영역, UI 갈래): `hosts`(호스트 목록: 상태·CPU·메모리·디스크 최댓값·출처·태그 필터), `hosts/:entityId`(차트·파일시스템·프로세스·EC2 사실·실행 중 인스턴스·열린 알림), `kafka`(클러스터 목록), `kafka/:entityId`(브로커·토픽 유입·컨슈머 그룹 지연 표), `kafka/:entityId/groups/:groupEntityId`. 관리: `admin/integrations` 안에 AWS 계정·Kafka 클러스터·호스트 에이전트(토큰·설치 안내·보고 상태) 탭. 장애 상세의 영향 대상.

## 5. 보안·개인정보 (06에 더함)

| ID | 요구 |
|---|---|
| SEC-140 | Kafka 수집은 AdminClient의 메타데이터·오프셋·그룹 조회만 한다. 레코드를 읽거나 쓰는 클라이언트를 만들지 않고, 오프셋을 바꾸는 호출(`alterConsumerGroupOffsets`·`deleteRecords` 등)을 쓰지 않는다(ArchUnit + 단위 시험) |
| SEC-141 | AWS 호출은 3.1.2의 읽기 전용 목록만(ArchUnit). 비밀 키·Kafka 비밀번호는 `SecretField` 봉투, 응답·로그·진단 번들·감사 기록에 평문 0 |
| SEC-142 | OTLP 수신은 호스트 토큰 없이 거부(UNAUTHENTICATED), 앱 토큰으로도 거부. 크기·속도 상한(3.3.2)을 압축 해제 전후로 지킨다(gzip 폭탄) |
| SEC-143 | 프로세스 명령줄·인자·소유자·pid를 저장·로그하지 않는다(시드 센티널 grep 0) |
| SEC-144 | 앱 없는 장애는 3.4.4의 사람에게만 보인다(목록·상세·타임라인·WS) |

데이터 분류표(02)에 더할 것: EC2 태그(운영자 매핑 키만 엔터티 태그로, 나머지는 저장 안 함), 호스트 이름, 파일시스템 마운트 경로, 네트워크 인터페이스 이름, 감시 프로세스 이름, Kafka 토픽·그룹 이름(업무 이름일 수 있음, 마스킹 안 함, 관리자 제외 규칙으로 뺄 수 있음).

## 6. 용량

- 호스트 100대 × 시리즈 약 120(파일시스템 8·디스크 4·인터페이스 4 기준) = 1.2만 시리즈, 15초 주기 → 초당 약 800점. 기존 `metric_point` 적재 여유 안.
- Kafka 클러스터 3 × (토픽 300 + 그룹 100 × 토픽 3 × 6지표) ≈ 6,300 시리즈, 30초.
- 엔터티당 시리즈 상한(2,000)은 호스트·클러스터에 충분하다. 그룹 엔터티로 나눈 이유가 이것이다.

## 7. 갈래·번호

| 갈래 | 범위 | PG | 시험 ID |
|---|---|---|---|
| INFRA-AWS | 3.1 + 3.4 | V046(장애 팀·채널·영향 대상), V047(AWS 계정) | T-SV-600~609(장애), T-SV-640~669 |
| INFRA-KAFKA | 3.2 | V048 | T-SV-610~639 |
| INFRA-HOST | 3.3 | V049 | T-SV-670~699 |
| INFRA-UI | 4장 화면 | — | T-UI-600~649, T-E2E-infra-* |

- 쓰지 않은 번호는 PM이 통합 때 다시 매긴다. ClickHouse 마이그레이션은 필요 없다(`metric_point` 재사용).
- PM이 먼저 둔 것: PG V045(엔터티 종류 3개), `EntityKind` 3종, `MetricTags.RESERVED` 3개와 그 값(카탈로그가 계산: 클러스터 이름·브로커 id·그룹 id, 브로커·그룹은 클러스터 태그·env 상속), 엔터티 가시성(호스트·클러스터는 배정 팀, 브로커·그룹은 클러스터를 따름), 템플릿 틀 `InfraTemplateParts.one`과 갈래별 빈 클래스 `HostTemplates`·`AwsTemplates`·`KafkaTemplates`(카탈로그에 연결됨). 템플릿 본문은 갈래가 채운다.

## 8. 가정과 미결

1. (가정) Argos 서버에서 EC2 호스트(9100 수신)·MSK 브로커(AdminClient)까지 네트워크가 열려 있다. MSK 브로커에 닿지 않으면 CloudWatch 경로만으로 MSK를 본다(토픽별 흐름 멈춤은 클러스터 합으로만).
2. (가정) 사내 MSK 인증 방식은 모른다: IAM·SCRAM·TLS·평문을 다 받는다.
3. (미결) 사내 호스트·클러스터 수. 6장은 가정치.
4. (뒤로) 브로커 JMX(요청 지연·ISR 축소율·네트워크 처리기 유휴율), nginx·파일 로그, Windows 호스트, Argos 전용 Collector 빌드, CloudWatch Metric Streams.
