package com.example.gis.dto;

import lombok.Data;

/** 登录结果：令牌 + 用户信息。 */
@Data
public class AuthLoginResp {

    private String token;
    private AuthUserResp user;
}
