// SPDX-License-Identifier: Apache-2.0
//
// The glyphs of NavIcon (NavIcon.tsx), loaded lazily: imported only through its dynamic import.
import {
  ApiOutlined,
  AppstoreAddOutlined,
  AppstoreOutlined,
  BellOutlined,
  BugOutlined,
  ClockCircleOutlined,
  CloudServerOutlined,
  ClusterOutlined,
  DashboardOutlined,
  DatabaseOutlined,
  DeploymentUnitOutlined,
  DiffOutlined,
  DotChartOutlined,
  FileSearchOutlined,
  FileTextOutlined,
  FilterOutlined,
  GlobalOutlined,
  InfoCircleOutlined,
  KeyOutlined,
  LayoutOutlined,
  MenuFoldOutlined,
  MenuUnfoldOutlined,
  NotificationOutlined,
  ProfileOutlined,
  SafetyOutlined,
  SettingOutlined,
  TeamOutlined,
  ThunderboltOutlined,
} from '@ant-design/icons';
import type { ComponentType } from 'react';

import type { NavIconName } from './NavIcon';

const ICONS = {
  dashboards: LayoutOutlined,
  explore: FilterOutlined,
  compare: DiffOutlined,
  dashboard: DashboardOutlined,
  xlog: DotChartOutlined,
  active: ThunderboltOutlined,
  instances: CloudServerOutlined,
  map: DeploymentUnitOutlined,
  services: ApiOutlined,
  sql: DatabaseOutlined,
  external: GlobalOutlined,
  errors: BugOutlined,
  overview: AppstoreOutlined,
  alerts: BellOutlined,
  'alert-rules': ProfileOutlined,
  'alert-channels': NotificationOutlined,
  'admin-apps': AppstoreAddOutlined,
  'admin-pending': ClockCircleOutlined,
  'admin-instances': ClusterOutlined,
  'admin-tokens': KeyOutlined,
  'admin-config': SettingOutlined,
  'admin-users': TeamOutlined,
  'admin-audit': FileSearchOutlined,
  'admin-privacy': SafetyOutlined,
  licenses: FileTextOutlined,
  about: InfoCircleOutlined,
  'menu-collapse': MenuFoldOutlined,
  'menu-expand': MenuUnfoldOutlined,
} as const satisfies Record<NavIconName, ComponentType>;

export default function NavIconGlyph({ name }: { readonly name: NavIconName }) {
  const Icon = ICONS[name];
  return <Icon />;
}
