package com.tomato.dispatch.riders;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.data.geo.Circle;
import org.springframework.data.geo.Distance;
import org.springframework.data.geo.GeoResult;
import org.springframework.data.geo.GeoResults;
import org.springframework.data.geo.Metrics;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoLocation;
import org.springframework.data.redis.connection.RedisGeoCommands.GeoSearchCommandArgs;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.domain.geo.GeoReference;
import org.springframework.stereotype.Component;

@Component
public class LocationStore {

    public static final String GEO_KEY = "riders:geo";
    public static final String LAST_SEEN_KEY = "riders:lastseen";

    private final StringRedisTemplate redis;

    public LocationStore(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public void recordPing(UUID riderId, double lat, double lng, long nowMillis) {
        String member = riderId.toString();
        redis.opsForGeo().add(GEO_KEY, new Point(lng, lat), member);
        redis.opsForZSet().add(LAST_SEEN_KEY, member, (double) nowMillis);
    }

    public List<UUID> nearest(double lat, double lng, double radiusKm) {
        return nearest(lat, lng, radiusKm, 50);
    }

    public List<UUID> nearest(double lat, double lng, double radiusKm, int limit) {
        GeoReference<String> origin = GeoReference.fromCoordinate(new Point(lng, lat));
        GeoSearchCommandArgs args = GeoSearchCommandArgs.newGeoSearchArgs()
                .includeCoordinates()
                .sortAscending()
                .limit(limit);

        GeoResults<GeoLocation<String>> results = redis.opsForGeo()
                .search(GEO_KEY, origin, new Distance(radiusKm, Metrics.KILOMETERS), args);

        if (results == null) {
            return List.of();
        }
        return results.getContent().stream()
                .map(GeoResult::getContent)
                .map(GeoLocation::getName)
                .map(UUID::fromString)
                .toList();
    }

    public Optional<Point> getLocation(UUID riderId) {
        if (riderId == null) {
            return Optional.empty();
        }
        List<Point> positions = redis.opsForGeo().position(GEO_KEY, riderId.toString());
        if (positions == null || positions.isEmpty() || positions.get(0) == null) {
            return Optional.empty();
        }
        return Optional.of(positions.get(0));
    }

    public Set<String> findStaleRiders(long cutoffMillis) {
        return redis.opsForZSet().rangeByScore(LAST_SEEN_KEY, 0d, (double) cutoffMillis);
    }

    public void removeRiders(Set<String> riderIds) {
        if (riderIds == null || riderIds.isEmpty()) {
            return;
        }
        String[] members = riderIds.toArray(String[]::new);
        redis.opsForGeo().remove(GEO_KEY, members);
        redis.opsForZSet().remove(LAST_SEEN_KEY, (Object[]) members);
    }

    public long currentMillis() {
        return Instant.now().toEpochMilli();
    }
}