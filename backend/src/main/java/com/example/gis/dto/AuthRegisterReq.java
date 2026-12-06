package com.example.gis.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 注册请求。用户名 3–32 位字母/数字/下划线；密码 6–64 位。
 */
@Data
public class AuthRegisterReq {

    @NotBlank(message = "用户名不能为空")
    @Pattern(regexp = "^[A-Za-z0-9_]{3,32}$", message = "用户名只能包含字母、数字、下划线，长度 3–32")
    private String username;

    @NotBlank(message = "密码不能为空")
    @Size(min = 6, max = 64, message = "密码长度需为 6–64 位")
    private String password;

    /** 可选：显示名 */
    @Size(max = 32, message = "显示名最长 32 位")
    private String realName;
}
