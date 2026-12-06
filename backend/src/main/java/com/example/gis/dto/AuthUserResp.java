package com.example.gis.dto;

import lombok.Data;

/** 当前登录用户（不含任何密码字段）。 */
@Data
public class AuthUserResp {

    private Long id;
    private String username;
    private String realName;
    private String role;
    private String createTime;
}
