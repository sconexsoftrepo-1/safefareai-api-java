package com.safefare.fleet.vendor;

/** Resolved credentials for one vendor call. {@link #toString()} never reveals the key. */
public record VendorCredentials(String baseUrl, String apiVersion, String key) {

    @Override
    public String toString() {
        return "VendorCredentials[baseUrl=" + baseUrl + ", apiVersion=" + apiVersion + ", key=***]";
    }
}
