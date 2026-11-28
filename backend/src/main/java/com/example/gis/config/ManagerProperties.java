package com.example.gis.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * MapGIS Server Manager（管理端，端口 9999）连接参数。
 *
 * <p>功能服务（工作流）只能经 Manager 的 {@code POST /manager/workflow/execute} 调用
 * （IGServer 直连 {@code /igs/rest/mrfws/execute/{flowNo}} 会忽略 netClsUrl，硬编码示例网络），
 * 因此后端需要持有管理端登录态（用户名/密码用于登录换取 token）。
 */
@Data
@ConfigurationProperties(prefix = "manager")
public class ManagerProperties {

    private String ip;
    private int port;
    private String username;
    private String password;
    private int timeoutMs = 60000;
}
