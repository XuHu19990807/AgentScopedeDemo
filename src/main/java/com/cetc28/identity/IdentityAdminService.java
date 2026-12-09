package com.cetc28.identity;

import com.cetc28.chat.ChatFileService;
import com.cetc28.chat.ConversationStore;
import com.cetc28.rag.KnowledgeBaseService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 用户 / 角色 / 知识授权 / 审计的管理端业务逻辑。
 *
 * <p>约定：
 * <ul>
 *   <li>受限操作写审计（AUTH_AUDIT），审计失败不影响主流程；</li>
 *   <li>任何授权变化后立即失效 {@link KnowledgeScopeService} 的缓存；</li>
 *   <li>知识域（domain）是现有 RAG 的唯一隔离维度，这里负责把域授予用户/角色。</li>
 * </ul>
 */
@Service
public class IdentityAdminService {

    private static final Logger log = LoggerFactory.getLogger(IdentityAdminService.class);

    private final UserRepository users;
    private final RoleRepository roles;
    private final GrantRepository grants;
    private final DomainRepository domains;
    private final AuditRepository audit;
    private final PasswordHasher hasher;
    private final KnowledgeBaseService knowledgeBase;
    private final KnowledgeScopeService scope;
    private final AuthService authService;
    private final UserProfileService profileService;
    private final ConversationStore conversations;
    private final ChatFileService chatFiles;

    /** 审计日志保留天数；<=0 表示不自动清理。 */
    @Value("${app.audit.retention-days:90}")
    private int auditRetentionDays = 90;

    public IdentityAdminService(UserRepository users,
                                RoleRepository roles,
                                GrantRepository grants,
                                DomainRepository domains,
                                AuditRepository audit,
                                PasswordHasher hasher,
                                KnowledgeBaseService knowledgeBase,
                                KnowledgeScopeService scope,
                                AuthService authService,
                                UserProfileService profileService,
                                ConversationStore conversations,
                                ChatFileService chatFiles) {
        this.users = users;
        this.roles = roles;
        this.grants = grants;
        this.domains = domains;
        this.audit = audit;
        this.hasher = hasher;
        this.knowledgeBase = knowledgeBase;
        this.scope = scope;
        this.authService = authService;
        this.profileService = profileService;
        this.conversations = conversations;
        this.chatFiles = chatFiles;
    }

    /* ---------------- 用户 ---------------- */

    public Map<String, Object> listUsers(String query, int limit, int offset) {
        int pageSize = Math.max(1, Math.min(limit <= 0 ? 50 : limit, 200));
        int start = Math.max(0, offset);
        List<Map<String, Object>> items = new ArrayList<>();
        for (UserAccount user : users.list(query, pageSize, start)) {
            items.add(userView(user));
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("total", users.count(query));
        payload.put("items", items);
        return payload;
    }

    public Map<String, Object> userView(String userId) {
        UserAccount user = users.findById(userId)
                .orElseThrow(() -> IdentityException.notFound("用户不存在"));
        return userView(user);
    }

    public Map<String, Object> userView(UserAccount user) {
        List<UserRole> userRoles = users.findRoles(user.id());
        List<String> domains = domainsOf(user.id());
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("userId", user.id());
        item.put("loginName", user.loginName());
        item.put("displayName", user.displayName());
        item.put("email", user.email());
        item.put("phone", user.phone());
        item.put("source", user.source());
        item.put("externalId", user.externalId());
        item.put("enabled", user.enabled());
        item.put("hasPassword", user.passwordHash() != null && !user.passwordHash().isBlank());
        item.put("roles", userRoles.stream().map(UserRole::code).toList());
        item.put("roleNames", userRoles.stream().map(UserRole::name).toList());
        item.put("domains", domains);
        item.put("createdAt", user.createdAt());
        item.put("updatedAt", user.updatedAt());
        item.put("lastLoginAt", user.lastLoginAt());
        return item;
    }

    public Map<String, Object> createUser(String loginName, String password, String displayName,
                                          String email, String phone, List<String> roleCodes,
                                          List<String> domains, String actorId) {
        String normalized = authService.normalizeLoginName(loginName);
        if (normalized.isBlank()) throw IdentityException.badRequest("登录名不能为空");
        if (password == null || password.length() < 6) throw IdentityException.badRequest("密码至少 6 位");
        if (users.findByLoginName(normalized).isPresent()) {
            throw IdentityException.conflict("登录名已存在: " + normalized);
        }
        long now = System.currentTimeMillis();
        UserAccount user = new UserAccount(
                IdentityIds.user(), normalized, hasher.hash(password),
                blankToNull(displayName), blankToNull(email), blankToNull(phone),
                UserAccount.SOURCE_LOCAL, null, true, now, now, 0);
        users.insert(user);
        users.replaceUserRoles(user.id(), resolveRoleIds(roleCodes, true), now);
        grants.replaceSubjectDomains(GrantRepository.SUBJECT_USER, user.id(), cleanDomains(domains), now);
        scope.invalidate(user.id());
        audit(actorId, "user_create", user.id(), "login=" + normalized);
        return userView(users.findById(user.id()).orElseThrow());
    }

    public Map<String, Object> updateUser(String userId, String displayName, String email, String phone,
                                          Boolean enabled, String actorId) {
        UserAccount user = users.findById(userId)
                .orElseThrow(() -> IdentityException.notFound("用户不存在: " + userId));
        if (Boolean.FALSE.equals(enabled) && isLastAdmin(userId)) {
            throw IdentityException.conflict("不能停用唯一的管理员账号");
        }
        if (Boolean.FALSE.equals(enabled)) {
            authService.revokeSessions(userId);
        }
        users.updateProfile(userId, blankToNull(displayName), blankToNull(email), blankToNull(phone),
                enabled == null ? user.enabled() : enabled, System.currentTimeMillis());
        audit(actorId, "user_update", userId, null);
        return userView(users.findById(userId).orElseThrow());
    }

    public void updatePassword(String userId, String password, String actorId) {
        if (password == null || password.length() < 6) throw IdentityException.badRequest("密码至少 6 位");
        users.findById(userId).orElseThrow(() -> IdentityException.notFound("用户不存在: " + userId));
        users.updatePassword(userId, hasher.hash(password), System.currentTimeMillis());
        authService.revokeSessions(userId);
        audit(actorId, "user_password", userId, null);
    }

    public Map<String, Object> setRoles(String userId, List<String> roleCodes, String actorId) {
        users.findById(userId).orElseThrow(() -> IdentityException.notFound("用户不存在: " + userId));
        List<String> ids = resolveRoleIds(roleCodes, false);
        boolean keepsAdmin = ids.stream().map(roles::findById).flatMap(Optional::stream)
                .anyMatch(role -> UserRole.ADMIN_CODE.equalsIgnoreCase(role.code()));
        if (!keepsAdmin && isLastAdmin(userId)) {
            throw IdentityException.conflict("不能移除唯一管理员的管理员角色");
        }
        // 管理员把自己降级会立即失去管理台访问权，容易表现为“保存后界面进不去”，要求由其他管理员操作。
        if (!keepsAdmin && actorId != null && actorId.equals(userId)) {
            throw IdentityException.conflict("不能移除自己的管理员角色，请让其他管理员操作");
        }
        users.replaceUserRoles(userId, ids, System.currentTimeMillis());
        scope.invalidate(userId);
        audit(actorId, "user_roles", userId, String.join(",", roleCodes == null ? List.of() : roleCodes));
        return userView(users.findById(userId).orElseThrow());
    }

    public Map<String, Object> setDomains(String userId, List<String> domains, String actorId) {
        users.findById(userId).orElseThrow(() -> IdentityException.notFound("用户不存在: " + userId));
        grants.replaceSubjectDomains(GrantRepository.SUBJECT_USER, userId, cleanDomains(domains),
                System.currentTimeMillis());
        scope.invalidate(userId);
        audit(actorId, "user_domains", userId, String.join(",", cleanDomains(domains)));
        return userView(users.findById(userId).orElseThrow());
    }

    public void deleteUser(String userId, String actorId) {
        UserAccount user = users.findById(userId)
                .orElseThrow(() -> IdentityException.notFound("用户不存在: " + userId));
        if (actorId != null && actorId.equals(userId)) {
            throw IdentityException.conflict("不能删除当前登录的账号，请让其他管理员操作");
        }
        if (UserAccount.SOURCE_LOCAL.equals(user.source()) && isLastAdmin(userId)) {
            throw IdentityException.conflict("不能删除唯一的管理员账号");
        }
        authService.revokeSessions(userId);
        try {
            chatFiles.deleteByUser(userId);
        } catch (Exception e) {
            log.warn("清理用户会话附件失败 uid={}: {}", userId, e.getMessage());
        }
        try {
            conversations.deleteAll(userId);
        } catch (Exception e) {
            log.warn("清理用户会话失败 uid={}: {}", userId, e.getMessage());
        }
        grants.deleteBySubject(GrantRepository.SUBJECT_USER, userId);
        users.replaceUserRoles(userId, List.of(), System.currentTimeMillis());
        profileService.deleteAll(userId);
        users.deleteById(userId);
        scope.invalidate(userId);
        audit(actorId, "user_delete", userId, "login=" + user.loginName() + ",hard=true");
    }

    /* ---------------- 角色 ---------------- */

    public List<Map<String, Object>> listRoles() {
        List<Map<String, Object>> items = new ArrayList<>();
        for (UserRole role : roles.list()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("roleId", role.id());
            item.put("code", role.code());
            item.put("name", role.name());
            item.put("description", role.description());
            item.put("builtIn", role.builtIn());
            item.put("userCount", users.countByRole(role.id()));
            item.put("domains", grants.listBySubject(GrantRepository.SUBJECT_ROLE, role.id())
                    .stream().map(KbGrant::domain).toList());
            item.put("createdAt", role.createdAt());
            item.put("updatedAt", role.updatedAt());
            items.add(item);
        }
        return items;
    }

    public Map<String, Object> createRole(String code, String name, String description, String actorId) {
        String normalized = normalizeRoleCode(code);
        if (normalized.isBlank()) throw IdentityException.badRequest("角色编码不能为空");
        if (roles.findByCode(normalized).isPresent()) {
            throw IdentityException.conflict("角色编码已存在: " + normalized);
        }
        long now = System.currentTimeMillis();
        UserRole role = new UserRole(IdentityIds.role(), normalized,
                name == null || name.isBlank() ? normalized : name.trim(),
                blankToNull(description), false, now, now);
        roles.insert(role);
        audit(actorId, "role_create", role.id(), "code=" + normalized);
        return listRoles().stream().filter(item -> role.id().equals(item.get("roleId"))).findFirst()
                .orElseGet(LinkedHashMap::new);
    }

    public Map<String, Object> updateRole(String roleId, String name, String description, String actorId) {
        UserRole role = roles.findById(roleId)
                .orElseThrow(() -> IdentityException.notFound("角色不存在: " + roleId));
        roles.update(roleId, name == null || name.isBlank() ? role.name() : name.trim(),
                blankToNull(description), System.currentTimeMillis());
        scope.invalidateAll();
        audit(actorId, "role_update", roleId, null);
        return listRoles().stream().filter(item -> roleId.equals(item.get("roleId"))).findFirst()
                .orElseGet(LinkedHashMap::new);
    }

    public void deleteRole(String roleId, String actorId) {
        UserRole role = roles.findById(roleId)
                .orElseThrow(() -> IdentityException.notFound("角色不存在: " + roleId));
        if (role.builtIn()) throw IdentityException.forbidden("内置角色不能删除");
        long memberCount = users.countByRole(roleId);
        if (memberCount > 0) throw IdentityException.conflict("角色仍有 " + memberCount + " 个用户，请先解除");
        grants.deleteBySubject(GrantRepository.SUBJECT_ROLE, roleId);
        roles.delete(roleId);
        scope.invalidateAll();
        audit(actorId, "role_delete", roleId, "code=" + role.code());
    }

    public Map<String, Object> setRoleDomains(String roleId, List<String> domains, String actorId) {
        roles.findById(roleId).orElseThrow(() -> IdentityException.notFound("角色不存在: " + roleId));
        grants.replaceSubjectDomains(GrantRepository.SUBJECT_ROLE, roleId, cleanDomains(domains),
                System.currentTimeMillis());
        scope.invalidateAll();
        audit(actorId, "role_domains", roleId, String.join(",", cleanDomains(domains)));
        return listRoles().stream().filter(item -> roleId.equals(item.get("roleId"))).findFirst()
                .orElseGet(LinkedHashMap::new);
    }

    /* ---------------- 知识域与审计 ---------------- */

    /** 知识域清单：注册表 ∪ 文档实际域 ∪ 已授权域，附带文件/分片/授权统计。 */
    public List<Map<String, Object>> listDomains() {
        Map<String, int[]> stats = new TreeMap<>();
        try {
            // 只读 Redis 中的元数据，避免 listUploadedFiles() 在元数据缺失时回源 Milvus 重建（大库会阻塞很久）。
            for (KnowledgeBaseService.FileMeta meta : knowledgeBase.allFileMetas()) {
                String domain = meta.effectiveDomain();
                int[] value = stats.computeIfAbsent(domain, key -> new int[2]);
                value[0] += 1;
                value[1] += meta.chunkCount();
            }
        } catch (Exception e) {
            log.warn("读取知识库文件清单失败，仅返回已注册/已授权域: {}", e.getMessage());
        }
        Map<String, KnowledgeDomain> registry = new LinkedHashMap<>();
        try {
            for (KnowledgeDomain domain : domains.list()) {
                registry.put(domain.key(), domain);
            }
        } catch (Exception e) {
            log.warn("读取知识域注册表失败: {}", e.getMessage());
        }
        Map<String, Long> grantCounts = new LinkedHashMap<>();
        try {
            for (KbGrant grant : grants.listAll()) {
                if (grant.domain() != null && !grant.domain().isBlank()) {
                    grantCounts.merge(grant.domain(), 1L, Long::sum);
                }
            }
        } catch (Exception e) {
            log.warn("读取知识域授权失败: {}", e.getMessage());
        }
        for (String domain : registry.keySet()) {
            stats.computeIfAbsent(domain, key -> new int[2]);
        }
        for (String domain : grantCounts.keySet()) {
            stats.computeIfAbsent(domain, key -> new int[2]);
        }
        stats.computeIfAbsent(KnowledgeDomain.DEFAULT_KEY, key -> new int[2]);

        List<Map<String, Object>> items = new ArrayList<>();
        stats.forEach((domain, counts) -> {
            KnowledgeDomain meta = registry.get(domain);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("domain", domain);
            item.put("name", meta != null && meta.name() != null && !meta.name().isBlank()
                    ? meta.name() : domain);
            item.put("description", meta == null ? null : meta.description());
            item.put("builtIn", (meta != null && meta.builtIn())
                    || KnowledgeDomain.DEFAULT_KEY.equals(domain));
            item.put("files", counts[0]);
            item.put("chunks", counts[1]);
            item.put("grants", grantCounts.getOrDefault(domain, 0L));
            item.put("createdAt", meta == null ? null : meta.createdAt());
            item.put("updatedAt", meta == null ? null : meta.updatedAt());
            items.add(item);
        });
        return items;
    }

    public Map<String, Object> createDomain(String key, String name, String description, String actorId) {
        String normalized = normalizeDomainKey(key);
        if (domains.findByKey(normalized).isPresent()) {
            throw IdentityException.conflict("知识域已存在: " + normalized);
        }
        long now = System.currentTimeMillis();
        KnowledgeDomain domain = new KnowledgeDomain(normalized,
                name == null || name.isBlank() ? normalized : name.trim(),
                blankToNull(description), false, now, now);
        domains.insert(domain);
        audit(actorId, "domain_create", normalized, "name=" + domain.name());
        return domainView(normalized);
    }

    public Map<String, Object> updateDomain(String key, String name, String description, String actorId) {
        KnowledgeDomain domain = domains.findByKey(key)
                .orElseThrow(() -> IdentityException.notFound("知识域不存在: " + key));
        String nextName = name == null || name.isBlank() ? domain.name() : name.trim();
        domains.update(key, nextName, blankToNull(description), System.currentTimeMillis());
        audit(actorId, "domain_update", key, "name=" + nextName);
        return domainView(key);
    }

    public void deleteDomain(String key, String actorId) {
        KnowledgeDomain domain = domains.findByKey(key)
                .orElseThrow(() -> IdentityException.notFound("知识域不存在: " + key));
        if (domain.builtIn() || KnowledgeDomain.DEFAULT_KEY.equals(key)) {
            throw IdentityException.forbidden("内置知识域不能删除");
        }
        long files = countFilesInDomain(key);
        if (files > 0) {
            throw IdentityException.conflict("该知识域下还有 " + files + " 个文档，请先删除或迁移文档");
        }
        long grantCount = grants.countByDomain(key);
        grants.deleteByDomain(key);
        domains.delete(key);
        scope.invalidateAll();
        audit(actorId, "domain_delete", key, "removedGrants=" + grantCount);
    }

    private Map<String, Object> domainView(String key) {
        return listDomains().stream()
                .filter(item -> key.equals(item.get("domain")))
                .findFirst()
                .orElseGet(LinkedHashMap::new);
    }

    private long countFilesInDomain(String key) {
        try {
            return knowledgeBase.allFileMetas().stream()
                    .filter(meta -> key.equals(meta.effectiveDomain()))
                    .count();
        } catch (Exception e) {
            log.warn("统计知识域文档失败 domain={}: {}", key, e.getMessage());
            return 0;
        }
    }

    private static String normalizeDomainKey(String key) {
        String trimmed = key == null ? "" : key.trim();
        if (trimmed.isEmpty()) throw IdentityException.badRequest("知识域标识不能为空");
        if (trimmed.length() > 64) throw IdentityException.badRequest("知识域标识不能超过 64 个字符");
        if (!trimmed.matches("[\\p{L}\\p{N}_.-]+")) {
            throw IdentityException.badRequest("知识域标识只能包含中文、字母、数字、下划线、点和中划线");
        }
        return trimmed;
    }

    /** 审计日志分页：limit 1~200（默认 20），offset 从 0 开始。 */
    public Map<String, Object> listAudit(int limit, int offset) {
        int pageSize = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 200));
        int start = Math.max(0, offset);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("total", audit.count());
        payload.put("limit", pageSize);
        payload.put("offset", start);
        payload.put("items", audit.list(pageSize, start));
        return payload;
    }

    /** 定时清理过期审计日志；cron 与保留天数可在 application.yml / 环境变量中调整。 */
    @Scheduled(cron = "${app.audit.cleanup-cron:0 30 4 * * *}")
    public void cleanupAudit() {
        if (auditRetentionDays <= 0) {
            log.debug("审计日志自动清理已关闭（app.audit.retention-days<=0）");
            return;
        }
        long cutoff = System.currentTimeMillis() - auditRetentionDays * 86_400_000L;
        try {
            int removed = audit.deleteOlderThan(cutoff);
            if (removed > 0) {
                log.info("审计日志清理完成：删除 {} 条早于 {} 天前的记录", removed, auditRetentionDays);
            } else {
                log.debug("审计日志清理完成：没有早于 {} 天前的记录", auditRetentionDays);
            }
        } catch (Exception e) {
            log.warn("审计日志清理失败（保留 {} 天）：{}", auditRetentionDays, e.getMessage());
        }
    }

    public Map<String, Object> profileOf(String userId) {
        return profileService.profileOf(userId);
    }

    /* ---------------- 内部 ---------------- */

    private List<String> domainsOf(String userId) {
        List<String> roleIds = users.findRoleIds(userId);
        Set<String> domains = new LinkedHashSet<>();
        for (KbGrant grant : grants.listEffective(roleIds, userId)) {
            if (grant.domain() != null && !grant.domain().isBlank()) domains.add(grant.domain());
        }
        return new ArrayList<>(domains);
    }

    private List<String> resolveRoleIds(List<String> roleCodes, boolean defaultUserRole) {
        List<String> codes = new ArrayList<>();
        if (roleCodes != null) {
            for (String code : roleCodes) {
                if (code != null && !code.isBlank()) codes.add(code.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (codes.isEmpty() && defaultUserRole) codes.add(UserRole.USER_CODE);
        List<String> ids = new ArrayList<>();
        for (String code : new LinkedHashSet<>(codes)) {
            UserRole role = roles.findByCode(code)
                    .orElseThrow(() -> IdentityException.badRequest("角色不存在: " + code));
            ids.add(role.id());
        }
        return ids;
    }

    private boolean isLastAdmin(String userId) {
        Optional<UserAccount> user = users.findById(userId);
        if (user.isEmpty()) return false;
        boolean isAdmin = users.findRoles(userId).stream()
                .anyMatch(role -> UserRole.ADMIN_CODE.equalsIgnoreCase(role.code()));
        if (!isAdmin) return false;
        Optional<UserRole> adminRole = roles.findByCode(UserRole.ADMIN_CODE);
        long adminCount = adminRole.map(role -> users.countByRole(role.id())).orElse(0L);
        return adminCount <= 1;
    }

    private void audit(String actorId, String action, String targetId, String detail) {
        try {
            audit.insert(actorId, action, targetId, detail, null);
        } catch (Exception e) {
            log.warn("审计写入失败 action={} target={}: {}", action, targetId, e.getMessage());
        }
    }

    private static List<String> cleanDomains(List<String> domains) {
        List<String> cleaned = new ArrayList<>();
        if (domains == null) return cleaned;
        for (String domain : domains) {
            if (domain == null) continue;
            String value = domain.trim();
            if (value.isEmpty()) continue;
            if (value.length() > 200) value = value.substring(0, 200);
            if (!cleaned.contains(value)) cleaned.add(value);
        }
        return cleaned;
    }

    private static String normalizeRoleCode(String code) {
        if (code == null) return "";
        return code.trim().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]", "");
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
