package com.example.gis.client;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.config.IgsProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * IGServer 唯一 HTTP 客户端。后端所有对 IGServer 的调用 MUST 经此类，
 * MUST NOT 在 service 层出现 "http://" 或 "6163" 字面量（AR-11, R-08）。
 *
 * 当前封装：
 *   1) 地图文档健康检查：GET /igs/rest/mrcs/docs/{mapDoc}
 *   2) 地图文档信息查询：GET /igs/rest/mrcs/docs/{mapDoc}
 *   3) 要素查询：ArcGIS REST Feature Server 风格
 *   4) 网络分析功能服务：预留（需工作流编辑器发布模板后填充）
 *
 * IGServer 基址按 SPEC/03 §11 约定：
 *   直连:  http://{igs.ip}:{igs.port}/igs/rest/...
 *   经Nginx: /igs/rest/... （前端反代，后端直连 IP:Port 绕过 Nginx）
 */
@Slf4j
@Component
public class IgsClient {

    private final String baseUrl;          // http://127.0.0.1:6163
    private final String mapDoc;           // wh_facility
    private final ObjectMapper mapper;
    private final RestClient restClient;
    private final int timeoutMs;
    /** 要素查询端点路径段：MapServer（默认）或 FeatureServer。 */
    private final String featureServerName;

    /** 失败重试上限：最多重试 2 次（含首次共 3 次尝试），T-022 DoD。 */
    private static final int MAX_RETRIES = 2;
    /** 重试间隔（毫秒），避免瞬时故障时连续打爆 IGServer。 */
    private static final long RETRY_BACKOFF_MS = 100L;

    public IgsClient(IgsProperties props, ObjectMapper mapper) {
        this.baseUrl = String.format("http://%s:%d", props.getIp(), props.getPort());
        this.mapDoc = props.getMapDoc();
        this.mapper = mapper;
        this.timeoutMs = props.getTimeoutMs();
        this.featureServerName = "feature".equalsIgnoreCase(props.getFeatureEndpoint())
                ? "FeatureServer" : "MapServer";

        Duration timeout = Duration.ofMillis(props.getTimeoutMs());
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) timeout.toMillis());
        factory.setReadTimeout((int) timeout.toMillis());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    public String getMapDoc() {
        return mapDoc;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    // ============================================================== 基础探测

    /**
     * 判断 IGServer 地图服务是否可访问。
     * 调用 /igs/rest/mrcs/docs/{mapDoc}，期望返回 JSON。
     *
     * @return "UP" / "DOWN"
     */
    public String checkMapService() {
        String url = baseUrl + "/igs/rest/mrcs/docs/" + mapDoc;
        try {
            // 健康检查刻意不做重试：SPEC 要求整个 /health 5 秒内返回，
            // 重试会把延迟放大到 3 倍，失去"快速失败"的意义。
            String body = restClient.get().uri(url).retrieve().body(String.class);
            if (body != null && !body.isBlank()) {
                JsonNode root = mapper.readTree(body);
                // IGServer 正常返回的 map doc 有 SubMapNames 或 MapCount 字段
                if (root.has("SubMapNames") || root.has("MapCount") || root.has("URL")) {
                    return "UP";
                }
            }
            log.warn("IGServer 地图服务响应异常 url={}", url);
            return "DOWN";
        } catch (ResourceAccessException e) {
            log.warn("IGServer 地图服务不可达 type={}",
                    e.getCause() == null ? "unknown" : e.getCause().getClass().getSimpleName());
            return "DOWN";
        } catch (RestClientResponseException e) {
            log.warn("IGServer 地图服务返回非 2xx status={}", e.getStatusCode().value());
            return "DOWN";
        } catch (JsonProcessingException e) {
            log.warn("IGServer 地图服务响应不是合法 JSON");
            return "DOWN";
        } catch (Exception e) {
            log.warn("IGServer 地图服务检查异常: {}", e.getMessage());
            return "DOWN";
        }
    }

    // ============================================================== 地图文档信息

    /**
     * 获取已发布的所有地图文档列表。
     *
     * @return 文档名列表，如 ["wh_facility_main", "地图文档"]
     */
    public List<String> listMapDocs() {
        String url = baseUrl + "/igs/rest/mrcs/docs";
        try {
            String body = getBodyWithRetry(url);
            if (body == null || body.isBlank()) return new ArrayList<>();
            // 直接返回 JSON 数组字符串，mapper 解析成 List<String>
            return mapper.readValue(body, new TypeReference<List<String>>() {});
        } catch (ResourceAccessException e) {
            throw new BizException(ErrorCode.IGS_UNAVAILABLE);
        } catch (RestClientResponseException e) {
            log.warn("listMapDocs 非 2xx status={}", e.getStatusCode().value());
            throw new BizException(ErrorCode.IGS_ERROR);
        } catch (JsonProcessingException e) {
            log.warn("listMapDocs 响应不是合法 JSON");
            throw new BizException(ErrorCode.IGS_ERROR);
        }
    }

    /**
     * 获取地图文档元信息。
     *
     * @return 文档信息 Map，含 SubMapNames / URL / MapCount 等字段
     */
    public Map<String, Object> getMapDocInfo() {
        String url = baseUrl + "/igs/rest/mrcs/docs/" + mapDoc;
        try {
            String body = getBodyWithRetry(url);
            if (body == null || body.isBlank()) throw new BizException(ErrorCode.IGS_ERROR);
            return mapper.readValue(body, new TypeReference<>() {});
        } catch (ResourceAccessException e) {
            throw new BizException(ErrorCode.IGS_UNAVAILABLE);
        } catch (RestClientResponseException e) {
            log.warn("getMapDocInfo 非 2xx status={}", e.getStatusCode().value());
            throw new BizException(ErrorCode.IGS_ERROR);
        } catch (JsonProcessingException e) {
            log.warn("getMapDocInfo 响应不是合法 JSON");
            throw new BizException(ErrorCode.IGS_ERROR);
        }
    }

    // ============================================================== 要素查询

    /**
     * 要素图层的 query 端点。
     * 默认 {@code /igs/rest/services/{doc}/MapServer/{layerId}/query}；
     * 配置 {@code igs.featureEndpoint=feature} 时切回 FeatureServer。
     *
     * <p>为什么默认 MapServer：实测 IGServer 10.7.10.10 的 FeatureServer 只接受
     * <b>单字段</b> {@code outFields}，任意多字段（含 {@code *}）返回 400，
     * 与 {@code where=1=1} 组合必失败；MapServer 支持多字段、{@code orderByFields}、
     * {@code resultOffset}/{@code resultRecordCount} 与 {@code returnCountOnly}（实测 count=5534）。
     * MapServer 会忽略 {@code outFields} 返回全部字段，由 {@link #queryFeaturePage}
     * 按白名单裁剪，仍不外泄 FID（A-05）。见 docs/服务发布清单.md §12.6。
     */
    private String featureLayerPath(String layerId) {
        return baseUrl + "/igs/rest/services/" + mapDoc + "/" + featureServerName + "/" + layerId;
    }

    /**
     * ArcGIS REST Feature Server 风格要素查询（无排序）。
     *
     * @param layerId   图层索引（SPEC §11.2：LAYER_FACILITY=0, DISTRICT=1, STREET=2, RESIDENTIAL=3）
     * @param where     SQL WHERE 片段；空字符串表示无条件
     * @param outFields 逗号分隔的输出字段名；"*" 表示全部
     * @param page      页码（从 1 开始）
     * @param pageSize  每页条数
     * @return 查询结果 JSON Map，含 features / exceededTransferLimit
     */
    public Map<String, Object> queryFeatures(String layerId, String where, String outFields,
                                             int page, int pageSize) {
        return queryFeatures(layerId, where, outFields, null, page, pageSize);
    }

    /**
     * 带排序的要素查询。排序是稳定分页的前提（契约 §4 规则 3：facCode ASC）。
     *
     * <p>分页参数同时下发 {@code resultOffset}（Esri 标准）与 {@code skipCount}
     * （IGServer 兼容别名），二者语义相同；只发其中一个在部分版本上会被忽略。
     *
     * @param orderBy 形如 {@code FAC_CODE ASC}；为空则不排序
     */
    public Map<String, Object> queryFeatures(String layerId, String where, String outFields,
                                             String orderBy, int page, int pageSize) {
        String layerPath = featureLayerPath(layerId) + "/query";

        int offset = Math.max(0, (page - 1) * pageSize);
        String whereClause = (where == null || where.isBlank()) ? "1=1" : where;

        StringBuilder url = new StringBuilder(layerPath)
                .append("?where=").append(urlEncode(whereClause))
                .append("&outFields=").append(urlEncode(outFields == null || outFields.isBlank() ? "*" : outFields))
                .append("&returnGeometry=true")
                .append("&resultOffset=").append(offset)
                .append("&skipCount=").append(offset)
                .append("&resultRecordCount=").append(pageSize);
        if (orderBy != null && !orderBy.isBlank()) {
            url.append("&orderByFields=").append(urlEncode(orderBy));
        }
        url.append("&f=json");

        String urlString = url.toString();

        try {
            String body = getBodyWithRetry(urlString);
            if (body == null || body.isBlank()) throw new BizException(ErrorCode.IGS_ERROR);
            JsonNode root = mapper.readTree(body);

            // Esri REST 约定：error 字段存在即业务失败
            if (root.has("error")) {
                log.warn("queryFeatures IGServer 业务错误 layerId={} error={}",
                        layerId, root.path("error").path("message").asText(""));
                throw new BizException(ErrorCode.IGS_ERROR);
            }

            return mapper.convertValue(root, new TypeReference<>() {});
        } catch (ResourceAccessException e) {
            log.warn("queryFeatures 不可达 layerId={}", layerId);
            throw new BizException(ErrorCode.IGS_UNAVAILABLE);
        } catch (RestClientResponseException e) {
            log.warn("queryFeatures 非 2xx status={} layerId={}", e.getStatusCode().value(), layerId);
            if (e.getStatusCode().isSameCodeAs(HttpStatusCode.valueOf(404))) {
                // 图层路径不存在 → 视为数据未就绪（2002），按 SPEC 禁止伪造数据
                throw new BizException(ErrorCode.DATA_NOT_READY);
            }
            throw new BizException(ErrorCode.IGS_ERROR);
        } catch (JsonProcessingException e) {
            log.warn("queryFeatures 响应不是合法 JSON");
            throw new BizException(ErrorCode.IGS_ERROR);
        }
    }

    // ============================================================== 属性分页查询（API-02）

    /** 一页要素属性 + 满足条件的总数。 */
    public record FeaturePage(int total, List<Map<String, Object>> rows) {
    }

    /**
     * 统计满足条件的要素总数（{@code returnCountOnly=true}）。
     *
     * <p>不能拿当前页条数当 total（A-07），也不能靠 {@code exceededTransferLimit}
     * 推算总数——IGServer 在总数不超过分页上限时并不返回该字段。
     */
    public int queryCount(String layerId, String where) {
        String whereClause = (where == null || where.isBlank()) ? "1=1" : where;
        String url = featureLayerPath(layerId) + "/query"
                + "?where=" + urlEncode(whereClause)
                + "&returnCountOnly=true"
                + "&f=json";
        try {
            String body = getBodyWithRetry(url);
            if (body == null || body.isBlank()) throw new BizException(ErrorCode.IGS_ERROR);
            JsonNode root = mapper.readTree(body);
            if (root.has("error")) {
                log.warn("queryCount IGServer 业务错误 layerId={}", layerId);
                throw new BizException(ErrorCode.IGS_ERROR);
            }
            if (root.has("count")) {
                return root.path("count").asInt(0);
            }
            // 少数版本不支持 returnCountOnly，会原样返回 features，退化为按长度计数
            JsonNode features = root.path("features");
            if (features.isArray()) {
                return features.size();
            }
            throw new BizException(ErrorCode.IGS_ERROR);
        } catch (ResourceAccessException e) {
            log.warn("queryCount 不可达 layerId={}", layerId);
            throw new BizException(ErrorCode.IGS_UNAVAILABLE);
        } catch (RestClientResponseException e) {
            log.warn("queryCount 非 2xx status={} layerId={}", e.getStatusCode().value(), layerId);
            if (e.getStatusCode().isSameCodeAs(HttpStatusCode.valueOf(404))) {
                throw new BizException(ErrorCode.DATA_NOT_READY);
            }
            throw new BizException(ErrorCode.IGS_ERROR);
        } catch (JsonProcessingException e) {
            log.warn("queryCount 响应不是合法 JSON");
            throw new BizException(ErrorCode.IGS_ERROR);
        }
    }

    /**
     * 取一页要素属性（不含几何），属性键统一转成大写，
     * 抵消不同发布版本对字段名大小写的处理差异（{@code FAC_CODE} / {@code fac_code}）。
     *
     * @param outFields 输出字段白名单，MUST 显式列举，禁止 {@code "*"}——否则 FID 等内部字段会外泄（A-05）
     */
    public FeaturePage queryFeaturePage(String layerId, String where, String outFields,
                                        String orderBy, int page, int pageSize) {
        int total = queryCount(layerId, where);
        if (total == 0) {
            return new FeaturePage(0, List.of());
        }

        Map<String, Object> body = queryFeatures(layerId, where, outFields, orderBy, page, pageSize);
        Object featuresNode = body.get("features");
        if (!(featuresNode instanceof List<?> features) || features.isEmpty()) {
            return new FeaturePage(total, List.of());
        }

        List<Map<String, Object>> rows = new ArrayList<>(features.size());
        // MapServer 会忽略 outFields 返回全部字段（含 fid0/objectid），
        // 这里按白名单裁剪，保证内部字段不会流到 service 层（A-05）。
        java.util.Set<String> allowed = whitelist(outFields);
        for (Object item : features) {
            if (!(item instanceof Map<?, ?> feature)) continue;
            Object attributes = feature.get("attributes");
            if (!(attributes instanceof Map<?, ?> attrs)) continue;
            Map<String, Object> upper = new java.util.LinkedHashMap<>(attrs.size() * 2);
            for (Map.Entry<?, ?> entry : attrs.entrySet()) {
                if (entry.getKey() == null) continue;
                String key = String.valueOf(entry.getKey()).toUpperCase(java.util.Locale.ROOT);
                if (allowed != null && !allowed.contains(key)) continue;
                upper.put(key, entry.getValue());
            }
            rows.add(upper);
        }
        return new FeaturePage(total, rows);
    }

    /** 解析 outFields 白名单；{@code null}/{@code *} 表示不过滤。 */
    private static java.util.Set<String> whitelist(String outFields) {
        if (outFields == null || outFields.isBlank() || "*".equals(outFields.trim())) {
            return null;
        }
        java.util.Set<String> set = new java.util.HashSet<>();
        for (String f : outFields.split(",")) {
            String t = f.trim();
            if (!t.isEmpty()) set.add(t.toUpperCase(java.util.Locale.ROOT));
        }
        return set;
    }

    // ============================================================== 网络分析（已迁出至 ManagerClient）

    /**
     * 调用网络分析功能服务（服务区 API-05 依赖）。
     * 规则 A-13：功能服务 MUST 先在工作流编辑器搭好并发布模板。
     *
     * @deprecated 功能服务已改由 {@link ManagerClient#runServiceArea(int, String, String, double)}
     *             经 Manager 调用（IGServer 直连 mrfws 端点会忽略 netClsUrl），本方法仅为兼容保留。
     */
    @Deprecated
    public Map<String, Object> runNetworkAnalysis(Map<String, Object> params) {
        throw new BizException(ErrorCode.DATA_NOT_READY);
    }

    // ============================================================== 重试策略

    /**
     * 带重试的 GET，最多重试 {@link #MAX_RETRIES} 次（含首次共 3 次尝试）。
     *
     * <p>可重试：连接/读超时（{@link ResourceAccessException}）、HTTP 5xx —— 属瞬时故障。
     * <p>不重试：4xx —— 参数或路径错误，重试无意义；且 404 需原样上抛映射成
     * {@link ErrorCode#DATA_NOT_READY}，不能被重试吞掉。
     *
     * @return 响应体（可能为 null，由调用方决定如何处理空体）
     */
    private String getBodyWithRetry(String url) {
        URI uri = URI.create(url);
        for (int attempt = 0; ; attempt++) {
            try {
                return restClient.get().uri(uri).retrieve().body(String.class);
            } catch (ResourceAccessException e) {
                if (attempt >= MAX_RETRIES) throw e;
                log.warn("IGServer 请求不可达，重试 {}/{} url={}", attempt + 1, MAX_RETRIES, url);
                backoff();
            } catch (RestClientResponseException e) {
                if (!e.getStatusCode().is5xxServerError() || attempt >= MAX_RETRIES) throw e;
                log.warn("IGServer 返回 {}，重试 {}/{} url={}",
                        e.getStatusCode().value(), attempt + 1, MAX_RETRIES, url);
                backoff();
            }
        }
    }

    private static void backoff() {
        try {
            Thread.sleep(RETRY_BACKOFF_MS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    // ============================================================== 工具

    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8");
        } catch (java.io.UnsupportedEncodingException e) {
            return s;
        }
    }
}
