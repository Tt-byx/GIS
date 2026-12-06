package com.example.gis.controller;

import com.example.gis.common.BizException;
import com.example.gis.common.ErrorCode;
import com.example.gis.common.R;
import com.example.gis.dto.AuthLoginReq;
import com.example.gis.dto.AuthLoginResp;
import com.example.gis.dto.AuthRegisterReq;
import com.example.gis.dto.AuthUserResp;
import com.example.gis.service.AuthService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 登录注册接口（不在 SPEC/03 原清单内，为"用户体系"新增的一组）：
 * POST /api/v1/auth/register 注册
 * POST /api/v1/auth/login    登录
 * GET  /api/v1/auth/me       当前用户
 * POST /api/v1/auth/logout   退出
 */
@RestController
@RequestMapping("/api/v1/auth")
@RequiredArgsConstructor
public class AuthController {

    private final AuthService authService;

    @PostMapping("/register")
    public R<AuthUserResp> register(@Valid @RequestBody AuthRegisterReq req) {
        return R.ok(authService.register(req.getUsername(), req.getPassword(), req.getRealName()));
    }

    @PostMapping("/login")
    public R<AuthLoginResp> login(@Valid @RequestBody AuthLoginReq req) {
        return R.ok(authService.login(req.getUsername(), req.getPassword()));
    }

    @GetMapping("/me")
    public R<AuthUserResp> me(@RequestHeader(value = "Authorization", required = false) String authorization) {
        String token = stripBearer(authorization);
        AuthUserResp user = authService.userByToken(token);
        if (user == null) {
            throw new BizException(ErrorCode.UNAUTHORIZED);
        }
        return R.ok(user);
    }

    @PostMapping("/logout")
    public R<Void> logout(@RequestHeader(value = "Authorization", required = false) String authorization) {
        authService.logout(stripBearer(authorization));
        return R.ok(null);
    }

    /** "Bearer xxx" → "xxx"。 */
    private static String stripBearer(String authorization) {
        if (authorization == null) {
            return null;
        }
        String value = authorization.trim();
        return value.regionMatches(true, 0, "Bearer ", 0, 7) ? value.substring(7).trim() : value;
    }
}
