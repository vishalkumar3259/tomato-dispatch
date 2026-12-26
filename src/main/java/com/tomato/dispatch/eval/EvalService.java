package com.tomato.dispatch.eval;

import com.tomato.dispatch.auth.JwtService;
import com.tomato.dispatch.auth.Role;
import com.tomato.dispatch.common.ApiException;
import com.tomato.dispatch.eval.dto.EvalActorsRequest;
import com.tomato.dispatch.eval.dto.EvalActorsResponse;
import com.tomato.dispatch.eval.dto.EvalActorsResponse.RiderActor;
import com.tomato.dispatch.eval.dto.EvalActorsResponse.SimpleActor;
import com.tomato.dispatch.riders.LocationStore;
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
    private static final int DEFAULT_RIDER_CAPACITY = 2;
    private static final double SCATTER_DEGREES = 0.01; // ~1 km jitter around `near`

    private final boolean evalEnabled;
    private final JdbcClient jdbcClient;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final LocationStore locationStore;

    public EvalService(
            @Value("${app.eval-enabled:false}") boolean evalEnabled,
            JdbcClient jdbcClient,
            PasswordEncoder passwordEncoder,
            JwtService jwtService,
            LocationStore locationStore
    ) {
        this.evalEnabled = evalEnabled;
        this.jdbcClient = jdbcClient;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.locationStore = locationStore;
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

        int riderCapacity = request.riderCapacity() != null ? request.riderCapacity() : DEFAULT_RIDER_CAPACITY;
        String defaultHash = passwordEncoder.encode("EvalPass#123");
        long nowMillis = locationStore.currentMillis();

        List<RiderActor> riders = new ArrayList<>(request.riders());
        for (int i = 0; i < request.riders(); i++) {
            String name = "Eval Rider " + (i + 1);
            double lat = jitter(request.near().lat());
            double lng = jitter(request.near().lng());
            SimpleActor actor = insertUserAndToken(Role.RIDER, "rider", defaultHash);
            jdbcClient.sql("""
                    INSERT INTO riders (id, name, capacity, active_load, status, last_seen_at)
                    VALUES (:id, :name, :capacity, 0, 'ONLINE', now())
                    """)
                    .param("id", actor.id())
                    .param("name", name)
                    .param("capacity", riderCapacity)
                    .update();
            locationStore.recordPing(actor.id(), lat, lng, nowMillis);
            riders.add(new RiderActor(actor.id(), actor.token(), riderCapacity));
        }

        List<SimpleActor> restaurants = new ArrayList<>(request.restaurants());
        for (int i = 0; i < request.restaurants(); i++) {
            String name = "Eval Kitchen " + (i + 1);
            double lat = jitter(request.near().lat());
            double lng = jitter(request.near().lng());
            SimpleActor actor = insertUserAndToken(Role.RESTAURANT, "restaurant", defaultHash);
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

        List<SimpleActor> customers = new ArrayList<>(request.customers());
        for (int i = 0; i < request.customers(); i++) {
            String name = "Eval Customer " + (i + 1);
            double lat = jitter(request.near().lat());
            double lng = jitter(request.near().lng());
            SimpleActor actor = insertUserAndToken(Role.CUSTOMER, "customer", defaultHash);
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

    private SimpleActor insertUserAndToken(Role role, String prefix, String passwordHash) {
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
        return new SimpleActor(id, token);
    }

    private double jitter(double base) {
        return base + ThreadLocalRandom.current().nextDouble(-SCATTER_DEGREES, SCATTER_DEGREES);
    }
}
