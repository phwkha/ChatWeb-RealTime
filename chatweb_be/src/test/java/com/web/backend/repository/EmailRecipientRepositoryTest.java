package com.web.backend.repository;

import com.web.backend.common.UserStatus;
import com.web.backend.model.postgres.RoleEntity;
import com.web.backend.model.postgres.UserEntity;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.*;

@DataJpaTest
@ActiveProfiles("test")
class EmailRecipientRepositoryTest {
    @Autowired TestEntityManager entityManager;
    @Autowired UserRepository users;

    @Test
    void pagesOnlyActiveUsersWithEmailAndRespectsBothCursorBounds() {
        var role = new RoleEntity();
        role.setName("USER");
        entityManager.persist(role);
        var first = user("first", "first@example.com", UserStatus.ACTIVE, role);
        user("locked", "locked@example.com", UserStatus.LOCKED, role);
        user("inactive", "inactive@example.com", UserStatus.INACTIVE, role);
        user("unverified", "unverified@example.com", UserStatus.UNVERIFIED, role);
        user("no-email", null, UserStatus.ACTIVE, role);
        user("blank-email", " ", UserStatus.ACTIVE, role);
        var second = user("second", "second@example.com", UserStatus.ACTIVE, role);
        long upper = users.findMaxUserId();
        user("later", "later@example.com", UserStatus.ACTIVE, role);
        var firstPage = users.findEmailRecipients(0, upper, UserStatus.ACTIVE, PageRequest.of(0, 1));
        assertThat(firstPage).extracting(recipient -> recipient.id()).containsExactly(first.getId());
        var secondPage = users.findEmailRecipients(first.getId(), upper, UserStatus.ACTIVE, PageRequest.of(0, 10));
        assertThat(secondPage).extracting(recipient -> recipient.email()).containsExactly(second.getEmail());
    }

    @Test
    void emptyDatabaseHasNoRecipientsAndAZeroUpperBound() {
        assertThat(users.findMaxUserId()).isZero();
        assertThat(users.findEmailRecipients(0, 0, UserStatus.ACTIVE, PageRequest.of(0, 200))).isEmpty();
    }

    private UserEntity user(String name, String email, UserStatus status, RoleEntity role) {
        var user = new UserEntity();
        user.setUsername(name);
        user.setEmail(email);
        user.setPassword("test-only");
        user.setUserStatus(status);
        user.setRole(role);
        return entityManager.persistAndFlush(user);
    }
}
