package com.web.backend.repository;

import com.web.backend.common.FriendshipStatus;
import com.web.backend.controller.response.UserSummaryResponse;
import com.web.backend.model.postgres.FriendshipEntity;
import com.web.backend.model.postgres.RoleEntity;
import com.web.backend.model.postgres.UserEntity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.boot.test.autoconfigure.orm.jpa.TestEntityManager;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DataJpaTest
@ActiveProfiles("test")
class FriendshipRepositoryTest {

    @Autowired
    private TestEntityManager entityManager;

    @Autowired
    private FriendshipRepository friendshipRepository;

    private UserEntity user1;
    private UserEntity user2;

    @BeforeEach
    void setUp() {
        RoleEntity role = new RoleEntity();
        role.setName("USER");
        entityManager.persistAndFlush(role);

        user1 = new UserEntity();
        user1.setUsername("user1");
        user1.setEmail("user1@example.com");
        user1.setPassword("pwd");
        user1.setRole(role);
        user1.setOnline(true);
        entityManager.persistAndFlush(user1);

        user2 = new UserEntity();
        user2.setUsername("user2");
        user2.setEmail("user2@example.com");
        user2.setPassword("pwd");
        user2.setRole(role);
        user2.setOnline(true);
        entityManager.persistAndFlush(user2);
    }

    @Test
    void testFindByUsers_Success() {
        FriendshipEntity friendship = new FriendshipEntity();
        friendship.setRequester(user1);
        friendship.setAddressee(user2);
        friendship.setStatus(FriendshipStatus.ACCEPTED);
        entityManager.persistAndFlush(friendship);

        Optional<FriendshipEntity> found = friendshipRepository.findByUsers(user1, user2);
        assertThat(found).isPresent();
        assertThat(found.get().getRequester().getUsername()).isEqualTo("user1");

        Optional<FriendshipEntity> foundReverse = friendshipRepository.findByUsers(user2, user1);
        assertThat(foundReverse).isPresent();
    }

    @Test
    void testFindFriendsSummaryByUsername_Success() {
        FriendshipEntity friendship = new FriendshipEntity();
        friendship.setRequester(user1);
        friendship.setAddressee(user2);
        friendship.setStatus(FriendshipStatus.ACCEPTED);
        entityManager.persistAndFlush(friendship);

        Page<UserSummaryResponse> page =
                friendshipRepository.findFriendsSummaryByUsername("user1", PageRequest.of(0, 10));
        assertThat(page.getTotalElements()).isEqualTo(1);
        assertThat(page.getContent().get(0).getUsername()).isEqualTo("user2");
        assertThat(page.getContent().get(0).isOnline()).isTrue();
    }

    @ParameterizedTest
    @EnumSource(value = FriendshipStatus.class, names = {"PENDING", "BLOCKED"})
    void testFindAddresseeSummaryByRequesterAndStatus_HidesOnlineStatus(FriendshipStatus status) {
        FriendshipEntity friendship = new FriendshipEntity();
        friendship.setRequester(user1);
        friendship.setAddressee(user2);
        friendship.setStatus(status);
        entityManager.persistAndFlush(friendship);

        Page<UserSummaryResponse> page =
                friendshipRepository.findAddresseeSummaryByRequesterAndStatus(user1, status, PageRequest.of(0, 10));
        assertThat(page.getTotalElements()).isEqualTo(1);
        assertThat(page.getContent().get(0).getUsername()).isEqualTo("user2");
        assertThat(page.getContent().get(0).isOnline()).isFalse();
    }

    @Test
    void testFindRequesterSummaryByAddresseeAndStatus_HidesOnlineStatus() {
        FriendshipEntity friendship = new FriendshipEntity();
        friendship.setRequester(user1);
        friendship.setAddressee(user2);
        friendship.setStatus(FriendshipStatus.PENDING);
        entityManager.persistAndFlush(friendship);

        Page<UserSummaryResponse> page =
                friendshipRepository.findRequesterSummaryByAddresseeAndStatus(user2, FriendshipStatus.PENDING, PageRequest.of(0, 10));
        assertThat(page.getTotalElements()).isEqualTo(1);
        assertThat(page.getContent().get(0).getUsername()).isEqualTo("user1");
        assertThat(page.getContent().get(0).isOnline()).isFalse();
    }
}
