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

export function droneModeLabel(mode: string, vehicleClass?: string): string {
  const gnd = (vehicleClass || '').toLowerCase() === 'ground';
  switch (mode) {
    case 'direct_drive': return '直控驾驶中';
    case 'moving': return gnd ? '驶往目标' : '飞往目标';
    case 'patrol': return gnd ? '路径点巡航' : '多点巡航';
    case 'returning': return '返航中';
    case 'edge_hold': return '区块边缘制动';
    case 'obstacle_hold': return '障碍/危险制动';
    case 'low_battery': return '低电保护';
    default: return gnd ? '驻车待命' : '悬停待命';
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
