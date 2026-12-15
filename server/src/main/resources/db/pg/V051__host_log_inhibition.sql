-- SPDX-License-Identifier: Apache-2.0
--
-- Argos PostgreSQL schema V051: the nginx access log template nginx_5xx_rate joins the default
-- inhibition of a host that stops reporting (docs/27 section 2.3, docs/23 section 6, ADR-0011
-- C-340). Rules of V001 apply: never edited once released, explicit grants for every new table
-- (none here).
--
-- The default rule of V049 (fixed id 686f7374-0000-4000-8000-000000000001) gets "nginx_5xx_rate" in
-- its target values, only while the rule still has the shape V049 gave it (first target on label
-- "infra" with operator "in" and a value list) and does not name it yet: a rule an administrator
-- reshaped is left as it is. Its version and update time move like an edit (no actor: a migration).
--
-- Personal data: none.

SET search_path TO argos, public;

UPDATE argos.inhibition_rules
   SET spec = jsonb_set(spec, '{target,0,values}',
                        (spec #> '{target,0,values}') || '["nginx_5xx_rate"]'::jsonb),
       version = version + 1,
       updated_at = now()
 WHERE id = '686f7374-0000-4000-8000-000000000001'
   AND spec #>> '{target,0,label}' = 'infra'
   AND spec #>> '{target,0,op}' = 'in'
   AND jsonb_typeof(spec #> '{target,0,values}') = 'array'
   AND NOT ((spec #> '{target,0,values}') ? 'nginx_5xx_rate');
