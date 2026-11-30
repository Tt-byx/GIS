package com.example.gis.service;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 等时区轮廓（{@link Isochrone}）与路网图（{@link RoadGraph}）验收测试。
 *
 * <p>覆盖 03-api-contract §7 业务规则 4：几何沿路网、<b>非圆形</b>（圆度 = 面积 / (周长²/4π) &lt; 0.95），
 * 以及 AC-M4-02-1：5/10/15 分钟面积单调递增。
 */
@DisplayName("服务区等时区轮廓")
class IsochroneTest {

    private static final double LON_M = 111320.0;
    private static final double LAT_M = 110540.0;
    private static final double LAT0 = 30.6;

    // ============================================================ 合成路网

    @Test
    @DisplayName("十字路网 → 生成为面，且不是圆形")
    void shouldBuildNonCircularPolygon() {
        double[][] horizontal = {{114.360, 30.600}, {114.380, 30.600}};
        double[][] vertical = {{114.370, 30.590}, {114.370, 30.610}};

        String wkt = Isochrone.wkt(List.of(horizontal, vertical), 25, 20);

        assertThat(wkt).isNotNull().startsWith("POLYGON");
        assertThat(roundness(wkt)).isLessThan(0.95);
    }

    @Test
    @DisplayName("路网更长 → 面积更大（阈值单调性）")
    void shouldGrowWithNetwork() {
        double[][] small = {{114.365, 30.600}, {114.375, 30.600}};
        double[][] large = {{114.355, 30.600}, {114.385, 30.600}};

        double smallArea = area(Isochrone.wkt(List.<double[][]>of(small), 25, 20));
        double largeArea = area(Isochrone.wkt(List.<double[][]>of(large), 25, 20));

        assertThat(largeArea).isGreaterThan(smallArea);
    }

    @Test
    @DisplayName("没有线段 → null（不允许返回空几何标成功）")
    void shouldReturnNullForEmptyInput() {
        assertThat(Isochrone.wkt(List.of(), 25, 20)).isNull();
    }

    // ============================================================ 真实路网（存在数据时）

    @Test
    @DisplayName("真实路网：青山设施 5/10/15 分钟面积递增且非圆形")
    void shouldBuildRealIsochrones() throws Exception {
        Path graphPath = Path.of("../data/road/study_area_drive.graphml");
        Assumptions.assumeTrue(Files.exists(graphPath), "缺少路网图，跳过");

        RoadGraph graph = RoadGraph.load(graphPath);
        assertThat(graph.nodeCount()).isGreaterThan(1000);

        int node = graph.nearestNode(114.372648, 30.606483, 600);
        assertThat(node).isGreaterThanOrEqualTo(0);

        double[] walk = graph.shortestPaths(new int[]{node}, 4.8, 30);
        double previous = 0;
        for (int minutes : new int[]{5, 10, 15}) {
            List<double[][]> lines = graph.reachedLines(walk, minutes * 60.0);
            assertThat(lines).isNotEmpty();
            String wkt = Isochrone.wkt(lines, 25, 20);
            assertThat(wkt).isNotNull();
            double area = area(wkt);
            assertThat(area).isGreaterThan(previous);
            assertThat(roundness(wkt)).isLessThan(0.95);
            previous = area;
        }
    }

    // ============================================================ 几何量算

    /** 圆度 = 面积 / (周长² / 4π)，越接近 1 越圆。 */
    private static double roundness(String wkt) {
        List<double[][]> rings = rings(wkt);
        double area = 0;
        double perimeter = 0;
        for (double[][] ring : rings) {
            area += Math.abs(shoelace(ring));
            for (int i = 1; i < ring.length; i++) {
                double dx = (ring[i][0] - ring[i - 1][0]) * LON_M * Math.cos(Math.toRadians(LAT0));
                double dy = (ring[i][1] - ring[i - 1][1]) * LAT_M;
                perimeter += Math.hypot(dx, dy);
            }
        }
        return area / (perimeter * perimeter / (4 * Math.PI));
    }

    private static double area(String wkt) {
        double area = 0;
        for (double[][] ring : rings(wkt)) {
            area += Math.abs(shoelace(ring));
        }
        return area;
    }

    private static double shoelace(double[][] ring) {
        double sum = 0;
        for (int i = 0, j = ring.length - 1; i < ring.length; j = i++) {
            sum += (ring[j][0] * LON_M * Math.cos(Math.toRadians(LAT0))) * (ring[i][1] * LAT_M)
                    - (ring[i][0] * LON_M * Math.cos(Math.toRadians(LAT0))) * (ring[j][1] * LAT_M);
        }
        return sum / 2;
    }

    /** 取 WKT 里每个最内层环。 */
    private static List<double[][]> rings(String wkt) {
        List<double[][]> rings = new ArrayList<>();
        Matcher matcher = Pattern.compile("\\(([^()]*)\\)").matcher(wkt);
        while (matcher.find()) {
            String[] pairs = matcher.group(1).trim().split(",");
            double[][] ring = new double[pairs.length][2];
            for (int i = 0; i < pairs.length; i++) {
                String[] xy = pairs[i].trim().split("\\s+");
                ring[i][0] = Double.parseDouble(xy[0]);
                ring[i][1] = Double.parseDouble(xy[1]);
            }
            rings.add(ring);
        }
        return rings;
    }
}
