package com.tomato.dispatch.auth;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.CommandLineRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

@Component
public class AdminSeeder implements CommandLineRunner {

    private final UserRepository users;
    private final PasswordEncoder passwordEncoder;
    private final String adminEmail;
    private final String adminPassword;

    public AdminSeeder(UserRepository users,
                       PasswordEncoder passwordEncoder,
                       @Value("${app.admin-email:}") String adminEmail,
                       @Value("${app.admin-password:}") String adminPassword) {
        this.users = users;
        this.passwordEncoder = passwordEncoder;
        this.adminEmail = adminEmail;
        this.adminPassword = adminPassword;
    }

    @Override
    public void run(String... args) {
        if (adminEmail.isBlank() || adminPassword.isBlank()) return;
        if (users.findByEmail(adminEmail).isEmpty()) {
            users.insertUser(adminEmail, passwordEncoder.encode(adminPassword), Role.ADMIN);
        }
    }
}
