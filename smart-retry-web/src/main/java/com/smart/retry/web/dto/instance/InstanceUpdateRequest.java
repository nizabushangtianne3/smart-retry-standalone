package com.smart.retry.web.dto.instance;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import lombok.Data;

/**
 * 实例更新请求
 */
@Data
public class InstanceUpdateRequest {

    public static final String IPV4_PORT_PATTERN =
            "^(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}"
                    + "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d):"
                    + "(?:6553[0-5]|655[0-2]\\d|65[0-4]\\d{2}|6[0-4]\\d{3}|[1-5]\\d{4}|[1-9]\\d{0,3})$";

    public static final String INSTANCE_ID_PATTERN = "^(?:(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)\\.){3}"
            + "(?:25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d):"
            + "(?:6553[0-5]|655[0-2]\\d|65[0-4]\\d{2}|6[0-4]\\d{3}|[1-5]\\d{4}|[1-9]\\d{0,3})"
            + "(?:[:@#][0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})?$";
    
    @NotNull(message = "id不能为空")
    private Long id;

    public InstanceUpdateRequest() {
    }
    
    @NotBlank(message = "instanceId不能为空")
    @Pattern(regexp = INSTANCE_ID_PATTERN, message = "instanceId必须是IPv4:端口，可附加启动UUID")
    private String instanceId;
}
