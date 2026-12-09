package com.cetc28.ops.util;

import com.cetc28.identity.IdentityIds;

/** Ops 模块主键生成，前缀区分实体，便于日志排查。 */
public final class OpsId {

    private OpsId() {
    }

    public static String resource() {
        return IdentityIds.of("opsres");
    }

    public static String task() {
        return IdentityIds.of("opst");
    }

    public static String run() {
        return IdentityIds.of("opsrun");
    }

    public static String step() {
        return IdentityIds.of("opsstep");
    }

    public static String incident() {
        return IdentityIds.of("opsinc");
    }

    public static String approval() {
        return IdentityIds.of("opsapr");
    }

    public static String notification() {
        return IdentityIds.of("opsntf");
    }

    public static String event() {
        return IdentityIds.of("opsevt");
    }
}
