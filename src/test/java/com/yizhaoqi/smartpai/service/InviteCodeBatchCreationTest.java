package com.yizhaoqi.smartpai.service;

import com.yizhaoqi.smartpai.exception.CustomException;
import com.yizhaoqi.smartpai.model.InviteCode;
import com.yizhaoqi.smartpai.model.User;
import com.yizhaoqi.smartpai.repository.InviteCodeRepository;
import com.yizhaoqi.smartpai.repository.UserRepository;
import jakarta.persistence.EntityManager;
import org.hibernate.SessionFactory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.http.HttpStatus;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DataJpaTest(showSql = false, properties = "spring.jpa.properties.hibernate.generate_statistics=true")
@ActiveProfiles("test")
class InviteCodeBatchCreationTest {

    @Autowired private InviteCodeRepository codes;
    @Autowired private UserRepository users;
    @Autowired private EntityManager em;
    private InviteCodeService service;

    @BeforeEach
    void setUp() {
        User admin = new User();
        admin.setUsername("batch-admin");
        admin.setRole(User.Role.ADMIN);
        admin.setPassword("unused");
        users.saveAndFlush(admin);
        service = new InviteCodeService(codes, users);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 10, 100})
    void checksAvailableCodesOnceAndPersistsEveryRow(int count) {
        var expiry = LocalDateTime.now().plusDays(1).withNano(0);
        var stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.clear();

        var created = service.createInviteCodes("batch-admin", " ", 3, expiry, count);
        em.flush();

        assertThat(stats.getEntityInsertCount()).isEqualTo(count);
        assertThat(stats.getPrepareStatementCount()).as("查管理员、查重各一次，每码写入一次").isEqualTo(count + 2);
        assertThat(created).hasSize(count).extracting(InviteCode::getCode).doesNotHaveDuplicates()
                .allMatch(code -> code.matches("[A-HJ-NP-Z2-9]{16}"));
        em.clear();
        assertThat(codes.findAll()).hasSize(count).allSatisfy(code -> {
            assertThat(code.getCreatedBy().getUsername()).isEqualTo("batch-admin");
            assertThat(code.getMaxUses()).isEqualTo(3);
            assertThat(code.getUsedCount()).isZero();
            assertThat(code.getEnabled()).isTrue();
            assertThat(code.getExpiresAt()).isEqualTo(expiry);
        });
    }

    @Test
    void skipsDuplicatesAndOccupiedCodesInGenerationOrderIncludingRefills() {
        service.createInviteCode("batch-admin", "A".repeat(16), 1, null);
        service.createInviteCode("batch-admin", "D".repeat(16), 1, null);
        // 固定每次生成的 16 个字符，依次覆盖已占用、批内重复、补号时再遇占用和重复。
        var indices = IntStream.of(0, 1, 1, 2, 3, 2, 4)
                .flatMap(index -> IntStream.range(0, 16).map(i -> index)).iterator();
        ReflectionTestUtils.setField(service, "secureRandom", new SecureRandom() {
            @Override
            public int nextInt(int bound) {
                return indices.nextInt();
            }
        });

        var created = service.createInviteCodes("batch-admin", null, 1, null, 3);

        assertThat(created).extracting(InviteCode::getCode)
                .containsExactly("B".repeat(16), "C".repeat(16), "E".repeat(16));
        assertThat(codes.count()).isEqualTo(5);
    }

    @Test
    void singleCustomCodeStillNormalizesAndRejectsConflicts() {
        var created = service.createInviteCodes("batch-admin", "  custom  ", 0, null, null).get(0);
        assertThat(created.getCode()).isEqualTo("CUSTOM");
        assertThat(created.getMaxUses()).isOne();
        var conflict = assertThrows(CustomException.class,
                () -> service.createInviteCode("batch-admin", "custom", 1, null));
        assertThat(conflict.getStatus()).isEqualTo(HttpStatus.BAD_REQUEST);
        assertThat(conflict.getMessage()).isEqualTo("Invite code already exists");
        assertThat(codes.count()).isOne();
    }
}
