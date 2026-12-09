package com.waternet.backend.auth.dto.response;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class LoginLogResponse {

    private Long logId;

    private Integer userId;

    private String userName;

    private String loginIp;

    private LocalDateTime loginTime;

    private Boolean success;

    private String failReason;
}
