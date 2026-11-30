package com.example.gis.service;

import lombok.extern.slf4j.Slf4j;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamReader;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * 路网图（OSMnx 导出的 GraphML）：节点坐标 + 有向边（长度/通行时间/几何）。
 *
 * <p>为什么需要它：MapGIS 10.7 功能服务的 {@code ServiceAreaAnalysis}（600366）只有
 * {@code netClsUrl / centerPointsJsonInfo / nearDis / compress / compressionRatio}
 * 五个入参，<b>没有 break values（权值范围）参数</b>，半径写死在实现里；
 * {@code nearDis} 只是中心点吸附容差，{@code limit/capacity/delay} 对该活动无效（几何 md5 一致），
 * 一次调用只能出固定 ~1.5km 的一档面。
 *
 * <p>备选的 600312（资源分配）能按分钟出范围，但 {@code Limit} 单位是路网通行分钟、
 * {@code Capacity} 须给极大值，且只返回可达路段折线（{@code LineInfos[].Dots}），
 * 单源 15 分钟已需 15.9s，设施上限 200 个不可接受。
 * 因此 5/10/15 三档服务区改由本机路网图计算（见 {@code docs/服务发布清单.md} §10.6–§10.8）。
 *
 * <p>图数据来自 {@code data/road/study_area_drive.graphml}（OSMnx 导出，EPSG:4326），
 * 与 IGServer 网络类 {@code ROAD_NET} 同源（R2/T-017 构建）。
 */
@Slf4j
public class RoadGraph {

    /** 一条有向边。 */
    public record Edge(int from, int to, double lengthM, double travelTimeS, double[][] geometry) {
    }

    private final Map<Long, Integer> nodeIndex;
    private final double[] nodeLon;
    private final double[] nodeLat;
    private final List<Edge> edges;
    /** CSR 邻接：节点 i 的出边下标为 {@code adjEdge[adjStart[i] .. adjStart[i+1])}。 */
    private final int[] adjStart;
    private final int[] adjEdge;
    /** 节点网格索引（0.002° ≈ 200m 一格），用于中心点吸附。 */
    private final Map<Long, int[]> nodeGrid;
    private static final double GRID_DEG = 0.002;

    private RoadGraph(Map<Long, Integer> nodeIndex, double[] nodeLon, double[] nodeLat,
                      List<Edge> edges, int[] adjStart, int[] adjEdge, Map<Long, int[]> nodeGrid) {
        this.nodeIndex = nodeIndex;
        this.nodeLon = nodeLon;
        this.nodeLat = nodeLat;
        this.edges = edges;
        this.adjStart = adjStart;
        this.adjEdge = adjEdge;
        this.nodeGrid = nodeGrid;
    }

    public int nodeCount() {
        return nodeLon.length;
    }

    public int edgeCount() {
        return edges.size();
    }

    public Edge edge(int index) {
        return edges.get(index);
    }

    // ============================================================ 加载

    /** 解析 GraphML。文件不存在或解析失败时抛 {@link java.io.IOException}。 */
    public static RoadGraph load(Path path) throws Exception {
        XMLInputFactory factory = XMLInputFactory.newInstance();
        factory.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, Boolean.TRUE);
        Map<String, String> keyNames = new HashMap<>();
        Map<Long, Integer> index = new HashMap<>();
        List<double[]> coords = new ArrayList<>();
        List<Edge> edges = new ArrayList<>();
        List<long[]> rawEdges = new ArrayList<>();

        try (InputStream in = Files.newInputStream(path)) {
            XMLStreamReader reader = factory.createXMLStreamReader(in);
            Long current = null;
            String source = null;
            String target = null;
            Map<String, String> data = new HashMap<>();
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT) {
                    String name = reader.getLocalName();
                    if ("key".equals(name)) {
                        keyNames.put(attr(reader, "id"), attr(reader, "attr.name"));
                    } else if ("node".equals(name)) {
                        current = Long.parseLong(attr(reader, "id"));
                        data.clear();
                    } else if ("edge".equals(name)) {
                        source = attr(reader, "source");
                        target = attr(reader, "target");
                        data.clear();
                    } else if ("data".equals(name)) {
                        String key = keyNames.getOrDefault(attr(reader, "key"), attr(reader, "key"));
                        data.put(key, reader.getElementText());
                    }
                } else if (event == XMLStreamConstants.END_ELEMENT) {
                    String name = reader.getLocalName();
                    if ("node".equals(name) && current != null) {
                        index.put(current, coords.size());
                        coords.add(new double[]{num(data.get("x")), num(data.get("y"))});
                        current = null;
                    } else if ("edge".equals(name) && source != null) {
                        Integer from = index.get(Long.parseLong(source));
                        Integer to = index.get(Long.parseLong(target));
                        if (from != null && to != null) {
                            rawEdges.add(new long[]{edges.size(), from, to});
                            edges.add(new Edge(from, to, num(data.get("length")), num(data.get("travel_time")),
                                    parseLineString(data.get("geometry"))));
                        }
                        source = null;
                        target = null;
                    }
                }
            }
        }

        int n = coords.size();
        double[] lon = new double[n];
        double[] lat = new double[n];
        for (int i = 0; i < n; i++) {
            lon[i] = coords.get(i)[0];
            lat[i] = coords.get(i)[1];
        }

        // CSR 邻接表
        int[] degree = new int[n + 1];
        for (Edge e : edges) {
            degree[e.from() + 1]++;
        }
        for (int i = 0; i < n; i++) {
            degree[i + 1] += degree[i];
        }
        int[] cursor = Arrays.copyOf(degree, n);
        int[] adjEdge = new int[edges.size()];
        for (int i = 0; i < edges.size(); i++) {
            int from = edges.get(i).from();
            adjEdge[cursor[from]++] = i;
        }

        Map<Long, int[]> grid = new HashMap<>();
        Map<Long, List<Integer>> buckets = new HashMap<>();
        for (int i = 0; i < n; i++) {
            long key = cellKey(lon[i], lat[i]);
            buckets.computeIfAbsent(key, k -> new ArrayList<>()).add(i);
        }
        buckets.forEach((k, v) -> grid.put(k, v.stream().mapToInt(Integer::intValue).toArray()));

        log.info("路网图加载完成 nodes={} edges={} path={}", n, edges.size(), path);
        return new RoadGraph(index, lon, lat, edges, degree, adjEdge, grid);
    }

    private static String attr(XMLStreamReader reader, String name) {
        String value = reader.getAttributeValue(null, name);
        if (value != null) {
            return value;
        }
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            if (name.equals(reader.getAttributeLocalName(i))) {
                return reader.getAttributeValue(i);
            }
        }
        return null;
    }

    private static double num(String text) {
        if (text == null || text.isBlank()) {
            return 0;
        }
        try {
            return Double.parseDouble(text.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** 解析 WKT {@code LINESTRING (x y, x y, ...)}；缺失或非法返回 null（调用方回退为直线）。 */
    static double[][] parseLineString(String wkt) {
        if (wkt == null) {
            return null;
        }
        int open = wkt.indexOf('(');
        int close = wkt.lastIndexOf(')');
        if (open < 0 || close <= open) {
            return null;
        }
        String[] pairs = wkt.substring(open + 1, close).split(",");
        List<double[]> points = new ArrayList<>(pairs.length);
        for (String pair : pairs) {
            String[] xy = pair.trim().split("\\s+");
            if (xy.length < 2) {
                continue;
            }
            points.add(new double[]{num(xy[0]), num(xy[1])});
        }
        return points.size() >= 2 ? points.toArray(new double[0][]) : null;
    }

    private static long cellKey(double lon, double lat) {
        long cx = (long) Math.floor(lon / GRID_DEG);
        long cy = (long) Math.floor(lat / GRID_DEG);
        return (cx << 32) ^ (cy & 0xFFFFFFFFL);
    }

    // ============================================================ 吸附

    /** 把坐标吸附到最近节点，超过 {@code maxMeters} 返回 -1。 */
    public int nearestNode(double lon, double lat, double maxMeters) {
        long cx = (long) Math.floor(lon / GRID_DEG);
        long cy = (long) Math.floor(lat / GRID_DEG);
        int best = -1;
        double bestDist = Double.MAX_VALUE;
        int rings = (int) Math.ceil(maxMeters / (GRID_DEG * 110540)) + 1;
        for (int r = 0; r <= rings; r++) {
            for (int dx = -r; dx <= r; dx++) {
                for (int dy = -r; dy <= r; dy++) {
                    if (r > 0 && Math.abs(dx) != r && Math.abs(dy) != r) {
                        continue;
                    }
                    int[] bucket = nodeGrid.get((((cx + dx) << 32) ^ ((cy + dy) & 0xFFFFFFFFL)));
                    if (bucket == null) {
                        continue;
                    }
                    for (int node : bucket) {
                        double d = distanceMeters(lon, lat, nodeLon[node], nodeLat[node]);
                        if (d < bestDist) {
                            bestDist = d;
                            best = node;
                        }
                    }
                }
            }
            if (best >= 0 && bestDist <= maxMeters) {
                return best;
            }
        }
        return bestDist <= maxMeters ? best : -1;
    }

    static double distanceMeters(double lon1, double lat1, double lon2, double lat2) {
        double dy = (lat2 - lat1) * 110540.0;
        double dx = (lon2 - lon1) * 111320.0 * Math.cos(Math.toRadians((lat1 + lat2) / 2));
        return Math.hypot(dx, dy);
    }

    // ============================================================ 最短路

    /**
     * 多源 Dijkstra，返回每个节点的最小代价（秒）。
     *
     * @param sources   源节点下标
     * @param walkSpeed 步行速度（km/h）；为 0 表示驾车（用边的 travel_time，缺失时按 {@code driveSpeed} 兜底）
     * @param driveSpeed 驾车兜底速度（km/h）
     */
    public double[] shortestPaths(int[] sources, double walkSpeed, double driveSpeed) {
        int n = nodeLon.length;
        double[] dist = new double[n];
        Arrays.fill(dist, Double.POSITIVE_INFINITY);
        PriorityQueue<double[]> queue = new PriorityQueue<>((a, b) -> Double.compare(a[0], b[0]));
        for (int source : sources) {
            if (source >= 0 && dist[source] > 0) {
                dist[source] = 0;
                queue.add(new double[]{0, source});
            }
        }
        double walkMps = walkSpeed > 0 ? walkSpeed / 3.6 : 0;
        double driveMps = driveSpeed > 0 ? driveSpeed / 3.6 : 8.33;
        while (!queue.isEmpty()) {
            double[] head = queue.poll();
            int u = (int) head[1];
            if (head[0] > dist[u]) {
                continue;
            }
            for (int k = adjStart[u]; k < adjStart[u + 1]; k++) {
                Edge edge = edges.get(adjEdge[k]);
                double cost = walkMps > 0
                        ? edge.lengthM() / walkMps
                        : (edge.travelTimeS() > 0 ? edge.travelTimeS() : edge.lengthM() / driveMps);
                double next = head[0] + cost;
                if (next < dist[edge.to()]) {
                    dist[edge.to()] = next;
                    queue.add(new double[]{next, edge.to()});
                }
            }
        }
        return dist;
    }

    /**
     * 取出“能进入”的边几何：边的起点节点代价 ≤ 预算即纳入（有向，沿行驶方向）。
     *
     * @return 折线列表，每条为 {@code [lon, lat]} 数组
     */
    public List<double[][]> reachedLines(double[] dist, double budgetSeconds) {
        List<double[][]> lines = new ArrayList<>();
        for (Edge edge : edges) {
            if (dist[edge.from()] > budgetSeconds) {
                continue;
            }
            double[][] geometry = edge.geometry();
            if (geometry != null) {
                lines.add(geometry);
            } else {
                lines.add(new double[][]{
                        {nodeLon[edge.from()], nodeLat[edge.from()]},
                        {nodeLon[edge.to()], nodeLat[edge.to()]}});
            }
        }
        return lines;
    }
}
