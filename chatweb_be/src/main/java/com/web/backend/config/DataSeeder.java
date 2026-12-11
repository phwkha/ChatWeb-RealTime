package com.web.backend.config;

import com.web.backend.common.AuthProvider;
import com.web.backend.common.UserStatus;
import com.web.backend.model.mongodb.ChatMessage;
import com.web.backend.model.postgres.PermissionEntity;
import com.web.backend.model.postgres.RoleEntity;
import com.web.backend.model.postgres.UserEntity;
import com.web.backend.repository.PermissionRepository;
import com.web.backend.repository.RoleRepository;
import com.web.backend.repository.UserRepository;
import com.web.backend.service.CuckooFilterService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.sql.PreparedStatement;
import java.util.List;
import java.util.Set;

import org.springframework.context.annotation.Profile;

@Component
@Profile("!test")
@RequiredArgsConstructor
@Slf4j(topic = "DATABASE-SEEDER")
public class DataSeeder implements CommandLineRunner {

    private static final int SEEDER_LOCK_NAMESPACE = 0x43485742;
    private static final int SEEDER_LOCK_ID = 1;
    private static final String ACQUIRE_SEEDER_LOCK_SQL = "SELECT pg_advisory_xact_lock(?, ?)";

    private final UserRepository userRepository;

    private final RoleRepository roleRepository;

    private final PermissionRepository permissionRepository;

    private final PasswordEncoder passwordEncoder;

    private final CuckooFilterService cuckooFilterService;

    private final RedisTemplate<String, Object> redisTemplate;

    private final org.springframework.data.mongodb.core.MongoTemplate mongoTemplate;

    private final JdbcTemplate jdbcTemplate;

    @Value("${app.admin.default-password}")
    private String adminPassword;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void run(String... args) throws Exception {
        acquireSeederLock();
        seedDatabase();
    }

    private void seedDatabase() {
        log.info("Database seeding started...");
        // Admin permissions to match AdminUserController
        PermissionEntity pAdminViewUsers = createPermissionIfNotFound("ADMIN_VIEW_USERS", "Xem danh sách User");
        PermissionEntity pAdminViewOnlineUsers = createPermissionIfNotFound("ADMIN_VIEW_ONLINE_USERS",
                "Xem User đang online");
        PermissionEntity pAdminViewUserDetail = createPermissionIfNotFound("ADMIN_VIEW_USER_DETAIL",
                "Xem chi tiết User");
        PermissionEntity pAdminViewUserAddresses = createPermissionIfNotFound("ADMIN_VIEW_USER_ADDRESSES",
                "Xem địa chỉ User");

        PermissionEntity pAdminCreate = createPermissionIfNotFound("ADMIN_CREATE", "Tạo tài khoản User");

        PermissionEntity pAdminUpdateUser = createPermissionIfNotFound("ADMIN_UPDATE_USER", "Cập nhật thông tin User");
        PermissionEntity pAdminUpdateUserAddress = createPermissionIfNotFound("ADMIN_UPDATE_USER_ADDRESS",
                "Cập nhật địa chỉ User");

        PermissionEntity pAdminDeleteUser = createPermissionIfNotFound("ADMIN_DELETE_USER", "Xóa tài khoản User");
        PermissionEntity pAdminDeleteUserAddress = createPermissionIfNotFound("ADMIN_DELETE_USER_ADDRESS",
                "Xóa địa chỉ User");

        PermissionEntity pAdminLock = createPermissionIfNotFound("ADMIN_LOCK", "Khóa user");
        PermissionEntity pAdminUnlock = createPermissionIfNotFound("ADMIN_UNLOCK", "Mở khóa user");
        PermissionEntity pAdminDeleteAvatar = createPermissionIfNotFound("ADMIN_DELETE_AVATAR", "Xóa avatar user");

        // Role permissions
        PermissionEntity pRoleViewAll = createPermissionIfNotFound("ADMIN_ROLE_VIEW_ALL", "Xem danh sách role");
        PermissionEntity pRoleViewAllPermission = createPermissionIfNotFound("ADMIN_ROLE_VIEW_ALL_PERMISSION",
                "Xem tất cả quyền");
        PermissionEntity pRoleAdd = createPermissionIfNotFound("ADMIN_ROLE_ADD", "Thêm role");
        PermissionEntity pRoleUpdate = createPermissionIfNotFound("ADMIN_ROLE_UPDATE", "Cập nhật role");
        PermissionEntity pRoleDelete = createPermissionIfNotFound("ADMIN_ROLE_DELETE", "Xóa role");

        // Email permissions
        PermissionEntity pSendEmail = createPermissionIfNotFound("ADMIN_SEND_EMAIL", "Gửi email");

        // Chat permissions
        PermissionEntity pAdminSendMessage = createPermissionIfNotFound("ADMIN_SEND-MESSAGE", "Gửi tin nhắn hệ thống");
        PermissionEntity pUserSendWorldChat = createPermissionIfNotFound("USER_SEND_WORLD_CHAT",
                "Gửi tin nhắn chat thế giới");

        // Report moderation permissions
        PermissionEntity pAdminViewReports = createPermissionIfNotFound("ADMIN_VIEW_REPORTS",
                "Xem danh sách báo cáo vi phạm");
        PermissionEntity pAdminResolveReports = createPermissionIfNotFound("ADMIN_RESOLVE_REPORTS",
                "Xử lý báo cáo vi phạm");
        PermissionEntity pAdminDeleteReports = createPermissionIfNotFound("ADMIN_DELETE_REPORTS",
                "Xóa báo cáo vi phạm");

        RoleEntity roleAdmin = createRoleIfNotFound("ADMIN", "Quản trị viên hệ thống", false);
        if (roleAdmin != null) {
            roleAdmin.setUserRole(false);
        }
        createRoleIfNotFound("USER", "Người dùng cơ bản", true);

        assignPermissionToRole(roleAdmin,
                pAdminViewUsers, pAdminViewOnlineUsers, pAdminViewUserDetail, pAdminViewUserAddresses,
                pAdminCreate, pAdminUpdateUser, pAdminUpdateUserAddress,
                pAdminDeleteUser, pAdminDeleteUserAddress,
                pAdminLock, pAdminUnlock, pAdminDeleteAvatar,
                pRoleViewAll, pRoleViewAllPermission, pRoleAdd, pRoleUpdate, pRoleDelete,
                pSendEmail, pAdminSendMessage, pUserSendWorldChat,
                pAdminViewReports, pAdminResolveReports, pAdminDeleteReports);

        if (!userRepository.existsByUsername("admin")) {
            UserEntity admin = new UserEntity();
            admin.setUsername("admin");
            admin.setPassword(passwordEncoder.encode(adminPassword));
            admin.setEmail("admin@example.com");
            admin.setUserStatus(UserStatus.ACTIVE);
            admin.setAuthProvider(AuthProvider.LOCAL);
            admin.setFirstName("Super");
            admin.setLastName("Admin");

            admin.setRole(roleAdmin);

            userRepository.save(admin);
        }
        log.info("Database seeding completed successfully");

        if (!Boolean.TRUE.equals(redisTemplate.hasKey("filter:emails"))) {
            log.info("Initializing Cuckoo filter in Redis...");
            List<UserEntity> allUsers = userRepository.findAll();
            for (UserEntity u : allUsers) {
                cuckooFilterService.add("filter:emails", u.getEmail());
                cuckooFilterService.add("filter:usernames", u.getUsername());
            }
            log.info("Cuckoo filter initialized with {} existing users", allUsers.size());
        }

    }

    private void acquireSeederLock() {
        jdbcTemplate.execute((ConnectionCallback<Void>) connection -> {
            try (PreparedStatement statement = connection.prepareStatement(ACQUIRE_SEEDER_LOCK_SQL)) {
                statement.setInt(1, SEEDER_LOCK_NAMESPACE);
                statement.setInt(2, SEEDER_LOCK_ID);
                statement.execute();
            }
            return null;
        });
        log.info("Acquired PostgreSQL transaction advisory lock for database seeding");
    }

    private PermissionEntity createPermissionIfNotFound(String name, String desc) {
        return permissionRepository.findByName(name)
                .orElseGet(() -> {
                    PermissionEntity p = new PermissionEntity();
                    p.setName(name);
                    p.setDescription(desc);
                    return permissionRepository.save(p);
                });
    }

    private RoleEntity createRoleIfNotFound(String name, String desc, boolean isUserRole) {
        return roleRepository.findByName(name)
                .orElseGet(() -> {
                    RoleEntity r = new RoleEntity();
                    r.setName(name);
                    r.setDescription(desc);
                    r.setUserRole(isUserRole);
                    return roleRepository.save(r);
                });
    }

    private void assignPermissionToRole(RoleEntity role, PermissionEntity... permissions) {
        if (role == null)
            return;
        for (PermissionEntity p : permissions) {
            role.getPermissions().add(p);
        }
        roleRepository.save(role);
    }

    @Bean
    public CommandLineRunner cleanupOnlineStatus() {
        return args -> {
            Long activeCount = redisTemplate.opsForZSet().size("online_users");
            boolean isFullRestart = (activeCount == null || activeCount == 0);

            if (isFullRestart) {
                performFullRestartCleanup();
            } else {
                log.info("Rolling update detected. {} users still active in Redis, skipping bulk cleanup", activeCount);
            }

            dropLegacyMongoIndexes();
        };
    }

    private void performFullRestartCleanup() {
        int resetCount = userRepository.resetAllOnlineStatus();
        log.info("Full restart detected. Reset {} users' online status in database", resetCount);

        redisTemplate.delete("online_users");
        redisTemplate.delete("online_users_count");
        redisTemplate.delete("presence:offline_queue");

        Set<String> routingKeys = redisTemplate.keys("ws:routing:servers:*");
        if (routingKeys != null && !routingKeys.isEmpty()) {
            redisTemplate.delete(routingKeys);
            log.info("Cleaned up {} WebSocket routing keys", routingKeys.size());
        }

        log.info("Reset online user states in Redis to prevent phantom data");
    }

    private void dropLegacyMongoIndexes() {
        try {
            var indexOps = mongoTemplate.indexOps(ChatMessage.class);
            List<org.springframework.data.mongodb.core.index.IndexInfo> indexInfoList = indexOps.getIndexInfo();
            for (org.springframework.data.mongodb.core.index.IndexInfo indexInfo : indexInfoList) {
                if ("recipient_1".equals(indexInfo.getName()) || "conversationId_1".equals(indexInfo.getName())) {
                    indexOps.dropIndex(indexInfo.getName());
                    log.info("Dropped legacy redundant MongoDB index '{}' on ChatMessage", indexInfo.getName());
                }
            }
        } catch (Exception e) {
            log.warn("Could not check/drop legacy MongoDB indexes on ChatMessage: {}", e.getMessage());
        }
    }
}
