package com.tomato.dispatch.common;

public final class GeoUtils {

    private static final double EARTH_RADIUS_KM = 6371.0;
    private static final double DEFAULT_SPEED_KMH = 22.0;

    private GeoUtils() {}

    public static double haversineKm(double lat1, double lng1, double lat2, double lng2) {
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        double c = 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
        return EARTH_RADIUS_KM * c;
    }

    public static double roundTwoDecimals(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    public static EtaEstimate estimateEta(
            String status,
            double restaurantLat,
            double restaurantLng,
            double deliveryLat,
            double deliveryLng,
            Double riderLat,
            Double riderLng
    ) {
        if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
            return new EtaEstimate(0, 0, 0.0);
        }

        double distanceKm;
        long bufferSeconds;

        boolean hasRiderLocation = riderLat != null && riderLng != null;
        if ("PICKED_UP".equals(status)) {
            if (hasRiderLocation) {
                distanceKm = haversineKm(riderLat, riderLng, deliveryLat, deliveryLng);
            } else {
                distanceKm = haversineKm(restaurantLat, restaurantLng, deliveryLat, deliveryLng);
            }
            bufferSeconds = 60L;
        } else {
            double toCustomerKm = haversineKm(restaurantLat, restaurantLng, deliveryLat, deliveryLng);
            if (hasRiderLocation) {
                distanceKm = haversineKm(riderLat, riderLng, restaurantLat, restaurantLng) + toCustomerKm;
            } else {
                distanceKm = toCustomerKm;
            }
            bufferSeconds = switch (status == null ? "" : status) {
                case "PLACED" -> hasRiderLocation ? 600L : 720L;
                case "ACCEPTED" -> hasRiderLocation ? 420L : 540L;
                case "READY" -> hasRiderLocation ? 120L : 240L;
                default -> 600L;
            };
        }

        long travelSeconds = Math.round((distanceKm / DEFAULT_SPEED_KMH) * 3600.0);
        int etaSeconds = (int) Math.max(60L, travelSeconds + bufferSeconds);
        int etaMinutes = (int) Math.ceil(etaSeconds / 60.0);
        return new EtaEstimate(etaSeconds, etaMinutes, roundTwoDecimals(distanceKm));
    }

    public record EtaEstimate(int etaSeconds, int etaMinutes, double distanceKm) {}
}
