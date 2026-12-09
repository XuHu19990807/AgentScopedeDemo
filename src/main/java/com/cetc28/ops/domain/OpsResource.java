package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/** 被监控的资源：设备、服务、接口或命令探针。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsResource {

    private String resId;
    private String userId;
    private String resName;

    /** http | tcp | icmp | command | mcp | mock */
    private String resType;

    /** URL / host:port / host / 命令名 / serverId:tool */
    private String target;

    /** 探测参数（超时、断言、期望状态码等） */
    @Builder.Default
    private Map<String, Object> params = new LinkedHashMap<>();

    /** 指向 ops.secrets.* 配置项，密钥不落库 */
    private String secretRef;

    @Builder.Default
    private boolean enabled = true;

    private String tags;
    private long createdAt;
    private long updatedAt;
}
