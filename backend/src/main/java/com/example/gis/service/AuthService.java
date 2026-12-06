package com.example.gis.service;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.dto.AuthLoginResp;
import com.example.gis.dto.AuthUserResp;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 登录注册：口令用 PBKDF2-HmacSHA256（JDK 自带，无第三方依赖）加盐存储，
 * 登录成功签发随机令牌并落 SYS_TOKEN，前端后续请求带 Authorization: Bearer &lt;token&gt;。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    /** 迭代次数：课程环境够用，又不至于登录卡顿。 */
    private static final int ITERATIONS = 12000;
    private static final int KEY_BITS = 256;
    /** 令牌有效期（天）。 */
    private static final int TOKEN_DAYS = 7;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final SecureRandom RANDOM = new SecureRandom();

    private final JdbcTemplate jdbc;

    // ================================================================ 对外

    /** 注册：用户名唯一，成功即返回用户信息（不自动登录）。 */
    @Transactional
    public AuthUserResp register(String username, String password, String realName) {
        String name = username == null ? "" : username.trim();
        Integer exists = jdbc.queryForObject(
                "SELECT COUNT(*) FROM SYS_USER WHERE USERNAME = ?", Integer.class, name);
        if (exists != null && exists > 0) {
            throw new BizException(ErrorCode.USERNAME_EXISTS);
        }
        String salt = newSalt();
        String hash = hash(password, salt);
        jdbc.update("""
                INSERT INTO SYS_USER (USERNAME, PASSWORD_HASH, SALT, REAL_NAME, ROLE, STATUS)
                VALUES (?, ?, ?, ?, 'USER', 1)
                """, name, hash, salt, blankToNull(realName));
        log.info("注册成功 username={}", name);
        return findByUsername(name);
    }

    /** 登录：校验口令 → 签发令牌（7 天）→ 更新最后登录时间。 */
    @Transactional
    public AuthLoginResp login(String username, String password) {
        String name = username == null ? "" : username.trim();
        Map<String, Object> row = queryUserRow(name);
        // 用户不存在与口令错误给同一个提示，避免被枚举账号
        if (row == null || !Integer.valueOf(1).equals(toInt(row.get("STATUS")))) {
            throw new BizException(ErrorCode.LOGIN_FAILED);
        }
        String expected = String.valueOf(row.get("PASSWORD_HASH"));
        String salt = String.valueOf(row.get("SALT"));
        if (!expected.equalsIgnoreCase(hash(password, salt))) {
            throw new BizException(ErrorCode.LOGIN_FAILED);
        }
        String token = newToken();
        jdbc.update("INSERT INTO SYS_TOKEN (TOKEN, USER_ID, EXPIRE_TIME) VALUES (?, ?, ?)",
                token, row.get("ID"), LocalDateTime.now().plusDays(TOKEN_DAYS));
        jdbc.update("UPDATE SYS_USER SET LAST_LOGIN = NOW() WHERE ID = ?", row.get("ID"));
        // 顺手清理过期令牌，避免表无限增长
        jdbc.update("DELETE FROM SYS_TOKEN WHERE EXPIRE_TIME < NOW()");

        AuthLoginResp resp = new AuthLoginResp();
        resp.setToken(token);
        resp.setUser(toUser(row));
        log.info("登录成功 username={}", name);
        return resp;
    }

    /** 令牌是否有效。 */
    public boolean validate(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM SYS_TOKEN WHERE TOKEN = ? AND EXPIRE_TIME > NOW()",
                Integer.class, token);
        return count != null && count > 0;
    }

    /** 按令牌取当前用户；令牌失效返回 null。 */
    public AuthUserResp userByToken(String token) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT U.ID, U.USERNAME, U.REAL_NAME, U.ROLE, U.STATUS, U.CREATE_TIME
                  FROM SYS_TOKEN T JOIN SYS_USER U ON U.ID = T.USER_ID
                 WHERE T.TOKEN = ? AND T.EXPIRE_TIME > NOW()
                """, token);
        if (rows.isEmpty()) {
            return null;
        }
        Map<String, Object> row = rows.get(0);
        if (!Integer.valueOf(1).equals(toInt(row.get("STATUS")))) {
            return null;
        }
        return toUser(row);
    }

    /** 退出：删除该令牌。 */
    public void logout(String token) {
        if (token != null && !token.isBlank()) {
            jdbc.update("DELETE FROM SYS_TOKEN WHERE TOKEN = ?", token);
        }
    }

    // ================================================================ 内部

    private AuthUserResp findByUsername(String username) {
        Map<String, Object> row = queryUserRow(username);
        if (row == null) {
            throw new BizException(ErrorCode.NOT_FOUND);
        }
        return toUser(row);
    }

    private Map<String, Object> queryUserRow(String username) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT ID, USERNAME, REAL_NAME, ROLE, STATUS, PASSWORD_HASH, SALT, CREATE_TIME"
                        + " FROM SYS_USER WHERE USERNAME = ?", username);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private AuthUserResp toUser(Map<String, Object> row) {
        AuthUserResp user = new AuthUserResp();
        user.setId(((Number) row.get("ID")).longValue());
        user.setUsername(String.valueOf(row.get("USERNAME")));
        Object realName = row.get("REAL_NAME");
        user.setRealName(realName == null ? null : String.valueOf(realName));
        user.setRole(String.valueOf(row.get("ROLE")));
        Object created = row.get("CREATE_TIME");
        // MySQL Connector/J 对 DATETIME 可能返回 Timestamp 或 LocalDateTime，两种都接
        if (created instanceof java.sql.Timestamp ts) {
            user.setCreateTime(ts.toLocalDateTime().format(TIME_FMT));
        } else if (created instanceof java.time.LocalDateTime ldt) {
            user.setCreateTime(ldt.format(TIME_FMT));
        }
        return user;
    }

    private static String newSalt() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    private static String newToken() {
        return UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
    }

    /** PBKDF2-HmacSHA256 派生，返回十六进制摘要。 */
    static String hash(String password, String saltHex) {
        try {
            byte[] salt = HexFormat.of().parseHex(saltHex);
            PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, ITERATIONS, KEY_BITS);
            SecretKeyFactory factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            return HexFormat.of().formatHex(factory.generateSecret(spec).getEncoded());
        } catch (Exception e) {
            throw new BizException(ErrorCode.SYSTEM_ERROR, e);
        }
    }

    private static Integer toInt(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
