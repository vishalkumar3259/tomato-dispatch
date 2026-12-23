package com.tomato.dispatch.eval;

import com.tomato.dispatch.auth.JwtService;
import com.tomato.dispatch.auth.Role;
import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.eval.dto.EvalActorsRequest;
import com.tomato.dispatch.eval.dto.EvalActorsResponse;
import com.tomato.dispatch.eval.dto.EvalActorsResponse.CreatedActor;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class EvalService {

    private static final int MAX_ACTORS_PER_REQUEST = 500;
    private static final double SCATTER_DEGREES = 0.01; // ~1 km jitter around `near`

    private final boolean evalEnabled;
    private final JdbcClient jdbcClient;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;

    public EvalService(
            @Value("${app.eval-enabled:false}") boolean evalEnabled,
            JdbcClient jdbcClient,
            PasswordEncoder passwordEncoder,
            JwtService jwtService
    ) {
        this.evalEnabled = evalEnabled;
        this.jdbcClient = jdbcClient;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
    }

    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest request) {
        if (!evalEnabled) {
            throw new ApiException(HttpStatus.NOT_FOUND, "NOT_FOUND", "Eval endpoints are disabled");
        }

        long total = (long) request.riders() + request.restaurants() + request.customers();
        if (total > MAX_ACTORS_PER_REQUEST) {
            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "VALIDATION_ERROR",
                    "Total actors must not exceed " + MAX_ACTORS_PER_REQUEST
            );
        }

        String defaultHash = passwordEncoder.encode("EvalPass#123");

        List<CreatedActor> riders = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            String name = "Eval Rider " + (i + 1);
            CreatedActor actor = insertUserAndProfile(
                    Role.RIDER,
                    "rider",
                    name,
                    defaultHash,
                    null,
                    null
            );
            jdbcClient.sql("""
                    INSERT INTO riders (id, name, capacity, active_load, status, last_seen_at)
                    VALUES (:id, :name, 2, 0, 'ONLINE', now())
                    """)
                    .param("id", actor.id())
                    .param("name", name)
                    .update();
            riders.add(actor);
        }

        List<CreatedActor> restaurants = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            String name = "Eval Kitchen " + (i + 1);
            double lat = jitter(request.near().lat());
            double lng = jitter(request.near().lng());
            CreatedActor actor = insertUserAndProfile(
                    Role.RESTAURANT,
                    "restaurant",
                    name,
                    defaultHash,
                    lat,
                    lng
            );
            jdbcClient.sql("""
                    INSERT INTO restaurants (id, name, lat, lng)
                    VALUES (:id, :name, :lat, :lng)
                    """)
                    .param("id", actor.id())
                    .param("name", name)
                    .param("lat", lat)
                    .param("lng", lng)
                    .update();
            restaurants.add(actor);
        }

        List<CreatedActor> customers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            String name = "Eval Customer " + (i + 1);
            double lat = jitter(request.near().lat());
            double lng = jitter(request.near().lng());
            CreatedActor actor = insertUserAndProfile(
                    Role.CUSTOMER,
                    "customer",
                    name,
                    defaultHash,
                    lat,
                    lng
            );
            jdbcClient.sql("""
                    INSERT INTO customers (id, name, lat, lng)
                    VALUES (:id, :name, :lat, :lng)
                    """)
                    .param("id", actor.id())
                    .param("name", name)
                    .param("lat", lat)
                    .param("lng", lng)
                    .update();
            customers.add(actor);
        }

        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private CreatedActor insertUserAndProfile(
            Role role,
            String prefix,
            String name,
            String passwordHash,
            Double lat,
            Double lng
    ) {
        UUID id = UUID.randomUUID();
        String shortTag = id.toString().substring(0, 8);
        String email = ("eval." + prefix + "." + shortTag + "@tomato.local").toLowerCase(Locale.ROOT);

        jdbcClient.sql("""
                INSERT INTO users (id, email, password_hash, role)
                VALUES (:id, :email, :passwordHash, :role)
                """)
                .param("id", id)
                .param("email", email)
                .param("passwordHash", passwordHash)
                .param("role", role.name())
                .update();


        String token = jwtService.createToken(id.toString(), role);
        return new CreatedActor(id, email, name, role, token, lat, lng);
    }

    private double jitter(double base) {
        return base + ThreadLocalRandom.current().nextDouble(-SCATTER_DEGREES, SCATTER_DEGREES);
    }
}