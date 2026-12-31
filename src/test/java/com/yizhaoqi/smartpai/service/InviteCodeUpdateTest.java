package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.InviteCode;
import com.yizhaoqi.smartpai.model.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
@Import(InviteCodeService.class)
class InviteCodeUpdateTest {
    @Autowired private EntityManager em;
    @Autowired private InviteCodeService service;
    private InviteCode invite;

    @BeforeEach
    void setUp() {
        User admin = new User();
        admin.setUsername("editor");
        admin.setPassword("unused");
        admin.setRole(User.Role.ADMIN);
        em.persist(admin);
        invite = service.createInviteCode("editor", "DEMO", 1, null);
    }

    @Test
    void unchangedNormalizedCodeOnlyRequiresAdminCheckAndRowLock() {
        LocalDateTime expiry = LocalDateTime.now().plusDays(1).withNano(0);
        Statistics stats = startCounting();

        InviteCode edited = service.update(invite.getId(), "editor", " demo ", 5, expiry);

        assertThat(em.getLockMode(edited)).isEqualTo(LockModeType.PESSIMISTIC_WRITE);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(2);
        em.flush();
        em.clear();
        InviteCode stored = em.find(InviteCode.class, invite.getId());
        assertThat(stored.getCode()).isEqualTo("DEMO");
        assertThat(stored.getMaxUses()).isEqualTo(5);
        assertThat(stored.getExpiresAt()).isEqualTo(expiry);
        assertThat(stored.getUsedCount()).isZero();
    }

    @Test
    void changedCodeStillChecksForConflicts() {
        service.createInviteCode("editor", "TAKEN", 1, null);
        startCounting();

        assertRejected(" taken ", null, "Invite code already exists");
    }

    @Test
    void storedCodeMustMatchExactlyToSkipLookup() {
        invite.setCode("demo");
        Statistics stats = startCounting();

        InviteCode edited = service.update(invite.getId(), "editor", "DEMO", 0, null);

        assertThat(stats.getPrepareStatementCount()).isEqualTo(3);
        assertThat(edited.getCode()).isEqualTo("DEMO");
        assertThat(edited.getMaxUses()).isEqualTo(1);
    }

    @Test
    void nonAdminCannotEditEvenWhenCodeIsUnchanged() {
        User member = invite.getCreatedBy();
        member.setRole(User.Role.USER);
        Statistics stats = startCounting();

        CustomException error = assertThrows(CustomException.class,
                () -> service.update(invite.getId(), "editor", "DEMO", 5, null));

        assertThat(error.getStatus()).isEqualTo(HttpStatus.FORBIDDEN);
        assertThat(stats.getPrepareStatementCount()).isEqualTo(1);
    }

    @Test
    void usedInviteCannotBeEditedEvenWhenCodeIsUnchanged() {
        invite.setUsedCount(1);
        startCounting();
        assertRejected("DEMO", null, "Used invite codes cannot be edited");
    }

    @Test
    void unchangedCodeStillRequiresFutureExpiry() {
        startCounting();
        assertRejected("DEMO", LocalDateTime.now().minusDays(1), "Invite code expiry must be in the future");
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = "  ")
    void emptyCodeIsRejected(String code) {
        startCounting();
        assertRejected(code, null, "Invite code cannot be empty");
    }

    private void assertRejected(String code, LocalDateTime expiry, String message) {
        CustomException error = assertThrows(CustomException.class,
                () -> service.update(invite.getId(), "editor", code, 5, expiry));
        assertThat(error.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(error.getMessage()).isEqualTo(message);
    }

    private Statistics startCounting() {
        em.flush();
        em.clear();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();
        return stats;
    }
}
