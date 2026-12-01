package com.web.backend.service.impl;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import org.springframework.cache.annotation.CacheEvict;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.web.backend.common.AuthProvider;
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
import com.web.backend.model.postgres.PermissionEntity;
import com.web.backend.model.postgres.RoleEntity;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.repository.AddressRepository;
import com.web.backend.repository.RoleRepository;
import com.web.backend.repository.UserRepository;
import com.web.backend.repository.projection.UserAvatarProjection;
import com.web.backend.repository.specification.UserSearchSpecifications;
import com.web.backend.service.AdminService;
import com.web.backend.service.CuckooFilterService;
import com.web.backend.service.StorageService;
import com.web.backend.service.UserService;
import org.springframework.data.jpa.domain.Specification;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;

@Service
@Slf4j(topic = "ADMIN-SERVICE")
@RequiredArgsConstructor
public class AdminServiceImpl implements AdminService {

    private final UserRepository userRepository;

    private final AddressRepository addressRepository;

    private final UserService userService;

    private final PasswordEncoder passwordEncoder;

    private final UserMapper userMapper;

    private final RoleRepository roleRepository;

    private final StorageService storageService;

    private final RedisTemplate<String, Object> redisTemplate;

    private final CuckooFilterService cuckooFilterService;

    private final EmailProducer emailKafkaProducer;
    private final BulkEmailProducer bulkEmailProducer;

    private static final String USERNAME_FILTER_KEY = "filter:usernames";
    private static final String EMAIL_FILTER_KEY = "filter:emails";

    private static final String DELIMITE_STRING = ":";

    private static final String ASC_STRING = "asc";

    private static final String ID_STRING = "id";

    private static final String USER_DETAILS_STRING = "user_details";
    private static final String USERNAME_STRING = "#username";
    private static final String AVATARS_STRING = "avatars";
    private static final String DEFAULT_ROLE_USER_STRING = "USER";

    private static final String ERROR_USER_NOT_FOUND_WITH_STRING = "error.user.not_found_with";
    private static final String ERROR_ADMIN_USERNAME_EXISTS_STRING = "error.admin.username_exists";
    private static final String ERROR_ROLE_NOT_FOUND_WITH_STRING = "error.role.not_found_with";
    private static final String ERROR_USER_TARGET_NOT_FOUND_WITH_STRING = "error.user.target_not_found_with";
    private static final String ERROR_ADMIN_EMAIL_EXISTS_STRING = "error.admin.email_exists";
    private static final String ERROR_ROLE_NOT_FOUND_STRING = "error.role.not_found";
    private static final String ERROR_ADMIN_ADDRESS_NOT_OWNED_STRING = "error.admin.address_not_owned";
    private static final String ERROR_USER_ADDRESS_NOT_FOUND_STRING = "error.user.address_not_found";

    private static final String ERROR_ROLE_ESCALATION_STRING = "error.role.escalation";

    private static final String ERROR_ROLE_SELF_MODIFICATION_STRING = "error.role.self_modification";
    private static final String ROOT_ADMIN_USERNAME = "admin";
    private static final String SYSTEM_ROLE_ADMIN_STRING = "ADMIN";
    private static final String ERROR_ADMIN_CANNOT_ASSIGN_ADMIN_ROLE_STRING = "error.admin.cannot_assign_admin_role";
    private static final String ERROR_ADMIN_CANNOT_CHANGE_ROOT_ROLE_STRING = "error.admin.cannot_change_root_role";
    private static final String ERROR_ADMIN_CANNOT_DELETE_ROOT_STRING = "error.admin.cannot_delete_root";
    private static final String ERROR_ADMIN_CANNOT_DELETE_SELF_STRING = "error.admin.cannot_delete_self";
    private static final String ERROR_ADMIN_CANNOT_LOCK_ROOT_STRING = "error.admin.cannot_lock_root";
    private static final String ERROR_ADMIN_CANNOT_MODIFY_ROOT_STRING = "error.admin.cannot_modify_root";

    private static final String ONLINE_USERS_KEY = "online_users";

    private static final Set<String> ALLOWED_SORT_FIELDS = Set.of(
            "id", "username", "email", "phone", "firstName", "lastName",
            "gender", "userStatus", "authProvider", "birthday", "createAt", "updateAt");

    @Override
    @Transactional(readOnly = true)
    public PageResponse<UserSummaryResponse> getOnlineUsers(int pageNo, int pageSize) {
        int start = pageNo * pageSize;
        int end = start + pageSize - 1;

        Set<Object> onlineUsernames = redisTemplate.opsForZSet().reverseRange(ONLINE_USERS_KEY, start, end);
        Long totalOnline = redisTemplate.opsForZSet().size(ONLINE_USERS_KEY);

        if (onlineUsernames == null || onlineUsernames.isEmpty()) {
            return PageResponse.<UserSummaryResponse>builder()
                    .content(Collections.emptyList())
                    .pageNo(pageNo)
                    .pageSize(pageSize)
                    .totalElements(0)
                    .totalPages(0)
                    .last(true)
                    .build();
        }

        List<String> usernames = onlineUsernames.stream()
                .filter(Objects::nonNull)
                .map(String::valueOf)
                .toList();

        List<UserSummaryResponse> userSummaries = userRepository.findSummaryByUsernameIn(usernames);

        userSummaries.forEach(dto -> dto.setOnline(true));

        List<UserSummaryResponse> content = userSummaries.stream()
                .sorted(Comparator.comparingInt(dto -> usernames.indexOf(dto.getUsername())))
                .toList();

        long total = totalOnline != null ? totalOnline : 0;
        int totalPages = (int) Math.ceil((double) total / pageSize);

        return PageResponse.<UserSummaryResponse>builder()
                .content(content)
                .pageNo(pageNo)
                .pageSize(pageSize)
                .totalElements(total)
                .totalPages(totalPages)
                .last(pageNo >= totalPages - 1)
                .build();
    }

    @Override
    @Transactional(readOnly = true)
    public PageResponse<UserResponse> searchUsersForAdmin(AdminSearchUserRequest request, int pageNo, int pageSize,
            String... sorts) {

        Pageable pageable = buildPageable(pageNo, pageSize, sorts);

        Specification<UserEntity> spec = Specification.<UserEntity>unrestricted()
                .and(UserSearchSpecifications.containsAdminKeyword(request != null ? request.getKeyword() : null))
                .and(UserSearchSpecifications.isRole(request != null ? request.getRole() : null))
                .and(UserSearchSpecifications.hasStatus(request != null ? request.getStatus() : null))
                .and(UserSearchSpecifications.hasGender(request != null ? request.getGender() : null))
                .and(UserSearchSpecifications.hasAuthProvider(request != null ? request.getAuthProvider() : null));

        Page<UserEntity> pageResult = userRepository.findAll(spec, pageable);
        Page<UserResponse> responsePage = pageResult.map(userMapper::toUserResponse);

        return PageResponse.<UserResponse>builder()
                .content(responsePage.getContent())
                .pageNo(responsePage.getNumber())
                .pageSize(responsePage.getSize())
                .totalElements(responsePage.getTotalElements())
                .totalPages(responsePage.getTotalPages())
                .last(responsePage.isLast())
                .build();
    }

    private Pageable buildPageable(int pageNo, int pageSize, String... sorts) {
        List<Sort.Order> orders = new ArrayList<>();
        if (sorts != null) {
            Arrays.stream(sorts)
                    .map(this::parseSortOrder)
                    .flatMap(Optional::stream)
                    .forEach(orders::add);
        }

        if (orders.isEmpty()) {
            orders.add(new Sort.Order(Sort.Direction.DESC, ID_STRING));
        }
        return PageRequest.of(pageNo, pageSize, Sort.by(orders));
    }

    private Optional<Sort.Order> parseSortOrder(String sortBy) {
        if (sortBy == null) {
            return Optional.empty();
        }
        String[] parts = sortBy.split(DELIMITE_STRING, 2);
        if (parts.length == 2 && !parts[0].isEmpty() && ALLOWED_SORT_FIELDS.contains(parts[0])) {
            Sort.Direction direction = parts[1].equalsIgnoreCase(ASC_STRING) ? Sort.Direction.ASC : Sort.Direction.DESC;
            return Optional.of(new Sort.Order(direction, parts[0]));
        }
        return Optional.empty();
    }

    @Override
    @Transactional(readOnly = true)
    public UserDetailResponse getUserByUsername(String username) {
        UserEntity userEntity = userRepository.findWithAuthoritiesByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException(
                        Translator.tolocale(ERROR_USER_NOT_FOUND_WITH_STRING, username)));

        if (userEntity.getUserStatus() == UserStatus.INACTIVE) {
            throw new ResourceNotFoundException(Translator.tolocale(ERROR_USER_NOT_FOUND_WITH_STRING, username));
        }
        return userMapper.toUserDetailResponse(userEntity);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public UserResponse adminCreateUser(AdminCreateUserRequest request) {
        if (userRepository.existsByUsername(request.getUsername())) {
            throw new ResourceConflictException(
                    Translator.tolocale(ERROR_ADMIN_USERNAME_EXISTS_STRING, request.getUsername()));
        }

        if (userRepository.existsByEmail(request.getEmail())) {
            throw new ResourceConflictException(
                    Translator.tolocale(ERROR_ADMIN_EMAIL_EXISTS_STRING) + request.getEmail());
        }

        UserEntity user = userMapper.toEntity(request);

        user.setPassword(passwordEncoder.encode(request.getPassword()));
        user.setAuthProvider(AuthProvider.LOCAL);

        if (user.getUserStatus() == null) {
            user.setUserStatus(UserStatus.ACTIVE);
        }

        RoleEntity role;
        if (request.getRoleId() != null) {
            role = roleRepository.findById(request.getRoleId())
                    .orElseThrow(() -> new ResourceNotFoundException(
                            Translator.tolocale(ERROR_ROLE_NOT_FOUND_WITH_STRING, request.getRoleId())));
        } else {
            role = roleRepository.findByName(DEFAULT_ROLE_USER_STRING)
                    .orElseThrow(() -> new ResourceNotFoundException(
                            Translator.tolocale(ERROR_ROLE_NOT_FOUND_STRING)));
        }

        if (SYSTEM_ROLE_ADMIN_STRING.equalsIgnoreCase(role.getName())) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_ASSIGN_ADMIN_ROLE_STRING));
        }

        checkRoleAssignmentPrivilege(role);
        user.setRole(role);
        UserEntity savedUser = userRepository.save(user);

        try {
            cuckooFilterService.add(USERNAME_FILTER_KEY, savedUser.getUsername());
            cuckooFilterService.add(EMAIL_FILTER_KEY, savedUser.getEmail());
        } catch (Exception ex) {
            log.warn("Failed to add user '{}' to Cuckoo filter: {}", savedUser.getUsername(), ex.getMessage());
        }

        log.info("Admin created new user '{}'", savedUser.getUsername());

        return userMapper.toUserResponse(savedUser);
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = USERNAME_STRING)
    public UserResponse lockUser(String username) {
        if (isRootAdmin(username)) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_LOCK_ROOT_STRING));
        }

        UserEntity userEntity = userRepository.findByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException(
                        Translator.tolocale(ERROR_USER_NOT_FOUND_WITH_STRING, username)));

        userEntity.setUserStatus(UserStatus.LOCKED);
        userEntity.setOnline(false);

        UserEntity savedUser = userRepository.save(userEntity);
        log.info("Admin locked user account '{}'", username);

        return userMapper.toUserResponse(savedUser);
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = USERNAME_STRING)
    public UserResponse unlockUser(String username) {
        UserEntity userEntity = userRepository.findByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException(
                        Translator.tolocale(ERROR_USER_NOT_FOUND_WITH_STRING, username)));

        if (userEntity.getUserStatus() == UserStatus.LOCKED) {
            userEntity.setUserStatus(UserStatus.ACTIVE);
            UserEntity savedUser = userRepository.save(userEntity);
            log.info("Admin unlocked user account '{}'", username);

            return userMapper.toUserResponse(savedUser);
        }

        log.warn("Admin attempted to unlock user '{}' who was not in LOCKED status (Status: {})", username,
                userEntity.getUserStatus());

        return userMapper.toUserResponse(userEntity);
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = USERNAME_STRING)
    public void deleteAvatar(String username) {
        checkRootAdminModificationPrivilege(username);
        UserAvatarProjection userAvatar = userRepository.findAvatarProjectionByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException(
                        Translator.tolocale(ERROR_USER_NOT_FOUND_WITH_STRING, username)));

        userRepository.updateAvatar(username, null);

        if (userAvatar.avatar() != null) {
            storageService.delete(userAvatar.avatar(), AVATARS_STRING);
        }

        log.info("Admin deleted avatar for user '{}'", username);
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = USERNAME_STRING)
    public UserResponse adminUpdateUser(String username, AdminUpdateUserRequest request) {
        checkRootAdminModificationPrivilege(username);
        UserEntity userEntity = userRepository.findWithAuthoritiesByUsername(username)
                .orElseThrow(() -> new ResourceNotFoundException(
                        Translator.tolocale(ERROR_USER_NOT_FOUND_WITH_STRING, username)));

        if (request.getEmail() != null && !request.getEmail().equals(userEntity.getEmail())
                && userRepository.existsByEmail(request.getEmail())) {
            throw new ResourceConflictException(Translator.tolocale(ERROR_ADMIN_EMAIL_EXISTS_STRING));
        }

        userMapper.updateAdminUserFromRequest(request, userEntity);
        if (request.getRoleId() != null) {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && authentication.getName().equals(username)
                    && !request.getRoleId().equals(userEntity.getRole().getId())) {
                throw new AccessForbiddenException(Translator.tolocale(ERROR_ROLE_SELF_MODIFICATION_STRING));
            }
            Long roleId = Objects.requireNonNull(request.getRoleId());
            RoleEntity newRole = roleRepository.findById(roleId)
                    .orElseThrow(() -> new ResourceNotFoundException(Translator.tolocale(ERROR_ROLE_NOT_FOUND_STRING)));

            if (isRootAdmin(username)) {
                if (!SYSTEM_ROLE_ADMIN_STRING.equalsIgnoreCase(newRole.getName())) {
                    throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_CHANGE_ROOT_ROLE_STRING));
                }
            } else if (SYSTEM_ROLE_ADMIN_STRING.equalsIgnoreCase(newRole.getName())) {
                throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_ASSIGN_ADMIN_ROLE_STRING));
            }

            checkRoleAssignmentPrivilege(newRole);
            userEntity.setRole(newRole);
        }

        UserEntity saved = userRepository.save(Objects.requireNonNull(userEntity));
        log.info("Admin updated user profile for '{}'", username);
        return userMapper.toUserResponse(saved);
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = "#targetUsername")
    public void adminDeleteUser(String targetUsername, String requesterUsername) {
        if (isRootAdmin(targetUsername)) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_DELETE_ROOT_STRING));
        }
        if (targetUsername != null && targetUsername.equalsIgnoreCase(requesterUsername)) {
            throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_DELETE_SELF_STRING));
        }
        log.info("Admin '{}' requested deletion for user '{}'", requesterUsername, targetUsername);
        userService.deleteUser(targetUsername);
    }

    @Override
    @Transactional(readOnly = true)
    public List<AddressResponse> adminGetAllAddresses(String targetUsername) {
        if (!userRepository.existsByUsername(targetUsername)) {
            throw new ResourceNotFoundException(
                    Translator.tolocale(ERROR_USER_TARGET_NOT_FOUND_WITH_STRING, targetUsername));
        }

        return addressRepository.findAddressResponsesByUsername(targetUsername);
    }

    @Override
    @Transactional(readOnly = true)
    public AddressResponse adminGetAddressById(String targetUsername, Long addressId) {
        if (!userRepository.existsByUsername(targetUsername)) {
            throw new ResourceNotFoundException(
                    Translator.tolocale(ERROR_USER_TARGET_NOT_FOUND_WITH_STRING, targetUsername));
        }

        return addressRepository.findAddressResponseByIdAndUsername(addressId, targetUsername)
                .orElseThrow(() -> new AccessForbiddenException(
                        Translator.tolocale(ERROR_ADMIN_ADDRESS_NOT_OWNED_STRING)));
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = "#targetUsername")
    public AddressResponse adminUpdateAddress(String targetUsername, Long addressId, AddressRequest request) {
        checkRootAdminModificationPrivilege(targetUsername);
        AddressEntity addressToUpdate = addressRepository.findByIdAndUser_Username(addressId, targetUsername)
                .orElseThrow(() -> new ResourceNotFoundException(
                        Translator.tolocale(ERROR_ADMIN_ADDRESS_NOT_OWNED_STRING)));

        userMapper.updateAddressFromRequest(request, addressToUpdate);

        addressRepository.save(addressToUpdate);
        log.info("Admin updated address id={} for user '{}'", addressId, targetUsername);
        return userMapper.toAddressResponse(addressToUpdate);
    }

    @Override
    @Transactional
    @CacheEvict(value = USER_DETAILS_STRING, key = "#targetUsername")
    public void adminDeleteAddress(String targetUsername, Long addressId) {
        checkRootAdminModificationPrivilege(targetUsername);
        UserEntity user = userRepository.findByUsername(targetUsername)
                .orElseThrow(
                        () -> new ResourceNotFoundException(
                                Translator.tolocale(ERROR_USER_TARGET_NOT_FOUND_WITH_STRING, targetUsername)));

        AddressEntity addressToDelete = addressRepository.findByIdAndUser_Username(addressId, targetUsername)
                .orElseThrow(
                        () -> new ResourceNotFoundException(Translator.tolocale(ERROR_USER_ADDRESS_NOT_FOUND_STRING)));

        user.removeAddress(addressToDelete);
        addressRepository.delete(addressToDelete);

        log.info("Admin deleted address id={} for user '{}'", addressId, targetUsername);
    }

    @Override
    public void sendEmail(EmailRequest request) {
        emailKafkaProducer.sendTextEmailTask(request.getTo(), request.getSubject(), request.getText());
    }

    @Override
    public void sendEmailToAll(BulkEmailRequest request) {
        bulkEmailProducer.sendBroadcastEmailTask(request.getSubject(), request.getText());
    }

    private boolean isRootAdmin(String username) {
        return ROOT_ADMIN_USERNAME.equalsIgnoreCase(username);
    }

    private void checkRootAdminModificationPrivilege(String targetUsername) {
        if (isRootAdmin(targetUsername)) {
            Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
            if (authentication != null && !isRootAdmin(authentication.getName())) {
                throw new AccessForbiddenException(Translator.tolocale(ERROR_ADMIN_CANNOT_MODIFY_ROOT_STRING));
            }
        }
    }

    private void checkRoleAssignmentPrivilege(RoleEntity roleToAssign) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null)
            return;

        Set<String> currentUserAuthorities = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());

        for (PermissionEntity p : roleToAssign.getPermissions()) {
            if (!currentUserAuthorities.contains(p.getName())) {
                throw new AccessForbiddenException(
                        Translator.tolocale(ERROR_ROLE_ESCALATION_STRING, p.getName()));
            }
        }
    }
}
