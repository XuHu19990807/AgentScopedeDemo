package com.cetc28.ops.probe;

import com.cetc28.ops.domain.OpsResource;

import java.util.Map;

/** 探测适配器：新增一种被监控对象 = 实现一个 {@code type()} 唯一的 Bean。 */
public interface ProbeAdapter {

    /** http | tcp | icmp | command | mcp | mock */
    String type();

    ProbeResult probe(OpsResource resource, Map<String, Object> params);
}
