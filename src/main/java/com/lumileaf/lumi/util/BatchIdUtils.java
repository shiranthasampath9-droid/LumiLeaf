package com.lumileaf.lumi.util;

import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

public final class BatchIdUtils {

    private BatchIdUtils() {}

    public static List<String> splitSubBatchIds(String joinedId) {
        if (joinedId == null || joinedId.isBlank()) {
            return List.of();
        }
        return Arrays.stream(joinedId.split("\\+"))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .collect(Collectors.toList());
    }

    public static String normalizeLotNumber(String raw) {
        if (raw == null) return null;
        return raw.trim().replaceAll("\\s+", " ").toUpperCase();
    }

    /**
     * Returns true if a batch ID or lot number represents Green Tea (e.g. 140/1/GT, 140/GT, GT-..., or containing "GREEN TEA").
     */
    public static boolean isGreenTea(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String stripped = raw.replaceAll("\\s*\\([^)]*\\)\\s*", " ").trim();
        if (stripped.toUpperCase().contains("GREEN TEA")) {
            return true;
        }
        String[] segments = stripped.split("\\s*\\+\\s*");
        for (String seg : segments) {
            String[] tokens = seg.trim().split("[/-]");
            for (String token : tokens) {
                if (token.trim().toUpperCase().startsWith("GT")) {
                    return true;
                }
            }
        }
        return false;
    }
}