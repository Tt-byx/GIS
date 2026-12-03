package com.example.gis.service;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.dto.AccessibilityReq;
import com.example.gis.dto.AccessibilityResp;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.stereotype.Service;

import java.io.BufferedReader;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * API-06 可达性分析（两步移动搜索法 2SFCA，SPEC/03-api-contract.md §8）。
 *
 * 数据来源：
 * - 供给：data/clean/facility_clean.csv（与 OD 矩阵同源，FAC_CODE 可直接对接）；
 * - 需求：data/clean/residential_clean.csv（D_k = POP_EST）；
 * - 成本：od.matrixPath 指向的 (facCode, resCode, minutes) 矩阵；
 * - 就绪判定：OD_MATRIX_META 必须存在 IS_ACTIVE=1 的记录，否则 2002。
 *
 * 算法按契约规则 6 的唯一版本实现，禁止在此处改写公式。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AccessibilityService {

    static final int TIMEOUT_MS = 30_000;
    static final Set<Integer> ALLOWED_THRESHOLDS = Set.of(5, 10, 15);
    static final String TASK_TYPE = "ACCESSIBILITY";
    static final String CAPACITY_FIELD = "CAPACITY";

    private static final int SCALE = 4;

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;

    @Value("${od.matrixPath:./data/od/od_matrix.csv}")
    private String matrixPath;

    /**
     * 清洗数据目录（{@code facility_clean.csv} / {@code residential_clean.csv} 的父目录）。
     *
     * <p><b>不要再用 {@code matrixPath} 的父目录推</b>：矩阵在 {@code data/od/} 下，
     * 而清洗表在 {@code data/clean/} 下，两者不是同一层。2026-12-01 R6 把
     * {@code od.matrixPath} 从 {@code ./data/od_matrix.csv} 统一到
     * {@code ./data/od/od_matrix.csv}（与 {@code OD_MATRIX_META.FILE_PATH} 对齐）后，
     * 旧写法会去 {@code data/od/clean/} 找表，接口直接 2002。
     * 与 {@code ServiceAreaService} 的 {@code igs.serviceArea.dataDir} 保持同一套约定。
     */
    @Value("${od.dataDir:./data}")
    private String dataDir;

    /** 幂等缓存时长（小时）：A-25 要求相同 params 24h 内不产生新任务。 */
    @Value("${od.cacheHours:24}")
    private int cacheHours;

    /** 距离衰减函数，公式唯一版本见契约 §8 规则 5。 */
    public enum Decay {
        BINARY {
            @Override
            double factor(double minutes, int threshold) {
                return 1.0;
            }
        },
        LINEAR {
            @Override
            double factor(double minutes, int threshold) {
                return 1.0 - minutes / threshold;
            }
        },
        GAUSSIAN {
            @Override
            double factor(double minutes, int threshold) {
                double sigma = threshold / 2.0;
                double z = minutes / sigma;
                return Math.exp(-0.5 * z * z);
            }
        };

        abstract double factor(double minutes, int threshold);

        static Decay parse(String value) {
            for (Decay decay : values()) {
                if (decay.name().equals(value)) {
                    return decay;
                }
            }
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
    }

    /** OD 三元组，索引指向 facilities / residents 列表。 */
    public record Link(int facIndex, int resIndex, double minutes) {
    }

    /** 计算结果：R_j、每个居住点的 A_i、是否发生规模降级。 */
    public record Computation(double[] rates, double[] scores, boolean capacityFallback) {
    }

    public record Facility(String code, String districtCode, Double capacity, double lon, double lat) {
    }

    public record Resident(String code, String name, String districtCode, double demand, double lon, double lat) {
    }

    /** 2SFCA 主体：纯计算，不依赖 IO，供单元测试直接调用。 */
    public static Computation computeScores(Double[] capacities, double[] demands, List<Link> links,
                                            int threshold, Decay decay) {
        int facilityCount = capacities.length;
        double[] supply = new double[facilityCount];
        boolean capacityFallback = false;
        for (int j = 0; j < facilityCount; j++) {
            Double capacity = capacities[j];
            if (capacity == null || capacity == 0) {
                supply[j] = 1.0;
                capacityFallback = true;
            } else {
                supply[j] = capacity;
            }
        }

        // 第一步分母：Σ_k (D_k * f(t_kj))；阈值外的配对不参与（规则 6）
        double[] denominator = new double[facilityCount];
        for (Link link : links) {
            if (link.minutes() > threshold) {
                continue;
            }
            denominator[link.facIndex()] += demands[link.resIndex()] * decay.factor(link.minutes(), threshold);
        }

        // R_j = S_j / Σ…；分母为 0 时取 0，不抛异常（规则 7）
        double[] rates = new double[facilityCount];
        for (int j = 0; j < facilityCount; j++) {
            rates[j] = denominator[j] == 0 ? 0 : supply[j] / denominator[j];
        }

        // 第二步：A_i = Σ_j (R_j * f(t_ij))
        double[] scores = new double[demands.length];
        for (Link link : links) {
            if (link.minutes() > threshold) {
                continue;
            }
            scores[link.resIndex()] += rates[link.facIndex()] * decay.factor(link.minutes(), threshold);
        }
        return new Computation(rates, scores, capacityFallback);
    }

    public AccessibilityResp analyze(AccessibilityReq req) {
        int threshold = requireThreshold(req.getThresholdMinutes());
        Decay decay = Decay.parse(normalizeDecay(req.getDecay()));
        requireCapacityField(req.getCapacityField());
        String categoryL2 = requireCategory(req.getCategoryL2());
        String districtCode = blankToNull(req.getDistrictCode());
        double[] bbox = parseBbox(req.getBbox());

        Path matrix = requireMatrix();
        Path baseDir = resolveDir(dataDir);
        Path facilityFile = requireDataFile(baseDir.resolve("clean").resolve("facility_clean.csv"), "设施清洗表");
        Path residentFile = requireDataFile(baseDir.resolve("clean").resolve("residential_clean.csv"), "居住点清洗表");

        List<Facility> facilities = loadFacilities(facilityFile, categoryL2, districtCode, bbox);
        if (facilities.isEmpty()) {
            log.info("可达性分析无设施 categoryL2={} districtCode={} bbox={}",
                    categoryL2, districtCode, req.getBbox());
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        List<Resident> residents = loadResidents(residentFile, districtCode, bbox);
        if (residents.isEmpty()) {
            throw new BizException(ErrorCode.DATA_NOT_READY);
        }

        // A-25：相同 params 24h 内复用上一次成功结果，不再新建任务；
        // 指纹带数据版本，矩阵或清洗表重生成后旧缓存自动失效
        String fingerprint = fingerprint(categoryL2, threshold, decay, districtCode, req.getBbox(),
                dataVersion(matrix, facilityFile, residentFile));
        boolean capacityFallback = facilities.stream()
                .anyMatch(f -> f.capacity() == null || f.capacity() == 0);
        AccessibilityResp cached = loadCache(fingerprint, decay, threshold, residents, capacityFallback);
        if (cached != null) {
            log.info("可达性分析命中缓存 taskId={} categoryL2={} threshold={} decay={}",
                    cached.getTaskId(), categoryL2, threshold, decay);
            return cached;
        }

        long start = System.currentTimeMillis();
        String taskId = createTask(fingerprint);
        try {
            Map<String, Integer> facilityIndex = indexOf(facilities, Facility::code);
            Map<String, Integer> residentIndex = indexOf(residents, Resident::code);
            List<Link> links = loadLinks(matrix, facilityIndex, residentIndex, threshold);

            Double[] capacities = facilities.stream().map(Facility::capacity).toArray(Double[]::new);
            double[] demands = residents.stream().mapToDouble(Resident::demand).toArray();

            Computation computation = computeScores(capacities, demands, links, threshold, decay);
            // 先把分数定到 4 位小数，再算统计与断点：
            // ANALYSIS_RESULT 存的就是 4 位小数值，缓存命中时按库里值复算才不会与首次响应有差异。
            double[] scores = roundAll(computation.scores());
            AccessibilityResp.Stats stats = summarize(scores, computation.capacityFallback());
            double[] breaks = BreaksUtil.naturalBreaks(scores);

            int elapsedMs = (int) (System.currentTimeMillis() - start);
            if (elapsedMs > TIMEOUT_MS) {
                finishTask(taskId, elapsedMs, "TIMEOUT", "计算超时");
                throw new BizException(ErrorCode.TIMEOUT);
            }

            List<AccessibilityResp.Item> items = buildItems(residents, scores, breaks);
            finishTask(taskId, elapsedMs, "SUCCESS", null);
            saveResults(taskId, threshold, items);

            AccessibilityResp response = new AccessibilityResp();
            response.setTaskId(taskId);
            response.setElapsedMs(elapsedMs);
            response.setDecay(decay.name());
            response.setStats(stats);
            response.setBreaks(breaks);
            response.setResults(items);
            log.info("可达性分析完成 taskId={} 设施={} 居住点={} OD配对={} 用时={}ms",
                    taskId, facilities.size(), residents.size(), links.size(), elapsedMs);
            return response;
        } catch (BizException e) {
            markFailed(taskId, e.getErrorCode().getMsg());
            throw e;
        } catch (RuntimeException e) {
            markFailed(taskId, e.getMessage());
            throw e;
        }
    }

    // ---------------------------------------------------------------- 校验

    private int requireThreshold(Integer thresholdMinutes) {
        if (thresholdMinutes == null || !ALLOWED_THRESHOLDS.contains(thresholdMinutes)) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return thresholdMinutes;
    }

    private String requireCategory(String categoryL2) {
        String value = blankToNull(categoryL2);
        if (value == null) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        return value.toUpperCase();
    }

    private String normalizeDecay(String decay) {
        String value = blankToNull(decay);
        if (value == null) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return value.toUpperCase();
    }

    private void requireCapacityField(String capacityField) {
        String value = blankToNull(capacityField);
        if (value != null && !CAPACITY_FIELD.equalsIgnoreCase(value)) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
    }

    // ---------------------------------------------------------------- 数据就绪

    private Path requireMatrix() {
        List<Map<String, Object>> active = jdbc.queryForList(
                "SELECT FILE_PATH FROM OD_MATRIX_META WHERE IS_ACTIVE = 1 LIMIT 1");
        if (active.isEmpty()) {
            log.warn("OD_MATRIX_META 无 IS_ACTIVE=1 记录，可达性分析不可用");
            throw new BizException(ErrorCode.DATA_NOT_READY);
        }
        Path path = resolvePath(matrixPath);
        if (path == null) {
            log.warn("OD 矩阵文件不存在 path={}", matrixPath);
            throw new BizException(ErrorCode.DATA_NOT_READY);
        }
        return path;
    }

    private Path requireDataFile(Path path, String label) {
        Path resolved = resolvePath(path.toString());
        if (resolved == null) {
            log.warn("{} 不存在 path={}", label, path);
            throw new BizException(ErrorCode.DATA_NOT_READY);
        }
        return resolved;
    }

    /** 相对路径在项目根与 backend/ 下都能解析（jar 常在 backend 目录启动）。 */
    private Path resolvePath(String configured) {
        if (configured == null || configured.isBlank()) {
            return null;
        }
        Path path = Path.of(configured);
        if (Files.isRegularFile(path)) {
            return path;
        }
        if (!path.isAbsolute()) {
            Path parentRelative = Path.of("..").resolve(configured);
            if (Files.isRegularFile(parentRelative)) {
                return parentRelative;
            }
        }
        return null;
    }

    /**
     * 目录版 {@link #resolvePath}：找不到时原样返回，交由后续 {@code requireDataFile} 报 2002
     * （日志里能看到具体缺哪个文件，比在这里静默兜底更有用）。
     */
    Path resolveDir(String configured) {
        if (configured == null || configured.isBlank()) {
            return Path.of(".");
        }
        Path path = Path.of(configured);
        if (Files.isDirectory(path)) {
            return path;
        }
        if (!path.isAbsolute()) {
            Path parentRelative = Path.of("..").resolve(configured);
            if (Files.isDirectory(parentRelative)) {
                return parentRelative;
            }
        }
        return path;
    }

    // ---------------------------------------------------------------- 分析范围

    /**
     * 解析 {@code minLon,minLat,maxLon,maxLat}，空串返回 null（= 不限范围）。
     * 与 API-05 同口径：4 段、按位有序、经纬度在合法区间内。
     */
    static double[] parseBbox(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String[] parts = text.split(",");
        if (parts.length != 4) {
            throw new BizException(ErrorCode.INVALID_PARAM);
        }
        double[] box = new double[4];
        for (int i = 0; i < 4; i++) {
            try {
                box[i] = Double.parseDouble(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new BizException(ErrorCode.INVALID_PARAM);
            }
        }
        boolean ordered = box[0] < box[2] && box[1] < box[3];
        boolean inRange = Math.abs(box[0]) <= 180 && Math.abs(box[2]) <= 180
                && Math.abs(box[1]) <= 90 && Math.abs(box[3]) <= 90;
        if (!ordered || !inRange) {
            throw new BizException(ErrorCode.OUT_OF_RANGE);
        }
        return box;
    }

    /** 点是否落在框内；bbox 为 null 时一律为 true（不限范围）。 */
    private static boolean inBbox(double[] bbox, double lon, double lat) {
        return bbox == null
                || (lon >= bbox[0] && lon <= bbox[2] && lat >= bbox[1] && lat <= bbox[3]);
    }

    // ---------------------------------------------------------------- 装载

    private List<Facility> loadFacilities(Path file, String categoryL2, String districtCode, double[] bbox) {
        List<Facility> facilities = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, Integer> header = readHeader(reader);
            int iCode = required(header, "FAC_CODE");
            int iCat = required(header, "CAT_L2");
            int iDistrict = required(header, "DISTRICT_CODE");
            int iLon = required(header, "LON");
            int iLat = required(header, "LAT");
            int iCapacity = required(header, "CAPACITY");

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> cells = splitCsv(line);
                if (cells.size() <= iCapacity) {
                    continue;
                }
                if (!categoryL2.equalsIgnoreCase(cells.get(iCat).trim())) {
                    continue;
                }
                String district = cells.get(iDistrict).trim();
                if (districtCode != null && !districtCode.equals(district)) {
                    continue;
                }
                double lon = parseDouble(cells.get(iLon));
                double lat = parseDouble(cells.get(iLat));
                // 分析范围：只留框内设施（否则框外设施会把框内人口的供需比摊薄）
                if (!inBbox(bbox, lon, lat)) {
                    continue;
                }
                facilities.add(new Facility(
                        cells.get(iCode).trim(),
                        district,
                        parseNullableDouble(cells.get(iCapacity)),
                        lon,
                        lat));
            }
        } catch (IOException e) {
            throw new BizException(ErrorCode.DATA_NOT_READY, e);
        }
        return facilities;
    }

    private List<Resident> loadResidents(Path file, String districtCode, double[] bbox) {
        List<Resident> residents = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, Integer> header = readHeader(reader);
            int iCode = required(header, "RES_CODE");
            int iName = required(header, "RES_NAME");
            int iDistrict = required(header, "DISTRICT_CODE");
            int iPop = required(header, "POP_EST");
            int iLon = required(header, "LON");
            int iLat = required(header, "LAT");

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> cells = splitCsv(line);
                if (cells.size() <= iLat) {
                    continue;
                }
                String district = cells.get(iDistrict).trim();
                if (districtCode != null && !districtCode.equals(district)) {
                    continue;
                }
                double lon = parseDouble(cells.get(iLon));
                double lat = parseDouble(cells.get(iLat));
                // 分析范围：只输出框内居住点（框外点不参与统计与分级）
                if (!inBbox(bbox, lon, lat)) {
                    continue;
                }
                residents.add(new Resident(
                        cells.get(iCode).trim(),
                        cells.get(iName).trim(),
                        district,
                        parseDouble(cells.get(iPop)),
                        lon,
                        lat));
            }
        } catch (IOException e) {
            throw new BizException(ErrorCode.DATA_NOT_READY, e);
        }
        return residents;
    }

    private List<Link> loadLinks(Path matrix, Map<String, Integer> facilityIndex,
                                 Map<String, Integer> residentIndex, int threshold) {
        List<Link> links = new ArrayList<>();
        try (BufferedReader reader = Files.newBufferedReader(matrix, StandardCharsets.UTF_8)) {
            Map<String, Integer> header = readHeader(reader);
            int iFac = required(header, "facCode");
            int iRes = required(header, "resCode");
            int iMinutes = required(header, "minutes");

            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                List<String> cells = splitCsv(line);
                if (cells.size() <= iMinutes) {
                    continue;
                }
                Integer fac = facilityIndex.get(cells.get(iFac).trim());
                if (fac == null) {
                    continue;
                }
                Integer res = residentIndex.get(cells.get(iRes).trim());
                if (res == null) {
                    continue;
                }
                double minutes = parseDouble(cells.get(iMinutes));
                if (minutes <= threshold) {
                    links.add(new Link(fac, res, minutes));
                }
            }
        } catch (IOException e) {
            throw new BizException(ErrorCode.DATA_NOT_READY, e);
        }
        return links;
    }

    // ---------------------------------------------------------------- 组装

    private AccessibilityResp.Stats summarize(double[] scores, boolean capacityFallback) {
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        double sum = 0;
        for (double score : scores) {
            min = Math.min(min, score);
            max = Math.max(max, score);
            sum += score;
        }
        double[] sorted = scores.clone();
        java.util.Arrays.sort(sorted);
        int n = sorted.length;
        double p50 = n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2.0;

        AccessibilityResp.Stats stats = new AccessibilityResp.Stats();
        stats.setMin(round(min));
        stats.setMax(round(max));
        stats.setMean(round(sum / n));
        stats.setP50(round(p50));
        stats.setCapacityFallback(capacityFallback);
        return stats;
    }

    private List<AccessibilityResp.Item> buildItems(List<Resident> residents, double[] scores, double[] breaks) {
        List<AccessibilityResp.Item> items = new ArrayList<>(residents.size());
        for (int i = 0; i < residents.size(); i++) {
            Resident resident = residents.get(i);
            AccessibilityResp.Item item = new AccessibilityResp.Item();
            item.setUnitCode(resident.code());
            item.setUnitName(resident.name());
            item.setLon(resident.lon());
            item.setLat(resident.lat());
            item.setScore(round(scores[i]));
            item.setLevel(BreaksUtil.levelOf(scores[i], breaks));
            items.add(item);
        }
        return items;
    }

    // ---------------------------------------------------------------- 幂等缓存

    /**
     * 参数指纹：键排序后序列化，保证"同参数同指纹"。
     * 只取真正影响结果的项；{@code capacityField} 目前恒为 CAPACITY，仍显式入指纹，避免将来漏算。
     */
    String fingerprint(String categoryL2, int threshold, Decay decay, String districtCode) {
        return fingerprint(categoryL2, threshold, decay, districtCode, null, null);
    }

    /** 带数据版本的指纹。 */
    String fingerprint(String categoryL2, int threshold, Decay decay, String districtCode,
                       String dataVersion) {
        return fingerprint(categoryL2, threshold, decay, districtCode, null, dataVersion);
    }

    /**
     * 带分析范围与数据版本的指纹。
     *
     * <p><b>bbox 必须入指纹</b>：否则"同中类同阈值、只是换了个框"会命中上一框的缓存，
     * 返回的点位和统计量都是另一个区域的，前端看起来像"范围没生效"。
     * 空格统一剔除，避免同一矩形因格式差异产生两个指纹。
     *
     * <p><b>为什么还要带数据版本</b>：A-25 的缓存键只看请求参数时，换了 OD 矩阵仍会命中上一版矩阵
     * 算出的分数（2026-12-01 R6 把 {@code od.matrixPath} 从 {@code ./data/od_matrix.csv} 切到
     * {@code ./data/od/od_matrix.csv}，两份矩阵同一对 (fac,res) 的通行时间差 4 倍，
     * 但居住点数都是 3041，仅比对点数发现不了）。
     * 把矩阵与两张清洗表的大小+mtime 纳入指纹后，数据一换指纹即变，旧任务自然不再命中。
     */
    String fingerprint(String categoryL2, int threshold, Decay decay, String districtCode,
                       String bbox, String dataVersion) {
        Map<String, Object> canonical = new TreeMap<>();
        canonical.put("categoryL2", categoryL2);
        canonical.put("thresholdMinutes", threshold);
        canonical.put("decay", decay.name());
        canonical.put("capacityField", CAPACITY_FIELD);
        if (districtCode != null) {
            canonical.put("districtCode", districtCode);
        }
        if (bbox != null && !bbox.isBlank()) {
            canonical.put("bbox", bbox.replace(" ", ""));
        }
        if (dataVersion != null && !dataVersion.isBlank()) {
            canonical.put("dataVersion", dataVersion);
        }
        try {
            return objectMapper.writeValueAsString(canonical);
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, e);
        }
    }

    /** 数据版本标识：矩阵与两张清洗表的 {size@mtime}，任一文件重生成即变。 */
    String dataVersion(Path matrix, Path facilityFile, Path residentFile) {
        return "od[" + stamp(matrix) + "]fac[" + stamp(facilityFile) + "]res[" + stamp(residentFile) + "]";
    }

    private static String stamp(Path file) {
        try {
            return Files.size(file) + "@" + Files.getLastModifiedTime(file).toMillis();
        } catch (IOException e) {
            return "?";
        }
    }

    /**
     * 把任意 JSON 规范化成"键有序"的串，历史任务里存的是请求体原样，键序不同也要能比对。
     * 同时抹平两处历史差异：{@code capacityField} 缺省视为 CAPACITY；{@code null} 值视同没有这个键。
     */
    private String canonicalJson(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> map = objectMapper.readValue(
                    raw, objectMapper.getTypeFactory()
                            .constructMapType(LinkedHashMap.class, String.class, Object.class));
            if (map.get("capacityField") == null) {
                map.put("capacityField", CAPACITY_FIELD);
            }
            map.values().removeIf(java.util.Objects::isNull);
            return objectMapper.writeValueAsString(new TreeMap<>(map));
        } catch (JsonProcessingException e) {
            return null;
        }
    }

    /**
     * 命中缓存则用库里的 {@code ANALYSIS_RESULT} 重建响应：{@code elapsedMs=0}、{@code taskId} 与原任务一致。
     *
     * <p>按 {@code residents} 的顺序重排，保证缓存结果与首次计算的结果**逐条同序**——
     * 契约虽未规定结果顺序，但前端按下标配对图表与地图点位，顺序变了就是"同参数不同结果"。
     * 居住点对不上（数据重跑过）说明旧快照作废，返回 null 走正常计算。
     */
    AccessibilityResp loadCache(String fingerprint, Decay decay, int threshold,
                                List<Resident> residents, boolean capacityFallback) {
        List<Map<String, Object>> tasks = jdbc.queryForList("""
                SELECT TASK_ID, PARAMS_JSON FROM ANALYSIS_TASK
                 WHERE TASK_TYPE = ? AND STATUS = 'SUCCESS'
                   AND FINISH_TIME >= DATE_SUB(NOW(), INTERVAL ? HOUR)
                 ORDER BY FINISH_TIME DESC
                """, TASK_TYPE, cacheHours);
        for (Map<String, Object> task : tasks) {
            if (!fingerprint.equals(canonicalJson(String.valueOf(task.get("PARAMS_JSON"))))) {
                continue;
            }
            String taskId = String.valueOf(task.get("TASK_ID"));
            List<Map<String, Object>> rows = jdbc.queryForList("""
                    SELECT UNIT_CODE, UNIT_NAME, LON, LAT, SCORE, LEVEL FROM ANALYSIS_RESULT
                     WHERE TASK_ID = ? AND THRESHOLD = ?
                    """, taskId, threshold);
            Map<String, Map<String, Object>> byCode = new HashMap<>(rows.size() * 2);
            for (Map<String, Object> row : rows) {
                byCode.put(str(row.get("UNIT_CODE")), row);
            }
            if (byCode.size() != residents.size()) {
                continue;
            }

            double[] scores = new double[residents.size()];
            List<AccessibilityResp.Item> items = new ArrayList<>(residents.size());
            boolean complete = true;
            for (int i = 0; i < residents.size(); i++) {
                Map<String, Object> row = byCode.get(residents.get(i).code());
                if (row == null) {
                    complete = false;
                    break;
                }
                AccessibilityResp.Item item = new AccessibilityResp.Item();
                item.setUnitCode(str(row.get("UNIT_CODE")));
                item.setUnitName(str(row.get("UNIT_NAME")));
                item.setLon(toDouble(row.get("LON")));
                item.setLat(toDouble(row.get("LAT")));
                item.setScore(decimal(row.get("SCORE")));
                item.setLevel(toInt(row.get("LEVEL")));
                scores[i] = item.getScore() == null ? 0 : item.getScore().doubleValue();
                items.add(item);
            }
            if (!complete) {
                continue;
            }

            AccessibilityResp resp = new AccessibilityResp();
            resp.setTaskId(taskId);
            resp.setElapsedMs(0);
            resp.setDecay(decay.name());
            resp.setStats(summarize(scores, capacityFallback));
            resp.setBreaks(BreaksUtil.naturalBreaks(scores));
            resp.setResults(items);
            return resp;
        }
        return null;
    }

    // ---------------------------------------------------------------- 落库

    private String createTask(String fingerprint) {
        String paramsJson = fingerprint;
        String prefix = "AC-" + LocalDate.now().format(DateTimeFormatter.BASIC_ISO_DATE) + "-";
        for (int attempt = 0; attempt < 5; attempt++) {
            String maxTaskId = jdbc.query(
                    "SELECT COALESCE(MAX(TASK_ID), '') FROM ANALYSIS_TASK WHERE TASK_ID LIKE ?",
                    (ResultSetExtractor<String>) rs -> rs.next() ? rs.getString(1) : "",
                    prefix + "%");
            int seq = 1;
            if (maxTaskId != null && maxTaskId.length() > prefix.length()) {
                try {
                    seq = Integer.parseInt(maxTaskId.substring(prefix.length())) + 1;
                } catch (NumberFormatException ignored) {
                    seq = 1;
                }
            }
            String taskId = prefix + String.format("%04d", seq);
            try {
                jdbc.update("""
                        INSERT INTO ANALYSIS_TASK (TASK_ID, TASK_TYPE, PARAMS_JSON, STATUS, CREATE_TIME)
                        VALUES (?, ?, ?, 'RUNNING', NOW())
                        """, taskId, TASK_TYPE, paramsJson);
                return taskId;
            } catch (DuplicateKeyException e) {
                log.debug("任务号冲突，重试 taskId={}", taskId);
            }
        }
        throw new BizException(ErrorCode.SYSTEM_ERROR);
    }

    private void finishTask(String taskId, int elapsedMs, String status, String errorMsg) {
        jdbc.update("""
                UPDATE ANALYSIS_TASK
                   SET STATUS = ?, ELAPSED_MS = ?, ERROR_MSG = ?, FINISH_TIME = NOW()
                 WHERE TASK_ID = ?
                """, status, elapsedMs, errorMsg, taskId);
    }

    /** 失败标记为尽力而为：落库失败不得掩盖原始业务异常。 */
    private void markFailed(String taskId, String errorMsg) {
        try {
            String msg = errorMsg == null ? "未知错误" : errorMsg;
            finishTask(taskId, 0, "FAILED", msg.length() > 480 ? msg.substring(0, 480) : msg);
        } catch (RuntimeException e) {
            log.warn("更新失败任务状态出错 taskId={}: {}", taskId, e.getMessage());
        }
    }

    private void saveResults(String taskId, int threshold, List<AccessibilityResp.Item> items) {
        List<Object[]> batch = new ArrayList<>(items.size());
        for (AccessibilityResp.Item item : items) {
            batch.add(new Object[]{
                    taskId, threshold, item.getUnitCode(), item.getUnitName(),
                    item.getLon(), item.getLat(), item.getScore(), item.getLevel()});
        }
        jdbc.batchUpdate("""
                INSERT INTO ANALYSIS_RESULT
                    (TASK_ID, THRESHOLD, UNIT_CODE, UNIT_NAME, LON, LAT, SCORE, LEVEL, CREATE_TIME)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, NOW())
                """, batch);
    }

    // ---------------------------------------------------------------- 工具

    private static <T> Map<String, Integer> indexOf(List<T> items, java.util.function.Function<T, String> key) {
        Map<String, Integer> index = new HashMap<>(items.size() * 2);
        for (int i = 0; i < items.size(); i++) {
            index.put(key.apply(items.get(i)), i);
        }
        return index;
    }

    private static Map<String, Integer> readHeader(BufferedReader reader) throws IOException {
        String headerLine = reader.readLine();
        if (headerLine == null) {
            throw new IOException("CSV 为空");
        }
        if (headerLine.startsWith("\uFEFF")) {
            headerLine = headerLine.substring(1);
        }
        List<String> names = splitCsv(headerLine);
        Map<String, Integer> header = new LinkedHashMap<>();
        for (int i = 0; i < names.size(); i++) {
            header.put(names.get(i).trim(), i);
        }
        return header;
    }

    private static int required(Map<String, Integer> header, String name) throws IOException {
        Integer index = header.get(name);
        if (index == null) {
            throw new IOException("CSV 缺少列 " + name);
        }
        return index;
    }

    /** 引号感知的 CSV 拆分，处理 "a,b" 与 "" 转义。 */
    private static List<String> splitCsv(String line) {
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean inQuotes = false;
        for (int i = 0; i < line.length(); i++) {
            char ch = line.charAt(i);
            if (inQuotes) {
                if (ch == '"') {
                    if (i + 1 < line.length() && line.charAt(i + 1) == '"') {
                        cell.append('"');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    cell.append(ch);
                }
            } else if (ch == '"') {
                inQuotes = true;
            } else if (ch == ',') {
                cells.add(cell.toString());
                cell.setLength(0);
            } else {
                cell.append(ch);
            }
        }
        cells.add(cell.toString());
        return cells;
    }

    private static double parseDouble(String value) {
        if (value == null || value.isBlank()) {
            return 0;
        }
        return Double.parseDouble(value.trim());
    }

    private static Double parseNullableDouble(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return Double.parseDouble(value.trim());
    }

    private static BigDecimal round(double value) {
        return BigDecimal.valueOf(value).setScale(SCALE, RoundingMode.HALF_UP);
    }

    /** 把分数数组统一落到 4 位小数：落库值 = 响应值 = 缓存复算值，三条路径必须完全一致。 */
    private static double[] roundAll(double[] values) {
        double[] rounded = new double[values.length];
        for (int i = 0; i < values.length; i++) {
            rounded[i] = round(values[i]).doubleValue();
        }
        return rounded;
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static double toDouble(Object value) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return 0;
        }
        return Double.parseDouble(String.valueOf(value).trim());
    }

    private static int toInt(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value == null || String.valueOf(value).isBlank()) {
            return 1;
        }
        return Integer.parseInt(String.valueOf(value).trim());
    }

    private static BigDecimal decimal(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof BigDecimal bd) {
            return bd;
        }
        return round(toDouble(value));
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
