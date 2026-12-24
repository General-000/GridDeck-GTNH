import { tr } from '../../core/i18n';
import { UiLang } from '../../core/panelRegistry';

export interface DroneWaypoint {
  x: number;
  y: number;
  z: number;
  label?: string;
}

export interface DroneInfo {
  droneId: string;
  vehicleClass?: 'air' | 'ground' | string;
  name: string;
  owner: string;
  tier: number;
  dim: number;
  x: number;
  y: number;
  z: number;
  targetX: number;
  targetY: number;
  targetZ: number;
  homeDim: number;
  homeX: number;
  homeY: number;
  homeZ: number;
  yaw: number;
  mode: string;
  statusNote: string;
  energy: number;
  maxEnergy: number;
  energyPct: number;
  radius: number;
  speed: number;
  loaded: boolean;
  charging: boolean;
  anchorId: string;
  waypointIndex: number;
  waypoints: DroneWaypoint[];
  lastSeenMs: number;
}

export interface VehicleSettings {
  maxDronesPerPlayer: number;
  maxDronesGlobal: number;
  maxMobileRadius: number;
  maxCommandDistance: number;
  infiniteEnergy: boolean;
}

export function isGroundRover(d: { vehicleClass?: string }): boolean {
  return (d.vehicleClass || '').toLowerCase() === 'ground';
}

export function droneModeLabel(mode: string, vehicleClass?: string, lang?: UiLang): string {
  const gnd = (vehicleClass || '').toLowerCase() === 'ground';
  switch (mode) {
    case 'direct_drive': return tr(lang, '直控驾驶中', 'Direct Drive');
    case 'moving': return gnd ? tr(lang, '驶往目标', 'Driving') : tr(lang, '飞往目标', 'Flying');
    case 'patrol': return gnd ? tr(lang, '路径点巡航', 'Waypoint Patrol') : tr(lang, '多点巡航', 'Patrolling');
    case 'returning': return tr(lang, '返航中', 'Returning');
    case 'edge_hold': return tr(lang, '区块边缘制动', 'Chunk Edge Hold');
    case 'obstacle_hold': return tr(lang, '障碍/危险制动', 'Obstacle Hold');
    case 'low_battery': return tr(lang, '低电保护', 'Low Battery');
    default: return gnd ? tr(lang, '驻车待命', 'Parked') : tr(lang, '悬停待命', 'Hovering');
  }
}

export function droneModeBadgeClass(mode: string): string {
  switch (mode) {
    case 'direct_drive':
    case 'moving':
    case 'patrol': return 'b-ok';
    case 'returning':
    case 'edge_hold':
    case 'obstacle_hold': return 'b-warn';
    case 'low_battery': return 'b-err';
    default: return 'b-info';
  }
}
