# SPDX-License-Identifier: Apache-2.0
#
# Argos SNMP simulator test image (ADR-0011 C-307, docs/24 section 16.1, T-SV-355; development
# only, never shipped or published). snmpsim serves the self-generated recordings of
# test/ndm/recordings (one SNMPv2c community and one SNMPv3 context per built-in profile) with 13
# SNMPv3 users (6 authentication protocols, 6 privacy protocols with the Blumenthal and the Cisco
# key extension told apart, and one authNoPriv user); the net-snmp command-line tools send test
# traps and informs from the same image. Passphrases are given at run time (never baked in).
#
# Build context: test/ndm (see build.sh):
#   docker build -f test/ndm/snmpsim/Dockerfile -t argos-test/snmpsim:dev test/ndm
#
# Pinning: the base image by digest, the Python packages by version and SHA-256 (requirements.txt,
# pip --require-hashes, wheels only). net-snmp comes from the Debian archive of the pinned base.
FROM python:3.12.16-slim-bookworm@sha256:44cf1793efa7c7a476bb0f2cff81443f4a072c90c1cb127e2924933daa3e8c64

# net-snmp tools: snmpget, snmpwalk, snmpbulkwalk, snmptrap, snmpinform (BSD-style licences).
RUN apt-get update \
 && apt-get install -y --no-install-recommends snmp \
 && rm -rf /var/lib/apt/lists/*

COPY snmpsim/requirements.txt /tmp/requirements.txt
RUN pip install --no-cache-dir --disable-pip-version-check --only-binary=:all: --require-hashes \
      -r /tmp/requirements.txt \
 && rm /tmp/requirements.txt

RUN groupadd --gid 10001 snmpsim \
 && useradd --uid 10001 --gid 10001 --no-create-home --home-dir /nonexistent \
      --shell /usr/sbin/nologin snmpsim \
 && install -d -o 10001 -g 10001 -m 0755 /run/argos-snmpsim

# Recordings: the self-generated files only (Apache-2.0, every value invented).
COPY recordings/*.snmprec /usr/local/share/argos-snmpsim/data/
COPY snmpsim/argos-snmpsim.py /usr/local/bin/argos-snmpsim
# Modes after the copy, not COPY --chmod: that needs BuildKit (Testcontainers builds with the
# classic builder) and also gives the directories it creates mode 0444. Read-only recordings and
# start script, directories uid 10001 can list.
RUN chmod 0755 /usr/local/share/argos-snmpsim /usr/local/share/argos-snmpsim/data \
 && chmod 0444 /usr/local/share/argos-snmpsim/data/*.snmprec \
 && chmod 0555 /usr/local/bin/argos-snmpsim

LABEL org.opencontainers.image.title="argos-test-snmpsim" \
      org.opencontainers.image.description="Argos SNMP simulator for tests (synthetic recordings only)" \
      org.opencontainers.image.licenses="Apache-2.0"

USER 10001:10001
EXPOSE 1161/udp
ENTRYPOINT ["python3", "-I", "/usr/local/bin/argos-snmpsim"]
