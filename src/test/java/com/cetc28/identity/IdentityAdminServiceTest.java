package com.cetc28.identity;

import com.cetc28.chat.ChatFileService;
import com.cetc28.chat.ConversationStore;
import com.cetc28.rag.KnowledgeBaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IdentityAdminServiceTest {

    private UserRepository users;
    private RoleRepository roles;
    private GrantRepository grants;
    private DomainRepository domains;
    private AuditRepository audit;
    private KnowledgeBaseService knowledgeBase;
    private UserProfileService profileService;
    private ConversationStore conversations;
    private ChatFileService chatFiles;
    private IdentityAdminService service;

    @BeforeEach
    void setUp() {
        users = mock(UserRepository.class);
        roles = mock(RoleRepository.class);
        grants = mock(GrantRepository.class);
        domains = mock(DomainRepository.class);
        when(domains.list()).thenReturn(List.of());
        audit = mock(AuditRepository.class);
        knowledgeBase = mock(KnowledgeBaseService.class);
        profileService = mock(UserProfileService.class);
        conversations = mock(ConversationStore.class);
        chatFiles = mock(ChatFileService.class);
        service = new IdentityAdminService(users, roles, grants, domains, audit,
                mock(PasswordHasher.class), knowledgeBase, mock(KnowledgeScopeService.class),
                mock(AuthService.class), profileService, conversations, chatFiles);
    }

    @Test
    void adminCannotRemoveOwnAdminRole() {
        UserAccount user = new UserAccount("u_1", "alice", "hash", "Alice", null, null,
                UserAccount.SOURCE_LOCAL, null, true, 1L, 1L, 0L);
        UserRole userRole = new UserRole("r_user", UserRole.USER_CODE, "普通用户", "", true, 1L, 1L);
        when(users.findById("u_1")).thenReturn(Optional.of(user));
        when(roles.findByCode(UserRole.USER_CODE)).thenReturn(Optional.of(userRole));
        when(users.findRoles("u_1")).thenReturn(List.of(userRole));

        IdentityException error = assertThrows(IdentityException.class,
                () -> service.setRoles("u_1", List.of(UserRole.USER_CODE), "u_1"));

        assertEquals(HttpStatus.CONFLICT, error.status());
        assertTrue(error.getMessage().contains("自己的管理员角色"));
        verify(users, never()).replaceUserRoles(anyString(), anyList(), anyLong());
    }

    @Test
    void domainsFallBackToGrantsWhenKnowledgeBaseUnavailable() {
        when(knowledgeBase.allFileMetas()).thenThrow(new IllegalStateException("redis down"));
        when(grants.listAll()).thenReturn(List.of(
                new KbGrant("g1", GrantRepository.SUBJECT_USER, "u_1", "ops",
                        GrantRepository.ACCESS_READ, 1L)));

        List<Map<String, Object>> domains = service.listDomains();

        assertThat(domains).extracting(item -> item.get("domain")).contains("default", "ops");
    }

    @Test
    void deleteUserPurgesAccountAndOwnedData() {
        UserAccount user = new UserAccount("u_2", "bob", "hash", "Bob", null, null,
                UserAccount.SOURCE_SSO, "erp-2", true, 1L, 1L, 0L);
        when(users.findById("u_2")).thenReturn(Optional.of(user));

        service.deleteUser("u_2", "u_1");

        verify(users).deleteById("u_2");
        verify(users, never()).setEnabled(anyString(), org.mockito.ArgumentMatchers.anyBoolean(), anyLong());
        verify(profileService).deleteAll("u_2");
        verify(conversations).deleteAll("u_2");
        verify(chatFiles).deleteByUser("u_2");
        verify(grants).deleteBySubject(GrantRepository.SUBJECT_USER, "u_2");
    }

    @Test
    void adminCannotDeleteSelf() {
        UserAccount user = new UserAccount("u_1", "alice", "hash", "Alice", null, null,
                UserAccount.SOURCE_LOCAL, null, true, 1L, 1L, 0L);
        when(users.findById("u_1")).thenReturn(Optional.of(user));

        IdentityException error = assertThrows(IdentityException.class,
                () -> service.deleteUser("u_1", "u_1"));

        assertEquals(HttpStatus.CONFLICT, error.status());
        assertTrue(error.getMessage().contains("当前登录"));
        verify(users, never()).deleteById(anyString());
    }

    @Test
    void createDomainNormalizesAndRegisters() {
        when(domains.findByKey("ops")).thenReturn(Optional.empty());
        when(domains.list()).thenReturn(List.of(
                new KnowledgeDomain("ops", "运营域", null, false, 1L, 1L)));
        when(knowledgeBase.allFileMetas()).thenReturn(List.of());
        when(grants.listAll()).thenReturn(List.of());

        Map<String, Object> created = service.createDomain(" ops ", "运营域", null, "u_1");

        verify(domains).insert(org.mockito.ArgumentMatchers.argThat(domain ->
                "ops".equals(domain.key()) && "运营域".equals(domain.name()) && !domain.builtIn()));
        assertThat(created).containsEntry("domain", "ops").containsEntry("name", "运营域");
    }

    @Test
    void createDomainRejectsDuplicateAndInvalidKey() {
        when(domains.findByKey("ops")).thenReturn(Optional.of(
                new KnowledgeDomain("ops", "ops", null, false, 1L, 1L)));

        IdentityException duplicate = assertThrows(IdentityException.class,
                () -> service.createDomain("ops", null, null, "u_1"));
        assertEquals(HttpStatus.CONFLICT, duplicate.status());

        IdentityException invalid = assertThrows(IdentityException.class,
                () -> service.createDomain("bad key!", null, null, "u_1"));
        assertEquals(HttpStatus.BAD_REQUEST, invalid.status());
    }

    @Test
    void deleteDomainRejectsBuiltInAndDomainsWithFiles() {
        when(domains.findByKey("default")).thenReturn(Optional.of(
                new KnowledgeDomain("default", "默认域", null, true, 1L, 1L)));
        assertEquals(HttpStatus.FORBIDDEN, assertThrows(IdentityException.class,
                () -> service.deleteDomain("default", "u_1")).status());

        when(domains.findByKey("ops")).thenReturn(Optional.of(
                new KnowledgeDomain("ops", "ops", null, false, 1L, 1L)));
        when(knowledgeBase.allFileMetas()).thenReturn(List.of(
                new KnowledgeBaseService.FileMeta("a.txt", 10, "2026-01-01", 1, "text",
                        null, 0, false, 0, 0L, "ops")));

        assertEquals(HttpStatus.CONFLICT, assertThrows(IdentityException.class,
                () -> service.deleteDomain("ops", "u_1")).status());
        verify(domains, never()).delete("ops");
    }

    @Test
    void deleteDomainRemovesGrants() {
        when(domains.findByKey("ops")).thenReturn(Optional.of(
                new KnowledgeDomain("ops", "ops", null, false, 1L, 1L)));
        when(knowledgeBase.allFileMetas()).thenReturn(List.of());
        when(grants.countByDomain("ops")).thenReturn(2L);

        service.deleteDomain("ops", "u_1");

        verify(grants).deleteByDomain("ops");
        verify(domains).delete("ops");
    }

    @Test
    void listAuditReturnsPagedResult() {
        AuditEntry entry = new AuditEntry("a_1", "u_1", "login_success", "u_1", "ok", "127.0.0.1", 1L);
        when(audit.count()).thenReturn(123L);
        when(audit.list(20, 40)).thenReturn(List.of(entry));

        Map<String, Object> page = service.listAudit(20, 40);

        assertThat(page.get("total")).isEqualTo(123L);
        assertThat(page.get("limit")).isEqualTo(20);
        assertThat(page.get("offset")).isEqualTo(40);
        assertThat((List<?>) page.get("items")).hasSize(1);
    }

    @Test
    void cleanupAuditDeletesRowsOlderThanRetention() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "auditRetentionDays", 30);
        when(audit.deleteOlderThan(anyLong())).thenReturn(5);
        long before = System.currentTimeMillis();

        service.cleanupAudit();

        org.mockito.ArgumentCaptor<Long> captor = org.mockito.ArgumentCaptor.forClass(Long.class);
        verify(audit).deleteOlderThan(captor.capture());
        long day = 86_400_000L;
        assertThat(captor.getValue()).isBetween(before - 30 * day - 1_000, System.currentTimeMillis() - 30 * day + 1_000);
    }

    @Test
    void cleanupAuditSkipsWhenRetentionDisabled() {
        org.springframework.test.util.ReflectionTestUtils.setField(service, "auditRetentionDays", 0);

        service.cleanupAudit();

        verify(audit, never()).deleteOlderThan(anyLong());
    }
}
