package com.example.gis.client;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.config.ManagerProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * MapGIS Server Manager（管理端）HTTP 客户端。
 *
 * <p>只封装 T-021 网络分析功能服务（服务区分析工作流）所需的调用：
 * 登录换取 token + 会话，再执行工作流并把结果多边形坐标转成 WKT。
 *
 * <p>为什么不用 IGServer 直连 {@code /igs/rest/mrfws/execute/{flowNo}}：
 * 实测该端点忽略 {@code netClsUrl} 参数，硬编码示例网络“武汉道路网”，
 * 只有 Manager 的 {@code POST /manager/workflow/execute}（form 携带
 * {@code parameters=[{key,value}...]}）会把 netClsUrl 真正绑定到活动上。
 */
@Slf4j
@Component
public class ManagerClient {

    /** Manager 前端登录表单固定的 AES 密钥（ECB/PKCS7，Base64 输出），非秘密，见 login JS。 */
    private static final String AES_KEY = "313233343536373a";
    /** token 缓存时长：25 分钟，低于 Manager 默认 SessionTimeout 30 分钟，留余量。 */
    private static final long TOKEN_TTL_MS = 25 * 60 * 1000L;

    private final String baseUrl;
    private final String username;
    private final String password;
    private final ObjectMapper mapper;
    private final RestClient restClient;

    private volatile String token;
    private volatile String sessionId;
    private volatile long tokenExpireAt;

    /** 工作流参数：{@code [{"key":...,"value":...}]} 结构。 */
    private record Param(String key, String value) {
    }

    public ManagerClient(ManagerProperties props, ObjectMapper mapper) {
        this.baseUrl = String.format("http://%s:%d", props.getIp(), props.getPort());
        this.username = props.getUsername();
        this.password = props.getPassword();
        this.mapper = mapper;

        Duration timeout = Duration.ofMillis(props.getTimeoutMs());
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) timeout.toMillis());
        factory.setReadTimeout((int) timeout.toMillis());
        this.restClient = RestClient.builder().requestFactory(factory).build();
    }

    /**
     * 执行“服务区分析”功能服务，返回服务区几何 WKT（POLYGON / MULTIPOLYGON）。
     *
     * <p>错误映射与 {@code IgsClient} 保持一致：
     * <ul>
     *   <li>“打开网络类失败” → {@link ErrorCode#DATA_NOT_READY}(2002)</li>
     *   <li>其它工作流异常 / 无几何 → {@link ErrorCode#IGS_ERROR}(3002)</li>
     *   <li>Manager 不可达 → {@link ErrorCode#IGS_UNAVAILABLE}(3001)</li>
     * </ul>
     */
    public String runServiceArea(int flowNo, String netClsUrl, String centerPointsJson, double nearDis) {
        return runServiceArea(flowNo, netClsUrl, centerPointsJson, nearDis, Map.of());
    }

    /**
     * 同上，并追加工作流自定义参数（方案 A：把“权值范围”绑定成入参后，用 {@code extraParams} 传值）。
     *
     * @param extraParams 额外入参，如 {@code {"distance":"400"}}；为空表示工作流用固定范围
     */
    public String runServiceArea(int flowNo, String netClsUrl, String centerPointsJson, double nearDis,
                                 Map<String, String> extraParams) {
        ensureLogin();

        List<Param> params = new ArrayList<>(List.of(
                new Param("netClsUrl", netClsUrl),
                new Param("centerPointsJsonInfo", centerPointsJson),
                new Param("nearDis", String.valueOf(nearDis)),
                new Param("compress", "false"),
                new Param("compressionRatio", "1"),
                new Param("result", "")));
        extraParams.forEach((key, value) -> params.add(new Param(key, value)));

        String body = execute(flowNo, writeJson(params));
        return parseWkt(body);
    }

    // ============================================================ 登录 / 会话

    private synchronized void ensureLogin() {
        long now = System.currentTimeMillis();
        if (token != null && sessionId != null && now < tokenExpireAt) {
            return;
        }
        login();
    }

    private synchronized void login() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("username", username);
        form.add("password", encryptPassword());
        try {
            ResponseEntity<String> resp = restClient.post()
                    .uri(baseUrl + "/manager/user/login")
                    .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                    .body(form)
                    .retrieve()
                    .toEntity(String.class);
            JsonNode root = mapper.readTree(resp.getBody());
            if (root.path("code").asInt() != 1) {
                log.warn("Manager 登录失败 code={} msg={}", root.path("code").asInt(), root.path("msg").asText());
                throw new BizException(ErrorCode.IGS_ERROR);
            }
            this.token = root.path("token").asText();
            this.sessionId = extractSessionId(resp.getHeaders());
            this.tokenExpireAt = System.currentTimeMillis() + TOKEN_TTL_MS;
        } catch (ResourceAccessException e) {
            throw new BizException(ErrorCode.IGS_UNAVAILABLE);
        } catch (RestClientResponseException e) {
            log.warn("Manager 登录返回 HTTP {}", e.getStatusCode().value());
            throw new BizException(ErrorCode.IGS_ERROR);
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.IGS_ERROR);
        }
    }

    private static String extractSessionId(HttpHeaders headers) {
        List<String> cookies = headers.get(HttpHeaders.SET_COOKIE);
        if (cookies == null) {
            return null;
        }
        for (String cookie : cookies) {
            for (String part : cookie.split(";")) {
                String trimmed = part.trim();
                if (trimmed.startsWith("IGS_MANAGER_ID=")) {
                    return trimmed.substring("IGS_MANAGER_ID=".length());
                }
            }
        }
        return null;
    }

    private String encryptPassword() {
        return encrypt(password);
    }

    /** AES-ECB/PKCS7 加密（密钥为 Manager 前端约定值），Base64 输出。包内可见供测试。 */
    static String encrypt(String plaintext) {
        try {
            byte[] key = AES_KEY.getBytes(StandardCharsets.UTF_8);
            Cipher cipher = Cipher.getInstance("AES/ECB/PKCS5Padding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] encrypted = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(encrypted);
        } catch (Exception e) {
            log.warn("Manager 密码加密失败: {}", e.getMessage());
            throw new BizException(ErrorCode.SYSTEM_ERROR);
        }
    }

    // ============================================================ 工作流执行

    private String execute(int flowNo, String paramsJson) {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("id", String.valueOf(flowNo));
        form.add("parameters", paramsJson);

        // 401 表示 token/会话失效，重新登录后重试一次。
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                // Manager 对 /workflow/execute 返回 application/octet-stream，
                // 用 byte[] 接收再按 UTF-8 解码，避免 String 转换器拒收该 content-type。
                ResponseEntity<byte[]> resp = restClient.post()
                        .uri(baseUrl + "/manager/workflow/execute")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .header("X-Token", token)
                        .header(HttpHeaders.COOKIE, "IGS_MANAGER_ID=" + sessionId)
                        .body(form)
                        .retrieve()
                        .toEntity(byte[].class);
                byte[] body = resp.getBody();
                return body == null ? null : new String(body, StandardCharsets.UTF_8);
            } catch (ResourceAccessException e) {
                throw new BizException(ErrorCode.IGS_UNAVAILABLE);
            } catch (RestClientResponseException e) {
                if (e.getStatusCode().value() == 401 && attempt == 0) {
                    log.warn("Manager 会话失效，重新登录 flowNo={}", flowNo);
                    login();
                    continue;
                }
                log.warn("服务区分析工作流返回 HTTP {} flowNo={}", e.getStatusCode().value(), flowNo);
                throw new BizException(ErrorCode.IGS_ERROR);
            }
        }
        throw new BizException(ErrorCode.IGS_ERROR);
    }

    // ============================================================ 响应解析

    private String parseWkt(String body) {
        if (body == null || body.isBlank()) {
            throw new BizException(ErrorCode.IGS_ERROR);
        }
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.IGS_ERROR);
        }

        String error = firstError(root);
        if (error != null) {
            log.warn("服务区分析工作流返回异常: {}", error);
            if (error.contains("打开网络类") || error.contains("网络类")) {
                throw new BizException(ErrorCode.DATA_NOT_READY);
            }
            throw new BizException(ErrorCode.IGS_ERROR);
        }

        String value = resultValue(root);
        if (value == null || value.isBlank()) {
            log.warn("服务区分析工作流未返回结果");
            throw new BizException(ErrorCode.IGS_ERROR);
        }
        JsonNode resultObj;
        try {
            resultObj = mapper.readTree(value);
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.IGS_ERROR);
        }

        String wkt = toWkt(resultObj.path("pointResults"));
        if (wkt == null) {
            log.warn("服务区分析未返回几何");
            throw new BizException(ErrorCode.IGS_ERROR);
        }
        return wkt;
    }

    /** 取工作流各活动日志中第一个非空 ErrDescription。 */
    static String firstError(JsonNode root) {
        JsonNode messages = root.path("data").path("messages");
        if (messages.isArray()) {
            for (JsonNode message : messages) {
                String err = message.path("ErrDescription").asText("");
                if (!err.isBlank()) {
                    return err;
                }
            }
        }
        return null;
    }

    /** 取输出参数 {@code result} 的 Value（完整结果 JSON 字符串）。 */
    private static String resultValue(JsonNode root) {
        JsonNode results = root.path("data").path("results");
        if (results.isArray()) {
            for (JsonNode result : results) {
                if ("result".equals(result.path("Name").asText())) {
                    return result.path("Value").asText(null);
                }
            }
        }
        return null;
    }

    /**
     * 把 {@code pointResults[].polygon[]}（坐标数组）转成 WKT。
     * 单个面 → POLYGON，多个面 → MULTIPOLYGON。
     * MapGIS 返回的每个 polygon 已是闭合环（首尾点相同）。
     */
    static String toWkt(JsonNode pointResults) {
        List<String> rings = new ArrayList<>();
        if (pointResults != null && pointResults.isArray()) {
            for (JsonNode pointResult : pointResults) {
                JsonNode polygon = pointResult.path("polygon");
                if (!polygon.isArray()) {
                    continue;
                }
                StringBuilder ring = new StringBuilder("(");
                for (int i = 0; i < polygon.size(); i++) {
                    JsonNode pt = polygon.get(i);
                    if (i > 0) {
                        ring.append(", ");
                    }
                    ring.append(pt.path("x").asDouble()).append(" ").append(pt.path("y").asDouble());
                }
                ring.append(")");
                rings.add(ring.toString());
            }
        }
        if (rings.isEmpty()) {
            return null;
        }
        if (rings.size() == 1) {
            return "POLYGON (" + rings.get(0) + ")";
        }
        StringBuilder wkt = new StringBuilder("MULTIPOLYGON (");
        for (int i = 0; i < rings.size(); i++) {
            if (i > 0) {
                wkt.append(", ");
            }
            wkt.append("(").append(rings.get(i)).append(")");
        }
        return wkt.append(")").toString();
    }

    private String writeJson(Object value) {
        try {
            return mapper.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new BizException(ErrorCode.SYSTEM_ERROR);
        }
    }
}
