package com.example.gis.client;

import com.example.gis.config.ManagerProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * T-021/T-028 ManagerClient 单元测试。
 *
 * 覆盖两件事：
 *   1) 纯函数 —— 工作流响应里的 pointResults[].polygon[] → WKT 转换，以及错误提取；
 *   2) 端到端 —— 用 JDK 内置 HttpServer 模拟 Manager 的登录 + 工作流执行，
 *      验证 X-Token/会话 Cookie 头与 form 参数是否正确携带。
 */
@DisplayName("ManagerClient")
class ManagerClientTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
    }

    // ============================================================ 纯函数：WKT

    @Nested
    @DisplayName("toWkt")
    class ToWkt {

        @Test
        @DisplayName("单个面 → POLYGON，坐标按 x y 空格分隔")
        void shouldConvertSinglePolygon() throws Exception {
            JsonNode pointResults = mapper.readTree(
                    "[{\"polygon\":[{\"x\":1.0,\"y\":2.0},{\"x\":3.0,\"y\":4.0},{\"x\":1.0,\"y\":2.0}]}]");

            assertThat(ManagerClient.toWkt(pointResults))
                    .isEqualTo("POLYGON ((1.0 2.0, 3.0 4.0, 1.0 2.0))");
        }

        @Test
        @DisplayName("多个面 → MULTIPOLYGON")
        void shouldConvertMultiPolygon() throws Exception {
            JsonNode pointResults = mapper.readTree(
                    "[{\"polygon\":[{\"x\":1.0,\"y\":2.0},{\"x\":3.0,\"y\":4.0},{\"x\":1.0,\"y\":2.0}]},"
                            + "{\"polygon\":[{\"x\":5.0,\"y\":6.0},{\"x\":7.0,\"y\":8.0},{\"x\":5.0,\"y\":6.0}]}]");

            assertThat(ManagerClient.toWkt(pointResults))
                    .isEqualTo("MULTIPOLYGON (((1.0 2.0, 3.0 4.0, 1.0 2.0)), "
                            + "((5.0 6.0, 7.0 8.0, 5.0 6.0)))");
        }

        @Test
        @DisplayName("空数组 / 缺 polygon → null")
        void shouldReturnNullOnEmpty() throws Exception {
            assertThat(ManagerClient.toWkt(mapper.readTree("[]"))).isNull();
            assertThat(ManagerClient.toWkt(mapper.readTree("[{\"center\":{\"x\":1,\"y\":2}}]"))).isNull();
        }
    }

    // ============================================================ 纯函数：错误提取

    @Nested
    @DisplayName("firstError")
    class FirstError {

        @Test
        @DisplayName("活动日志含非空 ErrDescription 时返回它")
        void shouldReturnErrDescription() throws Exception {
            JsonNode root = mapper.readTree(
                    "{\"data\":{\"messages\":[{\"ErrDescription\":\"\"},"
                            + "{\"ErrDescription\":\"打开网络类失败\"}]}}");

            assertThat(ManagerClient.firstError(root)).isEqualTo("打开网络类失败");
        }

        @Test
        @DisplayName("全部为空时返回 null")
        void shouldReturnNullWhenNoError() throws Exception {
            JsonNode root = mapper.readTree(
                    "{\"data\":{\"messages\":[{\"ErrDescription\":\"\"}]}}");

            assertThat(ManagerClient.firstError(root)).isNull();
        }
    }

    // ============================================================ 登录加密

    @Test
    @DisplayName("AES 加密结果与 Manager 前端一致")
    void shouldEncryptPasswordLikeManagerFrontend() {
        assertThat(ManagerClient.encrypt("sa.mapgis")).isEqualTo("mRgbfyHxEqXPwNahyBfsMQ==");
    }

    // ============================================================ 端到端

    @Test
    @DisplayName("登录取 token 后执行工作流，带 X-Token + 会话 Cookie + parameters form")
    void shouldLoginThenExecuteAndParseWkt() throws IOException {
        AtomicReference<String> loginBody = new AtomicReference<>();
        AtomicReference<String> executeXToken = new AtomicReference<>();
        AtomicReference<String> executeCookie = new AtomicReference<>();
        AtomicReference<String> executeBody = new AtomicReference<>();

        ManagerClient client = startServer(ex -> {
            String path = ex.getRequestURI().getPath();
            if (path.equals("/manager/user/login")) {
                loginBody.set(readBody(ex));
                byte[] bytes = "{\"code\":1,\"msg\":\"success\",\"token\":\"t123\"}"
                        .getBytes(StandardCharsets.UTF_8);
                ex.getResponseHeaders().add("Set-Cookie", "IGS_MANAGER_ID=s123;path=/;HttpOnly");
                ex.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
                ex.sendResponseHeaders(200, bytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(bytes);
                }
            } else if (path.equals("/manager/workflow/execute")) {
                executeXToken.set(ex.getRequestHeaders().getFirst("X-Token"));
                executeCookie.set(ex.getRequestHeaders().getFirst("Cookie"));
                executeBody.set(readBody(ex));
                respond(ex, 200, """
                        {"code":1,"msg":"","data":{"messages":[],"results":[
                        {"Name":"result","DataType":1,"Value":"{\\"pointResults\\":[{\\"polygon\\":[{\\"x\\":1.0,\\"y\\":2.0},{\\"x\\":3.0,\\"y\\":4.0},{\\"x\\":1.0,\\"y\\":2.0}]}]}"}
                        ]}}
                        """);
            } else {
                respond(ex, 404, "{}");
            }
        });

        String wkt = client.runServiceArea(600366, "gdbp://mapgislocal/wh_facility/fds/ROAD/ncls/ROAD_NET",
                "[{\"x\":114.28,\"y\":30.57,\"capacity\":300}]", 0.005, java.util.Map.of("distance", "400"));

        assertThat(wkt).isEqualTo("POLYGON ((1.0 2.0, 3.0 4.0, 1.0 2.0))");
        assertThat(loginBody.get()).contains("username=admin").contains("password=");
        assertThat(executeXToken.get()).isEqualTo("t123");
        assertThat(executeCookie.get()).isEqualTo("IGS_MANAGER_ID=s123");
        assertThat(executeBody.get())
                .contains("id=600366")
                .contains("netClsUrl")
                .contains("centerPointsJsonInfo")
                .contains("distance")
                .contains("400");
    }

    // ============================================================ 脚手架

    private ManagerClient startServer(HttpHandler handler) throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.start();

        ManagerProperties props = new ManagerProperties();
        props.setIp("127.0.0.1");
        props.setPort(server.getAddress().getPort());
        props.setUsername("admin");
        props.setPassword("sa.mapgis");
        props.setTimeoutMs(3000);
        return new ManagerClient(props, mapper);
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json;charset=UTF-8");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream os = ex.getResponseBody()) {
            os.write(bytes);
        }
    }

    private static String readBody(HttpExchange ex) throws IOException {
        return new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    }
}
