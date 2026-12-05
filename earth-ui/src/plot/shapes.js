/**
 * 标绘形状的纯几何工具：不依赖 Cesium/OpenLayers，2D/3D 和 fit 共用。
 * 坐标统一 [经度, 纬度]，距离米，角度正北 0° 顺时针。
 */

const EARTH_RADIUS = 6378137
const RAD = Math.PI / 180

function num (value, fallback) {
  const n = Number(value)
  return Number.isFinite(n) ? n : fallback
}

function normalizeLon (lon) {
  let value = lon
  while (value > 180) value -= 360
  while (value < -180) value += 360
  return value
}

/** 从中心点按方位角/距离求目标点（球面近似）。 */
export function destination (lon, lat, bearingDeg, distanceMeters) {
  const brng = num(bearingDeg, 0) * RAD
  const d = Math.max(0, num(distanceMeters, 0)) / EARTH_RADIUS
  const lat1 = num(lat, 0) * RAD
  const lon1 = num(lon, 0) * RAD
  const lat2 = Math.asin(Math.sin(lat1) * Math.cos(d) + Math.cos(lat1) * Math.sin(d) * Math.cos(brng))
  const lon2 = lon1 + Math.atan2(
    Math.sin(brng) * Math.sin(d) * Math.cos(lat1),
    Math.cos(d) - Math.sin(lat1) * Math.sin(lat2)
  )
  return [normalizeLon(lon2 / RAD), lat2 / RAD]
}

function closeRing (ring) {
  if (!ring.length) return ring
  const first = ring[0]
  const last = ring[ring.length - 1]
  if (first[0] !== last[0] || first[1] !== last[1]) ring.push([first[0], first[1]])
  return ring
}

export function circleRing (lon, lat, radius, segments) {
  const count = Math.max(8, Math.min(256, Math.round(num(segments, 64))))
  const ring = []
  for (let i = 0; i <= count; i++) {
    ring.push(destination(lon, lat, (360 * i) / count, radius))
  }
  return closeRing(ring)
}

export function ellipseRing (lon, lat, semiMajor, semiMinor, rotation, segments) {
  const count = Math.max(8, Math.min(256, Math.round(num(segments, 64))))
  const a = Math.max(0.1, num(semiMajor, 80000))
  const b = Math.max(0.1, num(semiMinor, 40000))
  const rot = num(rotation, 0)
  const ring = []
  for (let i = 0; i <= count; i++) {
    const t = (360 * i) / count
    const x = b * Math.cos(t * RAD)
    const y = a * Math.sin(t * RAD)
    // 先算长轴指向正北的椭圆，再按 rotation 顺时针旋转。
    const east = x * Math.cos(rot * RAD) + y * Math.sin(rot * RAD)
    const north = -x * Math.sin(rot * RAD) + y * Math.cos(rot * RAD)
    const bearing = Math.atan2(east, north) / RAD
    const distance = Math.sqrt(east * east + north * north)
    ring.push(destination(lon, lat, bearing, distance))
  }
  return closeRing(ring)
}

/** 扇形外环；start/end 支持跨 0°，例如 350 → 20。 */
export function sectorRing (lon, lat, radius, startAngle, endAngle, segments) {
  let start = num(startAngle, 0)
  let end = num(endAngle, 0)
  if (end < start) end += 360
  const span = Math.max(0.1, end - start)
  const count = Math.max(6, Math.min(256, Math.round(num(segments, 48))))
  const ring = [[lon, lat]]
  for (let i = 0; i <= count; i++) {
    ring.push(destination(lon, lat, start + (span * i) / count, radius))
  }
  return closeRing(ring)
}

/** 环形扇区内环（反向，供面洞使用）；无内径返回空数组。 */
export function sectorInnerRing (lon, lat, innerRadius, startAngle, endAngle, segments) {
  const inner = num(innerRadius, 0)
  if (inner <= 0) return []
  let start = num(startAngle, 0)
  let end = num(endAngle, 0)
  if (end < start) end += 360
  const span = Math.max(0.1, end - start)
  const count = Math.max(6, Math.min(256, Math.round(num(segments, 48))))
  const ring = []
  for (let i = count; i >= 0; i--) {
    ring.push(destination(lon, lat, start + (span * i) / count, inner))
  }
  return closeRing(ring)
}

export function sectorRings (spec, segments) {
  const outer = sectorRing(spec.lon, spec.lat, spec.radius, spec.startAngle, spec.endAngle, segments)
  const inner = sectorInnerRing(spec.lon, spec.lat, spec.innerRadius, spec.startAngle, spec.endAngle, segments)
  return inner.length ? [outer, inner] : [outer]
}

export function polygonRings (feature) {
  const rings = []
  if (Array.isArray(feature && feature.coords) && feature.coords.length) {
    rings.push(feature.coords.map((p) => [Number(p[0]), Number(p[1])]))
  }
  if (Array.isArray(feature && feature.holes)) {
    feature.holes.forEach((ring) => {
      if (Array.isArray(ring) && ring.length >= 3) rings.push(ring.map((p) => [Number(p[0]), Number(p[1])]))
    })
  }
  return rings
}

/** 所有形状的经纬度 bbox；无法计算时返回 null。 */
export function shapeBbox (feature, shapeConfig) {
  if (!feature) return null
  const kind = feature.kind
  const points = []
  if (kind === 'point' || kind === 'circle' || kind === 'ellipse' || kind === 'sector' ||
      kind === 'cylinder' || kind === 'cone') {
    if (Number.isFinite(Number(feature.lon)) && Number.isFinite(Number(feature.lat))) {
      points.push([Number(feature.lon), Number(feature.lat)])
    }
  }
  if (kind === 'line' && Array.isArray(feature.coords)) points.push(...feature.coords)
  if (kind === 'polygon') polygonRings(feature).forEach((ring) => points.push(...ring))
  if (kind === 'circle') {
    const radius = Number(feature.radius) || Number(shapeConfig && shapeConfig.defaults && shapeConfig.defaults.radius) || 0
    points.push(...circleRing(feature.lon, feature.lat, radius, 24))
  }
  if (kind === 'ellipse') {
    const defaults = (shapeConfig && shapeConfig.defaults) || {}
    points.push(...ellipseRing(
      feature.lon, feature.lat,
      feature.semiMajor || defaults.semiMajor,
      feature.semiMinor || defaults.semiMinor,
      feature.rotation || defaults.rotation || 0,
      24
    ))
  }
  if (kind === 'sector') {
    const defaults = (shapeConfig && shapeConfig.defaults) || {}
    const rings = sectorRings({
      lon: feature.lon,
      lat: feature.lat,
      radius: feature.radius || defaults.radius,
      startAngle: feature.startAngle != null ? feature.startAngle : defaults.startAngle,
      endAngle: feature.endAngle != null ? feature.endAngle : defaults.endAngle,
      innerRadius: feature.innerRadius
    }, 24)
    rings.forEach((ring) => points.push(...ring))
  }
  if (kind === 'cylinder' || kind === 'cone') {
    const defaults = (shapeConfig && shapeConfig.defaults) || {}
    const radius = feature.radius || feature.bottomRadius || defaults.radius || 0
    points.push(...circleRing(feature.lon, feature.lat, radius, 24))
  }
  const valid = points.filter((p) => p && Number.isFinite(Number(p[0])) && Number.isFinite(Number(p[1])))
  if (!valid.length) return null
  let west = 180
  let east = -180
  let south = 90
  let north = -90
  const lons = valid.map((p) => Number(p[0]))
  const lats = valid.map((p) => Number(p[1]))
  west = Math.min(...lons)
  east = Math.max(...lons)
  south = Math.min(...lats)
  north = Math.max(...lats)
  return { west, south, east, north }
}

export function shapeCenter (feature) {
  const bbox = shapeBbox(feature)
  if (!bbox) return null
  return { lon: (bbox.west + bbox.east) / 2, lat: (bbox.south + bbox.north) / 2 }
}

export default {
  destination,
  circleRing,
  ellipseRing,
  sectorRing,
  sectorRings,
  polygonRings,
  shapeBbox,
  shapeCenter
}
