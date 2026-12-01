package com.web.backend.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentMatchers;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.support.ResourceBundleMessageSource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.support.SendResult;

import com.web.backend.common.AuthProvider;
import com.web.backend.common.GenderType;
import com.web.backend.common.UserStatus;
import com.web.backend.config.localresolverconfig.Translator;
import com.web.backend.controller.request.AddressRequest;
import com.web.backend.controller.request.AdminCreateUserRequest;
import com.web.backend.controller.request.AdminSearchUserRequest;
import com.web.backend.controller.request.AdminUpdateUserRequest;
import com.web.backend.controller.request.EmailRequest;
import com.web.backend.controller.request.BulkEmailRequest;
import com.web.backend.controller.response.AddressResponse;
import com.web.backend.controller.response.PageResponse;
import com.web.backend.controller.response.UserDetailResponse;
import com.web.backend.controller.response.UserResponse;
import com.web.backend.controller.response.UserSummaryResponse;
import com.web.backend.exception.custom.AccessForbiddenException;
import com.web.backend.exception.custom.ResourceConflictException;
import com.web.backend.exception.custom.ResourceNotFoundException;
import com.web.backend.kafka.producer.EmailProducer;
import com.web.backend.kafka.producer.BulkEmailProducer;
import com.web.backend.mapper.UserMapper;
import com.web.backend.model.postgres.AddressEntity;
import com.web.backend.model.postgres.RoleEntity;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.repository.AddressRepository;
import com.web.backend.repository.RoleRepository;
import com.web.backend.repository.UserRepository;
import com.web.backend.repository.projection.UserAvatarProjection;
import com.web.backend.service.impl.AdminServiceImpl;

@ExtendWith(MockitoExtension.class)
class AdminServiceTest {

    @Mock
    private UserRepository userRepository;
    @Mock
    private AddressRepository addressRepository;
    @Mock
    private UserService userService;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private UserMapper userMapper;
    @Mock
    private RoleRepository roleRepository;
    @Mock
    private StorageService storageService;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ZSetOperations<String, Object> zSetOperations;
    @Mock
    private CuckooFilterService cuckooFilterService;
    @Mock
    private EmailProducer emailKafkaProducer;
    @Mock
    private BulkEmailProducer bulkEmailProducer;

    @InjectMocks
    private AdminServiceImpl adminService;

    private UserEntity activeUser;

    @BeforeEach
    void setUp() {
        ResourceBundleMessageSource messageSource = mock(ResourceBundleMessageSource.class);
        lenient().when(messageSource.getMessage(anyString(), any(), any())).thenReturn("Mocked Error Message");
        Translator.setStaticMessageSource(messageSource);

        activeUser = new UserEntity();
        activeUser.setUsername("testuser");
        activeUser.setEmail("test@example.com");
        activeUser.setUserStatus(UserStatus.ACTIVE);

        SecurityContextHolder.clearContext();
    }

    @Test
    void sendEmailPublishesATextTaskWithoutWaitingForSmtpOrBrokerConfirmation() {
        EmailRequest request = new EmailRequest();
        request.setTo("recipient@example.com");
        request.setSubject("Subject");
        request.setText("Content");
        CompletableFuture<SendResult<String, Object>> publication = new CompletableFuture<>();
        when(emailKafkaProducer.sendTextEmailTask("recipient@example.com", "Subject", "Content"))
                .thenReturn(publication);

        assertTimeoutPreemptively(Duration.ofSeconds(1),
                () -> adminService.sendEmail(request));

        assertThat(publication).isNotDone();
        verify(emailKafkaProducer).sendTextEmailTask("recipient@example.com", "Subject", "Content");
    }

    @Test
    void bulkRequestOnlyPublishesAndDoesNotWaitForConfirmation() {
        var request = new BulkEmailRequest();
        request.setSubject("Notice");
        request.setText("Body");
        var publication = new CompletableFuture<SendResult<String, Object>>();
        when(bulkEmailProducer.sendBroadcastEmailTask("Notice", "Body")).thenReturn(publication);
        assertTimeoutPreemptively(Duration.ofSeconds(1), () -> adminService.sendEmailToAll(request));
        assertThat(publication).isNotDone();
        verify(bulkEmailProducer).sendBroadcastEmailTask("Notice", "Body");
        org.mockito.Mockito.verifyNoInteractions(userRepository, emailKafkaProducer);
    }

    @Test
    void bulkRequestPropagatesAnImmediateProducerFailure() {
        var request = new BulkEmailRequest();
        request.setSubject("Notice");
        request.setText("Body");
        var failure = new KafkaException("Publish rejected");
        when(bulkEmailProducer.sendBroadcastEmailTask("Notice", "Body")).thenThrow(failure);
        assertThatThrownBy(() -> adminService.sendEmailToAll(request)).isSameAs(failure);
    }

    @Test
    void sendEmailPropagatesAnImmediateProducerFailure() {
        EmailRequest request = new EmailRequest();
        request.setTo("recipient@example.com");
        request.setSubject("Subject");
        request.setText("Content");
        var failure = new KafkaException("Producer unavailable");
        when(emailKafkaProducer.sendTextEmailTask("recipient@example.com", "Subject", "Content"))
                .thenThrow(failure);

        assertThatThrownBy(() -> adminService.sendEmail(request)).isSameAs(failure);
    }

    @Test
    void testGetOnlineUsers_Empty() {
        when(redisTemplate.opsForZSet()).thenReturn(zSetOperations);
        when(zSetOperations.reverseRange("online_users", 0, 9)).thenReturn(Set.of());
        when(zSetOperations.size("online_users")).thenReturn(0L);

        PageResponse<UserSummaryResponse> res = adminService.getOnlineUsers(0, 10);
        assertThat(res.getTotalElements()).isZero();
    }

    @Test
    void testGetOnlineUsers_Success() {
        when(redisTemplate.opsForZSet()).thenReturn(zSetOperations);
        when(zSetOperations.reverseRange("online_users", 0, 9)).thenReturn(Set.of("testuser"));
        when(zSetOperations.size("online_users")).thenReturn(1L);

        UserSummaryResponse summary = UserSummaryResponse.builder().username("testuser").build();
        when(userRepository.findSummaryByUsernameIn(anyList())).thenReturn(List.of(summary));

        PageResponse<UserSummaryResponse> res = adminService.getOnlineUsers(0, 10);
        assertThat(res.getTotalElements()).isEqualTo(1L);
        assertThat(summary.isOnline()).isTrue();
    }

    @Test
    void testSearchUsersForAdmin_WithAllFilters_Success() {
        AdminSearchUserRequest request = AdminSearchUserRequest.builder()
                .keyword("keyword")
                .role("USER")
                .status(UserStatus.ACTIVE)
                .gender(GenderType.MAN)
                .authProvider(AuthProvider.LOCAL)
                .build();
        UserResponse response = UserResponse.builder().username("testuser").build();
        Page<UserEntity> page = new PageImpl<>(List.of(activeUser));
        when(userRepository.findAll(ArgumentMatchers.<Specification<UserEntity>>any(), any(Pageable.class)))
                .thenReturn(page);
        when(userMapper.toUserResponse(activeUser)).thenReturn(response);

        PageResponse<UserResponse> res = adminService.searchUsersForAdmin(
                request, 0, 10, "username:asc");

        assertThat(res).isNotNull();
        assertThat(res.getTotalElements()).isEqualTo(1L);
        assertThat(res.getContent().get(0).getUsername()).isEqualTo("testuser");
    }

    @Test
    void testSearchUsersForAdmin_WithoutFilters_Success() {
        UserResponse response = UserResponse.builder().username("testuser").build();
        Page<UserEntity> page = new PageImpl<>(List.of(activeUser));
        when(userRepository.findAll(ArgumentMatchers.<Specification<UserEntity>>any(), any(Pageable.class)))
                .thenReturn(page);
        when(userMapper.toUserResponse(activeUser)).thenReturn(response);

        PageResponse<UserResponse> res = adminService.searchUsersForAdmin(
                null, 0, 10);

        assertThat(res).isNotNull();
        assertThat(res.getTotalElements()).isEqualTo(1L);
    }

    @Test
    void testGetUserByUsername_Success() {
        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(userMapper.toUserDetailResponse(activeUser)).thenReturn(new UserDetailResponse());

        assertThat(adminService.getUserByUsername("testuser")).isNotNull();
    }

    @Test
    void testGetUserByUsername_Inactive() {
        activeUser.setUserStatus(UserStatus.INACTIVE);
        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.of(activeUser));
        assertThatThrownBy(() -> adminService.getUserByUsername("testuser"))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminCreateUser_Success() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("newuser");
        req.setEmail("new@example.com");
        req.setPassword("pass");
        req.setRoleId(1L);

        UserEntity mappedUser = new UserEntity();
        mappedUser.setUsername("newuser");
        mappedUser.setEmail("new@example.com");

        when(userRepository.existsByUsername("newuser")).thenReturn(false);
        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userMapper.toEntity(req)).thenReturn(mappedUser);
        when(passwordEncoder.encode("pass")).thenReturn("encoded");
        when(roleRepository.findById(1L)).thenReturn(Optional.of(new RoleEntity()));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(userMapper.toUserResponse(any())).thenReturn(new UserResponse());

        assertThat(adminService.adminCreateUser(req)).isNotNull();
        verify(cuckooFilterService).add("filter:usernames", "newuser");
        verify(cuckooFilterService).add("filter:emails", "new@example.com");
        verify(userRepository).save(ArgumentMatchers.argThat(
                user -> user.getAuthProvider() == AuthProvider.LOCAL && user.getUserStatus() == UserStatus.ACTIVE));
    }

    @Test
    void testAdminCreateUser_Success_WithDefaultRole() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("defaultuser");
        req.setEmail("default@example.com");
        req.setPassword("pass");
        req.setRoleId(null);

        RoleEntity defaultRole = new RoleEntity();
        defaultRole.setName("USER");

        UserEntity mappedUser = new UserEntity();
        mappedUser.setUsername("defaultuser");
        mappedUser.setEmail("default@example.com");

        when(userRepository.existsByUsername("defaultuser")).thenReturn(false);
        when(userRepository.existsByEmail("default@example.com")).thenReturn(false);
        when(userMapper.toEntity(req)).thenReturn(mappedUser);
        when(passwordEncoder.encode("pass")).thenReturn("encoded");
        when(roleRepository.findByName("USER")).thenReturn(Optional.of(defaultRole));
        when(userRepository.save(any(UserEntity.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(userMapper.toUserResponse(any())).thenReturn(new UserResponse());

        UserResponse response = adminService.adminCreateUser(req);
        assertThat(response).isNotNull();
        verify(roleRepository).findByName("USER");
        verify(roleRepository, never()).findById(any());
        verify(cuckooFilterService).add("filter:usernames", "defaultuser");
        verify(cuckooFilterService).add("filter:emails", "default@example.com");
        verify(userRepository).save(ArgumentMatchers.argThat(
                user -> user.getAuthProvider() == AuthProvider.LOCAL && user.getUserStatus() == UserStatus.ACTIVE));
    }

    @Test
    void testAdminCreateUser_DefaultRoleNotFound() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("defaultuser");
        req.setEmail("default@example.com");
        req.setPassword("pass");
        req.setRoleId(null);

        when(userRepository.existsByUsername("defaultuser")).thenReturn(false);
        when(userRepository.existsByEmail("default@example.com")).thenReturn(false);
        when(userMapper.toEntity(req)).thenReturn(new UserEntity());
        when(passwordEncoder.encode("pass")).thenReturn("encoded");
        when(roleRepository.findByName("USER")).thenReturn(Optional.empty());

        assertThatThrownBy(() -> adminService.adminCreateUser(req))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminCreateUser_RoleNotFound() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("newuser");
        req.setEmail("new@example.com");
        req.setPassword("pass");
        req.setRoleId(99L);

        when(userRepository.existsByUsername("newuser")).thenReturn(false);
        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userMapper.toEntity(req)).thenReturn(new UserEntity());
        when(passwordEncoder.encode("pass")).thenReturn("encoded");
        when(roleRepository.findById(99L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> adminService.adminCreateUser(req))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminCreateUser_UsernameExists() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("newuser");
        when(userRepository.existsByUsername("newuser")).thenReturn(true);
        assertThatThrownBy(() -> adminService.adminCreateUser(req)).isInstanceOf(ResourceConflictException.class);
    }

    @Test
    void testAdminCreateUser_EmailExists() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("newuser");
        req.setEmail("new@example.com");
        when(userRepository.existsByUsername("newuser")).thenReturn(false);
        when(userRepository.existsByEmail("new@example.com")).thenReturn(true);
        assertThatThrownBy(() -> adminService.adminCreateUser(req)).isInstanceOf(ResourceConflictException.class);
    }

    @Test
    void testLockUser() {
        when(userRepository.findByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(userRepository.save(activeUser)).thenReturn(activeUser);

        adminService.lockUser("testuser");
        assertThat(activeUser.getUserStatus()).isEqualTo(UserStatus.LOCKED);
        assertThat(activeUser.isOnline()).isFalse();
    }

    @Test
    void testUnlockUser() {
        activeUser.setUserStatus(UserStatus.LOCKED);
        when(userRepository.findByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(userRepository.save(activeUser)).thenReturn(activeUser);

        adminService.unlockUser("testuser");
        assertThat(activeUser.getUserStatus()).isEqualTo(UserStatus.ACTIVE);
    }

    @Test
    void testUnlockUser_AlreadyActive() {
        when(userRepository.findByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(userMapper.toUserResponse(activeUser)).thenReturn(new UserResponse());
        adminService.unlockUser("testuser");
        verify(userRepository, never()).save(any());
    }

    @Test
    void testDeleteAvatar() {
        when(userRepository.findAvatarProjectionByUsername("testuser"))
                .thenReturn(Optional.of(new UserAvatarProjection("avatar.jpg")));
        adminService.deleteAvatar("testuser");
        verify(userRepository).updateAvatar("testuser", null);
        verify(storageService).delete("avatar.jpg", "avatars");
    }

    @Test
    void testDeleteAvatar_WhenAvatarAlreadyNull() {
        when(userRepository.findAvatarProjectionByUsername("testuser"))
                .thenReturn(Optional.of(new UserAvatarProjection(null)));
        adminService.deleteAvatar("testuser");
        verify(userRepository).updateAvatar("testuser", null);
        verify(storageService, never()).delete(anyString(), anyString());
    }

    @Test
    void testAdminUpdateUser_Success() {
        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        req.setEmail("new@example.com");
        req.setRoleId(1L);

        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(roleRepository.findById(1L)).thenReturn(Optional.of(new RoleEntity()));
        when(userRepository.save(activeUser)).thenReturn(activeUser);

        adminService.adminUpdateUser("testuser", req);
        verify(userMapper).updateAdminUserFromRequest(req, activeUser);
    }

    @Test
    void testAdminUpdateUser_EmailExists() {
        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        req.setEmail("new@example.com");

        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(userRepository.existsByEmail("new@example.com")).thenReturn(true);

        assertThatThrownBy(() -> adminService.adminUpdateUser("testuser", req))
                .isInstanceOf(ResourceConflictException.class);
    }

    @Test
    void testAdminDeleteUser() {
        adminService.adminDeleteUser("testuser", "admin");
        verify(userService).deleteUser("testuser");
    }

    @Test
    void testAdminGetAllAddresses() {
        when(userRepository.existsByUsername("testuser")).thenReturn(true);
        when(addressRepository.findAddressResponsesByUsername("testuser")).thenReturn(List.of(new AddressResponse()));

        List<AddressResponse> res = adminService.adminGetAllAddresses("testuser");
        assertThat(res).hasSize(1);
    }

    @Test
    void testAdminGetAddressById() {
        when(userRepository.existsByUsername("testuser")).thenReturn(true);
        when(addressRepository.findAddressResponseByIdAndUsername(1L, "testuser"))
                .thenReturn(Optional.of(new AddressResponse()));

        assertThat(adminService.adminGetAddressById("testuser", 1L)).isNotNull();
    }

    @Test
    void testAdminGetAddressById_NotOwned() {
        when(userRepository.existsByUsername("testuser")).thenReturn(true);
        when(addressRepository.findAddressResponseByIdAndUsername(1L, "testuser")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adminService.adminGetAddressById("testuser", 1L))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateAddress() {
        AddressEntity addr = new AddressEntity();
        addr.setId(1L);
        when(addressRepository.findByIdAndUser_Username(1L, "testuser")).thenReturn(Optional.of(addr));

        AddressRequest req = new AddressRequest();
        adminService.adminUpdateAddress("testuser", 1L, req);

        verify(userMapper).updateAddressFromRequest(req, addr);
        verify(addressRepository).save(addr);
    }

    @Test
    void testAdminUpdateAddress_NotOwned() {
        when(addressRepository.findByIdAndUser_Username(1L, "testuser")).thenReturn(Optional.empty());
        AddressRequest req = new AddressRequest();
        assertThatThrownBy(() -> adminService.adminUpdateAddress("testuser", 1L, req))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminDeleteAddress() {
        AddressEntity addr = new AddressEntity();
        addr.setId(1L);
        when(userRepository.findByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(addressRepository.findByIdAndUser_Username(1L, "testuser")).thenReturn(Optional.of(addr));

        adminService.adminDeleteAddress("testuser", 1L);
        verify(addressRepository).delete(addr);
    }

    @Test
    void testGetUserByUsername_NotFound() {
        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adminService.getUserByUsername("testuser"))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testLockUser_NotFound() {
        when(userRepository.findByUsername("testuser")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adminService.lockUser("testuser")).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testUnlockUser_NotFound() {
        when(userRepository.findByUsername("testuser")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adminService.unlockUser("testuser")).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testDeleteAvatar_NotFound() {
        when(userRepository.findAvatarProjectionByUsername("testuser")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adminService.deleteAvatar("testuser")).isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminUpdateUser_NotFound() {
        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.empty());
        assertThatThrownBy(() -> adminService.adminUpdateUser("testuser", req))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminDeleteUser_NotFound() {
        doThrow(new ResourceNotFoundException("User not found")).when(userService).deleteUser("testuser");
        assertThatThrownBy(() -> adminService.adminDeleteUser("testuser", "admin"))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void testAdminCreateUser_CannotAssignAdminRole() {
        AdminCreateUserRequest req = new AdminCreateUserRequest();
        req.setUsername("newuser");
        req.setEmail("new@example.com");
        req.setPassword("pass");
        req.setRoleId(1L);

        RoleEntity adminRole = new RoleEntity();
        adminRole.setId(1L);
        adminRole.setName("ADMIN");

        when(userRepository.existsByUsername("newuser")).thenReturn(false);
        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userMapper.toEntity(req)).thenReturn(new UserEntity());
        when(passwordEncoder.encode("pass")).thenReturn("encoded");
        when(roleRepository.findById(1L)).thenReturn(Optional.of(adminRole));

        assertThatThrownBy(() -> adminService.adminCreateUser(req))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testLockUser_CannotLockRootAdmin() {
        assertThatThrownBy(() -> adminService.lockUser("admin"))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateUser_CannotAssignAdminRoleToNonRootUser() {
        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        req.setRoleId(1L);

        RoleEntity adminRole = new RoleEntity();
        adminRole.setId(1L);
        adminRole.setName("ADMIN");

        when(userRepository.findWithAuthoritiesByUsername("testuser")).thenReturn(Optional.of(activeUser));
        when(roleRepository.findById(1L)).thenReturn(Optional.of(adminRole));

        assertThatThrownBy(() -> adminService.adminUpdateUser("testuser", req))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateUser_CannotChangeRootAdminRole() {
        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        req.setRoleId(2L);

        RoleEntity userRole = new RoleEntity();
        userRole.setId(2L);
        userRole.setName("USER");

        UserEntity rootAdmin = new UserEntity();
        rootAdmin.setUsername("admin");
        RoleEntity rootRole = new RoleEntity();
        rootRole.setId(1L);
        rootRole.setName("ADMIN");
        rootAdmin.setRole(rootRole);

        when(userRepository.findWithAuthoritiesByUsername("admin")).thenReturn(Optional.of(rootAdmin));
        when(roleRepository.findById(2L)).thenReturn(Optional.of(userRole));

        assertThatThrownBy(() -> adminService.adminUpdateUser("admin", req))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateUser_RootAdminRoleAdminSuccess() {
        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        req.setRoleId(1L);

        RoleEntity adminRole = new RoleEntity();
        adminRole.setId(1L);
        adminRole.setName("ADMIN");

        UserEntity rootAdmin = new UserEntity();
        rootAdmin.setUsername("admin");
        rootAdmin.setRole(adminRole);

        when(userRepository.findWithAuthoritiesByUsername("admin")).thenReturn(Optional.of(rootAdmin));
        when(roleRepository.findById(1L)).thenReturn(Optional.of(adminRole));
        when(userRepository.save(rootAdmin)).thenReturn(rootAdmin);

        adminService.adminUpdateUser("admin", req);
        verify(userMapper).updateAdminUserFromRequest(req, rootAdmin);
    }

    @Test
    void testAdminDeleteUser_CannotDeleteRootAdmin() {
        assertThatThrownBy(() -> adminService.adminDeleteUser("admin", "manager"))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminDeleteUser_CannotDeleteSelf() {
        assertThatThrownBy(() -> adminService.adminDeleteUser("manager", "manager"))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateUser_SubAdminCannotModifyRootAdmin() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("subadmin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        AdminUpdateUserRequest req = new AdminUpdateUserRequest();

        assertThatThrownBy(() -> adminService.adminUpdateUser("admin", req))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testDeleteAvatar_SubAdminCannotDeleteRootAvatar() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("subadmin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        assertThatThrownBy(() -> adminService.deleteAvatar("admin"))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateAddress_SubAdminCannotUpdateRootAddress() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("subadmin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        AddressRequest req = new AddressRequest();
        assertThatThrownBy(() -> adminService.adminUpdateAddress("admin", 1L, req))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminDeleteAddress_SubAdminCannotDeleteRootAddress() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("subadmin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        assertThatThrownBy(() -> adminService.adminDeleteAddress("admin", 1L))
                .isInstanceOf(AccessForbiddenException.class);
    }

    @Test
    void testAdminUpdateUser_RootAdminUpdatesSelf_Success() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("admin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        UserEntity rootAdmin = new UserEntity();
        rootAdmin.setUsername("admin");
        rootAdmin.setEmail("admin@cw.com");
        RoleEntity adminRole = new RoleEntity();
        adminRole.setId(1L);
        adminRole.setName("ADMIN");
        rootAdmin.setRole(adminRole);

        AdminUpdateUserRequest req = new AdminUpdateUserRequest();
        req.setFirstName("UpdatedRoot");

        when(userRepository.findWithAuthoritiesByUsername("admin")).thenReturn(Optional.of(rootAdmin));
        when(userRepository.save(rootAdmin)).thenReturn(rootAdmin);

        adminService.adminUpdateUser("admin", req);
        verify(userMapper).updateAdminUserFromRequest(req, rootAdmin);
    }

    @Test
    void testDeleteAvatar_RootAdminSelf_Success() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("admin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        when(userRepository.findAvatarProjectionByUsername("admin"))
                .thenReturn(Optional.of(new UserAvatarProjection("avatar.png")));

        adminService.deleteAvatar("admin");
        verify(userRepository).updateAvatar("admin", null);
        verify(storageService).delete("avatar.png", "avatars");
    }

    @Test
    void testAdminUpdateAddress_RootAdminSelf_Success() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("admin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        AddressEntity addr = new AddressEntity();
        addr.setId(1L);
        when(addressRepository.findByIdAndUser_Username(1L, "admin")).thenReturn(Optional.of(addr));

        AddressRequest req = new AddressRequest();
        adminService.adminUpdateAddress("admin", 1L, req);

        verify(userMapper).updateAddressFromRequest(req, addr);
        verify(addressRepository).save(addr);
    }

    @Test
    void testAdminDeleteAddress_RootAdminSelf_Success() {
        Authentication auth = mock(Authentication.class);
        when(auth.getName()).thenReturn("admin");
        SecurityContext sc = mock(SecurityContext.class);
        when(sc.getAuthentication()).thenReturn(auth);
        SecurityContextHolder.setContext(sc);

        AddressEntity addr = new AddressEntity();
        addr.setId(1L);
        UserEntity rootAdmin = new UserEntity();
        rootAdmin.setUsername("admin");
        when(userRepository.findByUsername("admin")).thenReturn(Optional.of(rootAdmin));
        when(addressRepository.findByIdAndUser_Username(1L, "admin")).thenReturn(Optional.of(addr));

        adminService.adminDeleteAddress("admin", 1L);
        verify(addressRepository).delete(addr);
    }
}

