package com.cetc28.identity;

/** 知识域注册项：key 是检索过滤用的稳定标识，name/description 仅用于展示。 */
public record KnowledgeDomain(String key, String name, String description, boolean builtIn,
                              long createdAt, long updatedAt) {

    public static final String DEFAULT_KEY = "default";
}
