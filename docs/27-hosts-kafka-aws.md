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
- 엔터티 태그(예약 아님): `cloud_provider`(aws), `cloud_region`, `availability_zone`, `aws_account`, `aws_instance_id`, `ec2_instance_id`(호스트 에이전트 호스트가 보고한 인스턴스 id의 별칭을 다른 엔터티가 가졌을 때, C-339 (2)), `instance_type`, `os`(호스트 에이전트, 배포판 이름·버전), `msk_cluster_arn`, `ec2_state`(EC2 상태, 보관되면 `archived`), `flow_watch`(흐름 감시 MSK 클러스터면 `true`, 템플릿 `msk_inflow_stopped`의 필터).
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
| `host_http_check_up` | gauge 1/0 | `check` | 로컬 HTTP 검사(3.3.12): 마지막 응답 상태 100~399면 1, 4xx·5xx·응답 없음 0 |
| `host_http_check_status` | gauge | `check` | 마지막 응답 상태 코드, 연결 오류·시간 초과는 0 |
| `host_http_check_duration_ms` | gauge ms | `check` | 요청 소요 |
| `host_agent_queue_size`·`host_agent_queue_capacity` | gauge | `exporter`·`signal` | 에이전트 자기 상태(3.3.12): 보내기 대기열 크기·용량(로그 디스크 대기열은 바이트) |
| `host_agent_queue_percent` | gauge % | `exporter`·`signal` | 서버 계산 size / capacity × 100 |
| `host_agent_send_failed`·`host_agent_refused` | counter | `signal` | 에이전트가 보내기를 포기한 항목, 수신기가 거절한 항목(구간 증가량, 내보내기·오류 종류 합) |
| `host_agent_memory_bytes`·`host_agent_uptime_seconds` | gauge | — | 수집기 RSS, 기동 후 초 |
| `custom_<이름>` | gauge·counter | 앱이 보낸 속성(≤ 10) + `service_name` | 로컬 사용자 지표(3.3.12): 호스트당 1,000 시리즈 |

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
- 억제 기본값(V036 규칙과 같은 방식): `host_down` → 같은 `host`의 다른 host·nginx·ec2 알림(V049, V051 `nginx_5xx_rate`, V053 `http_check_down`·`host_agent_log_queue_filling`·`host_agent_send_failing`), `kafka_cluster_unreachable`·`msk_cluster_not_active` → 같은 `kafka_cluster`의 다른 kafka·msk 알림.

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
| `http_check_down` ★ | HTTP check failing | `host_http_check_up` 1분 최댓값 < 1 (critical): 로컬 HTTP 검사가 2분 연속 실패(3.3.12) | host, check | 1m·1m |
| `host_agent_log_queue_filling` | Host agent log queue filling | `host_agent_queue_percent{signal=logs}` 1분 최솟값 > 50 (warn): 로그 디스크 대기열이 10분 넘게 반 이상 | host, exporter | 1m·10m |
| `host_agent_send_failing` | Host agent failing to send | `host_agent_send_failed` sum > 0 (warn): 에이전트가 보내기를 포기한 항목이 5분 동안 있음 | host, signal | 5m·5m |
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
| `kafka_consumer_lag` | Consumer lag high | `kafka_consumer_lag_seconds` 최근 값(1분 창의 마지막 값, 계열 중 최대) ≥ 300 / 900. 5분 창 최댓값은 풀린 지연을 붙들어 풀린 뒤 울렸다(C-341 (2)) | kafka_cluster, consumer_group, topic | 1m·5m |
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
   - 쓰는 구성요소: `hostmetrics` 수신기(cpu·load·memory·paging·filesystem·disk·network·processes·process(감시 이름만)·system), `resourcedetection`(system, ec2(IMDSv2)), `memory_limiter`, `batch`, `filter`, `otlp` 내보내기(gzip, TLS, 헤더 `authorization: Bearer <호스트 토큰>`). 0.166.0의 현재 이름은 `host_metrics`·`resource_detection`·`otlp_grpc`(C-341 (5), 9.7). 로그(C-340, 10)는 `file_log`·`journald` 수신기, `transform` 처리기, `file_storage` 확장을 더한다.
2. **서버 수신**: 수집 포트(9100) gRPC에 OTLP `MetricsService/Export`를 더한다. OTLP proto 파일(opentelemetry-proto, Apache-2.0)은 출처 표기와 함께 `server` 안에 들여와 생성한다(외부 생성 jar의 protobuf 버전 문제 회피). 인증은 **호스트 토큰**(앱 토큰과 분리, `argos_h_` 접두, SHA-256 해시만 저장, 만료·폐기는 앱 토큰과 같은 규칙, 관리자 발급). 수신 상한: 압축 해제 후 요청 4 MiB(수집 포트 공통 `argos.collector.max-message-bytes`), 호스트당 초당 요청 5, 데이터 포인트 요청당 20,000, 호스트 토큰당 호스트 1,000(그 밖의 토큰별 상한·묶기는 9).
3. **변환**: OTel 의미 규약 이름 → 2.2 `host_*`. 리소스 속성 `host.name` → host 엔터티(정규화), `host.id`(EC2 인스턴스 id)·`cloud.*` → 별칭·태그. **`process.command_line`·`process.command_args`·`process.owner`·`process.pid`는 저장하지 않는다**(SEC-143): 프로세스는 감시 목록의 이름(실행 파일 이름 정규식)으로만 합쳐 `process` 라벨이 된다. 비율(0~1)은 ×100.
4. **`host_agent_up`**: 호스트 에이전트로 한 번이라도 보고한 호스트(PG `host_agents`, V049: 엔터티, 처음·마지막 보고, 에이전트 버전, os, 상태 `active`·`retired`)마다 서버가 15초마다 계산해 쓴다(마지막 보고 후 60초 이내 1, 아니면 0). 운영자가 `retired`로 바꾸면 더 쓰지 않는다(폐기한 서버가 영원히 다운으로 남지 않게). 그룹이 사라지는 no-data 의존 대신 이 값으로 다운을 판정한다(24시간 뒤 `target_gone` 해제 문제 회피).
5. **설치**: `deploy/host-agent/`
   - `install.sh`(POSIX sh, Rocky 8·9, Amazon Linux 2023. 원격 모드·로컬 정책·새 수집 옵션·업그레이드·Ubuntu·Debian·AL2는 13): `--server host:9100 --token-file <f> [--ca-file <pem>] [--package <rpm|tar.gz> | --download] [--process <regex>]... [--env <env>] [--uninstall]`. RPM 설치(또는 tar), `/etc/argos-host-agent/config.yaml`(0640), 토큰 `/etc/argos-host-agent/token`(0600, 설정은 `${file:...}`가 아닌 환경 파일로 읽음), systemd 유닛 `argos-host-agent.service`(업스트림 바이너리를 우리 설정으로 실행, `MemoryMax=256M`, 재시작 always). `--download`는 고정 URL·SHA-256만, 기본은 `--package`(사내 번들·폐쇄망).
   - 설정 생성기: 서버 API `GET /api/v1/admin/host-agents/config`(관리자, 토큰 없이 설정 본문만)와 같은 템플릿 파일 `deploy/host-agent/config.yaml.tmpl`.
6. **Java 에이전트와의 관계**: 같은 머신의 Java 에이전트 인스턴스는 기존처럼 `runs_on` host. Java 에이전트 Hello의 host 등록도 별칭을 먼저 푼다(EC2 사용자 지정 호스트 이름 문제).
7. **nginx(같은 호스트 에이전트)**: `install.sh --nginx-status-url <url>`(반복 가능, 최대 8, 기본 없음)과 설정 생성기 같은 옵션이 `nginx` 수신기(stub_status)를 켠다. URL은 `http://127.0.0.1`·`http://localhost`·`http://[::1]`만(원격 nginx·https 거부, 질의 문자열 없음). 지표는 호스트 엔터티의 `nginx_*`(2.2), 라벨 `nginx` = `host:port`. 리소스 속성 `argos.nginx.watch`(설정된 라벨 목록)로 서버가 감시 대상을 알고, `nginx_up`은 `host_agent_up`과 같이 15초마다 쓴다: 마지막 nginx 점 후 60초 이내 1, 아니면 0. 설정됐는데 점을 한 번도 보내지 않은 끝점은 첫 수집 20초 뒤부터 0, 설정에서 빠진 끝점은 잊는다. 호스트 자체가 다운이면 `nginx_up`은 쓰지 않는다(`host_down`이 대표, 억제 규칙). nginx 접근·오류 로그 수집은 C-340(10).
8. **구현 메모(INFRA-HOST, 2026-12-13)**
   - 업스트림 고정: otelcol-contrib **0.166.0**(RPM·tar.gz amd64·arm64 SHA-256은 `install.sh` 상수, 시험 이미지는 다이제스트 고정). 내보내기 유형 이름은 `otlp_grpc`.
   - 수신 상한 실제값: 압축 해제 후 요청 크기는 수집 포트 공통 `argos.collector.max-message-bytes`(기본 4 MiB)를 따른다(PM 확정 2026-12-13: 호스트 지표 배치는 이보다 훨씬 작다). 호스트당 초당 5는 **10초 창 평균(창당 50)**: 한 호스트 에이전트의 파이프라인(시스템·프로세스·nginx 최대 10)이 같은 15초 수집 시각에 몰려 보내므로 1초 창이면 정상 보고가 거부된다.
   - 감시 프로세스: 정규식에 `$$`·`${` 금지(수집기가 환경 변수로 펼침), 1~256자. 다른 사용자 프로세스의 `/proc/<pid>/exe`를 읽으려고 `--process`가 있을 때만 유닛에 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`(ambient·bounding)를 준다. 그 밖에는 능력 0, `NoNewPrivileges`, `ProtectSystem=full`.
   - 호스트 env: 앱 인스턴스가 없는 호스트는 호스트 에이전트가 보낸 env(`--env`)를 쓴다. 인스턴스가 있으면 기존처럼 인스턴스들의 단일 env(EntityCatalog 통합 태그).
   - 별칭: EC2 통합(AWS 갈래)과 호스트 에이전트 중 먼저 온 쪽이 엔터티를 만들고, 나중 쪽은 `ec2:<host.id>` 별칭으로 같은 엔터티를 찾는다. EC2가 먼저 만든 엔터티는 이름(Name 태그)을 유지하고 호스트 이름은 그 엔터티로 풀린다. **C-339 (2)로 바뀜**: 호스트 에이전트 보고는 별칭이 비어 있을 때만 단다(9.2).
9. **보안 점검 후속(C-339 (1)·(2)·(3)·(5), C-341 (1)·(5), SEC-HOST 2026-12-14)**
   1. **인증 실패 분리**: OTLP 서비스는 Java 수집기의 주소 차단기(`IpAuthFailureLimiter` 빈)를 쓰지 않는다. 앞단 `HostAuthFailures`가 OTLP 전용 주소 계수기를 갖고(임계는 같은 `argos.collector.auth-fail.*`, 분당 20·10분), 호스트 토큰이 없거나 형식이 틀리거나 모르는 토큰·앱 토큰만 거기에 센다. 알려진 토큰(폐기·만료)의 실패는 주소에 세지 않고 토큰에 센다: 토큰마다 시간당 감사 `AGENT_AUTH_FAILED` 1행(대상 = 토큰 접두사), 주소 차단 없음. 그래서 폐기한 토큰으로 계속 보고하는 호스트가 있어도 같은 주소 뒤 Java 에이전트는 끊기지 않고, 모르는 토큰 폭주로 막힌 주소도 OTLP에서만 막힌다.
   2. **호스트 묶기**: 호스트(정규화한 `host.name`, 별칭이 풀린 엔터티)는 처음 받아들인 보고의 호스트 토큰에 묶인다(`host_agents.token_id` = 묶인 토큰, `bound_at`, V050). 다른 토큰의 같은 호스트 보고는 그 호스트의 점 전부를 OTLP partial success로 거부한다(이유 `host_bound_to_other_token`, 감사 `HOST_AGENT_BINDING_REFUSED` 호스트·제시 토큰당 시간당 1행). 퇴역 호스트도 묶인 토큰의 보고로만 active로 돌아온다. 관리자 "다시 묶기" `POST /api/v1/admin/host-agents/{entityId}/rebind`: 본문 없음·`{}`이면 묶음을 풀어 다음에 받아들인 보고의 토큰에 묶이고, `{"token_id": ...}`(인증되는 토큰)이면 바로 그 토큰에 묶는다(감사 `HOST_AGENT_REBOUND`). 토큰 교체 절차: 새 토큰 발급 → 호스트를 새 토큰 id로 다시 묶기 → 호스트에 새 토큰 설치(사이의 짧은 보고는 거부되고 수집기는 재시도하지 않는다) → 옛 토큰 폐기. EC2: `ec2:<id>` 별칭은 비어 있거나 이미 그 호스트 엔터티의 것일 때만 달고 태그 `aws_instance_id`. 다른 엔터티(EC2 발견의 사설 DNS 엔터티, 다른 호스트)가 가졌으면 병합하지 않고 태그 `ec2_instance_id`만, WARN 1줄(호스트·인스턴스당 하루 1회). 그래서 EC2 통합이 먼저 만든 엔터티와 호스트 이름이 다른 호스트 에이전트 엔터티는 따로 남는다(병합은 사람이 별칭으로). **신뢰 경계는 토큰**: 한 토큰의 호스트는 같은 토큰의 다른 호스트 이름으로 보고할 수 있다. 그래서 설치 문서는 팀·환경마다 토큰을 따로 발급하라고 안내한다.
   3. **상한**(넘친 것은 이유별 `argos_collector_rejected_total{reason}`): 토큰당 새 호스트 분당 60(`argos.host-agent.new-hosts-per-minute`, `host_new_hosts`), 토큰당 active 호스트 1,000(`max-hosts-per-token`, `host_token_hosts`, 묶음이 풀린·퇴역 호스트를 다시 받아들일 때도 센다. 예전의 "추적기가 가득 찬 때 통과" 우회 제거), 서버 전체 호스트 20,000(`host_limit`), 토큰당 초당 점 `points-per-second`(기본 20,000, 1분치 토큰 버킷, 넘으면 요청 전체 `host_token_points`), 라벨 값 128자(`host_label_too_long`), 한 보고의 파일시스템·디스크·인터페이스 값 각 64(`host_label_values`), 호스트당 `host_`·`nginx_` 활성 시리즈 500(`max-series-per-host`, 메트릭 저장 `cap_origin_entity`), 범용 메트릭 저장에서 호스트 에이전트 출처(`host_`·`nginx_`)는 전체 상한(60만)의 절반까지(`cap_origin`, 게이지 `argos_metricstore_series_host_agent`). DB·네트워크·AWS·Kafka 출처는 나머지 절반을 쓴다. 수집 스레드의 동기 PG 쓰기 제거: 추적기가 바뀐 호스트를 1초마다 500행 배치로 쓰는 전용 스레드(`argos-host-agent-writer`)가 쓴다. 남은 동기 쓰기는 새 호스트의 첫 EC2 별칭뿐(새 호스트 분당 60으로 묶임).
   4. **호스트의 팀**(C-341 (1)): 호스트 토큰 발급 때 팀(0~20, `teams`)을 고르면 그 토큰에 묶이는 호스트가 그 팀을 받는다(묶을 때 더하기만, 빼기는 관리자, PG `host_token_teams`). 팀을 받은 호스트는 그 팀원이 보고(`/hosts/:id`), 호스트 다운 장애는 라우팅 정책 없이 그 팀으로 간다(3.4.3의 엔터티 팀). 관리자는 팀 엔터티 API `GET/PUT /api/v1/admin/teams/{teamId}/entities?kind=host`로 호스트를 직접 붙이고 뗀다(기본 `kind=database`, 서로의 목록을 건드리지 않음). 설치 옵션 `--team`은 두지 않는다(토큰 소지자가 팀을 고르면 신뢰 경계가 무너진다).
   5. **만료·설치 경고**(C-339 (5)): 호스트 토큰 기본 만료 365일(1~3650, `no_expiry: true`는 무기한의 명시 선택, 둘 다 주면 400). 만료 게이지 `argos_agent_token_expiry_seconds{token_prefix}`·`argos_agent_token_expiry_days`(템플릿 `cert_token_expiry`)에 호스트 토큰도 든다. `install.sh --process`는 `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`를 준다는 WARN 1줄을 표준 오류에 낸다.
   6. **`os` 태그**(C-341 (5)): `os.description`(`<PRETTY_NAME> (<uname -a>)`)의 uname과 끝의 코드명 괄호를 뺀 배포판 이름·버전(`Rocky Linux 9.4`). os-release가 없어 uname뿐이면 커널 이름·릴리스(호스트 이름 없음).
   7. **설정 이름·파일시스템**(C-341 (5), LOGS-HOST 2026-12-14): 설정 템플릿(`deploy/host-agent/config.yaml.tmpl`과 서버 복사본, 바이트 동일)은 0.166.0에서 사용 중단 경고가 나는 이름 대신 `host_metrics`·`resource_detection`·`otlp_grpc`를 쓴다(골든 5종을 실제 0.166.0 `otelcol-contrib validate`로 확인, 경고 0). `host_metrics` filesystem의 `exclude_fs_types`에 읽기 전용·가상 파일시스템(`iso9660`·`squashfs`·`udf`·`erofs`·`cramfs`·`efivarfs` 등)을 더했고, 서버 변환(`HostMetricsConverter.SKIPPED_FS_TYPES`)도 같은 목록을 버린다(예전 설치의 설정이 보내도 디스크 사용률 100% 경보가 나지 않게).

10. **호스트 로그(C-340, LOGS-HOST 2026-12-14)**: 같은 호스트 에이전트가 파일·nginx·저널 로그를 보내고, 서버는 Java 로그와 같은 `logs` 표·로그 화면에 둔다.
   1. **설치 옵션**(`install.sh`와 설정 생성기의 같은 이름 질의 매개변수 `log`·`nginx_access_log`·`nginx_error_log`·`journald`·`journald_unit`):
      - `--log <glob>[=<source>]`(최대 20): 절대 경로, `* ? [ ]`, 디렉터리 `**`. source 기본 `file`, `[a-z][a-z0-9_.-]{0,31}`, 예약어 `java`·`nginx`·`nginx_error`·`journald`는 거부. `/proc`·`/sys`·`/dev`·`/run`과 에이전트 자기 디렉터리(`/etc/argos-host-agent`·`/var/lib/argos-host-agent`) 아래 금지. 설치 때 맞는 파일 수 합 ≤ 500(넘으면 종료 2), 맞는 파일이 없으면 WARN(생기면 읽는다).
      - `--nginx-access-log <path>`·`--nginx-error-log <path>`(각 최대 8, 같은 경로 규칙).
      - `--journald[=<unit>,...]`(유닛 ≤ 50, 없으면 전체, `--journald`와 `journald_unit`), info(PRIORITY ≤ 6) 이상.
      - 파일 옵션이 있으면 유닛에 `CAP_DAC_READ_SEARCH`(다른 사용자 소유 로그를 읽으려고, 표준 오류 WARN 1줄), 저널이면 `SupplementaryGroups=systemd-journal`. 오프셋·큐는 `StateDirectory=argos-host-agent`(`/var/lib/argos-host-agent`, 0700). `--uninstall`이 지운다.
   2. **수집기 설정**: `file_log` 수신기마다 `start_at: end`(설치 전 내용은 보내지 않음), 압축 파일·에이전트 자기 디렉터리·`/etc/shadow*`·`/etc/gshadow*` 제외, 항목 최대 64 KiB(nginx 16 KiB), 오프셋은 `file_storage/argos`. 멀티라인(`--log` 파일만, FIX2 2026-12-15): 수신기의 `recombine` 연산자(`source_identifier` = 파일 경로, `force_flush_period: 5s`, `max_log_size: 64KiB`, `preserve_leading_whitespaces`로 탭 유지)가 공백으로 시작하는 줄, `Caused by:`·`Wrapped by:` 줄, 예외 머리줄(`java.lang.IllegalStateException: ...`·`java.lang.StackOverflowError`처럼 점으로 이은 이름이 `Exception`·`Error`·`Throwable`로 끝나고 `:`나 줄 끝이 뒤따름)을 앞 항목에 붙인다. 그래서 logback·log4j2 기본 형식, `%rEx`(근본 원인 먼저), `Suppressed:`, `... N more`, Spring Boot 형식, `Exception in thread "x" ...`의 스택은 한 항목이다. 그전의 수신기 `multiline.line_start_pattern`은 예외 머리줄을 새 항목으로 잘라 스택이 두 항목이 됐다. 빈 줄은 항목에 들어가지 않는다(Spring Boot가 스택 앞에 쓰는 빈 줄 포함). 파일 끝의 스택은 마지막 줄 뒤 5초 안에 보낸다. 다음 줄을 5초(항목 첫 줄 기준)보다 늦게 쓰는 스택은 둘로 나뉠 수 있다. nginx 접근·오류 로그와 저널은 줄마다 한 항목(T-SV-877). 저널은 `transform`이 `MESSAGE`·`PRIORITY`·`SYSLOG_IDENTIFIER`·`_SYSTEMD_UNIT`만 남긴다(`_CMDLINE`·`_EXE`·`_PID`·`_UID` 등은 호스트를 떠나지 않음). 로그 전용 내보내기 `otlp_grpc/argos_logs`: 디스크 큐(`file_storage/argos`, 바이트 1 GiB), 재시도 무기한(`max_elapsed_time: 0s`), 배치 500~1,000항목·1초. 수신기도 재시도 무기한이라 서버가 거부하거나 꺼져 있으면 큐에 쌓이고, 큐가 차면 **읽기를 멈춘다**(오프셋이 앞으로 가지 않음). 그래서 서버 중단 중 유실은 그 사이 logrotate가 읽지 않은 파일을 지운 경우뿐이다. **C-340의 "넘치면 오래된 것부터 버리고 셈"과 다르다**: 업스트림 영속 큐는 오래된 것 버리기를 지원하지 않는다(가정 8.5).
   3. **서버 수신**: 같은 수집 포트에 OTLP `LogsService/Export`(`OtlpLogsServiceDefinition`, 같은 `HostTokenAuthInterceptor`·`HostAuthFailures`, 압축 해제 후 `argos.collector.max-message-bytes`). 상한(넘친 것은 `argos_collector_rejected_total{reason}`): 요청당 레코드 10,000(`host_log_records`, 재시도 정보 없음 = 수집기가 버림), 호스트당 요청 초당 20(10초 창, `host_log_host_rate`), 토큰당 초당 줄 `argos.host-agent.log-lines-per-second`(기본 20,000)·바이트 `log-bytes-per-second`(20 MB)(`host_log_token_rate`), 호스트당 `log-lines-per-host-per-second`(5,000)·`log-bytes-per-host-per-second`(5 MB)(`host_log_host_rate`), 서버 로그 큐가 차면 `host_log_queue_full`. 버킷은 60초치 버스트, 요청 단위로 전부 아니면 전무(나눠 받지 않음). 속도·큐 거부는 `RESOURCE_EXHAUSTED` + `RetryInfo`(5초, 큐 2초)라 수집기가 같은 요청을 다시 보낸다(큐에 남음). 한 버킷 전체보다 큰 요청은 재시도 정보 없이 거부한다(재시도해도 영원히 안 들어감). 호스트 묶기·토큰 상한(9.2·9.3)은 지표와 같다: 다른 토큰에 묶인 호스트·`host.name` 없는 리소스는 partial success `rejected_log_records`. 로그는 `host_agent_up`을 바꾸지 않는다(살아 있음은 지표로만).
   4. **변환**(`HostLogConverter`): 리소스 → 호스트 엔터티(지표와 같은 `HostEntityResolver`), 줄마다 `source`(`argos.source` 속성), `file`(`log.file.path`, 255자), 메시지 8 KiB·스택 16 KiB. 수준은 세 단계(ERROR·WARN·INFO): `severity_number`(17 이상 ERROR, 13 이상 WARN) → `level=`·`"level":` 키 → 줄의 낱말(`FATAL`·`SEVERE`·`CRITICAL`·`ERROR`·`WARN` 등, 대소문자 그대로) → 스택이 있으면 ERROR → INFO. 원래 수준은 속성 `log.severity`. 여러 줄 항목은 첫 줄이 메시지, 나머지가 스택이고 `예외클래스:` 줄(또는 메시지 없는 머리줄)에서 `exception_class`(`java.lang.Exception`·`Error`·`Throwable`처럼 접두어 없는 이름도, FIX2 T-SV-878). 시각: 레코드 시각 → 관측 시각 → 수신 시각, 그 뒤 C-280 시각 보호. 저널 PRIORITY 0~3 ERROR, 4 WARN, 그 밖 INFO, logger는 SYSLOG_IDENTIFIER(없으면 유닛).
   5. **nginx 파싱**: 접근 로그는 combined + 뒤의 확장(`"<X-Forwarded-For>"`, `rt=`·`request_time=`, `urt=`·`uct=`·`uht=`, `ua=`, `us=`, `rl=`, `xff=`, 맨 숫자는 요청 시간)을 읽어 속성 `http.method`·`http.path`(질의 없음)·`http.status`·`http.status_class`·`http.bytes_sent`·`http.referer`(질의 없음)·`http.user_agent`·`network.client.ip`·`http.x_forwarded_for`·`nginx.request_time`·`nginx.upstream_*`·`http.request_length`. 수준: 5xx ERROR, 4xx WARN, 그 밖 INFO. 메시지는 클라이언트 주소 마스킹, remote user `****`, 질의 값 `****`, 리퍼러 질의 버림으로 다시 쓴다. 오류 로그는 `[level]`과 `client`·`server`·`request`·`upstream`·`host`, 업스트림 실패 원인 `nginx.upstream_failure`(`connection_refused`·`timed_out`·`connection_reset`·`prematurely_closed`·`no_live_upstreams`·`resolve_failed`·`tls_handshake` 등 12종). 오류 로그 줄 시각은 시간대가 없어(호스트 지역 시각) 읽지 않고 레코드 시각을 쓴다. 못 읽은 줄은 원문 그대로(접근 INFO, 오류 ERROR).
   6. **로그 기반 nginx 지표**(`NginxLogMetrics`, 호스트 엔터티, 10초 칸·15초 뒤 닫음·10초마다 메트릭 저장에 씀): `nginx_http_requests{status_class}`(counter, 칸의 요청 수), `nginx_request_time{stat=avg|p95|max}`(gauge ms, 칸당 표본 2,048), `nginx_http_5xx_percent`(gauge %, 응답 10건 이상인 칸만: 한가한 호스트의 10초 1건 실패가 100%로 읽히지 않게, 요청 수 카운터에는 그대로 센다). 칸은 최대 2만(넘치면 버리고 셈), 23시간보다 오래되거나 60초보다 미래인 줄은 지표에 넣지 않는다. 서버 종료 때 열린 칸을 쓴다.
   7. **템플릿 `nginx_5xx_rate`**(warning, critical 없음, 장애 선언 없음): `nginx_http_5xx_percent` 평균(5분 창) ≥ 5%가 5분 지속, 호스트별. 템플릿은 비율 식을 갖지 않아 서버가 비율 게이지를 만든다. PG V051이 호스트 다운 억제 규칙(V049)의 대상에 `nginx_5xx_rate`를 더한다(호스트가 다운이면 nginx 경보는 쉰다).
   8. **저장**: CH V011이 `logs`에 `entity_id UInt64`(호스트 엔터티, Java 줄은 0), `source LowCardinality(String)`(기본 `java`), `file`, `attributes Map(LowCardinality(String), String)`(값 1,024자·32개)과 `entity_id` 블룸 필터를 더한다. 호스트 줄은 `app_id = 0`·`instance_id = 0`. 서버 마스킹은 C-280 규칙 그대로(메시지·스택·속성 값), IP 모드는 서버 기본값(`argos.privacy.default-ip-mode`·설정 화면, 1분 캐시, 읽을 수 없으면 `off`). C-280의 앱별 일일 할당량은 호스트 줄에 쓰지 않는다(3의 토큰·호스트 상한이 대신).
   9. **조회 API**(14): 새 `POST /api/v1/logs/search`·`/export`·`/histogram`, `GET /api/v1/logs/facets`(원천·호스트·파일 상위 200)는 호출자가 보는 앱의 줄과 보는 호스트 엔터티의 줄을 함께 찾는다. 필터 `source[]`(≤ 20)·`file`(접두사)·`app_id[]`·`host_entity_id[]`(보지 않는 것은 아무것도 고르지 않음). 앱 경로 `/apps/{appId}/logs/*`는 그대로(그 앱만, `app_id`·`host_entity_id` 필터는 400), `source`·`file` 필터를 받는다. 행에 `source`·`host_entity_id`·`host`(이름)·`file`·`attributes`. 호스트 줄의 가시성은 호스트 엔터티 가시성(팀, 9.4)이고 Java 줄은 앱 범위 그대로.
   10. **화면(LOGS-UI 2026-12-14)**: 전체 로그 `/logs`(원천·호스트·파일 필터, 호스트 줄의 원천·호스트·파일·nginx 속성, 15 §9.18), 호스트 화면 "로그 보기"(`/logs?host=<id>`), 관리 > 통합 > 호스트 에이전트의 로그 설치 옵션과 권한·디스크 큐 안내, 토큰 발급의 조직·명시적 "만료 없음", 호스트별 묶인 토큰과 "다시 묶기"(9.2), 조직 관리의 "호스트" 탭(9.4). 시험 T-UI-660~676(18 A.50).
   11. **아직 없는 것**: 원천 상태 화면은 HA-UI(2026-12-14)가 호스트 화면에 "로그 원천"(설정 원천 대 받은 줄·마지막 줄·조용한 설정 원천 강조, 3.3.11.8 API)과 "에이전트 상태"(내보내기 대기열 사용량·송신 포기, 3.3.12.5)로 넣었다. 남은 것은 파일별 tail 오프셋·읽기 지연(수집기가 보내지 않음), 운영자 파이프라인·보존 등급. 호스트 필터가 그 호스트에서 도는 Java 인스턴스의 줄까지 포함하는 것은 ADR-0011 C-345 (6)에서 넣었다: Java 줄은 `entity_id = 0`이라 저장된 행이 아니라 엔터티 관계 `runs_on`(인스턴스 → 호스트, 에이전트 Hello의 `host`)으로 고른다. 조회 때 그 호스트의 인스턴스 id(호스트당 최대 100개, 그 앱을 보는 사용자에게만)를 `instance_id IN (…)`으로 더한다. 필터는 지금의 `runs_on` 관계를 따르므로(Java 줄에 호스트를 저장하지 않음), 같은 인스턴스가 다른 호스트로 옮기면 그 인스턴스의 지난 줄도 새 호스트 필터에 나오고 옛 호스트 필터에서는 빠진다.

11. **원격 수집 설정: 서버 쪽(C-342, C-343 (5), C-344 (2), HA-SETTINGS 2026-12-14)**
   1. **저장(PG V052)**: `host_agent_profiles`(이름 1~64자·대소문자 무시 유일, 설명 ≤ 512, 정규형 옵션 줄 ≤ 64 KiB, 버전 ≥ 1, `built_in`, 마지막 변경자·시각), `host_agent_profile_versions`(프로필·버전마다 옵션 원문: 호스트가 적용한 버전의 로그 원천을 계산), `host_agent_profile_hosts`(호스트 엔터티 → 프로필, 행이 없으면 토큰 기본), `host_tokens.default_profile_id`(없으면 Default), `host_agent_sync`(호스트 엔터티마다 제공한 프로필·버전, 적용한 프로필·버전, 상태 `never`·`pending`·`applied`·`rejected`, 거부 사유 ≤ 500자, 거부한 프로필·버전, 마지막 확인·보고 시각, 수집기·동기화 스크립트 버전, 정책 요약 ≤ 500자, os ≤ 128자, mode, 보낸 데이터의 `argos.settings.version`·`argos.settings.mode`). 기본 제공 "Default"(id 고정 `686f7374-7072-4f66-8000-000000000001`, `--top-processes 20`)는 고칠 수 있고 지울 수 없다.
   2. **프로필 규칙**(`HostSettingsOptions`): 줄마다 옵션 하나(install.sh 문법). 원격 옵션은 공유 계약의 11개뿐이고 설치 옵션(`--server`·`--token-file`·`--ca-file`·`--server-name`·`--plaintext`·`--ec2`·`--package`·`--download`·`--api-url`·`--remote-settings`·`--allow-*`·`--deny-remote`·`--upgrade`·`--uninstall`·`--print-config`·`--settings-file`)은 `option_not_remote`, 모르는 옵션은 `option_unknown`, 주석 줄은 저장하지 않으므로 `comment_not_kept`(설명 칸을 쓴다). 값 검사는 설정 생성기·install.sh와 같은 규칙(`HostAgentConfigRenderer`: top-processes 0~50, http-check 이름 `[a-z0-9][a-z0-9_.-]{0,31}` 유일·URL http/https·사용자 정보 없음·≤ 512·공백·따옴표·`$` 없음·≤ 20, statsd 1024~65535, otlp 값 없음). 줄 ≤ 1,024바이트·≤ 300줄·≤ 64 KiB, 탭·CR·NUL 없음. 고정 거부 목록(`/etc/shadow*`·`/etc/gshadow*`·`/root`·`*/.ssh/*`·`/proc`·`/sys`·`/dev`·`/run`·에이전트 자기 디렉터리·`/var/log/{btmp,wtmp,lastlog,faillog}*`·`*.pem|*.key|*.p12|*.jks|*.keystore`)은 오류 `log_path_denied`(어느 호스트도 받지 않는다). 원격 로그 경로(`--log`·`--nginx-access-log`·`--nginx-error-log`)의 `[`·`]`도 오류 `log_path_brackets`(호스트 `ha_policy_path`가 원격 모드에서 거부: `*[access_log]*`는 글자로는 로그 이름 패턴을 품지만 거의 모든 파일에 맞는다. 원격 경로의 와일드카드는 `*`·`?`·`**`뿐이고, 로컬 설치 옵션은 전처럼 `[...]`를 쓴다, PM 2026-12-14). 호스트 기본 정책(디렉터리 `/var/log /opt /srv /data /app /apps /home`, 이름 `*.log *.out *.err *.txt *_log *access_log* catalina.*`, `/var/log` 바로 아래 확장자 없는 파일) 밖은 경고만(`log_root_not_default`·`log_name_not_default`: 그 호스트가 `--allow-log-root`·`--allow-log-pattern`으로 넓혔을 수 있다). 경고는 미리보기와 프로필 응답(`warnings`, 저장 직후 포함)에 나와 관리자가 저장할 때 안다. 거부 목록·기본 정책 값은 단위 시험이 `deploy/host-agent/lib.sh`를 읽어 서버 값과 대조한다(T-SV-784). 저장 형식은 install.sh `ha_option_lines`와 같은 정규형(고정 순서, `--process name=regex`, `--log glob=source`, 앞 0 없는 숫자, `--top-processes 0`은 빠짐). 오류는 400, 문제마다 `options[<줄>]: <코드>`(최대 50).
   3. **버전**: 만들 때 1, 옵션 정규형이 바뀔 때만 +1(이름·설명만 바꾸면 그대로, 호스트의 ETag도 그대로). PUT의 `version`이 현재와 다르면 409 `version: stale`. 지우기: Default는 409 `profile: built_in`, 호스트에 지정됐거나 토큰 기본이면 409 `profile: in_use`(PG FK도 RESTRICT).
   4. **유효 프로필**: 호스트 지정 → 묶인 토큰(아직 묶이지 않았으면 요청한 토큰)의 기본 → Default. 지정은 호스트 1~1,000개씩, `profile_id: null`이면 지정을 뺀다. 토큰 기본은 발급 때(`default_profile_id`)와 `PUT .../tokens/{id}/default-profile`.
   5. **호스트 끝점**(공유 계약, SEC-145): `GET /api/v1/host-agent/settings?host=&instance_id=`와 `POST /api/v1/host-agent/settings/status`. 인증은 호스트 토큰 Bearer만(세션·쿠키를 읽지도 쓰지도 않는다. 역할 인터셉터에는 `PUBLIC`, 처리기가 무엇보다 먼저 401). 호스트 이름은 OTLP 수신과 같이 정규화·별칭 해석, `instance_id`는 `i-[0-9a-f]{8,32}` 검사만(엔터티를 옮기지 않음, C-339 (2)). 묶기·상한은 C-339와 같다: 다른 토큰에 묶인 호스트 403 `host: bound_to_other_token`(감사 `HOST_AGENT_BINDING_REFUSED`, 시간당 1행), 폐기·만료 토큰 401(OTLP와 같은 시간당 감사 키), 주소당 인증 실패 분당 20을 넘으면 429 `Retry-After: 60`, 호스트·끝점마다 10초에 1번(429 `Retry-After: 10`), 토큰당 초당 100(429 `Retry-After: 1`), 동기화 행이 없는 새 호스트는 토큰당 분당 60·토큰당 행 2×`argos.host-agent.max-hosts-per-token`(30일 넘은 고아 행은 정리, 넘치면 429 `host_token_hosts`). 200 본문 `text/plain; charset=utf-8`, `ETag: "<profile id>-<version>"`, `Cache-Control: no-store`, `If-None-Match`(`*`·W/·목록)가 맞으면 304. CSRF 면제는 Bearer 헤더가 있는 `POST .../settings/status` 한 경로뿐(`CsrfFilter.isHostTokenStatus`, GET은 원래 CSRF 대상이 아님).
   6. **상태 보고**: 본문 ≤ 8 KiB·≤ 50줄, 제어 문자 400, 모르는 키 무시, 필드 오류는 400 그 필드. `version`이 가리키는 프로필은 제공한 프로필(버전이 맞으면) → 유효 프로필(버전이 맞으면) → 제공 프로필 → 유효 프로필. `applied`·`unchanged`는 적용 버전을 바꾸고 `rejected`는 적용 버전을 두고 거부한 프로필·버전·사유를 남긴다. 거부 보고의 `version`은 호스트가 계속 돌리는 버전(0 = 적용 없음)이므로, 거부한 프로필·버전은 서버가 그 호스트에 마지막으로 제공한(200) 것으로 기록한다(제공 기록이 없을 때만 보고의 버전, T-SV-789. 실제 종단에서 호스트 `version 2` 보고가 거부 2로 기록되어 v3이 pending으로 남던 문제, LOCAL-VIEW-2 2026-12-15). 표시 상태: 보고 없음 `never`, 유효 프로필·버전 = 적용이면 `applied`, 그 버전을 거부했으면 `rejected`, 그 밖 `pending`. 거부는 감사 `HOST_AGENT_SETTINGS_REJECTED`(호스트·프로필·버전마다 시간당 1행, 사유는 `after`에).
   7. **보낸 데이터의 표지**: 지표 파이프라인(HA-DATA)이 리소스 `argos.settings.version`·`argos.settings.mode`를 `HostSettingsService.observeReported(entityId, host, version, mode)`로 넘기면 서버는 메모리에 두고 10초마다 바뀐 것만 `host_agent_sync.reported_*`에 쓴다(형식이 틀린 값은 버림, 호스트 수 상한 = 추적기 상한).
   8. **화면용 API**: 호스트 목록·상세(`HostRow`)에 `agent_version`, `agent_outdated`(서버가 고정한 수집기 버전 `HostAgentConfigRenderer.COLLECTOR_VERSION`보다 낮으면 true, 형식을 모르면 null, C-344 (2)), `settings`(프로필·출처 `host`|`token`|`default`·원하는/적용 버전·상태·사유·마지막 확인/보고·동기화 스크립트 버전·mode·정책 맵·보고 버전·mode), 상세 `agent`에 `agent_outdated`·`expected_version`. 관리 > 호스트 에이전트 목록(`HostAgentRow`)에 같은 `agent_outdated`·`settings`, 토큰 목록에 `default_profile_id`. `GET /api/v1/hosts/{id}/log-sources`(viewer, 호스트 가시성, CH `logs` 24시간·파일 최대 500): 적용한 버전의 로그 원천(`--log`·nginx 접근·오류·저널)마다 glob(doublestar 규칙)과 원천이 맞는 파일, 마지막 줄, 1시간·24시간 줄 수, 상태 `receiving`(1시간 안 줄)·`silent`(24시간 안만)·`not_seen`, 이어서 어느 원천에도 맞지 않는 파일(`unconfigured`: 로컬 옵션, 이전 버전).
   9. **설정 생성기**: `GET /api/v1/admin/host-agents/config`에 `api_url`(https, http는 `plaintext`일 때만), `remote_settings`(false = `--remote-settings off`), `allow_log_root`·`allow_log_pattern`·`deny_remote`(로컬 정책 플래그), `profile_id`, 새 수집 매개변수 `top_processes`·`http_check`·`custom_metrics_otlp`·`custom_metrics_statsd`. `api_url`이 있으면 원격 모드: 설치 명령은 설치 옵션·`--api-url`·정책 플래그뿐(수집 매개변수가 오면 400 `<매개변수>: not_in_remote_mode`), 설정 본문은 그 프로필(없으면 Default)을 그 버전·`remote`로 렌더한 것, 응답 `mode: remote`. 로컬 모드는 그대로(`mode: local`). `ec2`는 true `--ec2 on`, false `--ec2 off`, 없으면 `--ec2 auto`(C-345 (1)). `telemetry_port`(두 모드, install.sh `--telemetry-port`와 같은 규칙: 1024~65535, 4317·4318 거부, 틀리면 400 `telemetry_port: invalid`, 숫자 아님 `invalid_format`, WRAP 2026-12-15)는 8888이 아니면 명령의 `--package` 바로 앞에 `--telemetry-port N`을 넣고, 설정은 그 포트로 렌더한다(셸 렌더러처럼 전역값 `TELEMETRY_PORT`를 늘 주어 `#@IF TELEMETRY_PORT` 갈래, 7). 프로필 옵션이 아니라 설치 값이라 원격 본문에는 들어가지 않는다.
   10. **미리보기** `POST /api/v1/admin/host-agents/profiles/preview`(저장·감사 없음): 정규형 줄, 문제, 경고, 호스트가 받을 본문, 원격 모드로 렌더한 설정(수집 주소는 서버 설정값, TLS·EC2 없음으로 가정: 호스트는 자기 설치 값을 쓴다).
   11. **렌더러 규칙 변경**: 템플릿 목록(`#@EACH`) 안에서 전역 값을 먼저, 항목 값을 나중에 바꾼다(install.sh awk와 같음). 항목 값(URL·유닛 이름)이 `@NAME@`처럼 보여도 자리표시자로 읽히지 않는다(T-SV-676c 기대 변경).
   12. **화면(HA-UI 2026-12-14, 15 §9.10)**: 관리 > 통합 > 호스트 에이전트에 "수집 프로파일" 카드(표: 이름·기본 제공 배지·설명·버전·옵션 줄 수·쓰는 호스트·토큰·바꾼 시각과 사람, 행 메뉴 편집·호스트에 할당·삭제). 편집 서랍은 옵션 빌더(환경·상위 프로세스·감시 프로세스·nginx 상태 URL·파일·nginx 로그·저널과 유닛·HTTP 검사·사용자 지표 OTLP·StatsD, 모르는 줄은 그대로)이고 입력이 멈추면 미리보기(10)를 불러 문제·경고를 그 줄의 칸에, 옵션 줄과 렌더 설정을 아래에 보인다. 문제가 있으면 저장 비활성, 경고는 저장 뒤 알림에 다시 나열, 저장 400 `options[<줄>]`은 그 칸, 409 `version_conflict`는 "다시 불러오기". 할당 서랍(호스트 체크 목록, 프로파일 또는 "자기 프로파일 없음" → 한 요청), 토큰 기본 프로파일(발급 폼·토큰 표 칸·행 메뉴), 보고 호스트 표의 설정 칸(적용 vN·대기·거부(힌트에 이유)·동기화 전·로컬)과 에이전트 버전 Outdated, 설치 안내의 로컬/원격 모드 전환(원격: `--api-url`·프로파일·`--allow-log-root`·`--allow-log-pattern`·`--deny-remote`, 서버 규칙을 먼저 검사), 방화벽 안내(원격이면 Argos API 포트도), `--upgrade` 한 줄, 지원 OS 표. 호스트 목록에 설정·에이전트 칸, 호스트 화면에 "설정" 카드(프로파일과 출처·원하는/적용/데이터 버전·모드·마지막 동기화·정책 칩·거부 이유·`caps=none` 경고)와 "로그 원천" 카드(8의 API). "에이전트 지표 포트" 칸은 생성기 매개변수 `telemetry_port`(9)로 보내고 명령·설정은 서버 응답 그대로 보인다(WRAP 2026-12-15, 그전에는 UI가 명령에 끼워 넣고 설정은 8888이었다).
12. **상위 프로세스·HTTP 검사·사용자 지표·에이전트 자기 상태: 서버 쪽(C-342, C-343 (1)~(4), HA-DATA 2026-12-14)**
   1. **파이프라인 구분**: 리소스 속성 `argos.pipeline`으로 나눈다. 없거나 `host`면 지금까지의 호스트 지표(변환 3), `top`·`check`·`custom`·`self`는 아래, 그 밖의 값은 그 리소스의 점을 부분 성공으로 거절하고 센다(`host_pipeline`, 그 호스트의 리소스가 전부 모르는 파이프라인이면 엔터티도 만들지 않는다). `top` 리소스는 감시 프로세스 변환(3)에 가지 않는다(가면 감시 프로세스가 0이 되어 `host_process_missing`이 거짓으로 울린다). 호스트 속성(env·버전·클라우드 태그·EC2 id)은 에이전트 자기 파이프라인(host·top·check·self)에서만 읽고 `custom` 리소스(로컬 앱이 정한 속성)에서는 읽지 않는다. 요청 속도 상한(호스트당 초당 5)은 `custom`만 담은 요청이 따로 센다(로컬 앱이 사용자 지표를 쏟아도 호스트 지표가 막히지 않게). 토큰 점 예산(9)은 요청 전체에 그대로.
   2. **상위 프로세스(`top`, CH V012 `host_processes`)**: 수집기 process 스크레이퍼가 30초마다 프로세스마다 리소스 하나를 보낸다. 이름은 `process.executable.name`(커널의 실행 파일 짧은 이름), 없으면 `process.command`의 첫 낱말의 기본 이름. 제어 문자는 지우고 128자에서 자른다. **pid·부모 pid·명령줄·실행 경로·소유자는 읽지도 저장하지도 않는다**(SEC-143). 한 스크레이프(초 단위 시각)에서 같은 이름을 합쳐(프로세스 수, CPU = 상태별 `process.cpu.utilization` 합 × 100(한 코어 기준 %, 여러 코어면 100 초과), RSS = `process.memory.usage` 합) CPU 상위 n과 메모리 상위 n의 합집합(최대 2n행)만 둔다. n은 리소스 속성 `argos.top.limit`(1~50, 에이전트의 `--top-processes`)이고 없으면 20(HA-AGENT에 제안한 계약 추가, 8 미결). 행: `ts`(초)·`entity_id`·`name`·`processes`·`cpu_percent`(Float32, CPU 값이 없으면 NaN → API null)·`rss_bytes`, 8일 TTL(`ttl_only_drop_parts`), 정렬 키 `(entity_id, ts, name)`. 기록기 `HostProcessWriter`(`argos-host-process-writer`, WAL 없음, 큐 10만 행, 2초 또는 2만 행마다 한 블록, 같은 토큰으로 10회 재시도, 비상 보존(13 §8)이 삽입을 멈추면 멈춤). 이름 없는 프로세스는 `argos_collector_dropped_total{reason=host_process_name}`, 큐가 거절한 행은 `host_process_queue_full`, 기록기 계수는 12 §9.4.
   3. **HTTP 검사(`check`)**: `httpcheck` 수신기(30초, 제한 10초)의 점. 에이전트가 데이터 포인트 속성 `argos.check`에 검사 이름을 넣고 `http.url`을 지운다. 이름은 `[a-z0-9][a-z0-9_.-]{0,31}`, 호스트·요청당 20개까지(그 밖은 부분 성공 거절 `host_check_name`). `httpcheck.status`(상태 분류마다 점 하나, 응답 분류에 1과 `http.status_code`, 연결 오류면 전부 0이고 코드 없음)에서 `host_http_check_status`(코드, 응답 없음 0)와 `host_http_check_up`(100~399면 1), `httpcheck.duration`에서 `host_http_check_duration_ms`. **`httpcheck.error`는 읽지 않는다**: 0.166.0의 `error.message`에는 URL이 들어 있다(실제 바이너리로 확인, 에이전트 설정이 이 속성도 지우도록 HA-AGENT에 알림). 수신기 이름 `http_check.*`도 받는다. 템플릿 `http_check_down`(2.3 ★, 호스트 다운 억제 V053).
   4. **사용자 지표(`custom`)**: 127.0.0.1의 otlp·statsd(DogStatsD 태그) 수신기가 받은 앱 지표. 이름 `custom_` + 소문자화하고 `[a-z0-9_]` 밖은 `_`(115자까지, `jobs.queue.depth` → `custom_jobs_queue_depth`). 라벨: 데이터 포인트 속성(키 같은 규칙, 숫자로 시작하면 `_`, 32자, 예약 엔터티 태그 `host`·`env` 등과 `service_name`은 `tag_<키>`: DogStatsD `#env:prod` → `tag_env`, 사용자 문서 `deploy/host-agent/README.md`·`docs/install/host-agent.ko.md`에 예시, FIX2 2026-12-15 확인) + 리소스 `service.name` → `service_name`. 라벨 10개 초과(`host_custom_labels`)·값 128자 초과(`host_custom_label_too_long`) 점은 버리고 세며 부분 성공으로 알린다. 종류: gauge → gauge, delta sum → counter, 누적 단조 sum → 증가량 counter(첫 값은 기준만, 줄면 다시 기준), 누적 비단조 sum → gauge, 히스토그램·지수 히스토그램 → `<이름>_count`·`_sum` counter(누적이면 증가량)와 max가 있으면 `_max` gauge, summary·그 밖은 `host_custom_unsupported`. 기준값은 서버 메모리(시리즈 20만, 30분 유휴면 잊음). 상한: 호스트당 활성 `custom_*` 시리즈 `argos.host-agent.max-custom-series-per-host`(기본 1,000, 0~1,500, `cap_custom_entity`)로 `host_*` 500과 따로, 호스트 에이전트 몫(전체의 절반, `cap_origin`)에는 함께 센다, 서로 다른 `custom_*` 이름 2,000(사전 10,000의 1/5, 이름은 잊지 않으므로, `custom_name_limit`). 대시보드·`metric_query` 규칙에서 다른 지표처럼 쓴다.
   5. **에이전트 자기 상태(`self`)**: 수집기 내부 텔레메트리(127.0.0.1:`telemetry_port`, 기본 8888, 설치 플래그 `--telemetry-port`, level basic)를 `prometheus` 수신기가 30초마다 읽은 것. 0.166.0 실제 이름: `otelcol_exporter_queue_size`·`otelcol_exporter_queue_capacity`(`exporter`·`data_type`) → `host_agent_queue_size`·`_capacity`·`_percent`(`exporter`·`signal`=metrics·logs·traces), `otelcol_exporter_send_failed_{metric_points,log_records,spans}` → `host_agent_send_failed{signal}`, `otelcol_receiver_refused_{…}` → `host_agent_refused{signal}`(누적값의 증가량을 내보내기·수신기·오류 종류에 걸쳐 합한 counter, `server.address`·`error.type` 등은 시리즈 구분에만 쓰고 저장하지 않음), `otelcol_process_memory_rss` → `host_agent_memory_bytes`, `otelcol_process_uptime` → `host_agent_uptime_seconds`. `_total` 접미사와 단위 접미사(`_bytes`·`_seconds`)도 받는다. 그 밖(`otelcol_exporter_sent_*`·`up`·`scrape_*` 등)은 무시. 내보내기 이름 `[A-Za-z0-9_./-]{1,64}`, 호스트·요청당 16개. 템플릿 `host_agent_log_queue_filling`·`host_agent_send_failing`(2.3).
   6. **설정 표지**: 모든 파이프라인(로그 포함)의 리소스 `argos.settings.version`(`0` 또는 `[1-9][0-9]{0,9}`, ≤ 2^31−1)·`argos.settings.mode`(`remote`·`local`)를 호스트 추적기가 받아(형식이 틀리면 버림) 바뀐 것만 추적기 기록 스레드에서 `HostSettingsService.observeReported`(11.7)로 넘긴다. `host_agent_sync.reported_*`의 기록은 설정 서비스 하나다(V053은 열을 더하지 않음).
   7. **API**(VIEWER, 호스트 가시성, 볼 수 없는 호스트 404): `GET /api/v1/hosts/{entityId}/processes?at=&sort=cpu|memory`(`at` 이하 2분 안의 가장 새 스크레이프, 기본 지금, 최대 100행, 정렬 기본 cpu, `snapshot_at`이 없으면 null), `GET /api/v1/hosts/{entityId}/checks`(지난 12시간에 값이 있는 검사마다 up·status·duration_ms·last_at·since(현재 상태가 시작된 분: 창 안의 마지막 변화, 변화가 없으면 검사의 첫 값. 창 시작부터 값이 있었고(앞쪽 공백은 stale 3분까지 허용) 바뀐 적이 없을 때만 창 시작과 `since_window_start` true. FIX2 2026-12-15: 그전에는 새 검사도 창 시작이라 화면이 "More than 12 hours"였다, T-SV-879·880)·stale(3분 동안 값 없음)), `GET /api/v1/hosts/{entityId}/agent-health`(대기열별 크기·용량·%, 지난 1시간 신호별 `send_failed_1h`·`refused_1h`, 메모리, 가동 시간, 5분 안에 자기 상태가 왔는지 `reporting`). 프로세스·검사·내보내기 이름은 `x-argos-untrusted`.
   8. **화면(HA-UI 2026-12-14)**: 호스트 화면(호스트 에이전트가 있을 때) "에이전트 상태"(메모리·가동 시간·신호별 송신 포기·수신 거부 1시간, 대기열 표의 80% 이상 노랑, 5분간 자기 지표가 없으면 경고), "상위 프로세스"(CPU·메모리 정렬, 시각 선택 8일 안·지금, 스크레이프 시각, 이름만), "HTTP 검사"(이름·정상/실패/결과 없음·마지막 상태(0은 응답 없음)·소요·이후(창 전체면 12시간 넘게)·마지막 결과). 사용자 지표는 따로 화면 없이 지표 탐색·대시보드에서 `custom_*`로 본다.

13. **원격 수집 설정·새 파이프라인: 호스트 쪽(C-342, C-343 렌더링, C-344, HA-AGENT 2026-12-14)**
   1. **공유 라이브러리** `deploy/host-agent/lib.sh`(POSIX sh, 호스트에는 `/opt/argos-host-agent/lib.sh`, root 0644): 옵션 검사(`ha_option`)·정규형 줄(`ha_option_lines`, 서버 `HostSettingsOptions`와 같은 순서)·설정 본문 읽기(`ha_parse_settings`)·로컬 정책(`ha_policy_*`)·설치 정보(`install.conf`)·렌더러(`ha_render`, awk)를 한 곳에 두고 `install.sh`와 동기화 스크립트가 함께 쓴다. 서버 데이터는 **실행하지 않는다**: 줄마다 첫 공백 앞이 옵션 이름, 뒤가 값이고, `eval`·명령 치환·글로브 펼침 없이 문자열로만 검사한다(스크립트 전체 `set -f`). 값은 렌더러에서 YAML 작은따옴표 안에만 들어가고 템플릿 지시어(`#@IF`·`#@EACH`)는 템플릿 파일에서만 읽는다. 목록 안 치환 순서는 전역 값 먼저, 항목 값 나중(11.11과 같음).
   2. **본문 규칙**(`ha_parse_settings`): ≤ 64 KiB·≤ 300줄·줄 ≤ 1,024바이트, NUL·CR·탭 거부, 첫 줄 `# argos-host-settings 1` 필수, `# version <n>`(0 또는 `[1-9][0-9]{0,8}`) 정확히 1번, `# profile <name>`은 표시용, 그 밖의 `# ` 머리줄과 빈 줄은 무시. 설치 옵션(공유 계약의 원격 금지 목록과 `--settings-file`)은 "this installation option is set by install.sh on the host, never by the Argos server"로 본문 전체를 거부, 모르는 옵션도 거부. 오류 문구는 `line <n> (--<option>): ...`(표준 오류, 상태 보고 사유 ≤ 500자).
   3. **설치 플래그**: `--api-url <url>`(https, http는 `--plaintext`일 때만, 사용자 정보·질의·조각 없음, 끝의 `/` 제거, ≤ 512), `--remote-settings on|off`(off면 `--api-url`이 있어도 로컬 모드), `--allow-log-root <dir>`(반복, 절대 경로, 고정 거부 경로 밖), `--allow-log-pattern <glob>`(반복, 와일드카드만인 패턴 거부), `--deny-remote logs|journald|process|http_check|custom_metrics`(반복), `--telemetry-port <port>`(수집기 자기 메트릭을 듣는 127.0.0.1 포트, 1024~65535, 기본 8888, 4317·4318 거부. 8888을 다른 프로그램이 쓰는 호스트용. 원격 금지 목록에 더했고 정책 `telemetry_port`에 기록, `--upgrade`는 정책에서 그대로 읽는다. PM 후속 2026-12-14), `--upgrade`(`--package`·`--download`와 함께만), `--settings-file <f>`(`--print-config --api-url`과 함께만: 원격 본문이 만드는 설정 출력, 서버 미리보기와 같은 결과). 원격 모드에서 수집 옵션은 설치 때 거부한다("with --api-url the collection options come from the host's collection profile on the Argos server ..."). 로컬 모드에서 정책 플래그는 WARN 1줄(정책 파일에는 쓰지만 쓰이지 않음).
   4. **로컬 정책** `/etc/argos-host-agent/policy`(root:root 0644, 한 줄에 `<키> <값>`): `remote_settings on|off`, 기능 스위치 `logs`·`journald`·`process`·`http_check`·`custom_metrics`(기본 on, `--deny-remote`가 off), `log_root <dir>`(기본 `/var/log /opt /srv /data /app /apps /home` + `--allow-log-root`), `log_pattern <glob>`(기본 `*.log *.out *.err *.txt *_log *access_log* catalina.*` + `--allow-log-pattern`), `telemetry_port <port>`(기본 8888, 원격 설정이 바꿀 수 없는 호스트 값. 줄이 없는 옛 정책은 8888). 읽을 때 다시 검사하고 틀리면 닫힌 쪽(fail closed: 동기화가 아무것도 적용하지 않고 사유를 보고). 원격 로그 경로(`--log`·nginx 로그)는 (a) 고정 거부 목록(`/etc/shadow*`·`/etc/gshadow*`·`/root`·`/proc`·`/sys`·`/dev`·`/run`·에이전트 디렉터리 3개·`*/.ssh/*`·`/var/log/{btmp,wtmp,lastlog,faillog}*`·이름 `*.pem *.key *.p12 *.jks *.keystore`) 밖, (b) 어떤 `log_root` 아래, (c) 파일 이름이 `log_pattern`에 맞거나 `/var/log` 바로 아래의 확장자 없는 이름(`messages`·`secure`)이어야 한다. 파일 이름 부분(글로브일 수 있음)은 문자열 그대로 `log_pattern`에 맞춰 본다. 원격 경로는 `[...]`을 쓸 수 없다(`*[access_log]*`는 문자열로는 `*access_log*`에 맞지만 거의 모든 이름에 맞는 우회): 그러면 `*`·`?` 밖의 글자는 글자 그대로라 패턴의 글자 부분(`.log` 접미사 등)이 실제 파일 이름에도 요구된다(`app-*.log` 허용, `*`·`*.conf` 거부). `**`·`?`가 `.ssh` 같은 거부 디렉터리에 닿는 경우는 수집기 `exclude`(5)가 막는다. 정책 요약(상태 보고 `policy`)은 `logs=..,log_roots=<쉼표 목록>,journald=..,process=..,http_check=..,custom_metrics=..,caps=full|none`, 500자 안으로 뿌리 목록을 자른다.
   5. **템플릿 차단 목록**: 세 `file_log` 수신기의 `exclude`에 고정 거부 경로(`/opt/argos-host-agent/**`·`/root/**`·`**/.ssh/**`·`**/*.pem`·`*.key`·`*.p12`·`*.jks`·`*.keystore` 추가)를 둔다. 정책 검사는 글로브의 앞부분만 보므로(`/home/**/*.log`) 펼친 결과가 `.ssh` 아래에 닿는 경우를 수집기 쪽 `exclude`가 막는다(실제 수집기 시험 T-SV-871에서 `.ssh/id.log` 줄 0).
   6. **동기화 스크립트** `argos-host-agent-sync`(POSIX sh + curl, `/opt/argos-host-agent/bin/`, root 0755)와 유닛 `argos-host-agent-sync.service`(Type=oneshot, 에이전트 사용자·그룹, 토큰은 수집기와 같은 `EnvironmentFile`, `UMask=0077`, `NoNewPrivileges`·`ProtectSystem=full`·`ProtectHome=yes`·`PrivateTmp`·`PrivateDevices`·`CapabilityBoundingSet=`, 정식 유닛은 `StateDirectory`·`ProtectKernelTunables`·`ProtectControlGroups`·`RestrictAddressFamilies=AF_UNIX AF_INET AF_INET6`, 300초 제한)·`.timer`(`OnBootSec=30s`, `OnUnitActiveSec=60s`, 정식 유닛은 `RandomizedDelaySec=10`). 설치 직후 `systemctl start --no-block`으로 한 번. root로 실행하면 거부(종료 2). 흐름:
      1. `install.conf`·정책을 다시 읽어 검사(로컬 모드거나 `remote_settings off`면 아무것도 하지 않고 종료 0). 잠금 디렉터리 `sync/lock`(pid, `/proc/<pid>` 없으면 낡은 잠금으로 치움), 백오프 `sync/next`(오류마다 60초에서 두 배, 최대 3,600초, 성공하면 지움).
      2. `GET {api}/api/v1/host-agent/settings?host=<uname -n 소문자>[&instance_id=<IMDSv2 id, 캐시>]`, 헤더 `Authorization: Bearer`(curl `-K -`로 표준 입력, 명령줄·환경·로그에 토큰 없음), `If-None-Match`(마지막으로 본 ETag), `User-Agent: argos-host-agent-sync/1`. `--proto =https`(평문 설치는 `=http,https`), 리다이렉트 따르지 않음, 연결 10초·전체 30초, 응답 ≤ 64 KiB. CA: `--ca-file`이 있으면 먼저 그 CA, TLS 검증 실패(curl 35·60·77)면 시스템 신뢰로 한 번 더.
      3. 304: 바뀐 것 없음. 1시간마다 `unchanged`를 보고(같은 버전 거부 상태면 `rejected` 재보고). 401·403·404·429(`Retry-After` 10~86,400초 지킴)·5xx·연결 실패는 사유를 로그에 남기고 백오프. ETag는 `"[A-Za-z0-9._-]{1,100}"`만 받는다.
      4. 200: 하위 셸에서 본문 읽기 → 정책 검사(`HA_POLICY=1`) → 로그 파일 수 ≤ 500 → 설치 템플릿으로 렌더(`argos.settings.version` = 본문 버전, `argos.settings.mode` = remote) → 지금 설정과 같으면 보고만 → **포트 검사**(11) → `otelcol-contrib validate` → 다르면 `config.yaml.new` → `config.prev`로 지금 것 보관 → `mv`로 원자 교체.
      5. 수집기에 `SIGHUP`(`systemctl show -p MainPID`의 pid. 0.166.0은 같은 프로세스에서 설정을 다시 읽는다: T-SV-872). 30초 안에 새 설정의 텔레메트리 포트(127.0.0.1:`telemetry_port`, 기본 8888)의 `target_info`에서 새 `service_instance_id`가 보이고 5초 뒤에도 그대로면 성공(되돌릴 때는 이전 설정의 포트를 본다). 아니면(새 설정이 validate는 통과했지만 시작에 실패해 프로세스가 끝남 등) `config.prev`를 되돌리고 다시 HUP(죽었으면 systemd `Restart=always`가 이전 설정으로 띄움), 사유 "the collector did not run with the new configuration (rolled back; ...)".
      6. `POST .../settings/status`(줄 `host`·`version`·`state`·`reason`·`agent`(수집기 버전)·`sync`(1)·`mode remote`·`policy`·`os`(os-release `NAME VERSION_ID`, ≤ 128)). `version`은 **적용 중인 버전**(거부한 버전 번호는 사유 안에만): 서버가 거부를 "제공한 프로필·버전" 쪽에 기록하므로 맞다(11.6).
      7. **정책이 좁아질 때**: 렌더 입력(라이브러리·템플릿·`install.conf`·정책의 cksum, `applied-render`)이 바뀌면 304여도 다시 렌더한다. 지금 버전이 새 정책에서 거부되면 설치 기본(버전 0, 수집 옵션 없음)으로 내려가 적용하고 `rejected`를 보고한다(넓은 권한으로 받은 로그를 계속 읽지 않도록). 정책이 다시 넓어지면 다음 확인에서 그 버전으로 돌아간다(T-SV-864).
   7. **새 파이프라인과 표지**(템플릿 `config.yaml.tmpl`, 서버 복사본 바이트 동일): 모든 리소스에 `argos.settings.version`(로컬 0)·`argos.settings.mode`. `metrics/top`(`--top-processes n`, `host_metrics/top` process 스크레이퍼 30초, `process.cpu.utilization`·`process.memory.usage`만, exe·user 오류 무시, 리소스 `argos.pipeline=top`·`argos.top.limit=n`(서버 HA-DATA가 n으로 읽음, 공유 계약에 더한 속성), `transform`이 `process.pid`·`process.parent_pid`·`process.command*`·`process.owner`·`process.executable.path`를 지우고 실행 파일 이름이 없으면 `process.command`의 기본 이름). `metrics/check_<id>`(`http_check/<id>` 수신기 하나씩, 30초·10초·GET, `transform`이 점 속성 `argos.check=<이름>`을 넣고 `http.url`과 `error.message`(0.166.0은 URL을 담음)를 지움, 리소스 `argos.pipeline=check`). `metrics/custom`(`otlp` 수신기 gRPC `127.0.0.1:4317`·HTTP `127.0.0.1:4318`, `statsd/argos_custom` UDP `127.0.0.1:<port>`·15초 집계, `transform`이 보낸 쪽 리소스의 `host.*`·`os.*`·`cloud.*`·`argos.*`를 지운 뒤 감지기 값과 `argos.pipeline=custom`). `metrics/self`(항상: 내부 텔레메트리 `level: basic`, `127.0.0.1:<telemetry_port>` pull(기본 8888; 템플릿은 `#@IF TELEMETRY_PORT`·`#@IFNOT TELEMETRY_PORT` 두 갈래. `install.sh`·동기화는 전역값 `TELEMETRY_PORT`를 정책 값(기본 8888)으로 늘 주고, 서버 렌더러도 WRAP 2026-12-15부터 같은 갈래로 생성기의 `telemetry_port`(기본 8888)를 준다. 8888이면 두 갈래 출력이 같아 기존 골든은 그대로이고, 골든 `telemetry`(`--telemetry-port 18888`)가 두 렌더러의 같은 출력을 묶는다: T-SV-786), `prometheus/argos_self` 30초, `filter`가 `otelcol_` 밖을 버림, `argos.pipeline=self`. `basic`에 HA-DATA가 읽는 이름이 전부 있다: `otelcol_exporter_queue_size`·`_capacity`·`otelcol_exporter_send_failed_metric_points`·`otelcol_receiver_refused_metric_points`·`otelcol_process_memory_rss`·`otelcol_process_uptime`). 수신기 이름 `otlp`(유형 이름 그대로)는 T-SV-751의 `otlp/` 금지 문자열과 겹치지 않게 고른 것이다.
   8. **능력·유닛**: 원격 모드는 정책이 허락할 수 있는 것을 설치 때 준다(process → `CAP_SYS_PTRACE`·`CAP_DAC_READ_SEARCH`, logs → `CAP_DAC_READ_SEARCH`, journald → `systemd-journal` 그룹이 있으면). 로컬 모드는 지금처럼 옵션대로. `--top-processes`는 능력이 필요 없다(0.166.0에서 다른 사용자 프로세스의 이름·CPU·RSS를 능력 없이 읽음을 컨테이너에서 확인). 준 능력마다 WARN 1줄. 상태 디렉터리 `/var/lib/argos-host-agent`는 늘 만든다(0700, 에이전트): 원격 설정 `config.yaml`(에이전트 0640: 동기화가 바꾸므로 원격 모드 설정만 여기), `sync/`(0700: ETag·적용 버전·렌더 id·`config.prev`·백오프·마지막 보고).
   9. **업그레이드**(C-344 (1)): `install.sh --upgrade --package <f>`(또는 `--download`)는 `install.conf`·정책·토큰·(로컬) `options`를 그대로 읽어 바이너리·`lib.sh`·템플릿·동기화 스크립트·유닛을 바꾼다. 로컬 모드는 저장한 옵션으로 다시 렌더, 원격 모드는 지금 설정을 두고 다음 동기화가 새 렌더 id로 다시 렌더. rpm ↔ tar.gz 전환도 받는다. 설치 기록이 없으면 종료 2.
   10. **OS**(C-344 (3)): Rocky·RHEL·Alma 8·9, Amazon Linux 2023(rpm), Ubuntu 22.04·24.04·Debian 12(tar.gz, 원격 설정은 curl 필요: 없으면 종료 1과 안내), Amazon Linux 2(systemd 219). systemd < 235면 **호환 유닛**: `StateDirectory`·`AmbientCapabilities`·`RandomizedDelaySec`·`MemoryMax` 대신 `MemoryLimit=256M`, `CapabilityBoundingSet=`(능력 0), 상태 디렉터리는 설치 스크립트가 만든다. WARN "systemd N has no ambient capabilities (Amazon Linux 2): ...", 정책 요약 `caps=none`. 그 밖의 배포판은 WARN 후 진행.
   11. **포트 검사**(PM 후속 2026-12-14): 수집기가 듣는 포트(텔레메트리 TCP, `--custom-metrics-otlp`면 TCP 4317·4318, `--custom-metrics-statsd`면 그 UDP 포트, 모두 127.0.0.1)를 다른 프로세스가 쥐고 있으면 0.166.0은 "address already in use"로 끝나고 systemd가 5초마다 다시 띄운다(T-SV-876). 그래서 `install.sh`는 **아무것도 바꾸기 전에**, 동기화는 **교체 전에** 검사한다. 포트 목록은 렌더한 설정에서 읽는다(`ha_config_ports`: 템플릿의 세 줄 모양). 듣는 소켓은 `ss -ltnp`·`ss -lunp`(있으면), 없거나 실패하면 `/proc/net/tcp`·`tcp6`(LISTEN `0A`)·`udp`·`udp6`(`07`). 127.0.0.1·0.0.0.0·`::`·`::ffff:127.0.0.1`·`::ffff:0.0.0.0`에 묶인 것만 충돌로 센다(127.0.0.2·`::1`·다른 주소는 같은 포트여도 묶을 수 있다. `::`는 IPv6 전용일 수도 있지만 보수적으로 센다). 주인 판정: ss가 보여 준 pid에 수집기 `MainPID`가 있으면 우리 것. pid가 없으면 소켓 inode가 `/proc/<MainPID>/fd`에 있는지(root는 늘 읽는다). 둘 다 알 수 없으면(동기화는 에이전트 사용자라 능력을 가진 수집기의 fd를 못 읽는다) 수집기가 돌고(`MainPID` ≠ 0) **지금 설정이 그 포트를 듣고 있을 때만** 우리 것. 결과: 설치는 종료 1과 "port <n>/<tcp|udp> on 127.0.0.1 is in use by another process; ..."(텔레메트리면 "choose a free port with install.sh --telemetry-port <1024 to 65535>", OTLP·StatsD면 그 옵션). 동기화는 같은 문구로 `rejected`(지금 설정 유지, 되돌릴 것이 없다). 포트 충돌은 호스트 사정이라 다른 거부와 달리 본 ETag·렌더 id를 기억하지 않아 1분마다 다시 받아 검사하고, 같은 사유는 1시간에 한 번만 다시 보고한다. 포트가 비면 다음 확인에서 적용된다(T-SV-875). 검사와 시작 사이의 경합은 6.5의 되돌리기가 맡는다.
   12. **시험**(T-SV-860~876, 18 부록 A): 설치 시험(`host-agent-install.test.sh`: Rocky 9·8, AL2023, AL2 사용자 영역, Ubuntu 22.04·24.04, Debian 12, Alpine 렌더 전용, 이미지 다이제스트 고정)에 원격 모드·정책·업그레이드·호환 유닛 경우, 동기화 왕복(`host-agent-sync-cases.sh` + 시험 안의 가짜 설정 서버 `fake-settings-server.py`: ETag·304·429·403·401·백오프·거부 → 롤백·정책 축소·HTTPS CA/시스템 신뢰, Rocky 9·8·AL2023·AL2), 실제 otelcol-contrib 0.166.0(`host-agent-collector.test.sh`: 골든 9개(WRAP 2026-12-15에 `telemetry` 추가) validate 경고 0, 싱크 수집기로 보낸 데이터 검사, SIGHUP 재적용, 8888을 다른 프로세스가 쥔 네임스페이스에서 기본 설정은 끝나고 `--telemetry-port 18888` 설정은 돈다, FIX2: `--log` 파일 6개의 Java 스택이 한 항목·보통 줄과 nginx 줄은 줄마다 T-SV-877). 포트 후속: `--telemetry-port` 옵션·정책·렌더(T-SV-873), 설치의 포트 검사(T-SV-874: 실제 소켓으로 `/proc` 경로, 가짜 ss로 ss 경로, 다른 루프백 주소·IPv6 와일드카드·MainPID), 동기화의 포트 검사(T-SV-875, 가짜 수집기 `fake-collector.py`가 설정대로 포트를 실제로 연다).
   13. **화면(HA-UI 2026-12-14)**: 설치 안내의 원격 모드가 이 절의 설치 플래그(3)를 만든다. 업그레이드(9)는 `sudo sh install.sh --upgrade --package <otelcol-contrib rpm>` 한 줄, OS(10)는 지원 OS 표(Amazon Linux 2 행에 능력 없음·256 MB·`caps=none`), 포트(11)는 "에이전트 지표 포트" 칸(`--telemetry-port`, 1024~65535, 4317·4318 제외, 두 모드 모두 생성기 `telemetry_port`로 보내 명령·설정이 서버 응답 그대로, 3.3.11.9)과 127.0.0.1 포트 안내. 호스트가 보고한 정책(4)은 호스트 화면 설정 카드의 칩으로 보인다. 시험 T-UI-677~709(18 부록 A.53).

### 3.4 앱 없는 알림의 장애 연결 (C-337)

1. **대상**: 앱이 없는 알림 전이(`metric_query` 규칙과 앱 없는 서버 규칙. Argos 자기 규칙 `argos_*`는 제외).
2. **붙이기·선언**: 새 FIRING은 같은 규칙의 알림이 붙어 있는 열린 장애에 붙는다(브로커 3대가 같은 규칙으로 다운 → 장애 1건). 없고 규칙이 `declare_incident = on_critical`이고 critical이면 선언한다(SEV2, source `auto`). 제목은 `규칙 이름: 그룹`(예: `Kafka broker down: kafka_cluster=orders-msk, kafka_broker=2`, 128자 상한).
3. **받는 곳(담당자)**: 엔진이 그 FIRING을 실제로 보낸 채널과 팀(규칙 채널 + 라우팅 정책 + 그룹 엔터티의 `team` 태그 팀)을 `AlertTransition`에 실어 넘기고, 선언된 장애의 채널(`incident_channels`)·팀(`incident_teams`, PG V046)이 된다. 장애 알림(`IncidentNotifier`)은 장애 팀의 알림 설정(C-284 (5))을 앱 소유 팀과 같은 방식으로 쓴다. 영향 엔터티를 맡은 팀(직접 배정 또는 그 위에서 도는 앱의 팀)은 알림 설정이 그 심각도를 받지 않아도 장애 팀에 든다(구현 메모: 장애를 볼 수 있어야 하므로, 팀 최대 20).
4. **보이는 사람**: 앱 없는 장애는 관리자, 모든 앱을 보는 사용자, 그 장애 팀의 구성원. 그 장애에 붙은 앱 없는 알림도 팀 구성원이 진행 중 알림·알림 이력·자동 증거에서 보고, operator 이상은 확인(ACK)한다(ADR-0011 C-339 (8)). 장애에 붙지 않은 앱 없는 알림과 앱 없는 묵음 만들기는 여전히 모든 앱 범위만.
6. **알림 제목**(C-341 (3)): 앱 없는 알림의 웹훅·메일·Slack·Teams·Telegram·SNMP 제목 끝은 `- server`가 아니라 대상이다. 대상은 그룹 값을 group-by 순서로 ` / `로 이은 것(env·`db_entity` 제외, 120자): `[CRITICAL] FIRING: Kafka cluster unreachable - orders-kafka`, `Consumer lag high - orders-kafka / billing / orders`. 묶음 알림은 최대 3개 뒤 "and N more". Argos 자기 알림은 그대로 `server`.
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
| `POST /api/v1/logs/search`·`/export`·`/histogram`, `GET /api/v1/logs/facets`(3.3.10.9), 앱 로그 경로의 `source`·`file` 필터 | LOGS-HOST | 보는 앱 + 보는 호스트 |
| `GET/POST /api/v1/admin/host-agents/tokens`(만료·`no_expiry`·`teams`, 목록에 팀·active 호스트 수), `DELETE .../{id}`, `GET /api/v1/admin/host-agents`(보고 상태·버전·묶인 토큰 `token_id`·`bound_at`), `PUT /api/v1/admin/host-agents/{entityId}`(retire), `POST /api/v1/admin/host-agents/{entityId}/rebind`(3.3.9.2), `GET /api/v1/admin/host-agents/config`, `GET/PUT /api/v1/admin/teams/{teamId}/entities?kind=host`(3.3.9.4) | HOST | 관리자 |
| `GET/POST /api/v1/admin/host-agents/profiles`, `GET/PUT/DELETE .../profiles/{profileId}`, `POST .../profiles/preview`, `PUT /api/v1/admin/host-agents/profile-assignments`, `PUT /api/v1/admin/host-agents/tokens/{tokenId}/default-profile`, 설정 생성기의 `api_url`·정책 플래그·`profile_id`(3.3.11) | HA-SETTINGS | 관리자 |
| `GET /api/v1/host-agent/settings`, `POST /api/v1/host-agent/settings/status`(3.3.11.5) | HA-SETTINGS | 호스트 토큰 Bearer만, 세션·쿠키 없음 |
| `GET /api/v1/hosts/{entityId}/log-sources`(3.3.11.8), 호스트 목록·상세의 `agent_outdated`·`settings` | HA-SETTINGS | 호스트 가시성 |
| `GET /api/v1/hosts/{entityId}/processes`·`/checks`·`/agent-health`(3.3.12.7) | HA-DATA | 호스트 가시성, 프로세스는 `host_processes`(8일) |

- 화면(인프라 영역, UI 갈래): `hosts`(호스트 목록: 상태·CPU·메모리·디스크 최댓값·출처·태그 필터), `hosts/:entityId`(차트·파일시스템·프로세스·EC2 사실·실행 중 인스턴스·열린 알림), `kafka`(클러스터 목록), `kafka/:entityId`(브로커·토픽 유입·컨슈머 그룹 지연 표. 그룹 표의 "상태" 칸은 Kafka 그룹 상태 문자열만 한 줄로 두고 멈춤·멤버 없이 지연은 따로 "진행" 칸에 둔다(두 줄이 고정 행 높이를 넘치던 문제, C-345 (3)). 등록 클러스터에 닿지 않는 동안 브로커는 마지막 스냅숏의 "up"이 아니라 "알 수 없음"과 마지막 확인 시각, API `up`·`brokers_up` null, C-341 (4)), `kafka/:entityId/groups/:groupEntityId`. 관리: `admin/integrations` 안에 AWS 계정·Kafka 클러스터·호스트 에이전트(토큰(조직·만료·묶인 호스트 수·기본 프로파일)·수집 프로파일(빌더·미리보기·버전·할당)·보고 상태(설정 상태·Outdated)·묶인 토큰과 다시 묶기·설치 안내(로컬/원격 모드, 로그 옵션, `--telemetry-port`, 방화벽, 업그레이드, 지원 OS), 3.3.11.12) 탭, 조직 관리의 "호스트" 탭(`?kind=host`). 호스트 하나의 "로그 보기" → 전체 로그 `/logs?host=<id>`(C-340, LOGS-UI). 호스트 목록의 설정·에이전트 칸과 호스트 하나의 설정·에이전트 상태·상위 프로세스·HTTP 검사·로그 원천 카드(호스트 에이전트가 있을 때, 3.3.11.12·3.3.12.8, HA-UI). 장애 상세의 영향 대상.

## 5. 보안·개인정보 (06에 더함)

| ID | 요구 |
|---|---|
| SEC-140 | Kafka 수집은 AdminClient의 메타데이터·오프셋·그룹 조회만 한다. 레코드를 읽거나 쓰는 클라이언트를 만들지 않고, 오프셋을 바꾸는 호출(`alterConsumerGroupOffsets`·`deleteRecords` 등)을 쓰지 않는다(ArchUnit + 단위 시험) |
| SEC-141 | AWS 호출은 3.1.2의 읽기 전용 목록만(ArchUnit). 비밀 키·Kafka 비밀번호는 `SecretField` 봉투, 응답·로그·진단 번들·감사 기록에 평문 0 |
| SEC-142 | OTLP 수신은 호스트 토큰 없이 거부(UNAUTHENTICATED), 앱 토큰으로도 거부. 크기·속도 상한(3.3.2)을 압축 해제 전후로 지킨다(gzip 폭탄). C-339: 인증 실패는 Java 수집기와 다른 OTLP 전용 주소 계수기(알려진 폐기·만료 토큰은 주소에 세지 않음), 호스트는 처음 토큰에 묶임(다른 토큰 보고 거부·감사), 토큰별 새 호스트·호스트·점·라벨 상한과 메트릭 저장의 출처별 몫(3.3.9.3), 만료 기본 365일. C-340: OTLP 로그도 같은 인증·묶기·호스트 상한, 요청당 레코드 10,000, 토큰별·호스트별 초당 줄·바이트, 호스트당 요청 속도, 서버 로그 큐(3.3.10.3). 거부는 이유별로 센다 |
| SEC-143 | 프로세스 명령줄·인자·소유자·pid를 저장·로그하지 않는다(시드 센티널 grep 0). `--process`가 주는 두 능력은 설치 출력과 문서에 경고(C-339 (5)). C-340: 호스트 로그는 C-280 서버 마스킹(비밀 키 값·Bearer·argos 토큰·이메일·카드·주민번호·전화·JWT, IP 모드)을 메시지·스택·속성 값에 적용, nginx remote user·질의 값·리퍼러 질의는 저장하지 않음, 클라이언트·업스트림·X-Forwarded-For 주소는 IP 모드, 저널은 `MESSAGE`·`PRIORITY`·`SYSLOG_IDENTIFIER`·`_SYSTEMD_UNIT`만(호스트에서 버림), 에이전트 토큰·상태 디렉터리와 `/etc/shadow*`는 읽지 않음. `CAP_DAC_READ_SEARCH`는 설치 출력과 문서에 경고. 호스트 로그는 호스트 엔터티를 보는 사람에게만(팀), 개인정보 삭제는 속성 값까지. C-343: 상위 프로세스는 실행 파일 이름과 수치만(pid·명령줄·경로·소유자는 서버가 버림), HTTP 검사의 URL은 저장하지 않는다(`http.url`은 에이전트가 지우고 서버는 `httpcheck.error`의 메시지를 읽지 않음), 시드 센티널 grep 0(T-SV-826) |
| SEC-144 | 앱 없는 장애는 3.4.4의 사람에게만 보인다(목록·상세·타임라인·WS) |
| SEC-145 | 원격 수집 설정 끝점(3.3.11.5)은 호스트 토큰만(쿠키·세션 없음, `no-store`, CSRF 면제는 Bearer가 있는 상태 보고 한 경로), 묶기·상한은 OTLP와 같다. 프로필에는 원격 옵션만(설치 옵션·고정 거부 경로는 저장 전에 거부), 호스트는 로컬 정책으로 다시 거른다. 변경·지정·거부는 감사 |

데이터 분류표(02)에 더할 것: EC2 태그(운영자 매핑 키만 엔터티 태그로, 나머지는 저장 안 함), 호스트 이름, 파일시스템 마운트 경로, 네트워크 인터페이스 이름, 감시 프로세스 이름, Kafka 토픽·그룹 이름(업무 이름일 수 있음, 마스킹 안 함, 관리자 제외 규칙으로 뺄 수 있음). C-340: 호스트 로그 줄(메시지·스택, 마스킹), 원천·파일 경로, 속성(nginx 요청 경로·상태·시간·업스트림, 클라이언트·XFF 주소(IP 모드), User-Agent, 저널 유닛·식별자)(02 데이터 분류표에 반영).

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
| LOGS-HOST(C-340, C-341 (5)) | 3.3.9.7·3.3.10 | V051(호스트 다운 억제에 `nginx_5xx_rate`), CH V011(`logs` 열) | T-SV-750~769(쓴 것: 750~769) |
| LOGS-UI(C-339 (3), C-340, C-341 (1)) | 3.3.9.2·3.3.9.4·3.3.10 화면, 4장 | — | T-UI-660~679(쓴 것: 660~676) |
| HA-SETTINGS(C-342 서버 쪽, C-343 (5), C-344 (2), C-345 (1)) | 3.3.11 | V052(수집 프로필·버전·호스트 지정·토큰 기본·동기화 상태) | T-SV-770~799(쓴 것: 770~789, 790~797. 785~788은 WRAP, 789는 LOCAL-VIEW-2) |
| HA-DATA(C-342 표지, C-343 (1)~(4)) | 3.3.12 | V053(호스트 다운 억제에 `http_check_down`·에이전트 자기 상태 템플릿 2종), CH V012(`host_processes`) | T-SV-800~839(쓴 것: 800~816, 820~827) |
| HA-AGENT(C-342, C-343 렌더링, C-344) | 3.3.13, `deploy/host-agent` | — | T-SV-860~879(쓴 것: 860~876, 873~876은 포트 후속. 브리프의 770~799는 HA-SETTINGS가 먼저 씀) |
| FIX2(2026-12-15: Java 스택 한 항목, 새 검사 since, 대기열 단위, 사용자 지표 예약 태그 문서) | 3.3.10 (2)·(4), 3.3.12 (4)·(7) | — | T-SV-877~899(쓴 것: 877~880), T-UI-702a |

- 쓰지 않은 번호는 PM이 통합 때 다시 매긴다. ClickHouse 마이그레이션은 필요 없다(`metric_point` 재사용).
- PM이 먼저 둔 것: PG V045(엔터티 종류 3개), `EntityKind` 3종, `MetricTags.RESERVED` 3개와 그 값(카탈로그가 계산: 클러스터 이름·브로커 id·그룹 id, 브로커·그룹은 클러스터 태그·env 상속), 엔터티 가시성(호스트·클러스터는 배정 팀, 브로커·그룹은 클러스터를 따름), 템플릿 틀 `InfraTemplateParts.one`과 갈래별 빈 클래스 `HostTemplates`·`AwsTemplates`·`KafkaTemplates`(카탈로그에 연결됨). 템플릿 본문은 갈래가 채운다.

## 8. 가정과 미결

1. (가정) Argos 서버에서 EC2 호스트(9100 수신)·MSK 브로커(AdminClient)까지 네트워크가 열려 있다. MSK 브로커에 닿지 않으면 CloudWatch 경로만으로 MSK를 본다(토픽별 흐름 멈춤은 클러스터 합으로만).
2. (가정) 사내 MSK 인증 방식은 모른다: IAM·SCRAM·TLS·평문을 다 받는다.
3. (미결) 사내 호스트·클러스터 수. 6장은 가정치.
4. (뒤로) 브로커 JMX(요청 지연·ISR 축소율·네트워크 처리기 유휴율), Windows 호스트, Argos 전용 Collector 빌드, CloudWatch Metric Streams. nginx·파일 로그는 C-340(3.3.10).
5. (가정, C-340 구현) 호스트 로그 디스크 큐가 가득 차면 업스트림 수집기는 오래된 것을 버리지 못하고 읽기를 멈춘다. 그래서 "넘치면 오래된 것부터 버리고 셈" 대신 "읽기 멈춤, 유실은 logrotate가 읽지 않은 파일을 지울 때뿐(서버는 셀 수 없음)"이다. 버리고 세는 동작이 꼭 필요하면 Argos 전용 수집기 빌드(v1.x)의 몫. PM 확인 필요.
6. (가정, C-340 구현) 호스트 로그의 IP 모드는 앱이 없어 서버 기본값을 쓴다. 호스트 필터는 그 호스트의 Java 인스턴스 줄을 포함하지 않는다(뒤로).
7. (가정, C-343 구현) 상위 프로세스 수 n은 리소스 속성 `argos.top.limit`(1~50)로 받는다(공유 계약에 없던 속성, HA-AGENT가 `--top-processes` 값을 넣는다). 없으면 20(Default 프로필과 같음). 서버는 받은 프로세스 전부에서 다시 고르므로 에이전트가 미리 거르지 않아도 된다.
8. (가정, C-343 구현) 수집기 텔레메트리의 로그 대기열 크기는 `file_storage` 대기열이면 바이트(`sizer: bytes`, 용량 1 MiB 예)다. `host_agent_log_queue_filling`은 비율(%)로 보므로 단위와 무관하다. `otelcol_exporter_send_failed_log_records`는 0.166.0에서 로그 재시도가 끝없을 때 나타나지 않는다(재시도를 포기하지 않음): 이름은 같은 규칙으로 가정했다.
