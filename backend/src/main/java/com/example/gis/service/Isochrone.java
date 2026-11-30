package com.example.gis.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 由“可达路网线段”生成服务区多边形（等时区轮廓）。
 *
 * <p>做法：把线段按 {@code bufferMeters} 带宽栅格化到 {@code cellMeters} 网格，
 * 再沿“内/外”单元边界串环，最后按环的方向区分外环与洞、用 Douglas-Peucker 抽稀。
 * 输出边界严格贴合路网走向，不会出现完美圆形（满足 03-api-contract §7 业务规则 4）。
 */
public final class Isochrone {

    private static final double LON_METERS_PER_DEGREE = 111320.0;
    private static final double LAT_METERS_PER_DEGREE = 110540.0;

    private Isochrone() {
    }

    /**
     * @param lines       可达路网线段，每条为 {@code [lon, lat]} 折线
     * @param bufferMeters 路网带宽（单侧，米）
     * @param cellMeters   栅格边长（米）
     * @return WKT（POLYGON / MULTIPOLYGON），无有效面时返回 null
     */
    public static String wkt(List<double[][]> lines, double bufferMeters, double cellMeters) {
        Geometry geometry = rasterize(lines, bufferMeters, cellMeters);
        if (geometry == null) {
            return null;
        }
        List<double[][]> outerRings = new ArrayList<>();
        List<double[][]> holeRings = new ArrayList<>();
        for (double[][] ring : traceRings(geometry)) {
            if (ring.length < 4) {
                continue;
            }
            double signed = signedArea(ring);
            if (Math.abs(signed) < 1) {
                continue;
            }
            double[][] simplified = simplify(toLonLat(geometry, ring), cellMeters * 1.5);
            if (simplified.length < 4) {
                continue;
            }
            if (signed > 0) {
                outerRings.add(simplified);
            } else {
                holeRings.add(simplified);
            }
        }
        if (outerRings.isEmpty()) {
            return null;
        }
        // 每个洞挂到包含它的最小外环上
        List<List<double[][]>> polygons = new ArrayList<>();
        for (double[][] outer : outerRings) {
            List<double[][]> polygon = new ArrayList<>();
            polygon.add(outer);
            polygons.add(polygon);
        }
        for (double[][] hole : holeRings) {
            int target = -1;
            double smallest = Double.MAX_VALUE;
            for (int i = 0; i < outerRings.size(); i++) {
                double area = Math.abs(signedArea(outerRings.get(i)));
                if (area < smallest && contains(outerRings.get(i), hole[0])) {
                    smallest = area;
                    target = i;
                }
            }
            if (target >= 0) {
                polygons.get(target).add(hole);
            }
        }
        return toWkt(polygons);
    }

    // ============================================================ 栅格化

    /** 栅格：原点 + 步长 + 内外掩码。 */
    private record Geometry(double minLon, double minLat, double degX, double degY,
                            int width, int height, boolean[] inside) {
    }

    private static Geometry rasterize(List<double[][]> lines, double bufferMeters, double cellMeters) {
        double minLon = Double.MAX_VALUE;
        double minLat = Double.MAX_VALUE;
        double maxLon = -Double.MAX_VALUE;
        double maxLat = -Double.MAX_VALUE;
        for (double[][] line : lines) {
            for (double[] point : line) {
                minLon = Math.min(minLon, point[0]);
                minLat = Math.min(minLat, point[1]);
                maxLon = Math.max(maxLon, point[0]);
                maxLat = Math.max(maxLat, point[1]);
            }
        }
        if (minLon > maxLon) {
            return null;
        }
        double lat0 = (minLat + maxLat) / 2;
        double degX = cellMeters / (LON_METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0)));
        double degY = cellMeters / LAT_METERS_PER_DEGREE;
        double pad = bufferMeters + 2 * cellMeters;
        minLon -= pad / (LON_METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0)));
        minLat -= pad / LAT_METERS_PER_DEGREE;
        int width = (int) Math.ceil((maxLon - minLon) / degX) + 3;
        int height = (int) Math.ceil((maxLat - minLat) / degY) + 3;
        boolean[] inside = new boolean[width * height];

        double cellXm = degX * LON_METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0));
        double cellYm = degY * LAT_METERS_PER_DEGREE;
        double buffer2 = bufferMeters * bufferMeters;

        for (double[][] line : lines) {
            for (int s = 0; s + 1 < line.length; s++) {
                double ax = (line[s][0] - minLon) * LON_METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0));
                double ay = (line[s][1] - minLat) * LAT_METERS_PER_DEGREE;
                double bx = (line[s + 1][0] - minLon) * LON_METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0));
                double by = (line[s + 1][1] - minLat) * LAT_METERS_PER_DEGREE;

                int i0 = Math.max(0, (int) Math.floor((Math.min(ax, bx) - bufferMeters) / cellXm));
                int i1 = Math.min(width - 1, (int) Math.ceil((Math.max(ax, bx) + bufferMeters) / cellXm));
                int j0 = Math.max(0, (int) Math.floor((Math.min(ay, by) - bufferMeters) / cellYm));
                int j1 = Math.min(height - 1, (int) Math.ceil((Math.max(ay, by) + bufferMeters) / cellYm));
                for (int j = j0; j <= j1; j++) {
                    double py = (j + 0.5) * cellYm;
                    for (int i = i0; i <= i1; i++) {
                        int index = j * width + i;
                        if (inside[index]) {
                            continue;
                        }
                        double px = (i + 0.5) * cellXm;
                        if (pointSegmentDistance2(px, py, ax, ay, bx, by) <= buffer2) {
                            inside[index] = true;
                        }
                    }
                }
            }
        }
        return new Geometry(minLon, minLat, degX, degY, width, height, inside);
    }

    /** 点到线段距离的平方。 */
    private static double pointSegmentDistance2(double px, double py, double ax, double ay, double bx, double by) {
        double dx = bx - ax;
        double dy = by - ay;
        double length2 = dx * dx + dy * dy;
        double t = length2 == 0 ? 0 : ((px - ax) * dx + (py - ay) * dy) / length2;
        t = Math.max(0, Math.min(1, t));
        double cx = ax + t * dx;
        double cy = ay + t * dy;
        return (px - cx) * (px - cx) + (py - cy) * (py - cy);
    }

    // ============================================================ 边界串环

    /** 沿“内单元 / 外单元”之间的公共边串成闭合环（网格坐标，浮点以免类型混淆）。 */
    private static List<double[][]> traceRings(Geometry g) {
        int width = g.width();
        int height = g.height();
        boolean[] inside = g.inside();
        Map<Long, Deque<Long>> next = new HashMap<>();

        for (int j = 0; j < height; j++) {
            for (int i = 0; i < width; i++) {
                if (!inside[j * width + i]) {
                    continue;
                }
                if (j == 0 || !inside[(j - 1) * width + i]) {
                    link(next, vertex(i, j, width), vertex(i + 1, j, width));
                }
                if (i == width - 1 || !inside[j * width + i + 1]) {
                    link(next, vertex(i + 1, j, width), vertex(i + 1, j + 1, width));
                }
                if (j == height - 1 || !inside[(j + 1) * width + i]) {
                    link(next, vertex(i + 1, j + 1, width), vertex(i, j + 1, width));
                }
                if (i == 0 || !inside[j * width + i - 1]) {
                    link(next, vertex(i, j + 1, width), vertex(i, j, width));
                }
            }
        }

        List<double[][]> rings = new ArrayList<>();
        while (!next.isEmpty()) {
            Long start = next.keySet().iterator().next();
            List<double[]> ring = new ArrayList<>();
            Long current = start;
            while (current != null) {
                Deque<Long> outs = next.get(current);
                if (outs == null || outs.isEmpty()) {
                    break;
                }
                Long to = outs.poll();
                if (outs.isEmpty()) {
                    next.remove(current);
                }
                ring.add(new double[]{(int) (current % (width + 1)), (int) (current / (width + 1))});
                if (to.equals(start)) {
                    ring.add(new double[]{(int) (to % (width + 1)), (int) (to / (width + 1))});
                    current = null;
                } else {
                    current = to;
                }
            }
            if (ring.size() >= 4) {
                rings.add(ring.toArray(new double[0][]));
            }
        }
        return rings;
    }

    private static void link(Map<Long, Deque<Long>> next, long from, long to) {
        next.computeIfAbsent(from, k -> new ArrayDeque<>()).add(to);
    }

    private static long vertex(int i, int j, int width) {
        return (long) j * (width + 1) + i;
    }

    /** 网格角点 → 经纬度。 */
    private static double[][] toLonLat(Geometry g, double[][] ring) {
        double[][] result = new double[ring.length][2];
        for (int i = 0; i < ring.length; i++) {
            result[i][0] = g.minLon() + ring[i][0] * g.degX();
            result[i][1] = g.minLat() + ring[i][1] * g.degY();
        }
        return result;
    }

    // ============================================================ 几何工具

    /** 有符号面积：逆时针为正（外环），顺时针为负（洞）。 */
    static double signedArea(double[][] ring) {
        double sum = 0;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++) {
            sum += ring[j][0] * ring[i][1] - ring[i][0] * ring[j][1];
        }
        return sum / 2;
    }

    static boolean contains(double[][] ring, double[] point) {
        boolean inside = false;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++) {
            double xi = ring[i][0];
            double yi = ring[i][1];
            double xj = ring[j][0];
            double yj = ring[j][1];
            if (((yi > point[1]) != (yj > point[1]))
                    && (point[0] < (xj - xi) * (point[1] - yi) / (yj - yi) + xi)) {
                inside = !inside;
            }
        }
        return inside;
    }

    /** Douglas-Peucker 抽稀（容差以米计，按平均纬度换算）。 */
    static double[][] simplify(double[][] ring, double toleranceMeters) {
        if (ring.length <= 4) {
            return ring;
        }
        double lat0 = 0;
        for (double[] point : ring) {
            lat0 += point[1];
        }
        lat0 /= ring.length;
        double lonScale = LON_METERS_PER_DEGREE * Math.cos(Math.toRadians(lat0));
        double[][] meters = new double[ring.length][2];
        for (int i = 0; i < ring.length; i++) {
            meters[i][0] = ring[i][0] * lonScale;
            meters[i][1] = ring[i][1] * LAT_METERS_PER_DEGREE;
        }
        boolean[] keep = new boolean[ring.length];
        keep[0] = true;
        keep[ring.length - 1] = true;
        rdp(meters, 0, ring.length - 1, toleranceMeters * toleranceMeters, keep);

        List<double[]> result = new ArrayList<>();
        for (int i = 0; i < ring.length; i++) {
            if (keep[i]) {
                result.add(ring[i]);
            }
        }
        if (result.size() < 4) {
            return ring;
        }
        return result.toArray(new double[0][]);
    }

    private static void rdp(double[][] points, int from, int to, double tolerance2, boolean[] keep) {
        if (to - from < 2) {
            return;
        }
        double maxDist = -1;
        int index = -1;
        for (int i = from + 1; i < to; i++) {
            double dist = pointSegmentDistance2(points[i][0], points[i][1],
                    points[from][0], points[from][1], points[to][0], points[to][1]);
            if (dist > maxDist) {
                maxDist = dist;
                index = i;
            }
        }
        if (maxDist > tolerance2) {
            keep[index] = true;
            rdp(points, from, index, tolerance2, keep);
            rdp(points, index, to, tolerance2, keep);
        }
    }

    private static String toWkt(List<List<double[][]>> polygons) {
        StringBuilder sb = new StringBuilder(polygons.size() == 1 ? "POLYGON (" : "MULTIPOLYGON (");
        for (int p = 0; p < polygons.size(); p++) {
            if (p > 0) {
                sb.append(", ");
            }
            if (polygons.size() > 1) {
                sb.append('(');
            }
            List<double[][]> rings = polygons.get(p);
            for (int r = 0; r < rings.size(); r++) {
                if (r > 0) {
                    sb.append(", ");
                }
                sb.append('(');
                double[][] ring = rings.get(r);
                for (int i = 0; i < ring.length; i++) {
                    if (i > 0) {
                        sb.append(", ");
                    }
                    sb.append(round6(ring[i][0])).append(' ').append(round6(ring[i][1]));
                }
                sb.append(')');
            }
            if (polygons.size() > 1) {
                sb.append(')');
            }
        }
        return sb.append(')').toString();
    }

    private static String round6(double value) {
        return String.valueOf(Math.round(value * 1_000_000d) / 1_000_000d);
    }
}
