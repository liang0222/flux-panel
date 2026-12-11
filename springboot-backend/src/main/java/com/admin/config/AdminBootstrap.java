package com.admin.config;

import com.admin.common.utils.PasswordHash;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
public class AdminBootstrap implements ApplicationRunner {
    private final JdbcTemplate jdbc;
    private final String initialPassword;

    public AdminBootstrap(JdbcTemplate jdbc, @Value("${INITIAL_ADMIN_PASSWORD:}") String initialPassword) {
        this.jdbc = jdbc;
        this.initialPassword = initialPassword;
    }

    @Override
    public void run(ApplicationArguments args) {
        if (jdbc.queryForObject("SELECT COUNT(*) FROM user WHERE role_id = 0", Integer.class) > 0) {
            return;
        }
        if (initialPassword.isBlank() || initialPassword.length() < 16 || initialPassword.length() > 100) {
            throw new IllegalStateException("Set INITIAL_ADMIN_PASSWORD to a random 16–100 character value for first startup");
        }
        long now = System.currentTimeMillis();
        jdbc.update("""
                INSERT INTO user (user, pwd, role_id, exp_time, flow, flow_reset_time, num, created_time, updated_time, status)
                SELECT 'admin_user', ?, 0, 2727251700000, 99999, 1, 99999, ?, ?, 1
                WHERE NOT EXISTS (SELECT 1 FROM user WHERE role_id = 0)
                """, PasswordHash.encode(initialPassword), now, now);
    }
}
