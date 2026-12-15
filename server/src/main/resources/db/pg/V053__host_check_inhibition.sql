-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V053: the host agent's HTTP check and self-health templates join the
-- default inhibition of a host that stops reporting (docs/27 sections 2.3 and 3.3.12, ADR-0011
-- C-343 (2), (4)). Rules of V001 apply: never edited once released, explicit grants for every new
-- table (none here).
--
-- The default rule of V049 (fixed id 686f7374-0000-4000-8000-000000000001) gets "http_check_down",
-- "host_agent_log_queue_filling" and "host_agent_send_failing" in its target values, each only
-- while the rule still has the shape V049 gave it (first target on label "infra" with operator
-- "in" and a value list) and does not name it yet: a rule an administrator reshaped is left as it
-- is. A host that stopped reporting pages once (host_down); its checks and its agent's queues are
-- consequences. Its version and update time move like an edit (no actor: a migration), once for the
-- three values.
--
-- The settings markers of a host's exports (argos.settings.version, argos.settings.mode) are kept in
-- host_agent_sync.reported_* of V052; this migration adds no column.
--
-- Personal data: none.

SET search_path TO argos, public;

UPDATE argos.inhibition_rules
   SET spec = jsonb_set(spec, '{target,0,values}',
                        (spec #> '{target,0,values}')
                        || (SELECT coalesce(jsonb_agg(v), '[]'::jsonb)
                              FROM jsonb_array_elements_text(
                                     '["http_check_down", "host_agent_log_queue_filling",
                                       "host_agent_send_failing"]'::jsonb) AS v
                             WHERE NOT ((spec #> '{target,0,values}') ? v))),
       version = version + 1,
       updated_at = now()
 WHERE id = '686f7374-0000-4000-8000-000000000001'
   AND spec #>> '{target,0,label}' = 'infra'
   AND spec #>> '{target,0,op}' = 'in'
   AND jsonb_typeof(spec #> '{target,0,values}') = 'array'
   AND NOT ((spec #> '{target,0,values}') ?& ARRAY['http_check_down',
                                                    'host_agent_log_queue_filling',
                                                    'host_agent_send_failing']);
