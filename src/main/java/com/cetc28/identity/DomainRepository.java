package com.cetc28.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/** 知识域注册表（KB_DOMAIN）：让"域"成为可管理的独立对象，而不是只由文档/授权隐式产生。 */
@Repository
public class DomainRepository {

    private static final RowMapper<KnowledgeDomain> MAPPER = (rs, rowNum) -> new KnowledgeDomain(
            rs.getString("DOMAIN_KEY"), rs.getString("DOMAIN_NAME"), rs.getString("DESCRIPTION"),
            rs.getInt("BUILT_IN") == 1, rs.getLong("CREATED_AT"), rs.getLong("UPDATED_AT"));

    private final JdbcTemplate jdbc;

    public DomainRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<KnowledgeDomain> list() {
        return jdbc.query("SELECT * FROM KB_DOMAIN ORDER BY BUILT_IN DESC, DOMAIN_KEY", MAPPER);
    }

    public Optional<KnowledgeDomain> findByKey(String key) {
        return jdbc.query("SELECT * FROM KB_DOMAIN WHERE DOMAIN_KEY = ?", MAPPER, key).stream().findFirst();
    }

    public void insert(KnowledgeDomain domain) {
        jdbc.update("INSERT INTO KB_DOMAIN (DOMAIN_KEY, DOMAIN_NAME, DESCRIPTION, BUILT_IN, CREATED_AT, "
                        + "UPDATED_AT) VALUES (?, ?, ?, ?, ?, ?)",
                domain.key(), domain.name(), domain.description(), domain.builtIn() ? 1 : 0,
                domain.createdAt(), domain.updatedAt());
    }

    public void update(String key, String name, String description, long updatedAt) {
        jdbc.update("UPDATE KB_DOMAIN SET DOMAIN_NAME = ?, DESCRIPTION = ?, UPDATED_AT = ? WHERE DOMAIN_KEY = ?",
                name, description, updatedAt, key);
    }

    public void delete(String key) {
        jdbc.update("DELETE FROM KB_DOMAIN WHERE DOMAIN_KEY = ?", key);
    }

    /** 不存在则创建（上传文档/授权时按需登记），已存在则原样保留。 */
    public void ensure(String key, String name, String description, boolean builtIn, long now) {
        if (findByKey(key).isPresent()) return;
        insert(new KnowledgeDomain(key, name == null || name.isBlank() ? key : name, description,
                builtIn, now, now));
    }
}
