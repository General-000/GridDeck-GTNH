export interface DroneWaypoint {
  x: number;
  y: number;
  z: number;
  label?: string;
}

export interface DroneInfo {
  droneId: string;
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

export function droneModeLabel(mode: string): string {
  switch (mode) {
    case 'moving': return '飞往目标';
    case 'patrol': return '多点巡航';
    case 'returning': return '返航中';
    case 'edge_hold': return '区块边缘待命';
    case 'low_battery': return '低电保护';
    default: return '悬停待命';
  }
}

export function droneModeBadgeClass(mode: string): string {
  switch (mode) {
    case 'moving':
    case 'patrol': return 'b-ok';
    case 'returning':
    case 'edge_hold': return 'b-warn';
    case 'low_battery': return 'b-err';
    default: return 'b-info';
  }
}
