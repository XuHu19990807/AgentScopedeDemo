package com.cetc28.ops.action;

import com.cetc28.ops.config.OpsProperties;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 服务重启/拉起：R2 动作，必须审批后执行。
 *
 * <p>只接受结构化参数（unit 或 container），不接受任意命令字符串；
 * 真正的命令由这里按固定模板拼装，且首 token 必须在白名单内。
 */
@Component
public class RestartServiceAction implements OpsAction {

    private final OpsProperties props;

    public RestartServiceAction(OpsProperties props) {
        this.props = props;
    }

    @Override
    public String type() {
        return "restartService";
    }

    @Override
    public ActionResult execute(ActionContext context) {
        Map<String, Object> params = context.getSpec().getParams() == null ? Map.of() : context.getSpec().getParams();
        String unit = params.get("unit") == null ? null : String.valueOf(params.get("unit"));
        String container = params.get("container") == null ? null : String.valueOf(params.get("container"));
        List<String> argv = new ArrayList<>();
        if (unit != null && !unit.isBlank()) {
            argv.add("systemctl");
            argv.add("restart");
            argv.add(unit.trim());
        } else if (container != null && !container.isBlank()) {
            argv.add("docker");
            argv.add("restart");
            argv.add(container.trim());
        } else {
            return ActionResult.fail("restartService 需要 unit 或 container 参数");
        }
        String head = argv.get(0);
        boolean allowed = props.getProbe().getCommandAllowlist().stream().anyMatch(p -> p.equals(head));
        if (!allowed) {
            return ActionResult.fail("命令不在白名单内: " + head);
        }
        try {
            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            Process process = pb.start();
            boolean finished = process.waitFor(Math.max(5, context.getSpec().getTimeoutSeconds()), TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return ActionResult.fail("重启命令超时");
            }
            String output = read(process);
            int exit = process.exitValue();
            return exit == 0 ? ActionResult.ok(output.isEmpty() ? "重启命令已执行" : output)
                    : ActionResult.fail("重启命令失败，exit=" + exit + " " + output);
        } catch (Exception e) {
            return ActionResult.fail("重启命令异常: " + e.getMessage());
        }
    }

    private static String read(Process process) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && sb.length() < 2000) sb.append(line).append('\n');
        }
        return sb.toString().trim();
    }
}
