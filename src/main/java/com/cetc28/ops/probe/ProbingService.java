package com.cetc28.ops.probe;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsResource;
import com.cetc28.ops.dto.ProbeReport;
import com.cetc28.ops.dto.ProbeSample;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 探测编排：按资源类型选适配器、兜底异常、维护每个资源的探测带（最近 N 个采样）。
 *
 * <p>探测不消耗 token，是整个系统成本最低、频率最高的一层。
 */
@Service
public class ProbingService {

    private static final Logger log = LoggerFactory.getLogger(ProbingService.class);

    private final Map<String, ProbeAdapter> adapters = new LinkedHashMap<>();
    private final Map<String, Deque<ProbeSample>> bands = new ConcurrentHashMap<>();
    private final OpsProperties props;

    public ProbingService(List<ProbeAdapter> adapterList, OpsProperties props) {
        this.props = props;
        for (ProbeAdapter adapter : adapterList) {
            adapters.put(adapter.type(), adapter);
        }
    }

    public ProbeReport probe(OpsResource resource, Map<String, Object> paramsOverride) {
        Map<String, Object> params = new LinkedHashMap<>();
        if (resource.getParams() != null) params.putAll(resource.getParams());
        if (paramsOverride != null) params.putAll(paramsOverride);

        ProbeAdapter adapter = adapters.get(resource.getResType());
        ProbeResult result;
        if (adapter == null) {
            result = ProbeResult.fail("不支持的探测类型: " + resource.getResType());
        } else {
            try {
                result = adapter.probe(resource, params);
            } catch (Exception e) {
                log.warn("探测异常 resource={} type={}: {}", resource.getResId(), resource.getResType(), e.toString());
                result = ProbeResult.fail("探测异常: " + HttpProbeAdapter.rootMessage(e));
            }
        }
        if (result == null) result = ProbeResult.fail("探测返回空结果");

        ProbeSample sample = ProbeSample.builder()
                .ts(System.currentTimeMillis())
                .up(result.up())
                .latencyMs(result.latencyMs())
                .statusCode(result.statusCode())
                .message(result.message())
                .build();
        Deque<ProbeSample> band = bands.computeIfAbsent(key(resource), k -> new ArrayDeque<>());
        synchronized (band) {
            band.addLast(sample);
            while (band.size() > Math.max(1, props.getProbe().getBandSize())) {
                band.removeFirst();
            }
        }
        return ProbeReport.builder()
                .resourceId(resource.getResId())
                .name(resource.getResName())
                .type(resource.getResType())
                .up(result.up())
                .latencyMs(result.latencyMs())
                .statusCode(result.statusCode())
                .message(result.message())
                .samples(band(resource.getResId(), resource.getTarget()))
                .checkedAt(sample.getTs())
                .build();
    }

    /** 探测带按 (resourceId, target) 隔离：不同任务里同名资源（都叫 r1）不能混在一起。 */
    private static String key(OpsResource resource) {
        return resource.getResId() + "|" + (resource.getTarget() == null ? "" : resource.getTarget());
    }

    public List<ProbeSample> band(String resourceId, String target) {
        Deque<ProbeSample> band = bands.get(resourceId + "|" + (target == null ? "" : target));
        if (band == null) return List.of();
        synchronized (band) {
            return new ArrayList<>(band);
        }
    }

    /** 兼容旧调用：把该 resourceId 下所有目标的采样按时间合并。 */
    public List<ProbeSample> band(String resourceId) {
        List<ProbeSample> merged = new ArrayList<>();
        bands.forEach((k, v) -> {
            if (k.startsWith(resourceId + "|")) {
                synchronized (v) {
                    merged.addAll(v);
                }
            }
        });
        merged.sort(java.util.Comparator.comparingLong(ProbeSample::getTs));
        return merged;
    }

    /** 判定阈值：连续失败/成功次数、延迟告警线，供 VerdictEngine 使用。 */
    public OpsProperties.Probe thresholds() {
        return props.getProbe();
    }
}
