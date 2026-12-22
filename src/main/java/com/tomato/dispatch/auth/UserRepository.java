package com.tomato.dispatch.auth;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import java.util.Optional;
import java.util.UUID;

@Repository
public class UserRepository {

    public record UserRow(UUID id, String email, String passwordHash, String role) {}

    private final JdbcClient jdbc;

    public UserRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public Optional<UserRow> findByEmail(String email) {
        return jdbc.sql("SELECT id, email, password_hash, role FROM users WHERE email = :email")
                .param("email", email)
                .query(UserRow.class)
                .optional();
    }

    public UUID insertUser(String email, String passwordHash, Role role) {
        UUID id = UUID.randomUUID();
        jdbc.sql("""
                INSERT INTO users (id, email, password_hash, role)
                VALUES (:id, :email, :passwordHash, :role)
                """)
                .param("id", id)
                .param("email", email)
                .param("passwordHash", passwordHash)
                .param("role", role.name())
                .update();
        return id;
    }
}
