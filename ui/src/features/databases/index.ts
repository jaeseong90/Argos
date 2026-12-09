// SPDX-License-Identifier: Apache-2.0
//
// The Databases area (docs/15 §9.22, ADR-0011 C-293, C-295 (5), C-306): the database list
// /databases, one database /databases/:entityId (with the database monitoring tabs), one query
// /databases/:entityId/queries/:signature and one activity sample
// /databases/:entityId/samples/:sampleId (lazy route chunks, screens.ts).
export { DatabasesPage } from './DatabasesPage';
export { DatabasePage } from './DatabasePage';
export { DatabaseQueryPage } from './dbm/DatabaseQueryPage';
export { DatabaseSamplePage } from './dbm/DatabaseSamplePage';
