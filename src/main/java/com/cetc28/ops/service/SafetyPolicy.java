package com.cetc28.ops.service;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.ActionSpec;
import org.springframework.stereotype.Service;

/**
 * 动作安全分级：把"模型建议的动作"约束到组织允许的边界内。
 *
 * <p>三条硬规则：
 * <ol>
 *   <li>缺省按 R1 处理，模型不能通过省略 level 降低风险等级；</li>
 *   <li>级别达到 {@code ops.actions.require-approval-level}（默认 R2）必须审批；</li>
 *   <li>级别高于任务声明的 {@code autoLevel} 必须审批，与全局阈值取"更严格者"。</li>
 * </ol>
 */
@Service
public class SafetyPolicy {

    private final OpsProperties props;

    public SafetyPolicy(OpsProperties props) {
        this.props = props;
    }

    public OpsEnums.ActionLevel levelOf(ActionSpec spec) {
        OpsEnums.ActionLevel declared = OpsEnums.ActionLevel.parse(spec.getLevel());
        // 命令本身带有的最低风险级别：只读动作永远不能被标成 R0 之外的高危，
        // 但高危命令不能被模型标低——以两者较高者为准。
        OpsEnums.ActionLevel floor = floorOf(spec.getCommand());
        return declared.rank() >= floor.rank() ? declared : floor;
    }

    public boolean needsApproval(ActionSpec spec, OpsTask task) {
        OpsEnums.ActionLevel level = levelOf(spec);
        OpsEnums.ActionLevel globalMin = OpsEnums.ActionLevel.parse(props.getActions().getRequireApprovalLevel());
        OpsEnums.ActionLevel auto = OpsEnums.ActionLevel.parse(task == null ? null : task.getAutoLevel());
        boolean overGlobal = level.rank() >= globalMin.rank();
        boolean overTask = level.rank() > auto.rank();
        return overGlobal || overTask;
    }

    public OpsEnums.ActionLevel autoLevelOf(OpsTask task) {
        return OpsEnums.ActionLevel.parse(task == null ? null : task.getAutoLevel());
    }

    private OpsEnums.ActionLevel floorOf(String command) {
        if (command == null) return OpsEnums.ActionLevel.R1;
        return switch (command) {
            case "logCollect", "notify" -> OpsEnums.ActionLevel.R0;
            case "http" -> OpsEnums.ActionLevel.R1;
            case "restartService", "mcp" -> OpsEnums.ActionLevel.R2;
            default -> OpsEnums.ActionLevel.R2;
        };
    }
}
