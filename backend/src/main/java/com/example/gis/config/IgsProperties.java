package com.example.gis.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * IGServer 连接参数。键名固定为 igs.ip/port/mapDoc/timeoutMs（SPEC/04 §5.2），
 * 业务代码不得再出现 IP、端口或服务地址字面量。
 */
@Data
@ConfigurationProperties(prefix = "igs")
public class IgsProperties {

    private String ip;
    private int port;
    private String mapDoc;
    private int timeoutMs;

    /**
     * 要素查询端点：{@code map}（默认，走 MapServer）或 {@code feature}（走 FeatureServer）。
     *
     * <p>IGServer 10.7.10.10 的 FeatureServer 只接受单字段 {@code outFields}，
     * 多字段一律 400，无法满足 24 字段契约；MapServer 支持多字段与分页，故默认走 map。
     * 见 docs/服务发布清单.md §12.6。
     */
    private String featureEndpoint = "map";
}
