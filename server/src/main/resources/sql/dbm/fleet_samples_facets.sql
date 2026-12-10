-- SPDX-License-Identifier: Apache-2.0
--
-- DBM fleet sample explorer facets (docs/26 section 2.1.3, ADR-0011 C-326): per facet (database
-- entity, wait group, state, user, logical database, application, client address as stored, query
-- signature) the values of the matching samples on the databases of the scope with their sample
-- counts, the most frequent {per_facet} per facet.
-- @tables dbm_activity
SELECT tupleElement(fv, 1) AS f,
       tupleElement(fv, 2) AS v,
       count() AS n
FROM (
  SELECT arrayJoin([
           ('db', toString(entity_id)),
           ('wait_group', toString(wait_group)),
           ('state', toString(state)),
           ('user', CAST(user AS String)),
           ('database', CAST(database AS String)),
           ('application', CAST(application AS String)),
           ('client', client_addr),
           ('signature', toString(query_signature))]) AS fv
  FROM {db}.{p}dbm_activity
  WHERE entity_id IN {entities:Array(UInt64)} AND kind = 'session'
  AND ts >= {from:DateTime('UTC')} AND ts < {to:DateTime('UTC')}
  AND ({wait_group:String} = '' OR toString(wait_group) = {wait_group:String})
  AND ({state:String} = '' OR toString(state) = {state:String})
  AND ({user:String} = '' OR user = {user:String})
  AND ({database:String} = '' OR database = {database:String})
  AND ({application:String} = '' OR application = {application:String})
  AND ({client:String} = '' OR client_addr = {client:String})
  AND ({sig_all:UInt8} = 1 OR query_signature = {sig:UInt64})
)
GROUP BY f, v
ORDER BY f, n DESC, v
LIMIT {per_facet:UInt32} BY f
